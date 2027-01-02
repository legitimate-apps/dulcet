package com.legitimateapps.dulcet.core

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * CONF-79 and §18.1's timing, driven through the production [LibrarySearchSession] over the
 * production [LibraryReader] and seen-cache. Request counts are asserted, never wall time.
 */
class LibrarySearchSessionTest {
    @Test
    fun songsFoundOnlyByLyricsKeepServerOrderAndBothRequestsCancelOnEdit() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(LibrarySearchConfig(searchLyrics = true), listener = pubs)
        val extensions = "getOpenSubsonicExtensions"
        env.server.answerInstead = { if (it == extensions) lyricsAnswer(it) else null }
        env.server.holdBeforeApply += listOf("search3", "searchDulcetLyrics")
        search.updateQuery("Three shadows count")
        advanceTimeBy(251)
        assertEquals(2, env.server.heldCount)
        search.updateQuery("Three shadows count the")
        runCurrent()
        assertEquals(2, env.server.cancelledWhileHeld)
        env.server.holdBeforeApply.clear()
        env.server.answerInstead = { if (it == "search3") null else lyricsAnswer(it) }
        advanceUntilIdle()
        assertEquals(1, env.server.count(extensions))
        assertEquals(listOf("song", "normal"), pubs.last.rows.ids())
        assertEquals(0, pubs.last.topResultIndex)
        assertTrue(pubs.last.rows.all { it.lyricOnly && it.source == SearchResultSource.Server })
        search.updateQuery("Clockmaker")
        assertEquals(null, pubs.last.rows.single().lyricLine, "lines never leak into local title matches")
    }

    private fun lyricsAnswer(endpoint: String, versions: String = "1"): LibraryEndpointResponse? {
        val field = when (endpoint) {
            "getOpenSubsonicExtensions" -> """"openSubsonicExtensions":[{"name":"dulcetLyricsSearch","versions":[$versions]}]"""
            "search3" -> """"searchResult3":{"song":[{"id":"normal","title":"Clockmaker"}]}"""
            "searchDulcetLyrics" -> """"dulcetLyricsSearch":{"song":[
                {"id":"song","title":"Sundial","artist":"The South Wall","albumId":"faces","duration":81,"line":"Three shadows count the minutes"},
                {"id":"normal","title":"Clockmaker","line":"Three shadows count the hours"}]}"""
            else -> return null
        }
        return LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok","version":"1.16.1",$field}}""", "https://music.example/rest/$endpoint")
    }

    @Test
    fun lyricsRequireVersionOneAndRememberAbsence() = sessionTest { env ->
        val session = primed(env)
        env.server.answerInstead = { lyricsAnswer(it, "2") }
        val search = session.openSearch(LibrarySearchConfig(searchLyrics = true)) {}
        repeat(2) {
            search.updateQuery("Three shadows count")
            advanceUntilIdle()
        }
        assertEquals(1, env.server.count("getOpenSubsonicExtensions"))
        assertEquals(0, env.server.count("searchDulcetLyrics"))
    }

    @Test
    fun lyricsShareDebounceRetryFailedDetectionAndLeaveOrdinarySongsInPlace() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(LibrarySearchConfig(searchLyrics = true), listener = pubs)
        val extensions = "getOpenSubsonicExtensions"
        val lyrics = "searchDulcetLyrics"
        env.server.answerInstead = { lyricsAnswer(it, "bad") }
        search.updateQuery("Three shadows")
        advanceUntilIdle()
        assertEquals(0, env.server.count(extensions))
        search.updateQuery("Three shadows count")
        advanceTimeBy(249)
        assertEquals(0, env.server.count(extensions))
        advanceUntilIdle()
        assertEquals(listOf("normal"), pubs.last.rows.ids())
        assertEquals(1, env.server.count(extensions))
        env.server.answerInstead = { if (it == lyrics) null else lyricsAnswer(it) }
        env.server.holdBeforeApply += lyrics
        search.updateQuery("  Three shadows count  ")
        advanceUntilIdle()
        assertEquals(listOf("normal"), pubs.last.rows.ids())
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
        assertEquals(mapOf("query" to "Three shadows count", "count" to "20", "offset" to "0"),
            env.server.log.single { it.endpoint == lyrics }.parameters)
        search.updateQuery("Three shadows count the")
        runCurrent()
        assertEquals(1, env.server.cancelledWhileHeld)
        env.server.holdBeforeApply.clear()
        env.server.answerInstead = { lyricsAnswer(it) }
        advanceUntilIdle()
        assertEquals(2, env.server.count(extensions))
        assertEquals(listOf("normal", "song"), pubs.last.rows.ids())
        assertEquals("Three shadows count the hours", pubs.last.rows.first().lyricLine)
        val song = pubs.last.rows.last()
        assertEquals("Three shadows count the minutes", song.lyricLine)
        assertEquals("faces", song.item.albumRawId)
        assertEquals(81L, song.item.duration?.inWholeSeconds)
        assertEquals("Sundial", env.cache().track("song")?.record?.title)
        env.server.answerInstead = { lyricsAnswer(if (it == lyrics) "search3" else it) }
        search.updateQuery("Four shadows count")
        advanceUntilIdle()
        assertEquals(listOf("normal"), pubs.last.rows.ids())
        assertEquals(null, pubs.last.rows.single().lyricLine)
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
    }

    private val grid = LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName)

    /** Opens the alphabetical grid once so the cache holds albums 0000..0099 and their epoch. */
    private suspend fun TestScope.primed(env: SessionEnv): LibraryReaderSession {
        val session = env.session(config = LibraryReaderConfig(lookAheadMaxPerViewport = 0, monotonic = testScheduler.timeSource))
        session.reader.connect()
        session.reader.open(grid) {}.also { advanceUntilIdle() }.close()
        assertEquals(100L, env.cache().counts().albums, "fixture: the grid's first page is what this device has seen")
        return session
    }

    private fun List<LibrarySearchRow>.ids() = map { it.item.id.rawId }

    // ---- CONF-79: the four scopes -----------------------------------------------------------------

    @Test
    fun conf79FewerThanTwoCharactersIsDeviceWhileServerPendingAndNeverAsksTheServer() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        val before = env.server.log.size
        search.updateQuery("A")
        assertEquals(1, pubs.all.size, "the device's rows publish before updateQuery returns")
        assertEquals(SearchScope.DeviceWhileServerPending, pubs.last.scope)
        assertEquals(100, pubs.last.rows.size, "local search runs from the first character")
        assertTrue(pubs.last.rows.all { it.source == SearchResultSource.Device })
        advanceUntilIdle()
        assertEquals(before, env.server.log.size, "one character never reaches search3")
        assertEquals(1, pubs.all.size)
    }

    @Test
    fun oneIdeographSearchesAsTypedAndOneLetterSearchesWhenSubmitted() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("雨")
        advanceUntilIdle()
        search.updateQuery("Q")
        advanceUntilIdle()
        assertIs<SearchScope.DeviceOffline>(pubs.last.scope)
        session.recordSearch("Q")
        advanceUntilIdle()
        assertEquals(listOf("雨", "Q"), env.server.log.filter { it.endpoint == "search3" }.map { it.parameters["query"] })
    }

    @Test
    fun everyPublicationNamesTheRowThatLeadsTheSearch() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Album 0042")
        val local = pubs.last
        val localTop = local.topResultIndex
        assertTrue(localTop != null, "the device's rows lead from the first publication")
        assertEquals(albumId(42), local.rows[localTop].item.id.rawId, "an exact title leads")
        advanceUntilIdle()
        val merged = pubs.last
        assertEquals(SearchScope.ServerAndDevice, merged.scope)
        assertEquals(albumId(42), merged.rows[merged.topResultIndex!!].item.id.rawId, "the server's answer keeps it")
        search.updateQuery("zzzz no such")
        assertEquals(null, pubs.last.topResultIndex, "no rows, nothing leads")
    }

    @Test
    fun outerWhitespaceKeepsTheTopResultAndInnerWhitespaceReachesTheServer() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        val query = " \tAlbum 0042 \n"
        search.updateQuery(query)
        fun assertTopResult() {
            assertEquals(query, pubs.last.query, "the publication still corresponds to the text field")
            val top = pubs.last.rows[requireNotNull(pubs.last.topResultIndex)].item.id.rawId
            assertEquals(albumId(42), top)
        }
        assertTopResult()
        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
        assertTopResult()

        search.updateQuery(" Album  0042 ")
        advanceUntilIdle()
        assertEquals(
            listOf("Album 0042", "Album  0042"),
            env.server.log.filter { it.endpoint == "search3" }.map { it.parameters["query"] },
        )
    }

    @Test
    fun theServersListenFigureDecidesTheTopResultBetweenSongsThatTieOnTheirTitle() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        // Control: the server states no figure, so the two tied songs keep the server's order and the first leads.
        search.updateQuery("album-0042-track")
        advanceUntilIdle()
        val before = pubs.last
        assertEquals(listOf("album-0042-track-0", "album-0042-track-1"), before.rows.filter { it.item.type == SearchResultType.Track }.ids())
        assertEquals("album-0042-track-0", before.rows[before.topResultIndex!!].item.id.rawId)
        // The server now says the second one is the song people play.
        env.server.songListens["album-0042-track-1"] = 2_400_000
        search.updateQuery("album-0042-trac")
        advanceUntilIdle()
        search.updateQuery("album-0042-track")
        advanceUntilIdle()
        val after = pubs.last
        assertEquals(2_400_000L, after.rows.single { it.item.id.rawId == "album-0042-track-1" }.listens)
        assertEquals(null, after.rows.single { it.item.id.rawId == "album-0042-track-0" }.listens, "no figure is null, not zero")
        assertEquals("album-0042-track-1", after.rows[after.topResultIndex!!].item.id.rawId)
    }

    @Test
    fun threePlaysOfTheCoverAndTwoOfTheOriginalKeepTheOriginalOnDeviceAndServer() = sessionTest { env ->
        val session = primed(env)
        val query = "Gold Soundz"
        val original = """{"id":"a-original","title":"$query","albumId":"studio-album","album":"Studio Album","artist":"Original Artist","playCount":2}"""
        val cover = """{"id":"z-cover","title":"$query","albumId":"session-album","album":"Gold Soundz (triple j Like a Version)","artist":"Cover Artist","playCount":3}"""
        fun answer(vararg songs: String) = LibraryEndpointResponse(
            200,
            """{"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{"song":[${songs.joinToString(",")}]}}}""",
            "https://music.example/rest/search3",
        )
        val cache = env.cache()
        val device = parseReaderSearch3(answer(cover, original).body)
        cache.writeEntities(
            CacheWriteStamp(cache.issue(), cache.now(), null), CacheEntitySource.Search,
            device.copy(albums = listOf(CacheAlbumRecord("studio-album", "Studio Album", artworkKey = "studio-art"))),
        )
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        val coverWithListens = cover.dropLast(1) + ""","dulcetListens":114}"""
        for (server in listOf(answer(coverWithListens, original), answer(original, cover))) {
            env.server.answerInstead = { endpoint -> server.takeIf { endpoint == "search3" } }
            val first = pubs.all.size
            search.updateQuery(query)
            advanceUntilIdle()

            val publications = pubs.all.drop(first).map { it.value }
            assertEquals(listOf(SearchScope.DeviceWhileServerPending, SearchScope.ServerAndDevice), publications.map { it.scope })
            assertEquals(listOf("a-original", "z-cover"), publications.first().rows.ids())
            assertEquals(listOf(2L, 3L), publications.first().rows.map { it.playCount })
            assertEquals(listOf("a-original", "a-original"), publications.map { it.rows[it.topResultIndex!!].item.id.rawId })
            assertEquals(listOf("studio-art", "studio-art"), publications.map { it.rows[it.topResultIndex!!].item.artworkKey },
                "the track can use its known album cover across both publications")
        }
    }

    @Test
    fun conf79ServerAndDeviceMarksEachRowsSourceAndKeepsLocalOnlyRows() = sessionTest { env ->
        val session = primed(env)
        env.server.searchExcludes += albumId(5) // the server's matcher does not return it
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Album 000")
        assertEquals(SearchScope.DeviceWhileServerPending, pubs.last.scope, "pending until the server answers")
        assertEquals(0, env.server.count("search3"), "nothing is sent before the debounce")
        advanceUntilIdle()
        assertEquals(1, env.server.count("search3"))
        val merged = pubs.last
        assertEquals(SearchScope.ServerAndDevice, merged.scope)
        val bySource = merged.rows.associate { it.item.id.rawId to it.source }
        assertEquals(SearchResultSource.Device, bySource[albumId(5)], "a local-only row stays, marked as from this device")
        assertEquals(SearchResultSource.Server, bySource[albumId(4)])
        assertEquals((0..9).map(::albumId).toSet(), merged.rows.ids().toSet(), "no row dropped, none duplicated")
        assertEquals(merged.rows.size, merged.rows.ids().toSet().size)
    }

    @Test
    fun conf79OfflineStatesWhatThisDeviceHasSeen() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        val before = env.server.log.size
        search.updateQuery("Album 001")
        advanceUntilIdle()
        val offline = assertIs<SearchScope.DeviceOffline>(pubs.last.scope)
        assertEquals(SeenCacheCounts(artists = 0, albums = 100, tracks = 0), offline.seen)
        assertEquals((10..19).map(::albumId), pubs.last.rows.ids())
        assertEquals(before, env.server.log.size, "offline search issues no request")
    }

    @Test
    fun conf79AServerFailureKeepsTheDeviceRowsAndNamesTheKindWithCounts() = sessionTest { env ->
        val session = primed(env)
        env.server.failWithCode["search3"] = 10
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(listener = pubs).updateQuery("Album 002")
        advanceUntilIdle()
        val failed = assertIs<SearchScope.DeviceServerFailed>(pubs.last.scope)
        assertEquals(DomainError.Server.Known(10), failed.error)
        assertEquals(100L, failed.seen.albums)
        assertEquals((20..29).map(::albumId), pubs.last.rows.ids(), "an error never replaces the device's rows")
        assertTrue(pubs.last.rows.all { it.source == SearchResultSource.Device })
    }

    @Test
    fun conf79AnUnreachableServerIsTheOfflineScope() = sessionTest { env ->
        val session = primed(env)
        env.server.failWithError["search3"] = DomainError.Transport.Unreachable
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(listener = pubs).updateQuery("Album 002")
        advanceUntilIdle()
        assertIs<SearchScope.DeviceOffline>(pubs.last.scope)
    }

    @Test
    fun anUnreachableServerKeepsOneLabelAcrossKeystrokes() = sessionTest { env ->
        val session = primed(env)
        env.server.failWithError["search3"] = DomainError.Transport.Unreachable
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Album 002")
        advanceUntilIdle()
        assertIs<SearchScope.DeviceOffline>(pubs.last.scope)
        val mark = pubs.all.size
        search.updateQuery("Album 0021")
        advanceUntilIdle()
        assertTrue(pubs.all.drop(mark).all { it.value.scope is SearchScope.DeviceOffline },
            "the label must not flip to 'on this device' and back on every keystroke")
        assertEquals(2, env.server.count("search3"), "the server is still asked")
        env.server.failWithError.clear()
        search.updateQuery("Album 002")
        assertIs<SearchScope.DeviceOffline>(pubs.last.scope, "until an answer arrives")
        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
        search.updateQuery("Album 0021")
        assertEquals(SearchScope.DeviceWhileServerPending, pubs.last.scope, "a success clears it")
    }

    @Test
    fun goingOfflineWithASearchOpenRepublishesItsScopeWithoutAKeystroke() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(listener = pubs).updateQuery("Album 002")
        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
        session.setOnline(false)
        assertIs<SearchScope.DeviceOffline>(pubs.last.scope)
        assertEquals((20..29).map(::albumId), pubs.last.rows.ids())
    }

    /**
     * Reconnect through the reader alone — the way a shell reports "reachability returned" — re-runs
     * an offline search with the server's scope, as part of revalidating the visible screen: after
     * the outbox flush and the epoch read (§16.14's order), never before them. A reachability report
     * that arrives after the reconnect changes nothing and asks the server nothing more.
     */
    @Test
    fun reconnectAloneRerunsAnOfflineSearchAfterTheFlushAndTheEpochRead() = sessionTest { env ->
        val session = primed(env)
        session.setOnline(false)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(listener = pubs).updateQuery("Album 002")
        advanceUntilIdle()
        assertIs<SearchScope.DeviceOffline>(pubs.last.scope, "fixture: the search opened offline")
        session.favourites.setFavourite(LibraryEntityRef(LibraryEntityKind.Album, albumId(3)), true)
        env.server.holdBeforeApply += "star"
        val mark = env.server.log.size

        // The flush is held well past the search debounce: a search re-run too early is sent here.
        val reconnect = env.scope.launch { session.reader.reconnect() }
        advanceTimeBy(LibrarySearchConfig().debounceMillis * 4)
        runCurrent()
        assertEquals(1, env.server.heldCount, "fixture: the flush's star is in flight")
        assertEquals(0, env.server.endpoints().drop(mark).count { it == "search3" }, "a search was sent during the outbox flush")
        env.server.holdBeforeApply.clear()
        env.server.release()
        advanceUntilIdle()
        assertTrue(reconnect.isCompleted, "fixture: reconnect finished")

        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope, "the search still says offline after reconnect")
        assertEquals((20..29).map(::albumId), pubs.last.rows.ids())
        val sent = env.server.endpoints().drop(mark)
        assertEquals(1, sent.count { it == "search3" })
        assertTrue(sent.indexOf("star") in 0 until sent.indexOf("getScanStatus"), "the flush comes first: $sent")
        assertTrue(sent.lastIndexOf("getScanStatus") < sent.indexOf("search3"), "the search re-runs after the epoch read: $sent")

        val published = pubs.all.size
        session.setOnline(true)
        advanceUntilIdle()
        assertEquals(1, env.server.endpoints().drop(mark).count { it == "search3" }, "a late reachability report re-ran the search")
        assertEquals(published, pubs.all.size)
    }

    /** Reachability reported to the reader directly reaches the session's searches, both ways. */
    @Test
    fun reachabilityReportedToTheReaderReachesOpenSearches() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(listener = pubs).updateQuery("Album 002")
        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)

        session.reader.setOnline(false)
        assertIs<SearchScope.DeviceOffline>(pubs.last.scope, "going offline through the reader left the server's scope")
        val searches = env.server.count("search3")
        session.reader.setOnline(true)
        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope, "coming back through the reader left the offline scope")
        assertEquals(searches + 1, env.server.count("search3"))
    }

    // ---- §18.1 timing and merge ----------------------------------------------------------------

    @Test
    fun theDebounceSendsOneRequestForABurstAndOneAnswerIsPublishedPerQuery() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        for (text in listOf("Al", "Alb", "Albu", "Album")) {
            search.updateQuery(text)
            advanceTimeBy(200)
            runCurrent()
        }
        advanceUntilIdle()
        assertEquals(listOf("Album"), env.server.log.filter { it.endpoint == "search3" }.map { it.parameters["query"] })
        search.updateQuery("Album 0")
        advanceTimeBy(300)
        runCurrent()
        search.updateQuery("Album 00")
        advanceUntilIdle()
        assertEquals(3, env.server.count("search3"), "a pause of more than the debounce sends each query")
    }

    @Test
    fun anAnswerToAnOlderQueryIsNeverPublished() = sessionTest { env ->
        val session = primed(env)
        env.server.holdAfterAnswer += "search3"
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Album 001")
        advanceUntilIdle()
        assertEquals(1, env.server.heldCount, "fixture: the first answer is in flight")
        search.updateQuery("Album 002")
        runCurrent() // the cancelled request observes its cancellation when it next runs
        assertEquals(1, env.server.cancelledWhileHeld, "a keystroke cancels the in-flight server request")
        env.server.holdAfterAnswer.clear()
        env.server.release()
        advanceUntilIdle()
        assertTrue(pubs.all.none { it.value.query == "Album 001" && it.value.scope == SearchScope.ServerAndDevice })
        assertEquals("Album 002", pubs.last.query)
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
    }

    @Test
    fun theLiveAnswerReplacesCachedRowsInPlaceWithNoFrameBetween() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(listener = pubs).updateQuery("Album 00")
        advanceUntilIdle()
        assertEquals(2, pubs.all.size, "exactly the device's rows, then the merged rows — nothing between")
        val device = pubs.all[0].value.rows
        val merged = pubs.all[1].value.rows
        assertEquals(100, device.size)
        assertEquals(device.ids(), merged.ids().take(device.size), "no row moves when the server answers")
        assertEquals(device.map { it.item }, merged.take(device.size).map { it.item },
            "a row the server confirms with the same data is drawn identically")
        assertEquals(30, merged.count { it.source == SearchResultSource.Server })
    }

    @Test
    fun serverRowsAreWrittenThroughSoTheNextKeystrokeFindsThemLocally() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Album 015")
        advanceUntilIdle()
        assertEquals((150..159).map(::albumId), pubs.last.rows.ids(), "server-only rows append")
        assertEquals(110L, env.cache().counts().albums, "search results are cached as entities")
        search.updateQuery("Album 0155")
        assertEquals(listOf(albumId(155)), pubs.last.rows.ids(), "found on this device before any request")
        assertEquals(SearchScope.DeviceWhileServerPending, pubs.last.scope)
    }

    @Test
    fun ordersAreTotalSoKeystrokesAndArrivalOrderCannotReshuffleRows() = sessionTest { env ->
        val rows = (0 until 6).map { i ->
            SearchResultItem(ProviderItemId("p", "id-$i"), SearchResultType.Album, "Same Title", emptyList(),
                null, null, null, null, null, null, null, null)
        }
        val forward = rankResultsStably("same", rows)
        assertEquals(forward, rankResultsStably("same", rows.reversed()), "input order must not decide a tie")
        assertEquals(forward, rankResultsStably("same", rows.shuffled(kotlin.random.Random(7))))

        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        val orders = listOf("Al", "Alb", "Albu", "Album").map { search.updateQuery(it); pubs.last.rows.ids() }
        orders.zipWithNext().forEach { (a, b) ->
            val common = a.filter { it in b }
            assertEquals(common, b.filter { it in a }, "rows kept across a keystroke keep their relative order")
        }
    }

    // ---- The bound on `deviceWhileServerPending` (§16.15, §28 2026-10-04) -------------------------

    private val config = LibrarySearchConfig()
    private val due = config.debounceMillis + config.serverAnswerDeadlineMillis

    @Test
    fun aServerAnswerThatMissesTheDeadlineSaysTimeoutAndStillLandsWhenItComes() = sessionTest { env ->
        val session = primed(env)
        env.server.holdBeforeApply += "search3"
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(listener = pubs).updateQuery("Album 003")
        advanceTimeBy(due - 1)
        runCurrent()
        assertEquals(1, env.server.heldCount, "fixture: the search3 is out and unanswered")
        assertEquals(SearchScope.DeviceWhileServerPending, pubs.last.scope, "pending until the deadline")
        advanceTimeBy(2)
        runCurrent()
        val failed = assertIs<SearchScope.DeviceServerFailed>(pubs.last.scope, "the deadline passed with no answer")
        assertEquals(DomainError.Transport.Timeout, failed.error)
        assertEquals(100L, failed.seen.albums)
        assertEquals((30..39).map(::albumId), pubs.last.rows.ids(), "the device's rows stay under the timeout")
        assertEquals(1, env.server.heldCount, "the request is not abandoned at the deadline")
        env.server.holdBeforeApply.clear()
        env.server.release()
        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope, "the late answer replaces the timeout")
        assertEquals("Album 003", pubs.last.query)
        assertEquals(1, env.server.count("search3"), "no second request: the first one's answer was kept")
    }

    @Test
    fun aReconnectReplacesAnUnansweredSearchSentOnTheRetiredPathWithoutShowingAnIntermediateScope() = sessionTest { env ->
        val session = primed(env)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        env.server.holdBeforeApply += "search3"
        search.updateQuery("Album 003")
        advanceTimeBy(config.debounceMillis + 1)
        runCurrent()
        assertEquals(1, env.server.heldCount)
        assertEquals(SearchScope.DeviceWhileServerPending, pubs.last.scope)

        env.server.holdBeforeApply.clear()
        val mark = pubs.all.size
        session.reader.setOnline(true, newPath = true)
        session.reader.reconnect()
        runCurrent()
        assertEquals(1, env.server.cancelledWhileHeld)
        assertEquals(2, env.server.count("search3"))
        assertEquals(listOf(SearchScope.ServerAndDevice), pubs.all.drop(mark).map { it.value.scope })
        assertEquals("Album 003", pubs.last.query)
        val settled = pubs.all.size
        env.server.release()
        advanceUntilIdle()
        assertEquals(settled, pubs.all.size, "the retired read and its deadline have no publication")
    }

    @Test
    fun aQueryWaitingForASlotBehindAStalledReadStillEndsItsWait() = sessionTest { env ->
        val session = env.session(config = LibraryReaderConfig(lookAheadMaxPerViewport = 0, serverConcurrency = 1, lookAheadInFlight = 1))
        session.reader.connect()
        session.reader.open(grid) {}.also { advanceUntilIdle() }.close()
        env.server.base.holdMatching = { it.endpoint == "getAlbum" }
        session.reader.open(LibraryQuery.Album(albumId(3))) {}
        advanceUntilIdle()
        assertEquals(1, env.server.base.heldCount, "fixture: a stalled read holds the only slot")
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(listener = pubs).updateQuery("Album 004")
        advanceUntilIdle()
        assertEquals(0, env.server.count("search3"), "fixture: the search3 is still waiting for the slot")
        val failed = assertIs<SearchScope.DeviceServerFailed>(pubs.last.scope, "a search queued behind a stall must not stay pending")
        assertEquals(DomainError.Transport.Timeout, failed.error)
        assertEquals((40..49).map(::albumId), pubs.last.rows.ids())
        env.server.base.holdMatching = null
        env.server.base.release()
        advanceUntilIdle()
        assertEquals(1, env.server.count("search3"), "the queued search3 went out once the slot freed")
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
    }

    @Test
    fun aKeystrokeRestartsTheDeadlineSoAnOlderQuerysWaitNeverFailsANewerOne() = sessionTest { env ->
        val session = primed(env)
        env.server.holdBeforeApply += "search3"
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Album 001")
        advanceTimeBy(due - 100)
        runCurrent()
        search.updateQuery("Album 002")
        advanceTimeBy(200)
        runCurrent()
        assertEquals("Album 002", pubs.last.query)
        assertEquals(SearchScope.DeviceWhileServerPending, pubs.last.scope, "the older query's deadline must not fire for this one")
        assertTrue(pubs.all.none { it.value.scope is SearchScope.DeviceServerFailed })
        advanceTimeBy(due)
        runCurrent()
        assertIs<SearchScope.DeviceServerFailed>(pubs.last.scope, "the newer query has its own deadline")
        env.server.holdBeforeApply.clear()
        env.server.release()
        advanceUntilIdle()
    }

    @Test
    fun aGoneRowIsNeverShown() = sessionTest { env ->
        val session = primed(env)
        env.cache().markAlbumNotFound(env.cache().issue(), albumId(3))
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        session.openSearch(listener = pubs).updateQuery("Album 000")
        assertEquals((0..9).map(::albumId) - albumId(3), pubs.last.rows.ids())
    }

    // ---- One row per song: the server's answer decides which device rows stay (§16.15) -------------

    private fun song(rawId: String, title: String, artist: String, album: String, seconds: Int) =
        CacheTrackRecord(
            rawId = rawId,
            albumRawId = album.lowercase().replace(' ', '-'),
            title = title,
            albumTitle = album,
            credits = listOf(CacheCredit(CreditRole.Artist, artist, "artist-kali")),
            discNumber = 1,
            trackNumber = 1,
            durationMilliseconds = seconds * 1_000L,
        )

    /** Records a track in the seen-cache the way a browse or a search answer leaves it. */
    private fun SessionEnv.seed(vararg tracks: CacheTrackRecord) {
        val cache = cache()
        cache.writeEntities(
            CacheWriteStamp(cache.issue(), clock.now, null),
            CacheEntitySource.Search,
            CacheEntities(tracks = tracks.toList()),
        )
    }

    private fun search3Body(vararg songs: String) = LibraryEndpointResponse(
        200,
        """{"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{"song":[${songs.joinToString(",")}]}}}""",
        "https://music.example/rest/search3",
    )

    private fun serverSong(rawId: String, title: String, artist: String, album: String, seconds: Int) =
        """{"id":"$rawId","title":"$title","album":"$album","albumId":"${album.lowercase().replace(' ', '-')}","artist":"$artist","artistId":"artist-kali","duration":$seconds,"track":1,"discNumber":1,"suffix":"flac"}"""

    /** [primed], over a reader whose downloads are known: an offline-playable song must stay findable. */
    private suspend fun TestScope.primedWithDownloads(
        env: SessionEnv,
        downloads: DownloadedTrackSource,
    ): LibraryReaderSession {
        val session = LibraryReaderSession(
            database = env.database.database,
            cache = env.cache(),
            transport = env.server,
            scope = env.scope,
            config = LibraryReaderConfig(lookAheadMaxPerViewport = 0, monotonic = testScheduler.timeSource),
            downloads = downloads,
            formPost = false,
            foreground = false,
        )
        session.reader.connect()
        session.reader.open(grid) {}.also { advanceUntilIdle() }.close()
        assertEquals(100L, env.cache().counts().albums, "fixture: the grid's first page is what this device has seen")
        return session
    }

    private fun LibrarySearchPublication.trackIds() =
        rows.filter { it.item.type == SearchResultType.Track }.ids()

    @Test
    fun onceTheServerAnswersASongShowsOnceThoughTwoStaleDeviceRowsMatch() = sessionTest { env ->
        val session = primed(env)
        // The server re-scanned the album and minted new ids; the seen-cache still has both old ids.
        env.seed(
            song("old-1", "Call Me", "Kali Uchis", "Por vida", 192),
            song("old-2", "Call Me", "Kali Uchis", "Por vida", 192),
        )
        env.server.answerInstead = { endpoint ->
            if (endpoint == "search3") {
                search3Body(
                    serverSong("new-1", "Call Me", "Kali Uchis", "Por vida", 192),
                    serverSong("other-1", "Call Me Back", "Other Artist", "Other Album", 180),
                )
            } else {
                null
            }
        }
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Call Me")
        val pending = pubs.last.trackIds()
        assertTrue(
            "old-1" in pending && "old-2" in pending,
            "fixture: both stale rows matched on this device before the answer: $pending",
        )

        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
        val tracks = pubs.last.trackIds()
        assertEquals(1, tracks.count { it == "new-1" }, "the live song is offered exactly once: $tracks")
        assertTrue("old-1" !in tracks, "a stale device row for the same recording is not offered: $tracks")
        assertTrue("old-2" !in tracks, "a second stale device row for the same recording is not offered: $tracks")
    }

    @Test
    fun aFullServerPageStillShadowsStaleCopiesAndKeepsSongsItLeftOut() = sessionTest { env ->
        val session = primed(env)
        env.seed(
            song("old-1", "Call Me", "Kali Uchis", "Por vida", 192),
            song("kept-1", "Call Me Maybe", "Carly Rae Jepsen", "Kiss", 200),
        )
        // A common query fills the server's page, so a song it left out may still be on the server.
        env.server.answerInstead = { endpoint ->
            if (endpoint == "search3") {
                search3Body(
                    serverSong("new-1", "Call Me", "Kali Uchis", "Por vida", 192),
                    *(2..30).map { serverSong("filler-$it", "Call Me $it", "Artist $it", "Album $it", 100 + it) }.toTypedArray(),
                )
            } else {
                null
            }
        }
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Call Me")
        val pending = pubs.last.trackIds()
        assertTrue("old-1" in pending && "kept-1" in pending, "fixture: both device rows matched before the answer: $pending")

        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
        val tracks = pubs.last.trackIds()
        assertEquals(30, tracks.count { it == "new-1" || it.startsWith("filler-") }, "fixture: the server's page is full: $tracks")
        assertTrue("old-1" !in tracks, "a stale copy of a song the server returned is not offered, even on a full page: $tracks")
        assertTrue("kept-1" in tracks, "a full page proves nothing about songs it left out, so that device row stays: $tracks")
    }

    @Test
    fun aDeviceOnlySongTheServerDidNotReturnStaysMarkedFromThisDevice() = sessionTest { env ->
        // §16.15: the server's matcher can miss what the device matched (CONF-43), so a device-only
        // row that is not a stale copy of a song the server returned stays, marked as from this device.
        val session = primed(env)
        env.seed(song("deleted-1", "Call Me Maybe", "Carly Rae Jepsen", "Kiss", 200))
        env.server.answerInstead = { endpoint ->
            if (endpoint == "search3") {
                search3Body(serverSong("new-1", "Call Me", "Kali Uchis", "Por vida", 192))
            } else {
                null
            }
        }
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Call Me")
        assertTrue("deleted-1" in pubs.last.trackIds(), "fixture: the device row matched before the answer")

        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
        val tracks = pubs.last.trackIds()
        val row = pubs.last.rows.firstOrNull { it.item.id.rawId == "deleted-1" }
        assertTrue(row != null, "a device-only song the server did not return stays: $tracks")
        assertEquals(SearchResultSource.Device, row.source, "and it is marked as from this device")
    }

    @Test
    fun anOnlineSearchFollowsDownloadsBeforeAndAfterTheServerAnswers() = sessionTest { env ->
        var downloads = setOf("old")
        var reads = 0
        val session = primedWithDownloads(env, DownloadedTrackSource { reads++; downloads })
        env.seed(song("old", "Call Me", "Artist", "Record", 192))
        env.server.answerInstead = {
            if (it == "search3") search3Body(serverSong("new", "Call Me", "Artist", "Record", 192)) else null
        }
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        fun oldCopy() = pubs.last.rows.single { it.item.id.rawId == "old" }.playability
        reads = 0
        search.updateQuery("Call")
        search.updateQuery("Call Me")
        assertEquals(1, reads)
        assertEquals(LibraryPlayability.Downloaded, oldCopy())
        downloads = emptySet()
        session.reader.downloadsChanged()
        assertEquals(LibraryPlayability.Streamable, oldCopy())
        advanceUntilIdle()
        assertEquals(listOf("new"), pubs.last.trackIds())
        downloads = setOf("old")
        session.reader.downloadsChanged()
        assertEquals(LibraryPlayability.Downloaded, oldCopy())
        downloads = emptySet()
        session.reader.downloadsChanged()
        advanceUntilIdle()
        assertEquals(listOf("new"), pubs.last.trackIds())
        assertEquals(1, env.server.count("search3"))
    }

    @Test
    fun aDownloadedDeviceOnlySongTheServerDidNotReturnIsStillOffered() = sessionTest { env ->
        val session = primedWithDownloads(env, DownloadedTrackSource { setOf("dl-1") })
        env.seed(song("dl-1", "ángel sin cielo", "Ed Maverick", "Aurora", 260))
        env.server.answerInstead = { endpoint ->
            if (endpoint == "search3") {
                search3Body(serverSong("unrelated-1", "Call Me", "Kali Uchis", "Por vida", 192))
            } else {
                null
            }
        }
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("ángel sin cielo")

        advanceUntilIdle()
        assertEquals(SearchScope.ServerAndDevice, pubs.last.scope)
        val row = pubs.last.rows.firstOrNull { it.item.id.rawId == "dl-1" }
        assertTrue(row != null, "a downloaded song the server's answer omitted is still offered: ${pubs.last.trackIds()}")
        assertEquals(SearchResultSource.Device, row.source, "and it is marked as from this device")
    }

    @Test
    fun twoCachedRowsForTheSameRecordingCollapseToTheNewestBeforeTheServerAnswers() = sessionTest { env ->
        val session = primed(env)
        env.seed(song("old-1", "Call Me", "Kali Uchis", "Por vida", 192))
        env.seed(song("old-2", "Call Me", "Kali Uchis", "Por vida", 192))
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Call Me")
        assertEquals(
            listOf("old-2"),
            pubs.last.trackIds().filter { it == "old-1" || it == "old-2" },
            "one recording is one row while the server is still pending, and the newest is kept",
        )
        advanceUntilIdle()
    }

    @Test
    fun offlineTwoCachedRowsForTheSameRecordingCollapseToOnePreferringTheDownloadedOne() = sessionTest { env ->
        val session = primedWithDownloads(env, DownloadedTrackSource { setOf("old-1") })
        // old-2 is newer, but old-1 is the copy that plays offline.
        env.seed(song("old-1", "Call Me", "Kali Uchis", "Por vida", 192))
        env.seed(song("old-2", "Call Me", "Kali Uchis", "Por vida", 192))
        session.setOnline(false)
        val pubs = Recorder<LibrarySearchPublication>(env.server)
        val search = session.openSearch(listener = pubs)
        search.updateQuery("Call Me")
        assertIs<SearchScope.DeviceOffline>(pubs.last.scope)
        assertEquals(
            listOf("old-1"),
            pubs.last.trackIds().filter { it == "old-1" || it == "old-2" },
            "one recording is one row offline, and the downloaded copy is the one offered",
        )
    }
}
