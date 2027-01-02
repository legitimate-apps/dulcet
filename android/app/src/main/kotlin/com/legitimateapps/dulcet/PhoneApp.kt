package com.legitimateapps.dulcet

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import com.legitimateapps.dulcet.downloads.LocalCanDownload
import com.legitimateapps.dulcet.downloads.rememberCanDownload
import androidx.compose.runtime.LaunchedEffect
import com.legitimateapps.dulcet.join.JoinLink
import com.legitimateapps.dulcet.join.serverInstance
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.legitimateapps.dulcet.library.toTrack
import com.legitimateapps.dulcet.core.AndroidRadioStation
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryPublication
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.core.AndroidQueueInsertion
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.library.canBeQueued
import com.legitimateapps.dulcet.library.queueAlbum
import com.legitimateapps.dulcet.library.queueTrack
import com.legitimateapps.dulcet.library.queueSearchResult
import com.legitimateapps.dulcet.ui.LocalPlayingPage
import com.legitimateapps.dulcet.ui.playingPage
import com.legitimateapps.dulcet.ui.DroppedAdditionsNotice
import com.legitimateapps.dulcet.ui.queueEditRefused
import com.legitimateapps.dulcet.library.ArtistPlayResult
import com.legitimateapps.dulcet.library.LibraryLifecycle
import com.legitimateapps.dulcet.core.DiscoverLibraryRef
import com.legitimateapps.dulcet.library.playableTracks
import com.legitimateapps.dulcet.library.LibraryShuffleState
import com.legitimateapps.dulcet.library.playAlbum
import com.legitimateapps.dulcet.library.playArtist
import com.legitimateapps.dulcet.library.playTracks
import com.legitimateapps.dulcet.library.playPlaylist
import com.legitimateapps.dulcet.library.queuePlaylistTrack
import com.legitimateapps.dulcet.library.hostInForeground
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.rememberServiceHint
import com.legitimateapps.dulcet.library.ServiceHint
import com.legitimateapps.dulcet.library.StreamingServicesOwner
import com.legitimateapps.dulcet.library.LibraryConnectionState
import com.legitimateapps.dulcet.library.isReading
import com.legitimateapps.dulcet.downloads.AndroidDownloads
import com.legitimateapps.dulcet.downloads.rememberDownloadStatuses
import com.legitimateapps.dulcet.library.MyLibraryAvailability
import com.legitimateapps.dulcet.library.MyLibrarySession
import com.legitimateapps.dulcet.library.titledTracks
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.playback.PlayRequest
import com.legitimateapps.dulcet.playback.PlaybackBinding
import com.legitimateapps.dulcet.playback.PlaybackIntents
import com.legitimateapps.dulcet.playback.rememberPlaybackBinding
import com.legitimateapps.dulcet.playback.rememberPlaybackController
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.search.SearchActivation
import com.legitimateapps.dulcet.search.SearchHostDependencies
import com.legitimateapps.dulcet.ui.DulcetIcons
import kotlinx.coroutines.flow.MutableStateFlow

/** Play and show-player requests delivered to the activity by intent. Consumed once each. */
internal class PhonePlaybackRequests {
    val pending = MutableStateFlow<PlayRequest?>(null)
    val show = MutableStateFlow(0)

    fun accept(intent: Intent?) {
        // The launcher activity is exported; the playback alias is not. An explicit intent from
        // another application can name the activity but never the alias, so only the alias counts.
        if (intent?.component?.className != PLAYBACK_ENTRY_ALIAS) return
        val request = PlaybackIntents.playRequest(intent)
        if (request != null) pending.value = request.takeUnless { intent.getBooleanExtra(PlaybackIntents.ALREADY_REQUESTED, false) }
        if (request != null || intent?.action == PlaybackIntents.ACTION_SHOW_NOW_PLAYING) show.value += 1
    }
}

internal const val PLAYBACK_ENTRY_ALIAS = "com.legitimateapps.dulcet.PlaybackEntry"

private enum class PhoneTab { ListenNow, Discover, Search, Library, New, Radio }

private val routeSaver = listSaver<SnapshotStateList<String>, String>({ it.toList() }, { it.toMutableStateList() })
private fun List<String>.toMutableStateList() = mutableStateListOf<String>().also { it.addAll(this) }

/**
 * The phone app once an account exists. Presentation state lives here and in the screens; library
 * data comes from the existing [LibrarySession] read and playback from the service's controller,
 * [playback], null until the service binds. [restoredAccount]: the app opened on the saved
 * account, so device content paints before the automatic reconnect in this process (spec §13.1, CONF-10b);
 * the app's entry passes true.
 */
