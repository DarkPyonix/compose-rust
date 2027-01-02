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
    "find '$renderer/$m/src' -name WebViewInstall.kt | grep >/dev/null -c . && ! grep -rq 'WebViewPlatform.hosts' \$(find '$renderer/$m/src' -name WebViewInstall.kt)"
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
  "grep -Eq '^webview = \\[' '$repo_root/compose-rust/Cargo.toml' && ! grep -E '^default = ' '$repo_root/compose-rust/Cargo.toml' | grep >/dev/null -c webview"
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

# Android keeps WebViewInstall.kt in src/bridge/; the webview files go in beside it.
amodule="$scratch/renderer/android-like"
mkdir -p "$amodule/src/bridge" "$amodule/webview"
printf 'dependencies:\n  #webview: - org.thisisthepy.compose.window:android-webview:1\n' > "$amodule/module.yaml"
echo 'internal fun installWebViews() {}' > "$amodule/src/bridge/WebViewInstall.kt"
echo 'internal fun installWebViews() { hosts() }' > "$amodule/webview/WebViewInstall.kt"
echo 'class AndroidHosts' > "$amodule/webview/AndroidHosts.kt"
(
  export COMPOSE_RUST_WEBVIEW=1
  source "$variant"
  webview_variant_begin "$amodule"
  grep -q 'hosts()' "$amodule/src/bridge/WebViewInstall.kt" || exit 1
  [[ -f "$amodule/src/bridge/AndroidHosts.kt" && ! -e "$amodule/src/WebViewInstall.kt" ]] || exit 2
  grep -q '^  - org.thisisthepy.compose.window:android-webview:1' "$amodule/module.yaml" || exit 3
) ; code=$?
check "Android layout: the webview files go beside src/bridge/WebViewInstall.kt (step $code)" "[[ $code -eq 0 ]]"
check "Android layout: put back when the build ends" \
  "! grep -q 'hosts()' '$amodule/src/bridge/WebViewInstall.kt' && [[ ! -e '$amodule/src/bridge/AndroidHosts.kt' ]]"
check "the real Android module has its WebViewInstall.kt in src/bridge/" \
  "[[ -f '$renderer/android/src/bridge/WebViewInstall.kt' && -f '$renderer/android/webview/WebViewInstall.kt' ]]"
two="$scratch/renderer/two-installs"
mkdir -p "$two/src/a" "$two/src/b" "$two/webview"
touch "$two/module.yaml" "$two/src/a/WebViewInstall.kt" "$two/src/b/WebViewInstall.kt" "$two/webview/WebViewInstall.kt"
check "a module with two WebViewInstall.kt is refused" \
  "! ( export COMPOSE_RUST_WEBVIEW=1; source '$variant'; webview_variant_begin '$two' ) 2>/dev/null"

# The symbol check, with a stand-in nm that prints what each test needs.
bin="$scratch/bin"
mkdir -p "$bin"
cat > "$bin/fake-nm" <<'NM'
#!/usr/bin/env bash
cat "$FAKE_NM_SYMBOLS"
NM
chmod +x "$bin/fake-nm"
archive="$scratch/libcompose_rust_renderer.a"
echo '!<arch>' > "$archive"
plain_symbols="$scratch/plain.txt"
printf '%s\n' '0000 T _compose_rust_renderer_run' '0000 t _kfun:renderer#HostWebView' > "$plain_symbols"
system_ref="$scratch/system.txt"
printf '%s\n' '0000 T _compose_rust_renderer_run' '         U _OBJC_CLASS_$_WKWebView' > "$system_ref"
host_symbols="$scratch/host.txt"
printf '%s\n' '0000 T _compose_rust_renderer_run' '0000 t _kfun:org.thisisthepy.compose.window.apple.AppleWebViewHost#<init>' > "$host_symbols"
symcheck() { NM="$bin/fake-nm" FAKE_NM_SYMBOLS="$1" bash "$variant" check "$archive" "$2" >/dev/null 2>&1; }
check "off: a renderer naming no webview passes" "symcheck '$plain_symbols' off"
check "off: a reference to WKWebView fails" "! symcheck '$system_ref' off"
check "off: a webview host compiled in fails" "! symcheck '$host_symbols' off"
check "on: a renderer carrying the webview host passes" "symcheck '$host_symbols' on"
check "on: a renderer without the webview host fails" "! symcheck '$plain_symbols' on"
check "nm is read once into a variable, never piped into grep -q" \
  "! grep -REn 'nm[^|]*\\|[[:space:]]*grep[^|]*-[a-zA-Z]*q' '$variant' '$repo_root/.github/scripts/package-static-renderer.sh' '$repo_root/.github/workflows'"

