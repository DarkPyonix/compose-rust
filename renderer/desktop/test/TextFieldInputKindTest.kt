package dev.darkpyonix.composerust.test

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.intl.Locale
import dev.darkpyonix.composerust.foundation.acceptedText
import dev.darkpyonix.composerust.foundation.decimalSeparatorFor
import dev.darkpyonix.composerust.foundation.filterFieldValue
import dev.darkpyonix.composerust.foundation.textFieldKeyboardType
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A TextField's PropertyKind.TextFieldInputKind reaches the platform as Compose's
 * `KeyboardOptions.keyboardType`: 0 Text, 1 Number, 2 Decimal, 3 Phone, 4 Email, 5 Uri, and
 * anything else Text. A masked field asks for the password keyboard. Number and Decimal
 * also filter what the field takes; the other kinds are a hint only.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class TextFieldInputKindTest {
    private val expected = listOf(
        null to KeyboardType.Text,
        0L to KeyboardType.Text,
        1L to KeyboardType.Number,
        2L to KeyboardType.Decimal,
        3L to KeyboardType.Phone,
        4L to KeyboardType.Email,
        5L to KeyboardType.Uri,
        6L to KeyboardType.Text,
        255L to KeyboardType.Text,
    )

    @Test
    fun fr5_1_input_kind_maps_each_tag_to_its_keyboard_type() {
        for ((tag, type) in expected) {
            assertEquals(type, textFieldKeyboardType(tag, obscured = false), "tag $tag")
            assertEquals(KeyboardType.Password, textFieldKeyboardType(tag, obscured = true), "masked, tag $tag")
        }
    }

    /** Each field, once it has the keyboard, asks the platform for its own keyboard type. */
    @Test
    fun fr5_1_input_kind_reaches_the_platform_text_input() = runComposeUiTest {
        val fields = expected.mapIndexed { index, (tag, type) -> Triple(10 + index, tag, type) } +
            Triple(30, 1L, KeyboardType.Password)
        val batch = buildList {
            add(Mutation.Create(1, WidgetKind.Column))
            fields.forEachIndexed { index, (id, tag, _) ->
                add(Mutation.Create(id, WidgetKind.TextField))
                add(Mutation.SetModifier(id, 0, ProtocolModifier.Size(200f, 40f)))
                if (tag != null) add(Mutation.SetProp(id, PropertyKind.TextFieldInputKind, PropertyValue.Integer(tag)))
                if (id == 30) add(Mutation.SetProp(id, PropertyKind.TextFieldObscured, PropertyValue.Bool(true)))
                add(Mutation.Insert(1, id, index))
            }
        }
        var requested: KeyboardType? = null
        setContent {
            InterceptPlatformTextInput(
                interceptor = { request, next ->
                    requested = request.imeOptions.keyboardType
                    next.startInputMethod(request)
                },
            ) {
                ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)))
            }
        }
        waitForIdle()

        for ((id, tag, type) in fields) {
            requested = null
            onNodeWithTag(nodeTestTag(id)).performClick()
            waitForIdle()
            assertEquals(type, requested, "field $id with input kind $tag")
        }
    }

    private fun numberField(tag: Long): List<Mutation> = listOf(
        Mutation.Create(1, WidgetKind.Box),
        Mutation.Create(2, WidgetKind.TextField),
        Mutation.SetModifier(2, 0, ProtocolModifier.Size(200f, 40f)),
        Mutation.SetProp(2, PropertyKind.TextFieldInputKind, PropertyValue.Integer(tag)),
        Mutation.SetProp(2, PropertyKind.OnValueChange, PropertyValue.Integer(7L)),
        Mutation.Insert(1, 2, 0),
    )

    /**
     * A Number field drops what is not a digit, typed or pasted, and a letter alone changes
     * nothing, so the Host hears no TextChanged for it.
     */
    @Test
    fun fr5_1_number_field_rejects_non_digits() = runComposeUiTest {
        val connection = FakeHostConnection(numberField(1L))
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()

        val field = onNodeWithTag(nodeTestTag(2))
        field.performClick()
        waitForIdle()
        field.performTextInput("12")
        waitForIdle()
        val changes = { connection.events.filterIsInstance<HostEvent.TextChanged>() }
        val before = changes().size
        field.performTextInput("a")
        waitForIdle()
        field.assertTextEquals("12")
        assertEquals(before, changes().size, "a rejected letter was reported: ${changes()}")
        field.performTextInput("3")
        waitForIdle()
        field.assertTextEquals("123")
        assertEquals("123", changes().lastOrNull()?.text)

        // A paste arrives as one commit; only its digits stay.
        field.performTextReplacement("")
        field.performTextInput("12a3")
        waitForIdle()
        field.assertTextEquals("123")
        assertEquals("123", changes().lastOrNull()?.text)
    }

    /** A Decimal field takes one separator, and a Number field one leading minus. */
    @Test
    fun fr5_1_decimal_field_takes_one_separator() = runComposeUiTest {
        val connection = FakeHostConnection(numberField(2L))
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()

        val field = onNodeWithTag(nodeTestTag(2))
        field.performClick()
        waitForIdle()
        val separator = decimalSeparatorFor(Locale.current.toLanguageTag())
        field.performTextInput("1${separator}2${separator}3")
        waitForIdle()
        field.assertTextEquals("1${separator}23")
    }

    @Test
    fun fr5_1_number_filter_keeps_digits_a_leading_minus_and_one_separator() {
        assertEquals("123", acceptedText("12a3", 1L, '.'))
        assertEquals("-42", acceptedText("-4-2", 1L, '.'))
        assertEquals("12", acceptedText("1.2", 1L, '.'))
        assertEquals("1.23", acceptedText("1.2.3", 2L, '.'))
        assertEquals("1,23", acceptedText("1,2.3,", 2L, ','))
        assertEquals("12ab", acceptedText("12ab", 0L, '.'), "a Text field takes everything")
        assertEquals("a@b", acceptedText("a@b", 4L, '.'), "an Email field takes everything")
        assertEquals("12ab", acceptedText("12ab", null, '.'))
    }

    @Test
    fun fr5_1_number_filter_keeps_the_caret_beside_its_character() {
        val filtered = filterFieldValue(TextFieldValue("12a3", TextRange(3)), 1L, '.')
        assertEquals("123", filtered.text)
        assertEquals(TextRange(2), filtered.selection)
    }

    @Test
    fun fr5_1_decimal_separator_follows_the_language() {
        assertEquals('.', decimalSeparatorFor("en-US"))
        assertEquals('.', decimalSeparatorFor("ko-KR"))
        assertEquals(',', decimalSeparatorFor("de-DE"))
        assertEquals('.', decimalSeparatorFor("de-CH"))
        assertEquals(',', decimalSeparatorFor("fr"))
        assertEquals(',', decimalSeparatorFor("es-ES"))
        assertEquals('.', decimalSeparatorFor("es-MX"))
        assertEquals(',', decimalSeparatorFor("pt_BR"))
    }

    /** A SetText from the Host into a Number field keeps only its digits. */
    @Test
    fun fr5_1_number_field_filters_set_text() = runComposeUiTest {
        val frames = FrameRequestSource()
        val connection = FakeHostConnection(numberField(1L))
        setContent {
            CompositionLocalProvider(LocalFrameRequests provides frames) {
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        waitForIdle()

        connection.scheduleFrame(listOf(Mutation.SetText(2, "4x2", -1, -1)))
        frames.request()
        waitForIdle()
        onNodeWithTag(nodeTestTag(2)).assertTextEquals("42")
    }

    /** Phone, Email and Uri pick a keyboard and filter nothing. */
    @Test
    fun fr5_1_other_kinds_are_a_hint_not_a_filter() = runComposeUiTest {
        val connection = FakeHostConnection(numberField(4L))
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()

        val field = onNodeWithTag(nodeTestTag(2))
        field.performClick()
        waitForIdle()
        field.performTextInput("a@b.c")
        waitForIdle()
        field.assertTextEquals("a@b.c")
        assertEquals("a@b.c", connection.events.filterIsInstance<HostEvent.TextChanged>().lastOrNull()?.text)
    }
}
