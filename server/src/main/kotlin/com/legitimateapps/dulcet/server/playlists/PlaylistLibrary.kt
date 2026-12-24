package com.legitimateapps.dulcet.server.playlists

import com.legitimateapps.dulcet.server.HomeStorefront
import com.legitimateapps.dulcet.server.RadioLibrary
import com.legitimateapps.dulcet.server.SeasonalAlbums
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.discover.FirstReleases
import com.legitimateapps.dulcet.server.discover.SongTitles
import com.legitimateapps.dulcet.server.fold
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The songs a playlist is made from: one entry per recording of the folders an account may read, with its best copy.
 * Unlike [RadioLibrary] it keeps live takes, remixes, demos and skits as entries of their own, marked, because a person
 * may ask for one and must not get one unasked. A song's number is short, since a model has to repeat it, and holds for
 * this instance only. Holds nothing about any account.
 */
class PlaylistLibrary private constructor(val songs: List<Song>, val artists: Map<String, Artist>, private val tagCounts: Map<String, Int>) {
    enum class Kind(val mark: String) {
        SONG(""), LIVE(" [LIVE]"), REMIX(" [REMIX]"), DEMO(" [DEMO]"), ACOUSTIC(" [ACOUSTIC]"), INSTRUMENTAL(" [INSTRUMENTAL]"), OTHER(" [OTHER TAKE]"), BETWEEN(" [INTRO/SKIT]")
    }
    class Credit(val id: String, val name: String)
    class Song(
        val n: Int, val track: String, val title: String, val artistId: String, val artist: String, val albumId: String, val album: String, val year: Int?, val listeners: Long, val seconds: Int,
        val kind: Kind, /** The number of the usual recording, for another take of it. */ val original: Int?, val christmas: Boolean,
        /** How loud the recording is, 0 the loudest, and how far it moves between its quiet and its loud parts; null until measured. */
        val loudness: Double?, val swing: Double?,
        /** Rarest first, which says the most. */ val tags: List<String>,
        /** When the first copy of it came to the server. */ val created: Long, val copies: List<String>, val credits: List<Credit>, internal val work: String,
    ) { internal val folded = fold(title) }
    class Artist(val id: String, val name: String, /** Its usual recordings. */ val songs: List<Song>, /** Everything it is on, other takes and other people's records too. */ val credited: List<Song>, val tags: List<String>) {
        val from: Int? = songs.mapNotNull { it.year }.minOrNull()
        val to: Int? = songs.mapNotNull { it.year }.maxOrNull()
        val fame: Long = songs.map { it.listeners }.sortedDescending().take(5).let { if (it.isEmpty()) 0 else it.sum() / 5 }
        internal val middle = ((from ?: 2000) + (to ?: 2020)) / 2.0
    }

    val songOf: Map<String, Song> = HashMap<String, Song>(songs.size * 2).also { all -> songs.forEach { song -> song.copies.forEach { all[it] = song } } }
    fun song(n: Int): Song? = songs.getOrNull(n - 1)

    // ---- names -------------------------------------------------------------------------------------------------

    private val byName: Map<String, List<Artist>> = artists.values.groupBy { key(it.name) }
    /** The artists a name means, best known first: that very name, else the names it is part of. */
    fun find(name: String): List<Artist> {
        val wanted = key(name).ifEmpty { return emptyList() }
        byName[wanted]?.let { return it.sortedByDescending(Artist::fame) }
        return byName.asSequence().filter { (own, _) -> (wanted in own || own in wanted) && minOf(own.length, wanted.length) >= 4 }.flatMap { it.value }.sortedByDescending(Artist::fame).take(3).toList()
    }
    private val byTitle: Map<String, List<Song>> = HashMap<String, MutableList<Song>>().also { all ->
        for (song in songs) setOf(titleKey(song.title), shortKey(song.title)).forEach { all.getOrPut(it) { ArrayList(1) }.add(song) }
    }
    /** Every recording of "Artist – Title", the usual one first; without an artist, everything of that title. */
    fun recordings(artist: String, title: String): List<Song> {
        val who = key(artist)
        fun byThem(song: Song) = who.isEmpty() || (song.credits.map { it.name } + song.artist).any { name -> key(name).let { it == who || (minOf(it.length, who.length) >= 4 && (it in who || who in it)) } }
        var found = setOf(titleKey(title), shortKey(title)).flatMap { byTitle[it].orEmpty() }.distinct().filter(::byThem)
        if (found.isEmpty() && who.isNotEmpty()) {
            val short = shortKey(title)
            if (short.length >= 5) found = find(artist).firstOrNull()?.credited.orEmpty().filter { song -> key(song.title).let { short in it || (it.length >= 6 && it in short) } }
        }
        return found.sortedWith(compareBy<Song>({ it.kind != Kind.SONG }, { -it.listeners }, { it.n }))
    }
    /** The one recording that name most likely means, a take named in the title before the usual one. */
    fun recording(artist: String, title: String): Song? = recordings(artist, title).let { found -> found.firstOrNull { titleKey(it.title) == titleKey(title) } ?: found.firstOrNull() }

