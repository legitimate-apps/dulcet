package com.legitimateapps.dulcet

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import com.legitimateapps.dulcet.library.ServiceHint
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.ui.ArtworkEntity
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.streamingServiceName

/** Null where nothing plays from a server's stations. */
internal val LocalServiceHint = compositionLocalOf<ServiceHint?> { null }

/** Streaming services over everything, with the way back to what was there. */
@Composable
internal fun ServiceHintServices(hint: ServiceHint, services: StreamingServicesSession, account: SearchAccount) {
    AnimatedVisibility(hint.connecting, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
        Surface(Modifier.fillMaxSize()) {
            BackHandler { hint.connecting = false }
            Box(Modifier.safeDrawingPadding()) { StreamingServicesPage(services, account, back = { hint.connecting = false }) }
        }
    }
}

/** The hint over the lower part of the player's cover, wearing the covers of the songs it means; past the edges of a very small one. */
@Composable
internal fun ServiceHintOnCover(account: SearchAccount, modifier: Modifier) {
    val hint = LocalServiceHint.current ?: return
    AnimatedVisibility(hint.shown, modifier, enter = slideInVertically { it / 2 } + fadeIn(), exit = slideOutVertically { it / 2 } + fadeOut()) {
        BoxWithConstraints(contentAlignment = Alignment.BottomCenter) {
            // In a window this small the player keeps its cover to itself.
            if (maxHeight.value < LOWEST_COVER) return@BoxWithConstraints
            val small = maxWidth < DulcetSizes.hintSmallestCover
            val density = LocalDensity.current
            // A very small cover comes from very large text, and only some of that has room on it.
            CompositionLocalProvider(LocalDensity provides if (small) Density(density.density, density.fontScale.coerceAtMost(SMALL_COVER_TEXT)) else density) {
                val room = with(density) { LocalWindowInfo.current.containerSize.width.toDp() } - DulcetSpacing.pageGutter * 2
                val width = if (small) minOf(DulcetSizes.hintWidthPastCover, room) else maxWidth
                OnCover(account, hint, width - DulcetSpacing.s * 2, maxHeight, small,
                    Modifier.wrapContentWidth(unbounded = true).width(width).padding(DulcetSpacing.s))
            }
        }
    }
}

