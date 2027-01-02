package dev.darkpyonix.composerust.ui.platform

import java.util.Locale

/**
 * Where a web screen's page may be: the origins it was opened with, and, when it is loopback
 * only, none but the ones on this device.
 *
 * The Host checks the address it opens with the same rules. They are repeated here because a
 * page moves on its own, in a process the Host is not in. What frames may be at besides is only
 * matched here: the Host has read each of them, and refuses the ones that are too wide. Nothing here names Android's web
 * view, so the application's own process can use it.
 */
internal class WebScreenOrigins(
    origins: List<String>,
    private val loopbackOnly: Boolean,
    /** An origin, `https://*.` and a host, or an address of this device and `:*` for its ports. */
    private val frames: List<String> = emptyList(),
) {
    private val allowed = origins.mapNotNull(::webOrigin).toSet()

    /** Whether the page may be at [address]. */
    fun allows(address: String): Boolean {
        val origin = webOrigin(address) ?: return false
        return origin in allowed && (!loopbackOnly || isLoopback(origin))
    }

    /** Whether a frame inside the page may be at [address]. */
    fun allowsFrame(address: String): Boolean {
        if (allows(address)) return true
        val origin = webOrigin(address) ?: return false
        return frames.any { named ->
            when {
                named.endsWith(":*") -> named.removeSuffix(":*").let { origin == it || origin.startsWith("$it:") }
                "://*." in named -> {
                    val scheme = named.substringBefore("*")
                    // With its dot, so that neither the host itself nor one that only ends like it fits.
                    val below = named.substringAfter("*")
                    origin.startsWith(scheme) && origin.endsWith(below) && origin.length > scheme.length + below.length
                }
                else -> origin == named
            }
        }
    }

    /** What a frame may be at besides the page's own origin, as a content security policy names it. */
    fun allFrames(): List<String> = all() + frames

    /** Every origin the page may be at. */
    fun all(): List<String> = allowed.filter(::allows)

    private fun isLoopback(origin: String): Boolean {
        val authority = origin.substringAfter("://")
        val host = if (authority.startsWith("[")) authority.substringBefore("]") + "]" else authority.substringBefore(":")
        return host == "127.0.0.1" || host == "[::1]" || host == "localhost"
    }
}

/**
 * The scheme, host and port of an `http` or `https` address, or null when it is not one.
 *
 * Strict where browsers are forgiving. A browser reads `\` as `/`, drops tabs and line breaks,
 * and takes what is before an `@` for a user name, so an address with any of them may lead
 * somewhere other than where it seems to. None of them is accepted.
 */
internal fun webOrigin(address: String): String? {
    if (address.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return null
    val scheme = address.substringBefore("://", "").lowercase(Locale.ROOT)
    val defaultPort = when (scheme) {
        "http" -> 80
        "https" -> 443
        else -> return null
    }
    val authority = address.substringAfter("://").takeWhile { it != '/' && it != '?' && it != '#' }
    if ('@' in authority) return null
    // An IPv6 address keeps its brackets, and the colons inside them are not the port's.
    val hostEnd = when {
        authority.startsWith("[") -> authority.indexOf(']').also { if (it < 0) return null } + 1
        ':' in authority -> authority.indexOf(':')
        else -> authority.length
    }
    val host = authority.substring(0, hostEnd).lowercase(Locale.ROOT)
    if (host.isEmpty()) return null
    val rest = authority.substring(hostEnd)
    val port = when {
        rest.isEmpty() || rest == ":" -> defaultPort
        rest[0] != ':' || rest.drop(1).any { it !in '0'..'9' } -> return null
        else -> rest.drop(1).toIntOrNull()?.takeIf { it <= 65535 } ?: return null
    }
    return if (port == defaultPort) "$scheme://$host" else "$scheme://$host:$port"
}
