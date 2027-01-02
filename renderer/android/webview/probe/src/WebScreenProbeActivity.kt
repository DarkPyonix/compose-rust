package dev.darkpyonix.composerust.ui.platform

import android.app.Activity
import android.app.ActivityManager
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs the web screen on the device: a page in the application's `:web` process, opened, held to
 * its origins, brought forward, closed, left with Back and killed, from this process, which must
 * never load the web view.
 *
 * The page comes from a server in this Activity. It asks the server what to do next and tells it
 * that it is still there, so the checks see the page without touching it. The server listens on
 * every address of the device, and `127.0.0.2` is one a web screen does not allow, so a page that
 * got out would be seen arriving there.
 *
 * What only the outside can do is asked of run-probe.sh with "web screen probe: want ..." lines:
 * a press of Back and a tap. The last line is "web screen probe: ok" or
 * "web screen probe: N failed", under DxcWebScreenProbe.
 */
class WebScreenProbeActivity : Activity() {
    private val scope = MainScope()
    private val failures = ArrayList<String>()
    private val reports = ArrayList<Int>()

    /** What the page was kept from: the address, whether in a new window, whether the user asked. */
    private val blocked = ArrayList<Triple<String, Boolean, Boolean>>()

    /** Another port of this device: a frame may be there only when a screen says so. */
    private val neighbour = PageServer()
    private val server = PageServer("http://127.0.0.1:${neighbour.port}")
    private var taps = 0

    private fun log(line: String) = Log.i(TAG, "web screen probe: $line")

    private fun check(ok: Boolean, what: String) {
        if (ok) log("pass: $what") else {
            failures += what
            log("FAIL: $what")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(
            View(this).apply {
                setOnTouchListener { _, event ->
                    if (event.action == MotionEvent.ACTION_DOWN) taps++
                    true
                }
            },
        )
        WebScreens.report = { reports += it }
        WebScreens.reportBlocked = { url, newWindow, byUser -> blocked += Triple(url, newWindow, byUser) }
        WebScreens.attach(this)
        scope.launch {
            try {
                cases()
            } catch (error: Throwable) {
                check(false, "the cases ran to the end ($error)")
            }
            log(if (failures.isEmpty()) "ok" else "${failures.size} failed")
            server.close()
            neighbour.close()
        }
    }

    private suspend fun waitUntil(condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + TIMEOUT
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            delay(50)
        }
        return condition()
    }

    /** The longest time this process did not run in the next [millis]. */
    private suspend fun longestPause(millis: Long): Long {
        var last = SystemClock.elapsedRealtime()
        val end = last + millis
        var longest = 0L
        while (last < end) {
            delay(100)
            val now = SystemClock.elapsedRealtime()
            longest = maxOf(longest, now - last)
            last = now
        }
        return longest
    }

    private fun open(frames: List<String> = emptyList()) =
        WebScreens.open("http://127.0.0.1:${server.port}/", listOf("http://127.0.0.1:${server.port}"), frames, true, "Probe page")

    private suspend fun openAndWait(frames: List<String> = emptyList()): Boolean {
        val before = server.count("/")
        return open(frames) == WEB_SCREEN_OPENED && waitUntil { server.count("/") > before && server.alive() }
    }

    private val manager get() = getSystemService(ActivityManager::class.java)

    private fun webProcess(): Int? =
        manager.runningAppProcesses.orEmpty().firstOrNull { it.processName == "$packageName:web" }?.pid

    private fun activityCount(): Int = manager.appTasks.sumOf { it.taskInfo?.numActivities ?: 0 }

    /**
     * What a process has mapped of the web view package. Android's own libraries for it, in
     * `/system/lib64`, are not of it: they have no Chromium in them, and are in a process that
     * never asked for a web view.
     */
    private fun webViewOf(process: String): List<String> = File("/proc/$process/maps").readLines()
        .filter { WEB_VIEW_FILE.containsMatchIn(it) && " /system/lib" !in it }

    private fun checkNoWebViewHere(whenever: String) {
        val loaded = webViewOf("self")
        check(loaded.isEmpty(), "fr92_android_launcher_process_never_loads_the_webview: $whenever (${loaded.firstOrNull()})")
    }

