package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.auth.AuthOutcome
import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.media.RequestFiles
import com.legitimateapps.dulcet.server.scan.Probe
import com.legitimateapps.dulcet.server.scan.Scanner
import com.legitimateapps.dulcet.server.v1.API_SCOPES
import com.legitimateapps.dulcet.server.v1.ApiWebhooks
import com.legitimateapps.dulcet.server.v1.Principal
import com.legitimateapps.dulcet.server.v1.WebhookResult
import com.legitimateapps.dulcet.server.v1.WebhookTransport
import com.legitimateapps.dulcet.server.v1.j
import com.legitimateapps.dulcet.server.v1.whole
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/**
 * What a request may do and what it answers belong to one state of the server, however another
 * request's change falls in between. Each test forces the order: either the request is held behind a
 * writer that has not committed, or the change is committed right before one of its statements.
 */
class RequestTransactionTest {
    private class Answer(val status: Int, val text: String, val headers: java.net.http.HttpHeaders) {
        val json: JsonObject get() = Json.parseToJsonElement(text).jsonObject
    }

    private inner class Server(val ctx: ServerContext, private val port: Int) {
        val db get() = ctx.db
        private val http = HttpClient.newHttpClient()
        val owner = ctx.users.find("owner") ?: ctx.users.create("owner", PASSWORD, true)
        val listener = ctx.users.find("listener") ?: ctx.users.create("listener", PASSWORD, false)
        fun token(user: User, scopes: Set<String> = API_SCOPES - if (user.isAdmin) emptySet() else setOf("admin", "wish:fulfil")) = ctx.apiAuth.bootstrapPersonal(user, scopes)

        fun ask(method: String, path: String, token: String? = null, body: JsonObject? = null, vararg headers: Pair<String, String>): Answer {
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it.toString()) } ?: HttpRequest.BodyPublishers.noBody())
            if (body != null) request.header("Content-Type", "application/json")
            token?.let { request.header("Authorization", "Bearer $it") }
            headers.forEach { (name, value) -> request.header(name, value) }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).let { Answer(it.statusCode(), it.body(), it.headers()) }
        }

        fun rest(method: String, user: User, vararg params: Pair<String, String>): JsonObject {
            val query = (listOf("u" to user.name, "p" to PASSWORD, "v" to "1.16.1", "c" to "test", "f" to "json") + params).joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, Charsets.UTF_8)}" }
            return ask("GET", "/rest/$method?$query").json["subsonic-response"]!!.jsonObject
        }

        /** Sends [request] while [change] is written but not committed, and commits once the request waits to write. */
        fun behind(change: Db.Session.() -> Unit, request: () -> Answer): Answer {
            val changed = CountDownLatch(1)
            val writer = CompletableFuture.supplyAsync({
                db.write { change(); changed.countDown(); awaitThat("the request waits to write") { db.writers().hasQueuedThreads() } }
            }, { thread(block = it::run) })
            assertTrue(changed.await(60, TimeUnit.SECONDS))
            return try { request() } finally { writer.get(60, TimeUnit.SECONDS) }
        }

        /** Runs [change] on a connection of its own when [request] is about to run the first statement containing [before]. */
        fun justBefore(before: String, change: List<String>, request: () -> Answer): Answer {
            val done = AtomicBoolean()
            var changed = Result.success(Unit)
            val writing = HashMap<Thread, Boolean>()
            db.workObserver = object : Db.WorkObserver {
                override fun transaction(write: Boolean) { writing[Thread.currentThread()] = write }
                override fun statement(sql: String) {
                    if (before !in sql || writing[Thread.currentThread()] != false || !done.compareAndSet(false, true)) return
                    // Db calls this holding the observer. Waiting lets go of it, so that a write of the server's own that has begun can end first.
                    var ended = false
                    thread {
                        val result = runCatching { DriverManager.getConnection("jdbc:sqlite:${db.file}").use { other -> other.createStatement().use { statement -> change.forEach(statement::execute) } } }
                        synchronized(this) { changed = result; ended = true; (this as Object).notifyAll() }
                    }
                    while (!ended) (this as Object).wait()
                }
            }
            try { return request().also { assertTrue(done.get(), "The request never ran: $before"); changed.getOrThrow() } } finally { db.workObserver = null }
        }

        /** Runs [during] while a write is going on that ends only afterwards. */
        fun whileWriting(during: () -> Unit) {
            val writing = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val writer = thread { db.write { execute("UPDATE meta SET value=value WHERE key='nothing'"); writing.countDown(); finish.await(120, TimeUnit.SECONDS) } }
            writing.await()
            try { during() } finally { finish.countDown(); writer.join() }
        }
    }

    private fun Db.writers() = Db::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(this) as ReentrantLock
    private fun awaitThat(what: String, condition: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!condition()) { check(System.nanoTime() < until) { "Timed out: $what" }; Thread.sleep(2) }
    }
    private fun <T> promptly(work: () -> T): T = CompletableFuture.supplyAsync(work, { thread(isDaemon = true, block = it::run) }).get(20, TimeUnit.SECONDS)

    private fun serving(context: ServerContext = Fixtures.context(createTempDirectory("request-transaction")), test: Server.() -> Unit) = context.use { ctx ->
        ctx.db.use {
            ctx.db.write {
                for (i in 1..3) execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
                    VALUES(?,?,1,'',0,10,?,'Album','album','Artist','artist','Artist','artist',60,100000,'flac','audio/flac',1,1,?)""", "t$i", "$i.flac", "Track $i", "track $i")
                execute("INSERT INTO album(id,name,sort_name,album_artist,artist_id,compilation,song_count,duration,size,created,search) VALUES('album','Album','Album','Artist','artist',0,3,180,30,1,'album')")
                execute("INSERT INTO artist(id,name,sort_name,album_count,song_count,search) VALUES('artist','Artist','Artist',1,3,'artist')")
                execute("INSERT INTO album_artist(album_id,artist_id,name,position) VALUES('album','artist','Artist',0)")
                for (i in 1..3) for (role in listOf("artist", "albumartist")) execute("INSERT INTO track_artist(track_id,role,artist_id,name,position) VALUES(?,?,'artist','Artist',0)", "t$i", role)
            }
            runServer(ctx, test)
        }
    }

    private fun runServer(ctx: ServerContext, test: Server.() -> Unit) {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") { dulcetModule(ctx) }.start(wait = false)
        try { Server(ctx, runBlocking { server.engine.resolvedConnectors().first().port }).test() } finally { server.stop(0, 1000) }
    }

    private fun Server.playlist(owner: User, id: String = "list", public: Boolean = true, vararg tracks: String) = db.write {
        execute("INSERT INTO playlist(id,owner_id,name,comment,public,created,changed) VALUES(?,?,'List','',?,1,1)", id, owner.id, public)
        tracks.forEachIndexed { index, track -> execute("INSERT INTO playlist_track VALUES(?,?,?)", id, index, track) }
    }
    private fun Db.Session.revokeAll(user: User) { execute("UPDATE api_grant SET revoked=1 WHERE user_id=?", user.id) }

    // A. Who is asking, in the transaction that acts on it.

    @Test fun aPasswordResetIsNotUndoneByAChangeCheckedAgainstTheOldPassword() = serving {
        val token = token(listener)
        val answer = behind({ ctx.users.setPassword("listener", "reset-by-the-owner") }) {
            ask("POST", "/dulcet/v1/me/password", token, j("currentPassword" to PASSWORD, "newPassword" to "chosen-by-the-thief"))
        }
        assertEquals(401, answer.status)
        assertIs<AuthOutcome.Ok>(ctx.users.authenticateDulcet("listener", "reset-by-the-owner"))
        assertEquals(AuthOutcome.WrongCredentials, ctx.users.authenticateDulcet("listener", "chosen-by-the-thief"))
    }

    @Test fun aPasswordChangedMeanwhileRefusesTheOneThatWasVerified() = serving {
        val token = token(listener)
        val answer = behind({
            // The same grant goes on, as with keepTokens: only the password itself says no.
            val other = com.legitimateapps.dulcet.server.auth.SlowHash.hash("another-password")
            execute("UPDATE user SET password_hash=? WHERE id=?", other, listener.id)
            execute("UPDATE api_grant SET password_stamp=? WHERE user_id=?", other, listener.id)
        }) { ask("POST", "/dulcet/v1/me/password", token, j("currentPassword" to PASSWORD, "newPassword" to "chosen-by-the-thief")) }
        assertEquals(403, answer.status)
        assertIs<AuthOutcome.Ok>(ctx.users.authenticateDulcet("listener", "another-password"))
    }

    @Test fun anAdministratorDemotedMeanwhileManagesNobody() = serving {
        val second = ctx.users.create("second", PASSWORD, true)
        for ((method, path, body) in listOf(
            Triple("PATCH", "/dulcet/v1/users/${listener.id}", j("roles" to listOf("admin"))),
            Triple("POST", "/dulcet/v1/users", j("username" to "invited", "password" to PASSWORD, "roles" to listOf("admin"))),
            Triple("DELETE", "/dulcet/v1/users/${listener.id}", null),
        )) {
            db.write { execute("UPDATE user SET is_admin=1 WHERE id=?", second.id) }
            val token = token(second)
            val answer = behind({ execute("UPDATE user SET is_admin=0 WHERE id=?", second.id) }) { ask(method, path, token, body) }
            assertEquals(401, answer.status, "$method $path")
        }
        assertEquals(listOf("listener" to false, "owner" to true, "second" to false), ctx.users.all().map { it.name to it.isAdmin })
    }

    @Test fun aRevokedTokenNeitherDeletesTheAccountNorMakesTokensNorWritesAnything() = serving {
        for ((method, path, body) in listOf(
            Triple("DELETE", "/dulcet/v1/me", null),
            Triple("POST", "/dulcet/v1/me/tokens", j("name" to "More", "scopes" to listOf("user:read"), "expiresInDays" to 1)),
            Triple("PATCH", "/dulcet/v1/me", j("displayName" to "Somebody else")),
            Triple("PUT", "/dulcet/v1/me/favorites/t1", null),
            Triple("POST", "/dulcet/v1/playlists", j("name" to "New")),
            Triple("PUT", "/dulcet/v1/me/devices/phone", j("name" to "Phone", "canPlay" to true)),
            Triple("POST", "/dulcet/v1/me/queue/entries", j("itemIds" to listOf("t1"))),
            Triple("PUT", "/dulcet/v1/me/now-playing", j("deviceId" to "phone", "trackId" to "t1", "state" to "playing", "positionMs" to 0)),
        )) {
            val token = token(listener)
            assertEquals(401, behind({ revokeAll(listener) }) { ask(method, path, token, body) }.status, "$method $path")
        }
        assertNotNull(ctx.users.find("listener"))
        db.read {
            assertEquals(0, long("SELECT COUNT(*) FROM api_grant WHERE user_id=? AND revoked=0", listener.id))
            for (table in listOf("annotation", "playlist", "api_device", "api_queue_entry", "now_playing", "api_profile")) assertEquals(0, long("SELECT COUNT(*) FROM $table"), table)
        }
    }

    @Test fun sharingTakenAwayMeanwhileCannotBeSwitchedOnAgain() = serving {
        val token = token(listener)
        val answer = behind({ ctx.apiUsers.update(listener.id, j("permissions" to j("share" to false))) }) {
            ask("PATCH", "/dulcet/v1/me", token, j("settings" to j("shareNowPlaying" to true)))
        }
        assertEquals(403, answer.status)
        // And a wish to share stored before does not outlive the permission.
        db.write {
            execute("INSERT OR IGNORE INTO api_profile(user_id) VALUES(?)", listener.id)
            execute("UPDATE api_profile SET settings='{\"shareNowPlaying\":true}' WHERE user_id=?", listener.id)
            execute("INSERT INTO api_now_playing VALUES(?,'phone',?,?)", listener.id, j("userId" to listener.id, "deviceId" to "phone", "trackId" to "t1").toString(), Long.MAX_VALUE)
        }
        val friend = ctx.users.create("friend", PASSWORD, false)
        assertEquals(0, ask("GET", "/dulcet/v1/now-playing", token(friend)).json["items"]!!.jsonArray.size)
        assertFalse(ctx.apiEvents.canReadNowPlaying(Principal(friend, "", null, setOf("user:read")), j("userId" to listener.id)))
    }

    @Test fun aReadIsAnsweredInTheStateItsTokenWasCheckedIn() = serving {
        playlist(listener, public = false, tracks = arrayOf("t1"))
        val token = token(listener)
        val revoked = listOf("UPDATE api_grant SET revoked=1 WHERE user_id='${listener.id}'", "INSERT INTO annotation(user_id,item_type,item_id,starred) VALUES('${listener.id}','song','t1',1000)")
        val answer = justBefore("starred IS NOT NULL ORDER BY starred", revoked) { ask("GET", "/dulcet/v1/me/favorites", token) }
        // Either is right: refused as after the revocation, or the favourites from before it.
        if (answer.status == 200) assertEquals(0, answer.json["items"]!!.jsonArray.size) else assertEquals(401, answer.status)
        // The one below has to write and so runs again as a write, by which time the token is worth nothing.
        db.write { execute("UPDATE api_grant SET revoked=0 WHERE user_id=?", listener.id) }
        assertEquals(401, behind({ revokeAll(listener) }) { ask("GET", "/dulcet/v1/playlists/list/items", token) }.status)
    }

    @Test fun nobodyWithoutAnAccountMayAnything() = serving {
        for (id in listOf("", "nobody")) {
            assertEquals(emptyList(), ctx.access.sourceIds(id)); assertFalse(ctx.access.isUnrestricted(id))
            assertFalse(ctx.access.download(id)); assertFalse(ctx.access.share(id)); assertFalse(ctx.access.canReadCatalog(id, "track", "t1"))
        }
        assertTrue(ctx.access.canReadCatalog(listener.id, "track", "t1") && ctx.access.download(listener.id) && ctx.access.share(listener.id))
    }

    // B. One answer, one state.

    @Test fun aQueueAndItsCursorNeverSkipAChange() = serving {
        val token = token(listener)
        val change = listOf("UPDATE api_queue SET repeat_mode='all' WHERE user_id='${listener.id}'")
        val answer = justBefore("SELECT COUNT(*) FROM api_queue_entry", change) { ask("GET", "/dulcet/v1/me/queue", token) }
        assertEquals("off", answer.json["repeat"]!!.jsonPrimitive.content)
        val changes = ask("GET", "/dulcet/v1/sync/changes?cursor=" + answer.headers.firstValue("Dulcet-Sync-Cursor").get(), token).json["changes"]!!.jsonArray
        assertEquals("all", changes.single().jsonObject["resource"]!!.jsonObject["repeat"]!!.jsonPrimitive.content)
    }

    @Test fun aWishAndItsCursorNeverSkipAChange() = serving {
        ctx.wishFulfilment.close() // It writes in the background, and this test's own change must not wait for that.
        val token = token(listener)
        val recording = "11111111-1111-4111-8111-111111111111"
        val wish = ask("POST", "/dulcet/v1/me/wishes", token, j("kind" to "song", "externalIds" to j("musicbrainzRecordingId" to recording), "snapshot" to j("title" to "Song"),
            "source" to j("type" to "api"), "operationId" to java.util.UUID.randomUUID().toString()))
        assertTrue(wish.status in 200..201, wish.text)
        val id = (wish.json["wish"] ?: wish.json).jsonObject["id"]!!.jsonPrimitive.content
        // Whichever statement the change comes before, the client has the title already or hears of it.
        for ((round, before) in listOf("FROM wishlist_wish WHERE user_id", "FROM api_visibility", "FROM api_revision", "FROM api_journal").withIndex()) {
            val title = "Renamed $round"
            val reached = try { justBefore(before, listOf("UPDATE wishlist_wish SET title='$title' WHERE id='$id'")) { ask("GET", "/dulcet/v1/me/wishes/$id", token) } } catch (_: AssertionError) { continue }
            assertEquals(200, reached.status, reached.text)
            val shown = title in reached.text
            val changes = ask("GET", "/dulcet/v1/sync/changes?cursor=" + reached.headers.firstValue("Dulcet-Sync-Cursor").get(), token).text
            assertTrue(shown || title in changes, "$before: ${reached.text}\n$changes")
        }
    }

    @Test fun aPlaylistMadePrivateDoesNotGiveOutItsNewSongs() = serving {
        playlist(owner, tracks = arrayOf("t1"))
        // The first answer gives entries written past the server their ids, which is a write.
        rest("getPlaylist", listener, "id" to "list")
        val change = listOf("UPDATE playlist SET public=0 WHERE id='list'", "INSERT INTO playlist_track VALUES('list',1,'t2')")
        val answer = justBefore("SELECT position,track_id FROM playlist_track WHERE playlist_id=? ORDER BY position", change) { Answer(200, rest("getPlaylist", listener, "id" to "list").toString(), java.net.http.HttpHeaders.of(emptyMap()) { _, _ -> true }) }
        assertEquals(listOf("t1"), answer.json["playlist"]!!.jsonObject["entry"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
    }

    /** Every statement about content that a request makes has to fall into one transaction. */
    @Test fun everyAnswerIsReadInOneTransaction() = serving {
        playlist(listener, tracks = arrayOf("t1", "t2"))
        db.write {
            execute("INSERT INTO annotation(user_id,item_type,item_id,starred,play_count,played) VALUES(?,'song','t1',1,2,3)", listener.id)
            execute("INSERT INTO library_item(user_id,item_type,item_id,added) VALUES(?,'song','t1',1)", listener.id)
            execute("INSERT INTO api_now_playing VALUES(?,'phone',?,?)", listener.id, j("userId" to listener.id, "deviceId" to "phone", "trackId" to "t1").toString(), Long.MAX_VALUE)
        }
        val token = token(listener)
        val admin = token(owner)
        ask("PUT", "/dulcet/v1/me/devices/phone", token, j("name" to "Phone", "canPlay" to true))
        ask("PUT", "/dulcet/v1/me/devices/speaker", token, j("name" to "Speaker", "canPlay" to true))
        ask("POST", "/dulcet/v1/me/queue/entries", token, j("itemIds" to listOf("t1", "t2")))
        val v1 = listOf("/capabilities", "/me", "/me/tokens", "/me/library", "/me/favorites", "/me/plays", "/now-playing", "/me/devices", "/me/queue", "/me/queue/entries", "/me/queue/playback", "/me/wishes",
            "/playlists", "/playlists/list", "/playlists/list/items", "/artists", "/albums", "/tracks", "/genres", "/sources", "/artists/artist", "/artists/artist/albums", "/albums/album", "/tracks/t1",
            "/tracks/gone", "/search?q=track", "/recommendations/home", "/webhooks", "/sync/changes?start=snapshot").map { it to token } +
            listOf("/users", "/users/${listener.id}", "/admin/scans").map { it to admin }
        val rest = listOf("getPlaylists", "getPlaylist?id=list", "getArtists", "getIndexes", "getArtist?id=artist", "getAlbum?id=album", "getSong?id=t1", "getMusicDirectory?id=album", "getGenres", "getMusicFolders",
            "getAlbumList2?type=newest", "getStarred2", "search3?query=track", "getScanStatus", "getUser", "getNowPlaying", "getTopSongs?artist=Artist", "getSimilarSongs2?id=t1", "getDulcetLibrary",
            "getDulcetHome?shelf=recentlyAdded", "getDulcetRadio")
        val split = ArrayList<String>()
        fun watch(name: String, request: () -> Unit) {
            repeat(2) { round ->
                val transactions = ArrayList<MutableList<String>>()
                // What runs in the background meanwhile has transactions of its own.
                val latest = HashMap<Thread, MutableList<String>>()
                db.workObserver = object : Db.WorkObserver {
                    override fun transaction(write: Boolean) { transactions.add(ArrayList<String>().also { latest[Thread.currentThread()] = it }) }
                    override fun statement(sql: String) { latest[Thread.currentThread()]?.add(sql) }
                }
                try { request() } finally { db.workObserver = null }
                val about = transactions.map { all -> all.filterNot { sql -> ACCOUNT_ONLY.any { it in sql } } }.filter { it.isNotEmpty() }
                // The first time a cover is read, so the answer is made twice.
                if (round == 1 && about.size > 1) split += "$name: " + about.map { it.first().trim().take(70) }
            }
        }
        for ((path, who) in v1) watch(path) { assertTrue(ask("GET", "/dulcet/v1$path", who).status in setOf(200, 404), path) }
        for (path in rest) watch(path) {
            val (method, query) = path.split('?', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            assertTrue(ask("GET", "/rest/$method?u=listener&p=$PASSWORD&v=1&c=test&f=json&$query").json["subsonic-response"]!!.jsonObject["status"] != null, path)
        }
        assertEquals("", split.joinToString("\n"))
    }

    // C. A webhook goes out only while it may.

    @Test fun theLastLookBeforeAWebhookGoesOutWaitsForARevocationUnderWay() = serving {
        val revoking = CountDownLatch(1)
        val allowed = CompletableFuture<Boolean>()
        val transport = object : WebhookTransport {
            override fun validate(url: String) = Unit
            override fun cancel(url: String) = Unit
            override fun send(url: String, body: ByteArray, headers: Map<String, String>, permitted: () -> Boolean): WebhookResult {
                val writer = thread { db.write { revokeAll(listener); revoking.countDown(); awaitThat("the look or its answer") { db.writers().hasQueuedThreads() || allowed.isDone } } }
                revoking.await()
                allowed.complete(permitted())
                writer.join()
                return WebhookResult(null, "grant-revoked")
            }
        }
        val hooks = ApiWebhooks(ctx, transport = transport)
        val p = ctx.apiAuth.authenticate("Bearer ${token(listener)}")!!
        val hook = hooks.create(p, j("url" to "https://example.org/hook", "events" to listOf("*")))["id"]!!.jsonPrimitive.content
        hooks.test(p, hook)
        assertFalse(allowed.get(60, TimeUnit.SECONDS), "The body would have gone out after the revocation")
    }

    // D. What must not wait for a writer, and what must not take every reader.

    @Test fun syncItemsAndMediaAddressesAreAnsweredDuringAWrite() = serving {
        playlist(listener, tracks = arrayOf("t1"))
        val token = token(listener)
        val cursor = ask("GET", "/dulcet/v1/sync/changes?start=now", token).json["nextCursor"]!!.jsonPrimitive.content
        val paths = listOf("/sync/changes?cursor=$cursor", "/sync/changes?start=snapshot", "/playlists/list/items", "/me/export", "/albums", "/recommendations/home")
        paths.forEach { assertEquals(200, ask("GET", "/dulcet/v1$it", token).status, it) }
        whileWriting { paths.forEach { path -> assertEquals(200, promptly { ask("GET", "/dulcet/v1$path", token) }.status, path) } }
    }

    @Test fun unauthenticatedRestWritesAndOAuthDoNotWaitForAWriter() = serving {
        whileWriting {
            val rest = promptly { ask("GET", "/rest/star?u=listener&p=wrong&v=1.16.1&c=test&f=json") }
            assertEquals("failed", rest.json["subsonic-response"]!!.jsonObject["status"]!!.jsonPrimitive.content)
            assertEquals(400, promptly { ask("GET", "/oauth/authorize") }.status)
        }
    }

    /** A scan may write for a long time, and the songs it wrote last are the ones people open. */
    @Test fun anAlbumPageAndItsPicturesDoNotWaitForAWriter() = serving {
        Fixtures.jpeg(ctx.config.musicFolder.resolve("cover.jpg"), 64)
        db.write { execute("UPDATE album SET folder_art='cover.jpg'") }
        val old = token(listener)
        val art = ask("GET", "/dulcet/v1/albums/album", old).json["artwork"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val token = token(listener)
        fun addresses() = ask("POST", "/dulcet/v1/media/urls", token, j("requests" to listOf(96, 256).map { j("kind" to "artwork", "id" to art, "size" to it) })).also { assertEquals(200, it.status, it.text) }
            .json["urls"]!!.jsonArray.map { it.jsonObject["url"]!!.jsonPrimitive.content to it.jsonObject["expiresAt"] }
        lateinit var first: List<Pair<String, JsonElement?>>
        whileWriting {
            assertEquals(200, promptly { ask("GET", "/dulcet/v1/albums/album", token) }.status)
            first = promptly { addresses() }
            assertEquals(first, promptly { addresses() }, "The same address before it is written down")
            assertEquals(200, promptly { ask("GET", "/${first[0].first}") }.status)
        }
        assertEquals(first, addresses())
        assertEquals(2L, db.read { long("SELECT COUNT(*) FROM api_artwork_grant") })
        db.write { execute("UPDATE api_artwork_grant SET expires=1") }
        ctx.apiMedia.javaClass.declaredFields.single { it.name == "granted" }.apply { isAccessible = true }.get(ctx.apiMedia).let { (it as MutableMap<*, *>).clear() }
        assertNotEquals(first, addresses(), "One that ran out is replaced")
        db.write { revokeAll(listener) }
        assertEquals(403, ask("GET", "/${first[0].first}").status)
    }

    /** An address is given out before it is written down, and must not outlive the sign-in it was made for. */
    @Test fun aPictureAddressEndsWithItsSignInBeforeItIsWrittenDown() = serving {
        Fixtures.jpeg(ctx.config.musicFolder.resolve("cover.jpg"), 64)
        db.write { execute("UPDATE album SET folder_art='cover.jpg'") }
        val art = ask("GET", "/dulcet/v1/albums/album", token(listener)).json["artwork"]!!.jsonObject["id"]!!.jsonPrimitive.content
        fun address(token: String) = ask("POST", "/dulcet/v1/media/urls", token, j("requests" to listOf(j("kind" to "artwork", "id" to art, "size" to 16))))
        fun Answer.url() = also { assertEquals(200, it.status, it.text) }.json["urls"]!!.jsonArray[0].jsonObject["url"]!!.jsonPrimitive.content
        fun written() = db.read { long("SELECT COUNT(*) FROM api_artwork_grant") }

        // Signed, then revoked, then written down: the writer is kept so that the row can't be stored in between.
        val token = token(listener)
        val held = db.writers()
        held.lock()
        val url = try {
            val url = promptly { address(token) }.url()
            assertEquals(200, promptly { ask("GET", "/$url") }.status)
            DriverManager.getConnection("jdbc:sqlite:${db.file}").use { other -> other.createStatement().use { it.execute("UPDATE api_grant SET revoked=1 WHERE user_id='${listener.id}'") } }
            assertEquals(403, promptly { ask("GET", "/$url") }.status)
            assertEquals(401, promptly { address(token) }.status)
            assertEquals(0L, promptly { written() }, "Refused before it was written down")
            url
        } finally { held.unlock() }
        db.write { }
        assertEquals(1L, written())
        assertEquals(403, ask("GET", "/$url").status, "Nor does writing it down bring it back")

        // Revoked after the request was let in and before it signs.
        val second = token(listener)
        val late = justBefore("FROM api_artwork_grant", listOf("UPDATE api_grant SET revoked=1 WHERE user_id='${listener.id}'")) { address(second) }
        if (late.status == 200) assertEquals(403, ask("GET", "/${late.url()}").status) else assertEquals(401, late.status, late.text)
        assertEquals(401, address(second).status)
    }

    @Test fun historyPastItsTimeIsRefusedBeforeItIsDeleted() = serving {
        val token = token(listener)
        val cursor = ask("GET", "/dulcet/v1/sync/changes?start=now", token).json["nextCursor"]!!.jsonPrimitive.content
        db.write { execute("INSERT INTO api_journal(type,id,user_id,op,at) VALUES('queue','queue',?,'upsert',1)", listener.id); execute("UPDATE api_journal SET at=1") }
        val rows = db.read { long("SELECT COUNT(*) FROM api_journal WHERE at=1") }
        assertEquals(410, ask("GET", "/dulcet/v1/sync/changes?cursor=$cursor", token).status)
        assertEquals(rows, db.read { long("SELECT COUNT(*) FROM api_journal WHERE at=1") }, "Only maintenance deletes")
        ctx.journal.prune()
        assertEquals(410, ask("GET", "/dulcet/v1/sync/changes?cursor=$cursor", token).status)
    }

    @Test fun upgradedReadRunsOnlyTheCommittedAction() = serving {
        val actions = mutableListOf<Int>()
        var attempts = 0
        runBlocking {
            ctx.whole(false) {
                val attempt = ++attempts
                RequestFiles.afterAnswer { actions.add(attempt) }
                db.write { execute("UPDATE meta SET value=value WHERE key='nothing'") }
            }
        }
        assertEquals(2, attempts)
        assertEquals(listOf(2), actions)
    }

    @Test fun simultaneousRadioRequestsBuildOnce() = serving {
        val start = java.util.concurrent.CyclicBarrier(12)
        var builds = 0
        db.workObserver = object : Db.WorkObserver {
            override fun transaction(write: Boolean) {}
            override fun statement(sql: String) {
                if ("SELECT g.track_id,g.genre FROM track_genre" in sql) builds++
            }
        }
        try {
            val requests = List(12) {
                CompletableFuture.supplyAsync({
                    start.await()
                    runBlocking { ctx.whole(false) { ctx.radio.page(listener.id) } }
                }, { thread(block = it::run) })
            }
            requests.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, builds)
        } finally { db.workObserver = null }
    }

    @Test fun exportSpoolsDuringTheReadWithoutArtwork() = serving {
        playlist(listener, "first")
        playlist(listener, "second")
        db.write { execute("UPDATE playlist SET comment=? WHERE id='first'", "x".repeat(64 * 1024)) }
        val token = token(listener)
        var spooled = false
        db.workObserver = object : Db.WorkObserver {
            override fun transaction(write: Boolean) {}
            override fun statement(sql: String) {
                if ("SELECT p.*,u.name AS owner_name" in sql) {
                    Files.newDirectoryStream(ctx.config.dataFolder, "api-export-*.ndjson").use { files ->
                        if (files.any { Files.size(it) > 0 }) spooled = true
                    }
                }
            }
        }
        val answer = try { ask("GET", "/dulcet/v1/me/export", token) } finally { db.workObserver = null }
        assertEquals(200, answer.status)
        assertTrue(spooled, "First playlist should already be on disk when reading the second")
        assertFalse("artwork" in answer.text)
    }

    private fun Server.albumPictures(): List<String> {
        val answer = ask("GET", "/dulcet/v1/albums?limit=100", token(owner))
        assertEquals(200, answer.status, answer.text)
        return answer.json.getValue("items").jsonArray.map {
            it.jsonObject.getValue("artwork").jsonObject.getValue("id").jsonPrimitive.content
        }
    }

    @Test fun fortySlowColdCoversAllArrive() = serving {
        val root = ctx.config.musicFolder
        Fixtures.jpeg(root.resolve("0.jpg"), 64)
        db.write {
            execute("UPDATE album SET folder_art='0.jpg'")
            for (i in 1..39) {
                Files.copy(root.resolve("0.jpg"), root.resolve("$i.jpg"))
                execute("""INSERT INTO album(id,name,sort_name,album_artist,artist_id,compilation,song_count,duration,size,created,search,folder_art)
                    VALUES(?,?,?,'Artist','artist',0,1,60,10,1,'album',?)""", "a$i", "Album $i", "Album $i", "$i.jpg")
                execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
                    VALUES(?,?,1,'',0,10,'Song','Album',?,'Artist','artist','Artist','artist',60,100000,'flac','audio/flac',1,1,'song')""", "song$i", "song$i.flac", "a$i")
            }
        }
        val reads = java.util.concurrent.atomic.AtomicInteger()
        ctx.artwork.onPictureRead = { reads.incrementAndGet(); Thread.sleep(300) }
        assertEquals(40, albumPictures().size)
        assertEquals(40, reads.get())
    }

    @Test fun slowActiveCoverSurvivesWhileOtherCoversFinish() = runBlocking {
        val slow = Path.of("slow")
        val pulse = Path.of("pulse")
        val result = RequestFiles.answer {
            RequestFiles.attempt {
                val stamps = checkNotNull(RequestFiles.current).stamps
                fun read(path: Path, millis: Long) = try {
                    stamps.get(path) { Thread.sleep(millis); path.toString() }
                } catch (_: RequestFiles.Missing) { null }
                read(slow, 5500) to read(pulse, 2500)
            }
        }
        assertEquals("slow" to "pulse", result)
    }

    @Test fun onlyRealPicturesPersistAndTheOldestKeysExpire() = serving {
        albumPictures()
        assertEquals(0L, db.read { long("SELECT COUNT(*) FROM api_artwork_source") })
        db.write {
            execute("INSERT INTO api_artwork VALUES('old','image/jpeg')")
            execute("""WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<100000)
                INSERT INTO api_artwork_source SELECT i,'old','image/jpeg' FROM n""")
            execute("UPDATE album SET folder_art='cover.jpg'")
        }
        Fixtures.jpeg(ctx.config.musicFolder.resolve("cover.jpg"), 64)
        val id = albumPictures().single()
        db.write {
            assertEquals(100000L, long("SELECT COUNT(*) FROM api_artwork_source"))
            assertEquals(0L, long("SELECT COUNT(*) FROM api_artwork_source WHERE key='1'"))
            assertEquals(1L, long("SELECT COUNT(*) FROM api_artwork_source WHERE artwork_id=?", id))
            execute("DELETE FROM api_artwork WHERE id=?", id)
            assertEquals(0L, long("SELECT COUNT(*) FROM api_artwork_source WHERE artwork_id=?", id))
        }
    }

    @Test fun restartReusesPicturesUntilTheFileChanges() {
        val root = createTempDirectory("restart-art")
        val config = Config(musicFolder = Files.createDirectories(root.resolve("music")),
            dataFolder = Files.createDirectories(root.resolve("data")), scanOnStart = false,
            port = 0, bind = "127.0.0.1", ffmpeg = Fixtures.ffmpeg, ffprobe = Fixtures.ffprobe, lrclibUrl = null,
            discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings(enabled = false))
        fun reopen() = ServerContext(config, Db.open(config.dataFolder.resolve("library.db")))
        val cover = config.musicFolder.resolve("cover.jpg")
        Fixtures.jpeg(cover, 64)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        lateinit var original: String
        serving(reopen()) {
            db.write { execute("UPDATE album SET folder_art='cover.jpg'") }
            ctx.artwork.onPictureRead = { reads.incrementAndGet() }
            original = albumPictures().single()
            assertEquals(1, reads.getAndSet(0))
        }
        reopen().use { context ->
            context.db.use {
                runServer(context) {
                    ctx.artwork.onPictureRead = { reads.incrementAndGet() }
                    assertEquals(original, albumPictures().single())
                    assertEquals(0, reads.get())
                    Fixtures.jpeg(cover, 128)
                    assertNotEquals(original, albumPictures().single())
                    assertEquals(1, reads.get())
                }
            }
        }
    }

    @Test fun waitedRadioBuildLeavesAllThreeColdArtistLookups() = serving {
        val radio = RadioStations(ctx)
        Fixtures.jpeg(ctx.config.musicFolder.resolve("Artist/artist.jpg"), 64)
        db.write { execute("UPDATE track SET parent_dir='Artist/Album'") }
        val building = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        db.workObserver = object : Db.WorkObserver {
            override fun transaction(write: Boolean) {}
            override fun statement(sql: String) {
                if ("SELECT g.track_id,g.genre FROM track_genre" in sql) {
                    // Db serializes observer callbacks. The waiter needs to open a reader.
                    db.workObserver = null
                    building.countDown()
                    check(waiting.await(10, TimeUnit.SECONDS))
                }
            }
        }
        try {
            val build = CompletableFuture.supplyAsync { radio.page(listener.id) }
            assertTrue(building.await(10, TimeUnit.SECONDS))
            var passes = 0
            val picture = runBlocking {
                ctx.whole(false) {
                    passes++
                    RequestFiles.onAbort { waiting.countDown() }
                    radio.page(listener.id)
                    ctx.apiMedia.artworkRef("artist", Principal(listener, "", null, API_SCOPES))
                }
            }
            build.get(10, TimeUnit.SECONDS)
            assertEquals(5, passes)
            assertNotNull(picture)
        } finally {
            waiting.countDown()
            db.workObserver = null
        }
    }

    @Test fun stalledCoversLeaveAudioAndLyricsFreeAndExpireWithoutArtwork() = serving {
        db.write { execute("DELETE FROM track") }
        val root = ctx.config.musicFolder
        val picture = root.resolve("picture.jpg").also { Fixtures.jpeg(it, 64) }
        for (i in 1..5) Fixtures.track(root.resolve("$i/1.flac"), 0.3,
            mapOf("title" to "Song $i", "album" to "Album $i", "artist" to "Artist $i"), picture)
        Files.writeString(root.resolve("1/1.txt"), "silver oars")
        ctx.scanner.scan()
        ctx.lyricsSearch.awaitIdle()
        val token = token(owner)
        val albums = db.read { query("SELECT DISTINCT album_id FROM track") { it.string("album_id") } }
        assertEquals(5, albums.size)
        val song = db.read { string("SELECT id FROM track LIMIT 1")!! }
        val entered = CountDownLatch(4)
        val release = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val identity = ctx.artwork.identity
        ctx.artwork.identity = {
            calls.incrementAndGet()
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            identity(it)
        }
        fun <T> launch(work: () -> T) = CompletableFuture.supplyAsync(work, { thread(block = it::run) })
        fun album(id: String) = launch { ask("GET", "/dulcet/v1/albums/$id", token) }
        fun noPicture(answer: Answer) {
            assertEquals(200, answer.status)
            assertFalse("artwork" in answer.json)
        }
        try {
            val active = albums.take(4).map(::album)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val start = System.nanoTime()
            fun remaining(ms: Long) = ms - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            val queued = album(albums.last())
            val sync = launch { ask("GET", "/dulcet/v1/sync/changes?start=snapshot&types=album", token) }
            val media = launch {
                val grant = ask("POST", "/dulcet/v1/media/urls", token, j("requests" to listOf(j("kind" to "original", "id" to song))))
                val url = grant.json.getValue("urls").jsonArray.single().jsonObject.getValue("url").jsonPrimitive.content
                ask("GET", "/$url")
            }
            val decision = launch { ask("POST", "/dulcet/v1/playback/decisions", token,
                j("trackId" to song, "profile" to j("directPlay" to listOf(j("container" to "flac", "codec" to "flac"))))) }
            val lyrics = launch { rest("searchDulcetLyrics", listener, "query" to "silver oars") }
            CompletableFuture.allOf(media, decision, lyrics).get(2, TimeUnit.SECONDS)
            assertTrue(media.get().text.startsWith("fLaC"))
            assertEquals(200, decision.get().status)
            assertTrue("silver oars" in lyrics.get().toString())
            noPicture(queued.get(remaining(6000), TimeUnit.MILLISECONDS))
            assertTrue(remaining(4500) <= 0)
            val failed = sync.get(remaining(6000), TimeUnit.MILLISECONDS)
            assertEquals(503, failed.status, failed.text)
            assertEquals("5", failed.headers.firstValue("Retry-After").get())
            assertTrue("upstream-unavailable" in failed.text)
            assertFalse("nextCursor" in failed.text)
            CompletableFuture.allOf(*active.toTypedArray()).get(remaining(6000), TimeUnit.MILLISECONDS)
            active.forEach { noPicture(it.get()) }
            noPicture(album(albums.last()).get(2500, TimeUnit.MILLISECONDS))
            assertEquals(4, calls.get())
        } finally {
            release.countDown()
            ctx.artwork.identity = identity
        }
    }

    @Test fun coversNobodyHasReadYetDoNotTakeEveryReader() {
        val root = createTempDirectory("cold-covers")
        val started = Files.createDirectory(root.resolve("started"))
        val go = root.resolve("go")
        val slow = root.resolve("ffmpeg")
        Files.writeString(slow, "#!/bin/sh\ntouch \"$started/\$\$\"\nwhile [ ! -e '$go' ]; do sleep 0.05; done\nexec '${Fixtures.ffmpeg}' \"\$@\"\n"); slow.toFile().setExecutable(true)
        val picture = root.resolve("picture.jpg").also { Fixtures.jpeg(it, 64) }
        val config = Config(musicFolder = Files.createDirectories(root.resolve("music")), dataFolder = Files.createDirectories(root.resolve("data")), discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings(enabled = false),
            port = 0, bind = "127.0.0.1", ffmpeg = slow.toString(), ffprobe = Fixtures.ffprobe, lrclibUrl = null, scanOnStart = false)
        for (i in 1..8) Fixtures.track(root.resolve("music/$i/1.mp3"), 0.2 + i / 10.0, mapOf("title" to "Song $i", "album" to "Album $i", "artist" to "Artist $i"), picture)
        serving(ServerContext(config, Db.temporary())) {
            db.write { execute("DELETE FROM track") }
            Files.writeString(go, ""); ctx.scanner.scan(); Files.delete(go)
            Files.list(started).use { all -> all.forEach(Files::delete) }
            val token = token(listener)
            val albums = db.read { query("SELECT id FROM album WHERE name LIKE 'Album _'") { it.string("id") } }
            assertEquals(8, albums.size)
            val answers = albums.map { id -> CompletableFuture.supplyAsync({ ask("GET", "/dulcet/v1/albums/$id", token) }, { thread(isDaemon = true, block = it::run) }) }
            try {
                fun reading() = Files.list(started).use { it.count() }
                awaitThat("covers are being read") { reading() == 4L }
                assertEquals("listener", promptly { db.read { string("SELECT name FROM user WHERE id=?", listener.id) } })
            } finally { Files.writeString(go, "") }
            val covers = answers.map { it.get(60, TimeUnit.SECONDS).json["artwork"]!!.jsonObject["id"]!!.jsonPrimitive.content }
            // Writing does not wait either, not even for the cover in its own answer, and what is written is written once.
            Files.delete(go)
            db.write { execute("DELETE FROM playlist") }
            Files.walk(root.resolve("data")).use { all -> all.filter { "art/embedded" in it.toString() && Files.isRegularFile(it) }.forEach(Files::delete) }
            Files.list(root.resolve("music")).use { all -> all.forEach { Files.setLastModifiedTime(it.resolve("1.mp3"), java.nio.file.attribute.FileTime.fromMillis(1_600_000_000_000)) } }
            Files.list(started).use { all -> all.forEach(Files::delete) }
            val song = db.read { string("SELECT id FROM track ORDER BY id LIMIT 1")!! }
            val key = java.util.UUID.randomUUID().toString()
            val made = CompletableFuture.supplyAsync({ ask("POST", "/dulcet/v1/playlists", token, j("name" to "New", "itemIds" to listOf(song)), "Idempotency-Key" to key) }, { thread(isDaemon = true, block = it::run) })
            try {
                awaitThat("the playlist's cover is being read") { Files.list(started).use { it.count() } > 0L }
                promptly { db.write { execute("UPDATE meta SET value=value WHERE key='nothing'") } }
            } finally { Files.writeString(go, "") }
            assertEquals(201, made.get(60, TimeUnit.SECONDS).status)
            assertEquals(made.get().text, ask("POST", "/dulcet/v1/playlists", token, j("name" to "New", "itemIds" to listOf(song)), "Idempotency-Key" to key).text)
            assertEquals(1, db.read { long("SELECT COUNT(*) FROM playlist") })
            assertEquals(200, ask("GET", "/dulcet/v1/artwork/${covers.first()}", token).status)
        }
    }

    @Test fun stalledCoverMetadataLeavesReadersFree() = serving {
        val token = token(listener)
        val image = java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB)
        javax.imageio.ImageIO.write(image, "png", ctx.config.musicFolder.resolve("cover.png").toFile())
        db.write { execute("UPDATE album SET folder_art='cover.png'") }
        val paths = listOf("albums", "albums/album", "search?q=album", "artists/artist")
        fun page(path: String) = ask("GET", "/dulcet/v1/$path", token)
        paths.forEach { assertTrue("\"artwork\"" in page(it).text, it) }
        val started = CountDownLatch(4)
        val release = CountDownLatch(1)
        val held = AtomicBoolean()
        val identity = ctx.artwork.identity
        ctx.artwork.identity = {
            if (db.heldByCurrentThread()) held.set(true)
            started.countDown()
            release.await(30, TimeUnit.SECONDS)
            identity(it)
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(25)
        val pages = List(12) { i -> pool.submit<Answer> { page(paths[i % paths.size]) } }
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS))
            fun quick(request: () -> Unit) = pool.submit<Unit> { request() }.get(2, TimeUnit.SECONDS)
            quick { assertEquals("ok", rest("ping", listener)["status"]!!.jsonPrimitive.content) }
            val lists = List(12) { pool.submit<JsonObject> { rest("getAlbumList2", listener, "type" to "newest") } }
            quick { assertEquals(200, page("sync/changes?start=now").status) }
            lists.forEach { assertEquals("ok", it.get(10, TimeUnit.SECONDS)["status"]!!.jsonPrimitive.content) }
            quick { assertEquals("ok", rest("star", listener, "id" to "t1")["status"]!!.jsonPrimitive.content) }
            quick { assertTrue("Track 1" in page("me/favorites").text) }
            quick { assertTrue("favorite" in page("me/export").text) }
            assertFalse(held.get())
        } finally {
            release.countDown()
            pool.shutdown()
            pages.forEach { assertEquals(200, it.get(30, TimeUnit.SECONDS).status) }
        }
    }

    @Test fun theLastRoundOmitsAnUnresolvedPictureEvenInAWrite() = serving {
        val principal = Principal(listener, "", null, API_SCOPES)
        for (i in 1..4) Files.write(ctx.config.musicFolder.resolve("cover-$i.png"), byteArrayOf(i.toByte()))
        var rounds = 0
        val result = runBlocking {
            ctx.whole(true) {
                rounds++
                db.write { execute("UPDATE track SET title=title || '!' WHERE id='t1'") }
                // A different file on every pass, even after the last lookup.
                db.write { execute("UPDATE album SET folder_art=?", "cover-$rounds.png") }
                ctx.apiMedia.artworkRef("album", principal)
            }
        }
        assertNull(result)
        assertEquals(4, rounds)
        assertEquals("Track 1!", db.read { string("SELECT title FROM track WHERE id='t1'") })
        assertEquals("cover-4.png", db.read { string("SELECT folder_art FROM album") })
    }

    @Test fun randomPagesKeepTheirCursorSeedWhilePicturesLoad() = serving {
        val principal = Principal(listener, "", null, API_SCOPES)
        val cursors = mutableListOf<JsonElement>()
        val result = runBlocking {
            ctx.whole(false) {
                ctx.apiCatalog.page("track", principal, mapOf("sort" to "random", "limit" to "1"))
                    .also { cursors += it.getValue("nextCursor") }
            }
        }
        assertTrue(cursors.size > 1)
        assertEquals(1, cursors.distinct().size)
        assertTrue("artwork" in result.getValue("items").jsonArray.single().jsonObject)
    }

    /** An album page used to look at every song there is while it held a reader. */
    @Test fun anAlbumPageReadsItsOwnSongsOnly() = serving {
        db.write { for (i in 1..300) execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
            VALUES(?,?,1,'',0,10,'Other','Other','other','Other','other','Other','other',60,100000,'flac','audio/flac',1,1,'other')""", "o$i", "o$i.flac") }
        val token = token(listener)
        for (path in listOf("/albums/album", "/tracks?albumId=album", "/tracks?artistId=artist", "/tracks?ids=t1,t2", "/albums?artistId=artist")) {
            ask("GET", "/dulcet/v1$path", token)
            var statements = 0
            db.workObserver = object : Db.WorkObserver { override fun transaction(write: Boolean) = Unit; override fun statement(sql: String) { statements++ } }
            val answer = try { ask("GET", "/dulcet/v1$path", token) } finally { db.workObserver = null }
            assertEquals(200, answer.status, path)
            assertTrue(statements < 300, "$path: $statements statements")
            if ("tracks" in path) assertEquals(if ("ids" in path) 2 else 3, answer.json["total"]!!.jsonPrimitive.int) else assertTrue("\"album\"" in answer.text)
        }
    }

    // E. What nobody waits for is still not forgotten.

    @Test fun aDeviceSeenDuringAWriteCanBeTransferredTo() = serving {
        val token = token(listener)
        for (device in listOf("phone", "speaker")) ask("PUT", "/dulcet/v1/me/devices/$device", token, j("name" to device, "canPlay" to true))
        db.write { execute("UPDATE api_device SET last_seen=1") }
        whileWriting { assertEquals(200, promptly { ask("GET", "/dulcet/v1/me", token, null, "Dulcet-Device-Id" to "speaker") }.status) }
        assertEquals(200, ask("POST", "/dulcet/v1/me/queue/transfer", token, j("deviceId" to "speaker")).status)
        assertEquals(409, ask("POST", "/dulcet/v1/me/queue/transfer", token, j("deviceId" to "phone")).status)
        assertTrue(db.read { long("SELECT last_seen FROM api_device WHERE id='speaker'") } > 1, "Written down with the next write")
    }

    @Test fun aFileThatWasGoneForAMomentIsNotTakenForABrokenOne() {
        val root = createTempDirectory("gone-for-a-moment")
        val music = root.resolve("music")
        val song = music.resolve("1.mp3").also { Fixtures.track(it, 0.3, mapOf("title" to "Song", "album" to "Album", "artist" to "Artist")) }
        val away = root.resolve("away")
        // Each of the first asks finds the file gone, and it is back when ffprobe has failed.
        val probe = root.resolve("ffprobe")
        Files.writeString(probe, "#!/bin/sh\nif [ ! -e '$away.done' ]; then touch '$away.done'; mv '$song' '$away'; '${Fixtures.ffprobe}' \"\$@\"; code=\$?; mv '$away' '$song'; exit \$code; fi\nexec '${Fixtures.ffprobe}' \"\$@\"\n"); probe.toFile().setExecutable(true)
        Db.temporary().use { db ->
            db.write { execute("INSERT INTO music_folder VALUES(1,'Music',?)", music.toString()) }
            Scanner(db, music, Probe(probe.toString())).scan()
            assertEquals(0, db.read { long("SELECT COUNT(*) FROM track_unreadable_v1") })
            Scanner(db, music, Probe(probe.toString())).scan(force = false)
            assertEquals("Song", db.read { string("SELECT title FROM track") })
        }
    }

    @Test fun aTemporaryDatabaseNobodyClosedGoesAwayWithTheProgram() {
        val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"), LeavesADatabase::class.java.name).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val file = process.inputStream.bufferedReader().readLines().last()
        assertEquals(0, process.waitFor())
        assertTrue(file.endsWith("dulcet.db"), file)
        assertFalse(Files.exists(Path.of(file).parent), file)
    }

    private companion object {
        const val PASSWORD = "first-password"
        /** Statements about the caller's token and account, which are read before the answer too, and those every transaction makes. */
        val ACCOUNT_ONLY = listOf("name_search_v2", "FROM api_credential", "FROM api_grant", "FROM user WHERE", "password_", "UPDATE api_grant", "UPDATE api_credential", "total_changes()", "UPDATE api_device", "FROM api_event", "FROM api_webhook",
            "api_journal", "api_visibility", "FROM now_playing", "DELETE FROM api_event", "sqlite_sequence", "INTO api_event_scan_seen", "FROM api_scan s", "wishlist_scan_pending")
    }
}

object LeavesADatabase {
    @JvmStatic fun main(args: Array<String>) { println(Db.temporary().file) }
}
