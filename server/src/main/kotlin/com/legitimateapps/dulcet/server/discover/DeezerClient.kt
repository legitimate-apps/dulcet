package com.legitimateapps.dulcet.server.discover

import kotlinx.serialization.json.*

/** An album found in Deezer's open catalogue. [cover] names its picture there. */
data class OpenAlbum(val item: DiscoverItem, val cover: String?, val tracks: Int?)
/** An artist and a song in Deezer's open catalogue. [preview] is the half minute of the song anyone may hear, [rank] how much it is played, up to about a million. */
/** An artist of a name that was searched for. [picture] names their photo there; null when Deezer has none and shows a silhouette. */
internal class CalledArtist(val id: String, val picture: String?)
data class OpenArtistRow(val id: String, val name: String, val fans: Long, val picture: String? = null)
/** [cover] is the address of its album's picture. */
data class OpenSongRow(val id: String, val title: String, val artist: String, val seconds: Int, val isrc: String?, val explicit: Boolean, val preview: String?, val rank: Int, val cover: String? = null)
data class OpenAlbumPage(val album: OpenAlbum, val barcode: String?, val songs: List<EditionTrack>, val fans: Long = 0)
/** A song found by its name, and the album it was found on. */
data class OpenHit(val song: OpenSongRow, val on: OpenAlbum)
/** What a search found: [songs] of that name, best known first, and [albums]. [wellKnown], the first of them, goes before the songs. */
data class OpenAnswer(val wellKnown: OpenAlbum?, val songs: List<OpenHit>, val albums: List<OpenAlbum>)
data class OpenArtist(val id: String, val name: String, val picture: String?, val albums: List<OpenAlbum>)

/**
 * Deezer's open catalogue: it answers at once and needs no key, so it fills the list of albums the server doesn't
 * have. Its ids say nothing to other catalogues; [AlbumIdentity] finds the MusicBrainz album once someone asks for one.
 * What was searched for is never logged, nor who searched.
 */
class DeezerClient(private val http: PoliteHttp, private val cache: DiscoverCache, private val settings: DiscoverSettings, private val clock: () -> Long = System::currentTimeMillis) {
    init { http.configureOrigin(settings.deezerUrl, settings.deezerMinGapMillis); http.configureOrigin(settings.deezerImagesUrl, 0) }
    @Volatile private var quietUntil = 0L

    private suspend fun <T> load(path: String, query: Map<String, String>, ttl: Long, decode: (JsonObject) -> T): Cached<T> =
        cache.read(CacheKey(settings.deezerUrl, path, query), ttl, { decode(Json.parseToJsonElement(it.decodeToString()).obj()) }) { ask(path, query) }

    private suspend fun ask(path: String, query: Map<String, String>): UpstreamResponse {
        if (!settings.enabled) throw UpstreamUnavailable(reason = UpstreamFailure.CacheOnly)
        val wait = quietUntil - clock(); if (wait > 0) throw UpstreamUnavailable(wait, UpstreamFailure.Backoff)
        val answer = http.get(settings.deezerUrl, path, query)
        // A refusal comes as a 200 that holds an error.
        val refused = if (answer.status == 200) runCatching { Json.parseToJsonElement(answer.body.decodeToString()).jsonObject["error"] as? JsonObject }.getOrNull()?.takeIf { it.isNotEmpty() } else null
        return when {
            refused == null -> answer
            refused.text("code") == NO_SUCH_THING -> UpstreamResponse(404, emptyMap(), ByteArray(0))
            else -> { quietUntil = clock() + QUIET; throw UpstreamUnavailable(QUIET, UpstreamFailure.HttpStatus) }
        }
    }

