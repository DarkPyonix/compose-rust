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
# Build the app first, from this folder:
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
    adb logcat -d | tail -200 >&2
    return 1
}

# The package the system draws WebViews from now, e.g. com.google.android.webview.
webview_package() {
    adb shell dumpsys webviewupdate | sed -n 's/^ *Current WebView package (name, version): (\([^,]*\),.*/\1/p' | head -1
}

status=0
run_mode shared || status=1
run_mode process-gone || status=1

provider="$(webview_package)"
if [[ -z "$provider" ]]; then
    echo "run-probe.sh: could not tell which package provides WebView" >&2
    status=1
else
    trap 'adb shell pm enable "$provider" >/dev/null 2>&1 || true' EXIT
    adb shell pm disable-user --user 0 "$provider" >/dev/null
    run_mode unavailable || status=1
    adb shell pm enable "$provider" >/dev/null
fi
exit "$status"
