#!/usr/bin/env bash
# compose-rust-ios on a Mac with Xcode and a simulator: the checks that need the real
# tools, which its Rust tests stand in for everywhere else.
#
# Usage: scripts/tests/ios-tool.test.sh <check>...
#
#   fr94_sample_bundle_runs_on_the_simulator
#   fr95_sample_runs_to_its_first_frame_on_the_simulator
#   fr94_host_symbols_are_exported
#   fr94_device_link_refuses_unsigned_and_calls_the_hook
#   fr95_a_crashing_app_reports_its_crash
#   fr93_ios_app_goes_to_background_and_back_on_the_simulator
#   fr94_out_of_tree_crate_bundles_with_the_released_renderer
#
# The Samples test's iOS job runs them after build-sample-ios.sh has bundled every sample
# and build-ios.sh has built both renderer slices. Without IOS_TOOL_CI=1 the script says it
# skipped and passes, so a sweep of scripts/tests/ on any machine does not try to boot a
# simulator. Output goes under $IOS_TOOL_OUT (default .scratch/ios-tool-test/).
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

if [[ "${IOS_TOOL_CI:-}" != 1 ]]; then
    echo "skip  compose-rust-ios checks: they need Xcode, a simulator and the built renderer (IOS_TOOL_CI=1)"
    exit 0
fi

out_root="${IOS_TOOL_OUT:-$repo_root/.scratch/ios-tool-test}"
mkdir -p "$out_root"
tool="$repo_root/target/release/compose-rust-ios"
sample_app="$repo_root/renderer/build/ios/samples/sample-academic.app"
failures=0

fail() {
    echo "FAIL  $1" >&2
    shift
    local line
    for line in "$@"; do echo "      $line" >&2; done
    failures=$((failures + 1))
}
pass() { echo "ok    $1"; }

ensure_tool() {
    [[ -x "$tool" ]] || cargo build --quiet --release --package compose-rust-ios || exit 1
}

fr94_sample_bundle_runs_on_the_simulator() {
    local out="$out_root/academic"
    rm -rf "$out"
    if "$tool" run "$sample_app" --out "$out" --screenshot "$out/academic.png"; then
        pass "the academic bundle drew its first frame on the simulator"
    else
        fail "the academic bundle did not run to its first frame" "$(cat "$out/result.json" 2>/dev/null)"
    fi
}

fr95_sample_runs_to_its_first_frame_on_the_simulator() {
    local out="$out_root/academic-ready"
    rm -rf "$out"
    "$tool" run "$sample_app" --expect-mark ready --screenshot "$out/academic.png" --out "$out"
    local code=$?
    if [[ $code -ne 0 ]]; then
        fail "run --expect-mark ready exited $code" "$(cat "$out/result.json" 2>/dev/null)"
    elif [[ ! -s "$out/academic.png" ]]; then
        fail "run passed and wrote no screenshot"
    elif ! grep -q '"exit_code": 0' "$out/result.json"; then
        fail "result.json does not say 0" "$(cat "$out/result.json")"
    else
        pass "the academic sample printed its ready mark and was photographed"
    fi
}

fr94_host_symbols_are_exported() {
    if ! codesign --verify --deep --strict "$sample_app"; then
        fail "codesign --verify --deep --strict refuses $sample_app"
        return
    fi
    local exported symbol
    exported="$(nm -gU "$sample_app/sample-academic")"
    for symbol in compose_rust_host_init compose_rust_host_dispatch_event compose_rust_host_render_frame; do
        if ! grep -q " _$symbol\$" <<<"$exported"; then
            fail "$symbol is not in the executable's dynamic symbols" \
                "The renderer finds the Host with dlsym; the link needs -Wl,-export_dynamic."
            return
        fi
    done
    pass "the bundle is signed and exports the Host's boundary functions"
}

fr94_device_link_refuses_unsigned_and_calls_the_hook() {
    local renderer="$repo_root/renderer/build/ios/device" out record app
    if out="$("$tool" build --manifest-path samples/academic/Cargo.toml --target device \
        --renderer "$renderer" 2>&1)"; then
        fail "an unsigned device build was not refused"
        return
    fi
    if ! grep -q "\[ios\] signing_identity" <<<"$out"; then
        fail "the refusal does not name [ios] signing_identity" "$out"
        return
    fi
    record="$out_root/sign-command.txt"
    rm -f "$record"
    if ! "$tool" build --manifest-path samples/academic/Cargo.toml --target device --ipa \
        --renderer "$renderer" --sign-command "printf '%s\n' >> '$record'"; then
        fail "the device build with a sign command failed"
        return
    fi
    app="$repo_root/target/aarch64-apple-ios/debug/bundle/ios/Academic.app"
    if [[ "$(wc -l <"$record" | tr -d ' ')" != 1 || "$(cat "$record")" != "$app" ]]; then
        fail "the sign command was not called once with the .app" "$(cat "$record")"
        return
    fi
    if ! plutil -lint "$app/Info.plist" >/dev/null || ! grep -q UIRequiredDeviceCapabilities "$app/Info.plist"; then
        fail "the device Info.plist is not valid or does not require arm64"
        return
    fi
    if [[ ! -s "${app%.app}.ipa" || ! -s "${app%.app}.ipa.sha256" ]]; then
        fail "--ipa wrote no .ipa and .sha256 beside $app"
        return
    fi
    pass "a device build links, stops without signing facts, and hands the bundle to the sign command"
}