    /** What [KnownSongs] asks for. It keeps the few names it needs itself, so the answers don't crowd the shared cache. */
    private suspend fun rows(path: String, query: Map<String, String>): List<JsonObject> {
        val answer = ask(path, query)
        if (answer.status == 404) return emptyList()
        if (answer.status != 200) throw UpstreamUnavailable(reason = UpstreamFailure.HttpStatus)
        return try { Json.parseToJsonElement(answer.body.decodeToString()).obj().rows("data").map { it.obj() } } catch (_: Exception) { throw UpstreamUnavailable(reason = UpstreamFailure.Parse) }
    }
    /** The artists of exactly that name, the one with the most followers first. */
    internal suspend fun artistsCalled(name: String): List<CalledArtist> = rows("/search/artist", mapOf("q" to name, "limit" to "25"))
        .filter { SongTitles.artist(it.text("name").orEmpty()) == SongTitles.artist(name) }.sortedByDescending { it.text("nb_fan")?.toLongOrNull() ?: 0 }
        .mapNotNull { row -> row.text("id")?.takeIf(ID::matches)?.let { CalledArtist(it, picture(row)) } }
    /** The silhouette stands under no name, or under that of an empty file. */
    private fun picture(artist: JsonObject) = artist.text("picture_small")?.let(ARTIST_PICTURE::find)?.groupValues?.get(1)?.takeIf { it != NO_PICTURE }
    /** The songs an artist is known for, best known first. */
    internal suspend fun knownSongs(artistId: String): List<KnownSong> = rows("/artist/$artistId/top", mapOf("limit" to "100")).mapNotNull { row -> row.text("title")?.let { KnownSong(it.take(500), row.text("rank")?.toIntOrNull() ?: 0, row.text("duration")?.toIntOrNull()) } }
    internal suspend fun albumNames(artistId: String): List<String> = rows("/artist/$artistId/albums", mapOf("limit" to "100")).mapNotNull { it.text("title")?.take(500) }

    /**
     * What was most likely meant, first: a well-known album of that name, then the songs of that name people know with the
     * albums they are on, then the other albums. When it is an artist that was typed, only albums: theirs, and those of that
     * name. Every album once, whatever its editions. Of several with one name, those by an artist who [isHeld] come first.
     */
    suspend fun search(query: String, isHeld: (String) -> Boolean = { false }): Cached<OpenAnswer> {
        val named = load("/search/album", mapOf("q" to query, "limit" to "50"), DiscoverCache.HOUR) { root -> root.rows("data").mapNotNull { album(it.obj()) } }
        val own = unlessMissing { albumsOfArtist(query, named.value) }
        if (own != null) return combineCached(listOf(named, own), order(query, named.value, own = own.value, isHeld = isHeld))
        val songs = unlessMissing { load("/search/track", mapOf("q" to query, "limit" to "25"), DiscoverCache.HOUR, ::hits) }
        // Of an album's editions people follow one, and it isn't always the plain one.
        val wellKnown = exact(query, named.value).take(2).firstOrNull { album ->
            named.value.filter { !it.isSingle() && sameAlbum(it, album) }.take(2).any { (unlessMissing { page(it.item.externalIds.getValue(DEEZER_ALBUM)) }?.value?.fans ?: 0) >= WELL_KNOWN_ALBUM }
        }
        return combineCached(listOfNotNull(named, songs), order(query, named.value, songs?.value.orEmpty(), wellKnown = wellKnown, isHeld = isHeld))
    }

    /** Rows of songs, each naming the album it is on. */
    private fun hits(root: JsonObject): List<OpenHit> = root.rows("data").mapNotNull { element ->
        val song = element.obj(); val on = song["album"] as? JsonObject ?: return@mapNotNull null
        OpenHit(songRow(song) ?: return@mapNotNull null, album(JsonObject(on + ("artist" to (song["artist"] ?: JsonNull)))) ?: return@mapNotNull null)
    }
    /** The song a chart names, or null where nothing here is certain to be it. Of several copies the one people play most. */
    suspend fun chartSong(title: String, artist: String): OpenHit? = orNull {
        load("/search/track", mapOf("q" to "$artist ${SongTitles.albumWords(title)}".replace('"', ' '), "limit" to "25"), 7 * DiscoverCache.DAY, ::hits).value
            .filter { SongTitles.version(it.song.title) == SongTitles.version(title) && SongTitles.sameArtist(it.song.artist, artist) && it.song.isrc != null && !isCopy(title, it.song.title, it.song.artist, it.on.item.title) }
            .maxByOrNull { it.song.rank }
    }
    /** The album a chart names: that edition, or else the plain one. */
    suspend fun chartAlbum(title: String, artist: String): OpenAlbum? = orNull {
        load("/search/album", mapOf("q" to "$artist ${SongTitles.albumWords(title)}".replace('"', ' '), "limit" to "25"), 7 * DiscoverCache.DAY) { root -> root.rows("data").mapNotNull { album(it.obj()) } }.value
            .filter { SongTitles.album(it.item.title) == SongTitles.album(title) && SongTitles.sameArtist(it.item.artist.orEmpty(), artist) && !isCopy(title, it.item.title, it.item.artist) }
            .minWithOrNull(compareBy({ !it.item.title.equals(title, ignoreCase = true) }, { it.isSingle() }, { !SongTitles.plain(it.item.title) }))
    }
    private suspend fun <T> orNull(ask: suspend () -> T?): T? = try { ask() } catch (_: UpstreamNotFound) { null }

