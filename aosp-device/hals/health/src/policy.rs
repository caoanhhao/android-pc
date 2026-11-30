//! Battery protection while charging: a state machine that decides, from the plug state,
//! the level and the battery temperature, whether the charger may charge and at what
//! current and float voltage.
//!
//! - **Level.** Charging stops at [`Levels::hold`] and the device runs from the charger
//!   ("full and plugged in"). A charger plugged in above [`Levels::resume`] does not charge
//!   at all. While still plugged in, charging resumes once the level falls to
//!   [`Levels::resume`]. Both rules share one threshold, so they cannot fight. The user
//!   picks the levels or turns them off ([`Levels::from_setting`]); the temperature bands
//!   apply either way.
//! - **Temperature.** Bands from cold to hot lower the current, and the float voltage when
//!   hot, and stop charging outside the safe range. Leaving a stricter band takes
//!   [`Config::hysteresis_tenths_c`] more than entering it, so the policy does not flap
//!   on a boundary.
//!
//! This module knows nothing about sysfs or AIDL, so its tests run on the host
//! (`android.hardware.health-service.pc_policy_test`). docs/gts7l-charge-policy.md has the
//! reasons for the gts7l numbers.

use std::fmt;

/// Temperature bands, coldest first.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Zone {
    /// Too cold to charge.
    Freezing,
    /// Charge at a trickle.
    Cold,
    /// Charge at a reduced current.
    Cool,
    /// Full current and voltage.
    #[default]
    Normal,
    /// Reduced current.
    Warm,
    /// Reduced current and float voltage.
    Hot,
    /// Too hot to charge.
    Overheat,
}

impl Zone {
    const ALL: [Self; 7] = [
        Self::Freezing,
        Self::Cold,
        Self::Cool,
        Self::Normal,
        Self::Warm,
        Self::Hot,
        Self::Overheat,
    ];

    fn index(self) -> usize {
        self as usize
    }

    /// Bands on the cold side get stricter downwards, the others upwards.
    fn is_cold_side(self) -> bool {
        self < Self::Normal
    }
}

/// What the charger may do in one temperature band.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Limit {
    /// Whether charging is allowed at all.
    pub charge: bool,
    /// Fast-charge current, in microamps.
    pub current_ua: i32,
    /// Float (constant-charge) voltage, in microvolts.
    pub voltage_uv: i32,
}

/// The level rules' thresholds: where charging stops and where it starts again.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct Levels {
    /// Stop charging and hold at this level or above.
    pub hold: i32,
    /// Charge again at or below this level; no charging when plugged in above it.
    pub resume: i32,
}

impl Levels {
    /// Stock Samsung's "Protect battery": stop at 85 %.
    pub const MAX_85: Self = Self { hold: 85, resume: 80 };
    /// Stop at 95 %, the default.
    pub const MAX_95: Self = Self { hold: 95, resume: 90 };

    /// The levels a setting value asks for: `85`, `95`, or `off` (no level rules, charge to
    /// 100 %). Unset means the default, [`Self::MAX_95`].
    pub fn from_setting(value: Option<&str>) -> Result<Option<Self>, UnknownSetting> {
        match value.map(str::trim) {
            None | Some("") | Some("95") => Ok(Some(Self::MAX_95)),
            Some("85") => Ok(Some(Self::MAX_85)),
            Some("off") => Ok(None),
            Some(other) => Err(UnknownSetting(other.to_owned())),
        }
    }
}

/// A setting value that [`Levels::from_setting`] does not know.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UnknownSetting(pub String);

impl fmt::Display for UnknownSetting {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "unknown charge limit {:?} (85, 95 or off)", self.0)
    }
}

impl std::error::Error for UnknownSetting {}

/// The policy's fixed thresholds.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Config {
    /// Float voltage while the charger does not charge. It must stay above the battery
    /// voltage: the MAX77705 regulates the system rail to the float voltage, so a lower one
    /// lets the battery feed the system although a charger is online.
    pub hold_voltage_uv: i32,
    /// Lower edges of every band but [`Zone::Freezing`], in tenths of a degree Celsius,
    /// ascending: `bounds[i]` separates `Zone::ALL[i]` from `Zone::ALL[i + 1]`.
    pub bounds_tenths_c: [i32; 6],
    /// How far back past a boundary the temperature must go to leave a stricter band.
    pub hysteresis_tenths_c: i32,
    /// The charger's settings per band, in `Zone::ALL` order.
    pub limits: [Limit; 7],
}

