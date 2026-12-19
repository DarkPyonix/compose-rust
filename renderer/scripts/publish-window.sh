#!/usr/bin/env bash
# Publishes the fork's window modules to the local Maven repository.
#
# Usage: publish-window.sh
#
# The window code is the Compose fork's, at the commit build-compose.sh pins. The renderer
# depends on it as org.thisisthepy.compose.window:<module>:1.13.0-rc01-ext.2, so the modules are built
# from that commit and published under ~/.m2 before the renderer is, the same way the patched
# Compose is. common is published on every machine. The GraalVM window modules and the scene
# they name are published wherever the fork's desktop Compose is in the local repository, which
# is every build of the renderer's desktop module, so a Linux or Windows checkout resolves the
# coordinates that module asks for. native/macos is published on a Mac and native/linux on
# Linux, because each is built from that system's headers, and windows-shared on Windows, the
# host the Windows renderer is built on.
#
# The webview hosts (a renderer built with web content links one) are published beside the
# window of the same system: graalvm-webview with the GraalVM modules, apple-webview with
# native/macos, linux-webview with native/linux, windows-webview with windows-shared. A pinned
# fork commit older than the webview hosts has none of their folders, and each is skipped with
# a message saying so; a renderer without web content does not ask for them.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$script_dir/../.." && pwd)"

fork_dir="$("$repo/scripts/fetch-fork-window.sh")"
window="$fork_dir/extended/window"

# Ensure the toolchain distribution is provisioned and its Ktor line limit is patched
# before entering the fork window directory.
if [[ -x "$repo/renderer/kotlin" ]]; then
    "$repo/renderer/kotlin" --version >/dev/null 2>&1 || true
fi

modules=(common)
# Adds the webview module at extended/window/$1 when the pinned commit has it.
add_webview_module() {
    if [[ -d "$window/$1" ]]; then
        modules+=("$1")
    else
        echo "publish-window: the pinned fork commit has no extended/window/$1; skipping it (a renderer with web content cannot resolve it until the pin includes it)" >&2
    fi
}
# The GraalVM window modules name scene (compile-only, for the window surfaces runComposeWindow
# uses), and scene compiles against the fork's Compose for the desktop, which only a build that
# published it has (build-compose.sh, or the compose-fork-desktop artifact in CI). A
# Kotlin/Native build needs none of the three, and would fail resolving scene's Compose.
if [[ -d "$HOME/.m2/repository/org/thisisthepy/compose/ui/ui-desktop" ]]; then
    modules+=(scene graalvm/graalvm-macos graalvm/graalvm-linux graalvm/graalvm-windows)
    add_webview_module graalvm/graalvm-webview
fi
# native/macos compiles against the fork's Compose for macosArm64, which only a build that ran
# build-compose.sh --target macosArm64 has; a desktop-only build has no use for it.
case "$(uname -s)" in
    Darwin)
        if [[ -d "$HOME/.m2/repository/org/thisisthepy/compose/ui/ui-macosarm64" ]]; then
            # native/macos names ../../scene, so scene is published with it even on a Mac that
            # has only the macosArm64 Compose and not the desktop one.
            [[ " ${modules[*]} " == *" scene "* ]] || modules+=(scene)
            # native/macos names ../../apple-webview for its tests, and the project model
            # cannot be read without every module a listed one names.
            modules+=(native/macos)
            add_webview_module apple-webview
        fi ;;
    # The Windows window's Kotlin/Native layer, for mingwX64. Its C is compiled by MSVC from
    # the same fetched checkout (windows-shared/c) by the build that links it.
    # windows-webview's C (win32_webview.cpp) is compiled the same way, against the WebView2 SDK.
    MINGW*|MSYS*|CYGWIN*)
        modules+=(windows-shared)
        add_webview_module windows-webview ;;
esac

# The fork's project lists every module, and a machine that cannot build one of them lists
# the rest. Written beside the fetched sources, which are this script's own.
cp "$window/project.yaml" "$window/project.yaml.all"
{
    echo "modules:"
    for module in "${modules[@]}"; do echo "  - $module"; done
} > "$window/project.yaml"
trap 'mv "$window/project.yaml.all" "$window/project.yaml"' EXIT

