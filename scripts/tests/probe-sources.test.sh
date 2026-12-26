#!/usr/bin/env bash
# The probe projects compile the renderer's own sources. Amper compiles a file that is a link
# and does not go into a folder that is one, which is how three probe builds once saw none of
# the renderer. renderer/scripts/probe-sources.sh rebuilds the folders with a link per file;
# (a copy per file for iOS, whose application may hold no link); this checks what it leaves, and that every workflow building a probe runs it first.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo/renderer/scripts/probe-sources.sh"

failures=0
pass() { echo "ok   - $1"; }
fail() { echo "FAIL - $1"; failures=$((failures + 1)); }
check() { if [[ $1 -eq 0 ]]; then pass "$2"; else fail "$2"; fi; }

# No folder under a probe's src is a link: Amper would compile nothing in it.
links="$(find "$repo/renderer/android/scrollprobe/src" "$repo/renderer/android/webview/probe/src" \
    "$repo/renderer/ios/webview/simulator/src" -type l -exec test -d {} \; -print 2>/dev/null)"
[[ -z "$links" ]]; check $? "no probe source folder is a link${links:+ ($links)}"

sources_of() {
    case "$1" in
        android-scroll) echo "android/scrollprobe/src/shared android/scrollprobe/src/bridge" ;;
        android-webview) echo "android/webview/probe/src/shared android/webview/probe/src/bridge" ;;
        ios-webview) echo "ios/webview/simulator/src/renderer ios/webview/simulator/cinterop" ;;
    esac
}
origin_of() {
    case "$1" in
        */src/shared) echo "android/src/shared" ;;
        */src/bridge) echo "android/src/bridge" ;;
        */src/renderer) echo "ios/src" ;;
        */cinterop) echo "ios/cinterop" ;;
    esac
}

for probe in android-scroll android-webview ios-webview; do
    bash "$script" "$probe" >/dev/null 2>&1; check $? "$probe: the script runs"
    for dir in $(sources_of "$probe"); do
        origin="$repo/renderer/$(origin_of "$dir")"
        want="$(cd "$origin" && find -L . -type f | sort)"
        have="$(cd "$repo/renderer/$dir" 2>/dev/null && find -L . -type f | sort)"
        [[ -n "$want" && "$want" == "$have" ]]; check $? "$probe: $dir has every file of $(origin_of "$dir")"
        real="$(find "$repo/renderer/$dir" -type d -mindepth 0 | wc -l | tr -d ' ')"
        linked="$(find "$repo/renderer/$dir" -type l -exec test -d {} \; -print | wc -l | tr -d ' ')"
        [[ "$real" -ge 1 && "$linked" -eq 0 ]]; check $? "$probe: $dir is made of real folders"
        git -C "$repo" check-ignore -q "renderer/$dir/"; check $? "$probe: $dir is not checked in"
    done
done

for file in IosWebViewHosts WebViewToolkit WebViewSharedCases; do
    [[ -f "$repo/renderer/ios/webview/simulator/src/webview/$file.kt" ]]; check $? "ios-webview: src/webview has $file.kt"
done
git -C "$repo" check-ignore -q renderer/ios/webview/simulator/src/webview/; check $? "ios-webview: src/webview is not checked in"
links="$(find "$repo/renderer/ios/webview/simulator/src" -type l | head -3)"
[[ -z "$links" ]]; check $? "ios-webview: src holds no link, which iOS would refuse in the application${links:+ ($links)}"

bash "$script" nothing >/dev/null 2>&1; [[ $? -eq 2 ]]; check $? "a probe nobody knows is refused"

# Every workflow step that builds a probe comes after the step that links its sources.
before() { # <workflow> <probe> <pattern of the build step>
    local file="$repo/.github/workflows/$1" link build
    link="$(grep -n "probe-sources.sh $2" "$file" | head -1 | cut -d: -f1)"
    build="$(grep -n "$3" "$file" | head -1 | cut -d: -f1)"
    [[ -n "$link" && -n "$build" && "$link" -lt "$build" ]]
    check $? "$1 links $2 before it builds the probe"
}
before test-android.yml android-scroll 'working-directory: renderer/android/scrollprobe'
before test-mobile-webview.yml android-webview 'working-directory: renderer/android/webview/probe'
before test-mobile-webview.yml ios-webview 'working-directory: renderer/ios/webview/simulator'

[[ $failures -eq 0 ]] || { echo "$failures failed"; exit 1; }
