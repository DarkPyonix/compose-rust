package dev.darkpyonix.composerust.test

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** Java's own judgement of the bytes `ProtocolStringTest` refuses, which only the JVM can give. */
class ProtocolStringPlatformTest {
    /**
     * The platform agrees with every judgement of the decoder. If the JDK were to start accepting
     * one of these, the two sides of the boundary would no longer read the same arena the
     * same way, and this is where that shows up rather than in a drawing.
     */
    @Test
    fun nfr7_the_platform_refuses_the_same_bytes_the_decoder_refuses() {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        for ((name, payload) in MALFORMED_UTF8) {
            assertFailsWith<CharacterCodingException>(
                "the platform accepts $name, which the decoder refuses",
            ) {
                decoder.reset().decode(ByteBuffer.wrap(payload))
            }
        }
    }
}
