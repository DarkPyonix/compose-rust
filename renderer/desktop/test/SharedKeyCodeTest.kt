package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.foundation.keyName
import dev.darkpyonix.composerust.ui.platform.composeKey
import kotlin.test.Test
import kotlin.test.assertEquals
import org.thisisthepy.compose.window.ModifierKeys

/**
 * Every key reaches the Host with its USB HID usage `code` and its DOM `key` text. Every window
 * hands a key over as AppKit's key code: the macOS window as AppKit wrote it, the X11 and Win32
 * windows translated in the window module. Before the punctuation keys, Caps Lock and the
 * modifiers had a number there, they became `Key.Unknown` and reached the Host with code 0.
 */
class SharedKeyCodeTest {

    /** AppKit key code, HID usage, DOM key text (unshifted, US layout). */
    private val keys = listOf(
        Triple(0x29, 0x33, ";"),
        Triple(0x18, 0x2E, "="),
        Triple(0x2B, 0x36, ","),
        Triple(0x1B, 0x2D, "-"),
        Triple(0x2F, 0x37, "."),
        Triple(0x2C, 0x38, "/"),
        Triple(0x32, 0x35, "`"),
        Triple(0x21, 0x2F, "["),
        Triple(0x2A, 0x31, "\\"),
        Triple(0x1E, 0x30, "]"),
        Triple(0x27, 0x34, "'"),
        Triple(0x72, 0x49, "Insert"),
        Triple(0x39, 0x39, "CapsLock"),
        // The modifiers arrive with their side.
        Triple(ModifierKeys.SHIFT, 0xE1, "Shift"),
        Triple(ModifierKeys.RIGHT_SHIFT, 0xE5, "Shift"),
        Triple(ModifierKeys.CONTROL, 0xE0, "Control"),
        Triple(ModifierKeys.RIGHT_CONTROL, 0xE4, "Control"),
        Triple(ModifierKeys.OPTION, 0xE2, "Alt"),
        Triple(ModifierKeys.RIGHT_OPTION, 0xE6, "Alt"),
        Triple(ModifierKeys.COMMAND, 0xE3, "Meta"),
        Triple(ModifierKeys.RIGHT_COMMAND, 0xE7, "Meta"),
    )

    @Test
    fun fr12_1_punctuation_insert_caps_lock_and_modifiers_have_their_hid_code() {
        val wrong = keys.mapNotNull { (keyCode, code, text) ->
            val name = keyName(composeKey(keyCode), shift = false)
            if (name.code == code && name.text == text) {
                null
            } else {
                "key code 0x%02X: code 0x%02X text \"%s\", expected 0x%02X \"%s\"".format(keyCode, name.code, name.text, code, text)
            }
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun fr12_1_keys_already_mapped_keep_their_code() {
        // Letters, digits, Enter and the arrows were right before; they stay right.
        assertEquals(0x04, keyName(composeKey(0x00), shift = false).code)
        assertEquals(0x27, keyName(composeKey(0x1D), shift = false).code)
        assertEquals(0x28, keyName(composeKey(0x24), shift = false).code)
        assertEquals(0x50, keyName(composeKey(0x7B), shift = false).code)
    }
}
