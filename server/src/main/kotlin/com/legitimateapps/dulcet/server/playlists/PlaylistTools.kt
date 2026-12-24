package com.legitimateapps.dulcet.server.playlists

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.fold
import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary.Companion.key
import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary.Kind
import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary.Song
import com.legitimateapps.dulcet.server.v1.j
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.serialization.json.*

/** A finished list as its maker handed it over. */
class PlaylistDraft(val title: String, val description: String, val songs: List<Pair<Song, String>>, val missing: List<Pair<String, String>>)

/**
 * What a playlist maker can do: look through the library as [listener] knows it, and hand over one list. Reading needs
 * no further check, because the library holds only what this listener may hear; the list is checked here before it counts.
 */
class PlaylistTools(private val db: Db, val listener: PlaylistListener, private val seed: Long, /** Notes of songs that stay in a list being updated. */ private val notes: Map<Song, String> = emptyMap(), /** Songs the listener put in, and those they took out. */ internal val own: Set<Song> = emptySet(), private val removed: Set<Song> = emptySet()) {
    private val library = listener.library
    private val shown = LinkedHashSet<Song>()
    /** Every song that came up so far, in order. */
    @Volatile var seen: List<Song> = emptyList(); private set
    /** What the maker is doing, for the person waiting: a word and what it is about. */
    @Volatile var step: JsonObject = j("kind" to "thinking"); private set
    @Volatile var draft: PlaylistDraft? = null; private set

    /** The answer to one call, and whether it went wrong. A model reads both, so a mistake is told in words it can act on. */
    @Synchronized fun call(name: String, given: JsonObject): Pair<String, Boolean> {
        val args = Arguments(given)
        return try {
            when (name) {
                "look_up" -> { step = j("kind" to "lookup", "count" to args.texts("songs").size); lookUp(args.texts("songs").take(150)) }
                "songs_by_artist" -> { step = j("kind" to "artists", "names" to args.texts("artists").take(2)); byArtist(args.texts("artists").take(12), args.flag("versions") ?: false, args.number("limit") ?: 60) }
                "find_songs" -> { step = j("kind" to "library", "names" to args.texts("genres").take(2)); find(args) }
                "similar" -> { step = j("kind" to "similar"); similar(args.numbers("songs"), args.texts("artists").take(5), args.number("limit") ?: 40) }
                "lyrics" -> { step = j("kind" to "lyrics", "count" to args.numbers("read").size); lyrics(args.texts("search").take(12), args.numbers("read").take(12), args.number("limit") ?: 40) }
                "my_listening" -> { step = j("kind" to "listening"); listening(args.text("view") ?: "lately", args.number("limit") ?: 60, args.number("per_artist") ?: 6) }
                "check_order" -> { step = j("kind" to "order"); check(args.numbers("songs").take(MOST_SONGS)) }
                "save_playlist" -> { step = j("kind" to "saving"); save(args) }
                else -> return "There is no tool of that name." to true
            } to false
        } catch (e: IllegalArgumentException) { "That didn't work: ${e.message}" to true } finally { if (seen.size != shown.size) seen = shown.toList() }
    }

    private fun row(song: Song, album: Boolean = false, tags: Int = 2): String { shown.add(song); return listener.row(song, album, tags) }
    private fun short(song: Song): String { shown.add(song); return "${song.n} ${song.title}${song.kind.mark} ${PlaylistListener.time(song.seconds)} ${PlaylistListener.people(song.listeners)}${listener.mine(song)}" }
    private fun spread(songs: Iterable<Song>, perArtist: Int, limit: Int): List<Song> { val had = HashMap<String, Int>(); return songs.asSequence().filter { had.merge(it.artistId, 1, Int::plus)!! <= perArtist }.take(limit.coerceIn(1, 200)).toList() }

