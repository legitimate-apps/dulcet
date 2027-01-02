package com.legitimateapps.dulcet.tv

import androidx.compose.ui.semantics.disabled
import com.legitimateapps.dulcet.refusesSignIn
import com.legitimateapps.dulcet.join.listsDevices
import com.legitimateapps.dulcet.join.joinWorks
import androidx.compose.runtime.produceState
import com.legitimateapps.dulcet.ui.LocalPlayingPage
import com.legitimateapps.dulcet.ui.playingPage
import com.legitimateapps.dulcet.ui.rememberRailState
import com.legitimateapps.dulcet.core.AndroidPlayingSource
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.displayReleaseYear
import com.legitimateapps.dulcet.library.trackDisplayTitle
import com.legitimateapps.dulcet.library.playPlaylist
import com.legitimateapps.dulcet.library.queuePlaylistTrack
import com.legitimateapps.dulcet.library.playlistEditLine
import com.legitimateapps.dulcet.library.playlistOwnerLine
import com.legitimateapps.dulcet.library.playlistPendingLine
import android.content.Context
import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import com.legitimateapps.dulcet.core.AndroidAlbumListType
import com.legitimateapps.dulcet.core.AndroidLibraryCoverage
import com.legitimateapps.dulcet.library.AlbumSort
import com.legitimateapps.dulcet.library.rememberAlbumSort
import com.legitimateapps.dulcet.library.orderLine
import com.legitimateapps.dulcet.library.isOffline
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import com.legitimateapps.dulcet.downloads.LocalCanDownload
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.lerp
import com.legitimateapps.dulcet.core.DomainError
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.StandardCardContainer
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Button
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.ListItem
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.OutlinedIconButton
import androidx.tv.material3.Surface
import androidx.tv.material3.Switch
import androidx.tv.material3.Tab
import androidx.tv.material3.TabRow
import androidx.tv.material3.TabDefaults
import androidx.tv.material3.TabRowDefaults
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.core.AndroidDownloadStatus
import com.legitimateapps.dulcet.downloads.AccountDownloadRequests
import com.legitimateapps.dulcet.downloads.AlbumDownloads
import com.legitimateapps.dulcet.downloads.AndroidDownloads
import com.legitimateapps.dulcet.downloads.DownloadRequests
import com.legitimateapps.dulcet.downloads.DownloadSettings
import com.legitimateapps.dulcet.downloads.albumDownloadLine
import com.legitimateapps.dulcet.downloads.downloadItem
import com.legitimateapps.dulcet.downloads.downloadLine
import com.legitimateapps.dulcet.downloads.label
import com.legitimateapps.dulcet.downloads.playlistDownloadLine
import com.legitimateapps.dulcet.downloads.rememberDownloadStatuses
import com.legitimateapps.dulcet.downloads.rememberLacksDownloadSpace
import com.legitimateapps.dulcet.core.AndroidRadioStation
import com.legitimateapps.dulcet.library.toTrack
import com.legitimateapps.dulcet.downloads.rememberPlaylistDownload
import com.legitimateapps.dulcet.core.AndroidLibraryEntity
import com.legitimateapps.dulcet.core.AndroidPlaylistEditRecord
import com.legitimateapps.dulcet.core.AndroidLibraryEntityKind
import com.legitimateapps.dulcet.core.AndroidLibraryCachedReason
import com.legitimateapps.dulcet.core.AndroidLibraryFreshness
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryItemsState
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.core.AndroidLibraryPublication
import com.legitimateapps.dulcet.core.AndroidLibraryUnavailableReason
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.core.SearchResultType
import com.legitimateapps.dulcet.library.ArtistPlayResult
import com.legitimateapps.dulcet.library.LibraryHomeRowSurface
import com.legitimateapps.dulcet.library.LibraryLifecycle
import com.legitimateapps.dulcet.library.LibraryObservation
import com.legitimateapps.dulcet.library.LibraryConnectionState
import com.legitimateapps.dulcet.library.isReading
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.library.LibrarySubject
import com.legitimateapps.dulcet.library.LibrarySurface
import com.legitimateapps.dulcet.library.MyLibraryAvailability
import com.legitimateapps.dulcet.library.MyLibrarySession
import com.legitimateapps.dulcet.library.connectionLine
import com.legitimateapps.dulcet.library.coverageLine
import com.legitimateapps.dulcet.library.growsAtEnd
import com.legitimateapps.dulcet.library.discardedChangesLine
import com.legitimateapps.dulcet.library.displayTitle
import com.legitimateapps.dulcet.library.isFavourite
import com.legitimateapps.dulcet.library.freshnessLine
import com.legitimateapps.dulcet.library.hostInForeground
import com.legitimateapps.dulcet.library.libraryResources
import com.legitimateapps.dulcet.library.rememberStatedConnection
import com.legitimateapps.dulcet.library.artistAlbumCount
import com.legitimateapps.dulcet.library.savedAccountLine
import com.legitimateapps.dulcet.library.noEpochLine
import com.legitimateapps.dulcet.library.offersRetry
import com.legitimateapps.dulcet.library.favouriteTarget
import com.legitimateapps.dulcet.library.rememberOutcomeLines
import com.legitimateapps.dulcet.library.playAlbum
import com.legitimateapps.dulcet.library.playArtist
import com.legitimateapps.dulcet.library.playTracks
import com.legitimateapps.dulcet.library.canBeQueued
import com.legitimateapps.dulcet.library.playableTracks
import com.legitimateapps.dulcet.library.queueAlbum
import com.legitimateapps.dulcet.library.queueSearchResult
import com.legitimateapps.dulcet.library.queueTrack
import com.legitimateapps.dulcet.core.AndroidQueueInsertion
import com.legitimateapps.dulcet.ui.DroppedAdditionsNotice
import com.legitimateapps.dulcet.ui.queueEditRefused
import com.legitimateapps.dulcet.library.rememberHomeRows
import com.legitimateapps.dulcet.library.rememberSurface
import com.legitimateapps.dulcet.library.subtitle
import com.legitimateapps.dulcet.library.titleResource
import com.legitimateapps.dulcet.library.unavailableLine
import com.legitimateapps.dulcet.playback.PlaybackIntents
import com.legitimateapps.dulcet.playback.rememberPlaybackBinding
import com.legitimateapps.dulcet.playback.rememberPlaybackController
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.playback.SoundCheckSettings
import com.legitimateapps.dulcet.playback.StreamingQualitySettings
import com.legitimateapps.dulcet.playback.label
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.rememberArtwork
import kotlinx.coroutines.flow.MutableStateFlow
import com.legitimateapps.dulcet.ui.ArtworkEntity
import com.legitimateapps.dulcet.ui.ArtworkImages
import com.legitimateapps.dulcet.ui.MediaArtwork
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import com.legitimateapps.dulcet.library.PlaylistFolderRows
import com.legitimateapps.dulcet.library.playlistRows

/*
 * The TV app once an account exists (spec §3, Phase 5): the library and search, each a root, with the
 * library's album, artist, albums, artists, genres and genre screens pushed above it. The app opens on the library,
 * as the phone does: a person turning on the TV expects their music, not an empty search field. Library data comes from the
 * account's one LibrarySession (§16.18), whose windows each screen opens while it is composed and
 * closes when it goes, as the phone's do; playing goes through the service's controller with the
 * phone's own queue builders (`LibraryPlay.kt`). Now Playing is its own activity, reachable from the
 * navigation row on every screen while something is playing, and from the playing track's row.
 *
 * Focus: every screen names where the D-pad lands when it opens, and Back returns to the element that
 * opened the screen it leaves (TvFocusMemory), scrolled back into view if a list had moved on.
 */

internal const val ROUTE_LISTEN_NOW = "listenNow"
internal const val ROUTE_SEARCH = "search"
internal const val ROUTE_RADIO = "radio"
internal const val ROUTE_LIBRARY = "library"
internal const val ROUTE_BROWSE = "browse"
internal const val ROUTE_MY_ARTISTS = "mylibrary.artists"
internal const val ROUTE_MY_ALBUMS = "mylibrary.albums"
internal const val ROUTE_MY_SONGS = "mylibrary.songs"
internal const val ROUTE_ALBUMS = "albums"
internal const val ROUTE_ARTISTS = "artists"
internal const val ROUTE_SONGS = "songs"
internal const val ROUTE_DOWNLOADED = "downloaded"
internal const val ROUTE_GENRES = "genres"
internal const val ROUTE_FAVOURITES = "favourites"
internal const val ROUTE_PLAYLISTS = "playlists"
internal const val ROUTE_MOST_PLAYED = "mostPlayed"
internal const val ROUTE_ACCOUNT = "account"
internal const val ROUTE_CONNECTIONS = "account.connections"
internal const val ROUTE_STORAGE = "account.storage"
internal const val ROUTE_ADD_DEVICE = "account.devices.add"
internal const val ROUTE_DEVICES = "account.devices"
internal const val ROUTE_PINNED = "pinned"
internal const val ROUTE_RECENTLY_ADDED = "recentlyAdded"
internal const val ROUTE_RECENTLY_PLAYED = "recentlyPlayed"
private const val ALBUM = "album:"
private const val PLAYLIST = "playlist:"
private const val PLAYLIST_FOLDER = "playlistFolder:"
private const val ARTIST = "artist:"
private const val GENRE = "genre:"

private val routeSaver = listSaver<SnapshotStateList<String>, String>(
    { it.toList() },
    { saved -> mutableStateListOf<String>().also { it.addAll(saved) } },
)

/** How a screen moves: to another route above it, and back to the one below. */
internal class TvNavigator(
    val open: (String) -> Unit,
    val back: () -> Unit,
    /** Puts the route [to] where [from] is, for a playlist made under a local id that now has the server's. */
    val replace: (from: String, to: String) -> Unit = { _, _ -> },
    /** Back from [route] only while it is the one showing: an answer that comes after Back was pressed moves nothing. */
    val leave: (route: String) -> Unit = { back() },
    /** Switches the root, as a tab press does: My Library's empty state points to Browse. */
    val showRoot: (String) -> Unit = {},
) {
    fun openAlbum(rawId: String) = open(ALBUM + rawId)
    fun openArtist(rawId: String) = open(ARTIST + rawId)
}

/**
 * The TV app's navigation and library around [search]. The account's [LibrarySession] lives as long
 * as this entry — on the search screen too — so reachability and the foreground are reported whichever
 * screen is showing, and a search offline says so (§16.15).
 */
