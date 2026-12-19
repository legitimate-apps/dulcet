package com.legitimateapps.dulcet.server.discover

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** One of an artist's recordings as an outside popularity source ranks it, most popular first: how often it was played, and by how many people. */
data class PopularRecording(val recordingMbid: String?, val title: String, val listens: Long, val listeners: Long = 0)

/**
 * Where an artist's popular songs come from. Kept this small so the source can move behind the
 * Connections layer as a capability without touching the ranking.
 *
 * [cachedTopRecordings] answers from what is already stored and never waits on the network: a
 * request's latency must not reveal whether another account opened the artist recently, and a
 * page load must not wait on an outside service. Null means no stored answer; the caller ranks as
 * if popularity did not exist. Only the artist's MusicBrainz id ever goes upstream.
 */
interface ArtistPopularity {
    suspend fun cachedTopRecordings(artistMbid: String): List<PopularRecording>?
    /** Asks for these artists to be fetched in the background; returns at once. */
    fun refresh(artistMbids: Collection<String>) {}
}

/** Runs [lookup] for each queued artist id, one at a time; an id already waiting is not queued twice. */
internal class ArtistLookupQueue(private val scope: CoroutineScope, private val lookup: suspend (String) -> Unit) : AutoCloseable {
    private val queued = ConcurrentHashMap.newKeySet<String>()
    private val work = Channel<String>(Channel.UNLIMITED)
    /** Test hook: called after each background lookup finishes, whatever its outcome. */
    @Volatile var after: ((String) -> Unit)? = null

    init {
        scope.launch {
            for (id in work) {
                try { lookup(id) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { }
                finally { queued.remove(id); after?.invoke(id) }
            }
        }
    }

    fun add(artistMbids: Collection<String>) = artistMbids.mapNotNull(::mbidOrNull).forEach { if (queued.add(it)) work.trySend(it) }
    override fun close() { work.close(); scope.cancel() }
}

/**
 * ListenBrainz popularity, stored in the Discover cache. A request reads only the cache; a miss
 * (or an answer past its week) queues the artist for one background worker, which goes through
 * the shared polite queue one artist at a time. Every scan also queues each tagged artist, so a
 * library's artists are usually warm before anyone opens them. Each answer, stored or new, also
 * brings that artist's rows of [SongPopularity] up to date.
 */
class ListenBrainzArtistPopularity(
    private val client: ListenBrainzClient,
    private val songs: SongPopularity? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : ArtistPopularity, AutoCloseable {
    private val lookups = ArtistLookupQueue(scope) { id -> client.topRecordingsForArtist(id)?.let { songs?.store(id, it.value) } }
    /** Test hook: called after each background lookup finishes, whatever its outcome. */
    var afterRefresh: ((String) -> Unit)? by lookups::after

    override suspend fun cachedTopRecordings(artistMbid: String): List<PopularRecording>? {
        val id = mbidOrNull(artistMbid) ?: return null
        val cached = try { client.cachedTopRecordingsForArtist(id) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        if (cached == null || cached.age.stale) refresh(listOf(id))
        return cached?.value
    }

    override fun refresh(artistMbids: Collection<String>) {
        if (client.popularityConfigured) lookups.add(artistMbids)
    }

    /** Queues every artist the library tags with a MusicBrainz id; called after a scan commits and when the server starts. */
    fun refreshLibrary() {
        if (!client.popularityConfigured || songs == null) return
        // Off the scanner's thread: the read waits its turn rather than holding up the scan.
        scope.launch {
            songs.reconcile()
            refresh(songs.artistMbids())
        }
    }

    override fun close() = lookups.close()
}

/**
 * Artists similar to another, as ListenBrainz ranks them, most similar first. [cached] answers from
 * what is stored and never waits on the network; a miss or an answer past its week queues the
 * artist for the background worker. Only the artist's MusicBrainz id goes upstream.
 */
class SimilarArtists(
    private val client: ListenBrainzClient,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AutoCloseable {
    private val lookups = ArtistLookupQueue(scope) { client.similarArtists(it) }
    /** Test hook: called after each background lookup finishes, whatever its outcome. */
    var afterRefresh: ((String) -> Unit)? by lookups::after

    /** Similar artists' MusicBrainz ids, or null when no answer is stored. */
    fun cached(artistMbid: String): List<String>? {
        val id = mbidOrNull(artistMbid) ?: return null
        val stored = client.cachedSimilarArtists(id)
        if (client.enabled && (stored == null || stored.age.stale)) lookups.add(listOf(id))
        return stored?.value?.mapNotNull { it.externalIds[DiscoverKind.Artist.registryKey] }
    }

    override fun close() = lookups.close()
}
