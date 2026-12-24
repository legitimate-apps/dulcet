package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs

/** A song as this device knows it. */
internal data class HeldSong(
    val rawId: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val durationMilliseconds: Long,
)

/** The server's answer about each asked id, under the identity it gave in the same exchange; null is "no such song". */
internal data class HeldSongAnswers(val serverIdentity: String, val songs: Map<String, CacheTrackRecord?>)

internal sealed interface HeldSongResult {
    data class Answered(val answers: HeldSongAnswers) : HeldSongResult
    /** The server did not say. Never evidence either way. */
    data class Failed(val error: DomainError) : HeldSongResult
}

/**
 * Whether a server that answers with another identity still holds the library this device knows:
 * its ids must still name the same songs. A server restored from a backup starts a new identity
 * over the same library, with songs added since missing and some retagged; another library must
 * never pass, because its ids would play other songs and take other songs' pending changes.
 * Dulcet Server gives a new song a random id, so another library matches none of them.
 */
internal object SameLibraryCheck {
    const val SAMPLE = 24
    const val DOWNLOADED = 12
    private const val DURATION_TOLERANCE_MILLIS = 3_000L

    /** Downloads first, then songs spread evenly over the rest; either part fills up for the other. */
    fun sample(database: DulcetDatabase, serverId: String): List<HeldSong> {
        val queries = database.serverDataQueries
        val downloaded = queries.selectComparableDownloadedSongIds(serverId).executeAsList()
        val others = queries.selectComparableOtherSongIds(serverId).executeAsList()
        val fromOthers = minOf(others.size, SAMPLE - minOf(downloaded.size, DOWNLOADED))
        val ids = spread(downloaded, minOf(downloaded.size, SAMPLE - fromOthers)) + spread(others, fromOthers)
        return ids.mapNotNull { id ->
            database.seenCacheQueries.selectTrack(serverId, id).executeAsOneOrNull()?.let {
                HeldSong(id, it.title.orEmpty(), it.artist_name, it.album_title, it.duration_milliseconds ?: return@let null)
            }
        }
    }

    /**
     * At least half must match, and of fewer than four all but one. An id that names another song
     * is counted as not matching; a second one shows another library, whatever the rest say.
     */
    fun isSame(held: List<HeldSong>, answers: Map<String, CacheTrackRecord?>): Boolean {
        if (held.isEmpty()) return false
        var matching = 0
        var otherSongs = 0
        held.forEach { song ->
            val answer = answers[song.rawId] ?: return@forEach
            val title = same(song.title, answer.title)
            val duration = answer.durationMilliseconds?.let { abs(it - song.durationMilliseconds) <= DURATION_TOLERANCE_MILLIS } == true
            val agreeing = listOf(title, duration, same(song.artist, answer.credits.firstOrNull()?.name),
                same(song.album, answer.albumTitle)).count { it }
            // A retag changes the words and a better file the length; both at once is another song.
            if (agreeing >= 3) matching += 1 else if (!title && !duration) otherSongs += 1
        }
        val needed = if (held.size < 4) maxOf(1, held.size - 1) else (held.size + 1) / 2
        return otherSongs < 2 && matching >= needed
    }

    private fun same(held: String?, answered: String?): Boolean =
        held.orEmpty().trim().equals(answered.orEmpty().trim(), ignoreCase = true)

    private fun spread(ids: List<String>, count: Int): List<String> = List(count) { ids[(it.toLong() * ids.size / count).toInt()] }
}

/**
 * The identities found to be another library, so that the songs are asked about once and not on
 * every background attempt. It lasts until the person answers or the server's identity changes
 * again; a relaunch asks afresh, since a server still reading its files answers for few of them.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object OtherLibraries {
    private val found = AtomicReference<Map<String, Pair<String, String>>>(emptyMap())

    fun holds(serverId: String, accepted: String, answered: String): Boolean =
        found.load()[serverId] == accepted to answered

    fun note(serverId: String, accepted: String, answered: String) = change { it + (serverId to (accepted to answered)) }

    fun forget(serverId: String) = change { it - serverId }

    private fun change(next: (Map<String, Pair<String, String>>) -> Map<String, Pair<String, String>>) {
        while (true) {
            val old = found.load()
            if (found.compareAndSet(old, next(old))) return
        }
    }
}
