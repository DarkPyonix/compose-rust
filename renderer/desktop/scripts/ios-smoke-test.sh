#!/usr/bin/env bash
# Links the same minimal C host the desktop smoke test uses against the iOS static library,
# wraps it in an app bundle, and runs it on the simulator (after build-ios.sh).
#
# The host source is shared with the desktop test on purpose: `desktop/c/smoke_host.c` is the
# stand-in for the Rust Host, it implements the five `compose_rust_host_*` functions and
# calls `compose_rust_renderer_run` from `main`, and none of that changes on iOS. If the
# same file draws the same tree on both platforms, the C ABI really is the same.
#
# Usage: ios-smoke-test.sh [--device-name "<simulator>"] [--screenshot <path>]
#                          [--await-click [seconds]] [--navigation] [--lifecycle]
#
# --lifecycle puts another application in front and comes back, and fails unless the host
# heard the application go to the background once and return to the foreground once, in
# that order.
#
# --navigation wraps the smoke host's screen in a navigation with two destinations. On
# iOS 26 that is what the renderer turns into the system's own tab bar and title bar, and
# the default tree has no navigation at all, so a screenshot taken without this flag shows
# nothing of that chrome.
#
# --await-click keeps the app up and waits for someone to tap the button, then
# checks that the tap reached the Rust handler. simctl has no tap command, so
# event dispatch on iOS cannot be checked without a person; CI runs without
# this flag and proves startup and rendering only.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NATIVE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
PROJECT_DIR="$(cd "$NATIVE_DIR/.." && pwd)"
BUNDLE_ID="dev.darkpyonix.composerust.smoke"

die() {
    echo "error: $1" >&2
    shift
    local line
    for line in "$@"; do echo "       $line" >&2; done
    exit 1
}

device_name=""
screenshot=""
await_click=0
await_seconds=120
navigation=0
lifecycle=0
while [[ $# -gt 0 ]]; do
    case "$1" in
        --device-name) device_name="${2:-}"; shift 2 ;;
        --screenshot) screenshot="${2:-}"; shift 2 ;;
        --navigation) navigation=1; shift ;;
        --lifecycle) lifecycle=1; shift ;;
        --await-click)
            await_click=1
            if [[ "${2:-}" =~ ^[0-9]+$ ]]; then await_seconds="$2"; shift 2; else shift; fi
            ;;
        -h|--help) sed -n '2,25p' "$0"; exit 0 ;;
        *) die "unknown argument '$1'" ;;
    esac
done

archive="$PROJECT_DIR/build/ios/simulator/libcompose_rust_renderer.a"
[[ -f "$archive" ]] || die "$archive not found" \
    "fix: run $SCRIPT_DIR/build-ios.sh first"
[[ -f "$NATIVE_DIR/c/smoke_host.c" ]] || die "missing $NATIVE_DIR/c/smoke_host.c"
command -v xcrun >/dev/null 2>&1 || die "xcrun not found" "fix: xcode-select --install"

sdk_path="$(xcrun --sdk iphonesimulator --show-sdk-path)" ||
    die "the iphonesimulator SDK is not installed" \
        "fix: install Xcode, then xcodebuild -downloadPlatform iOS"

app="$PROJECT_DIR/build/ios/ComposeRustSmoke.app"
rm -rf "$app"
mkdir -p "$app"

echo "==> linking the smoke host against the renderer"
# -export_dynamic keeps the host's five functions in the executable's dynamic symbol table.
# The renderer resolves them with dlsym at run time (see IosHostConnection.kt), and without
# this the linker has no reason to list functions that nothing in the image references.
xcrun clang \
    -target arm64-apple-ios15.0-simulator \
    -isysroot "$sdk_path" \
    -O2 \
    -o "$app/ComposeRustSmoke" \
    "$NATIVE_DIR/c/smoke_host.c" \
    "$archive" \
    -Wl,-export_dynamic \
    -lc++ -lsqlite3 -lz \
    -framework UIKit -framework Foundation -framework CoreGraphics -framework CoreText \
    -framework CoreFoundation -framework QuartzCore -framework Metal -framework MetalKit \
    -framework CoreServices -framework ImageIO -framework UniformTypeIdentifiers \
    -framework AudioToolbox -framework AVFoundation -framework CoreMedia -framework MediaPlayer -framework Security

cat > "$app/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleExecutable</key><string>ComposeRustSmoke</string>
    <key>CFBundleIdentifier</key><string>$BUNDLE_ID</string>
    <key>CFBundleName</key><string>ComposeRustSmoke</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>1.0</string>
    <key>CFBundleVersion</key><string>1</string>
    <key>LSRequiresIPhoneOS</key><true/>
    <key>MinimumOSVersion</key><string>15.0</string>
    <key>UILaunchScreen</key><dict/>
    <!-- Compose for iOS refuses to start without it: it caps the frame rate at 60Hz. -->
    <key>CADisableMinimumFrameDurationOnPhone</key><true/>
    <key>UIDeviceFamily</key><array><integer>1</integer></array>
