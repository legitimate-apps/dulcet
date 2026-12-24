package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.v1.j
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** Which songs each rule means, whose listening counts, and that only the rules and their maker change what is in the list. */
class SmartPlaylistsTest {
    private val password = "smart-playlists-password"
    private val day = 86_400_000L
    private val now = System.currentTimeMillis()

    private fun ServerContext.songs(robin: String, sam: String) = db.write {
        for ((id, artist, name, year) in listOf(listOf("al1", "Björk", "Debut", "1993"), listOf("al2", "Jay-Z & Linkin Park", "Collision Course", "2004"), listOf("al3", "Various Artists", "Now", "1999")))
            execute("INSERT INTO album(id,name,sort_name,album_artist,artist_id,year,compilation,song_count,duration,size,created,search,name_order,artist_order) VALUES(?,?,?,?,?,?,?,2,1,1,1,'',?,?)", id, name, name, artist, artist, year.toInt(), id == "al3", fold(name), fold(artist))
        fun song(id: String, album: String, number: Int, title: String, artists: List<String>, year: Int?, genres: List<String>, seconds: Int, codec: String, bitRate: Int, comment: String? = null) {
            execute("""INSERT INTO track(id,path,folder_id,parent_dir,mtime,size,title,album,album_id,artist,artist_id,album_artist,album_artist_id,track_no,year,duration,bitrate,codec,suffix,content_type,compilation,comment,created,updated,search)
                VALUES(?,?,1,'',0,10000000,?,(SELECT name FROM album WHERE id=?),?,?,'x',(SELECT album_artist FROM album WHERE id=?),'x',?,?,?,?,?,?,'audio/x',?,?,?,1,'')""", id, "$id.x", title, album, album, artists.joinToString(" & "), album, number, year, seconds + 0.7, bitRate, codec, codec, album == "al3", comment, now - 100 * day)
            artists.forEachIndexed { at, name -> execute("INSERT INTO track_artist VALUES(?,'artist',?,?,?)", id, fold(name), name, at) }
            genres.forEach { execute("INSERT INTO track_genre VALUES(?,?)", id, it) }
        }
        song("a1", "al1", 1, "Élan", listOf("Björk"), 1993, listOf("Electronic", "Pop"), 200, "flac", 900)
        song("a2", "al1", 2, "Human Behaviour", listOf("Björk"), 1993, listOf("Electronic"), 252, "flac", 950)
        song("b1", "al2", 1, "Numb/Encore", listOf("Jay-Z", "Linkin Park"), 2004, listOf("Rap", "Rock"), 205, "mp3", 320)
        song("b2", "al2", 2, "Points of Authority", listOf("Jay-Z", "Linkin Park"), 2004, listOf("Rock"), 295, "mp3", 320)
        song("c1", "al3", 1, "Interlude", listOf("Nobody"), null, emptyList(), 45, "aac", 128, comment = "From tape")
        song("c2", "al3", 2, "Long One", listOf("Linkin Park"), 1999, listOf("Rock"), 1200, "alac", 800)
        execute("INSERT INTO track_profile VALUES('b2','Dolby Digital Plus + Dolby Atmos')")
        fun heard(who: String, song: String, plays: Int, played: Long?, star: Boolean = false, rating: Int = 0) = execute("INSERT INTO annotation VALUES(?,'song',?,?,?,?,?)", who, song, if (star) now else null, rating, plays, played)
        heard(robin, "a1", 5, now - day / 24, star = true, rating = 5); heard(robin, "b1", 2, now - 20 * day, rating = 3); heard(robin, "b2", 1, now - 400 * day); heard(robin, "c2", 0, null, star = true)
        heard(sam, "c1", 50, now, star = true, rating = 5)
        execute("INSERT INTO library_item VALUES(?,'album','al1',?)", robin, now - 10 * day); execute("INSERT INTO library_item VALUES(?,'song','b1',?)", robin, now - 40 * day)
    }

