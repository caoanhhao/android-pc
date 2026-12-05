#!/usr/bin/env bash
# The project's rules for git, builds, VMs, the USB stick, the tablet and releases, as commands.
# CLAUDE.md points here; each command enforces its rule instead of describing it.
#
#   tools/dev.sh status              branch vs main, running builds/VMs/Waydroid, disk, tablet,
#                                    aosp/ tree vs the patch set
#   tools/dev.sh sync                merge main (and origin/main) into this branch; on main, ff
#   tools/dev.sh build CMD...        one build at a time: needs main merged, waits for other
#                                    builds, takes out/.phase-e.lock, runs CMD under
#                                    tools/limited-build.sh (E-cores 8-15, 20 GB, -j8 max)
#   tools/dev.sh aosp [STEP...]      the PC images step by step (tools/aosp17-build.sh), same rules;
#                                    STEP as in that script (system.img, vendor.img, super.img ...)
#   tools/dev.sh check               before a commit or merge: e-mail addresses in the diff,
#                                    untracked files, aosp/ holding patches not in git
#   tools/dev.sh merge [--no-update] from a branch: sync, check, merge into main, push, then
#                                    (non-docs changes) tools/gts7l-main-update.sh; run it in
#                                    the background, done at "booted: build ... (main <sha>)"
#   tools/dev.sh end                 leaving a branch unmerged: lists aosp/ patches to revert,
#                                    puts the tablet back on main if it runs this branch's build
#   tools/dev.sh tablet check|update|restore|test|flash
#                                    test: gts7l image of this branch (main merged), flashed
#                                    with --keep-data from the bring-up shell (Android is
#                                    rebooted into it); flash: the last built image again
#   tools/dev.sh vm [ARGS...]        the QEMU launcher (one VM at a time; >4 vCPUs only with no
#                                    build running)
#   tools/dev.sh usb IMG             update the SanDisk stick in place (keeps userdata); run it
#                                    in the Terminal panel, not with sudo: it asks for the password
#   tools/dev.sh release [STEP]      next GitHub release from main's pushed HEAD, as a DRAFT;
#                                    STEP: build usb pack package gts7l upload, or all (default).
#                                    pack asks for the sudo password: run it in the Terminal panel.
#
# Not commands, still rules:
#   - Never start Waydroid (session start, show-full-ui, container service, init) without the
#     user's OK for that run: an AOSP 17 container shut down host / (docs/waydroid-aosp17.md).
#   - Never use P-cores 0-7, never a bare -j, never a full `m` (docs/aosp-build.md "Flaky host").
#   - Never a whole-image dd to the stick; each build gets a fresh build number and never lowers
#     the security patch level or the AVB rollback index.
#   - A change to aosp/ is a patch in tools/patches/ plus its line in aosp17-projects.tsv, in the
#     same commit; kernel, firmware, Mesa, recovery come only from their tools/gts7l-*.sh.
#   - Release drafts are published by the user.
set -euo pipefail
SELF=$(cd "$(dirname "$0")/.." && pwd)
MAIN=$(dirname "$(realpath "$(git -C "$SELF" rev-parse --git-common-dir)")")
LOCK=$MAIN/out/.phase-e.lock
BUILDS='soong_ui|soong_build|siso|ninja|cargo|rustc'
VMS='qemu-system-x86|crosvm|run_cvd|launch_cvd|cvd_internal_st'
ALLOWED_EMAIL='caoanhhao2@gmail.com'
die() { echo "dev: $*" >&2; exit 1; }
say() { echo "dev: $*"; }
g() { git -C "$SELF" "$@"; }
# timeout(1) runs programs, not shell functions: fetch through git itself.
fetch_main() { timeout 20 git -C "$SELF" fetch -q origin main 2>/dev/null; }
branch() { g symbolic-ref --quiet --short HEAD || echo HEAD; }
free_gb() { df -BG --output=avail / | tail -1 | tr -dc '0-9'; }
builds_running() { pgrep -x "$BUILDS" >/dev/null || pgrep -f "java .*GradleDaemon" >/dev/null; }
docs_only() { ! g diff --name-only "$1" "$2" | grep -qvE '^docs/|\.md$|^\.claude/|^tools/(dev|make-release|gts7l-main-update)\.sh$'; }

