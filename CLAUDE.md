# android-pc

Plan: `PLAN.md` (AOSP 17 on a real x86_64 PC, Rust HALs).

## Rules: use `tools/dev.sh`

Git, build, VM, USB-stick, tablet and release rules are commands in `tools/dev.sh`
(`tools/dev.sh help`). Use it instead of calling the underlying scripts or `m` by hand; a
refusal from it is the rule, so follow what it says. The host hangs or loses data otherwise
(degraded i7-13700K, docs/aosp-build.md "Flaky host").

| When | Run |
|---|---|
| Session start, before any build | `tools/dev.sh status`, `tools/dev.sh sync` |
| Any build (one at a time, E-cores, `-j8` max) | `tools/dev.sh build CMD...`, PC images: `tools/dev.sh aosp [STEP...]` |
| Before a commit | `tools/dev.sh check` (e-mails in the diff, untracked files, aosp/ patches not in git) |
| Merge into main | `tools/dev.sh merge` in the background; done only at `booted: build ... (main <sha>)`, report that line or the error |
| Leaving a branch unmerged | `tools/dev.sh end` |
| Test build on the tablet | `tools/dev.sh tablet test` |
| QEMU | `tools/dev.sh vm` (one VM at a time across sessions; quit it when the test is done) |
| USB stick update | `tools/dev.sh usb NEW.img` typed in the Terminal panel (`run_in_terminal`), no `sudo`; the user enters the password; report `Read back and compared: OK` or the error |
| GitHub release | `tools/dev.sh release [STEP]`; `pack` in the Terminal panel (sudo); the draft is the user's to publish |

Also:

- **aosp/ is shared by all sessions:** a change there is a patch in `tools/patches/` with its
  line in `tools/patches/aosp17-projects.tsv`, in the same commit. Kernel, firmware, Mesa and
  recovery come only from their `tools/gts7l-*.sh`. The tablet always runs main (docs/gts7l.md
  §36); if your merge breaks it, fix main now.
- **Never start Waydroid** (`session start`, `show-full-ui`, container service, `init`) without
  the user's OK for that run: an AOSP 17 container shut down host `/` twice
  (docs/waydroid-aosp17.md). `waydroid-container.service` stays disabled.
- **USB stick:** never a whole-image `dd` or anything that wipes userdata. If an in-place update
  is impossible (layout/AVB key change, lower patch level), stop and explain first.
- **Other sessions' work:** never stop another session's VM or build, never revert its patches.
