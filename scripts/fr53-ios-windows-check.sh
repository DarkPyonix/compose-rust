#!/usr/bin/env bash
# Usage: scripts/fr53-ios-windows-check.sh <owner-checks.app> [simulator name or udid]
#
# The several-window cases on an iPad simulator: the UI tests in
# samples/owner-checks/ios/uitests drive the owner-checks sample's windows check as a user
# would. With no simulator named it takes the first iPad there is. A failed case fails, and so
# does a machine with no iPad simulator.
#
# Build the application first, from the repository's root, with the renderer's simulator archive
# (renderer/desktop/scripts/build-ios.sh):
#   COMPOSE_RUST_RENDERER_DIR="$PWD/renderer/build/ios/simulator" \
#     dx build --package sample-owner-checks --platform ios --target aarch64-apple-ios-sim \
#     --features windows-check
#
# The application is removed and installed again before each case. The system keeps an
# application's scenes between launches, so a second scene left by one case would otherwise be on
# the screen at the start of the next. What Xcode builds goes to target/fr53-ios-windows-check/.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
app="${1:-}"
wanted="${2:-}"
bundle=dev.darkpyonix.composerust.samples.ownerchecks
fail() { echo "fr53-ios-windows-check.sh: $*" >&2; exit 1; }

[[ -n "$app" && -f "$app/Info.plist" ]] || fail "no application at '$app'"
[[ "$(plutil -extract CFBundleIdentifier raw "$app/Info.plist")" == "$bundle" ]] ||
    fail "$app is not the owner-checks sample"
# Without these two the system opens one scene and no tab becomes a window, whatever the
# renderer does, so a bundle that lost them is said to have lost them.
[[ "$(plutil -extract UIApplicationSceneManifest.UIApplicationSupportsMultipleScenes raw "$app/Info.plist" 2>/dev/null)" == true ]] ||
    fail "$app/Info.plist does not turn on UIApplicationSupportsMultipleScenes"
plutil -extract NSUserActivityTypes json -o - "$app/Info.plist" 2>/dev/null |
    grep >/dev/null -c '"dev.darkpyonix.composerust.window"' ||
    fail "$app/Info.plist does not name dev.darkpyonix.composerust.window under NSUserActivityTypes"

devices="$(xcrun simctl list devices available | grep -E '^ +.*\([0-9A-F-]{36}\)' || true)"
line="$(grep -F -- "${wanted:-iPad}" <<<"$devices" | head -1 || true)"
[[ -n "$line" ]] || fail "no available simulator matches '${wanted:-iPad}'. Make one: xcrun simctl create iPad <device type> <runtime>"
udid="$(grep -oE '[0-9A-F]{8}(-[0-9A-F]{4}){3}-[0-9A-F]{12}' <<<"$line" | head -1)"
echo "==> $line"

xcrun simctl bootstatus "$udid" -b >/dev/null
project="$repo_root/samples/owner-checks/ios/uitests/WindowsUITests.xcodeproj"
derived="$repo_root/target/fr53-ios-windows-check"
xcode() {
    xcodebuild "$1" -project "$project" -scheme WindowsUITests \
        -destination "id=$udid" -derivedDataPath "$derived" "${@:2}"
}
xcode build-for-testing -quiet

status=0
for name in test_fr53_ipados_second_window_is_a_second_scene \
    test_fr53_ipados_drop_at_edge_requests_a_window; do
    xcrun simctl uninstall "$udid" "$bundle" || true
    xcrun simctl install "$udid" "$app"
    log="$derived/$name.log"
    if xcode test-without-building -only-testing:"WindowsUITests/WindowsUITests/$name" >"$log" 2>&1 &&
        grep -qE "Test Case .*$name.* passed" "$log"; then
        # A name that matches no case also ends well, so the case has to be in the log.
        echo "ok    $name"
    else
        echo "FAIL  $name" >&2
        tail -60 "$log" >&2
        xcrun simctl io "$udid" screenshot "$derived/$name.png" >/dev/null 2>&1 || true
        status=1
    fi
done
exit "$status"