wait_builds() {
    local n=0
    while builds_running; do
        (( n++ )) || { say "another build runs, waiting:"; pgrep -ax "$BUILDS" | cut -c1-140 >&2; }
        sleep 60
    done
}

# HEAD must contain main (local and the last fetched origin/main).
need_main() {
    fetch_main || say "fetch failed (offline?)"
    local r
    for r in refs/heads/main origin/main; do
        g merge-base --is-ancestor "$r" HEAD || die "$(branch) lacks $r: tools/dev.sh sync"
    done
}

sync() {
    fetch_main || say "fetch failed (offline?)"
    [[ -z $(g status --porcelain --untracked-files=no) ]] || die "local changes: commit or stash first"
    local cur r; cur=$(branch)
    for r in origin/main refs/heads/main; do
        g merge-base --is-ancestor "$r" HEAD && continue
        if [[ $cur == main ]]; then g merge -q --ff-only "$r"
        else g merge -q --no-edit "$r" || die "merging $r conflicts: resolve, commit, run again"; fi
        say "$cur updated with $r ($(g rev-parse --short HEAD))"
    done
}

# Runs "$@" as the one build: main merged, no other build, the build lock, enough disk.
before_build() {
    (( $(free_gb) >= 10 )) || die "only $(free_gb) GB free on /"
    wait_builds
    mkdir -p "$MAIN/out"
}

one_build() {
    before_build
    flock "$LOCK" env SOONG_GOMEMLIMIT="${SOONG_GOMEMLIMIT:-14GiB}" \
        SOONG_INCREMENTAL_ANALYSIS="${SOONG_INCREMENTAL_ANALYSIS:-false}" "$@"
}

