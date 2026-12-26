#!/usr/bin/env bash
# Usage: renderer/scripts/probe-sources.sh <probe>
#
# Gives a probe project the renderer's own sources, so that it tests exactly what an
# application compiles. The probes are projects of their own (so that the modules they need
# stay out of every other renderer build), and a project's sources are the files under its
# src/. Amper compiles a file that is a link and does not go into a folder that is one, so
# the renderer's folders are rebuilt here as real folders with one link per file. They are
# written fresh each time and are not checked in: a file added to the renderer is in the
# probe on the next run without anyone adding a link for it.
#
# The iOS probe gets a copy of each file instead. The Xcode project Amper writes puts every
# file under src/ it does not compile, Kotlin's included, into the application, and iOS refuses
# to install an application that holds a link to a file outside it.
#
#   android-scroll    renderer/android/scrollprobe       src/shared, src/bridge
#   android-webview   renderer/android/webview/probe     src/shared, src/bridge
#   ios-webview       renderer/ios/webview/simulator     src/renderer, src/webview, cinterop
#
# Run it before building the probe.
set -euo pipefail

renderer="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# One link, or with "copy" one copy, in <to> for every file under <from>, links followed,
# folders kept.
mirror() {
    local from="$1" to="$2" how="${3:-link}" rel
    [[ -d "$from" ]] || { echo "probe-sources.sh: $from is not a folder" >&2; exit 1; }
    rm -rf "$to"
    mkdir -p "$to"
    while IFS= read -r rel; do
        rel="${rel#./}"
        mkdir -p "$to/$(dirname "$rel")"
        if [[ "$how" == copy ]]; then
            cp -L "$from/$rel" "$to/$rel"
        else
            ln -s "$from/$rel" "$to/$rel"
        fi
    done < <(cd "$from" && find -L . -type f | sort)
    [[ -n "$(ls -A "$to")" ]] || { echo "probe-sources.sh: $from has no files" >&2; exit 1; }
}

case "${1:-}" in
    android-scroll)
        mirror "$renderer/android/src/shared" "$renderer/android/scrollprobe/src/shared"
        mirror "$renderer/android/src/bridge" "$renderer/android/scrollprobe/src/bridge" ;;
    android-webview)
        mirror "$renderer/android/src/shared" "$renderer/android/webview/probe/src/shared"
        mirror "$renderer/android/src/bridge" "$renderer/android/webview/probe/src/bridge" ;;
    ios-webview)
        mirror "$renderer/ios/src" "$renderer/ios/webview/simulator/src/renderer" copy
        # What only a renderer with web content has, and the cases the Android probe shares.
        webview="$renderer/ios/webview/simulator/src/webview"
        rm -rf "$webview"
        mkdir -p "$webview"
        cp "$renderer/ios/webview/IosWebViewHosts.kt" "$renderer/ios/webview/WebViewToolkit.kt" \
            "$renderer/android/webview/probe/src/WebViewSharedCases.kt" "$webview/"
        # The C declarations the renderer's sources call, which a module keeps in cinterop/.
        mirror "$renderer/ios/cinterop" "$renderer/ios/webview/simulator/cinterop" ;;
    *)
        echo "usage: probe-sources.sh android-scroll|android-webview|ios-webview" >&2
        exit 2 ;;
esac
