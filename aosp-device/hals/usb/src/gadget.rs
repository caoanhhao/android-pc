//! IUsbGadget: the framework's USB function choice (adb, MTP, PTP, MIDI, RNDIS/NCM
//! tethering, charging only) applied to the configfs gadget.
//!
//! Until the framework's first request the gadget is the one init built at boot
//! (init.usb.configfs.rc, driven by `sys.usb.config`), so adb works without the framework.
//! The first request takes it over: `vendor.usb.gadget.hal=1` makes the device's init
//! script set `sys.usb.configfs=2`, which turns the stock triggers off (only init and
//! system_server may set that property).
//!
//! A FunctionFS function (adb, MTP, PTP) can bind only once its daemon wrote the
//! descriptors, and the kernel unbinds the whole gadget when such a daemon closes its
//! endpoint 0 (adbd restarting for `adb root`, for one). A monitor thread binds the gadget
//! again whenever everything it needs is ready.
//!
//! Every function switch races adbd: unbinding the gadget ends its USB connection, and it
//! closes its old endpoints and writes its descriptors again a little later. A bind in
//! between uses the old endpoints, and adbd closing them unbinds the gadget again, so the
//! monitor has to notice that and bind once adbd is back. FunctionFS creates its endpoint
//! files without inotify events, so the monitor polls for them while a bind is pending,
//! and otherwise sleeps on the UDC's `state` attribute, which the kernel notifies when the
//! gadget is unbound or disconnected.

use std::fs::File;
use std::os::fd::AsRawFd;
use std::os::unix::fs::FileExt;
use std::path::Path;
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};

use android_hardware_usb_gadget::aidl::android::hardware::usb::gadget::{
    IUsbGadget::IUsbGadget, IUsbGadgetCallback::IUsbGadgetCallback, Status::Status,
    UsbSpeed::UsbSpeed,
};
use binder::{Interface, Strong};
use log::{error, info, warn};

use crate::configfs::Gadget;
use crate::functions::{self, Plan};
use crate::props;

/// How long a request waits for its FunctionFS daemons before answering anyway; the
/// monitor binds the gadget once they are ready. The framework gives up after 2.5 s.
const FFS_WAIT: Duration = Duration::from_millis(2000);
/// While a bind waits for a FunctionFS daemon, the monitor checks for its endpoints this
/// often. adbd waits 1 s for the bind before it starts over.
const FFS_POLL: Duration = Duration::from_millis(100);
/// Otherwise the monitor re-checks this often even without a UDC state change.
const MONITOR_INTERVAL: Duration = Duration::from_secs(2);
/// How long the host gets to notice a disconnect before the gadget comes back.
const DISCONNECT_WAIT: Duration = Duration::from_millis(100);

const UDC_CLASS: &str = "/sys/class/udc";

#[derive(Debug, Default)]
struct State {
    /// The framework has taken the gadget over from init.
    taken_over: bool,
    /// The last requested GadgetFunction bits and their plan.
    functions: i64,
    plan: Option<Plan>,
}

/// The IUsbGadget service. Cheap to clone; clones share the state.
#[derive(Clone)]
pub struct UsbGadget {
    gadget: Gadget,
    state: Arc<(Mutex<State>, Condvar)>,
}

impl UsbGadget {
    pub fn new(gadget: Gadget) -> Self {
        Self { gadget, state: Arc::default() }
    }

