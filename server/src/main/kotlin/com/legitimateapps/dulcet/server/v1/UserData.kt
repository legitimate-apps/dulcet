package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.auth.PasswordVault
import com.legitimateapps.dulcet.server.auth.PlaylistAction
import com.legitimateapps.dulcet.server.auth.PlaylistAnswer
import com.legitimateapps.dulcet.server.api.markLibraryChanged
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.media.RequestFiles
import io.ktor.http.ContentType
import io.ktor.server.application.*
import io.ktor.server.response.respondOutputStream
import java.io.BufferedWriter
import java.nio.file.Files
import io.ktor.server.routing.*
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import java.util.UUID
import java.util.Base64
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 2000-01-01. A client whose clock says earlier has none. */
private const val EARLIEST_PLAY = 946_684_800_000L

/** User data stays in the OpenSubsonic tables; these tables retain the extra v1 semantics. */
class ApiUserData(private val ctx: ServerContext) {
    private val db = ctx.db
    private val cursorKey = PasswordVault.keyFromDataFolder(ctx.config.dataFolder)
    init {
        db.write {
            execute("CREATE TABLE IF NOT EXISTS api_state_clock(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,item_id TEXT NOT NULL,field TEXT NOT NULL,at INTEGER NOT NULL,PRIMARY KEY(user_id,item_id,field))")
            execute("CREATE TABLE IF NOT EXISTS api_state_mutation(user_id TEXT NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(user_id,item_id))")
            // Legacy incremental reads need receipt time even when an offline API action is old.
            execute("CREATE TABLE IF NOT EXISTS api_library_receipt(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,item_id TEXT NOT NULL,at INTEGER NOT NULL,PRIMARY KEY(user_id,item_id))")
            val wall="CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)"
            for((column,field) in listOf("starred" to "favorite","rating" to "rating")) {
                execute("CREATE TRIGGER IF NOT EXISTS api_clock_annotation_$field AFTER UPDATE OF $column ON annotation WHEN NOT EXISTS(SELECT 1 FROM api_state_mutation WHERE user_id=NEW.user_id AND item_id=NEW.item_id) BEGIN INSERT INTO api_state_clock VALUES(NEW.user_id,NEW.item_id,'$field',$wall) ON CONFLICT(user_id,item_id,field) DO UPDATE SET at=excluded.at; END")
                execute("CREATE TRIGGER IF NOT EXISTS api_clock_annotation_insert_$field AFTER INSERT ON annotation WHEN NEW.$column ${if(column=="starred") "IS NOT NULL" else ">0"} AND NOT EXISTS(SELECT 1 FROM api_state_mutation WHERE user_id=NEW.user_id AND item_id=NEW.item_id) BEGIN INSERT INTO api_state_clock VALUES(NEW.user_id,NEW.item_id,'$field',$wall) ON CONFLICT(user_id,item_id,field) DO UPDATE SET at=excluded.at; END")
            }
            for((action,ref) in listOf("INSERT" to "NEW","UPDATE" to "NEW","DELETE" to "OLD")) {
                execute("CREATE TRIGGER IF NOT EXISTS api_clock_library_${action.lowercase()} AFTER $action ON library_item WHEN NOT EXISTS(SELECT 1 FROM api_state_mutation WHERE user_id=$ref.user_id AND item_id=$ref.item_id) BEGIN INSERT INTO api_state_clock VALUES($ref.user_id,$ref.item_id,'library',$wall) ON CONFLICT(user_id,item_id,field) DO UPDATE SET at=excluded.at; END")
            }
            execute("CREATE TABLE IF NOT EXISTS api_rating(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,item_id TEXT NOT NULL,value INTEGER NOT NULL,legacy_value INTEGER NOT NULL,PRIMARY KEY(user_id,item_id))")
            execute("CREATE TRIGGER IF NOT EXISTS api_rating_legacy_update AFTER UPDATE OF rating ON annotation BEGIN DELETE FROM api_rating WHERE user_id=NEW.user_id AND item_id=NEW.item_id; END")
            execute("CREATE TABLE IF NOT EXISTS api_play(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,id TEXT NOT NULL,track_id TEXT,started_at INTEGER,payload TEXT,recorded_at INTEGER,PRIMARY KEY(user_id,id))")
            execute("CREATE INDEX IF NOT EXISTS api_play_history ON api_play(user_id,started_at,id)")
            // Earlier servers delete the play and undo only the song. The cascade undoes exactly the
            // parents credited here, even on rollback. A null play preserves a pre-existing last play.
            execute("""CREATE TABLE IF NOT EXISTS api_play_parent(
                user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,play_id TEXT,item_type TEXT NOT NULL,item_id TEXT NOT NULL,at INTEGER NOT NULL,
                FOREIGN KEY(user_id,play_id) REFERENCES api_play(user_id,id) ON DELETE CASCADE)""")
            execute("CREATE INDEX IF NOT EXISTS api_play_parent_play ON api_play_parent(user_id,play_id)")
            execute("CREATE INDEX IF NOT EXISTS api_play_parent_latest ON api_play_parent(item_type,item_id,user_id,at)")
            execute("""CREATE TRIGGER IF NOT EXISTS api_play_uncount AFTER DELETE ON api_play_parent WHEN OLD.play_id IS NOT NULL BEGIN
                UPDATE annotation SET play_count=MAX(play_count-1,0),played=CASE WHEN played=OLD.at THEN
                    (SELECT MAX(at) FROM api_play_parent WHERE user_id=OLD.user_id AND item_type=OLD.item_type AND item_id=OLD.item_id)
                    ELSE played END WHERE user_id=OLD.user_id AND item_type=OLD.item_type AND item_id=OLD.item_id;
                END""")
            execute("CREATE TABLE IF NOT EXISTS api_play_id(id TEXT PRIMARY KEY)")
            execute("INSERT OR IGNORE INTO api_play_id SELECT id FROM api_play")
            execute("CREATE TABLE IF NOT EXISTS api_now_playing(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,device_id TEXT NOT NULL,payload TEXT NOT NULL,expires_at INTEGER NOT NULL,PRIMARY KEY(user_id,device_id))")
            execute("CREATE TABLE IF NOT EXISTS api_playlist_entry(playlist_id TEXT NOT NULL REFERENCES playlist(id) ON DELETE CASCADE,position INTEGER NOT NULL,track_id TEXT NOT NULL,entry_id TEXT NOT NULL,added INTEGER NOT NULL,PRIMARY KEY(playlist_id,position),UNIQUE(playlist_id,entry_id))")
            // A table of its own: an earlier version, gone back to, writes the entries without naming their columns. It keeps their ids, and so who added them.
            execute("CREATE TABLE IF NOT EXISTS api_playlist_adder(playlist_id TEXT NOT NULL REFERENCES playlist(id) ON DELETE CASCADE,entry_id TEXT NOT NULL,user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,PRIMARY KEY(playlist_id,entry_id))")
            execute("CREATE INDEX IF NOT EXISTS api_playlist_adder_user ON api_playlist_adder(user_id)")
            for((table,device) in listOf("api_now_playing" to "device_id","now_playing" to "client")) {
                for((action,ref) in listOf("INSERT" to "NEW","UPDATE" to "NEW","DELETE" to "OLD")) {
                    val op=if(action=="DELETE") "delete" else "upsert"
                    // Heartbeats are journaled for atomicity; the Core+Sync feed does not advertise this transient type.
                    execute("CREATE TRIGGER IF NOT EXISTS api_${table}_journal_${action.lowercase()} AFTER $action ON $table BEGIN INSERT INTO api_journal(type,id,user_id,op,at) VALUES('nowPlaying',$ref.$device,$ref.user_id,'$op',CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)); END")
                }
            }
        }
    }