cd "$window"
# common is kept on two platforms wherever the host has a Kotlin/Native compiler, its own
# host's native one beside the JVM (arm64 Linux has none; see below). Its
# sources use annotations such as kotlin.native.HiddenFromObjC, which are optional
# expectations, and those compile only in a fragment shared by more than one platform: on the
# JVM alone the shared sources become JVM sources and the build stops. common names no
# Compose, so its native half needs only the Kotlin/Native toolchain, not a built Compose.
# The common window module lists every platform the fork supports. A host cannot build native
# klibs for other operating systems, and compiling cross-OS native targets triggers native
# distribution commonization which requires those other toolchains. Tailor common's platforms
# to the current host: Darwin builds jvm and macosArm64; Linux builds jvm and linux targets;
# other systems build jvm alone.
case "$(uname -s)" in
    Darwin)
        sed -i.orig 's/^  platforms: \[.*\]$/  platforms: [ jvm, macosArm64 ]/' "$window/common/module.yaml"
        rm -f "$window/common/module.yaml.orig"
        # apple-webview also lists the iOS targets, which common is not built for here.
        if [[ " ${modules[*]} " == *" apple-webview "* ]]; then
            sed -i.orig 's/^  platforms: \[.*\]$/  platforms: [ macosArm64 ]/' "$window/apple-webview/module.yaml"
            rm -f "$window/apple-webview/module.yaml.orig"
        fi
        ;;
    Linux)
        if [[ "$(uname -m)" == "x86_64" && -d "$HOME/.m2/repository/org/thisisthepy/compose/ui/ui-linuxx64" ]]; then
            sed -i.orig 's/^  platforms: \[.*\]$/  platforms: [ jvm, linuxX64, linuxArm64 ]/' "$window/common/module.yaml"
        elif [[ "$(uname -m)" == "x86_64" ]]; then
            sed -i.orig 's/^  platforms: \[.*\]$/  platforms: [ jvm, linuxX64 ]/' "$window/common/module.yaml"
        else
            # Kotlin/Native has no compiler that runs on an arm64 Linux host (JetBrains publishes
            # no kotlin-native-prebuilt-*-linux-aarch64), so common is the JVM alone here, which
            # is all the GraalVM image uses. On the JVM alone common's sources are JVM sources,
            # and the one Objective-C annotation in them, an optional expectation, is refused
            # there; it means nothing on the JVM, so this build's copy goes without it.
            sed -i.orig 's/^  platforms: \[.*\]$/  platforms: [ jvm ]/' "$window/common/module.yaml"
            while IFS= read -r objc_source; do
                cp "$objc_source" "$objc_source.all"
                sed -i -e '/^@file:OptIn(kotlin\.experimental\.ExperimentalObjCRefinement::class)$/d' \
                    -e '/^[[:space:]]*@kotlin\.native\.HiddenFromObjC[[:space:]]*$/d' "$objc_source"
                objc_restore="${objc_restore:-}mv '$objc_source.all' '$objc_source';"
            done < <(grep -rl 'kotlin\.native\.HiddenFromObjC' "$window/common/src" || true)
            trap "${objc_restore:-}"'mv "$window/project.yaml.all" "$window/project.yaml"' EXIT
        fi
        rm -f "$window/common/module.yaml.orig"
        ;;
    MINGW*|MSYS*|CYGWIN*)
        sed -i.orig 's/^  platforms: \[.*\]$/  platforms: [ jvm, mingwX64 ]/' "$window/common/module.yaml"
        rm -f "$window/common/module.yaml.orig"
        ;;
    *)
        sed -i.orig 's/^  platforms: \[.*\]$/  platforms: [ jvm ]/' "$window/common/module.yaml"
        rm -f "$window/common/module.yaml.orig"
        ;;
esac
# scene is built for the JVM, which the GraalVM window modules compile against, and on a Mac that
# also has the fork's Compose for macosArm64 for macosArm64 as well, because native/macos depends
# on it. The Linux and Windows layers do not: native/linux-scene is published by
# publish-native-linux.sh with its own scene, and nothing else asks for scene's native halves.
if [[ " ${modules[*]} " == *" scene "* ]]; then
    scene_platforms=()
    # The JVM half compiles against the fork's desktop Compose, and the macosArm64 half against
    # its macosArm64 Compose: each is built only where that Compose is in the local repository.
    [[ -d "$HOME/.m2/repository/org/thisisthepy/compose/ui/ui-desktop" ]] && scene_platforms+=(jvm)
    [[ " ${modules[*]} " == *" native/macos "* ]] && scene_platforms+=(macosArm64)
    scene_platforms_list="$(IFS=,; echo "${scene_platforms[*]}" | sed 's/,/, /g')"
    # A suffix for -i and the copy removed after, because BSD sed on macOS takes the next
    # argument to -i as one.
    sed -i.orig "s/^  platforms: \\[.*\\]\$/  platforms: [ $scene_platforms_list ]/" "$window/scene/module.yaml"
    rm -f "$window/scene/module.yaml.orig"
