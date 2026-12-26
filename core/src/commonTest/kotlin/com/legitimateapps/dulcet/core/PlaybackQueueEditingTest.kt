package com.legitimateapps.dulcet.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Queue editing (§14.1, §14.2) and gapless preload registration (§12.8) in the core. */
class PlaybackQueueEditingTest {
    @Test
    fun playNextInsertsAfterTheCurrentEntryInTheGivenOrderWithoutTouchingTheSession() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b", "c"), startIndex = 1))
        val session = assertNotNull(started.startDirective).playbackSessionId

        val edited = fixture.controller.enqueue(insertion(listOf("x", "y"), QueueInsertionMode.PlayNext))

        assertEquals(listOf("a", "b", "x", "y", "c"), edited.snapshot.rawIds())
        assertEquals(1, edited.snapshot.currentIndex)
        assertNull(edited.startDirective)
        assertEquals(session, edited.snapshot.currentSession?.playbackSessionId)
        assertEquals(listOf("a", "b", "x", "y", "c"), fixture.reopenedRawIds())
        fixture.driver.close()
    }

    @Test
    fun playLaterAppendsInTheGivenOrder() {
        val fixture = fixture()
        fixture.controller.replaceAndStart(request(listOf("a", "b")))

        val edited = fixture.controller.enqueue(insertion(listOf("x", "y"), QueueInsertionMode.Append))

        assertEquals(listOf("a", "b", "x", "y"), edited.snapshot.rawIds())
        assertEquals(0, edited.snapshot.currentIndex)
        fixture.driver.close()
    }

    @Test
    fun playNextWhileShuffledGoesImmediatelyAfterTheCurrentEntryAndUnshuffleKeepsIt() {
        val fixture = fixture(shuffleSeed = 71)
        val started = fixture.controller.replaceAndStart(
            request(listOf("a", "b", "c", "d"), shuffle = true),
        )
        val current = started.snapshot.rawIds()[0]

        val edited = fixture.controller.enqueue(insertion(listOf("x"), QueueInsertionMode.PlayNext))

        assertEquals(listOf(current, "x"), edited.snapshot.rawIds().take(2))
        val unshuffled = fixture.controller.setShuffle(false)
        assertEquals(5, unshuffled.snapshot.entries.size)
        assertEquals(current, unshuffled.snapshot.rawIds()[unshuffled.snapshot.currentIndex!!])
        fixture.driver.close()
    }

    @Test
    fun songsFoundLateComeInAtTheirPlaceInTheList() {
        val fixture = fixture()
        val order = listOf("a", "b", "c", "d", "e")
        val context = request(listOf("c")).sourceContext
        fixture.controller.replaceAndStart(request(listOf("b", "d")))
        fixture.controller.enqueue(insertion(listOf("own"), QueueInsertionMode.PlayNext))

        fun place(vararg ids: String) = fixture.controller.place(
            ids.map { order.indexOf(it) to request(listOf(it)).items.single() }, order, context,
        )
        // What the person chose to play next stays next.
        place("c", "e")
        val edited = place("a")

        assertEquals(listOf("a", "b", "own", "c", "d", "e"), edited.snapshot.rawIds())
        assertEquals("b", edited.snapshot.rawIds()[edited.snapshot.currentIndex!!])
        assertNull(edited.startDirective)
        assertEquals(edited.snapshot.rawIds(), fixture.reopenedRawIds())

        // A list with a song twice.
        fixture.controller.replaceAndStart(request(listOf("a", "a", "d")))
        fixture.controller.place(listOf(1 to request(listOf("c")).items.single()), listOf("a", "c", "a", "d"), context)
        assertEquals(listOf("a", "c", "a", "d"), fixture.reopenedRawIds())

        // Heard shuffled; with Shuffle off the list has its own order.
        fixture.controller.replaceAndStart(request(listOf("b", "d"), shuffle = true))
        assertEquals(order.toSet(), place("a", "c", "e").snapshot.rawIds().toSet())
        fixture.controller.setShuffle(false)
        assertEquals(order, fixture.reopenedRawIds())

        // A song of the list chosen to play next as well isn't its place in the list.
        fixture.controller.replaceAndStart(request(listOf("a", "c", "e")))
        fixture.controller.enqueue(insertion(listOf("c"), QueueInsertionMode.PlayNext).copy(sourceContext = context))
        place("d")
        assertEquals(listOf("a", "c", "c", "d", "e"), fixture.reopenedRawIds())

        // The person has put on something else meanwhile.
        fixture.controller.replaceAndStart(request(listOf("x", "y")))
        place("c")
        assertEquals(listOf("x", "y"), fixture.reopenedRawIds())
        fixture.driver.close()
    }

    @Test
    fun turningShuffleOffOnAPlayNextSongKeepsUpNextOrderAndRemainingSongs() {
        val fixture = fixture(shuffleSeed = 71)
        fixture.controller.replaceAndStart(request(listOf("a", "b", "c", "d"), startIndex = 1))
        fixture.controller.setShuffle(true)
        fixture.controller.enqueue(insertion(listOf("x", "y"), QueueInsertionMode.PlayNext))
        fixture.controller.enqueue(insertion(listOf("z"), QueueInsertionMode.PlayNext))
        fixture.controller.enqueue(insertion(listOf("tail"), QueueInsertionMode.Append))

        fixture.controller.next()
        val unshuffled = fixture.controller.setShuffle(false).snapshot

        assertEquals(listOf("a", "b", "z", "x", "y", "c", "d", "tail"), unshuffled.rawIds())
        assertEquals(2, unshuffled.currentIndex)
        fixture.driver.close()
    }

    @Test
    fun enqueueWithoutAnActiveQueueIsAnInputError() {
        val fixture = fixture()
        assertFailsWith<IllegalArgumentException> {
            fixture.controller.enqueue(insertion(listOf("x"), QueueInsertionMode.Append))
        }
        fixture.driver.close()
    }

    @Test
    fun moveReordersPersistsAndTheCurrentIndexFollowsTheCurrentEntry() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b", "c", "d"), startIndex = 1))
        val session = assertNotNull(started.startDirective).playbackSessionId
        val d = started.snapshot.entries[3].queueEntryId

        val movedBeforeCurrent = fixture.controller.move(d, 0)

        assertEquals(listOf("d", "a", "b", "c"), movedBeforeCurrent.snapshot.rawIds())
        assertEquals(2, movedBeforeCurrent.snapshot.currentIndex)
        assertEquals(session, movedBeforeCurrent.snapshot.currentSession?.playbackSessionId)
        assertEquals(listOf("d", "a", "b", "c"), fixture.reopenedRawIds())

        val a = started.snapshot.entries[0].queueEntryId
        val movedAfterCurrent = fixture.controller.move(a, 3)
        assertEquals(listOf("d", "b", "c", "a"), movedAfterCurrent.snapshot.rawIds())
        assertEquals(1, movedAfterCurrent.snapshot.currentIndex)
        fixture.driver.close()
    }

    @Test
    fun moveWhileShuffledChangesOnlyThePlaybackOrder() {
        val fixture = fixture(shuffleSeed = 71)
        val started = fixture.controller.replaceAndStart(
            request(listOf("a", "b", "c", "d", "e"), shuffle = true),
        )
        val order = started.snapshot.rawIds()
        val last = started.snapshot.entries.last().queueEntryId

        val moved = fixture.controller.move(last, 1)

        assertEquals(listOf(order[0], order[4], order[1], order[2], order[3]), moved.snapshot.rawIds())
        assertEquals(
            listOf("a", "b", "c", "d", "e"),
            fixture.controller.setShuffle(false).snapshot.rawIds(),
        )
        fixture.driver.close()
    }

    @Test
    fun aBlockMovesInPlaybackOrderAndLeavesTheUnshuffledOrderAlone() {
        for (shuffle in listOf(false, true)) {
            val fixture = fixture(shuffleSeed = 71)
            val controller = fixture.controller
            val original = controller.replaceAndStart(request(listOf("a", "b", "c", "d", "e", "f", "g"))).snapshot
            val before = if (shuffle) controller.setShuffle(true).snapshot else original
            val rows = before.entries
            val moved = controller.moveAll(
                setOf(rows[5].queueEntryId, rows[1].queueEntryId, rows[0].queueEntryId, QueueEntryId("gone")),
                beforeEntryId = rows[3].queueEntryId,
            ).snapshot

            assertEquals(listOf(0, 2, 1, 5, 3, 4, 6).map(rows::get), moved.entries)
            assertEquals(before.currentSession, moved.currentSession)
            assertEquals(moved.rawIds(), fixture.reopenedRawIds())
            if (shuffle) assertEquals(original.entries, controller.setShuffle(false).snapshot.entries)
            fixture.driver.close()
        }
    }

    @Test
    fun moveRejectsAnUnknownEntryAndAnOutOfRangeTarget() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b")))
        assertFailsWith<IllegalArgumentException> {
            fixture.controller.move(QueueEntryId("queue-entry:missing"), 0)
        }
        assertFailsWith<IllegalArgumentException> {
            fixture.controller.move(started.snapshot.entries[1].queueEntryId, 2)
        }
        assertEquals(listOf("a", "b"), fixture.reopenedRawIds())
        fixture.driver.close()
    }

    @Test
    fun removingSeveralKeepsTheOtherCopyAndTheCurrentEntryInBothOrders() {
        for (shuffle in listOf(false, true)) {
            val fixture = fixture(shuffleSeed = 71)
            val controller = fixture.controller
            val original = controller.replaceAndStart(request(listOf("a", "b", "a", "c", "d", "e"), startIndex = 1)).snapshot
            val before = if (shuffle) controller.setShuffle(true).snapshot else original
            val ids = original.entries.map { it.queueEntryId }
            val removed = setOf(ids[0], ids[4])
            val edited = controller.removeAll(removed + ids[1] + QueueEntryId("gone")).snapshot

            assertEquals(before.entries.filterNot { it.queueEntryId in removed }, edited.entries)
            assertEquals(0, edited.currentIndex)
            assertEquals(before.currentSession, edited.currentSession)
            assertEquals(edited.rawIds(), fixture.reopenedRawIds())
            val restored = if (shuffle) controller.setShuffle(false).snapshot else edited
            assertEquals(listOf(ids[1], ids[2], ids[3], ids[5]), restored.entries.map { it.queueEntryId })
            fixture.driver.close()
        }
    }

    @Test
    fun aRefusedPositionWriteRollsBackTheWholeRemoval() {
        val fixture = fixture()
        val before = fixture.controller.replaceAndStart(request(listOf("a", "b", "c", "d"), startIndex = 1)).snapshot
        fixture.driver.execute(null, "CREATE TRIGGER refuse_position BEFORE UPDATE OF current_position ON queue_state " +
            "BEGIN SELECT RAISE(ABORT, 'refused'); END", 0)

        assertFails { fixture.controller.removeAll(setOf(before.entries.first().queueEntryId, before.entries.last().queueEntryId)) }

        assertEquals(before, fixture.controller.snapshot())
        assertEquals(before.rawIds(), fixture.reopenedRawIds())
        fixture.driver.close()
    }

    @Test
    fun aSingleRemovalNeverReinsertsTheRemainingSongs() {
        val fixture = fixture(shuffleSeed = 71)
        val controller = fixture.controller
        val original = controller.replaceAndStart(request(listOf("a", "b", "c", "d", "e"), startIndex = 1)).snapshot
        val shuffled = controller.setShuffle(true).snapshot
        fixture.driver.execute(null, "CREATE TRIGGER refuse_insert BEFORE INSERT ON queue_entry " +
            "BEGIN SELECT RAISE(ABORT, 'unexpected rewrite'); END", 0)

        val removed = controller.remove(original.entries.first().queueEntryId).snapshot

        assertEquals(shuffled.entries.drop(1), removed.entries)
        assertEquals(0, removed.currentIndex)
        fixture.driver.execute(null, "DROP TRIGGER refuse_insert", 0)
        assertEquals(original.entries.drop(1), controller.setShuffle(false).snapshot.entries)
        fixture.driver.close()
    }

    @Test
    fun removeClosesTheGapAndRefusesTheCurrentEntry() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b", "c"), startIndex = 1))

        val removed = fixture.controller.remove(started.snapshot.entries[0].queueEntryId)

        assertEquals(listOf("b", "c"), removed.snapshot.rawIds())
        assertEquals(0, removed.snapshot.currentIndex)
        assertFailsWith<IllegalArgumentException> {
            fixture.controller.remove(started.snapshot.entries[1].queueEntryId)
        }
        assertEquals(listOf("b", "c"), fixture.reopenedRawIds())
        fixture.driver.close()
    }

    @Test
    fun clearUpcomingKeepsPlayedEntriesAndTheCurrentOne() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b", "c", "d"), startIndex = 1))
        val session = assertNotNull(started.startDirective).playbackSessionId

        val cleared = fixture.controller.clearUpcoming()

        assertEquals(listOf("a", "b"), cleared.snapshot.rawIds())
        assertEquals(1, cleared.snapshot.currentIndex)
        assertEquals(session, cleared.snapshot.currentSession?.playbackSessionId)
        assertEquals(listOf("a", "b"), fixture.reopenedRawIds())
        fixture.driver.close()
    }

    @Test
    fun aJumpFollowsTheChosenEntryIfAnotherWriterMovesItBeforeTheStart() {
        var edit: (() -> Unit)? = null
        val fixture = fixture {
            edit?.invoke()
            edit = null
            true
        }
        val before = fixture.controller.replaceAndStart(request(listOf("a", "b", "c"))).snapshot
        val chosen = before.entries[1].queueEntryId
        edit = { PersistentQueueStore(fixture.database).move(SERVER, chosen, 0) }

        val jump = fixture.controller.jumpTo(chosen)

        assertEquals(chosen, jump.startDirective?.queueEntryId)
        assertEquals(0, jump.snapshot.currentIndex)
        val stored = PersistentQueueStore(fixture.database).load(SERVER)
        assertEquals(chosen, stored.entries[assertNotNull(stored.currentIndex)].queueEntryId)
        fixture.driver.close()
    }

    @Test
    fun jumpToStartsANewSessionAndFinalizesTheOutgoingOne() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b", "c")))
        val first = assertNotNull(started.startDirective)
        val listened = fixture.playPast(first.attemptId, 100)

        val jumped = fixture.controller.jumpTo(started.snapshot.entries[2].queueEntryId)
        val directive = assertNotNull(jumped.startDirective)

        assertEquals("c", directive.itemId.rawId)
        assertEquals(2, jumped.snapshot.currentIndex)
        assertNotEquals(first.playbackSessionId, directive.playbackSessionId)
        // The outgoing session crossed its threshold once; finalizing it must not submit again.
        assertEquals(listOf("a"), (listened + jumped.effects).submittedRawIds())
        fixture.driver.close()
    }

    @Test
    fun aRegisteredPreloadTakesOverAtTheBoundaryWithExactlyOnePlayPerSession() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b")))
        val first = assertNotNull(started.startDirective)
        val listenedA = fixture.playPast(first.attemptId, 100)

        val preload = fixture.controller.preloadNext(first.playbackSessionId)
        val next = assertNotNull(preload.preloadDirective)
        assertNull(preload.startDirective)
        assertEquals("b", next.itemId.rawId)
        assertNotEquals(first.playbackSessionId, next.playbackSessionId)
        // Registering is not starting: the current session is still the first one.
        assertEquals(first.playbackSessionId, preload.snapshot.currentSession?.playbackSessionId)
        // A second request for the same next entry registers nothing new.
        assertNull(fixture.controller.preloadNext(first.playbackSessionId).preloadDirective)

        val ended = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.EndedNaturally(first.attemptId, 180.seconds),
        )
        // The engine owns the boundary: nothing is started, so nothing is stopped and re-prepared.
        assertNull(ended.startDirective)
        assertEquals(0, ended.snapshot.currentIndex)

        val advanced = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.AdvancedToPreloaded(first.attemptId, next.attemptId),
        )
        assertEquals(1, advanced.snapshot.currentIndex)
        assertEquals(next.playbackSessionId, advanced.snapshot.currentSession?.playbackSessionId)

        // The preloaded session is a real session: it accrues and submits on its own.
        val listenedB = fixture.playPast(next.attemptId, 100)
        val finished = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.EndedNaturally(next.attemptId, 180.seconds),
        )
        val submitted = (listenedA + ended.effects + advanced.effects + listenedB + finished.effects)
            .submittedRawIds()
        assertEquals(listOf("a", "b"), submitted, "exactly one play per session across the boundary")
        fixture.driver.close()
    }

    @Test
    fun anEditThatChangesTheNextEntryDiscardsThePreloadAndTheBoundaryStartsNormally() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b", "c")))
        val first = assertNotNull(started.startDirective)
        val next = assertNotNull(fixture.controller.preloadNext(first.playbackSessionId).preloadDirective)
        assertEquals("b", next.itemId.rawId)

        // An edit that does NOT change what plays next keeps the preload.
        val appended = fixture.controller.enqueue(insertion(listOf("z"), QueueInsertionMode.Append))
        assertNull(appended.discardedPreloadAttemptId)

        val c = started.snapshot.entries[2].queueEntryId
        val moved = fixture.controller.move(c, 1)
        assertEquals(next.attemptId, moved.discardedPreloadAttemptId)

        val ended = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.EndedNaturally(first.attemptId, 180.seconds),
        )
        val directive = assertNotNull(ended.startDirective, "without a preload the core starts the next entry")
        assertEquals("c", directive.itemId.rawId)
        // A late advance into the discarded preload cannot move the queue.
        val late = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.AdvancedToPreloaded(first.attemptId, next.attemptId),
        )
        assertEquals(1, late.snapshot.currentIndex)
        assertEquals(directive.playbackSessionId, late.snapshot.currentSession?.playbackSessionId)
        fixture.driver.close()
    }

    @Test
    fun anOwnerDiscardFallsBackToAFreshStartAtTheBoundary() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b")))
        val first = assertNotNull(started.startDirective)
        val next = assertNotNull(fixture.controller.preloadNext(first.playbackSessionId).preloadDirective)

        val discarded = fixture.controller.discardPreload(next.attemptId)
        assertEquals(next.attemptId, discarded.discardedPreloadAttemptId)

        val ended = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.EndedNaturally(first.attemptId, 180.seconds),
        )
        assertEquals("b", assertNotNull(ended.startDirective).itemId.rawId)
        fixture.driver.close()
    }

    @Test
    fun aNextItemWithASavedPositionIsPreloadedAndTheHandoverClearsThatPosition() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b")))
        val first = assertNotNull(started.startDirective)
        val b = ProviderItemId(SERVER.value, "b")
        // "b" was skipped part-way through earlier: its saved position must not cost it the gapless start.
        fixture.resumePositions.save(b, 41.seconds)

        val preload = assertNotNull(fixture.controller.preloadNext(first.playbackSessionId).preloadDirective)
        assertEquals("b", preload.itemId.rawId)
        assertNull(preload.resumePosition, "a preloaded item plays from the top")

        val advanced = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.AdvancedToPreloaded(first.attemptId, preload.attemptId),
        )
        assertEquals(1, advanced.snapshot.currentIndex)
        val clears = advanced.effects.filterIsInstance<PlaybackCoreEffect.ClearResumePosition>()
        assertEquals(listOf(b), clears.map { it.itemId }, "the handover clears the position it did not resume")
        assertEquals(
            advanced.effects.lastIndex,
            advanced.effects.indexOf(clears.single()),
            "the clear follows the outgoing session's own effects",
        )
        fixture.driver.close()
    }

    @Test
    fun theSameSongQueuedTwiceIsPreloadedAfterItsOwnSavedPositionAndTheHandoverClearsIt() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "a")))
        val first = assertNotNull(started.startDirective)
        val a = ProviderItemId(SERVER.value, "a")
        // The playing entry's own cadence save names the same item the next entry plays.
        fixture.resumePositions.save(a, 30.seconds)

        val preload = assertNotNull(fixture.controller.preloadNext(first.playbackSessionId).preloadDirective)
        assertEquals("a", preload.itemId.rawId)
        assertNotEquals(first.queueEntryId, preload.queueEntryId, "the preload is the second entry, not the first")
        assertNull(preload.resumePosition)

        val ended = fixture.controller.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(first.attemptId, 180.seconds))
        val advanced = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.AdvancedToPreloaded(first.attemptId, preload.attemptId),
        )
        assertEquals(1, advanced.snapshot.currentIndex)
        val resumeEffects = (ended.effects + advanced.effects).filter {
            it is PlaybackCoreEffect.ClearResumePosition || it is PlaybackCoreEffect.PersistResumePosition
        }
        assertEquals(PlaybackCoreEffect.ClearResumePosition(a), resumeEffects.last(), "the item ends cleared: $resumeEffects")
        fixture.driver.close()
    }

    @Test
    fun preloadDeclinesWhenNothingFollowsAndUnderRepeatOne() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b")))
        val first = assertNotNull(started.startDirective)

        fixture.controller.cycleRepeatMode() // all
        fixture.controller.cycleRepeatMode() // one
        assertNull(fixture.controller.preloadNext(first.playbackSessionId).preloadDirective)
        fixture.controller.cycleRepeatMode() // off

        val last = assertNotNull(fixture.controller.next().startDirective)
        assertNull(fixture.controller.preloadNext(last.playbackSessionId).preloadDirective)
        // A stale session cannot register a preload.
        assertNull(fixture.controller.preloadNext(first.playbackSessionId).preloadDirective)
        fixture.driver.close()
    }

    @Test
    fun repeatAllPreloadsTheHeadAfterTheLastEntry() {
        val fixture = fixture()
        fixture.controller.replaceAndStart(request(listOf("a", "b")))
        fixture.controller.cycleRepeatMode() // all
        val last = assertNotNull(fixture.controller.next().startDirective)

        val preload = assertNotNull(fixture.controller.preloadNext(last.playbackSessionId).preloadDirective)
        assertEquals("a", preload.itemId.rawId)
        fixture.controller.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(last.attemptId, 180.seconds))
        val advanced = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.AdvancedToPreloaded(last.attemptId, preload.attemptId),
        )
        assertEquals(0, advanced.snapshot.currentIndex)
        fixture.driver.close()
    }

    @Test
    fun nextGoesOnWithThePreloadAndStartsNothing() = (0..2).forEach { reports ->
        val fixture = fixture()
        val (first, preload) = fixture.playingWithPreload("a", "b", "c", reports = reports)

        val next = fixture.controller.next(takesOverPreloaded = true)

        assertEquals(preload.attemptId, next.takeOverAttemptId)
        assertNull(next.startDirective, "a start would open the entry a second time")
        assertNull(next.discardedPreloadAttemptId)
        assertEquals(1, next.snapshot.currentIndex)
        assertEquals(preload.playbackSessionId, next.snapshot.currentSession?.playbackSessionId)
        // The engine takes over after the queue has: what it still says of the skipped entry is over.
        listOf(
            PlaybackEngineEvent.Skipped(first.attemptId, 30.seconds, PlaybackSkipReason.User),
            PlaybackEngineEvent.EndedNaturally(first.attemptId, 180.seconds),
            PlaybackEngineEvent.AdvancedToPreloaded(first.attemptId, preload.attemptId),
        ).forEach { late ->
            val after = fixture.controller.recordPlaybackEvent(late)
            assertEquals(emptyList(), after.effects)
            assertNull(after.startDirective)
            assertEquals(1, after.snapshot.currentIndex)
        }
        // Next again at once, before the entry has made a sound: the one after it, afresh.
        val third = assertNotNull(fixture.controller.next(takesOverPreloaded = true).startDirective)
        assertEquals("c", third.itemId.rawId)
        val back = assertNotNull(fixture.controller.previous().startDirective)
        assertEquals("b", back.itemId.rawId)
        assertNotEquals(preload.playbackSessionId, back.playbackSessionId)
        fixture.driver.close()
    }

    /** What is written down does not depend on how the next entry begins. */
    @Test
    fun aSkipOntoThePreloadRecordsWhatAFreshStartRecords() {
        listOf(20 to emptyList(), 100 to listOf("a")).forEach { (heard, plays) ->
            val (fresh, takenOver) = listOf(false, true).map { takesOver ->
                val fixture = fixture()
                val (first, _) = fixture.playingWithPreload("a", "b")
                val listened = fixture.playPast(first.attemptId, heard)
                val next = fixture.controller.next(takesOverPreloaded = takesOver)
                assertEquals(takesOver, next.takeOverAttemptId != null)
                val second = assertNotNull(next.snapshot.currentSession).currentAttempt.attemptId
                val rest = fixture.playPast(second, 100)
                fixture.driver.close()
                assertEquals(plays + "b", (listened + next.effects + rest).submittedRawIds(), "$heard s, $takesOver")
                next.effects
            }
            assertEquals(fresh, takenOver, "the position that is kept, the one that is cleared, and the play")
            assertEquals(1, takenOver.filterIsInstance<PlaybackCoreEffect.PersistResumePosition>().size)
        }
    }

    @Test
    fun everyOtherNextStartsTheEntryAfresh() {
        fun fresh(name: String, expected: String = "b",
            skip: PlaybackQueueController.(AttemptId) -> PlaybackQueueTransition) {
            val fixture = fixture()
            val (first, preload) = fixture.playingWithPreload("a", "b", "c")
            val after = fixture.controller.skip(preload.attemptId)
            assertNull(after.takeOverAttemptId, name)
            val start = assertNotNull(after.startDirective, name)
            assertEquals(expected, start.itemId.rawId, name)
            assertNotEquals(preload.playbackSessionId, start.playbackSessionId, name)
            val late = fixture.controller.recordPlaybackEvent(
                PlaybackEngineEvent.AdvancedToPreloaded(first.attemptId, preload.attemptId),
            )
            assertEquals(start.playbackSessionId, late.snapshot.currentSession?.playbackSessionId, name)
            fixture.driver.close()
        }
        fresh("an engine that cannot, or does not hold it open yet") { next() }
        fresh("the preload failed") { preload ->
            recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(preload, DomainError.Transport.Unreachable))
            next(takesOverPreloaded = true)
        }
        fresh("while paused") { next(shouldAutoPlay = false, takesOverPreloaded = true) }
        fresh("another entry since an edit", expected = "c") {
            remove(snapshot().entries[1].queueEntryId)
            next(takesOverPreloaded = true)
        }
        fresh("the timer stops at this entry's end") {
            setStopPoint(PlaybackStopPoint.EndOfCurrentEntry)
            next(takesOverPreloaded = true)
        }
        fresh("the preload was given up") { preload ->
            discardPreload(preload)
            next(takesOverPreloaded = true)
        }
    }

    /** The song ends while the person presses Next: they hear the one after it, never the one behind that. */
    @Test
    fun nextAtTheHeldEndGoesOnWithThePreload() {
        val fixture = fixture()
        val (first, preload) = fixture.playingWithPreload("a", "b", "c")
        val listened = fixture.playPast(first.attemptId, 170)
        val ended = fixture.controller.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(first.attemptId, 180.seconds))

        val next = fixture.controller.next(takesOverPreloaded = true)

        assertEquals(preload.attemptId, next.takeOverAttemptId)
        val late = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.AdvancedToPreloaded(first.attemptId, preload.attemptId),
        )
        assertEquals(1, late.snapshot.currentIndex)
        assertEquals(listOf("a"), (listened + ended.effects + next.effects + late.effects).submittedRawIds())
        // Nothing is held any more: the engine's refusal starts the entry afresh, and only that.
        val again = assertNotNull(fixture.controller.replayCurrent().startDirective)
        assertEquals("b", again.itemId.rawId)
        fixture.driver.close()
    }

    @Test
    fun aPreloadDiscardedAfterTheHeldEndStartsTheNextEntryItself() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b", "c")))
        val first = assertNotNull(started.startDirective)
        val preload = assertNotNull(fixture.controller.preloadNext(first.playbackSessionId).preloadDirective)
        val held = fixture.controller.recordPlaybackEvent(
            PlaybackEngineEvent.EndedNaturally(first.attemptId, 180.seconds),
        )
        assertNull(held.startDirective, "the end is held for the preload")

        // The preload fails at the boundary: no AdvancedToPreloaded will ever come.
        val discarded = fixture.controller.discardPreload(preload.attemptId)

        val next = assertNotNull(discarded.startDirective, "otherwise playback silently stops")
        assertEquals("b", next.itemId.rawId)
        assertNotEquals(preload.attemptId, next.attemptId)
        assertEquals(preload.attemptId, discarded.discardedPreloadAttemptId)
        assertEquals(1, discarded.snapshot.currentIndex)
        fixture.driver.close()
    }

    @Test
    fun anEditBetweenTheHeldEndAndTheAdvanceStartsTheNewNextEntry() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "b", "c")))
        val first = assertNotNull(started.startDirective)
        val preload = assertNotNull(fixture.controller.preloadNext(first.playbackSessionId).preloadDirective)
        fixture.controller.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(first.attemptId, 180.seconds))

        val moved = fixture.controller.move(started.snapshot.entries[2].queueEntryId, 1)

        assertEquals(preload.attemptId, moved.discardedPreloadAttemptId)
        assertEquals("c", assertNotNull(moved.startDirective).itemId.rawId)
        // Without a held end an edit starts nothing; a discard without a hold starts nothing.
        val again = fixture.controller.discardPreload(preload.attemptId)
        assertNull(again.startDirective)
        fixture.driver.close()
    }

    @Test
    fun playNextWithoutACurrentEntryKeepsTheGivenOrder() {
        val fixture = fixture()
        val started = fixture.controller.replaceAndStart(request(listOf("a", "missing")))
        // Restoration clears an unresolvable selection but keeps the queue.
        PersistentQueueStore(fixture.database).setCurrentIndex(SERVER, null)
        assertNotNull(started.snapshot)

        val edited = fixture.controller.enqueue(insertion(listOf("x", "y", "z"), QueueInsertionMode.PlayNext))

        assertEquals(listOf("a", "missing", "x", "y", "z"), edited.snapshot.rawIds())
        fixture.driver.close()
    }

    /** Drives [seconds] of progressing playback and returns every effect the core produced. */
    private fun Fixture.playPast(attemptId: AttemptId, seconds: Int): List<PlaybackCoreEffect> {
        val effects = mutableListOf<PlaybackCoreEffect>()
        effects += controller.recordPlaybackEvent(
            PlaybackEngineEvent.Ready(attemptId, 180.seconds, PlaybackSeekability.Seekable),
        ).effects
        effects += controller.recordPlaybackEvent(
            PlaybackEngineEvent.PlaybackProgressBegan(
                attemptId,
                PlaybackWallClockTime(1_788_000_000_000 + monotonicSeconds * 1_000L),
                Duration.ZERO,
            ),
        ).effects
        for (second in 1..seconds) {
            effects += controller.recordPlaybackEvent(
                PlaybackEngineEvent.PositionChanged(
                    attemptId,
                    second.seconds,
                    PlaybackMonotonicTime((monotonicSeconds++).seconds),
                ),
            ).effects
        }
        return effects
    }

    private fun List<PlaybackCoreEffect>.submittedRawIds(): List<String> = mapNotNull { effect ->
        ((effect as? PlaybackCoreEffect.RecordPlaybackEvent)?.event as? RecordedPlaybackEvent.SubmittedPlay)
            ?.itemId
            ?.rawId
    }

    private fun fixture(shuffleSeed: Int = 1, canPlay: (ProviderItemId) -> Boolean = { true }): Fixture {
        val driver = createTestDriver()
        val database = DulcetDatabaseStore.open(driver).database
        val resumePositions = PersistentResumePositionStore(database)
        var identity = 0
        return Fixture(
            driver = driver,
            database = database,
            resumePositions = resumePositions,
            controller = PlaybackQueueController(
                queues = PersistentQueueStore(database),
                resumePositions = resumePositions,
                identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
                shuffleRandom = Random(shuffleSeed),
                canPlayItem = canPlay,
            ),
        )
    }

    /** The first entry sounds, and the engine holds the second behind it. */
    private fun Fixture.playingWithPreload(
        vararg rawIds: String,
        /** What the engine has said of the preload: nothing, Preparing, or Ready after it. */
        reports: Int = 2,
    ): Pair<PlaybackQueueStartDirective, PlaybackQueueStartDirective> {
        val first = assertNotNull(controller.replaceAndStart(request(rawIds.toList())).startDirective)
        controller.recordPlaybackEvent(PlaybackEngineEvent.PlaybackProgressBegan(first.attemptId, PlaybackWallClockTime(1), Duration.ZERO))
        val preload = assertNotNull(controller.preloadNext(first.playbackSessionId).preloadDirective)
        if (reports > 0) controller.recordPlaybackEvent(PlaybackEngineEvent.Preparing(preload.attemptId))
        if (reports > 1) controller.recordPlaybackEvent(
            PlaybackEngineEvent.Ready(preload.attemptId, 180.seconds, PlaybackSeekability.Seekable),
        )
        return first to preload
    }

    private fun request(
        rawIds: List<String>,
        startIndex: Int? = 0,
        shuffle: Boolean = false,
    ) = PlaybackQueueRequest(
        items = rawIds.map { PlaybackQueueItem(ProviderItemId(SERVER.value, it), 180.seconds) },
        sourceContext = QueueSourceContext(
            kind = QueueSourceKind.Album,
            sourceId = ProviderItemId(SERVER.value, "album"),
            displayName = "Album",
        ),
        startIndex = if (shuffle) null else startIndex,
        shuffle = shuffle,
    )

    private fun insertion(rawIds: List<String>, mode: QueueInsertionMode) = PlaybackQueueInsertion(
        items = rawIds.map { PlaybackQueueItem(ProviderItemId(SERVER.value, it), 180.seconds) },
        sourceContext = QueueSourceContext(
            kind = QueueSourceKind.Search,
            sourceId = null,
            displayName = "Search",
        ),
        mode = mode,
    )

    private fun PlaybackQueueSnapshot.rawIds(): List<String> = entries.map { it.itemId.rawId }

    private class Fixture(
        val driver: app.cash.sqldelight.db.SqlDriver,
        val database: com.legitimateapps.dulcet.database.DulcetDatabase,
        val resumePositions: PersistentResumePositionStore,
        val controller: PlaybackQueueController,
    ) {
        var monotonicSeconds = 1

        fun reopenedRawIds(): List<String> =
            PersistentQueueStore(database).load(SERVER).entries.map { it.providerItemId.rawId }
    }

    private companion object {
        val SERVER = ServerId("server:queue-editing")
    }
}
