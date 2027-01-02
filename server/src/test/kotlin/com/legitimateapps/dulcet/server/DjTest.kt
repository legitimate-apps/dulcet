package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.j
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import kotlin.test.*

class DjTest {
    private val root = Files.createTempDirectory("dj")
    private val cache = root.resolve("data/cache/dj")
    private val id = "abc123def456"
    private val flac = "fLaC0123456789".toByteArray()
    private val stream = "/rest/stream?u=listener&p=password&v=1&c=test&f=json&id=B/1&mix=$id"
    private val api = "/dulcet/v1/dj"
    private fun fixture(block: suspend HttpClient.(ServerContext, String) -> Unit) {
        val config = Config.load(mapOf("music" to root.resolve("music").toString(), "data" to root.resolve("data").toString()),
            mapOf("DULCET_DJ_CACHE_GB" to (flac.size * 3.5 / (1L shl 30)).toString(), "DULCET_FFMPEG" to Fixtures.ffmpeg))
        Files.createDirectories(cache)
        Files.createFile(cache.resolve("left.part"))
        Db.temporary().use { db ->
            val ctx = ServerContext(config, db)
            ctx.users.create("listener", "password", false)
            val token = ctx.apiAuth.bootstrapPersonal(ctx.users.create("worker", "password", true), setOf("dj:make"))
            db.write { execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Second','/second')") }
            FixtureDiscoverUpstream().use { upstream ->
                with(HomeStorefrontTest.World(ctx, upstream)) {
                    artist("Band", "00000000-0000-4000-8000-000000000001")
                    album("A", "Band", songs = 2, folder = 2)
                    album("B", "Band", songs = 1)
                    album("C", "Band", songs = 3)
                }
                testApplication {
                    application { dulcetModule(ctx) }
                    client.block(ctx, token)
                }
            }
        }
    }

    private suspend fun HttpResponse.obj() = Json.parseToJsonElement(bodyAsText()).jsonObject
    private suspend fun HttpClient.row(token: String, row: String = "claim", body: JsonObject = j()) = post("$api/rows/$row") {
        bearerAuth(token); contentType(ContentType.Application.Json); setBody(body.toString())
    }
    private suspend fun HttpClient.question(token: String, path: String = "claim", body: JsonObject = j()) = post("$api/questions/$path") {
        bearerAuth(token); contentType(ContentType.Application.Json); setBody(body.toString())
    }
    private suspend fun HttpClient.upload(token: String, file: String = id, bytes: ByteArray = flac) = put("$api/files/$file?from=A/1&to=B/1") {
        bearerAuth(token); contentType(ContentType.parse("audio/flac")); setBody(bytes)
    }.status.value
    private suspend fun HttpClient.app(keep: Int = 75) = rest("getDulcetDjChanges", "listener", "password", "song" to "A/1",
        "song" to "B/1", "keep" to "$keep", "from" to "4123", "gain" to "-2.5", "mix" to "${id}0").getValue("dulcetDj").jsonObject
    private fun JsonObject.change() = getValue("change").jsonArray.single().jsonObject

    /** A phone and a Mac on one account name the same app. Neither may make the other ask for ever. */
    @Test fun twoDevicesKeepTheirRows() = fixture { _, worker ->
        suspend fun other() = rest("getDulcetDjChanges", "listener", "password", "song" to "B/1", "song" to "A/1").getValue("dulcetDj").jsonObject
        suspend fun answerNext() {
            val work = row(worker).obj()
            val (from, to) = work.getValue("songs").jsonArray.map { it.jsonObject.getValue("id") }
            row(worker, work.getValue("row").jsonPrimitive.content, j("changes" to listOf(j("from" to from, "to" to to, "state" to "none"))))
        }
        row(worker); app(); other(); answerNext(); answerNext()
        repeat(2) { for (device in listOf(app(), other())) assertEquals(JsonPrimitive("none"), device.change()["state"]) }
        assertEquals(204, row(worker).status.value)
    }

    @Test fun exchange() = fixture { _, worker ->
        assertEquals(JsonPrimitive("none"), app().change()["state"])
        val work = row(worker).obj()
        assertEquals(JsonPrimitive(75), work["keep"]); assertEquals(JsonPrimitive(50), work["show"])
        assertEquals(JsonPrimitive(4123), work["from"]); assertEquals(JsonPrimitive(-2.5), work["gain"]); assertEquals(JsonPrimitive("${id}0"), work["mix"])
        val song = work.getValue("songs").jsonArray.first().jsonObject
        assertEquals(JsonPrimitive("A/1.flac"), song["path"]); assertEquals(JsonPrimitive(200000), song["duration"])
        val key = work.getValue("row").jsonPrimitive.content
        val change = j("from" to "A/1", "to" to "B/1", "state" to "ready", "id" to id, "exitAt" to 195000,
            "offset" to -500, "showsAt" to 2300, "duration" to 204000, "gain" to -1.75, "way" to "fade")
        suspend fun report() = row(worker, key, j("changes" to listOf(change))).obj()
        assertEquals(j("wanted" to true, "missing" to listOf(id)), report())
        assertEquals(JsonPrimitive("making"), app().change()["state"])
        assertEquals(204, row(worker).status.value)
        val audio = root.resolve("made.flac").also { Fixtures.track(it) }.toFile().readBytes()
        assertEquals(201, upload(worker, bytes = audio))
        assertEquals(200, upload(worker, bytes = audio))
        assertEquals(j("wanted" to true, "missing" to emptyList<String>()), report())
        assertEquals(change, app().change())
        val full = get("$stream&format=raw")
        assertEquals("audio/flac", full.contentType().toString())
        assertContentEquals(audio, full.bodyAsBytes())
        val range = get(stream) { header(HttpHeaders.Range, "bytes=2-11") }
        assertEquals(206, range.status.value); assertContentEquals(audio.copyOfRange(2, 12), range.bodyAsBytes())
        assertEquals(audio.size.toLong(), head(stream).contentLength())
        val mp3 = get("$stream&format=mp3")
        assertEquals("audio/mpeg", mp3.contentType().toString()); assertTrue(mp3.bodyAsBytes().isNotEmpty())
        coroutineScope {
            val next = async { row(worker, body = j("wait" to 5)).obj() }
            app(76)
            assertEquals(JsonPrimitive(76), next.await()["keep"])
        }
        assertEquals(JsonPrimitive(false), report()["wanted"])
    }

    @Test fun accessAndAlbumOrder() = fixture { ctx, worker ->
        val user = ctx.users.find("listener")!!
        val own = ctx.apiAuth.bootstrapPersonal(user, setOf("dj:make"))
        val other = ctx.apiAuth.bootstrapPersonal(ctx.users.create("other", "password", false), setOf("dj:make"))
        app()
        assertEquals(403, row(ctx.apiAuth.bootstrapPersonal(user, setOf("media:read"))).status.value)
        assertEquals(204, row(other).status.value)
        val work = row(own).obj()
        assertEquals(JsonNull, work.getValue("songs").jsonArray.first().jsonObject["path"])
        val key = work.getValue("row").jsonPrimitive.content
        assertEquals(JsonPrimitive(false), row(other, key, j("changes" to emptyList<String>())).obj()["wanted"])
        assertEquals(400, upload(worker, "BAD"))
        assertEquals(400, upload(worker, bytes = "junk".toByteArray()))
        assertEquals(201, upload(worker))
        suspend fun refused(url: String) {
            val result = get(url)
            assertEquals(404, result.status.value)
            assertEquals(JsonPrimitive(70), result.obj().getValue("subsonic-response").jsonObject.getValue("error").jsonObject["code"])
        }
        refused(stream.replace("B/1", "A/2"))
        refused(stream.replace(id, "bad"))
        val album = post("/rest/getDulcetDjChanges.view?u=listener&p=password&v=1&c=test&f=json") {
            contentType(ContentType.Application.FormUrlEncoded); setBody("song=A/1&song=A/2")
        }.obj().getValue("subsonic-response").jsonObject.getValue("dulcetDj").jsonObject
        assertEquals(JsonPrimitive(true), album["worker"]); assertEquals(JsonPrimitive("none"), album.change()["state"])
        ctx.apiUsers.update(user.id, j("sourceIds" to listOf("1")))
        assertTrue(ctx.access.canReadCatalog(user.id, "track", "B/1"))
        refused(stream)
        assertEquals(JsonPrimitive("none"), app().change()["state"])
    }

    @Test fun oldestUnusedGoesFirst() = fixture { _, worker ->
        for (n in 1..3) {
            assertEquals(201, upload(worker, "$id$n"))
            Files.setLastModifiedTime(cache.resolve("$id$n.json"), FileTime.fromMillis(1000L * n))
        }
        assertFalse(Files.exists(cache.resolve("left.part")))
        assertContentEquals(flac, get("${stream}1").bodyAsBytes())
        assertEquals(201, upload(worker, "${id}4"))
        assertEquals(404, get("${stream}2").status.value)
        assertFalse(Files.exists(cache.resolve("${id}2.json")))
        for (n in listOf(1, 3, 4)) assertContentEquals(flac, get("$stream$n").bodyAsBytes())
    }

    @Test fun orderQuestion() = fixture { ctx, worker ->
        val ext = rest("getOpenSubsonicExtensions", "listener", "password").getValue("openSubsonicExtensions").jsonArray
            .single { it.jsonObject["name"] == JsonPrimitive("dulcetDj") }.jsonObject
        assertEquals(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))), ext["versions"])
        val user = ctx.users.find("listener")!!
        ctx.apiUsers.update(user.id, j("sourceIds" to listOf("1")))

        // No worker answers at once.
        val cold = rest("getDulcetDjOrder", "listener", "password", "song" to "B/1", "song" to "C/1", "song" to "C/2").getValue("dulcetDjOrder").jsonObject
        assertEquals(j("worker" to false, "state" to "none", "song" to emptyList<JsonObject>()), cold)

        // Claiming questions marks a worker present for v1 too; fewer than 3 visible songs answers none at once.
        assertEquals(204, question(worker).status.value)
        assertEquals(JsonPrimitive(true), app()["worker"])
        val tooFew = rest("getDulcetDjOrder", "listener", "password", "song" to "B/1", "song" to "C/1", "song" to "A/1", "song" to "svc-1").getValue("dulcetDjOrder").jsonObject
        assertEquals(j("worker" to true, "state" to "none", "song" to emptyList<JsonObject>()), tooFew)
        assertEquals(JsonPrimitive("failed"), rest("getDulcetDjOrder", "listener", "password", "song" to "B/1", "song" to "C/1")["status"])

        coroutineScope {
            val pending = async {
                post("/rest/getDulcetDjOrder.view?u=listener&p=password&v=1&c=test&f=json") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("song=B/1&song=C/1&song=C/2&song=A/1&song=C/3&song=C/1&song=svc-1")
                }.obj().getValue("subsonic-response").jsonObject.getValue("dulcetDjOrder").jsonObject
            }
            val claimed = question(worker, body = j("wait" to 5)).obj()
            assertEquals(JsonPrimitive("order"), claimed["kind"])
            assertEquals(listOf("B/1", "C/1", "C/2", "C/3"), claimed.getValue("songs").jsonArray.map { it.jsonPrimitive.content })
            assertNull(claimed["count"]); assertNull(claimed["not"])
            assertEquals(204, question(worker).status.value)
            val qid = claimed.getValue("question").jsonPrimitive.content
            assertEquals(j("wanted" to true), question(worker, qid, j("songs" to listOf("B/1", "C/3", "made-up", "A/1", "C/1"))).obj())
            assertEquals(j("wanted" to false), question(worker, qid, j("songs" to listOf("B/1"))).obj())
            val reply = pending.await()
            assertEquals(JsonPrimitive(true), reply["worker"]); assertEquals(JsonPrimitive("ready"), reply["state"])
            assertEquals(listOf("B/1", "C/3", "C/1", "C/2", "A/1", "C/1", "svc-1"),
                reply.getValue("song").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        }

        // 2000-song order exercises 500-id SQLite chunks and stays well under 200 ms.
        val bulk = (1..2000).map { "bulk/$it" }
        ctx.db.write {
            for (id in bulk) execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
                VALUES(?,?,1,'',0,100,'S','Alb','alb','Art','art','Art','art',180,128,'flac','audio/flac',1,1,'s')""", id, "$id.flac")
        }
        val started = System.nanoTime()
        coroutineScope {
            val pending = async {
                post("/rest/getDulcetDjOrder.view?u=listener&p=password&v=1&c=test&f=json") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody(bulk.joinToString("&") { "song=$it" })
                }.obj().getValue("subsonic-response").jsonObject.getValue("dulcetDjOrder").jsonObject
            }
            val claimed = question(worker, body = j("wait" to 5)).obj()
            assertEquals(2000, claimed.getValue("songs").jsonArray.size)
            val reversed = listOf(bulk.first()) + bulk.drop(1).reversed()
            assertEquals(j("wanted" to true), question(worker, claimed.getValue("question").jsonPrimitive.content, j("songs" to reversed)).obj())
            val reply = pending.await()
            assertEquals(JsonPrimitive("ready"), reply["state"])
            assertEquals(reversed, reply.getValue("song").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1000)
    }

    @Test fun nextQuestionAndLiveAccess() = fixture { ctx, worker ->
        val user = ctx.users.find("listener")!!
        ctx.apiUsers.update(user.id, j("sourceIds" to listOf("1")))
        assertEquals(204, question(worker).status.value)
        val hidden = rest("getDulcetDjNext", "listener", "password", "id" to "A/1").getValue("dulcetDjNext").jsonObject
        assertEquals(j("worker" to true, "state" to "none", "song" to emptyList<JsonObject>()), hidden)
        assertEquals(JsonPrimitive("failed"), rest("getDulcetDjNext", "listener", "password", "id" to "B/1", "count" to "21")["status"])

        coroutineScope {
            val pending = async {
                rest("getDulcetDjNext", "listener", "password", "id" to "B/1", "count" to "2", "not" to "C/2").getValue("dulcetDjNext").jsonObject
            }
            val claimed = question(worker, body = j("wait" to 5)).obj()
            assertEquals(JsonPrimitive("next"), claimed["kind"])
            assertEquals(listOf("B/1"), claimed.getValue("songs").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(JsonPrimitive(2), claimed["count"])
            assertEquals(listOf("C/2"), claimed.getValue("not").jsonArray.map { it.jsonPrimitive.content })
            val qid = claimed.getValue("question").jsonPrimitive.content
            assertEquals(j("wanted" to true), question(worker, qid, j("songs" to listOf("B/1", "C/2", "A/1", "C/3", "C/1", "svc-1"))).obj())
            val reply = pending.await()
            assertEquals(JsonPrimitive("ready"), reply["state"])
            val songs = reply.getValue("song").jsonArray.map { it.jsonObject }
            assertEquals(listOf("C/3", "C/1"), songs.map { it.getValue("id").jsonPrimitive.content })
            assertEquals(rest("getSong", "listener", "password", "id" to "C/3").getValue("song"), songs.first())
        }

        // Access removed while the question waits is enforced before answering.
        ctx.apiUsers.update(user.id, j("sourceIds" to listOf("1", "2")))
        coroutineScope {
            val pending = async {
                get("/rest/getDulcetDjNext.view?u=listener&p=password&v=1&c=test&f=xml&id=B/1&count=2").bodyAsText()
            }
            val qid = question(worker, body = j("wait" to 5)).obj().getValue("question").jsonPrimitive.content
            ctx.apiUsers.update(user.id, j("sourceIds" to listOf("1")))
            assertEquals(j("wanted" to true), question(worker, qid, j("songs" to listOf("A/1", "C/1"))).obj())
            val xml = pending.await()
            assertTrue("state=\"ready\"" in xml && "id=\"C/1\"" in xml && "id=\"A/1\"" !in xml, xml)
        }
    }

    @Test fun questionTimeoutIsolationAndCap() = fixture { ctx, _ ->
        ctx.dj.questions.maxQuestions = 2
        val own = ctx.apiAuth.bootstrapPersonal(ctx.users.find("listener")!!, setOf("dj:make"))
        val other = ctx.apiAuth.bootstrapPersonal(ctx.users.create("other", "password", false), setOf("dj:make"))
        suspend fun waitOpen(n: Int) = withTimeout(5_000) { while (ctx.dj.questions.openCount() < n) delay(5) }

        // Another account's worker neither counts as present nor sees or answers the question.
        assertEquals(204, question(other).status.value)
        assertEquals(JsonPrimitive(false), rest("getDulcetDjNext", "listener", "password", "id" to "B/1").getValue("dulcetDjNext").jsonObject["worker"])
        assertEquals(204, question(own).status.value)

        coroutineScope {
            val waiting = async { rest("getDulcetDjOrder", "listener", "password", "song" to "B/1", "song" to "C/1", "song" to "C/2").getValue("dulcetDjOrder").jsonObject }
            waitOpen(1)
            assertEquals(204, question(other).status.value)
            val qid = question(own, body = j("wait" to 5)).obj().getValue("question").jsonPrimitive.content
            assertEquals(j("wanted" to false), question(other, qid, j("songs" to listOf("B/1", "C/2", "C/1"))).obj())
            assertEquals(j("wanted" to true), question(own, qid, j("songs" to listOf("B/1", "C/2", "C/1"))).obj())
            assertEquals(JsonPrimitive("ready"), waiting.await()["state"])
        }

        // Oldest open question gives way with none when over cap; newest is claimed first.
        coroutineScope {
            val first = async { rest("getDulcetDjNext", "listener", "password", "id" to "B/1").getValue("dulcetDjNext").jsonObject }
            waitOpen(1)
            val second = async { rest("getDulcetDjNext", "listener", "password", "id" to "C/1").getValue("dulcetDjNext").jsonObject }
            waitOpen(2)
            val third = async { rest("getDulcetDjNext", "listener", "password", "id" to "C/2").getValue("dulcetDjNext").jsonObject }
            assertEquals(JsonPrimitive("none"), first.await()["state"])
            val newest = question(own, body = j("wait" to 5)).obj()
            assertEquals(listOf("C/2"), newest.getValue("songs").jsonArray.map { it.jsonPrimitive.content })
            question(own, newest.getValue("question").jsonPrimitive.content, j("songs" to listOf("C/3")))
            val prev = question(own, body = j("wait" to 5)).obj()
            assertEquals(listOf("C/1"), prev.getValue("songs").jsonArray.map { it.jsonPrimitive.content })
            question(own, prev.getValue("question").jsonPrimitive.content, j("songs" to listOf("C/3")))
            assertEquals(JsonPrimitive("ready"), third.await()["state"])
            assertEquals(JsonPrimitive("ready"), second.await()["state"])
        }

        // A silent worker gives none after the wait, and a late answer gets wanted:false.
        ctx.dj.questions.waitMillis = 150
        coroutineScope {
            val claimed = async { question(own, body = j("wait" to 5)).obj() }
            val waiting = async { rest("getDulcetDjOrder", "listener", "password", "song" to "B/1", "song" to "C/1", "song" to "C/2").getValue("dulcetDjOrder").jsonObject }
            val qid = claimed.await().getValue("question").jsonPrimitive.content
            assertEquals(j("worker" to true, "state" to "none", "song" to emptyList<JsonObject>()), waiting.await())
            assertEquals(j("wanted" to false), question(own, qid, j("songs" to listOf("B/1", "C/2", "C/1"))).obj())
        }
    }
}
