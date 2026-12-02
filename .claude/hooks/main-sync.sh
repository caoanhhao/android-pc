#!/usr/bin/env bash
# Claude Code SessionStart hook: start every session from the latest main.
# Fetches origin/main, then fast-forwards main (on main) or merges main and
# origin/main into the session branch (in a worktree). Never blocks; with local
# changes or a conflict it leaves the tree as it was and reports.

cd "${CLAUDE_PROJECT_DIR:-.}" 2>/dev/null || exit 0
git rev-parse --git-dir >/dev/null 2>&1 || exit 0
# Last line, whatever happened above: does the tablet run main (CLAUDE.md "Tablet")?
trap '[[ -x tools/gts7l-main-update.sh ]] && timeout 10 tools/gts7l-main-update.sh --check 2>/dev/null' EXIT

timeout 20 git fetch -q origin main 2>/dev/null ||
  echo "main-sync: git fetch origin main failed (offline?); using the last fetched origin/main"

cur=$(git symbolic-ref --quiet --short HEAD)
if [[ -n $(git status --porcelain --untracked-files=no) ]]; then
  echo "main-sync: local changes in ${cur:-HEAD}; not pulling. Commit or stash, then pull main."
  exit 0
fi

for ref in origin/main main; do
  git rev-parse -q --verify "$ref" >/dev/null || continue
  git merge-base --is-ancestor "$ref" HEAD && continue
  if [[ $cur == main ]]; then
    git merge -q --ff-only "$ref" >/dev/null 2>&1 ||
      echo "main-sync: main cannot fast-forward to $ref; pull it by hand."
  elif ! git merge -q --no-edit "$ref" >/dev/null 2>&1; then
    git merge --abort 2>/dev/null
    echo "main-sync: merging $ref into ${cur:-HEAD} conflicts; merge it by hand."
    continue
  fi
  echo "main-sync: ${cur:-HEAD} updated with $ref ($(git rev-parse --short HEAD))"
done
exit 0
