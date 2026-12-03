#!/bin/bash
# Keep the tablet on main (docs/gts7l.md §36): build aosp_gts7l from main's HEAD, complete
# (kernel, firmware, Mesa, recovery rebuilt when their sources changed; aosp/ at exactly main's
# patch set), then flash it keeping the user's data and check that it boots.
#
#   tools/gts7l-main-update.sh               build what is stale, flash, check the boot
#   tools/gts7l-main-update.sh --build-only  build, keep the images in out/gts7l/images-main
#   tools/gts7l-main-update.sh --restore     flash out/gts7l/images-main again, no build: puts
#                                            the tablet back on main after a test build
#   tools/gts7l-main-update.sh --check       one line from out/gts7l/flashed.log, no adb, no
#                                            build: exit 0 when the tablet runs main's HEAD
#                                            (or an earlier main whose later commits change only
#                                            docs), 1 otherwise
# Options: --now flashes even while the tablet's screen is on (default: wait for it to go off,
# up to GTS7L_IDLE_WAIT s, 4 h); --force builds and flashes even when the tablet is on main.
#
# Builds from out/gts7l/main-src, a detached worktree of the main checkout at main's HEAD (never
# a session's worktree). One run at a time (out/.gts7l-main.lock); a run that waited for another
# re-reads main and stops if the tablet is already on it. While aosp/ carries another session's
# unmerged patch, waits for it (up to GTS7L_TREE_WAIT s, 2 h) instead of building it in.
set -euo pipefail
SELF=$(cd "$(dirname "$0")/.." && pwd)
MAIN=$(dirname "$(realpath "$(git -C "$SELF" rev-parse --git-common-dir)")")
K=$MAIN/out/gts7l
LEDGER=$K/flashed.log
SRC=$K/main-src
IMAGES=$K/images-main
BUILD_LOCK=$MAIN/out/.phase-e.lock
IP=172.16.42.1
die() { echo "gts7l-main-update: $*" >&2; exit 1; }
log() { echo "gts7l-main-update: $*"; }

MODE=update NOW= FORCE=
for a in "$@"; do
    case $a in
        --check) MODE=check ;; --restore) MODE=restore ;; --build-only) MODE=build ;;
        --now) NOW=1 ;; --force) FORCE=1 ;;
        *) die "usage: $0 [--check|--restore|--build-only] [--now] [--force]" ;;
    esac
done

# Only docs, notes, Claude settings and the dev/release wrappers: no image is built from these.
docs_only() { ! git -C "$MAIN" diff --name-only "$1" "$2" | grep -qvE '^docs/|\.md$|^\.claude/|^tools/(dev|make-release|gts7l-main-update)\.sh$'; }

# Prints the tablet's state; returns 0 when it runs main commit $1.
tablet_on() {
    local want=$1 last booted b_build b_commit
    [[ -s $LEDGER ]] || { echo "tablet: nothing flashed yet by these tools ($LEDGER)"; return 1; }
    last=$(tail -n1 "$LEDGER")
    booted=$(awk -F'\t' '$2 == "booted" && $4 == "main"' "$LEDGER" | tail -n1)
    IFS=$'\t' read -r _ ev build kind commit branch <<<"$last"
    if [[ $ev != booted || $kind != main ]]; then
        echo "tablet: last write is $ev of a ${kind:-unknown} build $build ($branch ${commit:0:9}), not a booted main build: tools/gts7l-main-update.sh${booted:+ --restore}"
        return 1
    fi
    IFS=$'\t' read -r _ _ b_build _ b_commit _ <<<"$booted"
    if [[ $b_commit == "$want" ]]; then
        echo "tablet: on main ${want:0:9} (build $b_build)"; return 0
    fi
    if git -C "$MAIN" merge-base --is-ancestor "$b_commit" "$want" 2>/dev/null && docs_only "$b_commit" "$want"; then
        echo "tablet: on main (build $b_build of ${b_commit:0:9}; later commits change docs only)"; return 0
    fi
    echo "tablet: build $b_build of main ${b_commit:0:9}, main is ${want:0:9} ($(git -C "$MAIN" rev-list --count "$b_commit..$want" 2>/dev/null || echo "?") commits later): tools/gts7l-main-update.sh"
    return 1
}

