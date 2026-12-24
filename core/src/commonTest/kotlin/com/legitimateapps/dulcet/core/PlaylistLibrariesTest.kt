package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Dulcet Server with playlists in both libraries (`dulcetLibrary` version 4): [inner] answers the
 * playlists, and every one of them carries what the server says of it to the person asking.
 */
private class TwoLibrariesServer(val inner: FakePlaylistServer, var versions: List<Int> = listOf(1, 2, 3, 4)) : LibraryEndpointTransport {
    /** This account may put playlists in the Server Library. */
    var publishes = false
    val kept = mutableSetOf<String>()
    val sharedByName = mutableSetOf<String>()
    val makers = mutableMapOf("sam" to "Sam")
    var clock = 1

    private fun ok(body: String) =
        LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonic":true$body}}""", "http://fixture.invalid/rest")

    private fun refused() = LibraryEndpointResponse(
        200, """{"subsonic-response":{"status":"failed","version":"1.16.1","openSubsonic":true,"error":{"code":50,"message":"no"}}}""", "http://fixture.invalid/rest",
    )

    override suspend fun request(endpoint: String, parameters: Map<String, String>) = requestRepeated(endpoint, parameters.toList(), false)

    override suspend fun requestRepeated(endpoint: String, parameters: List<Pair<String, String>>, formPost: Boolean): LibraryEndpointResponse {
        val playlist = parameters.firstOrNull { it.first == "playlistId" }?.second
        when (endpoint) {
            "getOpenSubsonicExtensions" -> return ok(""","openSubsonicExtensions":[{"name":"dulcetLibrary","versions":$versions}]""")
            "getDulcetLibrary" -> {
                inner.log += FakePlaylistServer.Request(endpoint, parameters, formPost)
                val right = if (publishes && 4 in versions) ""","publishesPlaylists":true""" else ""
                val figure = inner.playlists.map { listOf(it.id, it.name, it.entries.size, it.isPublic, it.id in kept, it.id in sharedByName) }.hashCode()
                val set = if (4 in versions) ""","playlistSet":"$figure"""" else ""
                return ok(""","dulcetLibrary":{"artistCount":0,"albumCount":0,"songCount":0,"shows":"added","changed":"2026-12-23T18:04:${10 + clock}.000Z"$right$set}""")
            }
            "addToDulcetLibrary", "removeFromDulcetLibrary" -> {
                inner.log += FakePlaylistServer.Request(endpoint, parameters, formPost)
                if (endpoint.startsWith("add")) kept += playlist!! else kept -= playlist!!
                clock += 1
                return ok("")
            }
            "updatePlaylist" -> parameters.firstOrNull { it.first == "public" }?.let { (_, value) ->
                val now = inner.playlist(playlist!!)
                if (value == "true" && !now.isPublic && !publishes) return refused()
            }
        }
        val answer = inner.requestRepeated(endpoint, parameters, formPost)
        if (4 !in versions || endpoint !in setOf("getPlaylists", "getPlaylist", "createPlaylist")) return answer
        return answer.copy(body = say(LIBRARY_JSON.parseToJsonElement(answer.body)).toString())
    }

    private fun say(element: JsonElement): JsonElement = when (element) {
        is JsonArray -> JsonArray(element.map(::say))
        is JsonObject -> {
            val fields = element.mapValues { say(it.value) }.toMutableMap()
            inner.playlists.firstOrNull { it.id == (element["id"] as? JsonPrimitive)?.content }?.let { p ->
                val own = p.owner == inner.user
                val shared = p.id in sharedByName
                val songs = (own || shared) && (!p.isPublic || publishes)
                fields["readonly"] = JsonPrimitive(!songs)
                makers[p.owner]?.let { fields["dulcetOwnerName"] = JsonPrimitive(it) }
                fun flag(name: String, value: Boolean) { if (value) fields[name] = JsonPrimitive(true) }
                flag("dulcetInLibrary", own || shared || p.id in kept)
                flag("dulcetShared", shared)
                flag("dulcetMayRename", own && songs)
                flag("dulcetMayPublish", own && (p.isPublic || publishes))
                flag("dulcetMayDelete", own)
            }
            JsonObject(fields)
        }
        else -> element
    }
}

