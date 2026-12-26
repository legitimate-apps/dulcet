package com.legitimateapps.dulcet.tv

import com.legitimateapps.dulcet.playback.playFromApp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.tv.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.library.*
import com.legitimateapps.dulcet.playback.*
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.ui.androidTitle
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.ArtworkEntity

@Composable
internal fun TvListenNow(account: SearchAccount, session: LibrarySession, playback: AndroidPlaybackController?, navigator: TvNavigator) {
    EnterRoute()
    val plays = rememberPlaybackBinding(playback)
    val state by remember(playback) { playback?.state ?: kotlinx.coroutines.flow.MutableStateFlow(AndroidPlaybackState()) }.collectAsState()
    val context = LocalContext.current
    val shelves = ListenNowShelf.home.associateWith { shelf -> rememberSurface(session, shelf) { openListenNow(shelf) } }
    val publications = shelves.mapValues { it.value.state.collectAsState().value }
    val connection by session.connection.collectAsState()
    // A refresh that failed leaves the shelf's old items on screen with Cached(Failed): the server went away
    // mid-use while the platform still reports a network. That is a failure too, said once for the page.
    val firstFailure = ListenNowShelf.home.firstOrNull { publications[it]?.tvReadFailed() == true }
    // A shelf with nothing in it is a bare heading over blank space.
    fun shelfShown(shelf: ListenNowShelf): Boolean {
        val current = publications[shelf]
        return current == null || current.items.isNotEmpty() || current.freshness == AndroidLibraryFreshness.Loading
    }
    val nothingToShow = connection.hasConnectionNotice() && ListenNowShelf.home.none(::shelfShown)
    val tile = tvShelfTile(session, account, readFailed = firstFailure != null)
    // A song that plays needs no Resume; Now Playing on the bar leads to it.
    val resumable = state.hasSession && !state.playWhenReady && playback != null && state.title.isNotEmpty()
    val firstShelf = ListenNowShelf.home.firstOrNull { publications[it]?.items?.isNotEmpty() == true }
    var menu by remember { mutableStateOf(false) }
    if (menu) TvQueueMenu("listenNow.menu", "Home",
        listOf(TvQueueChoice("Refresh", "listenNow.refresh", session::refresh)), "Cancel") { menu = false }
    TvLibraryPageFrame(
        session, account,
        failedRead = firstFailure?.let { shelf -> "listenNow.${shelf.wireName}" to checkNotNull(publications[shelf]) },
    ) {
        val list = rememberLazyListState()
        val pending = LocalTvRouteFocus.current?.pending
        val shelfIndex = ListenNowShelf.home.indexOfFirst { pending?.startsWith("listenNow.${it.wireName}.") == true }
        list.restoreItem(shelfIndex.takeIf { it >= 0 && !nothingToShow }?.plus(if (resumable) 2 else 1))
        LazyColumn(Modifier.fillMaxSize().testTag("listenNow.surface"), state = list, contentPadding = tvPagePadding()) {
            item {
                Row(Modifier.fillMaxWidth().padding(bottom = TvSpacing.l).testTag("listenNow.titleRow"), verticalAlignment = Alignment.CenterVertically) {
                    Text("Home", style = MaterialTheme.typography.displaySmall, modifier = Modifier.weight(1f))
                    IconButton(onClick = { menu = true }, modifier = Modifier.tvFocus("listenNow.more")) {
                        Icon(DulcetIcons.MoreVert, "More options")
                    }
                }
            }
            if (resumable) item {
                Row(Modifier.fillMaxWidth().padding(bottom = TvSpacing.xl), horizontalArrangement = Arrangement.spacedBy(TvSpacing.xl),
                    verticalAlignment = Alignment.CenterVertically) {
                    TvArtwork(account, state.artworkKey, 120, ArtworkEntity.Song)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TvSpacing.s)) {
                        Text("Continue listening", style = MaterialTheme.typography.headlineSmall)
                        Text(state.title, style = MaterialTheme.typography.titleLarge, maxLines = 2)
                        state.artist?.let { Text(it, style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        val duration = state.durationMilliseconds
                        if (duration != null && duration > 0) {
                            Box(Modifier.fillMaxWidth().height(4.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
                                Box(Modifier.fillMaxWidth((state.positionMilliseconds.toFloat() / duration).coerceIn(0f, 1f))
                                    .fillMaxHeight().background(MaterialTheme.colorScheme.primary))
                            }
                        }
                        TvAction("Resume", "listenNow.resume", icon = DulcetIcons.Play, playKey = true, entry = true) { playback.playFromApp() }
                    }
                }
            }
            if (nothingToShow) item { TvNothingSaved("listenNow.nothingSaved") }
            items(ListenNowShelf.home, key = { it.wireName }) { shelf ->
                val current = publications[shelf]
                val shelfTitle = shelf.androidTitle()
                val shown by rememberUpdatedState(current)
                if (shelfShown(shelf)) {
                    Column(Modifier.fillMaxWidth().testTag("listenNow.${shelf.wireName}").padding(bottom = TvSpacing.xl),
                        verticalArrangement = Arrangement.spacedBy(TvSpacing.s)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(shelfTitle, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                            if (shelf == ListenNowShelf.Recent || shelf == ListenNowShelf.Newest) {
                                TvAction("See all", "listenNow.${shelf.wireName}.seeAll", outlined = true) {
                                    navigator.open(if (shelf == ListenNowShelf.Recent) ROUTE_RECENTLY_PLAYED else ROUTE_RECENTLY_ADDED)
                                }
                            }
                        }
                        if (current == null || current.items.isEmpty() && current.freshness == AndroidLibraryFreshness.Loading) {
                            TvShelfSkeleton("listenNow.${shelf.wireName}.loading")
                        } else {
                            if (current.freshness == AndroidLibraryFreshness.Loading) {
                                TvListStatus(current, "listenNow.${shelf.wireName}", session::retry)
                            }
                            LazyRow(Modifier.tvBleed(TV_PAGE_GUTTER, TV_PAGE_GUTTER), state = rememberTvShelf("listenNow.${shelf.wireName}.item.", current.items.firstOrNull()?.rawId, current.items.size), horizontalArrangement = Arrangement.spacedBy(20.dp),
                                contentPadding = PaddingValues(start = TV_PAGE_GUTTER, top = 20.dp, end = TV_PAGE_GUTTER, bottom = 20.dp)) {
                                itemsIndexed(current.items, key = { _, item -> item::class.simpleName + item.rawId }) { position, item ->
                                    // Keep the remote on Home's tab until the person moves down. Several
                                    // shelves can arrive together; none may steal focus from the bar.
                                    TvContextCard(account, session, playback, item, "listenNow.${shelf.wireName}.item.$position",
                                        entry = !resumable && shelf == firstShelf && position == 0, width = tile) {
                                        when (item) {
                                            is AndroidLibraryItem.Album -> navigator.openAlbum(item.rawId)
                                            is AndroidLibraryItem.Track -> playTracks(plays, account.providerInstanceId, shown?.items.orEmpty(), item.rawId, shelfTitle) {
                                                context.startActivity(PlaybackIntents.showNowPlaying(context))
                                            }
                                            is AndroidLibraryItem.Playlist -> navigator.open("playlist:${item.rawId}")
                                            else -> Unit
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