    fn lock(&self) -> MutexGuard<'_, State> {
        self.state.0.lock().unwrap()
    }

    /// The UDC to bind to: `sys.usb.controller`, else the only one in /sys/class/udc.
    fn controller(&self) -> Option<String> {
        props::read("sys.usb.controller").or_else(|| {
            let entries = std::fs::read_dir(UDC_CLASS).ok()?;
            entries.filter_map(|e| e.ok()).map(|e| e.file_name().to_string_lossy().into_owned()).next()
        })
    }

    /// Takes the gadget over from init's `sys.usb.config` triggers.
    fn take_over(&self, state: &mut State) {
        if state.taken_over {
            return;
        }
        props::write("vendor.usb.gadget.hal", "1");
        if !props::wait_for("sys.usb.configfs", "2", Duration::from_secs(1)) {
            warn!("sys.usb.configfs did not become 2; init's USB triggers may still fire");
        }
        state.taken_over = true;
        info!("took the gadget over from init");
    }

    /// Binds the gadget if the current plan has functions and all of its FunctionFS
    /// daemons are ready. Returns whether the gadget is bound afterwards.
    fn bind_if_ready(&self, state: &State) -> bool {
        let Some(plan) = state.plan.as_ref().filter(|p| !p.is_empty()) else { return false };
        if self.gadget.udc().is_some() {
            return true;
        }
        if plan.ffs().any(|ffs| !self.gadget.ffs_ready(ffs)) {
            return false;
        }
        let Some(udc) = self.controller() else {
            error!("no UDC");
            return false;
        };
        match self.gadget.bind(&udc) {
            Ok(()) => {
                info!("bound {} to {udc}", plan.config_name);
                true
            }
            Err(err) => {
                error!("bind: {err}");
                false
            }
        }
    }

    /// Applies `functions`; the status for the framework's callback.
    fn set_functions(&self, functions: i64, timeout: Duration) -> Status {
        let acm = props::read_bool("persist.vendor.usb.gadget.acm", false);
        let plan = match functions::plan(functions, acm) {
            Ok(plan) => plan,
            Err(functions::Unsupported(bits)) => {
                warn!("functions {functions:#x}: {bits:#x} not supported");
                return Status::CONFIGURATION_NOT_SUPPORTED;
            }
        };

        let mut state = self.lock();
        self.take_over(&mut state);
        if let Err(err) = self.gadget.unbind() {
            error!("unbind: {err}");
            return Status::ERROR;
        }
        thread::sleep(DISCONNECT_WAIT);
        state.functions = functions;
        state.plan = None;
        if let Err(err) = self.gadget.apply(&plan) {
            error!("{}: {err}", plan.config_name);
            return Status::ERROR;
        }
        info!("functions {functions:#x}: {} (0x{:04x})", plan.config_name, plan.id_product);
        state.plan = Some(plan);
        self.state.1.notify_all();

        // Wait for the FunctionFS daemons (adbd after `adb root`, ...), then answer anyway:
        // the monitor binds when they show up.
        let deadline = Instant::now() + timeout.min(FFS_WAIT);
        while !self.bind_if_ready(&state) && !state.plan.as_ref().is_some_and(Plan::is_empty) {
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                let plan = state.plan.as_ref();
                let missing: Vec<_> =
                    plan.into_iter().flat_map(Plan::ffs).filter(|f| !self.gadget.ffs_ready(f)).collect();
                warn!("FunctionFS {missing:?} not ready; binding when they are");
                break;
            }
            state = self.state.1.wait_timeout(state, left.min(Duration::from_millis(100))).unwrap().0;
        }
        Status::SUCCESS
    }

    /// The functions now in effect and whether they are applied (the gadget is bound).
    fn current(&self) -> (i64, bool) {
        let state = self.lock();
        let bound = self.gadget.udc().is_some();
        if state.taken_over {
            (state.functions, bound || state.plan.as_ref().is_some_and(Plan::is_empty))
        } else {
            let linked = self.gadget.linked();
            (functions::from_linked(linked.iter().map(String::as_str)), bound)
        }
    }

    fn speed(&self) -> UsbSpeed {
        let Some(udc) = self.gadget.udc() else { return UsbSpeed::UNKNOWN };
        match self.gadget.speed(&udc, std::path::Path::new(UDC_CLASS)).as_deref() {
            Some("low-speed") => UsbSpeed::LOWSPEED,
            Some("full-speed") => UsbSpeed::FULLSPEED,
            Some("high-speed") => UsbSpeed::HIGHSPEED,
            Some("super-speed") => UsbSpeed::SUPERSPEED,
            Some("super-speed-plus") => UsbSpeed::SUPERSPEED_10Gb,
            _ => UsbSpeed::UNKNOWN,
        }
    }

    /// Starts the thread that binds the gadget again after a FunctionFS daemon restarts.
    pub fn spawn_monitor(&self) {
        let this = self.clone();
        let spawned = thread::Builder::new().name("ffs-monitor".into()).spawn(move || this.monitor());
        if let Err(err) = spawned {
            error!("cannot start the FunctionFS monitor: {err}");
        }
    }

    fn monitor(&self) {
        let mut watch: Option<UdcState> = None;
        loop {
            if watch.is_none() {
                watch = self.controller().and_then(|udc| match UdcState::open(&Path::new(UDC_CLASS).join(udc)) {
                    Ok(watch) => Some(watch),
                    Err(err) => {
                        warn!("UDC state: {err}; checking every {MONITOR_INTERVAL:?}");
                        None
                    }
                });
            }
            let timeout = if self.bind_pending() { FFS_POLL } else { MONITOR_INTERVAL };
            match &watch {
                Some(watch) => watch.wait(timeout),
                None => thread::sleep(timeout),
            }
            let state = self.lock();
            if state.taken_over {
                self.bind_if_ready(&state);
                self.state.1.notify_all();
            }
        }
    }

    /// Whether the plan wants the gadget bound but it is not (waiting for a daemon).
    fn bind_pending(&self) -> bool {
        let state = self.lock();
        state.taken_over && state.plan.as_ref().is_some_and(|p| !p.is_empty()) && self.gadget.udc().is_none()
    }
}

