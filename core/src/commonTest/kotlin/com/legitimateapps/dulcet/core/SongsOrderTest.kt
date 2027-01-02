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
        val seconds: Int = 180, val track: Int = 1, val genre: String? = null, val played: String? = null)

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
        """"artist":"${song.artist}","artistId":"ar-${song.artist}","duration":${song.seconds},"track":${song.track},"suffix":"flac","playCount":${song.plays}${song.genre?.let { ""","genre":"$it"""" }.orEmpty()}${song.played?.let { ""","played":"$it"""" }.orEmpty()}${if (song.starred) ""","starred":"2026-01-01T00:00:00Z"""" else ""}}"""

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

    /** A dead spot deep in a long list: back on the server the same song is still where the person was. */
    @Test fun aPlaceKeptWithoutTheServerIsTheServersPlace() = readerTest { env ->
        val long = ('A'..'Z').flatMap { letter -> (1..4).map { Song("$letter$it", "$letter song $it") } }
        env.serveSongs({ long }, total = true)
        val reader = env.reader(config = LibraryReaderConfig(pageSize = 6, wholeSongsLimit = 4, wholeSongsPageSize = 3), dulcetServer = true)
        val (window, pubs) = open(env, reader)
        window.jumpToLetter("T")
        advanceUntilIdle()
        assertEquals("T1", pubs.last.anchor?.itemRawId)

        reader.setOnline(false)
        advanceUntilIdle()
        val here = pubs.last.items.indexOfFirst { it.rawId == "T2" }
        assertTrue(here in 0 until long.indexOfFirst { it.id == "T2" }, "fewer rows before it here than on the server: $here")
        window.setViewport(here, here + 1)

        val sent = env.server.log.size
        reader.connect()
        advanceUntilIdle()
        assertTrue(pubs.last.items.any { it.rawId == "T2" }, pubs.titles().toString())
        val read = env.server.log.drop(sent).filter { it.endpoint == "search3" && it.parameters["songCount"] != "1" }
            .map { it.parameters.getValue("songOffset").toInt() }
        assertTrue(read.all { it == 0 || it > 60 }, "read around row 77 and nowhere else: $read")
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

    @Test fun genreAndLastPlayedAreKeptWithTheSongAndSortIt() = readerTest { env ->
        env.serveSongs({ listOf(
            Song("a", "Alone", genre = "Rock", played = "2026-12-20T10:00:00Z"),
            Song("b", "Bird"),
            Song("c", "Cloud", genre = "Électro", played = "2026-12-22T08:30:00.250Z"),
            Song("d", "Day", genre = "dream pop"),
        ) })
        val reader = env.reader(config = whole)
        val (_, pubs) = open(env, reader)
        suspend fun sort(sort: String): List<String> {
            reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", sort, "all") }
            advanceUntilIdle()
            return pubs.ids()
        }
        assertEquals(listOf("d", "c", "a", "b"), sort("genre"))
        assertEquals(listOf("a", "c", "d", "b"), sort("genreDescending"), "songs without a genre are last either way")
        assertEquals(listOf("c", "a", "b", "d"), sort("lastPlayed"))
        assertEquals(listOf("b", "d", "a", "c"), sort("lastPlayedAscending"))

        reader.setOnline(false)
        val offline = Publications(env.server)
        env.reader(config = whole).also { it.setOnline(false) }.open(LibraryQuery.Songs(), offline)
        val song = offline.last.items.single { it.rawId == "c" } as LibraryItem.Track
        assertEquals("Électro" to "2026-12-22T08:30:00.250Z", song.genre to song.played)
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

    @Test fun aSavedFavoritesFilterSurvivesTheFirstSizeProbe() = readerTest { env ->
        env.serveSongs({ added })
        val reader = env.reader(config = whole.copy(wholeSongsLimit = 6))
        reader.cache.setLibraryCategory("songs", "title", "favorites")
        val (_, pubs) = open(env, reader)
        assertEquals(listOf("s5", "s2"), pubs.ids())
        assertEquals(1, env.server.count("getStarred2"))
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

    /** Dulcet Server with `dulcetSongSort`: `search3` by title, or in the order asked for. */
    private fun ReaderEnv.serveSorted(songs: () -> List<Song> = { added }, refuses: Boolean = false) {
        serveSongs({ songs().sortedBy { byTitle.indexOf(it.title) } }, total = true)
        val byTitleOnly = assertNotNull(server.responseOverride)
        server.responseOverride = { request ->
            val sort = request.parameters["dulcetSort"]
            when {
                request.endpoint == "getOpenSubsonicExtensions" -> answer(""""openSubsonicExtensions":[{"name":"dulcetSongSort","versions":[1]}]""")
                request.endpoint != "search3" || sort == null -> byTitleOnly(request)
                refuses -> LibraryEndpointResponse(200, """{"subsonic-response":{"status":"failed","error":{"code":0,"message":"Unknown dulcetSort"}}}""", "<redacted>")
                else -> {
                    val sorted = when (sort) {
                        "artist" -> songs().sortedWith(compareBy<Song> { it.artist }.thenBy { byTitle.indexOf(it.title) })
                        "mostPlayed" -> songs().sortedWith(compareByDescending<Song> { it.plays }.thenBy { byTitle.indexOf(it.title) })
                        "time" -> songs().sortedWith(compareBy<Song> { it.seconds }.thenBy { byTitle.indexOf(it.title) })
                        else -> error("not an order of these tests: $sort")
                    }
                    val offset = request.parameters.getValue("songOffset").toInt()
                    answer(""""searchResult3":{"song":[${sorted.drop(offset).take(request.parameters.getValue("songCount").toInt()).joinToString(",", transform = ::json)}]}""")
                        .copy(totalCount = sorted.size)
                }
            }
        }
    }

    private fun ReaderEnv.sorts() = server.log.filter { it.endpoint == "search3" }.map { it.parameters["dulcetSort"] }

    private fun choose(reader: LibraryReader, sort: String, filter: String = "all") =
        reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", sort, filter) }

    private val long = whole.copy(wholeSongsLimit = 6)

    @Test fun aLongListTakesTheOrderFromAServerThatMakesIt() = readerTest { env ->
        env.serveSorted()
        val reader = env.reader(config = long, dulcetServer = true)
        val (window, pubs) = open(env, reader)
        assertEquals(byTitle.take(2), pubs.titles())
        assertEquals(LibrarySongsOrder("title", choosable = true, whole = false, byServer = true), pubs.last.songsOrder)

        val before = pubs.all.size
        choose(reader, "artist")
        advanceUntilIdle()
        assertEquals(listOf("s4", "s1"), pubs.ids())
        assertEquals(LibrarySongsOrder("artist", choosable = true, whole = false, byServer = true), pubs.last.songsOrder)
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        // Until the first page is here the old rows stay, under their own heading: never an empty list.
        for (seen in pubs.all.drop(before)) {
            assertEquals(if (seen.publication.songsOrder?.shown == "artist") listOf("s4", "s1") else listOf("s7", "s3"), pubs.ids(seen.publication))
        }
        while (pubs.last.coverage != LibraryCoverage.Complete) {
            window.setViewport(pubs.ids().lastIndex, pubs.ids().lastIndex)
            window.loadMore()
            advanceUntilIdle()
        }
        assertEquals(listOf("s4", "s1", "s3", "s6", "s7", "s5", "s2"), pubs.ids())

        // Back to an order read before: its rows are there at once.
        val back = pubs.all.size
        choose(reader, "title")
        assertEquals("title", pubs.last.songsOrder?.shown)
        assertEquals(byTitle.take(2), pubs.titles())
        assertTrue(pubs.all.size > back)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(1, env.server.count("getOpenSubsonicExtensions"))
        assertNull(env.uncaught.firstOrNull())
    }

    /** Online a deep window waits for the top. Offline every song seen here takes part. */
    @Test fun anOrderLeftFurtherDownStartsAtItsTopAndOfflineShowsWhatItKept() = readerTest { env ->
        env.serveSorted()
        val reader = env.reader(config = long, dulcetServer = true)
        val (window, pubs) = open(env, reader)
        choose(reader, "artist")
        advanceUntilIdle()
        window.jumpToPositions(4, 4)
        advanceUntilIdle()
        assertEquals(4 to listOf("s7", "s5", "s2"), pubs.last.leadingOffset to pubs.ids())
        window.refresh()
        advanceUntilIdle()
        assertEquals(4, pubs.last.leadingOffset, "reading it again keeps the place")

        choose(reader, "title")
        advanceUntilIdle()
        val back = pubs.all.size
        choose(reader, "artist")
        advanceUntilIdle()
        assertEquals("s4", pubs.ids().first())
        assertTrue(pubs.all.drop(back).none { it.publication.songsOrder?.shown == "artist" && it.publication.leadingOffset > 0 })

        window.jumpToPositions(4, 4)
        advanceUntilIdle()
        choose(reader, "title")
        advanceUntilIdle()
        reader.setOnline(false)
        choose(reader, "artist")
        advanceUntilIdle()
        assertEquals("artist", pubs.last.songsOrder?.shown)
        val seen = reader.cache.localTracks().map { it.rawId }.toSet()
        assertEquals(0, pubs.last.leadingOffset)
        assertEquals(listOf("s4", "s1", "s3", "s6", "s7", "s5", "s2").filter { it in seen }, pubs.ids())
    }

    @Test fun theOrderLastChosenIsTheOneALongListOpensIn() = readerTest { env ->
        env.serveSorted()
        val first = env.reader(config = long, dulcetServer = true)
        val (window, _) = open(env, first)
        choose(first, "artist")
        advanceUntilIdle()
        window.close()
        val sent = env.sorts().size
        val (_, pubs) = open(env, env.reader(config = long, dulcetServer = true))
        assertEquals(setOf<String?>("artist"), pubs.all.mapTo(mutableSetOf()) { it.publication.songsOrder?.shown }, "in its first frame too")
        assertEquals(setOf<String?>("artist"), env.sorts().drop(sent).toSet())
    }

    @Test fun nothingOfAnOrderLeftLandsInTheNextOne() = readerTest { env ->
        env.serveSorted()
        env.server.holdMatching = { it.parameters["dulcetSort"] == "artist" }
        val reader = env.reader(config = long, dulcetServer = true)
        val (window, pubs) = open(env, reader)
        choose(reader, "artist")
        advanceUntilIdle()
        assertEquals(1, env.server.heldCount)
        // Rows of the order left are still on screen: looking at them asks for nothing.
        window.setViewport(1, 1)
        window.loadMore()
        choose(reader, "mostPlayed")
        advanceUntilIdle()
        env.server.release()
        advanceUntilIdle()
        assertEquals(listOf("s2", "s1"), pubs.ids())
        assertEquals("mostPlayed", pubs.last.songsOrder?.shown)
        assertTrue(pubs.all.none { it.publication.songsOrder?.shown == "artist" })
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertNull(env.uncaught.firstOrNull())
    }

    @Test fun aServerThatRefusesAnOrderItOffersIsListedByTitle() = readerTest { env ->
        env.serveSorted(refuses = true)
        val reader = env.reader(config = long, dulcetServer = true)
        val (_, pubs) = open(env, reader)
        choose(reader, "artist")
        advanceUntilIdle()
        assertEquals(byTitle.take(2), pubs.titles())
        assertEquals(LibrarySongsOrder("title", choosable = false, whole = false), pubs.last.songsOrder)
        assertEquals(LibraryFreshness.Live, pubs.last.freshness, "no failure to read about")
        choose(reader, "time")
        advanceUntilIdle()
        assertEquals(1, env.sorts().count { it != null }, "it is not asked again")
        assertEquals(byTitle.take(2), pubs.titles())
    }

    @Test fun anOrderByPlaysShowsWhatItKeptAndIsReadAgainAtEveryOpening() = readerTest { env ->
        var songs = added
        env.serveSorted({ songs })
        val reader = env.reader(config = long, dulcetServer = true)
        val (window, pubs) = open(env, reader)
        choose(reader, "mostPlayed")
        advanceUntilIdle()
        window.setViewport(1, 1)
        window.loadMore()
        advanceUntilIdle()
        assertEquals(listOf("s2", "s1", "s7", "s3"), pubs.ids())
        window.close()
        songs = added.map { if (it.id == "s3") Song(it.id, it.title, it.artist, it.albumId, plays = 40) else it }
        val (_, again) = open(env, reader)
        assertEquals(listOf("s2", "s1", "s7", "s3"), again.ids(again.all.first().publication))
        assertEquals(listOf("s3", "s2"), again.ids(), "the new first page, with nothing of the old order behind it")

        // Any other order keeps the rule of every list: read a moment ago, it is not read again.
        choose(reader, "artist")
        advanceUntilIdle()
        val sent = env.sorts().size
        open(env, reader)
        assertEquals(sent, env.sorts().size)
    }

    @Test fun aFilterTakesNoOrderFromTheServer() = readerTest { env ->
        env.serveSorted()
        val reader = env.reader(config = long, dulcetServer = true)
        val (_, pubs) = open(env, reader)
        choose(reader, "artist", "favorites")
        advanceUntilIdle()
        assertEquals(listOf("s5", "s2"), pubs.ids())
        assertTrue(env.sorts().all { it == null })
        choose(reader, "artist")
        advanceUntilIdle()
        assertEquals(listOf("s4", "s1"), pubs.ids())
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
