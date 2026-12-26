package com.legitimateapps.dulcet

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.pluralStringResource
import com.legitimateapps.dulcet.core.AndroidQueueInsertion
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.DiscoverAvailability
import com.legitimateapps.dulcet.core.DiscoverFailure
import com.legitimateapps.dulcet.core.DiscoverFeatureAccess
import com.legitimateapps.dulcet.core.DiscoverItem
import com.legitimateapps.dulcet.core.DiscoverLibraryRef
import com.legitimateapps.dulcet.core.DiscoverResult
import com.legitimateapps.dulcet.core.WishRow
import com.legitimateapps.dulcet.core.WishSource
import com.legitimateapps.dulcet.library.DiscoverWishlistSession
import com.legitimateapps.dulcet.ui.DulcetIcons
import com.legitimateapps.dulcet.ui.ArtworkEntity

/** Where [item] is on the server: known when the page was read, or since its request came true. */
internal fun DiscoverItem.libraryRefs(wish: WishRow?): List<DiscoverLibraryRef> =
    availability.libraryItems.ifEmpty { listOfNotNull(wish?.wish?.takeIf { it.state == "fulfilled" }?.libraryItem) }

internal fun DiscoverItem.isWholeAlbum(wishes: List<WishRow>): Boolean =
    availability.status == "held" || wishes.any { it.isFor(target) && it.wish?.state == "fulfilled" }

/** "4 of 10 songs". */
@Composable
internal fun DiscoverAvailability.songsHere(): String? {
    val here = matchedTrackCount; val total = totalTrackCount
    return if (status != "partlyHeld" || here == null || total == null) null
        else stringResource(R.string.discover_songs_here, here, pluralStringResource(R.plurals.album_song_count, total, total)).replace(" ", "\u00a0")
}

/** Asked for and not here yet. */
internal fun WishRow.isWaiting(): Boolean = !isRefused && wish?.state !in setOf("fulfilled", "unavailable")

/** Library's detail header. An album plays what is here and asks for the rest; an artist opens. */
@Composable
internal fun DiscoverDetailHeader(
    session: DiscoverWishlistSession,
    item: DiscoverItem,
    source: WishSource,
    headerTag: String,
    metadata: String?,
    artwork: @Composable () -> Unit,
    openLibrary: (DiscoverLibraryRef) -> Unit,
    playLibrary: ((DiscoverLibraryRef) -> Unit)? = null,
    openArtist: ((String) -> Unit)? = null,
    hideAvailability: Boolean = false,
    playAlbumAll: ((Boolean) -> Unit)? = null,
) {
    val publication by session.publication.collectAsState()
    val access = publication?.access
    val wish = publication?.wishes?.firstOrNull { it.isFor(item.target) && !it.isRefused }
    var saveError by remember(session, item.id) { mutableStateOf<DiscoverFailure?>(null) }
    val here = item.libraryRefs(wish).firstOrNull { it.providerInstanceId == publication?.providerInstanceId }
    val play = here?.takeIf { it.type == "album" && playLibrary != null }
    val isWhole = item.availability.status == "held" || wish?.wish?.state == "fulfilled"
    val artist = item.artistItem?.let { ref -> { openLibrary(ref) } }
        ?: item.artistTarget?.let { target -> openArtist?.let { open -> { open(target.mbid) } } }
    LibraryDetailHeader(
        title = item.title,
        artwork = artwork,
        artworkSpacing = DulcetSpacing.l,
        subtitle = item.artist.takeIf { item.kind == "album" },
        onSubtitle = artist,
        modifier = Modifier.bleedKeyline().testTag(headerTag),
        metadata = metadata,
        status = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(DulcetSpacing.xs)) {
                if (!isWhole && !hideAvailability && item.availability.songsHere() == null) DiscoverAvailabilityText(item.availability, tag = "discover.availability.${item.kind}.0")
                (saveError ?: wish?.error)?.let { failure ->
                    Text(stringResource(if (failure.retryable) R.string.discover_waiting else R.string.discover_not_saved),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.m)) {
            when {
                playAlbumAll != null -> {
                    Button({ playAlbumAll(false) }, Modifier.testTag("discover.play.${item.kind}.0")) {
                        Icon(DulcetIcons.Play, null, Modifier.size(DulcetSizes.icon))
                        Spacer(Modifier.width(DulcetSpacing.s))
                        Text(stringResource(R.string.action_play))
                    }
                    FilledTonalButton({ playAlbumAll(true) }, Modifier.testTag("discover.shuffle.${item.kind}.0")) {
                        Icon(DulcetIcons.Shuffle, null, Modifier.size(DulcetSizes.icon))
                        Spacer(Modifier.width(DulcetSpacing.s))
                        Text(stringResource(R.string.action_shuffle))
                    }
                }
                play != null -> Button({ playLibrary?.invoke(play) }, Modifier.testTag("discover.play.${item.kind}.0")) {
                    Icon(DulcetIcons.Play, null, Modifier.size(DulcetSizes.icon))
                    Spacer(Modifier.width(DulcetSpacing.s))
                    Text(stringResource(R.string.action_play))
                }
                here != null -> Button({ openLibrary(here) }, Modifier.testTag("discover.openLibrary.${item.kind}.0")) {
                    Text(stringResource(R.string.discover_detail_open_library))
                }
            }
            if (!isWhole) DiscoverRequest(session, item, 0, source, wish, access) { saveError = it }
        }
    }
}

