#!/usr/bin/env bash
# Usage: ./scripts/tests/wasm-tests-run.test.sh
#
# The web renderer's tests run in a browser. For a long time the wasmJs leg of Test only
# compiled them, so a broken web renderer passed. This checks that the leg runs them, that
# the Host they load is built first, and that skiko's module is checked before they start.
#
# The toolchain launches its own Playwright Chromium and has no setting for Google Chrome.
# Replacing the browser binary it installed is not an acceptable way round that, so this
# also fails if the workflow tampers with Playwright's browser directory.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
workflow="$repo_root/.github/workflows/test.yml"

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

if grep -qE 'ms-playwright|PLAYWRIGHT_BROWSERS_PATH|use-google-chrome' "$workflow"; then
    fail "test.yml touches Playwright's browser install; the browser must be chosen through a supported setting"
fi

host_step="$(step 'Build the Host for the web tests')"
grep -qF 'renderer/web/scripts/build-host.sh' <<<"$host_step" || fail "test.yml does not build the Host before the web tests"

# Every setup step comes before the tests.
line_of() { grep -nF -- "- name: $1" "$workflow" | head -1 | cut -d: -f1; }
test_line="$(line_of 'Test the renderer')"
for name in 'Build the Host for the web tests' 'Check that every bundle carries the same, whole skiko.wasm'; do
    line="$(line_of "$name")"
    if [[ -z "$line" ]]; then
        fail "test.yml has no step '$name'"
    elif [[ -n "$test_line" ]] && ((line > test_line)); then
        fail "'$name' runs after the tests"
    fi
done

if ((failures > 0)); then
    echo "$failures failure(s)" >&2
    exit 1
fi
echo "ok    the wasmJs leg runs the web tests against a built Host"
