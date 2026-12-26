package com.legitimateapps.dulcet.join

import com.legitimateapps.dulcet.core.MediaBindingIdentity
import java.io.UnsupportedEncodingException
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/**
 * What a link opens in Dulcet: a new device's code, the server that somebody has just set up, or Streaming services.
 *
 * A link comes from outside, so opening one signs nobody in and hands nothing over: a code leads to "Let … in?", as after the app's own scan
 * and only at home, and an address no further than the sign-in form.
 */
sealed interface JoinLink {
    /** The square on a new device's screen as the phone's own camera reads it. Null when it holds no code; then the person scans it here. */
    data class NewDevice(val code: String?) : JoinLink {
        override fun toString() = "NewDevice(REDACTED)"
    }

    /** From the first page of a server. */
    data class Server(val address: String) : JoinLink {
        override fun toString() = "Server(REDACTED)"
    }

    /** The square on a television: Streaming services of the server with this instance, if it is the one that is open here. Null when it names none. */
    data class Services(val server: String?) : JoinLink

    companion object {
        private const val WEB = "https://getdulcet.com/join"
        private const val WEB_SERVICES = "https://getdulcet.com/services"
        private val apps = listOf("dulcet://", "dulcet-dev://")

        fun read(link: String?): JoinLink? {
            if (link == null || link.length > 600) return null
            val before = link.substringBefore('#').removeSuffix("/")
            val after = link.substringAfter('#', "")
            return when {
                before == WEB || apps.any { before == it + "join" } -> NewDevice(if (after.isEmpty()) null else "$WEB/#$after")
                apps.any { before == it + "server" } && after.startsWith("u=") -> decoded(after.drop(2))?.let(::address)?.let(::Server)
                before == WEB_SERVICES || apps.any { before == it + "services" } ->
                    Services(after.takeIf { it.startsWith("s=") }?.drop(2)?.takeIf { it.isNotEmpty() && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-_." } })
                else -> null
            }
        }

        private fun decoded(text: String): String? = try {
            URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: UnsupportedEncodingException) {
            null
        }

        /** The way it would be typed: without "http://" the app looks for an encrypted connection first, and asks before it goes on without. */
        private fun address(text: String): String? {
            val parts = uri(text)?.takeIf { text.length <= 200 && text.all { c -> c in '!'..'~' } } ?: return null
            if (parts.host.isNullOrEmpty() || parts.rawUserInfo != null || parts.rawQuery != null || parts.rawFragment != null) return null
            return when (parts.scheme) {
                "http" -> text.removePrefix("http://").removeSuffix("/")
                "https" -> text.removeSuffix("/")
                else -> null
            }
        }

        private fun uri(text: String): URI? = try {
            URI(text)
        } catch (_: URISyntaxException) {
            null
        }

        /** Only somebody at home can be there: a private address, or a name that only a home network knows. */
        fun isAtHome(address: String): Boolean {
            val host = uri(if ("://" in address) address else "http://" + address)?.host?.lowercase()?.trim('[', ']') ?: return false
            val number: InetAddress? = JoinTicket.literal(host)
            if (number != null) return JoinConnection.atHome(number)
            return '.' !in host || listOf(".local", ".lan", ".home", ".home.arpa", ".internal").any(host::endsWith)
        }

        fun isSame(one: String, other: String): Boolean {
            fun endpoint(address: String) = MediaBindingIdentity.canonicalServerUrl(
                if ("://" in address) address else "http://$address")
            return endpoint(one)?.let { it == endpoint(other) } ?: false
        }
    }
}
