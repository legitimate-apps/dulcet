package com.legitimateapps.dulcet.core

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An album, an artist or a playlist that music was played from. */
public data class AndroidPlayingSource(val kind: AndroidQueueSource, val rawId: String)

public data class AndroidPlaybackState(
    val title: String = "",
    val phase: String = "Stopped",
    val positionMilliseconds: Long = 0,
    val durationMilliseconds: Long? = null,
    val queueEntryId: String? = null,
    val playbackSessionId: String? = null,
    val attemptId: String? = null,
    val error: DomainError? = null,
    val validatedBytesConsumed: Long = 0,
    val artist: String? = null,
    val album: String? = null,
    val artworkKey: String? = null,
    /** The user's transport intent for the current session, not proof of sound. */
    val playWhenReady: Boolean = false,
    val queue: List<AndroidQueueEntry> = emptyList(),
    val currentIndex: Int? = null,
    val repeatMode: AndroidRepeatMode = AndroidRepeatMode.Off,
    val shuffle: Boolean = false,
    val seekable: Boolean = false,
    /** Next and Previous move within the queue: false at its ends unless repeat-all wraps. */
    val canGoNext: Boolean = false,
    val canGoPrevious: Boolean = false,
    /** Previous would restart the current song: it is seekable and past the restart threshold. */
    val canRestart: Boolean = false,
    /**
     * The latest entry the queue moved past because its failure was the track's own (spec §12.12
     * rule 5). It is kept until another skip replaces it or the controller closes; how long it is
     * shown is the surface's decision, measured from [AndroidSkipNotice.postedAtElapsedMillis].
     */
    val skipNotice: AndroidSkipNotice? = null,
    /** The current attempt reads a downloaded file on this device, not the server (spec §14.5). */
    val playingDownload: Boolean = false,
    /**
     * Play Next and Add to Queue made while a new queue was loading, dropped because that queue never
     * started (spec §14.1). Kept until the surface has said so and calls
     * [AndroidPlaybackController.dismissDroppedAdditions], another drop replaces it, or the controller closes.
     */
    val droppedAdditions: AndroidDroppedAdditions? = null,
    /**
     * The selected song needs server contact that is not open (spec §13.1). The surface explains
     * the wait and offers Reconnect; a chosen connection's held selection follows automatic recovery.
     * Cleared by Connect/Reconnect, Stop, downloaded playback, or an authorized remote start,
     * including automatic recovery of the held selection and a new selection that supersedes it.
     */
    val needsReconnect: Boolean = false,
    val autoplayEnabled: Boolean = true,
    val autoplayActive: Boolean = false,
    val crossfadeSeconds: Int = 0,
    val sleepTimer: SleepTimerChoice? = null,
    val sleepRemainingMilliseconds: Long? = null,
    val queueConfirmation: AndroidQueueConfirmation? = null,
    /** The station the queue plays (spec §29.4), or null for every other queue. */
    val station: AndroidPlayingStation? = null,
    /** What the current song was chosen from: an album, a playlist, a list. */
    val sourceName: String? = null,
    /** The page the current song was played from, or null for a song played from none. */
    val source: AndroidPlayingSource? = null,
) {
    val hasSession: Boolean get() = playbackSessionId != null
}

/**
 * Where a downloaded song's local plan comes from: the account's download subsystem, which answers
 * null for a song with no complete, present download. Asked before anything is read from the
 * server, so a downloaded song starts with the network gone (spec §14.5).
 */
public fun interface AndroidLocalPlaybackSource {
    public suspend fun localPlan(rawId: String): LocalPlaybackPlan?

    /** Resolve and protect a file until this attempt releases it; probes use [localPlan]. */
    public suspend fun acquireLocalPlan(rawId: String): AndroidLocalPlaybackLease? = localPlan(rawId)?.let { resolved ->
        object : AndroidLocalPlaybackLease {
            override val plan: LocalPlaybackPlan = resolved
            override fun close() {}
        }
    }

    /** Quality-aware local lookup; default delegates for test fakes that ignore stream-cache quality. */
    public suspend fun acquireLocalPlan(
        rawId: String,
        requestedQuality: StreamingQuality,
        allowLowerQualityFallback: Boolean,
    ): AndroidLocalPlaybackLease? = acquireLocalPlan(rawId)

    /**
     * The downloaded song's own metadata, kept with its download (spec §16.13), or null. Read from
     * the device alone: a restored or offline entry that is downloaded is named with no request.
     */
    public suspend fun localTrack(rawId: String): AndroidTrack? = null

    /** Current local playability, without networking or disk IO, for shared queue policy. */
    public fun isLocallyPlayable(rawId: String): Boolean = kotlinx.coroutines.runBlocking(Dispatchers.IO) { localPlan(rawId) != null }

    public fun setProtectedRawIds(rawIds: Set<String>) {}

    /** A best-effort tee of the engine's actual response; a cache failure never fails playback. */
    public fun beginStreamCacheWrite(
        plan: RemotePlaybackWirePlan, status: Int, contentType: String?, exactLength: Long?, position: Long,
    ): AndroidStreamCacheWrite? = null
}

/** A local file held against eviction from resolution through the playback attempt's lifetime. */
public interface AndroidLocalPlaybackLease : AutoCloseable {
    public val plan: LocalPlaybackPlan
    override fun close()
}

/**
 * Whether this process may contact the account's server on the person's behalf (spec §13.1). A launch
 * into a saved account sends nothing until the person chooses Connect or Reconnect. Until then the
 * controller restores the queue from the device, paused; plays a downloaded song from its file; keeps
 * a finished play in the outbox; reads nothing for titles or cover art that the device has not kept;
 * and says a song that needs the server needs Reconnect ([AndroidPlaybackState.needsReconnect]). Once
 * open it drains the outbox, names the queue and prepares the restored entry, still paused.
 */
public interface AndroidServerContact {
    /** True when the connection is chosen and the saved server identity is verified. */
    public fun isOpen(): Boolean

    /** A foreground host chose this connection, even if verification is temporarily unavailable. */
    public fun isChosen(): Boolean = isOpen()

    /** Returns once [isOpen] is true; at once when it already is. */
    public suspend fun awaitOpen()

    /** Waits for an already chosen connection's in-flight identity probe, without choosing Connect. */
    public suspend fun awaitValidation() {}
}

/**
 * One automatic skip past a track that could not play. [sequence] tells two skips of the same
 * track apart; [title] is null when the skipped entry's title is not known, and the surface then
 * says "a track". [postedAtElapsedMillis] is on the monotonic clock and is never persisted.
 */
public data class AndroidSkipNotice(val sequence: Long, val title: String?, val postedAtElapsedMillis: Long)

/**
 * Additions held for a queue that never started -- it failed, was replaced by another play, or was
 * stopped while loading -- and so were never applied. [trackCount] counts the tracks of every such
 * addition; [sequence] tells two drops apart.
 */
public data class AndroidDroppedAdditions(val sequence: Long, val trackCount: Int)

/** Display metadata for one selectable song. Identity is the opaque pair; the rest is presentation. */
public data class AndroidTrack(
    val providerInstanceId: String,
    val rawId: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val durationMilliseconds: Long? = null,
    val artworkKey: String? = null,
    val albumRawId: String? = null,
    /** The streaming service a station plays this song from (spec §29.11), null for the library's own. */
    val service: String? = null,
    val isrc: String? = null,
    /** The first credited artist, where the song's own metadata names one by id. */
    val artistRawId: String? = null,
    val trackGainDb: Double? = null,
    val trackPeak: Double? = null,
) {
    init {
        require(providerInstanceId.isNotBlank())
        require(rawId.isNotBlank())
    }
}

/** One Up Next row. [queueEntryId] addresses it; the same song may appear more than once. */
public data class AndroidQueueEntry(val queueEntryId: String, val track: AndroidTrack, val isAutoplay: Boolean = false)

/** An edit that has taken effect, claimed once by the foreground surface. */
public data class AndroidQueueConfirmation(val sequence: Long, val insertion: AndroidQueueInsertion, val trackCount: Int)

public enum class AndroidQueueSource { Album, Artist, Playlist, Library, Search }

/** Where [AndroidPlaybackController.addToQueue] puts tracks: straight after the current entry, or at the end. */
public enum class AndroidQueueInsertion { PlayNext, AddToQueue }

public enum class AndroidRepeatMode { Off, All, One }

