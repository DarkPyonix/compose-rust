#!/usr/bin/env bash
# .github/scripts/schema-renderer.sh: the names of the renderers published by schema hash
# and renderer tree,
# when there is nothing to publish, which ones the release keeps, what happens when the
# renderer-dev release does not exist, and when a release reuses them instead of building.
#
# A fake gh stands in for GitHub, and records every call, so nothing here touches the
# network and the tests can say what was never asked for (a tag, a release).
set -uo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/.github/scripts/schema-renderer.sh"
work="$(mktemp -d "${TMPDIR:-/tmp}/schema-renderer.XXXXXX")"
trap 'rm -rf "$work"' EXIT

mkdir -p "$work/bin"
cat > "$work/bin/gh" <<'GH'
#!/usr/bin/env bash
echo "$*" >> "$FAKE_LOG"
echo "$*" >> "$FAKE_ALL_LOG"
case "$1 $2" in
    "release view")
        if [[ -n "${FAKE_NO_RELEASE:-}" ]]; then echo "release not found" >&2; exit 1; fi
        if [[ "$*" == *"--json assets"* ]]; then cat "$FAKE_ASSETS"; fi
        exit 0 ;;
    "release download")
        # gh release download <tag> --pattern <name> --dir <dir>
        name="$5"; dir="$7"
        [[ -f "$FAKE_SERVED/$name" ]] || { echo "no assets match the file pattern" >&2; exit 1; }
        mkdir -p "$dir" && cp "$FAKE_SERVED/$name" "$dir/$name" ;;
    "release upload"|"release delete-asset") exit 0 ;;
    *) echo "the fake gh does not know '$*'" >&2; exit 1 ;;
esac
GH
chmod +x "$work/bin/gh"
export GH="$work/bin/gh"
export FAKE_LOG="$work/gh.log"
# Every call of every test, never cleared, for the check at the end.
export FAKE_ALL_LOG="$work/gh-all.log"
: > "$FAKE_ALL_LOG"

failures=0
ok() { echo "ok   - $1"; }
bad() { echo "FAIL - $1"; failures=$((failures + 1)); }
expect() { # description, then the command; passes when it succeeds
    local what="$1"
    shift
    if "$@"; then ok "$what"; else bad "$what"; fi
}

sha() {
    if command -v shasum >/dev/null; then shasum -a 256 "$1" | cut -d' ' -f1; else sha256sum "$1" | cut -d' ' -f1; fi
}

hash_n() { printf '%016x' "$((0x100 + $1))"; }

# Two renderer/ trees, as git spells a tree id, and the twelve digits names use.
tree1=0123456789abcdef0123456789abcdef01234567
tree2=fedcba9876543210fedcba9876543210fedcba98
t1=0123456789ab

targets=(macos-aarch64 linux-x64 linux-arm64 windows-x64 ios
    macos-aarch64-webview linux-x64-webview linux-arm64-webview windows-x64-webview)

nfr16_publish_asset_names() {
    local got
    got="$("$script" asset-name 0x62b9a55ed371acad "$tree1" macos-aarch64)"
    expect "asset name from a 0x hash and a renderer tree" \
        test "$got" = "compose-rust-renderer-schema-62b9a55ed371acad-$t1-macos-aarch64.tar.gz"
    got="$("$script" asset-name 62B9A55ED371ACAD "$(tr a-f A-F <<< "$tree1")" macos-aarch64)"
    expect "any spelling of the hash and the tree names the same asset" \
        test "$got" = "compose-rust-renderer-schema-62b9a55ed371acad-$t1-macos-aarch64.tar.gz"
    expect "two trees of one schema name two assets" \
        test "$("$script" asset-name 0x62b9a55ed371acad "$tree2" macos-aarch64)" != "$got"
    expect "the nine targets a release carries, each desktop one with and without webview" \
        test "$("$script" targets | tr '\n' ' ')" = "macos-aarch64 linux-x64 linux-arm64 windows-x64 ios macos-aarch64-webview linux-x64-webview linux-arm64-webview windows-x64-webview "
    expect "something that is not a hash is refused" \
        bash -c "! '$script' asset-name not-a-hash '$tree1' linux-x64 2>/dev/null"
    expect "something that is not a tree is refused" \
        bash -c "! '$script' asset-name 0x62b9a55ed371acad not-a-tree linux-x64 2>/dev/null"
}

