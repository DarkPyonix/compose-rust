#!/usr/bin/env bash
# Usage: renderer/android/webview/probe/run-probe.sh [apk]
#
# Runs the Android webview cases on the device or emulator adb sees: installs the probe app,
# starts it once per mode and waits for each verdict in logcat. "webview probe: ok" passes;
# "webview probe: N failed", or no verdict in 180 s, fails. Every "webview probe:" line is
# printed.
#
# The modes: `shared` (the cases every system passes the same way, and the application scheme
# reported as app://), `process-gone` (the render process is killed), and `unavailable`, run with
# the system WebView package disabled and enabled again afterwards, whatever happens.
#
# Then the app lifecycle and Battery Saver cases (LifecycleProbeActivity, tag
# DxcLifecycleProbe): the app goes home and comes back, Battery Saver goes on and off, and the
# verdict checks that the Host heard PowerModeChanged(Normal), LifecycleStop, LifecycleStart,
# PowerModeChanged(Low) and PowerModeChanged(Normal), in that order and once each. Battery
# Saver is turned off and the battery state reset afterwards, whatever happens.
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

run_mode() {
    local mode="$1" lines=""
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
        sleep 1
    done
    echo "== $mode"
    echo "$lines"
    echo "run-probe.sh: no verdict from the $mode cases in 180 s" >&2
    # What the app and the system said of it. The last lines of the whole log are three
    # minutes after the start and say nothing of it.
    adb logcat -d | grep -E "$package|AndroidRuntime|WebViewFactory|WebViewUpdate|ANR in|ActivityManager: (Start proc|Process|Killing)" | tail -200 >&2 || true
    return 1
}

# The package the system draws WebViews from now, e.g. com.google.android.webview.
webview_package() {
    adb shell dumpsys webviewupdate | sed -n 's/^ *Current WebView package (name, version): (\([^,]*\),.*/\1/p' | head -1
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

run_lifecycle() {
    local ok=0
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
    if [[ "$ok" -ne 0 ]]; then
        adb logcat -d | tail -200 >&2
    fi
    return "$ok"
}

# Runs the web screen's cases, pressing Back and tapping whenever the probe asks for it.
run_web_screen() {
    local lines="" wants=0 done_wants=0
    adb shell am force-stop "$package"
    adb logcat -c
    adb shell am start -W -n "$package/dev.darkpyonix.composerust.ui.platform.WebScreenProbeActivity" >/dev/null
    for _ in $(seq 1 240); do
        lines="$(adb logcat -d -s DxcWebScreenProbe:I | grep 'web screen probe:' || true)"
        grep -qE 'web screen probe: (ok|[0-9]+ failed)$' <<<"$lines" && break
        wants="$(grep -c 'web screen probe: want ' <<<"$lines" || true)"
        if [[ "$wants" -gt "$done_wants" ]]; then
            case "$(grep 'web screen probe: want ' <<<"$lines" | tail -1)" in
                *"want back") adb shell input keyevent KEYCODE_BACK ;;
                *"want tap") adb shell input tap 300 700 ;;
            esac
            done_wants="$wants"
        fi
        sleep 1
    done
    echo "== web screen"
    echo "$lines"
    grep -qE 'web screen probe: ok$' <<<"$lines" && return 0
    adb logcat -d | grep -E "$package|dxc-web-screen|AndroidRuntime|ActivityManager: (Start proc|Process|Killing)" | tail -200 >&2 || true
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
    adb shell pm disable-user --user 0 "$provider" >/dev/null
    run_mode unavailable || status=1
    adb shell pm enable "$provider" >/dev/null
fi
exit "$status"
