/*
 * file-drag: drags files onto another application's window with real mouse input, on macOS.
 *
 * It opens a small window of its own, presses the mouse on it, begins a dragging session that
 * carries the files as file URLs, moves the pointer over the other window and lets go, as a
 * drag out of Finder does. AppKit then calls the other window's drop target in its own process.
 *
 * Usage: file-drag <process id> <x> <y> drop|leave <path>...
 * x and y are points from the top left of the other window's frame. `drop` lets go there.
 * `leave` comes back and lets go over the window the drag started from, which takes nothing.
 *
 * Exit status: 0 the drag ended as asked (dropped and taken, or left and not taken), 1 the
 * window did not take the files or took them after a leave, 2 the drag could not be made.
 * Built and used by check-file-drop.sh: cc -fobjc-arc file-drag.m -framework AppKit
 */
#import <AppKit/AppKit.h>

static CGPoint home, over;
static BOOL leaving;
static NSArray<NSURL *> *files;
static volatile BOOL dragging;

static void mouse(CGEventType type, CGPoint at) {
    CGEventRef event = CGEventCreateMouseEvent(NULL, type, at, kCGMouseButtonLeft);
    CGEventPost(kCGHIDEventTap, event);
    CFRelease(event);
}

static void quit(int code, NSString *why) {
    printf("file-drag: %s\n", why.UTF8String);
    fflush(stdout);
    // Whatever happened, the button is not left held.
    if (CGEventSourceButtonState(kCGEventSourceStateCombinedSessionState, kCGMouseButtonLeft)) {
        mouse(kCGEventLeftMouseUp, home);
        usleep(100000);
    }
    exit(code);
}

static void glide(CGPoint from, CGPoint to) {
    for (int step = 1; step <= 20; step++) {
        mouse(kCGEventLeftMouseDragged, CGPointMake(from.x + (to.x - from.x) * step / 20,
                                                    from.y + (to.y - from.y) * step / 20));
        usleep(15000);
    }
}

@interface SourceView : NSView <NSDraggingSource>
@end

@implementation SourceView
- (BOOL)acceptsFirstMouse:(NSEvent *)event { return YES; }

- (void)mouseDown:(NSEvent *)event {
    NSMutableArray<NSDraggingItem *> *items = [NSMutableArray array];
    for (NSURL *file in files) {
        NSDraggingItem *item = [[NSDraggingItem alloc] initWithPasteboardWriter:file];
        [item setDraggingFrame:self.bounds contents:[NSImage imageNamed:NSImageNameMultipleDocuments]];
        [items addObject:item];
    }
    [self beginDraggingSessionWithItems:items event:event source:self];
}

- (NSDragOperation)draggingSession:(NSDraggingSession *)session
    sourceOperationMaskForDraggingContext:(NSDraggingContext)context {
    return NSDragOperationCopy;
}

- (void)draggingSession:(NSDraggingSession *)session willBeginAtPoint:(NSPoint)point {
    session.animatesToStartingPositionsOnCancelOrFail = NO;
    dragging = YES;
}

- (void)draggingSession:(NSDraggingSession *)session
           endedAtPoint:(NSPoint)point
              operation:(NSDragOperation)operation {
    BOOL taken = operation != NSDragOperationNone;
    if (taken == !leaving) quit(0, leaving ? @"left" : @"dropped");
    quit(1, leaving ? @"taken after leaving" : @"not taken");
}
@end

/** The frame of the front ordinary window of [pid], from the top left of the main screen. */
static BOOL frame_of(pid_t pid, CGRect *frame) {
    NSArray *windows = CFBridgingRelease(CGWindowListCopyWindowInfo(
        kCGWindowListOptionOnScreenOnly | kCGWindowListExcludeDesktopElements, kCGNullWindowID));
    for (NSDictionary *window in windows) {
        if ([window[(id)kCGWindowOwnerPID] intValue] != pid) continue;
        if ([window[(id)kCGWindowLayer] intValue] != 0) continue;
        return CGRectMakeWithDictionaryRepresentation((CFDictionaryRef)window[(id)kCGWindowBounds], frame);
    }
    return NO;
}

int main(int argc, const char **argv) {
    @autoreleasepool {
        if (argc < 6) {
            fprintf(stderr, "usage: file-drag <process id> <x> <y> drop|leave <path>...\n");
            return 2;
        }
        leaving = strcmp(argv[4], "leave") == 0;
        NSMutableArray<NSURL *> *urls = [NSMutableArray array];
        for (int i = 5; i < argc; i++) [urls addObject:[NSURL fileURLWithPath:@(argv[i])]];
        files = urls;
        // Posting into the mouse's own stream is a privacy permission granted to whatever
        // launched this. Without it nothing would move.
        if (!CGPreflightPostEventAccess()) quit(2, @"this process is not allowed to post mouse events");
        CGRect frame;
        if (!frame_of(atoi(argv[1]), &frame)) quit(2, @"the process has no window on the screen");
        over = CGPointMake(frame.origin.x + atof(argv[2]), frame.origin.y + atof(argv[3]));
        if (!CGRectContainsPoint(frame, over)) quit(2, @"the point is not in the window");

        [NSApplication sharedApplication];
        [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
        // In the lower left corner of what the Dock leaves, and above the other window should
        // the two overlap.
        NSRect room = NSScreen.screens.firstObject.visibleFrame;
        NSWindow *window = [[NSWindow alloc]
            initWithContentRect:NSMakeRect(NSMinX(room) + 20, NSMinY(room) + 20, 80, 80)
                      styleMask:NSWindowStyleMaskBorderless
                        backing:NSBackingStoreBuffered
                          defer:NO];
        window.level = NSFloatingWindowLevel;
        window.contentView = [[SourceView alloc] initWithFrame:NSMakeRect(0, 0, 80, 80)];
        window.backgroundColor = NSColor.systemOrangeColor;
        CGFloat height = CGDisplayBounds(CGMainDisplayID()).size.height;
        home = CGPointMake(NSMidX(window.frame), height - NSMidY(window.frame));
        CGRect mine = CGRectMake(home.x - 40, home.y - 40, 80, 80);
        if (CGRectContainsPoint(mine, over)) quit(2, @"the drag's own window covers the point");

        dispatch_async(dispatch_get_main_queue(), ^{
            [window orderFrontRegardless];
            [NSApp activateIgnoringOtherApps:YES];
            // The hand on the mouse, on a thread of its own: the drag needs the main one.
            dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
                usleep(700000);
                mouse(kCGEventMouseMoved, home);
                usleep(100000);
                mouse(kCGEventLeftMouseDown, home);
                for (int waited = 0; !dragging && waited < 100; waited++) {
                    usleep(50000);
                    // The session begins with the first move after the press.
                    mouse(kCGEventLeftMouseDragged, CGPointMake(home.x + waited % 5, home.y));
                }
                if (!dragging) quit(2, @"the press did not start a drag");
                glide(home, over);
                usleep(300000);
                if (leaving) {
                    glide(over, home);
                    usleep(300000);
                }
                mouse(kCGEventLeftMouseUp, leaving ? home : over);
                sleep(10);
                quit(2, @"the drag did not end within 10 s of letting go");
            });
        });
        [NSApp run];
    }
    return 2;
}
