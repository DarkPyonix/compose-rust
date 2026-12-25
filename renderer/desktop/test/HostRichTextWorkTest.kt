package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.design.resolveTheme
import dev.darkpyonix.composerust.foundation.HostRichText
import dev.darkpyonix.composerust.foundation.HostRichTextWork
import dev.darkpyonix.composerust.foundation.textInput
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.FontRef
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.TYPE_ROLE_NONE
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.NodeTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val TEXT = 1
private const val FONT = 51

/**
 * compose-rust #1171: a text composed again with the same input, theme, assets, density and
 * font resolver keeps what it resolved and measured, instead of resolving its input and
 * building paragraph intrinsics on every composition. A change to any of them, or to a font
 * the text is set in arriving, still works it out again.
 */
@OptIn(ExperimentalTestApi::class)
class HostRichTextWorkTest {

    private val dispatcher = EventDispatcher { true }

    private fun theme(scheme: ColorScheme): ResolvedTheme = resolveTheme(
        Theme(DesignSystem.Material3, DesignSystem.Material3, scheme, adaptive = false),
        HostPlatform.MacOs,
        systemDark = false,
    )

    private fun table(vararg props: Pair<PropertyKind, PropertyValue>): NodeTable = NodeTable().apply {
        apply(Mutation.Create(TEXT, WidgetKind.Text))
        apply(Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text("alpha beta")))
        for ((kind, value) in props) apply(Mutation.SetProp(TEXT, kind, value))
    }

    /** What the text has been composed and resolved, counted from here. */
    private class Since {
        private val composed = HostRichTextWork.composed
        private val resolved = HostRichTextWork.resolved
        val compositions get() = HostRichTextWork.composed - composed
        val resolutions get() = HostRichTextWork.resolved - resolved
    }

    /** Composes the text of [table] under state the test changes, and returns that state. */
    private class Stage(initialTheme: ResolvedTheme) {
        var pass by mutableIntStateOf(0)
        var density by mutableStateOf(Density(1f))
        var theme by mutableStateOf(initialTheme)
    }

    private fun ComposeUiTest.stage(table: NodeTable, initialTheme: ResolvedTheme): Stage {
        val stage = Stage(initialTheme)
        val node = table.node(TEXT)!!
        setContent {
            CompositionLocalProvider(LocalDensity provides stage.density) {
                // A different modifier on each pass composes the text again with nothing
                // about its input changed.
                HostRichText(node, Modifier.padding(stage.pass.dp), dispatcher, stage.theme, table.assets)
            }
        }
        waitForIdle()
        return stage
    }

    @Test
    fun fr70_text_composed_again_with_the_same_input_is_not_resolved_again() = runComposeUiTest {
        val table = table()
        val stage = stage(table, theme(ColorScheme.Light))
        val input = table.node(TEXT)!!.textInput()
        val since = Since()

        repeat(3) { pass ->
            runOnIdle { stage.pass = pass + 1 }
            waitForIdle()
        }

        assertTrue(since.compositions >= 3, "control: the text was composed ${since.compositions} times, not again on each pass")
        assertSame(input, table.node(TEXT)!!.textInput(), "control: the text's input changed")
        assertEquals(0, since.resolutions, "the text was resolved again though nothing it is resolved from changed")
    }

    @Test
    fun fr70_text_is_resolved_again_when_its_string_changes() = runComposeUiTest {
        val table = table()
        stage(table, theme(ColorScheme.Light))
        val since = Since()

        runOnIdle { table.apply(Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text("beta alpha"))) }
        waitForIdle()

        assertEquals(1, since.resolutions, "a new string was not resolved again, or was resolved more than once")
    }

    @Test
    fun fr70_text_is_resolved_again_when_the_density_changes() = runComposeUiTest {
        val table = table()
        val stage = stage(table, theme(ColorScheme.Light))
        val since = Since()

        runOnIdle { stage.density = Density(2f) }
        waitForIdle()

        assertEquals(1, since.resolutions, "a new density was not resolved again, or was resolved more than once")
    }

    @Test
    fun fr70_text_is_resolved_again_when_the_theme_changes() = runComposeUiTest {
        val table = table()
        val stage = stage(table, theme(ColorScheme.Light))
        val since = Since()

        runOnIdle { stage.theme = theme(ColorScheme.Dark) }
        waitForIdle()

        assertEquals(1, since.resolutions, "a new theme was not resolved again, or was resolved more than once")
    }

    @Test
    fun fr70_text_is_resolved_again_when_its_font_arrives() = runComposeUiTest {
        // Nothing the text's input is read from changes when the font it names is registered:
        // only the asset cache, which is snapshot state, does.
        val table = table(
            PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong()),
            PropertyKind.Font to PropertyValue.Bytes(fontBlob(listOf(FontRef.Asset(FONT)))),
        )
        stage(table, theme(ColorScheme.Light))
        val input = table.node(TEXT)!!.textInput()
        val since = Since()

        runOnIdle { table.apply(Mutation.RegisterAsset(FONT, AssetKind.Font.ordinal + 1, TabularDigitFont.build())) }
        waitForIdle()

        assertSame(input, table.node(TEXT)!!.textInput(), "control: registering the font changed the text's input")
        assertTrue(since.resolutions >= 1, "the text was not resolved again when the font it is set in arrived")
    }
}
