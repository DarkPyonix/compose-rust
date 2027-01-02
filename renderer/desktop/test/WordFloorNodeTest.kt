package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.WordFloorNodes
import dev.darkpyonix.composerust.foundation.wordFloorModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.protocol.WordBreak
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

private const val TEXT = 1

/**
 * compose-rust #1171: the node that keeps a text no narrower than its longest word is kept
 * across recompositions that hand it the same width, rather than rebuilt and re-measured on
 * each one, and a text that can never be wider than its room gets no clipping node at all.
 */
@OptIn(ExperimentalTestApi::class)
class WordFloorNodeTest {

    @Test
    fun fr70_word_floor_elements_compare_by_width_and_choice() {
        assertEquals(wordFloorModifier(120, keepWords = true), wordFloorModifier(120, keepWords = true))
        assertEquals(wordFloorModifier(120, keepWords = false), wordFloorModifier(120, keepWords = false))
        assertNotEquals(wordFloorModifier(120, keepWords = true), wordFloorModifier(121, keepWords = true))
        assertNotEquals(wordFloorModifier(120, keepWords = true), wordFloorModifier(120, keepWords = false))
    }

    @Test
    fun fr70_word_floor_node_is_kept_when_a_recomposition_hands_the_same_width() = runComposeUiTest {
        // The same words in another order: the text recomposes, its longest word does not change.
        val connection = FakeHostConnection(
            listOf(
                Mutation.Create(TEXT, WidgetKind.Text),
                Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text("alpha beta")),
            ),
        )
        lateinit var host: ComposeRustHost
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                host = rememberComposeRustHost(connection)
                ComposeRustContent(host)
            }
        }
        waitForIdle()
        val attached = WordFloorNodes.attached
        val clipping = WordFloorNodes.clipping
        val updated = WordFloorNodes.updated

        connection.scheduleFrame(listOf(Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text("beta alpha"))))
        host.renderFrame(0L)
        waitForIdle()

        val shown = onNodeWithTag(nodeTestTag(TEXT)).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        assertEquals("beta alpha", shown, "control: the text did not recompose with the new string")
        assertEquals(attached, WordFloorNodes.attached, "the recomposition built a new word floor node")
        assertEquals(clipping, WordFloorNodes.clipping, "the recomposition built a new clipping node")
        assertEquals(updated, WordFloorNodes.updated, "the same width was handed to the node as a change")
    }

    @Test
    fun fr70_text_that_breaks_anywhere_gets_no_clipping_node() = runComposeUiTest {
        val clipping = WordFloorNodes.clipping
        val attached = WordFloorNodes.attached
        val connection = FakeHostConnection(
            listOf(
                Mutation.Create(TEXT, WidgetKind.Text),
                Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text("명령마다 확인")),
                Mutation.SetProp(TEXT, PropertyKind.WordBreak, PropertyValue.Integer(WordBreak.Normal.ordinal + 1L)),
            ),
        )
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        waitForIdle()
        assertEquals(attached + 1, WordFloorNodes.attached, "control: the text has one word floor node")
        assertEquals(clipping, WordFloorNodes.clipping, "a text that is never widened was given a clipping node")
    }
}
