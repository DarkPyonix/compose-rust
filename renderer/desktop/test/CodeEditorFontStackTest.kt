package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.code.CodeEditorPath
import dev.darkpyonix.composerust.foundation.code.defaultCodeEditorPath
import dev.darkpyonix.composerust.foundation.code.installDrawnCodeEditor
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.FontRef
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A code editor set in the font stack its type role has in the theme, in both ways the editor
 * is drawn. An application that ships its code face gives it to the role and nothing to the
 * editor, so the editor has to find the stack, as a `Text` in the role does.
 *
 * The faces are [TinyIconFont]'s, one letter each: a block no installed font draws. The
 * picture expected is that of an editor given the same faces as its own font list.
 */
@OptIn(ExperimentalTestApi::class)
class CodeEditorFontStackTest {
    private val ga = TinyIconFont.build(codePoint = 0xAC00, family = "Tiny First", advance = 1500)
    private val ttom = TinyIconFont.build(codePoint = 0xB620, family = "Tiny Second", advance = 1000)
    private val one = TinyIconFont.build(codePoint = '1'.code, family = "Tiny One", advance = 1500)

    @AfterTest
    fun windowedPath() {
        defaultCodeEditorPath = CodeEditorPath.Windowed
    }

    /** Runs [body] with each way of drawing chosen. It opens its screens one after another, never one in another. */
    private fun onEachPath(body: (CodeEditorPath) -> Unit) {
        installDrawnCodeEditor()
        for (path in listOf(CodeEditorPath.Windowed, CodeEditorPath.Drawn)) {
            defaultCodeEditorPath = path
            body(path)
        }
    }

    private fun font(id: Int, bytes: ByteArray) = Mutation.RegisterAsset(id, AssetKind.Font.ordinal + 1, bytes)

    /** A stack of one face a family; a lazy one's bytes are still on the Host. */
    private fun stack(vararg families: Pair<Int, Boolean>): Mutation {
        val out = ByteBuffer.allocate(12 + 12 * families.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("CRFS".encodeToByteArray()).putInt(2).putInt(families.size)
        for ((face, lazy) in families) out.putInt(if (lazy) 4 else 1).putInt(1).putInt(face)
        return font(STACK, out.array())
    }

    private fun theme(mono: Int) = Mutation.SetTheme(
        Theme(
            DesignSystem.Material3,
            DesignSystem.Material3,
            ColorScheme.Light,
            adaptive = false,
            fonts = TypeRole.entries.map { if (it == TypeRole.Mono) mono else 0 },
        ),
    )

    private fun editor(text: String, vararg fonts: Int): List<Mutation> = buildList {
        add(Mutation.Create(EDITOR, WidgetKind.CodeEditor))
        add(Mutation.SetModifier(EDITOR, 0, ProtocolModifier.Size(300f, 100f)))
        add(Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text(text)))
        add(Mutation.SetProp(EDITOR, PropertyKind.FontSize, PropertyValue.Float(20f)))
        if (fonts.isNotEmpty()) {
            val list = fontBlob(fonts.map { FontRef.Asset(it) })
            add(Mutation.SetProp(EDITOR, PropertyKind.Font, PropertyValue.Bytes(list)))
        }
    }

    private fun FakeHostConnection.wanted(): List<Int> =
        events.filterIsInstance<HostEvent.AssetWanted>().map { it.assetId }

    private fun ComposeUiTest.picture(): PixelMap = onRoot().captureToImage().toPixelMap()

    private fun differing(a: PixelMap, b: PixelMap): Int {
        assertEquals(a.width to a.height, b.width to b.height)
        var count = 0
        for (y in 0 until a.height) for (x in 0 until a.width) if (a[x, y] != b[x, y]) count++
        return count
    }

    /** What an editor given [faces] as its own font list draws [text] as. */
    private fun ownListPicture(text: String, vararg faces: Pair<Int, ByteArray>): PixelMap {
        lateinit var picture: PixelMap
        runComposeUiTest {
            val ids = faces.map { it.first }.toIntArray()
            startHost(
                FakeHostConnection(faces.map { font(it.first, it.second) } + theme(0) + editor(text, *ids)),
                Density(1f),
            )
            picture = picture()
        }
        return picture
    }

