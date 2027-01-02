package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Device-only state for one bound account. Indexed access keeps the Apple boundary primitive. */
public class LibraryDepthState internal constructor(
    private val categories: Map<String, Pair<String, String>> = emptyMap(),
    private val pins: List<Pair<String, String>> = emptyList(),
    private val searches: List<String> = emptyList(),
    public val errorKind: String? = null,
) {
    internal fun withError(error: String?): LibraryDepthState = LibraryDepthState(categories, pins, searches, error)
    public fun sort(category: String): String = categories[category.lowercase()]?.first ?: "title"
    public fun filter(category: String): String = categories[category.lowercase()]?.second ?: "all"
    public val pinCount: Int get() = pins.size
    public fun pinKind(index: Int): String = pins.getOrNull(index)?.first ?: ""
    public fun pinRawId(index: Int): String = pins.getOrNull(index)?.second ?: ""
    public val recentSearchCount: Int get() = searches.size
    public fun recentSearch(index: Int): String = searches.getOrNull(index) ?: ""
}


/** A queued mutation reports its eventual storage result through the next state read. */
internal fun LibraryReader.libraryDepthState(): LibraryDepthState = cache.libraryDepthState().withError(libraryDepthWriteError)

internal fun LibraryReader.changeLibraryDepth(work: (LibraryReader) -> Unit) {
    checkConfined()
    try {
        work(this)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        libraryDepthWriteError = if (failure is IllegalArgumentException) "invalidArgument" else "internalFailure"
        uncaughtFailures += failure
        return
    }
    libraryDepthWriteError = null
    libraryOrderChanged()
    downloadsChanged()
}

internal fun BoundSeenCache.libraryDepthState(): LibraryDepthState {
    val entries = depthQueries.selectUserEntries(serverId).executeAsList()
    return LibraryDepthState(
        categories = entries.filter { it.category == "category" }.associate {
            val value = LIBRARY_JSON.parseToJsonElement(it.value_).jsonArray
            it.raw_id.lowercase() to (value[0].jsonPrimitive.content to value[1].jsonPrimitive.content)
        },
        pins = entries.filter { it.category.startsWith("pin.") }.map { it.category.removePrefix("pin.") to it.raw_id },
        searches = entries.filter { it.category == "search" }.take(12).map { it.value_ },
    )
}

internal fun BoundSeenCache.setLibraryCategory(category: String, sort: String, filter: String) {
    require(category.isNotBlank() && category.length <= 80 && sort.length <= 80 && filter.length <= 512)
    depthPut("category", category.lowercase(), JsonArray(listOf(JsonPrimitive(sort), JsonPrimitive(filter))).toString())
}

internal fun BoundSeenCache.setLibraryPin(kind: String, rawId: String, pinned: Boolean) {
    val canonical = if (kind == "song") "track" else kind
    require(canonical in setOf("album", "artist", "track", "playlist") && rawId.isNotBlank())
    if (pinned) depthPut("pin.$canonical", rawId, "") else depthQueries.deleteEntry(serverId, "pin.$canonical", rawId)
}

internal fun BoundSeenCache.recordSearch(text: String) {
    val clean = text.trim().take(512)
    if (clean.isEmpty()) return
    depthPut("search", normalizeSearchText(clean), clean)
    depthQueries.selectUserEntries(serverId).executeAsList().filter { it.category == "search" }.drop(12).forEach {
        depthQueries.deleteEntry(serverId, "search", it.raw_id)
    }
}

private const val SEARCHED = "searched"
private const val SEARCHED_LIMIT = 20

/** What was opened from Search: opened again, it moves to the front. Kept on this device only. */
internal fun BoundSeenCache.recordSearched(kind: String, rawId: String) {
    val canonical = if (kind == "song") "track" else kind
    require(canonical in setOf("album", "artist", "track", "playlist") && rawId.isNotBlank())
    depthPut(SEARCHED, "$canonical:$rawId", rawId)
    depthQueries.selectUserEntries(serverId).executeAsList().filter { it.category == SEARCHED }.drop(SEARCHED_LIMIT).forEach {
        depthQueries.deleteEntry(serverId, SEARCHED, it.raw_id)
    }
}

internal fun BoundSeenCache.clearRecentSearches() {
    depthQueries.deleteCategory(serverId, "search")
    depthQueries.deleteCategory(serverId, SEARCHED)
}

