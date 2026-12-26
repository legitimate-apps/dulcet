package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * §16.8's governing rule, from both sides: a reader never shows a server-backed screen as live
 * unless it has read it under the current epoch, and it sends nothing while it believes it is
 * offline. Each test drives the production [LibraryReaderSession] through a failure or a race that
 * used to break one half of it. Request counts, publication sequences and virtual time are
 * asserted, never wall time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderCurrentOrOfflineTest {
    private val grid = LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName)
    private val storesTheEpoch: (String) -> Boolean = { it.contains("INTO cache_epoch") }

    private fun LibraryFreshness.label(): String =
        (this as? LibraryFreshness.Cached)?.reason?.let { "cached(" + it::class.simpleName + ")" } ?: this::class.simpleName.orEmpty()

    /** A session whose downloads hook names album 3's first track, throwing while [failing] says so. */
    private suspend fun TestScope.withDownloadedAlbum3(env: SessionEnv, failing: () -> Boolean, calls: () -> Unit): LibraryReaderSession {
        val session = LibraryReaderSession(
            env.database.database, env.cache(), env.server, env.scope, LibraryReaderConfig(lookAheadMaxPerViewport = 0),
            downloads = DownloadedTrackSource {
                calls()
                if (failing()) error("hook failed") else setOf("album-0003-track-0")
            },
            formPost = false,
            foreground = false,
        )
        session.reader.connect()
        session.reader.open(LibraryQuery.Album(albumId(3))) {}.also { advanceUntilIdle() }.close()
        assertTrue(env.cache().track("album-0003-track-0") != null, "fixture: the downloaded track is cached")
        return session
    }

    /** Loads the alphabetical grid to all 250 rows, so a shrink can put the viewport past the end. */
    private suspend fun TestScope.loadedTo250(handle: LibraryWindowHandle, pubs: Recorder<LibraryPublication>) {
        advanceUntilIdle()
        handle.setViewport(90, 99)
        handle.loadMore()
        advanceUntilIdle()
        handle.setViewport(190, 199)
        handle.loadMore()
        advanceUntilIdle()
        assertEquals(250, pubs.last.items.size, "fixture: the whole list is loaded")
    }

    // ---- An epoch is adopted only once it is stored (S-1) -------------------------------------------------

    /**
     * An online reader whose foreground reconnect cannot STORE the new epoch keeps the old one, so
     * the next epoch-cadence reading still sees the change and re-reads the screen: a deleted album
     * stops showing as live at that reading, and the stored epoch is the server's. It used to adopt
     * the reading in memory first, so the cadence saw "unchanged" and the grid kept showing the
     * deleted album as live until the next foreground transition.
     */
    @Test
    fun anEpochTheReaderCouldNotStoreIsNotAdoptedSoTheNextReadingReReads() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        session.reader.open(grid, pubs)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "fixture: live")
        assertEquals(albumId(0), pubs.last.items.first().rawId, "fixture")
        env.server.base.albums.removeAt(0)
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        env.driver.failWrite = storesTheEpoch
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        env.driver.failWrite = null
        assertEquals(ReaderConnectionOutcome.InternalFailure, outcome, "fixture: the epoch could not be stored")
        assertTrue(session.reader.online, "an already-online reader stays online")

        val lists = env.server.count("getAlbumList2")
        session.reader.refreshEpoch() // the foreground cadence's next reading
        advanceUntilIdle()
        assertTrue(env.server.count("getAlbumList2") > lists, "the next reading did not re-read the screen")
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(albumId(1), pubs.last.items.first().rawId, "a deleted album is still shown")
        assertEquals("2026-09-24T10:00:00Z", env.cache().storedEpoch()?.lastScan, "the stored epoch is not the server's")
    }

    /** The sign-in's first reading fails here and not on the server: songs stop reading as about to play. */
    @Test
    fun aReconnectThatFailsInTheReaderEndsWhatTheSignInPromised() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        session.reader.open(LibraryQuery.Album(albumId(3))) {}.also { advanceUntilIdle() }.close()
        session.setOnline(false)
        val pubs = Recorder<LibraryPublication>(env.server)
        fun playability() = pubs.last.items.filterIsInstance<LibraryItem.Track>().map { it.playability }.distinct()
        session.reader.open(LibraryQuery.Album(albumId(3)), pubs)
        session.reader.expectServer(true)
        advanceUntilIdle()
        assertEquals(listOf(LibraryPlayability.Streamable), playability(), "fixture")
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        env.driver.failWrite = storesTheEpoch
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        env.driver.failWrite = null
        assertEquals(ReaderConnectionOutcome.InternalFailure, outcome, "fixture: the epoch could not be stored")
        assertEquals(false, session.reader.online, "fixture: it failed before going online")
        assertEquals(listOf(LibraryPlayability.UnavailableOffline), playability())
    }

    // ---- A retry re-runs the whole sequence (S-2, K1) -----------------------------------------------------

    /**
     * The downloaded-album recheck (§16.14 step 4) throws, and the reader is offline again. The next
     * report's reconnect rechecks the downloaded albums for that epoch change: the failed run had
     * adopted the reading, and the retry used to compare against it, see "unchanged", and skip it.
     */
    @Test
    fun aRetryAfterAnInternalFailureRechecksTheDownloadedAlbums() = sessionTest { env ->
        var failing = false
        var hookCalls = 0
        val session = withDownloadedAlbum3(env, { failing }, { hookCalls += 1 })
        session.setOnline(false)
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        failing = true
        val calls = hookCalls
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        assertTrue(hookCalls > calls, "fixture: the recheck ran and threw")
        assertEquals(ReaderConnectionOutcome.InternalFailure, outcome, "fixture")
        assertFalse(session.reader.online, "fixture: offline again")

        failing = false
        val mark = env.server.log.size
        val hooks = hookCalls
        session.setOnline(true)
        advanceUntilIdle()
        assertTrue(session.reader.online)
        assertEquals(
            listOf(albumId(3)),
            env.server.log.drop(mark).filter { it.endpoint == "getAlbum" }.map { it.parameters["id"] },
            "the retry did not recheck the downloaded album",
        )
        assertTrue(hookCalls > hooks, "the retry never asked for the downloaded tracks")
    }

    /**
     * K1, decided: an ALREADY-online reader whose reconnect fails internally stays online (its
     * screens were revalidated, or say what failed), and the next epoch-cadence reading runs the
     * step it still owes — here the downloaded-album recheck.
     */
    @Test
    fun anOnlineReaderStaysOnlineAfterAnInternalFailureAndTheNextReadingRunsTheOwedStep() = sessionTest { env ->
        var failing = false
        var hookCalls = 0
        val session = withDownloadedAlbum3(env, { failing }, { hookCalls += 1 })
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        failing = true
        val calls = hookCalls
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        assertTrue(hookCalls > calls, "fixture: the recheck ran and threw")
        assertEquals(ReaderConnectionOutcome.InternalFailure, outcome, "fixture")
        assertTrue(session.reader.online, "an already-online reader went offline on an internal failure")

        failing = false
        val mark = env.server.log.size
        session.reader.refreshEpoch()
        advanceUntilIdle()
        assertEquals(
            listOf(albumId(3)),
            env.server.log.drop(mark).filter { it.endpoint == "getAlbum" }.map { it.parameters["id"] },
            "the next reading did not run the recheck the failed reconnect owed",
        )
        // Completed now: a further reading under the same epoch owes nothing.
        val done = env.server.log.size
        session.reader.refreshEpoch()
        advanceUntilIdle()
        assertEquals(listOf("getScanStatus", "getMusicFolders"), env.server.endpoints().drop(done))
    }

    // ---- Nothing is sent while offline (S-3, K4) ----------------------------------------------------------

    /**
     * A rebase whose page read is in flight when the platform reports the server unreachable: once
     * the answer arrives nothing more is sent — no *after* reading, no re-anchor read — and nothing
     * is written. It used to send `getScanStatus`, a new `getAlbumList2` at offset 100 and another
     * `getScanStatus`, and show the rows it read under `offline`. Back online, the window is rebased
     * properly.
     */
    @Test
    fun nothingIsSentAfterAnUnreachableReport() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        loadedTo250(handle, pubs)
        handle.setViewport(210, 220)
        env.server.base.albums.subList(150, env.server.base.albums.size).clear()
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        env.server.base.holdMatching = { it.endpoint == "getAlbumList2" }
        env.scope.launch { session.reader.refreshEpoch() }
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: the rebase's page read is held")
        session.setOnline(false)
        advanceUntilIdle()
        val mark = env.server.log.size
        val stored = env.cache().listMembers(ListRequestSpec.of(grid).listKey)
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(emptyList(), env.server.log.drop(mark).map { it.endpoint + (it.parameters["offset"]?.let { o -> "@$o" } ?: "") })
        assertEquals(stored, env.cache().listMembers(ListRequestSpec.of(grid).listKey), "a page answered offline was written")
        assertEquals("cached(Offline)", pubs.last.freshness.label())

        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(albumId(149), pubs.last.items.last().rawId)
        assertTrue(session.reader.uncaughtFailures.isEmpty(), "uncaught: ${session.reader.uncaughtFailures}")
    }

    /**
     * A request that was started before the unreachable report and reaches the front of the queue
     * after it is refused unsent: the per-server bound is one slot, held by another read, and the
     * album screen's read waits for it. It used to go out once the slot freed.
     */
    @Test
    fun aRequestQueuedBeforeTheUnreachableReportIsNeverSent() = sessionTest { env ->
        val session = env.session(config = LibraryReaderConfig(lookAheadMaxPerViewport = 0, serverConcurrency = 1, lookAheadInFlight = 1))
        session.reader.connect()
        env.server.base.holdMatching = { it.endpoint == "getAlbum" && it.parameters["id"] == albumId(3) }
        session.reader.open(LibraryQuery.Album(albumId(3))) {}
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: album 3's read holds the only slot")
        val queued = Recorder<LibraryPublication>(env.server)
        session.reader.open(LibraryQuery.Album(albumId(5)), queued)
        advanceUntilIdle()
        assertEquals(0, env.server.log.count { it.parameters["id"] == albumId(5) }, "fixture: album 5's read waits for the slot")
        session.setOnline(false)
        advanceUntilIdle()
        val mark = env.server.log.size
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(emptyList(), env.server.endpoints().drop(mark), "a request queued before the report was sent offline")
        assertIs<LibraryFreshness.Unavailable>(queued.last.freshness)
        assertEquals(LibraryUnavailableReason.NotCachedOffline, (queued.last.freshness as LibraryFreshness.Unavailable).reason)
    }

    /**
     * A page answered after the unreachable report sends no *after* reading and leaves no failure
     * behind: back online under the same epoch the fresh window says `live`, not that a read failed.
     */
    @Test
    fun aPageAnsweredAfterTheUnreachableReportLeavesNoFailureBehind() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        advanceUntilIdle()
        handle.setViewport(90, 99)
        env.server.base.holdMatching = { it.endpoint == "getAlbumList2" && it.parameters["offset"] == "100" }
        handle.loadMore()
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: the next page is held")
        session.setOnline(false)
        advanceUntilIdle()
        val mark = env.server.log.size
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(emptyList(), env.server.endpoints().drop(mark), "the page's after reading was sent offline")
        session.setOnline(true)
        advanceUntilIdle()
        assertTrue(session.reader.online)
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "an offline page left a failure on the screen")
    }

    /**
     * A page read queued before the unreachable report and started after it sends nothing and
     * leaves no failure behind: it is not a failed read, it is one the reader did not make. Back
     * online under the same epoch the fresh window says `live`.
     */
    @Test
    fun aPageReadStartedAfterTheUnreachableReportLeavesNoFailureBehind() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        advanceUntilIdle()
        handle.setViewport(90, 99)
        handle.loadMore() // queued on the reader's scope, not yet run
        session.setOnline(false)
        val mark = env.server.log.size
        advanceUntilIdle()
        assertEquals(emptyList(), env.server.endpoints().drop(mark), "a page read was sent offline")
        session.setOnline(true)
        advanceUntilIdle()
        assertTrue(session.reader.online)
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "a read the reader never made left a failure on the screen")
    }

    /**
     * K4's state: the platform reports the server reachable while the reader is offline (a
     * reconnect failed internally). `connect` still reads nothing — it is gated on the reader being
     * online, and every request on [LibraryReader.send]'s offline check besides.
     */
    @Test
    fun connectWhileReachableButOfflineSendsNothing() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        session.setOnline(false)
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        env.driver.failWrite = storesTheEpoch
        session.setOnline(true)
        runCurrent()
        env.driver.failWrite = null
        assertTrue(session.reader.reachable && !session.reader.online, "fixture: reachable, but offline after an internal failure")
        val mark = env.server.log.size
        assertNull(session.reader.connect())
        assertEquals(ReaderConnectionOutcome.Failed(DomainError.Transport.Unreachable), session.reader.connectReporting())
        runCurrent()
        assertEquals(emptyList(), env.server.endpoints().drop(mark), "connect read the server while offline")
    }

    /** One request at a time to the server, so a read can be made to wait for the slot. */
    private val oneSlot = LibraryReaderConfig(lookAheadMaxPerViewport = 0, serverConcurrency = 1, lookAheadInFlight = 1)

    /**
     * The reviewer's Q2. A fresh grid's refresh waits for the only slot when the platform reports
     * the server unreachable, and the send gate refuses it. That read was not made, so it is owed,
     * not failed: offline the grid says `offline`; after the reconnect it is read and says `live`,
     * never `failed(unreachable)`. It used to keep that failure label on an online reader with
     * fresh data, until the person scrolled or refreshed.
     */
    @Test
    fun aListReadRefusedAtTheQueueIsOwedToTheReconnectNotFailed() = sessionTest { env ->
        val session = env.session(config = oneSlot)
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "fixture: live")
        env.server.base.holdMatching = { it.endpoint == "getAlbum" && it.parameters["id"] == albumId(3) }
        session.reader.open(LibraryQuery.Album(albumId(3))) {}
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: album 3 holds the only slot")
        val lists = env.server.count("getAlbumList2")
        handle.refresh()
        advanceUntilIdle()
        assertEquals(lists, env.server.count("getAlbumList2"), "fixture: the grid's read waits for the slot")
        session.setOnline(false)
        advanceUntilIdle()
        val mark = env.server.log.size
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(emptyList(), env.server.endpoints().drop(mark), "fixture: nothing is sent offline")
        assertEquals("cached(Offline)", pubs.last.freshness.label())
        val pubMark = pubs.all.size
        session.setOnline(true)
        advanceUntilIdle()
        assertTrue(session.reader.online)
        val labels = pubs.all.drop(pubMark).map { it.value.freshness.label() }
        assertFalse(labels.any { it == "cached(Failed)" }, "a refused read left a failure: $labels")
        // The owed read is coming, so the screen says so at the transition, and `live` at the end.
        assertEquals(listOf("cached(Revalidating)", "Live"), labels.distinct(), "the owed read was not announced: $labels")
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(1, env.server.count("getAlbumList2") - lists, "the owed read was not made at the reconnect")
    }

    /** The reviewer's Q3: the same for a cached, fresh ALBUM screen refreshed behind the held slot. */
    @Test
    fun anAlbumReadRefusedAtTheQueueIsOwedToTheReconnectNotFailed() = sessionTest { env ->
        val session = env.session(config = oneSlot)
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val album5 = session.reader.open(LibraryQuery.Album(albumId(5)), pubs)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "fixture: live")
        env.server.base.holdMatching = { it.endpoint == "getAlbum" && it.parameters["id"] == albumId(3) }
        session.reader.open(LibraryQuery.Album(albumId(3))) {}
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: album 3 holds the only slot")
        val reads5 = env.server.log.count { it.endpoint == "getAlbum" && it.parameters["id"] == albumId(5) }
        album5.refresh()
        advanceUntilIdle()
        session.setOnline(false)
        advanceUntilIdle()
        val mark = env.server.log.size
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(emptyList(), env.server.endpoints().drop(mark), "fixture: nothing is sent offline")
        val pubMark = pubs.all.size
        session.setOnline(true)
        advanceUntilIdle()
        assertTrue(session.reader.online)
        val labels = pubs.all.drop(pubMark).map { it.value.freshness.label() }
        assertFalse(labels.any { it == "cached(Failed)" }, "a refused read left a failure: $labels")
        // The owed read is coming, so the screen says so at the transition, and `live` at the end.
        assertEquals(listOf("cached(Revalidating)", "Live"), labels.distinct(), "the owed read was not announced: $labels")
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(
            1,
            env.server.log.count { it.endpoint == "getAlbum" && it.parameters["id"] == albumId(5) } - reads5,
            "the owed read was not made at the reconnect",
        )
    }

    /**
     * The reviewer's Q4. A `star` waits for the only slot when the platform reports the server
     * unreachable. It is not sent after the report — the outbox's exemption holds only while the
     * outbox may send — and it is kept: the reconnect's flush sends it first.
     */
    @Test
    fun anOutboxSendQueuedAcrossTheUnreachableReportIsKeptNotSent() = sessionTest { env ->
        val session = env.session(config = oneSlot)
        session.reader.connect()
        env.server.base.holdMatching = { it.endpoint == "getAlbum" && it.parameters["id"] == albumId(3) }
        session.reader.open(LibraryQuery.Album(albumId(3))) {}
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: album 3 holds the only slot")
        session.favourites.setFavourite(LibraryEntityRef(LibraryEntityKind.Album, albumId(4)), true)
        advanceUntilIdle()
        assertEquals(0, env.server.count("star"), "fixture: the star waits for the slot")
        session.setOnline(false)
        advanceUntilIdle()
        val mark = env.server.log.size
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(emptyList(), env.server.endpoints().drop(mark), "an outbox send went out after the unreachable report")
        assertEquals(1L, session.favourites.pendingCount(), "the change was not kept")
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals("star", env.server.endpoints().drop(mark).first(), "the reconnect did not send it first")
        assertEquals(0L, session.favourites.pendingCount())
    }

    // ---- The cadence completes what a failed reading owes (review NITs 1–3) -------------------------------

    /**
     * A cadence reading sees the epoch change, and its downloaded-album recheck throws. The next
     * reading still sees the change and rechecks. Nothing has completed a sequence in this session,
     * so this also pins the baseline taken before the reading is adopted.
     */
    @Test
    fun aCadenceReadingWhoseRecheckFailsLeavesTheRecheckToTheNextReading() = sessionTest { env ->
        var failing = false
        var hookCalls = 0
        val session = withDownloadedAlbum3(env, { failing }, { hookCalls += 1 })
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        failing = true
        val calls = hookCalls
        val thrown = try {
            session.reader.refreshEpoch()
            null
        } catch (failure: IllegalStateException) {
            failure
        }
        assertTrue(thrown != null && hookCalls > calls, "fixture: the recheck ran and threw")
        failing = false
        val mark = env.server.log.size
        session.reader.refreshEpoch()
        advanceUntilIdle()
        assertEquals(
            listOf(albumId(3)),
            env.server.log.drop(mark).filter { it.endpoint == "getAlbum" }.map { it.parameters["id"] },
            "the next reading did not run the recheck the failed one owed",
        )
    }

    /**
     * An epoch-changing reconnect that ran every step owes nothing: a cadence reading right after it
     * reads only the epoch — no screen, no recheck.
     */
    @Test
    fun aReadingRightAfterACompletedReconnectOwesNothing() = sessionTest { env ->
        val session = withDownloadedAlbum3(env, { false }, {})
        session.reader.open(grid) {}
        advanceUntilIdle()
        session.setOnline(false)
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        val rechecks = env.server.log.count { it.endpoint == "getAlbum" }
        session.setOnline(true)
        advanceUntilIdle()
        assertTrue(session.reader.online, "fixture")
        assertEquals(1, env.server.log.count { it.endpoint == "getAlbum" } - rechecks, "fixture: the reconnect rechecked")
        val mark = env.server.log.size
        session.reader.refreshEpoch()
        advanceUntilIdle()
        assertEquals(listOf("getScanStatus", "getMusicFolders"), env.server.endpoints().drop(mark), "a completed reconnect's work was redone")
    }

    // ---- One failed reading never ends the cadence (S-5) --------------------------------------------------

    /**
     * The foreground cadence's reading throws once (the epoch cannot be stored). The failure is
     * recorded, and the readings continue at their usual interval: exactly one per interval after
     * it. The cadence used to end at the first throw, for the rest of the foreground session.
     */
    @Test
    fun oneFailedReadingNeverEndsTheForegroundCadence() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        session.reader.open(grid) {}
        advanceUntilIdle()
        val interval = session.reader.config.epochIntervalMillis
        session.reader.setForeground(true)
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        env.driver.failWrite = storesTheEpoch
        val readings0 = env.server.count("getMusicFolders")
        advanceTimeBy(interval + 1)
        runCurrent()
        env.driver.failWrite = null
        assertEquals(1, env.server.count("getMusicFolders") - readings0, "fixture: one reading in the failing interval")
        assertEquals(1, session.reader.uncaughtFailures.size, "the failure was not reported")
        val readings1 = env.server.count("getMusicFolders")
        advanceTimeBy(interval * 3)
        runCurrent()
        assertEquals(3, env.server.count("getMusicFolders") - readings1, "readings over the three intervals after a failure")
        session.reader.setForeground(false)
    }

    // ---- The person's viewport wins over a re-anchor (NIT 8) ----------------------------------------------

    /**
     * While a rebase's page read is in flight the person scrolls to the top. The list shrank past the
     * old viewport, so the rebase re-anchors — around the person's viewport, not its own: the
     * window starts at the top, covering it. It used to re-anchor on row 149
     * and overwrite the person's viewport with it.
     */
    @Test
    fun aViewportSetDuringARebaseWinsOverTheReAnchor() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        loadedTo250(handle, pubs)
        handle.setViewport(210, 220)
        env.server.base.albums.subList(150, env.server.base.albums.size).clear()
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        env.server.base.holdMatching = { it.endpoint == "getAlbumList2" && it.parameters["offset"] == "200" }
        env.scope.launch { session.reader.refreshEpoch() }
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: the rebase's page read is held")
        handle.setViewport(0, 5) // the person scrolled to the top meanwhile
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(listOf<Any?>(0, 100, albumId(0)), listOf(pubs.last.leadingOffset, pubs.last.items.size, pubs.last.items.first().rawId))
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        // The shell is told to keep the PERSON's first visible row in place, not the pre-scroll one.
        assertEquals(LibraryAnchor(albumId(0), 0), pubs.all.mapNotNull { it.value.anchor }.last())
    }

    // ---- A foreground reconnect republishes only on change (NIT 9) ----------------------------------------

    /**
     * A fresh album screen reads nothing at a foreground reconnect under the same epoch, and so
     * publishes nothing: no redundant `live` frame. A fresh grid, the control, publishes nothing too.
     */
    @Test
    fun aFreshAlbumScreenPublishesNothingAtAForegroundReconnect() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val album = Recorder<LibraryPublication>(env.server)
        session.reader.open(LibraryQuery.Album(albumId(3)), album)
        val list = Recorder<LibraryPublication>(env.server)
        session.reader.open(grid, list)
        advanceUntilIdle()
        assertEquals(listOf(LibraryFreshness.Live, LibraryFreshness.Live), listOf(album.last.freshness, list.last.freshness), "fixture")
        val marks = album.all.size to list.all.size
        val albums = env.server.count("getAlbum")
        assertIs<ReaderConnectionOutcome.Read>(session.reader.reconnect())
        advanceUntilIdle()
        assertEquals(albums, env.server.count("getAlbum"), "fixture: the album screen is fresh")
        assertEquals(listOf(0, 0), listOf(album.all.size - marks.first, list.all.size - marks.second), "[album, grid] publications")
    }

    // ---- The re-anchor boundary (K2) and an unanswerable reconnect check (K7) -----------------------------

    /**
     * A window anchored at row 20 of a list that shrinks to EXACTLY 20 rows re-anchors on row 19,
     * the last row that exists — its page is 10..19 — not on the top.
     */
    @Test
    fun aListThatShrinksToExactlyTheAnchorReAnchorsOnItsLastRow() = sessionTest { env ->
        val session = env.session(config = LibraryReaderConfig(lookAheadMaxPerViewport = 0, pageSize = 10))
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        advanceUntilIdle()
        handle.setViewport(5, 9)
        handle.loadMore()
        advanceUntilIdle()
        handle.setViewport(15, 19)
        handle.loadMore()
        advanceUntilIdle()
        assertEquals(30, pubs.last.items.size, "fixture: three pages of ten")
        handle.setViewport(20, 25)
        env.server.base.albums.subList(20, env.server.base.albums.size).clear()
        env.server.base.lastScan = "2026-09-24T10:00:00Z"
        session.reader.refreshEpoch()
        advanceUntilIdle()
        assertEquals(
            listOf<Any?>(20, 10, albumId(10), albumId(19)),
            listOf(pubs.last.total, pubs.last.leadingOffset, pubs.last.items.first().rawId, pubs.last.items.last().rawId),
        )
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
    }

    /**
     * A window whose own reconnect check cannot be answered (its stored state cannot be read ONCE)
     * assumes a read is coming: the transition publishes it `revalidating`, never `live` unread, and
     * its revalidation then settles it.
     */
    @Test
    fun aWindowWhoseReconnectCheckThrowsSaysRevalidatingAtTheTransition() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        session.reader.open(grid, pubs)
        advanceUntilIdle()
        session.setOnline(false)
        assertEquals("cached(Offline)", pubs.last.freshness.label(), "fixture")
        var refused = 0
        env.driver.failRead = { sql ->
            sql.startsWith("SELECT") && sql.contains("FROM cache_list WHERE server_id = ? AND list_key = ?") && refused++ == 0
        }
        val mark = pubs.all.size
        assertIs<ReaderConnectionOutcome.Read>(session.reader.reconnect())
        advanceUntilIdle()
        env.driver.failRead = null
        assertEquals(1, env.driver.failedReads, "fixture: exactly the reconnect check could not be read")
        assertEquals(listOf("cached(Revalidating)", "Live"), pubs.all.drop(mark).map { it.value.freshness.label() })
    }

    // ---- The label follows the read; an owed "load more" is made (round-6 review) ----------------------

    /**
     * The reviewer's b6. A fresh grid with nothing coming for it stays quiet during a reconnect —
     * it goes on saying `offline` rather than announce a read nobody makes. But while the
     * reconnect is held the person scrolls and pages, and the grid reads a page live. From the
     * moment that read starts the label follows it: `revalidating`, never `offline`. It used to
     * publish the 200 rows it had just read from the server as `offline`.
     */
    @Test
    fun aQuietScreenThatReadsDuringTheReconnectSaysRevalidatingNeverOffline() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        session.reader.open(LibraryQuery.Artists()) {}
        advanceUntilIdle()
        session.setOnline(false)
        advanceUntilIdle()
        env.server.base.holdMatching = { it.endpoint == "getArtists" }
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: the reconnect is held")
        assertTrue(session.reader.online, "fixture: past the transition")
        assertEquals("cached(Offline)", pubs.last.freshness.label(), "fixture: the fresh grid is quiet")
        val from = pubs.all.size
        val lists = env.server.count("getAlbumList2")
        handle.setViewport(90, 99)
        handle.loadMore()
        advanceUntilIdle()
        assertEquals(1, env.server.count("getAlbumList2") - lists, "fixture: one page is read live")
        val during = pubs.all.drop(from).map { "${it.value.freshness.label()}/${it.value.items.size}" }
        assertEquals(200, pubs.last.items.size, "fixture: the page arrived: $during")
        assertFalse(during.any { it.startsWith("cached(Offline)") }, "a screen reading live said offline: $during")
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "not live once the reconnect ended")
    }

    /**
     * The same, for a refresh: the quiet grid is refreshed during the held reconnect, and while its
     * read is in flight it says `revalidating`. With the quiet label checked first, the frame
     * announcing the read said `offline`, and the reader's duplicate suppression dropped it, so the
     * screen went on saying `offline` for as long as its read took.
     */
    @Test
    fun aQuietScreenRefreshedDuringTheReconnectSaysRevalidatingWhileItsReadIsInFlight() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        session.reader.open(LibraryQuery.Artists()) {}
        advanceUntilIdle()
        session.setOnline(false)
        advanceUntilIdle()
        env.server.base.holdMatching = { it.endpoint == "getArtists" || it.endpoint == "getAlbumList2" }
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: the reconnect is held")
        assertEquals("cached(Offline)", pubs.last.freshness.label(), "fixture: the fresh grid is quiet")
        handle.refresh()
        advanceUntilIdle()
        assertEquals(2, env.server.base.heldCount, "fixture: the grid's read is in flight")
        assertEquals("cached(Revalidating)", pubs.last.freshness.label(), "a screen reading live said offline")
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "not live once the reconnect ended")
    }

    /**
     * The reviewer's r6. A "load more" (offset 100) waits for the only slot when the platform
     * reports the server unreachable, and the send gate refuses it. That extend is owed, and the
     * reconnect makes it — no viewport report needed. Until it is made the grid never says `live`:
     * the one `live` it publishes is its last, with 200 rows and more to load. The refused extend
     * used to be dropped, so the grid said `live` at 100 rows and never loaded the rest until the
     * person scrolled away and back.
     */
    @Test
    fun aLoadMoreRefusedAtTheQueueIsMadeByTheReconnect() = sessionTest { env ->
        val session = env.session(config = oneSlot)
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        advanceUntilIdle()
        assertEquals(100, pubs.last.items.size, "fixture: one page")
        handle.setViewport(90, 99)
        env.server.base.holdMatching = { it.endpoint == "getAlbum" && it.parameters["id"] == albumId(3) }
        session.reader.open(LibraryQuery.Album(albumId(3))) {}
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: album 3 holds the only slot")
        handle.loadMore()
        advanceUntilIdle()
        session.setOnline(false)
        advanceUntilIdle()
        val offline = env.server.log.size
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(emptyList(), env.server.endpoints().drop(offline), "fixture: the extend is refused unsent")
        assertEquals(100, pubs.last.items.size, "fixture: the extend was not made offline")
        val mark = env.server.log.size
        val pubMark = pubs.all.size
        session.setOnline(true)
        advanceUntilIdle()
        val offsets = env.server.log.drop(mark).filter { it.endpoint == "getAlbumList2" }.map { it.parameters["offset"] }
        assertTrue("100" in offsets, "the refused extend (offset 100) was not made at the reconnect: $offsets")
        val seen = pubs.all.drop(pubMark).map { "${it.value.freshness.label()}/${it.value.items.size}" }
        assertEquals(listOf("Live/200"), seen.filter { it.startsWith("Live") }, "live while the extend was owed: $seen")
        assertEquals("Live/200", seen.last(), "seen: $seen")
        assertEquals(LibraryCoverage.Open, pubs.last.coverage, "200 of 250 rows must say there is more to load")
    }

    /** The same for a "load more" asked for while offline: nothing is sent, and the reconnect makes it. */
    @Test
    fun aLoadMoreAskedForOfflineIsMadeByTheReconnect() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        advanceUntilIdle()
        handle.setViewport(90, 99)
        advanceUntilIdle()
        session.setOnline(false)
        advanceUntilIdle()
        val offline = env.server.log.size
        handle.loadMore()
        advanceUntilIdle()
        assertEquals(emptyList(), env.server.endpoints().drop(offline), "a load more was sent offline")
        val mark = env.server.log.size
        val pubMark = pubs.all.size
        env.server.base.holdMatching = { it.endpoint == "getAlbumList2" && it.parameters["offset"] == "100" }
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: the owed extend is held")
        // A read is coming for this screen, so it says so from the transition, not `offline`.
        assertEquals("cached(Revalidating)", pubs.last.freshness.label(), "the owed extend was not announced")
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        val offsets = env.server.log.drop(mark).filter { it.endpoint == "getAlbumList2" }.map { it.parameters["offset"] }
        assertEquals(listOf("100"), offsets, "the load more asked for offline was not made, once, at the reconnect")
        val seen = pubs.all.drop(pubMark).map { "${it.value.freshness.label()}/${it.value.items.size}" }
        assertEquals(listOf("Live/200"), seen.filter { it.startsWith("Live") }, "seen: $seen")
        assertEquals("Live/200", seen.last(), "seen: $seen")
    }

    /**
     * The round-7 review's NIT 5. The reconnect's revalidation takes the owed extends before it
     * reads; one that then fails inside the reader (here the server rescanned, so the window is
     * rebased, and the rebase's write fails once) used to lose them: the screen said
     * `internalFailure`, and the next revalidation re-read the viewport and never the page the
     * person asked for. An owed extend survives the failure, and the next revalidation — the
     * person's "Try again" — makes it.
     */
    @Test
    fun anOwedLoadMoreSurvivesARevalidationThatFailsInternally() = owedLoadMoreSurvivesAnInternalFailure(rescanned = true)

    /**
     * The same failure in the owed extend itself: the grid is fresh, so the reconnect reads nothing
     * for it and goes straight to the extend, whose page write fails once. An extend leaves the owed
     * list only once made, so the one that threw is owed again.
     */
    @Test
    fun anOwedLoadMoreWhoseOwnWriteFailsIsOwedAgain() = owedLoadMoreSurvivesAnInternalFailure(rescanned = false)

    private fun owedLoadMoreSurvivesAnInternalFailure(rescanned: Boolean) = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(grid, pubs)
        advanceUntilIdle()
        handle.setViewport(90, 99)
        advanceUntilIdle()
        session.setOnline(false)
        advanceUntilIdle()
        handle.loadMore()
        advanceUntilIdle()
        assertEquals(100, pubs.last.items.size, "fixture: the load more was not made offline")
        if (rescanned) env.server.base.lastScan = "2026-09-24T10:00:00Z" // the reconnect's epoch differs: a rebase
        var writes = 0
        env.driver.failWrite = { sql ->
            sql.contains("cache_list_member", ignoreCase = true) && sql.trimStart().startsWith("INSERT", ignoreCase = true) && writes++ == 0
        }
        val mark = env.server.log.size
        session.setOnline(true)
        advanceUntilIdle()
        env.driver.failWrite = null
        // The condition under test: the revalidation that was to make the extend failed inside the reader.
        assertTrue(writes >= 1, "fixture: the injected write failure never fired; the test measured nothing")
        assertEquals("cached(InternalFailure)", pubs.last.freshness.label(), "fixture: the revalidation failed internally")
        assertTrue(session.reader.online, "fixture: the reconnect itself completed")
        val before = env.server.log.drop(mark).filter { it.endpoint == "getAlbumList2" }.map { it.parameters["offset"] }
        if (rescanned) {
            assertFalse("100" in before, "fixture: the extend was made before the failure: $before")
        } else {
            assertEquals(listOf<String?>("100"), before, "fixture: only the extend was read, and its write failed")
        }
        assertEquals(100, pubs.last.items.size, "fixture: the failed page was not shown")
        val retry = env.server.log.size
        handle.refresh()
        advanceUntilIdle()
        val offsets = env.server.log.drop(retry).filter { it.endpoint == "getAlbumList2" }.map { it.parameters["offset"] }
        assertTrue("100" in offsets, "the owed load more (offset 100) was lost to the internal failure: $offsets")
        assertEquals(200, pubs.last.items.size, "the page the person asked for never arrived")
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
    }

    @Test
    fun rescanRegeneratingTrackIdsReassociatesCompletedDownloads() = sessionTest { env ->
        val cache = env.cache()
        val album = CacheAlbumRecord("alb-rescan", "Rescan Album", songCount = 1)
        val oldTrack = CacheTrackRecord(
            rawId = "old-t1",
            albumRawId = "alb-rescan",
            title = "Opening Track",
            albumTitle = "Rescan Album",
            discNumber = 1,
            trackNumber = 1,
            durationMilliseconds = 180_000,
            sourceContainer = AudioContainer.Flac,
        )
        cache.writeAlbumDetail(CacheWriteStamp(cache.issue(), 1_000, "e1"), album, listOf(oldTrack))

        val db = env.database.database
        db.downloadsQueries.insertExistingDownload(
            server_id = cache.serverId,
            raw_id = "old-t1",
            transcode_profile = DownloadIdentity.ORIGINAL_PROFILE,
            download_id = "download:rescan-1",
            state = "complete",
            file_relative_path = "download:rescan-1.flac",
            expected_byte_length = 1234L,
            file_size_bytes = 1234L,
        )
        db.downloadsQueries.insertDownloadPolicyState(
            server_id = cache.serverId,
            raw_id = "old-t1",
            transcode_profile = DownloadIdentity.ORIGINAL_PROFILE,
            expected_container = "flac",
            source_duration_milliseconds = 180_000,
            source_size_bytes = 1234L,
            enqueue_sequence = 0,
            auth_generation = 1,
            updated_at_wall_clock = 1_000,
        )
        db.offlineLibraryQueries.upsertRetention(cache.serverId, "old-t1", DownloadIdentity.ORIGINAL_PROFILE, 1, 0, 0, 1_000)

        // Server rescan assigns a brand-new track ID for the same song on the same album.
        val newTrack = oldTrack.copy(rawId = "new-t1")
        cache.writeAlbumDetail(CacheWriteStamp(cache.issue(), 2_000, "e2"), album, listOf(newTrack))

        val source = DownloadedTrackSource.fromDownloads(db)
        assertEquals(setOf("new-t1"), source.downloadedTrackRawIds(cache.serverId))
        val moved = db.downloadsQueries.selectDownloadByIdentity(cache.serverId, "new-t1", DownloadIdentity.ORIGINAL_PROFILE).executeAsOneOrNull()
        assertEquals("download:rescan-1.flac", moved?.file_relative_path)
        assertEquals("complete", moved?.state)
        assertNull(db.downloadsQueries.selectDownloadByIdentity(cache.serverId, "old-t1", DownloadIdentity.ORIGINAL_PROFILE).executeAsOneOrNull())
    }

    @Test
    fun awayFromHomeUnreachableServerShowsCachedLibraryAndMarksUndownloadedTracksUnavailable() = sessionTest { env ->
        val session = LibraryReaderSession(
            env.database.database,
            env.cache(),
            env.server,
            env.scope,
            LibraryReaderConfig(lookAheadMaxPerViewport = 0),
            downloads = DownloadedTrackSource { setOf("album-0003-track-0") },
            formPost = false,
            foreground = false,
        )
        session.reader.connect()
        val albumPubs = Recorder<LibraryPublication>(env.server)
        val gridHandle = session.reader.open(grid, albumPubs)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, albumPubs.last.freshness)
        val detailPubs = Recorder<LibraryPublication>(env.server)
        val detailHandle = session.reader.open(LibraryQuery.Album(albumId(3)), detailPubs)
        advanceUntilIdle()
        assertTrue(detailPubs.last.items.isNotEmpty())

        // User leaves home: phone still has cellular (online == true) but server is unreachable.
        // Every request fails alike, the reader's `ping` included.
        env.server.failWithError["getAlbumList2"] = DomainError.Transport.Unreachable
        env.server.failWithError["getScanStatus"] = DomainError.Transport.Unreachable
        env.server.failWithError["ping"] = DomainError.Transport.Unreachable
        val artistPubs = Recorder<LibraryPublication>(env.server)
        val artistHandle = session.reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByArtist), artistPubs)
        advanceUntilIdle()

        // Unseen sort order falls back to LocalView of browsed albums instead of an empty error.
        assertEquals(LibraryItemsOrder.LocalView, artistPubs.last.order)
        assertTrue(artistPubs.last.items.isNotEmpty(), "cached albums must stay browsable away from home")

        // A list shows only the albums known to belong under its name, in the order it promises.
        val cache = env.cache()
        cache.writeAlbumDetail(CacheWriteStamp(cache.issue(), 2_000, "e2"), CacheAlbumRecord("blue", "Blue", year = 1959, genre = "Jazz",
            userState = CacheUserState(playCount = 3, played = "2026-12-02T10:00:00Z")), listOf(CacheTrackRecord("blue-1", "blue", "One")))
        cache.writeAlbumDetail(CacheWriteStamp(cache.issue(), 2_000, "e2"), CacheAlbumRecord("red", "Red", year = 1974,
            userState = CacheUserState(playCount = 9, played = "2026-12-01T10:00:00Z")), listOf(CacheTrackRecord("red-1", "red", "One")))
        for ((asked, expected) in listOf(
            LibraryQuery.AlbumList(AlbumListType.ByGenre, genre = "jazz") to listOf("blue"),
            LibraryQuery.AlbumList(AlbumListType.ByGenre, genre = "Metal") to emptyList(),
            LibraryQuery.AlbumList(AlbumListType.ByYear, fromYear = 1960, toYear = 1950) to listOf("blue"),
            LibraryQuery.AlbumList(AlbumListType.ByYear, fromYear = 1801, toYear = 1802) to emptyList(),
            LibraryQuery.AlbumList(AlbumListType.Recent) to listOf("blue", "red"),
            LibraryQuery.AlbumList(AlbumListType.Frequent) to listOf("red", "blue"),
            LibraryQuery.AlbumList(AlbumListType.Newest) to emptyList(),
        )) {
            val pubs = Recorder<LibraryPublication>(env.server)
            val handle = session.reader.open(asked, pubs)
            advanceUntilIdle()
            assertEquals(expected, pubs.last.items.map { it.rawId }, "$asked")
            handle.close()
        }

        // Behind a locked phone nobody asks again, so a failed reconnect holds nothing back there.
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(setOf(LibraryPlayability.Streamable), detailPubs.last.undownloadedPlayability())

        // In front, it republishes the open detail screen so undownloaded tracks are marked UnavailableOffline.
        session.reader.setForeground(true)
        session.reader.reconnect()
        runCurrent()
        val tracks = detailPubs.last.items.filterIsInstance<LibraryItem.Track>()
        assertEquals(LibraryPlayability.Downloaded, tracks.first { it.rawId == "album-0003-track-0" }.playability)
        assertTrue(tracks.filter { it.rawId != "album-0003-track-0" }.all { it.playability == LibraryPlayability.UnavailableOffline })

        // Returning home onto Wi-Fi (newPath = true) probes and restores Streamable playability.
        env.server.failWithError.clear()
        session.reader.setOnline(reachable = true, newPath = true)
        runCurrent()
        val recoveredTracks = detailPubs.last.items.filterIsInstance<LibraryItem.Track>()
        assertTrue(recoveredTracks.filter { it.rawId != "album-0003-track-0" }.all { it.playability == LibraryPlayability.Streamable })

        session.reader.setForeground(false)
        artistHandle.close()
        detailHandle.close()
        gridHandle.close()
    }

    private fun LibraryPublication.undownloadedPlayability(): Set<LibraryPlayability> =
        items.filterIsInstance<LibraryItem.Track>().filter { it.rawId != "album-0003-track-0" }.map { it.playability }.toSet()

    /**
     * One read that times out while the phone still has a network path says nothing about the
     * server by itself: the reader asks it with a `ping`, and only two of them failing the same way
     * make undownloaded tracks unplayable. A later answered request makes them playable again.
     */
    @Test
    fun oneTimedOutReadLeavesUndownloadedTracksPlayableUnlessThePingAlsoFails() = sessionTest { env ->
        val session = LibraryReaderSession(
            env.database.database,
            env.cache(),
            env.server,
            env.scope,
            LibraryReaderConfig(lookAheadMaxPerViewport = 0),
            downloads = DownloadedTrackSource { setOf("album-0003-track-0") },
            formPost = false,
            foreground = false,
        )
        session.reader.connect()
        val detailPubs = Recorder<LibraryPublication>(env.server)
        val detailHandle = session.reader.open(LibraryQuery.Album(albumId(3)), detailPubs)
        advanceUntilIdle()
        assertEquals(setOf(LibraryPlayability.Streamable), detailPubs.last.undownloadedPlayability(), "fixture: online tracks stream")

        // In the background nothing is read (§16.11): a timeout there sends no ping and changes nothing.
        env.server.failWithError["getAlbumList2"] = DomainError.Transport.Timeout
        env.server.failWithError["ping"] = DomainError.Transport.Timeout
        val backgroundMark = env.server.log.size
        session.reader.open(LibraryQuery.AlbumList(AlbumListType.Random)) {}.also { advanceUntilIdle() }.close()
        val backgroundSent = env.server.log.drop(backgroundMark).map { it.endpoint }
        assertTrue("getAlbumList2" in backgroundSent, "fixture: the list read was sent and timed out: $backgroundSent")
        assertFalse("ping" in backgroundSent, "nothing is read in the background: $backgroundSent")
        assertFalse(session.reader.serverUnreachable)
        env.server.failWithError.remove("ping")

        session.reader.setForeground(true)
        runCurrent()
        val before = env.server.log.size
        val slow = session.reader.open(LibraryQuery.AlbumList(AlbumListType.Newest)) {}
        runCurrent()
        val sent = env.server.log.drop(before).map { it.endpoint }
        assertTrue("getAlbumList2" in sent, "fixture: the list read was sent and timed out: $sent")
        assertEquals(1, sent.count { it == "ping" }, "one timed-out read is checked with exactly one ping: $sent")
        assertFalse(session.reader.serverUnreachable, "an answered ping must leave the server reachable")
        assertEquals(setOf(LibraryPlayability.Streamable), detailPubs.last.undownloadedPlayability())
        slow.close()

        // Control: the same timeout with pings that fail too is an unreachable server. One of them is not enough.
        env.server.failWithError["ping"] = DomainError.Transport.Timeout
        val down = session.reader.open(LibraryQuery.AlbumList(AlbumListType.Frequent)) {}
        runCurrent()
        assertFalse(session.reader.serverUnreachable, "one lost ping must not make every song unplayable")
        assertEquals(setOf(LibraryPlayability.Streamable), detailPubs.last.undownloadedPlayability())
        advanceTimeBy(session.reader.config.serverProbeAgainMillis + 1)
        assertTrue(session.reader.serverUnreachable, "two timed-out pings must mark the server unreachable")
        assertEquals(setOf(LibraryPlayability.UnavailableOffline), detailPubs.last.undownloadedPlayability())
        down.close()

        // Any answered request clears it.
        env.server.failWithError.clear()
        session.reader.open(LibraryQuery.Album(albumId(4))) {}.also { runCurrent() }.close()
        assertFalse(session.reader.serverUnreachable)
        assertEquals(setOf(LibraryPlayability.Streamable), detailPubs.last.undownloadedPlayability())
        session.reader.setForeground(false)
        detailHandle.close()
    }

    /**
     * A dead spot: nothing fails and nothing comes. The reader notices it by itself, and a page with nothing to show
     * says so although its read is still out. On a line that brings bytes of anything it never does, however long an
     * answer takes: a song that fills a slow line must not make every other song unplayable.
     */
    @Test
    fun aSilentLineIsNoticedAndASlowOneIsNot() = sessionTest { env ->
        val session = LibraryReaderSession(
            env.database.database, env.cache(), env.server, env.scope, LibraryReaderConfig(lookAheadMaxPerViewport = 0),
            downloads = DownloadedTrackSource { emptySet() }, formPost = false, foreground = false,
        )
        session.reader.connect()
        session.reader.setForeground(true)
        runCurrent()
        val away = mutableListOf<Boolean>()
        session.reader.serverAwayChanged = { away += it }
        env.server.holdBeforeApply += listOf("getAlbum", "ping")

        val slowPubs = Recorder<LibraryPublication>(env.server)
        val slow = session.reader.open(LibraryQuery.Album(albumId(3)), slowPubs)
        repeat(60) {
            advanceTimeBy(1_000)
            ConnectionNetworkEvents.heard()
        }
        assertEquals(emptyList(), away, "a line that brings bytes is alive")
        assertEquals(0, env.server.count("ping"))
        assertEquals(LibraryFreshness.Loading, slowPubs.last.freshness)
        slow.close()

        val pubs = Recorder<LibraryPublication>(env.server)
        val dead = session.reader.open(LibraryQuery.Album(albumId(4)), pubs)
        advanceTimeBy(8_000)
        assertEquals(emptyList(), away, "both pings have their own patience")
        advanceTimeBy(5_000)
        assertEquals(listOf(true), away)
        assertEquals(LibraryFreshness.Unavailable(LibraryUnavailableReason.Failed(DomainError.Transport.Unreachable)), pubs.last.freshness)

        // Something of the server's arrives: it is asked at once and not after the wait that has grown meanwhile.
        advanceTimeBy(60_000)
        env.server.holdBeforeApply -= "ping"
        ConnectionNetworkEvents.heard()
        advanceTimeBy(1_001)
        assertEquals(listOf(true, false), away)
        dead.close()

        // A song waiting for its sound is enough, though the player's requests don't pass here.
        env.server.release()
        runCurrent()
        env.server.holdBeforeApply += "ping"
        session.reader.songWaits(true)
        advanceTimeBy(13_000)
        assertEquals(listOf(true, false, true), away)

        // The phone locks and songs play on. Nobody asks for the server there, so it isn't held to be away there either.
        var collectionsTold = 0
        session.reader.localCollectionsChanged = { collectionsTold += 1 }
        env.server.holdBeforeApply += "getScanStatus"
        session.reader.setForeground(false)
        assertEquals(listOf(true, false, true, false), away)
        assertEquals(1, collectionsTold, "My Library's songs are offered again too")
        advanceTimeBy(60_000)
        assertEquals(4, away.size)
        session.reader.setForeground(true)
        advanceTimeBy(9_500)
        assertEquals(listOf(true, false, true, false, true), away, "the return asks at once")
        session.reader.setForeground(false)
    }

    /**
     * In the foreground, a server found unreachable is asked again after
     * [LibraryReaderConfig.reconnectRetryInitialMillis] with no other request or report, so tracks
     * become playable again once it answers; nothing is asked before the wait.
     */
    @Test
    fun anUnreachableServerIsPingedAgainInTheForegroundAndRecovers() = sessionTest { env ->
        val session = LibraryReaderSession(
            env.database.database,
            env.cache(),
            env.server,
            env.scope,
            LibraryReaderConfig(lookAheadMaxPerViewport = 0),
            downloads = DownloadedTrackSource { setOf("album-0003-track-0") },
            formPost = false,
            foreground = false,
        )
        session.reader.connect()
        val detailPubs = Recorder<LibraryPublication>(env.server)
        val detailHandle = session.reader.open(LibraryQuery.Album(albumId(3)), detailPubs)
        advanceUntilIdle()
        session.reader.setForeground(true)
        runCurrent()

        env.server.failWithError["getAlbumList2"] = DomainError.Transport.Unreachable
        env.server.failWithError["ping"] = DomainError.Transport.Unreachable
        val list = session.reader.open(LibraryQuery.AlbumList(AlbumListType.Newest)) {}
        advanceTimeBy(session.reader.config.serverProbeAgainMillis)
        runCurrent()
        assertTrue(session.reader.serverUnreachable, "fixture: the read and its pings all failed")
        assertEquals(setOf(LibraryPlayability.UnavailableOffline), detailPubs.last.undownloadedPlayability())

        env.server.failWithError.clear()
        val pingsBefore = env.server.log.count { it.endpoint == "ping" }
        advanceTimeBy(session.reader.config.reconnectRetryInitialMillis - 1)
        runCurrent()
        assertEquals(pingsBefore, env.server.log.count { it.endpoint == "ping" }, "pinged again before the wait")
        assertTrue(session.reader.serverUnreachable)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(pingsBefore + 1, env.server.log.count { it.endpoint == "ping" }, "no re-probe after the wait")
        assertFalse(session.reader.serverUnreachable, "an answered re-probe must clear the flag")
        assertEquals(setOf(LibraryPlayability.Streamable), detailPubs.last.undownloadedPlayability())
        session.reader.setForeground(false)
        list.close()
        detailHandle.close()
    }

    @Test
    fun aDownloadedSongOpensItsAlbumWithoutAnAlbumRecord() = sessionTest { env ->
        val cache = env.cache()
        cache.writeEntities(CacheWriteStamp(cache.issue(), 1_000, "e1"), CacheEntitySource.Search, CacheEntities(tracks = listOf(
            CacheTrackRecord("one", "album", "One", albumTitle = "Release"),
            CacheTrackRecord("two", "album", "Two", albumTitle = "Release"),
        )))
        assertNull(cache.album("album"))
        val session = LibraryReaderSession(env.database.database, cache, env.server, env.scope, LibraryReaderConfig(),
            downloads = DownloadedTrackSource { setOf("two") }, formPost = false, foreground = false)
        session.setOnline(false)
        advanceUntilIdle()
        val page = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(LibraryQuery.Album("album", downloadedOnly = true), page)
        advanceUntilIdle()
        assertEquals("Release", (page.last.header as LibraryItem.Album).title)
        assertEquals(listOf("two"), page.last.items.map { it.rawId })
        assertEquals(LibraryPlayability.Downloaded, (page.last.items.single() as LibraryItem.Track).playability)
        handle.close()
    }

    /**
     * Downloaded lists an album whose page was never opened: its summary came from a list, its
     * songs were downloaded from a playlist or a search, so the cache holds no album detail. Its
     * Downloaded view still lists those songs, in album order, and counts them — offline and
     * online, before the detail is read — and the whole album offline says it needs the server.
     */
    @Test
    fun aDownloadedAlbumWhoseDetailWasNeverReadListsItsDownloadedSongs() = sessionTest { env ->
        val cache = env.cache()
        val stamp = CacheWriteStamp(cache.issue(), 1_000, "e1")
        cache.writeEntities(stamp, CacheEntitySource.ListPage, CacheEntities(
            albums = listOf(CacheAlbumRecord(rawId = "crooked", title = "Crooked Rain", songCount = 12, durationMilliseconds = 2_500_000)),
        ))
        cache.writeEntities(stamp, CacheEntitySource.Search, CacheEntities(tracks = listOf(
            CacheTrackRecord(rawId = "unity", albumRawId = "crooked", title = "5 - 4 = Unity", trackNumber = 8, durationMilliseconds = 129_000),
            CacheTrackRecord(rawId = "silence", albumRawId = "crooked", title = "Silence Kid", trackNumber = 1, durationMilliseconds = 180_000),
            CacheTrackRecord(rawId = "hair", albumRawId = "crooked", title = "Cut Your Hair", trackNumber = 4, durationMilliseconds = 186_000),
        )))
        assertFalse(cache.album("crooked")!!.detailComplete, "fixture: the album's detail was never read")
        val session = LibraryReaderSession(
            env.database.database, cache, env.server, env.scope, LibraryReaderConfig(lookAheadMaxPerViewport = 0),
            downloads = DownloadedTrackSource { setOf("unity", "silence") },
            formPost = false,
            foreground = false,
        )
        session.setOnline(false)
        advanceUntilIdle()

        val downloaded = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(LibraryQuery.Album("crooked", downloadedOnly = true), downloaded)
        advanceUntilIdle()
        val offline = downloaded.last
        assertEquals(LibraryItemsState.Present, offline.itemsState)
        assertEquals(listOf("silence", "unity"), offline.items.map { it.rawId }, "the downloaded songs, in album order")
        val header = offline.header as LibraryItem.Album
        assertEquals(12, header.songCount)
        assertEquals(309_000L, header.durationMilliseconds)
        assertEquals(2, offline.total)
        handle.close()

        val whole = Recorder<LibraryPublication>(env.server)
        val wholeHandle = session.reader.open(LibraryQuery.Album("crooked"), whole)
        advanceUntilIdle()
        assertEquals(LibraryItemsState.Unavailable, whole.last.itemsState, "the whole album offline needs the server")
        assertEquals(12, (whole.last.header as LibraryItem.Album).songCount)
        wholeHandle.close()

        // Online, before the detail arrives, every publication already lists the downloaded songs.
        session.setOnline(true)
        advanceUntilIdle()
        val online = Recorder<LibraryPublication>(env.server)
        val onlineHandle = session.reader.open(LibraryQuery.Album("crooked", downloadedOnly = true), online)
        assertTrue(online.all.isNotEmpty(), "fixture: the open published")
        assertEquals(listOf("silence", "unity"), online.all.first().value.items.map { it.rawId }, "the first paint before the read")
        assertEquals(12, (online.all.first().value.header as LibraryItem.Album).songCount)
        onlineHandle.close()
    }

    @Test
    fun goneAlbumWithDownloadedTracksStillShowsDownloadedTracks() = sessionTest { env ->
        val session = LibraryReaderSession(
            env.database.database,
            env.cache(),
            env.server,
            env.scope,
            LibraryReaderConfig(lookAheadMaxPerViewport = 0),
            downloads = DownloadedTrackSource { setOf("album-0003-track-0") },
            formPost = false,
            foreground = false,
        )
        session.reader.connect()
        val detailPubs = Recorder<LibraryPublication>(env.server)
        val handle = session.reader.open(LibraryQuery.Album(albumId(3)), detailPubs)
        advanceUntilIdle()

        // Simulate album becoming gone on the server after a rescan.
        env.cache().markAlbumNotFound(env.cache().issue(), albumId(3))
        session.reader.downloadsChanged()
        advanceUntilIdle()

        assertEquals(LibraryItemsState.Present, detailPubs.last.itemsState)
        assertEquals(listOf("album-0003-track-0"), detailPubs.last.items.map { it.rawId })
        assertEquals(LibraryPlayability.Downloaded, (detailPubs.last.items.single() as LibraryItem.Track).playability)
        handle.close()
    }

    @Test
    fun rescanDoesNotStealDeletedTrackDownloadOntoAlreadyPresentSibling() = sessionTest { env ->
        val cache = env.cache()
        val album = CacheAlbumRecord(rawId = "ambig-album", title = "Ambiguous", songCount = 2)
        val trackA = CacheTrackRecord(rawId = "dup-a", title = "Interlude", albumRawId = "ambig-album", durationMilliseconds = 60_000)
        val trackB = CacheTrackRecord(rawId = "dup-b", title = "Interlude", albumRawId = "ambig-album", durationMilliseconds = 60_000)
        cache.writeAlbumDetail(CacheWriteStamp(cache.issue(), 1_000, "e1"), album, listOf(trackA, trackB))

        val db = env.database.database
        db.downloadsQueries.insertExistingDownload(
            server_id = cache.serverId,
            raw_id = "dup-a",
            transcode_profile = DownloadIdentity.ORIGINAL_PROFILE,
            download_id = "dl-dup-a",
            state = "complete",
            file_relative_path = "dl-dup-a.mp3",
            expected_byte_length = 4096L,
            file_size_bytes = 4096L,
        )
        db.downloadsQueries.insertDownloadPolicyState(
            server_id = cache.serverId,
            raw_id = "dup-a",
            transcode_profile = DownloadIdentity.ORIGINAL_PROFILE,
            expected_container = "mp3",
            source_duration_milliseconds = 60_000,
            source_size_bytes = 4096L,
            enqueue_sequence = 0,
            auth_generation = 1,
            updated_at_wall_clock = 1_000,
        )

        // Track A is deleted from the server while already-present sibling Track B stays untouched.
        cache.writeAlbumDetail(CacheWriteStamp(cache.issue(), 2_000, "e2"), album.copy(songCount = 1), listOf(trackB))

        assertEquals(1, db.downloadsQueries.selectDownloadsForItem(cache.serverId, "dup-a").executeAsList().size)
        assertTrue(db.downloadsQueries.selectDownloadsForItem(cache.serverId, "dup-b").executeAsList().isEmpty())
    }

    // ---- Rescan re-association: what must NOT move, and what moves with the file ------------------

    private fun rescanTrack(
        rawId: String,
        disc: Int? = 1,
        number: Int? = 1,
        title: String = "Intro",
        duration: Long = 60_000,
        container: AudioContainer? = AudioContainer.Flac,
        size: Long? = null,
    ) = CacheTrackRecord(
        rawId = rawId,
        albumRawId = "rescan-album",
        title = title,
        albumTitle = "Rescan",
        discNumber = disc,
        trackNumber = number,
        durationMilliseconds = duration,
        sourceContainer = container,
        sourceSizeBytes = size,
    )

    /** A complete original-profile download of [rawId] at `<rawId>.file`, explicitly kept. */
    private fun seedCompleteDownload(env: SessionEnv, serverId: String, rawId: String, sourceSize: Long? = null) {
        val db = env.database.database
        db.downloadsQueries.insertExistingDownload(
            server_id = serverId,
            raw_id = rawId,
            transcode_profile = DownloadIdentity.ORIGINAL_PROFILE,
            download_id = "dl-$rawId",
            state = "complete",
            file_relative_path = "$rawId.file",
            expected_byte_length = 4096L,
            file_size_bytes = 4096L,
        )
        db.downloadsQueries.insertDownloadPolicyState(
            server_id = serverId,
            raw_id = rawId,
            transcode_profile = DownloadIdentity.ORIGINAL_PROFILE,
            expected_container = "flac",
            source_duration_milliseconds = 60_000,
            source_size_bytes = sourceSize,
            enqueue_sequence = 0,
            auth_generation = 1,
            updated_at_wall_clock = 1_000,
        )
        db.offlineLibraryQueries.upsertRetention(serverId, rawId, DownloadIdentity.ORIGINAL_PROFILE, 1, 0, 0, 1_000)
        db.seenCacheQueries.insertPin(serverId, "track", rawId, "download")
    }

    /** Writes [before], seeds downloads of [downloaded], rescans to [after]; returns each id's file path. */
    private fun TestScope.rescan(
        env: SessionEnv,
        before: List<CacheTrackRecord>,
        downloaded: List<String>,
        after: List<CacheTrackRecord>,
        sourceSize: Long? = null,
    ): Map<String, String?> {
        val cache = env.cache()
        val album = CacheAlbumRecord("rescan-album", "Rescan", songCount = before.size)
        cache.writeAlbumDetail(CacheWriteStamp(cache.issue(), 1_000, "e1"), album, before)
        downloaded.forEach { seedCompleteDownload(env, cache.serverId, it, sourceSize) }
        cache.writeAlbumDetail(CacheWriteStamp(cache.issue(), 2_000, "e2"), album.copy(songCount = after.size), after)
        val db = env.database.database
        return (before + after).map { it.rawId }.distinct().associateWith { id ->
            db.downloadsQueries.selectDownloadByIdentity(cache.serverId, id, DownloadIdentity.ORIGINAL_PROFILE)
                .executeAsOneOrNull()?.file_relative_path
        }
    }

    @Test
    fun rescanMovesNothingWhenTwoNewTracksShareTheGoneTracksKey() = sessionTest { env ->
        val paths = rescan(
            env,
            before = listOf(rescanTrack("old-a")),
            downloaded = listOf("old-a"),
            after = listOf(rescanTrack("new-a"), rescanTrack("new-b")),
        )
        assertEquals("old-a.file", paths["old-a"], "an ambiguous replacement must leave the download where it was")
        assertNull(paths["new-a"])
        assertNull(paths["new-b"])
    }

    @Test
    fun rescanMovesNothingWhenTwoGoneTracksShareTheNewTracksKey() = sessionTest { env ->
        // Only one of the two gone tracks was downloaded; the other still makes the key ambiguous.
        val paths = rescan(
            env,
            before = listOf(rescanTrack("old-a"), rescanTrack("old-b")),
            downloaded = listOf("old-a"),
            after = listOf(rescanTrack("new-a")),
        )
        assertEquals("old-a.file", paths["old-a"])
        assertNull(paths["new-a"], "one of two identical gone tracks must not be guessed onto the new one")
    }

    @Test
    fun rescanMovesEachDiscsTrackToTheSameDisc() = sessionTest { env ->
        val paths = rescan(
            env,
            before = listOf(rescanTrack("old-d1", disc = 1), rescanTrack("old-d2", disc = 2)),
            downloaded = listOf("old-d1", "old-d2"),
            after = listOf(rescanTrack("new-d2", disc = 2), rescanTrack("new-d1", disc = 1)),
        )
        assertEquals("old-d1.file", paths["new-d1"], "disc 1's file must follow disc 1's track: $paths")
        assertEquals("old-d2.file", paths["new-d2"], "disc 2's file must follow disc 2's track: $paths")
        assertNull(paths["old-d1"])
        assertNull(paths["old-d2"])
    }

    @Test
    fun rescanDoesNotMoveADownloadOntoATrackWhoseDurationDiffers() = sessionTest { env ->
        val paths = rescan(
            env,
            before = listOf(rescanTrack("old-a", duration = 60_000)),
            downloaded = listOf("old-a"),
            after = listOf(rescanTrack("new-a", duration = 61_000)),
        )
        assertEquals("old-a.file", paths["old-a"])
        assertNull(paths["new-a"])
    }

    @Test
    fun rescanDoesNotMoveADownloadOntoATrackInAnotherContainer() = sessionTest { env ->
        val paths = rescan(
            env,
            before = listOf(rescanTrack("old-a", container = AudioContainer.Flac)),
            downloaded = listOf("old-a"),
            after = listOf(rescanTrack("new-a", container = AudioContainer.Mp3)),
        )
        assertEquals("old-a.file", paths["old-a"], "a FLAC download must not stand in for an MP3 source")
        assertNull(paths["new-a"])
    }

    @Test
    fun rescanDoesNotMoveADownloadOntoASourceOfAnotherSize() = sessionTest { env ->
        val paths = rescan(
            env,
            before = listOf(rescanTrack("old-a", size = 1_000_000)),
            downloaded = listOf("old-a"),
            after = listOf(rescanTrack("new-a", size = 1_200_000)),
            sourceSize = 1_000_000,
        )
        assertEquals("old-a.file", paths["old-a"], "a re-ripped file of another size is not the downloaded one")
        assertNull(paths["new-a"])
    }

    @Test
    fun aMovedDownloadKeepsItsRetentionAndPinAndTakesTheNewTracksSize() = sessionTest { env ->
        // The download recorded no source size; the old snapshot says 1 000 000 and the new track
        // 1 200 000. The new track's reading is what the moved row and snapshot must carry.
        val paths = rescan(
            env,
            before = listOf(rescanTrack("old-a", size = 1_000_000)),
            downloaded = listOf("old-a"),
            after = listOf(rescanTrack("new-a", size = 1_200_000)),
            sourceSize = null,
        )
        assertEquals("old-a.file", paths["new-a"], "fixture: the download moved")
        val cache = env.cache()
        val db = env.database.database
        val retention = db.offlineLibraryQueries.selectRetention(cache.serverId, "new-a", DownloadIdentity.ORIGINAL_PROFILE).executeAsOneOrNull()
        assertEquals(1L, retention?.explicit_download, "the explicit keep must move with the file")
        val pins = db.seenCacheQueries.selectPins(cache.serverId).executeAsList().filter { it.reason == "download" }.map { it.raw_id }
        assertTrue("new-a" in pins, "the download pin must move: $pins")
        assertFalse("old-a" in pins, "the gone track's pin must go: $pins")
        val moved = db.downloadsQueries.selectDownloadByIdentity(cache.serverId, "new-a", DownloadIdentity.ORIGINAL_PROFILE).executeAsOne()
        assertEquals(1_200_000L, moved.source_size_bytes)
        assertEquals(1_200_000L, db.offlineLibraryQueries.selectSourceSnapshot(cache.serverId, "new-a").executeAsOneOrNull()?.size_bytes)
    }
}
