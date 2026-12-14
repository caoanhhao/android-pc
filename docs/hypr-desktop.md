# A Hyprland-style desktop shell (Phase D)

Status (2026-11-21): **Phase D done** (D0-D7). The shell is part of the `aosp_pc_x86_64`
image, for the USB stick and Waydroid alike: `PcSystemUI` replaces SystemUI and hosts the
`hyprtile` layout engine in WM Shell (dwindle and master tiling, workspaces 1-9 on Shell's
desks, Hyprland's dispatchers and keybinds, borders, corners, bezier animations, mouse binds
and touch gestures), and `HyprLauncher` replaces Smart Dock and Launcher3 as home and recents
provider (bar, app launcher, overview, the Lua configuration). It was checked end to end on
Waydroid with the full image (D7, "Waydroid and wrap-up (D7)"); "As built" sums up the
pieces and "Known limits" collects what is left. Sub-phase notes: "`PcSystemUI` skeleton
(D0)", "Shell extension points (D0)", "`hyprtile` and dynamic tiling (D1)", "Workspaces and
keybinds (D2)", "Decoration and animation (D3)", "`HyprLauncher` (D4)", "Lua configuration
(D5)" (reference docs/hypr-lua.md), "Touch gestures (D6)". This note also records what was
decided in the brainstorm that started in a separate hyprland-android repository (an empty repo, now
folded into this one) and what AOSP 17 already offers. Plan and sub-phases: PLAN.md, "Phase D".

## Goal

A desktop shell for `aosp_pc_x86_64` that looks and works like Hyprland: dynamic tiling
(dwindle and master layouts), workspaces, gaps, rounded corners, gradient active borders,
bezier animations, keybinds, a waybar-like bar and a rofi-like app launcher, configured with a
hot-reloaded Lua file. Mouse and keyboard first, with simple touch gestures in the style of
HarmonyOS's PC mode. It replaces Smart Dock and Launcher3 (docs/desktop-mode.md).

## Decisions (user, 2026-11-21)

- **Desktop mode only** (2560x1080, mouse and keyboard). Touch is a secondary input with a few
  gestures.
- **No Shizuku, no root tricks.** The shell is part of the ROM: the device owner can change
  WM Shell, so the shell works through Shell's own APIs instead of hidden-API calls from an app.
- **Fixed to this tree's AOSP 17** (`android-17.0.0_r1`, the build that also runs in Waydroid,
  Phase W). Porting to another AOSP release means porting the Shell module again.
- **Follow Google's pattern for a SystemUI variant**, the one Android Automotive uses
  (CarSystemUI), rather than patching WM Shell in `frameworks/base`.
- **The project lives in android-pc**, not in a repo of its own, since it only works on a ROM
  that ships it.

## What the shell is

Not a launcher: it is the window-management part of SystemUI plus a launcher. Compared with a
Linux desktop:

| Layer | Linux + Hyprland | AOSP 17 | Here |
|---|---|---|---|
| Compositing | Hyprland (Aquamarine) | SurfaceFlinger | unchanged |
| Window policy core (z-order, focus, lifecycle) | Hyprland | WindowManagerService | unchanged |
| Window management UX (layout, workspaces, animations, borders, keybinds) | Hyprland | WM Shell, inside the SystemUI process | **new: `hyprtile` in a Shell module** |
| Bar | waybar | status bar, Launcher3 taskbar | **new, in the launcher** |
| App launcher, overview | rofi | Launcher3 / Quickstep | **new, in the launcher** |
| Notifications, quick settings, keyguard, volume | mako, hyprlock, ... | SystemUI | unchanged; PcSystemUI adds a Lock screen tile (screen off and locked, `lock screen_off`) |
| Configuration | `hyprland.conf` / Lua | none | **new: Lua, in the launcher** |

## What AOSP 17's WM Shell already has

Paths under `aosp/frameworks/base/libs/WindowManager/Shell/src/com/android/wm/shell/`:

| Hyprland idea | Shell piece |
|---|---|
| Workspaces | `desktopmode/multidesks/` (`DesksController`, `DeskSwitchTransitionHandler`); `IDesktopMode` has `createDesk`, `activateDesk`, `removeDesk` |
| Keybinds | `desktopmode/DesktopModeKeyGestureHandler.kt`: snap left/right, maximize, minimize, previous/next desk, quit, move to next display, through InputManager's `KeyGestureEvent` |
| Tiling | `windowdecor/tiling/`: two windows with a divider only, no layout tree |
| Hiding windows | `DesktopMinimizationTransitionHandler`, `minimizeDesktopApp` |
| Borders, corners, captions | `windowdecor/DesktopModeWindowDecoration`, drawn with SurfaceControl |
| Animations | Shell transitions animate real app windows |
| Variants | `dagger/WMShellModule`, `TvWMShellModule`, `DynamicOverride` (for "specialized modules"), `UsedDownstream` |

## Architecture

### `PcSystemUI`: a SystemUI variant (system_ext)

Built like `aosp/packages/apps/Car/SystemUI`: its `Android.bp` has `overrides: ["SystemUI"]`,
`system_ext_specific`, `certificate: "platform"`, `privileged`, and it swaps parts of SystemUI
through Dagger (`CarSystemUIInitializer` extends `SystemUIInitializer`; `CarWMComponent` and
`CarWMShellModule` replace the default Shell module). `PcSystemUI` does the same with a
`PcWMShellModule` that provides:

- **`hyprtile`**, the layout engine: one layout tree (dwindle or master) per desk. Task opened,
  closed, moved to another desk, dragged or resized → new bounds, applied with a
  `WindowContainerTransaction` inside a Shell transition, so app windows animate.
- its own window placement for desktop tasks, in place of `DesktopTasksController`'s default;
- a `WindowDecorViewModel` that draws gaps, rounded corners, the gradient active border and a
  minimal caption (or none);
- keybinds from the configuration, through `KeyGestureEvent`;
- edge-swipe and pinch gestures for touch (`HyprTouch`, D6).

`hyprtile` takes only declarative configuration (gaps, colours, beziers, layout, rules). Lua
never runs in the SystemUI process, so a broken script cannot take SystemUI down. The layout
engine is plain Kotlin with unit tests, independent of Shell. Changes to `frameworks/base`
should be limited to opening extension points (visibility, a hook) where Shell has none.

### `HyprLauncher`: home, recents provider, bar, Lua (system_ext)

- The HOME activity and the **recents provider** (`config_recentsComponentName` in an RRO),
  replacing both Smart Dock and Launcher3/Quickstep. SystemUI binds the recents provider's
  service and hands it Shell's interfaces through `ExternalInterfaceBinder`, the way
  Quickstep gets `IDesktopMode`; `IHyprShell` is added to that same set, so no custom
  permission is needed.
- The bar (workspaces, running apps, clock, tray; modules scriptable in Lua), the rofi-like
  app launcher, the overview, the configuration error screen.
- The Lua runtime: reads `init.lua`, turns it into a Parcelable configuration for
  `hyprtile`, reloads on save (`FileObserver`), keeps the last good configuration on errors.
  Event hooks (`hl.on("window.open", ...)`) run here, asynchronously. Engine: the tree's
  `external/lua` (5.4) with a small JNI binding (D5); `os`, `io`, `debug` and `package` are
  not exposed.

### `IHyprShell`

`setConfig(config)`, `dispatch(name, args)` (Hyprland-style dispatchers: `movefocus`,
`movewindow`, `workspace`, `togglefloating`, `killactive`, ...) and a listener for window,
workspace and focus events.

### Partitions

| Piece | Where |
|---|---|
| `PcSystemUI`, `HyprLauncher` | `system_ext`, privileged, platform key |
| `privapp-permissions` allowlist | `system_ext/etc/permissions` |
| Desktop defaults, status bar off, `config_recentsComponentName` | RRO (`product` or `vendor`) |
| Feature switches | aconfig flags, e.g. `enable_dwindle` |
| `system` | stays generic |

Device-tree home: a new `aosp-device/hypr/` (`hypr.mk`, included by `aosp_pc_x86_64.mk` in
place of the Smart Dock pieces of `desktop.mk`), with `PcSystemUI/`, `HyprLauncher/`,
`hyprtile/` and the RROs.

## `PcSystemUI` skeleton (D0)

`aosp-device/hypr/PcSystemUI/`, added to the product by `hypr/hypr.mk` (included from
`aosp_pc_x86_64.mk`; Smart Dock and Launcher3 stay as they are):

| File | Role | AOSP counterpart |
|---|---|---|
| `Android.bp` | `PcSystemUI-application` (Dagger graph, KSP, same flags) + `android_app PcSystemUI` (`overrides: ["SystemUI"]`, `system_ext_specific`, `privileged`, platform key) | `SystemUI-application` + `SystemUI` |
| `AndroidManifest.xml` | `tools:replace="android:appComponentFactory"` → `PcSystemUIAppComponentFactory` | `.PhoneSystemUIAppComponentFactory` |
| `PcSystemUIAppComponentFactory.kt` | creates `PcSystemUIInitializer` | `PhoneSystemUIAppComponentFactory` |
| `PcSystemUIInitializer.kt` | returns `DaggerPcGlobalRootComponent.builder()` | `SystemUIInitializerImpl`, `CarSystemUIInitializer` |
| `PcGlobalRootComponent.java` | root component, `getWMComponentBuilder()` → `PcWMComponent.Builder` | `ReferenceGlobalRootComponent`, `CarGlobalRootComponent` |
| `PcSysUIComponent.java` | SysUI subcomponent, same module list as the reference | `ReferenceSysUIComponent` |
| `wmshell/PcWMComponent.java` | Shell subcomponent on `PcWMShellModule` | `WMComponent`, `CarWMComponent`, `TvWMComponent` |
| `wmshell/PcWMShellModule.java` | D0: `@Module(includes = WMShellModule.class)`, nothing else | `WMShellModule`, `CarWMShellModule`, `TvWMShellModule` |

How SystemUI picks its variant: there is no resource or property. The APK's manifest names an
`appComponentFactory` (a `SystemUIAppComponentFactoryBase`), whose
`createSystemUIInitializer()` returns the `SystemUIInitializer`; the initializer's
`getGlobalRootComponentBuilder()` returns the root Dagger component, and the root component's
`getWMComponentBuilder()` return type decides which Shell subcomponent (and so which Shell
module) is built. `SystemUIInitializer.init()` then hands the subcomponent's `WMComponent`
getters (`getShell()`, `getDesktopMode()`, ...) to the SysUI subcomponent. A variant can grab
its own Shell objects through extra getters on its `WMComponent` and an override of
`prepareSysUIComponentBuilder()` (CarSystemUI calls `initWmComponents()` there to create its
controllers eagerly). The variant APK keeps the package name `com.android.systemui` and the
`android.uid.systemui` shared UID, and `overrides` keeps AOSP's SystemUI out of the image.

Checked on Cuttlefish (2026-11-21, `--display0=width=2560,height=1080,dpi=160`, fresh
userdata): `pm path com.android.systemui` is `/system_ext/priv-app/PcSystemUI/PcSystemUI.apk`,
the image has no `SystemUI` any more, a heap dump of the SystemUI process contains
`DaggerPcGlobalRootComponent`, Settings and Clock open freeform with Shell's caption, Smart
Dock's bar shows (hidden while Settings is in front, as before: docs/desktop-mode.md), and the
crash buffer is empty (the only ANRs are the known `com.android.phone` ones of Cuttlefish
without a modem).

Not checked in Waydroid in D0 (the user allowed Waydroid tests for Phase D after D0 was
verified; D1 did it through the overlay, D7 with the full image). Trying `PcSystemUI` there needs the overlay to add
`/system_ext/priv-app/PcSystemUI` and hide `/system_ext/priv-app/SystemUI` (an overlayfs
whiteout), or a repacked image (docs/waydroid-aosp17.md); the next sub-phase that boots
Waydroid does it.

Build note: SystemUI's keep rules must be passed in `proguard_flags_files`
(`:sysui_proguard_common_and_kotlin`). In `included_proguard_flags_files` they are only
dependencies for a flags file that `-include`s them, so R8 dropped
`com.android.systemui.VendorServices` (created by reflection from
`config_systemUIVendorServiceComponent`) and SystemUI crash-looped with
`ClassNotFoundException`.

## Shell extension points (D0)

How Shell's Dagger graph is built (`frameworks/base/libs/WindowManager/Shell/src/com/android/wm/shell/dagger/`):

- `WMShellBaseModule` holds what every form factor shares and declares the variable pieces as
  `@BindsOptionalOf @DynamicOverride` (`FullscreenTaskListener`, `FreeformComponents`,
  `SplitScreenController`, `MixedTransitionHandler`, `StartingWindowTypeAlgorithm`,
  `DesktopMode`, `DesktopTasksController`, `DesktopUserRepositories`, `DesksOrganizer`,
  `PackageUpdateController`, `InteractiveTasksTransitionObserver`, ...), plus
  `Optional<X>` providers that return them only when the feature is on.
- A product module supplies those `@DynamicOverride` bindings: `WMShellModule` (handheld,
  includes `WMShellBaseModule`, `PipModule`, `ShellBackAnimationModule`, `LetterboxModule`,
  `PinnedLayerModule`, `DesktopModule`, `HandheldContainersModule`, `BubbleModule`),
  `TvWMShellModule` (TvSystemUI), `CarWMShellModule` (CarSystemUI, includes
  `WMShellBaseModule` and its own automotive modules, not `WMShellModule`).
- `UsedDownstream` only marks code used by such downstream variants.
- Dagger cannot override a binding: a second `@Provides` for the same key is a duplicate-binding
  error. So the `@DynamicOverride` slots are override points only for a module that does **not**
  include `WMShellModule`. A variant that includes `WMShellModule` (D0) can only add bindings.

What this means for `PcWMShellModule`:

| Piece | Where it is bound | Replaceable from `PcSystemUI`? |
|---|---|---|
| Any new object (hyprtile controller, a `TransitionHandler`, a `TransitionObserver`, an `ITransitionPlanner`, key gesture handler, desk listeners) | new `@Provides` in `PcWMShellModule`, created eagerly from `PcWMComponent` | **Yes**, additive, D0 layout works as is |
| `DesktopTasksController` (desktop task placement: `handleRequest` → `getInitialBounds` → `calculateInitialBounds` in `DesktopModeUtils.kt`) | `@DynamicOverride` in `WMShellModule` | Binding: yes, with a forked module (below). Behaviour: **no**, it is a final Kotlin class (~7000 lines, 60 constructor arguments) and placement is in final methods, so a replacement is a full copy of the class |
| `WindowDecorViewModel` (captions, borders, corners) | plain `@Provides` in `WMShellModule` (returns `DesktopModeWindowDecorViewModel` when desktop mode is on, else `CaptionWindowDecorViewModel`) | **Yes** with a forked module: `WindowDecorViewModel` is a public interface; `DesktopModeWindowDecorViewModel` is a public, non-final Java class that can be wrapped or subclassed |
| `DesktopModeWindowDecorViewModel` itself, `AppToWebRepository`, `DesktopModeKeyGestureHandler` | plain `@Provides` in `WMShellModule` | Yes with a forked module; the key gesture handler is final, but a second handler can register its own `KeyGestureEvent`s additively |
| `DesksController` (desk bookkeeping) | `DesktopModule` (included by `WMShellModule`) | Yes with a forked module that leaves `DesktopModule` out and copies it; final Kotlin class |
| `DeskSwitchTransitionHandler` (desk switch animation) | plain `@Provides` in `WMShellModule` | Binding yes with a forked module; final Kotlin class, so a new handler, not a subclass. Easier: a higher-priority `TransitionHandler` added after it (`Transitions` asks handlers newest first) that claims desk-switch transitions |
| `DesksOrganizer` (desk roots in WM) | `@DynamicOverride` in `WMShellModule` | Yes with a forked module; `DesksOrganizer` is an interface |
| `FreeformComponents`, `MixedTransitionHandler`, `SplitScreenController` | `@DynamicOverride` in `WMShellModule` | Yes with a forked module |

"Forked module" = `PcWMShellModule` stops including `WMShellModule`, includes
`WMShellBaseModule` and `WMShellModule`'s other includes (or copies of them), and carries a copy
of `WMShellModule`'s ~2400 lines of bindings with the few it replaces changed. That is what
CarSystemUI does, it needs no change in `frameworks/base` (everything `WMShellModule` calls is
public; Kotlin `internal` classes are public in bytecode), and it stays correct because the tree
is fixed to `android-17.0.0_r1`. The cost is that the copy must be refreshed by hand on an AOSP
update.

Runtime hooks Shell already offers without replacing anything (enough for D1):

- `Transitions.addHandler()`: handlers are asked in reverse order of registration, so a handler
  added at `ShellInit` after Shell's own wins `handleRequest`/`startAnimation` for the
  transitions it claims (e.g. task open and close in a desk), and can return a
  `WindowContainerTransaction` with tiled bounds.
- `Transitions.registerObserver()` (task open/close/move seen by everyone) and
  `Transitions.addPlanner()` (`ITransitionPlanner`, newest first) for animation plans.
- `DesktopTasksController.addVisibleTasksListener`, `addDeskChangeListener`, and the public
  `moveTaskToDesk`, `minimizeTask`, `activateDesk`, `createDesk`, `removeDesk`; `IDesktopMode`
  for the launcher side.
- Not available: a second `ShellTaskOrganizer` listener for the freeform type (one listener per
  type, `addListenerForType` throws on a second one).

Where `frameworks/base` would need an extension point (a small patch in
`libs/WindowManager/Shell`, kept in `tools/patches/`):

- **Initial placement of a desktop task.** `getInitialBounds()` is final and applies remembered
  bounds, cascading and gravity. Without a hook, hyprtile re-tiles right after the open
  transition (a visible second move) or claims the open transition itself and loses Shell's
  desk bookkeeping for it. The clean fix is an optional `DesktopTaskPlacementPolicy` interface
  (`@BindsOptionalOf` in `WMShellBaseModule`, consulted first by `getInitialBounds()` and the
  re-layout paths on close/minimize).
- **Turning off Shell's own snapping and two-window tiling** (`windowdecor/tiling/`,
  `SnapController`, drag-to-snap visual indicator) where they fight hyprtile: today this is
  flag-driven (`DesktopExperienceFlags`), and per-feature switches are not all exposed; a forked
  module can rebind `DesktopTilingDecorViewModel`, but `DesktopModeWindowDecorViewModel` takes
  it as a concrete class, so dropping it means a decoration view model of our own (D3).
- **Desk switch animation** if the higher-priority handler turns out to race
  `DesktopTasksController`'s own desk-activation transition (to be checked in D2).

Plan from here: D1 adds a hyprtile controller additively (handler + observer, D0 layout) and
first tries placement without a patch; if the second move is visible, it adds the placement
hook. D3 is the first sub-phase that needs the forked module (its own `WindowDecorViewModel`).
D1 needed no hook (below, "`hyprtile` and dynamic tiling (D1)").

## `hyprtile` and dynamic tiling (D1)

### The engine

`aosp-device/hypr/hyprtile/`, plain Kotlin with no Android types (`java_library hyprtile`,
host and device), package `com.android.hyprtile`:

| File | What |
|---|---|
| `Geometry.kt` | `Box` (a Rect with exclusive right/bottom), `Insets`, `applyGaps` |
| `TileConfig.kt` | the declarative configuration: `layout`, `gapsIn`, `gapsOut`, `reserved` (bar space), dwindle's `splitWidthMultiplier`, `defaultSplitRatio`, `preserveSplit`, `forceSplit`, master's `masterFactor`, `newIsMaster`, `newOnTop`, `floatPackages` |
| `DwindleLayout.kt` | Hyprland's dwindle: a binary tree; a new window splits the target window's box (the focused one, else the newest); top/bottom when `height * split_width_multiplier > width`, else side by side, recomputed on every arrange unless `preserve_split`; closing gives the box to the sibling; `togglesplit`, `swap`, `splitratio` |
| `MasterLayout.kt` | Hyprland's master, orientation left: master takes `mfact` of the width, the stack shares the rest in rows; closing the master promotes the top of the stack |
| `HyprTile.kt` | one layout per workspace (an AOSP desk), floating windows, `open`/`close`/`toggleFloating`/`swap`/`arrange`; switching the layout kind keeps the windows |
| `FloatRules.kt` | `shouldFloat`: a `float` window rule (the built-in `DEFAULT_WINDOW_RULES` tile Settings' dialogs, then the user's), translucent, dialog-themed (`windowIsFloating`), listed in `floatPackages`, or a minimum size larger than the work area |

Gaps follow Hyprland: the work area is the display's stable bounds minus `reserved`; a window
side on the work area's edge gets `gaps_out`, an inner side `gaps_in`, so neighbours are
`2 * gaps_in` apart. Split positions are rounded once and shared by both children, so tiles
never overlap and never leave a stray pixel.

Tests: 32 JUnit tests in `hyprtile/tests/` (exact boxes on 2560x1080 and 1920x1080, ratios,
preserve/toggle split, swap, workspaces, floating, layout switch, float rules, and 2000
random open/close steps that check the tiles stay inside the area and never overlap).
`aosp-device/hypr/hyprtile/run-tests.sh` compiles and runs them with the tree's kotlinc and
JDK in a few seconds without Soong; under Soong they are `java_test_host hyprtile-tests`
(`m hyprtile-tests`, or `atest hyprtile-tests`). Both pass.

### Wiring into Shell (no `frameworks/base` change)

`PcSystemUI/src/com/android/systemui/wmshell/HyprTileController.kt`, provided by
`PcWMShellModule` and created by `PcWMComponent.init()` after `getShell()` (so that its
ShellInit callback runs after Shell's own and its handler is the newest). It uses only the
runtime hooks D0 listed:

- **Request path.** As the newest `Transitions.TransitionHandler` it sees every
  `TRANSIT_OPEN`/`TO_FRONT`/`CLOSE`/`TO_BACK` request of a standard task on a display with an
  active desk first. It lets the other handlers answer (`Transitions.dispatchRequest(...,
  skip = this)`, so `DesktopTasksController` still does all of its desk bookkeeping), updates
  hyprtile, and adds `setBounds` for every tiled task whose tile moved to *their*
  `WindowContainerTransaction`; it returns their `RequestResult` unchanged otherwise, so the
  handler that would have animated still animates. The new window and its neighbours move in
  one Shell transition, with no second move. It never animates itself.
  Mixed handlers dispatch the request again from inside their own `handleRequest`, which comes
  back to this handler; the nested call steps aside (found on Waydroid: without the guard the
  request was handled twice). A task moved into a desk gets windowing mode `UNDEFINED` in the
  WCT (it inherits `FREEFORM` from the desk root); that counts as freeform.
- **Observer path.** As a `TransitionObserver`, 100 ms after any transition finishes (the
  repository learns about tasks from task-info callbacks that can come just after), it
  compares the active desk's expanded tasks (`DesktopRepository.getExpandedTasksIdsInDeskOrdered`,
  closing tasks and non-freeform tasks left out) with the layout and, if they differ, starts
  one `TRANSIT_CHANGE` with the new bounds. This catches what comes without a request:
  Shell's own minimize and close buttons, `moveTaskToDesk`, desks restored at boot, and the
  first window of a desk (the desk becomes active only with that transition, so the request
  path sees no active desk yet).
- Bounds are written only when a task's tile changes, so a window the user drags or resizes
  stays where it was put until the next layout change (and the observer cannot loop on an
  app that refuses a size).
