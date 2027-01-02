package com.legitimateapps.dulcet.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ListOrdersTest {
    private fun answer(payload: String) = LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok",$payload}}""", "<redacted>")

    @Test fun albumsKeepTheOldHeadingAndTheQueueKeepsItsOrder() = readerTest { env ->
        env.server.responseOverride = { request -> when {
            request.endpoint == "getOpenSubsonicExtensions" -> answer(""""openSubsonicExtensions":[{"name":"dulcetAlbumSort","versions":[1]}]""")
            request.parameters["dulcetSort"] == "leastPlayed" -> answer(""""albumList2":{"album":[{"id":"z","name":"Z"},{"id":"a","name":"A"}]}""").copy(totalCount = 20)
            else -> null
        } }
        val reader = env.reader(LibraryReaderConfig(pageSize = 2))
        reader.connect()
        val pubs = Publications(env.server)
        reader.open(LibraryQuery.AllAlbums, pubs)
        advanceUntilIdle()
        reader.changeLibraryDepth { it.cache.setLibraryCategory("albums", "leastPlayed", "all") }
        assertEquals("title", pubs.last.listOrder)
        advanceUntilIdle()
        assertEquals("leastPlayed", pubs.last.listOrder)
        assertEquals(listOf("z", "a"), pubs.ids())
        reader.changeLibraryDepth { it.cache.setLibraryCategory("albums", "title", "all") }
        reader.readOn(LibraryQuery.AllAlbums, listOf("z"), 1, 1, "leastPlayed" to "all")
        assertEquals("leastPlayed", env.server.log.last { it.endpoint == "getAlbumList2" }.parameters["dulcetSort"])
        assertEquals("1", ListRequestSpec.albumsSorted(ListSort.ReleaseDateAscending, false).parameters["fromYear"])
    }

    @Test fun aCarsListTakesTheOrderChosenOnThePageOverIt() = readerTest { env ->
        env.server.responseOverride = { request -> when {
            request.endpoint == "getOpenSubsonicExtensions" -> answer(""""openSubsonicExtensions":[{"name":"dulcetAlbumSort","versions":[1]}]""")
            request.parameters["dulcetSort"] == "leastPlayed" -> answer(""""albumList2":{"album":[{"id":"z","name":"Z"},{"id":"a","name":"A"}]}""").copy(totalCount = 20)
            else -> null
        } }
        val reader = env.reader(LibraryReaderConfig(pageSize = 2))
        reader.connect()
        val pubs = Publications(env.server)
        val page = reader.open(LibraryQuery.AllAlbums, forCar = true, pubs)
        advanceUntilIdle()
        page.setCovered(true)
        reader.changeLibraryDepth { it.cache.setLibraryCategory("albums", "leastPlayed", "all") }
        page.setCovered(false)
        advanceUntilIdle()
        assertEquals("leastPlayed", pubs.last.listOrder)
        assertEquals(listOf("z", "a"), pubs.ids())
    }

    @Test fun artistsAndPlaylistsUseTheirOwnDates() = readerTest { env ->
        val date = "2026-01-02T00:00:00Z"
        env.server.responseOverride = { request -> when (request.endpoint) {
            "getArtists" -> answer(""""artists":{"index":[{"artist":[{"id":"a","name":"A"},{"id":"z","name":"Z","dulcetNewest":"$date","dulcetPlays":2}]}]}""")
            "getPlaylists" -> answer(""""playlists":{"playlist":[{"id":"a","name":"A","changed":"$date"},{"id":"z","name":"Z","created":"$date"}]}""")
            else -> null
        } }
        val reader = env.reader()
        reader.connect()
        val artists = Publications(env.server)
        val playlists = Publications(env.server)
        reader.open(LibraryQuery.Artists(), artists)
        reader.open(LibraryQuery.MyPlaylists(), playlists)
        advanceUntilIdle()
        reader.changeLibraryDepth { it.cache.setLibraryCategory("artists", "recentlyAddedAscending", "all") }
        assertEquals(listOf("z", "a"), artists.ids())
        assertTrue("leastPlayed" in artists.last.orders && "lastPlayed" !in artists.last.orders)
        reader.changeLibraryDepth { it.cache.setLibraryCategory("playlists", "recentlyAdded", "all") }
        assertEquals(listOf("z", "a"), playlists.ids())
        reader.changeLibraryDepth { it.cache.setLibraryCategory("playlists", "recentlyUpdated", "all") }
        assertEquals(listOf("a", "z"), playlists.ids())
    }

    @Test fun songDatesComeFromVersionTwoEvenOnTheFirstOpen() = readerTest { env ->
        env.server.responseOverride = { request -> when (request.endpoint) {
            "getOpenSubsonicExtensions" -> answer(""""openSubsonicExtensions":[{"name":"dulcetSongSort","versions":[2]}]""")
            "search3" -> answer(""""searchResult3":{"song":[{"id":"z","title":"Z"},{"id":"a","title":"A"}]}""").copy(totalCount = 2)
            else -> null
        } }
        val reader = env.reader()
        reader.cache.setLibraryCategory("songs", "releaseDateAscending", "all")
        reader.connect()
        val pubs = Publications(env.server)
        reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()
        assertEquals("releaseDateAscending", env.server.log.single { it.endpoint == "search3" }.parameters["dulcetSort"])
        assertEquals(pubs.last.songsOrder?.shown, pubs.last.listOrder)
        assertEquals(listOf("z", "a"), pubs.ids())
    }

    @Test fun membershipRanksAndSongPlaysOrderAlbumsAndRefreshOnce() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val ids = listOf(albumId(2), albumId(1))
        ids.forEach { server.serverAdd("song", "$it-track-0") }
        val session = LibraryReaderSession(env.database.database, env.cache(), server, env.scope, formPost = false, foreground = false)
        val reader = session.reader
        reader.connect()
        session.myLibrary.refresh()
        fun albums() = session.myLibrary.snapshot(MyLibrarySort.Alphabetical).albums.map { it.record.rawId }
        reader.cache.setLibraryCategory("myLibrary.albums", "recentlyAddedAscending", "all")
        assertEquals(ids, albums())
        val song = reader.cache.track("${ids.first()}-track-0")!!.record!!
        reader.cache.writeEntities(CacheWriteStamp(reader.cache.issue(), env.clock.now, null), CacheEntitySource.ListPage,
            CacheEntities(tracks = listOf(song.copy(userState = song.userState.copy(playCount = 5)))))
        reader.cache.setLibraryCategory("myLibrary.albums", "mostPlayed", "all")
        val before = server.count("getAlbumList2")
        repeat(2) { assertEquals(ids, albums()) }
        advanceUntilIdle()
        assertEquals(before + 1, server.count("getAlbumList2"))
    }

    @Test fun aSubmittedPlayMovesThePlaylistAndCountsEachCreditOnce() = sessionTest { env ->
        val cache = env.cache()
        val credit = CacheCredit(CreditRole.Artist, "B", "b")
        cache.writeEntities(CacheWriteStamp(cache.issue(), env.clock.now, null), CacheEntitySource.ListPage,
            CacheEntities(artists = listOf(CacheArtistRecord("b", "B")), albums = listOf(CacheAlbumRecord("r", "R", listOf(credit))),
                tracks = listOf(CacheTrackRecord("t", "r", "T", credits = listOf(credit)))))
        env.server.base.playlists = listOf("a" to emptyList(), "z" to emptyList())
        val reader = env.session().reader
        reader.connect()
        cache.setLibraryCategory("playlists", "lastPlayed", "all")
        val pubs = Publications(env.server.base)
        reader.open(LibraryQuery.Playlists, pubs)
        advanceUntilIdle()
        val outbox = PersistentScrobbleOutbox(env.database.database) { env.clock.now }
        fun id(raw: String) = ProviderItemId(cache.serverId, raw)
        repeat(2) { outbox.persistSynchronously(RecordedPlaybackEvent.SubmittedPlay(id("t"), PlaybackWallClockTime(1), id("z"))) }
        advanceUntilIdle()
        assertEquals(listOf("z", "a"), pubs.ids())
        assertEquals(1L, cache.artist("b")?.record?.userState?.playCount)
        assertEquals(cache.track("t")?.userState?.played, cache.album("r")?.record?.userState?.played)
    }
}
