@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeViewport
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout

private const val CONTAINER = "web-aria-checked-test"
private const val ROOT = 1

private const val OFF = 2
private const val ON = 3
private const val MIXED = 4
private const val SWITCH_ON = 5
private const val SWITCH_OFF = 6
private const val RADIO_ON = 7
private const val RADIO_OFF = 8

private val NAMES = mapOf(
    OFF to "Unchecked box",
    ON to "Checked box",
    MIXED to "Mixed box",
    SWITCH_ON to "Switch on",
    SWITCH_OFF to "Switch off",
    RADIO_ON to "Radio on",
    RADIO_OFF to "Radio off",
)

private fun toggle(id: Int, kind: WidgetKind, checked: Boolean, indeterminate: Boolean = false): List<Mutation> =
    buildList {
        add(Mutation.Create(id, kind))
        add(Mutation.SetProp(id, PropertyKind.AccessibleName, PropertyValue.Text(NAMES.getValue(id))))
        add(Mutation.SetProp(id, PropertyKind.Checked, PropertyValue.Bool(checked)))
        if (indeterminate) add(Mutation.SetProp(id, PropertyKind.Indeterminate, PropertyValue.Bool(true)))
        // A handler makes the toggle interactive, the way an app's toggle is.
        add(Mutation.SetProp(id, PropertyKind.OnValueChange, PropertyValue.Integer(100L + id)))
    }

private fun batch(): List<Mutation> = buildList {
    add(Mutation.Create(ROOT, WidgetKind.Column))
    addAll(toggle(OFF, WidgetKind.Checkbox, checked = false))
    addAll(toggle(ON, WidgetKind.Checkbox, checked = true))
    addAll(toggle(MIXED, WidgetKind.Checkbox, checked = false, indeterminate = true))
    addAll(toggle(SWITCH_ON, WidgetKind.Switch, checked = true))
    addAll(toggle(SWITCH_OFF, WidgetKind.Switch, checked = false))
    addAll(toggle(RADIO_ON, WidgetKind.RadioButton, checked = true))
    addAll(toggle(RADIO_OFF, WidgetKind.RadioButton, checked = false))
    for ((index, id) in listOf(OFF, ON, MIXED, SWITCH_ON, SWITCH_OFF, RADIO_ON, RADIO_OFF).withIndex()) {
        add(Mutation.Insert(ROOT, id, index))
    }
}

/**
 * A Checkbox, Switch or RadioButton reaches the browser's accessibility DOM with its state as
 * `aria-checked`: `true`, `false`, or `mixed` for a mixed Checkbox, and the attribute follows
 * the state the Host sends next.
 */
@OptIn(ExperimentalComposeUiApi::class)
class WebAriaCheckedTest {
    @Test
    fun fr68_web_checkbox_sets_aria_checked_for_each_state(): Promise<JsAny?> = withToggles { connection, frames ->
        expectChecked(OFF, "false")
        expectChecked(ON, "true")
        expectChecked(MIXED, "mixed")

        // The Host turns the unchecked box on and takes the mixed state away.
        connection.scheduleFrame(
            listOf(
                Mutation.SetProp(OFF, PropertyKind.Checked, PropertyValue.Bool(true)),
                Mutation.SetProp(MIXED, PropertyKind.Indeterminate, PropertyValue.Bool(false)),
            ),
        )
        frames.request()
        expectChecked(OFF, "true")
        expectChecked(MIXED, "false")
    }

    @Test
    fun fr68_web_switch_and_radio_set_aria_checked(): Promise<JsAny?> = withToggles { _, _ ->
        expectChecked(SWITCH_ON, "true")
        expectChecked(SWITCH_OFF, "false")
        expectChecked(RADIO_ON, "true")
        expectChecked(RADIO_OFF, "false")
    }
}

private fun withToggles(
    body: suspend CoroutineScope.(FakeHostConnection, FrameRequestSource) -> Unit,
): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
    createViewport()
    val connection = FakeHostConnection(batch())
    val frames = FrameRequestSource()
    try {
        @OptIn(ExperimentalComposeUiApi::class)
        ComposeViewport(CONTAINER) {
            CompositionLocalProvider(LocalFrameRequests provides frames) {
                ComposeRustContent(rememberComposeRustHost(remember { connection }), Modifier.fillMaxSize())
            }
        }
        withTimeout(10_000) {
            while (!connection.initialized || ariaChecked(NAMES.getValue(OFF)) == MISSING_NODE) delay(20)
        }
        body(connection, frames)
    } finally {
        removeViewport()
    }
    null
}

/** Waits for the overlay, which syncs after the semantics settle, then checks the value. */
private suspend fun expectChecked(id: Int, expected: String) {
    val name = NAMES.getValue(id)
    withTimeout(5_000) {
        while (ariaChecked(name) != expected) delay(20)
    }
    assertEquals(expected, ariaChecked(name), "aria-checked of \"$name\"")
}

private const val MISSING_NODE = "<missing node>"

private fun createViewport(): Unit = js("""{
    const old = document.getElementById('web-aria-checked-test');
    if (old) old.remove();
    const container = document.createElement('div');
    container.id = 'web-aria-checked-test';
    container.style.width = '800px';
    container.style.height = '600px';
    document.body.appendChild(container);
}""")

/**
 * The `aria-checked` of the accessibility overlay's node named [name], or a marker when the
 * node or the attribute is missing.
 */
private fun ariaChecked(name: String): String = js("""(() => {
    const shadow = document.getElementById('web-aria-checked-test')?.firstElementChild?.firstElementChild?.shadowRoot;
    const node = shadow && Array.from(shadow.querySelectorAll('#cmp_a11y_root [aria-label]'))
        .find((element) => element.getAttribute('aria-label') === name);
    if (!node) return '<missing node>';
    return node.getAttribute('aria-checked') ?? '<no attribute>';
})()""")

private fun removeViewport(): Unit = js("document.getElementById('web-aria-checked-test')?.remove()")
