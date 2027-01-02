package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LibraryDepthTest {
    @Test fun existingFoldedCacheKeepsSortAndLetterWhileSearchIgnoresPunctuation() = withSeenCache { store, _ ->
        store.bind(binding)
        // Seed the previous writer's keys directly so a change to today's writer cannot mask a regression.
        store.driverForTest().execute(null, """
            INSERT INTO cache_track(server_id, raw_id, title, normalized_title, normalized_album_title, issue_seq, last_access_wall)
            VALUES ('${binding.serverId}', 'A''zo', 'A''zo', 'a''zo', '', 1, 1),
                   ('${binding.serverId}', 'Aba', 'Aba', 'aba', '', 1, 1),
                   ('${binding.serverId}', 'Zet/Quo', 'Zet/Quo', 'zet/quo', '', 1, 1)
        """.trimIndent(), 0)
        val rebound = store.bind(binding)
        assertEquals(listOf("A'zo", "Aba", "Zet/Quo"), rebound.localTracks().map { it.rawId })
        assertEquals("#", catalogIndexLetter("'Azo", false))
        assertEquals(listOf("A'zo"), SeenCacheSearch(rebound).search("azo").items.map { it.title })
        assertEquals(listOf("Zet/Quo"), SeenCacheSearch(rebound).search("zetquo").items.map { it.title })
    }

    private val binding = ReaderEnv.BINDING
    private fun stamp(cache: BoundSeenCache) = CacheWriteStamp(cache.issue(), cache.now(), null)
    private fun body(payload: String) = LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok",$payload}}""", "<redacted>")
    private fun track(id: String, count: Long = 0, starred: Boolean = false) = CacheTrackRecord(
        id, "album", id, credits = listOf(CacheCredit(CreditRole.Artist, "Artist One", "artist-1")),
        userState = CacheUserState(starred = starred, playCount = count),
    )

    @Test fun categoryPinsAndRecentSearchesSurviveRebindAndAreAccountScoped() = withSeenCache { store, _ ->
        val cache = store.bind(binding)
        cache.setLibraryCategory("myLibrary.albums", "releaseDate", "favorites")
        cache.setLibraryPin("album", "opaque:album", true)
        cache.setLibraryPin("song", "opaque:song", true)
        cache.recordSearch("  Café  ")
        val reopened = store.bind(binding).libraryDepthState()
        assertEquals("releaseDate", reopened.sort("mylibrary.albums"))
        assertEquals("favorites", reopened.filter("myLibrary.albums"))
        assertEquals(2, reopened.pinCount)
        assertEquals("track", reopened.pinKind(0))
        assertEquals("Café", reopened.recentSearch(0))
        val other = store.bind(binding.copy(serverId = "other")).libraryDepthState()
        assertEquals(0, other.pinCount)
        assertEquals("all", other.filter("albums"))
        val rebound = store.bind(binding.copy(username = "another")).libraryDepthState()
        assertEquals(0, rebound.pinCount)
        assertEquals(0, rebound.recentSearchCount)
    }

    @Test fun recentsDeduplicateBoundAndClearWithoutTouchingPins() = withSeenCache { store, _ ->
        val cache = store.bind(binding)
        repeat(15) { cache.recordSearch("Query $it") }
        cache.recordSearch(" QUERY 14 ")
        cache.recordSearch("  ")
        val state = cache.libraryDepthState()
        assertEquals(12, state.recentSearchCount)
        assertEquals("QUERY 14", state.recentSearch(0))
        assertEquals("Query 3", state.recentSearch(11))
        cache.setLibraryPin("playlist", "p", true)
        cache.clearRecentSearches()
        assertEquals(0, cache.libraryDepthState().recentSearchCount)
        assertEquals(1, cache.libraryDepthState().pinCount)
    }

    @Test fun whatWasOpenedFromSearchComesBackLatestFirstWithoutAskingTheServer() = readerTest { env ->
        val cache = env.store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(
            albums = listOf(CacheAlbumRecord("same", "Album")),
            artists = listOf(CacheArtistRecord("same", "Artist One")),
            tracks = (1..25).map { track("t$it") },
        ))
        val reader = env.reader()
        reader.setOnline(false)
        val opened = Publications(env.server)
        reader.open(LibraryQuery.RecentlySearched, opened)
        assertTrue(opened.last.items.isEmpty())
        fun open(kind: String, id: String) = reader.changeLibraryDepth { it.cache.recordSearched(kind, id) }
        fun rows() = opened.last.items.map { it::class.simpleName + ":" + it.rawId }
        open("album", "same"); open("artist", "same"); open("song", "t1")
        assertEquals(listOf("Track:t1", "Artist:same", "Album:same"), rows())
        open("album", "same")
        assertEquals(listOf("Album:same", "Track:t1", "Artist:same"), rows(), "opened again it moves up, and stands there once")

        cache.setLibraryPin("album", "same", true)
        (2..25).forEach { open("track", "t$it") }
        assertEquals(20, opened.last.items.size)
        assertEquals("Track:t25", rows().first())
        reader.changeLibraryDepth { it.cache.clearRecentSearches() }
        assertTrue(opened.last.items.isEmpty())
        assertEquals(1, cache.libraryDepthState().pinCount)
        assertTrue(env.server.log.isEmpty())
    }

    @Test fun whatTheServerNoLongerHasLeavesTheRecentlySearched() = readerTest { env ->
        val cache = env.store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(
            albums = listOf(CacheAlbumRecord("kept", "Kept"), CacheAlbumRecord("deleted", "Deleted")),
        ))
        cache.recordSearched("album", "kept")
        cache.recordSearched("album", "deleted")
        cache.recordSearched("album", "never seen here")
        assertTrue(cache.markAlbumNotFound(cache.issue(), "deleted"))
        val opened = Publications(env.server)
        env.reader().open(LibraryQuery.RecentlySearched, opened)
        assertEquals(listOf("kept"), opened.ids())
    }

    @Test fun releaseMetadataParsesPersistsAndEarlierReadCannotOverwriteIt() = withSeenCache { store, _ ->
        val cache = store.bind(binding)
        val parsed = parseReaderAlbumList(body(""""albumList2":{"album":[{"id":"new","name":"New","year":2026,"releaseTypes":["ep"],"originalReleaseDate":{"year":2026,"month":10,"day":16},"releaseDate":{"year":2026,"month":12,"day":4}}]}""").body).single()
        val old = stamp(cache)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(albums = listOf(parsed)))
        cache.writeEntities(old, CacheEntitySource.ListPage, CacheEntities(albums = listOf(parsed.copy(releaseTypes = listOf("album"), originalReleaseDate = "1990"))))
        val record = store.bind(binding).album("new")!!.record
        assertEquals(listOf("ep"), record.releaseTypes)
        assertEquals("2026-10-16", record.originalReleaseDate)
        assertEquals("2026-12-04", record.releaseDate)
        assertEquals("epsSingles", store.bind(binding).album("new")!!.toItem(null).discographyGroup)
    }

    @Test fun untypedDiscographyUsesSongCountFallbackWithoutOverridingServerTypes() = withSeenCache { store, _ ->
        val cache = store.bind(binding)
        val records = listOf(
            CacheAlbumRecord("single", "Single", songCount = 1),
            CacheAlbumRecord("ep", "EP", songCount = 6),
            CacheAlbumRecord("album", "Album", songCount = 7),
            CacheAlbumRecord("empty", "Empty", songCount = 0),
            CacheAlbumRecord("unknown", "Unknown"),
            CacheAlbumRecord("typed", "Typed", songCount = 1, releaseTypes = listOf("album")),
            CacheAlbumRecord("live", "Live", songCount = 1, releaseTypes = listOf("live")),
            CacheAlbumRecord("typed-ep", "Typed EP", songCount = 12, releaseTypes = listOf("ep")),
            CacheAlbumRecord("compilation", "Compilation", songCount = 1, releaseTypes = listOf("compilation")),
        )
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(albums = records))
        val groups = records.map { cache.album(it.rawId)!!.toItem(null).discographyGroup }
        assertEquals(
            listOf("epsSingles", "epsSingles", "albums", "albums", "albums", "albums", "albums", "epsSingles", "compilations"),
            groups,
        )
    }

    @Test fun discographyUsesDateThenYearAndGroupsCompilationAndGuestCredits() = withSeenCache { store, _ ->
        val cache = store.bind(binding)
        val records = listOf(
            CacheAlbumRecord("old", "Old", year = 2020),
            CacheAlbumRecord("new", "New", year = 2026, releaseTypes = listOf("album", "compilation")),
            CacheAlbumRecord("guest", "Guest", credits = listOf(CacheCredit(CreditRole.AlbumArtist, "Other", "other")), year = 2025),
        )
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(albums = records))
        val sorted = newestDiscography(records.map { cache.album(it.rawId)!!.toItem(null) }, "artist-1")
        assertEquals(listOf("new", "guest", "old"), sorted.map { it.rawId })
        assertEquals("compilations", (sorted[0] as LibraryItem.Album).discographyGroup)
        assertEquals("appearsOn", (sorted[1] as LibraryItem.Album).discographyGroup)
    }

    @Test fun downloadedAndPinnedWindowsResolveMetadataOfflineWithoutServerReads() = readerTest { env ->
        val cache = env.store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(
            albums = listOf(CacheAlbumRecord("album", "Album")),
            artists = listOf(CacheArtistRecord("artist-1", "Artist One")),
            tracks = listOf(track("complete"), track("not-downloaded")),
            playlists = listOf(CachePlaylistRecord("playlist", "Mix")),
        ))
        listOf("album" to "album", "artist" to "artist-1", "track" to "complete", "playlist" to "playlist").forEach { cache.setLibraryPin(it.first, it.second, true) }
        val downloaded = mutableSetOf("complete")
        val reader = env.reader(downloads = DownloadedTrackSource { downloaded })
        reader.setOnline(false)
        val downloads = Publications(env.server)
        reader.open(LibraryQuery.Downloaded, downloads)
        assertEquals(listOf("complete"), downloads.ids())
        assertEquals(LibraryPlayability.Downloaded, (downloads.last.items.single() as LibraryItem.Track).playability)
        val pins = Publications(env.server)
        reader.open(LibraryQuery.Pinned, pins)
        assertEquals(4, pins.last.items.size)
        downloaded.clear()
        reader.downloadsChanged()
        assertTrue(downloads.last.items.isEmpty())
        assertTrue(env.server.log.isEmpty())
    }

    @Test fun downloadedBrowsesByAlbumArtistAndPlaylistFromTheDownloadedSongsOnly() = readerTest { env ->
        val cache = env.store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(
            albums = listOf(
                CacheAlbumRecord("album", "Zebra", credits = listOf(CacheCredit(CreditRole.AlbumArtist, "Artist One", "artist-1"))),
                CacheAlbumRecord("other-album", "Apple", credits = listOf(CacheCredit(CreditRole.AlbumArtist, "Artist Two", "artist-2"))),
                CacheAlbumRecord("b-side", "B-Side", credits = listOf(CacheCredit(CreditRole.AlbumArtist, "Artist Two", "artist-2"))),
                CacheAlbumRecord("third-album", "Streamed Only", credits = listOf(CacheCredit(CreditRole.AlbumArtist, "Artist Two", "artist-2"))),
            ),
            // Artist One's own row was never read: Downloaded still lists it by its credit.
            artists = listOf(CacheArtistRecord("artist-2", "Artist Two", albumCount = 79)),
            tracks = listOf(
                track("kept"),
                CacheTrackRecord("also-kept", "other-album", "Second Artist"),
                CacheTrackRecord("also-kept-two", "other-album", "Same Release"),
                CacheTrackRecord("another-release", "b-side", "Other Release"),
                CacheTrackRecord("streamed", "third-album", "Streamed"),
            ),
            playlists = listOf(CachePlaylistRecord("mix", "Mix"), CachePlaylistRecord("unwanted", "Unwanted")),
        ))
        val reader = env.reader(downloads = object : DownloadedTrackSource {
            override fun downloadedTrackRawIds(serverId: String) = setOf("kept", "also-kept", "also-kept-two", "another-release")
            override fun downloadedPlaylistRawIds(serverId: String) = listOf("mix")
            override fun trackSets(serverId: String) = downloadedTrackRawIds(serverId).let {
                DownloadedTrackSets(it, it, newestFirst = listOf("another-release", "also-kept", "kept", "also-kept-two"))
            }
        })
        reader.setOnline(false)
        fun open(query: LibraryQuery) = Publications(env.server).also { reader.open(query, it) }
        assertEquals(listOf("other-album", "b-side", "album"), open(LibraryQuery.DownloadedAlbums).ids(), "an album with no downloaded song is not listed")
        assertEquals(listOf("b-side", "other-album", "album"), open(LibraryQuery.DownloadedAlbumsRecent).ids(), "by its latest download")
        val artists = open(LibraryQuery.DownloadedArtists)
        assertEquals(listOf("artist-1", "artist-2"), artists.ids())
        val rows = artists.last.items.filterIsInstance<LibraryItem.Artist>()
        assertEquals("Artist One", rows.first().name)
        assertEquals(listOf(1, 2), rows.map { it.albumCount })
        assertEquals(listOf("mix"), open(LibraryQuery.DownloadedPlaylists).ids())
        assertTrue(env.server.log.isEmpty())
    }

    @Test fun userPinProtectsAlbumFromEvictionUntilRemoved() = withSeenCache(SeenCacheCeilings(1, 10, 10, 10)) { store, _ ->
        val cache = store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(albums = listOf(CacheAlbumRecord("kept", "Kept"))))
        cache.setLibraryPin("album", "kept", true)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(albums = listOf(CacheAlbumRecord("evict", "Evict"))))
        cache.evictIfNeeded()
        assertNotNull(cache.album("kept"))
        assertEquals(null, cache.album("evict"))
        cache.setLibraryPin("album", "kept", false)
        assertEquals(0, cache.libraryDepthState().pinCount)
    }

    @Test fun topSongsUsesServerAnswerAndOwnPlaysFallbackOnRefusal() = readerTest { env ->
        val cache = env.store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(artists = listOf(CacheArtistRecord("artist-1", "Artist One")), tracks = listOf(track("played", 7), track("starred", 0, true), track("untouched"))))
        env.server.responseOverride = { request -> if (request.endpoint == "getTopSongs") LibraryEndpointResponse(500, "unavailable", "<redacted>") else null }
        val reader = env.reader()
        val fallback = Publications(env.server)
        reader.open(LibraryQuery.ArtistTopSongs("artist-1"), fallback)
        advanceUntilIdle()
        assertEquals(listOf("played", "starred"), fallback.ids())
        assertIs<LibraryFreshness.Cached>(fallback.last.freshness)
        env.server.responseOverride = { request -> if (request.endpoint == "getTopSongs") body(""""topSongs":{"song":[{"id":"server-top","title":"Top","artist":"Artist One","artistId":"artist-1"}]}""") else null }
        val top = Publications(env.server)
        reader.open(LibraryQuery.ArtistTopSongs("artist-1"), top)
        advanceUntilIdle()
        assertEquals(listOf("server-top"), top.ids())
        assertEquals("Artist One", env.server.log.last { it.endpoint == "getTopSongs" }.parameters["artist"])
        val again = Publications(env.server)
        reader.open(LibraryQuery.ArtistTopSongs("artist-1"), again)
        advanceUntilIdle()
        assertTrue(again.all.all { it.publication.items.map { item -> item.rawId } == listOf("server-top") }, "a page opened again never shows the songs played here instead")
    }

    /**
     * An artist page opened from an album or search starts Top Songs before the artist's own read
     * has put the artist's row in the cache. Top Songs must still ask the server, not settle on
     * the device's own-plays fallback (empty for an artist never played) for the life of the page.
     */
    @Test fun topSongsReadsTheArtistWhenItsRowIsNotCachedYet() = readerTest { env ->
        env.server.responseOverride = { request ->
            when (request.endpoint) {
                "getArtist" -> body(""""artist":{"id":"artist-1","name":"Artist One","albumCount":1,"album":[]}""")
                "getTopSongs" -> body(""""topSongs":{"song":[{"id":"server-top","title":"Top","artist":"Artist One","artistId":"artist-1"}]}""")
                else -> null
            }
        }
        val reader = env.reader()
        val top = Publications(env.server)
        reader.open(LibraryQuery.ArtistTopSongs("artist-1"), top)
        advanceUntilIdle()
        assertEquals(listOf("server-top"), top.ids(), env.server.log.toString())
        assertEquals("Artist One", env.server.log.single { it.endpoint == "getTopSongs" }.parameters["artist"])
    }

    @Test fun songsPagesUseSongOffsetAndRetainGuardedWindowCoverage() = readerTest { env ->
        env.server.responseOverride = { request -> if (request.endpoint == "search3") {
            val offset = request.parameters.getValue("songOffset").toInt()
            val count = request.parameters.getValue("songCount").toInt()
            body(""""searchResult3":{"song":[${(0 until 5).drop(offset).take(count).joinToString(",") { """{"id":"song-$it","title":"Song $it"}""" }}]}""")
        } else null }
        val reader = env.reader(config = LibraryReaderConfig(pageSize = 2), dulcetServer = true)
        reader.connect()
        val pubs = Publications(env.server)
        val window = reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()
        repeat(3) { window.setViewport(pubs.last.items.lastIndex, pubs.last.items.lastIndex); window.loadMore(); advanceUntilIdle() }
        assertEquals(5, pubs.last.items.size, env.server.log.toString() + " publications=" + pubs.all.map { it.publication.items.map { it.rawId } })
        assertEquals(LibraryCoverage.Complete, pubs.last.coverage)
        val requests = env.server.log.filter { it.endpoint == "search3" }
        assertTrue(requests.size >= 3)
        assertEquals(listOf("0", "2", "4"), requests.take(3).map { it.parameters["songOffset"] })
        assertTrue(requests.all { it.parameters["query"] == "" && it.parameters["artistCount"] == "0" && "offset" !in it.parameters })
    }

    @Test fun unsupportedSongEnumerationFallsBackToSeenWithExplicitFailureScope() = readerTest { env ->
        val cache = env.store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(tracks = listOf(track("seen"))))
        env.server.responseOverride = { request -> if (request.endpoint == "search3") LibraryEndpointResponse(500, "unsupported", "<redacted>") else null }
        val reader = env.reader()
        reader.connect()
        val pubs = Publications(env.server)
        reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()
        assertEquals(listOf("seen"), pubs.ids())
        assertEquals(LibraryCoverage.Open, pubs.last.coverage)
        assertIs<LibraryCachedReason.Failed>(assertIs<LibraryFreshness.Cached>(pubs.last.freshness).reason)
    }

    @Test fun shuffleRequestsBoundedRandomServerSelectionWithoutEnumeratingSongs() = readerTest { env ->
        env.server.responseOverride = { request -> if (request.endpoint == "getRandomSongs") body(""""randomSongs":{"song":[{"id":"random","title":"Random"}]}""") else null }
        val reader = env.reader()
        reader.connect()
        val pubs = Publications(env.server)
        reader.open(LibraryQuery.ShuffleSongs, pubs)
        advanceUntilIdle()
        assertEquals(listOf("random"), pubs.ids())
        assertEquals("500", env.server.log.single { it.endpoint == "getRandomSongs" }.parameters["size"])
        assertFalse(env.server.log.any { it.endpoint in setOf("search3", "getAlbumList2", "getAlbum") })
    }

    @Test fun categoryPolicyAppliesFavoritesDownloadedAndDescendingTitles() = readerTest { env ->
        val cache = env.store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(tracks = listOf(track("A", 2, true), track("Z", 4))))
        val reader = env.reader(downloads = DownloadedTrackSource { setOf("Z") })
        val items = cache.localTracks().map { it.toItem(null, reader.trackPlayability(it.rawId, setOf("Z"))) }
        cache.setLibraryCategory("songs", "titleDescending", "all")
        assertEquals(listOf("Z", "A"), reader.applyCategory(items, "songs").map { it.rawId })
        cache.setLibraryCategory("songs", "title", "favorites")
        assertEquals(listOf("A"), reader.applyCategory(items, "songs").map { it.rawId })
        cache.setLibraryCategory("songs", "title", "downloaded")
        assertEquals(listOf("Z"), reader.applyCategory(items, "songs").map { it.rawId })
        assertEquals("title", cache.libraryDepthState().sort("artists"))
    }
    @Test fun localCollectionChangesNotifyMyLibraryObserversWithoutServerReads() = readerTest { env ->
        val database = com.legitimateapps.dulcet.database.DulcetDatabase(env.driver)
        val localScope = CoroutineScope(coroutineContext + SupervisorJob())
        val session = LibraryReaderSession(database, env.store.bind(binding), env.server, localScope,
            formPost = false, foreground = false)
        var notices = 0
        session.myLibrary.addChangeListener { notices++ }
        session.reader.setOnline(false)
        assertEquals(1, notices, "going offline republishes My Library once (§28, 2026-11-26)")
        session.reader.downloadsChanged()
        assertEquals(2, notices, "a download change offline notifies once more")
        assertTrue(env.server.log.isEmpty())
        localScope.cancel()
    }

    @Test fun eachShuffleActionRequestsNewServerSelectionEvenWithinFreshnessInterval() = readerTest { env ->
        var sequence = 0
        env.server.responseOverride = { request -> if (request.endpoint == "getRandomSongs") {
            sequence++
            body("\"randomSongs\":{\"song\":[{\"id\":\"random-$sequence\",\"title\":\"Random\"}]}")
        } else null }
        val reader = env.reader()
        reader.connect()
        val first = Publications(env.server)
        reader.open(LibraryQuery.ShuffleSongs, first)
        advanceUntilIdle()
        val second = Publications(env.server)
        reader.open(LibraryQuery.ShuffleSongs, second)
        assertEquals(LibraryCachedReason.Revalidating, assertIs<LibraryFreshness.Cached>(second.last.freshness).reason)
        advanceUntilIdle()
        assertEquals(listOf("random-2"), second.ids())
        assertEquals(2, env.server.count("getRandomSongs"))
    }

    @Test fun withoutAConnectionAnArtistOrGenreNeverOpenedStandsWithWhatOtherPagesBrought() = readerTest { env ->
        val cache = env.store.bind(binding)
        val one = CacheCredit(CreditRole.AlbumArtist, "Artist One", "artist-1")
        val two = CacheCredit(CreditRole.AlbumArtist, "Artist Two", "artist-2")
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(albums = listOf(
            CacheAlbumRecord("old", "Old", listOf(one), year = 1999),
            CacheAlbumRecord("new", "New", listOf(one), year = 2020),
            CacheAlbumRecord("joint", "Joint", listOf(two, one), year = 2010),
            CacheAlbumRecord("other", "Other", listOf(two), year = 2015),
        ), tracks = listOf(track("song").copy(genre = "Jazz"), track("else").copy(genre = "Folk"))))
        val reader = env.reader()
        reader.setOnline(false)
        val page = Publications(env.server)
        reader.open(LibraryQuery.Artist("artist-1"), page)
        assertEquals("Artist One", assertIs<LibraryItem.Artist>(page.last.header).name)
        assertEquals(listOf("new", "joint", "old"), page.ids())
        assertEquals(LibraryCoverage.Open, page.last.coverage, "the server may have more of them")
        val artists = Publications(env.server)
        reader.open(LibraryQuery.Artists(), artists)
        assertEquals(listOf("artist-1", "artist-2"), artists.ids())
        val genre = Publications(env.server)
        reader.open(LibraryQuery.SongsByGenre("jazz"), genre)
        assertEquals(listOf("song"), genre.ids())
        assertTrue(env.server.log.isEmpty())
    }

    @Test fun downloadedAlbumAndArtistFilterUsesKnownTrackRelationshipsWithoutAlbumDetailRead() = readerTest { env ->
        val cache = env.store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(
            albums = listOf(CacheAlbumRecord("album", "Album"), CacheAlbumRecord("other", "Other")),
            artists = listOf(CacheArtistRecord("artist-1", "Artist One")),
            tracks = listOf(track("complete")),
        ))
        val reader = env.reader(downloads = DownloadedTrackSource { setOf("complete") })
        cache.setLibraryCategory("albums", "title", "downloaded")
        cache.setLibraryCategory("artists", "title", "downloaded")
        assertEquals(listOf("album"), reader.applyCategory(cache.localAlbums().map { it.toItem(null) }, "albums").map { it.rawId })
        assertEquals(listOf("artist-1"), reader.applyCategory(cache.localArtists().map { it.toItem(null) }, "artists").map { it.rawId })
        reader.setOnline(false)
        val pubs = Publications(env.server)
        reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName), pubs)
        assertEquals(listOf("album"), pubs.ids())
        assertTrue(env.server.log.isEmpty())
    }

    /** The menu says Title before anyone has chosen, and `getPlaylists` promises no order. */
    @Test fun playlistsAreInTheOrderTheMenuNamesFromTheStart() = readerTest { env ->
        env.server.playlists = listOf("Sunday Morning", "night drive", "Focus", "Favorites", "#1 Hits").map { it to emptyList() }
        val reader = env.reader()
        reader.connect()
        assertEquals("title", reader.libraryDepthState().sort("playlists"))
        val pubs = Publications(env.server)
        reader.open(LibraryQuery.PlaylistsPage, pubs)
        advanceUntilIdle()
        val byTitle = listOf("Favorites", "Focus", "night drive", "Sunday Morning", "#1 Hits")
        assertEquals(byTitle, pubs.ids())
        assertEquals(LibraryCoverage.Complete, pubs.last.coverage)

        fun choose(sort: String, filter: String = "all"): List<String> {
            reader.changeLibraryDepth { it.cache.setLibraryCategory("playlists", sort, filter) }
            return pubs.ids()
        }
        val sent = env.server.log.size
        assertEquals(byTitle.reversed(), choose("titleDescending"))
        assertEquals(byTitle, choose("title"))
        assertEquals(listOf("Favorites", "Focus"), choose("title", "f"))
        // A name, not the favorites filter of the other lists.
        assertEquals(listOf("Favorites"), choose("title", "favorites"))
        assertEquals(listOf("Focus"), choose("title", "text:focus"))
        assertEquals(byTitle, choose("title"))
        assertEquals(sent, env.server.log.size, "the list is whole, so another order needs no request")
        reader.setOnline(false)
        assertEquals(byTitle, pubs.ids())
    }

    /** The sidebar, Add to Playlist, Siri and CarPlay read the list the page filters (§18.6). */
    @Test fun whatIsTypedOnAllPlaylistsHidesNothingElsewhere() = readerTest { env ->
        env.server.playlists = listOf("Sunday Morning", "night drive", "Focus").map { it to emptyList() }
        val reader = env.reader()
        reader.connect()
        val page = Publications(env.server)
        val elsewhere = Publications(env.server)
        reader.open(LibraryQuery.PlaylistsPage, page)
        reader.open(LibraryQuery.Playlists, elsewhere)
        advanceUntilIdle()

        reader.changeLibraryDepth { it.cache.setLibraryCategory("playlists", "titleDescending", "focus") }
        assertEquals(listOf("Focus"), page.ids())
        assertEquals(listOf("Sunday Morning", "night drive", "Focus"), elsewhere.ids(), "the order, not the filter")
        val opened = Publications(env.server)
        reader.open(LibraryQuery.Playlists, opened)
        advanceUntilIdle()
        assertEquals(elsewhere.ids(), opened.ids())

        // One server list: a re-read asked for either reaches both.
        env.server.playlists = listOf("Focus", "Focus Two", "Winter").map { it to emptyList() }
        reader.rereadList(LibraryQuery.Playlists)
        advanceUntilIdle()
        assertEquals(listOf("Focus Two", "Focus"), page.ids())
        assertEquals(listOf("Winter", "Focus Two", "Focus"), elsewhere.ids())
        reader.setOnline(false)
        assertEquals(listOf("Winter", "Focus Two", "Focus"), elsewhere.ids())
    }

    @Test fun explicitLoadMoreTraversesHiddenPagesWithoutAutomaticCatalogWalk() = readerTest { env ->
        env.server.responseOverride = { request -> if (request.endpoint == "search3") {
            val offset = request.parameters.getValue("songOffset").toInt()
            val count = request.parameters.getValue("songCount").toInt()
            body("\"searchResult3\":{\"song\":[" + (0 until 6).drop(offset).take(count).joinToString(",") {
                val title = if (it == 4) "Needle" else "Other $it"
                "{\"id\":\"song-$it\",\"title\":\"$title\"}"
            } + "]}")
        } else null }
        // One song more than a list read whole may have (§16.9): two requests find that out.
        val reader = env.reader(config = LibraryReaderConfig(pageSize = 2, wholeSongsLimit = 5), dulcetServer = true)
        reader.cache.setLibraryCategory("songs", "title", "text:Needle")
        reader.connect()
        val pubs = Publications(env.server)
        val window = reader.open(LibraryQuery.Songs(), pubs)
        advanceUntilIdle()
        assertTrue(pubs.last.items.isEmpty())
        assertEquals(3, env.server.count("search3"))
        window.loadMore()
        advanceUntilIdle()
        assertTrue(pubs.last.items.isEmpty())
        assertEquals(4, env.server.count("search3"))
        window.loadMore()
        advanceUntilIdle()
        assertEquals(listOf("song-4"), pubs.ids())
        assertEquals(5, env.server.count("search3"))
        assertEquals(listOf("0", "5", "0", "2", "4"), env.server.log.filter { it.endpoint == "search3" }.map { it.parameters["songOffset"] })
    }

    @Test fun myLibraryCategoryUsesTitleDefaultAndExplicitRecentKeepsMembershipOrder() = readerTest { env ->
        val reader = env.reader()
        val items = listOf(track("Zulu"), track("Alpha"))
        fun sorted(fallback: String = "title") = reader.applyMyLibraryCategory(
            items, "myLibrary.songs", { it.title }, false, { it.rawId }, { if (it.rawId == "Zulu") 2L else 1L }, fallback,
        ) { LibraryItem.Track(it.rawId, it.title, it.albumRawId, it.albumTitle, null, null, null, null, null, null, null, false, null, 0, LibraryPlayability.Downloaded, false) }
        assertEquals("title", reader.cache.libraryDepthState().sort("myLibrary.songs"))
        assertEquals(listOf("Alpha", "Zulu"), sorted().map { it.rawId })
        assertEquals(listOf("Zulu", "Alpha"), sorted("recentlyAdded").map { it.rawId })
        reader.cache.setLibraryCategory("myLibrary.songs", "title", "all")
        assertEquals(listOf("Alpha", "Zulu"), sorted("recentlyAdded").map { it.rawId })
    }

    @Test fun queuedWriteFailureRemainsVisibleAcrossReadsUntilSuccessfulWrite() = readerTest { env ->
        val reader = env.reader()
        reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", "artist", "all") }
        reader.changeLibraryDepth { error("private storage failure details") }
        repeat(2) {
            val state = reader.libraryDepthState()
            assertEquals("internalFailure", state.errorKind)
            assertEquals("artist", state.sort("songs"))
        }
        reader.changeLibraryDepth { it.cache.setLibraryCategory("songs", "title", "all") }
        assertEquals(null, reader.libraryDepthState().errorKind)
        assertEquals("title", reader.libraryDepthState().sort("songs"))
    }

    @Test fun artistTopSongsClearsFailureAndStopsRetryingAfterRetrySucceeds() = readerTest { env ->
        val cache = env.store.bind(binding)
        cache.writeEntities(stamp(cache), CacheEntitySource.Detail, CacheEntities(artists = listOf(CacheArtistRecord("artist-1", "Artist One"))))
        var topSongsCalls = 0
        env.server.responseOverride = { request ->
            if (request.endpoint == "getTopSongs") {
                topSongsCalls += 1
                if (topSongsCalls == 1) LibraryEndpointResponse(502, "", "<redacted>")
                else body(""""topSongs":{"song":[{"id":"top-1","title":"Top One"}]}""")
            } else null
        }
        val reader = env.reader(config = LibraryReaderConfig(monotonic = testScheduler.timeSource))
        reader.setForeground(true)
        reader.connect()
        val pubs = Publications(env.server)
        val handle = reader.open(LibraryQuery.ArtistTopSongs("artist-1"), pubs)
        runCurrent()
        assertIs<LibraryCachedReason.Failed>(assertIs<LibraryFreshness.Cached>(pubs.last.freshness).reason)

        advanceTimeBy(LibraryReaderConfig().reconnectRetryInitialMillis + 1)
        runCurrent()
        assertEquals(listOf("top-1"), pubs.ids())
        assertIs<LibraryFreshness.Live>(pubs.last.freshness)
        assertEquals(2, topSongsCalls)

        advanceTimeBy(LibraryReaderConfig().reconnectRetryMaxMillis * 2)
        runCurrent()
        assertEquals(2, topSongsCalls, "a successful retry must not keep polling getTopSongs")
        handle.close()
        reader.setForeground(false)
    }

}
