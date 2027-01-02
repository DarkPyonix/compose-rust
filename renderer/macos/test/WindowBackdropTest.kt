package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.LastWindowClosed
import dev.darkpyonix.composerust.protocol.MaterialRole
import dev.darkpyonix.composerust.protocol.Modifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.TitleBar
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.protocol.Window
import dev.darkpyonix.composerust.protocol.WindowMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.LocalWindowShowsDesktop
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.platform.MacosPlatformWindow
import dev.darkpyonix.composerust.ui.platform.MacosWindowBackend
import dev.darkpyonix.composerust.ui.platform.WindowManager
import dev.darkpyonix.composerust.ui.platform.setRendererContent
import dev.darkpyonix.composerust.ui.platform.singleMacosWindow
import platform.AppKit.NSApplication
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runMode
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Whether a window has the desktop behind it, and whether its content is told the same.
 *
 * The two are checked against each other, because either one alone can be right while the
 * window looks wrong. Content told there is a desktop behind an opaque window draws chrome as
 * a thin tint and leaves the page unpainted, and both come out grey. A window that lets the
 * desktop through under content told it does not pays for a material nobody sees.
 */
class WindowBackdropTest {
    private fun page(id: Int, parent: Int, glass: Boolean): List<Mutation> = buildList {
        add(Mutation.Create(id, WidgetKind.Column))
        if (glass) add(Mutation.SetModifier(id, 0, Modifier.Material(MaterialRole.Chrome)))
        add(Mutation.Insert(parent, id, 0))
    }

    private fun spinUntil(done: () -> Boolean) {
        var turns = 0
        while (!done() && turns++ < 40) {
            NSRunLoop.currentRunLoop.runMode(NSDefaultRunLoopMode, beforeDate = NSDate.dateWithTimeIntervalSinceNow(0.05))
        }
    }

    /** Opens the single window for a tree: whether the desktop is behind it, and what its content was told. */
    private fun single(glass: Boolean): Pair<Boolean, Boolean?> {
        NSApplication.sharedApplication()
        val host = ComposeRustHost(FakeHostConnection(page(1, 0, glass)))
        host.start()
        val window = singleMacosWindow(host)
        var told: Boolean? = null
        window.setRendererContent { told = LocalWindowShowsDesktop.current }
        try {
            spinUntil { told != null }
            return !window.window.opaque to told
        } finally {
            window.window.orderOut(null)
            window.window.close()
        }
    }

    @Test
    fun fr29_a_single_window_with_a_material_shows_the_desktop_and_says_so() {
        assertEquals(true to true, single(glass = true), "shows the desktop, and its content was told")
    }

    @Test
    fun fr29_a_single_window_without_a_material_is_opaque_and_says_so() {
        assertEquals(false to false, single(glass = false), "shows the desktop, and its content was told")
    }

    @Test
    fun fr29_each_window_shows_the_desktop_only_for_its_own_material() {
        NSApplication.sharedApplication()
        val severalWindows = Window(
            chrome = Chrome.Modern, titleBar = TitleBar.Normal, title = "", icon = 0, width = 0, height = 0,
            minWidth = 0, minHeight = 0, resizable = true, zoomLevel = null,
            mode = WindowMode.Windows, lastWindowClosed = LastWindowClosed.Exit,
        )
        val batch = listOf(
            Mutation.SetWindow(severalWindows),
            Mutation.Create(GLASS, WidgetKind.Window),
            Mutation.Create(PLAIN, WidgetKind.Window),
        ) + page(11, GLASS, glass = true) + page(12, PLAIN, glass = false) + listOf(
            Mutation.Insert(0, GLASS, 0),
            Mutation.Insert(0, PLAIN, 1),
        )
        val host = ComposeRustHost(FakeHostConnection(batch))
        val told = mutableMapOf<Int, Boolean>()
        val backend = MacosWindowBackend(
            scene = { config, _, _, _ -> { told[config.nodeId] = LocalWindowShowsDesktop.current } },
        )
        host.start()
        val manager = WindowManager(host, backend, onExit = {})
        manager.attach()
        val windows = backend.windows.map { (it as MacosPlatformWindow).nativeWindow }
        try {
            spinUntil { told.size == 2 }
            assertEquals(listOf(true, false), windows.map { !it.opaque }, "the glass window, then the plain one")
            assertEquals(mapOf(GLASS to true, PLAIN to false), told.toMap(), "what each window's content was told")
        } finally {
            manager.shutdown()
        }
    }

    private companion object {
        const val GLASS = 1
        const val PLAIN = 2
    }
}