    private suspend fun cases() {
        checkNoWebViewHere("before a screen is opened")

        check(openAndWait(), "fr92_android_web_screen_opens_in_its_own_process: the page loads")
        val web = webProcess()
        check(web != null && web != Process.myPid(), "fr92_android_web_screen_opens_in_its_own_process: $packageName:web runs ($web)")
        // The same search finds it in the process that has one, or finding none here says nothing.
        val there = runCatching { webViewOf("$web").size }
        check(there.getOrDefault(0) > 0, "fr92_android_launcher_process_never_loads_the_webview: the web process has it ($there)")
        checkNoWebViewHere("while a screen is open")

        for (way in WAYS_OUT) {
            val loads = server.count("/")
            blocked.clear()
            server.tell(way)
            check(waitUntil { server.told() }, "the page hears \"$way\"")
            delay(1500)
            check(server.outside() == 0, "fr92_android_web_screen_is_loopback_only: $way does not get out")
            check(waitUntil { server.alive() } && server.count("/") == loads, "fr92_android_web_screen_is_loopback_only: the page is as it was after $way")
            val told = if (way in WAYS_TOLD) listOf(Triple(server.outside, false, false)) else emptyList()
            check(blocked == told, "fr92_android_a_blocked_link_is_reported: $way ($blocked)")
            check(reports.isEmpty(), "the screen stays up after $way ($reports)")
            if (reports.isNotEmpty()) {
                // Said once. What follows is about a screen that is up.
                reports.clear()
                check(openAndWait(), "a screen opens in place of the one that ended")
            }
        }
        val loads = server.count("/")

        blocked.clear()
        server.tell("link")
        check(waitUntil { server.told() }, "the page hears \"link\"")
        delay(500)
        log("want tap")
        check(waitUntil { blocked.isNotEmpty() }, "fr92_android_a_blocked_link_is_reported: a pressed link to a new window is")
        delay(500)
        check(blocked == listOf(Triple(server.outside, true, true)), "fr92_android_a_blocked_link_is_reported: once, as the user's ($blocked)")
        check(server.outside() == 0 && waitUntil { server.alive() } && server.count("/") == loads, "fr92_android_a_blocked_link_is_reported: and opens nothing")

        check(open() == WEB_SCREEN_OPENED, "fr92_android_second_open_reuses_the_screen: it answers as open")
        delay(1500)
        check(activityCount() == 2 && server.count("/") == loads, "fr92_android_second_open_reuses_the_screen: no Activity and no load more (${activityCount()}, ${server.count("/")})")

        WebScreens.close()
        check(reports == listOf(WEB_SCREEN_CLOSED_BY_APPLICATION), "fr92_android_web_screen_reports_back_and_close: close is reported ($reports)")
        check(waitUntil { activityCount() == 1 }, "fr92_android_web_screen_reports_back_and_close: the Activity ends")

        // Opened again at once, and closed before it is up: the one that comes is the last.
        open()
        WebScreens.close()
        reports.clear()
        check(openAndWait(), "a screen opens right after another was closed")
        check(waitUntil { activityCount() == 2 }, "only the last one stays (${activityCount()})")

        // Android freezes a process nobody sees after ten seconds, and the page's server with it.
        val longest = longestPause(15_000)
        check(longest < 2_000 && waitUntil { server.alive() }, "fr92_android_the_application_runs_on_behind_a_web_screen: the longest pause was $longest ms")

        // Pressed: a web view may pass over an entry that a script alone made when it goes back.
        server.tell("next")
        check(waitUntil { server.told() }, "the page hears \"next\"")
        delay(500)
        log("want tap")
        check(waitUntil { server.aliveAt("/second") }, "the page moves within its origin")
        log("want back")
        check(waitUntil { server.aliveAt("/") }, "fr92_android_web_screen_reports_back_and_close: Back goes back in the page first")
        check(reports.isEmpty(), "fr92_android_web_screen_reports_back_and_close: and is not reported ($reports)")
        log("want back")
        check(waitUntil { reports.isNotEmpty() }, "fr92_android_web_screen_reports_back_and_close: Back at the first page closes")
        check(waitUntil { activityCount() == 1 }, "fr92_android_web_screen_reports_back_and_close: and ends the Activity")
        delay(500)
        check(reports == listOf(WEB_SCREEN_CLOSED_BACK), "fr92_android_web_screen_reports_back_and_close: once ($reports)")
        checkNoWebViewHere("after a screen is closed")

        framesCases()

        reports.clear()
        check(openAndWait(), "a screen opens again")
        webProcess()?.let(Process::killProcess)
        check(waitUntil { reports.isNotEmpty() }, "fr92_android_web_process_death_leaves_the_launcher_running: it is reported")
        check(waitUntil { activityCount() == 1 && hasWindowFocus() }, "fr92_android_web_process_death_leaves_the_launcher_running: the screen does not come back")
        check(reports == listOf(WEB_SCREEN_CLOSED_PROCESS_GONE), "fr92_android_web_process_death_leaves_the_launcher_running: once ($reports)")
        WebScreens.close()
        check(reports == listOf(WEB_SCREEN_CLOSED_PROCESS_GONE), "closing a screen whose process died says nothing more ($reports)")
        val before = taps
        log("want tap")
        check(waitUntil { taps > before }, "fr92_android_web_process_death_leaves_the_launcher_running: this Activity takes input")

        reports.clear()
        check(openAndWait(), "a screen opens after one was killed")
        finish()
        check(waitUntil { reports == listOf(WEB_SCREEN_CLOSED_BY_APPLICATION) }, "a screen ends with the Activity it was opened from ($reports)")
        check(waitUntil { activityCount() == 0 }, "and leaves nothing behind (${activityCount()})")
        checkNoWebViewHere("at the end")
    }

