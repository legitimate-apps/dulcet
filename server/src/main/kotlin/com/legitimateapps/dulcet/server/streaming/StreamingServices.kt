package com.legitimateapps.dulcet.server.streaming

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.api.SubsonicError
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.j
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parseUrlEncodedParameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveStream
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * The streaming services each person connects. Everyone has a user of their own at Music Assistant,
 * made by this server the first time they need one, so an account they sign in to is theirs alone.
 *
 * A song may come from a service somebody connected, or one Music Assistant shares with them by name.
 * One that belongs to nobody there is open to all its users; here it counts only for the accounts
 * named in `integration-music-assistant-users`.
 */
class StreamingServices internal constructor(private val ctx: ServerContext, private val settings: MusicAssistantSettings, private val admin: MusicAssistant, private val scope: CoroutineScope) {
    /** One connection of a person's: [instance] is its name at Music Assistant, [service] the kind. */
    class Source(val instance: String, val service: String, val account: String?, val own: Boolean, val working: Boolean)

    private val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build()
    private val json = Json { ignoreUnknownKeys = true }
    private val making = Mutex()
    private val people = ConcurrentHashMap<String, MusicAssistant>()
    private val held = ConcurrentHashMap<String, List<Source>>()
    /** Called with the person whose services changed. */
    internal var changed: (String) -> Unit = {}

    private fun named(userId: String) = settings.users.isNotEmpty() && ctx.users.byId(userId)?.name.let { name -> settings.users.any { it.equals(name, ignoreCase = true) } }

    /** What [userId] can play from, the one they want first in front. */
    fun of(userId: String): List<Source> = held.getOrPut(userId) {
        ctx.db.read {
            query("SELECT * FROM service_source WHERE user_id=? ORDER BY place,instance", userId) { Source(it.string("instance"), it.string("service"), it.stringOrNull("account"), it.bool("own"), it.bool("working")) }
        }
    }

    /** Asks Music Assistant who has what. What it says of a person stands until it is asked again. */
    internal suspend fun look() {
        val known = ctx.db.read { query("SELECT user_id FROM service_person") { it.string("user_id") } }.toSet()
        for (user in ctx.users.all()) if (user.id !in known && named(user.id)) person(user.id)
        val everything = admin.call("config/providers").objects()
        clear(everything)
        val sources = everything.filter { it.text("type") == "music" && it.text("domain") in SERVICES && it.text("enabled") == "true" }
        val theirs = ctx.db.read { query("SELECT user_id,assistant_user FROM service_person") { it.string("user_id") to it.string("assistant_user") } }
        for ((userId, assistantUser) in theirs) {
            val all = sources.mapNotNull { source ->
                val access = source["access"] as? JsonObject
                val own = access?.text("owner") == assistantUser
                val shared = when (access?.text("sharing")) {
                    null, "everyone", "members" -> named(userId)
                    "selected" -> (access["shared_users"] as? JsonArray).orEmpty().any { (it as? JsonPrimitive)?.contentOrNull == assistantUser }
                    else -> false
                }
                if (!own && !shared) return@mapNotNull null
                Source(source.text("instance_id")!!, source.text("domain")!!, source.text("name")?.takeIf { it != source.text("default_name") }, own, source.text("status").let { it == null || it == "loaded" } && source.text("last_error") == null)
            }
            // Music Assistant plays from somebody's own account of a service before one that is shared with them.
            store(userId, all.filter { it.own || all.none { other -> other.own && other.service == it.service } })
        }
    }

    /**
     * Takes away what people whose account here was deleted had connected, and then their users there. Music Assistant
     * itself keeps the connections of a deleted user, sign-in and all.
     */
    private suspend fun clear(sources: List<JsonObject>) {
        for (user in ctx.db.read { query("SELECT assistant_user FROM service_person_left") { it.string("assistant_user") } }) {
            for (source in sources) if ((source["access"] as? JsonObject)?.text("owner") == user) admin.call("config/providers/remove") { put("instance_id", source.text("instance_id")) }
            if (admin.call("auth/users").objects().any { it.text("user_id") == user }) admin.call("auth/user/delete") { put("user_id", user) }
            ctx.db.write { execute("DELETE FROM service_person_left WHERE assistant_user=?", user) }
        }
    }