@Composable
internal fun TvLibraryEntry(
    account: SearchAccount,
    /** The playback service's controller, null until it binds. */
    playback: AndroidPlaybackController? = rememberPlaybackController(),
    /**
     * The app opened on the saved account, so device content paints before the automatic reconnect in this
     * process (spec §13.1, CONF-10b); the app's entry passes true.
     */
    restoredAccount: Boolean = false,
    /** The account's My Library; the session's own unless a test seats one. */
    myLibrary: MyLibrarySession? = null,
    onSignInAgain: () -> Unit = {},
    fromPlayer: ((TvNavigator) -> Unit)? = null,
    search: @Composable (TvNavigator, AndroidPlaybackController?) -> Unit,
) {
    val context = LocalContext.current
    val foreground = hostInForeground()
    LaunchedEffect(foreground, account.providerInstanceId) {
        if (foreground) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                AndroidDownloads.controller(context)?.verifyStoredFiles()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Throwable) { }
        }
    }
    val accountDownloads = AccountDownloadRequests.rememberFor(account.providerInstanceId)
    com.legitimateapps.dulcet.downloads.DownloadSpaceRecheck(account.providerInstanceId, accountDownloads)
    val session = remember(account) { LibrarySession(context, account, foreground, restoredAccount) }
    // My Library (spec §29.4): with `dulcetLibrary` advertised, Library is the account's own library
    // and the catalog moves to Browse; without it, everything is exactly as it always was.
    val myLibrarySession = myLibrary ?: session.myLibrary
    val myLibraryPublication by myLibrarySession.state.collectAsState()
    val split = myLibraryPublication?.availability == MyLibraryAvailability.Available
    // The split says the server advertises the extension; bring the device's library up to its.
    LaunchedEffect(split) { if (split) myLibrarySession.refresh() }
    val routes = rememberSaveable(saver = routeSaver) { mutableStateListOf(ROUTE_LISTEN_NOW) }
    val memory = remember { TvFocusMemory() }
    val states = rememberSaveableStateHolder()
    val playbackState by key(playback) { remember { playback?.state ?: MutableStateFlow(AndroidPlaybackState()) }
        .collectAsStateWithLifecycle() }
    // The player is its own screen, and this one lets go of playback while that shows. Now Playing stays on
    // the bar until playback answers again: it is where the person left, and the remote stays on it.
    val playing = remember { booleanArrayOf(false) }
    if (playback != null) playing[0] = playbackState.hasSession

    fun back() {
        if (routes.size > 1) {
            val left = routes.removeAt(routes.lastIndex)
            if (left !in routes) { states.removeState(left); memory.forget(left) }
        } else if (routes.single() != ROUTE_LISTEN_NOW) {
            show(routes, states, memory, ROUTE_LISTEN_NOW)
        }
    }
    val navigator = remember(routes) {
        TvNavigator(open = { route -> if (routes.last() != route) routes += route }, back = ::back, replace = { from, to ->
            val index = routes.lastIndexOf(from)
            if (index >= 0) {
                routes[index] = to
                if (from !in routes) { states.removeState(from); memory.forget(from) }
            }
        }, leave = { route -> if (routes.last() == route) back() },
            showRoot = { route -> show(routes, states, memory, route) })
    }
    if (fromPlayer != null) LaunchedEffect(fromPlayer) { fromPlayer(navigator) }
    // Back walks down the routes, then from the search root to the library, the screen the app opens
    // on; from the library it leaves the app.
    BackHandler(enabled = routes.size > 1 || routes.single() != ROUTE_LISTEN_NOW) { navigator.back() }

    val top = routes.last()
    val navigation = remember { TvNavigationFocus() }
    val connected by session.connection.collectAsState()
    val plays = rememberPlaybackBinding(playback)
    // A station is made on the server as it plays: without one there is nothing to start.
    val createStation = { rawId: String, title: String, first: AndroidLibraryItem.Track? ->
        startTvStation(context, session.radio, AndroidRadioStation.ofArtist(rawId, title), plays, first?.toTrack(account.providerInstanceId))
    }.takeIf { connected.isReading }
    // The library screens are lists and grids, not Surfaces: paint the background and set the content
    // colour here, or every uncoloured heading falls back to black on the dark background.
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
        .onPreviewKeyEvent { navigation.keyPressed(); false }) {
        CompositionLocalProvider(LocalCanDownload provides accountDownloads.canDownload,
            AccountDownloadRequests.Local provides accountDownloads,
            LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            TvTopBar(top, routes.first(), playing[0], navigation,
                onListenNow = { show(routes, states, memory, ROUTE_LISTEN_NOW) },
                onSearch = { show(routes, states, memory, ROUTE_SEARCH) },
                onLibrary = { show(routes, states, memory, ROUTE_LIBRARY) },
                onRadio = { show(routes, states, memory, ROUTE_RADIO) },
                onNowPlaying = { context.startActivity(PlaybackIntents.showNowPlaying(context)) },
                onAccount = { if (routes.last() != ROUTE_ACCOUNT) routes += ROUTE_ACCOUNT },
                onBrowse = { show(routes, states, memory, ROUTE_BROWSE) })
            val view = LocalView.current
            navigation.onStrayFocus = { view.post { runCatching { navigation.current.requestFocus() } } }
            // Where the remote rests when its element left: the route's default element, unless the
            // route is waiting to restore one, else the showing root's own tab (as before content).
            navigation.onFocusedElementLeft = {
                view.post {
                    val route = memory.route(routeKey(routes.last(), split))
                    if (!navigation.contentFocused && navigation.focusedTag != navigation.currentTag) {
                        runCatching { (route.fallback.takeIf { route.pending == null } ?: navigation.current).requestFocus() }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                states.SaveableStateProvider(top) {
                    CompositionLocalProvider(
                        tvSteadyBringIntoView(),
                        LocalTvRouteFocus provides memory.route(routeKey(top, split)),
                        // A text field keeps UP for its cursor; the navigation bar is above it.
                        LocalTvNavFocus provides navigation.current,
                        LocalTvNavigation provides navigation,
                        LocalTvSignInAgain provides onSignInAgain,
                        LocalTvCreateStation provides createStation,
                        LocalTvRemoteMusic provides tvRemoteMusic(playbackState, session, account.providerInstanceId, plays),
                        LocalPlayingPage provides playingPage(playbackState, playback),
                    ) {
                        val playingRawId = playbackState.queue.getOrNull(playbackState.currentIndex ?: -1)?.track?.rawId
                        when {
                            top == ROUTE_LISTEN_NOW -> TvListenNow(account, session, playback, navigator)
                            top == ROUTE_RADIO -> TvRadio(account, session, playbackState, playback)
                            top == ROUTE_LIBRARY -> if (split) {
                                TvMyLibraryHome(account, session, myLibrarySession, playback, navigator)
                            } else {
                                TvLibraryHome(account, session, playback, navigator)
                            }
                            top == ROUTE_BROWSE -> TvLibraryHome(account, session, playback, navigator, browse = true)
                            top.startsWith(ALBUM) ->
                                TvAlbumScreen(account, session, playback, playingRawId, top.removePrefix(ALBUM), navigator,
                                    myLibrary = myLibrarySession.takeIf { split })
                            else -> TvLibraryPageFrame(
                                session, account,
                                // Local downloads, search and settings have their own status.
                                showConnection = top != ROUTE_DOWNLOADED && top != ROUTE_SEARCH && !top.startsWith(ROUTE_ACCOUNT),
                                // A saved account's reachability is stated on the roots. Details keep
                                // the space for their own offline content and pending changes.
                                includeSaved = false,
                            ) {
                                when {
                                    top == ROUTE_SEARCH -> CompositionLocalProvider(
                                        LocalTvMyLibrary provides myLibrarySession.takeIf { split }) { search(navigator, playback) }
                                    top == ROUTE_ALBUMS -> TvAlbumsGrid(account, session, navigator, playback)
                                    top == ROUTE_ARTISTS -> TvArtistsGrid(account, session, navigator)
                                    top == ROUTE_SONGS -> TvDeviceSongs(account, session, playback, navigator, false, playingRawId)
                                    top == ROUTE_DOWNLOADED -> TvDeviceSongs(account, session, playback, navigator, true, playingRawId)
                                    top == ROUTE_GENRES -> TvGenresGrid(account, session, navigator)
                                    top == ROUTE_FAVOURITES -> TvFavouritesScreen(account, session, playback, playingRawId, navigator)
                                    top == ROUTE_PLAYLISTS -> TvPlaylistsGrid(account, session, navigator)
                                    top == ROUTE_MOST_PLAYED -> TvMostPlayedGrid(account, session, navigator)
                                    top == ROUTE_PINNED -> TvPinnedGrid(account, session, navigator, playback)
                                    top == ROUTE_RECENTLY_ADDED -> TvRecentAlbumsGrid(account, session, navigator, recent = false)
                                    top == ROUTE_RECENTLY_PLAYED -> TvRecentAlbumsGrid(account, session, navigator, recent = true)
                                    top == ROUTE_MY_ARTISTS -> TvMyArtistsGrid(account, session, myLibrarySession, navigator)
                                    top == ROUTE_MY_ALBUMS -> TvMyAlbumsGrid(account, session, myLibrarySession, navigator)
                                    top == ROUTE_MY_SONGS -> TvMySongsList(account, session, myLibrarySession, playback, playingRawId, navigator)
                                    top == ROUTE_ACCOUNT -> TvAccountScreen(account, navigator, session.streamingServices)
                                    top == ROUTE_CONNECTIONS -> TvConnectionsScreen()
                                    top == ROUTE_STORAGE -> TvStorageScreen()
                                    top == ROUTE_ADD_DEVICE -> TvAddDeviceScreen(leave = navigator.back)
                                    top == ROUTE_DEVICES -> TvDevicesScreen()
                                    top.startsWith(PLAYLIST_FOLDER) ->
                                        TvPlaylistsGrid(account, session, navigator, folder = top.removePrefix(PLAYLIST_FOLDER))
                                    top.startsWith(PLAYLIST) ->
                                        TvPlaylistScreen(account, session, playback, playingRawId, top.removePrefix(PLAYLIST), navigator)
                                    top.startsWith(ARTIST) ->
                                        TvArtistScreen(account, session, playback, top.removePrefix(ARTIST), navigator,
                                            myLibrary = myLibrarySession.takeIf { split })
                                    top.startsWith(GENRE) ->
                                        TvGenreScreen(account, session, playback, playingRawId, top.removePrefix(GENRE), navigator,
                                            myLibrary = myLibrarySession.takeIf { split })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    // On a return to the foreground the screens above are already open when start() reconnects. At
    // launch the TV shows the library, whose home rows open as it composes; each publishes its cache
    // before its own read, as the phone's do.
    DroppedAdditionsNotice(playback, playbackState.droppedAdditions, playbackState.queueConfirmation)
    // A create in doubt is asked over whichever screen is showing, as the tvOS shell asks it.
    TvPlaylistQuestion(session)
    LibraryLifecycle(session)
}

internal val LocalTvSignInAgain = staticCompositionLocalOf<(() -> Unit)?> { null }
/** Starts the station of an artist, by the artist's id and the station's name; a song given with it plays first. */
internal val LocalTvCreateStation = staticCompositionLocalOf<((String, String, AndroidLibraryItem.Track?) -> Unit)?> { null }
private val LocalTvPageConnectionShown = staticCompositionLocalOf { false }

/**
 * Replaces the routes with the root [route], forgetting the screens that were above the old root; a
 * root keeps its own state, as a tab does.
 */
private fun show(routes: SnapshotStateList<String>, states: androidx.compose.runtime.saveable.SaveableStateHolder,
                 memory: TvFocusMemory, route: String) {
    if (routes.size == 1 && routes.single() == route) return
    routes.drop(1).forEach { states.removeState(it); memory.forget(it) }
    routes.clear()
    routes += route
}

/**
 * The navigation bar's focus: the root that is showing, so UP from a screen's top lands on it; and
 * which of the bar's controls holds focus, if any. The bar sits outside every route's focus memory,
 * so a screen's default focus asks here whether the person has moved along the bar ([allowsDefault]).
 */
internal class TvNavigationFocus {
    val listenNow = FocusRequester()
    val radio = FocusRequester()
    val search = FocusRequester()
    val library = FocusRequester()
    val browse = FocusRequester()
    val account = FocusRequester()
    var current: FocusRequester = library

    /** The saved account's Reconnect, under the bar while [reconnectShown] (spec §13.1). */
    val reconnect = FocusRequester()
    var reconnectShown: Boolean = false

    /** The tag of the showing root's tab: the one place on the bar a screen's default may take focus from. */
    var currentTag: String = "library.open"

    /** The tag of the bar control holding focus; null while focus is off the bar. Not state: read once, at a claim. */
    var focusedTag: String? = null
        private set

    fun focusChanged(tag: String, focused: Boolean) {
        if (focused) {
            focusedTag = tag
            if (tag == currentTag) landed = true else if (!landed) onStrayFocus()
        } else if (focusedTag == tag) focusedTag = null
    }

    /**
     * Whether the remote has reached a place anyone chose: the showing root's tab, the screen below,
     * or wherever a key press took it. Until then a bar control gaining focus is the platform's doing:
     * opened with no server, it left the remote on Account at the bar's far end, where nothing on the
     * page said so. A person's own moves are never undone.
     */
    private var landed: Boolean = false

    /** Sends the remote to the showing root's tab; set by the shell, which holds the view to post on. */
    var onStrayFocus: () -> Unit = {}

    /** A key reached the app, so whatever holds focus from here on is the person's choice. */
    fun keyPressed() { landed = true }

    /** Whether focus is inside the showing route's screen (below the bar). */
    var contentFocused: Boolean = false
        set(value) {
            field = value
            if (value) landed = true
        }

    /**
     * The focused element of the showing screen left composition under the remote — a filter emptied
     * the grid, the last pinned item was unpinned, Library became My Library. Set by [tvFocus]; the
     * shell rests the remote again before the platform drops it on whatever control comes first.
     */
    var onFocusedElementLeft: () -> Unit = {}

    /**
     * Whether a screen's default element may take focus now: focus is off the bar, or on the showing
     * root's own tab — where the app put it while the screen had nothing to focus. Never once the
     * person has moved to another tab, Now Playing or Account.
     */
    fun allowsDefault(): Boolean = focusedTag == null || focusedTag == currentTag
}

/** Provided around the routes, so [tvFocus] can ask whether the person has moved along the bar. */
internal val LocalTvNavigation = staticCompositionLocalOf<TvNavigationFocus?> { null }

/**
 * While a screen's default element does not exist yet — the library home before its rows arrive,
 * or with none; a pushed screen before its read — the remote rests on the bar's tab for the showing
 * root, so the first key press moves from a known place, and the default may take focus from there
 * when it arrives ([TvNavigationFocus.allowsDefault]). Without this, focus that fell off a screen
 * that just left lands wherever the platform puts it, often another tab, which reads as a move.
 * Acts only when the route has nothing to restore or claim.
 */
@Composable
internal fun RestOnTheBarUntilContent() {
    val route = LocalTvRouteFocus.current
    val navFocus = LocalTvNavFocus.current
    LaunchedEffect(Unit) {
        if (route == null || route.claimDefault()) runCatching { navFocus?.requestFocus() }
    }
}

/**
 * The 10-foot top bar, on every screen of the signed-in app: the brand, the five roots as a
 * tv-material TabRow — Home, Radio, Library, Browse and Search, the same set and order on every
 * server — and at the far end Now Playing while something plays and the Account action. Sign out
 * is not here; it lives on the Account screen ([ROUTE_ACCOUNT]). Selection (the row's pill
 * indicator and selected content color) never uses the focused style, and on the Account page no
 * tab is selected: one destination at most reads as current.
 */
@Composable
internal fun TvTopBar(
    top: String,
    root: String,
    playing: Boolean,
    focus: TvNavigationFocus,
    onSearch: () -> Unit,
    onLibrary: () -> Unit,
    onNowPlaying: () -> Unit,
    onAccount: () -> Unit,
    onBrowse: () -> Unit = {},
    onListenNow: () -> Unit = {},
    onRadio: () -> Unit = {},
) {
    focus.current = when {
        top.startsWith(ROUTE_ACCOUNT) -> focus.account
        root == ROUTE_LISTEN_NOW -> focus.listenNow
        root == ROUTE_RADIO -> focus.radio
        root == ROUTE_LIBRARY -> focus.library
        root == ROUTE_BROWSE -> focus.browse
        else -> focus.search
    }
    focus.currentTag = when {
        top.startsWith(ROUTE_ACCOUNT) -> "tv.account.open"
        root == ROUTE_LISTEN_NOW -> "listenNow.open"
        root == ROUTE_RADIO -> "radio.open"
        root == ROUTE_LIBRARY -> "library.open"
        root == ROUTE_BROWSE -> "browse.open"
        else -> "search.open"
    }
    // The lit tab is the showing root's; on Account none is, so Library does not stay lit there.
    val selectedTab = when {
        top.startsWith(ROUTE_ACCOUNT) -> -1
        root == ROUTE_LISTEN_NOW -> 0
        root == ROUTE_RADIO -> 1
        root == ROUTE_LIBRARY -> 2
        root == ROUTE_BROWSE -> 3
        else -> 4
    }
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(start = TV_PAGE_GUTTER, top = TV_SAFE_VERTICAL, end = TV_PAGE_GUTTER, bottom = TvSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(DulcetIcons.LibraryMusic, null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
        Text(
            stringResource(R.string.app_name),
            Modifier.padding(start = 12.dp, end = TvSpacing.xl),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
        var focusedTab by remember { mutableStateOf<Int?>(null) }
        val scheme = MaterialTheme.colorScheme
        val (selectedContainer, selectedLabel) = tvSelectedTabColors(scheme.secondaryContainer, scheme.onSecondaryContainer)
        val tabColors = TabDefaults.pillIndicatorTabColors(
            contentColor = MaterialTheme.colorScheme.onSurface,
            inactiveContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            selectedContentColor = selectedLabel,
            focusedContentColor = MaterialTheme.colorScheme.surface,
            focusedSelectedContentColor = MaterialTheme.colorScheme.surface,
        )
        // The showing root's pill stays lit whether or not the row has focus; a focused other tab gets
        // its own, focused, pill. One pill that followed focus left no destination lit whenever the
        // remote rested on another tab (an empty page's fall-back, a person browsing the bar).
        TabRow(selectedTabIndex = selectedTab, indicator = { positions, hasFocus ->
            val focused = focusedTab.takeIf { hasFocus }
            positions.getOrNull(selectedTab)?.let {
                TabRowDefaults.PillIndicator(currentTabPosition = it, doesTabRowHaveFocus = focused == selectedTab,
                    activeColor = scheme.onSurface, inactiveColor = selectedContainer)
            }
            if (focused != null && focused != selectedTab) positions.getOrNull(focused)?.let {
                TabRowDefaults.PillIndicator(currentTabPosition = it, doesTabRowHaveFocus = true,
                    activeColor = scheme.onSurface, inactiveColor = selectedContainer)
            }
        }) {
            Tab(selected = selectedTab == 0, onFocus = { focusedTab = 0 }, colors = tabColors, onClick = onListenNow,
                modifier = Modifier.tvBarTab("listenNow.open", focus.listenNow, focus)) {
                TvTabLabel("Home", selectedTab == 0)
            }
            Tab(selected = selectedTab == 1, onFocus = { focusedTab = 1 }, colors = tabColors, onClick = onRadio,
                modifier = Modifier.tvBarTab("radio.open", focus.radio, focus)) {
                TvTabLabel(stringResource(SharedR.string.car_radio), selectedTab == 1)
            }
            Tab(selected = selectedTab == 2, onFocus = { focusedTab = 2 }, colors = tabColors, onClick = onLibrary,
                modifier = Modifier.tvBarTab("library.open", focus.library, focus)) {
                TvTabLabel(stringResource(R.string.tv_nav_library), selectedTab == 2)
            }
            Tab(selected = selectedTab == 3, onFocus = { focusedTab = 3 }, colors = tabColors, onClick = onBrowse,
                modifier = Modifier.tvBarTab("browse.open", focus.browse, focus)) {
                TvTabLabel(stringResource(SharedR.string.library_browse), selectedTab == 3)
            }
            Tab(selected = selectedTab == 4, onFocus = { focusedTab = 4 }, colors = tabColors, onClick = onSearch,
                modifier = Modifier.tvBarTab("search.open", focus.search, focus)) {
                TvTabLabel(stringResource(R.string.tv_nav_search), selectedTab == 4)
            }
        }
        Spacer(Modifier.weight(1f))
        if (playing) {
            // Plain at rest like the other bar controls: a filled pill here read as the selected destination.
            Button(onClick = onNowPlaying, colors = ButtonDefaults.colors(containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurface), modifier = Modifier
                .focusProperties { if (focus.reconnectShown) down = focus.reconnect }
                .onFocusChanged { focus.focusChanged("tv.nav.nowplaying", it.isFocused) }
                .testTag("tv.nav.nowplaying")) {
                Icon(DulcetIcons.QueueMusic, null, Modifier.size(20.dp))
                Text(stringResource(R.string.tv_nav_now_playing), Modifier.padding(start = 8.dp))
            }
        }
        Spacer(Modifier.width(16.dp))
        IconButton(
            onClick = onAccount,
            colors = IconButtonDefaults.colors(containerColor = if (top.startsWith(ROUTE_ACCOUNT)) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                contentColor = if (top.startsWith(ROUTE_ACCOUNT)) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.tvBarTab("tv.account.open", focus.account, focus)
                .semantics { selected = top.startsWith(ROUTE_ACCOUNT) },
        ) {
            Icon(DulcetIcons.Person, stringResource(SharedR.string.account_signout_account_label))
        }
    }
}

// Lift both secondary tones so the pill reads against surface and the label reads against the pill.
internal fun tvSelectedTabColors(secondaryContainer: Color, onSecondaryContainer: Color): Pair<Color, Color> =
    lerp(secondaryContainer, onSecondaryContainer, 0.23f) to lerp(onSecondaryContainer, Color.White, 0.45f)

@Composable
private fun TvTabLabel(label: String, selected: Boolean) {
    Text(label, Modifier.padding(horizontal = TvSpacing.l, vertical = TvSpacing.m),
        style = MaterialTheme.typography.titleMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
}

/** A top-bar control's tag, focus requester and bookkeeping for [TvNavigationFocus]. */
private fun Modifier.tvBarTab(tag: String, requester: FocusRequester, bar: TvNavigationFocus): Modifier =
    focusProperties { if (bar.reconnectShown) down = bar.reconnect }
        .focusRequester(requester)
        .onFocusChanged { bar.focusChanged(tag, it.isFocused) }
        .testTag(tag)

/**
 * The navigation bar's current tab's focus, for a screen whose topmost control is a text field:
 * a text field consumes UP for its cursor, so the D-pad could otherwise never leave it upward.
 */
internal val LocalTvNavFocus = staticCompositionLocalOf<FocusRequester?> { null }

// ---- Account (spec §14.7): the settings place, reached from the bar's Account action ------------

/**
 * Whose account, on which server, the saved servers, streaming quality and downloads & storage as
 * settings rows, with Sign out last and in error. Pushed above whatever was showing, so the remote's
 * Back returns to it. It opens with focus on the first server row — or the first settings row when
 * there are none — never on Sign out: a destructive action is never where a remote's centre key
 * lands unasked.
 */
@Composable
internal fun TvAccountScreen(account: SearchAccount, navigator: TvNavigator, services: StreamingServicesSession? = null) {
    EnterRoute()
    val server = runCatching { java.net.URI(account.normalizedBaseUrl).host }.getOrNull()
        ?.takeIf { it.isNotBlank() } ?: account.normalizedBaseUrl
    val actions = LocalTvAccountActions.current
    // The page opens on its first server row when there is one, else its first settings row.
    val hasServerRows = actions?.saved == true && (actions.savedServers.isNotEmpty() || actions.addServer != null)
    val canHelp = joinWorks && LocalTvHelping.current != null
    val context = LocalContext.current
    val lists by produceState(false, canHelp) { value = canHelp && listsDevices(context) == true }
    val streaming = services?.state?.collectAsStateWithLifecycle()?.value
    var showServices by remember(services) { mutableStateOf(false) }
    LaunchedEffect(services) { services?.refresh() }
    if (showServices && services != null) TvConnectService(account, services, emptyList()) { showServices = false }
    // With the remote on Sign out the page rests at its foot, where Add server would sit ghosted in the top fade.
    TvSettingsPage("account.surface", footRoom = 20.dp) {
        item {
            TvPageHeader(
                stringResource(SharedR.string.account_signout_account_title),
                subtitle = stringResource(SharedR.string.account_signout_account_body, server, account.username),
                subtitleTag = "account.summary",
                listSpacing = TvSpacing.l,
            )
        }
        // The phone's sections: Servers, Playback, then Downloads & storage as its own page; Sign out
        // last, in a group of its own, the page's only destructive row.
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (hasServerRows) TvSettingsHeader(stringResource(R.string.tv_settings_servers))
                TvSavedServerList(defaultFocus = true)
                TvSettingRow(stringResource(R.string.tv_connections), "account.connections", chevron = true) { navigator.open(ROUTE_CONNECTIONS) }
            }
        }
        if (canHelp) item {
            Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.xs)) {
                TvSettingsHeader(stringResource(SharedR.string.devices_title))
                TvSettingRow(stringResource(SharedR.string.join_add), "account.devices.add", chevron = true) { navigator.open(ROUTE_ADD_DEVICE) }
                // Only where the server gives each device a key of its own.
                if (lists) TvSettingRow(stringResource(SharedR.string.devices_title), "account.devices", chevron = true) { navigator.open(ROUTE_DEVICES) }
            }
        }
        if (streaming?.isOffered == true) item {
            TvSettingRow(stringResource(R.string.tv_services_title), "account.streaming", chevron = true) { showServices = true }
        }
        item { TvStreamingQuality(defaultFocus = !hasServerRows) }
        item {
            TvSettingRow(stringResource(R.string.tv_downloads_storage), "account.storage", chevron = true) { navigator.open(ROUTE_STORAGE) }
        }
        item {
            Column(Modifier.padding(top = 16.dp)) {
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.border))
                Spacer(Modifier.height(16.dp))
                TvSignOutAction()
            }
        }
    }
}

/** The connection editor keeps its own body and opens as an Account child destination. */
@Composable
private fun TvConnectionsScreen() {
    EnterRoute()
    LazyColumn(Modifier.fillMaxSize().testTag("account.connections.surface"),
        contentPadding = tvPagePadding(), verticalArrangement = Arrangement.spacedBy(TvSpacing.l)) {
        item { TvPageHeader(stringResource(R.string.tv_connections), listSpacing = TvSpacing.l) }
        item { TvConnectionSettingsSection() }
    }
}

/**
 * The streaming-quality choice (spec §12.5): one settings row per network class, its value as
 * trailing, opening a radio choice dialog whose selected mark is independent of focus.
 * Saved at once, applied from the next song; nothing playing restarts for it.
 */
@Composable
private fun TvStreamingQuality(defaultFocus: Boolean = false) {
    val context = LocalContext.current
    val settings = remember(context) { StreamingQualitySettings.get(context) }
    val downloadSettings = remember(context) { DownloadSettings.get(context) }
    val soundCheckSettings = remember(context) { SoundCheckSettings.get(context) }
    val preference by settings.preference.collectAsStateWithLifecycle()
    val downloadQuality by downloadSettings.quality.collectAsStateWithLifecycle()
    val soundCheckEnabled by soundCheckSettings.enabled.collectAsStateWithLifecycle()
    var choosing by remember { mutableStateOf<String?>(null) }
    Column(Modifier.testTag("quality.section"), verticalArrangement = Arrangement.spacedBy(TvSpacing.xs)) {
        TvSettingsHeader(stringResource(R.string.tv_settings_playback))
        TvSettingRow(
            stringResource(SharedR.string.streaming_quality_unmetered), "quality.unmetered",
            // The account page's default focus when there is no saved-server row above it.
            default = defaultFocus,
            value = preference.unmetered.label(context),
        ) { choosing = "unmetered" }
        TvSettingRow(
            stringResource(R.string.tv_metered_networks), "quality.metered",
            value = preference.metered.label(context),
        ) { choosing = "metered" }
        if (LocalCanDownload.current) TvSettingRow(
            stringResource(SharedR.string.download_quality_row), "quality.downloads",
            value = downloadQuality.label(context),
        ) { choosing = "downloads" }
        ListItem(
            scale = TvRowScale,
            selected = false,
            onClick = { soundCheckSettings.setEnabled(!soundCheckEnabled) },
            modifier = Modifier.tvFocus("playback.sound_check"),
            supportingContent = {
                Text(
                    stringResource(SharedR.string.playback_sound_check_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tvRowLineColor(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = { Switch(checked = soundCheckEnabled, onCheckedChange = null) },
            headlineContent = { Text(stringResource(SharedR.string.playback_sound_check), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        )
    }
    val which = if (choosing == "downloads" && !LocalCanDownload.current) null else choosing
    if (which == "downloads") {
        TvChoiceDialog(
            tag = "quality.downloads", surfaceTag = "quality.downloads.menu",
            title = stringResource(SharedR.string.download_quality_row),
            choices = DownloadSettings.qualityChoices,
            choiceTag = { it.wireName },
            choiceLabel = { it.label(context) },
            selected = downloadQuality,
            onChoose = { quality ->
                downloadSettings.setQuality(quality)
                choosing = null
            },
            onDismiss = { choosing = null },
        )
    } else if (which != null) {
        val unmetered = which == "unmetered"
        TvChoiceDialog(
            tag = "quality.$which", surfaceTag = "quality.$which.menu",
            title = stringResource(
                if (unmetered) SharedR.string.streaming_quality_unmetered else R.string.tv_metered_networks),
            choices = StreamingQualitySettings.choices,
            choiceTag = { it.wireName },
            choiceLabel = { it.label(context) },
            selected = if (unmetered) preference.unmetered else preference.metered,
            onChoose = { quality ->
                settings.set(if (unmetered) preference.copy(unmetered = quality) else preference.copy(metered = quality))
                choosing = null
            },
            onDismiss = { choosing = null },
        )
    }
}

// ---- Focus memory ---------------------------------------------------------------------------------------

/** For each route, the element last focused on it, so Back lands where the person left. */
internal class TvFocusMemory {
    private val routes = mutableMapOf<String, TvRouteFocus>()
    fun route(route: String): TvRouteFocus = routes.getOrPut(route) { TvRouteFocus() }
    fun forget(route: String) { routes.remove(route) }
}

/**
 * One route's focus. [pending] is the element to focus when the route is shown again: the one last
 * focused on it. A screen's [claimDefault] element takes focus only when nothing is pending.
 */
internal class TvRouteFocus {
    // A lazy column drops the saved state of offscreen rows when the whole page leaves.
    val shelves = mutableMapOf<String, Pair<Int, Int>>()
    var last: String? = null
        private set
    var pending: String? = null
        private set
    private var entered = false

    /** Called as the route's screen enters composition: what was last focused is to be focused again. */
    fun enter() { pending = last; entered = true }
    fun focused(tag: String) { last = tag; if (pending == tag) pending = null }
    fun restored() { pending = null }
    fun claimDefault(): Boolean = entered && pending == null && last == null

    /** The screen's default element while it is composed: where the remote rests if its element leaves. */
    var fallback: FocusRequester? = null

    /** Where Down from the bar lands, on a screen that leaves the remote on its tab; null goes to what lies nearest. */
    var entry: FocusRequester? = null
}

/**
 * The focus memory a route uses. Library is two screens with no tag in common: the catalog home, and
 * My Library once the server advertises it. Each keeps its own memory, so the split arriving while
 * Library shows (a cold launch's handshake) does not leave the new screen waiting to restore an
 * element only the old one had.
 */
internal fun routeKey(route: String, split: Boolean): String =
    if (route == ROUTE_LIBRARY && split) "$ROUTE_LIBRARY/mine" else route

internal val LocalTvRouteFocus = staticCompositionLocalOf<TvRouteFocus?> { null }

/** Marks the route's screen as entered, so its memory applies to this composition. */
@Composable
internal fun EnterRoute() {
    val route = LocalTvRouteFocus.current ?: return
    remember(route) { route.also(TvRouteFocus::enter) }
    RestOnTheBarUntilContent()
}

/**
 * Tags an element and remembers it as the route's focus when focused; focuses it again when the route
 * comes back ([TvRouteFocus.pending]), or when it is the screen's [default] and nothing else is to be.
 */
@Composable
internal fun Modifier.tvFocus(tag: String, default: Boolean = false, withRoute: Boolean = false, entry: Boolean = false): Modifier {
    val route = LocalTvRouteFocus.current
    val bar = LocalTvNavigation.current
    val requester = remember { FocusRequester() }
    if (route != null) {
        val restore = route.pending == tag
        // Decided once, when the element first composes: a default that arrives late — the home's
        // first card after a cold read — takes focus only if the person has not moved along the bar
        // meanwhile, and a later recomposition never turns a declined claim into a jump.
        // A [withRoute] default composes in the same frame as its route, so it cannot arrive late:
        // it claims wherever focus fell as the route opened, a content action that opened another
        // root included.
        val claim = remember(tag, default) { default && route.claimDefault() && (withRoute || bar?.allowsDefault() != false) }
        if (restore || claim) LaunchedEffect(tag) {
            if (runCatching { requester.requestFocus() }.getOrDefault(false)) route.restored()
        }
    }
    if (route != null) DisposableEffect(route, entry) {
        if (entry) route.entry = requester
        onDispose { if (route.entry === requester) route.entry = null }
    }
    val holding = remember { booleanArrayOf(false, false) }
    DisposableEffect(route, tag) {
        if (default && route != null) route.fallback = requester
        onDispose {
            if (route != null && route.fallback === requester) route.fallback = null
            if (holding[0]) bar?.run { onFocusedElementLeft() }
        }
    }
    val view = LocalView.current
    return this.focusRequester(requester)
        .onFocusChanged {
            holding[1] = it.isFocused || it.hasFocus
            if (holding[1]) {
                holding[0] = true
                route?.focused(tag)
            } else if (holding[0]) {
                // A removed node reports losing focus before its effects are disposed, in the same frame:
                // it still counts as holding until that frame is over, or leaving is never noticed.
                view.post { holding[0] = holding[1] }
            }
        }
        .testTag(tag)
}

/** The position in a list whose tags start with [prefix] that the route is to return to, if any. */
@Composable
private fun pendingPosition(prefix: String): Int? =
    LocalTvRouteFocus.current?.pending?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toIntOrNull()

@Composable
internal fun rememberTvShelf(prefix: String, first: String?, count: Int): LazyListState {
    val route = LocalTvRouteFocus.current
    val saved = route?.shelves?.get(prefix)
    val state = rememberRailState(first, rememberLazyListState(saved?.first ?: 0, saved?.second ?: 0))
    DisposableEffect(route, prefix, state) {
        onDispose {
            if (state.layoutInfo.totalItemsCount > 0) {
                route?.shelves?.set(prefix, state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset)
            }
        }
    }
    state.restoreItem(pendingPosition(prefix)?.takeIf { it < count })
    return state
}

@Composable
internal fun LazyListState.restoreItem(index: Int?) {
    if (index != null) LaunchedEffect(this, index) {
        androidx.compose.runtime.withFrameNanos { }
        if (layoutInfo.visibleItemsInfo.none { it.index == index }) scrollToItem(index)
    }
}

@Composable
internal fun rememberTvGrid(prefix: String, size: Int, header: Int = 1): LazyGridState {
    val grid = rememberLazyGridState()
    val returning = pendingPosition(prefix)?.takeIf { it < size }?.plus(header)
    if (returning != null) LaunchedEffect(returning) {
        androidx.compose.runtime.withFrameNanos { }
        if (grid.layoutInfo.visibleItemsInfo.none { it.index == returning }) grid.scrollToItem(returning)
    }
    return grid
}

// ---- Home -----------------------------------------------------------------------------------------------

@Composable
internal fun TvLibraryHome(account: SearchAccount, session: LibrarySession, playback: AndroidPlaybackController?,
                          navigator: TvNavigator, browse: Boolean = false) {
    EnterRoute()
    // One initial focus: the left pane's first section, always composed, so it never depends on which
    // shelf arrives first. The shelves claim nothing; RIGHT from the pane reaches them.
    // Browse shows every album shelf; Library, what is new and what was last played, so its pane is
    // never blank while the library has music.
    // Library opens only those two: opening a row reads it, and a row it never draws is a server read per entry.
    val rows = rememberHomeRows(session, if (browse) LibrarySession.HOME_ROWS else TV_LIBRARY_ROOT_ROWS)
        .filter { it.row is com.legitimateapps.dulcet.core.AndroidLibraryHomeRow.Albums }
    val depth by session.depth.collectAsState()
    val destinations = tvRootDestinations(browse, personal = false, pins = (depth?.pinCount ?: 0) > 0)
    val observation by session.observation.collectAsState()
    val shelves = rows.map { it.surface.state.collectAsState().value }
    val failed = shelves.indexOfFirst { it?.tvReadFailed() == true }
    val tile = tvShelfTile(session, account, readFailed = failed >= 0)
    val list = rememberLazyListState()
    val pinned = !browse && (depth?.pinCount ?: 0) > 0
    val firstShelf = shelves.indexOfFirst { it?.items?.isNotEmpty() == true }
    val shelfFocus = remember { FocusRequester() }
    val pending = LocalTvRouteFocus.current?.pending
    val returning = rows.indices.firstOrNull { pending?.startsWith("library.home.$it.") == true }
    list.restoreItem(if (pinned && pending?.startsWith("library.pinned.item.") == true) 0 else returning?.plus(if (pinned) 1 else 0))
    TvLibraryPageFrame(
        session, account, accountNotices = true,
        failedRead = if (failed >= 0) "library.home.$failed" to checkNotNull(shelves[failed]) else null,
    ) {
        TvRootTwoPane(
            title = stringResource(if (browse) SharedR.string.library_browse else R.string.tv_nav_library),
            modifier = Modifier.testTag("library.surface").semantics { this[LibraryObservation] = observation },
            titleTag = "library.root.title",
            railModifier = Modifier.testTag("library.nav"),
            contentModifier = Modifier.testTag("library.shelves"),
            contentState = list,
            rail = {
                itemsIndexed(destinations) { index, destination ->
                    TvHomeEntry(stringResource(destination.label), "library.view.${destination.key}", destination.icon,
                        default = index == 0,
                        modifier = Modifier.focusProperties {
                            // The aligned heading puts See all next to the first rail entry. Right
                            // still enters the music; Up from a card reaches the shelf action.
                            if (index == 0 && !pinned && list.layoutInfo.visibleItemsInfo.any { it.index == firstShelf }) {
                                right = shelfFocus
                            }
                        }) { navigator.open(destination.route) }
                }
            },
            content = {
                if (pinned) item { TvLibraryPins(account, session, playback, navigator) }
                itemsIndexed(rows) { index, row ->
                    TvHomeRow(account, index, row, session, playback, navigator, tile,
                        entryFocus = shelfFocus.takeIf { index == firstShelf })
                }
            },
        )
    }
}

/** The notice above the page owns the recovery action. */
@Composable
internal fun TvNothingSaved(tag: String) {
    TvEmptyState(
        stringResource(R.string.tv_nothing_saved_title),
        stringResource(R.string.tv_nothing_saved_hint),
        tag,
        icon = DulcetIcons.CloudOff,
    )
}

private val TV_LIBRARY_ROOT_ROWS = listOf(
    com.legitimateapps.dulcet.core.AndroidLibraryHomeRow.Albums(AndroidAlbumListType.Newest),
    com.legitimateapps.dulcet.core.AndroidLibraryHomeRow.Albums(AndroidAlbumListType.Recent),
)

/** A library root's entry: a large list row with an icon, the phone's Library order. */
@Composable
internal fun TvHomeEntry(label: String, tag: String, icon: androidx.compose.ui.graphics.vector.ImageVector,
                         default: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    ListItem(
        scale = TvRowScale,
        selected = false,
        onClick = onClick,
        // The pane is composed with its root, so its first row is the root's initial focus however
        // the root was opened: from its tab, or from a content action such as an empty state's Browse.
        modifier = modifier.fillMaxWidth().tvFocus(tag, default, withRoute = true),
        leadingContent = { Icon(icon, null) },
        headlineContent = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    )
}

@Composable
private fun TvHomeRow(account: SearchAccount, index: Int, row: LibraryHomeRowSurface, session: LibrarySession,
                      playback: AndroidPlaybackController?, navigator: TvNavigator, tile: Int, entryFocus: FocusRequester?) {
    val publication by row.surface.state.collectAsState()
    val resources = libraryResources()
    val context = LocalContext.current
    // Empty shelves hide rather than announce nothing; a loading shelf stays, and a failure is the page's to say.
    val current = publication
    if (current != null && current.items.isEmpty() && current.freshness != AndroidLibraryFreshness.Loading) return
    val title = resources.getString(row.row.titleResource())
    // A card's onClick may be one from an earlier composition: it queues the row as shown now, on the
    // controller bound now -- or, before the service binds, once it does.
    val shown by rememberUpdatedState(publication)
    val plays = rememberPlaybackBinding(playback)
    Column(Modifier.fillMaxWidth().testTag("library.home.$index"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            val type = (row.row as? com.legitimateapps.dulcet.core.AndroidLibraryHomeRow.Albums)?.type
            if (type == AndroidAlbumListType.Newest || type == AndroidAlbumListType.Recent) {
                TvAction("See all", "library.home.$index.seeAll", outlined = true) {
                    navigator.open(if (type == AndroidAlbumListType.Newest) ROUTE_RECENTLY_ADDED else ROUTE_RECENTLY_PLAYED)
                }
            }
        }
        if (current == null || current.items.isEmpty() && current.freshness == AndroidLibraryFreshness.Loading) {
            TvShelfSkeleton("library.home.$index.loading")
            return@Column
        }
        if (!current.tvReadFailed()) TvListStatus(current, "library.home.$index", session::retry)
        run {
                val state = rememberTvShelf("library.home.$index.item.", current.items.firstOrNull()?.rawId, current.items.size)
                LazyRow(
                    Modifier.tvBleed(TV_PANE_GAP, TV_PAGE_GUTTER).testTag("library.home.$index.items")
                        .then(if (entryFocus == null) Modifier else Modifier.focusRequester(entryFocus)),
                    state = state,
                    contentPadding = PaddingValues(start = TV_PANE_GAP, end = TV_PAGE_GUTTER, top = 20.dp, bottom = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    itemsIndexed(current.items, key = { _, item -> item::class.simpleName + item.rawId }) { position, item ->
                        TvContextCard(account, session, playback, item, "library.home.$index.item.$position", width = tile) {
                            when (item) {
                                is AndroidLibraryItem.Album -> navigator.openAlbum(item.rawId)
                                is AndroidLibraryItem.Artist -> navigator.openArtist(item.rawId)
                                is AndroidLibraryItem.Track -> playTracks(plays, account.providerInstanceId,
                                        shown?.items.orEmpty(), item.rawId, title) { showNowPlaying(context) }
                                is AndroidLibraryItem.Playlist -> navigator.open(PLAYLIST + item.rawId)
                                else -> Unit
                            }
                        }
                    }
                }
        }
    }
}

/**
 * A shelf page's tile width: [TV_NOTICE_SHELF_TILE] while the page says anything above its shelves, so every notice page
 * keeps a two-line caption clear of the bottom fade by one budget rather than by its own spacing.
 */
@Composable
internal fun tvShelfTile(session: LibrarySession, account: SearchAccount, readFailed: Boolean): Int {
    val connection by session.connection.collectAsState()
    val resources = libraryResources()
    val notice = resources.savedAccountLine(rememberStatedConnection(connection), account) != null ||
        resources.connectionLine(connection) != null || readFailed
    return if (notice) TV_NOTICE_SHELF_TILE else TV_SHELF_TILE
}

/**
 * One notice slot above the scrolling page. Connection state takes precedence over a failed shelf
 * read. The page's focus group starts below the slot, so UP reaches recovery across the screen.
 */
@Composable
internal fun TvLibraryPageFrame(
    session: LibrarySession,
    account: SearchAccount,
    showConnection: Boolean = true,
    includeSaved: Boolean = true,
    accountNotices: Boolean = false,
    showDepthError: Boolean = accountNotices,
    failedRead: Pair<String, AndroidLibraryPublication>? = null,
    albumNotice: TvAlbumNotice? = null,
    content: @Composable () -> Unit,
) {
    val connection by session.connection.collectAsState()
    val stated = rememberStatedConnection(connection)
    val resources = libraryResources()
    val saved = if (showConnection && includeSaved) resources.savedAccountLine(stated, account) else null
    val failed = if (showConnection) resources.connectionLine(connection) else null
    val connectionShown = saved != null || failed != null
    val recoveryShown = connectionShown || failedRead != null || albumNotice != null
    val navigation = LocalTvNavigation.current
    val route = LocalTvRouteFocus.current
    if (navigation != null && recoveryShown) {
        DisposableEffect(navigation) {
            navigation.reconnectShown = true
            onDispose { navigation.reconnectShown = false }
        }
    }
    val depth by session.depth.collectAsState()
    val discarded by session.discardedChanges.collectAsState()
    val depthFailed = showDepthError && depth?.errorKind != null
    val discardedLine = if (accountNotices) resources.discardedChangesLine(discarded) else null
    Column(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalTvRouteFocus provides null) {
            TvPageNoticeSlot(visible = recoveryShown || discardedLine != null || depthFailed) {
                Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.s)) {
                    val actionModifier = if (navigation == null) Modifier else Modifier
                        .focusRequester(navigation.reconnect).focusProperties { up = navigation.current }
                    when {
                        saved != null -> TvNotice(saved, "library.saved", resources.getString(SharedR.string.library_try_again),
                            "library.reconnect", actionModifier = actionModifier, onAction = session::connectSavedAccount)
                        failed != null -> TvConnectionFailure(failed, connection, session::retry, actionModifier = actionModifier)
                        failedRead != null -> TvListStatus(failedRead.second, failedRead.first, session::retry,
                            actionModifier = actionModifier, ongoingServerFailure = true)
                        albumNotice != null -> TvRecoveryNotice(
                            albumNotice.line, albumNotice.tag, "album.retry", albumNotice.refused, session::retry,
                            modifier = Modifier.testTag("album.freshness.notice"), actionModifier = actionModifier,
                        )
                    }
                    if (depthFailed) TvLibraryDepthError()
                    if (discardedLine != null) {
                        TvNotice(discardedLine, "library.discarded", resources.getString(SharedR.string.library_dismiss),
                            "library.discarded.dismiss", onAction = session::dismissDiscardedChanges)
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds().tvPageEdgeFade()
            .onFocusChanged { navigation?.contentFocused = it.hasFocus }
            .focusProperties {
                onEnter = {
                    if (requestedFocusDirection == FocusDirection.Down) route?.entry?.let { runCatching { it.requestFocus() } }
                }
                onExit = {
                    // Up leads to the page's own tab, not to whichever tab lies nearest.
                    if (navigation != null && requestedFocusDirection == FocusDirection.Up) {
                        (if (navigation.reconnectShown) navigation.reconnect else navigation.current).requestFocus()
                    }
                }
            }
            .focusGroup()) {
            CompositionLocalProvider(LocalTvPageConnectionShown provides connectionShown, content = content)
        }
    }
}

/** Standalone library screens also surface connection state when composed outside the navigation shell. */
@Composable
internal fun TvConnectionNotices(session: LibrarySession, local: Boolean = false, modifier: Modifier = Modifier) {
    val depth by session.depth.collectAsState()
    if (depth?.errorKind != null) TvLibraryDepthError()
    if (local || LocalTvNavigation.current != null) return
    val connection by session.connection.collectAsState()
    val line = libraryResources().connectionLine(connection) ?: return
    TvConnectionFailure(line, connection, session::retry, modifier)
}

@Composable
private fun TvConnectionFailure(
    line: String,
    connection: LibraryConnectionState,
    retry: () -> Unit,
    modifier: Modifier = Modifier,
    actionModifier: Modifier = Modifier,
) {
    val refused = (connection as? LibraryConnectionState.Failed)?.error.refusesSignIn
    TvRecoveryNotice(line, "library.connection", "library.connection.retry", refused, retry, modifier, actionModifier)
}

@Composable
private fun TvRecoveryNotice(
    line: String,
    tag: String,
    actionTag: String,
    refused: Boolean,
    retry: () -> Unit,
    modifier: Modifier = Modifier,
    actionModifier: Modifier = Modifier,
) {
    TvNotice(line, tag, stringResource(if (refused) SharedR.string.library_sign_in_again else SharedR.string.library_try_again),
        actionTag, modifier = modifier, actionModifier = actionModifier, error = refused,
        onAction = if (refused) LocalTvSignInAgain.current ?: {} else retry)
}

@Composable
private fun TvLibraryDepthError() {
    TvStatement(stringResource(SharedR.string.library_depth_save_failed), "library.depth.error")
}

// ---- Albums and artists ---------------------------------------------------------------------------------

/**
 * Every album, in the order chosen on this device ([AlbumSort], shared with the phone), windowed
 * (§16.12): the viewport is reported, pages extend it. The order is one Sort button above the grid
 * opening a radio choice; choosing one opens that order's own window from its start and the remote
 * returns to the button.
 */
@Composable
private fun TvAlbumsGrid(account: SearchAccount, session: LibrarySession, navigator: TvNavigator, playback: AndroidPlaybackController?) {
    val depth by session.depth.collectAsState()
    if (depth == null) { TvShelfSkeleton("library.albums.loading"); return }
    val filters = com.legitimateapps.dulcet.library.rememberLibraryCategory(session, "albums")
    EnterRoute()
    val sort = rememberAlbumSort(session)
    val order = sort.value
    val surface = rememberSurface(session, ROUTE_ALBUMS + ":" + order) { openAlbums(order) }
    TvBrowseGrid(account, session, surface, "library.albums", R.string.tv_library_albums, playback = playback,
        empty = TvEmptyCopy(
            plain = stringResource(R.string.tv_empty_albums),
            filtered = stringResource(R.string.tv_empty_favorite_albums),
            downloaded = stringResource(R.string.tv_empty_downloaded_albums),
            icon = DulcetIcons.Album,
        ),
        filters = filters,
        controls = {
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.l), verticalAlignment = Alignment.CenterVertically) {
                TvAlbumSort(order, sort::choose)
                Box(Modifier.weight(1f)) { TvLibraryCategoryControls(filters, showSort = false) }
            }
        }) { item ->
        if (item is AndroidLibraryItem.Album) navigator.openAlbum(item.rawId)
    }
}

/** The Albums order as one button naming it, opening a radio choice; the chosen one is marked. */
@Composable
private fun TvAlbumSort(order: AndroidAlbumListType, choose: (AndroidAlbumListType) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    TvSortChip(stringResource(AlbumSort.titleResource(order)), "library.albums.sort", choosing) { choosing = true }
    if (choosing) {
        TvChoiceDialog(
            tag = "library.albums.sort", surfaceTag = "library.albums.sort.menu",
            title = stringResource(R.string.tv_sort_dialog_title),
            choices = AlbumSort.CHOICES,
            choiceTag = { AlbumSort.tag(it) },
            choiceLabel = { stringResource(AlbumSort.titleResource(it)) },
            selected = order,
            onChoose = { choose(it); choosing = false },
            onDismiss = { choosing = false },
        )
    }
}

/** Every genre, one response (`getGenres`, §16.9), as wide text cards — genres have no art. */
@Composable
private fun TvGenresGrid(account: SearchAccount, session: LibrarySession, navigator: TvNavigator) {
    EnterRoute()
    val surface = rememberSurface(session, ROUTE_GENRES) { openGenres() }
    val publication by surface.state.collectAsState()
    val observation by session.observation.collectAsState()
    val current = publication
    val grid = rememberLazyGridState()
    LazyVerticalGrid(GridCells.Adaptive(TV_GENRE_TILE_WIDTH),
        Modifier.fillMaxSize().testTag("library.genres").semantics { this[LibraryObservation] = observation }, state = grid,
        contentPadding = tvPagePadding(),
        horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(TvSpacing.xl)) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.s)) {
                TvPageHeader(stringResource(SharedR.string.library_genres), listSpacing = TvSpacing.xl)
                TvConnectionNotices(session)
                if (current != null && current.items.isEmpty() && current.itemsState == AndroidLibraryItemsState.Present &&
                    current.freshness !is AndroidLibraryFreshness.Unavailable && current.freshness != AndroidLibraryFreshness.Loading) {
                    TvEmptyState(stringResource(R.string.tv_empty_genres), null, "library.genres.empty", icon = TvEmptyIcons.Genres)
                } else if (current != null) {
                    TvListStatus(current, "library.genres", session::retry)
                }
            }
        }
        itemsIndexed(current?.items.orEmpty(), key = { _, item -> item.rawId }) { position, item ->
            if (item is AndroidLibraryItem.Genre) {
                Card(
                    onClick = { navigator.open(GENRE + item.rawId) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = TvSpacing.xs)
                        .tvFocus("library.genres.item.$position", default = position == 0),
                    shape = CardDefaults.shape(RoundedCornerShape(TV_CARD_RADIUS)),
                    scale = CardDefaults.scale(focusedScale = TV_CARD_FOCUS_SCALE),
                    border = tvCardBorder(RoundedCornerShape(TV_CARD_RADIUS)),
                ) {
                    Text(item.rawId, Modifier.padding(horizontal = TvSpacing.xl, vertical = TV_GENRE_CARD_PADDING),
                        style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Every artist, one response (§16.9). */
@Composable
private fun TvArtistsGrid(account: SearchAccount, session: LibrarySession, navigator: TvNavigator) {
    EnterRoute()
    val surface = rememberSurface(session, ROUTE_ARTISTS) { openArtists() }
    val filters = com.legitimateapps.dulcet.library.rememberLibraryCategory(session, "artists")
    TvBrowseGrid(account, session, surface, "library.artists", R.string.tv_library_artists,
        empty = TvEmptyCopy(
            plain = stringResource(R.string.tv_empty_artists),
            filtered = stringResource(R.string.tv_empty_favorite_artists),
            downloaded = stringResource(R.string.tv_empty_artists),
            icon = DulcetIcons.Person,
        ),
        filters = filters,
        controls = { TvLibraryCategoryControls(filters, sorts = listOf("title" to "Artist (A–Z)", "titleDescending" to "Artist (Z–A)")) }) { item ->
        if (item is AndroidLibraryItem.Artist) navigator.openArtist(item.rawId)
    }
}

/**
 * The ranked destination for [AndroidAlbumListType.Frequent]: large rank numerals on the cards and no
 * sort or filter — the server owns this order.
 */
@Composable
private fun TvMostPlayedGrid(account: SearchAccount, session: LibrarySession, navigator: TvNavigator) {
    EnterRoute()
    val surface = rememberSurface(session, ROUTE_MOST_PLAYED) { openAlbums(AndroidAlbumListType.Frequent) }
    TvBrowseGrid(account, session, surface, "library.mostPlayed", R.string.tv_most_played, ranked = true,
        caption = { tvRankedCaption(it) },
        empty = TvEmptyCopy(stringResource(R.string.tv_most_played_empty), null, null, icon = TvRowIcons.TrendingUp)) { item ->
        if (item is AndroidLibraryItem.Album) navigator.openAlbum(item.rawId)
    }
}

@Composable
private fun TvPinnedGrid(account: SearchAccount, session: LibrarySession, navigator: TvNavigator, playback: AndroidPlaybackController?) {
    EnterRoute()
    val surface = rememberSurface(session, ROUTE_PINNED) { openPinned() }
    val context = LocalContext.current
    val plays = rememberPlaybackBinding(playback)
    // Empty, the page keeps one thing to focus, so the remote never falls onto another tab.
    TvBrowseGrid(account, session, surface, "library.pinned", SharedR.string.library_pinned, playback = playback,
        caption = { tvPinnedCaption(it) },
        empty = TvEmptyCopy(stringResource(R.string.tv_empty_pinned), null, null, stringResource(R.string.tv_empty_pinned_hint), DulcetIcons.PushPin),
        emptyActionLabel = stringResource(R.string.tv_browse_music), onEmptyAction = { navigator.showRoot(ROUTE_BROWSE) }) { item ->
        when (item) {
            is AndroidLibraryItem.Album -> navigator.openAlbum(item.rawId)
            is AndroidLibraryItem.Artist -> navigator.openArtist(item.rawId)
            is AndroidLibraryItem.Playlist -> navigator.open(PLAYLIST + item.rawId)
            is AndroidLibraryItem.Track -> playTracks(plays, account.providerInstanceId, listOf(item), item.rawId, item.displayTitle()) { showNowPlaying(context) }
            else -> Unit
        }
    }
}

@Composable
private fun TvRecentAlbumsGrid(account: SearchAccount, session: LibrarySession, navigator: TvNavigator, recent: Boolean) {
    EnterRoute()
    val route = if (recent) ROUTE_RECENTLY_PLAYED else ROUTE_RECENTLY_ADDED
    val surface = rememberSurface(session, route) { openAlbums(if (recent) AndroidAlbumListType.Recent else AndroidAlbumListType.Newest) }
    TvBrowseGrid(account, session, surface, "library.$route", if (recent) R.string.tv_recently_played else R.string.tv_recently_added,
        empty = TvEmptyCopy(if (recent) "No recently played albums" else "No recently added albums", null, null,
            icon = if (recent) TvRowIcons.History else DulcetIcons.MusicNote)) { item ->
        if (item is AndroidLibraryItem.Album) navigator.openAlbum(item.rawId)
    }
}

/** The empty copy of a filtered grid: the filter's own message, and the unfiltered one. */
internal class TvEmptyCopy(val plain: String, val filtered: String?, val downloaded: String?, val hint: String? = null,
                           val icon: androidx.compose.ui.graphics.vector.ImageVector = DulcetIcons.MusicNote)

@Composable
private fun TvBrowseGrid(account: SearchAccount, session: LibrarySession, surface: LibrarySurface, tag: String, title: Int,
                         controls: (@Composable () -> Unit)? = null, playback: AndroidPlaybackController? = null,
                         ranked: Boolean = false, caption: (@Composable (AndroidLibraryItem) -> String?)? = null, empty: TvEmptyCopy? = null,
                         filters: com.legitimateapps.dulcet.library.LibraryCategoryState? = null,
                         emptyActionLabel: String? = null, onEmptyAction: (() -> Unit)? = null,
                         leadingCard: (@Composable () -> Unit)? = null,
                         playlists: ((AndroidLibraryPublication?) -> PlaylistFolderRows)? = null, openFolder: (String) -> Unit = {},
                         open: (AndroidLibraryItem) -> Unit) {
    val publication by surface.state.collectAsState()
    val observation by session.observation.collectAsState()
    val rows = playlists?.invoke(publication)
    // A page of playlists lists what is in one folder.
    val current = if (rows == null) publication else publication?.copy(items = rows.playlists)
    val folders = rows?.folders.orEmpty()
    val grid = rememberTvGrid("$tag.item.", current?.items?.size ?: 0,
        header = 1 + folders.size + if (leadingCard == null) 0 else 1)
    // A different window (another order) is a different list: it starts at its top. The grid itself
    // stays, so the control that chose it keeps the remote.
    var opened by remember { mutableStateOf(surface) }
    LaunchedEffect(surface) {
        if (opened !== surface) {
            opened = surface
            grid.scrollToItem(0)
        }
    }
    var focusedCard by remember { mutableIntStateOf(-1) }
    ReportViewport(surface, grid, current) { focusedCard }
    val settledEmpty = current != null && current.items.isEmpty() && folders.isEmpty() &&
        current.itemsState == AndroidLibraryItemsState.Present &&
        current.freshness !is AndroidLibraryFreshness.Unavailable && current.freshness != AndroidLibraryFreshness.Loading
    LazyVerticalGrid(GridCells.Adaptive(180.dp),
        Modifier.fillMaxSize().testTag(tag).semantics { this[LibraryObservation] = observation }, state = grid,
        contentPadding = tvPagePadding(),
        horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(TvSpacing.xl)) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.s)) {
                val filtered = filters?.filter?.takeIf {
                    settledEmpty && it.isNotBlank() && it != "all"
                }
                TvPageHeader(rows?.title ?: stringResource(title), listSpacing = when {
                    filtered != null || !settledEmpty && controls != null -> TvSpacing.l
                    else -> TvSpacing.xl
                })
                TvConnectionNotices(session)
                if (settledEmpty && empty != null) {
                    // An empty list shows no sort; a filtered-empty list keeps its chips so the filter
                    // can be cleared, and its own action clears it too.
                    if (filtered != null) TvLibraryCategoryControls(filters, showSort = false)
                    val message = when (filtered) {
                        "favorites" -> empty.filtered ?: empty.plain
                        "downloaded" -> empty.downloaded ?: empty.plain
                        else -> empty.filtered ?: empty.plain
                    }
                    when {
                        filtered != null ->
                            TvEmptyState(message, stringResource(R.string.tv_empty_filtered_hint), "$tag.empty", icon = empty.icon,
                                topPadding = TV_EMPTY_UNDER_CHIPS, actionLabel = stringResource(R.string.tv_empty_show_all),
                                actionTag = "$tag.showAll") { filters.filterChoice("all") }
                        emptyActionLabel != null && onEmptyAction != null ->
                            TvEmptyState(message, empty.hint, "$tag.empty", actionLabel = emptyActionLabel,
                                actionTag = "$tag.empty.action", icon = empty.icon, onAction = onEmptyAction)
                        else -> TvEmptyState(message, empty.hint, "$tag.empty", icon = empty.icon)
                    }
                } else {
                    controls?.invoke()
                    if (current != null) {
                        TvListStatus(current, tag, session::retry)
                        if (current.growsAtEnd()) TvAction(stringResource(SharedR.string.library_load_more), "$tag.loadMore", onClick = surface::loadMore)
                    }
                }
            }
        }
        if (current == null || current.items.isEmpty() && folders.isEmpty() && current.itemsState == AndroidLibraryItemsState.Loading) {
            item(span = { GridItemSpan(maxLineSpan) }) { TvShelfSkeleton("$tag.loading.cards") }
        }
        if (leadingCard != null && !settledEmpty) item { leadingCard() }
        itemsIndexed(folders, key = { _, folder -> "folder" to folder.id }) { position, folder ->
            TvGlyphCard(DulcetIcons.Folder, folder.name,
                pluralStringResource(SharedR.plurals.library_count_playlists, folder.playlistCount, folder.playlistCount.toString()),
                "$tag.folder.${folder.id}", default = leadingCard == null && position == 0) { openFolder(folder.id) }
        }
        itemsIndexed(current?.items.orEmpty(), key = { _, item -> item.rawId }) { position, item ->
            Box(Modifier.onFocusChanged { if (it.hasFocus) focusedCard = position }) {
                TvContextCard(account, session, playback, item, "$tag.item.$position", default = leadingCard == null && folders.isEmpty() && position == 0,
                    width = null, rank = if (ranked) position + 1 else null,
                    caption = if (caption != null) caption(item) else tvItemSubtitle(item)) { open(item) }
            }
        }
    }
}

/**
 * Tells the window what is on screen — which the reader rebases and looks ahead around — and asks for
 * the next page near the end, as the phone's grid does. The reader decides whether a page is read.
 */
@Composable
private fun ReportViewport(surface: LibrarySurface, grid: LazyGridState, publication: AndroidLibraryPublication?, focusedCard: () -> Int) {
    val latest by rememberUpdatedState(publication)
    LaunchedEffect(surface, grid) {
        var lastScroll: Pair<Int, Int>? = null
        var lastShape: Pair<Int, Int>? = null
        var lastFreshness: AndroidLibraryFreshness? = null
        var lastFocused = -1
        // Re-evaluated when the window changes shape as well as on every move, as the phone's grid is:
        // a window rebased or given back to what fits the screen can show its end with nowhere left to
        // move, and must still grow; a publication changing freshness or coverage alone asks for nothing.
        snapshotFlow {
            val visible = grid.layoutInfo.visibleItemsInfo.filter { it.key is String }
            focusedCard() to Triple(visible.firstOrNull()?.index to visible.lastOrNull()?.index,
                latest?.let { it.items.size to it.leadingOffset }, latest?.freshness)
        }.collect { (focused, viewport) ->
            val (range, shape, freshness) = viewport
            val (first, last) = range
            val shown = latest
            if (shown == null || first == null || last == null) return@collect
            val from = (first - 1).coerceAtLeast(0)
            val to = (last - 1).coerceAtLeast(from)
            val scroll = grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset
            // A status line appearing/disappearing can expose another card and nudge the scroll
            // anchor. Record that viewport, without treating the freshness reflow as another ask.
            // The remote reaching the window's last row asks too. A window that fits the screen has
            // nowhere left to scroll, so that move is the only one the person can make.
            val visible = grid.layoutInfo.visibleItemsInfo.filter { it.key is String }
            val focusedKey = shown.items.getOrNull(focused)?.rawId
            val reachedLastRow = focused != lastFocused && focusedKey != null && to >= shown.items.size - 1 &&
                visible.firstOrNull { it.key == focusedKey }?.row == visible.lastOrNull()?.row
            val requestPages = shape != lastShape || (scroll != lastScroll && freshness == lastFreshness) || reachedLastRow
            lastScroll = scroll
            lastShape = shape
            lastFreshness = freshness
            lastFocused = focused
            surface.setViewport(from, to)
            if (requestPages) {
                if (shown.growsAtEnd() && to >= shown.items.size - PAGE_AHEAD) surface.loadMore()
                if (shown.leadingOffset > 0 && from == 0) surface.loadBefore()
            }
        }
    }
}

private const val PAGE_AHEAD = 12

/** A list's viewport, as [ReportViewport] for a grid: rows keyed by a string, after [header] other items. */
@Composable
private fun ReportListViewport(surface: LibrarySurface, list: LazyListState, publication: AndroidLibraryPublication?, header: Int, focusedRow: () -> Int) {
    val latest by rememberUpdatedState(publication)
    LaunchedEffect(surface, list) {
        var lastScroll: Pair<Int, Int>? = null
        var lastShape: Pair<Int, Int>? = null
        var lastFreshness: AndroidLibraryFreshness? = null
        var lastFocused = -1
        // Re-evaluated when the window changes shape as well as on every move ([ReportViewport]).
        snapshotFlow {
            val visible = list.layoutInfo.visibleItemsInfo.filter { it.key is String }
            focusedRow() to Triple(visible.firstOrNull()?.index to visible.lastOrNull()?.index,
                latest?.let { it.items.size to it.leadingOffset }, latest?.freshness)
        }.collect { (focused, viewport) ->
            val (range, shape, freshness) = viewport
            val (first, last) = range
            val shown = latest
            if (shown == null || first == null || last == null) return@collect
            val from = (first - header).coerceAtLeast(0)
            val to = (last - header).coerceAtLeast(from)
            val scroll = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
            // A status line appearing/disappearing can expose another card and nudge the scroll
            // anchor. Record that viewport, without treating the freshness reflow as another ask.
            // The remote reaching the window's last row asks too. With the end on screen a row's focus can
            // move without the list moving, so that is the only move the person can make.
            val reachedLastRow = focused != lastFocused && focused == shown.items.lastIndex && to >= shown.items.lastIndex
            val requestPages = shape != lastShape || (scroll != lastScroll && freshness == lastFreshness) || reachedLastRow
            lastScroll = scroll
            lastShape = shape
            lastFreshness = freshness
            lastFocused = focused
            surface.setViewport(from, to)
            if (requestPages) {
                if (shown.growsAtEnd() && to >= shown.items.size - PAGE_AHEAD) surface.loadMore()
                if (shown.leadingOffset > 0 && from == 0) surface.loadBefore()
            }
        }
    }
}

/** Whether a list's read failed: [TvListStatus] then has a notice to show, not just progress. */
internal fun AndroidLibraryPublication.tvReadFailed(): Boolean {
    val freshness = freshness
    return freshness is AndroidLibraryFreshness.Unavailable || itemsState == AndroidLibraryItemsState.Unavailable ||
        (freshness as? AndroidLibraryFreshness.Cached)?.reason.let {
            it is com.legitimateapps.dulcet.core.AndroidLibraryCachedReason.Failed ||
                it == com.legitimateapps.dulcet.core.AndroidLibraryCachedReason.InternalFailure
        }
}

/** A list's actionable failure or loading progress; cached content stays visible below it. */
@Composable
internal fun TvListStatus(
    publication: AndroidLibraryPublication,
    tag: String,
    retry: () -> Unit,
    local: Boolean = false,
    actionModifier: Modifier = Modifier,
    ongoingServerFailure: Boolean = false,
) {
    val resources = libraryResources()
    val freshness = publication.freshness
    val cachedFailure = (freshness as? AndroidLibraryFreshness.Cached)?.reason?.let { reason ->
        when (reason) {
            is com.legitimateapps.dulcet.core.AndroidLibraryCachedReason.Failed -> AndroidLibraryUnavailableReason.Failed(reason.error)
            com.legitimateapps.dulcet.core.AndroidLibraryCachedReason.InternalFailure -> AndroidLibraryUnavailableReason.InternalFailure
            else -> null
        }
    }
    val unavailable = if (freshness is AndroidLibraryFreshness.Unavailable ||
        publication.itemsState == AndroidLibraryItemsState.Unavailable) {
        (freshness as? AndroidLibraryFreshness.Unavailable)?.reason
            ?: publication.itemsUnavailableReason ?: AndroidLibraryUnavailableReason.InternalFailure
    } else null
    val failure = cachedFailure ?: unavailable
    if (failure != null && !LocalTvPageConnectionShown.current) {
        val refused = (failure as? AndroidLibraryUnavailableReason.Failed)?.error.refusesSignIn
        val signInAgain = LocalTvSignInAgain.current
        val unreachableReason = if (ongoingServerFailure) stringResource(R.string.tv_server_unreachable) else null
        val line = if (cachedFailure != null && publication.items.isNotEmpty()) {
            resources.freshnessLine(freshness, unreachableReason = unreachableReason)
        } else null
        TvNotice(
            line ?: resources.unavailableLine(failure, LibrarySubject.List),
            if (cachedFailure != null) "$tag.freshness" else "$tag.unavailable",
            resources.getString(if (refused) SharedR.string.library_sign_in_again else SharedR.string.library_try_again),
            "$tag.retry",
            actionModifier = actionModifier,
            error = refused,
            onAction = if (refused) signInAgain ?: {} else retry,
        )
    } else if (freshness == AndroidLibraryFreshness.Loading || publication.itemsState == AndroidLibraryItemsState.Loading) {
        TvLoadingProgress("$tag.loading")
    }
}

// ---- Album ----------------------------------------------------------------------------------------------

internal data class TvAlbumNotice(val line: String, val tag: String, val refused: Boolean)

private fun Resources.albumNotice(publication: AndroidLibraryPublication, refreshAsked: Boolean): TvAlbumNotice? {
    val freshness = publication.freshness
    val cached = (freshness as? AndroidLibraryFreshness.Cached)?.reason
    val refreshFailed = cached is AndroidLibraryCachedReason.Failed || cached == AndroidLibraryCachedReason.InternalFailure ||
        refreshAsked && cached == AndroidLibraryCachedReason.Offline
    val unavailable = (freshness as? AndroidLibraryFreshness.Unavailable)?.reason
        ?: publication.itemsUnavailableReason
    val error = (cached as? AndroidLibraryCachedReason.Failed)?.error
        ?: (unavailable as? AndroidLibraryUnavailableReason.Failed)?.error
    val line = when {
        error != null && error.refusesSignIn ->
            unavailableLine(AndroidLibraryUnavailableReason.Failed(error), LibrarySubject.Album)
        refreshFailed && publication.items.isNotEmpty() -> freshnessLine(freshness)
        unavailable != null -> unavailableLine(unavailable, LibrarySubject.Album)
        refreshFailed -> freshnessLine(freshness)
        else -> null
    }
    val tag = when {
        freshness is AndroidLibraryFreshness.Unavailable -> "album.unavailable"
        publication.itemsState == AndroidLibraryItemsState.Unavailable -> "album.tracks.unavailable"
        else -> "album.freshness"
    }
    return line?.let { TvAlbumNotice(it, tag, error.refusesSignIn) }
}

/** The album header's metadata line: the year, how many songs, how long they run. */
@Composable
private fun TvAlbumMetadata(album: AndroidLibraryItem.Album, publication: AndroidLibraryPublication,
                            tracks: List<AndroidLibraryItem.Track>) {
    val parts = mutableListOf<String>()
    (displayReleaseYear(album.year, album.originalReleaseDate))?.let { parts += it }
    val count = publication.total ?: tracks.size
    if (count > 0) parts += pluralStringResource(R.plurals.tv_track_count, count, count)
    tvLongDuration(album.durationMilliseconds ?: tracks.mapNotNull { it.durationMilliseconds }.sum())?.let { parts += it }
    if (parts.isNotEmpty()) {
        Text(parts.joinToString(" · "), Modifier.testTag("album.meta"),
            style = tvMetaLineStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun TvAlbumScreen(
    account: SearchAccount,
    session: LibrarySession,
    playback: AndroidPlaybackController?,
    playingRawId: String?,
    rawId: String,
    navigator: TvNavigator,
    downloadRequests: DownloadRequests? = null,
    myLibrary: MyLibrarySession? = null,
) {
    EnterRoute()
    val surface = rememberSurface(session, ALBUM + rawId) { openAlbum(rawId) }
    val context = LocalContext.current
    val requests = downloadRequests ?: AccountDownloadRequests.current()
    val downloads = rememberDownloadStatuses(requests)
    val publication by surface.state.collectAsState()
    val observation by session.observation.collectAsState()
    // Only outcomes about this album and its tracks are said here, and they go when the screen does.
    val target = AndroidLibraryEntity(AndroidLibraryEntityKind.Album, rawId)
    val outcomeLines = rememberOutcomeLines(session,
        listOf(target) + publication?.items.orEmpty().mapNotNull { it.favouriteTarget() })
    var note by remember(rawId) { mutableStateOf<String?>(null) }
    var refreshAsked by remember(rawId) { mutableStateOf(false) }
    // Add to playlist opens the chooser once the album menu has closed.
    var choosing by remember(rawId) { mutableStateOf<TvPlaylistAddition?>(null) }
    choosing?.let { TvAddToPlaylist(session, it, account) { choosing = null } }
    val resources = libraryResources()
    val provider = account.providerInstanceId
    // tv-material buttons can keep an onClick from an earlier composition, and with it this screen's
    // `playback` as it was then -- null, if that was before the service bound. The binding is the
    // same object in every composition and plays on the controller bound when the press lands, or
    // holds the play until one binds; Now Playing opens once it has been made.
    val plays = rememberPlaybackBinding(playback)
    fun play(current: AndroidLibraryPublication, trackRawId: String?, shuffle: Boolean) {
        // A note that a track plays only on reconnect no longer applies.
        note = null
        playAlbum(plays, provider, current, trackRawId, shuffle) { showNowPlaying(context) }
    }
    // tv-material buttons can keep an onClick from an earlier composition: they play what is shown now.
    val shown by rememberUpdatedState(publication)
    var menu by remember(rawId) { mutableStateOf(false) }
    val current = publication
    val album = current?.header as? AndroidLibraryItem.Album
    val returning = pendingPosition("album.track.")
    val list = rememberLazyListState()
    LaunchedEffect(returning, publication?.items?.size) {
        val size = publication?.items?.size ?: return@LaunchedEffect
        if (returning != null && returning < size) list.scrollToItem(returning)
    }
    // The television's split: the album stands still on the left, and the list scrolls on its own, so a
    // whole screen of tracks shows however long the album is.
    // The tracks sit beside the actions, not below them, so distance alone would send the remote from an
    // action to whichever row happens to be level with it, or nowhere. Down from any action, and Right from
    // the last, enter the list at its top row as it stands now.
    val firstTrack = remember { FocusRequester() }
    val topRow by remember { derivedStateOf { list.firstVisibleItemIndex } }
    fun Modifier.intoTracks(last: Boolean = false) = focusProperties {
        val rows = publication?.takeIf { it.itemsState == AndroidLibraryItemsState.Present }?.items
        if (list.layoutInfo.visibleItemsInfo.isNotEmpty() && rows?.getOrNull(list.firstVisibleItemIndex) is AndroidLibraryItem.Track) {
            down = firstTrack
            if (last) right = firstTrack
        }
    }
    val connectionLine = resources.connectionLine(session.connection.collectAsState().value)
    val live = publication?.freshness == AndroidLibraryFreshness.Live
    LaunchedEffect(live) { if (live) refreshAsked = false }
    // Both panes start below the same notice. The compact cover keeps the action bar in view.
    val albumNotice = current?.let { resources.albumNotice(it, refreshAsked) }
    val withNotice = connectionLine != null || albumNotice != null
    val cover = if (withNotice) TV_ALBUM_NOTICE_ART else TV_DETAIL_ART
    val coverArt: @Composable () -> Unit = {
        TvArtwork(account, album?.artworkKey, TV_SHELF_TILE, ArtworkEntity.Album,
            Modifier.size(cover.dp).testTag("album.cover"))
    }
    val heading: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.xs)) {
            Text(album?.title ?: stringResource(R.string.tv_library_albums), Modifier.testTag("album.title"),
                style = MaterialTheme.typography.headlineLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            album?.artistName?.let {
                Text(it, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (current == null || current.freshness == AndroidLibraryFreshness.Loading) {
                TvLoadingProgress("album.header.loading")
            }
        }
    }
    TvLibraryPageFrame(session, account, includeSaved = false, showDepthError = true, albumNotice = albumNotice) {
        Row(Modifier.fillMaxSize().testTag("album.surface").semantics { this[LibraryObservation] = observation }) {
            Column(
                Modifier.width(TV_ALBUM_HEADER_WIDTH).fillMaxHeight().testTag("album.header")
                    .verticalScroll(rememberScrollState())
                    .padding(start = TV_PAGE_GUTTER, top = TV_PAGE_TOP, bottom = TvSpacing.xxxl),
            ) {
                if (withNotice) {
                    // Keep the cover and the first song at the same height even with a two-line
                    // title and a focused action below the recovery notice.
                    Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.l), verticalAlignment = Alignment.CenterVertically) {
                        coverArt()
                        Box(Modifier.weight(1f)) { heading() }
                    }
                } else {
                    coverArt()
                    Spacer(Modifier.height(TvSpacing.l))
                    heading()
                }
                if (current != null && album != null) {
                    val albumTracks = current.items.filterIsInstance<AndroidLibraryItem.Track>()
                    Spacer(Modifier.height(TvSpacing.m))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(TvSpacing.l),
                        verticalArrangement = Arrangement.spacedBy(TvSpacing.xs)) {
                        TvAlbumMetadata(album, current, albumTracks)
                        if (current.itemsState == AndroidLibraryItemsState.Present) {
                            resources.albumDownloadLine(AlbumDownloads.of(albumTracks, downloads))
                                ?.let { Text(it, Modifier.testTag("album.download.progress"),
                                    style = tvMetaLineStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    }
                    val playable = current.playableTracks(provider).isNotEmpty()
                    Spacer(Modifier.height(TvSpacing.xl))
                    TvDetailActions(
                        tag = "album",
                        playable = playable,
                        page = AndroidPlayingSource(AndroidQueueSource.Album, album.rawId),
                        actionModifier = Modifier.intoTracks(),
                        moreModifier = Modifier.intoTracks(last = true),
                        favourite = album.favourite == true,
                        onFavourite = { session.toggleFavourite(target) },
                        onPlay = { shown?.let { play(it, null, false) } },
                        onShuffle = { shown?.let { play(it, null, true) } },
                        onMore = { menu = true },
                    )
                }
                if (outcomeLines.isNotEmpty() || note != null) {
                    Spacer(Modifier.height(TvSpacing.m))
                    Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.xs)) {
                        TvOutcomeLines(outcomeLines, target, "album.outcome")
                        note?.let { TvStatement(it, "album.note") }
                    }
                }
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxHeight(),
                state = list,
                contentPadding = PaddingValues(start = TvSpacing.xl, top = TV_PAGE_TOP, end = TV_PAGE_GUTTER, bottom = TV_PAGE_BOTTOM),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.s),
            ) {
                if (current == null) return@LazyColumn
                when (current.itemsState) {
                    AndroidLibraryItemsState.Loading -> item { TvLoadingProgress("album.tracks.loading") }
                    AndroidLibraryItemsState.Unavailable -> Unit // The page slot carries the failure above both columns.
                    AndroidLibraryItemsState.Present -> itemsIndexed(current.items) { position, item ->
                        if (item is AndroidLibraryItem.Track) TvTrackRow(
                            item,
                            position,
                            playing = item.rawId == playingRawId,
                            onPlay = {
                                // The playing track opens Now Playing rather than starting it over.
                                if (item.rawId == playingRawId && playback != null) showNowPlaying(context)
                                else play(current, item.rawId, false)
                            },
                            onUnavailable = { note = resources.getString(SharedR.string.library_plays_on_reconnect) },
                            onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, item.rawId)) },
                            byPosition = true,
                            pageArtist = album?.artistName,
                            entry = firstTrack.takeIf { position == topRow },
                            download = downloads[item.rawId],
                            onDownloadToggle = when {
                                downloads[item.rawId] != null -> { { requests.remove(listOf(item.rawId)) } }
                                item.downloadItem() != null -> { { requests.download(listOf(item)) } }
                                else -> null
                            },
                            onDownload = { requests.download(listOf(item)) }.takeIf { item.downloadItem() != null },
                            onDownloadNow = { requests.downloadNow(listOf(item)) }.takeIf { item.downloadItem() != null },
                            account = account,
                            queue = tvTrackAddition(context, playback, provider, item, album),
                            session = session,
                            library = TvMembershipAction(myLibrary, AndroidLibraryEntity(AndroidLibraryEntityKind.Track, item.rawId)),
                        )
                    }
                }
            }
        }
    }
    if (menu && album != null) {
        val albumTracks = current?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
        val downloadState = AlbumDownloads.of(albumTracks, downloads)
        val canDownload = LocalCanDownload.current
        val depth by session.depth.collectAsState()
        TvQueueMenu(
            "album.menu", album.title,
            buildList {
                // The phone's order and labels (spec §18.6): queue, playlist, download, pin, library, artist.
                if (playback != null && current?.playableTracks(provider)?.isNotEmpty() == true) {
                    fun queue(insertion: AndroidQueueInsertion) {
                        val shownNow = shown ?: return
                        if (!queueAlbum(playback, provider, shownNow, insertion)) queueEditRefused(context)
                    }
                    add(TvQueueChoice(resources.getString(SharedR.string.queue_play_next), "album.playNext",
                        icon = DulcetIcons.PlaylistPlay) { queue(AndroidQueueInsertion.PlayNext) })
                    add(TvQueueChoice(resources.getString(SharedR.string.queue_add_to_queue), "album.addToQueue",
                        icon = DulcetIcons.QueueMusic) { queue(AndroidQueueInsertion.AddToQueue) })
                }
                if (current?.itemsState == AndroidLibraryItemsState.Present) {
                    add(TvQueueChoice(resources.getString(R.string.tv_album_add_to_playlist), "album.addToPlaylist",
                        icon = DulcetIcons.PlaylistAdd) {
                        choosing = TvPlaylistAddition.Album(rawId, album.title, albumTracks.map { it.rawId })
                    })
                    if (downloadState.waitingForWiFi > 0) {
                        add(TvQueueChoice(resources.getString(SharedR.string.download_now), "album.downloadNow") {
                            requests.downloadNow(albumTracks.filter {
                                downloads[it.rawId]?.state == com.legitimateapps.dulcet.core.AndroidDownloadState.WaitingForWiFi
                            })
                        })
                    }
                    if (canDownload && !downloadState.complete && (downloadState.pending == 0 || downloadState.isWaitingForSpace) && downloadState.downloadable > 0) {
                        add(TvQueueChoice(resources.getString(SharedR.string.download_album), "album.download") { requests.download(albumTracks) })
                    }
                }
                if (depth != null) {
                    val pinned = session.isPinned(album)
                    add(TvQueueChoice(resources.getString(if (pinned) SharedR.string.library_unpin else SharedR.string.library_pin),
                        "album.pin") { session.togglePin(album) })
                }
                TvMembershipAction(myLibrary, AndroidLibraryEntity(AndroidLibraryEntityKind.Album, album.rawId))?.let { toggle ->
                    add(TvQueueChoice(resources.getString(
                        if (toggle.added) SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library),
                        "album.library", toggle.toggle))
                }
                album.artistRawId?.let { artist ->
                    add(TvQueueChoice(resources.getString(R.string.tv_go_to_artist), "album.artist",
                        icon = DulcetIcons.Person) { navigator.openArtist(artist) })
                }
                // Playback first, upkeep last, as on the phone.
                add(TvQueueChoice(resources.getString(R.string.tv_refresh), "album.refresh") { refreshAsked = true; session.refresh() })
                // The one action that takes something away comes last in its own group, as on the phone.
                if (playback != null && downloadState.anyRequested) {
                    add(TvQueueChoice(resources.getString(SharedR.string.download_album_remove), "album.download.remove", icon = DulcetIcons.Delete, destructive = true) {
                        requests.remove(albumTracks.map { it.rawId }.filter { it in downloads })
                    })
                }
            },
            resources.getString(SharedR.string.queue_cancel),
            supporting = tvItemSubtitle(album),
            artwork = { TvArtwork(account, album.artworkKey, 64, ArtworkEntity.Album) },
        ) { menu = false }
    }
}

/**
 * The account's favorites (§16.9 `getStarred2`): albums and artists as rows of cards, then songs.
 * Removing a favorite leaves it in the visible publication until the next read, so it can be
 * restored from the same contextual action.
 */
@Composable
private fun TvFavouritesScreen(
    account: SearchAccount,
    session: LibrarySession,
    playback: AndroidPlaybackController?,
    playingRawId: String?,
    navigator: TvNavigator,
) {
    EnterRoute()
    val surface = rememberSurface(session, ROUTE_FAVOURITES) { openFavourites() }
    val publication by surface.state.collectAsState()
    val observation by session.observation.collectAsState()
    val context = LocalContext.current
    val resources = libraryResources()
    val current = publication
    val items = current?.items.orEmpty()
    val tracks = items.filterIsInstance<AndroidLibraryItem.Track>()
    val albums = items.filterIsInstance<AndroidLibraryItem.Album>()
    val artists = items.filterIsInstance<AndroidLibraryItem.Artist>()
    val outcomeLines = rememberOutcomeLines(session, items.mapNotNull { it.favouriteTarget() })
    var note by remember { mutableStateOf<String?>(null) }
    val shown by rememberUpdatedState(publication)
    val plays = rememberPlaybackBinding(playback)
    val title = resources.getString(R.string.tv_favorites)
    val empty = current != null && current.items.isEmpty() && current.itemsState == AndroidLibraryItemsState.Present &&
        current.freshness !is AndroidLibraryFreshness.Unavailable && current.freshness != AndroidLibraryFreshness.Loading
    val list = rememberLazyListState()
    list.restoreItem(when {
        albums.isNotEmpty() && pendingPosition("library.favourites.album.") != null -> 2
        artists.isNotEmpty() && pendingPosition("library.favourites.artist.") != null -> if (albums.isEmpty()) 2 else 4
        else -> null
    })
    LazyColumn(
        Modifier.fillMaxSize().testTag("library.favourites").semantics { this[LibraryObservation] = observation },
        state = list,
        contentPadding = tvPagePadding(),
        verticalArrangement = Arrangement.spacedBy(TvSpacing.s),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.s)) {
                TvPageHeader(title, listSpacing = if (empty) TvSpacing.xl else TvSpacing.s)
                TvConnectionNotices(session)
                if (!empty && current != null) {
                    TvListStatus(current, "library.favourites", session::retry)
                }
                TvOutcomeLines(outcomeLines, null, "library.favourites.outcome")
                note?.let { TvStatement(it, "library.favourites.note") }
            }
        }
        if (empty) item {
            TvEmptyState(
                stringResource(R.string.tv_favorites_empty_title),
                stringResource(R.string.tv_favorites_empty_hint),
                "library.favourites.empty",
                icon = DulcetIcons.FavouriteBorder,
                actionLabel = stringResource(SharedR.string.library_browse_music),
                actionTag = "library.favourites.browse",
            ) { navigator.showRoot(ROUTE_BROWSE) }
        }
        if (albums.isNotEmpty()) {
            item { TvFavouritesSectionHeading(stringResource(SharedR.string.library_favourites_albums), false) }
            item {
                LazyRow(Modifier.tvBleed(56.dp, 56.dp),
                    state = rememberTvShelf("library.favourites.album.", albums.first().rawId, albums.size),
                    contentPadding = PaddingValues(horizontal = 56.dp, vertical = 20.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    itemsIndexed(albums, key = { _, album -> album.rawId }) { position, album ->
                        TvContextCard(account, session, playback, album, "library.favourites.album.$position", default = position == 0) {
                            navigator.openAlbum(album.rawId)
                        }
                    }
                }
            }
        }
        if (artists.isNotEmpty()) {
            item { TvFavouritesSectionHeading(stringResource(SharedR.string.library_favourites_artists), albums.isNotEmpty()) }
            item {
                LazyRow(Modifier.tvBleed(56.dp, 56.dp),
                    state = rememberTvShelf("library.favourites.artist.", artists.first().rawId, artists.size),
                    contentPadding = PaddingValues(horizontal = 56.dp, vertical = 20.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    itemsIndexed(artists, key = { _, artist -> artist.rawId }) { position, artist ->
                        TvContextCard(account, session, playback, artist, "library.favourites.artist.$position",
                            default = albums.isEmpty() && position == 0) { navigator.openArtist(artist.rawId) }
                    }
                }
            }
        }
        if (tracks.isNotEmpty()) {
            item { TvFavouritesSectionHeading(stringResource(SharedR.string.library_favourites_songs), albums.isNotEmpty() || artists.isNotEmpty()) }
            itemsIndexed(tracks, key = { _, track -> "track:" + track.rawId }) { position, track ->
                TvTrackRow(track, position, playing = track.rawId == playingRawId, tagPrefix = "library.favourites.track",
                    default = albums.isEmpty() && artists.isEmpty() && position == 0,
                    onPlay = {
                        note = null
                        val list = shown?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
                        playTracks(plays, account.providerInstanceId, list, track.rawId, title) { showNowPlaying(context) }
                    },
                    onUnavailable = { note = resources.getString(SharedR.string.library_plays_on_reconnect) },
                    onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)) },
                    account = account,
                    queue = tvTrackAddition(context, playback, account.providerInstanceId, track, null),
                    session = session,
                )
            }
        }
    }
}

@Composable
private fun TvFavouritesSectionHeading(title: String, afterSection: Boolean) {
    Text(
        title,
        modifier = if (afterSection) Modifier.padding(top = TvSpacing.xxl - TvSpacing.s) else Modifier,
        style = MaterialTheme.typography.headlineSmall,
    )
}

/** The outcome lines of a screen's hearts: [primary]'s under [tag], any other's under `tag.<kind>.<id>`. */
@Composable
private fun TvOutcomeLines(lines: List<Pair<AndroidLibraryEntity, String>>, primary: AndroidLibraryEntity?, tag: String) {
    for ((target, line) in lines) {
        TvStatement(line, if (target == primary) tag else "$tag.${target.kind.name.lowercase()}.${target.rawId}")
    }
}

/**
 * Play Next and Add to Queue for one track, as the phone's row menu offers them, or null for a track
 * that cannot be queued now. A refusal is said.
 */
internal fun tvTrackAddition(
    context: android.content.Context,
    playback: AndroidPlaybackController?,
    provider: String,
    track: AndroidLibraryItem.Track,
    album: AndroidLibraryItem.Album?,
    playlist: AndroidLibraryItem.Playlist? = null,
): TvQueueAddition? {
    // Hidden while no playback service is bound, rather than offered and then refused (spec §14.1).
    if (playback == null || !track.canBeQueued()) return null
    val library = context.getString(R.string.tv_library_title)
    fun add(insertion: AndroidQueueInsertion) {
        val accepted = if (playlist == null) queueTrack(playback, provider, track, insertion, library, album)
            else queuePlaylistTrack(playback, provider, track, playlist, insertion)
        if (!accepted) queueEditRefused(context)
    }
    return TvQueueAddition(context.resources.trackDisplayTitle(track.title), { add(AndroidQueueInsertion.PlayNext) }, { add(AndroidQueueInsertion.AddToQueue) },
        TvPlaylistAddition.Songs(listOf(track.rawId), context.resources.trackDisplayTitle(track.title)))
}

/**
 * Play Next and Add to Queue for a search track (spec §14.1), or null for anything else, for a track
 * that cannot play now, or while no playback service is bound. A refusal is said.
 */
internal fun tvSearchAddition(
    context: android.content.Context,
    playback: AndroidPlaybackController?,
    provider: String?,
    result: SearchResultItem,
    playability: AndroidLibraryPlayability?,
): TvQueueAddition? {
    if (playback == null || provider == null || result.type != SearchResultType.Track) return null
    if (playability == AndroidLibraryPlayability.UnavailableOffline) return null
    val search = context.getString(R.string.tv_nav_search)
    fun add(insertion: AndroidQueueInsertion) {
        if (!queueSearchResult(playback, provider, result, insertion, search)) queueEditRefused(context)
    }
    return TvQueueAddition(context.resources.trackDisplayTitle(result.title), { add(AndroidQueueInsertion.PlayNext) }, { add(AndroidQueueInsertion.AddToQueue) })
}

@Composable
private fun TvDetailActions(
    tag: String,
    playable: Boolean,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onMore: () -> Unit,
    playEnabled: Boolean = true,
    moreDefault: Boolean = false,
    actionModifier: Modifier = Modifier,
    moreModifier: Modifier = actionModifier,
    favourite: Boolean = false,
    onFavourite: (() -> Unit)? = null,
    /** What this page plays from: its Play reads Pause while that plays. */
    page: AndroidPlayingSource? = null,
) {
    val playing = LocalPlayingPage.current?.takeIf { it.source == page }
    // Close enough that Pause, wider than Play, still leaves all four on one line beside an album.
    FlowRow(horizontalArrangement = Arrangement.spacedBy(TvSpacing.s), verticalArrangement = Arrangement.spacedBy(TvSpacing.s)) {
        if (playable) {
            TvAction(stringResource(if (playing != null) R.string.tv_player_pause else R.string.tv_play), "$tag.play", playKey = true,
                icon = if (playing != null) DulcetIcons.Pause else DulcetIcons.Play, default = true,
                enabled = playEnabled || playing != null, primary = true, modifier = actionModifier.height(TV_CONTROL_HEIGHT),
                onClick = playing?.pause ?: onPlay)
            TvAction(stringResource(R.string.tv_shuffle), "$tag.shuffle", playKey = true, icon = DulcetIcons.Shuffle,
                enabled = playEnabled, outlined = true, modifier = actionModifier.height(TV_CONTROL_HEIGHT), onClick = onShuffle)
        }
        if (onFavourite != null) {
            OutlinedIconButton(onClick = onFavourite,
                modifier = actionModifier.size(TV_CONTROL_HEIGHT).tvFocus("$tag.favourite").semantics { selected = favourite }) {
                Icon(if (favourite) DulcetIcons.Favourite else DulcetIcons.FavouriteBorder,
                    stringResource(if (favourite) R.string.tv_favorite_remove else R.string.tv_favorite_add))
            }
        }
        OutlinedIconButton(onClick = onMore, modifier = moreModifier.size(TV_CONTROL_HEIGHT).tvFocus("$tag.more", moreDefault)) {
            Icon(DulcetIcons.MoreVert, stringResource(R.string.tv_more_options))
        }
    }
}

/**
 * One track: a tv-material ListItem — artwork (or the album track number), title,
 * artist and duration — with one More action; Favorite is a contextual action. Selected (tonal) means the row
 * is the one playing. A long centre press opens the row's menu (`queue.add`): Play Next, Add to
 * Queue, Add to playlist…, then Download, library membership and Pin as offered. A row this device
 * cannot play offline says why, as the phone's does (§16.14), and a row whose playability changes
 * while focused keeps its focus. Its action is the centre key or Enter, on release, and a click for
 * accessibility services.
 */
@Composable
internal fun TvTrackRow(track: AndroidLibraryItem.Track, position: Int, playing: Boolean, onPlay: () -> Unit,
                       onUnavailable: () -> Unit, onFavourite: (() -> Unit)? = null, tagPrefix: String = "album.track",
                       default: Boolean = false, byPosition: Boolean = false, entry: FocusRequester? = null,
                       download: AndroidDownloadStatus? = null, onDownloadToggle: (() -> Unit)? = null,
                       onDownload: (() -> Unit)? = null,
                       onDownloadNow: (() -> Unit)? = null,
                       account: SearchAccount? = null, queue: TvQueueAddition? = null,
                       session: LibrarySession? = null, library: TvLibraryToggle? = null,
                       pin: TvLibraryToggle? = null, pageArtist: String? = null, rank: Int? = null) {
    val resources = libraryResources()
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf<TvPlaylistAddition?>(null) }
    if (choosing != null && session != null) TvAddToPlaylist(session, choosing!!, account) { choosing = null }
    val canDownload = LocalCanDownload.current
    val createStation = LocalTvCreateStation.current.takeIf { track.playability != AndroidLibraryPlayability.UnavailableOffline }
    val choices = buildList {
        if (onFavourite != null) add(TvQueueChoice(
            resources.getString(if (track.isFavourite()) R.string.tv_favorite_remove else R.string.tv_favorite_add),
            "$tagPrefix.$position.favourite",
            icon = if (track.isFavourite()) DulcetIcons.Favourite else DulcetIcons.FavouriteBorder, action = onFavourite))
        if (queue != null) {
            add(TvQueueChoice(resources.getString(SharedR.string.queue_play_next), "queue.add.playNext", queue.playNext))
            add(TvQueueChoice(resources.getString(SharedR.string.queue_add_to_queue), "queue.add.addToQueue", queue.addToQueue))
            queue.toPlaylist?.let { playlist ->
                if (session != null) {
                    add(TvQueueChoice(resources.getString(R.string.tv_playlist_add), "queue.add.playlist") { choosing = playlist })
                }
            }
        }
        track.artistRawId?.let { artist -> createStation?.let { create ->
            add(TvQueueChoice(resources.getString(SharedR.string.station_create), "$tagPrefix.$position.actions.station") { create(artist, track.title.orEmpty(), track) })
        } }
        if (download?.state == com.legitimateapps.dulcet.core.AndroidDownloadState.WaitingForWiFi && onDownloadNow != null) {
            add(TvQueueChoice(resources.getString(SharedR.string.download_now),
                "$tagPrefix.$position.actions.downloadNow", onDownloadNow))
        }
        if (download?.state == com.legitimateapps.dulcet.core.AndroidDownloadState.WaitingForSpace && onDownload != null) {
            add(TvQueueChoice(resources.getString(SharedR.string.download_track),
                "$tagPrefix.$position.actions.downloadRetry", onDownload))
        }
        if (onDownloadToggle != null && (canDownload || download != null)) {
            add(TvQueueChoice(
                resources.getString(if (download != null) SharedR.string.download_track_remove else SharedR.string.download_track),
                "$tagPrefix.$position.actions.download", onDownloadToggle))
        }
        if (library != null) {
            add(TvQueueChoice(
                resources.getString(if (library.added) SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library),
                "$tagPrefix.$position.actions.library", library.toggle))
        }
        if (pin != null) {
            add(TvQueueChoice(
                resources.getString(if (pin.added) SharedR.string.library_unpin else SharedR.string.library_pin),
                "$tagPrefix.$position.actions.pin", pin.toggle))
        }
    }
    if (menu && choices.isNotEmpty()) {
        TvQueueMenu("queue.add", resources.trackDisplayTitle(track.title), choices,
            resources.getString(SharedR.string.queue_cancel)) { menu = false }
    }
    val rowTag = "$tagPrefix.$position"
    val title = resources.trackDisplayTitle(track.title)
    val unavailable = track.playability == AndroidLibraryPlayability.UnavailableOffline
    // A failed refresh can keep a streamable snapshot; only the reader revokes playability.
    val artist = (track.artistName ?: track.albumTitle)?.takeUnless { it == pageArtist }
    val downloadLine = download?.takeUnless { it.playsOffline }?.let { resources.downloadLine(it) }
    val detail = if (unavailable) resources.getString(SharedR.string.library_not_available_offline) else downloadLine ?: artist
    val supporting = tvTrackSupportingLine(detail, track.durationMilliseconds)
    val nowPlaying = stringResource(R.string.tv_now_playing_row)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvSpacing.s), verticalAlignment = Alignment.CenterVertically) {
        TvTrackRow(
            title = title,
            selected = playing,
            onClick = if (unavailable) onUnavailable else onPlay,
            onLongClick = if (choices.isEmpty()) null else ({ menu = true }),
            modifier = Modifier.weight(1f).then(if (entry != null) Modifier.focusRequester(entry) else Modifier)
                .tvFocus(rowTag, default).tvPlayItem(null, track.rawId, title, if (unavailable) onUnavailable else onPlay).semantics {
                    if (unavailable) contentDescription = "$title, $detail"
                },
            supporting = supporting,
            supportingModifier = if (!unavailable && downloadLine != null) Modifier.testTag("$rowTag.download.status") else Modifier,
            muted = unavailable,
            leading = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
                    if (rank != null) Text(rank.toString(), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
                        modifier = Modifier.width(TV_TRACK_RANK_SLOT).testTag("$rowTag.rank"))
                    if (byPosition) {
                        Box(Modifier.width(TV_TRACK_SLOT), contentAlignment = Alignment.Center) {
                            Text((track.trackNumber ?: position + 1).toString(), style = MaterialTheme.typography.titleMedium)
                        }
                    } else {
                        TvArtwork(account, track.artworkKey, TV_ROW_ART_REQUEST, ArtworkEntity.Song)
                    }
                }
            },
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.s), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(TV_TRACK_SLOT), contentAlignment = Alignment.Center) {
                        if (playing) Icon(DulcetIcons.Play, nowPlaying, Modifier.testTag("$rowTag.playing"))
                        else if (download?.playsOffline == true) Icon(DulcetIcons.DownloadDone,
                            stringResource(SharedR.string.download_downloaded), Modifier.testTag("$rowTag.downloaded"))
                        else if (unavailable) Icon(DulcetIcons.CloudOff,
                            stringResource(SharedR.string.library_not_available_offline), Modifier.alpha(TV_UNAVAILABLE_TRACK_ALPHA))
                    }
                    Box(Modifier.width(TV_TRACK_SLOT), contentAlignment = Alignment.Center) {
                        if (track.isFavourite()) Icon(DulcetIcons.Favourite,
                            stringResource(R.string.tv_favorite_remove), Modifier.testTag("$rowTag.favourite.glyph"))
                    }
                }
            },
        )
        if (choices.isNotEmpty()) IconButton(
            onClick = { menu = true },
            colors = IconButtonDefaults.colors(containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            modifier = Modifier.size(TV_TRACK_SLOT).tvFocus("$rowTag.more"),
        ) {
            Icon(DulcetIcons.MoreVert, stringResource(R.string.tv_more_options))
        } else Spacer(Modifier.width(TV_TRACK_SLOT))
    }
}

