<!-- Template: `tools/dev.sh release gts7l` writes it as INSTALL-gts7l.md, filling {{DATE}}, {{TAG}}, {{BUILD}} and {{COMMIT}} from the tablet build. -->
# android-pc on the Galaxy Tab S7 LTE (gts7l)

`android-pc-gts7l-{{DATE}}.tar.xz` is the AOSP 17 build that runs on the project's own tablet:
build `{{BUILD}}`, commit `{{COMMIT}}` (tag `{{TAG}}`), the same images that
were flashed and booted there. It is a separate port from the PC image: a mainline Linux 7.3
kernel, Mesa freedreno/Turnip for the Adreno 650 and the same Hyprland-style desktop shell.
Details: `docs/gts7l.md` in the repository.

## Read this first

- **Only the SM-T875 (Galaxy Tab S7 LTE, Snapdragon 865+), 128 GB storage**, on stock firmware
  with bootloader revision 8 (`T875XXS8DXH1` was the source). The flash script compares every
  partition's name and size with this tablet's table and writes nothing if one differs, so other
  models and storage sizes are refused.
- **Unlocking the bootloader wipes the tablet and trips Knox for good** (Samsung Pay, Secure
  Folder and some banking apps stop working, even after going back to stock).
- The images contain Samsung, Qualcomm and Cirrus Logic firmware (GPU, Wi-Fi, Bluetooth, DSPs,
  speaker protection) copied from the stock `T875XXS8DXH1` firmware. They are not covered by
  this repository's licence.
- The speaker amplifiers' factory calibration in the image is the build tablet's own. On
  another tablet, keep the volume moderate: a wrong calibration may stress the speakers
  (untested on other units).
- userdebug build, SELinux permissive, AVB disabled (`vbmeta` flags 3): not for a device that
  holds sensitive data.
- Never Odin-flash stock firmware older than bootloader revision 8. Keep the stock firmware
  (`T875XXS8DXH1`, downloaded with
  [samloader-rs](https://github.com/topjohnwu/samloader-rs)) as the way back.
- Works (checked on the build tablet): touchscreen, Wi-Fi, Bluetooth, speakers and microphone,
  GPU (freedreno GLES 3.2, Turnip Vulkan 1.3), accelerometer and auto-rotation, battery and
  thermal, cameras with a software ISP (photos, flash, autofocus), fingerprint unlock. Partial:
  S Pen, gyroscope/magnetometer/light sensors, Bluetooth audio. Not working: the LTE modem,
  Samsung's DRM and Knox features. Status per HAL: `docs/gts7l-hal/README.md`.

## What you need on the Linux host

- `samloader-rs` built from source (Download-mode flashing from Linux), `adb`, `python3`,
  `gzip`, `ping`, `lsusb` (usbutils), `git`, `xz`.
- The release file `android-pc-gts7l-{{DATE}}.tar.xz` and `SHA256SUMS`:

```
sha256sum -c --ignore-missing SHA256SUMS
tar -xJf android-pc-gts7l-{{DATE}}.tar.xz
```

- The flash script from the repository at this release's tag (no AOSP checkout needed):

```
git clone --depth 1 --branch {{TAG}} https://github.com/caoanhhao/android-pc
mkdir -p android-pc/out/gts7l        # the script logs each flash to out/gts7l/flashed.log
```

## First install (wipes the tablet)

1. **Unlock the bootloader.** In stock Android, Settings > Developer options > OEM unlocking.
   Power off, hold Volume Up + Volume Down and plug in the USB cable to reach the Download-mode
   warning; long-press Volume Up to unlock. The tablet wipes itself. Back in Download mode, the
   screen must show `OEM LOCK : OFF (U)`.
2. **Write `vbmeta` and `recovery` from Download mode** (partition names from the tablet's PIT):

```
samloader flash --no-reboot -p VBMETA android-pc-gts7l-{{DATE}}/vbmeta.img -p RECOVERY android-pc-gts7l-{{DATE}}/recovery.img
```

   (see `samloader --help` if your version's options differ). Do not flash the stock `dtbo`
   with this kernel later: the bootloader then stops in Download mode.
3. **Boot the recovery.** Force a restart (Power + Volume Down, about 7 s) and, as the screen
   goes dark, hold Power + Volume Up. The recovery is a small Linux shell with no picture: it
   shows up on the host as a USB network interface (and `/dev/ttyACM0`, a serial shell).
   Give the host's new interface the address `172.16.42.2/24`, for example:

```
nmcli connection add type ethernet ifname <interface> con-name gts7l-bringup ipv4.method manual ipv4.addresses 172.16.42.2/24 ipv6.method disabled
```

   `ping 172.16.42.1` must answer.
4. **Flash Android** (writes `super`, `boot`, `recovery`; wipes `userdata` and `metadata`,
   which Android formats at first boot; clears the `dtbo` header, `param` byte 0 and `misc`'s
   command). It asks you to type `flash`:

```
android-pc/tools/gts7l-android-flash.sh android-pc-gts7l-{{DATE}}
```

   It checks every partition first, reads every write back, reboots and waits up to 10 minutes
   for Android's adb. The first boot formats the 107 GiB userdata and takes a few minutes. It
   ends with `booted: build {{BUILD}} runs`.

`efs`, `sec_efs`, `persist`, the modem, `apnhlos`, `dsp` and the bootloader and firmware
partitions are never written.

## Updating to a later release (keeps apps and data)

```
adb reboot recovery
android-pc/tools/gts7l-android-flash.sh --keep-data android-pc-gts7l-<date>
```

With the tablet's tag checked out (`git -C android-pc fetch --depth 1 origin tag <tag>` and
`git -C android-pc checkout <tag>`), so script and images match.

## Google apps

The image has nothing of Google's. microG, Google Play Store and Aurora Store go in as ordinary
user apps over adb with `tools/gts7l-google-apps.sh` (docs/gts7l.md §24); the Play Store APK is
Google's and is never published here.

## If Android does not come up

The tablet falls back to the recovery shell: `telnet 172.16.42.1`, the previous boot's logs are
in `/sys/fs/pstore` (`console-ramoops-0`, `pmsg-ramoops-0`). Running the flash script again from
there is safe.
