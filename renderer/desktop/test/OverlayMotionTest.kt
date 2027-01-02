package dev.darkpyonix.composerust.test

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.design.OverlayKind
import dev.darkpyonix.composerust.design.OverlayMotion
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.design.resolveTheme
import dev.darkpyonix.composerust.foundation.LeavingOverlay
import dev.darkpyonix.composerust.foundation.LeavingOverlays
import dev.darkpyonix.composerust.foundation.OverlayEdge
import dev.darkpyonix.composerust.foundation.OverlayFrame
import dev.darkpyonix.composerust.foundation.anchoredOrigin
import dev.darkpyonix.composerust.foundation.dialogTestTag
import dev.darkpyonix.composerust.foundation.overlayEnterFrame
import dev.darkpyonix.composerust.foundation.overlayExitFrame
import dev.darkpyonix.composerust.foundation.overlayMillis
import dev.darkpyonix.composerust.foundation.overlaySlideOffset
import dev.darkpyonix.composerust.foundation.rememberLeavingOverlays
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MotionRole
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.node.platformReducedMotion
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

private const val ROOT = 1
private const val BEHIND = 2
private const val OVERLAY = 3
private const val FILL = 4
private const val BEHIND_HANDLER = 31L
private const val PAGE_TAG = "page"

private const val WHITE = 0xFFFFFFFF.toInt()

/** The dialog's content: a block of one colour, so a pixel inside it says how far in it is. */
private const val BLOCK = 0xFF0000FF.toInt()
private const val BLOCK_SIDE = 120f

private fun themed(system: DesignSystem): ResolvedTheme = resolveTheme(
    Theme(system, system, ColorScheme.Light, adaptive = false),
    HostPlatform.Unknown,
    systemDark = false,
    highContrast = { false },
)

/**
 * A page whose whole area is one clickable node, and a dialog over it holding a blue
 * block. The dialog's scrim is clear, so the only thing drawn over the page is the dialog.
 */
private fun tree(open: Boolean) = buildList {
    add(Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)))
    add(Mutation.Create(ROOT, WidgetKind.Box))
    add(Mutation.Create(BEHIND, WidgetKind.Box))
    add(Mutation.SetProp(BEHIND, PropertyKind.OnClick, PropertyValue.Integer(BEHIND_HANDLER)))
    add(Mutation.SetModifier(BEHIND, 0, ProtocolModifier.Size(400f, 400f)))
    add(Mutation.Insert(ROOT, BEHIND, 0))
    add(Mutation.Create(OVERLAY, WidgetKind.Dialog))
    add(Mutation.SetProp(OVERLAY, PropertyKind.Open, PropertyValue.Bool(open)))
    // A literal colour (kind 2 in the high word) with every channel zero: a clear scrim.
    add(Mutation.SetProp(OVERLAY, PropertyKind.Scrim, PropertyValue.Integer(2L shl 32)))
    add(Mutation.Create(FILL, WidgetKind.Box))
    add(Mutation.SetModifier(FILL, 0, ProtocolModifier.Size(BLOCK_SIDE, BLOCK_SIDE)))
    add(Mutation.SetModifier(FILL, 1, ProtocolModifier.Background(Paint.Literal(BLOCK))))
    add(Mutation.Insert(OVERLAY, FILL, 0))
    add(Mutation.Insert(ROOT, OVERLAY, 1))
}

private fun blueOf(argb: Int) = argb and 0xff
private fun redOf(argb: Int) = (argb shr 16) and 0xff

/**
 * Overlays come in and go out with motion, and one that has closed is only a picture.
 *
 * The clock is stepped by hand: what is asserted is what is on screen part of the way
 * through, which a clock that runs to idle never shows.
 */
@OptIn(ExperimentalTestApi::class)
class OverlayMotionTest {
    private val frames = FrameRequestSource()

    @AfterTest
    fun motionIsNotReduced() {
        platformReducedMotion = { false }
    }

    private fun ComposeUiTest.show(open: Boolean): FakeHostConnection = show(FakeHostConnection(tree(open)))

    private fun ComposeUiTest.show(connection: FakeHostConnection): FakeHostConnection {
        setContent {
            CompositionLocalProvider(
                LocalFrameRequests provides frames,
                LocalDensity provides Density(1f),
            ) {
                Box(Modifier.testTag(PAGE_TAG).fillMaxSize().background(Color.White)) {
                    ComposeRustContent(rememberComposeRustHost(connection))
                }
            }
        }
        return connection
    }

    private fun ComposeUiTest.send(connection: FakeHostConnection, vararg records: Mutation) {
        connection.scheduleFrame(records.toList())
        frames.request()
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
    }

