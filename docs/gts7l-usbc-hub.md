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

## Checked on the tablet (2026-12-14)

Build `eng.caoanh.20261213.1225` (main 7de561e, i.e. before this change), a USB-C hub with
an HDMI port, a USB-C PD input with a charger in it, and an LG ULTRAGEAR monitor
(2560x1080). Adb over Wi-Fi (below).

| What | Result |
|---|---|
| Type-C | `data_role [host]`, `power_role [sink]`, partner with PD |
| Charging through the hub | PD contract 9 V, `current_max` 2.3 A (`max77705-usbc`: `usb_type C [PD]`), battery charging |
| DP Alt Mode | `DP: mode VDO 0x00000c05, pins 0x0c`, `DP: pin D, CC2`, `DP: HPD high` (dmesg at boot with the hub in) |
| DRM | `card1-DP-1 connected`, the monitor's modes from EDID |
| Android | "HDMI Screen" `local:1`, 2560x1080 at 78.6 Hz, logical display 2 enabled; SurfaceFlinger names it "LG ULTRAGEAR" |
| Mirror | `settings put secure mirror_built_in_display 1`: the monitor shows the tablet's UI (screencap of SF display 1) |
| Extend | `mirror_built_in_display 0` and `settings put global force_desktop_mode_on_external_displays 1`: display 2 gets the wallpaper, a status bar and WM Shell's desktop (`DesktopWallpaperActivity`); with neither it stayed black (a presentation-only display) |
| USB hub | `1a40:0101` "USB 2.0 Hub" (Terminus FE1.1s, 4 ports) on the high-speed bus 1 at 480 Mbit/s; the SuperSpeed bus 2 stays empty because the hub chip is USB 2 only, although pin D leaves the USB 3 lanes free |

Not checked yet: devices on the hub's ports (nothing was plugged in), the build with this
change (exFAT, UAS, Ethernet modules), whether `force_desktop_mode_on_external_displays` is
really needed for extend or only the display's re-add after toggling mirror (needs a re-plug
to tell), and `am start --display 2`, which lands on display 0's desk; moving windows to the
external display with a mouse is the hypr shell's part.

Build `eng.caoanh.20261214.1349` (this branch, 590f426) flashed with `tools/dev.sh tablet
test` (data kept): `exfat` in `/proc/filesystems`, `CONFIG_USB_UAS=y`, `mii usbnet r8152
ax88179_178a cdc_ether cdc_ncm` loaded, `/system/bin/{mkfs,fsck}.exfat` present. The hub's
devices on this build are still to be checked.

## The hypr desktop on an external display

With the monitor extended, HyprLauncher puts a bar and its own app launcher on every display
that shows system decorations (`Desktop.externalBars`, `Desktop.launcherOn`), and
`SecondaryHomeActivity` is the monitor's home (SECONDARY_HOME). PcSystemUI sends the launcher
the state of each such display (`HyprTileController.otherDisplays()`), and the dispatcher
`ondisplay <id> <dispatcher> [args]` runs a dispatcher with display `<id>` as the focused one
(the bar is not focusable, so a click there cannot move the focus). The flag
`enable_display_content_mode_management` is on, so `force_desktop_mode_on_external_displays`
has no effect: Shell gives the monitor its desktop when it becomes desktop eligible.

### Where apps open

Apps open on the display the mouse pointer is on, as Hyprland opens them on the focused
monitor, which follows the cursor. `HyprTileController.launchDisplayId()` picks, in order:

