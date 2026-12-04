#!/usr/bin/env bash
# Makes the Kotlin toolchain's wasm browser tests run in Google Chrome.
# Usage: CHROME_BIN=<google-chrome> use-google-chrome.sh
#
# The toolchain (Amper, inside the Kotlin CLI) runs a wasmJs test page through Playwright. It
# installs Playwright's own Chromium build with `playwright install chromium --no-shell` and
# launches it with the channel fixed to "chromium"; it has no setting for another browser.
# Open-source Chromium has no H.264 decoder, so the media tests need Google Chrome.
#
# So this installs that same Chromium first, with the Playwright version the toolchain
# carries, and puts a launcher for Google Chrome where its executable was. The toolchain's
# own install then finds the browser already installed and leaves it alone, and the launch
# starts Chrome. The script ends by asking that executable for its version, and fails unless
# Google Chrome answers.
set -euo pipefail

chrome="${CHROME_BIN:-}"
if [[ -z "$chrome" ]]; then
    chrome="$(command -v google-chrome || command -v google-chrome-stable || true)"
fi
if [[ -z "$chrome" || ! -x "$chrome" ]]; then
    echo "no Google Chrome found; set CHROME_BIN to its executable" >&2
    exit 1
fi
if ! "$chrome" --version | grep -q '^Google Chrome '; then
    echo "$chrome is not Google Chrome: $("$chrome" --version)" >&2
    exit 1
fi

# The Playwright version is the one the toolchain bundles, so the browser revision installed
# here is the one it looks for. The toolchain has to have been provisioned already, which
# any earlier ./kotlin command in the job does.
cli_roots=("$HOME/.cache/JetBrains/Kotlin/cli" "$HOME/Library/Caches/JetBrains/Kotlin/cli")
jar=""
for root in "${cli_roots[@]}"; do
    [[ -d "$root" ]] || continue
    jar="$(find "$root" -path '*/lib/*' -name 'playwright-[0-9]*.jar' | sort | tail -1)"
    [[ -n "$jar" ]] && break
done
if [[ -z "$jar" ]]; then
    echo "no Playwright in the Kotlin toolchain; run a ./kotlin command first" >&2
    exit 1
fi
version="$(basename "$jar" .jar)"
version="${version#playwright-}"
echo "the toolchain runs Playwright $version"

npx --yes "playwright@$version" install chromium --no-shell

browsers="${PLAYWRIGHT_BROWSERS_PATH:-$HOME/.cache/ms-playwright}"
replaced=0
for executable in "$browsers"/chromium-*/chrome-linux*/chrome; do
    [[ -f "$executable" ]] || continue
    rm "$executable"
    printf '#!/bin/sh\nexec "%s" "$@"\n' "$chrome" > "$executable"
    chmod +x "$executable"
    echo "$executable now starts $("$executable" --version)"
    "$executable" --version | grep -q '^Google Chrome ' || {
        echo "$executable does not start Google Chrome" >&2
        exit 1
    }
    replaced=$((replaced + 1))
done
if ((replaced == 0)); then
    echo "Playwright installed no Chromium under $browsers" >&2
    exit 1
fi
