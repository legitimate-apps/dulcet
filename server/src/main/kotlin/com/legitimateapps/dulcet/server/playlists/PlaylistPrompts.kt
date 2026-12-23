package com.legitimateapps.dulcet.server.playlists

import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary.Artist
import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary.Kind
import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary.Song
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Something that goes to the model with a request: what it is, how much of it, and its words, which the person asking may read too. */
class PlaylistFact(val kind: String, val name: String?, val count: Int?, val text: String)
/** What a request points at: an artist, an album, a track or a playlist. */
class PlaylistSeed(val type: String, val id: String)

/**
 * Puts together what a model gets. The instructions are the same for everybody and live in `resources/playlists`; everything
 * about the person asking comes from [PlaylistListener]. What rarely changes stands first, so that a model's cache holds it.
 */
class PlaylistPrompts(private val listener: PlaylistListener, private val tools: PlaylistTools) {
    private val library = listener.library
    private val now = listener.now
    private fun plays(song: Song) = listener.of(song).plays
    private fun days(song: Song) = listener.daysSince(listener.of(song).last)
    private fun titled(songs: Collection<Song>) = songs.joinToString("; ") { "${it.artist} – ${it.title}" }
    private val today = "It's ${DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy, h:mm a", Locale.US).format(now)}."

    // ---- the person --------------------------------------------------------------------------------------------

    val about = PlaylistFact("about", null, null, listener.about)
    val listening by lazy { PlaylistFact("listening", null, listener.known.size, listOfNotNull(
        "What I play. Counts can miss things I heard elsewhere: no count doesn't prove I haven't heard a song.",
        byArtist(listener.known.filter { days(it) <= 30 }, 14, 6)?.let { "The last month:\n$it" },
        byArtist(listener.known.filter { days(it) in 31..200 }, 22, 4)?.let { "The half year before that:\n$it" },
        listener.known.filter { plays(it) >= 30 }.sortedByDescending(::plays).take(45).takeIf { it.isNotEmpty() }?.let { "Loved for years, by plays: ${counted(it)}" },
        listener.known.filter { plays(it) >= 25 && listener.of(it).last != null && days(it) > 700 }.sortedByDescending(::plays).take(25).takeIf { it.isNotEmpty() }?.let { "Played a lot once and not for two years or more: ${titled(it)}" },
        listener.known.filter { listener.of(it).favorite }.sortedByDescending(::plays).take(80).takeIf { it.isNotEmpty() }?.let { "Hearts: ${titled(it)}" },
        listener.absent.sortedByDescending { it.plays }.take(45).takeIf { it.isNotEmpty() }?.let { gone -> "Songs I love that aren't on the server, so you can't use them, but they say what I like: ${gone.joinToString("; ") { "${it.artist} – ${it.title}" }}" },
        listener.absent.filter { listener.daysSince(it.added) <= 100 }.groupBy { it.artist }.entries.take(45).takeIf { it.isNotEmpty() }?.let { new -> "Saved lately and not on the server either: ${new.joinToString("; ") { (artist, songs) -> if (songs.size > 1) "$artist (${songs.size} songs)" else "$artist – ${songs[0].title}" }}" },
    ).joinToString("\n\n")) }
    val roster: PlaylistFact by lazy { library.artists.values.filter { !listener.refuses(it.name) && it.songs.isNotEmpty() }.let { all ->
        val told = all.sortedWith(compareByDescending<Artist> { listener.plays(it) * 3 + it.songs.size }.thenBy { it.id }).take(MOST_ARTISTS).sortedBy { com.legitimateapps.dulcet.server.fold(it.name) }
        PlaylistFact("library", null, all.size, "${if (told.size < all.size) "${told.size} of the ${all.size} artists on my server, the ones I play and the ones with most songs" else "The ${all.size} artists on my server"}, with how many songs, the years they span and two tags:\n" +
            told.joinToString("; ") { "${it.name} ${it.songs.size}${if (it.from == null) "" else " (${short(it.from)}–${short(it.to!!)})"}${if (it.tags.isEmpty()) "" else " ${it.tags.take(2).joinToString("/")}"}" })
    } }
    private fun short(year: Int) = "%02d".format(Locale.ROOT, year % 100)
    private fun counted(songs: List<Song>) = songs.joinToString("; ") { "${it.title} (${plays(it)})" }
    private fun byArtist(songs: List<Song>, artists: Int, each: Int): String? = songs.filter { plays(it) > 0 }.groupBy { it.artist }.entries.sortedByDescending { it.value.sumOf(::plays) }.take(artists).takeIf { it.isNotEmpty() }
        ?.joinToString("\n") { (artist, own) -> "- $artist: ${counted(own.sortedByDescending(::plays).take(each))}${if (own.size > each) " and ${own.size - each} more" else ""}" }

    /** What stands before every request of this person, and changes only with their listening. */
    fun system(): String = listOfNotNull(text("curator.md"), about.text.takeIf(String::isNotBlank)?.let { "# About me\n\n$it" } ?: "# About me", listening.text, "# My library\n\n${roster.text}").joinToString("\n\n")

    // ---- the request -------------------------------------------------------------------------------------------

    /** What [request] needs looked up: what it points at, artists it names, and the Christmas songs when it asks for them. [playlist] is a playlist's name and tracks, if the person asking may see it. */
    fun facts(request: String, seeds: List<PlaylistSeed>, playlist: (String) -> Pair<String, List<String>>?): List<PlaylistFact> = buildList {
        val had = HashSet<String>()
        for (seed in seeds.take(4)) when (seed.type) {
            "artist" -> library.artists[seed.id]?.let { if (had.add(it.id)) add(artist(it)) }
            "track" -> library.songOf[seed.id]?.let { add(song(it)) }
            "album" -> library.songs.filter { it.albumId == seed.id }.takeIf { it.isNotEmpty() }?.let { songs -> add(PlaylistFact("album", songs[0].album, songs.size, "The album ${songs[0].album} by ${songs[0].artist}:\n${songs.joinToString("\n") { listener.row(it, tags = 0) }}")) }
            "playlist" -> playlist(seed.id)?.let { (name, tracks) -> tracks.mapNotNull { library.songOf[it] }.distinct().takeIf { it.isNotEmpty() }?.let { songs -> add(PlaylistFact("playlist", name, songs.size, "The playlist “$name”:\n${songs.take(150).joinToString("\n") { listener.row(it) }}")) } }
        }
        named(request).filter { it.id !in had }.take(3).forEach { add(artist(it)) }
        if (christmas.containsMatchIn(request)) library.songs.filter { it.christmas && it.kind == Kind.SONG && listener.wanted(it) }.sortedByDescending { it.listeners }.let { all ->
            val each = HashMap<String, Int>(); val told = all.filter { each.merge(it.artistId, 1, Int::plus)!! <= 5 }.take(200)
            if (told.isNotEmpty()) add(PlaylistFact("christmas", null, all.size, "The Christmas songs I have, best known first, five an artist:\n${told.joinToString("\n") { listener.row(it) }}"))
        }
    }
    private fun artist(artist: Artist) = PlaylistFact("artist", artist.name, artist.credited.count { listener.wanted(it) && it.kind == Kind.SONG }, "Everything I have by ${artist.name}, with other takes marked. The number of listeners is a rough worldwide count that badly undercounts some later hits.\n${tools.byArtist(listOf(artist.name), versions = true, limit = 400)}")
    private fun song(song: Song) = PlaylistFact("track", song.title, null, "The song: ${listener.row(song, album = true, tags = 6)}, loudness ${song.loudness ?: "?"}, swing ${song.swing ?: "?"}\nIts words: ${tools.words(song)?.take(1500) ?: "not here"}\n\nMore by ${song.artist}:\n${tools.byArtist(listOf(song.artist), versions = false, limit = 60)}\n\n${tools.similar(listOf(song.n), listOf(song.artist), 90)}")
    /** Artists named in typed words. A name that is one plain word counts only when it is written as a name, inside a sentence. */
    private fun named(request: String): List<Artist> {
        val plain = " ${request.replace(apart, " ")} "; val low = plain.lowercase()
        return library.artists.values.filter { it.songs.size >= 3 && it.name.length >= 2 && !listener.refuses(it.name) }.filter { artist ->
            val name = artist.name.replace(apart, " ").trim()
            if (' ' in name) " ${name.lowercase()} " in low else Regex("(?<=[\\p{L}\\p{N},’'] )${Regex.escape(name)}(?= )").containsMatchIn(plain) && name.first().let { it.isUpperCase() || !it.isLetter() }
        }.sortedByDescending { it.name.length }
    }

    fun request(request: String, title: String?, facts: List<PlaylistFact>): String = (facts.map { it.text } + "$today\n\nMy request:\n$request" + listOfNotNull(title?.let { "Call it “$it”." })).joinToString("\n\n")

    /** For a list that is made: how it stands, what its owner changed by hand, and what has come to the library since. */
    fun since(title: String, description: String, songs: List<Song>, notes: Map<Song, String>, own: Set<Song>, removed: Collection<Song>, made: Long): List<PlaylistFact> {
        val leads = songs.map { it.artistId }.toSet(); val near = HashMap<String, Double>(); val listed = songs.toSet()
        leads.mapNotNull { library.artists[it] }.forEach { lead -> library.alike(lead).take(12).forEach { (artist, close) -> near.merge(artist.id, close, Double::plus) } }
        val new = library.songs.filter { it.kind == Kind.SONG && it.created > made && it !in listed && it !in removed && listener.wanted(it) }
        val had = HashMap<String, Int>()
        val told = (new.filter { it.artistId in leads }.sortedWith(compareBy({ -plays(it) }, { -it.listeners })).take(60) + new.filter { it.artistId in near && it.artistId !in leads }.sortedWith(compareBy({ -near.getValue(it.artistId) }, { -it.listeners })))
            .filter { had.merge(it.artistId, 1, Int::plus)!! <= if (it.artistId in leads) 20 else 5 }.take(110)
        val rest = new.filter { it.artistId !in leads && it.artistId !in near }.groupingBy { it.artist }.eachCount().entries.sortedByDescending { it.value }.take(150)
        val list = listOfNotNull(
            "The playlist as it is now. You made it on ${DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.US).format(Instant.ofEpochMilli(made).atZone(now.zone))}.",
            "“$title”: $description\n${songs.withIndex().joinToString("\n") { (i, song) -> "${i + 1}. ${listener.row(song, tags = 0)} · ${if (song in own) "I put this in myself" else "note: ${notes[song].orEmpty()}"}" }}",
            if (removed.isEmpty()) null else "I took out: ${titled(removed)}",
        )
        val come = listOfNotNull(
            "New in my library since then, by the artists in it and the ones closest to them:\n${told.joinToString("\n") { listener.row(it) }.ifEmpty { "nothing" }}",
            if (rest.isEmpty()) null else "Also new: ${rest.joinToString("; ") { "${it.key} (${it.value})" }}",
        )
        return listOf(PlaylistFact("now", title, songs.size, list.joinToString("\n\n")), PlaylistFact("new", null, told.size, come.joinToString("\n\n")))
    }
    fun update(request: String, facts: List<PlaylistFact>): String = (facts.map { it.text } + "$today\n\nMy request, the same as then:\n$request" + text("update.md")).joinToString("\n\n")

    // ---- the short picture, for calls that only need the outline ------------------------------------------------

    fun outline(have: List<String> = emptyList(), passed: List<String> = emptyList()): String {
        val fresh = library.songs.filter { it.kind == Kind.SONG && listener.wanted(it) && it.created >= now.minusDays(14).toInstant().toEpochMilli() }
        // A library that only just moved in is all new, which says nothing.
        val albums = if (fresh.size * 2 > library.songs.size) emptyList() else fresh.groupBy { it.albumId }.values.filter { it.size >= 3 }.sortedByDescending { it.size }.take(40)
        val big = library.artists.values.filter { !listener.refuses(it.name) && it.songs.size >= 5 }.sortedWith(compareByDescending<Artist> { listener.plays(it) * 3 + it.songs.size }.thenBy { it.id }).take(260)
        return listOfNotNull(
            listener.about.takeIf(String::isNotBlank),
            byArtist(listener.known.filter { days(it) <= 30 }, 14, 4)?.let { "The last month, by plays:\n$it" },
            byArtist(listener.known.filter { days(it) in 31..200 }, 18, 3)?.let { "The half year before:\n$it" },
            listener.known.filter { plays(it) >= 25 && listener.of(it).last != null && days(it) > 700 }.sortedByDescending(::plays).take(18).takeIf { it.isNotEmpty() }?.let { "Loved once, not played for two years or more: ${titled(it)}" },
            "New on the server in the last two weeks: ${albums.joinToString("; ") { "${it[0].artist} – ${it[0].album} (${it.size})" }.ifEmpty { "nothing" }}",
            "Artists here with the most songs: ${big.joinToString("; ") { "${it.name} ${it.songs.size}" }}",
            if (have.isEmpty()) null else "Playlists I have: ${have.take(60).joinToString("; ")}",
            if (passed.isEmpty()) null else "Ideas I passed on: ${passed.take(60).joinToString("; ")}",
            today,
        ).joinToString("\n\n")
    }

    companion object {
        private const val MOST_ARTISTS = 1000
        private val christmas = Regex("(?i)christmas|xmas|x-mas|holiday|navidad|noël|weihnacht|yule")
        private val apart = Regex("[^\\p{L}\\p{N}'’&!$+-]+")
        private val part = Regex("\\[([^\\[\\]]*)]")
        fun text(name: String): String = requireNotNull(PlaylistPrompts::class.java.classLoader.getResourceAsStream("playlists/$name")) { "Missing playlists/$name" }.bufferedReader().use { it.readText() }.trim()
        /** A request as it is said: of every part with a choice, the first. */
        fun plain(request: String): String = request.replace(part) { it.groupValues[1].substringBefore('|') }
        /** The request behind "… Essentials". */
        fun essentials(artist: String) = "The one $artist playlist I'd need: [what everybody knows|only the deep cuts|only the early years], [what fans would fight for|the best lyrics|the loudest ones], [the ones I keep playing|ones I've never played|nothing I've worn out], and [something from every era|the best of each album|the newest songs too]. [About 25 songs|About 15 songs|An hour|Everything worth hearing]."
    }
}