if [[ $MODE == check ]]; then
    tablet_on "$(git -C "$MAIN" rev-parse refs/heads/main)"; exit
fi

exec 8>"$MAIN/out/.gts7l-main.lock"
flock -n 8 || { log "another main update runs; waiting for it"; flock 8; }

# The tablet: reboot Android into the bring-up shell (recovery), then flash and check the boot.
flash() {
    local dir=$1 tool=$2 t
    [[ $(sed -n 's/^kind=//p' "$dir/SOURCE" 2>/dev/null) == main ]] || die "$dir is not a main build"
    if ! ping -c1 -W2 "$IP" >/dev/null 2>&1; then
        [[ $(adb -d get-state 2>/dev/null) == device ]] ||
            die "tablet not reachable (no adb over USB, no bring-up shell on $IP): connect it, then tools/gts7l-main-update.sh --restore"
        if [[ -z $NOW ]]; then
            for (( t = 0; ; t += 60 )); do
                adb -d shell dumpsys power 2>/dev/null | grep -q 'mWakefulness=Awake' || break
                (( t < ${GTS7L_IDLE_WAIT:-14400} )) || die "the tablet's screen stayed on for $((t / 60)) min; images wait in $dir: --restore later, or --now"
                (( t % 1800 )) || log "the tablet is in use (screen on); flashing once it goes off"
                sleep 60
            done
        fi
        log "rebooting the tablet into the bring-up shell"
        adb -d reboot recovery
        for (( t = 0; t < 240; t += 5 )); do ping -c1 -W2 "$IP" >/dev/null 2>&1 && break; sleep 5; done
        ping -c1 -W2 "$IP" >/dev/null 2>&1 ||
            die "no bring-up shell on $IP 4 min after 'adb reboot recovery' (host side: the gts7l-bringup NCM connection up?)"
        sleep 5
    fi
    "$tool/tools/gts7l-android-flash.sh" --yes --keep-data "$dir"
}

if [[ $MODE == restore ]]; then
    [[ -f $IMAGES/SOURCE ]] || die "no main build in $IMAGES yet: run tools/gts7l-main-update.sh"
    log "flashing main build $(cat "$IMAGES/BUILD") ($(sed -n 's/^commit=//p' "$IMAGES/SOURCE" | cut -c1-9))"
    flash "$IMAGES" "$([[ -d $SRC/tools ]] && echo "$SRC" || echo "$SELF")"
    exit
fi

# main's HEAD: the pushed one. Local commits that are not pushed yet are not built.
timeout 30 git -C "$MAIN" fetch -q origin main || log "fetch failed (offline?): using the last fetched origin/main"
if git -C "$MAIN" merge-base --is-ancestor refs/heads/main origin/main; then
    target=$(git -C "$MAIN" rev-parse origin/main)
else
    die "main has commits origin/main lacks: push main first"
fi
if [[ -z $FORCE ]] && tablet_on "$target"; then exit 0; fi
if [[ -z $FORCE && $MODE == update && -f $IMAGES/SOURCE ]] &&
    [[ $(sed -n 's/^commit=//p' "$IMAGES/SOURCE") == "$target" ]]; then
    log "main ${target:0:9} is already built in $IMAGES"
    flash "$IMAGES" "$SRC"; exit
fi

# The source: a detached worktree at main's HEAD, reset hard (nobody edits it).
if [[ -e $SRC/.git ]]; then
    git -C "$SRC" checkout -q -f --detach "$target"
    git -C "$SRC" clean -fdq
else
    git -C "$MAIN" worktree add -q --detach "$SRC" "$target"
fi
log "building main ${target:0:9} ($(git -C "$SRC" log -1 --format=%s))"

