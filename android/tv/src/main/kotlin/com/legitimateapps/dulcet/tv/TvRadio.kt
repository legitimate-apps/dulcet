package com.legitimateapps.dulcet.tv

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.tv.material3.Button
import com.legitimateapps.dulcet.playback.playFromApp
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.ListItem
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.StandardCardContainer
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.ui.DISCOVERY_PLACE
import com.legitimateapps.dulcet.ui.discoveryOutline
import com.legitimateapps.dulcet.ui.withDiscovery
import com.legitimateapps.dulcet.core.StreamingFind
import com.legitimateapps.dulcet.core.AndroidLibraryUnavailableReason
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
import com.legitimateapps.dulcet.library.libraryResources
import com.legitimateapps.dulcet.library.unavailableLine
import com.legitimateapps.dulcet.playback.PlaybackBinding
import com.legitimateapps.dulcet.playback.rememberPlaybackBinding
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.PlayingBars
import com.legitimateapps.dulcet.ui.StationLook
import com.legitimateapps.dulcet.ui.listedGenres
import com.legitimateapps.dulcet.ui.rememberStationPicture
import com.legitimateapps.dulcet.ui.stationNameStyle
import com.legitimateapps.dulcet.shared.R as SharedR

/** The section drawn as rows below the shelves. */
private const val MORE_GENRES = "moreGenres"

/** What a station's tile and row show and do. */
private class TvStationActions(val playing: Boolean?, val starting: Boolean, val press: () -> Unit)

/** Starts [station], and says so where that came to nothing. */
internal fun startTvStation(context: Context, radio: RadioSession, station: AndroidRadioStation, plays: PlaybackBinding, first: AndroidTrack? = null) =
    radio.start(station, plays, first) { failure ->
        val line = when (failure) {
            RadioStartFailure.Unread -> SharedR.string.radio_failed
            RadioStartFailure.Empty -> SharedR.string.radio_nothing
        }
        Toast.makeText(context, context.getString(line, station.queueTitle), Toast.LENGTH_LONG).show()
    }

