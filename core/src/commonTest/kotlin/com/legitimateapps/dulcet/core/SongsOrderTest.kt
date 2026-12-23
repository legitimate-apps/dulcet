package com.legitimateapps.dulcet.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Songs names only an order it is truly in, on servers that list by title and on those that do not (§16.9). */
@OptIn(ExperimentalCoroutinesApi::class)
class SongsOrderTest {
    private class Song(val id: String, val title: String, val artist: String = "Artist", val albumId: String = "al-1", val plays: Int = 0, val starred: Boolean = false,
        val seconds: Int = 180, val track: Int = 1)

    /** In the order a server without a title order would hold them: as they were added. */
    private val added = listOf(
        Song("s1", "Night Owl", "Broke", "al-new", plays = 2),
        Song("s2", "My Luck", "Zed", "al-old", plays = 9, starred = true),
        Song("s3", "Day Bird", "Cloud", "al-old"),
        Song("s4", "100 Years", "Ash", "al-new"),
        Song("s5", "École", "Meadow", "al-old", starred = true),
        Song("s6", "the word water", "Cloud", "al-new"),
        Song("s7", "Alone", "Meadow", "al-old", plays = 1),
    )
    private val byTitle = listOf("Alone", "Day Bird", "École", "My Luck", "Night Owl", "the word water", "100 Years")

    private fun ReaderEnv.serveSongs(songs: () -> List<Song>, total: Boolean = false, mostRows: Int = 500) {
        server.responseOverride = { request ->
            when (request.endpoint) {
                "search3" -> {
                    val offset = request.parameters.getValue("songOffset").toInt()
                    val count = minOf(request.parameters.getValue("songCount").toInt(), mostRows)
                    answer(""""searchResult3":{"song":[${songs().drop(offset).take(count).joinToString(",", transform = ::json)}]}""")
                        .copy(totalCount = songs().size.takeIf { total })
                }
                "getStarred2" -> answer(""""starred2":{"song":[${songs().filter { it.starred }.joinToString(",", transform = ::json)}]}""")
                "getAlbumList2" -> answer(
                    """"albumList2":{"album":[{"id":"al-old","name":"Old","songCount":4,"year":1971},{"id":"al-new","name":"New","songCount":3,"year":2020}]}""",
                ).copy(totalCount = 2)
                else -> null
            }
        }
    }

    private fun json(song: Song) = """{"id":"${song.id}","title":"${song.title}","album":"${song.albumId}","albumId":"${song.albumId}",""" +
        """"artist":"${song.artist}","artistId":"ar-${song.artist}","duration":${song.seconds},"track":${song.track},"suffix":"flac","playCount":${song.plays}${if (song.starred) ""","starred":"2026-01-01T00:00:00Z"""" else ""}}"""

