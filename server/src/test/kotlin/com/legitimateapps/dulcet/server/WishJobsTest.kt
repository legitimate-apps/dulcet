package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.*
import com.legitimateapps.dulcet.server.integrations.LidarrWishes
import com.legitimateapps.dulcet.server.v1.*
import com.legitimateapps.dulcet.server.wishlist.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class WishJobsTest {
    private val album = "11111111-1111-4111-8111-111111111111"
    private val otherAlbum = "44444444-4444-4444-8444-444444444444"
    private val artist = "22222222-2222-4222-8222-222222222222"
    private val song = "33333333-3333-4333-8333-333333333333"

    private inner class F(musicBrainz: FixtureDiscoverUpstream? = null, settings: (Config) -> Config = { it }) : AutoCloseable {
        val root = Files.createTempDirectory("wish-jobs")
        val config = settings(Config(musicFolder = root.resolve("music").also(Files::createDirectories), dataFolder = root.resolve("data").also(Files::createDirectories), port = 0, bind = "127.0.0.1", ffmpeg = Fixtures.ffmpeg, ffprobe = Fixtures.ffprobe,
            lrclibUrl = null, scanOnStart = false, discover = if (musicBrainz == null) DiscoverSettings(enabled = false) else DiscoverSettings(musicBrainzUrl = musicBrainz.baseUrl, deezerUrl = musicBrainz.baseUrl, deezerImagesUrl = musicBrainz.baseUrl, deezerMinGapMillis = 0, listenBrainzUrl = musicBrainz.baseUrl, listenBrainzLabsUrl = musicBrainz.baseUrl, coverArtArchiveUrl = musicBrainz.baseUrl, musicBrainzMinGapMillis = 0)))
        val ctx = ServerContext(config, Db.temporary())
        var time = System.currentTimeMillis()
        val jobs = ctx.wishJobs
        val ann = ctx.users.create("ann", "password", false)
        val ben = ctx.users.create("ben", "password", false)
        val admin = ctx.users.create("admin", "password", true)
        fun token(user: User, vararg scopes: String) = ctx.apiAuth.bootstrapPersonal(user, scopes.toSet())
        fun worker() = WishJobs.Worker(ctx.apiAuth.authenticate("Bearer " + token(admin, "wish:fulfil"))!!)
        fun wish(user: User, kind: DiscoverKind = DiscoverKind.Album, id: String = album, title: String = "Kid A Mnesia") =
            ctx.wishlist.add(user.id, AddWish(kind, mapOf(kind.registryKey to id), WishSnapshot(title, "Radiohead"), WishSource("api"), UUID.randomUUID().toString())).wish!!
        fun state(wish: Wish) = ctx.wishlist.get(wish.userId, wish.id)!!.state
        fun unwish(wish: Wish) = ctx.wishlist.remove(wish.userId, RemoveWish(wish.id, null, UUID.randomUUID().toString(), System.currentTimeMillis() + 1))
        fun connect(lidarr: FakeLidarr) {
            jobs.connect(WishJobs.ConnectionChange(lidarr.url, lidarr.key, "/music", 4, 1)); jobs.setDelivery("lidarr", false, false)
        }
        fun stateOfJob() = ctx.db.read { string("SELECT state FROM api_wish_job") }
        override fun close() { ctx.close(); ctx.db.close() }
    }
    private fun JsonObject.str(name: String) = get(name)?.takeIf { it != JsonNull }?.jsonPrimitive?.content

    @Test fun twoPeopleMakeOneJobThatNeverSaysWho() = runBlocking<Unit> { F().use { f ->
        f.wish(f.ann); assertNull(f.jobs.claim(f.worker(), "w", "W"), "off sends nothing")
        f.jobs.setDelivery("worker", false, false); assertNull(f.jobs.claim(f.worker(), "w", "W"), "earlier wishes only when asked")
        f.jobs.setDelivery("worker", false, true); val ben = f.wish(f.ben)
        val me = f.worker(); val job = f.jobs.claim(me, "w", "W")!!
        assertEquals(album, job["album"]!!.jsonObject.str("musicbrainzReleaseGroupId")); assertEquals("working", job.str("state")); assertEquals(JsonNull, job["song"])
        for (name in listOf("ann", "ben", f.ann.id, f.ben.id)) assertFalse(name in job.toString()); assertFalse("worker" in job)
        assertNull(f.jobs.claim(me, "w", "W"))
        assertEquals("taken", f.jobs.finish(me, job.str("id")!!, "taken", "77", null)); assertEquals("requested", f.state(ben))
        f.jobs.update(me, job.str("id")!!, "searching", "Soon", true); assertEquals("searching", f.state(ben)); assertEquals("Soon", f.ctx.wishlist.get(f.ben.id, ben.id)!!.note)
        val late = f.ctx.users.create("cat", "password", false).let { f.wish(it) }
        assertEquals("searching", f.state(late)); assertEquals(1, f.ctx.db.read { long("SELECT COUNT(*) FROM api_wish_job") })
    } }

    @Test fun anAskingInVainWritesNothing() = runBlocking<Unit> { F().use { f ->
        f.jobs.setDelivery("worker", false, false); val me = f.worker(); f.jobs.claim(me, "w", "W")
        // Counted on the connection that writes; one that only reads always says 0.
        fun changes() = f.ctx.db.write { long("SELECT total_changes()") }
        assertTrue(changes() > 0); val before = changes(); assertEquals(before, changes())
        repeat(3) { assertNull(f.jobs.claim(me, "w", "W")) }
        assertEquals(before, changes())
    } }

    @Test fun onlyWhoTookItFinishesAndTwiceChangesNothing() = runBlocking<Unit> { F().use { f ->
        f.jobs.setDelivery("worker", false, false); val wish = f.wish(f.ann); val me = f.worker(); val other = f.worker()
        val id = f.jobs.claim(me, "w", "W")!!.str("id")!!
        assertEquals(409, assertFailsWith<ApiProblem> { f.jobs.finish(other, id, "taken", null, null) }.status)
        assertEquals(409, assertFailsWith<ApiProblem> { f.jobs.update(me, id, "searching", null, false) }.status, "not handed on yet")
        assertEquals("taken", f.jobs.finish(me, id, "taken", "77", null)); assertEquals("taken", f.jobs.finish(me, id, "unavailable", null, null)); assertEquals("requested", f.state(wish))
        assertEquals(404, assertFailsWith<ApiProblem> { f.jobs.get(other, id) }.status, "a finished job is the business of whoever took it")
    } }

    @Test fun silenceGivesTheJobToTheNextWorker() = runBlocking<Unit> { F().use { f ->
        f.jobs.setDelivery("worker", false, false); f.wish(f.ann); val lost = f.worker(); val next = f.worker()
        val id = f.jobs.claim(lost, "w", "W")!!.str("id")!!
        f.ctx.db.write { execute("UPDATE api_wish_job SET alive=alive-?", WishJobs.SILENT_AFTER - 5_000) }
        assertNull(f.jobs.claim(next, "x", "X")); assertEquals("working", f.jobs.alive(lost, id))
        f.ctx.db.write { execute("UPDATE api_wish_job SET alive=alive-?", WishJobs.SILENT_AFTER + 1) }
        assertEquals(id, f.jobs.claim(next, "x", "X")!!.str("id"))
        assertEquals(409, assertFailsWith<ApiProblem> { f.jobs.finish(lost, id, "taken", null, null) }.status)
    } }

    @Test fun failuresWaitLongerAndTheFifthIsUnavailable() = runBlocking<Unit> { F().use { f ->
        f.jobs.setDelivery("worker", false, false); val wish = f.wish(f.ann); val me = f.worker()
        for (minutes in listOf(1L, 5L, 30L, 120L)) {
            val before = System.currentTimeMillis(); val id = f.jobs.claim(me, "w", "W")!!.str("id")!!
            assertEquals("waiting", f.jobs.finish(me, id, "failed", null, null)); assertNull(f.jobs.claim(me, "w", "W"))
            assertTrue(f.ctx.db.read { long("SELECT next_attempt FROM api_wish_job") } - before in minutes * 60_000..minutes * 60_000 + 30_000)
            assertEquals("wanted", f.state(wish)); f.ctx.db.write { execute("UPDATE api_wish_job SET next_attempt=0") }
        }
        assertEquals("unavailable", f.jobs.finish(me, f.jobs.claim(me, "w", "W")!!.str("id")!!, "failed", null, "Out of print")); assertEquals("unavailable", f.state(wish))
        f.wish(f.ben); assertEquals("unavailable", f.state(wish), "someone else's settled wish stays as it is")
        assertEquals("Out of print", f.ctx.wishlist.get(f.ann.id, wish.id)!!.note)
        assertEquals("waiting", f.jobs.finish(me, f.jobs.claim(me, "w", "W")!!.str("id")!!, "failed", null, null), "counted from zero")
        assertEquals("unavailable", f.state(wish)); assertEquals("Out of print", f.ctx.wishlist.get(f.ann.id, wish.id)!!.note)
    } }

    @Test fun aWishTakenBackCancelsOnlyWhenNobodyElseWaits() = runBlocking<Unit> { F().use { f ->
        f.jobs.setDelivery("worker", false, false); val ann = f.wish(f.ann); val ben = f.wish(f.ben); val me = f.worker(); val id = f.jobs.claim(me, "w", "W")!!.str("id")!!
        f.unwish(ann); assertEquals("working", f.jobs.alive(me, id)); f.unwish(ben); assertEquals("cancelled", f.jobs.alive(me, id))
        assertEquals("cancelled", f.jobs.finish(me, id, "taken", null, null))
        f.wish(f.ann); assertEquals("waiting", f.stateOfJob())
    } }

    @Test fun approvalComesFirstExceptForAdmins() = runBlocking<Unit> { F().use { f ->
        f.jobs.setDelivery("worker", true, false); val wish = f.wish(f.ann)
        assertEquals(true, f.ctx.wishlist.present(wish).waitingForApproval); assertNull(f.jobs.claim(f.worker(), "w", "W"))
        assertEquals(1, f.jobs.deliveryJson()["waiting"]!!.jsonPrimitive.int)
        f.jobs.approve(wish.id); assertEquals(false, f.ctx.wishlist.present(wish).waitingForApproval); assertNotNull(f.jobs.claim(f.worker(), "w", "W"))
        assertEquals(409, assertFailsWith<ApiProblem> { f.jobs.approve(f.wish(f.ann, DiscoverKind.Artist, artist).id) }.status)
        f.wish(f.admin, id = otherAlbum); assertNotNull(f.jobs.claim(f.worker(), "w", "W"))
        f.jobs.setDelivery("off", true, false); assertNull(f.ctx.wishlist.present(wish).waitingForApproval)
    } }

    @Test fun aScanEndsTheJobAndAnAlbumThatIsHereIsNeverHandedOut() = runBlocking<Unit> { FixtureDiscoverUpstream().use { mb -> F(mb).use { f ->
        fun editions(group: String, recording: String) = """{"release-count":1,"releases":[{"id":"55555555-5555-4555-8555-555555555555","release-group":{"id":"$group"},"artist-credit":[{"name":"Radiohead"}],"media":[{"position":1,"track-count":1,"tracks":[{"position":1,"title":"Song","recording":{"id":"$recording","title":"Song"}}]}]}]}"""
        fun track(name: String, group: String) = Fixtures.track(f.config.musicFolder.resolve("$name.flac"), tags = mapOf("title" to "Song", "album" to name, "artist" to "Radiohead", "tracknumber" to "1", "MUSICBRAINZ_RELEASEGROUPID" to group, "MUSICBRAINZ_TRACKID" to song))
        mb.json("/ws/2/release", editions(album, song)); f.jobs.setDelivery("worker", false, false)
        val wish = f.wish(f.ann); val me = f.worker(); val id = f.jobs.claim(me, "w", "W")!!.str("id")!!; f.jobs.finish(me, id, "taken", null, null)
        track("Kid A Mnesia", album); f.ctx.scanner.scan(); f.ctx.wishFulfilment.drain()
        assertEquals("fulfilled", f.state(wish)); assertEquals("done", f.stateOfJob())
        // Ben asks for what came in the meantime.
        val ben = f.wish(f.ben); assertNull(f.jobs.claim(me, "w", "W")); assertEquals("fulfilled", f.state(ben)); assertEquals("done", f.stateOfJob())
    } } }

    @Test fun aSongBecomesItsAlbumAndAnArtistNothing() = runBlocking<Unit> { FixtureDiscoverUpstream().use { mb -> F(mb).use { f ->
        fun group(id: String, title: String, type: String, extra: String = "") = """{"id":"$id","title":"$title","primary-type":"$type","first-release-date":"2000-10-02"$extra}"""
        mb.json("/ws/2/recording/$song", """{"id":"$song","title":"Idioteque","artist-credit":[{"name":"Radiohead","artist":{"id":"$artist","name":"Radiohead"}}],"releases":[
            {"id":"a","status":"Official","release-group":${group(otherAlbum, "Best Of", "Album", ""","secondary-types":["Compilation"]""")}},{"id":"b","status":"Official","release-group":${group(album, "Kid A", "Album")}}]}""")
        f.jobs.setDelivery("worker", false, false); f.wish(f.ann, DiscoverKind.Artist, artist); f.wish(f.ann, DiscoverKind.Song, song, "Idioteque")
        f.jobs.drain(); val job = f.jobs.claim(f.worker(), "w", "W")!!
        assertEquals("Kid A", job["album"]!!.jsonObject.str("title")); assertEquals("Radiohead", job["album"]!!.jsonObject.str("artist")); assertEquals("Idioteque", job["song"]!!.jsonObject.str("title"))
        assertNull(f.jobs.claim(f.worker(), "w", "W"))
    } } }

    @Test fun lidarrGetsOneAlbumAndNothingElseOfItsArtist() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        f.connect(lidarr); lidarr.knows(album, "Kid A Mnesia", "Radiohead"); val wish = f.wish(f.ann); f.ctx.lidarrWishes.work()
        assertEquals("searching", f.state(wish)); val sent = lidarr.writes().single(); assertEquals("album", sent.path); assertEquals("POST", sent.method)
        val artist = sent.body!!["artist"]!!.jsonObject; val options = artist["addOptions"]!!.jsonObject
        assertEquals("none", artist.str("monitorNewItems")); assertEquals("none", options.str("monitor")); assertEquals(listOf(album), options["albumsToMonitor"]!!.jsonArray.map { it.jsonPrimitive.content }); assertEquals("false", options.str("searchForMissingAlbums"))
        assertEquals("/music", artist.str("rootFolderPath")); assertEquals("4", artist.str("qualityProfileId")); assertEquals("true", sent.body["addOptions"]!!.jsonObject.str("searchForNewAlbum")); assertEquals("true", sent.body.str("monitored"))
        f.ctx.lidarrWishes.work(); assertEquals(1, lidarr.writes().size)
    } } }

    @Test fun anArtistLidarrHasIsLeftAsItIs() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        f.connect(lidarr); lidarr.knows(album, "Kid A Mnesia", "Radiohead", artistId = 9); f.wish(f.ann); f.ctx.lidarrWishes.work()
        assertEquals(lidarr.catalogue[album]!!["artist"], lidarr.writes().single().body!!["artist"])
    } } }

    @Test fun anAlbumLidarrHasIsOnlyLookedFor() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        f.connect(lidarr); lidarr.albums += j("id" to 5, "foreignAlbumId" to album, "monitored" to false); f.wish(f.ann); f.ctx.lidarrWishes.work()
        assertEquals(listOf("album/monitor", "command"), lidarr.writes().map { it.path }); assertEquals(listOf(5), lidarr.searched.toList()); assertEquals("taken", f.stateOfJob())
    } } }

    @Test fun aLostAnswerNeverAddsTwice() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        f.connect(lidarr); lidarr.knows(album, "Kid A Mnesia", "Radiohead"); lidarr.loseAnswer = true; val wish = f.wish(f.ann); f.ctx.lidarrWishes.work()
        assertEquals(1, lidarr.writes().size); assertEquals(1, lidarr.albums.size); assertEquals("searching", f.state(wish))
    } } }

    @Test fun lidarrRefusingIsTriedAgainAndAnUnknownAlbumIsNotFound() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        f.connect(lidarr); lidarr.refuse = 503; val wish = f.wish(f.ann); f.ctx.lidarrWishes.work(); assertEquals("waiting", f.stateOfJob()); assertEquals("wanted", f.state(wish))
        lidarr.refuse = null; f.ctx.db.write { execute("UPDATE api_wish_job SET next_attempt=0") }; f.ctx.lidarrWishes.work(); assertEquals("unavailable", f.state(wish)); assertEquals(0, lidarr.writes().size)
    } } }

    @Test fun aLidarrThatIsAwayCountsAgainstNoAlbumButARefusedAlbumDoes() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        fun failures() = f.ctx.db.read { long("SELECT failures FROM api_wish_job") }
        f.connect(lidarr); lidarr.knows(album, "Kid A Mnesia", "Radiohead"); f.wish(f.ann); lidarr.refuse = 503
        repeat(6) { f.ctx.lidarrWishes.work() }; assertEquals("waiting", f.stateOfJob()); assertEquals(0, failures())
        lidarr.refuse = null; lidarr.refuseAdding = true; f.ctx.lidarrWishes.work(); assertEquals("waiting", f.stateOfJob()); assertEquals(1, failures())
    } } }

    @Test fun aWishTakenBackWhileLidarrIsAskedStartsNoSearch() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        f.connect(lidarr); lidarr.albums += j("id" to 5, "foreignAlbumId" to album, "monitored" to false); val wish = f.wish(f.ann)
        lidarr.beforeAlbum = { f.unwish(wish) }; f.ctx.lidarrWishes.work()
        assertEquals(0, lidarr.writes().size); assertEquals("cancelled", f.stateOfJob())
        f.wish(f.ann); lidarr.beforeAlbum = { f.jobs.setDelivery("off", false, false) }; f.ctx.lidarrWishes.work(); assertEquals(0, lidarr.writes().size)
    } } }

    @Test fun switchedOnAgainOnlyNewWishesGoUnlessAskedForTheEarlier() = runBlocking<Unit> { F().use { f ->
        f.jobs.setDelivery("worker", true, false); val asks = f.wish(f.ann); f.wish(f.admin, id = otherAlbum); val me = f.worker()
        f.jobs.setDelivery("off", false, false); f.jobs.setDelivery("worker", false, false)
        assertNull(f.jobs.claim(me, "w", "W"), "neither the one that waited for approval nor the one that waited for a worker")
        f.jobs.setDelivery("off", false, false); f.jobs.setDelivery("worker", false, true)
        assertEquals(setOf(album, otherAlbum), List(2) { f.jobs.claim(me, "w", "W")!!["album"]!!.jsonObject.str("musicbrainzReleaseGroupId")!! }.toSet()); assertEquals("wanted", f.state(asks))
    } }

    @Test fun aWishAgreedToOnceDoesNotWaitForApprovalAgain() = runBlocking<Unit> { F().use { f ->
        f.jobs.setDelivery("worker", true, false); val wish = f.wish(f.ann); f.jobs.approve(wish.id); val me = f.worker()
        val id = f.jobs.claim(me, "w", "W")!!.str("id")!!; f.jobs.finish(me, id, "taken", null, null); f.ctx.db.write { execute("UPDATE api_wish_job SET state='done'") }
        f.ctx.db.write { f.jobs.wished(this, f.ctx.wishlist.get(f.ann.id, wish.id)!!) }
        assertEquals(id, f.jobs.claim(me, "w", "W")!!.str("id"))
    } }

    @Test fun theKeyStaysWhereItBelongs() = runBlocking<Unit> { FakeLidarr().use { lidarr -> FakeLidarr("another-key").use { stranger -> F().use { f ->
        f.connect(lidarr); assertFalse(lidarr.key in f.jobs.connectionJson().toString()); assertFalse(lidarr.key in f.jobs.connection().toString()); assertEquals("true", f.jobs.connectionJson().str("hasKey"))
        val stored = f.ctx.db.read { single("SELECT lidarr_key FROM api_wish_delivery") { it.bytes("lidarr_key") } }!!; assertFalse(lidarr.key in stored.decodeToString())
        val moved = LidarrWishes.test(f.ctx.discoverHttp, f.jobs.changed(WishJobs.ConnectionChange(url = stranger.url)))
        assertEquals("refused-key", moved.str("problem")); assertEquals(0, stranger.requests.size, "the key goes only to the address it was entered for")
        f.jobs.connect(WishJobs.ConnectionChange(url = stranger.url)); assertEquals("false", f.jobs.connectionJson().str("hasKey"))
        f.jobs.disconnect(); assertEquals("off", f.jobs.delivery().to)
    } } } }

    @Test fun theTestSaysWhatIsWrongInOurOwnWords() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        suspend fun test(url: String = lidarr.url, key: String = lidarr.key) = LidarrWishes.test(f.ctx.discoverHttp, f.jobs.changed(WishJobs.ConnectionChange(url, key)))
        val good = test(); assertEquals("true", good.str("ok")); assertEquals("/music", good["rootFolders"]!!.jsonArray.single().jsonPrimitive.content); assertEquals("Lossless", good["qualityProfiles"]!!.jsonArray.single().jsonObject.str("name"))
        assertEquals("refused-key", test(key = "wrong").str("problem")); assertEquals("unreachable", test(url = "http://127.0.0.1:9").str("problem"))
        lidarr.appName = "Sonarr"; assertEquals("not-lidarr", test().str("problem")); lidarr.appName = "Lidarr"; lidarr.version = "0.8.1"; assertEquals("too-old", test().str("problem"))
        lidarr.refuse = 500; assertFalse("secret words" in test().toString()); assertEquals(0, lidarr.writes().size)
    } } }

    @Test fun anArtistLidarrDoesNotMonitorStaysSoAndTheAlbumIsLookedForAgainEachDay() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        f.connect(lidarr); lidarr.artists[9] = false; lidarr.albums += j("id" to 5, "foreignAlbumId" to otherAlbum, "artistId" to 9, "monitored" to true)
        lidarr.knows(album, "Kid A Mnesia", "Radiohead", artistId = 9); val wish = f.wish(f.ann); f.ctx.lidarrWishes.work()
        assertEquals(listOf("album"), lidarr.writes().map { it.path }, "nothing the household set there is touched"); assertEquals("taken", f.stateOfJob())
        f.ctx.lidarrWishes.lookAfter(); assertEquals(emptyList(), lidarr.searched.toList())
        fun aDay() = f.ctx.db.write { execute("UPDATE api_wish_job SET next_attempt=next_attempt-?", 25 * 3_600_000L) }
        aDay(); f.ctx.lidarrWishes.lookAfter(); f.ctx.lidarrWishes.lookAfter(); assertEquals(listOf(101), lidarr.searched.toList())
        lidarr.artists[9] = true; aDay(); f.ctx.lidarrWishes.lookAfter(); assertEquals(1, lidarr.searched.size, "Lidarr takes what turns up by itself now")
        lidarr.artists[9] = false; aDay(); f.unwish(wish); f.ctx.lidarrWishes.lookAfter(); assertEquals(1, lidarr.searched.size)
    } } }

    @Test fun whoAskedSeesWhenNothingIsFoundAndWhenItTurnsUpAfterAll() = runBlocking<Unit> { FakeLidarr().use { lidarr -> F().use { f ->
        f.connect(lidarr); lidarr.artists[9] = false; lidarr.albums += j("id" to 5, "foreignAlbumId" to album, "artistId" to 9, "monitored" to true)
        val wish = f.wish(f.ann); f.ctx.lidarrWishes.work(); f.ctx.lidarrWishes.lookAfter(); assertEquals("searching", f.state(wish))
        fun hours(n: Int) = f.ctx.db.write { execute("UPDATE api_wish_job SET updated=updated-?", n * 3_600_000L) }
        lidarr.queue[5] = "ok"; hours(30); f.ctx.lidarrWishes.lookAfter(); assertEquals("searching", f.state(wish), "it is downloading")
        lidarr.queue[5] = "warning"; f.ctx.lidarrWishes.lookAfter(); assertEquals("unavailable", f.state(wish), "it got stuck there")
        lidarr.queue[5] = "ok"; f.ctx.lidarrWishes.lookAfter(); assertEquals("searching", f.state(wish)); lidarr.queue.clear()
        lidarr.artists[9] = true; hours(2); f.ctx.lidarrWishes.lookAfter(); assertEquals("searching", f.state(wish), "it may still turn up by itself")
        hours(23); f.ctx.lidarrWishes.lookAfter(); assertEquals("unavailable", f.state(wish))
    } } }

    private fun deezerRow(id: Int, title: String, by: String = "Radiohead", type: String = "album", tracks: Int = 10) = j("id" to id, "title" to title, "md5_image" to "5bbfab8ae2def08b9d58932b5e6121a4", "nb_tracks" to tracks, "record_type" to type, "artist" to j("name" to by))
    private suspend fun F.search(query: String) = ctx.discover.search(ann.id, DiscoverKind.Album, query, PageRequest(20)).items

    @Test fun theOpenListLeavesOutNothingItKnowsAndNeverSaysWho() = runBlocking<Unit> { FixtureDiscoverUpstream().use { net -> F(net).use { f ->
        f.jobs.setDelivery("worker", false, false); f.wish(f.ann)
        f.ctx.db.write { execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
            VALUES('t1','a.flac',1,'',0,100,'15 Step','In Rainbows','al1','Radiohead','ar1','Radiohead','ar1',300,100000,'flac','audio/flac',1,1,'x')""") }
        net.json("/search/album", j("data" to listOf(deezerRow(1, "Kid A Mnesia (Deluxe Edition)"), deezerRow(2, "Kid A Mnesia"), deezerRow(3, "Amnesiac", type = "single"), deezerRow(4, "Hail to the Thief"), deezerRow(6, "In Rainbows (Expanded Edition)", tracks = 1), deezerRow(9, "In Rainbows", tracks = 1))).toString())
        net.json("/search/track", j("data" to listOf(j("id" to 77, "title" to "There There", "artist" to j("name" to "Radiohead"), "album" to j("id" to 5, "title" to "The Best Of")))).toString())
        val items = f.search("there there")
        assertEquals(listOf("The Best Of", "Kid A Mnesia", "Hail to the Thief", "In Rainbows", "Amnesiac"), items.map { it.title }); assertEquals(listOf("In Rainbows"), items.filter { it.availability.status == "held" }.map { it.title })
        assertEquals(album, items[1].externalIds.target(DiscoverKind.Album), "the earlier wish"); assertEquals("deezer:4", items[2].externalIds.target(DiscoverKind.Album))
        assertTrue(items.all { it.wishable && it.id.isNotEmpty() } && items[1].artworkId != null)
        assertTrue(net.requests.none { r -> listOf("ann", f.ann.id).any { it in r.query.toString() + r.headers } }); assertTrue(net.requests.none { it.path.startsWith("/ws/2") })
        // A refusal comes as a 200. It is left alone then, and MusicBrainz answers.
        net.json("/search/album", """{"error":{"type":"Exception","message":"Quota limit exceeded","code":4}}"""); net.json("/ws/2/release-group", """{"release-group-count":0,"release-groups":[]}""")
        fun asked() = net.requests.count { it.path == "/search/album" }
        val before = asked(); f.search("one"); f.search("two"); assertEquals(before + 1, asked()); assertEquals(2, net.requests.count { it.path == "/ws/2/release-group" })
    } } }

    @Test fun anAlbumFromTheOpenListGoesOutOnceItsIdIsCertain() = runBlocking<Unit> { FixtureDiscoverUpstream().use { net -> F(net).use { f ->
        f.jobs.setDelivery("worker", false, false); val me = f.worker()
        fun ask(user: User, id: String) = f.ctx.wishlist.add(user.id, AddWish(DiscoverKind.Album, mapOf(DEEZER_ALBUM to id), WishSnapshot("Kid A Mnesia", "Radiohead"), WishSource("search"), UUID.randomUUID().toString())).wish!!
        fun now(wish: Wish) = f.ctx.wishlist.get(wish.userId, wish.id)!!
        val earlier = f.wish(f.ann); val wish = ask(f.ann, "7"); assertEquals("pending", now(wish).match); assertEquals(wish.id, ask(f.ann, "7").id)
        net.json("/album/7", JsonObject(deezerRow(7, "Kid A Mnesia") + j("upc" to "634904078164")).toString())
        val group = """{"id":"$album","title":"Kid A Mnesia","primary-type":"Album"}"""; val by = """"artist-credit":[{"name":"Radiohead"}]"""
        net.json("/ws/2/release", """{"releases":[{"id":"$otherAlbum",$by,"release-group":$group}]}"""); f.jobs.drain()
        assertEquals("found", now(wish).match); assertEquals(mapOf(DEEZER_ALBUM to "7", "musicbrainzReleaseGroupId" to album), now(wish).externalIds)
        assertNull(f.ctx.wishlist.get(f.ann.id, earlier.id), "one album, one wish"); assertEquals(album, f.jobs.claim(me, "w", "W")!!["album"]!!.jsonObject.str("musicbrainzReleaseGroupId")); assertNull(f.jobs.claim(me, "w", "W"))
        // Two albums of that name: nobody can tell which, so nothing goes out until an administrator says.
        net.json("/album/8", JsonObject(deezerRow(8, "Live")).toString()); net.json("/ws/2/url", "{}", 404)
        net.json("/ws/2/release-group", """{"release-groups":[{"id":"$album","title":"Live","primary-type":"Album",$by},{"id":"$otherAlbum","title":"Live","primary-type":"Album",$by}]}""")
        val unsure = ask(f.ben, "8"); f.jobs.drain(); assertEquals("none", now(unsure).match); assertEquals("wanted", now(unsure).state); assertNull(f.jobs.claim(me, "w", "W"))
        val admin = f.ctx.apiAuth.authenticate("Bearer " + f.token(f.admin, "admin"))!!
        f.ctx.wishlist.setAlbum(admin, unsure.id, mapOf("musicbrainzReleaseGroupId" to otherAlbum), null); assertEquals("found", now(unsure).match)
        assertEquals(otherAlbum, f.jobs.claim(me, "w", "W")!!["album"]!!.jsonObject.str("musicbrainzReleaseGroupId")); f.unwish(now(unsure)); assertNull(f.ctx.wishlist.get(f.ben.id, unsure.id))
    } } }

    @Test fun aSongByItsIsrcFetchesOneAlbumAndOnlyTheSongIsKept() = runBlocking<Unit> { FixtureDiscoverUpstream().use { net -> F(net).use { f ->
        f.jobs.setDelivery("worker", false, false); val me = f.worker(); val isrc = "GBAYE0000810"
        fun release(id: String, title: String, extra: String = "") = """{"id":"$id","status":"Official","artist-credit":[{"name":"Radiohead"}],"release-group":{"id":"$id","title":"$title","primary-type":"Album"$extra}}"""
        net.json("/ws/2/recording", """{"recordings":[{"id":"$song","title":"Idioteque","artist-credit":[{"name":"Radiohead"}],"releases":[${release(otherAlbum, "The Best Of", ""","secondary-types":["Compilation"]""")},${release(album, "Kid A")}]}]}""")
        fun ask(user: User, source: WishSource) = f.ctx.wishlist.add(user.id, AddWish(DiscoverKind.Song, targetIds(DiscoverKind.Song, "isrc:$isrc"), WishSnapshot("Idioteque", "Radiohead"), source, UUID.randomUUID().toString())).wish!!
        // From a service: the original, not the collection. A second person's makes no second order.
        val ann = ask(f.ann, WishSource("api")); val ben = ask(f.ben, WishSource("api")); assertEquals(ann.id, ask(f.ann, WishSource("api")).id); f.jobs.drain()
        val job = f.jobs.claim(me, "w", "W")!!; assertEquals(album, job["album"]!!.jsonObject.str("musicbrainzReleaseGroupId")); assertNull(f.jobs.claim(me, "w", "W"))
        assertEquals(mapOf(SONG_ISRC to isrc, "musicbrainzRecordingId" to song, "musicbrainzReleaseGroupId" to album), f.ctx.wishlist.get(f.ann.id, ann.id)!!.externalIds)
        f.jobs.finish(me, job.str("id")!!, "taken", null, null)
        // The album comes tagged with another recording of the song, as remasters are.
        for ((number, title) in listOf(1 to "Idioteque", 2 to "Optimistic")) Fixtures.track(f.config.musicFolder.resolve("$number.flac"), tags = mapOf("title" to title, "album" to "Kid A", "artist" to "Radiohead", "tracknumber" to "$number", "MUSICBRAINZ_RELEASEGROUPID" to album, "MUSICBRAINZ_TRACKID" to "66666666-6666-4666-8666-66666666666$number"))
        f.ctx.scanner.scan(); f.ctx.wishFulfilment.drain()
        assertEquals(listOf("fulfilled", "fulfilled"), listOf(ann, ben).map(f::state)); assertEquals("done", f.stateOfJob())
        assertEquals(listOf("song Idioteque"), f.ctx.db.read { query("SELECT i.item_type,t.title FROM library_item i LEFT JOIN track t ON t.id=i.item_id WHERE i.user_id=?", f.ann.id) { it.string("item_type") + " " + it.stringOrNull("title") } })
        // From the page of an album that has it: that album, even a collection.
        net.json("/album/9", JsonObject(deezerRow(9, "The Best Of", tracks = 1) + j("upc" to "634904078164")).toString()); net.json("/album/9/tracks", """{"data":[{"title":"Idioteque","isrc":"GBAYE0000999","artist":{"name":"Radiohead"},"track_position":1,"disk_number":1}]}""")
        net.json("/ws/2/release", """{"releases":[${release(otherAlbum, "The Best Of", ""","secondary-types":["Compilation"]""")}]}""")
        val page = f.ctx.discover.album(f.ben.id, "deezer:9"); val shown = page.tracks.items.single(); assertEquals("isrc:GBAYE0000999", shown.externalIds.target(DiscoverKind.Song)); assertEquals("held", shown.availability.status)
        val cat = f.ctx.users.create("cat", "password", false)
        f.ctx.wishlist.add(cat.id, AddWish(DiscoverKind.Song, shown.externalIds, WishSnapshot("Idioteque", "Radiohead"), WishSource("album", page.item.id), UUID.randomUUID().toString())); f.jobs.drain()
        assertEquals(otherAlbum, f.ctx.songIdentity.find("GBAYE0000999", "Radiohead", "deezer:9")!!.album.externalIds[DiscoverKind.Album.registryKey])
        assertNull(f.jobs.claim(me, "w", "W"), "the song is here on Kid A")
    } } }

    @Test fun songWithoutRecordingIdAndUnknownReleaseGroupDoNotBlockLaterJobs() = runBlocking<Unit> { FixtureDiscoverUpstream().use { net -> F(net).use { f ->
        f.jobs.setDelivery("worker", false, false); val me = f.worker()
        // An ISRC song wish matched manually by an admin has no MusicBrainz recording id.
        val isrcWish = f.ctx.wishlist.add(f.ann.id, AddWish(DiscoverKind.Song, targetIds(DiscoverKind.Song, "isrc:USXXX2600001"), WishSnapshot("Rare Track", "Radiohead"), WishSource("api"), UUID.randomUUID().toString())).wish!!
        val admin = f.ctx.apiAuth.authenticate("Bearer " + f.token(f.admin, "admin"))!!
        f.ctx.wishlist.setAlbum(admin, isrcWish.id, mapOf("musicbrainzReleaseGroupId" to album), null)
        // A second job sits behind it whose artist is in the library and whose release group 404s at MusicBrainz.
        f.ctx.db.write {
            execute("INSERT OR IGNORE INTO music_folder(id,name,path) VALUES(1,'Music','music')")
            execute("INSERT INTO artist(id,name,sort_name,album_count,song_count,search) VALUES('ar1','Radiohead','radiohead',1,1,'radiohead')")
            execute("INSERT INTO album(id,name,sort_name,album_artist,artist_id,compilation,song_count,duration,size,created,search) VALUES('al1','Other','other','Radiohead','ar1',0,1,1,1,1,'x')")
            execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
                VALUES('t1','t1.flac',1,'',0,100,'Unrelated','Other','al1','Radiohead','ar1','Radiohead','ar1',200,100000,'flac','audio/flac',1,1,'x')""")
            execute("INSERT INTO track_artist VALUES('t1','artist','ar1','Radiohead',0)")
        }
        net.json("/ws/2/release", "{}", 404)
        f.wish(f.ben, id = otherAlbum, title = "Behind It")

        val first = f.jobs.claim(me, "w", "W")!!
        val songObj = first["song"]!!.jsonObject
        assertEquals("Rare Track", songObj.str("title"))
        assertFalse("musicbrainzRecordingId" in songObj)
        assertEquals(2, f.jobs.list(me, null)["items"]!!.jsonArray.size)

        val second = f.jobs.claim(me, "w", "W")!!
        assertEquals(otherAlbum, second["album"]!!.jsonObject.str("musicbrainzReleaseGroupId"))
        assertNull(f.jobs.claim(me, "w", "W"))

        // A job whose stored wish cannot be formatted is passed over so later jobs still go out.
        val broken = f.wish(f.ann, id = artist, title = "Broken")
        val afterBroken = f.wish(f.ben, id = "99999999-9999-4999-8999-999999999999", title = "Still Claimable")
        f.ctx.db.write { execute("UPDATE wishlist_wish SET external_ids='{' WHERE id=?", broken.id) }
        val third = f.jobs.claim(me, "w", "W")!!
        assertEquals(afterBroken.externalIds["musicbrainzReleaseGroupId"], third["album"]!!.jsonObject.str("musicbrainzReleaseGroupId"))
    } } }

    /** What happened on 2026-12-24: The Fame Monster was here inside a deluxe edition of The Fame, and its download took that one's place. */
    @Test fun nothingGoesOutForMusicThatIsHereUnderAnotherAlbumsName() = runBlocking<Unit> { FakeLidarr().use { lidarr -> FixtureDiscoverUpstream().use { net -> F(net).use { f ->
        fun here(id: String, title: String, album: String, seconds: Int) = f.ctx.db.write { execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search)
            VALUES(?,?,1,'',0,100,?,?,?,'Radiohead','ar1','Radiohead','ar1',?,100000,'flac','audio/flac',1,1,'x')""", id, "$id.flac", title, album, "al-$album", seconds); execute("INSERT INTO track_artist VALUES(?,'artist','ar1','Radiohead',0)", id) }
        f.ctx.db.write { execute("INSERT OR IGNORE INTO music_folder(id,name,path) VALUES(1,'Music','music')"); execute("INSERT INTO artist(id,name,sort_name,album_count,song_count,search) VALUES('ar1','Radiohead','radiohead',1,3,'radiohead')"); execute("INSERT OR REPLACE INTO meta(key,value) VALUES('discover_scan_stamp','1')") }
        f.ctx.db.write { for (name in listOf("The Deluxe", "Live in Paris")) execute("INSERT INTO album(id,name,sort_name,album_artist,artist_id,compilation,song_count,duration,size,created,search) VALUES(?,?,'x','Radiohead','ar1',0,1,1,1,1,'x')", "al-$name", name) }
        here("t1", "Alejandro", "The Deluxe", 274); here("t2", "Monster", "The Deluxe", 249); here("t3", "Speechless", "The Deluxe", 270); here("t4", "Teeth", "Live in Paris", 221)
        f.connect(lidarr); lidarr.knows(album, "Eight Songs", "Radiohead"); lidarr.knows(otherAlbum, "Four Songs", "Radiohead")
        fun edition(group: String, vararg songs: Pair<String, Int>) = net.json("/ws/2/release", """{"release-count":1,"releases":[{"id":"$group","artist-credit":[{"name":"Radiohead"}],"release-group":{"id":"$group"},"media":[{"position":1,"track-count":${songs.size},"tracks":[${
            songs.withIndex().joinToString(",") { (i, s) -> """{"position":${i + 1},"title":"${s.first}","length":${s.second * 1000},"artist-credit":[{"name":"Radiohead"}],"recording":{"id":"5555555$i-5555-4555-8555-555555555555","title":"${s.first}"}}""" }}]}]}]}""")
        edition(album, "Alejandro" to 275, "Monster" to 250, "Speechless" to 271); val whole = f.wish(f.ann, title = "Eight Songs"); f.ctx.lidarrWishes.work()
        assertEquals("fulfilled", f.state(whole)); assertEquals(0, lidarr.writes().size)
        // One of them is here only live, so it is asked for.
        edition(otherAlbum, "Alejandro" to 275, "Teeth" to 221); f.wish(f.ann, id = otherAlbum, title = "Four Songs"); f.ctx.lidarrWishes.work(); assertEquals(listOf("album"), lidarr.writes().map { it.path })
        // Without a recycle bin what an import replaces is gone, so nothing goes out at all.
        lidarr.recycleBin = ""; f.wish(f.ann, id = artist, title = "Another"); f.ctx.lidarrWishes.work(); assertEquals(1, lidarr.writes().size)
        assertEquals("no-recycle-bin", LidarrWishes.test(f.ctx.discoverHttp, f.jobs.connection()).str("problem"))
    } } } }

    @Test fun theRoutesAskForTheirOwnPermission() = testApplication { F().use { f ->
        application { dulcetModule(f.ctx) }
        val worker = f.token(f.admin, "wish:fulfil"); val admin = f.token(f.admin, "admin"); val person = f.token(f.ann, "user:read", "user:write")
        assertFailsWith<IllegalArgumentException> { f.token(f.ann, "wish:fulfil") }
        suspend fun call(method: HttpMethod, path: String, token: String, body: JsonObject? = null) = client.request("/dulcet/v1$path") { this.method = method; bearerAuth(token); if (body != null) { contentType(ContentType.Application.Json); setBody(body.toString()) } }
        suspend fun HttpResponse.obj() = Json.parseToJsonElement(bodyAsText()).jsonObject
        val claim = j("worker" to j("id" to "my-fetcher", "name" to "My Fetcher"))
        for (token in listOf(person, admin)) assertEquals(403, call(HttpMethod.Post, "/wish-jobs/claim", token, claim).status.value)
        for (path in listOf("/admin/wish-delivery", "/admin/connections/lidarr", "/me/wishes")) assertEquals(403, call(HttpMethod.Get, path, worker).status.value, path)
        assertEquals("off", call(HttpMethod.Get, "/admin/wish-delivery", admin).obj().str("to"))
        assertEquals(409, call(HttpMethod.Put, "/admin/wish-delivery", admin, j("to" to "lidarr", "approval" to false)).status.value)
        assertEquals(200, call(HttpMethod.Put, "/admin/wish-delivery", admin, j("to" to "worker", "approval" to true)).status.value)
        assertEquals(204, call(HttpMethod.Post, "/wish-jobs/claim", worker, claim).status.value)
        for (types in listOf("", "?types=wishJob")) client.prepareGet("/dulcet/v1/events$types") { bearerAuth(worker) }.execute { assertEquals(200, it.status.value, types); assertTrue("heartbeat" in it.bodyAsChannel().readUTF8Line().orEmpty()) }
        assertEquals(403, client.get("/dulcet/v1/events?types=wishJob") { bearerAuth(person) }.status.value)
        val wish = f.wish(f.ann); assertEquals("true", call(HttpMethod.Get, "/me/wishes/${wish.id}", person).obj().str("waitingForApproval"))
        assertEquals("false", call(HttpMethod.Post, "/admin/wishes/${wish.id}/approve", admin).obj().str("waitingForApproval"))
        assertEquals(400, call(HttpMethod.Post, "/wish-jobs/claim", worker, j("worker" to j("id" to "Not Plain", "name" to "x"))).status.value)
        val job = call(HttpMethod.Post, "/wish-jobs/claim", worker, claim); assertEquals(200, job.status.value); val id = job.obj().str("id")!!
        assertEquals("My Fetcher", ctx(f, id)); assertFalse("worker" in call(HttpMethod.Get, "/wish-jobs/$id", worker).obj())
        assertEquals("working", call(HttpMethod.Post, "/wish-jobs/$id/alive", worker).obj().str("state"))
        assertEquals(400, call(HttpMethod.Post, "/wish-jobs/$id/finish", worker, j("outcome" to "taken", "note" to "x".repeat(1001))).status.value)
        assertEquals("taken", call(HttpMethod.Post, "/wish-jobs/$id/finish", worker, j("outcome" to "taken", "reference" to "77")).obj().str("state"))
        assertEquals("searching", call(HttpMethod.Patch, "/wish-jobs/$id", worker, j("state" to "searching")).let { f.state(wish) })
        assertEquals(1, call(HttpMethod.Get, "/wish-jobs", worker).obj()["items"]!!.jsonArray.size)
        assertTrue("dulcetRequests" in client.get("/rest/getOpenSubsonicExtensions?f=json").bodyAsText())
        val events = f.ctx.db.read { query("SELECT type,scopes FROM api_event WHERE type LIKE 'wishJob%'") { it.string("type") to it.string("scopes") } }
        assertEquals(setOf("wishJob" to "wish:fulfil", "wishJob.waiting" to "wish:fulfil"), events.toSet())
    } }
    private fun ctx(f: F, id: String) = f.ctx.db.read { string("SELECT worker_name FROM api_wish_job WHERE id=?", id) }
}