/** Radio (spec §29.4): the server's stations, by section. A press starts one; pressing it again pauses or plays. */
@Composable
internal fun TvRadio(account: SearchAccount, session: LibrarySession, playbackState: AndroidPlaybackState, playback: AndroidPlaybackController?) {
    EnterRoute()
    val context = LocalContext.current
    val plays = rememberPlaybackBinding(playback)
    val radio = session.radio
    val page by radio.page.collectAsState()
    val starting by radio.starting.collectAsState()
    val connection by session.connection.collectAsState()
    val offline = connection is LibraryConnectionState.Offline || (connection as? LibraryConnectionState.Failed)?.readerOffline == true
    val online = connection.isReading
    val services = session.streamingServices
    val streaming by services.state.collectAsState()
    // Now Playing has its own session. A service may have been connected there while Radio was away.
    LifecycleStartEffect(radio, online) {
        radio.refresh(online)
        if (online) services.refresh()
        onStopOrDispose {}
    }
    var connecting by remember(services) { mutableStateOf(false) }
    if (connecting) {
        var songs by remember { mutableStateOf<List<StreamingFind>>(emptyList()) }
        LaunchedEffect(services) { songs = services.finds("discovery")?.song.orEmpty() }
        TvConnectService(account, services, songs) { connecting = false }
    }

    fun actions(station: AndroidRadioStation): TvStationActions {
        if (station.id == DISCOVERY_PLACE) return TvStationActions(null, streaming.canPlay) {
            if (!services.state.value.canPlay) connecting = true
        }
        val playing = playbackState.playWhenReady.takeIf { playbackState.hasSession && playbackState.station?.key == station.key }
        return TvStationActions(playing, starting == station.key) {
            if (playing != null && playback != null) { if (playing) playback.pause() else playback.playFromApp() }
            else startTvStation(context, radio, station, plays)
        }
    }

    TvLibraryPageFrame(session, account) {
        val sections = page.sections?.let { withDiscovery(it, streaming) }
        val tile = tvShelfTile(session, account, readFailed = false)
        val list = rememberLazyListState()
        var allGenres by rememberSaveable { mutableStateOf(false) }
        var opened by remember { mutableStateOf(false) }
        val pending = LocalTvRouteFocus.current?.pending
        val section = sections?.indexOfFirst { pending?.startsWith("radio.${it.id}.") == true } ?: -1
        if (!offline && sections != null && section >= 0) {
            val line = if (sections[section].id == MORE_GENRES)
                1 + (pending?.substringAfterLast('.')?.toIntOrNull() ?: 0) / TV_STATION_COLUMNS else 0
            list.restoreItem(1 + section + line)
        }
        LazyColumn(Modifier.fillMaxSize().testTag("radio.surface"), state = list, contentPadding = tvPagePadding()) {
            item("title") {
                Text(stringResource(SharedR.string.car_radio), Modifier.padding(bottom = TvSpacing.l), style = MaterialTheme.typography.displaySmall)
            }
            when {
                // Stations are made on the server as they play: offline there is nothing to start.
                offline -> item("offline") {
                    TvEmptyState(stringResource(SharedR.string.library_not_available_offline), null, "radio.offline", icon = DulcetIcons.CloudOff)
                }
                sections.isNullOrEmpty() && page.failed -> item("failed") {
                    TvEmptyState(libraryResources().unavailableLine(page.error?.let(AndroidLibraryUnavailableReason::Failed)
                        ?: AndroidLibraryUnavailableReason.InternalFailure, LibrarySubject.List), null, "radio.failed",
                        actionLabel = stringResource(SharedR.string.library_try_again), actionTag = "radio.retry", icon = DulcetIcons.Warning) {
                        radio.refresh(online = true)
                    }
                }
                sections == null -> item("loading") { TvShelfSkeleton("radio.loading") }
                sections.isEmpty() -> item("none") {
                    TvEmptyState(stringResource(SharedR.string.radio_none), null, "radio.none", icon = DulcetIcons.Radio)
                }
                else -> sections.forEachIndexed { place, section ->
                    if (section.id != MORE_GENRES) item(section.id) { TvStationShelf(account, section, tile, first = place == 0, ::actions) }
                    else {
                        item(section.id) { Text(section.title, Modifier.tvInkColumn().padding(bottom = TvSpacing.s), style = MaterialTheme.typography.headlineSmall) }
                        val genres = listedGenres(section.stations, FIRST_GENRES, allGenres)
                        itemsIndexed(genres.chunked(TV_STATION_COLUMNS), key = { _, row -> "${section.id}:${row.first().id}" }) { line, row ->
                            Row(Modifier.fillMaxWidth().padding(bottom = TvSpacing.xs), horizontalArrangement = Arrangement.spacedBy(TvSpacing.m)) {
                                row.forEachIndexed { column, station ->
                                    val place = line * TV_STATION_COLUMNS + column
                                    TvStationRow(account, station, actions(station), "radio.${section.id}.$place", Modifier.weight(1f),
                                        takesFocus = opened && place == FIRST_GENRES) { opened = false }
                                }
                                repeat(TV_STATION_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                        if (genres.size < section.stations.size) item("${section.id}.all") {
                            Button({ allGenres = true; opened = true }, Modifier.tvFocus("radio.${section.id}.all")) {
                                Text(stringResource(SharedR.string.radio_show_all))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvStationShelf(account: SearchAccount, section: AndroidRadioSection, tile: Int, first: Boolean, actions: (AndroidRadioStation) -> TvStationActions) {
    Column(Modifier.fillMaxWidth().testTag("radio.${section.id}").padding(bottom = TvSpacing.l)) {
        Text(section.title, style = MaterialTheme.typography.headlineSmall)
        LazyRow(Modifier.tvBleed(TV_PAGE_GUTTER, TV_PAGE_GUTTER), state = rememberTvShelf("radio.${section.id}.", section.stations.firstOrNull()?.id, section.stations.size), horizontalArrangement = Arrangement.spacedBy(TV_SHELF_GAP),
            contentPadding = PaddingValues(start = TV_PAGE_GUTTER, top = TvSpacing.l, end = TV_PAGE_GUTTER, bottom = TvSpacing.l)) {
            // Keep the remote on Discovery when its first songs replace the dotted place.
            itemsIndexed(section.stations, key = { _, station -> if (station.id == DISCOVERY_PLACE) "discovery" else station.id }) { index, station ->
                TvStationTile(account, station, actions(station), tile, "radio.${section.id}.$index", entry = first && index == 0)
            }
        }
    }
}

@Composable
private fun Modifier.stationWords(station: AndroidRadioStation, actions: TvStationActions): Modifier {
    val state = when (actions.playing) {
        true -> stringResource(R.string.tv_now_playing_row)
        false -> stringResource(SharedR.string.radio_paused)
        null -> null
    }
    return tvPlay(actions.press.takeIf { station.id != DISCOVERY_PLACE && actions.playing == null }).semantics {
        if (station.id != DISCOVERY_PLACE) contentDescription = station.queueTitle
        state?.let { stateDescription = it }
    }
}

/** A station's square: an artist's photo, or the name set large on the station's own color. */
@Composable
private fun TvStationTile(account: SearchAccount, station: AndroidRadioStation, actions: TvStationActions, width: Int, tag: String, entry: Boolean) {
    val photo = rememberStationPicture(account, station, STATION_PHOTO_PIXELS)
    val tinted = StationLook.hasPicture(station)
    val shape = RoundedCornerShape(TV_CARD_RADIUS)
    val press by rememberUpdatedState(actions.press)
    StandardCardContainer(
        modifier = Modifier.width(width.dp),
        imageCard = { interaction ->
            Card(onClick = { press() }, interactionSource = interaction,
                modifier = Modifier.fillMaxWidth().aspectRatio(1f).tvFocus(tag, entry = entry).stationWords(station, actions),
                shape = CardDefaults.shape(shape), scale = CardDefaults.scale(focusedScale = TV_CARD_FOCUS_SCALE), border = tvCardBorder(shape),
                colors = CardDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                if (station.id == DISCOVERY_PLACE) TvDiscoveryPlace(station, actions.starting, shape)
                else Box(Modifier.fillMaxSize().background(StationLook.brush(station))) {
                    if (photo != null) {
                        Image(photo, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        Box(Modifier.fillMaxSize().background(if (tinted) StationLook.pictureShade(station) else StationLook.photoShade))
                    }
                    if (StationLook.showsGlyph(station)) {
                        Icon(StationLook.glyph(station.kind), null, Modifier.align(Alignment.TopEnd).padding(TvSpacing.m), tint = Color.White.copy(alpha = .9f))
                    }
                    BoxWithConstraints(Modifier.align(Alignment.BottomStart).padding(TvSpacing.m).clearAndSetSemantics {}) {
                        Text(station.title, style = stationNameStyle(station.title, MaterialTheme.typography.headlineSmall, constraints.maxWidth),
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    TvStationBadge(actions, Modifier.align(Alignment.TopStart).padding(TvSpacing.s))
                }
            }
        },
        // "Gorillaz Station" under "Gorillaz"; nothing under a name it would only repeat.
        title = {
            if (station.queueTitle != station.title) Text(station.queueTitle, Modifier.padding(top = TvSpacing.s).clearAndSetSemantics {},
                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
    )
}

@Composable
private fun TvDiscoveryPlace(station: AndroidRadioStation, waiting: Boolean, shape: RoundedCornerShape) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(colors.surface).padding(TvSpacing.xs)
        .discoveryOutline(colors.primary, shape, TV_DISCOVERY_DOT, TvSpacing.s).padding(TvSpacing.m)) {
        Box(Modifier.weight(1f).align(Alignment.End)) {
            if (waiting) TvConnectProgress()
            else Icon(StationLook.glyph(station.kind), null, tint = colors.primary)
        }
        BoxWithConstraints {
            Text(station.title, color = colors.onSurface, style = stationNameStyle(station.title, MaterialTheme.typography.headlineSmall, constraints.maxWidth))
        }
        if (!waiting) Text(stringResource(SharedR.string.streaming_hint_connect), style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TvStationBadge(actions: TvStationActions, modifier: Modifier) {
    if (!actions.starting && actions.playing == null) return
    val container = if (actions.starting) Color.Black.copy(alpha = .45f) else MaterialTheme.colorScheme.primary
    Box(modifier.size(TV_STATION_BADGE).background(container, CircleShape), contentAlignment = Alignment.Center) {
        TvStationMark(actions, if (actions.starting) Color.White else MaterialTheme.colorScheme.onPrimary)
    }
}

@Composable
private fun TvStationMark(actions: TvStationActions, tint: Color) {
    when {
        actions.starting -> TvConnectProgress(tint)
        actions.playing == true -> PlayingBars(true, tint)
        actions.playing == false -> Icon(DulcetIcons.Pause, null, Modifier.size(TV_CONTROL_ICON), tint = tint)
    }
}

@Composable
private fun TvStationRow(account: SearchAccount, station: AndroidRadioStation, actions: TvStationActions, tag: String, modifier: Modifier,
                         takesFocus: Boolean, tookFocus: () -> Unit) {
    val photo = rememberStationPicture(account, station, ROW_PHOTO_PIXELS)
    val requester = remember { FocusRequester() }
    // Show All goes away as it is pressed, so the first genre it brings takes the remote.
    if (takesFocus) LaunchedEffect(Unit) { requester.requestFocus(); tookFocus() }
    ListItem(
        scale = TvRowScale,
        selected = false,
        onClick = actions.press,
        modifier = modifier.focusRequester(requester).tvFocus(tag).stationWords(station, actions),
        leadingContent = {
            Box(Modifier.size(TV_GENRE_PICTURE).clip(RoundedCornerShape(TvSpacing.xs)).background(StationLook.brush(station))) {
                if (photo != null) Image(photo, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
        },
        headlineContent = { Text(station.title, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingContent = if (actions.starting || actions.playing != null) { { TvStationMark(actions, MaterialTheme.colorScheme.primary) } } else null,
    )
}

/** Three genres beside each other fill the page's width. */
private const val TV_STATION_COLUMNS = 3
private const val FIRST_GENRES = 12
private const val STATION_PHOTO_PIXELS = 512
private const val ROW_PHOTO_PIXELS = 192
