# gts7l — android-pc on the Galaxy Tab S7 LTE (SM-T875)

Work happens on branch `gts7l` (worktree `../android-pc-gts7l`). Builds use the shared
`aosp/` tree of the main checkout with `AOSP_DEVICE_SRC` pointing at this worktree, one
build at a time, through `tools/limited-build.sh` (see `CLAUDE.md`).

A new **android-pc** target for exactly one device: the Samsung Galaxy Tab S7 LTE (SM-T875,
`gts7l`) on the desk, serial `<serial>`. It shares android-pc's AOSP 17 tree, PcSystemUI,
HyprLauncher, hyprtile and `libpchal`, the way the Waydroid target shares them. No LineageOS,
no Samsung or Qualcomm userspace: every program that runs on the application processor is
built from source we own, and the vendor HALs are written in Rust. Other models or devices
are out of scope until needed.

## 1. The device (read over adb, 2026-11-23)

| Property | Value |
|---|---|
| Model / codename | SM-T875 / `gts7l`, CSC XXV, board revision 7 |
| SoC | Snapdragon 865+ (`kona`, SM8250), Adreno 650; LTE through an external X55 modem (`mdm1m9kefs*` partitions) |
| Stock firmware | `T875XXS8DXH1`, Android 13, bootloader revision 8, patch 2024-08-01 |
| Kernel (stock) | Samsung 4.19.113; display through Qualcomm's SDE driver (`sde-crtc-*`, `card0-DSI-1`, `card0-DP-1`) |
| Storage | UFS, dynamic partitions (`super` = `sda29`), non-A/B, separate `recovery`, `dtbo`, `vbmeta`, `vbmeta_samsung` |
| Input | `sec_touchscreen`, `sec_e-pen` (S Pen digitizer), `sec_touchpad` (Book Cover keyboard), power key, hall IC |
| Power | MAX77705 charger + fuel gauge, PCA9468 direct charger, wireless supply |
| Locks | Bootloader locked, verified boot green, Knox warranty 0, OEM unlock allowed |
| Virtualisation | No `/dev/kvm`: EL2 belongs to Qualcomm/Samsung's hypervisor, so no pKVM/AVF. Linux apps run through Termux / chroot, not a VM |

Panel and touch controller IDs are behind root; they are read from the stock device tree in T0.

## 2. Reference: the Tab S7+ Wi-Fi port

