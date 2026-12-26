package com.legitimateapps.dulcet.library

import com.legitimateapps.dulcet.playback.playFromApp
import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryPlayability
import com.legitimateapps.dulcet.core.AndroidLibraryPublication
import com.legitimateapps.dulcet.core.AndroidLibraryUnavailableReason
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidQueueInsertion
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.CreditRole
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.core.SearchResultType
import com.legitimateapps.dulcet.playback.PlaybackBinding

/*
 * Playing from the library (spec §14.1), one implementation for the phone and the TV: an album from a
 * row, an artist's albums in the artist's order, and a home row's tracks. Each queue holds only what
 * the core says can play now (§16.14), so a track this device cannot play offline is never queued.
 */

/**
 * The album in [publication] queued from the track with [trackRawId], or from its first playable
 * track when [trackRawId] is null. False, and nothing played, when [publication] is not an album,
 * when nothing in it can play, or when the track with [trackRawId] cannot play: a chosen track that
 * cannot play never starts a different one. Pressed before the playback service is bound, the play is
 * held by [playback] and made once it binds; [started] runs when the queue is handed to the controller.
 */
public fun playAlbum(
    playback: PlaybackBinding,
    providerInstanceId: String,
    publication: AndroidLibraryPublication,
    trackRawId: String?,
    shuffle: Boolean = false,
    started: () -> Unit = {},
): Boolean {
    val album = publication.header as? AndroidLibraryItem.Album ?: return false
    val tracks = publication.playableTracks(providerInstanceId)
    if (tracks.isEmpty()) return false
    val start = if (trackRawId == null) 0 else tracks.indexOfFirst { it.rawId == trackRawId }
    if (start < 0) return false
    playback.play(providerInstanceId, if (shuffle) album.title else tracks[start].title.ifBlank { album.title }) { controller ->
        controller.playQueue(tracks, start, AndroidQueueSource.Album, album.title, album.rawId, shuffle)
        started()
    }
    return true
}

/**
 * Every album of the artist in [publication], each opened for its playable tracks, queued in the
 * artist's album order. [done] hears how it ended -- [ArtistPlayResult.Played] once the queue is
 * handed to the controller, which, before the playback service is bound, waits for it to bind. The
 * returned handle abandons the albums still opening and a play still waiting, so leaving the screen
 * starts nothing afterwards. Null, and nothing started, when the artist lists no album.
 */
public fun playArtist(
    playback: PlaybackBinding,
    library: LibrarySession,
    providerInstanceId: String,
    publication: AndroidLibraryPublication,
    shuffle: Boolean,
    done: (ArtistPlayResult) -> Unit,
): AutoCloseable? {
    val artist = publication.header as? AndroidLibraryItem.Artist ?: return null
    val albums = publication.items.filterIsInstance<AndroidLibraryItem.Album>()
    if (albums.isEmpty()) return null
    var collecting = true
    val job = playback.prepare(providerInstanceId, artist.name) {
        val details = library.albumsForPlayback(albums.map { it.rawId })
        val tracks = details.flatMap { it.playableTracks(providerInstanceId) }
        if (tracks.isEmpty()) {
            collecting = false
            done(if (details.any { it.heldBackOffline() }) ArtistPlayResult.NeedsConnection else ArtistPlayResult.NothingPlayable)
            return@prepare null
        }
        return@prepare { controller ->
            collecting = false
            controller.playQueue(tracks, 0, AndroidQueueSource.Artist, artist.name, artist.rawId, shuffle)
            done(ArtistPlayResult.Played)
        }
    }
    job.invokeOnCompletion { if (collecting) done(ArtistPlayResult.Cancelled) }
    return AutoCloseable { if (collecting) job.cancel() }
}

/** How playing an artist ended, for the line an artist screen shows when nothing played. */
public enum class ArtistPlayResult { Played, NeedsConnection, NothingPlayable, Cancelled }

/**
 * The playable tracks among a list's [items] — a home row holding tracks, the favourites, a genre's
 * songs — queued from the one with [trackRawId], or from the first when it is null (Play and Shuffle),
 * as a library queue named [sourceName]. False, and nothing played, when that track cannot play now,
 * or nothing can. Held until the service binds, as for [playAlbum]; [started] runs when it is played.
 */
public fun playTracks(
    playback: PlaybackBinding,
    providerInstanceId: String,
    items: List<AndroidLibraryItem>,
    trackRawId: String?,
    sourceName: String,
    shuffle: Boolean = false,
    started: () -> Unit = {},
): Boolean {
    val tracks = items.filterIsInstance<AndroidLibraryItem.Track>()
        .filter { it.playability != AndroidLibraryPlayability.UnavailableOffline }
        .mapNotNull { it.toTrack(providerInstanceId) }
    val start = if (trackRawId == null) 0.takeIf { tracks.isNotEmpty() } ?: -1 else tracks.indexOfFirst { it.rawId == trackRawId }
    if (start < 0) return false
    playback.play(providerInstanceId, if (shuffle) sourceName else tracks[start].title.ifBlank { sourceName }) { controller ->
        controller.playQueue(tracks, start, AndroidQueueSource.Library, sourceName, null, shuffle)
        started()
    }
    return true
}

/**
 * What a tap in Songs queues: the tapped song with those around it in list order, up to 100 before
 * it and 499 after, of those that can play now (spec §14.1). Songs may hold 10,000, and every change
 * to a queue that long is written whole.
 */
