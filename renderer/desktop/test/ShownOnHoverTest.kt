package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

private const val PAGE = 1
private const val ROW = 2
private const val ACTION = 3
private const val FRAME = 4
private const val PICTURE = 5
private const val NEXT_ROW = 6
private const val ICON = 9
private val WHITE = Color.White
private val HOVERED = Color(0xFFEEDDCC)
private val STROKE = Color(0xFF336699)

/**
 * A row's action, drawn as an icon and kept at opacity 0 until the pointer is on the row. The
 * action itself paints nothing, so its opacity is the only thing that tells its two states apart.
 */
@OptIn(ExperimentalTestApi::class)
class ShownOnHoverTest {
    private val at = ProtocolModifier.Offset(60f, 0f)
    private val actionSize = ProtocolModifier.RequiredSize(20f, 20f)
    private val click = ProtocolModifier.Clickable(77L)

    private fun MutableList<Mutation>.node(id: Int, widget: WidgetKind, parent: Int, vararg modifiers: ProtocolModifier) {
        add(Mutation.Create(id, widget))
        modifiers.forEachIndexed { index, modifier -> add(Mutation.SetModifier(id, index, modifier)) }
        add(Mutation.Insert(parent, id, -1))
    }

    /** The page with the action at opacity 0, inside [parent] of the row and the page. */
    private fun page(parent: Int): List<Mutation> = buildList {
        val icon = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 24 24\">" +
            "<rect width=\"24\" height=\"24\" fill=\"#336699\"/></svg>"
        add(Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, adaptive = false)))
        add(Mutation.RegisterAsset(ICON, AssetKind.Svg.ordinal + 1, icon.encodeToByteArray()))
        add(Mutation.Create(PAGE, WidgetKind.AbsoluteBox))
        add(Mutation.SetModifier(PAGE, 0, ProtocolModifier.RequiredSize(100f, 60f)))
        add(Mutation.SetModifier(PAGE, 1, ProtocolModifier.Background(Paint.Literal(0xFFFFFFFF.toInt()))))
        node(ROW, WidgetKind.AbsoluteBox, PAGE, ProtocolModifier.Offset(0f, 0f), ProtocolModifier.RequiredSize(100f, 20f), click)
        node(NEXT_ROW, WidgetKind.AbsoluteBox, PAGE, ProtocolModifier.Offset(0f, 20f), ProtocolModifier.RequiredSize(100f, 20f), click)
        node(ACTION, WidgetKind.AbsoluteBox, parent, at, actionSize, ProtocolModifier.Alpha(0f), click)
        node(FRAME, WidgetKind.AbsoluteBox, ACTION, ProtocolModifier.Offset(2f, 2f), ProtocolModifier.RequiredSize(16f, 16f))
        node(PICTURE, WidgetKind.Image, FRAME, ProtocolModifier.Offset(0f, 0f), ProtocolModifier.RequiredSize(16f, 16f))
        add(Mutation.SetProp(PICTURE, PropertyKind.Asset, PropertyValue.Integer(ICON.toLong())))
    }

    /** What the Host sends when the pointer comes onto the row. */
    private fun entered(): List<Mutation> = listOf(
        Mutation.SetModifier(ROW, 2, ProtocolModifier.Background(Paint.Literal(0xFFEEDDCC.toInt()))),
        Mutation.SetModifier(ROW, 3, click),
        Mutation.SetModifier(ACTION, 2, click),
        Mutation.SetModifier(ACTION, 3, ProtocolModifier.Empty),
    )

    /** What it sends when the pointer leaves the row. */
    private fun left(): List<Mutation> = listOf(
        Mutation.SetModifier(ROW, 2, click),
        Mutation.SetModifier(ROW, 3, ProtocolModifier.Empty),
        Mutation.SetModifier(ACTION, 2, ProtocolModifier.Alpha(0f)),
        Mutation.SetModifier(ACTION, 3, click),
    )

    private fun ComposeUiTest.pixels(): PixelMap {
        waitForIdle()
        return onNodeWithTag(nodeTestTag(PAGE)).captureToImage().toPixelMap()
    }

    private fun PixelMap.shows(x: Int, y: Int, color: Color, what: String) {
        val found = this[x, y]
        assertTrue(
            abs(found.red - color.red) < 0.02f && abs(found.green - color.green) < 0.02f &&
                abs(found.blue - color.blue) < 0.02f,
            "$what: expected $color, found $found",
        )
    }

    private fun follows(parent: Int, moved: List<Mutation>, back: List<Mutation>) = runComposeUiTest {
        val connection = FakeHostConnection(page(parent))
        lateinit var host: ComposeRustHost
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                host = rememberComposeRustHost(connection)
                ComposeRustContent(host)
            }
        }
        fun send(mutations: List<Mutation>) {
            connection.scheduleFrame(mutations)
            host.renderFrame(0L)
        }
        pixels().shows(70, 10, WHITE, "hidden at first")
        // Twice, because the second time the action has been drawn before.
        repeat(2) { round ->
            send(moved + entered())
            val on = pixels()
            on.shows(10, 10, HOVERED, "round $round: the row's own ground")
            on.shows(70, 10, STROKE, "round $round: the action of the row under the pointer")
            send(back + left())
            val off = pixels()
            off.shows(10, 10, WHITE, "round $round: the row's ground is gone")
            off.shows(70, 10, WHITE, "round $round: the action is hidden again")
        }
    }

    @Test
    fun fr34_5_an_action_at_opacity_0_is_drawn_once_its_opacity_is_gone() = follows(ROW, emptyList(), emptyList())

    /** The Host may put the faded action over the whole page and the shown one back in its row. */
    @Test
    fun fr34_5_an_action_that_goes_into_its_row_as_it_is_shown_is_drawn() = follows(
        PAGE,
        listOf(Mutation.Move(ROW, ACTION, 0)),
        listOf(Mutation.Move(PAGE, ACTION, 2)),
    )
}
