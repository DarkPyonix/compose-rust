#!/usr/bin/env bash
# The renderers published by schema hash and renderer tree, on the one release that holds them.
#
# A crate version stays the same between two releases while its schema moves on, so a git
# dependency on a revision after a release gets a crate whose version names a renderer of
# another schema. The crate's build script then looks for the renderer published for its
# schema and its renderer/ tree, on the release tagged renderer-dev, under these names:
#
#   compose-rust-renderer-schema-<hash>-<tree>-<target>.tar.gz and .sha256
#
# <hash> is the value of compose-rust/schema-hash.txt without 0x, in sixteen lowercase hex
# digits. <tree> is the first twelve digits of compose-rust/renderer-tree.txt, the git tree
# of renderer/ the renderers were built from. The tree is in the name because a renderer fix
# that leaves the schema alone would otherwise be published under the name of the renderer
# it fixes, and a revision pinned to the fix would quietly get the old one. The contents are
# exactly the version artifact's. Beside them,
#
#   compose-rust-renderer-schema-<hash>-<tree>.source
#
# says which commit they were built from and the whole renderer/ tree, which a release checks
# again before it reuses them instead of building its own.
#
# Assets named by schema hash alone, from before the tree was in the name, belong to no set:
# no revision that knows its tree looks for them, so pruning deletes them.
#
# The renderer-dev tag and release exist already (the owner made them once). Nothing here
# creates, moves or deletes a tag or a release: it uploads, replaces and deletes assets on
# that one release, and when the release is not there it says so and does nothing.
#
# Usage:
#   schema-renderer.sh asset-name <hash> <tree> <target>
#   schema-renderer.sh targets
#   schema-renderer.sh rename <hash> <tree> <in-dir> <out-dir>
#       Copy each compose-rust-renderer-v<version>-<target>.tar.gz in <in-dir>, after checking
#       it against its .sha256, to <out-dir> under its schema name with a .sha256 to match.
#   schema-renderer.sh source <hash> <tree> <commit> <out-dir>
#       SCHEMA_RENDERER_FEATURES, when set, adds a `features <list>` line: the renderer build
#       features they were built with. A promote refuses renderers built with framePhases.
#   schema-renderer.sh plan <hash> <tree> <assets-file>
#       Prints publish=false when every asset for <hash> and <tree> is already in
#       <assets-file> (one asset name per line, as the release lists them), publish=true
#       otherwise. A new renderer/ tree with the same schema is a new set of names.
#   schema-renderer.sh prune <keep> <assets-file> <kept-file>
#       <assets-file> holds "<name><TAB><created at>" lines; <kept-file> holds "<hash> <tree>"
#       lines. Prints the schema assets to delete: everything but the <keep> most recently
#       published (hash, tree) sets and each one <kept-file> names, which is every released
#       version's and develop's own. Assets named by schema hash alone are deleted as well.
#   schema-renderer.sh upload <dir> <kept-file>
#       Uploads every file in <dir> to renderer-dev with --clobber, then prunes.
#   schema-renderer.sh promote <hash> <tree> <version> <out-dir>
#       Downloads the renderers for <hash> and <tree> from renderer-dev, checks each against
#       its .sha256 and the .source against <tree>, and writes them to <out-dir> under the
#       names the release for <version> carries. Prints promoted=true when every one was
#       there and right, promoted=false (and writes nothing) otherwise.
#
# <tree> is the whole forty-digit git tree id; names use its first twelve digits.
#
# SCHEMA_RENDERER_RELEASE, when set, has to be renderer-dev; upload and promote refuse any
# other value. GH names the gh executable (default gh), so the tests can stand a fake in for GitHub.
set -euo pipefail

# The one release this script may change. SCHEMA_RENDERER_RELEASE can name another only to be
# refused: deleting assets is allowed on renderer-dev alone, so asking for any other release
# stops the script before it calls GitHub.
RELEASE=renderer-dev
REQUESTED_RELEASE="${SCHEMA_RENDERER_RELEASE-$RELEASE}"
KEEP_RECENT=20
# Each desktop system twice: without web content and with it (-webview), which the crate's
# build script asks for under its `webview` feature. iOS is one package for both.
TARGETS=(macos-aarch64 linux-x64 linux-arm64 windows-x64 ios
    macos-aarch64-webview linux-x64-webview linux-arm64-webview windows-x64-webview)
