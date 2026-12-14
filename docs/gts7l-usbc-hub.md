# gts7l: USB-C hubs and docks (external display and data)

Goal: a USB-C hub or dock on the tablet's port drives an external monitor (DisplayPort Alt
Mode) and its USB ports (keyboard, mouse, storage, Ethernet) at the same time, and charges
the tablet through its power-delivery input.

## What the tree already had

Everything on the Type-C and display path comes from gts7xl-mainline (the Tab S7+ series,
patches 0052-0059) and is wired the same way on the gts7l. The stock gts7l DTBO (board
rev 7, `gts7l-backup/20261123-2230/dtbo.img`) matches the S7+ wiring our DTS copied:
DP AUX enable on gpio10 and side select on gpio47 (`qcom,aux-en-gpio`, `qcom,aux-sel-gpio`),
the PS5169 redriver at `qupv3_se14_i2c` 0x28.

| Piece | Where | State |
|---|---|---|
| CC, PD, data role | MAX77705 CCIC, `max77705_usbc` (0053), built in | sink PD up to 9 V / 1.65 A; switches dwc3 between device and host through the usb-role-switch; DFP data role when a dock negotiates as source |
| VBUS for unpowered hubs | MAX77705 OTG boost regulator (0052) | the tablet sources 5 V to a sink partner |
| USB host | dwc3 `dr_mode = "otg"`, xHCI, QMP USB3 PHY | USB 3 when the hub uses pin assignment D (2 DP lanes + USB 3), USB 2 under pin C |
| DP Alt Mode | `max77705_usbc` VDM/DP flow (0056); the driver drives Enter Mode itself, not `typec_displayport` | Enter Mode, DP Configure, pin D preferred when the dock asks for multi-function (module parameter `dp_prefer_pin_c` for pin C), HPD through an aux-hpd bridge once stable 1.5 s |
| Lane crossbar and redriver | PS5169 (0055), `gpio-sbu-mux` for AUX | orientation and DP lane mode per plug side |
| Combo PHY | `usb_1_qmpphy` (qmp-combo), L18A at 912 mV as Samsung's DT | USB3 + DP |
| DP controller | msm DRM `mdss_dp`, `data-lanes = <0 1>` (2 lanes) | up to HBR2 x2 (about 2560x1440 at 60 Hz, 4K at 30 Hz) |
| DP audio | 0058, 0059, `snd-soc-hdmi-codec` | card registered; Android routes nothing to it yet (docs/gts7l-hal/audio.md) |
| Second display in Android | drm_hwcomposer (HWC3) on `/dev/dri/card1` | hotplug of the DP connector; the hypr shell's display binds enable it: `ALT + CTRL + SHIFT + P` extend, `ALT + SHIFT + P` external only, `ALT + CTRL + P` built-in only, `display mirror` unbound (docs/hypr-desktop.md, "Display modes") |
| USB HAL | `aosp-device/hals/usb` (Rust) | reports port0's roles from `/sys/class/typec`; role swaps `NOT_SUPPORTED` (the CCIC firmware does DR swaps itself) |
| Keyboard, mouse, sticks | `USB_HID`, `HID_GENERIC`, `USB_STORAGE` built in; `android.hardware.usb.host` feature | present |

## What was missing (this change)

| Gap | Effect | Fix |
|---|---|---|
| `CONFIG_EXFAT_FS` off, `mkfs.exfat`/`fsck.exfat` not installed | vold cannot mount exFAT, the format of nearly every stick or card over 32 GB: "unsupported" | `CONFIG_EXFAT_FS=y` in `gts7l.fragment`; `mkfs.exfat fsck.exfat` in `aosp_gts7l.mk` (sepolicy labels them `fsck_exec` already) |
| `CONFIG_USB_UAS` off | SSD enclosures and dock card readers fall back to BOT or refuse | `CONFIG_USB_UAS=y` |
| USB Ethernet drivers built as modules but never loaded | a dock's Ethernet port (RTL8153/8156 or AX88179 on almost every dock) has no driver: only modules in `modules.load` load, and ueventd does no modalias loading | `mii usbnet r8152 ax88179_178a cdc_ether cdc_ncm` added to `kernel/modules.bp`; they load at boot and bind on plug. The Ethernet service already takes `eth\d+` (`rro-connectivity`) |

No Rust HAL change is needed: the USB HAL already follows typec, and nothing in Android
needs a vendor service for DP (the HWC talks to the DRM connector directly).

## Known limits (from the driver, not changed here)

- **Unpowered hubs and DP**: with the tablet as the power source, the dock never answers
  the VDMs and the CCIC mailbox stops responding (0056 commit message). Use a hub with a
  USB-C PD input and a charger plugged into it: the tablet is then the sink and the DP flow
  runs. USB data through an unpowered hub uses the OTG boost and should still work.
- Two DP lanes only (`data-lanes = <0 1>`), so a 4-lane pin C mode gives no more bandwidth
  than pin D and costs USB 3.
- Charging through a dock is capped by our sink policy: 9 V at 1.65 A (14.85 W), as stock.

## Test status

Not yet tested end to end on the tablet: during this work the tablet was not reachable
(no adb over USB, nothing on the host's access point), and no hub or monitor was known to
be attached. Build: see the end of this file.

To test, plug in:

1. a USB-C hub or dock **with a USB-C PD input**, with a USB-C charger (at least 18 W) in
   that input, then the hub into the tablet;
2. an HDMI or DisplayPort monitor on the hub;
3. a USB keyboard or mouse and a USB stick (exFAT or FAT32) on the hub; Ethernet if the hub
   has a port.

Adb then has to go over Wi-Fi (`adb connect <tablet IP>:5555`), since the tablet's only
port holds the hub. Checks:

```
adb shell dmesg | grep -iE 'max77705|ps5169|DP:|msm-dp|xhci|usb [0-9]'
adb shell 'cat /sys/class/typec/port0/data_role /sys/class/typec/port0/power_role'
adb shell 'for c in /sys/class/drm/card1-*; do echo $c $(cat $c/status); done'
adb shell lsusb
adb shell dumpsys display | grep -A3 'mDisplayId=\|type EXTERNAL'
adb shell sm list-volumes all
adb shell ip addr show eth0
```

Expected: `data_role` `[host]`, `power_role` `[sink]`, `DP: pin D` in dmesg, `card1-DP-1
connected`, the keyboard/mouse/stick in `lsusb`, an EXTERNAL display in `dumpsys display`,
a public volume for the stick, an address on `eth0`.
