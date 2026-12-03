# android-pc

Plan: `PLAN.md` (AOSP 17 on a real x86_64 PC, Rust HALs).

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

## Tablet (gts7l): it always runs main, complete

Test builds may lack things; main may not. docs/gts7l.md §36.

- **Test builds** (a branch, uncommitted work) may go on the tablet, always with
  `--keep-data`. Merge `main` into the branch first, so a test build is main plus your change.
  `tools/gts7l-image.sh` writes `kind=test` and what is missing to `out/gts7l/images/SOURCE`.
- **Shared trees hold nothing that is not in git.** A change to `aosp/` is a patch in
  `tools/patches/` with its line in `tools/patches/aosp17-projects.tsv`, in the same commit;
  `tools/aosp-tree.sh` checks the tree against the checkout's patch set. Kernel, firmware, Mesa
  and recovery come only from their `tools/gts7l-*.sh` (they stamp `out/gts7l/stamps/`).
- **Merging into main** (anything beyond docs):
  1. In the branch: merge `main`, build and test what changed.
  2. Commit everything the image needs (device files, patches with their tsv line, scripts);
     nothing may exist only in `aosp/`, `out/` or the worktree.
  3. Merge into `main`, push.
  4. Run `tools/gts7l-main-update.sh` (background, long). It builds main's HEAD from
     `out/gts7l/main-src` (never a session worktree), rebuilds kernel/firmware/Mesa/recovery
     whose sources changed, applies main's missing aosp/ patches, flashes with `--keep-data`
     right away (screen on or off), and checks the boot. The merge is done only at
     `booted: build ... (main <sha>)`; report that line or the error. If your merge broke it,
     fix it on main now; never leave the tablet on an older main. A run that waited for
     another stops when the tablet already has your commit.
- **Ending a session without merging:** revert your patches in shared trees
  (`git -C aosp/<project> apply -R ...`; main-update waits on them), and if the tablet runs your
  test build, `tools/gts7l-main-update.sh --restore` (no build: the last main images).
- `tools/gts7l-main-update.sh --check` (printed at session start) says whether the tablet runs
  main. `out/gts7l/flashed.log` logs every flash.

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
