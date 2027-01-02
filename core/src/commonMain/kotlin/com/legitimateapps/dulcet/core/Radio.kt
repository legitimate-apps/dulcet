package com.legitimateapps.dulcet.core

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** One station on the Radio page (spec §29.4). */
@Serializable
internal data class RadioStation(
    val id: String,
    /** The bare name: an artist's, a genre's, "1990s", "Your Station". */
    val title: String,
    /** `you`, `unheard`, `rest`, `artist`, `genre`, `decade`, or one a later server adds. */
    val kind: String,
    /** A [StationSource.storageValue]. */
    val source: String,
    val coverArt: String? = null,
    val artistId: String? = null,
)

@Serializable
internal data class RadioSection(val id: String, val title: String, val stations: List<RadioStation>)

@Serializable
internal data class RadioPage(val sections: List<RadioSection>)

/**
 * Part of a station's order. [returned] counts every place in the song list the server sent,
 * whatever is there; [songs] holds the readable ones, each once.
 * [session] is the order the server pinned, to be sent back with the next page; null where the
 * station has no order of its own.
 */
internal class StationPage(val songs: List<LibraryTrack>, val returned: Int, val session: String? = null)

/** A station's first songs and the station the queue keeps, with its place after them. */
internal class StationStart(val songs: List<LibraryTrack>, val station: QueueStation)

/** "Gorillaz Station" for an artist, genre or decade; the other kinds already read as names. */
internal fun stationQueueTitle(title: String, kind: String): String =
    if (kind in setOf("artist", "genre", "decade") && !title.endsWith("Station", ignoreCase = true)) "$title Station" else title

/** A fresh order for a station: opaque, and only ever compared for equality. */
internal fun newStationSession(): String = buildString { repeat(16) { append("0123456789abcdef"[kotlin.random.Random.nextInt(16)]) } }

/**
 * The Radio page and its stations (spec §29.4): `dulcetRadio` where the server offers it, and
 * otherwise the same page made of plain OpenSubsonic requests. A failure to ask is never taken for
 * a server without the extension.
 */
