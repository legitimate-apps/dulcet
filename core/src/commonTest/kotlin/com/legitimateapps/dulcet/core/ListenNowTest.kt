package com.legitimateapps.dulcet.core

import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ListenNowTest {
    private fun envelope(content: String) = LibraryEndpointResponse(200,
        """{"subsonic-response":{"status":"ok",$content}}""", "https://music.example/<redacted>")

    @Test fun advertisedHomeIsUsedAndCachedBeforeAnyRelaunchRequest() = readerTest { env ->
        val log = mutableListOf<String>()
        val wire = LibraryEndpointTransport { endpoint, parameters ->
            log += endpoint
            when (endpoint) {
                "getOpenSubsonicExtensions" -> envelope(""""openSubsonicExtensions":[{"name":"dulcetHome","versions":[1]}]""")
                "getDulcetHome" -> envelope(""""dulcetHome":{"album":[{"id":"opaque-album","name":"Imported favourite"}],"song":[]}""")
                else -> env.server.request(endpoint, parameters)
            }
        }
        val reader = env.reader(transport = wire)
        reader.connect()
        val pubs = Publications(env.server)
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.Recent), pubs)
        advanceUntilIdle()
        assertEquals(listOf("opaque-album"), pubs.ids())
        assertEquals(LibraryFreshness.Live, pubs.last.freshness)
        assertEquals(1, log.count { it == "getOpenSubsonicExtensions" })
        assertEquals(1, log.count { it == "getDulcetHome" })
        reader.setOnline(false)
        val restored = env.reader(transport = wire)
        restored.setOnline(false)
        val before = log.size
        val cached = Publications(env.server)
        restored.open(LibraryQuery.ListenNow(ListenNowShelf.Recent), cached)
        assertEquals(listOf("opaque-album"), cached.ids())
        assertIs<LibraryFreshness.Cached>(cached.last.freshness)
        advanceUntilIdle()
        assertEquals(before, log.size)
        assertTrue(env.uncaught.isEmpty())
    }

    /** New opens every shelf at once on a session that has read nothing yet: one catalog reading serves them all. */
    @Test fun shelvesOpenedTogetherShareOneCatalogReading() = readerTest { env ->
        val log = mutableListOf<String>()
        val wire = LibraryEndpointTransport { endpoint, parameters ->
            log += endpoint
            kotlinx.coroutines.delay(200)
            when (endpoint) {
                "getOpenSubsonicExtensions" -> envelope(""""openSubsonicExtensions":[{"name":"dulcetHome","versions":[1,2]}]""")
                "getDulcetHome" -> envelope(""""dulcetHome":{"album":[{"id":"album","name":"Album"}]}""")
                else -> env.server.request(endpoint, parameters)
            }
        }
        val reader = env.reader(transport = wire)
        val shelves = ListenNowShelf.entries.take(8).map { shelf ->
            Publications(env.server).also { reader.open(LibraryQuery.ListenNow(shelf), it) }
        }
        advanceUntilIdle()
        assertTrue(shelves.all { it.last.freshness == LibraryFreshness.Live })
        assertEquals(1, log.count { it == "getMusicFolders" })
        val firstShelf = log.indexOf("getDulcetHome")
        assertTrue(log.take(firstShelf).count { it == "getScanStatus" } <= 2, log.toString())
        assertTrue(env.uncaught.isEmpty())
    }

    @Test fun plainServerUsesOnlyRestAndNeverCallsRandomAPersonalMix() = readerTest { env ->
        val log = mutableListOf<String>()
        val wire = LibraryEndpointTransport { endpoint, parameters ->
            log += endpoint
            when (endpoint) {
                "getOpenSubsonicExtensions" -> envelope(""""openSubsonicExtensions":[]""")
                "ping" -> envelope("\"version\":\"1.16.1\"")
                else -> env.server.request(endpoint, parameters)
            }
        }
        val reader = env.reader(transport = wire)
        reader.connect()
        val recent = Publications(env.server)
        val mix = Publications(env.server)
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.Recent), recent)
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.DailyMix), mix)
        advanceUntilIdle()
        assertEquals(20, recent.last.items.size)
        assertTrue(mix.last.items.isEmpty())
        assertEquals(LibraryFreshness.Live, mix.last.freshness)
        assertFalse("getDulcetHome" in log)
        assertEquals(1, log.count { it == "getOpenSubsonicExtensions" })
        assertTrue(env.uncaught.isEmpty())
    }

    @Test fun discoveryFailureRetainsCachedHomeAndDoesNotInventFallback() = readerTest { env ->
        var failed = false
        var fallback = 0
        val wire = LibraryEndpointTransport { endpoint, parameters ->
            when (endpoint) {
                "getOpenSubsonicExtensions" -> if(failed) envelope(""""error":{"code":40}""").copy(body = """{"subsonic-response":{"status":"failed","error":{"code":40}}}""")
                    else envelope(""""openSubsonicExtensions":[{"name":"dulcetHome","versions":[1]}]""")
                "getDulcetHome" -> envelope(""""dulcetHome":{"song":[{"id":"song","title":"Favourite","duration":120}]}""")
                "getAlbumList2" -> { fallback++; env.server.request(endpoint, parameters) }
                else -> env.server.request(endpoint, parameters)
            }
        }
        val reader = env.reader(transport=wire); reader.connect()
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.Favourites)) { }
        advanceUntilIdle(); reader.setOnline(false); failed = true
        val next = env.reader(transport=wire); next.connect()
        val pubs = Publications(env.server)
        next.open(LibraryQuery.ListenNow(ListenNowShelf.Favourites), pubs)
        advanceUntilIdle()
        assertEquals(listOf("song"), pubs.ids())
        assertIs<LibraryFreshness.Cached>(pubs.last.freshness)
        assertEquals(0, fallback)
        assertTrue(env.uncaught.isEmpty())
    }
    @Test fun playlistHomeItemsKeepTheirCollectionIdentityInTheSharedCache() = readerTest { env ->
        val wire = LibraryEndpointTransport { endpoint, parameters ->
            when(endpoint) {
                "getOpenSubsonicExtensions" -> envelope(""""openSubsonicExtensions":[{"name":"dulcetHome","versions":[1]}]""")
                "getDulcetHome" -> envelope(""""dulcetHome":{"playlist":[{"id":"playlist-1","name":"Last night's mix","songCount":8}]}""")
                else -> env.server.request(endpoint,parameters)
            }
        }
        val reader=env.reader(transport=wire); reader.connect()
        val pubs=Publications(env.server)
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.RecentPlaylists),pubs)
        advanceUntilIdle()
        assertEquals(listOf("playlist-1"),pubs.ids())
        assertEquals(LibraryFreshness.Live,pubs.last.freshness)
        assertTrue(env.uncaught.isEmpty())
    }

    @Test fun selectedSongAndArtistSeedTheirOwnStationsWithoutSharingCache() = readerTest { env ->
        val requested=mutableListOf<Pair<String,Map<String,String>>>()
        val wire=LibraryEndpointTransport { endpoint, parameters ->
            requested += endpoint to parameters
            when(endpoint) {
                "getOpenSubsonicExtensions" -> envelope(""""openSubsonicExtensions":[]""")
                "getSimilarSongs2" -> {
                    val seed=parameters.getValue("id")
                    envelope(""""similarSongs2":{"song":[{"id":"neighbour-of-$seed","title":"Neighbour of $seed","duration":120}]}""")
                }
                "ping" -> envelope("\"version\":\"1.16.1\"")
                else -> env.server.request(endpoint,parameters)
            }
        }
        val reader=env.reader(transport=wire); reader.connect()
        val songPubs=Publications(env.server)
        val artistPubs=Publications(env.server)
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.ArtistStation,seedRawId="song-seed"),songPubs)
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.ArtistStation,seedRawId="artist-seed"),artistPubs)
        advanceUntilIdle()
        assertEquals(listOf("song-seed","artist-seed"),requested.filter { it.first=="getSimilarSongs2" }.map { it.second["id"] })
        assertEquals(listOf("neighbour-of-song-seed"),songPubs.ids())
        assertEquals(listOf("neighbour-of-artist-seed"),artistPubs.ids())
        assertTrue(requested.none { it.first=="getAlbumList2" || it.first=="getAlbum" })
        assertTrue(env.uncaught.isEmpty())
    }

    @Test fun unsupportedSeededSimilarSongsStayEmptyAndLive() = readerTest { env ->
        val failures=mapOf(
            "missing" to LibraryEndpointResponse(200,"""{"subsonic-response":{"status":"failed","error":{"code":70}}}""", "https://music.example/<redacted>"),
            "not-found" to LibraryEndpointResponse(404,"not found", "https://music.example/<redacted>"),
            "not-implemented" to LibraryEndpointResponse(501,"not implemented", "https://music.example/<redacted>"),
        )
        val wire=LibraryEndpointTransport { endpoint, parameters ->
            when(endpoint) {
                "getOpenSubsonicExtensions" -> envelope(""""openSubsonicExtensions":[]""")
                "getSimilarSongs2" -> failures.getValue(parameters.getValue("id"))
                "ping" -> envelope("\"version\":\"1.16.1\"")
                else -> env.server.request(endpoint,parameters)
            }
        }
        val reader=env.reader(transport=wire); reader.connect()
        for(seed in failures.keys) {
            val pubs=Publications(env.server)
            reader.open(LibraryQuery.ListenNow(ListenNowShelf.ArtistStation,seedRawId=seed),pubs)
            advanceUntilIdle()
            assertTrue(pubs.last.items.isEmpty(),seed)
            assertEquals(LibraryFreshness.Live,pubs.last.freshness,seed)
        }
        assertTrue(env.uncaught.isEmpty())
    }

    @Test fun aPlainServerStationUsesARealRecentAlbumAndHonoursMissingSimilarSongs() = readerTest { env ->
        val requested=mutableListOf<Pair<String,Map<String,String>>>()
        val wire=LibraryEndpointTransport { endpoint, parameters ->
            requested += endpoint to parameters
            when(endpoint) {
                "getOpenSubsonicExtensions" -> envelope(""""openSubsonicExtensions":[]""")
                "getAlbumList2" -> envelope(""""albumList2":{"album":[{"id":"recent-album","name":"Recent"}]}""")
                "getAlbum" -> envelope(""""album":{"id":"recent-album","name":"Recent","song":[{"id":"recent-song","title":"Representative song"}]}""")
                "getSimilarSongs2" -> LibraryEndpointResponse(200,"""{"subsonic-response":{"status":"failed","error":{"code":70}}}""", "https://music.example/<redacted>")
                "ping" -> envelope("\"version\":\"1.16.1\"")
                else -> env.server.request(endpoint,parameters)
            }
        }
        val reader=env.reader(transport=wire); reader.connect()
        val pubs=Publications(env.server)
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.ArtistStation),pubs)
        advanceUntilIdle()
        assertEquals("recent-song",requested.single { it.first=="getSimilarSongs2" }.second["id"])
        assertTrue(pubs.last.items.isEmpty())
        assertEquals(LibraryFreshness.Live,pubs.last.freshness)
        assertTrue(env.uncaught.isEmpty())
    }

    private val versionTwo = ListenNowShelf.entries.filter { it.minimumVersion == 2 }

    @Test fun aVersionTwoShelfIsAskedForOnlyWhereVersionTwoIsAdvertised() {
        for (advertised in listOf("[]", """[{"name":"dulcetHome","versions":[1]}]""", """[{"name":"dulcetHome","versions":[1,2]}]""")) readerTest { env ->
            val asked = mutableListOf<String>()
            val wire = LibraryEndpointTransport { endpoint, parameters ->
                when (endpoint) {
                    "getOpenSubsonicExtensions" -> envelope("\"openSubsonicExtensions\":$advertised")
                    "getDulcetHome" -> {
                        asked += parameters.getValue("shelf")
                        envelope(""""dulcetHome":{"album":[{"id":"a","name":"A"}]}""")
                    }
                    "ping" -> envelope("\"version\":\"1.16.1\"")
                    else -> env.server.request(endpoint, parameters)
                }
            }
            val reader = env.reader(transport = wire); reader.connect()
            val offered = "2" in advertised
            val publications = versionTwo.associateWith { shelf ->
                Publications(env.server).also { reader.open(LibraryQuery.ListenNow(shelf), it) }
            }
            advanceUntilIdle()
            assertEquals(if (offered) versionTwo.map { it.wireName }.toSet() else emptySet(), asked.toSet(), advertised)
            for ((shelf, pubs) in publications) {
                assertEquals(if (offered) listOf("a") else emptyList(), pubs.ids(), "$shelf $advertised")
                assertEquals(LibraryFreshness.Live, pubs.last.freshness, "$shelf $advertised")
            }
            assertTrue(env.uncaught.isEmpty())
        }
    }

    /** A shelf that emptied, or that the server no longer knows, must not keep its old albums on screen. */
    @Test fun anEmptiedOrUnknownShelfReplacesItsCachedAnswer() {
        for (later in listOf(envelope(""""dulcetHome":{"album":[]}"""), LibraryEndpointResponse(200,
            """{"subsonic-response":{"status":"failed","error":{"code":70}}}""", "https://music.example/<redacted>"))) readerTest { env ->
            var answer = envelope(""""dulcetHome":{"album":[{"id":"carols","name":"Carols"}]}""")
            val wire = LibraryEndpointTransport { endpoint, parameters ->
                when (endpoint) {
                    "getOpenSubsonicExtensions" -> envelope(""""openSubsonicExtensions":[{"name":"dulcetHome","versions":[1,2]}]""")
                    "getDulcetHome" -> answer
                    "ping" -> envelope("\"version\":\"1.16.1\"")
                    else -> env.server.request(endpoint, parameters)
                }
            }
            val first = env.reader(transport = wire); first.connect()
            val before = Publications(env.server)
            first.open(LibraryQuery.ListenNow(ListenNowShelf.Christmas), before)
            advanceUntilIdle()
            assertEquals(listOf("carols"), before.ids())
            first.setOnline(false)
            answer = later
            val next = env.reader(transport = wire); next.connect()
            val after = Publications(env.server)
            next.open(LibraryQuery.ListenNow(ListenNowShelf.Christmas), after)
            advanceUntilIdle()
            assertTrue(after.last.items.isEmpty())
            assertEquals(LibraryFreshness.Live, after.last.freshness)
            assertTrue(env.uncaught.isEmpty())
        }
    }

    /** The seed heads its shelf, offline too, and its bare name never blanks what is cached about that artist. */
    @Test fun theSeedArtistLeadsItsShelfAndKeepsItsCachedPicture() = readerTest { env ->
        val wire = LibraryEndpointTransport { endpoint, parameters ->
            when (endpoint) {
                "getOpenSubsonicExtensions" -> envelope(""""openSubsonicExtensions":[{"name":"dulcetHome","versions":[1,2]}]""")
                "getStarred2" -> envelope(""""starred2":{"artist":[{"id":"seed","name":"Seed","coverArt":"photo","albumCount":4,"starred":"2026-01-01T00:00:00Z"}]}""")
                "getDulcetHome" -> envelope(""""dulcetHome":{"artist":[{"id":"seed","name":"Seed"}],"album":[{"id":"a","name":"A"}]}""")
                else -> env.server.request(endpoint, parameters)
            }
        }
        val reader = env.reader(transport = wire); reader.connect()
        reader.open(LibraryQuery.Starred, Publications(env.server))
        advanceUntilIdle()
        val pubs = Publications(env.server)
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.Because1), pubs)
        advanceUntilIdle()
        assertEquals(listOf("seed", "a"), pubs.ids())
        val seed = assertIs<LibraryItem.Artist>(pubs.last.items.first())
        assertEquals("photo", seed.artworkKey)
        assertEquals(4, seed.albumCount)
        // Another shelf that happens to name an artist draws albums only.
        val plain = Publications(env.server)
        reader.open(LibraryQuery.ListenNow(ListenNowShelf.Essentials), plain)
        advanceUntilIdle()
        assertEquals(listOf("a"), plain.ids())
        assertTrue(env.uncaught.isEmpty())
    }
}
