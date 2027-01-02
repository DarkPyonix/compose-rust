package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import dev.darkpyonix.composerust.design.LocalPlatformFormats
import dev.darkpyonix.composerust.design.PlatformFormats
import dev.darkpyonix.composerust.protocol.ButtonVariant
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.IconRole
import dev.darkpyonix.composerust.protocol.MessageDuration
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.SlotRole
import dev.darkpyonix.composerust.protocol.SpaceRole
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.LocalWindowActions
import dev.darkpyonix.composerust.runtime.WindowActions
import dev.darkpyonix.composerust.runtime.WindowCaption
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.tooling.designShowcaseRecords
import dev.darkpyonix.composerust.tooling.overlayShowcaseRecords
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image

/** The strip a window with modern chrome leaves at its top, as macOS reports it. */
private val CAPTION = WindowCaption(height = 38.dp, buttonsWidth = 78.dp)

/** The page every scene stands on, and the widget a scene acts on. */
private const val PAGE = 1
private const val SUBJECT = 2

/** Longer than any overlay takes to arrive and any tooltip waits, on the test's own clock. */
private const val SETTLED_MILLIS = 3_000L

/** 15 March 2026 and a quarter past two, so a picture does not depend on the day it is made. */
private const val DAY = 20_527L
private const val MINUTE = 14 * 60 + 15L

/** One country's formats, so a picture does not depend on the machine's settings. */
private val FORMATS = PlatformFormats(
    firstDayOfWeek = 1,
    uses24HourClock = true,
    monthNames = listOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December",
    ),
    weekdayInitials = listOf("Su", "Mo", "Tu", "We", "Th", "Fr", "Sa"),
)

/** Something the design system draws: the records of it, the window it is in and what is done to it. */
@OptIn(ExperimentalTestApi::class)
private class Scene(
    val name: String,
    val width: Int,
    val height: Int,
    val caption: WindowCaption = WindowCaption.None,
    val act: ComposeUiTest.() -> Unit = {},
    val records: (Theme) -> List<Mutation>,
)

private fun role(ordinal: Int) = PropertyValue.Integer(ordinal + 1L)

private fun MutableList<Mutation>.node(
    id: Int,
    widget: WidgetKind,
    parent: Int,
    index: Int,
    vararg props: Pair<PropertyKind, PropertyValue>,
) {
    add(Mutation.Create(id, widget))
    for ((kind, value) in props) add(Mutation.SetProp(id, kind, value))
    add(Mutation.Insert(parent, id, index))
}

private fun label(value: String) = PropertyKind.Text to PropertyValue.Text(value)

/** A page that fills the window, in the window's colour, with [content] in it. */
private fun page(content: MutableList<Mutation>.() -> Unit): (Theme) -> List<Mutation> = { theme ->
    buildList {
        add(Mutation.SetTheme(theme))
        add(Mutation.Create(PAGE, WidgetKind.Column))
        add(Mutation.SetModifier(PAGE, 0, ProtocolModifier.FillMaxWidth))
        add(Mutation.SetModifier(PAGE, 1, ProtocolModifier.FillMaxHeight))
        add(Mutation.SetModifier(PAGE, 2, ProtocolModifier.Background(Paint.Role(ColorRole.Background))))
        add(Mutation.SetModifier(PAGE, 3, ProtocolModifier.PaddingRole(SpaceRole.Lg)))
        add(Mutation.SetProp(PAGE, PropertyKind.SpaceRole, role(SpaceRole.Md.ordinal)))
        content()
    }
}

/** Every variant of a button on one row, each [enabled] or not. The first is [SUBJECT]. */
private fun MutableList<Mutation>.buttons(row: Int, index: Int, first: Int, enabled: Boolean) {
    node(
        row, WidgetKind.FlowRow, PAGE, index,
        PropertyKind.HorizontalSpacing to PropertyValue.Float(8f),
        PropertyKind.VerticalSpacing to PropertyValue.Float(8f),
    )
    ButtonVariant.entries.forEachIndexed { at, variant ->
        node(
            first + at, WidgetKind.Button, row, at,
            label(variant.name),
            PropertyKind.Variant to role(variant.ordinal),
            PropertyKind.Enabled to PropertyValue.Bool(enabled),
            PropertyKind.OnClick to PropertyValue.Integer(1L),
        )
    }
}