/** The same song layout for library lists and queue rows. ListItem gives its text column the remaining width. */
@Composable
internal fun TvTrackRow(
    title: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier,
    leading: @Composable () -> Unit,
    supporting: String? = null,
    supportingModifier: Modifier = Modifier,
    lyricLine: androidx.compose.ui.text.AnnotatedString? = null,
    spokenSupporting: String? = null,
    titleMaxLines: Int = 1,
    selected: Boolean = false,
    muted: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    val ink = if (muted && !selected) Modifier.alpha(TV_UNAVAILABLE_TRACK_ALPHA) else Modifier
    val hasSupporting = !supporting.isNullOrEmpty() || lyricLine != null
    ListItem(
        scale = TvRowScale,
        selected = selected,
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier,
        leadingContent = { Box(ink.padding(end = TV_ROW_LEADING_GAP)) { leading() } },
        headlineContent = {
            Text(title, ink, style = MaterialTheme.typography.titleMedium, maxLines = titleMaxLines, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = if (hasSupporting) ({
            val lineColor = tvRowLineColor()
            Column {
                supporting?.takeIf { it.isNotEmpty() }?.let { line ->
                    val speech = if (spokenSupporting != null) Modifier.semantics {
                        this.text = androidx.compose.ui.text.AnnotatedString(spokenSupporting)
                    } else Modifier
                    Text(line, supportingModifier.then(ink).then(speech), style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, color = lineColor)
                }
                if (lyricLine != null) {
                    Text(lyricLine, ink.clearAndSetSemantics {}, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, color = lineColor)
                }
            }
        }) else null,
        trailingContent = trailing,
    )
}

internal fun tvTrackSupportingLine(detail: String?, duration: Long?): String =
    listOfNotNull(detail, duration?.let(::clock)).joinToString(" · ")

// ---- Playlists (spec §18.6): browse, play, delete, and Add to playlist… (TvPlaylistAdd.kt) -----------

/** A card with a symbol for its picture. */
@Composable
private fun TvGlyphCard(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, caption: String?, tag: String, default: Boolean, open: () -> Unit) {
    StandardCardContainer(modifier = Modifier.fillMaxWidth(),
        imageCard = { interaction ->
            Card(onClick = open, interactionSource = interaction,
                modifier = Modifier.fillMaxWidth().aspectRatio(1f).tvFocus(tag, default = default),
                scale = CardDefaults.scale(focusedScale = TV_CARD_FOCUS_SCALE),
                shape = CardDefaults.shape(RoundedCornerShape(TV_CARD_RADIUS)),
                border = tvCardBorder(RoundedCornerShape(TV_CARD_RADIUS))) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(TV_EMPTY_ICON)) }
            }
        },
        title = { TvCardCaption(title, caption) })
}

