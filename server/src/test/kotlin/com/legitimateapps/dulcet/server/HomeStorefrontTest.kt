package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.TopSongs
import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.DiscoverSettings
import com.legitimateapps.dulcet.server.discover.KnownSong
import com.legitimateapps.dulcet.server.discover.PopularRecording
import com.legitimateapps.dulcet.server.discover.SongPopularity
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.time.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** The version 2 shelves of dulcetHome, over catalog rows written directly: what qualifies and who may see it. */
class HomeStorefrontTest {
    private fun mbid(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private fun at(date: String) = LocalDate.parse(date).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val december = at("2026-12-19")
    private val v2 = listOf("newReleases", "newSongs", "essentials", "topSongs", "christmas", "hiRes", "hearTheRest", "because1", "because2", "because3")

    class World(val ctx: ServerContext, val lb: FixtureDiscoverUpstream) {
        private val artists = HashMap<String, Int>()
        fun artist(name: String, mbid: String) = ctx.db.write {
            artists[name] = artists.size
            execute("INSERT INTO artist(id,name,sort_name,mbz_artist_id,album_count,song_count,search) VALUES(?,?,?,?,1,1,?)", "ar-$name", name, name, mbid, fold(name))
        }
        /** Song ids are "album/1", "album/2"…; [listeners] is every song's figure. */
        fun album(id: String, artist: String, songs: Int = 8, listeners: Long = 0, date: String = "2001-02-03", folder: Int = 1, hiRes: Boolean = false, genre: String? = null, seconds: (Int) -> Int = { 200 }, titles: (Int) -> String = { "$id song $it" }) = ctx.db.write {
            execute("INSERT INTO album(id,name,sort_name,album_artist,artist_id,genre,compilation,song_count,duration,size,created,search) VALUES(?,?,?,?,?,?,0,?,1,1,1,?)", id, id, id, artist, "ar-$artist", genre, songs, fold(id))
            execute("INSERT INTO album_artist VALUES(?,?,?,0)", id, "ar-$artist", artist)
            for (n in 1..songs) {
                execute(
                    """INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,track_no,year,release_date,duration,bitrate,sample_rate,bit_depth,suffix,content_type,created,updated,search)
                        VALUES(?,?,?,?,1,1,?,?,?,?,?,?,?,?,?,?,?,900,?,?,'flac','audio/flac',1,1,?)""",
                    "$id/$n", "$id/$n.flac", folder, id, titles(n), id, id, artist, "ar-$artist", artist, "ar-$artist", n, date.take(4).toInt(), date, seconds(n), if (hiRes) 96000 else 44100, if (hiRes) 24 else 16, fold(titles(n)),
                )
                execute("INSERT INTO track_artist VALUES(?,'artist',?,?,0)", "$id/$n", "ar-$artist", artist)
                genre?.let { execute("INSERT INTO track_genre VALUES(?,?)", "$id/$n", it) }
                if (listeners > 0) execute("INSERT INTO track_popularity VALUES(?,?)", "$id/$n", listeners)
            }
        }
        fun ready() = SongPopularity(ctx.db).reconcile()
        fun add(user: User, type: String, id: String, at: Long = 1) = ctx.db.write { execute("INSERT INTO library_item VALUES(?,?,?,?)", user.id, type, id, at) }
        fun annotate(user: User, type: String, id: String, plays: Int = 0, starred: Long? = null) = ctx.db.write {
            execute("INSERT INTO annotation(user_id,item_type,item_id,play_count,played,starred) VALUES(?,?,?,?,?,?)", user.id, type, id, plays, if (plays > 0) 5L else null, starred)
        }
        fun ids(user: User, shelf: String, now: Long, limit: Int = 20) = ctx.home.shelf(user.id, shelf, limit, now)!!.ids
    }

    internal fun world(block: suspend World.() -> Unit) = FixtureDiscoverUpstream().use { lb ->
        val root = Files.createTempDirectory("storefront")
        val ctx = ServerContext(
            Config(
                port = 0, bind = "127.0.0.1", musicFolder = root.resolve("music").also(Files::createDirectories), dataFolder = root.resolve("data").also(Files::createDirectories),
                ffmpeg = Fixtures.ffmpeg, ffprobe = Fixtures.ffprobe, scanOnStart = false, lrclibUrl = null,
                discover = DiscoverSettings(musicBrainzUrl = lb.baseUrl, musicBrainzMinGapMillis = 0, coverArtArchiveUrl = lb.baseUrl, listenBrainzUrl = lb.baseUrl, listenBrainzLabsUrl = lb.baseUrl),
            ),
            Db.temporary(),
        )
        ctx.discoverHttp.configureOrigin(lb.baseUrl, 0)
        try { kotlinx.coroutines.runBlocking { World(ctx, lb).block() } } finally { ctx.close(); ctx.db.close() }
    }

    @Test fun `a hidden folder's album is in no shelf for a restricted account`() = world {
        val alice = ctx.users.create("alice", "password", false)
        val bob = ctx.users.create("bob", "password", false)
        ctx.db.write { execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Private','/private')") }
        artist("Seed", mbid(1))
        album("Played", "Seed")
        for (n in 2..7) { artist("Hidden $n", mbid(n)); album("Hidden $n", "Hidden $n", listeners = 900L + n, date = "2026-12-0$n", folder = 2, hiRes = true, genre = "Christmas", titles = { "Christmas $it" }) }
        // Popular, high resolution and not seasonal, so the shelves that leave Christmas records out have something to hide too.
        for (n in 8..13) { artist("Secret $n", mbid(n)); album("Secret $n", "Secret $n", listeners = 500L + n, folder = 2, hiRes = true) }
        ready()
        lb.json("/similar-artists/json", (2..13).joinToString(",", "[", "]") { """{"artist_mbid":"${mbid(it)}","name":"n"}""" })
        val fetched = CountDownLatch(1); ctx.similarArtists.afterRefresh = { fetched.countDown() }
        for (user in listOf(alice, bob)) { annotate(user, "song", "Played/1", plays = 3); add(user, "song", "Hidden 2/1"); add(user, "song", "Played/1") }
        ctx.db.write { execute("INSERT OR REPLACE INTO api_user_access(user_id,source_ids) VALUES(?,'[\"1\"]')", bob.id) }
        ids(alice, "because1", december); assertTrue(fetched.await(10, TimeUnit.SECONDS))
        fun hidden(user: User, shelf: String) = ids(user, shelf, december).filter { it.startsWith("Hidden") || it.startsWith("Secret") }
        for (shelf in v2 - listOf("because2", "because3")) {
            assertTrue(hidden(alice, shelf).isNotEmpty(), "control: $shelf shows the folder to an account that has it")
            assertEquals(emptyList(), hidden(bob, shelf), shelf)
        }
    }

    @Test fun `another account's plays, stars and library change nothing`() = world {
        val alice = ctx.users.create("alice", "password", false)
        val bob = ctx.users.create("bob", "password", false)
        for (n in 1..6) { artist("A$n", mbid(n)); album("R$n", "A$n", listeners = 100L * n, date = "2026-12-0$n", hiRes = true) }
        ready()
        lb.json("/similar-artists/json", (1..6).joinToString(",", "[", "]") { """{"artist_mbid":"${mbid(it)}","name":"n"}""" })
        val before = v2.map { ids(bob, it, december) }
        annotate(alice, "song", "R1/1", plays = 50); annotate(alice, "album", "R6", starred = 1); add(alice, "song", "R5/1"); add(alice, "album", "R4")
        assertEquals(before, v2.map { ids(bob, it, december) })
        assertFalse("R6" in ids(alice, "essentials", december), "control: the same signals do change alice's own")
    }

    @Test fun `essentials are the most popular full albums the caller has not met, one per artist`() = world {
        val alice = ctx.users.create("alice", "password", false)
        val names = listOf("SongPlayed", "AlbumPlayed", "SongStarred", "AlbumStarred", "SongAdded", "AlbumAdded")
        names.forEachIndexed { i, name -> artist(name, mbid(i + 1)); album(name, name, listeners = 900) }
        artist("Fresh", mbid(20)); album("Best", "Fresh", listeners = 500); album("Second", "Fresh", listeners = 400)
        artist("Other", mbid(21)); album("Other", "Other", listeners = 300); album("Hit single", "Other", songs = 2, listeners = 999)
        artist("Nobody", mbid(22)); album("Unheard of", "Nobody")
        artist("Edition", mbid(23)); album("Blue", "Edition"); album("Blue (Deluxe Edition)", "Edition", listeners = 800)
        ready()
        annotate(alice, "song", "SongPlayed/3", plays = 1); annotate(alice, "album", "AlbumPlayed", plays = 1)
        annotate(alice, "song", "SongStarred/3", starred = 1); annotate(alice, "album", "AlbumStarred", starred = 1)
        add(alice, "song", "SongAdded/3"); add(alice, "album", "AlbumAdded"); add(alice, "song", "Blue/1")
        assertEquals(setOf("Best", "Other"), ids(alice, "essentials", december).toSet())
    }

    @Test fun `hear the rest holds part-owned albums only, latest first`() = world {
        val alice = ctx.users.create("alice", "password", false)
        artist("A", mbid(1))
        for (id in listOf("All songs", "Whole album", "Some old", "Some new", "None")) album(id, "A", songs = 3)
        for (n in 1..3) add(alice, "song", "All songs/$n")
        add(alice, "album", "Whole album"); add(alice, "song", "Whole album/1")
        add(alice, "song", "Some old/1", at = 10); add(alice, "song", "Some new/2", at = 20)
        assertEquals(listOf("Some new", "Some old"), ids(alice, "hearTheRest", december))
    }

    @Test fun `christmas shows from 15 November to 31 December`() = world {
        val alice = ctx.users.create("alice", "password", false)
        artist("A", mbid(1)); album("A Christmas Album", "A", genre = "Christmas Music", titles = { "Silent Night $it" }); album("Plain", "A")
        ready()
        for (day in listOf("2026-11-15", "2026-12-31")) assertEquals(listOf("A Christmas Album"), ids(alice, "christmas", at(day)), day)
        for (day in listOf("2026-11-14", "2027-01-01", "2026-07-01")) assertEquals(emptyList(), ids(alice, "christmas", at(day)), day)
    }

    @Test fun `a seasonal tag or word alone does not make a Christmas record`() {
        fun seasonal(title: String, artist: String, vararg songs: String, genre: String = "Pop") = SeasonalAlbums.isSeasonal(title, artist, listOf(genre), songs.toList())
        assertTrue(seasonal("The Holiday Sessions", "Someone", "Hallelujah", "Last Christmas", "Silent Night"))
        assertTrue(seasonal("Fruitcake", "Someone", "Santa Doesn't Know You", "White Xmas", "Cindy Lou"))
        assertTrue(seasonal("Noël", "Someone", "The First Noel", "Ave Maria"))
        assertFalse(seasonal("Lady in Satin", "Billie Holiday", "I'm a Fool to Want You", "For Heaven's Sake"))
        assertFalse(seasonal("Billie Holiday Sings", "Billie Holiday", "Solitude", "Blue Moon"))
        assertFalse(seasonal("Noel Gallagher's High Flying Birds", "Noel Gallagher", "Everybody's on the Run", "Dream On"))
        assertFalse(seasonal("McCartney II", "Paul McCartney", "Coming Up", "Temporary Secretary", genre = "Christmas Music"))
        assertFalse(seasonal("Holiday", "Madonna", "Lucky Star", "Borderline"))
        assertFalse(seasonal("Winter Light", "Someone", "Heartbeats", "Winter Light"))
    }

    @Test fun `a padded date is neither a new release nor sent as a release date`() = world {
        val alice = ctx.users.create("alice", "password", false)
        artist("A", mbid(1))
        for ((id, date) in listOf("Today" to "2026-12-19", "Edge" to "2026-08-21", "Too old" to "2026-08-20", "Tomorrow" to "2026-12-20", "Month only" to "2026-12")) album(id, "A", date = date)
        album("Year only", "A", date = "2027-01-01")
        assertEquals(listOf("Today", "Edge"), ids(alice, "newReleases", december))
        assertFalse("Year only" in ids(alice, "newReleases", at("2027-01-05")))
        val date = { id: String -> ctx.catalog.album(alice.id, id)!!.toJson()["releaseDate"]?.jsonObject?.mapValues { it.value.jsonPrimitive.int } }
        assertEquals(mapOf("year" to 2026, "month" to 12, "day" to 19), date("Today"))
        assertNull(date("Month only")); assertNull(date("Year only"))
    }

    @Test fun `popularity ranks on listeners and an album takes its median song`() = world {
        val alice = ctx.users.create("alice", "password", false)
        artist("Few fans", mbid(1)); artist("Many people", mbid(2))
        album("Loop", "Few fans", titles = { "Loop $it" }); album("Known", "Many people", titles = { "Known $it" })
        val store = SongPopularity(ctx.db)
        store.store("ar-Few fans", (1..8).map { PopularRecording(null, "Loop $it", 1_000_000, if (it == 1) 5_000 else 10) })
        store.store("ar-Many people", (1..8).map { PopularRecording(null, "Known $it", 900, 300) })
        assertEquals(listOf("Known", "Loop"), ctx.db.read { query("SELECT album_id FROM album_popularity ORDER BY listeners DESC") { it.string("album_id") } })
        assertEquals(listOf("Loop/1", "Known/1", "Known/2"), ids(alice, "topSongs", december, 3), "at most two songs per artist")
        store.store("ar-Many people", emptyList())
        assertEquals(listOf("Loop"), ids(alice, "essentials", december), "an answer that no longer names a song withdraws its figure")
    }

    @Test fun `top songs are what most people know, each once, without Christmas, and only when nearly every artist has ranks`() = world {
        val alice = ctx.users.create("alice", "password", false)
        for ((n, name) in listOf("Rock", "Pop", "Diva", "Star", "Obscure").withIndex()) artist(name, mbid(n + 1))
        fun songs(id: String, artist: String, vararg songs: Triple<String, Int, Long>, date: String = "2001-02-03") {
            album(id, artist, songs = songs.size, date = date) { songs[it - 1].first }
            ctx.db.write { songs.forEachIndexed { i, (_, rank, listeners) ->
                if (rank > 0) execute("INSERT INTO track_rank VALUES(?,?)", "$id/${i + 1}", rank)
                execute("INSERT INTO track_popularity VALUES(?,?)", "$id/${i + 1}", listeners)
            } }
        }
        songs("Loud", "Rock", Triple("Deep Cut", 500, 900), Triple("Anthem", 700, 800), *Array(14) { Triple("Filler $it", 0, 700L - it) })
        songs("Hits", "Pop", Triple("Everywhere", 990, 100), Triple("Dance", 980, 90), Triple("Third", 970, 80))
        songs("Winter", "Pop", Triple("Christmas Morning", 999, 50), Triple("Silent Night", 998, 40), Triple("Fireside", 997, 30))
        songs("Duet", "Diva", Triple("Smile", 995, 70)); songs("Duet Again", "Star", Triple("Smile", 995, 60), Triple("Dance", 600, 20))
        songs("Fresh", "Star", Triple("Out Today", 1000, 10), date = "2026-12-18")
        songs("Nobody's", "Obscure", Triple("Unlisted", 0, 850))
        fun ranked(vararg artists: String) = artists.forEach { ctx.artistPopularity.known.keep("ar-$it", if (it == "Obscure") emptyList() else listOf(KnownSong("x", 1))) }
        val listened = listOf("Loud/1", "Nobody's/1", "Loud/2", "Hits/1", "Hits/2")
        ranked("Rock", "Pop", "Diva", "Star")
        assertEquals(listened, ids(alice, "topSongs", december, 5))
        ranked("Obscure")
        assertEquals(listOf("Duet Again/1", "Nobody's/1", "Hits/1", "Hits/2", "Loud/2"), ids(alice, "topSongs", december, 5))
    }

    @Test fun `a record with no figures is not represented by its intro, a skit or a clip`() = world {
        val alice = ctx.users.create("alice", "password", false)
        artist("A", mbid(1)); artist("B", mbid(2)); artist("C", mbid(3))
        val opening = listOf("Thankful (intro)", "Clip", "Skit 2", "The Song", "Another")
        album("New", "A", songs = 5, date = "2026-12-18", seconds = { if (it == 2) TopSongs.SHORT_SECONDS.toInt() - 1 else 200 }) { opening[it - 1] }
        album("Only intros", "B", songs = 2, date = "2026-12-17") { "Intro $it" }
        album("Known intro", "C", songs = 2, date = "2026-12-16", listeners = 5) { if (it == 1) "Intro" else "Song" }
        assertEquals(listOf("Known intro/1", "New/4", "Only intros/1"), ids(alice, "newSongs", december))
    }

    @Test fun `new songs go by listeners, then date, with a song from an older record last`() = world {
        val alice = ctx.users.create("alice", "password", false)
        for (n in 1..5) artist("A$n", mbid(n))
        album("Quiet", "A1", date = "2026-12-18"); album("Known", "A2", listeners = 50, date = "2026-12-01"); album("Loved", "A3", listeners = 900, date = "2026-09-01")
        album("Silent", "A4", date = "2026-11-01")
        album("First", "A5", songs = 1, listeners = 5_000, date = "2020-01-01") { "Hit" }
        album("Remixes", "A5", songs = 1, listeners = 5_000, date = "2026-12-10") { "Hit (Remix)" }
        album("Again", "A5", songs = 2, listeners = 10, date = "2026-12-09") { if (it == 1) "Hit (Reissue)" else "New one" }
        val all = ids(alice, "newSongs", december)
        assertEquals(listOf("Loved/1", "Known/1", "Again/2", "Quiet/1", "Silent/1", "Remixes/1"), all)
        assertEquals(all.take(1), ids(alice, "newSongs", december, 1), "the best of every new record, not of the newest few")
    }

    @Test fun `a reissue is not new once MusicBrainz says when the album first came out`() = world {
        val alice = ctx.users.create("alice", "password", false)
        // A 1 January date is read as a padded year, so the editions skip it.
        val editions = generateSequence(LocalDate.now().minusDays(10)) { it.minusDays(1) }.filter { it.dayOfYear > 1 }.take(7).toList()
        val first = listOf("Reissue" to editions[0].minusYears(20).toString(), "Old year" to "${editions[1].year - 2}", "Record" to editions[2].toString(), "This or last year" to "${editions[3].year - 1}", "Undated" to "", "Lookup failed" to null, "No id" to null)
        val release = first.indices.associate { first[it].first to mbid(100 + it) }
        first.forEachIndexed { n, (id, date) ->
            artist(id, mbid(n + 1)); album(id, id, date = editions[n].toString())
            if (id == "No id") return@forEachIndexed
            ctx.db.write { execute("UPDATE album SET mbz_album_id=? WHERE id=?", release[id]!!.uppercase(), id) }
            if (date != null) lb.json("/ws/2/release/${release[id]}", """{"id":"${release[id]}","release-group":{"id":"${mbid(200 + n)}","first-release-date":"$date"}}""")
        }
        artist("Old", mbid(50)); album("Old", "Old", date = "2001-01-01"); ctx.db.write { execute("UPDATE album SET mbz_album_id=? WHERE id='Old'", mbid(150)) }
        val now = System.currentTimeMillis()
        assertEquals(first.map { it.first }, ids(alice, "newReleases", now), "nothing is known yet")
        assertEquals(0, lb.requests.size, "a request never asks")

        suspend fun round() { val done = CountDownLatch(1); ctx.firstReleases.afterRefresh = { done.countDown() }; ctx.firstReleases.refresh(); assertTrue(done.await(10, TimeUnit.SECONDS)) }
        round()
        val new = first.map { it.first } - setOf("Reissue", "Old year")
        assertEquals(new, ids(alice, "newReleases", now))
        assertEquals(new.map { "$it/1" }, ids(alice, "newSongs", now))
        assertEquals((release - "No id").values.map { "/ws/2/release/$it" }.toSet(), lb.requests.map { it.path }.filter { it.startsWith("/ws/2/release/") }.toSet(), "only editions in the window are asked about one by one")
        // The rest of the library is asked about in batches, for the decades of radio stations (§29.4.2).
        assertTrue(lb.requests.any { it.path == "/ws/2/release-group" && mbid(150) in it.query["query"].orEmpty() }, "the older album goes in a batch")
        lb.requests.clear()
        ctx.db.write { execute("DELETE FROM discover_cache") }
        round()
        assertEquals(setOf("Undated", "Lookup failed").map { "/ws/2/release/${release[it]}" }.toSet(), lb.requests.map { it.path }.filter { it.startsWith("/ws/2/release/") }.toSet(), "a known date is kept for good")
    }

    @Test fun `daily shelves keep one order for the day, another the next, and at most two songs an album`() = world {
        val alice = ctx.users.create("alice", "password", false)
        for (a in 1..6) { artist("A$a", mbid(a)); for (r in 1..5) album("R$a-$r", "A$a", songs = 10, genre = "Jazz") }
        // A1 is the most played; its songs are on five records.
        for (a in 1..6) for (r in 1..5) for (n in 1..10) annotate(alice, "song", "R$a-$r/$n", plays = if (a == 1) 30 else 1, starred = 5)
        val day = 86_400_000L
        val midnight = LocalDate.parse("2026-12-19").atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        for (shelf in listOf("dailyMix", "favourites", "artistStation", "genreStation", "random")) {
            val today = ids(alice, shelf, midnight, 50)
            assertEquals(today, ids(alice, shelf, midnight + day - 1_000, 50), "$shelf holds for the server's day")
            assertEquals(today.take(20), ids(alice, shelf, december, 20), "$shelf is the same whatever size is asked for")
            val next = ids(alice, shelf, december + day, 50)
            val kept = today.zipWithNext().toSet().intersect(next.zipWithNext().toSet()).size
            assertTrue(kept < today.size / 4, "$shelf: $kept neighbours stayed together, so the day only moved the start")
            if (shelf == "random") continue
            val albums = today.map { it.substringBefore('/') }
            assertTrue(albums.zipWithNext().none { (a, b) -> a == b }, "$shelf: $albums")
            if (shelf != "artistStation") assertTrue(albums.groupingBy { it }.eachCount().values.all { it <= 2 }, "$shelf: $albums")
        }
        // Thirty albums by six artists: each artist once before any comes again.
        assertEquals(6, ids(alice, "random", december, 6).map { it.substringBefore('-') }.toSet().size)
        assertEquals(30, ids(alice, "random", december, 50).toSet().size)
        // Five albums give ten songs two at a time; the rest fill the station.
        val station = ids(alice, "artistStation", december, 50)
        assertEquals(50, station.toSet().size)
        assertEquals(setOf(2), station.take(10).groupingBy { it.substringBefore('/') }.eachCount().values.toSet())
        val strong = (0L until 30).sumOf { d -> ids(alice, "dailyMix", december + d * day, 5).count { it.startsWith("R1-") } }
        assertTrue(strong in 40..140, "$strong of 150 openers are by the artist played most, whose songs are a sixth of the pool")
    }

    @Test fun `an artist with one album fills the station, and copies of a song come last`() = world {
        val alice = ctx.users.create("alice", "password", false)
        artist("Only", mbid(1))
        album("Record", "Only", songs = 9) { "Song $it" }
        album("Single", "Only", songs = 1) { "Song 1 (Single Version)" }
        annotate(alice, "song", "Record/1", plays = 3)
        val station = ids(alice, "artistStation", december, 50)
        assertEquals(10, station.toSet().size)
        assertTrue(station.last() in setOf("Record/1", "Single/1"), "$station")
    }

    @Test fun `a shelf keeps groups apart whenever their numbers allow`() {
        fun spread(items: String, size: Int, most: Int) = DailyTurn.spread(items.toList().withIndex().asSequence(), size, most, { it.value }).map { it.value }.joinToString("")
        assertEquals("ABAB", spread("AABB", 4, 2))
        assertEquals("BACA", spread("BCAA", 4, 2), "the pair is not left for the end")
        assertEquals("ABABA", spread("AAABB", 5, 2), "filled past the limit")
        assertEquals("AAA", spread("AAA", 5, 2))
        assertEquals("", spread("", 5, 2))
    }

    @Test fun `essentials and hi-res take a daily turn led by the most popular`() = world {
        val alice = ctx.users.create("alice", "password", false)
        for (n in 1..70) { artist("A$n", mbid(n)); album("R$n", "A$n", listeners = 1000L - n, hiRes = true) }
        ready()
        for (shelf in listOf("essentials", "hiRes")) {
            val days = (0L..6L).map { ids(alice, shelf, december + it * 86_400_000, 50) }
            val midnight = LocalDate.parse("2026-12-19").atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            for (time in listOf(midnight, midnight + 86_399_000)) assertEquals(days[0], ids(alice, shelf, time, 50), "fixed for the day")
            assertEquals(days[0].take(10), ids(alice, shelf, december, 10), "the same whatever size is asked for")
            assertEquals(7, days.map { it.take(5) }.distinct().size, "another five each day")
            val rank = { id: String -> id.drop(1).toInt() }
            for (day in days) { assertTrue(day.take(5).all { rank(it) <= 20 }); assertTrue(day.all { rank(it) <= 60 }); assertEquals(50, day.distinct().size) }
        }
        val before = ids(alice, "essentials", december, 50)
        annotate(alice, "album", before[10], plays = 1)
        assertEquals(before.take(10), ids(alice, "essentials", december, 10), "playing one album does not reshuffle the rest")
    }

    @Test fun `because you play names its artist, skips one with too few similar, and never waits`() = testApplication {
        world {
            val alice = ctx.users.create("alice", "password", false)
            for (n in 1..7) { artist("A$n", mbid(n)); album("R$n", "A$n", listeners = 100L * n) }
            ready()
            annotate(alice, "song", "R1/1", plays = 9); annotate(alice, "song", "R2/1", plays = 5)
            fun similar(seed: Int, others: IntRange) = lb.respond(
                "/similar-artists/json", mapOf("artist_mbids" to mbid(seed), "algorithm" to com.legitimateapps.dulcet.server.discover.ListenBrainzClient.SIMILAR_ALGORITHM),
                body = others.joinToString(",", "[", "]") { """{"artist_mbid":"${mbid(it)}","name":"n"}""" }.toByteArray(),
            )
            similar(1, 3..5); similar(2, 3..7)
            val hold = CountDownLatch(1); lb.release = hold
            val fetched = CountDownLatch(2); ctx.similarArtists.afterRefresh = { fetched.countDown() }
            application { dulcetModule(ctx) }
            suspend fun shelf(id: String) = client.rest("getDulcetHome", "alice", "password", "shelf" to id)
            val cold = shelf("because1")["dulcetHome"]!!.jsonObject
            assertEquals(0, cold["album"]!!.jsonArray.size); assertNull(cold["artist"]); assertEquals(2, fetched.count)
            hold.countDown(); assertTrue(fetched.await(10, TimeUnit.SECONDS))
            val warm = shelf("because1")["dulcetHome"]!!.jsonObject
            assertEquals("Because You Play A2", warm["title"]!!.jsonPrimitive.content)
            assertEquals(buildJsonArray { addJsonObject { put("id", "ar-A2"); put("name", "A2") } }, warm["artist"])
            assertEquals(listOf("R3", "R4", "R5", "R6", "R7"), warm["album"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
            assertEquals(0, shelf("because2")["dulcetHome"]!!.jsonObject["album"]!!.jsonArray.size)
            assertTrue(lb.requests.all { it.query.keys == setOf("artist_mbids", "algorithm") && "authorization" !in it.headers })
            assertEquals("70", shelf("because4")["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
            val versions = client.rest("getOpenSubsonicExtensions", "alice", "password")["openSubsonicExtensions"]!!.jsonArray.single { it.jsonObject["name"]!!.jsonPrimitive.content == "dulcetHome" }
            assertEquals("[1,2]", versions.jsonObject["versions"].toString())
        }
    }
}