GH="${GH:-gh}"

fail() {
    echo "error: $1" >&2
    exit 1
}

# The hash as file names spell it.
digits() {
    local hash="${1//[[:space:]]/}"
    hash="${hash#0x}"
    hash="${hash#0X}"
    hash="$(tr '[:upper:]' '[:lower:]' <<< "$hash")"
    [[ "$hash" =~ ^[0-9a-f]{1,16}$ ]] || fail "'$1' is not a schema hash (sixteen hex digits, with or without 0x)"
    printf '%16s' "$hash" | tr ' ' 0
}

# A renderer/ tree as file names spell it: its first twelve lowercase hex digits.
tree_digits() {
    local tree="${1//[[:space:]]/}"
    tree="$(tr '[:upper:]' '[:lower:]' <<< "$tree")"
    [[ "$tree" =~ ^[0-9a-f]{12,40}$ ]] || fail "'$1' is not a git tree id (twelve to forty hex digits)"
    echo "${tree:0:12}"
}

# The (hash, tree) key every name of one set shares.
key() { # hash tree
    local hash tree
    hash="$(digits "$1")" || exit 1
    tree="$(tree_digits "$2")" || exit 1
    echo "$hash-$tree"
}

asset_name() { # hash tree target
    local k
    k="$(key "$1" "$2")" || exit 1
    echo "compose-rust-renderer-schema-$k-$3.tar.gz"
}

source_name() { # hash tree
    local k
    k="$(key "$1" "$2")" || exit 1
    echo "compose-rust-renderer-schema-$k.source"
}

sha256() {
    if command -v shasum >/dev/null; then
        shasum -a 256 "$1" | cut -d' ' -f1
    else
        sha256sum "$1" | cut -d' ' -f1
    fi
}

# Whether <file> hashes to what <file>.sha256 says. The name in the .sha256 is not read: it
# is whatever the packaging job had on its command line.
checksum_matches() {
    [[ -f "$1" && -f "$1.sha256" ]] || return 1
    local expected
    expected="$(cut -d' ' -f1 < "$1.sha256" | tr '[:upper:]' '[:lower:]')"
    [[ "$expected" =~ ^[0-9a-f]{64}$ ]] || return 1
    [[ "$(sha256 "$1")" == "$expected" ]]
}

# <from> copied to <to-dir>/<to-name>, with a .sha256 that names it.
copy_as() { # from to-dir to-name
    cp "$1" "$2/$3"
    (cd "$2" && printf '%s  %s\n' "$(sha256 "$3")" "$3" > "$3.sha256")
}

all_assets() { # hash tree
    local target
    for target in "${TARGETS[@]}"; do
        asset_name "$1" "$2" "$target"
        echo "$(asset_name "$1" "$2" "$target").sha256"
    done
    source_name "$1" "$2"
}

cmd_rename() { # hash tree in out
    local hash="$1" tree="$2" in="$3" out="$4" file base target found=0
    mkdir -p "$out"
    for file in "$in"/compose-rust-renderer-v*.tar.gz; do
        [[ -f "$file" ]] || continue
        base="$(basename "$file" .tar.gz)"
        # The target is the published one the name ends with; a version can carry dashes
        # of its own (0.1.0-rc.1), so it is not split on them.
        target=""
        local candidate
        for candidate in "${TARGETS[@]}"; do
            [[ "$base" == compose-rust-renderer-v*-"$candidate" ]] && target="$candidate"
        done
        [[ -n "$target" ]] || fail "$file is not for a published target (${TARGETS[*]})"
        checksum_matches "$file" || fail "$file does not match $file.sha256, so it is not published"
        copy_as "$file" "$out" "$(asset_name "$hash" "$tree" "$target")"
        found=$((found + 1))
    done
    [[ "$found" -gt 0 ]] || fail "no compose-rust-renderer-v*.tar.gz in $in"
}

