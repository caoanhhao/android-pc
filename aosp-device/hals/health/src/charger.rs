//! A charger the charge policy can drive: a power supply under `/sys/class/power_supply`
//! with a writable `charge_behaviour` (`auto` / `inhibit-charge`), `constant_charge_current`
//! and `constant_charge_voltage`, such as the gts7l's MAX77705 (kernel patch 0320).
//!
//! This module only touches sysfs, so its tests run on the host
//! (`android.hardware.health-service.pc_charger_test`).

use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use log::{info, warn};

/// Readback tolerance for the current: the MAX77705 programs it in 50 mA steps.
const CURRENT_TOLERANCE_UA: i32 = 50_000;
/// Readback tolerance for the float voltage: 10 mV steps above 4.2 V, 50 mV below.
const VOLTAGE_TOLERANCE_UV: i32 = 50_000;
/// How often a charger that has terminated on its own is restarted while the policy wants
/// charge. The MAX77705's automatic restart is off (`CHG_RSTRT`), so after top-off it stays
/// done until its mode is toggled.
const RESTART_INTERVAL: Duration = Duration::from_secs(600);

/// What the charger should do.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Target {
    /// Charge the battery; otherwise run the device from the input with charging inhibited.
    pub charge: bool,
    /// Fast-charge current, in microamps.
    pub current_ua: i32,
    /// Float voltage, in microvolts.
    pub voltage_uv: i32,
    /// Whether a charger that reports done while `charge` is set gets a new cycle.
    pub restart_when_done: bool,
}

/// A controllable charger.
#[derive(Debug)]
pub struct Charger {
    dir: PathBuf,
    last_restart: Option<Instant>,
}

impl Charger {
    /// The first non-battery supply in `class_dir` with a `charge_behaviour` that offers
    /// `inhibit-charge`.
    pub fn find(class_dir: &Path) -> Option<Self> {
        pchal::sysfs::entries(class_dir).unwrap_or_default().into_iter().find_map(|dir| {
            let kind = pchal::sysfs::read_string(dir.join("type")).ok()?;
            let behaviours = pchal::sysfs::read_string(dir.join("charge_behaviour")).ok()?;
            (kind != "Battery"
                && behaviours
                    .split_whitespace()
                    .any(|b| b.trim_matches(['[', ']']) == "inhibit-charge"))
            .then_some(Self { dir, last_restart: None })
        })
    }

    /// The supply's sysfs name, such as `max77705-charger`.
    pub fn name(&self) -> String {
        self.dir.file_name().map(|name| name.to_string_lossy().into_owned()).unwrap_or_default()
    }

    /// Brings the charger to `target`, writing only what differs, so it can run on every
    /// reading. The chip keeps its registers across plugging, but a driver re-probe resets
    /// them, so the state is read back rather than remembered.
    pub fn apply(&mut self, target: Target) {
        let voltage_now = self.read_i32("constant_charge_voltage");
        if voltage_now.is_none_or(|now| (now - target.voltage_uv).abs() >= VOLTAGE_TOLERANCE_UV) {
            self.write("constant_charge_voltage", target.voltage_uv);
        }
        let current_now = self.read_i32("constant_charge_current");
        if current_now.is_none_or(|now| (now - target.current_ua).abs() >= CURRENT_TOLERANCE_UA) {
            self.write("constant_charge_current", target.current_ua);
        }

        let charging_allowed = self.behaviour().as_deref() == Some("auto");
        if !target.charge {
            if charging_allowed {
                self.write("charge_behaviour", "inhibit-charge");
            }
            return;
        }
        if !charging_allowed {
            self.write("charge_behaviour", "auto");
            return;
        }
        // A higher float voltage than the one the charger finished at, or a charger that
        // reports done although the policy wants charge: start a new charge cycle.
        let voltage_raised =
            voltage_now.is_some_and(|now| target.voltage_uv - now >= VOLTAGE_TOLERANCE_UV);
        let done =
            pchal::sysfs::read_string(self.dir.join("status")).ok().as_deref() == Some("Full");
        let restart_due = self.last_restart.is_none_or(|at| at.elapsed() >= RESTART_INTERVAL);
        if voltage_raised || (done && target.restart_when_done && restart_due) {
            info!("restarting the charge cycle (voltage raised: {voltage_raised}, done: {done})");
            self.last_restart = Some(Instant::now());
            self.write("charge_behaviour", "inhibit-charge");
            self.write("charge_behaviour", "auto");
        }
    }

    /// The selected behaviour: `[auto] inhibit-charge` reads as `auto`.
    fn behaviour(&self) -> Option<String> {
        let all = pchal::sysfs::read_string(self.dir.join("charge_behaviour")).ok()?;
        let selected = all.split_whitespace().find(|b| b.starts_with('['))?;
        Some(selected.trim_matches(['[', ']']).to_owned())
    }

    fn read_i32(&self, attr: &str) -> Option<i32> {
        pchal::sysfs::read(self.dir.join(attr)).ok()
    }

