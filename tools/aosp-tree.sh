#!/bin/bash
# Check (and fill in) the shared AOSP tree aosp/ against this checkout's patch set: every AOSP
# project must be its repo HEAD plus exactly
#   tools/waydroid/aosp17-patches/<project, / as +>.patch      (first)
#   tools/patches/aosp17-*.patch listed for it in tools/patches/aosp17-projects.tsv (in order)
# The tree is shared by every session and worktree, so a patch a test branch applied and never
# reverted, or one a merged branch added and nobody applied, ends up in (or missing from) every
# later image. tools/gts7l-image.sh records the result; tools/gts7l-main-update.sh builds only
# from a tree that passes.
#
#   tools/aosp-tree.sh [check]   report per project: ok, missing (patch set not applied at all),
#                                differs (anything else: partly applied, extra changes); exit 1
#                                when any project is not ok
#   tools/aosp-tree.sh apply     apply the patch set to projects that are exactly at HEAD, then
#                                check. Never reverts or overwrites a change.
# Only tracked files are compared (untracked files a patch adds count). Projects under
# prebuilts/ whose only changes are deleted files (pruned toolchains) are ok.
set -uo pipefail
SRC="$(cd "$(dirname "$0")/.." && pwd)"
ROOT=$SRC
[[ -d $ROOT/aosp ]] || ROOT="$(cd "$(git -C "$SRC" rev-parse --path-format=absolute --git-common-dir)/.." && pwd)"
AOSP=$ROOT/aosp
MODE=${1:-check}
[[ $MODE == check || $MODE == apply ]] || { echo "usage: $0 [check|apply]" >&2; exit 2; }

declare -A PATCHES   # project -> newline-separated patch paths, in order
add() { PATCHES[$1]+="$2"$'\n'; }
for p in "$SRC"/tools/waydroid/aosp17-patches/*.patch; do
    [[ -e $p ]] && add "$(basename "$p" .patch | tr + /)" "$p"
done
while IFS=$'\t' read -r patch proj; do
    [[ -z $patch || $patch == \#* ]] && continue
    [[ -f $SRC/tools/patches/$patch ]] || { echo "aosp-tree: $patch listed but missing" >&2; exit 2; }
    add "$proj" "$SRC/tools/patches/$patch"
done < "$SRC/tools/patches/aosp17-projects.tsv"
for p in "$SRC"/tools/patches/aosp17-*.patch; do
    grep -q "^$(basename "$p")"$'\t' "$SRC/tools/patches/aosp17-projects.tsv" ||
        { echo "aosp-tree: $(basename "$p") has no line in tools/patches/aosp17-projects.tsv" >&2; exit 2; }
done

# Projects with local changes to tracked files, plus every project that should have patches.
mapfile -t changed < <(cd "$AOSP" && while read -r p; do
    [[ -n $(git -C "$p" status --porcelain --untracked-files=no 2>/dev/null | head -1) ]] && echo "$p"
done < .repo/project.list)
mapfile -t projects < <(printf '%s\n' "${changed[@]}" "${!PATCHES[@]}" | sed '/^$/d' | sort -u)

tmp=$(mktemp -d); trap '/usr/bin/rm -rf "$tmp"' EXIT
bad=0
for proj in "${projects[@]}"; do
    g=(git -C "$AOSP/$proj")
    mapfile -t list < <(printf '%s' "${PATCHES[$proj]:-}")
    # Expected tree: HEAD plus the patch set, built in a scratch index (the project's own index
    # and work tree are not touched).
    export GIT_INDEX_FILE=$tmp/index
    "${g[@]}" read-tree HEAD
    for p in "${list[@]}"; do
        "${g[@]}" apply --cached "$p" 2>/dev/null || { echo "differs:  $proj ($(basename "$p") does not apply on HEAD)"; bad=1; unset GIT_INDEX_FILE; continue 2; }
    done
    want=$("${g[@]}" write-tree)
    unset GIT_INDEX_FILE
    if [[ ${#list[@]} -eq 0 && $proj == prebuilts/* ]] &&
        [[ -z $("${g[@]}" diff --name-only --diff-filter=d HEAD) ]]; then
        continue   # pruned prebuilts
    fi
    # Paths that differ from HEAD in the work tree or in the expected tree.
    mapfile -t paths < <({ "${g[@]}" diff --name-only HEAD; "${g[@]}" diff --name-only HEAD "$want"; } | sort -u)
    blob() { "${g[@]}" rev-parse -q --verify "$1:$2" 2>/dev/null || echo none; }
    wt()   { [[ -f $AOSP/$proj/$1 || -L $AOSP/$proj/$1 ]] && "${g[@]}" hash-object --no-filters -- "$1" || echo none; }
    diff=() at_head=1
    for f in "${paths[@]}"; do
        w=$(wt "$f")
        [[ $w == "$(blob "$want" "$f")" ]] || diff+=("$f")
        [[ $w == "$(blob HEAD "$f")" ]] || at_head=
    done
    (( ${#diff[@]} == 0 )) && { [[ $MODE == check ]] || echo "ok:       $proj"; continue; }
    if [[ -n $at_head && ${#list[@]} -gt 0 ]]; then
        if [[ $MODE == apply ]]; then
            ok=1
            for p in "${list[@]}"; do "${g[@]}" apply "$p" || { ok=; break; }; done
            [[ -n $ok ]] && { echo "applied:  $proj (${#list[@]} patches)"; continue; }
            echo "differs:  $proj (applying failed half way: fix by hand)"; bad=1; continue
        fi
        echo "missing:  $proj (${#list[@]} patches not applied; tools/aosp-tree.sh apply)"; bad=1; continue
    fi
    echo "differs:  $proj: ${diff[*]:0:6}$( (( ${#diff[@]} > 6 )) && echo " (+$(( ${#diff[@]} - 6 )) more)")"
    bad=1
done
(( bad )) && { echo "aosp-tree: aosp/ does not match this checkout's patch set"; exit 1; }
echo "aosp-tree: ok (${#PATCHES[@]} patched projects)"
