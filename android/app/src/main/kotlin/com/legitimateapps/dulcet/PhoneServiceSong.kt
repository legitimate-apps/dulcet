package com.legitimateapps.dulcet

import android.widget.Toast
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.DiscoverAvailability
import com.legitimateapps.dulcet.core.DiscoverItem
import com.legitimateapps.dulcet.core.DiscoverKind
import com.legitimateapps.dulcet.core.DiscoverPublication
import com.legitimateapps.dulcet.core.DiscoverResult
import com.legitimateapps.dulcet.core.DiscoverTarget
import com.legitimateapps.dulcet.core.WishFilter
import com.legitimateapps.dulcet.core.WishRow
import com.legitimateapps.dulcet.core.WishSource
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.ui.DulcetIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/** A streaming service's name as it writes it itself; an id the app doesn't know reads as words. */
internal fun streamingServiceName(id: String): String = when (id) {
    "apple_music" -> "Apple Music"
    "spotify" -> "Spotify"
    "tidal" -> "TIDAL"
    "ytmusic" -> "YouTube Music"
    "deezer" -> "Deezer"
    "qobuz" -> "Qobuz"
    "soundcloud" -> "SoundCloud"
    else -> id.split('_').joinToString(" ") { word -> word.replaceFirstChar(Char::uppercase) }
}

/** The service a song is played from, between the player's times. */
@Composable
internal fun ServiceMark(service: String) {
    Row(Modifier.testTag("player.service"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.xs)) {
        Icon(DulcetIcons.MusicNote, null, Modifier.size(com.legitimateapps.dulcet.ui.textScaledIconSize(DulcetSizes.inlineIcon)))
        Text(streamingServiceName(service), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Keeps the requests of [tracks] current while a player is on screen; asks nothing while no service plays any of them. */
@Composable
internal fun WatchSongRequests(wishlist: DiscoverWishlistSession?, tracks: List<AndroidTrack>) {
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

private fun requestItem(track: AndroidTrack, isrc: String): DiscoverItem {
    val id = "isrc:$isrc"
    return DiscoverItem(id = id, kind = "song", target = DiscoverTarget(DiscoverKind.Song, id), title = track.title, artist = track.artist,
        year = null, releaseDate = null, artworkId = null, disc = null, position = null, listenCount = null, primaryType = null,
        links = emptyList(), wishable = true, availability = DiscoverAvailability("notHeld", "unknown", null, null, null, null, emptyList()))
}

private val NoWishlist = MutableStateFlow<DiscoverPublication?>(null)

/** What the arrow of [track] shows, or null where there is none: a library song, or a server that takes no requests. */
@Composable
private fun songRequest(wishlist: DiscoverWishlistSession?, track: AndroidTrack): Pair<DiscoverItem, WishRow?>? {
    val publication by (wishlist?.publication ?: NoWishlist).collectAsState()
    val isrc = track.isrc ?: return null
    val access = publication?.access?.takeIf { it.requestsAvailable } ?: return null
    val item = requestItem(track, isrc)
    val row = publication?.wishes.orEmpty().firstOrNull { it.isFor(item.target) && !it.isRefused }
    return if (row != null || access.canAddWish) item to row else null
}

/**
 * Where a library song has its heart, for a song a streaming service plays: asks for it, and then shows what became of
 * that. The request is the one Search and the wishlist show.
 */
@Composable
internal fun SongRequestButton(wishlist: DiscoverWishlistSession?, track: AndroidTrack, tag: String, modifier: Modifier = Modifier) {
    val (item, row) = songRequest(wishlist, track) ?: return
    val session = wishlist ?: return
    val context = LocalContext.current
    val failure = stringResource(R.string.discover_not_saved)
    // Tapped here just now, so the arrow drops. A row that comes on screen already asked for stands still.
    var isNew by remember(item.id) { mutableStateOf(false) }
    var menu by remember(item.id) { mutableStateOf(false) }
    val state = row?.let { wishStateName(it, it.wish?.state ?: "wanted") }
    val label = if (state == null) stringResource(R.string.discover_add_wish_named, track.title) else track.title
    fun report(result: DiscoverResult<*>) {
        if (result is DiscoverResult.Failed && !result.error.retryable) Toast.makeText(context, failure, Toast.LENGTH_LONG).show()
    }
    Box(modifier) {
        Box(Modifier.size(DulcetSizes.requestWidth, DulcetSizes.touchTarget).testTag(tag)
            .clickable(remember { MutableInteractionSource() }, ripple(bounded = false, radius = DulcetSizes.requestWidth / 2), role = Role.Button) {
                if (row == null) { isNew = true; session.add(item, WishSource("api", null), ::report) } else menu = true
            }
            .semantics { contentDescription = label; state?.let { stateDescription = it } },
            contentAlignment = Alignment.Center) {
            when (row?.wish?.state) {
                "unavailable" -> Icon(DulcetIcons.Close, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                "fulfilled" -> Icon(DulcetIcons.Check, null, tint = MaterialTheme.colorScheme.primary)
                else -> RequestCapsule(asked = row != null, drops = isNew)
            }
        }
        DropdownMenu(expanded = menu && row != null, onDismissRequest = { menu = false }) {
            if (state != null) Text(state, Modifier.menuHeading(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            PhoneMenuItem(
                text = { Text(stringResource(R.string.wishlist_remove), color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(DulcetIcons.Delete, null, tint = MaterialTheme.colorScheme.error) },
                onClick = { menu = false; isNew = false; row?.let { session.remove(it.key, ::report) } },
                enabled = session.publication.value?.access?.canRemoveWish == true,
                modifier = Modifier.testTag("$tag.remove"),
            )
        }
    }
}

/** The mark stands on a cover, which may be any colour. */
internal val LocalMarkOnCover = androidx.compose.runtime.staticCompositionLocalOf { false }

/** Its arrow goes down to a line, where the plain arrow means a download to this device; the line turns into dots while the music is on its way. */
@Composable
internal fun RequestCapsule(asked: Boolean, drops: Boolean, arrived: Boolean = false) {
    if (arrived) return Box(Modifier.size(DulcetSizes.requestHeight).background(MaterialTheme.colorScheme.surface, CircleShape), Alignment.Center) {
        Icon(DulcetIcons.Check, null, tint = MaterialTheme.colorScheme.primary)
    }
    val dark = isSystemInDarkTheme()
    val fill = when { !asked -> DulcetRequestColors.fill; dark -> DulcetRequestColors.askedFillDark; else -> DulcetRequestColors.askedFill }
    val ink = if (!asked || dark) Color.White else DulcetRequestColors.fill
    var landed by remember(asked) { mutableStateOf(!(asked && drops)) }
    LaunchedEffect(asked) { landed = true }
    val drop by animateFloatAsState(if (landed) 0f else 1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow), label = "request")
    Box(Modifier.size(DulcetSizes.requestWidth, DulcetSizes.requestHeight).clip(CircleShape)
        .then(if (LocalMarkOnCover.current) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier).background(fill), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxHeight(MARK_HEIGHT_FRACTION).aspectRatio(MARK_WIDTH / MARK_HEIGHT)) {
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
}

private const val REQUEST_READ_MILLIS = 30_000L
/** The box the arrow is drawn in. */
private const val MARK_WIDTH = 22f
private const val MARK_HEIGHT = 24f
private const val MARK_HEIGHT_FRACTION = .58f
