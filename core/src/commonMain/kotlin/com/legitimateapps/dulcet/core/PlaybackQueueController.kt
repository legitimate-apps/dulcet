package com.legitimateapps.dulcet.core

import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** The core decision for a Previous addressed to the current session. */
internal enum class PlaybackPreviousAction { None, Seek, Move, Replay }

internal fun interface PlaybackIdentitySource {
    fun next(prefix: String): String
}

internal data class PlaybackQueueItem(
    val itemId: ProviderItemId,
    val duration: Duration?,
    /**
     * The item's album, when the owner knows it. Two consecutive entries of one album never
     * crossfade: the album may be gapless, and OpenSubsonic says nothing about which ones are.
     */
    val albumRawId: String? = null,
)

internal data class PlaybackQueueRequest(
    val items: List<PlaybackQueueItem>,
    val sourceContext: QueueSourceContext,
    /** The original-order index to activate. Null means the head after optional shuffling. */
    val startIndex: Int?,
    val shuffle: Boolean,
    /** Set when [items] are a station's first page: the queue then grows from it (§29.4). */
    val station: QueueStation? = null,
) {
    init {
        require(items.isNotEmpty())
        require(station == null || !shuffle) { "A station has its own order" }
        require(startIndex == null || startIndex in items.indices)
        require(items.all { it.itemId.providerInstanceId == items.first().itemId.providerInstanceId })
        require(
            sourceContext.sourceId == null ||
                sourceContext.sourceId.providerInstanceId == items.first().itemId.providerInstanceId,
        )
    }
}

internal data class PlaybackQueueStartDirective(
    val queueEntryId: QueueEntryId,
    val playbackSessionId: PlaybackSessionId,
    val attemptId: AttemptId,
    val itemId: ProviderItemId,
    val duration: Duration?,
    val resumePosition: Duration?,
    val shouldAutoPlay: Boolean,
)

internal data class PlaybackQueueEntrySnapshot(
    val queueEntryId: QueueEntryId,
    val itemId: ProviderItemId,
    val sourceDisplayName: String,
    /**
     * Where this entry was played from (`album`, `playlist`, `artist`, `search`, `library`) and the
     * source's own id, null for the kinds that have none. A shell compares them with the page a
     * Play button is on, so that page shows Pause while its own music plays.
     */
    val sourceKind: QueueSourceKind,
    val sourceRawId: String?,
    /** AutoPlay added this entry when the person's own queue ran low; Up Next lists it apart. */
    val isAutoplay: Boolean = false,
)

internal data class PlaybackQueueSnapshot(
    val entries: List<PlaybackQueueEntrySnapshot>,
    val currentIndex: Int?,
    val repeatMode: QueueRepeatMode,
    val shuffleState: QueueShuffleState,
    val currentSession: PlaybackSessionSnapshot?,
    /**
     * Whether Skip past the current entry reaches a DIFFERENT entry (§12.12): one follows it, or
     * repeat-all wraps onto another. The one predicate for Skip -- the shells present it, and an
     * automatic skip travelling forward asks the same question.
     */
    val canSkipPastCurrent: Boolean = false,
    /** The person's AutoPlay setting, as the owner last pushed it. */
    val autoplayEnabled: Boolean = false,
    /**
     * Whether AutoPlay can run now: it is on, and neither repeat nor shuffle is (each of those
     * already says what plays after the queue). Up Next shows its section only then.
     */
    val autoplayActive: Boolean = false,
    /** The queue ended while waiting for an answer that can still start the next song. */
    val awaitingAutoplay: Boolean = false,
    /** Where the sleep timer stops playback, when it waits for a track or the queue to end. */
    val stopPoint: PlaybackStopPoint? = null,
    /**
     * How long the current entry overlaps the next one at their boundary: zero for a gapless
     * boundary. The owner hands it to the engine for the current attempt (§12.8).
     */
    val crossfadeIntoNext: Duration = Duration.ZERO,
    /** The station this queue plays, or null. Shuffle, repeat and AutoPlay do not apply to one. */
    val station: QueueStation? = null,
)

/** Where a sleep timer that waits for the music stops it. */
internal enum class PlaybackStopPoint {
    /** When the entry playing now ends: the next one is selected, paused. */
    EndOfCurrentEntry,

    /**
     * When the person's own queue ends: no repeat-all wrap and no AutoPlay entry plays. Under
     * repeat-one the queue never ends, so it stops when the repeated track does.
     */
    EndOfQueue,
}

/**
 * The queue wants AutoPlay entries (§14.8). The owner fetches up to [count] tracks like [seed],
 * none of them in [excludedRawIds], and answers with [PlaybackQueueController.appendAutoplay]
 * under the same [key]. A successful search that found nothing answers with an empty list.
 * Cancellation or a transient failure releases that exact key with [PlaybackQueueController.releaseAutoplayRequest];
 * a retry receives a fresh key, so stale completions cannot answer its replacement.
 */
internal data class PlaybackAutoplayRequest(
    val key: String,
    val seed: ProviderItemId,
    val excludedRawIds: Set<String>,
    val count: Int,
    /**
     * Set when the queue is a station: the owner reads [count] of its songs from
     * [QueueStation.nextOffset] and answers with [PlaybackQueueController.appendStationPage].
     */
    val station: QueueStation? = null,
)

/** The queue with this device's songs added, and those songs, so the owner can name them. */
internal class DeviceAutoplayAnswer(val transition: PlaybackQueueTransition, val songs: List<DeviceSong>)

internal data class PlaybackQueueTransition(
    val snapshot: PlaybackQueueSnapshot,
    val startDirective: PlaybackQueueStartDirective?,
    val effects: List<PlaybackCoreEffect>,
    /**
     * A session registered for gapless preload (§12.8). It is never something to start: the engine
     * holds it behind the current item and reports `AdvancedToPreloaded` when it takes over.
     */
    val preloadDirective: PlaybackQueueStartDirective? = null,
    /**
     * A preload the core has just discarded because the entry it was prepared for is no longer
     * the one that plays next. The owner must remove it from the engine, or the engine would
     * advance into an entry the queue no longer names.
     */
    val discardedPreloadAttemptId: AttemptId? = null,
    /**
     * The entry this transition skipped past because its failure was the track's own (§12.12).
     * The owner tells the person, naming the track; the start directive is the entry after it.
     */
    val skippedAfterFailure: QueueEntryId? = null,
    /**
     * The sleep timer's stop point was reached at this natural end, and playback stopped there
     * (the next entry, if any, starts paused). The owner ends its sleep timer.
     */
    val stopPointReached: Boolean = false,
    /**
     * Next went on to the entry the engine already holds open (§12.8), so nothing is to be
     * started: the owner tells the engine to take this attempt over now. If the engine cannot any
     * more, the owner starts the entry afresh ([PlaybackQueueController.replayCurrent]).
     */
    val takeOverAttemptId: AttemptId? = null,
)

/** Which way the queue travelled to reach the current entry (§12.12). */
internal enum class QueueTravel { Forward, Backward }

/** Items added to an existing queue by "Play Next" or "Play Later" (§14.1, §14.2). */
internal data class PlaybackQueueInsertion(
    val items: List<PlaybackQueueItem>,
    val sourceContext: QueueSourceContext,
    val mode: QueueInsertionMode,
) {
    init {
        require(items.isNotEmpty())
        require(items.all { it.itemId.providerInstanceId == items.first().itemId.providerInstanceId })
        require(
            sourceContext.sourceId == null ||
                sourceContext.sourceId.providerInstanceId == items.first().itemId.providerInstanceId,
        )
    }
}

/**
 * The single core-owned queue decision point used by every presentation and system-media surface.
 * It is synchronous and deterministic apart from injected identities and shuffle randomness; its
 * owner serializes calls and executes returned effects in order.
 */
