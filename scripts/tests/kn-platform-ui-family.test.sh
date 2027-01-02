#!/usr/bin/env bash
# The Kotlin/Native renderers set interface text in the platform's own face, found the way the
# desktop image finds it, and the macOS one is held to CoreText's widths in CI.
#
# Checks, without a renderer, a toolchain or a display:
#   - every Kotlin/Native renderer (macOS, iOS, Linux, Windows) compiles the one file that finds
#     the face, through a link, and installs it before its Host starts;
#   - the macOS renderer's tests compile the shared system-ui width tests, through links;
#   - .github/scripts/text-width-check.sh passes widths within a pixel of Chromium's, and fails
#     widths that are not, rows that are missing and a file that is not there;
#   - the macOS job of the Kotlin/Native workflow asks its test run for the widths and the
#     pictures, checks them and keeps them.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
check="$repo_root/.github/scripts/text-width-check.sh"
workflow="$repo_root/.github/workflows/test-kn-desktop-renderer.yml"
scratch="$repo_root/.scratch/kn-platform-ui-family-test"
rm -rf -- "${scratch:?}"
mkdir -p "$scratch"
trap 'rm -rf -- "${scratch:?}"' EXIT

tests_run=0
tests_failed=0

failed() {
    tests_failed=$((tests_failed + 1))
    printf 'FAIL %s: %s\n' "$1" "$2" >&2
}

passed() { printf 'ok   %s\n' "$1"; }

# links_to <link> <target>: whether <link> is a symlink that resolves to <target>.
links_to() {
    local link="$1" target="$2"
    [[ -L "$link" ]] || return 1
    [[ "$(cd "$(dirname "$link")" && cd "$(dirname "$(readlink "$link")")" && pwd)/$(basename "$(readlink "$link")")" == "$target" ]]
}

# Every renderer links the one file rather than holding its own copy.
tests_run=$((tests_run + 1))
shared="$repo_root/renderer/desktop/src/renderer/PlatformTypeface.kt"
missing=""
for platform in macos ios linux windows; do
    links_to "$repo_root/renderer/$platform/src/shared/PlatformTypeface.kt" "$shared" || missing+=" $platform"
done
if [[ -n "$missing" ]]; then
    failed fr13_2_kn_renderers_link_the_platform_typeface "not linked to $shared by:$missing"
else
    passed fr13_2_kn_renderers_link_the_platform_typeface
fi

# And each installs the face where it starts, before its Host.
tests_run=$((tests_run + 1))
said=""
for source in renderer/macos/src/MacosRenderer.kt renderer/ios/src/IosRenderer.kt \
    renderer/linux/src/LinuxRenderer.kt renderer/windows/src/WindowsRenderer.kt; do
    file="$repo_root/$source"
    install="$(grep -n 'installPlatformUiFamily()' "$file" | head -1 | cut -d: -f1)"
    host="$(grep -n 'ComposeRustHost(' "$file" | grep -v 'fun \|: ComposeRustHost' | head -1 | cut -d: -f1)"
    if [[ -z "$install" ]]; then
        said+=$'\n'"  $source does not call installPlatformUiFamily()"
    elif [[ -n "$host" && "$install" -gt "$host" ]]; then
        said+=$'\n'"  $source installs the face on line $install, after the Host is made on line $host"
    fi
done
if [[ -n "$said" ]]; then
    failed fr13_2_kn_renderers_install_the_platform_face_before_the_host "$said"
else
    passed fr13_2_kn_renderers_install_the_platform_face_before_the_host
fi

# The shared code no longer says Kotlin/Native has no way to find the face.
tests_run=$((tests_run + 1))
if grep -q "neither of which a browser or a Kotlin/Native target has" "$shared"; then
    failed fr13_2_platform_typeface_does_not_exclude_kotlin_native "$shared still says Kotlin/Native cannot find the face"
else
    passed fr13_2_platform_typeface_does_not_exclude_kotlin_native
fi

# The macOS renderer's tests compile the shared width tests and what they need.
tests_run=$((tests_run + 1))
missing=""
for pair in \
    "SystemUiTextTest.kt:renderer/desktop/test/SystemUiTextTest.kt" \
    "TextScene.kt:renderer/desktop/test/TextScene.kt" \
    "MeasureRequests.kt:renderer/desktop/test/MeasureRequests.kt" \
    "FakeHostConnection.kt:renderer/desktop/src/renderer/FakeHostConnection.kt"; do
    links_to "$repo_root/renderer/macos/test/${pair%%:*}" "$repo_root/${pair#*:}" || missing+=" ${pair%%:*}"
done
[[ -f "$repo_root/renderer/macos/test/TextCapture.kt" ]] || missing+=" TextCapture.kt (the renderer's own)"
if [[ -n "$missing" ]]; then
    failed fr40_macos_kn_tests_link_the_system_ui_width_tests "missing from renderer/macos/test:$missing"
else
    passed fr40_macos_kn_tests_link_the_system_ui_width_tests
fi

