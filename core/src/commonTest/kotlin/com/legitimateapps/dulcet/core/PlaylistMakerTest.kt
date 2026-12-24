package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The listener's side of playlists made on request (§30.6): what is asked, and what is made of the answers. */
class PlaylistMakerTest {
    /** A server with a maker beside [inner]'s playlists; [answers] says the fields of one answer, or none for "not found". */
    private class Server(val inner: FakePlaylistServer, val offers: Boolean = true, val answers: (String, Map<String, String>) -> String?) : LibraryEndpointTransport {
        val asked = mutableListOf<Pair<String, List<Pair<String, String>>>>()
        override suspend fun request(endpoint: String, parameters: Map<String, String>) = requestRepeated(endpoint, parameters.toList(), false)
        override suspend fun requestRepeated(endpoint: String, parameters: List<Pair<String, String>>, formPost: Boolean): LibraryEndpointResponse {
            if (endpoint != "getOpenSubsonicExtensions" && "DulcetPlaylist" !in endpoint) return inner.requestRepeated(endpoint, parameters, formPost)
            asked += endpoint to parameters
            val content = if (endpoint == "getOpenSubsonicExtensions") {
                """"openSubsonicExtensions":[${if (offers) """{"name":"dulcetPlaylistMaker","versions":[1]}""" else ""}]"""
            } else {
                answers(endpoint, parameters.toMap())
            }
            val body = if (content == null) """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"none"}}}"""
                else """{"subsonic-response":{"status":"ok","version":"1.16.1",$content}}"""
            return LibraryEndpointResponse(200, body, "http://fixture.invalid/rest")
        }
        fun source() = PlaylistMakerSource { endpoint, parameters -> requestRepeated(endpoint, parameters, true).also { it.checked(endpoint) } }
        private suspend fun LibraryEndpointResponse.checked(endpoint: String) = LibraryEndpointTransport { _, _ -> this }.checkedRequest(endpoint, emptyMap())
    }

    private fun recipe(id: String, more: String = "") = """"dulcetPlaylistRecipe":{"id":"$id","type":"playlistRecipe","origin":"asked","request":"Slow ones","state":"open"$more}"""

    @Test
    fun whatTheMakerSaidIsReadAndWhatThisVersionDoesNotKnowIsLeftOut() = runTest {
        val server = Server(FakePlaylistServer { 0 }) { _, _ -> recipe("r1", ""","state":"working","progress":{"step":{"kind":"artists"},"considered":41},"later":{"a":1},
            "notes":[{"entryId":"e1","trackId":"s1","note":"It opens softly"}],"missing":[{"artist":"Blur","title":"Tender"}]""") }
        val read = server.source().recipe("r1")!!
        assertEquals(41, read.progress?.considered)
        assertEquals(listOf(PlaylistRecipe.Note("s1", "It opens softly")), read.notes)
        assertEquals(listOf(PlaylistRecipe.Missing("Blur", "Tender")), read.missing)
    }