# The iOS bundle the release carries and the one develop publishes come from the same
# script. A fake xcodebuild makes the bundle directory, which is all the script needs of it.
nfr16_ios_package_names_the_release_asset() {
    local build="$work/ios-build" out="$work/ios-out" slice
    for slice in device simulator; do
        mkdir -p "$build/$slice"
        echo archive > "$build/$slice/libcompose_rust_renderer.a"
        echo "// header" > "$build/$slice/libcompose_rust_renderer_api.h"
    done
    mkdir -p "$work/ios-bin"
    cat > "$work/ios-bin/xcodebuild" <<'XC'
#!/usr/bin/env bash
while [[ $# -gt 0 ]]; do
    if [[ "$1" == -output ]]; then mkdir -p "$2" && echo framework > "$2/Info.plist"; fi
    shift
done
XC
    chmod +x "$work/ios-bin/xcodebuild"
    PATH="$work/ios-bin:$PATH" "$repo_root/.github/scripts/package-ios-renderer.sh" \
        compose-rust-renderer-v0.0.13-ios "$build" "$out" >/dev/null
    local tarball="$out/compose-rust-renderer-v0.0.13-ios.tar.gz"
    expect "the iOS bundle carries the release asset's name" test -f "$tarball"
    expect "its .sha256 matches it" \
        test "$(cut -d' ' -f1 < "$tarball.sha256")" = "$(sha "$tarball")"
    expect "it holds the XCFramework under the same name" \
        bash -c "tar -tzf '$tarball' | grep >/dev/null -c '^compose-rust-renderer-v0.0.13-ios.xcframework/'"
    expect "a missing slice is refused" \
        bash -c "rm '$build/device/libcompose_rust_renderer.a'; ! PATH='$work/ios-bin:$PATH' '$repo_root/.github/scripts/package-ios-renderer.sh' x '$build' '$work/ios-out-2' 2>/dev/null"
}

nfr16_publish_nothing_when_already_published() {
    local assets="$work/plan-assets" hash=62b9a55ed371acad target
    : > "$assets"
    for target in "${targets[@]}"; do
        echo "compose-rust-renderer-schema-$hash-$t1-$target.tar.gz" >> "$assets"
        echo "compose-rust-renderer-schema-$hash-$t1-$target.tar.gz.sha256" >> "$assets"
    done
    echo "compose-rust-renderer-schema-$hash-$t1.source" >> "$assets"
    expect "every asset there: nothing to publish" \
        test "$("$script" plan "0x$hash" "$tree1" "$assets" 2>/dev/null)" = publish=false
    grep -v -- "-ios.tar.gz.sha256" "$assets" > "$assets.partial"
    expect "one asset missing: publish" \
        test "$("$script" plan "0x$hash" "$tree1" "$assets.partial" 2>/dev/null)" = publish=true
    expect "another schema's assets do not count" \
        test "$("$script" plan 0x2106ffd038ad189b "$tree1" "$assets" 2>/dev/null)" = publish=true
}

# A renderer fix that leaves the schema alone is a new renderer/ tree, and so a new set of
# names: the plan publishes it, where naming by schema hash alone found every asset there.
nfr16_a_renderer_change_publishes_a_new_name() {
    local assets="$work/plan-assets"
    expect "same schema, another renderer tree: publish" \
        test "$("$script" plan 0x62b9a55ed371acad "$tree2" "$assets" 2>/dev/null)" = publish=true
    expect "same schema, same tree: nothing to publish" \
        test "$("$script" plan 0x62b9a55ed371acad "$tree1" "$assets" 2>/dev/null)" = publish=false
}

nfr16_publish_renames_only_what_matches_its_checksum() {
    local in="$work/rename-in" out="$work/rename-out"
    mkdir -p "$in"
    echo "renderer" > "$in/compose-rust-renderer-v0.0.13-linux-x64.tar.gz"
    (cd "$in" && printf '%s  %s\n' "$(sha compose-rust-renderer-v0.0.13-linux-x64.tar.gz)" \
        compose-rust-renderer-v0.0.13-linux-x64.tar.gz > compose-rust-renderer-v0.0.13-linux-x64.tar.gz.sha256)
    "$script" rename 0x62b9a55ed371acad "$tree1" "$in" "$out" >/dev/null
    local renamed="$out/compose-rust-renderer-schema-62b9a55ed371acad-$t1-linux-x64.tar.gz"
    expect "the version artifact is published under its schema name" test -f "$renamed"
    expect "its .sha256 names it and matches it" \
        test "$(cat "$renamed.sha256")" = "$(sha "$renamed")  $(basename "$renamed")"
    echo "changed" >> "$in/compose-rust-renderer-v0.0.13-linux-x64.tar.gz"
    expect "an artifact that does not match its checksum is not published" \
        bash -c "! '$script' rename 0x62b9a55ed371acad '$tree1' '$in' '$work/rename-refused' 2>/dev/null"
    expect "and nothing of it is written" \
        bash -c "! ls '$work/rename-refused'/*.tar.gz >/dev/null 2>&1"
}

nfr16_prune_keeps_recent_and_released() {
    local assets="$work/prune-assets" kept="$work/prune-kept" n hash
    : > "$assets"
    # 25 sets, published one a day: set 1 is the oldest, set 25 the newest. Sets 1 to 20 are
    # one schema each; 21 to 25 share set 20's schema with a renderer tree of their own,
    # which is what a renderer fix that leaves the schema alone publishes.
    for n in $(seq 1 25); do
        if [[ "$n" -le 20 ]]; then hash="$(hash_n "$n")"; else hash="$(hash_n 20)"; fi
        local tree
        tree="$(printf '%012x' "$n")"
        printf 'compose-rust-renderer-schema-%s-%s-linux-x64.tar.gz\t2026-10-%02dT10:00:00Z\n' "$hash" "$tree" "$n" >> "$assets"
        printf 'compose-rust-renderer-schema-%s-%s-linux-x64.tar.gz.sha256\t2026-10-%02dT10:00:01Z\n' "$hash" "$tree" "$n" >> "$assets"
        printf 'compose-rust-renderer-schema-%s-%s.source\t2026-10-%02dT10:00:02Z\n' "$hash" "$tree" "$n" >> "$assets"
    done
    printf 'notes.txt\t2026-09-01T00:00:00Z\n' >> "$assets"
    # A set named by schema hash alone, from before the tree was in the name: no revision
    # that knows its tree looks for it, so it goes, even for a released or develop's schema.
    printf 'compose-rust-renderer-schema-%s-linux-x64.tar.gz\t2026-09-02T00:00:00Z\n' "$(hash_n 1)" >> "$assets"
    printf 'compose-rust-renderer-schema-%s-linux-x64.tar.gz.sha256\t2026-09-02T00:00:01Z\n' "$(hash_n 1)" >> "$assets"
    printf 'compose-rust-renderer-schema-%s.source\t2026-09-02T00:00:02Z\n' "$(hash_n 2)" >> "$assets"
    printf 'compose-rust-renderer-schema-%s-macos-aarch64-webview.tar.gz\t2026-09-02T00:00:03Z\n' "$(hash_n 24)" >> "$assets"
    # Two released versions (an old set, and one among the newest 20 that is kept once and
    # does not push another out), and develop's own set, the oldest of all. Spelled as
    # schema-hash.txt and renderer-tree.txt have them.
    # The trees as twelve digits, which is all a name keeps of them.
    printf '0x%s %012x\n0x%s %012x\n0x%s %012x\n' \
        "$(hash_n 2)" 2 "$(hash_n 20)" 24 "$(hash_n 1)" 1 > "$kept"

    local deleted
    deleted="$("$script" prune 20 "$assets" "$kept")"
    local expected=""
    for n in 3 4 5; do
        hash="$(hash_n "$n")"
        tree="$(printf '%012x' "$n")"
        expected+="compose-rust-renderer-schema-$hash-$tree-linux-x64.tar.gz"$'\n'
        expected+="compose-rust-renderer-schema-$hash-$tree-linux-x64.tar.gz.sha256"$'\n'
        expected+="compose-rust-renderer-schema-$hash-$tree.source"$'\n'
    done
    expected+="compose-rust-renderer-schema-$(hash_n 1)-linux-x64.tar.gz"$'\n'
    expected+="compose-rust-renderer-schema-$(hash_n 1)-linux-x64.tar.gz.sha256"$'\n'
    expected+="compose-rust-renderer-schema-$(hash_n 2).source"$'\n'
    expected+="compose-rust-renderer-schema-$(hash_n 24)-macos-aarch64-webview.tar.gz"$'\n'
    expect "the newest 20 sets, both released sets and develop's set stay; older sets and every set named by hash alone go" \
        test "$(sort <<< "$deleted")" = "$(sort <<< "${expected%$'\n'}")"
    expect "an asset that is not a schema renderer is never pruned" \
        bash -c "! grep -q notes.txt <<< '$deleted'"
    expect "a set named by schema hash alone is pruned" \
        grep -q "schema-$(hash_n 1)-linux-x64.tar.gz$" <<< "$deleted"
}

nfr16_publish_skips_without_release() {
    local dir="$work/upload-none" out
    mkdir -p "$dir"
    echo x > "$dir/compose-rust-renderer-schema-62b9a55ed371acad-$t1-linux-x64.tar.gz"
    : > "$work/released"
    : > "$FAKE_LOG"
    out="$(FAKE_NO_RELEASE=1 "$script" upload "$dir" "$work/released" 2>&1)"
    expect "no renderer-dev release: the upload ends with 0" test $? -eq 0
    expect "and says so" grep -q "::notice::" <<< "$out"
    expect "and asks GitHub for nothing but whether the release exists" \
        test "$(grep -cv "^release view renderer-dev" "$FAKE_LOG")" -eq 0
}

nfr16_publish_uploads_with_clobber_and_prunes() {
    local dir="$work/upload-some" n hash
    mkdir -p "$dir"
    echo x > "$dir/compose-rust-renderer-schema-$(hash_n 30)-$t1-linux-x64.tar.gz"
    export FAKE_ASSETS="$work/upload-assets"
    : > "$FAKE_ASSETS"
    for n in $(seq 1 22); do
        hash="$(hash_n "$n")"
        printf 'compose-rust-renderer-schema-%s-%s-linux-x64.tar.gz\t2026-10-%02dT10:00:00Z\n' "$hash" "$t1" "$n" >> "$FAKE_ASSETS"
    done
    : > "$work/released"
    : > "$FAKE_LOG"
    "$script" upload "$dir" "$work/released" >/dev/null 2>&1
    expect "the upload replaces what is there" grep -q "^release upload renderer-dev .* --clobber$" "$FAKE_LOG"
    expect "the two oldest of 22 sets are deleted" \
        test "$(grep -c "^release delete-asset renderer-dev" "$FAKE_LOG")" -eq 2
    expect "no tag or release is created, moved or deleted" \
        bash -c "! grep -qE '^(release (create|delete|edit) |tag|api)' '$FAKE_LOG'"
}

# Deleting assets is allowed on renderer-dev and nowhere else. Asked to work on another
# release, the script refuses before it calls GitHub at all.
nfr16_prune_only_on_renderer_dev() {
    local dir="$work/upload-elsewhere" out status
    mkdir -p "$dir"
    echo x > "$dir/compose-rust-renderer-schema-62b9a55ed371acad-$t1-linux-x64.tar.gz"
    : > "$work/released"
    local release
    for release in v0.0.13 renderer-dev2 ""; do
        : > "$FAKE_LOG"
        out="$(SCHEMA_RENDERER_RELEASE="$release" "$script" upload "$dir" "$work/released" 2>&1)"
        status=$?
        expect "upload refuses the release '$release'" test "$status" -ne 0
        expect "and says which release it works on" grep -q "renderer-dev" <<< "$out"
        expect "and calls GitHub for nothing" test ! -s "$FAKE_LOG"
        out="$(SCHEMA_RENDERER_RELEASE="$release" "$script" promote 0x62b9a55ed371acad "$tree1" v0.0.13 "$work/promoted-elsewhere" 2>&1)"
        expect "promote refuses the release '$release' too" test $? -ne 0
    done
}

# The workflow runs when the leader dispatches it, directly or as the publish_schema_renderer
# suite of ci.yml, and on nothing else.
nfr16_publish_runs_only_when_dispatched() {
    local triggers
    triggers="$(awk '/^on:/ { inside = 1; next } inside && /^[^ #]/ { exit } inside && /^  [a-z_]+:/ { sub(/:.*/, ""); sub(/^ +/, ""); print }' \
        "$repo_root/.github/workflows/publish-schema-renderer.yml" | tr '\n' ' ')"
    expect "Publish schema renderer has workflow_dispatch and workflow_call and no other trigger" \
        test "$triggers" = "workflow_dispatch workflow_call "
    expect "ci.yml calls it only on its plan's publish_schema_renderer output" \
        python3 -I -c 'import sys; sys.exit(sys.argv[2] not in open(sys.argv[1]).read())' \
        "$repo_root/.github/workflows/ci.yml" "  publish_schema_renderer:
    if: needs.plan.outputs.publish_schema_renderer == '"'true'"'
    needs: plan
    uses: ./.github/workflows/publish-schema-renderer.yml
"
}

# Over every call any test above made: none created, edited or deleted a tag or a release.
nfr16_no_tag_or_release_is_ever_changed() {
    expect "the fake gh recorded calls at all" test -s "$FAKE_ALL_LOG"
    expect "no tag or release was created, edited or deleted" \
        bash -c "! grep -qE '^(release (create|delete|edit) |tag |api )' '$FAKE_ALL_LOG'"
}

nfr9_frame_phases_source_names_features() {
    local out="$work/source-features"
    SCHEMA_RENDERER_FEATURES=framePhases "$script" source 0x62b9a55ed371acad "$tree1" abc "$out"
    expect "the .source names the features the renderers were built with" \
        grep -qx 'features framePhases' "$out/compose-rust-renderer-schema-62b9a55ed371acad-$t1.source"
    "$script" source 0x62b9a55ed371acad "$tree1" abc "$out/plain"
    expect "and names none when built without any" \
        bash -c "! grep -q '^features' '$out/plain/compose-rust-renderer-schema-62b9a55ed371acad-$t1.source'"
}

nfr16_promote_without_build() {
    local hash=62b9a55ed371acad target
    export FAKE_SERVED="$work/served"
    mkdir -p "$FAKE_SERVED"
    for target in "${targets[@]}"; do
        local name="compose-rust-renderer-schema-$hash-$t1-$target.tar.gz"
        echo "renderer for $target" > "$FAKE_SERVED/$name"
        (cd "$FAKE_SERVED" && printf '%s  %s\n' "$(sha "$name")" "$name" > "$name.sha256")
    done
    printf 'commit abc\nrenderer-tree %s\n' "$tree1" > "$FAKE_SERVED/compose-rust-renderer-schema-$hash-$t1.source"

    local out="$work/promoted" result
    result="$("$script" promote "0x$hash" "$tree1" v0.0.13 "$out" 2>/dev/null)"
    expect "every renderer there and right: promoted" test "$result" = promoted=true
    for target in "${targets[@]}"; do
        local file="$out/compose-rust-renderer-v0.0.13-$target.tar.gz"
        expect "$target carries the release's name" test -f "$file"
        expect "$target's .sha256 names it and matches it" \
            test "$(cat "$file.sha256")" = "$(sha "$file")  $(basename "$file")"
    done

    # Built with framePhases, as the development renderers are: a release never carries them.
    local source="$FAKE_SERVED/compose-rust-renderer-schema-$hash-$t1.source"
    cp "$source" "$work/source.kept"
    printf 'features framePhases\n' >> "$source"
    result="$("$script" promote "0x$hash" "$tree1" v0.0.13 "$work/promoted-frame-phases" 2>/dev/null)"
    expect "built with framePhases: the release builds" test "$result" = promoted=false
    expect "and nothing is written" test ! -e "$work/promoted-frame-phases"
    cp "$work/source.kept" "$source"

    result="$("$script" promote "0x$hash" "$tree2" v0.0.13 "$work/promoted-other-tree" 2>/dev/null)"
    expect "no set for this renderer tree: the release builds" test "$result" = promoted=false
    expect "and nothing is written" test ! -e "$work/promoted-other-tree"

    # The name says tree 1 and the .source names another whole tree with the same first
    # twelve digits: the release does not take it on the name alone.
    printf 'commit abc\nrenderer-tree %s\n' "${t1}ffffffffffffffffffffffffffff" > "$FAKE_SERVED/compose-rust-renderer-schema-$hash-$t1.source"
    result="$("$script" promote "0x$hash" "$tree1" v0.0.13 "$work/promoted-source-differs" 2>/dev/null)"
    expect "a .source naming another whole tree: the release builds" test "$result" = promoted=false
    printf 'commit abc\nrenderer-tree %s\n' "$tree1" > "$FAKE_SERVED/compose-rust-renderer-schema-$hash-$t1.source"

    echo "changed" >> "$FAKE_SERVED/compose-rust-renderer-schema-$hash-$t1-windows-x64.tar.gz"
    result="$("$script" promote "0x$hash" "$tree1" v0.0.13 "$work/promoted-bad-sha" 2>/dev/null)"
    expect "a checksum that does not match: the release builds" test "$result" = promoted=false
    expect "and nothing is written" test ! -e "$work/promoted-bad-sha"

    rm "$FAKE_SERVED/compose-rust-renderer-schema-$hash-$t1-ios.tar.gz"
    result="$("$script" promote "0x$hash" "$tree1" v0.0.13 "$work/promoted-missing" 2>/dev/null)"
    expect "a renderer missing: the release builds" test "$result" = promoted=false
    expect "and nothing is written" test ! -e "$work/promoted-missing"
}

nfr16_publish_asset_names
nfr16_ios_package_names_the_release_asset
nfr16_publish_nothing_when_already_published
nfr16_a_renderer_change_publishes_a_new_name
nfr16_publish_renames_only_what_matches_its_checksum
nfr16_prune_keeps_recent_and_released
nfr16_publish_skips_without_release
nfr16_publish_uploads_with_clobber_and_prunes
nfr16_promote_without_build
nfr9_frame_phases_source_names_features
nfr16_prune_only_on_renderer_dev
nfr16_publish_runs_only_when_dispatched
nfr16_no_tag_or_release_is_ever_changed

[[ "$failures" -eq 0 ]] || exit 1
echo "all passed"
