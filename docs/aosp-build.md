# AOSP reference build for x86_64 (A2 → F1: AOSP 17)

Status (2026-11-11): **AOSP 17 boots.** `aosp_cf_x86_64_only_phone-cp2a-userdebug`
built from source reaches `sys.boot_completed=1` in about 40 s on Cuttlefish with the
android17-6.18 GKI, `adb shell` works and Launcher3 is resumed.

AOSP 16 and the Rust kernel that ran on it live on the `aosp-16` branch.

## Source

- Manifest `android-17.0.0_r1` (BUILD_ID `CP2A.260605.016`, `PLATFORM_VERSION=17`),
  checkout in `aosp/` (gitignored). It was upgraded in place from android-16.0.0_r4.
- Disk-saving init/sync:
  ```
  repo init -u https://android.googlesource.com/platform/manifest -b android-17.0.0_r1 \
    --partial-clone --clone-filter=blob:limit=10M -c --depth=1 --no-tags -g default,-darwin,-mips
  repo sync -c -j4 --no-tags --no-clone-bundle --optimized-fetch --retry-fetches=5
  ```
  googlesource answers HTTP 429 at `-j16`; `-j4` plus a retry loop works
  (`aosp/f1-sync.sh`). The 16 → 17 sync took about 20 minutes.
- A local change in a project blocks its checkout (`repo sync` reports
  `platform/build/release checkout ... failed`). Revert it, then `repo sync -l`.
- Local manifest `aosp/.repo/local_manifests/trim.xml` (a copy of
  `tools/patches/aosp17-trim.xml`, installed by `tools/aosp-tree.sh apply`) drops unused device
  trees (amlogic yukawa, linaro hikey/dragonboard, google trout, google_car, atv).
  **`device/generic/car` must stay on AOSP 17:**
  `system/software_defined_vehicle/samples` (group `swcar`) depends on
  `device.generic.car.emulator-aidl-latest-ndk-defaults`. Excluding the whole `swcar`
  group instead breaks `platform_testing/libraries/sdv`.
- Sizes (AOSP 17): `.repo` 46 GB, checkout ~105 GB, `out/` 143 GB,
  `cvd-home/` ~23 GB with a running instance.

## Pruned prebuilts (2026-12-14)

Only the toolchains Soong uses stay in `aosp/prebuilts`: clang `RELEASE_BUILD_CLANG_VERSION`
of the release (`build/release/flag_values/cp2a`: `clang-r584948b`; it overrides
`ClangDefaultVersion` `clang-r584948` in `build/soong/cc/config/global.go`) and Rust
`RustDefaultVersion` (`build/soong/rust/config/global.go`, `1.93.1`). This freed about 20 GB of
checkout.

- **bindgen** pins its own clang (`bindgenClangVersion` in `build/soong/rust/bindgen.go`,
  `clang-r584948`, the only user of that directory).
  `tools/patches/aosp17-soong-bindgen-clang.patch` points it at `clang-r584948b` so one clang
  serves the whole build (same LLVM 22).
- **Directories inside a project** (old clang versions, `clang-r584948`, old Rust versions, the
  musl Rust toolchains, the Android emulator binaries, the RBE client) are listed in
  `tools/patches/aosp17-prune.tsv`. A local manifest
  cannot drop part of a project, so `tools/aosp-tree.sh apply` deletes them (again after a
  `repo sync` that restored them) and `check` reports `unpruned:` while one is present. Deleted
  files no patch touches do not count as local changes of a `prebuilts/` project.
  - Kept: `clang-stable` (`libclang` filegroup) and `clang-3289846` (`clang-libncurses.so.5`),
    both used by `prebuilts/clang/host/linux-x86/Android.bp`.
  - `prebuilts/clang/host/linux-x86/Android.bp` lists the old clang directories in the
    `trusty_dirgroup_prebuilts_clang_host_linux-x86` dirgroup;
    `tools/patches/aosp17-clang-trusty-dirgroup.patch` drops the pruned ones (Trusty is not
    built here).
  - `prebuilts/android-emulator` stays as a project: `device/generic/trusty` and
    `trusty/vendor/google/aosp/scripts` depend on its `trusty_qemu_system_aarch64` module
    (`trusty-x86_64/`, 224 MB), and Soong analysis fails without it. Only `darwin-x86_64` and
    `linux-x86_64` (the emulator, 1.7 GB) are pruned; `envsetup.sh` adds the latter to `PATH`
    only when it exists.
- `prebuilts/remoteexecution-client` (RBE/reclient) stays as a project for the same reason:
  `art/test/Android.run-test.bp` genrules list its `rewrapper` module as a tool (they run it only
  with `RBE_server_address` set). Everything but `Android.bp` and `live/rewrapper` (17 MB) is
  pruned (1.6 GB). Soong itself only reaches the directory with `USE_RBE=true`
  (`ui/build/config.go` `rbeDir`, `rbe.go`, `siso_config/main.star` under `use_reclient`).
- Whole projects that nothing needs would go in `tools/patches/aosp17-trim.xml` as
  `<remove-project>` (installed by `tools/aosp-tree.sh apply`); none of the pruned prebuilts
  qualifies.
