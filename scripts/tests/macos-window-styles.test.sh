#!/usr/bin/env bash
# Both macOS title bar styles, opened as real windows and measured.
#
# A window can ask for the plain title bar (no toolbar) or the toolbar one. macOS gives the
# two different corner radii, bar heights and button positions, and every one of those
# numbers is the system's. The renderer reads the bar and the buttons from the window
# instead of keeping a design system constant, because a constant is right for one style on
# one release. AppKit reports no corner radius through a public API, and a private key is
# rejected by Mac App Store review, so the radius comes from the fork's table keyed by style
# and release (MacosCornerRadius.kt), and the fork's corner check measures the corner the
# system draws on screen against it.
#
# The window is the Compose fork's `MacosWindow.kt` (extended/window), read at the pinned
# revision. This script cannot compile it, so its `applyChrome` is checked line for line against
# the window built here in its place. Each style is opened once and has to differ from the other
# the way the system says: frame height, the height below the bar, where the buttons start and
# end, and whether it has a toolbar.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
fork_window="$("$repo_root/scripts/fetch-fork-window.sh")/extended/window" ||
    { echo "FAIL: could not fetch the fork's window modules"; exit 1; }
native_kt="$fork_window/native/macos/src/org/thisisthepy/compose/window/macos/MacosWindow.kt"
chrome_kt="$repo_root/renderer/desktop/src/MacosWindowChrome.kt"
status=0
fail() { echo "FAIL: $1"; status=1; }

for file in "$native_kt" "$chrome_kt"; do
    [[ -f "$file" ]] || { echo "FAIL: $file is missing"; exit 1; }
done

table_kt="$fork_window/common/src/org/thisisthepy/compose/window/MacosCornerRadius.kt"
[[ -f "$table_kt" ]] || fail "the fork has no corner radius table at $table_kt"

# fr19_7_no_private_api_in_the_window_code
# A private selector or key (`_cornerRadius` and the like) is rejected by Mac App Store
# review and can break in any update.
calls='valueForKey(Path)?|setValue[^"]*forKey(Path)?|performSelector[A-Za-z]*|respondsToSelector|NSSelectorFromString|sel_registerName|sel_getUid'
private="(($calls)[[:space:]]*[:(][^\"]{0,80}@?\"_)|(@selector\\([[:space:]]*_)|_cornerRadius"
hits="$(grep -rEn "$private" "$fork_window" "$repo_root/renderer/desktop/src" "$repo_root/renderer/macos/src" \
    --include='*.kt' --include='*.m' --include='*.c' --include='*.h' --include='*.java' \
    --exclude-dir=build --exclude-dir=scripts || true)"
[[ -z "$hits" ]] || fail "fr19_7 the window code names a private selector or key:
$hits"

for rules in "$repo_root/renderer/desktop/src/renderer/ComponentRules.kt" \
    "$repo_root/renderer/desktop/src/renderer/DesignSystem.kt"; do
    if grep -q 'windowCornerRadius\|platformButtonInset' "$rules"; then
        fail "$(basename "$rules") still carries a window radius or button inset of its own"
    fi
done

# What the stand-in below does to a window must be what MacosWindow.kt's applyChrome does.
apply_body="$(awk '/^internal fun applyChrome\(/{on=1} on{print} on && /^}/{exit}' "$native_kt")"
for line in \
    'window.titlebarAppearsTransparent = chrome.titlebarAppearsTransparent' \
    'window.titleVisibility = if (chrome.titleHidden) NSWindowTitleHidden else NSWindowTitleVisible' \
    'toolbar.showsBaselineSeparator = false' \
    'window.toolbar = toolbar' \
    'NSWindowToolbarStyleUnified' \
    'window.toolbar = null'; do
    grep -qF "$line" <<< "$apply_body" ||
        fail "MacosWindow.kt's applyChrome no longer does '$line', so the stand-in here is stale"
done
[[ "$(grep -c 'window\.' <<< "$apply_body")" -eq 5 ]] ||
    fail "MacosWindow.kt's applyChrome sets something the stand-in here does not"

if [[ "$(uname -s)" != Darwin ]]; then
    [[ $status -eq 0 ]] && echo "skipped the windows: AppKit is only available on macOS"
    exit $status
fi

mkdir -p "$repo_root/.scratch"
work="$(mktemp -d "$repo_root/.scratch/macos-window-styles.XXXXXX")"
trap 'rm -rf "$work"' EXIT

cat > "$work/styles.m" <<'EOF'
#import <AppKit/AppKit.h>
#include <stdio.h>

// What is measured: the frame, the height below the bar, the buttons' ends, and whether
// the window has a toolbar, which with the release picks the corner radius from the table.
struct geometry { float frame, layout, close, zoom, toolbar; };

// Gives the window server and the run loop a turn, as the renderer's own loop does.
static void pump(double seconds) {
    NSDate *until = [NSDate dateWithTimeIntervalSinceNow:seconds];
    NSEvent *event;
    while ((event = [NSApp nextEventMatchingMask:NSEventMaskAny
                                       untilDate:until
                                          inMode:NSDefaultRunLoopMode
                                         dequeue:YES])) {
        [NSApp sendEvent:event];
    }
}

