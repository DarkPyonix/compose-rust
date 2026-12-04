#!/usr/bin/env bash
# Fails if building a web Host that imports wasm-bindgen would go on without the matching
# wasm-bindgen CLI.
#
# Such a Host makes DOM calls through web-sys, and only the CLI turns its placeholder
# imports into glue the page loads. Without it those calls throw in the browser, long after
# the build said it was fine. So renderer/web/scripts/wasm-bindgen-cli.sh, which
# build-host.sh runs, has to stop with the reason and the install command, for a missing
# CLI and for one whose version differs from Cargo.lock. Nothing is built here: the module
# and the CLI are stand-ins on a PATH of their own.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"
check=renderer/web/scripts/wasm-bindgen-cli.sh

mkdir -p .scratch
work="$(mktemp -d "$repo_root/.scratch/wasm-bindgen-cli-test.XXXXXX")"
trap 'rm -rf "$work"' EXIT

fail() {
    echo "error: $*" >&2
    exit 1
}

version="$("$check" version)"
locked="$(awk '/^name = "wasm-bindgen"$/ { getline; gsub(/"/, "", $3); print $3; exit }' Cargo.lock)"
[[ "$version" == "$locked" ]] || fail "the script reads wasm-bindgen $version, Cargo.lock has $locked"

printf '\0asm\1\0\0\0__wbindgen_placeholder__' >"$work/glued.wasm"
printf '\0asm\1\0\0\0env' >"$work/plain.wasm"

# A PATH with the tools the script itself uses and no wasm-bindgen.
mkdir -p "$work/bin"
for tool in awk grep bash dirname env; do
    ln -s "$(command -v "$tool")" "$work/bin/$tool"
done

run() {
    PATH="$work/bin" "$check" check "$1" 2>"$work/stderr"
}

run "$work/plain.wasm" || fail "a Host with no wasm-bindgen imports needs no CLI"

if run "$work/glued.wasm"; then
    fail "a Host that imports wasm-bindgen built with no CLI on PATH"
fi
grep -q "no wasm-bindgen CLI is on PATH" "$work/stderr" || fail "the missing CLI is not named: $(cat "$work/stderr")"
grep -qF "cargo install wasm-bindgen-cli --version $version --locked" "$work/stderr" ||
    fail "the install command for $version is not given: $(cat "$work/stderr")"

printf '#!/bin/sh\necho "wasm-bindgen 0.0.1"\n' >"$work/bin/wasm-bindgen"
chmod +x "$work/bin/wasm-bindgen"
if run "$work/glued.wasm"; then
    fail "a wasm-bindgen CLI of another version was accepted"
fi
grep -q "on PATH is 0.0.1" "$work/stderr" || fail "the wrong version is not named: $(cat "$work/stderr")"
grep -qF "cargo install wasm-bindgen-cli --version $version --locked" "$work/stderr" ||
    fail "the install command for $version is not given: $(cat "$work/stderr")"

printf '#!/bin/sh\necho "wasm-bindgen %s"\n' "$version" >"$work/bin/wasm-bindgen"
run "$work/glued.wasm" || fail "the matching CLI was refused: $(cat "$work/stderr")"

echo "ok    a web Host that imports wasm-bindgen needs wasm-bindgen-cli $version, and says so"
