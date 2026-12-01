# android-pc

Plan: `PLAN.md` (AOSP 17 on a real x86_64 PC, Rust HALs).

## Git

- Before editing any file, pull `main`: `git pull --ff-only origin main` (in a
  worktree branch: `git fetch origin main && git merge origin/main main`). Resolve
  conflicts first, then edit. Enforced by `.claude/hooks/main-sync.sh` (SessionStart
  and PreToolUse on Edit/Write/NotebookEdit; fetches origin only when another local
  branch moved).

## Builds (the machine hangs otherwise)

- Merge `main` before building.
- **One build at a time** across all sessions. First check:
  `pgrep -af 'soong_ui|ninja|cargo|rustc|gradle'`.
- Heavy builds go through `tools/limited-build.sh <cmd>`: `taskset` to E-cores 8-15,
  20 GB RAM cap, nice 10, low I/O, stops below 10 GB free on `/`. Use `-j8` or less,
  never a bare `-j`. Never use P-cores 0-7 (degraded i7-13700K froze/oopsed the host,
  docs/aosp-build.md "Flaky host"). `AllowedCPUs` does nothing here; use `taskset`.
- AOSP: `SOONG_GOMEMLIMIT=14GiB SOONG_INCREMENTAL_ANALYSIS=false` (defaults in
  `tools/aosp17-build.sh`; set them for a bare `m`), else Soong is OOM-killed.
- Build the smallest targets (one module or image at a time: `m <module>`, then
  `systemimage`, `vendorimage`, ...; no full `m`); check free disk between steps.

## VMs (Cuttlefish/QEMU hang the machine)

- **One VM at a time** (Cuttlefish *or* QEMU) across all sessions. If one runs, wait;
  never start a second, never stop another session's VM.
- Start VMs only via `tools/run-qemu-aosp17-usb.sh`; it sources `tools/vm-wait.sh`
  (lock + wait for no `qemu-system`/`crosvm`/`run_cvd`). New launchers must source it too
  and keep the E-core 12-15 pinning and memory cap.
- Max 8 vCPUs, 4 GB guest RAM. Over 4 vCPUs needs `CPUS=8 VM_CPUS=8-15`, so no build
  at the same time.
- Quit the VM as soon as the test is done.

## Waydroid (an AOSP 17 container shut down the host)

- **Never start Waydroid** (`session start`, `show-full-ui`, container service,
  `init`) without the user's explicit OK for that run. `waydroid-container.service`
  stays disabled.
- Why: on early failure, init's shutdown ran `EXT4_IOC_SHUTDOWN` on `/data`, a bind
  mount of host `/` (container keeps `sys_admin`), shutting down host `/` (2026-11-18,
  twice). Waydroid images must first patch init/vold to never issue fs-shutdown ioctls
  or touch host mounts (docs/waydroid-aosp17.md).

## USB stick (keep the user's data)

- Update **only** with `tools/update-usb-aosp17.sh`: rewrites esp, vbmeta*, boot,
  init_boot, vendor_boot, super; keeps userdata, metadata, misc, frp, pclog and the
  partition table.
- The session runs it itself, **without `sudo`** (it asks for the password): confirm with
  `lsblk -o NAME,SIZE,MODEL,TRAN` that `/dev/sdX` is the SanDisk stick, then type
  `tools/update-usb-aosp17.sh --yes NEW.img /dev/sdX` in the Terminal panel
  (`run_in_terminal`, not Bash); the user enters the password. Read the tab to the end;
  report `Read back and compared: OK` or the error.
- Never offer a whole-image `dd` or anything that wipes userdata. If an in-place update
  is impossible (layout/AVB key change, lower patch level), stop and explain before
  suggesting a reflash.
- Each build needs a fresh build number and must not lower the security patch level or
  AVB rollback index.