    private fun lookUp(asked: List<String>): String {
        val here = ArrayList<String>(); val missing = ArrayList<String>()
        for (one in asked) {
            val parts = one.trim().split(dash, 2); val artist = if (parts.size == 2) parts[0] else ""; val title = parts.last()
            val found = library.recordings(artist, title); val songs = found.filter(listener::wanted)
            if (songs.isEmpty()) {
                val theirs = if (artist.isEmpty()) null else library.find(artist).firstOrNull { key(it.name) == key(artist) }
                missing.add(one.trim() + if (found.isNotEmpty() || listener.refuses(artist)) " (I don't want this artist)" else if (theirs != null) " (we have ${theirs.songs.size} others by them)" else "")
            } else if (artist.isEmpty()) songs.filter { it.kind == Kind.SONG }.ifEmpty { songs }.take(6).forEach { here.add(row(it, tags = 0)) }
            else here.add(row(songs[0], tags = 0) + songs.drop(1).filter { it.kind != Kind.SONG }.take(3).let { others -> if (others.isEmpty()) "" else " (also ${others.joinToString { "${it.n}${it.kind.mark}" }})" })
        }
        return (here + if (missing.isEmpty()) emptyList() else listOf("Not here: ${missing.joinToString("; ")}")).joinToString("\n").ifEmpty { "Name some songs, each as Artist – Title." }
    }

    fun byArtist(names: List<String>, versions: Boolean, limit: Int): String = names.flatMap { name ->
        val found = library.find(name)
        if (listener.refuses(name)) listOf("## $name: I don't want this artist.")
        else if (found.isEmpty()) listOf("## $name: none here.")
        else found.take(if (key(found[0].name) == key(name)) 1 else 2).flatMap { artist ->
            val all = artist.credited.filter { listener.wanted(it) && (versions || it.kind == Kind.SONG) }; val (own, guest) = all.partition { it.artistId == artist.id }
            val listed = own.sortedByDescending { it.listeners + listener.of(it).plays * 20_000L }.take(limit.coerceIn(1, 400)).toSet()
            buildList {
                add("## ${artist.name}: ${all.size} songs here, ${artist.from ?: "?"}–${artist.to ?: "?"}, ${artist.tags.joinToString("; ")}. I've played ${all.count { listener.of(it).plays > 0 }} of them, ${all.sumOf { listener.of(it).plays }} plays${if (own.size > listed.size) ". The ${listed.size} best known" else ""}")
                own.filter { it in listed }.sortedWith(compareBy({ it.year ?: 9999 }, { it.album }, { it.n })).groupBy { it.album to it.year }.forEach { (album, songs) -> add("${album.first} (${album.second ?: "?"}): ${songs.joinToString(" | ", transform = ::short)}") }
                if (guest.isNotEmpty()) add("On others' records: " + guest.sortedByDescending { it.listeners }.take(15).joinToString(" | ") { row(it, tags = 0) })
            }
        }
    }.joinToString("\n").ifEmpty { "Name one or more artists." }

    private fun find(args: Arguments): String {
        val versions = args.flag("versions") ?: false; var songs = library.songs.filter { listener.wanted(it) && (versions || it.kind == Kind.SONG) }; var note = ""
        args.texts("genres").takeIf { it.isNotEmpty() }?.let { names ->
            names.filter { library.tags(it).isEmpty() }.let { if (it.isNotEmpty()) note = "No such tag here: ${it.joinToString()}. " }
            val wanted = names.flatMap(library::tags).toSet(); songs = songs.filter { song -> song.tags.any { it in wanted } }
        }
        args.texts("not_genres").flatMap(library::tags).toSet().let { unwanted -> if (unwanted.isNotEmpty()) songs = songs.filter { song -> song.tags.none { it in unwanted } } }
        args.number("from_year")?.let { from -> songs = songs.filter { it.year != null && it.year >= from } }
        args.number("to_year")?.let { to -> songs = songs.filter { it.year != null && it.year <= to } }
        args.texts("title").map(::fold).filter(String::isNotEmpty).let { words -> if (words.isNotEmpty()) songs = songs.filter { song -> words.any { it in song.folded } } }
        args.text("arrived_since")?.let { said ->
            val since = (runCatching { LocalDate.parse(said) }.getOrNull() ?: throw IllegalArgumentException("arrived_since is a day such as 2026-12-01")).plusDays(1).atStartOfDay(listener.now.zone).toInstant().toEpochMilli()
            songs = songs.filter { it.created >= since }
        }
        args.flag("seasonal")?.let { seasonal -> songs = songs.filter { it.christmas == seasonal } }
        args.decimal("min_minutes")?.let { least -> songs = songs.filter { it.seconds >= least * 60 } }
        args.decimal("max_minutes")?.let { most -> songs = songs.filter { it.seconds <= most * 60 } }
        when (args.text("heard")) {
            "mine" -> songs = songs.filter { listener.of(it).run { plays > 0 || favorite } }
            "new to me" -> songs = songs.filter { listener.of(it).plays == 0 }
            "left behind" -> songs = songs.filter { listener.of(it).run { plays >= 8 && listener.daysSince(last) > 365 && last != null } }
        }
        when (args.text("fame")) { "well known" -> songs = songs.filter { it.listeners >= 20_000 }; "lesser known" -> songs = songs.filter { it.listeners in 1..7999 } }
        when (args.text("sound")) {
            "quiet" -> songs = songs.filter { it.loudness != null && it.loudness <= library.quietest }
            "loud" -> songs = songs.filter { it.loudness != null && it.loudness >= library.loudest }
            "big swings" -> songs = songs.filter { it.swing != null && it.swing >= library.widest }
            "steady" -> songs = songs.filter { it.swing != null && it.swing <= library.steadiest }
        }
        val known = compareByDescending<Song> { it.listeners }.thenBy { it.n }
        val sorted = when (args.text("sort")) {
            "my plays" -> songs.sortedWith(compareByDescending<Song> { listener.of(it).plays }.then(known))
            "newest" -> songs.sortedWith(compareByDescending<Song> { it.year ?: 0 }.then(known))
            "oldest" -> songs.sortedWith(compareBy<Song> { it.year ?: 9999 }.then(known))
            "shuffled" -> songs.shuffled(Random(seed + songs.size))
            else -> songs.sortedWith(known)
        }
        val per = (args.number("per_artist") ?: 3).coerceAtLeast(1); val listed = spread(sorted, per, args.number("limit") ?: 60)
        return "$note${songs.size} songs match; ${listed.size} shown, at most $per an artist.\n${listed.joinToString("\n") { row(it) }}"
    }