# The shared test names the widths the check holds the renderer to, so the two cannot drift.
tests_run=$((tests_run + 1))
test_source="$repo_root/renderer/desktop/test/SystemUiTextTest.kt"
drift=""
for width in 234.11 270.12 388.66; do
    grep -q "$width" "$test_source" || drift+=" $width not in SystemUiTextTest.kt"
    grep -q "$width" "$check" || drift+=" $width not in text-width-check.sh"
done
if [[ -n "$drift" ]]; then
    failed fr40_width_check_and_test_name_the_same_references "$drift"
else
    passed fr40_width_check_and_test_name_the_same_references
fi

header=$'state\tline\tsize\tweight\titalic\tmeasured\tdrawn'

# write_widths <name> <after 11px> <after 13px> <after 20px>: a widths file like the test's.
write_widths() {
    local dir="$scratch/$1"
    mkdir -p "$dir"
    {
        echo "$header"
        printf 'before\tregular\t11.0\t400\tfalse\t236.4\t236.4\n'
        printf 'before\tregular\t13.0\t400\tfalse\t275.6\t275.6\n'
        printf 'before\tregular\t20.0\t400\tfalse\t420.6\t420.6\n'
        [[ "$2" == - ]] || printf 'after\tregular\t11.0\t400\tfalse\t%s\t%s\n' "$2" "$2"
        [[ "$3" == - ]] || printf 'after\tregular\t13.0\t400\tfalse\t%s\t%s\n' "$3" "$3"
        [[ "$4" == - ]] || printf 'after\tregular\t20.0\t400\tfalse\t%s\t%s\n' "$4" "$4"
        printf 'after\tregular\t32.0\t400\tfalse\t600.1\t600.1\n'
        printf 'after\tbold\t20.0\t700\tfalse\t410.2\t410.2\n'
        printf 'after\titalic\t20.0\t400\ttrue\t385.0\t385.0\n'
    } > "$dir/system-ui-widths.tsv"
    printf 'png' > "$dir/system-ui-before.png"
    printf 'png' > "$dir/system-ui-after.png"
    echo "$dir"
}

# expect <name> <pass|fail> <directory> [text the output must contain]
expect() {
    local name="$1" want="$2" dir="$3" names="${4:-}" out got
    tests_run=$((tests_run + 1))
    if [[ ! -x "$check" ]]; then
        failed "$name" "$check is missing or not executable"
        return
    fi
    out="$("$check" "$dir" 2>&1)" && got=pass || got=fail
    if [[ "$got" != "$want" ]]; then
        failed "$name" "expected $want, got $got:"$'\n'"$out"
    elif [[ -n "$names" ]] && ! grep -qF -- "$names" <<<"$out"; then
        failed "$name" "the output does not say '$names':"$'\n'"$out"
    else
        passed "$name"
    fi
}

expect fr40_width_check_passes_widths_within_a_pixel_of_chromium pass \
    "$(write_widths good 234.5 269.4 388.1)" "| after | italic | 20.0 | 400 | true |"
expect fr40_width_check_says_what_moved pass \
    "$(write_widths moved 234.11 270.12 388.66)" "420.60 px before"
expect fr40_width_check_fails_a_width_off_by_more_than_a_pixel fail \
    "$(write_widths wide 234.11 270.12 420.6)" "FAIL regular pangram at 20px"
expect fr40_width_check_fails_a_missing_size fail \
    "$(write_widths short 234.11 - 388.66)" "at 13px: no row"
empty="$scratch/empty"
mkdir -p "$empty"
expect fr40_width_check_fails_when_the_test_wrote_nothing fail "$empty" "COMPOSE_RUST_TEXT_CAPTURE"
nopng="$(write_widths nopng 234.11 270.12 388.66)"
rm -f -- "${nopng:?}/system-ui-after.png"
expect fr40_width_check_fails_without_the_pictures fail "$nopng" "system-ui-after.png was not written"

# The workflow's macOS job asks for the capture, checks it with the named function's script,
# and keeps it whatever the outcome.
tests_run=$((tests_run + 1))
said=""
grep -q 'COMPOSE_RUST_TEXT_CAPTURE:' "$workflow" || said+=$'\n'"  the test run is not given COMPOSE_RUST_TEXT_CAPTURE"
grep -q '\.github/scripts/text-width-check\.sh' "$workflow" || said+=$'\n'"  nothing runs .github/scripts/text-width-check.sh"
grep -q 'name: system-ui-text-macos-kn' "$workflow" || said+=$'\n'"  the capture is not uploaded as system-ui-text-macos-kn"
grep -q '^check_system_ui_widths()' "$check" || said+=$'\n'"  text-width-check.sh has no check_system_ui_widths function"
if [[ -n "$said" ]]; then
    failed fr40_macos_kn_job_checks_and_keeps_the_text_capture "$said"
else
    passed fr40_macos_kn_job_checks_and_keeps_the_text_capture
fi

echo "$tests_run run, $tests_failed failed"
[[ $tests_failed -eq 0 ]]