1. the display of an `ondisplay` dispatcher (the bar's buttons, the launcher on that display);
2. the display the mouse pointer is on: `InputManager.getCursorPosition(displayId)` is
   non-null only for the display that has the mouse cursor (PointerChoreographer keeps one
   mouse pointer per display and moves it with the cursor across the display topology);
3. the focused display (`FocusTransitionObserver.globallyFocusedDisplayId`), without a mouse.

Every way of opening an app goes through it:

| Path | How |
|---|---|
| `ALT + D` (the `launcher` dispatcher) | PcSystemUI fills in the display: `launcher <display>`; the launcher opens there and closes one open on another display |
| The ALL_APPS key / META alone | HyprLauncher dispatches `launcher` to the shell, which answers as above |
| The bar's Apps button | the launcher of the bar's own display |
| Picking an app in a launcher | `ondisplay <launcher's display> exec <component>` |
| `exec` binds and `hyprctl dispatch exec` | `exec` starts the app with `ActivityOptions.setLaunchDisplayId(launchDisplayId())` |

`exec` takes a component (`com.example/.Main`) as well as a package, and its rules
(`[workspace 2]`, `[float]`) still match the package.

Before this, the launcher chose the display of the focused window only. An empty desktop on
the monitor has no focused window, so ALT+D with the pointer on the monitor opened the
launcher, and then the app, on the tablet.

### The monitor's workspace must be active

Hyprland always shows a workspace on each monitor; Shell does not. After the monitor
connects, or comes back from mirroring, its desk exists but is not active. WindowManager
then still holds the display's previous launch root: on 2026-12-14 the display's
`mLaunchRootTasks` named desk #30, which Shell had "removed" when the display went to mirror
mode but which WindowManager had moved into display 0's desk #6. `am start --display 2` (and
the launcher's own launches) then opened in that desk, on the tablet; once SystemUI restarted
and the task was gone, the same launch threw a `NullPointerException` in
`TaskDisplayArea.getOrCreateRootTask` (the stale root has no surface) and the start failed
with error -96.

`exec` therefore first activates the lowest workspace of an external display that has none
active (`HyprTileController.withActiveDesk`), which registers that desk as the display's
launch root again; then it starts the app, which hyprtile tiles on that workspace. An app
that is already running elsewhere is not moved: WindowManager brings its task to front where
it is ("Failed to put Task ... on display 2"); move it with the mouse or `movewindow`.

### Sizes and density

HyprLauncher puts a bar and an app launcher on every extended display (`Desktop.syncDisplays`,
`Bar(desktop, display)`, `AppLauncher(desktop, display)`), each in a window context of that
display. Their sizes used to come from `Desktop.dp()`, the application context's metrics,
i.e. the tablet panel's density 320, while their text sizes (sp) followed the window
context, i.e. the monitor's density. On the LG at density 122 (screenshot of build
`eng.caoanh.20261214.1558`) the bar was 60 px high with its icons and padding 2.6 times too
large and its text about 10 px, and the launcher box 1120x880 px.

Now every window converts dp with its own context (`fun Context.dp` in Desktop.kt, `ctx.dp(...)`
in Bar, AppLauncher, Overview, AltTabSwitcher, Notifier), so a bar on the monitor is the
tablet's bar in the monitor's density; the tablet's own windows do not change (their context
has density 320 as before). An external bar and launcher remember the density they were made
in (`Bar.densityDpi`) and are made anew when the display's density changes (Settings'
display size, `wm density <d> -d <id>`).

#### Which density for the monitor

Android computes an external display's base density from the EDID size
(`DisplayDensityConfiguration.calculateBaseDensity`: a 48 dp touch target = 10.4 mm): the
LG's 81.8 ppi gives 112. Settings' display size stores a ratio over it
(`forcedDensityRatio` in `/data/system/display_settings.xml`); the tablet had 1.1, i.e. 122.

| Density | dp on the LG | 1 dp | 13 sp text |
|---|---|---|---|
| 112 (Android's base) | 3657x1543 | 0.22 mm | 9 px |
| 122 (ratio 1.1, was set) | 3357x1416 | 0.24 mm | 10 px |
| **160 (ratio 1.43, new default)** | 2560x1080 | 0.31 mm | 13 px |

The base density is made for touch at arm's length. A desk monitor is used with a mouse at
60-70 cm, where 112-122 gives text smaller than Windows or macOS at 100 % on the same screen
(12-13 px). A monitor of 80-110 ppi is designed for 1 px per point, and the tablet's dp
(0.185 mm at about 40 cm) seen from 65 cm matches about 0.30 mm. So the tablet variant's
`display_settings_tablet.xml` gives `port:1` (the USB-C DisplayPort monitor)
`forcedDensityRatio="1.43"`: 1 dp = 0.31 mm on any monitor, 160 on the LG (1 dp = 1 px), about
318 on a 27" 4K (163 ppi), which is Windows' 200 %. A user's own choice in Settings (an
override in `/data/system/display_settings.xml`) still wins; `adb shell wm density reset -d
<id>` drops it and falls back to the default.

To check: `adb shell dumpsys SurfaceFlinger --display-id` (the monitor is SF display 1 here),
`adb exec-out screencap -p -d 1 > ext.png`, and `adb shell wm density -d 2`.

### Moving windows between displays

The pointer crosses to the monitor even with a button held (PointerChoreographer follows the
display topology), but the input dispatcher keeps the gesture on the window or monitor it
started on, in that display's space: past its edges once the pointer is on the monitor.
HyprMouse therefore has an input monitor on every internal and external display
(`HyprTileController.onInit`, `OnDisplaysChangedListener`), and a modifier drag
(`$mod` + left button) works out the display the pointer is on (`pointerAt`: inside the
reporting display, else `InputManager.getCursorPosition` of each desktop display).

