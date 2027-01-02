#!/usr/bin/env bash
# The runner's apt refresh drops the Microsoft package source and keeps every other one,
# and every workflow refreshes apt through it.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
script="$root/.github/scripts/apt-update.sh"
work="$root/.scratch/apt-update-test"
rm -rf "$work" && mkdir -p "$work/sources"
trap 'rm -rf "$work"' EXIT
failed=0
fail() { echo "FAIL: $1"; failed=1; }

echo "deb [arch=amd64] https://packages.microsoft.com/ubuntu/24.04/prod noble main" > "$work/sources/microsoft-prod.list"
printf 'Types: deb\nURIs: https://packages.microsoft.com/ubuntu/24.04/prod\n' > "$work/sources/azure-cli.sources"
echo "deb http://archive.ubuntu.com/ubuntu noble main" > "$work/sources/ubuntu.list"

APT_SOURCES_DIR="$work/sources" APT_GET="echo ran-apt-get" APT_RM="rm -f" \
    bash "$script" > "$work/out" 2>&1 || fail "the script failed: $(cat "$work/out")"
[ ! -e "$work/sources/microsoft-prod.list" ] || fail "a .list naming packages.microsoft.com is kept"
[ ! -e "$work/sources/azure-cli.sources" ] || fail "a .sources naming packages.microsoft.com is kept"
[ -e "$work/sources/ubuntu.list" ] || fail "the Ubuntu source is dropped"
grep -q "ran-apt-get update" "$work/out" || fail "apt-get update is not run"

# An empty sources directory is not an error.
rm -f "$work/sources"/*
APT_SOURCES_DIR="$work/sources" APT_GET="echo ran-apt-get" APT_RM="rm -f" \
    bash "$script" > "$work/out" 2>&1 || fail "an empty sources directory fails"

# No workflow calls apt-get update on its own.
if direct=$(grep -n "apt-get update" "$root"/.github/workflows/*.yml); then
    fail "workflows refresh apt without dropping the Microsoft source:"; echo "$direct"
fi

[ "$failed" = 0 ] && echo "ok: apt refresh drops the Microsoft source and every workflow uses it"
exit "$failed"
