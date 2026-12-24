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
import kotlin.test.assertTrue

/** The people of a playlist (§29.9): what is shown before the server answers, and what is left when it says no. */
class PlaylistPeopleTest {
    /** One's own "Mine", and "Trip", shared by its maker and not opened yet. */
    private class Server(private val inner: FakePlaylistServer = FakePlaylistServer()) : LibraryEndpointTransport {
        var refuses = false
        val inMine = mutableListOf<String>()
        val seen = mutableListOf<String>()

        private fun answer(content: String) = LibraryEndpointResponse(
            200, """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonic":true$content}}""", "http://fixture.invalid/rest",
        )

        override suspend fun request(endpoint: String, parameters: Map<String, String>) = requestRepeated(endpoint, parameters.toList(), false)

        override suspend fun requestRepeated(endpoint: String, parameters: List<Pair<String, String>>, formPost: Boolean): LibraryEndpointResponse = when (endpoint) {
            "getOpenSubsonicExtensions" -> answer(""","openSubsonicExtensions":[{"name":"dulcetLibrary","versions":[1,2,3,4]}]""")
            "getDulcetLibrary" -> answer(""","dulcetLibrary":{"artistCount":0,"albumCount":0,"songCount":0,"shows":"added","changed":"2026-12-23T18:04:10.000Z"}""")
            "getPlaylists" -> {
                val names = listOf("""{"id":"me","name":"Nora","me":true}""") + inMine.map { """{"id":"$it","name":"Kim"}""" }
                val people = if (inMine.isEmpty()) "" else ""","dulcetPeople":${names.size},"dulcetPeopleNames":$names"""
                val new = if (seen.isEmpty()) ""","dulcetNew":true""" else ""
                answer(""","playlists":{"playlist":[
                    {"id":"mine","name":"Mine","owner":"listener","songCount":1,"dulcetInLibrary":true$people},
                    {"id":"trip","name":"Trip","owner":"sam","songCount":1,"dulcetInLibrary":true,"dulcetShared":true,"dulcetPeople":2,
                     "dulcetPeopleNames":[{"id":"sam","name":"Sam"},{"id":"me","name":"Nora","me":true}]$new}]}""")
            }
            "getDulcetPlaylistPeople", "updateDulcetPlaylistPeople" -> if (refuses) LibraryEndpointResponse(
                200, """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":50,"message":"no"}}}""", "http://fixture.invalid/rest",
            ) else {
                inMine += parameters.filter { it.first == "add" }.map { it.second }
                val kim = """{"id":"kim","name":"Kim (kim)","songs":0}"""
                answer(""","dulcetPlaylistPeople":{"people":[{"id":"me","name":"Nora","maker":true,"me":true,"songs":1}${if ("kim" in inMine) ",$kim" else ""}],
                    "others":[${if ("kim" in inMine) "" else kim}]}""")
            }
            "seenDulcetPlaylist" -> { seen += parameters.single().second; answer("") }
            else -> inner.requestRepeated(endpoint, parameters, formPost)
        }
    }

    @Test
    fun aRefusedChangeIsTakenBackAndAnOpenedPlaylistIsNewNoMore() = runTest {
        val driver = createTestDriver()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        try {
            val database = DulcetDatabaseStore.open(driver)
            val cache = SeenCacheStore(database, ManualWallClock(now = 3_000_000)).bind(PlaylistEnv.BINDING)
            val server = Server()
            val session = LibraryReaderSession(
                database = database.database, cache = cache, transport = server, scope = scope,
                config = LibraryReaderConfig(lookAheadMaxPerViewport = 0), formPost = true, foreground = false,
            )
            val shown = mutableListOf<LibraryPublication>()
            session.reader.open(LibraryQuery.MyPlaylists()) { shown += it }
            session.reader.connect()
            advanceUntilIdle()
            session.myLibrary.refresh()
            advanceUntilIdle()
            val people = session.playlistPeople
            fun names() = shown.last().playlist("mine").peopleNames.map { it.name }

            val before = people.read("mine")!!
            assertEquals(listOf("Kim (kim)"), before.others?.map { it.name })
            server.refuses = true
            val pages = mutableListOf<PlaylistPeoplePage>()
            shown.clear()
            assertFailsWith<LibraryRequestFailure> { people.change("mine", listOf("kim"), emptyList()) { pages += it } }
            val listed = shown.first().playlist("mine").peopleNames.map { it.name }
            assertEquals(listOf("me", "kim"), pages.single().people.map { it.id }, "on the page before the server is asked")
            assertEquals(listOf("Nora", "Kim (kim)"), listed, "and in the list")
            assertEquals(before, people.cached("mine"))
            assertEquals(emptyList(), names())

            server.refuses = false
            assertEquals(listOf("me", "kim"), people.change("mine", listOf("kim"), emptyList()) { }?.people?.map { it.id })
            assertEquals(2, names().size)

            // Opened without a connection: gone here at once, and the server hears it at the next one.
            assertTrue(shown.last().playlist("trip").isNew)
            session.setOnline(false)
            people.opened("trip")
            assertEquals(false, shown.last().playlist("trip").isNew)
            shown.clear()
            session.reader.reconnect()
            advanceUntilIdle()
            assertEquals(listOf("trip"), server.seen)
            session.reader.rereadList(LibraryQuery.Playlists)
            advanceUntilIdle()
            assertTrue(shown.isNotEmpty() && shown.none { page -> page.items.any { it is LibraryItem.Playlist && it.isNew } })
            assertEquals(false, cache.playlist("trip")?.record?.isNew)
            assertEquals(emptyList(), cache.playlistsOpened())
        } finally {
            scope.cancel()
            driver.close()
        }
    }
}