- The git objects of the pruned directories stay in `aosp/.repo/project-objects` (a checkout of
  another revision would need them).
- The gts7l kernel's clang (`clang-r596125`) lives in `toolchains/`, not in `aosp/prebuilts`.

## Product and release: `aosp_cf_x86_64_only_phone-cp2a-userdebug`

- **Cuttlefish, not goldfish:** all of its hardware is virtio (blk, console/hvc, gpu,
  input, vsock), which matches the Rust kernel's driver roadmap.
- **`x86_64_only`:** zygote64 only, no 32-bit libraries, so no ia32 compat syscalls.
- **userdebug:** `adb root`, `strace`, ftrace.
- **Release `cp2a`:** the release config of the tag (BUILD_ID `CP2A...`). On AOSP 16,
  `trunk_staging` enabled `RELEASE_USE_DEX_V41` (dex container v41) and zygote64
  crash-looped, so `build/release` needed a local fix. On AOSP 17 no release sets
  that flag any more, so the fix is gone. `cp2a` boots as is.
- **Kernel:** Cuttlefish phones default to `TARGET_KERNEL_USE=6.12` (android16-6.12).
  The build sets `TARGET_KERNEL_USE=6.18` to use the android17 GKI
  `6.18.16-android17-1-gb61cd7ae4209-ab15097451` from `kernel/prebuilts/6.18/x86_64`
  plus the matching `common-modules/virtual-device/6.18/x86-64` modules. It still runs
  Rust Binder (`binder.impl=rust`).

## Build (rules from CLAUDE.md)

`tools/aosp17-build.sh` builds one step at a time through `tools/limited-build.sh`
(12 cores, 25 GB, disk floor) and retries each step up to 5 times (the host is flaky,
see below). It stops retrying on a Soong analysis error, which is deterministic.
```
tools/aosp17-build.sh                         # all steps
STEPS="system.img vendor.img" tools/aosp17-build.sh
```

Sessions share one checkout, so another session's uncommitted `aosp-device/` work can break
Soong analysis or end up in a release image. `AOSP_DEVICE_SRC=DIR` makes
`tools/aosp-device-link.sh` mirror `DIR/aosp-device` and `DIR/aosp-device-vendor` instead:
for a release, copy both directories (`cp -a`, keeps mtimes), and in the copy put back
`HEAD`'s version of every modified file and delete every untracked one (as H1 did; a
`git archive` export would give unchanged files old mtimes and hide changed ones from ninja).
`PRODUCT` selects the lunch product: `aosp_pc_x86_64` (default since F2, our device tree,
see [rust-hals.md](rust-hals.md)) or `aosp_cf_x86_64_only_phone` (stock).
Default steps: `system.img system_ext.img product.img vendor.img odm.img`,
`boot+init_boot+vendor_boot`, the `*_dlkm + vbmeta* + super` group, `userdata.img`,
`hosttools` (cvd host package, adb, root-canal, mkfs/fsck.erofs, lz4, unpack_bootimg),
then `droid`.

- **Images are file targets.** The build is Soong-only and has no `bootimage`/`superimage`
  phony, so steps name files in `out/target/product/vsoc_x86_64_only/`.
- **The `*_dlkm` + `vbmeta_*` + `super` group must be built in one step.** Otherwise
  super carries a `vendor_dlkm` with a new root digest while `vbmeta_vendor_dlkm` is
  stale, and the kernel reboots with `dm-verity device corrupted`.