/**
 * The account's playlists, one response (§16.9); a "New playlist" card leads the grid. With a [folder], what is in that
 * one: it opens and plays here, and is changed on an Apple device.
 */
@Composable
private fun TvPlaylistsGrid(account: SearchAccount, session: LibrarySession, navigator: TvNavigator, folder: String? = null) {
    EnterRoute()
    if (folder != null) {
        val surface = rememberSurface(session, PLAYLIST_FOLDER + folder) { openPlaylists() }
        val publication by surface.state.collectAsState()
        val isGone = publication.playlistRows(folder).isGone
        LaunchedEffect(isGone) { if (isGone) navigator.leave(PLAYLIST_FOLDER + folder) }
        return TvBrowseGrid(account, session, surface, "library.playlists", R.string.tv_library_playlists,
            empty = TvEmptyCopy(stringResource(SharedR.string.playlist_folder_empty), null, null, icon = DulcetIcons.Folder),
            playlists = { it.playlistRows(folder) }, openFolder = { navigator.open(PLAYLIST_FOLDER + it) }) { item ->
            if (item is AndroidLibraryItem.Playlist) navigator.open(PLAYLIST + item.rawId)
        }
    }
    val surface = rememberSurface(session, ROUTE_PLAYLISTS) { openPlaylistsPage() }
    val filters = com.legitimateapps.dulcet.library.rememberLibraryCategory(session, "playlists")
    var creating by remember { mutableStateOf(false) }
    if (creating) {
        TvPlaylistCreateDialog(session) { localId ->
            creating = false
            if (localId != null) navigator.open(PLAYLIST + localId)
        }
    }
    TvBrowseGrid(account, session, surface, "library.playlists", R.string.tv_library_playlists,
        empty = TvEmptyCopy(stringResource(R.string.tv_empty_playlists), stringResource(R.string.tv_search_empty), null,
            hint = stringResource(R.string.tv_empty_playlists_hint), icon = TvEmptyIcons.Playlists),
        emptyActionLabel = stringResource(R.string.tv_new_playlist), onEmptyAction = { creating = true },
        filters = filters,
        controls = { TvLibraryCategoryControls(filters) },
        leadingCard = {
            TvGlyphCard(DulcetIcons.Add, stringResource(R.string.tv_new_playlist), null, "library.playlists.new", default = true) { creating = true }
        },
        playlists = { it.playlistRows(typed = filters.filter.isNotBlank() && filters.filter != "all") },
        openFolder = { navigator.open(PLAYLIST_FOLDER + it) }) { item ->
        if (item is AndroidLibraryItem.Playlist) navigator.open(PLAYLIST + item.rawId)
    }
}

