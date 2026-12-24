package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.DiscoverSettings
import com.legitimateapps.dulcet.server.discover.HeldSong
import com.legitimateapps.dulcet.server.discover.PopularRecording
import com.legitimateapps.dulcet.server.discover.SongOrder
import com.legitimateapps.dulcet.server.discover.SongTitles
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import com.legitimateapps.dulcet.server.integrations.ArtistRef
import com.legitimateapps.dulcet.server.integrations.Reach
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What an artist's Play and a search for the artist lead with. Mistakes here are heard, not seen: nothing fails. */
class TopSongsTest {
    private val artistMbid = "11111111-2222-4333-8444-555555555555"
    /** Without anything known the order is each record's opener, newest record first: Cactus, Bamboo, Aardvark. */
    private val catalog = listOf("Alpha" to listOf("Aardvark", "Abacus", "Acorn"), "Beta" to listOf("Bamboo", "Banjo", "Barn"), "Gamma" to listOf("Cactus", "Cedar", "Cobalt"))
    private fun titles(vararg names: String) = """{"data":[${names.joinToString { "{\"id\":\"9\",\"title\":\"$it\"}" }}]}"""

    private fun server(name: String, deezer: FixtureDiscoverUpstream.() -> Unit, block: suspend ApplicationTestBuilder.(ServerContext, FixtureDiscoverUpstream) -> Unit) = FixtureDiscoverUpstream().use { outside ->
        testApplication {
            val root = Files.createTempDirectory(name)
            val ctx = ServerContext(
                Config(
                    testMode = true, port = 0, bind = "127.0.0.1", musicFolder = root.resolve("music").also(Files::createDirectories), dataFolder = root.resolve("data"),
                    ffmpeg = Fixtures.ffmpeg, ffprobe = Fixtures.ffprobe, scanOnStart = false, lrclibUrl = null,
                    discover = DiscoverSettings(
                        musicBrainzUrl = outside.baseUrl, musicBrainzMinGapMillis = 0, coverArtArchiveUrl = outside.baseUrl, deezerUrl = outside.baseUrl, deezerImagesUrl = outside.baseUrl, deezerMinGapMillis = 0,
                        listenBrainzUrl = outside.baseUrl, listenBrainzLabsUrl = outside.baseUrl, listenBrainzToken = "token-canary",
                    ),
                ),
                Db.temporary(),
            )
            ctx.discoverHttp.configureOrigin(outside.baseUrl, 0)
            ctx.testing.replace(buildJsonObject { put("discoverArtworkAllowLoopback", true) })
            outside.json("/1/popularity/top-recordings-for-artist/$artistMbid", """[
                {"recording_name":"Not Held","total_listen_count":9000,"total_user_count":900},{"recording_name":"Cedar","total_listen_count":5000,"total_user_count":500},
                {"recording_name":"Banjo","total_listen_count":4000,"total_user_count":400},{"recording_name":"Cobalt (Live)","total_listen_count":3000,"total_user_count":300}]""")
            outside.deezer()
            val answered = CountDownLatch(2)
            ctx.artistPopularity.afterRefresh = { answered.countDown() }
            ctx.artistPopularity.afterKnown = { answered.countDown() }
            catalog.forEachIndexed { year, (album, songs) ->
                songs.forEachIndexed { i, title ->
                    Fixtures.track(ctx.config.musicFolder.resolve("$album/$i.flac"), seconds = 90.0, tags = mapOf(
                        "title" to title, "album" to album, "artist" to "Test Artist", "album_artist" to "Test Artist", "track" to "${i + 1}", "date" to "${2018 + year}", "MUSICBRAINZ_ARTISTID" to artistMbid,
                    ))
                }
            }
            ctx.scanner.scan()
            assertTrue(answered.await(20, TimeUnit.SECONDS), "both answers after the scan")
            application { dulcetModule(ctx) }
            try { block(ctx, outside) } finally { ctx.close(); ctx.db.close() }
        }
    }

    private suspend fun ApplicationTestBuilder.titles(user: String, method: String, container: String, vararg query: Pair<String, String>) =
        client.rest(method, user, "password", *query)[container]!!.jsonObject["song"]!!.jsonArray.map { it.jsonObject["title"]!!.jsonPrimitive.content }
    private suspend fun ApplicationTestBuilder.top(user: String) = titles(user, "getTopSongs", "topSongs", "artist" to "Test Artist")
    private suspend fun ApplicationTestBuilder.search(user: String) = titles(user, "search3", "searchResult3", "query" to "test artist", "songCount" to "50")

