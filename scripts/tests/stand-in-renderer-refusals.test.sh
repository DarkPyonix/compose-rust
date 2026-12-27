#!/usr/bin/env bash
# stand-in-renderer.sh --if-refused builds a stand-in when no published renderer fits, and
# only then: any other failure of the build is the caller's to see. Run with a cargo that
# only prints, so nothing is compiled but the stand-in.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo/scripts/stand-in-renderer.sh"
scratch="$repo/.scratch/stand-in-refusals-test.$$"
trap 'rm -rf "$scratch"' EXIT
mkdir -p "$scratch/bin"
printf '#!/bin/sh\necho "$SAID" >&2\nexit 101\n' > "$scratch/bin/cargo"
chmod +x "$scratch/bin/cargo"

failures=0
check() { if [[ $1 -eq 0 ]]; then echo "ok   - $2"; else echo "FAIL - $2"; failures=$((failures + 1)); fi; }
ask() { SAID="$1" PATH="$scratch/bin:$PATH" bash "$script" --if-refused "$scratch/out" 2>/dev/null; }

# The words the build script says, so a change of them there is noticed here.
no_target="compose-rust: no renderer is published for "
grep -qF "$no_target{target}." "$repo/compose-rust/build/renderer_dir.rs"
check $? "the build script still says it this way for a machine without a renderer"
[[ "$(ask "  ${no_target}macos-x64.")" == "COMPOSE_RUST_RENDERER_DIR=$scratch/out" ]]
check $? "a machine without a published renderer gets a stand-in"

rm -rf "$scratch/out"
said="$(ask "error: could not resolve host")"
[[ $? -ne 0 && -z "$said" && ! -e "$scratch/out" ]]
check $? "a build that fails for another reason gets none"

[[ $failures -eq 0 ]] || { echo "$failures failed"; exit 1; }
