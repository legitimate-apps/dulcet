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
    val kind: Kind = Kind.Song,
    val collectionId: String? = null,
    val year: Int? = null,
    val songCount: Int? = null,
    val owner: String? = null,
    val releaseGroupId: String? = null,
) {
    enum class Kind { Song, Album, Playlist }

    fun url(development: Boolean): String = buildString {
        append("$WEB/#")
        append(if (kind == Kind.Song) "v=1" else "v=2&k=" + kind.name.lowercase())
        append("&t=").append(encoded(title))
        for (artist in artists) append("&a=").append(encoded(artist))
        owner?.let { append("&o=").append(encoded(it)) }
        year?.let { append("&y=").append(it) }
        songCount?.let { append("&n=").append(it) }
        collectionId?.let { append("&i=").append(encoded(it)) }
        releaseGroupId?.let { append("&m=").append(it) }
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
                uuid(recordingId))
        }

        private fun uuid(value: String?) = value?.lowercase()?.takeIf {
            runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
        }

        fun collection(kind: Kind, title: String, id: String?, songCount: Int?, artists: List<String> = emptyList(),
                       year: Int? = null, releaseGroupId: String? = null, owner: String? = null): SongLink? {
            if (kind == Kind.Song || id.isNullOrBlank() || id != prefix(id) || id.any { it.isISOControl() }) return null
            val album = kind == Kind.Album
            return of(title, if (album) artists else emptyList())?.copy(
                kind = kind, collectionId = id, songCount = songCount?.takeIf { it >= 0 },
                year = year?.takeIf { album && it in 1..9999 }, releaseGroupId = if (album) uuid(releaseGroupId) else null,
                owner = if (album) null else owner?.let(::shown))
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
            if (first("v") == "2") {
                val kind = when (first("k")) {
                    "album" -> Kind.Album
                    "playlist" -> Kind.Playlist
                    else -> return null
                }
                return collection(kind, first("t") ?: return null, first("i"), first("n")?.toIntOrNull(),
                    values["a"].orEmpty(), first("y")?.toIntOrNull(), first("m"), first("o"))
            }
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