    /** The answer to Make can be lost while the server has the request. Asked again, it must not become two playlists and two of the day's. */
    @Test
    fun aRequestWhoseAnswerWasLostIsLookedForBeforeItIsMadeAgain() {
        val made = mutableSetOf<String>()
        var arrives = false
        val server = Server(FakePlaylistServer { 0 }) { endpoint, parameters ->
            val id = parameters.getValue("id")
            if (endpoint == "makeDulcetPlaylist") {
                if (arrives) made += id
                throw LibraryRequestFailure(DomainError.Transport.Timeout)
            }
            if (id in made) recipe(id, ""","state":"waiting"""") else null
        }
        session(server) { session ->
            val asked = PlaylistRequest("Slow ones")
            fun makes() = server.asked.filter { it.first == "makeDulcetPlaylist" }.map { it.second.toMap()["id"] }

            assertFailsWith<LibraryRequestFailure> { session.playlistMaker.make(null, asked) }
            arrives = true
            assertFailsWith<LibraryRequestFailure> { session.playlistMaker.make(null, asked) }
            assertEquals(listOf(made.single(), made.single()), makes(), "it never arrived: made under the same id")
            assertEquals(made.single(), session.playlistMaker.make(null, asked).id)
            assertEquals(2, makes().size, "it had arrived: found, and not asked for again")

            assertFailsWith<LibraryRequestFailure> { session.playlistMaker.make(null, asked) }
            assertEquals(2, made.size, "after an answer the same words are a new one")
        }
    }

    @Test
    fun aRequestThisVersionCannotReadIsLeftOutAndTheOthersStay() = runTest {
        val server = Server(FakePlaylistServer { 0 }) { endpoint, _ -> when (endpoint) {
            "getDulcetPlaylistMaker" -> """"dulcetPlaylistMaker":{"makers":[{"id":"opus","name":"Opus 5.6","seenAt":"x","here":false}],"about":"","listening":[]}"""
            else -> """"dulcetPlaylistRecipes":{"recipe":[{"id":"r1","request":"One"},{"request":"no id"},{"id":"r2","request":"Two","covers":7}]}"""
        } }
        val page = server.source().page()
        assertEquals(listOf(PlaylistMakerPage.Maker("opus", "Opus 5.6", here = false)), page.makers)
        assertEquals(listOf("r1"), page.recipes.map { it.id })
        assertFailsWith<LibraryRequestFailure> { Server(FakePlaylistServer { 0 }) { _, _ -> """"other":{}""" }.source().recipe("r1") }
    }

    private fun session(server: Server, block: suspend kotlinx.coroutines.test.TestScope.(LibraryReaderSession) -> Unit) = runTest {
        val driver = createTestDriver()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        try {
            val database = DulcetDatabaseStore.open(driver)
            val session = LibraryReaderSession(
                database = database.database, cache = SeenCacheStore(database, ManualWallClock(now = 3_000_000)).bind(PlaylistEnv.BINDING), transport = server, scope = scope,
                config = LibraryReaderConfig(lookAheadMaxPerViewport = 0), formPost = true, foreground = false,
            )
            session.reader.connect()
            advanceUntilIdle()
            block(session)
        } finally {
            scope.cancel()
            driver.close()
        }
    }

    @Test
    fun aServerWithoutAMakerIsAskedNothingElse() {
        val server = Server(FakePlaylistServer { 0 }, offers = false) { endpoint, _ -> error("asked $endpoint") }
        session(server) { session ->
            assertNull(session.playlistMaker.cachedPage())
            assertEquals(PlaylistMakerPage(), session.playlistMaker.page())
            assertNull(session.playlistMaker.artist("a1"))
        }
    }

    @Test
    fun theOutlinesAreThereBeforeAnyRequestAndAnArtistWithFewSongsHasNone() {
        val server = Server(FakePlaylistServer { 0 }) { endpoint, parameters -> when (endpoint) {
            "getDulcetPlaylistMaker" -> """"dulcetPlaylistMaker":{"makers":[{"id":"opus","name":"Opus 5.6","here":true}]}"""
            "getDulcetPlaylistRecipes" -> """"dulcetPlaylistRecipes":{"recipe":[{"id":"r1","request":"One","title":"An idea"}]}"""
            else -> if (parameters["id"] == "artist:a1") recipe("artist:a1", ""","title":"A1 Essentials"""") else null
        } }
        session(server) { session ->
            val page = session.playlistMaker.page()
            server.asked.clear()
            assertEquals(page, session.playlistMaker.cachedPage())
            assertEquals(emptyList(), server.asked)
            assertEquals("A1 Essentials", session.playlistMaker.artist("a1")?.title)
            assertNull(session.playlistMaker.artist("a2"))
        }
    }

    @Test
    fun aPlaylistThatWasMadeIsInTheListsOnceItsRequestSaysSo() {
        val inner = FakePlaylistServer { 0 }
        var made: String? = null
        val server = Server(inner) { _, _ -> recipe("r1", made?.let { ""","state":"made","playlistId":"$it","madeAt":"2026-12-23T18:00:00.000Z"""" } ?: ""","state":"working"""") }
        session(server) { session ->
            val shown = mutableListOf<LibraryPublication>()
            session.reader.open(LibraryQuery.Playlists) { shown += it }
            advanceUntilIdle()
            session.playlistMaker.recipe("r1")
            assertEquals(emptyList(), shown.last().items)
            made = inner.add("Slow ones", listOf("song-1")).id
            assertEquals(made, session.playlistMaker.recipe("r1")?.playlistId)
            assertEquals(listOf("Slow ones"), shown.last().items.map { (it as LibraryItem.Playlist).name })
            val requests = inner.log.size
            session.playlistMaker.recipe("r1")
            assertEquals(requests, inner.log.size, "read again only when there is news")
        }
    }
}