fr95_a_crashing_app_reports_its_crash() {
    local fixture="$repo_root/scripts/tests/ios-crash-fixture" out="$out_root/crash"
    if ! "$tool" build --manifest-path "$fixture/Cargo.toml" --target sim \
        --renderer "$repo_root/renderer/build/ios/simulator"; then
        fail "the crash fixture did not bundle"
        return
    fi
    rm -rf "$out"
    "$tool" run "$fixture/target/aarch64-apple-ios-sim/debug/bundle/ios/CrashFixture.app" \
        --timeout 120 --out "$out"
    local code=$?
    if [[ $code -ne 3 ]]; then
        fail "a crashing application exited $code, not 3" "$(cat "$out/result.json" 2>/dev/null)"
    elif [[ ! -d "$out/crash-reports" && ! -s "$out/unified.log" ]]; then
        fail "a crash left no crash report and no simulator log in $out"
    else
        pass "a crashing application is reported as a crash, with its evidence"
    fi
}

fr93_ios_app_goes_to_background_and_back_on_the_simulator() {
    # The fixture prints a mark each time the Host hears the application left the screen
    # or came back. compose-rust-ios run watches for both while this function puts
    # Settings in front of it and then launches the fixture again, which brings the
    # running process back rather than starting a new one.
    local fixture="$repo_root/scripts/tests/ios-lifecycle-fixture" out="$out_root/lifecycle"
    local bundle_id="dev.darkpyonix.composerust.tests.lifecyclefixture"
    if ! "$tool" build --manifest-path "$fixture/Cargo.toml" --target sim \
        --renderer "$repo_root/renderer/build/ios/simulator"; then
        fail "the lifecycle fixture did not bundle"
        return
    fi
    rm -rf "$out"
    mkdir -p "$out"
    "$tool" run "$fixture/target/aarch64-apple-ios-sim/debug/bundle/ios/LifecycleFixture.app" \
        --expect-mark ready --expect-mark background --expect-mark foreground \
        --timeout 240 --out "$out" &
    local run_pid=$! waited=0
    until grep -q "compose-rust: mark ready" "$out/console.log" 2>/dev/null; do
        if ! kill -0 "$run_pid" 2>/dev/null || [[ $waited -ge 180 ]]; then
            wait "$run_pid"
            fail "the lifecycle fixture never printed its ready mark" "$(cat "$out/result.json" 2>/dev/null)"
            return
        fi
        sleep 1
        waited=$((waited + 1))
    done
    sleep 2
    xcrun simctl launch booted com.apple.Preferences >/dev/null ||
        fail "could not put Settings in front of the fixture"
    sleep 3
    xcrun simctl launch booted "$bundle_id" >/dev/null ||
        fail "could not bring the fixture back to the front"
    wait "$run_pid"
    local code=$?
    local order
    order="$(grep -oE "compose-rust: mark (background|foreground)" "$out/console.log" | head -2 | tr '\n' ' ')"
    if [[ $code -ne 0 ]]; then
        fail "run exited $code waiting for the background and foreground marks" "$(cat "$out/result.json" 2>/dev/null)"
    elif [[ "$order" != "compose-rust: mark background compose-rust: mark foreground " ]]; then
        fail "the Host did not see the background before the foreground" "saw: $order"
    else
        pass "the Host saw LifecycleStop and then LifecycleStart as the application left and came back"
    fi
}

fr94_out_of_tree_crate_bundles_with_the_released_renderer() {
    # The fixture depends on compose-rust from crates.io at the version being released,
    # and the tool downloads that version's renderer from its GitHub release.
    local version fixture="$out_root/ios-bundle-fixture"
    version="$(sed -n 's/^version = "\(.*\)"$/\1/p' compose-rust/Cargo.toml | head -1)"
    rm -rf "$fixture"
    cp -R scripts/tests/ios-bundle-fixture "$fixture"
    rm -rf "$fixture/target"
    sed -i '' "s/^compose-rust = \".*\"$/compose-rust = \"=$version\"/" "$fixture/Cargo.toml"
    if ! (cd "$fixture" && "$tool" build --target sim); then
        fail "the fixture outside the workspace did not bundle against compose-rust $version"
        return
    fi
    if "$tool" run "$fixture/target/aarch64-apple-ios-sim/debug/bundle/ios/BundleFixture.app" \
        --expect-mark ready --out "$out_root/fixture"; then
        pass "a crate outside the repository bundles and runs with the released renderer"
    else
        fail "the fixture bundle did not run to its ready mark" "$(cat "$out_root/fixture/result.json" 2>/dev/null)"
    fi
}

[[ $# -gt 0 ]] || { echo "usage: $0 <check>..." >&2; exit 2; }
ensure_tool
for check in "$@"; do
    if [[ "$(type -t "$check")" != function || "$check" != fr9* ]]; then
        echo "unknown check $check" >&2
        exit 2
    fi
    "$check"
done
exit "$failures"