    // ---- likeness ----------------------------------------------------------------------------------------------

    private fun rarity(tag: String) = log2(1 + songs.size.toDouble() / (tagCounts[tag] ?: 1))
    private fun unit(weights: Map<String, Double>): Map<String, Double> = sqrt(weights.values.sumOf { it * it }).let { length -> if (length == 0.0) emptyMap() else weights.mapValues { it.value / length } }
    private fun together(a: Map<String, Double>, b: Map<String, Double>): Double = (if (a.size > b.size) b to a else a to b).let { (few, many) -> few.entries.sumOf { it.value * (many[it.key] ?: 0.0) } }
    private val tasteOf = ConcurrentHashMap<String, Map<String, Double>>()
    private fun taste(artist: String): Map<String, Double> = tasteOf.getOrPut(artist) {
        val own = artists[artist]?.songs.orEmpty(); val shares = HashMap<String, Double>()
        for (song in own) for (tag in song.tags) shares.merge(tag, rarity(tag) / own.size, Double::plus)
        unit(shares)
    }
    /** The artists tagged and dated most like [artist], closest first, each with how close it is. */
    fun alike(artist: Artist): List<Pair<Artist, Double>> = artists.values.asSequence().filter { it.id != artist.id }
        .map { it to together(taste(artist.id), taste(it.id)) * exp(-abs(it.middle - artist.middle) / 25) }.filter { it.second > 0 }.sortedWith(compareByDescending<Pair<Artist, Double>> { it.second }.thenBy { it.first.id }).toList()
    /** The songs closest to [seeds] by tags, artist, year, loudness and movement, closest first. */
    fun close(seeds: List<Song>): List<Song> {
        fun tags(song: Song) = unit(song.tags.associateWith(::rarity))
        val wanted = seeds.map(::tags); val theirs = seeds.map { it.artistId }.toSet(); val taken = seeds.map { it.n }.toSet()
        val year = seeds.mapNotNull { it.year }.average().takeIf { !it.isNaN() } ?: 2010.0
        val loudness = seeds.mapNotNull { it.loudness }.average().takeIf { !it.isNaN() }; val swing = seeds.mapNotNull { it.swing }.average().takeIf { !it.isNaN() }
        val byArtist = HashMap<String, Double>()
        return songs.asSequence().filter { it.kind == Kind.SONG && it.n !in taken }.map { song ->
            val own = tags(song); var score = 0.6 * wanted.maxOf { together(own, it) } + 0.4 * byArtist.getOrPut(song.artistId) { theirs.maxOf { together(taste(song.artistId), taste(it)) } }
            song.year?.let { score *= exp(-abs(it - year) / 18) }
            if (loudness != null && song.loudness != null) score *= exp(-abs(song.loudness - loudness) / 12)
            if (swing != null && song.swing != null) score *= exp(-abs(song.swing - swing) / 15)
            song to score
        }.sortedWith(compareByDescending<Pair<Song, Double>> { it.second }.thenBy { it.first.n }).map { it.first }.toList()
    }
    /** The tags a name means: that very tag, else the tags it is part of. */
    fun tags(name: String): Set<String> { val wanted = key(name); return tagCounts.keys.filter { key(it) == wanted }.ifEmpty { tagCounts.keys.filter { wanted.isNotEmpty() && wanted in key(it) } }.toSet() }