impl Config {
    /// The Galaxy Tab S7 LTE: a 8000 mAh 4.35 V pack on a MAX77705 charger that does up to
    /// 3.15 A. Bands from JEITA and Samsung's stock `battery,swelling_*` and
    /// `temp_*_threshold` values (docs/gts7l-charge-policy.md).
    pub fn gts7l() -> Self {
        const STOP: Limit = Limit { charge: false, current_ua: 500_000, voltage_uv: 4_350_000 };
        Self {
            hold_voltage_uv: 4_350_000,
            //               0 C, 5 C, 15 C, 40 C, 42 C, 45 C
            bounds_tenths_c: [0, 50, 150, 400, 420, 450],
            hysteresis_tenths_c: 20,
            limits: [
                STOP,
                Limit { charge: true, current_ua: 750_000, voltage_uv: 4_350_000 },
                Limit { charge: true, current_ua: 1_850_000, voltage_uv: 4_350_000 },
                Limit { charge: true, current_ua: 3_150_000, voltage_uv: 4_350_000 },
                Limit { charge: true, current_ua: 2_100_000, voltage_uv: 4_350_000 },
                Limit { charge: true, current_ua: 1_500_000, voltage_uv: 4_150_000 },
                STOP,
            ],
        }
    }

    /// The band of `temp` without hysteresis.
    fn zone_of(&self, temp_tenths_c: i32) -> Zone {
        let above =
            self.bounds_tenths_c.iter().take_while(|&&bound| temp_tenths_c >= bound).count();
        Zone::ALL[above]
    }

    fn limit(&self, zone: Zone) -> Limit {
        self.limits[zone.index()]
    }
}

/// Where the level rules are.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub enum Phase {
    /// No charger.
    #[default]
    Unplugged,
    /// Plugged in and charging (if the temperature allows).
    Charging,
    /// Plugged in, running from the charger, battery held.
    Holding,
}

/// What the device should report to Android in place of the kernel's status.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Report {
    /// The kernel's status and health as they are.
    AsIs,
    /// Full (and plugged in): the battery is held.
    Full,
    /// Not charging because the battery is too cold.
    TooCold,
    /// Not charging because the battery is too hot.
    TooHot,
}

/// The policy's output for one reading.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Decision {
    /// The level rules' state.
    pub phase: Phase,
    /// The level rules in force; `None` charges to 100 %.
    pub levels: Option<Levels>,
    /// The temperature band.
    pub zone: Zone,
    /// Whether the charger should charge; otherwise it runs the device from the input.
    /// Unplugged, whether it would charge if plugged in now.
    pub charge: bool,
    /// Fast-charge current for the band, in microamps.
    pub current_ua: i32,
    /// Float voltage for the band, in microvolts.
    pub voltage_uv: i32,
    /// How to report the battery.
    pub report: Report,
}

impl fmt::Display for Decision {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{:?}/{:?}: {} at {} mA, {} mV, ",
            self.phase,
            self.zone,
            if self.charge { "charge" } else { "hold" },
            self.current_ua / 1000,
            self.voltage_uv / 1000,
        )?;
        match self.levels {
            Some(levels) => write!(f, "limit {} %", levels.hold),
            None => f.write_str("no limit"),
        }
    }
}

/// The policy's inputs at one point in time.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Reading {
    /// Any charger is online.
    pub plugged: bool,
    /// State of charge, 0..=100.
    pub level: i32,
    /// Battery temperature, in tenths of a degree Celsius.
    pub temp_tenths_c: i32,
}

/// The state machine.
#[derive(Debug, Clone)]
pub struct Policy {
    config: Config,
    levels: Option<Levels>,
    phase: Phase,
    zone: Zone,
}

impl Policy {
    /// A policy that has seen nothing yet: unplugged, normal temperature.
    pub fn new(config: Config, levels: Option<Levels>) -> Self {
        Self { config, levels, phase: Phase::Unplugged, zone: Zone::Normal }
    }

    /// Changes the level rules; the next [`Self::update`] applies them.
    pub fn set_levels(&mut self, levels: Option<Levels>) {
        self.levels = levels;
    }