/**
 * One playlist: its name, whose it is, and its entries in the playlist's order, duplicates kept.
 * Play and Shuffle queue the playable entries; an entry plays the playlist from it. Delete playlist…,
 * on one the person may edit, asks first and goes Back once the delete is queued. A create waiting
 * for the person's answer says so, with Choose… to ask again; a change that did not land is said,
 * with Dismiss. A playlist made under a local id is followed to the server's id once it has one.
 */
@Composable
private fun TvPlaylistScreen(
    account: SearchAccount,
    session: LibrarySession,
    playback: AndroidPlaybackController?,
    playingRawId: String?,
    rawId: String,
    navigator: TvNavigator,
) {
    val context = LocalContext.current
    val requests = AccountDownloadRequests.current()
    val downloads = rememberDownloadStatuses(requests)
    val lacksSpace = rememberLacksDownloadSpace(requests)
    EnterRoute()
    val created by session.createdPlaylists.collectAsState()
    LaunchedEffect(created[rawId]) { created[rawId]?.let { navigator.replace(PLAYLIST + rawId, PLAYLIST + it) } }
    val surface = rememberSurface(session, PLAYLIST + rawId) { openPlaylist(rawId) }
    val publication by surface.state.collectAsState()
    val playlistDownload = rememberPlaylistDownload(rawId, key = publication?.sequence, requests = requests)
    val observation by session.observation.collectAsState()
    val outcomes by session.playlistOutcomes.collectAsState()
    var deleting by remember(rawId) { mutableStateOf(false) }
    var note by remember(rawId) { mutableStateOf<String?>(null) }
    var adding by remember(rawId) { mutableStateOf<TvQueueAddition?>(null) }
    TvAddToUpNext(adding, session, account) { adding = null }
    val resources = libraryResources()
    val provider = account.providerInstanceId
    val plays = rememberPlaybackBinding(playback)
    fun play(current: AndroidLibraryPublication, position: Int, shuffle: Boolean) {
        note = null
        playPlaylist(plays, provider, current, position, shuffle) { showNowPlaying(context) }
    }
    // tv-material buttons can keep an onClick from an earlier composition: they play what is shown now.
    val shown by rememberUpdatedState(publication)
    var menu by remember(rawId) { mutableStateOf(false) }
    val current = publication
    val playlist = current?.header as? AndroidLibraryItem.Playlist
    val returning = pendingPosition("playlist.entry.")
    val list = rememberLazyListState()
    LaunchedEffect(returning, publication?.items?.size) {
        val size = publication?.items?.size ?: return@LaunchedEffect
        if (returning != null && returning < size) list.scrollToItem(returning + 1)
    }
    LazyColumn(
        Modifier.fillMaxSize().testTag("playlist.surface").semantics { this[LibraryObservation] = observation },
        state = list,
        contentPadding = PaddingValues(start = 56.dp, top = 24.dp, end = 56.dp, bottom = TV_PAGE_BOTTOM),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                    TvArtwork(account, playlist?.artworkKey, 220, ArtworkEntity.Playlist)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(playlist?.name ?: stringResource(R.string.tv_library_playlists), Modifier.testTag("playlist.title"),
                            style = MaterialTheme.typography.displaySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (playlist == null) TvLoadingProgress("playlist.header.loading")
                        playlist?.let { resources.playlistOwnerLine(it) }?.let { TvStatement(it, "playlist.owner") }
                        playlist?.let { resources.playlistPendingLine(it) }?.let { TvStatement(it, "playlist.pending") }
                        if (current != null && playlist != null) {
                            val parts = mutableListOf<String>()
                            playlist.songCount?.let { parts += pluralStringResource(R.plurals.tv_track_count, it, it) }
                            playlist.durationMilliseconds?.let { tvLongDuration(it) }?.let { parts += it }
                            resources.playlistDownloadLine(playlistDownload, lacksSpace, LocalCanDownload.current)?.let { parts += it }
                            if (parts.isNotEmpty()) {
                                Text(parts.joinToString(" · "), Modifier.testTag("playlist.meta"),
                                    style = tvMetaLineStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }

                            (current.freshness as? AndroidLibraryFreshness.Unavailable)?.let { unavailable ->
                                TvStatement(resources.unavailableLine(unavailable.reason, LibrarySubject.List), "playlist.unavailable")
                            }
                            val playable = current.itemsState == AndroidLibraryItemsState.Present && current.items.any {
                                it is AndroidLibraryItem.Track && it.canBeQueued()
                            }
                            Spacer(Modifier.height(TvSpacing.l))
                            // Keep focus on the bar until the items settle and the correct action can claim it.
                            TvDetailActions(
                                tag = "playlist",
                                playable = playable,
                                page = AndroidPlayingSource(AndroidQueueSource.Playlist, playlist.rawId),
                                moreDefault = !playable && current.itemsState != AndroidLibraryItemsState.Loading,
                                onPlay = { shown?.let { play(it, 0, false) } },
                                onShuffle = { shown?.let { play(it, 0, true) } },
                                onMore = { menu = true },
                            )
                        }
                        TvPlaylistNotices(session.playlistQuestions, rawId, outcomes[rawId]) { session.dismissPlaylistOutcome(rawId) }
                        note?.let { TvStatement(it, "playlist.note") }
                    }
                }
                TvConnectionNotices(session)
            }
        }
        if (current == null) return@LazyColumn
        when (current.itemsState) {
            AndroidLibraryItemsState.Loading -> item { TvLoadingProgress("playlist.entries.loading") }
            AndroidLibraryItemsState.Unavailable -> if (current.header != null) item {
                TvStatement(
                    resources.unavailableLine(
                        current.itemsUnavailableReason ?: AndroidLibraryUnavailableReason.InternalFailure,
                        LibrarySubject.List,
                    ),
                    "playlist.entries.unavailable",
                )
            }
            AndroidLibraryItemsState.Present -> {
                if (current.items.isEmpty()) item { TvEmptyState("This playlist is empty",
                    "Add songs from an album or a song’s More options.", "playlist.empty", icon = null) }
                itemsIndexed(current.items) { position, item ->
                    if (item is AndroidLibraryItem.Track) TvTrackRow(
                        item,
                        position,
                        playing = item.rawId == playingRawId,
                        onPlay = { play(current, position, false) },
                        onUnavailable = { note = resources.getString(SharedR.string.library_plays_on_reconnect) },
                        tagPrefix = "playlist.entry",
                        byPosition = false,
                        download = downloads[item.rawId],
                        onDownloadToggle = when {
                            downloads[item.rawId] != null -> { { requests.remove(listOf(item.rawId)) } }
                            item.downloadItem() != null -> { { requests.download(listOf(item)) } }
                            else -> null
                        },
                        onDownload = { requests.download(listOf(item)) }.takeIf { item.downloadItem() != null },
                        onDownloadNow = { requests.downloadNow(listOf(item)) }.takeIf { item.downloadItem() != null },
                        account = account,
                        queue = tvTrackAddition(context, playback, provider, item, null, playlist),
                        session = session,
                    )
                }
            }
        }
    }
    if (menu && playlist != null) {
        val depth by session.depth.collectAsState()
        val canDownload = LocalCanDownload.current
        val wanted = playlistDownload?.wanted == true
        TvQueueMenu(
            "playlist.menu", playlist.name,
            buildList {
                if (canDownload && (!wanted || playlistDownload.hasGivenUp || (lacksSpace && playlistDownload.pendingCount > 0 &&
                        !(playlistDownload.waitingForWiFiCount > 0 && playlistDownload.waitingForWiFiCount == playlistDownload.pendingCount)))) {
                    add(TvQueueChoice(resources.getString(SharedR.string.download_album),
                        "playlist.download") { requests.setPlaylistDownload(rawId, true) })
                }
                if (canDownload && wanted && (playlistDownload?.waitingForWiFiCount ?: 0) > 0) {
                    add(TvQueueChoice(resources.getString(SharedR.string.download_now),
                        "playlist.downloadNow") { requests.downloadPlaylistNow(rawId) })
                }
                if (depth != null && !playlist.local) {
                    val pinned = session.isPinned(playlist)
                    add(TvQueueChoice(resources.getString(if (pinned) SharedR.string.library_unpin else SharedR.string.library_pin),
                        "playlist.pin") { session.togglePin(playlist) })
                }
                if (wanted) {
                    add(TvQueueChoice(resources.getString(SharedR.string.download_album_remove),
                        "playlist.download.remove", destructive = true) { requests.setPlaylistDownload(rawId, false) })
                }
                if (playlist.editable) {
                    add(TvQueueChoice(resources.getString(R.string.tv_playlist_delete), "playlist.delete",
                        icon = null, destructive = true) { note = null; deleting = true })
                }
            },
            resources.getString(SharedR.string.queue_cancel),
            supporting = tvItemSubtitle(playlist),
            artwork = { TvArtwork(account, playlist.artworkKey, 64, ArtworkEntity.Playlist) },
        ) { menu = false }
    }
    val named = playlist?.name
    if (deleting && named != null) TvPlaylistDeleteDialog(named, onCancel = { deleting = false }) {
        deleting = false
        session.playlists.delete(rawId) { result ->
            // Queued, or a local one never sent simply gone: the page has nothing left to show.
            if (result.record == AndroidPlaylistEditRecord.Pending || result.record == AndroidPlaylistEditRecord.CompactedAway) {
                navigator.leave(PLAYLIST + rawId)
            } else {
                note = resources.playlistEditLine(result)
            }
        }
    }
}

