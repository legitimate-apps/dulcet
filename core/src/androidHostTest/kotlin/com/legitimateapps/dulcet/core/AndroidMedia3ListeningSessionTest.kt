package com.legitimateapps.dulcet.core

import android.content.Context
import android.os.Looper
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidMedia3ListeningSessionTest {
    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        RuntimeEnvironment.getApplication().getSharedPreferences("listening-session", Context.MODE_PRIVATE).edit().clear().commit()
    }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun timedSleepFadesOnElapsedTimeCancelRestoresGainAndDeadlinePauses() {
        Fixture().use { f ->
            f.play("one", "two")
            f.controller.setSleepTimer(SleepTimerChoice.Minutes15)
            ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(895_000))
            f.controller.tickSleepTimer()
            assertEquals(5_000L, f.controller.state.value.sleepRemainingMilliseconds)
            assertEquals(0.5f, f.probe.volume)
            assertTrue(f.controller.state.value.playWhenReady)
            f.controller.setSleepTimer(null)
            assertEquals(1f, f.probe.volume)
            ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(20))
            f.controller.tickSleepTimer()
            assertTrue(f.controller.state.value.playWhenReady, "Cancellation must prevent the old deadline pausing")
            f.controller.setSleepTimer(SleepTimerChoice.Minutes30)
            ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(30))
            f.controller.tickSleepTimer()
            assertFalse(f.controller.state.value.playWhenReady)
            assertFalse(f.probe.requested)
            assertNull(f.controller.state.value.sleepTimer)
            assertEquals(1f, f.probe.volume, "Deadline restores gain for a later Play")
        }
    }

    @Test fun endOfTrackSelectsTheNextEntryPausedAndCancelAllowsItsNaturalAdvance() {
        Fixture().use { f ->
            f.play("one", "two")
            f.controller.setSleepTimer(SleepTimerChoice.EndOfTrack)
            f.end()
            assertEquals(1, f.controller.state.value.currentIndex)
            assertFalse(f.controller.state.value.playWhenReady)
            assertNull(f.controller.state.value.sleepTimer)
            f.play("one", "two")
            f.controller.setSleepTimer(SleepTimerChoice.EndOfTrack)
            f.controller.setSleepTimer(null)
            f.end()
            assertEquals(1, f.controller.state.value.currentIndex)
            assertTrue(f.controller.state.value.playWhenReady)
        }
    }

    @Test fun endOfTrackEditSpendsAHeldNaturalEndBeforeStartingTheSuccessor() {
        Fixture().use { f ->
            f.controller.setAutoplay(false)
            f.play("one", "two")
            // Hold the natural end in the real queue core. The edit below, rather than an
            // engine callback, must spend the stop point and deliver its paused directive.
            val field = AndroidPlaybackController::class.java.getDeclaredField("queue").apply { isAccessible = true }
            val queue = field.get(f.controller) as PlaybackQueueController
            val session = assertNotNull(queue.snapshot().currentSession)
            assertNotNull(queue.preloadNext(session.playbackSessionId).preloadDirective)
            val attempt = assertNotNull(session.currentAttempt).attemptId
            assertNull(queue.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(attempt, 40.seconds)).startDirective)
            assertEquals(0, queue.snapshot().currentIndex, "Control: end is held for the registered preload")
            f.controller.setSleepTimer(SleepTimerChoice.EndOfTrack)
            assertEquals(1, f.controller.state.value.currentIndex)
            assertNull(f.controller.state.value.sleepTimer, "The edit spent the stop point")
            assertFalse(f.controller.state.value.playWhenReady)
            assertFalse(f.probe.requested, "A paused successor must not receive Play")
        }
    }

    @Test fun endOfQueuePlaysUserEntriesThenStopsBeforeAutoplay() {
        Fixture(candidates = { _, _, _ -> listOf(track("auto")) }).use { f ->
            f.play("one", "two")
            assertTrue(f.controller.state.value.queue.any { it.isAutoplay }, "Control: the server supplied AutoPlay")
            f.controller.setSleepTimer(SleepTimerChoice.EndOfQueue)
            f.end()
            assertEquals("two", f.controller.state.value.queue[f.controller.state.value.currentIndex!!].track.rawId)
            assertTrue(f.controller.state.value.playWhenReady)
            f.end()
            assertFalse(f.controller.state.value.playWhenReady)
            assertNull(f.controller.state.value.sleepTimer)
            assertTrue(f.prepared.none { it.itemId.rawId == "auto" && f.probe.requested })
        }
    }

    @Test fun autoplayAnswersOnceAndUserAdditionsStayBeforeItsSectionThenOffRemovesIt() {
        var calls = 0
        val answer = CompletableDeferred<List<AndroidTrack>>()
        Fixture(candidates = { _, excluded, _ ->
            calls++
            assertTrue("one" in excluded)
            answer.await()
        }).use { f ->
            f.play("one")
            assertEquals(1, calls)
            repeat(5) { f.controller.rememberTracks(listOf(track("known$it"))) }
            assertEquals(1, calls, "Repeated publications cannot issue a request twice")
            answer.complete(listOf(track("auto")))
            f.controller.addToQueue(listOf(track("user")), AndroidQueueInsertion.AddToQueue, AndroidQueueSource.Search, "Search")
            assertEquals(listOf("one", "user", "auto"), f.controller.state.value.queue.map { it.track.rawId })
            assertEquals(listOf(false, false, true), f.controller.state.value.queue.map { it.isAutoplay })
            f.controller.setAutoplay(false)
            assertEquals(listOf("one", "user"), f.controller.state.value.queue.map { it.track.rawId })
            assertFalse(f.controller.state.value.autoplayEnabled)
        }
        Fixture().use { f -> assertFalse(f.controller.state.value.autoplayEnabled, "Device preference survives recreation") }
    }

    @Test fun transientAutoplayFailureRetriesAfterQuietTimeInsteadOfConsumingTheTail() {
        var calls = 0
        Fixture(candidates = { _, _, _ ->
            calls++
            if (calls == 1) throw LibraryRequestFailure(DomainError.Transport.Timeout)
            listOf(track("recovered"), track("tail"))
        }).use { f ->
            f.play("one")
            assertEquals(1, calls)
            f.awaitAutoplay { !shadowOf(Looper.getMainLooper()).nextScheduledTaskTime.isZero }
            repeat(3) { f.controller.rememberTracks(listOf(track("known$it"))) }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(4_999))
            assertEquals(1, calls, "Publication and timers must respect retry quiet time")
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
            assertEquals(2, calls, "The same queue tail can recover without a user edit")
            assertEquals(listOf("one", "recovered", "tail"), f.controller.state.value.queue.map { it.track.rawId })
        }
    }

    @Test fun busyAutoplayHonorsRetryAfterBeforeRetryingTheQueueTail() {
        var calls = 0
        Fixture(candidates = { _, _, _ ->
            calls++
            if (calls == 1) throw LibraryRequestFailure(DomainError.Server.Busy(17.seconds))
            listOf(track("recovered"), track("tail"))
        }).use { f ->
            f.play("one")
            assertTrue(f.controller.refreshAccount(PlaybackEndpointAccount("provider", "http://127.0.0.1:4533", "fixture", "new-password", true)))
            assertEquals(1, calls, "Refreshing the same server cannot bypass its quiet period")
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16_999))
            assertEquals(1, calls)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
            assertEquals(2, calls)
            assertEquals(listOf("one", "recovered", "tail"), f.controller.state.value.queue.map { it.track.rawId })
        }
    }

    @Test fun cancelledAutoplayRetriesTheSameTail() {
        var calls = 0
        Fixture(candidates = { _, _, _ ->
            calls++
            if (calls == 1) throw CancellationException("fixture cancelled request")
            listOf(track("new"), track("tail"))
        }).use { f ->
            f.play("one")
            assertEquals(1, calls)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
            assertEquals(2, calls)
            assertEquals(listOf("one", "new", "tail"), f.controller.state.value.queue.map { it.track.rawId })
        }
    }

    @Test fun cancelledOldCredentialsCannotChangeANewerAutoplayRetryDeadline() {
        lateinit var oldReply: kotlin.coroutines.Continuation<List<AndroidTrack>>
        var calls = 0
        Fixture(candidates = { _, _, _ ->
            when (++calls) {
                1 -> kotlin.coroutines.suspendCoroutine { oldReply = it }
                2 -> throw LibraryRequestFailure(DomainError.Transport.Timeout)
                else -> listOf(track("recovered"), track("tail"))
            }
        }).use { f ->
            f.play("one")
            assertEquals(1, calls)
            assertTrue(f.controller.refreshAccount(PlaybackEndpointAccount("provider", "http://127.0.0.1:4533", "fixture", "new-password", true)))
            assertEquals(2, calls, "New credentials own the second request")
            oldReply.resumeWith(Result.failure(LibraryRequestFailure(DomainError.Auth.InvalidCredentials)))
            f.awaitAutoplay { !shadowOf(Looper.getMainLooper()).nextScheduledTaskTime.isZero }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
            assertEquals(3, calls, "An old refusal cannot postpone the replacement's retry")
            assertEquals(listOf("one", "recovered", "tail"), f.controller.state.value.queue.map { it.track.rawId })
        }
    }

    @Test fun autoplayWaitingOfflineResumesOnConnectivityWithoutAPlayerEvent() {
        var calls = 0
        Fixture(candidates = { _, _, _ -> calls++; listOf(track("auto"), track("tail")) }).use { f ->
            f.controller.setAutoplay(false)
            f.play("one")
            assertEquals(listOf("one"), f.controller.state.value.queue.map { it.track.rawId }, "Control: a queue is already selected")
            f.controller.setNetworkAvailable(false)
            f.controller.setAutoplay(true)
            assertEquals(0, calls)
            f.controller.setNetworkAvailable(true)
            f.awaitAutoplay { calls >= 1 }
            assertEquals(1, calls, "Connectivity itself services the waiting request")
            assertEquals(listOf("one", "auto", "tail"), f.controller.state.value.queue.map { it.track.rawId })
        }
    }

    @Test fun selectedSongAdapterPersistsAlbumAndDurationFromTheWire() {
        Fixture().use { f ->
            f.controller.setAutoplay(false)
            f.controller.playSong("provider", "selected", "Selected")
            val entry = PersistentQueueStore(f.store.database).load(ServerId("provider")).entries.single()
            assertEquals("album:wire", entry.albumRawId)
            assertEquals(40.seconds, entry.duration)
        }
    }

    @Test fun selectedSongAdapterKeepsAlreadyKnownAlbumAndDuration() {
        Fixture().use { f ->
            f.controller.setAutoplay(false)
            f.controller.rememberTracks(listOf(track("selected").copy(albumRawId = "album:known")))
            f.controller.playSong("provider", "selected", "Selected")
            val entry = PersistentQueueStore(f.store.database).load(ServerId("provider")).entries.single()
            assertEquals("album:known", entry.albumRawId)
            assertEquals(40.seconds, entry.duration)
        }
    }

    @Test fun confirmationsFollowAppliedEditsAndEmptyPlayerOnlyStartsPlayback() {
        Fixture().use { f ->
            f.controller.setAutoplay(false)
            assertTrue(f.controller.addToQueue(listOf(track("one")), AndroidQueueInsertion.PlayNext, AndroidQueueSource.Search, "Search"))
            assertNull(f.controller.state.value.queueConfirmation)
            for (insertion in AndroidQueueInsertion.entries) {
                assertTrue(f.controller.addToQueue(listOf(track(insertion.name)), insertion, AndroidQueueSource.Search, "Search"))
                val notice = assertNotNull(f.controller.state.value.queueConfirmation)
                assertEquals(insertion, notice.insertion)
                assertTrue(f.controller.state.value.queue.any { it.track.rawId == insertion.name })
                assertTrue(f.controller.dismissQueueConfirmation(notice.sequence))
                assertFalse(f.controller.dismissQueueConfirmation(notice.sequence), "Only one foreground surface claims it")
            }
            f.controller.addToQueue(listOf(track("old notice")), AndroidQueueInsertion.AddToQueue, AndroidQueueSource.Search, "Search")
            assertNotNull(f.controller.state.value.queueConfirmation)
            f.play("replacement")
            assertNull(f.controller.state.value.queueConfirmation, "A new queue must not announce the superseded edit")
            f.controller.addToQueue(listOf(track("stopped notice")), AndroidQueueInsertion.AddToQueue, AndroidQueueSource.Search, "Search")
            assertNotNull(f.controller.state.value.queueConfirmation)
            f.controller.stop()
            assertNull(f.controller.state.value.queueConfirmation)
        }
    }

    @Test fun crossfadePreferencePersistsAndSameAlbumKeepsTheExistingBoundary() {
        Fixture().use { f ->
            f.controller.setAutoplay(false)
            f.controller.setCrossfade(5)
            f.controller.playQueue(listOf(track("one").copy(albumRawId = "album"), track("two").copy(albumRawId = "album")),
                0, AndroidQueueSource.Search, "Search")
            f.progress(35)
            assertEquals(listOf("one"), f.prepared.map { it.itemId.rawId }, "Same-album zero boundary must not preload or end early")
            f.end()
            assertEquals(listOf("one", "two"), f.prepared.map { it.itemId.rawId })
        }
        Fixture().use { f -> assertEquals(5, f.controller.state.value.crossfadeSeconds) }
    }

    @Test fun controllerRegistersAndPromotesOverlapThenAnIncomingFailureReleasesTheTail() {
        val incoming = PlayerProbe()
        Fixture(overlap = incoming).use { f ->
            f.controller.setAutoplay(false)
            f.controller.setCrossfade(5)
            f.play("one", "two")
            assertEquals(listOf("one"), f.prepared.map { it.itemId.rawId }, "Preload waits for progressing media time")
            incoming.state = androidx.media3.common.Player.STATE_READY
            f.progress(35)
            assertEquals(listOf("one", "two"), f.prepared.map { it.itemId.rawId })
            assertEquals(1, f.controller.state.value.currentIndex)
            assertEquals("Song two", f.controller.state.value.title)
            assertTrue(incoming.requested && f.probe.requested)
            assertNull(f.probe.listener, "Outgoing tail is detached at promotion")
            incoming.fail(androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            assertTrue(f.probe.released, "An incoming failure cannot leave the old tail playing")
            assertFalse(f.controller.state.value.playWhenReady)
        }
    }

    @Test fun nextPreloadWaitsForTheOutgoingTailSoThreeTracksUseAtMostTwoPlayers() {
        val incoming = mutableListOf<PlayerProbe>()
        Fixture(overlapFactory = { PlayerProbe().apply { state = androidx.media3.common.Player.STATE_READY }
            .also { incoming += it }.player }).use { f ->
            f.controller.setAutoplay(false)
            f.controller.setCrossfade(5)
            f.play("one", "two", "three")
            f.progress(35)
            assertEquals(1, f.controller.state.value.currentIndex)
            repeat(8) { incoming.first().position += 500; shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500)) }
            assertEquals(listOf("one", "two"), f.prepared.map { it.itemId.rawId }, "No third stream while the tail is active")
            assertEquals(2, (listOf(f.probe) + incoming).count { !it.released })
            repeat(3) { incoming.first().position += 500; shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500)) }
            assertTrue(f.probe.released)
            assertEquals(listOf("one", "two", "three"), f.prepared.map { it.itemId.rawId })
            assertEquals(2, (listOf(f.probe) + incoming).count { !it.released })
        }
    }

    @Test fun restoringCrossfadeAfterOffOrCancelledStopPointRepreloadsTheBoundary() {
        val incoming = mutableListOf<PlayerProbe>()
        Fixture(overlapFactory = { PlayerProbe().also { incoming += it }.player }).use { f ->
            f.controller.setAutoplay(false)
            f.controller.setCrossfade(5)
            f.play("one", "two")
            f.progress(1)
            assertEquals(1, incoming.size)
            f.controller.setCrossfade(0)
            assertTrue(incoming.single().released)
            f.controller.setCrossfade(5)
            assertEquals(2, incoming.size, "Off then On restores the core-approved boundary")
            f.controller.setSleepTimer(SleepTimerChoice.EndOfTrack)
            assertTrue(incoming.last().released)
            f.controller.setSleepTimer(null)
            assertEquals(3, incoming.size, "Cancelling a stop point restores overlap")
            assertEquals(listOf("one", "two", "two", "two"), f.prepared.map { it.itemId.rawId })
            assertEquals(0, f.controller.state.value.currentIndex)
        }
    }

    @Test fun mediaSessionBridgeFollowsTheIncomingPlayersMetadataAndIntent() {
        val context = RuntimeEnvironment.getApplication()
        val outgoing = androidx.media3.exoplayer.ExoPlayer.Builder(context).build()
        val incoming = androidx.media3.exoplayer.ExoPlayer.Builder(context).build()
        val bridge = AndroidSwitchingSessionPlayer(outgoing)
        try {
            outgoing.setMediaItem(androidx.media3.common.MediaItem.Builder().setMediaId("outgoing").setUri("dulcet://fixture/outgoing").build())
            incoming.setMediaItem(androidx.media3.common.MediaItem.Builder().setMediaId("incoming").setUri("dulcet://fixture/incoming").build())
            incoming.playWhenReady = true
            bridge.switchTo(incoming)
            assertEquals("incoming", bridge.currentMediaItem?.mediaId)
            assertTrue(bridge.playWhenReady)
            bridge.pause()
            assertFalse(incoming.playWhenReady)
            assertFalse(outgoing.playWhenReady)
        } finally { bridge.release(); outgoing.release() }
    }

    private class Fixture(val overlap: PlayerProbe? = null, val overlapFactory: (() -> androidx.media3.common.Player)? = null, val candidates: suspend (String, Set<String>, Int) -> List<AndroidTrack> = { _, _, _ -> emptyList() }) : AutoCloseable {
        val probe = PlayerProbe()
        val prepared = mutableListOf<RemotePlaybackWirePlan>()
        private val context = RuntimeEnvironment.getApplication()
        private val name = "listening-${java.util.UUID.randomUUID()}.db"
        val store = DulcetDatabaseStore.open(DulcetDriverFactory(context, name).createDriver())
        val controller = AndroidPlaybackController(context, PlaybackEndpointAccount("provider", "http://127.0.0.1:4533", "fixture", "fixture", true),
            AndroidPlaybackControllerBoundaries(store, probe.player, { prepared += it }, { id -> song(id) },
                resolve = { r -> PlaybackResolutionResult.Resolved(RemotePlaybackWirePlan(r.playbackSessionId, r.attemptId,
                    r.itemId, PlaybackDeliveryPath.Legacy, PlaybackDeliveryProtocol.HttpProgressive, AudioContainer.Wav,
                    PlaybackWireTranscodeDecision.LegacyHint(null, null), endpoint = "stream", parameters = mapOf("id" to r.itemId.rawId), resolutionRequest = r)) },
                enqueueDelivery = {}, overlapPlayer = overlapFactory ?: overlap?.let { { it.player } }, autoplayCandidates = candidates))
        fun play(vararg ids: String) { controller.playQueue(ids.map(::track), 0, AndroidQueueSource.Search, "Search") }
        fun end() { probe.position = 40_000; probe.state = androidx.media3.common.Player.STATE_ENDED; probe.events() }
        fun progress(seconds: Int) {
            probe.position = 0; probe.state = androidx.media3.common.Player.STATE_READY; probe.events()
            repeat(seconds * 2) { probe.position += 500; shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500)) }
        }
        fun awaitAutoplay(timeoutMillis: Long = 5_000, done: () -> Boolean = { true }) {
            val field = AndroidPlaybackController::class.java.getDeclaredField("autoplayJob").apply { isAccessible = true }
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (System.nanoTime() < deadline) {
                val active = field.get(controller) as? Job
                shadowOf(Looper.getMainLooper()).idle()
                if (active == null && (field.get(controller) as? Job) == null && done()) return
                Thread.sleep(10)
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
        override fun close() { controller.close(); store.close(); context.deleteDatabase(name) }
    }
    companion object {
        private fun track(id: String) = AndroidTrack("provider", id, "Song $id", durationMilliseconds = 40_000)
        private fun song(id: String) = AuthenticatedEndpointResponse(200,
            """{"subsonic-response":{"status":"ok","song":{"id":"$id","title":"Song $id","albumId":"album:wire","duration":40,"suffix":"wav"}}}""".toByteArray(),
            "<redacted-url>", AuthenticatedEndpointResponseHeaders("application/json", null, null, null, null),
            RequestTrace.observed("getSong", "GET", "<redacted-url>", AuthenticationLocation.None,
                emptySet(), emptySet(), emptySet(), AccountConnectionContract.protocolVersion, null))
    }
}
