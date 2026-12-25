package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.discover.DiscoverSettings
import com.legitimateapps.dulcet.server.integrations.IntegrationSettings
import com.legitimateapps.dulcet.server.integrations.ServiceEndpoint
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.sqlite.ProgressHandler
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CatalogBrowseScaleTest {
    @Test fun catalogBrowseEndpointsStayIndexedAtFiveThousandSongs() = testApplication {
        val root = createTempDirectory("dulcet-catalog-scale")
        val ctx = Fixtures.context(root)
        try {
            ctx.users.create("reader", "reader-password", false)
            seedCatalog(ctx, artists = 100, albums = 500, tracks = 5_000, genres = 25)
            application { dulcetModule(ctx) }
            val auth = "p=reader-password&v=1.16.1&c=test&f=json"

            fun measure(name: String, path: String, expectedTotalHeader: String? = null, who: String = "reader"): Long {
                val instructions = AtomicLong()
                val statements = AtomicInteger()
                val writes = AtomicInteger()
                ctx.db.workObserver = object : com.legitimateapps.dulcet.server.db.Db.WorkObserver {
                    override fun statement(sql: String) { statements.incrementAndGet() }
                    override fun transaction(write: Boolean) { if (write) writes.incrementAndGet() }
                }
                ctx.db.read {
                    ProgressHandler.setHandler(connection, 10, object : ProgressHandler() {
                        override fun progress(): Int { instructions.addAndGet(10L); return 0 }
                    })
                }
                val started = System.nanoTime()
                val status: Int
                val totalHeader: String?
                val bodyLen: Int
                try {
                    val response = runBlocking { client.get("$path&u=$who&$auth") }
                    status = response.status.value
                    totalHeader = response.headers["X-Total-Count"]
                    bodyLen = runBlocking { response.body<String>() }.length
                } finally {
                    ctx.db.read { ProgressHandler.clearHandler(connection) }
                    ctx.db.workObserver = null
                }
                val ms = (System.nanoTime() - started) / 1_000_000.0
                println("CATALOG_BENCH $name status=$status ms=${"%.2f".format(ms)} vm=${instructions.get()} stmts=${statements.get()} writes=${writes.get()} bytes=$bodyLen")
                assertEquals(200, status)
                if (expectedTotalHeader != null) assertEquals(expectedTotalHeader, totalHeader, "$name X-Total-Count")
                return instructions.get()
            }

            measure("warmup_ping", "/rest/ping?")
            val searchSongsVm = measure("search3_songs_p0", "/rest/search3?query=&artistCount=0&albumCount=0&songCount=100&songOffset=0", expectedTotalHeader = "5000")
            val searchSongsP5Vm = measure("search3_songs_p5", "/rest/search3?query=&artistCount=0&albumCount=0&songCount=100&songOffset=500", expectedTotalHeader = "5000")
            val genresVm = measure("getGenres", "/rest/getGenres?")
            val genreSongsVm = measure("getSongsByGenre", "/rest/getSongsByGenre?genre=Genre+00&count=100&offset=0")
            val artistsVm = measure("getArtists", "/rest/getArtists?")
            val albumsVm = measure("getAlbumList2_alpha", "/rest/getAlbumList2?type=alphabeticalByName&size=100&offset=0", expectedTotalHeader = "500")
            val scanStatusVm = measure("getScanStatus", "/rest/getScanStatus?")
            // Somebody who may only see some folders, with a long playlist: nothing may start at all the songs of those.
            val guest = ctx.users.create("guest", "reader-password", false)
            ctx.db.write {
                execute("INSERT OR REPLACE INTO api_user_access(user_id,source_ids) VALUES(?,'[\"1\"]')", guest.id)
                execute("INSERT INTO playlist(id,owner_id,name,public,created,changed) VALUES('long',?,'Long',1,0,0)", guest.id)
                execute("INSERT INTO playlist_track(playlist_id,position,track_id) SELECT 'long',rowid,id FROM track WHERE rowid<=1000")
                execute("UPDATE album SET folder_art='cover.jpg'")
            }
            val playlistsVm = measure("getPlaylists", "/rest/getPlaylists?", who = "guest")
            val guestArtistsVm = measure("getArtists_guest", "/rest/getArtists?", who = "guest")

            // Bounds are well above indexed execution and far below full-table-scan regressions
            // (baseline before indexes: search3=256k, genres=132k, artists=244k, albums=137k, scanStatus=57k).
            assertTrue(searchSongsVm < 60_000, "search3_songs_p0 used $searchSongsVm VM instructions (expected indexed page read)")
            assertTrue(searchSongsP5Vm < 80_000, "search3_songs_p5 used $searchSongsP5Vm VM instructions")
            assertTrue(genresVm < 100_000, "getGenres used $genresVm VM instructions")
            assertTrue(genreSongsVm < 40_000, "getSongsByGenre used $genreSongsVm VM instructions")
            assertTrue(artistsVm < 25_000, "getArtists used $artistsVm VM instructions")
            assertTrue(albumsVm < 70_000, "getAlbumList2_alpha used $albumsVm VM instructions")
            assertTrue(scanStatusVm < 40_000, "getScanStatus used $scanStatusVm VM instructions")
            assertTrue(playlistsVm < 100_000, "getPlaylists used $playlistsVm VM instructions")
            assertTrue(guestArtistsVm < 1_000_000, "getArtists used $guestArtistsVm VM instructions for an account limited to some folders")
        } finally {
            ctx.close()
            ctx.db.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun cachedArtistArtworkAndCachedMissesAvoidRepeatedWritesAndUpstreamCalls() = testApplication {
        val hitMbid = "a74b1b7f-71a5-4011-9441-d0b5e4122711"
        val missMbid = "b74b1b7f-71a5-4011-9441-d0b5e4122712"
        val png = artworkFixture("png")
        FixtureDiscoverUpstream().use { lidarr ->
            lidarr.respond("/api/v1/artist", query = mapOf("mbId" to hitMbid), body = """[{"id":7,"artistName":"Artist","foreignArtistId":"$hitMbid","images":[{"coverType":"poster","url":"/MediaCover/7/poster.jpg?lastWrite=1","extension":".jpg"}]}]""".toByteArray())
            lidarr.respond("/api/v1/artist", query = mapOf("mbId" to missMbid), body = "[]".toByteArray())
            lidarr.respond("/api/v1/mediacover/artist/7/poster.jpg", body = png)
            val root = createTempDirectory("dulcet-artist-art-scale")
            val config = Config(
                testMode = true, port = 0, bind = "127.0.0.1",
                musicFolder = root.resolve("music").also(Files::createDirectories),
                dataFolder = root.resolve("data"),
                ffmpeg = Fixtures.ffmpeg, ffprobe = Fixtures.ffprobe,
                scanOnStart = false, lrclibUrl = null,
                discover = DiscoverSettings(enabled = false),
                integrations = IntegrationSettings(lidarr = ServiceEndpoint(lidarr.baseUrl, "canary-key")),
            )
            Fixtures.track(config.musicFolder.resolve("Hit/Album/01.flac"), tags = mapOf("title" to "One", "album" to "Album", "artist" to "Hit Artist", "album_artist" to "Hit Artist", "MUSICBRAINZ_ARTISTID" to hitMbid))
            Fixtures.track(config.musicFolder.resolve("Miss/Album/01.flac"), tags = mapOf("title" to "Two", "album" to "Album Two", "artist" to "Miss Artist", "album_artist" to "Miss Artist", "MUSICBRAINZ_ARTISTID" to missMbid))
            val ctx = ServerContext(config, com.legitimateapps.dulcet.server.db.Db.temporary())
            try {
                ctx.scanner.scan()
                ctx.users.create("reader", "reader-password", false)
                val hitId = ctx.db.read { string("SELECT id FROM artist WHERE name='Hit Artist'") }!!
                val missId = ctx.db.read { string("SELECT id FROM artist WHERE name='Miss Artist'") }!!
                application { dulcetModule(ctx) }
                val auth = "u=reader&p=reader-password&v=1.16.1&c=test&f=json"

                // Warm hit and miss
                assertEquals(200, runBlocking { client.get("/rest/getCoverArt?id=ar-$hitId&size=256&$auth") }.status.value)
                assertEquals(200, runBlocking { client.get("/rest/getCoverArt?id=ar-$missId&size=256&$auth") }.status.value)
                val reqsAfterWarm = lidarr.requests.size

                val writes = AtomicInteger()
                ctx.db.workObserver = object : com.legitimateapps.dulcet.server.db.Db.WorkObserver {
                    override fun statement(sql: String) {}
                    override fun transaction(write: Boolean) { if (write) writes.incrementAndGet() }
                }
                assertEquals(200, runBlocking { client.get("/rest/getCoverArt?id=ar-$hitId&size=256&$auth") }.status.value)
                assertEquals(200, runBlocking { client.get("/rest/getCoverArt?id=ar-$missId&size=256&$auth") }.status.value)
                ctx.db.workObserver = null

                assertEquals(0, lidarr.requests.size - reqsAfterWarm, "cached artist photo and cached miss must not re-query Connections")
                assertEquals(0, writes.get(), "cached artist artwork hits and misses must not take DB write locks")
            } finally {
                ctx.close()
                ctx.db.close()
                root.toFile().deleteRecursively()
            }
        }
    }

    private fun seedCatalog(ctx: ServerContext, artists: Int, albums: Int, tracks: Int, genres: Int) {
        val lyrics = "Line of lyrics for realistic row size\n".repeat(40)
        val genreNames = List(genres) { "Genre %02d".format(it) }
        ctx.db.write {
            for (i in 0 until artists) {
                val letter = ('A' + (i % 26))
                val name = "$letter Artist %04d".format(i)
                execute(
                    "INSERT INTO artist(id,name,sort_name,name_order,mbz_artist_id,album_count,song_count,search) VALUES(?,?,?,?,?,?,?,?)",
                    "ar-$i", name, name.lowercase(), catalogSortKey(name), null, albums / artists, tracks / artists, name.lowercase(),
                )
            }
            for (i in 0 until albums) {
                val ar = i % artists
                val letter = ('A' + (i % 26))
                val name = "$letter Album %04d".format(i)
                val arName = "${'A' + (ar % 26)} Artist %04d".format(ar)
                val g = genreNames[i % genres]
                execute(
                    "INSERT INTO album(id,name,sort_name,name_order,album_artist,artist_order,artist_id,year,genre,compilation,song_count,duration,size,created,search) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    "al-$i", name, name.lowercase(), catalogSortKey(name), arName, catalogSortKey(arName), "ar-$ar", 2000 + (i % 25), g, 0, tracks / albums, 2400.0, 50_000_000L, 1_700_000_000_000L + i, "$name $arName".lowercase(),
                )
                execute("INSERT INTO album_artist(album_id,artist_id,name,position) VALUES(?,?,?,0)", "al-$i", "ar-$ar", arName)
            }
            val trackRows = ArrayList<List<Any?>>(tracks)
            val trackArtistRows = ArrayList<List<Any?>>(tracks * 2)
            val trackGenreRows = ArrayList<List<Any?>>(tracks)
            for (i in 0 until tracks) {
                val al = i % albums
                val ar = al % artists
                val letter = ('A' + ((i * 7) % 26))
                val title = "$letter Song %05d".format(i)
                val alName = "${'A' + (al % 26)} Album %04d".format(al)
                val arName = "${'A' + (ar % 26)} Artist %04d".format(ar)
                val g = genreNames[al % genres]
                trackRows.add(listOf(
                    "tr-$i", "$arName/$alName/$i.flac", 1, "$arName/$alName", 1_700_000_000_000L, 30_000_000L,
                    title, title.lowercase(), catalogSortKey(title), alName, "al-$al", arName, "ar-$ar", arName, "ar-$ar",
                    (i % 10) + 1, 1, 2000 + (al % 25), g, 240.0, 900, "flac", "audio/flac",
                    if (i % 3 == 0) lyrics else null, 1_700_000_000_000L + i, 1_700_000_000_000L + i, "$title $alName $arName".lowercase(),
                ))
                trackArtistRows.add(listOf("tr-$i", "artist", "ar-$ar", arName, 0))
                trackArtistRows.add(listOf("tr-$i", "albumartist", "ar-$ar", arName, 0))
                trackGenreRows.add(listOf("tr-$i", g))
            }
            batch(
                "INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,sort_title,title_order,album,album_id,artist,artist_id,album_artist,album_artist_id,track_no,disc_no,year,genre,duration,bitrate,suffix,content_type,embedded_lyrics,created,updated,search) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                trackRows,
            )
            batch("INSERT INTO track_artist(track_id,role,artist_id,name,position) VALUES(?,?,?,?,?)", trackArtistRows)
            batch("INSERT INTO track_genre(track_id,genre) VALUES(?,?)", trackGenreRows)
            execute("INSERT OR REPLACE INTO meta(key,value) VALUES('last_scan','2026-11-29T00:00:00Z')")
        }
    }
}
