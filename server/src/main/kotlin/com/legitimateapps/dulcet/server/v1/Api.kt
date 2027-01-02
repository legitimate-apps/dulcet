package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.configuredRoute
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.AttributeKey
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import io.ktor.utils.io.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.Semaphore
import com.legitimateapps.dulcet.server.auth.PasswordVault
import java.util.Base64
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import java.util.UUID

class ApiProblem(val status: Int, val code: String, val detail: String = "", val extra: JsonObject = JsonObject(emptyMap())) : RuntimeException(code)
fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to json(it.value) })
    is Iterable<*> -> JsonArray(value.map(::json))
    else -> error("Unsupported JSON value")
}
fun j(vararg fields: Pair<String, Any?>): JsonObject = JsonObject(fields.associate { it.first to json(it.second) })
fun iso(at: Long): String = DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(Instant.ofEpochMilli(at))
fun hash(text: String): String = hash(text.toByteArray())
fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
val API_SCOPES = setOf("catalog:read", "media:read", "user:read", "user:write", "user:delete", "plays:write", "playlist:make", "dj:make", "devices", "account", "admin", "wish:fulfil", "offline_access")
private val bodyKey = AttributeKey<JsonObject>("dulcet.api.body")
private val contextKey = AttributeKey<ServerContext>("dulcet.api.context")
private val syncKey = AttributeKey<String>("dulcet.api.sync")
private val deferredKey = AttributeKey<Boolean>("dulcet.api.deferred")
private val responseKey = AttributeKey<CachedResponse>("dulcet.api.response")
private val headersKey = AttributeKey<LinkedHashMap<String,String>>("dulcet.api.headers")
private val keepKey = AttributeKey<(CachedResponse)->Unit>("dulcet.api.keep")
private val receivedKey = AttributeKey<Result<String>>("dulcet.api.received")
private val askedKey = AttributeKey<Pair<Principal,List<String>>>("dulcet.api.asked")
internal data class CachedResponse(val body: String, val status: Int, val etag: String?, val headers: JsonObject)

