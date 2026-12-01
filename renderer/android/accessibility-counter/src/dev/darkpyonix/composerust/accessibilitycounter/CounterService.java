package dev.darkpyonix.composerust.accessibilitycounter;

import android.accessibilityservice.AccessibilityService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

/**
 * Counts the accessibility events one application sends and logs the counts once a second
 * under the tag compose-rust-a11y, each counted from when the service connected:
 *
 * <pre>compose-rust-a11y: connected=1 millis=&lt;t&gt; events=&lt;E&gt; content_changed=&lt;C&gt; window_changed=&lt;W&gt; saw_window=&lt;0|1&gt;</pre>
 *
 * E is every event from the application, C the window-content changes, W the window and
 * window-state changes, and saw_window whether one of the application's windows has been seen.
 * The application is the package in the system property debug.dxc.a11y.package, set with
 * {@code adb shell setprop} before the service is enabled. The service only counts: it asks
 * nothing of the application and changes nothing about it.
 */
public final class CounterService extends AccessibilityService {
    private static final String TAG = "compose-rust-a11y";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private String target = "";
    private long connectedAt;
    private long events;
    private long contentChanged;
    private long windowChanged;
    private boolean sawWindow;

    private final Runnable report = new Runnable() {
        @Override
        public void run() {
            Log.i(TAG, "connected=1 millis=" + (SystemClock.uptimeMillis() - connectedAt)
                    + " events=" + events
                    + " content_changed=" + contentChanged
                    + " window_changed=" + windowChanged
                    + " saw_window=" + (sawWindow ? 1 : 0)
                    + " package=" + target);
            handler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onServiceConnected() {
        target = systemProperty("debug.dxc.a11y.package");
        connectedAt = SystemClock.uptimeMillis();
        Log.i(TAG, "connected=1 millis=0 events=0 content_changed=0 window_changed=0 saw_window=0 package=" + target);
        handler.postDelayed(report, 1000L);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        CharSequence from = event.getPackageName();
        if (from == null || !target.contentEquals(from)) return;
        events++;
        switch (event.getEventType()) {
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED:
                contentChanged++;
                break;
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:
            case AccessibilityEvent.TYPE_WINDOWS_CHANGED:
                windowChanged++;
                sawWindow = true;
                break;
            default:
                break;
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(report);
        super.onDestroy();
    }

    /** A system property, read through the hidden SystemProperties class; empty when unset. */
    private static String systemProperty(String name) {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Object value = properties.getMethod("get", String.class).invoke(null, name);
            return value == null ? "" : value.toString();
        } catch (ReflectiveOperationException unreadable) {
            Log.e(TAG, "cannot read " + name + ": " + unreadable);
            return "";
        }
    }
}