</dict>
</plist>
PLIST

# Everything from here is compose-rust-ios run, the simulator runner applications use:
# it picks or makes the device, boots it, installs and launches the bundle with the
# renderer's test markers on, and waits for the renderer to say it drew its first frame.
# What is left here is what only the smoke host can say: that the measure round trip
# agreed, with --await-click that a tap reached it, and with --lifecycle that it heard the
# application leave the screen and come back.
out="$PROJECT_DIR/build/ios/smoke-run"
rm -rf "$out"
run_args=(run "$app" --out "$out" --expect-mark measure)
[[ -n "$device_name" ]] && run_args+=(--device "$device_name")
[[ -n "$screenshot" ]] && run_args+=(--screenshot "$screenshot")
(( navigation )) && run_args+=(--env COMPOSE_RUST_SMOKE_NAVIGATION=1)
if (( await_click )); then
    # simctl has no tap command, so a person taps; Simulator.app has to be showing the
    # device for there to be anything to tap.
    open -a Simulator
    run_args+=(--expect-mark clicked --timeout "$(( await_seconds + 120 ))")
    echo "==> tap 'click me' in the simulator (waiting up to ${await_seconds}s after start)"
fi

if (( lifecycle )); then
    run_args+=(--expect-mark background --expect-mark foreground)
fi

repo_root="$(cd "$PROJECT_DIR/.." && pwd)"
log="$out/console.log"
said="$PROJECT_DIR/build/ios/smoke-run.log"
# Built first, so that the run in the background below starts at once and what cargo says
# is not mixed with what the run says.
(cd "$repo_root" && cargo build --quiet --release --package compose-rust-ios)
"$repo_root/target/release/compose-rust-ios" "${run_args[@]}" 2>"$said" &
run_pid=$!

# Waits up to $1 seconds for the mark $2, and gives up as soon as the run has ended.
await_mark() {
    local waited
    for (( waited = 0; waited < $1; waited++ )); do
        grep -q "compose-rust: mark $2" "$log" 2>/dev/null && return 0
        kill -0 "$run_pid" 2>/dev/null || return 1
        sleep 1
    done
    return 1
}

# When either wait fails there is nothing to do here: the run is still watching for the
# marks and says which one never came.
if (( lifecycle )) && await_mark 180 measure; then
    # Another application in front sends this one to the background, and launching it again
    # while it runs brings it back. The host marks each as it hears it.
    device="$(sed -nE 's/^==> launching .* \(([-0-9A-Fa-f]{36})\)$/\1/p' "$said" | head -1)"
    [[ -n "$device" ]] || { kill "$run_pid" 2>/dev/null || true; die "the run did not name its simulator" "Output: $said"; }
    echo "==> putting Safari in front, then coming back"
    xcrun simctl launch "$device" com.apple.mobilesafari >/dev/null
    if await_mark 30 background; then
        xcrun simctl launch "$device" "$BUNDLE_ID" >/dev/null
    fi
fi

code=0
wait "$run_pid" || code=$?
cat "$said" >&2
if [[ $code -ne 0 ]]; then
    [[ -f "$log" ]] && cat "$log"
    case $code in
        1) die "a mark the run waits for never came, or a protocol error was reported" "Result: $out/result.json" ;;
        2) die "the renderer drew no first frame in time" "Result: $out/result.json" ;;
        3) die "the smoke host ended before it was done" \
            "Crash reports and the simulator log are in $out" ;;
        *) die "compose-rust-ios run could not run the smoke host (exit $code)" "Result: $out/result.json" ;;
    esac
fi

# The host measures its own label twice from inside a frame, once as text and once as the
# node the renderer drew, and the two answers have to be the same numbers.
grep -q "compose_rust_renderer_measure: agree" "$log" || die \
    "the measure round trip did not agree, or never ran" \
    "Console log: $log"
grep -q "compose_rust_host_init" "$log" || die \
    "the renderer never called compose_rust_host_init" "Console log: $log"
if (( await_click )); then
    grep -q "dispatch_event: click" "$log" || die \
        "no tap reached the host within ${await_seconds}s" \
        "Either nobody tapped the button, or hit testing does not reach compose_rust_host_dispatch_event on iOS." \
        "Console log: $log"
    echo
    echo "ok: a tap reached the host handler on iOS"
fi

if (( lifecycle )); then
    heard="$(grep -o "lifecycle [A-Za-z]*" "$log" | tr '\n' ' ')"
    [[ "$heard" == "lifecycle Background lifecycle Foreground " ]] || die \
        "the host did not hear the application go to the background once and come back once" \
        "It heard: ${heard:-nothing}" \
        "Console log: $log"
    echo
    echo "ok: the host heard the application go to the background and come back"
fi

echo
echo "ok: the renderer ran on the simulator and called back into the host"
