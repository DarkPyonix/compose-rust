#!/usr/bin/env bash
# Usage: ./scripts/tests/wasm-tests-run.test.sh
#
# The web renderer's tests run in a browser. For a long time the wasmJs leg of Test only
# compiled them, so a broken web renderer passed. This checks that the leg runs them, that
# the Host they load is built first, and that the browser they run in is Google Chrome:
# open-source Chromium cannot decode H.264, which the media tests need.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
workflow="$repo_root/.github/workflows/test.yml"
chrome_script="$repo_root/.github/scripts/web/use-google-chrome.sh"

failures=0
fail() { echo "  FAIL: $1" >&2; failures=$((failures + 1)); }

echo "wasm tests run"

grep -qF '{"platform":"wasmJs","runs-on":"ubuntu-latest","test":true}' "$workflow" ||
    fail "the wasmJs entry of the renderer matrix does not run its tests (test:true)"

# A step of the renderer job, from its name to the next step.
step() { awk -v name="$1" '$0 ~ "- name: " name {on=1; print; next} on && /^      - name: /{exit} on' "$workflow"; }

test_step="$(step 'Test the renderer')"
grep -qF 'if: matrix.test' <<<"$test_step" || fail "the renderer test step no longer runs on matrix.test"
grep -qE 'kotlin test -p \$\{\{ matrix\.platform \}\}' <<<"$test_step" ||
    fail "the renderer test step no longer runs ./kotlin test for the matrix platform"
grep -qE 'continue-on-error' <<<"$test_step" && fail "the renderer test step must fail the job when a test fails"

chrome_step="$(step 'Put Google Chrome where the web tests start their browser')"
[[ -n "$chrome_step" ]] || fail "test.yml has no step that sets Google Chrome up for the web tests"
grep -qF "if: matrix.platform == 'wasmJs'" <<<"$chrome_step" || fail "the Chrome step is not on the wasmJs leg"
grep -qE 'CHROME_BIN: .*google-chrome' <<<"$chrome_step" || fail "the Chrome step does not name Google Chrome in CHROME_BIN"
grep -qF '.github/scripts/web/use-google-chrome.sh' <<<"$chrome_step" || fail "the Chrome step does not run use-google-chrome.sh"

host_step="$(step 'Build the Host for the web tests')"
grep -qF 'renderer/web/scripts/build-host.sh' <<<"$host_step" || fail "test.yml does not build the Host before the web tests"

# Every setup step comes before the tests.
line_of() { grep -nF -- "- name: $1" "$workflow" | head -1 | cut -d: -f1; }
test_line="$(line_of 'Test the renderer')"
for name in 'Put Google Chrome where the web tests start their browser' 'Build the Host for the web tests' \
    'Check that every bundle carries the same, whole skiko.wasm'; do
    line="$(line_of "$name")"
    if [[ -z "$line" ]]; then
        fail "test.yml has no step '$name'"
    elif [[ -n "$test_line" ]] && ((line > test_line)); then
        fail "'$name' runs after the tests"
    fi
done

# The script has to end in Google Chrome, and refuse anything else.
if [[ -x "$chrome_script" ]]; then
    grep -qF "'^Google Chrome '" "$chrome_script" || fail "use-google-chrome.sh does not check that the browser is Google Chrome"
    grep -qF 'install chromium --no-shell' "$chrome_script" ||
        fail "use-google-chrome.sh does not install the browser the toolchain looks for"
else
    fail "$chrome_script is missing or not executable"
fi

if ((failures > 0)); then
    echo "$failures failure(s)" >&2
    exit 1
fi
echo "ok    the wasmJs leg runs the web tests in Google Chrome against a built Host"