    private fun answer(payload: String) =
        LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok",$payload}}""", "<redacted>")

    private suspend fun TestScope.open(env: ReaderEnv, reader: LibraryReader): Pair<LibraryWindowHandle, Publications> {
        if (!reader.online || reader.sessionEpoch == null) reader.connect()
        val pubs = Publications(env.server)
        val window = reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()
        return window to pubs
    }

    private fun Publications.titles() = last.items.map { (it as LibraryItem.Track).title }

    private fun ReaderEnv.pages() = server.log.filter { it.endpoint == "search3" }
        .map { it.parameters.getValue("songOffset") + "+" + it.parameters.getValue("songCount") }

    private val whole = LibraryReaderConfig(pageSize = 2, wholeSongsLimit = 20, wholeSongsPageSize = 3)

    @Test fun aServerWithoutATitleOrderIsReadWholeAndSortedHere() = readerTest { env ->
        env.serveSongs({ added })
        val reader = env.reader(config = whole)
        val (window, pubs) = open(env, reader)

        assertEquals(byTitle, pubs.titles())
        assertEquals(LibrarySongsOrder("title", choosable = true, whole = true), pubs.last.songsOrder)
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(LibraryCoverage.Complete, pubs.last.coverage)
        assertEquals(0, pubs.last.leadingOffset)
        // Nothing half read was ever shown, in any order.
        assertTrue(pubs.all.dropLast(1).all { it.publication.items.isEmpty() }, pubs.all.map { it.publication.items.size }.toString())
        // The first page and a look past the limit, two pages at a time, and one reading for all of it.
        assertEquals(listOf("0+3", "20+1", "3+3", "6+3", "7+3", "10+3"), env.pages())
        val songs = env.server.log.indexOfFirst { it.endpoint == "search3" }
        assertEquals(1, env.server.log.drop(songs).count { it.endpoint == "getScanStatus" })

        val sent = env.server.log.size
        window.jumpToLetter("M")
        assertEquals("s2", pubs.last.anchor?.itemRawId)
        window.jumpToLetter("#")
        assertEquals("s4", pubs.last.anchor?.itemRawId)
        window.loadMore()
        advanceUntilIdle()
        assertEquals(sent, env.server.log.size, "a list held whole needs no request to be searched or extended")
    }

    /** Too many songs to hold: what is typed on Songs is found by the server, page after page to the last. */
    @Test fun whatIsTypedIsFoundInEverySongOfALongList() = readerTest { env ->
        env.serveSongs({ added })
        val reader = env.reader(config = LibraryReaderConfig(pageSize = 2, wholeSongsLimit = 4, wholeSongsPageSize = 3))
        open(env, reader)
        val all = env.server.responseOverride
        env.server.responseOverride = { request ->
            if (request.endpoint == "search3" && request.parameters["query"] == "night owl") {
                val found = (1..5).map { Song("n$it", "Night Owl $it", albumId = "al-new") }
                val offset = request.parameters.getValue("songOffset").toInt()
                answer(""""searchResult3":{"song":[${found.drop(offset).take(request.parameters.getValue("songCount").toInt()).joinToString(",", transform = ::json)}]}""")
            } else all?.invoke(request)
        }
        val pubs = Publications(env.server)
        val window = reader.open(LibraryQuery.SongsFound("night owl"), pubs)
        advanceUntilIdle()
        repeat(2) {
            window.setViewport(pubs.ids().size - 1, pubs.ids().size - 1)
            window.loadMore()
            advanceUntilIdle()
        }
        assertEquals((1..5).map { "n$it" }, pubs.ids())
        assertEquals(LibraryCoverage.Complete, pubs.last.coverage)
        assertNull(pubs.last.songsOrder, "the server's order, which no heading changes")

        // Offline, a text never asked for is found among the songs seen here: every word, in any of the names.
        reader.setOnline(false)
        val here = Publications(env.server)
        reader.open(LibraryQuery.SongsFound("OWL broke"), here)
        advanceUntilIdle()
        assertEquals(listOf("s1"), here.ids())
    }

    @Test fun everyOtherOrderIsOfEverySong() = readerTest { env ->
        env.serveSongs({ added })
        val reader = env.reader(config = whole)
        val (_, pubs) = open(env, reader)
        suspend fun sort(sort: String): List<String> {
            reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", sort, "all") }
            advanceUntilIdle()
            assertEquals(LibrarySongsOrder(sort, choosable = true, whole = true), pubs.last.songsOrder)
            return pubs.ids()
        }
        assertEquals(listOf("s4", "s1", "s3", "s6", "s7", "s5", "s2"), sort("artist"))
        assertEquals(listOf("s2", "s1", "s7"), sort("mostPlayed").take(3))
        assertEquals(listOf("s7", "s1", "s2"), sort("leastPlayed").takeLast(3))
        assertEquals(listOf("s2", "s7", "s5", "s3"), sort("artistDescending").take(4))
        assertFalse(env.server.log.any { it.endpoint == "getAlbumList2" })
        // A song's date is its album's, which is read when it is asked for.
        assertEquals(setOf("s1", "s4", "s6"), sort("releaseDate").take(3).toSet())
        sort("title")
        sort("releaseDate")
        assertEquals(1, env.server.count("getAlbumList2"))
        assertNull(env.uncaught.firstOrNull())
    }

    @Test fun theHeadingsOfATableSortByTimeAndByAlbumWithEachAlbumsSongsInItsOrder() = readerTest { env ->
        env.serveSongs({ listOf(
            Song("n2", "Second", "Ash", "New", seconds = 200, track = 2),
            Song("o2", "After", "Zed", "Old", seconds = 90, track = 2),
            Song("n1", "Third", "Ash", "New", seconds = 300, track = 1),
            Song("o1", "First", "Zed", "Old", seconds = 100, track = 1),
        ) })
        val reader = env.reader(config = whole)
        val (_, pubs) = open(env, reader)
        suspend fun sort(sort: String): List<String> {
            reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", sort, "all") }
            advanceUntilIdle()
            assertEquals(LibrarySongsOrder(sort, choosable = true, whole = true), pubs.last.songsOrder)
            return pubs.ids()
        }
        assertEquals(listOf("o2", "o1", "n2", "n1"), sort("time"))
        assertEquals(listOf("n1", "n2", "o1", "o2"), sort("timeDescending"))
        assertEquals(listOf("n1", "n2", "o1", "o2"), sort("album"))
        assertEquals(listOf("o1", "o2", "n1", "n2"), sort("albumDescending"))
    }

    @Test fun tooManySongsStayInTheServersOrderAndSaySo() = readerTest { env ->
        env.serveSongs({ added })
        val reader = env.reader(config = whole.copy(wholeSongsLimit = 6))
        reader.cache.setLibraryCategory("songs", "artist", "all")
        val (window, pubs) = open(env, reader)

        assertEquals(listOf("s1", "s2"), pubs.ids())
        assertEquals(LibrarySongsOrder(LibrarySongsOrder.SERVER, choosable = false, whole = false), pubs.last.songsOrder)
        assertEquals(listOf("0+3", "6+1", "0+2"), env.pages(), "found too long by one row past the limit, not by reading it")
        val sent = env.server.log.size
        window.jumpToLetter("N")
        advanceUntilIdle()
        assertEquals(sent, env.server.log.size, "an unsorted list is not searched for a letter")
        assertNull(pubs.last.anchor)

        window.setViewport(1, 1)
        window.loadMore()
        advanceUntilIdle()
        assertEquals(listOf("s1", "s2", "s3", "s4"), pubs.ids())
        // Opened again under the same stamp, it is not measured again.
        window.close()
        env.clock.now += 120_000
        open(env, reader)
        assertFalse(env.pages().drop(4).any { it == "6+1" || it == "0+3" })
    }

    @Test fun favoritesAndDownloadsOfTooManySongsAreAllOfThem() = readerTest { env ->
        env.serveSongs({ added })
        val reader = env.reader(config = whole.copy(wholeSongsLimit = 6), downloads = DownloadedTrackSource { setOf("s1") })
        val (_, pubs) = open(env, reader)
        reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", "title", "favorites") }
        advanceUntilIdle()
        assertEquals(listOf("s5", "s2"), pubs.ids())
        assertEquals(LibrarySongsOrder("title", choosable = true, whole = true), pubs.last.songsOrder)
        reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", "title", "downloaded") }
        advanceUntilIdle()
        assertEquals(listOf("s1"), pubs.ids())
        assertEquals(1, env.server.count("getStarred2"))
    }

    @Test fun aServerThatListsByTitleIsPagedAndReadWholeOnlyForAnotherOrder() = readerTest { env ->
        val sorted = added.sortedBy { byTitle.indexOf(it.title) }
        env.serveSongs({ sorted }, total = true)
        val reader = env.reader(config = whole, dulcetServer = true)
        val (_, pubs) = open(env, reader)
        assertEquals(byTitle.take(2), pubs.titles())
        assertEquals(LibrarySongsOrder("title", choosable = true, whole = false), pubs.last.songsOrder)
        assertEquals(listOf("0+2"), env.pages())

        reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", "artist", "all") }
        assertEquals("title", pubs.last.songsOrder?.shown, "not named artist until every song is here")
        advanceUntilIdle()
        assertEquals(listOf("s4", "s1", "s3", "s6", "s7", "s5", "s2"), pubs.ids())
        assertEquals(LibrarySongsOrder("artist", choosable = true, whole = true), pubs.last.songsOrder)
    }

    @Test fun aSavedSortIsTheOneTheFirstOpenShows() = readerTest { env ->
        val sorted = added.sortedBy { byTitle.indexOf(it.title) }
        env.serveSongs({ sorted }, total = true)
        val reader = env.reader(config = whole, dulcetServer = true)
        reader.cache.setLibraryCategory("songs", "artist", "all")
        val (_, pubs) = open(env, reader)
        assertEquals(listOf("s4", "s1", "s3", "s6", "s7", "s5", "s2"), pubs.ids())
        assertEquals(LibrarySongsOrder("artist", choosable = true, whole = true), pubs.last.songsOrder)
        assertEquals(emptyList(), pubs.all.filter { it.publication.items.isNotEmpty() && it.publication.songsOrder?.shown != "artist" })
    }

    @Test fun aLongListOnAServerThatListsByTitleOffersOnlyTitle() = readerTest { env ->
        val sorted = added.sortedBy { byTitle.indexOf(it.title) }
        env.serveSongs({ sorted }, total = true)
        val reader = env.reader(config = whole.copy(wholeSongsLimit = 6), dulcetServer = true)
        reader.cache.setLibraryCategory("songs", "artist", "all")
        val (_, pubs) = open(env, reader)
        assertEquals(byTitle.take(2), pubs.titles())
        assertEquals(LibrarySongsOrder("title", choosable = false, whole = false), pubs.last.songsOrder)
    }

    @Test fun aServerThatAnswersShorterPagesIsStillReadToItsEnd() = readerTest { env ->
        env.serveSongs({ added }, mostRows = 2)
        val (_, pubs) = open(env, env.reader(config = whole))
        assertEquals(byTitle, pubs.titles())
        assertEquals(true, pubs.last.songsOrder?.whole)
    }

    @Test fun aScanThatEndsDuringTheReadIsReadAgain() = readerTest { env ->
        var songs = added
        env.serveSongs({ songs })
        val serve = assertNotNull(env.server.responseOverride)
        env.server.responseOverride = { request ->
            serve(request).also {
                if (request.endpoint == "search3" && request.parameters["songOffset"] == "6" && songs === added) {
                    songs = added.drop(1)
                    env.server.lastScan = "2026-12-22T10:00:00Z"
                }
            }
        }
        val (_, pubs) = open(env, env.reader(config = whole))
        assertEquals(byTitle - "Night Owl", pubs.titles())
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(LibraryCoverage.Complete, pubs.last.coverage)
    }

    @Test fun aReadThatFailsPartWayShowsWhatArrivedAsThisDevicesView() = readerTest { env ->
        env.serveSongs({ added })
        val serve = assertNotNull(env.server.responseOverride)
        var failing = true
        env.server.responseOverride = { request ->
            if (failing && request.endpoint == "search3" && request.parameters["songOffset"] == "3") {
                LibraryEndpointResponse(500, "no", "<redacted>")
            } else {
                serve(request)
            }
        }
        val reader = env.reader(config = whole)
        val (window, pubs) = open(env, reader)
        assertEquals(listOf("Day Bird", "My Luck", "Night Owl"), pubs.titles())
        assertIs<LibraryCachedReason.Failed>(assertIs<LibraryFreshness.Cached>(pubs.last.freshness).reason)
        assertEquals(false, pubs.last.songsOrder?.whole)
        failing = false
        val sent = env.pages().size
        window.refresh()
        advanceUntilIdle()
        assertEquals(byTitle, pubs.titles())
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(listOf("3+3", "6+3", "7+3", "10+3"), env.pages().drop(sent), "it goes on from the page that failed")
    }

    @Test fun aReadThatFailedPartWayStartsOverWhenTheServerHasScannedSince() = readerTest { env ->
        var songs = added
        env.serveSongs({ songs })
        val serve = assertNotNull(env.server.responseOverride)
        var failing = true
        env.server.responseOverride = { request ->
            if (failing && request.parameters["songOffset"] == "3") LibraryEndpointResponse(500, "no", "<redacted>") else serve(request)
        }
        val (window, pubs) = open(env, env.reader(config = whole))
        failing = false
        songs = added.drop(1)
        env.server.lastScan = "2026-12-22T12:00:00Z"
        val sent = env.pages().size
        window.refresh()
        advanceUntilIdle()
        assertEquals(byTitle - "Night Owl", pubs.titles())
        assertTrue("0+3" in env.pages().drop(sent), "nothing read before the scan is kept")
    }

    @Test fun aListHeldWholeIsShownAtOnceNextTimeAndReadAgainOnlyWhenItMayHaveChanged() = readerTest { env ->
        var songs = added
        env.serveSongs({ songs })
        val reader = env.reader(config = whole)
        val (first, _) = open(env, reader)
        first.close()
        val sent = env.server.count("search3")
        env.clock.now += 120_000
        val (window, pubs) = open(env, reader)
        assertEquals(sent, env.server.count("search3"), "the stamp has not moved")
        assertEquals(byTitle, pubs.titles())

        window.setViewport(3, 5)
        songs = added + Song("s8", "Before")
        env.server.lastScan = "2026-12-22T11:00:00Z"
        window.refresh()
        advanceUntilIdle()
        assertEquals("Before", pubs.titles()[1])
        assertEquals(LibraryAnchor("s2", 4), pubs.last.anchor ?: pubs.all.last { it.publication.anchor != null }.publication.anchor)

        reader.setOnline(false)
        val offline = Publications(env.server)
        reader.open(LibraryQuery.Songs(), offline)
        assertEquals(pubs.titles(), offline.titles())
        assertEquals("title", offline.last.songsOrder?.shown)
    }

    /** An album or a playlist finishes song by song, and every showing of a long list reads and sorts it all. */
    @Test fun aBurstOfDownloadsShowsALongListOnceAtOnceAndOnceAtItsEnd() = readerTest { env ->
        env.serveSongs({ added })
        val downloaded = mutableSetOf<String>()
        for (longListRows in listOf(6, 7)) {
            downloaded.clear()
            val reader = env.reader(config = whole.copy(longListRows = longListRows), downloads = DownloadedTrackSource { downloaded.toSet() })
            val (window, pubs) = open(env, reader)
            fun shown() = pubs.last.items.count { (it as LibraryItem.Track).playability == LibraryPlayability.Downloaded }
            val before = pubs.all.size
            added.forEachIndexed { index, song ->
                downloaded += song.id
                reader.downloadsChanged()
                if (index == 0) assertEquals(1, shown(), "the first is shown at once")
            }
            assertEquals(if (longListRows == 6) 1 else 7, pubs.all.size - before)
            advanceUntilIdle()
            assertEquals(7, shown())
            assertEquals(if (longListRows == 6) 2 else 7, pubs.all.size - before)
            window.close()
        }
    }

    @Test fun aServerThatReportsNoScanStampIsStillReadWhole() = readerTest { env ->
        env.server.lastScan = null
        env.serveSongs({ added })
        val reader = env.reader(config = whole)
        val (window, pubs) = open(env, reader)
        assertEquals(byTitle, pubs.titles())
        assertEquals(LibraryCoverage.UnverifiedNoEpoch, pubs.last.coverage)
        assertEquals(true, pubs.last.songsOrder?.whole)
        val sent = env.server.log.size
        window.setViewport(0, 6)
        window.loadMore()
        advanceUntilIdle()
        assertEquals(sent, env.server.log.size)

        // Opened again, it is read again by its age: nothing else says whether it changed.
        window.close()
        val pages = env.server.count("search3")
        env.clock.now += whole.epochIntervalMillis - 1_000
        val (again, shown) = open(env, reader)
        assertEquals(byTitle, shown.titles())
        assertEquals(pages, env.server.count("search3"))
        again.close()
        env.clock.now += 1_000
        open(env, reader)
        assertTrue(env.server.count("search3") > pages)
    }
}