/** The row for [rawId] if this device still knows it and the server still has it. */
private fun BoundSeenCache.listRow(kind: String, rawId: String): CachedListRow? = when (kind) {
    "album" -> album(rawId)?.takeUnless { it.row.gone }?.let { CachedListRow(0, CacheItemKind.Album, album = it) }
    "artist" -> artist(rawId)?.takeUnless { it.row.gone }?.let { CachedListRow(0, CacheItemKind.Artist, artist = it) }
    "track" -> track(rawId)?.takeUnless { it.row.gone }?.let { CachedListRow(0, CacheItemKind.Track, track = it) }
    "playlist" -> playlist(rawId)?.takeUnless { it.row.gone }?.let { CachedListRow(0, CacheItemKind.Playlist, playlist = it) }
    else -> null
}

internal fun encodeAlbumMetadata(album: CacheAlbumRecord): String = JsonObject(mapOf(
    "types" to JsonArray(album.releaseTypes.map(::JsonPrimitive)),
    "date" to JsonPrimitive(album.originalReleaseDate),
    "editionDate" to JsonPrimitive(album.releaseDate),
)).toString()

/** [originalDate] is the album's first release; [editionDate] is the release of this edition. */
internal data class AlbumReleaseMetadata(
    val types: List<String> = emptyList(),
    val originalDate: String? = null,
    val editionDate: String? = null,
)

internal fun decodeAlbumMetadata(encoded: String?): AlbumReleaseMetadata {
    if (encoded == null) return AlbumReleaseMetadata()
    val value = LIBRARY_JSON.parseToJsonElement(encoded).jsonObject
    return AlbumReleaseMetadata(
        types = value.getValue("types").jsonArray.map { it.jsonPrimitive.content },
        originalDate = value["date"]?.jsonPrimitive?.contentOrNull,
        editionDate = value["editionDate"]?.jsonPrimitive?.contentOrNull,
    )
}

internal fun discographyGroup(types: List<String>, songCount: Int? = null): String {
    val normalized = types.map { it.lowercase().replace("-", "").replace(" ", "") }
    return when {
        normalized.any { it in setOf("appearson", "appears_on") } -> "appearsOn"
        "compilation" in normalized -> "compilations"
        normalized.any { it in setOf("ep", "single") } -> "epsSingles"
        normalized.isNotEmpty() -> "albums"
        songCount in 1..6 -> "epsSingles"
        else -> "albums"
    }
}

internal fun newestDiscography(items: List<LibraryItem>, artistRawId: String? = null, albumsByArtist: Set<String> = emptySet()): List<LibraryItem> = items.map { item ->
    if (item is LibraryItem.Album && artistRawId != null && item.artistRawId != null &&
        item.artistRawId != artistRawId && item.rawId !in albumsByArtist
    ) item.copy(discographyGroup = "appearsOn") else item
}.sortedWith(
    compareByDescending<LibraryItem> { (it as? LibraryItem.Album)?.originalReleaseDate ?: (it as? LibraryItem.Album)?.year?.toString().orEmpty() }
        .thenBy { (it as? LibraryItem.Album)?.title?.lowercase().orEmpty() }.thenBy { it.rawId },
)

