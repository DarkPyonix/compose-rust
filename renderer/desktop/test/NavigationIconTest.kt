package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.IconRole
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals

private const val NAVIGATION = 1
private const val CHOSEN = 2
private const val DESTINATION = 3
private const val SCREEN = 4

/** The roles the sample references asked for, and the bin added after them. */
private val SAMPLE_ROLES = IconRole.entries.subList(IconRole.Lock.ordinal, IconRole.Delete.ordinal + 1)

/** What a navigation destination draws for the role it names. */
@OptIn(ExperimentalTestApi::class)
class NavigationIconTest {
    /**
     * Two destinations in a drawer; the second, which is not the chosen one, wears [role]. Its
     * name is the same for every role, so only the glyph can tell two pictures apart.
     */
    private fun batch(system: DesignSystem, role: IconRole) = buildList {
        add(Mutation.SetTheme(Theme(system, system, ColorScheme.Light, adaptive = false)))
        add(Mutation.Create(NAVIGATION, WidgetKind.Navigation))
        add(Mutation.SetProp(NAVIGATION, PropertyKind.SelectedIndex, PropertyValue.Integer(0)))
        listOf(CHOSEN to IconRole.Home, DESTINATION to role).forEachIndexed { index, (id, icon) ->
            add(Mutation.Create(id, WidgetKind.NavigationItem))
            add(Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text("Place")))
            add(Mutation.SetProp(id, PropertyKind.Icon, PropertyValue.Integer(icon.ordinal + 1L)))
            add(Mutation.SetProp(id, PropertyKind.OnClick, PropertyValue.Integer(id.toLong())))
            add(Mutation.Insert(NAVIGATION, id, index))
        }
        add(Mutation.Create(SCREEN, WidgetKind.Column))
        add(Mutation.Insert(NAVIGATION, SCREEN, 2))
    }

    private fun picture(system: DesignSystem, role: IconRole): List<Int> {
        var pixels = emptyList<Int>()
        runDesktopComposeUiTest(1200, 400) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    // With no size of its own the content is as wide as what it holds, and a
                    // system that puts its sidebar away in a narrow window holds next to nothing.
                    ComposeRustContent(
                        rememberComposeRustHost(FakeHostConnection(batch(system, role))),
                        Modifier.requiredSize(1200.dp, 400.dp),
                    )
                }
            }
            waitForIdle()
            val image = onNodeWithTag(nodeTestTag(DESTINATION), useUnmergedTree = true).captureToImage().toAwtImage()
            pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width).toList()
        }
        return pixels
    }

    @Test
    fun fr16_sample_roles_draw_their_own_glyph_in_a_navigation_item() {
        assertEquals(19, SAMPLE_ROLES.size, "$SAMPLE_ROLES")
        for (system in DesignSystem.entries) {
            val seen = HashMap<List<Int>, IconRole>()
            for (role in SAMPLE_ROLES) {
                // A role with no glyph and a role with another's both end up here.
                assertEquals(null, seen.put(picture(system, role), role), "$system draws $role as it draws another role")
            }
        }
    }
}
