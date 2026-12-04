package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.design.iconGeometry
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.IconRole
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PaletteEntry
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The roles a standalone icon gained, in tag order from 41. */
private val NEW_ROLES = listOf(
    IconRole.AttachFile, IconRole.CalendarToday, IconRole.Call, IconRole.Camera,
    IconRole.Download, IconRole.Edit, IconRole.Event, IconRole.Error, IconRole.FastForward,
    IconRole.FavoriteOff, IconRole.Folder, IconRole.Help, IconRole.Info, IconRole.LocationOn,
    IconRole.LockOpen, IconRole.Mail, IconRole.NotificationsOff, IconRole.Pause,
    IconRole.Payment, IconRole.Phone, IconRole.Print, IconRole.Rewind, IconRole.SkipNext,
    IconRole.SkipPrevious, IconRole.StarHalf, IconRole.StarOff, IconRole.Stop, IconRole.Upload,
    IconRole.Visibility, IconRole.VisibilityOff, IconRole.VolumeDown, IconRole.VolumeMute,
    IconRole.VolumeOff, IconRole.VolumeUp, IconRole.Warning, IconRole.MoreVertical,
    IconRole.AccountCircle,
)

/**
 * The pairs that mean two things and may still be one glyph in a design system. Every other
 * pair has to come out as different pixels.
 */
private val MAY_SHARE_A_GLYPH = setOf(
    setOf(IconRole.Call, IconRole.Phone),
    setOf(IconRole.Edit, IconRole.Compose),
    setOf(IconRole.VolumeMute, IconRole.VolumeOff),
    setOf(IconRole.Person, IconRole.AccountCircle),
)

private const val PAGE = 1
/**
 * The page behind the icons. A mid grey, not white: Cupertino draws an icon in its dark `label`
 * colour and Gnome in its dark `OnSurface`, and both are pure white, so on a white page a fully
 * drawn icon would read as an empty glyph. No system uses this grey for an icon.
 */
private const val PAGE_GREY = 0xFF808080.toInt()
private const val TINT_LIGHT = 0xFFE8590C.toInt()
private const val TINT_DARK = 0xFF2E7DFF.toInt()
private const val ICON_LIGHT = 0xFF1B5E20.toInt()
private const val ICON_DARK = 0xFFB2FF59.toInt()

/**
 * A window wide enough for every role in one row. The default 1024 pixels holds 42 icons of
 * 24 dp, and a row gives the icons past its edge no width, so they could not be captured.
 */
private const val ROW_WIDTH = 2048
private const val ROW_HEIGHT = 256

private fun tag(role: IconRole) = role.ordinal + 1

/** What the Host registers for a role: its tag as two little-endian bytes. */
private fun roleBytes(role: IconRole) = byteArrayOf((tag(role) and 0xFF).toByte(), (tag(role) shr 8).toByte())

/** Asset ids and node ids that cannot meet the page's. */
private fun assetId(role: IconRole) = 1000 + tag(role)
private fun iconNode(role: IconRole) = 2000 + tag(role)

/** A grey page holding one standalone icon per role, each registered by its role. */
private fun page(roles: List<IconRole>, theme: Theme, extra: (IconRole) -> List<Mutation> = { emptyList() }) =
    buildList {
        add(Mutation.SetTheme(theme))
        add(Mutation.Create(PAGE, WidgetKind.Row))
        add(Mutation.SetModifier(PAGE, 0, ProtocolModifier.Background(Paint.Literal(PAGE_GREY))))
        roles.forEachIndexed { index, role ->
            add(Mutation.RegisterAsset(assetId(role), AssetKind.VectorIcon.ordinal + 1, roleBytes(role)))
            add(Mutation.Create(iconNode(role), WidgetKind.Icon))
            add(Mutation.SetProp(iconNode(role), PropertyKind.Asset, PropertyValue.Integer(assetId(role).toLong())))
            addAll(extra(role))
            add(Mutation.Insert(PAGE, iconNode(role), index))
        }
    }

