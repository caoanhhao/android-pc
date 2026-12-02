//! Links to the Bluetooth controller: the kernel's HCI user channel (a USB or UART
//! controller the kernel already set up, such as Intel AX2xx on btusb) or a raw H4 UART
//! (Cuttlefish's virtual controller on /dev/hvc5).

use std::fs::File;
use std::io::{self, Read, Write};
use std::os::fd::{AsFd, AsRawFd, FromRawFd, OwnedFd};
use std::path::{Path, PathBuf};
use std::thread;
use std::time::{Duration, Instant};

use log::{info, warn};
use pchal::devfs::{self, Access};

use crate::address::BdAddr;
use crate::mgmt;
use crate::packet::{H4Decoder, Packet, PacketType};

/// How often to retry a user channel bind while the kernel is still setting up the
/// controller (firmware download), which the kernel answers with `EBUSY`.
const BIND_RETRY: Duration = Duration::from_millis(100);
/// How long one `Read Controller Index List` round waits for an answer.
const MGMT_ROUND: Duration = Duration::from_millis(500);

/// Where the controller is.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Transport {
    /// HCI user channel on controller `hciN` (or the first one above it).
    UserChannel { controller: u16 },
    /// H4 over a serial device.
    Uart { path: PathBuf },
}

impl Transport {
    /// Opens the link, waiting up to `timeout` for the controller to show up.
    ///
    /// # Errors
    ///
    /// Returns [`io::ErrorKind::NotFound`] when no controller appeared in time, or the
    /// OS error from opening the socket or device.
    pub fn open(&self, timeout: Duration) -> io::Result<(Sender, Receiver)> {
        let (file, decoder) = match self {
            Self::UserChannel { controller } => (open_user_channel(*controller, timeout)?, None),
            Self::Uart { path } => (open_uart(path)?, Some(H4Decoder::new())),
        };
        let sender = Sender(file.try_clone()?);
        Ok((sender, Receiver { file, decoder }))
    }
}

/// The sending half of a link. Each packet goes out in one `write`, so concurrent
/// senders never interleave on a datagram socket; callers serialize sends on a UART.
#[derive(Debug)]
pub struct Sender(File);

impl Sender {
    /// Sends `data` as one H4 frame of type `kind`.
    ///
    /// # Errors
    ///
    /// Returns the OS error of the write (`ENODEV` once a USB controller is unplugged).
    pub fn send(&self, kind: PacketType, data: &[u8]) -> io::Result<()> {
        (&self.0).write_all(&Packet::frame(kind, data))
    }
}

/// The receiving half of a link, owned by the reader thread.
#[derive(Debug)]
pub struct Receiver {
    file: File,
    /// `Some` on a byte stream (UART); a user channel delivers one frame per read.
    decoder: Option<H4Decoder>,
}

impl Receiver {
    /// Returns the next packet, or `None` after `timeout` without one. Malformed frames
    /// are logged and skipped.
    ///
    /// # Errors
    ///
    /// Returns the OS error of the read, or [`io::ErrorKind::UnexpectedEof`] once the
    /// controller or the other end of the UART is gone.
    pub fn recv(&mut self, timeout: Duration) -> io::Result<Option<Packet>> {
        if let Some(packet) = self.decode() {
            return Ok(Some(packet));
        }
        if !pchal::poll::readable(self.file.as_fd(), timeout)? {
            return Ok(None);
        }
        let mut buf = [0; 4096];
        let len = match self.file.read(&mut buf) {
            Ok(0) => return Err(io::ErrorKind::UnexpectedEof.into()),
            Ok(len) => len,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => return Ok(None),
            Err(err) => return Err(err),
        };
        match &mut self.decoder {
            Some(decoder) => {
                decoder.push(&buf[..len]);
                Ok(self.decode())
            }
            None => Ok(Packet::from_frame(&buf[..len])
                .inspect_err(|err| warn!("dropping a {len}-byte frame: {err}"))
                .ok()),
        }
    }

    fn decode(&mut self) -> Option<Packet> {
        let decoder = self.decoder.as_mut()?;
        decoder.next_packet().inspect_err(|err| warn!("UART out of sync: {err}")).ok().flatten()
    }
}

/// `BTPROTO_HCI` from <linux/net/bluetooth/bluetooth.h>.
const BTPROTO_HCI: libc::c_int = 1;
/// `HCI_DEV_NONE` from <linux/net/bluetooth/hci.h>.
const HCI_DEV_NONE: u16 = 0xffff;

/// HCI socket channels from <linux/net/bluetooth/hci_sock.h>.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Channel {
    /// Exclusive raw access to one controller; the kernel's own stack lets go of it.
    User = 1,
    /// The management interface.
    Control = 3,
}

