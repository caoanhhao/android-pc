# gts7l: battery protection while charging

The Galaxy Tab S7 LTE (SM-T875) charges its 8000 mAh, 4.35 V pack at up to 3.15 A from a 25 W
PD charger (kernel patches 0316-0319, docs/gts7l.md §31). Nothing lowered that current when the
battery got hot, and the battery sat at 100 % on the charger. The charge policy in the health HAL
now does four things:

1. **Thermal steps.** Warm lowers the current. Hot also lowers the float voltage. Too hot or too
   cold stops charging. Each band has 2 °C of hysteresis.
2. **Stop at 95 %.** At 95 % charging stops. The tablet runs from the charger, and Android sees
   it as full and plugged in.
3. **No top-up above 90 %.** A charger plugged in while the level is above 90 % does not
   charge. The tablet goes straight to "full and plugged in".
4. **Resume at 90 %.** While still plugged in, charging starts again when the level falls to
   90 %, and it charges up to 95 % again.

Rules 2-4 are the user's to change in **Settings > Desktop > Battery** (see "The setting"):
a maximum of 95 % (the default, above) or 85 % (stock Samsung's "Protect battery"), or off,
which charges to 100 %. The thermal steps stay on whatever the setting.

## Where it lives

| Piece | What |
|---|---|
| Kernel patch 0320 (`max77705_charger`) | `charge_behaviour` (`auto` / `inhibit-charge`) and a writable `constant_charge_voltage` (4.0 V up to the pack's 4.35 V). `constant_charge_current` was already writable. |
| `hals/health/src/policy.rs` | The state machine: level rules and temperature bands. No I/O, host tests. |
| `hals/health/src/charger.rs` | Finds the charger whose `charge_behaviour` offers `inhibit-charge`, and writes current, voltage and behaviour only when the readback differs. Host tests on a fake sysfs. |
| `hals/health/src/health.rs` | `ChargeControl`: runs the policy on every reading (uevents, the 60 s poll and a 15 s policy poll), drives the charger, and rewrites the status Android sees. |
| `gts7l/aosp_gts7l.mk` | `ro.vendor.charge_policy.enable=true`. The PC product does not set it, so its health HAL is unchanged. |
| `gts7l/ueventd.gts7l.rc` | The three charger attributes `0664 system system` for the HAL (user `system`). |
| `hals/health/sepolicy` | Write `sysfs_batteryinfo`; read and set `vendor_charge_policy_prop`; read `charge_limit_prop`. `platform_app` (HyprSettings) reads `vendor_charge_policy_prop`. |
| `hals/health/sepolicy-system_ext` | `charge_limit_prop` (`persist.sys.charge_policy.limit`), set by `platform_app`. |
| `hypr/HyprSettings` (`BatteryProtection.kt`) | Settings > Desktop > Battery: the "Protect battery" switch and "Maximum charge". |

### How the charger holds

`inhibit-charge` clears the charger bit of the MAX77705's `CHG_CNFG_00` mode, so the mode
goes from buck + charger (0x5) to buck only (0x4). The buck keeps running the system from
CHGIN. The battery FET still makes up any load the input cannot supply, so a load above the
charger's power drains the battery slowly instead of browning out. The OTG boost bits are left
as they are. The driver then reports `status` "Not charging" while a charger is online.

Stock Samsung firmware has the same mode: its `sec-battery` driver switches the charger to
"buck on, charge off" (`SEC_BAT_CHG_MODE_CHARGING_OFF`) when it holds the battery, for example
at its 85 % battery-protection limit.

While the charger does not charge (held, too hot, too cold), the float voltage stays at 4.35 V
whatever the band. The MAX77705 regulates the system rail to the float voltage. With 4.15 V
and a battery at 4.28 V, the battery fed the tablet at -1.1 A although the charger was online
(measured, see Verification). Only charging in the Hot band uses 4.15 V, and there the drain
down to 4.15 V is the point: the cell leaves the high-voltage region while it is hot, as in
stock's swelling mode.

The MAX77705's automatic recharge (`CHG_RSTRT`) is off in our driver. After a charge cycle
reaches top-off, the charger stays done until its mode toggles. `charger.rs` restarts the cycle
(inhibit, then auto) in two cases: the float voltage goes up again (leaving the Hot band), or
the charger reports done while the policy still wants charge. The second restart happens at
most every 10 minutes.

### What Android sees

| Policy state | `status` | `health` | Plugged |
|---|---|---|---|
| Holding (95 % reached, or plugged in above 90 %) | `FULL`; `NOT_CHARGING` while the average battery current is below -100 mA | from the kernel | AC/USB as the kernel reports |
| Charging, temperature OK | from the kernel (`CHARGING`); the gauge's early `Full` is reported as `CHARGING` while > 50 mA flow in. In the Hot band, while the battery drains down to 4.15 V, it can read `FULL` | from the kernel | yes |
| Charging, too hot | `NOT_CHARGING` | `OVERHEAT` | yes |
| Charging, too cold | `NOT_CHARGING` | `COLD` | yes |
| Unplugged | from the kernel | from the kernel | no |

Holding does not drain the battery as long as the charger can carry the load. A weak source
cannot: a PC's 5 V port sags, AICL settles at about 1.7 A, and with the screen on and the CPU
busy the battery makes up the rest (gts7l-charging measured -0.47 to -0.59 A). Charging would
not help, because the input is the limit either way. So the HAL then reports `NOT_CHARGING`
instead of `FULL`. The level keeps falling, and at 90 % the charger is set to charge again.
The status follows the gauge's `current_avg` at the next update. That is within 60 s (the
battery poll), because the policy decision itself does not change.

max17042 reads `Full` as soon as RepCap is within a few mAh of FullCAP, which on this pack
happens from about 94 %, while the charger still pushes 1.4 A in. Hence the override in
the second row.

The level is the real one, for example 95 % rather than 100 %. With `FULL` the lock screen says
"Charged" and SystemUI shows no charging animation.

## The setting

`persist.sys.charge_policy.limit` holds the user's choice: `95` (also when unset), `85` or
`off`. Settings > Desktop > Battery sets it. Its category is shown only where
`ro.vendor.charge_policy.enable` is true:

| Settings > Desktop > Battery | Property | Hold at | Resume at |
|---|---|---|---|
| Protect battery on, maximum 95 % | `95` (or unset) | 95 % | 90 % |
| Protect battery on, maximum 85 % | `85` | 85 % | 80 % |
| Protect battery off | `off` | – (charges to 100 %) | – |

The screen reads the property and writes it only when the user changes something. While the
switch is off, the maximum picked last is kept in the app's own preferences, so turning
protection on again restores it.

The HAL's policy thread waits on the property (`PropertyWatcher`) with the 15 s poll as timeout,
so a change applies within a moment:

- **Off** releases a held battery at once: the next decision is Charging, the charger goes back
  to `auto`, and Android sees the kernel's status again. Without a limit, a charger that
  reports done is restarted only below 98 % (stock recharges after a drop too), not every 10
  minutes at 100 %.
- **On** (or a lower maximum) above the new maximum holds at once and reports `FULL`.
- **A higher maximum** while held at or below the new resume level charges again (85 → 95 while
  held at 85 % charges to 95 %).

The property is a system one, `system_public_prop` from system_ext's public policy: no
coredomain may set any vendor property (`system/sepolicy/private/property.te`, "Neverallow
coredomain to set vendor properties"), while a public system property is readable from vendor.
Its `property_contexts` limits it to `85`, `95` and `off`. Any other value (set with root) keeps the
95 % default and logs a warning. `vendor_charge_policy_prop` became `vendor_restricted_prop` so
the app can read `ro.vendor.charge_policy.enable`.

85 % with resume at 80 % keeps the same 5-point band as the default.

## Thresholds

### Level

The default (95 %) maximum:

| Rule | Value | Why |
|---|---|---|
| Hold at | ≥ 95 % | The request. Below 100 % the cell spends no time at 4.35 V, which slows calendar ageing and swelling. |
| Resume at | ≤ 90 % | The request's "plugged in above 90 % → don't charge" uses the same threshold, so the two rules agree. Plugging in at 91-94 % holds. Plugging in at ≤ 90 % charges to 95 %. A held tablet that drains to 90 % charges to 95 % again. |

The 5-point band means a tablet on the charger cycles about 5 % at most, and only when the load
is above what the charger gives. Stock has a similar gap: it recharges at 98 % SOC or
4.31 V (`recharge_condition_soc`, `recharge_condition_vcell`).

Unplugging resets the level rules. On the next plug-in, the 90 % rule decides again.

### Temperature

The policy uses the battery thermistor, which the gauge reads as `temp` through the PM8150L ADC
(patch 0069).

| Band | Battery temperature | Charging | Current | Float voltage | Leave when |
|---|---|---|---|---|---|
| Freezing | < 0 °C | **off** (float 4.35 V) | – | – | ≥ 2 °C |
| Cold | 0-5 °C | on | 0.75 A (~0.1 C) | 4.35 V | ≥ 7 °C |
| Cool | 5-15 °C | on | 1.85 A | 4.35 V | ≥ 17 °C |
| Normal | 15-40 °C | on | 3.15 A | 4.35 V | – |
| Warm | 40-42 °C | on | 2.1 A | 4.35 V | < 38 °C |
| Hot | 42-45 °C | on | 1.5 A | **4.15 V** | < 40 °C |
| Overheat | ≥ 45 °C | **off** (float 4.35 V) | – | – | < 43 °C |

A stricter band is entered as soon as the temperature reaches its edge. The policy leaves it
only once the temperature is 2 °C back past that edge. A big drop can skip bands: from 50 °C
straight down to 30 °C goes to Normal.

Why these values:

- **JEITA** (the Li-ion charging guideline cell makers follow) allows standard charging from
  10 °C to 45 °C. Below that it reduces the current. From 45 °C to 60 °C it lowers the float
  voltage about 0.1-0.15 V, and outside 0-60 °C it stops. Most cell datasheets, Samsung SDI's
  included, give **0-45 °C** as the charging range. Our Freezing and Overheat edges are those
  limits.
- **Stock firmware** for this tablet (`T875XXS8DXH1`, dtbo `battery` node):
  - `swelling_high_temp_block` 42.0 °C, recovering at 40.0 °C: 2.75 A, and float
    `swelling_drop_float_voltage` 4.15 V. Our Hot band uses the same edge, recovery and
    voltage.
  - `swelling_low_temp_block_2nd` 5 °C (recovering at 7 °C) at 0.75 A, and
    `swelling_low_temp_block_1st` 15 °C (recovering at 17 °C) at 1.85 A. Our Cold and Cool
    bands use the same values.
  - `temp_high_threshold` 50 °C (recovering at 48 °C) and `temp_low_threshold` 0 °C
    (recovering at 2 °C) stop charging.
  - `default_charging_current` is 2.1 A, `max_charging_current` 3.15 A, and
    `chg_float_voltage` 4.38 V.
- **Why stricter than stock on the hot side.** Stock reaches 3.15 A only on its direct charger
  and normally charges at 2.1 A. We charge at 3.15 A through the switching charger, which heats
  the tablet more: on a 25 W charger the pack went from 38.6 °C to 39.5 °C in 3 minutes at
  41 % (docs/gts7l.md §31). So charging stops at 45 °C (JEITA, the datasheet limit) rather
  than stock's 50 °C. A Warm band from 40 °C drops to stock's 2.1 A before the voltage step.
  The Hot band uses 1.5 A, not stock's 2.75 A: at 42 °C the cell is already in the swelling
  range, and a lower current stops the temperature from climbing into Overheat, which would
  cut charging altogether.
- **Hysteresis 2 °C** matches stock's recovery gaps (42/40, 50/48, 0/2, 5/7, 15/17). The
  gauge reports 0.1 °C steps that wander by a few tenths. With 2 °C of hysteresis the band
  changes a few times per hour at most.
- The 4.35 V float is the pack's `constant-charge-voltage-max-microvolt`, kept below stock's
  4.38 V on purpose.

Android's own limit stays as it is: BatteryService shuts the tablet down at 68 °C
(`config_shutdownBatteryTemperature`).

## Logs, state and debug overrides

- logcat tag `android.hardware.health-service.pc` logs one line per decision change, for
  example:
  `charge policy: Holding/Normal: hold at 3150 mA, 4350 mV, limit 95 % (level 95%, 31.2 C, battery -4 mA)`,
  and `charge policy: limit 85` when the setting changes.
- `vendor.charge_policy.state` holds `phase/zone/charge|hold/limit`, for example
  `holding/normal/hold/95`, `charging/hot/charge/85` or `charging/normal/charge/off`.
- Root-only overrides of what the *policy* sees (Android is still told the real values):

  ```
  adb root
  adb shell setprop vendor.charge_policy.debug.temp 460    # 46.0 C
  adb shell setprop vendor.charge_policy.debug.level 96
  adb shell setprop vendor.charge_policy.debug.temp ''     # back to the sensor
  ```

  An empty or unparsable value means no override. Overrides take effect at the next reading,
  within 15 s.

## Limits

- The policy runs in the health HAL. Off-mode charging (the tablet off, on a charger) and the
  time before the HAL starts use the driver's probe settings: charger on, 3.15 A, 4.35 V,
  no thermal steps.
- A driver re-probe or a reboot resets the charger to charging. The HAL sets it again at its
  next reading.
- If the HAL dies while the charger is held, the hold stays until init restarts the HAL.
- Only the battery temperature counts. Skin or charger temperature (stock's `chg_high_temp`
  of 80 °C for the charger IC) is not part of the policy. Android's thermal HAL already
  throttles the CPU and GPU on skin temperature.

## Verification

**Host tests:** `android.hardware.health-service.pc_policy_test` has 23 tests covering the
bands, hysteresis, the 95/90 and 85/80 rules, no limit, switching the limit while plugged in,
the setting values, unplugging, hold voltage and hot-to-cold jumps.
`android.hardware.health-service.pc_charger_test` has 7 tests on a fake sysfs.

**Tablet** (SM-T875, 2026-11-30, Xiaomi PD charger at 9 V 3 A). Kernel #65 (0320 and
gts7l-charging's 0330) was already in `boot`. The new `vendor` was written over Wi-Fi adb root
into its extent of `super` (sda29, sector 2850816), read back by SHA-256, then the tablet was
rebooted normally. The USB flash script was not usable: no USB link to the host. The built
`vendor.img` was 11 blocks larger than the logical partition, so a copy was shrunk with
`resize2fs` to the partition's 64891 blocks (189 blocks free, fsck clean, labels kept).

Overrides were used for level and temperature. Each row was read about 30 s after the change.
`ibat` is the gauge's `current_now`.

| Step | Policy state | Charger | ibat | `dumpsys battery` |
|---|---|---|---|---|
| Boot, plugged in at 95-97 % (rule 3) | holding/normal/hold | inhibit-charge, 3.15 A, 4.35 V | 0 mA | USB powered, status 5 (FULL), health good |
| Level 90 | charging/normal/charge | auto | +1.17 A | status 2 (CHARGING) |
| Level 95 | holding/normal/hold | inhibit-charge | +23 mA | status 5 (FULL) |
| Level 91 | holding (no restart above 90) | inhibit-charge | -18 mA | status 5 |
| Level 90 again | charging | auto | +1.11 A | status 2 |
| 41.0 °C | charging/warm/charge | 2.1 A, 4.35 V | +1.00 A | status 2 |
| 43.0 °C | charging/hot/charge | 1.5 A, **4.15 V** | -1.30 A (draining to 4.15 V, vbat 4.236 V) | status 5 (the gauge's Full while discharging) |
| 46.0 °C | charging/overheat/hold | inhibit-charge, 4.35 V | -15 mA | status 4 (NOT_CHARGING), health 3 (OVERHEAT) |
| 44.0 °C | still overheat (hysteresis) | inhibit-charge | -10 mA | status 4, health 3 |
| -1.0 °C, from Overheat | charging/freezing/hold (no Cold step) | inhibit-charge | +2 mA | status 4, health 7 (COLD) |
| 30.0 °C | charging/normal/charge | auto, 3.15 A | +1.13 A | status 2 |
| Overrides cleared, real level 99 % | holding/normal/hold | inhibit-charge | 0 mA | status 5 |

The first build held the thermal stop at 4.15 V. The battery then fed the tablet at -1.05 to
-1.18 A while plugged in, which is why stops now keep 4.35 V. That build also reported FULL
while charging at 94 % (the gauge's early `Full`), and `dumpsys` lagged one poll behind a
switch. Both are fixed: Charging is reported while > 50 mA flow in, and the HAL sends a second
update one tick (15 s) after each decision change.

Weak source (the PC's USB port: 5 V, input limit 1.7 A after AICL), held at 99 % with the
screen on and 8 busy loops: `current_avg` -0.18 to -0.28 A. `dumpsys` went from status 5 to
4 (NOT_CHARGING) at the next poll. After the loops stopped, `current_avg` was about 0 and the
status was back to 5.

Leaving the Hot band (or a charger that reports done) restarts the charge cycle:
`restarting the charge cycle (voltage raised: true, done: true)`. gts7l-charging also saw that
the MAX77705 stays done at 90 % until the mode toggles. Resuming from Holding is such a toggle
(inhibit, then auto).

Not checked on the tablet:

- Physically unplugging and replugging. The plug-in path is the same code as the boot case,
  and host tests cover it.
- SELinux enforcing: the gts7l build runs permissive, and no `hal_pc_health` denial was
  logged.
- Off-mode charging.
- A real 45 °C battery: the overrides stand in for it.

**The setting, on the tablet** (2026-12-01, build `eng.caoanh.20261201.0215` flashed with
`tools/gts7l-android-flash.sh --keep-data`, plugged in at 96-97 %). Each change was a tap in
Settings > Desktop > Battery (HyprSettings runs as `platform_app`); the state was read 1-2 s
later:

| Action | `persist.sys.charge_policy.limit` | `vendor.charge_policy.state` | `charge_behaviour` | `dumpsys battery` |
|---|---|---|---|---|
| Page opened | unset (not written) | holding/normal/hold/95 | inhibit-charge | status 5 (FULL) |
| Protect battery off | `off` | charging/normal/charge/off | auto | status 2, battery +822 mA, 96 → 97 % |
| Protect battery on | `95` | holding/normal/hold/95 | inhibit-charge | status 5 |
| Maximum charge 85 % | `85` | holding/normal/hold/85 | inhibit-charge | status 5, 0 mA |
| Off, then on again | `off`, then `85` (remembered) | .../off, then holding/.../85 | | |
| Debug level 81 / 80 / 85 | `85` | holding / charging / holding | inhibit / auto / inhibit | |

No SELinux denial for the properties (`property_service`, `charge_limit_prop`,
`vendor_charge_policy_prop`). The limit was set back to 95 % afterwards.