[JeyKul/gts7xl-mainline](https://github.com/JeyKul/gts7xl-mainline) runs mainline Linux 7.3
on the sibling Tab S7+ Wi-Fi (SM-T970, same SM8250 board family), and **AOSP 17 on that
kernel with no Samsung/Qualcomm userspace**: Mesa freedreno, drm_hwcomposer, minigbm_msm, its
own small HALs, firmware read from the tablet's partitions at runtime. Working there: display,
GPU, touch, S Pen, keyboard cover, Wi-Fi/BT (QCA6390), speakers (CS35L41), sensors through
the SLPI, charging (MAX77705), Venus video, cameras via libcamera on Linux. Not working:
fingerprint (owned by TrustZone), TrustZone keymaster.

It is GPL/Apache source we can fork and own. What differs on our SM-T875: the 11" LCD panel
(2560x1600, not the S7+'s AMOLED), possibly the touch controller, the side-key fingerprint,
and the LTE modem. Those are the device-specific work.

## 3. Ownership boundary

| Layer | Who owns it | Plan |
|---|---|---|
| Bootloader (PBL/XBL/ABL), TrustZone, hypervisor | Samsung/Qualcomm, signed | Untouched; we only boot through ABL |
| Co-processor firmware (ADSP, CDSP, SLPI, modem, GPU zap/GMU, Venus, Wi-Fi/BT, CS35L41 protection) | Samsung/Qualcomm, signed | **Not in our build or git.** Read at runtime from the tablet's own `apnhlos` and `modem`; the files of the stock vendor go into a local-only `gts7l_fw` partition made from the tablet's own data (§13); they run on the DSPs, not on Android |
| Linux kernel | **Ours** | Mainline v7.3 + our patch series (forked from gts7xl-mainline) + our `sm8250-samsung-gts7l.dts` |
| Android framework | **Ours** | android-pc's AOSP 17 tree and patches, PcSystemUI/Hypr |
| GPU userspace | Open source (Mesa freedreno/Turnip), built from source in our tree | A GPU driver in Rust is out of scope |
| Composer, gralloc | Ours | Start with drm_hwcomposer + minigbm (open source, from our tree); replace with Rust later (T7) |
| Vendor HALs | **Ours, Rust** | `libpchal` + `hals/` pattern of android-pc |

## 4. Target layout in android-pc

```
android-pc/
  aosp-device/
    AndroidProducts.mk          + aosp_gts7l (lunch aosp_gts7l-cp2a-userdebug)
    gts7l/                      new: the tablet target
      aosp_gts7l.mk             arm64 product: generic system + hypr.mk + desktop.mk (tablet variant) + Rust HALs
      BoardConfig.mk            arm64, boot header v2 (Image.gz + DTB section), super layout of sda29, no A/B, no recovery image
      fstab.gts7l, init.gts7l.rc, ueventd.gts7l.rc
      firmware/                 init script linking /vendor/firmware to apnhlos/modem/vendor partitions
      sepolicy/
      kernel/                   defconfig fragment, our patch series, sm8250-samsung-gts7l.dts
      hals.list                 which hals/* this target uses
    hals/<name>/                shared Rust HALs; new ones for the tablet (below)
  tools/gts7l-*.sh              kernel build, image/zip build, flash, update keeping userdata
  gts7l-kernel/                 mainline v7.3 checkout (gitignored, like gki/)
```

`aosp_pc_x86_64.mk` keeps inheriting Cuttlefish; the tablet product must not. `hals/*/hal.mk`
gets split so each target picks its HAL list without Cuttlefish switches.

## 5. Rust HALs

| HAL | Kernel interface | Source |
|---|---|---|
| health | `power_supply` (max77705-fuelgauge/charger) | android-pc `hals/health`, tablet config |
| power, thermal | cpufreq, devfreq, thermal zones | android-pc `hals/power`, `hals/thermal` |
| light | backlight | android-pc `hals/light` |
| vibrator | input force-feedback (regulator-haptic) | **new** |
| audio | ALSA (q6asm/q6afe via ADSP, CS35L41 amps), our routing table | android-pc `hals/audio`, new routing + per-tablet calibration from `sec_efs` |
| bluetooth | HCI (hci_qca over serdev) | android-pc `hals/bluetooth` |
| wifi | nl80211 (ath11k, QCA6390) | android-pc `hals/wifi` |
| sensors | SLPI over QRTR/QMI (accelerometer, gyro, light, magnetometer) | **new**, protocol from gts7xl `sensord` |
| keymint, gatekeeper | none (software, no TrustZone access from mainline) | AOSP's Rust KeyMint in software mode; userdata unencrypted until a secure path exists |
| usb | MAX77705 Type-C | **new**, small |
| camera | V4L2 / CAMSS raw sensors + soft ISP | android-pc `hals/camera` design, later phase |
| radio (LTE) | MHI + QMI to the X55 modem | **new**, later phase |
| gnss | BCM47531 (closed protocol) | last, may stay out |
| fingerprint | Goodix GW36T1 side-key sensor, SPI owned by TrustZone | none: real drivers only, so no HAL and no feature; Settings offers no fingerprint (§25) |

## 6. Phases

### T0 — Read-only inventory (now, tablet stays stock)
- Download the stock `T875XXS8DXH1` XXV firmware with `samloader-rs`, keep it as the way back.
- Extract its `boot.img` DTB and `dtbo`: panel compatible/timings, touch controller, regulators,
  GPIOs, modem wiring; diff against gts7xl's DTS.
- List partition sizes (`super`, `dtbo`, `boot`, `param`) and the firmware files in
  `apnhlos`/`modem`/vendor that the kernel will need.

### T1 — Unlock and back up (irreversible step, needs the user's go-ahead)
- OEM unlock in Download mode (wipes data, trips Knox), flash a TWRP for gts7l.
- Full backup to the host of every partition we must never lose: `efs`, `sec_efs`, `persist`,
  `param`, `modemst1/2`, `fsg`, `dtbo`, `boot`, `vbmeta*`.

### T2 — Kernel bring-up (Linux first, Android later)
- Mainline v7.3 + gts7xl patch series + our `sm8250-samsung-gts7l.dts`.
- Booted from ABL (header v1, Image.gz + appended DTB, blank `dtbo` header, `param` byte
  cleared), first with an initramfs that gives a USB gadget shell.
- Port in order: storage, USB gadget, panel + backlight, touch, Wi-Fi/BT, GPU, audio, SLPI,
  S Pen, keyboard cover, charging.

### T3 — `aosp_gts7l` boots to PcSystemUI
- Product and board files of §4, drm_hwcomposer + minigbm_msm + Mesa freedreno/Turnip.
- Minimal Rust HALs: health, power, thermal, light, vibrator.
- Done when HyprLauncher and PcSystemUI run on the panel with touch.

### T4 — Rust HALs for the rest
- Audio, Wi-Fi, Bluetooth, sensors, USB, KeyMint/gatekeeper (software), each with host
  tests in `libpchal` style and device tests.

### T5 — Tablet desktop in PcSystemUI/hyprtile
- Portrait/landscape with rotation, touch gestures (swipe workspaces, edge gestures), bar sized
  for 2560x1600 @ 11", S Pen input, Book Cover keyboard/trackpad as the keybind source,
  on-screen keyboard when the cover is detached.
- Linux apps: Termux (native arm64, already in android-pc) + Termux:X11 and a chroot
  (Debian/Arch) with Turnip for GUI apps.

### T6 — Install and update
- A TWRP zip: checks it is this SM-T875, writes `boot` and `super`, blanks `dtbo`, clears the
  TWRP flag in `param`, never touches `userdata`. Updates keep data, like android-pc's USB
  stick update.

### T7 — Later
- Cameras (libcamera-style soft ISP in Rust), LTE radio, composer and gralloc in Rust,
  suspend power draw, GNSS.

## 7. Risks

- Unlocking wipes the tablet and trips Knox permanently.
- Losing `efs`/`sec_efs`/`persist` loses IMEI, calibration and the Bluetooth address: back up
  before writing anything.
- Never Odin-flash firmware older than bootloader revision 8.
- Samsung's bootloader falls back to Download mode when it rejects an image; stock firmware
  through `samloader-rs` is the way back.
- Without TrustZone keymaster, `/data` starts unencrypted and Play Integrity stays basic.

## 8. Work breakdown

Each step lands as its own commits on `gts7l`. Steps in the same group can run in
parallel sessions (they touch different files); builds still go one at a time.

| Step | Phase | What | Needs | Done when |
|---|---|---|---|---|
| S1 ✅ | T0 | Stock firmware: download `T875XXS8DXH1` XXV, extract `boot`/`dtbo`/`vendor_boot` DTBs to DTS, list partitions and firmware files; write `docs/gts7l-inventory.md` | tablet over adb (read-only) | panel, touch, regulators, modem wiring documented; firmware kept under `gts7l-stock/` (gitignored) |
| S2 | T2 | Kernel tree: `tools/gts7l-kernel.sh` fetches mainline v7.3 into `gts7l-kernel/`, applies the gts7xl patch series kept in `aosp-device/gts7l/kernel/patches`, builds `Image.gz` + DTB with an arm64 cross toolchain | nothing (DTS from S1 later) | `Image.gz-dtb` for `sm8250-samsung-gts7xl` builds; `sm8250-samsung-gts7l.dts` stub ready for S1's data |
| S3 | T3 | Product scaffolding: `aosp_gts7l` in `AndroidProducts.mk`, `gts7l/aosp_gts7l.mk`, `BoardConfig.mk`, fstab/init/ueventd, sepolicy, `hals.list`; `hals/*/hal.mk` split so the PC product keeps Cuttlefish and the tablet does not | nothing | `lunch aosp_gts7l-cp2a-userdebug` passes Soong analysis; PC product unchanged |
| S4 ✅ | T3 | Image tooling: `tools/gts7l-image.sh` packs `boot.img` (header v2 as stock, Image.gz + DTB section, our ramdisk) and `super.img` sized for `sda29`, plus `vbmeta` disabled | S2, S3 | `out/gts7l/boot.img` + `super.img` produced from a build |
| S5 ✅ | T1 | Unlock, TWRP, full partition backup | **user's go-ahead** (wipes tablet, trips Knox) | backups of §6/T1 partitions on the host, checksummed |
| S6 🟡 | T2 | Boot S2's kernel with a USB-gadget-shell initramfs, then port drivers in order | S1, S2, S5 | shell over USB on the tablet |
| S7 | T3 | First `aosp_gts7l` boot to PcSystemUI | S3, S4, S6 | HyprLauncher on the panel with touch |
| S8.. | T4-T7 | Rust HALs, tablet desktop, TWRP update zip, later items | S7 | per §6 |

Group A (now, in parallel): S1, S2, S3. Then S4. S5 waits for the user. S6 and S7 follow.

## 9. Product scaffolding (S3)

`aosp-device/gts7l/` holds the `aosp_gts7l` product (`lunch aosp_gts7l-cp2a-userdebug`):

| File | What |
|---|---|
| `aosp_gts7l.mk` | arm64 64-bit-only generic system + handheld/telephony system_ext + aosp_product, handheld vendor; `desktop.mk` with `PC_DESKTOP_VARIANT := tablet`, `hypr.mk`; drm_hwcomposer APEX, minigbm AIDL allocator + stable-C mapper; Mesa from `device/android-pc/gts7l-mesa` when present; software KeyMint/gatekeeper; kernel `Image.gz` and DTB from `device/android-pc/gts7l-kernel` (copied from `out/gts7l/` by `tools/aosp-device-link.sh`) or `prebuilt/kernel-placeholder` |
| `BoardConfig.mk` | Soong-only build (set in `aosp_gts7l.mk`; with Kati the analysis exceeds the 20 GB cap), kona, armv8-2a-dotprod/cortex-a76, header v2 with the DTB section and stock offsets (boot 71303168 B), non-A/B, no recovery image, `super` 10171187200 B with one 10166992896 B group of system/system_ext/product/vendor (ext4), AVB off, SELinux permissive for bring-up (`GTS7L_SELINUX_PERMISSIVE`) |
| `fstab.gts7l` | logical partitions (first-stage mount), metadata, userdata unencrypted (f2fs, ext4), apnhlos/modem vfat read-only, efs/sec_efs/persist read-only |
| `init.gts7l.rc`, `ueventd.gts7l.rc` | modules, `mount_all`, schedutil; firmware directories, backlight |
| `firmware/init.gts7l.firmware.rc` | `/mnt/vendor/firmware/gts7l/{modem,apnhlos,vendor}` links into the partitions; the kernel loads from there (`firmware_class.path`) and ueventd falls back to it |
| `sepolicy/` | firmware/efs mount types, block devices, the link tree |
| `hals.list`, `hals.mk` | Rust HALs of the tablet: health, power, thermal, light |

Each `hals/<name>/hal.mk` now only adds packages (any product); `hals/<name>/hal-pc.mk` holds the
PC product's Cuttlefish switches and PC-only files (health, light, thermal, power, audio).
`aosp_pc_x86_64.mk` reads both for every HAL, so its package list is unchanged; `aosp_gts7l.mk`
reads only `hal.mk` of the HALs in `hals.list` and inherits nothing of Cuttlefish.
Checked 2026-11-23: `m nothing` passes for `aosp_gts7l-cp2a-userdebug` and for the PC product,
whose dumpvars output (packages, copy files, overlays, properties, sepolicy dirs) is
byte-identical before and after the split; the four HALs of `hals.list` build for arm64
(they have no x86-only code; the power HAL only finds no `intel_pstate`). `hals/nvgpu`'s
`vulkan.nvidia` is now x86_64-only like `nvglibc`, so arm64 analysis does not trip on it.

Open TODOs:

- S1 data is in (super and boot sizes, header v2 and offsets, docs/gts7l-inventory.md); still
  open: the userdata file system in `fstab.gts7l`, which partition holds each firmware file.
- Device firmware: done, §13 (`gts7l_fw` partition, `tools/gts7l-firmware.sh`).
- S2/S6: the kernel needs ext4, f2fs, vfat; check `androidboot.boot_devices=soc@0/1d84000.ufshc` and
  `androidboot.usbcontroller=a600000.usb`.
- T3: Mesa freedreno/Turnip is done (`tools/gts7l-mesa.sh`, §14); minigbm AIDL
  allocator/mapper with the msm backend; power HAL
  on cpufreq/devfreq (it only knows `intel_pstate`, hints are ignored without it).
- S4: `boot.img` packed with the stock offsets (the product is Soong-only, as the PC one is, and
  Soong's boot.img ignores `BOARD_MKBOOTIMG_ARGS`), `super.img`, disabled `vbmeta`.
- S7: sepolicy compiled and checked on the device, then enforcing; density/orientation.

## 10. Images (S4)

`tools/gts7l-image.sh` builds system, system_ext, product, vendor and the generated ramdisk
(one step at a time, under the shared lock) and packs `out/gts7l/images/` of the main checkout:
`boot.img` (header v2, `Image.gz`, ramdisk + `fstab.gts7l`, gts7l DTB, stock offsets),
`super.img` (sparse, 10171187200 B, group `gts7l_dynamic_partitions`), `vbmeta.img` (flags 3),
`dtbo.img` (zeroed) and `AP_gts7l-<build>.tar.md5` for Odin's AP slot (those four images only;
userdata, efs and firmware partitions stay). `tools/gts7l-image.sh pack` repacks without
building. The script and the build wrappers run from a git worktree: device files from the
worktree, `aosp/` and `out/` from the main checkout.

First build 2026-11-23 (`eng.caoanh.20261123.1606`): system 861 MB, system_ext 215 MB, product
313 MB, vendor 44 MB; super.img 1.4 GB sparse; Odin tar 969 MB.

Soong-only quirks found on the way: the generated `boot.img` is GKI-style with no ramdisk; the
generated ramdisk (`aosp_gts7l_generated_ramdisk_image`, no phony target) drops ramdisk
`PRODUCT_COPY_FILES`, so the script appends `fstab.gts7l`; nothing is staged under
`$PRODUCT_OUT/system`, so build props are read from `system.img`.

Not in this image yet: panel/touch drivers (S6). Mesa (§14) is in vendor, and the device
firmware (§13) goes into `super.img` as `gts7l_fw` when `tools/gts7l-firmware.sh` has made it.
It is the first-boot test image for S6/S7,
flashed only after S5.

## 11. Unlock and backup (S5, 2026-11-23)

- Bootloader unlocked from the Download-mode warning screen (long press Volume Up). The first try
  only entered Download mode: `OEM LOCK : ON (U)` and Odin's `FAIL! Auth` ("Custom Binary Blocked
  By OEM Lock"); after the real unlock the screen shows `OEM LOCK : OFF (U)`. No `KG STATE` line,
  `FRP LOCK : OFF`.
- Flashing from Linux with [samloader-rs](https://github.com/topjohnwu/samloader-rs) built from
  source (`samloader flash --no-reboot -p VBMETA ... -p RECOVERY ...`); the PIT is in
  `gts7l-stock/s5/gts7l.pit`. Partition names in the PIT: `VBMETA`, `RECOVERY`, `BOOT`, `SUPER`, `DTBO`.
- `vbmeta`: ours (`out/gts7l/images/vbmeta.img`, unsigned, flags 3, rollback index 0); ABL
  accepts it once unlocked (verified boot state `orange`).
- `recovery`: no TWRP exists for gts7l, so the LineageOS 20261117 gts7l recovery is used as a tool
  only (root adb). It stays until our own recovery replaces it (T6).
- `tools/gts7l-backup.sh`: 72 partitions (all but userdata, super, cache) read with dd and their
  SHA-256 compared on the tablet and the host: all OK, in `gts7l-backup/20261123-2230/` (main
  checkout root, gitignored, read-only, `SHA256SUMS`). Keep a second copy off this machine.

## 12. First mainline boot (S6, 2026-11-23)

`tools/gts7l-bringup.sh BUSYBOX` packs `out/gts7l/bringup/boot.img`: header v1, page 2048, base
0x10000000, `Image.gz` + gts7l DTB, a busybox initramfs (`aosp-device/gts7l/bringup/init`) with
`usbroute` (Rust, MAX77705 USB data switch) and a configfs gadget: ACM serial + NCM
(`172.16.42.1`, telnet). It never mounts UFS. Busybox: Debian `busybox-static` 1.38.0 arm64.

Flashing from the recovery's root adb, as on gts7xl-mainline: zero `boot`, dd the image, read
back and compare SHA-256; zero the first 4 KiB of `dtbo`; clear byte 0 of `param`.
**Rebooting from the recovery with `adb reboot` boots the recovery again** (ABL passes
`androidboot.boot_recovery=1`; the recovery's 4.19 kernel sets the flag on its way down). A sysrq
reboot (`echo b > /proc/sysrq-trigger`) after clearing `param` boots `boot`.

Result: `Linux 7.3.0-gts7l` up, gadget on the host 12 s after reset (host side: NetworkManager
connection `gts7l-bringup`, 172.16.42.2/24 on the NCM interface; `/dev/ttyACM0` needs the `uucp`
group). Stable, no pstore records. Seen:

| Works | Not yet |
|---|---|
| 8 CPUs with cpufreq, 5.5 GiB RAM, 25 thermal zones | remoteprocs (ADSP/CDSP/SLPI): none registered, no firmware in the initramfs |
| UFS: sda-sdd, 82 partitions | PCIe (QCA6390 Wi-Fi): `qcom-pcie: cannot initialize host` (later: the pwrctrl module was missing, §23) |
| USB gadget (DWC3 peripheral) after `usbroute` | display: `msm_dpu` binds (DP only), DSI and the NT36523 panel are off, no simpledrm/fbdev |
| Book Cover keyboard, touchpad, tablet-mode switch (STM32 pogo, i2c-9) | touch (Novatek, i2c-5 0x62): node disabled in the DTS (driver since §17) |
| power key, volume down (resin), gpio-keys, regulator haptics | S Pen (i2c-17 0x56): deferred on `spen-3v3-regulator`, GPIO from the S7+ wiring |
| MAX77705 charger and Type-C, CS35L41 x4 (i2c-11), PS5169 (i2c-14) probed | `lcd-buck-regulator`: GPIO from the S7+ wiring; fuel gauge deferred (`max17042: temp channel`) |

Raw logs: `gts7l-stock/s6/dmesg-1.txt`, `gts7l-stock/s6/survey-1.txt`. Next in S6: the DTS GPIOs
from the stock dtbo (lcd buck, S Pen 3.3 V), PCIe/Wi-Fi, then the NT36523 panel driver and touch.

### Panel bring-up status (2026-11-23, kernel #6)

Patches 0095 (NT36523 entry for the CSOT PPA957DB1 panel, stock on-commands as a table, DCS
backlight 4..462) and 0096 (DTS: S Pen supply from pm8150 L13 at 3.008 V instead of GPIO 93, which
is the LCD bias buck; DSI0/DSI1 and both C-PHYs enabled). 0097-0099 are DEBUG switches in
`/sys/module/panel_novatek_nt36523/parameters` (`skip_reset`, `skip_init`, `skip_disable`,
`cmd_hs`, `init_limit`, `init_dsi`), applied on the next fbdev blank/unblank; drop them once
the panel works. `tools/gts7l-netflash.sh` writes a boot image from the running bring-up
shell over the NCM link and reboots into it (no recovery round trip).

- S Pen (Wacom W90xx) probes; the LCD buck regulator probes.
- DSI: both hosts bound, connector 1600x2560 connected, clocks as stock (VCO 997.96 MHz,
  pclk 285.13 MHz, byte 142.57 MHz, DSI1 from DSI0's PLL), no DPU underruns.
- With the bootloader's panel state kept (no reset, no init): the panel shows our frames,
  but only on the DSI0 half and only the first ~100-150 lines of each frame; below that the
  panel repeats garbage lines. The DSI1 half stays black. Writing noise to `/dev/fb0` changes
  the top lines, so video reaches the panel.
- Full reset + stock init: black, backlight off. The init tests with blank/unblank were
  invalid until `skip_disable` (disable sent display off + sleep in).
- Suspects: C-PHY signal tuning that the stock DT sets and mainline does not
  (`samsung,phy_vreg_ctrl_0`, `phy_ctrl2`, `phy_offset_{top,mid,bot}_ctrl`,
  `phy_str_swi_cal_sel_ctrl`, stock phy-timings `[00 24 0a 0a 11 3e 0d 1e 0a 02 04 00 1e 1a]`),
  `DSI PLL(0) lock failed` at PHY probe, and DSI1 never starting.

Photos: `gts7l-stock/s6/panel-test1.jpg`, `panel-k6.jpg`, `panel-pattern.jpg`.

Kernel #7 (patch 0100, DEBUG: stock Samsung C-PHY analog values `vreg_ctrl_0 0x50`,
rescode offsets top/bot/mid `0x1f`, `str_swi_cal_sel 0x04`, `ctrl_2 0x64`, module parameters
`/sys/module/msm/parameters/cphy_*`): the 4-quadrant test pattern shows the right colours and
orientation (portrait top-left = red "1", yellow border) on the DSI0 half. The left ~40 px are
right on every line, the full line width only for the first ~150 lines; the rest of each line
turns white. DSI1 half still black. Next: the stock PHY timings instead of mainline's computed
ones, burst vs. non-burst video, then DSI1. Photo: `gts7l-stock/s6/panel-pattern-k7.jpg`.

### Panel bring-up, kernels #8-#10 (2026-11-24, night run)

**Nothing in this section was verified on the screen.** The webcam (`/dev/video0`) showed the
user and then a dark room, never the tablet, so every picture result below is unverified; the
checks were made over the USB shell (kernel log, DSI/PHY registers, DCS reads).

Kernel #8 (patch 0102 now, DEBUG), built with `CONFIG_DEVMEM=y` added to the fragment by hand
(not committed; `busybox devmem` needs it), plus
- `/sys/module/msm/parameters/cphy_timing`: the 14 stock phy-timing bytes for the C-PHY
  `TIMING_CTRL` registers (bytes 12/13 to the host's `CLKOUT_TIMING_CTRL`, as downstream);
- `/sys/module/msm/parameters/dbg_flags_{set,clear}`: `MIPI_DSI_MODE_*` bits forced in
  `dsi_ctrl_enable()` (burst/sync pulse/`NO_HSA/HBP/HFP`/`CLOCK_NON_CONTINUOUS`/LPM);
- `/sys/module/panel_novatek_nt36523/parameters/dcs_read` (`echo 0x0a > ...`): reads a DCS
  register over each link and logs it.

Findings (bootloader panel state kept, computed timings):
- Mainline's C-PHY timings at 997.96 Msym/s: `hs_exit 39, clk_pre 43, clk_prepare 10,
  clk_post 26, hs_rqst 11`; stock writes `hs_exit 0x11, 0x3e, 0x0d, 0x1e, 0x0a` (TIMING_CTRL_4..8)
  and `CLKOUT_TIMING_CTRL` 0x1e/0x1a.
- Link budget: the byte clock (142.57 MHz, 16 bits x 3 trios = 6 bytes per cycle) carries exactly
  the pixel rate (285.13 MHz x 3 bytes) including blanking: a line is 458 byte clocks, the
  800-pixel payload 400, leaving 58. Both timing sets need about 130 byte clocks for an HS
  exit/entry, so the link cannot drop to LP inside a line in either case; the timings can only
  matter at frame boundaries. This weakens the "per-line LP overhead" explanation of the
  ~150-good-lines symptom.
- Both DSI controllers are programmed alike and match the stock mode per link: active 800x2560,
  h total 916 (HSA 2, HBP 30, HFP 84), v total 2594 (VSA 1, VBP 7, VFP 26), `VID_CFG0 0x9230`
  (burst, RGB888, BLLP/EOF-BLLP LP), `CPHY_MODE_CTRL 1`, lanes 0-2 out of stop state (HS), no
  FIFO under/overflow, no ACK errors, `LANE_CTRL` with the clock-lane HS force request
  (continuous clock; stock is non-continuous). DSI1's `STATUS0` has bit 13 set, DSI0's not.
- DCS reads: DSI1 answers (`0x0a` = `0x9e`: booster on, sleep out, normal mode, display on;
  `0x0e` = `0x80`; `0x05` error count 1 at boot, then 0). DSI0 reads return no data (also the
  backlight's `actual_brightness`), so on this panel only the DSI1 port answers reads: DSI1's
  link works in LP and BTA, its black half is a video-path problem.
- PHY common registers differ between the links only in `CLK_CFG0/1` (0x10/0x14) and 0x3c, as
  expected for the slave PLL.

Hazards found:
- Reading the DPU `INTF_1` registers (0x0ae6a800) with `devmem` rebooted the tablet.
- Kernel #9 dumped the bootloader's DSI/PHY/INTF registers from the first DSI PHY probe (guarded
  by the dispcc `CBCR` CLK_OFF bits of the AHB and MDP clocks). It never came back: no USB
  device since 00:04:45, so the tablet hangs or boot-loops in the early boot and needs a
  person. The dump code is not in the series (`gts7l-stock/s6/k9-bootloader-dump.diff`).

**Recovery (needs the user):** force a restart (Power + Volume Down, ~7 s), enter the
recovery (LineageOS, root adb) or Download mode, and write `gts7l-stock/s6/boot-k10-good.img`
(kernel #10: the code and config of the tested kernel #8, 16314368 bytes, SHA-256
`1bbd9e45a204868a...`) to `boot` as in section 12 (zero
`boot`, dd, compare SHA-256, clear byte 0 of `param`, sysrq reboot), or from Download mode with
`samloader flash -p BOOT`. Then `tools/gts7l-netflash.sh` works again.

Series after this run:
- 0100 (clean): `drm/msm/dsi/phy: 7nm` reads optional `qcom,cphy-{vreg-ctrl-0,ctrl-2,
  str-swi-cal-sel,rescode-offset-{top,bot,mid}}` from the PHY node (binding updated) and uses
  them in C-PHY mode; 0101 (clean): the stock values in the gts7l DTS for both PHYs. Same
  register values as the old DEBUG 0100 (kernel #7, verified on screen: right colours), but
  the clean build itself (#11, `gts7l-stock/s6/boot-k11-untested.img`, also the current
  `out/gts7l/bringup/boot.img`) was never booted: flash `boot-k10-good.img` first.
- 0097-0099 and 0102 stay DEBUG: the panel does not work from a cold reset yet, so there are
  no verified values to turn them into clean patches.

Next, once the tablet is back and the webcam sees it:
1. `echo 0,0x24,0x0a,0x0a,0x11,0x3e,0x0d,0x1e,0x0a,0x02,0x04,0x00,0x1e,0x1a >
   /sys/module/msm/parameters/cphy_timing`, blank/unblank (with `skip_disable`), photo.
2. `dbg_flags_set=0x400` (non-continuous clock, as stock), then sync-pulse/sync-event modes
   (`dbg_flags_clear=0x2`, `dbg_flags_set=0x4`), each with a photo.
3. DSI1 black: compare the DPU INTF_2/CTL setup with the bootloader's (read it safely: from
   the DPU driver after it takes its clocks, not with `devmem`), and check that the panel's
   second port gets video at all (DSI1 `STATUS0` bit 13).

## 13. Device firmware (`gts7l_fw`)

The co-processors need firmware that is Samsung/Qualcomm/Cirrus-signed and must never go into
git. The tablet holds it in three places: `apnhlos` (vfat: ADSP, CDSP, SLPI, Venus, GPU zap,
IPA), `modem` (the X55) and the stock `vendor` in `super`. Our `super` replaces that vendor,
which had the only copies of the GPU microcode (`a650_sqe.fw`, `a650_gmu.bin`), the QCA6390
Wi-Fi (`qca6390/*`) and Bluetooth (`htbtfw20.tlv`, `htnv20.bin`) firmware and the CS35L41
speaker-protection firmware.

**Where it lives: a `gts7l_fw` logical partition in `super`**, ext4, read-only, about 11 MiB,
mounted at `/mnt/vendor/firmware` (`fstab.gts7l`, `wait,logical,nofail`). Why:

- Updates stay userdata-safe: every update rewrites `super` whole (Odin AP or the netflash
  path), and `gts7l_fw` is packed into it each time, so the firmware always matches the
  image and never depends on what `/data` holds. `userdata`, `efs`, `persist` and the firmware
  partitions are never written.
- A copy on `/data` at first boot has no source once our `super` is flashed (the stock
  vendor is gone from the tablet), and a factory reset would lose it. `persist` is Samsung's
  sensor calibration (32 MiB) and stays read-only.
- No first-boot logic: first-stage init maps every logical partition of `super`, so
  `mount_all` mounts `gts7l_fw` like any partition.
- The bring-up initramfs cannot map `super` (no dm-linear in busybox), so it gets the same
  tree as real files (`tools/gts7l-bringup.sh --firmware`, `/lib/firmware`, ~23 MB gzip; the
  boot image stays under 40 of the 68 MiB of `boot`).

The cost: `super.img` and the Odin tar now contain this tablet's firmware. They are built and
kept on this host only and are never published (`out/` is gitignored).

**`tools/gts7l-firmware.sh`** reads only host copies of the tablet's own data, checked against
their checksums: `gts7l-backup/<latest>/` (S5: `apnhlos.img`, `sec_efs.img`; `modem.img` and
`dsp.img` only listed), the stock `vendor.img` of the `T875XXS8DXH1` Odin package
(`gts7l-stock/ap/super/vendor.img`) and the kernel's DTB. Output in `out/gts7l/firmware/`:
`tree/` (real files), `gts7l_fw.img`, `MANIFEST.tsv` (path, size, sha256, source, driver, form),
`SHA256SUMS`, `SOURCES`, `partitions/{modem,dsp}.txt`. Names are the ones the kernel requests:

| Path | Source | Driver |
|---|---|---|
| `qcom/sm8250/gts7xl/{adsp,cdsp,slpi}.mbn` + `.bNN`, `*.jsn` | apnhlos `<dsp>.mdt`, segments, PD maps | `qcom_q6v5_pas`; pd-mapper (userspace) |
| `qcom/sm8250/gts7xl/venus.mbn` + `.bNN` | apnhlos `venus.*` | `qcom_iris` |
| `qcom/sm8250/a650_zap.mbn` + `.bNN` | apnhlos `a650_zap.*` | `msm` (zap shader) |
| `qcom/a650_sqe.fw`, `qcom/a650_gmu.bin` | vendor | `msm` (Adreno 650) |
| `ath11k/QCA6390/hw2.0/{amss,m3,board,regdb}.bin` | vendor `qca6390/{amss20.bin,m3.bin,bdwlan.elf,regdb.bin}` | `ath11k_pci` |
| `qca/htbtfw20.tlv`, `qca/htnv20.bin` | vendor | `btqca` (hci_uart) |
| `cirrus/cs35l41-dsp1-spk-prot.{wmfw,bin}` | vendor `cs35l40-spk-dsp1-spk-prot.*` | `snd-soc-cs35l41` (wm_adsp) |
| `cirrus/cs35l41-cal-11-00{40..43}.bin` | made from `sec_efs:/cirrus/*_cal*` (rdc, temp, vsc, isc; suffix per address from the stock DT: 40 `_r`, 41 none, 42 `_br`, 43 `_b`) | `snd-soc-cs35l41` (our calibration patch) |
| `ipa_fws.*`, `ipa_uc.*` | apnhlos (TZ rejects the vendor copies) | `ipa` (node not enabled yet) |

The remoteproc, Venus and zap names are read from the DTB's `firmware-name` properties, so the
layout follows the DTS (today it still uses the S7+'s `gts7xl/` directory). In `gts7l_fw.img`
the vendor-only and generated files are real files and the apnhlos ones are symlinks to
`/mnt/vendor/apnhlos/image/<file>`, so Android still reads those from the partition; the
script checks every manifest entry in the image. `gts7l/{apnhlos,modem,vendor}` links stay.
Not laid out: `modem` (X55 over MHI, T7) and `dsp` (FastRPC shared objects, userspace; no
fstab entry yet).

Android side: `firmware/init.gts7l.firmware.rc` writes `/mnt/vendor/firmware` to
`/sys/module/firmware_class/parameters/path` at early-init (the kernel's forced built-in
command line says `/vendor/firmware`), and `init.gts7l.rc` loads the kernel modules after
`mount_all --early`, so remoteproc, ath11k, cs35l41 and btqca find their firmware at probe.
`tools/gts7l-image.sh` adds `gts7l_fw` to `super.img` when the image exists
(`GTS7L_FIRMWARE=0` leaves it out).

```
tools/gts7l-firmware.sh                      # out/gts7l/firmware/
tools/gts7l-bringup.sh --firmware BUSYBOX    # bring-up boot.img with /lib/firmware
tools/gts7l-image.sh pack                    # super.img with gts7l_fw
```

## 14. GPU userspace: Mesa freedreno and Turnip (T3)

`tools/gts7l-mesa.sh` builds Mesa from AOSP 17's own `external/mesa3d` (26.1.0-devel) for
Android arm64: freedreno (gallium, EGL + GLES 1/2/3) and Turnip (Vulkan) on the msm KMD, with
a static libdrm from `external/libdrm` linked in. Output: `out/gts7l-mesa/prebuilt/` of the
main checkout, the stripped libraries plus a generated `Android.bp` (vendor
`cc_prebuilt_library_shared`); `tools/aosp-device-link.sh` copies it to
`aosp/device/android-pc/gts7l-mesa`, and `aosp_gts7l.mk` adds the packages and properties
when that `Android.bp` exists.

| On vendor (lib64) | |
|---|---|
| `egl/libEGL_mesa.so`, `egl/libGLESv1_CM_mesa.so`, `egl/libGLESv2_mesa.so` | `ro.hardware.egl=mesa` |
| `libgallium_dri.so` | the freedreno gallium driver the three link |
| `hw/vulkan.freedreno.so` | `ro.hardware.vulkan=freedreno`; Vulkan 1.3 / level 1 features declared |

Why not Soong: `external/mesa3d`'s `Android.bp` files are generated by meson2hermetic and
cover only lavapipe, zink and gfxstream; generating freedreno/Turnip ones would need that
meson fork and a patch set to the mirror. Mesa's `Android.mk` meson wrapper (LineageOS
`external/mesa`, used by gts7xl-mainline) needs Kati, and `aosp_gts7l` is Soong-only. So this
is Mesa's upstream Android route: meson cross build with the NDK (r30 from the host package
`android-ndk`, `/opt/android-ndk`, API 37) and `-Dandroid-stub=true`, whose stub libraries only
satisfy the link; at runtime the libraries bind to the platform's `liblog`, `libcutils`,
`libsync`, `libhardware`, `libnativewindow` and `libz` (nothing else is `NEEDED`; libc++ is
static). The script never writes into the AOSP tree (`--wrap-mode=nofallback`, no
`__pycache__`); build time about 5 minutes on the 8 E-cores.

Gralloc: Mesa built this way has no IMapper path, so `u_gralloc` reads buffers through the
CrOS gralloc0 `perform()`: the product installs `gralloc.minigbm` (found by libhardware via
`ro.hardware.gralloc=minigbm`) next to the AIDL allocator and stable-C mapper, all on minigbm's
generic backend (linear buffers). The msm backend for UBWC is still a TODO; Mesa needs no change
for it. SELinux labels for `/dev/dri` and the libraries (`same_process_hal_file`) are in
`sepolicy/file_contexts`.

Checked 2026-11-24: the Mesa modules and `gralloc.minigbm` build through Soong, `vendor.img`
(75 MB, was 44 MB) holds all five libraries, the properties and the Vulkan/GLES permission
files, and `tools/gts7l-image.sh pack` packs it into `super.img`. Not yet run on the device.

What the kernel and firmware must provide (S2/firmware session): the msm DRM driver with the
Adreno 650 GPU node enabled (one device: `card0` for KMS, `renderD128` for Mesa), the GPU's
`qcom,gmu` and zap-shader nodes, and the firmware `qcom/a650_sqe.fw`, `qcom/a650_gmu.bin` plus
the device's signed zap shader (the DTS `firmware-name`, from the stock vendor, never in git)
under the kernel's firmware path. Without the zap shader the GPU stays in secure mode and
`msm` fails to bring it up.

### Panel bring-up, kernels #10-#13 (2026-11-24 morning, verified on screen)

The tablet came back through the LineageOS recovery (`boot-k10-good.img` written to `boot` as in
section 12). Kernel #10 ran fine. From here on, every result was checked with a webcam photo.
The webcam is held by OBS, so the photos are grabs of OBS's preview
(`gts7l-stock/s6/pt/obscap`). They are in `gts7l-stock/s6/cam/`. The camera sees the tablet
in landscape, so the DSI0 half (portrait x 0-799) is the lower half of each photo.

| Test (kernel #10, bootloader panel state) | Result |
|---|---|
| Our test pattern, computed C-PHY timings | portrait rows 0-~160 right on the DSI0 half, the rest white; DSI1 half dark (`k10-bootstate-pattern.jpg`) |
| `cphy_timing` = stock bytes | no change (`k10-stock-phy-timings.jpg`) |
| `CLOCK_NON_CONTINUOUS` (as stock) | no change (`k10-noncont-clock.jpg`) |
| non-burst sync pulse | no picture at all (`k10-sync-pulse.jpg`) |
| non-burst sync event | as burst (`k10-sync-event.jpg`) |
| DSI1 PHY `CLK_CFG1` DSICLK_SEL 3, as on DSI0 | no change |
| `byte_intf` clocks / 2 (dispcc dividers 0x2128/0x2144) | slightly different garbage, not fixed (`k10-byteintf-div2.jpg`) |
| DSI controller test pattern generator | no checkered pattern; the panel decays to grey |
| DSI1 controller disabled | DSI0 half unchanged (`k10-dsi1-ctrl-off.jpg`) |
| stock init without reset (`skip_init=N`) | black, backlight off |

**Backlight bug, fixed (patch 0103, clean):** with `qcom,sync-dual-dsi`, msm only queues a
command sent to DSI0 and transmits it with the next DSI1 command. The nt36523 backlight wrote
to DSI0 only, so no brightness ever reached the panel. The stock init sets `51 00 00`, so
after the init the panel stayed dark. That was the "full reset + init: black" of kernel #6. Now
the brightness goes to both links and is read back from the first link that answers. Verified:
sysfs brightness 462 and 4 give clearly different screen brightness.

Kernel #13 (0103 + 0104 DEBUG `dcs_write`, built with `CONFIG_DEVMEM=y` by hand):
- **Cold reset + stock init now lights the panel** (`skip_reset=N skip_init=N`, blank/unblank):
  our frame, the same picture as with the bootloader state (`k13-cold-reset-init.jpg`).
  `0x0a` = `0x9e` afterwards.
- LP and HS DCS writes work: brightness 0 vs 0x1ce changes the photo's mean from 17 to 136.
- Measured with 20-line colour bands: exactly the first **~160 portrait lines** are right; from
  there on the DSI0 half is white (`k13-bands-160lines.png`). A solid colour makes the tail show
  wrong colours (blue becomes yellow/white), so data still arrives but is corrupted. The fault
  is deterministic and resets every frame.
- Both DSI controllers had `TIMEOUT_STATUS` = 1 (HS TX timeout): `HS_TIMER_CTRL` is 0xffff
  byte clocks = 460 µs ≈ 143 lines, and the link never returns to LP inside a frame (58 spare
  byte clocks per line). With the timer at resolution 0xf the status stays clear, but the picture
  is the same. `HS_TX_TO_STOP_EN` is off, so this timeout is not the cause.
- No effect either: `GLBL_HSTX_STR_CTRL_0` 0x00-0xff (`k13-hstx-sweep.jpg`), resync FIFO
  toggle (`RBUF_CTRL`), `HS_REQ_SEL_PHY` (`k13-hs-req-sel-phy.jpg`).
- The DPU is fine (debugfs `encoder-0/status`: both INTFs in video mode, no underruns; plane
  split 800+800 on SSPP 8/9).

Open:
- Why only ~160 lines arrive intact on DSI0, and why DSI1 never shows video. Only DSI1 answers
  reads, so DSI1 is probably the panel's primary port. If that port's video is not accepted, the
  panel may lose DSI0's data after a buffer of ~160 lines. The per-lane PHY registers (0xae94600
  and 0xae96600, 0x280 bytes) are identical on both links, LP RX enabled on lane 0 of both. Next:
  get the bootloader's DSI/PHY registers in a safe way (from the
  recovery's 4.19 kernel while it drives the panel, or from the DSI driver after it takes its
  clocks, never at PHY probe).
- 0097-0099, 0102, 0104 stay DEBUG. Clean: 0100/0101 (C-PHY tuning from DT) and 0103 (backlight).

The tablet runs kernel #13 (`gts7l-stock/s6/boot-k13.img`, SHA-256 `993fdd5ec1545d0c...`,
booted and tested). `boot-k10-good.img` stays the fallback.

## 15. First Android image: reachable without the screen (S7)

The panel shows only part of a picture, so the first `aosp_gts7l` boots are debugged over USB
alone. What the image and the flash path provide:

**Reachability in Android** (`init.gts7l.usb.rc`, `bringup/usbroute/`):

- `usbroute` is also a Soong `rust_binary` (`/vendor/bin/usbroute`, same source as the
  bring-up's cargo build). `gts7l-usb.sh` (vendor, domain `gts7l_usb`) runs it at `on init`,
  retrying for 30 s while the MAX77705 probes; without it the host never sees the gadget.
- configfs gadget `g1` on `a600000.usb` (`sys.usb.controller`, from `ro.boot.usbcontroller`),
  `sys.usb.configfs=1`, FunctionFS for adbd at `/dev/usb-ffs/adb`; AOSP's
  `init.usb.configfs.rc` binds it when adbd is ready. `persist.sys.usb.config=adb`,
  `ro.adb.secure=0` (userdebug, `verifiedbootstate=orange`: no key confirmation on a screen
  nobody sees), `service.adb.tcp.port=5555`.
- Two more functions stay in the configuration as `f8`/`f9` (the stock triggers only touch
  `f1`-`f3`), in the bring-up image's order so the host's interface is again
  `enp0s20f0u1i2` and the NetworkManager connection `gts7l-bringup` comes up by itself:
  `acm.gs8`, a root shell on the host's `/dev/ttyACM0` even without adbd
  (`vendor.gts7l-console`), and `ncm.gs9` with `172.16.42.1/24` (`adb connect
  172.16.42.1:5555`). If adbd has not bound the gadget after 90 s, `gts7l-usb.sh` binds it
  with ACM + NCM alone.
- USB IDs: Android `18d1:4ee7` (serial = the bootloader's `androidboot.serialno`), the
  bring-up shell `1d6b:0104`.

**Debugging** (`tools/gts7l-bringup.sh`, kernel 0105):

- The kernel forces its built-in command line (`CONFIG_CMDLINE_FORCE`), which carries
  `androidboot.init_fatal_reboot_target=recovery`, `androidboot.selinux=permissive`,
  `printk.devkmsg=on`; `BOARD_KERNEL_CMDLINE` lists the same values and
  `tools/gts7l-image.sh` checks the built-in one.
- `recovery.img` is the bring-up image with the firmware tree (`GTS7L_BRINGUP_OUT=
  out/gts7l/recovery tools/gts7l-bringup.sh --firmware BUSYBOX`). An init failure reboots
  there (IMEM reason `0x77665502`): telnet `172.16.42.1`, and `/sys/fs/pstore` holds the
  previous boot. The shell logs the list of records to the kernel log at start.
- pstore: ramoops at `0x9fa00000` (`sm8250-samsung-common.dtsi`): `console-ramoops-0`
  (256 KiB of kernel console, enabled whatever `console=` says), `pmsg-ramoops-0` (256 KiB:
  liblog writes every log buffer to `/dev/pmsg0` on a debuggable build; read with
  `logcat -L` on Android, or `strings` in the bring-up shell), `dmesg-ramoops-N` on a panic.
- Patch 0105 adds `mode-normal = <0x77665501>` (stock's value) to the IMEM reboot-mode, so a
  plain `reboot` after a recovery boot does not leave the stale recovery reason behind. Only
  `reboot`/`reboot -f` run the notifier, sysrq `b` does not. Unverified: whether ABL also
  keeps the PON spare register's recovery bit (`&pon mode-recovery = 1`, never cleared by a
  normal reboot); if a reboot from the recovery shell goes back to recovery, that is why.
- SELinux stays permissive (`GTS7L_SELINUX_PERMISSIVE`); `sepolicy/gts7l_usb.te` covers the
  USB script for later.

**Data**: Samsung's `userdata` is f2fs with Samsung's file-based encryption, unusable
without its TrustZone keys. `tools/gts7l-android-flash.sh` zeroes its first 16 MiB and all of
`metadata` (Samsung's encryption metadata for it); `mount_all` finds no superblock
(`partition_wiped`) on the `formattable` entries and formats them: userdata as f2fs with
`/system/bin/make_f2fs` (first matching line of `fstab.gts7l`), metadata as ext4 with
`/system/bin/mke2fs`; first-stage mount skips the unformatted metadata (`formattable`).
**Flashing therefore wipes `/data`.** That is fine now: it holds nothing since the unlock wipe
(S5). Later updates must not run this tool; they will need a path that keeps `userdata`.

**Flashing** from the host while the tablet runs the bring-up shell (from boot or recovery):

```
tools/gts7l-kernel.sh                                   # out/gts7l/
GTS7L_BRINGUP_OUT=out/gts7l/recovery tools/gts7l-bringup.sh --firmware BUSYBOX
tools/gts7l-image.sh                                    # out/gts7l/images/, CHECK.txt
tools/gts7l-android-flash.sh                            # asks for 'flash'; --yes skips
```

`tools/gts7l-android-flash.sh` first checks `SHA256SUMS`, the bring-up kernel, and every
partition's name (`PARTNAME` in sysfs) and size against its table (`boot` sda23, `recovery`
sda24, `super` sda29, `userdata` sda37, `metadata` sda28, `dtbo` sda22, `param` sda10; `vbmeta`
sdd25 only read: flags must be 3) and writes nothing if one differs. Then: `super` expanded
from the sparse image on the host while it streams (simg2img cannot write to a pipe; about
830 MB after `gzip -1`), `nc` + `gunzip` + `dd` on the tablet, SHA-256 of all 10171187200
bytes read back; `boot` and `recovery` like `tools/gts7l-netflash.sh` (pushed to `/tmp`,
partition zeroed, written, range read back); `userdata`/`metadata`/`dtbo` headers and `param`
byte 0 zeroed and read back; `reboot -f`. It then waits up to 10 min for Android's gadget
(`18d1:4ee7`) or the bring-up shell coming back (Android failed, see pstore). efs, sec_efs,
persist, modem*, apnhlos, dsp and the bootloader/firmware partitions are never written.

First build 2026-11-24 (`eng.caoanh.20261124.0735`, commit of this section): kernel 7.3.0-gts7l
from the series with 0105 (committed fragment: no `CONFIG_DEVMEM`), `boot.img` 16924672 B
(header v2), `recovery.img` 39430144 B (header v1, 111 firmware files), `super.img` 1.5 GB
sparse with system, system_ext, product, vendor, gts7l_fw; all checks of
`tools/gts7l-image.sh` pass (`out/gts7l/images/CHECK.txt`). With `J_BIG=3` the system.img step
was OOM-killed under the 20 GB cap (parallel R8/metalava), so `tools/gts7l-image.sh` now builds
the big images with one job (system.img ~17 min). Not yet run on the tablet.

Risks for the first boot: `init.gts7l.rc` modprobes all 1114 modules of `modules.load` at
`on fs` (slow, and one bad module can hang it; pstore shows where); first boot formats the
107 GiB userdata; ABL's handling of the PON recovery bit (above).

## 16. Android first boot (S7)

Every attempt to boot `aosp_gts7l` on the tablet, flashed with `tools/gts7l-android-flash.sh`
from the bring-up shell (§15). The screen is not used: everything below was read over USB.

**Reading the tablet without adb.** Android's gadget keeps the bring-up shell's ACM function
(`f8`), so a root shell is on the host's `/dev/ttyACM0` (group `uucp`; `sudo setfacl -m
u:$USER:rw /dev/ttyACM0` if the user is not in it). The shell's `PATH` is the vendor one: call
`/system/bin/logcat` by its full path. `dmesg` is useless with SELinux permissive: the avc
denials overwrite the kernel ring buffer within seconds; `logcat -b kernel` keeps the early
kernel messages.

### Attempt 1 (2026-11-24, build `eng.caoanh.20261124.0735`)

Flash: all checks and read-backs OK (super 10171187200 B streamed in 61 s). After the reboot
the host saw `18d1:4ee7` ("android-pc Galaxy Tab S7 LTE") within the tool's wait, so first-stage
mount, `mount_all`, the userdata/metadata formats (f2fs on `sda37`, ext4 on `sda28`) and the
vendor init all worked. The gadget had only ACM + NCM (the `gts7l-usb.sh` fallback): adbd ran
but never bound. Up 4 min, `sys.boot_completed` unset. Found:

| Problem | Cause | Fix |
|---|---|---|
| No adb on USB | `init.gts7l.usb.rc` mounted FunctionFS before `mkdir functions/ffs.adb`; FunctionFS finds its device by the function's name, so the mount failed and `/dev/usb-ffs/adb` stayed empty | mount after the `mkdir` |
| SurfaceFlinger aborts: `no suitable EGLConfig found` | Mesa: `get_param failed! -6`; kernel: `a650 SQE ucode is too old. Have version 93 need at least 95`. The only `a650_sqe.fw` the tablet has is Samsung's 0.93; mainline refuses anything older than 0.95 for a650 (CP security fixes), so the GPU never loads | kernel patch 0106: warn and use 0.93 (linux-firmware's newer SQE is the cleaner fix; not on this host) |
| `vendor.graphics.allocator` never starts | `allocator-service.minigbm` labelled `vendor_file`: init refuses a service with no domain transition even in permissive mode | `hal_graphics_allocator_default_exec` in `file_contexts` |
| drm_hwcomposer on the wrong node | the msm card is `/dev/dri/card1` (card0 does not exist), the product set `card0`; the `card%` pattern stops at the first missing card | `vendor.hwc.drm.device=/dev/dri/card1` |
| audioserver: SIGSEGV in `AudioFlinger::onFirstRef` every few seconds | no audio HAL in the image | AOSP's default AIDL audio + effects HALs (`com.android.hardware.audio`), as on Cuttlefish |
| zygote, netd restarting | zygote follows SurfaceFlinger's restarts | (from the fixes above) |

About 6 min after boot the ACM shell and NCM stopped answering while the USB device stayed
enumerated (no reboot, no re-enumeration): the tablet hung.
The kernel was still alive (the NCM interface answered ARP) but nothing let us in: the ACM
shell stopped reading and writing, adbd's TCP port 5555 and ICMP were dropped (netd, which was
restarting, had left its firewall chains in place), and nothing reboots an Android that is
merely stuck. pstore of this boot can be read only after a reset that keeps RAM.

**Recovery from this state (needs a person):**

1. Hold **Power + Volume Down** for about 7 s until the screen goes off (forced restart).
2. Immediately hold **Volume Up + Power** until the tablet boots: that starts the `recovery`
   partition, which is now our bring-up shell (§15), and the host sees `1d6b:0104` and
   `telnet 172.16.42.1` answers within ~15 s.
   (If step 2 is missed, the tablet boots the attempt-1 Android again; that is also fine: its
   ACM root shell answers for a few minutes, enough for `reboot recovery`.)
3. From the worktree: `tools/gts7l-android-flash.sh --yes` (first read `/sys/fs/pstore` in the
   bring-up shell for attempt 1's last console).

### Attempt 2 (2026-11-24, build `eng.caoanh.20261124.0823`)

Kernel with patch 0106; vendor with attempt 1's fixes. After the person's reset (10:24) the
tablet came up in the bring-up shell twice (a second reset a minute later). Both boots had an
empty `/sys/fs/pstore`, so attempt 1's hang left no record.

Flash: all checks and read-backs OK. **adb came up over USB** (`<serial> device`) about 40 s
after the reboot, so the FunctionFS fix works. `sys.boot_completed` was still unset:

| Problem | Cause | Fix |
|---|---|---|
| `vendor.graphics.allocator` exits with status 1 at every start: `Failed to initialize driver` | minigbm was built with its generic backend, whose list has no `msm` entry, so `drv_create` found no backend for the card's driver name. The service now starts (the label fix works) | `$(call soong_config_set,minigbm,platform,msm)`: every minigbm module of this product (allocator, mapper, gralloc0) gets `DRV_MSM` |
| SurfaceFlinger, zygote and system_server restart every ~5 s (`boot_progress_start` loops) | SurfaceFlinger: `Failed to initialize driver` from gralloc.minigbm (same generic backend), and the allocator it waits for never registers | (same fix) |

Everything else came up. The GPU loaded Samsung's SQE with patch 0106's warning (`a650 SQE
ucode 93 is older than 95 ... using it anyway`), then the GMU 2.1.8 and the zap shader.
drm_hwcomposer runs on `card1`. The audio HALs run, and audioserver no longer crashes: init
only kills it along with SurfaceFlinger's restarts. netd and vold came up too.

### Attempt 3 (2026-11-24, build `eng.caoanh.20261124.1032`)

minigbm built with `DRV_MSM`. The tablet was still running attempt 2. `adb reboot recovery` did
nothing: adbd's shell is uid 2000, and `sys.powerctl` needs root. It went to the bring-up shell
through the ACM root shell (`setprop sys.powerctl reboot,recovery`).

The first flash reached super's read-back (super written in 56 s) when the tablet dropped off
USB and showed Samsung's "Downloading" screen. The person brought it back with Power + Volume
Down, then Volume Up + Power, and pstore was empty again. The second flash was all OK.

What came up: adb about 40 s after the reboot, the minigbm allocator, drm_hwcomposer and
SurfaceFlinger. All three stayed up with no restarts. system_server got to `pms_ready`, but
`sys.boot_completed` stayed unset:

| Problem | Cause | Fix |
|---|---|---|
| system_server killed by its watchdog every ~90 s: `Blocked in handler on main thread (main) for 66s` in `AudioSystem.isMicrophoneMuted` from `AudioService.<init>` | `/vendor/etc/audio_policy_configuration.xml` is missing. `audio_policy_config_vendor_1.mk` installs only the files it includes (r_submix, volumes, surround). The default AIDL HAL builds its modules from that file, so it registered only `IConfig`, with no `IModule/default`. audioserver waited for the module forever (`Waited one second for android.hardware.audio.core.IModule/default`). | install AOSP's generic `audio_policy_configuration.xml` (primary + r_submix) and `primary_audio_policy_configuration.xml` |

### Attempt 4 (build `eng.caoanh.20261124.1108`, not flashed)

The two files were added as `PRODUCT_PACKAGES`, and the build ended without them in
`vendor.img`. The names are ambiguous: Cuttlefish's auto targets define prebuilt modules with
the same names (`audio_policy_configuration.xml`), so the generated vendor image left
frameworks/av's out without an error. Fix: `PRODUCT_COPY_FILES`.

### Attempt 5 (2026-11-24, build `eng.caoanh.20261124.1117`)

**Getting to the bring-up shell.** `setprop sys.powerctl reboot,recovery` (from the ACM root
shell) did nothing. init logged `Failed to set bootloader message: failed to find /misc
partition` and dropped the reboot, because `fstab.gts7l` had no `/misc` line. A forced restart
with the keys came back into Android, since the recovery key combination was missed. What worked:

1. From the ACM root shell, write the bootloader message by hand:
   `printf boot-recovery | dd of=/dev/block/sda13 conv=notrunc` (misc).
2. Reboot with `setprop sys.powerctl reboot`. ABL honours the message and started recovery.
3. In the bring-up shell, zero misc's first 32 bytes again before going back to Android.

Fixes: a `/misc` line in `fstab.gts7l`, and `tools/gts7l-android-flash.sh` now clears misc's
command before its reboot.

Flash: all OK. The audio HAL now registered `IModule/default` and `IModule/r_submix`.
audioserver then waited for `IModule/bluetooth` forever. The HAL's VINTF fragment declares
default, r_submix and bluetooth, and audioserver waits for every declared instance, but the
generic configuration has no bluetooth module. `sys.boot_completed` stayed unset (system_server
was again in its watchdog loop).

| Problem | Cause | Fix |
|---|---|---|
| audioserver: `Waited one second for android.hardware.audio.core.IModule/bluetooth` | frameworks/av's generic configuration has no bluetooth module | Cuttlefish's audio policy set: its top file and primary file, plus frameworks/av's `bluetooth_with_le_audio_policy_configuration_7_0.xml` |

### Attempt 6 (2026-11-24, build `eng.caoanh.20261124.1147`)

Getting to the bring-up shell: the bootloader message was written by hand again (attempt 5's
image has no `/misc`). The flash tool cleared it, and the tablet booted Android.

Flash: all OK. The audio HAL registered `IModule/default`, `r_submix` and `bluetooth`, and
audioserver started. SystemUI, Phone and Settings were launched, but `sys.boot_completed`
stayed unset: system_server aborted every 5–8 s (11 `boot_progress_start` in 4 min).

| Problem | Cause | Fix |
|---|---|---|
| system_server: SIGABRT in `BpfMapRO<…>::abortOnMismatch` from `meminfo::ReadProcessGpuUsageKb` (ActivityManager's `MemInfoReader.getGpuKernelUsedSizeKb`) | `/sys/fs/bpf/map_gpuMem_gpu_mem_total_map` does not exist. Mainline msm selects no `TRACE_GPU_MEM`, so the kernel has no `gpu_mem/gpu_mem_total` tracepoint, and bpfloader does not load `gpuMem.o`. android-pc's libmeminfo patch skipped the missing map only in Waydroid. | libmeminfo: skip a missing map everywhere (`tools/waydroid/aosp17-patches/system+memory+libmeminfo.patch`) |
| com.android.bluetooth: `HidlHci: assert failed: hci_ != nullptr` | no Bluetooth HAL | none yet: the app crash does not block boot |

### Attempt 7: booted (2026-11-24, build `eng.caoanh.20261124.1208`)

The running attempt 6 has `/misc`, so a plain `setprop sys.powerctl reboot,recovery` from the
ACM root shell brought up the bring-up shell, with no keys and no hand-written bootloader
message. Flash: all OK, misc's command cleared, and the tablet rebooted into Android.

**`sys.boot_completed=1` at about 43 s** (`boot_progress_enable_screen` 43.2 s,
`sf_stop_bootanim` 43.5 s), with a single `boot_progress_start` (no system_server restarts).
About 50 s after boot_completed, the host saw the gadget leave and come back. That is
UsbDeviceManager applying `sys.usb.config=adb`: the gadget keeps adb, ACM (`/dev/ttyACM0`) and
NCM, and the tablet did not reboot (uptime continuous). The boot reason reads
`reboot,factory_reset` because the flash tool wipes userdata.

Properties (`getprop`):

```
ro.build.fingerprint     Android/aosp_gts7l/gts7l:17/CP2A.260605.016/eng.caoanh.20261124.1208:userdebug/test-keys
ro.build.version         17 (SDK 37), security patch 2026-06-05, userdebug
ro.product.model         android-pc Galaxy Tab S7 LTE (device gts7l, serial <serial>)
ro.kernel.version        7.3 (Linux 7.3.0-gts7l, clang 22.0.2)
ro.boot.selinux          permissive; verifiedbootstate orange
ro.hardware.egl/vulkan   mesa / freedreno; ro.hardware.gralloc minigbm
vendor.hwc.drm.device    /dev/dri/card1
init.svc.*               surfaceflinger, audioserver, vendor.graphics.allocator running; none restarting
```

`dumpsys SurfaceFlinger --display-id`: `Display 0 (HWC display 0): no display identification
data` (the DSI panel has no EDID).

`dumpsys SurfaceFlinger` (summary):
- GLES: `freedreno, FD650, OpenGL ES 3.2 Mesa 26.1.0-devel (git-875160ed32)`, EGL 1.5.
- Sync: `EGL_ANDROID_native_fence_sync EGL_KHR_wait_sync`.
- Active mode: `hwcId=2, resolution=1600x2560, vsyncRate=120.00 Hz, dpi=274.59x274.59`.
- The composition list has the status bar and launcher layers. HWC missed 16 frames by then.

`dumpsys display` (summary):
- `"Built-in Screen": uniqueId="local:0", 1600 x 2560`, `mState=ON`.
- Supported refresh rates: 119.9998, 59.9999, 40, 30, 24 and 20 Hz. The render frame rate is
  60 by default, and the active SF mode runs at 120 Hz.
- 274.59 dpi, density 320, internal viewport 1600x2560.

dmesg (kernel log buffer, `logcat -b kernel`):
- simpledrm on the bootloader's framebuffer is minor 0.
- msm_dpu binds both DSI links and the DP controller, and is minor 1 (card1, renderD128).
- The GPU loads Samsung's SQE 0.93 with patch 0106's warning, then GMU 2.1.8 and the zap shader.
- One `dsi_get_phy: phy driver is not ready` deferral on `ae96000.dsi` before the bind.

Stability: still up at 8966 s (2 h 29 min) uptime, `sys.boot_completed=1`, one
`boot_progress_start` in the event log (no runtime restart), nothing in `restarting`, focus
on SystemUI's NotificationShade over the desktop-mode wallpaper. The host lost the gadget at
about 3 min uptime (`USB disconnect`, then `device descriptor read/64, error -110`) and saw it
again 2 h 25 min later. Android kept running across the gap, so it was a USB link or cable
drop, not a hang; the cause is not known yet.

## 17. Touchscreen: NT36523 TDDI (2026-11-24)

**Chip.** The touch half of the NT36523 TDDI (display and touch in one chip). Stock DT
(dtbo fragment@131 on `qupv3_se5_i2c`): `novatek,nvt-ts` at `0x62`, IRQ gpio15 (falling edge,
`attn_irq`: gpio, no pull), 1600x2560, 10 touches, firmware `tsp_novatek/nt36523_gts7l.bin`,
**no supplies and no reset GPIO**: the panel powers and resets the chip. Stock driver:
`drivers/input/touchscreen/novatek/nt36523/` in LineageOS `android_kernel_samsung_sm8250`
(I2C, the firmware runs from the chip's own flash; the .bin is only for flash updates).
`0x62` is the chip's HW/bootloader address; the firmware answers at **`0x01`**, with the
NT36672A's register map. Read from the running chip with `i2ctransfer` (`/dev/i2c-5`):

```
0x78: 24 db 20 32 06 40 0a 00 0e 0a 00 01 02 01 08 10
      fw 0x24, 32x50 channels, 1600x2560, 10 touches, no buttons, IRQ type 1 (falling), chip ID 0x08
```

**Kernel** (patches 0107-0109): mainline `novatek-nvt-ts` with compatible
`novatek,nt36523-ts` (chip ID 0x08), the reset GPIO made optional, and palm (5) / glove (6)
touch states, which Samsung's firmware reports, mapped to `MT_TOOL_PALM` / finger. DTS:
`touchscreen@1` on i2c5, `CONFIG_TOUCHSCREEN_NOVATEK_NVT_TS=y` in the fragment.

**Tested** (kernel #18 in the boot image of build `1208`, only `boot` rewritten from Android's
root adb, userdata kept): the driver probes at 0.8 s and registers `nt36523-ts` (input4,
`ABS_MT_*`, `ABS_MT_TOOL_TYPE`), and `getevent` shows its events. **But touch does not
work yet**: the firmware sensing data is wrong.

- After boot the firmware stays in its init state (`0x60` = `0xA0`, or the page index
  flipping between the event buffer and the trim area), INT held low, one IRQ. It reaches
  normal run (`0xA3`, IRQ ~60 Hz) only after the screen is turned off and on once (a
  bootloader reset, `00 69` to `0x62`, sends it back to init). Stock resets it from the panel
  power path, so TDDI touch waits for a display event.
- In normal run every frame holds the same report: one palm (state 5) at (751, 487),
  unchanged by fingers anywhere (400 reads over 40 s while the user touched), by resets and
  by screen cycles. Android sees one held palm.
- The sensor does scan: raw data (`RAW_PIPE0` 0x30FA0) ~4600 per node, with noise. But the
  baseline (`0x36510`) is ~787, so diff (`DIFF_PIPE0` 0x373E8) ≈ raw − baseline ≈ 3800 on
  every node: the firmware sees the whole screen as covered and reports a palm.

Most likely cause: the panel. TDDI touch scans in the display's blanking periods, and the
panel is not driven correctly yet (only ~160 lines from DSI0, no video on DSI1, §12
"kernels #10-#13"). Retest touch once the panel shows a full picture; if the raw values are
still far from the baseline then, compare the panel init table's touch-related registers
with stock. Read pages with `i2ctransfer -f -y 5 w3@0x01 0xff <addr[23:16]> <addr[15:8]>`, then
`w1@0x01 <addr[7:0]> rN@0x01`, and set the page back to the event buffer (`0xff 0x02 0xfe`)
afterwards: the driver reads 0x00 of whatever page is set.

USB: the gadget drops whenever Android suspends (screen off; fixed in §35); `svc power stayon true`,
`settings put system screen_off_timeout 2147483647` and `locksettings set-disabled true`
keep it up (set on the tablet now). Long `adb shell` commands should run detached (`nohup`)
and write a log.

## 18. Panel: bootloader registers vs ours, kernels #19-#23 (2026-11-24 evening)

Still open: the DSI0 half shows only the first ~160 portrait lines right and the DSI1 half
stays dark. This round ruled out the DSI/PHY programming. The tablet is back on kernel #18
(touch session) in `boot` and our `recovery.img`; `dtbo` stays zeroed.

**Correction (§19): this dump is not the bootloader's.** The kernel has `CONFIG_CMDLINE_FORCE`, so
`msm.modeset=0` from the image header was ignored and msm had already reprogrammed the link.

**The bootloader's registers, read while it drives the panel.** `recovery` held a bring-up
image with kernel #20 (`CONFIG_DEVMEM=y` by hand) and `msm.modeset=0 clk_ignore_unused
pd_ignore_unused` (`gts7l-stock/s6/recovery-k20-modeset0.img`), so msm never touches the
display. `gts7l-stock/s6/pt/abldump.sh` first checks the MDSS GDSC and the dispcc AHB, byte,
pclk and esc branches (all on), then reads only DSI registers: ctrl (0x400), PHY common
(0x200), lanes (0x280) and PLL (0x280) of both links (`gts7l-stock/s6/abl-dsi-regs.txt`). No
DPU register was read. The same script on Android with kernel #20 gives
`k20-dsi-regs.txt`.

Result: **every DSI controller, PHY common and lane register matches the bootloader's**,
including the slave PHY's `CLK_CFG0` 0x11, `CLK_CFG1` 0x34 (BITCLK_SEL 1), `LANE_CTRL1` 0x60
(continuous clock), the host `LANE_CTRL` bit 28, `CPHY_MODE_CTRL` 1 and the C-PHY timings
(the bootloader uses the computed `27 2b 0a 1a 0b`, not the DT bytes). Only PLL status and
calibration readbacks differ (`FRAC_DIV_START_LOW_1` 0x51 vs 0x50, `ICODE_ACCUM`, `FD_OUT`,
`LOCKTIME0`) and `CLK_STATUS` (dynamic gating). The register dump in §12/§14
(`regs-now.txt`) was taken during a non-continuous-clock test and is misleading.

**Also checked:**
- LineageOS recovery (4.19): no debugfs and no `/dev/mem`. It keeps the bootloader's
  splash (`splash booting.. do not send ON_PRE_SEQ`), so it never initialises the link
  itself. Its live DT has the same panel timings and the same supplies as ours: DSI
  `vdda-1p2` = L9A 1.2 V, PHY `vdda-0p9` = L5A 0.88 V, panel `vddlcd` + `buck`.
  (To reach root adb there, its ramdisk got our `adb_keys` and was re-signed with the AVB
  test key it already uses. Odin refused even a zeroed `DTBO` with `FAIL! Auth`, and a
  stock `dtbo` plus our boot drops the tablet into the Download screen. Never write the
  stock `dtbo` again while `boot` holds our kernel.)
- DSI1 HS link: `dcs_write` `51 00 00` / `51 01 ce` in HS to DSI1 only changes the
  brightness (photo mean 31 vs 210), so DSI1 HS transmission and the panel's DSI1 port work.
  Only video on DSI1 is not shown.
- DPU snapshot (`cat /sys/kernel/debug/dri/1/kms`, the driver's own dump; `k20-dpu-snapshot.txt`):
  INTF_1 and INTF_2 are programmed alike (h 916, v 2594, display hctl 32-831, prog fetch
  on), both in CTL0 (`INTF_ACTIVE` 0x6), same frame count; SSPP 8/9 fetch x 0 and x 800;
  LM1 is the right mixer. The vsync rate is 120 Hz while content changes. The MDP clock is
  460 MHz.
- `SPLIT_DISPLAY_EN` / `UPPER` / `LOWER_PIPE_CTRL` read back 0 right after the master
  encoder writes 1 / 0x10 / 0x100; on DPU 6 both INTFs run from one CTL anyway.

| Kernel (debug, `gts7l-stock/s6/k19-k23-debug.diff`) | Change | Result |
|---|---|---|
| #19 | slave PHY `CLK_CFG0` = master's pixel divider, bit divider 1 (as downstream) | no change |
| #19 | `DSI_TIMING_DB_MODE` = 0 | already 0 |
| #22 | `INTF_CONFIG2` without `DATA_HCTL_EN` (downstream writes 0 for DSI) | no change |
| #22 | `INTF_PANEL_FORMAT` 0x213f | already written (reads back 0x2100) |
| #23 | both bonded DSI controllers enabled back to back (46 µs apart instead of 24 ms) | no change |

Open: with the DSI side identical, the difference must be in the DPU INTF timing (not read
from the bootloader: `/dev/mem` on DPU registers once rebooted the tablet) or in how the
link starts relative to the panel. Next candidates: a driver-mediated dump of the
bootloader's INTF/CTL/TOP registers before `msm_mdss` resets MDSS (the reset runs at MDSS
probe), and the DSI/INTF start order of the downstream driver on a cold boot.

`input keyevent SLEEP` suspends Android and drops USB. Take a wake lock first
(`echo gts7lpanel > /sys/power/wake_lock`).

## 19. Sensors: accelerometer through the sensor DSP (2026-11-25)

Auto-rotate works: `dumpsys sensorservice` lists `LSM6DSO Accelerometer` (STMicro, the
SLPI's own driver), samples near 9.8 m/s² that follow the tablet, and with auto-rotate on the
window manager's `mProposedRotation` follows them.

**No kernel modules were in the image.** `BOARD_VENDOR_KERNEL_MODULES` is dropped by the
Soong-only build unless the product has a `vendor_dlkm` partition, so `/vendor/lib/modules`
did not exist and init's `modprobe` did nothing: every `=m` driver was missing (remoteprocs,
FastRPC, and everything else built as a module). `aosp-device/gts7l/kernel/modules.bp`, which
`tools/aosp-device-link.sh` installs as `device/android-pc/gts7l-kernel/Android.bp`, makes
them a `prebuilt_kernel_modules` vendor package (`gts7l_kernel_modules`): all 1114 modules
plus `modules.dep`, but `modules.load` lists only what is known to work. It holds the
remoteproc and FastRPC set (`qmi_helpers` ... `qcom_q6v5_pas`, `fastrpc`). Add a driver there
once it has been tried on the tablet.

The chain, as on gts7xl-mainline (`docs/sensors.md` there):

| Piece | What |
|---|---|
| `qcom_q6v5_pas` | boots the SLPI (and the ADSP; the CDSP fails authentication, harmless) from `gts7l_fw` |
| `fastrpc` | `/dev/fastrpc-sdsp` (ueventd: 0660 system) |
| `gts7l-sensors-setup` (post-fs-data) | lays out `/data/vendor/sensors/root`: the stock `/vendor/etc/sensors` from `gts7l_fw` (`tools/gts7l-firmware.sh` now copies it, 57 files), the registry seeded once from `persist`, soc/revision files (`androidboot.revision=7` from the DT's bootargs) |
| `gts7l-sensord --serve` | gts7xl-mainline's sensord (MIT, `sensors/sensord/`, unchanged): the files the DSP asks for over FastRPC; the DSP rewrites its registry there |
| `android.hardware.sensors-service.gts7l` | Rust AIDL ISensors (V3): one non-wake-up accelerometer, 26-208 Hz; runs `gts7l-sensord --stream accel --rate N` (domain `gts7l_sensord`) and writes each line as an event into the framework's FMQ |

The SSC reports in Android's device frame already (its registry holds the board's axis
mapping), so the HAL passes the values through: standing in landscape with `ROTATION_90`,
x reads +9.5.

Rust AIDL pitfall: the generated `WriteTo` of a `@FixedSize` union
(`Event.EventPayload`) takes the payload's offset from the addresses of two local
references, so `WriteCompletion::write` put x/y/z in the wrong place and the framework saw
only zeros. The HAL copies the whole `Event` into the FMQ slot instead (`ptr()` +
`assume_written`); the Rust and NDK layouts are both 96 bytes, checked at compile time.

`tools/gts7l-android-flash.sh --keep-data` updates a build that already booted without
wiping `userdata`/`metadata`.

Open:
- Gyroscope, magnetometer, light and the other SSC sensors (the DSP lists them): more
  sensor types in the HAL, each a `--stream TYPE`.
- The tablet rebooted on its own three times today: twice to Android (once with
  `gts7l-sensord --serve` started by hand, once with no sensord running), once into
  recovery from Android (misc `boot-recovery` with no reason, pstore empty). The cause is not
  known yet; continuous logcat/dmesg captures on the host are the next step.

## 20. Bluetooth: QCA6390 over uart6 (2026-11-25)

**The kernel side was there already.** The DT (`0094`, from gts7xlwifi's `0021`) has the
`qcom,qca6390-pmu` power sequencer (BT_EN GPIO 76, WLAN_EN GPIO 90) and a `qcom,qca6390-bt`
serdev child of `uart6` (`998000.serial`, alias `serial1`); the defconfig has `hci_uart` with
`CONFIG_BT_HCIUART_QCA`, `btqca` and `pwrseq-qcom-wcn` as modules. Nothing loaded them:
`modules.load` (§19) listed only the remoteprocs. Loaded by hand, `hci_qca` brings the chip up
at once: `QCA SOC Version 0x400a0200`, ROM 0x200, `qca/htbtfw20.tlv` and `qca/htnv20.bin`
from `gts7l_fw` (firmware_class.path, §13), `QCA setup on UART is completed`. A raw HCI test
over the user channel (reset, LE scan, inquiry) found six LE advertisers within 8 s.

**Unconfigured controller.** The NVM file carries Qualcomm's default address
`00:00:00:00:5a:ad`, so `btqca` sets `HCI_QUIRK_USE_BDADDR_PROPERTY` and, with no
`local-bd-address` in the DT, the kernel keeps hci0 *unconfigured*: it shows up in the mgmt
`Read Unconfigured Controller Index List`, not in `Read Controller Index List`, which was all
the HAL looked at. Samsung's address is in `efs`: `/mnt/vendor/efs/bluetooth/bt_addr`
(text `xx:xx:xx:xx:xx:xx`, group `bluetooth`). mgmt `Set Public Address` (0x0039) gives it to
the kernel, which writes it with `qca_set_bdaddr` (vendor command 0xfc14) after every setup,
user-channel opens included; the controller becomes configured and `Read BD_ADDR` returns it.

| Piece | What |
|---|---|
| `aosp-device/gts7l/kernel/modules.bp` | loads `pwrseq-qcom-wcn` (shared with ath11k's PCIe power control), `rfkill`, `ecc`, `ecdh_generic`, `bluetooth`, `btbcm`, `btqca`, `hci_uart` |
| `hals/bluetooth` | android-pc's Rust IBluetoothHci over the HCI user channel, reused. New: it also accepts an unconfigured controller, and `--bdaddr-file FILE --bdaddr-seed SERIAL` sets the public address at startup (the file's, else a stable one derived from the serial number with FNV-1a) when the kernel holds the controller unconfigured |
| `init.gts7l.rc` | `vendor.bluetooth-gts7l`: the HAL with `--bdaddr-file /mnt/vendor/efs/bluetooth/bt_addr --bdaddr-seed ${ro.serialno}`, class hal (the PC's `vendor.bluetooth-pc` stays disabled) |
| `manifest.xml` | declares `IBluetoothHci/default` (on the PC Cuttlefish's APEX does, so the HAL has no fragment of its own) |
| `hals.list`, `sepolicy/hal_pc_bluetooth.te` | the HAL's sepolicy, plus reading `vendor_efs_file` |
| `aosp_gts7l.mk` | `android.hardware.bluetooth.xml`, `android.hardware.bluetooth_le.xml` |

Verified 2026-11-25 (build `eng.caoanh.20261124.1208` repacked with these changes, flashed with
`--keep-data`): at boot `modprobe` loads the Bluetooth set, hci_qca downloads the firmware, the
HAL gives hci0 the efs address and the stack opens it (`hci0: user channel open`,
`initialization complete: SUCCESS`). The stack turns Bluetooth on by itself (persisted state):
`dumpsys bluetooth_manager` shows `State: ON`, address `..:D5:DF` (efs), `Bluetooth crashed 0
times`. Settings → Pair new device found six nearby devices (LE and dual-mode), and a Logitech
M196 mouse paired over LE from the Settings UI (`Bonded devices: 1`).

Open:
- `Received HCI_IBS_WAKE_ACK in tx state 0` at every setup is harmless (hci_qca's in-band sleep
  starting up).
- Setup (firmware download, about 1.5 s) reruns at every user-channel open; Bluetooth off/on
  in Settings pays it again.
- Bluetooth audio: the audio HAL's `IModule/bluetooth` exists (§16, attempt 6), A2DP/LE audio
  untested.

### Bluetooth would not turn on again (2026-12-02)

"Unlocked, but Bluetooth cannot be turned on": every enable crashed the stack in
`hci_backend_aidl.cc:43 initializationComplete`, because the HAL's user channel bind failed
with `EBUSY` for its whole 3 s. `HCIGETDEVINFO` showed why: hci0 was `UP|RUNNING` under the
kernel's own stack, not a user channel.

How it got there (logpersist, two runs, the second reproduced with the Meetion keyboard
connected and the tablet unplugged):
1. Unplugged, the tablet suspends and is woken about twice a second by ath11k's PCIe PME
   (irq 217): about 600 suspends in 14 min.
2. `qca_suspend` fails with -110 (the controller sends no `HCI_IBS_SLEEP_IND` within 200 ms
   while a HID device is connected).
3. Minutes later the controller stops answering. The stack's `LE_CREATE_CONNECTION_CANCEL`
   times out, the stack aborts and closes the user channel, and the close stalls on
   `QCA preshutdown_cmd failed (-110)`.
4. hci_qca recovers from the hardware error (`hci_error_reset`) by closing and reopening
   hci0. When that runs after the user channel is gone, hci0 comes back up for the kernel,
   and nothing ever powers it down again: Bluetooth stays off until reboot.

`hals/bluetooth` now handles step 4. When the bind returns `EBUSY` and hci0 is up with
setup finished (`HCI_UP` without `HCI_INIT`), it powers hci0 down once with `HCIDEVDOWN`
and binds again. Tried on the wedged tablet with a static `HCIDEVDOWN` tool: Bluetooth came
straight back on. Steps 1-3 are still open. The PME wakeups are the Wi-Fi side; the
controller hang after the failed suspend is hci_qca's in-band sleep.

### Keyboards and mice (HID over GATT)

A Logitech M196 mouse and a MeetionKB1 keyboard paired but never produced input. The kernel
side was fine (`CONFIG_UHID=y`, `CONFIG_HID_GENERIC=y`, `/dev/uhid` 0660 `uhid` labelled
`uhid_device`); `dumpsys bluetooth_manager` showed only `GattService` and
`HearingAidService` and `shim::legacy::hid status:BTIF_HH_DISABLED`. The Bluetooth app starts
only the profiles whose `bluetooth.profile.*.enabled` property is set, and the product set
none (Cuttlefish and goldfish set them in their own product props). `aosp_gts7l.mk` now sets
`bluetooth.profile.gatt.enabled` and `bluetooth.profile.hid.host.enabled` (product
properties); profiles that need a Bluetooth audio HAL (A2DP, HFP, LE audio) stay off.
Update 2026-11-26: A2DP source, AVRCP target and HFP AG are on too; without them a headset
connected and dropped the link again (docs/gts7l-hal/audio.md §6). LE audio stays off.

Devices bonded while HID Host was off have no HID connection yet: tap them once in
Settings → Connected devices (Settings itself must be restarted if it was running when the
profile came up: `No profiles. Maybe we will connect later`), then wake the device (move the
mouse, press a key) within the 30 s connect window. Verified 2026-11-25: `hh_open_handler:
Connected` for both, `Logi M196 Mouse` and `MeetionKB1 Keyboard` input devices through uhid,
`getevent` shows `REL_X`/`REL_Y`/`BTN_MOUSE` and key presses. LE HID devices reconnect by
themselves afterwards.

## 21. Panel: the real bootloader state, kernels #24-#28 (2026-11-24 night)

Still open: same picture (DSI0 half right for the first ~80-160 portrait lines, DSI1 half
dark). The tablet is back on kernel #18 in `boot` and our `recovery.img` (`2f71f318...`).

**§18's "bootloader" dump was ours.** `CONFIG_CMDLINE_FORCE=y` drops the boot image cmdline, so
`recovery-k20-modeset0.img` ran msm normally (`/sys/module/msm/parameters/modeset` = Y, fbdev
console on screen). Debug kernels must put such arguments into `CONFIG_CMDLINE` (the fragment).

**Real bootloader dumps** (`gts7l-stock/s6/`, all read with the display clocks on):
- `abl-dsi-regs.txt`: kernel #24/#25, `msm.modeset=0 clk_ignore_unused pd_ignore_unused` in
  `CONFIG_CMDLINE`, `abldump.sh` (DSI ctrl/PHY/lanes/PLL only). The old file is
  `k20-recovery-dsi-regs-NOT-abl.txt`.
- `abl-dispcc-regs.txt`: dispcc through `/sys/kernel/debug/regmap/af00000.clock-controller/registers`
  (ours: `k18-dispcc-regmap.txt`). pclk/byte RCGs, dividers and branches match.
- `abl-dpu-snapshot.txt`: kernel #27 with two DEBUG params, `msm.mdss_noreset=1` (skip the MDSS
  reset at probe) and `msm.boot_snapshot=1` (the DPU driver's own snapshot at the start of
  `dpu_kms_hw_init`, before any DPU write, to devcoredump). No `devmem` on DPU registers.

**What the bootloader does differently (C-PHY):**
- PHY: `LANE_CTRL0` 0x07 (three trios, no clock lane; mainline 0x17), `LANE_CFG1` 0x04 (0x84),
  `LANE_CTRL1` 0 (no continuous clock), lanes 3 and 4 not configured, timings = the stock DT
  bytes (`TIMING_CTRL_4..8` 11 3e 0d 1e 0a), PLL `SYSTEM_MUXES` 0xc0 on both PHYs (ours reads 0:
  the PLL bias refcount drops to zero while the PLL runs), VCO 998.0 MHz (`FRAC_DIV` 0x3f506;
  ours 997.96).
- DSI host: `DSI_CTRL` 0x77 (no `CLK_EN`, `CMD_MODE_EN` set), `LANE_CTRL` 0 (no
  `HS_REQ_SEL_PHY`/`CLKLN_HS_FORCE_REQUEST`), `TRIG_CTRL` 0x4 (no TE), `CLKOUT_TIMING_CTRL` 0,
  `HS_TIMER_CTRL` 0x4ea60.
- DPU: INTF_1/INTF_2 timing, prog fetch, panel format, pingpong, LM and DSC blocks **match ours**.
  Only `INTF_CONFIG2` 0x100 (ours 0x10), `INTF_DISPLAY_DATA_HCTL` 0 and `INTF_MUX` bits 16-19 = 0
  (ours 0xf) differ.

| Kernel (in `recovery`, bring-up shell) | Change | Result |
|---|---|---|
| #26 | C-PHY: no clock lane (`LANE_CTRL0` 0x07, `LANE_CFG1` 0x04, lanes 0-2 only, no `CLK_EN`, no continuous clock) | same picture at boot; after a reset + full init DCS commands time out and DSI1 stays busy |
| #28 | #26 + every DSI host value above + stock C-PHY timings + the bootloader's `INTF_CONFIG2`/`DATA_HCTL`/`INTF_MUX` (`msm.abl_dsi`, `msm.abl_intf`, `msm.cphy_timing`) | same picture |
| #28 live | PLL `SYSTEM_MUXES` 0xc0 on both PHYs (`devmem`, DSI PHY) | same |

Debug code: `gts7l-stock/s6/k24-k28-debug.diff` (snapshot/no-reset params, ABL-match params, the
C-PHY lane change). The kernel tree is clean again.

**New observations (webcam):**
- The bootloader's unlock warning and the "SAMSUNG Galaxy Tab S7" logo fill **both halves**,
  including text far below line 160, so its link setup works on this panel.
- With our kernel, a new frame updates only the first ~80-160 lines of the DSI0 half; the rest
  of the panel **keeps the previous image** (a sparse white-on-black frame leaves the old
  console stripes in place). The fault does not depend on the content: the panel stops
  writing lines a fixed time or amount of data into each frame.

Open: with the static DSI, PHY, dispcc and DPU state now matching the bootloader, the remaining
differences are dynamic: the start order of PLL/PHY/controllers/INTFs, the panel's state after
our link restart, and the SSPP fetch path (the bootloader uses other pipes on LM0/LM1). Next
candidates: start the link in the bootloader's order (PHY + both controllers, then both INTFs
in one flush, display-on after video starts), and read the panel's error report (`0x05`,
`0x0a`, `0x0e`) over DSI1 right after one frame.

### Kernel #29 (same night)

`msm.intf_reg` (DEBUG, in `k24-k29-debug.diff`): `echo IDX,OFF[,VAL]` reads/writes an INTF
register through the DPU driver once it set the INTF up (IDX = enum: 2 = INTF_1, 3 = INTF_2).
- INTF `0x1c4` (bootloader 0xe00, ours 0xa00) is read-only status.
- Panel registers over DSI1 with video running: `0x05` 0 (one error at the first read only),
  `0x0a` 0x9e, `0x0c` 0x07, `0x0e` 0x80, `0x0f` 0xc0 (self-diagnosis fine). The panel does not
  see packet errors.
- DSI0 video engine off (`DSI_CTRL` 0x71): the DSI1 half still shows nothing.
- Display off/on (`28`/`29`) with video running, and the stock `TX_DFPS` sequence
  (`ff 2a, fb 01, 23 0d|0c, ff 10, fb 01`; Samsung sends it in `samsung_panel_on_post`):
  no change. The Samsung panel source (`ss_dsi_panel_NT36523_PPA957DB1.c` and its dtsi, copied
  to `gts7l-stock/s6/`) does nothing else in on_pre/on_post besides the LCD bias buck.
- With the quadrant pattern (`k29-dfps120-pattern.jpg`) the yellow 8 px border at x 0-7 and the
  centre line at x ~799 are right on **every** line of the DSI0 half; past the first ~160 lines
  only the middle of each line is not updated.

Photos with a person in them were deleted at once; only screen photos without people are kept.

## 22. Panel fixed: bonded C-PHY slave dividers, PLL bias, no clock lane (2026-11-24 night)

**The panel works:** full picture on both halves, from the bootloader's state and from a cold
reset + stock init, in the bring-up shell and in Android (kernel #35, `boot`
`gts7l-stock/s6/boot-k35.img`, SHA-256 `3f7d2535...`). Photos: `k33-clean-fix.jpg`,
`k33-cold-init.jpg`.

**How it was found.** A debug build of the LineageOS 4.19 kernel
(`LineageOS/android_kernel_samsung_sm8250`, lineage-24.0, `kona-perf_defconfig` +
`kona-sec-common.config` + `gts7l.config` + DEBUG_FS/DEVMEM, LTO/CFI and module signing off,
`HOSTCFLAGS=-DOPENSSL_IS_BORINGSSL` because the host OpenSSL has no ENGINE API) went into the
Lineage recovery image (`gts7l-stock/s6/lineage-rec/`). Its downstream driver drives the panel
correctly. Its `sde_dbg` debugfs (`/sys/kernel/debug/dri/0/debug/<blk>_off|_reg`, one block
range per read) gave the working DSI/PHY/DPU state (`gts7l-stock/s6/lineage-dump/`). The DPU
matched ours; on the DSI side the slave PHY's `CLK_CFG0` (0x11 vs our 0xf1), the PLL bias
(`PLL_SYSTEM_MUXES` 0xc0 vs our 0) and lane 3's `TX_DCTRL` (0x06) differed. Written live in
that order the picture came up; the order matters (the link has to come up with the right
dividers and bias, a later write does not repair it).

**Fixes** (new patches, `aosp-device/gts7l/kernel/patches`):
- 0105 `drm/msm/dsi: C-PHY: do not drive a clock lane`: `LANE_CTRL0` 0x07, `LANE_CFG1` 0x04,
  lanes 3/4 not configured except lane 3 `TX_DCTRL` 0x06, no `CLK_EN`, no continuous clock.
- 0106 `drm/msm/dsi/phy: 7nm: give the bonded slave PHY the master's dividers`: the slave's
  `CLK_CFG0` is never set by any clock in the tree; copy the master's in `vco_prepare`, before
  the bias, as downstream does.
- 0107 `drm/msm/dsi/phy: 7nm: program the PLL bias on every enable`: the first `vco_prepare`
  runs at probe before the PHY is powered, the write is lost and the refcount never writes it
  again.

**Series cleanup.** The DEBUG patches are gone: 0099 (`drm/panel: nt36523: gts7l: stock
on-commands as a table, backlight on both links`) replaces the old 0097-0099, 0102-0104; the
panel is always reset and initialised and gets display off/sleep in on disable. 0097/0098
(C-PHY tuning from DT) and the reboot-reason, a650 and touchscreen patches keep their content
(renumbered 0100-0104). The old branch is `gts7l-debug-backup` in `gts7l-kernel`;
`gts7l-stock/s6/k24-k32-debug.diff` keeps the debug switches (ABL-match params, `intf_reg`,
boot DPU snapshot, MDSS no-reset).

**Image retention.** The DSI0 half shows faint horizontal stripes in the shape of the old
garbage (`k34-android-ghost-*.jpg`, `k35-android-ghost-recents-t3min.jpg`). They stay put
across a panel reset and power cycle while new content (card outlines, wallpaper) draws
correctly through them, so they are LCD image retention from the hours the broken link held
the same lines, not a signal fault. They should fade with normal use; recheck later.

Checked again on 2026-11-25 00:06: the debug LineageOS recovery (downstream driver, none of our
code, panel reset and initialised by the bootloader) shows the same stripes in the same place
on its black background (`lineage-downstream-stripes-0006.jpg`), so they live in the panel.
Android at 00:04 (`k35-android-stripes-0004.jpg`) had not visibly faded yet. Bright, changing
content or the panel switched off for a few hours usually clears this kind of retention.

Solid-colour test (bring-up shell, kernel #35, `k35-solid-colors.jpg`): black, white, green, red
and grey frames fill the whole panel, including the striped area, so every pixel is refreshed.
The stripes show only on black and grey. After 10 minutes of a white frame they were visibly
fainter on grey (`k35-gray-white10-compare.jpg`). The tablet then rebooted into Android (boot
reason `recovery`) and the stripes were still there. They come from the hours the broken link
held the same lines; whether they clear fully is not known yet. `recovery` now holds the
bring-up image with kernel #35 (`4b26de41...`), which drives the panel correctly.

Next: rebuild the Android images with this kernel; retest touch (§17: the firmware reported a
fixed palm, likely because the panel was not running).

2026-11-25: the tablet was reflashed with build eng.caoanh.20261124.1208 (`--keep-data`) after
another session's flash was cut off; `boot` has kernel #35, but that build's `recovery.img`
still has kernel #15 (broken panel), so `recovery` was rewritten with the bring-up image on
kernel #35 again (`4b26de41...`). In Android the stripes were fainter, and on a black console
they were no longer visible. A white frame then ran for 60 minutes (01:40-02:39); the webcam had
moved and the grey check photo is out of focus (`k35-gray-after-white60.jpg`), so the result
is not measured. The tablet was then powered off.

## 23. Wi-Fi: QCA6390 on ath11k (2026-11-25)

No DT change was needed. The `qcom,qca6390-pmu` node (pwrseq-qcom-wcn) and the `wifi@0`
node under `pcieport0` from the S7+ series are right for this board: the stock dtbo (entry
04, fragment 167 on the `cnss` node) has the same WLAN_EN GPIO 90, BT_EN GPIO 76 and S6A as
the digital supply.
`qcom-pcie: cannot initialize host` and the host that never bound were only the missing
power control driver: on v7.3 the controller creates a platform device for each child node
with supplies (`1c00000.pcie:pcie@0:wifi@0`) and brings the link up only once a pwrctrl
driver has powered that device. Its driver, `pci-pwrctrl-pwrseq`, is a module
(`CONFIG_PCI_PWRCTRL_PWRSEQ=m`) and was never loaded. Loading it on the running Android:
the link trains at 5 GT/s x1, `17cb:1101` enumerates, `ath11k_pci` loads `amss.bin` and
`m3.bin` from `gts7l_fw` (MSI, 32 vectors), and `wlan0` scans.

```
qca6390 hw2.0, chip_id 0x0 chip_family 0xb board_id 0xff soc_id 0xffffffff
fw_version 0x10178624 fw_build_timestamp 2024-01-15 22:34
fw_build_id WLAN.HST.1.0.1.r1-01571-QCAHSTSWPL_SILICONZ-1.615178.11.632599.7
```

`board.bin` is the tablet's own `bdwlan.elf`; with OTP `board_id 0xff` ath11k takes
`board.bin` directly (no `board-2.bin` lookup). The chip
offers managed, AP, P2P-client/GO and P2P-device (`iw list`).

Image side:

- `kernel/modules.bp`: `pwrseq-qcom-wcn`, `pci-pwrctrl-pwrseq`, `rfkill`, `cfg80211`,
  `libarc4`, `mac80211`, `ath11k`, `ath11k_pci` in `modules.load` (loaded after
  `mount_all --early`, so the firmware is there at probe).
- `hals.list`: `wifi`, the Rust nl80211 HAL of the PC product (`hals/wifi`).
- `BoardConfig.mk`: `BOARD_WPA_SUPPLICANT_DRIVER`/`BOARD_HOSTAPD_DRIVER := NL80211`, which
  enables AOSP's generic `com.android.hardware.wpa_supplicant` APEX (wpa_supplicant and
  hostapd, their rc files and VINTF fragments); no private driver library (the stub), 11ax on.
- `aosp_gts7l.mk`: the APEX, `wifi.interface=wlan0`, `android.hardware.wifi.xml`. No
  `wifi.direct` feature until P2P is tested.
- `init.gts7l.rc`: `/data/vendor/wifi/{wpa,hostapd}/sockets`.
- `sepolicy/kernel.te`: `firmware_load` on `firmware_file` (the denial `ath11k_pci` hit).

Result (combined Bluetooth + Wi-Fi vendor image, flashed with `--keep-data`): the modules load
at boot, `vendor.wifi-pc` runs, `cmd wifi set-wifi-enabled enabled` brings up the client
mode manager on wlan0 and starts wpa_supplicant from the APEX, and `cmd wifi start-scan` /
`list-scan-results` list the 2.4 and 5 GHz networks around. No SELinux denials from the
Wi-Fi stack (permissive boot, `dmesg`).

MAC address: the chip has no MAC in OTP (`board_id 0xff`), so ath11k makes up a
`00:03:7f:xx:xx:xx` address at every boot. Connected MAC randomization is off
(`config_wifi_connected_mac_randomization_supported` false), so the framework connects with
that address and the AP sees a new device after each boot (new DHCP lease). The tablet's own
address is in `efs:/wifi/.mac.info` (`.mac.cob` holds the same one). `aosp_gts7l.mk` sets
`ro.vendor.wifi.factory_mac_file` to it; the HAL gives wlan0 that address when it starts
(`IWifi::start`) and reports it as the factory MAC (`getFactoryMacAddress`), as the
Bluetooth HAL does with the efs Bluetooth address (§20). `sepolicy/hal_pc_wifi.te` lets it
read efs and the property.

No rejoin after the AP restarts (2026-11-26, build 0021): when the host's hotspot went down
and came back, the tablet never joined it again on its own until it rebooted. The scanner
saw the AP, but `WificondScannerImpl` dropped it ("Filtering out 1 scan results") and network
selection found no candidate. Android 17's `Nl80211Utils` takes a result's timestamp from
`NL80211_BSS_LAST_SEEN_BOOTTIME` and, without it, from the BSS's TSF, and the scanner keeps
only results newer than the scan's start (boot time). ath11k never set `boottime_ns` on the
frames it passes up, so cfg80211 had no boot time for any BSS (`iw scan dump` printed no
`[boottime]` line) and the TSF counted: the AP's own clock, which restarts with the AP and
then stays below the tablet's uptime forever. Kernel patch 0280 stamps beacons and probe
responses with `ktime_get_boottime_ns()`, as ath10k, iwlwifi, mt76 and rtw89 do. Checked
on the running tablet with the patched `ath11k.ko` loaded by hand: `[boottime]` present,
and after a hotspot restart the tablet rejoined 25 s after the AP came back, by itself.
The same bug blocked auto-join after a Wi-Fi off/on whenever the tablet had been up longer
than the AP.

The ~8 s from the 4-way handshake to the DHCP lease after an AP restart is not the tablet:
dnsmasq (create_ap's, leases in a new temp directory each start) stays silent on the
INIT-REBOOT DHCPREQUESTs for an address it has no lease for, IpClient falls back to
DHCPDISCOVER after ~5 s, and dnsmasq pings the address for ~3 s before offering it
(`tcpdump` on the tablet: its ARP "who-has" for the offered address). The tablet received
broadcast traffic all along. A join where DHCP never reached the AP at all (AP rx counter
stuck at 10 for 18 s, seen once after ~7 h with suspend cycles) did not reproduce; see the
open items.

Speed and 5 GHz (2026-11-26, build 20261126.2024): "the 2.4 GHz hotspot gives ~6 MB/s and
5 GHz does not work" was the host's hotspot, not the tablet. iperf3 (server on the tablet,
the host's ufw drops inbound 5201) on 2.4 GHz channel 1: 71 Mbit/s host to tablet, 87 Mbit/s
back. create_ap asks for HT40+, but hostapd's 20/40 coexistence scan finds overlapping
networks ("20/40 MHz operation not permitted ... based on overlapping BSSes") and stays at
20 MHz, as 802.11 requires; at 20 MHz, MCS 15 (130 Mbit/s PHY) is the ceiling. 5 GHz never
came up because the default 5 GHz channel is 36: the host's AX211 (iwlwifi, self-managed
regulatory domain VN from its firmware) marks 36-48 "no IR" (an AP there only next to a
station link on the same channel), while 149-161 allow an AP. For the test the host ran
`/etc/create_ap.conf` with `COUNTRY=VN`, `FREQ_BAND=5`, `CHANNEL=149`, `VHT_CHWIDTH=80`; the
user's own 2.4 GHz configuration was restored afterwards (it is a deliberate custom setup), so
those four lines are the recipe, not the host's state: channel 149, 80 MHz (centre 5775 MHz,
channels 149-161, 5735-5815 MHz), inside Vietnam's 5725-5850 MHz band and the VN rules of
both radios, at the radios' default power (22 dBm on the AX211). The tablet joined it with
no change: VHT-MCS 9, 2 streams, 780 Mbit/s PHY; iperf3 538 Mbit/s host to tablet, 502
Mbit/s back (~65 MB/s), 562/566 Mbit/s with 4 streams. The 6.0 Mbit/s tx bitrate `iw dev
wlan0 link` sometimes shows is the rate of the last frame sent while idle (management or
null frames at the basic rate), not a stuck rate control: under load it reads MCS 13-15 on
2.4 GHz and VHT-MCS 9 on 5 GHz.

The tablet's own gap was the Wi-Fi country code: `cmd wifi get-country-code` said null. With
no SIM there is no telephony country, and setting one (`cmd wifi force-country-code enabled
VN`) failed in `ISupplicantStaIface.setCountryCode` (ServiceSpecificException, code 1):
without `BOARD_WPA_SUPPLICANT_PRIVATE_LIB` wpa_supplicant is built with `ANDROID_LIB_STUB` and
has no `driver_cmd`, so its "COUNTRY VN" fails. `hals/wifi/driver_cmd` (`lib_driver_cmd_pc`)
is that library for upstream drivers: COUNTRY becomes the nl80211 regulatory hint
(`NL80211_CMD_REQ_SET_REG`, through wpa_supplicant's own nl80211 code), MACADDR reads the
interface address, anything else stays unsupported as with the stub. `aosp_gts7l.mk` sets
`ro.boot.wificountrycode=VN` (`wifi_config_prop`, a vendor config property) as the default
country. ath11k already runs the firmware's VN domain (self-managed: 2.4 GHz 1-13, 5 GHz
36-165), so channels do not change; the framework, SoftAP and the scan channel lists now agree
with it. `hal_pc_wifi.te` adds the two denials the efs MAC code hit: `search` on
`mnt_vendor_file` and `SIOCGIFHWADDR` on its own UDP socket.

Tablet hotspot (2026-11-27, builds 20261126.2334 to 20261127.0102). `cmd wifi start-softap
NAME wpa2 PASS -b 2|5` (as root) and a host laptop joining it with `nmcli`:
- 2.4 GHz worked from the start: channel 8, 20 MHz, 802.11n; DHCP from the tablet,
  iperf3 70 Mbit/s host to tablet, 85 Mbit/s back.
- 5 GHz failed with "Can not start softAp with band 5Ghz not supported": the Wi-Fi
  service's `config_wifi5ghzSupport` defaults to false and gts7l had no overlay for it.
  `rro-wifi/` (`gts7l_overlay_wifi`, target `com.android.wifi.resources`) sets it, plus
  VHT and HE for the AP. With it: channel 153 (149-161 are the 5 GHz channels VN allows
  an AP on without DFS), 802.11ax, 20 MHz while the station link sits on the host's
  80 MHz channel 149 (40/80 MHz only without overlapping networks), iperf3 204 Mbit/s
  host to tablet, 121 Mbit/s back. With no overlapping network it comes up at 80 MHz.

Regulatory domain, still open: right after boot `iw reg get` shows phy0 on `US` (the
board's default: 30 dBm on 2.4 GHz and 5170-5250 MHz) and it stays there, hotspot
included, until Wi-Fi is turned off and on; then the framework's
`setCountryCodeNative(VN)` goes through `driver_cmd` and phy0 switches to `VN`.
At boot the framework skips it (its stored driver country is already VN and the client
interface is never idle, since it auto-connects). The radio's actual power is 20 dBm
(`iw dev wlan0 info`), within Vietnam's 2.4 GHz limit. Tried without fixing the boot case:
- `CONFIG_CFG80211_CERTIFICATION_ONUS` + `CONFIG_ATH_REG_DYNAMIC_USER_REG_HINTS`
  (gts7l.fragment). Needed: without them ath11k drops every user hint ("Country Setting
  is not allowed"), so neither `driver_cmd` nor `iw reg set VN` did anything. With them
  `iw reg set VN` and the framework's set work at runtime.
- Kernel patch 0290: ath11k starts no 802.11d scan unless `ath11k.enable_11d=1`, so
  nearby access points cannot pick the country. It did not change the boot case (no 11d
  event and no regulatory change event appear after boot; the radio is US from the start).
- `config_wifiStaDynamicCountryCodeUpdateSupported` (rro-wifi): no visible effect at boot.
- `country=VN` in the supplicant config: no effect at boot either.
Next step: an `CONFIG_ATH11K_DEBUG` kernel with `debug_mask` for REG/WMI to see the order
of the firmware's default domain and the first user hint at boot.

Open:
- DHCP never reaching the AP after a forced join (once, after ~7 h uptime with suspend
  cycles; the tablet's TX after EAPOL looked stalled). If it comes back, before rebooting:
  `tc -s qdisc show dev wlan0`, `iw dev wlan0 station dump` (tx packets/failed),
  `cat /sys/class/net/wlan0/statistics/tx_*`, `dmesg | grep -i ath11k`, and `tcpdump -i
  wlan0` on the tablet during a forced join, to tell a stopped netdev queue (EAPOL goes
  around the qdisc through the nl80211 control port) from frames lost on the air.
- Connecting to a WPA2 network (needs a password from the user), then SoftAP/hotspot through
  hostapd and P2P (`wifi.direct` feature, `p2p_supplicant.conf`).
- The Rust HAL's clippy failed only on arm64 (`c_char` is `u8` there): `netdev.rs` reads
  `sa_data` bytes with `to_ne_bytes` now.


## 24. microG, Play Store and Aurora Store, as user apps (2026-11-25)

The ROM carries no Google apps (the user's choice): unlike the PC product, `aosp_gts7l.mk`
does not include `microg.mk` and has no Play Store. `tools/gts7l-google-apps.sh` installs them
over adb, into userdata, so they survive `gts7l-android-flash.sh --keep-data`:

- microG GmsCore (`com.google.android.gms` 0.3.18), the APK of `tools/fetch-apps.sh microg`
  (one APK for every ABI) patched by `tools/gts7l-microg-patch.sh`, with its runtime
  permissions granted. microG's `PhoneInfo` hard-codes the mobile network `26207` (O2,
  Germany) for every checkin, so Google registers the device as `device_country=de` and Play
  shows Germany's catalogue: the script replaces it with `MCCMNC` (default `45204`, Vietnam)
  and signs the APK with AOSP's testkey. It replaces a microG signed with microG's key only
  after `adb uninstall com.google.android.gms`, which drops the Google account (sign in again,
  and turn device registration on in microG's settings before the first checkin).
- Google Play Store (`com.android.vending` 50.7.34-31), the arm64 `Phonesky.apk` of
  `google_apis_playstore/arm64-v8a-37.0_r08.zip` (the PC's copy has only `lib/x86_64/`
  libraries), pinned by SHA-256 and signer; extracted into `out/downloads/playstore/`, never
  into git.
- Aurora Store (`com.aurora.store` 4.8.4), F-Droid's build pinned by SHA-256 and signer: an
  open-source client of Google Play's catalogue that needs no privileges, kept as a fallback.

Two framework patches in `tools/patches/` make the first two work without being system apps:

- `aosp17-microg-signature-spoofing.patch`: a preinstalled microG may report Google's signature
  (its `fake-signature` meta-data), and so may an installed `com.google.android.gms` signed with
  microG's release key (certificate SHA-256 `9bd06727…d14165`) or with AOSP's testkey
  (`a40da80a…71bf5dc`, the patched build above). Without it Play Store sees no
  Google signature on GmsCore and microG's self-check fails the spoofing test.
- `aosp17-play-store-user-app.patch`: an installed, non-system `com.android.vending` signed
  with Google Play's key (certificate SHA-256 `f0fd6c5b…60db83`) gets what a preinstalled Play
  Store gets on a GMS device:
  - `AppIdPermissionPolicy.kt`: the signature permissions the emulator image's Play Store
    holds, limited to what Phonesky 50.7 requests: its privileged allowlist
    (`privapp-permissions-google-p.xml`), the `verifier` permissions it holds as the package
    verifier (`GRANT/REVOKE_RUNTIME_PERMISSIONS`, `INSTALL_GRANT_RUNTIME_PERMISSIONS`,
    `GET_APP_METADATA`, `MANAGE_APP_OPS_MODES`, `SET_HARMFUL_APP_WARNINGS`,
    `WRITE_DEVICE_CONFIG`, `ACCESS_INSTANT_APPS`) and the `preinstalled` ones
    (`READ_DEVICE_CONFIG`, `HIDE_NON_SYSTEM_OVERLAY_WINDOWS`, `WRITE_SETTINGS`). Without
    `MANAGE_USERS` it crashes at start on `UserManager.getUserCount()` → `getUsers()`;
    `pm grant` cannot give any of them. `INSTALL_PACKAGES` and `DELETE_PACKAGES` make its
    installs, updates (its own too) and uninstalls silent; `PackageInstaller` checks only the
    permissions there, not `isSystem`.
  - `AppsFilterImpl.java`: force-queryable, like `config_forceQueryablePackages` of the
    emulator's GoogleConfigOverlay (honoured for system apps only), so apps without a
    `<queries>` entry (billing, licensing, `market://` checks) still see it.
  - `DomainVerificationService.java`: its verified app links (`play.google.com`) are approved
    like google.xml's `<app-link>` (also honoured for system apps only).
  - `DeviceIdleController.java`: the `allow-in-power-save` of `gts7l_sysconfig_google.xml`
    applies to it and to microG (signed with microG's release key or testkey) although they
    are not system apps. `DeviceIdleController` reads sysconfig allowlists with
    `MATCH_SYSTEM_ONLY`, so without this only the script's `cmd deviceidle whitelist` exempted
    Play, and that entry went missing after Play updated itself (50.7 to 54.4, 2026-11-26):
    from then on every boot crashed Play ("Google Play Store keeps stopping") in
    `VpaService.startForeground` with `SecurityException: Starting FGS with type
    systemExempted ... requires permissions ... or System exempted`. Play rotates its key
    (54.4 is signed with `7ce83c1b…`, lineage from `f0fd6c5b…`); `hasSigningCertificate`
    accepts past certificates, as `hasSha256Certificate` does in the other three files.

All four are keyed on the signing certificate, so another app with the same package name gets
nothing.

What stays different from a preinstalled Play Store, on purpose:

- It is not the package verifier (`PackageManagerService` picks verifiers among system apps
  only), so installs never wait on Play Protect; it gets the verifier's permissions instead.
- google.xml's `allow-in-power-save-except-idle` becomes the full `allow-in-power-save` in
  `aosp-device/gts7l/gts7l_sysconfig_google.xml` (with microG's Doze and Data Saver entries):
  `-except-idle` does not exempt Play's `systemExempted` foreground services, and
  `VpaService`/`DownloadService` crash `com.android.vending` without it. The patch's
  `DeviceIdleController` change makes it count for these user apps; it is read at boot, so a
  Play installed after boot needs the script's `cmd deviceidle whitelist` until the next one.
- The kernel has no `/dev/ashmem`, and libcutils uses memfd only for apps targeting SDK 37+:
  `sys.use_memfd=true` (product properties) makes Play's (SDK 36) `CursorWindow`s work.
- `whitelisted-staged-installer` (Mainline/APEX trains), `rollback-whitelisted-app` and
  `update-ownership` of `com.google.android.gms` are left out: Google's module trains do not
  match this ROM's APEX keys, and Play must not own updates of microG. Play may offer Google's
  Play services as an update to microG; it fails on the signature (microG's real certificate
  differs), so turn off auto-update for it if Play keeps retrying.

After a flash with the patch, check on the tablet (after running the script):

```bash
adb shell dumpsys package com.android.vending | grep -E 'MANAGE_USERS|INSTALL_PACKAGES|READ_DEVICE_CONFIG|GRANT_RUNTIME_PERMISSIONS'
```

Every line should say `granted=true`. Then `adb shell pm get-app-links com.android.vending`
(`play.google.com: system_configured`), `adb shell dumpsys package queries | sed -n '/via forceQueryable/,/via package/p'`
(lists `com.android.vending`), Play opens without crashing, installs, updates and uninstalls
an app without a prompt, and `adb shell dumpsys package <app> | grep installerPackageName`
names `com.android.vending`. Google's own Play services do not work as a user app either: they crash in
`UsageReportingChimeraService` on `getUsers()` and on `isSafetyCenterEnabled` (Safety Center
permissions), so microG stays the GmsCore.

After installing: open microG settings, turn on device registration (checkin) and cloud
messaging, add the Google account, then open Play Store. With device registration off, Play
signs in but shows "Error retrieving information from server. DF-DFERH-01" (logcat: Finsky
`Unexpected android-id = 0`, HTTP 400 from `fdfe/toc`); turn it on, wait for microG's
`GmsCheckinSvc: Checked in as …`, then `adb shell am force-stop com.android.vending` and reopen
Play (verified 2026-11-25: store pages load).

**Sign-in from other apps needs microG 0.3.18.** With 0.3.16.1 and 0.3.17, signing in to Aurora
Store with its "microG" option spins forever: logcat shows `Permission Denial: starting Intent {
cmp=com.google.android.gms/org.microg.gms.auth.AskPackageOverrideActivity … } … not exported`.
This is microG's bug, not the user-app setup (a system microG fails the same way,
microg/GmsCore#3853): the fix for GHSA-rp4p-8x89-jhv5 made `AskPermissionActivity` and
`AskPackageOverrideActivity` non-exported, but `AccountAuthenticator.getAuthToken()` still put
them raw into `KEY_INTENT`, and `AccountManager` starts that intent from the calling app's
process. 0.3.18 (commit 342c280) wraps both in the exported `UnpackingRedirectActivity`, which
starts them through a PendingIntent of microG's own, so AOSP's `AccountManagerService`
(`checkKeyIntent`: the activity belongs to the authenticator's own package) and the activity
start both pass. No framework change is needed for it. Upgrading in place (`adb install -r`)
keeps the account and settings.

What a user-app microG still lacks next to a preinstalled one (`privapp-permissions-microg.xml`):
the privileged permissions are not granted, since `pm grant` cannot grant them. The one that
matters for push messaging is `CHANGE_DEVICE_IDLE_TEMP_WHITELIST`: microG's `McsService` puts
the app a message is for on the temporary power allowlist for 10 s (`PowerExemptionManager.
addToTemporaryAllowList`), so it may start a service from the background and reach the network
in Doze; without it the message is still delivered, but an app that starts a background
service to handle it can fail. `START_ACTIVITIES_FROM_BACKGROUND` lets microG open its consent
dialogs from the background. The others (`INSTALL_LOCATION_PROVIDER`, `LOCATION_HARDWARE`,
`UPDATE_APP_OPS_STATS`, `INTERACT_ACROSS_USERS`, `MANAGE_USB`, `MODIFY_PHONE_STATE`,
`NETWORK_SCAN`, `DUMP`, `WATCH_APPOPS`, `UPDATE_DEVICE_STATS`, the credential-service ones) are
for the system network location provider, multi-user and the credential manager, none of which
Google sign-in, checkin, push or Play Store need. Account authenticator (`com.google`), the
`com.google.android.gsf.gservices` provider and checkin need no privileges. A user-app microG
reads no `/product/etc/microg.xml`, so checkin and cloud messaging start off (turn them on as
above), and SafetyNet/DroidGuard too (turn them on in microG settings if an app needs Play
Integrity).

## 25. Fingerprint: not possible, so not offered (2026-11-27)

Reported: Settings > Security > Fingerprint could not enroll a finger. The build carried AOSP's
virtual HAL (`com.android.hardware.biometrics.fingerprint.virtual`, an under-display sensor at
`800:2240:100`, for the lockdown tests of docs/lockdown-biometric.md), so Settings showed a
target on the screen that only `tools/fp.sh touch` over adb can satisfy; the real side-key
sensor was never involved.

### Hardware (stock DTBO `gts7l-stock/ap/dtbo/08_id0_rev0.dts`, stock kernel strings)

| | |
|---|---|
| sensor | Goodix **GW36T1**, capacitive, in the power key (`goodix,chip_id = "GW36T1"`) |
| bus | SPI on QUP **SE7** (`qupv3_se7_spi`, `0x99c000`, pins gpio20-23, function `qup7`), 9.6 MHz |
| GPIOs | reset gpio127, IRQ gpio63, LDO enable gpio117 |
| stock driver | Samsung `goodix_fp` (`/dev/goodix_fp`), `gfspi@0` under `soc` with `tz: 1`: Linux only votes the SE7 clock and switches power/reset; the `gfspi-spi@0` child of the SPI controller is the factory-binary variant |
| stock userspace | `vendor.samsung.hardware.biometrics.fingerprint@3.0-service` + Samsung `bauth` libraries, talking through `/dev/qseecom` to the TAs `fingerpr`/`securefp` (and `authhat`) in the modem partition's `image/` |

The sibling Tab S7+ (gts7xl-mainline, `docs/fingerprint.md`) has the same split on the same
SE7 pins: touching gpio20-23 from Linux resets the SoC (an XPU violation), which is why our
DTS keeps `gpio-reserved-ranges = <20 4>`. Images, matching and templates exist only inside
Samsung's TA.

### Why there is no working path

- **Direct SPI from Linux (a Rust HAL reading the sensor):** the SE7 registers and pins are
  locked to TrustZone; any access resets the SoC. Even with access, GW36T1's protocol and the
  image matcher are undocumented (Goodix ships them only inside the TA).
- **Through Samsung's TA:** mainline `qcom_scm` finds QSEE (`qseecom: found qseecom with
  version 0x1402000`) but offers no way to load an app (only lookups of the UEFI-variable
  app), and there is no `/dev/qseecom`. Using the TA would need a port of the downstream
  qseecom ABI (app loading from `.mdt`/`.bXX`, listeners, dma-buf for ION), `qseecomd`-style
  storage listeners, the `goodix_fp` clock/power ioctls, and either Samsung's closed bionic
  HAL stack or a reverse-engineered `bauth`/TA command protocol. Weeks, closed code at every
  layer, and the TA may refuse on an orange (unlocked) boot state. Out of scope for now.
- **Finger-detect only (IRQ gpio63):** the sensor raises it only after TrustZone configures
  it over SPI, and detection is not identification: accepting any touch would let anyone
  unlock. Not done.

### What the build does

gts7l is a real device, so it uses only real drivers: `aosp_gts7l.mk` no longer installs the
virtual HAL, its properties or `android.hardware.fingerprint.xml`, and the SystemUI rule for
it (`sepolicy-system_ext/platform_app.te`) is gone. Without the feature, Settings hides the
Fingerprint entry, the "Fingerprint + PIN" choices and the lock screen's fingerprint hints;
screen lock is PIN, pattern or password. The lockdown/boot-unlock patches and the RRO stay: with
no strong biometric they change nothing.


### The real sensor: plan (2026-11-27)

The user wants the real sensor, so the TrustZone path is the plan, in three steps, each in its
own session and branch:

1. **Kernel (feasibility gate):** `qcom_scm` QSEE app loading on mainline (QSEOS app start from
   the `.mdt`/`.bXX` split images in a DMA buffer, send command with request/response buffers,
   shutdown, listener requests if a TA raises them), a small char device for userspace, and a
   `goodix_fp` platform driver: LDO gpio117, reset gpio127, IRQ gpio63, and the SE7 clock vote
   (`GCC_QUPV3_WRAP0_S7_CLK` + wrapper AHB clocks, interconnect) that TrustZone needs while it
   drives the bus. gpio20-23 stay reserved. Test order: Qualcomm's sample TA `smplap64`, then
   `fingerpr`/`authhat`, all already on the tablet in `/mnt/vendor/apnhlos/image/`.
2. **TA protocol:** the stock HAL (`vendor.samsung.hardware.biometrics.fingerprint@3.0-service`)
   reaches the TAs only through `libbauthtzcommon.so` (`QSEECom_start_app[_V2]`,
   `QSEECom_send_cmd`, `QSEECom_set_bandwidth`, `QSEECom_shutdown_app`; TA `fingerpr` or the
   APEX copy `/apex/com.samsung.android.biometrics.fingerprint/etc/ta/fpta`, `securefp`,
   `authhat`, `skm`) and keeps encrypted templates in `/data/vendor/biometrics` and
   `/efs/biometrics`. The command buffers (session open, sensor power, enroll, identify,
   enumerate, remove, template load/save, auth token) are recovered from `libbauthserver.so`
   and `libbauthtzcommon.so` of the stock vendor image.
3. **HAL:** an AIDL `IFingerprint` HAL in Rust (side-key sensor, `POWER_BUTTON` type, `STRONG`)
   on top of 1 and 2, the `android.hardware.fingerprint.xml` feature back, sepolicy, then
   enroll and unlock tested on the tablet. The TA's auth tokens are HMAC'd with a TrustZone key
   our software KeyMint does not share: keyguard unlock does not need them verified, keys
   bound to biometric auth would not work.

### Step 1: kernel side and the feasibility gate (2026-11-27)

**State at the end of step 1** (details in the rounds below; the fifth round superseded the
blockers of the rounds before it):

| | |
|---|---|
| works | `goodix_fp_tz` (patches 0303-0305): power gpio117, reset gpio127, IRQ gpio63 (the sensor raises it after power-on and reset), SE7 + QUP wrapper clock and interconnect votes |
| works | **legacy QSEOS path** (`/dev/qseecom`, patches 0300-0302): `securefp` starts from Linux and answers Type_Check (status 0, value 6), Prepare (0xA040 each way, status 0), Enroll_Init (status 0), Enroll_Do (fpop 4: waiting for the finger) and takes the 1 MiB control op (TA status 0x33 for raw capture op 0x0C without further setup) |
| works | QTEE objects through mainline `qcomtee` (`/dev/tee0`, built in, patch 0306): Samsung TAs load through the QSEECom compat loader; that channel carries only ~3.6 KiB per call, so the HAL uses `/dev/qseecom` instead |
| open | no finger interrupt arrived while `Enroll_Do` waited (two windows, 45 s + 90 s + 10 min); it is not known whether the key was touched, so the first real capture is still to be done |
| open | right after that 10-minute wait, the next app start hung the tablet hard (adb shell and `adb reboot` dead); needs a manual reset and a look at the shutdown of a TA left in `Enroll_Do` |

Patches 0300-0305 (`aosp-device/gts7l/kernel/patches/`), fragment: `CONFIG_QCOM_QSEECOM_USER=y`,
`CONFIG_GOODIX_FP_TZ=y`, `CONFIG_QCOM_QSEECOM_UEFISECAPP` off.

| patch | what |
|---|---|
| 0300 | `qcom_scm`: `qcom_scm_qseecom_app_start()` (QSEE OS app manager cmd 1, SMC `0x72000101`: mdt length, image length, physical address, all values) and `qcom_scm_qseecom_app_shutdown()` (cmd 2); a call that returns `QSEECOM_RESULT_INCOMPLETE` (an app asking for a listener service) is answered with a failure (listener service cmd 3) and logged instead of leaving the app blocked |
| 0301 | `/dev/qseecom`, an ABI of our own (below), on an auxiliary device of `qcom_qseecom` |
| 0302 | `samsung,gts7l` in the qseecom allowlist |
| 0303-0305 | `goodix,gw36t1` binding, `goodix_fp_tz` driver (`/dev/goodix_fp`), the DT node |

**Result of the first round: the legacy app start fails** (but see the second round below). QSEE answers (`version 0x1402000`, QSEE 5.2); app lookup
works and shows what the bootloader started: `keymaster64` (app id 1), `qcom.tz.uefisecapp` (2),
`tz_iccc` (6); `fingerpr`, `securefp`, `authhat`, `skm`, `smplap64` are not running. Every app
start from Linux is refused the same way, for `smplap64`, `smplap32`, `authhat`, `skm`, `fingerpr`,
`securefp`: SMC status **-2** (`QCOM_SCM_EINVAL_ARG`) with result **`0xffffffd1` (-47)**, about
0.1 ms after the call, so no TA ever ran and no command could be sent. Tested on kernel #40 with
the same code built as a test module that issues the SMCs itself (`out/fptest/` in the session
worktree, not committed); what was ruled out:

- **Image buffer:** TZ memory with an SHM bridge (as mainline `qcom_tzmem` makes it), plain DMA
  memory without a bridge, 4 MiB aligned, below 4 GiB (`0xfda00000`, `0xa8cb0000`) and above
  (`0x18e560000`), image length exact or page aligned: always -47. The bridge encoding of
  mainline equals Samsung's `qtee_shmbridge.c` (pfn|RW, ipfn|RW, size|1<<9, VMID_HLOS).
- **Call form:** `IS_CALL_AVAIL` says 0x32000101/02/03/05 and the send call exist; SMC64 and
  SMC32 give the same; arginfo with the address as buffer instead of value gives -10 (so the
  three values are what TZ expects, as in Samsung's `qseecom.c`).
- **Image contents:** -47 comes with a zeroed image too, and with a real `.mdt` whose `e_phnum`
  is cleared; an image cut short (length = mdt only, or 8-64 KiB of `smplap64`) gives -1 after
  ~2 ms instead. So TZ checks the layout first and -47 is a later step that does not depend on
  the image: most likely the secure-app memory (allocation in, or protection of, the apps region)
  or a policy check, not authentication.
- **Common lib:** `cmnlib64`/`cmnlib` via LOAD_SERVICES_IMAGE (cmd 7) return success at once
  (the bootloader loaded them; even a wrong image "succeeds"), the apps still fail.
- **Apps region:** QSEOS_APP_REGION_NOTIFICATION with the stock `secapp-region`
  (`0x82400000`, `0x3a00000`; it lies in our `removed_mem`) returns -8 (with value arginfo -10):
  the bootloader set it already (stock DT: `qcom,appsbl-qseecom-support`, so stock Linux never
  sends it either).
- **Samsung's TIMA bridge:** Samsung's `qtee_shmbridge.c` also bridges 1 MiB at `0xB0100000`
  (RAM on our kernel); taking those pages and bridging them changed nothing.
- **QSEE log:** a log buffer registered with TZ_OS_REGISTER_LOG_BUFFER stays empty on a failed
  start (it carries app output only).

Crashes (both a TZ reset, no pstore record, tablet back after reboot): freeing a buffer
registered as the QSEE log buffer (the module's `rmmod`), and reading the TZ diag area that
IMEM `0x146bf720` points to (`0x14695000`, XPU protected). Neither belongs in a driver.

Still open, in order of likelihood: what Samsung's TZ checks at -47 (the qseecom heaps and ION
of the stock kernel, `qseecomd`'s listeners being registered before any app start, a
Samsung-only SMC at boot, or a knox/warranty policy); a stock-kernel boot with `qseecom` debug
logs (`/d/tzdbg/qsee_log`) would show the stock order of SMCs, which is the next thing to compare.
Not tried: sending commands to the apps that do run (keymaster64, uefisecapp, tz_iccc).

**Sensor side works** (same driver as a test module plus a DT overlay of the node on kernel #40):
probe with 3 clocks and the gpio63 interrupt; `on` drives gpio117 high and releases gpio127
(high), `off` the reverse; the SPI clock ioctl holds `gcc_qupv3_wrap0_s7_clk` (19.2 MHz) and
the wrapper 0 m/s AHB clocks and releases them; after power-on and reset the sensor raises its
interrupt twice (Goodix reset/boot), which `read()`/`poll()` return. gpio20-23 were never touched.

#### Second round: QTEE object interface (smcinvoke), 2026-11-27

Mainline's `qcomtee` (`drivers/tee/qcomtee`, `CONFIG_QCOMTEE=m`, already in our build as
`/vendor/lib/modules/qcomtee.ko`, not loaded by default) works on this QTEE: `qcom_scm` creates
the `qcomtee` device (the smcinvoke probe call succeeds), loading the module gives `/dev/tee0`.
Tested with a copy of the driver with a test hook (session worktree `out/fptest/qtee/`, notes
in the shared folder), on kernel #40:

| step | result |
|---|---|
| root `registerWithCredentials` (op 5, what mainline and libqcomtee use) | result 2: not on QTEE 5.2; the driver's own version query fails the same way ("QTEE version 0.0.0") |
| root `registerLegacy` (op 1) with CBOR credentials `{1: uid 1000, 6: time ms}` | **client env**; with zeroed credentials the loader later says 20 (`CLIENT_CRED_PARSING_FAILURE`) |
| `open(3)` IAppLoader, `open(122)` CQSEEComCompatAppLoader | both exist (`open(99999)`, `open(0x97)` fail) |
| IAppLoader `loadFromBuffer` | `authhat` 0 (loaded), `smplap64` 12 (`ELF_SIGNATURE_ERROR`: Qualcomm's sample is not signed for this device); over 4 MiB the driver refuses (`MAX_INBOUND_BUFFER_SIZE`, buddy allocator) |
| compat `loadFromRegion` (op 0: memory object with the ELF, name) | **`authhat`, `securefp`, `skm`, `tz_hdm`, `sec_fr`, `engmode` load (0)**; `smplap64` 12; **`fingerpr` 1** (generic), also through IAppLoader `loadFromRegion`, also with the sensor powered and clocked |
| compat `IQSEEComCompat.sendRequest` (op 0) | **`skm` answers** (64-byte reply); `securefp` -90 (`Object_ERROR_DEFUNCT`) at the first request, powered or not |
| compat `lookupTA`/`loadFromBuffer` (ops 2/1) | result 2 (signature differs on this QTEE) |

So the legacy -47 does not matter: TAs load and answer through QTEE objects, the same SMCs
mainline already has. Image: one ELF rebuilt from `.mdt` + `.bXX` (each segment at its
`p_offset`; tool `mkmbn`). Memory objects must be physically contiguous: the TEE shm pool uses
the buddy allocator (4 MiB max), `fingerpr` is 8.4 MiB, so the test used CMA
(`dma_alloc_coherent`) plus an SHM bridge; `alloc_contig_pages` instead reset the SoC (TZ).
Holding QTEE objects keeps `tee_device_unregister` waiting (`rmmod` hangs until reboot).

Still open for the fingerprint: why `fingerpr` fails to load (1) and `securefp` dies at the first
command. Both are the TAs that drive the SPI sensor; candidates: their init needs the stock
listener services (`qseecomd`: secure file system, RPMB) that the smcinvoke path delivers as
callbacks, a correct first command (the stock HAL opens a session before anything else; the
cancel command used here may simply crash `securefp`), or the SE7 bus state (gpio20-23 mux,
which only TrustZone can see). The protocol session (step 2) has the command layouts.

For the HAL: use `/dev/tee0` (generic TEE `TEE_IOC_OBJECT_INVOKE`), `registerLegacy` with CBOR
credentials, compat loader 122 `loadFromRegion(memobj, name)` and `sendRequest(req, rsp,
offsets, is64, req_out, rsp_out, 4 null objects)` (layout of `IQSEEComCompat.h`). Two kernel
changes are needed first: a CMA-backed allocation for memory objects over 4 MiB (`fingerpr`),
and loading `qcomtee` at boot (ueventd/modules.load) with a ueventd rule for `/dev/tee0`. The
legacy `/dev/qseecom` below stays useful for apps the bootloader started (lookup works) but
cannot start apps on this firmware.

#### Third round: `securefp`, the TA this sensor uses (2026-11-27)

The protocol work (`docs/gts7l-fingerprint-tz.md` on branch `claude/gts7l-fp-protocol-11b9ce`)
shows that the GW36T1 is served by **`securefp`** (tl_type 6), not `fingerpr`, so the `fingerpr`
load failure does not matter. With the sensor powered and clocked through `goodix_fp_tz`:

- `securefp` loads through the compat loader (`loadFromRegion`) every time, and reloads fine in
  the same boot after the previous instance was released.
- **It answers**: Type_Check (cmd `0x10`, request `{0x10, 18}`, 64-byte request and response)
  returns status 0 and value 6, the tl_type of the GW36T. Request and response sizes other than
  64/64 give status `0x33` (the TA checks the lengths). The earlier -90 (DEFUNCT) came from
  sending Cancel (`0x0A`) first: Cancel with no operation running kills the TA instance.
- **New blocker: the compat channel carries at most ~3-4 KiB per request.** QTEE answers
  `sendRequest` with -95 (`Object_ERROR_MAXDATA`) once request + response exceed about 3.1 KiB
  (64 + 3072 passes, 64 + 4096, 4096 + 64 and 1984 + 1984 fail). `securefp`'s other commands are
  far larger (Prepare `0xA040` each way, the capture control op `0xFA140`/`0xFA040`, the stock
  shared buffer is `0x1F4140`), so Prepare and a capture could not be sent; no finger test yet.
  The compat object takes no shared-buffer size and its other loader ops (`loadFromBuffer`,
  `lookupTA`) give result 2 whatever the argument shape on this QTEE.
- Compat-loaded apps get no legacy app id (QSEOS lookup by name fails; sends to ids 10-256 fail
  with -22), so the large-buffer legacy send cannot reach them either. Ids 6 and 9 belong to apps
  the bootloader started (6 = `tz_iccc`); probing sent each one a Type_Check request, which they
  answered with an error.

Next options, in order: find how QTEE 5.2 sizes a compat app's shared buffer (the newer
`IQSEEComCompatAppLoader` has no size argument; maybe it comes from the app's metadata or a
newer loader), get the legacy QSEOS_APP_START past -47 (then the 2 MiB legacy send works), or
look at the QTEE `IAppController` of an app loaded by `IAppLoader` for a way to its legacy
command entry.

Kernel pieces for the HAL, committed: patch 0306 (qcomtee shared buffers above 4 MiB from CMA,
inbound messages up to 8 MiB), `CONFIG_QCOMTEE=y` (`/dev/tee0` at boot; the driver's own
version query fails harmlessly with "QTEE version 0.0.0"), ueventd rules for `/dev/tee0`,
`/dev/goodix_fp` and `/dev/qseecom` (0660 system). Not done: `/sys/class/fingerprint/fingerprint/name`
(the HAL can hard-code tl_type 6), sepolicy, a full kernel build and flash.

#### Fourth round: where the compat limit lives (2026-11-27)

- **The ~3.6 KiB limit is QTEE's, not ours.** With patch 0306 in the tested module (8-16 MiB
  inbound messages, logged per call) the message reaches QTEE whole and QTEE itself answers
  -95 (`QCOMTEE_MSG_ERROR_MAXDATA`, "buffers too large"): a 7400-byte message (request 64 +
  response 3584, each sent in and out) passes, 7912 bytes fails. Output buffers alone may be
  large (request/response in 64 + 64, out 4096: OK); a large input with small output buffers gives
  4 (`SIZE_OUT`). So request + response of one `sendRequest` must fit about one 4 KiB page:
  QTEE 5.2 bounces a compat app's request and response through a page-sized buffer. The other
  loader entry points give 2 for every argument shape tried (also `loadFromBuffer` with an extra
  shared-buffer-size argument), and Qualcomm's own compat clients
  (`smcinvoke_kernel.c` of securemsm-kernel) pass the buffers inline with no other mechanism
  (the four memory objects and `embeddedBufOffsets` are for pointers embedded in a request,
  not for the request itself). `securefp` needs 0xA040-byte Prepare buffers and a 2 MiB shared
  buffer, so **the compat channel cannot carry its protocol on this firmware**.
- **Legacy start, more ruled out:** registering eight listener services first (ids 10-13,
  `0x2000`-`0x5000`, as `qseecomd` would; TZ accepted all) does not change the -47. The app's
  metadata name is `securefp` (`m=x;n=securefp;p=8:...`), and QSEOS lookup does not see apps that
  QTEE loaded, so the legacy 2 MiB send cannot reach them.
- Still open for -47: TrustZone's device config (`devcfg.img`) has
  `OEM_pil_secure_app_load_region_size` / `OEM_pil_subsys_load_region_*`, which suggests the
  legacy loader wants the image inside a configured physical region (on stock, the
  `qseecom_ta_region` CMA lands at a fixed address); the property table's encoding was not
  decoded. Next: decode devcfg (or read the stock kernel's `qseecom_ta` CMA base from a stock
  boot log, without booting stock) and place the image buffer there.

**Fifth round: the legacy start and send work (2026-11-27).** The stock kernel (4.19,
`vmlinux-to-elf` on `gts7l-stock/ap/boot-unpacked/kernel`) issues the same SMCs as ours:
`qseecom_scm_call` maps APP_START to `0x32000101` with arginfo 3 (mdt_len, img_len, phys) and
the send to `0x30000001` with arginfo `0x885`; probe only asks two feature versions and skips
the region notification (`appsbl-qseecom-support`). No Samsung-only step, no hyp_assign, and
`securefp`/`fingerpr` are 64-bit ELFs (so no 32-bit `cmnlib` is missing). The answer was in
TrustZone itself (`tz.mbn` from the BL tar, segment at `0x1c03b000`): the SMC table entry for
`0x32000101` points to a handler that first checks that `[phys, phys + mdt_len + img_len)` is
readable normal-world memory (three attribute lookups) and returns **-47** if not. `img_len` is
therefore the size of the segments *after* the mdt; we passed the total size, so the range ran
`mdt_len` bytes past our page-aligned buffer. With `img_len = size - mdt_len` (`securefp`: mdt
7464, image 4651192) the start succeeds at once (app ids 10, 11, ... per start). This also
explains the old observations: a zeroed image still failed (the check is address based) and a
truncated length gave -1 (the range fit, parsing failed).

The send then failed with status -2 / result -1 while request and response were two separate
`qcom_tzmem` allocations (both below 4 GiB); with both in one buffer, the response right after
the request (the downstream shared-buffer layout), it works. The TZ send handler (`0x30000001`
→ `0x9e3b4` in that segment) refuses with internal error 1 when it cannot map the buffers, and
requires them below 4 GiB for apps without a 64-bit flag. The driver now copies the response
buffer in as well (the HAL presets fields such as the control-op capacity at `rsp+0xFA00C`).

Answers of `securefp` over the legacy path, sensor powered and clocked (`gfptest on clk`):

| command | req / rsp | answer |
|---|---|---|
| Type_Check `{0x10, 18}` | 0x40 / 0x40 | status 0, value 6 |
| Prepare `{1}` (op flag 0 or 1) | 0xA040 / 0xA040 | fpop 0, status 0, no out data |
| Control op `0x0C` raw capture, capacity 0x3D400 | 0xFA140 / 0xFA040 | fpop 0, status 0x33 |
| Enroll_Init user `"0"`, bio idx 1, type 7, `/data/vendor/biometrics` | 0x180 / 0x40 | status 0 |
| Enroll_Do `{3, op 1}` | 0x40 / 0x47440 | **fpop 4** (wait for the finger interrupt), `rsp+8` = 0xffffffff |

The test tool (`out/fptest/tool/qseetest -l SECS`) then enables the IRQ and waits; on fpop
3/4 it waits for the interrupt and sends `Enroll_Do` again. In three windows (45 s, 90 s,
10 min) no interrupt came after the TA's own sensor setup (gpio63 count stayed 1); whether the
power key was touched during them is not known. The next app start after the 10-minute run
hung the tablet (no shell, `adb reboot` timed out); a manual reset is needed. Likely cause to
check: the app was shut down while parked in `Enroll_Do`'s wait; a HAL should send Cancel
(`0x0A`) before shutdown.

**Sixth round: real touches (2026-11-27).** With the user touching the power key during
60 s windows (`out/fptest` `cap.sh`: sensor power cycled, IRQ on, `securefp` started, Type_Check,
Prepare, Enroll_Init, then `Enroll_Do` in the fpop loop; gpio63 level sampled every 50 ms):

- **The finger interrupt works.** Twice a touch raised gpio63 interrupts while `Enroll_Do` was
  parked in fpop 4 (once 49 s into a window, once three interrupts within 1 s). After them the
  TA moved on by itself: fpop 4, 4, then **fpop 5** (finger down), **fpop 6**, and then fpop 0
  with **status 0x27** and `rsp+0xC` = 0x88000000; no image data in the response. So the
  sensor, its interrupt and the TA's SPI access to the sensor all work from our kernel.
  Status 0x27 is not decoded yet (candidates: no `Hat_OP`/key before enroll, or no
  calibration from a second `Prepare`); the QSEE log buffer stays empty (the TA does not log
  on this ship firmware).
- **No sign that it is unreliable.** Every window without an interrupt (gpio63 stayed low) was
  one in which the user, asked afterwards, had not touched the key (18:47, a 5-minute window at
  19:05); four windows before the 18:38 reboot are unconfirmed. Changed meanwhile, harmlessly:
  the sensor is power cycled before each run, gpio63 has no pull while powered (stock
  `gfspi_drdypin_active`, now in the test overlay); the SE7 clock stays at 19.2 MHz. Stock's
  `GF_IOC_ENABLE_SPI_CLK` only takes a wake lock (`gw3x_platform.c`), it votes no clocks.
- **Start securefp once per boot.** A second app start in the same boot, after a clean Cancel
  and shutdown, reset the SoC (console log ends in the start call); before that, six restarts in
  one boot had worked. The stock HAL keeps the TA loaded; the tests now keep one client holding it
  (`qseetest -k`), and a HAL should do the same.
- **Hazards found.** Calling `Enroll_Do` again right away while it keeps answering at once
  (a test loop that resent every 100 ms, 186 calls) **reset the SoC** (TZ crash, tablet
  rebooted by itself). Shutting the app down while `Enroll_Do` is parked in fpop 4 can hang the
  next app start (fifth round); Cancel (`0x0A`, 0x40/0x40) first returns fpop 0 status 0 and
  the shutdown is then clean, every time. A HAL must: send Cancel before shutdown, never resend
  `Enroll_Do` without an fpop that asks for it, and keep the sensor IRQ disabled while it switches
  the sensor's power (856 spurious interrupts during one power cycle).

#### `/dev/qseecom` ABI (`include/uapi/misc/qcom_qseecom.h`, magic `0xF7`)

One open file = one client of one app. Mode 0600 (root); `ueventd.gts7l.rc` makes it 0660 system.

| ioctl | argument | |
|---|---|---|
| `QSEECOM_IOC_APP_LOAD` `_IOWR(0xF7, 1)` | `struct qseecom_app_load { char name[64]; u64 image; u32 image_size, mdt_size; u32 app_id /*out*/, flags /*out*/; }` | binds the file to app `name`: looked up first; if not running and `image` is set, started from the image (`.mdt` then `.b00`..`.bNN` concatenated, `mdt_size` = size of the `.mdt`, at most 32 MiB). `flags & QSEECOM_APP_ALREADY_LOADED`: was running already (also when an earlier client of this boot started it) |
| `QSEECOM_IOC_APP_SEND` `_IOW(0xF7, 2)` | `struct qseecom_app_send { u64 req, rsp; u32 req_size, rsp_size; }` | calls the app; both buffers 1 byte to 1 MiB, both copied in (preset response fields reach the app) to one TZ buffer with the response right after the request; the whole response buffer is copied back |
| `QSEECOM_IOC_APP_UNLOAD` `_IO(0xF7, 3)` | - | drops the binding (as close does). Apps are never shut down: a second start in one boot reset the SoC, so an app runs until reboot and a restarted HAL binds to it again |

Errors: `EBUSY` already bound, `ENODEV` not bound, `ENOENT` not running and no image, `EPERM`
TZ refused the start (result in dmesg), `EIO` TZ failed the call, `EINVAL`, `ENOMEM`.
The user library reads `/mnt/vendor/apnhlos/image/<name>.mdt` and the `.bXX` files listed by the
ELF's `e_phnum` itself (the firmware path of the kernel is `/mnt/vendor/firmware`). The stock HAL
may instead load the APEX copy `/apex/com.samsung.android.biometrics.fingerprint/etc/ta/fpta`, a
single ELF: its `.mdt` part is the ELF header + program headers + hash segment, the same layout.
Missing compared with downstream: listeners (requests fail), `send_modified_cmd` (ION fds
patched into the request as physical addresses), bandwidth votes (stock DT says
`qcom,no-clock-support`).

#### `/dev/goodix_fp` ABI (`drivers/misc/goodix_fp_tz.c`)

Samsung's ioctl numbers (magic `'g'`): `GF_IOC_RESET` 2 (reset low 3 ms, wait 10 ms; needs
power), `GF_IOC_ENABLE_IRQ` 3 / `DISABLE_IRQ` 4 (also IRQ wake), `GF_IOC_ENABLE_SPI_CLK` 5 (`u32`
Hz, 0 = leave the rate; clocks + QUP interconnect votes + stay awake), `DISABLE_SPI_CLK` 6,
`GF_IOC_ENABLE_POWER` 7 (LDO on, 11 ms, reset released) / `DISABLE_POWER` 8, `GF_IOC_GET_ORIENT`
22 (`u32`). `read()` blocks until an interrupt came since the last read and returns the count
(`u32`); `poll()` gives `POLLIN`; each interrupt is a 1 s wakeup event. Last close drops IRQ and
clocks (power stays). Sysfs `state`: `power clocks irq count`. Mode 0600.

### Step 3: the HAL (2026-11-27)

`aosp-device/hals/fingerprint` (in `hals.list`): `android.hardware.biometrics.fingerprint-service.gts7l`,
an AIDL `IFingerprint` V5 HAL in Rust, one sensor, `POWER_BUTTON`, `STRONG`, four fingers per
user, plus `fpctl` (`/vendor/bin/fpctl enroll USER SLOT OUT | identify USER FILE...`), the same
flows from a root shell. Layout: `qsee.rs` (`/dev/qseecom` client, image = `.mdt` + `.bNN`),
`sensor.rs` (`/dev/goodix_fp`: power cycle with the IRQ off, clock vote, finger wait on
`poll` + a cancel eventfd), `securefp.rs` (the commands of docs/gts7l-fingerprint-tz.md),
`engine.rs` (enroll/identify driven by the fpops), `store.rs` (templates), `hal.rs`
(`IFingerprint`/`ISession`). The hal.mk adds `android.hardware.fingerprint.xml`; the RRO sets
`config_is_powerbutton_fps` and `config_sfps_sensor_props` (display 0, `1600,560`, radius 90:
the right long edge near the top in the natural portrait orientation), which the HAL also
reports.

What the TA wants, found on the tablet with `fpctl` and in `securefp`'s code (`tz` addresses
are the TA's, `bas` the stock HAL's):

- **Start once per boot.** A second start of `securefp` in the same boot reset the SoC; the HAL
  starts it on first use and holds it, and `/dev/qseecom` no longer shuts apps down (patch 0301,
  step 1's a0f6714), so a restarted HAL binds to the running app.
- **One capture per `Prepare` + `Enroll_Init`.** After a capture `Enroll_Do` answers fpop 0 with
  the same progress again and again instead of waiting for a new touch. The stock
  `FPBAuthService::enroll` goes back to its top after every capture (`bas 0x57930` →
  `0x56dd4`); doing `Prepare` + `Enroll_Init` before each `Enroll_Do` round gives a fresh
  capture, and the TA keeps the progress (`Enroll_Init` does not reset it; `Enroll_Final`
  does). Control op `0x18` between captures answers fpop 0 at once and is not needed.
- **`Enroll_Do` response:** `+0x0C` capture result (`0x88000000`: too little finger), `+0x10`
  percentage, `+0x14` accepted captures, `+0x18` their total (`tz 0x45d0`). Twenty captures
  make 100%.
- **Status 0x27** is the Goodix library's "bad image" (`gf_enroll`, `tz 0x170c8`: base data
  average ≤ 0x707, result `0x88000000`): a rejected capture, not an authentication failure; the
  HAL reports `PARTIAL` and goes on.
- **The template comes with the 100% `Enroll_Do`** (`rsp+0x1C`, length at `rsp+0x3D41C`,
  95 KB); `Enroll_Final` returns no data (`final_enroll_stub`, `tz 0x8f80`, zeroes the
  length). Stored as `/data/vendor/biometrics/fp/User_<user>/<user>_<slot>tmpl.dat`, with the
  gatekeeper SID and the authenticator id next to it.
- **Hat_OP is not needed.** Without the gatekeeper token check (which our software gatekeeper
  cannot pass, docs/gts7l-fingerprint-tz.md §10.1) enroll and identify work; the TA stores
  SID 0 and its own auth tokens carry user id 1. The HAL checks the enroll token's challenge
  against its own `generateChallenge` and stores the token's user id; it signs the
  `onAuthenticationSucceeded` token with nothing (zero MAC), so keystore keys bound to
  fingerprint auth do not work, keyguard unlock does.
- **`Identify_Do`:** `+0x10` score, `+0x14` matched slot (0 = none), status 0 on a match,
  **0x20** on no match; a match also brings the TA's 69-byte token at `rsp+0x47440`.
- **Never shut down while parked.** The HAL sends Cancel (`0x0A`) when it drops a capture that
  waits for the finger; the sensor is powered off between operations.

`fpctl` on the tablet (kernel #40 with step 1's test modules, a holder process keeping
`securefp`): enroll of the index finger in 20 touches → 95 KB template; the same finger →
match, score 75, slot 1; the thumb, three touches → status 0x20 each time, rejected. Once the
tablet rebooted by itself in the middle of an enrollment (51%); a full press of the power key
(screen off and suspend while the TA captured) is the suspect, not seen again.

### Result (2026-11-27)

- Build `eng.caoanh.20261127.1529` (this branch: no virtual HAL, no feature, no SystemUI rule)
  flashed with `tools/gts7l-android-flash.sh --yes --keep-data`: no fingerprint feature,
  service or process; Settings > Security & privacy shows "Device unlock: Screen lock" only;
  `android.settings.FINGERPRINT_ENROLL` closes at once. Before, on `eng.caoanh.20261127.1052`,
  the virtual HAL's enroll intro opened as a clipped dialog that touch could not drive.
- The real sensor, steps 1 and 2 (branches `claude/gts7l-fp-kernel-f03b30`,
  `claude/gts7l-fp-protocol-11b9ce`, not merged): `goodix_fp_tz` powers, resets and clocks the
  GW36T1 and gets its IRQ; `securefp` (the GW36T1's TA) loads through mainline `qcomtee` and
  answers Type_Check. **Blocked:** QTEE 5.2's compat channel carries at most about one 4 KiB
  page of request + response per call, and `securefp` needs 0xA040-byte Prepare buffers and a
  2 MiB shared buffer; the legacy QSEOS app start (which has the large buffer) fails with -47
  on this firmware. No capture, enroll or identify, so no HAL (step 3 not started). Open lead:
  the legacy loader may want the image inside a TrustZone-configured region (`devcfg.img`
  `OEM_pil_secure_app_load_region_*`), see the kernel branch's §25.

### Enroll screen in the hypr desktop (2026-11-27)

With the real HAL (build `eng.caoanh.20261127.1953`), Settings' side-key enrollment could not be
used on the tablet:

- In a tile of the hypr desktop, Settings refused with "Exit split screen to set up Fingerprint
  Unlock": `BiometricUtils.isSplitScreenEnrollmentDisabled()` treats any multi-window mode as
  split screen and skips the check only on `FEATURE_PC`.
  `tools/patches/aosp17-settings-sfps-enroll-desktop.patch` also skips it in freeform windows:
  only udfps needs the whole screen for its overlay.
- The way out, `fullscreen` (ALT+F), moved Settings out of the desk, where Shell gave it an app
  handle. With HyprBar in place of the status bar the handle is never shown, yet its spy window
  (`Embedded{Caption of Task=N}`) covered the whole task and stole every press longer than a tap
  (`InputDispatcher: ... is stealing input gesture`); the enroll card was also laid out shrunk.
  This hit every app in hypr fullscreen. `WindowDecorStyle.hidesAppHandle`
  (`tools/patches/aosp17-shell-decor-style.patch`, `HyprDecorations`) drops the handle
  (docs/hypr-desktop.md).

Build `eng.caoanh.20261127.2051` (the HAL work plus these fixes, flashed with `--keep-data`):
Settings in hypr fullscreen has no caption window and a 300 ms press is no longer stolen; Add
fingerprint opens the enroll screen inside the tile and its buttons work. Every touch of the key
during that enrollment came back as acquired PARTIAL ("Press firmly on the sensor"), so no step
counted: a HAL/TA matter, not the UI.

### Settings enroll and unlock work (2026-11-27)

The PARTIAL storm was the HAL, not the sensor. A finger resting on the key keeps raising
interrupts, so the HAL started the next `Prepare` + `Enroll_Init` + `Enroll_Do` round at once
and captured the finger while it was half lifted: status 0x27 with result 0x88000000 (too little
finger), sometimes 0x80000002 or 0x80000008, after nearly every good capture. The good captures
did count in the TA, only the UI kept showing "Press firmly". The HAL now waits until the sensor
stays without interrupts for 700 ms (`Sensor::wait_lift`) before the next enroll round and after
a failed identify, and logs every `Enroll_Do` result.

**The TA keeps the captures of a cancelled enrollment.** The next enrollment, of any user or
slot, goes on from them (it started at 85% once) until one reaches 100%, which resets the
count. Nothing tried drops them: `Enroll_Final` before 100% (alone or after `Enroll_Init`),
`Cancel`, control ops 0x16 (`SET_ENROLL_SESSION`, 0 or 1) and 0x1E (`CLEAN_UP`), another user
or slot, an identify run. So after a cancelled enrollment the next one may finish early, with
some captures from the earlier attempt. Open.

Build `eng.caoanh.20261127.2229` (flashed with `--keep-data`, enrolled fingers kept):

- Settings > Add fingerprint in a hypr tile: 23 touches, 20 counted, 3 rejected as too little
  finger (shown as "Press firmly" once each), 5% per capture up to 100% → slot 3, 80 KB
  template; `dumpsys fingerprint` count 3.
- Lock screen: SystemUI's keyguard authentication matched finger 1 (score 50) and unlocked.
- Earlier on `eng.caoanh.20261127.1953`: Settings enroll in a full-screen window (slots 1 and
  2); a Firefox `BiometricPrompt` matched finger 1 (score 53).

### Wake and unlock with the screen off (2026-11-29)

Wanted: with the screen off and locked, an enrolled finger on the key turns the screen on
unlocked, as on stock. Nothing in the framework stops it: SystemUI's
`KeyguardUpdateMonitor.shouldListenForFingerprint` keeps the keyguard's authentication running
while the device is not interactive (no side-fps "screen on to unlock" gate in AOSP 17;
`config_restToUnlockSupported` and `config_performantAuthDefault` stay false), and
`BiometricUnlockController.calculateModeForFingerprint` answers a match while asleep with
`MODE_WAKE_AND_DISMISS`. The kernel side is in place too: gpio63 has a PDC wake line (75 in
`sm8250_pdc_map`), `goodix_fp_tz` is a wakeup device, `GF_IOC_ENABLE_IRQ` also enables IRQ wake,
and each interrupt is a 1 s wakeup event (the tablet suspends in `s2idle`).

The gap was the time after the match: the HAL drops its clock vote (`pm_relax`) when the
operation ends, so the system could suspend again before system_server and SystemUI handled
`onAuthenticationSucceeded`. The HAL now takes a 3 s kernel wake lock (`/sys/power/wake_lock`,
`gts7l_fingerprint`; sepolicy `wakelock_use`) at every finger interrupt.

The wake lock file is `radio:wakelock 0660` and taking a lock needs `CAP_BLOCK_SUSPEND`, so
the service runs in group `wakelock` with `capabilities BLOCK_SUSPEND` (without them every
write failed, EACCES then EPERM).

Tested on `eng.caoanh.20261129.1909` (vendor rebuilt, flashed with `--keep-data`), password
lock and one finger enrolled: power key to sleep, enrolled finger on the key → the HAL matched
(scores 48, 71, 67) and PowerManager woke with `WAKE_REASON_BIOMETRIC`, keyguard went straight
away (`keyguardDone`), three times out of three; a wrong finger got `onAuthenticationFailed`
and stayed locked. Those touches came 0.4-2 s after the screen went off, before the kernel
entered s2idle (and before the wake lock had its group). Then, after the screen had been off
long enough for repeated `PM: suspend entry (s2idle)`, a touch woke the system from s2idle,
matched (score 58) and unlocked to the desktop (the driver's 1 s wakeup event alone carried
it, the HAL's lock still failed with EPERM).

Typing the password on the Book Cover keyboard (2026-12-02). On the lock screen, the shade
window gives a key to its focused view before SystemUI's keyguard key handler
(`WindowRootView.dispatchKeyEvent`). After a key wake the focused view is a notification row:
Space or Enter clicked it, its activity start went through `dismissKeyguardThenExecute`, and
with a fingerprint enrolled that shows only the side-FPS alternate bouncer, which has no
password field, so the keys typed next went nowhere. Letters did nothing at all
(`pressAnyKeyToAccessBouncer` is off). `tools/patches/aosp17-systemui-keyguard-hard-keyboard.patch`
(apply with `git -C aosp/frameworks/base apply`) has `KeyguardKeyEventInteractor` take
printing and confirm keys first while the state is KEYGUARD and the primary bouncer is not
showing: key down opens the primary (password) bouncer, the event is consumed.

## 26. Where Winds Meet: the SIGSEGV after Resume is not a GPU crash (2026-11-28)

`com.netease.yyvn` (VN build 1.16.6.65751) logs in, reaches the main menu and dies with
SIGSEGV a few seconds after Resume, at "Loading Data... 4%". The game's breakpad handler
swallows the signal (no tombstone), so `tools/gts7l-wwm-catch.sh` freezes the process on the
handler's log line and saves the rt_sigframe from the alternate signal stack.

Three crashes caught (two on GLES, one on Vulkan), all the same:

- `pc = 0`, `lr` = offset `0x1b1cc8` of an anonymous 6.7 MB `r-xp` mapping: the game's own
  script runtime, loaded from memory (Lua 5.1, curl, mbedTLS, protobuf, the NetEase
  `AntiCheatSDKv2`, `hexm/client/...` script names). The code at `lr` is a syscall stub
  (`mov x8, #64` = `write`, then `blr` through a pointer that is NULL), called with
  `x0 = 2`, `x1` = `"PANIC: unprotected error in call to Lua API ("`, `x2 = 45`.
- The frame chain is libc `fputs` → that module's panic handler → a deep Lua VM call chain.
  So a Lua error is raised outside any `pcall` in the game's scripts (the stack holds
  `@hexm/client/entities/local/player_avatar_members/school_gameplay/...` while the world
  loads); Lua's panic handler then tries to print it to stderr, and the module's `write`
  wrapper calls a NULL function pointer. The error text itself was not found in the heap
  regions the stack points to (it may not be a string).
- dmesg has no msm/Adreno fault, hangcheck, IOMMU fault or GMU error at any crash.
- Same `pc`/`lr` offset with GLES (freedreno gallium, `last_graphics_api.tag` = `es3`) and
  with Vulkan (Turnip, `vlk`). On Vulkan the process had 886 `renderD128` mappings and 8247
  mappings in all (on GLES ~7.5k and ~73k): the BO mappings are the GLES driver's and the map
  count is not the limit.

Renderer switch: like on the PC (docs/waydroid-nvidia.md), the game takes Vulkan only when
`/sdcard/Android/data/com.netease.yyvn/files/LocalData/vulkan.tag` (empty, owned by the app)
exists; without it, it runs GLES and never loads `vulkan.freedreno.so`. With the tag, Turnip
loads, "Preparing shaders" runs to completion and the menu renders; the crash after Resume is
unchanged. The tag was created on the tablet on 2026-11-28 (delete it to go back to GLES).

During the first Vulkan shader preparation the tablet rebooted once: the last console log
(pstore) ends with `rpmh_write_batch` `-110` (AMC request timeout from cpufreq's interconnect
vote, `sugov:7`) after ath11k firmware-stat timeouts, CPU at ~80 °C, then the watchdog reset.
No GPU message before it. The second shader run passed. Not followed up here.

Conclusion: the crash is in the game's own Lua scripts, not in Mesa/Turnip/freedreno or the
msm kernel driver; no GPU-side fix applies. What the script fails on is the next question
(a missing Java/SDK result, device or account data, or memory; see the RAM investigation).

Outcome (2026-11-28, same day): the Lua error came from the address space, not from the GPU.
Our kernel had arm64 defconfig's `VA_BITS=52`, so the game's heap sat at `0xf69...`, above
2^47; LuaJIT on arm64 refuses light userdata above 47 bits. With a `CONFIG_ARM64_VA_BITS_39`
kernel (stock is 39 bits too; build `1007`, the wwm-crash-ram session's change) and
`vulkan.tag` present, the game gets into the world (HUD, chat, quests) and Turnip renders it.

## 27. Where Winds Meet: 39-bit user address space (2026-11-28)

`com.netease.yyvn` loaded and reached the main menu (after max_map_count=1048576 and the
3 GB zram swap), then died with SIGSEGV right after Resume. The game's breakpad handler
deadlocks and leaves no tombstone; stopping the process at its `NCCrashHandler` log line
showed a Lua panic ("PANIC: unprotected error in call to Lua API") in the game's script
module, the same on GLES and Vulkan (§26), with every heap pointer at `0xf69…`.

Cause: arm64 defconfig's `CONFIG_ARM64_VA_BITS_52` (5-level page tables). The kernel
places user mappings just under 2^48, above 2^47; the game's Lua rejects such pointers
(LuaJIT-style 47-bit light userdata / tagged values) and panics. Stock's 4.19 kernel
(`extract-ikconfig` on the stock boot.img) and GKI use `CONFIG_ARM64_VA_BITS_39`.
gts7l.fragment now sets VA_BITS_39 (3 levels; user mappings near `0x7a…`). Build
eng.caoanh.20261128.1007: Resume → loading → in the world (Hutuo River), on Vulkan.

Not the cause, checked against stock: memory pressure (lmkd kills and zram use at the
crash are normal), RLIMIT_AS (unlimited), commit (overcommit 1). The dalvik heap now
matches stock's vendor build.prop (growth limit 512m instead of 192m).

## 28. Reset under a heavy Vulkan game (2026-11-28)

Where Winds Meet (`com.netease.yyvn`, Vulkan on Turnip) reset the tablet within seconds to
minutes, mostly while loading. The same tablet runs the game on stock.

What a reset looks like:
- one CPU core stops dead, mostly CPU0, also CPU2, 5 and 7;
- no register access is pending (`CONFIG_TRACE_MMIO_ACCESS` in the pstore ftrace) and the core
  does not answer a pseudo-NMI;
- then either a Linux hard-lockup panic or a silent SoC-requested reset (PMIC PON: PS_HOLD warm
  reset, no UVLO/OCP bits).

Ruled out, each with a run that still reset:
- power and thermal: CPU/GPU clock caps, pinned clocks, the performance governor, VBAT ≥ 3.76 V,
  resets at 65-85 °C;
- the deep cpuidle state;
- GPU runtime PM, the iris video decoder, the TZ drivers;
- the firmware memory carveouts: they are reserved anyway now (patch 0313);
- LLCC/DDR ECC: EDAC_QCOM saw nothing;
- WC vs cached-coherent GPU buffers; the GPU SMMU without `dma-coherent`;
- THP and CONTPTE (kernel built with `TRANSPARENT_HUGEPAGE=n`);
- Turnip `syncdraw,flushall`.

Synthetic loads survived 10 min: memcpy on 8 cores, futex/CAS lock contention with LSE and
LL/SC atomics. Only the game triggered it.

**Workaround:** `debug.mesa.tu.debug=sysmem,nolrz,noubwc`, set as a vendor property in
`aosp_gts7l.mk`. With it the game got through startup loading, "Loading Data" and play. Each of
those three steps had reset every run before. It turns off GMEM binning, LRZ and UBWC in Turnip
and costs GPU speed.

With the workaround the game played for 15 min, then the GPU hung: an a6xx `gpu fault`, a
hangcheck recover, `VK_ERROR_DEVICE_LOST`, and the game aborted. The tablet did not reset. The
devcoredump is kept in `out/gts7l/wwm-crash-2154/`.

Result on kernel #54 (`images-clean`: the committed branch, 39-bit VA, the patches above) with
this property: Where Winds Meet plays at high graphics settings (user-confirmed, 2026-11-28).

Still open:
- which of the three flags matters, and why a GPU-side setting stops a CPU core;
- the kernel UBWC setup (UBWC 4.0, highest bank bit 16, LPDDR5) matches stock's SDE values.

The debug aids stay in the kernel: patches 0310-0312, the lockup detectors, pseudo-NMI, and
pstore ftrace per CPU.

## 29. GPU hang after ~15 min of Where Winds Meet: a false hang interrupt? (2026-11-28)

**Superseded by §30:** the hang is real; the threshold below only made it rarer to catch. The
two patches stay (0315 matches kgsl, 0314 made §30's dumps complete).

With the §28 flags the game played, then lost its Vulkan device after ~15 min (2026-11-28
21:53, uptime 2338 s; evidence in `out/gts7l/wwm-crash-2154/`):

```
adreno 3d00000.gpu: [drm:a6xx_irq] *ERROR* gpu fault ring 0 fence 13497 status 00E59485
    rb 0919/0919 ib1 0000000115706000/02c1 ib2 000000013365E000/016e
recover_worker: hangcheck recover! offending task: Thread-15134 (com.netease.yyvn)
```

`vkQueueSubmit` returned `VK_ERROR_DEVICE_LOST` and the engine asserted (SIGTRAP). The tablet
did not reset. About 2 s before, the UI stalled (InputDispatcher ~2 s per event).

What the dump shows:
- The message comes from `a6xx_fault_detect_irq`, the RBBM *interface hang* interrupt, not
  from the 500 ms hangcheck timer, and not from an SMMU fault (none logged).
- `RBBM_STATUS` 0x00E59485: CP, PC_DCALL, VFD, VPC, SP, HLSQ, RB and LRZ busy; TPL1, UCHE,
  VBIF and CCU idle. A draw was in the shader pipeline; nothing was waiting on memory.
- The ring (crashdec, see below): the hung submit is fence 78998 (`0x13497` = 78999 is the
  last one queued, 78997 retired). Its IB1s: 0x119fb1000, 0x12b472000, 0x1038c9000,
  0x115706000, ... `CP_IB2_BASE` 0x13365e000 (size 0x82e, 0x16e left) is the sysmem render
  pass called from IB1 0x1038c9000; `CP_IB1_BASE` already points at the next IB1, which the
  CP was prefetching (a compute hi-Z chain: depth Z24 1440x900 into four FP16 mips). So the
  hang was a long draw of an ordinary render pass, not a broken command stream.
- The dump has no registers, CP state or debugbus: it was cut at 96 MB, inside the BO list,
  which msm printed before them. The BO holding IB2 is missing too.

Cause: upstream msm programs `RBBM_INTERFACE_HANG_INT_CNTL` with `(1 << 30) | 0x1fffff` for
a650 (16-cycle units: ~57 ms at 587 MHz, longer per draw at lower clocks). kgsl uses
0xcfffff for a650, raised from 0x3fffff because older a6xx report a false hang interrupt on
long running payloads; msm uses 0xcfffff only for a612 and a7xx. Turnip in sysmem mode without
UBWC makes each heavy draw longer than with GMEM, and the msm handler treats the interrupt as a
hang: it kills the submit and the game gets `DEVICE_LOST`. Not a Turnip bug and not one of the
flags as such; the flags only make the draws long enough to cross the short threshold.

Fix (kernel #58, `out/gts7l/images-hang`: images-clean with a new boot.img):
- patch 0315: a650 gets 0xcfffff, as kgsl. A real hang is still caught, by the same interrupt
  or by the hangcheck timer.
- patch 0314: the devcoredump prints the BOs last, so a dump cut short still carries the
  registers, CP state and debugbus.

The Turnip flags stay `sysmem,nolrz,noubwc` (the §28 reset).

Result on kernel #58 with those flags: 30 min in the world (22:25-22:55, quest auto-path
through the burning forest plus camera pans, then the user's own play): no GPU fault, no
hangcheck, no reset; the user confirmed it plays fine.

The audio routes are not in this image (images-clean predates branch
`claude/gts7l-fix-audio-8566a2`): after each boot set them by hand, as in
docs/gts7l-hal/audio.md.

Decoding a msm devcoredump on the host: build crashdec from `aosp/external/mesa3d`
(`meson setup <dir> -Dgallium-drivers= -Dvulkan-drivers= -Dtools=freedreno -Dplatforms=
-Dllvm=disabled ...; ninja src/freedreno/decode/crashdec`, meson from a venv). Kernel 7.3
prints `revision: 650 (06050002)`; crashdec wants `650 (6.5.0.2)`, so fix that line first.
Read the dump on the tablet with one `cat .../devcd*/data > file`: the device drops it after
five minutes.

## 30. GPU hang in Where Winds Meet: a shader preamble on a downsample draw (2026-11-29)

On kernel #58 (§29's 0xcfffff threshold in effect, `RBBM_INTERFACE_HANG_INT_CNTL` read back as
0x40cfffff) the game still lost its device every 5-15 min. Dumps (now complete thanks to patch
0314; crashdec needs the `gmu-hfi:` section cut out, it asserts on it):

| Time | Kernel | What | `RBBM_STATUS` |
|---|---|---|---|
| 21:47 | #58 | hang, no SMMU fault | 0x00e59085 |
| 22:05 | #58, GPU pinned at 670 MHz | SMMU fault: TP/VFD read iova 0, then hang | 0x00800005 |
| 22:26 | #59, `msm.cached_coherent=0` | hang, no SMMU fault | 0x00e794e7 |

The two plain hangs are the same draw: crashdec's estimated location is IB1 offset 0x2e4, right
after a 0x10a-dword IB2 whose last packet is `CP_DRAW_INDX_OFFSET` (tristrip, 4 vertices), and
`CP_ROQ_AVAIL_IB1`/`IB2` are identical (0x00e30039 / 0x00010001): the CP is stuck issuing that
draw. It is the whole content of a sysmem render pass that follows a `CP_WAIT_FOR_IDLE`, so
nothing else is in flight: a bloom downsample, one R11G11B10F texture (1440x900, or 1920x1200
after a settings change) sampled four times into a quarter-size R11G11B10F target. VS and FS are
straight-line code; the FS has a late preamble (`shps`/`getone` ... `shpe`) that loads a UBO,
queries the texture size with `getsize` (a cat5 texture instruction) and stores the results to
consts with `stc`. The draw runs every frame and hangs once in thousands.

Ruled out on the way:
- a too-short hang threshold (§29): the interrupt fires at 0xcfffff, ~330 ms at 670 MHz, on a
  draw that takes microseconds;
- GPU frequency changes: devfreq had switched 13289 times in 28 min, but with `min_freq` pinned
  to 670 MHz the next crash came 5 min later;
- stale CPU-cached data (cached-coherent BOs): with them turned off (a kernel parameter, not
  kept) the hang came after 6 min.

Fix: `debug.mesa.ir3.shader.debug=nopreamble` (a vendor property in `aosp_gts7l.mk`, read by
Mesa as `IR3_SHADER_DEBUG`; it is part of Turnip's shader cache key, so shaders are rebuilt).
With it the user played well past the earlier 5-15 min without a GPU fault (2026-11-29,
kernel #59, build 2111 with the property set at runtime). The SMMU fault at 22:05 (a NULL
read during a `CP_DRAW_INDIRECT_MULTI`) has not come back either; if it does, it is a separate
bug. Costs a little shader speed: uniform work runs per wave instead of once.

Still open: whether the hardware or ir3 is at fault (cat5 in a late preamble on a650), and
whether a narrower change (keep preambles, but no texture instructions in them) is enough.


## 31. Resets while plugged into a PC: the battery ran flat at 900 mA (2026-11-30)

The user saw the tablet reset many times. Every recent boot had the same reason:
`ro.boot.bootreason` and `sys.boot.reason` were `shutdown,battery`, and
`persist.sys.boot.reason.history` held only `shutdown,battery` entries after the last flash.
`/sys/fs/pstore` was empty: no panic, no watchdog. Two of the resets were watched live (07:29
and 07:33 on 2026-11-30): the tablet booted, reached the lock screen, and powered off again
within a minute or two.

State on USB from the host PC, battery at 0%:

| Supply | Reading |
|---|---|
| `max77705-usbc` | online, `usb_type` C (no PD contract), `current_max` 3 A (Rp 3.0 A) |
| `max77705-charger` | `Charging`, **`input_current_limit` 900 mA** |
| `max170xx_battery` | `Discharging`, capacity 0, 3.51 V, `current_now` -15 mA, `current_avg` -71 mA |

The loop: the charger input stayed at the 900 mA that BC1.2 left for a USB 3 port, about 4.5 W
in, less than the tablet uses while it boots and runs. The battery kept discharging while
plugged in, so `max17042_get_status()` reported `Discharging`. BatteryService shuts down at
level 0 unless the status is `Charging` (`shouldShutdownLocked`), so it shut down with
`shutdown,battery`. VBUS then powered the tablet on again, and the cycle repeated without the
battery ever gaining charge.

Cause in our tree: `max77705_usbc` (patch 0053) only set the input limit for a PD contract.
With no contract it left BC1.2's value, although the port's Rp advertised 3 A.

Fix, patch 0316: as a sink without a PD contract, set the input limit from Rp: 3 A, capped by
the 15 W sink policy (2.97 A), or 1.5 A. With Default USB Rp it restores the probe-time
limit. A PD contract still sets its own limit, and a hard reset falls back to Rp.

A second limit sat behind the first: nothing wrote the charger's fast-charge current (`CHG_CC`),
so `constant_charge_current` read 900 mA, and the battery never took more than that whatever
the input allowed. Patch 0317 programs it at probe from the battery node's
`constant-charge-current-max-microamp`, set to 2.5 A (about 0.31 C on the 8000 mAh cell) on
trial. Stock charges at 2.1 A by default (`default_charging_current`) and goes up to 3.15 A
(`max_charging_current`) only with its temperature steps (`swelling_*`), which nothing here
does: watch the battery temperature while it charges at 2.5 A.
Stock also takes 3 A input on Rp 3.0 A (`rp_current_rp3`), as patch 0316 now does.

**Tested** (kernel #62 in `boot`, written from Android's root adb, userdata kept, 2026-11-30
08:30, on the same PC port at 8%): `constant_charge_current` 2.5 A, and the battery charges at
+0.9 A with the screen on (it drained before). The input limit does not hold 2.97 A: the
charger's AICL interrupt (`max77705_aicl_irq`) steps it down 250 mA at a time while VBUS sags
under VCHGIN (4.5 V), and on this PC port and cable it settles at 1.775 A, about 9 W. That is
the port and cable, not the tablet; a PD wall charger gives more.

On a Xiaomi PD wall charger (11:22): the sink took PDO 2, 9 V 3 A. The input limit is 1.65 A,
the 15 W policy and stock's `pd_charging_charge_power`, and the battery charges at +2.44-2.5 A
(the 2.5 A cap) at 38 C, against +0.9 A before. Stock charges faster only with a PPS charger,
through the PCA9468 direct charger (`dc_step_chg_*`, up to 8 A into the battery). We have no
driver for it, and the sink never asks for an APDO.

Patch 0318: on Rp 3.0 A the input target is 3 A, like stock's `rp_current_rp3`. The 14.85 W cap
gave 2.97 A, which the charger reads back as 2.975 A (25 mA steps). `set_ilim()` could never
step under it and logged "cannot set the Rp input limit" on every CC update.

Patch 0319, 25 W (kernel #64, `boot` written over Wi-Fi adb, 2026-11-30 11:46): the sink takes
up to 25 W from a fixed PDO of at most 9 V, above stock's 15 W `pd_charging_charge_power`, and
the battery charges at up to 3.15 A, the charger's maximum and stock's `max_charging_current`.
On the Xiaomi charger: PDO 2, 9 V 3 A, input limit 2.775 A, and the battery averages +2.82 A
(2.61-2.85 A over 3 min, 41-43%, screen on), against +2.5 A at 15 W and +0.9 A before patch
0316. Battery temperature went from 38.6 to 39.5 C. Nothing lowers the current when the battery
is hot yet (stock's `swelling_*` steps), so keep an eye on it. (Since then the health HAL's
charge policy does this: docs/gts7l-charge-policy.md.) 40 W and more needs the PCA9468
direct charger on a PPS source (not done).

Measuring without a USB cable: adb runs over Wi-Fi on the tablet's `wlan0` address, port 5555
(`service.adb.tcp.port`; 192.168.240.x is Waydroid, not the tablet). A logger,
`/data/local/tmp/chglog.sh` started with `setsid nohup` from root adb, appends the supplies'
state to `/data/local/tmp/chg.log` every 10 s.

Not a hardware fault as far as the readings go: the charger, gauge and port all respond, and
the gauge reports health Good at 277 cycles with 6742 of 7255 mAh full capacity. A 0% reading
at 3.51 V open circuit is low for a Li-ion cell, so the gauge's empty point may be set early.
That is a separate question.

Even with the fix, a 5 V port gives at most about 15 W. A heavy game such as Where Winds Meet
can still draw more than that, so use the wall charger (PD, 9 V) for long sessions.

## 32. GPU hang in Where Winds Meet again, with `nopreamble` (2026-12-01)

Build 20261201.0215, kernel #69: the game lost its device after ~18 min of play
(started 05:56, hang 06:14:49). Not a reset and not lmkd: the kernel logged
`gpu fault ring 0 ... status 00E794E7` and `hangcheck recover`, offending task the game's
render thread; 300 ms later the game's crash handler caught `sig=5` (SIGTRAP, its own trap
after `VK_ERROR_DEVICE_LOST`) and died. Every earlier fix was in effect: `max_map_count`
1048576, 3 GiB zram, 39-bit VA, `RBBM_INTERFACE_HANG_INT_CNTL` 0x40cfffff (§29),
`debug.mesa.ir3.shader.debug=nopreamble` (§30). Evidence in
`out/gts7l/wwm-crash-20261201-0614/` (devcoredump, crashdec output, logcat).

The dump (crashdec run with `-f FILE`; it reads stdin otherwise) has the same `RBBM_STATUS`
0x00e794e7 as §30's 22:26 hang, but a different draw: the CP is inside a sysmem IB2 with
0x1a9 of 0x8e9 dwords left, just past the third of three identical indexed draws (trilist,
24 indices) of one 132-instruction lighting fragment shader. `nopreamble` did its job: no
shader has hoisted uniform code or `getsize` any more. But ir3 still emits a preamble to push
UBO ranges into consts (`shps`, `getone`, `mova1`, `ldc.k`, `shpe`; Turnip sets
`push_ubo_with_preamble`), and since such a preamble uses no GPRs it runs as an **early**
preamble (`SP_PS_CNTL_0.EARLYPREAMBLE`, `SP_VS_CNTL_0.EARLYPREAMBLE`). a650 is Mesa's
`a6xx_gen3`, which turns early preambles on; `a6xx_gen4` (a660) keeps them off because of a
hardware quirk.

Change: `debug.mesa.ir3.shader.debug=nopreamble,noearlypreamble`. The UBO pushes then run as
late preambles. The flag is in Turnip's shader cache key, so shaders are rebuilt. Set at
runtime on the tablet on 2026-12-01 06:26 for a play test (lost on reboot; the vendor
property in `aosp_gts7l.mk` keeps it from the next build).
Two more hangs that morning (06:23, 06:31, same `RBBM_STATUS` but 0x00e795e7) came from
game processes whose Vulkan device was created before the property changed, so they still ran
with `nopreamble` alone.

Not proven: §30's hung shader had a late preamble, so early preambles cannot be the whole
story. If the hang comes back with this flag, the next step is no preambles at all
(`nouboopt` as well, UBOs read with `ldc` in the shader), at a larger shader cost.

## 33. Where Winds Meet killed by lmkd at login (2026-12-01)

The game died within a minute of pressing login twice (06:25:47 and 07:15:42, the second with
§32's flags). No crash handler, no GPU fault: lmkd killed it (`oom_score_adj` 50 and 0, RSS
1.8 and 2.2 GB) after killing everything else, while zram still had 2.1-2.5 GB of its 3 GiB
free. Kill reasons, in order:

- `min watermark is breached and swap is low (61924kB < 314572kB)`: lmkd takes free swap as
  `min(SwapFree, easily available RAM x ro.lmk.swap_compression_ratio)`, and the default ratio
  is 1, so whenever RAM is low swap looks low too and the kill floor drops to adj 0. zram here
  compresses about 4.3x (`mm_stat`: 414 MB stored in 96 MB, lzo-rle).
- `min watermark is breached even after kill`: after any kill, if free memory is still under
  the low watermark, lmkd kills down to `ro.lmk.pressure_after_kill_min_score` (default 0).
  The game allocates faster than kswapd and zram reclaim while it loads the world.

Change (vendor properties in `aosp_gts7l.mk`): `ro.lmk.swap_compression_ratio=3` (below the
measured ratio) and `ro.lmk.pressure_after_kill_min_score=201` (foreground, visible and
perceptible apps are no longer killed on that path; the kernel OOM killer remains for a real
exhaustion). Both set at runtime on 2026-12-01 07:18 (`setprop` works because the properties
were unset, then `setprop lmkd.reinit 1`) for a play test.

## 34. Swap instead of kills: 14 GiB of swap through mmd, lmkd like Linux (2026-12-01)

Goal (the user's): an app the user leaves is swapped out and waits, as on desktop Linux, instead
of being killed and losing its state.

Swap (`aosp_gts7l.mk`, `mmd.zram.*` and `mm.zram.maintenance.*` properties):
- AOSP 17's memory daemon `mmd` sets up zram0 once boot completes: 14 GiB (8 GiB until
  2026-12-01 noon, then 12 GiB, raised at the user's request), lz4, zstd as the
  recompression algorithm for pages idle 10-30 min, and an 8 GiB writeback file on /data
  (`/data/per_boot/zram/zram_swap`, on a loop device) for pages idle 15-30 min and for
  incompressible ones, at most 1 GiB a round and 8 GiB a day. Only what is not written back
  takes RAM. The `mmd_enabled` aconfig flag is on in this build; `mmd.zram.enabled` was not.
- init's docs require dropping the fstab zram entry and `swapon_all` when mmd owns zram; both
  are gone (`fstab.gts7l`, `init.gts7l.rc`).
- system_server (`StorageManagerService` -> `ZramMaintenance`) schedules mmd's maintenance only
  at system ready, and only when `mmd.zram.enabled` is set by then; the properties make it run
  every 10 min and without waiting for device idle, which never comes during a game.
- Kernel: `CONFIG_ZRAM_TRACK_ENTRY_ACTIME=y` (fragment) so mmd knows page ages; without it mmd
  marks everything idle at start and waits one idle period ("untracked idle page marker").
- Not available: ActivityManager's per-app writeback after compaction
  (`com.android.server.am.enable_zram_writeback`, on) needs the Android common kernel's
  `ZRAM_ANDROID_IOC_*` ioctls on `/dev/block/zram0`; mainline 7.3 has none, so mmd reports
  `supportsProcessMemoryZramOps` false and only idle writeback runs. Porting those zram patches
  is a separate job.
- SELinux: `mmd_setup` reads the UFS queue's `nr_tags` (denied, logged only because the device
  is permissive). If the device goes enforcing, set `mmd.zram.writeback.use_nr_tags_prop` and
  `mmd.zram.writeback.nr_tags` instead, or allow the read in vendor policy.

lmkd (`ro.lmk.*`): kills only near the end of swap or on a stalled device, otherwise the kernel
swaps:
- `lowmem_min_oom_score=1001`: no kills of cached apps for free memory under the high
  watermark (17 of the 18 kills from boot to 07:39 were this, with 37-82% of swap free).
- `thrashing_limit=1000`, `thrashing_limit_critical=2000`: no kills for page cache refaults.
- `swap_compression_ratio=2` (measured 2.1x for game data, §33) and
  `swap_free_low_percentage=5`: swap counts as low under ~717 MB of the 14 GiB, so cached apps
  go before the device stalls. zram's 14 GiB is uncompressed size: at ~2x it would take ~7 GiB
  of the 5.4 GiB of RAM if nothing were written back, so on a full swap with little idle
  writeback the PSI stall kill or the kernel OOM killer can come before lmkd's swap-low kill.
- `pressure_after_kill_min_score=201` (§33). Left in place: the PSI complete-stall kill
  ("device is not responding"), which picks the highest `oom_score_adj` first, and the kernel
  OOM killer.

Tried at runtime on build 20261201.0215 (07:54, after a 32 min Where Winds Meet session with no
crash and no kill on §32-§33's properties): game stopped, `swapoff` and zram reset, properties
set, `start mmd_setup`. Result: zram0 8 GiB lz4, `recomp_algorithm` zstd, `backing_dev`
`/dev/block/loop52`, `mmd.status.zram.writeback.device_size` 8589934592, mmd running and
answering `isZramMaintenanceSupported` true. Periodic maintenance starts only after a boot with
the properties in the image. lmkd ran with ratio 3 and 3% until then (read-only properties
cannot be changed after being set).

## 35. USB debugging flapping with the screen off: dwc3 wakelock, MS OS descriptors (2026-12-02)

Symptom: with the tablet's screen off the host found and lost it in a loop (Linux and
Windows), adb never stayed up, and the host's kernel log filled with errors. Host dmesg,
build 20261201.1526: `18d1:4ee7` enumerated (`cdc_acm ... ttyACM0`), `USB disconnect` 10-200 ms
later, then `device descriptor read/64, error -110`, `device not accepting address, error -71`,
`can't set config #1, error -110`, about every 1-2 s for hours.

Cause, from the tablet (`adb root`, while the screen was on):
- `/sys/power/suspend_stats/success` 13297 after 4 h 28 min; dmesg `PM: suspend entry (s2idle)`
  / `suspend exit` every ~0.6 s.
- `/sys/power/pm_wakeup_irq` 217 = `PCIe PME` of `0000:01:00.0`, ath11k_pci (QCA6390 Wi-Fi):
  13127 of the wakeups. That storm is a Wi-Fi problem of its own (open).
- Mainline dwc3 stops the controller and drops the pull-up in system suspend, and nothing held
  the system awake for a USB host (stock's dwc3-msm holds a wakelock for the whole peripheral
  session). So each suspend was a disconnect; the host reset the port, the device came back for a
  few ms and the next suspend dropped it again.

Fixes:
- Kernel patch 0332 (kernel #71): dwc3 holds a wakeup source `dwc3-gadget` from a bus reset
  until a disconnect event, the pull-up going off (UDC unbound, function switch), gadget stop,
  or the role switch leaving device mode (MAX77705 Type-C detach sets `USB_ROLE_NONE`). A bus
  suspend from the host (Windows selective suspend) keeps it. A wall charger never resets the
  bus and never takes it.
- `init.gts7l.usb.rc`: Microsoft OS descriptors (`os_desc/use 1`, `qw_sign MSFT100`,
  `b_vendor_code 0x1`, `configs/b.1` linked into `os_desc`). adbd's FunctionFS descriptors
  already carry compatible ID `WINUSB` and the ADB `DeviceInterfaceGUID`
  `{F72FE0D4-CBCB-407D-8814-9ED673D0DD6B}`, but the gadget never answered Windows' string 0xEE
  query, so Windows needed Google's driver for the adb interface. `bcdDevice` is fixed at 0x0100
  (it was the kernel version, 0x0703): Windows caches the 0xEE answer per VID/PID/bcdDevice
  (`HKLM\SYSTEM\CurrentControlSet\Control\usbflags\18D14EE70703`, `osvc`), and a host
  that saw 0x0703 without OS descriptors would never ask again.
- `hal_pc_usb.te`: the HAL's FunctionFS monitor stats `/dev/usb-ffs/*/ep1` (`getattr` denials,
  permissive).

Verified on build 20261202.1224:
- `dwc3-gadget` active while plugged into the PC; screen off (`input keyevent SLEEP`,
  `stay_on_while_plugged_in` 0) for 11 min: `mWakefulness=Asleep`, 0 suspends, adb answered every
  minute, no USB event on the host. IRQ 217 count 0 in that time (no suspend to wake from).
- Host side of the descriptors (control requests through usbfs): string 0xEE `MSFT100` with
  vendor code 1, extended compat ID: interface 0 (adb) `WINUSB`, extended properties
  `DeviceInterfaceGUID` as above. The ACM interfaces have no compat ID; Windows binds
  `usbser.sys` to them by class. Serial `R52R504WFTK` (the bootloader's), one configuration,
  IAD class EF/02/01, `18d1:4ee7` with adb (other PIDs only when Settings picks MTP, PTP, ...).
- `adb reboot recovery`: the host logged one `USB disconnect`, then the bring-up gadget.

Not verified: Windows itself; the wakeup source's release on unplug (the cable stayed in);
a full power-off (it would leave the tablet off until someone presses the power key). The
earlier logpersist files had no shutdown sequence: the "errors at shutdown" were the suspend loop
above as the host saw it. Note the screen-off cost: plugged into a host the tablet no longer
suspends, as on stock.

## 36. The tablet always runs main, complete (2026-12-02)

Problem: every session built and flashed from its own worktree, so the tablet ran whichever
branch flashed last. Inputs outside git made it worse: the shared `aosp/` tree carried whatever
patches sessions had applied (merged or not), and `out/gts7l` held the kernel, firmware, Mesa and
recovery of whichever checkout built them last. Neither the image nor the tablet said what it
was built from. Example found while writing this: `aosp/frameworks/base` carried
`aosp17-systemui-keyguard-hard-keyboard.patch` of an unmerged branch, so the next image from any
checkout would have shipped it.

Rule (CLAUDE.md "Tablet"): test builds may be incomplete; main may not, and after every merge
the tablet runs main's HEAD.

| Piece | What it does |
|---|---|
| `tools/patches/aosp17-projects.tsv` | the AOSP project of each `tools/patches/aosp17-*.patch`, in apply order |
| `tools/aosp-tree.sh [check\|apply]` | every project = HEAD + its Waydroid patch + its listed patches, compared file by file in a scratch index (~5 s). `apply` only fills in projects still at HEAD; it never reverts; it also deletes the directories in `tools/patches/aosp17-prune.tsv` and installs `tools/patches/aosp17-trim.xml` as the local manifest. Deleted files no patch touches in `prebuilts/` are ok |
| `tools/gts7l-stamp.sh` | input ids of kernel, firmware, Mesa, recovery (their scripts and sources, plus the ids they depend on); each builder writes `out/gts7l/stamps/<part>` |
| `tools/gts7l-image.sh` | `out/gts7l/images/SOURCE`: build, `kind=main\|test`, commit, branch, and a `problem=` line per difference (uncommitted, behind main, stale part, aosp/ differs) |
| `tools/gts7l-android-flash.sh` | appends `flashed`/`booted`/`failed` to `out/gts7l/flashed.log`; `booted` only when adb reports the written build |
| `tools/gts7l-main-update.sh` | the main path below; `--check` for the state, `--restore` to flash the last main images |
| `.claude/hooks/main-sync.sh` | prints `--check` at every session start |

`tools/gts7l-main-update.sh`: one run at a time (`out/.gts7l-main.lock`). Takes origin/main
(refuses unpushed local main), stops if the tablet already runs it (or an earlier main followed
only by docs). Checks out `out/gts7l/main-src` (detached worktree, reset hard) at it, runs
`aosp-tree.sh apply` under the build lock (waits up to 2 h, polling every 5 min, while another
session's patch is applied), rebuilds stale parts in order kernel, firmware, Mesa, recovery
(busybox from `GTS7L_BUSYBOX`, `out/gts7l/busybox`, or taken from the current recovery's
ramdisk), runs `gts7l-image.sh` and requires `kind=main` at that commit, copies the images to
`out/gts7l/images-main` (test builds overwrite `out/gts7l/images`), waits for the tablet's screen
to go off (`--now` skips; up to 4 h), `adb reboot recovery` into the bring-up shell and
`gts7l-android-flash.sh --yes --keep-data`.

Firmware is not built from git: `tools/gts7l-firmware.sh` reads this tablet's stock dumps, and
the stock `vendor.img` (`gts7l-stock/ap/super/vendor.img`, from the Odin package) is no longer on
this host (2026-12-02; it was in the deleted `../android-pc-gts7l`). So the firmware id is the
list of `firmware-name` values in the built DTB, and without `vendor.img` main-update keeps
`out/gts7l/firmware` when its `MANIFEST.tsv` covers every name. A DTB that names new firmware
needs the Odin package again (`GTS7L_STOCK_VENDOR`). After a change to `gts7l-firmware.sh` itself,
run it by hand.

Mesa needs the NDK (`/opt/android-ndk`, `ANDROID_NDK`) and meson. Both were removed from this
host on 2026-11-27 and installed again (pacman `android-ndk` r30, `meson`) on 2026-12-13 for §37.

## 37. Turnip is the GPU driver: UI on Skia Vulkan, GLES through zink (2026-12-13)

Before: freedreno drove EGL/GLES (SurfaceFlinger's RenderEngine, HWUI `skiagl`, every GL app),
Turnip only Vulkan games. Now every GPU client goes through Turnip:

| Client | Path | Property |
|---|---|---|
| Apps (HWUI) | Skia on Vulkan | `debug.hwui.renderer=skiavk` |
| SurfaceFlinger RenderEngine (all client composition; drm_hwcomposer only commits planes) | Skia on Vulkan, threaded | `debug.renderengine.backend=skiavkthreaded` |
| EGL/GLES: boot animation, GL apps, Chrome/WebView GPU process, camera and video GL paths | Mesa's zink (gallium on Vulkan) on Turnip | `debug.mesa.loader.driver.override=zink` |
| Vulkan apps | Turnip | `ro.hardware.vulkan=freedreno` |

freedreno's gallium driver stays in `libgallium_dri.so` (Mesa is built with
`-Dgallium-drivers=freedreno,zink`), unused unless a process starts with
`debug.mesa.loader.driver.override` set to `msm` (to compare).

Found on the way:

- **HWUI aborted in every app** with `Assertion failed: queueProps[i].queueFamilyProperties.queueCount
  < kRequestedQueueCount`: AOSP 17's HWUI asks for two queues in the graphics family (render
  thread plus an AHardwareBuffer upload context on another thread), Turnip exposed one.
  `tools/patches/aosp17-turnip-two-gfx-queues.patch` exposes two (each its own msm submitqueue),
  limits `nir_opt_acquire_release_barriers` to workgroup scope as Mesa's own comment asks for
  more than one queue, and makes the zombie-VMA bookkeeping (iova reuse in the set-iova path)
  wait for the last fence of both queues instead of queue 0 only. RenderEngine needed nothing.
- **The Where Winds Meet workaround slowed everything**: `debug.mesa.tu.debug=sysmem,nolrz,noubwc`
  (§28) applied to every Turnip process. With GLES on zink, `glprobe` (below) gave a quarter of
  freedreno's fill rate; with Turnip's defaults zink is close to freedreno.
  `tools/patches/aosp17-turnip-debug-app.patch` adds `TU_DEBUG_APP="<process>/<flags>[;...]"` (the process name from `/proc/self/cmdline`; a second `=` would end an Android build property value)
  (Android: `debug.mesa.tu.debug.app`), and the product sets
  `debug.mesa.tu.debug.app=com.netease.yyvn/sysmem,nolrz,noubwc`, so only the game keeps it.
  The ir3 `nopreamble,noearlypreamble` flags (§30, §32) stay global: they are shader compiler
  flags and cost little.
- **The 16 GB host**: since 2026-12-13 the host has 16 GB of RAM (32 GB before) and
  `soong_build` needs about 15 GB. Builds now run with RAM minus 5 GB and 16 GB of swap
  (docs/aosp-build.md) and `SOONG_GOMEMLIMIT=8GiB`; an analysis takes about 25 min.

GLES, measured with [`docs/gts7l-hal/graphics-vkprobe/glprobe.c`](gts7l-hal/graphics-vkprobe/glprobe.c)
(pbuffer 2560x1600, 8 blended full-screen quads per frame; 2000 small draws per frame), test
build eng.caoanh.20261213.1101:

| Driver | `GL_RENDERER` | Fill | Draw calls/s |
|---|---|---|---|
| freedreno | `FD650` | 9.00 Gpix/s | 4875 |
| zink, Turnip `sysmem,nolrz,noubwc` | `zink Vulkan 1.3(Turnip Adreno (TM) 650 (MESA_TURNIP))` | 2.26 Gpix/s | 648 |
| zink, Turnip defaults (what ships) | same | 7.47 Gpix/s | 4565 |

Zink costs about 17% fill and 6% draw throughput against freedreno in this synthetic test, not
clearly worse in use, so zink is the GLES driver.

Checked on the tablet (test build eng.caoanh.20261213.1101, Turnip defaults set live):

- boot, boot animation (GLES/zink, exits normally), lock screen, HyprBar/desktop;
- `dumpsys SurfaceFlinger`: `RE Vulkan (Ganesh)`; `dumpsys gfxinfo`: `Pipeline=Skia (Vulkan)` for
  SystemUI, the launcher, Settings, Camera;
- Settings scrolled up and down 16 times: 592 frames, 0.51% janky, 50th/90th/99th 8/11/20 ms,
  GPU 4/6/9 ms;
- Camera2 preview, Gallery playing a 1080p30 H.264 file, Chrome (its GPU process maps
  `libgallium_dri.so` and `vulkan.freedreno.so`: zink), all rendered right;
- screen off and on: SurfaceFlinger keeps RE Vulkan, no crash (USB connected, so no real suspend);
- no GPU hang, fault or recovery in `dmesg`, no native crash.

On main's build eng.caoanh.20261213.1225 (main 7de561e): the same properties, `RE Vulkan`,
`Skia (Vulkan)`, `glprobe` on zink; Where Winds Meet reaches its title screen and logs
`TU_DEBUG_APP: com.netease.yyvn gets TU_DEBUG 0xa8` (sysmem, nolrz, noubwc), no GPU hang. The
first try of the property, `com.netease.yyvn=sysmem,...`, came out empty in `/vendor/build.prop`
(the build cuts a property value at its second `=`), hence `/` as the separator.

Not checked: Artemis/Moonlight (not installed), a real suspend with the cable out, a long
Where Winds Meet session in the world.

## 38. USB-C hubs: external display and data (2026-12-14)

The Type-C, DP Alt Mode, redriver and DP controller pieces come from gts7xl-mainline and
match the gts7l's stock wiring. Missing for a hub's data side were exFAT and UAS in the
kernel, `mkfs.exfat`/`fsck.exfat`, and loading the USB Ethernet drivers; now added. Status,
limits (DP needs a hub with its own PD power) and the test to run:
[gts7l-usbc-hub.md](gts7l-usbc-hub.md).