    /** What the catalogue's editors put together, the most followed today first. */
    suspend fun playlists(): Cached<List<OpenPlaylist>> = load("/chart/0/playlists", mapOf("limit" to "50"), Charts.EVERY) { root -> root.rows("data").mapNotNull { playlist(it.obj(), "user") } }
    suspend fun playlist(id: String): Cached<Pair<OpenPlaylist, List<OpenHit>>> {
        require(ID.matches(id))
        val head = load("/playlist/$id", emptyMap(), Charts.EVERY) { playlist(it, "creator") ?: throw UpstreamUnavailable() }
        val songs = load("/playlist/$id/tracks", mapOf("limit" to "300"), Charts.EVERY, ::hits)
        return combineCached(listOf(head, songs), head.value to songs.value)
    }
    private fun playlist(row: JsonObject, by: String): OpenPlaylist? {
        val id = row.text("id")?.takeIf(ID::matches) ?: return null
        // An editor signs as "Laeti - Deezer Pop Editor".
        val creator = (row[by] as? JsonObject)?.text("name")?.let { if ("Deezer" in it) "Deezer" else it.take(500) }
        return OpenPlaylist(id, row.text("title")?.takeIf(String::isNotBlank)?.take(500) ?: return null, creator, row.text("nb_tracks")?.toIntOrNull(),
            row.text("picture_small")?.let { PLAYLIST_PICTURE.find(it) }?.groupValues?.get(1))
    }

    /** Every edition the catalogue lists of one album by its artist. */
    suspend fun editions(title: String, artist: String): List<OpenAlbum> =
        load("/search/album", mapOf("q" to "$artist ${SongTitles.albumWords(title)}", "limit" to "50"), DiscoverCache.HOUR) { root -> root.rows("data").mapNotNull { album(it.obj()) } }.value
            .filter { SongTitles.album(it.item.title) == SongTitles.album(title) && SongTitles.sameArtist(it.item.artist.orEmpty(), artist) }
            .distinctBy { it.item.externalIds[DEEZER_ALBUM] }.take(12)

    private suspend fun <T> unlessMissing(ask: suspend () -> T): T? = try { ask() } catch (_: UpstreamUnavailable) { null } catch (_: UpstreamNotFound) { null }

    /** Null unless the words are the name of an artist people know, give or take a typing mistake. A search for albums finds only those called like the artist. */
    private suspend fun albumsOfArtist(query: String, named: List<OpenAlbum>): Cached<List<OpenAlbum>>? {
        val artist = load("/search/artist", mapOf("q" to query, "limit" to "1"), DiscoverCache.HOUR) { root ->
            root.rows("data").firstOrNull()?.obj()?.let { row -> Triple(row.text("id")?.takeIf(ID::matches), row.text("name").orEmpty(), row.text("nb_fan")?.toLongOrNull() ?: 0) }
        }.value ?: return null
        val (id, name, fans) = artist
        if (id == null || !isMeant(query, name, fans, named.any { SongTitles.album(it.item.title) == SongTitles.album(query) })) return null
        return load("/artist/$id/albums", mapOf("limit" to "100"), DiscoverCache.HOUR) { root ->
            root.rows("data").map { it.obj() }.sortedByDescending { it.text("fans")?.toLongOrNull() ?: 0 }.mapNotNull { albumBy(id, name, it) }
        }
    }