cmd_source() { # hash tree commit out
    local name
    name="$(source_name "$1" "$2")" || exit 1
    mkdir -p "$4"
    printf 'commit %s\nrenderer-tree %s\n' "$3" "${2//[[:space:]]/}" > "$4/$name"
    # The renderer build features they carry, framePhases for the development renderers.
    if [[ -n "${SCHEMA_RENDERER_FEATURES:-}" ]]; then
        printf 'features %s\n' "$SCHEMA_RENDERER_FEATURES" >> "$4/$name"
    fi
}

cmd_plan() { # hash tree assets-file
    local name names
    names="$(all_assets "$1" "$2")" || exit 1
    while read -r name; do
        if ! grep -qxF "$name" "$3"; then
            echo "publish=true"
            return 0
        fi
    done <<< "$names"
    echo "::notice::every renderer for schema 0x$(digits "$1") and renderer tree $(tree_digits "$2") is already on $RELEASE; nothing to publish" >&2
    echo "publish=false"
}

cmd_prune() { # keep assets-file kept-file
    local keep="$1" assets="$2" named="$3"
    [[ "$keep" =~ ^[0-9]+$ ]] || fail "'$keep' is not a count"
    local name created k stamped=""
    while IFS=$'\t' read -r name created; do
        k="$(key_of "$name")" || continue
        stamped+="$created $k"$'\n'
    done < "$assets"
    # The sets in order of their newest asset, newest first, the first <keep> of them.
    # The timestamps are ISO 8601, which sort as text.
    local kept
    kept="$(printf '%s' "$stamped" | sort -r |
        awk -v keep="$keep" '!seen[$2]++ && n < keep { print $2; n++ }')"
    # And each set <kept-file> names, in the spelling file names use: every released
    # version's and develop's own, so neither is pruned however many sets come after it.
    local hash tree
    while read -r hash tree _; do
        [[ -n "$hash" ]] || continue
        # A line that cannot be read keeps nothing, and is said so; it does not stop the
        # upload that has already happened.
        if ! k="$(key "$hash" "$tree" 2>/dev/null)"; then
            echo "::warning::'$hash $tree' is not a schema hash and a renderer tree; it keeps nothing on $RELEASE" >&2
            continue
        fi
        kept+=$'\n'"$k"
    done < "$named"
    while IFS=$'\t' read -r name _; do
        if k="$(key_of "$name")"; then
            grep -qxF "$k" <<< "$kept" || echo "$name"
        elif hash_only "$name"; then
            echo "$name"
        fi
    done < "$assets"
}

# The (hash, tree) key a schema asset is named after. Fails for any other asset.
key_of() { # name
    [[ "$1" =~ ^compose-rust-renderer-schema-([0-9a-f]{16})-([0-9a-f]{12})[-.] ]] || return 1
    echo "${BASH_REMATCH[1]}-${BASH_REMATCH[2]}"
}

# Whether an asset is named by schema hash alone, as every set was before the tree was in the
# name: the hash followed by a target or by .source. A target never starts with twelve hex
# digits, so a name with a tree is never taken for one.
hash_only() { # name
    [[ "$1" =~ ^compose-rust-renderer-schema-[0-9a-f]{16}(\.source|-(macos|linux|windows|ios)[-a-z0-9]*\.tar\.gz(\.sha256)?)$ ]]
}

# Whether renderer-dev exists. A missing release is a notice and not a failure, because the
# owner makes it once and nothing here may create one; any other answer from gh is a failure.
release_exists() {
    local err
    if err="$("$GH" release view "$RELEASE" --json name 2>&1 >/dev/null)"; then
        return 0
    fi
    if grep -qi "not found" <<< "$err"; then
        return 1
    fi
    fail "gh could not read the $RELEASE release: $err"
}

# Refuse to work on any release but renderer-dev, before anything is asked of GitHub.
only_renderer_dev() {
    [[ "$REQUESTED_RELEASE" == "$RELEASE" ]] ||
        fail "this script uploads to and prunes only the $RELEASE release, and '$REQUESTED_RELEASE' was asked for. Version releases are attached by test-native-renderer.yml and are never pruned; unset SCHEMA_RENDERER_RELEASE."
}