/** Local sorts never claim to change the server's order or expand a loaded window's coverage. */
internal fun sortLibraryItems(
    items: List<LibraryItem>, sort: String?, filter: String,
    ranks: Map<String, Long>? = null, releases: Map<String, String?> = emptyMap(),
): List<LibraryItem> {
    fun title(item: LibraryItem): String = when (item) {
        is LibraryItem.Album -> item.title
        is LibraryItem.Artist -> item.name
        is LibraryItem.Track -> item.title.orEmpty()
        is LibraryItem.Playlist -> item.name
        is LibraryItem.Genre -> item.rawId
    }
    fun artist(item: LibraryItem): String = when (item) {
        is LibraryItem.Album -> item.artistName.orEmpty()
        is LibraryItem.Track -> item.artistName.orEmpty()
        else -> title(item)
    }
    val scoped = when (filter.lowercase()) {
        "favorites", "favourites", "starred" -> items.filter { when (it) {
            is LibraryItem.Album -> it.starred == true
            is LibraryItem.Artist -> it.starred == true
            is LibraryItem.Track -> it.starred == true
            else -> false
        } }
        "downloaded" -> items.filter { it is LibraryItem.Track && it.playability == LibraryPlayability.Downloaded }
        else -> items
    }
    val needle = if (filter.lowercase() in setOf("all", "favorites", "favourites", "starred", "downloaded")) "" else normalizeSearchText(filter.removePrefix("text:").trim())
    val filtered = if (needle.isEmpty()) scoped else scoped.filter { needle in normalizeSearchText(title(it) + " " + artist(it)) }
    fun sortKey(item: LibraryItem): String = when (item) {
        is LibraryItem.Album -> catalogSortKey(item.title, stripArticles = true)
        is LibraryItem.Artist -> catalogSortKey(item.name, stripArticles = true)
        is LibraryItem.Track -> catalogSortKey(item.title.orEmpty(), stripArticles = false)
        is LibraryItem.Playlist -> catalogSortKey(item.name, stripArticles = false)
        is LibraryItem.Genre -> catalogSortKey(item.rawId, stripArticles = false)
    }
    fun artistSortKey(item: LibraryItem): String = when (item) {
        is LibraryItem.Album -> catalogSortKey(item.artistName.orEmpty(), stripArticles = false)
        is LibraryItem.Track -> catalogSortKey(item.artistName.orEmpty(), stripArticles = true)
        else -> sortKey(item)
    }
    val order = ListSort.named(sort ?: return filtered) ?: ListSort.Title
    val byRelease = order == ListSort.ReleaseDate || order == ListSort.ReleaseDateAscending
    // Each key is made once a row, not once a comparison: Songs can hold ten thousand rows.
    class Row(val item: LibraryItem) {
        val name = sortKey(item)
        val artist = if (order == ListSort.Artist || order == ListSort.ArtistDescending) artistSortKey(item) else ""
        val song = item as? LibraryItem.Track
        val album = if (order == ListSort.Album || order == ListSort.AlbumDescending) catalogSortKey(song?.albumTitle.orEmpty(), stripArticles = true) else ""
        val plays = item.playCount ?: 0L
        val genre = if (order == ListSort.Genre || order == ListSort.GenreDescending) song?.genre?.trim().orEmpty() else ""
        val genreKey = if (genre.isEmpty()) "" else catalogSortKey(genre)
        val date = when (order) {
            ListSort.LastPlayed, ListSort.LastPlayedAscending -> item.played.instantMillis()
            ListSort.RecentlyAdded, ListSort.RecentlyAddedAscending -> ranks?.get(item.rawId) ?: item.added.instantMillis()
            ListSort.RecentlyUpdated, ListSort.RecentlyUpdatedAscending -> (item as? LibraryItem.Playlist)?.changed.instantMillis()
            else -> null
        }
        val release = if (byRelease) {
            (item as? LibraryItem.Album)?.let { releaseKey(it.originalReleaseDate, it.releaseDate, it.year) } ?: releases[song?.albumRawId]
        } else null
    }
    val comparator = when (order) {
        ListSort.TitleDescending -> compareByDescending<Row> { it.name }
        ListSort.Artist -> compareBy<Row> { it.artist }.thenBy { it.name }
        ListSort.MostPlayed -> compareByDescending<Row> { it.plays }.thenBy { it.name }
        // Asked for by the headings of a table of songs.
        ListSort.LeastPlayed -> compareBy<Row> { it.plays }.thenBy { it.name }
        ListSort.ArtistDescending -> compareByDescending<Row> { it.artist }.thenBy { it.name }
        ListSort.Time -> compareBy<Row> { it.song?.durationMilliseconds ?: 0 }.thenBy { it.name }
        ListSort.TimeDescending -> compareByDescending<Row> { it.song?.durationMilliseconds ?: 0 }.thenBy { it.name }
        // Songs without a genre are last either way.
        ListSort.Genre -> compareBy<Row> { it.genre.isEmpty() }.thenBy { it.genreKey }.thenBy { it.name }
        ListSort.GenreDescending -> compareBy<Row> { it.genre.isEmpty() }.thenByDescending { it.genreKey }.thenBy { it.name }
        ListSort.LastPlayed, ListSort.RecentlyAdded, ListSort.RecentlyUpdated -> compareByDescending<Row> { it.date }.thenBy { it.name }
        ListSort.LastPlayedAscending -> compareBy<Row> { it.date }.thenBy { it.name }
        ListSort.RecentlyAddedAscending, ListSort.RecentlyUpdatedAscending -> compareBy<Row> { it.date == null }.thenBy { it.date }.thenBy { it.name }
        // An album's songs stay together and in the album's own order, whichever way the albums run.
        ListSort.Album, ListSort.AlbumDescending -> (if (order == ListSort.Album) compareBy<Row> { it.album } else compareByDescending { it.album })
            .thenBy { it.song?.albumRawId.orEmpty() }.thenBy { it.song?.discNumber ?: 0 }.thenBy { it.song?.trackNumber ?: 0 }
        ListSort.ReleaseDate, ListSort.ReleaseDateAscending ->
            (if (order == ListSort.ReleaseDateAscending) compareBy<Row> { it.release == null }.thenBy { it.release }
            else compareByDescending<Row> { it.release })
                .thenBy { if (it.release == null) null else it.song?.albumRawId }
                .thenBy { if (it.release == null) null else it.song?.discNumber }
                .thenBy { if (it.release == null) null else it.song?.trackNumber }
                .thenBy { it.name }
        ListSort.Title -> compareBy<Row> { it.name }
    }
    return filtered.map(::Row).sortedWith(comparator.thenBy { it.item.rawId }).map { it.item }
}