/** The controls a value is chosen with, at the two ends of what they show. */
private fun MutableList<Mutation>.controls(enabled: Boolean) {
    val handler = PropertyKind.OnValueChange to PropertyValue.Integer(1L)
    val able = PropertyKind.Enabled to PropertyValue.Bool(enabled)
    var id = SUBJECT
    var index = 0
    for (widget in listOf(WidgetKind.Checkbox, WidgetKind.RadioButton, WidgetKind.Switch)) {
        for (checked in listOf(false, true)) {
            node(id++, widget, PAGE, index++, PropertyKind.Checked to PropertyValue.Bool(checked), able, handler)
        }
    }
    node(id++, WidgetKind.Slider, PAGE, index++, PropertyKind.Value to PropertyValue.Float(0.4f), able, handler)
    node(
        id++, WidgetKind.TextField, PAGE, index++,
        label("Typed"), PropertyKind.Placeholder to PropertyValue.Text("Nothing yet"), able,
    )
    node(id++, WidgetKind.TextField, PAGE, index++, PropertyKind.Placeholder to PropertyValue.Text("Nothing yet"), able)
    node(id, WidgetKind.Chip, PAGE, index, label("Chip"), able, PropertyKind.OnClick to PropertyValue.Integer(1L))
}

/** A screen with its destinations on it: a bar, a rail or a sidebar, by the window's width. */
private val NAVIGATION = page {
    node(SUBJECT, WidgetKind.Navigation, PAGE, 0, PropertyKind.SelectedIndex to PropertyValue.Integer(0))
    listOf(IconRole.List to "Inbox", IconRole.Back to "Sent", IconRole.Forward to "Drafts")
        .forEachIndexed { index, (icon, text) ->
            node(10 + index, WidgetKind.NavigationItem, SUBJECT, index, label(text), PropertyKind.Icon to role(icon.ordinal))
        }
    node(20, WidgetKind.Text, SUBJECT, 3, label("The screen beside the destinations."))
}

private val DROPDOWN = page {
    node(SUBJECT, WidgetKind.Dropdown, PAGE, 0, PropertyKind.SelectedIndex to PropertyValue.Integer(1))
    listOf("Red", "Green", "Blue").forEachIndexed { index, text ->
        node(10 + index, WidgetKind.Text, SUBJECT, index, label(text))
    }
}

