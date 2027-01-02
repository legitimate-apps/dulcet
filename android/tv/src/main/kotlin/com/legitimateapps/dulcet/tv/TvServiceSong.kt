package com.legitimateapps.dulcet.tv

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.DiscoverResult
import com.legitimateapps.dulcet.core.WishRow
import com.legitimateapps.dulcet.core.WishSource
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.RequestArrow
import com.legitimateapps.dulcet.ui.songRequest
import com.legitimateapps.dulcet.ui.streamingServiceName

/** The service a song is played from, between the player's times. */
@Composable
internal fun TvServiceMark(service: String, provider: String) {
    Row(Modifier.testTag("tv.player.service"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSpacing.xs)) {
        Icon(DulcetIcons.MusicNote, null, Modifier.size(TV_CONTROL_ICON), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(streamingServiceName(service, provider), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

/** Asks for the song a streaming service plays, and then shows what became of that: the request Search and the wishlist show. */
@Composable
internal fun TvSongRequest(wishlist: DiscoverWishlistSession?, track: AndroidTrack) {
    val request = songRequest(wishlist, track) ?: return
    val session = wishlist ?: return
    val row = request.row
    val context = LocalContext.current
    val failure = stringResource(R.string.tv_request_not_saved)
    var isNew by remember(request.item.id) { mutableStateOf(false) }
    var menu by remember(request.item.id) { mutableStateOf(false) }
    val state = row?.let { requestState(it) }
    val label = if (state == null) stringResource(R.string.tv_request_named, track.title) else track.title
    fun report(result: DiscoverResult<*>) {
        if (result is DiscoverResult.Failed && !result.error.retryable) Toast.makeText(context, failure, Toast.LENGTH_LONG).show()
    }
    val fill = if (row == null) TV_REQUEST_FILL else Color.White.copy(alpha = .2f)
    Surface(
        onClick = { if (row == null) { isNew = true; session.add(request.item, WishSource("api", null), ::report) } else menu = true },
        modifier = Modifier.size(TV_REQUEST_WIDTH, TV_CONTROL_HEIGHT).testTag("tv.player.request")
            .semantics { contentDescription = label; state?.let { stateDescription = it } },
        shape = ClickableSurfaceDefaults.shape(CircleShape),
        colors = ClickableSurfaceDefaults.colors(containerColor = fill, contentColor = Color.White, focusedContainerColor = fill,
            focusedContentColor = Color.White, pressedContainerColor = fill, pressedContentColor = Color.White),
        border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(TV_CARD_FOCUS_BORDER, MaterialTheme.colorScheme.onSurface), shape = CircleShape)),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when (row?.wish?.state) {
                "unavailable" -> Icon(DulcetIcons.Close, null)
                "fulfilled" -> Icon(DulcetIcons.Check, null)
                else -> RequestArrow(asked = row != null, drops = isNew, ink = Color.White, modifier = Modifier.height(TV_CONTROL_ICON))
            }
        }
    }
    if (menu && row != null) TvQueueMenu("tv.player.request.menu", track.title, buildList {
        if (session.publication.value?.access?.canRemoveWish == true) add(TvQueueChoice(stringResource(R.string.tv_request_remove), "tv.player.request.remove",
            DulcetIcons.Delete, destructive = true) { isNew = false; session.remove(row.key, ::report) })
    }, stringResource(SharedR.string.queue_cancel), supporting = state) { menu = false }
}

@Composable
private fun requestState(row: WishRow): String = if (row.pending) stringResource(R.string.tv_request_not_synced) else when (val state = row.wish?.state ?: "wanted") {
    "wanted" -> stringResource(R.string.tv_request_wanted)
    "requested" -> stringResource(R.string.tv_request_requested)
    "searching" -> stringResource(R.string.tv_request_searching)
    "unavailable" -> stringResource(R.string.tv_request_unavailable)
    "fulfilled" -> stringResource(R.string.tv_request_fulfilled)
    else -> state
}
