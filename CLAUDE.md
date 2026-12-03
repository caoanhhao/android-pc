# android-pc

Plan: `PLAN.md` (AOSP 17 on a real x86_64 PC, Rust HALs).

## Rules: `tools/dev.sh`, enforced by hooks

Builds, VMs, the USB stick, the tablet and releases go through `tools/dev.sh`
(`tools/dev.sh help`); the host hangs or loses data otherwise (degraded i7-13700K,
docs/aosp-build.md "Flaky host"). Hooks in `.claude/settings.json` enforce it:

- Session start (`main-sync.sh`): merges main, prints `tools/dev.sh status`.
- Every Bash / Terminal-panel command (`guard.sh`) is denied, with the command to use instead,
  when it builds outside `tools/dev.sh` (`m`, `limited-build.sh`, `aosp17-build.sh`,
  `gts7l-*.sh` builds and flashes), uses `-j` over 8, a bare `-j` or the P-cores 0-7, starts a
  VM directly, updates or `dd`s the USB stick, starts Waydroid without the container guard or
  enables its service, publishes a release, or runs `sudo` in Bash. A commit whose diff adds an
  e-mail address other than caoanhhao2@gmail.com asks the user.

What the hooks cannot check:

- Before a commit: `tools/dev.sh check`. Merge into main only with `tools/dev.sh merge`, run in
  the background; it is done only at `booted: build ... (main <sha>)`: report that line or the
  error, and if your merge broke the tablet, fix main now. Leaving a branch unmerged:
  `tools/dev.sh end`.
- `aosp/` is shared: a change there is a patch in `tools/patches/` plus its line in
  `tools/patches/aosp17-projects.tsv`, in the same commit. Never stop another session's VM or
  build, never revert its patches.
- `tools/dev.sh usb` and `tools/dev.sh release pack` ask for the sudo password: type them in the
  Terminal panel (`run_in_terminal`), the user enters it; read the tab to the end. For the stick,
  report `Read back and compared: OK` or the error; if an in-place update is impossible (layout or
  AVB key change, lower patch level), stop and explain first.
- Start Waydroid only for AOSP 17 work the user asked for (docs/waydroid-aosp17.md).
