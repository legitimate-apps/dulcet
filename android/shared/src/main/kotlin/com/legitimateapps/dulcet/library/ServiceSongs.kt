package com.legitimateapps.dulcet.library

import android.os.SystemClock
import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidQueueSource
import com.legitimateapps.dulcet.core.AndroidStreamingServices
import com.legitimateapps.dulcet.core.AndroidStreamingSongs
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.DiscoverItem
import com.legitimateapps.dulcet.core.DiscoverKind
import com.legitimateapps.dulcet.core.DiscoverLibraryRef
import com.legitimateapps.dulcet.core.StreamingWanted
import com.legitimateapps.dulcet.core.StreamingWantedAlbum
import com.legitimateapps.dulcet.playback.PlaybackBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** A song of a list from outside: the server's own (as a track or a library reference), or one the server lacks. */
public data class OutsideSong(
    val item: DiscoverItem,
    val ref: DiscoverLibraryRef? = null,
    val track: AndroidTrack? = null,
) {
    public val isLacking: Boolean get() = ref == null && track == null
}

/** The album such songs stand on: the service is asked for it once instead of for each song. */
public data class OutsideAlbum(
    val item: DiscoverItem,
    val trackCount: Int? = null,
)

/**
 * The songs outside the server's library that the person's streaming service plays, and the looking and
 * filling that put them into the queue. One owner per account (inside [StreamingServicesSession]); pages
 * only read [state]. Main thread only.
 */