    /** Frames on the neighbour's port: stopped by a screen that does not name it, and open in one that does. */
    private suspend fun framesCases() {
        val name = "fr92_android_web_screen_allows_named_frames"
        suspend fun told(order: String) {
            server.tell(order)
            check(waitUntil { server.told() }, "the page hears \"$order\"")
            delay(1500)
        }
        check(openAndWait(), "a screen opens without named frames")
        told("neighbour-frame")
        check(neighbour.count("/framed") == 0, "$name: one that is not named stays closed")
        WebScreens.close()
        check(waitUntil { activityCount() == 1 }, "that screen ends")

        check(openAndWait(listOf("http://127.0.0.1:*")), "a screen opens with named frames")
        val loads = server.count("/")
        reports.clear()
        blocked.clear()
        told("neighbour-frame")
        check(neighbour.count("/framed") == 1, "$name: the frame loads (${neighbour.count("/framed")})")
        told("frame")
        told("neighbour-frame-redirect")
        check(server.outside() == 0 && neighbour.outside() == 0, "$name: others stay closed, redirected or not")
        check(blocked.isEmpty(), "$name: and are not told ($blocked)")
        told("neighbour-page")
        check(neighbour.count("/framed") == 1, "$name: the page itself does not go there")
        check(blocked == listOf(Triple(server.neighbour + "/framed", false, false)), "$name: and that is told ($blocked)")
        check(waitUntil { server.alive() } && server.count("/") == loads && reports.isEmpty(), "$name: the page is as it was ($reports)")
        WebScreens.close()
        check(waitUntil { activityCount() == 1 }, "the screen with named frames ends")
    }

    /** Serves the page, and keeps what was asked of it. [neighbour] is the origin of another one. */
    private class PageServer(val neighbour: String = "") {
        private val socket = ServerSocket().apply { bind(InetSocketAddress("0.0.0.0", 0)) }
        val port: Int = socket.localPort

        /** An address the page may not be at. */
        val outside = "http://127.0.0.2:$port/outside"
        private val requests: MutableList<String> = Collections.synchronizedList(ArrayList())
        private val orders = ConcurrentLinkedQueue<String>()

        @Volatile private var beat = 0L to ""

