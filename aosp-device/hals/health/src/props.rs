//! System properties. Host builds have no property service: reads see nothing and
//! writes are dropped.

/// The value of property `name`, if it is set and not empty.
pub fn read(name: &str) -> Option<String> {
    #[cfg(target_os = "android")]
    {
        use rustutils::android::system_properties;
        system_properties::read(name).ok().flatten().filter(|value| !value.is_empty())
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = name;
        None
    }
}

/// Property `name` as a boolean (`1`/`true`/`y`/`yes`/`on` and their opposites).
pub fn read_bool(name: &str, default: bool) -> bool {
    match read(name).as_deref() {
        Some("1" | "true" | "y" | "yes" | "on") => true,
        Some("0" | "false" | "n" | "no" | "off") => false,
        _ => default,
    }
}

/// Sets property `name`; failures are logged, since no caller can act on them.
pub fn write(name: &str, value: &str) {
    #[cfg(target_os = "android")]
    {
        use rustutils::android::system_properties;
        if let Err(err) = system_properties::write(name, value) {
            log::warn!("cannot set {name}={value}: {err}");
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (name, value);
    }
}

/// Waits for changes of one property.
pub struct Watch {
    #[cfg(target_os = "android")]
    watcher: Option<rustutils::android::system_properties::PropertyWatcher>,
}

impl Watch {
    /// Watches property `name`, which need not exist yet.
    pub fn new(name: &str) -> Self {
        #[cfg(target_os = "android")]
        {
            use rustutils::android::system_properties::PropertyWatcher;
            let watcher = PropertyWatcher::new(name)
                .inspect_err(|err| log::warn!("cannot watch {name}: {err}"))
                .ok();
            Self { watcher }
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = name;
            Self {}
        }
    }

    /// Returns when the property changes or after `timeout`, whichever comes first.
    pub fn wait(&mut self, timeout: std::time::Duration) {
        #[cfg(target_os = "android")]
        if let Some(watcher) = &mut self.watcher {
            // A timeout is reported as an error too; either way the caller re-reads.
            let _ = watcher.wait(Some(timeout));
            return;
        }
        std::thread::sleep(timeout);
    }
}
