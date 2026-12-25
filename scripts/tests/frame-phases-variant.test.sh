#!/usr/bin/env bash
# renderer/scripts/frame-phases-variant.sh: a build with COMPOSE_RUST_FRAME_PHASES=1 turns
# the FRAME_PHASES build constant on for its length and puts it back however it ends, a
# build without it changes nothing, an exit trap the build script had still runs, and the
# output directory says which build it holds.
#
# Runs against a copy of the two files involved, so the checkout is never touched.
set -uo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
mkdir -p "$repo_root/.scratch"
work="$(mktemp -d "$repo_root/.scratch/frame-phases-variant.XXXXXX")"
trap 'rm -rf -- "${work:?}"' EXIT

mkdir -p "$work/renderer/scripts" "$work/renderer/desktop/src/renderer"
cp "$repo_root/renderer/scripts/frame-phases-variant.sh" "$work/renderer/scripts/"
constant="$work/renderer/desktop/src/renderer/FramePhasesBuild.kt"
cp "$repo_root/renderer/desktop/src/renderer/FramePhasesBuild.kt" "$constant"
checked_in="$(cat "$constant")"

failures=0
fail() {
    echo "FAIL: $1" >&2
    failures=$((failures + 1))
}

grep -qxF 'internal const val FRAME_PHASES = false' "$constant" ||
    fail "the checked-in constant is not off"

# A build script, in miniature: begin, record what the constant was during the build, mark.
build() { # on|off out [fail]
    local on="$1" out="$2" failing="${3:-}"
    (
        [[ "$on" == on ]] && export COMPOSE_RUST_FRAME_PHASES=1
        trap 'echo previous > "$out.trap"' EXIT
        source "$work/renderer/scripts/frame-phases-variant.sh"
        frame_phases_variant_begin
        grep -c 'FRAME_PHASES = true' "$constant" > "$out.during" || true
        [[ -n "$failing" ]] && exit 3
        frame_phases_variant_mark "$out"
    )
}

build on "$work/on"
[[ "$(cat "$work/on.during")" == 1 ]] || fail "the constant was not on during a frame-phase build"
[[ "$(cat "$constant")" == "$checked_in" ]] || fail "the constant was not put back after a frame-phase build"
grep -qx framePhases "$work/on/renderer.features" || fail "a frame-phase build did not say so in renderer.features"
[[ -f "$work/on.trap" ]] || fail "the build script's own exit trap did not run"

build off "$work/off"
[[ "$(cat "$work/off.during")" == 0 ]] || fail "a build without the feature turned the constant on"
[[ -f "$work/off/renderer.features" ]] || fail "a build without the feature left no renderer.features"
grep -qx framePhases "$work/off/renderer.features" && fail "a build without the feature said it records frame phases"

build on "$work/failed" failing
[[ "$(cat "$constant")" == "$checked_in" ]] || fail "a failed frame-phase build left the constant on"

# The wrapper the desktop test run goes through: on for the command, off afterwards.
cp "$repo_root/renderer/scripts/with-frame-phases.sh" "$work/renderer/scripts/"
seen="$(COMPOSE_RUST_FRAME_PHASES=1 bash "$work/renderer/scripts/with-frame-phases.sh" grep -c 'FRAME_PHASES = true' "$constant" || true)"
[[ "$seen" == 1 ]] || fail "with-frame-phases.sh did not run its command with the constant on"
[[ "$(cat "$constant")" == "$checked_in" ]] || fail "with-frame-phases.sh left the constant on"
seen="$(bash "$work/renderer/scripts/with-frame-phases.sh" grep -c 'FRAME_PHASES = true' "$constant" || true)"
[[ "$seen" == 0 ]] || fail "with-frame-phases.sh turned the constant on without being asked"

# Both variants in one build, whichever begins first: each puts its own files back, and the
# output directory names both.
cp "$repo_root/renderer/scripts/webview-variant.sh" "$work/renderer/scripts/"
mkdir -p "$work/renderer/both/src" "$work/renderer/both/webview"
echo '#webview: - x' > "$work/renderer/both/module.yaml"
echo plain > "$work/renderer/both/src/WebViewInstall.kt"
echo web > "$work/renderer/both/webview/WebViewInstall.kt"
for order in "webview frame_phases" "frame_phases webview"; do
    out="$work/both-${order%% *}"
    mkdir -p "$out"
    (
        export COMPOSE_RUST_FRAME_PHASES=1 COMPOSE_RUST_WEBVIEW=1
        source "$work/renderer/scripts/webview-variant.sh"
        source "$work/renderer/scripts/frame-phases-variant.sh"
        for variant in $order; do
            if [[ $variant == webview ]]; then
                webview_variant_begin "$work/renderer/both"
            else
                frame_phases_variant_begin
            fi
        done
        webview_variant_mark "$out"
        frame_phases_variant_mark "$out"
    )
    [[ "$(cat "$out/renderer.features")" == $'webview\nframePhases' ]] || fail "$order: renderer.features does not name both"
    [[ "$(cat "$constant")" == "$checked_in" ]] || fail "$order: the constant was left on"
    [[ "$(cat "$work/renderer/both/src/WebViewInstall.kt")" == plain ]] || fail "$order: the web content was left in"
done

if [[ $failures -ne 0 ]]; then
    echo "frame-phases-variant: $failures failure(s)" >&2
    exit 1
fi
echo "frame-phases-variant: ok"
