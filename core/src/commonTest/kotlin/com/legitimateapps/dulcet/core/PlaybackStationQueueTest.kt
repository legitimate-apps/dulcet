package com.legitimateapps.dulcet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A queue that is a station (spec §29.4): it grows from pages and never loses its place. */
class PlaybackStationQueueTest {
    @Test
    fun aPageIsAskedForWithFewerThanTenSongsLeftAndAddsOnlyNewSongsAfterTheOnesAlreadyThere() {
        val fixture = Fixture()
        val player = fixture.controller()
        player.replaceAndStart(station(1..25))
        repeat(14) { player.next() }
        assertNull(player.takeAutoplayRequest(), "ten songs still follow the fifteenth")
        player.next()
        val ask = assertNotNull(player.takeAutoplayRequest())
        assertEquals(25, assertNotNull(ask.station).nextOffset)
        assertEquals(25, ask.count)
        assertNull(player.takeAutoplayRequest(), "one page at a time")

        val before = player.snapshot()
        // The library changed under the order: the page repeats two songs of the last one.
        val after = player.appendStationPage(ask.key, items(24..48), returned = 25).snapshot
        assertEquals(before.entries, after.entries.take(25), "nothing already queued moved")
        assertEquals(names(1..48), after.rawIds())
        assertEquals(before.currentIndex, after.currentIndex)
        assertTrue(after.entries.all { it.sourceDisplayName == "Gorillaz Station" && !it.isAutoplay })
        assertEquals(50, assertNotNull(after.station).nextOffset)

        // The same page answered twice is added once.
        assertEquals(names(1..48), player.appendStationPage(ask.key, items(60..84), returned = 25).snapshot.rawIds())
    }

    @Test
    fun aRelaunchCarriesOnFromTheNextPage() {
        val fixture = Fixture()
        val player = fixture.controller()
        player.replaceAndStart(station(1..25))
        repeat(20) { player.next() }
        player.appendStationPage(assertNotNull(player.takeAutoplayRequest()).key, items(26..50), returned = 25)
        repeat(20) { player.next() }
        // The process ends with the third page asked for and not answered.
        assertNotNull(player.takeAutoplayRequest())

        val relaunched = fixture.controller()
        assertEquals("song-41", assertNotNull(relaunched.restoreCurrentPaused().startDirective).itemId.rawId)
        val ask = assertNotNull(relaunched.takeAutoplayRequest())
        val station = assertNotNull(ask.station)
        assertEquals(listOf("gorillaz", "session-1", 50), listOf(station.id, station.session, station.nextOffset))
        assertEquals(names(1..75), relaunched.appendStationPage(ask.key, items(51..75), returned = 25).snapshot.rawIds())
    }

    @Test
    fun theSessionAPageBringsIsTheOneTheNextPageAndARelaunchUse() {
        val fixture = Fixture()
        val player = fixture.controller()
        player.replaceAndStart(station(1..25))
        repeat(15) { player.next() }
        player.appendStationPage(assertNotNull(player.takeAutoplayRequest()).key, items(26..50), returned = 25, session = "pinned-2")
        repeat(25) { player.next() }
        assertEquals("pinned-2", assertNotNull(assertNotNull(player.takeAutoplayRequest()).station).session)

        val relaunched = fixture.controller()
        relaunched.restoreCurrentPaused()
        val station = assertNotNull(assertNotNull(relaunched.takeAutoplayRequest()).station)
        assertEquals("pinned-2" to 50, station.session to station.nextOffset)
    }

    @Test
    fun aStationThatHasPlayedEverySongGoesRoundAgain() {
        val player = Fixture().controller()
        player.replaceAndStart(station(1..25))
        repeat(24) { player.next() }
        // The server carries on from the start of the order.
        val wrapped = player.appendStationPage(assertNotNull(player.takeAutoplayRequest()).key, items(1..25), returned = 25)
        assertEquals(names(1..25) + names(1..25), wrapped.snapshot.rawIds())

        // One that sends nothing past the end instead gets a new order from the start.
        repeat(25) { player.next() }
        val empty = assertNotNull(player.takeAutoplayRequest())
        player.appendStationPage(empty.key, emptyList(), returned = 0)
        val again = assertNotNull(assertNotNull(player.takeAutoplayRequest()).station)
        assertEquals(0, again.nextOffset)
        assertTrue(again.session != "session-1")
    }