    /** An artist with their albums, the newest first and singles last, every album once. */
    suspend fun artist(id: String): Cached<OpenArtist> {
        require(ID.matches(id))
        val artist = load("/artist/$id", emptyMap(), DiscoverCache.DAY) { root ->
            (root.text("name")?.takeIf(String::isNotBlank)?.take(500) ?: throw UpstreamUnavailable()) to root.text("picture_small")?.let { ARTIST_PICTURE.find(it) }?.groupValues?.get(1)
        }
        val (name, picture) = artist.value
        val albums = load("/artist/$id/albums", mapOf("limit" to "100"), DiscoverCache.HOUR) { root ->
            root.rows("data").map { it.obj() }.sortedByDescending { it.text("release_date").orEmpty() }.mapNotNull { albumBy(id, name, it) }
        }
        val once = albums.value.groupBy { SongTitles.album(it.item.title) }.values.map { same -> same.firstOrNull { SongTitles.plain(it.item.title) } ?: same.first() }
        return combineCached(listOf(artist, albums), OpenArtist(id, name, picture, once.sortedBy { it.item.primaryType == "Single" }))
    }
    private fun albumBy(id: String, name: String, row: JsonObject) = album(JsonObject(row + ("artist" to buildJsonObject { put("id", id); put("name", name) })))

    /** The album Deezer names for a song with this ISRC, if it is that artist's own and not a collection of several. */
    suspend fun albumOfSong(isrc: String, artist: String): String? = try {
        load("/track/isrc:$isrc", emptyMap(), DiscoverCache.DAY) { root -> (root["album"] as? JsonObject)?.text("id")?.takeIf(ID::matches) }.value
            ?.takeIf { SongTitles.sameArtist(album(it).value.album.item.artist.orEmpty(), artist) }
    } catch (_: UpstreamNotFound) { null }

    suspend fun album(id: String): Cached<OpenAlbumPage> {
        require(ID.matches(id))
        val page = page(id)
        // The album itself names its songs without their ISRCs and discs.
        val songs = unlessMissing {
            load("/album/$id/tracks", mapOf("limit" to "500"), DiscoverCache.DAY) { root ->
                root.rows("data").mapIndexed { index, element ->
                    val song = element.obj()
                    EditionTrack(song.text("disk_number")?.toIntOrNull() ?: 1, song.text("track_position")?.toIntOrNull() ?: (index + 1), null, song.requiredText("title"),
                        (song["artist"] as? JsonObject)?.text("name").orEmpty(), song.text("duration")?.toLongOrNull()?.times(1000), isrcOrNull(song.text("isrc")))
                }
            }
        }?.takeIf { it.value.isNotEmpty() } ?: return page
        return combineCached(listOf(page, songs), page.value.copy(songs = songs.value))
    }
    private suspend fun page(id: String): Cached<OpenAlbumPage> {
        return load("/album/$id", emptyMap(), DiscoverCache.DAY) { root ->
            val found = album(root) ?: throw UpstreamUnavailable()
            val songs = ((root["tracks"] as? JsonObject)?.get("data") as? JsonArray).orEmpty().mapIndexedNotNull { index, element ->
                val song = element as? JsonObject ?: return@mapIndexedNotNull null
                EditionTrack(1, index + 1, null, song.text("title") ?: return@mapIndexedNotNull null, (song["artist"] as? JsonObject)?.text("name").orEmpty(), song.text("duration")?.toLongOrNull()?.times(1000))
            }
            OpenAlbumPage(found, root.text("upc")?.filter(Char::isDigit)?.takeIf { it.length in 8..14 }, songs, root.text("fans")?.toLongOrNull() ?: 0)
        }
    }