internal class RadioSource(
    private val providerInstanceId: String,
    private val transport: LibraryEndpointTransport,
    private val currentYear: () -> Int = { yearOf(Clock.System.now().epochSeconds) },
    private val authorizeRequest: () -> Unit = {},
) {
    suspend fun page(): RadioPage {
        val sections = if (offersRadio()) {
            parseRadioPage(read("getDulcetRadio")).sections
        } else {
            plainSections()
        }
        return RadioPage(sections.filter { it.stations.isNotEmpty() })
    }

    /**
     * [count] songs of [station] from its [QueueStation.nextOffset]. A server's station has its own
     * order. A plain one is drawn at random, and [heard] keeps the songs already queued out of it
     * until there are no others.
     */
    suspend fun songs(station: QueueStation, heard: Set<String>, count: Int, afterArtist: String? = null): StationPage = when (station.source) {
        StationSource.Server -> serverSongs(station, count)
        StationSource.Genre -> randomSongs(mapOf("genre" to station.id), heard, count, afterArtist)
        StationSource.Decade -> {
            val from = station.id.toIntOrNull()
            if (from == null) StationPage(emptyList(), 0) else randomSongs(years(from), heard, count, afterArtist)
        }
        StationSource.Artist -> artistSongs(station.id, heard, count, afterArtist)
    }

    private suspend fun serverSongs(station: QueueStation, count: Int): StationPage {
        val body = optional("getDulcetStation", mapOf(
            "id" to station.id, "session" to station.session,
            "offset" to "${station.nextOffset}", "size" to "${count.coerceIn(1, MAX_PAGE)}",
        )) ?: return StationPage(emptyList(), 0)
        val content = stationContent(body)
        return StationPage(content.objects("song").tracks().distinctBy { it.id }, content.places("song"),
            content.text("session") ?: station.session)
    }

    private fun stationContent(body: String): JsonObject =
        parseLibraryEnvelope(body)?.payload?.get("dulcetStation") as? JsonObject
            ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)

    /** Whether the server answers `dulcetRadio`; a failure to ask is the caller's to report. */
    private suspend fun offersRadio(): Boolean =
        VERSION in optional("getOpenSubsonicExtensions")?.let { parseOpenSubsonicExtensionVersions(it, EXTENSION) }.orEmpty()

    /**
     * Starts [station] with its first [count] songs. A station on the page starts as it is; an
     * artist's (Create Station) is the server's own where it offers `dulcetRadio` and has one, asked for
     * by the artist, and otherwise made from plain requests. [title] is what the queue is called.
     */
    suspend fun start(station: RadioStation, title: String, count: Int): StationStart {
        val source = StationSource.entries.firstOrNull { it.storageValue == station.source }
            ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
        if (source == StationSource.Artist && offersRadio()) serverStation(station.id, title, count)?.let { return it }
        val first = QueueStation(source, station.id, title, newStationSession(), 0)
        val page = songs(first, emptySet(), count)
        return StationStart(page.songs, first.copy(session = page.session ?: first.session, nextOffset = page.returned))
    }

    /** The server's own station of an artist; null for one it makes none for, as it does for an artist with hardly any songs. */
    private suspend fun serverStation(artistId: String, title: String, count: Int): StationStart? {
        val session = newStationSession()
        val body = optional("getDulcetStation", mapOf(
            "artistId" to artistId, "session" to session, "offset" to "0", "size" to "${count.coerceIn(1, MAX_PAGE)}",
        )) ?: return null
        val content = stationContent(body)
        val id = content.text("id") ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
        return StationStart(content.objects("song").tracks().distinctBy { it.id }, QueueStation(
            StationSource.Server, id, title, content.text("session") ?: session, content.places("song"),
        ))
    }

    // ---- A server without the extension ----

    private suspend fun plainSections(): List<RadioSection> = coroutineScope {
        val genres = async { plainGenres() }
        val decades = async { plainDecades() }
        val artists = async { plainArtists() }
        val (broad, more) = genres.await()
        listOf(
            RadioSection("artists", "Artist Stations", artists.await()),
            RadioSection("genres", "Stations by Genre", broad),
            RadioSection("decades", "Stations by Decade", decades.await()),
            RadioSection("moreGenres", "More Genres", more),
        )
    }

    private suspend fun plainGenres(): Pair<List<RadioStation>, List<RadioStation>> {
        val body = optional("getGenres") ?: return emptyList<RadioStation>() to emptyList()
        val genres = (parseLibraryEnvelope(body)?.payload?.get("genres") as? JsonObject)?.objects("genre").orEmpty()
            .mapNotNull { genre -> genre.text("value")?.let { it to (genre.number("songCount") ?: 0) } }
            .filter { it.second >= MINIMUM_SONGS }
            .sortedByDescending { it.second }
            .distinctBy { it.first.lowercase() }
        val station = { name: String -> RadioStation(name, name, "genre", StationSource.Genre.storageValue) }
        // The list at the foot holds genres a station can play for a while, as the server's does.
        return genres.take(SHELF).map { station(it.first) } to
            genres.drop(SHELF).filter { it.second >= MORE_GENRE_SONGS }.map { station(it.first) }.sortedBy { it.title.lowercase() }
    }

    /** OpenSubsonic has no count by decade, so each is asked for as many songs as a station needs. */
    private suspend fun plainDecades(): List<RadioStation> = coroutineScope {
        val newest = currentYear() / 10 * 10
        (newest downTo OLDEST_DECADE step 10).map { from ->
            async {
                val songs = optional("getRandomSongs", years(from) + ("size" to "$MINIMUM_SONGS"))?.let(::randomSongObjects).orEmpty()
                // A server that ignores the years answers with any songs at all.
                RadioStation("$from", "${from}s", "decade", StationSource.Decade.storageValue)
                    .takeIf { songs.count { song -> (song.number("year") ?: 0) in from..from + 9 } >= MINIMUM_SONGS }
            }
        }.awaitAll().filterNotNull()
    }

    /** The artists of the albums this listener plays most, then of others on the server. */
    private suspend fun plainArtists(): List<RadioStation> {
        val names = linkedMapOf<String, String>()
        for (type in listOf("frequent", "random")) {
            if (names.size >= SHELF) break
            val body = optional("getAlbumList2", mapOf("type" to type, "size" to "50")) ?: continue
            (parseLibraryEnvelope(body)?.payload?.get("albumList2") as? JsonObject)?.objects("album").orEmpty().forEach { album ->
                val id = album.text("artistId")
                val name = album.text("artist")
                if (id != null && name != null && !name.equals("Various Artists", ignoreCase = true) && names.size < SHELF) {
                    if (id !in names) names[id] = name
                }
            }
        }
        if (names.isEmpty()) return emptyList()
        val pictures = optional("getArtists")?.let { body ->
            (parseLibraryEnvelope(body)?.payload?.get("artists") as? JsonObject)?.objects("index").orEmpty()
                .flatMap { it.objects("artist") }
                .mapNotNull { artist -> artist.text("id")?.let { id -> artist.text("coverArt")?.let { id to it } } }
                .toMap()
        }.orEmpty()
        return names.map { (id, name) ->
            RadioStation(id, name, "artist", StationSource.Artist.storageValue, coverArt = pictures[id], artistId = id)
        }
    }

    private suspend fun randomSongs(
        filter: Map<String, String>, heard: Set<String>, count: Int, afterArtist: String?,
    ): StationPage {
        val body = optional("getRandomSongs", filter + ("size" to "${count * RANDOM_FACTOR}"))
            ?: return StationPage(emptyList(), 0)
        val songs = randomSongObjects(body).tracks().filter { it.longEnough() }.distinctBy { it.id }
        val unheard = songs.filter { it.id.rawId !in heard }
        val pool = unheard.ifEmpty { songs }
        // With others left, a page ends rather than play one artist twice running; the next page
        // draws again. A pool of one artist plays on.
        val strict = pool.mapTo(mutableSetOf()) { it.artistName }.size > 1
        val page = spreadArtists(pool, after = afterArtist, stopWhenStuck = strict).take(count)
        return StationPage(page, page.size)
    }

    /** About one song in three by the artist, opening on one, and the rest by artists like them. */
    private suspend fun artistSongs(
        artistId: String, heard: Set<String>, count: Int, afterArtist: String?,
    ): StationPage {
        val artist = optional("getArtist", mapOf("id" to artistId))
            ?.let { parseLibraryEnvelope(it)?.payload?.get("artist") as? JsonObject }
        val name = artist?.text("name")
        val byId = 1 in optional("getOpenSubsonicExtensions")?.let { parseOpenSubsonicExtensionVersions(it, TOP_SONGS_BY_ID) }.orEmpty()
        val key = if (byId) "id" to artistId else name?.let { "artist" to it }
        val top = key?.let { optional("getTopSongs", mapOf(it, "count" to "50")) }
            ?.let { songObjects(it, "topSongs") }.orEmpty().filter { byId || it.creditsArtist(artistId) }.tracks()
        val own = top.ifEmpty { albumSongs(artist) }.longOnes().distinctBy { it.id }
        val similar = optional("getSimilarSongs2", mapOf("id" to artistId, "count" to "${count * RANDOM_FACTOR}"))
            ?.let { songObjects(it, "similarSongs2") }.orEmpty().tracks()
            .filter { song -> own.none { it.id == song.id } }.longOnes().distinctBy { it.id }
        val ownLeft = own.filter { it.id.rawId !in heard }
        var othersLeft = similar.filter { it.id.rawId !in heard }
        val wanted = count - count / 3
        if (othersLeft.size < wanted) {
            // The server knows too few artists like this one: the search AutoPlay makes goes on from
            // their genre to the rest of the library.
            val seed = own.firstOrNull() ?: similar.firstOrNull()
            if (seed != null) {
                val known = heard + own.map { it.id.rawId } + othersLeft.map { it.id.rawId }
                othersLeft = othersLeft + AutoplayCandidateSource(providerInstanceId, transport, authorizeRequest)
                    .candidates(seed.id.rawId, known, wanted - othersLeft.size)
            }
        }
        val others = spreadArtists(othersLeft.ifEmpty { similar }.shuffled(), after = null)
        val theirs = ownLeft.ifEmpty { own }.shuffled()
        // The mix, then spaced so no artist plays twice running while another is left; a page
        // that would have to ends early, and the next one draws again.
        val mixed = interleave(theirs, others, count)
        val page = spreadArtists(mixed, after = afterArtist, stopWhenStuck = mixed.mapTo(mutableSetOf()) { it.artistName }.size > 1)
        return StationPage(page, page.size)
    }

    /** Without the interludes, unless there is nothing else: whoever made a station of them hears them. */
    private fun List<LibraryTrack>.longOnes() = filter { it.longEnough() }.ifEmpty { this }

    private suspend fun albumSongs(artist: JsonObject?): List<LibraryTrack> =
        artist?.objects("album").orEmpty().mapNotNull { it.text("id") }.shuffled().take(3).flatMap { album ->
            optional("getAlbum", mapOf("id" to album))?.let { songObjects(it, "album") }.orEmpty().tracks()
        }

    private fun years(from: Int) = mapOf("fromYear" to "$from", "toYear" to "${from + 9}")

    private fun randomSongObjects(body: String) = songObjects(body, "randomSongs")

    private fun songObjects(body: String, container: String): List<JsonObject> =
        (parseLibraryEnvelope(body)?.payload?.get(container) as? JsonObject)?.objects("song").orEmpty()

    private fun List<JsonObject>.tracks(): List<LibraryTrack> =
        mapNotNull { song -> runCatching { song.libraryTrack(providerInstanceId) }.getOrNull() }

    private suspend fun read(endpoint: String, parameters: Map<String, String> = emptyMap()): String {
        authorizeRequest()
        return transport.checkedRequest(endpoint, parameters).also { authorizeRequest() }
    }

    /** Null when the server has no such endpoint or item; any other failure is the caller's to report. */
    private suspend fun optional(endpoint: String, parameters: Map<String, String> = emptyMap()): String? = try {
        read(endpoint, parameters)
    } catch (failure: LibraryRequestFailure) {
        if (failure is ReaderSendRefused || !failure.error.meansAbsent()) throw failure
        null
    }

    private fun DomainError.meansAbsent(): Boolean = when (this) {
        is DomainError.Server.Known -> code == 70
        is DomainError.Server.HttpStatus -> status == 404 || status == 501
        else -> false
    }

    internal companion object {
        const val EXTENSION = "dulcetRadio"
        const val VERSION = 1
        private const val SHELF = 20
        /** The most songs `getDulcetStation` gives in one page. */
        const val MAX_PAGE = 50
        private const val MINIMUM_SONGS = 25
        private const val MORE_GENRE_SONGS = 50
        private const val RANDOM_FACTOR = 3
        private const val OLDEST_DECADE = 1930
        private val SHORTEST_SONG: Duration = 75.seconds

        private fun LibraryTrack.longEnough() = duration <= Duration.ZERO || duration >= SHORTEST_SONG

        internal fun yearOf(epochSeconds: Long): Int = (1970 + epochSeconds / 31_556_952).toInt()

        /** No two songs by one artist next to each other while others are left; otherwise as given. */
        internal fun spreadArtists(songs: List<LibraryTrack>, after: String?, stopWhenStuck: Boolean = false): List<LibraryTrack> {
            val left = songs.toMutableList()
            var last = after
            return buildList {
                while (left.isNotEmpty()) {
                    val found = left.indexOfFirst { it.artistName != last }
                    if (found < 0 && stopWhenStuck && isNotEmpty()) break
                    val index = found.coerceAtLeast(0)
                    val song = left.removeAt(index)
                    last = song.artistName
                    add(song)
                }
            }
        }

        /** Theirs first, then one of theirs after every two others, until both run out. */
        internal fun interleave(theirs: List<LibraryTrack>, others: List<LibraryTrack>, count: Int): List<LibraryTrack> {
            if (others.isEmpty()) return theirs.take(count)
            val own = theirs.iterator()
            val rest = others.iterator()
            return buildList {
                while (size < count && (own.hasNext() || rest.hasNext())) {
                    if (own.hasNext()) add(own.next())
                    // With theirs gone the others carry the page; with the others gone the page is
                    // short rather than one artist's songs in a row, and the next page asks again.
                    if (!rest.hasNext()) break
                    repeat(2) { if (rest.hasNext() && size < count) add(rest.next()) }
                }
            }
        }

        private val LibraryTrack.artistName: String? get() = credits.firstOrNull()?.name
    }
}

