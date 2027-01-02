#!/usr/bin/env bash
# Usage: renderer/android/webview/probe/run-probe.sh [apk]
#
# Runs the Android webview cases on the device or emulator adb sees: installs the probe app,
# starts it once per mode and waits for each verdict in logcat. "webview probe: ok" passes;
# "webview probe: N failed", an app that is gone, or no verdict in 180 s, fails. Every
# "webview probe:" line is printed.
#
# Android ends an app together with a system process whose content provider it uses. On a new
# emulator Google Play services restarts while the cases run, and it is the provider of
# WebView's fonts. That says nothing of the renderer, so a mode the system ended for that
# reason, by its own log, is run again, once.
#
# The modes: `shared` (the cases every system passes the same way, and the application scheme
# reported as app://), `process-gone` (the render process is killed), and `unavailable`, run with
# the system WebView package disabled and enabled again afterwards, whatever happens.
#
# Then the app lifecycle and Battery Saver cases (LifecycleProbeActivity, tag
# DxcLifecycleProbe): the app goes home and comes back, Battery Saver goes on and off, and the
# verdict checks that the Host heard PowerModeChanged(Normal), LifecycleStop, LifecycleStart,
# PowerModeChanged(Low) and PowerModeChanged(Normal), in that order and once each. Battery
# Saver is turned off and the battery state reset afterwards, whatever happens. A new emulator
# still updates its own apps, which changes every app's resource paths, and Android then makes
# the Activity again, without what it had recorded. The Activity says which change ended it, and
# those cases are run again, once.
#
# Then the web screen (WebScreenProbeActivity, tag DxcWebScreenProbe): a page in the app's
# `:web` process, opened, held to its origins, brought forward, closed, left with Back and
# killed. The probe asks for what only the outside can do with "want back" and "want tap" lines.
#
# Build the app first, from this folder, with the renderer's sources linked in:
#   ../../../scripts/probe-sources.sh android-webview
#   ../../../kotlin build
# with the fork's window modules in mavenLocal (renderer/scripts/publish-window-mobile.sh).
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
apk="${1:-$(find "$here/build" -name '*.apk' ! -name '*unsigned*' 2>/dev/null | head -1)}"
[[ -n "$apk" && -f "$apk" ]] || { echo "run-probe.sh: no probe APK; build the probe first" >&2; exit 1; }
package=dev.darkpyonix.composerust.webviewprobe
activity=dev.darkpyonix.composerust.ui.platform.WebViewProbeActivity

adb install -r "$apk" >/dev/null

# The system's log line for ending the app because a provider it used died, if there is one.
ended_with_provider() {
    adb logcat -d -s ActivityManager:I |
        grep -E "Killing [0-9]+:$package/[^ ]+ \(adj [0-9-]+\): depends on provider" | head -1 || true
}

run_mode() {
    local mode="$1" again="${2:-}" lines="" seen="" ended=""
    adb shell am force-stop "$package"
    adb logcat -c
    adb shell am start -n "$package/$activity" --es mode "$mode" >/dev/null
    for _ in $(seq 1 180); do
        lines="$(adb logcat -d -s DxcWebViewProbe:I | grep 'webview probe:' || true)"
        if grep -qE 'webview probe: (ok|[0-9]+ failed)$' <<<"$lines"; then
            echo "== $mode"
            echo "$lines"
            grep -qE 'webview probe: ok$' <<<"$lines"
            return
        fi
        if adb shell pidof "$package" >/dev/null; then
            seen=1
        elif [[ -n "$seen" ]]; then
            ended="$(ended_with_provider)"
            if [[ -n "$ended" && -z "$again" ]]; then
                echo "run-probe.sh: the system ended the app in the $mode cases, running them again: $ended" >&2
                run_mode "$mode" again
                return
            fi
            break
        fi
        sleep 1
    done
    echo "== $mode"
    echo "$lines"
    if [[ -n "$seen" ]] && ! adb shell pidof "$package" >/dev/null; then
        echo "run-probe.sh: the app ended before a verdict from the $mode cases ${ended:+($ended)}" >&2
    else
        echo "run-probe.sh: no verdict from the $mode cases in 180 s" >&2
    fi
    # What the app and the system said of it. The last lines of the whole log are three
    # minutes after the start and say nothing of it.
    adb logcat -d | grep -E "$package|AndroidRuntime|WebViewFactory|WebViewUpdate|ANR in|ActivityManager: (Start proc|Process|Killing)" | tail -200 >&2 || true
    return 1
}

# The package the system draws WebViews from now, e.g. com.google.android.webview.
webview_package() {
    adb shell dumpsys webviewupdate | sed -n 's/^ *Current WebView package (name, version): (\([^,]*\),.*/\1/p' | head -1
}

# Waits up to 120 s until the system has noticed that no package provides WebView, which it says
# in the log. `pm disable-user` returns before that, and an app started in between is given the
# package that was just turned off and crashes in it. Clear the log before turning it off.
wait_no_webview() {
    for _ in $(seq 1 120); do
        if adb logcat -d -s WebViewUpdateServiceImpl:E | grep >/dev/null -c 'Could not find valid WebView package'; then
            return 0
        fi
        sleep 1
    done
    echo "run-probe.sh: the system still had a WebView 120 s after $provider was disabled" >&2
    return 1
}

lifecycle_activity=dev.darkpyonix.composerust.ui.platform.LifecycleProbeActivity

lifecycle_lines() {
    adb logcat -d -s DxcLifecycleProbe:I | grep 'lifecycle probe:' || true
}

