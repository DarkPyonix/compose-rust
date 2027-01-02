package dev.darkpyonix.composerust.windowstest

import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

private const val APP = "dev.darkpyonix.composerust.samples.ownerchecks"
private const val ACTIVITY = "$APP/dev.dioxus.main.MainActivity"
private const val WAIT_MILLIS = 15_000L

// Where run-windows-test.sh fetches the pictures of a failure from.
private const val PICTURES = "/data/local/tmp/windows-test"

// What the windows check says (samples/owner-checks/src/windows_check.rs).
private const val OPEN_SECOND = "Open a second window"
private const val SECOND_WINDOW = "Second window"
private const val SECOND_TITLE = "Owner checks: second window"
private const val PRESS = "Count a press in every window"
private const val NO_EVENT = "Last window event: none yet"
private const val TAB_A = "Tab A"

private const val PRESSES = "Presses in every window: "
private const val SECONDS = "Seconds counted in this window: "
private fun presses(count: Int) = "$PRESSES$count"

/**
 * The owner-checks sample's windows check, driven from outside its process.
 *
 * run-windows-test.sh installs both applications and says on which emulator each case runs. A case
 * whose emulator is the wrong one fails and says so; none is skipped.
 */
@RunWith(AndroidJUnit4::class)
class WindowsDeviceTest {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Before
    fun startTheApplication() {
        // Every window counts seconds, so the screen is never idle for long. Each step waits
        // for what it needs instead.
        Configurator.getInstance().setWaitForIdleTimeout(0)
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
        device.executeShellCommand("am force-stop $APP")
        val dialogs = systemDialogs()
        if (dialogs.isNotEmpty()) fail("The application was not started yet.", "a system dialog covers the screen: $dialogs")
        start()
        named(OPEN_SECOND)
        assertEquals("one window at the start", 1, windowTasks().size)
        shown(NO_EVENT)
    }

    @After
    fun leaveTheDeviceAsItWas() {
        device.executeShellCommand("am force-stop $APP")
        device.executeShellCommand("cmd uimode night no")
        device.setOrientationNatural()
        device.unfreezeRotation()
    }

    @Test
    fun fr53_android_second_window_is_a_second_activity() {
        val first = windowTasks().single()
        openSecond()
        val tasks = windowTasks()
        assertEquals("two Activities, each in a task of its own: $tasks", 2, tasks.toSet().size)
        assertTrue("the first window keeps its task", first in tasks)
        assertEquals("one process", 1, processes().size)

        // Pressed in the second Activity, shown by the first one.
        pressInSecond()
        shown(presses(1))
        if (device.findObject(By.text(OPEN_SECOND)) == null && device.findObject(By.desc(OPEN_SECOND)) == null) {
            device.pressBack()
        }
        val pressed = SystemClock.uptimeMillis()
        val seen = mutableListOf<String>()
        eventually({ "the first Activity does not show the press made in the second\n${seen.joinToString("\n")}" }) {
            val first = named(OPEN_SECOND)
            // Found by how the line starts and then read, not searched for with its number: a search
            // goes by the copy of the tree UiAutomator keeps, which can still hold the old number,
            // and reading a node's text fetches it again.
            val shows = textBeside(first, PRESSES) == presses(1)
            // The window's own seconds say whether it draws, and the lines on the whole screen
            // whether the press is there and only the way to it from the button is not.
            seen += "${SystemClock.uptimeMillis() - pressed} ms: found=$shows, " +
                "beside the button: ${textBeside(first, SECONDS)}, ${textBeside(first, PRESSES)}, " +
                "on the screen: ${textsOnTheScreen(PRESSES)}"
            shows
        }
    }

