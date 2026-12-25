package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.design.platformUiFamily
import dev.darkpyonix.composerust.design.resolveTheme
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.FontRef
import dev.darkpyonix.composerust.protocol.GenericFamily
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MeasureRecords
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.TYPE_ROLE_NONE
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue


/**
 * A font the application shipped, resolved through a role.
 *
 * Registration and not a name, because a name puts the check that the font exists on the
 * reader's machine, where a missing one is a screen in the wrong typeface with nobody to
 * tell. Per theme and not per node: an application changes what `Display` is made of and
 * every title changes with it.
 *
 * And a font the Host registers as bytes, the way a page's `@font-face` arrives: what it
 * draws, what is reported when it cannot be read or has been let go of, and that letting it
 * go lets go of its bytes. Every face here is a [TinyIconFont], whose glyph is a block as wide
 * as the advance the face gives it, so the width of a line says which face drew it. The icon
 * face draws its glyph one and a half em wide and the Latin face one em, both at `A` and at
 * the private use code point codicon starts at.
 *
 * The criteria every renderer has to meet run from [RegisteredFontTest], which the
 * Kotlin/Native, iOS and web renderers share. The ones here need the test rule's semantics
 * tree, its picture of one node, or the JVM's collector, so only the desktop leg runs them.
 */
@OptIn(ExperimentalTestApi::class)
class FontAssetTest {

    private val shipped = FontFamily.Cursive

    private fun theme(asked: Theme, fontOf: (Int) -> FontFamily? = { null }) = resolveTheme(
        theme = asked,
        platform = HostPlatform.Unknown,
        systemDark = false,
        fontOf = fontOf,
    )

    @Test
    fun fr23_a_role_resolved_to_a_registered_font_is_written_in_it() {
        val asked = Theme(
            DesignSystem.Material3,
            DesignSystem.Material3,
            ColorScheme.Light,
            adaptive = false,
        ).withFont(TypeRole.Display, 4)
        val resolved = theme(asked) { if (it == 4) shipped else null }
        assertSame(shipped, resolved.family(TypeRole.Display))
    }

    @Test
    fun fr23_naming_a_font_for_one_role_leaves_the_others_alone() {
        val asked = Theme(
            DesignSystem.Material3,
            DesignSystem.Material3,
            ColorScheme.Light,
            adaptive = false,
        ).withFont(TypeRole.Display, 4)
        val resolved = theme(asked) { if (it == 4) shipped else null }
        for (role in TypeRole.entries - TypeRole.Display - TypeRole.Mono) {
            assertSame(platformUiFamily, resolved.family(role), "$role changed as well")
        }
    }

    @Test
    fun fr23_an_id_that_names_nothing_leaves_the_role_on_the_system_face() {
        val asked = Theme(
            DesignSystem.Material3,
            DesignSystem.Material3,
            ColorScheme.Light,
            adaptive = false,
        ).withFont(TypeRole.Display, 99)
        assertSame(platformUiFamily, theme(asked).family(TypeRole.Display))
    }

    @Test
    fun fr23_code_stays_monospaced_unless_a_font_was_named_for_it() {
        val plain = Theme(
            DesignSystem.Material3,
            DesignSystem.Material3,
            ColorScheme.Light,
            adaptive = false,
        )
        assertEquals(FontFamily.Monospace, theme(plain).family(TypeRole.Mono))
        val asked = plain.withFont(TypeRole.Mono, 4)
        assertSame(shipped, theme(asked) { shipped }.family(TypeRole.Mono))
    }

    @Test
    fun fr23_a_theme_that_named_no_font_carries_none() {
        val plain = Theme(
            DesignSystem.Material3,
            DesignSystem.Material3,
            ColorScheme.Light,
            adaptive = false,
        )
        assertEquals(emptyMap(), theme(plain).fonts)
        for (role in TypeRole.entries) {
            assertEquals(null, plain.font(role))
        }
    }