    private fun store(userId: String, now: List<Source>) {
        val before = of(userId)
        fun same(a: Source, b: Source) = a.instance == b.instance && a.own == b.own && a.working == b.working && a.account == b.account
        if (before.size == now.size && now.all { one -> before.any { same(it, one) } }) return
        val order = before.map { it.instance }
        put(userId, now.sortedBy { order.indexOf(it.instance).let { at -> if (at < 0) Int.MAX_VALUE else at } })
    }

    private fun put(userId: String, sources: List<Source>) {
        ctx.db.write {
            execute("DELETE FROM service_source WHERE user_id=?", userId)
            batch("INSERT INTO service_source(user_id,instance,service,account,own,working,place) VALUES(?,?,?,?,?,?,?)", sources.mapIndexed { place, it -> listOf(userId, it.instance, it.service, it.account, if (it.own) 1 else 0, if (it.working) 1 else 0, place) })
            execute("UPDATE service_person SET changed=? WHERE user_id=?", System.currentTimeMillis(), userId)
        }
        held[userId] = sources
        changed(userId)
    }

    /** When the person's services or their order last changed. */
    internal fun changedAt(userId: String) = ctx.db.read { long("SELECT COALESCE(MAX(changed),0) FROM service_person WHERE user_id=?", userId) }

    /** Puts the services in the order the person wants them asked. */
    fun order(userId: String, instances: List<String>) {
        val before = of(userId)
        val now = before.sortedBy { instances.indexOf(it.instance).let { at -> if (at < 0) Int.MAX_VALUE else at } }
        if (now.map { it.instance } != before.map { it.instance }) put(userId, now)
    }

    suspend fun disconnect(userId: String, instance: String) {
        val source = of(userId).firstOrNull { it.instance == instance && it.own } ?: throw SubsonicError.notFound("Service")
        ask(userId, "config/providers/remove") { put("instance_id", source.instance) }
        // What the device said they play came with that connection and goes with it.
        if (source.service == APPLE) ctx.db.write { execute("DELETE FROM service_taste WHERE user_id=?", userId) }
        put(userId, of(userId).filter { it !== source })
    }

    /** Whom the person plays elsewhere, counted on their own device. It replaces what was said before, and nobody else is told. */
    fun plays(userId: String, artists: Map<String, Double>) {
        ctx.db.write {
            execute("DELETE FROM service_taste WHERE user_id=?", userId)
            batch("INSERT INTO service_taste(user_id,artist,weight) VALUES(?,?,?)", artists.map { (name, weight) -> listOf(userId, name, weight) })
        }
    }

    // ---- the first time ------------------------------------------------------------------------

    /**
     * Sees that this server has an administrator's token. A Music Assistant nobody has set up yet gets
     * this server as its administrator, so nobody has to open it; that works for a while after it started.
     */
    internal suspend fun begin() = making.withLock {
        if (admin.token != null) return@withLock
        ctx.db.read { string("SELECT value FROM meta WHERE key=?", TOKEN) }?.let { sealed -> admin.token = ctx.users.vault.open(Base64.getDecoder().decode(sealed)); return@withLock }
        val body = JsonObject(mapOf("username" to JsonPrimitive("dulcet"), "password" to JsonPrimitive(secret(24)), "device_name" to JsonPrimitive("Dulcet Server"))).toString()
        val answer = try {
            http.sendAsync(HttpRequest.newBuilder(URI("${settings.url}/setup")).timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).await()
        } catch (error: java.io.IOException) { throw MusicAssistantFailure(0, "setup: ${error.javaClass.simpleName}") }
        val first = (runCatching { json.parseToJsonElement(answer.body()) }.getOrNull() as? JsonObject)?.let { it.text("token") ?: it.text("access_token") }
            ?: throw MusicAssistantFailure(answer.statusCode(), "Music Assistant was set up by somebody else or started too long ago: start it anew, or give integration-music-assistant-api-key")
        // What a sign-in gives runs out; this one lasts.
        val lasting = (MusicAssistant(settings.url, first).call("auth/token/create") { put("name", "Dulcet Server") } as? JsonPrimitive)?.contentOrNull ?: throw MusicAssistantFailure(0, "auth/token/create: no token")
        ctx.db.write { execute("INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", TOKEN, Base64.getEncoder().encodeToString(ctx.users.vault.seal(lasting))) }
        admin.token = lasting
    }