/** Playlists in My Library and in the Server Library (§29.9): two views of one list, one playlist in both. */
class PlaylistLibrariesTest {
    private class Env(val server: TwoLibrariesServer, val scope: CoroutineScope, private val open: (LibraryEndpointTransport) -> LibraryReaderSession) {
        val outcomes = mutableListOf<PlaylistEditOutcome>()
        fun session() = open(server).also { it.playlists.addOutcomeListener(outcomes::add) }
        fun shown(session: LibraryReaderSession, query: LibraryQuery): MutableList<LibraryPublication> =
            mutableListOf<LibraryPublication>().also { all -> session.reader.open(query) { all += it } }
    }

    private fun libraries(versions: List<Int> = listOf(1, 2, 3, 4), block: suspend TestScope.(Env) -> Unit) = runTest {
        val driver = createTestDriver()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        try {
            val database = DulcetDatabaseStore.open(driver)
            val clock = ManualWallClock(now = 3_000_000)
            val store = SeenCacheStore(database, clock)
            val server = TwoLibrariesServer(FakePlaylistServer(now = { clock.now }), versions)
            block(Env(server, scope) { transport ->
                LibraryReaderSession(
                    database = database.database, cache = store.bind(PlaylistEnv.BINDING), transport = transport, scope = scope,
                    config = LibraryReaderConfig(lookAheadMaxPerViewport = 0), formPost = true, foreground = false,
                )
            })
        } finally {
            scope.cancel()
            driver.close()
        }
    }

    private suspend fun TestScope.ready(session: LibraryReaderSession) {
        session.reader.connect()
        advanceUntilIdle()
        session.myLibrary.refresh()
        advanceUntilIdle()
    }

    private val List<LibraryPublication>.names get() = last().items.map { (it as LibraryItem.Playlist).name }
    private fun List<LibraryPublication>.playlist(id: String) = last().playlist(id)

    @Test
    fun eachLibraryListsItsOwnPlaylistsAndOneCanBeInBoth() = libraries { env ->
        val inner = env.server.inner
        inner.add("Mine", listOf("song-1"))
        inner.add("Mine for everyone", listOf("song-2"), isPublic = true)
        val dinner = inner.add("Dinner", listOf("song-3"), owner = "sam", isPublic = true)
        inner.add("Sam's own", listOf("song-4"), owner = "sam")
        val session = env.session()
        val mine = env.shown(session, LibraryQuery.MyPlaylists())
        val server = env.shown(session, LibraryQuery.ServerPlaylists())
        val all = env.shown(session, LibraryQuery.Playlists)
        ready(session)
        assertEquals(listOf("Mine", "Mine for everyone"), mine.names)
        assertEquals(listOf("Dinner", "Mine for everyone"), server.names)
        assertEquals(listOf("Dinner", "Mine", "Mine for everyone"), all.names)
        val row = server.playlist(dinner.id)
        assertEquals("Sam", row.ownerName)
        assertTrue(row.keepable && row.inServerLibrary && !row.inMyLibrary)
        assertFalse(row.editable || row.mayRename || row.mayDelete || row.mayPublish)
    }

    @Test
    fun aServerPlaylistIsKeptAndLetGoAtTheTapAndStaysTheSamePlaylist() = libraries { env ->
        val dinner = env.server.inner.add("Dinner", listOf("song-3"), owner = "sam", isPublic = true)
        val session = env.session()
        val mine = env.shown(session, LibraryQuery.MyPlaylists())
        val server = env.shown(session, LibraryQuery.ServerPlaylists())
        val page = env.shown(session, LibraryQuery.Playlist(dinner.id))
        ready(session)
        val target = LibraryEntityRef(LibraryEntityKind.Playlist, dinner.id)
        val requests = env.server.inner.log.size
        assertEquals(MutationRecord.Pending, session.myLibrary.add(target))
        assertEquals(requests, env.server.inner.log.size, "shown before anything is sent")
        assertEquals(listOf("Dinner"), mine.names)
        assertTrue(server.playlist(dinner.id).inMyLibrary)
        assertTrue(assertIs<LibraryItem.Playlist>(page.last().header).inMyLibrary)
        advanceUntilIdle()
        assertEquals(setOf(dinner.id), env.server.kept)
        assertEquals(listOf("Dinner"), mine.names, "the server's answer keeps it there")
        assertEquals(0L, session.favourites.pendingCount())
        assertEquals(MutationRecord.Pending, session.myLibrary.remove(target))
        assertEquals(emptyList(), mine.names)
        advanceUntilIdle()
        assertEquals(emptySet(), env.server.kept)
        assertEquals(listOf("Dinner"), server.names, "it never left the server")
        assertEquals(1, env.server.inner.playlists.size, "no copy was made")
    }

