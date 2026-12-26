package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/** Folders sorted without a connection (§29.9): what reaches the server, and that no playlist or folder is lost on the way. */
class PlaylistFoldersTest {
    /** Dulcet Server's rules for folders, beside a server with playlists. */
    private class Server(val inner: FakePlaylistServer = FakePlaylistServer()) : LibraryEndpointTransport {
        val folders = linkedMapOf<String, PlaylistFolder>()
        val places = mutableMapOf<String, String>()
        /** The change is made and its answer lost, once. */
        var loses: String? = null

        private fun answer(content: String) = LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonic":true$content}}""", "http://fixture.invalid/rest")
        private fun refusal(code: Int, reason: String) = LibraryEndpointResponse(
            200, """{"subsonic-response":{"status":"failed","version":"1.16.1","openSubsonic":true,"error":{"code":$code,"message":"$reason","reason":"$reason"}}}""", "http://fixture.invalid/rest")

        override suspend fun request(endpoint: String, parameters: Map<String, String>) = requestRepeated(endpoint, parameters.toList(), false)

        override suspend fun requestRepeated(endpoint: String, parameters: List<Pair<String, String>>, formPost: Boolean): LibraryEndpointResponse {
            fun one(name: String) = parameters.firstOrNull { it.first == name }?.second
            fun above(id: String?) = generateSequence(folders[id]) { folders[it.parent] }.map { it.id }
            val id = one("id").orEmpty()
            val answered = when (endpoint) {
                "getOpenSubsonicExtensions" -> answer(""","openSubsonicExtensions":[{"name":"dulcetPlaylistFolders","versions":[1]}]""")
                "createDulcetPlaylistFolder" -> {
                    val folder = folders.getOrPut(id) { PlaylistFolder(id, one("name")!!, one("parent")?.takeIf(folders::containsKey)) }
                    answer(""","dulcetPlaylistFolder":${Json.encodeToString(PlaylistFolder.serializer(), folder)}""")
                }
                "updateDulcetPlaylistFolder" -> {
                    val old = folders[id]; val parent = if (one("parent") == null) old?.parent else one("parent")!!.ifEmpty { null }
                    if (old == null || parent != null && parent !in folders) refusal(70, "not-found")
                    else if (id in above(parent)) refusal(0, "conflict")
                    else { folders[id] = PlaylistFolder(id, one("name") ?: old.name, parent); answer("") }
                }
                "deleteDulcetPlaylistFolder" -> {
                    folders.remove(id)?.let { gone ->
                        folders.values.filter { it.parent == id }.forEach { folders[it.id] = it.copy(parent = gone.parent) }
                        places.filterValues { it == id }.keys.toList().forEach { if (gone.parent == null) places -= it else places[it] = gone.parent!! }
                    }
                    answer("")
                }
                "moveDulcetPlaylists" -> {
                    val folder = one("folder").orEmpty()
                    if (folder.isNotEmpty() && folder !in folders) refusal(70, "not-found")
                    else { parameters.filter { it.first == "playlistId" }.forEach { (_, playlist) -> if (folder.isEmpty()) places -= playlist else places[playlist] = folder }; answer("") }
                }
                "getPlaylists" -> inner.requestRepeated(endpoint, parameters, formPost).let { said ->
                    val envelope = Json.parseToJsonElement(said.body).jsonObject["subsonic-response"]!!.jsonObject
                    val playlists = (envelope["playlists"]!!.jsonObject["playlist"] as? JsonArray).orEmpty().map { row ->
                        val folder = places[row.jsonObject["id"]!!.jsonPrimitive.content]
                        if (folder == null) row else JsonObject(row.jsonObject + ("dulcetFolder" to JsonPrimitive(folder)))
                    }
                    val sorted = JsonObject(mapOf("playlist" to JsonArray(playlists), "dulcetFolders" to JsonArray(folders.values.map { Json.encodeToJsonElement(PlaylistFolder.serializer(), it) })))
                    said.copy(body = JsonObject(mapOf("subsonic-response" to JsonObject(envelope + ("playlists" to sorted)))).toString())
                }
                else -> inner.requestRepeated(endpoint, parameters, formPost)
            }
            if (endpoint == loses) { loses = null; throw LibraryRequestFailure(DomainError.Transport.Unreachable, mayHaveArrived = true) }
            return answered
        }

