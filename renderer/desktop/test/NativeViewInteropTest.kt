package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.LocalNativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewPlatform
import dev.darkpyonix.composerust.foundation.NativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NativeViewWire
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val INTEROP_VIEW = 3
private const val INTEROP_POPOVER = 7
private const val INTEROP_ANCHOR = 8
private const val INTEROP_CONTENT = 9
private const val INTEROP_HANDLER = 41L
private const val INTEROP_HANDLE = 0x1000L

/**
 * A window that composes each platform view into the scene itself, the way Android's
 * `AndroidView` and iOS's `UIKitView` do. Compose places, clips and orders the view there,
 * so the renderer must hand the node to [ViewContent] and never compute a frame or a region.
 */
private class ComposingNativeViewWindow : NativeViewWindow {
    override val parentHandle = 0x7000_0000L
    override val parentKind = NativeViewWire.PARENT_ANDROID
    override val scale = 1f
    override var events: NativeViewWindowEvents? = null
    override val composesViews = true

    val attached = LinkedHashMap<Int, Long>()
    val placeCalls = ArrayList<String>()
    val visible = HashMap<Int, Boolean>()
    val composed = ArrayList<Int>()

    override fun attach(id: Int, handle: Long): Boolean {
        if (handle == 0L || handle in attached.values) return false
        attached[id] = handle
        return true
    }

    override fun setFrame(id: Int, x: Int, y: Int, width: Int, height: Int) {
        placeCalls += "frame"
    }

    override fun setVisibleRegion(id: Int, clip: NativeRect?, holes: List<NativeHole>) {
        placeCalls += "region"
    }

    override fun setVisible(id: Int, visible: Boolean) {
        this.visible[id] = visible
    }

    override fun focus(id: Int) {
        events?.focusChanged(id, true)
    }

    override fun focusScene() {}

    override fun detach(id: Int) {
        attached.remove(id)
    }

    @Composable
    override fun ViewContent(id: Int, modifier: Modifier) {
        composed += id
        // Ahead of the node's own modifiers: they carry the node's test tag, and of two tags
        // on one element the first is the one it is found by.
        Box(Modifier.testTag("interop-$id").then(modifier))
    }
}

private fun interopPage(vararg more: Mutation): List<Mutation> = buildList {
    add(Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, adaptive = false)))
    add(Mutation.Create(INTEROP_VIEW, WidgetKind.NativeView))
    add(Mutation.SetModifier(INTEROP_VIEW, 0, ProtocolModifier.Size(200f, 100f)))
    add(Mutation.SetProp(INTEROP_VIEW, PropertyKind.OnNativeViewFocus, PropertyValue.Integer(INTEROP_HANDLER)))
    add(Mutation.AttachNativeView(INTEROP_VIEW, INTEROP_HANDLE))
    add(Mutation.Insert(0, INTEROP_VIEW, 0))
    addAll(more)
}

@OptIn(ExperimentalTestApi::class)
class NativeViewInteropTest {
    @BeforeTest
    fun windowsHaveTheSlot() {
        NativeViewPlatform.available = true
    }

    @AfterTest
    fun putThePlatformBack() {
        NativeViewPlatform.available = false
    }

    @Test
    fun fr81_composing_window_places_the_view_through_compose_interop() = runComposeUiTest {
        val window = ComposingNativeViewWindow()
        val connection = FakeHostConnection(interopPage())
        lateinit var host: ComposeRustHost
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalNativeViewWindow provides window) {
                host = rememberComposeRustHost(connection)
                ComposeRustContent(host, Modifier.fillMaxSize())
            }
        }
        waitForIdle()

        assertEquals(mapOf(INTEROP_VIEW to INTEROP_HANDLE), window.attached)
        assertTrue(INTEROP_VIEW in window.composed, "the node is composed by the window's interop view")
        onNodeWithTag("interop-$INTEROP_VIEW").assertExists()
        assertEquals(emptyList(), window.placeCalls, "Compose places the view; no frame or region is sent")
        assertEquals(true, window.visible[INTEROP_VIEW])
        val parent = connection.events.filterIsInstance<HostEvent.NativeViewParent>().single()
        assertEquals(NativeViewWire.PARENT_ANDROID, parent.kind)

        // Hiding keeps the view attached.
        runOnIdle {
            connection.scheduleFrame(listOf(Mutation.SetProp(INTEROP_VIEW, PropertyKind.NativeVisible, PropertyValue.Bool(false))))
            host.renderFrame(0L)
        }
        waitForIdle()
        assertEquals(false, window.visible[INTEROP_VIEW])
        assertEquals(mapOf(INTEROP_VIEW to INTEROP_HANDLE), window.attached)

        // A surface above it costs nothing: Compose draws it above the interop view itself.
        runOnIdle {
            connection.scheduleFrame(
                listOf(
                    Mutation.Create(INTEROP_POPOVER, WidgetKind.Popover),
                    Mutation.SetProp(INTEROP_POPOVER, PropertyKind.Open, PropertyValue.Bool(true)),
                    Mutation.Create(INTEROP_ANCHOR, WidgetKind.Box),
                    Mutation.SetModifier(INTEROP_ANCHOR, 0, ProtocolModifier.Size(200f, 20f)),
                    Mutation.Insert(INTEROP_POPOVER, INTEROP_ANCHOR, 0),
                    Mutation.Create(INTEROP_CONTENT, WidgetKind.Box),
                    Mutation.SetModifier(INTEROP_CONTENT, 0, ProtocolModifier.Size(120f, 120f)),
                    Mutation.Insert(INTEROP_POPOVER, INTEROP_CONTENT, 1),
                    Mutation.Insert(0, INTEROP_POPOVER, 1),
                ),
            )
            host.renderFrame(0L)
        }
        waitForIdle()
        assertEquals(emptyList(), window.placeCalls)

        // Removing the node takes the view out.
        runOnIdle {
            connection.scheduleFrame(listOf(Mutation.Remove(INTEROP_VIEW)))
            host.renderFrame(0L)
        }
        waitForIdle()
        assertEquals(emptyMap(), window.attached)
    }
}