    @Test
    fun fr14_platform_ui_family_carries_every_standard_weight() {
        dev.darkpyonix.composerust.design.installPlatformUiFamily()
        val family = platformUiFamily
        if (family is androidx.compose.ui.text.font.FontListFontFamily) {
            val weights = family.fonts.map { it.weight }.toSet()
            assertEquals(
                setOf(
                    androidx.compose.ui.text.font.FontWeight.W100,
                    androidx.compose.ui.text.font.FontWeight.W200,
                    androidx.compose.ui.text.font.FontWeight.W300,
                    androidx.compose.ui.text.font.FontWeight.W400,
                    androidx.compose.ui.text.font.FontWeight.W500,
                    androidx.compose.ui.text.font.FontWeight.W600,
                    androidx.compose.ui.text.font.FontWeight.W700,
                    androidx.compose.ui.text.font.FontWeight.W800,
                    androidx.compose.ui.text.font.FontWeight.W900,
                ),
                weights,
            )
        }
    }

    private val icon = TinyIconFont.build()
    private val latin = TinyIconFont.build(family = "Tiny Latin", advance = 1000)
    private val hangul = TinyIconFont.build(codePoint = 0xAC00, family = "Tiny Hangul")

    private val iconThenLatin = listOf(FontRef.Asset(ICON), FontRef.Asset(LATIN))
    private val noRole = PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong())

    @Test
    fun fr48_registered_icon_font_draws_private_use_glyph() = runComposeUiTest {
        val fonts = listOf(FontRef.Asset(ICON), FontRef.Generic(GenericFamily.SansSerif))
        val connection = FakeHostConnection(
            listOf(register(ICON, icon), lightTheme(), Mutation.Create(COLUMN, WidgetKind.Column)) +
                text(TEXT, ICON_GLYPH, fonts, at = 0) +
                text(SECOND, ICON_GLYPH, listOf(FontRef.Generic(GenericFamily.SansSerif)), at = 1),
        )
        startHost(connection, Density(1f))

        val drawn = drawnLayout(TEXT)
        assertEquals(30f, lineWidth(drawn), "the private use glyph is the icon face's advance")
        assertTrue(drawn.size.height > 0, "the line has a height")
        // The glyph is on screen where the text is: a solid block, its centre and nearly all
        // of its inside in ink.
        val pixels = onNodeWithTag(nodeTestTag(TEXT)).captureToImage().toPixelMap()
        val ink = assertNotNull(widestInk(pixels), "nothing was drawn")
        assertTrue(abs(ink.width - 30) <= 1, "the block is ${ink.width} wide")
        assertTrue(isInk(pixels, ink.left + ink.width / 2, ink.row), "no ink at the block's centre")
        assertTrue(ink.filled >= 0.9f, "the block is ${ink.filled} filled, the icon face's glyph is solid")
        // Without the icon face the same letter is something else.
        assertTrue(abs(lineWidth(drawnLayout(SECOND)) - 30f) >= 0.5f, "sans serif drew the icon block")
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>())
    }

    @Test
    fun fr48_released_font_falls_back_with_protocol_error() = runComposeUiTest {
        val connection = FakeHostConnection(everyTextWidget())
        val host = startHost(connection, Density(1f))
        assertEveryWidgetIn(30, "before the release")
        val (_, before) = measure(MeasureRequests().text(ICON_GLYPH, role = 0, fontSize = SIZE, fonts = iconThenLatin, width = 400f))
        assertEquals(30f, before.single().width)
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>())

        send(host, connection, Mutation.ReleaseAsset(ICON))

        assertEveryWidgetIn(20, "after the release")
        for (node in listOf(TEXT, LABEL, FIELD, EDITOR)) {
            val reports = reportsNaming(connection, node, ICON)
            assertEquals(1, reports.size, "node $node: ${connection.events}")
        }
        // Three requests in one call: the Latin face for each, and one report.
        val requests = MeasureRequests()
        repeat(3) { requests.text(ICON_GLYPH, role = 0, fontSize = SIZE, fonts = iconThenLatin, width = 400f) }
        val (status, after) = measure(requests)
        assertEquals(MeasureRecords.CALL_OK, status)
        after.forEach { assertEquals(20f, it.width, "measured in the next font") }
        runOnIdle { host.renderFrame(0L) }
        waitForIdle()
        assertEquals(1, reportsNaming(connection, 0, ICON).size, "${connection.events}")
        onNodeWithTag(nodeTestTag(TEXT)).assertIsDisplayed()
    }

    @Test
    fun nfr7_garbage_font_bytes_are_a_protocol_error() = runComposeUiTest {
        val garbage = "not a font".encodeToByteArray()
        val truncated = latin.copyOf(latin.size / 2)
        val connection = FakeHostConnection(
            listOf(register(LATIN, latin), register(GARBAGE, garbage), register(TRUNCATED, truncated), lightTheme()) +
                Mutation.Create(COLUMN, WidgetKind.Column) +
                text(TEXT, "A", listOf(FontRef.Asset(GARBAGE), FontRef.Asset(LATIN)), at = 0),
        )
        val host = startHost(connection, Density(1f))
        for (id in listOf(GARBAGE, TRUNCATED)) {
            val refused = connection.events.filterIsInstance<HostEvent.ProtocolError>()
                .filter { it.code == TableError.UNREADABLE_ASSET && "asset $id " in it.message }
            assertEquals(1, refused.size, "asset $id: ${connection.events}")
            assertNull(host.table.assets.asset(id), "asset $id was registered")
        }
        assertEquals(20f, lineWidth(drawnLayout(TEXT)), "the text is in the next font")
        // The cache refuses them on its own, whatever reads the bytes after it.
        val cache = AssetCache()
        for (bytes in listOf(garbage, truncated, ByteArray(0))) {
            val error = assertNotNull(cache.register(GARBAGE, FONT_KIND, bytes))
            assertEquals(TableError.UNREADABLE_ASSET, error.code)
            assertNull(cache.asset(GARBAGE))
        }
    }

    @Test
    fun nfr7_woff_font_bytes_are_a_protocol_error() = runComposeUiTest {
        // A readable font behind the signature of WOFF and of WOFF2: what a Host sends when it
        // forgot to decompress. Skia reads WOFF on some machines; the renderer refuses it on
        // every one, so the same bytes never draw on one and fail on another.
        val woff = "wOFF".encodeToByteArray() + latin.copyOfRange(4, latin.size)
        val woff2 = "wOF2".encodeToByteArray() + latin.copyOfRange(4, latin.size)
        val connection = FakeHostConnection(
            listOf(register(LATIN, latin), register(WOFF, woff), register(WOFF2, woff2), lightTheme()) +
                Mutation.Create(COLUMN, WidgetKind.Column) +
                text(TEXT, "A", listOf(FontRef.Asset(WOFF), FontRef.Asset(LATIN)), at = 0),
        )
        val host = startHost(connection, Density(1f))
        for (id in listOf(WOFF, WOFF2)) {
            val refused = connection.events.filterIsInstance<HostEvent.ProtocolError>()
                .filter { it.code == TableError.UNREADABLE_ASSET && "asset $id " in it.message }
            assertEquals(1, refused.size, "asset $id: ${connection.events}")
            assertTrue("WOFF" in refused.single().message, refused.single().message)
            assertNull(host.table.assets.asset(id), "asset $id was registered")
        }
        assertEquals(20f, lineWidth(drawnLayout(TEXT)), "the text is in the next font")
    }

    @Test
    fun fr48_measure_and_draw_agree_for_registered_font() = runComposeUiTest {
        val variable = TinyIconFont.buildVariable(family = "Tiny Variable")
        val iconOnly = listOf(FontRef.Asset(ICON), FontRef.Generic(GenericFamily.SansSerif))
        val mixed = listOf(FontRef.Asset(LATIN), FontRef.Asset(HANGUL), FontRef.Generic(GenericFamily.SansSerif))
        val heavy = listOf(FontRef.Asset(VARIABLE))
        // The fonts arrive in a batch of their own and no text uses them yet.
        val connection = FakeHostConnection(
            listOf(
                register(ICON, icon),
                register(LATIN, latin),
                register(HANGUL, hangul),
                register(VARIABLE, variable),
                lightTheme(),
                Mutation.Create(COLUMN, WidgetKind.Column),
            ),
        )
        val host = startHost(connection, Density(1.5f))
        fun requests() = MeasureRequests()
            .text(ICON_GLYPH, role = 0, fontSize = SIZE, fonts = iconOnly, width = 400f)
            .text("A가A가", role = 0, fontSize = SIZE, fonts = mixed, width = NARROW)
            .text("A", role = 0, fontSize = SIZE, fontWeight = 700, fonts = heavy, width = 400f)
        val (firstStatus, first) = measure(requests())
        assertEquals(MeasureRecords.CALL_OK, firstStatus)

        send(
            host,
            connection,
            *(
                text(TEXT, ICON_GLYPH, iconOnly, at = 0) +
                    // The mixed line is in a box as narrow as it was measured at, so it wraps.
                    listOf(
                        Mutation.Create(BOX, WidgetKind.Column),
                        Mutation.SetModifier(BOX, 0, ProtocolModifier.Width(NARROW)),
                        Mutation.Insert(COLUMN, BOX, 1),
                    ) +
                    text(SECOND, "A가A가", mixed, at = 0, parent = BOX) +
                    text(THIRD, "A", heavy, at = 2, weight = 700)
                ).toTypedArray(),
        )
        val (_, measured) = measure(requests())
        val cases = listOf(TEXT to "the icon glyph", SECOND to "Latin and Hangul faces, wrapped", THIRD to "the variable face at 700")
        cases.forEachIndexed { index, (node, case) ->
            val drawn = drawnLayout(node)
            assertSameAsDrawn(measured[index], drawn, 1.5f, case)
            assertSameAsDrawn(first[index], drawn, 1.5f, "$case, measured before any text used the font")
        }
        assertTrue(drawnLayout(SECOND).lineCount > 1, "the mixed line wraps")
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>())
    }

    @Test
    fun fr48_a_released_font_lets_go_of_its_bytes() = runComposeUiTest {
        val connection = FakeHostConnection(
            listOf(register(LATIN, latin), lightTheme(), Mutation.Create(COLUMN, WidgetKind.Column)) +
                text(TEXT, ICON_GLYPH, iconThenLatin, at = 0) +
                textField(FIELD, iconThenLatin, at = 1),
        )
        val host = startHost(connection, Density(1f))
        // Registered through a frame, so nothing in the test's Host keeps the array: the
        // batch is gone once it has been applied.
        val bytes = registerThroughAFrame(host, connection)
        assertEquals(30f, lineWidth(drawnLayout(TEXT)), "drawn in the registered face")
        assertEquals(30f, lineWidth(drawnLayout(FIELD)), "typed in the registered face")

        send(host, connection, Mutation.ReleaseAsset(ICON))
        assertEquals(20f, lineWidth(drawnLayout(TEXT)), "the text moved on")

        repeat(20) {
            if (bytes.get() == null) return@repeat
            System.gc()
            Thread.sleep(25)
        }
        assertNull(bytes.get(), "the released font's bytes are still held")
    }

    @Test
    fun fr48_font_cache_follows_asset_identity() = runComposeUiTest {
        val connection = FakeHostConnection(everyTextWidget())
        val host = startHost(connection, Density(1f))
        assertEveryWidgetIn(30, "before the release")
        val count = host.table.assets.size

        // One out and one in, in one batch: as many assets as before.
        send(host, connection, Mutation.ReleaseAsset(ICON), register(UNRELATED, hangul))
        assertEquals(count, host.table.assets.size, "the count did not move")
        assertEveryWidgetIn(20, "after the release")
        for (node in listOf(FIELD, EDITOR)) {
            assertEquals(1, reportsNaming(connection, node, ICON).size, "node $node: ${connection.events}")
        }

        // A face registered again under the released id is what the id names from then on.
        val wide = TinyIconFont.build(family = "Tiny Wide", advance = 2000)
        send(host, connection, register(ICON, wide))
        assertEveryWidgetIn(40, "after a wider face took the id")
    }

    /** Text, a button's label, a field and a code editor, each naming [iconThenLatin]. */
    private fun everyTextWidget(): List<Mutation> =
        listOf(register(ICON, icon), register(LATIN, latin), lightTheme(), Mutation.Create(COLUMN, WidgetKind.Column)) +
            text(TEXT, ICON_GLYPH, iconThenLatin, at = 0) +
            listOf(Mutation.Create(BUTTON, WidgetKind.Button), Mutation.Insert(COLUMN, BUTTON, 1)) +
            text(LABEL, ICON_GLYPH, iconThenLatin, at = 0, parent = BUTTON) +
            textField(FIELD, iconThenLatin, at = 2) +
            codeEditor(EDITOR, iconThenLatin, at = 3)

    private fun ComposeUiTest.assertEveryWidgetIn(width: Int, case: String) {
        for (node in listOf(TEXT, LABEL, FIELD)) {
            assertEquals(width.toFloat(), lineWidth(drawnLayout(node)), "$case: node $node")
        }
        // The editor draws its own lines, so its width is read off its picture.
        val pixels = onNodeWithTag(nodeTestTag(EDITOR)).captureToImage().toPixelMap()
        // Runs as long as the editor is wide are its frame, not a glyph.
        val ink = assertNotNull(widestInk(pixels, shorterThan = 100), "$case: the editor drew nothing")
        assertTrue(abs(ink.width - width) <= 1, "$case: the editor's glyph is ${ink.width} wide, expected $width")
    }

    /** Registers a fresh copy of the icon face as the next frame's batch, and answers a weak hold on it. */
    private fun ComposeUiTest.registerThroughAFrame(
        host: ComposeRustHost,
        connection: FakeHostConnection,
    ): WeakReference<ByteArray> {
        val bytes = TinyIconFont.build()
        connection.scheduleFrame(listOf(register(ICON, bytes)))
        runOnIdle { host.renderFrame(0L) }
        waitForIdle()
        return WeakReference(bytes)
    }

    private fun ComposeUiTest.send(host: ComposeRustHost, connection: FakeHostConnection, vararg mutations: Mutation) {
        connection.scheduleFrame(mutations.toList())
        runOnIdle { host.renderFrame(0L) }
        waitForIdle()
    }

    /** The reports about [node] (0 for the measure call) that name the font asset [assetId]. */
    private fun reportsNaming(connection: FakeHostConnection, node: Int, assetId: Int) =
        connection.events.filterIsInstance<HostEvent.ProtocolError>()
            .filter { it.nodeId == node && "font asset $assetId " in it.message }

    private fun register(id: Int, bytes: ByteArray) = Mutation.RegisterAsset(id, FONT_KIND, bytes)

    private fun lightTheme() = Mutation.SetTheme(
        Theme(
            DesignSystem.Material3,
            DesignSystem.Material3,
            ColorScheme.Light,
            adaptive = false,
            fonts = TypeRole.entries.map { 0 },
        ),
    )

    private fun text(
        id: Int,
        text: String,
        fonts: List<FontRef>,
        at: Int,
        parent: Int = COLUMN,
        weight: Int? = null,
    ): List<Mutation> = buildList {
        add(Mutation.Create(id, WidgetKind.Text))
        add(Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(text)))
        add(Mutation.SetProp(id, noRole.first, noRole.second))
        add(Mutation.SetProp(id, PropertyKind.FontSize, PropertyValue.Float(SIZE)))
        add(Mutation.SetProp(id, PropertyKind.Font, PropertyValue.Bytes(fontBlob(fonts))))
        weight?.let { add(Mutation.SetProp(id, PropertyKind.FontWeight, PropertyValue.Integer(it.toLong()))) }
        add(Mutation.Insert(parent, id, at))
    }

    private fun textField(id: Int, fonts: List<FontRef>, at: Int): List<Mutation> = listOf(
        Mutation.Create(id, WidgetKind.TextField),
        Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(ICON_GLYPH)),
        Mutation.SetProp(id, noRole.first, noRole.second),
        Mutation.SetProp(id, PropertyKind.FontSize, PropertyValue.Float(SIZE)),
        Mutation.SetProp(id, PropertyKind.Font, PropertyValue.Bytes(fontBlob(fonts))),
        // A field that names no letter spacing takes the design system's, and the widths
        // read here are the glyphs' own.
        Mutation.SetProp(id, PropertyKind.LetterSpacing, PropertyValue.Float(0f)),
        Mutation.Insert(COLUMN, id, at),
    )

    private fun codeEditor(id: Int, fonts: List<FontRef>, at: Int): List<Mutation> = listOf(
        Mutation.Create(id, WidgetKind.CodeEditor),
        Mutation.SetModifier(id, 0, ProtocolModifier.Size(200f, 60f)),
        Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(ICON_GLYPH)),
        Mutation.SetProp(id, PropertyKind.LineNumbers, PropertyValue.Bool(false)),
        Mutation.SetProp(id, PropertyKind.FontSize, PropertyValue.Float(SIZE)),
        Mutation.SetProp(id, PropertyKind.Font, PropertyValue.Bytes(fontBlob(fonts))),
        Mutation.Insert(COLUMN, id, at),
    )

    private fun lineWidth(layout: TextLayoutResult): Float = layout.getLineRight(0) - layout.getLineLeft(0)

    /** The widest run of ink in a picture: which row, where it starts, how wide, and how solid its block is. */
    private data class Ink(val row: Int, val left: Int, val width: Int, val filled: Float)

    private fun isInk(pixels: PixelMap, x: Int, y: Int): Boolean {
        val pixel = pixels[x, y]
        return pixel.alpha > 0.5f && pixel.luminance() < 0.3f
    }

    private fun widestInk(pixels: PixelMap, shorterThan: Int = Int.MAX_VALUE): Ink? {
        var best: Ink? = null
        for (y in 0 until pixels.height) {
            var x = 0
            while (x < pixels.width) {
                if (!isInk(pixels, x, y)) {
                    x++
                    continue
                }
                val start = x
                while (x < pixels.width && isInk(pixels, x, y)) x++
                val run = x - start
                if (run < shorterThan && (best == null || run > best.width)) best = Ink(y, start, run, 0f)
            }
        }
        val found = best ?: return null
        // The rows of the block: every row with ink at the run's middle column.
        val middle = found.left + found.width / 2
        val rows = (0 until pixels.height).filter { isInk(pixels, middle, it) }
        val inner = (found.left + 1 until found.left + found.width - 1)
        val inside = if (rows.size > 2) rows.subList(1, rows.size - 1) else rows
        val total = inner.count() * inside.size
        val inked = inside.sumOf { y -> inner.count { x -> isInk(pixels, x, y) } }
        return found.copy(filled = if (total == 0) 0f else inked.toFloat() / total)
    }

    private companion object {
        const val SIZE = 20f
        const val NARROW = 60f
        const val ICON_GLYPH = "\uEA60"
        val FONT_KIND = AssetKind.Font.ordinal + 1

        const val COLUMN = 1
        const val TEXT = 2
        const val SECOND = 3
        const val THIRD = 4
        const val BUTTON = 5
        const val LABEL = 6
        const val FIELD = 7
        const val EDITOR = 8
        const val BOX = 9

        const val ICON = 41
        const val LATIN = 42
        const val HANGUL = 43
        const val VARIABLE = 44
        const val GARBAGE = 45
        const val TRUNCATED = 46
        const val WOFF = 47
        const val WOFF2 = 48
        const val UNRELATED = 49
    }
}

/** The Kotlin side reads the slots; this is the same assignment said from a test. */
private fun Theme.withFont(role: TypeRole, asset: Int): Theme =
    copy(fonts = fonts.toMutableList().also { it[role.ordinal] = asset })
