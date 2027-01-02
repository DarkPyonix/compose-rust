#!/usr/bin/env bash
# Checks the libicu74 amd64/arm64 pin script against a fake apt-cache and apt-get.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/.github/scripts/apt-arm64-pair.sh"
work="$repo_root/.scratch/apt-arm64-pair-test"
mkdir -p "$work/bin"
trap 'rm -rf -- "${work:?}"' EXIT

cat > "$work/bin/apt-cache" <<'FAKE'
#!/usr/bin/env bash
case "$2" in
    libicu74:amd64) printf '%s:\n  Installed: %s\n  Candidate: %s\n' "$2" "$FAKE_AMD64" "$FAKE_AMD64" ;;
    libicu74:arm64) printf '%s:\n  Installed: (none)\n  Candidate: %s\n' "$2" "$FAKE_ARM64" ;;
esac
FAKE
cat > "$work/bin/apt-get" <<'FAKE'
#!/usr/bin/env bash
echo "$*" >> "$FAKE_LOG"
FAKE
chmod +x "$work/bin/apt-cache" "$work/bin/apt-get"

fail=0
run() { # run <amd64> <arm64> <expected status> <expected apt-get line or empty> <name>
    : > "$work/log"
    local status=0 out
    out="$(PATH="$work/bin:$PATH" SUDO="" FAKE_LOG="$work/log" FAKE_AMD64="$1" FAKE_ARM64="$2" \
        "$script" 2>&1)" || status=$?
    if [[ "$status" != "$3" ]]; then
        echo "FAIL: $5: exit $status, expected $3; output: $out" >&2; fail=1; return
    fi
    if [[ "$(cat "$work/log")" != "$4" ]]; then
        echo "FAIL: $5: apt-get got '$(cat "$work/log")', expected '$4'" >&2; fail=1; return
    fi
    echo "ok: $5"
}

run 74.2-1ubuntu3.2 74.2-1ubuntu3.1 0 \
    "install -y --allow-downgrades libicu74:amd64=74.2-1ubuntu3.1 libicu74:arm64=74.2-1ubuntu3.1" \
    "versions differ: pins amd64 to the arm64 version and installs both"
run 74.2-1ubuntu3.1 74.2-1ubuntu3.1 3 "" "versions match: installs nothing and says the pin can go"
run 74.2-1ubuntu3.2 "(none)" 1 "" "ports has no arm64 candidate: fails"

exit "$fail"
