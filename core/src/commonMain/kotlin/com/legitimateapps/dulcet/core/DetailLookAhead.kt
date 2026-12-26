package com.legitimateapps.dulcet.core

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.abs

/**
 * Detail look-ahead (spec §16.13, CONF-87), so the first tap on an album opens instantly.
 *
 * When an album grid has been still for [LibraryReaderConfig.lookAheadSettleMillis], the reader
 * fetches `getAlbum` for the albums in the viewport and the next viewport-height beyond it,
 * most-central first, subject to all of:
 *
 * - at most [LibraryReaderConfig.lookAheadMaxPerViewport] per settled viewport and
 *   [LibraryReaderConfig.lookAheadInFlight] in flight, inside the reader's per-server bound;
 * - skipped for an album already `detail_complete` under the current epoch;
 * - online only, and never on a constrained network;
 * - cancelled as soon as its album leaves the look-ahead region.
 *
 * It is bounded by COUNT, not by scrolling speed: a fling that never settles fetches nothing,
 * because every viewport change cancels the pending settle before it fires.
 *
 * A list of playlists is read ahead the same way, each playlist once: where the server keeps two
 * libraries its picture is made of the covers of its songs (§18.6). One of more than
 * [PLAYLIST_AHEAD_SONGS] songs has the server's own picture until it is opened.
 */
internal class DetailLookAhead(private val reader: LibraryReader) {
    private data class Ahead(val rawId: String, val playlist: Boolean)

    private val permits = Semaphore(reader.config.lookAheadInFlight)
    private var settle: Job? = null
    private var owner: ReaderHandle? = null
    private val running = mutableMapOf<Ahead, Job>()

    fun viewportChanged(window: ReaderHandle, items: List<LibraryItem>, firstIndex: Int, lastIndex: Int) {
        settle?.cancel()
        settle = null
        owner = window
        if (items.isEmpty()) {
            leaveRegion(emptySet())
            return
        }
        val height = lastIndex - firstIndex + 1
        val end = minOf(items.lastIndex, lastIndex + height)
        val center = (firstIndex + lastIndex) / 2.0
        val ordered = (firstIndex..end)
            .sortedWith(compareBy({ abs(it - center) }, { it }))
            .mapNotNull { ahead(items[it]) }
        leaveRegion(ordered.toSet())
        if (!reader.online || reader.networkConstrained || reader.inBackground) return
        settle = reader.scope.launch {
            delay(reader.config.lookAheadSettleMillis)
            if (!reader.online || reader.networkConstrained || reader.inBackground) return@launch
            val epochKey = reader.sessionEpoch?.key
            // The per-viewport cap counts reads still running from an overlapping earlier settle:
            // every running read is inside this region (leaving it cancels them), so a sequence of
            // overlapping settles never has more than the cap outstanding (review nit).
            val budget = (reader.config.lookAheadMaxPerViewport - running.size).coerceAtLeast(0)
            ordered
                .filter { it !in running && needsDetail(it, epochKey) }
                .take(budget)
                .forEach(::fetch)
        }
    }

    private fun ahead(item: LibraryItem): Ahead? = when {
        item is LibraryItem.Album -> Ahead(item.rawId, playlist = false)
        item is LibraryItem.Playlist && item.twoLibraries && !item.local && (item.songCount ?: 0) in 1..PLAYLIST_AHEAD_SONGS -> Ahead(item.rawId, playlist = true)
        else -> null
    }

    private fun needsDetail(ahead: Ahead, epochKey: String?): Boolean {
        if (ahead.playlist) return reader.cache.listState(playlistDetailListKey(ahead.rawId)) == null
        val album = reader.cache.album(ahead.rawId) ?: return true
        if (album.row.gone) return false
        // Judged by the epoch the track list was read under, not the summary row (review S1); a
        // list read while the server scanned is never current.
        return !(album.detailComplete && epochKey != null && album.detailFetchedEpoch == epochKey)
    }

    private fun fetch(ahead: Ahead) {
        val job = reader.scope.launch {
            // No region re-check is needed once the permit is held: leaving the region cancels this
            // job, and a cancelled job cannot acquire the permit (review M4 — the check was dead).
            permits.withPermit {
                if (ahead.playlist) reader.readPlaylistAhead(ahead.rawId) else reader.readAlbumDetail(ahead.rawId)
            }
        }
        running[ahead] = job
        job.invokeOnCompletion { if (running[ahead] === job) running.remove(ahead) }
    }

    /** Cancels every look-ahead read of what is no longer in [next]. */
    private fun leaveRegion(next: Set<Ahead>) {
        running.filterKeys { it !in next }.values.toList().forEach(Job::cancel)
    }

    /** Its own screen is about to read it. */
    fun cancel(rawId: String, playlist: Boolean = false) {
        running.remove(Ahead(rawId, playlist))?.cancel()
    }

    fun cancelAll() {
        settle?.cancel()
        settle = null
        leaveRegion(emptySet())
    }

    fun windowClosed(window: ReaderHandle) {
        if (owner === window) {
            owner = null
            cancelAll()
        }
    }
}

private const val PLAYLIST_AHEAD_SONGS = 500