    suspend fun artists(name: String): Cached<List<OpenArtistRow>> = load("/search/artist", mapOf("q" to name, "limit" to "10"), 30 * DiscoverCache.DAY, ::artistRows)
    /** Artists like this one, closest first. */
    suspend fun related(artistId: String): Cached<List<OpenArtistRow>> { require(ID.matches(artistId)); return load("/artist/$artistId/related", mapOf("limit" to "20"), 7 * DiscoverCache.DAY, ::artistRows) }
    /** What an artist is known for, best known first. */
    suspend fun top(artistId: String): Cached<List<OpenSongRow>> {
        require(ID.matches(artistId))
        return load("/artist/$artistId/top", mapOf("limit" to "25"), DiscoverCache.DAY) { root ->
            root.rows("data").mapNotNull { songRow(it.obj()) }
        }
    }
    /** One song with its ISRC and an address of its preview that still works; those of [top] have run out within the hour. */
    suspend fun song(id: String): OpenSongRow? { require(ID.matches(id)); return load("/track/$id", emptyMap(), 300_000L, ::songRow).value }
    private fun songRow(song: JsonObject) = OpenSongRow(
        song.text("id")?.takeIf(ID::matches) ?: "", song.text("title").orEmpty(), (song["artist"] as? JsonObject)?.text("name").orEmpty(),
        song.text("duration")?.toIntOrNull() ?: 0, song.text("isrc")?.takeIf(String::isNotBlank), song.text("explicit_lyrics") == "true", song.text("preview")?.takeIf(String::isNotBlank), song.text("rank")?.toIntOrNull() ?: 0,
        (song["album"] as? JsonObject)?.text("md5_image")?.takeIf(COVER::matches)?.let { "${settings.deezerImagesUrl}/images/cover/$it/1000x1000-000000-80-0-0.jpg" },
    ).takeIf { it.id.isNotEmpty() && it.title.isNotEmpty() && it.artist.isNotEmpty() }
    private fun artistRows(root: JsonObject) = root.rows("data").mapNotNull { element ->
        val artist = element.obj()
        OpenArtistRow(artist.text("id")?.takeIf(ID::matches) ?: return@mapNotNull null, artist.text("name") ?: return@mapNotNull null, artist.text("nb_fan")?.toLongOrNull() ?: 0,
            picture(artist))
    }
    /** The half minute of a song anyone may hear, or null. Only from Deezer's own hosts. */
    internal suspend fun preview(address: String): ByteArray? {
        val uri = runCatching { java.net.URI(address) }.getOrNull()?.takeIf { it.scheme == "https" && it.host.orEmpty().endsWith(".dzcdn.net") } ?: return null
        return http.request(uri, 2_000_000).takeIf { it.status == 200 }?.body
    }

    private fun album(row: JsonObject): OpenAlbum? {
        val id = row.text("id")?.takeIf(ID::matches) ?: return null
        val title = row.text("title")?.takeIf(String::isNotBlank)?.take(500) ?: return null
        val type = when (row.text("record_type")) { "single" -> "Single"; "ep" -> "EP"; "album", "compile" -> "Album"; else -> null }
        val artist = row["artist"] as? JsonObject
        val ids = listOfNotNull(DEEZER_ALBUM to id, artist?.text("id")?.takeIf(ID::matches)?.takeIf { it != SEVERAL_ARTISTS }?.let { DEEZER_ARTIST to it }).toMap()
        return OpenAlbum(DiscoverItem(kind = DiscoverKind.Album, title = title, artist = artist?.text("name")?.take(500), externalIds = ids, primaryType = type, releaseDate = row.text("release_date")?.takeIf(DATE::matches), year = row.text("release_date")?.takeIf(DATE::matches)?.take(4)?.toInt()),
            row.text("md5_image")?.takeIf(COVER::matches), row.text("nb_tracks")?.toIntOrNull())
    }

