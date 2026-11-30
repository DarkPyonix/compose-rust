#!/usr/bin/env bash
# Prefetches toolchain downloads hosted on GitHub Releases directly into Amper's
# download.cache using curl.
#
# GitHub Releases redirects with a Content-Security-Policy header line exceeding
# 8192 characters, which triggers io.ktor.utils.io.charsets.TooLongLineException
# inside Amper's Ktor HTTP client. Placing the archives in download.cache before
# Amper runs lets Amper use the cached files without contacting GitHub Releases.
#
# With DXC_PREFETCH_KOTLIN_NATIVE=1 the Kotlin/Native toolchain for this system is fetched as
# well, from Maven Central. Amper downloads it itself otherwise, and gives up on the first 429
# Central answers with; curl here waits the rate limit out. Only a build that compiles a native
# module sets it, because the archive is a few hundred megabytes.
#
# The file names are Amper's own (a hash of the URL, then the file), so Amper finds them.
set -euo pipefail

konan=https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-native-prebuilt/2.4.10
native="${DXC_PREFETCH_KOTLIN_NATIVE:-0}"

case "$(uname -s)" in
    Darwin)
        cache_dir="${1:-$HOME/Library/Caches/JetBrains/Kotlin/download.cache}"
        items=(
            "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5%2B8/OpenJDK25U-jdk_aarch64_mac_hotspot_25.0.5_8.tar.gz|f8362503fc-OpenJDK25U-jdk_aarch64_mac_hotspot_25.0.5_8.tar.gz"
            "https://github.com/pnpm/pnpm/releases/download/v11.9.0/pnpm-darwin-arm64.tar.gz|bfff255e35-pnpm-darwin-arm64.tar.gz"
            "https://github.com/cpisciotta/xcbeautify/releases/download/3.2.1/xcbeautify-3.2.1-arm64-apple-macosx.zip|c132514727-xcbeautify-3.2.1-arm64-apple-macosx.zip"
        )
        [ "$native" = 1 ] && items+=("$konan/kotlin-native-prebuilt-2.4.10-macos-aarch64.tar.gz|26d759b7fb-kotlin-native-prebuilt-2.4.10-macos-aarch64.tar.gz")
        ;;
    Linux)
        cache_dir="${1:-$HOME/.cache/JetBrains/Kotlin/download.cache}"
        case "$(uname -m)" in
            x86_64)
                items=(
                    "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5%2B8/OpenJDK25U-jdk_x64_linux_hotspot_25.0.5_8.tar.gz|bd467c5b70-OpenJDK25U-jdk_x64_linux_hotspot_25.0.5_8.tar.gz"
                    "https://github.com/pnpm/pnpm/releases/download/v11.9.0/pnpm-linux-x64.tar.gz|d30df19002-pnpm-linux-x64.tar.gz"
                )
                [ "$native" = 1 ] && items+=("$konan/kotlin-native-prebuilt-2.4.10-linux-x86_64.tar.gz|691b1a7bf3-kotlin-native-prebuilt-2.4.10-linux-x86_64.tar.gz")
                ;;
            aarch64)
                items=(
                    "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5%2B8/OpenJDK25U-jdk_aarch64_linux_hotspot_25.0.5_8.tar.gz|e259c06f4c-OpenJDK25U-jdk_aarch64_linux_hotspot_25.0.5_8.tar.gz"
                )
                [ "$native" = 1 ] && items+=("$konan/kotlin-native-prebuilt-2.4.10-linux-aarch64.tar.gz|66f9a83c65-kotlin-native-prebuilt-2.4.10-linux-aarch64.tar.gz")
                ;;
            *)
                items=()
                ;;
        esac
        ;;
    MINGW*|MSYS*|CYGWIN*)
        if [ -n "${LOCALAPPDATA:-}" ]; then
            win_cache="$(cygpath -u "$LOCALAPPDATA")/JetBrains/Kotlin/download.cache"
        else
            win_cache="$HOME/AppData/Local/JetBrains/Kotlin/download.cache"
        fi
        cache_dir="${1:-$win_cache}"
        items=(
            "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.4.1%2B1/OpenJDK25U-jdk_x64_windows_hotspot_25.0.4.1_1.zip|c93db5a50c-OpenJDK25U-jdk_x64_windows_hotspot_25.0.4.1_1.zip"
        )
        [ "$native" = 1 ] && items+=("$konan/kotlin-native-prebuilt-2.4.10-windows-x86_64.zip|d191950bff-kotlin-native-prebuilt-2.4.10-windows-x86_64.zip")
        ;;
    *)
        items=()
        ;;
esac

mkdir -p "$cache_dir"

for item in "${items[@]}"; do
    url="${item%%|*}"
    file="${item##*|}"
    dest="$cache_dir/$file"
    if [ ! -s "$dest" ]; then
        echo "prefetching $file..."
        tmp="$dest.tmp.$$"
        # A 429 or a dropped connection is retried for about five minutes: Maven Central's
        # rate limit lasts minutes, and a two second wait only spends the attempts inside it.
        if curl -fSL --retry 5 --retry-delay 60 --retry-all-errors --connect-timeout 30 "$url" -o "$tmp"; then
            mv "$tmp" "$dest"
        else
            rm -f "$tmp"
            echo "warning: failed to prefetch $file" >&2
        fi
    fi
done

# Patch Ktor HTTP client's 8192-character header line limit in any extracted toolchain distributions.
cli_dir="$(dirname "$cache_dir")/cli"
if [ -d "$cli_dir" ] && command -v python3 >/dev/null 2>&1; then
    py_cli_dir="$cli_dir"
    command -v cygpath >/dev/null 2>&1 && py_cli_dir="$(cygpath -w "$cli_dir")"
    python3 -c "
import zipfile, os

cli_dir = r'$py_cli_dir'
for root, dirs, files in os.walk(cli_dir):
    for f in files:
        if f.startswith('ktor-http-cio') and f.endswith('.jar'):
            jar_path = os.path.join(root, f)
            try:
                with zipfile.ZipFile(jar_path, 'r') as zin:
                    entries = {item.filename: zin.read(item.filename) for item in zin.infolist()}
                cls_name = 'io/ktor/http/cio/HttpParserKt.class'
                if cls_name in entries:
                    b = bytearray(entries[cls_name])
                    old_long = b'\x00\x00\x00\x00\x00\x00\x20\x00'
                    new_long = b'\x00\x00\x00\x00\x00\x01\x00\x00'
                    old_sipush = b'\x11\x20\x00'
                    new_sipush = b'\x11\x7f\xff'
                    changed = False
                    if old_long in b:
                        b = bytearray(bytes(b).replace(old_long, new_long, 1))
                        changed = True
                    if old_sipush in b:
                        b = bytearray(bytes(b).replace(old_sipush, new_sipush, 1))
                        changed = True
                    if changed:
                        entries[cls_name] = bytes(b)
                        tmp_jar = jar_path + '.tmp'
                        with zipfile.ZipFile(tmp_jar, 'w', compression=zipfile.ZIP_DEFLATED) as zout:
                            for name, data in entries.items():
                                zout.writestr(name, data)
                        os.replace(tmp_jar, jar_path)
            except Exception:
                pass
" 2>/dev/null || true
fi

