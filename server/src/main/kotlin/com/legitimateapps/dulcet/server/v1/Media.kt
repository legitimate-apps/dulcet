package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.PasswordVault
import com.legitimateapps.dulcet.server.media.Artwork
import com.legitimateapps.dulcet.server.musicFile
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import com.legitimateapps.dulcet.server.db.Db
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.imageio.ImageIO

class ApiMedia(private val ctx:ServerContext) {
    private companion object { const val COVER_ROUNDS=3;const val RETRY_NANOS=60_000_000_000L }
    private val key=PasswordVault.keyFromDataFolder(ctx.config.dataFolder)
    private val artRoot=ctx.config.dataFolder.resolve("cache/api-artwork")
    init {
        Files.createDirectories(artRoot)
        ctx.db.write {
            execute("CREATE TABLE IF NOT EXISTS api_artwork(id TEXT PRIMARY KEY,mime TEXT NOT NULL)")
            execute("CREATE TABLE IF NOT EXISTS api_artwork_item(artwork_id TEXT NOT NULL REFERENCES api_artwork(id) ON DELETE CASCADE,type TEXT NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(artwork_id,type,item_id))")
            execute("CREATE TABLE IF NOT EXISTS api_artwork_grant(parent TEXT NOT NULL,user_id TEXT NOT NULL,id TEXT NOT NULL,size INTEGER NOT NULL,expires INTEGER NOT NULL,PRIMARY KEY(parent,user_id,id,size))")
        }
    }
    /** A picture as clients know it, once it has been read: [id] names its bytes in [artRoot]. */
    private class Art(val id:String,val mime:String)
    private class Bounded<K,V>(private val limit:Int):LinkedHashMap<K,V>(16,0.75f,true) { override fun removeEldestEntry(eldest:Map.Entry<K,V>)=size>limit }
    private val known:MutableMap<String,Art> = java.util.Collections.synchronizedMap(Bounded(50_000))
    /** The placeholder for a picture that could not be read just now, so that the next few answers do not each try. */
    private val unreadable:MutableMap<String,Pair<Art,Long>> = java.util.Collections.synchronizedMap(Bounded(10_000))
    private fun ready(key:String):Art? = (known[key] ?: unreadable[key]?.takeIf { System.nanoTime()<it.second }?.first)?.takeIf(::kept)
    /** What each picture was given out for that the database does not say yet: that waits until nobody is writing. */
    private val given:MutableMap<String,java.util.concurrent.ConcurrentHashMap<Pair<String,String>,String>> = java.util.Collections.synchronizedMap(Bounded(20_000))
    /** Pictures an answer needs that nobody has read yet, and what became of them. */
    private class Covers { val unread=LinkedHashMap<String,Artwork.Original>();val read=java.util.concurrent.ConcurrentHashMap<String,Art>() }
    private val covers=ThreadLocal<Covers>()
    private val reading=Semaphore(4)

    /**
     * Runs [answer], which opens the transaction it needs itself. Pictures it asks for that nobody has
     * read yet are only noted, read once the database is let go, and [answer] is run again: reading one
     * can take ffmpeg and a network drive, and a few answers waiting for that would hold every reader.
     */
    suspend fun <T> withCovers(answer:()->T):T {
        val covers=Covers()
        repeat(COVER_ROUNDS) {
            this.covers.set(covers)
            val result=try { Result.success(answer()) } catch(_:CoversUnread) { null } finally { this.covers.remove() }
            if(result!=null && covers.unread.isEmpty()) return result.getOrThrow()
            coroutineScope {
                covers.unread.map { (key,original) -> async(Dispatchers.IO) { reading.withPermit { covers.read[key]=ready(key) ?: keep(original) } } }.awaitAll()
            }
            covers.unread.clear()
        }
        // Pictures that change faster than they are read: this once the answer waits for them.
        return answer()
    }
    private class CoversUnread:RuntimeException("Covers have to be read first",null,false,false)
    /** Leaves a write that [withCovers] will run again, before any of it is kept. */
    fun requireCovers() { if(covers.get()?.unread?.isNotEmpty()==true) throw CoversUnread() }
    private fun kept(art:Art)=Files.exists(artRoot.resolve(art.id))
    private fun keep(original:Artwork.Original):Art {
        val (image,found)=original.load()
        val art=Art("img_${hash(image.bytes)}",image.contentType)
        val path=artRoot.resolve(art.id)
        if(image.contentType.startsWith("image/") && !Files.exists(path)) {
            val tmp=Files.createTempFile(artRoot,"art-",".tmp")
            try { Files.write(tmp,image.bytes);Files.move(tmp,path,java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE) } finally { Files.deleteIfExists(tmp) }
        }
        if(found && image.contentType.startsWith("image/")) known[original.key]=art else unreadable[original.key]=art to System.nanoTime()+RETRY_NANOS
        return art
    }