/** A section or station the app cannot read is left out; the others still show. */
internal fun parseRadioPage(body: String): RadioPage {
    val content = parseLibraryEnvelope(body)?.payload?.get("dulcetRadio") as? JsonObject
        ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
    return RadioPage(content.objects("section").mapNotNull { section ->
        RadioSection(
            id = section.text("id") ?: return@mapNotNull null,
            title = section.text("title") ?: return@mapNotNull null,
            stations = section.objects("station").mapNotNull { station ->
                RadioStation(
                    id = station.text("id") ?: return@mapNotNull null,
                    title = station.text("title") ?: return@mapNotNull null,
                    kind = station.text("kind").orEmpty(),
                    source = StationSource.Server.storageValue,
                    coverArt = station.text("coverArt"),
                    artistId = station.text("artistId"),
                )
            }.distinctBy { it.id },
        )
    }.distinctBy { it.id })
}

private fun JsonObject.objects(name: String): List<JsonObject> = when (val value = get(name)) {
    is JsonArray -> value.filterIsInstance<JsonObject>()
    is JsonObject -> listOf(value)
    else -> emptyList()
}

/** How many places the list [name] has, readable or not: a lone object is one. */
private fun JsonObject.places(name: String): Int = when (val value = get(name)) {
    is JsonArray -> value.size
    is JsonObject -> 1
    else -> 0
}

private fun JsonObject.text(name: String): String? =
    (get(name) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.number(name: String): Int? = (get(name) as? JsonPrimitive)?.intOrNull

/** The Radio page through an account's reader: its offline rule, request bound and identity apply. */
internal class RadioReader(private val reader: LibraryReader, private val store: DiscoverStore) {
    private val source = RadioSource(reader.cache.serverId, { endpoint, parameters -> reader.send(endpoint, parameters).response })

    /** The page as last read, so it is there before any request and offline. */
    fun cachedPage(): RadioPage? = try {
        store.read(CACHE_KEY)?.let { Json.decodeFromString<RadioPage>(it.decodeToString()) }
    } catch (_: IllegalArgumentException) {
        null
    }

    suspend fun page(): RadioPage {
        val issue = store.nextIssue()
        val page = source.page()
        store.putRead(CACHE_KEY, Json.encodeToString(page).encodeToByteArray(), artwork = false, issue = issue)
        return page
    }

    suspend fun start(station: RadioStation, count: Int): StationStart =
        source.start(station, stationQueueTitle(station.title, station.kind), count)

    private companion object {
        const val CACHE_KEY = "radio:v1"
    }
}
