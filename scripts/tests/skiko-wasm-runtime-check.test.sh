#!/usr/bin/env bash
# Usage: ./scripts/tests/skiko-wasm-runtime-check.test.sh
#
# The Kotlin CLI copies skiko's wasm runtime into each wasm bundle from one directory it
# shares between bundle tasks, so two tasks at once can leave a bundle with a skiko.wasm cut
# short (#1156). .github/scripts/check-skiko-wasm-runtime.sh runs in the wasmJs leg between
# the build and the tests to catch that. This proves, on fake jars built with zip and a fake
# Maven cache, that it:
#
# - accepts bundles that hold the jar's files whole;
# - rejects a cut skiko.wasm, naming the bundle and both sizes;
# - rejects a tree with no skiko.wasm at all, so a renamed directory cannot make it a no-op;
# - rejects a module without the \0asm header, even when the jar holds the same bytes;
# - rejects a jar that does not match its Maven checksum;
# - fetches the .sha1 when none is beside the jar;
# - accepts a cache that also holds an older skiko version;
# and that test.yml runs it on the wasmJs leg between the build and the tests.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/.github/scripts/check-skiko-wasm-runtime.sh"
workflow="$repo_root/.github/workflows/test.yml"
mkdir -p "$repo_root/.scratch"
work="$(mktemp -d "$repo_root/.scratch/skiko-wasm-runtime-check-test.XXXXXX")"
trap 'rm -rf -- "${work:?}"' EXIT

failures=0
ok() { printf 'ok    %s\n' "$1"; }
fail() { failures=$((failures + 1)); printf 'FAIL  %s\n' "$1" >&2; }

echo "skiko wasm runtime check"

sha1() {
    if command -v shasum >/dev/null 2>&1; then shasum -a 1 "$1" | awk '{ print $1 }'
    else sha1sum "$1" | awk '{ print $1 }'; fi
}

# A runtime jar laid out the way Maven keeps it, with skiko.wasm and skiko.mjs in it. The
# module is a wasm header followed by enough bytes that cutting it changes its size.
# Prints the jar's path.
make_jar() { # <cache> <version> <seed>
    local cache="$1" version="$2" seed="$3" dir content
    dir="$cache/org/jetbrains/skiko/skiko-js-wasm-runtime/$version"
    content="$work/content-$version-$RANDOM"
    mkdir -p "$dir" "$content"
    { printf '\000asm\001\000\000\000'; head -c 20000 /dev/zero | tr '\0' "$seed"; } > "$content/skiko.wasm"
    printf 'export const version = "%s";\n' "$version" > "$content/skiko.mjs"
    printf 'Manifest-Version: 1.0\n' > "$content/MANIFEST.MF"
    (cd "$content" && zip -q -X "$dir/skiko-js-wasm-runtime-$version.jar" skiko.wasm skiko.mjs MANIFEST.MF)
    sha1 "$dir/skiko-js-wasm-runtime-$version.jar" > "$dir/skiko-js-wasm-runtime-$version.jar.sha1"
    echo "$dir/skiko-js-wasm-runtime-$version.jar"
}

# A bundle task's output holding the jar's runtime files.
make_bundle() { # <bundles> <task> <jar>
    local out="$1/$2"
    mkdir -p "$out"
    unzip -q -o "$3" skiko.wasm skiko.mjs -d "$out"
}

run_check() { # <case> -> output in $work/<case>.log, status returned
    local case_dir="$work/$1"; shift
    "$script" --cache "$case_dir/cache" --bundles "$case_dir/bundles" "$@" > "$work/$(basename "$case_dir").log" 2>&1
}

# Whole copies pass.
c="$work/whole"
jar="$(make_jar "$c/cache" 0.9.1 a)"
make_bundle "$c/bundles" webBuildWasmJsAppWasmJsDebug "$jar"
make_bundle "$c/bundles" webBuildWasmJsTestAppWasmJsDebug "$jar"
if run_check whole; then ok "accepts bundles holding the jar's files whole"
else fail "rejected whole bundles: $(cat "$work/whole.log")"; fi

