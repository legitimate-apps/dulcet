package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlin.random.Random

/** A song whose file is on this device, with what AutoPlay needs to choose and name it. */
internal data class DeviceSong(
    val rawId: String,
    val title: String,
    val artistName: String? = null,
    val artistRawId: String? = null,
    val albumTitle: String? = null,
    val albumRawId: String? = null,
    val durationMilliseconds: Long? = null,
    val artworkKey: String? = null,
    val genre: String? = null,
) {
    val artist: String? get() = artistRawId ?: artistName?.lowercase()
}

/** What AutoPlay chooses from while the server can't be asked (§14.8). */
internal interface DeviceAutoplaySource {
    fun songs(serverId: String): List<DeviceSong>

    /** The song to match, on this device or not; null when the cache doesn't know it. */
    fun seed(serverId: String, rawId: String): DeviceSong?

    object None : DeviceAutoplaySource {
        override fun songs(serverId: String): List<DeviceSong> = emptyList()
        override fun seed(serverId: String, rawId: String): DeviceSong? = null
    }
}

internal class CachedDeviceAutoplaySource(private val database: DulcetDatabase) : DeviceAutoplaySource {
    override fun songs(serverId: String): List<DeviceSong> =
        database.seenCacheQueries.selectSongsOnDevice(serverId) { rawId, title, artist, artistRawId, album, albumRawId, duration, artwork, genre ->
            DeviceSong(rawId, title.orEmpty(), artist, artistRawId, album, albumRawId, duration, artwork, genre)
        }.executeAsList()

    override fun seed(serverId: String, rawId: String): DeviceSong? =
        database.seenCacheQueries.selectTrack(serverId, rawId).executeAsOneOrNull()?.let {
            DeviceSong(it.raw_id, it.title.orEmpty(), it.artist_name, it.artist_raw_id, it.album_title,
                it.album_raw_id, it.duration_milliseconds, it.artwork_key, it.genre)
        }
}

/**
 * Up to [count] of [songs] to follow [seed]: the same artist's first, then its genre's, then any, each in
 * a random order. An artist comes at most twice in a row while there is anyone else to play.
 * [playable] is asked only of songs about to be taken, since it may look at the file.
 */
internal fun songsLike(
    seed: DeviceSong?,
    songs: List<DeviceSong>,
    count: Int,
    random: Random,
    playable: (DeviceSong) -> Boolean,
): List<DeviceSong> {
    val left = songs.shuffled(random).sortedBy {
        when {
            seed?.artist != null && it.artist == seed.artist -> 0
            seed?.genre != null && it.genre.equals(seed.genre, ignoreCase = true) -> 1
            else -> 2
        }
    }.toMutableList()
    val taken = mutableListOf<DeviceSong>()
    var artist = seed?.artist
    var inARow = 1
    while (taken.size < count && left.isNotEmpty()) {
        val other = if (artist != null && inARow >= 2) left.indexOfFirst { it.artist != artist } else 0
        val next = left.removeAt(other.coerceAtLeast(0))
        if (!playable(next)) continue
        inARow = if (next.artist == artist) inARow + 1 else 1
        artist = next.artist
        taken += next
    }
    return taken
}