@Composable
private fun OnCover(account: SearchAccount, hint: ServiceHint, width: Dp, height: Dp, small: Boolean, modifier: Modifier) {
    val scale = LocalDensity.current.fontScale
    val covers = fitting(width.value, scale, DulcetSizes.hintCover.value, own = DulcetSizes.hintClose.value + DulcetSpacing.m.value * 3)
    // On a cover this low the button does without the names under it, and the words without all but one of the covers.
    val low = height.value < LOW_COVER * scale
    val edge = if (small) DulcetSpacing.s else DulcetSpacing.m
    Surface(modifier.fillMaxWidth().testTag("service.hint"), shape = MaterialTheme.shapes.large, color = Color.Black.copy(alpha = 0.78f), contentColor = Color.White,
        border = BorderStroke(DulcetPlayerSizes.miniProgressThickness / 4, Color.White.copy(alpha = 0.22f))) {
        Column(Modifier.padding(edge), verticalArrangement = Arrangement.spacedBy(edge)) {
            Row(horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.m), verticalAlignment = Alignment.CenterVertically) {
                if (!small) Covers(account, hint, if (low) covers.coerceAtMost(1) else covers, large = true)
                Text(stringResource(if (small) R.string.streaming_hint_title else R.string.streaming_hint_station), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Close(hint, Color.White.copy(alpha = 0.16f))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(DulcetSpacing.xs)) {
                val spoken = stringResource(R.string.streaming_hint_connect)
                Button({ hint.connecting = true }, Modifier.fillMaxWidth().testTag("service.hint.connect").semantics { contentDescription = spoken },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                    contentPadding = PaddingValues(horizontal = DulcetSpacing.m, vertical = DulcetSpacing.s)) {
                    val isWhole = (width - edge * 2 - DulcetSpacing.m * 2).value >= WHOLE_LABEL * scale
                    Text(if (isWhole) spoken else stringResource(R.string.connect), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!low) names(hint.offered, 3)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** The hint above the small player. */
@Composable
internal fun ColumnScope.ServiceHintAbovePlayer(account: SearchAccount) {
    val hint = LocalServiceHint.current ?: return
    AnimatedVisibility(hint.shown, Modifier.align(Alignment.CenterHorizontally), enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
        Surface(Modifier.padding(start = DulcetSpacing.pageGutter, end = DulcetSpacing.pageGutter, bottom = DulcetSpacing.s).widthIn(max = DulcetSizes.hintMaxWidth).fillMaxWidth().testTag("service.hint"),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            BoxWithConstraints(Modifier.padding(start = DulcetSpacing.m, top = DulcetSpacing.s, end = DulcetSpacing.xs, bottom = DulcetSpacing.s)) {
                val scale = LocalDensity.current.fontScale
                val covers = fitting(maxWidth.value, scale, DulcetSizes.hintSmallCover.value, own = DulcetSizes.hintClose.value + CONNECT_WIDTH * scale + DulcetSpacing.s.value * 3)
                if (scale < LARGE_TEXT) Row(horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.s), verticalAlignment = Alignment.CenterVertically) {
                    Covers(account, hint, covers, large = false)
                    Words(hint, Modifier.weight(1f))
                    Connect(hint)
                    Close(hint, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                } else Column(verticalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
                    // Large text: the words over the button, each with the whole width.
                    Row(horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.s)) {
                        Words(hint, Modifier.weight(1f))
                        Close(hint, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    }
                    Connect(hint)
                }
            }
        }
    }
}

@Composable
private fun Words(hint: ServiceHint, modifier: Modifier) = Column(modifier) {
    Text(stringResource(R.string.streaming_hint_title), style = MaterialTheme.typography.titleSmall)
    names(hint.offered, 2)?.let {
        Text(stringResource(R.string.streaming_hint_with, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Connect(hint: ServiceHint) {
    val spoken = stringResource(R.string.streaming_hint_connect)
    Button({ hint.connecting = true }, Modifier.testTag("service.hint.connect").semantics { contentDescription = spoken },
        contentPadding = PaddingValues(horizontal = DulcetSpacing.l, vertical = DulcetSpacing.s)) { Text(stringResource(R.string.connect), maxLines = 1) }
}

/** Drawn small, taken over a finger's width. */
@Composable
private fun Close(hint: ServiceHint, fill: Color) = IconButton(hint::close, Modifier.size(DulcetSizes.hintClose).testTag("service.hint.close")) {
    Box(Modifier.size(DulcetSizes.hintCloseDisc).background(fill, CircleShape), contentAlignment = Alignment.Center) {
        Icon(DulcetIcons.Close, stringResource(R.string.playlist_edit_close), Modifier.size(DulcetSizes.hintCloseSymbol))
    }
}

@Composable
private fun Covers(account: SearchAccount, hint: ServiceHint, count: Int, large: Boolean) {
    val songs = hint.songs.take(count).ifEmpty { return }
    val size = if (large) DulcetSizes.hintCover else DulcetSizes.hintSmallCover
    Row(Modifier.clearAndSetSemantics {}, horizontalArrangement = Arrangement.spacedBy(-DulcetSizes.hintCoverOverlap)) {
        songs.forEach { song ->
            Box(Modifier.background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small).padding(DulcetSizes.hintCoverRing)) {
                Artwork(account, song.coverArt, song.title, size, entity = ArtworkEntity.Song)
            }
        }
    }
}

/** The first services by name, and whether there are more; null without any. */
@Composable
private fun names(services: List<String>, most: Int): String? {
    val names = services.take(most).map(::streamingServiceName).ifEmpty { return null }.joinToString(", ")
    return if (services.size > most) stringResource(R.string.streaming_hint_more, names) else names
}

/** How many covers leave the words beside them enough of [width]. */
private fun fitting(width: Float, scale: Float, cover: Float, own: Float): Int = (3 downTo 1).firstOrNull { count ->
    val ringed = cover + DulcetSizes.hintCoverRing.value * 2
    width - own - (count * ringed - (count - 1) * DulcetSizes.hintCoverOverlap.value) >= DulcetSizes.hintWords.value * scale
} ?: 0

private const val LOW_COVER = 210f
private const val LOWEST_COVER = 116f
private const val CONNECT_WIDTH = 86f
/** How wide the button's whole label is at the usual text size. */
private const val WHOLE_LABEL = 192f
private const val SMALL_COVER_TEXT = 1.3f
private const val LARGE_TEXT = 1.5f
