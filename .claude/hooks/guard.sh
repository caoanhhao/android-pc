#!/usr/bin/env bash
# Claude Code PreToolUse hook (Bash and the Terminal panel's run_in_terminal): the CLAUDE.md rules
# that a command line can break, enforced before it runs. Builds, VMs, the USB stick, the tablet
# and releases go through tools/dev.sh, which applies the rest (tools/dev.sh help).
# Denies with the reason (the model reads it and uses the right command); asks the user for a
# commit whose diff holds an e-mail address other than the public one.
set -uo pipefail
in=$(cat)
tool=$(jq -r '.tool_name // ""' <<<"$in")
cmd=$(jq -r '.tool_input.command // ""' <<<"$in")
[[ -n $cmd ]] || exit 0
cd "${CLAUDE_PROJECT_DIR:-.}" 2>/dev/null || exit 0

decide() { # deny|ask REASON
    jq -n --arg d "$1" --arg r "$2" \
        '{hookSpecificOutput: {hookEventName: "PreToolUse", permissionDecision: $d, permissionDecisionReason: $r}}'
    exit 0
}
deny() { decide deny "CLAUDE.md rule: $*"; }

# The command words of each simple command: VAR=value prefixes and wrappers (env, nohup, flock
# LOCK, timeout N, nice, setsid, bash, exec, time, sudo) skipped; prints "word args..." per line.
commands() {
    sed -E 's/(\&\&|\|\||[;|&()`]|\$\()/\n/g' <<<"$1" | while read -r line; do
        set -f; set -- $line; set +f
        while (( $# )); do
            case $1 in
                *=*) shift ;;
                env|nohup|nice|setsid|exec|time|command|builtin|sudo|bash|sh|zsh|-*) shift ;;
                flock|timeout|chrt|ionice) shift; while [[ ${1:-} == -* ]]; do shift; done; shift ;;
                taskset) shift; [[ ${1:-} == -* ]] && shift; shift ;;
                *) break ;;
            esac
        done
        (( $# )) && echo "$*"
    done
}

# Never a write of a whole disk image to a block device (the stick keeps userdata).
grep -qE '\bdd\b.*\bof=/dev/(sd|nvme|mmcblk|disk/)' <<<"$cmd" &&
    deny "never dd to a disk; the USB stick is updated in place: tools/dev.sh usb NEW.img (Terminal panel)"

# Never the P-cores 0-7 (degraded i7-13700K, docs/aosp-build.md \"Flaky host\").
while read -r list; do
    for r in ${list//,/ }; do
        lo=${r%-*}; [[ $lo =~ ^[0-9]+$ ]] && (( lo < 8 )) && deny "CPUs $list include the P-cores 0-7; builds run on E-cores 8-15"
    done
done < <(grep -oE '(taskset +(-[a-z]+ +)*|BUILD_CPUS=|VM_CPUS=)[0-9][0-9,-]*' <<<"$cmd" | grep -oE '[0-9][0-9,-]*$')

# Waydroid: never without the container guard (an AOSP 17 container shut down host /);
# the container service stays disabled.
if grep -qE 'systemctl\b.*\b(enable|unmask)\b.*waydroid' <<<"$cmd"; then
    deny "waydroid-container.service stays disabled (docs/waydroid-aosp17.md)"
fi
if grep -qE 'waydroid +(session +start|show-full-ui|init|upgrade|container +(start|restart))|systemctl\b.*\b(start|restart)\b.*waydroid' <<<"$cmd"; then
    tools/waydroid/container-guard.sh check >/dev/null 2>&1 ||
        deny "the Waydroid container guard is missing: tools/waydroid/container-guard.sh install (Terminal panel, sudo) first; never start Waydroid without it"
fi

# A release stays a draft: the user publishes it.
grep -qE 'gh +release +edit\b.*--draft(=| +)false' <<<"$cmd" && deny "the user publishes releases; leave the draft"
if grep -qE 'gh +release +create\b' <<<"$cmd" && ! grep -q -- '--draft' <<<"$cmd"; then
    deny "releases are drafts: tools/dev.sh release upload"
fi

# sudo in Bash has no tty: run_in_terminal, where the user types the password.
if [[ $tool == Bash ]] && grep -qE '(^|[;&|(] *)sudo +' <<<"$cmd" && ! grep -qE 'sudo +(-[a-zA-Z]*n|--non-interactive)' <<<"$cmd"; then
    deny "sudo needs the Terminal panel: run it with run_in_terminal (or sudo -n)"
fi

# Builds, VMs, the stick, the tablet, releases: through tools/dev.sh.
while read -r word rest; do
    base=${word##*/}
    case $base in
        dev.sh) continue ;;
        m|mm|mmm|mma|mmma)
            deny "AOSP builds: tools/dev.sh aosp [STEP...] (PC images) or tools/dev.sh build m -j8 <module> (one module or image at a time, never a full m)" ;;
        limited-build.sh) deny "builds: tools/dev.sh build CMD... (waits for other builds, takes the build lock)" ;;
        aosp17-build.sh) deny "PC images: tools/dev.sh aosp [STEP...]" ;;
        gts7l-kernel.sh|gts7l-firmware.sh|gts7l-mesa.sh|gts7l-bringup.sh|gts7l-image.sh|nvidia-build.sh|gki-build.sh)
            deny "builds: tools/dev.sh build tools/$base ...; the tablet's main: tools/dev.sh tablet update; a test build: tools/dev.sh tablet test" ;;
        gts7l-android-flash.sh|gts7l-netflash.sh)
            deny "the tablet: tools/dev.sh tablet test (keeps data) or tools/dev.sh tablet restore" ;;
        run-qemu-aosp17-usb.sh|qemu-system-*|launch_cvd|cvd|run_cvd|crosvm)
            deny "VMs: tools/dev.sh vm (one VM at a time across sessions)" ;;
        update-usb-aosp17.sh) deny "the stick: tools/dev.sh usb NEW.img, typed in the Terminal panel" ;;
        make|ninja|cargo|siso)
            if [[ " $rest " =~ \ -j\ ?([0-9]+) ]]; then
                (( BASH_REMATCH[1] > 8 )) && deny "-j${BASH_REMATCH[1]}: -j8 at most"
            elif [[ " $rest " =~ \ -j\  ]]; then deny "a bare -j: -j8 at most"; fi ;;
    esac
done < <(commands "$cmd")

# A commit: e-mail addresses other than the public one need the user's OK.
if grep -qE '(^|[;&|(] *)git +(-C +[^ ]+ +)?commit\b' <<<"$cmd"; then
    dir=$(grep -oE 'git +-C +[^ ]+ +commit' <<<"$cmd" | awk '{print $3}')
    mails=$( { git -C "${dir:-.}" diff --cached; git -C "${dir:-.}" diff; } 2>/dev/null | grep '^+' |
        grep -oE '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}' | sort -u | grep -vxF 'caoanhhao2@gmail.com' | paste -sd' ')
    [[ -n $mails ]] && decide ask "the diff adds e-mail addresses: $mails. Commit anyway?"
fi
exit 0