// The window: its style mask, then MacosWindow.kt's applyChrome.
static struct geometry open_window(int toolbar) {
    NSWindow *window = [[NSWindow alloc]
        initWithContentRect:NSMakeRect(0, 0, 480, 640)
                  styleMask:NSWindowStyleMaskTitled | NSWindowStyleMaskMiniaturizable |
                            NSWindowStyleMaskClosable | NSWindowStyleMaskResizable |
                            NSWindowStyleMaskFullSizeContentView
                    backing:NSBackingStoreBuffered
                      defer:NO];
    window.releasedWhenClosed = NO;
    window.titlebarAppearsTransparent = YES;
    window.titleVisibility = NSWindowTitleHidden;
    if (toolbar) {
        NSToolbar *bar = [[NSToolbar alloc] initWithIdentifier:@"compose-rust"];
        bar.showsBaselineSeparator = NO;
        window.toolbar = bar;
        window.toolbarStyle = NSWindowToolbarStyleUnified;
    } else {
        window.toolbar = nil;
    }
    [window orderFront:nil];
    pump(0.1);
    NSButton *close = [window standardWindowButton:NSWindowCloseButton];
    NSButton *zoom = [window standardWindowButton:NSWindowZoomButton];
    struct geometry g = {
        (float)window.frame.size.height,
        (float)window.contentLayoutRect.size.height,
        close ? (float)close.frame.origin.x : -1,
        zoom ? (float)NSMaxX(zoom.frame) : -1,
        window.toolbar != nil ? 1 : 0,
    };
    [window close];
    return g;
}

int main(void) {
    @autoreleasepool {
        [NSApplication sharedApplication];
        const char *names[] = {"simple", "toolbar"};
        for (int toolbar = 0; toolbar < 2; toolbar++) {
            struct geometry g = open_window(toolbar);
            printf("%s %.1f %.1f %.1f %.1f %.1f\n",
                   names[toolbar], g.frame, g.layout, g.close, g.zoom, g.toolbar);
        }
        printf("os %ld\n", (long)NSProcessInfo.processInfo.operatingSystemVersion.majorVersion);
        return 0;
    }
}
EOF

cc -Wno-deprecated-declarations -fobjc-arc -fblocks \
    "$work/styles.m" -framework AppKit -o "$work/styles" ||
    { echo "FAIL: the probe did not compile"; exit 1; }

run_status=0
output="$("$work/styles")" || run_status=$?
echo "$output"
[[ $run_status -eq 0 ]] || { echo "FAIL: the probe exited $run_status"; exit 1; }

read -r _ s_frame s_layout s_close s_zoom s_toolbar <<< "$(grep '^simple ' <<< "$output")"
read -r _ t_frame t_layout t_close t_zoom t_toolbar <<< "$(grep '^toolbar ' <<< "$output")"
os="$(sed -n 's/^os //p' <<< "$output")"

# fr19_7_the_buttons_are_on_the_window_in_both_styles
awk -v sc="$s_close" -v sz="$s_zoom" -v tc="$t_close" -v tz="$t_zoom" \
    'BEGIN { exit !(sc > 0 && sz > sc && tc > 0 && tz > tc) }' ||
    fail "fr19_7 a style opens without its buttons ($s_close to $s_zoom, $t_close to $t_zoom)"

# fr19_7_the_content_top_follows_the_style
awk -v t="$t_frame" -v tl="$t_layout" -v s="$s_frame" -v sl="$s_layout" \
    'BEGIN { exit !((t - tl) > (s - sl) && (s - sl) > 0) }' ||
    fail "fr19_7 the toolbar bar is not taller than the plain one ($t_frame-$t_layout against $s_frame-$s_layout)"

# fr19_7_the_style_picks_the_toolbar_the_table_is_keyed_by
[[ "$s_toolbar" == 0.0 && "$t_toolbar" == 1.0 ]] ||
    fail "fr19_7 the simple window has a toolbar or the toolbar window has none ($s_toolbar, $t_toolbar)"

# fr19_7_the_radius_comes_from_the_table_for_the_style_and_release
row="$(sed -n 's/^ *MacosCornerRadiusRow(fromMajor = \([0-9]*\), simple = \([0-9.]*\), toolbar = \([0-9.]*\)),$/\1 \2 \3/p' "$table_kt" |
    awk -v os="${os:-0}" '$1 <= os { r = $0 } END { print r }')"
if [[ -z "$row" ]]; then
    fail "fr19_7 the corner radius table has no row for macOS ${os:-unknown}"
else
    read -r _ want_simple want_toolbar <<< "$row"
    echo "corner radius from the table for macOS $os: simple $want_simple, toolbar $want_toolbar"
    # macOS 26 is the release that rounds a toolbar window more and sets its buttons further in.
    if [[ "${os:-0}" -ge 26 ]]; then
        awk -v s="$want_simple" -v t="$want_toolbar" 'BEGIN { exit !(t > s) }' ||
            fail "fr19_7 on macOS $os the table does not round the toolbar window more than the plain one"
    fi
fi

# fr19_7_the_table_matches_the_corner_the_system_draws
corner_output="$("$fork_window/scripts/check-macos-corner-radius.sh" 2>&1)" ||
    fail "fr19_7 the corner the system draws differs from the table:
$corner_output"
echo "$corner_output"

if [[ "${os:-0}" -ge 26 ]]; then
    awk -v s="$s_close" -v t="$t_close" 'BEGIN { exit !(t > s) }' ||
        fail "fr19_7 on macOS $os the toolbar window's buttons are not further in"
fi

[[ $status -eq 0 ]] && echo "both title bar styles open the window the system describes: ok"
exit $status