internal fun CacheUserState.withSongs(songs: List<CacheTrackRecord>): CacheUserState {
    if (songs.isEmpty()) return this
    val counts = songs.mapNotNull { it.userState.playCount }
    val latest = songs.mapNotNull { it.userState.played } + listOfNotNull(played)
    return copy(
        playCount = if (counts.isEmpty()) playCount else maxOf(playCount ?: 0L, counts.sum()),
        played = latest.maxByOrNull { it.instantMillis() ?: Long.MIN_VALUE },
    )
}

internal fun List<CacheTrackRecord>.albumFromSongs(rawId: String): CacheAlbumRecord? {
    val title = firstNotNullOfOrNull { it.albumTitle?.takeIf(String::isNotBlank) } ?: return null
    val credits = map { song ->
        song.credits.filter { it.role == CreditRole.AlbumArtist }.ifEmpty { song.credits }
    }.distinct().singleOrNull().orEmpty()
    return CacheAlbumRecord(rawId, title, credits, genre = mapNotNull { it.genre }.distinct().singleOrNull(),
        artworkKey = firstNotNullOfOrNull { it.artworkKey })
}

/** Local collections and optional artist recommendations; never a whole-library mirror. */
internal class LibraryDepthWindow(
    reader: LibraryReader,
    query: LibraryQuery,
    listener: (LibraryPublication) -> Unit,
    forCar: Boolean = false,
) : ReaderHandle(reader, query, listener, forCar) {
    private val topSongsHeld = (query as? LibraryQuery.ArtistTopSongs)?.let { reader.topSongsRead[it.rawId] }
    private var serverTopSongs: List<String>? = topSongsHeld?.first
    private var readAt: Long? = topSongsHeld?.second
    private var attempted = false

    /** Whether the read has ended. Until then a page says it loads: the songs played here would stand for a moment and then change. */
    private var answered = false
    override fun needsRevalidation(): Boolean = query is LibraryQuery.ArtistTopSongs && (!attempted || hasUnansweredRead)
    override suspend fun performRevalidate(requested: RevalidateCause) {
        val current = query
        if (current !is LibraryQuery.ArtistTopSongs || !reader.online) { emitSnapshot(); return }
        attempted = true
        readOwed = false
        try {
            live {
                val byId = try {
                    1 in reader.readOpenSubsonicExtensions()[TOP_SONGS_BY_ID].orEmpty()
                } catch (failure: LibraryRequestFailure) {
                    if (failure is ReaderSendRefused || failure.error.stopsAutoplaySearch()) throw failure
                    false
                }
                val artist = if (byId) "id" to current.rawId else {
                    // A page opened from search can arrive before the artist's own read.
                    val name = cache.artist(current.rawId)?.record?.name ?: run {
                        val parameters = mapOf("id" to current.rawId)
                        val sent = reader.send("getArtist", parameters).requireOk("getArtist", parameters)
                        val (artist, _) = parseReaderArtist(sent.response.body, current.rawId)
                        cache.writeEntities(CacheWriteStamp(sent.issueSeq, cache.now(), reader.sessionEpoch?.key), CacheEntitySource.Detail, CacheEntities(artists = listOf(artist)))
                        artist.name
                    }
                    "artist" to name
                }
                val parameters = mapOf(artist, "count" to "20")
                val sent = reader.send("getTopSongs", parameters).requireOk("getTopSongs", parameters)
                val tracks = parseReaderTopSongs(sent.response.body, if (byId) null else current.rawId)
                cache.writeEntities(CacheWriteStamp(sent.issueSeq, cache.now(), reader.sessionEpoch?.key), CacheEntitySource.ListPage, CacheEntities(tracks = tracks))
                serverTopSongs = tracks.map { it.rawId }.takeIf { it.isNotEmpty() }
                readAt = cache.now()
                serverTopSongs?.let { reader.topSongsRead[current.rawId] = it to cache.now() } ?: reader.topSongsRead.remove(current.rawId)
                failure = null
                readSucceeded()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (thrown: Throwable) { readFailed(thrown) }
        answered = true
        revalidationPending = false
        emitSnapshot()
    }
    override fun snapshot(): LibraryPublication {
        val awaited = query is LibraryQuery.ArtistTopSongs && serverTopSongs == null && !answered && reader.online
        val rows = when (val current = query) {
            LibraryQuery.Downloaded -> reader.downloads.trackSets(cache.serverId).newestFirst.mapNotNull { id ->
                cache.track(id)?.let { CachedListRow(0, CacheItemKind.Track, track = it) }
            }
            LibraryQuery.DownloadedAlbumsRecent -> reader.downloads.trackSets(cache.serverId).newestFirst
                .mapNotNull { cache.track(it)?.record }.albums()
                .map { CachedListRow(0, CacheItemKind.Album, album = it) }
            LibraryQuery.DownloadedAlbums, LibraryQuery.DownloadedArtists -> {
                val tracks = reader.downloads.trackSets(cache.serverId).newestFirst.mapNotNull(cache::track)
                if (current == LibraryQuery.DownloadedAlbums) {
                    tracks.mapNotNull { it.record }.albums()
                        .map { CachedListRow(0, CacheItemKind.Album, album = it) }
                } else {
                    // The album artist, as the albums are shelved; a song without one by its artist.
                    val byArtist = tracks.mapNotNull { track ->
                        val record = track.record ?: return@mapNotNull null
                        val credit = cache.downloadedArtist(record) ?: return@mapNotNull null
                        credit to record.albumRawId
                    }.groupBy { (credit, _) -> requireNotNull(credit.artistRawId) }
                    byArtist.map { (rawId, songs) ->
                        val artist = cache.artist(rawId) ?: CachedArtist(
                            CacheArtistRecord(rawId, songs.first().first.name), CacheRowState(null, null, 0, 0, false),
                        )
                        val releases = songs.mapNotNull { it.second }.distinct()
                        artist.copy(record = artist.record.copy(albumCount = releases.size.takeIf { it > 0 }))
                    }
                        .sortedByCatalogKey(stripArticles = true, { it.record.name }, { it.record.rawId })
                        .map { CachedListRow(0, CacheItemKind.Artist, artist = it) }
                }
            }
            LibraryQuery.DownloadedPlaylists -> reader.downloads.downloadedPlaylistRawIds(cache.serverId).mapNotNull(cache::playlist)
                .sortedWith(compareBy<CachedPlaylist> { catalogSortKey(it.record.name, stripArticles = false) }.thenBy { it.record.rawId })
                .map { CachedListRow(0, CacheItemKind.Playlist, playlist = it) }
            LibraryQuery.Pinned -> cache.depthQueries.selectUserEntries(cache.serverId).executeAsList().filter { it.category.startsWith("pin.") }.mapNotNull { pin ->
                when (pin.category) {
                    "pin.album" -> cache.album(pin.raw_id)?.let { CachedListRow(0, CacheItemKind.Album, album = it) }
                    "pin.artist" -> cache.artist(pin.raw_id)?.let { CachedListRow(0, CacheItemKind.Artist, artist = it) }
                    "pin.track" -> cache.track(pin.raw_id)?.let { CachedListRow(0, CacheItemKind.Track, track = it) }
                    "pin.playlist" -> cache.playlist(pin.raw_id)?.let { CachedListRow(0, CacheItemKind.Playlist, playlist = it) }
                    else -> null
                }
            }
            LibraryQuery.RecentlySearched -> cache.depthQueries.selectUserEntries(cache.serverId).executeAsList()
                .filter { it.category == SEARCHED }.mapNotNull { cache.listRow(it.raw_id.substringBefore(':'), it.value_) }
            is LibraryQuery.ArtistTopSongs -> {
                val name = cache.artist(current.rawId)?.record?.name
                val tracks = if (awaited) emptyList() else serverTopSongs?.mapNotNull(cache::track) ?: cache.localTracks().filter { t ->
                    t.record?.credits?.any { it.artistRawId == current.rawId || (it.artistRawId == null && it.name == name) } == true &&
                        ((t.userState.playCount ?: 0) > 0 || t.userState.starred == true)
                }.sortedWith(compareByDescending<CachedTrack> { it.userState.playCount ?: 0 }.thenByDescending { it.userState.starred == true }.thenBy { it.record?.title }).take(20)
                tracks.map { CachedListRow(0, CacheItemKind.Track, track = it) }
            }
            else -> emptyList()
        }.mapIndexed { index, row -> row.copy(position = index) }
        val readItems = itemsOf(rows, true).first
        val category = when (query) {
            LibraryQuery.Downloaded -> "downloaded"
            LibraryQuery.DownloadedAlbums -> "downloaded.albums"
            else -> null
        }
        var order = if (query == LibraryQuery.DownloadedAlbumsRecent) ListOrder("recentlyAdded", emptyList()) else null
        val items = if (category == null) readItems else {
            val (sort, filter) = reader.categoryChoice(category, "title", "all")
            order = localOrders(category, readItems).choice(sort)
            val ranks = if (ListSort.named(sort) in ListSort.added) readItems.withIndex().associate { it.value.rawId to -it.index.toLong() } else null
            reader.arrangeCategory(readItems, category, order.shown, filter, ranks)
        }
        return LibraryPublication(query, 0,
            if (query is LibraryQuery.ArtistTopSongs) cachedFreshness(readAt, serverTopSongs != null) else LibraryFreshness.Cached(null, if (reader.online) LibraryCachedReason.Stale else offlineReason()),
            if (query is LibraryQuery.ArtistTopSongs) LibraryCoverage.Open else LibraryCoverage.Complete,
            items.size, null, items, if (awaited) LibraryItemsState.Loading else LibraryItemsState.Present, LibraryItemsOrder.LocalView,
            listOrder = order?.shown, orders = order?.orders.orEmpty())
    }
    private fun List<CacheTrackRecord>.albums(): List<CachedAlbum> = groupBy { it.albumRawId }.mapNotNull { (rawId, songs) ->
        if (rawId == null) return@mapNotNull null
        val album = cache.album(rawId) ?: songs.albumFromSongs(rawId)?.let {
            CachedAlbum(it, CacheRowState(null, null, 0, 0, false), detailComplete = false)
        } ?: return@mapNotNull null
        album.copy(record = album.record.copy(userState = album.record.userState.withSongs(songs)))
    }
    override fun mentionsAny(rawIds: Set<String>): Boolean = true
    override fun loadMore() { reader.checkConfined() }
    override fun loadBefore() { reader.checkConfined() }
    override fun setViewport(firstIndex: Int, lastIndex: Int) { reader.checkConfined() }
}

/** Whether every word of [text] is somewhere in the names a row shows, as the server's search matches them. */
internal fun LibraryItem.hasEveryWordOf(text: String): Boolean {
    val names = normalizeSearchText(when (this) {
        is LibraryItem.Track -> listOfNotNull(title, artistName, albumTitle).joinToString("\n")
        is LibraryItem.Album -> listOfNotNull(title, artistName).joinToString("\n")
        is LibraryItem.Artist -> name
        is LibraryItem.Playlist -> name
        is LibraryItem.Genre -> rawId
    })
    return normalizeSearchText(text).split(' ').all { it in names }
}

internal fun String.isReleaseDateSort(): Boolean = ListSort.named(this) in listOf(ListSort.ReleaseDate, ListSort.ReleaseDateAscending)

internal fun String?.instantMillis(): Long? = this?.let { runCatching { kotlin.time.Instant.parse(it).toEpochMilliseconds() }.getOrNull() }

private fun releaseKey(original: String?, edition: String?, year: Int?): String? =
    original ?: edition ?: year?.takeIf { it in 1..9999 }?.toString()?.padStart(4, '0')

internal data class ListOrder(val shown: String?, val orders: List<String>)

internal fun List<ListSort>.choice(sort: String): ListOrder {
    val chosen = ListSort.named(sort)?.takeIf { it in this } ?: firstOrNull()
    return ListOrder(chosen?.wireName, map { it.wireName })
}

internal fun localOrders(category: String, items: List<LibraryItem>): List<ListSort> {
    val playlists = category.endsWith("playlists")
    val supported = when {
        playlists -> ListSort.titles + ListSort.updated + ListSort.added + ListSort.played
        category.endsWith("artists") -> ListSort.artists
        category.endsWith("albums") -> ListSort.albums
        else -> ListSort.songs
    }
    val ranked = category.startsWith("myLibrary.") || category.startsWith("downloaded")
    val added = ranked || items.any { it.added.instantMillis() != null }
    val changed = playlists && items.any { (it as? LibraryItem.Playlist)?.changed.instantMillis() != null }
    val played = items.any { it.played.instantMillis() != null }
    val plays = items.any { (it.playCount ?: 0) > 0 }
    return supported.filter {
        when (it) {
            in ListSort.added -> added
            in ListSort.updated -> changed
            in ListSort.played -> played
            in ListSort.plays -> plays
            else -> true
        }
    }
}

/** The sort and filter in force for [category]: the person's saved choice, or what the screen opened with. */
internal fun LibraryReader.categoryChoice(category: String, fallbackSort: String, fallbackFilter: String): Pair<String, String> {
    if (cache.depthValue("category", category.lowercase()) == null) return fallbackSort to fallbackFilter
    val state = cache.libraryDepthState()
    return state.sort(category) to state.filter(category)
}

internal fun LibraryReader.applyCategory(items: List<LibraryItem>, category: String): List<LibraryItem> {
    val (sort, filter) = categoryChoice(category, "title", "all")
    return arrangeCategory(items, category, sort, filter)
}

/** [items] in the order [sort], and only those [chosen] lets through. */
internal fun LibraryReader.arrangeCategory(
    items: List<LibraryItem>,
    category: String,
    sort: String?,
    chosen: String,
    ranks: Map<String, Long>? = null,
): List<LibraryItem> {
    // Playlists are filtered by typed text alone: "favorites" there is part of a name.
    val filter = if (category.lowercase().endsWith("playlists") && chosen.lowercase() !in setOf("", "all")) {
        "text:" + chosen.removePrefix("text:")
    } else chosen
    if (sort == null && filter.lowercase() in setOf("", "all")) return items
    val releases = if (sort?.isReleaseDateSort() == true && items.firstOrNull() is LibraryItem.Track) {
        cache.localAlbums().associate { (record) -> record.rawId to releaseKey(record.originalReleaseDate, record.releaseDate, record.year) }
    } else emptyMap()
    val sorted = sortLibraryItems(items, sort, if (filter == "downloaded") "all" else filter, ranks, releases)
    if (filter != "downloaded") return sorted
    val downloaded = downloads.downloadedTrackRawIds(cache.serverId)
    val downloadedRecords = downloaded.mapNotNull { cache.track(it)?.record }
    val downloadedAlbums = downloadedRecords.mapNotNull { it.albumRawId }.toSet()
    val downloadedArtists = downloadedRecords.flatMap { it.credits }.mapNotNull { it.artistRawId }.toSet()
    return sorted.filter { item -> when (item) {
        is LibraryItem.Track -> item.rawId in downloaded
        is LibraryItem.Album -> item.rawId in downloadedAlbums
        is LibraryItem.Artist -> item.rawId in downloadedArtists
        else -> false
    } }
}

internal fun <T> LibraryReader.applyMyLibraryCategory(
    items: List<T>, category: String, id: (T) -> String, rank: (T) -> Long, fallbackSort: String = "title",
    filtered: Boolean = true, onOrder: (ListOrder, ListSort?) -> Unit = { _, _ -> }, item: (T) -> LibraryItem,
): List<T> {
    val (sort, chosenFilter) = categoryChoice(category, fallbackSort, "all")
    val filter = if (filtered) chosenFilter else "all"
    val rows = items.map(item)
    val order = localOrders(category, rows).choice(sort)
    val requested = ListSort.named(sort)
    onOrder(order, requested)
    val byId = items.associateBy(id)
    val ranks = if (requested in ListSort.added) items.associate { id(it) to rank(it) } else null
    return arrangeCategory(rows, category, order.shown, filter, ranks).mapNotNull { byId[it.rawId] }
}
