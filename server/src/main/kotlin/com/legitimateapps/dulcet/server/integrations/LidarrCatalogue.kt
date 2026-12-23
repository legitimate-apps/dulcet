package com.legitimateapps.dulcet.server.integrations

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.discover.*
import com.legitimateapps.dulcet.server.wishlist.WishJobs
import java.util.LinkedHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject

/**
 * Albums the server doesn't have, found although MusicBrainz is busy. MusicBrainz is asked first; the connected
 * Lidarr only when that has no answer after [PATIENCE], and only while requests go to it. Both name albums by the
 * same ids, so either answer can be asked for. What was searched for is never logged, nor who searched.
 */
class LidarrCatalogue(private val ctx: ServerContext, private val clock: () -> Long = System::currentTimeMillis) : AutoCloseable {
    private class Kept(val at: Long, val albums: List<DiscoverItem>)
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val kept = object : LinkedHashMap<String, Kept>(16, .75f, true) { override fun removeEldestEntry(eldest: Map.Entry<String, Kept>) = size > 200 }
    @Volatile private var quietUntil = 0L
    override fun close() { background.cancel() }

    /** What MusicBrainz says, or Lidarr's answer where that is late or busy. Only MusicBrainz' own can be paged. */
    suspend fun albums(query: String, musicBrainz: suspend () -> Cached<UpstreamPage<DiscoverItem>>): Cached<UpstreamPage<DiscoverItem>> {
        if (ctx.wishJobs.delivery().to != WishJobs.LIDARR) return musicBrainz()
        // It goes on after Lidarr answered, so that the next time the answer is here.
        val first = background.async { runCatching { musicBrainz() } }
        withTimeoutOrNull(PATIENCE) { first.await() }?.getOrNull()?.let { return it }
        val second = background.async { ask(query) }
        // Whichever has something first; one that has nothing leaves it to the other.
        val quickest = if (first.isCompleted) second.await() else select { first.onAwait { it.getOrNull() }; second.onAwait { it } }
        return quickest ?: second.await() ?: first.await().getOrThrow()
    }

    private suspend fun ask(query: String): Cached<UpstreamPage<DiscoverItem>>? {
        val now = clock(); val key = query.trim().lowercase()
        val known = synchronized(kept) { kept[key] }?.takeIf { now - it.at < DiscoverCache.HOUR }
        val found = known ?: run {
            if (now < quietUntil) return null
            val lidarr = Lidarr.of(ctx.discoverHttp, ctx.wishJobs.connection()) ?: return null
            val rows = try { lidarr.rows("album/lookup", mapOf("term" to query), timeoutSeconds = 10) }
                catch (e: CancellationException) { throw e }
                // Its catalogue has one allowance for everything Lidarr does; a refusal leaves that to its own work.
                catch (_: Exception) { quietUntil = clock() + 60_000; return null }
            Kept(now, rows.mapNotNull(::album).take(100)).also { synchronized(kept) { kept[key] = it } }
        }
        if (found.albums.isEmpty()) return null
        return Cached(UpstreamPage(found.albums, found.albums.size, 0), CacheAge(found.at, (now - found.at) / 1000, false), "$GENERATION${found.at}")
    }
    private fun album(row: JsonObject): DiscoverItem? {
        val id = mbidOrNull(row.text("foreignAlbumId")) ?: return null
        val artist = row["artist"] as? JsonObject; val date = row.text("releaseDate")?.take(10)?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) && !it.startsWith("0001") }
        return DiscoverItem(kind = DiscoverKind.Album, title = row.text("title")?.takeIf(String::isNotBlank)?.take(500) ?: return null, artist = artist?.text("artistName")?.take(500), year = date?.take(4)?.toInt(), releaseDate = date,
            externalIds = listOfNotNull(DiscoverKind.Album.registryKey to id, mbidOrNull(artist?.text("foreignArtistId"))?.let { DiscoverKind.Artist.registryKey to it }).toMap())
    }
    companion object {
        const val PATIENCE = 1_500L
        private const val GENERATION = "lidarr-"
        /** Whether an answer came from Lidarr, which has no next page. */
        fun wrote(generation: String) = generation.startsWith(GENERATION)
    }
}
