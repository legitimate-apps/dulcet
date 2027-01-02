package com.legitimateapps.dulcet.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ApplePlaybackQueueFacadeTest {
    @Test
    fun facadeCopiesCoreQueueAndOpaqueIdentitiesIntoClosedDtos() {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        var identity = 0
        val client = ApplePlaybackQueueClient(
            PlaybackQueueController(
                queues = PersistentQueueStore(database),
                resumePositions = PersistentResumePositionStore(database),
                identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
            ),
        )

        val transition = client.replaceAndStart(
            ApplePlaybackQueueRequestDto(
                items = listOf(
                    ApplePlaybackQueueItemDto("server", "track-a", 180.seconds.inWholeMilliseconds),
                    ApplePlaybackQueueItemDto("server", "track-b", 200.seconds.inWholeMilliseconds),
                ),
                sourceKind = "album",
                sourceRawId = "album-a",
                sourceDisplayName = "Album A",
                startIndex = 1,
                shuffle = false,
            ),
        )

        assertNull(transition.errorKind)
        assertEquals(listOf("track-a", "track-b"), transition.snapshot?.entries?.map { it.rawId })
        assertEquals(listOf("Album A", "Album A"), transition.snapshot?.entries?.map {
            it.sourceDisplayName
        })
        assertEquals(listOf("album", "album"), transition.snapshot?.entries?.map { it.sourceKind })
        assertEquals(listOf("album-a", "album-a"), transition.snapshot?.entries?.map { it.sourceRawId })
        assertEquals(1, transition.snapshot?.currentIndex)
        assertEquals("track-b", transition.startDirective?.rawId)
        assertEquals("session:2", transition.startDirective?.playbackSessionId)
        assertEquals("attempt:3", transition.startDirective?.attemptId)
        assertEquals(true, transition.startDirective?.shouldAutoPlay)
        assertNotNull(transition.snapshot?.currentSession)
        driver.close()
    }

    @Test
    fun malformedRequestReturnsAClosedErrorInsteadOfThrowing() {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        val client = ApplePlaybackQueueClient(
            PlaybackQueueController(
                queues = PersistentQueueStore(database),
                resumePositions = PersistentResumePositionStore(database),
                identities = PlaybackIdentitySource { "identity" },
            ),
        )

        val transition = client.replaceAndStart(
            ApplePlaybackQueueRequestDto(
                items = emptyList(),
                sourceKind = "album",
                sourceRawId = "album-a",
                sourceDisplayName = "Album A",
                startIndex = 0,
                shuffle = false,
            ),
        )

        assertEquals("input", transition.errorKind)
        assertNull(transition.snapshot)
        driver.close()
    }

    @Test
    fun engineEventsDriveAuthoritativeReadyProgressAndRepeatSnapshots() {
        val fixture = fixture()
        fixture.client.replaceAndStart(queueRequest())
        fixture.client.cycleRepeatMode()
        fixture.client.cycleRepeatMode()

        val ready = fixture.client.recordReady("attempt:2", 180_000, "seekable")
        assertEquals("Ready", ready.snapshot?.currentSession?.phase)
        assertEquals("Seekable", ready.snapshot?.currentSession?.seekability)

        val progressing = fixture.client.recordPlaybackProgressBegan(
            "attempt:2",
            1_788_000_000_000,
            1_000,
        )
        assertEquals("Progressing", progressing.snapshot?.currentSession?.phase)
        assertEquals(1_000, progressing.snapshot?.currentSession?.positionMilliseconds)

        val repeated = fixture.client.recordEndedNaturally("attempt:2", 180_000)
        assertEquals("track-a", repeated.startDirective?.rawId)
        assertNotEquals("session:1", repeated.startDirective?.playbackSessionId)
        assertNotEquals("attempt:2", repeated.startDirective?.attemptId)
        fixture.driver.close()
    }

    @Test
    fun staleAttemptEventCannotReplaceTheCurrentCoreSnapshot() {
        val fixture = fixture()
        fixture.client.replaceAndStart(queueRequest(rawIds = listOf("track-a", "track-b")))
        val advanced = fixture.client.next(shouldAutoPlay = true)
        val currentAttempt = advanced.startDirective?.attemptId

        val stale = fixture.client.recordReady("attempt:3", 180_000, "seekable")

        assertEquals(currentAttempt, stale.snapshot?.currentSession?.attemptId)
        assertEquals("Created", stale.snapshot?.currentSession?.phase)
        fixture.driver.close()
    }

    @Test
    fun facadeRejectsStaleSessionAndDefersSeekabilityToReady() {
        val fixture = fixture()
        val started = fixture.client.replaceAndStart(
            queueRequest(rawIds = listOf("track-a", "track-b")),
        )
        val firstSession = assertNotNull(started.startDirective?.playbackSessionId)
        val firstAttempt = assertNotNull(started.startDirective?.attemptId)

        assertEquals(false, fixture.client.acceptsCommand(firstSession, true))
        fixture.client.recordReady(firstAttempt, 180_000, "seekable")
        assertEquals(true, fixture.client.acceptsCommand(firstSession, true))

        val second = fixture.client.nextForSession(firstSession, shouldAutoPlay = true, takesOverPreloaded = false)
        val secondSession = assertNotNull(second.startDirective?.playbackSessionId)
        val stale = fixture.client.previousForSession(firstSession, shouldAutoPlay = true)
        assertNull(stale.startDirective)
        assertEquals(secondSession, stale.snapshot?.currentSession?.playbackSessionId)
        assertEquals(false, fixture.client.acceptsCommand(firstSession, false))
        fixture.driver.close()
    }

    @Test
    fun submittedPlayIsPersistedBeforeEventIngestionReturns() {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        val resumePositions = PersistentResumePositionStore(database)
        var identity = 0
        val client = ApplePlaybackQueueClient(
            database = database,
            controller = PlaybackQueueController(
                queues = PersistentQueueStore(database),
                resumePositions = resumePositions,
                identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
            ),
            resumePositions = resumePositions,
        )
        try {
            client.configurePersistenceOnlyDelivery(
                PersistentScrobbleOutbox(
                    database,
                    OutboxWallClock { 1_788_000_000_000 },
                ),
            )
            client.replaceAndStart(queueRequest())
            client.recordReady("attempt:2", 30_000, "seekable")
            client.recordPlaybackProgressBegan("attempt:2", 1_788_000_000_000, 0)
            client.recordPositionChanged("attempt:2", 4_000, 4_000_000_000)
            client.recordPositionChanged("attempt:2", 8_000, 8_000_000_000)
            client.recordPositionChanged("attempt:2", 12_000, 12_000_000_000)
            client.recordPositionChanged("attempt:2", 16_000, 16_000_000_000)

            client.recordEndedNaturally("attempt:2", 30_000)

            assertEquals(1, client.pendingSubmittedPlayCount())
        } finally {
            client.close()
            driver.close()
        }
    }

    @Test
    fun offlineConfigurationPersistsWaitingAndNewPlaysUntilNetworkDeliveryIsInstalled() {
        val scheduler = TestCoroutineScheduler()
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        val resumePositions = PersistentResumePositionStore(database)
        var identity = 0
        val client = ApplePlaybackQueueClient(
            database = database,
            controller = PlaybackQueueController(
                queues = PersistentQueueStore(database),
                resumePositions = resumePositions,
                identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
            ),
            resumePositions = resumePositions,
            deliveryDispatcher = StandardTestDispatcher(scheduler),
        )
        val transport = QueuedScrobbleTransport(ArrayDeque(listOf(okEnvelope(), okEnvelope())))
        val wallClock = OutboxWallClock { kotlin.time.Clock.System.now().toEpochMilliseconds() }
        try {
            // Effects captured before configuration must be replayed into local persistence.
            submitThirtySecondPlay(client, "waiting-track", 1_788_000_000_000)
            assertEquals(0, client.deliveryReport().submittedPlaysPersisted)
            val configured = client.configureOfflineDelivery()
            assertEquals(true, configured.configured)
            assertNull(configured.errorKind)
            assertEquals(1, client.deliveryReport().submittedPlaysPersisted)
            assertEquals(1, client.pendingSubmittedPlayCount())

            // A later offline listen persists synchronously without waiting for the dispatcher.
            submitThirtySecondPlay(client, "offline-track", 1_788_000_030_000)
            assertEquals(2, client.deliveryReport().submittedPlaysPersisted)
            assertEquals(2, client.deliveryReport().submittedPlaysPending)
            val persisted = PersistentScrobbleOutbox(database, wallClock).pending(ServerId("server"))
            assertEquals(listOf("waiting-track", "offline-track"), persisted.map { it.rawId })
            assertEquals(listOf(1_788_000_000_000, 1_788_000_030_000), persisted.map {
                it.sessionStartWallClock.epochMilliseconds
            })
            assertEquals(0, client.deliveryReport().submittedPlaysDelivered)
            assertEquals(0, client.deliveryReport().nowPlayingSent)
            assertEquals(emptyList(), transport.parameters)

            // Install before running the queued dispatcher: offline now-playing must not be
            // replayed under the new network composition. Only the two durable plays may send.
            client.installDelivery(
                serverId = ServerId("server"),
                sender = ScrobbleEndpointSender(transport),
                outbox = PersistentScrobbleOutbox(database, wallClock),
                wallClock = wallClock,
            )
            // As the app does after every reconnect.
            client.setNetworkAvailable(true)
            scheduler.runCurrent()
            assertEquals(listOf("true", "true"), transport.parameters.map { it["submission"] })
            assertEquals(listOf("waiting-track", "offline-track"), transport.parameters.map { it["id"] })
            assertEquals(2, client.deliveryReport().submittedPlaysDelivered)
            assertEquals(0, client.deliveryReport().submittedPlaysPending)
            assertEquals(0, client.deliveryReport().nowPlayingSent)

            // Connected events can also be awaiting the dispatcher when the account becomes
            // offline. A later composition must drain the durable play without sending its
            // predecessor's queued ephemeral now-playing.
            submitThirtySecondPlay(client, "superseded-track", 1_788_000_060_000)
            assertEquals(1, client.deliveryReport().submittedPlaysPending)
            assertEquals(true, client.configureOfflineDelivery().configured)
            val reconnected = QueuedScrobbleTransport(ArrayDeque(listOf(okEnvelope())))
            client.installDelivery(
                serverId = ServerId("server"),
                sender = ScrobbleEndpointSender(reconnected),
                outbox = PersistentScrobbleOutbox(database, wallClock),
                wallClock = wallClock,
            )
            client.setNetworkAvailable(true)
            scheduler.runCurrent()
            assertEquals(listOf("true"), reconnected.parameters.map { it["submission"] })
            assertEquals(listOf("superseded-track"), reconnected.parameters.map { it["id"] })
            assertEquals(2, transport.parameters.size, "the previous sender must not receive queued events")
            assertEquals(3, client.deliveryReport().submittedPlaysDelivered)
            assertEquals(0, client.deliveryReport().submittedPlaysPending)
            assertEquals(0, client.deliveryReport().nowPlayingSent)
        } finally {
            client.close()
            driver.close()
        }
    }

    @Test
    fun pathLossParksRetriesAndOnlyPlaysReturn() {
        val scheduler = TestCoroutineScheduler()
        val transport = QueuedScrobbleTransport(ArrayDeque(listOf(okEnvelope(), failedEnvelope(), okEnvelope(), okEnvelope())))
        val delivery = deliveryFixture(transport, StandardTestDispatcher(scheduler), OutboxMonotonicClock { scheduler.currentTime.milliseconds })
        try {
            val client = delivery.client
            scheduler.runCurrent()
            submitThirtySecondPlay(client, "before", 1_788_000_000_000)
            scheduler.runCurrent()
            client.setNetworkAvailable(false)
            submitThirtySecondPlay(client, "offline", 1_788_000_030_000)
            scheduler.advanceTimeBy(60_000)
            assertEquals(2, transport.parameters.size)
            assertEquals(2, client.pendingSubmittedPlayCount())
            client.setNetworkAvailable(true)
            scheduler.runCurrent()
            assertEquals(listOf("true", "true"), transport.parameters.drop(2).map { it["submission"] })
            assertEquals(0, client.pendingSubmittedPlayCount())
        } finally { delivery.close() }
    }

    @Test
    fun offlineConfigurationCancelsAnExistingSubmittedPlayRetry() {
        val scheduler = TestCoroutineScheduler()
        val transport = QueuedScrobbleTransport(ArrayDeque(listOf(okEnvelope(), failedEnvelope(), okEnvelope())))
        val delivery = deliveryFixture(
            transport,
            StandardTestDispatcher(scheduler),
            monotonicClock = OutboxMonotonicClock { scheduler.currentTime.milliseconds },
        )
        try {
            scheduler.runCurrent()
            submitThirtySecondPlay(delivery.client, "connected-track", 1_788_000_000_000)
            scheduler.runCurrent()
            assertEquals(listOf("false", "true"), transport.parameters.map { it["submission"] })
            assertEquals(1, delivery.client.deliveryReport().submittedPlayFailedAttempts)
            assertEquals(1, delivery.client.deliveryReport().submittedPlaysPending)

            val configured = delivery.client.configureOfflineDelivery()
            assertEquals(true, configured.configured)
            assertNull(configured.errorKind)
            scheduler.advanceTimeBy(3_600_000)
            scheduler.runCurrent()
            assertEquals(2, transport.parameters.size, "the old retry must stop after offline configuration")
            assertEquals(1, delivery.client.deliveryReport().submittedPlaysPending)
            assertEquals(0, delivery.client.deliveryReport().submittedPlaysDelivered)
        } finally {
            delivery.close()
        }
    }

    private fun submitThirtySecondPlay(client: ApplePlaybackQueueClient, rawId: String, wallClock: Long) {
        val start = client.replaceAndStart(queueRequest(rawIds = listOf(rawId)))
        assertNull(start.errorKind)
        val attempt = assertNotNull(start.startDirective).attemptId
        assertNull(client.recordReady(attempt, 30_000, "seekable").errorKind)
        assertNull(client.recordPlaybackProgressBegan(attempt, wallClock, 0).errorKind)
        listOf(4_000L, 8_000L, 12_000L, 16_000L).forEach { position ->
            assertNull(client.recordPositionChanged(attempt, position, position * 1_000_000).errorKind)
        }
        assertNull(client.recordEndedNaturally(attempt, 30_000).errorKind)
    }

    @Test
    fun deliveryReportCountsASubmittedPlayOnlyAfterTheServerAcknowledgesIt() {
        val transport = QueuedScrobbleTransport(ArrayDeque(listOf(okEnvelope(), okEnvelope())))
        val delivery = deliveryFixture(transport)
        try {
            val client = delivery.client
            client.replaceAndStart(queueRequest())
            client.recordReady("attempt:2", 30_000, "seekable")
            client.recordPlaybackProgressBegan("attempt:2", 1_788_000_000_000, 0)
            client.recordPositionChanged("attempt:2", 4_000, 4_000_000_000)
            client.recordPositionChanged("attempt:2", 8_000, 8_000_000_000)
            client.recordPositionChanged("attempt:2", 12_000, 12_000_000_000)

            // Now-playing went out on progress begin; nothing was submitted below the threshold.
            assertEquals(listOf("false"), transport.parameters.map { it["submission"] })
            val beforeThreshold = client.deliveryReport()
            assertEquals(1, beforeThreshold.nowPlayingSent)
            assertEquals(0, beforeThreshold.submittedPlaysPersisted)
            assertEquals(0, beforeThreshold.submittedPlaysDelivered)

            client.recordPositionChanged("attempt:2", 16_000, 16_000_000_000)

            assertEquals(listOf("false", "true"), transport.parameters.map { it["submission"] })
            val afterThreshold = client.deliveryReport()
            assertEquals(1, afterThreshold.submittedPlaysPersisted)
            assertEquals(1, afterThreshold.submittedPlaysDelivered)
            assertEquals(0, afterThreshold.submittedPlaysPending)
            assertEquals(0, afterThreshold.submittedPlayFailedAttempts)
            // The observer saw the persisted-but-undelivered state before the delivered one, so a
            // shell watching it cannot read "delivered" off the hand-off alone.
            val persistedFirst = delivery.reports.first { it.submittedPlaysPersisted == 1L }
            assertEquals(0, persistedFirst.submittedPlaysDelivered)
            assertEquals(1, delivery.reports.last().submittedPlaysDelivered)
        } finally {
            delivery.close()
        }
    }

    @Test
    fun deliveryReportDoesNotCountAPlayTheServerRejected() {
        val transport = QueuedScrobbleTransport(ArrayDeque(listOf(okEnvelope(), failedEnvelope())))
        val delivery = deliveryFixture(transport)
        try {
            val client = delivery.client
            client.replaceAndStart(queueRequest())
            client.recordReady("attempt:2", 30_000, "seekable")
            client.recordPlaybackProgressBegan("attempt:2", 1_788_000_000_000, 0)
            client.recordPositionChanged("attempt:2", 4_000, 4_000_000_000)
            client.recordPositionChanged("attempt:2", 8_000, 8_000_000_000)
            client.recordPositionChanged("attempt:2", 12_000, 12_000_000_000)
            client.recordPositionChanged("attempt:2", 16_000, 16_000_000_000)

            assertEquals(listOf("false", "true"), transport.parameters.map { it["submission"] })
            val report = client.deliveryReport()
            assertEquals(1, report.submittedPlaysPersisted)
            assertEquals(0, report.submittedPlaysDelivered)
            assertEquals(1, report.submittedPlaysPending)
            assertEquals(1, report.submittedPlayFailedAttempts)
            assertFalse(delivery.reports.any { it.submittedPlaysDelivered > 0 })
        } finally {
            delivery.close()
        }
    }

    @Test
    fun deliveryReportSurvivesAClosedDatabaseAndAClosedClient() {
        val transport = QueuedScrobbleTransport(ArrayDeque(listOf(okEnvelope(), failedEnvelope())))
        val delivery = deliveryFixture(transport)
        val client = delivery.client
        client.replaceAndStart(queueRequest())
        client.recordReady("attempt:2", 30_000, "seekable")
        client.recordPlaybackProgressBegan("attempt:2", 1_788_000_000_000, 0)
        client.recordPositionChanged("attempt:2", 4_000, 4_000_000_000)
        client.recordPositionChanged("attempt:2", 8_000, 8_000_000_000)
        client.recordPositionChanged("attempt:2", 12_000, 12_000_000_000)
        client.recordPositionChanged("attempt:2", 16_000, 16_000_000_000)
        val live = client.deliveryReport()
        assertEquals(1, live.submittedPlaysPending)

        // The pending count is a SQLite read. With the database gone it must not throw across
        // the Objective-C boundary; it reports the last count it managed to read.
        delivery.closeDriver()
        val afterDatabase = client.deliveryReport()
        assertEquals(1, afterDatabase.submittedPlaysPersisted)
        assertEquals(1, afterDatabase.submittedPlaysPending)
        assertEquals(0, afterDatabase.submittedPlaysDelivered)

        client.close()
        val afterClose = client.deliveryReport()
        assertEquals(1, afterClose.submittedPlaysPersisted)
        assertEquals(1, afterClose.submittedPlaysPending)
        client.setDeliveryReportObserver { }
        client.setDeliveryReportObserver(null)
    }

    @Test
    fun aSubmittedPlayTheServerRefusedIsRetriedWhileTheClientStaysOpen() {
        // Virtual time: the delivery dispatcher, the worker's monotonic clock and the retry timer
        // all read one scheduler, so nothing here sleeps. No foreground or reachability event is
        // sent: the shell has none to send, and the first refusal must still not be the last try.
        val scheduler = TestCoroutineScheduler()
        val transport = QueuedScrobbleTransport(
            ArrayDeque(listOf(okEnvelope(), failedEnvelope(), failedEnvelope(), okEnvelope())),
        )
        val delivery = deliveryFixture(
            transport,
            deliveryDispatcher = StandardTestDispatcher(scheduler),
            monotonicClock = OutboxMonotonicClock { scheduler.currentTime.milliseconds },
        )
        try {
            val client = delivery.client
            client.replaceAndStart(queueRequest())
            client.recordReady("attempt:2", 30_000, "seekable")
            client.recordPlaybackProgressBegan("attempt:2", 1_788_000_000_000, 0)
            client.recordPositionChanged("attempt:2", 4_000, 4_000_000_000)
            client.recordPositionChanged("attempt:2", 8_000, 8_000_000_000)
            client.recordPositionChanged("attempt:2", 12_000, 12_000_000_000)
            client.recordPositionChanged("attempt:2", 16_000, 16_000_000_000)
            scheduler.runCurrent()

            // Now-playing, then the first submission, which the server refuses.
            assertEquals(listOf("false", "true"), transport.parameters.map { it["submission"] })
            val refused = client.deliveryReport()
            assertEquals(0, refused.submittedPlaysDelivered)
            assertEquals(1, refused.submittedPlaysPending)
            assertEquals(1, refused.submittedPlayFailedAttempts)

            scheduler.advanceTimeBy(999)
            scheduler.runCurrent()
            assertEquals(2, transport.parameters.size, "The first retry waits the whole 1 s backoff")
            scheduler.advanceTimeBy(1)
            scheduler.runCurrent()
            assertEquals(3, transport.parameters.size, "One second after the refusal the client asks again")
            assertEquals(2, client.deliveryReport().submittedPlayFailedAttempts)
            scheduler.advanceTimeBy(1_999)
            scheduler.runCurrent()
            assertEquals(3, transport.parameters.size, "The second retry waits the whole 2 s backoff")
            scheduler.advanceTimeBy(1)
            scheduler.runCurrent()

            assertEquals(listOf("false", "true", "true", "true"), transport.parameters.map { it["submission"] })
            assertEquals(1, transport.parameters.filter { it["submission"] == "true" }.map { it["time"] }.toSet().size,
                "Every retry carries the same session start")
            val delivered = client.deliveryReport()
            assertEquals(1, delivered.submittedPlaysDelivered)
            assertEquals(0, delivered.submittedPlaysPending)
            assertEquals(2, delivered.submittedPlayFailedAttempts)
            scheduler.advanceTimeBy(3_600_000)
            scheduler.runCurrent()
            assertEquals(4, transport.parameters.size, "Nothing more is sent once the play is acknowledged")
        } finally {
            delivery.close()
        }
    }

    @Test
    fun aSubmittedPlayTheServerSaysIsGoneIsDroppedAfterThreeRefusalsWhileOthersGetThroughAndTheReportSaysSo() {
        // Error 70 for the first play, every time: the track no longer exists on the server. It is
        // refused at once, a minute later and five minutes after that. It is dropped only because the
        // server accepted another play meanwhile (one seeded behind it after its first refusal); the
        // report names the drop (spec §15.3).
        val scheduler = TestCoroutineScheduler()
        val transport = QueuedScrobbleTransport(
            ArrayDeque(
                listOf(okEnvelope(), notFoundEnvelope(), okEnvelope(), notFoundEnvelope(), notFoundEnvelope()),
            ),
        )
        val delivery = deliveryFixture(
            transport,
            deliveryDispatcher = StandardTestDispatcher(scheduler),
            monotonicClock = OutboxMonotonicClock { scheduler.currentTime.milliseconds },
        )
        try {
            val client = delivery.client
            client.replaceAndStart(queueRequest())
            client.recordReady("attempt:2", 30_000, "seekable")
            client.recordPlaybackProgressBegan("attempt:2", 1_788_000_000_000, 0)
            client.recordPositionChanged("attempt:2", 4_000, 4_000_000_000)
            client.recordPositionChanged("attempt:2", 8_000, 8_000_000_000)
            client.recordPositionChanged("attempt:2", 12_000, 12_000_000_000)
            client.recordPositionChanged("attempt:2", 16_000, 16_000_000_000)
            scheduler.runCurrent()

            val first = client.deliveryReport()
            assertEquals(1, first.submittedPlaysPending)
            assertEquals(1, first.submittedPlayFailedAttempts)
            assertEquals(0, first.submittedPlaysRefusedDropped, "One refusal never drops a play")

            // Another play arrives after the first refusal; the server will take it.
            PersistentScrobbleOutbox(delivery.database, OutboxWallClock { 1_788_000_000_000 })
                .persistSynchronously(
                    RecordedPlaybackEvent.SubmittedPlay(
                        ProviderItemId("server", "another-track"),
                        PlaybackWallClockTime(1_788_000_100_000),
                    ),
                )

            scheduler.advanceTimeBy(59_999)
            scheduler.runCurrent()
            assertEquals(2, transport.parameters.size, "The first retry waits the whole minute")
            scheduler.advanceTimeBy(1)
            scheduler.runCurrent()
            assertEquals(4, transport.parameters.size, "The new play and then the refused one")
            assertEquals(1, client.deliveryReport().submittedPlaysDelivered)
            scheduler.advanceTimeBy(5 * 60_000 - 1)
            scheduler.runCurrent()
            assertEquals(4, transport.parameters.size, "The second retry waits the whole five minutes")
            scheduler.advanceTimeBy(1)
            scheduler.runCurrent()

            assertEquals(
                listOf("false", "true", "true", "true", "true"),
                transport.parameters.map { it["submission"] },
            )
            val dropped = client.deliveryReport()
            assertEquals(1, dropped.submittedPlaysRefusedDropped)
            assertEquals(0, dropped.submittedPlaysPending, "The refused play is gone, not waiting")
            assertEquals(1, dropped.submittedPlaysDelivered, "Only the other play was delivered")
            assertEquals(3, dropped.submittedPlayFailedAttempts)
            scheduler.advanceTimeBy(3_600_000)
            scheduler.runCurrent()
            assertEquals(5, transport.parameters.size, "Nothing is sent for a dropped play")
        } finally {
            delivery.close()
        }
    }

    @Test
    fun offlineConfigurationRetiresASenderSuspendedInPlaylistDiscoveryWithoutDeletingThePlay() = runTest {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        val positions = PersistentResumePositionStore(database)
        val client = ApplePlaybackQueueClient(database,
            PlaybackQueueController(PersistentQueueStore(database), positions, PlaybackIdentitySource { it }),
            positions, StandardTestDispatcher(testScheduler))
        val wallClock = OutboxWallClock { kotlin.time.Clock.System.now().toEpochMilliseconds() }
        val outbox = PersistentScrobbleOutbox(database, wallClock)
        val releaseDiscovery = CompletableDeferred<Unit>()
        var discoveries = 0
        val retiredSends = mutableListOf<Map<String, String>>()
        val transport = object : ScrobbleEndpointTransport {
            override suspend fun extensions(): AuthenticatedEndpointResponse {
                discoveries++
                releaseDiscovery.await()
                return envelope("""{"subsonic-response":{"status":"ok","openSubsonicExtensions":[{"name":"dulcetHome","versions":[1]}]}}""")
            }
            override suspend fun request(parameters: Map<String, String>): AuthenticatedEndpointResponse {
                retiredSends += parameters
                return okEnvelope()
            }
        }
        val event = RecordedPlaybackEvent.SubmittedPlay(ProviderItemId("server", "song"),
            PlaybackWallClockTime(wallClock.nowEpochMilliseconds()), ProviderItemId("server", "playlist"))
        try {
            outbox.persistSynchronously(event)
            client.installDelivery(ServerId("server"), ScrobbleEndpointSender(transport), outbox, wallClock)
            testScheduler.runCurrent()
            assertEquals(1, discoveries, "The real outbox worker must be held after identity authorization")
            assertEquals(1, outbox.count())
            assertTrue(client.configureOfflineDelivery().configured)
            // A later foreground/reachability observation cannot reopen the retired sender.
            client.setNetworkAvailable(true)
            releaseDiscovery.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(emptyList(), retiredSends, "A retired composition must send no old IDs after discovery")
            val retained = outbox.pending(ServerId("server")).single()
            assertEquals("song", retained.rawId)
            assertEquals("playlist", retained.playlistRawId)
            assertEquals(0, client.deliveryReport().submittedPlaysDelivered)

            // A newly authenticated composition must still drain that exact durable context.
            val reconnectedSends = mutableListOf<Map<String, String>>()
            val reconnected = object : ScrobbleEndpointTransport {
                override suspend fun extensions() = envelope("""{"subsonic-response":{"status":"ok","openSubsonicExtensions":[{"name":"dulcetHome","versions":[1]}]}}""")
                override suspend fun request(parameters: Map<String, String>): AuthenticatedEndpointResponse {
                    reconnectedSends += parameters
                    return okEnvelope()
                }
            }
            client.installDelivery(ServerId("server"), ScrobbleEndpointSender(reconnected), outbox, wallClock)
            testScheduler.runCurrent()
            assertEquals(1, reconnectedSends.size)
            assertEquals("song", reconnectedSends.single()["id"])
            assertEquals("playlist", reconnectedSends.single()["dulcetContextId"])
            assertEquals(0, outbox.count())
            assertEquals(1, client.deliveryReport().submittedPlaysDelivered)
        } finally {
            releaseDiscovery.complete(Unit)
            client.close()
            driver.close()
        }
    }

    @Test
    fun networkReconnectInvalidatesTheInstalledSendersPositiveAndNegativeAdvertisements() = runTest {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        val positions = PersistentResumePositionStore(database)
        val client = ApplePlaybackQueueClient(database,
            PlaybackQueueController(PersistentQueueStore(database), positions, PlaybackIdentitySource { it }),
            positions, StandardTestDispatcher(testScheduler))
        var offered = true
        var discoveries = 0
        val sent = mutableListOf<Map<String, String>>()
        val sender = ScrobbleEndpointSender(object : ScrobbleEndpointTransport {
            override suspend fun extensions(): AuthenticatedEndpointResponse {
                discoveries++
                val extensions = if (offered) """[{"name":"dulcetHome","versions":[1]}]""" else "[]"
                return envelope("""{"subsonic-response":{"status":"ok","openSubsonicExtensions":$extensions}}""")
            }
            override suspend fun request(parameters: Map<String, String>): AuthenticatedEndpointResponse {
                sent += parameters
                return okEnvelope()
            }
        })
        try {
            client.installDelivery(ServerId("server"), sender,
                PersistentScrobbleOutbox(database, OutboxWallClock { 1_788_000_000_000 }))
            val event = RecordedPlaybackEvent.SubmittedPlay(ProviderItemId("server", "song"),
                PlaybackWallClockTime(1_788_000_000_000), ProviderItemId("server", "playlist"))
            suspend fun send(expected: String?) {
                assertIs<ScrobbleSendResult.Sent>(sender.send(ScrobbleEndpointRequest(event)))
                assertEquals(expected, sent.last()["dulcetContextId"])
            }
            send("playlist")
            assertEquals(1, discoveries)
            offered = false
            client.setNetworkAvailable(false)
            client.setNetworkAvailable(true)
            send(null)
            assertEquals(2, discoveries)
            offered = true
            client.setNetworkAvailable(true)
            send("playlist")
            assertEquals(3, discoveries)
            send("playlist")
            assertEquals(3, discoveries, "Ordinary plays reuse the connection's answer")
        } finally {
            client.close()
            driver.close()
        }
    }

    private fun deliveryFixture(
        transport: QueuedScrobbleTransport,
        deliveryDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined,
        monotonicClock: OutboxMonotonicClock? = null,
    ): DeliveryFixture {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        val resumePositions = PersistentResumePositionStore(database)
        var identity = 0
        val client = ApplePlaybackQueueClient(
            database = database,
            controller = PlaybackQueueController(
                queues = PersistentQueueStore(database),
                resumePositions = resumePositions,
                identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
            ),
            resumePositions = resumePositions,
            // Unconfined runs delivery inline on the ingesting thread, so every report is visible
            // the moment the ingestion call returns and the test needs no main run loop.
            deliveryDispatcher = deliveryDispatcher,
        )
        val reports = mutableListOf<ApplePlaybackDeliveryReportDto>()
        client.setDeliveryReportObserver { reports += it }
        // One fixed clock for the outbox and the worker: the worker drops entries past retention, so
        // a real clock expired these fixed-time plays 30 days after the fixture date.
        val wallClock = OutboxWallClock { 1_788_000_000_000 }
        client.installDelivery(
            serverId = ServerId("server"),
            sender = ScrobbleEndpointSender(transport),
            outbox = PersistentScrobbleOutbox(database, wallClock),
            wallClock = wallClock,
            monotonicClock = monotonicClock,
        )
        return DeliveryFixture(driver, client, reports, database)
    }

    private class DeliveryFixture(
        private val driver: app.cash.sqldelight.db.SqlDriver,
        val client: ApplePlaybackQueueClient,
        val reports: MutableList<ApplePlaybackDeliveryReportDto>,
        val database: com.legitimateapps.dulcet.database.DulcetDatabase,
    ) {
        fun closeDriver() {
            driver.close()
        }

        fun close() {
            client.close()
            driver.close()
        }
    }

    private class QueuedScrobbleTransport(
        private val responses: ArrayDeque<AuthenticatedEndpointResponse>,
    ) : ScrobbleEndpointTransport {
        val parameters = mutableListOf<Map<String, String>>()

        override suspend fun request(
            parameters: Map<String, String>,
        ): AuthenticatedEndpointResponse {
            this.parameters += parameters
            return responses.removeFirst()
        }
    }

    private fun okEnvelope() = envelope("""{"subsonic-response":{"status":"ok"}}""")

    private fun notFoundEnvelope() =
        envelope("""{"subsonic-response":{"status":"failed","error":{"code":70}}}""")

    private fun failedEnvelope() =
        envelope("""{"subsonic-response":{"status":"failed","error":{"code":0}}}""")

    private fun envelope(json: String): AuthenticatedEndpointResponse {
        val body = json.encodeToByteArray()
        val redactedUrl = "https://music.invalid:443/rest/scrobble.view?<redacted>"
        return AuthenticatedEndpointResponse(
            statusCode = 200,
            body = body,
            redactedUrl = redactedUrl,
            headers = AuthenticatedEndpointResponseHeaders(
                contentType = "application/json",
                contentLength = PlaybackContentLength.Exact(body.size.toLong()),
                retryAfter = null,
                acceptRanges = null,
                contentRange = null,
            ),
            requestTrace = RequestTrace.observed(
                endpoint = "scrobble",
                method = "GET",
                redactedUrl = redactedUrl,
                authenticationLocation = AuthenticationLocation.Query,
                queryAuthenticationParameters = emptySet(),
                formAuthenticationParameters = emptySet(),
                channels = emptySet(),
                requestedProtocolVersion = "1.16.1",
                saltFingerprint = "fixture",
            ),
        )
    }

    @Test
    fun queueEditingCrossesTheBoundaryAsClosedDtosAndNeverThrows() {
        val fixture = fixture()
        val client = fixture.client
        val started = client.replaceAndStart(queueRequest(listOf("track-a", "track-b")))
        val session = assertNotNull(started.startDirective).playbackSessionId

        val playNext = client.enqueue(insertion(listOf("x", "y"), "playNext"))
        assertNull(playNext.errorKind)
        assertEquals(listOf("track-a", "x", "y", "track-b"), playNext.snapshot?.entries?.map { it.rawId })
        assertEquals(session, playNext.snapshot?.currentSession?.playbackSessionId)

        val later = client.enqueue(insertion(listOf("z"), "playLater"))
        assertEquals("z", later.snapshot?.entries?.last()?.rawId)

        val entries = assertNotNull(later.snapshot).entries
        val moved = client.moveEntry(entries.last().queueEntryId, 1)
        assertEquals(listOf("track-a", "z", "x", "y", "track-b"), moved.snapshot?.entries?.map { it.rawId })

        val removed = client.removeEntry(entries[1].queueEntryId)
        assertEquals(listOf("track-a", "z", "y", "track-b"), removed.snapshot?.entries?.map { it.rawId })

        // Refusals and malformed input are closed error kinds, never an exception.
        assertEquals("input", client.removeEntry(entries[0].queueEntryId).errorKind)
        assertEquals("input", client.moveEntry("queue-entry:missing", 0).errorKind)
        assertEquals("input", client.enqueue(insertion(listOf("q"), "sideways")).errorKind)
        assertEquals("input", client.enqueue(insertion(emptyList(), "playNext")).errorKind)
        assertEquals("input", client.jumpTo("queue-entry:missing").errorKind)

        val cleared = client.clearUpcoming()
        assertEquals(listOf("track-a"), cleared.snapshot?.entries?.map { it.rawId })

        val jumpedBack = client.enqueue(insertion(listOf("w"), "playLater"))
        val w = assertNotNull(jumpedBack.snapshot).entries.last().queueEntryId
        val jumped = client.jumpTo(w)
        assertEquals("w", jumped.startDirective?.rawId)
        assertNotEquals(session, jumped.startDirective?.playbackSessionId)
        fixture.driver.close()
    }

    @Test
    fun preloadDirectiveIsSeparateFromTheStartDirectiveAndDiscardIsReported() {
        val fixture = fixture()
        val client = fixture.client
        val started = assertNotNull(
            client.replaceAndStart(queueRequest(listOf("track-a", "track-b"))).startDirective,
        )

        val preload = client.preloadNextForSession(started.playbackSessionId)
        assertNull(preload.startDirective, "a preload is never something to start")
        val directive = assertNotNull(preload.preloadDirective)
        assertEquals("track-b", directive.rawId)
        assertNull(preload.discardedPreloadAttemptId)

        val discarded = client.discardPreload(directive.attemptId)
        assertEquals(directive.attemptId, discarded.discardedPreloadAttemptId)
        assertNull(client.discardPreload(directive.attemptId).discardedPreloadAttemptId)
        fixture.driver.close()
    }

    @Test
    fun queueEndKeepsTheLastEntryAndStartCurrentReplaysIt() {
        val fixture = fixture()
        val client = fixture.client
        val started = assertNotNull(client.replaceAndStart(queueRequest()).startDirective)

        val ended = client.recordEndedNaturally(started.attemptId, 180_000)

        assertEquals(0, ended.snapshot?.currentIndex)
        assertNull(ended.snapshot?.currentSession)
        val replay = assertNotNull(client.startCurrent().startDirective)
        assertEquals("track-a", replay.rawId)
        assertNotEquals(started.playbackSessionId, replay.playbackSessionId)
        fixture.driver.close()
    }

    /**
     * The shell's Play and Previous with no session, after an engine teardown (the system
     * reclaimed the player): Play resumes the listen the teardown cut off, through
     * `startCurrent`; Previous restarts the entry from the top and clears its saved position,
     * through `replayCurrent` (§15.5).
     */
    @Test
    fun afterAnEngineTeardownPlayResumesAndPreviousRestartsFromTheTop() {
        for (intent in listOf("play", "previous")) {
            val driver = createTestDriver()
            val database = DulcetDatabaseStore.open(driver).database
            val resumePositions = PersistentResumePositionStore(database)
            var identity = 0
            val client = ApplePlaybackQueueClient(
                database = database,
                controller = PlaybackQueueController(
                    queues = PersistentQueueStore(database),
                    resumePositions = resumePositions,
                    identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
                ),
                resumePositions = resumePositions,
            )
            val started = assertNotNull(client.replaceAndStart(queueRequest()).startDirective)
            client.recordReady(started.attemptId, 180_000, "seekable")
            client.recordPlaybackProgressBegan(started.attemptId, 1_788_000_000_000, 0)
            client.recordPaused(started.attemptId, 9_000)
            val tornDown = client.recordEngineTornDown(started.attemptId, "systemReclaimed")
            assertNull(tornDown.snapshot?.currentSession, "$intent: the control requires no session")
            val item = ProviderItemId(started.providerInstanceId, started.rawId)
            assertEquals(9.seconds, resumePositions.restore(item), "$intent: the control requires a saved 9 s")

            val transition = if (intent == "play") client.startCurrent() else client.replayCurrent()
            assertNull(transition.errorKind)
            val directive = assertNotNull(transition.startDirective)
            assertEquals("track-a", directive.rawId)
            assertNotEquals(started.playbackSessionId, directive.playbackSessionId)
            if (intent == "play") {
                assertEquals(9_000, directive.resumePositionMilliseconds, "Play resumes the interrupted listen")
                assertEquals(9.seconds, resumePositions.restore(item))
            } else {
                assertEquals(-1, directive.resumePositionMilliseconds, "Previous restarts from the top")
                assertNull(resumePositions.restore(item), "and keeps no saved position")
            }
            client.close()
            driver.close()
        }
    }

    @Test
    fun retryCurrentCrossesTheBoundaryKeepingTheSessionAfterEitherFailure() {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        val resumePositions = PersistentResumePositionStore(database)
        var identity = 0
        // Store-backed, so the position a failure after partial playback saves is really saved.
        val client = ApplePlaybackQueueClient(
            database = database,
            controller = PlaybackQueueController(
                queues = PersistentQueueStore(database),
                resumePositions = resumePositions,
                identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
            ),
            resumePositions = resumePositions,
        )
        val started = assertNotNull(client.replaceAndStart(queueRequest()).startDirective)

        val failed = client.recordFailedBeforeStart(started.attemptId, "sourceUnavailable")
        assertEquals("Failed", failed.snapshot?.currentSession?.phase)
        assertEquals("beforeStart", failed.snapshot?.currentSession?.failure)

        val retried = client.retryCurrent()
        val directive = assertNotNull(retried.startDirective)
        assertNull(retried.errorKind)
        assertEquals(started.playbackSessionId, directive.playbackSessionId)
        assertNotEquals(started.attemptId, directive.attemptId)
        assertNull(retried.snapshot?.currentSession?.failure, "the new attempt has not failed")

        // It plays, then drops: a failure after partial playback. Its retry keeps the session too,
        // and resumes where the failure left off.
        client.recordReady(directive.attemptId, 180_000, "seekable")
        client.recordPlaybackProgressBegan(directive.attemptId, 1_788_000_000_000, 1_000)
        val dropped = client.recordFailedAfterPartial(directive.attemptId, 40_000, "transport")
        assertEquals("afterPartial", dropped.snapshot?.currentSession?.failure)
        val replay = assertNotNull(client.retryCurrent().startDirective)
        assertEquals(started.playbackSessionId, replay.playbackSessionId)
        assertNotEquals(directive.attemptId, replay.attemptId)
        assertEquals(40_000, replay.resumePositionMilliseconds)
        client.close()
        driver.close()
    }

    @Test
    fun playAfterAStopRestartsTheSelectedEntryAsANewSessionAndNothingElseDoes() {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        val resumePositions = PersistentResumePositionStore(database)
        var identity = 0
        // Store-backed, so the position the stop saves is really saved.
        val client = ApplePlaybackQueueClient(
            database = database,
            controller = PlaybackQueueController(
                queues = PersistentQueueStore(database),
                resumePositions = resumePositions,
                identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
            ),
            resumePositions = resumePositions,
        )
        assertNull(client.restartStoppedCurrent().startDirective, "no queue, nothing to restart")
        val started = assertNotNull(
            client.replaceAndStart(queueRequest(listOf("track-a", "track-b"))).startDirective,
        )
        client.recordReady(started.attemptId, 180_000, "seekable")
        client.recordPlaybackProgressBegan(started.attemptId, 1_788_000_000_000, 1_000)
        // The engine still holds a playing attempt: Play is the engine's, never a restart.
        assertNull(client.restartStoppedCurrent().startDirective, "a live session is not restarted")

        val stopped = client.recordSkipped(started.attemptId, 40_000, "user")
        // The stop is reached, and keeps its session, or nothing below means anything.
        assertEquals("Stopped", stopped.snapshot?.currentSession?.phase)
        assertEquals(started.playbackSessionId, stopped.snapshot?.currentSession?.playbackSessionId)

        val restarted = client.restartStoppedCurrent()
        assertNull(restarted.errorKind)
        val directive = assertNotNull(restarted.startDirective, "Play after a stop starts the entry")
        assertEquals("track-a", directive.rawId, "the selected entry, not the next")
        assertNotEquals(started.playbackSessionId, directive.playbackSessionId, "as a new session")
        assertEquals(true, directive.shouldAutoPlay)
        assertEquals(0, restarted.snapshot?.currentIndex)
        assertEquals(directive.playbackSessionId, restarted.snapshot?.currentSession?.playbackSessionId)
        // Where it starts is what the stop saved, as for every start -- and as on Android, whose
        // Play after Stop is this same core call.
        assertEquals(40_000, directive.resumePositionMilliseconds)
        // The restarted session is live: a second Play is the engine's, not another restart.
        assertNull(client.restartStoppedCurrent().startDirective, "the restarted session is not stopped")

        // A failed session is Try Again's, never a restart. A connection failure, which stops
        // where it is; the item's own failure would skip on to the next entry (§12.12).
        client.recordFailedBeforeStart(directive.attemptId, "transport")
        assertEquals("Failed", client.snapshot().snapshot?.currentSession?.phase)
        assertNull(client.restartStoppedCurrent().startDirective, "a failure is retried, not restarted")

        // The system's own stop -- the engine torn down -- ends the session outright, so Play
        // there is a finished queue's: the selected entry again, as a new session.
        val retried = assertNotNull(client.retryCurrent().startDirective)
        client.recordReady(retried.attemptId, 180_000, "seekable")
        val tornDown = client.recordEngineTornDown(retried.attemptId, "systemReclaimed")
        assertNull(tornDown.snapshot?.currentSession, "a teardown leaves no session behind")
        assertNull(client.restartStoppedCurrent().startDirective, "with no session, a restart is not this call's")
        val replay = assertNotNull(client.startCurrent().startDirective)
        assertEquals("track-a", replay.rawId)
        assertNotEquals(retried.playbackSessionId, replay.playbackSessionId)
        client.close()
        driver.close()
    }

    @Test
    fun aNaturalEndHeldForAPreloadIsNotAStopAndIsNeverRestarted() {
        val fixture = fixture()
        val client = fixture.client
        val started = assertNotNull(
            client.replaceAndStart(queueRequest(listOf("track-a", "track-b"))).startDirective,
        )
        client.recordReady(started.attemptId, 180_000, "seekable")
        client.recordPlaybackProgressBegan(started.attemptId, 1_788_000_000_000, 1_000)
        val preload = assertNotNull(client.preloadNextForSession(started.playbackSessionId).preloadDirective)
        assertEquals("track-b", preload.rawId)

        val ended = client.recordEndedNaturally(started.attemptId, 180_000)
        // The held end: the ended session stays current, reading Stopped, until the takeover. The
        // control -- without it this state is never reached and the call below proves nothing.
        assertNull(ended.startDirective, "the end is held for the preload")
        assertEquals("Stopped", ended.snapshot?.currentSession?.phase)
        assertEquals(started.playbackSessionId, ended.snapshot?.currentSession?.playbackSessionId)

        val play = client.restartStoppedCurrent()
        assertNull(play.startDirective, "a Play in the held end must not replay the ended entry")
        assertNull(play.discardedPreloadAttemptId, "nor discard the preload about to play")
        assertEquals(started.playbackSessionId, play.snapshot?.currentSession?.playbackSessionId)

        // The takeover still happens, onto the preload.
        val advanced = client.recordAdvancedToPreloaded(started.attemptId, preload.attemptId)
        assertEquals(preload.playbackSessionId, advanced.snapshot?.currentSession?.playbackSessionId)
        assertEquals(1, advanced.snapshot?.currentIndex)
        fixture.driver.close()
    }

    private fun insertion(rawIds: List<String>, mode: String) = ApplePlaybackQueueInsertionDto(
        items = rawIds.map { ApplePlaybackQueueItemDto("server", it, 180_000) },
        sourceKind = "search",
        sourceRawId = null,
        sourceDisplayName = "Search",
        mode = mode,
    )

    private fun fixture(): FacadeFixture {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        var identity = 0
        return FacadeFixture(
            driver,
            ApplePlaybackQueueClient(
                PlaybackQueueController(
                    queues = PersistentQueueStore(database),
                    resumePositions = PersistentResumePositionStore(database),
                    identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
                ),
            ),
        )
    }

    private fun queueRequest(rawIds: List<String> = listOf("track-a")) =
        ApplePlaybackQueueRequestDto(
            items = rawIds.map { ApplePlaybackQueueItemDto("server", it, 180_000) },
            sourceKind = "album",
            sourceRawId = "album-a",
            sourceDisplayName = "Album A",
            startIndex = 0,
            shuffle = false,
        )

    private data class FacadeFixture(
        val driver: app.cash.sqldelight.db.SqlDriver,
        val client: ApplePlaybackQueueClient,
    )
}
