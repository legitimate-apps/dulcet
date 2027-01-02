package com.legitimateapps.dulcet.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.core.DiscoverAvailability
import com.legitimateapps.dulcet.core.DiscoverItem
import com.legitimateapps.dulcet.core.DiscoverKind
import com.legitimateapps.dulcet.core.DiscoverPublication
import com.legitimateapps.dulcet.core.DiscoverTarget
import com.legitimateapps.dulcet.core.StreamingConnection
import com.legitimateapps.dulcet.core.WishFilter
import com.legitimateapps.dulcet.core.WishRow
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.shared.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

@Composable
public fun StreamingConnection.details(): List<String> {
    val credit = sharedBy?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.streaming_shared_by, it) }
    val help = if (own || credit != null) null else stringResource(if (working) R.string.streaming_shared else R.string.streaming_ask_sharer)
    return listOfNotNull(label, account, credit, help).filter { it.isNotBlank() }.distinct()
}

/** The names servers gave, for the songs in the player and in Up Next, which name only the service. */
private val serverNames = mutableStateMapOf<String, Map<String, String>>()
internal fun rememberStreamingServiceNames(provider: String, names: Map<String, String>) { serverNames[provider] = names }

/** A streaming service's name as it writes it itself; an id nobody named reads as words. */
public fun streamingServiceName(id: String, provider: String? = null): String = provider?.let { serverNames[it]?.get(id) } ?: when (id) {
    "apple_music" -> "Apple Music"
    "spotify" -> "Spotify"
    "tidal" -> "TIDAL"
    "ytmusic" -> "YouTube Music"
    "deezer" -> "Deezer"
    "qobuz" -> "Qobuz"
    "soundcloud" -> "SoundCloud"
    else -> id.split('_').joinToString(" ") { word -> word.replaceFirstChar(Char::uppercase) }
}

@Composable
public fun playbackFailureMessage(state: AndroidPlaybackState): String {
    val track = state.queue.getOrNull(state.currentIndex ?: -1)?.track
    val service = track?.service
        ?: return stringResource(R.string.now_playing_failed)
    val message = when ((state.error as? DomainError.Server.Unknown)?.code) {
        91 -> R.string.service_playback_unavailable
        92 -> R.string.service_playback_busy
        93 -> R.string.service_playback_elsewhere
        94 -> R.string.service_playback_sign_in
        95 -> R.string.service_playback_account
        else -> return stringResource(R.string.now_playing_failed)
    }
    return stringResource(message, streamingServiceName(service, track.providerInstanceId))
}

/** The first services by name, and whether there are more; null without any. */
@Composable
public fun serviceNames(services: List<String>, most: Int, provider: String? = null): String? {
    val names = services.take(most).map { streamingServiceName(it, provider) }.ifEmpty { return null }.joinToString(", ")
    return if (services.size > most) stringResource(R.string.streaming_hint_more, names) else names
}

/** Keeps the requests of [tracks] current while a player is on screen; asks nothing while no service plays any of them. */
@Composable
public fun WatchSongRequests(wishlist: DiscoverWishlistSession?, tracks: List<AndroidTrack>) {
    val any = wishlist != null && tracks.any { it.isrc != null }
    LaunchedEffect(wishlist, any) {
        if (!any || wishlist == null) return@LaunchedEffect
        wishlist.refreshWishlist(WishFilter())
        while (true) {
            delay(REQUEST_READ_MILLIS)
            // A request changes by itself until its music is there, also after it once said there is none.
            if (wishlist.publication.value?.wishes.orEmpty().any { !it.isRefused && it.wish?.state != "fulfilled" }) wishlist.refreshWishlist(WishFilter())
        }
    }
}

/** What the arrow of a song shows: the [item] it asks for, and its request once there is one. */
public class SongRequest(public val item: DiscoverItem, public val row: WishRow?)

private fun requestItem(track: AndroidTrack, isrc: String): DiscoverItem {
    val id = "isrc:$isrc"
    return DiscoverItem(id = id, kind = "song", target = DiscoverTarget(DiscoverKind.Song, id), title = track.title, artist = track.artist,
        year = null, releaseDate = null, artworkId = null, disc = null, position = null, listenCount = null, primaryType = null,
        links = emptyList(), wishable = true, availability = DiscoverAvailability("notHeld", "unknown", null, null, null, null, emptyList()))
}

private val NoWishlist = MutableStateFlow<DiscoverPublication?>(null)

/** The request of [track], or null where there is none: a library song, or a server that takes no requests. */
@Composable
public fun songRequest(wishlist: DiscoverWishlistSession?, track: AndroidTrack): SongRequest? {
    val publication by (wishlist?.publication ?: NoWishlist).collectAsState()
    val isrc = track.isrc ?: return null
    val access = publication?.access?.takeIf { it.requestsAvailable } ?: return null
    val item = requestItem(track, isrc)
    val row = publication?.wishes.orEmpty().firstOrNull { it.isFor(item.target) && !it.isRefused }
    return if (row != null || access.canAddWish) SongRequest(item, row) else null
}

/**
 * The arrow of a request, as tall as [modifier] makes it. It goes down to a line, where the plain arrow means a download
 * to this device; the line turns into dots while the music is on its way. [drops] lets it fall once [asked].
 */
@Composable
public fun RequestArrow(asked: Boolean, drops: Boolean, ink: Color, modifier: Modifier = Modifier) {
    var landed by remember(asked) { mutableStateOf(!(asked && drops)) }
    LaunchedEffect(asked) { landed = true }
    val drop by animateFloatAsState(if (landed) 0f else 1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow), label = "request")
    Canvas(modifier.aspectRatio(MARK_WIDTH / MARK_HEIGHT)) {
        val unit = size.height / MARK_HEIGHT
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, lift: Float = 0f) =
            drawLine(ink, Offset(x1 * unit, (y1 - lift) * unit), Offset(x2 * unit, (y2 - lift) * unit), 2.6f * unit, StrokeCap.Round)
        val lift = drop * 7f
        line(11f, 2.6f, 11f, 15f, lift)
        line(5.5f, 9.7f, 11f, 15.2f, lift)
        line(16.5f, 9.7f, 11f, 15.2f, lift)
        if (asked) repeat(3) { dot -> drawCircle(ink, 1.7f * unit, Offset((4.4f + 6.6f * dot) * unit, 21f * unit), alpha = (1f - drop).coerceIn(0f, 1f)) }
        else line(4f, 21f, 18f, 21f)
    }
}

private const val REQUEST_READ_MILLIS = 30_000L
/** The box the arrow is drawn in. */
private const val MARK_WIDTH = 22f
private const val MARK_HEIGHT = 24f
