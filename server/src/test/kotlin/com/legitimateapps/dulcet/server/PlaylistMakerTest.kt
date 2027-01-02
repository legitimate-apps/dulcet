package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary
import com.legitimateapps.dulcet.server.playlists.PlaylistMaker
import com.legitimateapps.dulcet.server.v1.*
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.util.UUID
import kotlin.io.path.writeText
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Playlists made on request, with a scripted worker where a model would be: what it is given, what it may do, and what becomes of its list. */
class PlaylistMakerTest {
    private fun mbid(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private fun world(block: suspend HomeStorefrontTest.World.() -> Unit) = HomeStorefrontTest().world(block)
    private val app = setOf("catalog:read", "user:read", "user:write", "user:delete")

    /** Six artists with twelve songs each, "R1 song 1" by A1 onwards, better known the higher their number. */
    private fun HomeStorefrontTest.World.music() {
        for (n in 1..6) { artist("A$n", mbid(n)); album("R$n", "A$n", songs = 12, listeners = 1000L * n, genre = if (n % 2 == 0) "Rock" else "House") }
        ready()
    }
    private class Reply(val status: Int, val body: JsonObject)
    private suspend fun HttpClient.ask(method: HttpMethod, path: String, token: String, body: JsonObject? = null): Reply {
        val response = request("/dulcet/v1$path") { this.method = method; bearerAuth(token); if (body != null) { contentType(ContentType.Application.Json); setBody(body.toString()) } }
        return Reply(response.status.value, response.bodyAsText().let { if (it.startsWith("{")) Json.parseToJsonElement(it).jsonObject else j() })
    }
    private suspend fun HttpClient.get(path: String, token: String) = ask(HttpMethod.Get, path, token)
    private suspend fun HttpClient.post(path: String, token: String, body: JsonObject = j()) = ask(HttpMethod.Post, path, token, body)
    private fun JsonObject.said(name: String) = getValue(name).jsonPrimitive.content
    private fun JsonObject.each(name: String) = getValue(name).jsonArray.map { it.jsonObject }

    private val makers = j("makers" to listOf(j("id" to "test", "name" to "Test maker")))
    /** Fetches a job and lets [work] call its tools, as a model would. */
    private suspend fun HttpClient.serve(token: String, say: String = "Done.", work: suspend (JsonObject, suspend (String, JsonObject) -> String) -> Unit = { _, _ -> }): String {
        val claimed = post("/playlist-jobs/claim", token, makers); assertEquals(200, claimed.status); val job = claimed.body
        work(job) { tool, args -> tool(job, tool, args) }
        return post("/playlist-jobs/${job.said("id")}/finish", token, j("outcome" to "done", "text" to say)).body.said("state")
    }
    private suspend fun HttpClient.tool(job: JsonObject, tool: String, args: JsonObject): String {
        val tools = job.getValue("tools").jsonObject
        val answer = post("/playlist-jobs/${job.said("id")}/mcp", tools.said("token"), j("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call", "params" to j("name" to tool, "arguments" to args)))
        assertEquals(200, answer.status); return answer.body.getValue("result").jsonObject.each("content")[0].said("text")
    }
    private suspend fun HttpClient.numbers(job: JsonObject, vararg titles: String): List<Int> = tool(job, "look_up", j("songs" to titles.toList())).lines().map { it.substringBefore(' ').toInt() }.also { assertEquals(titles.size, it.size) }
    private fun list(numbers: List<Int>, title: String = "By the maker") = j("title" to title, "description" to "A line", "songs" to numbers.map { j("n" to it, "note" to "note $it") }, "missing" to listOf(j("artist" to "Nobody", "title" to "Nothing")))
    private suspend fun HttpClient.items(playlist: String, token: String) = get("/playlists/$playlist/items?limit=500", token).body.each("items").map { it.said("itemId") }
    private fun HomeStorefrontTest.World.worker(user: User) = ctx.apiAuth.bootstrapPersonal(user, setOf(PlaylistMaker.MAKE))
    private fun HomeStorefrontTest.World.token(user: User) = ctx.apiAuth.bootstrapPersonal(user, app)

    @Test fun `a request becomes an ordinary playlist with notes, and finishing again changes nothing`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); annotate(alice, "song", "R1/1", plays = 40); val token = token(alice); val worker = worker(alice)
        testApplication {
            application { dulcetModule(ctx) }
            assertEquals(emptyList(), client.get("/me/playlist-maker", token).body.each("makers"), "nobody has offered to make playlists yet")
            val created = client.post("/me/playlist-recipes", token, j("request" to "Songs to cook to by A3, an hour.", "make" to true))
            assertEquals(201, created.status); assertEquals("waiting", created.body.said("state")); val id = created.body.said("id")
            assertEquals("waiting", client.post("/me/playlist-recipes/$id/make", token, j("request" to "Something else")).body.said("state"), "asking again while it waits adds nothing")
            assertEquals(409, client.ask(HttpMethod.Patch, "/me/playlist-recipes/$id", token, j("request" to "Something else")).status)
            lateinit var job: JsonObject
            val state = client.serve(worker) { given, _ ->
                job = given
                assertEquals("make", given.said("kind"))
                assertContains(given.said("prompt"), "Songs to cook to by A3, an hour.")
                assertContains(given.said("prompt"), "Everything I have by A3"); assertContains(given.said("system"), "R1 song 1 (40)")
                val names = client.post("/playlist-jobs/${given.said("id")}/mcp", given.getValue("tools").jsonObject.said("token"), j("jsonrpc" to "2.0", "id" to 1, "method" to "tools/list")).body.getValue("result").jsonObject.each("tools").map { it.said("name") }
                assertEquals(setOf("look_up", "songs_by_artist", "find_songs", "similar", "lyrics", "my_listening", "check_order", "save_playlist"), names.toSet())
                val songs = client.numbers(given, "A3 – R3 song 2", "A1 – R1 song 1")
                val working = client.get("/me/playlist-recipes/$id", token).body
                assertEquals("working", working.said("state")); assertEquals(JsonPrimitive(13), working.getValue("progress").jsonObject["considered"], "the twelve by A3 that came with the request, and one looked up")
                assertContains(client.tool(given, "save_playlist", list(songs + songs[0])), "Not saved."); assertContains(client.tool(given, "save_playlist", list(listOf(99_999))), "Not saved.")
                assertContains(client.tool(given, "save_playlist", list(songs)), "Saved")
                assertEquals(emptyList(), client.get("/playlists", token).body.each("items"), "the list counts when the maker is through, not before")
            }
            assertEquals("done", state)
            val made = client.get("/me/playlist-recipes/$id", token).body; val playlist = made.said("playlistId")
            assertEquals("made", made.said("state")); assertEquals("By the maker", made.said("title")); assertEquals(listOf("R3/2", "R1/1"), client.items(playlist, token))
            assertEquals(listOf("R3/2", "R1/1"), made.each("notes").map { it.said("trackId") }); assertTrue(made.each("notes").all { it.said("note").startsWith("note ") }); assertEquals("Nothing", made.each("missing").single().said("title"))
            assertEquals("done", client.post("/playlist-jobs/${job.said("id")}/finish", worker, j("outcome" to "failed")).body.said("state"))
            assertEquals(401, client.post("/playlist-jobs/${job.said("id")}/mcp", job.getValue("tools").jsonObject.said("token"), j("jsonrpc" to "2.0", "id" to 1, "method" to "tools/list")).status, "the job's token ends with the job")
            assertEquals(listOf("R3/2", "R1/1"), client.items(playlist, token))
            val rest = client.rest("getPlaylist", "alice", "password", "id" to playlist)["playlist"]!!.jsonObject; assertEquals("By the maker", rest.said("name"))
            assertEquals(204, client.ask(HttpMethod.Delete, "/playlists/$playlist", token).status); assertEquals(404, client.get("/me/playlist-recipes/$id", token).status, "a request goes with its playlist")
        }
    }

    @Test fun `a worker's token fetches jobs and opens nothing else, and a job's token opens only that job`() = world {
        val alice = ctx.users.create("alice", "password", false); val bob = ctx.users.create("bob", "password", false); music(); val token = token(alice); val worker = worker(alice); val others = worker(bob)
        testApplication {
            application { dulcetModule(ctx) }
            val one = client.post("/me/playlist-recipes", token, j("request" to "One", "make" to true)).body.said("id"); client.post("/me/playlist-recipes", token, j("request" to "Two", "make" to true))
            for (path in listOf("/me/playlist-maker", "/me/playlist-recipes", "/me/playlist-recipes/$one", "/me/playlist-recipes/$one/ingredients", "/playlists", "/tracks", "/me/library")) assertEquals(403, client.get(path, worker).status, path)
            for (path in listOf("/me/playlist-recipes", "/me/playlist-recipes/$one/make", "/me/playlist-recipes/$one/cancel", "/me/playlist-recipes/$one/undo", "/playlists")) assertEquals(403, client.post(path, worker, j("request" to "x", "name" to "x")).status, path)
            assertEquals(403, client.post("/playlist-jobs/claim", token, makers).status, "the app's token fetches no jobs")
            // Bob's worker finds only what Bob asked for, which is nothing but his first ideas.
            assertEquals("ideas", client.post("/playlist-jobs/claim", others, makers).body.said("kind"))
            val first = client.post("/playlist-jobs/claim", worker, makers).body; val second = client.post("/playlist-jobs/claim", worker, makers).body
            val key = first.getValue("tools").jsonObject.said("token"); val ping = j("jsonrpc" to "2.0", "id" to 1, "method" to "ping")
            assertEquals(200, client.post("/playlist-jobs/${first.said("id")}/mcp", key, ping).status)
            assertEquals(401, client.post("/playlist-jobs/${second.said("id")}/mcp", key, ping).status); assertEquals(401, client.post("/playlist-jobs/${first.said("id")}/mcp", worker, ping).status)
            for (path in listOf("/me/playlist-recipes", "/tracks", "/me")) assertEquals(401, client.get(path, key).status, path)
            assertEquals(401, client.post("/playlist-jobs/claim", key, makers).status); assertEquals(401, client.post("/mcp", key, ping).status)
            assertEquals(404, client.post("/playlist-jobs/${first.said("id")}/finish", others, j("outcome" to "done")).status, "another account's worker cannot hand it back")
            assertEquals(404, client.post("/playlist-jobs/${first.said("id")}/alive", others).status)
            assertEquals(404, client.get("/me/playlist-recipes/$one", token(bob)).status)
        }
    }

    @Test fun `a made playlist in the Server Library is updated only with the right to change it there`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); val token = token(alice); val worker = worker(alice)
        fun right(given: Boolean) = ctx.apiUsers.update(alice.id, j("permissions" to j("publishPlaylists" to given)))
        testApplication {
            application { dulcetModule(ctx) }
            val id = client.post("/me/playlist-recipes", token, j("request" to "Two songs", "make" to true)).body.said("id")
            client.serve(worker) { job, tool -> tool("save_playlist", list(client.numbers(job, "A1 – R1 song 1", "A2 – R2 song 1"))) }
            val playlist = client.get("/me/playlist-recipes/$id", token).body.said("playlistId"); right(true)
            assertEquals(200, client.ask(HttpMethod.Patch, "/playlists/$playlist", token, j("visibility" to "public")).status)
            assertEquals(202, client.post("/me/playlist-recipes/$id/make", token).status)
            val state = client.serve(worker) { job, tool -> assertContains(tool("save_playlist", list(client.numbers(job, "A3 – R3 song 1"))), "Saved"); right(false) }
            assertEquals("failed", state); assertEquals("not-allowed", client.get("/me/playlist-recipes/$id", token).body.said("problem")); assertEquals(listOf("R1/1", "R2/1"), client.items(playlist, token))
            assertEquals(403, client.post("/me/playlist-recipes/$id/make", token).status); assertEquals("made", client.get("/me/playlist-recipes/$id", token).body.said("state"))
        }
    }

    @Test fun `an update keeps what was put in by hand, leaves out what was taken out, and can be undone once`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); val token = token(alice); val worker = worker(alice)
        testApplication {
            application { dulcetModule(ctx) }
            val id = client.post("/me/playlist-recipes", token, j("title" to "Four", "request" to "Four songs", "make" to true)).body.said("id")
            client.serve(worker) { job, tool -> tool("save_playlist", list(client.numbers(job, "A1 – R1 song 1", "A2 – R2 song 1", "A3 – R3 song 1", "A4 – R4 song 1"), "Four")) }
            val playlist = client.get("/me/playlist-recipes/$id", token).body.said("playlistId")
            // By hand, and over /rest as another app would: the second song goes, one of their own comes.
            client.rest("updatePlaylist", "alice", "password", "playlistId" to playlist, "songIndexToRemove" to "1", "songIdToAdd" to "R5/5", "name" to "My name for it")
            assertEquals(listOf("R1/1", "R3/1", "R4/1", "R5/5"), client.items(playlist, token))
            // One of the songs was added by somebody else, and stays theirs through an update that drops it and an undo that brings it back.
            val bob = ctx.users.create("bob", "password", false)
            fun added(list: String = playlist) = ctx.apiUserData.adders(list).let { by -> ctx.apiUserData.lines(list).map { (entry, track) -> track + when (by[entry]) { alice.id -> " alice"; bob.id -> " bob"; else -> " nobody" } } }
            ctx.db.write { execute("UPDATE api_playlist_adder SET user_id=? WHERE playlist_id=? AND entry_id=?", bob.id, playlist, ctx.apiUserData.lines(playlist).first { it.second == "R3/1" }.first) }
            assertEquals(listOf("R1/1 alice", "R3/1 bob", "R4/1 alice", "R5/5 alice"), added())
            // New music by an artist in the list, and by one that isn't.
            ctx.db.write { execute("UPDATE track SET created=? WHERE id IN ('R1/10','R1/11','R6/1')", System.currentTimeMillis() + 60_000); execute("INSERT OR REPLACE INTO meta(key,value) VALUES('last_scan','later')") }
            val given = client.get("/me/playlist-recipes/$id/ingredients", token).body.each("items").associateBy { it.said("kind") }
            assertEquals(JsonPrimitive(4), given.getValue("now")["count"]); assertEquals(JsonPrimitive(3), given.getValue("new")["count"], "two of A1's are new, and one of A6's"); assertContains(given.getValue("new").said("text"), "R1 song 10")
            assertEquals("update", client.post("/me/playlist-recipes/$id/make", token).body.said("kind"))
            val state = client.serve(worker) { job, tool ->
                assertContains(job.said("prompt"), "I took out: A2 – R2 song 1"); assertContains(job.said("prompt"), "· I put this in myself"); assertContains(job.said("prompt"), "R1 song 10"); assertContains(job.said("prompt"), "“My name for it”")
                val (a, b, c, mine, gone, new) = client.numbers(job, "A1 – R1 song 1", "A3 – R3 song 1", "A4 – R4 song 1", "A5 – R5 song 5", "A2 – R2 song 1", "A1 – R1 song 10")
                assertContains(tool("save_playlist", list(listOf(a, b, c, new))), "I put this in myself"); assertContains(tool("save_playlist", list(listOf(a, mine, gone))), "I took this out myself")
                assertContains(tool("save_playlist", j("title" to "Other", "songs" to listOf(j("n" to new, "note" to "new here"), j("n" to a), j("n" to mine), j("n" to c)))), "Saved")
                assertEquals(listOf("R1/1", "R3/1", "R4/1", "R5/5"), client.items(playlist, token), "the old list stays until the new one is saved")
            }
            assertEquals("done", state); assertEquals(listOf("R1/10", "R1/1", "R5/5", "R4/1"), client.items(playlist, token))
            val updated = client.get("/me/playlist-recipes/$id", token).body
            assertEquals("My name for it", client.get("/playlists/$playlist", token).body.said("name"), "their own name stays"); assertEquals(JsonPrimitive(true), updated["canUndo"])
            assertEquals(mapOf("R1/10" to "new here", "R4/1" to updated.each("notes").first { it.said("trackId") == "R4/1" }.said("note")), updated.each("notes").associate { it.said("trackId") to it.said("note") }.filterKeys { it != "R1/1" }, "a song that stays keeps its note")
            client.rest("updatePlaylist", "alice", "password", "playlistId" to playlist, "name" to "Since then")
            val undone = client.post("/me/playlist-recipes/$id/undo", token)
            assertEquals(200, undone.status); assertEquals(listOf("R1/1", "R3/1", "R4/1", "R5/5"), client.items(playlist, token)); assertEquals(JsonPrimitive(false), undone.body["canUndo"])
            assertEquals(listOf("R1/1 alice", "R3/1 bob", "R4/1 alice", "R5/5 alice"), added())
            ctx.apiUserData.put("back", alice, "Put back", "", listOf("R1/1", "R3/1", "R4/1"), adders = listOf(bob.id, null, "an account that is gone"))
            assertEquals(listOf("R1/1 bob", "R3/1 nobody", "R4/1 nobody"), added("back"), "nobody known stays nobody")
            assertEquals(409, client.post("/me/playlist-recipes/$id/undo", token).status)
            // Taken out once stays out, also after an undo and another update.
            client.post("/me/playlist-recipes/$id/make", token)
            client.serve(worker) { job, tool -> assertContains(job.said("prompt"), "I took out: A2 – R2 song 1"); assertContains(job.said("prompt"), "· I put this in myself"); tool("save_playlist", list(client.numbers(job, "A1 – R1 song 1", "A5 – R5 song 5", "A6 – R6 song 1"))) }
            assertEquals("Since then", client.get("/playlists/$playlist", token).body.said("name"), "a name of theirs stays through an undo and every update after")
            client.rest("updatePlaylist", "alice", "password", "playlistId" to playlist, "songIdToAdd" to "R2/2")
            assertEquals(JsonPrimitive(false), client.get("/me/playlist-recipes/$id", token).body["canUndo"], "an update they have worked on since is not thrown away"); assertEquals(409, client.post("/me/playlist-recipes/$id/undo", token).status)
        }
    }

    @Test fun `what is changed by hand while an update is being made stays changed`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); val token = token(alice); val worker = worker(alice)
        testApplication {
            application { dulcetModule(ctx) }
            val id = client.post("/me/playlist-recipes", token, j("request" to "Four songs", "make" to true)).body.said("id")
            client.serve(worker) { job, tool -> tool("save_playlist", list(client.numbers(job, "A1 – R1 song 1", "A2 – R2 song 1", "A3 – R3 song 1", "A4 – R4 song 1"))) }
            val playlist = client.get("/me/playlist-recipes/$id", token).body.said("playlistId")
            client.rest("updatePlaylist", "alice", "password", "playlistId" to playlist, "songIdToAdd" to "R5/6"); client.post("/me/playlist-recipes/$id/make", token)
            val state = client.serve(worker) { job, tool ->
                assertContains(tool("save_playlist", list(client.numbers(job, "A4 – R4 song 1", "A5 – R5 song 6", "A2 – R2 song 1", "A6 – R6 song 1", "A1 – R1 song 1"))), "Saved")
                // The second song and the one put in before go, another one comes.
                client.rest("updatePlaylist", "alice", "password", "playlistId" to playlist, "songIndexToRemove" to "1", "songIndexToRemove" to "4", "songIdToAdd" to "R5/5")
            }
            assertEquals("done", state); assertEquals(listOf("R4/1", "R6/1", "R1/1", "R5/5"), client.items(playlist, token))
        }
    }

    @Test fun `many asking at once don't stop the server from reading`() = world {
        val alice = ctx.users.create("alice", "password", false); music()
        testApplication {
            application { dulcetModule(ctx) }
            withTimeout(60_000) { (1..24).map { async(Dispatchers.IO) { client.rest("getDulcetPlaylistRecipe", alice.name, "password", "id" to "artist:ar-A${1 + it % 6}") } }.awaitAll() }.forEach { assertEquals("ok", it.said("status")) }
            assertEquals("ok", client.rest("getPlaylists", "alice", "password").said("status"))
        }
    }

    @Test fun `with other words a playlist is made again in its place, and a copy stays as it was`() = world {
        val alice = ctx.users.create("alice", "password", false); val bob = ctx.users.create("bob", "password", false); music(); val token = token(alice); val worker = worker(alice)
        testApplication {
            application { dulcetModule(ctx) }
            val id = client.post("/me/playlist-recipes", token, j("request" to "First words", "make" to true)).body.said("id")
            client.serve(worker) { job, tool -> tool("save_playlist", list(client.numbers(job, "A1 – R1 song 1", "A2 – R2 song 1"), "First")) }
            val playlist = client.get("/me/playlist-recipes/$id", token).body.said("playlistId")
            val copied = client.post("/playlists/$playlist/copy", token, j("name" to "Frozen")); assertEquals(201, copied.status); val copy = copied.body.said("id")
            assertEquals("make", client.post("/me/playlist-recipes/$id/make", token, j("request" to "Never mind")).body.said("kind"))
            assertEquals("First words", client.post("/me/playlist-recipes/$id/cancel", token).body.said("request"), "cancelled words don't make it anew at the next update")
            assertEquals("make", client.post("/me/playlist-recipes/$id/make", token, j("request" to "Other words")).body.said("kind"))
            client.serve(worker) { job, tool -> assertContains(job.said("prompt"), "Other words"); assertFalse("The playlist as it is now" in job.said("prompt")); tool("save_playlist", list(client.numbers(job, "A5 – R5 song 1"), "Second")) }
            assertEquals(listOf("R5/1"), client.items(playlist, token)); assertEquals(listOf("R1/1", "R2/1"), client.items(copy, token)); assertEquals("Frozen", client.get("/playlists/$copy", token).body.said("name"))
            assertEquals("Second", client.get("/playlists/$playlist", token).body.said("name")); assertEquals("Second", client.get("/me/playlist-recipes/$id", token).body.said("title"))
            assertEquals(404, client.post("/playlists/$playlist/copy", token(bob)).status, "nobody copies what they cannot see")
            // A request can start from a playlist its owner may see, and says nothing about one they may not.
            suspend fun like(token: String) = client.post("/me/playlist-recipes", token, j("request" to "More like this", "seeds" to listOf(j("type" to "playlist", "id" to copy)))).body.said("id").let { client.get("/me/playlist-recipes/$it/ingredients", token).body.each("items") }
            like(token)[0].let { assertEquals("playlist", it.said("kind")); assertEquals("Frozen", it.said("name")); assertEquals(JsonPrimitive(2), it["count"]); assertContains(it.said("text"), "A2 – R2 song 1") }
            assertTrue(like(token(bob)).none { it.said("kind") == "playlist" || "Frozen" in it.said("text") })
            ctx.apiUsers.update(alice.id, j("permissions" to j("publishPlaylists" to true)))
            client.ask(HttpMethod.Patch, "/playlists/$playlist", token, j("visibility" to "public")); val theirs = client.post("/playlists/$playlist/copy", token(bob))
            assertEquals(201, theirs.status); assertEquals(bob.id, theirs.body.getValue("owner").jsonObject.said("id")); assertEquals("private", theirs.body.said("visibility"))
            assertEquals(listOf("More like this"), client.get("/me/playlist-recipes", token(bob)).body.each("items").map { it.said("request") }, "the request stays its owner's")
            ctx.db.write { execute("DELETE FROM track WHERE id IN ('R1/1','R2/1')") }
            assertEquals(409, client.post("/me/playlist-recipes/$id/undo", token).status); assertEquals(listOf("R5/1"), client.items(playlist, token), "an undo with no song left doesn't empty the playlist")
        }
    }

    @Test fun `a job whose worker went silent goes back in line, and counts when its list was saved`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); val token = token(alice); val worker = worker(alice)
        var now = System.currentTimeMillis(); val maker = PlaylistMaker(ctx) { now }
        try {
            fun offer() = maker.claim(alice, "worker", listOf(PlaylistMaker.MakerName("test", "Test maker")))
            fun state(id: String) = maker.get(alice, id).said("state")
            fun ask(words: String) = maker.create(alice, PlaylistMaker.Change(null, words, null, null)).said("id").also { maker.make(alice, it, PlaylistMaker.Change(null, null, null, null)) }
            val one = ask("One"); val job = offer()!!; assertEquals("working", state(one))
            now += 2 * 60_000; maker.tidy(); assertEquals("working", state(one)); assertEquals("working", maker.alive(alice, job.said("id")))
            now += 2 * 60_000; maker.tidy(); assertEquals("working", state(one), "it said it was alive two minutes ago")
            now += 4 * 60_000; maker.tidy(); assertEquals("waiting", state(one)); assertEquals("waiting", maker.finish(alice, job.said("id"), true, ""), "too late to hand it back")
            val again = offer()!!; assertEquals(job.said("id"), again.said("id")); val tools = again.getValue("tools").jsonObject
            assertNull(maker.session(job.said("id"), job.getValue("tools").jsonObject.said("token")), "the first worker's token is gone"); val session = maker.session(again.said("id"), tools.said("token"))!!
            val n = maker.call(session, "look_up", j("songs" to listOf("A1 – R1 song 1"))).first.substringBefore(' ').toInt(); assertContains(maker.call(session, "save_playlist", list(listOf(n))).first, "Saved")
            now += 4 * 60_000; maker.tidy(); assertEquals("made", state(one), "a saved list is not lost with its worker")
            // Three tries, then it says so.
            maker.make(alice, one, PlaylistMaker.Change(null, null, null, null)); assertEquals("failed", maker.finish(alice, offer()!!.said("id"), true, "I couldn't."))
            maker.get(alice, one).let { assertEquals("made", it.said("state")); assertEquals("no-playlist", it.said("problem")); assertEquals(1, it.each("notes").size) }
            val two = ask("Two"); repeat(3) { assertNotNull(offer()); now += 4 * 60_000; maker.tidy() }
            assertEquals("failed", state(two)); assertEquals("maker-stopped", maker.get(alice, two).said("problem"))
            // Cancelled while working: the worker hears it and its list no longer counts.
            val three = ask("Three"); val third = offer()!!; maker.cancel(alice, three); assertEquals("open", state(three)); assertEquals("cancelled", maker.alive(alice, third.said("id"))); assertEquals("cancelled", maker.finish(alice, third.said("id"), true, ""))
            // A server that starts again puts its running jobs back in line.
            val four = ask("Four"); assertNotNull(offer()); val restarted = PlaylistMaker(ctx) { now }.also { it.start() }
            try { assertEquals("waiting", restarted.get(alice, four).said("state")); assertEquals("One", restarted.get(alice, one).said("request")) } finally { restarted.close() }
            maker.cancel(alice, four)
            // Songs that went while the list was being made are left out of it.
            val five = ask("Five"); val fifth = offer()!!; val key = fifth.getValue("tools").jsonObject.said("token"); val open = maker.session(fifth.said("id"), key)!!
            val two2 = listOf("A2 – R2 song 1", "A3 – R3 song 1").map { maker.call(open, "look_up", j("songs" to listOf(it))).first.substringBefore(' ').toInt() }; maker.call(open, "save_playlist", list(two2))
            ctx.db.write { execute("DELETE FROM track WHERE id='R2/1'") }; assertEquals("done", maker.finish(alice, fifth.said("id"), true, "")); assertEquals(listOf("R3/1"), maker.get(alice, five).each("notes").map { it.said("trackId") })
        } finally { maker.close() }
    }

    @Test fun `ideas come once a day to somebody who listens, and what was passed on stays away`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); var now = System.currentTimeMillis(); val maker = PlaylistMaker(ctx) { now }; val makers = listOf(PlaylistMaker.MakerName("test", "Test maker"))
        fun ideas(vararg titles: String) = "Here:\n" + j("ideas" to titles.map { j("title" to it, "request" to "Songs to cook to", "because" to "R1 song 1 keeps returning", "songs" to listOf("R1 song 1 – A1", "R2 song 1 - A2", "Nowhere To Be Found – A1")) })
        fun titles() = maker.list(alice).map { it.said("title") }
        try {
            val job = maker.claim(alice, "worker", makers)!!; assertEquals("ideas", job.said("kind")); assertEquals(JsonNull, job["tools"]); assertContains(job.said("prompt"), "Artists here with the most songs")
            assertEquals("done", maker.finish(alice, job.said("id"), true, ideas("Kitchen Soul", "Night Drive"))); assertEquals(listOf("Kitchen Soul", "Night Drive"), titles()); assertEquals(listOf("R1/1", "R2/1"), maker.list(alice)[0].each("seeds").map { it.said("id") }, "the songs it names that are here")
            assertNull(maker.claim(alice, "worker", makers), "nothing is due"); now += 25 * 3_600_000L; assertNull(maker.claim(alice, "worker", makers), "they haven't listened since")
            ctx.db.write { execute("INSERT INTO annotation(user_id,item_type,item_id,play_count,played) VALUES(?,'song','R1/1',1,?)", alice.id, now - 1000) }
            maker.pass(alice, maker.list(alice)[0].said("id")); assertEquals(listOf("Night Drive"), titles())
            val next = maker.claim(alice, "worker", makers)!!; assertContains(next.said("prompt"), "Kitchen Soul"); maker.finish(alice, next.said("id"), true, ideas("kitchen soul", "Night Drive", "Something New"))
            assertEquals(listOf("Something New", "Night Drive"), titles()); now += 5 * 24 * 3_600_000L; assertEquals(listOf("Something New"), titles(), "an outline that has had its time is gone, but the last ideas stay")
            // An answer that isn't one changes nothing and isn't asked for again at once.
            ctx.db.write { execute("UPDATE annotation SET played=?", now - 1000) }; val last = maker.claim(alice, "worker", makers)!!; assertEquals("failed", maker.finish(alice, last.said("id"), true, "I'd rather not.")); assertNull(maker.claim(alice, "worker", makers))
        } finally { maker.close() }
    }

    @Test fun `every artist with enough songs has an outline of their own, and new songs by them are counted`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); artist("Few", mbid(9)); album("Small", "Few", songs = 3); val token = token(alice); val worker = worker(alice)
        testApplication {
            application { dulcetModule(ctx) }
            val outline = client.get("/me/playlist-recipes/artist:ar-A1", token).body
            assertEquals("open", outline.said("state")); assertEquals("A1 Essentials", outline.said("title")); assertEquals("ar-A1", outline.each("seeds").single().said("id")); assertEquals(404, client.get("/me/playlist-recipes/artist:ar-Few", token).status)
            assertEquals(emptyList(), client.get("/me/playlist-recipes", token).body.each("items"), "reading an outline stores nothing")
            val given = client.get("/me/playlist-recipes/artist:ar-A1/ingredients", token).body.each("items"); assertEquals("A1", given[0].said("name")); assertEquals(JsonPrimitive(12), given[0]["count"]); assertEquals(listOf("artist", "listening", "library", "instructions"), given.map { it.said("kind") })
            assertEquals(202, client.post("/me/playlist-recipes/artist:ar-A1/make", token).status)
            client.serve(worker) { job, tool -> assertContains(job.said("prompt"), "Call it “A1 Essentials”."); tool("save_playlist", list(client.numbers(job, "A1 – R1 song 1", "A1 – R1 song 2"), "Something else")) }
            val made = client.get("/me/playlist-recipes/artist:ar-A1", token).body; assertEquals("made", made.said("state")); assertEquals("A1 Essentials", client.get("/playlists/${made.said("playlistId")}", token).body.said("name"), "the name on the outline is the name of the playlist")
            assertEquals(JsonPrimitive(0), made["newSongs"])
            ctx.db.write { execute("UPDATE track SET created=? WHERE id IN ('R1/2','R1/3','R1/4','R2/1')", System.currentTimeMillis() + 60_000); execute("INSERT OR REPLACE INTO meta(key,value) VALUES('last_scan','later')") }
            ctx.playlistMaker.libraryChanged(); ctx.playlistMaker.tidy(); assertEquals(JsonPrimitive(0), client.get("/me/playlist-recipes/artist:ar-A1", token).body["newSongs"], "not before the scans have settled")
            ctx.playlistMaker.countNow(); assertEquals(JsonPrimitive(2), client.get("/me/playlist-recipes/artist:ar-A1", token).body["newSongs"], "two by this artist that aren't in the list")
        }
    }

    @Test fun `listening from elsewhere and the listener's own words reach the maker, and an unwanted artist never comes up`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); val token = token(alice); val worker = worker(alice)
        ctx.db.write { execute("UPDATE track SET title='Duet (feat. A2)' WHERE id='R3/3'"); execute("INSERT INTO track_artist VALUES('R5/5','artist','ar-A2','A2',1)") }
        testApplication {
            application { dulcetModule(ctx) }
            assertEquals(200, client.ask(HttpMethod.Patch, "/me/playlist-maker", token, j("about" to "I cook late.", "never" to listOf("a2"), "timeZone" to "Asia/Tokyo")).status); assertEquals(400, client.ask(HttpMethod.Patch, "/me/playlist-maker", token, j("timeZone" to "Nowhere/Here")).status)
            repeat(2) { assertEquals(200, client.post("/me/playlist-maker/listening", token, j("source" to "other-player", "items" to listOf(j("artist" to "A4", "title" to "R4 song 4", "plays" to 77, "lastPlayedAt" to "2026-12-01T10:00:00Z"), j("artist" to "Somebody", "title" to "Not here", "plays" to 9)))).status) }
            assertEquals(JsonPrimitive(2), client.get("/me/playlist-maker", token).body.each("listening").single()["songs"], "told twice, counted once")
            client.post("/me/playlist-recipes", token, j("request" to "Anything", "make" to true))
            client.serve(worker) { job, tool ->
                val system = job.said("system"); assertContains(system, "I cook late."); assertContains(system, "R4 song 4 (77)"); assertContains(system, "Somebody – Not here"); assertContains(system, "A1 12"); assertFalse(Regex("\\bA2 12").containsMatchIn(system))
                assertContains(tool("look_up", j("songs" to listOf("A2 – R2 song 1"))), "I don't want this artist"); assertContains(tool("songs_by_artist", j("artists" to listOf("A2"))), "I don't want this artist")
                val all = tool("find_songs", j("per_artist" to 50, "limit" to 200)); assertFalse("A2 –" in all); assertFalse("Duet" in all); assertFalse("R5 song 5 " in all, "nor a song they sing on"); assertContains(all, "R4 song 4 ")
                tool("save_playlist", list(client.numbers(job, "A4 – R4 song 4")))
            }
            assertEquals(204, client.ask(HttpMethod.Delete, "/me/playlist-maker/listening/other-player", token).status); assertEquals(emptyList(), client.get("/me/playlist-maker", token).body.each("listening"))
        }
    }

    @Test fun `a maker asks back about a few words, and a worker hears of a job at once`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); val token = token(alice); val worker = worker(alice); val heard = java.util.concurrent.CopyOnWriteArrayList<ApiEvents.Event>()
        ctx.apiEvents.subscribe { heard.add(it) }.use {
            testApplication {
                application { dulcetModule(ctx) }
                val id = client.post("/me/playlist-recipes", token, j("request" to "something slow")).body.said("id"); assertEquals("open", client.get("/me/playlist-recipes/$id", token).body.said("state"))
                assertEquals("questions", client.post("/me/playlist-recipes/$id/questions", token).body.said("kind")); val said = heard.last { it.type == "playlistJob" }; assertEquals(alice.id, said.userId); assertEquals(setOf(PlaylistMaker.MAKE), said.scopes)
                client.serve(worker, say = """Sure. {"questions":[{"q":"Slow how?","a":["Sad","Sleepy"]},{"q":"No answers"}],"request":"Slow, sleepy songs, an hour."}""") { job, _ -> assertContains(job.said("prompt"), "They typed:\nsomething slow"); assertEquals(JsonNull, job["tools"]) }
                val asked = client.get("/me/playlist-recipes/$id", token).body; assertEquals("open", asked.said("state")); val questions = asked.getValue("questions").jsonObject
                assertEquals("Slow how?", questions.each("questions").single().said("question")); assertEquals("Slow, sleepy songs, an hour.", questions.said("request"))
                // A worker may listen for its own kind of event only.
                assertEquals(403, client.get("/events?types=queue", worker).status); assertEquals(403, client.get("/events?types=playlistJob", token).status)
            }
        }
    }

    @Test fun `over rest a listener has the same requests with the same answers`() = world {
        val alice = ctx.users.create("alice", "password", false); ctx.users.create("bob", "password", false); music(); val token = token(alice); val worker = worker(alice)
        fun said(value: JsonElement): JsonElement = when (value) { is JsonObject -> JsonObject(value.filterValues { it != JsonNull }.mapValues { said(it.value) }); is JsonArray -> JsonArray(value.map(::said)); else -> value }
        testApplication {
            application { dulcetModule(ctx) }
            suspend fun app(method: String, vararg params: Pair<String, String>, user: String = "alice") = client.rest(method, user, "password", *params)
            suspend fun recipe(method: String, vararg params: Pair<String, String>) = app(method, *params).getValue("dulcetPlaylistRecipe").jsonObject
            suspend fun recipes() = app("getDulcetPlaylistRecipes").getValue("dulcetPlaylistRecipes").jsonObject.each("recipe")
            assertTrue(app("getOpenSubsonicExtensions").each("openSubsonicExtensions").any { it.said("name") == "dulcetPlaylistMaker" })
            app("setDulcetPlaylistMaker", "about" to "I cook late.", "never" to "A2", "never" to "A6")
            val me = app("getDulcetPlaylistMaker").getValue("dulcetPlaylistMaker"); assertEquals(said(client.get("/me/playlist-maker", token).body), me); assertEquals(listOf("A2", "A6"), me.jsonObject.getValue("never").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(JsonArray(emptyList()), app("setDulcetPlaylistMaker", "never" to "").getValue("dulcetPlaylistMaker").jsonObject["never"])
            // What goes in can be read while the words are still being typed, and nothing is kept of it.
            val typed = app("getDulcetPlaylistIngredients", "request" to "Slow ones", "seed" to "artist:ar-A3").getValue("dulcetPlaylistIngredients").jsonObject.each("item")
            assertEquals("A3", typed[0].said("name")); assertContains(typed.last().said("text"), "save_playlist"); assertEquals(emptyList(), recipes())
            assertEquals("A1 Essentials", recipe("getDulcetPlaylistRecipe", "id" to "artist:ar-A1").said("title"))
            val open = recipe("saveDulcetPlaylistRecipe", "request" to "For later"); assertEquals("For now", recipe("saveDulcetPlaylistRecipe", "id" to open.said("id"), "request" to "For now").said("request"))
            assertEquals("ok", app("removeDulcetPlaylistRecipe", "id" to open.said("id")).said("status")); assertEquals(emptyList(), recipes())
            // Under an id the app made, so that it can ask again when the answer was lost on the way.
            val id = UUID.randomUUID().toString(); repeat(2) { assertEquals("waiting", recipe("makeDulcetPlaylist", "id" to id, "request" to "Slow ones", "seed" to "artist:ar-A3", "maker" to "test").said("state")) }
            assertEquals(JsonPrimitive(70), app("makeDulcetPlaylist", "id" to "one", "request" to "Slow ones").getValue("error").jsonObject["code"])
            client.serve(worker) { job, tool -> assertContains(job.said("prompt"), "Slow ones"); tool("save_playlist", list(client.numbers(job, "A3 – R3 song 1", "A3 – R3 song 2"), "Slow A3")) }
            val made = recipe("getDulcetPlaylistRecipe", "id" to id); assertEquals("made", made.said("state")); assertEquals(said(client.get("/me/playlist-recipes/$id", token).body), JsonObject(made - "covers")); assertTrue(made.getValue("covers").jsonArray.isNotEmpty()); assertEquals(listOf(id), recipes().map { it.said("id") })
            assertEquals(listOf("Slow A3"), app("getPlaylists").getValue("playlists").jsonObject.each("playlist").map { it.said("name") })
            assertEquals("update", recipe("makeDulcetPlaylist", "id" to id).said("kind")); assertEquals("made", recipe("cancelDulcetPlaylist", "id" to id).said("state"))
            assertEquals("conflict", app("undoDulcetPlaylist", "id" to id).getValue("error").jsonObject.said("reason"))
            assertEquals(JsonPrimitive(70), app("getDulcetPlaylistRecipe", "id" to id, user = "bob").getValue("error").jsonObject["code"])
        }
    }

    @Test fun `the worker in this repository runs a command for each job and is woken by the next one`() = world {
        val alice = ctx.users.create("alice", "password", false); music(); val folder = Files.createTempDirectory("playlist-maker")
        // Where a model would be: a few lines that read what it is given and use the job's tools.
        val model = folder.resolve("model.py").also { it.writeText("""
            import json, sys, urllib.request
            system, servers, extra = open(sys.argv[1], encoding="utf-8").read(), json.load(open(sys.argv[2], encoding="utf-8"))["mcpServers"], sys.argv[3]
            prompt = sys.stdin.read()
            if not servers:
                print(json.dumps({"ideas": [{"title": "An Idea", "request": "Something " + extra}]})); sys.exit()
            def call(tool, args):
                body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": tool, "arguments": args}}).encode()
                request = urllib.request.Request(servers["library"]["url"], body, dict(servers["library"]["headers"], **{"Content-Type": "application/json"}))
                with urllib.request.urlopen(request) as answer:
                    return json.loads(answer.read())["result"]["content"][0]["text"]
            wanted = [line.split("play ")[1] for line in prompt.splitlines() if line.startswith("Please play ")]
            numbers = [int(call("look_up", {"songs": [one]}).split()[0]) for one in wanted]
            call("save_playlist", {"title": "Made " + extra, "songs": [{"n": n} for n in numbers]})
            print("Done.")
        """.trimIndent()) }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { dulcetModule(ctx) }.start(wait = false)
        val log = folder.resolve("log").toFile(); var process: Process? = null
        try {
            val config = folder.resolve("config.json").also { it.writeText(j("server" to "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}", "token" to worker(alice),
                "makers" to listOf(j("id" to "scripted", "name" to "Scripted", "command" to listOf("python3", "$model", "{system}", "{mcp}"), "short" to listOf("quickly"), "long" to listOf("with care")))).toString()) }
            process = ProcessBuilder("python3", "playlist-maker/playlist_maker.py", "$config").redirectErrorStream(true).redirectOutput(log).start()
            suspend fun until(what: String, done: () -> Boolean) { val end = System.nanoTime() + 30_000_000_000; while (!done()) { if (System.nanoTime() > end) fail("$what\n${log.readText()}"); delay(20) } }
            // With nothing asked for, its first job is the day's ideas. Then it waits, and only an event ends that within a minute.
            until("no ideas") { ctx.playlistMaker.list(alice).any { it.said("request") == "Something quickly" } }
            assertEquals(listOf("Scripted"), ctx.playlistMaker.taste(alice).each("makers").map { it.said("name") }); delay(300)
            val id = ctx.playlistMaker.create(alice, PlaylistMaker.Change(null, "Two songs.\nPlease play A1 – R1 song 1\nPlease play A2 – R2 song 2", null, null)).said("id"); ctx.playlistMaker.make(alice, id, PlaylistMaker.Change(null, null, null, null))
            until("no playlist") { ctx.playlistMaker.get(alice, id).said("state") !in setOf("waiting", "working") }
            val made = ctx.playlistMaker.get(alice, id); assertEquals("made", made.said("state"), log.readText()); assertEquals("Made with care", made.said("title")); assertEquals(listOf("R1/1", "R2/2"), ctx.apiUserData.lines(made.said("playlistId")).map { it.second })
            assertFalse("dulcet_" in log.readText(), "it prints no token")
        } finally { process?.destroy(); process?.waitFor(); server.stop(0, 1000); folder.toFile().deleteRecursively() }
    }

    @Test fun `copies are one song, other takes are marked, and years come from the first release`() = world {
        artist("A1", mbid(1)); artist("A2", mbid(2)); album("Debut", "A1", songs = 8, listeners = 50_000, date = "1994-05-01", titles = { "Song $it" }); album("Best", "A1", songs = 8, listeners = 80_000, date = "2010-01-01", titles = { "Song $it" }); album("Later", "A1", songs = 5, date = "1999-01-01", titles = { listOf("Song 1 (Live)", "Song 2 (Remix)", "Intro", "Song 9 (Acoustic)", "Song 3 - Sped Up")[it - 1] })
        ctx.db.write { execute("UPDATE album SET compilation=1 WHERE id='Best'") }; album("Snow", "A2", songs = 8, genre = "Holiday", titles = { "Christmas Song $it" }); ready()
        val alice = ctx.users.create("alice", "password", false); val library = PlaylistLibrary.read(ctx, ctx.access.catalogPredicate(alice.id, "track", "t"))
        val first = library.recordings("a1", "song 1"); assertEquals(listOf(PlaylistLibrary.Kind.SONG, PlaylistLibrary.Kind.LIVE), first.map { it.kind }); assertEquals("Debut/1", first[0].track, "the album it came out on, not the collection"); assertEquals(1994, first[0].year); assertEquals(setOf("Debut/1", "Best/1"), first[0].copies.toSet()); assertEquals(first[0].n, first[1].original); assertEquals(80_000, first[0].listeners)
        assertEquals(PlaylistLibrary.Kind.REMIX, library.songOf.getValue("Later/2").kind); assertEquals(PlaylistLibrary.Kind.BETWEEN, library.songOf.getValue("Later/3").kind); assertEquals(PlaylistLibrary.Kind.ACOUSTIC, library.recording("A1", "Song 9")!!.kind); assertEquals(PlaylistLibrary.Kind.OTHER, library.songOf.getValue("Later/5").kind)
        assertEquals(8, library.artists.getValue("ar-A1").songs.size); assertTrue(library.songs.filter { it.artistId == "ar-A2" }.all { it.christmas }); assertTrue(library.songs.none { it.christmas && it.artistId == "ar-A1" })
        assertEquals(library.songs.indices.map { it + 1 }, library.songs.map { it.n })
    }
}
private operator fun <T> List<T>.component6(): T = this[5]