public class ServiceSongs internal constructor(
    private val findSongs: suspend (List<StreamingWanted>, StreamingWantedAlbum?) -> AndroidStreamingSongs?,
    private val lookupLibrarySong: suspend (DiscoverLibraryRef) -> AndroidTrack?,
    private val canPlay: () -> Boolean,
    private val clockMillis: () -> Long = SystemClock::elapsedRealtime,
    private val waitMillis: suspend (Long) -> Unit = { delay(it) },
) : AutoCloseable {
    internal constructor(
        reader: AndroidLibraryReader,
        services: AndroidStreamingServices,
        canPlay: () -> Boolean,
    ) : this(
        findSongs = { wanted, album ->
            suspendCancellableCoroutine { waiting ->
                services.find(wanted, album) { if (waiting.isActive) waiting.resume(it.songs) }
            }
        },
        lookupLibrarySong = { ref ->
            suspendCancellableCoroutine { waiting ->
                reader.lookupLibrarySong(ref) { if (waiting.isActive) waiting.resume(it) }
            }
        },
        canPlay = canPlay,
    )

    public data class State(
        /** Songs found at a streaming service, by [DiscoverItem.id]. Never shrinks while services stay the same. */
        val found: Map<String, AndroidTrack> = emptyMap(),
        /** The song that was tapped and is still being looked for, by [DiscoverItem.id]. */
        val looking: String? = null,
    ) {
        public fun track(item: DiscoverItem): AndroidTrack? = found[item.id]

        /** Whether this song from outside is what plays now, from wherever it was started. */
        public fun isPlaying(item: DiscoverItem, playingTrack: AndroidTrack?): Boolean {
            if (item.kind != "song" || playingTrack == null || playingTrack.service == null) return false
            val isrc = item.serviceIsrc()
            return playingTrack.rawId == found[item.id]?.rawId || (isrc != null && isrc == playingTrack.isrc)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(State())
    public val state: StateFlow<State> = mutableState.asStateFlow()

    private val missing = mutableSetOf<String>()
    private val albums = mutableMapOf<String, Job>()
    private var playingJob: Job? = null
    private var fillingJob: Job? = null
    private var playGeneration = 0L

    /** The services changed, and with them what they have. */
    public fun forget() {
        albums.values.toList().forEach { it.cancel() }
        albums.clear()
        playingJob?.cancel(); playingJob = null
        fillingJob?.cancel(); fillingJob = null
        missing.clear()
        mutableState.value = State()
    }

    public fun track(item: DiscoverItem): AndroidTrack? = mutableState.value.track(item)

    /** A service that was out for a moment has none of them, so whoever opens or plays them asks anew. */
    public fun askAgain(items: List<DiscoverItem>) {
        for (item in items) missing.remove(item.id)
    }

    /**
     * Asks once for an album's missing songs when the album page opens. Does nothing without a
     * connected service or when no song is missing.
     */
    public fun findAlbum(items: List<DiscoverItem>, album: DiscoverItem, trackCount: Int?) {
        if (!canPlay() || items.isEmpty()) return
        val artist = album.artist?.takeIf { it.isNotBlank() } ?: return
        askAgain(items)
        launchAlbumFind(items, album, artist, trackCount)
    }

    /**
     * Plays [songs] from [start] as soon as that song is known, and puts the rest into the queue at
     * their place as they arrive. [otherwise] runs when a single tapped song isn't on the service;
     * without it, the next song is tried and [onNothingPlayable] runs if nothing is found in 30 s.
     */
    public fun play(
        songs: List<OutsideSong>,
        playback: PlaybackBinding,
        start: Int = 0,
        album: OutsideAlbum? = null,
        shuffle: Boolean = false,
        source: AndroidQueueSource = AndroidQueueSource.Library,
        sourceRawId: String? = null,
        name: String,
        onStarted: () -> Unit = {},
        otherwise: (() -> Unit)? = null,
        onNothingPlayable: () -> Unit = {},
    ) {
        if (start !in songs.indices) return
        stopPlaybackWork()
        val myPlay = ++playGeneration
        val servicesActive = canPlay()
        if (servicesActive) askAgain(songs.filter { it.isLacking }.map { it.item })
        val choice = playback.noteChoice()
        val initialController = playback.boundController
        val initialEpoch = initialController?.queueEpoch?.value
        val looked = mutableMapOf<Int, AndroidTrack>()
        val queued = mutableSetOf<Int>()
        var isSilent = false

        fun trackAt(at: Int): AndroidTrack? =
            songs[at].track ?: looked[at] ?: if (songs[at].ref == null && servicesActive) mutableState.value.found[songs[at].item.id] else null

        fun take(onlyHere: Boolean = false): List<Pair<Int, AndroidTrack>> {
            val fresh = songs.indices.mapNotNull { at ->
                if (at in queued) return@mapNotNull null
                if (onlyHere && songs[at].isLacking) return@mapNotNull null
                trackAt(at)?.let { at to it }
            }
            for ((at, _) in fresh) queued.add(at)
            return fresh
        }

        fun currentOrder(): List<String> = songs.indices.map { trackAt(it)?.rawId ?: "" }

        suspend fun lookUp(at: Int) {
            val ref = songs[at].ref ?: return
            val resolved = lookupLibrarySong(ref) ?: return
            looked[at] = resolved
        }

        suspend fun findFirst(orderSlice: List<Int>) {
            val at = orderSlice.firstOrNull() ?: return
            if (songs[at].ref != null) { lookUp(at); return }
            if (!servicesActive || isSilent) return
            mutableState.update { it.copy(looking = songs[at].item.id) }
            try {
                val lacking = orderSlice.filter { songs[it].isLacking }.map { songs[it].item }
                if (album != null) {
                    val lackingIds = lacking.mapTo(HashSet()) { it.id }
                    val earlier = songs.filter { it.isLacking && it.item.id !in lackingIds }.map { it.item }
                    findOnAlbum(lacking + earlier, album.item, album.trackCount) { trackAt(at) == null }
                }
                if (trackAt(at) == null) find(lacking, album = null, filling = false) { false }
                // The first answer can be about songs behind it.
                if (trackAt(at) == null) isSilent = !find(listOf(songs[at].item), album = null, filling = false) { true }
            } finally {
                mutableState.update { if (it.looking == songs[at].item.id) it.copy(looking = null) else it }
            }
        }

        fun startFilling(controller: AndroidPlaybackController, epoch: Long, startedChoice: Int, from: Int) {
            fillingJob?.cancel()
            val fill = scope.launch {
                val parent = coroutineContext[Job]
                val watchChoices = launch {
                    playback.choiceFlow.first { it != startedChoice }
                    parent?.cancel()
                }
                val watchEpoch = launch {
                    controller.queueEpoch.first { it != epoch }
                    parent?.cancel()
                }
                fun flush() {
                    if (playGeneration != myPlay || controller.queueEpoch.value != epoch || playback.choices != startedChoice) return
                    val fresh = take()
                    if (fresh.isEmpty()) return
                    val placed = controller.place(fresh, currentOrder(), source, name, sourceRawId, expectedEpoch = epoch)
                    if (!placed && controller.queueEpoch.value != epoch) parent?.cancel()
                }
                try {
                    flush()
                    coroutineScope {
                        launch {
                            var count = 0
                            for (at in songs.indices) {
                                if (trackAt(at) != null || songs[at].ref == null) continue
                                lookUp(at)
                                currentCoroutineContext().ensureActive()
                                if (count++ % LOOKUP_BATCH == 0) flush()
                            }
                            flush()
                        }
                        if (servicesActive) launch {
                            // Those that come next are looked for first.
                            val orderFromStart = (from until songs.size) + (0 until from)
                            val lacking = orderFromStart.filter { songs[it].isLacking }.map { songs[it].item }
                            if (album != null) {
                                findOnAlbum(lacking, album.item, album.trackCount) { flush(); true }
                                flush()
                            }
                            find(lacking, album = null, filling = true) { flush(); true }
                            flush()
                        }
                    }
                    flush()
                } finally {
                    watchChoices.cancel()
                    watchEpoch.cancel()
                }
            }
            fillingJob = fill
        }

        val job = scope.launch {
            val parent = coroutineContext[Job]
            val watchChoices = launch {
                playback.choiceFlow.first { it != choice }
                parent?.cancel()
            }
            val watchEpoch = if (initialController != null && initialEpoch != null) launch {
                initialController.queueEpoch.first { it != initialEpoch }
                parent?.cancel()
            } else null
            try {
                // Shuffle starts with one that is here when any is.
                val order = if (shuffle) {
                    songs.indices.shuffled().sortedBy {
                        when {
                            songs[it].track != null || songs[it].ref != null -> 0
                            trackAt(it) != null -> 1
                            else -> 2
                        }
                    }
                } else {
                    (start until songs.size).toList()
                }
                val began = clockMillis()
                for (place in order.indices) {
                    // A service that has hardly any of them would keep the listener waiting for minutes.
                    if (clockMillis() - began > FIRST_SONG_TIMEOUT_MILLIS) break
                    val at = order[place]
                    if (trackAt(at) == null) findFirst(order.subList(place, order.size))
                    currentCoroutineContext().ensureActive()
                    if (playGeneration != myPlay || playback.choices != choice) return@launch
                    if (initialController != null && initialEpoch != null && initialController.queueEpoch.value != initialEpoch) return@launch
                    val first = trackAt(at)
                    if (first != null) {
                        // When shuffling and a server song is ready, start with server songs so the
                        // first played track is guaranteed to be here; already-found service tracks follow via place().
                        val initial = take(onlyHere = shuffle && !songs[at].isLacking)
                        val startIndex = initial.indexOfFirst { it.first == at }.coerceAtLeast(0)
                        val tracks = initial.map { it.second }
                        watchChoices.cancel()
                        watchEpoch?.cancel()
                        playback.play { controller ->
                            if (playGeneration != myPlay) return@play
                            controller.playQueue(tracks, startIndex, source, name, sourceRawId, shuffle = shuffle)
                            val startedEpoch = controller.queueEpoch.value
                            val startedChoice = playback.choices
                            onStarted()
                            if (queued.size < songs.size) startFilling(controller, startedEpoch, startedChoice, at)
                        }
                        return@launch
                    }
                    if (otherwise != null && !isSilent) {
                        otherwise()
                        return@launch
                    }
                    if (otherwise != null) break
                }
                onNothingPlayable()
            } finally {
                watchChoices.cancel()
                watchEpoch?.cancel()
            }
        }
        playingJob = job
    }

    /** Stops any looking or filling currently in flight. */
    public fun stopPlaybackWork() {
        playingJob?.cancel(); playingJob = null
        fillingJob?.cancel(); fillingJob = null
        if (mutableState.value.looking != null) mutableState.update { it.copy(looking = null) }
    }

    override fun close() {
        forget()
        scope.cancel()
    }

    private fun isOpen(item: DiscoverItem): Boolean =
        item.kind == "song" && !item.artist.isNullOrBlank() && item.id !in mutableState.value.found && item.id !in missing

    private fun albumKey(items: List<DiscoverItem>, album: DiscoverItem): String =
        album.id + "#" + (items.minOfOrNull { it.id } ?: "")

    private fun launchAlbumFind(items: List<DiscoverItem>, album: DiscoverItem, artist: String, trackCount: Int?): Job {
        val key = albumKey(items, album)
        albums[key]?.takeIf { it.isActive }?.let { return it }
        val job = scope.launch {
            try {
                find(items, StreamingWantedAlbum(album.title, artist, trackCount), filling = false) { true }
            } finally {
                if (albums[key] === coroutineContext[Job]) albums.remove(key)
            }
        }
        albums[key] = job
        return job
    }

    /**
     * Looks for an album's songs; whoever comes meanwhile waits for the same answer. An album the
     * service doesn't have says nothing of its songs, so each can still be looked for by itself.
     */
    private suspend fun findOnAlbum(items: List<DiscoverItem>, album: DiscoverItem, trackCount: Int?, goesOn: () -> Boolean) {
        val key = albumKey(items, album)
        val existing = albums[key]?.takeIf { it.isActive }
        if (existing != null) {
            existing.join()
            return
        }
        val artist = album.artist?.takeIf { it.isNotBlank() } ?: return
        val job = scope.launch {
            try {
                find(items, StreamingWantedAlbum(album.title, artist, trackCount), filling = false, goesOn = goesOn)
            } finally {
                if (albums[key] === coroutineContext[Job]) albums.remove(key)
            }
        }
        albums[key] = job
        try {
            job.join()
        } catch (cancelled: CancellationException) {
            job.cancel()
            throw cancelled
        }
    }

    /**
     * Looks for those not known yet, in the order they would play. [goesOn] is asked after every
     * answer. False when the server or the service kept silent.
     */
    private suspend fun find(
        items: List<DiscoverItem>,
        album: StreamingWantedAlbum?,
        filling: Boolean,
        goesOn: () -> Boolean,
    ): Boolean {
        var stalled = 0
        var silent = 0
        val silentLimit = if (filling) LONG_PATIENCE else PATIENCE
        while (currentCoroutineContext().isActive && stalled < PATIENCE && silent < silentLimit) {
            val asked = HashSet<String>()
            val next = items.filter { isOpen(it) && asked.add(it.id) }.take(MOST)
            if (next.isEmpty()) return true
            val wanted = next.map { item ->
                StreamingWanted(item.id, item.artist.orEmpty(), item.title, item.serviceIsrc())
            }
            val answer = findSongs(wanted, album)
            currentCoroutineContext().ensureActive()
            if (answer != null && (answer.songs.isNotEmpty() || answer.missing.isNotEmpty())) {
                stalled = 0
                silent = 0
                if (answer.songs.isNotEmpty()) {
                    mutableState.update { it.copy(found = it.found + answer.songs) }
                }
                missing.addAll(answer.missing)
            } else if (answer != null) {
                stalled++
            } else {
                silent++
            }
            if (answer?.albumFound == false || !goesOn()) return answer != null
            // No answer at all comes back at once; one that found nothing yet has waited on the server.
            if (answer == null) waitMillis(if (silent <= PATIENCE) SILENT_SHORT_MILLIS else SILENT_LONG_MILLIS)
        }
        return false
    }

    private companion object {
        const val MOST = 25
        const val PATIENCE = 5
        /** Without the network a list that already plays keeps asking for about ten minutes. */
        const val LONG_PATIENCE = 24
        const val SILENT_SHORT_MILLIS = 1_000L
        const val SILENT_LONG_MILLIS = 30_000L
        const val FIRST_SONG_TIMEOUT_MILLIS = 30_000L
        const val LOOKUP_BATCH = 20
    }
}

internal fun DiscoverItem.serviceIsrc(): String? =
    target?.takeIf { it.kind == DiscoverKind.Song && it.mbid.startsWith("isrc:") }?.mbid?.removePrefix("isrc:")