/** Service-owned composition root. Core policy, queue identities and outbox are reused unchanged. */
public class AndroidPlaybackController internal constructor(
    context: Context,
    @Volatile private var account: PlaybackEndpointAccount,
    private val boundaries: AndroidPlaybackControllerBoundaries?,
    private val localPlans: AndroidLocalPlaybackSource? = boundaries?.localPlans,
    /** Null: the server may always be contacted, as for an account connected in this process. */
    private val serverContact: AndroidServerContact? = null,
) : AutoCloseable {
    init { require(MediaBindingIdentity.isValidAccount(account)) { "Invalid media binding" } }

    public constructor(context: Context, account: PlaybackEndpointAccount) : this(context, account, boundaries = null, localPlans = null)
    public constructor(context: Context, account: PlaybackEndpointAccount, localPlans: AndroidLocalPlaybackSource?) :
        this(context, account, boundaries = null, localPlans = localPlans)
    public constructor(
        context: Context,
        account: PlaybackEndpointAccount,
        localPlans: AndroidLocalPlaybackSource?,
        serverContact: AndroidServerContact?,
    ) : this(context, account, boundaries = null, localPlans = localPlans, serverContact = serverContact)
    private val untitledTitle = context.getString(R.string.playback_untitled)
    private val preferences = context.applicationContext.getSharedPreferences("listening-session", Context.MODE_PRIVATE)
    private val soundCheckPreferences = context.applicationContext.getSharedPreferences(SoundCheck.PREFERENCES_NAME, Context.MODE_PRIVATE)
    private var crossfadeSeconds = PlaybackCrossfade.decodeSeconds(preferences.getInt("crossfade-seconds", 0))
    private var soundCheckEnabled = soundCheckPreferences.getBoolean(SoundCheck.ENABLED_KEY, false)
    private var currentSoundCheck: Pair<PlaybackSessionId, Float?>? = null
    private var preloadedSoundCheck: Pair<PlaybackSessionId, Float?>? = null
    private val attemptGains = java.util.concurrent.ConcurrentHashMap<String, Float>()
    private val recentAttemptGainKeys = ArrayDeque<String>()
    private val sleepCountdown = SleepTimerCountdown()
    private var sleepTimer: SleepTimerChoice? = null
    private val timerHandler = Handler(Looper.getMainLooper())
    private var queueConfirmation: AndroidQueueConfirmation? = null
    private var confirmationSequence = 0L
    private var autoplayJob: Job? = null
    private var autoplayWait: Job? = null
    private var autoplayKey: String? = null
    private var autoplayRetryAt = 0L
    private var autoplayAuthenticationRefused = false
    private val autoplayRetry = Runnable { answerAutoplay() }
    private var autoplayTransport: KtorLibraryEndpointTransport? = null
    private val retiredNetworkClients = mutableListOf<() -> Unit>()
    private val timerTick = object : Runnable {
        override fun run() {
            if (closed || sleepTimer == null) return
            tickSleepTimer()
            if (sleepTimer != null) timerHandler.postDelayed(this, 250)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = boundaries?.store ?: DulcetDriverFactory(context.applicationContext).openDulcetDatabase()
    private val resumes = PersistentResumePositionStore(store.database)
    @Volatile private var serverAvailable = AndroidLibraryReader.currentFor(account.providerInstanceId)?.serverAvailableForPlayback ?: true
    private var remoteRetryAttempt: AttemptId? = null
    // Only the explicit remote selection being held for contact may admit unavailable entries.
    // Ordinary offline queues that can start locally still filter out remote-only tracks.
    private var heldQueueAuthorization: Long? = null
    private var networkAvailable = true
    private val queue = PlaybackQueueController(PersistentQueueStore(store.database), resumes,
        PlaybackIdentitySource { "$it:${UUID.randomUUID()}" }, canPlayItem = { item ->
            playsFromServer() || localPlans?.isLocallyPlayable(item.rawId) == true || item == preloadPlan?.androidItemId
        }, deviceSongs = CachedDeviceAutoplaySource(store.database))

    /** Whether the queue may count on the server; without it, only what is on this device plays. */
    private fun playsFromServer(): Boolean {
        // An explicit selection may be retained while this chosen connection revalidates.
        // This admits queue identity only; start() still gates every remote request.
        val reconnecting = serverContact?.isChosen() == true &&
            heldQueueAuthorization != null &&
            heldQueueAuthorization == AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        return networkAvailable && (serverAvailable || localPlans == null || reconnecting)
    }

    private fun retryWireTransport(transport: PlaybackEndpointTransport): PlaybackEndpointTransport =
        object : PlaybackEndpointTransport {
            private suspend inline fun <T> run(block: () -> T): T = try { block() }
            catch (first: Throwable) {
                if (!first.isNetworkChanged()) throw first
                try { block() }
                catch (second: Throwable) {
                    if (second.isNetworkChanged()) throw AuthenticatedEndpointFailure(DomainError.Transport.Unreachable)
                    throw second
                }
            }
            override suspend fun get(endpoint: String, parameters: Map<String, String>,
                options: AuthenticatedEndpointRequestOptions) = run { transport.get(endpoint, parameters, options) }
            override suspend fun postJson(endpoint: String, parameters: Map<String, String>,
                jsonBody: String) = run { transport.postJson(endpoint, parameters, jsonBody) }
            override fun close() = transport.close()
        }

    private var wire = PlaybackWireClient(account, retryWireTransport(
        boundaries?.wireTransport?.invoke(account)
            ?: KtorPlaybackEndpointTransport(account, null, null, systemHostResolver())))
    /** The person's streaming quality and the network the service last reported (spec §12.5). */
    private val streamingQuality = StreamingQualityPolicy()
    private val speedEstimator = PlaybackSpeedEstimator()
    private val sourceRates = mutableMapOf<ProviderItemId, Int>()
    @Volatile private var serverMp3Ranges: Boolean? = null
    @Volatile private var serverTranscodeOffset: Boolean? = null
    private var mp3RangesJob: Job? = null
    private var currentRead: QualityRead? = null
    private var preloadRead: QualityRead? = null
    private var automaticRetry: Pair<PlaybackSessionId, StreamingQuality>? = null
    private var committedQuality: Pair<PlaybackSessionId, StreamingQuality>? = null
    private var originalOnlySession: PlaybackSessionId? = null
    private var successorChoice: SuccessorChoice? = null
    private var successorBytes: Long = 0L
    private var choiceStartSeconds: Double = 0.0
    private var seekBufferingAttempt: AttemptId? = null
    private var seekCompletedAtSeconds: Double = 0.0
    private var lighterAhead: LighterAhead? = null
    private var qualitySwapFloorMs: Pair<PlaybackSessionId, Long>? = null
    private val lighterResources = mutableMapOf<AttemptId, AndroidLighterAheadResource>()
    private val measuredResources = mutableMapOf<AttemptId, AndroidMeasuredPlaybackResource>()

    private class QualityRead(
        var attemptId: AttemptId,
        val sessionId: PlaybackSessionId,
        val itemId: ProviderItemId,
        val container: AudioContainer?,
        val durationMs: Long?,
        val quality: StreamingQuality,
        val fromTheTop: Boolean,
    ) {
        var committed: Boolean = false
        val opening: OpeningSpeedAccumulator = OpeningSpeedAccumulator()
        var meter: AndroidMeasuredPlaybackResource? = null
    }

    private data class SuccessorChoice(
        val sessionId: PlaybackSessionId,
        val itemId: ProviderItemId,
        val quality: StreamingQuality,
        val replaced: Boolean,
        val chosenAtSeconds: Double,
    )

    private class LighterAhead(
        val sessionId: PlaybackSessionId,
        val read: QualityRead,
        var resolveJob: Job? = null,
        var plan: RemotePlaybackWirePlan? = null,
        var resource: AndroidLighterAheadResource? = null,
        var failed: Boolean = false,
    )

    private fun isPlanRangeable(plan: PlaybackPlan): Boolean = when (plan) {
        is AndroidLocalPlaybackPlan -> true
        is RemotePlaybackWirePlan -> !plan.isTranscoded() ||
            (serverMp3Ranges == true && plan.expectedContainer == AudioContainer.Mp3 &&
                plan.resolutionRequest.legacyTimeOffset == null)
        else -> false
    }

    private fun discoverMp3Ranges() {
        if (closed || streamingQuality.currentQuality != StreamingQuality.Automatic ||
            (serverMp3Ranges != null && serverTranscodeOffset != null) ||
            mp3RangesJob?.isActive == true || !contactOpen()) return
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        mp3RangesJob = scope.launch {
            val extensions = wire.readOpenSubsonicExtensionsOrNull()
            if (!closed && authorization == AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) && extensions != null) {
                serverMp3Ranges = 1 in extensions["dulcetMp3Ranges"].orEmpty()
                serverTranscodeOffset = 1 in extensions["transcodeOffset"].orEmpty()
            }
        }
    }

    private fun sourceRate(itemId: ProviderItemId, container: AudioContainer?): Int =
        sourceRates[itemId] ?: if (container == AudioContainer.Flac) PlaybackSpeedEstimator.USUAL_FLAC_KBPS else 0

    private fun measuredQuality(
        itemId: ProviderItemId,
        container: AudioContainer?,
        speedOverride: Int? = null,
    ): StreamingQuality = speedEstimator.resolvedQuality(
        sourceKbps = sourceRate(itemId, container),
        pagePaceKbps = ConnectionNetworkEvents.paceKbps(),
        speedOverride = speedOverride,
    )

    private fun isPlayingSongReading(): Boolean {
        val plan = activePlan ?: return false
        if (plan is AndroidLocalPlaybackPlan) return false
        if (activeDataSourceFactory?.isHeld == true) return false
        val activePrefetch = plan.androidAttemptId?.let(prefetchResources::get)
        if (activePrefetch != null) {
            if (activePrefetch.isComplete) return false
            if (activePumpJob?.isActive == true) return true
        }
        val real = exo.asRealExoPlayer() ?: return false
        if (real.duration != C.TIME_UNSET && real.duration > 0 && real.bufferedPosition >= real.duration - 500L) return false
        return real.isLoading
    }

    private fun hasSufficientLocalPrefetch(read: QualityRead): Boolean {
        val prefetch = prefetchResources[read.attemptId] ?: return false
        if (prefetch.isComplete) return true
        val rate = if (read.quality == StreamingQuality.Original) {
            sourceRate(read.itemId, read.container).takeIf { it > 0 } ?: return false
        } else {
            PlaybackSpeedEstimator.qualityKbps(read.quality)
        }
        val bufferedMs = exo.asRealExoPlayer()?.let { (it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) } ?: 0L
        val unreadSec = prefetch.unreadContiguousBytes * 0.008 / rate
        return (bufferedMs / 1_000.0) + unreadSec >= 10.0
    }

    private fun seekSettledAfterSeek(): Boolean {
        val at = seekCompletedAtSeconds
        if (at <= 0.0) return true
        val fresh = speedEstimator.freshWindows()
        return fresh.size >= PlaybackSpeedEstimator.MAX_WINDOWS && fresh.all { it.atSeconds > at }
    }

    private fun resetActiveMeasurementWindows() {
        currentRead?.meter?.resetMeasurementWindows()
        preloadRead?.meter?.resetMeasurementWindows()
        lighterAhead?.read?.meter?.resetMeasurementWindows()
        measuredResources.values.forEach { it.resetMeasurementWindows() }
    }

    private fun invalidateMeasurements() {
        speedEstimator.forget()
        currentRead?.opening?.reset()
        resetActiveMeasurementWindows()
    }

    private fun holdOriginalTransfers(hold: Boolean) {
        activeDataSourceFactory?.holdTransfers(hold)
        val activePrefetch = activePlan?.androidAttemptId?.let(prefetchResources::get)
        if (hold) {
            activePrefetch?.setReadLimit(0L)
            activePumpJob?.cancel()
            activePumpJob = null
            preloadAttempt?.let(prefetchResources::get)?.setReadLimit(0L)
        } else {
            settlePreload()
        }
    }

    private fun goOnWithOriginal() {
        if (lighterAhead == null) return
        dropLighterAhead()
        holdOriginalTransfers(false)
    }

    private fun dropLighterAhead() {
        val ahead = lighterAhead ?: return
        lighterAhead = null
        ahead.resolveJob?.cancel()
        ahead.read.meter?.close()
        ahead.resource?.close()
    }

    private fun attachMeasuredResource(
        read: QualityRead,
        plan: RemotePlaybackWirePlan,
        enableOpeningTimeout: Boolean,
    ): AndroidPlaybackResource {
        val measured = AndroidMeasuredPlaybackResource(
            upstream = httpPlaybackResource(plan),
            enableOpeningTimeout = enableOpeningTimeout,
            onSample = { kbps, total ->
                val observed = speedEstimator.now()
                timerHandler.post {
                    if (closed || !speedEstimator.accepts(observed) || speedEstimator.now() - observed >= 2.0) return@post
                    when {
                        currentRead === read -> onCurrentMediaSample(read, kbps, total, observed)
                        preloadRead === read && !isPlayingSongReading() -> {
                            if (speedEstimator.noteWindow(kbps, observed) == null) return@post
                            reconsiderSuccessor(byItself = true)
                        }
                        lighterAhead?.read === read && !isPlayingSongReading() -> {
                            if (speedEstimator.noteWindow(kbps, observed) == null) return@post
                            val playing = currentRead
                            if (playing != null) {
                                val fresh = speedEstimator.freshWindows()
                                if (fresh.size == PlaybackSpeedEstimator.MAX_WINDOWS &&
                                    fresh.none { speedEstimator.isTooSlow(it.speedKbps, sourceRate(playing.itemId, playing.container), playing.quality) }
                                ) {
                                    goOnWithOriginal()
                                }
                            }
                        }
                    }
                }
            },
        )
        read.meter = measured
        measuredResources.put(plan.attemptId, measured)?.close()
        return measured
    }

    private fun onCurrentMediaSample(read: QualityRead, kbps: Double, totalBytes: Long, observed: Double) {
        if (read.quality == StreamingQuality.Original && totalBytes > 0L) {
            val durMs = read.durationMs ?: metadata[read.itemId]?.durationMilliseconds
                ?: exo.duration.takeIf { it != C.TIME_UNSET && it > 0L }
            if (durMs != null && durMs > 0L) {
                sourceRates[read.itemId] = wholeSpeedKbps(totalBytes * 0.008 / (durMs / 1_000.0))
            }
        }
        if (speedEstimator.noteWindow(kbps, observed) == null) return
        if (!read.committed) {
            if (continueLighter(read, read.opening.add(kbps))) return
        } else if (continueLighter(read, speedEstimator.steadySpeedKbps())) {
            return
        } else {
            maybeReadLighterAhead(read)
        }
        reconsiderSuccessor(byItself = false)
    }

    private fun maybeReadLighterAhead(read: QualityRead) {
        if (serverMp3Ranges != true || lighterAhead != null || streamingQuality.currentQuality != StreamingQuality.Automatic ||
            !wantsPlay || closed || heldRouteFailureAttempt != null || routeRecoveryJob?.isActive == true ||
            originalOnlySession == read.sessionId || seekBufferingAttempt == read.attemptId ||
            !seekSettledAfterSeek()) return
        val session = queue.snapshot().currentSession ?: return
        if (session.currentAttempt.attemptId != read.attemptId || session.currentAttempt.phase != PlaybackAttemptPhase.Progressing) return
        val activePrefetch = prefetchResources[read.attemptId]
        if (activePrefetch?.isComplete == true) return
        val sourceKbps = sourceRate(read.itemId, read.container)
        val fresh = speedEstimator.freshWindows()
        if (fresh.size < PlaybackSpeedEstimator.MAX_WINDOWS ||
            !fresh.all { speedEstimator.isTooSlow(it.speedKbps, sourceKbps, read.quality) }) return
        val real = exo.asRealExoPlayer() ?: return
        val offsetMs = engine.mediaTimeOffsetMilliseconds
        val durationMs = real.duration.takeIf { it != C.TIME_UNSET && it > 0L }?.let { it + offsetMs }
            ?: read.durationMs ?: return
        val durationSec = durationMs / 1_000.0
        val speed = speedEstimator.steadySpeedKbps()
        if (speed <= 0) return
        val rate = if (read.quality == StreamingQuality.Original) sourceRates[read.itemId] ?: return
            else PlaybackSpeedEstimator.qualityKbps(read.quality)
        if (rate <= speed) return
        val posSec = (real.currentPosition.coerceAtLeast(0L) + offsetMs) / 1_000.0
        val bufferedSec = (real.bufferedPosition.coerceAtLeast(real.currentPosition) + offsetMs) / 1_000.0
        val prefetchAheadSec = activePrefetch?.unreadContiguousBytes?.takeIf { it > 0L }?.let { bytes ->
            bytes * 0.008 / rate
        } ?: 0.0
        if (prefetchAheadSec > 1.0) return
        val untilSec = (bufferedSec + prefetchAheadSec).coerceAtMost(durationSec)
        val inHand = untilSec - posSec
        if (inHand <= 0.0 || (durationSec - untilSec) * (rate.toDouble() / speed - 1.0) <= inHand ||
            inHand >= 10.0 + 6_000.0 / speed) return
        val quality = measuredQuality(read.itemId, read.container, speedOverride = speed)
        if (PlaybackSpeedEstimator.qualityKbps(quality) >= PlaybackSpeedEstimator.qualityKbps(read.quality)) return
        val container = read.container ?: ANDROID_PROFILE.transcodingProfiles.first().container
        val aheadAttemptId = AttemptId("ahead:${UUID.randomUUID()}")
        val aheadRead = QualityRead(aheadAttemptId, read.sessionId, read.itemId, read.container, durationMs, quality, fromTheTop = false)
        val entry = LighterAhead(read.sessionId, aheadRead)
        lighterAhead = entry
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        val lighterKbps = PlaybackSpeedEstimator.qualityKbps(quality)
        val offsetBytes = (maxOf(0.0, untilSec - 4.0) * lighterKbps * 125.0).toLong()
        val readyOffsetBytes = ((untilSec + 2.5) * lighterKbps * 125.0).toLong()
        entry.resolveJob = scope.launch {
            try {
                if (!authorizesRemoteReply(authorization)) { if (lighterAhead === entry) dropLighterAhead(); return@launch }
                val request = PlaybackResolveRequest(
                    read.sessionId, aheadAttemptId, read.itemId, container, false, ANDROID_PROFILE,
                    LegacyPlaybackPreference(AudioContainer.Mp3, quality.maxBitRateKbps),
                ).withStreamingQuality(quality)
                val result = boundaries?.resolve?.invoke(request) ?: wire.resolve(request)
                if (closed || lighterAhead !== entry || !authorizesRemoteReply(authorization)) return@launch
                val plan = (result as? PlaybackResolutionResult.Resolved)?.plan ?: run { dropLighterAhead(); return@launch }
                if (!plan.isTranscoded() || !wire.transcodeBudget.maySchedule(
                    PlaybackWireRequestPurpose.Preload, true,
                    ActiveTranscodeCounts(currentPlayback = if ((activePlan as? RemotePlaybackWirePlan)?.isTranscoded() == true) 1 else 0),
                )) { dropLighterAhead(); return@launch }
                val measured = attachMeasuredResource(aheadRead, plan, enableOpeningTimeout = false)
                val aheadRes = AndroidLighterAheadResource(measured, plan.acceptedContainers(), offsetBytes, prefetchDir, readyOffsetBytes)
                entry.plan = plan
                entry.resource = aheadRes
                holdOriginalTransfers(true)
                withContext(Dispatchers.IO) {
                    aheadRes.readAhead(
                        onReadyForSwap = { timerHandler.post { if (!closed && lighterAhead === entry) goOnWithLighterAhead() } },
                        onFailed = {
                            timerHandler.post {
                                if (!closed && lighterAhead === entry) {
                                    goOnWithOriginal()
                                    lighterAhead = LighterAhead(entry.sessionId, aheadRead, failed = true)
                                }
                            }
                        },
                    )
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (!closed && lighterAhead === entry) {
                    goOnWithOriginal()
                    lighterAhead = LighterAhead(entry.sessionId, aheadRead, failed = true)
                }
            }
        }
    }

    private fun goOnWithLighterAhead() {
        val read = currentRead ?: return
        val ahead = lighterAhead ?: return
        if (ahead.plan != null && ahead.resource?.isReadyForSwap == true) {
            continueLighter(read, speedEstimator.steadySpeedKbps())
        }
    }

    private fun continueLighter(read: QualityRead, speedKbps: Int): Boolean {
        if (streamingQuality.currentQuality != StreamingQuality.Automatic) return false
        val session = queue.snapshot().currentSession ?: return false
        if (session.currentAttempt.attemptId != read.attemptId) return false
        if (originalOnlySession == session.playbackSessionId) return false
        val phase = session.currentAttempt.phase
        if (phase == PlaybackAttemptPhase.Failed || phase == PlaybackAttemptPhase.Stopped) return false
        if (heldRouteFailureAttempt == read.attemptId || routeRecoveryJob?.isActive == true ||
            seekBufferingAttempt == read.attemptId) return false
        val ahead = lighterAhead?.takeIf { it.sessionId == session.playbackSessionId && it.plan != null && it.resource?.isReadyForSwap == true }
        val atHand = ahead != null
        if (!networkAvailable && !atHand) return false
        val lighter = ahead?.read?.quality ?: measuredQuality(read.itemId, read.container, speedOverride = speedKbps)
        if (PlaybackSpeedEstimator.qualityKbps(lighter) >= PlaybackSpeedEstimator.qualityKbps(read.quality)) return false
        if (read.committed) {
            if (serverMp3Ranges != true || (!atHand && hasSufficientLocalPrefetch(read)) || !seekSettledAfterSeek()) return false
            val isBuffering = phase == PlaybackAttemptPhase.Buffering || exo.playbackState == Player.STATE_BUFFERING
            if (!isBuffering || !wantsPlay || (!serverAvailable && !atHand) ||
                routeRecoveryStartedAt != null || heldRouteFailureAttempt != null) return false
            committedQuality = session.playbackSessionId to lighter
            val resumeMs = maxOf(
                confirmedMediaPositionMilliseconds ?: 0L,
                exo.currentPosition.coerceAtLeast(0L) + engine.mediaTimeOffsetMilliseconds,
            )
            qualitySwapFloorMs = session.playbackSessionId to resumeMs
            // Record the live position into the core before failing/retrying so retryCurrentWithoutMix
            // resumes here instead of up to 500 ms earlier at the last periodic PositionChanged.
            capture(queue.recordPlaybackEvent(PlaybackEngineEvent.Buffering(read.attemptId, resumeMs.milliseconds)).effects)
            queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(read.attemptId, DomainError.Transport.Unreachable), awaitingRouteRecovery = true)
            val transition = queue.retryCurrentWithoutMix(read.attemptId, resumeMs.takeIf { it > 0L }?.milliseconds, wantsPlay)
            val directive = transition.startDirective ?: run { publish(); return true }
            capture(transition.effects)
            val promotedAhead = if (ahead != null) lighterAhead.also { lighterAhead = null } else null
            // Detach the promoted meter before Stop so Stop does not close it.
            promotedAhead?.read?.attemptId?.let(measuredResources::remove)
            val carryRemoteRetry = remoteRetryAttempt == read.attemptId
            command(PlaybackCommand.Stop(id()))
            if (promotedAhead != null) lighterAhead = promotedAhead
            // The song was already playing: a route loss before the replacement's first sound must
            // recover like a track boundary rather than stopping playback with an error.
            boundaryRecoveryAttempt = directive.attemptId
            if (carryRemoteRetry) remoteRetryAttempt = directive.attemptId
            start(directive)
            return true
        } else {
            val shouldSwitch = if (read.quality == StreamingQuality.Original) {
                speedKbps * 10L < sourceRate(read.itemId, read.container) * 13L
            } else {
                speedKbps < PlaybackSpeedEstimator.qualityKbps(read.quality)
            }
            if (!shouldSwitch || progressedAttempt == read.attemptId ||
                automaticRetry?.first == session.playbackSessionId ||
                committedQuality?.first == session.playbackSessionId) return false
            val resumeMs = pendingResume ?: session.currentAttempt.position?.inWholeMilliseconds
                ?: exo.currentPosition.takeIf { !read.fromTheTop && it > 0L } ?: 0L
            if ((!read.fromTheTop || resumeMs > 0L) && serverMp3Ranges != true) return false
            automaticRetry = session.playbackSessionId to lighter
            val carryBoundary = boundaryRecoveryAttempt == read.attemptId
            val carryRemoteRetry = remoteRetryAttempt == read.attemptId
            queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(read.attemptId, DomainError.Transport.Unreachable), awaitingRouteRecovery = true)
            val transition = queue.retryCurrentWithoutMix(read.attemptId, resumeMs.takeIf { it > 0L }?.milliseconds, wantsPlay)
            val directive = transition.startDirective ?: run { publish(); return true }
            capture(transition.effects)
            command(PlaybackCommand.Stop(id()))
            if (carryBoundary) boundaryRecoveryAttempt = directive.attemptId
            if (carryRemoteRetry) remoteRetryAttempt = directive.attemptId
            val knownSong = read.container?.let {
                Song(it, read.durationMs?.milliseconds, metadata[read.itemId]
                    ?: AndroidTrack(read.itemId.providerInstanceId, read.itemId.rawId, ""))
            }
            start(directive, knownSong = knownSong)
            return true
        }
    }

    private fun reconsiderSuccessor(byItself: Boolean) {
        val attempt = preloadAttempt ?: return
        val nextRead = preloadRead ?: return
        if (preloadPlan !is RemotePlaybackWirePlan || streamingQuality.currentQuality != StreamingQuality.Automatic) return
        val choice = successorChoice ?: return
        val session = queue.snapshot().currentSession ?: return
        if (choice.sessionId != session.playbackSessionId || choice.itemId != nextRead.itemId || choice.replaced) return
        val sourceKbps = sourceRates[nextRead.itemId] ?: return
        val hereBytes = prefetchResources[attempt]?.contiguousBytes ?: preloadConsumed?.get() ?: 0L
        if (byItself) {
            val real = exo.asRealExoPlayer()
            val durationMs = real?.duration?.takeIf { it != C.TIME_UNSET && it > 0L }
                ?: currentRead?.durationMs ?: metadata[session.itemId]?.durationMilliseconds ?: return
            val positionMs = real?.currentPosition?.coerceAtLeast(0L) ?: (confirmedMediaPositionMilliseconds ?: 0L)
            if (durationMs - positionMs <= PRELOAD_RECONSIDER_REMAINING_MS) return
            val nextDurationSec = (nextRead.durationMs ?: metadata[nextRead.itemId]?.durationMilliseconds)?.div(1_000.0) ?: return
            val chosenRate = minOf(sourceKbps, PlaybackSpeedEstimator.qualityKbps(choice.quality))
            if (hereBytes * 0.008 >= (nextDurationSec / 2.0) * chosenRate) return
        } else if (choice.quality == StreamingQuality.Original) {
            // Ten seconds of the original are enough to start at once; while its beginning shares
            // the line with the playing song, the playing song's partial rate says nothing against it.
            if (hereBytes >= sourceKbps.toLong() * 1_250L) return
            if (hereBytes != successorBytes) {
                successorBytes = hereBytes
                choiceStartSeconds = speedEstimator.now()
                return
            }
        }
        val fresh = speedEstimator.freshWindows()
        if (fresh.size < PlaybackSpeedEstimator.MAX_WINDOWS) return
        if (!fresh.all { w ->
            val fitting = measuredQuality(nextRead.itemId, nextRead.container, speedOverride = w.speedKbps)
            w.atSeconds > choiceStartSeconds && fitting != choice.quality && (
                choice.quality == StreamingQuality.Original ||
                    w.speedKbps < PlaybackSpeedEstimator.qualityKbps(choice.quality) ||
                    (fitting == StreamingQuality.Original && !byItself)
                )
        }) return
        val replacement = measuredQuality(nextRead.itemId, nextRead.container)
        if (replacement == choice.quality) return
        successorChoice = choice.copy(quality = replacement, replaced = true, chosenAtSeconds = speedEstimator.now())
        choiceStartSeconds = speedEstimator.now()
        preloadTriedBoundary = null
        discardPreload(attempt)
    }

    private fun fallBackToOriginal(attemptId: AttemptId, error: DomainError): Boolean {
        val read = currentRead ?: return false
        if (read.attemptId != attemptId || read.quality == StreamingQuality.Original) return false
        val session = queue.snapshot().currentSession ?: return false
        if (session.currentAttempt.attemptId != attemptId) return false
        if (playbackFailureOwner(error) != PlaybackFailureOwner.Track) {
            automaticRetry = session.playbackSessionId to read.quality
            return false
        }
        val resumeMs = confirmedMediaPositionMilliseconds ?: pendingResume ?: 0L
        val carryBoundary = read.committed || boundaryRecoveryAttempt == attemptId || committedQuality?.first == session.playbackSessionId
        val carryRemoteRetry = remoteRetryAttempt == attemptId
        queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(attemptId, DomainError.Transport.Unreachable), awaitingRouteRecovery = true)
        val transition = queue.retryCurrentWithoutMix(attemptId, resumeMs.takeIf { it > 0L }?.milliseconds, wantsPlay)
        val directive = transition.startDirective ?: run { publish(); return true }
        capture(transition.effects)
        committedQuality = session.playbackSessionId to StreamingQuality.Original
        originalOnlySession = session.playbackSessionId
        command(PlaybackCommand.Stop(id()))
        if (carryBoundary) boundaryRecoveryAttempt = directive.attemptId
        if (carryRemoteRetry) remoteRetryAttempt = directive.attemptId
        start(directive)
        return true
    }
    @Volatile private var requests = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(
        account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp), "playback.resource")
    private var scrobbleRequests = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(
        account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp), "playback.scrobble")
    // Keep the delivery worker's retry/refusal state when credentials refresh; each future send
    // obtains the current client, while an already running send retains its original client.
    private val sender = ScrobbleEndpointSender(object : ScrobbleEndpointTransport {
        override suspend fun request(parameters: Map<String, String>): AuthenticatedEndpointResponse =
            scrobbleRequests.request("scrobble", parameters)

        override suspend fun extensions(): AuthenticatedEndpointResponse =
            scrobbleRequests.request("getOpenSubsonicExtensions", emptyMap())
    }, authorizeRequest = {
        when {
            AndroidServerIdentity.isRejected(account.providerInstanceId) -> DomainError.Protocol.ServerIdentityChanged
            closed || !contactOpen() -> DomainError.Transport.Cancelled
            else -> null
        }
    }, identityAuthorization = { AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) })
    private val wall = OutboxWallClock(System::currentTimeMillis)
    private val outbox = PersistentScrobbleOutbox(store.database, wall)
    private val refusedDrops = AtomicLong()
    private val worker = ScrobbleOutboxDeliveryWorker(ServerId(account.providerInstanceId), outbox, sender,
        wall, OutboxMonotonicClock { SystemClock.elapsedRealtime().milliseconds },
        ScrobbleOutboxDiagnosticSink { event ->
            if (event is ScrobbleOutboxDiagnosticEvent.RefusedDropped) refusedDrops.incrementAndGet()
        }, validateServerIdentity = {
            AndroidServerIdentity.validate(account.providerInstanceId) {
                ServerIdentityGate(store.database, account.providerInstanceId,
                    AccountConnectionRequest(account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp)).validate()
            }
        })
    /**
     * Plays the server refused as its own (error 70, the track is gone) three times while it went on
     * accepting others, which the outbox therefore dropped since this controller was created (spec
     * §15.3). A diagnostic counter only: nothing reads it yet but tests, and the person is not told.
     */
    public val refusedPlaysDropped: Long get() = refusedDrops.get()
    private sealed interface DeliveryWork {
        data class Event(val event: RecordedPlaybackEvent) : DeliveryWork
        data class Barrier(val pending: CompletableDeferred<Int>) : DeliveryWork
    }
    private val deliveries = Channel<DeliveryWork>(Channel.UNLIMITED)
    private val retryDelivery = ScrobbleOutboxRetryLoop(scope, { worker.onForeground() })
    private var resolution: Job? = null
    private var startJob: Job? = null
    private var routeRecoveryJob: Job? = null
    private var routeRecoveryStartedAt: Long? = null
    private var routeRecoveryAttemptCount = 0
    private var routeRecoveryError: DomainError = DomainError.Transport.Unreachable
    private var routeRecoveryPositionMs = 0L
    private var routeRecoveryRestarts: Triple<QueueEntryId, Int, Long>? = null
    private var pendingRecoveryWake = false
    private var heldRouteFailureAttempt: AttemptId? = null
    private var deferredStart: PlaybackQueueStartDirective? = null
    private var currentStartDirective: PlaybackQueueStartDirective? = null
    private var boundaryRecoveryAttempt: AttemptId? = null
    private var activeDataSourceFactory: AndroidPlaybackDataSourceFactory? = null
    private var preloadDataSourceFactory: AndroidPlaybackDataSourceFactory? = null
    private var activePlan: PlaybackPlan? = null
    private var wantsPlay = false
        set(value) {
            field = value
            if (!value) {
                cancelAutoplayWait()
                releaseIdleOutput()
            }
        }
    /**
     * The entry the core started while the server could not be contacted (spec §13.1): selected and
     * paused, nothing requested for it. Prepared, still paused, once the person connects.
     */
    private var heldStart: PlaybackQueueStartDirective? = null
    private var needsReconnect = false
    private var pendingResume: Long? = null
    private var requestGeneration = 0L
    // Play Next and Add to Queue accepted while a new queue was still resolving; applied, in the order
    // given, the moment that queue is in place. They belong to the resolution in flight and to no
    // other. Every path that cancels or ends that resolution without starting it drops them
    // (dropHeldAdditions) at that moment: another play (playQueue), Stop, a move within the old
    // queue -- Next, Previous, a Jump, a retry or restart, all through transition -- and a failed
    // read. So whatever is held is always the current resolution's. Close cancels the resolution,
    // and a closed controller applies nothing.
    private val heldAdditions = mutableListOf<HeldAddition>()
    private var installedChoice: Long? = null
    private var droppedAdditions: AndroidDroppedAdditions? = null
    private var droppedAdditionsSequence = 0L
    @Volatile private var closed = false
    public val isClosed: Boolean get() = closed
    // Presentation metadata by opaque identity. It never decides what plays: the core queue does.
    private val metadata = mutableMapOf<ProviderItemId, AndroidTrack>()
    private val metadataLoads = mutableSetOf<ProviderItemId>()
    private var metadataFill: Job? = null
    private var artworkJob: Job? = null
    private var artworkBytes: Pair<String, ByteArray>? = null
    private var artwork: AndroidArtworkRepository? =
        if (boundaries == null) AndroidArtworkRepository(context, account) else boundaries.artwork
    private var failure: DomainError? = null
    private var skipNotice: AndroidSkipNotice? = null
    private var skipNoticeSequence = 0L
    private var consumed = AtomicLong()
    private var preloadConsumed: AtomicLong? = null
    private val mutableState = MutableStateFlow(AndroidPlaybackState(
        autoplayEnabled = preferences.getBoolean("autoplay", true), crossfadeSeconds = crossfadeSeconds))
    public val state: StateFlow<AndroidPlaybackState> = mutableState
    public val playbackContext: Context = context.applicationContext
    private val startWakeLock = AndroidPlaybackStartWakeLock(playbackContext)
    private val waitingGuard: AndroidPlaybackWaitingGuard = AndroidPlaybackWaitingGuard(playbackContext, startWakeLock,
        onPause = { if (!closed) pause() },
        onDuck = ::setDucked,
        onInterrupted = { interrupted ->
            if (closed) return@AndroidPlaybackWaitingGuard
            if (interrupted) {
                if (activePlan != null) command(PlaybackCommand.Pause(id()))
                routeRecoveryJob?.cancel(); routeRecoveryJob = null
            } else if (wantsPlay) {
                if (activePlan != null) {
                    applyPlayIntent()
                } else heldRouteFailureAttempt?.let { attempt ->
                    if (queue.snapshot().currentSession?.currentAttempt?.attemptId == attempt)
                        scheduleRouteRecovery(attempt, routeRecoveryError, immediate = true, countEpisode = false)
                }
            }
            publish()
        })
    private val prefetchDir = File(playbackContext.cacheDir, "dulcet-prefetch")
    private var preloadJob: Job? = null
    private var preloadPumpJob: Job? = null
    private var activePumpJob: Job? = null
    private var preloadAttempt: AttemptId? = null
    private var preloadPlan: PlaybackPlan? = null
    private var preloadModeIsOverlap = false
    private var preloadTriedBoundary: String? = null
    /** The boundary whose next song looked kept on the device but has to come over the line. */
    private var preloadNeedsLineBoundary: String? = null
    private var progressedAttempt: AttemptId? = null
    private var preloadBlockedUntilMillis = 0L
    private var preloadRetryAtMillis = 0L
    private var preloadRetryAttempts = 0
    private var preloadRetryRawId: String? = null
    private val settlePreloadRunnable = Runnable { if (!closed) settlePreload() }
    private val initialPlayer: Player = boundaries?.player ?: newPlayer()
    private fun Player.asRealExoPlayer(): ExoPlayer? =
        (this as? ExoPlayer)?.takeUnless { java.lang.reflect.Proxy.isProxyClass(it.javaClass) }
    private val supportsGapless: Boolean = boundaries?.player == null || initialPlayer.asRealExoPlayer() != null
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun newPlayer(): Player =
        ExoPlayer.Builder(playbackContext, SoundCheckRenderersFactory(playbackContext, ::attemptGain))
            .setStuckBufferingDetectionTimeoutMs(STUCK_BUFFERING_TIMEOUT_MS)
            .build().apply {
            // A second focus listener would take focus from our own opening or paused player.
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
            setHandleAudioBecomingNoisy(true)
            repeatMode = Player.REPEAT_MODE_OFF
        }
    private val sessionBridge = if (boundaries?.player == null) AndroidSwitchingSessionPlayer(initialPlayer) else null
    private val exo: Player get() = engine.player
    private fun setDucked(ducked: Boolean) { if (!closed) engine.setDucked(ducked) }
    private fun activeReadAheadBytes(): Long = when {
        !wantsPlay || activeDataSourceFactory?.isHeld == true -> 0L
        isAndroidDataSaverActive(playbackContext) -> BEGINNING_PREFETCH_BYTES
        else -> MAX_WHOLE_PREFETCH_BYTES
    }
    private fun syncDataSourcePaused() {
        val paused = !wantsPlay || closed
        activeDataSourceFactory?.setPlaybackPaused(paused)
        preloadDataSourceFactory?.setPlaybackPaused(paused)
    }
    private fun promotePreloadPlan(plan: PlaybackPlan) {
        if (preloadedSoundCheck?.first == plan.androidSessionId) currentSoundCheck = preloadedSoundCheck
        preloadedSoundCheck = null
        dropLighterAhead()
        qualitySwapFloorMs = null; automaticRetry = null; originalOnlySession = null; successorChoice = null
        successorBytes = 0L; seekBufferingAttempt = null; seekCompletedAtSeconds = 0.0
        currentRead = preloadRead?.also { promoted ->
            promoted.committed = true
            plan.androidSessionId?.let { committedQuality = it to promoted.quality }
        }
        preloadRead = null
        activePlan = plan
        activeDataSourceFactory = preloadDataSourceFactory; preloadDataSourceFactory = null
        syncDataSourcePaused()
        consumed = preloadConsumed ?: AtomicLong()
        preloadConsumed = null; preloadAttempt = null; preloadPlan = null; preloadModeIsOverlap = false
        activePumpJob?.cancel()
        val old = preloadPumpJob; preloadPumpJob = null
        val resource = plan.androidAttemptId?.let(prefetchResources::get) ?: return
        val limit = activeReadAheadBytes()
        resource.markPromoted(limit)
        if (limit > 0L && !resource.isComplete) {
            activePumpJob = scope.launch(Dispatchers.IO) { old?.join(); resource.pump() }
        }
    }
    private val engine: AndroidMedia3Engine = AndroidMedia3Engine(initialPlayer, onSystemPlayWhenReady = { wanted ->
        if (!closed) {
            wantsPlay = wanted
            syncDataSourcePaused()
            if (!wanted) {
                if (queueLoading()) choosePlayback()
                goOnWithOriginal()
                resetActiveMeasurementWindows()
                routeRecoveryJob?.cancel(); routeRecoveryJob = null
            }
            publish()
        }
    }, prepareSource = { plan -> preparePlaybackSource(plan, exo) },
        createOverlapPlayer = if (boundaries?.player == null) { { newPlayer() } } else boundaries.overlapPlayer,
        prepareOverlapSource = { plan, player -> preparePlaybackSource(plan, player) },
        onPlayerChanged = { player, plan -> promotePreloadPlan(plan); sessionBridge?.switchTo(player) },
        onPreloadFailed = { attempt, plan, error ->
            if (plan is RemotePlaybackWirePlan) notePreloadFailure(plan, error)
            discardPreload(attempt)
        },
        prepareGaplessSource = if (supportsGapless) { { plan -> preparePlaybackSource(plan, exo, append = true) } } else null,
        removeGaplessNext = if (supportsGapless) { {
            exo.asRealExoPlayer()?.let { p ->
                val next = p.currentMediaItemIndex + 1
                if (next in 1 until p.mediaItemCount) p.removeMediaItems(next, p.mediaItemCount)
            }
        } } else null,
        removeCompletedGapless = if (supportsGapless) { {
            exo.asRealExoPlayer()?.let { p -> if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex) }
        } } else null,
        onGaplessAdvanced = { plan ->
            promotePreloadPlan(plan)
            exo.asRealExoPlayer()?.setWakeMode(androidPlaybackWakeMode(plan, Build.VERSION.SDK_INT))
            replaceCurrentMediaItem(plan)
            sessionBridge?.refresh()
        },
        onPlaybackActivityChanged = { if (!closed) settlePreload() },
        isPlanRangeable = ::isPlanRangeable)

    private val streamResources = mutableMapOf<AttemptId, AndroidCachingPlaybackResource>()
    private val prefetchResources = mutableMapOf<AttemptId, AndroidPrefetchPlaybackResource>()
    private val preparedRawIds = mutableMapOf<AttemptId, String>()
    private val localLeases = mutableMapOf<AttemptId, AndroidLocalPlaybackLease>()

    /** Where [item] may be kept while it streams: nowhere for a streaming service's song (spec §29.11). */
    internal fun streamCache(item: ProviderItemId): AndroidLocalPlaybackSource? = localPlans.takeIf { metadata[item]?.service == null }

    private fun preparePlaybackSource(plan: PlaybackPlan, player: Player, append: Boolean = false) {
        if (!append) (player as? ExoPlayer)?.setWakeMode(androidPlaybackWakeMode(plan, Build.VERSION.SDK_INT))
        preparedRawIds[checkNotNull(plan.androidAttemptId)] = checkNotNull(plan.androidItemId).rawId
        localPlans?.setProtectedRawIds(setOfNotNull(activePlan?.androidItemId?.rawId,
            preloadAttempt?.let(preparedRawIds::get), plan.androidItemId?.rawId))
        val isPreload = append || player !== engine.player
        val attemptConsumed = AtomicLong()
        if (!isPreload) consumed = attemptConsumed else preloadConsumed = attemptConsumed
        val count: (Long) -> Unit = { bytes -> attemptConsumed.addAndGet(bytes) }
        val item = mediaItem(plan)
        fun install(source: MediaSource, startPosition: Long? = null) {
            val target = player as ExoPlayer
            when {
                append -> target.addMediaSource(source)
                startPosition != null -> { pendingResume = null; target.setMediaSource(source, startPosition) }
                else -> target.setMediaSource(source)
            }
        }
        when (plan) {
            is AndroidLocalPlaybackPlan -> if (boundaries?.prepareLocalSource != null) boundaries.prepareLocalSource.invoke(plan)
                else install(ProgressiveMediaSource.Factory(AndroidPlaybackDataSourceFactory(plan.local.container,
                    AndroidLocalFilePlaybackResource(File(plan.local.absolutePath), plan.local.exactByteLength), count)).createMediaSource(item))
            is RemotePlaybackWirePlan -> if (boundaries?.prepareSource != null) boundaries.prepareSource.invoke(plan)
                else {
                    val resource: AndroidPlaybackResource = (if (isPreload) prefetchResources[plan.attemptId] else lighterResources[plan.attemptId])
                        ?: run {
                            val read = if (!isPreload && currentRead?.attemptId == plan.attemptId) currentRead else null
                            val base = if (read != null) {
                                attachMeasuredResource(read, plan, enableOpeningTimeout = !read.committed && read.quality == StreamingQuality.Original)
                            } else httpPlaybackResource(plan)
                            AndroidCachingPlaybackResource(base, plan, streamCache(plan.itemId))
                                .also { streamResources.put(plan.attemptId, it)?.close() }
                        }
                    val rangeable = isPlanRangeable(plan)
                    val factory = AndroidPlaybackDataSourceFactory(plan, resource, count,
                        boundedOriginalRecovery = !isPreload && pendingResume?.let { it > 0 && !plan.isTranscoded() } == true,
                        isPaused = { !wantsPlay || closed },
                        allowByteResume = rangeable)
                    if (!isPreload) activeDataSourceFactory = factory else preloadDataSourceFactory = factory
                    val enrolled = ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)
                    val source = ProgressiveMediaSource.Factory(factory).apply {
                        setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
                            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                                if (enrolled || !rangeable) return C.TIME_UNSET
                                val io = loadErrorInfo.exception as? AndroidPlaybackIOException
                                if (io != null && (io.restartAtMediaTime || !AndroidPlaybackOutagePolicy.isConnectivityLoss(io.error) || factory.outageExhausted()))
                                    return C.TIME_UNSET
                                return super.getRetryDelayMsFor(loadErrorInfo)
                            }
                        })
                    }.createMediaSource(item)
                    // Give the extractor the seek offset before it starts loading so it opens directly
                    // at the target byte range instead of downloading the whole body first.
                    install(source, if (isPreload) null else pendingResume?.takeIf { rangeable && it > 0 })
                }
            else -> error("unsupported plan")
        }
    }

    internal fun httpPlaybackResource(plan: RemotePlaybackWirePlan): AndroidPlaybackResource {
        val resourceAccount = account
        return AndroidHttpPlaybackResource(resourceAccount, plan, requests,
            fixtureRequestOrigin = boundaries?.fixtureRequestOrigin?.invoke(plan)) {
            if (!closed && !AndroidServerIdentity.isRejected(resourceAccount.providerInstanceId) &&
                AndroidMediaBindingIdentity.sameAccount(store, resourceAccount, account)) requests else null
        }
    }

    /**
     * Every transport verb a system controller can send takes the same path as an in-app command;
     * none reaches the player directly. Queue edits and media-item replacement are not offered.
     */
    public val sessionPlayer: Player = object : ForwardingPlayer(sessionBridge ?: initialPlayer) {
        override fun play() { this@AndroidPlaybackController.play() }
        override fun pause() { this@AndroidPlaybackController.pause() }
        override fun setPlayWhenReady(value: Boolean) { if (value) play() else pause() }
        override fun stop() { this@AndroidPlaybackController.stop() }
        // The controller prepares sources itself; a controller's generic prepare has nothing to add.
        override fun prepare() = Unit
        override fun seekTo(positionMs: Long) { this@AndroidPlaybackController.seek(positionMs) }
        // The player timeline holds only the current item, index 0. Any other index names nothing.
        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            if (mediaItemIndex == 0) this@AndroidPlaybackController.seek(positionMs)
        }
        override fun seekToDefaultPosition() { this@AndroidPlaybackController.seek(0) }
        override fun seekToDefaultPosition(mediaItemIndex: Int) {
            if (mediaItemIndex == 0) this@AndroidPlaybackController.seek(0)
        }
        override fun seekBack() { this@AndroidPlaybackController.seekBy(-exo.seekBackIncrement) }
        override fun seekForward() { this@AndroidPlaybackController.seekBy(exo.seekForwardIncrement) }
        override fun seekToNextMediaItem() { next() }
        override fun seekToNext() { next() }
        override fun seekToPreviousMediaItem() { previous() }
        override fun seekToPrevious() { skipToPrevious() }
        override fun setVolume(volume: Float) { if (live()) command(PlaybackCommand.SetVolume(id(), volume.toDouble())) }
        override fun setPlaybackSpeed(speed: Float) { if (live()) command(PlaybackCommand.SetRate(id(), speed.toDouble())) }
        // Media3 sees one item at a time because the core owns the queue. Skip commands are
        // therefore advertised from the core's queue, not from the one-item player timeline, or
        // the notification and lock screen would never offer next/previous.
        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
            .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS).remove(Player.COMMAND_SET_MEDIA_ITEM)
            .remove(Player.COMMAND_SET_REPEAT_MODE).remove(Player.COMMAND_SET_SHUFFLE_MODE)
            .addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP,
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build()
        override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)
        override fun hasNextMediaItem(): Boolean = !closed && queueHasNext()
        override fun hasPreviousMediaItem(): Boolean = !closed && queueHasPrevious()
    }

    init {
        check(Looper.myLooper() == Looper.getMainLooper())
        instances += this
        scope.launch(Dispatchers.IO) { pruneStalePrefetchFiles(prefetchDir) }
        queue.selectAccount(account.providerInstanceId)
        queue.waitsForServer = true
        if (ownsActiveQueue() || queue.activeServerId() == null) {
            queue.setAutoplay(preferences.getBoolean("autoplay", true))
            queue.setCrossfade(crossfadeSeconds.seconds)
        }
        engine.setEventListener { event ->
            if (closed) return@setEventListener
            val currentAttempt = queue.snapshot().currentSession?.currentAttempt?.attemptId
            if (event.attemptId != currentAttempt &&
                !(event is PlaybackEngineEvent.AdvancedToPreloaded && event.attemptId == preloadAttempt)) {
                // Let the core account for a preload or stale callback without changing the live
                // attempt's intent, pending seek or resource. A failed old engine cannot stop B.
                capture(queue.recordPlaybackEvent(event).effects)
                if ((event is PlaybackEngineEvent.FailedBeforeStart || event is PlaybackEngineEvent.FailedAfterPartial) &&
                    event.attemptId == preloadAttempt) discardPreload(event.attemptId)
                return@setEventListener
            }
            if (event is PlaybackEngineEvent.Ready || event is PlaybackEngineEvent.PlaybackProgressBegan) {
                currentRead?.takeIf { it.attemptId == event.attemptId }?.let { read ->
                    read.committed = true
                    committedQuality = read.sessionId to read.quality
                }
                val floor = qualitySwapFloorMs
                if (floor != null && floor.first == queue.snapshot().currentSession?.playbackSessionId &&
                    exo.currentPosition.coerceAtLeast(0L) + engine.mediaTimeOffsetMilliseconds >= floor.second) {
                    qualitySwapFloorMs = null
                }
            }
            if (event is PlaybackEngineEvent.PlaybackProgressBegan) {
                if (queue.snapshot().currentSession?.currentAttempt?.attemptId == event.attemptId) {
                    resetRouteRecovery()
                    boundaryRecoveryAttempt = null
                }
                progressedAttempt = event.attemptId
                // A local retry proves only that its file plays. URL resolution and a prepared
                // remote source also say nothing about contact: only the current remote attempt's
                // actual progress establishes recovery, never an outgoing/preloaded attempt.
                val remote = activePlan as? RemotePlaybackWirePlan
                if (networkAvailable && contactOpen() && remote?.attemptId == event.attemptId &&
                    event.attemptId !in prefetchResources &&
                    queue.snapshot().currentSession?.currentAttempt?.attemptId == event.attemptId) serverAvailable = true
            }
            if (event is PlaybackEngineEvent.PositionChanged) {
                val sessionNow = queue.snapshot().currentSession
                val entryId = sessionNow?.queueEntryId
                routeRecoveryRestarts?.let { (id, _, failedAt) ->
                    if (id == entryId && event.mediaPosition.inWholeMilliseconds - failedAt >= 30_000L) routeRecoveryRestarts = null
                }
                if (seekBufferingAttempt == event.attemptId) seekBufferingAttempt = null
                if (exo.playbackState == Player.STATE_READY) seekCompletedAtSeconds = 0.0
                if (qualitySwapFloorMs?.first == sessionNow?.playbackSessionId &&
                    event.mediaPosition.inWholeMilliseconds >= qualitySwapFloorMs!!.second) {
                    qualitySwapFloorMs = null
                }
                currentRead?.takeIf { it.attemptId == event.attemptId && it.committed }?.let { maybeReadLighterAhead(it) }
            }
            if (event is PlaybackEngineEvent.BufferingEnded) {
                if (seekBufferingAttempt == event.attemptId) seekBufferingAttempt = null
                seekCompletedAtSeconds = 0.0
            }
            if (event is PlaybackEngineEvent.SeekCompleted && seekBufferingAttempt == event.attemptId) {
                seekBufferingAttempt = null
                seekCompletedAtSeconds = speedEstimator.now()
            }
            if (event is PlaybackEngineEvent.Buffering) {
                val read = currentRead?.takeIf { it.attemptId == event.attemptId }
                val lighterAtHand = lighterAhead?.plan != null && lighterAhead?.resource?.isReadyForSwap == true
                if (read != null && read.committed && seekBufferingAttempt != event.attemptId &&
                    (lighterAtHand || !hasSufficientLocalPrefetch(read)) && seekSettledAfterSeek()) {
                    // Discard an incomplete Automatic preload so the stalled playing song gets the whole link.
                    val preAttempt = preloadAttempt
                    if (preAttempt != null && preloadRead != null && prefetchResources[preAttempt]?.isComplete != true) {
                        preloadTriedBoundary = null
                        discardPreload(preAttempt)
                    }
                    if (lighterAtHand) {
                        if (continueLighter(read, speedEstimator.steadySpeedKbps())) return@setEventListener
                    } else if (serverMp3Ranges == true && lighterAhead == null &&
                        speedEstimator.freshWindows().isNotEmpty()) {
                        if (continueLighter(read, speedEstimator.steadySpeedKbps())) return@setEventListener
                    }
                }
            }
            val failedEventError = when (event) {
                is PlaybackEngineEvent.FailedBeforeStart -> event.error
                is PlaybackEngineEvent.FailedAfterPartial -> event.error
                else -> null
            }
            if (failedEventError != null) {
                if (fallBackToOriginal(event.attemptId, failedEventError)) return@setEventListener
                if (event is PlaybackEngineEvent.FailedBeforeStart &&
                    streamingQuality.currentQuality == StreamingQuality.Automatic &&
                    (failedEventError == DomainError.Transport.Unreachable || failedEventError == DomainError.Transport.Timeout)) {
                    queue.snapshot().currentSession?.takeIf { it.currentAttempt.attemptId == event.attemptId && committedQuality?.first != it.playbackSessionId }
                        ?.let { automaticRetry = it.playbackSessionId to StreamingQuality.Kbps256 }
                }
            }
            val failedAttempt = when (event) {
                is PlaybackEngineEvent.FailedBeforeStart -> event.attemptId.takeIf { event.error == DomainError.Transport.Unreachable }
                is PlaybackEngineEvent.FailedAfterPartial -> event.attemptId.takeIf { event.error == DomainError.Transport.Unreachable }
                else -> null
            }
            if (failedAttempt != null && failedAttempt == queue.snapshot().currentSession?.currentAttempt?.attemptId) serverAvailable = false
            if ((event is PlaybackEngineEvent.EndedNaturally && !engine.isAdvancingOverlap) ||
                event is PlaybackEngineEvent.FailedBeforeStart || event is PlaybackEngineEvent.FailedAfterPartial)
                preloadAttempt?.let(::discardPreload)
            val routeError = when (event) {
                is PlaybackEngineEvent.FailedBeforeStart -> event.error
                is PlaybackEngineEvent.FailedAfterPartial -> event.error
                else -> null
            }
            val restartImmediate = routeError != null && activeDataSourceFactory?.consumeRestartAtMediaTime() == true
            if (routeError != null && routeRecoveryStartedAt == null && !restartImmediate) {
                activeDataSourceFactory?.outageStartedAtMillis?.let { routeRecoveryStartedAt = it }
            }
            val afterProgress = event is PlaybackEngineEvent.FailedAfterPartial
            val recoveringRoute = routeError != null && canRecoverRoute(event.attemptId, routeError, afterProgress = afterProgress)
            if (routeError != null) failure = if (recoveringRoute && wantsPlay) null else routeError
            val transition = queue.recordPlaybackEvent(event, awaitingRouteRecovery = recoveringRoute)
            capture(transition.effects)
            if (transition.stopPointReached) {
                wantsPlay = false
                clearSleepTimer()
            }
            transition.discardedPreloadAttemptId?.let(::discardPreload)
            noteSkippedAfterFailure(transition)
            val failed = event is PlaybackEngineEvent.FailedBeforeStart || event is PlaybackEngineEvent.FailedAfterPartial
            if ((event is PlaybackEngineEvent.EndedNaturally && !engine.isAdvancingOverlap) ||
                failed || transition.startDirective != null) activePlan = null
            if (failed && transition.startDirective == null && !recoveringRoute) {
                wantsPlay = false
            }
            if (recoveringRoute) {
                heldRouteFailureAttempt = event.attemptId
                routeRecoveryPositionMs = when (event) {
                    is PlaybackEngineEvent.FailedAfterPartial -> event.position.inWholeMilliseconds.coerceAtLeast(0L)
                    else -> confirmedMediaPositionMilliseconds
                        ?: pendingResume
                        ?: qualitySwapFloorMs?.takeIf { it.first == queue.snapshot().currentSession?.playbackSessionId }?.second
                        ?: routeRecoveryPositionMs
                }
                scheduleRouteRecovery(event.attemptId, checkNotNull(routeError), immediate = restartImmediate)
            }
            if (event is PlaybackEngineEvent.EndedNaturally && !engine.isAdvancingOverlap && transition.startDirective == null) {
                if (wantsPlay && waitingGuard.isActive && queue.awaitingAutoplay) {
                    // Keep the same focus request so another app can cancel the continuation.
                    waitingGuard.acquire(AUTOPLAY_WAIT_MS)
                    autoplayWait = scope.launch {
                        delay(AUTOPLAY_WAIT_MS)
                        wantsPlay = false
                        publish()
                    }
                } else wantsPlay = false
            }
            if (event is PlaybackEngineEvent.EndedNaturally && transition.startDirective != null && wantsPlay) {
                boundaryRecoveryAttempt = transition.startDirective.attemptId
            }
            publish()
            if (event is PlaybackEngineEvent.AdvancedToPreloaded) loadArtwork(checkNotNull(activePlan))
            if (event is PlaybackEngineEvent.Ready) {
                pendingResume?.let { position ->
                    pendingResume = null
                    if (event.seekability == PlaybackSeekability.Seekable) seek(position)
                }
            }
            transition.startDirective?.let { start(it) }
        }
        scope.launch {
            for (work in deliveries) when (work) {
                is DeliveryWork.Barrier -> work.pending.complete(outbox.pending(ServerId(account.providerInstanceId)).size)
                is DeliveryWork.Event -> when (val event = work.event) {
                    // Saved and not connected (§13.1): a downloaded song playing is not announced,
                    // and a finished play waits in the outbox, where capture() already put it.
                    is RecordedPlaybackEvent.NowPlaying -> if (contactOpen()) sender.send(ScrobbleEndpointRequest(event))
                    is RecordedPlaybackEvent.SubmittedPlay -> if (contactOpen()) drain()
                }
            }
        }
        if (contactOpen()) scope.launch { drain() }
        else serverContact?.let { contact -> scope.launch { contact.awaitOpen(); contactOpened() } }
        // Restore only this service's account. Another account's persisted queue is not even
        // opened as a core session: its entries would otherwise be reachable by Next, Previous
        // and Up Next and requested with this account's credentials.
        if (ownsActiveQueue()) {
            queue.restoreCurrentPaused().startDirective?.let {
                // The title arrives with the song's own metadata; nothing is invented meanwhile.
                start(it)
            }
            // Android asks a service it has just started what it could play on: the queue is there at once.
            publish()
            fillQueueMetadata()
        }
    }

    /** A known replacement always closes contact, including callers without a [serverContact]. */
    private fun contactOpen(): Boolean = !AndroidServerIdentity.isRejected(account.providerInstanceId) &&
        (serverContact?.isOpen() ?: true)

    private fun authorizesRemoteReply(authorization: Long?): Boolean = !closed && contactOpen() &&
        authorization != null && authorization == AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)

    /**
     * The person chose Connect or Reconnect: what waited for it goes now, as it does for an account
     * connected in this process. The outbox drains, the queue is named, and the restored entry is
     * prepared -- paused, because the person asked for no sound by connecting.
     */
    private fun contactOpened() {
        if (closed) return
        needsReconnect = false
        preloadTriedBoundary = null
        discoverMp3Ranges()
        scope.launch { drain() }
        heldStart?.let { held ->
            heldStart = null
            if (activePlan == null && startJob?.isActive != true &&
                queue.snapshot().currentSession?.playbackSessionId == held.playbackSessionId) start(held)
        }
        activePlan?.let(::loadArtwork)
        publish()
        fillQueueMetadata()
    }

    /** True when the core's active queue belongs to this service's account. */
    private fun ownsActiveQueue(): Boolean = queue.activeServerId() == ServerId(account.providerInstanceId)

    /** Refuses a queue verb on another account's queue before any request is made. */
    private fun refuseForeignQueue(): Boolean {
        if (ownsActiveQueue() || queue.activeServerId() == null) return false
        failure = DomainError.Auth.Forbidden; publish(); return true
    }

    /** Titles for queue rows from rows the caller already holds, such as the saved library. No request. */
    public fun rememberTracks(tracks: List<AndroidTrack>) {
        if (!live()) return
        var added = false
        for (track in tracks) {
            if (track.providerInstanceId != account.providerInstanceId) continue
            val known = metadata[ProviderItemId(track.providerInstanceId, track.rawId)]
            if (known == null || known.title.isBlank() || (known.title == untitledTitle && track.title.isNotBlank()) ||
                (known.trackGainDb == null && track.trackGainDb != null) ||
                (known.trackPeak == null && track.trackPeak != null)) {
                remember(track); added = true
            }
        }
        if (added) {
            // Media3 keeps its own metadata snapshot; replacing the same item preserves transport.
            activePlan?.let(::replaceCurrentMediaItem)
            publish()
        }
    }

    private fun replaceCurrentMediaItem(plan: PlaybackPlan) {
        val player = exo.asRealExoPlayer() ?: return
        val id = plan.androidAttemptId?.value ?: return
        for (index in 0 until player.mediaItemCount) {
            if (player.getMediaItemAt(index).mediaId == id) { player.replaceMediaItem(index, mediaItem(plan)); break }
        }
    }

    /**
     * The person's streaming-quality choice. It applies from the next item resolved; what is
     * playing is never restarted for it (spec §12.5). A download is never capped.
     */
    public fun setStreamingQuality(preference: StreamingQualityPreference) {
        val before = streamingQuality.currentQuality; streamingQuality.setPreference(preference)
        discoverMp3Ranges()
        if (streamingQuality.currentQuality != StreamingQuality.Automatic) goOnWithOriginal()
        if (streamingQuality.currentQuality != before) {
            successorChoice = null
            invalidatePreloadForQualityChange(keepIfComplete = false)
        }
    }

    /** The quality the next item is resolved at: the choice for the network last reported. */
    public val nextStreamingQuality: StreamingQuality get() = streamingQuality.currentQuality

    /** Applies from the next song, discarding a prepared preload only if its gain changes (spec §12.14). */
    public fun setSoundCheck(enabled: Boolean) {
        val apply = {
            if (!closed && soundCheckEnabled != enabled) {
                soundCheckEnabled = enabled
                val attempt = preloadAttempt
                val plan = preloadPlan
                if (attempt == null) {
                    preloadTriedBoundary = null
                    settlePreload()
                } else if (plan != null) {
                    val itemId = plan.androidItemId
                    fun applyToPreload() {
                        val nextGain = itemId?.let { id ->
                            SoundCheck.gain(enabled, metadata[id]?.trackGainDb, metadata[id]?.trackPeak)
                        }
                        if ((nextGain ?: 1f) != attemptGain(attempt.value)) {
                            preloadTriedBoundary = null
                            discardPreload(attempt)
                        } else {
                            preloadedSoundCheck = preloadedSoundCheck?.first?.let { it to nextGain }
                        }
                    }
                    if (enabled && itemId != null && metadata[itemId]?.trackGainDb == null) {
                        scope.launch {
                            ensureTrackLoudness(itemId)
                            if (!closed && soundCheckEnabled == enabled && preloadAttempt == attempt && preloadPlan === plan) {
                                applyToPreload()
                            }
                        }
                    } else applyToPreload()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else scope.launch { apply() }
    }

    /** Platform reachability for the shared queue's offline continuation policy. */
    public fun setNetworkAvailable(available: Boolean) {
        // Connectivity callbacks arrive off-main; serialize capability generations with delivery.
        scope.launch {
            if (closed) return@launch
            val returned = available && !networkAvailable
            if (!available || returned) invalidateMeasurements()
            if (returned && lighterAhead?.resource?.isReadyForSwap != true) goOnWithOriginal()
            if (available) { sender.invalidateCapabilities(); preloadRetryAtMillis = 0L; preloadRetryAttempts = 0; preloadTriedBoundary = null }
            networkAvailable = available
            queue.deviceSongsChanged()
            answerAutoplay()
            if (available) {
                discoverMp3Ranges()
                activeDataSourceFactory?.wakeRetries(topologyChanged = returned)
                wakeRouteRecoveryNow(topologyChanged = returned)
                settlePreload()
            }
        }
    }

    /** Wakes active reads and recovery; only [networkSwitched] drops a live connection to move paths. */
    public fun notifyNetworkTopologyChanged(networkSwitched: Boolean = true) {
        scope.launch {
            if (closed || !networkAvailable) return@launch
            if (networkSwitched) {
                ConnectionNetworkEvents.networkChanged()
                invalidateMeasurements()
                goOnWithOriginal()
            }
            activeDataSourceFactory?.wakeRetries(topologyChanged = networkSwitched)
            wakeRouteRecoveryNow(topologyChanged = networkSwitched)
        }
    }

    public fun setNetworkCostClass(network: NetworkCostClass) {
        val previousNetwork = streamingQuality.network
        val before = streamingQuality.currentQuality; streamingQuality.setNetwork(network)
        if (previousNetwork != null && previousNetwork != network) {
            if (Looper.myLooper() == Looper.getMainLooper()) invalidateMeasurements()
            else scope.launch { if (!closed) invalidateMeasurements() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) discoverMp3Ranges()
        else scope.launch { if (!closed) discoverMp3Ranges() }
        if (streamingQuality.currentQuality != before) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (streamingQuality.currentQuality != StreamingQuality.Automatic) goOnWithOriginal()
                successorChoice = null
            } else scope.launch {
                if (!closed) {
                    if (streamingQuality.currentQuality != StreamingQuality.Automatic) goOnWithOriginal()
                    successorChoice = null
                }
            }
            invalidatePreloadForQualityChange(keepIfComplete = true)
        }
    }

    private fun invalidatePreloadForQualityChange(keepIfComplete: Boolean) {
        val apply = {
            if (!closed) {
                val attempt = preloadAttempt
                val keep = keepIfComplete && attempt != null && prefetchResources[attempt]?.isComplete == true
                if (!keep) {
                    preloadTriedBoundary = null
                    if (attempt != null && preloadPlan !is AndroidLocalPlaybackPlan) discardPreload(attempt) else settlePreload()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else scope.launch { apply() }
    }

    public val providerInstanceId: String get() = account.providerInstanceId
    public val additionStartsPlayback: Boolean
        get() = !queueLoading() && (!ownsActiveQueue() || queue.snapshot().entries.isEmpty())

    public fun playbackStartFailed() {
        if (!live()) return
        failure = DomainError.Transport.Unreachable
        publish()
    }

    // Only the first queue lookup belongs to the tap. Once installed, even a queue
    // waiting for its route belongs to the ordinary playback and recovery paths.
    private var opening: CompletableDeferred<Unit>? = null

    public suspend fun openQueue(lookup: suspend () -> ((AndroidPlaybackController) -> Unit)?) {
        if (!live()) return
        val choiceId = playbackChoice
        val hold = startWakeLock.hold()
        try {
            lookupChoice()?.let { choice ->
                choice.player = this
                if (!waitingGuard.isActive && choice.output?.requestFocus() == false) {
                    pause()
                    return
                }
            }
            val action = lookup() ?: return
            coroutineContext.ensureActive()
            if (closed || playbackChoice != choiceId) return
            val ready = CompletableDeferred<Unit>()
            val before = resolution
            opening = ready
            try { action(this) } finally { opening = null }
            val selection = resolution
            if (selection == null || selection === before) return
            try {
                ready.await()
            } finally {
                if (!ready.isCompleted && selection === resolution && !closed) {
                    requestGeneration++
                    selection.cancel()
                    if (!canContinueQueue()) wantsPlay = false
                    dropHeldAdditions()
                    publish()
                }
            }
        } finally { startWakeLock.release(hold) }
    }

    /** Resolves an opaque selected song id using this service's saved account, never intent credentials. */
    public fun playSong(providerInstanceId: String, rawId: String, displayTitle: String) {
        if (!live()) return
        if (providerInstanceId != account.providerInstanceId || rawId.isBlank()) {
            failure = DomainError.Auth.Forbidden; publish(); return
        }
        val known = metadata[ProviderItemId(providerInstanceId, rawId)]
        selectQueue(listOf(known ?: AndroidTrack(providerInstanceId, rawId, displayTitle)), 0,
            AndroidQueueSource.Search, "Search", resolveMetadata = true)
    }

    /**
     * Replaces the queue with [tracks] and starts [startIndex]. Every track must belong to this
     * service's account; a foreign identity is refused rather than played with the wrong credentials.
     * An album, artist or playlist queue names its source by opaque [sourceRawId]; library and search do not.
     * Duration may come from the supplied track, learned metadata, a local file or the decoder.
     * Missing duration never excludes a selected track or its neighbors.
     */
    public fun playQueue(
        tracks: List<AndroidTrack>,
        startIndex: Int,
        source: AndroidQueueSource,
        sourceName: String,
        sourceRawId: String? = null,
        shuffle: Boolean = false,
    ) {
        selectQueue(tracks, startIndex, source, sourceName, sourceRawId, shuffle)
    }

    /** Replaces the queue with a station's first songs; it asks for more as they run out (spec §29.4). */
    public fun playStation(start: AndroidStationStart) {
        selectQueue(start.tracks, 0, AndroidQueueSource.Library, start.title, station = start.station)
    }

    private fun selectQueue(
        tracks: List<AndroidTrack>, startIndex: Int, source: AndroidQueueSource, sourceName: String,
        sourceRawId: String? = null, shuffle: Boolean = false, resolveMetadata: Boolean = false,
        station: QueueStation? = null,
    ) {
        if (!live()) { android.util.Log.d("DulcetPlayQueue", "refused closed"); return }
        android.util.Log.d("DulcetPlayQueue", "received source=$source tracks=${tracks.size} start=$startIndex contact=${contactOpen()}")
        val named = source == AndroidQueueSource.Album || source == AndroidQueueSource.Artist || source == AndroidQueueSource.Playlist
        require(named == !sourceRawId.isNullOrBlank()) { "Album, artist and playlist queues, and only they, name a source" }
        if (tracks.isEmpty() || startIndex !in tracks.indices ||
            tracks.any { it.providerInstanceId != account.providerInstanceId }) {
            android.util.Log.d("DulcetPlayQueue", "refused invalid-selection")
            failure = DomainError.Auth.Forbidden; publish(); return
        }
        val pending = opening
        val choice = if (pending == null) choosePlayback() else playbackChoice
        val admittedTracks = tracks.map(::withKnownDuration)
        val admittedStartIndex = startIndex
        requestGeneration++
        heldQueueAuthorization = null
        val previousWantsPlay = wantsPlay
        if (pending == null) wantsPlay = true
        val generation = requestGeneration
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        dropHeldAdditions()
        resolution?.cancel()
        currentStartDirective?.let {
            if (it.attemptId == boundaryRecoveryAttempt || it.attemptId == heldRouteFailureAttempt) deferredStart = it
        }
        startJob?.cancel()
        currentStartDirective = null
        admittedTracks.forEach { remember(it) }
        val chosen = admittedTracks[admittedStartIndex]
        fun superseded() = closed || generation != requestGeneration || choice != playbackChoice
        fun replaceSelection(song: Song?, allowUnavailable: Boolean = false): PlaybackQueueStartDirective? {
            if (superseded()) return null
            goOnWithOriginal(); currentRead = null; qualitySwapFloorMs = null; successorChoice = null
            successorBytes = 0L; seekBufferingAttempt = null; seekCompletedAtSeconds = 0.0
            cancelAutoplayWait()
            resetRouteRecovery(); boundaryRecoveryAttempt = null
            wantsPlay = true
            queueConfirmation = null
            command(PlaybackCommand.Stop(id()))
            failure = null; consumed = AtomicLong()
            val kind = when (source) {
                AndroidQueueSource.Album -> QueueSourceKind.Album
                AndroidQueueSource.Artist -> QueueSourceKind.Artist
                AndroidQueueSource.Playlist -> QueueSourceKind.Playlist
                AndroidQueueSource.Library -> QueueSourceKind.Library
                AndroidQueueSource.Search -> QueueSourceKind.Search
            }
            val transition = queue.replaceAndStart(PlaybackQueueRequest(
                admittedTracks.map { track ->
                    val id = ProviderItemId(track.providerInstanceId, track.rawId)
                    val selected = song?.takeIf { track.rawId == chosen.rawId }
                    val kept = metadata[id]
                    PlaybackQueueItem(id, selected?.track?.durationMilliseconds?.milliseconds
                        ?: track.durationMilliseconds?.milliseconds ?: kept?.durationMilliseconds?.milliseconds,
                        track.albumRawId ?: selected?.track?.albumRawId ?: kept?.albumRawId
                        ?: if (source == AndroidQueueSource.Album) sourceRawId else null)
                },
                QueueSourceContext(kind, sourceRawId?.let { ProviderItemId(account.providerInstanceId, it) },
                    sourceName.ifBlank { source.name }),
                if (shuffle) null else admittedStartIndex, shuffle, station = station),
                allowUnavailable = allowUnavailable)
            android.util.Log.d("DulcetPlayQueue", "accepted entries=${queue.snapshot().entries.size} directive=${transition.startDirective != null} generation=$generation")
            capture(transition.effects)
            captureEdit(queue.setAutoplay(preferences.getBoolean("autoplay", true)))
            captureEdit(queue.setCrossfade(crossfadeSeconds.seconds))
            if (pending != null) pendingChoice?.let {
                heldAdditions += it.additions
                it.additions.clear()
                // Completing the lookup can immediately release its guard, before start() runs.
                if (transition.startDirective != null && wantsPlay) protectStart()
            }
            installedChoice = choice
            applyHeldAdditions()
            if (pending != null) {
                publish()
                pending.complete(Unit)
            }
            return transition.startDirective
        }
        fun holdSelectionForContact(): Boolean {
            val contact = serverContact ?: return false
            // A saved account with no connection choice still follows §13.1. Only an already
            // chosen connection may retain Play across a transient loss of verification.
            if (contactOpen() || !contact.isChosen() || authorization == null ||
                authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)) return false
            // A raw-ID request waits for metadata after contact recovers; duration may stay unknown.
            if (resolveMetadata) return false
            heldQueueAuthorization = authorization
            val directive = replaceSelection(null) ?: run { heldQueueAuthorization = null; return false }
            needsReconnect = true
            publish()
            if (queue.snapshot().currentSession?.playbackSessionId == directive.playbackSessionId)
                start(directive, authorization = authorization)
            return true
        }
        val reachableAtTap = networkAvailable && serverAvailable
        var recoveredRawContact = false
        suspend fun awaitRawContact(): Boolean {
            val contact = serverContact ?: return false
            if (!resolveMetadata || contactOpen() || !contact.isChosen() || authorization == null ||
                authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)) return false
            needsReconnect = true; publish()
            do {
                contact.awaitOpen()
                coroutineContext.ensureActive()
                if (superseded() ||
                    authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)) return false
            } while (!contactOpen())
            recoveredRawContact = true
            return true
        }
        resolution = scope.launch {
            try {
                // Selection needs availability only. The selected attempt acquires and validates
                // its protected file in start(); an unleased preflight would leave a gap where
                // Clear Cache can remove it and also touches LRU for a choice not yet started.
                val downloaded = localPlans?.isLocallyPlayable(chosen.rawId) == true
                val localMetadata = if (downloaded) localTrack(chosen.rawId) else null
                if (superseded()) return@launch
                localMetadata?.let(::remember)
                // Cached neighbors need their album identity too: it decides gapless boundaries
                // even when the selection came from Search or a library list. This only enriches
                // metadata; an absent duration or local record never excludes an entry.
                for (track in admittedTracks.distinctBy { it.rawId }) {
                    if (track.rawId == chosen.rawId) continue
                    val known = metadata[ProviderItemId(track.providerInstanceId, track.rawId)]
                    if (known?.durationMilliseconds != null && known.albumRawId != null) continue
                    val kept = localTrack(track.rawId)
                    coroutineContext.ensureActive()
                    if (superseded()) return@launch
                    kept?.let(::remember)
                }
                // Wait for an in-flight lineage check before resolving this selection. A rejected
                // probe follows the ordinary Reconnect path below. Local playback never waits.
                // The server was there at the tap and was just being asked who it is.
                var checkedDuringTap = false
                if (!downloaded) {
                    checkedDuringTap = reachableAtTap && !resolveMetadata &&
                        AndroidServerIdentity.isBeingChecked(account.providerInstanceId)
                    android.util.Log.d("DulcetPlayQueue", "validation-await generation=$generation")
                    serverContact?.awaitValidation()
                    android.util.Log.d("DulcetPlayQueue", "validation-finished contact=${contactOpen()} current=${generation == requestGeneration} generation=$generation")
                }
                if (superseded()) return@launch
                if (!downloaded) awaitRawContact()
                if (superseded()) return@launch
                if (!downloaded && !authorizesRemoteReply(authorization) && holdSelectionForContact()) return@launch
                if (!downloaded && !authorizesRemoteReply(authorization)) {
                    android.util.Log.d("DulcetPlayQueue", "refused before-metadata contact=${contactOpen()} authorizationPresent=${authorization != null} epochMatches=${authorization != null && authorization == AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)} generation=$generation")
                    // Saved and not connected (§13.1): the song needs the server, so nothing is
                    // sent and the queue stays as it was; the surface offers Reconnect.
                    needsReconnect = true
                    return@launch
                }
                val knownOffline = !networkAvailable || (!serverAvailable && localPlans != null && !recoveredRawContact)
                var lineLost = checkedDuringTap && knownOffline
                if (!downloaded && knownOffline && !shuffle && !lineLost) {
                    android.util.Log.d("DulcetPlayQueue", "refused offline generation=$generation")
                    failure = DomainError.Transport.Unreachable
                    return@launch
                }
                val song = if (downloaded || knownOffline) null else {
                    var waited = 0.milliseconds
                    var resolved: Song? = null
                    while (resolved == null && !lineLost) {
                        if (superseded()) return@launch
                        try { resolved = loadSong(chosen.rawId) }
                        catch (cancelled: CancellationException) {
                            coroutineContext.ensureActive()
                            if (!awaitRawContact()) throw cancelled
                        } catch (failed: Exception) {
                            val error = when (failed) {
                                is AndroidPlaybackIOException -> failed.error
                                is AuthenticatedEndpointFailure -> failed.error
                                else -> DomainError.Transport.Unreachable
                            }
                            if (error is DomainError.Server.Busy) {
                                if (superseded()) return@launch
                                val retry = PlaybackRetryPolicy.decide(error, 5.seconds, 0.milliseconds, waited)
                                    as? PlaybackRetryDecision.RetryAfter ?: throw AndroidPlaybackIOException(error)
                                val wait = retry.delay.coerceAtLeast(1.seconds)
                                if (waited + wait > PlaybackRetryPolicy.maximumTotalWait) throw AndroidPlaybackIOException(error)
                                delay(wait.inWholeMilliseconds)
                                waited += wait
                                if (superseded()) return@launch
                                if (!authorizesRemoteReply(authorization) && !awaitRawContact()) break
                                continue
                            }
                            if (!checkedDuringTap || !error.isRouteTransportFailure()) throw failed
                            lineLost = true
                        }
                    }
                    resolved
                }
                if (superseded()) return@launch
                if (!downloaded && !authorizesRemoteReply(authorization) && holdSelectionForContact()) return@launch
                if (!downloaded && !authorizesRemoteReply(authorization)) {
                    android.util.Log.d("DulcetPlayQueue", "refused after-metadata contact=${contactOpen()} authorizationPresent=${authorization != null} epochMatches=${authorization != null && authorization == AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)} generation=$generation")
                    needsReconnect = true
                    return@launch
                }
                // Carry only this recovered selection through the reader's lagging outage hint.
                // start() consumes this authorization after local acquisition, as for a held queue.
                if (recoveredRawContact) heldQueueAuthorization = authorization
                val directive = replaceSelection(song, allowUnavailable = lineLost) ?: run {
                    if (superseded()) return@launch
                    wantsPlay = false; failure = DomainError.Transport.Unreachable; publish()
                    return@launch
                }
                // Guard: a held addition never starts anything (see applyHeldAdditions). Were one ever
                // to, the core's choice is already starting, and starting this entry too would cancel it.
                if (queue.snapshot().currentSession?.playbackSessionId == directive.playbackSessionId) {
                    // The check found the line gone: the song waits for it like one that was cut off.
                    if (lineLost) boundaryRecoveryAttempt = directive.attemptId
                    start(directive, song?.takeIf { directive.itemId.rawId == chosen.rawId }, authorization)
                }
            } catch (cancelled: CancellationException) {
                android.util.Log.d("DulcetPlayQueue", "cancelled current=${generation == requestGeneration} contact=${contactOpen()}")
                if (!superseded() && !contactOpen()) {
                    if (coroutineContext.isActive && holdSelectionForContact()) return@launch
                    needsReconnect = true
                }
                throw cancelled
            } catch (error: AndroidPlaybackIOException) {
                android.util.Log.d("DulcetPlayQueue", "failed playback-io current=${generation == requestGeneration}")
                if (!superseded()) failure = error.error
            } catch (_: Exception) {
                android.util.Log.d("DulcetPlayQueue", "failed unexpected current=${generation == requestGeneration}")
                if (!superseded()) failure = DomainError.Transport.Unreachable
            } finally {
                if (!closed && generation == requestGeneration && installedChoice != choice) {
                    dropHeldAdditions()
                    resolution = null
                    wantsPlay = wantsPlay && previousWantsPlay && canContinueQueue()
                    resumeQueueWork()
                }
                pending?.complete(Unit)
            }
        }
    }

    public val isServerIdentityRejected: Boolean
        get() = AndroidServerIdentity.isRejected(account.providerInstanceId)

    /** Whether a Play press can enter buffering or playback right now rather than stalling idle. */
    public fun canStartFromMediaButton(): Boolean {
        if (closed) return false
        val snapshot = queue.snapshot()
        if (snapshot.entries.isEmpty()) return false
        if (activePlan != null || startJob?.isActive == true || resolution?.isActive == true) return true
        if (heldStart != null && !contactOpen()) return networkAvailable && !isServerIdentityRejected
        return snapshot.currentIndex != null
    }

    /**
     * A song wanted before the server has answered once waits like one whose route was lost: with audio focus, the
     * CPU and unplugged headphones as during playback, and only for [AndroidPlaybackOutagePolicy.OUTAGE_MAX_MS].
     * Paused, it holds nothing and has no end.
     */
    private suspend fun limitContactWait() {
        state.map { it.playWhenReady }.distinctUntilChanged().collectLatest { wanted ->
            if (!wanted) return@collectLatest
            waitingGuard.acquire(AndroidPlaybackOutagePolicy.OUTAGE_MAX_MS)
            if (!wantsPlay) { publish(); return@collectLatest }
            delay(AndroidPlaybackOutagePolicy.OUTAGE_MAX_MS)
            abortHeldContact(DomainError.Transport.Unreachable)
        }
    }

    /** Stops waiting for server contact when a headless reconnect finished without opening it. */
    public fun abortHeldContact(error: DomainError? = null) {
        if (!live() || contactOpen()) return
        val directive = currentStartDirective ?: return
        if (startJob?.isActive != true) return
        requestGeneration++
        startJob?.cancel()
        startJob = null
        currentStartDirective = null
        heldStart = directive.copy(shouldAutoPlay = false)
        wantsPlay = false
        needsReconnect = true
        if (error != null) failure = error
        publish()
    }

    public fun play() {
        if (!live()) return
        val resolving = resolution?.takeIf { it.isActive }
        if (opening == null) {
            if (pendingChoice?.job?.isActive == true) return
            // Media3 follows a selection with Play while that same selection is still resolving.
            if (resolving == null) choosePlayback()
        }
        if (resolving != null) {
            // A new selection is still being fetched: keep the wish to play without unpausing the outgoing track.
            if (!waitingGuard.holdsWakeLock) startWakeLock.hold().let { hold ->
                resolving.invokeOnCompletion { startWakeLock.release(hold) }
            }
            wantsPlay = true; syncDataSourcePaused(); recordPlayRequested()
            if (activePlan == null) publish()
            return
        }
        if (activePlan == null) {
            val starting = startJob?.takeIf { it.isActive }
            if (starting != null) {
                // Pause let go of the CPU, and a start begun while paused never held it.
                wantsPlay = true
                protectStart()
                if (!wantsPlay) return
                if (!waitingGuard.holdsWakeLock) startWakeLock.hold().let { hold ->
                    starting.invokeOnCompletion { startWakeLock.release(hold) }
                }
                syncDataSourcePaused(); recordPlayRequested(); publish(); return
            }
            if (routeRecoveryJob?.isActive == true && wantsPlay) return
            if (refuseForeignQueue()) return
            if (heldStart != null && !contactOpen()) {
                if (serverContact?.isChosen() == true && networkAvailable && !isServerIdentityRejected) {
                    val held = heldStart!!
                    heldStart = null
                    wantsPlay = true
                    syncDataSourcePaused()
                    recordPlayRequested()
                    start(held.copy(shouldAutoPlay = true))
                    publish()
                    return
                }
                // The entry needs the server, which waits for the person (§13.1): say so, send nothing.
                needsReconnect = true; publish(); return
            }
            wantsPlay = true
            syncDataSourcePaused()
            routeRecoveryStartedAt = null; routeRecoveryAttemptCount = 0
            routeRecoveryRestarts = null; boundaryRecoveryAttempt = null
            recordPlayRequested()
            val failed = queue.snapshot().currentSession?.currentAttempt?.phase == PlaybackAttemptPhase.Failed
            val allowRemoteRetry = networkAvailable && contactOpen()
            val routeRecovery = if (failed && heldRouteFailureAttempt == queue.snapshot().currentSession?.currentAttempt?.attemptId)
                queue.retryCurrentForRouteRecovery(true).takeIf { it.startDirective != null } else null
            val retry = routeRecovery ?: if (failed) queue.retryCurrent(allowUnavailableCurrent = allowRemoteRetry)
                else queue.restartCurrent(ServerId(account.providerInstanceId))
            remoteRetryAttempt = retry.startDirective?.attemptId?.takeIf { allowRemoteRetry }
            if (retry.startDirective == null) {
                wantsPlay = false
                if (!contactOpen()) needsReconnect = true
                publish()
                return
            }
            transition(retry, preserveRouteRecovery = routeRecovery != null, boundaryRecovery = !failed || routeRecovery != null)
        } else {
            wantsPlay = true
            syncDataSourcePaused()
            recordPlayRequested()
            applyPlayIntent()
        }
    }

    private fun applyPlayIntent() {
        if (wantsPlay) protectStart()
        if (wantsPlay && !waitingGuard.isInterrupted) {
            command(PlaybackCommand.Play(id()))
            waitingGuard.releaseWakeLock()
        } else {
            command(PlaybackCommand.Pause(id()))
        }
    }

    /**
     * Tells the core the person pressed Play (spec §12.12 rules 3 and 4), before the engine hears
     * it and whatever its readiness: it begins a new pass, and it lets a skip past a restored
     * entry that fails before Ready play on instead of staying paused.
     */
    private fun recordPlayRequested() {
        val session = queue.snapshot().currentSession ?: return
        capture(queue.recordPlayRequested(session.playbackSessionId).effects)
    }
    public fun pause() {
        if (!live()) return
        choosePlayback()
        wantsPlay = false
        goOnWithOriginal()
        resetActiveMeasurementWindows()
        syncDataSourcePaused()
        routeRecoveryJob?.cancel(); routeRecoveryJob = null
        // Always to the engine, even with no attempt in progress: one that is over, or one of a
        // queue that has ended, would otherwise go on asking to play, and the media session would
        // report it. An engine holding nothing refuses the Pause, which is not a failure.
        command(PlaybackCommand.Pause(id()))
    }
    public fun togglePlayPause() {
        if (!live()) return
        if (pendingChoice?.job?.isActive == true || state.value.playWhenReady) pause() else play()
    }
    /**
     * Seeks the attempt in progress. With none there is nothing to seek: an entry still resolving,
     * or an attempt that is over -- ended, failed, or moved past by a skip.
     */
    public fun seek(positionMilliseconds: Long) {
        if (!live() || activePlan == null) return
        qualitySwapFloorMs = null
        seekBufferingAttempt = activePlan?.androidAttemptId
        seekCompletedAtSeconds = 0.0
        goOnWithOriginal()
        command(PlaybackCommand.Seek(id(), positionMilliseconds.coerceAtLeast(0).milliseconds))
    }
    private fun seekBy(deltaMilliseconds: Long) {
        if (!live() || activePlan == null) return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it >= 0 }
        val target = (exo.currentPosition + engine.mediaTimeOffsetMilliseconds + deltaMilliseconds).coerceAtLeast(0)
        seek(duration?.let { target.coerceAtMost(it) } ?: target)
    }
    public fun stop() {
        if (!live()) return
        choosePlayback()
        resetRouteRecovery()
        dropLighterAhead()
        currentRead = null; qualitySwapFloorMs = null; successorChoice = null
        successorBytes = 0L; seekBufferingAttempt = null; seekCompletedAtSeconds = 0.0
        requestGeneration++; resolution?.cancel(); startJob?.cancel(); wantsPlay = false
        heldStart = null; heldQueueAuthorization = null; needsReconnect = false
        queueConfirmation = null
        dropHeldAdditions()
        command(PlaybackCommand.Stop(id()))
    }

    /**
     * Observes completion of playback delivery work queued before this call, without initiating
     * a send or cancelling one. Returns the durable plays still pending (for example after a
     * refused send). Call after a session ends to witness its complete successful delivery
     * window; while playback continues, later events can of course queue more work.
     */
    public suspend fun awaitQueuedPlaybackDelivery(): Int = withContext(Dispatchers.Main.immediate) {
        check(!closed) { "The playback controller is closed" }
        val pending = CompletableDeferred<Int>()
        deliveries.send(DeliveryWork.Barrier(pending))
        pending.await()
    }

    /** Moves to the next entry. At the end of the queue without repeat-all it does nothing. */
    public fun next() {
        if (!live() || refuseForeignQueue() || !queueHasNext()) return
        // A skip cancels an outstanding selection but keeps the installed queue's Pause intent valid.
        if (queueLoading()) choosePlayback()
        val canTakeOver = wantsPlay && preloadAttempt != null && engine.holdsGaplessPreload(preloadAttempt!!)
        val result = queue.next(shouldAutoPlay = wantsPlay, takesOverPreloaded = canTakeOver)
        val takeOver = result.takeOverAttemptId
        if (takeOver != null) {
            resetRouteRecovery()
            boundaryRecoveryAttempt = null; routeRecoveryRestarts = null
            requestGeneration++; resolution?.cancel(); startJob?.cancel()
            dropHeldAdditions()
            capture(result.effects)
            if (engine.takeOverGaplessPreload(takeOver)) {
                sessionBridge?.refresh()
                activePlan?.let(::loadArtwork)
                publish()
                fillQueueMetadata()
                return
            }
            transition(queue.replayCurrent(ServerId(account.providerInstanceId), shouldAutoPlay = wantsPlay), boundaryRecovery = wantsPlay)
            return
        }
        routeRecoveryRestarts = null
        transition(result, boundaryRecovery = wantsPlay)
    }

    /**
     * Moves to the previous entry. At the start of the queue without repeat-all there is none, so
     * the current song restarts instead; the queue is never cleared by Previous.
     */
    public fun previous() = previous(restartIfPlayed = false)

    /** Restarts the current song once it has played a few seconds, as a music player's back button does. */
    public fun skipToPrevious() = previous(restartIfPlayed = true)

    private fun previous(restartIfPlayed: Boolean) {
        if (!live() || refuseForeignQueue()) return
        if (queueLoading()) choosePlayback()
        routeRecoveryRestarts = null
        if (restartIfPlayed && activePlan != null && exo.currentPosition > RESTART_THRESHOLD_MILLISECONDS &&
            engine.seekability == PlaybackSeekability.Seekable) seek(0)
        else if (queueHasPrevious()) transition(queue.previous(shouldAutoPlay = wantsPlay), boundaryRecovery = wantsPlay)
        else restartCurrentSong()
    }

    private fun restartCurrentSong() {
        if (activePlan == null) return
        if (engine.seekability == PlaybackSeekability.Seekable) seek(0)
        else {
            // An unseekable stream restarts as a new session of the same entry, which re-requests
            // it. That reaches the entry anew, so the person's Previous begins a new pass here as
            // it does wherever Previous moves (spec §12.12 rule 3). It restarts from the top and
            // clears the saved position, as a seek to zero would leave it: `replayCurrent`, not
            // `restartCurrent`, which resumes the listen (Play after a stop, spec §15.5).
            recordPlayRequested()
            transition(queue.replayCurrent(ServerId(account.providerInstanceId)))
        }
    }

    /** Plays the Up Next entry the user picked. Addressed by entry identity, never by row index. */
    public fun jumpTo(queueEntryId: String): Boolean {
        if (!live() || refuseForeignQueue()) return false
        if (opening == null) choosePlayback()
        val result = queue.jumpTo(QueueEntryId(queueEntryId))
        if (result.startDirective == null) return false
        wantsPlay = true
        transition(result)
        return true
    }

    /**
     * Play Next and Add to Queue (spec §14.1): [tracks] go straight after the current entry, in the
     * order given, or at the end. With no queue of this account's to add to, they play instead, as
     * a new queue from the first of them -- "Play Next" in an empty player means "play this".
     * Adding never touches the current session. The same rules as the Apple shells', through the
     * same core call.
     *
     * While a new queue is still resolving the addition is accepted and held, then applied to that
     * queue the moment it is in place, in the order the additions were made -- exactly where it would
     * have landed had the queue already started, as the Apple shells accept it. Held additions share
     * that queue's fate: one that is superseded, stopped or fails before it starts takes them with it,
     * and [AndroidPlaybackState.droppedAdditions] says so.
     *
     * False, and nothing changed, when refused: a closed controller, no tracks, or a track of another
     * account. A duration that the server omitted is learned from the decoder when available.
     */
    public fun addToQueue(
        tracks: List<AndroidTrack>,
        insertion: AndroidQueueInsertion,
        source: AndroidQueueSource,
        sourceName: String,
        sourceRawId: String? = null,
        forChoice: Long? = null,
    ): Boolean {
        if (!live()) return false
        val named = source == AndroidQueueSource.Album || source == AndroidQueueSource.Artist || source == AndroidQueueSource.Playlist
        require(named == !sourceRawId.isNullOrBlank()) { "Album, artist and playlist queues, and only they, name a source" }
        if (tracks.isEmpty() || tracks.any { it.providerInstanceId != account.providerInstanceId }) return false
        val admitted = tracks.map(::withKnownDuration)
        if (forChoice != null && forChoice != (loadingChoice ?: installedChoice)) {
            reportDropped(admitted.size)
            return true
        }
        val lookup = lookupChoice()
        if (lookup != null || resolution?.isActive == true) {
            val addition = HeldAddition(admitted, insertion, source, sourceName, sourceRawId)
            if (lookup != null) {
                lookup.player = this
                lookup.additions += addition
            } else heldAdditions += addition
            return true
        }
        // The core's queue decides emptiness, not what a surface shows: an entry still resolving
        // shows no title yet, and playing instead would throw away what the person just started.
        if (additionStartsPlayback) {
            playQueue(admitted, 0, source, sourceName, sourceRawId)
            return true
        }
        return enqueue(admitted, insertion, source, sourceName, sourceRawId)
    }

    private class HeldAddition(
        val tracks: List<AndroidTrack>,
        val insertion: AndroidQueueInsertion,
        val source: AndroidQueueSource,
        val sourceName: String,
        val sourceRawId: String?,
    )

    /** True while a new queue is resolving: the core still holds the queue it will replace. */
    private fun queueLoading(): Boolean = installedChoice != playbackChoice &&
        (lookupChoice() != null || resolution?.isActive == true)

    // The core can advance while a replacement is being looked up. Only the winning queue
    // may start the next read, whether the boundary was a natural end or a lost connection.
    private fun canContinueQueue(): Boolean = activePlan != null || deferredStart != null ||
        heldRouteFailureAttempt != null || autoplayWait != null

    private fun resumeQueueWork() {
        if (closed) return
        if (queueLoading() || !ownsActiveQueue()) { publish(); return }
        val next = deferredStart
        deferredStart = null
        if (next != null && queue.snapshot().currentSession?.currentAttempt?.attemptId == next.attemptId) {
            start(next)
        } else if (wantsPlay && activePlan == null) {
            heldRouteFailureAttempt?.let { scheduleRouteRecovery(it, routeRecoveryError, immediate = true, countEpisode = false) }
        }
        publish()
    }

    private fun releaseIdleOutput() {
        if (wantsPlay) return
        // A new lookup can still be using the outgoing song's focus when that song or its wait ends.
        if (lookupChoice()?.player === this) waitingGuard.releaseWakeLock() else waitingGuard.release()
    }

    private fun protectStart() {
        if (waitingGuard.isActive) return
        waitingGuard.protectOutput(lookupChoice()?.takeOutput())
    }

    private fun lookupChoice() = pendingChoice?.takeIf {
        it.accountId == providerInstanceId && it.job.isActive && installedChoice != playbackChoice
    }

    /** An album added on TV may itself arrive after the queue it was meant for. */
    public val loadingChoice: Long? get() = playbackChoice.takeIf { queueLoading() }

    /**
     * The held additions, applied to the queue just put in place in the order they were made. They are
     * all this resolution's: nothing else is ever held (see [heldAdditions]).
     *
     * This queue was replaced a moment ago, so no preload holds a natural end yet. The edit cannot
     * start an entry; [playQueue] guards the start that follows regardless.
     */
    private fun applyHeldAdditions() {
        val held = heldAdditions.toList()
        heldAdditions.clear()
        for (addition in held) {
            enqueue(addition.tracks, addition.insertion, addition.source, addition.sourceName, addition.sourceRawId)
        }
    }

    /** Drops the held additions with the resolution they were for, and says so when there were any. */
    private fun dropHeldAdditions() {
        if (heldAdditions.isEmpty()) return
        val tracks = heldAdditions.sumOf { it.tracks.size }
        heldAdditions.clear()
        reportDropped(tracks)
    }

    private fun reportDropped(tracks: Int) {
        if (closed) return
        droppedAdditions = AndroidDroppedAdditions(++droppedAdditionsSequence, tracks)
        publish()
    }

    /**
     * Claims drop [sequence] for a surface about to tell the person: true for the one call that
     * clears it, false once it is cleared or replaced, so two surfaces never both say it. A later drop
     * is kept.
     */
    public fun dismissDroppedAdditions(sequence: Long): Boolean {
        if (!live() || droppedAdditions?.sequence != sequence) return false
        droppedAdditions = null
        publish()
        return true
    }

    private fun enqueue(
        tracks: List<AndroidTrack>,
        insertion: AndroidQueueInsertion,
        source: AndroidQueueSource,
        sourceName: String,
        sourceRawId: String?,
    ): Boolean {
        tracks.forEach { remember(it) }
        val accepted = edit {
            queue.enqueue(PlaybackQueueInsertion(
                tracks.map { PlaybackQueueItem(ProviderItemId(it.providerInstanceId, it.rawId), it.durationMilliseconds?.milliseconds, it.albumRawId) },
                QueueSourceContext(source.kind(), sourceRawId?.let { ProviderItemId(account.providerInstanceId, it) },
                    sourceName.ifBlank { source.name }),
                when (insertion) {
                    AndroidQueueInsertion.PlayNext -> QueueInsertionMode.PlayNext
                    AndroidQueueInsertion.AddToQueue -> QueueInsertionMode.Append
                }))
        }
        if (accepted) {
            queueConfirmation = AndroidQueueConfirmation(++confirmationSequence, insertion, tracks.size)
            publish()
        }
        return accepted
    }

    /**
     * Moves the entry named by [queueEntryId] to [toIndex] in [AndroidPlaybackState.queue], which is
     * the whole queue in the order the listener sees. The current session plays on. False, and
     * nothing changed, for an entry no longer queued or a position outside the queue.
     *
     * Only Up Next is reordered, as on the Apple shells, whose list moves only the rows after the
     * playing one: the current entry, an entry already played, and a position at or before the
     * current entry are refused. Moving onto the current entry's position would put the entry
     * before it, where Next never reaches it. With no current entry the whole queue is Up Next.
     *
     * Refused while a new queue is loading: the edit would change the queue about to be replaced.
     */
    public fun moveEntry(queueEntryId: String, toIndex: Int): Boolean {
        if (!live() || queueLoading() || refuseForeignQueue()) return false
        val snapshot = queue.snapshot()
        snapshot.currentIndex?.let { current ->
            val from = snapshot.entries.indexOfFirst { it.queueEntryId.value == queueEntryId }
            if ((from != -1 && from <= current) || toIndex <= current) return false
        }
        return edit { queue.move(QueueEntryId(queueEntryId), toIndex) }
    }

    /**
     * Removes an entry that is not playing. The current entry is refused rather than interpreted
     * (spec §14.1): removing it would either stop the music or start something, and Next and Pause
     * already say which. False, and nothing changed, for the current entry or one no longer queued,
     * or while a new queue is loading (the queue shown is about to be replaced).
     */
    public fun removeEntry(queueEntryId: String): Boolean {
        if (!live() || queueLoading() || refuseForeignQueue()) return false
        return edit { queue.remove(QueueEntryId(queueEntryId)) }
    }

    /**
     * Removes every entry after the current one (spec §14.1). The current session plays on. False,
     * and nothing changed, while a new queue is loading (the queue shown is about to be replaced).
     */
    public fun clearUpcoming(): Boolean {
        if (!live() || queueLoading() || refuseForeignQueue()) return false
        return edit { queue.clearUpcoming() }
    }

    /**
     * Applies a queue edit. No edit is a session boundary (spec §14.1), so unlike [transition] this
     * stops nothing and starts nothing: it republishes the queue. If the edit discards a preload
     * holding a natural end, the core supplies the replacement start here.
     */
    private inline fun edit(change: () -> PlaybackQueueTransition): Boolean {
        val result = try { change() } catch (_: IllegalArgumentException) { return false }
        if (result.startDirective != null) { transition(result); return true }
        result.discardedPreloadAttemptId?.let { preloadTriedBoundary = null; discardPreload(it) }
        capture(result.effects)
        publish()
        fillQueueMetadata()
        return true
    }

    private fun AndroidQueueSource.kind(): QueueSourceKind = when (this) {
        AndroidQueueSource.Album -> QueueSourceKind.Album
        AndroidQueueSource.Artist -> QueueSourceKind.Artist
        AndroidQueueSource.Playlist -> QueueSourceKind.Playlist
        AndroidQueueSource.Library -> QueueSourceKind.Library
        AndroidQueueSource.Search -> QueueSourceKind.Search
    }

    private fun captureEdit(result: PlaybackQueueTransition) {
        if (result.stopPointReached) {
            wantsPlay = false
            clearSleepTimer()
        }
        result.discardedPreloadAttemptId?.let { preloadTriedBoundary = null; discardPreload(it) }
        capture(result.effects)
        result.startDirective?.let(::start)
    }

    public fun setAutoplay(enabled: Boolean) {
        if (!live()) return
        preferences.edit().putBoolean("autoplay", enabled).apply()
        if (ownsActiveQueue() || queue.activeServerId() == null) captureEdit(queue.setAutoplay(enabled))
        publish()
    }

    public fun setCrossfade(seconds: Int) {
        if (!live()) return
        crossfadeSeconds = PlaybackCrossfade.decodeSeconds(seconds)
        preferences.edit().putInt("crossfade-seconds", crossfadeSeconds).apply()
        if (ownsActiveQueue() || queue.activeServerId() == null) captureEdit(queue.setCrossfade(crossfadeSeconds.seconds))
        publish()
    }

    public fun setSleepTimer(choice: SleepTimerChoice?) {
        if (!live() || refuseForeignQueue()) return
        clearSleepTimer()
        sleepTimer = choice
        val stopPoint = when (choice) {
            SleepTimerChoice.EndOfTrack -> PlaybackStopPoint.EndOfCurrentEntry
            SleepTimerChoice.EndOfQueue -> PlaybackStopPoint.EndOfQueue
            else -> null
        }
        preloadTriedBoundary = null
        captureEdit(queue.setStopPoint(stopPoint))
        choice?.let { SleepTimerCountdown.lengthMilliseconds(it) }?.let {
            sleepCountdown.start(it, SystemClock.elapsedRealtime())
            timerHandler.postDelayed(timerTick, 250)
        }
        publish()
    }

    private fun clearSleepTimer() {
        sleepTimer = null
        sleepCountdown.cancel()
        timerHandler.removeCallbacks(timerTick)
        preloadTriedBoundary = null
        if (ownsActiveQueue() || queue.activeServerId() == null) captureEdit(queue.setStopPoint(null))
        engine.setSleepGain(1.0)
    }

    internal fun tickSleepTimer() {
        val now = SystemClock.elapsedRealtime()
        engine.setSleepGain(sleepCountdown.gain(now))
        if (sleepCountdown.remainingMilliseconds(now) == 0L) {
            pause()
            clearSleepTimer()
        }
        publish()
    }

    public fun dismissQueueConfirmation(sequence: Long): Boolean {
        if (!live() || queueConfirmation?.sequence != sequence) return false
        queueConfirmation = null
        publish()
        return true
    }

    private fun cancelAutoplayWait() {
        autoplayWait?.cancel()
        autoplayWait = null
        queue.cancelAutoplayWait()
    }

    /** Songs on this device carry on where the server can't be asked (§14.8). */
    private fun answerAutoplayFromDevice(): Boolean {
        if (closed || !ownsActiveQueue() || playsFromServer() || autoplayJob != null || !wantsPlay) return false
        return addAutoplayFromDevice()
    }

    private fun addAutoplayFromDevice(): Boolean {
        val answer = queue.answerAutoplayFromDevice { localPlans?.isLocallyPlayable(it.rawId) == true } ?: return false
        answer.songs.forEach {
            remember(AndroidTrack(account.providerInstanceId, it.rawId, it.title, it.artistName, it.albumTitle,
                it.durationMilliseconds, it.artworkKey, it.albumRawId))
        }
        captureEdit(answer.transition)
        publish()
        return true
    }

    private fun answerAutoplay() {
        if (queueLoading()) return
        if (answerAutoplayFromDevice()) return
        if (closed || !ownsActiveQueue() || !contactOpen() || !networkAvailable || autoplayAuthenticationRefused || autoplayJob != null) return
        val remaining = autoplayRetryAt - android.os.SystemClock.elapsedRealtime()
        if (remaining > 0) {
            timerHandler.removeCallbacks(autoplayRetry)
            timerHandler.postDelayed(autoplayRetry, remaining)
            return
        }
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) ?: return
        val request = queue.takeAutoplayRequest() ?: return
        // Start dispatched: publication must finish before an immediate fake transport answers.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var stationPage: StationPage? = null
            val tracks = try {
                boundaries?.autoplayCandidates?.takeIf { request.station == null }
                    ?.invoke(request.seed.rawId, request.excludedRawIds, request.count)
                    ?: run {
                        val transport = autoplayTransport ?: KtorLibraryEndpointTransport(
                            LibraryBrowseRequest(account.providerInstanceId, account.normalizedBaseUrl,
                                account.username, account.password, account.allowLocalHttp),
                            saltSource = null, logSink = null, hostResolver = systemHostResolver(),
                        ).also { autoplayTransport = it }
                        val authorize = {
                            if (closed || !contactOpen() ||
                                authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId))
                                throw CancellationException("autoplay authorization retired")
                        }
                        val station = request.station
                        if (station == null) {
                            AutoplayCandidateSource(account.providerInstanceId, transport, authorizeRequest = authorize)
                                .candidates(request.seed.rawId, request.excludedRawIds, request.count)
                        } else {
                            // The last artist queued, so the page does not open on them again.
                            val last = queue.snapshot().entries.lastOrNull()?.let { metadata[it.itemId]?.artist }
                            RadioSource(account.providerInstanceId, transport, authorizeRequest = authorize)
                                .songs(station, request.excludedRawIds, request.count, last)
                                .also { stationPage = it }.songs
                        }.map(LibraryTrack::toAndroidTrack)
                    }
            } catch (failure: Exception) {
                // Retired operations cannot change a replacement's quiet period or credentials state.
                if (closed || autoplayJob !== coroutineContext[Job]) return@launch
                val error = failure.asLibraryError()
                val delay = maxOf(5_000L, (error as? DomainError.Server.Busy)?.retryAfter?.inWholeMilliseconds ?: 0)
                autoplayRetryAt = android.os.SystemClock.elapsedRealtime().let { now ->
                    if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay
                }
                // A refusal waits for credentials to change; transient errors get a timed retry.
                if (error is DomainError.Auth) autoplayAuthenticationRefused = true
                if (!closed) queue.releaseAutoplayRequest(request.key)
                if (failure is CancellationException) throw failure
                // The player learns that a server is away only from what fails, and this did.
                if (ownsActiveQueue() && error !is DomainError.Server.Busy && error.automaticRetryFloorMillis() != null)
                    addAutoplayFromDevice()
                return@launch
            }
            if (closed || autoplayJob !== coroutineContext[Job] || !networkAvailable || !contactOpen() ||
                authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)) {
                if (!closed) queue.releaseAutoplayRequest(request.key)
                return@launch
            }
            tracks.forEach(::remember)
            val items = tracks.map {
                PlaybackQueueItem(ProviderItemId(it.providerInstanceId, it.rawId), it.durationMilliseconds?.milliseconds, it.albumRawId)
            }
            val page = stationPage
            captureEdit(if (page == null) queue.appendAutoplay(request.key, items)
                else queue.appendStationPage(request.key, items, page.returned, page.session))
            publish()
        }
        autoplayJob = job
        autoplayKey = request.key
        job.invokeOnCompletion {
            if (!closed) queue.releaseAutoplayRequest(request.key)
            if (autoplayJob === job) {
                autoplayJob = null
                autoplayKey = null
                if (!closed) timerHandler.post(autoplayRetry)
            }
        }
        job.start()
    }

    public fun setShuffle(enabled: Boolean) {
        if (!live() || refuseForeignQueue()) return
        preloadTriedBoundary = null; captureEdit(queue.setShuffle(enabled)); publish()
    }

    public fun cycleRepeatMode() {
        if (!live() || refuseForeignQueue()) return
        preloadTriedBoundary = null; captureEdit(queue.cycleRepeatMode()); publish()
    }

    private fun queueHasNext(): Boolean {
        val snapshot = queue.snapshot()
        val index = snapshot.currentIndex ?: return false
        return index < snapshot.entries.lastIndex || snapshot.repeatMode == QueueRepeatMode.All
    }

    private fun queueHasPrevious(): Boolean {
        val snapshot = queue.snapshot()
        val index = snapshot.currentIndex ?: return false
        return index > 0 || snapshot.repeatMode == QueueRepeatMode.All
    }

    private fun transition(
        transition: PlaybackQueueTransition,
        preserveRouteRecovery: Boolean = false,
        boundaryRecovery: Boolean = false,
    ) {
        if (!preserveRouteRecovery) resetRouteRecovery()
        else transition.startDirective?.attemptId?.let { heldRouteFailureAttempt = it }
        dropLighterAhead()
        if (!preserveRouteRecovery) {
            qualitySwapFloorMs = null
            successorChoice = null
            successorBytes = 0L
        }
        seekBufferingAttempt = null; seekCompletedAtSeconds = 0.0
        currentStartDirective = null
        boundaryRecoveryAttempt = if (boundaryRecovery) transition.startDirective?.attemptId else null
        requestGeneration++; resolution?.cancel(); startJob?.cancel()
        // A move within the queue the core holds abandons a new queue still loading, and with it
        // what was held for that queue.
        dropHeldAdditions()
        command(PlaybackCommand.Stop(id()))
        capture(transition.effects)
        transition.startDirective?.let { start(it) }
        publish()
        fillQueueMetadata()
    }

    /** [container] is null for a format this device cannot play directly; it is then transcoded. */
    private data class Song(val container: AudioContainer?, val duration: kotlin.time.Duration?, val track: AndroidTrack)
    private suspend fun loadSong(rawId: String): Song {
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        suspend fun fetch(): AuthenticatedEndpointResponse {
            if (!authorizesRemoteReply(authorization)) throw CancellationException("metadata authorization retired")
            return boundaries?.loadSong?.invoke(rawId) ?: requests.request("getSong", mapOf("id" to rawId))
        }
        val response = try { fetch() }
        catch (first: Throwable) {
            if (!first.isNetworkChanged()) throw first
            try { fetch() }
            catch (second: Throwable) {
                if (second.isNetworkChanged()) throw AndroidPlaybackIOException(DomainError.Transport.Unreachable)
                throw second
            }
        }
        if (!authorizesRemoteReply(authorization)) throw CancellationException("metadata authorization retired")
        busyStatus(response.statusCode, response.headers.retryAfter)?.let { throw AndroidPlaybackIOException(it) }
        val envelope = parseLibraryEnvelope(response.body.decodeToString())
        if (response.statusCode in 200..299 && envelope != null && envelope.status == "failed") {
            // The server's own answer names whose failure it is: code 70 is a song it no longer
            // has, which is the track's (spec §12.12); an unknown code is not guessed at.
            val error = envelope.payload["error"] as? JsonObject
            val code = (error?.get("code") as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: -1
            throw AndroidPlaybackIOException(AccountConnectionContract.mapSubsonicError(code, "", response.redactedUrl))
        }
        if (response.statusCode !in 200..299) {
            val error = when {
                response.statusCode == 401 -> DomainError.Auth.InvalidCredentials
                response.statusCode == 403 -> DomainError.Auth.Forbidden
                AndroidPlaybackOutagePolicy.isGatewayWithoutServer(response.statusCode, response.headers.contentType) ->
                    DomainError.Transport.Unreachable
                else -> DomainError.Server.Unknown(response.statusCode)
            }
            throw AndroidPlaybackIOException(error)
        }
        if (envelope?.status != "ok")
            throw AndroidPlaybackIOException(DomainError.Protocol.MalformedEnvelope)
        val song = envelope.payload["song"] as? JsonObject
            ?: throw AndroidPlaybackIOException(DomainError.Protocol.MalformedEnvelope)
        fun field(name: String) = (song[name] as? JsonPrimitive)?.contentOrNull
        if (field("id") != rawId) throw AndroidPlaybackIOException(DomainError.Protocol.MalformedEnvelope)
        val container = when (field("suffix")?.lowercase()) {
            "mp3" -> AudioContainer.Mp3
            "mp4", "m4a" -> AudioContainer.Mp4
            "flac" -> AudioContainer.Flac
            "ogg", "opus" -> AudioContainer.Ogg
            "wav" -> AudioContainer.Wav
            "aac" -> AudioContainer.AdtsAac
            // wma, aiff, ape, dsf, m4b and anything unknown: not refused, transcoded (see start()).
            else -> null
        }
        val duration = (song["duration"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }?.seconds
        val bitRate = (song["bitRate"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.takeIf { it > 0 }
        val known = metadata[ProviderItemId(account.providerInstanceId, rawId)]
        val track = AndroidTrack(account.providerInstanceId, rawId,
            field("title")?.takeIf { it.isNotBlank() } ?: known?.title?.takeIf { it.isNotBlank() } ?: untitledTitle,
            field("artist")?.takeIf { it.isNotBlank() } ?: known?.artist,
            field("album")?.takeIf { it.isNotBlank() } ?: known?.album,
            duration?.inWholeMilliseconds ?: known?.durationMilliseconds,
            field("coverArt")?.takeIf { it.isNotBlank() } ?: known?.artworkKey,
            field("albumId") ?: known?.albumRawId,
            field("dulcetService"), song.streamedIsrc(), field("artistId")?.takeIf { it.isNotBlank() } ?: known?.artistRawId,
            song.songGainDb() ?: known?.trackGainDb, song.songPeak() ?: known?.trackPeak)
        if (authorizesRemoteReply(authorization)) {
            remember(track)
            if (bitRate != null) sourceRates[ProviderItemId(account.providerInstanceId, rawId)] = bitRate
        }
        return Song(container, duration, track)
    }

    /** [rawId]'s metadata as its download kept it, or null; never a request. */
    private suspend fun localTrack(rawId: String): AndroidTrack? = localPlans?.let { source ->
        try { source.localTrack(rawId) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }?.takeIf { it.providerInstanceId == account.providerInstanceId && it.rawId == rawId }

    private fun remember(track: AndroidTrack) {
        val id = ProviderItemId(track.providerInstanceId, track.rawId)
        val known = metadata[id]
        val titled = if (track.title.isBlank()) track.copy(title = known?.title?.takeIf { it.isNotBlank() } ?: untitledTitle) else track
        metadata[id] = if (known == null) titled else AndroidTrack(track.providerInstanceId, track.rawId,
            titled.title, track.artist ?: known.artist, track.album ?: known.album,
            track.durationMilliseconds ?: known.durationMilliseconds, track.artworkKey ?: known.artworkKey,
            track.albumRawId ?: known.albumRawId, track.service ?: known.service, track.isrc ?: known.isrc,
            track.artistRawId ?: known.artistRawId, track.trackGainDb ?: known.trackGainDb, track.trackPeak ?: known.trackPeak)
    }

    private fun recordAttemptGain(attemptId: AttemptId, gain: Float?) {
        val key = attemptId.value
        attemptGains[key] = gain ?: 1f
        recentAttemptGainKeys.remove(key)
        recentAttemptGainKeys.addLast(key)
        val protected = setOfNotNull(activePlan?.androidAttemptId?.value, preloadAttempt?.value, key)
        val iterator = recentAttemptGainKeys.iterator()
        while (recentAttemptGainKeys.size > 16 && iterator.hasNext()) {
            val oldest = iterator.next()
            if (oldest !in protected) {
                iterator.remove()
                attemptGains.remove(oldest)
            }
        }
    }

    private fun attemptGain(mediaId: String): Float = attemptGains[mediaId] ?: 1f

    private fun sessionSoundCheckGain(session: PlaybackSessionId, itemId: ProviderItemId): Float? {
        currentSoundCheck?.takeIf { it.first == session }?.let { return it.second }
        val track = metadata[itemId]
        return SoundCheck.gain(soundCheckEnabled, track?.trackGainDb, track?.trackPeak).also {
            currentSoundCheck = session to it
        }
    }

    private suspend fun ensureTrackLoudness(itemId: ProviderItemId) {
        if (!soundCheckEnabled || metadata[itemId]?.trackGainDb != null) return
        localTrack(itemId.rawId)?.let(::remember)
        if (closed || !soundCheckEnabled || metadata[itemId]?.trackGainDb != null) return
        val cached = try {
            withContext(Dispatchers.IO) {
                if (closed) null
                else store.database.seenCacheQueries.selectTrack(itemId.providerInstanceId, itemId.rawId).executeAsOneOrNull()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return
        if (closed || (cached.track_gain_db == null && cached.track_peak == null)) return
        val current = metadata[itemId]
        remember(AndroidTrack(itemId.providerInstanceId, itemId.rawId,
            current?.title?.takeIf { it.isNotBlank() } ?: cached.title.orEmpty(),
            current?.artist ?: cached.artist_name, current?.album ?: cached.album_title,
            current?.durationMilliseconds ?: cached.duration_milliseconds,
            current?.artworkKey ?: cached.artwork_key, current?.albumRawId ?: cached.album_raw_id,
            current?.service, current?.isrc, current?.artistRawId ?: cached.artist_raw_id,
            cached.track_gain_db, cached.track_peak))
    }

    private fun withKnownDuration(track: AndroidTrack): AndroidTrack =
        if (track.durationMilliseconds != null) track else track.copy(durationMilliseconds =
            metadata[ProviderItemId(track.providerInstanceId, track.rawId)]?.durationMilliseconds)

    private fun mediaItem(plan: PlaybackPlan): MediaItem {
        val track = plan.androidItemId?.let { metadata[it] }
        val art = artworkBytes?.takeIf { it.first == track?.artworkKey }?.second
        val details = MediaMetadata.Builder()
            .setTitle(track?.title?.ifBlank { null })
            .setArtist(track?.artist)
            .setAlbumTitle(track?.album)
            .setIsPlayable(true).setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        track?.durationMilliseconds?.let { details.setDurationMs(it) }
        art?.let { details.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
        return MediaItem.Builder().setMediaId(checkNotNull(plan.androidAttemptId).value).setUri("dulcet://resource")
            .setMediaMetadata(details.build()).build()
    }

    /**
     * Cover art reaches the media session as validated bytes after preparation begins, so a slow
     * cover never delays sound. Only the attempt that asked for it may be updated.
     */
    private fun loadArtwork(plan: PlaybackPlan) {
        artworkJob?.cancel()
        val key = plan.androidItemId?.let { metadata[it] }?.artworkKey ?: return
        if (artworkBytes?.first == key) return
        val repository = artwork ?: return
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        val cachedOnly = !contactOpen()
        artworkJob = scope.launch {
            // Saved and not connected (§13.1): only what this device has kept.
            val bytes = try { repository.load(key, SESSION_ARTWORK_PIXELS, cachedOnly = cachedOnly) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null } ?: return@launch
            if (closed || activePlan?.androidAttemptId != plan.androidAttemptId ||
                (!cachedOnly && !authorizesRemoteReply(authorization))) return@launch
            artworkBytes = key to bytes
            replaceCurrentMediaItem(plan)
        }
    }

    /**
     * Up Next rows restored from a previous run have identities but no titles. Titles supplied by
     * [rememberTracks] cost nothing; the rest are read for a window around the current entry, once
     * per queue position rather than per publication, and each song at most once per process.
     */
    private fun fillQueueMetadata() {
        if (metadataFill?.isActive == true || closed) return
        val snapshot = queue.snapshot()
        val from = ((snapshot.currentIndex ?: 0) - 2).coerceAtLeast(0)
        val missing = snapshot.entries.drop(from).take(METADATA_FILL_LIMIT).map { it.itemId }
            .filter { it.providerInstanceId == account.providerInstanceId && it !in metadata && it !in metadataLoads }
            .distinct()
        if (missing.isEmpty()) return
        metadataLoads += missing
        metadataFill = scope.launch {
            for (id in missing) {
                // A downloaded song is named from what its download kept: no request, and offline
                // the song's own read would fail and leave the row untitled.
                val kept = localTrack(id.rawId)
                if (kept != null) { remember(kept); publish(); continue }
                // Saved and not connected (§13.1): read once the person connects, not now.
                if (queueLoading() || !contactOpen()) { metadataLoads -= id; continue }
                try { loadSong(id.rawId) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { continue }
                publish()
            }
        }
    }

    /** Late remote replies do not reopen a connection rejected while they were in flight. */
    private fun holdRemoteStartIfContactClosed(directive: PlaybackQueueStartDirective): Boolean {
        if (contactOpen()) return false
        heldStart = directive
        if (wantsPlay) { wantsPlay = false; needsReconnect = true }
        publish()
        return true
    }

    private fun start(
        directive: PlaybackQueueStartDirective,
        knownSong: Song? = null,
        authorization: Long? = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId),
    ) {
        if (opening == null && queueLoading()) {
            deferredStart = directive
            return
        }
        if (autoplayWait != null) {
            cancelAutoplayWait()
            waitingGuard.releaseWakeLock()
        }
        if (!directive.shouldAutoPlay) wantsPlay = false
        // The last line of defence: nothing is requested for another account's song.
        if (directive.itemId.providerInstanceId != account.providerInstanceId) {
            failure = DomainError.Auth.Forbidden; publish(); return
        }
        // A new attempt is under way, so the failure line belongs to one that is over: the
        // entry's preparing state replaces it (spec §12.12 rule 5). It is never left on screen
        // for a track that is not playing.
        failure = null
        heldStart = null
        currentStartDirective = directive
        val session = directive.playbackSessionId
        if (qualitySwapFloorMs?.first != session) qualitySwapFloorMs = null
        seekBufferingAttempt = null; seekCompletedAtSeconds = 0.0
        val promotedAhead = lighterAhead?.takeIf {
            it.sessionId == session && it.plan != null && it.resource?.isReadyForSwap == true
        }
        if (promotedAhead == null) dropLighterAhead()
        if (promotedAhead != null) {
            lighterAhead = null
            val basePlan = promotedAhead.plan!!
            val aheadResource = promotedAhead.resource!!
            aheadResource.markPromoted()
            promotedAhead.read.attemptId = directive.attemptId
            // Stay uncommitted until Ready so prepare()'s initial Buffering cannot trigger another swap;
            // committedQuality below still blocks the opening-correction path.
            promotedAhead.read.committed = false
            currentRead = promotedAhead.read
            committedQuality = session to promotedAhead.read.quality
            promotedAhead.read.meter?.let { measuredResources[directive.attemptId] = it }
            val plan = RemotePlaybackWirePlan(
                playbackSessionId = session,
                attemptId = directive.attemptId,
                itemId = basePlan.itemId,
                path = basePlan.path,
                deliveryProtocol = basePlan.deliveryProtocol,
                expectedContainer = basePlan.expectedContainer,
                transcode = basePlan.transcode,
                contentLength = basePlan.contentLength,
                endpoint = basePlan.endpoint,
                parameters = basePlan.parameters,
                resolutionRequest = basePlan.resolutionRequest.copy(attemptId = directive.attemptId),
            )
            lighterResources.put(directive.attemptId, aheadResource)?.close()
            activePlan = plan
            currentStartDirective = null
            pendingResume = directive.resumePosition?.inWholeMilliseconds
            recordAttemptGain(plan.attemptId, sessionSoundCheckGain(session, directive.itemId))
            command(PlaybackCommand.Prepare(id(), plan.attemptId, plan))
            applyPlayIntent()
            loadArtwork(plan)
            return
        }
        discoverMp3Ranges()
        val generation = requestGeneration
        // No player holds a lock between tracks; Media3 releases its own in ENDED and IDLE.
        if (wantsPlay) protectStart()
        val cpuHold = if (wantsPlay && !waitingGuard.holdsWakeLock) startWakeLock.hold() else null
        startJob?.cancel()
        startJob = scope.launch {
            suspend fun authorized(): Boolean {
                if (authorizesRemoteReply(authorization)) {
                    // An authorized start ends the explanation, even if a new selection already
                    // superseded the held token before its contact waiter could return.
                    needsReconnect = false
                    // Contact may have reopened during asynchronous local-file acquisition.
                    if (heldQueueAuthorization != null && heldQueueAuthorization == authorization) {
                        heldQueueAuthorization = null
                        remoteRetryAttempt = directive.attemptId
                    }
                    return true
                }
                val contact = serverContact
                if (contact != null && contact.isChosen() && authorization != null &&
                    authorization == AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)) {
                    needsReconnect = true
                    android.util.Log.d("DulcetPlayQueue", "held contact-closed generation=$generation")
                    publish()
                    // Observe the foreground reader's existing recovery. No request or timer is
                    // started here. Stop, a newer selection or moving within the queue cancels it;
                    // Pause keeps the selected entry but withdraws its request for sound.
                    val limit = launch { limitContactWait() }
                    try {
                        do {
                            contact.awaitOpen()
                            if (generation != requestGeneration || closed ||
                                queue.snapshot().currentSession?.playbackSessionId != session) return false
                            if (authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)) {
                                wantsPlay = false
                                failure = DomainError.Protocol.ServerIdentityChanged
                                android.util.Log.d("DulcetPlayQueue", "refused held-authorization generation=$generation")
                                publish()
                                return false
                            }
                        } while (!contactOpen())
                    } finally { limit.cancel() }
                    needsReconnect = false
                    heldQueueAuthorization = null
                    // Identity opens before the reader publishes its later availability hint.
                    // The held selection may prepare once against that observed outage, like
                    // Try Again, but never OS-offline. Pause still prepares without sound.
                    remoteRetryAttempt = directive.attemptId
                    android.util.Log.d("DulcetPlayQueue", "resumed contact-open generation=$generation")
                    return true
                }
                holdRemoteStartIfContactClosed(directive)
                return false
            }
            var pendingLease: AndroidLocalPlaybackLease? = null
            val automatic = streamingQuality.currentQuality == StreamingQuality.Automatic
            fun resolveOpeningQuality(container: AudioContainer?): StreamingQuality {
                if (!automatic) return streamingQuality.currentQuality
                val canSeekTranscode = serverMp3Ranges == true ||
                    (heldRouteFailureAttempt != null && serverTranscodeOffset == true)
                if ((directive.resumePosition?.inWholeMilliseconds ?: 0L) > 0L && !canSeekTranscode) {
                    return StreamingQuality.Original
                }
                committedQuality?.takeIf { it.first == session }?.let { return it.second }
                val measured = measuredQuality(directive.itemId, container)
                val retry = automaticRetry?.takeIf { it.first == session }?.second
                return if (retry != null &&
                    PlaybackSpeedEstimator.qualityKbps(retry) < minOf(PlaybackSpeedEstimator.qualityKbps(measured), sourceRates[directive.itemId] ?: Int.MAX_VALUE)
                ) retry else measured
            }
            var requestedQuality = resolveOpeningQuality(knownSong?.container)
            val allowLowerQuality = !networkAvailable || !serverAvailable || !contactOpen()
            suspend fun startLocal(lease: AndroidLocalPlaybackLease): Boolean {
                if (generation != requestGeneration || queue.snapshot().currentSession?.playbackSessionId != session || closed) {
                    lease.close()
                    return false
                }
                if (metadata[directive.itemId]?.title.isNullOrBlank()) {
                    localTrack(directive.itemId.rawId)?.let(::remember)
                    if (generation != requestGeneration || queue.snapshot().currentSession?.playbackSessionId != session || closed) {
                        lease.close()
                        return false
                    }
                }
                if (currentSoundCheck?.first != session) {
                    ensureTrackLoudness(directive.itemId)
                    if (generation != requestGeneration || queue.snapshot().currentSession?.playbackSessionId != session || closed) {
                        lease.close()
                        return false
                    }
                }
                currentRead = null
                command(PlaybackCommand.Stop(id()))
                needsReconnect = false
                heldQueueAuthorization = null
                val plan = AndroidLocalPlaybackPlan(session, directive.attemptId, directive.itemId, lease.plan)
                activePlan = plan; currentStartDirective = null
                localLeases.put(directive.attemptId, lease)?.close()
                if (pendingLease === lease) pendingLease = null
                pendingResume = directive.resumePosition?.inWholeMilliseconds
                recordAttemptGain(plan.attemptId, sessionSoundCheckGain(session, directive.itemId))
                command(PlaybackCommand.Prepare(id(), plan.attemptId, plan))
                applyPlayIntent()
                loadArtwork(plan)
                return true
            }
            suspend fun tryOfflineCacheFallback(error: DomainError): Boolean {
                if (allowLowerQuality || error !is DomainError.Transport || error == DomainError.Transport.Cancelled) return false
                val fallback = localPlans?.let { source ->
                    try { withContext(NonCancellable) { source.acquireLocalPlan(directive.itemId.rawId, requestedQuality, true) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                } ?: return false
                pendingLease = fallback
                return startLocal(fallback)
            }
            try {
                // A downloaded song plays from its file, and nothing is asked of the server first:
                // offline, the song's own read would fail before the file was ever tried.
                pendingLease = localPlans?.let { source ->
                    try { withContext(NonCancellable) { source.acquireLocalPlan(directive.itemId.rawId, requestedQuality, allowLowerQuality) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                }
                coroutineContext.ensureActive()
                val lease = pendingLease
                if (lease != null) {
                    startLocal(lease)
                    return@launch
                }
                if (generation != requestGeneration || queue.snapshot().currentSession?.playbackSessionId != session || closed) return@launch
                if (!authorized()) return@launch
                // Availability is deliberately cheap; a file may disappear between queue
                // selection and validation. Only an authorized explicit retry may probe past an
                // observed outage, and OS loss still refuses the wire even for that retry.
                if (!networkAvailable ||
                    (!serverAvailable && (localPlans != null || boundaryRecoveryAttempt == directive.attemptId) &&
                        remoteRetryAttempt != directive.attemptId)) {
                    failBeforeStart(directive, DomainError.Transport.Unreachable, generation)
                    return@launch
                }
                val song = knownSong ?: loadSong(directive.itemId.rawId)
                if (generation != requestGeneration || queue.snapshot().currentSession?.playbackSessionId != session || closed) return@launch
                if (!authorized()) return@launch
                if (automatic && heldRouteFailureAttempt != null && (directive.resumePosition?.inWholeMilliseconds ?: 0L) > 0L &&
                    serverMp3Ranges != true && serverTranscodeOffset == null && boundaries?.resolve == null) {
                    wire.readOpenSubsonicExtensionsOrNull()?.let { extensions ->
                        if (!closed && authorizesRemoteReply(authorization)) {
                            serverMp3Ranges = 1 in extensions["dulcetMp3Ranges"].orEmpty()
                            serverTranscodeOffset = 1 in extensions["transcodeOffset"].orEmpty()
                        }
                    }
                    if (generation != requestGeneration || queue.snapshot().currentSession?.playbackSessionId != session || closed) return@launch
                }
                val resolvedQuality = resolveOpeningQuality(song.container)
                if (resolvedQuality != requestedQuality) {
                    requestedQuality = resolvedQuality
                    pendingLease = localPlans?.let { source ->
                        try { withContext(NonCancellable) { source.acquireLocalPlan(directive.itemId.rawId, requestedQuality, allowLowerQuality) } }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                    }
                    coroutineContext.ensureActive()
                    pendingLease?.let { qualifiedLease ->
                        startLocal(qualifiedLease)
                        return@launch
                    }
                }
                // A format with no direct-play container goes through the profile's transcoding
                // target on the legacy path (`stream?format=`). That path reads the source container
                // only when no format is requested, so the target stands in for an unnamed source.
                val transcode = ANDROID_PROFILE.transcodingProfiles.first().container
                val legacyPref = when {
                    automatic && requestedQuality != StreamingQuality.Original ->
                        LegacyPlaybackPreference(AudioContainer.Mp3, requestedQuality.maxBitRateKbps)
                    song.container == null -> LegacyPlaybackPreference(transcode, null)
                    else -> LegacyPlaybackPreference(null, null)
                }
                val request = PlaybackResolveRequest(session, directive.attemptId, directive.itemId,
                    song.container ?: transcode, false, ANDROID_PROFILE, legacyPref)
                    .withStreamingQuality(requestedQuality)
                val result = boundaries?.resolve?.let { resolve ->
                    try { resolve(request) }
                    catch (first: Throwable) {
                        if (!first.isNetworkChanged()) throw first
                        try { resolve(request) }
                        catch (second: Throwable) {
                            if (second.isNetworkChanged()) PlaybackResolutionResult.Failed(DomainError.Transport.Unreachable)
                            else throw second
                        }
                    }
                } ?: if (heldRouteFailureAttempt != null && directive.resumePosition?.isPositive() == true)
                    wire.resolveForRouteRecovery(request, directive.resumePosition)
                else wire.resolve(request)
                if (generation != requestGeneration || queue.snapshot().currentSession?.playbackSessionId != session || closed) return@launch
                if (!authorized()) return@launch
                when (result) {
                    is PlaybackResolutionResult.Failed -> if (!tryOfflineCacheFallback(result.error)) failBeforeStart(directive, result.error, generation)
                    is PlaybackResolutionResult.Resolved -> {
                        if (currentSoundCheck?.first != session) {
                            ensureTrackLoudness(directive.itemId)
                            if (generation != requestGeneration || queue.snapshot().currentSession?.playbackSessionId != session || closed) return@launch
                        }
                        command(PlaybackCommand.Stop(id()))
                        currentRead = if (automatic) QualityRead(
                            attemptId = directive.attemptId,
                            sessionId = session,
                            itemId = directive.itemId,
                            container = song.container,
                            durationMs = song.duration?.inWholeMilliseconds ?: metadata[directive.itemId]?.durationMilliseconds,
                            quality = requestedQuality,
                            fromTheTop = (directive.resumePosition?.inWholeMilliseconds ?: 0L) <= 0L,
                        ) else null
                        activePlan = result.plan; currentStartDirective = null
                        pendingResume = if (result.plan.resolutionRequest.legacyTimeOffset != null) null
                            else directive.resumePosition?.inWholeMilliseconds
                        android.util.Log.d("DulcetPlayQueue", "prepared remote generation=$generation")
                        recordAttemptGain(result.plan.attemptId, sessionSoundCheckGain(session, directive.itemId))
                        command(PlaybackCommand.Prepare(id(), result.plan.attemptId, result.plan))
                        applyPlayIntent()
                        loadArtwork(result.plan)
                    }
                }
            } catch (cancelled: CancellationException) {
                if (generation == requestGeneration && !closed) {
                    if (coroutineContext.isActive && !contactOpen() && serverContact?.isChosen() == true &&
                        authorization != null && authorization == AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)) {
                        if (authorized()) start(directive, authorization = authorization)
                        return@launch
                    }
                    holdRemoteStartIfContactClosed(directive)
                }
                throw cancelled
            }
            catch (error: AndroidPlaybackIOException) {
                if (!tryOfflineCacheFallback(error.error)) failBeforeStart(directive, error.error, generation)
            }
            catch (_: Exception) {
                if (!tryOfflineCacheFallback(DomainError.Transport.Unreachable)) failBeforeStart(directive, DomainError.Transport.Unreachable, generation)
            }
            finally { pendingLease?.close() }
        }.also { job -> cpuHold?.let { hold -> job.invokeOnCompletion { startWakeLock.release(hold) } } }
    }

    /**
     * A start that failed before the engine had it: the song could not be read or resolved. It is
     * the entry's failure as much as an engine's would be, so the core hears it the same way and
     * may skip past it (spec §12.12); otherwise it is presented. The recursion through [start] is
     * bounded by the core's chain guard and its one pass.
     */
    private fun failBeforeStart(directive: PlaybackQueueStartDirective, error: DomainError, generation: Long = requestGeneration) {
        if (generation == requestGeneration && !closed &&
            queue.snapshot().currentSession?.currentAttempt?.attemptId == directive.attemptId) {
            currentStartDirective = null
            if (error == DomainError.Transport.Unreachable) serverAvailable = false
            val recoveringRoute = canRecoverRoute(directive.attemptId, error)
            failure = if (recoveringRoute && wantsPlay) null else error
            val unavailableOffset = heldRouteFailureAttempt != null && error is DomainError.CapabilityUnsupported
            val transition = queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(directive.attemptId, error),
                awaitingRouteRecovery = recoveringRoute || unavailableOffset)
            if (unavailableOffset) heldRouteFailureAttempt = directive.attemptId
            capture(transition.effects)
            noteSkippedAfterFailure(transition)
            // Stopped on the entry, as for an engine's connection failure: Play retries it.
            if (transition.startDirective == null && !recoveringRoute) {
                wantsPlay = false
            }
            if (recoveringRoute) {
                heldRouteFailureAttempt = directive.attemptId
                routeRecoveryPositionMs = confirmedMediaPositionMilliseconds
                    ?: directive.resumePosition?.inWholeMilliseconds ?: routeRecoveryPositionMs
                scheduleRouteRecovery(directive.attemptId, error, fromStartJob = true)
            }
            publish()
            transition.startDirective?.let { start(it) }
        }
    }

    private fun canRecoverRoute(attempt: AttemptId, error: DomainError, afterProgress: Boolean = false): Boolean {
        if (closed || !ownsActiveQueue() || !error.isRouteTransportFailure() || !contactOpen()) return false
        if (queue.snapshot().currentSession?.currentAttempt?.attemptId != attempt) return false
        val enrolled = ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)
        val isTls = error is DomainError.Security.TlsUntrusted
        if (isTls && !enrolled) return false
        val continuing = boundaryRecoveryAttempt == attempt
        if (!enrolled && !afterProgress && !continuing && routeRecoveryStartedAt == null) return false
        val budget = if (isTls) AndroidPlaybackOutagePolicy.TLS_MAX_MS else AndroidPlaybackOutagePolicy.OUTAGE_MAX_MS
        val elapsed = routeRecoveryStartedAt?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) } ?: 0L
        return elapsed < budget
    }

    /** Confirmed decoder observations, separate from the player's live display position. */
    internal val confirmedMediaPositionMilliseconds: Long?
        get() = queue.snapshot().currentSession?.currentAttempt?.position?.inWholeMilliseconds

    private fun resetRouteRecovery() {
        deferredStart = null
        routeRecoveryJob?.cancel(); routeRecoveryJob = null
        routeRecoveryStartedAt = null; routeRecoveryAttemptCount = 0
        routeRecoveryError = DomainError.Transport.Unreachable
        routeRecoveryPositionMs = 0L
        pendingRecoveryWake = false
        heldRouteFailureAttempt = null; currentStartDirective = null
        waitingGuard.releaseWakeLock()
    }

    private fun wakeRouteRecoveryNow(topologyChanged: Boolean = false, cutHangingStart: Boolean = topologyChanged) {
        val attempt = heldRouteFailureAttempt ?: currentStartDirective?.attemptId ?: return
        if (closed || !ownsActiveQueue() || !contactOpen() || !wantsPlay || !networkAvailable ||
            waitingGuard.isInterrupted || queueLoading()) return
        if (queue.snapshot().currentSession?.currentAttempt?.attemptId != attempt) return
        if (startJob?.isActive == true) {
            val dir = currentStartDirective?.takeIf { cutHangingStart && activePlan == null && it.attemptId == attempt }
            if (dir != null) {
                pendingRecoveryWake = false; requestGeneration++; start(dir)
            } else pendingRecoveryWake = true
            return
        }
        if (routeRecoveryJob?.isActive != true) return
        routeRecoveryJob?.cancel(); routeRecoveryJob = null; pendingRecoveryWake = false
        scheduleRouteRecovery(attempt, routeRecoveryError, immediate = true, countEpisode = false)
    }

    private fun scheduleRouteRecovery(
        attempt: AttemptId,
        error: DomainError,
        immediate: Boolean = false,
        countEpisode: Boolean = true,
        fromStartJob: Boolean = false,
    ) {
        // Paused intent does not acquire background audio execution or cause idle network probes.
        if (!wantsPlay || waitingGuard.isInterrupted || routeRecoveryJob?.isActive == true ||
            (!fromStartJob && startJob?.isActive == true)) return
        val now = SystemClock.elapsedRealtime()
        val startingEpisode = routeRecoveryStartedAt == null
        var restartCount = 1
        if (countEpisode && startingEpisode) {
            queue.snapshot().currentSession?.queueEntryId?.let { entryId ->
                restartCount = routeRecoveryRestarts?.takeIf {
                    it.first == entryId && routeRecoveryPositionMs - it.third <= 30_000L
                }?.let { it.second + 1 } ?: 1
                if (restartCount > ROUTE_RECOVERY_RESTART_LIMIT) {
                    wantsPlay = false; failure = error; publish(); return
                }
                routeRecoveryRestarts = Triple(entryId, restartCount, routeRecoveryPositionMs)
            }
        }
        val wokeDuringProbe = pendingRecoveryWake.also { pendingRecoveryWake = false }
        val fast = (wokeDuringProbe && networkAvailable) || (immediate && (!countEpisode || restartCount <= 1))
        val began = routeRecoveryStartedAt ?: now.also { routeRecoveryStartedAt = it }
        routeRecoveryError = error
        val isTls = error is DomainError.Security.TlsUntrusted
        val elapsed = (now - began).coerceAtLeast(0L)
        val effectiveAttempt = if (immediate && restartCount > 1) maxOf(routeRecoveryAttemptCount, restartCount - 2)
            else routeRecoveryAttemptCount
        val delayMs = AndroidPlaybackOutagePolicy.nextRouteRecoveryDelayMs(
            effectiveAttempt, elapsed, isTls = isTls, immediate = fast)
        if (delayMs == null) {
            wantsPlay = false; failure = error
            routeRecoveryStartedAt = null; routeRecoveryAttemptCount = 0
            publish()
            return
        }
        val budget = if (isTls) AndroidPlaybackOutagePolicy.TLS_MAX_MS else AndroidPlaybackOutagePolicy.OUTAGE_MAX_MS
        waitingGuard.acquire((budget - elapsed).coerceAtLeast(1_000L))
        if (!wantsPlay) return
        if (!fast) routeRecoveryAttemptCount++
        routeRecoveryJob = scope.launch {
            if (delayMs > 0L) delay(delayMs) else if (fromStartJob) yield()
            routeRecoveryJob = null
            if (closed || queueLoading() || !ownsActiveQueue() || !wantsPlay || waitingGuard.isInterrupted ||
                queue.snapshot().currentSession?.currentAttempt?.attemptId != attempt) return@launch
            if (!networkAvailable) { scheduleRouteRecovery(attempt, error, countEpisode = false); return@launch }
            val retry = queue.retryCurrentForRouteRecovery(wantsPlay)
            remoteRetryAttempt = retry.startDirective?.attemptId
            if (retry.startDirective == null) {
                wantsPlay = false; publish(); return@launch
            }
            transition(retry, preserveRouteRecovery = true)
        }
    }

    /**
     * The core moved past a track whose failure was its own (spec §12.12 rule 5): say which, once.
     * The failure line goes here, not only when [start] begins the next entry: the notice is
     * published before that start, and a surface draws every publication it is handed.
     */
    private fun noteSkippedAfterFailure(transition: PlaybackQueueTransition) {
        val skipped = transition.skippedAfterFailure ?: return
        val entry = transition.snapshot.entries.firstOrNull { it.queueEntryId == skipped }
        val title = entry?.let { metadata[it.itemId]?.title }?.takeIf { it.isNotBlank() }
        failure = null
        skipNotice = AndroidSkipNotice(++skipNoticeSequence, title, SystemClock.elapsedRealtime())
    }

    private fun capture(effects: List<PlaybackCoreEffect>) {
        for (effect in effects) when (effect) {
            is PlaybackCoreEffect.RecordPlaybackEvent -> {
                if (effect.event is RecordedPlaybackEvent.SubmittedPlay) outbox.persistSynchronously(effect.event)
                if (boundaries?.enqueueDelivery != null) boundaries.enqueueDelivery.invoke(effect.event)
                else check(deliveries.trySend(DeliveryWork.Event(effect.event)).isSuccess)
            }
            is PlaybackCoreEffect.PersistResumePosition -> resumes.save(effect.itemId, effect.position)
            is PlaybackCoreEffect.ClearResumePosition -> resumes.clear(effect.itemId)
            is PlaybackCoreEffect.AccumulatorDiagnostic -> Unit
        }
    }

    /** One drain; a play left unsent is retried on the worker's backoff while the service lives (§15.3). */
    private suspend fun drain() = retryDelivery.drainNow()

    private fun command(command: PlaybackCommand) {
        checkMain()
        if (command is PlaybackCommand.Stop || command is PlaybackCommand.Release) {
            activeDataSourceFactory?.abortAll(); activeDataSourceFactory = null
            preloadDataSourceFactory?.abortAll(); preloadDataSourceFactory = null
            preloadJob?.cancel(); preloadJob = null
            preloadPumpJob?.cancel(); preloadPumpJob = null
            activePumpJob?.cancel(); activePumpJob = null
            prefetchResources.values.forEach { it.close() }; prefetchResources.clear()
            lighterResources.values.forEach { it.close() }; lighterResources.clear()
            measuredResources.values.forEach { it.close() }; measuredResources.clear()
            preloadAttempt?.let { queue.discardPreload(it) }
            preloadAttempt = null; preloadPlan = null; preloadRead = null; preloadModeIsOverlap = false; preloadConsumed = null; preloadedSoundCheck = null
            activePlan = null; pendingResume = null
        }
        val outcome = engine.executeOnPlayerThread(command)
        if (command !is PlaybackCommand.Release) sessionBridge?.refresh()
        if (outcome is PlaybackCommandOutcome.CommandRejected) {
            val reason = outcome.reason
            // A refused transport verb (seek while not seekable, pause with nothing prepared, a
            // lock-screen button pressed between songs) is not a playback failure and must not
            // replace the screen with an error. A failed or unpreparable source is.
            if (reason is PlaybackCommandRejectionReason.Failed) failure = reason.error
            else if (command is PlaybackCommand.Prepare || command is PlaybackCommand.ReplaceCurrent)
                failure = DomainError.Protocol.UnexpectedBinary
            if (command is PlaybackCommand.Play) {
                wantsPlay = false
            }
            if (command is PlaybackCommand.Prepare || command is PlaybackCommand.ReplaceCurrent) {
                activePlan?.androidAttemptId?.let { localLeases.remove(it)?.close() }
                activePlan = null
            }
        }
        publish()
    }

    private fun publish() {
        val snapshot = queue.snapshot()
        val session = snapshot.currentSession
        if (autoplayWait != null && session == null && !queue.awaitingAutoplay) wantsPlay = false
        val retainedAttempts = setOfNotNull(activePlan?.androidAttemptId, preloadAttempt, lighterAhead?.read?.attemptId)
        prefetchResources.keys.filterNot { it in retainedAttempts }.forEach { prefetchResources.remove(it)?.close() }
        lighterResources.keys.filterNot { it in retainedAttempts }.forEach { lighterResources.remove(it)?.close() }
        measuredResources.keys.filterNot { it in retainedAttempts }.forEach { measuredResources.remove(it)?.close() }
        streamResources.keys.filterNot { it in retainedAttempts }.forEach { streamResources.remove(it)?.close() }
        preparedRawIds.keys.retainAll(retainedAttempts)
        localLeases.keys.filterNot { it in retainedAttempts }.forEach { localLeases.remove(it)?.close() }
        localPlans?.setProtectedRawIds(buildSet {
            activePlan?.androidItemId?.rawId?.let(::add)
            preloadAttempt?.let(preparedRawIds::get)?.let(::add)
        })
        val current = session?.let { metadata[it.itemId] } ?: if (autoplayWait != null)
            snapshot.currentIndex?.let { metadata[snapshot.entries[it].itemId] } else null
        val entries = snapshot.entries.map { entry ->
            AndroidQueueEntry(entry.queueEntryId.value, metadata[entry.itemId]
                ?: AndroidTrack(entry.itemId.providerInstanceId, entry.itemId.rawId, ""), entry.isAutoplay)
        }
        val heldRoute = session != null && heldRouteFailureAttempt == session.currentAttempt.attemptId
        val waitingRoute = heldRoute && wantsPlay && (routeRecoveryJob?.isActive == true || waitingGuard.isInterrupted || startJob?.isActive == true)
        val publishedPhase = when {
            waitingRoute || autoplayWait != null -> "Buffering"
            heldRoute && !wantsPlay && failure == null -> "Paused"
            else -> session?.currentAttempt?.phase?.name ?: "Stopped"
        }
        val rawPosition = when {
            session == null -> 0L
            heldRoute -> confirmedMediaPositionMilliseconds ?: routeRecoveryPositionMs
            else -> exo.currentPosition.coerceAtLeast(0) + engine.mediaTimeOffsetMilliseconds
        }
        val swapFloor = qualitySwapFloorMs?.takeIf { it.first == session?.playbackSessionId }?.second
        val publishedPosition = if (swapFloor != null) maxOf(rawPosition, swapFloor) else rawPosition
        // Without a session the player still holds the last song's position; it describes nothing.
        mutableState.value = AndroidPlaybackState(current?.title.orEmpty(),
            publishedPhase,
            publishedPosition,
            if (session == null) null
            else exo.duration.takeIf { it != C.TIME_UNSET && it >= 0 }?.let { it + engine.mediaTimeOffsetMilliseconds } ?: current?.durationMilliseconds,
            session?.queueEntryId?.value, session?.playbackSessionId?.value,
            session?.currentAttempt?.attemptId?.value, if (waitingRoute) null else failure, consumed.get(),
            artist = current?.artist, album = current?.album, artworkKey = current?.artworkKey,
            playWhenReady = wantsPlay && (session != null || autoplayWait != null),
            queue = entries, currentIndex = snapshot.currentIndex,
            repeatMode = when (snapshot.repeatMode) {
                QueueRepeatMode.Off -> AndroidRepeatMode.Off
                QueueRepeatMode.All -> AndroidRepeatMode.All
                QueueRepeatMode.One -> AndroidRepeatMode.One
            },
            shuffle = snapshot.shuffleState == QueueShuffleState.Enabled,
            seekable = session?.currentAttempt?.seekability == PlaybackSeekability.Seekable,
            canGoNext = session != null && queueHasNext(),
            canGoPrevious = session != null && queueHasPrevious(),
            canRestart = session != null && activePlan != null &&
                engine.seekability == PlaybackSeekability.Seekable &&
                exo.currentPosition > RESTART_THRESHOLD_MILLISECONDS,
            skipNotice = skipNotice,
            playingDownload = session != null && activePlan is AndroidLocalPlaybackPlan,
            droppedAdditions = droppedAdditions,
            needsReconnect = needsReconnect,
            autoplayEnabled = snapshot.autoplayEnabled, autoplayActive = snapshot.autoplayActive,
            crossfadeSeconds = crossfadeSeconds, sleepTimer = sleepTimer,
            sleepRemainingMilliseconds = sleepCountdown.remainingMilliseconds(SystemClock.elapsedRealtime()),
            queueConfirmation = queueConfirmation,
            station = snapshot.station?.let { AndroidPlayingStation(AndroidStationKey(it.source.storageValue, it.id), it.title) },
            // AutoPlay's songs were chosen from nothing: the player names their album.
            sourceName = snapshot.currentIndex?.let(snapshot.entries::getOrNull)?.takeUnless { it.isAutoplay }?.sourceDisplayName,
            source = snapshot.currentIndex?.let(snapshot.entries::getOrNull)?.takeUnless { it.isAutoplay }?.let { entry ->
                val kind = when (entry.sourceKind) {
                    QueueSourceKind.Album -> AndroidQueueSource.Album
                    QueueSourceKind.Artist -> AndroidQueueSource.Artist
                    QueueSourceKind.Playlist -> AndroidQueueSource.Playlist
                    else -> null
                }
                kind?.let { entry.sourceRawId?.let { id -> AndroidPlayingSource(kind, id) } }
            })
        val overlapMs = snapshot.crossfadeIntoNext.inWholeMilliseconds
        engine.setCrossfade(overlapMs)
        val wantsOverlap = overlapMs > 0L
        if (preloadAttempt != null && preloadModeIsOverlap != wantsOverlap) {
            preloadTriedBoundary = null
            preloadAttempt?.let(::discardPreload)
        }
        AndroidSongLine.set(this, songNeedsLine())
        settlePreload()
        answerAutoplay()
    }

    private fun nextSongLacksBeginning(): Boolean {
        val next = preloadAttempt?.let(prefetchResources::get) ?: return false
        return preloadPumpJob?.isActive == true && !next.isComplete && next.contiguousBytes < DATA_SAVER_BEGINNING_BYTES
    }

    /** The song opens, has run dry or has little sound in hand; then the line is its own until it has plenty. */
    private fun songNeedsLine(): Boolean {
        if (closed || !wantsPlay || failure != null || needsReconnect || !ownsActiveQueue()) return false
        val session = queue.snapshot().currentSession ?: return false
        // A call silences the song without a word to anybody until it ends.
        if (waitingGuard.isInterrupted) return false
        val plan = activePlan ?: return true
        if (plan is AndroidLocalPlaybackPlan || plan.androidAttemptId?.let { prefetchResources[it]?.isComplete } == true) return nextSongLacksBeginning()
        val real = exo.asRealExoPlayer() ?: return false
        if (real.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) return false
        if (real.duration != C.TIME_UNSET && real.duration > 0 && real.bufferedPosition >= real.duration - 500L) return nextSongLacksBeginning()
        if (progressedAttempt != session.currentAttempt.attemptId || real.playbackState != Player.STATE_READY) return true
        val headroom = (real.bufferedPosition - real.currentPosition).coerceAtLeast(0L)
        if (!real.isLoading && headroom >= PRELOAD_IDLE_HEADROOM_MS) return false
        return headroom < if (AndroidSongLine.isNeededBy(this)) SONG_LINE_FREE_HEADROOM_MS else PRELOAD_MIN_HEADROOM_MS
    }

    private fun notePreloadFailure(plan: RemotePlaybackWirePlan, error: DomainError) =
        notePreloadResolutionFailure(error, plan.isTranscoded())

    private fun notePreloadResolutionFailure(error: DomainError, isTranscoded: Boolean) {
        wire.transcodeBudget.observeFailure(PlaybackWireRequestPurpose.Preload, isTranscoded, error)
        if (error is DomainError.Server.Busy) {
            val delayMs = (error.retryAfter?.inWholeMilliseconds ?: 5_000L).coerceAtLeast(1_000L)
            preloadBlockedUntilMillis = SystemClock.elapsedRealtime() + delayMs
            preloadTriedBoundary = null
            timerHandler.removeCallbacks(settlePreloadRunnable)
            timerHandler.postDelayed(settlePreloadRunnable, delayMs)
        }
    }

    private fun schedulePreloadRetry(rawId: String) {
        val attempts = if (preloadRetryRawId == rawId) (preloadRetryAttempts + 1).coerceAtMost(5) else 1
        preloadRetryRawId = rawId; preloadRetryAttempts = attempts
        val delayMs = minOf(30_000L, 1_000L shl attempts)
        preloadRetryAtMillis = SystemClock.elapsedRealtime() + delayMs; preloadTriedBoundary = null
        timerHandler.removeCallbacks(settlePreloadRunnable); timerHandler.postDelayed(settlePreloadRunnable, delayMs)
    }

    private fun discardPreload(attempt: AttemptId) {
        prefetchResources.remove(attempt)?.close()
        measuredResources.remove(attempt)?.close()
        localLeases.remove(attempt)?.close()
        streamResources.remove(attempt)?.close()
        preparedRawIds.remove(attempt)
        if (preloadAttempt == attempt) {
            preloadDataSourceFactory?.abortAll(); preloadDataSourceFactory = null
            preloadJob?.cancel(); preloadJob = null; preloadPumpJob?.cancel(); preloadPumpJob = null
            preloadAttempt = null; preloadPlan = null; preloadRead = null; preloadModeIsOverlap = false; preloadConsumed = null; preloadedSoundCheck = null
            successorBytes = 0L
        }
        engine.executeOnPlayerThread(PlaybackCommand.DiscardPreloaded(id(), attempt))
        val result = queue.discardPreload(attempt)
        capture(result.effects)
        result.startDirective?.let(::start)
        // Discard emits no current-player event. Withdraw raw-id protection here as well as the
        // resolution lease, otherwise a failed/cancelled preload could remain pinned indefinitely.
        publish()
    }

    /** Computed strictly on the main thread and pushed into the prefetch resource as one byte limit. */
    private fun preloadReadLimitBytes(): Long {
        val plan = activePlan ?: return 0L
        if (!wantsPlay || lighterAhead?.resource != null) return 0L
        val real = exo.asRealExoPlayer()
        val complete = plan is AndroidLocalPlaybackPlan ||
            plan.androidAttemptId?.let { prefetchResources[it]?.isComplete } == true ||
            (real != null && real.duration != C.TIME_UNSET && real.duration > 0 && real.bufferedPosition >= real.duration - 500L)
        if (!complete) {
            val session = queue.snapshot().currentSession ?: return 0L
            if (progressedAttempt != session.currentAttempt.attemptId || exo.playbackState != Player.STATE_READY) return 0L
            if (real != null) {
                val headroom = (real.bufferedPosition - real.currentPosition).coerceAtLeast(0L)
                // DefaultLoadControl's byte cap can fill high-bitrate audio buffers under 15 s; once
                // ExoPlayer stops loading, the line is free even below PRELOAD_MIN_HEADROOM_MS.
                val lineIdle = !real.isLoading && headroom >= PRELOAD_IDLE_HEADROOM_MS
                if (!lineIdle && headroom < PRELOAD_MIN_HEADROOM_MS) return 0L
            }
        }
        return when {
            isAndroidDataSaverActive(playbackContext) -> DATA_SAVER_BEGINNING_BYTES
            complete || (preloadPlan as? RemotePlaybackWirePlan)?.isTranscoded() == true -> MAX_WHOLE_PREFETCH_BYTES
            else -> BEGINNING_PREFETCH_BYTES
        }
    }

    private fun settlePreload() {
        if (closed || !ownsActiveQueue() || activePlan == null) return
        activePlan?.androidAttemptId?.let(prefetchResources::get)?.let { active ->
            val activeLimit = activeReadAheadBytes()
            active.setReadLimit(activeLimit)
            if (activeLimit > 0L && !active.isComplete && activePumpJob?.isActive != true) {
                val prev = activePumpJob
                activePumpJob = scope.launch(Dispatchers.IO) { prev?.join(); active.pump() }
            }
        }
        val limit = preloadReadLimitBytes()
        val activePreload = preloadAttempt ?: run { preparePreload(limit); return }
        val resource = prefetchResources[activePreload] ?: return
        resource.setReadLimit(limit)
        if (limit > 0L && !resource.isComplete && preloadPumpJob?.isActive != true) {
            val prev = preloadPumpJob
            preloadPumpJob = scope.launch(Dispatchers.IO) { prev?.join(); resource.pump() }
        }
    }

    /** Prepares the next song for either single-player gapless (overlap == 0) or crossfade (overlap > 0). */
    private fun preparePreload(initialLimit: Long) {
        if (closed || queueLoading() || !ownsActiveQueue() || preloadAttempt != null || activePlan == null || engine.isOverlapping ||
            routeRecoveryJob?.isActive == true || heldRouteFailureAttempt != null || lighterAhead?.resource != null) return
        val now = SystemClock.elapsedRealtime()
        if (now < preloadBlockedUntilMillis || now < preloadRetryAtMillis) return
        val snapshot = queue.snapshot()
        val overlapMs = snapshot.crossfadeIntoNext.inWholeMilliseconds
        val wantsOverlap = overlapMs > 0L
        if (if (wantsOverlap) boundaries?.player != null && boundaries.overlapPlayer == null else !supportsGapless) return
        val session = snapshot.currentSession ?: return
        if (progressedAttempt != session.currentAttempt.attemptId) return
        val currentIdx = snapshot.currentIndex ?: return
        val next = snapshot.entries.getOrNull(currentIdx + 1)
            ?: (if (snapshot.repeatMode == QueueRepeatMode.All) snapshot.entries.firstOrNull() else null) ?: return
        // Near its end, too, a song with little in hand keeps the line: the next one begins once that is all here.
        val realExo = exo.asRealExoPlayer()
        val canBeginRemote = realExo == null || boundaries?.prepareSource != null || initialLimit > 0L
        val boundary = "${session.currentAttempt.attemptId}:${next.queueEntryId}:$overlapMs:${streamingQuality.currentQuality}:$soundCheckEnabled"
        if (!canBeginRemote && (preloadNeedsLineBoundary == boundary || localPlans?.isLocallyPlayable(next.itemId.rawId) != true)) return
        if (preloadTriedBoundary == boundary) return
        val directive = queue.preloadNext(session.playbackSessionId).preloadDirective ?: return
        preloadTriedBoundary = boundary
        preloadAttempt = directive.attemptId; preloadModeIsOverlap = wantsOverlap
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        preloadJob = scope.launch {
            var pendingLease: AndroidLocalPlaybackLease? = null
            try {
                val automatic = streamingQuality.currentQuality == StreamingQuality.Automatic
                val existingChoice = successorChoice?.takeIf {
                    automatic && it.sessionId == session.playbackSessionId && it.itemId == directive.itemId
                }
                var requestedQuality = when {
                    !automatic -> streamingQuality.currentQuality
                    existingChoice != null -> existingChoice.quality
                    else -> measuredQuality(directive.itemId, null)
                }
                val allowLowerQuality = !networkAvailable || !serverAvailable || !contactOpen()
                pendingLease = withContext(NonCancellable) { localPlans?.acquireLocalPlan(directive.itemId.rawId, requestedQuality, allowLowerQuality) }
                coroutineContext.ensureActive()
                var local = pendingLease?.plan
                var nextRead: QualityRead? = null
                val plan = if (local != null) AndroidLocalPlaybackPlan(directive.playbackSessionId,
                    directive.attemptId, directive.itemId, local)
                else {
                    if (queueLoading() || !networkAvailable || !serverAvailable || !authorizesRemoteReply(authorization)) {
                        discardPreload(directive.attemptId); return@launch
                    }
                    val song = loadSong(directive.itemId.rawId)
                    if (closed || preloadAttempt != directive.attemptId) return@launch
                    if (!authorizesRemoteReply(authorization)) { discardPreload(directive.attemptId); return@launch }
                    val resolvedQuality = when {
                        !automatic -> streamingQuality.currentQuality
                        existingChoice != null -> existingChoice.quality
                        else -> measuredQuality(directive.itemId, song.container)
                    }
                    if (automatic && existingChoice == null) {
                        val now = speedEstimator.now()
                        successorChoice = SuccessorChoice(session.playbackSessionId, directive.itemId,
                            resolvedQuality, replaced = false, chosenAtSeconds = now)
                        successorBytes = 0L
                        choiceStartSeconds = now
                    } else if (automatic) {
                        successorBytes = 0L
                        choiceStartSeconds = speedEstimator.now()
                    }
                    if (resolvedQuality != requestedQuality) {
                        requestedQuality = resolvedQuality
                        pendingLease = withContext(NonCancellable) { localPlans?.acquireLocalPlan(directive.itemId.rawId, requestedQuality, allowLowerQuality) }
                        coroutineContext.ensureActive()
                        local = pendingLease?.plan
                    }
                    if (local != null) {
                        AndroidLocalPlaybackPlan(directive.playbackSessionId, directive.attemptId, directive.itemId, local)
                    } else {
                        // What is kept is gone or too light: it waits for a free line like any other next song.
                        if (!canBeginRemote) {
                            preloadNeedsLineBoundary = boundary; preloadTriedBoundary = null
                            discardPreload(directive.attemptId); return@launch
                        }
                        val target = ANDROID_PROFILE.transcodingProfiles.first().container
                        val legacyPref = when {
                            automatic && requestedQuality != StreamingQuality.Original ->
                                LegacyPlaybackPreference(AudioContainer.Mp3, requestedQuality.maxBitRateKbps)
                            song.container == null -> LegacyPlaybackPreference(target, null)
                            else -> LegacyPlaybackPreference(null, null)
                        }
                        val request = PlaybackResolveRequest(directive.playbackSessionId, directive.attemptId,
                            directive.itemId, song.container ?: target, false, ANDROID_PROFILE, legacyPref)
                            .withStreamingQuality(requestedQuality)
                        val result = boundaries?.resolve?.invoke(request) ?: wire.resolve(request)
                        if (closed || preloadAttempt != directive.attemptId) return@launch
                        if (!authorizesRemoteReply(authorization)) { discardPreload(directive.attemptId); return@launch }
                        when (result) {
                            is PlaybackResolutionResult.Resolved -> {
                                if (automatic) {
                                    nextRead = QualityRead(
                                        attemptId = directive.attemptId,
                                        sessionId = directive.playbackSessionId,
                                        itemId = directive.itemId,
                                        container = song.container,
                                        durationMs = song.duration?.inWholeMilliseconds ?: metadata[directive.itemId]?.durationMilliseconds,
                                        quality = requestedQuality,
                                        fromTheTop = true,
                                    )
                                }
                                result.plan
                            }
                            is PlaybackResolutionResult.Failed -> {
                                notePreloadResolutionFailure(result.error, song.container == null || requestedQuality.maxBitRateKbps != null)
                                if (result.error is DomainError.Transport) schedulePreloadRetry(directive.itemId.rawId)
                                discardPreload(directive.attemptId); return@launch
                            }
                        }
                    }
                }
                if (closed || preloadAttempt != directive.attemptId) return@launch
                if (plan is RemotePlaybackWirePlan && !authorizesRemoteReply(authorization)) { discardPreload(directive.attemptId); return@launch }
                if (plan is RemotePlaybackWirePlan && !wire.transcodeBudget.maySchedule(
                    PlaybackWireRequestPurpose.Preload, plan.isTranscoded(),
                    ActiveTranscodeCounts(currentPlayback = if ((activePlan as? RemotePlaybackWirePlan)?.isTranscoded() == true) 1 else 0))) {
                    discardPreload(directive.attemptId); return@launch
                }
                if (plan is AndroidLocalPlaybackPlan && realExo != null && boundaries?.prepareLocalSource == null) {
                    val validLocal = withContext(Dispatchers.IO) { verifyLocalPlaybackPrefix(plan) }
                    if (closed || preloadAttempt != directive.attemptId) return@launch
                    if (!validLocal) { discardPreload(directive.attemptId); return@launch }
                }
                preloadRead = nextRead
                if (plan is RemotePlaybackWirePlan && realExo != null && boundaries?.prepareSource == null) {
                    val freeSpace = withContext(Dispatchers.IO) { prefetchDir.mkdirs(); prefetchDir.usableSpace }
                    if (closed || preloadAttempt != directive.attemptId) return@launch
                    if (freeSpace < AndroidDownloadController.DISK_FREE_FLOOR_BYTES) { discardPreload(directive.attemptId); return@launch }
                    val base = nextRead?.let { attachMeasuredResource(it, plan, enableOpeningTimeout = false) } ?: httpPlaybackResource(plan)
                    val caching = AndroidCachingPlaybackResource(base, plan, streamCache(plan.itemId))
                        .also { streamResources.put(plan.attemptId, it)?.close() }
                    val prefetch = AndroidPrefetchPlaybackResource(caching, plan.acceptedContainers(), plan.isTranscoded(), prefetchDir, { error ->
                        timerHandler.post {
                            if (!closed && preloadAttempt == directive.attemptId) {
                                notePreloadFailure(plan, error)
                                if (error is DomainError.Transport) schedulePreloadRetry(directive.itemId.rawId)
                                discardPreload(directive.attemptId)
                            }
                        }
                    }, { busy -> timerHandler.post { if (!closed) notePreloadFailure(plan, busy) } })
                        .also { prefetchResources.put(plan.attemptId, it)?.close() }
                    val openingError = withContext(Dispatchers.IO) { prefetch.prefetchOpening() }
                    if (closed || preloadAttempt != directive.attemptId) return@launch
                    if (openingError != null) {
                        notePreloadFailure(plan, openingError)
                        if (openingError is DomainError.Transport) schedulePreloadRetry(directive.itemId.rawId)
                        discardPreload(directive.attemptId); return@launch
                    }
                }
                ensureTrackLoudness(directive.itemId)
                if (closed || preloadAttempt != directive.attemptId) return@launch
                preloadPlan = plan; preloadRetryAttempts = 0; preloadRetryRawId = null; preloadRetryAtMillis = 0L
                val preloadGain = SoundCheck.gain(soundCheckEnabled, metadata[directive.itemId]?.trackGainDb, metadata[directive.itemId]?.trackPeak)
                preloadedSoundCheck = directive.playbackSessionId to preloadGain
                recordAttemptGain(directive.attemptId, preloadGain)
                pendingLease?.let { localLeases.put(directive.attemptId, it)?.close(); pendingLease = null }
                val outcome = engine.executeOnPlayerThread(PlaybackCommand.PreloadNext(id(), directive.attemptId, plan))
                if (outcome is PlaybackCommandOutcome.CommandRejected) discardPreload(directive.attemptId) else settlePreload()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (!closed && preloadAttempt == directive.attemptId) {
                    schedulePreloadRetry(directive.itemId.rawId); discardPreload(directive.attemptId)
                }
            } finally { pendingLease?.close() }
        }
    }

    /** Refresh future requests without replacing the current item, prepared item or their resources. */
    public fun refreshAccount(expected: PlaybackEndpointAccount): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (closed || !MediaBindingIdentity.isValidAccount(expected) || !AndroidMediaBindingIdentity.sameAccount(store, account, expected)) return false
        if (account == expected) {
            sender.invalidateCapabilities()
            autoplayAuthenticationRefused = false
            answerAutoplay()
            return true
        }
        val oldWire = wire
        val oldRequests = requests
        val oldScrobbles = scrobbleRequests
        retiredNetworkClients += oldWire::close
        retiredNetworkClients += oldRequests::close
        retiredNetworkClients += oldScrobbles::close
        autoplayTransport?.let { old -> retiredNetworkClients += old::close }
        autoplayTransport = null
        val retiredAutoplay = autoplayJob
        autoplayJob = null
        autoplayKey?.let(queue::releaseAutoplayRequest); autoplayKey = null
        retiredAutoplay?.cancel()
        autoplayAuthenticationRefused = false
        account = expected
        wire = PlaybackWireClient(expected, retryWireTransport(
            boundaries?.wireTransport?.invoke(expected)
                ?: KtorPlaybackEndpointTransport(expected, null, null, systemHostResolver())),
            transcodeBudget = oldWire.transcodeBudget)
        requests = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(
            expected.normalizedBaseUrl, expected.username, expected.password, expected.allowLocalHttp), "playback.resource")
        scrobbleRequests = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(
            expected.normalizedBaseUrl, expected.username, expected.password, expected.allowLocalHttp), "playback.scrobble")
        sender.invalidateCapabilities()
        serverMp3Ranges = null; serverTranscodeOffset = null; mp3RangesJob?.cancel(); mp3RangesJob = null
        discoverMp3Ranges()
        if (boundaries == null) artwork = AndroidArtworkRepository(playbackContext, expected)
        answerAutoplay()
        return true
    }

    override fun close() {
        if (closed) return
        checkMain()
        command(PlaybackCommand.Release(id()))
        closed = true
        instances -= this
        AndroidSongLine.set(this, false)
        localPlans?.setProtectedRawIds(emptySet())
        // The notice names a track of this account's queue, which goes with the controller: a
        // surface still holding this state must not show it for whatever comes next.
        skipNotice = null
        droppedAdditions = null
        queueConfirmation = null
        mutableState.value = mutableState.value.copy(skipNotice = null, droppedAdditions = null, queueConfirmation = null)
        resolution?.cancel(); startJob?.cancel(); routeRecoveryJob?.cancel(); waitingGuard.release()
        mp3RangesJob?.cancel(); dropLighterAhead()
        retryDelivery.cancel(); artworkJob?.cancel(); metadataFill?.cancel()
        timerHandler.removeCallbacks(timerTick)
        timerHandler.removeCallbacks(autoplayRetry)
        timerHandler.removeCallbacks(settlePreloadRunnable)
        streamResources.values.forEach { it.close() }; streamResources.clear()
        lighterResources.values.forEach { it.close() }; lighterResources.clear()
        measuredResources.values.forEach { it.close() }; measuredResources.clear()
        attemptGains.clear(); recentAttemptGainKeys.clear(); currentSoundCheck = null; preloadedSoundCheck = null
        autoplayJob?.cancel(); autoplayJob = null
        deliveries.close(); scope.cancel()
        autoplayTransport?.close()
        retiredNetworkClients.forEach { it() }
        retiredNetworkClients.clear()
        sender.close(); scrobbleRequests.close(); requests.close(); wire.close(); store.close()
    }

    public companion object {
        private const val AUTOPLAY_WAIT_MS = 90_000L
        // One player, even when two screens have separate bindings or one is still waiting to bind.
        public var playbackChoice: Long = 0
            private set

        private class PendingChoice(val job: Job, val accountId: String, context: Context?) {
            var player: AndroidPlaybackController? = null
            var output: AndroidPlaybackOutputGuard? = context?.let {
                val previous = pendingChoice?.takeIf { it.accountId == accountId && it.job.isActive }
                previous?.takeOutput()?.apply { onPause = ::pause } ?: AndroidPlaybackOutputGuard(it, ::pause).apply { observe() }
            }
                private set

            private fun pause() {
                if (pendingChoice === this) player?.takeUnless { it.isClosed }?.pause() ?: job.cancel()
            }

            fun takeOutput() = output.also { output = null }

            val additions = mutableListOf<HeldAddition>()

            fun drop() {
                output?.release()
                player?.releaseIdleOutput()
                if (additions.isNotEmpty()) player?.reportDropped(additions.sumOf { it.tracks.size })
                additions.clear()
                player = null
            }
        }
        private var pendingChoice: PendingChoice? = null

        public fun choosePlayback(
            pending: Job? = null, accountId: String = "", context: Context? = null, requestFocus: Boolean = true,
        ): Long {
            val previous = pendingChoice
            pendingChoice = pending?.let { PendingChoice(it, accountId, context) }
            val choice = ++playbackChoice
            previous?.job?.cancel()
            previous?.drop()
            // An outgoing player already has focus. A second request would pause it.
            if (requestFocus) pendingChoice?.let { next ->
                if (instances.none { !it.closed && it.waitingGuard.isActive } && next.output?.requestFocus() == false)
                    next.job.cancel()
            }
            return choice
        }

        public fun finishChoice(job: Job) {
            val choice = pendingChoice?.takeIf { it.job === job } ?: return
            pendingChoice = null
            val player = choice.player
            choice.drop()
            if (player != null && player.installedChoice != playbackChoice) player.resumeQueueWork()
        }

        private val instances = java.util.concurrent.CopyOnWriteArraySet<AndroidPlaybackController>()
        /** Must complete before a download controller can unlink the former binding's files. */
        public fun prepareForMediaBinding(account: PlaybackEndpointAccount) {
            if (!MediaBindingIdentity.isValidAccount(account) || instances.isEmpty()) return
            val prepare = {
                instances.toList().forEach { controller ->
                    if (!controller.refreshAccount(account)) controller.close()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) prepare()
            else runBlocking(Dispatchers.Main.immediate) { prepare() }
        }
        internal fun notifyServerAvailable(serverId: String, available: Boolean) {
            instances.filter { it.account.providerInstanceId == serverId }.forEach { controller ->
                // The library reader reconnects on its own thread, independently of OS reachability.
                // Order its revalidation with delivery just like a network availability report.
                controller.scope.launch {
                    if (controller.closed) return@launch
                    if (available) {
                        controller.sender.invalidateCapabilities()
                        controller.preloadRetryAtMillis = 0L
                        controller.preloadRetryAttempts = 0
                        controller.preloadTriedBoundary = null
                    }
                    val returned = available && !controller.serverAvailable
                    controller.serverAvailable = available
                    controller.queue.deviceSongsChanged()
                    if (available) {
                        controller.discoverMp3Ranges()
                        controller.activeDataSourceFactory?.wakeRetries(topologyChanged = false, abortOpening = true)
                        controller.wakeRouteRecoveryNow(
                            cutHangingStart = returned || controller.heldRouteFailureAttempt != null ||
                                controller.boundaryRecoveryAttempt == controller.currentStartDirective?.attemptId)
                        controller.settlePreload()
                        controller.answerAutoplay()
                        controller.fillQueueMetadata()
                    } else controller.answerAutoplay()
                }
            }
        }
    }

    private fun checkMain() { check(Looper.myLooper() == Looper.getMainLooper()); check(!closed) }

    /**
     * Public verbs run on the main thread and are ignored once closed: a screen or a media key can
     * outlive the service that owned this controller, and must not crash the app by pressing it.
     */
    private fun live(): Boolean { check(Looper.myLooper() == Looper.getMainLooper()); return !closed }
    private fun id() = PlaybackCommandId(UUID.randomUUID().toString())
}

private const val RESTART_THRESHOLD_MILLISECONDS = 3_000L
private const val SESSION_ARTWORK_PIXELS = 512
private const val METADATA_FILL_LIMIT = 25
private const val PRELOAD_MIN_HEADROOM_MS = 15_000L
private const val PRELOAD_IDLE_HEADROOM_MS = 2_000L
private const val SONG_LINE_FREE_HEADROOM_MS = 30_000L
private const val PRELOAD_RECONSIDER_REMAINING_MS = 18_000L
private const val ROUTE_RECOVERY_RESTART_LIMIT = 5
private const val STUCK_BUFFERING_TIMEOUT_MS = (AndroidPlaybackOutagePolicy.OUTAGE_MAX_MS + 5 * 60 * 1_000L).toInt()

private val ANDROID_PROFILE = PlaybackDeviceProfile("Dulcet", "Android", 1_411_200, 320_000,
    listOf(DirectPlayAudioProfile(PLAYABLE_CONTAINERS, listOf("mp3", "aac", "flac", "opus", "vorbis", "pcm"), maxAudioChannels = 2)),
    listOf(TranscodingAudioProfile(AudioContainer.Mp3, "mp3", maxAudioChannels = 2)))

/** External boundaries only. Tests retain the real controller, engine, reducer and SQLDelight stores. */
internal class AndroidPlaybackControllerBoundaries(
    val store: DulcetDatabaseStore,
    val player: Player?,
    val prepareSource: ((RemotePlaybackWirePlan) -> Unit)?,
    val loadSong: suspend (String) -> AuthenticatedEndpointResponse,
    val resolve: (suspend (PlaybackResolveRequest) -> PlaybackResolutionResult)? = null,
    val enqueueDelivery: ((RecordedPlaybackEvent) -> Unit)?,
    val artwork: AndroidArtworkRepository? = null,
    val localPlans: AndroidLocalPlaybackSource? = null,
    val prepareLocalSource: ((AndroidLocalPlaybackPlan) -> Unit)? = null,
    val overlapPlayer: (() -> Player)? = null,
    val autoplayCandidates: (suspend (String, Set<String>, Int) -> List<AndroidTrack>)? = { _, _, _ -> emptyList() },
    /** External HTTP I/O only; resolution, capability negotiation and offset policy remain real. */
    val wireTransport: ((PlaybackEndpointAccount) -> PlaybackEndpointTransport)? = null,
    /** Native fixture receipts only; all public controller constructors leave this absent. */
    val fixtureRequestOrigin: ((RemotePlaybackWirePlan) -> String?)? = null,
)