    @Test
    fun fr53_android_recreation_keeps_the_window() {
        openSecond()
        pressInSecond()
        shown(presses(1))
        val tasks = windowTasks().toSet()
        val process = processes()
        val before = activityInstances()
        assertEquals("both Activities are described: $before", 2, before.size)

        // The generated Activity handles a rotation itself, so the rotation is followed by a
        // change of configuration that it does not handle and is recreated for.
        device.setOrientationLeft()
        shown(SECOND_WINDOW)
        device.executeShellCommand("cmd uimode night yes")
        eventually({ "no Activity was recreated: $before" }) { (activityInstances() - before).isNotEmpty() }

        shown(SECOND_WINDOW)
        shown(presses(1))
        shown(NO_EVENT)
        assertEquals("the same process", process, processes())
        assertEquals("the same two tasks", tasks, windowTasks().toSet())
        // The recreated Activity is still the window: its own Back closes it.
        focusSecond()
        device.pressBack()
        shown("Last window event: WindowCloseRequested second")
    }

    @Test
    fun fr53_android_back_and_remove_close_the_activity() {
        val first = windowTasks().single()
        openSecond()
        val second = windowTasks().single { it != first }
        focusSecond()
        device.pressBack()
        // The application hears the request, and removes the node in answer.
        shown("Last window event: WindowCloseRequested second")
        eventually({ "the second Activity did not end: ${windowTasks()}" }) { windowTasks() == listOf(first) }
        eventually({ "task $second is still in the recent tasks" }) { second !in recentTasks() }
        assertTrue("the first task stays", first in recentTasks())
        assertEquals(null, device.findObject(By.text(SECOND_WINDOW)))
    }

    @Test
    fun fr53_restored_window_is_matched_by_restore_key() {
        val first = windowTasks().single()
        openSecond()
        val second = windowTasks().single { it != first }
        pressInSecond()
        shown(presses(1))
        val process = processes().single()

        // The system takes the process of an application in the background and keeps its tasks.
        // `am kill` does the same, and does nothing until the application is in the background.
        device.pressHome()
        eventually({ "the process is still running" }) {
            device.executeShellCommand("am kill $APP")
            processes().isEmpty()
        }
        assertTrue("task $second is not in the recent tasks", second in recentTasks())

        openFromRecents(SECOND_TITLE)
        shown(SECOND_WINDOW)
        // The new process knows nothing of the window but its key, and is asked by that.
        shown("Last window event: WindowRequested \"second\"")
        shown(presses(0))
        assertTrue("a new process draws it", processes().single() != process)
        assertTrue("the window is in the task it had: ${windowTasks()}", second in windowTasks())
        // The revived Activity is the window: its own Back closes it.
        focusSecond()
        device.pressBack()
        eventually({ "the revived Activity did not end: ${windowTasks()}" }) { second !in windowTasks() }
    }

    @Test
    fun fr53_android_drag_to_split_requests_a_window() {
        assertTrue(
            "a tear-off drag needs Android 15 (API 35); this is API ${Build.VERSION.SDK_INT}",
            Build.VERSION.SDK_INT >= 35,
        )
        val tab = named(TAB_A)
        // UiObject2 holds for the long press before it moves.
        tab.drag(Point(device.displayWidth - 4, device.displayHeight / 2), 1200)
        shown("Last window event: WindowRequested \"tab:a\"")
        eventually({ "the tab has no window of its own: ${windowTasks()}" }) { windowTasks().toSet().size == 2 }
        // The window the application answered with, under the tab's key.
        eventually({ "the tab's window does not draw" }) {
            device.findObject(By.textStartsWith("This tab was pulled out of the first window.")) != null
        }
    }

