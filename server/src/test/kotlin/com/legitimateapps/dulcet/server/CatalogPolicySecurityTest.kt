package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.v1.j
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class CatalogPolicySecurityTest {
    private fun fixture(): ServerContext {
        val ctx=Fixtures.context(createTempDirectory("dulcet-policy-projections"))
        Fixtures.track(ctx.config.musicFolder.resolve("visible/song.flac"),tags=mapOf("title" to "Visible", "album" to "Shared", "artist" to "Artist", "genre" to "Public", "disc" to "1"))
        Fixtures.track(ctx.config.musicFolder.resolve("hidden/song.flac"),tags=mapOf("title" to "Secret", "album" to "Shared", "artist" to "Artist", "genre" to "SecretGenre", "disc" to "2"))
        Fixtures.track(ctx.config.musicFolder.resolve("hidden/other.flac"),tags=mapOf("title" to "Other Secret", "album" to "Hidden Album", "artist" to "Artist"))
        ctx.scanner.scan()
        ctx.db.write { execute("INSERT INTO music_folder VALUES(2,'Hidden','hidden')"); execute("UPDATE track SET folder_id=2 WHERE path LIKE 'hidden/%'") }
        val user=ctx.users.create("reader","reader-password",false)
        ctx.apiUsers.update(user.id,j("sourceIds" to listOf("1")))
        return ctx
    }

    @Test fun mixedSourceCatalogProjectsOnlyVisibleTracksInBothProtocols() = testApplication {
        val ctx=fixture(); val user=ctx.users.find("reader")!!
        val album=ctx.db.read { string("SELECT id FROM album WHERE name='Shared'")!! }
        val artist=ctx.db.read { string("SELECT id FROM artist WHERE name='Artist'")!! }
        val token=ctx.apiAuth.bootstrapPersonal(user,setOf("catalog:read"))
        application { dulcetModule(ctx) }
        val legacy=client.rest("getAlbum",user.name,"reader-password","id" to album)["album"]!!.jsonObject
        assertEquals(1,legacy["songCount"]!!.jsonPrimitive.int)
        assertFalse(legacy.toString().contains("SecretGenre"))
        assertEquals(1,client.rest("getArtist",user.name,"reader-password","id" to artist)["artist"]!!.jsonObject["albumCount"]!!.jsonPrimitive.int)
        val apiAlbum=Json.parseToJsonElement(client.get("/dulcet/v1/albums/$album") { bearerAuth(token) }.bodyAsText()).jsonObject
        assertEquals(1,apiAlbum["trackCount"]!!.jsonPrimitive.int)
        assertEquals(1,apiAlbum["discCount"]!!.jsonPrimitive.int)
        assertFalse(apiAlbum.toString().contains("SecretGenre"))
        val apiArtist=Json.parseToJsonElement(client.get("/dulcet/v1/artists/$artist") { bearerAuth(token) }.bodyAsText()).jsonObject
        assertEquals(1,apiArtist["albumCount"]!!.jsonPrimitive.int)
        assertEquals(1,apiArtist["trackCount"]!!.jsonPrimitive.int)
        ctx.db.close()
    }

    @Test fun albumArtworkCannotResolveThroughAHiddenSource() = testApplication {
        val ctx=fixture()
        Fixtures.jpeg(ctx.config.musicFolder.resolve("hidden/cover.jpg"))
        val album=ctx.db.read { string("SELECT id FROM album WHERE name='Shared'")!! }
        ctx.db.write { execute("UPDATE album SET folder_art='hidden/cover.jpg',art_track_id=(SELECT id FROM track WHERE title='Secret') WHERE id=?",album) }
        application { dulcetModule(ctx) }
        val response=client.get("/rest/getCoverArt?u=reader&p=reader-password&v=1.16.1&c=test&id=al-$album")
        assertEquals(ContentType.Image.PNG,response.contentType())
        ctx.db.close()
    }

    @Test fun legacyNowPlayingHonorsSharingAndOptInForOtherUsers() = testApplication {
        val ctx=fixture(); val owner=ctx.users.find("reader")!!
        val viewer=ctx.users.create("viewer","viewer-password",false)
        val track=ctx.db.read { string("SELECT id FROM track WHERE title='Visible'")!! }
        ctx.db.write { execute("INSERT INTO now_playing VALUES(?,?,?,?)",owner.id,"player",track,System.currentTimeMillis()) }
        application { dulcetModule(ctx) }
        suspend fun entries()=client.rest("getNowPlaying",viewer.name,"viewer-password")["nowPlaying"]!!.jsonObject["entry"] as? JsonArray ?: JsonArray(emptyList())
        assertTrue(entries().isEmpty(),"Private now-playing must not be exposed through /rest")
        ctx.db.write { execute("INSERT OR REPLACE INTO api_profile(user_id,settings) VALUES(?,?)",owner.id,j("shareNowPlaying" to true).toString()) }
        assertEquals(1,entries().size)
        ctx.apiUsers.update(owner.id,j("permissions" to j("share" to false)))
        assertTrue(entries().isEmpty())
        val own=client.rest("getNowPlaying",owner.name,"reader-password")["nowPlaying"]!!.jsonObject["entry"]!!.jsonArray
        assertEquals(1,own.size)
        ctx.db.close()
    }

    @Test fun singleFolderAccountCannotMutateFilterOrFetchHiddenPlaylistArtwork() = testApplication {
        val ctx=fixture(); val reader=ctx.users.find("reader")!!
        val admin=ctx.users.create("admin","admin-password",true)
        Fixtures.jpeg(ctx.config.musicFolder.resolve("hidden/cover.jpg"))
        val hiddenTrack=ctx.db.read { string("SELECT id FROM track WHERE title='Secret'")!! }
        val hiddenAlbum=ctx.db.read { string("SELECT id FROM album WHERE name='Hidden Album'")!! }
        val sharedAlbum=ctx.db.read { string("SELECT id FROM album WHERE name='Shared'")!! }
        val secretGenre=ctx.db.read { string("SELECT id FROM api_group_identity WHERE type='genre' AND key='SecretGenre'")!! }
        ctx.db.write {
            execute("UPDATE album SET folder_art='hidden/cover.jpg' WHERE id=?",sharedAlbum)
            // Previously saved before folder access was narrowed: must stay removable.
            execute("INSERT INTO annotation(user_id,item_type,item_id,starred,rating) VALUES(?,'song',?,1000,4)",reader.id,hiddenTrack)
            execute("INSERT INTO library_item(user_id,item_type,item_id,added) VALUES(?,'song',?,1000)",reader.id,hiddenTrack)
            execute("INSERT INTO playlist(id,owner_id,name,public,created,changed) VALUES('mix-of-two',?,'Mix',1,1000,1000)",admin.id)
            execute("INSERT INTO playlist_track(playlist_id,position,track_id) VALUES('mix-of-two',0,?)",hiddenTrack)
        }
        val readerToken=ctx.apiAuth.bootstrapPersonal(reader,setOf("catalog:read","user:read","user:write","user:delete","plays:write"))
        val adminToken=ctx.apiAuth.bootstrapPersonal(admin,setOf("catalog:read","user:read","plays:write"))
        application { dulcetModule(ctx) }

        // Filters by source and genre must ignore tracks in hidden folders.
        assertTrue(Json.parseToJsonElement(client.get("/dulcet/v1/albums?sourceId=2") { bearerAuth(readerToken) }.bodyAsText()).jsonObject["items"]!!.jsonArray.isEmpty())
        assertTrue(Json.parseToJsonElement(client.get("/dulcet/v1/albums?genreId=$secretGenre") { bearerAuth(readerToken) }.bodyAsText()).jsonObject["items"]!!.jsonArray.isEmpty())
        assertTrue((client.rest("getAlbumList2",reader.name,"reader-password","type" to "byGenre","genre" to "SecretGenre")["albumList2"]!!.jsonObject["album"] as? JsonArray).orEmpty().isEmpty())

        // Changing hidden items is refused; taking away what the user already had stays allowed.
        assertEquals(404,client.put("/dulcet/v1/me/favorites/$hiddenAlbum") { bearerAuth(readerToken) }.status.value)
        assertEquals(404,client.put("/dulcet/v1/me/library/$hiddenAlbum") { bearerAuth(readerToken) }.status.value)
        assertEquals(404,client.put("/dulcet/v1/me/ratings/$hiddenAlbum") { bearerAuth(readerToken); contentType(ContentType.Application.Json); setBody("""{"rating":8}""") }.status.value)
        assertEquals(404,client.put("/dulcet/v1/me/now-playing") { bearerAuth(readerToken); contentType(ContentType.Application.Json); setBody("""{"deviceId":"d1","trackId":"$hiddenTrack","state":"playing","positionMs":0}""") }.status.value)
        val playStatus=Json.parseToJsonElement(client.post("/dulcet/v1/me/plays") { bearerAuth(readerToken); contentType(ContentType.Application.Json); setBody("""{"plays":[{"id":"11111111-1111-4111-8111-111111111111","trackId":"$hiddenTrack","startedAt":"2026-01-01T00:00:00Z","listenedMs":30000}]}""") }.bodyAsText()).jsonObject["results"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content
        assertEquals("unknownTrack",playStatus)
        assertEquals(204,client.delete("/dulcet/v1/me/favorites/$hiddenTrack") { bearerAuth(readerToken) }.status.value)
        assertEquals(204,client.delete("/dulcet/v1/me/ratings/$hiddenTrack") { bearerAuth(readerToken) }.status.value)
        assertEquals(204,client.delete("/dulcet/v1/me/library/$hiddenTrack") { bearerAuth(readerToken) }.status.value)
        assertEquals(0L,ctx.db.read { long("SELECT COUNT(*) FROM library_item WHERE user_id=? AND item_id=?",reader.id,hiddenTrack) })

        // Playlist artwork generated from a hidden folder's cover stays unreadable to the restricted account.
        val adminPlaylist=Json.parseToJsonElement(client.get("/dulcet/v1/playlists/mix-of-two") { bearerAuth(adminToken) }.bodyAsText()).jsonObject
        val artId=adminPlaylist["artwork"]!!.jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(200,client.get("/dulcet/v1/artwork/$artId") { bearerAuth(adminToken) }.status.value)
        assertEquals(404,client.get("/dulcet/v1/artwork/$artId") { bearerAuth(readerToken) }.status.value)

        // Restricted accounts do not see hidden tracks in v1 now-playing, SSE, or MCP tools, and mixed playlists show the rest.
        val visibleTrack=ctx.db.read { string("SELECT id FROM track WHERE title='Visible'")!! }
        ctx.db.write {
            execute("INSERT OR REPLACE INTO api_profile(user_id,settings) VALUES(?,?)",admin.id,j("shareNowPlaying" to true).toString())
            execute("INSERT INTO playlist_track(playlist_id,position,track_id) VALUES('mix-of-two',1,?)",visibleTrack)
            execute("INSERT INTO api_play(user_id,id,track_id,started_at,payload,recorded_at) VALUES(?,'p1',?,1000,?,1000)",reader.id,hiddenTrack,j("id" to "p1","trackId" to hiddenTrack,"startedAt" to "2026-01-01T00:00:00Z","listenedMs" to 30000).toString())
        }
        assertEquals(200,client.put("/dulcet/v1/me/now-playing") { bearerAuth(adminToken); contentType(ContentType.Application.Json); setBody("""{"deviceId":"d1","trackId":"$hiddenTrack","state":"playing","positionMs":0}""") }.status.value)
        assertTrue(Json.parseToJsonElement(client.get("/dulcet/v1/now-playing") { bearerAuth(readerToken) }.bodyAsText()).jsonObject["items"]!!.jsonArray.isEmpty())
        val readerPrincipal=ctx.apiAuth.authenticate("Bearer $readerToken")!!
        assertFalse(ctx.apiEvents.canReadNowPlaying(readerPrincipal,j("userId" to admin.id,"trackId" to hiddenTrack)))
        assertTrue(ctx.apiUserData.mcp(readerPrincipal,"get_now_playing",j())["items"]!!.jsonArray.isEmpty())
        assertEquals(listOf(visibleTrack),ctx.apiUserData.mcp(readerPrincipal,"get_playlist",j("id" to "mix-of-two"))["entries"]!!.jsonArray.map { it.jsonObject["track"]!!.jsonObject["id"]!!.jsonPrimitive.content })
        assertTrue(ctx.apiUserData.mcp(readerPrincipal,"get_listening_stats",j("period" to "all"))["topArtists"]!!.jsonArray.isEmpty())
        ctx.db.close()
    }
}
