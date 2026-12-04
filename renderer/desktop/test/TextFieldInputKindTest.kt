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
import dev.darkpyonix.composerust.foundation.textFieldKeyboardType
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
 * anything else Text. A masked field asks for the password keyboard. It is a hint only.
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
    fun fr5_input_kind_maps_each_tag_to_its_keyboard_type() {
        for ((tag, type) in expected) {
            assertEquals(type, textFieldKeyboardType(tag, obscured = false), "tag $tag")
            assertEquals(KeyboardType.Password, textFieldKeyboardType(tag, obscured = true), "masked, tag $tag")
        }
    }

    /** Each field, once it has the keyboard, asks the platform for its own keyboard type. */
    @Test
    fun fr5_input_kind_reaches_the_platform_text_input() = runComposeUiTest {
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

    /** A Number field still takes letters: the kind picks a keyboard and filters nothing. */
    @Test
    fun fr5_input_kind_is_a_hint_not_a_filter() = runComposeUiTest {
        val connection = FakeHostConnection(
            listOf(
                Mutation.Create(1, WidgetKind.Box),
                Mutation.Create(2, WidgetKind.TextField),
                Mutation.SetModifier(2, 0, ProtocolModifier.Size(200f, 40f)),
                Mutation.SetProp(2, PropertyKind.TextFieldInputKind, PropertyValue.Integer(1L)),
                Mutation.SetProp(2, PropertyKind.OnValueChange, PropertyValue.Integer(7L)),
                Mutation.Insert(1, 2, 0),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()

        val field = onNodeWithTag(nodeTestTag(2))
        field.performClick()
        waitForIdle()
        field.performTextInput("12ab")
        waitForIdle()
        field.assertTextEquals("12ab")
        assertEquals("12ab", connection.events.filterIsInstance<HostEvent.TextChanged>().lastOrNull()?.text)
    }
}
