package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import kotlin.test.Test
import kotlin.test.assertEquals

private const val INDICATOR = 1

/**
 * A window asks for a frame for as long as anything in it waits for one, so a progress
 * indicator that only shows a value must wait for none (FR-15).
 */
class ProgressAtRestTest {

    private fun rests(system: DesignSystem, determinate: Boolean, circular: Boolean) = withTextScene(
        FakeHostConnection(
            listOf(
                Mutation.SetTheme(Theme(system, system, ColorScheme.Light, false)),
                Mutation.Create(INDICATOR, WidgetKind.ProgressIndicator),
                Mutation.SetProp(INDICATOR, PropertyKind.Determinate, PropertyValue.Bool(determinate)),
                Mutation.SetProp(INDICATOR, PropertyKind.Circular, PropertyValue.Bool(circular)),
                Mutation.SetProp(INDICATOR, PropertyKind.Value, PropertyValue.Float(0.4f)),
            ),
        ),
    ) { it.atRest }

    private fun restless(determinate: Boolean): List<String> =
        DesignSystem.entries.flatMap { system ->
            listOf(true, false).filterNot { circular -> rests(system, determinate, circular) }
                .map { circular -> "$system ${if (circular) "ring" else "bar"}" }
        }

    @Test
    fun fr15_a_progress_indicator_that_shows_a_value_asks_for_no_frame() {
        assertEquals(emptyList(), restless(determinate = true), "these go on asking for frames")
    }

    /** The other way round, so that the test above cannot pass by never seeing a transition. */
    @Test
    fun fr15_a_progress_indicator_without_a_value_keeps_moving_in_every_system() {
        assertEquals(DesignSystem.entries.size * 2, restless(determinate = false).size)
    }
}