    /** Has Music Assistant leave the person's library at the service alone: it copies it by default, and may write back. */
    private suspend fun quiet(instance: String, service: String) {
        val syncs = admin.call("config/providers/get_entries") { put("instance_id", instance) }.objects().filter { it.text("type") == "boolean" }.mapNotNull { it.text("key") }.filter { it.startsWith("library_sync") }
        if (syncs.isNotEmpty()) admin.call("config/providers/save") {
            put("provider_domain", service); put("instance_id", instance); putJsonObject("values") { syncs.forEach { put(it, false) } }
        }
    }

    // ---- a person at Music Assistant -----------------------------------------------------------

    /** Music Assistant as [userId] uses it. */
    internal suspend fun person(userId: String): MusicAssistant = people[userId] ?: making.withLock {
        people[userId] ?: run {
            val token = ctx.db.read { single("SELECT token FROM service_person WHERE user_id=?", userId) { it.bytes("token") } }?.let { runCatching { ctx.users.vault.open(it) }.getOrNull() } ?: sign(userId)
            MusicAssistant(settings.url, token).also { people[userId] = it }
        }
    }

    /** A token for the person's user there, and the user first where there is none. */
    private suspend fun sign(userId: String): String {
        val name = ctx.users.byId(userId)?.name ?: throw SubsonicError.notFound("User")
        val held = ctx.db.read { string("SELECT assistant_user FROM service_person WHERE user_id=?", userId) }
        suspend fun token(user: String) = (admin.call("auth/token/create") { put("name", "Dulcet Server"); put("user_id", user) } as? JsonPrimitive)?.contentOrNull ?: throw MusicAssistantFailure(0, "auth/token/create: no token")
        val renewed = held?.let { try { token(it) } catch (error: MusicAssistantFailure) { if (error.status == 0) throw error; null } }
        val user = if (renewed != null) held else (admin.call("auth/user/create") {
            put("username", "dulcet-" + secret(6).lowercase()); put("password", secret(24)); put("display_name", name)
        } as? JsonObject)?.text("user_id") ?: throw MusicAssistantFailure(0, "auth/user/create: no user")
        val token = renewed ?: token(user)
        ctx.db.write {
            execute("INSERT INTO service_person(user_id,assistant_user,token,changed) VALUES(?,?,?,0) ON CONFLICT(user_id) DO UPDATE SET assistant_user=excluded.assistant_user,token=excluded.token", userId, user, ctx.users.vault.seal(token))
        }
        return token
    }