    fun similar(numbers: List<Int>, artists: List<String>, limit: Int): String {
        val told = artists.map { name ->
            val artist = library.find(name).firstOrNull()
            if (artist == null) "## $name: none here. Use what you know of them and look up artists we do have."
            else "## Tagged and dated most like ${artist.name} (${artist.tags.joinToString("; ")}): " + library.alike(artist).asSequence().map { it.first }.filter { !listener.refuses(it.name) && it.songs.isNotEmpty() }.take(limit.coerceIn(1, 40)).joinToString("; ") { "${it.name} (${it.songs.size}${listener.plays(it).let { plays -> if (plays > 0) ", $plays plays by me" else "" }})" }
        }
        val seeds = numbers.mapNotNull(library::song).take(8)
        val close = if (seeds.isEmpty()) emptyList() else listOf("## Closest by tags, year and loudness to ${seeds.joinToString { "${it.artist} – ${it.title}" }}. Tags are rough; your ear decides.\n" + spread(library.close(seeds).filter(listener::wanted), 2, limit.coerceAtMost(120)).joinToString("\n") { row(it) })
        return (told + close).joinToString("\n").ifEmpty { "Name a song number or an artist." }
    }

    private fun lyrics(phrases: List<String>, read: List<Int>, limit: Int): String {
        val told = read.map { n -> library.song(n)?.let { "## ${row(it, tags = 0)}\n${words(it)?.take(1800) ?: "No lyrics here."}" } ?: "## $n: no song of that number." }
        val found = phrases.map { phrase ->
            val words = fold(phrase).replace(apostrophes, "").replace(notWords, " ").trim()
            if (words.isEmpty()) return@map "## “$phrase”: 0 songs"
            var how = "as a phrase"; var hits = lines("\"$words\"")
            if (hits.isEmpty() && ' ' in words) { how = "with all the words"; hits = lines(words.split(' ').joinToString(" AND ") { "\"$it\"" }) }
            val songs = hits.mapNotNull { (track, lines) -> library.songOf[track]?.let { it to lines } }.filter { (song, _) -> song.kind == Kind.SONG && listener.wanted(song) }.distinctBy { it.first }.sortedByDescending { (song, _) -> song.listeners + listener.of(song).plays * 5000L }
            val text = songs.toMap()
            "## “$phrase”: ${songs.size} songs $how\n" + spread(songs.map { it.first }, 2, limit).joinToString("\n") { "${row(it, tags = 0)} — ${excerpt(text.getValue(it), words)}" }
        }
        return (told + found).joinToString("\n").ifEmpty { "Give phrases to search or song numbers to read." }
    }
    private fun lines(match: String): List<Pair<String, String>> = db.read { query("SELECT s.track_id,f.lines FROM lyric_index(?) f JOIN lyric_source s ON s.id=f.rowid ORDER BY f.rank LIMIT 400", match) { it.string("track_id") to it.string("lines") } }
    /** The words of [song], from the first of its copies that has any. */
    fun words(song: Song): String? = db.read { song.copies.firstNotNullOfOrNull { copy -> string("SELECT f.lines FROM lyric_source s JOIN lyric_index f ON f.rowid=s.id WHERE s.track_id=?", copy)?.takeIf(String::isNotBlank) } }
    /** The line that holds [words], or most of them, with the one after it. */
    private fun excerpt(text: String, words: String): String {
        val lines = text.lines(); val plain = lines.map { " ${fold(it).replace(apostrophes, "").replace(notWords, " ").trim()} " }; val each = words.split(' ')
        val at = plain.indices.firstOrNull { " $words " in plain[it] } ?: plain.indices.maxBy { i -> each.count { " $it " in plain[i] || i + 1 < plain.size && " $it " in plain[i + 1] } }
        return lines.subList(at, minOf(at + 2, lines.size)).joinToString(" / ").take(160)
    }