impl Interface for UsbGadget {}

#[allow(non_snake_case)]
impl IUsbGadget for UsbGadget {
    fn setCurrentUsbFunctions(
        &self,
        functions: i64,
        callback: &Strong<dyn IUsbGadgetCallback>,
        timeoutMs: i64,
        transactionId: i64,
    ) -> binder::Result<()> {
        let timeout = Duration::from_millis(timeoutMs.max(0) as u64);
        let status = self.set_functions(functions, timeout);
        callback.setCurrentUsbFunctionsCb(functions, status, transactionId)
    }

    fn getCurrentUsbFunctions(
        &self,
        callback: &Strong<dyn IUsbGadgetCallback>,
        transactionId: i64,
    ) -> binder::Result<()> {
        let (functions, applied) = self.current();
        let status = if applied { Status::FUNCTIONS_APPLIED } else { Status::FUNCTIONS_NOT_APPLIED };
        callback.getCurrentUsbFunctionsCb(functions, status, transactionId)
    }

    fn getUsbSpeed(&self, callback: &Strong<dyn IUsbGadgetCallback>, transactionId: i64) -> binder::Result<()> {
        callback.getUsbSpeedCb(self.speed(), transactionId)
    }

    fn reset(&self, callback: &Strong<dyn IUsbGadgetCallback>, transactionId: i64) -> binder::Result<()> {
        let status = {
            let state = self.lock();
            match self.gadget.unbind() {
                Ok(()) => {
                    thread::sleep(DISCONNECT_WAIT);
                    if state.taken_over {
                        self.bind_if_ready(&state);
                    }
                    Status::SUCCESS
                }
                Err(err) => {
                    error!("reset: {err}");
                    Status::ERROR
                }
            }
        };
        callback.resetCb(status, transactionId)
    }
}

/// A UDC's `state` attribute (`not attached`, `configured`, ...), polled for the kernel's
/// change notifications.
struct UdcState {
    file: File,
}

impl UdcState {
    fn open(udc: &Path) -> std::io::Result<Self> {
        let file = File::open(udc.join("state"))?;
        let this = Self { file };
        this.consume();
        Ok(this)
    }

    /// Reads the attribute; sysfs reports the next change only after a read.
    fn consume(&self) {
        let mut buf = [0_u8; 64];
        let _ = self.file.read_at(&mut buf, 0);
    }

    /// Waits up to `timeout` for the state to change.
    fn wait(&self, timeout: Duration) {
        // A sysfs attribute is always readable; a change shows as POLLPRI | POLLERR.
        let mut pollfd = libc::pollfd { fd: self.file.as_raw_fd(), events: libc::POLLPRI, revents: 0 };
        let millis = libc::c_int::try_from(timeout.as_millis()).unwrap_or(libc::c_int::MAX);
        // SAFETY: pollfd is a valid array of one element for the duration of the call, and
        // the descriptor stays open while self is borrowed.
        if unsafe { libc::poll(&mut pollfd, 1, millis) } > 0 {
            self.consume();
        }
    }
}
