#!/usr/bin/env bash
# Usage: .github/scripts/check-skiko-wasm-runtime.sh [--cache <dir>] [--bundles <dir>]
#
# Checks that every skiko.wasm and skiko.mjs the wasm bundle tasks copied into their
# bundles is the whole file from skiko's runtime jar, and fails with the bundle path, the
# expected size and the actual size when one is not.
#
# Why: the Kotlin CLI unpacks skiko's runtime jar for every wasm bundle task into one
# shared directory, renderer/build/temp/skiko-js-wasm-runtime, overwriting each file in
# place, and then copies skiko.wasm and skiko.mjs from there into the task's own bundle.
# When two bundle tasks run at once, one can copy a skiko.wasm the other is still writing.
# Nothing fails at build time: the short module is found only when a browser compiles it,
# as "section extends past end of the module", which reads like a broken download. This
# check names the real problem before any test runs.
#
#   --cache    the Maven cache the Kotlin CLI resolves into
#              (default: ~/.cache/JetBrains/Kotlin/.m2.cache, or the macOS one if only that
#              exists)
#   --bundles  where the bundle tasks write (default: renderer/build/tasks)
#
# The jar is first checked against its own Maven checksum: a .sha256 or .sha1 beside it,
# or else the .sha1 fetched from SKIKO_MAVEN_REPO (default Maven Central) at the jar's
# path under the cache. The cache may hold more than one skiko version, because a CI cache
# restored by prefix keeps the old one next to the new; the bundles must then match one of
# them entirely.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cache=""
bundles="$repo_root/renderer/build/tasks"
maven_repo="${SKIKO_MAVEN_REPO:-https://repo1.maven.org/maven2}"

while (($# > 0)); do
    case "$1" in
        --cache) cache="${2:?--cache needs a directory}"; shift 2 ;;
        --bundles) bundles="${2:?--bundles needs a directory}"; shift 2 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

if [[ -z "$cache" ]]; then
    cache="$HOME/.cache/JetBrains/Kotlin/.m2.cache"
    mac_cache="$HOME/Library/Caches/JetBrains/Kotlin/.m2.cache"
    [[ ! -d "$cache" && -d "$mac_cache" ]] && cache="$mac_cache"
fi
cache="${cache%/}"

die() { echo "error: $*" >&2; exit 1; }

sha_of() { # <algorithm bits> <file>
    if command -v shasum >/dev/null 2>&1; then
        shasum -a "$1" "$2" | awk '{ print $1 }'
    else
        "sha${1}sum" "$2" | awk '{ print $1 }'
    fi
}

# CRC-32 of a file, as eight lowercase hex digits. gzip stores the CRC-32 of its input in
# the first four bytes of its trailer, least significant byte first, which is the same
# CRC unzip -v prints, without needing a tool that is not on every runner.
crc_of() {
    gzip -c < "$1" | tail -c 8 | head -c 4 | od -An -tx1 |
        awk '{ for (i = NF; i >= 1; i--) printf "%s", $i } END { print "" }'
}

size_of() { wc -c < "$1" | tr -d ' '; }

# --- the jar ---------------------------------------------------------------------------

[[ -d "$cache" ]] || die "no Maven cache at $cache; the wasm build resolves skiko there"
jars=()
while IFS= read -r jar; do
    jars+=("$jar")
done < <(find "$cache" -type f -name 'skiko-js-wasm-runtime-*.jar' \
    ! -name '*-sources.jar' ! -name '*-javadoc.jar' | sort)