# A cut copy fails and says where and by how much.
c="$work/cut"
jar="$(make_jar "$c/cache" 0.9.1 b)"
make_bundle "$c/bundles" webBuildWasmJsAppWasmJsDebug "$jar"
make_bundle "$c/bundles" webBuildWasmJsTestAppWasmJsDebug "$jar"
cut_file="$c/bundles/webBuildWasmJsTestAppWasmJsDebug/skiko.wasm"
head -c 12000 "$cut_file" > "$cut_file.part" && mv "$cut_file.part" "$cut_file"
if run_check cut; then fail "accepted a cut skiko.wasm"
else
    ok "rejects a cut skiko.wasm"
    log="$(cat "$work/cut.log")"
    if grep -qF "$cut_file" <<<"$log" && grep -q 'expected 20008 bytes' <<<"$log" &&
        grep -q 'found 12000 bytes' <<<"$log"; then
        ok "names the cut bundle and both sizes"
    else fail "the failure does not name the bundle and both sizes: $log"; fi
fi

# Same size, different bytes: the CRC-32 catches what the size cannot.
c="$work/changed"
jar="$(make_jar "$c/cache" 0.9.1 c)"
make_bundle "$c/bundles" webBuildWasmJsAppWasmJsDebug "$jar"
changed_file="$c/bundles/webBuildWasmJsAppWasmJsDebug/skiko.wasm"
{ head -c 8 "$changed_file"; head -c 20000 /dev/zero | tr '\0' z; } > "$changed_file.part" &&
    mv "$changed_file.part" "$changed_file"
if run_check changed; then fail "accepted a skiko.wasm of the right size with other bytes"
else ok "rejects a skiko.wasm of the right size with other bytes"; fi

# A cut skiko.mjs fails too.
c="$work/cut-mjs"
jar="$(make_jar "$c/cache" 0.9.1 d)"
make_bundle "$c/bundles" webBuildWasmJsAppWasmJsDebug "$jar"
: > "$c/bundles/webBuildWasmJsAppWasmJsDebug/skiko.mjs"
if run_check cut-mjs; then fail "accepted an empty skiko.mjs"
else ok "rejects a cut skiko.mjs"; fi

# An empty tree is a failure, not a pass.
c="$work/empty"
make_jar "$c/cache" 0.9.1 e > /dev/null
mkdir -p "$c/bundles"
if run_check empty; then fail "accepted a tree with no skiko.wasm in it"
else
    if grep -q 'no skiko.wasm' "$work/empty.log"; then ok "rejects a tree with no skiko.wasm in it"
    else fail "rejected an empty tree for another reason: $(cat "$work/empty.log")"; fi
fi

# The module has to be wasm: a jar holding bytes without the header is not trusted.
c="$work/header"
dir="$c/cache/org/jetbrains/skiko/skiko-js-wasm-runtime/0.9.1"
content="$work/header-content"
mkdir -p "$dir" "$content"
printf 'not a module' > "$content/skiko.wasm"
printf 'export {};\n' > "$content/skiko.mjs"
(cd "$content" && zip -q -X "$dir/skiko-js-wasm-runtime-0.9.1.jar" skiko.wasm skiko.mjs)
sha1 "$dir/skiko-js-wasm-runtime-0.9.1.jar" > "$dir/skiko-js-wasm-runtime-0.9.1.jar.sha1"
make_bundle "$c/bundles" webBuildWasmJsAppWasmJsDebug "$dir/skiko-js-wasm-runtime-0.9.1.jar"
if run_check header; then fail "accepted a skiko.wasm without the \\0asm header"
else ok "rejects a skiko.wasm without the \\0asm header"; fi

