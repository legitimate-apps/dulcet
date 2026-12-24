package com.legitimateapps.dulcet.server.discover

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One of an artist's recordings as an outside popularity source ranks it, most popular first: how often it was played, and by how many people. */
data class PopularRecording(val recordingMbid: String?, val title: String, val listens: Long, val listeners: Long = 0)

/**
 * Looks up queued artists in the background, one at a time; one already waiting is not queued twice. What somebody is
 * looking at goes [first][add]; before each of the others passes [between], and
 * while the server is [busy] with people up to a minute more. An outside service that doesn't answer is left alone for a while and asked again.
 */
internal class ArtistLookupQueue(private val scope: CoroutineScope, private val tries: Int = 1, private val between: Long = 0, private val busy: () -> Boolean = { false }, private val lookup: suspend (String) -> Unit) : AutoCloseable {
    private val waiting = LinkedHashSet<String>()
    private val urgent = LinkedHashSet<String>()
    private var running: String? = null
    private val work = Channel<Unit>(Channel.CONFLATED)
    /** Test hook: called after each background lookup finishes, whatever its outcome. */
    @Volatile var after: ((String) -> Unit)? = null

    init {
        scope.launch {
            for (more in work) while (true) {
                if (between > 0) withTimeoutOrNull(between) { while (nobodyLooks()) work.receive() }
                if (busy()) withTimeoutOrNull(PAUSE) { while (nobodyLooks() && busy()) delay(1_000) }
                val id = next() ?: break
                try { for (left in tries - 1 downTo 0) if (done(id, left)) break }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { }
                finally { synchronized(waiting) { running = null }; after?.invoke(id) }
            }
        }
    }

    private suspend fun done(id: String, left: Int): Boolean {
        try { lookup(id); return true }
        catch (e: UpstreamUnavailable) { if (left == 0) return true; delay((e.retryAfterMillis ?: 0).coerceIn(PAUSE, 60 * PAUSE)) }
        return false
    }

    private fun nobodyLooks() = synchronized(waiting) { urgent.isEmpty() && waiting.isNotEmpty() }

    private fun next(): String? = synchronized(waiting) {
        val from = if (urgent.isNotEmpty()) urgent else waiting
        running = from.firstOrNull()?.also { from.remove(it) }
        running
    }

    fun add(ids: Collection<String>, first: Boolean = false) {
        synchronized(waiting) {
            for (id in ids) when {
                id == running || id in urgent -> {}
                first -> { waiting.remove(id); urgent.add(id) }
                else -> waiting.add(id)
            }
        }
        work.trySend(Unit)
    }
    override fun close() { scope.cancel(); work.close() }

    private companion object { const val PAUSE = 60_000L }
}

/** Artists' photos, whose names at Deezer come with [KnownSongs]. */
interface ArtistPhotos {
    /** Artists who have no photo and were asked about before pictures were kept. */
    fun candidates(): List<String>
    /** Whether nobody has a photo of the artist so far. */
    suspend fun missing(artist: String): Boolean
    /** Deezer has answered about the artist: brings the photo in if there was none. */
    suspend fun found(artist: String)
}

/**
 * What people outside know of the artists held here: the songs most people know each for, from Deezer ([KnownSongs]), and
 * how many listen to each, from ListenBrainz. [SongOrder] makes one order of the two.
 *
 * A request reads only what is stored: a page must not wait for an outside service, and how long an answer takes must not
 * tell whether somebody else opened the artist lately. An answer that is missing or old is fetched in the background,
 * at once for an artist somebody opens. After a scan and at the start that goes for every artist, so most are known before
 * anyone opens them. Every answer also brings the artist's rows of [SongPopularity] up to date. The artist's MusicBrainz
 * id goes to ListenBrainz and the name to Deezer, nothing else, and only where a ListenBrainz token is set up.
 */
class ArtistPopularity(
    private val listenBrainz: ListenBrainzClient,
    internal val known: KnownSongs,
    private val songs: SongPopularity,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    between: Long = 4_000,
    busy: () -> Boolean = { false },
    private val photos: ArtistPhotos? = null,
) : AutoCloseable {
    private val counts = ArtistLookupQueue(scope) { mbid ->
        listenBrainz.topRecordingsForArtist(mbid)?.let { answer -> songs.artists(mbid).forEach { store(it, answer.value) } }
    }
    // A library's worth of artists takes an hour or so the first time: nobody waits for it, and Deezer isn't ours to hurry.
    private val lists = ArtistLookupQueue(scope, tries = 3, between = between, busy = busy) { artist ->
        if (known.due(listOf(artist)).isEmpty() && photos?.missing(artist) != true) return@ArtistLookupQueue
        known.ask(artist)
        photos?.found(artist)
        rank(artist)
        val mbid = songs.mbid(artist)
        val counted = mbid?.let(::cached)
        if (mbid != null && counted == null) counts.add(listOf(mbid))
        // Without the answer its figures came from, an artist keeps them until it is here again.
        if (mbid == null || counted != null || !songs.hasFigures(artist)) store(artist, counted.orEmpty())
    }
    /** Test hooks: called after each background lookup at ListenBrainz and at Deezer finishes, whatever its outcome. */
    var afterRefresh: ((String) -> Unit)? by counts::after
    internal var afterKnown: ((String) -> Unit)? by lists::after

    // Both queues may bring news of one artist at the same time; the later must see what the earlier one stored.
    @Synchronized private fun store(artist: String, recordings: List<PopularRecording>) { songs.store(artist, recordings, known.of(artist)); rank(artist) }
    @Synchronized private fun rank(artist: String) = songs.rank(artist, known.ranked(artist))

    private fun cached(mbid: String): List<PopularRecording>? = listenBrainz.cachedTopRecordingsForArtist(mbid)?.value

    /** The [held] songs of the artist somebody opened, best known first. [artists] are the rows of that name, [mbid] the id if they share one. */
    fun order(artists: List<String>, mbid: String?, held: List<HeldSong>): List<RankedSong> {
        if (!listenBrainz.popularityConfigured) return emptyList()
        known.due(artists).takeIf { it.isNotEmpty() }?.let { lists.add(it, first = true) }
        val id = mbidOrNull(mbid)
        val counted = id?.let(listenBrainz::cachedTopRecordingsForArtist)
        if (id != null && (counted == null || counted.age.stale)) counts.add(listOf(id), first = true)
        return SongOrder.of(held, counted?.value.orEmpty(), artists.firstNotNullOfOrNull { known.of(it).ifEmpty { null } }.orEmpty())
    }

    /** Whether Deezer's ranks, which [SongPopularity.rank] keeps per song, are in for nearly the whole library. */
    fun rankedThroughout(): Boolean = known.rankedThroughout()
    fun isListed(artist: String): Boolean = known.isListed(artist)

    /** Queues every artist held here; called after a scan commits and when the server starts. */
    fun refreshLibrary() {
        if (!listenBrainz.popularityConfigured) return
        // Off the scanner's thread: the read waits its turn rather than holding up the scan.
        scope.launch {
            songs.reconcile()
            counts.add(songs.artistMbids().mapNotNull(::mbidOrNull))
            lists.add(known.due())
            photos?.let { lists.add(it.candidates()) }
        }
    }

    override fun close() { counts.close(); lists.close() }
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