While the window is dragged it shows on both sides of the edge, as on a PC
(`HyprDragMirror`): the task surface stays on the display the drag started on and follows the
pointer there (the part past the edge is cut off by that display), and every other display it
overlaps shows a mirror of the surface (`SurfaceControl.mirrorSurface`, reparented to that
display's root task display area) at the same place in global dp (the display topology's
`DisplayLayout.globalBoundsDp`), scaled by the ratio of the densities. When the button is up
over another display, the task moves to that display's active workspace (`crossTo`,
`moveToDisplay`): a tiled window joins the layout next to the tiled window under the pointer,
a floating one keeps its size in dp with the point it was grabbed by under the pointer
(clamped to the work area). The workspace it left re-tiles in the same transition, and the
mirror goes in that transition's start transaction. Dropped on the display it started on, it
lands as before (swap with the tile under it, or new floating bounds).

Shell's own caption drag (MultiDisplayVeiledResizeTaskPositioner) does the same with
`MultiDisplayDragMoveIndicatorController`, which hides the task surface and mirrors it on
every display, gated on ShellDesktopState's drop targets; hyprtile keeps the real surface so
the window never disappears when a display is not one.

From the keyboard: `movewindow mon:l/r/u/d|+1|-1|<id>`, bound to `$mod CTRL SHIFT` arrows,
Android's META CTRL D (`MOVE_TO_NEXT_DISPLAY`, routed to `movewindow mon:+1`), and
`movewindow l/r/u/d` at the edge of the layout; `movecurrentworkspacetomonitor` and
`focusmonitor` as in Hyprland (docs/hypr-desktop.md, dispatchers).

Checked on build `eng.caoanh.20261214.2042` (c82b006) with the LG: a window dragged across
the edge is drawn half on the tablet and half on the monitor and lands on the monitor on
release (checked by the user).

## Adb while a hub is in

The tablet has one USB-C port and one dwc3 controller: with a hub in it is the USB host, so
the adb gadget is gone (the kernel logs `UDC core: g1: couldn't find an available UDC or
it's busy` when adbd restarts). A hub with a USB-C "upstream" or PD pass-through port does
not change this: the PD port only carries power, and the dwc3 is host or device, never
both, so the tablet cannot be a device of the PC through a hub.

Adb over Wi-Fi works without any setup: the build sets `service.adb.tcp.port=5555`
(`aosp_gts7l.mk`), so adbd listens on every interface, and `ro.adb.secure=0` needs no key
confirmation. It survives the switch to host. With the tablet on the PC's access point:

```
adb connect <tablet IP>:5555        # IP from Settings > Wi-Fi, or the AP's lease list
export ANDROID_SERIAL=<tablet IP>:5555
adb root; adb connect <tablet IP>:5555
```

Flashing still needs the cable to the PC: `tools/dev.sh tablet test` and `tablet update`
flash over the bring-up shell's USB NCM link (`172.16.42.1`) and wait for `adb -d`. Unplug
the hub, plug the tablet into the PC, flash, then move it back to the hub.

## Testing a hub

To test the whole hub, plug in:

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

## Combined test build (2026-12-14)

Build `eng.caoanh.20261214.1913` (8eeb588) has this branch, the three external-display
branches (hypr-ext-launch 15a67c9, hypr-ext-drag 11673cf, hypr-ext-scale 8feb44c) and
`claude/gracious-benz-d1bdbf` (every shell shortcut a Lua bind;
`aosp17-input-hypr-meta-binds.patch` lets SUPER binds win over Android's META shortcuts). Without
that patch, Android's META + Q (`TOGGLE_QUICK_SETTINGS_PANEL`) took the user's `SUPER + Q`
(`killactive`) and opened Quick Settings. Checked on the tablet: `input keycombination
KEYCODE_META_LEFT KEYCODE_Q` with Settings in front logs `HyprTile: dispatch killactive` and closes
it. On the LG (before the gracious-benz merge, build 1755): the bar and SecondaryHomeActivity show
on the monitor. On build 1913 the user checked by hand: the bar's size on the monitor (the
user's own density 144), apps opening on the display under the pointer, and moving windows
between the displays all work. Then a window crossing displays jumped
from one to the other; build 2042 draws it half on each while dragged ("Moving windows between
displays").