/** The arrow, or what became of it. */
@Composable
internal fun DiscoverRequest(session: DiscoverWishlistSession, item: DiscoverItem, index: Int, source: WishSource, wish: WishRow?,
    access: DiscoverFeatureAccess?, failed: (DiscoverFailure?) -> Unit) {
    val tag = Modifier.testTag("discover.wish.${item.kind}.$index")
    if (wish != null) PhoneRequestedButton(item.title, wishStateName(wish, wish.wish?.state ?: "requested"), wish.wish?.state,
        remove = if (access?.canRemoveWish == true) ({ session.remove(wish.key) { failed((it as? DiscoverResult.Failed)?.error) } }) else null, modifier = tag)
    else if (access?.canAddWish == true && item.canBeRequested) PhoneRequestButton(item.title, tag) {
        session.add(item, source) { failed((it as? DiscoverResult.Failed)?.error) }
    }
}

/** A song of an album page, as Library's own: one that is here plays; one that isn't is grey, and its menu asks for it. */
@Composable
internal fun DiscoverTrackRow(
    session: DiscoverWishlistSession,
    item: DiscoverItem,
    index: Int,
    source: WishSource,
    openLibrary: (DiscoverLibraryRef) -> Unit,
    canStream: Boolean = false,
    streamed: AndroidTrack? = null,
    playing: Boolean = false,
    looking: Boolean = false,
    albumWaiting: Boolean = false,
    onPlay: (() -> Unit)? = null,
    onQueue: ((AndroidTrack, AndroidQueueInsertion) -> Unit)? = null,
) {
    val publication by session.publication.collectAsState()
    val wish = publication?.wishes?.firstOrNull { it.isFor(item.target) && !it.isRefused }
    var saveError by remember(session, item.id) { mutableStateOf<DiscoverFailure?>(null) }
    var queueMenu by remember(session, item.id) { mutableStateOf(false) }
    val here = item.libraryRefs(wish).firstOrNull()
    val notHere = stringResource(R.string.discover_not_held)
    val unavailable = here == null && (!canStream || streamed == null)
    val isAsked = wish?.isWaiting() == true || wish?.wish?.state == "unavailable"
    val canQueue = canStream && here == null && streamed != null && onQueue != null
    Column(Modifier.bleedKeyline().fillMaxWidth()) {
        Box {
            TrackRowVisual(
                title = item.title,
                supporting = null,
                number = item.position ?: index + 1,
                modifier = Modifier.testTag("discover.item.${item.kind}.$index").semantics { if (unavailable) stateDescription = notHere },
                playing = playing,
                looking = looking,
                unavailable = unavailable,
                trailing = {
                    // A row's end leaves room for an icon's own margin, which the filled arrow doesn't have.
                    val request: @Composable () -> Unit = {
                        Box(Modifier.padding(end = DulcetSpacing.m)) {
                            DiscoverRequest(session, item, index, source, wish, publication?.access) { saveError = it }
                        }
                    }
                    when {
                        canStream && here == null -> if (isAsked || !albumWaiting) request()
                        here == null && wish?.isWaiting() == true -> request()
                        else -> DiscoverItemActions(session, item, index, source, wish, publication?.access, openLibrary) { saveError = it }
                    }
                },
                onClick = here?.let { ref -> { openLibrary(ref) } } ?: onPlay,
                onLongClick = if (canQueue) ({ queueMenu = true }) else null,
                titleMaxLines = if (isLargeText()) 2 else 1,
            )
            if (canQueue) DropdownMenu(expanded = queueMenu, onDismissRequest = { queueMenu = false }) {
                QueueInsertionItems(
                    tag = "discover.item.${item.kind}.$index",
                    close = { queueMenu = false },
                    onPlayNext = { onQueue(streamed, AndroidQueueInsertion.PlayNext) },
                    onAddToQueue = { onQueue(streamed, AndroidQueueInsertion.AddToQueue) },
                )
            }
        }
        (saveError ?: wish?.error)?.let { failure ->
            Text(stringResource(if (failure.retryable) R.string.discover_waiting else R.string.discover_not_saved),
                Modifier.padding(horizontal = DulcetSpacing.pageGutter), color = MaterialTheme.colorScheme.error)
        }
    }
}