// ---- Genre ----------------------------------------------------------------------------------------------

/**
 * One genre's songs (`getSongsByGenre`, windowed, §16.9), as the Apple shells show a genre: its name,
 * how many songs, Play and Shuffle — where the remote lands — and the songs, each playing the genre's
 * playable songs from itself, with its heart and Play Next and Add to Queue to its right.
 */
@Composable
private fun TvGenreScreen(
    account: SearchAccount,
    session: LibrarySession,
    playback: AndroidPlaybackController?,
    playingRawId: String?,
    name: String,
    navigator: TvNavigator,
    myLibrary: MyLibrarySession? = null,
) {
    EnterRoute()
    val surface = rememberSurface(session, GENRE + name) { openGenre(name) }
    val context = LocalContext.current
    val publication by surface.state.collectAsState()
    val observation by session.observation.collectAsState()
    var note by remember(name) { mutableStateOf<String?>(null) }
    var adding by remember(name) { mutableStateOf<TvQueueAddition?>(null) }
    TvAddToUpNext(adding, session, account) { adding = null }
    val resources = libraryResources()
    val provider = account.providerInstanceId
    // tv-material buttons can keep an onClick from an earlier composition: they play what is shown now.
    val shown by rememberUpdatedState(publication)
    val plays = rememberPlaybackBinding(playback)
    fun play(trackRawId: String?, shuffle: Boolean) {
        note = null
        val items = shown?.items.orEmpty()
        playTracks(plays, provider, items, trackRawId, name, shuffle) { showNowPlaying(context) }
    }
    val tracks = publication?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
    val outcomeLines = rememberOutcomeLines(session, tracks.mapNotNull { it.favouriteTarget() })
    val returning = pendingPosition("genre.track.")
    val list = rememberLazyListState()
    LaunchedEffect(returning, tracks.size) {
        if (returning != null && returning < tracks.size) list.scrollToItem(returning + GENRE_HEADER_ITEMS)
    }
    var focusedRow by remember { mutableIntStateOf(-1) }
    ReportListViewport(surface, list, publication, GENRE_HEADER_ITEMS) { focusedRow }
    LazyColumn(
        Modifier.fillMaxSize().testTag("genre.surface").semantics { this[LibraryObservation] = observation },
        state = list,
        contentPadding = tvPagePadding(),
        verticalArrangement = Arrangement.spacedBy(TvSpacing.s),
    ) {
        val current = publication
        item {
            val count = current?.total ?: tracks.size.takeIf { current?.itemsState == AndroidLibraryItemsState.Present }
            val subtitle = count?.takeIf { it > 0 }?.let {
                resources.getQuantityString(SharedR.plurals.library_count_tracks, it, it.toString())
            }
            val playable = current?.itemsState == AndroidLibraryItemsState.Present && tracks.any { it.canBeQueued() }
            Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.s)) {
                TvPageHeader(
                    name,
                    subtitle = subtitle,
                    titleTag = "genre.title",
                    subtitleTag = "genre.count",
                    listSpacing = TvSpacing.s,
                    actions = if (playable) {
                        {
                            TvAction(stringResource(R.string.tv_play), "genre.play", playKey = true, icon = DulcetIcons.Play,
                                default = true) { play(null, false) }
                            TvAction(stringResource(R.string.tv_shuffle), "genre.shuffle", playKey = true, icon = DulcetIcons.Shuffle,
                                outlined = true) { play(null, true) }
                        }
                    } else null,
                )
                TvConnectionNotices(session)
                if (current != null) TvListStatus(current, "genre", session::retry)
                TvOutcomeLines(outcomeLines, null, "genre.outcome")
                note?.let { TvStatement(it, "genre.note") }
            }
        }
        itemsIndexed(tracks, key = { _, track -> track.rawId }) { position, track ->
            Box(Modifier.onFocusChanged { if (it.hasFocus) focusedRow = position }) {
                TvTrackRow(
                    track,
                    position,
                    playing = track.rawId == playingRawId,
                    onPlay = { play(track.rawId, false) },
                    onUnavailable = { note = resources.getString(SharedR.string.library_plays_on_reconnect) },
                    onFavourite = { session.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)) },
                    tagPrefix = "genre.track",
                    account = account,
                    queue = tvTrackAddition(context, playback, provider, track, null),
                    session = session,
                    library = TvMembershipAction(myLibrary, AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)),
                )
            }
        }
    }
}