    /** The middle of the window, which is the middle of the dialog's block. */
    private fun ComposeUiTest.centre(): Int {
        val picture = onNodeWithTag(PAGE_TAG).captureToImage().toPixelMap()
        return picture[picture.width / 2, picture.height / 2].toArgb()
    }

    private val anchored = OverlayMotion(MotionRole.Quick, MotionRole.Quick, enterScale = 0.92f, exitScale = 0.96f)
    private val sheet = OverlayMotion(MotionRole.Emphasized, MotionRole.Standard, slides = true)

    @Test
    fun fr98_overlay_enters_from_its_start_values() {
        assertEquals(OverlayFrame(alpha = 0f, scale = 0.92f, slide = 0f), overlayEnterFrame(anchored, 0f, false))
        assertEquals(OverlayFrame(alpha = 1f, scale = 1f, slide = 0f), overlayEnterFrame(anchored, 1f, false))
        val half = overlayEnterFrame(anchored, 0.5f, false)
        assertEquals(0.5f, half.alpha, 0.0001f)
        assertEquals(0.96f, half.scale, 0.0001f)
        DesignSystem.entries.forEach { system ->
            val theme = themed(system)
            val dialog = theme.rules.overlayMotion(OverlayKind.Dialog, theme)
            assertEquals(0f, overlayEnterFrame(dialog, 0f, false).alpha, "$system: a dialog starts clear")
            assertTrue(overlayEnterFrame(dialog, 0f, false).scale < 1f, "$system: a dialog starts small")
            val tooltip = theme.rules.overlayMotion(OverlayKind.Tooltip, theme)
            assertEquals(OverlayFrame(0f, 1f, 0f), overlayEnterFrame(tooltip, 0f, false), "$system: a tooltip only fades")
        }
    }

    @Test
    fun fr98_an_opening_dialog_is_not_drawn_whole_on_its_first_frame() = runComposeUiTest {
        mainClock.autoAdvance = false
        show(open = true)
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        val first = centre()
        assertTrue(redOf(first) > 0x40, "the block is still mostly clear on the first frames: #%08x".format(first))
        mainClock.advanceTimeBy(2_000)
        assertEquals(BLOCK, centre(), "the block is whole once the motion has run")
    }

    /**
     * A dialog whose surface is the application's: the colour and the size are on the
     * dialog's own node, and there is nothing inside it.
     */
    private fun ownSurface() = tree(open = true).filterNot {
        (it is Mutation.Create && it.nodeId == FILL) ||
            (it is Mutation.SetModifier && it.nodeId == FILL) ||
            (it is Mutation.Insert && it.nodeId == FILL)
    } + listOf(
        Mutation.SetModifier(OVERLAY, 0, ProtocolModifier.Size(BLOCK_SIDE, BLOCK_SIDE)),
        Mutation.SetModifier(OVERLAY, 1, ProtocolModifier.Background(Paint.Literal(BLOCK))),
    )

    @Test
    fun fr98_a_dialogs_own_surface_comes_in_with_its_motion() = runComposeUiTest {
        mainClock.autoAdvance = false
        show(FakeHostConnection(ownSurface()))
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        val first = centre()
        assertTrue(redOf(first) > 0x40, "the application's surface is still mostly clear on the first frames: #%08x".format(first))
        mainClock.advanceTimeBy(2_000)
        assertEquals(BLOCK, centre(), "and it is whole once the motion has run")
    }

    @Test
    fun fr98_a_dialogs_own_surface_is_drawn_until_its_exit_ends() = runComposeUiTest {
        val connection = show(FakeHostConnection(ownSurface()))
        waitForIdle()
        assertEquals(BLOCK, centre())
        mainClock.autoAdvance = false
        send(connection, Mutation.Remove(OVERLAY))
        val leaving = centre()
        assertTrue(blueOf(leaving) == 0xff && redOf(leaving) < 0xff, "the surface is still drawn on its way out: #%08x".format(leaving))
        mainClock.advanceTimeBy(2_000)
        assertEquals(WHITE, centre(), "and it is gone once its exit has run")
    }

    @Test
    fun fr13_a_raised_containers_own_background_is_the_colour_seen_in_every_system() {
        // Dialogs rest above the page, and some systems paint a raised surface in a lifted
        // tone. That tone is theirs, so it must not cover a colour the application named.
        DesignSystem.entries.forEach { system ->
            runComposeUiTest {
                val records = ownSurface().filterNot { it is Mutation.SetTheme }
                val theme = Mutation.SetTheme(Theme(system, system, ColorScheme.Light, false))
                show(FakeHostConnection(listOf(theme) + records))
                waitForIdle()
                assertEquals(BLOCK, centre(), "$system")
            }
        }
    }

