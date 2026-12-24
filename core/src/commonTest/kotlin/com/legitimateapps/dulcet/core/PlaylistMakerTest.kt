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
    fun aRequestIsReadWithEverythingTheMakerSaid() = runTest {
        val server = Server(FakePlaylistServer { 0 }) { _, _ -> recipe("r1", ""","state":"working","kind":"update","seeds":[{"type":"artist","id":"ar:1"}],
            "progress":{"startedAt":"2026-12-23T18:00:00.000Z","step":{"kind":"artists","names":["Blur"]},"considered":41,"trackIds":["s1"]},"madeAt":"1970-01-01T00:00:02.000Z",
            "questions":{"questions":[{"question":"Slow how?","answers":["Sad"]}],"request":"Slow, sad ones"},"newSongs":3,"canUndo":true,"later":{"a":1},
            "notes":[{"entryId":"e1","trackId":"s1","note":"It opens softly"}],"missing":[{"artist":"Blur","title":"Tender"}]""") }
        val read = server.source().recipe("r1")
        assertEquals(true, read.active)
        assertEquals("update", read.doing)
        assertEquals(listOf(PlaylistSeed("artist", "ar:1")), read.seeds)
        assertEquals(PlaylistRecipe.Progress("2026-12-23T18:00:00.000Z", PlaylistRecipe.Step("artists", listOf("Blur")), 41, listOf("s1")), read.progress)
        assertEquals("Slow, sad ones", read.questions?.request)
        assertEquals(listOf("Sad"), read.questions?.questions?.single()?.answers)
        assertEquals(2_000L, read.madeAtMilliseconds)
        assertEquals("It opens softly", read.notes.single().note)
        assertEquals(listOf(PlaylistRecipe.Missing("Blur", "Tender")), read.missing)
    }

    @Test
    fun aNewRequestIsKeptBeforeItIsMade() = runTest {
        val server = Server(FakePlaylistServer { 0 }) { endpoint, _ -> recipe("r1", if (endpoint.startsWith("make")) ""","state":"waiting","kind":"make"""" else "") }
        val source = server.source()
        val asked = PlaylistRequest("Slow", "Slow ones", listOf(PlaylistSeed("artist", "a1"), PlaylistSeed("album", "b1")), "opus")
        assertEquals("waiting", source.make(null, asked).state)
        assertEquals(listOf("saveDulcetPlaylistRecipe", "makeDulcetPlaylist"), server.asked.map { it.first })
        assertEquals(listOf("title" to "Slow", "request" to "Slow ones", "maker" to "opus", "seed" to "artist:a1", "seed" to "album:b1"), server.asked[0].second)
        assertEquals(listOf("id" to "r1"), server.asked[1].second)
        source.make("r1", PlaylistRequest(seeds = emptyList()))
        assertEquals("makeDulcetPlaylist" to listOf("id" to "r1", "seed" to ""), server.asked.last(), "no seeds is something else than no change of them")
        source.ask(null, asked)
        assertEquals(listOf("saveDulcetPlaylistRecipe", "askDulcetPlaylistQuestions"), server.asked.takeLast(2).map { it.first })
    }

    @Test
    fun aRequestThisVersionCannotReadIsLeftOutAndTheOthersStay() = runTest {
        val server = Server(FakePlaylistServer { 0 }) { endpoint, _ -> when (endpoint) {
            "getDulcetPlaylistMaker" -> """"dulcetPlaylistMaker":{"makers":[{"id":"opus","name":"Opus 5.6","seenAt":"x","here":false}],"about":"","never":["A2"],"listening":[]}"""
            else -> """"dulcetPlaylistRecipes":{"recipe":[{"id":"r1","request":"One"},{"request":"no id"},{"id":"r2","request":"Two","seeds":7}]}"""
        } }
        val page = server.source().page()
        assertEquals(listOf(PlaylistMakerPage.Maker("opus", "Opus 5.6", here = false)), page.makers)
        assertEquals(listOf("A2"), page.never)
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
            "getDulcetPlaylistMaker" -> """"dulcetPlaylistMaker":{"makers":[{"id":"opus","name":"Opus 5.6","here":true}],"about":"I cook late.","never":[],"listening":[]}"""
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
            assertEquals(made, session.playlistMaker.recipe("r1").playlistId)
            assertEquals(listOf("Slow ones"), shown.last().items.map { (it as LibraryItem.Playlist).name })
            val requests = inner.log.size
            session.playlistMaker.recipe("r1")
            assertEquals(requests, inner.log.size, "read again only when there is news")
        }
    }
}