/** A Discover discography card in the shape Library album grids use: clean art, tap opens, actions on long press. */
@Composable
internal fun DiscoverAlbumCard(
    session: DiscoverWishlistSession,
    item: DiscoverItem,
    index: Int,
    source: WishSource,
    openLibrary: (DiscoverLibraryRef) -> Unit,
    openAlbum: (String) -> Unit,
    /** The page is this artist's own: the subtitle is the year alone. */
    omitArtist: Boolean = false,
) {
    val publication by session.publication.collectAsState()
    val access = publication?.access
    val wish = publication?.wishes?.firstOrNull {
        it.isFor(item.target) && !it.isRefused
    }
    var saveError by remember(session, item.id) { mutableStateOf<DiscoverFailure?>(null) }
    val openRef = item.availability.libraryItems.firstOrNull()
    val canRemove = wish != null && access?.canRemoveWish == true
    val canAdd = wish == null && access?.canAddWish == true && item.canBeRequested
    val canReject = access?.canRejectMatch == true && item.availability.libraryItems.isNotEmpty()
    val wishLabel = stringResource(if (canRemove) R.string.discover_remove_wish_named else R.string.discover_add_wish_named, item.title)
    val menuItems: (@Composable (closeMenu: () -> Unit) -> Unit)? =
        if (openRef == null && !canRemove && !canAdd && !canReject) null else { close ->
            openRef?.let { ref ->
                PhoneMenuItem(
                    text = { Text(stringResource(R.string.discover_open_library)) },
                    leadingIcon = { Icon(DulcetIcons.LibraryMusic, null) },
                    onClick = { close(); openLibrary(ref) },
                    modifier = Modifier.testTag("discover.openLibrary.${item.kind}.$index"),
                )
            }
            if (canRemove || canAdd) PhoneMenuItem(
                text = { Text(stringResource(if (canRemove) R.string.discover_remove_wish else R.string.discover_add_wish)) },
                leadingIcon = { Icon(if (canRemove) DulcetIcons.Requested else DulcetIcons.Request, null) },
                onClick = {
                    close()
                    if (canRemove) session.remove(checkNotNull(wish).key) { saveError = (it as? DiscoverResult.Failed)?.error }
                    else session.add(item, source) { saveError = (it as? DiscoverResult.Failed)?.error }
                },
                modifier = Modifier.testTag("discover.wish.${item.kind}.$index").semantics { contentDescription = wishLabel },
            )
            if (canReject) item.availability.libraryItems.forEachIndexed { refIndex, ref ->
                PhoneMenuItem(
                    text = { Text(stringResource(R.string.discover_reject)) },
                    leadingIcon = { Icon(DulcetIcons.Edit, null) },
                    onClick = {
                        close()
                        session.reject(item, ref, wish?.wish?.id) { saveError = (it as? DiscoverResult.Failed)?.error }
                    },
                    modifier = Modifier.testTag("discover.reject.${item.kind}.$index.$refIndex"),
                )
            }
        }
    AlbumCardVisual(
        title = item.title,
        subtitle = listOfNotNull(item.artist.takeUnless { omitArtist }, displayReleaseYear(item.year, item.releaseDate))
            .metadataLine().takeIf { it.isNotBlank() },
        modifier = Modifier.fillMaxWidth().testTag("discover.item.${item.kind}.$index"),
        artwork = {
            DiscoverArtwork(session, item.artworkId, item.title, null,
                Modifier.fillMaxWidth().aspectRatio(1f), entity = ArtworkEntity.Album,
                loadTag = "discover.item.${item.kind}.$index.artwork")
        },
        menuItems = menuItems,
        moreTag = "discover.card.menu.${item.kind}.$index".takeIf { menuItems != null },
        onClick = item.target?.let { target -> { openAlbum(target.mbid) } },
        captionStatus = {
            DiscoverAvailabilityText(item.availability, "discover.availability.${item.kind}.$index", compact = true)
            if (wish?.pending == true) Text(stringResource(R.string.discover_waiting), style = MaterialTheme.typography.bodySmall)
            (saveError ?: wish?.error)?.let { failure ->
                Text(stringResource(if (failure.retryable) R.string.discover_waiting else R.string.discover_not_saved),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

/** Match correction is the page's secondary action, kept behind the metadata overflow. */
@Composable
internal fun DiscoverRejectMenu(
    session: DiscoverWishlistSession,
    item: DiscoverItem,
    failed: (DiscoverFailure?) -> Unit,
) {
    val publication by session.publication.collectAsState()
    val access = publication?.access
    val wish = publication?.wishes?.firstOrNull {
        it.isFor(item.target) && !it.isRefused
    }
    if (access?.canRejectMatch != true || item.availability.libraryItems.isEmpty()) return
    var open by remember(session, item.id) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("discover.item.menu.${item.kind}.0")) {
            Icon(DulcetIcons.MoreVert, stringResource(R.string.discover_item_actions, item.title))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            item.availability.libraryItems.forEachIndexed { refIndex, ref ->
                PhoneMenuItem(
                    text = { Text(stringResource(R.string.discover_reject)) },
                    leadingIcon = { Icon(DulcetIcons.Edit, null) },
                    onClick = {
                        open = false
                        session.reject(item, ref, wish?.wish?.id) { failed((it as? DiscoverResult.Failed)?.error) }
                    },
                    modifier = Modifier.testTag("discover.reject.${item.kind}.0.$refIndex"),
                )
            }
        }
    }
}
