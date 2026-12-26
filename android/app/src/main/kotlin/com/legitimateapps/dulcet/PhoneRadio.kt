package com.legitimateapps.dulcet

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.AndroidRadioSection
import com.legitimateapps.dulcet.core.AndroidRadioStation
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.library.LibraryConnectionState
import com.legitimateapps.dulcet.library.isReading
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.library.LibrarySubject
import com.legitimateapps.dulcet.library.RadioSession
import com.legitimateapps.dulcet.library.RadioStartFailure
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.library.unavailableLine
import com.legitimateapps.dulcet.library.connectionLine
import com.legitimateapps.dulcet.core.AndroidLibraryUnavailableReason
import com.legitimateapps.dulcet.playback.PlaybackBinding
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.rememberRailState
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.library.libraryResources
import com.legitimateapps.dulcet.ui.StationLook
import com.legitimateapps.dulcet.ui.rememberArtwork
import com.legitimateapps.dulcet.ui.stationNameStyle
import kotlin.math.PI
import kotlin.math.roundToInt

/** The section drawn as rows below the shelves. */
private const val MORE_GENRES = "moreGenres"

/** Not a server's station: Discovery's place on the page while there is none. */
private const val DISCOVERY_PLACE = "place:discovery"

/** [sections] with Discovery's place, where a streaming service could be connected or its first songs are still looked for. */
@Composable
private fun withDiscovery(sections: List<AndroidRadioSection>, services: StreamingServicesSession.State): List<AndroidRadioSection> {
    val title = stringResource(R.string.radio_discovery)
    val yours = stringResource(R.string.radio_made_for_you)
    if (sections.isEmpty() || services.available.isEmpty() || services.connections.isNotEmpty() && !services.arriving ||
        sections.any { section -> section.stations.any { it.kind == "discovery" } }) return sections
    val place = AndroidRadioStation(id = DISCOVERY_PLACE, title = title, kind = "discovery", source = "")
    val first = sections.first()
    if (first.id != "yours") return listOf(AndroidRadioSection("yours", yours, listOf(place))) + sections
    return listOf(AndroidRadioSection(first.id, first.title, first.stations.take(1) + place + first.stations.drop(1))) + sections.drop(1)
}

/** What a station's tile and row show and do. */
private class StationActions(val playing: Boolean?, val starting: Boolean, val tap: () -> Unit)

/** Starts [station], and says so where that came to nothing. */
internal fun startStation(context: Context, radio: RadioSession, station: AndroidRadioStation, plays: PlaybackBinding, first: AndroidTrack? = null) =
    radio.start(station, plays, first) { failure ->
        val line = when (failure) {
            RadioStartFailure.Unread -> SharedR.string.radio_failed
            RadioStartFailure.Empty -> SharedR.string.radio_nothing
        }
        Toast.makeText(context, context.getString(line, station.queueTitle), Toast.LENGTH_LONG).show()
    }