((${#jars[@]} > 0)) || die "no skiko-js-wasm-runtime jar under $cache"

verify_checksum() { # <jar>
    local jar="$1" expected actual bits relative
    if [[ -f "$jar.sha256" ]]; then
        bits=256; expected="$(awk '{ print $1; exit }' "$jar.sha256")"
    elif [[ -f "$jar.sha1" ]]; then
        bits=1; expected="$(awk '{ print $1; exit }' "$jar.sha1")"
    else
        bits=1
        relative="${jar#"$cache"/}"
        expected="$(curl -fsSL --retry 3 "$maven_repo/$relative.sha1" | awk '{ print $1; exit }')" ||
            expected=""
        [[ -n "$expected" ]] ||
            { echo "error: $jar has no checksum beside it and $maven_repo/$relative.sha1 could not be fetched" >&2; return 1; }
    fi
    actual="$(sha_of "$bits" "$jar")"
    if [[ "$(tr 'A-F' 'a-f' <<<"$expected")" != "$actual" ]]; then
        echo "error: $jar does not match its Maven sha$bits (expected $expected, got $actual)" >&2
        return 1
    fi
    echo "ok    $jar matches its Maven sha$bits"
}

for jar in "${jars[@]}"; do
    verify_checksum "$jar" || exit 1
done

# The size and CRC-32 of a runtime file in one jar, as "<size> <crc>", from the single
# entry whose last path component is that name.
entry_of() { # <jar> <name>
    unzip -v "$1" | awk -v name="$2" '
        $1 ~ /^[0-9]+$/ && NF >= 8 {
            n = split($NF, parts, "/")
            if (parts[n] == name) { found++; line = $1 " " tolower($7) }
        }
        END { if (found == 1) print line }'
}

# --- the bundles -----------------------------------------------------------------------

[[ -d "$bundles" ]] || die "no bundle directory at $bundles; build the wasm bundles first"
modules=()
while IFS= read -r module; do
    modules+=("$module")
done < <(find "$bundles" -type f -name skiko.wasm | sort)
# A renamed task directory, or a build that bundled no skiko at all, would otherwise pass
# this check by finding nothing to check.
((${#modules[@]} > 0)) || die "no skiko.wasm under $bundles, so there is nothing to check"

files=()
header_failures=0
for module in "${modules[@]}"; do
    files+=("$module")
    companion="$(dirname "$module")/skiko.mjs"
    if [[ -f "$companion" ]]; then
        files+=("$companion")
    else
        echo "error: $companion is missing beside $module" >&2
        header_failures=$((header_failures + 1))
    fi
    magic="$(head -c 4 "$module" | od -An -tx1 | tr -d ' \n')"
    if [[ "$magic" != "0061736d" ]]; then
        echo "error: $module does not start with the wasm header \\0asm (it starts with ${magic:-nothing})" >&2
        header_failures=$((header_failures + 1))
    fi
done

# Checks every file against one jar. Prints a line for each mismatch and returns how many.
compare_with() { # <jar>
    local jar="$1" file name expected actual_size actual_crc mismatches=0
    for file in "${files[@]}"; do
        name="$(basename "$file")"
        expected="$(entry_of "$jar" "$name")"
        if [[ -z "$expected" ]]; then
            echo "  $file: $jar has no single $name entry"
            mismatches=$((mismatches + 1))
            continue
        fi
        actual_size="$(size_of "$file")"
        actual_crc="$(crc_of "$file")"
        if [[ "$actual_size $actual_crc" != "$expected" ]]; then
            echo "  $file: expected ${expected% *} bytes (CRC-32 ${expected#* }), found $actual_size bytes (CRC-32 $actual_crc)"
            mismatches=$((mismatches + 1))
        fi
    done
    ((mismatches == 0))
}

matched=""
report=""
for jar in "${jars[@]}"; do
    if out="$(compare_with "$jar")"; then
        matched="$jar"
        break
    fi
    report+="against $jar:"$'\n'"$out"$'\n'
done

if [[ -z "$matched" ]]; then
    echo "error: the bundled skiko runtime is not the one in the jar; a bundle task copied a file another was still writing" >&2
    printf '%s' "$report" >&2
    exit 1
fi
((header_failures == 0)) || exit 1
echo "ok    ${#files[@]} skiko runtime file(s) under $bundles match $matched"
