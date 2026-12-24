package com.legitimateapps.dulcet.server.playlists

import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary.Companion.key
import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary.Song
import java.time.Instant
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Music somebody played outside Dulcet, as they brought it along. */
class Elsewhere(val artist: String, val title: String, val plays: Int, val last: Long?, val added: Long?, val favorite: Boolean)

/** What one person did with one song, here and elsewhere. */
data class Heard(val plays: Int = 0, val last: Long? = null, val favorite: Boolean = false, val rating: Int = 0) {
    operator fun plus(more: Heard) = Heard(plays + more.plays, listOfNotNull(last, more.last).maxOrNull(), favorite || more.favorite, if (rating == 0) more.rating else rating)
}

/** [library] as one person knows it: what they play, what they keep, whom they never want. It speaks as they would, in the first person. */
class PlaylistListener(val library: PlaylistLibrary, val about: String, val never: List<String>, here: Map<String, Heard>, elsewhere: List<Elsewhere>, val now: ZonedDateTime) {
    private val unwanted = never.map(::key).filter(String::isNotEmpty).toSet()
    fun refuses(artist: String) = key(artist) in unwanted

    /** Songs that must not come up: by or with an artist they never want, or rated down. */
    val hidden: Set<Song>
    private val heard = HashMap<Song, Heard>()
    /** What they brought along that isn't here. */
    val absent: List<Elsewhere>

    init {
        here.forEach { (track, what) -> library.songOf[track]?.let { heard.merge(it, what, Heard::plus) } }
        absent = elsewhere.filter { from ->
            val song = library.recording(from.artist, from.title)
            if (song != null) heard.merge(song, Heard(from.plays, from.last, from.favorite), Heard::plus)
            song == null && !refuses(from.artist)
        }
        hidden = library.songs.filterTo(HashSet()) { song ->
            heard[song]?.rating in 1..2 || unwanted.isNotEmpty() && (key(song.artist) in unwanted || song.credits.any { key(it.name) in unwanted } || key(song.title).let { title -> unwanted.any { "feat$it" in title || "with$it" in title } })
        }
    }

    fun of(song: Song): Heard = heard[song] ?: nothing
    fun wanted(song: Song) = song !in hidden
    fun plays(artist: PlaylistLibrary.Artist): Int = artistPlays.getOrPut(artist.id) { artist.credited.sumOf { of(it).plays } }
    private val artistPlays = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Every song they have played or marked, without those that must not come up. */
    val known: List<Song> by lazy { heard.filter { (song, what) -> wanted(song) && (what.plays > 0 || what.favorite) }.keys.sortedBy { it.n } }
    fun daysSince(at: Long?): Long = if (at == null) 99_999 else ChronoUnit.DAYS.between(Instant.ofEpochMilli(at).atZone(now.zone).toLocalDate(), now.toLocalDate())

    /** Artists named in typed words. A name that is one plain word counts only when it is written as a name, inside a sentence. */
    fun named(request: String): List<PlaylistLibrary.Artist> {
        val plain = " ${request.replace(apart, " ")} "; val low = plain.lowercase()
        return library.artists.values.filter { it.songs.size >= 3 && it.name.length >= 2 && !refuses(it.name) }.filter { artist ->
            val name = artist.name.replace(apart, " ").trim()
            if (' ' in name) " ${name.lowercase()} " in low else Regex("(?<=[\\p{L}\\p{N},’'] )${Regex.escape(name)}(?= )").containsMatchIn(plain) && name.first().let { it.isUpperCase() || !it.isLetter() }
        }.sortedByDescending { it.name.length }
    }

    // ---- a song as one line ------------------------------------------------------------------------------------

    fun row(song: Song, album: Boolean = false, tags: Int = 2): String {
        val labels = song.tags.take(tags)
        return "${song.n} ${song.artist} – ${song.title}${song.kind.mark} (${song.year ?: "?"}${if (album) ", ${song.album}" else ""}) ${time(song.seconds)} ${people(song.listeners)}${if (labels.isEmpty()) "" else " [${labels.joinToString("; ")}]"}${mine(song)}"
    }
    fun mine(song: Song): String {
        val what = of(song)
        val said = listOfNotNull(if (what.plays == 0) null else "I played it ${what.plays}x" + (what.last?.let { ", last ${ago(it)}" } ?: ""), if (what.favorite) "♥" else null, if (what.rating > 0) "rated ${what.rating}/5" else null)
        return if (said.isEmpty()) "" else " · ${said.joinToString(" ")}"
    }
    private fun ago(at: Long): String = daysSince(at).let { days -> if (days < 7) "this week" else if (days < 60) "${days / 7}w ago" else if (days < 365) "${days / 30}mo ago" else Instant.ofEpochMilli(at).atZone(now.zone).year.toString() }

    companion object {
        private val nothing = Heard()
        private val apart = Regex("[^\\p{L}\\p{N}'’&!$+-]+")
        fun time(seconds: Int) = "${seconds / 60}:${"%02d".format(Locale.ROOT, seconds % 60)}"
        /** Roughly how many people know it; the number itself says nothing more exact than that. */
        fun people(listeners: Long): String = if (listeners <= 0) "?" else if (listeners >= 10_000) "${(listeners + 500) / 1000}k" else if (listeners >= 1000) "%.1fk".format(Locale.ROOT, listeners / 1000.0) else listeners.toString()
    }
}
