#!/usr/bin/env bash
# Check that CI installs one pinned, checksummed JetBrains Mono before the renderer tests.
set -eu
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$root/.github/scripts/install-jetbrains-mono.sh"
fail() { echo "FAIL  $1" >&2; exit 1; }

[ -x "$script" ] || fail "install-jetbrains-mono.sh is missing or not executable"
grep -Eq '^version="[0-9]+\.[0-9]+(\.[0-9]+)?"$' "$script" || fail "the font release is not pinned to a version"
grep -Eq '^sha256="[0-9a-f]{64}"$' "$script" || fail "the archive has no hard-coded SHA-256"
grep -q 'releases/download/v\${version}/' "$script" || fail "the download does not use the pinned release"
grep -q '"\$actual" != "\$sha256"' "$script" || fail "the checksum is not compared"
grep -q 'latest' "$script" && fail "the script must not fetch the latest release"

for wf in test.yml test-kn-desktop-renderer.yml static-renderer.yml; do
    grep -q 'install-jetbrains-mono.sh' "$root/.github/workflows/$wf" \
        || fail "$wf does not install JetBrains Mono before its renderer tests"
done
echo "ok    JetBrains Mono is pinned, checksummed and installed before the renderer tests"