# A jar that does not match its checksum is not used to vouch for anything.
c="$work/bad-jar"
jar="$(make_jar "$c/cache" 0.9.1 f)"
make_bundle "$c/bundles" webBuildWasmJsAppWasmJsDebug "$jar"
echo 0000000000000000000000000000000000000000 > "$jar.sha1"
if run_check bad-jar; then fail "accepted a jar that does not match its Maven checksum"
else ok "rejects a jar that does not match its Maven checksum"; fi

# No checksum beside the jar: it is fetched from the repository at the jar's own path.
c="$work/fetched"
jar="$(make_jar "$c/cache" 0.9.1 g)"
make_bundle "$c/bundles" webBuildWasmJsAppWasmJsDebug "$jar"
remote="$c/remote/org/jetbrains/skiko/skiko-js-wasm-runtime/0.9.1"
mkdir -p "$remote"
mv "$jar.sha1" "$remote/"
if SKIKO_MAVEN_REPO="file://$c/remote" run_check fetched && grep -qF "matches its Maven sha1" "$work/fetched.log"; then
    ok "fetches the .sha1 when none is beside the jar"
else fail "did not verify against a fetched .sha1: $(cat "$work/fetched.log")"; fi
rm -f -- "${remote:?}/skiko-js-wasm-runtime-0.9.1.jar.sha1"
if SKIKO_MAVEN_REPO="file://$c/remote" run_check fetched; then
    fail "accepted a jar whose checksum could be found nowhere"
else ok "rejects a jar whose checksum could be found nowhere"; fi

# An older version beside the one in use, as a cache restored by prefix leaves it.
c="$work/two-versions"
make_jar "$c/cache" 0.9.0 h > /dev/null
jar="$(make_jar "$c/cache" 0.9.1 i)"
make_bundle "$c/bundles" webBuildWasmJsAppWasmJsDebug "$jar"
if run_check two-versions; then ok "accepts a cache that also holds an older skiko version"
else fail "rejected bundles that match the newer of two jars: $(cat "$work/two-versions.log")"; fi

# The workflow runs it on the wasmJs leg, after the build and before the tests.
check_line="$(grep -n 'run: \./\.github/scripts/check-skiko-wasm-runtime\.sh' "$workflow" | head -1 | cut -d: -f1)"
build_line="$(grep -nE 'run: (\./scripts/retry-resolution\.sh )?\./kotlin build -p \$\{\{ matrix\.platform \}\}' "$workflow" |
    head -1 | cut -d: -f1)"
test_line="$(grep -nE 'run: (\./scripts/retry-resolution\.sh )?\./kotlin test -p \$\{\{ matrix\.platform \}\}' "$workflow" |
    head -1 | cut -d: -f1)"
if [[ -z "$check_line" || -z "$build_line" || -z "$test_line" ]]; then
    fail "test.yml does not run the check, the build and the tests as separate steps"
elif ((build_line < check_line && check_line < test_line)); then
    step="$(sed -n "$((check_line - 8)),${check_line}p" "$workflow")"
    if grep -qF "matrix.platform == 'wasmJs'" <<<"$step"; then
        ok "test.yml checks the runtime on the wasmJs leg between the build and the tests"
    else fail "the check step in test.yml is not limited to the wasmJs leg"; fi
else fail "test.yml does not run the check between the build and the tests"; fi

# The wasmJs leg runs its tests, and builds the Host first so the boundary tests test.
if grep -qF '{"platform":"wasmJs","runs-on":"ubuntu-latest","test":true}' "$workflow"; then
    ok "the wasmJs leg runs its tests"
else fail "the wasmJs leg of test.yml does not run its tests"; fi
host_line="$(grep -n 'run: \./renderer/web/scripts/build-host\.sh' "$workflow" | head -1 | cut -d: -f1)"
if [[ -n "$host_line" && -n "$test_line" ]] && ((host_line < test_line)); then
    ok "test.yml builds the Host before the wasmJs tests"
else fail "test.yml does not build the Host before the wasmJs tests"; fi

if ((failures > 0)); then
    echo "$failures failure(s)" >&2
    exit 1
fi