    /**
     * The face is asked for once and the window waits for it; when it arrives, the lines laid
     * out before are laid out again in it, with no input.
     */
    @Test
    fun fr48_4_a_code_editor_asks_for_its_roles_lazy_face_and_is_drawn_in_it() = onEachPath { path ->
        val expected = ownListPicture(COVERED, FIRST to ga)
        runComposeUiTest {
            mainClock.autoAdvance = false
            val connection = FakeHostConnection(listOf(stack(FIRST to true), theme(STACK)) + editor(COVERED))
            val host = startHost(connection, Density(1f))
            repeat(3) { mainClock.advanceTimeByFrame() }
            assertEquals(listOf(FIRST), connection.wanted(), "$path: the face of the code role")
            assertTrue(host.table.assets.holdingFrame, "$path: the window does not wait for the face")

            runOnIdle {
                connection.scheduleFrame(listOf(font(FIRST, ga)))
                host.renderFrame(0L)
            }
            repeat(3) { mainClock.advanceTimeByFrame() }
            assertTrue(!host.table.assets.holdingFrame, "$path: still waiting after the face arrived")
            assertEquals(0, differing(expected, picture()), "$path: pixels not in the face")
            assertEquals(listOf(FIRST), connection.wanted(), "$path: asked for once")
        }
    }

    /** With no letter in the document there is still a line number to set. */
    @Test
    fun fr48_4_an_empty_code_editor_asks_for_the_face_of_its_line_number() = onEachPath { path ->
        runComposeUiTest {
            mainClock.autoAdvance = false
            val connection = FakeHostConnection(listOf(stack(FIRST to true), theme(STACK)) + editor(""))
            val host = startHost(connection, Density(1f))
            repeat(3) { mainClock.advanceTimeByFrame() }
            assertEquals(listOf(FIRST), connection.wanted(), "$path")
            assertTrue(host.table.assets.holdingFrame, "$path: the line number was drawn in another face")
        }
    }

    /** A letter the first family lacks is the next family's, not one of the machine's. */
    @Test
    fun fr52_a_code_editor_takes_a_missing_letter_from_the_next_family() = onEachPath { path ->
        val expected = ownListPicture(TEXT, FIRST to ga, SECOND to ttom)
        val firstOnly = ownListPicture(TEXT, FIRST to ga)
        val faces = listOf(font(FIRST, ga), font(SECOND, ttom))
        runComposeUiTest {
            startHost(
                FakeHostConnection(faces + stack(FIRST to false, SECOND to false) + theme(STACK) + editor(TEXT)),
                Density(1f),
            )
            val drawn = picture()
            assertEquals(0, differing(expected, drawn), "$path: pixels not in the stack's faces")
            // The second face shows: without it the picture is another one.
            assertTrue(differing(firstOnly, drawn) > 0, "$path: the second family changes nothing")
        }
    }

    /** The line numbers are in the stack as well: the second family is the one with a `1`. */
    @Test
    fun fr52_line_numbers_take_a_missing_digit_from_the_next_family() = onEachPath { path ->
        val firstOnly = ownListPicture("", FIRST to ga)
        val faces = listOf(font(FIRST, ga), font(SECOND, one))
        runComposeUiTest {
            val connection = FakeHostConnection(
                faces + stack(FIRST to false, SECOND to false) + theme(STACK) + editor(""),
            )
            startHost(connection, Density(1f))
            val drawn = picture()
            assertTrue(
                differing(firstOnly, drawn) > 0,
                "$path: the line number is not in the family that has its digit",
            )
        }
    }

    private companion object {
        const val EDITOR = 2
        const val FIRST = 61
        const val SECOND = 62
        const val STACK = 63

        /** Letters the first face has, and letters only the second has. */
        const val COVERED = "\uAC00\uAC00\n\uAC00"
        const val TEXT = "\uAC00\uB620\n\uB620\uAC00"
    }
}
