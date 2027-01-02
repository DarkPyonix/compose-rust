package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.foundation.sheetContentTestTag
import dev.darkpyonix.composerust.foundation.sheetHandleTestTag
import dev.darkpyonix.composerust.foundation.sheetScrimTestTag
import dev.darkpyonix.composerust.foundation.sheetTestTag
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.OverlayTokens
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.SpaceRole
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.SystemBars
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.runtime.systemBarsOverride
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val SHEET = 1
private const val TITLE = 2
private const val BODY = 3
private const val LARGE = 2L

/** How thick the handle is, and how long: it lies along a bottom sheet and stands in a side one. */
private val HANDLE_THICKNESS = 4.dp
private val HANDLE_LENGTH = 32.dp

/** The status bar of a phone with a camera in it. */
private val STATUS_BAR = 50.dp

private const val LONG_TITLE =
    "A title far too long for one line of a phone, which an application may well be given by a person who names things"

/**
 * What each design system says about its sheet: the room above and below the handle, null
 * where it draws none, and the padding round the content.
 */
private class SheetMeasures(val handleGap: Dp?, val padding: Dp)

private val MEASURES = mapOf(
    DesignSystem.Material3 to SheetMeasures(22.dp, 24.dp),
    DesignSystem.Cupertino to SheetMeasures(20.dp, 20.dp),
    DesignSystem.Fluent to SheetMeasures(null, 12.dp),
    DesignSystem.Gnome to SheetMeasures(18.dp, 18.dp),
    DesignSystem.Breeze to SheetMeasures(null, 12.dp),
    DesignSystem.Deepin to SheetMeasures(30.dp, 30.dp),
    DesignSystem.LiquidGlass to SheetMeasures(24.dp, 24.dp),
)

private fun assertNear(expected: Dp, actual: Dp, what: String) {
    assertTrue(abs(expected.value - actual.value) <= 1f, "$what: expected $expected, was $actual")
}

/**
 * Where the handle and the first row of a sheet stand. The design system decides both, in
 * every window, and an application that says nothing about them, or pads its own content,
 * gets the same handle.
 */
@OptIn(ExperimentalTestApi::class)
class SheetHandleRoomTest {
    private val frames = FrameRequestSource()

    /** A window [width] by [height] dp, and what the application put on its sheet. */
    private class Case(
        val system: DesignSystem,
        val width: Int = 400,
        val height: Int = 800,
        val title: String? = "Add task",
        val bodyHeight: Float = 200f,
        val padding: List<ProtocolModifier> = emptyList(),
        val tokens: OverlayTokens? = null,
        val maxHeightFraction: Float? = null,
        val detents: Long? = null,
    ) {
        val isSide: Boolean get() = width >= 600
        val name: String
            get() = "$system, ${width}x$height, title ${title?.take(12)}, body $bodyHeight, $padding, " +
                "tokens ${tokens != null}, max height $maxHeightFraction, detents $detents"

        fun batch(): List<Mutation> = buildList {
            add(Mutation.SetTheme(Theme(system, system, ColorScheme.Light, adaptive = false)))
            tokens?.let { add(Mutation.SetOverlayTokens(it)) }
            add(Mutation.Create(SHEET, WidgetKind.Sheet))
            add(Mutation.SetProp(SHEET, PropertyKind.Open, PropertyValue.Bool(true)))
            maxHeightFraction?.let { add(Mutation.SetProp(SHEET, PropertyKind.MaxHeightFraction, PropertyValue.Float(it))) }
            detents?.let { add(Mutation.SetProp(SHEET, PropertyKind.SheetDetents, PropertyValue.Integer(it))) }
            padding.forEachIndexed { index, value -> add(Mutation.SetModifier(SHEET, index, value)) }
            if (title != null) {
                add(Mutation.Create(TITLE, WidgetKind.Text))
                add(Mutation.SetProp(TITLE, PropertyKind.Text, PropertyValue.Text(title)))
                add(Mutation.Insert(SHEET, TITLE, 0))
            }
            add(Mutation.Create(BODY, WidgetKind.Box))
            add(Mutation.SetModifier(BODY, 0, ProtocolModifier.FillMaxWidth))
            add(Mutation.SetModifier(BODY, 1, ProtocolModifier.Height(bodyHeight)))
            add(Mutation.Insert(SHEET, BODY, if (title != null) 1 else 0))
        }
    }

