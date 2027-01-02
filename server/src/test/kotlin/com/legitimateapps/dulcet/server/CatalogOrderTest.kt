package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.db.Schema
import com.legitimateapps.dulcet.server.v1.CursorCodec
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CatalogOrderTest {
    private val mixedTitles = listOf(
        "!!!!!!!",
        "#1",
        "(Ghost) Riders…",
        "100 gecs",
        "24K Magic",
        "Alpha",
        "África",
        "Eagles",
        "Édith",
        "Ezra",
        "Zebra",
        "БГ",
        "東京事変",
    )

    private val expectedSongOrder = listOf(
        "África",
        "Alpha",
        "Eagles",
        "Édith",
        "Ezra",
        "(Ghost) Riders…",
        "Zebra",
        "БГ",
        "東京事変",
        "!!!!!!!",
        "#1",
        "100 gecs",
        "24K Magic",
    )

    @Test fun mixedListsPutAllLettersFirstAndKeepSymbolOrderForSongsAlbumsArtistsAndDulcetApi() = testApplication {
        val root = createTempDirectory("dulcet-catalog-order")
        val ctx = Fixtures.context(root)
        try {
            val user = ctx.users.create("reader", "reader-password", false)
            val token = ctx.apiAuth.bootstrapPersonal(user, setOf("catalog:read"))
            val albumSpecs = listOf(
                Triple("!!!!!!!", "!!!!!!!", "a1"),
                Triple("#1", "#1", "a2"),
                Triple("(Ghost) Riders…", "100 gecs", "a3"),
                Triple("The 1975", "The 1975", "a4"),
                Triple("Alpha Album", "Alpha Artist", "a5"),
                Triple("África Album", "Édith Piaf", "a6"),
                Triple("The Midnight", "Zebra Band", "a7"),
                Triple("Zebra Album", "БГ", "a8"),
                Triple("БГ Album", "東京事変", "a9"),
                Triple("東京事変 Album", "Eagles", "a10"),
            )
            // Seed songs with all mixedTitles on Alpha Album, plus one song per album above.
            mixedTitles.forEachIndexed { idx, title ->
                Fixtures.track(
                    ctx.config.musicFolder.resolve("Songs/${idx.toString().padStart(2, '0')}.flac"),
                    tags = mapOf(
                        "title" to title,
                        "album" to "Alpha Album",
                        "artist" to "Alpha Artist",
                        "album_artist" to "Alpha Artist",
                        "track" to "${idx + 1}",
                        "date" to "2020",
                    ),
                )
            }
            albumSpecs.filter { it.first != "Alpha Album" }.forEachIndexed { idx, (album, artist, key) ->
                Fixtures.track(
                    ctx.config.musicFolder.resolve("Albums/$key.flac"),
                    tags = mapOf(
                        "title" to "ZZ Track $key",
                        "album" to album,
                        "artist" to artist,
                        "album_artist" to artist,
                        "track" to "1",
                        "date" to "${2000 + idx}",
                    ),
                )
            }
            ctx.scanner.scan()
            application { dulcetModule(ctx) }
            val auth = "u=reader&p=reader-password&v=1.16.1&c=test&f=json"

            // 1. OpenSubsonic search3 empty query (Songs): letters first (accents folded, any script), then symbols/digits in order.
            fun fetchSongs(count: Int, offset: Int): List<String> {
                val text = runBlocking {
                    client.get("/rest/search3?query=&artistCount=0&albumCount=0&songCount=$count&songOffset=$offset&$auth").body<String>()
                }
                val rootObj = Json.parseToJsonElement(text).jsonObject["subsonic-response"]!!.jsonObject
                return rootObj["searchResult3"]!!.jsonObject["song"]?.jsonArray.orEmpty()
                    .map { it.jsonObject["title"]!!.jsonPrimitive.content }
            }

            val allSongs = fetchSongs(100, 0)
            val onlyMixedSongs = allSongs.filter { it in mixedTitles }
            assertEquals(expectedSongOrder, onlyMixedSongs, "search3 songs must put all letters before numbers/signs")

            // Paging over the letter -> '#' boundary with page size 3 produces exact full list with no skips or repeats.
            val pagedSongs = buildList {
                var offset = 0
                while (true) {
                    val page = fetchSongs(3, offset)
                    if (page.isEmpty()) break
                    addAll(page)
                    offset += 3
                }
            }
            assertEquals(allSongs, pagedSongs, "paged search3 songs must match unpaged list across letter/# boundary")

            // 2. OpenSubsonic getAlbumList2 alphabeticalByName (strips leading 'The ', so 'The 1975' -> '1975' under '#').
            fun fetchAlbums(type: String, size: Int, offset: Int): List<String> {
                val text = runBlocking {
                    client.get("/rest/getAlbumList2?type=$type&size=$size&offset=$offset&$auth").body<String>()
                }
                val rootObj = Json.parseToJsonElement(text).jsonObject["subsonic-response"]!!.jsonObject
                return rootObj["albumList2"]!!.jsonObject["album"]?.jsonArray.orEmpty()
                    .map { it.jsonObject["name"]!!.jsonPrimitive.content }
            }

            val expectedAlbumsByName = listOf(
                "África Album",
                "Alpha Album",
                "(Ghost) Riders…",
                "The Midnight",
                "Zebra Album",
                "БГ Album",
                "東京事変 Album",
                "!!!!!!!",
                "#1",
                "The 1975",
            )
            assertEquals(expectedAlbumsByName, fetchAlbums("alphabeticalByName", 100, 0))

            val pagedAlbumsByName = buildList {
                var offset = 0
                while (true) {
                    val page = fetchAlbums("alphabeticalByName", 3, offset)
                    if (page.isEmpty()) break
                    addAll(page)
                    offset += 3
                }
            }
            assertEquals(expectedAlbumsByName, pagedAlbumsByName, "paged alphabeticalByName must cross letter/# boundary cleanly")

            // 3. OpenSubsonic getAlbumList2 alphabeticalByArtist (album_artist letters first, then numbers/signs).
            val expectedAlbumsByArtist = listOf(
                "Alpha Album",     // Alpha Artist
                "東京事変 Album",    // Eagles
                "África Album",    // Édith Piaf
                "The 1975",        // The 1975 (starts with 'T' since album_artist does not strip articles)
                "The Midnight",    // Zebra Band
                "Zebra Album",     // БГ
                "БГ Album",        // 東京事変
                "!!!!!!!",         // !!!!!!!
                "#1",              // #1
                "(Ghost) Riders…", // 100 gecs
            )
            assertEquals(expectedAlbumsByArtist, fetchAlbums("alphabeticalByArtist", 100, 0))

            val pagedAlbumsByArtist = buildList {
                var offset = 0
                while (true) {
                    val page = fetchAlbums("alphabeticalByArtist", 3, offset)
                    if (page.isEmpty()) break
                    addAll(page)
                    offset += 3
                }
            }
            assertEquals(expectedAlbumsByArtist, pagedAlbumsByArtist)

            // 4. OpenSubsonic getArtists: A-Z buckets (Édith under E after Eagles), then '#' with non-Latin letters before symbols/digits.
            val artistsJson = runBlocking { client.get("/rest/getArtists?$auth").body<String>() }
            val indexes = Json.parseToJsonElement(artistsJson).jsonObject["subsonic-response"]!!.jsonObject["artists"]!!
                .jsonObject["index"]!!.jsonArray
            assertEquals(listOf("A", "E", "Z", "#"), indexes.map { it.jsonObject["name"]!!.jsonPrimitive.content })
            val flatArtists = indexes.flatMap { bucket ->
                bucket.jsonObject["artist"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
            }
            assertEquals(
                listOf("Alpha Artist", "Eagles", "Édith Piaf", "Zebra Band", "БГ", "東京事変", "!!!!!!!", "#1", "100 gecs", "The 1975"),
                flatArtists,
            )

            // 5. Dulcet API /dulcet/v1/tracks, /albums, /artists match the same order and cursor-page across the boundary.
            fun fetchAllV1(path: String, field: String, limit: Int): List<String> = buildList {
                var cursor: String? = null
                while (true) {
                    val sep = if ('?' in path) '&' else '?'
                    val url = "$path${sep}limit=$limit" + (cursor?.let { "&cursor=$it" } ?: "")
                    val resp = runBlocking { client.get(url) { bearerAuth(token) } }
                    assertEquals(200, resp.status.value)
                    val obj = Json.parseToJsonElement(runBlocking { resp.body<String>() }).jsonObject
                    obj["items"]!!.jsonArray.forEach { add(it.jsonObject[field]!!.jsonPrimitive.content) }
                    cursor = obj["nextCursor"]?.jsonPrimitive?.contentOrNull
                    if (cursor == null) break
                }
            }

            val v1Tracks = fetchAllV1("/dulcet/v1/tracks", "title", limit = 3)
            assertEquals(allSongs, v1Tracks, "Dulcet API /tracks cursor paging must match OpenSubsonic search3 order")

            val v1Albums = fetchAllV1("/dulcet/v1/albums", "title", limit = 3)
            assertEquals(expectedAlbumsByName, v1Albums, "Dulcet API /albums?sort=title must match alphabeticalByName")

            val v1AlbumsByArtist = fetchAllV1("/dulcet/v1/albums?sort=artist", "title", limit = 3)
            assertEquals(expectedAlbumsByArtist, v1AlbumsByArtist, "Dulcet API /albums?sort=artist must put letters before symbols/digits")

            val v1Artists = fetchAllV1("/dulcet/v1/artists", "name", limit = 3)
            assertEquals(flatArtists, v1Artists, "Dulcet API /artists must match getArtists order")

            // 6. Pre-upgrade Dulcet API cursors (missing or older order version) expire with 410 cursor-expired.
            val queryHash = run {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val payload = JsonObject(mapOf(
                    "type" to JsonPrimitive("track"),
                    "user" to JsonPrimitive(user.id),
                    "params" to JsonObject(emptyMap()),
                )).toString()
                digest.digest(payload.toByteArray()).joinToString("") { "%02x".format(it) }
            }
            for (extra in listOf(emptyMap<String, JsonElement>(), mapOf("order" to JsonPrimitive(2)))) {
                val staleCursor = CursorCodec(ctx).encode(
                    JsonObject(mapOf(
                        "query" to JsonPrimitive(queryHash),
                        "seed" to JsonPrimitive("seed"),
                        "key" to JsonArray(listOf(JsonPrimitive("0alpha"), JsonPrimitive("id-1"))),
                    ) + extra),
                )
                val expiredResp = runBlocking { client.get("/dulcet/v1/tracks?limit=3&cursor=$staleCursor") { bearerAuth(token) } }
                assertEquals(410, expiredResp.status.value, "pre-upgrade cursor must return 410 cursor-expired")
                assertTrue(runBlocking { expiredResp.body<String>() }.contains("cursor-expired"))
            }
        } finally {
            ctx.close()
            ctx.db.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun explainQueryPlanUsesSortOrderIndexesWithoutTempBTree() {
        val root = createTempDirectory("dulcet-order-eqp")
        val ctx = Fixtures.context(root)
        try {
            val user = ctx.users.create("reader", "reader-password", false)
            repeat(50) { idx ->
                val prefix = if (idx % 5 == 0) "1" else ('A' + (idx % 26)).toString()
                Fixtures.track(
                    ctx.config.musicFolder.resolve("A$idx/Al$idx/01.flac"),
                    tags = mapOf(
                        "title" to "$prefix Song $idx",
                        "album" to "$prefix Album $idx",
                        "artist" to "$prefix Artist $idx",
                        "album_artist" to "$prefix Artist $idx",
                        "date" to "${2000 + (idx % 10)}",
                    ),
                )
            }
            ctx.scanner.scan()

            fun plan(sql: String, vararg args: Any?): List<String> = ctx.db.read {
                query("EXPLAIN QUERY PLAN $sql", *args) { it.string("detail") }
            }

            val trackPred = ctx.access.catalogPredicate(user.id, "track", "t")
            val albumPred = ctx.access.catalogPredicate(user.id, "album", "al")
            val artistPred = ctx.access.catalogPredicate(user.id, "artist", "ar")

            val songsPlan = plan(
                """SELECT t.id FROM track t
                   LEFT JOIN annotation a ON a.user_id = ? AND a.item_type = 'song' AND a.item_id = t.id
                   LEFT JOIN library_item li ON li.user_id = ? AND li.item_type = 'song' AND li.item_id = t.id
                   LEFT JOIN album al ON al.id = t.album_id
                   WHERE (1=1) AND $trackPred ORDER BY t.title_order, t.id LIMIT 100 OFFSET 20""",
                user.id, user.id,
            )
            assertTrue(songsPlan.any { "track_title_order" in it }, "songs plan must use track_title_order: $songsPlan")
            assertFalse(songsPlan.any { "TEMP B-TREE" in it }, "songs plan must not sort with temp B-tree: $songsPlan")

            val albumsByNamePlan = plan(
                """SELECT al.id FROM album al
                   LEFT JOIN annotation a ON a.user_id = ? AND a.item_type = 'album' AND a.item_id = al.id
                   LEFT JOIN library_item li ON li.user_id = ? AND li.item_type = 'album' AND li.item_id = al.id
                   WHERE (1=1) AND $albumPred ORDER BY al.name_order, al.id LIMIT 100 OFFSET 0""",
                user.id, user.id,
            )
            assertTrue(albumsByNamePlan.any { "album_name_order" in it }, "albumsByName plan must use album_name_order: $albumsByNamePlan")
            assertFalse(albumsByNamePlan.any { "TEMP B-TREE" in it }, "albumsByName plan must not sort with temp B-tree: $albumsByNamePlan")

            val albumsByArtistPlan = plan(
                """SELECT al.id FROM album al
                   LEFT JOIN annotation a ON a.user_id = ? AND a.item_type = 'album' AND a.item_id = al.id
                   LEFT JOIN library_item li ON li.user_id = ? AND li.item_type = 'album' AND li.item_id = al.id
                   WHERE (1=1) AND $albumPred ORDER BY al.artist_order, al.year, al.name_order, al.id LIMIT 100 OFFSET 0""",
                user.id, user.id,
            )
            assertTrue(albumsByArtistPlan.any { "album_artist_order" in it }, "albumsByArtist plan must use album_artist_order: $albumsByArtistPlan")
            assertFalse(albumsByArtistPlan.any { "TEMP B-TREE" in it }, "albumsByArtist plan must not sort with temp B-tree: $albumsByArtistPlan")

            val artistsPlan = plan(
                """SELECT ar.id FROM artist ar
                   LEFT JOIN annotation a ON a.user_id = ? AND a.item_type = 'artist' AND a.item_id = ar.id
                   LEFT JOIN library_item li ON li.user_id = ? AND li.item_type = 'artist' AND li.item_id = ar.id
                   WHERE (ar.album_count > 0) AND $artistPred ORDER BY ar.name_order, ar.id LIMIT -1 OFFSET 0""",
                user.id, user.id,
            )
            assertTrue(artistsPlan.any { "artist_name_order" in it }, "artists plan must use artist_name_order: $artistsPlan")
            assertFalse(artistsPlan.any { "TEMP B-TREE" in it }, "artists plan must not sort with temp B-tree: $artistsPlan")

            // Dulcet API keyset cursor page uses index seek with no temp B-tree.
            val v1TracksCursorPlan = plan(
                "SELECT t.id, t.title_order FROM track t WHERE (1=1) AND $trackPred AND (t.title_order, t.id) > (?, ?) ORDER BY t.title_order, t.id LIMIT 101",
                "0m", "tr-0",
            )
            assertTrue(v1TracksCursorPlan.any { "track_title_order" in it }, "v1 tracks cursor plan must use track_title_order: $v1TracksCursorPlan")
            assertFalse(v1TracksCursorPlan.any { "TEMP B-TREE" in it }, "v1 tracks cursor plan must not use temp B-tree: $v1TracksCursorPlan")
        } finally {
            ctx.close()
            ctx.db.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun upgradeMigrationBackfillsSortKeysBumpsLastScanAndEmitsNoSpuriousJournalEntries() {
        val root = createTempDirectory("dulcet-order-upgrade")
        val dbFile = root.resolve("catalog.db")
        val oldStamp = "2026-12-01T12:00:00Z"
        Db.open(dbFile).use { db ->
            db.write {
                execute(
                    "INSERT INTO artist(id,name,sort_name,album_count,song_count,search) VALUES('ar1','100 gecs','100 gecs',1,1,'100 gecs'),('ar2','Édith','Édith',1,1,'edith')",
                )
                execute(
                    "INSERT INTO album(id,name,sort_name,album_artist,artist_id,compilation,song_count,duration,size,created,search) VALUES('al1','!!!','!!!','100 gecs','ar1',0,1,100.0,1000,1,'!!!'),('al2','The Alpha','Alpha','Édith','ar2',0,1,100.0,1000,2,'alpha')",
                )
                execute(
                    "INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search) VALUES('t1','1.flac',1,'',1,1,'#1','!!!','al1','100 gecs','ar1','100 gecs','ar1',100.0,320,'flac','audio/flac',1,1,'#1'),('t2','2.flac',1,'',1,1,'Été','The Alpha','al2','Édith','ar2','Édith','ar2',100.0,320,'flac','audio/flac',2,2,'ete')",
                )
                execute("INSERT OR REPLACE INTO meta(key,value) VALUES('last_scan',?)", oldStamp)
                // Simulate a v14 database before migration 15 existed.
                execute("UPDATE track SET title_order = ''")
                execute("UPDATE album SET name_order = '', artist_order = ''")
                execute("UPDATE artist SET name_order = ''")
                execute("PRAGMA user_version = 14")
            }
            val journalBefore = db.read { long("SELECT COUNT(*) FROM api_journal") }
            Schema.migrate(db)
            assertEquals(Schema.VERSION.toLong(), db.read { long("PRAGMA user_version") })
            assertEquals(journalBefore, db.read { long("SELECT COUNT(*) FROM api_journal") }, "backfill must not append spurious api_journal entries")
            val newStamp = db.read { string("SELECT value FROM meta WHERE key = 'last_scan'") }
            assertNotNull(newStamp)
            assertNotEquals(oldStamp, newStamp, "migration must advance last_scan so paged OpenSubsonic clients rebase")
            assertEquals(listOf("t2", "t1"), db.read { query("SELECT id FROM track ORDER BY title_order, id") { it.string("id") } })
            assertEquals(listOf("al2", "al1"), db.read { query("SELECT id FROM album ORDER BY name_order, id") { it.string("id") } })
            assertEquals(listOf("al2", "al1"), db.read { query("SELECT id FROM album ORDER BY artist_order, id") { it.string("id") } })
            assertEquals(listOf("ar2", "ar1"), db.read { query("SELECT id FROM artist ORDER BY name_order, id") { it.string("id") } })
        }
        root.toFile().deleteRecursively()
    }

    @Test fun leadingMarksAreLeftOutOnlyBeforeLettersAndDigits() {
        val cases = listOf(
            Triple("“Heroes”", "0heroes”", "H"),
            Triple("’Til I Can Make It on My Own", "0til i can make it on my own", "T"),
            Triple("¿Cómo así?", "0como asi?", "C"),
            Triple("(Sittin’ On) The Dock of the Bay", "0sittin’ on) the dock of the bay", "S"),
            Triple("…Baby One More Time", "0baby one more time", "B"),
            Triple("\u2060Heroes", "0heroes", "H"),
            Triple("#1 Hit", "11 hit", "#"),
            Triple("\$ome \$exy", "1\$ome \$exy", "#"),
            Triple("★★★", "1★★★", "#"),
            Triple("&", "1&", "#"),
            Triple("The “Heroes”", "0the “heroes”", "H"),
            Triple("“The Heroes”", "0the heroes”", "T"),
        )
        for ((name, expectedKey, expectedLetter) in cases) {
            assertEquals(expectedKey, catalogSortKey(name), "key for $name")
            assertEquals(expectedLetter, indexLetter(name), "letter for $name")
        }
        assertEquals("0heroes”", catalogSortKey(sortName("The “Heroes”")))
    }

    @Test fun v16UpgradeRenewsKeysForLeadingMarksBumpsLastScanAndWritesNoJournalRows() {
        val root = createTempDirectory("dulcet-order-v17")
        val dbFile = root.resolve("catalog.db")
        val oldStamp = "2026-12-30T12:00:00Z"
        Db.open(dbFile).use { db ->
            db.write {
                execute("INSERT INTO artist(id,name,sort_name,name_order,album_count,song_count,search) VALUES('ar1','“Heroes”','“Heroes”','1“heroes”',1,1,'heroes'),('ar2','Zebra','Zebra','0zebra',1,1,'zebra')")
                execute("INSERT INTO album(id,name,sort_name,name_order,album_artist,artist_order,artist_id,compilation,song_count,duration,size,created,search) VALUES('al1','…Baby','…Baby','1…baby','“Heroes”','1“heroes”','ar1',0,1,100.0,1000,1,'baby'),('al2','Zebra','Zebra','0zebra','Zebra','0zebra','ar2',0,1,100.0,1000,2,'zebra')")
                execute("INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,title_order,album,album_id,artist,artist_id,album_artist,album_artist_id,duration,bitrate,suffix,content_type,created,updated,search) VALUES('t1','1.flac',1,'',1,1,'“Heroes”','1“heroes”','…Baby','al1','“Heroes”','ar1','“Heroes”','ar1',100.0,320,'flac','audio/flac',1,1,'heroes'),('t2','2.flac',1,'',1,1,'Zebra','0zebra','Zebra','al2','Zebra','ar2','Zebra','ar2',100.0,320,'flac','audio/flac',2,2,'zebra')")
                execute("INSERT OR REPLACE INTO meta(key,value) VALUES('last_scan',?)", oldStamp)
                execute("PRAGMA user_version = 16")
            }
            val journalBefore = db.read { long("SELECT COUNT(*) FROM api_journal") }
            Schema.migrate(db)
            assertEquals(Schema.VERSION.toLong(), db.read { long("PRAGMA user_version") })
            assertEquals(journalBefore, db.read { long("SELECT COUNT(*) FROM api_journal") })
            assertNotEquals(oldStamp, db.read { string("SELECT value FROM meta WHERE key = 'last_scan'") })
            assertEquals(listOf("t1", "t2"), db.read { query("SELECT id FROM track ORDER BY title_order, id") { it.string("id") } })
            assertEquals(listOf("al1", "al2"), db.read { query("SELECT id FROM album ORDER BY name_order, id") { it.string("id") } })
            assertEquals(listOf("al1", "al2"), db.read { query("SELECT id FROM album ORDER BY artist_order, id") { it.string("id") } })
            assertEquals(listOf("ar1", "ar2"), db.read { query("SELECT id FROM artist ORDER BY name_order, id") { it.string("id") } })
        }
        root.toFile().deleteRecursively()
    }
}
