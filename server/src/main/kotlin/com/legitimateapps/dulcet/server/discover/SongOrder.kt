package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.SeasonalAlbums
import java.text.Normalizer
import java.time.LocalDate

/** A held song as the ranking of an artist's songs sees it. */
class HeldSong(val id: String, val title: String, val recordingMbid: String?, val album: String = "", val released: String? = null)

/** One of an artist's songs with all the copies held here, and how many people listen to it. */
class RankedSong(val copies: List<String>, val listeners: Long)

/**
 * Which of an artist's held songs people know best: the one place that decides it, for Top Songs, an artist's Play,
 * search, Home, Radio and the playlist maker.
 *
 * A song's place on Deezer's list of the artist counts [DEEZER] times its place by ListenBrainz's listeners, who prefer
 * other songs than most people do. Deezer alone is not enough: its list favours the newest record, fills with Christmas
 * songs in December and sometimes lacks a big hit. Both places weigh by 1/([NEAR] + place), so the first few decide.
 * So a Christmas song, or any song on a Christmas record, goes by ListenBrainz's place, and a song that came out within
 * the last year stands at most [LIFT] places above it, or in place [LIFT] while ListenBrainz has no figure for it. Without a list from Deezer the order is ListenBrainz's.
 *
 * How many people listen to a song stays ListenBrainz's figure, since songs of different artists are compared by it:
 * the figures of an artist's songs stay the same, and the order says which song carries which.
 */
object SongOrder {
    private class Song(val title: String, val copies: List<HeldSong>)

    /** [songs] is one artist's, [known] Deezer's list, best known first. A song neither source names is left out. */
    fun of(songs: List<HeldSong>, recordings: List<PopularRecording>, known: List<String> = emptyList(), today: LocalDate = LocalDate.now()): List<RankedSong> {
        if (songs.isEmpty() || recordings.isEmpty() && known.isEmpty()) return emptyList()
        val byName = songs.groupBy { SongTitles.song(it.title) }.mapValues { (_, copies) -> Song(copies.first().title, copies) }
        val byRecording = HashMap<String, Song>()
        for (song in byName.values) for (copy in song.copies) mbidOrNull(copy.recordingMbid)?.let { byRecording.putIfAbsent(it, song) }

        // A recording is the song tagged with its id, failing that the song of its name.
        val counted = LinkedHashMap<Song, Long>()
        val rough = byName.values.flatMapTo(HashSet()) { song -> song.copies.map { rough(it.title) } }
        for (recording in recordings.sortedWith(compareByDescending<PopularRecording> { it.listeners }.thenByDescending { it.listens })) {
            val song = recording.recordingMbid?.let(::mbidOrNull)?.let(byRecording::get)?.takeIf { SongTitles.sameVersion(it.title, recording.title) }
                ?: recording.title.takeIf { rough(it) in rough }?.let { byName[SongTitles.song(it)] } ?: continue
            counted.putIfAbsent(song, recording.listeners)
        }

        // Where only a note differs, as in "Song (From the Film)", it is likely the same song, but it says nothing sure about its place.
        val byWork by lazy { byName.values.filter { !part.containsMatchIn(it.title) }.groupBy { SongTitles.version(it.title) } }
        fun likely(title: String): Song? = if (part.containsMatchIn(title)) null else byWork[SongTitles.version(title)]?.let { same -> same.firstOrNull { SongTitles.ordinary(it.title) == null } ?: same.first() }
        val festive = songs.groupBy { it.album }.filter { (album, held) -> album.isNotEmpty() && SeasonalAlbums.isSeasonal(album, "", emptyList(), held.map { it.title }) }.keys
        val listed = LinkedHashSet<Song>()
        val unsure = LinkedHashMap<Song, Int>()
        for (title in known) {
            val song = byName[SongTitles.song(title)]
            if (song == null) likely(title)?.let { unsure.putIfAbsent(it, listed.size) }
            else if (SeasonalAlbums.isChristmasSong(title) || season.containsMatchIn(title) || song.copies.any { it.album in festive }) unsure.putIfAbsent(song, listed.size)
            else listed.add(song)
        }
        val listedAt = listed.withIndex().associate { it.value to it.index }
        val countedAt = counted.keys.withIndex().associate { it.value to it.index }
        fun weight(song: Song): Double {
            val heard = countedAt[song]
            // A short list is all Deezer has of the artist: a song missing there is a gap, often a very big hit, and no verdict.
            val listedPlace = listedAt[song]?.let { if (isNew(song, today)) maxOf(it, heard?.minus(LIFT) ?: LIFT) else it }
            val place = listedPlace ?: if (song in unsure) heard ?: unsure[song] else if (known.size < WHOLE) heard else null
            return DEEZER / (NEAR + (place ?: FAR)) + 1 / (NEAR + (heard ?: FAR))
        }
        val order = (listed + counted.keys + unsure.keys).sortedByDescending(::weight)

        // The ordinary version stands in for any other that is held beside it; those follow at the end.
        val ordered = LinkedHashSet<Song>()
        val versions = ArrayList<Song>()
        for (song in order) {
            val ordinary = SongTitles.ordinary(song.title)?.let { byName[SongTitles.song(it)] }
            ordered.add(ordinary ?: song)
            if (ordinary != null) versions.add(song)
        }
        ordered.addAll(versions)

        val figures = counted.values.sortedDescending()
        var last = ordered.size + 1L
        return ordered.mapIndexed { i, song ->
            // A song newer than ListenBrainz's answer has no figure of its own; there must still be one for each place.
            last = figures.getOrNull(i)?.takeIf { it > 0 } ?: if (known.isEmpty()) 0 else maxOf(1, last - 1)
            RankedSong(song.copies.map { it.id }, last)
        }
    }

    /** Out for less than a year, by its oldest copy. Where only the year is known, the middle of it stands for the day. */
    private fun isNew(song: Song, today: LocalDate) = isNew(song.copies.map { it.released }, today)
    internal fun isNew(released: List<String?>, today: LocalDate): Boolean = released.all { copy ->
        val date = copy ?: return false
        val day = runCatching { LocalDate.parse(date.take(10)) }.getOrNull() ?: date.take(4).toIntOrNull()?.let { LocalDate.of(it, 7, 1) } ?: return false
        day > today.minusYears(1)
    }

    // Tried on 32 artists of a real library.
    private const val DEEZER = 2.5
    private const val NEAR = 6.0
    private const val FAR = 60
    internal const val LIFT = 10
    /** The list ends at 100; a few of those are left out as doubles. */
    private const val WHOLE = 90
    /** Songs whose place on a list of December says little; with [SeasonalAlbums.isChristmasSong]. */
    internal val season = Regex("\\b(december|holidays?|santa|sleigh|reindeer|snowman)\\b", RegexOption.IGNORE_CASE)
    private val part = Regex("\\b(part|pt|parts|vol|volume|no)\\b\\.?\\s*(\\d|[ivx]+\\b|one|two)", RegexOption.IGNORE_CASE)

    /** Cheap and only ever too generous, so that thousands of recordings of songs not held here cost nothing. */
    private fun rough(title: String): String {
        val end = listOf(title.indexOfAny(charArrayOf('(', '['), 1), title.indexOf(" - ")).filter { it > 0 }.minOrNull() ?: title.length
        val plain = if (title.all { it.code < 128 }) title else Normalizer.normalize(title, Normalizer.Form.NFKD)
        val letters = StringBuilder(4)
        for (i in 0 until minOf(end, plain.length)) if (plain[i].isLetterOrDigit()) { letters.append(plain[i].lowercaseChar()); if (letters.length == 4) break }
        return letters.toString()
    }
}
