#!/usr/bin/env bash
# Builds the Rust Host as a wasm module and puts it where the page fetches it.
# Usage: ./build-host.sh [--debug] [--sample <name>] [example]
#
# The default example is compose-rust's web_host, a counter whose runtime is written by
# hand, so the module carries no authoring layer. Any target that exports
# `compose_rust_host_web_start` works the same way, which is what --sample reaches: a
# sample is an rlib for its desktop binary and a cdylib here, because a page owns the
# loop and there is no `main` of ours to run.
#
# Three link arguments make this module the Host half of a shared memory rather than a
# program of its own:
#
#   --import-memory   The Renderer's module defines the one linear memory and exports it.
#                     A Kotlin/Wasm module cannot import a memory, so the sharing has to
#                     go this way round or there is no sharing at all.
#   --global-base     Puts this module's data, and the stack and heap after it, above the
#                     addresses the Renderer's own allocator hands out. Both allocators
#                     work in one memory and an overlap draws a wrong screen rather than
#                     crashing, so the two ranges are separated deliberately.
#   --initial-memory  Declares how large the imported memory has to be. The Renderer's
#                     memory starts at zero pages, so the page grows it to this before the
#                     two module types match.
#   --no-stack-first  rustc's wasm32-unknown-unknown target passes --stack-first to wasm-ld
#                     itself, which puts the shadow stack at the bottom of memory, below
#                     --global-base and inside the Renderer's half. This flag is appended
#                     after rustc's own argument, and the last one wins, so the stack sits
#                     above the region base. scripts/tests/web-stack-placement.test.sh
#                     checks the linked module.

set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
module_dir="$(cd "$script_dir/.." && pwd)"
repo_root="$(cd "$module_dir/../.." && pwd)"

profile=release
profile_dir=release
example=web_host
sample=
expecting_sample=false
for argument in "$@"; do
    case "$argument" in
        --debug) profile=dev; profile_dir=debug ;;
        --sample) expecting_sample=true ;;
        *)
            if [[ "$expecting_sample" == true ]]; then
                sample="$argument"
                expecting_sample=false
            else
                example="$argument"
            fi
            ;;
    esac
done

target=wasm32-unknown-unknown
if ! rustup target list --installed | grep -qx "$target"; then
    echo "no $target toolchain; run: rustup target add $target" >&2
    exit 1
fi

# Both numbers are in the generated loader and in the generated Kotlin, from the same
# schema constants. Changing one here without regenerating would be caught by the page
# refusing to start, which is later than it should be, so they are read from the schema.
region_base="$(
    grep -o 'const val RUST_REGION_BASE: Int = [0-9]*' \
        "$module_dir/src/bridge/HostBridge.gen.kt" | grep -o '[0-9]*$'
)"
memory_pages="$(
    grep -o 'memory.grow([0-9]* - pages)' \
        "$module_dir/src/bridge/HostBridge.gen.kt" | grep -o '[0-9]*'
)"
initial_memory=$((memory_pages * 65536))

# Decided before the environment is set, because what follows RUSTFLAGS has to be the
# command itself.
if [[ -n "$sample" ]]; then
    selector=(--package "sample-$sample" --lib)
else
    selector=(--package compose-rust --example "$example")
fi

RUSTFLAGS="-Clink-arg=--import-memory \
-Clink-arg=--global-base=$region_base \
-Clink-arg=--initial-memory=$initial_memory \
-Clink-arg=--no-stack-first" \
    cargo build --manifest-path "$repo_root/Cargo.toml" \
    --profile "$profile" "${selector[@]}" --target "$target"

target_dir="${CARGO_TARGET_DIR:-$repo_root/target}"
if [[ -n "$sample" ]]; then
    built="$target_dir/$target/$profile_dir/sample_${sample//-/_}.wasm"
else
    built="$target_dir/$target/$profile_dir/examples/${example//-/_}.wasm"
fi
# A Host that makes DOM calls through web-sys imports wasm-bindgen's placeholders and
# reaches the page through them. `wasm-bindgen --target bundler` replaces them with one
# namespace, `./compose_rust_host_bg.js`, and writes that glue file beside the module; the
# loader finds the namespace and imports the file. The boundary is untouched: it still
# binds the Host's exports into the trampoline's table, wasm to wasm. The CLI has to be the
# version in Cargo.lock, because the glue and the module's custom section must agree.
glue_file=
if grep -q "__wbindgen_placeholder__" "$built"; then
    if command -v wasm-bindgen >/dev/null 2>&1; then
        bindgen_out="$target_dir/$target/$profile_dir/web-host-bindgen"
        rm -rf "$bindgen_out"
        mkdir -p "$bindgen_out"
        wasm-bindgen --target bundler --out-dir "$bindgen_out" \
            --out-name compose_rust_host "$built"
        built="$bindgen_out/compose_rust_host_bg.wasm"
        glue_file="$bindgen_out/compose_rust_host_bg.js"
    else
        echo "note: the Host imports wasm-bindgen placeholders and no wasm-bindgen CLI is on" >&2
        echo "      PATH, so its DOM calls (ui::web) will throw on the page. Install the" >&2
        echo "      wasm-bindgen-cli version Cargo.lock names to wire them." >&2
    fi
fi

destination="$module_dir/resources/compose_rust_host.wasm"
cp "$built" "$destination"
rm -f "$module_dir/resources/compose_rust_host_bg.js" \
    "$module_dir/testResources/compose_rust_host_bg.js"
if [[ -n "$glue_file" ]]; then
    cp "$glue_file" "$module_dir/resources/compose_rust_host_bg.js"
fi
# The same module beside the test page. The page a Kotlin/Wasm test runs on is generated by
# the toolchain, so the only way to give a test the Host is to put it in the tree the
# toolchain serves, and `testResources` is the one it copies.
test_destination="$module_dir/testResources/compose_rust_host.wasm"
mkdir -p "$(dirname "$test_destination")"
cp "$built" "$test_destination"
if [[ -n "$glue_file" ]]; then
    cp "$glue_file" "$module_dir/testResources/compose_rust_host_bg.js"
fi
echo "built $destination ($(wc -c < "$destination" | tr -d ' ') bytes)"
echo "  region base:    $region_base"
echo "  initial memory: $initial_memory bytes ($memory_pages pages)"
