package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.Principal
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** A filtered page of the Dulcet API gives what a walk through the whole catalog gives, without that walk. */
class ApiFilteredPageTest {
    private fun JsonObject.ids() = getValue("items").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }

    @Test fun filteredPagesMatchTheWalkAndDoNotDependOnTheSizeOfTheLibrary() {
        val root = createTempDirectory("dulcet-filtered-page")
        val ctx = Fixtures.context(root)
        try {
            val reader = ctx.users.create("reader", "reader-password", false)
            val guest = ctx.users.create("guest", "guest-password", false)
            seed(ctx, reader.id, guest.id)
            val genre = ctx.apiCatalog.page("genre", principal(reader), emptyMap()).ids().first()
            fun searches(type: String) = listOf("love", "LÓVE", "björk", "bjork", "o", "zzz", "100%", "a_b", "'", "\\", "love bjork", " song ", "ß", "İ").map { mapOf("q" to it) } +
                (if (type == "artist") listOf(mapOf("role" to "composer"), mapOf("q" to "o", "role" to "artist"))
                else listOf(mapOf("genreId" to genre), mapOf("genreId" to "gen_none"), mapOf("year" to "2003..2005"), mapOf("year" to "2004", "q" to "love"),
                    mapOf("artistId" to "ar1"), mapOf("artistId" to "ar1", "role" to "composer"), mapOf("sort" to "-addedAt", "q" to "love"), mapOf("sort" to "artist", "q" to "o"),
                    mapOf("sort" to if (type == "album") "releaseDate" else "album", "year" to "2001..2009"), mapOf("sort" to "-playCount", "q" to "song"))) +
                listOf(mapOf("scope" to "library"), mapOf("scope" to "favorites"), mapOf("scope" to "library", "q" to "o"), mapOf("sourceId" to "1", "q" to "love"), mapOf("sourceId" to "2"))
            val differences = ArrayList<String>()
            for (user in listOf(reader, guest)) for (type in listOf("track", "album", "artist")) for (params in searches(type)) {
                val p = principal(user)
                val expected = ctx.apiCatalog.walkedPage(type, p, params, 500)
                val whole = ctx.apiCatalog.page(type, p, params + ("limit" to "500"))
                val name = "$type $params as ${user.name}"
                if (expected["items"] != whole["items"] || expected["total"] != whole["total"]) differences += "$name: ${whole.ids().take(5)} of ${whole["total"]}, expected ${expected.ids().take(5)} of ${expected["total"]}"
                val paged = ArrayList<String>()
                var cursor: String? = null
                do {
                    val page = ctx.apiCatalog.page(type, p, params + ("limit" to "97") + (cursor?.let { mapOf("cursor" to it) } ?: emptyMap()))
                    if (page["total"] != expected["total"]) differences += "$name: total ${page["total"]} on a later page"
                    paged += page.ids()
                    cursor = page["nextCursor"]?.jsonPrimitive?.contentOrNull
                } while (cursor != null && paged.size < 5_000)
                val walked = generateSequence(expected) { page -> page["nextCursor"]?.jsonPrimitive?.contentOrNull?.let { ctx.apiCatalog.walkedPage(type, p, params + ("cursor" to it), 500) } }.flatMap { it.ids() }.toList()
                if (paged != walked) differences += "$name: ${paged.size} in pages, ${walked.size} expected"
            }
            assertEquals("", differences.joinToString("\n"))

            for ((type, params) in listOf("track" to mapOf("q" to "zzz"), "track" to mapOf("q" to "love"), "track" to mapOf("genreId" to genre), "track" to mapOf("scope" to "favorites"),
                "track" to mapOf("year" to "2003"), "album" to mapOf("q" to "o"), "album" to mapOf("scope" to "library"), "artist" to mapOf("q" to "o"))) {
                val statements = AtomicInteger()
                ctx.db.workObserver = object : Db.WorkObserver {
                    override fun transaction(write: Boolean) {}
                    override fun statement(sql: String) { statements.incrementAndGet() }
                }
                val shown = try { ctx.apiCatalog.page(type, principal(reader), params + ("limit" to "10")).ids().size } finally { ctx.db.workObserver = null }
                println("FILTERED_PAGE $type $params items=$shown statements=${statements.get()}")
                assertTrue(statements.get() <= 20 + 25 * shown, "$type $params took ${statements.get()} statements for $shown items")
            }
        } finally { ctx.close(); ctx.db.close(); root.toFile().deleteRecursively() }
    }

    private fun principal(user: com.legitimateapps.dulcet.server.auth.User) = Principal(user, "none", null, setOf("catalog:read", "user:read"))

    private fun seed(ctx: ServerContext, reader: String, guest: String) = ctx.db.write {
        val titles = listOf("Love Song", "Lóve", "100% Pure", "a_b", "aXb", "Straße", "İstanbul", "Don't", "Back\\slash", "Öl", "the End", "The Beginning", "Zebra", "123")
        val names = listOf("Björk", "Bjork Tribute", "The O'Jays", "Ömer", "Zoo", "a_b", "Various")
        execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Second','/second') ON CONFLICT(id) DO NOTHING")
        execute("INSERT INTO api_user_access(user_id,source_ids,permissions) VALUES(?,'[\"1\"]','{}')", guest)
        names.forEachIndexed { i, name ->
            execute("INSERT INTO artist(id,name,sort_name,name_order,album_count,song_count,search) VALUES(?,?,?,?,1,1,?)", "ar$i", name, name.lowercase(), catalogSortKey(name), fold(name))
        }
        for (i in 0 until 180) {
            val artist = i % names.size
            val name = titles[(i * 5) % titles.size] + if (i % 3 == 0) "" else " $i"
            execute("""INSERT INTO album(id,name,sort_name,name_order,album_artist,artist_order,artist_id,year,compilation,song_count,duration,size,created,search)
                VALUES(?,?,?,?,?,?,?,?,0,10,2400,1,?,?)""", "al$i", name, name.lowercase(), catalogSortKey(name), names[artist], catalogSortKey(names[artist]), "ar$artist",
                if (i % 11 == 0) null else 2000 + i % 12, 1_700_000_000_000L + (i * 37 % 180), fold("$name ${names[artist]}"))
            execute("INSERT INTO album_artist VALUES(?,?,?,0)", "al$i", "ar$artist", names[artist])
        }
        for (i in 0 until 1_800) {
            val album = i % 180; val artist = album % names.size; val singer = if (i % 9 == 0) (artist + 1) % names.size else artist
            val title = titles[i % titles.size] + if (i % 4 == 0) "" else " ${i / 7}"
            execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,sort_title,title_order,album,album_id,artist,artist_id,album_artist,album_artist_id,track_no,disc_no,year,release_date,
                duration,bitrate,suffix,content_type,created,updated,search) VALUES(?,?,?,'d',1,1,?,?,?,?,?,?,?,?,?,?,1,?,?,240,900,'flac','audio/flac',?,1,?)""",
                "tr$i", "p/$i.flac", if (album % 10 == 3) 2 else 1, title, if (i % 13 == 0) "Sorted $i" else null, catalogSortKey(title), "Album $album", "al$album", names[singer], "ar$singer",
                names[artist], "ar$artist", i / 180 + 1, if (album % 11 == 0) null else 2000 + album % 12, if (i % 5 == 0) "${2000 + i % 12}-0${1 + i % 9}-11" else null, 1_700_000_000_000L + (i * 7919 % 1800), fold("$title Album $album ${names[singer]}"))
            execute("INSERT INTO track_artist VALUES(?,'artist',?,?,0)", "tr$i", "ar$singer", names[singer])
            execute("INSERT INTO track_artist VALUES(?,'albumartist',?,?,0)", "tr$i", "ar$artist", names[artist])
            if (i % 17 == 0) execute("INSERT INTO track_artist VALUES(?,'composer','ar1',?,0)", "tr$i", names[1])
            execute("INSERT INTO track_genre(track_id,genre) VALUES(?,?)", "tr$i", "Genre ${album % 6}")
            if (i % 40 == 0) execute("INSERT INTO library_item(user_id,item_type,item_id,added) VALUES(?,'song',?,?)", reader, "tr$i", 1_700_000_000_000L + i)
            if (i % 31 == 0) execute("INSERT INTO annotation(user_id,item_type,item_id,play_count,starred) VALUES(?,'song',?,?,?)", reader, "tr$i", i % 5, if (i % 62 == 0) 1_700_000_000_000L + i else null)
        }
        for (i in 0 until 180 step 23) {
            execute("INSERT INTO library_item(user_id,item_type,item_id,added) VALUES(?,'album',?,?)", reader, "al$i", 1_700_000_000_000L + i)
            execute("INSERT INTO annotation(user_id,item_type,item_id,play_count,starred) VALUES(?,'album',?,1,?)", reader, "al$i", 1_700_000_000_000L + i)
        }
        execute("INSERT INTO annotation(user_id,item_type,item_id,play_count,starred) VALUES(?,'artist','ar2',0,1700000000000)", reader)
    }
}