    @Test
    fun aPlaylistKeptWithoutTheServerIsSentOnReconnect() = libraries { env ->
        val dinner = env.server.inner.add("Dinner", listOf("song-3"), owner = "sam", isPublic = true)
        val session = env.session()
        val mine = env.shown(session, LibraryQuery.MyPlaylists())
        ready(session)
        session.setOnline(false)
        session.myLibrary.add(LibraryEntityRef(LibraryEntityKind.Playlist, dinner.id))
        advanceUntilIdle()
        assertEquals(listOf("Dinner"), mine.names)
        assertEquals(1L, session.favourites.pendingCount(), "counted with what would be lost on signing out")
        assertEquals(0L, session.playlists.pendingCount(), "and never as an edit of the playlist")
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(setOf(dinner.id), env.server.kept)
    }

    @Test
    fun withTheRightAPlaylistGoesOnTheServerAndComesBackWithoutBecomingAnother() = libraries { env ->
        env.server.publishes = true
        val mix = env.server.inner.add("Car Karaoke", listOf("song-1", "song-2"))
        val session = env.session()
        val mine = env.shown(session, LibraryQuery.MyPlaylists())
        val server = env.shown(session, LibraryQuery.ServerPlaylists())
        ready(session)
        assertTrue(session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).playlistLibraries!!.publishes)
        assertTrue(mine.playlist(mix.id).mayPublish)
        assertEquals(PlaylistEditRecord.Pending, session.playlists.setPublic(mix.id, true))
        assertEquals(listOf("Car Karaoke"), server.names, "in the publication of the tap")
        advanceUntilIdle()
        assertTrue(env.server.inner.playlist(mix.id).isPublic)
        assertEquals(PlaylistEditOutcome.Saved(mix.id, PlaylistRowKind.Details), env.outcomes.last())
        assertEquals(listOf("Car Karaoke"), mine.names, "it is still the maker's")
        assertEquals(PlaylistEditRecord.Pending, session.playlists.setPublic(mix.id, false))
        assertEquals(emptyList(), server.names)
        advanceUntilIdle()
        assertFalse(env.server.inner.playlist(mix.id).isPublic)
        assertEquals(1, env.server.inner.playlists.size)
    }

    @Test
    fun withoutTheRightNothingCanBePutThereButOnesOwnCanBeTakenOut() = libraries { env ->
        val home = env.server.inner.add("Mine", listOf("song-1"))
        val out = env.server.inner.add("Mine for everyone", listOf("song-2"), isPublic = true)
        val session = env.session()
        val mine = env.shown(session, LibraryQuery.MyPlaylists())
        ready(session)
        assertFalse(session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).playlistLibraries!!.publishes)
        assertFalse(mine.playlist(home.id).mayPublish)
        assertEquals(PlaylistEditRecord.NotEditable, session.playlists.setPublic(home.id, true))
        val there = mine.playlist(out.id)
        assertTrue(there.mayPublish && there.mayDelete)
        assertFalse(there.editable || there.mayRename, "while everyone has it, changing it needs the right")
        assertEquals(PlaylistEditRecord.NotEditable, session.playlists.rename(out.id, "Other"))
        assertEquals(PlaylistEditRecord.Pending, session.playlists.setPublic(out.id, false))
        advanceUntilIdle()
        assertFalse(env.server.inner.playlist(out.id).isPublic)
        assertTrue(mine.playlist(out.id).editable, "its own again")
    }

    @Test
    fun aPlaylistSharedByNameIsInMyLibraryAndTakesSongsButNoNewName() = libraries { env ->
        val trip = env.server.inner.add("Trip", listOf("song-1"), owner = "sam", isPublic = true)
        env.server.publishes = true
        env.server.sharedByName += trip.id
        val session = env.session()
        val mine = env.shown(session, LibraryQuery.MyPlaylists())
        ready(session)
        val row = mine.playlist(trip.id)
        assertTrue(row.editable)
        assertFalse(row.keepable || row.mayRename || row.mayDelete)
        assertEquals(PlaylistEditRecord.NotEditable, session.playlists.rename(trip.id, "Other"))
        assertEquals(PlaylistEditRecord.NotEditable, session.playlists.delete(trip.id))
    }

    @Test
    fun aPlaylistMadeForTheServerLibraryIsPutThereWhenItIsMade() = libraries { env ->
        env.server.publishes = true
        val session = env.session()
        val server = env.shown(session, LibraryQuery.ServerPlaylists())
        ready(session)
        session.playlists.create("Christmas Dinner", listOf("song-1"), isPublic = true)
        assertEquals(listOf("Christmas Dinner"), server.names)
        advanceUntilIdle()
        assertTrue(env.server.inner.playlists.single().isPublic)
        assertEquals(listOf("Christmas Dinner"), server.names)
    }

    @Test
    fun aServerWithOneListKeepsItAsItWas() = libraries(versions = listOf(1, 2)) { env ->
        env.server.inner.add("Mine", listOf("song-1"))
        val dinner = env.server.inner.add("Dinner", listOf("song-3"), owner = "sam", isPublic = true)
        val session = env.session()
        val mine = env.shown(session, LibraryQuery.MyPlaylists())
        val server = env.shown(session, LibraryQuery.ServerPlaylists())
        ready(session)
        assertEquals(null, session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).playlistLibraries)
        assertEquals(listOf("Dinner", "Mine"), mine.names)
        assertEquals(emptyList(), server.names)
        val row = mine.playlist(dinner.id)
        assertFalse(row.keepable || row.mayPublish || row.editable)
        val own = mine.last().items.filterIsInstance<LibraryItem.Playlist>().single { it.name == "Mine" }
        assertTrue(own.editable && own.mayRename && own.mayDelete)
        assertFalse(own.mayPublish)
    }

    @Test
    fun aServerThatLearnsOfTwoLibrariesIsReadAgainForWhatItSaysOfEach() = libraries(versions = listOf(1, 2)) { env ->
        val mix = env.server.inner.add("Mix", listOf("song-1"))
        env.server.publishes = true
        val session = env.session()
        val mine = env.shown(session, LibraryQuery.MyPlaylists())
        ready(session)
        assertFalse(mine.playlist(mix.id).mayPublish)
        env.server.versions = listOf(1, 2, 3, 4)
        session.setOnline(false)
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(listOf("Mix"), mine.names, "never away in between")
        assertTrue(mine.all { it.items.isEmpty() || (it.items.single() as LibraryItem.Playlist).inMyLibrary })
        assertTrue(mine.playlist(mix.id).mayPublish)
    }

    @Test
    fun whatIsTypedOnAPageHidesNothingInTheSameListElsewhere() = libraries { env ->
        env.server.inner.add("Mine", listOf("song-1"))
        env.server.inner.add("Summer", listOf("song-2"))
        env.server.inner.add("Dinner", listOf("song-3"), owner = "sam", isPublic = true)
        val session = env.session()
        val sidebar = env.shown(session, LibraryQuery.MyPlaylists())
        val page = env.shown(session, LibraryQuery.MyPlaylists(isPage = true))
        val server = env.shown(session, LibraryQuery.ServerPlaylists(isPage = true))
        ready(session)
        session.reader.changeLibraryDepth { it.cache.setLibraryCategory("playlists", "title", "text:sum") }
        assertEquals(listOf("Summer"), page.names)
        assertEquals(listOf("Mine", "Summer"), sidebar.names)
        assertEquals(listOf("Dinner"), server.names, "each library's page has its own")
        session.reader.changeLibraryDepth { it.cache.setLibraryCategory("server.playlists", "title", "text:sum") }
        assertEquals(emptyList(), server.names)
    }

    @Test
    fun aPlaylistIsNeverAFavouriteAndNeverRated() = libraries { env ->
        val mix = env.server.inner.add("Mix", listOf("song-1"))
        val session = env.session()
        env.shown(session, LibraryQuery.MyPlaylists())
        ready(session)
        val target = LibraryEntityRef(LibraryEntityKind.Playlist, mix.id)
        assertEquals(MutationRecord.Invalid, session.favourites.setFavourite(target, true))
        assertEquals(MutationRecord.Invalid, session.favourites.setRating(target, 5))
        assertEquals(0L, session.favourites.pendingCount())
    }
}
