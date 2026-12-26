package com.legitimateapps.dulcet.core

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * Playback publishes its state about twice a second, and every publication asks the queue
 * controller for a snapshot. A publication that changes nothing must not read the persisted queue;
 * a snapshot after any write, by the controller or by another composition on the same database,
 * must still equal a fresh load.
 */
class PlaybackQueueSnapshotReadTest {
    @Test
    fun publicationsWithNoQueueChangeReadTheQueueAtMostOnce() {
        val fixture = Fixture()
        try {
            fixture.apply(fixture.controller.replaceAndStart(request("a", listOf("1", "2", "3"))))
            val first = fixture.controller.snapshot()
            fixture.driver.queueReads = 0

            repeat(50) { assertEquals(first, fixture.controller.snapshot()) }

            assertEquals(0, fixture.driver.queueReads, "50 publications with no queue change read the queue")
        } finally {
            fixture.close()
        }
    }

    /**
     * The Apple controller asks for an AutoPlay request on every publication, on the main thread.
     * With the queue unchanged, asking must not read the persisted queue, whether AutoPlay is on
     * (its request already taken) or off.
     */
    @Test
    fun autoplayChecksWithNoQueueChangeReadTheQueueAtMostOnce() {
        val fixture = Fixture()
        try {
            fixture.controller.setAutoplay(true)
            fixture.apply(fixture.controller.replaceAndStart(request("a", listOf("1", "2"), startIndex = 1)))
            assertNotNull(fixture.controller.takeAutoplayRequest())
            fixture.driver.queueReads = 0

            repeat(50) { assertEquals(null, fixture.controller.takeAutoplayRequest()) }
            assertEquals(0, fixture.driver.queueReads, "50 AutoPlay checks with AutoPlay on read the queue")

            fixture.controller.setAutoplay(false)
            fixture.controller.takeAutoplayRequest()
            fixture.driver.queueReads = 0
            repeat(50) { assertEquals(null, fixture.controller.takeAutoplayRequest()) }
            assertEquals(0, fixture.driver.queueReads, "50 AutoPlay checks with AutoPlay off read the queue")
        } finally {
            fixture.close()
        }
    }

