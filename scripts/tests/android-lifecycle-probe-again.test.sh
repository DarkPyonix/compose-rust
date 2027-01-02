#!/usr/bin/env bash
# run-probe.sh's lifecycle cases are run again, once, when Android made the Activity again
# because of a configuration change, and only then. Drives the script's own function over a
# stand-in adb whose log is one file a run.
set -uo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$root/renderer/android/webview/probe/run-probe.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failed=0

# The functions of the script, without what it runs.
sed -n '/^lifecycle_activity=/,/^status=0$/p' "$script" | sed '$d' > "$work/functions.sh"

# run_case <what> <wanted status> <wanted runs> <log of run 1> <log of run 2>
run_case() {
    printf '%b' "$4" > "$work/log-1"
    printf '%b' "$5" > "$work/log-2"
    echo 0 > "$work/runs"
    (
        set -euo pipefail
        package=probe
        sleep() { :; }
        adb() {
            case "$*" in
                "logcat -c") echo $(($(cat "$work/runs") + 1)) > "$work/runs" ;;
                "logcat -d"*) cat "$work/log-$(cat "$work/runs")" ;;
            esac
        }
        . "$work/functions.sh"
        run_lifecycle
    ) > "$work/out" 2>&1
    local status=$? runs
    runs="$(cat "$work/runs")"
    if [[ "$status" == "$2" && "$runs" == "$3" ]]; then
        echo "ok   $1"
    else
        echo "FAIL $1: status $status after $runs runs, wanted $2 after $3"
        cat "$work/out"
        failed=1
    fi
}

p='lifecycle probe: '
heard="${p}event PowerModeChanged(Normal)\n${p}event LifecycleStop\n${p}event LifecycleStart\n${p}event PowerModeChanged(Low)\n${p}event PowerModeChanged(Normal)\n"
good="${heard}${p}ok\n"
bad="${heard}${p}2 failed\n"
remade="${p}ended, configuration changes 0x80000000\n${bad}"
left="${p}ended, configuration changes 0x0\n${bad}"
run_case "a pass is not run again" 0 1 "$good" "$bad"
run_case "an Activity made again is run again" 0 2 "$remade" "$good"
run_case "only once" 1 2 "$remade" "$remade"
run_case "a failure of the renderer is not run again" 1 1 "$bad" "$good"
run_case "an Activity that ended by itself is not run again" 1 1 "$left" "$good"
exit "$failed"