        init {
            thread(name = "page-server", isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { client.use(::answer) } }
                }
            }
        }

        fun count(path: String): Int = synchronized(requests) { requests.count { it == path } }

        fun outside(): Int = synchronized(requests) { requests.count { it.startsWith("outside") } }

        /** The page has been heard since this was called last. */
        fun alive(): Boolean = System.currentTimeMillis() - beat.first < 500

        fun aliveAt(path: String): Boolean = alive() && beat.second == path

        fun tell(order: String) {
            orders += order
        }

        fun told(): Boolean = orders.isEmpty()

        fun close() = socket.close()

        private fun answer(client: Socket) {
            val reader = client.getInputStream().bufferedReader()
            val path = reader.readLine()?.split(' ')?.getOrNull(1) ?: return
            var host = ""
            while (true) {
                val line = reader.readLine() ?: return
                if (line.isEmpty()) break
                if (line.startsWith("Host:", ignoreCase = true)) host = line.substringAfter(':').trim()
            }
            when {
                !host.startsWith("127.0.0.1:") -> {
                    requests += "outside $host$path"
                    reply(client, "200 OK", "outside")
                }
                path.startsWith("/next-order") -> {
                    beat = System.currentTimeMillis() to path.substringAfter("at=")
                    reply(client, "200 OK", orders.poll().orEmpty())
                }
                path == "/framed" -> {
                    requests += path
                    reply(client, "200 OK", "framed")
                }
                path == "/away" -> reply(client, "302 Found", "", "Location: $outside\r\n")
                path == "/" || path == "/second" -> {
                    requests += path
                    reply(client, "200 OK", page(outside))
                }
                else -> reply(client, "404 Not Found", "")
            }
        }

        private fun reply(client: Socket, status: String, body: String, headers: String = "") {
            val bytes = body.toByteArray()
            client.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: text/html\r\nCache-Control: no-store\r\n${headers}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes)
                flush()
            }
        }

        private fun page(outside: String) = """
            <!DOCTYPE html><meta name="viewport" content="width=device-width"><title>probe</title><p>probe
            <script>
            const frame = (src) => { const f = document.createElement('iframe'); f.src = src; document.body.append(f) }
            const orders = {
              'location': () => { location.href = '$outside' },
              'redirect': () => { location.href = '/away' },
              'form': () => { const f = document.createElement('form'); f.method = 'post'; f.action = '$outside'; document.body.append(f); f.submit() },
              'window': () => { window.open('$outside') },
              'frame': () => frame('$outside'),
              'frame-redirect': () => frame('/away'),
              'neighbour-frame': () => frame('$neighbour/framed'),
              'neighbour-frame-redirect': () => frame('$neighbour/away'),
              'neighbour-page': () => { location.href = '$neighbour/framed' },
              'form-redirect': () => { const f = document.createElement('form'); f.method = 'post'; f.action = '/away'; document.body.append(f); f.submit() },
              'frame-form-redirect': () => {
                const inside = document.createElement('iframe'); inside.name = 'inside'; document.body.append(inside)
                const f = document.createElement('form'); f.method = 'post'; f.action = '/away'; f.target = 'inside'; document.body.append(f); f.submit()
              },
              'link': () => {
                const a = document.createElement('a'); a.href = '$outside'; a.target = '_blank'
                a.style = 'position: fixed; inset: 0'; a.onclick = () => setTimeout(() => a.remove()); document.body.append(a)
              },
              'next': () => {
                const a = document.createElement('a'); a.href = '/second'; a.style = 'position: fixed; inset: 0'; document.body.append(a)
              },
            }
            setInterval(async () => {
              const order = await (await fetch('/next-order?at=' + location.pathname)).text()
              if (order) orders[order]()
            }, 100)
            </script>
        """.trimIndent()
    }

    private companion object {
        const val TAG = "DxcWebScreenProbe"
        const val TIMEOUT = 20_000L

        /** What the page tries, to get to an address it may not be at. */
        val WAYS_OUT = listOf(
            "location", "redirect", "form", "form-redirect", "window", "frame", "frame-redirect", "frame-form-redirect",
        )

        /** The ones the application hears of. A frame, a form and a window nobody pressed for are stopped only. */
        val WAYS_TOLD = setOf("location", "redirect")

        val WEB_VIEW_FILE = Regex("webviewchromium|trichrome|monochrome|android\\.webview|/webview", RegexOption.IGNORE_CASE)
    }
}