build() {
    (( $# )) || die "usage: tools/dev.sh build CMD..."
    local a
    for a in "$@"; do
        [[ $a == -j ]] && die "a bare -j: use -j8 or less"
        [[ $a =~ ^-j([0-9]+)$ ]] && (( BASH_REMATCH[1] > 8 )) && die "$a: -j8 at most"
        [[ $a == m && $# == 1 ]] && die "no full m: build one module or image at a time"
    done
    need_main
    one_build "$SELF/tools/limited-build.sh" "$@"
}

aosp() {
    need_main
    # J_BIG=1: system/vendor/product images with more jobs were OOM-killed under the 20 GB cap.
    local steps=${*:-}
    one_build env J_BIG="${J_BIG:-1}" ${steps:+STEPS="$steps"} PRODUCT="${PRODUCT:-aosp_pc_x86_64}" \
        "$SELF/tools/aosp17-build.sh"
}

check() {
    local range=${1:-refs/heads/main} bad=0 mails
    mails=$( { g diff "$range"...HEAD; g diff HEAD; } | grep '^+' |
        grep -oE '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}' | sort -u |
        grep -vxF -e "$ALLOWED_EMAIL" || true)
    if [[ -n $mails ]]; then say "e-mail addresses in the diff (ask the user before committing):"; echo "$mails"; bad=1; fi
    local untracked; untracked=$(g ls-files --others --exclude-standard)
    if [[ -n $untracked ]]; then say "untracked files (commit or ignore them):"; echo "$untracked"; bad=1; fi
    if [[ -x $SELF/tools/aosp-tree.sh && -d $MAIN/aosp/.repo ]]; then
        "$SELF/tools/aosp-tree.sh" check || { say "aosp/ differs from this checkout's patch set: a patch in tools/patches/ + its tsv line"; bad=1; }
    fi
    (( bad == 0 )) && say "check: ok"
    return $bad
}

merge() {
    local update=1; [[ ${1:-} == --no-update ]] && update=
    local br; br=$(branch)
    [[ $br != main && $br != HEAD ]] || die "run it from the branch to merge"
    [[ -z $(g status --porcelain) ]] || die "uncommitted changes in $br: commit them (tools/dev.sh check)"
    sync
    check || die "fix the check above first"
    [[ $(git -C "$MAIN" symbolic-ref --short HEAD) == main ]] || die "$MAIN is not on main"
    [[ -z $(git -C "$MAIN" status --porcelain --untracked-files=no) ]] || die "$MAIN has local changes"
    local old; old=$(git -C "$MAIN" rev-parse main)
    git -C "$MAIN" merge -q --ff-only origin/main 2>/dev/null || true
    git -C "$MAIN" merge -q --no-edit "$br" || die "merge into main failed"
    git -C "$MAIN" push -q origin main
    say "$br merged into main ($(git -C "$MAIN" rev-parse --short main)), pushed"
    g merge -q --ff-only main 2>/dev/null || true
    if docs_only "$old" main; then say "docs only: the tablet needs no update"; return; fi
    [[ -n $update ]] || { say "now: tools/dev.sh tablet update (background)"; return; }
    say "updating the tablet (long: builds, flashes, checks the boot)"
    exec "$SELF/tools/gts7l-main-update.sh"
}

end() {
    local br; br=$(branch)
    if [[ -d $MAIN/aosp/.repo ]] && ! "$SELF/tools/aosp-tree.sh" check; then
        say "revert this session's patches above: git -C aosp/<project> apply -R <patch>"
    fi
    local last; last=$(tail -n1 "$MAIN/out/gts7l/flashed.log" 2>/dev/null || true)
    if [[ $(cut -f4 <<<"$last") == test && $(cut -f6 <<<"$last") == "$br" ]]; then
        say "the tablet runs $br's test build: putting main back"
        exec "$SELF/tools/gts7l-main-update.sh" --restore
    fi
    say "end: nothing on the tablet from $br"
}

# Android running: reboot it into the bring-up shell (recovery, a cold reset) that
# gts7l-android-flash.sh flashes from, as tools/gts7l-main-update.sh does.
to_bringup() {
    local ip=172.16.42.1 t
    ping -c1 -W2 "$ip" >/dev/null 2>&1 && return
    [[ $(adb -d get-state 2>/dev/null) == device ]] ||
        die "tablet not reachable (no adb over USB, no bring-up shell on $ip)"
    say "rebooting the tablet into the bring-up shell"
    adb -d reboot recovery
    for (( t = 0; t < 240; t += 5 )); do ping -c1 -W2 "$ip" >/dev/null 2>&1 && break; sleep 5; done
    ping -c1 -W2 "$ip" >/dev/null 2>&1 ||
        die "no bring-up shell on $ip 4 min after 'adb reboot recovery' (the gts7l-bringup NCM connection up?)"
    sleep 5
}

tablet() {
    case ${1:-check} in
        check)   exec "$SELF/tools/gts7l-main-update.sh" --check ;;
        update)  exec "$SELF/tools/gts7l-main-update.sh" "${@:2}" ;;
        restore) exec "$SELF/tools/gts7l-main-update.sh" --restore ;;
        test)
            need_main
            # gts7l-image.sh takes out/.phase-e.lock for each of its builds itself: under
            # one_build's flock its own flock waits on the parent forever (2026-12-05).
            before_build
            SOONG_GOMEMLIMIT="${SOONG_GOMEMLIMIT:-14GiB}" \
                SOONG_INCREMENTAL_ANALYSIS="${SOONG_INCREMENTAL_ANALYSIS:-false}" \
                "$SELF/tools/gts7l-image.sh"
            tablet flash ;;
        flash)
            # The images tools/dev.sh tablet test built last, without building again.
            grep '^kind=\|^problem=' "$MAIN/out/gts7l/images/SOURCE" || true
            to_bringup
            exec "$SELF/tools/gts7l-android-flash.sh" --yes --keep-data "$MAIN/out/gts7l/images" ;;
        *) die "usage: tools/dev.sh tablet check|update|restore|test|flash" ;;
    esac
}