    /// Advances the state with a new reading.
    pub fn update(&mut self, reading: Reading) -> Decision {
        self.phase = self.next_phase(reading);
        self.zone = self.next_zone(reading.temp_tenths_c);

        let limit = self.config.limit(self.zone);
        let charge = match self.phase {
            Phase::Charging => limit.charge,
            Phase::Holding => false,
            // What plugging in now would do, so the charger is already set when the
            // charger appears and does not top up for the moment before the next reading.
            Phase::Unplugged => {
                limit.charge && self.levels.is_none_or(|levels| reading.level <= levels.resume)
            }
        };
        let report = match self.phase {
            Phase::Unplugged => Report::AsIs,
            Phase::Holding => Report::Full,
            Phase::Charging if limit.charge => Report::AsIs,
            Phase::Charging if self.zone.is_cold_side() => Report::TooCold,
            Phase::Charging => Report::TooHot,
        };
        Decision {
            phase: self.phase,
            levels: self.levels,
            zone: self.zone,
            charge,
            current_ua: limit.current_ua,
            voltage_uv: if charge { limit.voltage_uv } else { self.config.hold_voltage_uv },
            report,
        }
    }

    fn next_phase(&self, reading: Reading) -> Phase {
        if !reading.plugged {
            return Phase::Unplugged;
        }
        // No level rules: charge whenever plugged in, a held battery included.
        let Some(Levels { hold, resume }) = self.levels else {
            return Phase::Charging;
        };
        match self.phase {
            // Plugged in: above the resume level there is nothing to top up.
            Phase::Unplugged if reading.level > resume => Phase::Holding,
            Phase::Unplugged => Phase::Charging,
            Phase::Charging if reading.level >= hold => Phase::Holding,
            Phase::Holding if reading.level <= resume => Phase::Charging,
            phase => phase,
        }
    }