        /** Each folder with the one it is in, then each playlist with its folder, by name. */
        fun sorted() = folders.values.map { "${it.name}<${folders[it.parent]?.name.orEmpty()}" }.sorted().joinToString() + " | " +
            inner.playlists.map { "${it.name}<${folders[places[it.id]]?.name.orEmpty()}" }.sorted().joinToString()
    }

    private fun LibraryPublication.sorted(): String = playlistFolders!!.let { tree ->
        tree.folders.map { "${it.name}<${tree.folder(it.parent)?.name.orEmpty()}" }.sorted().joinToString() + " | " +
            items.filterIsInstance<LibraryItem.Playlist>().map { "${it.name}<${tree.folder(tree.places[it.rawId])?.name.orEmpty()}" }.sorted().joinToString()
    }

    @Test
    fun whatIsSortedWithoutAConnectionReachesTheServerAsItWasShown() = runTest {
        val driver = createTestDriver()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        try {
            val database = DulcetDatabaseStore.open(driver)
            val cache = SeenCacheStore(database, ManualWallClock(now = 3_000_000)).bind(PlaylistEnv.BINDING)
            val server = Server()
            listOf("Runs", "Rides").forEach { server.inner.playlists += FakePlaylistServer.Playlist("id-$it", it, "listener") }
            val session = LibraryReaderSession(
                database = database.database, cache = cache, transport = server, scope = scope,
                config = LibraryReaderConfig(lookAheadMaxPerViewport = 0), formPost = true, foreground = false,
            )
            val shown = mutableListOf<LibraryPublication>()
            session.reader.open(LibraryQuery.MyPlaylists()) { shown += it }
            session.reader.connect()
            advanceUntilIdle()
            val folders = session.playlistFolders
            val refused = mutableListOf<PlaylistFolderRefusal>()
            folders.addRefusalListener(refused::add)
            assertEquals(" | Rides<, Runs<", shown.last().sorted())

            // Folders in folders, one of them moved into a later one, and a playlist that the server hasn't heard of either.
            session.setOnline(false)
            val sport = folders.create("Sport", null)!!
            val runs = folders.create("Running", sport)!!
            val slow = folders.create("Slow", runs)!!
            folders.put(listOf("id-Runs"), runs)
            val made = session.playlists.create("Walks", listOf("song-1")).localId!!
            folders.put(listOf(made, "id-Rides"), slow)
            val all = folders.create("All", null)!!
            folders.move(sport, all)
            folders.move(all, slow)
            folders.rename(slow, "Easy")
            val before = "All<, Easy<Running, Running<Sport, Sport<All | Rides<Easy, Runs<Running, Walks<Easy"
            assertEquals(before, shown.last().sorted())
            assertEquals(" | Rides<, Runs<", server.sorted())
            session.reader.reconnect()
            advanceUntilIdle()
            assertEquals(before, server.sorted())
            assertEquals(before, shown.last().sorted())
            assertEquals(0L, session.outbox.pendingCount())

            // The answer to making one is lost, and it is renamed before it is sent again.
            server.loses = "createDulcetPlaylistFolder"
            val late = folders.create("Late", all)!!
            advanceUntilIdle()
            folders.rename(late, "Later")
            advanceUntilIdle()
            assertEquals(true, server.sorted().startsWith("All<, Easy<Running, Later<All, "), server.sorted())

            // Deleting one that was moved here just before keeps what was in it, where it was shown.
            session.setOnline(false)
            folders.move(runs, late)
            folders.delete(runs)
            val after = "All<, Easy<Later, Later<All, Sport<All | Rides<Easy, Runs<Later, Walks<Easy"
            assertEquals(after, shown.last().sorted())
            session.reader.reconnect()
            advanceUntilIdle()
            assertEquals(after, server.sorted())
            assertEquals(after, shown.last().sorted())

            // Another device put Easy's folder into Easy's own: the second move of the two is refused, told, and what the server has is shown.
            session.setOnline(false)
            folders.move(sport, late)
            server.folders[late] = server.folders.getValue(late).copy(parent = sport)
            session.reader.reconnect()
            advanceUntilIdle()
            val theirs = "All<, Easy<Later, Later<Sport, Sport<All | Rides<Easy, Runs<Later, Walks<Easy"
            assertEquals(theirs, server.sorted())
            assertEquals(theirs, shown.last().sorted())
            assertEquals(listOf(PlaylistFolderRefusal("Sport", "Later")), refused)
            assertEquals(0L, session.outbox.pendingCount())
        } finally {
            scope.cancel()
            driver.close()
        }
    }

    @Test
    fun offlineFolderSwapFollowedByRenameShowsAndSendsInDependencyOrder() = runTest {
        val driver = createTestDriver()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        try {
            val database = DulcetDatabaseStore.open(driver)
            val cache = SeenCacheStore(database, ManualWallClock(now = 3_000_000)).bind(PlaylistEnv.BINDING)
            val server = Server()
            server.folders["f-outer"] = PlaylistFolder("f-outer", "Outer", null)
            server.folders["f-inner"] = PlaylistFolder("f-inner", "Inner", "f-outer")
            server.inner.playlists += FakePlaylistServer.Playlist("id-Runs", "Runs", "listener")
            server.places["id-Runs"] = "f-inner"
            val session = LibraryReaderSession(
                database = database.database, cache = cache, transport = server, scope = scope,
                config = LibraryReaderConfig(lookAheadMaxPerViewport = 0), formPost = true, foreground = false,
            )
            val shown = mutableListOf<LibraryPublication>()
            session.reader.open(LibraryQuery.MyPlaylists()) { shown += it }
            session.reader.connect()
            advanceUntilIdle()
            val folders = session.playlistFolders
            val refused = mutableListOf<PlaylistFolderRefusal>()
            folders.addRefusalListener(refused::add)
            assertEquals("Inner<Outer, Outer< | Runs<Inner", shown.last().sorted())

            session.setOnline(false)
            folders.move("f-inner", null)
            folders.move("f-outer", "f-inner")
            folders.rename("f-inner", "Top")
            val expected = "Outer<Top, Top< | Runs<Top"
            assertEquals(expected, shown.last().sorted())

            session.reader.reconnect()
            advanceUntilIdle()
            assertEquals(expected, server.sorted())
            assertEquals(expected, shown.last().sorted())
            assertEquals(emptyList(), refused)
            assertEquals(0L, session.outbox.pendingCount())
        } finally {
            scope.cancel()
            driver.close()
        }
    }
}