    private fun listening(view: String, limit: Int, perArtist: Int): String {
        fun plays(song: Song) = listener.of(song).plays
        fun days(song: Song) = listener.daysSince(listener.of(song).last)
        val songs = when (view) {
            "lately" -> listener.known.filter { days(it) <= 45 }.sortedWith(compareBy({ days(it) }, { -plays(it) }))
            "this year" -> listener.known.filter { days(it) <= 365 }.sortedByDescending(::plays)
            "hearts" -> listener.known.filter { listener.of(it).favorite }
            "left behind" -> listener.known.filter { plays(it) >= 8 && listener.of(it).last != null && days(it) > 365 }.sortedByDescending(::plays)
            else -> listener.known.sortedByDescending(::plays)
        }
        return "${songs.size} songs.\n${spread(songs, perArtist.coerceAtLeast(1), limit).joinToString("\n") { row(it) }}"
    }

    // ---- the list itself ---------------------------------------------------------------------------------------

    /** What must be put right before a list counts, and what its maker may want to look at again. */
    private fun faults(numbers: List<Int>): Pair<List<String>, List<String>> {
        val must = ArrayList<String>(); val look = ArrayList<String>(); val seen = HashMap<Pair<String, String>, Int>(); val songs = numbers.mapNotNull(library::song)
        fun name(song: Song) = "${song.n} ${song.artist} – ${song.title}"
        for (n in numbers) {
            val song = library.song(n)
            if (song == null) { must.add("$n is not a song number here."); continue }
            if (!listener.wanted(song)) { must.add("${name(song)}: I don't want this artist."); continue }
            if (song in removed) { must.add("${name(song)}: I took this out myself."); continue }
            seen.put(song.artistId to song.work, n)?.let { must.add("$n ${song.title} is the same song as $it.") }
            if (song.kind != Kind.SONG && song !in own) look.add("${name(song)} is not the usual recording${song.kind.mark}${song.original?.let { "; the original is $it" } ?: ""}.")
        }
        own.filter { it !in songs }.forEach { must.add("${name(it)}: I put this in myself, so it stays.") }
        songs.groupBy { key(it.title.replace(inBrackets, "")) }.filter { (title, same) -> title.isNotEmpty() && same.map { it.artistId }.toSet().size > 1 }.values.forEach { same -> look.add("Same title twice: ${same.joinToString(transform = ::name)}.") }
        songs.zipWithNext { a, b -> if (a.loudness != null && b.loudness != null && abs(a.loudness - b.loudness) >= 9) look.add("Big jump in loudness from ${a.n} ${a.title} (${a.loudness.toInt()}) to ${b.n} ${b.title} (${b.loudness.toInt()}).") }
        if (songs.map { it.artistId }.toSet().size > 2) songs.zipWithNext { a, b -> if (a.artistId == b.artistId) look.add("${a.artist} twice in a row: ${a.n}, ${b.n}.") }
        return must to look
    }
    private fun check(numbers: List<Int>): String {
        val (must, look) = faults(numbers); val songs = numbers.mapNotNull(library::song); val seconds = songs.sumOf { it.seconds }
        return buildList {
            add("${songs.size} songs, ${seconds / 3600} h ${"%02d".format(Locale.ROOT, seconds % 3600 / 60)} min.")
            val each = songs.groupingBy { it.artist }.eachCount(); val often = each.entries.filter { it.value > 1 }.sortedByDescending { it.value }.take(6)
            if (often.isNotEmpty() && each.size > 1) add("More than once: ${often.joinToString { "${it.key} ${it.value}" }}.")
            add("Decades: ${songs.groupingBy { (it.year ?: 0) / 10 * 10 }.eachCount().toSortedMap().entries.joinToString { "${if (it.key == 0) "?" else it.key.toString()}s ${it.value}" }}.")
            add("I've played ${songs.count { listener.of(it).plays > 0 }} of them before.")
            must.forEach { add("Must fix: $it") }; look.forEach { add("Look at: $it") }
            if (must.isEmpty() && look.isEmpty()) add("No doubles, wrong takes or jumps found.")
            add("Order, with loudness (0 is loudest) and how far it swings inside the song:")
            songs.forEachIndexed { i, song -> add("${i + 1}. ${song.n} ${song.artist} – ${song.title} (${song.year ?: "?"}) ${PlaylistListener.time(song.seconds)} loud ${song.loudness ?: "?"} swing ${song.swing ?: "?"}${listener.mine(song)}") }
        }.joinToString("\n")
    }
    private fun save(args: Arguments): String {
        val title = args.text("title")?.trim()?.take(200).orEmpty().ifEmpty { throw IllegalArgumentException("a playlist needs a title") }
        val listed = args.objects("songs").map { one -> (one.number("n") ?: throw IllegalArgumentException("every song needs its number as n")) to one.text("note")?.trim()?.take(200).orEmpty() }
        if (listed.isEmpty() || listed.size > MOST_SONGS) throw IllegalArgumentException("a playlist has 1 to $MOST_SONGS songs")
        val (must, look) = faults(listed.map { it.first })
        if (must.isNotEmpty()) return "Not saved. ${must.joinToString(" ")}"
        val songs = listed.map { (n, note) -> library.song(n)!!.let { it to note.ifEmpty { notes[it].orEmpty() } } }
        draft = PlaylistDraft(title, args.text("description")?.trim()?.take(500).orEmpty(), songs, args.objects("missing").take(40).mapNotNull { one -> one.text("title")?.let { (one.text("artist").orEmpty().take(200)) to it.take(200) } })
        return "Saved “$title”: ${songs.size} songs, ${songs.sumOf { it.first.seconds } / 60} min.${if (look.isEmpty()) "" else " Look at: ${look.joinToString(" ")} Save again if you change it."}"
    }

