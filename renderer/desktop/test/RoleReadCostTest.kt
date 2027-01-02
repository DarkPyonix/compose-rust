package dev.darkpyonix.composerust.test

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import dev.darkpyonix.composerust.protocol.IconRole
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.role

/**
 * A role is read each time the widget that has it composes, several of them for a button. The
 * read looks a number up in the type's own list, so it builds nothing of its own: an array of
 * the type's values, made for one read, is as long as the type has roles.
 */
class RoleReadCostTest {
    private val threads =
        ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** Kept in a field so a read cannot be optimised away while it is measured. */
    private var sink: Any? = null

    private fun bytesPer(read: () -> Any?): Long {
        repeat(READS) { sink = read() }
        val before = threads.currentThreadAllocatedBytes
        repeat(READS) { sink = read() }
        return (threads.currentThreadAllocatedBytes - before) / READS
    }

    @Test
    fun nfr9_reading_a_role_costs_what_reading_its_property_costs() {
        val last = IconRole.entries.last()
        val node = Node(1, WidgetKind.Button)
        node.props[PropertyKind.Icon] = PropertyValue.Integer(last.ordinal + 1L)
        val property = bytesPer { node.props[PropertyKind.Icon] }
        val role = bytesPer { node.role(PropertyKind.Icon, IconRole.entries) }
        println("nfr9 one role: ${role}B, its property alone ${property}B")
        assertEquals(last, sink, "the last role of the type is read as itself")
        assertEquals(property, role, "bytes allocated for one read of a role")
    }

    @Test
    fun a_number_that_names_no_role_is_no_role() {
        val node = Node(1, WidgetKind.Button)
        assertEquals(null, node.role(PropertyKind.Icon, IconRole.entries))
        for (tag in listOf(0L, -1L, IconRole.entries.size + 1L)) {
            node.props[PropertyKind.Icon] = PropertyValue.Integer(tag)
            assertEquals(null, node.role(PropertyKind.Icon, IconRole.entries), "tag $tag")
        }
        node.props[PropertyKind.Icon] = PropertyValue.Integer(1L)
        assertEquals(IconRole.entries.first(), node.role(PropertyKind.Icon, IconRole.entries))
    }

    private companion object {
        const val READS = 20_000
    }
}
