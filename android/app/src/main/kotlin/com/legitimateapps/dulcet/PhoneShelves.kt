package com.legitimateapps.dulcet

import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.core.ListenNowShelf.*
import com.legitimateapps.dulcet.library.*
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.ui.ArtworkEntity
import com.legitimateapps.dulcet.ui.androidTitle

/** The two pages made of shelves. Home has the listener's own music, New what is new or theirs to find; both in the iPhone's order. */
internal enum class ShelfPage(val tag: String, val title: Int, val shelves: List<ListenNowShelf>, val outside: List<String>) {
    Home("listenNow", R.string.tab_home,
        listOf(Recent, HearTheRest, Because1, Because2, Because3, DailyMix, RecentPlaylists, Frequent, Rediscover, Favourites, ArtistStation, GenreStation),
        listOf("similarArtists")),
    New("new", R.string.tab_new,
        listOf(NewSongs, NewReleases, Newest, Essentials, TopSongs, Christmas, HiRes, Random),
        listOf("topSongs", "topAlbums", "newReleases", "topPlaylists")),
}

/** The artist a "Because you play" shelf is drawn from: the list's first member, not one of its albums. */
private fun ListenNowShelf.seed(items: List<AndroidLibraryItem>) = items.firstOrNull().takeIf { namesSeedArtist } as? AndroidLibraryItem.Artist

/** What a shelf lists. */
internal fun ListenNowShelf.listed(items: List<AndroidLibraryItem>) = if (seed(items) != null) items.drop(1) else items

/** The list behind a shelf's See all. */
private val ListenNowShelf.wholeList: String? get() = when (this) {
    Recent -> "recentlyPlayed"
    Frequent -> "mostPlayed"
    Newest -> "recentlyAdded"
    else -> null
}

/** One shelf of the server's music. [leaveOut] stands above it already, on the page's card. */
@Composable
internal fun LibraryShelf(account: SearchAccount, shelf: ListenNowShelf, publication: AndroidLibraryPublication?, actions: PhoneActions,
    page: ShelfPage, myLibrary: MyLibrarySession?, leaveOut: AndroidLibraryItem? = null) {
    val tag = "${page.tag}.${shelf.wireName}"
    val all = publication?.items.orEmpty()
    val title = shelf.seed(all)?.let { stringResource(R.string.shelf_because_you_play, it.name) }
        ?: if (shelf == Newest) stringResource(R.string.new_just_added) else shelf.androidTitle()
    val items = shelf.listed(all)
    Column(Modifier.fillMaxWidth().testTag(tag)) {
        val whole = shelf.wholeList?.takeIf { items.isNotEmpty() }
        DulcetSectionHeader(title, onSeeAll = whole?.let { { actions.openRoute(it) } }, seeAllTag = "$tag.seeAll")
        if (items.isEmpty()) {
            RowPlaceholder(Modifier.testTag("$tag.loading"), cardWidth = railTileWidthDp())
            return@Column
        }
        val tracks = items.filterIsInstance<AndroidLibraryItem.Track>()
        if ((shelf == NewSongs || shelf == TopSongs) && tracks.isNotEmpty()) {
            SongColumns("$tag.items", tracks.size) { index ->
                ShelfSong(account, tracks[index], (index + 1).takeIf { shelf == TopSongs }, "$tag.item.$index", myLibrary) {
                    actions.playTracks(items, tracks[index].rawId, title)
                }
            }
            return@Column
        }
        val shown = if (items.size > 1) items.filter { it != leaveOut } else items
        LazyRow(Modifier.testTag("$tag.items"), state = rememberRailState(shown.firstOrNull()?.rawId), contentPadding = PaddingValues(horizontal = DulcetSpacing.pageGutter),
            horizontalArrangement = Arrangement.spacedBy(DulcetSpacing.cardGap)) {
            itemsIndexed(shown, key = { _, item -> item::class.simpleName + item.rawId }) { position, item ->
                val card = "$tag.item.$position"
                AlbumCard(account, item, Modifier.railTileWidth().testTag(card), library = libraryAction(myLibrary, item, card)) {
                    when (item) {
                        is AndroidLibraryItem.Album -> actions.openAlbum(item.rawId)
                        is AndroidLibraryItem.Artist -> actions.openArtist(item.rawId)
                        is AndroidLibraryItem.Track -> actions.playTracks(items, item.rawId, title)
                        is AndroidLibraryItem.Playlist -> actions.openPlaylist(item.rawId)
                        else -> Unit
                    }
                }
            }
        }
    }
}

/** A row whose newest comes in at the front, and in sight: left to itself the row would stay on the old first one. */
@Composable
internal fun rememberRailState(first: Any?): LazyListState {
    val rail = rememberLazyListState()
    val shown = remember { arrayOfNulls<Any>(1) }
    SideEffect {
        if (shown[0] != null && shown[0] != first && !rail.canScrollBackward) rail.requestScrollToItem(0)
        shown[0] = first
    }
    return rail
}

/** Songs four to a column, the next column in sight. */
@Composable
internal fun SongColumns(tag: String, count: Int, song: @Composable (Int) -> Unit) {
    val rail = rememberLazyListState()
    LazyRow(Modifier.fillMaxWidth().testTag(tag), state = rail, flingBehavior = rememberSnapFlingBehavior(rail, SnapPosition.Start)) {
        items((0 until count step SONGS_PER_COLUMN).toList(), key = { it }) { start ->
            Column(Modifier.width(songColumnWidth())) {
                for (index in start until minOf(start + SONGS_PER_COLUMN, count)) song(index)
            }
        }
    }
}

private const val SONGS_PER_COLUMN = 4

@Composable
private fun ShelfSong(account: SearchAccount, song: AndroidLibraryItem.Track, rank: Int?, tag: String, myLibrary: MyLibrarySession?, play: () -> Unit) {
    val title = song.displayTitle()
    val target = AndroidLibraryEntity(AndroidLibraryEntityKind.Track, song.rawId)
    val membership = myLibrary?.let { membershipOf(it, target) }
    RankedMediaRow(rank, title, Modifier.testTag(tag), titleMaxLines = if (isLargeText()) 2 else 1,
        artwork = { Artwork(account, song.artworkKey, title, DulcetSizes.rowArt, entity = ArtworkEntity.Song) },
        supporting = song.artistName?.let { name -> { MetadataText(name, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        trailing = membership?.let { { MembershipButton(it, "$tag.library") { myLibrary.toggleMembership(target, it) } } },
        onClick = play)
}
