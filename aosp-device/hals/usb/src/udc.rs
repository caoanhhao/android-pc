//! A UDC's `state` attribute (`not attached`, `configured`, ...), polled for the kernel's
//! change notifications.
//!
//! The UDC device is deleted and created again when the controller changes role (dwc3
//! going host for a hub or an OTG device, then back): a descriptor opened before that
//! points at the removed sysfs node, which kernfs reports as always changed
//! (POLLPRI | POLLERR) while every read fails with ENODEV. Such a watch is stale; the
//! caller has to drop it and open the new node, or poll returns at once forever.

use std::fs::File;
use std::io;
use std::os::fd::AsRawFd;
use std::os::unix::fs::FileExt;
use std::path::Path;
use std::time::Duration;

/// What [`UdcState::wait`] saw.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Wait {
    /// The state changed, or the timeout passed.
    Woken,
    /// The attribute is gone (the UDC was removed); open it again.
    Stale,
}

/// An open `state` attribute of one UDC.
pub struct UdcState {
    file: File,
}

impl UdcState {
    /// Opens `udc/state` (`udc` is `/sys/class/udc/<name>`). Fails when the attribute
    /// cannot be read, so a node being removed is never watched.
    pub fn open(udc: &Path) -> io::Result<Self> {
        let file = File::open(udc.join("state"))?;
        let this = Self { file };
        this.consume()?;
        Ok(this)
    }

    /// Reads the attribute; sysfs reports the next change only after a read.
    fn consume(&self) -> io::Result<()> {
        let mut buf = [0_u8; 64];
        self.file.read_at(&mut buf, 0).map(drop)
    }

    /// Waits up to `timeout` for the state to change.
    pub fn wait(&self, timeout: Duration) -> Wait {
        // A sysfs attribute is always readable; a change shows as POLLPRI | POLLERR.
        let mut pollfd = libc::pollfd { fd: self.file.as_raw_fd(), events: libc::POLLPRI, revents: 0 };
        let millis = libc::c_int::try_from(timeout.as_millis()).unwrap_or(libc::c_int::MAX);
        // SAFETY: pollfd is a valid array of one element for the duration of the call, and
        // the descriptor stays open while self is borrowed.
        if unsafe { libc::poll(&mut pollfd, 1, millis) } <= 0 {
            return Wait::Woken;
        }
        if pollfd.revents & libc::POLLNVAL != 0 {
            return Wait::Stale;
        }
        match self.consume() {
            Ok(()) => Wait::Woken,
            Err(_) => Wait::Stale,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::time::Instant;

    #[test]
    fn opens_a_readable_state() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("state"), "configured\n").unwrap();
        assert!(UdcState::open(dir.path()).is_ok());
    }

    #[test]
    fn missing_udc_does_not_open() {
        let dir = tempfile::tempdir().unwrap();
        assert!(UdcState::open(&dir.path().join("a600000.usb")).is_err());
    }

    /// A `state` that opens but cannot be read (here a directory: EISDIR, on the device a
    /// removed node: ENODEV) is not watched.
    #[test]
    fn unreadable_state_does_not_open() {
        let dir = tempfile::tempdir().unwrap();
        fs::create_dir(dir.path().join("state")).unwrap();
        assert!(UdcState::open(dir.path()).is_err());
    }

    /// Without a change notification, wait sleeps for the timeout instead of returning
    /// at once.
    #[test]
    fn waits_for_the_timeout() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("state"), "configured\n").unwrap();
        let state = UdcState::open(dir.path()).unwrap();
        let start = Instant::now();
        assert_eq!(state.wait(Duration::from_millis(50)), Wait::Woken);
        assert!(start.elapsed() >= Duration::from_millis(45));
    }
}