- **Images do not come from `out/target/product/<device>/<partition>/`.** Every image is an
  fsgen `android_filesystem` (`<product>_generated_<partition>_image`) that assembles its own
  staging directory, `out/soong/.intermediates/build/soong/fsgen/<product>_generated_<partition>_image/android_common/<partition>/`,
  from the modules' intermediates; `out/target/product/<device>/<partition>.img` is a copy of
  that image. The installed tree beside it (`system/framework/framework.jar`,
  `system_ext/priv-app/*`, `vendor/overlay/*`) is written only by goals that depend on the
  modules' `-install` targets: `droid`, a named module, `sync`. After image steps alone it keeps the
  last `droid`'s files: on 2026-12-05 they dated from the 2026-12-03 `droid`, while the images
  carried that day's framework and apps. Deleting an installed file does not change an image.
  Inspect what an image holds with `out/host/linux-x86/bin/dump.erofs --path=/<file> <image>`
  (prints the file's build time) or in the staging directory, never in the installed tree.
- **Module intermediates are shared between products.** `out/soong/.intermediates/<module dir>/<module>/android_common/`
  has no product in its path, so the tablet's build (`aosp_gts7l`, same `out/`) rewrites the
  PC's APKs there and the next PC build rewrites them back. Only fsgen staging directories and
  `out/target/product/<device>/` are per product. `out/last_kati_suffix` names the product built last.
- **Siso replaces ninja on AOSP 17.** Siso rejects `-jN` in `NINJA_ARGS`
  (`flag provided but not defined: -j3`); it takes `--local_jobs` from `m -jN`. The
  build therefore passes `NINJA_ARGS=` (empty), and `tools/limited-build.sh` only
  defaults `NINJA_ARGS` when it is unset, not when it is empty.
- **Soong analysis needs a heap cap.** On AOSP 17, `soong_build` goes past the 25 GB
  scope and is OOM-killed. `soong_build` runs under `env -i`, so `GOMEMLIMIT`
  cannot be passed from outside. A local patch to `build/soong/ui/build/soong.go`
  ([tools/patches/aosp17-soong-gomemlimit.patch](../tools/patches/aosp17-soong-gomemlimit.patch))
  forwards `SOONG_GOMEMLIMIT` as `GOMEMLIMIT`, and the build script sets `18GiB`.
  With the cap, analysis takes about 4 minutes. Re-apply the patch after a `repo sync`
  that resets `build/soong` (`git -C aosp/build/soong apply ../../tools/patches/...`).
  Since the 20 GB cap (commit 5114656) and G3's Mesa NVK modules (branch `gpu-alternatives`),
  analysis still went past the cap (soong_build at 20 GB of anonymous memory with `GOMEMLIMIT=14GiB`) while
  incremental analysis was on. `SOONG_INCREMENTAL_ANALYSIS=false` with
  `SOONG_GOMEMLIMIT=14GiB` fits (docs/nvidia.md on branch `gpu-alternatives`, G3).
- **Parallelism is limited by RAM, not CPU.** Siso alone holds about 10 GB RSS and
  each R8/D8 job needs 4–5 GB. At `-j3` the scope peaked at 22.5 of 25 GB with 4 GB
  of swap in use. So the Java-heavy steps (system, system_ext, product, vendor,
  droid) run at `-j3` with `NINJA_HIGHMEM_NUM_JOBS=1`, and the rest at `-j8`.
- Build time: the final run from a partially built `out/` took 1 h 25 min (system.img
  finishing → droid). The whole cold build took about 6 hours of wall time across
  restarts (one host hang and one stuck process, see below).
- ccache is not supported by AOSP any more and is not used.

## Running

VMs run only in QEMU (`tools/dev.sh vm`, which wraps `tools/run-qemu-aosp17-usb.sh`). The
product still builds on Cuttlefish's x86_64 board (`device/google/cuttlefish`), but the
Cuttlefish launcher, its host package (`cvd-host_package.tar.gz`) and `aosp/cvd-home/` were
removed on 2026-12-14; git history before that date has the notes on running it.

## Flaky host

The i7-13700K (Raptor Lake, known Vmin degradation) keeps failing under build load:

- unclean reboots (2026-11-08 ×3, 2026-11-10 ×1, the journal just stops);
- `BUG: Bad page state`;
- kernel oops under siso/soong: 2026-11-14 01:09, `general protection fault, kernel NULL
  pointer dereference` in `nd_jump_root` (Comm: soong_build) right after an RCU warning in
  `rcu_sched_clock_irq` (soong_ui), both on CPU#4. After it every new `soong_build` hung
  in D state in `lock_mm_and_find_vma` (unkillable), and `pgrep -f`/`pgrep -a`/`ps` that
  read its cmdline hung too (load ~19 with no CPU use). Not a siso bug: check
  `journalctl -k | grep -E 'Oops|WARNING'` first; only a host reboot clears it. Watchdogs
  should use `pgrep -x` or `/proc/*/stat`, never cmdline reads. It came back 3 h after a
  reboot (12:09): the same `rcu_sched_clock_irq` WARNING (tree_plugin.h:823) in
  `soong_build`, then `rcu_exp_handler` and an expedited RCU stall on CPU 11, siso in D.
  The same warning twice in the Go-based `soong_build` points at the host kernel
  (7.2.15-arch1, PREEMPT full) as much as at the CPU; try the `linux-lts` kernel (with
  `nvidia-open-lts`) and Intel Default Settings in the BIOS;
- processes stuck in D state. On 2026-11-11 a `clang++` was stuck in `exit_mmap`,
  `blocked on an rw-semaphore, but the owner is not found`, and siso waited on it
  forever ("ninja may be stuck"). Kill the build and restart it; ninja/siso resume;
- random clang/lld/JVM/Go segfaults.

The build completes thanks to retries, and `avbtool verify_image --follow_chain_partitions`
passes on the AOSP 17 `vbmeta.img` chain.
Still, check BIOS/microcode and RAM (memtest86+) before fully trusting the output.

Since 2026-12-13 the host has 16 GB of RAM (32 GB until 2026-12-05). `soong_build` alone
peaks at about 15 GB (13.5 GB RSS plus swap) even with `SOONG_GOMEMLIMIT=8GiB`, so the old
build scope (20 GB cap above the real RAM, 4 GB of swap) ran the host out of memory and the
kernel OOM killer stopped every analysis. `tools/limited-build.sh` now caps a build at RAM
minus 5 GB with 16 GB of swap on a host under 28 GB (`BUILD_MEM`, `BUILD_SWAP` override it);
analysis is slower (it swaps) but finishes.