    fn write(&self, attr: &str, value: impl std::fmt::Display) {
        if let Err(err) = pchal::sysfs::write(self.dir.join(attr), &value) {
            warn!("cannot set {attr}={value}: {err}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    use std::fs;

    fn charger(root: &Path, behaviour: &str) -> PathBuf {
        let dir = root.join("max77705-charger");
        fs::create_dir_all(&dir).expect("create fixture dir");
        for (key, value) in [
            ("type", "USB"),
            ("status", "Charging"),
            ("charge_behaviour", behaviour),
            ("constant_charge_current", "3150000"),
            ("constant_charge_voltage", "4350000"),
        ] {
            fs::write(dir.join(key), format!("{value}\n")).expect("write fixture");
        }
        dir
    }

    fn read(dir: &Path, attr: &str) -> String {
        fs::read_to_string(dir.join(attr)).expect("read fixture").trim().to_owned()
    }

    const FULL_SPEED: Target = Target {
        charge: true,
        current_ua: 3_150_000,
        voltage_uv: 4_350_000,
        restart_when_done: true,
    };

    #[test]
    fn finds_only_a_charger_that_can_inhibit() {
        let root = tempfile::tempdir().expect("create temp dir");
        let battery = root.path().join("battery");
        fs::create_dir_all(&battery).expect("create dir");
        fs::write(battery.join("type"), "Battery\n").expect("write");
        fs::write(battery.join("charge_behaviour"), "[auto] inhibit-charge\n").expect("write");
        assert!(Charger::find(root.path()).is_none());

        charger(root.path(), "[auto] inhibit-charge force-discharge");
        let found = Charger::find(root.path()).expect("charger found");
        assert_eq!(found.name(), "max77705-charger");
    }

    #[test]
    fn hold_inhibits_and_sets_the_band() {
        let root = tempfile::tempdir().expect("create temp dir");
        let dir = charger(root.path(), "[auto] inhibit-charge");
        let mut charger = Charger::find(root.path()).expect("charger found");
        charger.apply(Target {
            charge: false,
            current_ua: 1_500_000,
            voltage_uv: 4_150_000,
            restart_when_done: true,
        });
        assert_eq!(read(&dir, "charge_behaviour"), "inhibit-charge");
        assert_eq!(read(&dir, "constant_charge_current"), "1500000");
        assert_eq!(read(&dir, "constant_charge_voltage"), "4150000");
    }

    #[test]
    fn charge_releases_the_inhibit() {
        let root = tempfile::tempdir().expect("create temp dir");
        let dir = charger(root.path(), "auto [inhibit-charge]");
        Charger::find(root.path()).expect("charger found").apply(FULL_SPEED);
        assert_eq!(read(&dir, "charge_behaviour"), "auto");
    }

    #[test]
    fn nothing_is_written_when_it_already_matches() {
        let root = tempfile::tempdir().expect("create temp dir");
        let dir = charger(root.path(), "[auto] inhibit-charge");
        // Readback within a register step counts as equal.
        fs::write(dir.join("constant_charge_current"), "3125000\n").expect("write");
        Charger::find(root.path()).expect("charger found").apply(FULL_SPEED);
        assert_eq!(read(&dir, "charge_behaviour"), "[auto] inhibit-charge");
        assert_eq!(read(&dir, "constant_charge_current"), "3125000");
    }

    #[test]
    fn raising_the_voltage_restarts_the_cycle() {
        let root = tempfile::tempdir().expect("create temp dir");
        let dir = charger(root.path(), "[auto] inhibit-charge");
        fs::write(dir.join("constant_charge_voltage"), "4150000\n").expect("write");
        Charger::find(root.path()).expect("charger found").apply(FULL_SPEED);
        assert_eq!(read(&dir, "constant_charge_voltage"), "4350000");
        // inhibit-charge then auto: the last write wins in the fixture.
        assert_eq!(read(&dir, "charge_behaviour"), "auto");
    }

    #[test]
    fn a_done_charger_is_restarted_at_most_every_ten_minutes() {
        let root = tempfile::tempdir().expect("create temp dir");
        let dir = charger(root.path(), "[auto] inhibit-charge");
        fs::write(dir.join("status"), "Full\n").expect("write");
        let mut charger = Charger::find(root.path()).expect("charger found");
        charger.apply(FULL_SPEED);
        assert_eq!(read(&dir, "charge_behaviour"), "auto");

        fs::write(dir.join("charge_behaviour"), "[auto] inhibit-charge\n").expect("write");
        charger.apply(FULL_SPEED);
        assert_eq!(read(&dir, "charge_behaviour"), "[auto] inhibit-charge");
    }

    #[test]
    fn a_done_charger_stays_done_when_no_restart_is_wanted() {
        let root = tempfile::tempdir().expect("create temp dir");
        let dir = charger(root.path(), "[auto] inhibit-charge");
        fs::write(dir.join("status"), "Full\n").expect("write");
        Charger::find(root.path())
            .expect("charger found")
            .apply(Target { restart_when_done: false, ..FULL_SPEED });
        assert_eq!(read(&dir, "charge_behaviour"), "[auto] inhibit-charge");
    }
}
