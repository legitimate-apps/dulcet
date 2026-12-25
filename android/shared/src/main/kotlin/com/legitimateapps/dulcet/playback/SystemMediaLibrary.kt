package com.legitimateapps.dulcet.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.library.MyLibraryPublication
import com.legitimateapps.dulcet.library.SavedAccountConnection
import com.legitimateapps.dulcet.library.canBeQueued
import com.legitimateapps.dulcet.library.toLibraryItem
import com.legitimateapps.dulcet.library.toShell
import com.legitimateapps.dulcet.shared.R
import com.legitimateapps.dulcet.library.MyLibrarySong
import kotlinx.coroutines.*
import com.legitimateapps.dulcet.library.toTrack as libraryTrack

/** A driver-safe projection of the same core reader as the native library. IDs carry no URLs. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SystemMediaLibrary(
    private val context: Context,
    private val scope: CoroutineScope,
    private val playback: () -> AndroidPlaybackController?,
) : MediaLibrarySession.Callback {
    private val issued = mutableMapOf<String, AndroidLibraryItem>()
    private var accountId: String? = null
    /** Where a list's items come from: the server's reader, or the person's own library. */
    private sealed interface Source {
        data class Query(val query: AndroidLibraryQuery) : Source
        data class Mine(val list: String) : Source
    }
    private data class BrowsePage(val source: Source, val offset: Int, val list: String)
    private val pages = mutableMapOf<String, BrowsePage>()
    private val stations = mutableMapOf<String, AndroidRadioStation>()
    /** The songs each song was last listed with: choosing it plays on from there. */
    private val listed = mutableMapOf<String, Listed>()
    private class Listed(val songs: List<AndroidLibraryItem.Track>, val name: String, val source: AndroidLibraryItem?)

    override fun onConnectAsync(session: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.ConnectionResult> =
        com.google.common.util.concurrent.Futures.immediateFuture(
            // Media3's trust check includes our UID. A claimed package name alone is not
            // authentication when the connecting package is not visible to the service.
            if (controller.isTrusted)
                MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                    .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS)
                    .setAvailablePlayerCommands(session.player.availableCommands.buildUpon()
                        .add(Player.COMMAND_SET_MEDIA_ITEM).add(Player.COMMAND_CHANGE_MEDIA_ITEMS).build()).build()
            else MediaSession.ConnectionResult.reject())

    override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: MediaLibraryService.LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
        com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "Dulcet"), params))

    override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: MediaLibraryService.LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        if (parentId == ROOT) return@future LibraryResult.ofItemList(listOf(LIBRARY, PLAYLISTS, RADIO, RECENT).map { folder(it, title(it)) }, params)
        val reader = reader() ?: return@future LibraryResult.ofError(SessionResult.RESULT_ERROR_SESSION_AUTHENTICATION_EXPIRED)
        if (parentId == LIBRARY) return@future LibraryResult.ofItemList(library(reader), params)
        if (parentId == RADIO) return@future LibraryResult.ofItemList(radio(reader), params)
        val continuation = pages[parentId]
        val offset = continuation?.offset ?: 0
        val source = continuation?.source ?: when (parentId) {
            MY_ARTISTS, MY_ALBUMS, MY_SONGS -> Source.Mine(parentId)
            else -> Source.Query(when (parentId) {
                ARTISTS -> AndroidLibraryQuery.Artists()
                ALBUMS -> AndroidLibraryQuery.AlbumList(AndroidAlbumListType.AlphabeticalByName)
                SONGS -> AndroidLibraryQuery.Songs()
                GENRES -> AndroidLibraryQuery.Genres
                ADDED -> AndroidLibraryQuery.AlbumList(AndroidAlbumListType.Newest)
                PLAYLISTS -> AndroidLibraryQuery.Playlists
                RECENT -> AndroidLibraryQuery.AlbumList(AndroidAlbumListType.Recent)
                FAVOURITES -> AndroidLibraryQuery.Starred
                DOWNLOADED -> AndroidLibraryQuery.Downloaded
                else -> when (val item = issued[parentId]) {
                    is AndroidLibraryItem.Album -> AndroidLibraryQuery.Album(item.rawId)
                    is AndroidLibraryItem.Playlist -> AndroidLibraryQuery.Playlist(item.rawId)
                    is AndroidLibraryItem.Artist -> AndroidLibraryQuery.Artist(item.rawId)
                    is AndroidLibraryItem.Genre -> AndroidLibraryQuery.SongsByGenre(item.rawId)
                    else -> return@future LibraryResult.ofError(SessionResult.RESULT_ERROR_BAD_VALUE)
                }
            })
        }
        val items = when (source) {
            is Source.Query -> read(reader, source.query, offset + 101).items
            is Source.Mine -> mine(reader)?.let { mine ->
                when (source.list) {
                    MY_ARTISTS -> mine.artists.map { it.toLibraryItem() }
                    MY_ALBUMS -> mine.albums.map { it.toLibraryItem() }
                    else -> mine.songs.map { it.toLibraryTrack() }
                }
            }.orEmpty()
        }
        val opened = issued[continuation?.list ?: parentId]
        val list = Listed(items.filterIsInstance<AndroidLibraryItem.Track>(), opened?.name() ?: title(continuation?.list ?: parentId), opened)
        val children = items.drop(offset).take(100).map { item -> mediaItem(item).also { if (item is AndroidLibraryItem.Track) listed[it.mediaId] = list } }.toMutableList()
        // Auto requests one list. Explicit continuation folders keep every page driver-accessible.
        if (items.size > offset + 100) {
            val next = "dulcet.page." + java.util.UUID.randomUUID()
            pages[next] = BrowsePage(source, offset + 100, continuation?.list ?: parentId)
            children += folder(next, "More…")
        }
        LibraryResult.ofItemList(children, params)
    }

    /** My Library and Server Library under their names, as on the phone; one list where the person keeps nothing of their own. */
    private suspend fun library(reader: AndroidLibraryReader): List<MediaItem> {
        val both = mine(reader)?.songs?.isNotEmpty() == true
        val kept = listOf(DOWNLOADED, FAVOURITES)
        val server = listOf(SHUFFLE_SERVER, ARTISTS, ALBUMS, SONGS, GENRES, ADDED)
        fun rows(ids: List<String>, group: Int?) = ids.map { id ->
            if (id == SHUFFLE_SERVER || id == SHUFFLE_MINE) row(id, title(id), group?.let(context::getString)) else folder(id, title(id), group?.let(context::getString))
        }
        return if (both) rows(listOf(SHUFFLE_MINE, MY_ARTISTS, MY_ALBUMS, MY_SONGS) + kept, R.string.search_my_library) + rows(server, R.string.search_server_library)
            else rows(server + kept, null)
    }

    private suspend fun radio(reader: AndroidLibraryReader): List<MediaItem> {
        val answer = CompletableDeferred<AndroidRadioPageOutcome>()
        AndroidRadio(reader).page { answer.complete(it) }
        return withTimeout(15_000) { answer.await() }.sections.orEmpty().flatMap { section ->
            section.stations.map { station ->
                val id = Uri.Builder().scheme("dulcet").authority(accountId).appendPath("station").appendPath(station.source).appendPath(station.id).build().toString()
                stations[id] = station
                row(id, station.title, section.title)
            }
        }
    }

    /** The person's own library, or null where the server keeps none. */
    private suspend fun mine(reader: AndroidLibraryReader): MyLibraryPublication? {
        val answer = CompletableDeferred<AndroidMyLibraryPublication?>()
        val library = AndroidMyLibrary(reader)
        val watch = library.observe(AndroidMyLibrarySort.Alphabetical) {
            when {
                it.availability == AndroidMyLibraryAvailability.Unavailable -> answer.complete(null)
                it.songs.isNotEmpty() || it.syncState == AndroidMyLibrarySyncState.Current || it.syncState == AndroidMyLibrarySyncState.Cached -> answer.complete(it)
            }
        }
        library.refresh()
        return try { withTimeoutOrNull(5_000) { answer.await() }?.toShell() } finally { watch.close() }
    }

    private fun title(id: String): String = when (id) {
        ROOT -> "Dulcet"
        LIBRARY -> context.getString(R.string.car_library)
        RADIO -> context.getString(R.string.car_radio)
        PLAYLISTS -> context.getString(R.string.car_playlists)
        RECENT -> context.getString(R.string.library_home_recent)
        ADDED -> context.getString(R.string.library_home_newest)
        FAVOURITES -> context.getString(R.string.library_home_favourites)
        DOWNLOADED -> context.getString(R.string.car_downloaded)
        GENRES -> context.getString(R.string.library_genres)
        ARTISTS, MY_ARTISTS -> context.getString(R.string.car_artists)
        ALBUMS, MY_ALBUMS -> context.getString(R.string.car_albums)
        SONGS, MY_SONGS -> context.getString(R.string.search_group_songs)
        else -> context.getString(R.string.car_shuffle)
    }

    override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> = future {
        if (mediaId == SHUFFLE_MINE || mediaId == SHUFFLE_SERVER) return@future LibraryResult.ofItem(row(mediaId, title(mediaId), null), null)
        if (mediaId in BUILT_IN) return@future LibraryResult.ofItem(folder(mediaId, title(mediaId)), null)
        stations[mediaId]?.let { return@future LibraryResult.ofItem(row(mediaId, it.title, null), null) }
        reader() ?: return@future LibraryResult.ofError(SessionResult.RESULT_ERROR_SESSION_AUTHENTICATION_EXPIRED)
        pages[mediaId]?.let { return@future LibraryResult.ofItem(folder(mediaId, "More…"), null) }
        issued[mediaId]?.let { LibraryResult.ofItem(mediaItem(it), null) }
            ?: LibraryResult.ofError(SessionResult.RESULT_ERROR_BAD_VALUE)
    }

    override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: MediaLibraryService.LibraryParams?): ListenableFuture<LibraryResult<Void>> = future {
        val results = search(query)
        session.notifySearchResultChanged(browser, query, results.size, params)
        LibraryResult.ofVoid(params)
    }

    override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: MediaLibraryService.LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        LibraryResult.ofItemList(search(query), params)
    }

    override fun onSetMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = future {
        val reader = reader() ?: throw IllegalStateException("Connect an account first")
        val requested = mediaItems.getOrNull(if (startIndex == C.INDEX_UNSET) 0 else startIndex)
            ?: throw IllegalArgumentException("No music selected")
        stations[requested.mediaId]?.let { station ->
            val answer = CompletableDeferred<AndroidStationStartOutcome>()
            AndroidRadio(reader).start(station, STATION_SONGS) { answer.complete(it) }
            val start = withTimeout(15_000) { answer.await() }.start
            check(start != null && start.tracks.isNotEmpty()) { "Station unavailable" }
            playback()?.playStation(start) ?: throw IllegalStateException("Playback unavailable")
            return@future MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET)
        }
        if (requested.mediaId == SHUFFLE_MINE || requested.mediaId == SHUFFLE_SERVER) {
            val own = requested.mediaId == SHUFFLE_MINE
            val songs = if (own) mine(reader)?.songs.orEmpty().shuffled().take(SHUFFLED).map { it.toLibraryTrack() }
                else read(reader, AndroidLibraryQuery.ShuffleSongs).items.filterIsInstance<AndroidLibraryItem.Track>()
            val shuffled = accountId?.let { account -> songs.mapNotNull { it.toTrack(account) } }.orEmpty()
            check(shuffled.isNotEmpty()) { "Music unavailable" }
            playback()?.playQueue(shuffled, 0, AndroidQueueSource.Library, context.getString(if (own) R.string.search_my_library else R.string.search_server_library))
                ?: throw IllegalStateException("Playback unavailable")
            return@future MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET)
        }
        val item = issued[requested.mediaId] ?: requested.requestMetadata.searchQuery?.let { query ->
            val matches = search(query)
            if (matches.size == 1) issued[matches.single().mediaId] else null
        } ?: throw IllegalArgumentException("Select music from Dulcet's library")
        val provider = accountId ?: throw IllegalStateException("Account unavailable")
        // A song plays on through the list it was chosen from, from a little before it.
        val around = (item as? AndroidLibraryItem.Track)?.let { song ->
            val songs = listed[requested.mediaId]?.songs.orEmpty()
            val at = songs.indexOfFirst { it.rawId == song.rawId }
            if (at < 0) emptyList() else songs.subList(maxOf(0, at - BEFORE), minOf(songs.size, at + AFTER))
        }.orEmpty()
        val tracks = when (item) {
            is AndroidLibraryItem.Track -> around.mapNotNull { it.toTrack(provider) }.ifEmpty { listOfNotNull(item.toTrack(provider)) }
            is AndroidLibraryItem.Album -> read(reader, AndroidLibraryQuery.Album(item.rawId)).items.filterIsInstance<AndroidLibraryItem.Track>().mapNotNull { it.toTrack(provider) }
            is AndroidLibraryItem.Playlist -> read(reader, AndroidLibraryQuery.Playlist(item.rawId)).items.filterIsInstance<AndroidLibraryItem.Track>().mapNotNull { it.toTrack(provider) }
            else -> emptyList()
        }
        check(AndroidAccountCredentialStore(context).activeAccountId() == provider && tracks.isNotEmpty()) { "Music unavailable" }
        val from = if (item is AndroidLibraryItem.Track) listed[requested.mediaId]?.source else item
        val kind = when (from) { is AndroidLibraryItem.Album -> AndroidQueueSource.Album; is AndroidLibraryItem.Playlist -> AndroidQueueSource.Playlist; else -> AndroidQueueSource.Library }
        val name = (from?.name() ?: listed[requested.mediaId]?.name ?: item.name()).ifBlank { item.name() }.ifBlank { context.getString(com.legitimateapps.dulcet.core.R.string.playback_untitled) }
        playback()?.playQueue(tracks, tracks.indexOfFirst { it.rawId == item.rawId }.coerceAtLeast(0), kind, name, from?.rawId?.takeIf { kind != AndroidQueueSource.Library })
            ?: throw IllegalStateException("Playback unavailable")
        // The session's player ignores generic replacement. Only core-validated playQueue installs sources.
        MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET)
    }

    private fun reader(): AndroidLibraryReader? {
        val account = runCatching { AndroidAccountCredentialStore(context).load() }.getOrNull() ?: return null
        if (accountId != account.id) { issued.clear(); pages.clear(); stations.clear(); listed.clear(); accountId = account.id }
        val reader = AndroidLibraryReader.forAccount(context, AndroidLibraryReaderAccount(account.id, account.serverUrl, account.username, account.password, account.allowLocalHttp), false)
        SavedAccountConnection.reconnectChosen(reader)
        reader.reconnect()
        return reader
    }

    private suspend fun read(reader: AndroidLibraryReader, query: AndroidLibraryQuery, minimum: Int = 0): AndroidLibraryPublication = withTimeout(15_000) {
        var latest: AndroidLibraryPublication? = null
        var extendedSize: Int? = null
        val window = reader.openWindow(query) { latest = it }
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val publication = latest
                if (publication != null && publication.freshness !is AndroidLibraryFreshness.Loading && publication.itemsState != AndroidLibraryItemsState.Loading) {
                    val grows = publication.coverage in listOf(AndroidLibraryCoverage.Open, AndroidLibraryCoverage.UnverifiedScanning, AndroidLibraryCoverage.UnverifiedNoEpoch)
                    if (publication.items.size >= minimum || !grows) return@withTimeout publication
                    if (extendedSize != publication.items.size) { extendedSize = publication.items.size; window.setViewport(0, maxOf(0, publication.items.size - 1)); window.loadMore() }
                }
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        } finally { window.close() }
    }

    private suspend fun search(query: String): List<MediaItem> {
        val reader = reader() ?: return emptyList()
        return withTimeout(15_000) {
            val answer = CompletableDeferred<List<MediaItem>>()
            val search = reader.openSearch { publication ->
                if (publication.query == query && publication.scope !is AndroidLibrarySearchScope.DeviceWhileServerPending) {
                    val tracks = publication.rows.filter { it.item.type == SearchResultType.Track }.map { row ->
                        val result = row.item
                        val track = AndroidLibraryItem.Track(result.id.rawId, result.title, result.albumRawId, result.albumTitle,
                            result.credits.firstOrNull()?.name, null, null, null, result.duration?.inWholeMilliseconds,
                            null, result.artworkKey, row.favourite, row.rating, null,
                            row.playability ?: AndroidLibraryPlayability.Streamable, false)
                        mediaItem(track)
                    }
                    answer.complete(tracks)
                }
            }
            try { search.updateQuery(query); answer.await() } finally { search.close() }
        }
    }

    private fun AndroidLibraryItem.name(): String = when (this) { is AndroidLibraryItem.Track -> title?.takeIf { it.isNotBlank() } ?: context.getString(com.legitimateapps.dulcet.core.R.string.playback_untitled); is AndroidLibraryItem.Album -> title; is AndroidLibraryItem.Artist -> name; is AndroidLibraryItem.Playlist -> name; is AndroidLibraryItem.Genre -> rawId }

    private fun mediaItem(item: AndroidLibraryItem): MediaItem {
        val kind = when (item) { is AndroidLibraryItem.Track -> "song"; is AndroidLibraryItem.Album -> "album"; is AndroidLibraryItem.Artist -> "artist"; is AndroidLibraryItem.Playlist -> "playlist"; is AndroidLibraryItem.Genre -> "genre" }
        val id = Uri.Builder().scheme("dulcet").authority(accountId).appendPath(kind).appendPath(item.rawId).build().toString()
        issued[id] = item
        val title = item.name()
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setTitle(title)
            .setIsBrowsable(item !is AndroidLibraryItem.Track).setIsPlayable(item is AndroidLibraryItem.Track && item.canBeQueued())
            .setMediaType(if (item is AndroidLibraryItem.Track) MediaMetadata.MEDIA_TYPE_MUSIC else MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build()
    }
    internal fun AndroidLibraryItem.Track.toTrack(provider: String): AndroidTrack? =
        if (!canBeQueued()) null else libraryTrack(provider)

    private fun MyLibrarySong.toLibraryTrack(): AndroidLibraryItem.Track = libraryTrack()

    private fun <T> future(block: suspend () -> T): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        val job = scope.launch { try { future.set(block()) } catch (error: Exception) { future.setException(IllegalStateException("Dulcet media request unavailable")) } }
        future.addListener({ if (future.isCancelled) job.cancel() }, java.util.concurrent.Executor { it.run() })
        return future
    }
    companion object {
        const val ROOT = "dulcet.root"
        const val LIBRARY = "dulcet.library"
        const val RADIO = "dulcet.radio"
        const val MY_ARTISTS = "dulcet.mine.artists"
        const val MY_ALBUMS = "dulcet.mine.albums"
        const val MY_SONGS = "dulcet.mine.songs"
        const val SHUFFLE_MINE = "dulcet.mine.shuffle"
        const val SHUFFLE_SERVER = "dulcet.shuffle"
        const val ARTISTS = "dulcet.artists"
        const val ALBUMS = "dulcet.albums"
        const val SONGS = "dulcet.songs"
        const val GENRES = "dulcet.genres"
        const val ADDED = "dulcet.added"
        const val PLAYLISTS = "dulcet.playlists"
        const val RECENT = "dulcet.recent"
        const val FAVOURITES = "dulcet.favourites"
        const val DOWNLOADED = "dulcet.downloaded"
        private val BUILT_IN = setOf(ROOT, LIBRARY, RADIO, MY_ARTISTS, MY_ALBUMS, MY_SONGS, ARTISTS, ALBUMS, SONGS, GENRES, ADDED, PLAYLISTS, RECENT, FAVOURITES, DOWNLOADED)
        private const val STATION_SONGS = 25
        private const val SHUFFLED = 500
        private const val BEFORE = 50
        private const val AFTER = 450

        fun folder(id: String, title: String, group: String? = null): MediaItem = entry(id, title, group, browsable = true)
        /** A row that plays when it is chosen. */
        fun row(id: String, title: String, group: String?): MediaItem = entry(id, title, group, browsable = false)
        private fun entry(id: String, title: String, group: String?, browsable: Boolean): MediaItem = MediaItem.Builder().setMediaId(id)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setIsBrowsable(browsable).setIsPlayable(!browsable)
                .setMediaType(if (browsable) MediaMetadata.MEDIA_TYPE_FOLDER_MIXED else MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                .setExtras(group?.let { android.os.Bundle().apply { putString(androidx.media3.session.MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) } })
                .build()).build()
    }
}
