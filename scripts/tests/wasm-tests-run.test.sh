#!/usr/bin/env bash
# Usage: ./scripts/tests/wasm-tests-run.test.sh
#
# The web renderer's tests run in a browser. For a long time the wasmJs leg of Test only
# compiled them, so a broken web renderer passed. This checks that the leg runs them, in
# Google Chrome, against a built Host, after skiko's module has been checked.
#
# Google Chrome because open-source Chromium cannot decode H.264, which the media tests need.
# The toolchain's own `kotlin test -p wasmJs` only launches Chromium and has no setting for
# another browser, so the leg runs the test bundle through renderer/web/browser-tests/run.mjs,
# which launches Playwright's channel 'chrome'. Replacing the browser binary the toolchain
# installs is not an acceptable way round that, so the workflow must not touch it.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
workflow="$repo_root/.github/workflows/test.yml"
harness="$repo_root/renderer/web/browser-tests"

failures=0
fail() { echo "  FAIL: $1" >&2; failures=$((failures + 1)); }

echo "wasm tests run"

grep -qF '{"platform":"wasmJs","runs-on":"ubuntu-latest","test":true}' "$workflow" ||
    fail "the wasmJs entry of the renderer matrix does not run its tests (test:true)"

# A step of the renderer job, from its name to the next step.
step() { awk -v name="$1" 'index($0, "- name: " name) {on=1; print; next} on && /^      - name: /{exit} on' "$workflow"; }
line_of() { grep -nF -- "- name: $1" "$workflow" | head -1 | cut -d: -f1; }

chrome_step="$(step 'Run the web tests in Google Chrome')"
if [[ -z "$chrome_step" ]]; then
    fail "test.yml has no step that runs the web tests in Google Chrome"
else
    grep -qF "if: matrix.platform == 'wasmJs'" <<<"$chrome_step" || fail "the Chrome step is not on the wasmJs leg"
    grep -qF 'run: ./renderer/web/scripts/test-in-chrome.sh' <<<"$chrome_step" ||
        fail "the Chrome step does not run renderer/web/scripts/test-in-chrome.sh"
    grep -qE 'continue-on-error|\|\| *true' <<<"$chrome_step" && fail "the Chrome step must fail the job when a test fails"
fi

test_step="$(step 'Test the renderer')"
grep -qF "if: matrix.test && matrix.platform != 'wasmJs'" <<<"$test_step" ||
    fail "the toolchain's test step must run for every tested platform but wasmJs, which runs in Chrome instead"

if grep -qE 'ms-playwright|PLAYWRIGHT_BROWSERS_PATH|use-google-chrome' "$workflow"; then
    fail "test.yml touches Playwright's browser install; the browser is chosen by run.mjs's channel"
fi

# The Host is built before the bundles, and every check comes before the tests.
chrome_line="$(line_of 'Run the web tests in Google Chrome')"
host_line="$(line_of 'Build the Host for the web tests')"
bundle_line="$(line_of 'Build the web app bundle on its own first')"
skiko_line="$(line_of 'Check that every bundle carries the same, whole skiko.wasm')"
grep -qF 'renderer/web/scripts/build-host.sh' <<<"$(step 'Build the Host for the web tests')" ||
    fail "test.yml does not build the Host for the web tests"
if [[ -z "$host_line" || -z "$bundle_line" || -z "$skiko_line" || -z "$chrome_line" ]]; then
    fail "a step of the wasmJs leg is missing (Host, app bundle, skiko check or Chrome)"
else
    ((host_line < bundle_line)) || fail "the Host is built after the bundles, so the test bundle would not carry it"
    ((skiko_line < chrome_line)) || fail "skiko.wasm is checked after the tests run"
fi

# The script CI and test-boundary.sh share: Google Chrome or nothing, the harness from its lock
# file with its own tests first, and the npm dependencies served at /vendors.
in_chrome="$repo_root/renderer/web/scripts/test-in-chrome.sh"
boundary="$repo_root/renderer/web/scripts/test-boundary.sh"
if [[ -x "$in_chrome" ]]; then
    for needle in 'Google Chrome.app/Contents/MacOS/Google Chrome' '/opt/google/chrome/chrome' \
        'npm ci' 'npm test' 'node run.mjs' '--vendors' 'compose_rust_host.wasm'; do
        grep -qF -- "$needle" "$in_chrome" || fail "test-in-chrome.sh no longer has: $needle"
    done
    grep -qiE 'chromium-|ms-playwright|channel:.?.chromium' "$in_chrome" && fail "test-in-chrome.sh falls back to Chromium"
else
    fail "$in_chrome is missing or not executable"
fi
grep -qF 'test-in-chrome.sh' "$boundary" || fail "test-boundary.sh does not run the tests through test-in-chrome.sh"
grep -v '^ *#' "$boundary" | grep >/dev/null -cE '\./kotlin test' && fail "test-boundary.sh still runs kotlin test, which launches Chromium"
app="$(grep -n 'buildWasmJsAppWasmJsDebug$' "$boundary" | head -1 | cut -d: -f1)"
testbundle="$(grep -n 'buildWasmJsAppWasmJsTestDebug' "$boundary" | head -1 | cut -d: -f1)"
if [[ -z "$app" || -z "$testbundle" ]] || ((app > testbundle)); then
    fail "test-boundary.sh does not build the app bundle on its own before the test bundle"
fi

# The harness: launched as Google Chrome, checked to be Google Chrome, pinned by a lock file.
run="$harness/run.mjs"
if [[ -f "$run" ]]; then
    grep -qF "channel: 'chrome'" "$run" || fail "run.mjs does not launch Playwright's channel 'chrome'"
    grep -qF "brands.includes('Google Chrome')" "$run" || fail "run.mjs does not check that the browser is Google Chrome"
    grep -qF 'testRun.problems()' "$run" || fail "run.mjs does not fail on the problems TestRun reports"
    grep -qF 'pageerror' "$run" || fail "run.mjs does not fail on a page error"
    grep -qF "pass --vendors" "$run" || fail "run.mjs does not refuse a bundle that needs /vendors without one"
else
    fail "$run is missing"
fi
grep -qE '"playwright-core": "[0-9]+\.[0-9]+\.[0-9]+"' "$harness/package.json" 2>/dev/null ||
    fail "package.json does not pin an exact playwright-core version"
grep -qF 'serve.test.mjs' "$harness/package.json" 2>/dev/null ||
    fail "npm test does not run the /vendors route test (serve.test.mjs)"
grep -qF "VENDORS_PREFIX = '/vendors'" "$harness/serve.mjs" 2>/dev/null ||
    fail "serve.mjs does not serve the npm dependencies at /vendors"
grep -qF '"node_modules/playwright-core"' "$harness/package-lock.json" 2>/dev/null ||
    fail "package-lock.json does not lock playwright-core"

if ((failures > 0)); then
    echo "$failures failure(s)" >&2
    exit 1
fi
echo "ok    the wasmJs leg runs the web tests in Google Chrome against a built Host"
