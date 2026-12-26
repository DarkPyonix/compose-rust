@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.foundation.pointerKindBit
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PointerKind
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import kotlinx.cinterop.CValue
import kotlinx.cinterop.useContents
import org.thisisthepy.compose.window.macos.MacosWindow
import platform.AppKit.NSApplication
import platform.AppKit.NSApplicationActivationPolicy
import platform.AppKit.NSEvent
import platform.AppKit.NSEventType
import platform.AppKit.NSEventTypeLeftMouseDown
import platform.AppKit.NSEventTypeLeftMouseDragged
import platform.AppKit.NSEventTypeLeftMouseUp
import platform.AppKit.NSEventTypeMouseMoved
import platform.CoreGraphics.CGPoint
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSMakePoint
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSRunLoop
import platform.Foundation.NSRunLoopCommonModes
import platform.Foundation.NSTimer
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runMode
import kotlin.test.Test
import kotlin.test.assertEquals

// What a page hears of the pointer in a real Kotlin/Native macOS window, after a press in a code
// editor on it. The page decides what is hovered from these records, so one release it does not
// hear leaves it thinking the editor still holds the pointer.
//
// The events are AppKit's and go in through the window, so everything between the window and the
// Host is the application's own. The window reads which buttons are held from the system, not
// from the event. Nobody holds the mouse in a test, so a drag here reads as it does in an
// application that was busy while the button came up: a press, moves with no button held, and
// then the release.

private const val PAGE = 1
private const val EDITOR = 2
private const val ROW = 3
private const val ON_PAGE = 71L
private const val ON_EDITOR = 72L

/** In content points from the top left. */
private val IN_THE_TEXT = 120.0 to 60.0
private val IN_THE_MARGIN = 4.0 to 60.0
private val ON_THE_ROW = 40.0 to 195.0

private fun spin(seconds: Double) {
    val begun = kotlin.time.TimeSource.Monotonic.markNow()
    while (begun.elapsedNow().inWholeMilliseconds < seconds * 1000) {
        NSRunLoop.currentRunLoop.runMode(NSDefaultRunLoopMode, beforeDate = NSDate.dateWithTimeIntervalSinceNow(0.005))
    }
}

private class HoverHost(private val initial: List<Mutation>) : HostConnection {
    val events = mutableListOf<HostEvent>()

    override fun init(onMutation: (Mutation) -> Unit) = initial.forEach(onMutation)

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
        events += event
        return 0
    }

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) = Unit

    override fun shutdown() {}
}

private class HoverWindow(val window: MacosWindow, private val connection: HoverHost) {
    val heard: List<HostEvent.Pointer>
        get() = connection.events.filterIsInstance<HostEvent.Pointer>().filter { it.nodeId == PAGE }

    /** The records in order, short enough to read in a failure. */
    fun order(): String = heard.joinToString { "${it.kind}(${it.x.toInt()}, ${it.y.toInt()}, held ${it.buttons})" }

    private fun inWindow(at: Pair<Double, Double>): CValue<CGPoint> {
        val content = window.window.contentView!!
        val height = content.bounds.useContents { size.height }
        return content.convertPoint(NSMakePoint(at.first, height - at.second), toView = null)
    }

    private fun mouse(type: NSEventType, at: Pair<Double, Double>): NSEvent =
        NSEvent.mouseEventWithType(
            type = type,
            location = inWindow(at),
            modifierFlags = 0u,
            timestamp = NSProcessInfo.processInfo.systemUptime,
            windowNumber = window.window.windowNumber,
            context = null,
            eventNumber = 0L,
            clickCount = 1,
            pressure = if (type == NSEventTypeLeftMouseDown) 1f else 0f,
        )!!

