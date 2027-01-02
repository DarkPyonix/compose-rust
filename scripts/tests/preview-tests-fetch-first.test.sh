#!/usr/bin/env bash
# The preview tool's tests build a sample while they run, and on Linux they run with no network.
# Building the tests fetches only the preview tool's own crates, so the workflow has to fetch the
# workspace first, or the sample's build fails on a crate nobody downloaded.
set -euo pipefail
cd "$(dirname "$0")/../.."
workflow=.github/workflows/test-kn-desktop-renderer.yml

fail=0
for system in macOS Linux; do
  step="$(awk -v name="- name: Previews are drawn by the $system renderer" '
    index($0, name) { inside = 1; print; next }
    inside && /^      - name:/ { exit }
    inside { print }' "$workflow")"
  fetch="$(grep -nE '^ +cargo fetch --locked --target ' <<<"$step" | head -1 | cut -d: -f1 || true)"
  tests="$(grep -nE '^ +(sudo unshare|cargo test) ' <<<"$step" | head -1 | cut -d: -f1 || true)"
  if [ -z "$tests" ]; then
    echo "FAIL: no preview tests found in the $system step of $workflow" >&2
    fail=1
  elif [ -z "$fetch" ] || [ "$fetch" -ge "$tests" ]; then
    echo "FAIL: the $system preview step runs its tests before cargo fetch --locked" >&2
    fail=1
  fi
done
[ "$fail" = 0 ] && echo "ok: the preview tests' crates are fetched before they start"
exit "$fail"
