package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.parseRange
import com.legitimateapps.dulcet.server.auth.Users
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RestTest {
    private val ctx = Fixtures.context(createTempDirectory("dulcet-rest")).also { ctx ->
        val album = ctx.config.musicFolder.resolve("A/Record")
        Fixtures.track(album.resolve("01 - First.flac"), tags = mapOf("title" to "First", "artist" to "Artist A", "album" to "Record", "track" to "1"))
        Fixtures.track(album.resolve("02 - Second.flac"), tags = mapOf("title" to "Second", "artist" to "Artist A", "album" to "Record", "track" to "2"))
        ctx.scanner.scan()
        ctx.users.create("alice", "alice-pw", isAdmin = true)
        ctx.users.create("bob", "bob-pw", isAdmin = false)
    }
    private val songIds = ctx.db.read { query("SELECT id FROM track ORDER BY track_no") { it.string("id") } }
    private val albumId = ctx.db.read { string("SELECT id FROM album")!! }

    private fun JsonObject.code(): Int? = (this["error"] as? JsonObject)?.get("code")?.jsonPrimitive?.int
    private fun JsonObject.status(): String = this["status"]!!.jsonPrimitive.content

    @Test
    fun authenticatesByTokenAndPasswordAndRejectsTheRest() = testApplication {
        application { dulcetModule(ctx) }
        val salt = "c0ffee"
        val token = Users.md5Hex("alice-pw$salt")
        val byToken = client.get("/rest/ping.view?u=alice&t=$token&s=$salt&v=1.16.1&c=t&f=json").bodyAsText()
        assertTrue("\"status\":\"ok\"" in byToken, byToken)
        assertEquals("ok", client.rest("ping", "alice", "alice-pw").status())
        val hex = "alice-pw".toByteArray().joinToString("") { "%02x".format(it) }
        assertEquals("ok", client.rest("ping", "alice", "enc:$hex").status())
        assertEquals(40, client.rest("ping", "alice", "wrong").code())
        assertEquals(40, client.rest("ping", "nobody", "x").code())
        assertEquals(40, client.get("/rest/ping?u=alice&t=$token&s=other&v=1&c=t&f=json").bodyAsText().let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject["subsonic-response"]!!.jsonObject.code() })
        val missing = kotlinx.serialization.json.Json.parseToJsonElement(client.get("/rest/ping?v=1&c=t&f=json").bodyAsText()).jsonObject["subsonic-response"]!!.jsonObject
        assertEquals(10, missing.code())
        assertEquals(42, client.rest("ping", "alice", "alice-pw", "apiKey" to "k").code())
        val extensions = client.get("/rest/getOpenSubsonicExtensions?f=json").bodyAsText()
        assertTrue("\"dulcetLibrary\"" in extensions && "\"status\":\"ok\"" in extensions, "extensions are open: $extensions")
        val ranges = client.rest("getOpenSubsonicExtensions", "alice", "alice-pw")["openSubsonicExtensions"]!!
            .jsonArray.single { it.jsonObject["name"]!!.jsonPrimitive.content == "dulcetMp3Ranges" }
        assertEquals("[1]", ranges.jsonObject["versions"].toString())
        val xml = client.get("/rest/ping?u=alice&p=wrong&v=1&c=t").bodyAsText()
        assertTrue(xml.startsWith("<?xml") && "code=\"40\"" in xml, xml)
        val unknown = client.get("/rest/noSuchMethod?u=alice&p=alice-pw&v=1&c=t")
        assertEquals(HttpStatusCode.NotFound, unknown.status)
    }

    @Test
    fun myLibraryIsPerUserAndHasAChangeClock() = testApplication {
        application { dulcetModule(ctx) }
        assertEquals(70, client.rest("addToDulcetLibrary", "alice", "alice-pw", "albumId" to "missing").code())
        assertEquals(10, client.rest("addToDulcetLibrary", "alice", "alice-pw").code())
        // The two successful adds reach a whole second, then removal advances one
        // millisecond. Seeding ahead of wall time also exercises monotonic changes
        // when the wall clock is behind the previously published library clock.
        val wholeSecond = (System.currentTimeMillis() / 1000 + 3600) * 1000
        val aliceId = ctx.users.find("alice")!!.id
        ctx.db.write {
            execute("INSERT INTO meta(key, value) VALUES (?, ?)", "library_changed:$aliceId", (wholeSecond - 2).toString())
        }
        assertEquals("ok", client.rest("addToDulcetLibrary", "alice", "alice-pw", "albumId" to albumId, "id" to songIds[0]).status())
        assertEquals("ok", client.rest("addToDulcetLibrary", "alice", "alice-pw", "albumId" to albumId).status(), "adding twice is harmless")
        val alice = client.rest("getDulcetLibrary", "alice", "alice-pw")["dulcetLibrary"]!!.jsonObject
        assertEquals(1, alice["albumCount"]!!.jsonPrimitive.int)
        assertEquals(1, alice["songCount"]!!.jsonPrimitive.int)
        assertEquals(albumId, alice["album"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        val firstClock = alice["changed"]!!.jsonPrimitive.content
        assertEquals(wholeSecond, java.time.Instant.parse(firstClock).toEpochMilli(), "fixture reaches the whole-second boundary")
        val bob = client.rest("getDulcetLibrary", "bob", "bob-pw")["dulcetLibrary"]!!.jsonObject
        assertEquals(0, bob["albumCount"]!!.jsonPrimitive.int)
        assertNull(bob["album"], "bob's library is his own")
        val albumForAlice = client.rest("getAlbum", "alice", "alice-pw", "id" to albumId)["album"]!!.jsonObject
        assertEquals(JsonPrimitive(true), albumForAlice["dulcetInLibrary"])
        assertNull(client.rest("getAlbum", "bob", "bob-pw", "id" to albumId)["album"]!!.jsonObject["dulcetInLibrary"])
        assertEquals("ok", client.rest("removeFromDulcetLibrary", "alice", "alice-pw", "albumId" to albumId).status())
        val after = client.rest("getDulcetLibrary", "alice", "alice-pw", "type" to "album")["dulcetLibrary"]!!.jsonObject
        assertEquals(0, after["albumCount"]!!.jsonPrimitive.int)
        assertEquals(wholeSecond + 1, java.time.Instant.parse(after["changed"]!!.jsonPrimitive.content).toEpochMilli(), "removal advances one millisecond despite earlier wall time")
        assertTrue(java.time.Instant.parse(after["changed"]!!.jsonPrimitive.content).isAfter(java.time.Instant.parse(firstClock)), "a removal moves the change clock")
        assertEquals("ok", client.rest("removeFromDulcetLibrary", "alice", "alice-pw", "id" to "gone-from-disk").status(), "removing an unknown id is not an error")
    }

    @Test
    fun starsRatingsPlaysAndPlaylistsArePerUser() = testApplication {
        application { dulcetModule(ctx) }
        client.rest("star", "alice", "alice-pw", "id" to songIds[0])
        client.rest("setRating", "alice", "alice-pw", "id" to albumId, "rating" to "4")
        client.rest("scrobble", "alice", "alice-pw", "id" to songIds[1])
        client.rest("scrobble", "alice", "alice-pw", "id" to songIds[1])
        assertEquals(1, client.rest("getStarred2", "alice", "alice-pw")["starred2"]!!.jsonObject["song"]!!.jsonArray.size)
        assertNull(client.rest("getStarred2", "bob", "bob-pw")["starred2"]!!.jsonObject["song"])
        val song = client.rest("getSong", "alice", "alice-pw", "id" to songIds[1])["song"]!!.jsonObject
        assertEquals(2, song["playCount"]!!.jsonPrimitive.int)
        assertEquals(0, client.rest("getSong", "bob", "bob-pw", "id" to songIds[1])["song"]!!.jsonObject["playCount"]!!.jsonPrimitive.int)
        assertEquals(4, client.rest("getAlbum", "alice", "alice-pw", "id" to albumId)["album"]!!.jsonObject["userRating"]!!.jsonPrimitive.int)
        assertEquals(1, client.rest("getAlbumList2", "alice", "alice-pw", "type" to "frequent")["albumList2"]!!.jsonObject["album"]!!.jsonArray.size)

        val created = client.rest("createPlaylist", "alice", "alice-pw", "name" to "Mine", "songId" to songIds[1])["playlist"]!!.jsonObject
        val playlistId = created["id"]!!.jsonPrimitive.content
        client.rest("updatePlaylist", "alice", "alice-pw", "playlistId" to playlistId, "songIdToAdd" to songIds[0])
        val entries = client.rest("getPlaylist", "alice", "alice-pw", "id" to playlistId)["playlist"]!!.jsonObject["entry"]!!.jsonArray
        assertEquals(listOf(songIds[1], songIds[0]), entries.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(70, client.rest("getPlaylist", "bob", "bob-pw", "id" to playlistId).code(), "a private playlist is invisible to others")
        assertEquals(50, client.rest("deletePlaylist", "bob", "bob-pw", "id" to playlistId).code())
    }

    @Test fun updatePlaylistDropsAnUnknownSongIdAndAppendsTheKnownOne() = testApplication {
        application { dulcetModule(ctx) }
        val created = client.rest("createPlaylist", "alice", "alice-pw", "name" to "Empty")["playlist"]!!.jsonObject
        val playlistId = created["id"]!!.jsonPrimitive.content
        val updated = client.rest(
            "updatePlaylist", "alice", "alice-pw",
            "playlistId" to playlistId,
            "songIdToAdd" to songIds[0],
            "songIdToAdd" to "does-not-exist",
        )
        assertEquals("ok", updated["status"]!!.jsonPrimitive.content)
        val playlist = client.rest("getPlaylist", "alice", "alice-pw", "id" to playlistId)["playlist"]!!.jsonObject
        assertEquals(1, playlist["songCount"]!!.jsonPrimitive.int)
        assertEquals(listOf(songIds[0]), playlist["entry"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })

        // Both createPlaylist paths drop unknown song ids the same way, and an unknown playlist stays 70.
        val createdWithUnknown = client.rest(
            "createPlaylist", "alice", "alice-pw",
            "name" to "WithUnknown",
            "songId" to songIds[1],
            "songId" to "does-not-exist",
        )
        assertEquals("ok", createdWithUnknown["status"]!!.jsonPrimitive.content)
        val createdPl = createdWithUnknown["playlist"]!!.jsonObject
        assertEquals(1, createdPl["songCount"]!!.jsonPrimitive.int)
        assertEquals(listOf(songIds[1]), createdPl["entry"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })

        val replaced = client.rest(
            "createPlaylist", "alice", "alice-pw",
            "playlistId" to playlistId,
            "songId" to songIds[1],
            "songId" to "does-not-exist",
        )
        assertEquals("ok", replaced["status"]!!.jsonPrimitive.content)
        val replacedPl = replaced["playlist"]!!.jsonObject
        assertEquals(1, replacedPl["songCount"]!!.jsonPrimitive.int)
        assertEquals(listOf(songIds[1]), replacedPl["entry"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })

        assertEquals(70, client.rest("updatePlaylist", "alice", "alice-pw", "playlistId" to "no-such-playlist", "songIdToAdd" to songIds[0]).code())
        assertEquals(70, client.rest("createPlaylist", "alice", "alice-pw", "playlistId" to "no-such-playlist", "songId" to songIds[0]).code())

        // Folder-scoped access: tracks outside the user's sources are dropped identically to unknown ids.
        val scoped = ctx.users.create("scoped", "scoped-pw", false)
        ctx.apiUsers.update(scoped.id, com.legitimateapps.dulcet.server.v1.j("sourceIds" to emptyList<String>()))
        val scopedCreated = client.rest("createPlaylist", "scoped", "scoped-pw", "name" to "Scoped", "songId" to songIds[0])
        assertEquals("ok", scopedCreated["status"]!!.jsonPrimitive.content)
        val scopedPl = scopedCreated["playlist"]!!.jsonObject
        assertEquals(0, scopedPl["songCount"]!!.jsonPrimitive.int)
        val scopedId = scopedPl["id"]!!.jsonPrimitive.content
        val scopedUpdated = client.rest("updatePlaylist", "scoped", "scoped-pw", "playlistId" to scopedId, "songIdToAdd" to songIds[0])
        assertEquals("ok", scopedUpdated["status"]!!.jsonPrimitive.content)
        assertEquals(0, client.rest("getPlaylist", "scoped", "scoped-pw", "id" to scopedId)["playlist"]!!.jsonObject["songCount"]!!.jsonPrimitive.int)
        // songCount and entries are both filtered by what the user can read, so check the stored rows:
        // the unreadable id must never have been written.
        assertEquals(emptyList(), rawPlaylistRows(scopedId), "an unreadable song id is never stored")
    }

    /** The stored `playlist_track` rows, in position order, with positions checked dense from 0. */
    private fun rawPlaylistRows(playlistId: String): List<String> = ctx.db.read {
        val rows = query("SELECT position, track_id FROM playlist_track WHERE playlist_id = ? ORDER BY position", playlistId) { it.int("position") to it.string("track_id") }
        assertEquals(rows.indices.toList(), rows.map { it.first }, "positions are dense from 0")
        rows.map { it.second }
    }

    /** Stores [trackIds] as the playlist's rows as they would be after a rescan left some unmatched. */
    private fun storeRawPlaylistRows(playlistId: String, trackIds: List<String>) = ctx.db.write {
        execute("DELETE FROM playlist_track WHERE playlist_id = ?", playlistId)
        trackIds.forEachIndexed { index, trackId -> execute("INSERT INTO playlist_track VALUES (?,?,?)", playlistId, index, trackId) }
    }

    private suspend fun io.ktor.client.HttpClient.visibleEntries(user: String, password: String, playlistId: String): List<String> =
        (rest("getPlaylist", user, password, "id" to playlistId)["playlist"]!!.jsonObject["entry"] as? JsonArray)
            .orEmpty().map { it.jsonObject["id"]!!.jsonPrimitive.content }

    @Test fun songIndexToRemoveCountsOnlyTheEntriesGetPlaylistShowed() = testApplication {
        application { dulcetModule(ctx) }
        val (first, second) = songIds
        val playlistId = client.rest("createPlaylist", "alice", "alice-pw", "name" to "Gap")["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        // A rescan gave a file a new id: its old row stays, hidden from getPlaylist, between two visible entries.
        storeRawPlaylistRows(playlistId, listOf(first, "orphaned-by-rescan", second))
        assertEquals(listOf(first, second), client.visibleEntries("alice", "alice-pw", playlistId))
        val journalBefore = ctx.db.read { long("SELECT COUNT(*) FROM api_journal WHERE id = ?", playlistId) }

        // The person removes the second song they see: visible index 1.
        assertEquals("ok", client.rest("updatePlaylist", "alice", "alice-pw", "playlistId" to playlistId, "songIndexToRemove" to "1").status())

        assertEquals(listOf(first), client.visibleEntries("alice", "alice-pw", playlistId), "exactly the song the person removed went")
        assertEquals(listOf(first, "orphaned-by-rescan"), rawPlaylistRows(playlistId), "the hidden row survives in place")
        assertTrue(ctx.db.read { long("SELECT COUNT(*) FROM api_journal WHERE id = ?", playlistId) } > journalBefore, "the API journal still records the edit")

        // An append keeps the hidden row where it was too.
        client.rest("updatePlaylist", "alice", "alice-pw", "playlistId" to playlistId, "songIdToAdd" to second)
        assertEquals(listOf(first, "orphaned-by-rescan", second), rawPlaylistRows(playlistId))
        // Removing visible index 0 with a hidden row after it removes the first visible song only.
        client.rest("updatePlaylist", "alice", "alice-pw", "playlistId" to playlistId, "songIndexToRemove" to "0")
        assertEquals(listOf("orphaned-by-rescan", second), rawPlaylistRows(playlistId))
    }

    @Test fun aWholeListReplaceKeepsHiddenRowsInPlace() = testApplication {
        application { dulcetModule(ctx) }
        val (first, second) = songIds
        val playlistId = client.rest("createPlaylist", "alice", "alice-pw", "name" to "Replace")["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        storeRawPlaylistRows(playlistId, listOf("gone-at-start", first, "gone-after-first", "gone-after-first-2", second, first, "gone-after-second-first"))

        // The person reorders to [second, first, first] and adds an id the server doesn't have.
        val replaced = client.rest(
            "createPlaylist", "alice", "alice-pw", "playlistId" to playlistId,
            "songId" to second, "songId" to first, "songId" to "does-not-exist", "songId" to first,
        )
        assertEquals("ok", replaced.status())
        assertEquals(listOf(second, first, first), replaced["playlist"]!!.jsonObject["entry"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        // Each hidden row follows the visible entry it followed before, matched by id and occurrence;
        // one with no visible entry before it goes first. The unknown id is dropped, not stored.
        assertEquals(
            listOf("gone-at-start", second, first, "gone-after-first", "gone-after-first-2", first, "gone-after-second-first"),
            rawPlaylistRows(playlistId),
        )

        // When the entry a hidden row followed is removed, it follows the nearest earlier one that survives.
        client.rest("createPlaylist", "alice", "alice-pw", "playlistId" to playlistId, "songId" to first)
        assertEquals(listOf("gone-at-start", first, "gone-after-first", "gone-after-first-2", "gone-after-second-first"), rawPlaylistRows(playlistId))

        // A replace whose every id is dropped empties what the person sees and keeps every hidden row.
        client.rest("createPlaylist", "alice", "alice-pw", "playlistId" to playlistId, "songId" to "does-not-exist")
        assertEquals(listOf("gone-at-start", "gone-after-first", "gone-after-first-2", "gone-after-second-first"), rawPlaylistRows(playlistId))
        assertEquals(emptyList(), client.visibleEntries("alice", "alice-pw", playlistId))

        // Swapping visible entries moves each hidden row with the entry it followed.
        storeRawPlaylistRows(playlistId, listOf(first, "h1", second, "h2"))
        client.rest("createPlaylist", "alice", "alice-pw", "playlistId" to playlistId, "songId" to second, "songId" to first)
        assertEquals(listOf(second, "h2", first, "h1"), rawPlaylistRows(playlistId))
    }

    @Test fun rowsHiddenByFolderScopeSurviveTheOwnersEdits() = testApplication {
        application { dulcetModule(ctx) }
        val (first, second) = songIds
        val scoped = ctx.users.create("narrowed", "narrowed-pw", false)
        val playlistId = client.rest("createPlaylist", "narrowed", "narrowed-pw", "name" to "Before", "songId" to first, "songId" to second)["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(listOf(first, second), rawPlaylistRows(playlistId))
        // The owner's sources narrow: both songs are now hidden from them, but still in the catalog.
        ctx.apiUsers.update(scoped.id, com.legitimateapps.dulcet.server.v1.j("sourceIds" to emptyList<String>()))
        assertEquals(emptyList(), client.visibleEntries("narrowed", "narrowed-pw", playlistId))

        client.rest("updatePlaylist", "narrowed", "narrowed-pw", "playlistId" to playlistId, "songIndexToRemove" to "0")
        client.rest("createPlaylist", "narrowed", "narrowed-pw", "playlistId" to playlistId, "songId" to first)
        assertEquals(listOf(first, second), rawPlaylistRows(playlistId), "rows the owner can't read are neither removed nor replaced")
    }

    @Test fun adminCanReadButCannotEditAnotherUsersPlaylist() = testApplication {
        application { dulcetModule(ctx) }
        val pl = client.rest("createPlaylist", "bob", "bob-pw", "name" to "Bob", "songId" to songIds[0])["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(JsonPrimitive(true), client.rest("getPlaylist", "alice", "alice-pw", "id" to pl)["playlist"]!!.jsonObject["readonly"])
        assertEquals(50, client.rest("updatePlaylist", "alice", "alice-pw", "playlistId" to pl, "name" to "Erased").code())
        assertEquals(50, client.rest("deletePlaylist", "alice", "alice-pw", "id" to pl).code())
        assertEquals("Bob", client.rest("getPlaylist", "bob", "bob-pw", "id" to pl)["playlist"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test fun playlistArtUsesTheSameVisibilityAsPlaylistContents() = testApplication {
        application { dulcetModule(ctx) }
        val pl = client.rest("createPlaylist", "bob", "bob-pw", "name" to "Bob", "songId" to songIds[0])["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        ctx.users.create("charlie", "pw", false)
        for (artId in listOf(pl, "pl-$pl")) {
            val body = client.get("/rest/getCoverArt?u=charlie&p=pw&v=1&c=t&f=json&id=$artId").bodyAsText()
            assertTrue("\"code\":70" in body, body)
        }
        for ((user, pw) in listOf("alice" to "alice-pw", "bob" to "bob-pw")) {
            val bytes = client.get("/rest/getCoverArt?u=$user&p=$pw&v=1&c=t&id=pl-$pl").bodyAsBytes()
            assertEquals(0x89.toByte(), bytes[0])
        }
        client.rest("updatePlaylist", "bob", "bob-pw", "playlistId" to pl, "public" to "true")
        assertEquals(HttpStatusCode.OK, client.get("/rest/getCoverArt?u=charlie&p=pw&v=1&c=t&id=pl-$pl").status)
    }

    @Test
    fun streamServesRangesAndEnvelopesErrors() = testApplication {
        application { dulcetModule(ctx) }
        val auth = "u=alice&p=alice-pw&v=1.16.1&c=t"
        val size = Files.size(ctx.config.musicFolder.resolve("A/Record/01 - First.flac"))
        val whole = client.get("/rest/stream?$auth&id=${songIds[0]}")
        assertEquals(HttpStatusCode.OK, whole.status)
        assertEquals(size.toInt(), whole.bodyAsBytes().size)
        assertEquals("bytes", whole.headers["Accept-Ranges"])
        val part = client.get("/rest/stream?$auth&id=${songIds[0]}") { header("Range", "bytes=4-9") }
        assertEquals(HttpStatusCode.PartialContent, part.status)
        assertEquals("bytes 4-9/$size", part.headers["Content-Range"])
        assertEquals(6, part.bodyAsBytes().size)
        val beyond = client.get("/rest/stream?$auth&id=${songIds[0]}") { header("Range", "bytes=${size + 10}-") }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, beyond.status)
        val missing = client.get("/rest/stream?$auth&id=nope&f=json").bodyAsText()
        assertTrue("\"code\":70" in missing, missing)
        val transcoded = client.get("/rest/stream?$auth&id=${songIds[0]}&format=mp3&maxBitRate=96")
        assertEquals("audio/mpeg", transcoded.headers["Content-Type"])
        val bytes = transcoded.bodyAsBytes()
        assertTrue(bytes.size > 100 && (bytes[0] == 'I'.code.toByte() || bytes[0] == 0xFF.toByte()), "an MP3 stream")
        val art = client.get("/rest/getCoverArt?$auth&id=al-$albumId&size=64")
        assertEquals(HttpStatusCode.OK, art.status)
        assertTrue(art.headers["Content-Type"]!!.startsWith("image/"), "an album without art gets a placeholder image")
    }

    @Test
    fun anOriginalFileNamesItsVersion() = testApplication {
        application { dulcetModule(ctx) }
        val auth = "u=alice&p=alice-pw&v=1.16.1&c=t&id=${songIds[0]}"
        val url = "/rest/stream?$auth"
        val file = ctx.config.musicFolder.resolve("A/Record/01 - First.flac")
        val head = client.get(url) { header("Range", "bytes=0-3") }
        val tag = assertNotNull(head.headers["ETag"])
        assertTrue(tag.startsWith("\"") && tag.endsWith("\""), "a strong tag: $tag")
        for (request in listOf(url, "$url&format=raw", "/rest/download?$auth")) assertEquals(tag, client.get(request).headers["ETag"])
        val tail = client.get(url) { header("Range", "bytes=4-9"); header("If-Range", tag) }
        assertEquals(HttpStatusCode.PartialContent, tail.status)
        assertEquals(tag, tail.headers["ETag"])
        assertNotEquals(tag, client.get("/rest/stream?${auth.replace(songIds[0], songIds[1])}").headers["ETag"])

        // The same length and the same modification time: only the change time tells.
        val modified = Files.getLastModifiedTime(file)
        val other = Files.readAllBytes(file).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        Files.write(file, other)
        Files.setLastModifiedTime(file, modified)
        assertNotEquals(tag, client.get(url) { header("Range", "bytes=4-9") }.headers["ETag"])
        val stale = client.get(url) { header("Range", "bytes=4-9"); header("If-Range", tag) }
        assertEquals(HttpStatusCode.OK, stale.status)
        assertContentEquals(other, stale.bodyAsBytes())
    }

    @Test
    fun busyPreloadsHaveNoMediaHeadersAndCannotStealTheOpeningSlot() = testApplication {
        application { dulcetModule(ctx) }
        val url = "/rest/stream?u=alice&p=alice-pw&v=1.16.1&c=t&id=${songIds[0]}&format=mp3&maxBitRate=256"
        val source = ctx.config.dataFolder.resolve("long.flac")
        Fixtures.track(source, seconds = 120.0)
        // Do not drain stdout. A full pipe holds each process in its slot.
        val live = mutableListOf<Process>()
        try {
            repeat(3) { live += ctx.transcoder.mp3Block(source, 320, 0, 5000, foreground = false) }
            for (purpose in listOf("Purpose", "Sec-Purpose")) {
                val busy = client.get(url) { header(purpose, "prefetch"); header("Range", "bytes=0-1") }
                assertEquals(HttpStatusCode.TooManyRequests, busy.status)
                assertEquals("1", busy.headers["Retry-After"])
                for (key in listOf("ETag", "Accept-Ranges", "Content-Range")) assertNull(busy.headers[key])
            }
            assertEquals(HttpStatusCode.PartialContent, client.get(url) { header("Range", "bytes=100-101") }.status)
            assertEquals(HttpStatusCode.PartialContent, client.get(url) { header("Range", "bytes=0-1") }.status)
        } finally {
            live.forEach { it.destroyForcibly(); it.waitFor() }
        }
    }

    @Test
    fun mp3RangesAndFullResponsesHaveOneExactRepresentation() = testApplication {
        application { dulcetModule(ctx) }
        val args = "u=alice&p=alice-pw&v=1.16.1&c=t&id=${songIds[0]}"
        val url = "/rest/stream?$args&format=mp3&maxBitRate=256"
        val prefix = client.get(url) { header("Range", "bytes=0-1") }
        val tag = assertNotNull(prefix.headers["ETag"])
        assertEquals(HttpStatusCode.PartialContent, prefix.status)
        val whole = client.get(url)
        val bytes = whole.bodyAsBytes()
        assertEquals(HttpStatusCode.OK, whole.status)
        assertEquals(tag, whole.headers["ETag"])
        assertEquals(bytes.size.toString(), whole.headers["Content-Length"])
        assertEquals("bytes 0-1/${bytes.size}", prefix.headers["Content-Range"])
        assertContentEquals(bytes.copyOf(2), prefix.bodyAsBytes())
        val tail = client.get(url) { header("Range", "bytes=-1031"); header("If-Range", tag) }
        assertEquals(tag, tail.headers["ETag"])
        assertContentEquals(bytes.takeLast(1031).toByteArray(), tail.bodyAsBytes())
        val stale = client.get(url) { header("Range", "bytes=5-7"); header("If-Range", "\"stale\"") }
        assertEquals(HttpStatusCode.OK, stale.status)
        assertContentEquals(bytes, stale.bodyAsBytes())
        val beyond = client.get(url) { header("Range", "bytes=${bytes.size}-") }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, beyond.status)
        assertEquals("bytes */${bytes.size}", beyond.headers["Content-Range"])
        assertNull(client.get("$url&timeOffset=1").headers["ETag"])
        assertContentEquals(client.get("/rest/stream?$args").bodyAsBytes(), client.get("/rest/download?$args").bodyAsBytes())
    }

    @Test
    fun parsesRanges() {
        assertEquals(0L..99L, parseRange("bytes=0-99", 1000))
        assertEquals(900L..999L, parseRange("bytes=900-", 1000))
        assertEquals(990L..999L, parseRange("bytes=-10", 1000))
        assertEquals(500L..999L, parseRange("bytes=500-5000", 1000))
        assertEquals(-1L..-1L, parseRange("bytes=1000-", 1000))
        assertNull(parseRange("bytes=0-1,5-6", 1000))
        assertNull(parseRange("items=0-1", 1000))
        assertFalse(parseRange("bytes=5-1", 1000) != null)
    }

    @Test
    fun dulcetLibraryShowsSettingSurvivesRestartIsPerUserAndMovesTheClock() {
        val root = createTempDirectory("dulcet-library-shows")
        val config = Config(
            musicFolder = root.resolve("music").also(Files::createDirectories),
            dataFolder = root.resolve("data").also(Files::createDirectories),
            discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings(enabled = false),
            port = 0, bind = "127.0.0.1", ffmpeg = Fixtures.ffmpeg, ffprobe = Fixtures.ffprobe, lrclibUrl = null, scanOnStart = false,
        )
        fun openContext() = ServerContext(config, com.legitimateapps.dulcet.server.db.Db.open(config.dataFolder.resolve("dulcet.db")))
        val firstCtx = openContext().also { c ->
            val album = c.config.musicFolder.resolve("A/Record")
            Fixtures.track(album.resolve("01 - First.flac"), tags = mapOf("title" to "First", "artist" to "Artist A", "album" to "Record", "track" to "1"))
            Fixtures.track(album.resolve("02 - Second.flac"), tags = mapOf("title" to "Second", "artist" to "Artist A", "album" to "Record", "track" to "2"))
            c.scanner.scan()
            c.users.create("alice", "alice-pw", isAdmin = true)
            c.users.create("bob", "bob-pw", isAdmin = false)
        }
        val firstSong = firstCtx.db.read { query("SELECT id FROM track ORDER BY track_no") { it.string("id") } }.first()
        val firstAlbum = firstCtx.db.read { string("SELECT id FROM album")!! }

        try {
            testApplication {
                application { dulcetModule(firstCtx) }
                val ext = client.rest("getOpenSubsonicExtensions", "alice", "alice-pw")["openSubsonicExtensions"]!!
                    .jsonArray.single { it.jsonObject["name"]!!.jsonPrimitive.content == "dulcetLibrary" }
                assertEquals("[1,2]", ext.jsonObject["versions"].toString())

                // Default is "added" for both users.
                assertEquals("added", client.rest("getDulcetLibrary", "alice", "alice-pw")["dulcetLibrary"]!!.jsonObject["shows"]?.jsonPrimitive?.content)
                assertEquals("added", client.rest("getDulcetLibrary", "bob", "bob-pw")["dulcetLibrary"]!!.jsonObject["shows"]?.jsonPrimitive?.content)

                // Missing -> 10, any other value -> 0.
                assertEquals(10, client.rest("setDulcetLibraryShows", "alice", "alice-pw").code())
                assertEquals(0, client.rest("setDulcetLibraryShows", "alice", "alice-pw", "shows" to "all").code())
                assertEquals(0, client.rest("setDulcetLibraryShows", "alice", "alice-pw", "shows" to "Added").code())

                // Alice adds one song; setting shows=everything moves the clock without adding library_item rows or changing counts/flags.
                assertEquals("ok", client.rest("addToDulcetLibrary", "alice", "alice-pw", "id" to firstSong).status())
                val before = client.rest("getDulcetLibrary", "alice", "alice-pw")["dulcetLibrary"]!!.jsonObject
                val clockBefore = before["changed"]!!.jsonPrimitive.content
                assertEquals("ok", client.rest("setDulcetLibraryShows", "alice", "alice-pw", "shows" to "everything", "username" to "bob").status())

                val after = client.rest("getDulcetLibrary", "alice", "alice-pw")["dulcetLibrary"]!!.jsonObject
                assertEquals("everything", after["shows"]?.jsonPrimitive?.content)
                val clockAfter = after["changed"]!!.jsonPrimitive.content
                assertTrue(java.time.Instant.parse(clockAfter).isAfter(java.time.Instant.parse(clockBefore)), "changing shows must move the library clock")
                assertEquals(0, after["albumCount"]!!.jsonPrimitive.int)
                assertEquals(1, after["songCount"]!!.jsonPrimitive.int)
                assertEquals(listOf(firstSong), after["song"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
                assertEquals(1L, firstCtx.db.read { long("SELECT COUNT(*) FROM library_item") })
                assertNull(client.rest("getAlbum", "alice", "alice-pw", "id" to firstAlbum)["album"]!!.jsonObject["dulcetInLibrary"])
                assertEquals(JsonPrimitive(true), client.rest("getSong", "alice", "alice-pw", "id" to firstSong)["song"]!!.jsonObject["dulcetInLibrary"])

                // Bob is unaffected and cannot learn Alice's setting from any REST endpoint.
                val bobLib = client.rest("getDulcetLibrary", "bob", "bob-pw")["dulcetLibrary"]!!.jsonObject
                assertEquals("added", bobLib["shows"]?.jsonPrimitive?.content)
                assertNull(bobLib["changed"])
                assertNull(client.rest("getUser", "bob", "bob-pw", "username" to "bob")["user"]!!.jsonObject["shows"])
            }
        } finally {
            firstCtx.close()
            firstCtx.db.close()
        }

        // Restart the server against the same data folder: per-user setting and added items survive.
        val restartedCtx = openContext()
        try {
            testApplication {
                application { dulcetModule(restartedCtx) }
                val alice = client.rest("getDulcetLibrary", "alice", "alice-pw")["dulcetLibrary"]!!.jsonObject
                assertEquals("everything", alice["shows"]?.jsonPrimitive?.content)
                assertEquals(1, alice["songCount"]!!.jsonPrimitive.int)
                val clockRestarted = alice["changed"]!!.jsonPrimitive.content

                val bob = client.rest("getDulcetLibrary", "bob", "bob-pw")["dulcetLibrary"]!!.jsonObject
                assertEquals("added", bob["shows"]?.jsonPrimitive?.content)

                // Switching back to "added" moves the clock again and keeps what Alice added.
                assertEquals("ok", client.rest("setDulcetLibraryShows", "alice", "alice-pw", "shows" to "added").status())
                val back = client.rest("getDulcetLibrary", "alice", "alice-pw")["dulcetLibrary"]!!.jsonObject
                assertEquals("added", back["shows"]?.jsonPrimitive?.content)
                assertEquals(1, back["songCount"]!!.jsonPrimitive.int)
                assertTrue(java.time.Instant.parse(back["changed"]!!.jsonPrimitive.content).isAfter(java.time.Instant.parse(clockRestarted)))
            }
        } finally {
            restartedCtx.close()
            restartedCtx.db.close()
        }
    }
}