    /** A move reaches a view through its tracking area, so one made here is handed to the view. */
    fun moveTo(at: Pair<Double, Double>) {
        val content = window.window.contentView!!
        val view = content.hitTest(content.superview!!.convertPoint(inWindow(at), fromView = null))!!
        view.mouseMoved(mouse(NSEventTypeMouseMoved, at))
        spin(0.1)
    }

    /** Presses at [at], drags through [through], and lets go where that ended. */
    fun press(at: Pair<Double, Double>, through: List<Pair<Double, Double>>) {
        window.window.sendEvent(mouse(NSEventTypeLeftMouseDown, at))
        for (point in through) window.window.sendEvent(mouse(NSEventTypeLeftMouseDragged, point))
        window.window.sendEvent(mouse(NSEventTypeLeftMouseUp, through.lastOrNull() ?: at))
        spin(0.2)
    }
}

private fun hoverPage(): List<Mutation> = buildList {
    add(Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, adaptive = false)))
    add(Mutation.Create(PAGE, WidgetKind.AbsoluteBox))
    add(Mutation.SetModifier(PAGE, 0, ProtocolModifier.RequiredSize(300f, 220f)))
    val everyKind = listOf(
        PointerKind.Move, PointerKind.Enter, PointerKind.Leave, PointerKind.Down, PointerKind.Up, PointerKind.Cancel,
    ).fold(0) { mask, kind -> mask or pointerKindBit(kind) }
    add(Mutation.SetProp(PAGE, PropertyKind.PointerKinds, PropertyValue.Integer(everyKind.toLong())))
    add(Mutation.SetProp(PAGE, PropertyKind.OnPointer, PropertyValue.Integer(ON_PAGE)))
    add(Mutation.Create(EDITOR, WidgetKind.CodeEditor))
    add(Mutation.SetModifier(EDITOR, 0, ProtocolModifier.Offset(0f, 0f)))
    add(Mutation.SetModifier(EDITOR, 1, ProtocolModifier.RequiredSize(300f, 160f)))
    add(Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text("let alpha = 1;\nlet beta = 2;\nlet gamma = 3;\n")))
    val down = PropertyValue.Integer(pointerKindBit(PointerKind.Down).toLong())
    add(Mutation.SetProp(EDITOR, PropertyKind.PointerKinds, down))
    add(Mutation.SetProp(EDITOR, PropertyKind.OnCodePointer, PropertyValue.Integer(ON_EDITOR)))
    add(Mutation.Insert(PAGE, EDITOR, -1))
    add(Mutation.Create(ROW, WidgetKind.AbsoluteBox))
    add(Mutation.SetModifier(ROW, 0, ProtocolModifier.Offset(0f, 180f)))
    add(Mutation.SetModifier(ROW, 1, ProtocolModifier.RequiredSize(300f, 30f)))
    add(Mutation.SetModifier(ROW, 2, ProtocolModifier.Clickable(73L)))
    add(Mutation.Insert(PAGE, ROW, -1))
}

private fun withHoverWindow(body: (HoverWindow) -> Unit) {
    val application = NSApplication.sharedApplication()
    application.setActivationPolicy(NSApplicationActivationPolicy.NSApplicationActivationPolicyRegular)
    application.finishLaunching()
    application.activateIgnoringOtherApps(true)
    val window = MacosWindow(name = "fr34 hover", width = 480, height = 320)
    val connection = HoverHost(hoverPage())
    val host = ComposeRustHost(connection)
    host.start()
    val timer = NSTimer.timerWithTimeInterval(1.0 / 60.0, repeats = true) { _: NSTimer? -> window.pumpHost(0L) }
    try {
        @Suppress("DEPRECATION")
        window.setContent { ComposeRustContent(host) }
        NSRunLoop.mainRunLoop.addTimer(timer, forMode = NSRunLoopCommonModes)
        window.window.makeKeyAndOrderFront(null)
        spin(0.6)
        if (!window.window.keyWindow) window.window.becomeKeyWindow()
        body(HoverWindow(window, connection))
    } finally {
        timer.invalidate()
        window.window.orderOut(null)
        host.shutdown()
    }
}

