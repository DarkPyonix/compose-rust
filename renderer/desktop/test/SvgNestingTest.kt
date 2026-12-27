package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.TableError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SVG_KIND = 3

/**
 * An SVG nested deeper than a reader can follow is refused before one reads it. The readers
 * go down a document by calling themselves, and a stack that runs out cannot be caught.
 */
class SvgNestingTest {
    private fun svg(content: String) =
        """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10">$content</svg>""".encodeToByteArray()

    private fun nested(levels: Int) = svg("<g>".repeat(levels) + """<rect width="10" height="10"/>""" + "</g>".repeat(levels))

    private fun assertDrawn(bytes: ByteArray, what: String) {
        val cache = AssetCache()
        assertNull(cache.register(1, SVG_KIND, bytes), what)
        assertIs<Asset.Vector>(cache.asset(1), what)
    }

    private fun assertRefused(bytes: ByteArray, what: String) {
        val cache = AssetCache()
        val error = cache.register(1, SVG_KIND, bytes)
        assertEquals(TableError.UNREADABLE_ASSET, error?.code, what)
        assertTrue(error!!.message.contains("nested"), error.message)
        assertNull(cache.asset(1), what)
    }

    @Test
    fun nfr7_an_svg_nested_too_deep_is_refused_as_unreadable() {
        assertDrawn(nested(200), "a document as deep as a drawing gets is drawn")
        assertRefused(nested(400), "and one past the limit is refused, well before a stack runs out")
    }

    /** A chain of references is followed the same way: each `use` is one more level. */
    @Test
    fun nfr7_an_svg_whose_references_nest_too_deep_is_refused() {
        fun chain(links: Int) = svg(
            (0 until links).joinToString("") { """<g id="n$it"><use href="#n${it + 1}"/></g>""" } +
                """<g id="n$links"><rect width="10" height="10"/></g>""",
        )
        assertDrawn(chain(20), "a short chain is drawn")
        assertRefused(chain(400), "a long one is refused")
    }

    /** Only nesting counts: not siblings, and not what a comment, a text or an attribute says. */
    @Test
    fun nfr7_an_svg_with_many_elements_side_by_side_is_drawn() {
        assertDrawn(svg("""<g><rect width="1" height="1"/></g>""".repeat(2_000)), "siblings")
        assertDrawn(svg("<!-- ${"<g>".repeat(500)} --><rect width=\"10\" height=\"10\"/>"), "a comment")
        assertDrawn(
            svg("""<g id="a"><use href="#b"/></g><g id="b"><use href="#a"/></g>"""),
            "two elements that name each other, which the readers stop at themselves",
        )
    }
}