    private class Places(
        val window: DpRect,
        val sheet: DpRect,
        val handle: DpRect?,
        val first: DpRect,
        /** The same two after the content was pushed up, for a sheet whose content scrolls. */
        val handleScrolled: DpRect?,
        val contentScrolled: DpRect?,
    )

    private fun placesOf(case: Case): Places {
        var places: Places? = null
        runDesktopComposeUiTest(case.width, case.height) {
            setContent {
                CompositionLocalProvider(
                    LocalFrameRequests provides frames,
                    LocalDensity provides Density(1f),
                ) {
                    ComposeRustContent(
                        rememberComposeRustHost(FakeHostConnection(case.batch())),
                        Modifier.requiredSize(case.width.dp, case.height.dp),
                    )
                }
            }
            waitForIdle()
            val drawsHandle = onAllNodesWithTag(sheetHandleTestTag(SHEET)).fetchSemanticsNodes().isNotEmpty()
            val scrolls = onAllNodesWithTag(sheetContentTestTag(SHEET)).fetchSemanticsNodes().isNotEmpty()
            val window = onNodeWithTag(sheetScrimTestTag(SHEET)).getBoundsInRoot()
            val sheet = onNodeWithTag(sheetTestTag(SHEET)).getBoundsInRoot()
            val handle = if (drawsHandle) onNodeWithTag(sheetHandleTestTag(SHEET)).getBoundsInRoot() else null
            // Not cut to what shows: in a very short window most of the title does not.
            val first = onNodeWithTag(nodeTestTag(if (case.title != null) TITLE else BODY)).getUnclippedBoundsInRoot()
            if (scrolls) {
                onNodeWithTag(sheetContentTestTag(SHEET)).performTouchInput { swipeUp() }
                waitForIdle()
            }
            places = Places(
                window = window,
                sheet = sheet,
                handle = handle,
                first = first,
                handleScrolled = if (scrolls && drawsHandle) {
                    onNodeWithTag(sheetHandleTestTag(SHEET)).getBoundsInRoot()
                } else {
                    null
                },
                contentScrolled = if (scrolls) onNodeWithTag(sheetContentTestTag(SHEET)).getBoundsInRoot() else null,
            )
        }
        return places!!
    }

    /**
     * The handle is its design system's gap below the sheet's top edge (below [covered],
     * where the system's own strip lies over the sheet) and in the middle of the
     * sheet. The first row is the same gap below the handle, and [own] further, the padding the
     * application put on top of its content. A sheet with no handle starts at [own], or at the
     * design system's padding where the application set none.
     */
    private fun assertRoom(
        case: Case,
        places: Places,
        own: Dp? = null,
        system: Dp = MEASURES.getValue(case.system).padding,
        covered: Dp = 0.dp,
    ) {
        val measures = MEASURES.getValue(case.system)
        val top = places.sheet.top + covered
        val gap = measures.handleGap
        if (gap == null) {
            assertEquals(null, places.handle, "${case.name}: this system draws no handle")
            assertNear(own ?: system, places.first.top - top, "${case.name}: the first row, with no handle above it")
            return
        }
        val handle = assertNotNull(places.handle, "${case.name}: the handle")
        val extent = if (case.isSide) HANDLE_LENGTH else HANDLE_THICKNESS
        assertNear(gap, handle.top - top, "${case.name}: the room above the handle")
        assertNear(extent, handle.bottom - handle.top, "${case.name}: the handle's height")
        assertNear(
            (places.sheet.left + places.sheet.right) / 2,
            (handle.left + handle.right) / 2,
            "${case.name}: the middle of the handle",
        )
        assertNear(gap + extent + gap + (own ?: 0.dp), places.first.top - top, "${case.name}: the first row")
        assertTrue(
            places.first.top - handle.bottom >= gap - 1.dp,
            "${case.name}: the first row is ${places.first.top - handle.bottom} below the handle, less than $gap",
        )
    }

    private fun <T> withSystemBars(bars: SystemBars, block: () -> T): T {
        val previous = systemBarsOverride
        systemBarsOverride = bars
        try {
            return block()
        } finally {
            systemBarsOverride = previous
        }
    }

    /** With nothing said by the application: in a compact, a medium and a wide window, with and without a title. */
    @Test
    fun fr21_sheet_handle_has_its_design_systems_room_at_every_width() {
        for (system in DesignSystem.entries) {
            for (width in listOf(400, 700, 1100)) {
                for (title in listOf("Add task", null)) {
                    val case = Case(system, width = width, title = title)
                    assertRoom(case, placesOf(case))
                }
            }
        }
    }

