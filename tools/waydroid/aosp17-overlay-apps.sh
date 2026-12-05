#!/bin/bash
# Update apps of the AOSP 17 Waydroid image without packing a new one: copy the newest APK each
# module has in the build (its module directory under out/soong/.intermediates; the copies under
# out/target/product are refreshed only by `droid`, docs/aosp-build.md) into Waydroid's overlay, which the container
# mounts over the image (docs/waydroid-aosp17.md, "Apps without a new image"). The apps must
# match the image's framework: one built against a newer frameworks/base can crash on it.
#
#   aosp17-overlay-apps.sh install [MODULE...]   copy into /var/lib/waydroid/overlay; default:
#                                                the shell's apps, their vendor overlays and
#                                                every APK already in the overlay
#   aosp17-overlay-apps.sh list                  APKs in the overlay, with the build's newest
#   aosp17-overlay-apps.sh clear                 move them out (to overlay-apps.<time>/), so
#                                                the image's own copies count again
#
# An APK already in the overlay is replaced where it is; otherwise it goes where the image has
# it (the product's fsgen staging directories: system_ext/priv-app, system_ext/app or vendor/overlay). Run as your
# user (it asks for the sudo password); Waydroid picks the APKs up at its next start:
# `waydroid session stop` first, then start it again.
set -euo pipefail
WT="$(cd "$(dirname "$0")/../.." && pwd)"
ROOT=$WT
[[ -d $ROOT/aosp ]] || ROOT="$(cd "$(git -C "$WT" rev-parse --path-format=absolute --git-common-dir)/.." && pwd)"
INTER=$ROOT/aosp/out/soong/.intermediates
OVERLAY=/var/lib/waydroid/overlay
PRODUCT=${PRODUCT:-aosp_pc_x86_64}
FSGEN=$INTER/build/soong/fsgen/${PRODUCT}_generated
# What the last image build put into the partitions (out/target/product/<device>/<partition> is
# refreshed only by `droid`).
STAGING=("${FSGEN}_system_ext_image/android_common/system_ext" "${FSGEN}_vendor_image/android_common/vendor")
DEFAULT=(HyprLauncher PcSystemUI HyprSettings HyprTop
    "PcSystemUI__${PRODUCT}__auto_generated_rro_vendor"
    "framework-res__${PRODUCT}__auto_generated_rro_vendor"
    "Settings__${PRODUCT}__auto_generated_rro_vendor")
die() { echo "aosp17-overlay-apps: $*" >&2; exit 1; }

# The newest built APK of a module (not the resource-only intermediates, not an image's staging
# copy: build/soong/fsgen holds every product's, the arm64 tablet's too).
newest() {
    find "$INTER" -path "$INTER/build/soong/fsgen" -prune -o \
        -name "$1.apk" -not -name 'package-res*' -printf '%T@ %p\n' 2>/dev/null |
        sort -n | tail -1 | cut -d' ' -f2-
}
in_overlay() {
    find "$OVERLAY/system_ext/priv-app" "$OVERLAY/system_ext/app" "$OVERLAY/vendor/overlay" -name '*.apk' 2>/dev/null
}
dest() {
    local have; have=$(in_overlay | grep "/$1\.apk$" | head -1 || true)
    [[ -n $have ]] && { echo "${have#"$OVERLAY"/}"; return; }
    # Where the image has it (priv-app or app matters: a privileged app outside its
    # allowlist stops system_server from booting).
    local s
    for s in "${STAGING[@]}"; do
        have=$(find "$s" -name "$1.apk" 2>/dev/null | head -1)
        [[ -n $have ]] && { echo "$(basename "$s")/${have#"$s"/}"; return; }
    done
    case $1 in
        *_rro_vendor|*_overlay_*) echo "vendor/overlay/$1.apk" ;;
        *) echo "system_ext/priv-app/$1/$1.apk" ;;
    esac
}

case ${1:-} in
    install)
        shift
        # Module intermediates have no product in their path: the last product built in out/
        # (the gts7l tablet shares it) owns them.
        last=$(cat "$ROOT/aosp/out/last_kati_suffix" 2>/dev/null || true)
        [[ $last == "-$PRODUCT" ]] ||
            die "the last build in aosp/out was ${last#-}, not $PRODUCT: build the apps for $PRODUCT first (tools/dev.sh aosp HyprLauncher+PcSystemUI+HyprSettings+HyprTop)"
        if (( ! $# )); then
            set -- "${DEFAULT[@]}"
            for f in $(in_overlay); do m=$(basename "$f" .apk); [[ " $* " == *" $m "* ]] || set -- "$@" "$m"; done
        fi
        for m in "$@"; do
            src=$(newest "$m")
            [[ -n $src ]] || die "$m: no APK under $INTER (build it first)"
            d=$OVERLAY/$(dest "$m")
            sudo install -D -m 644 -o root -g root "$src" "$d"
            echo "$(date -r "$src" '+%F %H:%M') $m -> ${d#"$OVERLAY"/}"
        done
        echo "aosp17-overlay-apps: restart Waydroid for them to count (waydroid session stop)" ;;
    list)
        in_overlay | while read -r f; do
                m=$(basename "$f" .apk); src=$(newest "$m")
                echo "$(date -r "$f" '+%F %H:%M') ${f#"$OVERLAY"/}  (build: ${src:+$(date -r "$src" '+%F %H:%M')})"
            done ;;
    clear)
        to=/var/lib/waydroid/overlay-apps.$(date +%Y%m%d-%H%M%S)
        n=0
        for f in $(in_overlay); do
            rel=${f#"$OVERLAY"/}
            sudo install -D -m 644 "$f" "$to/$rel" && sudo rm "$f" && n=$((n + 1))
        done
        sudo find "$OVERLAY/system_ext/priv-app" "$OVERLAY/system_ext/app" -mindepth 1 -type d -empty -delete 2>/dev/null || true
        echo "aosp17-overlay-apps: $n APKs moved to $to" ;;
    *) sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