    /** A command as [userId]. A token that has run out is replaced once. */
    internal suspend fun ask(userId: String, command: String, timeout: Duration = Duration.ofSeconds(30), arguments: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonElement {
        val assistant = person(userId)
        return try { assistant.call(command, timeout, arguments) } catch (error: MusicAssistantFailure) {
            if (error.status != 401) throw error
            making.withLock { if (people[userId] === assistant) people[userId] = MusicAssistant(settings.url, sign(userId)) }
            person(userId).call(command, timeout, arguments)
        }
    }

    // ---- connecting ----------------------------------------------------------------------------

    /** A connection being made. [relay] opens its pages on this server, for a browser that cannot reach Music Assistant. */
    private class Flow(val id: String, val userId: String, val service: String) {
        val relay = secret(24)
        val began = System.currentTimeMillis()
        /** Forms without a question answered so far. */
        var skipped = 0
        @Volatile var developerToken: String? = null
    }
    private val flows = ConcurrentHashMap<String, Flow>()

    private fun flow(userId: String, id: String) = flows[id]?.takeIf { it.userId == userId } ?: throw SubsonicError.notFound("Connection")

    /** Begins to connect [service] and answers with its first step. [origin] is this server as the person's device reaches it. */
    suspend fun connect(userId: String, service: String, origin: String): JsonObject {
        if (service !in OFFERED) throw SubsonicError.notFound("Service")
        flows.values.removeIf { System.currentTimeMillis() - it.began > FLOW_MILLIS }
        val step = ask(userId, "config/providers/setup", Duration.ofSeconds(60)) { put("provider_domain", service) } as? JsonObject ?: throw MusicAssistantFailure(0, "config/providers/setup: no step")
        val flow = Flow(step.text("flow_id").orEmpty(), userId, service)
        if (flow.id.isNotEmpty()) flows[flow.id] = flow
        return present(flow, step, origin)
    }

    suspend fun step(userId: String, id: String, origin: String): JsonObject {
        val flow = flow(userId, id)
        return present(flow, ask(userId, "config/flows/get") { put("flow_id", id) } as JsonObject, origin)
    }

    /** Answers a form with [values]; at Apple Music's sign-in, with the `music-user-token` the device was given. */
    suspend fun answer(userId: String, id: String, values: JsonObject, origin: String): JsonObject {
        val flow = flow(userId, id)
        values.text(APPLE_TOKEN)?.let { token ->
            hand(flow, mapOf(APPLE_TOKEN to token, "$APPLE_TOKEN-timestamp" to Instant.now().epochSecond.toString()))
            return step(userId, id, origin)
        }
        // SoundCloud's web player says it to everybody; nobody should have to look for it.
        val whole = if (flow.service != SOUNDCLOUD || values.text(CLIENT_ID) != null) values else JsonObject(values + (CLIENT_ID to JsonPrimitive(soundCloudClient())))
        return present(flow, submit(flow, whole), origin)
    }

    private suspend fun soundCloudClient(): String {
        val page = try {
            http.sendAsync(HttpRequest.newBuilder(URI("https://soundcloud.com/")).timeout(Duration.ofSeconds(20)).header("User-Agent", "Mozilla/5.0").build(), HttpResponse.BodyHandlers.ofString()).await().body()
        } catch (error: java.io.IOException) { throw MusicAssistantFailure(0, "soundcloud.com: ${error.javaClass.simpleName}") }
        return SOUNDCLOUD_CLIENT.find(page)?.groupValues?.get(1) ?: throw MusicAssistantFailure(0, "soundcloud.com names no client")
    }

    suspend fun cancel(userId: String, id: String) {
        val flow = flow(userId, id)
        flows.remove(id)
        ask(userId, "config/flows/abort") { put("flow_id", flow.id) }
    }

    private suspend fun submit(flow: Flow, values: JsonObject) = ask(flow.userId, "config/flows/submit", Duration.ofSeconds(90)) { put("flow_id", flow.id); put("values", values) } as? JsonObject
        ?: throw MusicAssistantFailure(0, "config/flows/submit: no step")

    /** A step as the apps show it: a form to fill in, a page to open, something to wait for, or the end. */
    private suspend fun present(flow: Flow, step: JsonObject, origin: String): JsonObject {
        fun answer(type: String, vararg more: Pair<String, Any?>) = JsonObject(j("id" to flow.id, "service" to flow.service, "type" to type, "title" to step.text("title"), "text" to step.text("description"), *more).filterValues { it != JsonNull })
        val until = (step["expires_at"] as? JsonPrimitive)?.doubleOrNull?.let { Instant.ofEpochMilli((it * 1000).toLong()).toString() }
        return when (step.text("type")) {
            "form" -> {
                val browser = BROWSER[flow.service]
                val fields = step["entries"].objects().filter { flow.service != SOUNDCLOUD || it.text("key") != CLIENT_ID }
                val errors = step["errors"] as? JsonObject ?: JsonObject(emptyMap())
                // Nothing to decide on it: Apple Music's first page only leads to the next one.
                val asks = fields.any { it.text("type") !in NOTES && it.text("advanced") != "true" && (it.text("required") == "true" || it["options"].objects().isNotEmpty()) }
                if (!asks && errors.isEmpty() && flow.skipped++ < 3) return present(flow, submit(flow, JsonObject(emptyMap())), origin)
                val url = browser?.page?.takeIf { fields.any { it.text("key") in browser.cookies } }
                answer("form", "error" to errors.text("base"), "url" to url, "fields" to fields.map { field ->
                    val type = field.text("type")
                    JsonObject(j(
                        "key" to field.text("key"), "type" to if (field["options"].objects().isNotEmpty()) "choice" else when (type) { "secure_string" -> "secret"; "boolean" -> "switch"; in NOTES -> "note"; else -> "text" },
                        "cookie" to browser?.cookies?.get(field.text("key")), "label" to field.text("label"), "help" to field.text("description"), "link" to field.text("help_link"), "required" to (field.text("required") == "true"), "advanced" to (field.text("advanced") == "true"),
                        "value" to (field.text("value") ?: field.text("default_value")).takeIf { type != "secure_string" }, "error" to field.text("key")?.let(errors::text),
                        "options" to field["options"].objects().map { j("value" to it.text("value"), "title" to (it.text("title") ?: it.text("value"))) },
                    ).filterValues { it != JsonNull })
                })
            }
            "external" -> {
                val url = step.text("url").orEmpty()
                if (flow.service == APPLE) {
                    // Its page lives at Music Assistant; a device gets one from here, or signs in with the token alone.
                    flow.developerToken = flow.developerToken ?: developerToken(url)
                    answer("open", "url" to "$origin$PATH/sign-in/${flow.relay}", "developerToken" to flow.developerToken, "until" to until)
                } else answer("open", "url" to returning(url, "$origin$PATH/callback/${flow.relay}"), "code" to step.text("copy_text"), "until" to until)
            }
            "progress" -> answer("wait", "progress" to step.text("progress_text"), "image" to step.text("image"), "until" to until)
            "finish" -> {
                flows.remove(flow.id)
                (step["result"] as? JsonObject)?.text("instance_id")?.let { quiet(it, flow.service) }
                look()
                answer("done")
            }
            else -> { flows.remove(flow.id); answer("failed", "error" to step.text("reason")) }
        }
    }

    /** [url] with this server's own address in `state`, where Music Assistant put its. */
    private fun returning(url: String, callback: String): String = STATE.replace(url) { found ->
        val address = runCatching { Base64.getUrlDecoder().decode(found.groupValues[2]).decodeToString() }.getOrNull()
        if (address != null && address.contains("/setup_flow/callback/")) found.groupValues[1] + Base64.getUrlEncoder().withoutPadding().encodeToString(callback.toByteArray()) else found.value
    }

    /** What Apple's sign-in asks of the program that wants it, as Music Assistant's own page is given it. */
    private suspend fun developerToken(page: String): String {
        val address = URI(settings.url + URI(page).rawPath.substringBeforeLast('/') + "/index.js")
        val answer = http.sendAsync(HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString()).await()
        return APP_TOKEN.find(answer.body())?.groupValues?.get(1)?.takeIf { answer.statusCode() == 200 } ?: throw MusicAssistantFailure(answer.statusCode(), "no developer token for Apple Music")
    }

    /** Gives Music Assistant what came back from a service's own page. */
    private suspend fun hand(flow: Flow, values: Map<String, String>) {
        val body = JsonObject(values.mapValues { JsonPrimitive(it.value) }).toString()
        val request = HttpRequest.newBuilder(URI("${settings.url}/setup_flow/callback/${flow.id}")).timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val status = try { http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode() } catch (error: java.io.IOException) { throw MusicAssistantFailure(0, "sign-in callback: ${error.javaClass.simpleName}") }
        if (status !in 200..299) throw MusicAssistantFailure(status, "sign-in callback: status $status")
    }

    /** The pages a browser meets on the way. Their address is known only to who began the connection. */
    internal fun install(route: Route) {
        route.route("$PATH/sign-in/{relay}") { handle { page(call) { flow -> flow.developerToken?.let { SIGN_IN.replace("%TOKEN%", JsonPrimitive(it).toString()).replace("%CALLBACK%", "../callback/${flow.relay}") } } } }
        route.route("$PATH/callback/{relay}") { handle { page(call) { flow ->
            val values = LinkedHashMap<String, String>()
            call.request.queryParameters.forEach { name, all -> all.firstOrNull()?.let { values[name] = it } }
            if (call.request.httpMethod == HttpMethod.Post) {
                val text = withContext(Dispatchers.IO) { call.receiveStream().use { it.readNBytes(MAX_BODY) } }.decodeToString()
                if (call.request.contentType().match(ContentType.Application.Json)) (runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject)?.forEach { (name, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { values[name] = it } }
                else text.parseUrlEncodedParameters().forEach { name, all -> all.firstOrNull()?.let { values[name] = it } }
            }
            hand(flow, values)
            DONE
        } } }
    }

    private suspend fun page(call: ApplicationCall, content: suspend (Flow) -> String?) {
        call.response.header("Cache-Control", "no-store"); call.response.header("Referrer-Policy", "no-referrer")
        val flow = flows.values.firstOrNull { java.security.MessageDigest.isEqual(it.relay.toByteArray(), call.parameters["relay"].orEmpty().toByteArray()) && System.currentTimeMillis() - it.began < FLOW_MILLIS }
        val text = try { flow?.let { content(it) } } catch (_: MusicAssistantFailure) { null }
        if (text == null) call.respondText("", status = HttpStatusCode.NotFound) else call.respondText(text, ContentType.Text.Html)
    }

    companion object {
        private const val APPLE = "apple_music"
        private const val APPLE_TOKEN = "music-user-token"
        /** The services songs can come from, by their names at Music Assistant. */
        private val SERVICES = listOf(APPLE, "spotify", "tidal", "deezer", "qobuz", "soundcloud", "ytmusic")
        /** Those somebody can connect from an app. YouTube Music needs a helper of its own beside Music Assistant, so it is connected and shared there. */
        val OFFERED = SERVICES - "ytmusic"
        private val NOTES = setOf("alert", "label", "divider", "icon", "image", "url", "action", "unknown")
        private const val PATH = "/streaming"
        private const val TOKEN = "music_assistant_token"

        /** A service whose sign-in Music Assistant takes as cookies: where to sign in, and the cookie for each field. */
        private class Browser(val page: String, val cookies: Map<String, String>)
        private const val SOUNDCLOUD = "soundcloud"
        private const val CLIENT_ID = "client_id"
        private val SOUNDCLOUD_CLIENT = Regex(""""hydratable":"apiClient","data":\{"id":"(\w+)"""")
        private val BROWSER = mapOf(
            SOUNDCLOUD to Browser("https://soundcloud.com/signin", mapOf("authorization" to "oauth_token", "refresh_token" to "oauth_refresh_token")),
            "deezer" to Browser("https://account.deezer.com/en/login/", mapOf("arl_token" to "arl")),
        )
        private const val FLOW_MILLIS = 30 * 60_000L
        private const val MAX_BODY = 64 * 1024
        private val STATE = Regex("([?&]state=)([A-Za-z0-9_-]+)")
        private val APP_TOKEN = Regex("app_token\\s*=\\s*\"([A-Za-z0-9_.-]+)\"")
        private fun secret(bytes: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(SecureRandom()::nextBytes)).replace('_', 'a').replace('-', 'b')

        private const val STYLE = "<meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'><meta name=color-scheme content='light dark'><style>body{font:17px -apple-system,system-ui,sans-serif;display:grid;place-items:center;min-height:90vh;margin:0}button{font:inherit;font-weight:600;color:#fff;background:#d6002f;border:0;border-radius:14px;padding:14px 28px}</style>"
        private const val SIGN_IN = "<!doctype html><title>Apple Music</title>$STYLE<script src=https://js-cdn.music.apple.com/musickit/v3/musickit.js></script><button id=b>Sign In to Apple Music</button><script>b.onclick=async()=>{await MusicKit.configure({developerToken:%TOKEN%,app:{name:'Dulcet',build:'1'}});const t=await MusicKit.getInstance().authorize();if(!t)return;const r=await fetch('%CALLBACK%',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({'music-user-token':t,'music-user-token-timestamp':Math.floor(Date.now()/1000)})});if(r.ok)document.body.textContent='Connected'}</script>"
        private const val DONE = "<!doctype html><title>Dulcet</title>$STYLE<p>Connected"

        internal fun install(session: Db.Session) = with(session) {
            execute("CREATE TABLE IF NOT EXISTS service_person(user_id TEXT PRIMARY KEY REFERENCES user(id) ON DELETE CASCADE, assistant_user TEXT NOT NULL, token BLOB NOT NULL, changed INTEGER NOT NULL)")
            execute("CREATE TABLE IF NOT EXISTS service_person_left(assistant_user TEXT PRIMARY KEY)")
            execute("CREATE TRIGGER IF NOT EXISTS service_person_gone AFTER DELETE ON service_person BEGIN INSERT OR IGNORE INTO service_person_left VALUES(OLD.assistant_user); END")
            execute("""CREATE TABLE IF NOT EXISTS service_source(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE, instance TEXT NOT NULL, service TEXT NOT NULL, account TEXT,
                own INTEGER NOT NULL, working INTEGER NOT NULL, place INTEGER NOT NULL, PRIMARY KEY(user_id,instance))""")
        }
    }
}
