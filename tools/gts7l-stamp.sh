# Sourced. Input ids of the gts7l pieces built outside AOSP (kernel, firmware, Mesa, the
# recovery/bring-up image), so a build can tell whether out/gts7l holds them from the sources
# it is built from. Each builder writes out/gts7l/stamps/<part> = gts7l_inputs <part> of its
# checkout after a successful build; tools/gts7l-image.sh and tools/gts7l-main-update.sh compare.
#
#   gts7l_inputs PART [CHECKOUT]   16 hex digits; PART: kernel firmware mesa recovery
#   gts7l_stamp PART               the id the last build of PART wrote ("none" without one)
#   gts7l_stamp_write PART         record a build of PART from this checkout
# An id covers the part's own sources and the ids of what it is built from (recovery takes the
# kernel and the firmware tree). Firmware is the exception: it comes from this tablet's stock
# dumps, not from git, so its id is the list of firmware-name values in the built DTB, i.e.
# what it has to cover (gts7l_firmware_covers checks an existing tree against it).

_GTS7L_SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
_GTS7L_MAIN="$(dirname "$(realpath "$(git -C "$_GTS7L_SRC" rev-parse --git-common-dir)")")"
GTS7L_STAMPS=$_GTS7L_MAIN/out/gts7l/stamps

gts7l_inputs() {
    local part=$1 src=${2:-$_GTS7L_SRC} paths deps=()
    case $part in
        kernel)   paths=(tools/gts7l-kernel.sh aosp-device/gts7l/kernel) ;;
        firmware) gts7l_dtb_fwnames | sha256sum | cut -c1-16; return ;;
        mesa)     paths=(tools/gts7l-mesa.sh) ;;
        recovery) paths=(tools/gts7l-bringup.sh aosp-device/gts7l/bringup); deps=(kernel firmware) ;;
        *) echo "gts7l_inputs: unknown part $part" >&2; return 2 ;;
    esac
    {
        (cd "$src" && find "${paths[@]}" -type f -not -path '*/target/*' -print0 | sort -z |
            xargs -0 sha256sum)
        for d in "${deps[@]}"; do echo "$d $(gts7l_inputs "$d" "$src")"; done
    } | sha256sum | cut -c1-16
}

# firmware-name values of the built gts7l DTB (dtc: the host's or the kernel build's).
gts7l_dtb_fwnames() {
    local dtc; dtc=$(command -v dtc || echo "$_GTS7L_MAIN/gts7l-kernel/out/scripts/dtc/dtc")
    "$dtc" -I dtb -O dts -q "$_GTS7L_MAIN/out/gts7l/sm8250-samsung-gts7l.dtb" |
        sed -n 's/.*firmware-name = "\([^"]*\)".*/\1/p' | sort -u
}

# 0 when out/gts7l/firmware has a file for every firmware-name of the built DTB.
gts7l_firmware_covers() {
    local m=$_GTS7L_MAIN/out/gts7l/firmware/MANIFEST.tsv n
    [[ -f $m && -f $_GTS7L_MAIN/out/gts7l/firmware/gts7l_fw.img ]] || return 1
    while read -r n; do grep -q "^$n"$'\t' "$m" || return 1; done < <(gts7l_dtb_fwnames)
}

gts7l_stamp() { cat "$GTS7L_STAMPS/$1" 2>/dev/null || echo none; }

gts7l_stamp_write() {
    mkdir -p "$GTS7L_STAMPS"
    gts7l_inputs "$1" > "$GTS7L_STAMPS/$1"
}