/** A response header; an answer still being made may be made again, so its headers wait with it. */
internal fun ApplicationCall.header(name:String,value:String) {
    if(attributes.getOrNull(deferredKey)==true) attributes.computeIfAbsent(headersKey) { LinkedHashMap() }[name]=value
    else response.headers.append(name,value)
}
/** Answers sent inside [block] are held back, and the last one is returned. */
internal suspend fun ApplicationCall.buffered(block:suspend () -> CachedResponse):CachedResponse {
    attributes.put(deferredKey,true)
    try { return block() } finally { attributes.remove(deferredKey) }
}
/** What has to be stored in the same transaction as the answer, for a POST with an Idempotency-Key; asked for once. */
internal fun ApplicationCall.keeping():((CachedResponse)->Unit)? = attributes.getOrNull(keepKey)?.also { attributes.remove(keepKey) }
internal fun ApplicationCall.startAnswer() { attributes.remove(responseKey);attributes.remove(headersKey) }
internal fun ApplicationCall.finishedAnswer():CachedResponse = attributes.getOrNull(responseKey) ?: throw ApiProblem(500,"server-error")
internal suspend fun ApplicationCall.reply(answer:CachedResponse) {
    attributes.getOrNull(headersKey)?.forEach { (name,value) -> response.headers.append(name,value) }
    if(answer.status in setOf(204,304,308)) respond(HttpStatusCode.fromValue(answer.status)) else respondText(answer.body,ContentType.Application.Json,HttpStatusCode.fromValue(answer.status))
}
/** Reads the body off the network, before a transaction; what is wrong with it is [body]'s to say. */
internal suspend fun ApplicationCall.receiveBody() {
    if(receivedKey !in attributes) attributes.put(receivedKey,try { Result.success(bodyText()) } catch(e:ApiProblem) { Result.failure(e) })
}
private val largeBodySlots = Semaphore(8)
private val largeBodyPeers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
private const val SMALL_BODY_BYTES = 65536
internal sealed interface BodyRead {
    data class Ok(val text: String) : BodyRead
    data object TooLarge : BodyRead
    data object TimedOut : BodyRead
    data object Busy : BodyRead
}
/** A request that names neither a length nor an encoding has no body (RFC 9112, 6.3). Asked for one all the same, the engine waits until the client hangs up. */
internal fun ApplicationRequest.hasBody() = HttpHeaders.ContentLength in headers || HttpHeaders.TransferEncoding in headers
internal suspend fun <T> ApplicationCall.withBodyLimited(
    maxBytes: Int,
    peer: String? = null,
    timeoutMillis: Long? = null,
    authenticated: () -> Boolean = { false },
    use: suspend (BodyRead) -> T,
): T {
    if (!request.hasBody()) return use(BodyRead.Ok(""))
    val length = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (length != null && length > maxBytes) return use(BodyRead.TooLarge)
    val timeoutMs = timeoutMillis ?: if (maxBytes <= SMALL_BODY_BYTES || (length != null && length <= SMALL_BODY_BYTES)) 15_000L else 60_000L
    val peerKey = peer ?: attributes.getOrNull(contextKey)?.config?.clientAddresses?.bucketKey(this) ?: request.local.remoteAddress
    var acquired = false
    var proven: Boolean? = null
    fun admitLarge(): Boolean {
        if (acquired) return true
        if (proven ?: authenticated().also { proven = it }) return true
        if (!largeBodyPeers.add(peerKey)) return false
        if (!largeBodySlots.tryAcquire()) { largeBodyPeers.remove(peerKey); return false }
        acquired = true
        return true
    }
    return try {
        val read = if (length != null && length > SMALL_BODY_BYTES && !admitLarge()) {
            BodyRead.Busy
        } else {
            try {
                withTimeout(timeoutMs) {
                    val channel = receiveChannel()
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = channel.readAvailable(buffer, 0, buffer.size)
                        if (count < 0) break
                        if (bytes.size() + count > maxBytes) return@withTimeout BodyRead.TooLarge
                        if (bytes.size() + count > SMALL_BODY_BYTES && !admitLarge()) return@withTimeout BodyRead.Busy
                        bytes.write(buffer, 0, count)
                    }
                    BodyRead.Ok(bytes.toString(Charsets.UTF_8))
                }
            } catch (_: TimeoutCancellationException) {
                BodyRead.TimedOut
            }
        }
        use(read)
    } finally {
        if (acquired) {
            largeBodyPeers.remove(peerKey)
            largeBodySlots.release()
        }
    }
}
internal suspend fun ApplicationCall.readBodyLimited(maxBytes: Int, authenticated: () -> Boolean = { false }): BodyRead =
    withBodyLimited(maxBytes, authenticated = authenticated) { it }
private fun ApplicationCall.requireBody(read: BodyRead, tooLargeDetail: String): String = when (read) {
    is BodyRead.Ok -> read.text
    BodyRead.TooLarge -> throw ApiProblem(413, "invalid-request", tooLargeDetail)
    BodyRead.TimedOut -> { response.headers.append(HttpHeaders.RetryAfter, "5"); throw ApiProblem(429, "rate-limited", "Request body timed out") }
    BodyRead.Busy -> { response.headers.append(HttpHeaders.RetryAfter, "5"); throw ApiProblem(429, "rate-limited", "Too many large requests") }
}
internal suspend fun ApplicationCall.readFormLimited(maxBytes: Int): Parameters {
    val text = requireBody(readBodyLimited(maxBytes), "Body exceeds limit")
    return Parameters.build {
        for (pair in text.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            fun decode(raw: String) = runCatching { java.net.URLDecoder.decode(raw, Charsets.UTF_8) }.getOrDefault(raw)
            append(decode(if (eq < 0) pair else pair.substring(0, eq)), if (eq < 0) "" else decode(pair.substring(eq + 1)))
        }
    }
}
private suspend fun ApplicationCall.bodyText(): String =
    requireBody(readBodyLimited(1024 * 1024) {
        request.headers[HttpHeaders.Authorization]?.let { attributes.getOrNull(contextKey)?.apiAuth?.authenticate(it) != null } == true
    }, "Body exceeds 1 MiB")