    companion object {
        private const val QUIET = 60_000L
        private const val NO_SUCH_THING = "800"
        private val ID = Regex("\\d{1,20}")
        val COVER = Regex("[0-9a-f]{32}")
        private val PLAYLIST_PICTURE = Regex("/images/((?:playlist|cover)/[0-9a-f]{32})/")
        private const val NO_PICTURE = "d41d8cd98f00b204e9800998ecf8427e"
        private val ARTIST_PICTURE = Regex("/images/artist/([0-9a-f]{32})/")
        private val DATE = Regex("(?!0)\\d{4}-\\d{2}-\\d{2}")
        /** "Various Artists". */
        private const val SEVERAL_ARTISTS = "5080"
        private val COPY = Regex("\\b(karaoke|tribute|originally performed|made famous|instrumentals?|lullab(y|ies)|covers?|kidz bop|tabata|8-?bit|vitamin string)\\b", RegexOption.IGNORE_CASE)

        /** An unknown artist's name is more likely an album's; and what is an album's name to the letter is no typing mistake. */
        internal fun isMeant(query: String, artist: String, fans: Long, isAlbumName: Boolean): Boolean {
            val typed = SongTitles.artist(query); val name = SongTitles.artist(artist)
            if (typed == name) return fans >= 5_000
            return !isAlbumName && fans >= 50_000 && name.length >= 5 && edits(typed, name) <= if (name.length < 8) 1 else 2
        }
        private fun edits(a: String, b: String): Int {
            var row = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val next = IntArray(b.length + 1); next[0] = i
                for (j in 1..b.length) next[j] = minOf(next[j - 1] + 1, row[j] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                row = next
            }
            return row[b.length]
        }

        /** Fewer people than this follow an album only because of its name. */
        private const val WELL_KNOWN_ALBUM = 10_000L
        /** How much a song is played, up to about a million, before it stands beside the first of its name. */
        private const val WELL_KNOWN_SONG = 500_000
        private const val SONGS = 3

        private fun isCopy(query: String, vararg names: String?) = !COPY.containsMatchIn(query) && names.any { it != null && COPY.containsMatchIn(it) }
        private fun OpenAlbum.isSingle() = item.primaryType == "Single"
        private fun name(album: OpenAlbum) = SongTitles.album(album.item.title) to SongTitles.artist(album.item.artist.orEmpty())
        private fun sameAlbum(a: OpenAlbum, b: OpenAlbum) = name(a) == name(b)
        /** The plain edition stands for the others. */
        private fun once(albums: List<OpenAlbum>) = albums.groupBy(::name).values
            .map { same -> same.firstOrNull { SongTitles.plain(it.item.title) } ?: same.first() }
        /** Records called exactly that which are more than one song, and no imitations. */
        private fun exact(query: String, named: List<OpenAlbum>) = once(named.filter { !it.isSingle() && SongTitles.album(it.item.title) == SongTitles.album(query) && !isCopy(query, it.item.title, it.item.artist) })
        /** The title typed beside its artist, in either order. */
        private fun isBeside(query: String, title: String, artist: String?): Boolean {
            val typed = SongTitles.album(query); val name = SongTitles.album(title); val by = SongTitles.artist(artist.orEmpty()).replace(" ", "")
            return name.isNotEmpty() && by.isNotEmpty() && (typed == name + by || typed == by + name)
        }
        /** "Dance The Night (From Barbie The Album)" is called "Dance The Night"; a remix or a live take is another song. */
        private fun isCalled(query: String, title: String): Boolean {
            val short = title.indexOfAny(charArrayOf('(', '['), 1).takeIf { it > 0 }?.let(title::take) ?: title
            return SongTitles.sameVersion(title, query) && SongTitles.album(query).let { it == SongTitles.album(title) || it == SongTitles.album(short) }
        }

        internal fun order(query: String, named: List<OpenAlbum>, hits: List<OpenHit> = emptyList(), own: List<OpenAlbum> = emptyList(), wellKnown: OpenAlbum? = null, isHeld: (String) -> Boolean = { false }): OpenAnswer {
            fun meant(album: OpenAlbum) = isBeside(query, album.item.title, album.item.artist)
            fun held(artist: String?) = artist != null && isHeld(artist)
            val called = hits.filter { !isCopy(query, it.song.title, it.song.artist, it.on.item.title) && (isBeside(query, it.song.title, it.song.artist) || isCalled(query, it.song.title)) }
                .sortedByDescending { isBeside(query, it.song.title, it.song.artist) }.distinctBy { SongTitles.artist(it.song.artist) }
            // The best known leads. Without a well-known album of that name it is there however little it is played.
            val first = called.firstOrNull()?.takeIf { wellKnown == null || it.song.rank >= WELL_KNOWN_SONG }
            val songs = listOfNotNull(first) + called.drop(1).filter { it.song.rank >= WELL_KNOWN_SONG }.sortedByDescending { held(it.song.artist) }.take(SONGS - 1)
            val known = named.associateBy { it.item.externalIds[DEEZER_ALBUM] }
            // A song's row doesn't say what kind of record it is on.
            val on = songs.map { known[it.on.item.externalIds[DEEZER_ALBUM]] ?: it.on }
            val more = named.filter { !it.isSingle() }
            val rest = own.filter { !it.isSingle() } + more.filter(::meant) + exact(query, named).sortedByDescending { held(it.item.artist) } + more + (own + named).filter { it.isSingle() }
            val (copies, others) = rest.partition { isCopy(query, it.item.title, it.item.artist) }
            // A single is only the song it is named after, and that has its row.
            fun isShown(album: OpenAlbum) = album.item.primaryType.let { it == null || it == "Single" } && songs.any { SongTitles.album(it.song.title) == SongTitles.album(album.item.title) && SongTitles.artist(it.song.artist) == SongTitles.artist(album.item.artist.orEmpty()) }
            return OpenAnswer(wellKnown, songs, once(listOfNotNull(wellKnown) + (on + others + copies).filterNot(::isShown)))
        }
    }
}

