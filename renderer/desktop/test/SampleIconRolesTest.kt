package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.design.iconGeometry
import dev.darkpyonix.composerust.design.resolveTheme
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.IconRole
import dev.darkpyonix.composerust.protocol.Theme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SampleIconRolesTest {
    @Test
    fun fr16_sample_roles_have_artwork_in_every_system_and_scheme() {
        val roles = listOf(
            IconRole.Lock,
            IconRole.Favorite,
            IconRole.Book,
            IconRole.Play,
            IconRole.Shuffle,
            IconRole.ExpandMore,
            IconRole.Person,
            IconRole.Clock,
            IconRole.Tune,
            IconRole.Chat,
            IconRole.Star,
            IconRole.Bag,
            IconRole.Bell,
            IconRole.Share,
            IconRole.Language,
            IconRole.CompactOverlay,
            IconRole.Calculator,
            IconRole.Refresh,
            IconRole.Delete,
            IconRole.AttachFile,
            IconRole.CalendarToday,
            IconRole.Call,
            IconRole.Camera,
            IconRole.Download,
            IconRole.Edit,
            IconRole.Event,
            IconRole.Error,
            IconRole.FastForward,
            IconRole.FavoriteOff,
            IconRole.Folder,
            IconRole.Help,
            IconRole.Info,
            IconRole.LocationOn,
            IconRole.LockOpen,
            IconRole.Mail,
            IconRole.NotificationsOff,
            IconRole.Pause,
            IconRole.Payment,
            IconRole.Phone,
            IconRole.Print,
            IconRole.Rewind,
            IconRole.SkipNext,
            IconRole.SkipPrevious,
            IconRole.StarHalf,
            IconRole.StarOff,
            IconRole.Stop,
            IconRole.Upload,
            IconRole.Visibility,
            IconRole.VisibilityOff,
            IconRole.VolumeDown,
            IconRole.VolumeMute,
            IconRole.VolumeOff,
            IconRole.VolumeUp,
            IconRole.Warning,
            IconRole.MoreVert,
            IconRole.AccountCircle,
        )
        assertEquals(56, roles.distinct().size)
        for (role in roles) {
            val geometry = iconGeometry(role)
            assertTrue(geometry.strokes.isNotEmpty() || geometry.dots.isNotEmpty(), "$role has no artwork")
            for (system in DesignSystem.entries) {
                for (scheme in listOf(ColorScheme.Light, ColorScheme.Dark)) {
                    val theme = resolveTheme(Theme(system, DesignSystem.Material3, scheme, false), HostPlatform.MacOs, false)
                    val style = theme.rules.icon(role, theme)
                    assertTrue(style.size.value > 0f, "$system $scheme $role has no size")
                    assertTrue(style.strokeWidth.value > 0f, "$system $scheme $role has no stroke")
                }
            }
        }
    }

    /**
     * #1166: each role added for agent-built screens has artwork of its own, not a copy of
     * another role's. `MoreVert` is not `More` and `AccountCircle` is not `Person`.
     */
    @Test
    fun fr16_a2ui_roles_have_their_own_artwork() {
        val added = IconRole.entries.filter { it.ordinal + 1 >= 41 }
        assertEquals(37, added.size)
        for (role in added) {
            for (other in IconRole.entries) {
                if (other == role) continue
                assertNotEquals(iconGeometry(other), iconGeometry(role), "$role is drawn the same as $other")
            }
        }
    }
}
