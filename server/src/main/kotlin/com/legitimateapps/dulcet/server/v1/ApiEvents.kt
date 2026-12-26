package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.playlists.PlaylistMaker
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.withTimeout
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.concurrent.CopyOnWriteArrayList

/** A bounded durable hint log, delivered only after the mutation that produced it commits. */
class ApiEvents(private val ctx: ServerContext, private val clock: () -> Long = System::currentTimeMillis) {
    data class Event(val id: String, val userId: String?, val type: String, val data: JsonObject, val scopes: Set<String>, val deviceId: String? = null, val at:Long = System.currentTimeMillis())
    private data class Connection(val principal: Principal, val device: String?, val types: Set<String>, val channel: Channel<Event>)
    private val connections = CopyOnWriteArrayList<Connection>()
    private val listeners = CopyOnWriteArrayList<(Event) -> Unit>()
    private var observing = false
    private var active = false
    private var journalHead = ctx.journal.head()
    private var delivered = 0L
    private var instance=ctx.journal.instanceId
    init {
        ctx.db.write {
            execute("CREATE TABLE IF NOT EXISTS api_event(seq INTEGER PRIMARY KEY AUTOINCREMENT,instance TEXT NOT NULL,user_id TEXT,type TEXT NOT NULL,payload TEXT NOT NULL,scopes TEXT NOT NULL,device_id TEXT,at INTEGER NOT NULL)")
            delivered = long("SELECT COALESCE(MAX(seq),0) FROM api_event")
            execute("CREATE TABLE IF NOT EXISTS api_event_scan_seen(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
        }
        ctx.db.beforeCommit {
            if(active && !observing) {
                observing=true
                try {
                    if(instance!=ctx.journal.instanceId) {
                        instance=ctx.journal.instanceId
                        journalHead=0L
                        delivered=it.long("SELECT COALESCE(MAX(seq),0) FROM api_event")
                        connections.distinctBy { c->c.principal.user.id }.forEach { c ->
                            val p=c.principal
                            if("changes" in c.types) publish(p.user.id,"changes",j("cursor" to ctx.journal.cursor(p.user.id,syncTypes(p)),"types" to emptyList<String>()),setOf(if("user:read" in p.scopes) "user:read" else "catalog:read"))
                            if("queue" in c.types) {
                                val q=ctx.apiQueue.getQueue(p)
                                publish(p.user.id,"queue",j("revision" to q["revision"],"activeDeviceId" to q["activeDeviceId"],"changed" to listOf("entries","current","mode","activeDevice")),setOf("user:read"))
                            }
                        }
                    }
                    translateJournal()
                } finally { observing=false }
            }
        }
        ctx.db.afterCommit { committed() }
    }
    fun activate() { active = true }
    fun subscribe(listener: (Event) -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }
    fun onlineAny(userId:String,deviceId:String):Boolean = connections.any { it.principal.user.id==userId && it.device==deviceId && ctx.apiAuth.isActive(it.principal) }
    fun online(userId: String, deviceId: String): Boolean = connections.any {
        it.principal.user.id == userId && it.device == deviceId && "command" in it.types && ctx.apiAuth.currentPrincipal(it.principal)?.let { live -> "user:read" in live.scopes } == true
    }

    // Committing a command only queues it. Only a stream that flushed it can vouch for a retry.
    private val sent = java.util.concurrent.ConcurrentHashMap<Pair<String,String>,Long>()
    internal fun requireSent(user:String,id:String) {
        if ((sent[user to id] ?: 0L) <= clock()) throw ApiProblem(409,"device-unavailable")
    }

    fun publish(userId: String?, type: String, data: JsonObject, scopes: Set<String>, deviceId: String? = null) {
        ctx.db.write {
            execute("INSERT INTO api_event(instance,user_id,type,payload,scopes,device_id,at) VALUES(?,?,?,?,?,?,?)",ctx.journal.instanceId,userId,type,data.toString(),scopes.sorted().joinToString(" "),deviceId,clock())
        }
    }
    private fun event(row: com.legitimateapps.dulcet.server.db.Db.Row): Event = Event(
        "ev_${row.string("instance")}_${row.long("seq")}",row.stringOrNull("user_id"),row.string("type"),Json.parseToJsonElement(row.string("payload")).jsonObject,row.string("scopes").split(' ').filter(String::isNotEmpty).toSet(),row.stringOrNull("device_id"),row.long("at"))
    private fun committed() {
        if (observing) return
        observing = true
        try {
            if (active) journalHead=ctx.journal.head()
            val pending = ctx.db.read { query("SELECT * FROM api_event WHERE seq>? ORDER BY seq",delivered) { it.long("seq") to event(it) } }
            pending.forEach { (seq,e) ->
                delivered = seq
                listeners.forEach { listener -> runCatching { listener(e) } }
                connections.forEach { connection ->
                    if (visible(connection,e) && !connection.channel.trySend(e).isSuccess) {
                        connections.remove(connection)
                        connection.channel.cancel()
                    }
                }
            }
        } finally { observing = false }
    }

    private val expired = "at<? OR seq<(SELECT COALESCE(MAX(seq),0)-10000 FROM api_event)"

    internal suspend fun maintenance() {
        val cutoff = clock() - 86_400_000
        if (ctx.db.read { long("SELECT EXISTS(SELECT 1 FROM api_event WHERE $expired)", cutoff) } == 0L) return
        val batch = 10_000
        while (true) {
            val removed = ctx.db.write {
                execute("DELETE FROM api_event WHERE seq IN (SELECT seq FROM api_event WHERE $expired ORDER BY seq LIMIT ?)", cutoff, batch)
            }
            if (removed < batch) return
            delay(25)
        }
    }

    private fun translateJournal() {
        data class Change(val seq:Long,val type:String,val id:String,val user:String?,val op:String)
        val rows=ctx.db.read { query("SELECT seq,type,id,user_id,op FROM api_journal WHERE seq>? ORDER BY seq",journalHead) { Change(it.long("seq"),it.string("type"),it.string("id"),it.stringOrNull("user_id"),it.string("op")) } }
        rows.groupBy { it.user to if(it.type in catalogTypes) "catalog:read" else "user:read" }.forEach { (group,changes) ->
            val (owner,scope)=group
            val types=changes.map { it.type }.filter { it in catalogTypes || it in userTypes }.distinct()
            if(types.isNotEmpty()) {
                val data=j("cursor" to ctx.journal.cursor(owner ?: "",types.joinToString(",")),"types" to types)
                publish(owner,"changes",data,setOf(scope))
                if(scope=="catalog:read") publish(null,"catalog.changed",data,setOf(scope))
            }
        }
        rows.distinctBy { Triple(it.type,it.id,it.user) }.forEach { row ->
            // A change to a public playlist is journalled for everyone; its maker and the people they named are told by name.
            val people=row.user?.let(::listOf) ?: if(row.type=="playlist") ctx.db.read { query("SELECT owner_id AS id FROM playlist WHERE id=? UNION SELECT user_id FROM playlist_member WHERE playlist_id=?",row.id,row.id) { it.string("id") } } else emptyList()
            people.forEach { person ->
            val user=person.let { id -> ctx.db.read { single("SELECT id,name,is_admin FROM user WHERE id=?",id) { User(it.string("id"),it.string("name"),it.bool("is_admin")) } } }
            val p=user?.let { Principal(it,"",null,API_SCOPES) }
            if(p!=null && row.type in setOf("itemState","play","playlist") && row.op=="upsert") {
                ctx.apiUserData.resource(row.type,row.id,p)?.let { value ->
                    val name=when(row.type) { "play"->"play.recorded";"itemState"->"itemState.changed";else->"playlist.changed" }
                    publish(person,name,value,setOf("user:read"))
                }
            }
            }
            if(row.type=="nowPlaying" && row.user!=null) {
                val payload=ctx.db.read {
                    string("SELECT payload FROM api_now_playing WHERE user_id=? AND device_id=? AND expires_at>?",row.user,row.id,clock())?.let { Json.parseToJsonElement(it).jsonObject }
                        ?: single("SELECT track_id FROM now_playing WHERE user_id=? AND client=? AND at>?",row.user,row.id,clock()-120000) { j("userId" to row.user,"deviceId" to row.id,"trackId" to it.string("track_id"),"state" to "playing","positionMs" to 0) }
                }
                val endedTrack=if(payload==null) lastNowPlayingTrack(row.user,row.id) else null
                val data=if(payload==null) j("userId" to row.user,"deviceId" to row.id,"state" to "ended","trackId" to null) else JsonObject(payload.filterKeys { it in setOf("userId","deviceId","state","trackId","positionMs") })
                val track=(data["trackId"] as? JsonPrimitive)?.contentOrNull ?: endedTrack
                val recipients=ctx.db.read { query("SELECT id FROM user WHERE id=? OR is_admin=1 OR ?",row.user,sharesNowPlaying(row.user)) { it.string("id") } }
                    .filter { recipient -> when { track!=null -> ctx.access.canReadCatalog(recipient,"track",track); payload==null -> recipient==row.user || ctx.access.isUnrestricted(recipient); else -> true } }
                recipients.forEach { publish(it,"nowPlaying",data,setOf("user:read")) }
                publish(row.user,"nowPlaying.changed",data,setOf("user:read"))
            }
        }
        // Scans are transient and intentionally absent from /sync/changes. Persisted scan payloads
        // still provide an atomic commit observer without introducing a second source of truth.
        val scans=ctx.db.read { query("SELECT s.id,s.payload FROM api_scan s LEFT JOIN api_event_scan_seen seen ON seen.id=s.id WHERE seen.payload IS NULL OR seen.payload!=s.payload") { it.string("id") to Json.parseToJsonElement(it.string("payload")).jsonObject } }
        scans.forEach { (id,value) ->
            ctx.db.write { execute("INSERT INTO api_event_scan_seen VALUES(?,?) ON CONFLICT(id) DO UPDATE SET payload=excluded.payload",id,value.toString()) }
            publish(null,"scan",j("scanId" to id,"state" to value["state"],"counts" to (value["counts"] ?: j())),setOf("admin"))
            if(value["state"]?.jsonPrimitive?.content=="completed") publish(null,"scan.completed",value,setOf("admin"))
        }
    }
    private fun visible(connection:Connection,e:Event):Boolean {
        val p=ctx.apiAuth.currentPrincipal(connection.principal) ?: return false
        if(e.type !in connection.types || !p.scopes.containsAll(e.scopes)) return false
        if(e.userId!=null && e.userId!=p.user.id) return false
        if(e.deviceId!=null && e.deviceId!=connection.device) return false
        if(e.type=="command" && clock()-e.at>=10000) return false
        if(e.type=="scan" && !p.user.isAdmin) return false
        if(e.type=="nowPlaying" && !canReadNowPlaying(p,e.data)) return false
        if(e.type=="changes" && "catalog:read" in e.scopes && ctx.apiUsers.sourceIds(p.user.id).isEmpty()) return false
        return true
    }
    private fun lastNowPlayingTrack(owner:String,device:String):String?=ctx.db.read {
        string("SELECT json_extract(payload,'$.trackId') FROM api_event WHERE type='nowPlaying' AND user_id=? AND json_extract(payload,'$.deviceId')=? AND json_extract(payload,'$.trackId') IS NOT NULL ORDER BY seq DESC LIMIT 1",owner,device)
    }
    internal fun canReadNowPlaying(p:Principal,data:JsonObject):Boolean {
        val owner=(data["userId"] as? JsonPrimitive)?.contentOrNull ?: return false
        val device=(data["deviceId"] as? JsonPrimitive)?.contentOrNull
        val ended=data["state"]==JsonPrimitive("ended")
        val track=(data["trackId"] as? JsonPrimitive)?.contentOrNull ?: if(ended && device!=null) lastNowPlayingTrack(owner,device) else null
        if(track!=null && !ctx.access.canReadCatalog(p.user.id,"track",track)) return false
        if(ended && track==null && owner!=p.user.id && !ctx.access.isUnrestricted(p.user.id)) return false
        if(owner==p.user.id)return true
        return ctx.db.read {
            long("SELECT COUNT(*) FROM user WHERE id=? AND is_admin=1",p.user.id)>0 || sharesNowPlaying(owner)
        }
    }
    /** Sharing takes the owner's wish and their permission to, both as they are now. */
    private fun sharesNowPlaying(owner:String):Boolean=ctx.db.read {
        ctx.access.share(owner) && long("SELECT COUNT(*) FROM api_profile WHERE user_id=? AND json_extract(settings,'$.shareNowPlaying')=1",owner)>0
    }
    private fun allowed(p:Principal):Set<String> = buildSet {
        addAll(listOf("revoked","heartbeat"))
        if("catalog:read" in p.scopes || "user:read" in p.scopes) add("changes")
        if("user:read" in p.scopes) addAll(listOf("queue","playback","command","nowPlaying"))
        if("user:read" in p.scopes) add("playlistRecipe")
        if(PlaylistMaker.MAKE in p.scopes) add("playlistJob")
        if("admin" in p.scopes && p.user.isAdmin) add("scan")
        if("wish:fulfil" in p.scopes) add("wishJob")
    }
    private fun data(p:Principal,e:Event):JsonObject = if(e.type=="changes") {
        val types=e.data["types"]?.jsonArray?.filter { it.jsonPrimitive.content in syncTypes(p).split(',') } ?: JsonArray(emptyList())
        j("cursor" to ctx.journal.cursor(p.user.id,syncTypes(p)),"types" to types)
    } else e.data
    fun install(route:Route) {
        activate()
        route.get("/events") {
            val asked=call.principal(ctx)
            val channel=Channel<Event>(256)
            var gap=false
            // Whatever is revoked from here on finds the connection, whatever was revoked before is seen here.
            val connection=ctx.db.exclusive {
            val p=ctx.apiAuth.live(asked)
            if(p.scopes.none { it in READS }) throw ApiProblem(403,"insufficient-scope",extra=j("requiredScopes" to READS.toList()))
            val permitted=allowed(p)
            val requested=call.request.queryParameters["types"]?.split(',')?.filter(String::isNotEmpty)?.toSet() ?: permitted
            if(requested.any { it !in allTypes }) throw ApiProblem(400,"invalid-request","Unknown event type")
            if(!permitted.containsAll(requested)) throw ApiProblem(403,"insufficient-scope")
            val device=call.request.headers["Dulcet-Device-Id"]
            if(device!=null && ctx.db.read { long("SELECT COUNT(*) FROM api_device WHERE user_id=? AND id=?",p.user.id,device) }==0L) throw ApiProblem(404,"not-found","Register the device before opening its stream")
            val connection=Connection(p,device,requested,channel)
            val resume=call.request.headers["Last-Event-ID"]
                if(resume!=null) {
                    val prefix="ev_${ctx.journal.instanceId}_"
                    val seq=resume.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toLongOrNull()
                    // A resume must see the same gap even if maintenance has yet to remove the old hints.
                    val cutoff=clock()-86_400_000
                    val exists=seq!=null && ctx.db.read { long("SELECT COUNT(*) FROM api_event WHERE instance=? AND seq=? AND NOT ($expired)",ctx.journal.instanceId,seq,cutoff) }>0
                    if(!exists) gap=true else {
                        ctx.db.read { query("SELECT * FROM api_event WHERE instance=? AND seq>? AND at>=? AND (type!='command' OR at>?) ORDER BY seq",ctx.journal.instanceId,seq,cutoff,clock()-10000, map=::event) }.filter { visible(connection,it) }.forEach { if(!channel.trySend(it).isSuccess) gap=true }
                    }
                }
                connections.add(connection)
                connection
            }
            val p=connection.principal;val requested=connection.types
            call.response.headers.append(HttpHeaders.CacheControl,"no-store")
            call.response.headers.append("X-Accel-Buffering","no")
            suspend fun stream(output: ByteWriteChannel) {
                suspend fun emit(e:Event) {
                    // Whether it may go out and what it says come from one state.
                    val text=ctx.db.read {
                        val live=ctx.apiAuth.currentPrincipal(p)
                        if(e.type!="revoked" && (live==null || e.type !in allowed(live) || !live.scopes.containsAll(e.scopes) || (e.type=="nowPlaying" && !canReadNowPlaying(live,e.data)))) null else data(live ?: p,e).toString()
                    } ?: return
                    val id=if(e.id.startsWith("ev_${ctx.journal.instanceId}_")) "id: ${e.id}\n" else ""
                    val bytes="${id}event: ${e.type}\ndata: $text\n\n".toByteArray()
                    try {
                        withTimeout(5_000) {
                            output.writeFully(bytes,0,bytes.size)
                            output.flush()
                        }
                    } catch (error: Exception) {
                        connections.remove(connection)
                        throw error
                    }
                    if(e.type=="command") {
                        val now=clock()
                        sent.entries.removeIf { it.value<=now }
                        sent[p.user.id to e.data.getValue("id").jsonPrimitive.content]=e.at+10000
                    }
                }
                if(gap) {
                    if("changes" in requested) emit(Event("ev_gap","", "changes",j(),emptySet()))
                    if("queue" in requested) {
                        val q=ctx.apiQueue.getQueue(p)
                        emit(Event("ev_gap",p.user.id,"queue",j("revision" to q["revision"],"activeDeviceId" to q["activeDeviceId"],"changed" to listOf("entries","current","mode","activeDevice")),emptySet()))
                    }
                }
                emit(Event("ev_heartbeat",p.user.id,"heartbeat",j(),emptySet()))
                var heartbeatAt=clock()
                while(true) {
                    val expired=ctx.db.read { long("SELECT COUNT(*) FROM api_now_playing WHERE expires_at<=?",clock())+long("SELECT COUNT(*) FROM now_playing WHERE at<=?",clock()-120000)>0 }
                    if(expired) ctx.db.writeIfFree {
                        execute("DELETE FROM now_playing WHERE EXISTS(SELECT 1 FROM api_now_playing n WHERE n.user_id=now_playing.user_id AND n.device_id=now_playing.client AND n.expires_at<=?)",clock())
                        execute("DELETE FROM api_now_playing WHERE expires_at<=?",clock())
                        execute("DELETE FROM now_playing WHERE at<=?",clock()-120000)
                    }
                    val live=ctx.apiAuth.currentPrincipal(p)
                    if(live==null || live.scopes.none { it in READS }) {
                        emit(Event("ev_revoked",p.user.id,"revoked",j("reason" to "Token revoked, expired or no longer permitted to read events"),emptySet()));break
                    }
                    val received=withTimeoutOrNull(1000) { channel.receiveCatching() }
                    if(received!=null) { if(received.isClosed) break; val e=received.getOrThrow(); if(ctx.apiAuth.isActive(p) && visible(connection,e)) emit(e) }
                    if(clock()-heartbeatAt>=15000) { emit(Event("ev_heartbeat",p.user.id,"heartbeat",j(),emptySet()));heartbeatAt=clock() }
                }
            }
            try {
                call.respond(object : OutgoingContent.WriteChannelContent() {
                    override val contentType = ContentType.Text.EventStream
                    override suspend fun writeTo(channel: ByteWriteChannel) = stream(channel)
                })
            } finally { connections.remove(connection);channel.close() }
        }
    }
    companion object {
        private val catalogTypes=setOf("artist","album","track","genre","source")
        private val userTypes=setOf("itemState","playlist","play","queue","wish")
        private val allTypes=setOf("changes","queue","playback","command","nowPlaying","scan","playlistRecipe","playlistJob","wishJob","revoked","heartbeat")
        /** Any of these opens the stream; which events it carries, [allowed] says. */
        private val READS=linkedSetOf("catalog:read","user:read","wish:fulfil",PlaylistMaker.MAKE)
    }
}
