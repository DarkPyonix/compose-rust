#!/usr/bin/env bash
# The iOS job of test-native-renderer.yml: a failing unit test must not hide what the simulator
# steps found, must still fail the job, and must stop the packaging.
set -uo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
workflow="${1:-$repo_root/.github/workflows/test-native-renderer.yml}"
failures=0
check() { if eval "$2"; then echo "ok   - $1"; else echo "FAIL - $1"; failures=$((failures + 1)); fi; }

job="$(awk '/^  ios:$/ {on=1; next} on && /^  [a-z][a-z_-]*:$/ {exit} on' "$workflow")"
line() { grep -nF -- "- name: $1" <<<"$job" | head -1 | cut -d: -f1; }
tests="$(line 'Protocol codec tests on Kotlin/Native')"
package="$(line 'Package the iOS renderer as an XCFramework')"
step="$(awk '/- name: Protocol codec tests/ {on=1; print; next} on && /- name:/ {exit} on' <<<"$job")"

check "the job has its unit tests" '[[ -n "$tests" ]]'
for name in 'Build the simulator archive' 'Build the device archive' 'Simulator smoke test' \
            "Simulator screenshot of the system's navigation chrome" 'Simulator run to the background and back'; do
    at="$(line "$name")"
    check "before the unit tests: $name" '[[ -n "$at" && "$at" -lt "${tests:-0}" ]]'
done
check "the unit tests run after a failed simulator step" 'grep -Fq "if: \${{ !cancelled() }}" <<<"$step"'
check "nothing is packaged after failed unit tests" '[[ -n "$package" && "${tests:-0}" -gt 0 && "$tests" -lt "$package" ]]'
check "no step's failure is ignored" '! grep -q "continue-on-error" <<<"$job"'
exit $((failures > 0))
