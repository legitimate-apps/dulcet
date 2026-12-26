package com.legitimateapps.dulcet

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import com.legitimateapps.dulcet.core.AndroidQueueInsertion
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.DiscoverItem
import com.legitimateapps.dulcet.core.DiscoverResult
import com.legitimateapps.dulcet.core.WishSource
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.library.ServiceSongs
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.playback.PlaybackBinding
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.RequestArrow
import com.legitimateapps.dulcet.ui.songRequest
import com.legitimateapps.dulcet.ui.streamingServiceName

/** Everything a page showing songs from outside needs to play them through a connected streaming service. */
@Stable
internal class OutsidePlaybackHost(
    val services: StreamingServicesSession,
    val playback: PlaybackBinding,
    val provider: String,
    val playingTrack: AndroidTrack?,
    val queueTrack: ((AndroidTrack, AndroidQueueInsertion, AndroidQueueSource, String, String?) -> Unit)? = null,
    val openPlayer: () -> Unit = {},
    val showNotice: (String) -> Unit,
)

internal val LocalOutsidePlayback = androidx.compose.runtime.staticCompositionLocalOf<OutsidePlaybackHost?> { null }

/** Active only while a working streaming service is connected; null otherwise so pages change nothing without one. */
@Stable
internal class ActiveOutsidePlayback(
    val host: OutsidePlaybackHost,
    val state: ServiceSongs.State,
) {
    val songs: ServiceSongs get() = host.services.songs
    val playback: PlaybackBinding get() = host.playback
    val provider: String get() = host.provider
    val playingTrack: AndroidTrack? get() = host.playingTrack
    fun track(item: DiscoverItem): AndroidTrack? = state.track(item)
    fun isLooking(item: DiscoverItem): Boolean = state.looking == item.id
    fun isPlaying(item: DiscoverItem): Boolean = state.isPlaying(item, playingTrack)
    fun showNotice(message: String) = host.showNotice(message)
}

@Composable
internal fun rememberOutsidePlayback(enabled: Boolean = true): ActiveOutsidePlayback? {
    val host = LocalOutsidePlayback.current ?: return null
    LaunchedEffect(host.services) { host.services.opened() }
    if (!enabled) return null
    val services by host.services.state.collectAsState()
    if (!services.canPlay) return null
    val songs by host.services.songs.state.collectAsState()
    return ActiveOutsidePlayback(host, songs)
}

/** Over a song row's cover while the service is looking for it; draws nothing otherwise. */
@Composable
internal fun LookingCoverOverlay(looking: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    if (!looking) { content(); return }
    Box(modifier, contentAlignment = Alignment.Center) {
        content()
        Box(
            Modifier.matchParentSize()
                .clip(RoundedCornerShape(DulcetSpacing.s))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = LOOKING_SCRIM_ALPHA))
                .testTag("service.song.looking"),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(
                Modifier.size(DulcetSizes.progressIndicator),
                strokeWidth = DulcetPlayerSizes.miniProgressThickness,
            )
        }
    }
}

private const val LOOKING_SCRIM_ALPHA = 0.72f

/** The service a song is played from, between the player's times. */
@Composable
internal fun ServiceMark(service: String) {
    Row(Modifier.testTag("player.service"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.xs)) {
        Icon(DulcetIcons.MusicNote, null, Modifier.size(com.legitimateapps.dulcet.ui.textScaledIconSize(DulcetSizes.inlineIcon)))
        Text(streamingServiceName(service), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/**
 * Where a library song has its heart, for a song a streaming service plays: asks for it, and then shows what became of
 * that. The request is the one Search and the wishlist show.
 */
@Composable
internal fun SongRequestButton(wishlist: DiscoverWishlistSession?, track: AndroidTrack, tag: String, modifier: Modifier = Modifier) {
    val request = songRequest(wishlist, track) ?: return
    val item = request.item
    val row = request.row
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
    Box(Modifier.size(DulcetSizes.requestWidth, DulcetSizes.requestHeight).clip(CircleShape)
        .then(if (LocalMarkOnCover.current) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier).background(fill), contentAlignment = Alignment.Center) {
        RequestArrow(asked, drops, ink, Modifier.fillMaxHeight(MARK_HEIGHT_FRACTION))
    }
}

private const val MARK_HEIGHT_FRACTION = .58f
