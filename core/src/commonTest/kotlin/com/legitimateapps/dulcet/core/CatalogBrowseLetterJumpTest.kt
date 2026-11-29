package com.legitimateapps.dulcet.core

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

        val reader = env.reader(noLookAhead)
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
}