# The packaging script, on stand-in build directories.
package="$repo_root/.github/scripts/package-static-renderer.sh"
make_build() { # dir features
  mkdir -p "$1"
  echo '!<arch>' > "$1/libcompose_rust_renderer.a"
  touch "$1/libcompose_rust_renderer_api.h"
  echo 0x1 > "$1/schema-hash.txt"
  printf '%s' "$2" > "$1/renderer.features"
}
make_build "$scratch/build-plain" ''
make_build "$scratch/build-web" $'webview\n'
pkg() { NM="$bin/fake-nm" FAKE_NM_SYMBOLS="$1" bash "$package" "$2" "$3" 0.0.0 "$scratch/out-pkg" >/dev/null 2>&1; }
check "package: the plain build is packaged as the plain asset" \
  "pkg '$plain_symbols' '$scratch/build-plain' macos-aarch64 && [[ -f '$scratch/out-pkg/compose-rust-renderer-v0.0.0-macos-aarch64.tar.gz' ]]"
check "package: the webview build is packaged as the -webview asset" \
  "pkg '$host_symbols' '$scratch/build-web' linux-x64-webview && [[ -f '$scratch/out-pkg/compose-rust-renderer-v0.0.0-linux-x64-webview.tar.gz' ]]"
check "package: the -webview asset carries renderer.features saying so" \
  "tar -xOzf '$scratch/out-pkg/compose-rust-renderer-v0.0.0-linux-x64-webview.tar.gz' ./renderer.features | grep >/dev/null -cx webview"
check "package: a plain build is not released under the -webview name" \
  "! pkg '$plain_symbols' '$scratch/build-plain' linux-x64-webview"
check "package: a webview build is not released under the plain name" \
  "! pkg '$host_symbols' '$scratch/build-web' linux-x64"
check "package: a plain build whose symbols name a webview is not released" \
  "! pkg '$system_ref' '$scratch/build-plain' linux-x64"
check "package: a build without renderer.features is refused" \
  "rm '$scratch/build-plain/renderer.features' && ! pkg '$plain_symbols' '$scratch/build-plain' linux-x64"

# CI builds and publishes both variants of every desktop system.
wf="$repo_root/.github/workflows"
check "static-renderer.yml takes a webview input and builds with it" \
  "grep -q '^      webview:' '$wf/static-renderer.yml' && grep -q \"COMPOSE_RUST_WEBVIEW: \\\${{ inputs.webview\" '$wf/static-renderer.yml'"
check "windows-static.yml takes a webview input and builds with it" \
  "grep -q '^      webview:' '$wf/windows-static.yml' && grep -q \"COMPOSE_RUST_WEBVIEW: \\\${{ inputs.webview\" '$wf/windows-static.yml'"
for w in test-native-renderer.yml publish-schema-renderer.yml; do
  for j in macos-static-webview linux-static-webview linux-arm64-static-webview windows-static-webview; do
    check "$w builds $j and its publishing job waits for it" \
      "grep -q '^  $j:' '$wf/$w' && grep -Eq '^    needs: .*[ ,\\[]$j[],]' '$wf/$w'"
  done
done
check "the release promotes the webview assets as well" \
  "grep -q 'promoted/compose-rust-renderer-\\\${{ github.ref_name }}-windows-x64-webview.tar.gz' '$wf/test-native-renderer.yml'"
check "every desktop OS runs the loaded-library check on both variants" \
  "grep -q 'fixtures/webview-load/Cargo.toml' '$wf/static-renderer.yml' && grep -q 'fixtures/webview-load/Cargo.toml' '$wf/windows-static.yml'"
fixture="$repo_root/compose-rust/tests/fixtures/webview-load"
check "the loaded-library fixture forwards the webview feature" \
  "grep -q 'webview = \\[\"compose-rust/webview\"\\]' '$fixture/Cargo.toml'"
check "the fixture fails when a webview library is loaded before the first node" \
  "grep -q 'a webview library was loaded with no WebView node' '$fixture/src/main.rs'"
check "the fixture fails when no webview library is loaded after the first node" \
  "grep -q 'no webview library was loaded after a WebView node was made' '$fixture/src/main.rs'"

# WebKit is opened by the toolkit at the first host, so nothing links it: an application whose
# window shows no web content must not load it, with the feature or without it.
check "the Host links no WebKit framework" \
  "! grep -q 'framework=WebKit' '$repo_root/compose-rust/build.rs'"
check "the GraalVM macOS image links no WebKit framework" \
  "! grep -q 'NativeLinkerOption=WebKit' '$renderer/desktop/scripts/build-native.sh'"

exit $red
