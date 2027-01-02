@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ContextMenuRepresentation
import androidx.compose.foundation.ContextMenuState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.platform.asAwtTransferable
import androidx.compose.ui.text.AnnotatedString
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection

/** One entry of a text menu, as a test reads it: what it says and whether it can be chosen. */
internal data class TextMenuEntry(val label: String, val enabled: Boolean)

/**
 * A text menu that is never drawn. [choose] is given the entries it would have shown and
 * answers with the index of the one to choose, or -1 to dismiss the menu.
 */
internal class ScriptedTextMenu(
    private val choose: (List<TextMenuEntry>) -> Int,
) : ContextMenuRepresentation {
    @Composable
    override fun Representation(state: ContextMenuState, items: () -> List<ContextMenuItem>) {
        val status = state.status
        if (status !is ContextMenuState.Status.Open) return
        LaunchedEffect(status) {
            val offered = items()
            val chosen = choose(offered.map { TextMenuEntry(it.label, it.enabled) })
            state.status = ContextMenuState.Status.Closed
            offered.getOrNull(chosen)?.takeIf { it.enabled }?.onClick?.invoke()
        }
    }
}

/**
 * A clipboard held in the test, so nothing touches the machine's. Compose on the JVM asks for
 * the toolkit's clipboard type to learn whether there is text to paste; the class is the data
 * transfer one, which needs no display. [text] is what it holds, and null or an empty text is
 * nothing to paste.
 */
internal class HeldClipboard(var text: String? = null) : Clipboard {
    private val held = object : java.awt.datatransfer.Clipboard("test") {
        private fun contents() = text?.takeIf { it.isNotEmpty() }?.let(::StringSelection)
        override fun getContents(requestor: Any?) = contents()
        override fun getAvailableDataFlavors(): Array<DataFlavor> =
            if (contents() == null) emptyArray() else arrayOf(DataFlavor.stringFlavor)
        override fun isDataFlavorAvailable(flavor: DataFlavor): Boolean =
            flavor == DataFlavor.stringFlavor && contents() != null
    }

    override val nativeClipboard: NativeClipboard get() = held

    override suspend fun getClipEntry(): ClipEntry? = held.getContents(null)?.let(::ClipEntry)

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        text = clipEntry?.asAwtTransferable?.getTransferData(DataFlavor.stringFlavor) as? String
    }

    /** The same text through the older interface, which a text field still reads. */
    @Suppress("DEPRECATION")
    val manager: ClipboardManager = object : ClipboardManager {
        override fun getText(): AnnotatedString? = text?.takeIf { it.isNotEmpty() }?.let(::AnnotatedString)
        override fun setText(annotatedString: AnnotatedString) {
            text = annotatedString.text
        }
    }
}