    /**
     * A padding the application puts on the sheet is its content's. Zero, which is how an
     * application that lays its own rows edge to edge writes it, once put the handle on the
     * sheet's very edge.
     */
    @Test
    fun fr21_sheet_handle_is_not_moved_by_the_applications_padding() {
        val paddings = listOf(
            listOf(ProtocolModifier.Padding(0f)) to 0.dp,
            listOf(ProtocolModifier.PaddingEach(20f, 0f, 20f, 8f)) to 0.dp,
            listOf(ProtocolModifier.PaddingRole(SpaceRole.None)) to 0.dp,
            listOf(ProtocolModifier.Padding(8f)) to 8.dp,
            listOf(ProtocolModifier.Padding(120f)) to 120.dp,
            listOf(ProtocolModifier.Padding(60f), ProtocolModifier.PaddingEach(0f, 60f, 0f, 0f)) to 120.dp,
        )
        for (system in DesignSystem.entries) {
            for (width in listOf(400, 1100)) {
                for ((modifiers, top) in paddings) {
                    val case = Case(system, width = width, padding = modifiers)
                    assertRoom(case, placesOf(case), top)
                }
            }
        }
    }

    /** The theme's own content padding for sheets is the content's as well. */
    @Test
    fun fr21_sheet_handle_is_not_moved_by_the_themes_sheet_padding() {
        for (system in DesignSystem.entries) {
            for (padding in listOf(2, 100)) {
                val case = Case(system, tokens = OverlayTokens(sheetPadding = padding))
                assertRoom(case, placesOf(case), system = padding.dp)
            }
        }
    }

    /**
     * A side sheet is as tall as the window, so its top lies under the status bar. The room
     * above its handle, and above its first row where there is no handle, starts below that.
     */
    @Test
    fun fr21_side_sheet_handle_has_its_room_below_the_status_bar() = withSystemBars(SystemBars(top = STATUS_BAR)) {
        for (system in DesignSystem.entries) {
            for (width in listOf(700, 1100)) {
                val case = Case(system, width = width)
                val places = placesOf(case)
                assertNear(places.window.top, places.sheet.top, "${case.name}: the surface still runs to the top edge")
                assertRoom(case, places, covered = STATUS_BAR)
            }
        }
    }

    /**
     * Fully open, a sheet stops below the status bar, whether its content took it there or its
     * resting height did, so the room above its handle is all there. Partly open it never
     * reaches the strip, and leaves no room for one.
     */
    @Test
    fun fr21_open_sheet_keeps_its_handle_below_the_status_bar() = withSystemBars(SystemBars(top = STATUS_BAR)) {
        for (system in DesignSystem.entries) {
            for (case in listOf(
                Case(system),
                Case(system, detents = LARGE),
                Case(system, maxHeightFraction = 1f, bodyHeight = 2000f),
                Case(system, width = 1100, maxHeightFraction = 1f, bodyHeight = 2000f),
            )) {
                val places = placesOf(case)
                assertTrue(
                    places.sheet.top >= places.window.top + STATUS_BAR - 1.dp,
                    "${case.name}: the sheet starts at ${places.sheet.top}, under the status bar",
                )
                assertRoom(case, places)
            }
        }
    }

    /**
     * Windows and content that are not as drawn: a very narrow window, a very short one, a
     * title of several lines, no title, and content taller than the window, scrolling and not.
     * Once as the design system pads them and once with the application's rows edge to edge.
     */
    @Test
    fun fr21_sheet_handle_keeps_its_room_in_odd_windows_and_with_odd_content() {
        for (system in DesignSystem.entries) {
            for (padding in listOf(emptyList(), listOf(ProtocolModifier.Padding(0f)))) {
                for (case in listOf(
                    Case(system, width = 200, padding = padding),
                    Case(system, height = 200, padding = padding),
                    Case(system, title = LONG_TITLE, padding = padding),
                    Case(system, width = 200, title = LONG_TITLE, padding = padding),
                    Case(system, title = null, bodyHeight = 2000f, padding = padding),
                    Case(system, bodyHeight = 2000f, maxHeightFraction = 0.85f, padding = padding),
                )) {
                    val places = placesOf(case)
                    assertRoom(case, places, if (padding.isEmpty()) null else 0.dp)
                    val content = places.contentScrolled ?: continue
                    assertEquals(places.handle, places.handleScrolled, "${case.name}: the handle scrolled with the content")
                    val handle = places.handleScrolled ?: continue
                    assertTrue(content.top > handle.bottom, "${case.name}: the content scrolled over the handle")
                }
            }
        }
    }
}
