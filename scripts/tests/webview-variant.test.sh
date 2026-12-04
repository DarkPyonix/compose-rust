#!/usr/bin/env bash
# The renderer built without web content has no webview dependency and no webview code; the one
# built with it (COMPOSE_RUST_WEBVIEW=1, the Host's `webview` feature) links the toolkit's
# webview module and its hosts. What decides it is renderer/scripts/webview-variant.sh, every
# renderer build script, and the Host's build script; this checks all three without building.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
renderer="$repo_root/renderer"
variant="$renderer/scripts/webview-variant.sh"

red=0
fail() { echo "FAIL  $1"; red=1; }
pass() { echo "ok    $1"; }
check() { if eval "$2"; then pass "$1"; else fail "$1"; fi; }

modules=(macos ios linux windows desktop android)
backends='AppleWebViewHost|LinuxWebViewHost|WindowsWebViewHost|GraalWebViewHost|AndroidWebViewHost|compose\.window\.(apple|linux|windows|graalvm|android)\.webview'

for m in "${modules[@]}"; do
  yaml="$renderer/$m/module.yaml"
  check "$m: module.yaml names no webview module as a dependency" \
    "! grep -Eq '^[[:space:]]*- [^#]*-webview' '$yaml'"
  check "$m: module.yaml keeps its webview dependency for the variant" \
    "grep -Eq '^[[:space:]]*#webview: - org\\.thisisthepy\\.compose\\.window:[a-z]+-webview' '$yaml'"
  check "$m: src has the WebViewInstall.kt that installs nothing" \
    "find '$renderer/$m/src' -name WebViewInstall.kt | grep -q . && ! grep -rq 'WebViewPlatform.hosts' \$(find '$renderer/$m/src' -name WebViewInstall.kt)"
  check "$m: webview/ has the WebViewInstall.kt that installs the hosts" \
    "grep -q 'WebViewPlatform.hosts' '$renderer/$m/webview/WebViewInstall.kt'"
  check "$m: no source names a webview backend" \
    "! grep -rElq '$backends' '$renderer/$m/src'"
done
for m in macos ios linux windows android; do
  check "$m: the toolkit adapter is only in webview/" \
    "[[ -e '$renderer/$m/webview/WebViewToolkit.kt' && ! -e '$renderer/$m/src/shared/WebViewToolkit.kt' ]]"
  check "$m: the interpreter's WebView node is shared" \
    "[[ -L '$renderer/$m/src/shared/HostWebView.kt' ]]"
done
check "HostWebView.kt names no toolkit type" \
  "! grep -q 'org.thisisthepy' '$renderer/desktop/src/renderer/HostWebView.kt'"

for s in build-macos.sh build-ios.sh build-linux.sh build-windows.sh build-native.sh build-native-linux.sh; do
  f="$renderer/desktop/scripts/$s"
  check "$s chooses the variant" "grep -q 'webview_variant_begin' '$f'"
  check "$s records which variant it built" "grep -q 'webview_variant_mark' '$f'"
done
ps1="$renderer/desktop/scripts/build-native-windows.ps1"
check "build-native-windows.ps1 chooses and records the variant" \
  "grep -q 'Enter-WebViewVariant' '$ps1' && grep -q 'renderer.features' '$ps1'"

build_rs="$repo_root/compose-rust/build.rs"
check "the crate has a webview feature, off by default" \
  "grep -q '^webview = \\[\\]' '$repo_root/compose-rust/Cargo.toml' && ! grep -E '^default = ' '$repo_root/compose-rust/Cargo.toml' | grep -q webview"
check "the Host's build script compares the renderer with its feature" \
  "grep -q 'check_webview_agreement' '$build_rs' && grep -q 'CARGO_FEATURE_WEBVIEW' '$build_rs'"

# The variant itself, on a copy of a module.
scratch="$repo_root/.scratch/webview-variant-test.$$"
trap 'rm -rf "$scratch"' EXIT
module="$scratch/renderer/sample"
mkdir -p "$module/src" "$module/webview"
cat > "$module/module.yaml" <<'YAML'
dependencies:
  - org.example:base:1
  #webview: - org.thisisthepy.compose.window:apple-webview:1
YAML
echo 'internal fun installWebViews() {}' > "$module/src/WebViewInstall.kt"
echo 'internal fun installWebViews() { hosts() }' > "$module/webview/WebViewInstall.kt"
echo 'class Hosts' > "$module/webview/Hosts.kt"
original_yaml="$(cat "$module/module.yaml")"

out="$scratch/out"
mkdir -p "$out"
(
  source "$variant"
  COMPOSE_RUST_WEBVIEW=0 webview_variant_begin "$module"
  COMPOSE_RUST_WEBVIEW=0 webview_variant_mark "$out"
  [[ "$(cat "$module/module.yaml")" == "$original_yaml" && ! -e "$module/src/Hosts.kt" ]]
) && pass "without COMPOSE_RUST_WEBVIEW the module is built as it is checked in" \
  || fail "without COMPOSE_RUST_WEBVIEW the module is built as it is checked in"
check "a renderer without web content says so" "[[ -f '$out/renderer.features' && ! -s '$out/renderer.features' ]]"

(
  export COMPOSE_RUST_WEBVIEW=1
  source "$variant"
  webview_variant_begin "$module"
  grep -q '^  - org.thisisthepy.compose.window:apple-webview:1' "$module/module.yaml" || exit 1
  grep -q 'hosts()' "$module/src/WebViewInstall.kt" || exit 2
  [[ -f "$module/src/Hosts.kt" ]] || exit 3
  webview_variant_mark "$out"
) ; code=$?
check "with COMPOSE_RUST_WEBVIEW=1 the dependency and the hosts go in (step $code)" "[[ $code -eq 0 ]]"
check "a renderer with web content says so" "grep -qx webview '$out/renderer.features'"
check "the module is put back when the build ends" \
  "[[ \"\$(cat '$module/module.yaml')\" == \"\$original_yaml\" && ! -e '$module/src/Hosts.kt' ]] && ! grep -q 'hosts()' '$module/src/WebViewInstall.kt'"

exit $red
