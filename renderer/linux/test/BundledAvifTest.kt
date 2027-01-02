@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.NO_AVIF_DECODER
import dev.darkpyonix.composerust.ui.node.bundledAvifDecoder
import dev.darkpyonix.composerust.ui.node.platformAvifDecoder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.ui.node.installNativeAvif
import renderer_avif.dxc_avif_has_bundled

/** `compose-rust/tests/fixtures/images/quad.avif` and `quad.png`: red, green, blue, white squares. */
@OptIn(ExperimentalEncodingApi::class)
private val AVIF: ByteArray = Base64.decode(
        "AAAAIGZ0eXBhdmlmAAAAAGF2aWZtaWYxbWlhZk1BMUIAAAD5bWV0YQAAAAAAAAAvaGRscgAAAAAAAAAAcGljdAAA" +
        "AAAAAAAAAAAAAFBpY3R1cmVIYW5kbGVyAAAAAA5waXRtAAAAAAABAAAAHmlsb2MAAAAARAAAAQABAAAAAQAAASEA" +
        "AABYAAAAKGlpbmYAAAAAAAEAAAAaaW5mZQIAAAAAAQAAYXYwMUNvbG9yAAAAAGppcHJwAAAAS2lwY28AAAAUaXNw" +
        "ZQAAAAAAAAAQAAAAEAAAABBwaXhpAAAAAAMICAgAAAAMYXYxQ4EADAAAAAATY29scm5jbHgAAgACAAIAAAAAF2lw" +
        "bWEAAAAAAAAAAQABBAECgwQAAABgbWRhdAoKAgAABUz/xq+QBDJKEACCgAAAAAEAv9YxSl7SG+w1D8XtmnXtMniv" +
        "0c2vA97KxUNCTBcR9f/lPcEQvY0iYFrEUtr5ugYPi7Yaut/RXRI9WZMvJ9bs6yA=",
)

@OptIn(ExperimentalEncodingApi::class)
private val PNG: ByteArray = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAABAAAAAQCAIAAACQkWg2AAAAH0lEQVR42mP4z8CAFTH8JxGNaqBIAy4ZXGBUA000" +
        "AAA7Tn6QjZ9E4gAAAABJRU5ErkJggg==",
)

private const val AVIF_TAG = 10
private const val PNG_TAG = 1

/** The colour at the middle of each 8 by 8 square. */
private fun Asset.quadrants(): List<Color> = assertIs<Asset.Raster>(this).bitmap.toPixelMap().let { map ->
    listOf(map[4, 4], map[12, 4], map[4, 12], map[12, 12])
}

/** AVIF is lossy and its colour is subsampled, so the squares are compared within a tenth. */
private fun assertClose(expected: List<Color>, actual: List<Color>) {
    for ((want, got) in expected.zip(actual)) {
        assertTrue(
            abs(want.red - got.red) <= 0.1f && abs(want.green - got.green) <= 0.1f &&
                abs(want.blue - got.blue) <= 0.1f && abs(want.alpha - got.alpha) <= 0.1f,
            "expected about $want, drew $got",
        )
    }
}

private fun read(tag: Int, bytes: ByteArray): Pair<Asset?, String?> {
    val cache = AssetCache()
    val error = cache.register(1, tag, bytes)
    return cache.asset(1) to error?.message
}

class BundledAvifTest {
    @AfterTest
    fun forget() {
        platformAvifDecoder = null
        bundledAvifDecoder = null
    }

    /**
     * Linux has no system AVIF decoder, so the renderer's own (libavif with dav1d) reads it.
     *
     * The decoder is linked in by the renderer's build (`build-linux.sh` with
     * `build-avif.sh`), not by this module's test executable. Where it is linked the picture
     * matches the PNG; where it is not, the registration says the renderer has no decoder,
     * which is the message a renderer built without it would give.
     */
    @Test
    fun fr16_8_avif_falls_back_to_the_bundled_decoder() {
        installNativeAvif()
        val (drawn, error) = read(AVIF_TAG, AVIF)
        if (dxc_avif_has_bundled() == 0) {
            println("BundledAvifTest: libavif is not linked into this test executable")
            assertNull(drawn)
            assertTrue(error!!.contains(NO_AVIF_DECODER), error)
            return
        }
        assertNull(error, "the bundled decoder did not read the AVIF: $error")
        val (expected, _) = read(PNG_TAG, PNG)
        assertClose(expected!!.quadrants(), drawn!!.quadrants())
    }
}
