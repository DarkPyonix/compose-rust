package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.NotificationImportance
import dev.darkpyonix.composerust.protocol.NotificationPermission
import org.thisisthepy.compose.window.atspi.BusConnection
import org.thisisthepy.compose.window.atspi.DBusMessage
import org.thisisthepy.compose.window.atspi.DBusWriter
import org.thisisthepy.compose.window.atspi.Destination

/**
 * Notifications on a Linux desktop, through `org.freedesktop.Notifications` on the session
 * bus: the interface GNOME, KDE, and the notification daemons of the lighter desktops all
 * answer.
 *
 * There is no permission to ask for. A session with a daemon shows what it is given, so the
 * answer is granted where the name has an owner and unsupported where it has none.
 *
 * Buttons are offered only when the daemon says it shows them. The body is offered as the
 * action the specification calls "default", which is how a press on the notification itself
 * is reported.
 */
class DBusNotifications(
    private val open: () -> BusConnection?,
    private val bringToFront: () -> Unit,
    /** What the daemon is told the notifications are from, and the desktop entry it names. */
    private val applicationName: String,
) : NotificationPlatform {
    private var connection: BusConnection? = null
    private var reports: NotificationReports? = null
    private var serial = 0
    private var buttons = false
    private val idOfKey = mutableMapOf<String, Long>()
    private val keyOfId = mutableMapOf<Long, String>()

    override fun start(reports: NotificationReports) {
        this.reports = reports
        reports.permission(connect())
    }

    override fun requestPermission() {
        reports?.permission(if (connection != null) NotificationPermission.Granted else connect())
    }

    override fun refreshPermission() {
        val reports = reports ?: return
        val alive = connection?.let { capabilities(it) } != null
        reports.permission(if (alive) NotificationPermission.Granted else connect())
    }

    override fun post(notification: PlatformNotification) {
        val connection = connection ?: return
        val body = DBusWriter().apply {
            string(applicationName)
            u32(idOfKey[notification.key] ?: 0L)
            string("")
            string(notification.title)
            string(notification.body)
            array(4) {
                // The body as an action, so a press on it is reported. Its label is never
                // shown; the specification says the default action has none of its own.
                string(ACTION_BODY)
                string("")
                if (buttons) {
                    if (notification.action1.isNotEmpty()) {
                        string(ACTION_1)
                        string(notification.action1)
                    }
                    if (notification.action2.isNotEmpty()) {
                        string(ACTION_2)
                        string(notification.action2)
                    }
                }
            }
            array(8) {
                hint("urgency", "y") {
                    byte(if (notification.importance == NotificationImportance.Urgent) 2 else 1)
                }
                // The nearest this interface has to a channel. A daemon that groups by it,
                // or lets a user silence one, does it by this.
                if (notification.channel.isNotEmpty()) {
                    hint("category", "s") { string(notification.channel) }
                }
                if (applicationName.isNotEmpty()) {
                    hint("desktop-entry", "s") { string(applicationName) }
                }
            }
            // The daemon's own default for how long it stays on screen. Where it goes after
            // that is the daemon's history, which is where a notification waits to be read.
            i32(-1)
        }
        val reply = call(connection, NOTIFICATIONS, "Notify", "susssasa{sv}i", body.bytes())
            ?: return
        val id = try {
            reply.body().u32()
        } catch (_: IndexOutOfBoundsException) {
            return
        }
        idOfKey[notification.key]?.let { keyOfId.remove(it) }
        idOfKey[notification.key] = id
        keyOfId[id] = notification.key
    }

    override fun withdraw(key: String) {
        val connection = connection ?: return
        val id = idOfKey.remove(key) ?: return
        keyOfId.remove(id)
        call(connection, NOTIFICATIONS, "CloseNotification", "u", DBusWriter().apply { u32(id) }.bytes())
    }

    override fun processEnding() {
        val connection = connection ?: return
        // Taken back with the process: a notification left behind would point at work no
        // process knows about any more.
        for (id in keyOfId.keys.toList()) {
            call(connection, NOTIFICATIONS, "CloseNotification", "u", DBusWriter().apply { u32(id) }.bytes())
        }
        idOfKey.clear()
        keyOfId.clear()
        connection.close()
        this.connection = null
    }

    /** Reads whatever the daemon has said since the last turn, without waiting. */
    override fun pump() {
        val connection = connection ?: return
        while (true) {
            val message = connection.receive(0) ?: return
            handle(DBusMessage.parse(message) ?: continue)
        }
    }

    private fun connect(): NotificationPermission {
        connection?.close()
        connection = null
        val opened = open() ?: return NotificationPermission.Unsupported
        connection = opened
        val hello = call(opened, BUS, "Hello", null, ByteArray(0))
        val capabilities = hello?.let { capabilities(opened) }
        if (capabilities == null) {
            opened.close()
            connection = null
            return NotificationPermission.Unsupported
        }
        buttons = "actions" in capabilities
        // Presses and closings are signals. Asked for by interface, and only those this
        // process posted are acted on.
        call(
            opened,
            BUS,
            "AddMatch",
            "s",
            DBusWriter().apply {
                string("type='signal',interface='org.freedesktop.Notifications'")
            }.bytes(),
        )
        return NotificationPermission.Granted
    }

    /**
     * What the daemon can do, or null where there is no daemon: the bus answers a call to a
     * name with no owner with an error, and an error is what this reads as "unsupported".
     */
    private fun capabilities(connection: BusConnection): List<String>? {
        val reply = call(connection, NOTIFICATIONS, "GetCapabilities", null, ByteArray(0))
            ?: return null
        val reader = reply.body()
        val strings = mutableListOf<String>()
        return try {
            reader.array(4) { strings += reader.string() }
            strings
        } catch (_: IndexOutOfBoundsException) {
            null
        }
    }

    /**
     * Sends one call and waits for its answer, handling whatever else arrives meanwhile.
     *
     * The wait is short. A daemon answers in milliseconds, and this is the UI thread; one
     * that does not answer within the limit is treated as not being there.
     */
    private fun call(
        connection: BusConnection,
        destination: Destination,
        member: String,
        signature: String?,
        body: ByteArray,
    ): DBusMessage? {
        serial += 1
        val sent = serial
        if (!connection.send(DBusMessage.methodCall(sent, destination, member, signature, body))) {
            dropConnection()
            return null
        }
        // Counted in waits rather than measured, because nothing here owns a clock that both
        // targets share. A wait that ends early because a signal arrived still counts, which
        // makes the limit an upper bound on the time spent and not an exact one.
        var waits = CALL_TIMEOUT_MILLIS / RECEIVE_SLICE_MILLIS
        while (waits-- > 0) {
            val bytes = connection.receive(RECEIVE_SLICE_MILLIS)
            val message = DBusMessage.parse(bytes ?: continue) ?: continue
            if (message.replySerial == sent.toLong()) {
                return if (message.type == DBusMessage.METHOD_RETURN) message else null
            }
            handle(message)
        }
        return null
    }

    private fun dropConnection() {
        connection?.close()
        connection = null
        reports?.permission(NotificationPermission.Unsupported)
    }

    private fun handle(message: DBusMessage) {
        try {
            handleSignal(message)
        } catch (_: IndexOutOfBoundsException) {
            // A signal whose body is not the shape the interface says. Not ours to act on.
        }
    }

    private fun handleSignal(message: DBusMessage) {
        if (message.type != DBusMessage.SIGNAL || message.interfaceName != NOTIFICATIONS.interfaceName) return
        val reader = message.body()
        when (message.member) {
            "ActionInvoked" -> {
                val id = reader.u32()
                val action = when (reader.string()) {
                    ACTION_BODY -> 0
                    ACTION_1 -> 1
                    ACTION_2 -> 2
                    else -> return
                }
                val key = keyOfId[id] ?: return
                if (action == 0) bringToFront()
                reports?.activated(key, action)
            }
            "NotificationClosed" -> {
                val id = reader.u32()
                keyOfId.remove(id)?.let { idOfKey.remove(it) }
            }
        }
    }

    private fun DBusWriter.hint(name: String, signature: String, value: DBusWriter.() -> Unit) {
        struct {
            string(name)
            signature(signature)
            value()
        }
    }

    private companion object {
        const val ACTION_BODY = "default"
        const val ACTION_1 = "compose-rust.action.1"
        const val ACTION_2 = "compose-rust.action.2"
        const val CALL_TIMEOUT_MILLIS = 2_000
        const val RECEIVE_SLICE_MILLIS = 100
        val BUS = Destination("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus")
        val NOTIFICATIONS = Destination(
            "org.freedesktop.Notifications",
            "/org/freedesktop/Notifications",
            "org.freedesktop.Notifications",
        )
    }
}
