#!/usr/bin/env bash
# scripts/renderer-tree.sh writes the git tree of renderer/ to compose-rust/renderer-tree.txt,
# a change under renderer/ changes it, and CI's "Generated files are current" regenerates it,
# so a stale file fails that check. The prebuilt renderer a revision downloads is named by
# this tree as well as by its schema hash.
set -uo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
work="$(mktemp -d "${TMPDIR:-/tmp}/renderer-tree.XXXXXX")"
trap 'rm -rf "$work"' EXIT

failures=0
ok() { echo "ok   - $1"; }
bad() { echo "FAIL - $1"; failures=$((failures + 1)); }
expect() { local what="$1"; shift; if "$@"; then ok "$what"; else bad "$what"; fi; }

# A repository of the same shape: the script, a renderer/ and a crate directory.
nfr16_renderer_tree_file_is_current() {
    local repo="$work/repo"
    mkdir -p "$repo/scripts" "$repo/renderer" "$repo/compose-rust"
    cp "$repo_root/scripts/renderer-tree.sh" "$repo/scripts/"
    echo "fun a() = 1" > "$repo/renderer/A.kt"
    git -C "$repo" init -q
    git -C "$repo" add -A
    "$repo/scripts/renderer-tree.sh"
    expect "the file holds the staged tree of renderer/" \
        test "$(cat "$repo/compose-rust/renderer-tree.txt")" = "$(git -C "$repo" write-tree --prefix=renderer/)"
    local before
    before="$(cat "$repo/compose-rust/renderer-tree.txt")"
    echo "fun a() = 2" > "$repo/renderer/A.kt"
    git -C "$repo" add renderer
    "$repo/scripts/renderer-tree.sh"
    expect "a change under renderer/ changes the tree" \
        test "$(cat "$repo/compose-rust/renderer-tree.txt")" != "$before"
    echo "notes" > "$repo/compose-rust/notes.txt"
    git -C "$repo" add compose-rust
    local after
    after="$(cat "$repo/compose-rust/renderer-tree.txt")"
    "$repo/scripts/renderer-tree.sh"
    expect "a change outside renderer/ does not" \
        test "$(cat "$repo/compose-rust/renderer-tree.txt")" = "$after"

    expect "this checkout's file says its own renderer/ tree" \
        test "$(cat "$repo_root/compose-rust/renderer-tree.txt")" = "$(git -C "$repo_root" rev-parse HEAD:renderer)"
    expect "Generated files are current regenerates it" \
        grep -q '^ *\./scripts/renderer-tree\.sh$' "$repo_root/.github/workflows/test.yml"
}

nfr16_renderer_tree_file_is_current
[[ "$failures" -eq 0 ]] || exit 1
echo "all passed"
