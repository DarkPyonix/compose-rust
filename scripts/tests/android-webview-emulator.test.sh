#!/usr/bin/env bash
# The webview and web screen cases run on an emulator image without Google Play services.
# WebView takes fonts from their provider when they are there, and Android ends a process
# together with a provider it uses. Play services restart themselves on a new emulator, so a
# web screen was ended part way for a reason that has nothing to do with the renderer.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
workflow="$root/.github/workflows/test-mobile-webview.yml"

targets="$(sed -n 's/^ *target: *//p' "$workflow")"
if [[ "$targets" != default ]]; then
    echo "not ok - $workflow starts an emulator with the target \"$targets\", not \"default\"" >&2
    exit 1
fi
echo "ok - the webview cases run without Google Play services"