@OptIn(ExperimentalTestApi::class)
private val SCENES: List<Scene> = listOf(
    // Tall enough for the whole of it: what is past the bottom of the window is not in the picture.
    Scene("showcase", 520, 2100) { designShowcaseRecords(it) },
    Scene("dialog", 520, 420) { overlayShowcaseRecords(it, dialog = true) },
    Scene("menu", 520, 420) { overlayShowcaseRecords(it, dialog = false) },
    // A window that opens with a bar, so the bar takes the caption and its title shares the
    // line of the window's buttons.
    Scene("caption", 520, 200, CAPTION) { theme ->
        buildList {
            add(Mutation.SetTheme(theme))
            add(Mutation.Create(PAGE, WidgetKind.Column))
            add(Mutation.SetModifier(PAGE, 0, ProtocolModifier.FillMaxWidth))
            node(SUBJECT, WidgetKind.TopAppBar, PAGE, 0)
            add(Mutation.SetModifier(SUBJECT, 0, ProtocolModifier.FillMaxWidth))
            node(3, WidgetKind.Text, SUBJECT, 0, label("Inbox"))
            node(4, WidgetKind.Text, PAGE, 1, label("The page under the bar."))
        }
    },
    Scene("buttons", 700, 260, records = page {
        buttons(row = 30, index = 0, first = SUBJECT, enabled = true)
        buttons(row = 31, index = 1, first = 40, enabled = false)
    }),
    Scene("button-hovered", 700, 160, act = {
        onNodeWithTag(nodeTestTag(SUBJECT)).performMouseInput { moveTo(center) }
    }, records = page { buttons(row = 30, index = 0, first = SUBJECT, enabled = true) }),
    Scene("button-pressed", 700, 160, act = {
        onNodeWithTag(nodeTestTag(SUBJECT)).performMouseInput { moveTo(center); press() }
    }, records = page { buttons(row = 30, index = 0, first = SUBJECT, enabled = true) }),
    Scene("controls", 400, 560, records = page { controls(enabled = true) }),
    Scene("controls-disabled", 400, 560, records = page { controls(enabled = false) }),
    Scene("field-focused", 400, 160, act = { onNodeWithTag(nodeTestTag(SUBJECT)).requestFocus() }, records = page {
        node(SUBJECT, WidgetKind.TextField, PAGE, 0, label("Typed"))
    }),
    Scene("progress", 400, 160, records = page {
        node(SUBJECT, WidgetKind.LinearProgressIndicator, PAGE, 0, PropertyKind.Progress to PropertyValue.Float(0.4f))
    }),
    Scene("navigation-compact", 400, 500, records = NAVIGATION),
    Scene("navigation-medium", 700, 500, records = NAVIGATION),
    Scene("navigation-expanded", 1000, 500, records = NAVIGATION),
    Scene("scaffold", 520, 420) { theme ->
        buildList {
            add(Mutation.SetTheme(theme))
            add(Mutation.Create(PAGE, WidgetKind.Scaffold))
            listOf(SlotRole.TopBar, SlotRole.Content, SlotRole.FloatingAction).forEachIndexed { index, slot ->
                node(10 + index, WidgetKind.ScaffoldSlot, PAGE, index, PropertyKind.Slot to role(slot.ordinal))
            }
            node(20, WidgetKind.TopAppBar, 10, 0)
            node(21, WidgetKind.Text, 20, 0, label("Inbox"))
            node(22, WidgetKind.Text, 11, 0, label("The page in the frame."))
            node(
                23, WidgetKind.FloatingAction, 12, 0,
                label("Compose"), PropertyKind.Icon to role(IconRole.Compose.ordinal),
                PropertyKind.OnClick to PropertyValue.Integer(1L),
            )
        }
    },
    Scene("dropdown", 400, 400, records = DROPDOWN),
    Scene("dropdown-open", 400, 400, act = { onNodeWithTag(nodeTestTag(SUBJECT)).performClick() }, records = DROPDOWN),
    Scene("date", 420, 520, records = page {
        node(SUBJECT, WidgetKind.DatePicker, PAGE, 0, PropertyKind.Value to PropertyValue.Integer(DAY))
    }),
    Scene("time", 420, 520, records = page {
        node(SUBJECT, WidgetKind.TimePicker, PAGE, 0, PropertyKind.Value to PropertyValue.Integer(MINUTE))
    }),
    Scene("sheet", 520, 520, records = page {
        node(3, WidgetKind.Text, PAGE, 0, label("The page under the sheet."))
        node(SUBJECT, WidgetKind.Sheet, PAGE, 1, PropertyKind.Open to PropertyValue.Bool(true))
        node(4, WidgetKind.Text, SUBJECT, 0, label("What the sheet holds."))
    }),
    Scene("popover", 420, 300, records = page {
        node(SUBJECT, WidgetKind.Popover, PAGE, 0, PropertyKind.Open to PropertyValue.Bool(true))
        node(3, WidgetKind.Button, SUBJECT, 0, label("Anchor"), PropertyKind.OnClick to PropertyValue.Integer(1L))
        node(4, WidgetKind.Text, SUBJECT, 1, label("What the popover holds."))
    }),
    Scene("tooltip", 420, 200, act = {
        onNodeWithTag(nodeTestTag(3)).performMouseInput { moveTo(center) }
    }, records = page {
        node(SUBJECT, WidgetKind.Tooltip, PAGE, 0, label("Save the document"))
        node(3, WidgetKind.Text, SUBJECT, 0, label("Save"))
    }),
    Scene("message", 520, 300) { theme ->
        page { node(3, WidgetKind.Text, PAGE, 0, label("The page under the message.")) }(theme) +
            Mutation.ShowMessage(1L, "Moved to the archive", "Undo", MessageDuration.Long)
    },
)