    /** A queue write between two checks is seen: the tail that needs AutoPlay is asked for. */
    @Test
    fun anAutoplayCheckAfterAQueueWriteSeesTheNewTail() {
        val fixture = Fixture()
        try {
            fixture.controller.setAutoplay(true)
            fixture.apply(fixture.controller.replaceAndStart(request("a", listOf("1", "2"), startIndex = 1)))
            val first = assertNotNull(fixture.controller.takeAutoplayRequest())
            assertEquals(null, fixture.controller.takeAutoplayRequest())

            fixture.controller.enqueue(insertion("a", listOf("3"), QueueInsertionMode.Append))
            val second = assertNotNull(fixture.controller.takeAutoplayRequest())
            assertEquals("3", second.seed.rawId)
            kotlin.test.assertNotEquals(first.key, second.key)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun snapshotsAfterEveryKindOfControllerWriteMatchAFreshLoad() {
        val fixture = Fixture()
        try {
            fixture.apply(fixture.controller.replaceAndStart(request("a", listOf("1", "2", "3", "4"))))
            fixture.assertMatchesFreshLoad("replace")

            fixture.controller.enqueue(insertion("a", listOf("5"), QueueInsertionMode.PlayNext))
            fixture.assertMatchesFreshLoad("play next")
            fixture.controller.enqueue(insertion("a", listOf("6"), QueueInsertionMode.Append))
            fixture.assertMatchesFreshLoad("add to queue")

            val snapshot = fixture.controller.snapshot()
            fixture.controller.move(snapshot.entries.last().queueEntryId, 1)
            fixture.assertMatchesFreshLoad("move")
            fixture.controller.remove(fixture.controller.snapshot().entries[2].queueEntryId)
            fixture.assertMatchesFreshLoad("remove")

            fixture.apply(fixture.controller.next())
            fixture.assertMatchesFreshLoad("next")
            fixture.apply(fixture.controller.previous())
            fixture.assertMatchesFreshLoad("previous")
            fixture.apply(fixture.controller.jumpTo(fixture.controller.snapshot().entries[3].queueEntryId))
            fixture.assertMatchesFreshLoad("jump")

            fixture.controller.setShuffle(true)
            fixture.assertMatchesFreshLoad("shuffle on")
            fixture.controller.setShuffle(false)
            fixture.assertMatchesFreshLoad("shuffle off")
            fixture.controller.cycleRepeatMode()
            fixture.assertMatchesFreshLoad("repeat")
            fixture.controller.cycleRepeatMode()
            fixture.controller.cycleRepeatMode()
            fixture.assertMatchesFreshLoad("repeat off")

            fixture.controller.clearUpcoming()
            fixture.assertMatchesFreshLoad("clear upcoming")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun snapshotsAfterAnAutoplayAppendMatchAFreshLoad() {
        val fixture = Fixture()
        try {
            fixture.controller.setAutoplay(true)
            fixture.apply(fixture.controller.replaceAndStart(request("a", listOf("1", "2"), startIndex = 1)))
            fixture.controller.snapshot()
            val ask = assertNotNull(fixture.controller.takeAutoplayRequest())
            fixture.controller.appendAutoplay(
                ask.key,
                listOf("auto1", "auto2").map { PlaybackQueueItem(ProviderItemId("a", it), 180.seconds) },
            )

            val after = fixture.controller.snapshot()
            assertEquals(listOf("1", "2", "auto1", "auto2"), after.entries.map { it.itemId.rawId })
            assertEquals(listOf(false, false, true, true), after.entries.map { it.isAutoplay })
            fixture.assertMatchesFreshLoad("autoplay append")

            fixture.controller.setAutoplay(false)
            fixture.assertMatchesFreshLoad("autoplay off removes its rows")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun snapshotsAcrossAServerSwitchAndARelaunchMatchAFreshLoad() {
        val fixture = Fixture()
        try {
            fixture.apply(fixture.controller.replaceAndStart(request("a", listOf("1", "2"))))
            fixture.controller.snapshot()

            fixture.apply(fixture.controller.selectAccount("b"))
            assertEquals(emptyList(), fixture.controller.snapshot().entries)
            fixture.assertMatchesFreshLoad("switch to an empty account")
            fixture.apply(fixture.controller.replaceAndStart(request("b", listOf("x"))))
            fixture.assertMatchesFreshLoad("play on the second account")
            fixture.apply(fixture.controller.selectAccount("a"))
            assertEquals(listOf("1", "2"), fixture.controller.snapshot().entries.map { it.itemId.rawId })
            fixture.assertMatchesFreshLoad("switch back")

            // A relaunch is a new composition over the same file; it restores the saved queue.
            val relaunched = fixture.newController()
            assertEquals(fixture.controller.snapshot().entries, relaunched.snapshot().entries)
            relaunched.restoreCurrentPaused()
            fixture.assertMatchesFreshLoad("restore after relaunch", relaunched)
            relaunched.enqueue(insertion("a", listOf("3"), QueueInsertionMode.Append))
            fixture.assertMatchesFreshLoad("edit after relaunch", relaunched)
            // The composition that was running before sees the relaunched one's edit too.
            fixture.assertMatchesFreshLoad("first composition after another's edit")
        } finally {
            fixture.close()
        }
    }

    /**
     * Account removal deletes the queue tables through the download composition's own database
     * object, not through the queue store. Its writes are seen at the next snapshot.
     */
    @Test
    fun aQueueWriteFromAnotherCompositionIsSeenAtTheNextSnapshot() {
        val fixture = Fixture()
        try {
            fixture.apply(fixture.controller.replaceAndStart(request("a", listOf("1", "2"))))
            assertEquals(2, fixture.controller.snapshot().entries.size)

            val other = DulcetDatabaseStore.open(fixture.driver).database
            other.transaction {
                other.serverDataQueries.deleteQueueEntriesForServer("a")
                other.serverDataQueries.deleteActiveQueueForServer("a")
                other.serverDataQueries.deleteQueueStateForServer("a")
            }

            val after = fixture.controller.snapshot()
            assertEquals(emptyList(), after.entries)
            assertEquals(null, after.currentIndex)
            fixture.assertMatchesFreshLoad("account removed elsewhere")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun batchEnqueueRewritesTheQueueOnceForPlayNextPlayLaterAndBeforeAutoplay() {
        val fixture = Fixture()
        try {
            fixture.controller.setAutoplay(true)
            fixture.apply(fixture.controller.replaceAndStart(request("a", listOf("1", "2"), startIndex = 0)))
            val ask = assertNotNull(fixture.controller.takeAutoplayRequest())
            fixture.driver.queueRewrites = 0
            fixture.controller.appendAutoplay(
                ask.key,
                listOf("auto1", "auto2").map { PlaybackQueueItem(ProviderItemId("a", it), 180.seconds) },
            )
            assertEquals(1, fixture.driver.queueRewrites, "AutoPlay batch writes once")

            fixture.driver.queueRewrites = 0
            val afterNext = fixture.controller.enqueue(insertion("a", listOf("n1", "n2", "n3"), QueueInsertionMode.PlayNext)).snapshot
            assertEquals(1, fixture.driver.queueRewrites, "Play Next batch writes once")
            assertEquals(listOf("1", "n1", "n2", "n3", "2", "auto1", "auto2"), afterNext.entries.map { it.itemId.rawId })

            fixture.driver.queueRewrites = 0
            val afterLater = fixture.controller.enqueue(insertion("a", listOf("l1", "l2", "l3"), QueueInsertionMode.Append)).snapshot
            assertEquals(1, fixture.driver.queueRewrites, "Play Later before AutoPlay writes once")
            assertEquals(
                listOf("1", "n1", "n2", "n3", "2", "l1", "l2", "l3", "auto1", "auto2"),
                afterLater.entries.map { it.itemId.rawId },
            )

            fixture.controller.setAutoplay(false)
            fixture.driver.queueRewrites = 0
            val afterPlainLater = fixture.controller.enqueue(insertion("a", listOf("t1", "t2"), QueueInsertionMode.Append)).snapshot
            assertEquals(1, fixture.driver.queueRewrites, "Play Later batch writes once")
            assertEquals(
                listOf("1", "n1", "n2", "n3", "2", "l1", "l2", "l3", "t1", "t2"),
                afterPlainLater.entries.map { it.itemId.rawId },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun delayedOwnerEditsReplayFromTheSameOrderAfterRollback() {
        val driver = QueueReadCountingDriver(createTestDriver())
        try {
            val database = DulcetDatabaseStore.open(driver).database
            val server = ServerId("a")
            val writes = mutableListOf<() -> Unit>()
            val store = PersistentQueueStore(database)
            store.prepare(server) { writes.add(it) }
            val disk = PersistentQueueStore(database)
            var identity = 0
            val controller = PlaybackQueueController(store, PersistentResumePositionStore(database),
                PlaybackIdentitySource { prefix -> "$prefix:${identity++}" }, Random(7))
            driver.queueReads = 0
            val started = controller.replaceAndStart(request("a", listOf("a", "b", "c", "d"))).snapshot
            controller.setShuffle(true)
            controller.enqueue(insertion("a", listOf("x", "y"), QueueInsertionMode.PlayNext))
            controller.next()
            val inserted = store.load(server)
            val throughSkip = writes.size
            val ids = inserted.entries.map { it.queueEntryId }
            controller.move(ids.last(), 2)
            controller.moveAll(setOf(ids[2], ids[3]), beforeEntryId = null)
            controller.removeAll(setOf(ids[0], ids[4]))
            val edited = store.load(server)
            val throughRemoval = writes.size
            controller.setShuffle(false)
            val restored = store.load(server)
            assertEquals(0, driver.queueReads)
            assertEquals("x", restored.entries[assertNotNull(restored.currentIndex)].providerItemId.rawId)
            assertEquals(listOf("x", "y") + started.entries.drop(1).filterNot { it.queueEntryId == ids[4] }
                .map { it.itemId.rawId }, restored.entries.map { it.providerItemId.rawId })

            // Save through the skip. The next three edits must be retryable as one transaction.
            writes.take(throughSkip).forEach { it() }
            assertEquals(inserted, disk.loadActive())
            val edits = writes.subList(throughSkip, throughRemoval)
            database.transaction {
                edits.forEach { it() }
                assertEquals(edited, disk.loadActive())
                rollback()
            }
            assertEquals(inserted, disk.loadActive())
            database.transaction { edits.forEach { it() } }
            assertEquals(edited, disk.loadActive())
            writes.drop(throughRemoval).forEach { it() }
            assertEquals(restored, disk.loadActive())
        } finally {
            driver.close()
        }
    }

    private class Fixture {
        val driver = QueueReadCountingDriver(createTestDriver())
        private val database = DulcetDatabaseStore.open(driver).database
        private var identity = 0
        val resumes = PersistentResumePositionStore(database)
        val controller = newController()

        fun newController() = PlaybackQueueController(
            queues = PersistentQueueStore(database),
            resumePositions = resumes,
            identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
            shuffleRandom = Random(7),
        )

        fun apply(transition: PlaybackQueueTransition) {
            transition.effects.forEach { effect ->
                when (effect) {
                    is PlaybackCoreEffect.PersistResumePosition -> resumes.save(effect.itemId, effect.position)
                    is PlaybackCoreEffect.ClearResumePosition -> resumes.clear(effect.itemId)
                    else -> Unit
                }
            }
        }

        fun assertMatchesFreshLoad(after: String, of: PlaybackQueueController = controller) {
            val fresh = PersistentQueueStore(DulcetDatabaseStore.open(driver).database)
            val active = fresh.activeServerId()
            val state = active?.let(fresh::load)
            val snapshot = of.snapshot()
            assertEquals(state?.entries?.map { it.queueEntryId }.orEmpty(), snapshot.entries.map { it.queueEntryId }, after)
            assertEquals(state?.entries?.map { it.providerItemId }.orEmpty(), snapshot.entries.map { it.itemId }, after)
            assertEquals(state?.currentIndex, snapshot.currentIndex, after)
            assertEquals(state?.repeatMode ?: QueueRepeatMode.Off, snapshot.repeatMode, after)
            assertEquals(state?.shuffleState ?: QueueShuffleState.Disabled, snapshot.shuffleState, after)
        }

        fun close() = driver.close()
    }

    private fun request(server: String, rawIds: List<String>, startIndex: Int = 0) = PlaybackQueueRequest(
        items = rawIds.map { PlaybackQueueItem(ProviderItemId(server, it), 180.seconds) },
        sourceContext = QueueSourceContext(QueueSourceKind.Album, ProviderItemId(server, "album"), "Album"),
        startIndex = startIndex,
        shuffle = false,
    )

    private fun insertion(server: String, rawIds: List<String>, mode: QueueInsertionMode) = PlaybackQueueInsertion(
        items = rawIds.map { PlaybackQueueItem(ProviderItemId(server, it), 180.seconds) },
        sourceContext = QueueSourceContext(QueueSourceKind.Album, ProviderItemId(server, "album"), "Album"),
        mode = mode,
    )
}

/** Counts reads of the persisted queue tables. */
private class QueueReadCountingDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    var queueReads = 0
    var queueRewrites = 0

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        val statement = sql.trimStart().lowercase()
        if (statement.startsWith("delete") && "queue_entry" in statement) {
            queueRewrites += 1
        }
        return delegate.execute(identifier, sql, parameters, binders)
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        val statement = sql.trimStart().lowercase()
        if (statement.startsWith("select") &&
            listOf("queue_state", "queue_entry", "active_queue").any { it in statement }
        ) {
            queueReads += 1
        }
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }
}