@Composable
internal fun PhoneApp(
    account: SearchAccount,
    dependencies: SearchHostDependencies,
    requests: PhonePlaybackRequests,
    playback: AndroidPlaybackController? = rememberPlaybackController(),
    restoredAccount: Boolean = false,
    /** The account's My Library; the session's own unless a test seats one. */
    myLibrary: MyLibrarySession? = null,
    streamingOwner: StreamingServicesOwner? = null,
) {
    val context = LocalContext.current
    val preferences = remember { runCatching { context.getSharedPreferences("dulcet.ui", 0) }.getOrNull() }
    var tab by rememberSaveable {
        mutableStateOf(PhoneTab.ListenNow)
    }
    val routes = rememberSaveable(saver = routeSaver) { mutableStateListOf() }
    var playerOpen by rememberSaveable { mutableStateOf(false) }
    var adding by remember { mutableStateOf<PlaylistAddition?>(null) }

    val plays = rememberPlaybackBinding(playback)
    val playbackState by remember(playback) { playback?.state ?: MutableStateFlow(AndroidPlaybackState()) }
        .collectAsStateWithLifecycle()
    val foreground = hostInForeground()
    LaunchedEffect(foreground, account.providerInstanceId) {
        if (foreground) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                com.legitimateapps.dulcet.downloads.AndroidDownloads.controller(context)?.verifyStoredFiles()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Throwable) { }
        }
    }
    com.legitimateapps.dulcet.downloads.DownloadSpaceRecheck(account.providerInstanceId)
    val library = remember(account, streamingOwner) { LibrarySession(context, account, foreground, restoredAccount, streamingOwner) }
    // My Library (spec §29.4): with `dulcetLibrary` advertised, Library is the account's own library
    // over the server's; without it, Library is the server's one list.
    val myLibrarySession = myLibrary ?: library.myLibrary
    val discoverSession = library.discoverWishlist
    val discoverPublication by discoverSession.publication.collectAsState()
    val discoverMemory = remember(discoverSession) { DiscoverBrowseMemory() }
    LaunchedEffect(discoverPublication?.access) {
        // Discover is not a tab. A restored Discover selection resets home.
        if (tab == PhoneTab.Discover) { tab = PhoneTab.ListenNow; routes.clear() }
    }
    val myLibraryPublication by myLibrarySession.state.collectAsState()
    val split = myLibraryPublication?.availability == MyLibraryAvailability.Available
    // The split says the server advertises the extension; bring the device's library up to its.
    LaunchedEffect(split) { if (split) myLibrarySession.refresh() }
    val arrivals = discoverPublication?.wishes.orEmpty().mapNotNull { row ->
        row.wish?.takeIf { it.state == "fulfilled" && it.libraryItem != null }?.let { "${it.id}:${it.revision}" }
    }.toSet()
    val seenArrivals = remember(account) { mutableSetOf<String>() }
    LaunchedEffect(arrivals, split) {
        if (split && seenArrivals.addAll(arrivals)) myLibrarySession.refresh()
    }
    val pending by requests.pending.collectAsState()
    LaunchedEffect(pending) {
        val request = pending ?: return@LaunchedEffect
        requests.pending.value = null
        plays.play(request.provider, request.title) { it.playSong(request.provider, request.rawId, request.title) }
    }
    val showRequests by requests.show.collectAsState()
    LaunchedEffect(showRequests) { if (showRequests > 0) playerOpen = true }
    // Another device's code, read by the phone's own camera: Add a device is on the account's page.
    val joining = LocalJoining.current
    val link = joining?.link?.collectAsState()?.value
    LaunchedEffect(link) {
        if (link !is JoinLink.NewDevice) return@LaunchedEffect
        playerOpen = false
        if (routes.lastOrNull() != "account") routes += "account"
    }

    val provider = account.providerInstanceId
    val libraryName = stringResource(R.string.tab_library)
    val openDiscoverItem: (DiscoverLibraryRef, String) -> Unit = { ref, title ->
        if (ref.providerInstanceId == provider) when (ref.type) {
            "artist" -> routes += "artist:${ref.id}"
            "album" -> routes += "album:${ref.id}"
            "song" -> { plays.play(provider, title) { it.playSong(provider, ref.id, title) }; playerOpen = true }
        }
    }
    val openDiscoverLibrary: (DiscoverLibraryRef) -> Unit = { openDiscoverItem(it, "") }
    val actions = PhoneActions(
        openDiscoverLibrary = openDiscoverLibrary,
        openRoute = { route ->
            val destination = when (route) {
                "new" -> PhoneTab.New
                "library" -> PhoneTab.Library
                "listenNow" -> PhoneTab.ListenNow
                "search" -> PhoneTab.Search
                else -> null
            }
            if (destination != null) { tab = destination; routes.clear() } else routes += route
        },
        openAlbum = { routes += "album:$it" },
        openArtist = { routes += "artist:$it" },
        openDownloadedAlbum = { routes += "downloadedAlbum:$it" },
        openDownloadedArtist = { routes += "downloadedArtist:$it" },
        back = { if (routes.isNotEmpty()) routes.removeAt(routes.lastIndex) },
        playAlbum = { album, start, shuffle -> playAlbumFrom(plays, provider, album, start, shuffle) },
        playArtist = { artist, shuffle, done -> playArtist(plays, library, provider, artist, shuffle, done) },
        // Up Next rows take their titles from albums already on screen, every titled track whether or
        // not it can play right now; no request is made for them.
        rememberAlbum = { album -> playback?.rememberTracks(album.titledTracks(provider)) },
        // The player opens at once; it covers the page only once the service is bound to play.
        playTracks = { items, rawId, source ->
            if (playTracks(plays, provider, items, rawId, source)) playerOpen = true
        },
        openPlaylist = { routes += "playlist:$it" },
        openPlaylistFolder = { routes += "playlistFolder:$it" },
        followPlaylist = { local, server ->
            val index = routes.lastIndexOf("playlist:$local")
            if (index >= 0) routes[index] = "playlist:$server"
        },
        playPlaylist = { playlist, position, shuffle ->
            if (playPlaylist(plays, provider, playlist, position, shuffle)) playerOpen = true
        },
        addToPlaylist = { adding = it },
        // A refused addition is said, as the Apple shells say it, rather than silently not happening.
        queueAlbum = { album, insertion ->
            if (!queueAlbum(playback, provider, album, insertion)) queueEditRefused(context)
        },
        queueTrack = { track, insertion, album ->
            if (!queueTrack(playback, provider, track, insertion, libraryName, album)) queueEditRefused(context)
        },
        queuePlaylistTrack = { track, playlist, insertion ->
            if (!queuePlaylistTrack(playback, provider, track, playlist, insertion)) queueEditRefused(context)
        },
        openGenre = { routes += "genre:$it" },
        shuffleAll = { shuffle, title -> shuffle.start(plays, provider, title) { playerOpen = true } },
        playTracksFrom = { items, rawId, source, shuffle ->
            if (playTracks(plays, provider, items, rawId, source, shuffle)) playerOpen = true
        },
        queueEditing = playback != null,
    )
    // A restored Up Next row with no title takes it from what this device has seen, as it did from the
    // whole-library mirror: a seen-cache read, never a request.
    val untitled = remember(playbackState.queue) {
        playbackState.queue.map { it.track }.filter { it.title.isBlank() }.map { it.rawId }.distinct()
    }
    LaunchedEffect(playback, library, untitled) {
        val controller = playback ?: return@LaunchedEffect
        if (untitled.isNotEmpty()) library.seenTracks(untitled) { tracks -> controller.rememberTracks(tracks) }
    }
    val playingRawId = playbackState.queue.getOrNull(playbackState.currentIndex ?: -1)?.track?.rawId
    // Search lives above the pages, so Back from a result's page returns to the query and results.
    val searchPresenter = rememberSearchPresenter(account, dependencies)
    val searchActivation = remember(context, plays) {
        SearchActivation(context, openAlbum = { routes += "album:$it" }, openArtist = { routes += "artist:$it" }, playback = plays)
    }

    val playDiscoverLibrary: (DiscoverLibraryRef, String, Boolean) -> Unit = { ref, title, onlyDownloaded ->
        if (ref.providerInstanceId == provider && ref.type == "album") plays.prepare(provider, title) {
            val publication = library.albumsForPlayback(listOf(ref.id)).firstOrNull() ?: return@prepare null
            val album = publication.header as? AndroidLibraryItem.Album ?: return@prepare null
            val connection = library.connection.value
            val offline = connection is LibraryConnectionState.Offline ||
                (connection as? LibraryConnectionState.Failed)?.error.refusesSignIn
            val playable = if (onlyDownloaded || offline) publication.copy(items = publication.items.filter {
                (it as? AndroidLibraryItem.Track)?.playability == AndroidLibraryPlayability.Downloaded
            }) else publication
            val tracks = playable.playableTracks(provider)
            if (tracks.isEmpty()) return@prepare null
            return@prepare { controller ->
                controller.playQueue(tracks, 0, AndroidQueueSource.Album, album.title, album.rawId)
                playerOpen = true
            }
        }
    }
    val openDiscoverArtist: (String) -> Unit = { routes += "discoverArtist:$it" }
    val openDiscoverAlbum: (String) -> Unit = { routes += "discoverAlbum:$it" }
    var playlistEditing by remember { mutableStateOf(false) }
    val connected by library.connection.collectAsState()
    // A station is made on the server as it plays: without one there is nothing to start.
    val createStation = StationMaker(provider) { artist, title, first ->
        startStation(context, library.radio, AndroidRadioStation.ofArtist(artist, title), plays, first)
    }.takeIf { connected.isReading }
    val goTo: (String) -> Unit = { page -> playerOpen = false; if (routes.lastOrNull() != page) routes += page }
    val hint = rememberServiceHint(library.streamingServices, preferences, provider, playbackState, connected is LibraryConnectionState.Online, playback)
    var sharedAlbum by rememberSaveable { mutableStateOf<String?>(null) }
    var sharedTrack by rememberSaveable { mutableStateOf<String?>(null) }
    joining?.song?.let { song ->
        OpenSongLink(song, account, dependencies, library, actions, close = { joining.song = null }) { page, track ->
            joining.song = null
            sharedAlbum = page
            sharedTrack = track
            goTo(page)
        }
    }
    LaunchedEffect(routes.lastOrNull(), joining?.song) {
        if (routes.lastOrNull() != sharedAlbum || joining?.song != null) sharedTrack = null
    }
    var confirmAccount by remember(library) { mutableStateOf<String?>(null) }
    var otherPerson by remember(provider) { mutableStateOf<String?>(null) }
    LaunchedEffect(link, hint, provider) {
        val services = link as? JoinLink.Services ?: return@LaunchedEffect
        val here = serverInstance(context, provider)
        if (services.server != null && services.server == here) {
            val session = library.streamingServices
            confirmAccount = null
            otherPerson = null
            if (session.state.value.person == null) session.refreshed()
            when {
                services.person == null -> confirmAccount = session.state.value.personName ?: account.username
                services.person == session.state.value.person -> {
                    session.opened()
                    hint.connecting = true
                }
                session.state.value.person == null -> goTo("account")
                else -> otherPerson = services.personName ?: services.person
            }
        } else goTo("account")
        joining?.link?.value = null
    }
    confirmAccount?.let { name ->
        AlertDialog(onDismissRequest = { confirmAccount = null },
            title = { Text(stringResource(SharedR.string.streaming_confirm_account, name)) },
            confirmButton = { TextButton({ confirmAccount = null; hint.connecting = true }) { Text(stringResource(R.string.streaming_continue)) } },
            dismissButton = { TextButton({ confirmAccount = null }) { Text(stringResource(R.string.cancel)) } })
    }
    otherPerson?.let { name ->
        AlertDialog(onDismissRequest = { otherPerson = null },
            title = { Text(stringResource(SharedR.string.streaming_tv_person, name)) },
            text = { Text(stringResource(SharedR.string.streaming_tv_sign_in, name)) },
            confirmButton = { TextButton({ otherPerson = null }) { Text(stringResource(R.string.playlist_edit_close)) } })
    }
    PhoneFrame(account, playbackState, playback, playerOpen, { playerOpen = it },
        places = PlayerPlaces({ goTo("album:$it") }, { goTo("artist:$it") }, createStation),
        back = if (routes.isNotEmpty()) { { routes.removeAt(routes.lastIndex) } } else null, library = library, hint = hint, hideBottomBar = playlistEditing || routes.lastOrNull() == "account", tabs = {
        NavigationBar {
            NavigationBarItem(
                selected = tab == PhoneTab.ListenNow,
                onClick = { tab = PhoneTab.ListenNow; routes.clear(); saveTab(preferences, PhoneTab.ListenNow) },
                icon = { Icon(DulcetIcons.Home, null) },
                label = { PhoneNavigationLabel(stringResource(R.string.tab_home)) },
                colors = phoneNavigationColors(),
                modifier = Modifier.testTag("listenNow.open"),
            )
            NavigationBarItem(
                selected = tab == PhoneTab.New,
                onClick = { tab = PhoneTab.New; routes.clear(); saveTab(preferences, PhoneTab.New) },
                icon = { Icon(DulcetIcons.Browse, null) },
                label = { PhoneNavigationLabel(stringResource(R.string.tab_new)) },
                colors = phoneNavigationColors(),
                modifier = Modifier.testTag("new.open"),
            )
            NavigationBarItem(
                selected = tab == PhoneTab.Radio,
                onClick = { tab = PhoneTab.Radio; routes.clear(); saveTab(preferences, PhoneTab.Radio) },
                icon = { Icon(DulcetIcons.Radio, null) },
                label = { PhoneNavigationLabel(stringResource(R.string.tab_radio)) },
                colors = phoneNavigationColors(),
                modifier = Modifier.testTag("radio.open"),
            )
            NavigationBarItem(
                selected = tab == PhoneTab.Library,
                onClick = { tab = PhoneTab.Library; routes.clear(); saveTab(preferences, PhoneTab.Library) },
                icon = { Icon(DulcetIcons.LibraryMusic, null) },
                label = { PhoneNavigationLabel(stringResource(R.string.tab_library)) },
                colors = phoneNavigationColors(),
                modifier = Modifier.testTag("library.open"),
            )
            NavigationBarItem(
                selected = tab == PhoneTab.Search,
                onClick = { tab = PhoneTab.Search; routes.clear(); saveTab(preferences, PhoneTab.Search) },
                icon = { Icon(DulcetIcons.Search, null) },
                label = { PhoneNavigationLabel(stringResource(R.string.tab_search)) },
                colors = phoneNavigationColors(),
                modifier = Modifier.testTag("search.open"),
            )
        }
    }) {
        val route = routes.lastOrNull()
        // The library's own state — which view, how far scrolled — is kept while a page is pushed
        // over it, so Back from a playlist returns to the playlists, not to the home rows.
        val saved = rememberSaveableStateHolder()
        CompositionLocalProvider(LocalCanDownload provides rememberCanDownload(account.providerInstanceId),
            LocalOpenAccount provides { routes += "account" }, LocalPlaylistEditing provides { playlistEditing = it },
            LocalCreateStation provides createStation,
            LocalShareCount provides rememberShareCount(library),
            LocalDiscoverItem provides openDiscoverItem,
            LocalPlayingPage provides playingPage(playbackState, playback)) {
        when {
            route in LibraryRouteIds -> saved.SaveableStateProvider(route!!) {
                LibraryRoutePage(route, account, library, actions, playingRawId, myLibrarySession.takeIf { split })
            }
            route == "account" -> saved.SaveableStateProvider(route) { AccountPage(back = actions.back, services = library.streamingServices, account = account) }
            route?.startsWith("discoverShelf:") == true -> saved.SaveableStateProvider(route) {
                PhoneDiscoverShelf(discoverSession, route.removePrefix("discoverShelf:"), actions, discoverMemory)
            }
            route?.startsWith("discoverPlaylist:") == true -> saved.SaveableStateProvider(route) {
                val downloads = rememberDownloadStatuses()
                val connection by library.connection.collectAsState()
                val restricted = connection is LibraryConnectionState.Offline ||
                    (connection as? LibraryConnectionState.Failed)?.error.refusesSignIn
                PhoneDiscoverPlaylist(discoverSession, route.removePrefix("discoverPlaylist:"), actions, discoverMemory,
                    downloadedOnly = restricted,
                    isDownloaded = { ref -> ref.providerInstanceId == provider && (downloads[ref.id]?.playsOffline == true ||
                        // Kept by streaming: it plays here as well.
                        AndroidDownloads.existingController(provider)?.isLocallyPlayable(ref.id) == true) },
                    playMatches = { title, items, shuffle ->
                        val tracks = items.mapNotNull { item ->
                            shelfLibraryRoute(item, provider)?.takeIf { it.type == "song" }?.let { ref ->
                                AndroidTrack(provider, ref.id, item.title, item.artist)
                            }
                        }
                        if (tracks.isNotEmpty()) plays.play(provider, if (shuffle) title else tracks.first().title) { controller ->
                            controller.playQueue(tracks, 0, AndroidQueueSource.Library, title, shuffle = shuffle)
                            playerOpen = true
                        }
                    })
            }
            route == "wishlist" || route?.startsWith("wishlist:") == true -> PhoneWishlist(discoverSession, openDiscoverLibrary, actions.back,
                initialRowKey = route?.takeIf { it.startsWith("wishlist:") }?.removePrefix("wishlist:"))
            route?.startsWith("discoverArtist:") == true -> PhoneDiscoverArtist(discoverSession,
                route.removePrefix("discoverArtist:"), openDiscoverLibrary, openDiscoverAlbum, actions.back)
            route?.startsWith("discoverAlbum:") == true -> PhoneDiscoverAlbum(discoverSession,
                route.removePrefix("discoverAlbum:"), openDiscoverLibrary, actions.back, playDiscoverLibrary, openDiscoverArtist,
                PhoneAlbumLibrary(library, actions, playingRawId, myLibrarySession.takeIf { split }))
            route?.startsWith("album:") == true ->
                AlbumScreen(account, library, route.removePrefix("album:"), playingRawId, actions,
                    myLibrary = myLibrarySession.takeIf { split }, revealTrack = sharedTrack.takeIf { route == sharedAlbum })
            route?.startsWith("downloadedAlbum:") == true ->
                AlbumScreen(account, library, route.removePrefix("downloadedAlbum:"), playingRawId, actions,
                    myLibrary = myLibrarySession.takeIf { split }, downloadedOnly = true)
            route?.startsWith("artist:") == true ->
                ArtistScreen(account, library, route.removePrefix("artist:"), actions,
                    myLibrary = myLibrarySession.takeIf { split })
            route?.startsWith("downloadedArtist:") == true ->
                ArtistScreen(account, library, route.removePrefix("downloadedArtist:"), actions,
                    myLibrary = myLibrarySession.takeIf { split }, playingRawId = playingRawId, downloadedOnly = true)
            route?.startsWith("genre:") == true ->
                GenreScreen(account, library, route.removePrefix("genre:"), playingRawId, actions,
                    myLibrary = myLibrarySession.takeIf { split })
            route?.startsWith("playlistFolder:") == true -> saved.SaveableStateProvider(route) {
                PlaylistFolderPage(account, library, route.removePrefix("playlistFolder:"), actions)
            }
            route?.startsWith("playlist:") == true ->
                PlaylistScreen(account, library, route.removePrefix("playlist:"), playingRawId, actions, myLibrarySession.takeIf { split })
            tab == PhoneTab.ListenNow -> saved.SaveableStateProvider("listenNow") { PhoneListenNow(account, library, actions, playbackState, playback, myLibrary = myLibrarySession.takeIf { split }) }
            tab == PhoneTab.Library && split -> saved.SaveableStateProvider("mylibrary") {
                MyLibraryHome(account, library, myLibrarySession, actions,
                    wishlist = { PhoneWishlistEntry(discoverSession) { routes += "wishlist" } })
            }
            tab == PhoneTab.Library -> saved.SaveableStateProvider("library") { LibraryHome(account, library, actions, playingRawId,
                wishlist = { PhoneWishlistEntry(discoverSession) { routes += "wishlist" } }) }
            tab == PhoneTab.New -> saved.SaveableStateProvider("new") {
                PhoneListenNow(account, library, actions, playbackState, playback, ShelfPage.New, myLibrarySession.takeIf { split })
            }
            tab == PhoneTab.Radio -> saved.SaveableStateProvider("radio") { PhoneRadio(account, library, playbackState, plays, playback) }
            else -> saved.SaveableStateProvider("search") { 
                MobileSearchScreen(searchPresenter, searchActivation::activate, account, { result ->
                plays.play(result.id.providerInstanceId, result.title) { it.playSong(result.id.providerInstanceId, result.id.rawId, result.title) }
            }, (if (playback != null) { result, insertion ->
                if (!queueSearchResult(playback, provider, result, insertion, libraryName)) queueEditRefused(context)
            } else null), myLibrary = myLibrarySession.takeIf { split }, elsewhere = remember(discoverSession) {
                    PhoneSearchElsewhere(discoverSession, openDiscoverArtist, openDiscoverAlbum)
                }.takeIf { discoverPublication?.access?.requestsAvailable == true },
                    places = SearchedSongPlaces(actions.addToPlaylist, actions.openAlbum, actions.openArtist, library)) }
        }
        }
    }
    // One session for every tab and detail page, started with the activity. The search tab's
    // presenter uses the same process reader, so it follows the same reachability. The scaffold
    // composes its content during layout, after this effect has run, so on the phone start() — and
    // its reconnect's first request — comes before the screens open their windows; each window still
    // paints from the cache before its own read is issued.
    adding?.let { addition -> AddToPlaylistSheet(account, library, addition) { adding = null } }
    DroppedAdditionsNotice(playback, playbackState.droppedAdditions, playbackState.queueConfirmation)
    LibraryLifecycle(library)
}