/** The widgets no scene has, each with why its picture would say nothing about a design system. */
private val WITHOUT_A_PICTURE: Map<WidgetKind, String> = mapOf(
    WidgetKind.Spacer to "draws nothing",
    WidgetKind.AbsoluteBox to "places its children and draws nothing",
    WidgetKind.LazyColumn to "places its rows and draws what a scroll container draws, which the showcase has",
    WidgetKind.LazyRow to "as LazyColumn",
    WidgetKind.LazyGrid to "as LazyColumn",
    WidgetKind.FileDropTarget to "a box that hears drops",
    WidgetKind.Window to "the platform's window",
    WidgetKind.Image to "the application's picture",
    WidgetKind.Icon to "drawn from the role the navigation scenes name",
    WidgetKind.Canvas to "the application's drawing",
    WidgetKind.NativeView to "the platform's view",
    WidgetKind.WebView to "the platform's view",
    WidgetKind.VideoPlayer to "its controls are the button and the slider",
    WidgetKind.AudioPlayer to "as VideoPlayer",
)

/**
 * A picture of everything a design system draws, under each system, light and dark.
 *
 * Whether two systems look different enough is for an eye: set `DXC_SCREENSHOT_DIR` and the
 * pictures are written there. Whether a change that should not be seen can be seen is for the
 * machine: with `DXC_SCREENSHOT_REFERENCE` naming a folder an earlier run wrote, every picture is
 * compared with the one there and has to have the same pixels. The two runs have to be on one
 * machine, because the fonts are the machine's.
 */
@OptIn(ExperimentalTestApi::class)
class DesignScreenshotTest {
    /** The scene under [theme], one picture for each root: an overlay is a root of its own. */
    private fun pictures(scene: Scene, theme: Theme): List<Bitmap> {
        val pictures = mutableListOf<Bitmap>()
        val connection = FakeHostConnection(scene.records(theme))
        connection.respondWith { HostResponse(result = 1) }
        runDesktopComposeUiTest(scene.width, scene.height) {
            // The clock goes only where it is sent, so a caret and a spinner stand where they
            // stood the last time.
            mainClock.autoAdvance = false
            setContent {
                CompositionLocalProvider(
                    LocalWindowActions provides WindowActions({}, {}, {}),
                    LocalPlatformFormats provides FORMATS,
                    LocalDensity provides Density(1f),
                ) {
                    ComposeRustContent(rememberComposeRustHost(connection), caption = scene.caption)
                }
            }
            mainClock.advanceTimeBy(SETTLED_MILLIS)
            scene.act(this)
            mainClock.advanceTimeBy(SETTLED_MILLIS)
            val roots = onAllNodes(isRoot())
            for (index in roots.fetchSemanticsNodes().indices) {
                pictures += roots[index].captureToImage().asSkiaBitmap()
            }
        }
        return pictures
    }

    private fun Bitmap.pixels(): ByteArray = checkNotNull(readPixels()) { "the picture cannot be read" }