suspend fun ApplicationCall.body(): JsonObject {
    attributes.getOrNull(bodyKey)?.let { return it }
    receiveBody()
    val text=attributes[receivedKey].getOrThrow()
    val result = try { Json.parseToJsonElement(text).jsonObject } catch (_: Exception) { throw ApiProblem(400,"invalid-request","Expected a JSON object") }
    attributes.put(bodyKey, result)
    return result
}
fun ApplicationCall.principal(ctx: ServerContext, vararg scopes: String): Principal {
    val p = ctx.apiAuth.authenticate(request.headers[HttpHeaders.Authorization]) ?: throw ApiProblem(401,"unauthenticated")
    val missing = scopes.filter { it !in p.scopes }
    if (missing.isNotEmpty()) throw ApiProblem(403,"insufficient-scope",extra=j("requiredScopes" to missing))
    attributes.put(askedKey,p to scopes.toList())
    return p
}
fun syncTypes(p: Principal): String = buildList {
    if ("catalog:read" in p.scopes) addAll(listOf("artist","album","track","genre","source"))
    if ("user:read" in p.scopes) addAll(listOf("itemState","playlist","play","queue","wish"))
}.sorted().joinToString(",")
fun ApplicationCall.stamp(ctx: ServerContext, p: Principal) {
    attributes.put(syncKey, ctx.journal.cursor(p.user.id, syncTypes(p)))
}
suspend fun ApplicationCall.send(value: JsonElement, status: Int = 200, etag: String? = null, cacheable:Boolean=true) {
    val ctx = attributes.getOrNull(contextKey)
    val deferred = attributes.getOrNull(deferredKey) == true
    // An answer made outside a transaction, with somebody else's server asked in between, goes only to who may still have it.
    if(!deferred && request.httpMethod==HttpMethod.Get) attributes.getOrNull(askedKey)?.let { (p,scopes) -> ctx?.apiAuth?.live(p,*scopes.toTypedArray()) }
    val effectiveTag = etag ?: if (cacheable && request.httpMethod == HttpMethod.Get && status == 200 && ctx != null) "${ctx.journal.instanceId}.${hash(value.toString())}" else null
    val admin = attributes.getOrNull(askedKey)?.second?.contains("admin") == true
    val quoted = effectiveTag?.let { if (it.startsWith('"')) it else "\"$it\"" }
    if (quoted != null) {
        header(HttpHeaders.ETag, quoted)
        header(HttpHeaders.CacheControl, if (admin) "private, no-store" else "private")
        header(HttpHeaders.Vary, "Authorization")
    } else if (admin && response.headers[HttpHeaders.CacheControl] == null) header(HttpHeaders.CacheControl, "no-store")
    attributes.getOrNull(syncKey)?.let { header("Dulcet-Sync-Cursor",it) }
    if (quoted != null && request.httpMethod == HttpMethod.Get && request.headers[HttpHeaders.IfNoneMatch]?.split(',')?.map(String::trim)?.any { it == quoted || it == "W/$quoted" || it == "*" } == true) {
        attributes.put(responseKey, CachedResponse("",304,quoted,j()))
        if(!deferred) respond(HttpStatusCode.NotModified)
        return
    }
    val sending=response.headers.allValues().entries().map { it.key to it.value.joinToString(",") }+attributes.getOrNull(headersKey).orEmpty().toList()
    attributes.put(responseKey, CachedResponse(value.toString(),status,quoted,j(*sending.map { (name,sent) -> name to sent.let { value -> if(name.equals(HttpHeaders.Location,true) && configuredRoute()!=null) value.removePrefix(origin()) else value } }.toTypedArray())))
    if (deferred) return
    if(status == 204) respond(HttpStatusCode.NoContent) else respondText(value.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(status))
}
suspend fun ApplicationCall.problem(error: ApiProblem) {
    if (error.status == 401) response.headers.append(HttpHeaders.WWWAuthenticate,"Bearer")
    if (error.status == 429 && response.headers[HttpHeaders.RetryAfter]==null) response.headers.append(HttpHeaders.RetryAfter,"60")
    respondText((j("type" to "urn:dulcet:problem:${error.code}","title" to error.code.replace('-',' '),"status" to error.status) + error.extra + if(error.detail.isNotEmpty()) j("detail" to error.detail) else emptyMap()).let(::JsonObject).toString(), ContentType.parse("application/problem+json"), HttpStatusCode.fromValue(error.status))
}