vm() {
    if (( ${CPUS:-4} > 4 )) && builds_running; then die "CPUS=${CPUS}: more than 4 vCPUs only with no build running"; fi
    (( ${CPUS:-4} <= 8 )) || die "8 vCPUs at most"
    exec "$SELF/tools/run-qemu-aosp17-usb.sh" "$@"
}

usb() {
    local img=${1:-} dev
    [[ -f $img ]] || die "usage: tools/dev.sh usb NEW.img (from tools/mkusb-aosp17.sh)"
    (( EUID )) || die "not as root: it asks for the sudo password itself"
    lsblk -o NAME,SIZE,MODEL,TRAN
    dev=$(lsblk -dno NAME,MODEL,TRAN | awk 'tolower($0) ~ /sandisk/ && $NF == "usb" {print $1}')
    [[ $(wc -w <<<"$dev") == 1 ]] || die "want exactly one SanDisk USB disk, found: '${dev}'"
    exec "$SELF/tools/update-usb-aosp17.sh" --yes "$img" "/dev/$dev"
}

release() {
    local step=${1:-all} date tag rel wd
    date=${RELEASE_DATE:-$(date +%Y%m%d)}; tag=aosp17-$date
    rel=$MAIN/out/release/$tag; wd=$MAIN/out/waydroid-aosp17/release-$date
    [[ $(branch) == main ]] || die "releases come from main"
    fetch_main || die "fetch failed"
    [[ $(g rev-parse HEAD) == $(g rev-parse origin/main) ]] || die "HEAD is not origin/main: pull or push first"
    [[ -z $(g status --porcelain --untracked-files=no) ]] || die "uncommitted changes"
    case $step in
        build)   aosp ;;
        usb)     "$SELF/tools/mkusb-aosp17.sh" ;;
        pack)    "$SELF/tools/waydroid/aosp17-pack.sh" "$wd" ;;
        package) "$SELF/tools/make-release.sh" --tag "$tag" --waydroid "$wd" ;;
        gts7l)
            # The tablet's main build (it carries device firmware: the user decides to ship it).
            local im=$MAIN/out/gts7l/images-main name=android-pc-gts7l-$date
            [[ $(sed -n 's/^kind=//p' "$im/SOURCE") == main ]] || die "$im is not a main build: tools/dev.sh tablet update"
            local c; c=$(sed -n 's/^commit=//p' "$im/SOURCE")
            [[ $c == $(g rev-parse HEAD) ]] || docs_only "$c" HEAD || die "the tablet's build ($c) is not this release's commit: tools/dev.sh tablet update"
            [[ -d $rel ]] || die "no $rel: release package first"
            local st; st=$(mktemp -d "$MAIN/out/release/gts7l.XXXXXX")
            mkdir "$st/$name"
            (cd "$im" && cp --reflink=auto boot.img recovery.img super.img vbmeta.img dtbo.img BUILD SOURCE CHECK.txt "$st/$name/" &&
                grep -v 'AP_gts7l' SHA256SUMS > "$st/$name/SHA256SUMS")
            (cd "$st/$name" && sha256sum -c --quiet SHA256SUMS)
            tar -C "$st" -cf - "$name" | taskset -c 8-15 xz -T8 -6 > "$rel/$name.tar.xz"
            /usr/bin/rm -rf "$st"
            sed -e 1d -e "s/{{DATE}}/$date/g; s/{{TAG}}/$tag/g; s/{{BUILD}}/$(cat "$im/BUILD")/g; s/{{COMMIT}}/${c:0:7}/g" \
                "$SELF/docs/release-INSTALL-gts7l.md" > "$rel/INSTALL-gts7l.md"
            ! grep -n '{{[A-Z]*}}' "$rel/INSTALL-gts7l.md" || die "unfilled placeholder in INSTALL-gts7l.md"
            (cd "$rel" && sha256sum -- $(ls | grep -vx SHA256SUMS) > SHA256SUMS)
            say "$rel/$name.tar.xz and INSTALL-gts7l.md" ;;
        upload)
            [[ -f $rel/SHA256SUMS ]] && (cd "$rel" && sha256sum -c --quiet SHA256SUMS) || die "$rel incomplete"
            local head remote draft built; head=$(g rev-parse HEAD)
            built=$(sed -n 's/.*Source: commit \([0-9a-f]\{7,\}\).*/\1/p' "$rel/NOTES.md" | head -n1)
            [[ -n $built ]] && g cat-file -e "$built^{commit}" 2>/dev/null || die "$rel/NOTES.md names no commit of this repository"
            [[ $head == "$built"* ]] || docs_only "$built" HEAD || die "$rel was packaged at $built, HEAD has changes since: release package again"
            draft=$(gh release view "$tag" --json isDraft --jq .isDraft 2>/dev/null || echo none)
            [[ $draft != false ]] || die "$tag is published: a published release keeps its tag and files; use another RELEASE_DATE"
            # A draft creates no tag, and INSTALL-gts7l.md clones the tag: the tag is HEAD.
            remote=$(g ls-remote --tags origin "refs/tags/$tag" | cut -f1)
            if [[ $remote != "$head" ]]; then
                g tag -f "$tag" "$head" >/dev/null && g push -q -f origin "refs/tags/$tag"
                say "tag $tag pushed at $(g rev-parse --short "$head")"
            fi
            if [[ $draft == none ]]; then
                gh release create "$tag" --draft --verify-tag \
                    --title "android-pc $tag" --notes-file "$rel/NOTES.md" "$rel"/*
            else
                # Upload only what changed (GitHub keeps each asset's sha256), drop stale assets.
                local have f n=0; have=$(gh release view "$tag" --json assets --jq '.assets[] | "\(.digest | sub("^sha256:"; ""))  \(.name)"')
                for f in $(ls "$rel"); do
                    grep -qxF "$(cd "$rel" && sha256sum -- "$f")" <<<"$have" && continue
                    gh release upload "$tag" --clobber "$rel/$f"; say "uploaded $f"; n=$((n + 1))
                done
                for f in $(awk '{print $2}' <<<"$have"); do
                    [[ -e $rel/$f ]] || { gh release delete-asset "$tag" "$f" -y; say "deleted stale asset $f"; }
                done
                say "$n files uploaded, the rest unchanged"
            fi
            say "draft $tag: $(gh release view "$tag" --json url --jq .url); the user publishes it" ;;
        all) local s; for s in build usb pack package gts7l upload; do say "release: $s"; release "$s"; done ;;
        *) die "release steps: build usb pack package gts7l upload all" ;;
    esac
}

status() {
    local br; br=$(branch)
    echo "branch: $br ($(g rev-parse --short HEAD)), $(g rev-list --count HEAD..refs/heads/main) behind main, $(g status --porcelain | wc -l) changed files"
    echo "builds: $(pgrep -ax "$BUILDS" | cut -c1-100 | paste -sd';' || true)"
    echo "VMs: $(pgrep -ax "$VMS" | cut -c1-100 | paste -sd';' || true)"
    echo "waydroid: $(pgrep -f '[w]aydroid (session|container)' >/dev/null && echo running || echo stopped)"
    echo "disk: $(free_gb) GB free on /"
    "$SELF/tools/gts7l-main-update.sh" --check || true
    [[ -d $MAIN/aosp/.repo ]] && { "$SELF/tools/aosp-tree.sh" check 2>&1 | tail -n5 || true; }
}

cmd=${1:-status}; shift || true
case $cmd in
    status|sync|build|aosp|check|merge|end|tablet|vm|usb|release) "$cmd" "$@" ;;
    -h|--help|help) sed -n '2,/^set -euo/p' "$0" | sed '$d; s/^# \{0,1\}//' ;;
    *) die "unknown command $cmd (tools/dev.sh help)" ;;
esac