    /** Arguments as models write them: a lone word where a list belongs, a number in quotes, an empty value for none. */
    private class Arguments(private val given: JsonObject) {
        private fun value(name: String): JsonElement? = given[name]?.takeIf { it != JsonNull }
        fun text(name: String): String? = (value(name) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        fun number(name: String): Int? = decimal(name)?.toInt()
        fun decimal(name: String): Double? = text(name)?.let { it.toDoubleOrNull() ?: throw IllegalArgumentException("$name is a number") }
        fun flag(name: String): Boolean? = text(name)?.toBooleanStrictOrNull()
        fun texts(name: String): List<String> = when (val value = value(name)) { is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter(String::isNotBlank); is JsonPrimitive -> listOf(value.content).filter(String::isNotBlank); else -> emptyList() }
        fun numbers(name: String): List<Int> = texts(name).map { it.trim().toDoubleOrNull()?.toInt() ?: throw IllegalArgumentException("$name are song numbers") }
        fun objects(name: String): List<Arguments> = (value(name) as? JsonArray)?.map { Arguments(it as? JsonObject ?: j("n" to it)) }.orEmpty()
    }

    companion object {
        const val MOST_SONGS = 300
        private val dash = Regex("\\s+[–—-]\\s+")
        private val apostrophes = Regex("['’]")
        private val notWords = Regex("[^\\p{L}\\p{N}]+")
        private val inBrackets = Regex("[(\\[].*")
        /** The tools as a model reads them. Their words are part of how a playlist comes out, so they live beside the prompts. */
        val definitions: List<JsonObject> by lazy { Json.parseToJsonElement(PlaylistPrompts.text("tools.json")).jsonArray.map { it.jsonObject } }
    }
}
