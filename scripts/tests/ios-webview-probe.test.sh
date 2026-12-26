#!/usr/bin/env bash
# The iOS webview probe: the runner runs every case, the workflow builds and runs the app, and
# run-probe.sh passes only on the probe's own "ok", with xcrun replaced by a stub.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
probe="$repo/renderer/ios/webview/simulator"

failures=0
check() { if [[ $1 -eq 0 ]]; then echo "ok   - $2"; else echo "FAIL - $2"; failures=$((failures + 1)); fi; }

source_file="$probe/src/WebViewProbe.kt"
cases="$(sed -nE 's/^    fun (fr92_[a-z0-9_]+)\(\).*/\1/p' "$source_file" | sort)"
named="$(sed -nE 's/^ +"(fr92_[a-z0-9_]+)" to \{ (fr92_[a-z0-9_]+)\(\) \},$/\1 \2/p' "$source_file" | sort)"
[[ -n "$cases" && "$(awk '{ print $1 }' <<<"$named")" == "$cases" && "$(awk '{ print $2 }' <<<"$named")" == "$cases" ]]
check $? "the runner names every case and calls the one it names"

workflow="$repo/.github/workflows/test-mobile-webview.yml"
build="$(grep -n 'kotlin build -p iosSimulatorArm64' "$workflow" | head -1 | cut -d: -f1)"
run="$(grep -n 'ios/webview/simulator/run-probe.sh' "$workflow" | head -1 | cut -d: -f1)"
[[ -n "$build" && -n "$run" && "$build" -lt "$run" ]]; check $? "the workflow builds the app, then runs it"

if [[ ! -x /usr/libexec/PlistBuddy ]]; then
    echo "skip - run-probe.sh reads the app with PlistBuddy, which only a Mac has"
    [[ $failures -eq 0 ]] || { echo "$failures failed"; exit 1; }
    exit 0
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
app="$work/probe/build/tasks/bin/Debug-iphonesimulator/simulator.app"
mkdir -p "$app" "$work/bin" "$work/home"
cp "$probe/run-probe.sh" "$work/probe/"
cat > "$app/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict><key>CFBundleIdentifier</key><string>probe.id</string></dict></plist>
PLIST
cat > "$work/bin/xcrun" <<'STUB'
#!/usr/bin/env bash
echo "$*" >> "$CALLS"
case "$2" in
    list)
        printf '%s\n' '== Devices ==' \
            '-- iOS 18.5 --' '    iPhone 16 (AAAAAAAA-0000-0000-0000-000000000001) (Shutdown) ' \
            '-- iOS 26.2 --' '    iPad mini (AAAAAAAA-0000-0000-0000-000000000002) (Shutdown) ' \
            '    iPhone 17 (AAAAAAAA-0000-0000-0000-000000000003) (Booted) ' \
            '    iPhone Air (AAAAAAAA-0000-0000-0000-000000000004) (Shutdown) ' \
            '-- watchOS 26.2 --' '    Watch (AAAAAAAA-0000-0000-0000-000000000005) (Shutdown) ' ;;
    launch) if [[ "$SAYS" == hang ]]; then exec sleep 30; else printf "$SAYS"; fi ;;
esac
STUB
chmod +x "$work/bin/xcrun"

probe_says() {
    : > "$work/calls"
    SAYS="$1" CALLS="$work/calls" HOME="$work/home" WEBVIEW_PROBE_SECONDS=2 PATH="$work/bin:$PATH" \
        bash "$work/probe/run-probe.sh" > "$work/out" 2>&1
}

probe_says 'webview probe: passed a\r\nwebview probe: ok\r\n'; check $? "ok passes"
grep -q 'launch .*AAAAAAAA-0000-0000-0000-000000000003 probe.id' "$work/calls"
check $? "it runs on an iPhone of the newest iOS"
[[ "$(grep -n 'bootstatus' "$work/calls" | cut -d: -f1)" -lt "$(grep -n ' launch ' "$work/calls" | cut -d: -f1)" ]]
check $? "the simulator is booted to the end before the app starts"
! probe_says 'webview probe: 1 failed\r\n'; check $? "a failed case fails"
! probe_says 'webview probe: shared cases: ok\r\n'; check $? "the shared cases' ok is not the probe's"
grep -q 'no verdict' "$work/out"; check $? "an app that ends early is reported"
! probe_says hang; check $? "an app that never ends fails"
grep -q 'did not end' "$work/out"; check $? "and is reported"

[[ $failures -eq 0 ]] || { echo "$failures failed"; exit 1; }