wait_builds() {
    while pgrep -x 'soong_ui|soong_build|siso|ninja|cargo|rustc' >/dev/null || pgrep -f "java .*GradleDaemon" >/dev/null; do
        sleep 60
    done
}

# aosp/ at main's patch set: missing patches are applied (under the build lock, so no running
# build sees the tree change); another session's patch is waited out, never reverted here.
for (( t = 0; ; t += 300 )); do
    wait_builds
    if out=$(flock "$BUILD_LOCK" "$SRC/tools/aosp-tree.sh" apply 2>&1); then echo "$out" | tail -n1; break; fi
    (( t < ${GTS7L_TREE_WAIT:-7200} )) || die "aosp/ still differs from main's patch set after $((t / 60)) min:
$out
A session's unmerged patch is applied there: it merges it or reverts it (git -C aosp/<project> apply -R)."
    (( t )) || { echo "$out"; log "aosp/ carries changes main does not have; waiting for their session"; }
    sleep 300
done

# The pieces built outside AOSP, in dependency order, each only when its sources changed.
source "$SRC/tools/gts7l-stamp.sh"
busybox() {
    local bb=${GTS7L_BUSYBOX:-$K/busybox}
    if [[ ! -x $bb ]]; then
        # The busybox of the current recovery (Debian busybox-static, docs/gts7l.md §12).
        gzip -dc "$K/recovery/ramdisk.cpio.gz" | (cd "$(mktemp -d)" && cpio -id --quiet '*bin/busybox' &&
            install -m 0755 bin/busybox "$bb") >&2 || die "no busybox: set GTS7L_BUSYBOX to a static arm64 busybox"
    fi
    echo "$bb"
}
for part in kernel firmware mesa recovery; do
    [[ $(gts7l_stamp "$part") == "$(gts7l_inputs "$part")" ]] && continue
    log "$part: sources changed, rebuilding"
    wait_builds
    case $part in
        kernel)   flock "$BUILD_LOCK" "$SRC/tools/gts7l-kernel.sh" ;;
        firmware)
            # The stock vendor.img it reads may be gone (it is not in git): keep a tree that
            # still covers the DTB.
            if gts7l_firmware_covers && ! [[ -f ${GTS7L_STOCK_VENDOR:-$MAIN/gts7l-stock/ap/super/vendor.img} ]]; then
                log "firmware: no stock vendor.img; the existing tree covers every firmware-name of the DTB, kept"
                gts7l_stamp_write firmware
            else
                flock "$BUILD_LOCK" "$SRC/tools/gts7l-firmware.sh"
            fi ;;
        mesa)     flock "$BUILD_LOCK" "$SRC/tools/gts7l-mesa.sh" ;;
        recovery) bb=$(busybox)
                  flock "$BUILD_LOCK" env GTS7L_BRINGUP_OUT="$K/recovery" "$SRC/tools/gts7l-bringup.sh" --firmware "$bb" ;;
    esac
    [[ $(gts7l_stamp "$part") == "$(gts7l_inputs "$part")" ]] || die "$part: built, but its stamp does not match"
done

"$SRC/tools/gts7l-image.sh"
[[ $(sed -n 's/^commit=//p' "$K/images/SOURCE") == "$target" && $(sed -n 's/^kind=//p' "$K/images/SOURCE") == main ]] ||
    die "the build is not a complete main build:
$(cat "$K/images/SOURCE")"

# Keep this build apart from out/gts7l/images, which test builds overwrite.
build=$(cat "$K/images/BUILD")
/usr/bin/rm -rf "$IMAGES.new"
cp -a "$K/images" "$IMAGES.new"
[[ $(cat "$IMAGES.new/BUILD") == "$build" ]] && (cd "$IMAGES.new" && sha256sum -c --quiet SHA256SUMS) ||
    die "out/gts7l/images changed while it was copied: run again"
/usr/bin/rm -rf "$IMAGES"; mv "$IMAGES.new" "$IMAGES"
log "main ${target:0:9} built: $build in $IMAGES"

[[ $MODE == build ]] && exit 0
flash "$IMAGES" "$SRC"