/** Address and authenticated identity buckets; never use credentials as a log or storage key. */
class ApiLimiter(var maxRequests: Int = 600, private val clock: () -> Long = System::currentTimeMillis) {
    private val buckets = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
    fun check(key: String) {
        val minute = clock()/60000
        val value = buckets.compute(key) { _, old -> if(old?.first==minute) minute to old.second+1 else minute to 1 }!!
        if (value.second > maxRequests) throw ApiProblem(429,"rate-limited")
        if (buckets.size > 10000) buckets.entries.removeIf { it.value.first < minute }
    }
}

class DulcetApi(private val ctx: ServerContext) {
    val limiter = ApiLimiter()
    private val posts = Mutex()
    private val vault = PasswordVault.fromDataFolder(ctx.config.dataFolder)
    private val scans=ApiScans(ctx)
    init { ctx.db.write { execute("CREATE TABLE IF NOT EXISTS api_idempotency(user_id TEXT NOT NULL,key TEXT NOT NULL,fingerprint TEXT NOT NULL,status INTEGER NOT NULL,body TEXT NOT NULL,headers TEXT NOT NULL,at INTEGER NOT NULL,PRIMARY KEY(user_id,key))") } }
    fun install(route: Route, mountPrefix: String) {
        route.intercept(ApplicationCallPipeline.Call) {
            call.attributes.put(contextKey,ctx)
            val path = call.request.path().removePrefix(mountPrefix)
            val isTest = path.startsWith("/dulcet/v1/admin/test/")
            val isApi = path=="/dulcet/v1" || path.startsWith("/dulcet/v1/")
            if (!isApi) {
                try { ctx.testing.checkLimit(call) } catch(e:ApiProblem) { call.problem(e);finish();return@intercept }
                if(path.startsWith("/.well-known/")) {
                    call.response.headers.append("Access-Control-Allow-Origin","*")
                    call.response.headers.append("Access-Control-Expose-Headers","ETag, Location, Retry-After")
                }
                proceed(); return@intercept
            }
            try {
                call.response.headers.append("Access-Control-Allow-Origin","*")
                call.response.headers.append("Access-Control-Expose-Headers","ETag, Location, Retry-After, Dulcet-Sync-Cursor, Deprecation, Sunset, RateLimit, RateLimit-Policy, Mcp-Session-Id")
                if(path=="/dulcet/v1/mcp") ctx.apiMcp.validateOrigin(call)
                if(call.request.httpMethod==HttpMethod.Options) {
                    call.response.headers.append("Access-Control-Allow-Methods","GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS")
                    call.response.headers.append("Access-Control-Allow-Headers","Authorization, Content-Type, Idempotency-Key, If-Match, If-None-Match, Last-Event-ID, Dulcet-Device-Id, Dulcet-Action-Time, Range, Mcp-Session-Id, MCP-Protocol-Version")
                    call.respond(HttpStatusCode.NoContent); finish(); return@intercept
                }
                if(!isTest) ctx.testing.checkLimit(call)
                // Unknown parameters are ignored; credential names and recognizable bearer values are refused.
                if (call.request.queryParameters.names().any { it.lowercase() in setOf("token","access_token","refresh_token","api_key","apikey","authorization","password","p","t","s") } || call.request.queryParameters.entries().any { (_,values) -> values.any { value -> listOf("dulcet_pat_","dulcet_at_","dulcet_rt_").any(value::startsWith) } }) {
                    if(call.request.headers[HttpHeaders.Authorization]==null) throw ApiProblem(401,"unauthenticated")
                    throw ApiProblem(400,"invalid-request","Credentials require an Authorization header")
                }
                if(!isTest) limiter.check("ip:"+ctx.config.clientAddresses.bucketKey(call))
                if(!isTest) call.request.headers[HttpHeaders.Authorization]?.let { h -> ctx.apiAuth.authenticate(h)?.let { limiter.check("user:"+it.user.id) } }
                call.request.headers["Dulcet-Device-Id"]?.let { device -> ctx.apiAuth.authenticate(call.request.headers[HttpHeaders.Authorization])?.let { p -> ctx.apiQueue.seen(p.user.id,device) } }
                val key = call.request.headers["Idempotency-Key"].takeIf { call.request.httpMethod==HttpMethod.Post }
                val webhookTest=path.startsWith("/dulcet/v1/webhooks/") && path.endsWith("/test")
                // Whoever signs in with a password has no token yet to keep a retry by.
                if(key == null || isTest || path.startsWith("/dulcet/v1/dj/") || path=="/dulcet/v1/mcp" || path=="/dulcet/v1/session" || webhookTest) {
                    // Ping owns its durable retry result; serialize the shared key namespace
                    // without holding SQLite during outbound delivery.
                    if(key!=null && webhookTest) {
                        posts.lock()
                        try { proceed() } finally { posts.unlock() }
                    } else proceed()
                    return@intercept
                }
                try { UUID.fromString(key) } catch (_:Exception) { throw ApiProblem(400,"invalid-request","Idempotency-Key must be a UUID") }
                val operation=path.removePrefix("/dulcet/v1")
                val scopes=when {
                    operation=="/me/wishes/cancellations" -> arrayOf("user:delete")
                    operation=="/me/wishes" || operation.startsWith("/me/wishes/") || operation=="/discover/rejected-matches" -> arrayOf("user:write")
                    operation=="/me/tokens" || operation=="/me/password" -> arrayOf("account")
                    operation=="/playlists" || operation=="/me/batch" || operation.startsWith("/playlists/") -> if(operation=="/me/batch") emptyArray() else arrayOf("user:write")
                    operation=="/me/plays" -> arrayOf("plays:write")
                    operation.startsWith("/me/playlist-") -> arrayOf("user:write")
                    operation=="/playback/decisions" -> arrayOf("media:read")
                    operation.startsWith("/admin/") || operation=="/users" -> arrayOf("admin")
                    operation.startsWith("/wish-jobs") -> arrayOf("wish:fulfil")
                    operation.startsWith("/me/queue") -> arrayOf("user:write")
                    operation.startsWith("/webhooks") -> arrayOf("account")
                    else -> emptyArray()
                }
                val p = call.principal(ctx,*scopes)
                if(operation.startsWith("/me/wishes") || operation=="/discover/rejected-matches")ctx.apiWishlist.requireEnabled(operation)
                val body = if(operation=="/admin/scans" && (call.request.headers["Content-Length"]=="0" || call.request.headers["Content-Type"]==null)) j() else call.body()
                val fingerprint = hash(p.tokenId+"|"+p.scopes.sorted().joinToString(" ")+"|"+operation + "|" + body.toString())
                posts.lock()
                try {
                    val saved = ctx.db.read { ctx.apiAuth.live(p,*scopes);single("SELECT * FROM api_idempotency WHERE user_id=? AND key=? AND at>=?",p.user.id,key,System.currentTimeMillis()-86400000) { Triple(it.string("fingerprint"),it.int("status"),it.string("body") to it.string("headers")) } }
                    if(saved!=null) {
                        if(saved.first!=fingerprint) throw ApiProblem(422,"idempotency-key-reused")
                        if(operation=="/me/queue/commands") ctx.apiEvents.requireSent(p.user.id,body.getValue("id").jsonPrimitive.content)
                        if(operation=="/me/wishes") {
                            call.reply(call.buffered { ctx.whole(true) {
                                call.startAnswer()
                                ctx.apiWishlist.replayAdd(call,ctx.apiAuth.live(p,*scopes),body)
                                call.finishedAnswer()
                            } })
                            finish();return@intercept
                        }
                        Json.parseToJsonElement(saved.third.second).jsonObject.forEach { (name,value) -> if(name.lowercase() !in setOf("content-type","content-length","access-control-allow-origin","access-control-expose-headers")) call.response.headers.append(name,if(name.equals(HttpHeaders.Location,true) && value.jsonPrimitive.content.startsWith("/dulcet/v1/")) call.apiLocation(value.jsonPrimitive.content) else value.jsonPrimitive.content) }
                        call.respondText(vault.open(Base64.getDecoder().decode(saved.third.first)),ContentType.Application.Json,HttpStatusCode.fromValue(saved.second)); finish()
                    } else {
                        // The mutation and retry response commit together, in the transaction of the
                        // route, or in one around it for the routes that have none (Route.whole).
                        val keep={ result:CachedResponse ->
                            if(result.status in 200..299) ctx.db.write {
                                execute("INSERT OR REPLACE INTO api_idempotency VALUES(?,?,?,?,?,?,?)",p.user.id,key,fingerprint,result.status,Base64.getEncoder().encodeToString(vault.seal(result.body)),result.headers.toString(),System.currentTimeMillis())
                                execute("DELETE FROM api_idempotency WHERE at<?",System.currentTimeMillis()-86400000)
                            }
                        }
                        if(operation=="/me/password") {
                            // runBlocking confines the synchronous SQLite session to its owning thread.
                            call.reply(call.buffered { ctx.db.write { runBlocking { proceed() };call.finishedAnswer().also(keep) } })
                        } else {
                            call.attributes.put(keepKey,keep)
                            proceed()
                        }
                    }
                } finally { posts.unlock() }
            } catch(e:com.legitimateapps.dulcet.server.discover.UpstreamUnavailable) {
                e.retryAfterMillis?.let { call.response.headers.append(HttpHeaders.RetryAfter,((it+999)/1000).toString()) }
                call.problem(ApiProblem(503,"upstream-unavailable"));finish()
            } catch(_:com.legitimateapps.dulcet.server.discover.UpstreamNotFound) {call.problem(ApiProblem(404,"not-found"));finish()}
            catch (e: ApiProblem) { call.problem(e); finish() }
            catch (_: IllegalArgumentException) { call.problem(ApiProblem(400,"invalid-request")); finish() }
            catch (_: Exception) { call.problem(ApiProblem(500,"server-error")); finish() }
        }
        ctx.apiAuth.installOAuth(route)
        ctx.apiMcp.installMetadata(route)
        route.get("/.well-known/dulcet") {
            val origin = call.origin()
            call.send(j("standard" to "dulcet","apis" to listOf(j("version" to "1","baseUrl" to "$origin/dulcet/v1","status" to "current")),"server" to serverInfo(),"authorizationServer" to origin,"openapi" to "$origin/dulcet/v1/openapi.yaml","testMode" to ctx.config.testMode,"capabilities" to (if(ctx.config.routes.isNotEmpty()) j("dulcet.routes" to j("versions" to listOf(1))) else j()),"routeDirectory" to (if(ctx.config.routes.isNotEmpty()) j("method" to "POST","url" to "$origin/rest/getDulcetConnections.view") else null)))
        }
        route.route("/dulcet/v1") {
            whole(ctx).get("/capabilities") {
                val header=call.request.headers[HttpHeaders.Authorization]
                val p=header?.let { call.principal(ctx) }
                val fields=j("apiVersion" to "1.0","server" to serverInfo(),"capabilities" to j("dulcet.sync" to j("versions" to listOf(1)),"dulcet.transcoding" to j("versions" to listOf(1)),"dulcet.session" to j("versions" to listOf(1)),"dulcet.deviceKeys" to j("versions" to listOf(1)),"dulcet.home" to j("versions" to listOf(1)),"dulcet.playlistMaker" to j("versions" to listOf(1)),"dulcet.playlistFolders" to j("versions" to listOf(1)),"dulcet.smartPlaylists" to j("versions" to listOf(1))).let { kotlinx.serialization.json.JsonObject(it + (if(ctx.config.routes.isNotEmpty()) j("dulcet.routes" to j("versions" to listOf(1))) else j()) + (if(ctx.config.discover.enabled) j("dulcet.discover" to j("versions" to listOf(1))) else j()) + (if(ctx.config.discover.wishlistEnabled) j("dulcet.wishlist" to j("versions" to listOf(1)),"dulcet.wishJobs" to j("versions" to listOf(1))) else j())) },"limits" to j("maxPageSize" to 500,"maxBatchSize" to 500,"maxAlbumTracks" to 500,"syncRetentionDays" to 90,"maxTokenLifetimeDays" to 365,"mediaUrlTtlSeconds" to 21600,"artworkUrlTtlSeconds" to 604800),"auth" to j("flows" to listOf("authorization_code","device_code","refresh_token","personal_token"),"scopes" to API_SCOPES.toList()))
                call.send(if(p==null) fields else JsonObject(fields+j("permissions" to j("scopes" to p.scopes.toList(),"download" to ("media:read" in p.scopes && ctx.apiUsers.download(p.user.id)),"admin" to ("admin" in p.scopes),"publishPlaylists" to ("user:write" in p.scopes && ctx.access.publishPlaylists(p.user.id))))))
            }
            get("/openapi.yaml") { call.respondText(DulcetApi::class.java.classLoader.getResourceAsStream("dulcet-api/openapi.yaml")!!.bufferedReader().use { it.readText() },ContentType.parse("application/yaml")) }
            ctx.apiAuth.install(this)
            ctx.apiUsers.install(this)
            whole(ctx).get("/recommendations/home") {
                val p = call.principal(ctx, "catalog:read", "user:read")
                val limit = call.request.queryParameters["limit"]?.let { it.toIntOrNull() ?: throw ApiProblem(400,"invalid-request") } ?: 20
                if (limit !in 1..50) throw ApiProblem(400,"invalid-request")
                val selected = ctx.home.shelves(p.user.id, limit)
                val shelves = selected.map { shelf ->
                    j("id" to shelf.id, "title" to shelf.title, "reason" to shelf.reason,
                        "items" to shelf.ids.mapNotNull { if (shelf.type=="playlist") ctx.apiUserData.resource("playlist",it,p) else ctx.apiCatalog.resource(shelf.type,it,p) })
                }
                call.send(j("shelves" to shelves))
            }
            ctx.apiWishlist.install(this)
            ctx.apiWishJobs.install(this)
            ctx.apiDiscover.install(this)
            ctx.apiCatalog.install(this)
            ctx.apiUserData.install(this)
            ctx.apiPlaylistMaker.install(this)
            ApiDj(ctx).install(this)
            ctx.apiPlaylistFolders.install(this)
            ctx.apiSmartPlaylists.install(this)
            ctx.apiMedia.install(this)
            ctx.apiSync.install(this)
            ctx.apiQueue.install(this)
            ctx.apiEvents.install(this)
            ctx.apiWebhooks.install(this)
            ctx.apiMcp.install(this)
            scans.install(this)
            ctx.testing.install(this)
            route("/{path...}") { handle { throw ApiProblem(501,"unavailable","This operation is not implemented") } }
        }
    }
    private fun serverInfo() = j("name" to "Dulcet Server","version" to com.legitimateapps.dulcet.server.SERVER_VERSION,"instanceId" to ctx.journal.serverId)
}
fun ApplicationCall.origin(): String {
    configuredRoute()?.let { return it.base }
    attributes.getOrNull(contextKey)?.config?.publicUrl?.let { return it }
    val host=request.headers[HttpHeaders.Host] ?: "localhost"
    if(host.any { it=='\r'||it=='\n'||it=='/'||it=='\\' }) throw ApiProblem(400,"invalid-request")
    return "${request.local.scheme}://$host"
}

/** Absolute configured route plus API path; legacy Locations retain their original relative form. */
fun ApplicationCall.apiLocation(path: String): String = configuredRoute()?.let { it.base + path } ?: path