# Waits up to 30 s until $2 (default 1) "lifecycle probe:" lines match $1.
wait_lifecycle() {
    local want="${2:-1}" seen
    for _ in $(seq 1 30); do
        seen="$(grep -cE "lifecycle probe: $1" <<<"$(lifecycle_lines)" || true)"
        [[ "$seen" -ge "$want" ]] && return 0
        sleep 1
    done
    echo "run-probe.sh: no \"lifecycle probe: $1\" line in 30 s" >&2
    return 1
}

# Battery Saver on (1) or off (0). `cmd power set-mode` is the shell's switch; the global
# setting is the older one, used when the command is missing.
battery_saver() {
    adb shell cmd power set-mode "$1" >/dev/null 2>&1 || adb shell settings put global low_power "$1"
}

restore_power() {
    battery_saver 0 >/dev/null 2>&1 || true
    adb shell dumpsys battery reset >/dev/null 2>&1 || true
}

# The Activity's own line for being made again because of a configuration change, if there is one.
remade_by_configuration() {
    lifecycle_lines | grep -E 'ended, configuration changes 0x0*[1-9a-f]' | head -1 || true
}

run_lifecycle() {
    local again="${1:-}" ok=0 remade
    adb shell am force-stop "$package"
    # The system refuses Battery Saver while the device charges, and an emulator always
    # reports a charger, so the battery is unplugged for the run.
    adb shell dumpsys battery unplug
    battery_saver 0
    sleep 2
    adb logcat -c
    adb shell am start -W -n "$package/$lifecycle_activity" >/dev/null
    wait_lifecycle 'event PowerModeChanged\(Normal\)$' || ok=1
    adb shell input keyevent KEYCODE_HOME
    wait_lifecycle 'event LifecycleStop$' || ok=1
    adb shell am start -W -n "$package/$lifecycle_activity" >/dev/null
    wait_lifecycle 'event LifecycleStart$' || ok=1
    battery_saver 1
    wait_lifecycle 'event PowerModeChanged\(Low\)$' || ok=1
    battery_saver 0
    wait_lifecycle 'event PowerModeChanged\(Normal\)$' 2 || ok=1
    # Off again: the same value twice must reach the Host once, which the verdict counts.
    battery_saver 0
    sleep 2
    adb shell am start -n "$package/$lifecycle_activity" --es step verdict >/dev/null
    wait_lifecycle '(ok|[0-9]+ failed)$' || ok=1
    echo "== lifecycle"
    lifecycle_lines
    grep -qE 'lifecycle probe: ok$' <<<"$(lifecycle_lines)" || ok=1
    remade="$(remade_by_configuration)"
    if [[ "$ok" -ne 0 && -n "$remade" && -z "$again" ]]; then
        echo "run-probe.sh: the system made the Activity again in the lifecycle cases, running them again: $remade" >&2
        run_lifecycle again
        return
    fi
    if [[ "$ok" -ne 0 ]]; then
        adb logcat -d | tail -200 >&2
    fi
    return "$ok"
}

# Runs the web screen's cases, pressing Back and tapping whenever the probe asks for it.
run_web_screen() {
    local lines="" wants=0 done_wants=0 size
    # The middle of the screen, whatever its size: an emulator's may be 320 by 640.
    size="$(adb shell wm size | tr -d '\r' | sed -n 's/.*size: //p' | tail -1)"
    adb logcat -G 16M
    adb shell am force-stop "$package"
    adb logcat -c
    adb shell am start -W -n "$package/dev.darkpyonix.composerust.ui.platform.WebScreenProbeActivity" >/dev/null
    for _ in $(seq 1 240); do
        lines="$(adb logcat -d -s DxcWebScreenProbe:I | grep 'web screen probe:' || true)"
        grep -qE 'web screen probe: (ok|[0-9]+ failed)$' <<<"$lines" && break
        wants="$(grep -c 'web screen probe: want ' <<<"$lines" || true)"
        if [[ "$wants" -gt "$done_wants" ]]; then
            done_wants=$((done_wants + 1))
            case "$(grep 'web screen probe: want ' <<<"$lines" | sed -n "${done_wants}p")" in
                *"want back") adb shell input keyevent KEYCODE_BACK ;;
                *"want tap") adb shell input tap $((${size%x*} / 2)) $((${size#*x} / 2)) ;;
            esac
        fi
        sleep 1
    done
    echo "== web screen"
    echo "$lines"
    grep -qE 'web screen probe: ok$' <<<"$lines" && return 0
    # From the start of the cases: what ended a page or its process is long before the end.
    adb logcat -d | grep -E " (dxc-web-screen|AndroidRuntime|DEBUG|libc|chromium|cr_[A-Za-z]+) *:|ActivityManager: (Start proc|Process|Killing|Scheduling)" | head -600 >&2 || true
    return 1
}

status=0
trap restore_power EXIT
run_lifecycle || status=1
restore_power
run_mode shared || status=1
run_mode process-gone || status=1
run_web_screen || status=1

provider="$(webview_package)"
if [[ -z "$provider" ]]; then
    echo "run-probe.sh: could not tell which package provides WebView" >&2
    status=1
else
    trap 'adb shell pm enable "$provider" >/dev/null 2>&1 || true; restore_power' EXIT
    adb logcat -c
    adb shell pm disable-user --user 0 "$provider" >/dev/null
    { wait_no_webview && run_mode unavailable; } || status=1
    adb shell pm enable "$provider" >/dev/null
fi
exit "$status"