fi
# The PATH kotlin.bat runs with on Windows: System32 first, and none of Git's own directories
# but Git\cmd (git itself). Started from Git Bash, kotlin.bat would otherwise unpack its toolchain
# with Git's GNU tar, which takes C:\... for a remote host, and the toolchain's launcher (busybox)
# would find Git's shasum, a Perl script it cannot run, and fail every download's checksum.
windows_tool_path() {
    local git_root entry native kept
    git_root="$(cygpath -w / | tr 'A-Z' 'a-z')"
    git_root="${git_root%\\}"
    kept="$(cygpath -u "${SYSTEMROOT:-C:\\Windows}")/System32"
    local IFS=:
    for entry in $PATH; do
        native="$(cygpath -w "$entry" 2>/dev/null | tr 'A-Z' 'a-z')"
        native="${native%\\}"
        if [[ "$native" == "$git_root" || "$native" == "$git_root"\\* ]] && [[ "$native" != "$git_root\\cmd" ]]; then
            continue
        fi
        kept="$kept:$entry"
    done
    echo "$kept"
}
"$script_dir/prefetch-github-assets.sh" || true
# Through the retry wrapper: this is the first Amper build of a renderer build, and it resolves
# the Kotlin build tools (org.jetbrains.kotlin:kotlin-build-tools-impl) itself, from Maven Central
# and JetBrains' bootstrap repository only. Neither the Gradle mirror init script nor a module's
# repositories reach that resolution, and Central answers a shared runner 429 for minutes: run
# 48726437673 lost both linux-arm64 static renderer jobs to it. The wrapper waits the rate limit
# out and runs the publish again; any other failure fails at once.
retry="$script_dir/retry-resolution.sh"
export DXC_RETRY_LOG="${DXC_RETRY_LOG:-$repo/renderer/build/publish-window-retry.log}"
case "$(uname -s)" in
    # PATH is set for the wrapper alone: the retry script needs Git's tee, grep and sleep.
    MINGW*|MSYS*|CYGWIN*) "$retry" env PATH="$(windows_tool_path)" cmd //c kotlin.bat publish mavenLocal ;;
    *) "$retry" ./kotlin publish mavenLocal ;;
esac

# native/linux is published once for each architecture, under a coordinate of its own
# (native-linux-linuxx64 and native-linux-linuxarm64), the way the patched Compose is. Published as
# one module for both, the toolchain compiles the common metadata first, and that has none of the
# platform-specific dependencies the module names, so each architecture is built alone. It
# compiles against the patched Compose for linuxX64, which only a machine that ran build-compose.sh
# has, and the GraalVM image build has no use for it.
if [[ "$(uname -s)" == "Linux" && "$(uname -m)" == "x86_64" && -d "$window/native/linux" &&
      -d "$HOME/.m2/repository/org/thisisthepy/compose/ui/ui-linuxx64" ]]; then
    linux_module="$window/native/linux/module.yaml"
    cp "$linux_module" "$linux_module.all"
    # linux-webview is published the same way, as linux-webview-linuxx64 and
    # linux-webview-linuxarm64, when the pinned commit has it.
    webview_module="$window/linux-webview/module.yaml"
    linux_modules='  - common\n  - native/linux\n'
    if [[ -f "$webview_module" ]]; then
        cp "$webview_module" "$webview_module.all"
        linux_modules="$linux_modules"'  - linux-webview\n'
        trap 'mv "$linux_module.all" "$linux_module"; mv "$webview_module.all" "$webview_module"; mv "$window/project.yaml.all" "$window/project.yaml"' EXIT
    else
        echo "publish-window: the pinned fork commit has no extended/window/linux-webview; skipping it (a renderer with web content cannot resolve it until the pin includes it)" >&2
        trap 'mv "$linux_module.all" "$linux_module"; mv "$window/project.yaml.all" "$window/project.yaml"' EXIT
    fi
    printf "modules:\n$linux_modules" > "$window/project.yaml"
    for architecture in linuxX64 linuxArm64; do
        other=linuxArm64
        [[ "$architecture" == "linuxArm64" ]] && other=linuxX64
        # One platform, and without the other architecture's dependency block.
        awk -v drop="dependencies@$other:" -v arch="$architecture" '
            /^  platforms:/ { print "  platforms: [ " arch " ]"; next }
            $0 == drop { skipping = 1; next }
            skipping && NF == 0 { skipping = 0 }
            !skipping { print }
        ' "$linux_module.all" > "$linux_module"
        if [[ -f "$webview_module.all" ]]; then
            sed "s/^  platforms: \\[.*\\]\$/  platforms: [ $architecture ]/" "$webview_module.all" > "$webview_module"
        fi
        "$retry" ./kotlin publish mavenLocal
    done
fi
echo "published the window modules from $fork_dir"