/// `struct sockaddr_hci`.
#[repr(C)]
struct SockaddrHci {
    family: libc::sa_family_t,
    dev: u16,
    channel: u16,
}

/// An unbound HCI socket, for the device ioctls.
fn raw_hci_socket() -> io::Result<OwnedFd> {
    // SAFETY: plain system call without pointers.
    let fd = unsafe {
        libc::socket(libc::AF_BLUETOOTH, libc::SOCK_RAW | libc::SOCK_CLOEXEC, BTPROTO_HCI)
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `fd` was just returned by socket(2) and is owned by nothing else.
    Ok(unsafe { OwnedFd::from_raw_fd(fd) })
}

fn hci_socket(dev: u16, channel: Channel) -> io::Result<File> {
    let fd = raw_hci_socket()?;
    let addr = SockaddrHci {
        family: libc::AF_BLUETOOTH as libc::sa_family_t,
        dev,
        channel: channel as u16,
    };
    let addr_len = std::mem::size_of::<SockaddrHci>() as libc::socklen_t;
    // SAFETY: `addr` is a valid `sockaddr_hci` of `addr_len` bytes that outlives the call.
    let bound = unsafe {
        libc::bind(fd.as_raw_fd(), std::ptr::from_ref(&addr).cast::<libc::sockaddr>(), addr_len)
    };
    if bound < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(File::from(fd))
}

/// Sends both index lists on `control` and reads its answers for up to `round`, returning
/// the first controller announced for `wanted`.
fn find_controller(
    control: &mut File,
    wanted: u16,
    round: Duration,
) -> io::Result<Option<mgmt::Controller>> {
    control.write_all(&mgmt::READ_INDEX_LIST)?;
    control.write_all(&mgmt::READ_UNCONF_INDEX_LIST)?;
    let round_end = Instant::now() + round;
    let mut buf = [0; 1024];
    while let Some(left) = round_end.checked_duration_since(Instant::now()) {
        if !pchal::poll::readable(control.as_fd(), left)? {
            break;
        }
        let len = control.read(&mut buf)?;
        if let Some(controller) = mgmt::controller_from_event(&buf[..len], wanted) {
            return Ok(Some(controller));
        }
    }
    Ok(None)
}

fn no_controller() -> io::Error {
    io::Error::new(io::ErrorKind::NotFound, "no Bluetooth controller")
}

/// Waits for controller `wanted` (or the next one above it) through the management
/// channel and returns it. An unconfigured controller is fine for a user channel.
fn wait_for_controller(wanted: u16, timeout: Duration) -> io::Result<mgmt::Controller> {
    let mut control = hci_socket(HCI_DEV_NONE, Channel::Control)?;
    let deadline = Instant::now() + timeout;
    loop {
        let round = deadline.saturating_duration_since(Instant::now()).min(MGMT_ROUND);
        if let Some(controller) = find_controller(&mut control, wanted, round)? {
            return Ok(controller);
        }
        if Instant::now() >= deadline {
            return Err(no_controller());
        }
    }
}

/// Gives controller `wanted` the public `address` if the kernel holds it unconfigured
/// (no valid address of its own). The kernel then programs it at every power-on, user
/// channel opens included.
///
/// # Errors
///
/// Returns [`io::ErrorKind::NotFound`] when no controller appeared within `timeout`, or
/// an error when the kernel refused the address.
pub fn set_public_address(wanted: u16, address: BdAddr, timeout: Duration) -> io::Result<()> {
    let controller = wait_for_controller(wanted, timeout)?;
    let index = controller.index;
    if controller.configured {
        info!("hci{index} has a public address already");
        return Ok(());
    }
    let mut control = hci_socket(HCI_DEV_NONE, Channel::Control)?;
    control.write_all(&mgmt::set_public_address(index, address))?;
    let deadline = Instant::now() + MGMT_ROUND;
    let mut buf = [0; 1024];
    while let Some(left) = deadline.checked_duration_since(Instant::now()) {
        if !pchal::poll::readable(control.as_fd(), left)? {
            break;
        }
        let len = control.read(&mut buf)?;
        match mgmt::set_public_address_status(&buf[..len]) {
            Some(0) => {
                info!("hci{index}: public address set");
                return Ok(());
            }
            Some(status) => {
                return Err(io::Error::other(format!(
                    "hci{index}: Set Public Address failed with status {status:#04x}"
                )));
            }
            None => {}
        }
    }
    Err(io::Error::new(io::ErrorKind::TimedOut, "no answer to Set Public Address"))
}

/// `HCIDEVDOWN`, `_IOW('H', 202, int)` from <linux/net/bluetooth/hci_sock.h>.
const HCIDEVDOWN: libc::c_ulong = 0x4004_48ca;
/// `HCIGETDEVINFO`, `_IOR('H', 211, int)`.
const HCIGETDEVINFO: libc::c_ulong = 0x8004_48d3;
/// `HCI_UP` and `HCI_INIT`, bits of `hci_dev_info.flags`.
const HCI_UP: u32 = 1 << 0;
const HCI_INIT: u32 = 1 << 1;

/// `struct hci_dev_info` from <linux/net/bluetooth/hci_sock.h>. Only `flags` is read;
/// the rest gives the kernel room to fill in.
#[repr(C)]
#[derive(Default)]
#[allow(dead_code)]
struct HciDevInfo {
    dev_id: u16,
    name: [u8; 8],
    bdaddr: [u8; 6],
    flags: u32,
    dev_type: u8,
    features: [u8; 8],
    pkt_type: u32,
    link_policy: u32,
    link_mode: u32,
    acl_mtu: u16,
    acl_pkts: u16,
    sco_mtu: u16,
    sco_pkts: u16,
    stat: [u32; 10],
}

/// The `hci_dev_info.flags` of controller `index`.
fn dev_flags(index: u16) -> io::Result<u32> {
    let fd = raw_hci_socket()?;
    let mut info = HciDevInfo { dev_id: index, ..HciDevInfo::default() };
    // SAFETY: `info` is a valid, exclusive `hci_dev_info` the kernel fills in.
    if unsafe { libc::ioctl(fd.as_raw_fd(), HCIGETDEVINFO as _, &raw mut info) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(info.flags)
}

/// Powers controller `index` down if the kernel's own stack holds it up, which keeps a
/// user channel bind failing with `EBUSY`. hci_qca brings the controller back up for
/// itself when it recovers from a hardware error (hci_error_reset) after the stack let
/// go of it, and nothing in Android ever powers it down again: Bluetooth stayed off
/// until reboot. Returns whether it powered the controller down.
fn release_from_kernel(index: u16) -> bool {
    match dev_flags(index) {
        Ok(flags) if flags & HCI_UP != 0 && flags & HCI_INIT == 0 => {}
        Ok(_) => return false,
        Err(err) => {
            warn!("hci{index}: cannot read the device flags: {err}");
            return false;
        }
    }
    let result = raw_hci_socket().and_then(|fd| {
        // SAFETY: plain ioctl with an integer argument.
        if unsafe { libc::ioctl(fd.as_raw_fd(), HCIDEVDOWN as _, libc::c_int::from(index)) } < 0
        {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    });
    match result {
        Ok(()) => {
            warn!("hci{index}: the kernel held it up, powered it down");
            true
        }
        Err(err) => {
            warn!("hci{index}: cannot power it down: {err}");
            false
        }
    }
}

fn open_user_channel(wanted: u16, timeout: Duration) -> io::Result<File> {
    let deadline = Instant::now() + timeout;
    let index = wait_for_controller(wanted, timeout)?.index;
    let mut tried_release = false;
    loop {
        match hci_socket(index, Channel::User) {
            Ok(socket) => {
                info!("hci{index}: user channel open");
                return Ok(socket);
            }
            Err(err)
                if matches!(err.raw_os_error(), Some(libc::EBUSY | libc::EALREADY))
                    && Instant::now() < deadline =>
            {
                // EBUSY is also the kernel's answer while it sets the controller up
                // (HCI_INIT), which just needs waiting.
                if !tried_release {
                    tried_release = true;
                    if release_from_kernel(index) {
                        continue;
                    }
                }
                thread::sleep(BIND_RETRY);
            }
            Err(err) => return Err(err),
        }
    }
}

fn open_uart(path: &Path) -> io::Result<File> {
    // Keeps the path in the message.
    let file = devfs::open(path, Access::ReadWrite).map_err(io::Error::other)?;
    make_raw(&file)?;
    // Drop whatever a previous session left in the device.
    let mut buf = [0; 4096];
    while pchal::poll::readable(file.as_fd(), Duration::ZERO)? {
        if (&file).read(&mut buf)? == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
    }
    Ok(file)
}

/// Puts a tty into raw mode, so H4 bytes pass unchanged.
fn make_raw(file: &File) -> io::Result<()> {
    // SAFETY: an all-zero termios is a valid value, and tcgetattr overwrites it.
    let mut attrs: libc::termios = unsafe { std::mem::zeroed() };
    // SAFETY: the fd is open and `attrs` is a valid, exclusive termios.
    if unsafe { libc::tcgetattr(file.as_raw_fd(), &mut attrs) } < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `attrs` is a valid termios.
    unsafe { libc::cfmakeraw(&mut attrs) };
    // SAFETY: the fd is open and `attrs` is a valid termios.
    if unsafe { libc::tcsetattr(file.as_raw_fd(), libc::TCSANOW, &attrs) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}
