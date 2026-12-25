package com.legitimateapps.dulcet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class RadioSourceTest {
    private class Server(val answers: (String, Map<String, String>) -> String?) : LibraryEndpointTransport {
        val asked = mutableListOf<Pair<String, Map<String, String>>>()
        override suspend fun request(endpoint: String, parameters: Map<String, String>): LibraryEndpointResponse {
            asked += endpoint to parameters
            val content = answers(endpoint, parameters)
            val body = if (content == null) """{"subsonic-response":{"status":"failed","error":{"code":70,"message":"none"}}}"""
                else """{"subsonic-response":{"status":"ok",$content}}"""
            return LibraryEndpointResponse(200, body, "https://music.example/<redacted>")
        }
        fun source() = RadioSource("server", this, currentYear = { 2026 })
    }

    private fun song(id: Int, artist: String, year: Int = 1994, duration: Int = 200) =
        """{"id":"s$id","title":"Song $id","artist":"$artist","artistId":"ar-$artist","year":$year,"duration":$duration}"""
    private fun station(source: StationSource, id: String, offset: Int = 0) = QueueStation(source, id, "$id Station", "abc", offset)

    @Test fun aServerThatOffersRadioIsAskedForItsPageAndItsOrder() = runTest {
        val server = Server { endpoint, _ -> when (endpoint) {
            "getOpenSubsonicExtensions" -> """"openSubsonicExtensions":[{"name":"dulcetRadio","versions":[1]}]"""
            "getDulcetRadio" -> """"dulcetRadio":{"section":[{"id":"yours","title":"Made for You","station":[
                {"id":"x:1","title":"Your Station","kind":"you"},{"title":"unreadable"}]},{"id":"artists","title":"Artist Stations","station":[]}]}"""
            "getDulcetStation" -> """"dulcetStation":{"id":"x:1","title":"Your Station","song":[${song(1, "A")},{"broken":true},${song(2, "B")}]}"""
            else -> error("asked a plain request: $endpoint")
        } }
        val page = server.source().page()
        assertEquals(listOf("yours"), page.sections.map { it.id })
        assertEquals(listOf("x:1"), page.sections.single().stations.map { it.id })
        val songs = server.source().songs(station(StationSource.Server, "x:1", offset = 25), setOf("s1"), 25)
        assertEquals(listOf("s1", "s2"), songs.songs.map { it.id.rawId }, "the order is the server's")
        assertEquals(3, songs.returned, "an unreadable song still takes its place in the order")
        assertEquals(mapOf("id" to "x:1", "session" to "abc", "offset" to "25", "size" to "25"), server.asked.last().second)
    }

    @Test fun aServerWithoutRadioGetsThePageFromPlainRequests() = runTest {
        val server = Server { endpoint, parameters -> when (endpoint) {
            "getGenres" -> """"genres":{"genre":[${(1..22).joinToString { """{"value":"G$it","songCount":${1000 - it}}""" }},{"value":"Tiny","songCount":3}]}"""
            "getRandomSongs" -> """"randomSongs":{"song":[${(1..25).joinToString { song(it, "A", year = if (parameters["fromYear"] == "1990") 1994 else 1971) }}]}"""
            "getAlbumList2" -> """"albumList2":{"album":[{"id":"al","name":"N","artist":"Blur","artistId":"ar-1"},{"id":"al2","name":"V","artist":"Various Artists","artistId":"ar-2"}]}"""
            "getArtists" -> """"artists":{"index":[{"name":"B","artist":[{"id":"ar-1","name":"Blur","coverArt":"pic-1"}]}]}"""
            else -> null
        } }
        val sections = server.source().page().sections.associateBy { it.id }
        assertEquals(listOf("pic-1"), sections.getValue("artists").stations.map { it.coverArt })
        assertEquals(20, sections.getValue("genres").stations.size)
        assertEquals(listOf("G21", "G22"), sections.getValue("moreGenres").stations.map { it.title })
        assertEquals(listOf("1990s", "1970s"), sections.getValue("decades").stations.map { it.title },
            "a decade the server answered with other years is left out")
        assertTrue(server.asked.none { it.first == "getDulcetRadio" })
    }

    @Test fun aFailureToAskIsNotAServerWithoutRadio() = runTest {
        val failing = LibraryEndpointTransport { _, _ ->
            LibraryEndpointResponse(200, """{"subsonic-response":{"status":"failed","error":{"code":40,"message":"no"}}}""", "redacted")
        }
        assertFailsWith<LibraryRequestFailure> { RadioSource("server", failing).page() }
    }

    @Test fun aPlainStationLeavesOutWhatWasHeardUntilThereIsNothingElse() = runTest {
        val server = Server { _, _ -> """"randomSongs":{"song":[${song(1, "A")},${song(2, "A")},${song(3, "B")},${song(4, "B", duration = 40)}]}""" }
        val source = server.source()
        val first = source.songs(station(StationSource.Genre, "Rock"), emptySet(), 25).songs.map { it.id.rawId }
        assertEquals(listOf("s1", "s3", "s2"), first, "artists alternate, and a 40-second track is no song")
        assertEquals(listOf("s3"), source.songs(station(StationSource.Genre, "Rock"), setOf("s1", "s2"), 25).songs.map { it.id.rawId })
        assertEquals(3, source.songs(station(StationSource.Genre, "Rock"), setOf("s1", "s2", "s3"), 25).songs.size)
    }

    @Test fun aPlainArtistStationOpensOnTheArtistAndIsAboutAThirdThem() = runTest {
        val server = Server { endpoint, _ -> when (endpoint) {
            "getArtist" -> """"artist":{"id":"ar-Blur","name":"Blur","album":[]}"""
            "getTopSongs" -> """"topSongs":{"song":[${(1..20).joinToString { song(it, "Blur") }}]}"""
            "getSimilarSongs2" -> """"similarSongs2":{"song":[${(100..160).joinToString { song(it, "Other${it % 9}") }}]}"""
            else -> null
        } }
        val songs = server.source().songs(station(StationSource.Artist, "ar-Blur"), emptySet(), 24).songs
        val theirs = songs.map { it.credits.first().name == "Blur" }
        assertTrue(theirs.first())
        assertEquals(8, theirs.count { it })
        assertTrue(theirs.zipWithNext().none { (a, b) -> a && b })
    }

    @Test fun theSessionTheServerPinsIsSentBackAndCreateStationAsksByArtist() = runTest {
        val server = Server { endpoint, parameters -> when (endpoint) {
            "getOpenSubsonicExtensions" -> """"openSubsonicExtensions":[{"name":"dulcetRadio","versions":[1]}]"""
            "getDulcetStation" -> if (parameters["artistId"] == "ar-Blur") {
                """"dulcetStation":{"id":"opaque-7","title":"Blur","session":"pinned-1","song":[${song(1, "Blur")},${song(2, "B")}]}"""
            } else {
                """"dulcetStation":{"id":"opaque-7","title":"Blur","session":"pinned-2","song":[${song(3, "C")}]}"""
            }
            else -> error("asked a plain request: $endpoint")
        } }
        val started = server.source().start(RadioStation("ar-Blur", "Blur", "artist", StationSource.Artist.storageValue), "Blur Station", 25)
        assertEquals(listOf("s1", "s2"), started.songs.map { it.id.rawId })
        assertEquals(QueueStation(StationSource.Server, "opaque-7", "Blur Station", "pinned-1", 2), started.station)
        val asked = server.asked.last().second
        assertEquals(listOf("ar-Blur", "0", "25"), listOf(asked["artistId"], asked["offset"], asked["size"]))
        assertEquals(null, asked["id"])

        val next = server.source().songs(started.station, emptySet(), 80)
        assertEquals("pinned-2", next.session)
        assertEquals(mapOf("id" to "opaque-7", "session" to "pinned-1", "offset" to "2", "size" to "50"), server.asked.last().second,
            "the next page carries the pinned session, and no page asks for more than fifty")
    }

    @Test fun createStationOnAServerWithoutRadioIsMadeFromPlainRequests() = runTest {
        val server = Server { endpoint, _ -> when (endpoint) {
            "getArtist" -> """"artist":{"id":"ar-Blur","name":"Blur","album":[]}"""
            "getTopSongs" -> """"topSongs":{"song":[${(1..9).joinToString { song(it, "Blur") }}]}"""
            "getSimilarSongs2" -> """"similarSongs2":{"song":[${(100..130).joinToString { song(it, "Other${it % 5}") }}]}"""
            else -> null
        } }
        val started = server.source().start(RadioStation("ar-Blur", "Blur", "artist", StationSource.Artist.storageValue), "Blur Station", 12)
        assertEquals(StationSource.Artist, started.station.source)
        assertEquals("ar-Blur", started.station.id)
        assertEquals(12, started.station.nextOffset)
        assertEquals(12, started.songs.size)
        assertTrue(server.asked.none { it.first == "getDulcetStation" })
    }

    @Test fun createStationIsMadeFromPlainRequestsWhereTheServersRadioHasNoneForTheArtist() = runTest {
        val server = Server { endpoint, _ -> when (endpoint) {
            "getOpenSubsonicExtensions" -> """"openSubsonicExtensions":[{"name":"dulcetRadio","versions":[1]}]"""
            "getArtist" -> """"artist":{"id":"ar-Blur","name":"Blur","album":[]}"""
            "getSimilarSongs2" -> """"similarSongs2":{"song":[${(100..130).joinToString { song(it, "Other${it % 5}") }}]}"""
            else -> null
        } }
        val started = server.source().start(RadioStation("ar-Blur", "Blur", "artist", StationSource.Artist.storageValue), "Blur Station", 12)
        assertTrue(server.asked.any { it.first == "getDulcetStation" })
        assertEquals(StationSource.Artist, started.station.source)
        assertEquals(12, started.songs.size)
    }

    @Test fun createStationPlaysShortSongsWhereThereIsNothingElse() = runTest {
        val server = Server { endpoint, _ -> when (endpoint) {
            "getArtist" -> """"artist":{"id":"ar-Blur","name":"Blur","album":[]}"""
            "getSimilarSongs2" -> """"similarSongs2":{"song":[${(1..6).joinToString { song(it, "Other$it", duration = 30) }}]}"""
            else -> null
        } }
        assertEquals(6, server.source().start(RadioStation("ar-Blur", "Blur", "artist", StationSource.Artist.storageValue), "Blur Station", 12).songs.size)
    }

    @Test fun upNextNamesStationsThatAreNotAlreadyNames() {
        assertEquals("Gorillaz Station", stationQueueTitle("Gorillaz", "artist"))
        assertEquals("1990s Station", stationQueueTitle("1990s", "decade"))
        assertEquals("Your Station", stationQueueTitle("Your Station", "you"))
        assertEquals("Keep Going", stationQueueTitle("Keep Going", "rest"))
        assertEquals("Rock Station", stationQueueTitle("Rock Station", "genre"))
    }

    @Test fun aPlainPageStopsRatherThanPlayOneArtistTwiceInARow() = runTest {
        val server = Server { _, _ -> """"randomSongs":{"song":[${(1..8).joinToString { song(it, "Prodigy") }},${song(20, "Fatboy")},${song(21, "Chemical")}]}""" }
        val page = server.source().songs(station(StationSource.Genre, "Big Beat"), emptySet(), 25).songs
        val artists = page.map { it.credits.first().name }
        assertTrue(artists.zipWithNext().none { (a, b) -> a == b }, "$artists")
        assertEquals(5, page.size, "Prodigy, Fatboy, Prodigy, Chemical, Prodigy: the next page goes on from there")
        val only = Server { _, _ -> """"randomSongs":{"song":[${song(1, "Prodigy")},${song(2, "Prodigy")}]}""" }
        assertEquals(2, only.source().songs(station(StationSource.Genre, "Big Beat"), emptySet(), 25).songs.size,
            "with nobody else left, one artist's songs play on")
    }

    @Test fun morePlainGenresNeedFiftySongs() = runTest {
        val server = Server { endpoint, _ -> when (endpoint) {
            "getGenres" -> """"genres":{"genre":[${(1..20).joinToString { """{"value":"G$it","songCount":${1000 - it}}""" }},{"value":"Big","songCount":50},{"value":"Small","songCount":49}]}"""
            else -> null
        } }
        assertEquals(listOf("Big"), server.source().page().sections.single { it.id == "moreGenres" }.stations.map { it.title })
    }

    @Test fun aFirstPageWithASongTwiceQueuesItOnceAndStillCountsEveryPlace() = runTest {
        val server = Server { endpoint, _ -> when (endpoint) {
            "getOpenSubsonicExtensions" -> """"openSubsonicExtensions":[{"name":"dulcetRadio","versions":[1]}]"""
            "getDulcetStation" -> """"dulcetStation":{"id":"x:1","title":"Rock","session":"p","song":[${song(1, "A")},${song(2, "B")},${song(1, "A")}]}"""
            else -> null
        } }
        val start = server.source().start(RadioStation("x:1", "Rock", "genre", StationSource.Server.storageValue), "Rock Station", 25)
        assertEquals(listOf("s1", "s2"), start.songs.map { it.id.rawId })
        assertEquals(3, start.station.nextOffset)
        val created = server.source().start(RadioStation("ar-A", "A", "artist", StationSource.Artist.storageValue), "A Station", 25)
        assertEquals(listOf("s1", "s2"), created.songs.map { it.id.rawId })
        assertEquals(3, created.station.nextOffset)
    }

    @Test fun everyPlaceInTheSongListCountsTowardTheNextOffset() = runTest {
        val server = Server { endpoint, _ -> when (endpoint) {
            "getDulcetStation" -> """"dulcetStation":{"id":"x:1","song":[${song(1, "A")},null,"junk",${song(3, "B")}]}"""
            else -> null
        } }
        val page = server.source().songs(station(StationSource.Server, "x:1"), emptySet(), 25)
        assertEquals(listOf("s1", "s3"), page.songs.map { it.id.rawId })
        assertEquals(4, page.returned)
    }

    @Test fun aPlainPageDoesNotOpenOnTheArtistThatEndedTheLastOne() = runTest {
        val server = Server { _, _ -> """"randomSongs":{"song":[${song(1, "A")},${song(2, "B")},${song(3, "C")},${song(4, "A")}]}""" }
        repeat(5) {
            val page = server.source().songs(station(StationSource.Genre, "Rock"), emptySet(), 25, afterArtist = "A").songs
            assertTrue(page.first().credits.first().name != "A", page.map { it.credits.first().name }.toString())
        }
    }

    @Test fun anArtistStationNeverPlaysOneArtistTwiceRunningWhileAnotherIsLeft() = runTest {
        val server = Server { endpoint, _ -> when (endpoint) {
            "getArtist" -> """"artist":{"id":"ar-A","name":"A"}"""
            "getTopSongs" -> """"topSongs":{"song":[${(1..3).joinToString { song(it, "A") }}]}"""
            "getSimilarSongs2" -> """"similarSongs2":{"song":[${(10..30).joinToString { song(it, "B") }}]}"""
            else -> null
        } }
        repeat(5) {
            val names = server.source().songs(station(StationSource.Artist, "ar-A"), emptySet(), 25, afterArtist = "B").songs
                .map { it.credits.first().name }
            assertTrue(names.isNotEmpty())
            assertTrue((listOf("B") + names).zipWithNext().none { (a, b) -> a == b }, names.toString())
        }
    }
}