    @Test
    fun aPageCrossingTheEndOfAStationKeepsTheNextLapWithoutPlayingASongTwiceInARow() {
        val player = Fixture().controller()
        player.replaceAndStart(station(1..25))
        repeat(16) { player.next() }
        val ask = assertNotNull(player.takeAutoplayRequest())
        // Five remaining songs finish the first lap, followed by the start of the next lap,
        // with song-30 repeating across the lap boundary.
        val page = items(26..30) + items(30..30) + items(1..19)
        val after = player.appendStationPage(ask.key, page, returned = 25).snapshot
        assertEquals(names(1..30) + names(1..19), after.rawIds())
        assertEquals(50, assertNotNull(after.station).nextOffset)
    }

    @Test
    fun aPlainStationDropsHeardSongsMixedIntoANewPage() {
        val player = Fixture().controller()
        player.replaceAndStart(station(1..25, source = StationSource.Artist))
        repeat(16) { player.next() }
        val ask = assertNotNull(player.takeAutoplayRequest())
        // A small artist pool repeats already-queued songs alongside new similar tracks.
        val page = items(26..27) + items(1..3) + items(28..30)
        val after = player.appendStationPage(ask.key, page, returned = page.size).snapshot
        assertEquals(names(1..30), after.rawIds())
    }

    @Test
    fun aStationTheServerNoLongerHasEndsAndAutoplayTakesOver() {
        val player = Fixture().controller()
        player.setAutoplay(true)
        player.replaceAndStart(station(1..3))
        assertTrue(!player.snapshot().autoplayActive)
        player.appendStationPage(assertNotNull(player.takeAutoplayRequest()).key, emptyList(), returned = 0)
        player.appendStationPage(assertNotNull(player.takeAutoplayRequest()).key, emptyList(), returned = 0)
        repeat(2) { player.next() }
        assertNull(player.snapshot().station)
        assertNull(assertNotNull(player.takeAutoplayRequest()).station)
    }

