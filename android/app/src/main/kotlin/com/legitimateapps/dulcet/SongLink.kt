package com.legitimateapps.dulcet

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.BreakIterator
import java.util.UUID

/** The same fragment as DulcetSongLink. Only the song's raw id travels, never its provider. */
internal data class SongLink private constructor(
    val title: String,
    val artists: List<String>,
    val album: String?,
    val seconds: Int?,
    val songId: String?,
    val recordingId: String?,
) {
    fun url(development: Boolean): String = buildString {
        append("$WEB/#v=1&t=").append(encoded(title))
        for (artist in artists) append("&a=").append(encoded(artist))
        album?.let { append("&l=").append(encoded(it)) }
        seconds?.let { append("&d=").append(it) }
        songId?.let { append("&i=").append(encoded(it)) }
        recordingId?.let { append("&m=").append(it) }
        if (development) append("&x=dev")
    }

    companion object {
        private const val WEB = "https://getdulcet.com/song"
        private val direction = Regex("[\u202A-\u202E\u2066-\u2069\u200E\u200F\u061C]")
        private val spaces = Regex("[\\p{Cc}\\p{Z}]+")

        fun of(title: String, artists: List<String>, album: String? = null, seconds: Int? = null,
               songId: String? = null, recordingId: String? = null): SongLink? {
            val name = shown(title) ?: return null
            return SongLink(name, artists.mapNotNull(::shown).take(5), album?.let(::shown),
                seconds?.takeIf { it in 1..86_400 }, songId?.takeIf { it.isNotEmpty() && it == prefix(it) },
                recordingId?.lowercase()?.takeIf { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) })
        }

        fun read(link: String?): SongLink? {
            if (link == null || link.length > 8_000 || link.encodeToByteArray().size > 8_000) return null
            val address = runCatching { URI(link) }.getOrNull() ?: return null
            val path = address.rawPath?.removeSuffix("/") ?: return null
            when (address.scheme?.lowercase()) {
                "https" -> if (!address.rawAuthority.equals("getdulcet.com", true) || path != "/song") return null
                "dulcet", "dulcet-dev" -> if (!address.rawAuthority.equals("song", true) || path.isNotEmpty()) return null
                else -> return null
            }
            val values = (address.rawFragment ?: return null).split('&').mapNotNull { pair ->
                if ('=' !in pair) return@mapNotNull null
                val value = URLDecoder.decode(pair.substringAfter('=').replace("+", "%2B"), "UTF-8")
                if ('\uFFFD' in value) null else pair.substringBefore('=') to value
            }.groupBy({ it.first }, { it.second })
            fun first(key: String) = values[key]?.firstOrNull()
            if (first("v") != "1") return null
            return of(first("t") ?: return null, values["a"].orEmpty(), first("l"), first("d")?.toIntOrNull(), first("i"), first("m"))
        }

        private fun encoded(text: String) = URLEncoder.encode(text, "UTF-8")
            .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

        private fun shown(text: String): String? =
            prefix(text.replace(direction, "").replace(spaces, " ").trim()).ifEmpty { null }

        private fun prefix(text: String): String {
            if (text.length <= 200) return text
            val characters = BreakIterator.getCharacterInstance()
            characters.setText(text)
            val end = characters.next(200)
            return if (end == BreakIterator.DONE) text else text.substring(0, end)
        }
    }
}
