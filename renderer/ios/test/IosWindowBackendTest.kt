package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.systemChrome
import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.LastWindowClosed
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.TitleBar
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.protocol.Window
import dev.darkpyonix.composerust.protocol.WindowMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.reduceTransparency
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIWindow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosWindowBackendTest {
    private class RecordingListener : PlatformWindowListener {
        val focusEvents = mutableListOf<Boolean>()
        var closedBySystemCount = 0
        var movedCount = 0

        override fun onCloseRequested() {}
        override fun onFocusChanged(focused: Boolean) {
            focusEvents += focused
        }

        override fun onMoved(bounds: ScreenBounds) {
            movedCount += 1
        }

        override fun onFollowEnded(cancelled: Boolean) {}
        override fun onClosedBySystem() {
            closedBySystemCount += 1
        }
    }

    @Test
    fun fr53_ios_multi_window_backend_opens_focuses_disconnects_and_closes() {
        val primaryUiWindow = UIWindow(frame = CGRectMake(0.0, 0.0, 390.0, 844.0))
        val activations = mutableListOf<Pair<Int, String>>()
        val backend = IosWindowBackend(
            initialWindow = primaryUiWindow,
            multipleScenesSupported = { true },
            activateScene = { _, nodeId, restoreKey ->
                activations += nodeId to restoreKey
                true
            },
            destroyScene = {},
        )

        val listener1 = RecordingListener()
        val first = backend.open(PlatformWindowConfig(nodeId = 1, restoreKey = "main"), listener1)
        assertNotNull(first)
        assertEquals(0, activations.size)

        val listener2 = RecordingListener()
        val second = backend.open(PlatformWindowConfig(nodeId = 2, restoreKey = "editor-2"), listener2)
        assertNotNull(second)
        assertEquals(listOf(2 to "editor-2"), activations)

        val secondScene = backend.windowFor(2)!!
        val secondaryUiWindow = UIWindow(frame = CGRectMake(0.0, 0.0, 390.0, 844.0))
        backend.connect(2, "editor-2", null, secondaryUiWindow)
        assertEquals(1, listener2.movedCount)

        secondScene.focusChanged(true)
        assertTrue(secondScene.isKey)
        assertEquals(listOf(true), listener2.focusEvents)

        // Scene disconnect drops the UIWindow without closing the Window node.
        secondScene.disconnect()
        assertFalse(secondScene.isKey)
        assertEquals(0, listener2.closedBySystemCount)
        assertEquals(listOf(true, false), listener2.focusEvents)

        // System dismissal reports onClosedBySystem.
        secondScene.closedBySystem()
        assertEquals(1, listener2.closedBySystemCount)
    }

    // The system's "new window" makes a scene that carries no node id and no key while the
    // first window is on screen. It is not the first window's: the application is asked.
    @Test
    fun fr53_ios_a_scene_with_no_key_asks_for_a_window_of_its_own() {
        val primaryUiWindow = UIWindow(frame = CGRectMake(0.0, 0.0, 390.0, 844.0))
        val backend = IosWindowBackend(
            initialWindow = primaryUiWindow,
            multipleScenesSupported = { true },
            activateScene = { _, _, _ -> true },
            destroyScene = {},
        )
        val requested = mutableListOf<String>()
        backend.setApplicationListener(
            object : ApplicationListener {
                override fun onReopen() {}

                override fun onWindowRequested(key: String, window: PlatformWindow) {
                    requested += key
                    window.adoptedBy(2)
                }
            },
        )
        val first = backend.open(PlatformWindowConfig(nodeId = 1), RecordingListener())
        backend.started()
        assertEquals<Any?>(first, backend.connect(0, null, null, primaryUiWindow))
        assertEquals(emptyList(), requested, "the scene the application was opened with draws the first node")

        val added = UIWindow(frame = CGRectMake(0.0, 0.0, 390.0, 844.0))
        assertNull(backend.windowDrawing(added), "the new scene draws none of the open windows")
        assertEquals(2, backend.connect(0, null, null, added)?.nodeId)
        assertEquals(listOf(""), requested)
        assertEquals(2, backend.windowDrawing(added)?.nodeId)
        assertEquals<Any?>(first, backend.windowFor(1), "the first window keeps its scene")
    }

    private fun uiWindow() = UIWindow(frame = CGRectMake(0.0, 0.0, 390.0, 844.0))

    /** A Host whose events are answered, and whose next frame carries a batch, as the test says. */
    private class ScriptedHost(private val initial: List<Mutation>) : HostConnection {
        val requested = mutableListOf<String>()
        var closed = 0
        var answer: (key: String) -> List<Mutation> = { emptyList() }
        var frame: List<Mutation> = emptyList()

        override fun init(onMutation: (Mutation) -> Unit) = initial.forEach(onMutation)

        override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
            if (event is HostEvent.WindowClosed) closed++
            if (event is HostEvent.WindowRequested) {
                requested += event.key
                answer(event.key).forEach(onMutation)
            }
            return 0
        }

        override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {
            frame.also { frame = emptyList() }.forEach(onMutation)
        }

        override fun shutdown() {}
    }

    private fun windowsMode() = Mutation.SetWindow(
        Window(
            chrome = Chrome.Modern,
            titleBar = TitleBar.Normal,
            title = "",
            icon = 0,
            width = 0,
            height = 0,
            minWidth = 0,
            minHeight = 0,
            resizable = true,
            zoomLevel = null,
            mode = WindowMode.Windows,
            lastWindowClosed = LastWindowClosed.KeepRunning,
        ),
    )

    /** A `Window` node [id] under [key] with a text in it that names it. */
    private fun windowNode(id: Int, key: String): List<Mutation> = listOf(
        Mutation.Create(id, WidgetKind.Window),
        Mutation.SetProp(id, PropertyKind.WindowRestoreKey, PropertyValue.Text(key)),
        Mutation.SetProp(id, PropertyKind.OnWindowClosed, PropertyValue.Integer(id.toLong())),
        Mutation.Insert(0, id, -1),
        Mutation.Create(id * 10, WidgetKind.Text),
        Mutation.SetProp(id * 10, PropertyKind.Text, PropertyValue.Text("node $id")),
        Mutation.Insert(id, id * 10, -1),
    )

    /** A process whose first scene shows [first], over the real window manager and node table. */
    private inner class Process(
        initial: List<Mutation>,
        val first: UIWindow,
        startedAsWindow: Boolean = false,
        multipleScenes: Boolean = true,
        answer: (key: String) -> List<Mutation> = { emptyList() },
    ) {
        val connection = ScriptedHost(listOf<Mutation>(windowsMode()) + initial).also { it.answer = answer }
        val activated = mutableListOf<Int>()
        val drawn = mutableListOf<Pair<Int, UIWindow?>>()
        val emptied = mutableListOf<UIWindow>()
        val host = ComposeRustHost(connection)
        val backend = IosWindowBackend(
            initialWindow = first,
            multipleScenesSupported = { multipleScenes },
            startedAsWindow = startedAsWindow,
            activateScene = { _, nodeId, _ ->
                activated += nodeId
                true
            },
            destroyScene = {},
        )
        val manager = WindowManager(host, backend, onExit = {})

        init {
            host.start()
            backend.onDrawn = { drawn += it.nodeId to it.window }
            backend.onEmptied = { emptied += it }
            manager.attach()
            backend.started()
        }

        fun batch(mutations: List<Mutation>) {
            connection.frame = mutations
            host.renderFrame(16_000_000L)
        }
    }

    // What the scene delegate's calls do to a window: `sceneDidDisconnect` drops its `UIWindow`,
    // and `scene(_:willConnectTo:)` with the node id its session saved brings the same node back
    // with the state it had, which went on changing while no scene showed it.
    @Test
    fun fr53_ios_scene_reconnect_keeps_the_window() {
        val app = Process(windowNode(1, "main") + windowNode(2, "second"), uiWindow())
        assertEquals(1, app.backend.connect(0, null, null, app.first)?.nodeId)
        assertEquals(listOf(2), app.activated)
        val scene = uiWindow()
        val second = assertNotNull(app.backend.connect(2, "second", null, scene))

        app.backend.disconnected(scene)
        assertNull(app.backend.windowDrawing(scene))
        app.batch(listOf(Mutation.SetProp(20, PropertyKind.Text, PropertyValue.Text("changed meanwhile"))))
        assertEquals(listOf(1, 2), app.manager.openWindows, "the window stays while its scene is away")

        val again = uiWindow()
        assertEquals(second, app.backend.connect(2, "second", null, again), "the same window")
        assertEquals(again, second.window)
        assertEquals("changed meanwhile", app.host.table.node(20)?.text(PropertyKind.Text))
        assertEquals(0, app.connection.closed, "the application hears no close")
        assertEquals(emptyList(), app.connection.requested, "and no request")
        assertEquals(listOf(2), app.activated, "and no other scene is asked for")
    }

    // The process died, and the system brings back the scene of a torn-off tab first. It draws
    // the node the application answers its key with. The first node waits for the application's
    // own scene, which asks for nothing.
    @Test
    fun fr53_ios_a_revived_window_scene_leaves_the_first_node_to_the_application_scene() {
        val app = Process(windowNode(1, "main"), uiWindow(), startedAsWindow = true) { key ->
            if (key == "tab:a") windowNode(5, key) else emptyList()
        }
        assertEquals(emptyList(), app.activated)
        assertEquals(5, app.backend.connect(0, "tab:a", null, app.first)?.nodeId)

        val main = uiWindow()
        assertEquals(1, app.backend.connect(0, null, null, main)?.nodeId)
        assertEquals(listOf("tab:a"), app.connection.requested)
        assertEquals(5, app.backend.windowDrawing(app.first)?.nodeId)
    }

    // An application that starts with no `Window` node: its scene stays, and the node a later
    // batch puts in is drawn in it rather than in a scene of its own.
    @Test
    fun fr53_ios_the_first_scene_is_held_for_a_node_added_later() {
        val app = Process(emptyList(), uiWindow())
        assertNull(app.backend.connect(0, null, null, app.first))
        assertEquals(listOf(""), app.connection.requested, "the application hears that it was opened")
        assertTrue(app.backend.isHeld(app.first))

        app.batch(windowNode(3, "main"))
        assertEquals(listOf<Pair<Int, UIWindow?>>(3 to app.first), app.drawn)
        assertFalse(app.backend.isHeld(app.first))
        app.batch(windowNode(4, "second"))
        assertEquals(listOf(4), app.activated, "the next node gets a scene of its own")
        assertEquals(1, app.drawn.size)
    }

    // The application answers the first scene with a node under a key of its own.
    @Test
    fun fr53_ios_the_first_scene_draws_an_answer_under_another_key() {
        val app = Process(emptyList(), uiWindow()) { windowNode(3, "main") }
        assertEquals(3, app.backend.connect(0, null, null, app.first)?.nodeId)
        assertEquals(emptyList(), app.activated)
        assertEquals(emptyList(), app.drawn, "whoever connected the scene puts its content up")
        assertFalse(app.backend.isHeld(app.first))
    }

    // An iPhone's one scene cannot be closed: a window that replaces another is drawn in it.
    @Test
    fun fr53_iphone_the_scene_of_a_removed_window_draws_the_next_one() {
        val app = Process(windowNode(1, "main"), uiWindow(), multipleScenes = false)
        assertEquals(1, app.backend.connect(0, null, null, app.first)?.nodeId)
        app.batch(listOf(Mutation.Remove(1)))
        assertEquals(listOf(app.first), app.emptied)
        app.batch(windowNode(2, "next"))
        assertEquals(listOf<Pair<Int, UIWindow?>>(2 to app.first), app.drawn)
        assertEquals(emptyList(), app.activated)
    }

    // One window's content is never put up twice, whatever scenes the Info.plist lets the user
    // open. The scene that connects second is closed and the drawing one comes to the front.
    @Test
    fun fr53_ios_an_application_of_one_window_draws_in_one_scene() {
        val calls = mutableListOf<String>()
        val scenes = IosOnlyScene<String>(bringToFront = { calls += "front $it" }, close = { calls += "close $it" })
        val first = uiWindow()
        val extra = uiWindow()
        assertTrue(scenes.connect(first, "a"))
        assertFalse(scenes.connect(extra, "b"))
        assertEquals(listOf("front a", "close b"), calls)
        scenes.disconnected(extra)
        assertFalse(scenes.connect(uiWindow(), "c"), "the extra scene going away frees nothing")

        // The system disconnected the drawing scene: the next one to connect draws.
        scenes.disconnected(first)
        assertTrue(scenes.connect(uiWindow(), "a"))
    }

    /** iOS 26 connects a scene after the window made at launch already draws the content. */
    @Test
    fun fr53_ios_the_window_made_at_launch_belongs_to_the_scene_that_arrives() {
        val calls = mutableListOf<String>()
        val scenes = IosOnlyScene<String>(bringToFront = { calls += "front $it" }, close = { calls += "close $it" })
        val launched = uiWindow()
        assertTrue(scenes.connect(launched, null))
        scenes.sceneArrived(launched, "a")
        assertEquals(emptyList(), calls, "the scene that arrives is the window's own and stays open")

        assertFalse(scenes.connect(uiWindow(), "b"), "a scene after that is a second one")
        assertEquals(listOf("front a", "close b"), calls)
        scenes.disconnected(launched)
        assertTrue(scenes.connect(uiWindow(), "c"))
    }

    @Test
    fun fr53_ios_multi_window_backend_returns_null_when_multiple_scenes_unsupported() {
        val primaryUiWindow = UIWindow(frame = CGRectMake(0.0, 0.0, 390.0, 844.0))
        val backend = IosWindowBackend(
            initialWindow = primaryUiWindow,
            multipleScenesSupported = { false },
        )
        assertNotNull(backend.open(PlatformWindowConfig(nodeId = 1), RecordingListener()))
        assertNull(backend.open(PlatformWindowConfig(nodeId = 2), RecordingListener()))
    }

    @Test
    fun fr14_1_2_ios_reduce_transparency_follows_platform_setting() {
        val previous = reduceTransparency
        try {
            syncReduceTransparency(true)
            assertTrue(reduceTransparency)
            syncReduceTransparency(false)
            assertFalse(reduceTransparency)
        } finally {
            syncReduceTransparency(previous)
        }
    }

    @Test
    fun fr14_3_ios_system_chrome_updates_override_user_interface_style() {
        val previousChrome = systemChrome
        try {
            val window = UIWindow(frame = CGRectMake(0.0, 0.0, 390.0, 844.0))
            installIosSystemChrome { listOf(window) }
            val chrome = assertNotNull(systemChrome)

            chrome.setDarkIcons(true)
            assertEquals(UIUserInterfaceStyle.UIUserInterfaceStyleLight, window.overrideUserInterfaceStyle)

            chrome.setDarkIcons(false)
            assertEquals(UIUserInterfaceStyle.UIUserInterfaceStyleDark, window.overrideUserInterfaceStyle)
        } finally {
            systemChrome = previousChrome
        }
    }

    @Test
    fun fr53_ipados_tear_off_registers_a_user_activity() {
        val activity = IosWindowBackend.tearOffUserActivity("tab-editor-1")
        assertEquals(IosWindowBackend.WINDOW_ACTIVITY_TYPE, activity.activityType)
        assertEquals("tab-editor-1", activity.userInfo?.get(IosWindowBackend.KEY_RESTORE_KEY))
    }
}