    /// A stricter band is entered at its boundary; it is left only once the temperature is
    /// `hysteresis` back on the other side.
    fn next_zone(&self, temp: i32) -> Zone {
        let raw = self.config.zone_of(temp);
        let hysteresis = self.config.hysteresis_tenths_c;
        let current = self.zone;
        let zone = if current > Zone::Normal && raw < current {
            // Cooling down from a hot band.
            self.config.zone_of(temp.saturating_add(hysteresis)).min(current)
        } else if current.is_cold_side() && raw > current {
            // Warming up from a cold band.
            self.config.zone_of(temp.saturating_sub(hysteresis)).max(current)
        } else {
            raw
        };
        // Hysteresis only holds a band on its own side of Normal: a jump from hot to cold
        // (or back) goes straight to the band of the temperature.
        if (current > Zone::Normal && zone.is_cold_side())
            || (current.is_cold_side() && zone > Zone::Normal)
        {
            raw
        } else {
            zone
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn policy() -> Policy {
        Policy::new(Config::gts7l(), Some(Levels::MAX_95))
    }

    fn reading(plugged: bool, level: i32, temp_c: f32) -> Reading {
        Reading { plugged, level, temp_tenths_c: (temp_c * 10.0).round() as i32 }
    }

    /// Feeds readings one after the other and returns the last decision.
    fn run(policy: &mut Policy, readings: &[Reading]) -> Decision {
        readings.iter().map(|&reading| policy.update(reading)).last().expect("readings")
    }

    #[test]
    fn bands_without_hysteresis() {
        let config = Config::gts7l();
        let zone = |temp_c: f32| config.zone_of((temp_c * 10.0).round() as i32);
        assert_eq!(zone(-0.1), Zone::Freezing);
        assert_eq!(zone(0.0), Zone::Cold);
        assert_eq!(zone(4.9), Zone::Cold);
        assert_eq!(zone(5.0), Zone::Cool);
        assert_eq!(zone(14.9), Zone::Cool);
        assert_eq!(zone(15.0), Zone::Normal);
        assert_eq!(zone(39.9), Zone::Normal);
        assert_eq!(zone(40.0), Zone::Warm);
        assert_eq!(zone(42.0), Zone::Hot);
        assert_eq!(zone(44.9), Zone::Hot);
        assert_eq!(zone(45.0), Zone::Overheat);
        assert_eq!(zone(70.0), Zone::Overheat);
    }

    #[test]
    fn unplugged_reports_as_is_and_prepares_the_charger() {
        let decision = policy().update(reading(false, 50, 30.0));
        assert_eq!(decision.phase, Phase::Unplugged);
        assert_eq!(decision.report, Report::AsIs);
        assert!(decision.charge);
        // Above 90 % a charger plugged in later must not top up, not even briefly.
        assert!(!policy().update(reading(false, 93, 30.0)).charge);
        assert!(!policy().update(reading(false, 50, 46.0)).charge);
    }

    #[test]
    fn charges_to_95_then_holds() {
        let mut policy = policy();
        let decision = policy.update(reading(true, 50, 30.0));
        assert_eq!(decision.phase, Phase::Charging);
        assert!(decision.charge);
        assert_eq!(decision.report, Report::AsIs);
        assert_eq!((decision.current_ua, decision.voltage_uv), (3_150_000, 4_350_000));

        assert!(policy.update(reading(true, 94, 30.0)).charge);
        let held = policy.update(reading(true, 95, 30.0));
        assert_eq!(held.phase, Phase::Holding);
        assert!(!held.charge);
        assert_eq!(held.report, Report::Full);
    }

    #[test]
    fn not_charging_keeps_the_full_float_voltage() {
        let mut policy = policy();
        // Held while hot: the Hot band's 4.15 V would let the battery feed the device.
        let held = run(&mut policy, &[reading(true, 93, 30.0), reading(true, 93, 43.0)]);
        assert_eq!((held.zone, held.charge, held.voltage_uv), (Zone::Hot, false, 4_350_000));
        let overheat = run(&mut policy, &[reading(true, 50, 46.0)]);
        assert_eq!((overheat.charge, overheat.voltage_uv), (false, 4_350_000));
        let freezing = policy.update(reading(true, 50, -5.0));
        assert_eq!((freezing.charge, freezing.voltage_uv), (false, 4_350_000));
    }

    #[test]
    fn holds_until_the_level_falls_to_90() {
        let mut policy = policy();
        run(&mut policy, &[reading(true, 80, 30.0), reading(true, 95, 30.0)]);
        for level in [95, 94, 92, 91] {
            let decision = policy.update(reading(true, level, 30.0));
            assert_eq!(decision.phase, Phase::Holding, "level {level}");
            assert_eq!(decision.report, Report::Full);
        }
        let resumed = policy.update(reading(true, 90, 30.0));
        assert_eq!(resumed.phase, Phase::Charging);
        assert!(resumed.charge);
        // And it charges all the way back to 95, not just to 91.
        assert!(policy.update(reading(true, 93, 30.0)).charge);
        assert!(!policy.update(reading(true, 95, 30.0)).charge);
    }

    #[test]
    fn plugged_in_above_90_does_not_charge() {
        for level in [91, 94, 95, 100] {
            let mut policy = policy();
            policy.update(reading(false, level, 30.0));
            let decision = policy.update(reading(true, level, 30.0));
            assert_eq!(decision.phase, Phase::Holding, "level {level}");
            assert!(!decision.charge);
            assert_eq!(decision.report, Report::Full);
        }
    }

    #[test]
    fn plugged_in_at_90_or_below_charges() {
        for level in [0, 50, 90] {
            let mut policy = policy();
            let decision = policy.update(reading(true, level, 30.0));
            assert_eq!(decision.phase, Phase::Charging, "level {level}");
            assert!(decision.charge);
        }
    }

    #[test]
    fn unplugging_resets_the_level_rules() {
        let mut policy = policy();
        run(&mut policy, &[reading(true, 85, 30.0), reading(true, 92, 30.0)]);
        // Unplugged at 92 while charging, plugged in again: above 90, so it holds.
        let decision = run(&mut policy, &[reading(false, 92, 30.0), reading(true, 92, 30.0)]);
        assert_eq!(decision.phase, Phase::Holding);
        // Unplugged while held, used down to 88, plugged in: charges.
        let decision = run(&mut policy, &[reading(false, 88, 30.0), reading(true, 88, 30.0)]);
        assert_eq!(decision.phase, Phase::Charging);
    }

    #[test]
    fn hot_lowers_current_then_voltage_then_stops() {
        let mut policy = policy();
        let warm = policy.update(reading(true, 50, 40.0));
        assert_eq!(warm.zone, Zone::Warm);
        assert!(warm.charge);
        assert_eq!((warm.current_ua, warm.voltage_uv), (2_100_000, 4_350_000));

        let hot = policy.update(reading(true, 50, 42.0));
        assert_eq!(hot.zone, Zone::Hot);
        assert!(hot.charge);
        assert_eq!((hot.current_ua, hot.voltage_uv), (1_500_000, 4_150_000));

        let overheat = policy.update(reading(true, 50, 45.0));
        assert_eq!(overheat.zone, Zone::Overheat);
        assert!(!overheat.charge);
        assert_eq!(overheat.report, Report::TooHot);
        assert_eq!(overheat.phase, Phase::Charging);
    }

    #[test]
    fn cooling_down_needs_two_degrees() {
        let mut policy = policy();
        policy.update(reading(true, 50, 46.0));
        assert_eq!(policy.update(reading(true, 50, 43.1)).zone, Zone::Overheat);
        assert_eq!(policy.update(reading(true, 50, 42.9)).zone, Zone::Hot);
        assert_eq!(policy.update(reading(true, 50, 40.1)).zone, Zone::Hot);
        assert_eq!(policy.update(reading(true, 50, 39.9)).zone, Zone::Warm);
        assert_eq!(policy.update(reading(true, 50, 38.1)).zone, Zone::Warm);
        assert_eq!(policy.update(reading(true, 50, 37.9)).zone, Zone::Normal);
        // Back up: the boundary itself, no hysteresis on the way into a stricter band.
        assert_eq!(policy.update(reading(true, 50, 40.0)).zone, Zone::Warm);
    }

    #[test]
    fn hot_to_freezing_never_passes_through_cold() {
        let mut policy = policy();
        policy.update(reading(true, 50, 46.0));
        let decision = policy.update(reading(true, 50, -1.0));
        assert_eq!((decision.zone, decision.charge), (Zone::Freezing, false));
        let decision = policy.update(reading(true, 50, 46.0));
        assert_eq!((decision.zone, decision.charge), (Zone::Overheat, false));
    }

    #[test]
    fn a_big_drop_skips_bands() {
        let mut policy = policy();
        policy.update(reading(true, 50, 50.0));
        assert_eq!(policy.update(reading(true, 50, 30.0)).zone, Zone::Normal);
    }

    #[test]
    fn no_flapping_on_a_boundary() {
        let mut policy = policy();
        policy.update(reading(true, 50, 40.0));
        for temp in [39.9, 40.0, 39.5, 40.2, 38.5, 39.0] {
            assert_eq!(policy.update(reading(true, 50, temp)).zone, Zone::Warm, "{temp} C");
        }
    }

    #[test]
    fn cold_bands_and_warming_up() {
        let mut policy = policy();
        let freezing = policy.update(reading(true, 50, -1.0));
        assert_eq!(freezing.zone, Zone::Freezing);
        assert!(!freezing.charge);
        assert_eq!(freezing.report, Report::TooCold);

        assert_eq!(policy.update(reading(true, 50, 1.9)).zone, Zone::Freezing);
        let cold = policy.update(reading(true, 50, 2.0));
        assert_eq!(cold.zone, Zone::Cold);
        assert_eq!(cold.current_ua, 750_000);
        assert_eq!(policy.update(reading(true, 50, 6.9)).zone, Zone::Cold);
        let cool = policy.update(reading(true, 50, 7.0));
        assert_eq!(cool.zone, Zone::Cool);
        assert_eq!(cool.current_ua, 1_850_000);
        assert_eq!(policy.update(reading(true, 50, 16.9)).zone, Zone::Cool);
        assert_eq!(policy.update(reading(true, 50, 17.0)).zone, Zone::Normal);
        // Cooling into a cold band is immediate.
        assert_eq!(policy.update(reading(true, 50, 14.9)).zone, Zone::Cool);
    }

    #[test]
    fn temperature_follows_while_held_and_unplugged() {
        let mut policy = policy();
        let held = run(&mut policy, &[reading(true, 93, 30.0), reading(true, 93, 46.0)]);
        // Held and hot: still reported full, never charging.
        assert_eq!((held.phase, held.zone, held.charge), (Phase::Holding, Zone::Overheat, false));
        assert_eq!(held.report, Report::Full);
        // The band is remembered across unplugging.
        let decision = run(&mut policy, &[reading(false, 93, 44.0), reading(true, 50, 44.0)]);
        assert_eq!((decision.zone, decision.charge), (Zone::Overheat, false));
        assert_eq!(decision.report, Report::TooHot);
    }

    #[test]
    fn overheat_while_charging_then_resumes() {
        let mut policy = policy();
        run(&mut policy, &[reading(true, 60, 30.0), reading(true, 61, 45.5)]);
        let resumed = policy.update(reading(true, 61, 41.0));
        assert_eq!(resumed.zone, Zone::Hot);
        assert!(resumed.charge);
        assert_eq!(resumed.report, Report::AsIs);
    }

    #[test]
    fn settings() {
        assert_eq!(Levels::from_setting(None), Ok(Some(Levels::MAX_95)));
        assert_eq!(Levels::from_setting(Some("")), Ok(Some(Levels::MAX_95)));
        assert_eq!(Levels::from_setting(Some("95")), Ok(Some(Levels::MAX_95)));
        assert_eq!(Levels::from_setting(Some(" 85\n")), Ok(Some(Levels::MAX_85)));
        assert_eq!(Levels::from_setting(Some("off")), Ok(None));
        assert_eq!(
            Levels::from_setting(Some("100")),
            Err(UnknownSetting("100".into())),
        );
    }

    #[test]
    fn limit_85_holds_at_85_and_resumes_at_80() {
        let mut policy = Policy::new(Config::gts7l(), Some(Levels::MAX_85));
        assert!(policy.update(reading(true, 70, 30.0)).charge);
        assert!(policy.update(reading(true, 84, 30.0)).charge);
        let held = policy.update(reading(true, 85, 30.0));
        assert_eq!((held.phase, held.charge, held.report), (Phase::Holding, false, Report::Full));
        assert_eq!(policy.update(reading(true, 81, 30.0)).phase, Phase::Holding);
        assert!(policy.update(reading(true, 80, 30.0)).charge);
        // Unplugged above 80 %: a charger plugged in later does not top up.
        assert!(!policy.update(reading(false, 82, 30.0)).charge);
    }

    #[test]
    fn without_levels_charges_to_100() {
        let mut policy = Policy::new(Config::gts7l(), None);
        for level in [50, 95, 99, 100] {
            let decision = policy.update(reading(true, level, 30.0));
            assert_eq!(decision.phase, Phase::Charging, "level {level}");
            assert!(decision.charge);
            assert_eq!(decision.report, Report::AsIs);
        }
        assert!(policy.update(reading(false, 98, 30.0)).charge);
    }

    #[test]
    fn without_levels_the_bands_still_apply() {
        let mut policy = Policy::new(Config::gts7l(), None);
        let hot = policy.update(reading(true, 97, 42.0));
        assert_eq!((hot.zone, hot.current_ua, hot.voltage_uv), (Zone::Hot, 1_500_000, 4_150_000));
        let overheat = policy.update(reading(true, 97, 45.0));
        assert_eq!((overheat.charge, overheat.report), (false, Report::TooHot));
        let freezing = policy.update(reading(true, 97, -1.0));
        assert_eq!((freezing.charge, freezing.report), (false, Report::TooCold));
    }

    #[test]
    fn turning_the_limit_off_releases_a_held_battery_at_once() {
        let mut policy = policy();
        let held = run(&mut policy, &[reading(true, 80, 30.0), reading(true, 95, 30.0)]);
        assert_eq!(held.phase, Phase::Holding);
        policy.set_levels(None);
        let released = policy.update(reading(true, 95, 30.0));
        assert_eq!((released.phase, released.charge), (Phase::Charging, true));
        assert_eq!(released.report, Report::AsIs);
        assert_eq!(released.levels, None);
    }

    #[test]
    fn turning_the_limit_on_holds_at_once() {
        let mut policy = Policy::new(Config::gts7l(), None);
        assert!(policy.update(reading(true, 92, 30.0)).charge);
        policy.set_levels(Some(Levels::MAX_85));
        let held = policy.update(reading(true, 92, 30.0));
        assert_eq!((held.phase, held.charge, held.report), (Phase::Holding, false, Report::Full));
        // Raised to 95 while held at 88: below 90, so it charges again, up to 95.
        policy.set_levels(Some(Levels::MAX_95));
        let resumed = policy.update(reading(true, 88, 30.0));
        assert_eq!((resumed.phase, resumed.charge), (Phase::Charging, true));
        assert!(!policy.update(reading(true, 95, 30.0)).charge);
    }

    #[test]
    fn decision_is_readable() {
        let decision = policy().update(reading(true, 50, 41.0));
        assert_eq!(decision.to_string(), "Charging/Warm: charge at 2100 mA, 4350 mV, limit 95 %");
    }
}
