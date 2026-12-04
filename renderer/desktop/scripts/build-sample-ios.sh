#!/usr/bin/env bash
# Usage: ./build-sample-ios.sh <sample> [--release]
#
# Wraps one sample in an iOS application bundle for the simulator:
#
#   build/ios/samples/sample-<sample>.app
#
# The bundling is compose-rust-ios's, the same tool an application outside this repository
# uses (compose-rust/ios-tool): it reads the sample's Dioxus.toml, builds its staticlib,
# links it with the renderer and a generated main, writes the Info.plist and signs ad hoc.
# The only thing this script adds is the renderer: the one build-ios.sh left in this
# checkout, rather than a download.
#
# Simulator only. A bundle for a device has to be signed by a certificate Apple issued,
# and there is none here.
#
# Run renderer/desktop/scripts/build-ios.sh --target simulator first.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
native_dir="$(cd "$script_dir/.." && pwd)"
project_dir="$(cd "$native_dir/.." && pwd)"
repo_root="$(cd "$project_dir/.." && pwd)"

die() {
    echo "error: $1" >&2
    shift
    local line
    for line in "$@"; do echo "       $line" >&2; done
    exit 1
}

sample=""
release=()
profile=debug
for argument in "$@"; do
    case "$argument" in
        --release) release=(--release); profile=release ;;
        -*) die "unknown option $argument" ;;
        *) sample="$argument" ;;
    esac
done
[[ -n "$sample" ]] || die "no sample named" "usage: $0 <sample> [--release]"
[[ -d "$repo_root/samples/$sample" ]] || die "no sample at samples/$sample"

renderer="$project_dir/build/ios/simulator"
[[ -f "$renderer/libcompose_rust_renderer.a" ]] || die "the renderer is not built for the simulator" \
    "fix: $script_dir/build-ios.sh --target simulator"

(cd "$repo_root" && cargo run --quiet --release --package compose-rust-ios -- build \
    --manifest-path "samples/$sample/Cargo.toml" \
    --target sim \
    ${release[@]+"${release[@]}"} \
    --renderer "$renderer")

# The tool names the bundle after the application; the CI artifacts name it after the
# sample, so two samples on one simulator are two applications.
name="$(sed -n 's/^name = "\(.*\)"$/\1/p' "$repo_root/samples/$sample/Dioxus.toml" | head -1)"
built="$repo_root/target/aarch64-apple-ios-sim/$profile/bundle/ios/$name.app"
[[ -d "$built" ]] || die "compose-rust-ios wrote no bundle at $built"
app="$project_dir/build/ios/samples/sample-$sample.app"
rm -rf "$app"
mkdir -p "$(dirname "$app")"
ditto "$built" "$app"
echo "built $app"
