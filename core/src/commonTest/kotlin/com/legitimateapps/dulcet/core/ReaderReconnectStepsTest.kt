package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reconnect's step sequence (§16.14), driven through the production [LibraryReaderSession]:
 * one sequence at a time; a failure inside it strands nothing; a screen says `revalidating` only
 * when a read is coming; an epoch change reaches open searches; and the platform's reachability
 * report is the reader's, never overwritten. Request counts and publication sequences are
 * asserted, never wall time.
 */
class ReaderReconnectStepsTest {
    private val grid = LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName)
    private val album3 = LibraryEntityRef(LibraryEntityKind.Album, albumId(3))

    /** Opens the alphabetical grid once so the cache holds albums 0000..0099 and their epoch. */
    private suspend fun TestScope.primed(env: SessionEnv, session: LibraryReaderSession = env.session()): LibraryReaderSession {
        session.reader.connect()
        session.reader.open(grid) {}.also { advanceUntilIdle() }.close()
        return session
    }

    private suspend fun TestScope.offlineSearch(session: LibraryReaderSession, env: SessionEnv): Recorder<LibrarySearchPublication> {
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(LibrarySearchConfig(debounceMillis = 0), listener = pubs).updateQuery("Album 002")
        advanceUntilIdle()
        assertIs<SearchScope.DeviceOffline>(pubs.last.scope, "fixture: the search says offline")
        return pubs
    }

    private fun LibraryFreshness.label(): String =
        (this as? LibraryFreshness.Cached)?.reason?.let { "cached(" + it::class.simpleName + ")" } ?: this::class.simpleName.orEmpty()

    // ---- The server's answer is told at once, and the screens read side by side --------------------------

    /**
     * Opening the app used to re-read every shelf one after another and only then say the server
     * was there: six seconds on a phone whose server had answered after one (OBSERVED 2026-12-22).
     */
    @Test
    fun theServersAnswerIsToldBeforeAnyOpenScreenIsReadAgainAndTheScreensReadSideBySide() = sessionTest { env ->
        val session = env.session()
        session.setOnline(false)
        val shelves = listOf(AlbumListType.Newest, AlbumListType.Recent, AlbumListType.Frequent, AlbumListType.Random)
        shelves.forEach { session.reader.open(LibraryQuery.AlbumList(it)) {} }
        advanceUntilIdle()
        var toldAt: List<String>? = null
        session.reader.serverAnswered = { toldAt = env.server.log.map { it.endpoint } }
        env.server.holdBeforeApply += "getAlbumList2"
        val run = env.scope.launch { session.reader.reconnect() }
        advanceUntilIdle()
        assertEquals(0, toldAt?.count { it == "getAlbumList2" }, "the answer waited for a screen's read")
        assertTrue(toldAt.orEmpty().contains("getScanStatus"), "fixture: the reader had read the epoch")
        assertEquals(3, env.server.heldCount, "three shelves read at once, one request short of the bound")
        // The fourth request is there for the page a person opens meanwhile.
        session.reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName)) {}
        advanceUntilIdle()
        assertEquals(4, env.server.heldCount, "a page opened now waited behind the shelves")
        env.server.holdBeforeApply.clear()
        env.server.release()
        advanceUntilIdle()
        assertTrue(run.isCompleted)
        assertTrue(shelves.all { type -> env.server.log.any { it.parameters["type"] == type.wireName } })
    }

    /** While the saved account signs in, a song reads as it will once it has; a failure ends that. */
    @Test
    fun songsReadAsPlayableWhileTheSignInRunsAndNotAfterItFails() = sessionTest { env ->
        val session = primed(env)
        session.reader.open(LibraryQuery.Album(albumId(3))) {}.also { advanceUntilIdle() }.close()
        session.setOnline(false)
        val pubs = Recorder<LibraryPublication>(env.server)
        fun playability() = pubs.last.items.filterIsInstance<LibraryItem.Track>().map { it.playability }.distinct()
        session.reader.open(LibraryQuery.Album(albumId(3)), pubs)
        advanceUntilIdle()
        assertEquals(listOf(LibraryPlayability.UnavailableOffline), playability())
        val sent = env.server.log.size
        session.reader.expectServer(true)
        assertEquals(listOf(LibraryPlayability.Streamable), playability())
        assertEquals(sent, env.server.log.size, "expecting the server sent it something")
        session.reader.expectServer(false)
        assertEquals(listOf(LibraryPlayability.UnavailableOffline), playability())
        // An unreachable report ends it, and so does the first answer, which makes it true.
        session.reader.expectServer(true)
        session.setOnline(false)
        assertEquals(listOf(LibraryPlayability.UnavailableOffline), playability())
        session.reader.expectServer(true)
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(listOf(LibraryPlayability.Streamable), playability())
        session.setOnline(false)
        assertEquals(listOf(LibraryPlayability.UnavailableOffline), playability())
    }

    // ---- A failure inside the sequence strands nothing ----------------------------------------------------

    /**
     * A screen's listener that throws at the transition is the listener's failure, not the
     * reconnect's: the sequence runs on, and the open search is revalidated. It used to end the
     * reconnect as `InternalFailure` with the reader online and the search still saying offline.
     */
    @Test
    fun aThrowingWindowListenerNeverAbortsTheReconnect() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        var throwing = false
        var thrown = 0
        session.reader.open(grid) {
            if (throwing) {
                thrown += 1
                error("listener failed")
            }
        }
        val search = offlineSearch(session, env)
        throwing = true
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        assertTrue(thrown > 0, "fixture: the listener threw during the reconnect")
        assertIs<ReaderConnectionOutcome.Read>(outcome, "a throwing listener aborted the reconnect")
        assertTrue(session.reader.online)
        assertEquals(SearchScope.ServerAndDevice, search.last.scope, "the open search was never revalidated")
    }

    /**
     * A step that throws after the transition (here the downloaded-album recheck, §16.14 step 4)
     * leaves the reader offline again — every open search back on the device — and the next
     * reachability report runs the whole sequence again. It used to leave the reader online, so
     * that report did nothing.
     */
    @Test
    fun anInternalFailureAfterTheTransitionLeavesTheReaderOfflineAndTheNextReportRunsItAgain() = sessionTest { env ->
        var failing = false
        var hookCalls = 0
        val session = primed(
            env,
            LibraryReaderSession(
                env.database.database, env.cache(), env.server, env.scope, LibraryReaderConfig(lookAheadMaxPerViewport = 0),
                downloads = DownloadedTrackSource {
                    hookCalls += 1
                    if (failing) error("hook failed") else emptySet()
                },
                formPost = false,
                foreground = false,
            ),
        )
        session.setOnline(false)
        val search = offlineSearch(session, env)
        env.server.base.lastScan = "2026-09-24T10:00:00Z" // a changed epoch, so the recheck runs
        failing = true
        val calls = hookCalls
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        assertTrue(hookCalls > calls, "fixture: the recheck ran and threw")
        assertEquals(ReaderConnectionOutcome.InternalFailure, outcome)
        assertFalse(session.reader.online, "an InternalFailure after the transition left the reader online")
        assertIs<SearchScope.DeviceOffline>(search.last.scope, "the search says it is connected to a reader that is not")

        failing = false
        val scans = env.server.count("getScanStatus")
        session.setOnline(true)
        advanceUntilIdle()
        assertTrue(env.server.count("getScanStatus") > scans, "the next report did not run the sequence again")
        assertTrue(session.reader.online)
        assertEquals(SearchScope.ServerAndDevice, search.last.scope)
    }

    /**
     * A window whose own reconnect check cannot be answered (its stored state cannot be read) says
     * so on its own screen, and the reconnect runs on for everything else: the reader is online
     * and the open search is revalidated.
     */
    @Test
    fun aWindowWhoseReconnectCheckThrowsDoesNotStopTheReconnect() = sessionTest { env ->
        val session = primed(env)
        val window = Recorder<LibraryPublication>(env.server)
        session.reader.open(grid, window)
        advanceUntilIdle()
        session.setOnline(false)
        val search = offlineSearch(session, env)
        env.driver.failRead = { sql -> sql.startsWith("SELECT") && sql.contains("FROM cache_list WHERE server_id = ? AND list_key = ?") }
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        env.driver.failRead = null
        assertTrue(env.driver.failedReads > 0, "fixture: the window's stored state could not be read")
        assertIs<ReaderConnectionOutcome.Read>(outcome, "one window's failing check stopped the reconnect")
        assertTrue(session.reader.online)
        assertEquals(SearchScope.ServerAndDevice, search.last.scope)
    }

    // ---- One sequence at a time -----------------------------------------------------------------------------

    /**
     * A reachability report and a foreground reconnect arriving together, plus a second reconnect,
     * run the step sequence ONCE: one epoch reading, one re-read of the window.
     */
    @Test
    fun aReportAndTwoReconnectsTogetherRunTheStepsOnce() = sessionTest { env ->
        val session = primed(env)
        session.reader.open(grid) {}
        advanceUntilIdle()
        session.setOnline(false)
        env.server.base.lastScan = "2026-09-24T11:00:00Z" // a changed epoch: the window re-reads
        val mark = env.server.log.size
        session.setOnline(true)
        val outcomes = mutableListOf<ReaderConnectionOutcome>()
        env.scope.launch { outcomes += session.reader.reconnect() }
        env.scope.launch { outcomes += session.reader.reconnect() }
        advanceUntilIdle()
        val sent = env.server.endpoints().drop(mark)
        assertEquals(1, sent.count { it == "getMusicFolders" }, "the step sequence ran more than once: $sent")
        assertEquals(1, sent.count { it == "getAlbumList2" }, "the window was re-read more than once: $sent")
        assertEquals(2, outcomes.size)
        assertTrue(outcomes.all { it is ReaderConnectionOutcome.Read })
        assertEquals(1, outcomes.distinct().size, "the joined reconnects saw different readings")
    }

    /**
     * An unreachable report cancels the reconnect in flight AND forgets it, so a reachable report
     * straight after it starts a fresh reconnect instead of joining the cancelled one: the epoch is
     * read again and the reader comes back online.
     */
    @Test
    fun aReachableReportRightAfterAnUnreachableOneStartsAFreshReconnect() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        advanceUntilIdle()
        env.server.holdBeforeApply += "getScanStatus"
        val scans = env.server.count("getScanStatus")
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(1, env.server.heldCount, "fixture: the first reconnect waits on its epoch read")
        session.setOnline(false)
        session.setOnline(true) // before the cancelled reconnect has finished
        env.server.holdBeforeApply.clear()
        advanceUntilIdle()
        env.server.release()
        advanceUntilIdle()
        assertEquals(1, env.server.cancelledWhileHeld, "fixture: the first reconnect was cancelled while it waited")
        assertEquals(scans + 2, env.server.count("getScanStatus"), "no fresh reconnect read the epoch")
        assertTrue(session.reader.online, "the reachable report joined the cancelled reconnect")
    }

    /**
     * The real identity probe answers `Transport.Cancelled` when its coroutine is cancelled, rather than
     * throwing, so the run the report cancelled carries on with that answer. Nothing asked what it found:
     * the person's state is the fresh reconnect's, whatever order the two finish in.
     */
    @Test
    fun aReconnectAReportCancelledSaysNothingAboutTheServer() = sessionTest { env ->
        var probing = false
        val reader = LibraryReaderSession(env.database.database, env.cache(), env.server, env.scope,
            formPost = false, foreground = false, validateServerIdentity = {
                if (!probing) null else try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    DomainError.Transport.Cancelled
                }
            }).reader
        val answers = mutableListOf<ReaderConnectionOutcome>()
        reader.reconnectObserver = { answers += it }
        reader.setOnline(false)
        advanceUntilIdle()
        probing = true
        reader.setOnline(true)
        runCurrent()
        probing = false
        env.server.failWithError["getScanStatus"] = DomainError.Transport.Unreachable
        reader.setOnline(false)
        reader.setOnline(true)
        runCurrent()
        assertTrue(answers.isNotEmpty(), "the condition under test: the fresh reconnect answered")
        assertEquals(listOf<ReaderConnectionOutcome>(ReaderConnectionOutcome.Failed(DomainError.Transport.Unreachable)), answers.distinct(),
            "the cancelled reconnect spoke")
        assertEquals(null, reader.standstill, "the cancelled reconnect left the screens saying it failed")
        env.server.failWithError.clear()
    }

    /**
     * A probe that lost a race with a change of route or a newer negotiation also answers
     * `Transport.Cancelled`, with nothing cancelling it. It found nothing about the server, so asking
     * again is the answer: left alone, the reader would sit offline until the person tried.
     */
    @Test
    fun aProbeThatWasSupersededIsAskedAgainByItself() = sessionTest { env ->
        var superseded = false
        val reader = LibraryReaderSession(env.database.database, env.cache(), env.server, env.scope,
            formPost = false, foreground = false,
            validateServerIdentity = { if (superseded) DomainError.Transport.Cancelled else null }).reader
        reader.setForeground(true)
        reader.setOnline(false)
        advanceTimeBy(1)
        superseded = true
        reader.setOnline(true)
        runCurrent()
        assertFalse(reader.online, "the condition under test: the superseded probe left the reader offline")
        assertEquals(null, reader.standstill, "a superseded probe is not a failure to stop at")
        superseded = false
        advanceTimeBy(LibraryReaderConfig().reconnectRetryMaxMillis + 1)
        runCurrent()
        assertTrue(reader.online, "nothing asked again")
        reader.setForeground(false)
    }

    /**
     * A reachable report whose reconnect fails leaves the reader offline and the platform's report
     * standing as reachable. Another reachable report — the platform reporting a further change while
     * the server stays reachable — runs the sequence again; it is not swallowed as a repeat.
     */
    @Test
    fun aRepeatedReachableReportAfterAFailedReconnectRunsItAgain() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        advanceUntilIdle()
        env.server.failWithError["getScanStatus"] = DomainError.Transport.Timeout
        val scans = env.server.count("getScanStatus")
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(scans + 1, env.server.count("getScanStatus"), "fixture: the report's reconnect tried the epoch")
        assertFalse(session.reader.online, "fixture: the failed reconnect left the reader offline")
        assertTrue(session.reader.reachable, "fixture: the platform's report stands")
        env.server.failWithError.clear()
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(scans + 2, env.server.count("getScanStatus"), "the repeated report was swallowed")
        assertTrue(session.reader.online)
    }

    /**
     * Cancelling a caller of `reconnect()` stops only that caller's wait: the caller is cancelled —
     * never handed an outcome — and the reconnect runs on, so a caller still waiting gets the
     * reading and the reader comes back online.
     */
    @Test
    fun aCancelledCallerOfReconnectIsCancelledAndTheReconnectRunsOn() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        advanceUntilIdle()
        env.server.holdBeforeApply += "getScanStatus"
        var handedToTheCancelledCaller: ReaderConnectionOutcome? = null
        var callerSawItsCancellation = false
        var handedToTheWaitingCaller: ReaderConnectionOutcome? = null
        val caller = env.scope.launch {
            try {
                handedToTheCancelledCaller = session.reader.reconnect()
            } catch (cancellation: CancellationException) {
                callerSawItsCancellation = true
                throw cancellation
            }
        }
        env.scope.launch { handedToTheWaitingCaller = session.reader.reconnect() }
        advanceUntilIdle()
        assertEquals(1, env.server.heldCount, "fixture: both callers wait on one epoch read")
        caller.cancel()
        advanceUntilIdle()
        assertTrue(callerSawItsCancellation, "the cancelled caller was not cancelled")
        assertNull(handedToTheCancelledCaller, "the cancelled caller was handed an outcome")
        assertEquals(0, env.server.cancelledWhileHeld, "cancelling one caller cancelled the reconnect")
        env.server.holdBeforeApply.clear()
        env.server.release()
        advanceUntilIdle()
        assertIs<ReaderConnectionOutcome.Read>(handedToTheWaitingCaller, "the caller still waiting got no reading")
        assertTrue(session.reader.online)
    }

    /** "Reachable, while online: no effect" — no request and no publication. */
    @Test
    fun aReachableReportWhileOnlineDoesNothing() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibraryPublication>(env.server)
        session.reader.open(grid, pubs)
        advanceUntilIdle()
        val mark = env.server.log.size
        val published = pubs.all.size
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), env.server.endpoints().drop(mark))
        assertEquals(published, pubs.all.size)
    }

    // ---- Never a spinner with nothing coming ------------------------------------------------------------------

    /**
     * A foreground reconnect of a reader that is already online, with nothing changed: a fresh
     * window is not re-read and is not republished at all — no `revalidating` with nothing coming,
     * and no transition relabelling, because there was no transition.
     */
    @Test
    fun aForegroundReconnectOfAnOnlineReaderRepublishesNoFreshWindow() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibraryPublication>(env.server)
        session.reader.open(grid, pubs)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "fixture")
        val mark = env.server.log.size
        val published = pubs.all.size
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        assertIs<ReaderConnectionOutcome.Read>(outcome)
        assertEquals(listOf("getScanStatus", "getMusicFolders"), env.server.endpoints().drop(mark))
        assertEquals(emptyList<String>(), pubs.all.drop(published).map { it.value.freshness.label() }, "a fresh window was republished")
    }

    /**
     * Back online after less than the re-read interval, under the same epoch: a fresh window says
     * `live` once, when the reconnect has run every step, and nothing else — never `revalidating`
     * when no list is read.
     */
    @Test
    fun aFreshWindowAtTheTransitionNeverSaysRevalidating() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibraryPublication>(env.server)
        session.reader.open(grid, pubs)
        advanceUntilIdle()
        session.setOnline(false)
        advanceUntilIdle()
        val mark = env.server.log.size
        val from = pubs.all.size
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(listOf("getScanStatus", "getMusicFolders"), env.server.endpoints().drop(mark), "fixture: no list is read")
        assertEquals(listOf("Live"), pubs.all.drop(from).map { it.value.freshness.label() })
    }

    /**
     * A fresh grid while the reconnect is still running (a whole list's read is held). A star tapped
     * on it then shows at once, in a frame that goes on saying `offline` — it claims no read for the
     * grid, and does not say `live` before the reconnect has run every step — and the grid says
     * `live` once, at the end. The frame used to say `revalidating`, with no read coming for it.
     */
    @Test
    fun aFreshWindowTappedWhileTheReconnectRunsShowsTheTapAndClaimsNoRead() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibraryPublication>(env.server)
        session.reader.open(grid, pubs)
        advanceUntilIdle()
        session.setOnline(false)
        session.reader.open(LibraryQuery.Artists()) {}
        advanceUntilIdle()
        env.server.base.holdMatching = { it.endpoint == "getArtists" }
        val from = pubs.all.size
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: the whole list's read holds the reconnect")
        assertTrue(session.reader.online, "fixture: past the transition")
        session.favourites.setFavourite(LibraryEntityRef(LibraryEntityKind.Album, albumId(4)), true)
        assertEquals(true, pubs.last.album(albumId(4)).starred, "the tap did not show at once")
        val duringTheReconnect = pubs.all.drop(from).map { it.value.freshness.label() }
        assertEquals(listOf("cached(Offline)"), duringTheReconnect.distinct(), "while the reconnect runs: $duringTheReconnect")
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(true, pubs.last.album(albumId(4)).starred)
        val labels = pubs.all.drop(from).map { it.value.freshness.label() }
        assertEquals(listOf("Live"), labels.drop(duringTheReconnect.size), "at the end: $labels")
    }

    /**
     * A whole (unpaged) list due a re-read at the transition says `revalidating`, never `live`,
     * until that read lands.
     */
    @Test
    fun aWholeListAtTheTransitionSaysRevalidatingUntilItsReadLands() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibraryPublication>(env.server)
        session.reader.open(LibraryQuery.Artists(), pubs)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "fixture: the list is fresh")
        session.setOnline(false)
        advanceUntilIdle()
        env.clock.now += LibraryReaderConfig().revalidateWithinMillis + 1
        val mark = env.server.log.size
        val from = pubs.all.size
        session.setOnline(true)
        advanceUntilIdle()
        val read = env.server.log.withIndex().drop(mark).single { it.value.endpoint == "getArtists" }.index
        val beforeTheRead = pubs.all.drop(from).filter { it.requestsIssued <= read }.map { it.value.freshness.label() }
        assertTrue(beforeTheRead.isNotEmpty(), "fixture: the transition republished the list")
        assertTrue(beforeTheRead.all { it == "cached(Revalidating)" }, "the list said something else while its read was coming: $beforeTheRead")
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
    }

    // ---- The visible screen includes open searches -------------------------------------------------------

    /**
     * An epoch change seen by the foreground cadence re-reads open searches as well as windows
     * (§16.15: a search is part of the visible screen) — quietly, with no label flip.
     */
    @Test
    fun anEpochChangeSeenByTheCadenceReReadsAnOpenSearch() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(LibrarySearchConfig(debounceMillis = 0), listener = pubs).updateQuery("Album 002")
        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope, "fixture")
        val mark = env.server.log.size
        val from = pubs.all.size
        env.server.base.lastScan = "2026-09-24T12:00:00Z"
        session.reader.refreshEpoch()
        advanceUntilIdle()
        assertEquals(1, env.server.endpoints().drop(mark).count { it == "search3" }, "the open search was not re-read")
        assertTrue(pubs.all.drop(from).all { it.value.scope == SearchScope.ServerAndDevice }, "the label flipped during the re-read")
    }

    /**
     * A search still waiting for its server answer is left to it by a reconnect: no re-run, no
     * publication, and its request is not cancelled.
     */
    @Test
    fun aSearchWaitingForTheServerIsLeftToItByAReconnect() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        // No deadline (delay(Long.MAX_VALUE) is never scheduled), so advanceUntilIdle leaves the
        // search waiting at the reconnect; the deadline's own reconnect case is the next test.
        val config = LibrarySearchConfig(debounceMillis = 0, serverAnswerDeadlineMillis = Long.MAX_VALUE)
        val search = session.openSearch(config, listener = pubs)
        env.server.holdBeforeApply += "search3"
        search.updateQuery("Album 002")
        advanceUntilIdle()
        assertEquals(1, env.server.heldCount, "fixture: the server answer is pending")
        assertEquals(SearchScope.DeviceWhileServerPending, pubs.last.scope, "fixture")
        val published = pubs.all.size
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(published, pubs.all.size, "a search waiting for the server was re-run")
        assertEquals(0, env.server.cancelledWhileHeld, "the pending request was cancelled")
        env.server.holdBeforeApply.clear()
        env.server.release()
        advanceUntilIdle()
        assertEquals(1, env.server.count("search3"))
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
    }

    /**
     * Try again after the wait ran out: a search the deadline marked as timed out is re-run by a
     * reconnect, and the new answer replaces the failure. The stalled request is given up for the
     * new one, so its late answer never publishes over it.
     */
    @Test
    fun aSearchThatRanOutOfTimeIsRunAgainByAReconnect() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val config = LibrarySearchConfig(debounceMillis = 0)
        val search = session.openSearch(config, listener = pubs)
        env.server.holdBeforeApply += "search3"
        search.updateQuery("Album 002")
        advanceTimeBy(config.serverAnswerDeadlineMillis + 1)
        runCurrent()
        val failed = assertIs<SearchScope.DeviceServerFailed>(pubs.last.scope, "fixture: the wait ran out")
        assertEquals(DomainError.Transport.Timeout, failed.error, "fixture")
        val sent = env.server.count("search3")
        env.server.holdBeforeApply.clear()
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(sent + 1, env.server.count("search3"), "the timed-out search was not run again")
        assertEquals(1, env.server.cancelledWhileHeld, "the stalled request was not given up for the retry")
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
        assertTrue(pubs.last.rows.isNotEmpty())
        val settled = pubs.all.size
        env.server.release()
        advanceUntilIdle()
        assertEquals(settled, pubs.all.size, "the stalled request's late answer published over the retry")
    }

    /**
     * A quiet re-read keeps the rows shown in their places. Here the rows shown are the device's
     * first and the server's after them; by the re-read the device knows them all, and ranking
     * them afresh would reorder the screen under the person's finger.
     */
    @Test
    fun aQuietReReadKeepsTheRowsInPlace() = sessionTest { env ->
        val session = env.session()
        session.reader.connect()
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(LibrarySearchConfig(debounceMillis = 0), listener = pubs)
        env.server.searchExcludes += (10..14).map(::albumId)
        search.updateQuery("Album 001") // the device learns albums 15..19 only
        advanceUntilIdle()
        env.server.searchExcludes.clear()
        search.refresh() // the device's 15..19 first, then the server's 10..14
        advanceUntilIdle()
        val shown = pubs.last.rows.map { it.item.id.rawId }
        assertEquals((15..19).map(::albumId).toSet(), shown.take(5).toSet(), "fixture: the device's rows lead: $shown")
        assertEquals((10..19).map(::albumId).toSet(), shown.toSet(), "fixture: $shown")
        env.clock.now += LibraryReaderConfig().revalidateWithinMillis + 1
        val reads = env.server.count("search3")
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(reads + 1, env.server.count("search3"), "fixture: the older answer was re-read")
        assertEquals(shown, pubs.last.rows.map { it.item.id.rawId }, "a quiet re-read moved the rows shown")
    }

    // ---- The platform's reachability is the platform's -------------------------------------------------------

    /**
     * A reconnect that fails while the platform last reported the server unreachable leaves that
     * report standing: a tap afterwards is kept, not sent.
     */
    @Test
    fun aFailedReconnectNeverOverridesAnUnreachableReport() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        env.server.failWithError["getScanStatus"] = DomainError.Transport.Unreachable
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        env.server.failWithError.clear()
        assertEquals(ReaderConnectionOutcome.Failed(DomainError.Transport.Unreachable), outcome, "fixture")
        assertFalse(session.reader.reachable, "a failed reconnect overwrote the platform's report")
        val stars = env.server.count("star")
        session.favourites.setFavourite(album3, true)
        advanceUntilIdle()
        assertEquals(stars, env.server.count("star"), "a tap was sent while the platform said unreachable")
        assertEquals(1L, session.favourites.pendingCount())
    }

    /**
     * A reconnect alone that succeeds brings the reader back whatever the platform last reported:
     * the reader is connected, so a tap is sent — the platform's report is not rewritten to get there.
     */
    @Test
    fun aReconnectAloneThatSucceedsLetsATapBeSent() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        val outcome = session.reader.reconnect()
        advanceUntilIdle()
        assertIs<ReaderConnectionOutcome.Read>(outcome, "fixture")
        assertFalse(session.reader.reachable, "the reconnect overwrote the platform's report")
        val stars = env.server.count("star")
        session.favourites.setFavourite(album3, true)
        advanceUntilIdle()
        assertEquals(stars + 1, env.server.count("star"), "a connected reader kept a tap")
        assertEquals(0L, session.favourites.pendingCount())
    }

    /** While the reader is offline, connect issues no request; the epoch is read at the reconnect. */
    @Test
    fun connectWhileOfflineIssuesNoRequest() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        val mark = env.server.log.size
        val epoch = session.reader.connect()
        val outcome = session.reader.connectReporting()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), env.server.endpoints().drop(mark), "connect read the server while offline")
        assertNull(epoch)
        assertEquals(ReaderConnectionOutcome.Failed(DomainError.Transport.Unreachable), outcome)
        assertFalse(session.reader.online)

        session.setOnline(true)
        advanceUntilIdle()
        assertTrue(session.reader.online)
        assertEquals(listOf("getScanStatus", "getMusicFolders"), env.server.endpoints().drop(mark).take(2))
    }

    @Test
    fun coveredCarListKeepsItsRowsAndReadsOnlyWhenVisibleAndStale() = sessionTest { env ->
        val session = primed(env)
        val rows = Recorder<LibraryPublication>(env.server)
        val page = session.reader.open(LibraryQuery.Playlists, forCar = true, rows)
        advanceUntilIdle()
        val shown = rows.last
        val mark = env.server.log.size
        page.setCovered(true)
        page.setCovered(false)
        advanceUntilIdle()
        page.setCovered(true)
        session.setOnline(false)
        env.clock.now += LibraryReaderConfig().revalidateWithinMillis + 1
        session.reader.setOnline(true, newPath = true, onlyCar = true)
        session.reader.reconnect(onlyCar = true)
        advanceUntilIdle()
        assertFalse("getPlaylists" in env.server.endpoints().drop(mark))
        assertEquals(shown.items, rows.last.items)
        page.setCovered(false)
        advanceUntilIdle()
        assertEquals(1, env.server.endpoints().drop(mark).count { it == "getPlaylists" })
        page.close()
    }

    /**
     * After a network change with the phone's screens not in front, pending writes still go out at
     * once and only car screens are re-read; phone pages are marked stale until the app returns to
     * the foreground, where the 60-second rule applies to unpaged lists and open details too.
     */
    @Test
    fun backgroundNetworkChangeReadsOnlyCarScreensAndAppliesFreshnessToUnpagedAndDetails() = sessionTest { env ->
        val session = primed(env)
        val phonePlaylists = Recorder<LibraryPublication>(env.server)
        val phoneDetail = Recorder<LibraryPublication>(env.server)
        val carRecent = Recorder<LibraryPublication>(env.server)
        var surfaceRevalidations = 0
        session.reader.addVisibleSurface { surfaceRevalidations += 1 }
        session.reader.open(LibraryQuery.Playlists, phonePlaylists)
        session.reader.open(LibraryQuery.Playlist("playlist-1"), phoneDetail)
        session.reader.open(LibraryQuery.AlbumList(AlbumListType.Recent), forCar = true, carRecent)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, phonePlaylists.last.freshness)
        assertEquals(LibraryFreshness.Live, phoneDetail.last.freshness)
        assertEquals(LibraryFreshness.Live, carRecent.last.freshness)

        // Go offline, queue a change, age past 60s, then recover on a new path in the background.
        session.setOnline(false)
        session.favourites.setFavourite(album3, true)
        advanceUntilIdle()
        env.clock.now += LibraryReaderConfig().revalidateWithinMillis + 1
        val mark = env.server.log.size
        surfaceRevalidations = 0
        session.reader.setOnline(true, newPath = true, onlyCar = true)
        assertIs<ReaderConnectionOutcome.Read>(session.reader.reconnect(onlyCar = true))
        advanceUntilIdle()

        val duringBackground = env.server.endpoints().drop(mark)
        assertTrue("star" in duringBackground, "pending writes go out at once: $duringBackground")
        assertTrue("getAlbumList2" in duringBackground, "the car screen is re-read: $duringBackground")
        assertFalse("getPlaylists" in duringBackground, "phone unpaged list waits for foreground: $duringBackground")
        assertFalse("getPlaylist" in duringBackground, "phone detail waits for foreground: $duringBackground")
        assertEquals(0, surfaceRevalidations, "phone surfaces wait for foreground")
        assertEquals(LibraryFreshness.Live, carRecent.last.freshness)
        assertEquals("cached(Stale)", phonePlaylists.last.freshness.label())
        assertEquals("cached(Stale)", phoneDetail.last.freshness.label())

        // Returning to the foreground reads the deferred phone pages and surfaces.
        val beforeForeground = env.server.log.size
        assertIs<ReaderConnectionOutcome.Read>(session.reader.reconnect(onlyCar = false))
        advanceUntilIdle()
        val atForeground = env.server.endpoints().drop(beforeForeground)
        assertTrue("getPlaylists" in atForeground, "phone unpaged list is read in foreground: $atForeground")
        assertTrue("getPlaylist" in atForeground, "phone detail is read in foreground: $atForeground")
        assertEquals(1, surfaceRevalidations, "phone surfaces are revalidated in foreground")
        assertEquals(LibraryFreshness.Live, phonePlaylists.last.freshness)
        assertEquals(LibraryFreshness.Live, phoneDetail.last.freshness)

        // Within 60 seconds under the same epoch, unpaged lists and open details are spared.
        val beforeFresh = env.server.log.size
        assertIs<ReaderConnectionOutcome.Read>(session.reader.reconnect(onlyCar = false))
        advanceUntilIdle()
        val atFresh = env.server.endpoints().drop(beforeFresh)
        assertEquals(listOf("getScanStatus", "getMusicFolders"), atFresh, "60s rule spares fresh unpaged lists and details")
    }

    @Test
    fun aWindowOpenedAfterACarReconnectIsLive() = sessionTest { env ->
        val session = primed(env)
        val existing = Recorder<LibraryPublication>(env.server)
        val window = session.reader.open(grid, existing)
        advanceUntilIdle()
        assertIs<ReaderConnectionOutcome.Read>(session.reader.reconnect(onlyCar = true))
        val opened = Recorder<LibraryPublication>(env.server)
        session.reader.open(LibraryQuery.Playlists, opened)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, opened.last.freshness)
        assertEquals("cached(Stale)", existing.last.freshness.label())
        window.refresh()
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, existing.last.freshness)
    }
    @Test
    fun aCarReconnectUpdatesLocalPlayability() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        advanceUntilIdle()
        var canStream = false
        session.reader.localCollectionsChanged = { canStream = session.reader.songsCanStream }
        assertIs<ReaderConnectionOutcome.Read>(session.reader.reconnect(onlyCar = true))
        assertTrue(canStream)
    }
}