public fun songsRun(songs: List<AndroidLibraryItem.Track>, trackRawId: String): List<AndroidLibraryItem.Track> {
    val playable = songs.filter { it.canBeQueued() }
    val index = playable.indexOfFirst { it.rawId == trackRawId }
    if (index < 0) return emptyList()
    return playable.subList(maxOf(0, index - 100), minOf(playable.size, index + 500))
}

/*
 * Play Next and Add to Queue from the library (spec §14.1), one implementation for the phone and the
 * TV. What is added is what a play would queue: only tracks the core says can play now (§16.14).
 */

/**
 * The album in [publication]'s playable tracks, added to the queue as the album's. With no queue to
 * add to they play instead. False when the addition was refused -- the surface says so -- or when
 * there is nothing to add or no playback service bound.
 */
public fun queueAlbum(
    playback: AndroidPlaybackController?,
    providerInstanceId: String,
    publication: AndroidLibraryPublication,
    insertion: AndroidQueueInsertion,
    forChoice: Long? = null,
): Boolean {
    val album = publication.header as? AndroidLibraryItem.Album ?: return false
    val tracks = publication.playableTracks(providerInstanceId)
    if (playback == null || tracks.isEmpty()) return false
    if (forChoice != null) return playback.addToQueue(tracks, insertion, AndroidQueueSource.Album, album.title, album.rawId, forChoice)
    return playback.queueFromApp(tracks, insertion, AndroidQueueSource.Album, album.title, album.rawId)
}

/**
 * One track added to the queue, attributed as [queueSource] says. [album] is the album the track is
 * shown on, if any, whose artwork and credits it borrows. False as for [queueAlbum].
 */
public fun queueTrack(
    playback: AndroidPlaybackController?,
    providerInstanceId: String,
    track: AndroidLibraryItem.Track,
    insertion: AndroidQueueInsertion,
    libraryName: String,
    album: AndroidLibraryItem.Album? = null,
): Boolean {
    if (playback == null || !track.canBeQueued()) return false
    val queued = track.toTrack(providerInstanceId, album) ?: return false
    val from = track.queueSource(album, libraryName)
    return playback.queueFromApp(listOf(queued), insertion, from.source, from.name, from.rawId)
}

internal fun AndroidPlaybackController.queueFromApp(
    tracks: List<AndroidTrack>, insertion: AndroidQueueInsertion, source: AndroidQueueSource,
    name: String, rawId: String? = null,
): Boolean {
    if (!additionStartsPlayback) return addToQueue(tracks, insertion, source, name, rawId)
    if (isClosed || tracks.isEmpty() || tracks.any { it.providerInstanceId != providerInstanceId }) return false
    playFromApp(tracks.first().title.ifBlank { name }) { it.playQueue(tracks, 0, source, name, rawId) }
    return true
}

/** Where a queued track says it came from (spec §14.1 `sourceContext`). */
public data class QueueSourceOf(val source: AndroidQueueSource, val name: String, val rawId: String?)

/**
 * A track added on its own comes from its album when it names one, or is shown on [album], and
 * otherwise from the library, called [libraryName] -- as the Apple shells attribute it.
 */
public fun AndroidLibraryItem.Track.queueSource(album: AndroidLibraryItem.Album?, libraryName: String): QueueSourceOf {
    val albumRawId = albumRawId?.takeIf { it.isNotBlank() } ?: album?.rawId
    return if (albumRawId == null) QueueSourceOf(AndroidQueueSource.Library, libraryName, null)
    else QueueSourceOf(AndroidQueueSource.Album, albumTitle?.takeIf { it.isNotBlank() } ?: album?.title ?: libraryName, albumRawId)
}

/** Whether a row may offer Play Next and Add to Queue: the track can play now. */
public fun AndroidLibraryItem.Track.canBeQueued(): Boolean =
    playability != AndroidLibraryPlayability.UnavailableOffline

/**
 * One search track added to the queue, attributed to the search (spec §14.1 `sourceContext`), exactly
 * as the Apple shells attribute a search result. False as for [queueTrack]; nothing is added, and the
 * surface says so, when the result is not a track, cannot play now, or no playback service is bound.
 */
public fun queueSearchResult(
    playback: AndroidPlaybackController?,
    providerInstanceId: String,
    result: SearchResultItem,
    insertion: AndroidQueueInsertion,
    searchName: String,
): Boolean {
    if (playback == null) return false
    val track = result.toQueueTrack(providerInstanceId) ?: return false
    return playback.queueFromApp(listOf(track), insertion, AndroidQueueSource.Search, searchName)
}

public fun SearchResultItem.toQueueTrack(providerInstanceId: String): AndroidTrack? {
    if (type != SearchResultType.Track) return null
    val artist = credits.singleOrNull { it.role == CreditRole.Artist }?.name?.takeIf { it.isNotBlank() }
    return AndroidTrack(providerInstanceId, id.rawId, title, artist, albumTitle?.takeIf { it.isNotBlank() },
        duration?.inWholeMilliseconds, artworkKey = artworkKey, albumRawId = albumRawId,
        artistRawId = credits.firstNotNullOfOrNull { it.id?.rawId },
        trackGainDb = trackGainDb, trackPeak = trackPeak)
}

/** An album whose tracks this device cannot play only because it is offline (§16.14). */
internal fun AndroidLibraryPublication.heldBackOffline(): Boolean =
    itemsUnavailableReason == AndroidLibraryUnavailableReason.NotCachedOffline || freshness.isOffline() ||
        items.any { (it as? AndroidLibraryItem.Track)?.playability == AndroidLibraryPlayability.UnavailableOffline }