internal class PlaybackQueueController(
    queues: PersistentQueueStore,
    private val resumePositions: ResumePositionStore,
    private val identities: PlaybackIdentitySource,
    private val shuffleRandom: Random = Random.Default,
    private val playback: PlaybackCoreStateMachine = PlaybackCoreStateMachine(),
    /** Dynamic account reachability/local-file eligibility; never performs a network request. */
    private val canPlayItem: (ProviderItemId) -> Boolean = { true },
    private val deviceSongs: DeviceAutoplaySource = DeviceAutoplaySource.None,
) {
    private val ownQueues = queues
    private var queues = queues
    private val sharing get() = queues !== ownQueues
    private var suppliesSharedQueue = false
    private var invitation: QueueState? = null
    private var lastOwn: Pair<QueueEntry, Duration?>? = null

    fun beginSharing(temporary: PersistentQueueStore, hosts: Boolean = false): PlaybackQueueTransition {
        check(!sharing && temporary !== ownQueues)
        val own = ownQueues.loadActive()
        if (own != null) temporary.activate(own.serverId)
        saveCurrentPosition()
        suppliesSharedQueue = false
        invitation = own.takeIf { hosts }
        queues = temporary
        return try {
            changeQueueStore(keepPlaying = hosts)
        } catch (failure: Throwable) {
            queues = ownQueues
            invitation = null
            throw failure
        }
    }

    fun showSharedQueue(state: QueueState, original: List<QueueEntry>, start: Boolean, supplies: Boolean): PlaybackQueueTransition {
        check(sharing)
        val selected = state.entries[checkNotNull(state.currentIndex)]
        if (suppliesSharedQueue != supplies) {
            suppliesSharedQueue = supplies
            autoplayGeneration++
        }
        queues.replaceQueue(state, original, activate = true)
        return if (start) beginSession(selected, replacingQueue = true, allowUnavailableCurrent = true)
        else editedTransition()
    }

    private fun rememberOwnEntry() {
        val own = invitation ?: return
        val session = playback.currentSession ?: return
        val entry = own.order.positions[session.queueEntryId]?.let(own.entries::get) ?: return
        if (entry.providerItemId != session.itemId) return
        val attempt = session.currentAttempt
        val ended = session.terminalOutcomes.lastOrNull() == PlaybackTerminalOutcome.EndedNaturally(attempt.attemptId)
        lastOwn = entry to if (ended) null else playback.pendingStart ?: attempt.position
    }

    private fun saveCurrentPosition() {
        playback.currentSession?.let { session ->
            val attempt = session.currentAttempt
            if (session.terminalOutcomes.none { it.attemptId == attempt.attemptId }) {
                (playback.pendingStart ?: attempt.position)?.let { resumePositions.save(session.itemId, it) }
            }
        }
    }

    fun endSharing(): PlaybackQueueTransition {
        check(sharing)
        rememberOwnEntry()
        val own = invitation
        val last = lastOwn
        invitation = null
        lastOwn = null
        queues = ownQueues
        if (own != null && last != null) {
            val (entry, position) = last
            ownQueues.restoreSelection(own.serverId, entry.queueEntryId) {
                if (position == null) resumePositions.clear(entry.providerItemId)
                else resumePositions.save(entry.providerItemId, position)
            }
            return changeQueueStore(keepPlaying = playback.currentSession?.queueEntryId == entry.queueEntryId)
        }
        return changeQueueStore(keepPlaying = false)
    }

    private fun changeQueueStore(keepPlaying: Boolean): PlaybackQueueTransition {
        val discarded = discardRegisteredPreload()
        endHeldForPreload = false
        autoplayGeneration++
        takenAutoplayKey = null
        finishedAwaitingAutoplayKey = null
        emptyStationPages = 0
        failureChain.clear()
        skippedPastFailures.clear()
        val effects = if (keepPlaying) emptyList() else {
            pausedStartAttempt = null
            val finalized = playback.clearQueue()
            check(finalized is PlaybackTransitionResult.Applied)
            // The personal position was saved at entry. A shared listen may be the very same song.
            finalized.effects.filterNot { it is PlaybackCoreEffect.PersistResumePosition || it is PlaybackCoreEffect.ClearResumePosition }
        }
        return PlaybackQueueTransition(snapshot(), null, effects, discardedPreloadAttemptId = discarded)
    }

    private data class RegisteredPreload(
        val queueEntryId: QueueEntryId,
        val start: PlaybackSessionStart,
    )

    private var autoplayEnabled = false
    /** Bumped whenever an outstanding AutoPlay request stops describing what the queue wants. */
    private var autoplayGeneration = 0L
    /** The AutoPlay request last handed out; it is not handed out again ([takeAutoplayRequest]). */
    private var takenAutoplayKey: String? = null
    /** A released request keeps the natural-end intent, but may be handed out under its new key. */
    private var retryableAutoplayKey: String? = null
    /** The request this device had no song for, so its files are not read again on every publication. */
    private var emptyDeviceAutoplayKey: String? = null
    /** The AutoPlay request last answered, found something or not; it is no longer outstanding. */
    private var answeredAutoplayKey: String? = null
    /**
     * The queue finished at a natural end while this AutoPlay request was outstanding: when its
     * entries arrive, the first of them starts, as if they had been there in time. Only that
     * request's answer starts anything -- a later request (the setting toggled, a track added
     * to the finished queue) is a different key and only appends.
     */
    private var finishedAwaitingAutoplayKey: String? = null
    private var emptyStationPages = 0
    private var stopPoint: PlaybackStopPoint? = null
    private var crossfade: Duration = Duration.ZERO
    private var registeredPreload: RegisteredPreload? = null
    /**
     * The current attempt ended naturally and the core deliberately started nothing, because the
     * registered preload was about to take over. If that preload is then discarded -- it failed,
     * or an edit made it stale -- nothing else will ever advance the queue, so the discard itself
     * must start the next entry.
     */
    /** The attempt a person's Play sent to a server that last failed to answer (§12.12). */
    private var askedUnavailableAttempt: AttemptId? = null
    private var endHeldForPreload = false

    /** How the current entry was reached; an automatic skip keeps going the same way (§12.12). */
    private var travel = QueueTravel.Forward

    /**
     * The entries that have failed since playback last progressed, in order (§12.12). A skip that
     * would reach one of them, or a fifth entry in it, stops and presents instead.
     */
    private val failureChain = mutableSetOf<QueueEntryId>()

    /**
     * The entries that failed and were skipped past automatically since the person last acted on
     * playback -- played, skipped, picked an entry, or edited the queue -- or since an entry last
     * played to its end (§12.12 rule 3). An automatic skip whose target is already here stops
     * instead: a fault that breaks every entry after it has begun, which progress would otherwise
     * keep forgiving, gets one pass through the queue and no more, even under repeat-all. An entry
     * that plays to its natural end, or hands over to its preloaded successor, shows the queue is
     * healthy, so it begins a new pass: a repeat-all album with two damaged tracks plays on lap
     * after lap. Progress alone does not: a track that plays a moment and then fails still counts.
     */
    private val skippedPastFailures = mutableSetOf<QueueEntryId>()

    /**
     * The attempt held paused, including after progress, until playback resumes. A restore starts no
     * sound; once the person plays, the queue plays on past a failed entry (§12.12 rule 4). So a
     * skip past this attempt's failure starts the next entry paused too, and hands the mark on;
     * the person's Play clears it. The owner reports that Play when the person presses it
     * ([recordPlayRequested]), whether or not the engine is ready yet, since a failure can come
     * before Ready. The engine's `Resumed` or `PlaybackProgressBegan` for this attempt clear it
     * too.
     */
    private var pausedStartAttempt: AttemptId? = null

    /** The server whose queue is active, or null when none is. Owners use it to refuse a foreign queue. */
    fun activeServerId(): ServerId? = queues.activeServerId()

    /**
     * Selects the saved account's persisted queue without replacing either account's entries.
     * The owner first retires its engine and then applies these outgoing-session effects before
     * restoring the selected entry with [restoreCurrentPaused], after configuring its delivery
     * and availability. Selecting the same account is a refresh, not a playback boundary.
     */
    fun selectAccount(providerInstanceId: String): PlaybackQueueTransition {
        val serverId = ServerId(providerInstanceId)
        if (queues.activeServerId() == serverId) return emptyTransition()
        val discarded = discardRegisteredPreload()
        val finalized = playback.clearQueue()
        check(finalized is PlaybackTransitionResult.Applied)
        autoplayGeneration++
        takenAutoplayKey = null
        answeredAutoplayKey = null
        finishedAwaitingAutoplayKey = null
        emptyStationPages = 0
        stopPoint = null
        endHeldForPreload = false
        travel = QueueTravel.Forward
        failureChain.clear()
        skippedPastFailures.clear()
        pausedStartAttempt = null
        queues.activate(serverId)
        return PlaybackQueueTransition(
            snapshot = snapshot(),
            startDirective = null,
            effects = finalized.effects,
            discardedPreloadAttemptId = discarded,
        )
    }

    /**
     * Whether the owner can hold a song until its server answers. Then a queue whose next songs
     * are not on this device moves on to the next one instead of ending ([awaitedIndex]).
     */
    var waitsForServer: Boolean = false

    /**
     * [allowUnavailable] is for a person's own Play while the device has a network but the server
     * last failed to answer. That failure may be old, so the queue keeps every item and the
     * selected one may ask the server. Passive continuation still reads [canPlayItem].
     */
    fun replaceAndStart(request: PlaybackQueueRequest, allowUnavailable: Boolean = false): PlaybackQueueTransition {
        val playable = if (allowUnavailable) request.items else request.items.filter { canPlayItem(it.itemId) }
        if (playable.isEmpty()) return emptyTransition()
        val selectedOriginalIndex = request.startIndex ?: 0
        val selectedItem = request.items[selectedOriginalIndex]
        // Selecting an unavailable row does not silently start a different song: it asks the
        // server for that song when [allowUnavailable] says it may, and starts nothing otherwise.
        if (!request.shuffle && !allowUnavailable && !canPlayItem(selectedItem.itemId)) return emptyTransition()
        skippedPastFailures.clear()
        val serverId = ServerId(request.items.first().itemId.providerInstanceId)
        val repeatMode = if (request.station == null) queues.repeatModeToCarry(serverId) else QueueRepeatMode.Off
        autoplayGeneration++
        emptyStationPages = 0
        val entries = playable.map { item ->
            QueueEntry(
                queueEntryId = nextQueueEntryId(),
                providerItemId = item.itemId,
                sourceContext = request.sourceContext,
                addedBy = QueueAddedBy.PlayNow,
                duration = item.duration,
                albumRawId = item.albumRawId,
            )
        }
        val ordered = if (request.shuffle) {
            entries.toMutableList().apply {
                shuffle(shuffleRandom)
                // Shuffle names no song, so one that can play now opens it rather than a probe.
                val ready = indexOfFirst { canPlayItem(it.providerItemId) }
                if (ready > 0) add(0, removeAt(ready))
            }
        } else entries
        val currentIndex = when {
            request.shuffle -> 0
            allowUnavailable -> selectedOriginalIndex
            else -> request.items.take(selectedOriginalIndex).count { canPlayItem(it.itemId) }
        }
        val state = QueueState(
            serverId = serverId,
            entries = ordered,
            currentIndex = currentIndex,
            repeatMode = repeatMode,
            shuffleState = if (request.shuffle) QueueShuffleState.Enabled else QueueShuffleState.Disabled,
            station = request.station,
        )
        queues.replaceQueue(state, original = entries, activate = true)
        // Shuffle used to start the saved entry, whose duration has millisecond precision.
        val first = ordered[currentIndex]
        val selected = if (request.shuffle) first.copy(duration = first.duration?.inWholeMilliseconds?.milliseconds) else first
        return beginSession(selected, replacingQueue = true, allowUnavailableCurrent = allowUnavailable)
    }

    /**
     * "Play Next" places the items immediately after the current entry, in the order given; "Play
     * Later" appends them. Both follow §14.2 while shuffled. Adding never starts playback and never
     * touches the current session: a queue edit is not a session boundary (§12.1).
     */
    fun enqueue(insertion: PlaybackQueueInsertion, allowUnavailable: Boolean = false): PlaybackQueueTransition {
        val serverId = ServerId(insertion.items.first().itemId.providerInstanceId)
        require(queues.activeServerId() == serverId) { "No active queue for this account" }
        skippedPastFailures.clear()
        val entries = insertion.items.filter { allowUnavailable || canPlayItem(it.itemId) }.map { item ->
            QueueEntry(
                queueEntryId = nextQueueEntryId(),
                providerItemId = item.itemId,
                sourceContext = insertion.sourceContext,
                addedBy = when (insertion.mode) {
                    QueueInsertionMode.PlayNext -> QueueAddedBy.PlayNext
                    QueueInsertionMode.Append -> QueueAddedBy.AddToQueue
                },
                duration = item.duration,
                albumRawId = item.albumRawId,
            )
        }
        // Add to Queue appends to the person's own queue, which ends where AutoPlay begins: the
        // entries go in before the first upcoming AutoPlay entry, in the order given.
        val before = queues.load(serverId)
        val firstAutoplay = before.firstUpcomingAutoplayIndex()
            ?.takeIf { insertion.mode == QueueInsertionMode.Append }
            ?.let { before.entries[it].queueEntryId }
        queues.insertAll(serverId, entries, insertion.mode, beforeEntryId = firstAutoplay)
        return editedTransition()
    }

    /**
     * The next [items] of the list this queue was started from ([PersistentQueueStore.goOn]). Nobody asked
     * for them just now, so a queue that is gone, or has become a station, is left as it is.
     */
    fun goOn(items: List<PlaybackQueueItem>, sourceContext: QueueSourceContext, keptHeard: Int): PlaybackQueueTransition {
        val serverId = queues.activeServerId() ?: return emptyTransition()
        val state = queues.load(serverId)
        val entries = items.filter { it.itemId.providerInstanceId == serverId.value && canPlayItem(it.itemId) }.map { item ->
            QueueEntry(
                queueEntryId = nextQueueEntryId(),
                providerItemId = item.itemId,
                sourceContext = sourceContext,
                addedBy = QueueAddedBy.PlayNow,
                duration = item.duration,
                albumRawId = item.albumRawId,
            )
        }
        if (entries.isEmpty() || state.entries.isEmpty() || state.station != null) return emptyTransition()
        val before = state.firstUpcomingAutoplayIndex()?.let { state.entries[it].queueEntryId }
        queues.goOn(serverId, entries, before, keptHeard, shuffleRandom)
        return editedTransition()
    }

    /**
     * The person's AutoPlay setting (§14.8). Turning it off removes the AutoPlay entries that
     * have not played yet; the current one, if AutoPlay chose it, plays on.
     */
    fun setAutoplay(enabled: Boolean): PlaybackQueueTransition {
        if (autoplayEnabled == enabled) return emptyTransition()
        autoplayEnabled = enabled
        autoplayGeneration++
        val serverId = queues.activeServerId() ?: return emptyTransition()
        if (!enabled && canContinueQueue) removeUpcomingAutoplay(serverId)
        return editedTransition()
    }

    /**
     * The AutoPlay request the queue wants answered now, or null. Each request is handed out
     * once: the owner answers it with [appendAutoplay], and a request that found nothing is not
     * repeated until the queue changes at its end.
     */
    fun takeAutoplayRequest(): PlaybackAutoplayRequest? {
        // Asked on every publication: read the queue only when it was written since the last read.
        val state = queues.loadActive() ?: return null
        val key = state.autoplayKey() ?: return null
        if (key == takenAutoplayKey && key != retryableAutoplayKey) return null
        takenAutoplayKey = key
        retryableAutoplayKey = null
        return PlaybackAutoplayRequest(
            key = key,
            seed = state.entries.last().providerItemId,
            excludedRawIds = state.entries.mapTo(mutableSetOf()) { it.providerItemId.rawId },
            count = if (state.station == null) AUTOPLAY_BATCH else STATION_PAGE,
            station = state.station,
        )
    }

    /**
     * Retires an unanswered operation so this tail may be requested again. A retry gets a new
     * generation: a cancelled operation's late answer can never answer its replacement's key.
     * A natural end already waiting for this request keeps waiting through the retry.
     */
    fun releaseAutoplayRequest(key: String) {
        if (takenAutoplayKey != key || answeredAutoplayKey == key) return
        val awaiting = finishedAwaitingAutoplayKey == key
        autoplayGeneration++
        val replacement = queues.loadActive()?.autoplayKey()
        takenAutoplayKey = replacement
        retryableAutoplayKey = replacement
        finishedAwaitingAutoplayKey = replacement.takeIf { awaiting }
    }

    /**
     * The answer to the AutoPlay request [key]. Items already in the queue are dropped. A stale
     * answer -- the queue changed at its end, or AutoPlay stopped being active -- changes nothing.
     */
    fun appendAutoplay(key: String, items: List<PlaybackQueueItem>): PlaybackQueueTransition {
        val serverId = queues.activeServerId() ?: return emptyTransition()
        val state = queues.load(serverId)
        if (state.station != null || !state.awaitsAnswer(key)) return emptyTransition()
        answeredAutoplayKey = key
        val awaited = finishedAwaitingAutoplayKey == key
        finishedAwaitingAutoplayKey = null
        val present = state.entries.mapTo(mutableSetOf()) { it.providerItemId.rawId }
        val fresh = items
            .filter { it.itemId.providerInstanceId == serverId.value }
            .filter { canPlayItem(it.itemId) }
            .filter { present.add(it.itemId.rawId) }
        if (fresh.isEmpty()) return emptyTransition()
        val entries = fresh.map { item ->
            QueueEntry(
                queueEntryId = nextQueueEntryId(),
                providerItemId = item.itemId,
                sourceContext = QueueSourceContext(QueueSourceKind.Library, null, AUTOPLAY_SOURCE_NAME),
                addedBy = QueueAddedBy.Autoplay,
                duration = item.duration,
                albumRawId = item.albumRawId,
            )
        }
        queues.insertAll(serverId, entries, QueueInsertionMode.Append)
        return startAwaitedEntry(serverId, awaited) ?: editedTransition()
    }

    /**
     * Answers the AutoPlay request the queue has now with songs on this device, for an owner whose
     * server can't be asked (§14.8). Null when there is no request or no song for it: the request then
     * stays open, so the server is asked once it answers. A station waits for its server. [isHere] says
     * whether a song's file plays; an owner whose request just went unanswered still counts as online.
     */
    fun answerAutoplayFromDevice(isHere: (ProviderItemId) -> Boolean = canPlayItem): DeviceAutoplayAnswer? {
        val state = queues.loadActive() ?: return null
        if (state.station != null) return null
        val key = state.autoplayKey() ?: return null
        if (key == emptyDeviceAutoplayKey || key == takenAutoplayKey && key != retryableAutoplayKey) return null
        val seed = state.entries.last().providerItemId
        val serverId = seed.providerInstanceId
        val queued = state.entries.mapTo(mutableSetOf()) { it.providerItemId.rawId }
        val songs = songsLike(
            deviceSongs.seed(serverId, seed.rawId),
            deviceSongs.songs(serverId).filter { it.rawId !in queued },
            AUTOPLAY_BATCH,
            shuffleRandom,
        ) { isHere(ProviderItemId(serverId, it.rawId)) }
        if (songs.isEmpty()) {
            emptyDeviceAutoplayKey = key
            return null
        }
        val request = takeAutoplayRequest() ?: return null
        val items = songs.map {
            PlaybackQueueItem(ProviderItemId(serverId, it.rawId), it.durationMilliseconds?.milliseconds, it.albumRawId)
        }
        return DeviceAutoplayAnswer(appendAutoplay(request.key, items), songs)
    }

    /** The files on this device, or whether the server can be asked, changed. */
    fun deviceSongsChanged() {
        emptyDeviceAutoplayKey = null
    }

    /**
     * The answer to a station's request [key]: the next part of its order, added at the end in the
     * order given. [returned] is how many songs the server sent, playable here or not; the next page
     * starts after all of them. [session] is the order the server pinned for the next page, where it
     * sent one; the station keeps it, a relaunch included.
     *
     * On `StationSource.Server` stations, leading songs already in the queue are dropped so a page
     * that overlaps the last one after a library change does not repeat its tail, while songs after
     * the first new one stay in the station's order when a page crosses into the next lap and no
     * song is added twice in a row. On plain-request stations, songs already in the queue are
     * dropped throughout the page (small artist pools return heard songs alongside new ones), and a
     * page of nothing but songs already in the queue is taken whole as the next lap. A page with no
     * songs at all starts the station again in a new order, and a station with none left ends, so
     * AutoPlay can carry on if it is on. The answer is taken for the station's place even if the
     * listener stepped back meanwhile.
     */
    fun appendStationPage(
        key: String,
        items: List<PlaybackQueueItem>,
        returned: Int,
        session: String? = null,
    ): PlaybackQueueTransition {
        require(returned >= 0)
        val serverId = queues.activeServerId() ?: return emptyTransition()
        val state = queues.load(serverId)
        val station = state.station ?: return emptyTransition()
        if (!state.awaitsAnswer(key)) return emptyTransition()
        answeredAutoplayKey = key
        val awaited = finishedAwaitingAutoplayKey == key
        finishedAwaitingAutoplayKey = null
        val present = state.entries.mapTo(mutableSetOf()) { it.providerItemId.rawId }
        val taken = if (station.source == StationSource.Server) {
            val playable = items.filter { it.itemId.providerInstanceId == serverId.value && canPlayItem(it.itemId) }
            val candidates = playable.dropWhile { it.itemId.rawId in present }.ifEmpty { playable }
            var previous = state.entries.lastOrNull()?.providerItemId
            buildList {
                for (item in candidates) {
                    if (item.itemId != previous) {
                        add(item)
                        previous = item.itemId
                    }
                }
            }
        } else {
            val playable = items
                .filter { it.itemId.providerInstanceId == serverId.value && canPlayItem(it.itemId) }
                .distinctBy { it.itemId.rawId }
            val last = state.entries.lastOrNull()?.providerItemId
            playable.filter { it.itemId.rawId !in present }
                .ifEmpty { playable.dropWhile { it.itemId == last } }
        }
        emptyStationPages = if (taken.isEmpty()) emptyStationPages + 1 else 0
        if (emptyStationPages >= MAX_EMPTY_STATION_PAGES || (returned == 0 && station.nextOffset == 0)) {
            queues.endStation(serverId)
            autoplayGeneration++
            // Whatever AutoPlay finds next starts where the station's own next song would have.
            finishedAwaitingAutoplayKey = if (awaited) queues.load(serverId).autoplayKey() else null
            return editedTransition()
        }
        queues.appendStationPage(
            serverId,
            taken.map { item ->
                QueueEntry(
                    queueEntryId = nextQueueEntryId(),
                    providerItemId = item.itemId,
                    sourceContext = QueueSourceContext(QueueSourceKind.Library, null, station.title),
                    addedBy = QueueAddedBy.PlayNow,
                    duration = item.duration,
                    albumRawId = item.albumRawId,
                )
            },
            session = if (returned == 0) identities.next("station") else session?.takeIf { it.isNotBlank() } ?: station.session,
            nextOffset = if (returned == 0) 0 else station.nextOffset + returned,
        )
        startAwaitedEntry(serverId, awaited)?.let { return it }
        // Nothing to start yet: the next page's first song does.
        if (awaited) finishedAwaitingAutoplayKey = queues.load(serverId).autoplayKey()
        return editedTransition()
    }

    /**
     * Moving back from the low-water mark leaves the same request outstanding for this tail.
     */
    private fun QueueState.awaitsAnswer(key: String): Boolean =
        key == takenAutoplayKey && key != retryableAutoplayKey && answeredAutoplayKey != key &&
            autoplayKey(forAnswer = true) == key

    /** Starts the entry after the one the queue finished on, when that finish was waiting for it. */
    private fun startAwaitedEntry(serverId: ServerId, awaited: Boolean): PlaybackQueueTransition? {
        if (!awaited || playback.currentSession != null) return null
        val updated = queues.load(serverId)
        val next = (updated.currentIndex ?: return null) + 1
        return if (next in updated.entries.indices) startAt(updated, next) else null
    }

    /**
     * Sets or clears where the sleep timer stops playback. A preload for the boundary the stop
     * point now owns is discarded: that boundary no longer hands over.
     */
    fun setStopPoint(point: PlaybackStopPoint?): PlaybackQueueTransition {
        if (stopPoint == point) return emptyTransition()
        stopPoint = point
        return editedTransition()
    }

    /**
     * The person's crossfade length; zero is off. It applies at the next boundary that may
     * crossfade (see [PlaybackQueueSnapshot.crossfadeIntoNext]).
     */
    fun setCrossfade(duration: Duration): PlaybackQueueTransition {
        require(duration >= Duration.ZERO && duration <= PlaybackCrossfade.MAXIMUM)
        crossfade = duration
        return emptyTransition()
    }

    private fun QueueState.firstUpcomingAutoplayIndex(): Int? {
        if (shuffleState == QueueShuffleState.Enabled) return null
        val from = (currentIndex ?: return null) + 1
        return (from until entries.size).firstOrNull { entries[it].addedBy == QueueAddedBy.Autoplay }
    }

    private val canContinueQueue: Boolean
        get() = !sharing || suppliesSharedQueue

    private fun QueueState.autoplayIsActive(): Boolean =
        canContinueQueue && station == null && autoplayEnabled && repeatMode == QueueRepeatMode.Off &&
            shuffleState == QueueShuffleState.Disabled

    /** The key of the AutoPlay request or station page this queue wants, or null when it wants none. */
    private fun QueueState.autoplayKey(forAnswer: Boolean = false): String? {
        if (!canContinueQueue || stopPoint == PlaybackStopPoint.EndOfQueue) return null
        val current = currentIndex ?: return null
        if (station != null) {
            if (!forAnswer && entries.size - 1 - current >= STATION_LOW_WATER) return null
            return stationRequestKey()
        }
        if (!autoplayIsActive()) return null
        if (!forAnswer && entries.size - 1 - current >= AUTOPLAY_LOW_WATER) return null
        return "$autoplayGeneration:${entries.last().queueEntryId.value}"
    }

    /**
     * A station's next page as a request: its place in the order. When to ask is [autoplayKey]'s
     * low-water mark; which answer belongs is this.
     */
    private fun QueueState.stationRequestKey(): String? {
        val station = station ?: return null
        if (stopPoint == PlaybackStopPoint.EndOfQueue || currentIndex == null) return null
        return "$autoplayGeneration:station:${station.session}:${station.nextOffset}"
    }

    private fun removeUpcomingAutoplay(serverId: ServerId) {
        val state = queues.load(serverId)
        val current = state.currentIndex ?: -1
        val removed = state.entries.drop(current + 1)
            .filter { it.addedBy == QueueAddedBy.Autoplay }
            .mapTo(mutableSetOf(), QueueEntry::queueEntryId)
        if (removed.isNotEmpty()) queues.removeAll(serverId, removed)
    }

    /** Moves an entry to [toIndex] in the listener-visible order. The current session continues. */
    fun move(queueEntryId: QueueEntryId, toIndex: Int): PlaybackQueueTransition {
        val serverId = queues.activeServerId() ?: return emptyTransition()
        skippedPastFailures.clear()
        queues.move(serverId, queueEntryId, toIndex)
        return editedTransition()
    }

    fun moveAll(queueEntryIds: Set<QueueEntryId>, beforeEntryId: QueueEntryId?): PlaybackQueueTransition {
        val serverId = queues.activeServerId() ?: return emptyTransition()
        queues.moveAll(serverId, queueEntryIds, beforeEntryId)
        skippedPastFailures.clear()
        return editedTransition()
    }

    /**
     * Removes a queue entry that is not playing. Removing the current entry is refused rather than
     * interpreted: it would either stop the music or silently start something, and a listener who
     * wants either has Next and Pause.
     */
    fun remove(queueEntryId: QueueEntryId): PlaybackQueueTransition = removeAll(setOf(queueEntryId))

    fun removeAll(queueEntryIds: Set<QueueEntryId>): PlaybackQueueTransition {
        val serverId = queues.activeServerId() ?: return emptyTransition()
        requireNotNull(queues.removeAll(serverId, queueEntryIds)) { "No removable queue entries" }
        skippedPastFailures.clear()
        return editedTransition()
    }

    fun clearUpcoming(): PlaybackQueueTransition {
        val serverId = queues.activeServerId() ?: return emptyTransition()
        skippedPastFailures.clear()
        // Cleared means nothing follows; a station would fill it again at once.
        if (queues.load(serverId).station != null) {
            // Rows, station and repeat go together: a relaunch finds the old queue or the cleared one.
            queues.clearUpcomingEndingStation(serverId)
            autoplayGeneration++
        } else {
            queues.removeUpcoming(serverId)
        }
        return editedTransition()
    }

    /**
     * Play on the selected entry when no session exists. It resumes the entry's saved position
     * (§15.5): it is the same listen picked up again. Two states leave no session behind:
     * - an engine teardown (`EngineTornDown`) finalized the session part way through, saving its
     *   position, and Play continues that listen from there;
     * - a finished queue (§14.3) keeps its last entry selected, and that entry has no saved
     *   position to resume, so Play replays it from the start as a new session. A natural end
     *   clears the position (`EndedNaturally`); Next past the last entry and Previous before the
     *   first one, which finish the queue part way through a listen, clear it too ([moveBy]).
     * Previous with no session restarts the entry instead: that is [replayCurrent].
     */
    fun startCurrent(): PlaybackQueueTransition {
        if (playback.currentSession != null) return emptyTransition()
        val state = queues.loadActive() ?: return emptyTransition()
        val index = state.currentIndex ?: return emptyTransition()
        skippedPastFailures.clear()
        return startAt(state, index, resume = true)
    }

    /**
     * Registers the entry that will play after the current one as a preloaded session (§12.8) and
     * returns its directive for the owner to resolve and hand to the engine's `preloadNext`.
     *
     * Declines — returns no directive — when nothing follows, under repeat-one (which restarts
     * through a fresh start), and when the named session is not current. A preloaded item begins at
     * zero, as every non-resuming start does (§15.5), and the advance onto it clears its saved
     * position the way a start does, so a next item with a saved position -- one skipped part-way
     * through, or the playing song queued again -- keeps its gapless start.
     */
    fun preloadNext(playbackSessionId: PlaybackSessionId, sharedNext: QueueEntryId? = null): PlaybackQueueTransition {
        if (!acceptsCommand(playbackSessionId)) return emptyTransition()
        val state = queues.loadActive() ?: return emptyTransition()
        val next = upcomingEntry(state, sharedNext)
        val existing = registeredPreload
        if (existing != null && existing.queueEntryId == next?.queueEntryId) return emptyTransition()
        val discarded = discardRegisteredPreload()
        if (next == null) {
            return emptyTransition().copy(discardedPreloadAttemptId = discarded)
        }
        val start = newStart(next)
        check(playback.registerPreloaded(start) is PlaybackTransitionResult.Applied)
        registeredPreload = RegisteredPreload(next.queueEntryId, start)
        return PlaybackQueueTransition(
            snapshot = snapshot(),
            startDirective = null,
            effects = emptyList(),
            preloadDirective = start.directive(next),
            discardedPreloadAttemptId = discarded,
        )
    }

    /**
     * The owner could not deliver a registered preload (resolution failed, the engine refused it,
     * or the server answered `Server.Busy`). Before the boundary, the next natural completion
     * then starts normally. After it -- the end was already held for this preload -- the discard
     * starts the next entry itself, because no later event will.
     */
    fun discardPreload(attemptId: AttemptId): PlaybackQueueTransition {
        val existing = registeredPreload ?: return emptyTransition()
        if (existing.start.attemptId != attemptId) return emptyTransition()
        val discarded = discardRegisteredPreload()
        return resumeHeldEnd(discarded) ?: emptyTransition().copy(discardedPreloadAttemptId = discarded)
    }

    /**
     * A skip changes the song, never whether it sounds (§14.1): [shouldAutoPlay] is the play state
     * the owner shows the person as they skip. False starts the reached entry paused, and Play
     * starts it, exactly as a restored entry does; a skip past that entry's failure stays paused
     * too. The lock screen, Control Center, a headset and the app's own controls all pass it the
     * same way. The default plays, for the owners whose engine keeps its own play intent.
     *
     * [takesOverPreloaded] says that the owner's engine holds the preloaded item open and can go on
     * to it on request, and that nothing on the owner's side speaks against it. Then a playing Next
     * uses the preload if it is the entry Next reaches ([PlaybackQueueTransition.takeOverAttemptId]).
     * Whether the engine has reported Ready does not matter: a player with a queue of its own does so
     * only shortly before the item's turn. Every other skip discards the preload and starts afresh.
     */
    fun next(shouldAutoPlay: Boolean = true, takesOverPreloaded: Boolean = false): PlaybackQueueTransition =
        moveBy(1, shouldAutoPlay, takesOverPreloaded)

    fun previous(shouldAutoPlay: Boolean = true): PlaybackQueueTransition = moveBy(-1, shouldAutoPlay)

    /**
     * Starts the entry the user picked from Up Next — a next-item boundary, so the outgoing session
     * is finalized (§12.1). Addressed by queue-entry identity, never by index: an index captured by
     * a presentation goes stale as soon as the queue changes, and the same song may appear twice.
     * Every entry keeps its identity; only a new session begins. An entry that is no longer in the
     * queue (a tap on a row an edit just removed) changes nothing rather than throwing; a platform
     * facade that must report it as a refusal checks the returned snapshot.
     */
    fun jumpTo(queueEntryId: QueueEntryId, allowUnavailable: Boolean = false): PlaybackQueueTransition {
        val state = queues.loadActive() ?: return emptyTransition()
        val index = state.order.positions[queueEntryId] ?: return emptyTransition()
        skippedPastFailures.clear()
        return startAt(state, index, allowUnavailableCurrent = allowUnavailable)
    }

    /**
     * Try Again on the selected entry (§12.1). A failure -- before playback started or after
     * partial playback -- is retried inside its session: a new attempt, the accumulator carried
     * across, so one listen interrupted by a failure is one play, not two and not none. A partial
     * failure resumes from the position it saved (§15.5). With no session, as a finished queue
     * leaves it, the selected entry starts. A session that has not failed changes nothing: there
     * is nothing to try again.
     */
    fun retryCurrent(allowUnavailableCurrent: Boolean = false): PlaybackQueueTransition {
        val state = queues.loadActive() ?: return emptyTransition()
        val index = state.currentIndex ?: return emptyTransition()
        val entry = state.entries[index]
        // An explicit, contact-authorized probe may retry this entry without changing the
        // availability predicate used by passive continuation and preloading.
        if (!allowUnavailableCurrent && !canPlayItem(entry.providerItemId)) return emptyTransition()
        skippedPastFailures.clear()
        val session = playback.currentSession ?: return startAt(state, index, allowUnavailableCurrent = allowUnavailableCurrent)
        val failed = session.currentAttempt
        if (session.queueEntryId != entry.queueEntryId || failed.phase != PlaybackAttemptPhase.Failed) {
            return emptyTransition()
        }
        // A partial failure can leave a preload registered for the attempt that failed; the retried
        // attempt registers its own once it progresses, so this one must not outlive it.
        val discarded = discardRegisteredPreload()
        endHeldForPreload = false
        if (session.failedAtTheEnd) return replayAfterFailureAtTheEnd(entry, discarded)
        val attemptId = AttemptId(identities.next("attempt"))
        val retry = playback.retryAfterFailure(attemptId)
        check(retry is PlaybackTransitionResult.Applied)
        if (askedUnavailableAttempt == failed.attemptId) askedUnavailableAttempt = attemptId
        playback.pendingStart = if (sharing) null else resumePositions.restore(entry.providerItemId)
        return PlaybackQueueTransition(
            snapshot = snapshot(),
            startDirective = PlaybackQueueStartDirective(
                queueEntryId = entry.queueEntryId,
                playbackSessionId = session.playbackSessionId,
                attemptId = attemptId,
                itemId = entry.providerItemId,
                duration = entry.duration,
                resumePosition = playback.pendingStart,
                shouldAutoPlay = true,
            ),
            effects = retry.effects,
            discardedPreloadAttemptId = discarded,
        )
    }

    /** The bounded automatic handoff keeps the failed session and its last confirmed position.
     * It does not rely on an asynchronously persisted resume effect and never starts a new listen.
     */
    fun retryCurrentForRouteRecovery(shouldAutoPlay: Boolean): PlaybackQueueTransition {
        val session = playback.currentSession ?: return emptyTransition()
        if (session.failedAtTheEnd) return emptyTransition()
        val confirmed = playback.pendingStart
            ?: session.currentAttempt.position
        val retried = retryCurrent(allowUnavailableCurrent = true)
        val directive = retried.startDirective ?: return retried
        playback.pendingStart = confirmed
        if (!shouldAutoPlay) pausedStartAttempt = directive.attemptId
        return retried.copy(startDirective = directive.copy(
            resumePosition = confirmed, shouldAutoPlay = shouldAutoPlay))
    }

    /**
     * The stereo replacement of a song whose Dolby Atmos mix the server no longer has (§29.4):
     * the same session, a new attempt, from where the Atmos start was to start -- a confirmed
     * position when one exists, else [requestedResumePosition], null being the top. A Pause during
     * the Atmos start moves to the replacement, so a second failure does not start the next song.
     */
    fun retryCurrentWithoutMix(
        failedAttemptId: AttemptId,
        requestedResumePosition: Duration?,
        shouldAutoPlay: Boolean,
    ): PlaybackQueueTransition {
        val session = playback.currentSession ?: return emptyTransition()
        if (session.currentAttempt.attemptId != failedAttemptId || session.failedAtTheEnd) return emptyTransition()
        val paused = failedAttemptId == pausedStartAttempt
        val position = playback.pendingStart
            ?: session.currentAttempt.position
            ?: requestedResumePosition
        val retried = retryCurrent(allowUnavailableCurrent = true)
        val directive = retried.startDirective ?: return retried
        playback.pendingStart = position
        if (paused) pausedStartAttempt = directive.attemptId
        return retried.copy(startDirective = directive.copy(
            resumePosition = position, shouldAutoPlay = shouldAutoPlay && !paused))
    }

    /**
     * Try Again after a failure at the end is a replay, not a resumption: nothing of that listen
     * is left to play, so -- as repeat-one does -- the session is finalized and a new one plays the
     * entry from the start (§12.1). Resuming inside the old session would have played the track
     * again from zero into an accumulator that had already submitted, so the second listen never
     * counted. A position saved at the end (a listen too short to be a play) is cleared rather
     * than kept for the next time the item starts.
     */
    private fun replayAfterFailureAtTheEnd(
        entry: QueueEntry,
        discarded: AttemptId?,
    ): PlaybackQueueTransition {
        val start = newStart(entry)
        val transition = playback.repeatOne(start.playbackSessionId, start.attemptId)
        check(transition is PlaybackTransitionResult.Applied)
        return PlaybackQueueTransition(
            snapshot = snapshot(),
            startDirective = start.directive(entry),
            effects = transition.effects + PlaybackCoreEffect.ClearResumePosition(entry.providerItemId),
            discardedPreloadAttemptId = discarded,
        )
    }

    /** [next] addressed to a session: a stale session's skip changes nothing. */
    fun nextForSession(
        playbackSessionId: PlaybackSessionId,
        shouldAutoPlay: Boolean = true,
        takesOverPreloaded: Boolean = false,
    ): PlaybackQueueTransition =
        if (acceptsCommand(playbackSessionId)) moveBy(1, shouldAutoPlay, takesOverPreloaded) else emptyTransition()

    fun previousForSession(
        playbackSessionId: PlaybackSessionId,
        shouldAutoPlay: Boolean = true,
    ): PlaybackQueueTransition =
        if (acceptsCommand(playbackSessionId)) moveBy(-1, shouldAutoPlay) else emptyTransition()

    fun restoreCurrentPausedWithCatalog(
        serverId: ServerId,
        availableRawIds: Set<String>,
    ): PlaybackQueueTransition {
        // Library refreshes must not repair or replace a session someone already started.
        if (playback.currentSession != null || finishedAwaitingAutoplayKey != null || queues.activeServerId() != serverId) {
            return emptyTransition()
        }
        // This catalog describes what can resolve now, not which items still exist.
        // Empty, partial, or metadata-incomplete catalogs must never delete queue entries.
        val state = queues.load(serverId)
        val selected = state.currentIndex?.let(state.entries::get)
        if (selected != null && selected.providerItemId.rawId !in availableRawIds) {
            queues.setCurrentIndex(serverId, null)
        }
        return restoreCurrentPaused()
    }

    /**
     * Play after a stop (§12.1): restarts the selected entry, as [restartCurrent] does, only when
     * the current attempt was STOPPED -- its terminal outcome is `Skipped`. `Stopped` also follows a
     * natural end, and while an end is held for a preload (§12.8) the ended session stays current
     * until `AdvancedToPreloaded`: restarting there would discard the preload the engine is about
     * to play and replay the ended entry over it. So a natural end, a held end, a live, failed or
     * absent session all change nothing.
     */
    fun restartAfterStop(): PlaybackQueueTransition {
        if (endHeldForPreload) return emptyTransition()
        val session = playback.currentSession ?: return emptyTransition()
        val attempt = session.currentAttempt
        if (attempt.phase != PlaybackAttemptPhase.Stopped) return emptyTransition()
        val outcome = session.terminalOutcomes.lastOrNull { it.attemptId == attempt.attemptId }
        if (outcome !is PlaybackTerminalOutcome.Skipped) return emptyTransition()
        val serverId = queues.activeServerId() ?: return emptyTransition()
        return restartCurrent(serverId)
    }

    /**
     * Transport restart keeps the persisted selection and every queue entry identity. It is the
     * same listen picked up again -- Play after a stop -- so it resumes from the saved position
     * (§15.5).
     */
    fun restartCurrent(serverId: ServerId): PlaybackQueueTransition {
        if (queues.activeServerId() != serverId) return emptyTransition()
        val state = queues.load(serverId)
        val entry = state.currentIndex?.let(state.entries::get) ?: return emptyTransition()
        return beginSession(entry, replacingQueue = false, resume = true)
    }

    /**
     * Previous that restarts the selected entry rather than moving: a new session of the same
     * entry, with or without a current one, keeping the selection and every queue entry identity.
     * Unlike [restartCurrent] it is not the same listen picked up again: it plays from the top and
     * clears the entry's saved position after the outgoing session's own write (§15.5), as every
     * other non-resuming start does. A [serverId] that is not the active queue's changes nothing;
     * without one, the active queue's selected entry restarts.
     */
    fun replayCurrent(serverId: ServerId? = null, shouldAutoPlay: Boolean = true): PlaybackQueueTransition {
        val active = queues.activeServerId() ?: return emptyTransition()
        if (serverId != null && serverId != active) return emptyTransition()
        val state = queues.load(active)
        val entry = state.currentIndex?.let(state.entries::get) ?: return emptyTransition()
        skippedPastFailures.clear()
        return applyStartIntent(beginSession(entry, replacingQueue = false), shouldAutoPlay)
    }

    /**
     * The person pressed Play on the current session (§12.12 rule 4). The owner reports it as the
     * person presses it, before or after the engine is ready, and the core then lets a skip past
     * this attempt's failure play on: the person asked for sound. Changes nothing else, and
     * nothing for a session that is not current.
     */
    fun recordPlayRequested(playbackSessionId: PlaybackSessionId): PlaybackQueueTransition {
        if (!acceptsCommand(playbackSessionId)) return emptyTransition()
        skippedPastFailures.clear()
        if (playback.currentSession?.currentAttempt?.attemptId == pausedStartAttempt) {
            pausedStartAttempt = null
        }
        return emptyTransition()
    }

    /** A Pause also holds the intended transport if this attempt fails. */
    fun recordStartPauseRequested(playbackSessionId: PlaybackSessionId, attemptId: AttemptId): PlaybackQueueTransition {
        if (acceptsCommand(playbackSessionId) && hasLiveAttempt() &&
            playback.currentSession?.currentAttempt?.attemptId == attemptId
        ) {
            pausedStartAttempt = attemptId
        }
        return emptyTransition()
    }

    fun restoreCurrentPaused(): PlaybackQueueTransition {
        if (playback.currentSession != null || finishedAwaitingAutoplayKey != null) return emptyTransition()
        val state = queues.loadActive() ?: return emptyTransition()
        val entry = state.currentIndex?.let(state.entries::get) ?: return emptyTransition()
        if (!canPlayItem(entry.providerItemId)) return emptyTransition()
        registeredPreload?.let { playback.discardPreloaded(it.start.attemptId) }
        registeredPreload = null
        endHeldForPreload = false
        val start = newStart(entry)
        val transition = playback.startPlaying(start)
        check(transition is PlaybackTransitionResult.Applied)
        travel = QueueTravel.Forward
        pausedStartAttempt = start.attemptId
        skippedPastFailures.clear()
        val directive = start.directive(entry, shouldAutoPlay = false, resume = true)
        playback.pendingStart = directive.resumePosition
        return PlaybackQueueTransition(
            snapshot(),
            directive,
            transition.effects,
        )
    }

    /**
     * Terminal attempts retain media facts but have no engine target. Like Android after it
     * drops its active plan, Previous can still move back, but cannot restart the first entry.
     * A natural end held for preload is terminal too: never seek its outgoing item. A pending
     * seek affects this decision only; the observed position waits for SeekCompleted.
     */
    fun previousAction(
        playbackSessionId: PlaybackSessionId,
        pendingPosition: Duration? = null,
        sharedHasPrevious: Boolean = false,
    ): PlaybackPreviousAction {
        if (!acceptsCommand(playbackSessionId)) return PlaybackPreviousAction.None
        val session = playback.currentSession ?: return PlaybackPreviousAction.None
        val hasPrevious = if (sharing) sharedHasPrevious else {
            val state = snapshot()
            (state.currentIndex ?: -1) > 0 || state.repeatMode == QueueRepeatMode.All
        }
        if (!hasLiveAttempt()) return if (hasPrevious) PlaybackPreviousAction.Move else PlaybackPreviousAction.None
        val attempt = session.currentAttempt
        val position = pendingPosition ?: attempt.position ?: Duration.ZERO
        return when {
            attempt.seekability == PlaybackSeekability.Seekable &&
                (position > 3_000.milliseconds || !hasPrevious) -> PlaybackPreviousAction.Seek
            sharing && position > 3_000.milliseconds -> PlaybackPreviousAction.Replay
            hasPrevious -> PlaybackPreviousAction.Move
            else -> PlaybackPreviousAction.Replay
        }
    }

    private fun hasLiveAttempt(): Boolean = !endHeldForPreload &&
        when (playback.currentSession?.currentAttempt?.phase) {
            PlaybackAttemptPhase.Created, PlaybackAttemptPhase.Preparing, PlaybackAttemptPhase.Ready,
            PlaybackAttemptPhase.Progressing, PlaybackAttemptPhase.Buffering, PlaybackAttemptPhase.Paused -> true
            PlaybackAttemptPhase.Failed, PlaybackAttemptPhase.Stopped, PlaybackAttemptPhase.TornDown, null -> false
        }

    fun acceptsCommand(
        playbackSessionId: PlaybackSessionId,
        requiresSeekable: Boolean = false,
    ): Boolean {
        val session = playback.currentSession ?: return false
        return session.playbackSessionId == playbackSessionId &&
            (!requiresSeekable || (hasLiveAttempt() && session.currentAttempt.seekability == PlaybackSeekability.Seekable))
    }

    fun setShuffle(enabled: Boolean): PlaybackQueueTransition {
        val serverId = queues.activeServerId() ?: return emptyTransition()
        if (queues.load(serverId).station != null) return emptyTransition()
        skippedPastFailures.clear()
        autoplayGeneration++
        if (enabled) {
            // A shuffled queue says what plays after it; AutoPlay's own picks do not belong in it.
            removeUpcomingAutoplay(serverId)
            queues.enableShuffle(serverId, shuffleRandom)
        } else {
            queues.disableShuffle(serverId)
        }
        return editedTransition()
    }

    fun cycleRepeatMode(): PlaybackQueueTransition {
        val serverId = queues.activeServerId() ?: return emptyTransition()
        val state = queues.load(serverId)
        if (state.station != null) return emptyTransition()
        skippedPastFailures.clear()
        val next = when (state.repeatMode) {
            QueueRepeatMode.Off -> QueueRepeatMode.All
            QueueRepeatMode.All -> QueueRepeatMode.One
            QueueRepeatMode.One -> QueueRepeatMode.Off
        }
        queues.setRepeatMode(serverId, next)
        autoplayGeneration++
        // Repeat already says what plays after the queue, so AutoPlay's picks leave it.
        if (next != QueueRepeatMode.Off) removeUpcomingAutoplay(serverId)
        return editedTransition()
    }

    fun recordPlaybackEvent(event: PlaybackEngineEvent, awaitingRouteRecovery: Boolean = false): PlaybackQueueTransition {
        val wasCurrentAttempt = playback.currentSession?.currentAttempt?.attemptId == event.attemptId
        if (event is PlaybackEngineEvent.AdvancedToPreloaded ||
            (wasCurrentAttempt && event is PlaybackEngineEvent.EngineTornDown)
        ) rememberOwnEntry()
        val reduction = playback.recordPlaybackEvent(event)
        val accepted = reduction.disposition == PlaybackEventDisposition.AcceptedCurrentAttempt
        if (wasCurrentAttempt && accepted && event is PlaybackEngineEvent.EngineTornDown) {
            registeredPreload = null
            endHeldForPreload = false
            return PlaybackQueueTransition(snapshot(), null, reduction.effects)
        }
        // Only the current session's current attempt speaks for the entry the person reached. A
        // registered preload's attempt is accepted too, for its own session, and must never move
        // the queue: that entry has not been reached (§12.8).
        val forCurrentAttempt = accepted &&
            event.attemptId == playback.currentSession?.currentAttempt?.attemptId
        if (event is PlaybackEngineEvent.PlaybackProgressBegan && forCurrentAttempt) {
            failureChain.clear()
            // The server gave the chosen song, so a later loss is an ordinary one.
            askedUnavailableAttempt = null
        }
        if (forCurrentAttempt && event.attemptId == pausedStartAttempt &&
            (event is PlaybackEngineEvent.PlaybackProgressBegan || event is PlaybackEngineEvent.Resumed ||
                (event is PlaybackEngineEvent.InterruptionEnded && event.shouldResume))
        ) {
            pausedStartAttempt = null
        }
        if (forCurrentAttempt) {
            val error = when (event) {
                is PlaybackEngineEvent.FailedBeforeStart -> event.error
                is PlaybackEngineEvent.FailedAfterPartial -> event.error
                else -> null
            }
            if (error != null) {
                if (awaitingRouteRecovery && error.isRouteTransportFailure())
                    return PlaybackQueueTransition(snapshot(), null, reduction.effects)
                return afterFailure(event.attemptId, error, reduction.effects)
            }
        }
        if (event is PlaybackEngineEvent.AdvancedToPreloaded && accepted) {
            return completePreloadedAdvance(event, reduction.effects)
        }
        if (event is PlaybackEngineEvent.EndedNaturally && accepted &&
            event.attemptId == playback.currentSession?.currentAttempt?.attemptId
        ) {
            // Only the shared order knows the successor, including songs missing on this device.
            if (sharing) return PlaybackQueueTransition(snapshot(), null, reduction.effects)
            // A track played to its end: the queue is healthy, and a new pass begins (rule 3).
            skippedPastFailures.clear()
            if (preloadWillTakeOver()) {
                // The engine already holds the next entry and reports `AdvancedToPreloaded` when
                // it takes over. Starting the next entry here as well would issue a stop and a
                // fresh prepare for an item that is already playing -- the gap preload removes.
                // If the preload is discarded instead, `resumeHeldEnd` starts the next entry.
                endHeldForPreload = true
                return PlaybackQueueTransition(snapshot(), null, reduction.effects)
            }
            return advanceAfterNaturalCompletion(reduction.effects)
        }
        return PlaybackQueueTransition(snapshot(), null, reduction.effects)
    }

    /**
     * A failure of the entry the person reached (§12.12). The track's own failure moves the queue
     * one entry further in the direction that reached it -- a next-item advance, so the failed
     * entry's session ends and records no play -- unless the chain guard stops it. Anything else
     * leaves the failed session current for the owner to present, as before.
     */
    private fun afterFailure(
        attemptId: AttemptId,
        error: DomainError,
        effects: List<PlaybackCoreEffect>,
    ): PlaybackQueueTransition {
        val stop = PlaybackQueueTransition(snapshot(), null, effects)
        val owner = playbackFailureOwner(error)
        if (sharing || owner == PlaybackFailureOwner.NotAFailure) return stop
        val state = queues.loadActive() ?: return stop
        val failed = state.currentIndex?.let(state.entries::get) ?: return stop
        if (playback.currentSession?.queueEntryId != failed.queueEntryId) return stop
        // A request can be the first observation that this account went offline while the OS
        // still has a network. The owner updates eligibility before delivering Unreachable.
        // Continue over local files without charging absent remote songs as corrupt tracks. A song
        // the person chose while the server was already away stays, with its failure: starting a
        // different one would answer their tap with a song they did not pick.
        if (error == DomainError.Transport.Unreachable && attemptId != askedUnavailableAttempt &&
            !canPlayItem(failed.providerItemId)
        ) {
            val target = state.otherEntryIndex(travel) ?: return stop
            val paused = attemptId == pausedStartAttempt
            val continued = startAt(state, target, effects, travel = travel)
            if (paused) pausedStartAttempt = continued.startDirective?.attemptId
            return continued.copy(startDirective = continued.startDirective?.copy(shouldAutoPlay = !paused))
        }
        failureChain += failed.queueEntryId
        if (owner != PlaybackFailureOwner.Track) return stop
        if (failureChain.size >= if (state.station == null) MAX_CONSECUTIVE_FAILED_ENTRIES else MAX_CONSECUTIVE_FAILED_IN_STATION) return stop
        val target = state.otherEntryIndex(travel) ?: return stop
        if (state.entries[target].queueEntryId in failureChain) return stop
        // An entry already skipped past since the person last acted failed then too: one pass.
        if (state.entries[target].queueEntryId in skippedPastFailures) return stop
        val paused = attemptId == pausedStartAttempt
        skippedPastFailures += failed.queueEntryId
        val skipped = startAt(state, target, effects, travel = travel)
        if (paused) pausedStartAttempt = skipped.startDirective?.attemptId
        return skipped.copy(
            startDirective = skipped.startDirective?.copy(shouldAutoPlay = !paused),
            skippedAfterFailure = failed.queueEntryId,
        )
    }

    /**
     * Playback publishes one of these about twice a second; [PersistentQueueStore.loadActive]
     * reads the database only after a queue write.
     */
    fun snapshot(): PlaybackQueueSnapshot {
        val state = queues.loadActive()
            ?: return PlaybackQueueSnapshot(
                entries = emptyList(),
                currentIndex = null,
                repeatMode = QueueRepeatMode.Off,
                shuffleState = QueueShuffleState.Disabled,
                currentSession = playback.currentSession,
                canSkipPastCurrent = false,
                autoplayEnabled = autoplayEnabled,
                stopPoint = stopPoint,
            )
        return state.snapshot()
    }

    /**
     * Next or Previous. Stepping off either end of the queue (no repeat-all) finishes it: the
     * session is finalized, the entry stays selected, and its saved position is cleared after the
     * outgoing session's own write. The person moved on from that listen, so Play there replays
     * the entry from the start, as after any finished queue ([startCurrent]), and a relaunch does
     * not restore the position either.
     */
    private fun moveBy(
        delta: Int,
        shouldAutoPlay: Boolean,
        takesOverPreloaded: Boolean = false,
    ): PlaybackQueueTransition {
        skippedPastFailures.clear()
        val state = queues.loadActive() ?: return emptyTransition()
        val current = state.currentIndex ?: return emptyTransition()
        val direction = if (delta > 0) QueueTravel.Forward else QueueTravel.Backward
        val target = state.steppedIndex(direction)
            ?: state.awaitedIndex(direction)?.let { awaited ->
                return applyStartIntent(
                    startAt(state, awaited, travel = direction, allowUnavailableCurrent = true),
                    shouldAutoPlay,
                )
            }
            ?: return finishQueue(emptyList()).let { finished ->
                finished.copy(
                    effects = finished.effects +
                        PlaybackCoreEffect.ClearResumePosition(state.entries[current].providerItemId),
                )
            }
        if (takesOverPreloaded && shouldAutoPlay && direction == QueueTravel.Forward) {
            openPreload(state.entries[target])?.let { return takeOver(it) }
        }
        return applyStartIntent(startAt(state, target, travel = direction), shouldAutoPlay)
    }

    /** The registered preload when it is [entry]'s and the engine has reported nothing against it. */
    private fun openPreload(entry: QueueEntry): RegisteredPreload? = registeredPreload?.takeIf {
        val phase = playback.sessionSnapshot(it.start.playbackSessionId)?.currentAttempt?.phase
        it.queueEntryId == entry.queueEntryId && when (phase) {
            PlaybackAttemptPhase.Created, PlaybackAttemptPhase.Preparing, PlaybackAttemptPhase.Ready -> true
            else -> false
        }
    }

    /** Next onto the preload: the outgoing session ends as any skipped one does, and nothing starts. */
    private fun takeOver(preload: RegisteredPreload): PlaybackQueueTransition {
        val applied = playback.advanceToNext(preload.start)
        check(applied is PlaybackTransitionResult.Applied)
        finishedAwaitingAutoplayKey = null
        askedUnavailableAttempt = null
        return arriveAtPreload(preload, applied.effects).copy(takeOverAttemptId = preload.start.attemptId)
    }

    private fun applyStartIntent(started: PlaybackQueueTransition, shouldAutoPlay: Boolean): PlaybackQueueTransition {
        if (shouldAutoPlay) return started
        // A paused skip is a paused start: the mark makes a skip past its failure stay paused,
        // and the person's Play, or the engine's first progress, clears it.
        pausedStartAttempt = started.startDirective?.attemptId
        return started.copy(startDirective = started.startDirective?.copy(shouldAutoPlay = false))
    }

    /**
     * The entry one step from the current one in [direction], following the repeat mode exactly
     * as Next and Previous do: repeat-all wraps, and nothing else does. Null when there is none.
     * Under repeat-all a one-entry queue steps onto itself, which is what Next does there.
     */
    private fun QueueState.steppedIndex(direction: QueueTravel): Int? =
        steppedIndex(direction) { canPlayItem(it.providerItemId) }

    /**
     * Where a queue with nothing left on this device goes while its server is away: the entry
     * that plays next once the server answers, for the owner to hold and start then. Without it a
     * dropout of a few seconds ended the queue, and nothing brought the music back. Null when the
     * owner has no server to wait for, or the queue really ends here.
     */
    private fun QueueState.awaitedIndex(direction: QueueTravel): Int? =
        if (waitsForServer) steppedIndex(direction) { true } else null

    /** Where a natural end goes: what this device can play now, otherwise what it would wait for. */
    private fun QueueState.steppedOrAwaitedIndex(): Int? =
        steppedIndex(QueueTravel.Forward) ?: awaitedIndex(QueueTravel.Forward)

    private inline fun QueueState.steppedIndex(direction: QueueTravel, eligible: (QueueEntry) -> Boolean): Int? {
        val current = currentIndex ?: return null
        val delta = if (direction == QueueTravel.Forward) 1 else -1
        var target = current
        // Eligibility can change after the queue was saved (for example when going offline).
        // Walk at most one lap so an entirely unavailable repeat-all queue always terminates.
        repeat(entries.size) {
            target += delta
            if (target !in entries.indices) {
                if (repeatMode != QueueRepeatMode.All || entries.isEmpty()) return null
                target = if (delta > 0) 0 else entries.lastIndex
            }
            if (eligible(entries[target])) return target
        }
        return null
    }

    /**
     * The single Skip predicate (§12.12): the entry a skip in [direction] reaches, when it is a
     * DIFFERENT entry. Skip availability in every shell and every automatic skip ask this.
     */
    private fun QueueState.otherEntryIndex(direction: QueueTravel): Int? =
        steppedIndex(direction)?.takeIf { it != currentIndex }

    /**
     * The queue ran out. The session is finalized and the selection STAYS on the entry that just
     * finished (§14.3): the listener sees the last track, stopped, and Play replays it. Clearing
     * the selection here presented "Nothing is playing" at the end of every album, which throws
     * away the one thing the person was just looking at.
     */
    private fun finishQueue(priorEffects: List<PlaybackCoreEffect>): PlaybackQueueTransition {
        registeredPreload = null
        endHeldForPreload = false
        val finalization = playback.clearQueue()
        return PlaybackQueueTransition(snapshot(), null, priorEffects + finalization.effects)
    }

    /** Only the shared order can confirm that there is no handover or missing successor. */
    fun finishSharedQueue(attemptId: AttemptId): PlaybackQueueTransition {
        val session = playback.currentSession ?: return emptyTransition()
        if (!sharing || session.currentAttempt.attemptId != attemptId ||
            session.terminalOutcomes.lastOrNull() != PlaybackTerminalOutcome.EndedNaturally(attemptId)
        ) return emptyTransition()
        skippedPastFailures.clear()
        rememberOwnEntry()
        val finished = finishQueue(emptyList())
        if (stopPoint != null) {
            stopPoint = null
            return finished.copy(snapshot = snapshot(), stopPointReached = true)
        }
        finishedAwaitingAutoplayKey = queues.loadActive()?.autoplayKey()
        return finished.copy(snapshot = snapshot())
    }

    private fun upcomingEntry(state: QueueState, sharedNext: QueueEntryId? = null): QueueEntry? {
        val current = state.currentIndex ?: return null
        // A stop point owns this boundary: nothing hands over at it (§12.8).
        stopPoint?.let { if (state.stopsAfterCurrent(it)) return null }
        // Some listeners have no local copy of the shared successor.
        if (sharing) {
            val index = state.order.positions[sharedNext ?: return null] ?: return null
            return state.entries[index].takeIf { index != current && canPlayItem(it.providerItemId) }
        }
        if (state.repeatMode == QueueRepeatMode.One) return null
        return state.steppedIndex(QueueTravel.Forward)?.let(state.entries::get)
    }

    private fun preloadWillTakeOver(): Boolean {
        val preload = registeredPreload ?: return false
        val state = queues.loadActive() ?: return false
        return upcomingEntry(state, preload.queueEntryId)?.queueEntryId == preload.queueEntryId
    }

    private fun completePreloadedAdvance(
        event: PlaybackEngineEvent.AdvancedToPreloaded,
        effects: List<PlaybackCoreEffect>,
    ): PlaybackQueueTransition {
        // The engine handed over to the preloaded entry: the outgoing one played to its end, and
        // the contract does not promise an `EndedNaturally` first. A new pass begins (rule 3).
        skippedPastFailures.clear()
        return arriveAtPreload(registeredPreload?.takeIf { it.start.attemptId == event.newAttemptId }, effects)
    }

    /** The queue is at the preloaded entry, whether the song before it ended or was skipped. */
    private fun arriveAtPreload(
        preload: RegisteredPreload?,
        effects: List<PlaybackCoreEffect>,
    ): PlaybackQueueTransition {
        registeredPreload = null
        endHeldForPreload = false
        travel = QueueTravel.Forward
        pausedStartAttempt = null
        val state = queues.loadActive()
        if (preload == null || state == null) return PlaybackQueueTransition(snapshot(), null, effects)
        queues.setCurrentEntry(state.serverId, preload.queueEntryId)
        // The handover is a start from the top (§15.5): clear the item's saved position after
        // the outgoing session's own write, as beginSession does, so a relaunch cannot restore it.
        return PlaybackQueueTransition(
            snapshot(),
            null,
            effects + PlaybackCoreEffect.ClearResumePosition(preload.start.itemId),
        )
    }

    private fun discardRegisteredPreload(): AttemptId? {
        val preload = registeredPreload ?: return null
        registeredPreload = null
        playback.discardPreloaded(preload.start.attemptId)
        return preload.start.attemptId
    }

    /**
     * After any queue edit the preload may name an entry that no longer plays next. It is then
     * discarded here, and the transition tells the owner to remove it from the engine.
     */
    private fun editedTransition(): PlaybackQueueTransition {
        val discarded = if (registeredPreload != null && !preloadWillTakeOver()) {
            discardRegisteredPreload()
        } else {
            null
        }
        return resumeHeldEnd(discarded) ?: emptyTransition().copy(discardedPreloadAttemptId = discarded)
    }

    /** Starts the entry after a held natural end, once its preload is gone. */
    private fun resumeHeldEnd(discarded: AttemptId?): PlaybackQueueTransition? {
        if (discarded == null || !endHeldForPreload) return null
        endHeldForPreload = false
        return advanceAfterNaturalCompletion(emptyList()).copy(discardedPreloadAttemptId = discarded)
    }

    private fun advanceAfterNaturalCompletion(
        terminalEffects: List<PlaybackCoreEffect>,
    ): PlaybackQueueTransition {
        val state = queues.loadActive() ?: return emptyTransition(terminalEffects)
        val current = state.currentIndex ?: return emptyTransition(terminalEffects)
        val point = stopPoint
        if (point != null && state.stopsAfterCurrent(point)) {
            // The sleep timer stops here. The entry that would have played next is selected,
            // paused, so Play carries on from it; with nothing after it the queue finishes.
            stopPoint = null
            val target = when (point) {
                PlaybackStopPoint.EndOfCurrentEntry -> state.otherEntryIndex(QueueTravel.Forward)
                PlaybackStopPoint.EndOfQueue -> state.steppedIndex(QueueTravel.Forward)?.takeIf {
                    it > current && state.repeatMode != QueueRepeatMode.One
                }
            }
            val stopped = if (target == null) {
                finishQueue(terminalEffects)
            } else {
                val started = startAt(state, target, terminalEffects)
                pausedStartAttempt = started.startDirective?.attemptId
                started.copy(startDirective = started.startDirective?.copy(shouldAutoPlay = false))
            }
            return stopped.copy(stopPointReached = true)
        }
        if (state.repeatMode == QueueRepeatMode.One) {
            val entry = state.entries[current]
            if (!canPlayItem(entry.providerItemId) && !waitsForServer) return finishQueue(terminalEffects)
            val start = newStart(entry)
            val transition = playback.repeatOne(start.playbackSessionId, start.attemptId)
            check(transition is PlaybackTransitionResult.Applied)
            travel = QueueTravel.Forward
            pausedStartAttempt = null
            return PlaybackQueueTransition(
                state.snapshot(),
                start.directive(entry),
                terminalEffects + transition.effects,
            )
        }
        state.steppedIndex(QueueTravel.Forward)?.let { nextIndex ->
            return startAt(state, nextIndex, terminalEffects)
        }
        state.awaitedIndex(QueueTravel.Forward)?.let { nextIndex ->
            return startAt(state, nextIndex, terminalEffects, allowUnavailableCurrent = true)
        }
        // AutoPlay was asked for more and has not answered yet: its first entry starts on arrival.
        val outstanding = takenAutoplayKey?.takeIf { it != answeredAutoplayKey }
        finishedAwaitingAutoplayKey = if (state.station != null) {
            // A station never means to end: offline, its request may not have gone out yet, and
            // its page starts playing whenever it arrives. Clear, replace or a new start cancel that.
            state.autoplayKey()?.takeIf { it != answeredAutoplayKey }
        } else {
            outstanding?.takeIf { state.autoplayKey() == it }
        }
        return finishQueue(terminalEffects)
    }

    /** Whether [point] stops playback at the end of the current entry. */
    private fun QueueState.stopsAfterCurrent(point: PlaybackStopPoint): Boolean = when (point) {
        PlaybackStopPoint.EndOfCurrentEntry -> true
        PlaybackStopPoint.EndOfQueue -> {
            val next = steppedOrAwaitedIndex()
            repeatMode == QueueRepeatMode.One || next == null || next <= (currentIndex ?: -1) ||
                entries[next].addedBy == QueueAddedBy.Autoplay
        }
    }

    /**
     * How long the current entry overlaps the next at their boundary. Zero -- gapless -- when
     * crossfade is off, when nothing different follows, when a stop point owns the boundary, for
     * a track too short to overlap, and between two entries of one album: OpenSubsonic does not
     * say which albums are gapless, so an album played through keeps every join it was mastered
     * with.
     */
    private fun QueueState.crossfadeIntoNext(): Duration {
        if (crossfade == Duration.ZERO) return Duration.ZERO
        val current = currentIndex?.let(entries::get) ?: return Duration.ZERO
        val next = upcomingEntry(this) ?: return Duration.ZERO
        if (next.queueEntryId == current.queueEntryId) return Duration.ZERO
        if (sameAlbum(current, next)) return Duration.ZERO
        // The decoder's current duration supersedes server metadata. With neither, wait until
        // the engine reports a duration before scheduling an overlap against an unknown end.
        val duration = playback.currentSession?.takeIf { it.queueEntryId == current.queueEntryId }
            ?.currentAttempt?.duration?.takeIf { it > Duration.ZERO }
            ?: current.duration?.takeIf { it > Duration.ZERO }
            ?: return Duration.ZERO
        if (duration < crossfade * PlaybackCrossfade.MINIMUM_TRACK_MULTIPLE) {
            return Duration.ZERO
        }
        val nextDuration = next.duration?.takeIf { it > Duration.ZERO }
        if (nextDuration != null && nextDuration < crossfade * PlaybackCrossfade.MINIMUM_TRACK_MULTIPLE) {
            return Duration.ZERO
        }
        return crossfade
    }

    private fun sameAlbum(a: QueueEntry, b: QueueEntry): Boolean {
        val albumA = a.albumRawId
        val albumB = b.albumRawId
        if (albumA != null && albumB != null) return albumA == albumB
        return a.sourceContext.kind == QueueSourceKind.Album &&
            a.sourceContext.sourceId != null &&
            a.sourceContext.sourceId == b.sourceContext.sourceId
    }

    private fun startAt(
        state: QueueState,
        index: Int,
        priorEffects: List<PlaybackCoreEffect> = emptyList(),
        travel: QueueTravel = QueueTravel.Forward,
        resume: Boolean = false,
        allowUnavailableCurrent: Boolean = false,
    ): PlaybackQueueTransition {
        val entry = state.entries[index]
        if (!allowUnavailableCurrent && !canPlayItem(entry.providerItemId)) return emptyTransition(priorEffects)
        queues.setCurrentEntry(state.serverId, entry.queueEntryId) ?: return emptyTransition(priorEffects)
        val transition = beginSession(entry, replacingQueue = false, travel = travel, resume = resume,
            allowUnavailableCurrent = allowUnavailableCurrent)
        return transition.copy(effects = priorEffects + transition.effects)
    }

    /**
     * Only [resume] picks up the listen the saved position belongs to (§15.5). Every other start --
     * Play on an album, playlist or track, Next, Previous, an Up Next tap, an automatic advance --
     * plays the item from the top and clears its saved position, after the outgoing session's
     * own write, so a relaunch before the new session saves anything cannot restore the old one.
     */
    private fun beginSession(
        entry: QueueEntry,
        replacingQueue: Boolean,
        travel: QueueTravel = QueueTravel.Forward,
        resume: Boolean = false,
        allowUnavailableCurrent: Boolean = false,
    ): PlaybackQueueTransition {
        if (!allowUnavailableCurrent && !canPlayItem(entry.providerItemId)) return emptyTransition()
        rememberOwnEntry()
        // Anything but Previous reaches the entry going forward, and so does an automatic skip
        // that did not start from a Previous (§12.12).
        this.travel = travel
        pausedStartAttempt = null
        // Every start here is a fresh one, and the owner's stop removes the engine's preloaded
        // item with it. (Next onto an open preload does not come here: [takeOver].) advanceToNext
        // and replaceQueue discard every registered preload in the state machine, and engine
        // teardown clears it as well; discarding here keeps the controller's own field in step.
        registeredPreload?.let { playback.discardPreloaded(it.start.attemptId) }
        registeredPreload = null
        endHeldForPreload = false
        finishedAwaitingAutoplayKey = null
        val start = newStart(entry)
        askedUnavailableAttempt = start.attemptId.takeIf { !canPlayItem(entry.providerItemId) }
        val coreTransition = when {
            playback.currentSession == null -> playback.startPlaying(start)
            replacingQueue -> playback.replaceQueue(start)
            else -> playback.advanceToNext(start)
        }
        check(coreTransition is PlaybackTransitionResult.Applied)
        val directive = start.directive(entry, resume = resume)
        playback.pendingStart = directive.resumePosition
        return PlaybackQueueTransition(
            snapshot(),
            directive,
            if (resume) {
                coreTransition.effects
            } else {
                coreTransition.effects + PlaybackCoreEffect.ClearResumePosition(entry.providerItemId)
            },
        )
    }

    private fun newStart(entry: QueueEntry): PlaybackSessionStart = PlaybackSessionStart(
        queueEntryId = entry.queueEntryId,
        playbackSessionId = PlaybackSessionId(identities.next("session")),
        attemptId = AttemptId(identities.next("attempt")),
        itemId = entry.providerItemId,
        initialDuration = entry.duration,
        playlistContextId = entry.sourceContext.sourceId
            .takeIf { entry.sourceContext.kind == QueueSourceKind.Playlist },
    )

    /** A start plays from the top unless it [resume]s the listen its saved position belongs to. */
    private fun PlaybackSessionStart.directive(
        entry: QueueEntry,
        shouldAutoPlay: Boolean = true,
        resume: Boolean = false,
    ) = PlaybackQueueStartDirective(
        queueEntryId = queueEntryId,
        playbackSessionId = playbackSessionId,
        attemptId = attemptId,
        itemId = itemId,
        duration = initialDuration,
        resumePosition = if (resume && !sharing) resumePositions.restore(entry.providerItemId) else null,
        shouldAutoPlay = shouldAutoPlay,
    )

    private fun nextQueueEntryId(): QueueEntryId =
        QueueEntryId(identities.next("queue-entry"))

    private class EntrySnapshots(val of: List<QueueEntry>, val snapshots: List<PlaybackQueueEntrySnapshot>)

    @Volatile
    private var entrySnapshots: EntrySnapshots? = null

    /**
     * The same list object for as long as the queue is the same one. Every position report makes a
     * snapshot, about twice a second, and a queue may hold thousands of entries: the shells compare
     * the object and copy nothing that did not change.
     */
    private fun entrySnapshots(entries: List<QueueEntry>): List<PlaybackQueueEntrySnapshot> {
        entrySnapshots?.takeIf { it.of === entries }?.let { return it.snapshots }
        val snapshots = entries.map {
            PlaybackQueueEntrySnapshot(
                it.queueEntryId,
                it.providerItemId,
                it.sourceContext.displayName,
                it.sourceContext.kind,
                it.sourceContext.sourceId?.rawId,
                isAutoplay = it.addedBy == QueueAddedBy.Autoplay,
            )
        }
        entrySnapshots = EntrySnapshots(entries, snapshots)
        return snapshots
    }

    private fun QueueState.snapshot() = PlaybackQueueSnapshot(
        entries = entrySnapshots(entries),
        currentIndex = currentIndex,
        repeatMode = repeatMode,
        shuffleState = shuffleState,
        currentSession = playback.currentSession,
        canSkipPastCurrent = otherEntryIndex(QueueTravel.Forward) != null,
        autoplayEnabled = autoplayEnabled,
        autoplayActive = autoplayIsActive(),
        awaitingAutoplay = station == null && finishedAwaitingAutoplayKey != null && finishedAwaitingAutoplayKey == autoplayKey(),
        stopPoint = stopPoint,
        crossfadeIntoNext = crossfadeIntoNext(),
        station = station,
    )

    private fun emptyTransition(
        effects: List<PlaybackCoreEffect> = emptyList(),
    ) = PlaybackQueueTransition(snapshot(), null, effects)

    private companion object {
        /**
         * Five entries failing in a row with nothing progressing between them says more about
         * the server than about the tracks, and each automatic skip costs a request (§12.12).
         */
        const val MAX_CONSECUTIVE_FAILED_ENTRIES = 5

        /**
         * A station's songs can all be from one streaming service that has just gone. The server gives the
         * next page without it, so the queue passes what it already holds: a page and what was left of the last.
         */
        const val MAX_CONSECUTIVE_FAILED_IN_STATION = 40

        /** AutoPlay asks for more when fewer entries than this follow the current one. */
        const val AUTOPLAY_LOW_WATER = 2

        /** How many tracks one AutoPlay request asks for. */
        const val AUTOPLAY_BATCH = 10

        /** A station asks for its next page when fewer songs than this follow the current one. */
        const val STATION_LOW_WATER = 10

        /** How many songs a station page asks for. */
        const val STATION_PAGE = 25

        /** Pages in a row with nothing this device can play before a station gives up. */
        const val MAX_EMPTY_STATION_PAGES = 3

        /** The source name AutoPlay entries carry; shells present their own localized label. */
        const val AUTOPLAY_SOURCE_NAME = "AutoPlay"
    }
}
