#!/usr/bin/env bash
# grep -q leaves at the first match. Whatever writes to it is then stopped by SIGPIPE, and under
# pipefail the pipeline fails although the pattern was found: a check that wants the pattern fails
# now and then, and a check that wants it absent passes while it is there. grep -c reads to the
# end and has the same exit status, so a script with pipefail asks with `| grep >/dev/null -c`.
# Sending grep's output to /dev/null is not enough without -c: GNU grep then leaves early too.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT

# The lines of the given files that pipe into a grep that leaves early.
faults() {
    local file
    for file in "$@"; do
        grep >/dev/null 2>&1 pipefail "$file" || continue
        grep -HnE '(^|[^|])\|[[:space:]]*grep([[:space:]]+-[^[:space:]]+)*[[:space:]]+(-[a-zA-Z]*q|--quiet|--silent)' "$file" |
            grep -vE '^[^:]*:[0-9]+:[[:space:]]*#'
    done
}

failures=0
expect() { # expect <0 or 1 faults> <name> <line>
    printf 'set -o pipefail\n%s\n' "$3" >"$scratch/case.sh"
    if [ "$(faults "$scratch/case.sh" | wc -l | tr -d ' ')" = "$1" ]; then echo "ok   - $2"
    else echo "FAIL - $2"; failures=$((failures + 1)); fi
}
expect 1 "a pipe into grep -q is reported" 'cat a | grep -q b'
expect 1 "flags joined to q are reported" 'cat a | grep -qxF b'
expect 1 "q after another flag is reported" 'cat a | grep -i -Eq b'
expect 0 "grep -q on a file is not" 'grep -q b a || grep -q c a'
expect 0 "grep -c after a pipe is not" 'cat a | grep >/dev/null -c b'
expect 0 "a count compared with -eq is not" '[ "$(cat a | grep -c b)" -eq 1 ]'

files=()
while IFS= read -r file; do files+=("$repo/$file"); done \
    < <(git -C "$repo" ls-files '*.sh' '.github/workflows/*.yml' | grep -v '^scripts/tests/no-grep-q-after-pipe.test.sh$')
[ "${#files[@]}" -gt 100 ] || { echo "FAIL - only ${#files[@]} scripts were found"; exit 1; }
found="$(faults "${files[@]}")"
if [ -z "$found" ]; then echo "ok   - no script with pipefail pipes into grep -q"
else echo "FAIL - these ask a pipe with grep -q, use | grep >/dev/null -c:"; echo "$found"; failures=$((failures + 1)); fi

if [ "$failures" -ne 0 ]; then echo "$failures check(s) failed"; exit 1; fi
echo "all checks passed"
