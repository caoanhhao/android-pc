# On-screen keyboard: convertible-laptop behaviour

The user's request (2026-12-02): when a text field is tapped or clicked and no physical keyboard
is connected, the on-screen keyboard (LatinIME) opens. With a physical keyboard it stays hidden,
and a long press on the field offers an extra item that opens it for that field.

Patches:

- [tools/patches/aosp17-ime-show-with-hard-keyboard.patch](../tools/patches/aosp17-ime-show-with-hard-keyboard.patch)
  (`frameworks/base`): `InputMethodService`, `Editor`, `TextView`, `ActionModeController`,
  `DisplayContent`, `InputManagerService`, `InputManagerCallback`.
- [tools/patches/aosp17-latinime-show-with-hard-keyboard.patch](../tools/patches/aosp17-latinime-show-with-hard-keyboard.patch)
  (`packages/inputmethods/LatinIME`): `LatinIME`, `KeyboardSwitcher`.

Apply them to the `aosp/` tree as the other patches:

```bash
git -C aosp/frameworks/base apply ../../tools/patches/aosp17-ime-show-with-hard-keyboard.patch
git -C aosp/packages/inputmethods/LatinIME apply ../../../tools/patches/aosp17-latinime-show-with-hard-keyboard.patch
```

## Why the keyboard did not open

AOSP decides in two places, both keyed on one bit of the configuration:

1. `DisplayContent.computeScreenConfiguration` sets `Configuration.keyboard` to
   `KEYBOARD_QWERTY` as soon as one input device that is not virtual (`isVirtual()`, device id
   -1 only) has `KEYBOARD_TYPE_ALPHABETIC`. Internal or external does not matter: an internal
   keyboard is "hidden" only through the lid switch (`PhoneWindowManager.adjustConfigurationLw`,
   `config_lidKeyboardAccessibility`), which neither target has.
2. `InputMethodService.onEvaluateInputViewShown()` returns false while
   `keyboard != KEYBOARD_NOKEYS && hardKeyboardHidden != HARDKEYBOARDHIDDEN_YES`, unless
   `Settings.Secure.SHOW_IME_WITH_HARD_KEYBOARD` is on. Every show request then fails in the
   IME process (`onShowInputRequested`), whatever the app asked. Since AOSP 15 the show flags
   no longer reach the IME at all (`IInputMethod.showSoftInput(statsToken)`; the IME always
   gets `SHOW_EXPLICIT`), and `InputMethodManager.showSoftInput` ignores `SHOW_FORCED`.

LatinIME adds a third check: `KeyboardSwitcher.isImeSuppressedByHardwareKeyboard` sets its
keyboard frame to `GONE` when the configuration has a hardware keyboard and the keyboard view
is not shown yet, which is always the case in `onStartInputView`. So even with
`SHOW_IME_WITH_HARD_KEYBOARD` on, LatinIME's window opened without keys.

Nothing else in the path is desktop-specific: `ImeVisibilityStateComputer` and
`InputMethodManagerService` have no freeform or desktop rule, PcSystemUI and HyprTouch do not
touch IME visibility, and `aosp17-input-mouse-as-touch.patch` makes a click reach `TextView`
as a tap, so `TextView.onTouchEvent` calls `showSoftInput` as for a finger.

What counts as a keyboard on each target:

- **Waydroid (`aosp_pc_x86_64`):** EventHub opens Waydroid's FIFO
  `/dev/input/wl_keyboard_events` as `wayland_keyboard` (classes KEYBOARD, ALPHAKEY, DPAD;
  docs/waydroid-aosp17.md). It exists for the whole session and stands for the host's Wayland
  seat, which on this PC always has a keyboard. So Waydroid always runs in the "physical
  keyboard" case: the keyboard stays hidden and the menu item is offered. That is correct for a
  desktop, not a bug.
- **Galaxy Tab S7 LTE (`aosp_gts7l`):** checked on the tablet (build
  `eng.caoanh.20261202.1656`, `dumpsys input`, `getevent -lp`). The kernel's
  `samsung-stm32-pogo` driver (kernel patches 0048, 0062) registers "Samsung Book Cover
  Keyboard", "Samsung Book Cover Touchpad" and "Samsung Book Cover Tablet Mode Switch" at probe
  and keeps them while the cover is detached; InputReader merges the three (same sysfs parent,
  `9-002a`) into one internal device with `KeyboardType: 2` (alphabetic). Attach and detach are
  reported only as `SW_TABLET_MODE` (1 = detached) and the cover closing over the screen as
  `SW_LID`. So the configuration always had a hardware keyboard and LatinIME never opened.
  gpio-keys, the PMIC power and volume keys and the Wacom pen are `KeyboardType: 1` (not
  alphabetic) and never counted. A paired Bluetooth keyboard (`MeetionKB1 Keyboard`, docs/gts7l.md
  "Keyboards and mice") is external and alphabetic.

