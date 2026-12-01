#!/usr/bin/env bash
# Claude Code hook: keep the checkout on top of main before any edit.
#   main-sync.sh session  SessionStart: fetch, fast-forward main, report.
#   main-sync.sh pre      PreToolUse (Edit|Write|NotebookEdit): block the edit
#                         while HEAD lacks main or origin/main.
# origin is fetched only at session start and when a local branch other than
# the current one gained commits (other sessions committing or merging).

mode=${1:-pre}
cd "${CLAUDE_PROJECT_DIR:-.}" 2>/dev/null || exit 0
git rev-parse --git-dir >/dev/null 2>&1 || exit 0

cur=$(git symbolic-ref --quiet --short HEAD)
stamp="$(git rev-parse --path-format=absolute --git-common-dir)/claude-main-sync.${cur//\//_}.refs"

# Fingerprint of the local branches, without the one this checkout is on
# (its own commits are not a reason to fetch), except main itself.
refs_fp() {
  git for-each-ref --format='%(refname:short) %(objectname)' refs/heads |
    awk -v cur="$cur" '$1 != cur || cur == "main"' | sha1sum | cut -d' ' -f1
}

fp=$(refs_fp)
if [[ $mode == session || $fp != "$(cat "$stamp" 2>/dev/null)" ]]; then
  timeout 20 git fetch -q origin main 2>/dev/null ||
    echo "main-sync: git fetch origin main failed (offline?); using the last fetched origin/main" >&2
fi

# On main with a clean tree: fast-forward to origin/main ourselves.
if [[ $cur == main ]] && git rev-parse -q --verify origin/main >/dev/null &&
  ! git merge-base --is-ancestor origin/main HEAD; then
  if [[ -z $(git status --porcelain --untracked-files=no) ]]; then
    git merge -q --ff-only origin/main 2>/dev/null &&
      echo "main-sync: fast-forwarded main to origin/main ($(git rev-parse --short HEAD))"
  fi
fi

missing=()
for ref in main origin/main; do
  git rev-parse -q --verify "$ref" >/dev/null || continue
  git merge-base --is-ancestor "$ref" HEAD || missing+=("$ref")
done

refs_fp >"$stamp"

((${#missing[@]})) || exit 0

msg="HEAD (${cur:-detached}) does not contain ${missing[*]}. Project rule: pull main before editing."
if [[ $cur == main ]]; then
  msg+=" Run: git pull --ff-only origin main (commit or stash local changes first)."
else
  msg+=" Run: git fetch origin main && git merge origin/main main, resolve conflicts, then edit."
fi

if [[ $mode == session ]]; then
  echo "main-sync: $msg"
  exit 0
fi
echo "main-sync: $msg" >&2
exit 2
