package com.legitimateapps.dulcet.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** Drives the queue with a changing local-file set, without treating absence as a failed listen. */
class PlaybackQueueOfflineTest {
    @Test
    fun shuffleAndRowSelectionUseOnlyItemsThatCanPlay() = withQueue { queue, available ->
        available += listOf("saved-a", "cached-b")
        val shuffled = queue.replaceAndStart(request(listOf("remote", "saved-a", "cached-b"), shuffle = true))
        assertEquals(setOf("saved-a", "cached-b"), shuffled.snapshot.entries.map { it.itemId.rawId }.toSet())
        assertNotNull(shuffled.startDirective)

        // Filtering preserves the selected original row's identity despite its changed index.
        val selected = queue.replaceAndStart(request(listOf("remote", "saved-a", "cached-b"), start = 2))
        assertEquals("cached-b", selected.startDirective?.itemId?.rawId)
        val refused = queue.replaceAndStart(request(listOf("remote", "saved-a"), start = 0))
        assertNull(refused.startDirective)
        assertEquals(selected.snapshot.entries, refused.snapshot.entries)
    }

    @Test
    fun aPersonsPlayMayAskAServerThatLastFailedAndKeepsTheWholeQueue() = withQueue { queue, available ->
        available += "saved"
        val ids = listOf("remote-a", "remote-b", "saved")
        val played = queue.replaceAndStart(request(ids, start = 1), allowUnavailable = true)
        assertEquals("remote-b", played.startDirective?.itemId?.rawId)
        assertEquals(ids, played.snapshot.entries.map { it.itemId.rawId })

        val row = played.snapshot.entries.first()
        assertNull(queue.jumpTo(row.queueEntryId).startDirective)
        assertEquals("remote-a", queue.jumpTo(row.queueEntryId, allowUnavailable = true).startDirective?.itemId?.rawId)
        // Only that action asks: what follows it stays with what can play now.
        assertEquals("saved", queue.next().startDirective?.itemId?.rawId)

        val shuffled = queue.replaceAndStart(request(ids, shuffle = true), allowUnavailable = true)
        assertEquals("saved", shuffled.startDirective?.itemId?.rawId, "Shuffle opens with a song that can play now")
        assertEquals(0, shuffled.snapshot.currentIndex)
        assertEquals(ids.toSet(), shuffled.snapshot.entries.map { it.itemId.rawId }.toSet())
        val restored = queue.setShuffle(false).snapshot
        assertEquals(ids, restored.entries.map { it.itemId.rawId })
        assertEquals("saved", restored.entries[assertNotNull(restored.currentIndex)].itemId.rawId)
    }