    @Test
    fun fr98_sheet_slides_in_from_its_edge() {
        assertEquals(OverlayFrame(alpha = 1f, scale = 1f, slide = 1f), overlayEnterFrame(sheet, 0f, false))
        assertEquals(OverlayFrame(alpha = 1f, scale = 1f, slide = 0f), overlayEnterFrame(sheet, 1f, false))
        val size = Size(300f, 200f)
        assertEquals(Offset(0f, 200f), overlaySlideOffset(OverlayEdge.Bottom, size, 1f, LayoutDirection.Ltr))
        assertEquals(Offset(300f, 0f), overlaySlideOffset(OverlayEdge.End, size, 1f, LayoutDirection.Ltr))
        assertEquals(Offset(-300f, 0f), overlaySlideOffset(OverlayEdge.End, size, 1f, LayoutDirection.Rtl))
        assertEquals(Offset.Zero, overlaySlideOffset(OverlayEdge.Bottom, size, 0f, LayoutDirection.Ltr))
    }

    @Test
    fun fr98_an_anchored_overlay_grows_from_the_side_against_its_anchor() {
        val anchor = IntRect(100, 100, 200, 130)
        assertEquals(TransformOrigin(0f, 0f), anchoredOrigin(anchor, IntRect(100, 130, 260, 300)), "below, from the start")
        assertEquals(TransformOrigin(1f, 0f), anchoredOrigin(anchor, IntRect(40, 130, 200, 300)), "below, from the end")
        assertEquals(TransformOrigin(0f, 1f), anchoredOrigin(anchor, IntRect(100, 0, 260, 100)), "above")
        assertEquals(TransformOrigin(0f, 0.5f), anchoredOrigin(anchor, IntRect(200, 60, 360, 170)), "beside")
    }