    private fun rule(field: String, operator: String, value: Any, vararg more: Pair<String, Any>) = j("field" to field, "operator" to operator, "value" to value, *more)
    private fun all(vararg rules: JsonObject, from: String = "server", match: String = "all") = j("from" to from, "match" to match, "rules" to rules.toList())
    private fun JsonObject.limit(count: Int, by: String, unit: String = "songs") = JsonObject(this + j("limit" to j("count" to count, "unit" to unit, "by" to by)))

    @Test fun aPlaylistHoldsWhatItsRulesSay() = testApplication {
        val ctx = Fixtures.context(createTempDirectory("dulcet-smart-playlists"))
        application { dulcetModule(ctx) }
        startApplication()
        val (robin, sam) = listOf("robin", "sam").map { ctx.users.create(it, password, false) }
        ctx.songs(robin.id, sam.id)
        suspend fun rest(who: String, method: String, vararg params: Pair<String, String>) = client.rest(method, who, password, *params)
        /** `ok`, or the error with its reason. */
        suspend fun told(who: String, method: String, vararg params: Pair<String, String>) =
            rest(who, method, *params)["error"]?.jsonObject?.let { "${it["code"]} ${it["reason"]?.jsonPrimitive?.content ?: ""}".trim() } ?: "ok"
        fun JsonObject.songs() = this["playlist"]!!.jsonObject["entry"]?.jsonArray.orEmpty().joinToString(" ") { it.jsonObject["id"]!!.jsonPrimitive.content }
        fun JsonObject.id() = this["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        var made = 0
        suspend fun make(who: String, rules: JsonObject, name: String = "List") = rest(who, "createDulcetSmartPlaylist", "key" to "k${made++}", "name" to name, "rules" to "$rules")
        suspend fun open(who: String, id: String) = rest(who, "getPlaylist", "id" to id).songs()

        val everybodys = rest("sam", "createPlaylist", "name" to "Sam's", "songId" to "a1", "songId" to "c1").id()
        ctx.db.write { execute("UPDATE playlist SET public=1 WHERE id=?", everybodys) }
        val hidden = rest("sam", "createPlaylist", "name" to "Private", "songId" to "a1").id()
        for ((rules, songs) in listOf(
            all(rule("artist", "is", "jay-z")) to "b1 b2",
            all(rule("artist", "isNot", "Linkin Park")) to "a1 a2 c1",
            all(rule("title", "contains", "elan")) to "a1",
            all(rule("title", "endsWith", "ONE")) to "c2",
            all(rule("albumArtist", "startsWith", "jay-z & l")) to "b1 b2",
            all(rule("genre", "is", "")) to "c1",
            all(rule("genre", "isNot", "Rock")) to "a1 a2 c1",
            all(rule("comment", "contains", "TAPE")) to "c1",
            all(rule("kind", "is", "mp3")) to "b1 b2",
            all(rule("year", "between", 1999, "to" to 1990)) to "a1 a2 c2",
            all(rule("year", "isNot", 1993)) to "b1 b2 c1 c2",
            all(rule("year", "lessThan", 3000)) to "a1 a2 b1 b2 c2",
            all(rule("duration", "is", 45)) to "c1",
            all(rule("plays", "is", 0)) to "a2 c1 c2",
            all(rule("rating", "greaterThan", 3)) to "a1",
            all(rule("favorite", "is", true)) to "a1 c2",
            all(rule("lastPlayed", "inLast", 2, "unit" to "weeks")) to "a1",
            all(rule("lastPlayed", "notInLast", 1, "unit" to "months")) to "a2 b2 c1 c2",
            all(rule("lastPlayed", "before", "2100-01-01")) to "a1 b1 b2",
            all(rule("compilation", "is", true)) to "c1 c2",
            all(rule("lossless", "is", false)) to "b1 b2 c1",
            all(rule("atmos", "is", true)) to "b2",
            all(rule("playlist", "is", everybodys)) to "a1 c1",
            all(rule("playlist", "isNot", everybodys)) to "a2 b1 b2 c2",
            // Of somebody's own playlist, or one that isn't there, nothing is known either way.
            all(rule("playlist", "is", hidden)) to "", all(rule("playlist", "isNot", hidden)) to "", all(rule("playlist", "isNot", "gone")) to "",
            all(rule("year", "is", 2004), rule("favorite", "is", true), match = "any") to "a1 b1 b2 c2",
            all(rule("lossless", "is", true), j("match" to "any", "rules" to listOf(rule("genre", "is", "pop"), rule("duration", "greaterThan", 1000)))) to "a1 c2",
            all(rule("added", "inLast", 30, "unit" to "days"), from = "library") to "a1 a2",
            all(from = "library").limit(9, "mostRecentlyAdded") to "a1 a2 b1",
            all().limit(3, "mostPlayed") to "a1 b1 b2",
            all().limit(2, "highestRating") to "a1 b1",
            all().limit(8, "title", "minutes") to "a1 a2",
            all().limit(25, "album", "megabytes") to "b1 b2",
        )) assertEquals(songs, open("robin", make("robin", rules).id()), "$rules")
        // The one who has to know that something is wrong with a rule is the one who makes it.
        for (wrong in listOf(all(), all(rule("mood", "is", "blue")), all(rule("year", "contains", "19")), all(rule("year", "is", "1993")), all(rule("added", "after", "yesterday")), JsonObject(all(rule("year", "is", 1)) + j("order" to "x"))))
            assertEquals("0 invalid-request", told("robin", "createDulcetSmartPlaylist", "key" to "wrong", "name" to "No", "rules" to "$wrong"), "$wrong")

        // Made once, however often it is asked for. Its songs are nobody's to change, its rules only its maker's to see and change.
        val loud = j("key" to "same", "name" to "Loud", "rules" to all(rule("genre", "is", "rock")).toString()).map { (name, value) -> name to value.jsonPrimitive.content }.toTypedArray()
        val rock = rest("robin", "createDulcetSmartPlaylist", *loud).id()
        assertEquals(rock, rest("robin", "createDulcetSmartPlaylist", *loud).id())
        ctx.db.write { execute("UPDATE playlist SET public=1 WHERE id=?", rock) }
        for (who in listOf("robin", "sam")) assertEquals("50", told(who, "createPlaylist", "playlistId" to rock, "songId" to "a1").substringBefore(' '))
        assertEquals(listOf("50", "50", "50"), listOf(told("robin", "updatePlaylist", "playlistId" to rock, "songIndexToRemove" to "0"), told("sam", "getDulcetSmartPlaylist", "playlistId" to rock),
            told("sam", "updateDulcetSmartPlaylist", "playlistId" to rock, "rules" to "${all(rule("year", "is", 1993))}")).map { it.substringBefore(' ') })
        val own = make("robin", all(rule("genre", "is", "rock"))).id()
        for (id in listOf(own, everybodys)) assertEquals("70", told("sam", "getDulcetSmartPlaylist", "playlistId" to id).substringBefore(' '))
        assertEquals("b1 b2 c2", open("sam", rock))
        val token = ctx.apiAuth.bootstrapPersonal(robin, setOf("user:read", "user:write", "catalog:read"))
        assertEquals(HttpStatusCode.Forbidden, client.post("/dulcet/v1/playlists/$own/items") { bearerAuth(token); contentType(ContentType.Application.Json); setBody("""{"itemIds":["a1"]}""") }.status)
        assertEquals("ok", told("robin", "updatePlaylist", "playlistId" to own, "name" to "Rock"))
        assertEquals("ok", told("robin", "updateDulcetSmartPlaylist", "playlistId" to own, "rules" to "${all(rule("genre", "is", "rap"))}"))
        assertEquals("b1", open("robin", own))
        assertEquals("rap", Json.parseToJsonElement(rest("robin", "getDulcetSmartPlaylist", "playlistId" to own)["dulcetSmartPlaylist"]!!.jsonObject["rules"]!!.jsonPrimitive.content).jsonObject["rules"]!!.jsonArray[0].jsonObject["value"]!!.jsonPrimitive.content)

        // The same over the Dulcet API.
        suspend fun api(method: HttpMethod, path: String, body: JsonObject) = client.request("/dulcet/v1/me/smart-playlists$path") {
            this.method = method; bearerAuth(token); contentType(ContentType.Application.Json); setBody("$body")
        }.also { assertTrue(it.status.isSuccess(), "$method $path: ${it.status}") }
        val mine = api(HttpMethod.Post, "", j("name" to "Mine", "rules" to all(rule("genre", "is", "rock")))).headers[HttpHeaders.Location]!!.substringAfterLast('/')
        assertEquals("b1 b2 c2", open("robin", mine))
        api(HttpMethod.Put, "/$mine", j("rules" to all(rule("genre", "is", "rap"))))
        assertEquals("b1", open("robin", mine))
        assertEquals(1, Json.parseToJsonElement(api(HttpMethod.Post, "/preview", j("rules" to all(rule("genre", "is", "rap")))).bodyAsText()).jsonObject["itemCount"]!!.jsonPrimitive.int)

        // One playlist from another, never in a circle; what changes in the one arrives in the other.
        val outer = make("robin", all(rule("playlist", "is", own))).id()
        assertEquals("b1", open("robin", outer))
        for (id in listOf(own, outer)) assertEquals("0 conflict", told("robin", "updateDulcetSmartPlaylist", "playlistId" to own, "rules" to "${all(rule("playlist", "is", id))}"))
        fun work(after: Int = 0) = ctx.smartPlaylists.work(System.currentTimeMillis() + after * 1000L)
        fun marked() = ctx.db.read { query("SELECT playlist_id FROM api_playlist_due ORDER BY playlist_id") { it.string("playlist_id") } }.toSet()
        /** The word that a scan leaves when it changed songs. */
        fun scanned() = ctx.db.write { execute("INSERT INTO meta(key,value) VALUES('discover_scan_stamp',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", java.util.UUID.randomUUID().toString()) }
        repeat(3) { work(10) }
        ctx.db.write { execute("DELETE FROM track_genre WHERE track_id='b2'"); execute("INSERT INTO track_genre VALUES('b2','Rap')") }
        scanned(); work(10); work(20)
        fun stored(id: String) = ctx.db.read { query("SELECT track_id FROM playlist_track WHERE playlist_id=? ORDER BY position", id) { it.string("track_id") } }.joinToString(" ")
        assertEquals("b1 b2", stored(outer))
        ctx.db.write { execute("DELETE FROM playlist WHERE id=?", own) }; work(10)
        assertEquals("", stored(outer))

        // Only its owner's listening marks a list, only one whose rules go by it, and plays are gathered for a minute.
        ctx.db.write { execute("DELETE FROM playlist WHERE owner_id=?", robin.id) }
        val top = make("robin", all().limit(2, "mostPlayed")).id(); val favorites = make("robin", all(rule("favorite", "is", true))).id()
        fun play(who: String, song: String) = ctx.db.write { execute("INSERT INTO annotation VALUES(?,'song',?,NULL,0,0,NULL) ON CONFLICT DO NOTHING", who, song); execute("UPDATE annotation SET play_count=play_count+1,played=? WHERE user_id=? AND item_id=?", System.currentTimeMillis(), who, song) }
        repeat(9) { play(sam.id, "c1") }
        assertEquals(emptySet(), marked())
        repeat(9) { play(robin.id, "c1") }
        assertEquals(setOf(top), marked())
        work(30)
        assertEquals("a1 b1", stored(top))
        work(70)
        assertEquals("c1 a1", stored(top))
        repeat(9) { play(robin.id, "c2") }
        assertEquals("c1 c2", open("robin", top).split(' ').sorted().joinToString(" "), "Whoever opens it sees what they did a moment ago")
        rest("robin", "star", "id" to "a2"); assertEquals(setOf(favorites), marked())
        assertEquals("a1 a2 c2", open("robin", favorites))

        // At random: those that still fit stay, and only the gaps are filled.
        val mixed = make("robin", all(rule("duration", "greaterThan", 60)).limit(3, "random")).id(); val first = stored(mixed).split(' ')
        scanned(); work(10)
        assertEquals(first, stored(mixed).split(' '))
        ctx.db.write { execute("UPDATE track SET duration=10 WHERE id=?", first[1]) }
        scanned(); work(10)
        val second = stored(mixed).split(' ')
        assertEquals(listOf(first[0], first[2]), second.take(2)); assertEquals(3, second.distinct().size); assertFalse(first[1] in second)
    }
}
