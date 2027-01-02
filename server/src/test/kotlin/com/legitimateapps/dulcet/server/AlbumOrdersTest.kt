package com.legitimateapps.dulcet.server

import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

class AlbumOrdersTest {
    @Test fun pagesIncludeUnplayedAlbumsAndOnlyVisibleHistory() = testApplication {
        val root = createTempDirectory("dulcet-album-orders")
        val ctx = Fixtures.context(root)
        try {
            val user = ctx.users.create("reader", "password", false).id
            for ((album, artist) in listOf("A" to "Y", "B" to "Z", "C" to "X", "D" to "X")) {
                Fixtures.track(ctx.config.musicFolder.resolve("$album.flac"), tags = mapOf("album" to album, "artist" to artist))
            }
            ctx.scanner.scan()
            ctx.db.write {
                execute("""UPDATE album SET created=CASE name WHEN 'A' THEN 0 WHEN 'B' THEN 1000 WHEN 'C' THEN 2000 ELSE 3000 END,
                           year=CASE name WHEN 'A' THEN 2010 WHEN 'B' THEN 2010 END""")
                // A later edition's date says nothing about the day; one of the album's own year does.
                execute("UPDATE track SET release_date=CASE album WHEN 'A' THEN '2010-02-01' WHEN 'B' THEN '2010-11-05' ELSE '2024-01-01' END")
                execute("INSERT INTO playlist(id,owner_id,name,public,created,changed) VALUES('mix',?,'Mix',0,1,1)", user)
                execute("INSERT INTO playlist_track(playlist_id,position,track_id) SELECT 'mix',0,id FROM track WHERE album='C'")
            }
            application { dulcetModule(ctx) }
            suspend fun rest(method: String, vararg args: Pair<String, String>) = client.rest(method, "reader", "password", *args)
            for ((i, album) in listOf("B", "B", "C", "D").withIndex()) {
                val id = ctx.db.read { string("SELECT id FROM track WHERE album=?", album)!! }
                rest("scrobble", "id" to id, "time" to "${i + 1}000", "dulcetContextType" to "playlist", "dulcetContextId" to "mix")
            }
            ctx.db.write {
                execute("UPDATE track SET folder_id=2 WHERE album='D'")
                execute("INSERT INTO api_user_access(user_id,source_ids) VALUES(?,'[\"1\"]')", user)
            }
            suspend fun page(sort: String, offset: Int, type: String = "alphabeticalByName") =
                rest("getAlbumList2", "type" to type, "dulcetSort" to sort, "offset" to "$offset", "size" to "2")
            for ((sort, names) in mapOf(
                "title" to "ABC", "titleDescending" to "CBA", "artist" to "CAB", "artistDescending" to "BAC",
                "recentlyAdded" to "CBA", "recentlyAddedAscending" to "BCA", "releaseDate" to "BAC", "releaseDateAscending" to "ABC",
                "mostPlayed" to "BCA", "leastPlayed" to "ACB", "lastPlayed" to "CBA", "lastPlayedAscending" to "ABC",
            )) {
                val albums = listOf(0, 2).flatMap { page(sort, it).getValue("albumList2").jsonObject.getValue("album").jsonArray }
                assertEquals(names, albums.joinToString("") { it.jsonObject.getValue("name").jsonPrimitive.content }, sort)
            }
            for (bad in listOf(page("time", 0), page("title", 0, "recent"))) {
                assertEquals(0, bad.getValue("error").jsonObject.getValue("code").jsonPrimitive.int)
            }
            val artists = rest("getArtists").getValue("artists").jsonObject.getValue("index").jsonArray
                .flatMap { it.jsonObject.getValue("artist").jsonArray }.associate { it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject }
            assertEquals(JsonPrimitive("1970-01-01T00:00:02Z"), artists.getValue("X")["dulcetNewest"])
            assertEquals(JsonPrimitive(2), artists.getValue("Z")["dulcetPlays"])
            assertEquals(null, artists.getValue("Y")["dulcetPlayed"])
            assertEquals(JsonPrimitive("1970-01-01T00:00:03Z"), artists.getValue("X")["dulcetPlayed"])
            val mix = rest("getPlaylists").getValue("playlists").jsonObject.getValue("playlist").jsonArray.single().jsonObject
            assertEquals(artists.getValue("X")["dulcetPlayed"], mix["dulcetPlayed"])
        } finally { ctx.close(); ctx.db.close(); root.toFile().deleteRecursively() }
    }
}