    @Test
    fun fr98_removed_overlay_is_drawn_until_its_exit_ends() = runComposeUiTest {
        val connection = show(open = true)
        waitForIdle()
        assertEquals(BLOCK, centre())
        mainClock.autoAdvance = false
        send(connection, Mutation.Remove(OVERLAY))
        onNodeWithTag(dialogTestTag(OVERLAY)).assertDoesNotExist()
        val leaving = centre()
        assertNotEquals(WHITE, leaving, "the dialog the Host removed is still drawn")
        assertTrue(blueOf(leaving) == 0xff && redOf(leaving) < 0xff, "what is drawn is the dialog's own picture: #%08x".format(leaving))
        mainClock.advanceTimeBy(2_000)
        assertEquals(WHITE, centre(), "and it is gone once its exit has run")
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>())
    }

    /** The Host composes a dialog's content only while it is open, so closing removes it too. */
    @Test
    fun fr98_a_closing_batch_that_removes_the_content_leaves_the_full_picture() = runComposeUiTest {
        val connection = show(open = true)
        waitForIdle()
        assertEquals(BLOCK, centre())
        mainClock.autoAdvance = false
        send(
            connection,
            Mutation.SetProp(OVERLAY, PropertyKind.Open, PropertyValue.Bool(false)),
            Mutation.Remove(FILL),
        )
        onNodeWithTag(dialogTestTag(OVERLAY)).assertDoesNotExist()
        val leaving = centre()
        // An empty dialog is a pale surface, whose red is close to the page's.
        assertTrue(blueOf(leaving) == 0xff && redOf(leaving) < 0xc0, "the block is in the picture that leaves: #%08x".format(leaving))
        mainClock.advanceTimeBy(2_000)
        assertEquals(WHITE, centre(), "and it is gone once the exit has run")
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>())
    }

    @Test
    fun fr98_leaving_overlay_takes_no_input() = runComposeUiTest {
        val connection = show(open = true)
        waitForIdle()
        mainClock.autoAdvance = false
        send(connection, Mutation.Remove(OVERLAY))
        assertNotEquals(WHITE, centre(), "the dialog is still on its way out")
        onNodeWithTag(nodeTestTag(BEHIND)).performMouseInput { click(center) }
        mainClock.advanceTimeByFrame()
        assertEquals(
            listOf(HostEvent.Clicked(BEHIND, BEHIND_HANDLER)),
            connection.events.filterIsInstance<HostEvent.Clicked>(),
            "a press where the leaving dialog is drawn goes to the node under it",
        )
    }

    @Test
    fun fr98_reduced_motion_changes_opacity_only() {
        listOf(anchored, sheet).forEach { motion ->
            listOf(0f, 0.3f, 1f).forEach { progress ->
                val entering = overlayEnterFrame(motion, progress, reducedMotion = true)
                assertEquals(OverlayFrame(progress, 1f, 0f), entering, "entering at $progress")
                val leaving = overlayExitFrame(motion, shown = 1f, progress = progress, reducedMotion = true)
                assertEquals(1f, leaving.scale)
                assertEquals(0f, leaving.slide)
                assertEquals(1f - progress, leaving.alpha, 0.0001f)
            }
        }
        DesignSystem.entries.forEach { system ->
            val theme = themed(system)
            val quick = theme.rules.motion.millis(MotionRole.Quick)
            assertTrue(quick > 0, "$system has a quick length to fade over")
            assertEquals(quick, overlayMillis(theme, MotionRole.Emphasized, reducedMotion = true), "$system")
            assertEquals(quick, overlayMillis(theme, MotionRole.Standard, reducedMotion = true), "$system")
        }
    }

    @Test
    fun fr98_a_reduced_dialog_still_fades_in() = runComposeUiTest {
        platformReducedMotion = { true }
        mainClock.autoAdvance = false
        show(open = true)
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        assertTrue(redOf(centre()) > 0x40, "a reduced dialog is not whole inside its first frames")
        mainClock.advanceTimeBy(2_000)
        assertEquals(BLOCK, centre())
    }

    @Test
    fun fr98_reopened_overlay_turns_back() = runComposeUiTest {
        lateinit var leaving: LeavingOverlays
        val theme = themed(DesignSystem.Material3)
        setContent { leaving = rememberLeavingOverlays() }
        waitForIdle()
        mainClock.autoAdvance = false
        val millis = overlayMillis(theme, anchored.exitRole, reducedMotion = false)
        leaving.leave(
            LeavingOverlay(
                key = "menu",
                layer = null,
                scrim = Color.Black,
                placeOnScreen = Offset.Zero,
                size = Size.Zero,
                motion = anchored,
                shown = 1f,
                origin = TransformOrigin.Center,
                edge = null,
                reducedMotion = false,
            ),
            millis,
            theme,
        )
        assertEquals(1, leaving.count)
        mainClock.advanceTimeBy(millis / 2L)
        val shown = leaving.takeBack("menu")
        assertTrue(shown > 0f && shown < 1f, "it comes back from part of the way out, not from nothing: $shown")
        assertEquals(0, leaving.count, "and the leaving picture is let go")
        assertEquals(0f, leaving.takeBack("menu"), "an overlay that is not leaving starts from nothing")
    }

    @Test
    fun fr98_an_overlay_closed_while_opening_leaves_from_where_it_was() {
        val leaving = overlayExitFrame(anchored, shown = 0.5f, progress = 0f, reducedMotion = false)
        assertEquals(overlayEnterFrame(anchored, 0.5f, false), leaving, "the exit starts at the frame the entrance had reached")
        val gone = overlayExitFrame(anchored, shown = 0.5f, progress = 1f, reducedMotion = false)
        assertEquals(0f, gone.alpha)
        assertEquals(0.96f, gone.scale, 0.0001f)
    }

    @Test
    fun fr98_each_design_system_answers_overlay_motion() {
        DesignSystem.entries.forEach { system ->
            val theme = themed(system)
            OverlayKind.entries.forEach { kind ->
                val motion = theme.rules.overlayMotion(kind, theme)
                val enter = overlayMillis(theme, motion.enterRole, reducedMotion = false)
                val exit = overlayMillis(theme, motion.exitRole, reducedMotion = false)
                assertEquals(theme.rules.motion.millis(motion.enterRole), enter, "$system $kind")
                assertTrue(enter > 0 && exit > 0, "$system $kind runs for some time in and out")
                assertEquals(1f, overlayEnterFrame(motion, 1f, false).alpha)
                assertEquals(0f, overlayEnterFrame(motion, 1f, false).slide)
            }
            val menu = theme.rules.overlayMotion(OverlayKind.Anchored, theme)
            assertEquals(theme.rules.motion.millis(MotionRole.Quick), overlayMillis(theme, menu.enterRole, false), "$system")
        }
    }

    @Test
    fun fr98_dismissal_events_do_not_wait_for_the_exit() = runComposeUiTest {
        val connection = show(open = true)
        waitForIdle()
        mainClock.autoAdvance = false
        // The Host closes it. Nothing is sent back for that, during the exit or after it.
        send(connection, Mutation.SetProp(OVERLAY, PropertyKind.Open, PropertyValue.Bool(false)))
        assertNotEquals(WHITE, centre(), "the dialog is on its way out")
        val during = connection.events.toList()
        mainClock.advanceTimeBy(2_000)
        assertEquals(WHITE, centre())
        assertEquals(during, connection.events.toList(), "the end of the exit sends the Host nothing")
    }
}
