#!/usr/bin/env bash
# Usage: wasm-bindgen-cli.sh version
#        wasm-bindgen-cli.sh check <host.wasm>
#
# `version` prints the wasm-bindgen version Cargo.lock pins.
#
# `check` fails, saying why, if the Host module imports wasm-bindgen's placeholders and the
# wasm-bindgen CLI on PATH is missing or is not that version. A Host imports them when it
# makes DOM calls through web-sys (`ui::web`), and only the CLI turns them into glue the
# page can load: without it those calls throw on the page. The CLI has to match the crate
# exactly, because the glue it writes reads a custom section the crate's version wrote.
# Prints nothing and succeeds when the module needs no glue.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/../../.." && pwd)"
lock="${DXC_CARGO_LOCK:-$repo_root/Cargo.lock}"

locked_version() {
    awk '
        /^\[\[package\]\]/ { name = "" }
        /^name = "wasm-bindgen"$/ { name = "wasm-bindgen" }
        name == "wasm-bindgen" && /^version = / { gsub(/"/, "", $3); print $3; exit }
    ' "$lock"
}

case "${1:-}" in
    version)
        version="$(locked_version)"
        if [[ -z "$version" ]]; then
            echo "error: $lock names no wasm-bindgen package" >&2
            exit 1
        fi
        echo "$version"
        ;;
    check)
        module="${2:?usage: wasm-bindgen-cli.sh check <host.wasm>}"
        if ! grep -q "__wbindgen_placeholder__" "$module"; then
            exit 0
        fi
        version="$(locked_version)"
        if [[ -z "$version" ]]; then
            echo "error: $module imports wasm-bindgen, and $lock names no wasm-bindgen" >&2
            echo "package to match the CLI against." >&2
            exit 1
        fi
        install="cargo install wasm-bindgen-cli --version $version --locked"
        if ! command -v wasm-bindgen >/dev/null 2>&1; then
            echo "error: the web Host imports wasm-bindgen (its DOM calls through web-sys)," >&2
            echo "and no wasm-bindgen CLI is on PATH. It needs wasm-bindgen-cli $version," >&2
            echo "the version Cargo.lock pins. Install it with:" >&2
            echo "  $install" >&2
            exit 1
        fi
        found="$(wasm-bindgen --version | awk '{ print $2 }')"
        if [[ "$found" != "$version" ]]; then
            echo "error: the wasm-bindgen CLI on PATH is $found, and Cargo.lock pins" >&2
            echo "wasm-bindgen $version. The glue the CLI writes has to match the crate" >&2
            echo "exactly. Install the matching one with:" >&2
            echo "  $install" >&2
            exit 1
        fi
        ;;
    *)
        echo "usage: wasm-bindgen-cli.sh version | check <host.wasm>" >&2
        exit 2
        ;;
esac
