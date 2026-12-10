@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeViewport
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.SemanticsRole
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout

private const val CONTAINER = "web-haspopup-test"
private const val ROOT = 1
private const val TRIGGER = 2
private const val PLAIN = 3
private const val TRIGGER_NAME = "Sort order"
private const val PLAIN_NAME = "Refresh"

/** The `has_popup` bit of the semantics state word. */
private const val HAS_POPUP = 1 shl 13

private fun button(id: Int, name: String, state: Int): List<Mutation> = listOf(
    Mutation.Create(id, WidgetKind.Button),
    Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(name)),
    Mutation.SetProp(id, PropertyKind.AccessibleName, PropertyValue.Text(name)),
    Mutation.SetModifier(id, 0, ProtocolModifier.Semantics(SemanticsRole.Button, state)),
)

private fun batch(): List<Mutation> = buildList {
    add(Mutation.Create(ROOT, WidgetKind.Column))
    addAll(button(TRIGGER, TRIGGER_NAME, HAS_POPUP))
    addAll(button(PLAIN, PLAIN_NAME, 0))
    add(Mutation.Insert(ROOT, TRIGGER, 0))
    add(Mutation.Insert(ROOT, PLAIN, 1))
}

/**
 * A node the Host marks as opening a popup reaches the browser's accessibility DOM as
 * `aria-haspopup`, and loses it when the Host takes the mark away.
 */
@OptIn(ExperimentalComposeUiApi::class)
class WebAriaHasPopupTest {
    @Test
    fun fr71_web_has_popup_sets_aria_haspopup(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        createViewport()
        val connection = FakeHostConnection(batch())
        val frames = FrameRequestSource()
        try {
            ComposeViewport(CONTAINER) {
                CompositionLocalProvider(LocalFrameRequests provides frames) {
                    ComposeRustContent(rememberComposeRustHost(remember { connection }), Modifier.fillMaxSize())
                }
            }
            withTimeout(10_000) {
                while (!connection.initialized || ariaHasPopup(TRIGGER_NAME) == MISSING_NODE) delay(20)
            }
            // The overlay syncs after the semantics settle, so wait for the attribute itself.
            withTimeout(5_000) {
                while (ariaHasPopup(TRIGGER_NAME) != "true") delay(20)
            }
            assertEquals("true", ariaHasPopup(TRIGGER_NAME), "the popup trigger carries aria-haspopup")
            assertEquals(NO_ATTRIBUTE, ariaHasPopup(PLAIN_NAME), "a plain button carries no aria-haspopup")

            connection.scheduleFrame(
                listOf(Mutation.SetModifier(TRIGGER, 0, ProtocolModifier.Semantics(SemanticsRole.Button, 0))),
            )
            frames.request()
            withTimeout(5_000) {
                while (ariaHasPopup(TRIGGER_NAME) != NO_ATTRIBUTE) delay(20)
            }
            assertEquals(NO_ATTRIBUTE, ariaHasPopup(TRIGGER_NAME), "aria-haspopup goes when the Host clears the bit")
        } finally {
            removeViewport()
        }
        null
    }
}

private const val MISSING_NODE = "<missing node>"
private const val NO_ATTRIBUTE = "<no attribute>"

private fun createViewport(): Unit = js("""{
    const old = document.getElementById('web-haspopup-test');
    if (old) old.remove();
    const container = document.createElement('div');
    container.id = 'web-haspopup-test';
    container.style.width = '800px';
    container.style.height = '600px';
    document.body.appendChild(container);
}""")

/**
 * The `aria-haspopup` of the accessibility overlay's node named [name], or a marker when the
 * node or the attribute is missing.
 */
private fun ariaHasPopup(name: String): String = js("""(() => {
    const shadow = document.getElementById('web-haspopup-test')?.firstElementChild?.firstElementChild?.shadowRoot;
    const node = shadow && Array.from(shadow.querySelectorAll('#cmp_a11y_root [aria-label]'))
        .find((element) => element.getAttribute('aria-label') === name);
    if (!node) return '<missing node>';
    return node.getAttribute('aria-haspopup') ?? '<no attribute>';
})()""")

private fun removeViewport(): Unit = js("document.getElementById('web-haspopup-test')?.remove()")