    private val face = "a".repeat(32); private val otherFace = "b".repeat(32)
    private fun row(id: Int, fans: Int, picture: String) = """{"id":"$id","name":"Test Artist","nb_fan":$fans,"picture_small":"https://pictures.test/images/artist/$picture/56x56-000000-80-0-0.jpg"}"""
    private fun FixtureDiscoverUpstream.photo(of: String, last: Int) = respond("/images/artist/$of/1000x1000-000000-80-0-0.jpg", body = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), last.toByte(), 0, 0, 0xff.toByte(), 0xd9.toByte()))
    private fun ServerContext.photo() = integrations.cachedArtistImage(ArtistRef(artistMbid, ""), Reach.Library)?.key

    /** A stranger's face on an artist's page is worse than none, and nothing else would tell. */
    @Test fun `an artist's photo is of the one whose songs are held, and no photo stays none`() {
        for ((theirs, expected) in listOf(face to "deezer:$face", "" to null, "d41d8cd98f00b204e9800998ecf8427e" to null)) server("photo", {
            json("/search/artist", """{"data":[${row(1, 9_000_000, otherFace)},${row(2, 50, theirs)}]}""")
            json("/artist/1/top", titles("Acorn", "Somebody Else's Hit")); json("/artist/1/albums", titles("Their Record"))
            json("/artist/2/top", titles("Bamboo", "Abacus")); json("/artist/2/albums", titles("Beta"))
            photo(face, 1); photo(otherFace, 2)
        }) { ctx, outside ->
            assertEquals(expected, ctx.photo())
            assertEquals(if (expected == null) 0 else 1, outside.requests.count { it.path.startsWith("/images/") })
        }
        server("photo-namesake", {
            json("/search/artist", """{"data":[${row(1, 9_000_000, otherFace)}]}""")
            json("/artist/1/top", titles("Acorn", "Somebody Else's Hit")); json("/artist/1/albums", titles("Their Record")); photo(otherFace, 2)
        }) { ctx, it ->
            assertEquals(null, ctx.photo())
            // One title in common is little to go by: the song must also be as long as the one held.
            suspend fun face(seconds: Double) = ctx.artistPopularity.known.theirs("Test Artist", listOf("Little Things"), emptyList(), listOf("Little Things" to seconds)).photo
            it.json("/artist/1/top", """{"data":[{"title":"Little Things","rank":"900","duration":157}]}""")
            kotlinx.coroutines.runBlocking { assertEquals(otherFace, face(156.1)); assertEquals(null, face(201.0)) }
        }
    }

    @Test fun `the artist's best known songs lead, from the one of that name whose songs are held`() = server("top-known", {
        json("/search/artist", """{"data":[{"id":"1","name":"Test Artist","nb_fan":9000000},{"id":"2","name":"test artist","nb_fan":50},{"id":"3","name":"Test Artists","nb_fan":10}]}""")
        // Far better known, and one song happens to have the same name.
        json("/artist/1/top", titles("Acorn", "Somebody Else's Hit")); json("/artist/1/albums", titles("Their Record"))
        json("/artist/2/top", titles("Bamboo", "Gone Song", "Abacus (feat. A Guest)", *Array(95) { "Other $it" })); json("/artist/2/albums", titles("Beta"))
    }) { ctx, outside ->
        val alice = ctx.users.create("alice", "password", false); val bob = ctx.users.create("bob", "password", false)
        assertEquals(listOf("Bamboo", "Abacus", "Cedar", "Banjo"), top("alice").take(4))
        assertEquals(listOf("Bamboo", "Abacus", "Cedar", "Banjo"), search("alice").take(4))
        // Only the caller's own listening moves the order.
        fun annotate(user: String, title: String, plays: Int, rating: Int) = ctx.db.write {
            execute("INSERT INTO annotation(user_id,item_type,item_id,play_count,rating,played) SELECT ?,'song',id,?,?,1000 FROM track WHERE title=?", user, plays, rating, title)
        }
        annotate(bob.id, "Barn", 15, 0); annotate(bob.id, "Bamboo", 0, 1)
        assertEquals(listOf("Bamboo", "Abacus"), top("alice").take(2))
        assertEquals(listOf("Barn", "Abacus"), top("bob").take(2)); assertEquals("Bamboo", top("bob").last())
        annotate(alice.id, "Aardvark", 1, 0)
        assertEquals(listOf("Bamboo", "Abacus", "Cedar", "Banjo", "Aardvark"), top("alice").take(5))
        // The name is all Deezer is told. Neither pages nor another start ask again.
        val asked = outside.requests.toList()
        assertEquals(setOf(mapOf("limit" to "25", "q" to "Test Artist"), mapOf("limit" to "100"), emptyMap()), asked.map { it.query }.toSet())
        assertTrue(asked.filter { "authorization" in it.headers }.all { it.path.startsWith("/1/popularity/") })
        assertFalse(asked.any { "alice" in "$it" || "bob" in "$it" })
        assertEquals(emptyList(), com.legitimateapps.dulcet.server.discover.KnownSongs(ctx.db, ctx.deezer).due())
    }

    @Test fun `an artist Deezer has only a namesake of keeps ListenBrainz's order`() = server("top-namesake", {
        json("/search/artist", """{"data":[{"id":"1","name":"Test Artist","nb_fan":9000000}]}""")
        json("/artist/1/top", titles("Acorn", "Somebody Else's Hit")); json("/artist/1/albums", titles("Their Record"))
    }) { ctx, _ ->
        ctx.users.create("alice", "password", false)
        assertEquals(listOf("Cedar", "Banjo", "Cactus"), top("alice").take(3))
    }

    @Test fun `the ordinary version leads, copies are one song, and the figures only change hands`() {
        val held = listOf("Pools (Drank) (extended version)", "Pools (Drank)", "Crush (album version)", "Crush", "Old", "Snow (Live)", "Silent Night", "New")
            .map { HeldSong(it, it, null) }
        val heard = listOf("Pools (Drank) (extended version)" to 900L, "Old" to 800L, "Crush" to 700L, "Silent Night" to 5L).map { (title, people) -> PopularRecording(null, title, people, people) }
        fun order(vararg known: String) = SongOrder.of(held, heard, known.toList()).map { it.copies to it.listeners }
        val crush = listOf("Crush (album version)", "Crush")
        assertEquals(listOf(listOf("Pools (Drank)"), listOf("Old"), crush, listOf("Silent Night"), listOf("Pools (Drank) (extended version)")), order().map { it.first })
        // Two known songs change places with better counted ones, and 5, 700, 800 and 900 still each go to one song.
        val others = List(95) { "Other $it" }.toTypedArray()
        assertEquals(
            listOf(crush to 900L, listOf("New") to 800L, listOf("Silent Night") to 700L, listOf("Pools (Drank)") to 5L, listOf("Old") to 4L, listOf("Pools (Drank) (extended version)") to 3L),
            order("Silent Night", "New", "Crush - Remastered 2011", *others),
        )
        // A list that is all Deezer has, and lacks the biggest hit, doesn't hide it.
        assertEquals(listOf("Old"), SongOrder.of(held, listOf(PopularRecording(null, "Old", 9, 9)), listOf("New", "Crush")).first().copies)
    }

    @Test fun `a new record and a Christmas record don't push the known songs back`() {
        val today = java.time.LocalDate.of(2026, 12, 24)
        val old = List(20) { HeldSong("Old $it", "Old $it", null, "First", "2010") }
        fun order(released: String, vararg copies: HeldSong): List<String> {
            val held = old + HeldSong("New", "New", null, "Second", released) + HeldSong("So Much Wine", "So Much Wine", null, "A Christmas Record") + HeldSong("Silent Night", "Silent Night", null, "A Christmas Record") + copies
            val heard = (old.map { it.title } + "New" + "So Much Wine").mapIndexed { i, title -> PopularRecording(null, title, 1000L - i, 1000L - i) }
            return SongOrder.of(held, heard, listOf("So Much Wine", "New") + List(95) { "Old $it" }, today).map { it.copies.first() }
        }
        assertTrue(order("2025-12-24").indexOf("New") < 4)
        val place = order("2026-08-14").indexOf("New")
        assertTrue(place in 5..12, "$place"); assertEquals(place, order("2026").indexOf("New"))
        // A single of today with an older copy isn't new.
        assertTrue(order("2026-08-14", HeldSong("New, first", "New", null, "First", "2010")).indexOf("New") < 4)
        assertTrue(order("2025-12-24").indexOf("So Much Wine") > 15)
        assertEquals(SongTitles.song("Guess"), SongTitles.song("Guess featuring billie eilish"))
        for (guest in listOf("(feat. A Guest)", "feat. A Guest", "ft. A Guest", "(with A Guest)", "[with A Guest]")) assertEquals(SongTitles.song("Guess"), SongTitles.song("Guess $guest"), guest)
    }
}