    @Test
    fun fr14_every_widget_a_design_system_draws_has_a_picture() {
        val theme = Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)
        val drawn = SCENES.flatMap { it.records(theme) }.filterIsInstance<Mutation.Create>().map { it.widget }.toSet()
        assertEquals(emptySet(), WITHOUT_A_PICTURE.keys intersect drawn, "a widget with a picture is listed as having none")
        assertEquals(
            emptySet(),
            WidgetKind.entries.toSet() - drawn - WITHOUT_A_PICTURE.keys,
            "a widget is in no scene, and nothing says why",
        )
        assertEquals(SCENES.size, SCENES.map { it.name }.toSet().size, "two scenes write the same file")
    }

    /** A property its widget does not take is dropped, and the picture would be of less than it says. */
    @Test
    fun fr14_every_scene_is_one_the_renderer_takes_whole() {
        val theme = Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)
        for (scene in SCENES) {
            val table = NodeTable()
            scene.records(theme).forEach(table::apply)
            assertEquals(emptyList(), table.drainErrors(), scene.name)
        }
    }

    /** Without this a difference from the reference says nothing. */
    @Test
    fun fr14_a_scene_drawn_twice_is_the_same_picture() {
        val theme = Theme(DesignSystem.LiquidGlass, DesignSystem.LiquidGlass, ColorScheme.Light, false)
        for (scene in SCENES) {
            val first = pictures(scene, theme)
            val second = pictures(scene, theme)
            assertTrue(first.isNotEmpty(), "${scene.name} has no picture")
            assertEquals(first.size, second.size, "${scene.name} has as many roots")
            for (index in first.indices) {
                assertContentEquals(first[index].pixels(), second[index].pixels(), "${scene.name}, root $index")
            }
        }
    }

    /** The scenes that open something show it, or their pictures are of the page alone. */
    @Test
    fun fr14_a_scene_shows_what_it_opens() {
        val theme = Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)
        val closed = SCENES.single { it.name == "dropdown" }
        for (name in listOf("dialog", "menu", "dropdown-open", "sheet", "popover", "tooltip")) {
            val scene = SCENES.single { it.name == name }
            assertTrue(pictures(scene, theme).size > pictures(closed, theme).size, "$name opened nothing")
        }
    }

    @Test
    fun fr14_design_pictures_match_the_reference() {
        val directory = System.getenv("DXC_SCREENSHOT_DIR")?.let(::File) ?: return
        val reference = System.getenv("DXC_SCREENSHOT_REFERENCE")?.let(::File)
        directory.mkdirs()
        val written = mutableSetOf<String>()
        val problems = mutableListOf<String>()
        for (system in DesignSystem.entries) for (scheme in listOf(ColorScheme.Light, ColorScheme.Dark)) {
            for (scene in SCENES) {
                pictures(scene, Theme(system, system, scheme, false)).forEachIndexed { root, bitmap ->
                    val name = "${scene.name}-${system.name}-${scheme.name}-$root.png"
                    val data = Image.makeFromBitmap(bitmap).encodeToData(EncodedImageFormat.PNG)
                        ?: error("$name could not be encoded")
                    File(directory, name).writeBytes(data.bytes)
                    written += name
                    if (reference != null) difference(File(reference, name), data.bytes)?.let { problems += "$name $it" }
                }
            }
        }
        if (reference == null) return
        val expected = reference.list().orEmpty().filter { it.endsWith(".png") }.toSet()
        if (expected.isEmpty()) fail("$reference has no pictures to compare with")
        (expected - written).sorted().mapTo(problems) { "$it is in the reference and was not drawn" }
        if (problems.isNotEmpty()) {
            fail("${problems.size} of ${written.size} pictures differ:\n" + problems.joinToString("\n"))
        }
    }

    /** What is different between the picture in [reference] and [png], or null for nothing. */
    private fun difference(reference: File, png: ByteArray): String? {
        if (!reference.isFile) return "is not in the reference"
        val before = Bitmap.makeFromImage(Image.makeFromEncoded(reference.readBytes()))
        val after = Bitmap.makeFromImage(Image.makeFromEncoded(png))
        if (before.width != after.width || before.height != after.height) {
            return "was ${before.width}x${before.height} and is ${after.width}x${after.height}"
        }
        var count = 0
        var first = ""
        for (y in 0 until after.height) for (x in 0 until after.width) {
            if (before.getColor(x, y) == after.getColor(x, y)) continue
            if (count++ == 0) first = "$x,$y"
        }
        return if (count == 0) null else "differs in $count pixels, the first at $first"
    }
}