cmd_upload() { # dir kept-file
    local dir="$1" named="$2"
    only_renderer_dev
    if ! release_exists; then
        echo "::notice::the $RELEASE release does not exist, so nothing was uploaded. The owner creates it once; this workflow never creates a tag or a release."
        return 0
    fi
    local files=("$dir"/*)
    [[ -e "${files[0]}" ]] || fail "nothing to upload in $dir"
    "$GH" release upload "$RELEASE" "${files[@]}" --clobber
    local listing
    listing="$(mktemp)"
    "$GH" release view "$RELEASE" --json assets --jq '.assets[] | [.name, .createdAt] | @tsv' > "$listing"
    local name
    while read -r name; do
        [[ -n "$name" ]] || continue
        echo "removing $name"
        "$GH" release delete-asset "$RELEASE" "$name" --yes
    done < <(cmd_prune "$KEEP_RECENT" "$listing" "$named")
    rm -f "$listing"
}

cmd_promote() { # hash tree version out
    local hash="$1" tree="$2" version="${3#v}" out="$4"
    only_renderer_dev
    local work
    work="$(mktemp -d)"
    # Nothing is written to <out> until every renderer has been checked, so a release that
    # falls back to building does not also carry half of these.
    if ! promote_into "$hash" "$tree" "$work"; then
        rm -rf "$work"
        echo "promoted=false"
        return 0
    fi
    mkdir -p "$out"
    local target
    for target in "${TARGETS[@]}"; do
        copy_as "$work/$(asset_name "$hash" "$tree" "$target")" "$out" "compose-rust-renderer-v$version-$target.tar.gz"
    done
    rm -rf "$work"
    echo "promoted=true"
}

promote_into() { # hash tree work
    local hash="$1" tree="$2" work="$3" name
    while read -r name; do
        if ! "$GH" release download "$RELEASE" --pattern "$name" --dir "$work" >/dev/null 2>&1 ||
            [[ ! -f "$work/$name" ]]; then
            echo "::notice::$RELEASE has no $name, so the release builds its renderers" >&2
            return 1
        fi
    done < <(all_assets "$hash" "$tree")
    # A release renderer records no frame phases, and these were built to.
    if grep -qE '^features .*\bframePhases\b' "$work/$(source_name "$hash" "$tree")"; then
        echo "::notice::the renderers on $RELEASE for schema 0x$(digits "$hash") and renderer tree $(tree_digits "$tree") were built with framePhases, which a release renderer is built without, so the release builds its own" >&2
        return 1
    fi
    if ! grep -qxF "renderer-tree $tree" "$work/$(source_name "$hash" "$tree")"; then
        echo "::notice::the .source on $RELEASE for schema 0x$(digits "$hash") and renderer tree $(tree_digits "$tree") names another renderer/ tree than this commit's ($tree), so the release builds its own" >&2
        return 1
    fi
    local target
    for target in "${TARGETS[@]}"; do
        name="$(asset_name "$hash" "$tree" "$target")"
        if ! checksum_matches "$work/$name"; then
            echo "::notice::$name on $RELEASE does not match its .sha256, so the release builds its renderers" >&2
            return 1
        fi
    done
}

[[ $# -ge 1 ]] || fail "usage: $0 asset-name|targets|rename|source|plan|prune|upload|promote ..."
command="$1"
shift
case "$command" in
    asset-name) [[ $# -eq 3 ]] || fail "usage: $0 asset-name <hash> <tree> <target>"; asset_name "$@" ;;
    targets) printf '%s\n' "${TARGETS[@]}" ;;
    rename) [[ $# -eq 4 ]] || fail "usage: $0 rename <hash> <tree> <in-dir> <out-dir>"; cmd_rename "$@" ;;
    source) [[ $# -eq 4 ]] || fail "usage: $0 source <hash> <tree> <commit> <out-dir>"; cmd_source "$@" ;;
    plan) [[ $# -eq 3 ]] || fail "usage: $0 plan <hash> <tree> <assets-file>"; cmd_plan "$@" ;;
    prune) [[ $# -eq 3 ]] || fail "usage: $0 prune <keep> <assets-file> <kept-file>"; cmd_prune "$@" ;;
    upload) [[ $# -eq 2 ]] || fail "usage: $0 upload <dir> <kept-file>"; cmd_upload "$@" ;;
    promote) [[ $# -eq 4 ]] || fail "usage: $0 promote <hash> <tree> <version> <out-dir>"; cmd_promote "$@" ;;
    *) fail "unknown command '$command'" ;;
esac