/** Radio (spec §29.4): the server's stations, by section. A tap starts one; tapping it again pauses or plays. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneRadio(account: SearchAccount, session: LibrarySession, playbackState: AndroidPlaybackState,
                        plays: PlaybackBinding, playback: AndroidPlaybackController?) {
    val context = LocalContext.current
    val radio = session.radio
    val page by radio.page.collectAsState()
    val starting by radio.starting.collectAsState()
    val connection by session.connection.collectAsState()
    val offline = connection is LibraryConnectionState.Offline || (connection as? LibraryConnectionState.Failed)?.readerOffline == true
    val online = connection.isReading
    LaunchedEffect(radio, online) { radio.refresh(online) }
    // Discovery's place depends on them, and nothing else may have read them yet.
    LaunchedEffect(session, online) { if (online) session.streamingServices.opened() }
    var pulled by remember { mutableStateOf(false) }
    LaunchedEffect(page.loading) { if (!page.loading) pulled = false }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    fun actions(station: AndroidRadioStation): StationActions {
        val playing = playbackState.playWhenReady.takeIf { playbackState.hasSession && playbackState.station?.key == station.key }
        return StationActions(playing, starting == station.key) {
            if (playing != null && playback != null) { if (playing) playback.pause() else playback.play() }
            else startStation(context, radio, station, plays)
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets(0),
        topBar = { PhoneRootTopBar(stringResource(R.string.tab_radio), scrollBehavior) },
    ) { padding ->
        val services by session.streamingServices.state.collectAsState()
        val sections = page.sections?.let { withDiscovery(it, services) }
        val resources = libraryResources()
        PullToRefreshBox(isRefreshing = pulled, onRefresh = {
            if (offline) session.retry() else { pulled = true; radio.refresh(online = true) }
        }, modifier = Modifier.padding(padding)) {
            LazyColumn(Modifier.fillMaxSize().testTag("radio.surface"), state = rememberLazyListState(),
                contentPadding = PaddingValues(bottom = DulcetSpacing.xl)) {
                when {
                    offline -> item("offline") {
                        EmptyState(DulcetIcons.CloudOff,
                            resources.connectionLine(connection) ?: stringResource(SharedR.string.library_not_available_offline),
                            Modifier.testTag("radio.offline"),
                            actionLabel = stringResource(SharedR.string.library_try_again), onAction = session::retry,
                            actionTag = "radio.retry", fillsPage = true)
                    }
                    sections.isNullOrEmpty() && page.failed -> item("failed") {
                        EmptyState(DulcetIcons.Warning, resources.unavailableLine(page.error?.let(AndroidLibraryUnavailableReason::Failed)
                            ?: AndroidLibraryUnavailableReason.InternalFailure, LibrarySubject.List), Modifier.testTag("radio.failed"),
                            actionLabel = stringResource(SharedR.string.library_try_again), onAction = { radio.refresh(online = true) },
                            actionTag = "radio.retry", fillsPage = true)
                    }
                    sections == null -> items(2) { RowPlaceholder(Modifier.testTag("radio.loading"), cardWidth = railTileWidthDp()) }
                    sections.isEmpty() -> item("none") {
                        EmptyState(DulcetIcons.Radio, stringResource(SharedR.string.radio_none), Modifier.testTag("radio.none"), fillsPage = true)
                    }
                    else -> sections.forEach { section ->
                        if (section.id == MORE_GENRES) {
                            item(section.id) { DulcetSectionHeader(section.title, Modifier.testTag("radio.${section.id}")) }
                            itemsIndexed(section.stations, key = { _, station -> "${section.id}:${station.id}" }) { index, station ->
                                StationRow(station, actions(station), Modifier.testTag("radio.${section.id}.$index"))
                            }
                        } else item(section.id) { StationShelf(account, section, services.connections.isNotEmpty(), ::actions) }
                    }
                }
            }
        }
    }
}

@Composable
private fun StationShelf(account: SearchAccount, section: AndroidRadioSection, connected: Boolean, actions: (AndroidRadioStation) -> StationActions) {
    Column(Modifier.fillMaxWidth().testTag("radio.${section.id}")) {
        DulcetSectionHeader(section.title)
        LazyRow(state = rememberRailState(section.stations.firstOrNull()?.id), contentPadding = PaddingValues(horizontal = DulcetSpacing.pageGutter),
            horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap)) {
            itemsIndexed(section.stations, key = { _, station -> station.id }) { index, station ->
                val tile = Modifier.railTileWidth().testTag("radio.${section.id}.$index")
                if (station.id == DISCOVERY_PLACE) DiscoveryPlace(station, connected, tile) else StationTile(account, station, actions(station), tile)
            }
        }
    }
}

@Composable
private fun Modifier.stationTap(station: AndroidRadioStation, actions: StationActions): Modifier {
    val state = when {
        actions.starting -> stringResource(R.string.now_playing_loading)
        actions.playing == true -> stringResource(R.string.up_next_playing)
        actions.playing == false -> stringResource(SharedR.string.radio_paused)
        else -> null
    }
    val action = stringResource(if (actions.playing == true) R.string.action_pause else R.string.action_play)
    return clickable(onClickLabel = action, onClick = actions.tap).semantics {
        contentDescription = station.queueTitle
        state?.let { stateDescription = it }
    }
}

/** A station's square: an artist's photo, or the name set large on the station's own color. */
@Composable
private fun StationTile(account: SearchAccount, station: AndroidRadioStation, actions: StationActions, modifier: Modifier) {
    val photo = rememberArtwork(account, station.artworkKey.takeIf { station.kind == "artist" }, TILE_PIXELS)
    Column(modifier.clip(MaterialTheme.shapes.medium).stationTap(station, actions)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.medium).background(StationLook.brush(station))) {
            if (photo != null) {
                Image(photo, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                Box(Modifier.fillMaxSize().background(StationLook.photoShade))
            } else {
                Icon(StationLook.glyph(station.kind), null, Modifier.align(Alignment.TopEnd).padding(DulcetSpacing.m), tint = Color.White.copy(alpha = .9f))
            }
            StationName(station.title, Modifier.align(Alignment.BottomStart).padding(DulcetSpacing.m))
            StationBadge(actions, Modifier.align(Alignment.TopStart).padding(DulcetSpacing.s))
        }
        // "Gorillaz Station" under "Gorillaz"; nothing under a name it would only repeat.
        if (station.queueTitle != station.title) Text(station.queueTitle, Modifier.padding(top = DulcetSpacing.xs).clearAndSetSemantics {},
            style = MaterialTheme.typography.bodyMedium, maxLines = if (isLargeText()) 2 else 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Discovery's place while no streaming service is connected: outlined in dots, as what isn't there yet. */
@Composable
private fun DiscoveryPlace(station: AndroidRadioStation, waiting: Boolean, modifier: Modifier) {
    val hint = LocalServiceHint.current ?: return
    val line = stringResource(SharedR.string.streaming_hint_connect)
    val outline = MaterialTheme.colorScheme.primary
    val shape = MaterialTheme.shapes.medium
    Box(modifier.aspectRatio(1f).clip(shape).clickable(enabled = !waiting) { hint.connecting = true }
        .drawBehind {
            val dot = DulcetSizes.outlineDot.toPx()
            val corner = shape.topStart.toPx(size, this) - dot / 2
            // So that the last dot is as far from the first as from the one before it.
            val around = 4 * (size.width - dot - 2 * corner) + 2 * PI.toFloat() * corner
            val spacing = around / (around / DulcetSizes.outlineDotSpacing.toPx()).roundToInt() - .01f
            drawRoundRect(outline, Offset(dot / 2, dot / 2), Size(size.width - dot, size.height - dot), CornerRadius(corner, corner),
                Stroke(dot, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(.01f, spacing))))
        }.semantics(mergeDescendants = true) {}) {
        if (waiting) CircularProgressIndicator(Modifier.align(Alignment.TopEnd).padding(DulcetSpacing.m).size(DulcetSizes.progressIndicator), strokeWidth = DulcetPlayerSizes.miniProgressThickness)
        else Icon(StationLook.glyph(station.kind), null, Modifier.align(Alignment.TopEnd).padding(DulcetSpacing.m), tint = outline)
        Column(Modifier.align(Alignment.BottomStart).padding(DulcetSpacing.m)) {
            Text(station.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!waiting) Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** On two lines at most, as large as its longest word allows. */
@Composable
private fun StationName(name: String, modifier: Modifier) = BoxWithConstraints(modifier.clearAndSetSemantics {}) {
    Text(name, style = stationNameStyle(name, MaterialTheme.typography.titleLarge, constraints.maxWidth), maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun StationBadge(actions: StationActions, modifier: Modifier) {
    if (!actions.starting && actions.playing == null) return
    val container = if (actions.starting) Color.Black.copy(alpha = .45f) else MaterialTheme.colorScheme.primary
    Box(modifier.size(DulcetSizes.stationBadge).background(container, CircleShape), contentAlignment = Alignment.Center) {
        if (actions.starting) CircularProgressIndicator(Modifier.padding(DulcetSpacing.xs), color = Color.White, strokeWidth = DulcetPlayerSizes.miniProgressThickness)
        else StationPlayingMark(actions.playing == true, MaterialTheme.colorScheme.onPrimary)
    }
}

@Composable
private fun StationPlayingMark(playing: Boolean, tint: Color) {
    if (playing) NowPlayingIndicator(true, tint) else Icon(DulcetIcons.Pause, null, Modifier.size(DulcetSizes.progressIndicator), tint = tint)
}

@Composable
private fun StationRow(station: AndroidRadioStation, actions: StationActions, modifier: Modifier) {
    ListItem(
        headlineContent = { Text(station.title) },
        trailingContent = {
            when {
                actions.starting -> CircularProgressIndicator(Modifier.size(DulcetSizes.progressIndicator), strokeWidth = DulcetPlayerSizes.miniProgressThickness)
                actions.playing != null -> StationPlayingMark(actions.playing, MaterialTheme.colorScheme.primary)
                else -> Icon(DulcetIcons.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        modifier = modifier.stationTap(station, actions),
    )
}

private const val TILE_PIXELS = 512
