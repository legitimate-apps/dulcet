package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.SongOrders
import com.legitimateapps.dulcet.server.api.SongOrders.Sort
import com.legitimateapps.dulcet.server.media.RequestFiles
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SongOrdersTest {
    private class Song(
        val id: String, val title: String, val artist: String, val album: String, val seconds: Double,
        val genre: String? = null, val disc: Int? = 1, val track: Int? = 1, val folder: Int = 1,
    )

    private val songs = listOf(
        Song("s1", "Zebra", "The Beatles", "Yellow", 100.9, "Rock", track = 2),
        Song("s2", "África", "Beach House", "The Bloom", 100.2, "dream pop"),
        Song("s3", "100 Years", "Édith Piaf", "Yellow", 50.0, null, track = 1),
        Song("s4", "Alpha", "The Beatles", "Yellow", 300.0, "Rock", disc = null, track = null),
        Song("s5", "eagle", "Zed", "10", 200.0, "Électro", folder = 2),
    )

    private fun context(root: Path) = Fixtures.context(root).also { ctx ->
        ctx.db.write {
            execute("INSERT OR IGNORE INTO music_folder(id,name,path) VALUES(2,'Second','second')")
            songs.map { it.artist }.distinct().forEach {
                execute("INSERT INTO artist(id,name,sort_name,name_order,album_count,song_count,search) VALUES(?,?,?,?,1,1,?)", "ar-$it", it, sortName(it), catalogSortKey(sortName(it)), it)
            }
            songs.map { it.album to it.artist }.distinctBy { it.first }.forEach { (album, artist) ->
                execute(
                    "INSERT INTO album(id,name,sort_name,name_order,album_artist,artist_order,artist_id,compilation,song_count,duration,size,created,search) VALUES(?,?,?,?,?,?,?,0,1,1.0,1,1,?)",
                    "al-$album", album, sortName(album), catalogSortKey(sortName(album)), artist, catalogSortKey(artist), "ar-$artist", album,
                )
            }
            songs.forEach { add(it) }
            scanned("one")
        }
    }

    private fun com.legitimateapps.dulcet.server.db.Db.Session.add(song: Song) = execute(
        """INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,title_order,album,album_id,artist,artist_id,album_artist,album_artist_id,
                             track_no,disc_no,genre,duration,bitrate,suffix,content_type,created,updated,search)
           VALUES(?,?,?,'',1,1,?,?,?,?,?,?,?,?,?,?,?,?,900,'flac','audio/flac',1,1,?)""",
        song.id, "${song.id}.flac", song.folder, song.title, catalogSortKey(song.title), song.album, "al-${song.album}", song.artist, "ar-${song.artist}",
        song.artist, "ar-${song.artist}", song.track, song.disc, song.genre, song.seconds, song.title,
    )

    private fun com.legitimateapps.dulcet.server.db.Db.Session.scanned(id: String) =
        execute("INSERT INTO meta(key,value) VALUES('discover_scan_stamp',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", id)

    private fun ServerContext.played(user: String, song: String, times: Int, at: Long) = db.write {
        execute(
            """INSERT INTO annotation(user_id,item_type,item_id,play_count,played) VALUES(?,'song',?,?,?)
               ON CONFLICT(user_id,item_type,item_id) DO UPDATE SET play_count=excluded.play_count,played=excluded.played""", user, song, times, at,
        )
    }

    private fun ServerContext.order(user: String, sort: Sort) = songOrders.page(user, sort, 0, 500).ids

    @Test fun everyOrderListsEverySongOnceAsTheAppSortsThem() {
        val ctx = context(createTempDirectory("dulcet-song-orders"))
        try {
            val user = ctx.users.create("reader", "reader-password", false).id
            val other = ctx.users.create("other", "other-password", false).id
            ctx.played(user, "s3", 5, 1_000)
            ctx.played(user, "s1", 2, 3_000)
            ctx.played(other, "s5", 9, 9_000)
            ctx.db.write {
                execute("UPDATE track SET created = CASE album WHEN 'Yellow' THEN 2 WHEN '10' THEN 0 ELSE 1 END")
                execute("UPDATE album SET year = CASE name WHEN 'Yellow' THEN 1990 WHEN '10' THEN 2020 END")
            }
            val expected = mapOf(
                Sort.Title to "s2 s4 s5 s1 s3", Sort.TitleDescending to "s3 s1 s5 s4 s2",
                // 100.9 and 100.2 seconds both read 1:40, so their titles decide.
                Sort.Time to "s3 s2 s1 s5 s4", Sort.TimeDescending to "s4 s5 s2 s1 s3",
                Sort.Artist to "s2 s4 s1 s3 s5", Sort.ArtistDescending to "s5 s3 s4 s1 s2",
                // An album keeps its own order both ways.
                Sort.Album to "s2 s4 s3 s1 s5", Sort.AlbumDescending to "s5 s4 s3 s1 s2",
                Sort.Genre to "s2 s5 s4 s1 s3", Sort.GenreDescending to "s4 s1 s5 s2 s3",
                Sort.RecentlyAdded to "s4 s3 s1 s2 s5", Sort.RecentlyAddedAscending to "s2 s4 s3 s1 s5",
                Sort.ReleaseDate to "s5 s4 s3 s1 s2", Sort.ReleaseDateAscending to "s4 s3 s1 s5 s2",
                Sort.MostPlayed to "s3 s1 s2 s4 s5", Sort.LeastPlayed to "s2 s4 s5 s1 s3",
                Sort.RecentlyPlayed to "s1 s3 s2 s4 s5", Sort.LeastRecentlyPlayed to "s2 s4 s5 s3 s1",
            )
            assertEquals(Sort.entries.toSet(), expected.keys)
            for ((sort, ids) in expected) assertEquals(ids, ctx.order(user, sort).joinToString(" "), sort.wireName)
            assertEquals("s5 s2 s4 s1 s3", ctx.order(other, Sort.MostPlayed).joinToString(" "), "each person's own plays")
        } finally { ctx.close() }
    }

    @Test fun pagesAreCutFromOneOrderUntilAScanChangesTheCatalogue() {
        val ctx = context(createTempDirectory("dulcet-song-orders"))
        try {
            val user = ctx.users.create("reader", "reader-password", false).id
            val whole = ctx.order(user, Sort.Artist)
            assertEquals(whole, (0 until 6).flatMap { ctx.songOrders.page(user, Sort.Artist, it, 1).ids })
            assertEquals(1, ctx.songOrders.made)
            assertEquals(emptyList(), ctx.songOrders.page(user, Sort.Artist, 99, 10).ids)
            assertEquals(emptyList(), ctx.songOrders.page(user, Sort.Artist, -5, 0).ids)

            ctx.db.write { add(Song("s6", "Between", "Beach House", "The Bloom", 10.0)); scanned("two") }
            val second = ctx.songOrders.page(user, Sort.Artist, 1, 2)
            assertEquals(listOf("s6", "s4"), second.ids, "the second page is of the catalogue as it is now")
            assertEquals(6, second.total)
            assertEquals(2, ctx.songOrders.made)
        } finally { ctx.close() }
    }

    @Test fun aFolderTakenAwayIsGoneFromTheVeryNextPage() {
        val ctx = context(createTempDirectory("dulcet-song-orders"))
        try {
            val user = ctx.users.create("reader", "reader-password", false).id
            assertTrue("s5" in ctx.order(user, Sort.Time), "control")
            ctx.db.write { execute("INSERT INTO api_user_access(user_id,source_ids,permissions) VALUES(?,'[\"1\"]','{}')", user) }
            assertEquals("s3 s2 s1 s4", ctx.order(user, Sort.Time).joinToString(" "))
            assertEquals(4, ctx.songOrders.page(user, Sort.Time, 1, 1).total)
            for (sort in Sort.entries) assertTrue("s5" !in ctx.order(user, sort), sort.wireName)
            ctx.db.write { execute("UPDATE api_user_access SET source_ids='[\"2\"]' WHERE user_id=?", user) }
            assertEquals(listOf("s5"), ctx.order(user, Sort.Time))
        } finally { ctx.close() }
    }

    @Test fun aNewPlayIsOnTheFirstPageAndTheLaterPagesStayWithIt() {
        val ctx = context(createTempDirectory("dulcet-song-orders"))
        try {
            val user = ctx.users.create("reader", "reader-password", false).id
            var now = 1_000_000L
            val orders = SongOrders(ctx.db, ctx.access) { now }
            ctx.played(user, "s1", 1, 1_000)
            assertEquals(listOf("s1", "s2"), orders.page(user, Sort.RecentlyPlayed, 0, 2).ids)
            ctx.played(user, "s4", 1, 2_000)
            now += 5_000
            assertEquals(listOf("s4", "s5", "s3"), orders.page(user, Sort.RecentlyPlayed, 2, 9).ids, "still the order page one was cut from")
            assertEquals(listOf("s4", "s1"), orders.page(user, Sort.RecentlyPlayed, 0, 2).ids)
            ctx.played(user, "s3", 1, 3_000)
            now += 10 * 60_000
            assertEquals(listOf("s4"), orders.page(user, Sort.RecentlyPlayed, 1, 1).ids, "ten minutes later it is made again")
        } finally { ctx.close() }
    }

    @Test fun requestsGiveTheirReadersBackWhileAnOrderIsWorkedOut() {
        val ctx = context(createTempDirectory("dulcet-song-orders"))
        val threads = Executors.newCachedThreadPool()
        val finish = CountDownLatch(1)
        try {
            val user = ctx.users.create("reader", "reader-password", false).id
            val started = CountDownLatch(1)
            val maker = AtomicReference<Thread>()
            // The second look at the clock is at the end of making it.
            val looks = AtomicInteger()
            val orders = SongOrders(ctx.db, ctx.access) {
                if (Thread.currentThread() === maker.get() && looks.incrementAndGet() == 2) { started.countDown(); finish.await() }
                0L
            }
            fun ask(begin: () -> Unit) = threads.submit<List<String>> {
                runBlocking {
                    RequestFiles.answer { ctx.db.read { RequestFiles.attempt { begin(); orders.page(user, Sort.Genre, 0, 9).ids } } }
                }
            }
            val first = ask { maker.set(Thread.currentThread()) }
            assertTrue(started.await(20, TimeUnit.SECONDS))
            // More than there are readers: each gets one only if those before it do not sit on theirs.
            val arrived = CountDownLatch(20)
            val others = List(20) { ask { arrived.countDown() } }
            assertTrue(arrived.await(20, TimeUnit.SECONDS), "requests wait for an order with a reader in hand")
            finish.countDown()
            val whole = first.get(20, TimeUnit.SECONDS)
            assertEquals(5, whole.size)
            others.forEach { assertEquals(whole, it.get(20, TimeUnit.SECONDS)) }
            assertEquals(1, orders.made)
        } finally { finish.countDown(); threads.shutdownNow(); ctx.close() }
    }

    @Test fun genresAreCountedOnceForAScanAndForWhatAnAccountMaySee() {
        val ctx = context(createTempDirectory("dulcet-genre-counts"))
        try {
            val user = ctx.users.create("reader", "reader-password", false).id
            val other = ctx.users.create("other", "other-password", false).id
            fun genres(id: String) = ctx.catalogCounts.genres(id).joinToString(" ") { "${it.name}:${it.songs}/${it.albums}" }
            ctx.db.write {
                listOf("s1" to "Rock", "s4" to "Rock", "s2" to "Pop", "s5" to "Pop").forEach { (song, genre) ->
                    execute("INSERT INTO track_genre(track_id,genre) VALUES(?,?)", song, genre)
                }
            }
            assertEquals("Pop:2/2 Rock:2/1", genres(user))
            assertEquals("Pop:2/2 Rock:2/1", genres(other))
            assertEquals(1, ctx.catalogCounts.genreCountsMade, "both see the same songs")

            ctx.db.write { execute("INSERT INTO api_user_access(user_id,source_ids,permissions) VALUES(?,'[\"1\"]','{}')", other) }
            assertEquals("Pop:1/1 Rock:2/1", genres(other), "a folder taken away is out of the very next count")
            assertEquals("Pop:2/2 Rock:2/1", genres(user))

            ctx.db.write { execute("INSERT INTO track_genre(track_id,genre) VALUES('s3','Chanson')"); scanned("two") }
            assertEquals("Chanson:1/1 Pop:2/2 Rock:2/1", genres(user))
            assertEquals(3, ctx.catalogCounts.genreCountsMade)
        } finally { ctx.close() }
    }

    @Test fun theLibraryAnswerSaysHowMuchIsOnTheServer() = testApplication {
        val ctx = context(createTempDirectory("dulcet-server-counts"))
        try {
            val user = ctx.users.create("reader", "reader-password", false).id
            application { dulcetModule(ctx) }
            // What an account may see of an artist is asked of the songs and albums they are credited on.
            ctx.db.write {
                songs.forEach { execute("INSERT INTO track_artist(track_id,role,artist_id,name,position) VALUES(?,'artist',?,?,0)", it.id, "ar-${it.artist}", it.artist) }
                songs.map { it.album to it.artist }.distinct().forEach { (album, artist) ->
                    execute("INSERT INTO album_artist(album_id,artist_id,name,position) VALUES(?,?,?,0)", "al-$album", "ar-$artist", artist)
                }
            }
            suspend fun counts() = client.rest("getDulcetLibrary", "reader", "reader-password", "size" to "1").getValue("dulcetLibrary").jsonObject
                .getValue("server").jsonObject.let { all -> listOf("artist", "album", "song", "genre", "playlist").map { all.getValue("${it}Count").jsonPrimitive.int } }
            ctx.db.write { listOf("s1" to "Rock", "s4" to "Rock", "s5" to "Pop").forEach { (song, genre) -> execute("INSERT INTO track_genre(track_id,genre) VALUES(?,?)", song, genre) } }
            assertEquals(listOf(4, 3, 5, 2, 0), counts())
            suspend fun list(method: String, container: String, vararg params: Pair<String, String>) = client.rest(method, "reader", "reader-password", *params).getValue(container).jsonObject
            assertEquals(4, list("getArtists", "artists").getValue("index").jsonArray.sumOf { it.jsonObject.getValue("artist").jsonArray.size }, "as many as the list has")
            assertEquals(3, list("getAlbumList2", "albumList2", "type" to "alphabeticalByName", "size" to "50").getValue("album").jsonArray.size)
            assertEquals(2, list("getGenres", "genres").getValue("genre").jsonArray.size)

            ctx.db.write {
                listOf("p1" to 1, "p2" to 0).forEach { (id, public) -> execute("INSERT INTO playlist(id,owner_id,name,public,created,changed) VALUES(?,?,?,?,1,1)", id, user, id, public) }
            }
            assertEquals(listOf(4, 3, 5, 2, 1), counts(), "a shared playlist counts at once, a private one never")
            assertEquals(1, ctx.catalogCounts.totalCountsMade)

            ctx.db.write { execute("INSERT INTO api_user_access(user_id,source_ids,permissions) VALUES(?,'[\"1\"]','{}')", user) }
            assertEquals(listOf(3, 2, 4, 1, 1), counts(), "only what this person may see")
        } finally { ctx.close() }
    }

    @Test fun search3AnswersTheOrderAndRefusesWhatItDoesNotKnow() = testApplication {
        val ctx = context(createTempDirectory("dulcet-song-orders"))
        try {
            ctx.users.create("reader", "reader-password", false)
            application { dulcetModule(ctx) }
            suspend fun search(vararg params: Pair<String, String>) = client.rest("search3", "reader", "reader-password", *params)
            fun JsonObject.ids() = getValue("searchResult3").jsonObject["song"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("id").jsonPrimitive.content }
            val all = arrayOf("query" to "", "artistCount" to "0", "albumCount" to "0")
            assertEquals(listOf("s3", "s2"), search(*all, "songCount" to "2", "dulcetSort" to "time").ids())
            assertEquals(listOf("s1"), search(*all, "songCount" to "1", "songOffset" to "2", "dulcetSort" to "time").ids())
            assertEquals(search(*all, "songCount" to "9").ids(), search(*all, "songCount" to "9", "dulcetSort" to "title").ids(), "the order without the parameter")
            for (refused in listOf(
                search(*all, "dulcetSort" to "loudness"), search(*all, "dulcetSort" to ""),
                search("query" to "alpha", "artistCount" to "0", "albumCount" to "0", "dulcetSort" to "time"),
                search("query" to "", "dulcetSort" to "time"),
            )) assertEquals("failed", refused.getValue("status").jsonPrimitive.content)
            val extensions = client.rest("getOpenSubsonicExtensions", "reader", "reader-password").getValue("openSubsonicExtensions").jsonArray
            fun versions(name: String) = extensions.map { it.jsonObject }.single { it["name"] == JsonPrimitive(name) }
                .getValue("versions").jsonArray.map { it.jsonPrimitive.int }
            assertContentEquals(listOf(1, 2), versions("dulcetSongSort"))
            assertContentEquals(listOf(1), versions("dulcetAlbumSort"))
        } finally { ctx.close() }
    }
}