- Floating: decided when the task first appears, and checked again on every sync while it
  floats, because a task can open behind a translucent activity (Contacts' permission dialog)
  and then become a normal window. Floating tasks keep Shell's own placement.
- Configuration until D5's Lua: system properties, read on each request and sync:
  `persist.hypr.tiling` (default true; false turns tiling off), `persist.hypr.layout`
  (`dwindle`/`master`), `persist.hypr.gaps_in` (5), `persist.hypr.gaps_out` (12),
  `persist.hypr.reserved_top`/`reserved_bottom` (0), `persist.hypr.float_packages`
  (comma-separated). The work area is `DisplayLayout.getStableBoundsForDesktopMode()` (status
  bar and taskbar already excluded).

Decided: no placement hook in `frameworks/base` for D1. The request path puts the new window
straight into its tile inside the open transition, so the extension point D0 anticipated
(`DesktopTaskPlacementPolicy`) is not needed; `tools/patches/` gets nothing.

### Checked on Waydroid (2026-11-21)

Waydroid replaced Cuttlefish as the test target (user, 2026-11-21). `PcSystemUI.apk` went into
the AOSP 17 image through the overlay, without repacking:
`/var/lib/waydroid/overlay/system_ext/priv-app/PcSystemUI/PcSystemUI.apk` plus an overlayfs
whiteout (`mknod c 0 0`) at `/var/lib/waydroid/overlay/system_ext/priv-app/SystemUI`, which
hides the image's SystemUI (removing both entries brings it back). `pm path com.android.systemui`
is then the overlay's APK. Tested on an empty data directory
(`XDG_DATA_HOME=~/.local/share/waydroid-test`), since the user's data sits at a locked
keyguard (`RUNNING_LOCKED`, a lock credential), with the Waydroid window alone on host
workspace 4 (the user's data also had `persist.waydroid.width` at 394, saved while the
window was tiled narrow on the host; it is back at 2560): display 2538x1058, density 180 (Waydroid's; the 2560x1080/160 of the plan is
Cuttlefish's). Stable bounds are `[0,27][2538,995]`, so with `gaps_out` 12 the work area is
`[12,39][2526,983]`.

Opening Settings, Contacts, Calendar (which also opened microG's sign-in activity, a task of
its own), Files and Clock one after another, then closing two and minimizing one
(`adb`-equivalent: `waydroid shell`, `dumpsys activity containers`, `screencap -p`):

| Step | Tiled task bounds |
|---|---|
| Settings | `[12,39][2526,983]` |
| + Contacts | Settings `[12,39][1264,983]`, Contacts `[1274,39][2526,983]` |
| + Calendar, microG sign-in | Contacts `[1274,39][1899,983]`, Calendar `[1909,39][2526,506]`, microG `[1909,516][2526,983]` (the right half is still wider than tall, so it split side by side, then top/bottom) |
| + Files | microG `[1909,516][2216,983]`, Files `[2226,516][2526,983]` |
| + Clock | Files `[2226,516][2526,763]`, Clock `[2226,758][2526,1005]` (Clock's minimum height, see below) |
| Files closed (`am force-stop`) | Clock takes Files' box, `[2226,516][2526,983]`, in the close transition |
| Calendar closed | the right column re-tiles: microG `[1909,39][2526,506]`, Clock `[1909,516][2526,983]` |
| Settings minimized (caption button) | Contacts `[12,39][1264,983]`, microG `[1274,39][1899,983]`, Clock `[1909,39][2526,983]` |
| Settings brought back (`am start`) | tiled again next to the focused Clock: `[1909,516][2526,983]` |
| `persist.hypr.layout=master`, Messaging opened | master `[12,39][1391,983]` (mfact 0.55), four stack rows on the right |
| `dwindle`, gaps 0, Messaging closed | `[0,27][1269,995]`, `[1269,27][1904,995]`, ... (exact halves, no gaps) |

From the second window on, the new window lands in its tile inside its own open transition
and the neighbours move in the same transition; closes from the app side (`force-stop`) go
the same way. The first window of a desk, the caption's minimize and close buttons go through
the observer (one `TRANSIT_CHANGE` right after). Contacts' notification-permission dialog,
which opens on top of the tiled Contacts task, does not make it float. No SystemUI crash.
Screenshots: `out/hypr-d1/` (`open1..5.png`, `close1..2.png`, `min1.png`, `restore1.png`,
`master.png`).

Bugs found on the way and fixed: the request was handled twice (mixed handlers dispatch it
again), a task entering a desk has mode `UNDEFINED` in the WCT, a new task is not known to
`ShellTaskOrganizer` at request time (its bounds were skipped and Shell's default
`[355,128][2182,889]` stayed; the request's own `TaskInfo` is used now), and a permission
dialog on top of a tiled task floated the whole task.

Known limits (left for later sub-phases):

- An app's minimum size wins over its tile: DeskClock asks for more height than a quarter
  tile, so WindowManager makes it taller and it overlaps its neighbour by a few pixels at the
  bottom. A layout that knows minimum sizes (or floats such a window) is a later refinement.
- A window the user maximizes, drags or resizes keeps its bounds until the next layout change
  re-tiles it; `togglefloating`, `movewindow` and resizing tiles are D2.
- The first window of a desk is placed by the observer, a moment after Shell placed it.
- Only the active desk of each display is tiled; one tree per desk is D2 (done there).

### Stacking and resizing tiles (2026-11-23)

Asked by the user after D1: in the dwindle layout floating windows always stay above tiled
ones, and resizing a tiled window resizes its neighbours so the layout stays tiled.

- **Stacking: two layers** (`HyprTileController.updateLayer`, `zRank`, `raiseAboveTiled`).
  Tiled windows (a maximized one too) form the bottom layer; floating windows, windows of a
  shown special workspace and pinned windows (in that order) the top one. Focusing a tiled
  window (a click, `focuswindow`, the taskbar, an app starting an activity) never lifts it over
  a floating window; floating windows stack among themselves, and the one focused goes to the
  top. It applies to every layout, as in Hyprland.
  - The first try only reordered the floating windows back above a tiled window brought to
    front: in the same transition for a request (a click), but Shell brings windows to front
    by itself too (`moveTaskToFront` from a press on a window, `focuswindow`, the taskbar), and
    for those the fix came from the sync a moment later: the tiled window showed on top for
    a frame (seen on Waydroid).
  - So every window of the top layer is an **always-on-top child task of its desk**
    (`WindowContainerTransaction.setAlwaysOnTop`, as pinned windows were since E1).
    WindowManager then keeps them above the tiled ones whatever reorders a tiled window, with
    nothing of ours in between. The flag follows the window's state: set in the transaction
    that floats or tiles it (`togglefloating`, `pin`, leaving a special workspace, a request
    that opens it), and checked for every task of the active desk on each sync (window rules,
    anything else). Reorders within the top layer (pinned above floating above special) still
    ride along with requests and the sync.
  - Key focus: `tools/patches/aosp17-wm-pinned-focus.patch` (E1) lets a task brought to front
    under always-on-top siblings keep the focus, so a focused tiled window under a floating
    one does get the keys. A floating window takes the focus with a tap, as an activity
    brought to front; one case was missing: when it was on top of its layer already and the
    focus had gone to a tiled window by a reorder (`focuswindow`), a press on it produced no
    to-front request at all and the focus stayed. `HyprMouse` now reports every press to
    `HyprTileController.clickFocus`, which gives the focus (`setFocusedTask`) to the top window
    of the top layer under the pointer when that one does not have it. `focuswindow` on a
    floating window uses `setFocusedTask` too (it was only for pinned ones).
  - A tile brought to front under a floating window (`focuswindow`, `movefocus`, some taps)
    got WindowManager's focused app but not the key focus (2026-11-23): in a multi-resumed
    desk `TaskFragment.resumeTopActivity` sets the focused app of an already resumed activity
    without asking for the focused window again, and the reorder that ran before had computed
    it with the old app. The same patch now marks the focus as changed
    (`mFocusMayChange` and a traversal) when that call changes the focused app.
  - Shell drew no caption on an always-on-top task (`CaptionVisibilityHelper.allowedForTask`,
    meant for PiP and bubbles). With `shell.caption = "floating"` or `"all"` floating windows
    would have lost theirs; `tools/patches/aosp17-shell-floating-caption.patch` (Shell, so it
    ships in `PcSystemUI`) keeps the caption for a freeform task that has a parent task (a
    desk). The default since `3526555` is no caption at all.
  - This replaces E1's `keepPinnedOnTop`.
- **Resizing a tile by its edges** (`onTransitionReady` / `onEdgeResize`). Shell's resize
  handles stay on tiled windows (only the caption is gone); a drag ends in a `TRANSIT_CHANGE`
  of that one task started by its `ResizeTaskPositioner`. The observer notes such a
  transition when the task is tiled and its size differs from its tile, and when it finishes
  hands the moved edges to `HyprTile.resizeEdges`: in dwindle the split line next to each moved
  edge follows it (the nearest split of that direction with the window on the other side, not
  just the nearest split), so the neighbours on that side shrink or grow; an edge on the work
  area's border has no neighbour and stays. The splits inside the resized part keep their
  ratios, as in Hyprland. Master moves `mfact`. The neighbours move in one animated
  `TRANSIT_CHANGE` when the button is released (Hyprland moves them live; Shell gives no hook
  while the drag runs, only its veil).
- Tests: `ResizeEdgesTest` (7; 160 in all pass).

Checked on Waydroid (test data, 2538x1058): with Files and Clock floating over tiled
Settings, Contacts and Files, `dumpsys activity activities` shows `isAlwaysOnTop` on the two
floating tasks only. A mouse click on Settings and `hyprctl dispatch focuswindow` on Contacts
give them the focus (`mFocusedApp`) while both floating windows stay above; a click on the
lower floating window brings it above the other and focuses it; after `focuswindow` on a tiled
window, a click on the top floating window focuses it (`click focuses floating task 224`).
With `hyprctl keyword shell:caption floating` the floating Files keeps its caption.
Screenshots `out/hypr-resize/tiled-focused-under-float.png`, `floating-layer-caption.png`.
Dragging the edge between Settings and Contacts 200 px to the right gave Settings
`[12,45][1464,1046]` and Contacts `[1474,45][2526,1046]`; with five tiles, dragging the line
between Calendar and the microG window 100 px left moved only that line, and dragging the
middle column's right edge moved the column's line and shifted its inner splits
proportionally. Screenshots: `out/hypr-resize/`.

## Workspaces and keybinds (D2)

Code: `PcSystemUI/src/com/android/systemui/wmshell/` (`HyprTileController.kt` dispatchers,
`HyprKeybinds.kt`, `HyprSnapHandler.kt`, provided by `PcWMShellModule` and created by
`PcWMComponent.init()`), and in the engine `Direction.kt` (`movefocus` geometry) and
`Binds.kt` (bind parsing, the default binds, workspace arguments). Still no `frameworks/base`
change.

### Workspaces are desks

- Workspace N of a display is its N-th desk in Shell's order (`DesktopRepository.getDeskPosition`),
  so Shell's desk-switch slide goes the right way. A missing desk is created on demand
  (`DesktopTasksController.createDesk(enforceDeskLimit = false)`); going to workspace 5 with
  two desks creates desks 3, 4 and 5 (desks have no numbers of their own; the empty ones stay
  until used). Workspaces 1-9 (Hyprland allows more; the binds stop at 9). Empty desks are not
  removed when left (Hyprland removes empty workspaces; Shell keeps desks, which D4's bar will
  show as empty).
- Each desk keeps its own hyprtile layout (D1's `HyprTile` already held one per desk id; D1
  only synced the active one). A desk's layout can change while it is hidden (`movetoworkspace`
  from it); the sync writes its tiles when it shows again.
- `workspace N`: `addDeskActivationChanges()` and `DeskSwitchTransitionHandler.startTransition()`,
  the same calls Shell's `activateNextDesk()` makes, so the switch is Shell's lateral slide, plus
  the target desk's tiles in the same `WindowContainerTransaction`. Relative arguments `e+1`,
  `e-1`, `+1`, `-1` work. With no desk active (home), Shell's `activateDesk()`.
- `movetoworkspace N` follows the window, as in Hyprland: one desk-switch transition that
  activates the target desk, reparents the task (`addMoveToDeskTaskChanges()`, public), and
  carries the new tiles of both desks; the old desk closes the gap and the window lands in its
  tile on the new one, with the slide. A floating window stays floating.

### Dispatchers

`HyprTileController.dispatch(name, arg)` (Hyprland's names; D4's `IHyprShell.dispatch` will
call the same method):

| Dispatcher | What it does |
|---|---|
| `workspace N` / `e±1` | switch desks with the slide (above) |
| `movetoworkspace N` | move the focused window and follow it |
| `movefocus l/r/u/d` | brings the neighbour to front (focus follows): the closest window beyond that edge that overlaps on the other axis, ties to the larger overlap; with none, the nearest window wholly beyond the edge (floating ones); nothing at the layout's edge |
| `movewindow l/r/u/d` | tiled: swaps with that neighbour in the layout tree; floating: moves to that edge of the work area. At the edge of the layout (tiled) or of the work area (floating) the window goes on to the display in that direction, as Hyprland does with monitors |
| `movewindow mon:<monitor> [silent]` | moves the focused window to another display's active workspace (tiled there, or floating with its size in dp kept); `<monitor>` is `l/r/u/d` (the display topology), `+1`/`-1` (display ids in order, cycling), a display id or `DISPLAY-<id>` (hyprctl's names); `silent` leaves the focus on the display the window left (docs/gts7l-usbc-hub.md, "The hypr desktop on an external display") |
| `movecurrentworkspacetomonitor <monitor>` | the windows of the active workspace (not the minimized ones) go to the other display's active workspace |
| `focusmonitor <monitor>` | focuses the top window of that display's active workspace |
| `togglefloating` | tiled → floating, centred, half the work area's width and two thirds of its height; floating → back into the layout next to the newest tiled window. A window the user floated stays floating (the sync and float rules leave it); apps that declare themselves not resizable tile and float like any other |
| `togglesplit` | dwindle: flips the split that holds the focused window |
| `fullscreen 1` | maximize inside the desk: the work area without gaps, the tile is kept; again, and the window goes back to its tile |
| `fullscreen` / `fullscreen 0` | Shell's real fullscreen, out of the desk and back; the window still belongs to its workspace: `workspace` to that one changes nothing, to another one puts the window back in its desk (hidden there, earlier bounds), and showing its workspace again makes it fullscreen in the same transaction that leaves the other desk (no step through its desk); back in its desk, a tiled window takes its tile again (before, it kept the bounds Shell gives a window entering a desk, portrait-shaped for an app that declares portrait), as after Shell's own fullscreen or exit-desktop paths. A window opened while a fullscreen one is in front and no desk is active (WindowManager would launch it fullscreen too, e.g. the Bluetooth settings from the Quick Settings tile over Moonlight) opens tiled on the last active workspace instead, Hyprland's `new_window_takes_over_fullscreen = 2`; translucent tasks (dialogs) stay over the fullscreen window |
| `killactive` | Shell's `quitFocusedDesktopTask()` (what its close key gesture does) |
| `exec <package>` | starts the package's launcher activity as the current user; desktop mode puts it on the active desk, where it is tiled |

The focused window is the globally focused task of the active desk
(`FocusTransitionObserver`), as for Shell's own key gestures.

### Keybinds without a framework patch

`InputManager`'s key gestures have fixed types (`KeyGestureEvent.KEY_GESTURE_TYPE_*`), none of
them "workspace 3" or "move focus left". But the server never checks the type: a "custom input
gesture" (the shortcuts a user can define in Settings, `addCustomInputGesture`) maps a key
trigger to any int, `interceptKeyBeforeDispatching` matches it before the focused app sees the
key, and the gesture goes to the process that registered a handler for that int. So
`HyprKeybinds` gives every bind a private type (`0x48590000` + its index, 128 slots), registers
one `KeyGestureEventHandler` for all of them, and maps a gesture back to its dispatcher. The
SystemUI process already holds `MANAGE_KEY_GESTURES`; the
`enable_customizable_input_gestures` flag is on in this release. InputManager stores custom
gestures per user on disk; `HyprKeybinds` removes its own (by type) and adds the current list
at every start, so a changed modifier or bind replaces the old one. A bind whose keys a user
shortcut already uses, or that AOSP reserves (all of AOSP's system shortcuts use META, plus
ALT+TAB), is skipped with a log line.

**Now (2026-12): Lua only, the modifier per device.** The properties below (`persist.hypr.mod`,
`persist.hypr.terminal`, `persist.hypr.bind.*`) and the Kotlin default binds are gone: every
shortcut is a Lua bind (hyprlua's `shell-defaults.lua`, the shipped init.lua and binds.lua, on
`$mainMod`), the main modifier defaults to ALT on Waydroid and SUPER on real hardware, and the
shell's binds win over AOSP's META shortcuts (`tools/patches/aosp17-input-hypr-meta-binds.patch`).
docs/hypr-lua.md, "System shortcuts", has the inventory. The rest of this section is how D2
started.

**Default modifier (D2): ALT.** On Waydroid the host's Hyprland takes SUPER before Android sees it,
and every AOSP system shortcut (`InputGestureManager`) is on META, so ALT is the one modifier
free on both. It is one setting, `persist.hypr.mod` (`ALT`, `SUPER`, `CTRL ALT`, ...); D5's Lua
sets it. Default binds, after Hyprland's example configuration (`$mod` = ALT):

| Keys | Dispatcher |
|---|---|
| `$mod 1`..`9` | `workspace 1`..`9` |
| `$mod SHIFT 1`..`9` | `movetoworkspace 1`..`9` |
| `$mod` arrows | `movefocus l/r/u/d` |
| `$mod SHIFT` arrows | `movewindow l/r/u/d` |
| `$mod CTRL SHIFT` arrows | `movewindow mon:l/r/u/d` (to the display in that direction) |
| `$mod C` | `killactive` |
| `$mod V` | `togglefloating` |
| `$mod J` | `togglesplit` |
| `$mod F` / `$mod SHIFT F` | `fullscreen 1` / `fullscreen 0` |
| `$mod E` | `exec com.android.documentsui` (Files) |
| `$mod Q` | `exec` of `persist.hypr.terminal`, when set (AOSP has no terminal) |

Extra binds until D5: `persist.hypr.bind.1` .. `.32`, one Hyprland bind line each
(`ALT SHIFT, Q, exec, com.termux`, `$mod` allowed); one replaces a default on the same keys.
A single property for all binds does not work: a property value holds at most 92 bytes. Key
names are Android's (`KEYCODE_` dropped) with xkb's common ones mapped (`LEFT` → `DPAD_LEFT`,
`RETURN` → `ENTER`, `BACKSPACE` → `DEL`, ...). The list is read at SystemUI start; D5 will push
changes through `IHyprShell` and call `installBinds()` again.

### Shell's own shortcuts and snapping

- **Key gestures.** `DesktopModeKeyGestureHandler` registers nine gesture types, and a type
  can have only one handler per process, so `HyprKeybinds` unregisters Shell's handler
  (`InputManager.unregisterKeyGestureEventHandler`, Shell's handler object comes from Dagger)
  and registers those types itself: snap left/right (META `[` / `]`) → `movewindow l/r`, toggle
  maximize (META `=`) → `fullscreen 1`, previous/next desk (META CTRL `[` / `]`) →
  `workspace e-1/e+1`; minimize, close, fullscreen and move-to-next-display go back to Shell's
  handler (`handleKeyGestureEvent` is public), as does everything while `persist.hypr.tiling`
  is false.
- **Snapping and two-window tiling.** Every snap (the caption menu's snap buttons, dragging a
  window to the left or right screen edge, the snap key gestures) ends in
  `SnapController.snapToHalfScreen()`, which forwards to the one `SnapEventHandler` given to
  its public `start()`; `DesktopModeWindowDecorViewModel` passes itself. `HyprSnapHandler`
  calls `start()` again at ShellInit and so comes first: a snap of a tiled window swaps it with
  its neighbour on that side, a floating one joins the layout, and the window's tile is written
  again (the drag moved it). Shell's `DesktopTilingDecorViewModel` never gets a pair, so no
  divider and no half-screen pair fight the layout. Everything else is forwarded to Shell's
  handler, and everything is while tiling is off. Left as is: Shell's drag indicator (the
  half-screen preview while dragging to an edge) still shows; D3 owns the decorations.

### Checked on Waydroid (2026-11-21)

PcSystemUI through the overlay as in D1, empty test data, 2538x1058, `gaps_in` 5,
`gaps_out` 12, keys sent with `input keycombination KEYCODE_ALT_LEFT ...`:

| Step | Result |
|---|---|
| Settings, Clock, Files on workspace 1 | dwindle tiles; `HyprKeybinds: 32 binds installed, main modifier [ALT]` |
| ALT arrows | focus moves left/right/up/down between tiles; at the layout's edge nothing happens |
| ALT SHIFT LEFT on Files | Files and Settings swap tiles |
| ALT V twice | Files floats centred at `[634,188][1903,833]`, the others re-tile; again and it is back in the layout |
| ALT F twice | Files `[0,27][2538,995]`, then back to `[1909,516][2526,983]` |
| ALT J | the right column's split flips to side by side |
| ALT SHIFT 2 | desk 2 is created; Files lands on it at `[12,39][2526,983]`, desk 1 closes the gap, one transition with Shell's lateral slide (`DeskSwitchTransitionHandler ... direction=RIGHT`) |
| ALT 1 / ALT 2 | slide between the desks, each with its own layout |
| ALT C | the focused window closes, the rest re-tile |
| ALT E | a new Files window opens tiled on the active desk |
| META CTRL `[`, META `[` | routed: `workspace e-1`, `movewindow l` |
| Settings dragged by its caption to the left edge | swaps with its left neighbour; no Shell tiling divider |
| ALT SHIFT 5 | desks 3, 4, 5 created; the window moves to 5; moved back with ALT SHIFT 2 it tiles next to Files on desk 2 |

Screenshots: `out/hypr-d2/` (`ws1-three.png`, `float.png`, `maximize.png`,
`ws2-moved.png`, `ws1-after-move.png`, `drag-snap-left.png`, `ws5.png`, `ws2-two.png`).
Host tests: 38 (`run-tests.sh`), with bind parsing, workspace arguments and `movefocus`
geometry.

Found on the way:

- **The host's gamepad reaches Waydroid.** An empty desk kept switching back to home a few
  seconds after it was shown: the wallpaper activity of the empty desk takes focus, and its
  back callback moves it to back, which deactivates the desk. The BACK came from the user's
  Xbox controller (Waydroid passes `/dev/input/event7` into the container; a gamepad's B is
  BACK), used for a game on another host workspace. For the test the node was removed inside
  the container (its own `/dev` tmpfs; the host's node is untouched; a new session brings it
  back). On the real PC, BACK on an empty desk going home is Shell's behaviour; Hyprland
  would stay on the empty workspace. D4's launcher, as home, can change that.
- `movefocus` first fell back to any window in the half-plane, which jumped diagonally;
  the fallback now only takes windows wholly beyond the edge.

Known limits:

- Binds are installed for user 0 (SystemUI's user); another user would need them added for
  that user on a user switch.
- Hyprland's `special` workspaces, `movetoworkspacesilent`, `swapnext`, `resizeactive`,
  `pseudo` and mouse binds (`bindm` move/resize) are not there yet.
- A window the user drags (not to an edge) or resizes still keeps its bounds until the next
  layout change (D1).

## Decoration and animation (D3)

Code: `PcSystemUI/src/com/android/systemui/wmshell/` (`HyprDecorations.kt`, `HyprAnimator.kt`,
`HyprMouse.kt`, `HyprStyleProps.kt`, wired into `HyprTileController`), in the engine
`Style.kt` (colours, gradients, `DecorationConfig`) and `Animation.kt` (`Bezier`,
`AnimationConfig`), and one small extension point in Shell
([tools/patches/aosp17-shell-decor-style.patch](../tools/patches/aosp17-shell-decor-style.patch)).

### Which decoration Shell runs, and the extension point

This release ships `enable_window_decoration_refactor` on, so desktop windows are decorated by
`DefaultWindowDecoration` (`WindowDecoration2`), not by `DesktopModeWindowDecoration`. Its
corner radius, SurfaceFlinger border (`BorderSettings`, a solid stroke) and shadows come from
fixed resources and are set on the task surface in every transition-driven relayout, and the
caption type is decided inside `getRelayoutParams()`. Replacing the view model would have
meant forking `WMShellModule` (D0) and copying a 2000-line decoration; setting our values from
outside fights Shell's relayouts. So D3 adds one extension point instead, `WindowDecorStyle`
(`libs/WindowManager/Shell/.../windowdecor/WindowDecorStyle.kt`, a static `instance`):

| Hook | Called from | Used for |
|---|---|---|
| `hidesCaption(taskInfo)` | `DefaultWindowDecoration.getRelayoutParams()` (freeform tasks) and its non-transition `relayout()` | caption type `NO_CAPTION` for tiled windows |
| `hidesAppHandle(taskInfo)` | `DefaultWindowDecoration.getRelayoutParams()` (fullscreen tasks outside a desk) | caption type `NO_CAPTION` instead of `APP_HANDLE`: HyprBar replaces the status bar the handle sits in, so the handle was never shown, yet its spy window covered the whole task and stole every press as a handle drag (the `fullscreen` dispatcher made any app untouchable) |
| `onRelayout(taskInfo, taskSurface, hasGlobalFocus, inSyncWithTransition, startT, finishT)` | `WindowDecoration2.relayout()`, right after Shell set the task surface's outline | corner radius, opacity, border layers, turning Shell's border off |
| `onClosed(taskId)` | `WindowDecoration2.close()` | releasing the border layers |

The patch is applied to the tree with
`git -C aosp/frameworks/base apply ../../tools/patches/aosp17-shell-decor-style.patch`.
Shell is a static library of the SystemUI APK, so the patch only rebuilds `PcSystemUI`
(`STEPS=PcSystemUI tools/aosp17-build.sh`); nothing in the system image changes. With no
`instance` set (AOSP's SystemUI), Shell behaves as before.

Found on the way: a freeform task's non-transition relayout (focus changes, task info changes)
builds its transaction with `applyStartTransactionOnDraw`, i.e. the caption's view applies it
when it next draws. A task with `NO_CAPTION` has no view, so the transaction was dropped: the
old window kept the active border after losing focus and a swapped window kept its old border
size. The patch applies the transaction at once when the style hides the caption.

### Decoration

`HyprDecorations` implements `WindowDecorStyle`:

- **Caption.** `caption = none` (default since 2026-11-23, user's request): no window has a
  caption, tiled or floating, as in Hyprland; windows are moved, resized and closed with the
  binds (`bindm` MOD + drag, `killactive`) and the window menu. `floating` (the default
  before) keeps Shell's header (app menu, minimize, maximize, close, drag) on floating
  windows only, so they can be closed and moved with the mouse alone; `all` keeps it
  everywhere. The caption follows `togglefloating`, since floating
  changes start a transition that relayouts the decoration.
- **Corners and opacity** are set on the task surface in Shell's own start and finish
  transactions after Shell's values, so they win and change in the same frame as Shell's
  geometry. A task leaving freeform gets radius 0 and alpha 1 back.
- **Border.** Four buffer layers per window, children of the task surface above the content
  and the caption (`HyprBorder#<task>.<i>`, no input): top and bottom strips as tall as the
  corner radius (they hold the rounded corners) and two side strips. Each strip is drawn in
  software with the gradient of the whole window and uploaded as a `HardwareBuffer`
  (`Transaction.setBuffer`), a few kilobytes instead of a window-sized buffer. The stroke runs
  inside the window, its outer edge on the task's rounded clip, so the corners match exactly.
  Buffers are cached per focus state until the size or configuration changes, so a focus
  change only swaps buffers. Hyprland draws the border outside the window; inside, it covers
  `border_size` pixels of the app's edge, which keeps it clipped and moving with the task
  surface in every Shell animation without a second surface to keep in step.
- **Gradient.** Hyprland's syntax (`rgba(33ccffee) rgba(00ff99ee) 45deg`, also `rgb()`,
  `0xAARRGGBB`, `#RRGGBB[AA]`), colours spread evenly, the angle evaluated exactly as
  Hyprland's border shader does (folded into 0-90 degrees, progress `y*sin + x*(1-sin)`);
  `Gradient.line()` turns that linear function into the two points of an Android
  `LinearGradient`, so the colours land where Hyprland puts them (unit-tested).
- **Shell's own outline.** Where Shell sets its border (floating windows with a caption, box
  shadows v2 on), a zero-width `BorderSettings` replaces it; its drop shadow stays unless
  `shadow = false`. Tiled windows have no caption, so Shell sets no outline on them at all.
- **Opacity.** Shell's animations end with alpha 1 in their finish transaction, which is
  applied after the decoration's; the controller sets every visible window's opacity again
  right after each transition finishes.

### Animations

`HyprAnimator` plays all animations on transition leashes with one `ValueAnimator` per
transition; every surface is a track with its own duration and curve, and the transition
finishes when the longest track ends. Curves are evaluated by `Bezier.value()` (cubic bezier,
Newton then bisection, overshoot allowed), so Lua (D5) and the unit tests see the same curves.
`HyprTileController` is the newest transition handler, so it is asked first:

| Transition | Who animates | Animation |
|---|---|---|
| Re-tiling it starts itself (`togglefloating`, `movewindow`, `togglesplit`, `fullscreen 1`, sync after Shell's minimize/close, mouse swap) | hyprtile (`startTransition(..., this)`) | `windowsMove`: position and size interpolated, the content (already at its new size) scaled to the current size, as Hyprland stretches it |
| Workspace switch (`workspace N`, `movetoworkspace N`) | hyprtile: the same `TRANSIT_DESKTOP_MODE_DESK_TO_DESK_SWITCH` with the same desk-activation WCT as Shell's `DeskSwitchTransitionHandler`, plus `SnapController`'s desk-switch callbacks | `workspacesIn`/`workspacesOut`: `slide` (100 % of the display), `slidevert`, `fade`, `slidefade[vert] N%` |
| A window opening or coming back (request from the core, on the active desk) | hyprtile, also when Shell's mixed handler has a pending launch for it (it is told `onTransitionConsumed`, which drops its state) | `windowsIn` + `fadeIn`: `popin N%` (grow from N % around the centre), `slide [edge]` or `fade`; neighbours `windowsMove` |
| A window closing or going to back by request (app finishing, `am force-stop`) | hyprtile | `windowsOut` + `fadeOut`, the reverse |
| Shell-started closes and minimizes (caption buttons, `killactive`, back on a desk's last activity), entering or leaving the desk, home, fullscreen | Shell, as before | Shell's; the re-tile after it is hyprtile's |

A transition is only taken when every change is a standard freeform task on a desk (or the desk
root moving to front): anything else (activities inside a task, wallpaper, display changes, the
first window of a desk, which also activates it) is left to Shell, with a log line saying why.
A closing task can already be gone from `DesktopRepository` when its transition is ready, so a
task whose parent is a desk root counts too. A window dragged with the mouse starts its
animation where it was dropped (`startOverride`), not at its old tile.

Defaults are Hyprland's example configuration: `windows 4.79 easeOutQuint`,
`windowsIn 4.1 easeOutQuint popin 87%`, `windowsOut 1.49 linear popin 87%`, `fadeIn 1.73` and
`fadeOut 1.46 almostLinear`, except workspaces: `2.5 easeOutQuint slide` (Hyprland's default
style, a quarter second) instead of the example's fade.

### Mouse binds

Without captions on tiled windows, Hyprland's `bindm` binds are the mouse way to manage them.
`HyprMouse` is a gesture monitor on the display: a press with the main modifier
(the Lua drag bind's, `$mainMod`) on a desktop window of the active desk pilfers the pointer (the app
gets a cancel) and:

- **left drag** moves the window: it follows the pointer on its surface; a tiled window dropped
  on another tiled window swaps with it (animated from where it was dropped), dropped elsewhere
  it slides back to its tile; a floating window lands where it is dropped;
- **right drag** resizes from the corner nearest to the press: a floating window (minimum
  200 px or the app's minimum), a tiled one by moving the split lines next to it
  (`HyprTile.resize`: dwindle moves the nearest split of that direction, master changes mfact;
  also Hyprland's `resizeactive`). The new bounds land in one animated transition when the
  button is up;
- **middle click** toggles floating (with `caption = floating`, a floating window gets its
  caption back, with close).

### Configuration

`DecorationConfig` and `AnimationConfig` are the objects D5's Lua will fill; until then
`HyprStyleProps` reads them from properties, re-read with the tiling properties after every
transition (a bad value is logged and its default kept):

| Property | Hyprland | Default |
|---|---|---|
| `persist.hypr.rounding` | `decoration:rounding` | 10 |
| `persist.hypr.border_size` | `general:border_size` | 2 |
| `persist.hypr.col.active_border` | `general:col.active_border` | `rgba(33ccffee) rgba(00ff99ee) 45deg` |
| `persist.hypr.col.inactive_border` | `general:col.inactive_border` | `rgba(595959aa)` |
| `persist.hypr.active_opacity`, `inactive_opacity` | `decoration:*_opacity` | 1.0, 1.0 |
| `persist.hypr.caption` | (none) | `none` (`floating`, `all`); `floating` until 2026-11-23 |
| `persist.hypr.shadow` | `decoration:shadow:enabled` | true (floating windows) |
| `persist.hypr.animations` | `animations:enabled` | true (false: Shell's animations) |
| `persist.hypr.bezier.1`..`.16` | `bezier = NAME, X0, Y0, X1, Y1` | Hyprland's example curves |
| `persist.hypr.animation.1`..`.32` | `animation = NAME, ONOFF, SPEED, CURVE[, STYLE]` | above |

Animation names follow Hyprland's tree (`global` > `windows` > `windowsIn`/`windowsOut`/
`windowsMove`, `fade` > `fadeIn`/`fadeOut`/`fadeSwitch`, `border`, `workspaces` >
`workspacesIn`/`workspacesOut`); a node not set takes its parent's settings, an empty style its
parent's style; speed is in deciseconds as in Hyprland.

### Checked on Waydroid (2026-11-21)

Waydroid is the test target (as for D1 and D2; Cuttlefish was not started): `PcSystemUI.apk`
through the overlay, the empty test data directory, 2538x1058 at density 180, the window
alone on host workspace 4. Mouse binds could not be driven with a modifier from outside
(`input` injects no meta state, and events written into Waydroid's `wl_pointer_events` pipe
move the pointer without producing drag moves), so they were checked with the test hook
`debug.hypr.bindm_test` (`move`, `resize`, `float`: every press acts so, no modifier) and
`input mouse swipe`; ALT plus a press was checked through the pipe (`ALT` + left press and
release on a window swapped it with the one under the release).

| Check | Result |
|---|---|
| Three to six apps tiled | no caption on tiled windows, rounded corners (10 px), 2 px border: focused window `rgba(33ccffee) -> rgba(00ff99ee) 45deg` (cyan at top left, green at bottom right), others grey; a floating window (Contacts' permission dialog task) keeps Shell's caption |
| Focus moves between windows | only the focused window has the gradient (after the patch's fix for caption-less relayouts) |
| Desk restored at boot | windows tiled where Shell put them get their caption removed by the controller's relayout (`caption of task N out of date`) |
| A new app opens (Contacts, Calendar) | `animating request: OPEN, MOVE`: popin from 87 % with fade-in, the neighbours move in the same transition |
| A window closes by request (`am force-stop` of Clock) | `CLOSE, MOVE, MOVE`: shrinks to 87 % and fades in ~150 ms while the neighbours grow |
| `togglefloating` twice, `togglesplit`, swaps | `animating change: MOVE, ...`: the window grows from its tile to the centred float rect and back, bezier `easeOutQuint` |
| `workspace 2` / `workspace 1` | own desk-switch transition, the desks slide by the full display width in 250 ms, both directions |
| MOD + left drag (Calendar onto microG) | they swap; the animation starts where the window was dropped |
| MOD + right drag on a tiled window (Files' right edge, +300 px) | the split moves, all six windows re-tile in one animated transition |
| MOD + right drag on a floating window, MOD + middle click | floating resize lands animated; middle click puts the floating window back into the layout |
| `persist.hypr.rounding 20`, `border_size 4`, `col.active_border` three colours `90deg`, `inactive_opacity 0.85` | applied at the next transition: red-yellow-blue top to bottom on the focused window, unfocused windows translucent |
| SurfaceFlinger timestats over 8 s of re-tiling and desk switches (`dumpsys SurfaceFlinger --timestats`) | 516 frames composited, 0 missed, 0 janky timeline frames at 150 Hz; SurfaceFlinger's frame duration under 2 ms |

Screenshots and recordings: `out/hypr-d3/` (`open3.png`, `corner-*.png`, `t5.png`,
`config1.png`, `resize3.png`, `anim3.mp4`, `close.mp4`, `resize3.mp4`; contact sheets
`s3-open.png`, `s3-float.png`, `s3-ws1.png`, `s3-ws2.png`, `s6-close.png`).

Found and fixed on the way: Shell's mixed handler holds a pending launch for desktop opens
(the open was Shell's animation until hyprtile took it and called `onTransitionConsumed`);
a closing task is gone from the repository before its transition is ready; Shell relaunched
an app into the desk it last lived on, not the active one, and the sync now re-tiles a task
found on another desk than hyprtile thought; bounds applied with `applyTransaction` outside a
transition reach WindowManager but not the task surfaces, so mouse resizes land in one
transition when the button is up.

Known limits:

- Resizing with the mouse is not live: the window (and its neighbours) change when the button
  is up, animated. Live resizing needs Shell's drag-resize path (`setDragResizing` and the
  decoration setting position and crop while resizing).
- Shell-started closes and minimizes (caption buttons, `killactive`, back on the last activity)
  keep Shell's own animation; only the re-tile after them is hyprtile's. Taking them means
  replacing `DesktopMixedTransitionHandler`'s close and minimize paths.
- The border is drawn inside the window (Hyprland draws it outside) and does not animate its
  colour or angle (`border`, `borderangle`).
- The first window of a desk (which also activates the desk) keeps Shell's animation.
- The configuration is read again after transitions, not when a property changes; D5 pushes it
  through `IHyprShell`.
- Cuttlefish at 2560x1080/160 was not run for D3: Waydroid replaced it as the test target, and
  the shell code is the same APK.


## `HyprLauncher` (D4)

Code: `aosp-device/hypr/HyprLauncher/` (Kotlin, `android_app`, `system_ext`, privileged,
platform key, `privapp_whitelist_com.android.hyprlauncher`), `aosp-device/hypr/hyprshell-aidl/`
(`IHyprShell`, `IHyprShellListener`), `PcSystemUI/.../wmshell/HyprShell.kt` (the Shell side),
`aosp-device/hypr/rro/` (`hypr_overlay_frameworks_base_core`) and, in the engine, `Fuzzy.kt`.
Still no `frameworks/base` change.

### Home and recents provider

| Piece | How |
|---|---|
| HOME | `HomeActivity` (HOME filter at priority 1, above Settings' `FallbackHome`): the wallpaper, an empty Hyprland workspace, with a one-line key hint. Back does nothing, HOME again closes the launcher and the overview |
| Recents provider | `config_recentsComponentName` = `com.android.hyprlauncher/.RecentsActivity` in the RRO. SystemUI only uses the package (it binds the package's `QUICKSTEP_SERVICE`); WindowManager gives the package's uid the `recents` permissions and lets it provide insets. The class does not exist on purpose: naming `HomeActivity` would make WindowManager type home as recents, and the overview is a window, not an activity |
| `LauncherService` | the `QUICKSTEP_SERVICE` (permission `STATUS_BAR_SERVICE`, like Quickstep's `TouchInteractionService`), an `ILauncherProxy.Stub`. Of the 29 calls it implements `onInitialize`, `onOverviewToggle`/`Shown`/`Hidden`, `onSystemUiStateChanged` (keyguard) and `onUnbind`; the rest are navigation bar, taskbar and assistant callbacks that a desktop without them never needs. The AIDL is a copy of SystemUI's (`src/com/android/systemui/shared/recents/`), not `SystemUISharedLib`, which would pull most of SystemUI's shared code into the launcher |
| Direct boot | the service is `directBootAware`, as Quickstep's is: `LauncherProxyService` resolves the service once, when SystemUI starts, and with a lock credential that is before the user is unlocked; a non-aware service was never bound (`mIsEnabled=false`). Its preferences live in device-protected storage; the app list reloads at `USER_UNLOCKED` |
| Key gestures | in AOSP 17 Quickstep, not `PhoneWindowManager`, handles Alt+Tab (`KEY_GESTURE_TYPE_RECENT_APPS_SWITCHER`, "gesture 54 is not supported" without it), META+Tab (`RECENT_APPS`) and the all-apps key (`ALL_APPS`); HyprLauncher registers them (`MANAGE_KEY_GESTURES`, `signature\|recents`) |

### `IHyprShell`

`PcSystemUI`'s `HyprShell` registers an `IHyprShell.Stub` with `ShellController.addExternalInterface()`
under its descriptor, so `LauncherProxyService` puts it into the Bundle of
`ILauncherProxy.onInitialize()` next to `IDesktopMode`, `IRecentTasks` and Shell's other
interfaces (the launcher logs the keys it got). Calls check `MANAGE_ACTIVITY_TASKS`, as Shell's
own interfaces do, which the recents provider holds; no permission of our own.

| Call | What |
|---|---|
| `dispatch(name, arg)` | `HyprTileController.dispatch`, plus `focuswindow <task id>` (new: switches to the window's workspace and brings it to front, minimized or not, through `DesktopTasksController.moveTaskToFront`) |
| `setReserved(display, top, bottom)` | the bar's strip (waybar's exclusive zone). Shell's `DisplayLayout.getStableBoundsForDesktopMode()` counts only the navigation bar and the status bar's resource height, not insets other windows provide, so hyprtile takes the larger of Shell's top and the bar's |
| `setConfig(Bundle)` | string values under the `persist.hypr.*` names (`layout`, `gaps_in`, `gaps_out`, `reserved_*`, `float_packages`) over the properties; D5's Lua fills it, and the decoration and animation settings join it then |
| `getState(display)`, listener `onStateChanged` | workspaces (count, active), focused task, and per window its task id, workspace, package, title (`TaskDescription` label), bounds, floating and minimized flags. Pushed 50 ms after every layout sync and every task-info change (titles change without a transition) |
| listener `onEvent` | Hyprland's socket events derived from consecutive states: `workspace>>N`, `activewindow>>package,title`, `openwindow>>id,package`, `closewindow>>id` (for D5's `hl.on`) |
| listener `onDispatch` | the `launcher` and `overview` (`hyprexpo:expo`) dispatchers, which the launcher runs |

New default binds (hyprtile `Binds.kt`): `$mod D` and `$mod SPACE` → `launcher`, `$mod GRAVE`
→ `overview`.

### The bar

A `TYPE_STATUS_BAR_ADDITIONAL` window across the top, 30 dp (33 px on Waydroid's density 180):

- **Apps** button (the launcher), **workspaces** 1..N (N = the desks that exist; the active one
  filled, occupied ones bright, empty ones dim; click switches, the mouse wheel over the bar
  steps `e±1` as in waybar), the **focused window's title** (task label, else the app's name),
  **running apps** (one icon per window, all workspaces; dimmed when not on the active one or
  minimized; click focuses it, switching workspace), **notifications** and **quick settings**
  (`StatusBarManager.expandNotificationsPanel()` / `expandSettingsPanel()`), the **clock**.
- **Window type.** Launcher3's taskbar uses `TYPE_NAVIGATION_BAR_PANEL`, but that layer (25) is
  above the notification shade and the keyguard (17); `STATUS_BAR_ADDITIONAL` (16) is above apps
  and the launcher's panels (system dialogs, 6) and below the shade, where a status bar belongs.
  The keyguard is see-through, so the bar hides while it shows (`onSystemUiStateChanged`,
  keyguard showing and not occluded).
- **Insets.** It provides `statusBars` and `tappableElement` insets of its height (the recents
  provider may), so an app that takes the whole screen lays out below it and an immersive one
  hides it; and it tells hyprtile through `setReserved` (above). Tiles start at
  33 + `gaps_out`.

### The status bar of SystemUI: hidden

Decided: SystemUI's status bar has no height (`status_bar_height_default`, `_portrait`,
`_landscape` = 0 in the RRO). The bar has what a desktop needs from it (clock, notification and
quick settings entries); a second strip above or below it would cost space and duplicate the
clock. Its window and insets are empty; the shade, quick settings, heads-up notifications and the
keyguard still work (they are the notification shade window, opened from the bar). Not kept:
SystemUI's status icons (battery, network, the notification icons); the notification entry and
quick settings show them. A tray with icons is D5 material (bar modules in Lua).

### App launcher

rofi-like: a centred box (system dialog window, dim behind), search field, list of apps
(`queryIntentActivities` MAIN/LAUNCHER, reloaded on package changes). Fuzzy matching is
hyprtile's `fuzzyScore`/`fuzzyFilter` (characters in order, bonuses for consecutive matches, word
starts and the first letter, small penalties for gaps; unit-tested). Keyboard driven: type,
Up/Down or Tab, Page Up/Down, Enter starts, Esc closes; a click starts, a click outside or losing
focus closes. The app starts on the default display; desktop mode puts it on the active
workspace and hyprtile tiles it. Bound to `$mod D`, `$mod SPACE`, the bar's Apps button and the
all-apps key.

### Overview

A full-screen panel below the bar: the active workspace's windows as cards of their own in a
grid that uses the whole screen, the other workspaces in a strip on top (see "Overview grid"
below; until 2026-11-30 it was hyprexpo's grid of display-shaped workspace cells with the
windows at their real places). Windows are drawn from their task snapshots
(`TaskSnapshotManager.takeTaskSnapshot` for visible windows, the cached one for others, the app
icon when there is none; `READ_FRAME_BUFFER` comes with the recents role). Click a window: focus
it (switching workspace); click a workspace in the strip: that workspace; 1-9 switch;
arrows/Tab move the selection, Enter focuses it, Esc or `` ` `` closes. Bound to `$mod GRAVE`, META+Tab and the
recents key (`onOverviewToggle`). Alt+Tab opens it on the next window (the active workspace's
windows front to back, then the others), Tab steps on, releasing Alt focuses the selection.

### HOME on fresh and existing userdata

- **Fresh userdata:** the role controller picks the only HOME activity besides `FallbackHome`;
  no chooser.
- **Existing userdata** (Smart Dock the HOME role holder, set by H4's setup script): the build
  no longer has Smart Dock or Launcher3, Android drops them at the first boot (new
  fingerprint), and the role controller gives the role to HyprLauncher. `HomeRole.kt` is the
  safety net: once per user, if the holder is empty, Smart Dock, Launcher3 or not installed, it
  takes the role (`MANAGE_ROLE_HOLDERS`, platform key) and starts HOME; a launcher the user chose
  later is kept.
- Smart Dock's other first-boot grants (notification listener, overlay and usage app ops,
  `WRITE_SECURE_SETTINGS`, its accessibility service in `enabled_accessibility_services`) stay
  in such a userdata, pointing at a package that is gone; harmless.

### What left the product

`HyprLauncher` overrides `Launcher3`, `Launcher3QuickStep` (and the Go variants), `hypr.mk`
filters `SmartDock` out of `PRODUCT_PACKAGES`, and `desktop.mk` no longer installs
`smartdock-setup.sh` and `init.desktop.rc` (kept in `aosp-device/desktop/` for the record). The
Launcher3 patches (`aosp17-launcher3-recents-only.patch`, `aosp17-launcher3-taskbar-npe.patch`)
stay in `tools/patches/`, superseded: they only matter for a build that ships Launcher3.
`config_showNavigationBar=false` (I2) and `config_disableLockscreenByDefault` (H4) stay.
`tools/fetch-apps.sh smartdock` still downloads it; it is not installed. Checked on the built
images (`system_ext.img`, `product.img`, `vendor.img`, extracted with `fsck.erofs`):
`HyprLauncher.apk` and its permissions file on system_ext, the RRO on vendor, no Launcher3,
`SmartDock`, `smartdock-setup.sh` or `init.desktop.rc`.

### Checked on Waydroid (2026-11-21)

Waydroid is the test target (the user, 2026-11-21; Cuttlefish was not started). Through the
overlay as for D1-D3: `system_ext/priv-app/{PcSystemUI,HyprLauncher}`,
`system_ext/etc/permissions/com.android.hyprlauncher.xml`,
`vendor/overlay/hypr_overlay_frameworks_base_core.apk`, and overlayfs whiteouts (`mknod c 0 0`)
for `system_ext/priv-app/Launcher3QuickStep` and `product/app/SmartDock` (with `SystemUI`'s from
D1). 2538x1058 at density 180.

| Check | Result |
|---|---|
| D1-D3 test data (existing) | HOME role `com.android.hyprlauncher`, `HomeActivity` resumed, Smart Dock and Launcher3 not installed, the RRO enabled |
| Empty test data (fresh) | the same, no chooser; `query-activities ... HOME` lists only `HomeActivity` and `FallbackHome` |
| The user's data (existing, Smart Dock the holder in `roles.xml`, a lock credential) | after the boot the holder is `com.android.hyprlauncher`; the user is `RUNNING_LOCKED`, so `FallbackHome` until the user unlocks (not done: the credential is the user's); SystemUI is connected to the launcher already (direct boot) and the bar hides under the keyguard |
| SystemUI → launcher | `LauncherProxyService isConnected=true`; `onInitialize` carries `IHyprShell` with Shell's 11 interfaces; `bar reserves top=33` in hyprtile |
| Bar | workspaces, title, running apps, clock; SystemUI's status bar strip gone; clicks switch workspaces (`dispatch workspace 1`) and focus windows; the bell and the gear open the shade and quick settings |
| Launcher | ALT+D and ALT+SPACE open it with focus (`mCurrentFocus=HyprLauncher`), `sett` → Settings first, Enter opens apps that tile below the bar (`[12,45]` top-left) |
| Overview | ALT+` shows workspaces 1-3 with snapshots; a click on a window of another workspace switches there and focuses it (`dispatch focuswindow 41`); Esc closes |
| Alt+Tab | switches between the two most recent windows (`dispatch focuswindow 47`); the recents key toggles the overview |
| Crashes | none from SystemUI or HyprLauncher (the user's data has a DeskClock database downgrade crash from LineageOS 20, unrelated) |

Screenshots: `out/hypr-d4/` (`home.png`, `launcher.png`, `tiled3.png`, `overview.png`,
`shade.png`, `qs.png`, `fresh-tiled.png`, `fresh-overview.png`, `real-keyguard.png`).

Found on the way: the service has to be direct boot aware (above); Launcher3's window type puts
the bar over the keyguard; Alt+Tab is the recents provider's key gesture in this release.

Known limits:

- The overview is static while open (snapshots load once; window moves update the layout
  through the listener). No drag of windows between workspaces in it yet (Hyprexpo has it).
- The bar's tray is two entries, not status icons; battery, network and notification icons are
  in the shade.
- The bar and panels are on the default display only.
- `onEvent` events come from state differences, so two changes inside 50 ms merge.
- Not checked: unlocking the user's own data (their credential), and Cuttlefish at
  2560x1080/160.

## Lua configuration (D5)

Reference with every option and an example: docs/hypr-lua.md. Code:
`aosp-device/hypr/hyprlua/` (engine, `hl` API, translation, tests), `HyprLauncher/.../LuaConfig.kt`
and `Notifier.kt`, and the shell side in `PcSystemUI` (`HyprTileController`, `HyprStyleProps`,
`HyprKeybinds`, `HyprMouse`).

### Decisions

- **Engine: `external/lua` (Lua 5.4.1) with our own JNI binding** (`libhyprlua_jni`, built
  from `:liblua-sources` plus `jni/hyprlua_jni.c`, about 350 lines). Tried and dropped:
  LuaJava and LuaJ are not in the tree (a download, and LuaJ is Lua 5.2 in pure Java with no
  instruction hook); the tree's Lua is what CarService's ScriptExecutor sandboxes the same
  way. The binding opens only base, coroutine, table, string, math and utf8, keeps
  `os.time/date/clock` as `hl.time/date/clock`, drops `dofile`, `loadfile`, `string.dump`,
  compiles text only, caps memory (32 MB allocator) and instructions (a count hook: 20 M for
  init.lua, 2 M per hook call, plus a 2 s deadline; once spent it raises on every instruction,
  so `pcall` cannot swallow it). Strings cross JNI as UTF-8 byte arrays: `NewStringUTF`
  aborts under CheckJNI on bytes a Lua string may hold.
- **API: Hyprland 0.57's own Lua API**, not the names sketched earlier: the host runs
  Hyprland 0.57.2 with a Lua configuration (`hl.config({ general = { ... } })`, `hl.curve`,
  `hl.animation({ leaf = ... })`, `hl.bind("SUPER + Q", hl.dsp.window.close())`,
  `hl.window_rule({ match = { class = ... } })`, `hl.on("window.open", fn)`, generated stubs in
  `/usr/share/hypr/stubs/hl.meta.lua`). Implementing a subset of it means a Hyprland
  configuration loads here with warnings for what Android lacks; Hyprland's option names (407,
  from the stubs) are accepted with a warning, others are errors. This shell's own settings sit
  under `shell.*` (`main_mod`, `default_binds`, `terminal`, `caption`, `tiling`); the bar is
  `hl.bar`/`hl.bar_module`. The old socket event names (`openwindow`, ...) and the sketch's
  `hl.bezier`, `hl.animation(name, opts)` and `require("hypr")` work too.
- **`init.lua` at `/sdcard/Documents/hypr/`** (shared storage, any editor, `adb push`, MTP),
  the default copied on first run; `require` reads files next to it (no `..`, no absolute
  paths). The launcher grants itself all-files access (`MANAGE_EXTERNAL_STORAGE` app op, set
  with `MANAGE_APP_OPS_MODES`, platform key). The last good configuration is kept in
  device-protected storage and sent before the user is unlocked.
- **Reload**: FileObserver on the directory and its sub-directories, and a 3 s
  modification-time poll for writes that bypass FUSE; 300 ms debounce. An error keeps the last
  good state (the old Lua state keeps running its hooks and bar modules) and shows Hyprland's
  red error strip under the bar until a save loads; hook errors and `hl.notify` are
  notifications at the top left (`Notifier`, a no-input window).
- **Wire format**: `IHyprShell.setConfig` keeps D4's Bundle (strings under the
  `persist.hypr.*` names) and gains string arrays (`bezier`, `animation`, `binds`,
  `windowrule`, `workspace`, `gesture`); a Lua configuration is complete (defaults filled), so
  stale properties from D1-D3 never leak in. `binds` is the whole list: the default binds are
  computed in the launcher, so `hl.unbind` and replacing a default work; the shell reinstalls
  its custom key gestures when the list changes. A Lua function bind is dispatcher `lua <id>`,
  which the shell sends back to the launcher (`onDispatch`), so Lua never runs in SystemUI.
- **New in the shell**: window rules (float/tile through `shouldFloat`, workspace once for a
  window opened since the last sync, per-window opacity through `HyprDecorations`), workspace
  rules (per-workspace layout and gaps in `HyprTile.workspaceRules`, by desk), dispatchers
  `movetoworkspacesilent` (a raw WCT plus `DesktopRepository.addTaskToDesk`: Shell records desk
  moves in its own transition handlers only) and `resizeactive`, the mouse binds' modifier
  (`mouse_mod`), and dwindle/master options that were properties only.
- Workspace names and `on_created_empty` are handled in the launcher (bar, events); gestures
  are checked and carried for D6.

### Checked on Waydroid (2026-11-21)

Test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`), APKs through the overlay as in D4;
init.lua edited live with `cat file | sudo waydroid shell -- sh -c 'cat > /sdcard/...'`.
Host tests: 24 hyprlua tests with real Lua (`run-tests.sh` and Soong's `hyprlua-tests`), 62
hyprtile tests.

| Check | Result |
|---|---|
| First start | default init.lua written to `/sdcard/Documents/hypr/`, `init.lua loaded: 35 binds, 0 warnings`, tiling as before |
| Live edit: `gaps_in 15`, `gaps_out 40`, `border_size 6`, red-yellow 90deg gradient, blue inactive, `rounding 0`, `inactive_opacity 0.8` | applied about 0.3 s after the write, no restart: windows re-tiled with the new gaps in one animated change, borders and corners redrawn |
| New binds | `ALT+B` (a Lua function: `hl.notify` with `#hl.get_windows()`) shows "Lua bind: 4 windows"; `ALT+G` switches to workspace 2, firing the `workspace.active` hook |
| Animation | `workspaces` 8 ds with a custom `slowpoke` curve and `slidevert`: mid-switch screenshot shows the old desk sliding up |
| Bar | Lua module with a 1 s timer (`lua 14:40:16` ticking), workspace 2 named `web` by a workspace rule |
| Broken file (`gaps_in = "wide"` on line 122, then a syntax error) | red strip `init.lua:122: general.gaps_in: expected a whole number, got 'wide'` / `init.lua:2: unexpected symbol near <eof>`; the old configuration and its Lua module keep working |
| Fixed file with `require("extra")` (master, `mfact 0.6`, gaps 8, window rules) | loads, strip gone; editing `extra.lua` alone reloads too |
| Window rules | Clock (`float = true`) opens floating with its caption; Calendar (`workspace = "3"`) is moved to a new workspace 3 |
| `resizeactive 200 0`, `movetoworkspacesilent 2` | master column 200 px wider; Settings moves to workspace 2 while workspace 1 stays and re-tiles without a hole |

Screenshots: `out/hypr-d5/shots/`.

Found on the way: right after unlock MediaProvider has no `external_primary` volume yet (writes
fail with EPERM), so the first load retries every 2 s; PackageManager keeps a system app's
native ABI from its last scan while the fingerprint stays the same, so an APK that newly embeds
the library gets none (`primaryCpuAbi=null`) on an existing userdata: `LuaState` falls back to
`System.load("<apk>!/lib/<abi>/libhyprlua_jni.so")`; `waydroid shell` makes a file given as
its stdin root-owned, like its stdout (pipe it).

Known limits:

- Events come from the shell's 50 ms state pushes; two changes in that time give one event.
- A window rule's workspace applies once, after the window opened (it opens on the current
  workspace and moves; with an app that keeps relaunching an activity, as Calendar does with
  microG's sign-in, focus can come back to the old workspace).
- `ALT+S` minimized the focused window on Waydroid before our bind ran (not from this code;
  avoid it for binds until found).
- Spring curves, submaps, special workspaces, groups, layer rules and plugin APIs are not
  supported; their calls warn or fail with a clear message (docs/hypr-lua.md).

## Touch gestures (D6)

Code: `PcSystemUI/.../wmshell/HyprTouch.kt` (the gesture monitor), `HyprWindowMenu.kt` (the
window menu), touch helpers in `HyprTileController` (`windowAt`, `frameAt`, `touchHold`,
`touchDrop`, `dispatchOn`), the recognizer and gesture names in the engine (`Touch.kt`, plain
Kotlin, unit-tested), gesture binds in `hyprlua` (`ConfigBuilder`, `prelude.lua`), and a test
injector (`aosp-device/hypr/tools/touchinject/`). Still no `frameworks/base` change.

### Decisions

- **In the shell, not an accessibility service.** `HyprTouch` is a second gesture monitor on
  the display next to `HyprMouse`'s (`InputManager.monitorGestureInput`): it sees every touch
  in parallel with the window under the finger and only takes one (`pilferPointers`, the app
  gets `ACTION_CANCEL`) once it has recognized a gesture that has a bind. Taps, scrolls,
  flings, long-presses and pinches inside apps are untouched: the gestures are one finger
  from a screen edge, a held finger on a window's frame, three or more fingers, or a pinch
  off the windows.
- **Gestures are binds.** A gesture is a bind with no modifiers and the key
  `GESTURE:<NAME>` (Lua `hl.bind("gesture:edge_bottom", ...)`), so it travels in the
  existing `binds` list of `IHyprShell.setConfig`, takes any dispatcher or Lua function and is
  removed with `hl.unbind`. `HyprKeybinds` skips them; Hyprland's `hl.gesture` lines (touchpad
  gestures there) are turned into the same binds. Without a Lua configuration the defaults
  apply. Reference: docs/hypr-lua.md, "Touch gestures".
- **Edges as on phones** (the user, 2026-11-25; D6 first had HarmonyOS PC mode's layout, the
  bottom edge for the launcher and the side edges for workspaces): bottom edge → overview
  (since 2026-11-30 a quick flick there opens the launcher, below),
  left/right edge → back, top edge → notifications, its right third → quick settings
  (HarmonyOS opens its control centre from the top right). Workspaces moved to three fingers
  sideways (left: next, right: previous, as Hyprland's swipe), the launcher to three fingers
  up. Dispatchers added for them: `notifications`, `quicksettings`
  (`StatusBarManager.expandNotificationsPanel` / `expandSettingsPanel`, SystemUI holds
  `EXPAND_STATUS_BAR`) and `back` (a BACK key injected as SystemUI's navigation bar does).
  Several windows share the screen, so a back from a side edge goes to the window at that edge
  (the nearest within 48 dp of the swipe's start): it is focused first when it is not, and the
  key follows 250 ms later. Overview also with a pinch in on the wallpaper or the bar; a tap
  on a window in the overview focuses it (the overview's click handler, unchanged).
- **Double tap on the desktop locks** (the user, 2026-11-29): `gesture:double_tap`, by default
  `lock screen_off` (the keyguard now, then `PowerManager.goToSleep` with the power key's
  reason). The wallpaper's own window recognizes it, not the gesture monitor: Shell's
  `DesktopWallpaperActivity` behind an active desk (in SystemUI's process; `HyprTouch` adds a
  touch listener through an `ActivityLifecycleCallbacks`) and HyprLauncher's HOME where no desk
  is active. Those windows get a touch only where no app window, bar or panel covers the
  wallpaper (the gaps between tiles included), so a double tap in an app (or a fullscreen
  game) never locks. The same action is PcSystemUI's Lock screen quick
  settings tile (`HyprLockTile`, spec `lock`, in the default tile list). A device that keeps its data
  keeps its tile list: add the tile in the QS editor or with `cmd statusbar set-tiles ...,lock,...`
  (SystemUI overwrites a plain `settings put secure sysui_qs_tiles`). On gts7l the screen off
  suspends Android and drops USB (docs/gts7l.md), so adb is gone until the power key wakes it.
- **The mouse does the same.** The left button pressed without a modifier on the screen's
  outermost 4 dp (where the pointer stops at the edge; a finger's 20 dp would take presses
  inside the outer windows) and dragged inward runs the same edge gestures through the same
  recognizer and binds: drag up from the bottom edge for the overview, inward from a side edge
  for back, down from the top for the shade. A press anywhere else is the app's; a mouse
  button bind with no modifier on the left button would take the press first.
- **System gesture exclusion respected.** `HyprTouch` registers an
  `ISystemGestureExclusionListener` (as SystemUI's back gesture does): an edge swipe never
  starts in the region WindowManager grants the apps (limited to 200 dp per side edge), and
  no gesture at all starts in the unrestricted region (an app's own swipe area). HyprLauncher's
  overview and app launcher declare themselves excluded, so a long-press in the overview does
  not pick up the window drawn under it. Edge zones are measured from the display's edges; the
  bar's strip at the top is a window like any other (a swipe from the top edge over it opens
  the shade; the bar gets a cancel). On the lock screen only the top edge acts.
- **Window frame long-press.** HarmonyOS moves a window by long-pressing its title bar. Tiled
  windows here have no caption, so the "frame" is 14 dp inside a window's edges, the gap next
  to it, and on floating windows Shell's 40 dp caption. A tiled window's top is its app's
  (toolbars), so only its border counts there. A still finger there for 350 ms
  (`persist.hypr.touch_hold`, below the 400 ms of apps' own long-press, so the app gets a
  cancel before it acts) picks the window up: it follows the finger on its surface (the D3
  mouse-drag path) and on release swaps with the tiled window under the finger, slides back to
  its tile, or (floating) lands there; a floating window dropped on the left or right screen
  edge joins the layout on that side (`onSnap`, as Shell's drag-to-snap does since D2). Released
  without moving, it opens the window menu.
- **Window menu.** A small no-focus system window (`TYPE_SYSTEM_DIALOG`) at the finger: Float
  or Tile, Maximize (tiled; `fullscreen 1`), Fullscreen (Shell's fullscreen), Workspace 1..N+1
  (`movetoworkspacesilent`: the window goes, the view stays), Close. Entries run on that window,
  not the focused one (`dispatchOn`; close goes through Shell's `closeTask`, fullscreen through
  `moveToFullscreen`). A touch outside closes it.
- **Discrete swipes.** A workspace swipe switches once it is recognized, with the D3 slide;
  the workspace does not follow the finger (that would need a desk-switch transition driven by
  the finger, which Shell's desk switch handler cannot do).
- **A floating window's caption stays Shell's.** Shell's caption takes a press on it for its
  own drag (and pilfers the pointer), so a long-press there moves the window with Shell's drag
  instead of opening the menu; dropped on the left or right screen edge it joins the layout
  through the D2 snap routing. The menu of a floating window opens from its border.

### Checked on Waydroid (2026-11-21)

Test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`), APKs through the overlay as in D4,
2538x1058 at density 180, five windows on workspace 1 (Files, Contacts, Settings, a second
Files, Clock) and Calendar with microG's sign-in on workspace 2. The host has no touchscreen, so
touches were injected: one finger with `input touchscreen swipe/tap`, several fingers and
holds with `touchinject.dex` (`aosp-device/hypr/tools/touchinject/`, `build.sh`; `CLASSPATH=/data/local/tmp/touchinject.dex
app_process / TouchInject swipe|pinch|hold|tap ...`, `InputManagerGlobal.injectInputEvent` as
shell, touchscreen source, finger tool type).

| Check | Result |
|---|---|
| Swipe up from the bottom edge | `gesture EDGE_BOTTOM -> launcher`, the launcher has focus |
| From the right edge / the left edge | workspace 1 → 2 → 3 with the slide; from the left edge on workspace 1 the dispatcher refuses (no workspace 0), nothing happens |
| From the top edge / its right third | the notification shade / quick settings open |
| Pinch on workspace 2's windows (Calendar, microG) | nothing: the pinch is the app's |
| Pinch in on empty workspace 3 | the overview opens; a tap on Contacts in it focuses it (`focuswindow 18`, back to workspace 1) |
| Three fingers up over app windows | the overview |
| Long-press in the overview where a window's frame lies under it | nothing picked up (the overview's exclusion rect); the press is the overview's click |
| Long-press in the gap between Files and Contacts, release | the window menu for Files at the finger; Float floats it (centred, with Shell's caption) |
| Long-press on the floating Files' caption, drag to the left screen edge | Shell's caption drag; dropped on the edge, Files joins the layout on the left |
| Long-press on Contacts' bottom border, drag onto Settings | they swap, animated from the drop point |
| Menu → Workspace 2 on Contacts | `movetoworkspacesilent 2`: Contacts goes to workspace 2, workspace 1 re-tiles, the view stays |
| Menu → Close on Clock | Clock closes (Shell's `closeTask`), the layout closes the hole |
| Scroll in Settings, tap Battery, long-press an item, a fast swipe starting on a window's border | the list scrolls, Battery opens, the item's own long-click, the app gets the swipe; `HyprTouch` logs nothing for any of them |
| init.lua `hl.bind("gesture:edge_bottom", hl.dsp.overview())`, `hl.bind("gesture:swipe_4_down", function() hl.notify(...) end)` | loaded at once (43 binds); the bottom edge opens the overview, four fingers down show the Lua notification |
| `shell = { touch = false }` | the bottom edge swipe does nothing; restoring the file brings the gestures back |
| Crashes | none (`logcat -b crash` empty) |

Checked again on 2026-11-25 for the phone layout of the edges (test data, three windows:
Settings, Files, Settings' Display page as a task of its own; `TouchInject mousedrag` presses
the left button, which `input mouse swipe` does not):

| Check | Result |
|---|---|
| Files focused, swipe in from the right edge over the Display window | `EDGE_RIGHT -> back`: Display is focused first, then gets the BACK (`Task root back pressed taskId=13`: a task's root activity is not finished by back, as with the BACK key) |
| Settings on its Display page, Files focused, swipe in from the left edge | Settings is focused and goes back to its main page |
| Swipe up from the bottom edge / three fingers up / three fingers left, then right | the overview / the app launcher / workspace `e+1`, then `e-1` |
| Mouse: left button from x = 1 dragged 300 px right, Settings on a sub-page | `EDGE_LEFT -> back`, Settings back on its main page |
| Mouse: from the bottom row up / from the top row down | the overview / the notification shade |
| Mouse: drags starting 20 px from the left edge and in the middle of a window | the app's (a scroll and a click in Settings); `HyprTouch` logs nothing |

Screenshots: `out/hypr-d6/` (`edge-topright.png`, `pinch-overview.png`, `menu.png`,
`menu-float.png`, `menu-label.png`, `drag-snap.png`, `drag-swap.png`, `scroll-compare.png`, `lua-notify.png`).
Host tests: 70 hyprtile (8 new in `TouchTest`), 25 hyprlua.

Known limits:

- Not checked with a real touchscreen (the host has none); injected events have the same
  source and tool type as a touchscreen's. On the PC, a touchscreen is a desktop-mode extra.
- Workspace swipes are discrete (above); no live resize by touch (D3's mouse resize lands on
  release too, and it has no touch trigger).
- The menu is plain text entries (no icons), on the default display only; `HyprTouch` watches
  the default display only.
- An app's gesture exclusion region is the one WindowManager reports for the whole display:
  a window above an app that set exclusion rects subtracts its own area, so it works for
  stacked windows, but the region updates asynchronously (a gesture right after a window
  moved can see the old region).

### Android-style bottom swipe and swipe-to-close

The user (2026-11-30) asked for the bottom edge to behave as on Android phones: the overview
from a swipe up, and a swipe up on an app in it to close the app.

- **The bottom edge decides late, as Android's gesture navigation.** `TouchRecognizer` arms a
  swipe from the bottom edge once the finger went 72 dp up (`HyprTouch` pilfers the pointers
  then, so the app gets its cancel at the same point as before) and decides on the rest:
  - the finger holds still (within the 12 dp slop) for 180 ms: `EDGE_BOTTOM` at once, before
    the release (Android's swipe-and-hold for recents);
  - the release, moving up faster than 1000 dp/s over the last 100 ms: `EDGE_BOTTOM_FLICK`
    (Android's flick home), candidates `EDGE_BOTTOM_FLICK`, then `EDGE_BOTTOM`;
  - the release, slower: `EDGE_BOTTOM` (a long or slow swipe);
  - the finger dragged back within 36 dp of the edge: nothing (Android cancels too).
- **Decided: the flick opens the app launcher, the hold the overview.** `EDGE_BOTTOM` keeps
  the overview (Android's recents; existing configurations binding `gesture:edge_bottom` keep
  their meaning) and the new `EDGE_BOTTOM_FLICK` defaults to `launcher`: Android's flick goes
  home, and on this desktop the home screen with the apps is the launcher, while minimizing
  every window would throw away the tiling. A configuration that unbinds
  `gesture:edge_bottom_flick` gets `edge_bottom` for every bottom swipe. The launcher also
  stays on three fingers up and the bar's Apps button.
- **Not followed by the finger.** Android's recents grow out of the app under the finger; here
  the overview is HyprLauncher's window in another process and opens when the gesture is
  decided (as the D6 workspace swipes are discrete). The pause is short enough that it opens
  while the finger is still moving out.
- **The mouse** gets the same decision: a drag from the bottom row that stops or ends slowly
  opens the overview, a fast one the launcher.
- **Swipe-to-close in the overview.** Each window's card has a touch listener (`CardSwipe` in
  `Overview.kt`): an upward drag past the touch slop that is more vertical than sideways
  takes the touch from the card's click (the press is cancelled) and moves the card with the
  finger above the other cells, fading; a drag down moves it a quarter of the way, against a
  resistance. Let go above half the card's height (at least 48 dp) or moving up faster than
  four times the fling velocity, the card flies off the top and the window closes; else it
  snaps back. A tap stays the click (focus the window), a mouse drag works the same. The close
  is a new `closewindow` dispatcher (Hyprland's, `closewindow taskid:N`) in
  `HyprTileController`: `killactive` on that window (`dispatchOn`), so Shell's `closeTask`
  removes the task as the window menu's Close does, and `IHyprShell.dispatch` carries it
  (the shell's state update then rebuilds the overview without it). Lua:
  `hl.dsp.window.close({ window = w })`.
- **Checked** by the user (2026-11-30): the bottom swipe and swipe-to-close behave as asked.
  Host tests: hyprtile 181 (`TouchTest.bottomEdgeFlickPauseOrSlowRelease` new), hyprlua 65.
  `touchinject` got `swipehold X Y X2 Y2 MS HOLD` (drag, hold still, lift) for this gesture.

### Overview grid

The user (2026-11-30) found the overview opened by the bottom swipe hard to read: the windows
of the workspace covered each other, and the space went unused. The old overview drew each
workspace as one display-shaped cell with its windows at their real places, so a floating
window hid the tiles under it and minimized ones sat in a shelf over them; with several
workspaces each cell got a fraction of the screen, and the dark panel let the desktop show
through. Now (`Overview.kt`, layout math in hyprtile `Overview.kt`):

- **Every window gets a card, none over another.** The active workspace's windows (and the
  shown special workspace's) are packed in justified rows, as GNOME's and Hyprland's overviews
  do: the windows split in order into consecutive rows, a row's cards share one height and keep
  their window's shape (width/height clamped to 0.4-3), a row fills the width at most, and of
  all row counts the one with the largest total thumbnail area wins (`overviewGrid`). Rows are
  balanced by an exact linear partition (smallest largest row width), and when the rows are
  too tall, the tallest are cut to one common height, so a short last row never gets larger
  than the full ones and the result matches or beats every plain rows x columns grid.
- **The whole screen.** The grid fills the window below the bar minus a 16 dp margin, 16 dp
  between cards. On 2538x1058 one window fills the height, two sit side by side, five take
  two rows; the thumbnails cover 45-75 % of the screen (unit-tested bounds).
- **Labels in the card's own space.** Each card is a 32 dp strip with the app icon and
  "App · title" (or "App (minimized)") on top of the snapshot, inside the card's box, never
  over another card. Minimized windows are ordinary cards, dimmed, after the others.
- **Order follows the desktop.** Cards are sorted by window centre, left to right then top to
  bottom, so the grid looks like the desktop it came from. The selection order (Tab, arrows,
  Alt+Tab) stays front to back.
- **Other workspaces in a strip on top**, a fifth of the height (`overviewAreas`), only when
  there are any: each a small display-shaped cell with its name and its windows packed by the
  same function (no labels). A click on a window there focuses it, on the cell switches to
  the workspace; a swipe up closes the window as in the grid. An empty active workspace shows
  "No windows on workspace N".
- **Background.** Nearly opaque (`#F011111B`), or 80 % with a 32 dp blur behind when the
  device supports cross-window blur, so the desktop does not compete with the cards.
- Unchanged: tap = focus, swipe a card up = close (snaps back below half its height), the
  gesture exclusion rect over the whole panel, the keys.

Unit tests (`OverviewTest`): 1, 2, 3, 5, 8 and 12 windows of mixed shapes on 2538x1058 below
the bar and on the turned display: inside the area, a gap apart, row by row in order, shape
kept, a minimum screen share, at least as large as the best plain grid for equal windows,
clamped odd shapes, and the strip split.

Checked on Waydroid (test data, 2026-11-30): six windows on workspace 1 (Settings, Calendar,
microG and Clock tiled, Calculator floating over them, Contacts floating) became six cards in
two rows, none covered; with Contacts and Clock moved to workspaces 2 and 3 the strip shows
both on top and the four remaining cards take one row; a swipe up on the Calculator card
closed it and the three others grew; a tap on Settings focused it, a tap on the strip's
workspace 3 switched there. Screenshots `out/hypr-overview/` (`before-6.png`, `after-6.png`,
`after-strip.png`, `after-swipe-close.png`).

## Waydroid and wrap-up (D7)

### The full image on Waydroid

D1-D6 tried new APKs through Waydroid's overlay (`/var/lib/waydroid/overlay`). D7 built the
whole product once more (`tools/aosp17-build.sh`, image steps up to `super.img`, build
`eng.builder.20261121.2248`), packed it for Waydroid (`tools/waydroid/aosp17-pack.sh`, which
now creates `out/waydroid-aosp17/` itself) and copied `system.img` and `vendor.img` into
`/var/lib/waydroid/images-aosp17/` (`aosp17-switch.sh install` does the same plus the switch
from LineageOS 20; Waydroid already ran this image, so a copy was enough). The overlay's D1-D6
test entries (`PcSystemUI`, `HyprLauncher`, the hypr RRO, the permissions file and the
whiteouts for `SystemUI`, `Launcher3QuickStep` and `SmartDock`) and a hand-built
`pc_overlay_frameworks_base_core.apk` from 2026-11-19 that shadowed the image's newer one were
moved to `/var/lib/waydroid/overlay-phase-d-tests.20261121-2228/`, so the image's own copies
run. Left in the overlay: the pieces `aosp17-switch.sh` puts there (`vendor/waydroid.prop`, the
LXC mount points) and `vendor/lib64/hw/vulkan.nvidia.so` (identical to the image's).

### End-to-end check (2026-11-21)

The user's data (backed up first, `~/.local/share/waydroid-backup/aosp17-<date>`): the
new fingerprint booted, PackageManager upgraded the system apps, the HOME role is
`com.android.hyprlauncher`, `PcSystemUI` is SystemUI, the hypr RRO is enabled, SystemUI
connected to the launcher (`onInitialize` with `IHyprShell` and Shell's 12 other interfaces),
and the bar hides under the keyguard. The user stays `RUNNING_LOCKED`: the lock credential is
the user's own, so everything behind the lock screen was checked on the test data
(`XDG_DATA_HOME=~/.local/share/waydroid-test`, unlocked) with the same image, plus the Play
Store from the user's Google extras (`data/vendor/pc-extras` copied over). Keys were sent with
`input keycombination` inside Android, touches with `input touchscreen`; helpers in
`out/hypr-d7/` (`k.sh`, `sc.sh`, `tasks.sh`, `soak.sh`), screenshots there too.

| Check | Result |
|---|---|
| HOME | HyprLauncher's empty workspace with the bar (Apps, workspaces, clock, notification and quick settings entries) |
| Launcher (`ALT + D`, type, Enter) | Settings, Play Store and Chromium open tiled, one after another, neighbours re-tile in the same transition; Landroid (the Easter Egg's space game, the one game on the test data) from `am start` (not a launcher entry) |
| Tiling | six windows in dwindle (`tiled5.png`), `ALT` arrows move focus, `ALT SHIFT` arrow swaps, `ALT V` floats and back, `ALT J` flips a split, `ALT F` maximizes and back |
| Workspaces | `ALT SHIFT 3` moves the focused window (Play Store) to workspace 3 and follows it; `ALT 1`..`9` each slide to that desk (desks 4-9 created on demand); the bar marks active, occupied and empty ones |
| Overview (`ALT + grave`) | nine cells, workspace 1 with five snapshots, 2 with Calendar and microG, 3 with the Play Store (`overview.png`) |
| Lua hot reload | an edited init.lua (`gaps_in 10`, `gaps_out 30`, `border_size 5`, red-yellow 90deg border, `rounding 20`) loaded in about 0.3 s and every window re-tiled and redrawn (`lua-edit.png`); the original file restored the same way |
| Touch | bottom edge → launcher, right/left edge → workspace e+1/e-1, top edge → notification shade |
| Apps in tiles | Settings navigates (Network & internet) in its tile; Landroid runs its autopilot (input and rendering in a tile); Chromium draws its first-run screen at tile and maximized sizes (not completed: it asks to accept Google's terms, left to the user); the Play Store opens and tiles but stays blank on the test data, which has no Google account (its GMS calls time out) |
| ~10 minutes of use (`soak.sh 600`: 15 rounds of focus, move, float, split, maximize, open, move to workspace 4, close, overview, launcher, edge swipes, workspace switches) | crash buffer empty, `SystemUI` and `HyprLauncher` kept their pids, no `E` lines from any `Hypr*` tag |
| `SUPER` as `main_mod` | five default binds collide with AOSP's META shortcuts and are skipped; the documented replacement binds work (`META + 2`, `+ comma`, `+ W`); docs/hypr-lua.md, "Waydroid and the host's SUPER key" |
| The final image on the user's data | as at the top of this section; then `waydroid session stop`, `waydroid-container` inactive and disabled |

Fixed in D7:

- **An empty strip under every tile.** Shell's `DisplayLayout.getStableBoundsForDesktopMode()`
  keeps `taskbar_frame_height` (56 dp, 63 px at Waydroid's density 180) free at the bottom
  whenever it differs from the navigation bar's height, and this product has neither. The hypr
  RRO sets `taskbar_frame_height` to 0: tiles now end at `gaps_out` above the bottom edge
  (`[12,45][1264,1046]` instead of `...983]`), and Shell's own placement of floating windows
  gains the space too. Nothing else in the tree reads it but an accessibility panel's
  position.
- `aosp17-pack.sh` failed on a checkout without `out/waydroid-aosp17/`.

Found, not caused by the shell:

- **The host's game pad reaches Android** (already seen in D2). Waydroid passes the user's
  Xbox controller (`/dev/input/event7`, `js0`) into the container and brings it back when the
  pad reconnects; with the user playing on another host workspace during the check, its B
  button sent BACK to the focused Android window, which closed windows and backed out of
  desks in the middle of the soak test. Removing the nodes inside the container stops it until
  the pad reconnects. D5's "`ALT + S` minimizes the focused window" did not happen again
  without the pad: it was the pad, not a key gesture.
  Since then switchable on the host side: the pad stays in by default (the user plays Android
  games with it), and `tools/waydroid/container-guard.sh gamepads off` keeps host pads out
  while playing on the host (docs/waydroid-aosp17.md, "Host game pads").
- `com.android.phone` and `com.android.nfc` restart every few seconds with "failed to complete
  startup" ANRs: the telephony stack waits for a radio HAL that the container does not have
  (`RIL.getRadioServiceProxy` → `waitForDeclaredService`). It predates Phase D on this image
  (Cuttlefish without a modem shows the same) and does not touch the shell.
  Since fixed for Waydroid: the radio and NFC APEXes are off in the container
  (`ro.boot.vendor.apex.com.google.cf.{rild,nfc} = none`, docs/waydroid-aosp17.md, Status
  2026-11-21).
- The user's data has DeskClock crashing on a database from LineageOS 20 (a downgrade), as in D4.

### Keybinds next to the host's Hyprland

`main_mod` stays ALT (D2's decision holds): the host's Hyprland binds SUPER for itself, and of
the ALT combinations it binds only `ALT + TAB`, `ALT + F2`/`F3`/`F11`/`F12` and
`CTRL + ALT + P` (`hyprctl binds`), none of them a default bind here. So in the Waydroid
window every default bind reaches Android except Android's own `ALT + TAB` switcher, which
stays the host's (`ALT + grave` opens the overview instead). Users who want SUPER set
`main_mod = "SUPER"` and add a pass-through submap to the host's configuration: an empty
submap entered while the Waydroid window is focused, with an example and the SUPER keys AOSP
keeps in docs/hypr-lua.md, "Waydroid and the host's SUPER key". The repository does not edit
`~/.config/hypr`. Not checked: keys typed on the host's physical keyboard into the Waydroid
window during D7 (the user was in a full-screen game on the host, and keys sent to an
unfocused window through Hyprland's `sendshortcut` did not reach Android); the path is the
one D2-D6 used, and the injected keys go through the same InputManager key gestures.

### Emoji key: ALT + . (2026-11-23)

LatinIME toggles its emoji palette when a lone left ALT is released, and its symbols layout on
a lone right ALT (`keyboard_switcher_emoji`, `keyboard_switcher_symbols_shifted`, read by
`EmojiAltPhysicalKeyDetector`). With ALT as `main_mod` that fired after every bind typed in a
text field: InputManager takes the bind's key as a key gesture, so LatinIME sees only ALT go
down and up. The `hypr_overlay_latinime` RRO (`aosp-device/hypr/rro-latinime`, static, on
vendor) moves the emoji palette to `ALT + .` (either ALT; no default bind uses PERIOD) and
leaves the symbols array empty. LatinIME matches the key code and the whole meta state, lock
keys included, so each ALT + PERIOD pair is listed with Num Lock and Caps Lock on and off. It
fires on the release of `.` with ALT still held. LatinIME's setting "Emoji for physical
keyboard" (Advanced, on by default) still turns it off; the overlay changes its English
summary to name `ALT + .` and its Vietnamese one (other languages keep LatinIME's "Physical Alt key" text).

### The USB stick build

The same product builds for the stick: the D7 build's `super.img`, boot images and vbmeta
came out of the same run, and `tools/mkusb-aosp17.sh --userdata 64 out/aosp17-usb-d7.img`
made an 8.7 GiB stick image whose `android/build.txt` names build `eng.builder.20261121.2248`
(patch level 2026-06-05, unchanged). The stick itself was not touched; the image is ready for
`tools/update-usb-aosp17.sh` (docs/usb-boot-aosp17.md, §10).

## Window history (E3)

Phase E3 (PLAN.md, "Phase E"): a focus history and Hyprland's ways of switching windows,
emulated after Hyprland 0.57.2's own code (`src/config/shared/actions/ConfigActions.cpp`,
`src/desktop/history/*HistoryTracker.cpp`, `src/desktop/state/WindowQuery.cpp`).

### The histories

- **Windows** (`hyprtile`'s `FocusHistory`, kept by `HyprFocus` in PcSystemUI): one list per
  display, most recently focused first, across all workspaces of the display. `HyprFocus`
  listens to Shell's `FocusTransitionObserver` (`setLocalFocusTransitionListener`): a standard
  task focused on its display goes to the front. After every settled transition (the
  controller's sync) closed tasks drop out, a task now on another display moves to that
  display's list (first if it was first) and tasks that opened without the focus join at the
  end, as Hyprland's `openEarly` track does. Moving a window to another workspace keeps its
  place. Hyprland keeps one global list; per display is the brief's choice and the same on one
  display.
- **Workspaces** (`WorkspaceHistory`): Hyprland 0.57's single most-recently-used list of
  (display, workspace number), updated at every sync with each display's active workspace.
  `previous` is the entry after the current one, so going there and back toggles between the
  two last workspaces; `previous_per_monitor` the next one on the same display. In 0.57
  `binds.allow_workspace_cycles` only decides whether a workspace already in front is tracked
  again, which changes nothing in a most-recently-used list; it is accepted and has the same
  (no) effect here.
- **Urgent windows.** Hyprland marks a window urgent when it asks for activation while
  unfocused (xdg-activation). Android has no such request, so here a window is urgent when its
  app posts an alerting notification (importance default or higher, not ongoing, not a group
  summary) while the window is not focused: `HyprFocus` registers a system notification
  listener in SystemUI's process (`NotificationListenerService.registerAsSystemService`, as
  SystemUI's own listener) and marks the app's most recently focused window. It stops being
  urgent when it gets the focus or the notification goes.

### Dispatchers

| Hyprland (wire name) | Lua | What |
|---|---|---|
| `focuscurrentorlast` | `hl.dsp.focus({ last = true })` | the window focused before the current one; with nothing focused (the desktop), the most recent one |
| `focusurgentorlast` | `hl.dsp.focus({ urgent_or_last = true })` | the most recently urgent window, else as above |
| `cyclenext [prev] [tiled] [floating] [hist] [visible]` | `hl.dsp.window.cycle_next({ next = false, tiled, floating, hist, visible })` | the next window of the focused one's workspace in opening order (task ids grow with each new task, as Hyprland's window list); `hist` walks the focus history instead (oldest to newest, as Hyprland), `visible` takes every display's active workspace; minimized windows are skipped; with nothing focused, the first window |
| `cycleprev ...` | `hl.dsp.raw("cycleprev", ...)` | `cyclenext prev` (a name from Hyprland's layout messages, kept as a shorthand) |
| `swapnext [prev]` | `hl.dsp.window.swap({ next = true })`, `({ prev = true })` | the focused tiled window swaps with the next tiled one in opening order and keeps the focus; pressed again it goes on from the window it swapped with (Hyprland's `m_lastCycledWindow`), so it walks through the layout |
| `swapwindow <selector>` | `hl.dsp.window.swap({ target = ... })` (also `with`, `other`) | swaps the focused tiled window with the selected one on the same workspace |
| `alterzorder top\|bottom[,<selector>]` | `hl.dsp.window.alter_zorder({ mode, window })` | top: the window comes to front (and, as any raised Android window, takes the focus); bottom: it goes below the other windows of its desk (`WindowContainerTransaction.reorder(token, false)`), the focus passes to the new top one |
| `focuswindow <selector>` | `hl.dsp.focus({ window = ... })` | the selected window: its workspace becomes active, it comes to front (a minimized one comes back) |
| `workspace previous`, `previous_per_monitor` | `hl.dsp.focus({ workspace = "previous" })` (also `"prev"`) | the previous workspace; also for `movetoworkspace[silent]` |

Window selectors (`hyprtile`'s `WindowSelector`): `class:`, `initialclass:` (the package),
`title:`, `initialtitle:` (the task's label; regular expressions searched like window rules,
`negative:` inverts), `pid:` (the app's process), `address:0x<hex task id>` (also
`address:taskid:N`, the `address` of `hl.get_windows()`), `stableid:`/`taskid:` and a bare
number (the task id), `activewindow`, `floating` and `tiled` (the first such window on the
active workspace). Windows of the active workspace come first, then by task id. `tag:` is an
error (no window tags). `hl.get_last_window()`, `hl.get_urgent_window()` and
`hl.get_last_workspace()` answer from the shell's state (`focusHistory`, `urgentTasks`,
`lastWorkspace` in `HyprTileController.state()`).

`binds.workspace_back_and_forth` (`true`/1, or 2 for the previous workspace on this display):
`workspace N` of the active workspace goes to the previous one. `HyprTileController.dispatch`
rewrites `previous`, `previous_per_monitor` and back-and-forth into a workspace number before
the workspace dispatchers run, so the workspace code (E2) sees plain numbers.

### ALT + Tab

`KeyGestureController` turns ALT + Tab (and ALT + SHIFT + Tab, which it cannot tell apart)
into `KEY_GESTURE_TYPE_RECENT_APPS_SWITCHER`: START when Tab goes down, COMPLETE when ALT is
released; META + Tab is `KEY_GESTURE_TYPE_RECENT_APPS`. It refuses custom gestures on these
keys (`CUSTOM_INPUT_GESTURE_RESULT_ERROR_RESERVED_GESTURE`), and with
`grant_manage_key_gestures_to_recents` on (this release) the recents provider handles them:
HyprLauncher (D4), whose overview had an Alt+Tab mode. E3 takes the keys over there, without a
framework change: HyprLauncher looks up the configuration's bind on `ALT + Tab` (else
`ALT + SHIFT + Tab`) and runs it on START; a bind on `SUPER + Tab` runs on RECENT_APPS. With no
such bind (`hl.unbind("ALT + Tab")`) the D4 behaviour comes back: the overview on the next
window, focused when ALT is released (META + Tab: the overview). `HyprKeybinds` leaves these
binds alone instead of logging InputManager's refusal. The new default bind is
`$mod + Tab` → `focuscurrentorlast`, as the host's `SUPER + TAB` (`focus({ last })`).

Holding ALT and pressing Tab again sends that Tab to the focused app: the gesture starts once
per ALT press (`mPendingHideRecentSwitcher`). E4's switcher, which keeps ALT held, will need a
focused window of its own for the following Tabs (the overview's Alt+Tab mode has one).

### For E4: the API

- PcSystemUI (`HyprTileController.focus`, a `HyprFocus`, Shell's main thread):
  `history(displayId)` (task ids, most recent first, closed tasks dropped), `urgent` (task
  ids, oldest first), `focus(taskId)` (its workspace, to front), `previousWorkspace(displayId)`,
  `dispatch(name, arg)` for the dispatchers above.
- IHyprShell `getState`/listener Bundle: `focusHistory` (int[]), `urgentTasks` (int[]),
  `lastWorkspace` (int); in HyprLauncher `ShellState.focusHistory`, `.urgent`,
  `.lastWorkspace`; in Lua `hl.get_last_window()`, `hl.get_urgent_window()`,
  `hl.get_last_workspace()`.
- ALT + Tab: `Desktop.registerKeyGestures()` in HyprLauncher (START runs the `ALT + Tab` bind,
  COMPLETE is ALT's release). A switcher dispatcher bound to `ALT + Tab` gets START there;
  hooking COMPLETE (commit on release) is E4's to add next to it.

### Checked on Waydroid (2026-11-22)

`PcSystemUI` and `HyprLauncher` through the overlay (docs/hypr-desktop.md, "Waydroid notes"),
on the test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`): the user's data stays
`RUNNING_LOCKED` after a restart until its owner unlocks it. Keys injected with
`input keycombination` (the host keeps `ALT + TAB`), the example binds plus test binds
(`out/hypr-e3/e3test.lua`), helpers in `out/hypr-e3/` (`k.sh`, `ft.sh`, `tb.sh`).

| Check | Result |
|---|---|
| `ALT + Tab` | HyprLauncher gets the recents gesture and runs `focuscurrentorlast`: Settings (113) and Files (109) swap focus on each press, across the layout |
| History | only app windows (desk roots and Shell's desktop wallpaper task are left out); closed tasks drop out |
| `cyclenext`, `prev`, `hist` | four windows on workspace 1: 109 → 111 → 113 → 105 → 109 in opening order, `prev` the other way, `hist` from the newest to the oldest |
| `swapnext`, `swapnext prev` | the focused window swaps with the next one and keeps the focus; pressed again it moves on (113's tile, then 105's), `prev` walks back |
| `focuswindow` | `class:settings` → Settings, `title:negative:Settings` → the first other window of the workspace |
| `alterzorder bottom` | a floating Files window goes under the tiles (a sliver shows at their edge), the focus passes to the top one |
| `workspace previous` | `ALT + 2`, `ALT + grave` (the example's `prev`) → 1, again → 2; `ALT + 2` on 2 → 1 (`workspace_back_and_forth`); `ALT + 3`, `ALT + grave` → 1 |
| Lua queries | `hl.get_last_window()` is the window focused before; `get_urgent_window()` nil without urgency |
| Urgency | the notification listener is registered (`dumpsys notification`: `HyprFocus.Urgency`, SYSTEM). Not checked end to end: no app on the test data posts an alerting notification on demand (`cmd notification` posts only as the shell, whose dialog closes when it loses the focus; the test data's Calendar crashed on a provider-made event). The first build crashed SystemUI on a posted notification (the listener used the Service's own `getMainExecutor()`, a null context); fixed |

## Zoom (E10)

Phase E10 (PLAN.md, "Phase E"): the host's zoom binds. The host zooms with Hyprland's
`cursor:zoom_factor` (its `set_zoom` helper in Lua: `hl.config({ cursor = { zoom_factor = z } })`);
Hyprland 0.57's Lua API has no zoom dispatcher, so this shell has both:

- **`hl.dsp.zoom({ delta = D })`, `hl.dsp.zoom({ factor = F })`** (ours): the wire dispatcher
  `zoom` with `+D`/`-D` (a change) or `F` (a factor; `1` and `reset` end the zoom), parsed by
  `hyprtile`'s `parseZoom` (`Zoom.kt`). The factor stays between 1 and 8 (Android's
  `MagnificationScaleProvider.MAX_SCALE`) and is rounded to hundredths, so 1.2 + 0.2 is 1.4.
- **`cursor.zoom_factor`** (Hyprland's own option, 1 or more): applied when it changes, so a
  host-style `set_zoom` in `init.lua` works too. The first configuration after SystemUI starts
  only zooms when it asks for more than 1.

The example binds (`docs/examples/hypr-binds.lua`, the host's `SUPER + SHIFT` with
`main_mod = ALT`):

| Bind | Dispatcher |
|---|---|
| `ALT + SHIFT + equal` | `zoom({ delta = 0.5 })` |
| `ALT + SHIFT + minus` | `zoom({ delta = -0.5 })` |
| `ALT + SHIFT + wheel down` | `zoom({ delta = 0.2 })` (as on the host: down zooms in) |
| `ALT + SHIFT + wheel up` | `zoom({ delta = -0.2 })` |
| `ALT + SHIFT + middle button` | `zoom({ factor = 1 })` |

### How the screen is zoomed

Android's full-screen magnification does the scaling (system_server's
`FullScreenMagnificationController`, a magnification spec on the display); what had to be
found is a way for the shell to set its scale and centre without the accessibility settings
and without the user turning a magnification shortcut on first. Tried and decided:

- `IAccessibilityManager` only has `enableMagnificationAndZoomIn` (one fixed step, no position)
  and the keyboard handler (`MagnificationKeyHandler`, META + ALT + `=`/`-`) acts only while
  magnification is already on: neither does a factor or follows the pointer.
- **An accessibility service with `canControlMagnification`** can call
  `MagnificationController.setMagnificationConfig(FULLSCREEN, scale, centre)`, and binding one
  is also what makes AccessibilityManagerService install the magnifier on the displays. Chosen.

`HyprZoomService` (PcSystemUI, `res/xml/hypr_zoom_service.xml`) is that service: only
`canControlMagnification` and `isAccessibilityTool`, no events, no gestures, no key filtering.
It runs in SystemUI's process, so `HyprZoom` calls it directly. `HyprZoom` turns it on by
adding it to the current user's `enabled_accessibility_services` (SystemUI holds
`WRITE_SECURE_SETTINGS`; the user's own services stay in the list) when the zoom goes above 1,
and takes it out again a second after the zoom is back at 1 (after the reset animation). With
no other service AccessibilityManagerService then turns accessibility off again
(`accessibility_enabled` 0), so apps see accessibility on only while the screen is zoomed. A
service entry left behind by a SystemUI crash is removed at the next start.

The zoom centres on the pointer the way Hyprland's does: the content under the pointer stays
under it. Android puts the magnification centre `c` in the middle of the screen, so content at
`q` shows at `(q - c) * scale + size / 2`; `zoomCentre` solves that for `q = pointer`:
`c = p - (p - size / 2) / scale` per axis (host tests check the invariant and that the view
stays on the screen). While zoomed, a gesture monitor (`hypr-zoom`, only while zoomed) follows
hover and drag events and recentres without animation; factor changes animate. Each zoom from 1
starts at `InputManager.getCursorPosition` when Android knows the pointer, else at the last
position seen, else the middle of the screen.

### Checked on Waydroid

On the test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`; the user's data is locked after a
restart), with the PcSystemUI APK in the overlay. Keys by `input keycombination`; hover, wheel
and button events with modifiers by a small `injectInputEvent` tool (`input` has neither hover
nor modifiers on mouse events), state from `dumpsys accessibility`:

| Check | Result |
|---|---|
| `ALT + SHIFT + equal` | service enabled silently (no dialog, no settings screen), connected 2 ms later; `MagnificationConfig[mode 1, scale 1.5]`; again → 2.0 |
| Follows the pointer | hover at (100, 100) → centre (879.3, 386.0), at (2400, 1000) → (1646, 686), exactly `zoomCentre`; the magnified view shows the top-left corner when the pointer is there |
| `ALT + SHIFT + minus` | 2.0 → 1.5 → 1.0: magnification off, the service out of `enabled_accessibility_services` a second later, `accessibility_enabled` back to 0 |
| Wheel, middle button | `ALT + SHIFT` + wheel down → 1.2, again → 1.4, wheel up → 1.2; middle button → 1.0 (HyprMouse's monitor sees the injected events; real wheel events with modifiers need E6's InputDispatcher patch in libinputflinger) |
| Rebuilt with rounding | wheel down twice → 1.4 (was 1.4000001), `ALT + SHIFT + equal` → 1.9, middle button → 1.0, `accessibility_enabled` 0 |

### Limits

- **Android's magnification indicators show while zoomed**: SystemUI's `MagnificationImpl` (in
  this process) draws an orange border round the screen and the floating magnification
  settings button (capabilities "full screen and window", the default), which Hyprland's zoom
  does not. Hiding them needs a PcSystemUI binding that replaces `MagnificationImpl` (Dagger,
  `AccessibilityModule`) or skips its border and button while `HyprZoom` is zoomed; not done.
- **Key repeat**: binds act on the key gesture's completion, so holding `ALT + SHIFT + equal`
  zooms one step; `{ repeating = true }` matters only for wheel binds (E6's
  `binds.scroll_event_delay`).
- The service is listed in Settings → Accessibility as "Hypr zoom"; turning it on there does
  nothing by itself. Only the current user is zoomed.
- Android's own pointer following (`magnificationCursorFollowingMode`) may also move the view
  on mouse moves. With injected hover events the centre was always `HyprZoom`'s; with the host's
  real pointer (the Waydroid window on another workspace than the user's) it was not checked.
  Under Waydroid `getCursorPosition` answered the middle of the screen (injected events do not
  move Android's pointer), so a zoom from 1 started there and moved with the next hover.

## System actions (E9)

The host's clipboard manager, translate, screenshot, lock and user-panel binds, as SystemUI
dispatchers. They need SystemUI's own interactors (user switcher, screen capture), which
Shell's Dagger graph cannot reach, so they live in `HyprSystemActions`, a `CoreStartable` of
`PcSysUIComponent` (`HyprSystemModule`); `HyprTileController.dispatch` hands the five names
to it, and they run on SystemUI's main thread. Lua: `hl.dsp.clipboard_history()`,
`.translate()`, `.screenshot({ mode = "area" | "full" })`, `.lock()`, `.user_switcher()`
(docs/hypr-lua.md); binds in docs/examples/hypr-binds.lua, "SYSTEM".

| Keys | Host | Dispatcher | What |
|---|---|---|---|
| `ALT + SHIFT + V` | `SUPER + SHIFT + V` (hyprwidget clipboard) | `clipboardhistory` | the clipboard history picker |
| `ALT + SHIFT + T` | `MOD3 + T` (hyprwidget translate) | `translate` | selection or clipboard to Google Translate |
| `ALT + SHIFT + S` | `SUPER + SHIFT + S` (screenshot `--area`) | `screenshot area` | SystemUI's region screenshot UI |
| `ALT + CTRL + SHIFT + S` | `SUPER + CTRL + SHIFT + S` (`--now`) | `screenshot full` | a full-screen screenshot |
| `ALT + SHIFT + Escape` | `SUPER + SHIFT + Escape` (hyprlock) | `lock` | the lock screen |
| `ALT + Escape` | `SUPER + Escape` (user panel) | `userswitcher` | SystemUI's user switcher dialog |

`ALT + CTRL + T` (the plan's example) is "move down" in the example binds (`t` is down), so
translate is on `ALT + SHIFT + T`; `SHIFT` + a letter is free there (SHIFT + arrows resize).
The screenshot keys follow the host's custom binds (`custom/bind.lua` swaps the two).

### Clipboard history

Android keeps one clip. `HyprClipboard` (PcSystemUI) listens to `ClipboardManager`'s
primary-clip changes and keeps the text of the last 25 clips in `hyprtile`'s `ClipHistory`
(host-tested): newest first, a clip copied again moves to the front. SystemUI may read the
clipboard in the background (`READ_CLIPBOARD_IN_BACKGROUND`) without Android's "pasted from
your clipboard" toast (`SUPPRESS_CLIPBOARD_ACCESS_NOTIFICATION`).

Privacy, decided:

- **Memory only.** Nothing goes to storage: a reboot or a SystemUI restart forgets the
  history. A history on disk would keep everything ever copied (one-time codes, addresses)
  past the moment it mattered, readable by anything that reads SystemUI's data.
- **Sensitive clips are never kept**: a clip whose description has
  `ClipDescription.EXTRA_IS_SENSITIVE` (password managers and password fields set it) is
  skipped, and `translate` does not send it either.
- **Text only**, at most 64 KiB per clip: images, URIs and intents are not resolved (resolving a
  content URI would read another app's data with SystemUI's rights).
- A user switch clears it; the history belongs to the user who copied.

The picker is a focused system window in the bar's colours at the top of the screen: type to
filter (every word, any order), Up/Down/Tab/Page keys choose, Enter or a click puts the entry
back on the clipboard and pastes it into the window that had the focus (CTRL + V injected 150
ms after the picker closes; SystemUI holds `INJECT_EVENTS`), SHIFT + Enter only copies, Delete
removes the entry, CTRL + Delete clears the history, Escape or a touch outside closes it.

### Quick translate

Google Translate (`com.google.android.apps.translate`) is the user's to install. `translate`
injects CTRL + C into the focused window, waits up to 400 ms for a new clip (the selection),
otherwise takes the clipboard's text, and starts the app with `ACTION_PROCESS_TEXT`
(read-only; the "Translate" entry of a text selection menu, Google's floating popup), else
`ACTION_TRANSLATE`, else `ACTION_SEND`, else its launcher activity when there is no text.
The popup's activity is dialog-styled, so it floats (hyprtile's float rules). With the app
missing a notification says so; tapping it opens the Play Store page when a store is there.
Side effect: the selection stays on the clipboard (and in the history), as a copy would.

### Screenshots

`screenshot area` calls `ScreenCaptureKeyboardShortcutInteractor.attemptPartialRegionScreenshot()`,
what AOSP's own partial-screenshot key gesture runs: the large-screen pre-capture UI (a
toolbar with region, window and full-screen modes, a movable region box, "Take screenshot of
selected area"), saved and previewed as any screenshot. AOSP enables that UI
(`config_enableLargeScreenScreencapture`) only in its `desktop` product resources
(`res-product/`), and Waydroid's 2538x1058 at density 180 is under sw600dp, so `PcSystemUI`
is now built with `aaptflags: ["--product", "desktop"]`: SystemUI's `product="desktop"`
resources (this config and wording such as "device" in place of "tablet"). Without the UI the
interactor falls back to a full-screen shot. `screenshot full` asks `ScreenshotHelper` for a
full-screen screenshot (`SCREENSHOT_KEY_OTHER`): the usual preview with Share and Edit.

### Lock and user switcher

`lock` is `IWindowManager.lockNow(null)`, what the power menu's Lock and AOSP's `META + L`
do: the keyguard shows at once and the screen stays on (hyprlock does not sleep either). With
no lock screen at all (Settings' "None"), Android has nothing to show, and nothing happens.
`userswitcher` is `UserSwitcherInteractor.showUserSwitcher(null)`, the shade's user switcher
dialog (QS footer's user icon): the users, Guest, Add user and Manage users; it works with
one user.

### Checked on Waydroid (2026-11-22)

`PcSystemUI` and `HyprLauncher` through the overlay, on the test data
(`XDG_DATA_HOME=~/.local/share/waydroid-test`), the example binds as binds.lua. Keys with
`input keycombination`, clips set with a small `IClipboard` helper run as shell
(`out/hypr-e9/cs.sh`, `clipset/`), helpers and screenshots in `out/hypr-e9/`.

| Check | Result |
|---|---|
| `ALT + SHIFT + V`, nothing copied | the picker, "Nothing copied yet" (`clip-empty.png`) |
| Four clips, one sensitive, one copied twice | three entries, newest first, no duplicate, the sensitive one absent, a multi-line clip on one line (`clip-list-crop.png`) |
| Typing `third` | one match (`clip-filter-crop.png`) |
| Down, Enter with Files' search field focused | the second entry pasted into the field (`paste1-crop.png`) |
| `ALT + SHIFT + T`, Translate missing | notification "Google Translate is not installed" |
| `ALT + SHIFT + T` with a stand-in app (`com.google.android.apps.translate` with a `PROCESS_TEXT` dialog activity, test data only, removed after) | text selected in Files' field reached it (`PROCESS_TEXT: third clip https://example.com xyz readonly=true`; " xyz" was only in the field, so the selection, not the old clip); its window floats (`translate-pop.png`). With the focus in a dialog without a selection, the clipboard's text went |
| `ALT + CTRL + SHIFT + S` | a screenshot saved, preview with Share and Edit (`full-after.png`) |
| `ALT + SHIFT + S` | before the `desktop` product: a full-screen shot (the fallback); after: the pre-capture UI with the region box (`area-ui.png`), "Take screenshot of selected area" saved a 1270x530 PNG |
| `ALT + Escape` | "Select user": Owner, Guest, Add user, Manage users, Done (`users.png`) |
| `ALT + SHIFT + Escape` | nothing with the test data's lock screen off; with a temporary PIN the keyguard showed at once, screen on (`locked.png`); unlocked with the PIN, the PIN cleared and the lock screen turned off again |

The user's data was not locked by a test: its lock credential is the user's own, and after
the Waydroid restarts of this step it sits at the lock screen (`RUNNING_LOCKED`) until the user
unlocks it. Its live binds.lua got the "SYSTEM" section of the example.

## Workspaces (E2)

Phase E2 (PLAN.md, "Phase E"): up to 1000 workspaces per display, made on demand and removed
when empty, as in Hyprland.

### Decisions

- **A workspace is a desk of its own.** Before E2, workspace N was the N-th of Shell's desks
  (multidesks, `DesktopRepository`), so the shell kept nine desks alive. Now `hyprtile`'s
  `WorkspaceMap` gives each desk a number: a desk made for workspace 7 is workspace 7, whatever
  its position. Desks the shell did not make (Shell's default desk, desks restored at boot)
  get the lowest free number. The map is kept per user and display in SharedPreferences
  `hypr_workspaces` (device-protected storage, key `u<user>d<display>`). Shell restores its
  desks under new ids when SystemUI restarts (and at boot), with the same tasks, so each task's
  workspace number is kept as well (key `u<user>d<display>t`): a restored desk takes the number
  most of its tasks had, else the lowest free one.
- **On demand.** Going to (or moving a window to) a workspace that has no desk creates one with
  `DesktopTasksController.createDesk` and runs the dispatcher when Shell reports the new desk
  id. One creation per display at a time; a second bind pressed meanwhile waits for it.
- **Removed when empty.** 400 ms after a settled transition the controller removes the desks
  that hold no task (minimized and background tasks count) and are not active, with
  `removeDesk(..., removeTasks = false)`. Nothing is removed until every desk switch has
  finished (`onTransitionFinished`, not the start of its animation) and no desk is being made:
  Shell's repository changes its active desk late in a switch, and removing a desk it still
  takes for the active one runs Shell's desktop exit, which sends the display home (seen on
  Waydroid before the wait: the new workspace was removed right after the switch). If every desk is empty, the lowest-numbered one stays. So the number of desks
  equals the number of occupied workspaces plus the active one, whatever the limit: 1000
  workspaces cost nothing until windows sit on them.
- **The limit** is `shell.workspaces` (Lua, default 10, 1..1000). It caps the numbers
  dispatchers and rules reach; the config check warns about binds and window rules past it.
  The hard limit, 1000, is `hyprtile`'s `MAX_WORKSPACES`.
- **Arguments** as Hyprland: `N`, `+N`/`-N` (and `r+N`/`r-N`) numeric from the current
  workspace, without wrapping (past 1 or the limit does nothing); `e+N`/`e-N` step through the
  workspaces that exist (occupied, plus the current one) in number order and wrap around.
- **Keys.** The default binds and `docs/examples/hypr-binds.lua` take `ALT + 1..9, 0`
  (0 is 10). The host's numpad binds (`ALT + KP_End..KP_Insert` = 11..20, `+ CTRL` move and
  follow, `+ SHIFT` move silently) work through the new keypad names (`KP_End` is Android's
  `NUMPAD_1`, ...; `KP_0..KP_9` with Num Lock on). The example file then has more than 128
  binds, so `HyprKeybinds` takes 256 (one key gesture slot each).
- **Bar and overview** show the active workspace and the occupied ones only (waybar's
  `hyprland/workspaces` default), in number order. The shell state carries `workspaceIds`,
  the existing workspaces' numbers; since empty desks go away, these are the occupied ones
  (minimized windows are not in the state's window list but keep their workspace). Lua's
  `hl.get_workspaces()` returns them. The overview
  keeps four columns and takes keys 1..9, 0.
- **Desk switch animation** slides by workspace number, so 3 → 12 slides the same way as
  3 → 4.
- **Workspace rules** (`hl.workspace_rule`) and window rules take 1..1000. Workspace rules are
  mapped onto desks again whenever the map changes, so a rule for a workspace that has no desk
  yet applies once it is made.
- **Performance.** A desk exists only for an occupied or active workspace, so a high limit costs
  nothing; the map is a hash map plus a sorted map, and the state lists only existing desks.

### Checked on Waydroid (2026-11-22)

Test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`), PcSystemUI and HyprLauncher from the
working tree in the overlay, the test binds.lua with the WORKSPACES section of
`docs/examples/hypr-binds.lua` (140 binds load, no warning about workspaces):

| Check | Result |
|---|---|
| `ALT + 0` | workspace 10 made on demand, bar `1 10` |
| `ALT + KP_Next`, then `ALT + KP_End` (keys injected as `NUMPAD_3`, `NUMPAD_1`) | 13, then 11; 13 removed once the switch finished, 11 stays active |
| `ALT + CTRL + KP_Insert` | the window moves to 20, the view follows |
| `ALT + SHIFT + KP_Prior` | the window moves to 19, the view stays; empty but active 1 stays |
| Bar | `1 2 15 19 20`: active plus occupied; 2 holds background tasks only |
| Leaving an empty workspace | removed (`removing empty workspace 10`) |
| Nine workspaces in a row (`KP_End..KP_Prior`) | each made and the empty ones removed after the last switch; occupied 15 and 18 kept; no errors |
| Wheel over the bar (`e+1`, `e-1`) | 2 → 4 → 5 (3 does not exist), then back to 4 |
| SystemUI killed | Shell restored the desks under new ids; the bar shows the same `1 2 4 5 12 17` |
| Going home with windows on other workspaces | no desk removed |
| Workspace rule on a workspace made later (`workspace = "15", gaps_out = 80, default_name = "e2rule"` added to init.lua, then Settings moved there with `CTRL + KP_Begin`) | the new desk gets the rule: the window sits 80 px from the edges, the bar names it `e2rule` |

The first try at that rule showed neither because init.lua was written through `/data/media`
with `waydroid shell`, which skips FUSE, so HyprLauncher kept reading the old file. Written
through `/storage/emulated/0/Documents/hypr/` it reloads at once.

Not checked: a reboot (the same restore path as a SystemUI restart, with the same task ids);
a second display.

## ALT + Tab switcher (E4)

Phase E4 (PLAN.md, "Phase E"): the host binds `ALT + TAB` to `cyclenext` plus `alterzorder
top` and `SUPER + TAB` to the last window. On the real PC no host compositor takes `ALT + TAB`,
so the shell owns it; with `main_mod = ALT` the two host binds land on one key.

### Decision: one key, the Hyprland way

Hyprland itself has no switcher: `ALT + TAB` there is a bind, and a switcher is an add-on
(hyprswitch and the like) that shows on the first press, steps on the following ones and
commits on the modifier's release (a `bindr` on `ALT_L`). E4 does the same on `ALT + Tab`, and makes the
first step of the walk exactly E3's bind, so nothing is lost by putting both on one key:

- **A quick tap** (`ALT` down, `Tab`, `ALT` up) focuses the window focused before:
  the switcher's first selection is the focus history's second entry, which is what
  `focuscurrentorlast` focuses (with nothing focused, the desktop in front, the most recent
  window). The strip shows only 120 ms after the first Tab, so a tap does not flash it.
- **Holding ALT** and pressing Tab again walks deeper into the focus history (most recently
  focused first; windows the history does not know yet follow in opening order, on every
  workspace of the display, minimized ones dimmed); `SHIFT + Tab` (also `grave`, left) goes
  back, right goes on, both wrapping. Releasing ALT focuses the selection (`focuswindow`: its
  workspace becomes active, it comes to front, a minimized one comes back); Esc or a click
  outside the strip closes without switching, a click on a window focuses it at once.
- `shell.alt_tab` (Lua, default `"switcher"`) chooses: `"cycle"` is the host's `ALT + TAB`
  (every Tab while ALT is held runs `cyclenext`; `SHIFT + Tab` `cyclenext prev`; focusing a
  window brings it to front here, which is the host's `alterzorder top`: sent right behind
  `cyclenext`, `alterzorder top` ran before the focus had moved and raised the window that had
  it, so it is left out); `"bind"` runs the configuration's bind on `ALT + Tab` on every Tab
  (`ALT + SHIFT + Tab`'s bind for SHIFT when there is one), E3's behaviour, and the overview
  when there is no such bind; `"overview"` is D4's overview on the next window; `"off"` leaves
  the key alone.

### How

- `KeyGestureController` sends `RECENT_APPS_SWITCHER` START when Tab goes down with ALT held
  and COMPLETE when ALT is released (it eats that release); a Tab pressed again while ALT is
  still down is no gesture (`mPendingHideRecentSwitcher`) and goes to the focused window. So
  `AltTabSwitcher` (HyprLauncher) adds a focusable `TYPE_SYSTEM_DIALOG` window at START and
  keeps it for the whole ALT press: the full-screen, transparent switcher window with the strip
  in the middle, or for `cycle`/`bind` a 1x1 untouchable one that only catches the Tabs. Its
  key handler steps on Tab; a key without ALT in its meta state (should the COMPLETE ever be
  lost) ends the press as a release would. A window losing the focus to something else (a
  dialog, a click elsewhere) closes the switcher without switching.
- The order and the selection are hyprtile's `AltTabSession` (host tests, `AltTabTest`): the
  history from `ShellState.focusHistory` (E3's `focusHistory` Bundle key), the open windows,
  the focused task. A window that opens or closes while the strip is up joins at the end or
  drops out; the order of the others is kept and the selection stays on its window.
- The strip uses the bar's colours (`hl.bar` `background`, `foreground`, `accent`): rounded
  panel with an accent border, each window its app icon (48 dp), its title (two lines) and its
  workspace number, the selected one on the bar's focus colour with an accent border, and the
  full title of the selection under the row. With many windows the items narrow to 72 dp and
  the row scrolls to keep the selection in view.
- `Desktop.registerKeyGestures` passes the gesture to `AltTabSwitcher.onGesture`; META + Tab
  (`RECENT_APPS`) stays as E3 left it. ConfigBuilder checks `shell.alt_tab` and sends it on the
  wire as `alt_tab` (`AltTabLuaTest`).
- Only keyboard keys count: Waydroid passes the host's game pads into the container, and a
  pad's D-pad and buttons (sources `GAMEPAD`/`JOYSTICK`) arrived while ALT was held; taken as
  keys without ALT they ended the press at once. D4's overview has the same weakness (a pad's
  button A clicks it shut); its `alt_tab = "overview"` check ran with the pad removed.
- Known limits: the first press cannot go backwards: `KeyGestureController` reports
  `ALT + SHIFT + Tab` as the same START with `META_ALT_ON` only, and HyprLauncher cannot read
  the keyboard's state; SHIFT works from the second Tab on. Binds on `ALT + <key>` still run
  while the switcher is up (InputManager matches them before any window sees the key): with the
  example binds `ALT + Escape` opens the user switcher instead of closing the strip. To leave
  without switching, step back to the first entry (the current window) and release ALT, or
  click outside the strip.

### Waydroid and the real PC

The host's Hyprland keeps `ALT + TAB`, so in the Waydroid window the key never reaches Android.
The switcher was tested with injected keys: `TouchInject keys` (new in E4,
`aosp-device/hypr/tools/touchinject`) holds modifiers across steps, e.g.
`keys +ALT_LEFT TAB @400 TAB +SHIFT_LEFT TAB -SHIFT_LEFT @300 -ALT_LEFT`, which `input
keycombination` cannot (it presses everything once). On the real PC (`aosp_pc_x86_64` on the
stick) no compositor sits in front of Android: the keyboard's ALT + Tab goes through the same
InputManager path and the switcher works natively.

### Checked on Waydroid (2026-11-22)

HyprLauncher through the overlay, on the test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`,
the user's data stays `RUNNING_LOCKED` after a restart), keys injected with `TouchInject keys`,
the mode switched with a test file required from init.lua (helpers in `out/hypr-e4/`).

| Check | Result |
|---|---|
| Tap `ALT + Tab` | Files (128) and Clock (129) swap focus on each tap, no strip shown (`focuscurrentorlast`'s result) |
| Hold, Tab Tab, release | the strip shows Clock, Files, Settings (icon, title, workspace number), Settings selected; release focuses Settings (126) |
| Across workspaces | Settings and Clock on 1, Contacts on 12: Tab Tab selects Contacts, release switches to workspace 12 |
| `SHIFT + Tab` while held | Tab Tab SHIFT+Tab ends on the second entry; Tab Tab Tab wraps back to the current window |
| Click | a click on an entry focuses it; a click outside the strip closes it without switching |
| `ALT + Escape` while held | the example's user-switcher bind runs (InputManager first), the strip commits on release (known limit) |
| Game pad | before the fix, the pad's D-pad noise closed the strip at once; with it ignored the strip stays |
| `alt_tab = "cycle"` | Settings and Clock on workspace 1: one, two, three Tabs end on Clock, Settings, Clock (`cyclenext` each time) |
| `alt_tab = "bind"` | every Tab while ALT is held runs the example's `ALT + Tab` bind (`focuscurrentorlast`) |
| `alt_tab = "overview"`, `"off"` | the overview on the next window, focused on release; nothing |

## Bar visibility (E7)

Phase E7 (PLAN.md, "Phase E"): hide, show, toggle and reload the bar, and an auto-hiding bar,
as waybar's `SIGUSR1`/`SIGUSR2` and its auto-hide patches.

### Decisions

- **Dispatchers.** `bar show|hide|toggle|reveal|reload` (Lua `hl.dsp.bar.show()`, ...). The
  launcher runs them (`IHyprShellListener.onDispatch`, as `launcher` and `lua`). There is no
  "build bar": a new configuration already rebuilds it.
- **Pinned and revealed.** `hyprtile`'s `BarVisibility` holds the state, plain Kotlin with host
  tests. show/hide/toggle *pin* or *unpin* the bar. A pinned bar shows and reserves its strip
  (the insets it provides and hyprtile's `setReserved` exclusive zone). An unpinned bar gives
  the strip back, so the work area grows and the tiles re-lay out.
- **Auto-hide.** `hl.bar({ autohide = true, autohide_delay = 500 })` (ms, 0..60000, default
  500) starts the bar unpinned. The bar window then stays as a 2 dp strip at the top edge.
  When the pointer reaches the strip the bar is *revealed*: it slides in over the windows,
  without reserving anything, so nothing re-lays out under the pointer (waybar's auto-hide
  does the same). It goes `autohide_delay` ms after the pointer leaves it. Pinning an
  auto-hiding bar (`ALT + B`) makes it reserve its strip until it is toggled again.
- **Touch.** A tap on the strip reveals the bar for 3 s (or `autohide_delay`, if that is
  longer); taps on the revealed bar keep it out. A swipe down from the top edge stays D6's
  `gesture:edge_top` (notifications): two gestures on one edge would fight, and the strip is
  only 2 dp. Users who want the swipe to reveal the bar bind
  `hl.bind("gesture:edge_top", hl.dsp.bar.reveal())`; `bar reveal` is the same reveal.
- **A new configuration** keeps the user's choice (a bar hidden with `ALT + B` stays hidden
  after a config reload) unless `autohide` changed: then the bar goes back to the configured
  state. **`bar reload`** re-creates the window, its views and its Lua modules (`hl.bar_module`
  timers and callbacks start again) from the configuration in force, without running init.lua
  again, and goes back to the configured state.
- **Animation.** The bar uses Hyprland's `layers`, `layersIn` and `layersOut` nodes and the
  configured beziers: by default it slides in with easeOutQuint in 400 ms (speed 4) and out
  linearly in 150 ms (speed 1.5). Style `fade` fades instead of sliding; `animations { enabled = false }`
  shows and hides at once.
- **Binds** as the host's waybar binds: `ALT + B` toggles, `ALT + SHIFT + B` reloads
  (`docs/examples/hypr-binds.lua`, the BAR section).

### Checked on Waydroid (2026-11-22)

Test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`), PcSystemUI and HyprLauncher from the
working tree in the overlay, the BAR section of `docs/examples/hypr-binds.lua` in binds.lua,
three tiled windows. Keys by `input keycombination`; hover by a throwaway `injectInputEvent`
tool (`app_process`, mouse `HOVER_MOVE`; the `wl_pointer_events` pipe moves Waydroid's cursor
but dispatches no hover to windows); window frames and task bounds from `dumpsys`.

| Check | Result |
|---|---|
| `ALT + B` | bar slides out, its window shrinks to 2 px and provides no insets; tiles go from top 45 to 12 (`bar reserves top=0`) |
| `ALT + B` again | bar back, tiles at 45 again |
| `ALT + B`, then `ALT + SHIFT + B` | `bar reloaded`: back in its configured (shown) state, strip reserved again |
| `autohide = true` saved | 2 px strip, tiles at 12 |
| Pointer to y = 1 | bar slides in over the windows; tiles stay at 12 (no re-layout) |
| Pointer on the bar's buttons | stays out |
| Pointer leaves | strip again 669 ms later (500 ms delay, 150 ms slide, polling) |
| Tap on the strip | bar out for 3 s (3189 ms until the strip) |
| Swipe down from the top edge | the notification shade (D6's `edge_top`), not the bar |
| `ALT + B` with auto-hide | pinned: tiles at 45, bar stays when the pointer leaves; again: strip, tiles at 12 |

Two bugs were found on the device and fixed:

- WindowManager refuses a different number of inset providers after a window is added
  (`relayoutWindow`), and then ignores the whole new layout: the hidden bar kept its 33 px
  frame and insets. The bar now always declares both providers and sets their size to 0.
- WindowManager keeps freeform windows below the stable insets (`Task.computeFreeformBounds`
  offsets them down). Tiles laid out before the bar's window dropped its insets were pushed
  21 px down, past the bottom of the screen. A strip given back now reaches hyprtile only after
  the bar window's next layout (an `OnGlobalLayoutListener`).

Also found: a Lua file written to `/data/media/0/...` through `waydroid shell` is not seen by
the launcher while FUSE has it cached (see "Waydroid notes"). The user's binds.lua (user's data)
has the BAR section (written with owner and mode kept, backup
`/data/local/tmp/binds.lua.before-e7`); it loads once the user unlocks. Not checked: the slide
itself on a screenshot (`screencap` is slower than the 400 ms slide-in), a fade style, a second
display.

## Mouse binds (E6)

Phase E6 (PLAN.md, "Phase E"): Hyprland's mouse binds. `mouse:272`..`mouse:276` (left, right,
middle, side back/forward) and the wheel (`mouse_up`, `mouse_down`, `mouse_left`,
`mouse_right`) take any modifiers and any dispatcher or Lua function; `{ mouse = true }` with
`hl.dsp.window.drag()`/`resize()` stays Hyprland's `bindm`. Lua side: docs/hypr-lua.md,
"Mouse binds"; types and matching: `hyprtile`'s `MouseBinds.kt`.

### How the events are taken

Android delivers the three kinds of input differently, so there are three paths:

- **Buttons 272-274** come as motion events. `HyprMouse` (PcSystemUI) keeps a gesture monitor
  (a spy window over the display, as since D3). On a press whose modifiers and button match a
  bind it calls `pilferPointers()` first, so the app under the pointer gets a cancel and never a
  click, then runs the bind; the rest of the gesture is swallowed (or drives the drag/resize).
  Pilfering comes before the action: a window change can take longer than a quick click, and
  once the button is up there is nothing left to pilfer.
- **The wheel** is one `ACTION_SCROLL` event that the input dispatcher sends to the spy and to
  the window under the pointer at once; a spy cannot take it back. A small patch to the
  dispatcher (`tools/patches/aosp17-input-hypr-wheel-binds.patch`, `frameworks/native`) drops
  every non-spy target of a scroll whose direction and modifiers are bound. `HyprMouse`
  publishes the bound ones in `sys.hypr.wheel_binds` (`A:d,A:u,SA:d,SA:u`: modifier letters
  `S C A M` or `-`, direction `u d l r`), which the dispatcher reads through a
  `CachedProperty` (one atomic serial check per scroll, no lock contention, no parsing unless it
  changed). Unbound scrolls and binds with `non_consuming` or `binds.pass_mouse_when_bound`
  are not in the list and reach the app as before. sepolicy: `hypr_input_prop`, set by
  `platform_app` (SystemUI), read by `system_server` (`aosp-device/hypr/sepolicy/`).
- **Side buttons 275/276**: InputReader turns `BTN_SIDE`/`BTN_EXTRA` into `KEYCODE_BACK` /
  `KEYCODE_FORWARD` key events (with the meta state of the keyboard), so `HyprKeybinds` installs
  these binds as key gestures, like keyboard binds.

### Decisions

- **Exact modifiers**, as for keys: `ALT + mouse_down` does not fire with `ALT + SHIFT`, so
  E10's `ALT + SHIFT + wheel` zoom and E6's `ALT + wheel` workspace switch live side by side.
- **`binds.scroll_event_delay`** (Hyprland's, default 300 ms): a wheel bind fires at most once
  per delay; the steps in between are still taken from the app. `repeating = true` fires on every
  step (E10's zoom out uses it). One notch of a real wheel is one step; a free-spinning or
  high-resolution wheel sends many, and the delay keeps `e+1` from skipping workspaces.
- **Generic button binds act on the focused window** (Hyprland focuses on click first; here the
  press is taken from the app, so focus does not move). `togglefloating` without an argument,
  drag and resize act on the window under the pointer.
- **Defaults** (`shell.default_binds`): `main_mod + mouse:272` drag, `+ 273` resize, `+ 274`
  float, Hyprland's example config; the shell installs them when Lua sends no bind list.
- **Host binds** (`docs/examples/hypr-binds.lua`): `ALT + wheel down/up` → `e+1`/`e-1`, as the
  host's `SUPER + wheel`; E10 added `ALT + SHIFT + wheel` and `ALT + SHIFT + mouse:274` zoom.

### Checked on Waydroid (2026-11-22)

Test data (the user's data was locked by its password after the restart), PcSystemUI,
HyprLauncher and the patched `libinputflinger.so` from the working tree in the overlay, the
test binds.lua with the MOUSE and ZOOM sections of `docs/examples/hypr-binds.lua`
(`8 mouse binds, bound wheel 'A:d,A:u,SA:d,SA:u'`). Events written into Waydroid's evdev FIFOs
(`out/hypr-e6/inj.sh`: `KEY_LEFTALT`, `REL_WHEEL`, `BTN_MIDDLE`):

| Check | Result |
|---|---|
| Wheel without modifier over Settings' app list | list scrolls (unbound, reaches the app) |
| `ALT` + three wheel steps down, 60 ms apart | one `workspace e+1` (scroll delay), 1 → 2 |
| `ALT` + wheel up, back on 1 | `e-1`; the app list has not moved (bound steps dropped) |
| `ALT + SHIFT` + wheel down, then `ALT + SHIFT + mouse:274` | zoom 1.0 → 1.2, then reset to 1.0 |
| `ALT + mouse:274` over the list, button held 50, 80, 300 ms | window floats; `pilferPointers` takes the press, the list item under the pointer does not open |
| The same with a 30 ms click (press and release in one write) | window floats, but the dispatcher logs `Can't pilfer: no touching devices`: the click was over before the shell saw the press, and the item opened |

Not checked: side buttons (Waydroid's `wayland_pointer` device does not report `BTN_SIDE`, so
nothing arrives), tilt wheels, the real PC (the property context is built; the policy is not
exercised, Waydroid runs without SELinux). The user's live binds.lua got the MOUSE section; their
data was locked at the time, so it loads once they unlock (until then the launcher sends its
cached configuration from before E6, which has no mouse binds).

### Limits

- If SystemUI dies with the property set, bound scrolls stay dropped until it restarts and
  publishes again (Shell restarts within seconds).
- A click shorter than the shell's reaction time (about 30 ms on Waydroid, while Shell's main
  thread is busy) reaches the app before the press can be pilfered; the bind still runs.
- A pilfered press still reaches the app as `ACTION_DOWN` + `ACTION_CANCEL` (Android's spy
  model); apps treat it as an aborted touch.
- Side-button binds also catch keyboard `BACK`/`FORWARD` keys with the same modifiers, and are
  always consumed (`non_consuming` warns).

## Special workspaces (E5)

Hyprland's special workspaces (scratchpads): named workspaces (`special`, `special:name`)
shown as an overlay above a display's active workspace, toggled on and off without leaving it.
Lua: `hl.dsp.workspace.toggle_special(name)`, `hl.dsp.window.move({ workspace =
"special[:name]" })` (and `follow = false`), window rules and workspace rules with
`workspace = "special:name"`, `decoration.dim_special`, `*.special_scale_factor`,
`binds.hide_special_on_workspace_change` (docs/hypr-lua.md, "Special workspaces"). Host binds:
`ALT + S` toggles `special`, `ALT + CTRL + S` moves the focused window there
(docs/examples/hypr-binds.lua).

### Decisions

- **Not a Shell desk of its own while shown.** Shell's multidesks show exactly one desk per
  display; an overlay of two desks would need WindowManager changes. So a shown special
  workspace's windows are moved into the active desk, on top (`setAlwaysOnTop`, as E1's pin),
  and tiled in a layout of their own: hyprtile keys special layouts with negative numbers
  (-99, -98, ..., Hyprland's ids; desks are never negative), so `HyprTile.arrange` gives them
  their own gaps (a workspace rule keyed by that number) and `special_scale_factor` area.
  `hyprtile/Special.kt` (`SpecialWorkspaces`) keeps the memberships, the shown name per display
  and the keys, persisted with the workspace numbers (`hypr_workspaces`, key `special`).
- **Hidden windows live on a stash desk.** Each display gets one extra desk, made on first
  use, that never gets a workspace number (`orderedDesks` leaves it out, so E2's
  `WorkspaceMap` and `removeEmptyDesks` never see it) and is never active: hiding moves the
  special workspace's windows there, as `movetoworkspacesilent` moves to an inactive desk.
  Minimizing them in place was the other way; it would have kept otherwise empty workspaces
  alive, shown hidden windows as minimized ones in the bar, and let Shell's own unminimize
  paths bring them back outside the special workspace. After a SystemUI restart Shell restores
  desks under new ids: the inactive desk holding only special windows is taken as the stash
  again (and dropped from the workspace numbers if E2 numbered it meanwhile).
- **Shell may still activate the stash desk** (an app of a hidden special window started
  again, a notification): `sync` sees it active and switches back to the last normal desk with
  that special workspace shown; a window there that is no special window's goes along as a
  normal one. `focuswindow` (the bar, the overview, the switcher, Lua) on a hidden special
  window shows its special workspace instead of focusing the stash desk.
- **Follows Hyprland's semantics where they are cheap:** one special workspace per display; a
  toggle with no desk active (home in front) activates the current workspace first; new
  windows open on the shown special workspace (the focused workspace in Hyprland); switching
  workspace carries the shown one along (`switchToDesk` moves its windows with the switch, and
  `sync` after a switch Shell made), unless `binds.hide_special_on_workspace_change`; a special
  workspace whose last window closes hides; `movetoworkspace special:x` on a window already on
  `x` moves it back to the active workspace; `movetoworkspace N` on a special window leaves the
  special workspace first.
- **Dim:** a black color layer of `dim_special` opacity (Hyprland's default 0.2) as the top
  child of each window of the workspace behind (not pinned ones), cropped to the window. The
  wallpaper is not dimmed: there is no surface between it and the desk's windows that Shell
  lets us order, and a relative layer below the lowest special window would be cropped by the
  task's own crop.
- **Bar and overview:** `state()` reports special windows with their key as workspace and
  `specialKeys`/`specialNames`/`specialShown`; the bar adds `S` (`S:name`) buttons after the
  workspaces, highlighted when shown, a click toggles; the overview adds a cell per special
  workspace with windows or shown; Lua's `hl.get_workspaces()` lists them as Hyprland does
  (`special = true`, negative id).
- **Animation:** Hyprland's `specialWorkspace` leaf (under `workspaces`, with
  `specialWorkspaceIn`/`specialWorkspaceOut`), `slidevert` by default (3 ds, easeOutQuint):
  showing slides the special workspace's windows down from above the top edge, hiding slides
  them back up; `slide` comes from the left edge, `fade`/`slidefade[vert] N%` fade. The show
  and hide changes are recorded (`specialMoves`) and `HyprAnimator.animateSpecial` moves the
  special windows as one block by the style's shift (other windows of the same transition,
  re-tiled, animate as usual); the dim layers fade in and out with the same leaf's timing
  (`fadeSpecial`, the hidden ones are removed after the fade). Workspace switches keep their
  horizontal slide, so the two are told apart at a glance.
- Not done: `cursor:warp_on_toggle_special`, a special workspace on a display other
  than the focused one by name (`togglespecialworkspace` always acts on the focused display).

### Checked on Waydroid (2026-11-22)

Test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`), PcSystemUI and HyprLauncher from the
working tree in the overlay, the test binds.lua = `docs/examples/hypr-binds.lua` plus
`dwindle.special_scale_factor = 0.8`, `decoration.dim_special = 0.5`, a `special` workspace rule
(`gaps_in = 20`), `ALT + M` / `ALT + SHIFT + M` for `special:term` and a window rule sending
Clock to `special:term silent` (helpers in `out/hypr-e5/`: `k.sh`, `tb.sh`, `sc.sh`).

| Check | Result |
|---|---|
| `ALT + CTRL + S` on a tiled window | it leaves workspace 1's layout (the other window takes the space), shows on top tiled alone in the special layout; bar `1 S`, `S` highlighted |
| `ALT + S`, `ALT + S` | hidden: the stash desk is made on first use and the window moves there (bar `S` plain); shown again over workspace 1 |
| A new window while shown | opens on the special workspace (`new task ... opens on special:special`), the two tile side by side in the special area |
| `special_scale_factor = 0.8`, `dim_special = 0.5` | the special layout takes the centred 80 %; the window behind reads RGB 119 where it is 251 (a 50 % black layer); the wallpaper is not dimmed |
| `ALT + 2` while shown | the special window comes along to workspace 2 (`presentSpecial` in the desk switch) |
| Window rule `workspace = "special:term silent"` | Clock opens, is moved to `special:term` hidden; `ALT + M` shows it (bar `S:term`) |
| `focus({ window = "class:deskclock" })` on the hidden window | `special:term` shows (hiding `special`) and Clock has the focus |
| `ALT + S` with `term` shown | `term` hides, `special` shows and its window takes the focus (300 ms after the move) |
| `ALT + CTRL + S` on a special window | back into workspace 1's layout, the now empty special workspace hides |
| `ALT + S` with home in front | workspace 1 is activated and the (empty) special workspace shows over it; the next app opens there |
| Overview (`ALT + SHIFT + grave`) | a `special:term` cell after the workspaces, with its window |
| The hidden app started again (`am start` of Clock) | WindowManager moves the task into the active desk and Shell would activate the stash desk (an empty desk in front, no window shown); fixed: the request path records it in the active desk first and shows its special workspace |
| SystemUI and Waydroid restarted | the stash desk comes back under a new id and is found again (`desk 12 holds hidden special windows`) |

Found and fixed on the way: right after a desk is made, its minimization root (a root task of
undefined activity type) showed in the active desk's expanded tasks for a moment and `sync`
tiled it, leaving an empty tile; `sync` now takes app windows only. Settings closed once during
the tests after its own ANR (a Waydroid Settings issue, not the shell).

Not checked: a second display; `binds.hide_special_on_workspace_change` (one line, the toggle's
own path); a reboot with a special workspace shown (it comes back hidden, by design: the shown
state is not kept).

## Pin (Phase E1)

Hyprland's `pin`: a pinned window floats, stays above the other windows and shows on every
workspace. Code: `hyprtile/Pin.kt` (argument parsing: `pin [toggle|on|off] [taskid:N]`,
`moveactive`/`resizeactive [exact] X Y` with `N%`), `HyprTile` (the pinned set: pinning takes a
tiled window out of its layout; tiling it again or closing it drops the pin; moving it to
another workspace as a floating window keeps it), `HyprTileController` (the dispatchers),
`hyprlua`'s prelude (`hl.dsp.window.pin`, `float({ action = "on"|"off" })`, `move`/`resize`
with `relative = false`, `hl.get_active_monitor()`), the window menu (Pin/Unpin).

Decisions:

- **On top: WindowManager's always-on-top, inside the desk.** `pin` sets
  `WindowContainerTransaction.setAlwaysOnTop(task, true)` and reorders the task to the top.
  A freeform task with always-on-top stays above its non-always-on-top siblings in its parent
  (`Task.positionChildAt`), here the desk root, so windows brought to front later go under
  it. A task that opens is added at the top of the desk all the same (checked on Waydroid:
  Calendar opened above a pinned Files), so the request that opens it also reorders the
  desk's pinned windows to the top (`keepPinnedOnTop`). Unpinning clears the flag; the window
  stays floating where it is (Hyprland does the same).
- **Every workspace: the window goes along to the active desk.** A task lives in exactly one
  desk root, and Shell hides inactive desks, so a pinned task is moved into the desk that
  becomes active: in the desk-switch transaction this controller builds (`workspace N`,
  `movetoworkspace`, the bar, key gestures) with `addMoveToDeskTaskChanges` and its own bounds
  again (Shell's move would cascade it), and recorded in `DesktopRepository` with
  `addTaskToDesk` (as `movetoworkspacesilent` does). Switches Shell makes by itself (from home,
  a window brought to front on another desk) are caught by the sync after the transition. In the
  desk-switch animation the pinned window does not slide with the desks: it waits on the
  transition root above both and goes into the new desk at the end. A minimized pinned
  window stays on its desk. Reparenting it out of the desks (a root task of its own) was not
  chosen: Shell's desktop code expects every freeform task in a desk, and would move it back.
- **The carried window needs a WindowManager fix** (`tools/patches/aosp17-wm-pinned-focus.patch`,
  `Transition.ChangeInfo.hasChanged`). A task that only changes parent (same bounds, mode and
  visibility) was dropped from the transition as a no-op, so Shell never got its change and its
  surface stayed under the old desk, which ends hidden: the new desk showed only the wallpaper,
  and a key then ended in an ANR. With the patch a visible task that moved to another parent
  task counts as changed.
- **Key focus follows the click, not the stacking** (same patch, Task/TaskFragment/
  DisplayContent/ActivityRecord). Hyprland keeps a pinned window on top without giving it the
  focus. WindowManager focused the top resumed activity (the desk's top child, the pinned one)
  and gave key focus to the topmost focusable window; its always-on-top skip covers only
  always-on-top root tasks (`ENABLE_INTERACTIVE_PICTURE_IN_PICTURE`). Now a parent task
  remembers the child last brought to front under always-on-top siblings
  (`mPreferredFocusChild`: added or moved to the top, a tap or `setFocusedTask` on it, an
  activity started in it); `getTopResumedActivity` returns it first, multi-resume does not
  hand the focus to the pinned task above it (`TaskFragment.resumeTopActivity`), and
  `findFocusedWindow` skips an always-on-top child task's windows unless they are the
  focused app's (they stay the fallback). Reordering a pinned task (Shell's
  `keepPinnedOnTop`) does not take the focus; a tap on it does, and `focuswindow`/`movefocus`
  onto a pinned window calls `setFocusedTask` (a reorder would not).
- **Floating first.** Hyprland pins floating windows only; the host's binds float the window
  before pinning. Here `pin` on a tiled window floats it first (centred, as `togglefloating`),
  so `ALT + CTRL + Space` is just `hl.dsp.window.pin()`.
- **Fill the work area and pin** (`ALT + CTRL + SHIFT + F`): a Lua function, as on the host:
  `float({ action = "on" })`, `resize`/`move` with `relative = false` to
  `hl.get_active_monitor().work_area`, then `pin`. The shell's state (`IHyprShell.getState`)
  now carries `display`, `workArea` and `taskPinned`; Lua windows have `pinned`. The four
  dispatches arrive before the first transition lands, so floating bounds the controller set
  but WindowManager has not applied yet are kept (`pendingBounds`) and the next dispatcher
  builds on them.
- New dispatchers next to `pin`: `setfloating`/`settiled` (Hyprland's), `togglefloating` with a
  window, `moveactive [exact] X Y`, `resizeactive exact W H` (floating windows; exact values are
  display pixels or `N%` of the work area).

### Checked on Waydroid (2026-11-22)

On the test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`: the user's data stays
`RUNNING_LOCKED` after a restart, so its launcher and binds never come up), with the user's
binds plus the pin block (81 binds, the 2 warnings are E10's `repeating`):

- `ALT + CTRL + Space` on a tiled Files: it floats, centred (`634,204 - 1903,887`), the tiles
  close the gap, `dumpsys activity activities` shows `isAlwaysOnTop` under its task. Pressed
  again (on Contacts): unpinned, still floating.
- Calendar and microG opened after it go under the pinned Files (task order and screenshot,
  `out/hypr-e1/pin-then-open.png`); before `keepPinnedOnTop` they opened above it. A tap on a
  tiled window keeps Files drawn above it.
- `ALT + CTRL + SHIFT + F` on microG: floating, resized to the work area (2538 x 1025 at 0,33),
  pinned.
- The window menu (long press on the caption) shows Pin, and Unpin on a pinned window; Pin
  from the menu pins.
- `ALT + 2`, and a desk switch Shell made by itself: the pinned task is reparented into the new
  desk, keeps its bounds and `isAlwaysOnTop` (log `pin task N: true`, then the task under the
  new desk in the dump).

E1 follow-up (2026-11-22, `PcSystemUI` and `services.jar` with the WindowManager patch through
the overlay, test data, host game pads off for the run: `tools/waydroid/container-guard.sh
gamepads off`, on again after), helpers and screenshots in `out/hypr-e1b/`:

- Before the patch, `ALT + 2` with a pinned Files: WindowManager logged `Rejecting as no-op` for
  the task, and SurfaceFlinger still had `Task=194` under `Task=6(Desk)` (the old desk).
- `ALT + 2`: Files is drawn on workspace 2 at its bounds (`e2.png`), the layer is under
  `Task=8(Desk)`, it has the key focus, a key gives no ANR. `ALT + 1`: it comes back on top of
  Settings, and Settings (workspace 1's last window) has the focus.
- A switch Shell made by itself (the bar's icon of a minimized window on workspace 1, seen from
  workspace 2): `pinned [190] follow to desk 6`, Files drawn on workspace 1 (`e5.png`).
- Focus: with Files pinned above Settings, a tap on Settings gives Settings the key focus
  (`mCurrentFocus`), Files stays drawn above it (`d3.png`) and BACK closes Settings' sub-page;
  a tap on an item that starts an activity in Settings keeps the focus in Settings; a tap on
  Files gives it back to Files; `hyprctl dispatch focuswindow 190` (the pinned task) from
  Settings focuses Files.

On the image (2026-11-23, build `eng.builder.20261123.0047`: the five images built with the
patch, packed with `tools/waydroid/aosp17-pack.sh`, copied to `/var/lib/waydroid/images-aosp17/`;
the overlay's `PcSystemUI` moved to `/var/lib/waydroid/overlay-e1-tests.20261123-0051/`), test
data, host game pads off for the run:

- The checks above again: a tap on Settings under the pinned Files focuses Settings, a tap on
  Files focuses Files; `ALT + 2` shows Files on workspace 2 above that workspace's tiles (`n2.png`),
  no ANR after a key; `ALT + 1` brings it back.
- Two pinned windows (Files and Settings): Files minimized from its caption, the focus goes to
  Settings; `hyprctl dispatch focuswindow 194` brings Files back and gives it the focus (before,
  Shell's unminimize left the focus with Settings): `focusWhenShown` calls `setFocusedTask` at
  the next sync.

### Known limits

- On the user's data the image boots (`eng.builder.20261123.0047`) but stays `RUNNING_LOCKED`
  until its owner unlocks it, so the carry and the click focus were checked on the test data
  only.
- A running pinned task brought to front by a launch (`Task.moveTaskToFront`) takes the focus
  in the patch, but was not checked: the test's `am start` of Files opened a new task instead.
- Host game pads passed into the container send their keys to the focused window, pinned or
  not; a pad used on the host pressed BACK and minimized windows during the test.
- Not pin's: `am start` of a task that is on another desk while workspace 2 shows leaves every
  desk hidden (Shell activates the task's old desk, empty, under the desktop wallpaper), as
  E5 saw for a hidden special window ("Special workspaces (E5)").

## Apps (E8)

The host binds `SUPER + P` to `kitty btop` on workspace 5 and `MOD3 + C` to a calculator in a
floating terminal. Here: `ALT + P` opens HyprTop, a btop-style monitor, on workspace 5, and
`ALT + SHIFT + C` (C alone is focus up) the calculator, floating. Both are in the image; the
user installs nothing.

### Decisions

- **The monitor is our own app, not btop.** btop itself needs a terminal and a process table:
  the product's only terminal is Termux (a user app whose packages the image cannot install),
  and an app cannot read other apps' `/proc` entries anyway (below), so btop in any terminal
  would show only its own uid's processes; a third-party monitor app has the same limit.
  HyprTop (`aosp-device/hypr/HyprTop`) draws
  btop's default layout and theme on a canvas: the cpu box (a total history graph, one meter
  and frequency per core, package temperature, uptime, load), mem (used, available, cached,
  free, swap) with disks (`/data`, `/system`), net (download and upload graphs and totals), and
  the process list (pid, program, user, threads, resident memory, CPU share, a meter).
  Keyboard: arrows, `j`/`k`, PageUp/PageDown, Home/End select; `c`, `m`, `p`, `n` sort by CPU,
  memory, pid, name (again: reversed), `r` reverses; `f` force-stops the selected app; `q` or
  Esc closes. The wheel scrolls, a click selects a row or sorts by a header.
- **The process table comes from a daemon.** `/proc` is mounted `hidepid=2,gid=readproc`, and
  SELinux's `app_domain()` forbids every app domain (`system_app` included) to read files of
  any other domain, `/proc/<pid>/*` among them (a `neverallow` in `te_macros`, so no policy can
  grant it). `hyprtopd` (Rust, `/system_ext/bin/hyprtopd`, its own `hyprtopd` domain in
  system_ext private policy, user `nobody`, group `readproc`) waits in `accept()` on the
  init-created socket `/dev/socket/hyprtopd` (system:system 0660); HyprTop (the system uid, so
  `system_app`, allowed to connect) writes one byte per refresh and reads
  `pid uid ticks threads rss_pages state name` lines ended by `.`. Without the daemon HyprTop
  falls back to the processes its own uid can see. CPU, memory, load and uptime come from
  `/proc/stat`, `/proc/meminfo`, `/proc/loadavg` (allowed to `system_app` by
  `HyprTop/sepolicy/hyprtop.te`), network from `TrafficStats`.
- **The calculator is AOSP's ExactCalculator, from LineageOS.** AOSP deprecated
  `packages/apps/ExactCalculator` in 2019 (its `main` is empty and the AOSP 17 manifest has
  none); LineageOS keeps it current (Material 3, Apache 2.0, `lineage-24.0`).
  `tools/fetch-apps.sh calculator` puts its source, pinned by commit, in
  `aosp/device/android-pc/apps/ExactCalculator`, and `pc.mk` installs it with the other fetched
  apps (`/product/app`); its dependencies (androidx, Material) are in `prebuilts/sdk`, and its
  `crcalc` jar is bundled. It handles `APP_CALCULATOR`, so it is the default calculator.
- **Exec rules.** `hl.dsp.exec_cmd(pkg, { workspace = 5 })` (and `hl.exec_cmd`) send
  `exec [workspace 5] pkg`, Hyprland's exec-rule syntax; the shell keeps it as a one-shot
  window rule for that package's next window (30 s). A task Shell opened without a desk in its
  request (an app's first launch) is now also counted as newly opened in `sync()`, so window
  rules with a workspace apply to it too (before, only tasks opened through a desk request were).

### Checked on Waydroid (2026-11-22)

`HyprTop`, `hyprtopd` (with `hyprtopd.rc` in `system_ext/etc/init`), `ExactCalculator`,
`PcSystemUI` and `HyprLauncher` through the overlay, on the test data
(`XDG_DATA_HOME=~/.local/share/waydroid-test`; the user's data stays `RUNNING_LOCKED` after a
restart), with the example's E8 binds added to its binds.lua. Waydroid runs without SELinux,
so the policy was only compiled (`selinux_policy`, no `neverallow` hit), not exercised;
screenshots in `out/hypr-e8/`.

| Check | Result |
|---|---|
| `hyprtopd` | started by init as `nobody`/`readproc`, socket `/dev/socket/hyprtopd` system:system 0660 |
| `ALT + P` | `exec [workspace 5] com.android.hyprtop`: HyprTop opens, the window rule moves it to workspace 5 (created) and follows it (`top2.png`) |
| HyprTop | 16 cores with frequency, 77 °C package temperature, memory and swap, disks, 134 processes of every uid (apps, system, root, nobody) from hyprtopd; `m` sorts by memory (`top3`); net from `/proc/net/dev` (TrafficStats has no counters in Waydroid) |
| `ALT + SHIFT + C` | the calculator opens floating over the monitor (`calc1.png`); `12*3` Enter gives 36 |
| Default calculator | `APP_CALCULATOR` resolves to `com.android.calculator2` |

Not checked: the real PC (SELinux enforcing: the `hyprtopd` domain and HyprTop's socket and
`/proc` reads). The image's own `hyprtopd.rc` was checked with E11 (init starts `hyprtopd`
with its socket).

The policy itself was checked offline on 2026-11-23: `checkpolicy -M -C -b` turns the built
`precompiled_sepolicy` into CIL, and a small query (attributes expanded) confirms each access
HyprTop and `hyprtopd` make: init's transition to `hyprtopd`, its socket, `hyprtopd` reading
`/proc` and every domain's `/proc/<pid>` files, and system_app connecting and reading
`proc_stat`, `proc_meminfo`, `proc_loadavg`, `proc_net` and the cpufreq files. The one gap
was the temperature: `/sys/class/thermal` is plain `sysfs` (system_app may only search it)
and the zones are `sysfs_thermal`, which system_app could not read at all, so on the real PC
the cpu box would have shown no temperature. HyprTop now lists the zones in
`/sys/devices/virtual/thermal` (`/sys/class/thermal` stays the fallback) and `hyprtop.te`
grants `sysfs_thermal` dir and file reads. Checked on the Waydroid test data with the new
HyprTop in the overlay: 57 °C from `x86_pkg_temp`, 136 processes (`top5.png`).
The user's live binds.lua got the three E8 lines after `ALT + E`.

## Host functions (E11)

What the host's binds do through its own scripts (wpctl, brightnessctl, playerctl,
fcitx5-remote, the dual-screen script, `hyprctl kill`, the random-wallpaper script), as
dispatchers. The SystemUI side is `HyprHostActions` (`PcSystemUI/.../hypr/`), called straight
from `HyprTileController.dispatch` (none of it needs SystemUI's Dagger graph); `reload` and
`wallpaper` go on to HyprLauncher, which owns the Lua state and has all-files access. The
names and arguments are parsed in hyprtile (`HostActions.kt`, host-tested). Lua:
`hl.dsp.volume`, `.brightness`, `.media`, `.input_method`, `.display`, `.reload`,
`.wallpaper`, `hl.dsp.window.kill()`, and `hl.dsp.exec_cmd(app, { float = true })`
(docs/hypr-lua.md); binds in docs/examples/hypr-binds.lua, "HOST FUNCTIONS".

| Keys | Host | Dispatcher | What |
|---|---|---|---|
| `ALT + F12` / `ALT + F11` | `SUPER + F12` / `F11` (wpctl) | `volume up` / `down` | the music stream one step, SystemUI's volume dialog |
| `ALT + F3` / `ALT + F2` | `SUPER + F3` / `F2` (brightnessctl) | `brightness up` / `down` | one brightness step, the brightness dialog |
| `ALT + SHIFT + Space` | `MOD3 + Space` (fcitx5) | `inputmethod next` | the next keyboard layout or input method subtype |
| `ALT + CTRL + SHIFT + P` | dual-screen script | `display extend` | every connected display on, no mirroring |
| `ALT + CTRL + P` | dual-screen script | `display primary` | the external displays off |
| `ALT + SHIFT + P` | dual-screen script | `display external` | the external displays on, the built-in one powered off |
| (unbound) | | `display mirror` | the default display mirrored to the external ones |
| `ALT + SHIFT + Q` | `MOD3 + Q` (`hyprctl kill`) | `forcekillactive` | force-stops the focused window's app |
| `ALT + SHIFT + R` | `MOD3 + R` (`hyprctl reload`) | `reload` | reloads init.lua now |
| `ALT + SHIFT + W` / `ALT + CTRL + SHIFT + W` | random-wallpaper script | `wallpaper random current` / `all` | a random picture of `/sdcard/Pictures/Wallpapers` (`wallpaper.dir`) as the wallpaper, fitted by `wallpaper.fit_mode` ("Wallpaper fit modes" below) |
| `ALT + KP_Enter` / `ALT + CTRL + KP_Enter` | `SUPER + KP_Enter` (kitty, floating kitty) | `exec com.termux` / `exec [float] com.termux` | the terminal, tiled or floating |

The host's MOD3 binds map to `ALT + SHIFT` (as E9 did for translate); the free `SHIFT` +
letter combos of the example binds take them.

### Decisions

- **System keys are injected, not reimplemented.** `volume`, `brightness`, `media` and
  `inputmethod` inject the plain key (`VOLUME_UP`, `BRIGHTNESS_UP`, `MEDIA_NEXT`,
  `LANGUAGE_SWITCH`, ...) from the virtual keyboard (`InputManagerGlobal.injectInputEvent`,
  SystemUI holds `INJECT_EVENTS`), down and up, with no modifiers in the event's meta
  state. Android then does what it does for the real keys: AudioService and the volume
  dialog, PhoneWindowManager's brightness step and `ACTION_SHOW_BRIGHTNESS_DIALOG`, the
  active media session, the input method's next subtype (`SHIFT` = previous). The system's
  own UI shows, as asked.
- **Media keys need no binds.** `Generic.kl` maps the keyboard's volume, mute, play/pause,
  next, previous, stop and brightness keys, and Android handles them (they repeat when
  held). InputManager refuses custom gestures on most of them
  (`isKeyAllowedForCustomGesture`), so the example binds leave them alone; `hl.dsp.media`
  is there for other keys. The XF86 names (`XF86AudioRaiseVolume`, ...) are known key names.
- **No key repeat.** A custom key gesture fires on the first key down only
  (`KeyGestureController`), so `ALT + F12` held steps once; repeating would take a
  framework patch to hand key repeats to custom gestures. The plain keys repeat.
- **Brightness on the PC.** The desktop's monitor has no backlight the lights HAL can drive
  (docs/usb-boot-aosp17.md), so the brightness binds move Android's setting and its dialog
  but not the monitor. A laptop panel follows.
- **Display modes.** `extend`, `mirror` and `external` set `MIRROR_BUILT_IN_DISPLAY` and
  enable the connected external displays (`DisplayManager.enableConnectedDisplay`,
  `MANAGE_DISPLAYS`); `primary` disables them. The default display cannot be disabled, so
  `external` powers it off (`requestDisplayPower(STATE_OFF)`, 1.5 s after an external one is
  on, never with no external display on); its windows stay there, dark, until moved, and
  every other mode gives it its power back. With no external display the binds only show
  "No external display connected".
- **Kill.** `hyprctl kill` waits for a click on a window; on Android the focused window is
  the target: `forcekillactive` force-stops its app for the task's user
  (`ActivityManager.forceStopPackageAsUser`, `FORCE_STOP_PACKAGES`), as Settings' Force stop
  does, never SystemUI or `android`. `killactive` (`ALT + C`) still closes the window.
- **Reload.** `reload` reloads init.lua and its requires at once (it also reloads on save).
- **One wallpaper.** HOME draws the system wallpaper behind every workspace, so a wallpaper
  per workspace would mean setting the wallpaper at every switch (a full decode and a
  WallpaperManagerService write). `current` and `all` therefore both set the system and lock
  wallpaper to a random picture of the folder (`hl.dsp.wallpaper({ workspace = "all", dir =
  "/sdcard/Pictures/Other" })` for another one), not the last one twice.
- **No fingerprint.** The PC has no fingerprint sensor, and a virtual one driven by a key
  (the HAL's test path) would let anyone at the keyboard pass a fingerprint check: Android
  would treat a key press as a biometric. No fingerprint HAL or bind is added.
- **Floating exec.** `exec_cmd`'s rules take `float = true` (`[float]`) next to `workspace`;
  the window floats when it opens, as a window rule would.

### Checked on Waydroid (2026-11-22)

`PcSystemUI` and `HyprLauncher` through the overlay, on the test data
(`XDG_DATA_HOME=~/.local/share/waydroid-test`), the example binds as binds.lua, keys with
`input keycombination` (the host keeps `ALT + F2/F3/F11/F12` and `ALT + CTRL + P` under
Waydroid). Screenshots in `out/hypr-e11/`.

| Check | Result |
|---|---|
| `ALT + F12`, `ALT + F11` | SystemUI's volume dialog (`vol.png`); as with the real keys, the first press while the dialog is hidden only shows it, then each press is one step (music 3 → 4 → 5, 5 → 4 → 3) |
| `ALT + F2` twice, `ALT + F3` | brightness 102 → 38 → 61, `BrightnessDialog` started each time |
| `ALT + SHIFT + Space` | with LatinIME's en_US and de subtypes enabled: en_US → de → en_US; with one subtype the system logs "next input method and subtype not found" |
| `ALT + CTRL + SHIFT + P` | "No external display connected" (Waydroid has one display; the modes with an external display are unchecked) |
| `ALT + KP_Enter`, `ALT + CTRL + KP_Enter` | Termux tiled, then floating with its caption |
| `ALT + SHIFT + Q` on Termux | "Force stopping com.termux ... from com.android.systemui", the process gone |
| `ALT + SHIFT + R` | init.lua reloaded at once |
| `ALT + SHIFT + W`, `ALT + CTRL + SHIFT + W` | an empty folder gives the notice; with three pictures, green then blue as the wallpaper |

A new `<uses-permission>` reached the test only after two things: touching the manifest (the
mirror into `aosp/device/` keeps mtimes, and a build of another session had already made the
APK from an older mirror) and deleting `/data/system/package_cache` in the container
(Package Manager reuses its parse of an overlay APK while the build fingerprint stays the
same). A full image has a new fingerprint and needs neither.

### Wallpaper fit modes

The user asked for fit, stretch, and an automatic resize of pictures too large for the
display. `Wallpapers` (HyprLauncher) now fits the picture itself before
`WallpaperManager.setBitmap`, as hyprpaper and swaybg do; the options and dispatcher text are
in docs/hypr-lua.md, "Wallpaper".

- **Modes**: hyprpaper's `fit_mode` names, `cover` (default), `contain`, `fill` (the stretch;
  `stretch` is an alias), plus swaybg's `center` and `tile`, which never enlarge and shrink a
  picture larger than the display. The math (`WallpaperFit`, `ExifOrientation`,
  `WallpaperCommand`) is plain Kotlin in `hyprtile/.../Wallpaper.kt`, host-tested.
- **Decoding**: the bounds and EXIF orientation first, then only the crop shown, through
  BitmapRegionDecoder at a power-of-two `inSampleSize` that keeps at least the display's
  pixels (BitmapFactory with the same sample when the region decoder refuses a format), turned
  upright, drawn with filtering onto a bitmap of the display's real size over
  `wallpaper.color`. WallpaperManager never gets more than the display's size, so its own
  crop is the identity.
- **Refit**: the source path, the dispatcher's mode and colour (if given), what was fitted
  (`source|mode|colour|WxH`) and the wallpaper id are kept in device-protected preferences. A
  DisplayListener (800 ms debounce), every configuration load and a new `wallpaper.fit_mode` /
  `wallpaper.color` fit the same picture again when that key changes. A different wallpaper id
  (Settings, another app) drops the source, so a wallpaper set elsewhere stays. Refits are
  quiet on errors (before unlock the shared storage cannot be read); a `set` shows a notice.
- **`wallpaper.path`** is set only when the configuration loads with a path it did not have
  before, so a reload does not undo a random wallpaper chosen since.
- `hyprctl hyprpaper wallpaper "[monitor],<file>[,<fit_mode>]"` (and `contain:` / `tile:`
  prefixes) reach the same dispatcher.

#### Checked on Waydroid (2026-11-30)

Test data (`XDG_DATA_HOME=~/.local/share/waydroid-test`), PcSystemUI and HyprLauncher from
the working tree in the overlay, display 2560x1068, pictures made with PIL: an 8000x6000
JPEG grid with coloured corners, a 300x120 PNG, and a 3000x4000 portrait stored landscape with
EXIF orientation 6. Dispatched with `hyprctl dispatch wallpaper set <file> <mode> #203040`.
Screenshots in `out/hypr-wallpaper/` (`sheet.png`, `sheet2.png`).

| Check | Result |
|---|---|
| 8000x6000 in each mode | cover fills (top and bottom cropped), contain and center letterboxed in `#203040` with all four corners, fill an ellipse, tile two 1424x1068 copies; 155-213 ms each (497 ms the first, cold) |
| 300x120 in each mode | cover, contain and fill fill the screen (its ratio is close to the display's), center a 300x120 box in the middle, tile 300x120 repeats from the top left |
| EXIF 6 portrait, cover and contain | upright (red corner top left, text readable), contain pillarboxed |
| `wallpaper random all /sdcard/Pictures/WpTest contain` | a random picture of the folder, `contain` |
| `hyprctl hyprpaper wallpaper ",<file>,tile"` | set, `tile` |
| `wallpaper random zoom` | refused, logged with the list of modes |
| `wm size 1600x1000`, then `wm size reset` | refitted at 1600x1000 (131 ms), then at 2560x1068 |
| `hl.config({ wallpaper = { fit_mode = "center", color = "#402020" } })` appended to init.lua | after the reload the picture set without a mode is refitted `center` over `#402020`; `hyprctl getoption wallpaper.fit_mode` says `center`, set |

Writing init.lua from the host side of the test data's `media/` did not reach the container
(FUSE kept the old content), so the line went in with `waydroid shell -- tee -a`.

## Phase E on the full image (E11)

### The image

E11 built the five images Waydroid needs (`tools/aosp17-build.sh` with `STEPS="system.img
system_ext.img product.img vendor.img odm.img"`, build `eng.builder.20261122.1905`), packed them
(`tools/waydroid/aosp17-pack.sh`) and copied `system.img` and `vendor.img` into
`/var/lib/waydroid/images-aosp17/`. The Phase E test entries of the overlay (`PcSystemUI`,
`HyprLauncher`, `HyprTop`, `ExactCalculator`, `hyprctl`, `hyprtopd` with its `hyprtopd.rc`,
and E6's `libinputflinger.so`, identical to the image's) went to
`/var/lib/waydroid/overlay-phase-e-tests.20261122-1852/`; the overlay keeps only what
`aosp17-switch.sh` puts there and `vulkan.nvidia.so`. A first image
(`eng.builder.20261122.1833`) ran the check below; the ALT + Tab fix found there made the second
one, on which ALT + Tab and a short pass were run again.

### End-to-end check (2026-11-22)

The user's data boots the image to its lock screen (`RUNNING_LOCKED`: the credential is the
user's, so nothing past it was checked there); FORCE_STOP_PACKAGES and SET_WALLPAPER are
granted to the image's SystemUI and HyprLauncher without any package-cache step, `hyprtopd`
runs with its socket, `/system_ext/bin/hyprctl` is there. The steps ran on the test data
(`XDG_DATA_HOME=~/.local/share/waydroid-test`) with the image only, the example binds as
binds.lua (140 binds), keys with `input keycombination` and state read with `hyprctl` inside
the container.

| Step | Check | Result |
|---|---|---|
| E2 | `ALT + 3`, then `ALT + P` | workspace 3 active; HyprTop opens on workspace 5, created and followed |
| E8 | `ALT + SHIFT + C`, `ALT + P` | the calculator floating, HyprTop on 5, `hyprtopd` feeding it |
| E1 | `ALT + CTRL + Space` on the calculator, `ALT + 1` | pinned, carried to workspace 1; `hyprctl dispatch pin address:` unpins |
| E5 | `ALT + CTRL + S` on HyprTop, `ALT + S` twice | HyprTop on `special:special` (-99); the special workspace shown, then hidden |
| E3, E4 | `ALT + Tab` taps | focus between Settings and HyprTop (shown from the special workspace); on the second image Settings and Clock swap on each of four taps |
| E7 | `ALT + B` twice | the bar hidden, then shown |
| E10 | `ALT + SHIFT + equal`, `minus` | zoom 1.5 with the accessibility service turned on, then back to 1.0 |
| E9 | `ALT + CTRL + SHIFT + S`, `ALT + SHIFT + V` | a full screenshot saved (3 → 4 files), `clipboardhistory` dispatched |
| E11 | `ALT + F12`, `ALT + SHIFT + R`, `ALT + KP_Enter`, `ALT + CTRL + KP_Enter`, `ALT + SHIFT + Q`, `ALT + SHIFT + W` | music volume 5 → 6; init.lua reloaded; Termux tiled, then floating; force-stopped each time; `blue.png` as the wallpaper |
| E12 | `hyprctl version`, `workspaces`, `clients`, `-j activewindow`, `dispatch` | answers from the image's own `hyprctl` |

Not repeated here: E6's wheel binds (an injected wheel event cannot be sent with ALT held by
`input`), the volume and brightness dialogs and the input method switch (checked in "Host
functions (E11)").

Found and fixed: **ALT + Tab left an invisible window holding the keys.** `AltTabSwitcher`
removed its window only when `root.isAttachedToWindow`, which turns true at the next frame
after `addView`; a press released within that frame (`input keycombination`, or a loaded host)
left the full-screen `HyprAltTab` window up and focused, and the next press logged "has already
been added to the window manager". It now tracks its own `added` flag.

Also seen:

- The first start of the test data on the new image hung with SurfaceFlinger waiting for the
  composer HAL (`IComposer/default` never registered); stopping and starting the session again
  booted it. Not seen on the user's data or on later starts.
- `com.android.deskclock` crashes on the user's data with "Can't downgrade database from
  version 12 to 8" (data from a newer DeskClock); not a Phase E change.
- `hyprctl activeworkspace` (text form) answered `Invalid` right after boot and on the locked
  user data, where `-j` gives `{}`; passed on to E12.
- The example's two zoom binds warn that `repeating` is not supported (Known limits).

## Repeating key binds (E13)

The user's `binds.lua` (from the host's configuration) zooms with `ALT + SHIFT + equal` and
`ALT + SHIFT + minus` and `{ repeating = true }` (Hyprland's `binde`: holding the keys keeps
zooming). Key binds are InputManager custom gestures, and `KeyGestureController` matches them
on the first press only: the key repeats are consumed (the key is in its consumed set until
release) and reach neither the handler nor any window or monitor. So hyprlua warned
`repeating not supported, ignored` and each press zoomed once.

- **Framework** (`tools/patches/aosp17-input-hypr-repeat-binds.patch`, `frameworks/base`):
  `KeyGestureController` remembers the keys whose first press fired a custom gesture of a
  private type (`>= 0x10000`; AOSP's own types are below 100, so app launch shortcuts and
  Settings' shortcuts are untouched) and, on that key's release (whatever modifiers are still
  held, or a cancel), sends the gesture to its handler once more with the flag `1 << 17`.
- **Why not the dispatcher's own repeats:** sending each key repeat on (the first version of
  this patch) worked, but the input dispatcher resets its key repeat whenever an input filter
  is installed or removed (`setInputFilterEnabled` → `resetAndDropEverythingLocked`), and the
  first zoom step from 1.0 does exactly that (the zoom's accessibility service brings the
  magnifier's filter): holding `ALT + SHIFT + equal` zoomed once and stopped.
- **Timing in the shell:** `HyprKeybinds` fires a `repeating` bind on the press, then again
  after `ViewConfiguration.getKeyRepeatTimeout()` (400 ms) and every `getKeyRepeatDelay()`
  (50 ms) until the release arrives. A new press of any bind ends the repeat (as xkb's repeat
  follows the last key); a release that never comes (keyboard unplugged mid-press) stops it
  after 30 s.
- **Bind list:** a key bind carries its flag on the key as mouse binds do (`EQUAL/E`;
  `Bind.baseKey`, `Bind.repeating`). Any other bind still fires once per press. `hyprctl
  binds` reports `repeat: true` for them.
- **Lua:** `repeating` is accepted on key binds (no warning) and still warned on gesture binds;
  binding the same keys again without the flag replaces the repeating bind.

## Focus follows the mouse

Hyprland's `input:follow_mouse` (default 1): the window under the pointer becomes the focused,
active window as the pointer moves over it, with the key focus, the active border gradient and
a place at the front of the focus history (E3's ALT + arrows, `focuscurrentorlast`, ALT + Tab).
Options: docs/hypr-lua.md (`input.follow_mouse`, `follow_mouse_threshold`,
`follow_mouse_shrink`, `float_switch_override_focus`); the decision is plain Kotlin,
`hyprtile`'s `FollowMouse.kt` (host tests in `FollowMouseTest`, `FollowMouseLuaTest`).

### How

- `HyprMouse`'s gesture monitor (the spy window of the mouse binds) sees every hover move of
  the mouse and hands it to `HyprTileController.hoverMoved`; the app gets the hover as before.
- **Debounce:** the window under the pointer is looked up once the pointer has rested 60 ms, or
  250 ms after it started moving if it never rests. Sweeping across three windows focuses the
  one the pointer stops on, not each one on the way. A window already asked for is not asked
  again for 500 ms unless the focus moved meanwhile.
- **Focusing** is `ActivityTaskManager.setFocusedTask`, what WindowManager does for a tap on a
  window, so hovering and clicking go the same way: E3's history and the border follow
  through `FocusTransitionObserver` as they do for a click.
- **Hit test:** the active workspace's windows in the shell's stacking order (pinned, special,
  floating, then tiled; within a layer WindowManager's order), the topmost whose bounds hold the
  pointer. Gaps, the bar and the wallpaper focus nothing.

### Decisions

- **Hovering never changes what shows.** Focusing brings a window to the top of its layer
  (floating windows stay above tiled ones whatever is focused). A tiled window does not move
  visibly. A floating window that another floating window partly covers is not focused by
  hovering its visible part: that would raise it over the other, which a pointer passing by must
  not do. A click focuses and raises it, as before.
- **When hovering does nothing:** during a `bindm` drag or resize (and a touch drag); while
  HyprLauncher's launcher, overview or ALT + Tab switcher is open (the launcher reports them
  with `IHyprShell.setOverlay`, and they are forgotten when it reconnects); while the touch
  window menu is open; while the input method shows (focusing another window would close it,
  e.g. LatinIME's emoji palette under the pointer); while a `fullscreen 0` window is up; while
  zoomed (E10: pointer and window coordinates differ); on the lock screen; and when the focus is
  on something that is not a window of the active workspace (another display, an app outside
  the desk).
- **Special workspaces:** while one shows, only its windows and pinned windows are hovered; the
  dimmed windows behind it do not take the focus away from it.
- **Pinned windows** are the top layer and focus like any floating window. **Maximized** tiles
  (`fullscreen 1`) cover the tiles under them, so the pointer only ever finds the maximized one
  or a floating window above it.
- **Modes:** 1 as Hyprland. 0 and 2 both focus on click: Android sends pointer events (hover,
  wheel) to the window under the pointer whatever has the key focus, which is Hyprland's 2, so
  the two are the same here; `float_switch_override_focus` (1 by default) still focuses when the
  pointer crosses from a tiled to a floating window or back (2: onto any floating window).
  3 (pointer never moves the key focus) is half done: hovering never focuses, but
  WindowManager still focuses a window on click, which the shell cannot stop; hyprlua warns.
- **Threshold:** `follow_mouse_threshold` counts from where the pointer was at the first move
  after a focus change, so with a threshold a focus change by key (ALT + arrows) is not undone by
  a twitch of the mouse. With the default 0 it is, as in Hyprland.
- Only mouse hovers count (`SOURCE_MOUSE`); a stylus hovering does not focus.

### Checked on Waydroid (2026-11-23)

Test data, PcSystemUI and HyprLauncher from the working tree in the overlay; two tiles
(`portrait36` left, `portrait` right), Settings floating in the middle and the trading app
floating on the right. Hover moves injected as `SOURCE_MOUSE` `ACTION_HOVER_MOVE` with
`aosp-device/hypr/tools/touchinject` (`TouchInject hover 600,500 @400 2200,300~200`: jumps,
waits and glides); the focus read from `dumpsys window` (`mCurrentFocus`), the requests from
logcat (`HyprTile: hover focuses task N`).

| Check | Result |
|---|---|
| Pointer onto the left tile, then the right one | each takes the focus; bar title and active border follow |
| Glide across three windows in 200 ms | one request, for the window it stops on |
| Glide across two tiles over 1.5 s | two requests, about 500 ms apart |
| Tile → floating window → back to a tile | focus follows each way |
| Visible part of a floating window partly under another floating one | no focus (would raise it); after moving the upper one away, hovering it focuses |
| Launcher, then overview open, pointer over a tile | focus stays on the panel; after ESC hovering focuses again |
| Special workspace shown, pointer over the dimmed tile | focus stays on the special window; hidden again, hovering focuses the tile |
| Touch window menu open, pointer over the other tile | no focus change; menu closed, hovering focuses |
| Pinned floating window | hovering focuses it |
| `fullscreen 0` window, pointer moving over where other windows are | no request |
| `follow_mouse = 0` in init.lua (live) | tile → tile: nothing; tile → floating and back: focus (`float_switch_override_focus` 1) |
| `follow_mouse_threshold = 300` after a tap moved the focus away | 60 px of movement over the old window: nothing; 450 px: focus |

Not checked: the input method case (LatinIME's palette over another window), the zoom case,
`follow_mouse_shrink` (host tests only), the real PC. Seen while testing, also with
`follow_mouse = 3`: `focuswindow` / `movefocus` onto a tile, and sometimes a tap on one, left
`mCurrentFocus` on the previous window while a floating window was up; a WindowManager bug,
fixed in `aosp17-wm-pinned-focus.patch` ("Stacking and resizing tiles").

## Back at an app's root (2026-11-29)

Bug: pressing Back in some apps hid the window, and it could only be brought back from the
launcher. What Back at a task's root does depends on the app (seen on Waydroid):

| App | What happens |
|---|---|
| Termux (its root activity finishes) | TRANSIT_CLOSE: the task is gone, also from recents; a clean close |
| Settings (opts in to `OnBackInvokedCallback`) | nothing; the root page stays |
| Chromium (no opt-in, `moveTaskToBack`) | WindowManager hands the back to Shell (`onBackOnTaskRoot`); with `enable_back_navigation_desktop_app_no_minimize` Shell minimizes the task into its desk's minimization root. A TRANSIT_TO_BACK request is minimized too (`handleTaskClosing`) |
| TCInvest | ignores Back on its login page (logged in not tried) |

A minimized window stayed in the shell's state (`taskMinimized`), the bar (dimmed icon) and
ALT + Tab (dimmed), but on Waydroid the host keeps `ALT + TAB`, and the overview drew it at its
last bounds behind the windows that took its tile: invisible and not clickable. Its tile
closed, and every sync then asked WindowManager to put the task in the floating layer
(`setAlwaysOnTop`); the task info never caught up, so each sync asked again, ten
transitions a second, also after the window came back.

Decision: a window Back sends away while its task lives is **minimized**, as Shell does: the
app keeps its state (Chromium's tabs), and Hyprland has no minimize of its own to follow. It
stays listed in the bar, ALT + Tab and the overview, and selecting it brings it back
(`focuswindow`: unminimized, tiled again, focused). Apps that finish their root close as before.

- The overview draws a workspace's minimized windows in a row along the bottom of its cell,
  above the other windows, each from its last snapshot in its window's shape (hyprtile's
  `minimizedShelf`, host tests in `OverviewTest`); click or Enter brings one back.
- `HyprTileController` leaves minimized tasks' layer alone and asks for an always-on-top state
  once until the task info shows it (`layerAsked`).

Checked on Waydroid (test data, PcSystemUI and HyprLauncher in the overlay): Chromium tiled
next to Files and Settings, Back until its root: minimized (`hyprctl clients`: `hidden: 1`), no
`setAlwaysOnTop` transitions after it; the overview shows it at the bottom of workspace 1's
cell; a click brings it back into a tile with the focus.

Checked on the gts7l tablet (build of 2026-11-30 from 5ac8a1d, user data): Google Chrome 158 and
Brave opt in to `OnBackInvokedCallback` (`Task root back pressed ... isOptInOnBackInvoked=true`),
so Back at their new tab page does nothing and the window stays, as Settings does; no
`setAlwaysOnTop` transitions repeated after it (25 transitions in total, all from launches).
Where Winds Meet (1.16.8) opts in too: Back at its title screen does nothing, the window
stays tiled and focused, no transition follows.
Fullscreen (`SUPER + F`) it quit on Back instead: out of its desk the task is a root task of
its own that nothing intercepts, so WindowManager's default asked the activity to finish
(`wm_finish_activity ... app-request`); its process exited and ALT + Tab had nothing to show.

**Back always minimizes (2026-11-30).** Hyprland keeps a window until it is closed, so Back
at an app's root now minimizes the window for every app, opt-in or not:

- `tools/patches/aosp17-shell-back-root-interceptor.patch` gives `ShellTaskOrganizer` a
  `BackOnTaskRootInterceptor` that sees `onBackOnTaskRoot` before the task's listener.
- `HyprTileController` sets it; hyprtile's `backAtRoot` (host tests in `BackAtRootTest`)
  decides: a desk window of an app that opts in is minimized (`minimizeTask`), the others
  stay with Shell (it minimizes them); a window `fullscreen 0` took out of its desk
  intercepts Back on its root (`setInterceptBackPressedOnTaskRoot` when it goes fullscreen),
  goes back to its workspace (`moveTaskToDesk`) and is minimized there once it arrived.
  A fullscreen task that is no longer ours drops the intercept and gets Android's Back.
- An app's own `moveTaskToBack` and tiling off keep Shell's and Android's behaviour.

Checked on the gts7l tablet (build of 2026-11-30 10:17, user data), Where Winds Meet: Back at
its title screen tiled: `back on root of task 399: minimize`, `hyprctl clients` shows it
`hidden: 1` on workspace 1, `focuswindow` brings it back; `fullscreen 0` then Back:
`minimize on workspace 1`, the process lives (same pid), the window is `hidden: 1` on
workspace 1 and the workspace shows empty; no repeated transitions.

## As built

| Piece | Where | Process | What it does |
|---|---|---|---|
| `PcSystemUI` | `aosp-device/hypr/PcSystemUI/` (system_ext, privileged, platform key, `overrides: ["SystemUI"]`) | SystemUI | SystemUI with its own root component, `PcWMComponent` and `PcWMShellModule` (CarSystemUI's pattern); creates the controllers below at ShellInit |
| `HyprTileController` | `PcSystemUI/.../wmshell/` | SystemUI | the newest Shell transition handler and an observer: tiles desktop tasks per desk, dispatchers, workspaces, rules, config from `IHyprShell` |
| `HyprKeybinds`, `HyprSnapHandler` | same | SystemUI | binds as InputManager custom key gestures with private types (E13: `repeating` binds also need `tools/patches/aosp17-input-hypr-repeat-binds.patch` in `frameworks/base`); Shell's snap/desk gestures and drag-to-snap routed to hyprtile |
| `HyprDecorations`, `HyprAnimator`, `HyprMouse`, `HyprStyleProps` | same | SystemUI | `WindowDecorStyle` (the one Shell patch, `tools/patches/aosp17-shell-decor-style.patch`): no caption on tiles, corners, opacity, gradient borders; bezier animations on transition leashes; mouse binds (E6: wheel binds also need `tools/patches/aosp17-input-hypr-wheel-binds.patch` in `frameworks/native`) and the hover moves of focus follows the mouse |
| `HyprTouch`, `HyprWindowMenu` | same | SystemUI | touch gestures as binds, the window menu |
| `HyprShell` | same | SystemUI | `IHyprShell` as a Shell external interface, handed to the recents provider |
| `HyprZoom`, `HyprZoomService` | same | SystemUI | the `zoom` dispatcher and `cursor.zoom_factor`: full-screen magnification around the pointer through an accessibility service enabled only while zoomed (E10) |
| `HyprHostActions` | `PcSystemUI/.../hypr/` | SystemUI | E11's host functions: injected volume, brightness, media and input-method keys, display modes, `forcekillactive`, `execr` (E12) |
| `HyprSystemActions`, `HyprClipboard`, `HyprIpc` | `PcSystemUI/.../hypr/`, `.../wmshell/` | SystemUI | E9's clipboard history, translate, screenshots, lock and user switcher; E12's Hyprland IPC sockets (docs/hypr-ipc.md) |
| `hyprtile` | `aosp-device/hypr/hyprtile/` (plain Kotlin, 70 host tests) | (library) | dwindle, master, gaps, rules, binds, gestures, colours, beziers, fuzzy matching |
| `HyprLauncher` | `aosp-device/hypr/HyprLauncher/` (system_ext, privileged, platform key, overrides Launcher3) | its own | HOME, recents provider (`QUICKSTEP_SERVICE`), bar, app launcher, overview, Alt+Tab, notifications and the error strip |
| `AltTabSwitcher`, `Wallpapers` | `HyprLauncher/src/...` | HyprLauncher | E4's ALT + Tab switcher; E11's wallpaper (random or one file, fitted to the display: `hyprtile/.../Wallpaper.kt`) |
| `HyprTop` + `hyprtopd`, `ExactCalculator` | `aosp-device/hypr/HyprTop/`, LineageOS's calculator from source | their own | E8's btop-like monitor (process table from the Rust daemon) and the calculator |
| `hyprctl` | `aosp-device/hypr/hyprctl/` (Rust, `/system_ext/bin`) | | E12's client for the IPC sockets |
| `hyprlua` | `aosp-device/hypr/hyprlua/` (Lua 5.4 from `external/lua`, JNI, 25 host tests) | HyprLauncher | `init.lua` with Hyprland 0.57's Lua API subset → the configuration Bundle; hooks, timers, bar modules |
| `hyprshell-aidl` | `aosp-device/hypr/hyprshell-aidl/` | | `IHyprShell`, `IHyprShellListener` |
| `hypr_overlay_frameworks_base_core` | `aosp-device/hypr/rro/` (vendor) | | recents component, no status bar height, no taskbar height |
| `hypr.mk` | `aosp-device/hypr/` | | adds the above, drops Smart Dock |

Changes outside `aosp-device/`: one Shell patch (`WindowDecorStyle`, applied to
`aosp/frameworks/base` and built into the `PcSystemUI` APK only) and, since E6 and E13, two
small input patches in the system image (wheel binds in `frameworks/native`'s dispatcher,
the key release of repeating binds in `frameworks/base`'s `KeyGestureController`).

## Known limits

Collected from D1-D7 (details in each sub-phase's section):

- **Tiling.** An app's minimum size wins over its tile (it can overlap its neighbour); a
  window the user drags or resizes keeps its bounds until the next layout change; the first
  window of a desk is placed by the observer just after Shell placed it, with Shell's
  animation.
- **Workspaces.** No groups, `pseudo` or submaps; binds are installed for user 0 only (E2
  gave desks workspace numbers, made on demand and removed when empty; E5 added special
  workspaces).
- **Decoration and animation.** The border is drawn inside the window and does not animate;
  mouse and touch resizes land on release, not live; Shell-started closes and minimizes keep
  Shell's animation.
- **Launcher.** The overview is static while open (no window drag between workspaces); the
  bar has no status icons (battery, network: in the shade); bar, panels and touch gestures are
  on the default display only; events come from 50 ms state pushes, so two changes in that
  time merge.
- **Lua.** No spring curves, submaps, groups, layer rules or plugins; a
  window rule's workspace applies once, after the window opened.
- **Touch.** Checked only with injected events (no touchscreen on the host); workspace swipes
  are discrete.
- **Waydroid.** `ALT + TAB` belongs to the host; SUPER needs the host submap above and loses
  the keys AOSP keeps; the host's game pad reaches Android; the user's own data was checked
  up to its lock screen only (its credential is the user's).
- **Not checked:** Cuttlefish at 2560x1080/160 after D0, the real PC with the stick (the
  stick was not updated in Phase D), CDD/CTS expectations for desktop windowing.

Added by Phase E (details in each section):

- **Pin (E1).** A pinned window carried to another desk is not drawn there, and key focus
  stays with it (needs a WindowManager patch).
- **Binds.** Custom key gestures fire on the first key down only: no `repeating` binds
  (`ALT + F12` held steps once; the example's zoom binds warn). InputManager refuses custom
  binds on the volume and media keys, which Android handles itself.
- **Host functions (E11).** Brightness moves Android's setting but not a desktop monitor
  (no backlight); display modes are unchecked with an external display (Waydroid has one);
  one wallpaper for every workspace; no fingerprint.
- **ALT + Tab (E4).** The first press cannot go backwards; `ALT + <key>` binds still run
  while the strip is up.
- **Back at an app's root.** Apps that do not opt in to predictive back are minimized, not
  closed (Shell's behaviour, kept on purpose: "Back at an app's root"); they come back from
  the overview's bottom row, the bar or ALT + Tab.
- **Real PC.** Phase E ran on Waydroid only: SELinux enforcing (hyprtopd's domain, the IPC
  sockets) and the stick are unchecked.

## Waydroid notes

- Waydroid overlay-mounts `/var/lib/waydroid/overlay` on the rootfs and `/vendor`, so a new
  `PcSystemUI` or `HyprLauncher` APK can be tried without repacking the image (D1-D6): the APK
  under `overlay/system_ext/priv-app/<name>/`, overlayfs whiteouts (`mknod c 0 0`) to hide the
  image's `SystemUI`, `Launcher3QuickStep` or `SmartDock`. Remove such entries again once the
  image has the new code (D7 did), or they shadow it.
- The user allowed Waydroid for every Phase D step (2026-11-21) and made it the test target in
  place of Cuttlefish (`tools/waydroid/container-guard.sh check` first).
- init.lua lives in the container's shared storage (`/sdcard/Documents/hypr/`); write it with
  `cat init.lua | sudo waydroid shell -- sh -c 'cat > /sdcard/Documents/hypr/init.lua'`
  (redirecting the file into `waydroid shell` makes it root-owned). Write through
  `/sdcard` (`/storage/emulated/0`), never `/data/media/0`: a write to the lower directory
  bypasses FUSE, and the launcher keeps reading the old content from FUSE's cache, even after
  a restart (seen in E7: 5548 bytes through `/storage`, 5961 in `/data/media`).
- `waydroid shell` (lxc-attach) makes its stdout and stderr root-owned when they are files:
  pipe its output (`... </dev/null 2>&1 | cat`) when a tool captures it to a file.
- The host's Hyprland tiles the Waydroid window too; move it alone onto a workspace
  (`hyprctl dispatch 'hl.dsp.window.move({ workspace = 4, follow = false, window =
  "address:0x..." })'`) to get the full 2538x1058.
- Remove the passed-through game pad inside the container before tests
  (`sudo waydroid shell -- rm -f /dev/input/event7 /dev/input/js0`; the host's node is
  untouched, a reconnect brings it back).

## Other devices

Google offers no supported way to replace SystemUI on someone else's device. Installing on
another AOSP 17 build needs that build's platform key (some Waydroid images use the public
test keys: check `ro.build.tags` and `framework-res.apk`'s certificate) and a `PcSystemUI`
built from the same AOSP revision. A runtime-hook port (LSPosed) is possible if `hyprtile`
keeps its hook points into Shell few and small, but it is outside Google's guidelines and not
planned.

## Open questions and risks

- ~~Which Shell classes `PcWMShellModule` can replace without touching `frameworks/base`~~:
  answered in "Shell extension points (D0)".
- ~~How Shell's own snapping, tiling and drag-to-desktop interact with `hyprtile`~~: snapping
  and its two-window tiling are routed to hyprtile ("Workspaces and keybinds (D2)").
- ~~Quickstep's recents interfaces are large~~: HyprLauncher implements the few
  `ILauncherProxy` calls a desktop needs ("`HyprLauncher` (D4)").
- CDD and CTS expectations for desktop windowing (configuration changes, insets, multi-window
  callbacks) were not checked yet. Tiling must go through Shell transitions, not shortcuts.