@OptIn(ExperimentalTestApi::class)
class IconByRoleTest {
    /** Every new role has its own geometry, so no system can draw one as an empty glyph. */
    @Test
    fun fr16_7_every_new_role_has_geometry() {
        assertEquals(37, NEW_ROLES.distinct().size)
        NEW_ROLES.forEachIndexed { index, role -> assertEquals(41 + index, tag(role), "$role keeps its tag") }
        for (role in NEW_ROLES) {
            val geometry = iconGeometry(role)
            assertTrue(
                geometry.strokes.isNotEmpty() || geometry.dots.isNotEmpty() || geometry.fills.isNotEmpty(),
                "$role has no artwork",
            )
        }
    }

    /**
     * Seven systems, light and dark: every new role draws something on the grey page, and
     * no two roles draw the same pixels unless they are one of the pairs allowed to.
     */
    @Test
    fun fr16_7_every_new_role_has_artwork_in_every_system_and_scheme() = runDesktopComposeUiTest(ROW_WIDTH, ROW_HEIGHT) {
        // The new roles, and the old ones a new role could be mistaken for.
        val roles = NEW_ROLES + listOf(
            IconRole.More, IconRole.Favorite, IconRole.Star, IconRole.Lock, IconRole.Bell,
            IconRole.Compose, IconRole.Person, IconRole.Play, IconRole.Clock,
        )
        val themes = DesignSystem.entries.flatMap { system ->
            listOf(ColorScheme.Light, ColorScheme.Dark).map { scheme -> Theme(system, DesignSystem.Material3, scheme, false) }
        }
        val connection = FakeHostConnection(page(roles, themes.first()))
        lateinit var host: dev.darkpyonix.composerust.runtime.ComposeRustHost
        setContent {
            host = rememberComposeRustHost(connection)
            ComposeRustContent(host)
        }
        waitForIdle()
        themes.forEachIndexed { index, theme ->
            if (index > 0) {
                connection.scheduleFrame(listOf(Mutation.SetTheme(theme)))
                host.renderFrame(0L)
                waitForIdle()
            }
            run {
                val system = theme.designSystem
                val scheme = theme.colorScheme
                val label = "$system $scheme"
                assertTrue(
                    connection.events.filterIsInstance<HostEvent.ProtocolError>().isEmpty(),
                    "$label: ${connection.events}",
                )
                val background = onNodeWithTag(nodeTestTag(PAGE)).captureToImage().toAwtImage()
                    .getRGB(0, 0)
                val pictures = roles.associateWith { role ->
                    val image = onNodeWithTag(nodeTestTag(iconNode(role))).captureToImage().toAwtImage()
                    IntArray(image.width * image.height) { image.getRGB(it % image.width, it / image.width) }
                }
                for (role in NEW_ROLES) {
                    val pixels = pictures.getValue(role)
                    assertTrue(pixels.isNotEmpty(), "$label: $role has no size")
                    assertTrue(pixels.any { it != background }, "$label: $role is an empty glyph")
                }
                for (role in NEW_ROLES) {
                    for (other in roles) {
                        if (other == role || setOf(role, other) in MAY_SHARE_A_GLYPH) continue
                        assertTrue(
                            !pictures.getValue(role).contentEquals(pictures.getValue(other)),
                            "$label: $role and $other draw the same pixels",
                        )
                    }
                }
            }
        }
    }