class HoverAfterEditorPressWindowTest {
    private fun Pair<Double, Double>.right(points: Double) = first + points to second

    private val noDrag = emptyList<Pair<Double, Double>>()

    private val ways = listOf(
        "a click in the text" to (IN_THE_TEXT to noDrag),
        "a click in the margin" to (IN_THE_MARGIN to noDrag),
        "a drag read after the button came up" to (IN_THE_TEXT to listOf(IN_THE_TEXT.right(1.0), IN_THE_TEXT.right(30.0))),
        "a drag that ends on the row" to (IN_THE_TEXT to listOf(IN_THE_TEXT.right(10.0), ON_THE_ROW.right(60.0))),
    )

    /** After each way of pressing the editor the page hears where on the row the pointer is. */
    @Test
    fun fr34_5_a_window_tells_the_page_where_the_pointer_is_after_a_press_in_an_editor() {
        val wrong = ways.mapNotNull { (what, way) ->
            var problem: String? = null
            withHoverWindow { page ->
                // Twice, because the first press also gives the editor the focus.
                repeat(2) { round ->
                    page.moveTo(way.first)
                    page.press(way.first, way.second)
                    page.moveTo(ON_THE_ROW)
                    page.moveTo(ON_THE_ROW.right(5.0))
                    val last = page.heard.lastOrNull()
                    val downs = page.heard.count { it.kind == PointerKind.Down }
                    val ups = page.heard.count { it.kind == PointerKind.Up }
                    val onTheRow = last?.kind == PointerKind.Move && last.x == 45f && last.y == 195f && last.buttons == 0
                    if (problem == null && (!onTheRow || downs != round + 1 || ups != round + 1)) {
                        problem = "$what, round $round, $downs presses and $ups releases: ${page.order()}"
                    }
                }
            }
            problem
        }
        assertEquals(emptyList(), wrong, "ways after which the page does not follow the pointer")
    }

    /**
     * A program clicks without moving there first: the window knew the pointer on the row, and
     * the next thing it hears is the press in the editor. Moves come again only afterwards.
     */
    @Test
    fun fr34_5_a_window_tells_the_page_where_the_pointer_is_after_a_press_with_no_move_before_it() {
        val wrong = ways.mapNotNull { (what, way) ->
            var problem: String? = null
            withHoverWindow { page ->
                repeat(2) { round ->
                    page.moveTo(ON_THE_ROW)
                    page.press(way.first, way.second)
                    page.moveTo(ON_THE_ROW)
                    page.moveTo(ON_THE_ROW.right(5.0))
                    val last = page.heard.lastOrNull()
                    val downs = page.heard.count { it.kind == PointerKind.Down }
                    val ups = page.heard.count { it.kind == PointerKind.Up }
                    val onTheRow = last?.kind == PointerKind.Move && last.x == 45f && last.y == 195f && last.buttons == 0
                    if (problem == null && (!onTheRow || downs != round + 1 || ups != round + 1)) {
                        problem = "$what, round $round, $downs presses and $ups releases: ${page.order()}"
                    }
                }
            }
            problem
        }
        assertEquals(emptyList(), wrong, "ways after which the page does not follow the pointer")
    }

    /** A release says the button is up, however late the window read the drag before it. */
    @Test
    fun fr34_5_a_release_in_a_window_holds_no_button() {
        val wrong = ways.mapNotNull { (what, way) ->
            var problem: String? = null
            withHoverWindow { page ->
                page.moveTo(way.first)
                page.press(way.first, way.second)
                val releases = page.heard.filter { it.kind == PointerKind.Up }
                if (releases.isEmpty() || releases.any { it.buttons != 0 }) problem = "$what: ${page.order()}"
            }
            problem
        }
        assertEquals(emptyList(), wrong, "ways whose release says a button is still held")
    }
}
