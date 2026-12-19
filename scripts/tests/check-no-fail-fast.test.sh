#!/usr/bin/env bash
# Every test run in scripts/check.sh carries --no-fail-fast. Without it cargo stops at the
# first failing test binary, and a known failure hides whether the binaries after it pass.
set -euo pipefail
cd "$(dirname "$0")/../.."
missing=$(grep -nE '^[^#]*cargo test' scripts/check.sh | grep -vE -- '--no-run|--no-fail-fast|is_recorded' || true)
if [ -n "$missing" ]; then
    echo "fail: these test runs in scripts/check.sh stop at the first failing binary:" >&2
    echo "$missing" >&2
    exit 1
fi
echo "ok: every test run in scripts/check.sh runs all of its binaries"