    val quietest: Double by lazy { share(songs.mapNotNull { it.loudness }, 0.25) }
    val loudest: Double by lazy { share(songs.mapNotNull { it.loudness }, 0.75) }
    val steadiest: Double by lazy { share(songs.mapNotNull { it.swing }, 0.25) }
    val widest: Double by lazy { share(songs.mapNotNull { it.swing }, 0.75) }
    private fun share(values: List<Double>, at: Double) = values.sorted().let { if (it.isEmpty()) Double.NaN else it[((it.size - 1) * at).toInt()] }

    companion object {
        private val notWords = Regex("[^\\p{L}\\p{N}]+")
        private val featured = Regex("[(\\[](feat|ft|with|featuring)\\b.*?[)\\]]|\\b(feat|ft)\\.? .*$")
        private val inBrackets = Regex("[(\\[].*?[)\\]]")
        private val year = Regex("^(19|20)\\d\\d")
        /** Takes a radio station plays like any other song, and a playlist should know apart. */
        private val otherSound = Regex("\\b(acoustic|sped up|slowed|stripped|rough|early version|orchestral)\\b")
        /** For comparing names as people type them: "The Beatles", "the beatles" and "The Beatles!" are one. */
        fun key(text: String): String = fold(text).replace("&", "and").replace(notWords, "")
        private fun titleKey(title: String) = key(fold(title).replace(featured, ""))
        private fun shortKey(title: String) = key(fold(title).substringBeforeLast(" - ").replace(inBrackets, "")).ifEmpty { titleKey(title) }

        private fun kind(title: String, seconds: Double, liveAlbum: Boolean, album: String): Kind {
            val note = RadioLibrary.note(title)
            // "Sweeter Rain (Prelude)" is not the song, a "Prelude in C" is one.
            if (seconds < SHORTEST_SECONDS || RadioLibrary.between.containsMatchIn(fold(title)) || "prelude" in note) return Kind.BETWEEN
            val said = (RadioLibrary.otherTakeNote.find(note) ?: otherSound.find(note))?.value
            return when {
                said == null -> if (!liveAlbum) Kind.SONG else if (Regex("live|unplugged|sessions?").containsMatchIn(fold(album))) Kind.LIVE else Kind.OTHER
                said in setOf("live", "unplugged", "session", "sessions") -> Kind.LIVE
                said.startsWith("remix") || said == "mix" -> Kind.REMIX
                said == "acoustic" -> Kind.ACOUSTIC
                said in setOf("instrumental", "karaoke") -> Kind.INSTRUMENTAL
                said.startsWith("demo") || said.startsWith("rehearsal") || said.startsWith("outtake") || said.startsWith("take") -> Kind.DEMO
                else -> Kind.OTHER
            }
        }
        /** How far a recording moves, in LU, from the histogram of its loudness: between its quieter seventh and its loudest twentieth. */
        internal fun swing(blocks: String?): Double? {
            val counts = blocks?.split(',')?.mapNotNull { part -> part.split(':').takeIf { it.size == 2 }?.let { (at, many) -> (at.toIntOrNull() ?: return@mapNotNull null) to (many.toLongOrNull() ?: return@mapNotNull null) } }?.filter { it.first > -600 }?.sortedBy { it.first } ?: return null
            val all = counts.sumOf { it.second }.takeIf { it >= 50 } ?: return null
            fun at(share: Double): Double { var seen = 0L; for ((value, many) in counts) { seen += many; if (seen >= share * all) return value / 10.0 }; return counts.last().first / 10.0 }
            return ((at(0.95) - at(0.15)) * 10).roundToInt() / 10.0
        }

        /** [visible] is the caller's catalog predicate over `track t`. */
        fun read(ctx: ServerContext, visible: String): PlaylistLibrary {
            class Album(val name: String, val collection: Boolean, val year: Int?, val known: Boolean, val full: Boolean, val live: Boolean, val reissue: Boolean)
            class Row(val id: String, val title: String, val albumId: String, val artistId: String, val artist: String, val own: Boolean, val seconds: Double, val year: Int?, val listeners: Long, val created: Long, val gain: Double?, val swing: Double?, val disc: Int, val no: Int)
            fun year(date: String?) = date?.let { year.find(it)?.value?.toInt() }
            val albums = HashMap<String, Album>(); val albumTags = HashMap<String, Pair<String, String>>(); val names = HashMap<String, String>()
            val tagsOf = HashMap<String, MutableList<String>>(); val credits = HashMap<String, MutableList<Credit>>(); val spelled = HashMap<String, HashMap<String, Int>>()
            lateinit var rows: List<Row>
            ctx.db.read {
                val keys = HashMap<String, String>()
                query("SELECT g.track_id,g.genre FROM track_genre g JOIN track t ON t.id=g.track_id WHERE $visible ORDER BY g.track_id,g.genre") {
                    val tag = it.string("genre"); val key = keys.getOrPut(tag) { RadioLibrary.genreKey(tag) }
                    if (key.isNotEmpty()) { spelled.getOrPut(key) { HashMap() }.merge(tag, 1, Int::plus); tagsOf.getOrPut(it.string("track_id")) { ArrayList(4) }.let { own -> if (key !in own) own.add(key) } }
                }
                query("SELECT a.track_id,a.artist_id,a.name FROM track_artist a JOIN track t ON t.id=a.track_id WHERE a.role='artist' AND $visible ORDER BY a.track_id,a.position") { credits.getOrPut(it.string("track_id")) { ArrayList(1) }.add(Credit(it.string("artist_id"), it.string("name"))) }
                query("""SELECT al.id,al.name,al.album_artist,al.compilation,al.song_count,f.released,f.compilation AS collected FROM album al
                        LEFT JOIN album_first_release f ON al.mbz_album_id<>'' AND f.mbz_album_id=lower(al.mbz_album_id)""") {
                    val title = fold(it.string("name")); val collected = it.intOrNull("collected"); val released = it.stringOrNull("released")?.takeIf { date -> FirstReleases.lastDay(date) != null }
                    albumTags[it.string("id")] = it.string("name") to it.string("album_artist")
                    albums[it.string("id")] = Album(it.string("name"), it.bool("compilation") || collected == 1 || (collected == null && RadioLibrary.collection.containsMatchIn(title)), year(released), released != null,
                        it.int("song_count") >= HomeStorefront.FULL_ALBUM_SONGS, RadioLibrary.liveAlbum.containsMatchIn(title), RadioLibrary.reissue.containsMatchIn(title))
                }
                query("SELECT id,name FROM artist") { names[it.string("id")] = it.string("name") }
                // In the order the file has them: these rows are long, and album by album would be a jump for each.
                rows = query("""SELECT t.id,t.title,t.album_id,t.artist_id,t.artist,t.album_artist_id,t.duration,COALESCE(t.release_date,CAST(t.year AS TEXT)) AS released,COALESCE(p.listeners,0) AS listeners,t.created,t.measured_track_gain,t.loudness_blocks,COALESCE(t.disc_no,1) AS disc,COALESCE(t.track_no,9999) AS no
                        FROM track t LEFT JOIN track_popularity p ON p.track_id=t.id WHERE $visible""") {
                    Row(it.string("id"), it.string("title"), it.string("album_id"), it.string("artist_id"), it.string("artist"), it.string("album_artist_id") == it.string("artist_id"), it.double("duration"), year(it.stringOrNull("released")), it.long("listeners"), it.long("created"), it.doubleOrNull("measured_track_gain"), swing(it.stringOrNull("loudness_blocks")), it.int("disc"), it.int("no"))
                }.sortedWith(compareBy({ it.albumId }, { it.disc }, { it.no }, { it.id }))
            }
            val spelling = spelled.mapValues { (_, ways) -> ways.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).first().key }
            val common = HashMap<String, Int>(); tagsOf.values.forEach { own -> own.forEach { common.merge(spelling.getValue(it), 1, Int::plus) } }
            val christmas = rows.groupBy { it.albumId }.filter { (id, own) -> albumTags[id]?.let { (name, artist) -> SeasonalAlbums.isSeasonal(name, artist, own.flatMap { tagsOf[it.id].orEmpty() }.toSet(), own.map { it.title }) } == true }.keys
            class Copy(val row: Row, val album: Album?, val at: Int) { val kind: Kind = kind(row.title, row.seconds, album?.live == true, album?.name.orEmpty()) }
            class Entry(val best: Copy, val copies: List<Copy>, val work: String, val original: Entry?) { var n = 0 }
            val entries = ArrayList<Entry>()
            rows.mapIndexed { at, row -> Copy(row, albums[row.albumId], at) }.groupBy { it.row.artistId to if (it.kind == Kind.BETWEEN) "~${it.row.id}" else RadioLibrary.name(it.row.title) }.forEach { (own, copies) ->
                val takes = copies.groupBy { it.kind to if (it.kind == Kind.SONG) "" else fold(RadioLibrary.note(it.row.title)) }
                var first: Entry? = null
                for ((_, same) in takes.entries.sortedWith(compareBy({ it.key.first != Kind.SONG }, { -it.value.maxOf { copy -> copy.row.listeners } }))) {
                    val best = same.minWith(compareBy<Copy>({ it.album?.collection ?: true }, { !it.row.own }, { it.album?.full != true }, { -it.row.listeners }, { it.album?.year ?: it.row.year ?: 9999 }, { it.row.id }))
                    Entry(best, same, own.second, first).also { entries.add(it); if (first == null) first = it }
                }
            }
            entries.sortWith(compareBy<Entry>({ fold(it.best.row.artist) }, { it.best.album?.year ?: it.best.row.year ?: 9999 }, { it.best.at }))
            entries.forEachIndexed { i, entry -> entry.n = i + 1 }
            val songs = entries.map { entry ->
                val row = entry.best.row
                // The earliest a copy could have come out. A collection's date says nothing about its songs.
                val year = entry.copies.mapNotNull { copy -> if (copy.album == null || copy.album.collection) null else if (copy.album.known) copy.album.year else if (copy.album.reissue) null else copy.row.year }.minOrNull() ?: entry.copies.mapNotNull { it.row.year }.minOrNull()
                val tags = entry.copies.flatMap { tagsOf[it.row.id].orEmpty() }.distinct().map(spelling::getValue).sortedWith(compareBy({ common[it] }, { it }))
                Song(entry.n, row.id, row.title, row.artistId, row.artist, row.albumId, entry.best.album?.name.orEmpty(), year, entry.copies.maxOf { it.row.listeners }, row.seconds.roundToInt(), entry.best.kind, entry.original?.n,
                    row.albumId in christmas || SeasonalAlbums.isChristmasSong(row.title), row.gain?.let { ((-18 - it) * 10).roundToInt() / 10.0 }, row.swing, tags, entry.copies.minOf { it.row.created }, entry.copies.map { it.row.id },
                    credits[row.id]?.distinctBy { it.id } ?: listOf(Credit(row.artistId, row.artist)), entry.work)
            }
            val credited = HashMap<String, MutableList<Song>>(); songs.forEach { song -> song.credits.forEach { credited.getOrPut(it.id) { ArrayList() }.add(song) } }
            val own = songs.filter { it.kind == Kind.SONG }.groupBy { it.artistId }
            val artists = (credited.keys + own.keys).associateWith { id ->
                val theirs = own[id].orEmpty(); val shares = HashMap<String, Int>(); theirs.forEach { song -> song.tags.forEach { shares.merge(it, 1, Int::plus) } }
                val tags = shares.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value.toDouble() / theirs.size * log2(1 + songs.size.toDouble() / common.getValue(it.key)) }.thenBy { it.key }).take(4).map { it.key }
                Artist(id, names[id] ?: (theirs.firstOrNull() ?: credited.getValue(id).first()).artist, theirs, credited[id].orEmpty(), tags)
            }
            return PlaylistLibrary(songs, artists, common)
        }
        private const val SHORTEST_SECONDS = 60.0
    }
}
