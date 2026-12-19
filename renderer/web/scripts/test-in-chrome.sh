#!/usr/bin/env bash
# Runs the web test bundle in Google Chrome, the way CI does.
# Usage: ./test-in-chrome.sh [--timeout-seconds N] [--kotlin-test-arg ARG]...
#
# The bundle has to be built already (`./kotlin task :web:buildWasmJsAppWasmJsTestDebug`, after
# the app bundle on its own), with the Host in testResources (build-host.sh). The Kotlin
# toolchain's own `kotlin test -p wasmJs` only launches open-source Chromium, which cannot
# decode H.264, so this opens the bundle in Google Chrome through browser-tests/run.mjs. There
# is no fallback to Chromium: without Google Chrome this fails.

set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
module_dir="$(cd "$script_dir/.." && pwd)"
renderer_root="$(cd "$module_dir/.." && pwd)"
build_dir="$renderer_root/build"

# Google Chrome where Playwright's channel 'chrome' looks for it.
case "$(uname -s)" in
    Darwin) chrome="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" ;;
    Linux) chrome="/opt/google/chrome/chrome" ;;
    *) chrome="" ;;
esac
if [[ -z "$chrome" || ! -x "$chrome" ]]; then
    echo "Google Chrome is not installed${chrome:+ at $chrome}. The web tests run only in Google Chrome," >&2
    echo "because open-source Chromium cannot decode H.264; install it from https://www.google.com/chrome/" >&2
    exit 1
fi
"$chrome" --version

pages=()
while IFS= read -r page; do pages+=("$page"); done < <(find "$build_dir" -name test.html -type f 2>/dev/null)
if ((${#pages[@]} != 1)); then
    echo "expected one web test bundle under $build_dir, found: ${pages[*]:-none}" >&2
    echo "build it with ./kotlin task :web:buildWasmJsAppWasmJsTestDebug" >&2
    exit 1
fi
bundle="$(dirname "${pages[0]}")"
if [[ ! -f "$bundle/compose_rust_host.wasm" ]]; then
    echo "no compose_rust_host.wasm in $bundle; run web/scripts/build-host.sh before building the bundle" >&2
    exit 1
fi

# The module's npm dependencies, which the toolchain installs into its npm task's output and
# serves at /vendors. There is one install for the application and one for its tests; the
# page under test is the tests', whose install holds the application's dependencies too, so
# that one is served when both are there.
vendors=()
while IFS= read -r directory; do vendors+=("$directory"); done < <(
    find "$build_dir" -type d -name node_modules -path '*web*' -ipath '*npm*' -prune 2>/dev/null
)
if ((${#vendors[@]} > 1)); then
    of_tests=()
    for directory in "${vendors[@]}"; do
        [[ "$directory" == *npmInstallWasmJsTest/node_modules ]] && of_tests+=("$directory")
    done
    ((${#of_tests[@]} == 1)) && vendors=("${of_tests[0]}")
fi
if ((${#vendors[@]} > 1)); then
    echo "more than one npm install for the web module: ${vendors[*]}" >&2
    exit 1
fi
vendor_args=()
((${#vendors[@]} == 1)) && vendor_args=(--vendors "${vendors[0]}")

cd "$module_dir/browser-tests"
npm ci --no-audit --no-fund
npm test
exec node run.mjs "$bundle" ${vendor_args[@]+"${vendor_args[@]}"} "$@"