/** The genre screen's items before its songs: the header. */
private const val GENRE_HEADER_ITEMS = 1

// ---- Artist ---------------------------------------------------------------------------------------------

@Composable
private fun TvArtistScreen(
    account: SearchAccount,
    session: LibrarySession,
    playback: AndroidPlaybackController?,
    rawId: String,
    navigator: TvNavigator,
    myLibrary: MyLibrarySession? = null,
) {
    val downloads = rememberDownloadStatuses()
    EnterRoute()
    val surface = rememberSurface(session, ARTIST + rawId) { openArtist(rawId) }
    val topSurface = rememberSurface(session, "artistTopSongs:$rawId") { openArtistTopSongs(rawId) }
    val topSongs by topSurface.state.collectAsState()
    val publication by surface.state.collectAsState()
    val observation by session.observation.collectAsState()
    val context = LocalContext.current
    val resources = libraryResources()
    val current = publication
    val artist = current?.header as? AndroidLibraryItem.Artist
    val target = AndroidLibraryEntity(AndroidLibraryEntityKind.Artist, rawId)
    val outcomeLines = rememberOutcomeLines(session, listOf(target))
    // Playing an artist opens each album first; leaving the screen abandons that, so nothing starts
    // playing after the person has gone, and a second press while it runs does nothing.
    var collecting by remember(rawId) { mutableStateOf<AutoCloseable?>(null) }
    var note by remember(rawId) { mutableStateOf<String?>(null) }
    DisposableEffect(rawId) { onDispose { collecting?.close() } }
    val plays = rememberPlaybackBinding(playback)
    fun play(publication: AndroidLibraryPublication, shuffle: Boolean) {
        if (collecting != null) return
        note = null
        var finished = false
        val handle = playArtist(plays, session, account.providerInstanceId, publication, shuffle) { result ->
            finished = true
            collecting = null
            note = when (result) {
                ArtistPlayResult.Cancelled -> null
                ArtistPlayResult.Played -> { showNowPlaying(context); null }
                // Some album holds tracks this device could play once it reconnects.
                ArtistPlayResult.NeedsConnection -> resources.getString(SharedR.string.library_plays_on_reconnect)
                ArtistPlayResult.NothingPlayable -> resources.getString(SharedR.string.library_artist_nothing_playable)
            }
        }
        if (!finished) collecting = handle
    }
    val shown by rememberUpdatedState(publication)
    val albums = current?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Album>()
    val listed = current?.itemsState == AndroidLibraryItemsState.Present
    val albumCount = if (listed) resources.artistAlbumCount(albums.map { it.discographyGroup }) else null
    val grid = rememberLazyGridState()
    val returning = pendingPosition("artist.album.")
    LaunchedEffect(returning, albums.size, topSongs?.items?.size) {
        if (returning != null && returning < albums.size) {
            var position = if (topSongs?.items?.isNotEmpty() == true) 1 else 0
            for (group in listOf("albums", "epsSingles", "compilations", "appearsOn")) {
                val entries = albums.withIndex().filter { it.value.discographyGroup == group }
                if (entries.isNotEmpty()) {
                    position += 1
                    val inside = entries.indexOfFirst { it.index == returning }
                    if (inside >= 0) {
                        if (grid.layoutInfo.visibleItemsInfo.none { it.index == position + inside }) grid.scrollToItem(position + inside)
                        break
                    }
                    position += entries.size
                }
            }
        }
    }
    // The header stands above the grid: focused actions in it must not scroll the cards, and the
    // grid cannot clip it.
    var menu by remember(rawId) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().testTag("artist.surface").semantics { this[LibraryObservation] = observation }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = TV_PAGE_GUTTER).padding(top = TV_PAGE_TOP),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.l), verticalAlignment = Alignment.CenterVertically) {
                TvArtwork(account, artist?.artworkKey, TV_DETAIL_ART, ArtworkEntity.Artist, circle = true)
                Column(Modifier.weight(1f)) {
                    Text(artist?.name.orEmpty(), Modifier.testTag("artist.title"), style = MaterialTheme.typography.displaySmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (albumCount != null) Text(albumCount, Modifier.padding(top = TvSpacing.m),
                        style = tvMetaLineStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (current != null && artist != null) {
                        Spacer(Modifier.height(TvSpacing.xl))
                        TvDetailActions(
                            tag = "artist",
                            playable = listed && albums.isNotEmpty(),
                            page = AndroidPlayingSource(AndroidQueueSource.Artist, artist.rawId),
                            playEnabled = collecting == null,
                            favourite = artist.favourite == true,
                            onFavourite = { session.toggleFavourite(target) },
                            onPlay = { shown?.let { play(it, false) } },
                            onShuffle = { shown?.let { play(it, true) } },
                            onMore = { menu = true },
                        )
                    }
                }
            }
            if (current != null) TvListStatus(current, "artist", session::retry)
            note?.let { TvStatement(it, "artist.note") }
            TvOutcomeLines(outcomeLines, target, "artist.outcome")
            TvConnectionNotices(session)
        }
        if (menu && artist != null) {
            val depth = session.depth.collectAsState().value
            val createStation = LocalTvCreateStation.current
            TvQueueMenu(
                "artist.menu", artist.name,
                buildList {
                    createStation?.let { create ->
                        add(TvQueueChoice(resources.getString(SharedR.string.station_create), "artist.station") { create(rawId, artist.name, null) })
                    }
                    TvMembershipAction(myLibrary, target)?.let { toggle ->
                        add(TvQueueChoice(resources.getString(
                            if (toggle.added) SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library),
                            "artist.library", toggle.toggle))
                    }
                    if (depth != null) {
                        val pinned = session.isPinned(artist)
                        add(TvQueueChoice(resources.getString(if (pinned) SharedR.string.library_unpin else SharedR.string.library_pin),
                            "artist.pin") { session.togglePin(artist) })
                    }
                },
                resources.getString(SharedR.string.queue_cancel),
                artwork = { TvArtwork(account, artist.artworkKey, 64, ArtworkEntity.Artist, circle = true) },
            ) { menu = false }
        }
        LazyVerticalGrid(GridCells.Adaptive(180.dp),
            Modifier.fillMaxWidth().weight(1f),
            state = grid, contentPadding = PaddingValues(start = 56.dp, top = 24.dp, end = 56.dp, bottom = TV_PAGE_BOTTOM),
            horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            val top = topSongs?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Track>()
            if (top.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvArtistSectionHeading(stringResource(SharedR.string.library_top_songs))
                    topSongs?.let { TvListStatus(it, "artist.topSongs", session::retry) }
                    top.take(5).forEachIndexed { index, track ->
                        TvTrackRow(track, index, false, onPlay = {
                            playTracks(plays, account.providerInstanceId, top, track.rawId, artist?.name.orEmpty()) { showNowPlaying(context) }
                        // Songs from several albums: each carries its cover and its rank, as on the phone.
                        }, onUnavailable = {}, tagPrefix = "artist.topSongs",
                            rank = index + 1,
                            account = account,
                            download = downloads[track.rawId],
                            pageArtist = artist?.name,
                            queue = tvTrackAddition(context, playback, account.providerInstanceId, track, null),
                            session = session)
                    }
                }
            }
            for (group in listOf("albums", "epsSingles", "compilations", "appearsOn")) {
                val grouped = albums.withIndex().filter { it.value.discographyGroup == group }
                if (grouped.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    TvArtistSectionHeading(stringResource(tvReleaseGroupTitle(group)),
                        Modifier.testTag("artist.group.$group"))
                }
                itemsIndexed(grouped, key = { _, album -> album.value.rawId }) { _, indexed ->
                    TvContextCard(account, session, playback, indexed.value, "artist.album.${indexed.index}", width = null) { navigator.openAlbum(indexed.value.rawId) }
                }
            }
        }
    }
}