    fun install(route: Route) = with(route.whole(ctx)) {
        get("/me/library") {
            val p = call.principal(ctx, "user:read")
            val page = members(call, p, true)
            call.send(page)
        }
        get("/me/favorites") { val p = call.principal(ctx,"user:read"); call.send(members(call,p,false)) }
        put("/me/library/{itemId}") { val p=call.principal(ctx,"user:write"); call.send(change(p,call.parameters["itemId"]!!,"libraryAdd",null,call.request.headers["Dulcet-Action-Time"])) }
        delete("/me/library/{itemId}") { val p=call.principal(ctx,"user:delete"); change(p,call.parameters["itemId"]!!,"libraryRemove",null,call.request.headers["Dulcet-Action-Time"]); call.send(JsonNull,204) }
        put("/me/favorites/{itemId}") { val p=call.principal(ctx,"user:write"); call.send(change(p,call.parameters["itemId"]!!,"favorite",null,call.request.headers["Dulcet-Action-Time"])) }
        delete("/me/favorites/{itemId}") { val p=call.principal(ctx,"user:write"); change(p,call.parameters["itemId"]!!,"unfavorite",null,call.request.headers["Dulcet-Action-Time"]); call.send(JsonNull,204) }
        put("/me/ratings/{itemId}") { val p=call.principal(ctx,"user:write"); call.send(change(p,call.parameters["itemId"]!!,"rate",call.body()["rating"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull,call.request.headers["Dulcet-Action-Time"])) }
        delete("/me/ratings/{itemId}") { val p=call.principal(ctx,"user:write"); change(p,call.parameters["itemId"]!!,"unrate",null,call.request.headers["Dulcet-Action-Time"]); call.send(JsonNull,204) }
        post("/me/batch") {
            val p=call.principal(ctx)
            val ops=array(call.body(),"operations",1,500)
            val results=ops.map { raw ->
                try {
                    val op=raw.jsonObject; val name=text(op,"op"); val id=text(op,"itemId")
                    val result=change(p,id,name,op["rating"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull,op["at"]?.jsonPrimitive?.contentOrNull)
                    j("status" to if(name in setOf("unfavorite","unrate","libraryRemove")) 204 else 200,"applied" to result["applied"])
                } catch (e:ApiProblem) { j("status" to e.status,"problem" to JsonObject(j("type" to "urn:dulcet:problem:${e.code}","title" to e.code,"status" to e.status)+e.extra)) }
                catch (e: IllegalArgumentException) { j("status" to 400,"problem" to j("type" to "urn:dulcet:problem:invalid-request","title" to "Invalid operation","status" to 400,"code" to "invalid-request")) }
            }
            call.send(j("results" to JsonArray(results)))
        }
        post("/me/plays") { val p=call.principal(ctx,"plays:write"); val plays=array(call.body(),"plays",1,500); call.send(j("results" to JsonArray(plays.map { recordPlay(p,it.jsonObject) }))) }
        get("/me/plays") {
            val p=call.principal(ctx,"user:read"); val q=call.request.queryParameters
            val since=q["since"]?.let(::parseTime); val track=q["trackId"]
            val result=db.read {
                val limit=call.request.queryParameters["limit"]?.let { it.toIntOrNull() ?: throw ApiProblem(400,"invalid-request") } ?: 100
                if(limit !in 1..500) throw ApiProblem(400,"invalid-request")
                val after=call.request.queryParameters["cursor"]?.let { raw -> (decodeCursor(raw)["key"] as? JsonArray)?.map { it.jsonPrimitive.content }?.takeIf { it.size==2 } ?: throw ApiProblem(400,"invalid-request") }
                val afterTime=after?.first()?.let { key -> runCatching { (Long.MAX_VALUE.toBigInteger()-key.toBigInteger()).longValueExact() }.getOrNull() }
                if(after!=null && afterTime==null) throw ApiProblem(400,"invalid-request")
                val afterId=after?.get(1)?.map { c -> (Char.MAX_VALUE.code-c.code).toChar() }?.joinToString("")
                val rows=query("SELECT payload FROM api_play WHERE user_id=? AND payload IS NOT NULL AND (? IS NULL OR started_at>=?) AND (? IS NULL OR track_id=?) AND (? IS NULL OR started_at<? OR (started_at=? AND id<?)) ORDER BY started_at DESC,id DESC LIMIT ?",p.user.id,since,since,track,track,afterTime,afterTime,afterTime,afterId,limit+1) { Json.parseToJsonElement(it.string("payload")).jsonObject }
                val total=long("SELECT COUNT(*) FROM api_play WHERE user_id=? AND payload IS NOT NULL AND (? IS NULL OR started_at>=?) AND (? IS NULL OR track_id=?)",p.user.id,since,since,track,track)
                JsonObject(page(call,p,"plays",rows)+j("total" to total))
            }
            call.send(result)
        }
        delete("/me/plays/{playId}") { val p=call.principal(ctx,"user:delete"); deletePlay(p,call.parameters["playId"]!!); call.send(JsonNull,204) }
        put("/me/now-playing") {
            val p=call.principal(ctx,"plays:write"); val body=call.body(); val device=text(body,"deviceId"); val track=text(body,"trackId")
            if(itemType(track,p)!="track") throw ApiProblem(404,"not-found")
            val state=text(body,"state"); if(state !in setOf("playing","paused","buffering")) throw ApiProblem(400,"invalid-request")
            val position=body["positionMs"]?.jsonPrimitive?.takeUnless { it.isString }?.longOrNull ?: throw ApiProblem(400,"invalid-request")
            val ttl=if("ttlSeconds" in body) body["ttlSeconds"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull ?: throw ApiProblem(400,"invalid-request") else 120
            if(position<0 || ttl !in 30..600) throw ApiProblem(400,"invalid-request")
            val now=System.currentTimeMillis(); val stored=JsonObject(body.filterKeys { it in setOf("deviceId","deviceName","trackId","state","positionMs","ttlSeconds") }+j("ttlSeconds" to ttl,"userId" to p.user.id,"updatedAt" to stamp(now),"expiresAt" to stamp(now+ttl*1000L)))
            db.write {
                execute("INSERT INTO api_now_playing VALUES (?,?,?,?) ON CONFLICT(user_id,device_id) DO UPDATE SET payload=excluded.payload,expires_at=excluded.expires_at",p.user.id,device,stored.toString(),now+ttl*1000L)
                execute("INSERT INTO now_playing VALUES (?,?,?,?) ON CONFLICT(user_id,client) DO UPDATE SET track_id=excluded.track_id,at=excluded.at",p.user.id,device,track,now)
            }
            call.send(stored)
        }
        delete("/me/now-playing") { val p=call.principal(ctx,"plays:write"); val device=call.request.queryParameters["deviceId"] ?: call.request.headers["Dulcet-Device-Id"] ?: throw ApiProblem(400,"invalid-request"); if(device.isBlank()) throw ApiProblem(400,"invalid-request"); db.write { execute("DELETE FROM api_now_playing WHERE user_id=? AND device_id=?",p.user.id,device); execute("DELETE FROM now_playing WHERE user_id=? AND client=?",p.user.id,device) }; call.send(JsonNull,204) }
        get("/now-playing") {
            val p=call.principal(ctx,"user:read")
            val items=visibleNowPlaying(p).map { row ->
                if("catalog:read" in p.scopes) JsonObject(row+mapOf("track" to (ctx.apiCatalog.resource("track",row["trackId"]!!.jsonPrimitive.content,p) ?: JsonNull))) else row
            }
            call.send(j("items" to JsonArray(items)))
        }
        get("/playlists") {
            val p=call.principal(ctx,"user:read"); val owner=call.request.queryParameters["owner"]?.let { if(it=="me") p.user.id else it }
            val sort=when(call.request.queryParameters["sort"] ?: "name") { "name" -> "name COLLATE NOCASE,id"; "-updatedAt" -> "changed DESC,id"; "-createdAt" -> "created DESC,id"; else -> throw ApiProblem(400,"invalid-request") }
            val result=db.read {
                val ids=query("SELECT id FROM playlist p WHERE ${ctx.access.playlists.readable(p.user.id,"p")} AND (? IS NULL OR owner_id=?) ORDER BY $sort",owner,owner) { it.string("id") }
                page(call,p,"playlists",ids.mapNotNull { resource("playlist",it,p) })
            }
            call.send(result)
        }
        post("/playlists") {
            val p=call.principal(ctx,"user:write")
            val result=createPlaylist(p,call.body())
            call.header("Location",call.apiLocation("/dulcet/v1/playlists/${result["id"]!!.jsonPrimitive.content}"))
            call.send(result,201,tag(result))
        }
        get("/playlists/{playlistId}") { val p=call.principal(ctx,"user:read"); val result=db.read { val row=resource("playlist",call.parameters["playlistId"]!!,p) ?: throw ApiProblem(404,"not-found"); call.stamp(ctx,p); row }; call.send(result,etag=tag(result)) }
        patch("/playlists/{playlistId}") {
            val p=call.principal(ctx,"user:write"); val id=call.parameters["playlistId"]!!; val body=call.body()
            val result=db.write {
                require(id,p,PlaylistAction.Read); checkMatch(call,id,p)
                val (oldName,oldDescription,wasPublic)=single("SELECT name,comment,public FROM playlist WHERE id=?",id) { Triple(it.string("name"),it.stringOrNull("comment").orEmpty(),it.bool("public")) }!!
                // A client may send back what it was shown: only a value that differs is a change, and needs the say over it.
                val name=if("name" in body) playlistName(body).takeIf { it!=oldName } else null
                val description=if("description" in body) (body["description"]?.jsonPrimitive?.contentOrNull ?: "").takeIf { it!=oldDescription } else null
                val public=if("visibility" in body) (visibility(body)=="public").takeIf { it!=wasPublic } else null
                if(name!=null || description!=null) require(id,p,PlaylistAction.ChangeDetails)
                if(public!=null) require(id,p,if(public) PlaylistAction.Publish else PlaylistAction.Withdraw)
                if(name!=null) execute("UPDATE playlist SET name=? WHERE id=?",name,id)
                if(description!=null) execute("UPDATE playlist SET comment=? WHERE id=?",description,id)
                if(public!=null) execute("UPDATE playlist SET public=? WHERE id=?",public,id)
                if(name!=null || description!=null || public!=null || ctx.access.playlists.may(p.user.id,id,PlaylistAction.ChangeSongs)) execute("UPDATE playlist SET changed=? WHERE id=?",System.currentTimeMillis(),id)
                // An administrator who takes somebody's playlist back from everyone gets this last answer about it.
                playlist(id,p)!!
            }
            call.send(result,etag=tag(result))
        }
        delete("/playlists/{playlistId}") {
            val p=call.principal(ctx,"user:delete"); val id=call.parameters["playlistId"]!!
            db.write { if(ctx.access.playlists.may(p.user.id,id,PlaylistAction.Read)) { require(id,p,PlaylistAction.Delete); checkMatch(call,id,p); execute("DELETE FROM playlist WHERE id=?",id) } }; call.send(JsonNull,204)
        }
        get("/playlists/{playlistId}/items") {
            val p=call.principal(ctx,"user:read"); val id=call.parameters["playlistId"]!!
            if(ctx.access.playlists.may(p.user.id,id,PlaylistAction.Read)) ctx.smartPlaylists.bringUpToDate(id)
            val result=db.read {
                val playlist=resource("playlist",id,p) ?: throw ApiProblem(404,"not-found")
                val revision=playlist["revision"]!!.jsonPrimitive.content
                // Who added what is between the people of the playlist, not for everyone who may read it.
                val people=if(ctx.access.playlists.belongs(p.user.id,id)) query("SELECT u.id,u.name,a.display_name FROM user u LEFT JOIN api_profile a ON a.user_id=u.id WHERE u.id IN (SELECT user_id FROM api_playlist_adder WHERE playlist_id=?)",id) {
                    it.string("id") to JsonObject(j("id" to it.string("id"),"name" to it.string("name"))+(it.stringOrNull("display_name")?.let { name -> j("displayName" to name) } ?: j()))
                }.toMap() else emptyMap()
                val hidden=query("SELECT t.id FROM track t WHERE t.id IN (SELECT track_id FROM playlist_track WHERE playlist_id=?) AND NOT COALESCE((${ctx.access.catalogPredicate(p.user.id,"track","t")}),0)",id) { it.string("id") }.toSet()
                val items=playlistEntries(id).filter { it.track !in hidden }.mapIndexed { i,e ->
                    val base=JsonObject(j("entryId" to e.id,"position" to i,"itemId" to e.track,"addedAt" to stamp(e.added))+(people[e.addedBy]?.let { j("addedBy" to it) } ?: j()))
                    if("catalog:read" in p.scopes) JsonObject(base+mapOf("track" to (ctx.apiCatalog.resource("track",e.track,p) ?: JsonNull))) else base
                }
                JsonObject(page(call,p,"playlist:$id",items,revision)+mapOf("revision" to JsonPrimitive(revision)))
            }
            call.send(result,etag="\"${result["revision"]!!.jsonPrimitive.content}\"")
        }
        put("/playlists/{playlistId}/items") { mutateEntries(call,"replace") }
        post("/playlists/{playlistId}/items") { mutateEntries(call,"insert") }
        patch("/playlists/{playlistId}/items/{entryId}") { mutateEntries(call,"move") }
        delete("/playlists/{playlistId}/items/{entryId}") { mutateEntries(call,"remove") }
        // Streamed from a file, so it answers for itself.
        route.get("/me/export") {
            val asked=call.principal(ctx,"user:read")
            val file=Files.createTempFile(ctx.config.dataFolder,"api-export-",".ndjson")
            try {
            db.read {
            val p=ctx.apiAuth.live(asked,"user:read")
            Files.newBufferedWriter(file).use { writer ->
            val records=RecordSink(writer)
            records+=j("kind" to "header","standard" to "dulcet","apiVersion" to "1.0","exportedAt" to stamp(System.currentTimeMillis()),"userId" to p.user.id)
            db.read { query("SELECT item_id FROM annotation WHERE user_id=? UNION SELECT item_id FROM library_item WHERE user_id=?",p.user.id,p.user.id) { it.string("item_id") } }.forEach { id ->
                val state=itemState(id,p)
                val type=state["itemType"]!!.jsonPrimitive.content
                val external=if(type=="playlist") null else externalIds(type,id,p)
                val base=j("itemId" to id,"itemType" to type,"externalIds" to external)
                records+=JsonObject(state+j("kind" to "itemState","externalIds" to external))
                if(state["favoritedAt"]!=JsonNull) records+=JsonObject(base+j("kind" to "favorite","favoritedAt" to state["favoritedAt"]))
                if(state["rating"]!=JsonNull) records+=JsonObject(base+j("kind" to "rating","rating" to state["rating"]))
                if(state["libraryAddedAt"]!=JsonNull) records+=JsonObject(base+j("kind" to "libraryMember","libraryAddedAt" to state["libraryAddedAt"]))
            }
            db.read { query("SELECT id FROM playlist WHERE owner_id=? ORDER BY id",p.user.id) { it.string("id") } }.forEach { id ->
                val pl=resource("playlist",id,p)!!; val items=db.read { playlistEntries(id).map { j("entryId" to it.id,"itemId" to it.track,"addedAt" to stamp(it.added)) } }
                val rules=if(ctx.smartPlaylists.isSmart(id)) j("rules" to ctx.smartPlaylists.ownRules(id)) else j()
                records+=JsonObject(pl+rules+mapOf("kind" to JsonPrimitive("playlist"),"items" to JsonArray(items)))
            }
            ctx.apiPlaylistFolders.all(p.user.id).forEach { records+=JsonObject(it+j("kind" to "playlistFolder")) }
            ctx.apiUsers.resource(p.user.id)?.let { records+=JsonObject(it+j("kind" to "account")) }
            connection.prepareStatement("SELECT payload FROM api_play WHERE user_id=? AND payload IS NOT NULL ORDER BY started_at,id").use { statement ->
                statement.setString(1,p.user.id)
                statement.executeQuery().use { rows -> while(rows.next()) {
                    val play=Json.parseToJsonElement(rows.getString("payload")).jsonObject
                    records+=JsonObject(play+j("kind" to "play","externalIds" to externalIds("track",play["trackId"]!!.jsonPrimitive.content,p)))
                } }
            }
            } }
            call.header("Cache-Control","private, no-store")
            call.respondOutputStream(ContentType.parse("application/x-ndjson")) {
                try { Files.newInputStream(file).use { it.copyTo(this) } } finally { Files.deleteIfExists(file) }
            }
            } catch(error:Throwable) { Files.deleteIfExists(file); throw error }
        }
    }

    fun itemState(id:String,p:Principal):JsonObject = db.read {
        val type=itemType(id,p) ?: string("SELECT item_type FROM annotation WHERE user_id=? AND item_id=? UNION SELECT item_type FROM library_item WHERE user_id=? AND item_id=?",p.user.id,id,p.user.id,id)?.let(::apiType) ?: "track"
        val legacy=legacyType(type)
        val annotation=single("SELECT starred,rating,play_count,played FROM annotation WHERE user_id=? AND item_type=? AND item_id=?",p.user.id,legacy,id) { r ->
            val rating=r.int("rating"); val exact=single("SELECT value FROM api_rating WHERE user_id=? AND item_id=? AND legacy_value=?",p.user.id,id,rating) { it.int("value") }
            j("favoritedAt" to r.longOrNull("starred")?.let(::stamp),"rating" to (exact ?: (rating*2).takeIf { it>0 }),"playCount" to r.long("play_count"),"lastPlayedAt" to r.longOrNull("played")?.takeIf { it>0 }?.let(::stamp))
        } ?: j("favoritedAt" to null,"rating" to null,"playCount" to 0,"lastPlayedAt" to null)
        val added=single("SELECT added FROM library_item WHERE user_id=? AND item_type=? AND item_id=?",p.user.id,legacy,id) { it.long("added") }
        JsonObject(annotation+j("itemId" to id,"itemType" to type,"libraryAddedAt" to added?.let(::stamp),"revision" to ctx.journal.revision("itemState",id,p.user.id)))
    }

    fun resource(type:String,id:String,p:Principal):JsonObject? = when(type) {
        "itemState" -> itemState(id,p)
        "play" -> db.read { single("SELECT payload FROM api_play WHERE user_id=? AND id=? AND payload IS NOT NULL",p.user.id,id) { Json.parseToJsonElement(it.string("payload")).jsonObject } }
        "playlist" -> if(ctx.access.playlists.may(p.user.id,id,PlaylistAction.Read)) playlist(id,p) else null
        else -> null
    }

    /** As [p] is shown it; whoever calls has made sure that they may see it. */
    private fun playlist(id:String,p:Principal):JsonObject? = db.read { single("""SELECT p.*,u.name AS owner_name,(SELECT display_name FROM api_profile WHERE user_id=p.owner_id) AS owner_display,(SELECT COUNT(*) FROM playlist_track pt LEFT JOIN track t ON t.id=pt.track_id WHERE pt.playlist_id=p.id AND (t.id IS NULL OR (${ctx.access.catalogPredicate(p.user.id,"track","t")}))) AS item_count,
            (SELECT COALESCE(SUM(t.duration),0) FROM playlist_track pt JOIN track t ON t.id=pt.track_id WHERE pt.playlist_id=p.id AND ${ctx.access.catalogPredicate(p.user.id,"track","t")}) AS duration FROM playlist p JOIN user u ON u.id=p.owner_id WHERE p.id=?""",id) { r ->
            val may=ctx.access.playlists.allowed(p.user.id,id); val public=r.bool("public")
            j("id" to id,"type" to "playlist","name" to r.string("name"),"description" to r.stringOrNull("comment"),"owner" to JsonObject(j("id" to r.string("owner_id"),"name" to r.string("owner_name"))+(r.stringOrNull("owner_display")?.let { j("displayName" to it) } ?: j())),"visibility" to if(public) "public" else "private","readOnly" to (PlaylistAction.ChangeSongs !in may),
                "sharedWithMe" to (PlaylistAction.Leave in may),"permissions" to j("editDetails" to (PlaylistAction.ChangeDetails in may),"changeVisibility" to ((if(public) PlaylistAction.Withdraw else PlaylistAction.Publish) in may),"delete" to (PlaylistAction.Delete in may),"editRules" to ctx.smartPlaylists.mayEditRules(p.user.id,id)),"smart" to ctx.smartPlaylists.isSmart(id),"itemCount" to r.long("item_count"),"durationMs" to (r.double("duration")*1000).toLong(),"createdAt" to stamp(r.long("created")),"updatedAt" to stamp(r.long("changed")),"revision" to ctx.journal.revision("playlist",id)).let { row -> ctx.apiMedia.artworkRef(id,p)?.let { JsonObject(row+j("artwork" to it)) } ?: row }.let { row -> ctx.access.playlists.people(p.user.id,id).takeIf { it.isNotEmpty() }?.let { people -> JsonObject(row+j("peopleCount" to people.size,"people" to people.take(5).map { one -> JsonObject(j("id" to one.id,"name" to one.account)+(one.display?.let { j("displayName" to it) } ?: j())) })) } ?: row }
        } }

    internal fun change(p:Principal,id:String,op:String,rating:Int?,at:String?):JsonObject {
        val field=when(op) { "favorite","unfavorite" -> "favorite"; "rate","unrate" -> "rating"; "libraryAdd","libraryRemove" -> "library"; else -> throw ApiProblem(400,"invalid-request") }
        requireScope(p,if(op=="libraryRemove") "user:delete" else "user:write")
        if(op=="rate" && (rating==null || rating !in 1..10)) throw ApiProblem(400,"invalid-request")
        val action=at?.let(::parseTime)
        return db.write {
            val received=System.currentTimeMillis()
            val time=action?.coerceAtMost(received) ?: received
            val type=itemType(id,p) ?: if(op in setOf("libraryRemove","unfavorite","unrate")) string("SELECT item_type FROM annotation WHERE user_id=? AND item_id=? UNION SELECT item_type FROM library_item WHERE user_id=? AND item_id=?",p.user.id,id,p.user.id,id)?.let(::apiType) ?: "track" else throw ApiProblem(404,"not-found")
            if(field=="library" && type !in setOf("artist","album","track","playlist")) throw ApiProblem(400,"invalid-request")
            // Their own playlists and those shared with them are there already, for as long as they are.
            if(field=="library" && type=="playlist" && ctx.access.playlists.belongs(p.user.id,id)) return@write JsonObject(itemState(id,p)+j("applied" to true))
            val last=single("SELECT at FROM api_state_clock WHERE user_id=? AND item_id=? AND field=?",p.user.id,id,field) { it.long("at") }
            // Without a device time the writer orders the changes, even if the clock went back.
            if(action!=null && last!=null && time<last.coerceAtMost(received)) return@write JsonObject(itemState(id,p)+j("applied" to false))
            val legacy=legacyType(type)
            execute("INSERT INTO api_state_mutation VALUES (?,?)",p.user.id,id)
            execute("INSERT OR IGNORE INTO annotation(user_id,item_type,item_id) VALUES (?,?,?)",p.user.id,legacy,id)
            when(op) {
                "favorite" -> execute("UPDATE annotation SET starred=COALESCE(starred,?) WHERE user_id=? AND item_type=? AND item_id=?",time,p.user.id,legacy,id)
                "unfavorite" -> execute("UPDATE annotation SET starred=NULL WHERE user_id=? AND item_type=? AND item_id=?",p.user.id,legacy,id)
                "rate" -> {
                    val stars=(rating!!+1)/2
                    execute("UPDATE annotation SET rating=? WHERE user_id=? AND item_type=? AND item_id=?",stars,p.user.id,legacy,id)
                    execute("INSERT INTO api_rating VALUES (?,?,?,?) ON CONFLICT(user_id,item_id) DO UPDATE SET value=excluded.value,legacy_value=excluded.legacy_value",p.user.id,id,rating,stars)
                }
                "unrate" -> { execute("UPDATE annotation SET rating=0 WHERE user_id=? AND item_type=? AND item_id=?",p.user.id,legacy,id); execute("DELETE FROM api_rating WHERE user_id=? AND item_id=?",p.user.id,id) }
                "libraryAdd" -> execute("INSERT OR IGNORE INTO library_item(user_id,item_type,item_id,added) VALUES (?,?,?,?)",p.user.id,legacy,id,time)
                "libraryRemove" -> execute("DELETE FROM library_item WHERE user_id=? AND item_type=? AND item_id=?",p.user.id,legacy,id)
            }
            execute("DELETE FROM api_state_mutation WHERE user_id=? AND item_id=?",p.user.id,id)
            execute("INSERT INTO api_state_clock VALUES (?,?,?,?) ON CONFLICT(user_id,item_id,field) DO UPDATE SET at=excluded.at",p.user.id,id,field,time)
            // /rest readers probe this clock before deciding whether to refresh My Library.
            if(field=="library") {
                markLibraryChanged(p.user.id,received)
                if(op=="libraryAdd") execute("INSERT INTO api_library_receipt(user_id,item_id,at) SELECT ?,?,CAST(value AS INTEGER) FROM meta WHERE key=? ON CONFLICT(user_id,item_id) DO UPDATE SET at=excluded.at",p.user.id,id,"library_changed:${p.user.id}")
            }
            // An odd half-star may change while the rounded legacy value does not.
            if(op=="rate") journal("itemState",id,p.user.id,"upsert")
            JsonObject(itemState(id,p)+j("applied" to true))
        }
    }

    internal fun recordPlay(p:Principal,body:JsonObject):JsonObject {
        val id=text(body,"id"); if(runCatching { UUID.fromString(id).toString().equals(id,true) }.getOrDefault(false).not()) throw ApiProblem(400,"invalid-request")
        val track=text(body,"trackId"); val started=parseTime(text(body,"startedAt")); val listened=body["listenedMs"]?.jsonPrimitive?.takeUnless { it.isString }?.longOrNull ?: throw ApiProblem(400,"invalid-request")
        if(listened<0) throw ApiProblem(400,"invalid-request")
        return db.write {
            if(long("SELECT COUNT(*) FROM api_play_id WHERE id=?",id)>0) return@write j("id" to id,"status" to "duplicate")
            if(itemType(track,p)!="track") return@write j("id" to id,"status" to "unknownTrack")
            val now=System.currentTimeMillis()
            if(listened==0L || started>now+300000L) return@write j("id" to id,"status" to "ignored")
            val stored=JsonObject(body+j("startedAt" to stamp(started),"recordedAt" to stamp(now)))
            execute("INSERT INTO api_play_id VALUES (?)",id)
            execute("INSERT INTO api_play VALUES (?,?,?,?,?,?)",p.user.id,id,track,started,stored.toString(),now)
            countPlay(p.user.id,id,track,started)
            journal("play",id,p.user.id,"upsert")
            j("id" to id,"status" to "recorded")
        }
    }

    /** Counts a submitted play on the song, its album and its artist, shared by `/rest` and `/dulcet/v1`. */
    private fun Db.Session.countPlay(userId:String,playId:String?,trackId:String,at:Long,albumId:String?=null,artistId:String?=null) {
        val parent=if(albumId!=null && artistId!=null) albumId to artistId else single("SELECT album_id,artist_id FROM track WHERE id=?",trackId) { it.string("album_id") to it.string("artist_id") }
        for((type,itemId) in listOfNotNull("song" to trackId,parent?.let { "album" to it.first },parent?.let { "artist" to it.second })) {
            execute("INSERT OR IGNORE INTO annotation(user_id,item_type,item_id) VALUES (?,?,?)",userId,type,itemId)
            if(type!="song" && playId!=null) {
                execute("""INSERT INTO api_play_parent SELECT user_id,NULL,item_type,item_id,played FROM annotation a
                    WHERE user_id=? AND item_type=? AND item_id=? AND played>0 AND NOT EXISTS
                    (SELECT 1 FROM api_play_parent WHERE user_id=a.user_id AND item_type=a.item_type AND item_id=a.item_id AND at=a.played)""",userId,type,itemId)
                execute("INSERT INTO api_play_parent VALUES(?,?,?,?,?)",userId,playId,type,itemId,at)
            }
            execute("UPDATE annotation SET play_count=play_count+1,played=NULLIF(MAX(COALESCE(played,0),?),0) WHERE user_id=? AND item_type=? AND item_id=?",at,userId,type,itemId)
        }
    }

    /**
     * Keeps a play an app reported over `/rest` in the same history. [at] is when it began by the app's own word, or null.
     * `/rest` can't say how much of the song was heard, so its length stands there.
     */
    internal fun Db.Session.keepReportedPlay(userId:String,track:String,at:Long?,client:String,playlist:String?,album:String,artist:String) {
        val now=System.currentTimeMillis()
        val began=at?.takeIf { it in EARLIEST_PLAY..now+300000L }
        if(at!=null && began==null) return countPlay(userId,null,track,at,album,artist)
        val id=if(began!=null) UUID.nameUUIDFromBytes("$userId $track $began".toByteArray()).toString() else UUID.randomUUID().toString()
        if(execute("INSERT OR IGNORE INTO api_play_id VALUES (?)",id)==0) return
        val started=began ?: now
        val heard=single("SELECT duration FROM track WHERE id=?",track) { (it.double("duration")*1000).toLong() }
        val play=j("id" to id,"trackId" to track,"startedAt" to stamp(started),"recordedAt" to stamp(now),"listenedMs" to heard,"client" to client)
        val stored=if(playlist==null) play else JsonObject(play+j("context" to j("type" to "playlist","id" to playlist)))
        execute("INSERT INTO api_play VALUES (?,?,?,?,?,?)",userId,id,track,started,stored.toString(),now)
        countPlay(userId,id,track,started,album,artist)
        journal("play",id,userId,"upsert")
    }

    internal fun deletePlay(p:Principal,id:String) = db.write {
        val row=single("SELECT track_id,started_at FROM api_play WHERE user_id=? AND id=? AND payload IS NOT NULL",p.user.id,id) { it.string("track_id") to it.long("started_at") } ?: return@write
        execute("DELETE FROM api_play WHERE user_id=? AND id=?",p.user.id,id)
        val latest=single("SELECT MAX(started_at) AS at FROM api_play WHERE user_id=? AND track_id=? AND payload IS NOT NULL",p.user.id,row.first) { it.longOrNull("at") }
        execute("UPDATE annotation SET play_count=MAX(play_count-1,0),played=CASE WHEN played=? THEN ? ELSE played END WHERE user_id=? AND item_type='song' AND item_id=?",row.second,latest,p.user.id,row.first)
        journal("play",id,p.user.id,"delete")
    }

    private fun members(call:ApplicationCall,p:Principal,library:Boolean):JsonObject = db.read {
        call.stamp(ctx,p)
        members(p,library,call.request.queryParameters.entries().associate { it.key to it.value.first() })
    }
    private fun members(p:Principal,library:Boolean,params:Map<String,String>):JsonObject = db.read {
        val types=params["types"]?.split(',')?.toSet()
        val allowed=setOf("artist","album","track","playlist")
        if(types!=null && !allowed.containsAll(types)) throw ApiProblem(400,"invalid-request")
        val rows=db.read {
            if(library) query("SELECT item_type,item_id,added AS at FROM library_item WHERE user_id=? ORDER BY added DESC,item_id",p.user.id) { Triple(apiType(it.string("item_type")),it.string("item_id"),it.long("at")) }
            else query("SELECT item_type,item_id,starred AS at FROM annotation WHERE user_id=? AND starred IS NOT NULL ORDER BY starred DESC,item_id",p.user.id) { Triple(apiType(it.string("item_type")),it.string("item_id"),it.long("at")) }
        }
        val visible=(if(library || types==null) rows else rows.filter { it.first in types }).mapNotNull { (type,id,at) ->
            val name=when {
                type=="playlist" -> string("SELECT name FROM playlist p WHERE id=? AND ${ctx.access.playlists.readable(p.user.id,"p")}",id)
                !ctx.access.canReadCatalog(p.user.id,type,id) -> null
                type=="track" -> string("SELECT title FROM track WHERE id=?",id)
                type=="artist" || type=="album" -> string("SELECT name FROM $type WHERE id=?",id)
                else -> null
            }
            name?.let { type to j("item" to j("id" to id,"type" to type,"name" to it),(if(library) "libraryAddedAt" else "favoritedAt") to stamp(at)) }
        }
        val items=visible.filter { types==null || it.first in types }.map { it.second }
        val result=page(p,if(library) "library" else "favorites",items,params=params)
        if(library) JsonObject(result+mapOf("counts" to j("artist" to visible.count { it.first=="artist" },"album" to visible.count { it.first=="album" },"track" to visible.count { it.first=="track" },"playlist" to visible.count { it.first=="playlist" }))) else result
    }

    /** Sharing takes the owner's wish and their permission to, both as they are now. */
    private fun visibleNowPlaying(p:Principal,includeAdmin:Boolean=true):List<JsonObject> = db.read {
        query("SELECT n.payload FROM api_now_playing n LEFT JOIN api_profile profile ON profile.user_id=n.user_id WHERE n.expires_at>? AND (n.user_id=? OR ?=1 OR json_extract(profile.settings,'$.shareNowPlaying')=1)",System.currentTimeMillis(),p.user.id,includeAdmin && p.user.isAdmin) { Json.parseToJsonElement(it.string("payload")).jsonObject }
            .filter { row ->
                val owner=row["userId"]?.jsonPrimitive?.contentOrNull
                val track=row["trackId"]?.jsonPrimitive?.contentOrNull
                (owner==p.user.id || (includeAdmin && p.user.isAdmin) || (owner!=null && ctx.access.share(owner))) &&
                    (track==null || ctx.access.canReadCatalog(p.user.id,"track",track))
            }
    }

    private fun createPlaylist(p:Principal,body:JsonObject):JsonObject {
        requireScopes(p,"user:write")
        val name=playlistName(body); val ids=itemIds(body,false)
        val visibility=visibility(body); val now=System.currentTimeMillis(); val id=UUID.randomUUID().toString()
        db.write {
            validateTracks(ids,p)
            if(visibility=="public" && !ctx.access.publishPlaylists(p.user.id)) throw ApiProblem(403,"permission-denied")
            execute("INSERT INTO playlist(id,owner_id,name,comment,public,created,changed) VALUES (?,?,?,?,?,?,?)",id,p.user.id,name,body["description"]?.jsonPrimitive?.contentOrNull ?: "",visibility=="public",now,now)
            savePlaylistEntries(id,ids.map { PlaylistEntry.new(it,p.user.id,now) })
        }
        return resource("playlist",id,p)!!
    }

    /** MCP shares the same account isolation, mutation helpers and paging as the HTTP routes. */
    fun mcp(p:Principal,name:String,args:JsonObject):JsonObject {
        val params=args.entries.associate { (key,value) -> key to if(value is JsonArray) value.joinToString(",") { it.jsonPrimitive.content } else value.jsonPrimitive.content }.toMutableMap()
        params.putIfAbsent("limit","20")
        fun trackOrNull(id:String):JsonObject? {
            val row=ctx.apiCatalog.resource("track",id,p) ?: return null
            return JsonObject(row+j("artist" to row["artistDisplay"],"album" to (row["album"] as? JsonObject)?.get("title")))
        }
        fun checkRevision(id:String) {
            val row=resource("playlist",id,p) ?: throw ApiProblem(404,"not-found")
            if(args["revision"]!=row["revision"]) refuse(row)
        }
        return when(name) {
            "list_my_library","list_favorites" -> {
                requireScopes(p,"user:read")
                val page=members(p,name=="list_my_library",params)
                j("items" to page["items"]!!.jsonArray.map { it.jsonObject["item"]!! },"nextCursor" to page["nextCursor"])
            }
            "list_playlists" -> {
                requireScopes(p,"user:read")
                val rows=db.read { query("SELECT id FROM playlist p WHERE ${ctx.access.playlists.readable(p.user.id,"p")} ORDER BY name COLLATE NOCASE,id") { it.string("id") } }.mapNotNull { resource("playlist",it,p) }
                page(p,"playlists",rows,params=params)
            }
            "get_playlist" -> {
                requireScopes(p,"user:read")
                val id=text(args,"id")
                val playlist=resource("playlist",id,p) ?: throw ApiProblem(404,"not-found")
                val result=db.write {
                    val rows=playlistEntries(id).mapIndexedNotNull { index,entry -> trackOrNull(entry.track)?.let { j("position" to index,"entryId" to entry.id,"track" to it) } }
                    page(p,"playlist:$id",rows,playlist["revision"]!!.jsonPrimitive.content,params)
                }
                j("playlist" to playlist,"entries" to result["items"],"nextCursor" to result["nextCursor"])
            }
            "list_recent_plays" -> {
                requireScopes(p,"user:read")
                val since=args["since"]?.jsonPrimitive?.content?.let(::parseTime)
                val rows=db.read { query("SELECT ap.payload FROM api_play ap JOIN track t ON t.id=ap.track_id WHERE ap.user_id=? AND ap.payload IS NOT NULL AND (? IS NULL OR ap.started_at>=?) AND ${ctx.access.catalogPredicate(p.user.id,"track","t")} ORDER BY ap.started_at DESC,ap.id DESC",p.user.id,since,since) { Json.parseToJsonElement(it.string("payload")).jsonObject } }
                val result=page(p,"plays",rows,params=params)
                j("items" to result["items"]!!.jsonArray.mapNotNull { value -> val row=value.jsonObject; trackOrNull(row["trackId"]!!.jsonPrimitive.content)?.let { JsonObject(row+j("playId" to row["id"],"track" to it)) } },"nextCursor" to result["nextCursor"])
            }
            "get_listening_stats" -> {
                requireScopes(p,"user:read")
                val period=params["period"] ?: "month"
                val from=when(period) { "week" -> System.currentTimeMillis()-7*86400000L; "month" -> System.currentTimeMillis()-30*86400000L; "year" -> System.currentTimeMillis()-365*86400000L; else -> null }
                val top=(args["top"]?.jsonPrimitive?.int ?: 10).coerceAtLeast(0)
                val (totals,trackCounts,artists)=db.read {
                    val predicate=ctx.access.catalogPredicate(p.user.id,"track","t")
                    val totals=single("SELECT COUNT(*) AS plays,COALESCE(SUM(CAST(json_extract(ap.payload,'$.listenedMs') AS INTEGER)),0) AS ms FROM api_play ap LEFT JOIN track t ON t.id=ap.track_id WHERE ap.user_id=? AND ap.payload IS NOT NULL AND (? IS NULL OR ap.started_at>=?) AND (t.id IS NULL OR $predicate)",p.user.id,from,from) { it.long("plays") to it.long("ms") } ?: (0L to 0L)
                    val trackCounts=query("SELECT ap.track_id,COUNT(*) AS plays FROM api_play ap JOIN track t ON t.id=ap.track_id WHERE ap.user_id=? AND ap.payload IS NOT NULL AND (? IS NULL OR ap.started_at>=?) AND $predicate GROUP BY ap.track_id ORDER BY plays DESC,ap.track_id LIMIT ?",p.user.id,from,from,top) { it.string("track_id") to it.int("plays") }
                    val artists=query("SELECT ta.artist_id,ta.name,COUNT(*) AS plays FROM api_play ap JOIN track t ON t.id=ap.track_id JOIN (SELECT DISTINCT track_id,artist_id,name FROM track_artist WHERE role='artist') ta ON ta.track_id=ap.track_id WHERE ap.user_id=? AND ap.payload IS NOT NULL AND (? IS NULL OR ap.started_at>=?) AND $predicate GROUP BY ta.artist_id,ta.name ORDER BY plays DESC,ta.artist_id LIMIT ?",p.user.id,from,from,top) { j("id" to it.string("artist_id"),"name" to it.string("name"),"plays" to it.int("plays")) }
                    Triple(totals,trackCounts,artists)
                }
                val topTracks=trackCounts.mapNotNull { (id,count) -> trackOrNull(id)?.let { j("track" to it,"plays" to count) } }
                j("period" to period,"from" to from?.let(::stamp),"plays" to totals.first,"listenedMs" to totals.second,"topTracks" to topTracks,"topArtists" to artists)
            }
            "get_now_playing" -> {
                requireScopes(p,"user:read")
                val rows=visibleNowPlaying(p,includeAdmin=false)
                j("items" to rows.mapNotNull { row -> trackOrNull(row["trackId"]!!.jsonPrimitive.content)?.let { JsonObject(row+j("userName" to (ctx.users.byId(row["userId"]!!.jsonPrimitive.content)?.name ?: ""),"track" to it)) } })
            }
            "create_playlist" -> createPlaylist(p,args)
            "add_to_playlist","remove_from_playlist" -> {
                requireScopes(p,if(name=="remove_from_playlist") "user:delete" else "user:write")
                val id=text(args,"playlistId")
                db.write {
                    require(id,p,PlaylistAction.ChangeSongs)
                    if(name=="remove_from_playlist") checkRevision(id)
                    val original=playlistEntries(id)
                    val current=original.toMutableList()
                    if(name=="add_to_playlist") {
                        val ids=itemIds(args,true);validateTracks(ids,p)
                        current.addAll(ids.map { PlaylistEntry.new(it,p.user.id) })
                    } else {
                        val ids=args["entryIds"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
                        current.removeAll { it.id in ids }
                    }
                    if(original!=current) savePlaylistEntries(id,current)
                }
                resource("playlist",id,p)!!
            }
            "set_favorite","set_rating","add_to_my_library","remove_from_my_library" -> {
                val op=when(name) { "set_favorite" -> if(args["favorite"]!!.jsonPrimitive.boolean) "favorite" else "unfavorite"; "set_rating" -> if(args["rating"]==JsonNull) "unrate" else "rate"; "add_to_my_library" -> "libraryAdd"; else -> "libraryRemove" }
                change(p,text(args,"itemId"),op,args["rating"]?.jsonPrimitive?.intOrNull,null)
            }
            "delete_playlist" -> {
                requireScopes(p,"user:delete")
                val id=text(args,"playlistId")
                db.write { if(ctx.access.playlists.may(p.user.id,id,PlaylistAction.Read)) { require(id,p,PlaylistAction.Delete);checkRevision(id);execute("DELETE FROM playlist WHERE id=?",id) } }
                j("deleted" to true)
            }
            "delete_play" -> { requireScopes(p,"user:delete");deletePlay(p,text(args,"playId"));j("deleted" to true) }
            else -> throw ApiProblem(400,"invalid-request","Unknown MCP tool")
        }
    }

    private class RecordSink(private val writer:BufferedWriter) {
        operator fun plusAssign(record:JsonObject) { writer.write(record.toString()); writer.newLine() }
    }

    private fun Db.Session.externalIds(type:String,id:String,p:Principal):JsonObject? {
        if(!ctx.access.canReadCatalog(p.user.id,type,id)) return null
        return when(type) {
            "artist" -> string("SELECT mbz_artist_id FROM artist WHERE id=?",id)?.takeIf(String::isNotEmpty)?.let { j("musicbrainzArtistId" to it) }
            "album" -> string("SELECT mbz_album_id FROM album WHERE id=?",id)?.takeIf(String::isNotEmpty)?.let { j("musicbrainzReleaseId" to it) }
            "track" -> single("SELECT mbz_track_id,mbz_recording_id FROM track WHERE id=?",id) {
                buildJsonObject {
                    it.stringOrNull("mbz_track_id")?.takeIf(String::isNotEmpty)?.let { put("musicbrainzTrackId",it) }
                    it.stringOrNull("mbz_recording_id")?.takeIf(String::isNotEmpty)?.let { put("musicbrainzRecordingId",it) }
                }
            }
            else -> null
        }
    }
    /** The entries of a playlist in order, each with its track. */
    internal fun lines(id:String):List<Pair<String,String>> = db.read { playlistEntries(id).map { it.id to it.track } }
    /** Who added each entry of a playlist, by entry; one that nobody is known for is left out. */
    internal fun adders(id:String):Map<String,String> = db.read { playlistEntries(id).mapNotNull { entry -> entry.addedBy?.let { entry.id to it } }.toMap() }
    /**
     * Puts [tracks] in place as the whole list of [id], made for [owner] when it is new and else only where they may change it. A song given its
     * former entry keeps it with the person who added it; another was added by [owner], who asked for the list.
     * [adders] says it for a list that is put back: a song with nobody there, or with an account that is gone, was added by nobody known.
     */
    internal fun put(id:String,owner:User,name:String,description:String,tracks:List<String>,former:List<String?> = tracks.map { null },adders:List<String?>? = null):List<String> = db.write {
        val now=System.currentTimeMillis();val free=playlistEntries(id).associateBy { it.id }.toMutableMap();val caller=Principal(owner,"",null,emptySet())
        val there=single("SELECT name,comment FROM playlist WHERE id=?",id) { it.string("name") to it.stringOrNull("comment").orEmpty() }
        if(there!=null) { require(id,caller,PlaylistAction.ChangeSongs);if(there!=name to description) require(id,caller,PlaylistAction.ChangeDetails) }
        validateTracks(tracks.filter { track -> free.values.none { it.track==track } },caller)
        if(there==null) execute("INSERT INTO playlist(id,owner_id,name,comment,public,created,changed) VALUES (?,?,?,?,0,?,?)",id,owner.id,name,description,now,now)
        else execute("UPDATE playlist SET name=?,comment=? WHERE id=?",name,description,id)
        val next=tracks.mapIndexed { i,track -> former.getOrNull(i)?.let(free::remove)?.takeIf { it.track==track } ?: PlaylistEntry.new(track,if(adders==null) owner.id else adders[i]?.takeIf { ctx.users.byId(it)!=null },now) }
        savePlaylistEntries(id,next);next.map { it.id }
    }
    /** A playlist of the caller's own with the same songs, those the caller may hear; it goes its own way from here. */
    internal fun copy(p:Principal,id:String,name:String?):JsonObject = db.write {
        val source=resource("playlist",id,p) ?: throw ApiProblem(404,"not-found");val copy=UUID.randomUUID().toString()
        put(copy,p.user,name ?: source.getValue("name").jsonPrimitive.content,source["description"]?.jsonPrimitive?.contentOrNull ?: "",lines(id).map { it.second }.filter { ctx.access.canReadCatalog(p.user.id,"track",it) })
        resource("playlist",copy,p)!!
    }
    private suspend fun mutateEntries(call:ApplicationCall,op:String) {
        val p=call.principal(ctx,if(op=="remove") "user:delete" else "user:write"); val id=call.parameters["playlistId"]!!
        val body=if(op=="remove") JsonObject(emptyMap()) else call.body()
        db.write {
            require(id,p,PlaylistAction.ChangeSongs); checkMatch(call,id,p,op=="replace")
            val original=playlistEntries(id)
            val current=original.toMutableList()
            val next=when(op) {
                "replace" -> {
                    val ids=itemIds(body,true)
                    // A full pass, not `any`: every entry the list holds must be matched before what is
                    // left in `remaining` counts as new.
                    val remaining=ids.toMutableList(); var dropped=false
                    current.forEach { val i=remaining.indexOf(it.track); if(i<0) dropped=true else remaining.removeAt(i) }
                    // Only ids new to the list must be readable: an entry the list already holds, such as one
                    // whose track left the catalog (listed with a null track), can be kept by naming it.
                    validateTracks(remaining,p)
                    if(dropped) requireScope(p,"user:delete")
                    matchEntries(current,ids) { PlaylistEntry.new(it,p.user.id) }
                }
                "insert" -> {
                    val ids=itemIds(body,true); if(ids.isEmpty()) throw ApiProblem(400,"invalid-request"); validateTracks(ids,p)
                    val before=body["beforeEntryId"]?.jsonPrimitive?.contentOrNull
                    val index=if(before==null) current.size else current.indexOfFirst { it.id==before }.takeIf { it>=0 } ?: throw ApiProblem(404,"not-found")
                    current.apply { addAll(index,ids.map { PlaylistEntry.new(it,p.user.id) }) }
                }
                "move" -> {
                    val entry=call.parameters["entryId"]!!; val from=current.indexOfFirst { it.id==entry }; if(from<0) throw ApiProblem(404,"not-found")
                    val before=body["beforeEntryId"]?.jsonPrimitive?.contentOrNull
                    if(before==entry) current else {
                        val moving=current.removeAt(from)
                        val index=if(before==null) current.size else current.indexOfFirst { it.id==before }.takeIf { it>=0 } ?: throw ApiProblem(404,"not-found")
                        current.apply { add(index,moving) }
                    }
                }
                else -> current.apply { removeAll { it.id==call.parameters["entryId"] } }
            }
            if(next!=original) savePlaylistEntries(id,next)
        }
        if(op=="remove") call.send(JsonNull,204) else { val result=resource("playlist",id,p)!!; call.send(result,etag=tag(result)) }
    }
    /** Called within the playlist mutation transaction, using the account's current policy. */
    private fun require(id:String,p:Principal,action:PlaylistAction) = when(ctx.access.playlists.answer(p.user.id,id,action)) {
        PlaylistAnswer.Yes -> Unit
        PlaylistAnswer.No -> throw ApiProblem(403,"forbidden")
        PlaylistAnswer.NeedsRight -> throw ApiProblem(403,"permission-denied")
        PlaylistAnswer.Unknown -> throw ApiProblem(404,"not-found")
    }
    private fun checkMatch(call:ApplicationCall,id:String,p:Principal,required:Boolean=false) {
        val given=call.request.headers["If-Match"] ?: if(required) throw ApiProblem(428,"precondition-required") else return
        val current=resource("playlist",id,p) ?: throw ApiProblem(404,"not-found")
        if(given!=tag(current)) refuse(current)
    }
    private fun refuse(current:JsonObject):Nothing { RequestFiles.requireReady(); throw ApiProblem(412,"revision-mismatch",extra=j("current" to current)) }
    private fun Db.Session.validateTracks(ids:List<String>,p:Principal) {
        if(ids.any { !ctx.access.canReadCatalog(p.user.id,"track",it) }) throw ApiProblem(404,"not-found")
    }
    private fun itemIds(body:JsonObject,required:Boolean):List<String> {
        val raw=body["itemIds"] ?: if(required) throw ApiProblem(400,"invalid-request") else return emptyList()
        val items=raw as? JsonArray ?: throw ApiProblem(400,"invalid-request")
        if(items.size>10000) throw ApiProblem(400,"invalid-request")
        return items.map { (it as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: throw ApiProblem(400,"invalid-request") }
    }
    private fun playlistName(body:JsonObject):String=text(body,"name").also { if(it.length !in 1..200) throw ApiProblem(400,"invalid-request") }
    private fun visibility(body:JsonObject):String=(if("visibility" in body) text(body,"visibility") else "private").also { if(it !in setOf("private","public")) throw ApiProblem(400,"invalid-request") }
    private fun requireScope(p:Principal,scope:String) = requireScopes(p,scope)
    /** Null for an id never issued, and for an item or playlist [p] may not know about. */
    private fun itemType(id:String,p:Principal):String? = db.read { listOf("track","album","artist","playlist").firstOrNull { long("SELECT COUNT(*) FROM $it WHERE id=?",id)>0 } }?.takeIf {
        if(it=="playlist") ctx.access.playlists.may(p.user.id,id,PlaylistAction.Read) else ctx.access.canReadCatalog(p.user.id,it,id)
    }
    private fun legacyType(type:String)=if(type=="track") "song" else type
    private fun apiType(type:String)=if(type=="song") "track" else type
    private fun Db.Session.journal(type:String,id:String,user:String,op:String) { execute("INSERT INTO api_journal(type,id,user_id,op,at) VALUES (?,?,?,?,?)",type,id,user,op,System.currentTimeMillis()) }
    private fun tag(resource:JsonObject)="\"${resource["revision"]!!.jsonPrimitive.content}\""
    private fun text(body:JsonObject,key:String):String=(body[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() } ?: throw ApiProblem(400,"invalid-request")
    private fun array(body:JsonObject,key:String,min:Int,max:Int):JsonArray=(body[key] as? JsonArray)?.takeIf { it.size in min..max } ?: throw ApiProblem(400,"invalid-request")
    private fun parseTime(value:String):Long=try { Instant.parse(value).toEpochMilli() } catch(e:Exception) { throw ApiProblem(400,"invalid-request") }
    private fun stamp(value:Long):String=DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(Instant.ofEpochMilli(value))

    private fun page(call:ApplicationCall,p:Principal,kind:String,items:List<JsonObject>,revision:String?=null):JsonObject {
        call.stamp(ctx,p)
        return page(p,kind,items,revision,call.request.queryParameters.entries().associate { it.key to it.value.first() })
    }
    private fun page(p:Principal,kind:String,items:List<JsonObject>,revision:String?=null,params:Map<String,String>):JsonObject {
        val rawLimit=params["limit"]
        val limit=if(rawLimit==null) 100 else rawLimit.toIntOrNull() ?: throw ApiProblem(400,"invalid-request")
        if(limit !in 1..500) throw ApiProblem(400,"invalid-request")
        // Bind a walk to its query and user so tokens cannot be reused to read a different list.
        val query=params.entries.filter { it.key !in setOf("cursor","limit") }.sortedBy { it.key }.joinToString("&") { it.key+"="+it.value }
        val binding="${ctx.journal.instanceId}:${p.user.id}:$kind:$query"
        var after:List<String>?=null
        params["cursor"]?.let { raw ->
            val cursor=decodeCursor(raw)
            if(cursor["binding"]?.jsonPrimitive?.content!=binding) throw ApiProblem(400,"invalid-request")
            if(cursor["revision"]?.jsonPrimitive?.contentOrNull!=revision) throw ApiProblem(409,"conflict")
            after=(cursor["key"] as? JsonArray)?.map { it.jsonPrimitive.content }?.takeIf { it.size==2 } ?: throw ApiProblem(400,"invalid-request")
        }
        fun desc(value:JsonElement?):String = (Long.MAX_VALUE.toBigInteger() - parseTime(value!!.jsonPrimitive.content).toBigInteger()).toString().padStart(20,'0')
        fun key(item:JsonObject):List<String> = when {
            kind=="plays" -> listOf(desc(item["startedAt"]),item["id"]!!.jsonPrimitive.content).let { listOf(it[0],it[1].map { c -> (Char.MAX_VALUE.code-c.code).toChar() }.joinToString("")) }
            kind=="library" || kind=="favorites" -> listOf(desc(item[if(kind=="library") "libraryAddedAt" else "favoritedAt"]),item["item"]!!.jsonObject["id"]!!.jsonPrimitive.content)
            kind.startsWith("playlist:") -> listOf(item["position"]!!.jsonPrimitive.int.toString().padStart(10,'0'),item["entryId"]!!.jsonPrimitive.content)
            else -> listOf(when(params["sort"] ?: "name") { "-updatedAt" -> desc(item["updatedAt"]); "-createdAt" -> desc(item["createdAt"]); else -> item["name"]!!.jsonPrimitive.content.map { c -> if(c in 'A'..'Z') (c.code+32).toChar() else c }.joinToString("").toByteArray().joinToString("") { "%02x".format(it) } },item["id"]!!.jsonPrimitive.content)
        }
        fun compare(a:List<String>,b:List<String>):Int = a[0].compareTo(b[0]).takeIf { it!=0 } ?: a[1].compareTo(b[1])
        val remaining=items.filter { item -> after?.let { compare(key(item),it)>0 } ?: true }
        val selected=remaining.take(limit)
        return j("items" to JsonArray(selected),"nextCursor" to if(remaining.size>limit) encodeCursor(j("binding" to binding,"key" to key(selected.last()),"revision" to revision)) else null,"total" to items.size)
    }
    private fun mac(value:ByteArray):ByteArray=Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(cursorKey,"HmacSHA256")); doFinal(value) }
    private fun encodeCursor(value:JsonObject):String { val bytes=value.toString().toByteArray(); return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(mac(bytes)) }
    private fun decodeCursor(raw:String):JsonObject = try {
        val parts=raw.split('.'); if(parts.size!=2) throw IllegalArgumentException()
        val bytes=Base64.getUrlDecoder().decode(parts[0]); if(!MessageDigest.isEqual(mac(bytes),Base64.getUrlDecoder().decode(parts[1]))) throw IllegalArgumentException()
        Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    } catch(e:Exception) { throw ApiProblem(400,"invalid-request") }
}
