# gts7l: charging at full power from the Xiaomi charger (2026-11-30)

Goal: the Galaxy Tab S7 LTE (SM-T875, `aosp_gts7l`) takes the most power its charger
offers from the charger the user has for a Xiaomi 11 Lite 5G NE.

## The charger

The tablet's CCIC reads the charger's capabilities. We read them back from the MAX77705
mailbox: `/sys/kernel/debug/regmap/0-0025/registers`, offsets 0x51 and up, which hold the last
`CURRENT_SRCCAP` (0x30) response. Header 0x14 means 4 PDOs, with PDO 2 selected:

| PDO | Type | Voltage | Current | Power |
|---|---|---|---|---|
| 1 | fixed | 5 V | 3 A | 15 W |
| 2 | fixed | 9 V | 3 A | 27 W |
| 3 | fixed | 15 V | 1.8 A | 27 W |
| 4 | fixed | 20 V | 1.35 A | 27 W |

It offers USB PD 27 W and no PPS (APDO). Xiaomi lists the MDY-11-EZ as the 11 Lite 5G NE's 33 W
charger: a USB-A port with 5 V 3 A / 9 V 3 A / 12 V 2.25 A / 20 V 1.35 A / 11 V 3 A, Quick Charge
and Xiaomi's own protocol, and no PD (a USB-A port has no CC line). The charger on the tablet
speaks PD over USB-C and offers 15 V where the MDY-11-EZ offers 12 V, so it is a different Xiaomi
model (the label would tell which). Its 33 W mode is Xiaomi-proprietary, so the tablet cannot use it.

## What the tablet can take from it

- **PPS / direct charging:** stock reaches 45 W only through the NXP PCA9468 direct charger on
  a PPS source. This charger has no APDO, and we have no PCA9468 driver, so this path is out.
- **Voltage:** stock caps the input at 9 V (`battery,max_input_voltage`), and 15 V and 20 V
  would not add current into the battery. PDO 2, 9 V 3 A, is the best contract.
- **Into the battery:** the MAX77705 buck charges at most 3.15 A (`CHG_CC`, 6 bits of 50 mA),
  which is also stock's `max_charging_current`. Patch 0319 already set this.
- **Input:** the charger input takes up to 3.2 A (`CHGIN_ILIM`). Patch 0319 capped the sink at
  25 W (9 V 2.775 A). The full PDO is 27 W (9 V 3 A). The cap matters when a game and charging
  run together: Where Winds Meet draws about 10.5 W, and 3.15 A into the battery at 4 V is
  another 12.6 W. Together that is about 23 W after the buck, or 25-26 W from the charger at
  about 90 % efficiency.

## Changes

Patch 0330, `usb: typec: max77705: 27 W PD sink, report the contract voltage as voltage_max`:

- `MAX77705_PD_MAX_MW` goes from 25000 to 27000. The sink takes a whole 9 V 3 A PDO, so the
  input limit is 3.0 A (it reads 3.025 A, in 25 mA steps). The 9 V and 3 A caps stay.
- `max77705-usbc` now reports `voltage_max`, the contract voltage. The health HAL reports
  `current_max x voltage_max` as the charger's power. With no `voltage_max`, `dumpsys battery`
  showed "Max charging voltage: 0" and SystemUI assumed 5 V. It now shows 9000000, and
  SystemUI's `mChargingWattage` is 27000000.

The shared `gts7l-kernel` tree has 0330 on top of the charge-policy session's 0320 (charge
behaviour and a writable charge voltage, `max77705_charger.c`). The two patches touch different files.

## Measured (kernel #65, `boot` written over Wi-Fi adb with SHA-256 checked, userdata kept)

| | Before (#64, patch 0319) | After (#65, patch 0330) |
|---|---|---|
| Contract | PDO 2, 9 V 3 A | PDO 2, 9 V 3 A |
| `input_current_limit` | 2.775 A (25 W) | 3.025 A (27 W) |
| `constant_charge_current` | 3.15 A | 3.15 A |
| `dumpsys battery` max charging voltage | 0 | 9000000 |
| SystemUI | wattage from an assumed 5 V | 27 W, "91% • Charging rapidly" |
| Battery current | +2.82 A at 41-43 %, screen on (docs/gts7l.md §31) | +2.23 A, tapering to +1.85 A within 2 min, at 90-91 % with WWM running |

How the "after" figures were taken: the input was held at 125 mA with WWM running until the
battery fell from 100 % to 90 %, and then set back to 3 A. At 90 % the cell is already at
4.344 V, its 4.35 V float, so the charger runs in constant voltage and the current tapers.
The 3.15 A constant-current phase only shows below about 60 %. Battery power was about
4.34 V × 2.0 A ≈ 8.7 W, plus about 10.5 W for the game: about 19 W after the buck, or roughly
21 W (2.3 A at 9 V) from the charger. Battery temperature was 41.1 C.

Seen along the way:

- After a full charge the MAX77705 stays in "Full" at 90 % (ibat ≈ 0, vbat 4.235 V while
  plugged in). Charging restarts only after a replug, or after `charge_behaviour` goes
  `inhibit-charge` and then `auto`. The charge-policy work needs this toggle for its resume
  point.
- Processes that adb root starts with `setsid nohup` (the logger, busy loops) died within a
  minute or two this time, so sample from the host instead.

## PC port and power-off (kernel #65, 18:51-18:55, with the charge-policy vendor already installed)

- **PC USB port:** `usb_type` [C] (no PD), Rp 3.0 A, `voltage_now`/`voltage_max` 5 V,
  `current_max` and `input_current_limit` 3 A. SystemUI computes 15 W. adb over USB works. At 99 %
  the charge policy holds (`charge_behaviour` inhibit-charge, "Charged"), so no charging current
  shows. The battery drains -0.47 to -0.59 A with the screen on, because this port cannot carry
  the load (docs/gts7l.md §31: AICL settles near 1.8 A at 5 V). The Rp path (patches 0316/0318)
  is unchanged by 0330.
- **Power-off while plugged in:** `adb reboot -p` with the PC cable in, and the tablet came back
  into normal Android (`sys.boot.reason` shutdown,shell, `boot_completed` 1, up 1 min). There is
  no off-mode (LPM) charger mode in this build. VBUS powers the tablet on, as docs/gts7l.md §31
  also saw, and charging then runs under Android. The kernel command line carries no boot mode
  from ABL, so Android's `charger` never starts. This predates 0330. It is a follow-up: pass or
  detect `androidboot.mode=charger`.

## Not verified here

- **The 3.15 A constant-current phase with 27 W input under load:** it needs a battery below
  about 60 %.
- **The Hypr desktop bar shows no battery or charging icon.** Only the lock screen
  ("Charging rapidly") and `dumpsys` show charging.
