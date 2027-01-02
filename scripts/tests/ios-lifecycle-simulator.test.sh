#!/usr/bin/env bash
# The application going to the background and coming back, on the iOS simulator: the smoke
# host runs, Safari is put in front of it, the application is brought back, and the host has
# to have heard `Background` and then `Foreground`, once each.
#
# It needs the simulator renderer (renderer/desktop/scripts/build-ios.sh) and a Mac with a
# simulator. Where there is none it says so and passes, so that the shell tests run
# everywhere; the job that builds the iOS renderer sets DXC_REQUIRE_IOS_SIMULATOR=1, and
# there a missing renderer is a failure.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
archive="$repo/renderer/build/ios/simulator/libcompose_rust_renderer.a"

fr93_ios_app_goes_to_background_and_back_on_the_simulator() {
    "$repo/renderer/desktop/scripts/ios-smoke-test.sh" --lifecycle
}

if [[ ! -f "$archive" ]] || ! command -v xcrun >/dev/null 2>&1; then
    if [[ "${DXC_REQUIRE_IOS_SIMULATOR:-0}" == "1" ]]; then
        echo "FAIL - no simulator renderer at $archive, or no xcrun"
        exit 1
    fi
    echo "skip - no iOS simulator renderer here (build-ios.sh makes one)"
    exit 0
fi

if fr93_ios_app_goes_to_background_and_back_on_the_simulator; then
    echo "ok   - fr93_ios_app_goes_to_background_and_back_on_the_simulator"
else
    echo "FAIL - fr93_ios_app_goes_to_background_and_back_on_the_simulator"
    exit 1
fi