/**
 * The phone's frame: the page above the now-playing bar and the tabs, the full player over all of
 * them while [playerOpen] and there is playback to show, and the skip notice (spec §12.12 rule 5)
 * on whichever is in front. Back closes the player while it covers the page, and otherwise goes
 * [back] on the page, when the page has somewhere to go back to.
 */
@Composable
internal fun PhoneFrame(
    account: SearchAccount,
    playbackState: AndroidPlaybackState,
    playback: AndroidPlaybackController?,
    playerOpen: Boolean,
    setPlayerOpen: (Boolean) -> Unit,
    back: (() -> Unit)? = null,
    library: LibrarySession? = null,
    hideBottomBar: Boolean = false,
    places: PlayerPlaces? = null,
    hint: ServiceHint? = null,
    tabs: @Composable () -> Unit,
    page: @Composable () -> Unit,
) {
    // The player covers the page only when it is asked open and there is playback to show; a flag
    // left open with none covers nothing, so Back must not be spent closing it.
    val covered = playerOpen && playback != null
    // At most one of these is enabled at a time, so which one Back reaches does not depend on the
    // order they are registered in (the later registration wins). The `!covered` guard is that
    // independence: with it, swapping the two lines changes nothing.
    BackHandler(enabled = !covered && back != null) { back?.invoke() }
    BackHandler(enabled = covered) { setPlayerOpen(false) }
    // The player is in front from the moment it is asked open until its exit slide has finished.
    val player = remember { MutableTransitionState(covered) }.apply { targetState = covered }
    val inFront = player.currentState || player.targetState
    CompositionLocalProvider(LocalServiceHint provides hint) { Box(Modifier.fillMaxSize()) {
        Scaffold(
            // While the full player covers them -- entering, open, or sliding away -- a screen
            // reader must reach nothing of the page, the now-playing bar or the tabs, so there is
            // never a second layer to reach: an accessibility action bypasses touch hit testing,
            // and a hidden row it reached would start a queue the person cannot see.
            modifier = if (inFront) Modifier.clearAndSetSemantics {} else Modifier,
            contentWindowInsets = WindowInsets(0),
            bottomBar = {
                if (!hideBottomBar) Column {
                    if (playbackState.hasSession) ServiceHintAbovePlayer(account)
                    if (playbackState.hasSession || playbackState.playWhenReady)
                        MiniPlayer(account, playbackState, playback) { setPlayerOpen(true) }
                    tabs()
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                page()
                // Inside the content region, so it ends above the now-playing bar and the tabs and
                // never covers them; the full player shows it itself while it is open.
                PhoneSkipNotice(playbackState, visible = !covered)
            }
        }
        AnimatedVisibility(
            visibleState = player,
            enter = slideInVertically { it },
            exit = slideOutVertically { it },
        ) {
            if (playback != null) NowPlayingScreen(account, playbackState, playback, library, places) { setPlayerOpen(false) }
        }
        if (hint != null && library != null) ServiceHintServices(hint, library.streamingServices, account)
    } }
}

private fun saveTab(preferences: android.content.SharedPreferences?, tab: PhoneTab) {
    runCatching { preferences?.edit()?.putString("tab", tab.name)?.apply() }
}

internal val LocalPlaylistEditing = androidx.compose.runtime.staticCompositionLocalOf<(Boolean) -> Unit> { {} }

private val LocalDiscoverItem = androidx.compose.runtime.staticCompositionLocalOf<((DiscoverLibraryRef, String) -> Unit)?> { null }

@Composable
internal fun titledLibraryAction(open: (DiscoverLibraryRef) -> Unit, title: String): (DiscoverLibraryRef) -> Unit {
    val item = LocalDiscoverItem.current ?: return open
    return { ref -> if (ref.type == "song") item(ref, title) else open(ref) }
}

/** Starts the station of an artist, by the artist's id and the station's name; a song given with it plays first. */
internal class StationMaker(val provider: String, private val start: (String, String, AndroidTrack?) -> Unit) {
    operator fun invoke(artistRawId: String, title: String, first: AndroidTrack?) = start(artistRawId, title, first)
}

/** Null without a connection: a station is made on the server as it plays. */
internal val LocalCreateStation = androidx.compose.runtime.staticCompositionLocalOf<StationMaker?> { null }

internal val NoPhoneRoute: (String) -> Unit = {}

internal data class PhoneActions(
    val openAlbum: (String) -> Unit,
    val openArtist: (String) -> Unit,
    val back: () -> Unit,
    /** An album publication and the index of a row in its items. */
    val playAlbum: (AndroidLibraryPublication, Int, Boolean) -> Unit,
    /**
     * An artist publication: every album's playable tracks, in the artist's album order. The last
     * argument hears how it ended; the returned handle abandons the albums still opening.
     */
    val playArtist: (AndroidLibraryPublication, Boolean, (ArtistPlayResult) -> Unit) -> AutoCloseable?,
    val rememberAlbum: (AndroidLibraryPublication) -> Unit = {},
    /** A list's playable tracks queued from the one with the id, as a library queue with the name. */
    val playTracks: (List<AndroidLibraryItem>, String, String) -> Unit = { _, _, _ -> },
    val openPlaylist: (String) -> Unit = {},
    /** Something Discover found on this server. */
    val openDiscoverLibrary: (DiscoverLibraryRef) -> Unit = {},
    val openPlaylistFolder: (String) -> Unit = {},
    /** A playlist page open on a local id follows the playlist to the server's id once it is made. */
    val followPlaylist: (String, String) -> Unit = { _, _ -> },
    /** A playlist publication, the index of an entry in its items, and shuffle. */
    val playPlaylist: (AndroidLibraryPublication, Int, Boolean) -> Unit = { _, _, _ -> },
    /** Opens "Add to playlist" for songs or an album. */
    val addToPlaylist: (PlaylistAddition) -> Unit = {},
    /** Play Next or Add to Queue for an album publication's playable tracks (spec §14.1). */
    val queueAlbum: (AndroidLibraryPublication, AndroidQueueInsertion) -> Unit = { _, _ -> },
    /** Play Next or Add to Queue for one track, shown on the album given, if any. */
    val queueTrack: (AndroidLibraryItem.Track, AndroidQueueInsertion, AndroidLibraryItem.Album?) -> Unit = { _, _, _ -> },
    /** A playlist entry inserted next or later retains its real playlist source. */
    val queuePlaylistTrack: (AndroidLibraryItem.Track, AndroidLibraryItem.Playlist, AndroidQueueInsertion) -> Unit = { _, _, _ -> },
    /** Opens a genre's songs, by the genre's name. */
    val openGenre: (String) -> Unit = {},
    /**
     * A list's playable tracks queued from the one with the id — from the first when it is null — as a
     * library queue with the name, shuffled or not: a genre's Play, Shuffle and rows.
     */
    val playTracksFrom: (List<AndroidLibraryItem>, String?, String, Boolean) -> Unit = { _, _, _, _ -> },
    /**
     * Whether queue editing is available: the playback service is bound. Play Next and Add to Queue
     * are hidden rather than shown and refused while it is not (spec §14.1).
     */
    val queueEditing: Boolean = true,
    val openRoute: (String) -> Unit = NoPhoneRoute,
    val shuffleAll: (LibraryShuffleState, String) -> Unit = { _, _ -> },
    val openDownloadedAlbum: (String) -> Unit = openAlbum,
    val openDownloadedArtist: (String) -> Unit = openArtist,
) {
    fun playlistTrackQueue(track: AndroidLibraryItem.Track, playlist: AndroidLibraryItem.Playlist?): TrackQueue? =
        if (!queueEditing || !track.canBeQueued() || playlist == null) null
        else TrackQueue({ queuePlaylistTrack(track, playlist, AndroidQueueInsertion.PlayNext) },
            { queuePlaylistTrack(track, playlist, AndroidQueueInsertion.AddToQueue) })

    /** A row's Play Next and Add to Queue, or null for a track that cannot be queued now. */
    fun trackQueue(track: AndroidLibraryItem.Track, album: AndroidLibraryItem.Album?): TrackQueue? =
        if (!queueEditing || !track.canBeQueued()) null
        else TrackQueue({ queueTrack(track, AndroidQueueInsertion.PlayNext, album) },
            { queueTrack(track, AndroidQueueInsertion.AddToQueue, album) })
}

/** [position] indexes the album's rows; the queue skips rows with no metadata to play. */
private fun playAlbumFrom(
    playback: PlaybackBinding,
    provider: String,
    publication: AndroidLibraryPublication,
    position: Int,
    shuffle: Boolean,
) {
    val rawId = (publication.items.getOrNull(position) as? AndroidLibraryItem.Track)?.rawId
    playAlbum(playback, provider, publication, rawId, shuffle)
}