    @Test
    fun fr53_android_launch_bounds_follow_position_and_size() {
        assertEquals(
            "free-form windows are off on this emulator",
            "1",
            device.executeShellCommand("settings get global enable_freeform_support").trim(),
        )
        // The setting alone places nothing. Android gives a new window the place it asks for where
        // the window that opens it is free-form itself, as on a desktop; from a full-screen window
        // the new one is full-screen too.
        device.executeShellCommand("am force-stop $APP")
        start(freeForm = true)
        named(OPEN_SECOND)
        val opener = taskBounds().values.single()
        assertTrue(
            "the first window is not free-form: $opener",
            opener.width() < device.displayWidth || opener.height() < device.displayHeight,
        )
        openSecond()
        val density = InstrumentationRegistry.getInstrumentation().context.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).roundToInt()
        // The position and the size the windows check gives its second window, in dp.
        val wanted = Rect(px(120), px(90), px(120 + 520), px(90 + 440))
        var got: Rect? = null
        eventually({ "the second window opened at $got, not at $wanted" }) {
            got = taskBounds().values.firstOrNull { near(it, wanted) } ?: taskBounds().values.lastOrNull()
            got?.let { near(it, wanted) } == true
        }
    }

    // ---- the application on the screen -----------------------------------------------------

    /** Starts the application, in a free-form window (the system's windowing mode 5) if [freeForm]. */
    private fun start(freeForm: Boolean = false) {
        val mode = if (freeForm) "--windowingMode 5 " else ""
        device.executeShellCommand(
            "am start -W $mode-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $ACTIVITY",
        )
    }

    private fun openSecond() {
        named(OPEN_SECOND).click()
        shown(SECOND_WINDOW)
        eventually({ "no second Activity: ${windowTasks()}" }) { windowTasks().size == 2 }
    }

    /** Opens the recent tasks and picks the one titled [title], as a user does. */
    private fun openFromRecents(title: String) {
        device.pressRecentApps()
        var card: UiObject2? = null
        eventually({ "no recent task is titled \"$title\"" }) {
            card = device.findObject(By.descContains(title)) ?: device.findObject(By.text(title))
            card != null
        }
        card!!.click()
    }

    private fun focusSecond() = shown(SECOND_WINDOW).click()

    /** Presses the shared button of the second window, whichever window lies beside it. */
    private fun pressInSecond() {
        val title = shown(SECOND_WINDOW)
        val button = besides(title, By.desc(PRESS)) ?: besides(title, By.text(PRESS))
        assertNotNull("the second window has no \"$PRESS\"", button)
        button!!.click()
    }

    /** The match of [selector] in the same window as [node]: under its nearest common parent. */
    private fun besides(node: UiObject2, selector: BySelector): UiObject2? {
        var parent: UiObject2? = node
        while (parent != null) {
            parent.findObject(selector)?.let { return it }
            parent = parent.parent
        }
        return null
    }

    private fun textBeside(node: UiObject2, start: String): String? =
        try {
            besides(node, By.textStartsWith(start))?.text
        } catch (_: StaleObjectException) {
            "drawn again while it was read"
        }

    private fun textsOnTheScreen(start: String): List<String?> =
        device.findObjects(By.textStartsWith(start)).map { node ->
            try {
                node.text
            } catch (_: StaleObjectException) {
                "drawn again while it was read"
            }
        }

    /** The node with [text] on it, waited for. */
    private fun shown(text: String): UiObject2 {
        var found: UiObject2? = null
        eventually({ "\"$text\" is not on the screen" }) {
            found = device.findObject(By.text(text))
            found != null
        }
        return found!!
    }

    /** The control named [name], by its accessible name or by its text, waited for. */
    private fun named(name: String): UiObject2 {
        var found: UiObject2? = null
        eventually({ "no control named \"$name\"" }) {
            found = device.findObject(By.desc(name)) ?: device.findObject(By.text(name))
            found != null
        }
        return found!!
    }

    private fun eventually(message: () -> String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + WAIT_MILLIS
        while (SystemClock.uptimeMillis() < end) {
            if (condition()) return
            SystemClock.sleep(200)
        }
        val covered = systemDialogs()
        val then = whatIsShown()
        // Every window counts its own seconds, so one whose count stands still is not drawing.
        SystemClock.sleep(2_500)
        val rest = "${message()}\n$then\n2.5 s later:\n${whatIsShown()}"
        fail(rest, if (covered.isEmpty()) null else "a system dialog covers the application: $covered")
    }

    /** Fails with a picture of the screen kept, and with [cause] first where it is known. */
    private fun fail(what: String, cause: String?): Nothing {
        device.executeShellCommand("mkdir -p $PICTURES")
        device.executeShellCommand("screencap -p $PICTURES/${SystemClock.uptimeMillis()}.png")
        throw AssertionError("${if (cause == null) "" else "$cause\n"}$what\n${windowsOnTheScreen()}")
    }

    /**
     * The system's dialogs that say a program does not respond or has stopped, each with the
     * program. Such a dialog takes every press, and the system then hides the windows under it
     * from a test, which would otherwise only say that the application shows nothing.
     */
    private fun systemDialogs(): Set<String> =
        all("dumpsys window windows", """Window\{\S+ u\d+ (Application (?:Not Responding|Error): [^}]+)\}""").toSet()

    /** The windows the system lets a test read, topmost first. A window under one that takes every
     * press is left out by the system, so an application that is missing here is covered. */
    private fun windowsOnTheScreen(): String = buildString {
        append("Windows a test can read:")
        val automation = InstrumentationRegistry.getInstrumentation()
            .getUiAutomation(Configurator.getInstance().uiAutomationFlags)
        for (window in automation.windows) {
            val bounds = Rect().also(window::getBoundsInScreen)
            append("\n  ${bounds.toShortString()} \"${window.title}\", type ${window.type}, of ${window.root?.packageName}")
        }
    }

    /** What every window shows, for a failure that has to be understood without the screen. */
    private fun whatIsShown(): String = buildString {
        append("On the screen, tasks ${taskBounds()}, Activities ${activityStates()}:")
        for (node in device.findObjects(By.pkg(APP))) {
            try {
                val said = node.text ?: node.contentDescription ?: continue
                append("\n  ${node.visibleBounds.toShortString()} $said")
            } catch (_: StaleObjectException) {
                // Drawn again while it was read.
            }
        }
    }

    // ---- what the system says of it --------------------------------------------------------

    private fun all(command: String, pattern: String): List<String> =
        Regex(pattern).findAll(device.executeShellCommand(command)).map { it.groupValues[1] }.toList()

    private fun processes(): List<String> =
        device.executeShellCommand("pidof $APP").trim().split(' ').filter { it.isNotEmpty() }

    /** The task of each of the application's Activities. */
    private fun windowTasks(): List<Int> =
        all("dumpsys activity activities", """Hist +#\d+: ActivityRecord\{\S+ u\d+ ${Regex.escape(ACTIVITY)} t(\d+)""")
            .map { it.toInt() }

    /** The tasks the user finds in the recent tasks. */
    private fun recentTasks(): List<Int> =
        all("dumpsys activity recents", """Recent #\d+: Task\{\S+ #(\d+) """).map { it.toInt() }

    /** The Activity objects of the application, by identity: a recreated Activity is another one. */
    private fun activityInstances(): Set<String> = all("dumpsys activity $APP", """Local Activity (\w+) State""").toSet()

    /** Whether each Activity object is resumed and whether it is stopped, as it says itself. */
    private fun activityStates(): List<String> =
        Regex("""Local Activity (\w+) State:[\s\S]*?(mResumed=\w+ mStopped=\w+)""")
            .findAll(device.executeShellCommand("dumpsys activity $APP"))
            .map { "${it.groupValues[1]} ${it.groupValues[2]}" }
            .toList()

    /** Where each root task is, in pixels of the screen. */
    private fun taskBounds(): Map<Int, Rect> =
        Regex("""taskId=(\d+): ${Regex.escape(APP)}\S* bounds=\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
            .findAll(device.executeShellCommand("am stack list"))
            .associate { match ->
                val (id, left, top, right, bottom) = match.destructured
                id.toInt() to Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
            }

    private fun near(a: Rect, b: Rect): Boolean =
        abs(a.left - b.left) <= 2 && abs(a.top - b.top) <= 2 && abs(a.right - b.right) <= 2 && abs(a.bottom - b.bottom) <= 2
}
