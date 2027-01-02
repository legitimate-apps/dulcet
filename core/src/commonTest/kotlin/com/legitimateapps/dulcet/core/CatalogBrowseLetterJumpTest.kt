package com.legitimateapps.dulcet.core

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CatalogBrowseLetterJumpTest {
    private val noLookAhead = LibraryReaderConfig(lookAheadMaxPerViewport = 0)

    @Test
    fun artistsLetterJumpAnchorsLocallyWithoutNetworkTraffic() = readerTest { env ->
        env.server.artists = listOf(
            "ar-num" to "100 gecs",
            "ar-a" to "Aphex Twin",
            "ar-m" to "Miles Davis",
            "ar-r" to "Radiohead",
            "ar-z" to "Zappa",
        )
        val reader = env.reader(noLookAhead)
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(LibraryQuery.Artists(), pubs)
        advanceUntilIdle()
        val requestsAfterOpen = env.server.log.size

        handle.jumpToLetter("M")
        advanceUntilIdle()
        assertEquals(requestsAfterOpen, env.server.log.size, "complete artists list must jump locally")
        assertEquals("ar-m", pubs.last.anchor?.itemRawId)

        // Missing letter Q lands on the next alphabetical artist (R).
        handle.jumpToLetter("Q")
        advanceUntilIdle()
        assertEquals("ar-r", pubs.last.anchor?.itemRawId)

        // '#' jumps to the non-letter prefix at the top.
        handle.jumpToLetter("#")
        advanceUntilIdle()
        assertEquals("ar-num", pubs.last.anchor?.itemRawId)
        assertEquals(requestsAfterOpen, env.server.log.size)
    }

    /** A letter just before the end of a page comes with the rows under it, or it cannot reach the top of the screen. */
    @Test
    fun aLetterAtTheEndOfAPageComesWithTheRowsUnderIt() = readerTest { env ->
        // U begins at 598 of 736, two rows before a page's end, and the search for it stops at 553.
        env.server.albums.clear()
        repeat(736) { env.server.albums += FakeReaderServer.Album("al-$it", "${if (it < 598) "M" else "U"} Album ${it.toString().padStart(3, '0')}", mutableListOf()) }
        val reader = env.reader(noLookAhead)
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName), pubs)
        advanceUntilIdle()
        handle.jumpToLetter("U")
        advanceUntilIdle()
        val chosen = pubs.all.last { it.publication.anchor?.chosen == true }.publication
        assertEquals("al-598", chosen.anchor?.itemRawId)
        assertTrue(chosen.items.size - chosen.items.indexOfFirst { it.rawId == "al-598" } >= 40)
    }

    /** A queue started far down a long list reads on there, and the page showing the list keeps its rows. */
    @Test
    fun aQueueReadsOnWithoutMovingThePage() = readerTest { env ->
        val songs = ('A'..'Z').flatMap { letter -> List(20) { "song-$letter-$it" to "$letter Track ${it.toString().padStart(2, '0')}" } }
        env.server.responseOverride = { req ->
            if (req.endpoint != "search3") null else {
                val body = songs.drop(req.parameters.getValue("songOffset").toInt()).take(req.parameters.getValue("songCount").toInt())
                    .joinToString(",") { (id, title) -> """{"id":"$id","title":"$title","album":"Album","albumId":"al-1","artist":"Artist","artistId":"ar-1","duration":180,"suffix":"flac"}""" }
                LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok","searchResult3":{"song":[$body]}}}""", "<redacted>", totalCount = songs.size)
            }
        }
        val reader = env.reader(noLookAhead, dulcetServer = true)
        reader.connect()
        val page = Publications(env.server)
        val handle = reader.open(LibraryQuery.Songs(), page)
        advanceUntilIdle()
        handle.jumpToLetter("P")
        advanceUntilIdle()
        val shown = page.last

        // The queue ends with N's last song. It was last seen three places from where it is now.
        val last = songs.indexOfFirst { it.first == "song-N-19" }
        val run = assertNotNull(reader.readOn(LibraryQuery.Songs(), listOf("song-N-19", "song-N-18"), last + 4, 30, "title" to "all"))
        advanceUntilIdle()

        assertEquals(songs.drop(last + 1).take(30).map { it.first }, run.items.map { it.rawId })
        assertEquals(last + 31, run.nextOffset)
        assertFalse(run.ends)
        assertEquals(page.ids(shown), page.ids())
        handle.setViewport(0, 5)
        handle.loadMore()
        advanceUntilIdle()
        assertEquals(shown.leadingOffset, page.last.leadingOffset)
        assertEquals(page.ids(shown), page.ids().take(shown.items.size))
    }

    @Test
    fun songsLetterJumpBinarySearchesRebasesAndPreservesAnchorOnLoadBefore() = readerTest { env ->
        val buckets = listOf("#") + ('A'..'Z').map { it.toString() }
        val songs = buildList {
            for ((bIdx, bucket) in buckets.withIndex()) {
                repeat(20) { i ->
                    val prefix = if (bucket == "#") "0" else bucket
                    add("song-$bIdx-$i" to "$prefix Track ${i.toString().padStart(2, '0')}")
                }
            }
        }
        env.server.responseOverride = { req ->
            if (req.endpoint == "search3") {
                val count = req.parameters["songCount"]?.toInt() ?: 100
                val offset = req.parameters["songOffset"]?.toInt() ?: 0
                val slice = songs.drop(offset).take(count)
                val body = slice.joinToString(",") { (id, title) ->
                    """{"id":"$id","title":"$title","album":"Album","albumId":"al-1","artist":"Artist","artistId":"ar-1","duration":180,"suffix":"flac"}"""
                }
                LibraryEndpointResponse(
                    statusCode = 200,
                    body = """{"subsonic-response":{"status":"ok","searchResult3":{"song":[$body]}}}""",
                    redactedUrl = "<redacted>",
                    totalCount = songs.size,
                )
            } else {
                null
            }
        }

        val reader = env.reader(noLookAhead, dulcetServer = true)
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()
        assertEquals(100, pubs.last.items.size)
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)

        val logBeforeJump = env.server.log.size
        handle.jumpToLetter("P")
        advanceUntilIdle()

        val jumpRequests = env.server.log.drop(logBeforeJump)
        val probeCount = jumpRequests.count { it.endpoint == "search3" && it.parameters["songCount"] == "1" }
        assertTrue(probeCount in 1..12, "expected bounded size=1 probes, got $probeCount")
        assertTrue(jumpRequests.any { it.endpoint == "getScanStatus" }, "rebase after jump must remain scan-guarded")

        val anchor = assertNotNull(pubs.last.anchor, "letter jump must publish an anchor")
        val anchoredItem = pubs.last.items.firstOrNull { it.rawId == anchor.itemRawId } as? LibraryItem.Track
        assertNotNull(anchoredItem)
        assertTrue(anchoredItem.title?.startsWith("P") == true, "expected a P track, got ${anchoredItem.title}")
        assertTrue(pubs.last.leadingOffset > 0)

        // Prepending the previous page keeps the first visible row anchored instead of snapping up.
        val topBeforePrepend = pubs.last.items[0].rawId
        val countBeforePrepend = pubs.last.items.size
        handle.setViewport(0, 10)
        handle.loadBefore()
        advanceUntilIdle()
        assertEquals(topBeforePrepend, pubs.last.anchor?.itemRawId, "loadBefore must preserve the visible anchor")
        assertTrue(pubs.last.items.size > countBeforePrepend)

        // Jumping to '#' rebases straight to offset 0 without binary search probes.
        val logBeforeHash = env.server.log.size
        handle.jumpToLetter("#")
        advanceUntilIdle()
        val hashProbes = env.server.log.drop(logBeforeHash).count { it.endpoint == "search3" && it.parameters["songCount"] == "1" }
        assertEquals(0, hashProbes)
        assertEquals(0, pubs.last.leadingOffset)
        assertEquals("song-0-0", pubs.last.anchor?.itemRawId)

        // Against an old server where '#' comes before A, jumping to 'A' lands on the first A track (past '#').
        handle.jumpToLetter("A")
        advanceUntilIdle()
        val aAnchor = assertNotNull(pubs.last.anchor)
        val aTrack = pubs.last.items.firstOrNull { it.rawId == aAnchor.itemRawId } as? LibraryItem.Track
        assertNotNull(aTrack)
        assertEquals("A Track 00", aTrack.title)
    }

    @Test
    fun positionJumpLandsWhereAskedAndOnTheLastPageOfAListThatShrank() = readerTest { env ->
        var songs = List(1_000) { "song-$it" to "Track ${it.toString().padStart(4, '0')}" }
        env.server.responseOverride = { req ->
            if (req.endpoint == "search3") {
                val slice = songs.drop(req.parameters["songOffset"]?.toInt() ?: 0).take(req.parameters["songCount"]?.toInt() ?: 100)
                val body = slice.joinToString(",") { (id, title) ->
                    """{"id":"$id","title":"$title","album":"Album","albumId":"al-1","artist":"Artist","artistId":"ar-1","duration":180,"suffix":"flac"}"""
                }
                LibraryEndpointResponse(
                    statusCode = 200,
                    body = """{"subsonic-response":{"status":"ok","searchResult3":{"song":[$body]}}}""",
                    redactedUrl = "<redacted>",
                    totalCount = songs.size,
                )
            } else {
                null
            }
        }
        val reader = env.reader(noLookAhead, dulcetServer = true)
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()

        // The newer place wins, and the page after it comes along.
        handle.jumpToPositions(300, 325)
        handle.jumpToPositions(640, 665)
        advanceUntilIdle()
        assertEquals(600, pubs.last.leadingOffset)
        assertEquals(songs.subList(600, 800).map { it.first }, pubs.last.items.map { it.rawId })
        assertEquals(1_000, pubs.last.total)

        songs = songs.take(250)
        handle.jumpToPositions(900, 925)
        advanceUntilIdle()
        assertEquals(200, pubs.last.leadingOffset)
        assertEquals(songs.drop(200).map { it.first }, pubs.last.items.map { it.rawId })
        assertEquals(250, pubs.last.total)

        handle.jumpToPositions(0, 25)
        advanceUntilIdle()
        assertEquals(0, pubs.last.leadingOffset)
        assertEquals("song-0", pubs.last.items.first().rawId)
    }

    @Test
    fun songsLetterJumpHandlesLettersFirstServerWithHashAfterZAndAAtTop() = readerTest { env ->
        // New Dulcet Server order: A..Z, non-Latin letters, then numbers and signs.
        val songs = buildList {
            for (ch in 'A'..'Z') {
                repeat(15) { i ->
                    add("song-$ch-$i" to "$ch Track ${i.toString().padStart(2, '0')}")
                }
            }
            add("song-cyrillic-0" to "БГ Track")
            add("song-cjk-0" to "東京事変 Track")
            add("song-bang-0" to "!!!!!!!")
            add("song-hash-0" to "#1")
            add("song-paren-0" to "(Ghost) Riders…")
            add("song-num-0" to "100 gecs")
        }
        env.server.responseOverride = { req ->
            if (req.endpoint == "search3") {
                val count = req.parameters["songCount"]?.toInt() ?: 100
                val offset = req.parameters["songOffset"]?.toInt() ?: 0
                val slice = songs.drop(offset).take(count)
                val body = slice.joinToString(",") { (id, title) ->
                    """{"id":"$id","title":"$title","album":"Album","albumId":"al-1","artist":"Artist","artistId":"ar-1","duration":180,"suffix":"flac"}"""
                }
                LibraryEndpointResponse(
                    statusCode = 200,
                    body = """{"subsonic-response":{"status":"ok","searchResult3":{"song":[$body]}}}""",
                    redactedUrl = "<redacted>",
                    totalCount = songs.size,
                )
            } else {
                null
            }
        }

        val reader = env.reader(noLookAhead, dulcetServer = true)
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()
        assertEquals("song-A-0", pubs.last.items.first().rawId)

        // '#' jumps past Z and non-Latin letters straight to the first symbol/number ('!!!!!!!').
        val logBeforeHash = env.server.log.size
        handle.jumpToLetter("#")
        advanceUntilIdle()
        val hashProbes = env.server.log.drop(logBeforeHash).count { it.endpoint == "search3" && it.parameters["songCount"] == "1" }
        assertTrue(hashProbes in 1..12, "expected bounded binary search for trailing '#', got $hashProbes")
        assertEquals("song-bang-0", pubs.last.anchor?.itemRawId)
        assertTrue(pubs.last.leadingOffset > 0)

        // Jumping back to 'A' returns directly to offset 0 with zero binary-search probes and lands on A (never below '#').
        val logBeforeA = env.server.log.size
        handle.jumpToLetter("A")
        advanceUntilIdle()
        val aProbes = env.server.log.drop(logBeforeA).count { it.endpoint == "search3" && it.parameters["songCount"] == "1" }
        assertEquals(0, aProbes)
        assertEquals(0, pubs.last.leadingOffset)
        assertEquals("song-A-0", pubs.last.anchor?.itemRawId)
    }

    @Test
    fun artistsLetterJumpWorksForBothLettersFirstAndNonLettersFirstServers() = readerTest { env ->
        // New Dulcet Server order: A..Z, non-Latin letters, then numbers/signs.
        env.server.artists = listOf(
            "ar-a" to "Aphex Twin",
            "ar-m" to "Miles Davis",
            "ar-z" to "Zappa",
            "ar-cyr" to "БГ",
            "ar-bang" to "!!!!!!!",
            "ar-num" to "100 gecs",
        )
        val reader = env.reader(noLookAhead)
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(LibraryQuery.Artists(), pubs)
        advanceUntilIdle()

        handle.jumpToLetter("#")
        advanceUntilIdle()
        assertEquals("ar-bang", pubs.last.anchor?.itemRawId, "'#' must land on first number/sign after Z and non-Latin letters")

        handle.jumpToLetter("A")
        advanceUntilIdle()
        assertEquals("ar-a", pubs.last.anchor?.itemRawId, "'A' must land at the top on Aphex Twin")
    }

    @Test
    fun deviceSortedListsPutLettersFirstAndMatchServerOrder() = sessionTest { env ->
        val cache = env.cache()
        val stamp = CacheWriteStamp(cache.issue(), cache.now(), null)
        val mixedSongs = listOf(
            "s-bang" to "!!!!!!!",
            "s-hash" to "#1",
            "s-paren" to "(Ghost) Riders…",
            "s-num" to "100 gecs",
            "s-alpha" to "Alpha",
            "s-accent" to "Édith",
            "s-eagles" to "Eagles",
            "s-ezra" to "Ezra",
            "s-zebra" to "Zebra",
            "s-cyr" to "БГ",
            "s-cjk" to "東京事変",
        )
        val expectedSongIds = listOf(
            "s-alpha", "s-eagles", "s-accent", "s-ezra", "s-paren", "s-zebra", "s-cyr", "s-cjk",
            "s-bang", "s-hash", "s-num",
        )
        val mixedAlbums = listOf(
            "al-bang" to "!!!!!!!",
            "al-1975" to "The 1975",
            "al-alpha" to "Alpha",
            "al-accent" to "Édith",
            "al-mid" to "The Midnight",
            "al-cyr" to "БГ",
        )
        val expectedAlbumIds = listOf("al-alpha", "al-accent", "al-mid", "al-cyr", "al-bang", "al-1975")
        val mixedArtists = listOf(
            "ar-bang" to "!!!!!!!",
            "ar-num" to "100 gecs",
            "ar-1975" to "The 1975",
            "ar-alpha" to "Alpha",
            "ar-accent" to "Édith",
            "ar-cyr" to "БГ",
        )
        val expectedArtistIds = listOf("ar-alpha", "ar-accent", "ar-cyr", "ar-bang", "ar-num", "ar-1975")

        cache.writeEntities(
            stamp,
            CacheEntitySource.ListPage,
            CacheEntities(
                artists = mixedArtists.map { (id, name) -> CacheArtistRecord(id, name) },
                albums = mixedAlbums.map { (id, title) ->
                    CacheAlbumRecord(id, title, credits = listOf(CacheCredit(CreditRole.AlbumArtist, "Alpha", "ar-alpha")))
                },
                tracks = mixedSongs.mapIndexed { idx, (id, title) ->
                    val albumId = mixedAlbums[idx % mixedAlbums.size].first
                    val artist = mixedArtists[idx % mixedArtists.size]
                    CacheTrackRecord(
                        rawId = id,
                        albumRawId = albumId,
                        title = title,
                        credits = listOf(CacheCredit(CreditRole.Artist, artist.second, artist.first)),
                    )
                },
            ),
        )

        val downloadedIds = mixedSongs.map { it.first }.toSet()
        val session = LibraryReaderSession(
            database = env.database.database,
            cache = cache,
            transport = env.server,
            scope = env.scope,
            config = noLookAhead,
            downloads = DownloadedTrackSource { downloadedIds },
            formPost = false,
            foreground = false,
        )
        val reader = session.reader
        reader.setOnline(false)

        // 1. Offline lists (localTracks / localAlbums / localArtists through LibraryWindow).
        val offlineSongs = Publications(env.server.base).also { reader.open(LibraryQuery.Songs(), it) }
        assertEquals(expectedSongIds, offlineSongs.ids(), "offline Songs must put letters first")

        val offlineAlbums = Publications(env.server.base).also { reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName), it) }
        assertEquals(expectedAlbumIds, offlineAlbums.ids(), "offline Albums must put letters first and strip articles")

        val offlineArtists = Publications(env.server.base).also { reader.open(LibraryQuery.Artists(), it) }
        assertEquals(expectedArtistIds, offlineArtists.ids(), "offline Artists must put letters first and strip articles")

        // 2. Downloaded collections.
        val dlSongs = Publications(env.server.base).also { reader.open(LibraryQuery.Downloaded, it) }
        assertEquals(expectedSongIds, dlSongs.ids(), "Downloaded songs must put letters first")

        val dlAlbums = Publications(env.server.base).also { reader.open(LibraryQuery.DownloadedAlbums, it) }
        assertEquals(expectedAlbumIds, dlAlbums.ids(), "Downloaded albums must put letters first")

        // 3. My Library (what the person added, alphabetical).
        val myLibraryStore = MyLibraryStore(env.database.database, cache)
        myLibraryStore.setAdvertised(true)
        val seq = cache.issue()
        myLibraryStore.applyFull(
            listed = mapOf(
                CacheItemKind.Artist to mixedArtists.map { it.first to seq },
                CacheItemKind.Album to mixedAlbums.map { it.first to seq },
                CacheItemKind.Track to mixedSongs.map { it.first to seq },
            ),
            firstIssueSeq = seq,
            libraryClock = "2026-12-21T00:00:00Z",
            wall = cache.now(),
        )
        val snapshot = session.myLibrary.snapshot(MyLibrarySort.Alphabetical)
        assertEquals(expectedSongIds, snapshot.songs.map { it.record.rawId }, "My Library songs must put letters first")
        assertEquals(expectedAlbumIds, snapshot.albums.map { it.record.rawId }, "My Library albums must put letters first")
        assertEquals(expectedArtistIds, snapshot.artists.map { it.record.rawId }, "My Library artists must put letters first")
    }

    @Test
    fun albumsLetterJumpHandlesArticlesAndRebases() = readerTest { env ->
        val titles = buildList {
            for (ch in 'A'..'Z') {
                repeat(15) { i ->
                    val title = if (ch == 'M' && i == 0) "The Midnight 00" else "$ch Album ${i.toString().padStart(2, '0')}"
                    add(title)
                }
            }
        }
        env.server.albums.clear()
        titles.forEachIndexed { idx, title ->
            val id = "album-${idx.toString().padStart(4, '0')}"
            env.server.albums += FakeReaderServer.Album(id, title, mutableListOf("$id-track-0"))
        }

        val reader = env.reader(noLookAhead)
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName), pubs)
        advanceUntilIdle()

        handle.jumpToLetter("M")
        advanceUntilIdle()

        val anchor = assertNotNull(pubs.last.anchor)
        val item = pubs.last.items.firstOrNull { it.rawId == anchor.itemRawId } as? LibraryItem.Album
        assertNotNull(item)
        assertEquals("The Midnight 00", item.title)
    }

    @Test
    fun cancelledPageReadDoesNotReportServerUnreachable() = readerTest { env ->
        var failNextSongs = true
        env.server.responseOverride = { req ->
            if (req.endpoint == "search3") {
                if (failNextSongs) {
                    failNextSongs = false
                    throw LibraryRequestFailure(DomainError.Transport.Cancelled)
                }
                LibraryEndpointResponse(
                    statusCode = 200,
                    body = """{"subsonic-response":{"status":"ok","searchResult3":{"song":[{"id":"s-1","title":"Alpha","album":"A","albumId":"al-1","artist":"Ar","artistId":"ar-1","duration":60,"suffix":"flac"}]}}}""",
                    redactedUrl = "<redacted>",
                    totalCount = 1,
                )
            } else {
                null
            }
        }
        val reader = env.reader(noLookAhead)
        reader.connect()
        val pubs = Publications(env.server)
        reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()

        // A cancelled read must never surface a connection-failure Unavailable/Failed state.
        assertFalse(
            pubs.all.any { entry ->
                when (val f = entry.publication.freshness) {
                    is LibraryFreshness.Unavailable -> (f.reason as? LibraryUnavailableReason.Failed)?.error is DomainError.Transport
                    is LibraryFreshness.Cached -> (f.reason as? LibraryCachedReason.Failed)?.error is DomainError.Transport
                    else -> false
                }
            },
            "cancelled route read must not report transport failure: ${pubs.all.map { it.publication.freshness }}",
        )

        // Reconnect fulfills the owed read and lands live.
        reader.reconnect()
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(listOf("s-1"), pubs.ids())
    }

    @Test
    fun aSmallerPageLimitLeavesNoGapBeforeAJumpOrInTheOfflineCopy() = readerTest { env ->
        env.server.albumPageLimit = 50
        val reader = env.reader(noLookAhead.copy(keepsWholeAlbumList = true))
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(WholeAlbumList.QUERY, pubs)
        advanceUntilIdle()
        handle.jumpToPositions(200, 210)
        advanceUntilIdle()
        assertEquals(200, pubs.last.leadingOffset)
        handle.setViewport(0, 5)
        handle.loadBefore()
        advanceUntilIdle()
        val all = env.server.albums.map { it.id }
        assertEquals(all.drop(100), pubs.ids())
        reader.setOnline(false)
        advanceUntilIdle()
        assertEquals(all, pubs.ids())
        assertEquals(LibraryCoverage.Complete, pubs.last.coverage)
    }

    @Test
    fun albumsOverBudgetAreOnlyReadForTheOpenPage() = readerTest(
        SeenCacheCeilings.DEFAULT.copy(albums = 10),
    ) { env ->
        val reader = env.reader(noLookAhead.copy(keepsWholeAlbumList = true))
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(WholeAlbumList.QUERY, pubs)
        advanceUntilIdle()
        handle.setViewport(0, 5)
        advanceUntilIdle()
        assertEquals(1, env.server.count("getAlbumList2"))
        assertTrue(pubs.ids().isNotEmpty())
    }

    /** Albums looked at, then a jump far down, then no server: the list still begins with its first album. */
    @Test
    fun albumsBeginAtTheTopWithoutTheServerAfterAJump() = readerTest { env ->
        env.server.albums.clear()
        ('A'..'Z').forEach { letter ->
            repeat(20) { env.server.albums += FakeReaderServer.Album("al-$letter-$it", "$letter Album ${it.toString().padStart(2, '0')}", mutableListOf()) }
        }
        val all = env.server.albums.map { it.id }
        fun wholePages() = env.server.log.count { it.endpoint == "getAlbumList2" && it.parameters["size"] == "200" }
        val reader = env.reader(noLookAhead.copy(keepsWholeAlbumList = true, wholeAlbumListPageSize = 200))
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(WholeAlbumList.QUERY, pubs)
        advanceUntilIdle()

        reader.setNetworkConstrained(true)
        handle.setViewport(0, 5)
        advanceUntilIdle()
        assertEquals(0, wholePages(), "nothing is read ahead on a constrained network")

        reader.setNetworkConstrained(false)
        handle.setViewport(0, 6)
        advanceUntilIdle()
        assertEquals(3, wholePages())
        handle.jumpToLetter("P")
        advanceUntilIdle()
        assertTrue(pubs.last.leadingOffset > 0)

        // Another scan of the same albums reads nothing again.
        env.server.lastScan = "2026-09-23T10:00:00.123+02:00"
        reader.refreshEpoch()
        advanceUntilIdle()
        val shown = pubs.ids().indexOf("al-P-0")
        handle.setViewport(shown, shown + 5)
        advanceUntilIdle()
        assertEquals(3, wholePages())

        reader.setOnline(false)
        advanceUntilIdle()
        assertEquals(all, pubs.ids())
        assertEquals(0, pubs.last.leadingOffset)
        assertEquals("al-P-0", pubs.last.anchor?.itemRawId, "the rows on the screen stay")
        handle.jumpToLetter("C")
        advanceUntilIdle()
        assertEquals("al-C-0", pubs.last.anchor?.itemRawId)
        assertEquals(all, pubs.ids())

        val at = pubs.ids().indexOf("al-C-0")
        handle.setViewport(at, at + 5)
        reader.setOnline(true)
        advanceUntilIdle()
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals("al-C-0", pubs.last.anchor?.itemRawId ?: "al-C-0")
        assertTrue("al-C-0" in pubs.ids())
    }

    /** The first letter after the server went asks it in vain, and the rows kept on this device answer instead. */
    @Test
    fun theFirstLetterAfterTheServerWentIsAnsweredHere() = readerTest { env ->
        env.server.albums.clear()
        ('A'..'Z').forEach { letter ->
            repeat(20) { env.server.albums += FakeReaderServer.Album("al-$letter-$it", "$letter Album ${it.toString().padStart(2, '0')}", mutableListOf()) }
        }
        val reader = env.reader(noLookAhead.copy(keepsWholeAlbumList = true, wholeAlbumListPageSize = 200))
        reader.connect()
        reader.setForeground(true)
        val pubs = Publications(env.server)
        val handle = reader.open(WholeAlbumList.QUERY, pubs)
        advanceTimeBy(5_000)
        handle.setViewport(0, 5)
        advanceTimeBy(5_000)
        handle.jumpToLetter("Y")
        advanceTimeBy(5_000)
        val shown = pubs.ids().indexOf("al-Y-3")
        handle.setViewport(shown, shown + 5)
        advanceTimeBy(5_000)
        assertTrue(pubs.last.leadingOffset > 0)

        // The read fails before the question whether the server is there at all is answered.
        env.server.holdMatching = { it.endpoint == "ping" }
        env.server.beforeRespond = { throw LibraryRequestFailure(DomainError.Transport.Unreachable) }
        val before = pubs.all.size
        handle.jumpToLetter("A")
        advanceTimeBy(5_000)
        assertFalse(reader.serverUnreachable)
        env.server.holdMatching = null
        env.server.release()
        advanceTimeBy(5_000)
        assertTrue(reader.serverUnreachable)
        assertEquals(env.server.albums.map { it.id }, pubs.ids())
        assertEquals("al-A-0", pubs.all.drop(before).last { it.publication.anchor != null }.publication.anchor?.itemRawId)
        reader.setForeground(false)
        handle.close()
    }

    @Test
    fun serverLetterJumpStripsLeadingMarksOnlyWhenServerSortsAlbums() = readerTest { env ->
        val dulcetSongs = listOf(
            "s-a" to "“Alpha”", "s-b" to "Bravo", "s-e" to "Echo",
            "s-h" to "“Heroes”", "s-m" to "Midnight", "s-1" to "#1 Hit",
        )
        val otherAlbums = listOf(
            "o-s" to "(Sittin’ On)", "o-h" to "'Heroes'", "o-a" to "Alpha",
            "o-b" to "Bravo", "o-m" to "Midnight", "o-z" to "Zebra", "o-q" to "“Quote”",
        )
        var dulcet = true
        env.server.responseOverride = { req ->
            when (req.endpoint) {
                "getOpenSubsonicExtensions" -> LibraryEndpointResponse(
                    200,
                    """{"subsonic-response":{"status":"ok","openSubsonicExtensions":${if (dulcet) """[{"name":"dulcetAlbumSort","versions":[1]}]""" else "[]"}}}""",
                    "<redacted>",
                )
                "search3" -> {
                    val slice = dulcetSongs.drop(req.parameters["songOffset"]?.toInt() ?: 0).take(req.parameters["songCount"]?.toInt() ?: 100)
                    val body = slice.joinToString(",") { (id, title) ->
                        """{"id":"$id","title":"$title","album":"A","albumId":"al-1","artist":"Ar","artistId":"ar-1","duration":60,"suffix":"flac"}"""
                    }
                    LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok","searchResult3":{"song":[$body]}}}""", "<redacted>", totalCount = dulcetSongs.size)
                }
                else -> null
            }
        }
        val paged = noLookAhead.copy(pageSize = 2, wholeSongsLimit = 2)
        val dulcetReader = env.reader(paged, dulcetServer = true)
        dulcetReader.connect()
        val dulcetPubs = Publications(env.server)
        val dulcetHandle = dulcetReader.open(LibraryQuery.Songs(), dulcetPubs)
        advanceUntilIdle()
        assertTrue(dulcetReader.serverSortsAlbums)
        dulcetHandle.jumpToLetter("H")
        advanceUntilIdle()
        assertEquals("s-h", dulcetPubs.last.anchor?.itemRawId)
        dulcetHandle.jumpToLetter("#")
        advanceUntilIdle()
        assertEquals("s-1", dulcetPubs.last.anchor?.itemRawId)
        dulcetHandle.close()

        dulcet = false
        env.server.albums.clear()
        otherAlbums.forEach { (id, title) -> env.server.albums += FakeReaderServer.Album(id, title, mutableListOf()) }
        val otherReader = env.reader(paged, dulcetServer = false)
        otherReader.connect()
        val otherPubs = Publications(env.server)
        val otherHandle = otherReader.open(LibraryQuery.AllAlbums, otherPubs)
        advanceUntilIdle()
        assertFalse(otherReader.serverSortsAlbums)
        otherHandle.jumpToLetter("A")
        advanceUntilIdle()
        assertEquals("o-a", otherPubs.last.anchor?.itemRawId)
        otherHandle.jumpToLetter("#")
        advanceUntilIdle()
        assertEquals("o-s", otherPubs.last.anchor?.itemRawId)
        otherHandle.close()
    }

    @Test
    fun songsByArtistLetterJumpBinarySearchesPagedServerList() = readerTest { env ->
        data class Entry(val id: String, val title: String, val primary: String, val display: String = primary)
        val songs = buildList {
            for (ch in 'A'..'Z') {
                val primary = if (ch == 'M') "The Midnight" else "$ch Band"
                val display = if (ch == 'M') "Zed & The Midnight" else primary
                repeat(15) { i -> add(Entry("song-$ch-$i", "Z Track $i", primary, display)) }
            }
            add(Entry("song-num-0", "A Track", "100 gecs"))
        }
        env.server.responseOverride = { req ->
            when (req.endpoint) {
                "getOpenSubsonicExtensions" -> LibraryEndpointResponse(
                    200,
                    """{"subsonic-response":{"status":"ok","openSubsonicExtensions":[{"name":"dulcetSongSort","versions":[1,2]},{"name":"dulcetAlbumSort","versions":[1]}]}}""",
                    "<redacted>",
                )
                "search3" -> {
                    val ordered = if (req.parameters["dulcetSort"] == "artistDescending") songs.reversed() else songs
                    val slice = ordered.drop(req.parameters["songOffset"]?.toInt() ?: 0).take(req.parameters["songCount"]?.toInt() ?: 100)
                    val body = slice.joinToString(",") { s ->
                        """{"id":"${s.id}","title":"${s.title}","album":"Album","albumId":"al-1","artist":"${s.display}","artistId":"ar-${s.primary}","artists":[{"id":"ar-${s.primary}","name":"${s.primary}"}],"duration":180,"suffix":"flac"}"""
                    }
                    LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok","searchResult3":{"song":[$body]}}}""", "<redacted>", totalCount = ordered.size)
                }
                else -> null
            }
        }

        val reader = env.reader(noLookAhead.copy(wholeSongsLimit = 100), dulcetServer = true)
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()

        reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", "artist", "all") }
        advanceUntilIdle()
        assertEquals(LibrarySongsOrder("artist", choosable = true, whole = false, byServer = true), pubs.last.songsOrder)

        val logBeforeM = env.server.log.size
        handle.jumpToLetter("M")
        advanceUntilIdle()
        val mProbes = env.server.log.drop(logBeforeM).count { it.endpoint == "search3" && it.parameters["songCount"] == "1" && it.parameters["dulcetSort"] == "artist" }
        assertTrue(mProbes in 1..12, "expected bounded size=1 probes in artist order, got $mProbes")
        assertEquals("song-M-0", pubs.last.anchor?.itemRawId)
        assertTrue(pubs.last.leadingOffset > 0)

        handle.jumpToLetter("#")
        advanceUntilIdle()
        assertEquals("song-num-0", pubs.last.anchor?.itemRawId)

        reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", "artistDescending", "all") }
        advanceUntilIdle()
        val logBeforeDesc = env.server.log.size
        handle.jumpToLetter("A")
        advanceUntilIdle()
        assertEquals(logBeforeDesc, env.server.log.size, "artistDescending must not jump by letter")
        handle.close()
    }
}
