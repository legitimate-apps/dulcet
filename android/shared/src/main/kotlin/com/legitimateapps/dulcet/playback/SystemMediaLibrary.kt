package com.legitimateapps.dulcet.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.*
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.*
import com.legitimateapps.dulcet.StoredAccount
import com.legitimateapps.dulcet.CredentialStoreException
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.library.*
import com.legitimateapps.dulcet.shared.R
import kotlinx.coroutines.*
import com.legitimateapps.dulcet.library.toTrack as libraryTrack

internal fun AndroidPlaybackState.resumeTitle(context: Context): String {
    val track = queue.getOrNull(currentIndex ?: queue.lastIndex)?.track
    return title.ifBlank { track?.title.orEmpty() }.ifBlank {
        val saved = context.getSharedPreferences("dulcet.widget", Context.MODE_PRIVATE)
        if (saved.getBoolean("hasSession", false)) saved.getString("title", null).orEmpty() else ""
    }.ifBlank { context.getString(com.legitimateapps.dulcet.core.R.string.playback_untitled) }
}

private typealias CarPlay = (AndroidPlaybackController) -> Unit

/** A driver-safe projection of the same core reader as the native library. IDs carry no URLs. */
@OptIn(UnstableApi::class)
internal class SystemMediaLibrary(
    private val context: Context,
    private val scope: CoroutineScope,
    private val playback: () -> AndroidPlaybackController?,
    private val isNetworkAvailable: () -> Boolean,
    private val toggleCurrentFavourite: ((Boolean) -> Unit) -> Unit,
    private val awaitPlayback: suspend () -> AndroidPlaybackController?,
    private val saved: () -> StoredAccount?,
    private val awaitAccount: suspend () -> Unit = {},
) : MediaLibrarySession.Callback {
    constructor(context: Context, scope: CoroutineScope, playback: () -> AndroidPlaybackController?) :
        this(context, scope, playback, { true }, { it(false) }, { playback() }, { null })

    private class PlaylistPosition(val publication: AndroidLibraryPublication, val index: Int)

    private sealed interface Issued {
        data class Item(val item: AndroidLibraryItem, val downloadedOnly: Boolean = false,
            val position: PlaylistPosition? = null) : Issued
        data class PlaylistFolder(val folderId: String, val name: String) : Issued
        data class ContainerPlay(val target: Any, val downloadedOnly: Boolean, val shuffle: Boolean, val title: String) : Issued
    }
    private sealed interface Source {
        data class Query(val query: AndroidLibraryQuery, val downloadedOnly: Boolean = false) : Source
        data class Mine(val list: String) : Source
    }
    private data class BrowsePage(val source: Source, val offset: Int, val list: String)
    private class Listed(val songs: List<AndroidLibraryItem.Track>, val name: String, val source: AndroidLibraryItem?)
    private class CarError(val error: SessionError) : Exception(error.message)

    private val issued = mutableMapOf<String, Issued>()
    private val pages = mutableMapOf<String, BrowsePage>()
    private val stations = mutableMapOf<String, AndroidRadioStation>()
    private val listed = mutableMapOf<String, Listed>()
    private val openParents = LinkedHashSet<String>()
    private var accountId: String? = null
    private class SearchResult(val items: List<MediaItem> = emptyList(), val error: SessionError? = null)
    private val searches = mutableMapOf<MediaSession.ControllerInfo, LinkedHashMap<String, SearchResult>>()
    private var session: MediaLibrarySession? = null
    private var reconnectWatch: AutoCloseable? = null
    private var watchedReader: AndroidLibraryReader? = null
    private var reconnectLoop: Job? = null
    private var lastReachable: Boolean? = null
    /** A song that Play asked for without the app's screen, waiting for the server's first answer. */
    private var waitingPlayer: AndroidPlaybackController? = null

    fun attach(mediaSession: MediaLibrarySession) { session = mediaSession }
    fun close() {
        searches.clear()
        stopReconnectLoop()
        reconnectWatch?.close(); reconnectWatch = null; watchedReader = null; lastReachable = null; session = null; waitingPlayer = null
    }

    fun notifyNetworkChanged(available: Boolean, changed: Boolean) {
        if (!available) lastReachable = false
        if (changed) notifyOpenLists()
        if (songWaits()) stopReconnectLoop()
        // A reader that was never asked counts as reachable: the song waiting for it says otherwise.
        if (available) (watchedReader ?: accountId?.let(AndroidLibraryReader::currentFor))?.takeIf { !it.isServerReachable || songWaits() }?.reconnect()
    }

    private fun stopReconnectLoop() { reconnectLoop?.cancel(); reconnectLoop = null }

    private fun songWaits(): Boolean = waitingPlayer?.state?.value?.let { it.needsReconnect && it.playWhenReady } == true
    private fun somebodyWaits(): Boolean = openParents.isNotEmpty() || songWaits()

    /** A line that isn't there is tried again for as long as the song waits (the player ends that after half an hour); any other answer ends it. */
    private fun songHeard(error: DomainError?) {
        if (error is DomainError.Transport) { lastReachable = false; ensureReconnectLoop() }
        else waitingPlayer?.abortHeldContact(error)
    }

    private fun ensureReconnectLoop() {
        if (reconnectLoop?.isActive == true || lastReachable != false || !somebodyWaits()) return
        reconnectLoop = scope.launch {
            var pause = SONG_RETRY_MS
            while (lastReachable == false && somebodyWaits()) {
                delay(if (songWaits()) pause else RECONNECT_RETRY_MS)
                pause = (pause * 2).coerceAtMost(RECONNECT_RETRY_MS)
                if (lastReachable != false || !somebodyWaits()) break
                if (isNetworkAvailable()) watchedReader?.reconnect()
            }
        }
    }

    private fun noteTransportFailure(reader: AndroidLibraryReader) {
        if (isNetworkAvailable()) reader.reconnect()
    }

    private fun notifyOpenLists() {
        val current = session ?: return
        for (parentId in (openParents + LIBRARY).toList()) current.notifyChildrenChanged(parentId, Int.MAX_VALUE, null)
    }

    private fun trackParent(parentId: String) {
        if (parentId == ROOT) return
        openParents.remove(parentId); openParents.add(parentId)
        while (openParents.size > MAX_OPEN_PARENTS) openParents.iterator().apply { next(); remove() }
        ensureReconnectLoop()
    }

    override fun onConnectAsync(session: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.ConnectionResult> =
        Futures.immediateFuture(
            if (controller.isTrusted) {
                val cmds = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                    .add(SessionCommand(PlaybackService.ACTION_TOGGLE_FAVOURITE, Bundle.EMPTY))
                    .add(SessionCommand(PlaybackService.ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY))
                    .add(SessionCommand(PlaybackService.ACTION_CYCLE_REPEAT, Bundle.EMPTY)).build()
                val playerCmds = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                    .add(Player.COMMAND_SET_MEDIA_ITEM).add(Player.COMMAND_CHANGE_MEDIA_ITEMS).build()
                MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                    .setAvailableSessionCommands(cmds).setAvailablePlayerCommands(playerCmds).build()
            } else MediaSession.ConnectionResult.reject(),
        )

    override fun onCustomCommand(
        session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle,
    ): ListenableFuture<SessionResult> {
        fun invalid() = Futures.immediateFuture(
            SessionResult(SessionError(SessionError.ERROR_INVALID_STATE, context.getString(R.string.car_error_unavailable))),
        )
        return when (customCommand.customAction) {
            PlaybackService.ACTION_TOGGLE_FAVOURITE ->
                SettableFuture.create<SessionResult>().also { reply ->
                    toggleCurrentFavourite { saved ->
                        if (saved) reply.set(SessionResult(SessionResult.RESULT_SUCCESS)) else reply.setFuture(invalid())
                    }
                }
            PlaybackService.ACTION_TOGGLE_SHUFFLE, PlaybackService.ACTION_CYCLE_REPEAT -> {
                val player = playback(); val state = player?.state?.value
                if (player == null || state == null || !state.hasSession || state.station != null) return invalid()
                if (customCommand.customAction == PlaybackService.ACTION_TOGGLE_SHUFFLE) player.setShuffle(!state.shuffle)
                else player.cycleRepeatMode()
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            else -> super.onCustomCommand(session, controller, customCommand, args)
        }
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        val job = scope.launch {
            val player = awaitPlayback()
            if (player == null || session !== mediaSession)
                future.setException(IllegalStateException(context.getString(R.string.car_error_sign_in)))
            else if (!future.isCancelled) future.setFuture(resumption(player, isForPlayback))
        }
        job.invokeOnCompletion { if (it != null) future.cancel(false) }
        return future
    }

    private fun resumption(player: AndroidPlaybackController, isForPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val state = player.state.value
        val entry = (state.currentIndex ?: state.queue.lastIndex.takeIf { it >= 0 })?.let(state.queue::getOrNull)
            ?: return Futures.immediateFailedFuture(IllegalStateException(context.getString(R.string.car_error_nothing_playable)))
        val track = entry.track
        val savedPrefs = context.getSharedPreferences("dulcet.widget", Context.MODE_PRIVATE)
        val hasSavedDisplay = savedPrefs.getBoolean("hasSession", false)
        val title = state.resumeTitle(context)
        val artist = state.artist ?: track.artist ?: if (hasSavedDisplay) {
            savedPrefs.getString("subtitle", null)?.takeIf { it.isNotBlank() }
        } else null
        val album = state.album ?: track.album
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setSubtitle(artist ?: album)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        (state.durationMilliseconds ?: track.durationMilliseconds)?.let(meta::setDurationMs)
        SystemArtworkProvider.coverUri(context, track.providerInstanceId, state.artworkKey ?: track.artworkKey)?.let(meta::setArtworkUri)
        val item = MediaItem.Builder()
            .setMediaId(entry.queueEntryId)
            .setMediaMetadata(meta.build())
            .build()
        if (isForPlayback) {
            openConnectionForPlayback(player)
        }
        return Futures.immediateFuture(
            MediaSession.MediaItemsWithStartPosition(
                listOf(item),
                0,
                state.positionMilliseconds.coerceAtLeast(0L),
            ),
        )
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val extras = Bundle().apply {
            putBoolean(EXTRA_SEARCH_SUPPORTED, true); putBoolean(EXTRA_CONTENT_STYLE_SUPPORTED, true)
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, STYLE_LIST)
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, STYLE_LIST)
        }
        return Futures.immediateFuture(
            LibraryResult.ofItem(builtInItem(ROOT), MediaLibraryService.LibraryParams.Builder().setExtras(extras).build()),
        )
    }

    private fun List<MediaItem>.page(page: Int, size: Int): List<MediaItem> {
        if (page < 0 || size <= 0) return emptyList()
        val start = page.toLong() * size
        if (start >= this.size) return emptyList()
        return subList(start.toInt(), minOf(start + size, this.size.toLong()).toInt())
    }

    override fun onGetChildren(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
        page: Int, pageSize: Int, params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = libraryFuture(params) {
        fun result(items: List<MediaItem>) = LibraryResult.ofItemList(items.page(page, pageSize), params)
        trackParent(parentId)
        if (parentId == ROOT) return@libraryFuture result(listOf(LIBRARY, PLAYLISTS, RADIO, RECENT).map(::builtInItem))
        if (parentId == DOWNLOADED) return@libraryFuture result(
            listOf(SHUFFLE_DOWNLOADED, DOWNLOADED_ALBUMS, DOWNLOADED_ARTISTS, DOWNLOADED_PLAYLISTS, DOWNLOADED_SONGS).map(::builtInItem))
        awaitAccount()
        val reader = reader() ?: return@libraryFuture errorResult(signInError(), params)
        if (parentId == LIBRARY) return@libraryFuture result(library(reader))
        if (parentId == RADIO) return@libraryFuture result(radio(reader))
        if (parentId == PLAYLISTS) return@libraryFuture result(playlistsInFolder(reader, null))
        (issued[parentId] as? Issued.PlaylistFolder)?.let { return@libraryFuture result(playlistsInFolder(reader, it.folderId)) }

        val cont = pages[parentId]
        val offset = cont?.offset ?: 0
        val effectiveParent = cont?.list ?: parentId
        val issuedParent = issued[effectiveParent]
        val downloadedOnly = (cont?.source as? Source.Query)?.downloadedOnly
            ?: (issuedParent as? Issued.Item)?.downloadedOnly ?: (effectiveParent in DOWNLOADED_BUCKETS)
        val source = cont?.source ?: when (parentId) {
            MY_ARTISTS, MY_ALBUMS, MY_SONGS -> Source.Mine(parentId)
            else -> Source.Query(queryFor(parentId) ?: return@libraryFuture errorResult(badValueError(), params), downloadedOnly)
        }
        val opened = (issuedParent as? Issued.Item)?.item
        val offlineArtist = if (opened is AndroidLibraryItem.Artist && (downloadedOnly || !isOnline(reader))) opened else null
        val pub = if (source is Source.Query && offlineArtist == null) read(reader, source.query, offset + PAGE_SIZE + 1) else null
        val items: List<AndroidLibraryItem> = when {
            offlineArtist != null -> offlineArtistItems(reader, offlineArtist)
            source is Source.Query -> pub!!.items
            else -> mine(reader)?.let { m ->
                when ((source as Source.Mine).list) {
                    MY_ARTISTS -> m.artists.map { it.toLibraryItem() }; MY_ALBUMS -> m.albums.map { it.toLibraryItem() }
                    else -> m.songs.map { it.toLibraryTrack() }
                }
            }.orEmpty()
        }
        val albumHeader = (pub?.header as? AndroidLibraryItem.Album) ?: (opened as? AndroidLibraryItem.Album)
        val list = Listed(items.filterIsInstance<AndroidLibraryItem.Track>(), opened?.name() ?: title(effectiveParent), opened)
        val dl = downloadedOnly || !isOnline(reader)
        val children = mutableListOf<MediaItem>()
        if (offset == 0) children += headerActions(effectiveParent, opened, items, dl)
        val isFav = effectiveParent == FAVOURITES
        for ((index, item) in items.drop(offset).take(PAGE_SIZE).withIndex()) {
            val position = if (item is AndroidLibraryItem.Track && pub != null && pub.header is AndroidLibraryItem.Playlist)
                PlaylistPosition(pub, offset + index) else null
            val child = mediaItem(item, dl && (item is AndroidLibraryItem.Album || item is AndroidLibraryItem.Artist),
                albumHeader, if (isFav) favouriteGroup(item) else null, if (isFav && item !is AndroidLibraryItem.Track) STYLE_LIST else null,
                position = position)
            if (item is AndroidLibraryItem.Track && position == null) listed[child.mediaId] = list
            children += child
        }
        if (items.size > offset + PAGE_SIZE) {
            val next = "dulcet.page.${offset + PAGE_SIZE}.$effectiveParent"
            pages[next] = BrowsePage(source, offset + PAGE_SIZE, effectiveParent)
            children += itemRow(next, "More…", browsable = true, singleStyle = STYLE_LIST)
        }
        result(children)
    }

    private fun queryFor(id: String): AndroidLibraryQuery? = when (id) {
        ARTISTS -> AndroidLibraryQuery.Artists(); ALBUMS -> AndroidLibraryQuery.AlbumList(AndroidAlbumListType.AlphabeticalByName)
        SONGS -> AndroidLibraryQuery.Songs(); GENRES -> AndroidLibraryQuery.Genres
        ADDED -> AndroidLibraryQuery.AlbumList(AndroidAlbumListType.Newest); RECENT -> AndroidLibraryQuery.AlbumList(AndroidAlbumListType.Recent)
        FAVOURITES -> AndroidLibraryQuery.Starred; DOWNLOADED_ALBUMS -> AndroidLibraryQuery.DownloadedAlbums
        DOWNLOADED_ARTISTS -> AndroidLibraryQuery.DownloadedArtists; DOWNLOADED_PLAYLISTS -> AndroidLibraryQuery.DownloadedPlaylists
        DOWNLOADED_SONGS -> AndroidLibraryQuery.Downloaded
        else -> (issued[id] as? Issued.Item)?.let { e -> when (val i = e.item) {
            is AndroidLibraryItem.Album -> AndroidLibraryQuery.Album(i.rawId, e.downloadedOnly)
            is AndroidLibraryItem.Playlist -> AndroidLibraryQuery.Playlist(i.rawId)
            is AndroidLibraryItem.Artist -> AndroidLibraryQuery.Artist(i.rawId)
            is AndroidLibraryItem.Genre -> AndroidLibraryQuery.SongsByGenre(i.rawId)
            else -> null
        } }
    }

    private suspend fun offlineArtistItems(reader: AndroidLibraryReader, artist: AndroidLibraryItem.Artist): List<AndroidLibraryItem> {
        val tracks = downloadedTracksForArtist(reader, artist)
        val albumIds = tracks.mapNotNullTo(mutableSetOf()) { it.albumRawId }
        if (albumIds.isEmpty()) return tracks
        val albums = runCatching { read(reader, AndroidLibraryQuery.DownloadedAlbums) }.getOrNull()?.items.orEmpty()
            .filterIsInstance<AndroidLibraryItem.Album>().filter { it.rawId in albumIds }
        val listed = albums.mapTo(mutableSetOf()) { it.rawId }
        return albums + tracks.filter { it.albumRawId !in listed }
    }

    private fun headerActions(parentId: String, opened: AndroidLibraryItem?, items: List<AndroidLibraryItem>, dl: Boolean): List<MediaItem> {
        val hasTracks = items.any { it is AndroidLibraryItem.Track && it.canBeQueued() }
        fun act(target: Any, shuffle: Boolean, label: Int): MediaItem {
            val text = context.getString(label); val id = "dulcet.action.$parentId.${if (shuffle) "shuffle" else "play"}"
            issued[id] = Issued.ContainerPlay(target, dl, shuffle, text)
            return itemRow(id, text, browsable = false, singleStyle = STYLE_LIST)
        }
        fun pair(target: Any) = listOf(act(target, false, R.string.car_play), act(target, true, R.string.car_shuffle))
        return when {
            opened is AndroidLibraryItem.Artist && items.isNotEmpty() -> pair(opened)
            opened != null && opened !is AndroidLibraryItem.Track && hasTracks -> pair(opened)
            parentId == FAVOURITES && hasTracks -> pair(FAVOURITES)
            parentId == SONGS && hasTracks -> listOf(act(SHUFFLE_SERVER, true, R.string.car_shuffle))
            parentId == MY_SONGS && hasTracks -> listOf(act(SHUFFLE_MINE, true, R.string.car_shuffle))
            parentId == DOWNLOADED_SONGS && hasTracks -> listOf(act(SHUFFLE_DOWNLOADED, true, R.string.car_shuffle))
            else -> emptyList()
        }
    }

    private suspend fun playlistsInFolder(reader: AndroidLibraryReader, folderId: String?): List<MediaItem> {
        val page = read(reader, AndroidLibraryQuery.Playlists).playlistRows(folder = folderId)
        val folders = page.folders.map { sub ->
            val id = Uri.Builder().scheme("dulcet").authority(accountId).appendPath("playlist-folder").appendPath(sub.id).build().toString()
            issued[id] = Issued.PlaylistFolder(sub.id, sub.name)
            itemRow(id, sub.name, browsable = true,
                subtitle = context.resources.getQuantityString(R.plurals.library_count_playlists, sub.playlistCount, sub.playlistCount.toString()),
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, browsableStyle = STYLE_GRID, playableStyle = STYLE_LIST, singleStyle = STYLE_LIST)
        }
        return folders + page.playlists.map { mediaItem(it, singleStyle = if (folders.isNotEmpty()) STYLE_GRID else null) }
    }

    private suspend fun library(reader: AndroidLibraryReader): List<MediaItem> {
        if (!isOnline(reader)) {
            val offline = context.getString(R.string.library_local_view); val lib = context.getString(R.string.car_library)
            return listOf(DOWNLOADED, SHUFFLE_DOWNLOADED).map { builtInItem(it, offline) } +
                listOf(ARTISTS, ALBUMS, SONGS, GENRES, FAVOURITES).map { builtInItem(it, lib) }
        }
        val both = mine(reader)?.songs?.isNotEmpty() == true
        val kept = listOf(DOWNLOADED, FAVOURITES); val server = listOf(SHUFFLE_SERVER, ARTISTS, ALBUMS, SONGS, GENRES, ADDED)
        return if (both) {
            (listOf(SHUFFLE_MINE, MY_ARTISTS, MY_ALBUMS, MY_SONGS) + kept).map { builtInItem(it, context.getString(R.string.search_my_library)) } +
                server.map { builtInItem(it, context.getString(R.string.search_server_library)) }
        } else (server + kept).map { builtInItem(it) }
    }

    private suspend fun radio(reader: AndroidLibraryReader): List<MediaItem> {
        if (!isNetworkAvailable()) throw CarError(networkError())
        val answer = CompletableDeferred<AndroidRadioPageOutcome>()
        AndroidRadio(reader).page { answer.complete(it) }
        val outcome = try { withTimeout(READ_TIMEOUT_MS) { answer.await() } }
        catch (timeout: TimeoutCancellationException) { noteTransportFailure(reader); throw timeout }
        val sections = outcome.sections ?: run {
            if (outcome.error is DomainError.Transport) noteTransportFailure(reader)
            throw CarError(classifyDomainError(outcome.error))
        }
        return sections.flatMap { section -> section.stations.map { s ->
            val id = Uri.Builder().scheme("dulcet").authority(accountId).appendPath("station").appendPath(s.source).appendPath(s.id).build().toString()
            stations[id] = s
            itemRow(id, s.title, browsable = false, subtitle = s.queueTitle.takeIf { it != s.title },
                artworkUri = SystemArtworkProvider.stationUri(context, accountId, s), group = section.title,
                mediaType = MediaMetadata.MEDIA_TYPE_RADIO_STATION, singleStyle = STYLE_GRID)
        } }
    }

    private suspend fun mine(reader: AndroidLibraryReader): MyLibraryPublication? {
        val answer = CompletableDeferred<AndroidMyLibraryPublication?>()
        val library = AndroidMyLibrary(reader)
        val watch = library.observe(AndroidMyLibrarySort.UnfilteredByName) {
            when {
                it.availability == AndroidMyLibraryAvailability.Unavailable -> answer.complete(null)
                it.songs.isNotEmpty() || it.syncState == AndroidMyLibrarySyncState.Current ||
                    it.syncState == AndroidMyLibrarySyncState.Cached -> answer.complete(it)
            }
        }
        if (isOnline(reader)) library.refresh()
        return try { withTimeoutOrNull(if (isOnline(reader)) 5_000 else 500) { answer.await() }?.toShell() } finally { watch.close() }
    }

    override fun onGetItem(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> = libraryFuture(null) {
        if (mediaId in BUILT_IN || mediaId in SHUFFLE_IDS) return@libraryFuture LibraryResult.ofItem(builtInItem(mediaId), null)
        awaitAccount()
        stations[mediaId]?.let { s ->
            return@libraryFuture LibraryResult.ofItem(itemRow(mediaId, s.title, browsable = false,
                artworkUri = SystemArtworkProvider.stationUri(context, accountId, s), mediaType = MediaMetadata.MEDIA_TYPE_RADIO_STATION), null)
        }
        reader() ?: return@libraryFuture errorResult(signInError())
        pages[mediaId]?.let { return@libraryFuture LibraryResult.ofItem(itemRow(mediaId, "More…", browsable = true), null) }
        when (val e = issued[mediaId]) {
            is Issued.Item -> LibraryResult.ofItem(mediaItem(e.item, downloadedOnly = e.downloadedOnly, position = e.position), null)
            is Issued.PlaylistFolder ->
                LibraryResult.ofItem(itemRow(mediaId, e.name, browsable = true, mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS), null)
            is Issued.ContainerPlay -> LibraryResult.ofItem(itemRow(mediaId, e.title, browsable = false), null)
            null -> errorResult(badValueError())
        }
    }

    override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
        searches.remove(controller)
    }

    private suspend fun search(query: String): SearchResult = try {
        awaitAccount()
        val reader = reader() ?: throw CarError(signInError())
        SearchResult(searchItems(reader, query))
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        SearchResult(error = classifyError(error))
    }

    override fun onSearch(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> = libraryFuture(params) {
        val recent = searches.getOrPut(browser) { linkedMapOf() }
        val result = search(query)
        if (this.session === session && searches[browser] === recent) {
            // Legacy browsers ignore this future and fetch the result only after notification.
            recent.remove(query)
            recent[query] = result
            if (recent.size > 8) recent.remove(recent.keys.first())
            session.notifySearchResultChanged(browser, query, result.items.size, params)
        }
        result.error?.let { errorResult<Void>(it, params) } ?: LibraryResult.ofVoid(params)
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String,
        page: Int, pageSize: Int, params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = libraryFuture(params) {
        val result = searches[browser]?.get(query) ?: search(query)
        result.error?.let { return@libraryFuture errorResult(it, params) }
        LibraryResult.ofItemList(result.items.page(page, pageSize), params)
    }

    // Even a rejected selection must consume its companion Play, or it resumes the old queue.
    private var preparing: PlaybackStart? = null
    private var selecting: MediaSession.ControllerInfo? = null

    fun selectingMusic(): Boolean = selecting != null && session?.controllerForCurrentRequest == selecting

    fun playSelection(): Boolean {
        val start = preparing?.takeIf { it.job.isActive && it.generation == AndroidPlaybackController.playbackChoice }
            ?: return selectingMusic()
        PlaybackService.takeOver(start)
        AndroidPlaybackController.playChoice(start.job)
        return true
    }

    override fun onPlayerInteractionFinished(
        session: MediaSession, controllerInfo: MediaSession.ControllerInfo, playerCommands: Player.Commands,
    ) {
        if (selecting == controllerInfo) selecting = null
    }

    override fun onSetMediaItems(
        session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        startIndex: Int, startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        selecting = controller
        // Media3 queues Pause behind the returned future. Resolve independently of it.
        scope.launch {
            val requested = mediaItems.getOrNull(if (startIndex == C.INDEX_UNSET) 0 else startIndex)
            val start = PlaybackStart(context, saved()?.id.orEmpty(),
                requested?.mediaMetadata?.title?.toString().orEmpty(), coroutineContext.job, play = false)
            preparing = start
            fun current() = start.generation == AndroidPlaybackController.playbackChoice &&
                (start.accountId.isEmpty() || saved()?.id == start.accountId)
            try {
                ensureActive()
                if (requested == null) throw CarError(badValueError())
                val player = awaitPlayback() ?: throw CarError(signInError())
                if (this@SystemMediaLibrary.session !== session || !start.bind(player)) return@launch
                val finished = withTimeoutOrNull(OPENING_TIMEOUT_MS) {
                    player.openQueue {
                        val reader = reader() ?: throw CarError(signInError())
                        val action = selection(reader, player, requested)
                        action.takeIf { current() && accountId == start.accountId && player.providerInstanceId == start.accountId }
                    }
                }
                if (current() && (finished == null || player.state.value.error is DomainError.Server.Busy)) {
                    session.sendError(controller, err(SessionError.ERROR_IO, R.string.now_playing_failed))
                    if (finished == null) PlaybackService.failed(start, player)
                }
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (current() && isActive) session.sendError(controller, classifyError(error))
            } finally {
                if (preparing === start) preparing = null
                AndroidPlaybackController.finishChoice(start.job)
                PlaybackService.finish(start)
            }
        }
        return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET))
    }

    private suspend fun selection(reader: AndroidLibraryReader, player: AndroidPlaybackController, requested: MediaItem): CarPlay {
        stations[requested.mediaId]?.let { return playStation(reader, player, it) }
        if (requested.mediaId in SHUFFLE_IDS) return playShuffle(reader, requested.mediaId)
        (issued[requested.mediaId] as? Issued.ContainerPlay)?.let { action ->
            when (val target = action.target) {
                is AndroidLibraryItem -> return play(reader, target, action.downloadedOnly, action.shuffle)
                FAVOURITES -> {
                    val tracks = read(reader, AndroidLibraryQuery.Starred).playableTracks(verifiedAccountId())
                    if (tracks.isEmpty()) throw CarError(nothingPlayableError())
                    return { it.playQueue(tracks, 0, AndroidQueueSource.Library, title(FAVOURITES), shuffle = action.shuffle) }
                }
                is String -> return playShuffle(reader, target)
                else -> throw CarError(badValueError())
            }
        }
        if (requested.mediaId !in issued && requested.requestMetadata.searchQuery != null) {
            return playFromVoiceSearch(reader, player, requested.requestMetadata.searchQuery.orEmpty(), requested.requestMetadata.extras)
        }
        val entry = (issued[requested.mediaId] as? Issued.Item) ?: throw CarError(badValueError())
        entry.position?.let { position ->
            val queue = position.publication.playlistQueue(verifiedAccountId(), position.index)
                ?: throw CarError(if (isOnline(reader)) nothingPlayableError() else networkError())
            return { it.playQueue(queue.tracks, queue.start,
                if (queue.rawId == null) AndroidQueueSource.Library else AndroidQueueSource.Playlist,
                queue.name, queue.rawId) }
        }
        return play(reader, entry.item, entry.downloadedOnly, shuffle = false, mediaId = requested.mediaId)
    }

    private fun resumeCurrent(player: AndroidPlaybackController) {
        // A valid request for the current queue can finish before Media3 sends its Play.
        selecting = null
        if (!player.state.value.playWhenReady) player.play()
    }

    private suspend fun playStation(reader: AndroidLibraryReader, player: AndroidPlaybackController, station: AndroidRadioStation): CarPlay {
        val current = player.state.value
        if (current.hasSession && current.station?.key == station.key) return ::resumeCurrent
        if (!isNetworkAvailable()) throw CarError(networkError())
        val answer = CompletableDeferred<AndroidStationStartOutcome>()
        AndroidRadio(reader).start(station, STATION_SONGS) { answer.complete(it) }
        val outcome = try { withTimeout(READ_TIMEOUT_MS) { answer.await() } }
        catch (timeout: TimeoutCancellationException) { noteTransportFailure(reader); throw timeout }
        val start = outcome.start?.takeIf { it.tracks.isNotEmpty() } ?: run {
            if (outcome.error is DomainError.Transport) noteTransportFailure(reader)
            throw CarError(outcome.error?.let(::classifyDomainError) ?: nothingPlayableError())
        }
        return { it.playStation(start) }
    }

    private suspend fun playShuffle(reader: AndroidLibraryReader, id: String): CarPlay {
        val provider = verifiedAccountId()
        val songs = when (id) {
            SHUFFLE_DOWNLOADED -> read(reader, AndroidLibraryQuery.Downloaded).playableTracks(provider)
            SHUFFLE_MINE -> mine(reader)?.songs.orEmpty().map { it.toLibraryTrack() }.filter { it.canBeQueued() }
                .shuffled().take(SHUFFLED).mapNotNull { it.toTrack(provider) }
            else -> (if (isOnline(reader)) runCatching { read(reader, AndroidLibraryQuery.ShuffleSongs).playableTracks(provider) }.getOrNull() else null)
                ?.takeIf { it.isNotEmpty() } ?: read(reader, AndroidLibraryQuery.Downloaded).playableTracks(provider)
        }
        if (songs.isEmpty()) throw CarError(if (isOnline(reader)) nothingPlayableError() else networkError())
        val name = context.getString(when (id) {
            SHUFFLE_MINE -> R.string.search_my_library; SHUFFLE_DOWNLOADED -> R.string.car_downloaded; else -> R.string.search_server_library
        })
        return { it.playQueue(songs, 0, AndroidQueueSource.Library, name, shuffle = true) }
    }

    private suspend fun play(
        reader: AndroidLibraryReader, item: AndroidLibraryItem,
        downloadedOnly: Boolean, shuffle: Boolean, mediaId: String? = null,
    ): CarPlay {
        val provider = verifiedAccountId()
        when (item) {
            is AndroidLibraryItem.Track -> {
                val around = mediaId?.let(listed::get)?.songs.orEmpty().let { s ->
                    val at = s.indexOfFirst { it.rawId == item.rawId }
                    if (at < 0) emptyList() else s.subList(maxOf(0, at - BEFORE), minOf(s.size, at + AFTER))
                }
                val tracks = around.mapNotNull { it.toTrack(provider) }.ifEmpty { listOfNotNull(item.toTrack(provider)) }
                if (tracks.isEmpty()) throw CarError(if (isOnline(reader)) nothingPlayableError() else networkError())
                val from = mediaId?.let(listed::get)?.source
                val kind = when (from) {
                    is AndroidLibraryItem.Album -> AndroidQueueSource.Album; is AndroidLibraryItem.Playlist -> AndroidQueueSource.Playlist
                    is AndroidLibraryItem.Artist -> AndroidQueueSource.Artist; else -> AndroidQueueSource.Library
                }
                val name = (from?.name() ?: mediaId?.let(listed::get)?.name ?: item.name())
                    .ifBlank { item.name() }.ifBlank { context.getString(com.legitimateapps.dulcet.core.R.string.playback_untitled) }
                return { it.playQueue(tracks, tracks.indexOfFirst { it.rawId == item.rawId }.coerceAtLeast(0),
                    kind, name, from?.rawId?.takeIf { kind != AndroidQueueSource.Library }) }
            }
            is AndroidLibraryItem.Album, is AndroidLibraryItem.Playlist, is AndroidLibraryItem.Genre -> {
                val query = when (item) {
                    is AndroidLibraryItem.Album -> AndroidLibraryQuery.Album(item.rawId, downloadedOnly)
                    is AndroidLibraryItem.Playlist -> AndroidLibraryQuery.Playlist(item.rawId)
                    else -> AndroidLibraryQuery.SongsByGenre(item.rawId)
                }
                val tracks = read(reader, query).playableTracks(provider)
                if (tracks.isEmpty()) throw CarError(nothingPlayableError())
                val kind = when (item) {
                    is AndroidLibraryItem.Album -> AndroidQueueSource.Album; is AndroidLibraryItem.Playlist -> AndroidQueueSource.Playlist
                    else -> AndroidQueueSource.Library
                }
                return { it.playQueue(tracks, 0, kind, item.name(), item.rawId.takeIf { kind != AndroidQueueSource.Library }, shuffle) }
            }
            is AndroidLibraryItem.Artist -> {
                val online = !downloadedOnly && isOnline(reader)
                val tracks = if (online) {
                    val albums = read(reader, AndroidLibraryQuery.Artist(item.rawId)).items
                        .filterIsInstance<AndroidLibraryItem.Album>().take(MAX_ARTIST_ALBUMS)
                    coroutineScope {
                        albums.map { a -> async { runCatching { read(reader, AndroidLibraryQuery.Album(a.rawId)) }.getOrNull() } }.awaitAll()
                    }.filterNotNull().flatMap { it.playableTracks(provider) }.take(MAX_ARTIST_TRACKS)
                } else emptyList()
                val queue = tracks.ifEmpty { downloadedTracksForArtist(reader, item).mapNotNull { it.toTrack(provider) } }
                if (queue.isEmpty()) throw CarError(if (online) nothingPlayableError() else networkError())
                return { it.playQueue(queue, 0, AndroidQueueSource.Artist, item.name, item.rawId, shuffle) }
            }
        }
    }

    private suspend fun downloadedTracksForArtist(reader: AndroidLibraryReader, artist: AndroidLibraryItem.Artist): List<AndroidLibraryItem.Track> =
        runCatching {
            read(reader, AndroidLibraryQuery.Downloaded).items.filterIsInstance<AndroidLibraryItem.Track>()
                .filter { it.canBeQueued() && it.downloadedArtistRawId == artist.rawId }
        }.getOrDefault(emptyList())

    private suspend fun playFromVoiceSearch(reader: AndroidLibraryReader, player: AndroidPlaybackController, rawQuery: String, extras: Bundle?): CarPlay {
        val query = rawQuery.trim()
        if (query.isEmpty()) return if (player.state.value.hasSession) ::resumeCurrent else playShuffle(reader, SHUFFLE_SERVER)
        val online = isOnline(reader)
        val focus = extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS)
        if (focus == FOCUS_PLAYLIST) {
            val target = extras.getString(EXTRA_MEDIA_PLAYLIST)?.takeIf(String::isNotBlank) ?: query
            val q = if (online) AndroidLibraryQuery.Playlists else AndroidLibraryQuery.DownloadedPlaylists
            findNamed(reader, target, q)?.let { return play(reader, it, !online, false) }
        }
        if (focus == MediaStore.Audio.Genres.ENTRY_CONTENT_TYPE && online) {
            val target = extras.getString(MediaStore.EXTRA_MEDIA_GENRE)?.takeIf(String::isNotBlank) ?: query
            findNamed(reader, target, AndroidLibraryQuery.Genres)?.let { return play(reader, it, false, false) }
        }

        val artist = extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST)?.takeIf(String::isNotBlank)
        val effectiveQuery = when (focus) {
            MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> artist ?: query
            MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE ->
                listOfNotNull(extras.getString(MediaStore.EXTRA_MEDIA_ALBUM)?.takeIf(String::isNotBlank), artist).joinToString(" ").ifBlank { query }
            MediaStore.Audio.Media.ENTRY_CONTENT_TYPE ->
                listOfNotNull(extras.getString(MediaStore.EXTRA_MEDIA_TITLE)?.takeIf(String::isNotBlank), artist).joinToString(" ").ifBlank { query }
            else -> query
        }
        val pub = runSearch(reader, effectiveQuery)
        val playable = pub.rows.filter { it.playability != AndroidLibraryPlayability.UnavailableOffline }
        val wanted = when (focus) {
            MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> SearchResultType.Artist
            MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> SearchResultType.Album
            MediaStore.Audio.Media.ENTRY_CONTENT_TYPE -> SearchResultType.Track
            else -> null
        }
        val top = pub.topResultIndex?.let(pub.rows::getOrNull)
            ?.takeIf { it.playability != AndroidLibraryPlayability.UnavailableOffline && (wanted == null || it.item.type == wanted) }
        val chosen = top ?: if (pub.holdsAllWords) wanted?.let { w -> playable.firstOrNull { it.item.type == w } } ?: playable.firstOrNull() else null
        if (top == null) {
            val q = if (online) AndroidLibraryQuery.Playlists else AndroidLibraryQuery.DownloadedPlaylists
            findNamed(reader, query, q, exactOnly = chosen != null)?.let { return play(reader, it, !online, false) }
            if (online) findNamed(reader, query, AndroidLibraryQuery.Genres, exactOnly = chosen != null)?.let { return play(reader, it, false, false) }
        }
        val notFound = if (online) R.string.car_error_nothing_found else R.string.car_error_nothing_downloaded
        val item = (chosen ?: throw CarError(err(SessionError.ERROR_BAD_VALUE, notFound, query))).toLibraryItem()
        if (item is AndroidLibraryItem.Track) {
            val track = item.toTrack(verifiedAccountId()) ?: throw CarError(nothingPlayableError())
            return { it.playQueue(listOf(track), 0, AndroidQueueSource.Search, item.name()) }
        } else return play(reader, item, downloadedOnly = !online, shuffle = false)
    }

    private suspend fun findNamed(
        reader: AndroidLibraryReader, query: String, queryType: AndroidLibraryQuery, exactOnly: Boolean = false,
    ): AndroidLibraryItem? {
        val items = runCatching { read(reader, queryType).items }.getOrDefault(emptyList())
        return items.firstOrNull { sameLibraryName(it.name(), query) }
            ?: if (exactOnly) null else items.firstOrNull { foldLibraryName(it.name()).contains(foldLibraryName(query)) }
    }

    private fun verifiedAccountId(): String = accountId?.takeIf { saved()?.id == it } ?: throw CarError(signInError())
    private fun isOnline(reader: AndroidLibraryReader): Boolean = isNetworkAvailable() && reader.isServerReachable

    /** Asks the server for a song that Play wants while no screen of the app is open. */
    internal fun openConnectionForPlayback(player: AndroidPlaybackController): Boolean {
        val account = saved() ?: return false
        if (account.id in SavedAccountConnection.waitingForReconnect.value) return false
        if (SavedAccountConnection.isConnected(account.id)) return true
        waitingPlayer = player
        val active = reader() ?: return false
        if (isNetworkAvailable()) {
            active.reconnect { outcome -> if (!outcome.epochRead) songHeard(outcome.error) }
        }
        return true
    }

    private fun reader(): AndroidLibraryReader? {
        val account = saved() ?: return null
        if (accountId != account.id) {
            issued.clear(); pages.clear(); stations.clear(); listed.clear()
            if (accountId != null) searches.clear()
            stopReconnectLoop(); reconnectWatch?.close(); reconnectWatch = null; watchedReader = null
            lastReachable = null; accountId = account.id
        }
        SystemArtworkProvider.registerAccount(PlaybackEndpointAccount(account.id, account.serverUrl, account.username, account.password, account.allowLocalHttp))
        val reader = AndroidLibraryReader.forAccount(context, AndroidLibraryReaderAccount(account.id, account.serverUrl, account.username, account.password, account.allowLocalHttp), false)
        val firstUse = watchedReader !== reader
        if (firstUse) {
            stopReconnectLoop(); reconnectWatch?.close(); reconnectWatch = null; watchedReader = reader
            reconnectWatch = reader.observeReconnect { conn ->
                if (watchedReader !== reader) return@observeReconnect
                if (conn.epochRead) {
                    val notify = lastReachable != true
                    lastReachable = true; stopReconnectLoop()
                    if (notify) notifyOpenLists()
                } else if (!reader.isServerReachable) {
                    val notify = lastReachable == true
                    lastReachable = false
                    if (notify) notifyOpenLists()
                    ensureReconnectLoop()
                }
                if (!conn.epochRead && songWaits()) songHeard(conn.error)
            }
            SavedAccountConnection.reconnectChosen(reader)
        }
        if (!isOnline(reader)) { lastReachable = false; ensureReconnectLoop() }
        if (isNetworkAvailable() && (firstUse || !reader.isServerReachable)) reader.reconnect()
        return reader
    }

    private suspend fun read(reader: AndroidLibraryReader, query: AndroidLibraryQuery, minimum: Int = 0): AndroidLibraryPublication =
        try {
            withTimeout(READ_TIMEOUT_MS) {
                val answer = CompletableDeferred<AndroidLibraryPublication>()
                var extendedSize: Int? = null
                var window: AndroidLibraryWindow? = null
                window = reader.openWindow(query) { pub ->
                    if (answer.isCompleted) return@openWindow
                    if (pub.freshness !is AndroidLibraryFreshness.Loading && pub.itemsState != AndroidLibraryItemsState.Loading) {
                        val unavailable = pub.freshness as? AndroidLibraryFreshness.Unavailable
                        if (unavailable != null && pub.items.isEmpty()) {
                            if ((unavailable.reason as? AndroidLibraryUnavailableReason.Failed)?.error is DomainError.Transport) noteTransportFailure(reader)
                            answer.completeExceptionally(CarError(classifyUnavailable(unavailable.reason))); return@openWindow
                        }
                        val cachedReason = (pub.freshness as? AndroidLibraryFreshness.Cached)?.reason
                        val offlineOrFailed = cachedReason is AndroidLibraryCachedReason.Offline || cachedReason is AndroidLibraryCachedReason.Failed
                        val canGrow = isOnline(reader) && !offlineOrFailed && !pub.atEnd && pub.coverage in GROWING_COVERAGE
                        if (pub.items.size >= minimum || !canGrow) {
                            if (cachedReason is AndroidLibraryCachedReason.Failed && cachedReason.error is DomainError.Transport) noteTransportFailure(reader)
                            answer.complete(pub)
                        } else if (extendedSize != pub.items.size) {
                            extendedSize = pub.items.size; window?.setViewport(0, maxOf(0, pub.items.size - 1)); window?.loadMore()
                        }
                    }
                }
                try { answer.await() } finally { window.close() }
            }
        } catch (timeout: TimeoutCancellationException) { noteTransportFailure(reader); throw timeout }

    private suspend fun runSearch(reader: AndroidLibraryReader, query: String): AndroidLibrarySearchPublication =
        try {
            withTimeout(SEARCH_TIMEOUT_MS) {
                val answer = CompletableDeferred<AndroidLibrarySearchPublication>()
                val online = isOnline(reader)
                val search = reader.openSearch { pub ->
                    val settled = pub.scope !is AndroidLibrarySearchScope.DeviceWhileServerPending || !pub.serverPending || !online
                    if (pub.query == query && settled) answer.complete(pub)
                }
                try { search.updateQuery(query); answer.await() } finally { search.close() }
            }
        } catch (timeout: TimeoutCancellationException) { noteTransportFailure(reader); throw timeout }

    private suspend fun searchItems(reader: AndroidLibraryReader, query: String): List<MediaItem> {
        val online = isOnline(reader)
        return runSearch(reader, query).rows.filter { online || it.playability != AndroidLibraryPlayability.UnavailableOffline }.map { row ->
            val item = row.toLibraryItem()
            mediaItem(item, downloadedOnly = !online && item !is AndroidLibraryItem.Track)
        }
    }

    private fun AndroidLibrarySearchRow.toLibraryItem(): AndroidLibraryItem = when (item.type) {
        SearchResultType.Track -> AndroidLibraryItem.Track(
            item.id.rawId, item.title, item.albumRawId, item.albumTitle, item.credits.firstOrNull()?.name, null, null, null,
            item.duration?.inWholeMilliseconds, null, item.artworkKey, favourite, rating, null, playability ?: AndroidLibraryPlayability.Streamable, false,
            item.trackGainDb, item.trackPeak,
        )
        SearchResultType.Album -> AndroidLibraryItem.Album(
            item.id.rawId, item.title, item.credits.firstOrNull()?.name, null, null, null,
            item.duration?.inWholeMilliseconds, null, item.artworkKey, favourite, rating, null, false,
        )
        SearchResultType.Artist -> AndroidLibraryItem.Artist(item.id.rawId, item.title, null, item.artworkKey, favourite, rating)
    }

    private fun AndroidLibraryItem.name(): String = when (this) {
        is AndroidLibraryItem.Track -> title?.takeIf(String::isNotBlank) ?: context.getString(com.legitimateapps.dulcet.core.R.string.playback_untitled)
        is AndroidLibraryItem.Album -> title; is AndroidLibraryItem.Artist -> name; is AndroidLibraryItem.Playlist -> name; is AndroidLibraryItem.Genre -> rawId
    }

    private fun mediaItem(
        item: AndroidLibraryItem, downloadedOnly: Boolean = false, albumContext: AndroidLibraryItem.Album? = null,
        group: String? = null, singleStyle: Int? = null, position: PlaylistPosition? = null,
    ): MediaItem {
        val kind = when (item) {
            is AndroidLibraryItem.Track -> "song"; is AndroidLibraryItem.Album -> if (downloadedOnly) "downloaded-album" else "album"
            is AndroidLibraryItem.Artist -> if (downloadedOnly) "downloaded-artist" else "artist"
            is AndroidLibraryItem.Playlist -> "playlist"; is AndroidLibraryItem.Genre -> "genre"
        }
        val uri = Uri.Builder().scheme("dulcet").authority(accountId).appendPath(kind).appendPath(item.rawId)
        if (position != null) uri.appendPath("playlist").appendPath(requireNotNull(position.publication.header).rawId)
            .appendPath(position.index.toString())
        val id = uri.build().toString()
        issued[id] = Issued.Item(item, downloadedOnly, position)
        val artist = when (item) {
            is AndroidLibraryItem.Track -> item.artistName?.takeIf(String::isNotBlank) ?: albumContext?.artistName?.takeIf(String::isNotBlank)
            is AndroidLibraryItem.Album -> item.artistName?.takeIf(String::isNotBlank)
            else -> null
        }
        val album = (item as? AndroidLibraryItem.Track)
            ?.let { it.albumTitle?.takeIf(String::isNotBlank) ?: albumContext?.title?.takeIf(String::isNotBlank) }
        val subtitle = when (item) {
            is AndroidLibraryItem.Track -> when {
                albumContext != null -> artist; !artist.isNullOrBlank() && !album.isNullOrBlank() -> "$artist · $album"; else -> artist ?: album
            }
            is AndroidLibraryItem.Album -> artist
            is AndroidLibraryItem.Artist -> item.albumCount?.takeIf { it > 0 }
                ?.let { context.resources.getQuantityString(R.plurals.library_count_albums, it, it.toString()) }
            is AndroidLibraryItem.Playlist -> playlistSubtitle(item)
            is AndroidLibraryItem.Genre -> null
        }
        val coverKey = when (item) {
            is AndroidLibraryItem.Track -> item.artworkKey?.takeIf(String::isNotBlank) ?: albumContext?.artworkKey
            is AndroidLibraryItem.Album -> item.artworkKey; is AndroidLibraryItem.Artist -> item.artworkKey
            is AndroidLibraryItem.Playlist -> item.artworkKey; is AndroidLibraryItem.Genre -> null
        }
        val browsable = item !is AndroidLibraryItem.Track
        val mediaType = when (item) {
            is AndroidLibraryItem.Track -> MediaMetadata.MEDIA_TYPE_MUSIC; is AndroidLibraryItem.Album -> MediaMetadata.MEDIA_TYPE_ALBUM
            is AndroidLibraryItem.Artist -> MediaMetadata.MEDIA_TYPE_ARTIST; is AndroidLibraryItem.Playlist -> MediaMetadata.MEDIA_TYPE_PLAYLIST
            is AndroidLibraryItem.Genre -> MediaMetadata.MEDIA_TYPE_GENRE
        }
        return itemRow(id, item.name(), browsable, playable = item is AndroidLibraryItem.Track && item.canBeQueued(),
            subtitle = subtitle, artist = artist, album = album, durationMs = (item as? AndroidLibraryItem.Track)?.durationMilliseconds,
            artworkUri = SystemArtworkProvider.coverUri(context, accountId, coverKey), group = group, mediaType = mediaType,
            browsableStyle = if (browsable) (if (item is AndroidLibraryItem.Artist) STYLE_GRID else STYLE_LIST) else null,
            playableStyle = if (browsable) STYLE_LIST else null, singleStyle = singleStyle)
    }

    private fun builtInItem(id: String, group: String? = null): MediaItem = itemRow(
        id, title(id), browsable = id !in SHUFFLE_IDS, group = group,
        browsableStyle = if (id in SHUFFLE_IDS) null else browsableStyleFor(id),
        playableStyle = if (id in SHUFFLE_IDS) null else if (id == RADIO) STYLE_GRID else STYLE_LIST,
        mediaType = mediaTypeFor(id),
    )

    private fun itemRow(
        id: String, title: String, browsable: Boolean, playable: Boolean = !browsable, subtitle: String? = null,
        artist: String? = null, album: String? = null, durationMs: Long? = null, artworkUri: Uri? = null, group: String? = null,
        mediaType: Int = if (browsable) MediaMetadata.MEDIA_TYPE_FOLDER_MIXED else MediaMetadata.MEDIA_TYPE_MUSIC,
        browsableStyle: Int? = null, playableStyle: Int? = null, singleStyle: Int? = null,
    ): MediaItem {
        val extras = Bundle().apply {
            group?.let { putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) }
            browsableStyle?.let { putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, it) }
            playableStyle?.let { putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, it) }
            singleStyle?.let { putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, it) }
        }
        val meta = MediaMetadata.Builder().setTitle(title).setIsBrowsable(browsable).setIsPlayable(playable).setMediaType(mediaType)
        subtitle?.let(meta::setSubtitle); album?.let(meta::setAlbumTitle)
        durationMs?.let(meta::setDurationMs); artworkUri?.let(meta::setArtworkUri)
        artist?.let { meta.setArtist(it); if (mediaType == MediaMetadata.MEDIA_TYPE_ALBUM) meta.setAlbumArtist(it) }
        if (!extras.isEmpty) meta.setExtras(extras)
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(meta.build()).build()
    }

    private fun title(id: String): String = when (id) {
        ROOT -> "Dulcet"; LIBRARY -> context.getString(R.string.car_library); RADIO -> context.getString(R.string.car_radio)
        PLAYLISTS, DOWNLOADED_PLAYLISTS -> context.getString(R.string.car_playlists); RECENT -> context.getString(R.string.library_home_recent)
        ADDED -> context.getString(R.string.library_home_newest); FAVOURITES -> context.getString(R.string.library_home_favourites)
        DOWNLOADED -> context.getString(R.string.car_downloaded); GENRES -> context.getString(R.string.library_genres)
        ARTISTS, MY_ARTISTS, DOWNLOADED_ARTISTS -> context.getString(R.string.car_artists)
        ALBUMS, MY_ALBUMS, DOWNLOADED_ALBUMS -> context.getString(R.string.car_albums)
        SONGS, MY_SONGS, DOWNLOADED_SONGS -> context.getString(R.string.search_group_songs)
        else -> context.getString(R.string.car_shuffle)
    }

    private fun playlistSubtitle(p: AndroidLibraryItem.Playlist): String? = buildList {
        if (!p.own) (p.ownerName ?: p.owner)?.takeIf(String::isNotBlank)?.let(::add)
        p.songCount?.takeIf { it > 0 }?.let { add(context.resources.getQuantityString(R.plurals.library_count_tracks, it, it.toString())) }
    }.joinToString(" · ").ifBlank { null }

    private fun favouriteGroup(item: AndroidLibraryItem): String = context.getString(when (item) {
        is AndroidLibraryItem.Track -> R.string.library_favourites_songs; is AndroidLibraryItem.Album -> R.string.library_favourites_albums
        is AndroidLibraryItem.Artist -> R.string.library_favourites_artists; else -> R.string.library_home_favourites
    })

    private fun browsableStyleFor(id: String): Int = when (id) {
        RECENT, ADDED, ALBUMS, MY_ALBUMS, DOWNLOADED_ALBUMS,
        ARTISTS, MY_ARTISTS, DOWNLOADED_ARTISTS, PLAYLISTS, DOWNLOADED_PLAYLISTS -> STYLE_GRID
        else -> STYLE_LIST
    }

    private fun mediaTypeFor(id: String): Int = when (id) {
        RECENT, ADDED, ALBUMS, MY_ALBUMS, DOWNLOADED_ALBUMS -> MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS
        ARTISTS, MY_ARTISTS, DOWNLOADED_ARTISTS -> MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS
        PLAYLISTS, DOWNLOADED_PLAYLISTS -> MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS
        RADIO -> MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS; GENRES -> MediaMetadata.MEDIA_TYPE_FOLDER_GENRES
        in SHUFFLE_IDS -> MediaMetadata.MEDIA_TYPE_MUSIC; else -> MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
    }

    internal fun AndroidLibraryItem.Track.toTrack(provider: String): AndroidTrack? = if (!canBeQueued()) null else libraryTrack(provider)
    private fun MyLibrarySong.toLibraryTrack(): AndroidLibraryItem.Track = libraryTrack()

    private fun err(code: Int, res: Int, vararg args: Any) = SessionError(code, context.getString(res, *args))
    private fun signInError() = err(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, R.string.car_error_sign_in)
    private fun networkError() =
        err(SessionError.ERROR_IO, if (!isNetworkAvailable()) R.string.car_error_no_network else R.string.car_error_server_unreachable)
    private fun badValueError() = err(SessionError.ERROR_BAD_VALUE, R.string.car_error_unavailable)
    private fun nothingPlayableError() = err(SessionError.ERROR_BAD_VALUE, R.string.car_error_nothing_playable)

    private fun classifyUnavailable(r: AndroidLibraryUnavailableReason): SessionError = when (r) {
        AndroidLibraryUnavailableReason.NotCachedOffline -> networkError()
        AndroidLibraryUnavailableReason.Gone -> badValueError()
        is AndroidLibraryUnavailableReason.Failed -> classifyDomainError(r.error)
        else -> err(SessionError.ERROR_UNKNOWN, R.string.car_error_unavailable)
    }

    private fun classifyDomainError(e: DomainError?): SessionError = when (e) {
        is DomainError.Auth, DomainError.Protocol.ServerIdentityChanged -> signInError()
        DomainError.Transport.Unreachable, DomainError.Transport.Timeout, is DomainError.Security, is DomainError.Server -> networkError()
        else -> if (!isNetworkAvailable()) networkError() else err(SessionError.ERROR_UNKNOWN, R.string.car_error_unavailable)
    }

    private fun classifyError(e: Throwable): SessionError = when (e) {
        is CarError -> e.error; is CredentialStoreException -> signInError(); else -> networkError()
    }

    private fun <V : Any> errorResult(error: SessionError, params: MediaLibraryService.LibraryParams? = null): LibraryResult<V> =
        if (params != null) LibraryResult.ofError<V>(error, params) else LibraryResult.ofError<V>(error)

    private fun <T : Any> libraryFuture(
        params: MediaLibraryService.LibraryParams?, block: suspend () -> LibraryResult<T>,
    ): ListenableFuture<LibraryResult<T>> {
        val future = SettableFuture.create<LibraryResult<T>>()
        val job = scope.launch {
            try {
                future.set(block())
            }
            catch (timeout: TimeoutCancellationException) { future.set(errorResult(classifyError(timeout), params)) }
            catch (cancelled: CancellationException) { future.cancel(false); throw cancelled }
            catch (error: Exception) { future.set(errorResult(classifyError(error), params)) }
        }
        future.addListener({ if (future.isCancelled) job.cancel() }, java.util.concurrent.Executor { it.run() })
        return future
    }

    companion object {
        const val ROOT = "dulcet.root"; const val LIBRARY = "dulcet.library"; const val RADIO = "dulcet.radio"
        const val MY_ARTISTS = "dulcet.mine.artists"; const val MY_ALBUMS = "dulcet.mine.albums"; const val MY_SONGS = "dulcet.mine.songs"
        const val SHUFFLE_MINE = "dulcet.mine.shuffle"; const val SHUFFLE_SERVER = "dulcet.shuffle"
        const val SHUFFLE_DOWNLOADED = "dulcet.downloaded.shuffle"
        const val ARTISTS = "dulcet.artists"; const val ALBUMS = "dulcet.albums"; const val SONGS = "dulcet.songs"
        const val GENRES = "dulcet.genres"; const val ADDED = "dulcet.added"; const val PLAYLISTS = "dulcet.playlists"
        const val RECENT = "dulcet.recent"; const val FAVOURITES = "dulcet.favourites"; const val DOWNLOADED = "dulcet.downloaded"
        const val DOWNLOADED_ALBUMS = "dulcet.downloaded.albums"; const val DOWNLOADED_ARTISTS = "dulcet.downloaded.artists"
        const val DOWNLOADED_PLAYLISTS = "dulcet.downloaded.playlists"; const val DOWNLOADED_SONGS = "dulcet.downloaded.songs"

        private val SHUFFLE_IDS = setOf(SHUFFLE_MINE, SHUFFLE_SERVER, SHUFFLE_DOWNLOADED)
        private val DOWNLOADED_BUCKETS = setOf(DOWNLOADED_ALBUMS, DOWNLOADED_ARTISTS, DOWNLOADED_PLAYLISTS, DOWNLOADED_SONGS)
        private val BUILT_IN = setOf(ROOT, LIBRARY, RADIO, MY_ARTISTS, MY_ALBUMS, MY_SONGS, ARTISTS, ALBUMS,
            SONGS, GENRES, ADDED, PLAYLISTS, RECENT, FAVOURITES, DOWNLOADED) + DOWNLOADED_BUCKETS
        private val GROWING_COVERAGE = setOf(AndroidLibraryCoverage.Open, AndroidLibraryCoverage.UnverifiedScanning, AndroidLibraryCoverage.UnverifiedNoEpoch)

        private const val STATION_SONGS = 25; private const val SHUFFLED = 500; private const val PAGE_SIZE = 100
        private const val BEFORE = 50; private const val AFTER = 450; private const val MAX_ARTIST_ALBUMS = 50; private const val MAX_ARTIST_TRACKS = 500
        private const val MAX_OPEN_PARENTS = 16; private const val READ_TIMEOUT_MS = 10_000L
        private const val SEARCH_TIMEOUT_MS = 10_000L; private const val RECONNECT_RETRY_MS = 30_000L
        private const val SONG_RETRY_MS = 3_000L
        private const val STYLE_LIST = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
        private const val STYLE_GRID = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM
        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val EXTRA_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val EXTRA_MEDIA_PLAYLIST = "android.intent.extra.playlist"
        private const val FOCUS_PLAYLIST = "vnd.android.cursor.item/playlist"
    }
}
