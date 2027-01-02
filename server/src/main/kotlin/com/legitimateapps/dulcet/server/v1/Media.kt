package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.media.RequestFiles
import com.legitimateapps.dulcet.server.media.RequestFiles.Art
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.PasswordVault
import com.legitimateapps.dulcet.server.media.Artwork
import com.legitimateapps.dulcet.server.media.OutputFormat
import com.legitimateapps.dulcet.server.media.SourceIdentity
import com.legitimateapps.dulcet.server.media.TranscodeBusyException
import com.legitimateapps.dulcet.server.media.transcodePath
import com.legitimateapps.dulcet.server.musicFile
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import com.legitimateapps.dulcet.server.db.Db
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class ApiMedia(private val ctx:ServerContext) {
    private companion object { const val RETRY_NANOS=60_000_000_000L; const val KEPT_SOURCES=100_000 }
    private val key=PasswordVault.keyFromDataFolder(ctx.config.dataFolder)
    private val artRoot=ctx.config.dataFolder.resolve("cache/api-artwork")
    val pictureFolder:Path get()=artRoot
    init {
        Files.createDirectories(artRoot)
        ctx.db.write {
            execute("CREATE TABLE IF NOT EXISTS api_artwork(id TEXT PRIMARY KEY,mime TEXT NOT NULL)")
            execute("CREATE TABLE IF NOT EXISTS api_artwork_source(key TEXT PRIMARY KEY,artwork_id TEXT NOT NULL REFERENCES api_artwork(id) ON DELETE CASCADE,mime TEXT NOT NULL)")
            execute("CREATE INDEX IF NOT EXISTS api_artwork_source_id ON api_artwork_source(artwork_id)")
            execute("CREATE TABLE IF NOT EXISTS api_artwork_item(artwork_id TEXT NOT NULL REFERENCES api_artwork(id) ON DELETE CASCADE,type TEXT NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(artwork_id,type,item_id))")
            execute("CREATE TABLE IF NOT EXISTS api_artwork_playlist(artwork_id TEXT NOT NULL REFERENCES api_artwork(id) ON DELETE CASCADE,playlist_id TEXT NOT NULL,folders TEXT NOT NULL,PRIMARY KEY(artwork_id,playlist_id,folders))")
            execute("CREATE TABLE IF NOT EXISTS api_artwork_grant(parent TEXT NOT NULL,user_id TEXT NOT NULL,id TEXT NOT NULL,size INTEGER NOT NULL,expires INTEGER NOT NULL,PRIMARY KEY(parent,user_id,id,size))")
            // Files that have no picture after all, so that reading ahead asks each of them once.
            execute("CREATE TABLE IF NOT EXISTS api_artwork_none(key TEXT PRIMARY KEY) WITHOUT ROWID")
        }
    }
    private class Bounded<K,V>(private val limit:Int):LinkedHashMap<K,V>(16,0.75f,true) { override fun removeEldestEntry(eldest:Map.Entry<K,V>)=size>limit }
    private val known:MutableMap<String,Art> = java.util.Collections.synchronizedMap(Bounded(50_000))
    /** The placeholder for a picture that could not be read just now, so that the next few answers do not each try. */
    private val unreadable:MutableMap<String,Pair<Art,Long>> = java.util.Collections.synchronizedMap(Bounded(10_000))
    private fun ready(key:String):Art? = (known[key] ?: unreadable[key]?.takeIf { System.nanoTime()<it.second }?.first)?.takeIf(::kept)
    private fun remembered(key: String): Art? {
        ready(key)?.let { return it }
        val art = ctx.db.read {
            single("SELECT artwork_id,mime FROM api_artwork_source WHERE key=?", key) {
                Art(it.string("artwork_id"), it.string("mime"))
            }
        } ?: return null
        if (kept(art)) {
            known[key] = art
            return art
        }
        ctx.db.later("missing-art" to art.id) {
            if (!kept(art)) execute("DELETE FROM api_artwork_source WHERE artwork_id=?", art.id)
        }
        return null
    }

    private fun remember(key: String, art: Art) {
        known[key] = art
        ctx.db.later("art-source" to key) { saveSources(mapOf(key to art)) }
    }

    private fun Db.Session.saveSources(read: Map<String, Art>) {
        for ((key, art) in read) {
            execute("INSERT OR IGNORE INTO api_artwork VALUES(?,?)", art.id, art.mime)
            execute("INSERT OR REPLACE INTO api_artwork_source VALUES(?,?,?)", key, art.id, art.mime)
        }
        if (read.isNotEmpty()) {
            val excess = long("SELECT COUNT(*) FROM api_artwork_source") - KEPT_SOURCES
            if (excess > 0) execute("DELETE FROM api_artwork_source WHERE rowid IN (SELECT rowid FROM api_artwork_source ORDER BY rowid LIMIT ?)", excess)
        }
    }

    /** What each picture was given out for that the database does not say yet: that waits until nobody is writing. */
    private val given:MutableMap<String,java.util.concurrent.ConcurrentHashMap<Pair<String,String>,String>> = java.util.Collections.synchronizedMap(Bounded(20_000))
    /** For a playlist's picture that somebody got who may not hear everything: the folders its covers are from. */
    private val givenPlaylist:MutableMap<Pair<String,String>,java.util.concurrent.ConcurrentHashMap<String,Boolean>> = java.util.Collections.synchronizedMap(Bounded(20_000))
    suspend fun <T> withCovers(answer:()->T):T = RequestFiles.answer(answer)

    private fun nonEmpty(path:Path)=Files.isRegularFile(path) && runCatching { Files.size(path)>0 }.getOrDefault(false)
    private fun kept(art:Art)=nonEmpty(artRoot.resolve(art.id))
    private fun keep(original:Artwork.Original):Art {
        val (image,found)=original.load()
        val art=store(image)
        if(found && image.contentType.startsWith("image/")) remember(original.key,art) else unreadable[original.key]=art to System.nanoTime()+RETRY_NANOS
        return art
    }
    /** The picture kept for this file as it is, whoever it was read for. */
    internal fun picture(key:String):ByteArray? {
        val art=known[key] ?: ctx.db.read { single("SELECT artwork_id,mime FROM api_artwork_source WHERE key=?",key) { Art(it.string("artwork_id"),it.string("mime")) } } ?: return null
        return Artwork.readBounded(artRoot.resolve(art.id))
    }
    /** Reads a picture nobody has asked for, for [saveAhead]; null when the file has none. Throws when it can't be read or kept. */
    internal fun readAhead(original:Artwork.Original):Art? = original.loadOrThrow()?.takeIf { it.contentType.startsWith("image/") }?.let(::store)
    /** Forgets the pictures whose file is gone, as when the cache was emptied, so that they are read again. */
    internal fun forgetMissing() {
        val there=Files.list(artRoot).use { files -> files.map { it.fileName.toString() }.toList().toHashSet() }
        val gone=ctx.db.read { query("SELECT DISTINCT artwork_id FROM api_artwork_source") { it.string("artwork_id") } }.filter { it !in there && !Files.exists(artRoot.resolve(it)) }
        if(gone.isNotEmpty()) ctx.db.write { batch("DELETE FROM api_artwork_source WHERE artwork_id=?",gone.map { listOf(it) }) }
    }
    /** Stores what was [read] ahead, and which keys have [none], in one write. */
    internal fun saveAhead(read:Map<String,Art>,none:Collection<String>) = ctx.db.write {
        saveSources(read)
        none.forEach { execute("INSERT OR IGNORE INTO api_artwork_none VALUES(?)",it) }
    }
    internal fun freeSpace():Long = Files.getFileStore(artRoot).usableSpace
    private fun writeAtomic(path:Path,bytes:ByteArray) {
        val tmp=Files.createTempFile(artRoot,"art-",".tmp")
        try { Files.write(tmp,bytes);Files.move(tmp,path,java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE) } finally { runCatching { Files.deleteIfExists(tmp) } }
    }
    private fun store(image:com.legitimateapps.dulcet.server.media.Image):Art {
        val art=Art("img_${hash(image.bytes)}",image.contentType)
        val path=artRoot.resolve(art.id)
        if(image.contentType.startsWith("image/") && !nonEmpty(path)) writeAtomic(path,image.bytes)
        return art
    }

    fun artworkRef(id:String,p:Principal):JsonObject? {
        val files=RequestFiles.current
        if(files==null && ctx.db.heldByCurrentThread()) return null
        val art=try {
            val original=ctx.artwork.original(id,p.user) ?: return null
            remembered(original.key) ?: files?.pictures?.get(original.key) { ready(original.key) ?: keep(original) } ?: keep(original)
        } catch (_:RequestFiles.Missing) { return null }
        if(!art.mime.startsWith("image/")) return null
        val type=ctx.apiCatalog.kind(id) ?: return null
        val item=type to id
        val scope=if(type=="playlist" && !ctx.access.isUnrestricted(p.user.id)) ctx.db.read { playlistFolders(id,p.user.id) } else null
        if(scope!=null) givenPlaylist.computeIfAbsent(art.id to id) { java.util.concurrent.ConcurrentHashMap() }[scope]=true
        val storedItem=ctx.db.read { long("SELECT COUNT(*) FROM api_artwork_item WHERE artwork_id=? AND type=? AND item_id=?",art.id,type,id)>0 }
        val storedScope=scope==null || ctx.db.read { long("SELECT COUNT(*) FROM api_artwork_playlist WHERE artwork_id=? AND playlist_id=? AND folders=?",art.id,id,scope)>0 }
        if(storedItem && storedScope) { given[art.id]?.remove(item); if(scope!=null) givenPlaylist[art.id to id]?.remove(scope) }
        else {
            given.computeIfAbsent(art.id) { java.util.concurrent.ConcurrentHashMap() }[item]=art.mime
            ctx.db.later("artwork" to Triple(art.id,item,scope)) {
                // Cache files can outlive a rolled-back transaction; restore their database metadata.
                execute("INSERT OR IGNORE INTO api_artwork VALUES(?,?)",art.id,art.mime)
                execute("INSERT OR IGNORE INTO api_artwork_item VALUES(?,?,?)",art.id,type,id)
                if(scope!=null) execute("INSERT OR IGNORE INTO api_artwork_playlist VALUES(?,?,?)",art.id,id,scope)
            }
        }
        return j("id" to art.id)
    }
    private fun sign(bytes:ByteArray)=Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key,"HmacSHA256"));doFinal(bytes) }
    /** Until when the address of a picture given out lately is good, because the row that says so waits until nobody is writing. */
    private val granted:MutableMap<List<Any>,Long> = java.util.Collections.synchronizedMap(Bounded(50_000))
    internal fun forgetGrants() { granted.clear() }
    private fun grant(p:Principal,kind:String,id:String,size:Int=0,output:JsonObject?=null):Pair<String,Long> {
        val now=System.currentTimeMillis()
        val maximum=ctx.db.read { single("WITH RECURSIVE parents(id,parent_id,expires) AS (SELECT id,parent_id,expires FROM api_grant WHERE id=? UNION ALL SELECT g.id,g.parent_id,g.expires FROM api_grant g JOIN parents p ON g.id=p.parent_id) SELECT MIN(expires) AS deadline FROM parents",p.tokenId) { it.longOrNull("deadline") } } ?: Long.MAX_VALUE
        fun Db.Session.saved()=long("SELECT expires FROM api_artwork_grant WHERE parent=? AND user_id=? AND id=? AND size=?",p.tokenId,p.user.id,id,size).takeIf { it>now }
        val expires=if(kind=="artwork") ctx.db.read { saved() } ?: listOf(p.tokenId,p.user.id,id,size).let { address ->
            // The first to ask decides, so that one picture keeps one address while it is good.
            granted.compute(address) { _,until -> until?.takeIf { it>now } ?: minOf(now+ctx.testing.artworkTtlSeconds*1000,maximum) }!!.also { until ->
                ctx.db.later("grant" to address) { execute("INSERT OR REPLACE INTO api_artwork_grant VALUES(?,?,?,?,?)",p.tokenId,p.user.id,id,size,until) }
            }
        } else minOf(now+ctx.testing.mediaTtlSeconds*1000,maximum)
        val payload=j("instance" to ctx.journal.instanceId,"parent" to p.tokenId,"user" to p.user.id,"kind" to kind,"id" to id,"size" to size,"expires" to expires)
        val signed=if(output==null) payload else JsonObject(payload+("output" to output))
        val encoded=Base64.getUrlEncoder().withoutPadding().encodeToString(signed.toString().toByteArray())
        return "$encoded.${Base64.getUrlEncoder().withoutPadding().encodeToString(sign(encoded.toByteArray()))}" to expires
    }
    private fun requiredScope(kind:String)=when(kind) {"artwork"->"catalog:read";"original","transcode"->"media:read";else->throw ApiProblem(403,"media-grant-expired")}
    private fun activeGrant(parent:String,kind:String):Boolean=requiredScope(kind) in (ctx.apiAuth.currentScopes(parent) ?: emptySet())
    private fun decode(grant:String):JsonObject {
        try {
            val parts=grant.split('.')
            if(parts.size!=2 || !MessageDigest.isEqual(sign(parts[0].toByteArray()),Base64.getUrlDecoder().decode(parts[1]))) throw ApiProblem(403,"media-grant-expired")
            val value=Json.parseToJsonElement(Base64.getUrlDecoder().decode(parts[0]).decodeToString()).jsonObject
            val kind=value["kind"]!!.jsonPrimitive.content;val parent=value["parent"]!!.jsonPrimitive.content
            if(value["instance"]!!.jsonPrimitive.content!=ctx.journal.instanceId || value["expires"]!!.jsonPrimitive.long<=System.currentTimeMillis() || !activeGrant(parent,kind)) throw ApiProblem(403,"media-grant-expired")
            return value
        } catch(e:ApiProblem) {throw e} catch(_:Exception) {throw ApiProblem(403,"media-grant-expired")}
    }
    private data class Audio(val path:Path,val mime:String,val format:JsonObject,val size:Long)
    private fun source(id:String,userId:String):Audio = ctx.db.read {
        if(!ctx.access.canReadCatalog(userId,"track",id)) throw ApiProblem(404,"not-found")
        single("SELECT * FROM track WHERE id=?",id) { row -> Triple(row.string("path"),row.string("content_type"),j("codec" to row.string("codec"),"container" to container(row.string("suffix")),"bitrate" to row.long("bitrate")*1000,"size" to row.long("size"),"duration" to (row.double("duration")*1000).toLong(),"sampleRate" to row.intOrNull("sample_rate"),"bitDepth" to row.intOrNull("bit_depth"),"channels" to row.intOrNull("channels"))) }
    }?.let { row ->
        val path=ctx.config.musicFolder.resolve(row.first)
        val file=try {
            checkNotNull(RequestFiles.current).audio.get(path) {
                musicFile(ctx.config.musicFolder,path)?.let { it to Files.size(it) }
            }
        } catch (missing:RequestFiles.Missing) {
            if (RequestFiles.current?.lastRound == true) throw ApiProblem(404,"not-found")
            throw missing
        }
        file?.let { Audio(it.first,row.second,row.third,it.second) }
    } ?: throw ApiProblem(404,"not-found")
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
                val bucket=if(kind=="artwork") Artwork.bucketSize(size) else 0
                    if(kind=="original") { if(!ctx.access.download(p.user.id)) throw ApiProblem(403,"permission-denied");try { source(id,p.user.id) } catch (_:RequestFiles.Missing) { return@map JsonNull } } else if(!visibleArtwork(p.user.id,id)) throw ApiProblem(404,"not-found")
                val (token,expires)=grant(p,kind,id,bucket)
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
            val source=source(id,p.user.id);val audio=source.format
            val duration=audio.getValue("duration").jsonPrimitive.long
            if(start>0 && start>=duration) throw ApiProblem(422,"no-compatible-format")
            val cap=profile["maxBitrate"]?.jsonPrimitive?.longOrNull
            val reasons=direct.map { raw ->
                val fmt=raw.jsonObject
                when {
                    fmt["container"]!=audio["container"] -> listOf("containerNotSupported")
                    fmt["codec"]!=audio["codec"] -> listOf("codecNotSupported")
                    else -> listOf("sampleRate","bitDepth","channels").mapNotNull { field ->
                        val limit=fmt["max"+field.replaceFirstChar { it.uppercase() }]?.jsonPrimitive?.intOrNull
                        if(limit!=null && (audio[field]?.jsonPrimitive?.intOrNull ?: 0)>limit) "${field}AboveLimit" else null
                    }
                }
            }.minByOrNull { it.size }.orEmpty().toMutableList()
            if(direct.isEmpty()) reasons.add("containerNotSupported")
            if(cap!=null && audio.getValue("bitrate").jsonPrimitive.long>cap) reasons.add("bitrateAboveLimit")
            if(start>0) reasons.add("startOffset")
            val output=if(reasons.isEmpty()) null else {
                (profile["transcodeTargets"] as? JsonArray).orEmpty().firstNotNullOfOrNull { target ->
                    chooseOutput(target.jsonObject,audio,cap,start)
                } ?: throw ApiProblem(422,"no-compatible-format")
            }
            val (token,expires)=grant(p,if(output==null) "original" else "transcode",id,output=output)
            val plan=j("id" to UUID.randomUUID().toString(),"trackId" to id,"url" to "dulcet/v1/media/$token","expiresAt" to iso(expires),
                "durationMs" to duration,"streamDurationMs" to duration-start,"lengthExact" to (output==null),"byteRanges" to true)
            val stream=if(output==null) j("mode" to "direct","mimeType" to source.mime,"container" to audio["container"],
                "codec" to audio["codec"],"bitrate" to audio["bitrate"],"offsetMs" to 0,"contentLength" to source.size)
            else JsonObject(output+j("mode" to "transcode","reasons" to reasons,"contentLength" to null))
            call.header(HttpHeaders.CacheControl,"no-store")
            call.send(JsonObject(plan+stream))
        }
        plain.get("/media/{grant}") { serveGrant(call) }
        plain.head("/media/{grant}") { serveGrant(call) }
    }
    private fun chooseOutput(target:JsonObject,audio:JsonObject,cap:Long?,start:Long):JsonObject? {
        val format=OutputFormat.forProfile(target["container"]?.jsonPrimitive?.content ?: return null,
            target["codec"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return null) ?: return null
        val channels=minOf(2,audio["channels"]?.jsonPrimitive?.intOrNull ?: 2,target["maxChannels"]?.jsonPrimitive?.intOrNull ?: 2)
        val maxRate=target["maxSampleRate"]?.jsonPrimitive?.intOrNull ?: Int.MAX_VALUE
        val sourceRate=audio["sampleRate"]?.jsonPrimitive?.intOrNull ?: 44_100
        val depth=target["maxBitDepth"]?.jsonPrimitive?.intOrNull ?: 24
        if(channels<1 || depth<1 || (cap!=null && cap<8_000)) return null
        val rate=when(format) {
            OutputFormat.OPUS -> if(maxRate>=48_000) 48_000 else return null
            OutputFormat.FLAC -> if(maxRate>=8_000 && depth>=16 && cap==null) minOf(sourceRate,maxRate,192_000) else return null
            else -> listOf(48_000,44_100,32_000,24_000,22_050,16_000,12_000,11_025,8_000)
                .firstOrNull { it<=maxRate && it<=sourceRate } ?: return null
        }
        val limit=minOf(256L,(cap ?: 256_000)/1000).toInt()
        val bitrate=when(format) {
            OutputFormat.FLAC -> null
            OutputFormat.MP3 -> {
                val rates=if(rate>=32_000) com.legitimateapps.dulcet.server.media.Mp3Layout.rates else listOf(8,16,24,32,40,48,56,64,80,96,112,128,144,160)
                rates.lastOrNull { it<=limit } ?: return null
            }
            else -> limit.takeIf { it>=8 } ?: return null
        }
        return buildJsonObject {
            put("container",format.container);put("codec",format.codec);put("mimeType",format.contentType);put("offsetMs",start)
            if(bitrate!=null) put("bitrate",bitrate*1000)
            put("channels",channels);put("sampleRate",rate)
            if(format==OutputFormat.FLAC && depth<24) put("bitDepth",16)
        }
    }

    private suspend fun serveGrant(call:ApplicationCall) {
        val (value,file)=withCovers { ctx.db.read {
            val value=decode(call.parameters["grant"]!!);val id=value["id"]!!.jsonPrimitive.content;val user=value["user"]!!.jsonPrimitive.content
            value to if(value["kind"]!!.jsonPrimitive.content=="artwork") artwork(user,id) to null else null to source(id,user)
        } }
        val parent=value["parent"]!!.jsonPrimitive.content;val kind=value["kind"]!!.jsonPrimitive.content
        val stillIn={ activeGrant(parent,kind) }
        val song=file.second
        when {
            song==null -> serveArt(call,value["id"]!!.jsonPrimitive.content,value["size"]!!.jsonPrimitive.int,file.first!!)
            kind=="transcode" -> serveConversion(call,song.path,value.getValue("output").jsonObject,stillIn)
            else -> serveFile(call,song.path,ContentType.parse(song.mime),songs=ctx.wholeSongs,stillIn=stillIn)
        }
    }

    private suspend fun serveConversion(call:ApplicationCall,path:Path,output:JsonObject,stillIn:()->Boolean):Unit = withContext(Dispatchers.IO) {
        val format=OutputFormat.forProfile(output.getValue("container").jsonPrimitive.content,output.getValue("codec").jsonPrimitive.content)!!
        val kbps=(output["bitrate"]?.jsonPrimitive?.int ?: 0)/1000
        val channels=output.getValue("channels").jsonPrimitive.int
        val rate=output.getValue("sampleRate").jsonPrimitive.int
        val bits=output["bitDepth"]?.jsonPrimitive?.int
        val start=output.getValue("offsetMs").jsonPrimitive.long
        val identity=SourceIdentity.read(path)
        val target=transcodePath(ctx.transcodeCache,path,"${identity.stamp}|$start|$rate|$bits",format,kbps,channels,null,0).path
        Files.createDirectories(target.parent)
        try {
            ctx.transcoder.convert(path,target,format,kbps,channels,startMs=start,sampleRate=rate,bitDepth=bits,identity=identity) {
                ctx.wholeSongs.Conversion(path).apply { start() }
            }
        } catch(_:TranscodeBusyException) {
            call.response.headers.append(HttpHeaders.RetryAfter,"1")
            throw ApiProblem(429,"rate-limited")
        } catch(_:java.util.concurrent.TimeoutException) { throw ApiProblem(504,"server-error") }
        if(!stillIn()) throw ApiProblem(403,"media-grant-expired")
        if(!ctx.mp3Cache.serveCached(target) {
            serveFile(call,target,ContentType.parse(format.contentType),cached=it,stillIn=stillIn)
        }) throw ApiProblem(500,"server-error")
    }
    /** The folders that the covers are from which [userId] is shown on this playlist. */
    private fun Db.Session.playlistFolders(playlistId:String,userId:String):String {
        val covers=ctx.playlistPictures.covers(playlistId,userId)
        val pred=ctx.access.catalogPredicate(userId,"track","t")
        val folders=covers.flatMapTo(LinkedHashSet()) { cover ->
            if(cover.startsWith("mf-")) query("SELECT CAST(folder_id AS TEXT) AS f FROM track WHERE id=?",cover.removePrefix("mf-")) { it.string("f") }
            else {
                val album=cover.removePrefix("al-")
                val (folderArt,artTrack)=single("SELECT folder_art,art_track_id FROM album WHERE id=?",album) { it.stringOrNull("folder_art") to it.stringOrNull("art_track_id") } ?: (null to null)
                val fromDir=folderArt?.let { art -> query("SELECT DISTINCT CAST(t.folder_id AS TEXT) AS f FROM track t WHERE t.album_id=? AND t.parent_dir=? AND $pred",album,Path.of(art).parent?.toString().orEmpty()) { it.string("f") } }.orEmpty()
                fromDir.ifEmpty {
                    artTrack?.takeIf { ctx.access.canReadCatalog(userId,"track",it) }?.let { query("SELECT CAST(folder_id AS TEXT) AS f FROM track WHERE id=?",it) { r -> r.string("f") } }
                        ?: query("SELECT CAST(t.folder_id AS TEXT) AS f FROM track t WHERE t.album_id=? AND t.has_embedded_art=1 AND $pred ORDER BY t.id LIMIT 1",album) { it.string("f") }
                }
            }
        }
        return folders.sorted().joinToString(",")
    }
    private fun visibleArtwork(userId:String,id:String):Boolean = ctx.db.read {
        (query("SELECT type,item_id FROM api_artwork_item WHERE artwork_id=?",id) { it.string("type") to it.string("item_id") }+given[id].orEmpty().keys).distinct()
            .any { (type,item) ->
                if(type!="playlist") ctx.access.canReadCatalog(userId,type,item)
                else ctx.access.playlists.may(userId,item,com.legitimateapps.dulcet.server.auth.PlaylistAction.Read) && (
                    ctx.access.isUnrestricted(userId) || run {
                        val allowed=ctx.access.sourceIds(userId)
                        (query("SELECT folders FROM api_artwork_playlist WHERE artwork_id=? AND playlist_id=?",id,item) { it.string("folders") }+givenPlaylist[id to item].orEmpty().keys)
                            .any { folders -> folders.split(',').filter(String::isNotEmpty).all { it in allowed } }
                    }
                )
            }
    }
    /** The type of a picture [userId] may see. */
    private fun artwork(userId:String,id:String):String = ctx.db.read {
        if(!visibleArtwork(userId,id)) throw ApiProblem(404,"not-found")
        string("SELECT mime FROM api_artwork WHERE id=?",id) ?: given[id]?.values?.firstOrNull() ?: throw ApiProblem(404,"not-found")
    }
    private suspend fun serveArt(call:ApplicationCall,id:String,size:Int,mime:String) {
        val source=artRoot.resolve(id)
        if(!nonEmpty(source)) throw ApiProblem(404,"not-found")
        val bucket=Artwork.bucketSize(size)
        val cachedVariant=if(bucket>0) artRoot.resolve("${id}_${bucket}.jpg") else null
        var variant=source
        var type=mime
        var bytes=cachedVariant?.let { Artwork.readBounded(it) }?.also { variant=cachedVariant;type="image/jpeg" }
            ?: Artwork.readBounded(source) ?: run {
                val fallback=ctx.artwork.placeholder(bucket.takeIf { it>0 })
                serveFile(call,source,ContentType.parse(fallback.contentType),"private, max-age=${Artwork.STAND_IN_CACHE_SECONDS}",bytes=fallback.bytes)
                return
            }
        if(variant==source) {
            if(Artwork.tooLargePixels(bytes)) {
                val fallback=ctx.artwork.placeholder(bucket.takeIf { it>0 })
                serveFile(call,source,ContentType.parse(fallback.contentType),"private, max-age=${Artwork.STAND_IN_CACHE_SECONDS}",bytes=fallback.bytes)
                return
            } else if(bucket>0) {
                val original=Artwork.decodeImage(bytes) ?: throw ApiProblem(500,"server-error")
                if(original.width>bucket||original.height>bucket) {
                    bytes=Artwork.encodeJpeg(Artwork.scale(original,bucket));type="image/jpeg";variant=cachedVariant!!
                    runCatching { writeAtomic(variant,bytes) }
                }
            }
        }
        val tag="\"${ctx.journal.instanceId}.${hash(bytes)}\""
        call.response.headers.append(HttpHeaders.ETag,tag);call.response.headers.append(HttpHeaders.Vary,"Authorization")
        if(call.request.headers[HttpHeaders.IfNoneMatch]==tag) {
            call.response.headers.append(HttpHeaders.CacheControl,"private, max-age=31536000, immutable")
            call.respond(HttpStatusCode.NotModified)
        } else {
            serveFile(call,variant,ContentType.parse(type),"private, max-age=31536000, immutable",bytes=if(nonEmpty(variant)) null else bytes)
        }
    }
}
private suspend fun serveFile(call:ApplicationCall,path:Path,type:ContentType,cache:String="private, no-store",songs:com.legitimateapps.dulcet.server.media.WholeSongs?=null,bytes:ByteArray?=null,cached:FileChannel?=null,stillIn:()->Boolean={ true }) {
    // By a song's mark a download that was cut off goes on where it stopped, and starts anew when the file has changed since.
    val identity=songs?.let { com.legitimateapps.dulcet.server.media.SourceIdentity.read(path) }
    val length=bytes?.size?.toLong() ?: identity?.size ?: cached?.size() ?: Files.size(path)
    val tag=identity?.tag ?: cached?.let { "\"${path.fileName}-$length\"" }
    val goesOn=tag==null || (call.request.headers[HttpHeaders.IfRange] ?: tag)==tag
    val range=call.request.headers[HttpHeaders.Range]?.takeIf { goesOn }?.let { com.legitimateapps.dulcet.server.api.parseRange(it,length) }
    if(tag!=null) call.response.headers.append(HttpHeaders.ETag,tag)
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
            if(bytes!=null) { channel.writeFully(bytes,start.toInt(),(start+count).toInt()); return@withContext }
            suspend fun copy(readAt:(ByteBuffer,Long)->Int) {
                var left=count;val buffer=ByteArray(65536);var checked=System.nanoTime()
                while(left>0) {
                    val now=System.nanoTime()
                    if(now-checked>=2_000_000_000L) { checked=now; if(!stillIn()) throw java.io.IOException("Signed out while this was being sent") }
                    val n=readAt(ByteBuffer.wrap(buffer,0,minOf(left,buffer.size.toLong()).toInt()),start+count-left);if(n<0)break;channel.writeFully(buffer,0,n);left-=n
                }
            }
            if(cached!=null) copy(cached::read) else if(songs!=null) songs.open(path).use { copy(it::read) } else FileChannel.open(path).use { copy(it::read) }
        }
    })
}