@Composable
private fun TvArtistSectionHeading(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier, style = MaterialTheme.typography.headlineSmall)
}

// ---- Shared pieces --------------------------------------------------------------------------------------


private fun showNowPlaying(context: Context) = context.startActivity(PlaybackIntents.showNowPlaying(context))

/**
 * A card with its cover: an album, an artist, or a track in a home row. One focus target; its title
 * and subtitle sit below the art on the background, so the art is the whole card. [rank], when given,
 * is a large numeral over the art's lower left (Most Played). A long centre press opens [onLongClick]'s
 * context menu — there is no separate options pill.
 */
@Composable
internal fun TvCard(account: SearchAccount, item: AndroidLibraryItem, tag: String, default: Boolean = false,
                   width: Int? = 200, rank: Int? = null, caption: String? = tvItemSubtitle(item), onLongClick: (() -> Unit)? = null,
                   entry: Boolean = false, onClick: () -> Unit) {
    val entity = tvItemArtworkEntity(item)
    val artwork = tvItemArtworkKey(item)
    val artist = item is AndroidLibraryItem.Artist
    val remote = when (item) {
        is AndroidLibraryItem.Album -> AndroidQueueSource.Album
        is AndroidLibraryItem.Artist -> AndroidQueueSource.Artist
        is AndroidLibraryItem.Playlist -> AndroidQueueSource.Playlist
        else -> null
    }
    val play = if (item is AndroidLibraryItem.Genre) Modifier else Modifier.tvPlayItem(remote, item.rawId, item.displayTitle(), onClick)
    val shape = if (artist) CircleShape else RoundedCornerShape(TV_CARD_RADIUS)
    StandardCardContainer(
        modifier = if (width != null) Modifier.width(width.dp) else Modifier.fillMaxWidth(),
        imageCard = { interaction ->
            Card(onClick = onClick, onLongClick = onLongClick, interactionSource = interaction,
                modifier = Modifier.fillMaxWidth().aspectRatio(1f).tvFocus(tag, default, entry = entry).then(play)
                    .semantics { text = AnnotatedString(item.displayTitle()) },
                shape = CardDefaults.shape(shape),
                scale = CardDefaults.scale(focusedScale = TV_CARD_FOCUS_SCALE),
                border = tvCardBorder(shape),
                colors = CardDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Box(Modifier.fillMaxSize()) {
                    // A narrower notice tile still asks for the size a page at rest keeps, so the same cover answers offline.
                    TvArtwork(account, artwork, if (width == TV_NOTICE_SHELF_TILE) TV_SHELF_TILE else width ?: TV_SHELF_TILE, entity,
                        Modifier.fillMaxSize(), rounded = false, circle = artist)
                    if (rank != null) Text(rank.toString(),
                        Modifier.align(Alignment.BottomStart).padding(TvSpacing.s)
                            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.7f), RoundedCornerShape(TV_CONTROL_RADIUS))
                            .padding(horizontal = TvSpacing.m, vertical = TvSpacing.xs),
                        style = MaterialTheme.typography.displaySmall, color = Color.White)
                }
            }
        },
        // The focusable card already carries the name, for a screen reader and for lookups by name;
        // the visible title beside it would say it a second time.
        // The second line rides in the title's slot: tv-material's subtitle slot draws at 60% whatever colour it is given.
        title = {
            val year = if (width == TV_NOTICE_SHELF_TILE && item is AndroidLibraryItem.Album)
                displayReleaseYear(item.year, item.originalReleaseDate) else null
            val captionEnd = year?.takeIf { item is AndroidLibraryItem.Album && !item.artistName.isNullOrBlank() &&
                caption == tvItemSubtitle(item) }?.let { " · $it" }
            TvCardCaption(item.displayTitle(), caption?.removeSuffix(captionEnd.orEmpty()),
                captionEnd = captionEnd, centered = artist, titleModifier = Modifier.clearAndSetSemantics {})
        },
    )
}

@Composable
internal fun tvCardBorder(shape: Shape) = CardDefaults.border(
    focusedBorder = Border(BorderStroke(TV_CARD_FOCUS_BORDER, MaterialTheme.colorScheme.onSurface), shape = shape),
)

@Composable
private fun TvCardCaption(
    title: String,
    caption: String?,
    captionEnd: String? = null,
    centered: Boolean = false,
    titleModifier: Modifier = Modifier,
) {
    val align = if (centered) TextAlign.Center else TextAlign.Start
    val captionStyle = MaterialTheme.typography.bodyMedium
    val captionColor = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(top = TvSpacing.m)) {
        Text(title, Modifier.fillMaxWidth().then(titleModifier), style = MaterialTheme.typography.titleMedium,
            minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = align)
        if (caption != null) {
            Row(Modifier.fillMaxWidth()) {
                Text(caption, Modifier.weight(1f, fill = captionEnd == null), style = captionStyle,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = captionColor, textAlign = align)
                if (captionEnd != null) Text(captionEnd, style = captionStyle, maxLines = 1, color = captionColor)
            }
        }
    }
}

internal fun tvItemArtworkEntity(item: AndroidLibraryItem) = when (item) {
    is AndroidLibraryItem.Artist -> ArtworkEntity.Artist
    is AndroidLibraryItem.Track, is AndroidLibraryItem.Genre -> ArtworkEntity.Song
    is AndroidLibraryItem.Playlist -> ArtworkEntity.Playlist
    else -> ArtworkEntity.Album
}

internal fun tvItemArtworkKey(item: AndroidLibraryItem): String? = when (item) {
    is AndroidLibraryItem.Album -> item.artworkKey
    is AndroidLibraryItem.Artist -> item.artworkKey
    is AndroidLibraryItem.Track -> item.artworkKey
    is AndroidLibraryItem.Playlist -> item.artworkKey
    is AndroidLibraryItem.Genre -> null
}

/** A card's second line, also its options menu's supporting line. */
internal fun tvItemSubtitle(item: AndroidLibraryItem): String? = if (item is AndroidLibraryItem.Album)
    listOfNotNull(item.artistName, displayReleaseYear(item.year, item.originalReleaseDate)).joinToString(" · ").ifEmpty { null }
    else if (item is AndroidLibraryItem.Playlist) item.songCount?.let { "$it songs" }
    else item.subtitle()

@Composable
internal fun TvArtwork(
    account: SearchAccount?,
    key: String?,
    size: Int,
    entity: ArtworkEntity,
    modifier: Modifier = Modifier.size(size.dp),
    rounded: Boolean = true,
    circle: Boolean = false,
) {
    val loaded = account?.let { rememberArtwork(it, key, size * 2) }
    // A server answers an artist with no portrait by sending its own stand-in picture, a pale disc with a
    // star. On a dark TV it is the brightest thing on the page and the star reads as a favourite, so the
    // app's own portrait placeholder stands in for it.
    // Judged from the 24x24 sample taken when the cover decoded, never from the full bitmap on this thread.
    val standIn = entity == ArtworkEntity.Artist && loaded != null && account != null && key != null &&
        ArtworkImages.sample(account, key)?.let { isStandInPortrait(it, stride = 1) } == true
    TvMediaArtwork(if (standIn) null else loaded, entity, modifier,
        if (circle) CircleShape else if (rounded) RoundedCornerShape(TV_CARD_RADIUS) else RectangleShape)
}

/**
 * True when every sampled opaque pixel is bright: the server's stand-in portrait is a pale disc, while a
 * photograph has dark pixels somewhere. [pixels] are ARGB ints, as [ImageBitmap.readPixels] writes them.
 */
internal fun isStandInPortrait(pixels: IntArray, stride: Int = 7): Boolean {
    var opaque = 0
    var index = 0
    while (index < pixels.size) {
        val pixel = pixels[index]
        index += stride
        if ((pixel ushr 24) < 128) continue
        opaque += 1
        val luma = (0.2126 * ((pixel shr 16) and 0xFF) + 0.7152 * ((pixel shr 8) and 0xFF) + 0.0722 * (pixel and 0xFF)) / 255.0
        if (luma < 0.7) return false
    }
    return opaque > 0
}

/**
 * The shared artwork frame in TV's colours: tv-material offers no surface-container roles, so the
 * placeholder sits on its highest surface role, [androidx.tv.material3.ColorScheme.surfaceVariant].
 */
@Composable
internal fun TvMediaArtwork(image: ImageBitmap?, entity: ArtworkEntity, modifier: Modifier, shape: Shape = RoundedCornerShape(TV_CARD_RADIUS)) {
    MediaArtwork(image, entity, if (image != null) stringResource(R.string.tv_player_cover_art) else null, modifier, shape,
        placeholderColor = MaterialTheme.colorScheme.surfaceVariant,
        iconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        glyphFraction = if (entity == ArtworkEntity.Artist) TV_ARTIST_GLYPH_FRACTION else 0.38f)
}

@Composable
internal fun TvAction(
    label: String,
    tag: String,
    description: String? = null,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    default: Boolean = false,
    enabled: Boolean = true,
    outlined: Boolean = false,
    primary: Boolean = false,
    playKey: Boolean = false,
    entry: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
        if (icon != null) Icon(icon, null, Modifier.size(TV_CONTROL_ICON))
        Text(label, Modifier.padding(start = if (icon != null) TvSpacing.s else 0.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val m = modifier.tvFocus(tag, default, entry = entry)
        .tvPlay(onClick.takeIf { enabled && playKey }).semantics { description?.let { contentDescription = it } }
    // tv-material's own indication: a quiet surface at rest, the inverse fill when focused, so the
    // focused control is the only bright one on the screen.
    if (outlined) OutlinedButton(onClick = onClick, enabled = enabled, modifier = m, content = content)
    else Button(onClick = onClick, enabled = enabled, modifier = m,
        colors = if (primary) ButtonDefaults.colors(
            containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
        ) else ButtonDefaults.colors(), content = content)
}

@Composable
internal fun TvStatement(text: String, tag: String) {
    Text(text, Modifier.testTag(tag), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A running time in the phone's words: "1 min" for anything under a minute, "1 hr 5 min" past the hour. Nothing for none. */
@Composable
internal fun tvLongDuration(milliseconds: Long): String? {
    if (milliseconds <= 0) return null
    val minutes = (milliseconds / 60_000).coerceAtLeast(1).toInt()
    return if (minutes < 60) pluralStringResource(R.plurals.tv_minutes, minutes, minutes)
    else stringResource(R.string.tv_duration_hours_minutes, minutes / 60, minutes % 60)
}

/** Most Played's caption, as on the phone: who, and the play count that explains the rank. */
@Composable
internal fun tvRankedCaption(item: AndroidLibraryItem): String? = (item as? AndroidLibraryItem.Album)?.let { album ->
    listOfNotNull(album.artistName, album.playCount?.takeIf { it > 0 }?.let {
        pluralStringResource(R.plurals.tv_play_count, it.toInt(), it)
    }).joinToString(" · ").ifEmpty { null }
}

/** A pinned tile's caption, as on the phone: a page of several kinds says which each is. */
@Composable
internal fun tvPinnedCaption(item: AndroidLibraryItem): String? {
    val kind = when (item) {
        is AndroidLibraryItem.Album -> stringResource(R.string.tv_kind_album)
        is AndroidLibraryItem.Artist -> stringResource(R.string.tv_kind_artist)
        is AndroidLibraryItem.Track -> stringResource(R.string.tv_kind_song)
        is AndroidLibraryItem.Playlist -> stringResource(R.string.tv_kind_playlist)
        else -> null
    }
    val detail = when (item) {
        is AndroidLibraryItem.Album -> item.artistName
        is AndroidLibraryItem.Artist -> item.albumCount?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.tv_album_count, it, it) }
        is AndroidLibraryItem.Track -> item.artistName
        is AndroidLibraryItem.Playlist -> item.songCount?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.tv_track_count, it, it) }
        else -> null
    }
    return listOfNotNull(kind, detail).joinToString(" · ").ifEmpty { null }
}

internal fun clock(milliseconds: Long): String {
    val seconds = (milliseconds / 1000).coerceAtLeast(0)
    return "%d:%02d".format(seconds / 60, seconds % 60)
}