/** From an album in Deezer's catalogue to the same album at MusicBrainz, or null where that isn't certain. */
class AlbumIdentity(private val deezer: DeezerClient, private val musicBrainz: MusicBrainzClient) {
    suspend fun find(id: String, title: String, artist: String?): DiscoverItem? {
        val page = try { deezer.album(id).value } catch (_: UpstreamNotFound) { null }
        val name = page?.album?.item?.title ?: title; val by = page?.album?.item?.artist ?: artist ?: return null
        fun likely(group: DiscoverItem) = SongTitles.sameArtist(group.artist.orEmpty(), by) || SongTitles.album(group.title) == SongTitles.album(name)
        page?.barcode?.let { musicBrainz.albumsWithBarcode(it) }?.singleOrNull()?.takeIf(::likely)?.let { return it }
        musicBrainz.albumsLinkedFrom("https://www.deezer.com/album/$id").singleOrNull()?.takeIf(::likely)?.let { return it }
        return musicBrainz.albumsNamed(name, by, page?.album?.item?.primaryType).singleOrNull()
    }
}

/** The album a song is fetched with, and the song's recording where MusicBrainz knows it. */
data class SongAlbum(val album: DiscoverItem, val recordingMbid: String?)

/**
 * From a song's ISRC to the one album to fetch for it. One ISRC can stand for several recordings on many albums, so the
 * album the person was looking at comes first, if it has the song. Otherwise it is the original: a studio album before an
 * EP, a single and collections, the earliest of its kind. Only what MusicBrainz doesn't know goes by Deezer's own answer.
 */
class SongIdentity(private val deezer: DeezerClient, private val musicBrainz: MusicBrainzClient, private val albums: AlbumIdentity) {
    suspend fun find(isrc: String, artist: String?, lookedAt: String?): SongAlbum? {
        val recordings = musicBrainz.recordingsWithIsrc(isrc).filter { artist == null || SongTitles.sameArtist(it.artist, artist) }
        fun on(album: DiscoverItem) = recordings.firstOrNull { song -> song.albums.any { it.album.id() == album.id() } }
        lookedAt?.let { target ->
            val open = deezerId(target)
            val album = if (open == null) recordings.flatMap { it.albums }.map { it.album }.firstOrNull { it.id() == target } else albumWith(isrc, open)
            if (album != null) return SongAlbum(album, on(album)?.id)
        }
        recordings.flatMap { it.albums }.minWithOrNull(MusicBrainzClient.ORIGINAL)?.album?.let { return SongAlbum(it, on(it)?.id) }
        val album = artist?.let { deezer.albumOfSong(isrc, it) }?.let { albums.find(it, "", null) } ?: return null
        return SongAlbum(album, null)
    }
    private suspend fun albumWith(isrc: String, id: String): DiscoverItem? = try {
        if (deezer.album(id).value.songs.none { it.isrc == isrc }) null else albums.find(id, "", null)
    } catch (_: UpstreamNotFound) { null }
    private fun DiscoverItem.id() = externalIds[DiscoverKind.Album.registryKey]
}
