#!/usr/bin/env bash
# The sample build takes the renderer of the release for its crate version on every desktop
# platform, Windows included, and builds it only when the release does not carry it. For
# Windows that needs the release's windows-x64 tarball to be the Kotlin/Native static kit,
# so this also checks that a tag releases that kit and not the GraalVM DLL.
#
# Reads the workflows as text and runs .github/scripts/windows-renderer-is-static.sh on
# tarballs made here. Builds nothing.
set -uo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
samples="$repo_root/.github/workflows/test-samples.yml"
native="$repo_root/.github/workflows/test-native-renderer.yml"
windows_static="$repo_root/.github/workflows/windows-static.yml"
is_static="$repo_root/.github/scripts/windows-renderer-is-static.sh"

work="$(mktemp -d "${TMPDIR:-/tmp}/samples-released.XXXXXX")"
trap 'rm -rf "$work"' EXIT
failures=0
ok() { echo "ok   - $1"; }
fail() { echo "FAIL - $1"; failures=$((failures + 1)); }

# One job of a workflow: from "  <name>:" to the next job at the same indent.
job() { awk -v name="  $2:" '
    $0 == name { on = 1; print; next }
    on && /^  [A-Za-z0-9_-]+:$/ { exit }
    on { print }' "$1"; }

# One step of a workflow: from "- name: <name>" to the next step.
step() { awk -v name="      - name: $2" '
    $0 == name { on = 1; print; next }
    on && /^      - (name|uses):/ { exit }
    on && /^  [A-Za-z0-9_-]+:$/ { exit }
    on { print }' "$1"; }

nfr15_windows_kit_tarball_is_recognised() {
    local kit="$work/kit" graal="$work/graal"
    mkdir -p "$kit/native" "$kit/gcc" "$kit/skiko" "$graal/bin" "$graal/include"
    touch "$kit/libcompose_rust_renderer.a" "$kit/libcompose_rust_renderer_api.h" \
        "$kit/schema-hash.txt" "$kit/native/dxc-windows-native.lib" "$kit/skiko/skia.lib"
    touch "$graal/bin/compose_rust_renderer.dll" "$graal/include/compose_rust_renderer.h" \
        "$graal/awt.dll"
    tar -czf "$work/kit.tar.gz" -C "$kit" .
    tar -czf "$work/graal.tar.gz" -C "$graal" .
    echo "not a tarball" > "$work/broken.tar.gz"

    local out
    out="$("$is_static" "$work/kit.tar.gz" 2>/dev/null)"
    [[ "$out" == "windows_static=true" ]] && ok "the static kit is taken" \
        || fail "the static kit gave: $out"
    out="$("$is_static" "$work/graal.tar.gz" 2>/dev/null)"
    [[ "$out" == "windows_static=false" ]] && ok "a GraalVM tarball is not taken" \
        || fail "a GraalVM tarball gave: $out"
    out="$("$is_static" "$work/broken.tar.gz" 2>/dev/null)"
    [[ "$out" == *"windows_static=false"* && "$out" == *"::warning"* ]] \
        && ok "an unreadable tarball is not taken, and says so" \
        || fail "an unreadable tarball gave: $out"
}

nfr15_samples_skip_the_renderer_builds_when_released() {
    local resolve
    resolve="$(job "$samples" resolve)"
    grep -qF 'windows_released: ${{ steps.find.outputs.windows_released }}' <<<"$resolve" \
        && ok "the resolve job reports whether Windows is released" \
        || fail "the resolve job has no windows_released output"
    grep -qF 'windows-renderer-is-static.sh' <<<"$resolve" \
        && ok "the resolve job checks the Windows tarball is the static kit" \
        || fail "the resolve job does not look inside the Windows tarball"
    grep -qF 'find-released-renderer.sh' <<<"$resolve" \
        && ok "the resolve job asks for all four desktop assets" \
        || fail "the resolve job does not run find-released-renderer.sh"

    job "$samples" static-renderer | grep >/dev/null -cF "if: needs.resolve.outputs.released != 'true'" \
        && ok "static-renderer runs only without a release" \
        || fail "static-renderer is not skipped for a released renderer"
    local win
    win="$(job "$samples" windows-static)"
    grep -qF "if: needs.resolve.outputs.windows_released != 'true'" <<<"$win" \
        && grep -qE '^    needs: \[?(requested, )?resolve\]?$' <<<"$win" \
        && ok "windows-static runs only without a released static kit" \
        || fail "windows-static is not skipped for a released static kit"
}

nfr15_samples_build_windows_against_the_verified_release() {
    local get
    get="$(step "$samples" 'Download the released Windows renderer kit')"
    [[ -n "$get" ]] && ok "the build has a step that downloads the Windows kit" \
        || { fail "no step downloads the released Windows kit"; return; }
    grep -qF "needs.resolve.outputs.windows_released == 'true'" <<<"$get" \
        && ok "it runs when the release carries the kit" || fail "it is not gated on the release"
    grep -qF 'sha256sum -c' <<<"$get" \
        && ok "it checks the kit against its .sha256" || fail "it does not verify the checksum"
    grep -qF 'renderer-kit' <<<"$get" \
        && ok "it unpacks where DXC_WINDOWS_NATIVE_LIB points" || fail "it unpacks somewhere the build does not read"
    step "$samples" 'Take the Windows renderer kit' \
        | grep >/dev/null -cF "needs.resolve.outputs.windows_released != 'true'" \
        && ok "the built kit is taken only when nothing was released" \
        || fail "the built kit is taken even when the release carries one"
    step "$samples" 'Download the released renderer' | grep >/dev/null -cF 'sha256sum -c' \
        && ok "macOS and Linux verify the released renderer too" \
        || fail "macOS and Linux do not verify the released renderer"
}

# The workflow is a suite the dispatched development CI calls, and a release path of its own:
# a sample-v* tag push starts a release, and a dispatch naming a tag runs one again or, with
# no tag or desktop_only, builds without releasing. Both ways in take the same two inputs.
nfr15_samples_dispatch_keeps_the_tag_input() {
    local on
    on="$(awk '/^on:/{f=1;next} /^[^ #]/{f=0} f' "$samples")"
    awk '/^  workflow_call:/{f=1;next} /^  [^ ]/{f=0} f' <<<"$on" | grep >/dev/null -cE '^      tag:$' \
        && ok "workflow_call still takes a tag" || fail "workflow_call lost its tag input"
    grep -qE "^    - '?sample-v\*'?$" <<<"$on" \
        && ok "a sample-v* tag push still starts a release" || fail "the sample-v* tag push trigger is gone"
    local dispatch
    dispatch="$(awk '/^  workflow_dispatch:/{f=1;next} /^  [^ ]/{f=0} f' <<<"$on")"
    grep -qE '^      tag:$' <<<"$dispatch" \
        && ok "a dispatch can name a tag to release again" || fail "workflow_dispatch has no tag input"
    grep -qE '^      desktop_only:$' <<<"$dispatch" \
        && ok "a dispatch can build the desktop targets only" || fail "workflow_dispatch has no desktop_only input"
    awk '/^  workflow_call:/{f=1;next} /^  [^ ]/{f=0} f' <<<"$on" | grep >/dev/null -cE '^      desktop_only:$' \
        && ok "workflow_call still takes desktop_only" || fail "workflow_call lost its desktop_only input"
    # One release per tag at a time, never cancelled, and only on the release job: a group on
    # the whole workflow would be shared with the development run that calls it.
    local release
    release="$(awk '/^  release:/{f=1;next} /^  [^ ]/{f=0} f' "$samples")"
    grep -qF '      group: test-samples-release-${{ inputs.tag || github.ref_name }}' <<<"$release" \
        && grep -qE '^      cancel-in-progress: false$' <<<"$release" \
        && ok "a release waits for another of the same tag and is never cancelled" \
        || fail "the release job has no per-tag concurrency group that is never cancelled"
    ! grep -qE '^concurrency:' "$samples" \
        && ok "the workflow itself has no concurrency group" \
        || fail "the workflow has a concurrency group of its own, which its caller would share"
    local refs
    refs="$(grep -c 'ref: \${{ inputs.tag || github.sha }}' "$samples")"
    [[ "$refs" -ge 2 ]] && ok "the resolve and build checkouts follow the tag" \
        || fail "only $refs checkouts follow the tag input"
}

# The renderer and the samples are built by different jobs half an hour apart. A checkout
# by branch name reads the branch again in each job, so a merge in between pairs a renderer
# with a newer crate, and the crate's build script refuses them over the schema hash.
nfr15_samples_and_renderer_build_from_one_commit() {
    local branchy
    branchy="$(grep -nE '^ +ref: .*github\.(ref|ref_name|head_ref)\b' "$samples")"
    [[ -z "$branchy" ]] && ok "no checkout follows a branch name" \
        || fail "a checkout follows a branch name, not the run's commit: $branchy"
    local refs total
    refs="$(grep -cE '^ +ref: \$\{\{ inputs\.tag \|\| github\.sha \}\}$' "$samples")"
    total="$(grep -cE '^ +ref: ' "$samples")"
    [[ "$refs" -eq "$total" && "$total" -ge 3 ]] \
        && ok "all $total checkouts, the renderer's included, take the tag or the run's commit" \
        || fail "only $refs of $total checkouts take the tag or the run's commit"
    job "$samples" static-renderer | grep >/dev/null -cE '^      ref: \$\{\{ inputs\.tag \|\| github\.sha \}\}$' \
        && ok "the renderer is built from the run's commit" \
        || fail "the renderer is not built from the run's commit"
}

nfr15_tag_releases_the_windows_static_kit() {
    grep -q 'Windows is left out of a tag' "$native" \
        && fail "a tag still leaves Windows out of the one-executable check" \
        || ok "a tag checks Windows as one executable"
    # Windows distribution is the Kotlin/Native static kit only: the obsolete GraalVM
    # windows job is gone from test-native-renderer.yml and from release.needs.
    local graalvm_job
    graalvm_job="$(job "$native" windows)"
    [[ -z "$graalvm_job" ]] && ok "the obsolete GraalVM windows job is removed" \
        || fail "test-native-renderer.yml still carries a GraalVM windows job"
    job "$native" release | grep >/dev/null -cE '^    needs: \[.*(, |\[)windows(,|\])' \
        && fail "the release job still waits on the obsolete GraalVM windows job" \
        || ok "the release job does not wait on a GraalVM windows job"
    step "$windows_static" 'Package the kit the way the release carries it' \
        | grep >/dev/null -cF "!startsWith(github.ref, 'refs/tags/v')" \
        && fail "windows-static does not package the kit on a tag" \
        || ok "windows-static packages the kit on a tag"
    job "$native" release | grep >/dev/null -cE '^    needs: \[.*windows-static.*\]$' \
        && ok "the release waits for the Windows kit" \
        || fail "the release does not wait for windows-static"
}

nfr15_windows_kit_tarball_is_recognised
nfr15_samples_skip_the_renderer_builds_when_released
nfr15_samples_build_windows_against_the_verified_release
nfr15_samples_dispatch_keeps_the_tag_input
nfr15_samples_and_renderer_build_from_one_commit
nfr15_tag_releases_the_windows_static_kit

[[ "$failures" -eq 0 ]] || { echo "$failures failed"; exit 1; }
echo "all passed"