The fix keys on the switch a convertible's driver already reports: while `SW_TABLET_MODE` is on,
`DisplayContent.computeScreenConfiguration` counts only external alphabetic keyboards (USB,
Bluetooth); internal ones (the Book Cover, a convertible laptop's built-in keyboard) are folded
away or detached. `InputManagerService` handled `SW_TABLET_MODE` only for its tablet-mode
listeners, and the configuration was recomputed only when the input devices changed, so the
switch now also calls a new `WindowManagerCallbacks.notifyTabletModeChanged`, which
`InputManagerCallback` implements by sending every display a new configuration. A device
without the switch (Waydroid, a desktop PC) reads it as off and keeps the stock rule. A cover
folded behind the tablet reads like an opened one (the keyboard's hall payload is the same),
so it still counts as a keyboard.

One case was wrong on both: a keyboard turned off through `InputManager#disableInputDevice`
still counted, since `computeScreenConfiguration` skips only virtual devices. The patch skips
disabled devices too, as `WindowManagerService.onInputDevicesChanged` (its "mouse or keyboard
connected" check) already does. This is also how the
"no keyboard" case is tested on Waydroid (below).

## The "Show on-screen keyboard" item

### Mechanism

```
long press / right click on an EditText
  └─ Editor: "Show on-screen keyboard" (only with a hardware keyboard and the IME hidden)
       └─ InputMethodManager.sendAppPrivateCommand(view, ACTION_PC_SHOW_WITH_HARD_KEYBOARD)
            └─ IME process, InputMethodService.InputMethodSessionImpl.appPrivateCommand
                 ├─ mPcShowWithHardKeyboard = true   (until doFinishInput)
                 └─ requestShowSelf(0)  ─►  IMMS  ─►  showSoftInput  ─►  onEvaluateInputViewShown() == true
       └─ InputMethodManager.showSoftInput(view, 0)
```

- **`InputMethodService` (base class of every IME).** A new hidden app private command,
  `android.pc.inputmethod.SHOW_WITH_HARD_KEYBOARD`, is consumed by the base class before
  `onAppPrivateCommand`. It sets a per-input flag that `onEvaluateInputViewShown()` and the
  hard-keyboard check of `onShowInputRequested` treat like `SHOW_IME_WITH_HARD_KEYBOARD`, and
  then the IME asks to be shown itself. The app's own `showSoftInput` and the private command
  travel on different binders, so the show request may reach the IME first and be refused;
  `requestShowSelf` makes the order irrelevant. The flag is cleared in `doFinishInput`: when
  the field loses focus or another field starts input. A restart of the same field
  (`restartInput`) keeps it, and so does hiding the keyboard with Back: the next tap on the same
  field opens it again. Any app can send the command, but it only reaches the IME session of its
  own focused field. When the IME window is already up without its input view (LatinIME's
  keyless window; IMMS then counts the IME as shown and drops new show requests), the command
  rebuilds the IME's views as for a configuration change (`resetStateForNewConfiguration`), so
  the IME evaluates again and shows its keys.
- **`Editor` / `TextView`.** The item is added to the floating text toolbar (the long-press
  insertion menu, with Paste and Select all, and the selection menu, after Paste as plain text)
  and to the right-click context menu (`Editor.onCreateContextMenu`, what a mouse gets). It is
  offered only when the view is editable, `showSoftInputOnFocus` is on, the configuration has a
  hardware keyboard that is not hidden. It does not look at the IME inset: with a hardware
  keyboard LatinIME still opens its window with the keys gone, so the inset is visible with no
  keys (the first version hid the item then, which is why it never showed on the tablet). Its id is a
  constant (`TextView.ID_PC_SHOW_SOFT_INPUT`), not a resource, and the title is English or
  Vietnamese from the locale in code: a new `framework-res` string would renumber the private
  resources that platform apps (Settings, SystemUI, PcSystemUI) inline as constants, which
  breaks every APK built against the old `framework-res` (the overlay-style testing below, and
  any prebuilt platform app).
- **`ActionModeController` (fields that are not `TextView`s).** Chromium (Brave, Chrome,
  WebView) draws web page fields itself and starts its own floating text menu with
  `View.startActionMode(callback, TYPE_FLOATING)` on its container view. Every such request
  goes through `DecorView` to `ActionModeController.startActionMode`, which wraps the app's
  callback (`ActionModeCallback2Wrapper`). For a floating mode whose originating view is not a
  `TextView`, the wrapper adds the same item after the app's `onCreateActionMode` and
  `onPrepareActionMode` (Chromium rebuilds its menu there), when the view has focus, says it
  is a text editor (`onCheckIsTextEditor()`, true in Chromium while a web field is focused)
  and the configuration has a hardware keyboard. The wrapper handles the click itself (the app
  never sees the item): the private command and `showSoftInput` on the originating view,
  which is the view that serves Chromium's input connection, then it closes the menu. Apps
  whose fields use a primary (action bar) mode or no `ActionMode` at all (Compose's own
  toolbar, games) still get nothing.
- **LatinIME.** `KeyboardSwitcher.isImeSuppressedByHardwareKeyboard` no longer hides the
  keyboard frame when `InputMethodService.onEvaluateInputViewShown()` (the base class's answer,
  through the new public `LatinIME.isSoftKeyboardWantedWithHardwareKeyboard()`) says the user
  wants the soft keyboard. LatinIME builds against the public SDK, so it cannot call the hidden
  `InputMethodService.isPcShowWithHardKeyboard()`; the public method covers the flag and the
  system setting alike. Side effect, intended: `SHOW_IME_WITH_HARD_KEYBOARD` ("Use on-screen
  keyboard" under Settings > System > Keyboard > Physical keyboard) now shows LatinIME's keys
  too, as its description says.

### Routes considered

| Route | Works in | Against |
|---|---|---|
| **Item in TextView/Editor's text menus (chosen)** | every app whose fields are `EditText`/`TextView` (Settings, Contacts, Messages, most Java/Kotlin View apps, `AppCompatEditText`, Material `TextInputEditText`), the long press and the right click | not Chromium/WebView, not Compose, not games with their own fields |
| **Item in any floating ActionMode of a focused text editor (chosen, with the above)** | Chromium/WebView web fields (Brave, Chrome, in-app browsers) | only where the app opens a floating text menu: Chromium opens none on a long press in an empty field with nothing to paste |
| `ACTION_PROCESS_TEXT` activity ("Show on-screen keyboard" as a text-processing app) | TextView, Chromium/WebView, Compose 1.8+ (all list process-text activities) | offered only with a selection, not on the empty-field long press; starting an activity takes the focus from the field, so the field's input session ends before the keyboard could be shown for it |
| PcSystemUI/HyprTouch long press on an editable view | any app | the shell sees touches (input monitor) but not views: it would need an accessibility service bound all the time (apps change behaviour when one is on) to know that the long press hit an editable node, plus a popup that must not take focus |
| IME switcher (nav bar button / `showInputMethodPicker`) | any app | not a long press; PcSystemUI has no navigation bar, and the picker's "Use on-screen keyboard" switch is the global setting |
| `Settings.Secure.SHOW_IME_WITH_HARD_KEYBOARD` toggled per field | any app | a global setting flipped behind the user's back; the IME reads it asynchronously (ContentObserver), and a crash leaves it on |

The chosen route is the only one that is per field, needs no new permission or always-on
service, and keeps the IME API unchanged for IMEs other than LatinIME (Gboard and others get
the base-class flag; whether they also hide their own keyboard frame is up to them).

For fields outside `TextView` the base-class command is reusable: Chromium or a Compose app
could send the same private command. A ROM-wide trigger that does not depend on the app's menu
(a keybind, or a keyboard button in PcSystemUI's bar while a field is focused and the IME is
hidden) would need an IMMS entry point to reach the focused editor's IME session from the
system side; it is a possible follow-up.

## Verification

gts7l, build `eng.caoanh.20261202.2242` (main e0df69a), checked by the user on 2026-12-03:

- Book Cover detached: a tap on a field opens LatinIME with its keys, on the lock screen too.
- Book Cover attached: a tap leaves the keyboard hidden; a long press on a field, empty or
  not, offers "Show on-screen keyboard", which opens LatinIME with its keys.

- Brave: the item is offered in the address bar (`UrlBar` is an Android `EditText`), not in
  web page fields (Chromium's own floating menu). Hence the `ActionModeController` part.

gts7l, test build `eng.caoanh.20261203.0030` (the `ActionModeController` part), checked over adb
on 2026-12-03 with the cover detached and a USB keyboard emulated through `/system/bin/uinput`
(`"bus":"usb"`, so it counts as an external alphabetic keyboard; the configuration turned
`qwerty`):

- Brave, google.com's search field (a web page field): a long press on the text shows Cut,
  Copy, Paste, Select all, "Show on-screen keyboard"; a long press beside the text (no
  selection) shows Paste, Select all and the item. Choosing it opens LatinIME with its keys
  (logcat: `ActionMode: android-pc: show on-screen keyboard for ...`, then the
  `InputMethodService` line). A later tap on the same field opens the keys again.
- Known rough edges: in the first run Brave hid the keyboard about 0.3 s after it opened
  (a `hideSoftInput` from Brave; not seen again in the next runs, cause not found). After
  Escape presses that hid the IME window while IMMS and the app still counted it as shown,
  choosing the item did nothing (both show requests were cancelled as already visible); a tap
  on the field brought the keys back.

Not covered: Compose fields. Not run yet on Waydroid (the "no keyboard" case there needs
`wayland_keyboard` disabled with `service call input 5 i32 <device id>`).