    @Test
    fun aPageThatArrivesAfterTheLastSongEndedStartsItsFirstSong() {
        val player = Fixture().controller()
        val only = assertNotNull(player.replaceAndStart(station(1..1)).startDirective)
        val ask = assertNotNull(player.takeAutoplayRequest())
        player.recordPlaybackEvent(PlaybackEngineEvent.Ready(only.attemptId, 180.seconds, PlaybackSeekability.Seekable))
        player.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(only.attemptId, 180.seconds))
        assertNull(player.snapshot().currentSession)
        val late = player.appendStationPage(ask.key, items(2..26), returned = 25)
        assertEquals("song-2", assertNotNull(late.startDirective).itemId.rawId)
    }

    @Test
    fun shuffleAndRepeatDoNotApplyAndRepeatReturnsWithTheNextQueue() {
        val fixture = Fixture()
        val player = fixture.controller()
        player.replaceAndStart(album(1..5))
        assertEquals(QueueRepeatMode.All, player.cycleRepeatMode().snapshot.repeatMode)
        assertEquals(QueueRepeatMode.Off, player.replaceAndStart(station(10..34)).snapshot.repeatMode)
        // One station after another still remembers what came before the first.
        player.replaceAndStart(station(40..64))
        assertEquals(QueueRepeatMode.Off, player.cycleRepeatMode().snapshot.repeatMode)
        assertEquals(names(40..64), player.setShuffle(true).snapshot.rawIds())

        val next = fixture.controller().replaceAndStart(album(1..5)).snapshot
        assertEquals(QueueRepeatMode.All, next.repeatMode)
        assertNull(next.station)
    }

    @Test
    fun clearingUpNextEndsTheStation() {
        val player = Fixture().controller()
        player.replaceAndStart(station(1..25))
        val cleared = player.clearUpcoming().snapshot
        assertEquals(names(1..1), cleared.rawIds())
        assertNull(cleared.station)
        assertNull(player.takeAutoplayRequest())
    }

    @Test
    fun aRenewedStationGoesOnFromItsStartInANewOrderAfterTheSongThatPlays() {
        val player = Fixture().controller()
        player.replaceAndStart(station(1..25))
        repeat(16) { player.next() }
        val before = player.snapshot()
        val stale = assertNotNull(player.takeAutoplayRequest())
        val renewed = player.renewStation()
        assertNull(renewed.startDirective)
        assertEquals(before.currentSession, renewed.snapshot.currentSession)
        assertEquals(names(1..17), renewed.snapshot.rawIds())
        // The old order's page, still on its way, is no longer wanted.
        assertEquals(names(1..17), player.appendStationPage(stale.key, items(26..50), returned = 25).snapshot.rawIds())
        val ask = assertNotNull(player.takeAutoplayRequest())
        val station = assertNotNull(ask.station)
        assertEquals("gorillaz" to 0, station.id to station.nextOffset)
        assertTrue(station.session != "session-1")
        assertEquals("song-60", player.appendStationPage(ask.key, items(60..64), returned = 5).snapshot.entries[17].itemId.rawId)
    }

    @Test
    fun aRenewedStationKeepsWhatTheListenerQueued() {
        val player = Fixture().controller()
        player.replaceAndStart(station(1..25))
        player.enqueue(PlaybackQueueInsertion(items(70..71), QueueSourceContext(QueueSourceKind.Library, null, "Library"), QueueInsertionMode.PlayNext))
        player.enqueue(PlaybackQueueInsertion(items(80..80), QueueSourceContext(QueueSourceKind.Library, null, "Library"), QueueInsertionMode.Append))
        assertEquals(names(1..1) + names(70..71) + names(80..80), player.renewStation().snapshot.rawIds())
        val ask = assertNotNull(player.takeAutoplayRequest())
        assertEquals(names(1..1) + names(70..71) + names(80..80) + names(60..64), player.appendStationPage(ask.key, items(60..64), returned = 5).snapshot.rawIds())
    }

    @Test
    fun aPageThatArrivesAfterTheListenerWentBackIsStillTaken() {
        val player = Fixture().controller()
        player.replaceAndStart(station(1..25))
        repeat(15) { player.next() }
        val ask = assertNotNull(player.takeAutoplayRequest(), "nine songs follow the sixteenth")
        // Back a song while the server answers: ten follow again, so no page is wanted right now.
        player.previous()
        val after = player.appendStationPage(ask.key, items(26..50), returned = 25).snapshot
        assertEquals(names(1..50), after.rawIds(), "the page asked for is the station's next part all the same")
        assertEquals(50, assertNotNull(after.station).nextOffset)
    }

    @Test
    fun aStationThatRanOutBeforeItCouldAskStartsTheNextPageWhenItArrives() {
        val player = Fixture().controller()
        val only = assertNotNull(player.replaceAndStart(station(1..1)).startDirective)
        // Offline: nobody takes the request before the last song ends.
        player.recordPlaybackEvent(PlaybackEngineEvent.Ready(only.attemptId, 180.seconds, PlaybackSeekability.Seekable))
        player.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(only.attemptId, 180.seconds))
        assertNull(player.snapshot().currentSession)
        // Back online, the request goes out and its page starts playing.
        val ask = assertNotNull(player.takeAutoplayRequest())
        assertEquals("song-2", assertNotNull(player.appendStationPage(ask.key, items(2..26), returned = 25).startDirective).itemId.rawId)
    }

    @Test
    fun restoreCurrentPausedDoesNotBlockAStationWaitingForItsNextPage() {
        val player = Fixture().controller()
        val only = assertNotNull(player.replaceAndStart(station(1..1)).startDirective)
        player.recordPlaybackEvent(PlaybackEngineEvent.Ready(only.attemptId, 180.seconds, PlaybackSeekability.Seekable))
        player.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(only.attemptId, 180.seconds))
        assertNull(player.snapshot().currentSession)

        assertNull(player.restoreCurrentPaused().startDirective)
        assertNull(player.snapshot().currentSession)

        val ask = assertNotNull(player.takeAutoplayRequest())
        assertEquals("song-2", assertNotNull(player.appendStationPage(ask.key, items(2..26), returned = 25).startDirective).itemId.rawId)
    }

    @Test
    fun aStationThatRanOutAndWasClearedStaysStopped() {
        val player = Fixture().controller()
        val only = assertNotNull(player.replaceAndStart(station(1..1)).startDirective)
        player.recordPlaybackEvent(PlaybackEngineEvent.Ready(only.attemptId, 180.seconds, PlaybackSeekability.Seekable))
        player.recordPlaybackEvent(PlaybackEngineEvent.EndedNaturally(only.attemptId, 180.seconds))
        player.clearUpcoming()
        assertNull(player.takeAutoplayRequest(), "a cleared station asks for nothing more")
    }

    @Test
    fun threeUnplayablePagesInARowEndAStation() {
        val player = Fixture().controller()
        player.replaceAndStart(station(1..1))
        repeat(2) {
            player.appendStationPage(assertNotNull(player.takeAutoplayRequest()).key, foreign(it * 25 + 1..it * 25 + 25), returned = 25)
            assertNotNull(player.snapshot().station, "after ${it + 1} unplayable pages the station goes on")
        }
        player.appendStationPage(assertNotNull(player.takeAutoplayRequest()).key, foreign(51..75), returned = 25)
        assertNull(player.snapshot().station, "the third ends it")
    }

    @Test
    fun anotherAccountsStationStartsCountingUnplayablePagesAfresh() {
        val fixture = Fixture()
        val player = fixture.controller()
        player.selectAccount(OTHER)
        player.replaceAndStart(station(1..1, server = OTHER))
        player.selectAccount(SERVER)
        player.replaceAndStart(station(1..1))
        repeat(2) { player.appendStationPage(assertNotNull(player.takeAutoplayRequest()).key, foreign(it * 25 + 1..it * 25 + 25), returned = 25) }
        player.selectAccount(OTHER)
        player.restoreCurrentPaused()
        player.appendStationPage(assertNotNull(player.takeAutoplayRequest()).key, foreign(1..25), returned = 25)
        assertNotNull(player.snapshot().station, "one unplayable page on this account is not three")
    }

    /** The service a station's songs come from has gone: it passes them all and plays what the next page brings. */
    @Test
    fun aStationPassesEverySongThatIsGone() {
        val player = Fixture().controller()
        var current = assertNotNull(player.replaceAndStart(station(1..25)).startDirective)
        player.appendStationPage(assertNotNull(player.also { repeat(16) { _ -> current = assertNotNull(it.next().startDirective) } }.takeAutoplayRequest()).key, items(26..50), returned = 25)
        repeat(20) {
            val gone = player.recordPlaybackEvent(PlaybackEngineEvent.FailedBeforeStart(current.attemptId, DomainError.Server.Known(70)))
            current = assertNotNull(gone.startDirective, "stood still at ${current.itemId.rawId}")
        }
        assertEquals("song-37", current.itemId.rawId)
    }

    @Test
    fun clearingUpNextLeavesTheClearedQueueAfterARelaunch() {
        val fixture = Fixture()
        val player = fixture.controller()
        player.replaceAndStart(album(1..3))
        player.cycleRepeatMode()
        player.replaceAndStart(station(1..25))
        player.clearUpcoming()
        val relaunched = fixture.controller()
        relaunched.restoreCurrentPaused()
        val snapshot = relaunched.snapshot()
        assertEquals(names(1..1), snapshot.rawIds())
        assertNull(snapshot.station)
        assertEquals(QueueRepeatMode.All, snapshot.repeatMode)
    }

    private class Fixture {
        private val database = DulcetDatabaseStore.open(createTestDriver()).database
        private var identity = 0

        fun controller() = PlaybackQueueController(
            queues = PersistentQueueStore(database),
            resumePositions = PersistentResumePositionStore(database),
            identities = PlaybackIdentitySource { prefix -> "$prefix:${identity++}" },
        )
    }

    private fun names(range: IntRange) = range.map { "song-$it" }
    private fun items(range: IntRange) = names(range).map { PlaybackQueueItem(ProviderItemId(SERVER, it), 180.seconds) }
    private fun PlaybackQueueSnapshot.rawIds() = entries.map { it.itemId.rawId }

    private fun foreign(range: IntRange) = names(range).map { PlaybackQueueItem(ProviderItemId("elsewhere", it), 180.seconds) }

    private fun station(range: IntRange, server: String = SERVER, source: StationSource = StationSource.Server) = PlaybackQueueRequest(
        items = names(range).map { PlaybackQueueItem(ProviderItemId(server, it), 180.seconds) },
        sourceContext = QueueSourceContext(QueueSourceKind.Library, null, "Gorillaz Station"),
        startIndex = 0,
        shuffle = false,
        station = QueueStation(source, "gorillaz", "Gorillaz Station", "session-1", range.count()),
    )

    private fun album(range: IntRange) = PlaybackQueueRequest(
        items = items(range),
        sourceContext = QueueSourceContext(QueueSourceKind.Album, ProviderItemId(SERVER, "album"), "Album"),
        startIndex = 0,
        shuffle = false,
    )

    private companion object {
        const val SERVER = "server:station"
        const val OTHER = "server:other"
    }
}
