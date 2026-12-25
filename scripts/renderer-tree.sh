#!/usr/bin/env bash
# Usage: ./scripts/renderer-tree.sh
#
# Writes compose-rust/renderer-tree.txt: the git tree id of renderer/ as it is staged.
#
# The crate's build script looks up a prebuilt renderer by its schema hash and this tree,
# and develop publishes renderers under the same two. The schema hash alone is not enough:
# a renderer fix that leaves the schema as it was would be published under the name of the
# renderer it fixes, and a revision pinned to the fix would quietly get the old one.
#
# The tree is read from the index, so run this after `git add renderer/` and commit the file
# with the change. CI's "Generated files are current" runs it on a clean checkout, where the
# index is the commit, and fails when the file says another tree.
set -euo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tree="$(git -C "$repo_root" write-tree --prefix=renderer/)"
echo "$tree" > "$repo_root/compose-rust/renderer-tree.txt"
