#!/usr/bin/env bash
# The Windows accessibility check looks controls up by name, so its names have to be the ones
# the owner-checks sample shows, in the same order, and the job that builds that sample has to
# run it.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

shown="$(sed -n '/^pub const SCREEN_READER_NAMES/,/^];/s/^ *"\(.*\)",$/\1/p' samples/owner-checks/src/lib.rs)"
read_by="$(sed -n "s/^ *@{ Name = '\([^']*\)'; Kind.*/\1/p" .github/scripts/windows-uia-check.ps1)"
[[ -n "$shown" ]] || { echo "FAIL: no SCREEN_READER_NAMES in the owner-checks sample" >&2; exit 1; }
if [[ "$shown" != "$read_by" ]]; then
    printf 'FAIL: the sample shows:\n%s\nbut windows-uia-check.ps1 reads:\n%s\n' "$shown" "$read_by" >&2
    exit 1
fi
grep -q 'windows-uia-check.ps1 target/release/sample-owner-checks.exe' .github/workflows/test-samples.yml ||
    { echo "FAIL: test-samples.yml does not run the check on the sample it built" >&2; exit 1; }
echo "ok    the Windows accessibility check reads the controls the sample shows"