    fun artworkRef(id:String,p:Principal):JsonObject? {
        val original=ctx.artwork.original(id,p.user) ?: return null
        val waiting=covers.get()
        val art=ready(original.key) ?: waiting?.read?.get(original.key)
            ?: if(waiting==null) keep(original) else { waiting.unread[original.key]=original;return null }
        if(!art.mime.startsWith("image/")) return null
        val type=ctx.apiCatalog.kind(id) ?: return null
        val item=type to id
        if(ctx.db.read { long("SELECT COUNT(*) FROM api_artwork_item WHERE artwork_id=? AND type=? AND item_id=?",art.id,type,id) }>0) given[art.id]?.remove(item)
        else {
            given.computeIfAbsent(art.id) { java.util.concurrent.ConcurrentHashMap() }[item]=art.mime
            ctx.db.later("artwork" to (art.id to item)) {
                // Cache files can outlive a rolled-back transaction; restore their database metadata.
                execute("INSERT OR IGNORE INTO api_artwork VALUES(?,?)",art.id,art.mime)
                execute("INSERT OR IGNORE INTO api_artwork_item VALUES(?,?,?)",art.id,type,id)
            }
        }
        return j("id" to art.id)
    }
    private fun sign(bytes:ByteArray)=Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key,"HmacSHA256"));doFinal(bytes) }
    private fun grant(p:Principal,kind:String,id:String,size:Int=0):Pair<String,Long> {
        val now=System.currentTimeMillis()
        val maximum=ctx.db.read { single("WITH RECURSIVE parents(id,parent_id,expires) AS (SELECT id,parent_id,expires FROM api_grant WHERE id=? UNION ALL SELECT g.id,g.parent_id,g.expires FROM api_grant g JOIN parents p ON g.id=p.parent_id) SELECT MIN(expires) AS deadline FROM parents",p.tokenId) { it.longOrNull("deadline") } } ?: Long.MAX_VALUE
        fun Db.Session.saved()=long("SELECT expires FROM api_artwork_grant WHERE parent=? AND user_id=? AND id=? AND size=?",p.tokenId,p.user.id,id,size).takeIf { it>now }
        val expires=if(kind=="artwork") ctx.db.read { saved() } ?: ctx.db.write {
            saved() ?: minOf(now+ctx.testing.artworkTtlSeconds*1000,maximum).also { execute("INSERT OR REPLACE INTO api_artwork_grant VALUES(?,?,?,?,?)",p.tokenId,p.user.id,id,size,it) }
        } else minOf(now+ctx.testing.mediaTtlSeconds*1000,maximum)
        val payload=j("instance" to ctx.journal.instanceId,"parent" to p.tokenId,"user" to p.user.id,"kind" to kind,"id" to id,"size" to size,"expires" to expires)
        val encoded=Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toString().toByteArray())
        return "$encoded.${Base64.getUrlEncoder().withoutPadding().encodeToString(sign(encoded.toByteArray()))}" to expires
    }
    private fun decode(grant:String):JsonObject {
        try {
            val parts=grant.split('.')
            if(parts.size!=2 || !MessageDigest.isEqual(sign(parts[0].toByteArray()),Base64.getUrlDecoder().decode(parts[1]))) throw ApiProblem(403,"media-grant-expired")
            val value=Json.parseToJsonElement(Base64.getUrlDecoder().decode(parts[0]).decodeToString()).jsonObject
            if(value["instance"]!!.jsonPrimitive.content!=ctx.journal.instanceId || value["expires"]!!.jsonPrimitive.long<=System.currentTimeMillis() || !ctx.apiAuth.isActive(value["parent"]!!.jsonPrimitive.content)) throw ApiProblem(403,"media-grant-expired")
            return value
        } catch(e:ApiProblem) {throw e} catch(_:Exception) {throw ApiProblem(403,"media-grant-expired")}
    }
    private fun source(id:String,userId:String):Triple<Path,String,JsonObject> = ctx.db.read {
        if(!ctx.access.canReadCatalog(userId,"track",id)) throw ApiProblem(404,"not-found")
        single("SELECT * FROM track WHERE id=?",id) { row -> Triple(row.string("path"),row.string("content_type"),j("codec" to row.string("codec"),"container" to container(row.string("suffix")),"bitrate" to row.long("bitrate")*1000,"size" to row.long("size"),"duration" to (row.double("duration")*1000).toLong(),"sampleRate" to row.intOrNull("sample_rate"),"bitDepth" to row.intOrNull("bit_depth"),"channels" to row.intOrNull("channels"))) }
    }?.let { Triple(musicFile(ctx.config.musicFolder,ctx.config.musicFolder.resolve(it.first)) ?: throw ApiProblem(404,"not-found"),it.second,it.third) } ?: throw ApiProblem(404,"not-found")
    fun install(plain:Route) {
        val route=plain.whole(ctx)
        plain.get("/artwork/{artworkId}") {
            val p=call.principal(ctx,"catalog:read")
            val id=call.parameters["artworkId"]!!
            val size=call.request.queryParameters["size"]?.let { it.toIntOrNull() ?: throw ApiProblem(400,"invalid-request","Invalid artwork size") } ?: 0
            if(size!=0 && size !in 16..3000) throw ApiProblem(400,"invalid-request","Invalid artwork size")
            serveArt(call,id,size,ctx.db.read { artwork(ctx.apiAuth.live(p,"catalog:read").user.id,id) })
        }
        route.post("/media/urls",write=false) {
            val p=call.principal(ctx);val requests=call.body()["requests"] as? JsonArray ?: throw ApiProblem(400,"invalid-request")
            if(requests.size !in 1..500) throw ApiProblem(400,"invalid-request")
            val urls=requests.map { request ->
                val obj=request.jsonObject;val kind=obj["kind"]?.jsonPrimitive?.content ?: throw ApiProblem(400,"invalid-request")
                val id=obj["id"]?.jsonPrimitive?.content ?: throw ApiProblem(400,"invalid-request")
                val scope=when(kind) {"original"->"media:read";"artwork"->"catalog:read";else->throw ApiProblem(400,"invalid-request")}
                if(scope !in p.scopes) throw ApiProblem(403,"insufficient-scope",extra=j("requiredScopes" to listOf(scope)))
                val size=obj["size"]?.jsonPrimitive?.intOrNull ?: 0
                if(size!=0 && size !in 16..3000) throw ApiProblem(400,"invalid-request")
                    if(kind=="original") { if(!ctx.access.download(p.user.id)) throw ApiProblem(403,"permission-denied");source(id,p.user.id) } else if(!visibleArtwork(p.user.id,id)) throw ApiProblem(404,"not-found")
                val (token,expires)=grant(p,kind,id,size)
                j("kind" to kind,"id" to id,"url" to "dulcet/v1/media/$token","expiresAt" to iso(expires))
            }
            call.header(HttpHeaders.CacheControl,"no-store");call.send(j("urls" to urls))
        }
        route.post("/playback/decisions",write=false) {
            val p=call.principal(ctx,"media:read");val body=call.body()
            if(body["purpose"]?.jsonPrimitive?.contentOrNull=="download" && !ctx.access.download(p.user.id)) throw ApiProblem(403,"permission-denied")
            val id=body["trackId"]?.jsonPrimitive?.content ?: throw ApiProblem(400,"invalid-request")
            val profile=body["profile"] as? JsonObject ?: throw ApiProblem(400,"invalid-request")
            val start=body["startMs"]?.let { it.jsonPrimitive.longOrNull ?: throw ApiProblem(400,"invalid-request") } ?: 0
            if(start<0) throw ApiProblem(400,"invalid-request")
            val direct=profile["directPlay"] as? JsonArray ?: throw ApiProblem(400,"invalid-request")
            val source=source(id,p.user.id);val audio=source.third
            val compatible=direct.any { raw -> val fmt=raw.jsonObject;fmt["container"]?.jsonPrimitive?.content==audio["container"]!!.jsonPrimitive.content && fmt["codec"]?.jsonPrimitive?.content==audio["codec"]!!.jsonPrimitive.content && listOf("maxSampleRate" to "sampleRate","maxBitDepth" to "bitDepth","maxChannels" to "channels").all { (max,source) -> val cap=fmt[max]?.jsonPrimitive?.intOrNull;val value=audio[source]?.jsonPrimitive?.intOrNull;cap==null || value==null || value<=cap } }
            val cap=profile["maxBitrate"]?.jsonPrimitive?.longOrNull
            if(!compatible || (cap!=null && audio["bitrate"]!!.jsonPrimitive.long>cap) || start>0) throw ApiProblem(422,"no-compatible-format","No compatible direct-play format; transcoding is not enabled for this API profile")
            val (token,expires)=grant(p,"original",id)
            call.header(HttpHeaders.CacheControl,"no-store")
            call.send(j("id" to UUID.randomUUID().toString(),"trackId" to id,"mode" to "direct","url" to "dulcet/v1/media/$token","expiresAt" to iso(expires),"mimeType" to source.second,"container" to audio["container"],"codec" to audio["codec"],"bitrate" to audio["bitrate"],"offsetMs" to 0,"durationMs" to audio["duration"],"streamDurationMs" to audio["duration"],"contentLength" to Files.size(source.first),"lengthExact" to true,"byteRanges" to true))
        }
        plain.get("/media/{grant}") { serveGrant(call) }
        plain.head("/media/{grant}") { serveGrant(call) }
    }
    private suspend fun serveGrant(call:ApplicationCall) {
        val (value,file)=ctx.db.read {
            val value=decode(call.parameters["grant"]!!);val id=value["id"]!!.jsonPrimitive.content;val user=value["user"]!!.jsonPrimitive.content
            value to if(value["kind"]!!.jsonPrimitive.content=="artwork") artwork(user,id) to null else null to source(id,user)
        }
        file.second?.let { serveFile(call,it.first,ContentType.parse(it.second)) } ?: serveArt(call,value["id"]!!.jsonPrimitive.content,value["size"]!!.jsonPrimitive.int,file.first!!)
    }
    private fun visibleArtwork(userId:String,id:String):Boolean = ctx.db.read {
        (query("SELECT type,item_id FROM api_artwork_item WHERE artwork_id=?",id) { it.string("type") to it.string("item_id") }+given[id].orEmpty().keys).distinct()
            .any { (type,item) -> if(type=="playlist") long("SELECT COUNT(*) FROM playlist WHERE id=? AND (owner_id=? OR public=1)",item,userId)>0 else ctx.access.canReadCatalog(userId,type,item) }
    }
    /** The type of a picture [userId] may see. */
    private fun artwork(userId:String,id:String):String = ctx.db.read {
        if(!visibleArtwork(userId,id)) throw ApiProblem(404,"not-found")
        string("SELECT mime FROM api_artwork WHERE id=?",id) ?: given[id]?.values?.firstOrNull() ?: throw ApiProblem(404,"not-found")
    }
    private suspend fun serveArt(call:ApplicationCall,id:String,size:Int,mime:String) {
        val source=artRoot.resolve(id)
        if(!Files.isRegularFile(source)) throw ApiProblem(404,"not-found")
        var bytes=Files.readAllBytes(source)
        var type=mime
        if(size>0) {
            val original=ImageIO.read(ByteArrayInputStream(bytes)) ?: throw ApiProblem(500,"server-error")
            if(original.width>size||original.height>size) { bytes=Artwork.encodeJpeg(Artwork.scale(original,size));type="image/jpeg" }
        }
        val tag="\"${ctx.journal.instanceId}.${hash(bytes)}\""
        call.response.headers.append(HttpHeaders.ETag,tag);call.response.headers.append(HttpHeaders.Vary,"Authorization")
        if(call.request.headers[HttpHeaders.IfNoneMatch]==tag) {
            call.response.headers.append(HttpHeaders.CacheControl,"private, max-age=31536000, immutable")
            call.respond(HttpStatusCode.NotModified)
        } else {
            val variant=if(size==0) source else artRoot.resolve("${id}_${size}_${hash(bytes)}")
            if(!Files.exists(variant)) Files.write(variant,bytes)
            serveFile(call,variant,ContentType.parse(type),"private, max-age=31536000, immutable")
        }
    }
}
private suspend fun serveFile(call:ApplicationCall,path:Path,type:ContentType,cache:String="private, no-store") {
    val length=Files.size(path)
    val range=call.request.headers[HttpHeaders.Range]?.let { com.legitimateapps.dulcet.server.api.parseRange(it,length) }
    call.response.headers.append(HttpHeaders.AcceptRanges,"bytes")
    call.response.headers.append(HttpHeaders.CacheControl,cache)
    if(range!=null && (range.first<0 || range.first>=length || range.last<range.first)) {
        call.response.headers.append(HttpHeaders.ContentRange,"bytes */$length")
        throw ApiProblem(416,"range-not-satisfiable","Unsatisfiable byte range")
    }
    val start=range?.first ?: 0
    val count=range?.let { it.last-it.first+1 } ?: length
    if(range!=null) call.response.headers.append(HttpHeaders.ContentRange,"bytes ${range.first}-${range.last}/$length")
    if(call.request.httpMethod==HttpMethod.Head) {
        call.respond(object:OutgoingContent.NoContent() {
            override val contentType=type
            override val contentLength=count
            override val status=if(range!=null) HttpStatusCode.PartialContent else HttpStatusCode.OK
        })
        return
    }
    call.respond(object:OutgoingContent.WriteChannelContent() {
        override val contentType=type
        override val contentLength=count
        override val status=if(range!=null) HttpStatusCode.PartialContent else HttpStatusCode.OK
        override suspend fun writeTo(channel:ByteWriteChannel) = withContext(Dispatchers.IO) {
            RandomAccessFile(path.toFile(),"r").use { file ->
                file.seek(start);var left=count;val buffer=ByteArray(65536)
                while(left>0) {val n=file.read(buffer,0,minOf(left,buffer.size.toLong()).toInt());if(n<0)break;channel.writeFully(buffer,0,n);left-=n}
            }
        }
    })
}
