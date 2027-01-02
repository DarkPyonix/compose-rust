#!/usr/bin/env bash
# A build with the `webview` feature refuses a renderer built without web content, and a
# build without it refuses one built with. The stand-in renderer says which kind it is the
# way a real one does, in renderer.features, and the job that tests the Host with the
# feature on asks for a stand-in of that kind.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo/scripts/stand-in-renderer.sh"
scratch="$repo/.scratch/stand-in-webview-test.$$"
trap 'rm -rf "$scratch"' EXIT

failures=0
check() { if [[ $1 -eq 0 ]]; then echo "ok   - $2"; else echo "FAIL - $2"; failures=$((failures + 1)); fi; }

bash "$script" "$scratch/plain" >/dev/null 2>&1; check $? "a stand-in builds"
symbols="$(nm "$scratch/plain/lib/libcompose_rust_renderer.a" 2>/dev/null)"
grep -qE ' T _?compose_rust_renderer_run$' <<< "$symbols"
check $? "it is the static archive a build links, with the entry point in it"
[[ ! -e "$scratch/plain/renderer.features" ]]; check $? "a stand-in claims no web content"

bash "$script" --webview "$scratch/web" >/dev/null 2>&1; check $? "a stand-in with web content builds"
grep -qx webview "$scratch/web/renderer.features" 2>/dev/null; check $? "it says so in renderer.features"
cmp -s "$scratch/web/schema-hash.txt" "$repo/compose-rust/schema-hash.txt"; check $? "it carries this checkout's schema"

bash "$script" --nothing "$scratch/no" >/dev/null 2>&1; [[ $? -eq 2 ]]; check $? "a flag nobody knows is refused"

# The step that tests with the feature on asks for the stand-in of that kind, and asks
# without the other kind's directory in the way.
step="$(grep -B4 -e 'cargo test -p compose-rust --features webview' "$repo/.github/workflows/test.yml" | grep -e 'stand-in-renderer.sh --webview --if-refused')"
[[ -n "$step" && "$step" == *"env -u COMPOSE_RUST_RENDERER_DIR"* ]]
check $? "test.yml links a stand-in with web content for the webview tests"

[[ $failures -eq 0 ]] || { echo "$failures failed"; exit 1; }