    /** The tint: `color` when given, in the light and the dark scheme, and the icon colour when not. */
    @Test
    fun fr16_7_icon_by_role_takes_the_tint() = runComposeUiTest {
        val palette = listOf(
            PaletteEntry(ColorRole.Primary, dark = false, argb = TINT_LIGHT),
            PaletteEntry(ColorRole.Primary, dark = true, argb = TINT_DARK),
            PaletteEntry(ColorRole.OnSurface, dark = false, argb = ICON_LIGHT),
            PaletteEntry(ColorRole.OnSurface, dark = true, argb = ICON_DARK),
        )
        val primary = (1L shl 32) or (ColorRole.Primary.ordinal + 1).toLong()
        val tinted = IconRole.Stop
        val plain = IconRole.Pause
        fun theme(scheme: ColorScheme) = Theme(DesignSystem.Material3, DesignSystem.Material3, scheme, false, palette = palette)
        val connection = FakeHostConnection(
            page(listOf(tinted, plain), theme(ColorScheme.Light)) { role ->
                if (role == tinted) {
                    listOf(Mutation.SetProp(iconNode(role), PropertyKind.Color, PropertyValue.Integer(primary)))
                } else {
                    emptyList()
                }
            },
        )
        lateinit var host: dev.darkpyonix.composerust.runtime.ComposeRustHost
        setContent {
            // Two pixels to the dp, so a stroke is wide enough to have pixels it covers whole.
            CompositionLocalProvider(LocalDensity provides Density(2f)) {
                host = rememberComposeRustHost(connection)
                ComposeRustContent(host)
            }
        }
        waitForIdle()

        fun colours(role: IconRole): Set<Int> {
            val image = onNodeWithTag(nodeTestTag(iconNode(role))).captureToImage().toAwtImage()
            return buildSet { for (x in 0 until image.width) for (y in 0 until image.height) add(image.getRGB(x, y)) }
        }
        fun check(tint: Int, icon: Int, scheme: String) {
            val strokes = colours(tinted)
            assertTrue(tint in strokes, "$scheme: the tinted icon is drawn in `color`, got ${strokes.map(Integer::toHexString)}")
            assertTrue(icon !in strokes, "$scheme: the tinted icon is not in the icon colour")
            val default = colours(plain)
            assertTrue(icon in default, "$scheme: an icon with no colour takes the icon colour")
            assertTrue(tint !in default, "$scheme: an icon with no colour is not tinted")
        }
        check(TINT_LIGHT, ICON_LIGHT, "light")

        connection.scheduleFrame(listOf(Mutation.SetTheme(theme(ColorScheme.Dark))))
        host.renderFrame(0L)
        waitForIdle()
        check(TINT_DARK, ICON_DARK, "dark")
    }

    /** No name, nothing for assistive technology to read; a name, and it reads that. */
    @Test
    fun fr16_7_standalone_icon_is_decorative_unless_named() = runComposeUiTest {
        val bare = IconRole.Info
        val named = IconRole.Warning
        val connection = FakeHostConnection(
            page(listOf(bare, named), Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)) { role ->
                if (role == named) {
                    listOf(Mutation.SetProp(iconNode(role), PropertyKind.AccessibleName, PropertyValue.Text("Details")))
                } else {
                    emptyList()
                }
            },
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()

        val bareNode = onNodeWithTag(nodeTestTag(iconNode(bare)), useUnmergedTree = true).fetchSemanticsNode()
        assertNull(bareNode.config.getOrNull(SemanticsProperties.ContentDescription), "a bare icon has no description")
        assertNull(bareNode.config.getOrNull(SemanticsProperties.Text), "a bare icon has no text")
        assertNull(bareNode.config.getOrNull(SemanticsProperties.Role), "a bare icon is not announced as an image")

        val namedNode = onNodeWithTag(nodeTestTag(iconNode(named)), useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(
            listOf("Details"),
            namedNode.config.getOrNull(SemanticsProperties.ContentDescription),
            "a named icon is read by its name",
        )
    }

    /** The on state is the filled shape and the off state its outline, as in Material and A2UI. */
    @Test
    fun fr16_7_favorite_and_star_are_filled_and_their_off_roles_are_outlines() {
        for ((on, off) in listOf(IconRole.Favorite to IconRole.FavoriteOff, IconRole.Star to IconRole.StarOff)) {
            val filled = iconGeometry(on)
            val outline = iconGeometry(off)
            assertTrue(filled.fills.isNotEmpty(), "$on is filled")
            assertTrue(outline.fills.isEmpty(), "$off is an outline only")
            assertEquals(filled.strokes, outline.strokes, "$off outlines the shape $on fills")
        }
    }

    /** `More` is three dots in a row; `MoreVertical` is the same three dots stacked. */
    @Test
    fun fr16_7_more_and_more_vertical_differ() {
        val row = iconGeometry(IconRole.More).dots
        val column = iconGeometry(IconRole.MoreVertical).dots
        assertEquals(3, row.size)
        assertEquals(3, column.size)
        assertEquals(1, row.map { it.center.y }.distinct().size, "More's dots share one line")
        assertEquals(3, row.map { it.center.x }.distinct().size, "More's dots run across")
        assertEquals(1, column.map { it.center.x }.distinct().size, "MoreVertical's dots share one column")
        assertEquals(3, column.map { it.center.y }.distinct().size, "MoreVertical's dots run down")
        assertNotEquals(row, column)
    }
}
