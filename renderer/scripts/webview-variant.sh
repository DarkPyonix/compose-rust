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
#   - src/: the files in the module's `webview/` folder are copied in beside the no-webview
#     WebViewInstall.kt, wherever under src/ it is (src/ on the desktop modules and iOS,
#     src/bridge/ on Android), and the one named WebViewInstall.kt takes its place.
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
    # The one WebViewInstall.kt under src/, which says where the module keeps it.
    local install
    install="$(find "$module/src" -name WebViewInstall.kt -type f | head -2)"
    if [[ -z "$install" || "$install" == *$'\n'* ]]; then
        echo "error: $module/src needs exactly one WebViewInstall.kt to put the webview one in place of" >&2
        exit 1
    fi
    local dir
    dir="$(dirname "$install")"
    local backup
    backup="$(cd "$module/.." && pwd)/build/webview-variant/$(basename "$module")"
    mkdir -p "$backup"
    cp "$module/module.yaml" "$backup/module.yaml"
    cp "$install" "$backup/WebViewInstall.kt"
    WEBVIEW_VARIANT_MODULE="$module"
    WEBVIEW_VARIANT_INSTALL="$install"
    WEBVIEW_VARIANT_BACKUP="$backup"
    WEBVIEW_VARIANT_COPIED=()
    local file name
    for file in "$module"/webview/*.kt; do
        name="$(basename "$file")"
        cp "$file" "$dir/$name"
        [[ "$name" == "WebViewInstall.kt" ]] || WEBVIEW_VARIANT_COPIED+=("$dir/$name")
    done
    sed -e 's/^\([[:space:]]*\)#webview: - /\1- /' "$backup/module.yaml" > "$module/module.yaml"
    # After whatever the calling script already does on exit, such as the frame-phase build
    # putting its constant back.
    local previous=""
    eval "set -- $(trap -p EXIT)"
    previous="${3:-}"
    trap "webview_variant_end${previous:+; $previous}" EXIT
}

# Puts the module back as it is checked in. Safe to call more than once.
webview_variant_end() {
    [[ -n "${WEBVIEW_VARIANT_MODULE:-}" ]] || return 0
    local module="$WEBVIEW_VARIANT_MODULE"
    cp "$WEBVIEW_VARIANT_BACKUP/module.yaml" "$module/module.yaml"
    cp "$WEBVIEW_VARIANT_BACKUP/WebViewInstall.kt" "$WEBVIEW_VARIANT_INSTALL"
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

# What names webview code in a renderer's symbols. The first group is the system's webviews,
# which a renderer refers to when it calls them; the second is the toolkit's webview hosts and
# the renderer's own adapters over them, which only a build with web content compiles in.
WEBVIEW_SYSTEM_SYMBOLS='WKWebView|webkit_web_view_|CreateCoreWebView2|ICoreWebView2|GetAvailableCoreWebView2BrowserVersionString'
WEBVIEW_HOST_SYMBOLS='AppleWebViewHost|WindowsWebViewHost|LinuxWebViewHost|GraalWebViewHost|NativeWebViewHost|ToolkitWebViewHosts|WebViewNodeController|MacosWebViewHosts|WindowsWebViewHosts|LinuxWebViewHosts'

# Prints the symbol table of the archive $1 with the first tool that can read it: $NM when it
# is set, then nm, llvm-nm and the aarch64 cross nm. Fails when none can.
webview_variant_symbols() {
    local archive="$1" tool out
    for tool in ${NM:-} nm llvm-nm aarch64-linux-gnu-nm; do
        command -v "$tool" >/dev/null 2>&1 || continue
        # An archive member a tool does not understand is reported and skipped, so what
        # counts is that the tool listed something.
        out="$("$tool" "$archive" 2>/dev/null)" || true
        if [[ -n "$out" ]]; then
            printf '%s\n' "$out"
            return 0
        fi
    done
    echo "error: no nm here can read $archive (set NM to one that can)" >&2
    return 1
}

# Checks the archive $1 against what it is meant to be, `on` (built with web content) or
# `off` (built without). nm is read once into a variable and searched there: piping it into
# `grep -q` lets grep stop at the first match and nm die of SIGPIPE, which pipefail reports
# as a failure of the check.
#
# off: no symbol names a system webview or a webview host, defined or referenced.
# on:  the toolkit's webview host is compiled in.
webview_variant_check_archive() {
    local archive="$1" wanted="$2" symbols found
    [[ -f "$archive" ]] || { echo "error: no archive at $archive" >&2; return 1; }
    symbols="$(webview_variant_symbols "$archive")" || return 1
    case "$wanted" in
        off)
            found="$(grep -E "$WEBVIEW_SYSTEM_SYMBOLS|$WEBVIEW_HOST_SYMBOLS" <<< "$symbols" | head -20 || true)"
            if [[ -n "$found" ]]; then
                echo "error: $(basename "$archive") was built without web content but names webview code:" >&2
                printf '       %s\n' "$found" >&2
                return 1
            fi
            echo "ok    $(basename "$archive"): no webview symbols and no webview library references"
            ;;
        on)
            found="$(grep -E "$WEBVIEW_HOST_SYMBOLS" <<< "$symbols" | head -1 || true)"
            if [[ -z "$found" ]]; then
                echo "error: $(basename "$archive") was built with web content but has no webview host in it" >&2
                return 1
            fi
            echo "ok    $(basename "$archive"): carries the webview host ($found)"
            ;;
        *)
            echo "error: '$wanted' is neither on nor off" >&2
            return 2
            ;;
    esac
}

# Run as a command: webview-variant.sh check <archive> <on|off>
if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
    set -euo pipefail
    if [[ $# -ne 3 || "$1" != check ]]; then
        echo "usage: $0 check <static archive> <on|off>" >&2
        exit 2
    fi
    webview_variant_check_archive "$2" "$3"
fi