    @Test
    fun aChosenSongTheServerCannotGiveStaysInsteadOfStartingAnother() = withQueue { queue, available ->
        available += "saved"
        val unreachable = DomainError.Transport.Unreachable
        val chosen = assertNotNull(
            queue.replaceAndStart(request(listOf("remote", "saved")), allowUnavailable = true).startDirective)
        val failed = queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(chosen.attemptId, unreachable))
        assertNull(failed.startDirective)
        assertEquals(0, failed.snapshot.currentIndex)
        assertEquals(true, failed.snapshot.canSkipPastCurrent, "Skip still leads to the saved song")
        val retried = assertNotNull(queue.retryCurrent(allowUnavailableCurrent = true).startDirective)
        assertNull(queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(retried.attemptId, unreachable)).startDirective)
        assertEquals("saved", queue.next().startDirective?.itemId?.rawId)

        // Once the server gives the chosen song, losing it later goes on with what can play.
        val heard = assertNotNull(
            queue.replaceAndStart(request(listOf("remote", "saved")), allowUnavailable = true).startDirective)
        queue.recordPlaybackEvent(PlaybackEngineEvent.PlaybackProgressBegan(heard.attemptId, PlaybackWallClockTime(1), 0.seconds))
        val lost = queue.recordPlaybackEvent(
            PlaybackEngineEvent.FailedAfterPartial(heard.attemptId, 40.seconds, unreachable))
        assertEquals("saved", lost.startDirective?.itemId?.rawId)
    }

    @Test
    fun selectingTheSecondOccurrenceOfADuplicateRetainsItsQueuePositionAfterFiltering() = withQueue { queue, available ->
        available += "duplicate"
        val started = queue.replaceAndStart(request(listOf("remote", "duplicate", "duplicate"), start = 2))
        assertEquals(1, started.snapshot.currentIndex)
        assertEquals(started.snapshot.entries[1].queueEntryId, started.startDirective?.queueEntryId)
    }

    @Test
    fun goingOfflineSkipsAnyNumberOfUnavailableEntriesForPreloadNextAndPrevious() = withQueue { queue, available ->
        val ids = listOf("first") + (1..8).map { "remote-$it" } + "last"
        available += ids
        val start = assertNotNull(queue.replaceAndStart(request(ids)).startDirective)
        available.retainAll(setOf("first", "last"))

        val preload = assertNotNull(queue.preloadNext(start.playbackSessionId).preloadDirective)
        assertEquals("last", preload.itemId.rawId)
        val next = queue.next()
        assertEquals("last", next.startDirective?.itemId?.rawId)
        assertEquals("first", queue.previous().startDirective?.itemId?.rawId)
        // An offline skip is eligibility policy, not eight failed playback attempts.
        assertEquals(ids, next.snapshot.entries.map { it.itemId.rawId })
    }

    @Test
    fun naturalCompletionUsesLocalSuccessorAndAllUnavailableRepeatTerminates() = withQueue { queue, available ->
        available += listOf("first", "remote", "last")
        val start = assertNotNull(queue.replaceAndStart(request(listOf("first", "remote", "last"))).startDirective)
        available -= "remote"
        val advanced = queue.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(start.attemptId, 180.seconds))
        assertEquals("last", advanced.startDirective?.itemId?.rawId)
        queue.cycleRepeatMode() // repeat-all
        available.clear()
        val finished = queue.next()
        assertNull(finished.startDirective)
        assertNull(finished.snapshot.currentSession)
        assertEquals(false, finished.snapshot.canSkipPastCurrent)
    }

    @Test
    fun aQueueThatCanWaitForItsServerMovesOnInsteadOfEndingWhenNothingFurtherIsHere() = withQueue { queue, available ->
        queue.waitsForServer = true
        available += listOf("first", "second", "third")
        val start = assertNotNull(queue.replaceAndStart(request(listOf("first", "second", "third"))).startDirective)
        available.clear()
        // The song ends during the dropout: the next one is current, for the owner to hold.
        val second = assertNotNull(
            queue.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(start.attemptId, 180.seconds)).startDirective,
        )
        assertEquals("second", second.itemId.rawId)
        // Next and Previous then move one song, exactly as they do online.
        val third = assertNotNull(queue.nextForSession(second.playbackSessionId, shouldAutoPlay = true).startDirective)
        assertEquals("third", third.itemId.rawId)
        val back = assertNotNull(queue.previousForSession(third.playbackSessionId, shouldAutoPlay = false).startDirective)
        assertEquals("second", back.itemId.rawId)
        assertEquals(false, back.shouldAutoPlay)
        // Its request finding the server away leaves it current rather than ending the queue.
        val failed = queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(back.attemptId, DomainError.Transport.Unreachable))
        assertNull(failed.startDirective)
        assertEquals(back.playbackSessionId, failed.snapshot.currentSession?.playbackSessionId)
        // The last song still ends the queue.
        val last = assertNotNull(queue.nextForSession(back.playbackSessionId, shouldAutoPlay = true).startDirective)
        val finished = queue.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(last.attemptId, 180.seconds))
        assertNull(finished.startDirective)
        assertNull(finished.snapshot.currentSession)
    }

    @Test
    fun repeatOneAndTheEndOfQueueTimerWaitForTheServerToo() = withQueue { queue, available ->
        queue.waitsForServer = true
        val ids = listOf("first", "second")
        available += ids
        val start = assertNotNull(queue.replaceAndStart(request(ids)).startDirective)
        available.clear()
        // The timer stops after the last song, and a dropout does not make this one the last.
        queue.setStopPoint(PlaybackStopPoint.EndOfQueue)
        val second = queue.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(start.attemptId, 180.seconds))
        assertEquals("second", second.startDirective?.itemId?.rawId)
        assertEquals(false, second.stopPointReached)
        val ended = queue.recordPlaybackEvent(
            PlaybackEngineEvent.EndedNaturally(assertNotNull(second.startDirective).attemptId, 180.seconds),
        )
        assertEquals(true, ended.stopPointReached)
        assertNull(ended.startDirective)

        available += ids
        val again = assertNotNull(queue.replaceAndStart(request(ids)).startDirective)
        while (queue.snapshot().repeatMode != QueueRepeatMode.One) queue.cycleRepeatMode()
        available.clear()
        val repeated = queue.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(again.attemptId, 180.seconds))
        assertEquals("first", repeated.startDirective?.itemId?.rawId, "Repeat One is the same song again, once it can play")
    }

    @Test
    fun previousWhileAutoplayLoadsKeepsTheAnswerForTheSameTail() = withQueue { queue, available ->
        val ids = listOf("first", "second", "third")
        available += ids + "picked"
        queue.setAutoplay(true)
        queue.replaceAndStart(request(ids))
        queue.next()
        val key = assertNotNull(queue.takeAutoplayRequest()).key
        assertEquals("first", queue.previous().startDirective?.itemId?.rawId)
        queue.appendAutoplay(key, listOf(PlaybackQueueItem(ProviderItemId("account", "picked"), 180.seconds)))
        assertEquals("picked", queue.snapshot().entries.last().itemId.rawId)
    }

    /** What follows the last chosen song is AutoPlay's, and out of reach: the timer still ends the queue. */
    @Test
    fun theEndOfQueueTimerStopsBeforeAnAutoplaySongThatIsOutOfReach() = withQueue { queue, available ->
        queue.waitsForServer = true
        available += listOf("chosen", "picked")
        queue.setAutoplay(true)
        val start = assertNotNull(queue.replaceAndStart(request(listOf("chosen"))).startDirective)
        queue.appendAutoplay(
            assertNotNull(queue.takeAutoplayRequest()).key,
            listOf(PlaybackQueueItem(ProviderItemId("account", "picked"), 180.seconds)),
        )
        assertEquals(2, queue.snapshot().entries.size, "fixture")
        queue.setStopPoint(PlaybackStopPoint.EndOfQueue)
        available.clear()
        val ended = queue.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(start.attemptId, 180.seconds))
        assertEquals(true, ended.stopPointReached)
        assertNull(ended.startDirective)
        assertNull(ended.snapshot.currentSession, "the queue neither moved nor finished")
    }

    @Test
    fun aSongOnThisDeviceStillComesBeforeWaitingForTheServer() = withQueue { queue, available ->
        queue.waitsForServer = true
        val ids = listOf("first", "remote", "saved")
        available += ids
        val start = assertNotNull(queue.replaceAndStart(request(ids)).startDirective)
        available -= "remote"
        val advanced = queue.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(start.attemptId, 180.seconds))
        assertEquals("saved", advanced.startDirective?.itemId?.rawId)
    }

    @Test
    fun aPreloadedEntryThatBecomesUnavailableIsDiscardedBeforeHandover() = withQueue { queue, available ->
        available += listOf("first", "next", "last")
        val start = assertNotNull(queue.replaceAndStart(request(listOf("first", "next", "last"))).startDirective)
        val preload = assertNotNull(queue.preloadNext(start.playbackSessionId).preloadDirective)
        available -= "next"
        val replacement = queue.preloadNext(start.playbackSessionId)
        assertEquals(preload.attemptId, replacement.discardedPreloadAttemptId)
        assertEquals("last", replacement.preloadDirective?.itemId?.rawId)
    }

    @Test
    fun anObservedServerOutageContinuesOntoLocalMusicWithoutChangingAccountFailurePolicy() = withQueue { queue, available ->
        val ids = listOf("streaming") + (1..8).map { "remote-$it" } + "local"
        available += ids
        val first = assertNotNull(queue.replaceAndStart(request(ids)).startDirective)
        // The owner observes connection refusal, updating reachability before delivering its event.
        available.retainAll(setOf("local"))
        val offline = queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(first.attemptId, DomainError.Transport.Unreachable))
        assertEquals("local", offline.startDirective?.itemId?.rawId)
        val local = assertNotNull(offline.startDirective)
        // An account error remains owned by the account while that item is considered reachable.
        val stillOnline = queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(local.attemptId, DomainError.Transport.Unreachable))
        assertNull(stillOnline.startDirective)
        assertEquals(local.playbackSessionId, stillOnline.snapshot.currentSession?.playbackSessionId)
    }

    @Test
    fun explicitRetryPermissionDoesNotMakeRemoteSuccessorsEligible() = withQueue { queue, available ->
        available += listOf("current", "remote", "cached")
        val first = assertNotNull(queue.replaceAndStart(request(listOf("current", "remote", "cached"))).startDirective)
        // Keep current eligible while the failure is recorded, as when its cache just completed.
        available.retainAll(setOf("current", "cached"))
        queue.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(first.attemptId, DomainError.Transport.Unreachable))
        available -= "current" // A stale cache row may subsequently fail local-file validation.
        assertNull(queue.retryCurrent().startDirective)
        assertEquals(first.attemptId, queue.snapshot().currentSession?.currentAttempt?.attemptId)
        val retry = assertNotNull(queue.retryCurrent(allowUnavailableCurrent = true).startDirective)
        assertEquals(first.playbackSessionId, retry.playbackSessionId)
        assertEquals("current", retry.itemId.rawId)
        assertEquals("cached", queue.preloadNext(retry.playbackSessionId).preloadDirective?.itemId?.rawId)
        assertEquals("cached", queue.next().startDirective?.itemId?.rawId)
    }

    @Test
    fun explicitProbeCanReplayAfterFailureAtTheEndWithoutEnablingRemoteSuccessors() = withQueue { queue, available ->
        available += listOf("current", "remote", "cached")
        val first = assertNotNull(queue.replaceAndStart(request(listOf("current", "remote", "cached"))).startDirective)
        queue.recordPlaybackEvent(PlaybackEngineEvent.Ready(first.attemptId, 180.seconds, PlaybackSeekability.Seekable))
        queue.recordPlaybackEvent(PlaybackEngineEvent.PlaybackProgressBegan(first.attemptId, PlaybackWallClockTime(1), 1.seconds))
        available.retainAll(setOf("current", "cached"))
        queue.recordPlaybackEvent(PlaybackEngineEvent.FailedAfterPartial(first.attemptId, 180.seconds, DomainError.Transport.Unreachable))
        available -= "current"
        assertNull(queue.retryCurrent().startDirective)
        val replay = assertNotNull(queue.retryCurrent(allowUnavailableCurrent = true).startDirective)
        assertEquals("current", replay.itemId.rawId)
        assertEquals(false, first.playbackSessionId == replay.playbackSessionId)
        assertNull(replay.resumePosition)
        assertEquals("cached", queue.preloadNext(replay.playbackSessionId).preloadDirective?.itemId?.rawId)
    }

    @Test
    fun explicitProbeCanStartSelectedEntryWithNoSessionWithoutChangingAvailability() = withQueue { queue, available ->
        available += "current"
        val first = assertNotNull(queue.replaceAndStart(request(listOf("current"))).startDirective)
        queue.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(first.attemptId, 180.seconds))
        available.clear()
        assertNull(queue.retryCurrent().startDirective)
        val restarted = assertNotNull(queue.retryCurrent(allowUnavailableCurrent = true).startDirective)
        assertEquals("current", restarted.itemId.rawId)
        assertEquals(false, first.playbackSessionId == restarted.playbackSessionId)
        assertNull(queue.retryCurrent(allowUnavailableCurrent = true).startDirective, "A live attempt is not retried")
        assertNull(queue.next().startDirective)
    }

    @Test
    fun autoplayGoesOnFromThisDeviceAndLeavesTheRequestToTheServerWhenNothingIsHere() {
        fun song(id: String, artist: String, genre: String) = DeviceSong(id, id, artistName = artist, genre = genre)
        val here = mutableListOf<DeviceSong>()
        val source = object : DeviceAutoplaySource {
            override fun songs(serverId: String) = here
            override fun seed(serverId: String, rawId: String) = song(rawId, "SZA", "R&B")
        }
        withQueue(source) { queue, available ->
            available += "tapped"
            queue.setAutoplay(true)
            queue.replaceAndStart(request(listOf("tapped")))
            assertNull(queue.answerAutoplayFromDevice())

            here += listOf(song("rock", "Rush", "Rock"), song("soul", "Sade", "r&b"), song("tapped", "SZA", "R&B")) +
                (1..3).map { song("sza$it", "SZA", "R&B") } + song("file gone", "SZA", "R&B")
            available += listOf("rock", "soul", "sza1", "sza2", "sza3")
            queue.deviceSongsChanged()
            val rows = assertNotNull(queue.answerAutoplayFromDevice()).transition.snapshot.entries.map { it.itemId.rawId }
            // Two of SZA's in a row at most, then her genre before any other.
            assertEquals(listOf("SZA", "SZA", "soul", "SZA", "SZA", "rock"),
                rows.map { if (it.startsWith("sza") || it == "tapped") "SZA" else it })
            assertEquals(rows.toSet().size, rows.size)
        }
        withQueue { queue, available ->
            available += "tapped"
            queue.setAutoplay(true)
            queue.replaceAndStart(request(listOf("tapped")))
            assertNull(queue.answerAutoplayFromDevice())
            assertNotNull(queue.takeAutoplayRequest(), "The server is still asked once it answers")
        }
    }

    private fun request(ids: List<String>, start: Int = 0, shuffle: Boolean = false) = PlaybackQueueRequest(
        ids.map { PlaybackQueueItem(ProviderItemId("account", it), 180.seconds) },
        QueueSourceContext(QueueSourceKind.Library, null, "My Library"), start, shuffle,
    )

    private fun withQueue(deviceSongs: DeviceAutoplaySource = DeviceAutoplaySource.None, block: (PlaybackQueueController, MutableSet<String>) -> Unit) {
        val driver = createTestDriver()
        try {
            val database = DulcetDatabaseStore.open(driver).database
            val available = mutableSetOf<String>()
            var serial = 0
            val controller = PlaybackQueueController(
                PersistentQueueStore(database), PersistentResumePositionStore(database),
                PlaybackIdentitySource { "$it:${serial++}" }, shuffleRandom = Random(42),
                canPlayItem = { it.providerInstanceId == "account" && it.rawId in available },
                deviceSongs = deviceSongs,
            )
            block(controller, available)
        } finally {
            driver.close()
        }
    }
}
