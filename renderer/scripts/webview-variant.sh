# Sourced by the renderer build scripts. Chooses whether the renderer being built carries web
# content (the `WebView` widget's webviews), which an application asks for with the Cargo
# feature `webview` and a renderer build asks for with COMPOSE_RUST_WEBVIEW=1.
#
# A renderer without it has no webview dependency, links no webview code and no webview
# library, and draws every `WebView` node's fallback with a WebViewUnavailable report. A
# renderer with it links the fork's webview module for its system, and opens the system's
# webview library at the first `WebView` node.
#
# The two builds differ in two places of a module, both put back when the build ends:
#   - module.yaml: each `#webview: - <dependency>` line becomes `- <dependency>`;
#   - src/: the files in the module's `webview/` folder are copied in, and the one named
#     WebViewInstall.kt takes the place of the no-webview one.
# The output directory records which build it holds in `renderer.features`, which the Host's
# build script compares with its own `webview` feature.

# Whether this build carries web content.
webview_variant_on() {
    [[ "${COMPOSE_RUST_WEBVIEW:-0}" == "1" ]]
}

# Turns the module at $1 (a directory with module.yaml, src/ and webview/) into the web
# content build when it is asked for, and arranges for it to be put back on exit.
webview_variant_begin() {
    local module="$1"
    webview_variant_on || return 0
    [[ -d "$module/webview" ]] || {
        echo "error: $module has no webview/ folder, so it cannot be built with web content" >&2
        exit 1
    }
    local backup
    backup="$(cd "$module/.." && pwd)/build/webview-variant/$(basename "$module")"
    mkdir -p "$backup"
    cp "$module/module.yaml" "$backup/module.yaml"
    cp "$module/src/WebViewInstall.kt" "$backup/WebViewInstall.kt"
    WEBVIEW_VARIANT_MODULE="$module"
    WEBVIEW_VARIANT_BACKUP="$backup"
    WEBVIEW_VARIANT_COPIED=()
    local file name
    for file in "$module"/webview/*.kt; do
        name="$(basename "$file")"
        cp "$file" "$module/src/$name"
        [[ "$name" == "WebViewInstall.kt" ]] || WEBVIEW_VARIANT_COPIED+=("$module/src/$name")
    done
    sed -e 's/^\([[:space:]]*\)#webview: - /\1- /' "$backup/module.yaml" > "$module/module.yaml"
    trap webview_variant_end EXIT
}

# Puts the module back as it is checked in. Safe to call more than once.
webview_variant_end() {
    [[ -n "${WEBVIEW_VARIANT_MODULE:-}" ]] || return 0
    local module="$WEBVIEW_VARIANT_MODULE"
    cp "$WEBVIEW_VARIANT_BACKUP/module.yaml" "$module/module.yaml"
    cp "$WEBVIEW_VARIANT_BACKUP/WebViewInstall.kt" "$module/src/WebViewInstall.kt"
    local file
    for file in ${WEBVIEW_VARIANT_COPIED[@]+"${WEBVIEW_VARIANT_COPIED[@]}"}; do
        rm -f -- "${file:?}"
    done
    WEBVIEW_VARIANT_MODULE=""
}

# Records in the output directory $1 which build it holds.
webview_variant_mark() {
    local out="$1"
    if webview_variant_on; then
        printf 'webview\n' > "$out/renderer.features"
    else
        : > "$out/renderer.features"
    fi
}
