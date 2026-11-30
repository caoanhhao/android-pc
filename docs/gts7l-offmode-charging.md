# gts7l: off-mode charging (2026-11-30)

When the tablet is off and a cable is plugged in, it should charge with the charging
animation on screen, and boot Android only when Power is held, as stock does.

## What was wrong

On a power-off with the cable in (`adb reboot -p` on the PC port), the tablet came back
into full Android (`sys.boot.reason` shutdown,shell). Its bootloader decides correctly:
the bootloader's own command line (`/sys/firmware/devicetree/base/chosen/bootargs`) on
that boot held

    androidboot.mode=charger androidboot.baseband=lpm

But the kernel is built with `CONFIG_CMDLINE_FORCE`, which replaces the bootloader's
command line with ours. Patch 0087 brought back only `androidboot.serialno`. So
`ro.bootmode` stayed unset, init triggered `late-init` instead of `charger`, and Android
booted.

## Fix

- **Kernel patch 0331** (`of: fdt: also keep the bootloader's androidboot.mode with
  CMDLINE_FORCE`): the forced command line keeps `androidboot.serialno` and
  `androidboot.mode` from the bootloader. Only whole keys match, at the start or after a
  space.
- **`aosp-device/gts7l/charger/`**: `android.hardware.health-charger.gts7l`, a vendor
  service in `class charger`. It is AOSP's default AIDL health service
  (`hardware/interfaces/health/aidl/default`) run only in charger mode
  (`ChargerModeMain`). It shows AOSP's battery animation (`charger_res_images_vendor`,
  `/vendor/etc/res/images/default/charger/`), serves IHealth/default for it, and handles
  the keys:
  - a long Power press reboots into Android;
  - unplugging powers off.

  In normal mode the Rust `android.hardware.health-service.pc` (class hal) is the only
  IHealth. The charger module has no VINTF fragment and no class hal service, so the two
  never run together. The UI comes from AOSP's C++ libraries (libhealthd_charger_ui,
  minui); the only code here is the ten-line `main.cpp` that starts it.

In charger mode only class charger runs, so the Rust HAL's charge policy (95 % stop, thermal
bands, docs/gts7l-charge-policy.md) does not apply. The MAX77705 charges with its probe
defaults: charging enabled, 3.15 A, 4.35 V float, input from PD/Rp as in normal mode.

Two more things were missing in charger mode, found on the tablet:

- **Pixel format.** With no `ro.minui.pixel_format`, minui creates an RGB565 dumb buffer,
  but `gr_clear()` writes 32-bit pixels. The first frame wrote past the buffer and the
  charger crashed in a loop (SIGSEGV, SEGV_ACCERR in `gr_clear`). Fix:
  `ro.minui.pixel_format=RGBX_8888` (vendor property, `aosp_gts7l.mk`).
- **No battery.** The fuel gauge (max17042, built in) waits on its thermistor channel, the
  PM8150L ADC (`qcom-spmi-adc5`). That was a module, loaded by init's `on fs`, which charger
  mode never runs, so healthd saw "battery none". Fix: `CONFIG_QCOM_SPMI_ADC5=y` and
  `CONFIG_QCOM_VADC_COMMON=y` in `gts7l.fragment`, and both dropped from `modules.load`
  (`kernel/modules.bp`).

## Tested (kernel #68 in `boot`, the new `vendor` in its extent of `super`, 2026-11-30)

Both were written over adb root, with SHA-256 read back. `vendor.img` was shrunk with
`resize2fs` to the logical partition's 64891 blocks, as in docs/gts7l-charge-policy.md. The
tablet was on the PC's USB port. Its ACM console (`/dev/ttyACM0`, root shell; `class core`,
so it also runs in charger mode) logged the kernel log across reboots.

- Normal `adb reboot`: Android, `ro.bootmode` unknown, no `androidboot.mode` from the
  bootloader, `vendor.charger` not started, the Rust health HAL running.
- `adb reboot -p` with the cable in: the bootloader passes `androidboot.mode=charger`,
  `ro.bootmode` is `charger`, and `vendor.charger` runs. healthd reads the battery
  (`l=98 v=4273 t=34.6 h=2`, `chg=u`). The MAX77705 charges with `charge_behaviour` auto,
  with top-off pulses of up to +1.2 A at 98 %. adbd does not run; the ACM console and NCM
  do.
- Screen: a short Power press shows AOSP's white battery image, and the screen goes dark
  again. There is no percentage text, because the charger has no font file
  (`No system font`).
- A short press does not reboot. In 9 minutes in charger mode, with a short press in
  between, the tablet did not reboot by itself.
- Holding Power for about 3 s logs `charger: rebooting`, and the tablet boots into Android
  (`ro.bootmode` unknown, `sys.boot_completed` 1).

Open points:

- In the first charger-mode run (before the full log ran), the tablet rebooted once,
  about 2 minutes after a short Power press, with no log of why. The 9-minute run with the
  log on did not repeat it. A candidate is pm8941-pwrkey's `report_wake_press` sending a
  press without its release after a suspend; that would end in the charger's long-press
  reboot.
- On the PC port at 98 %, the battery averages about -0.1 to -0.4 A between top-off
  pulses. The port sags under load (docs/gts7l.md §31). On a wall charger the input is the
  PD/Rp limit as in Android.
- healthd logs a battery line every 150-200 ms. The power supplies send uevents that
  often, which keeps the CPU awake.
