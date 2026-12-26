package com.legitimateapps.dulcet.server.streaming

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.StartPage
import com.legitimateapps.dulcet.server.api.SubsonicError
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.j
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.parseUrlEncodedParameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.httpMethod
import com.legitimateapps.dulcet.server.v1.BodyRead
import com.legitimateapps.dulcet.server.v1.readBodyLimited
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The streaming services each person connects. Everyone has a user of their own at Music Assistant,
 * made by this server the first time they need one, so an account they sign in to is theirs alone.
 *
 * A song comes from a service somebody connected, or from one that belongs to nobody at Music Assistant:
 * that counts for the people it is shared with by name there, and one that is open to all its users only for
 * the accounts named in `integration-music-assistant-users`. What somebody connected is theirs alone,
 * whatever Music Assistant says of sharing it.
 */
class StreamingServices internal constructor(private val ctx: ServerContext, private val settings: MusicAssistantSettings, private val admin: MusicAssistant, private val scope: CoroutineScope) {
    /** One connection of a person's: [instance] is its name at Music Assistant, [service] the kind. */
    class Source(val instance: String, val service: String, val label: String?, val own: Boolean, val working: Boolean, /** It has no owner at Music Assistant. */ val nobodys: Boolean)

    private val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build()
    private val json = Json { ignoreUnknownKeys = true }
    /** Held while somebody's user is made, while this server signs on, and while it reads who has what. The later never waits for an earlier. */
    private val making = Mutex()
    private val signingOn = Mutex()
    private val looking = Mutex()
    @Volatile private var ready = false
    /** Which Music Assistant this server is signed on to, or was last. What people have at another one waits for it to come back. */
    @Volatile private var id: String? = ctx.db.read { string("SELECT value FROM meta WHERE key=?", SERVER) }
    /** When the kept password may be tried again, after Music Assistant refused it. */
    @Volatile private var loginAgain = 0L
    /** What went wrong already, to say it once. */
    private val said = ConcurrentHashMap.newKeySet<String>()
    private val log = LoggerFactory.getLogger("dulcet-streaming")
    private val people = ConcurrentHashMap<String, MusicAssistant>()
    private val held = ConcurrentHashMap<String, List<Source>>()
    /** Called with the person whose services changed. */
    internal var changed: (String) -> Unit = {}

    private fun named(userId: String) = settings.users.isNotEmpty() && ctx.users.byId(userId)?.name.let { name -> settings.users.any { it.equals(name, ignoreCase = true) } }

    /** What [userId] can play from, the one they want first in front. */
    fun of(userId: String): List<Source> = held.getOrPut(userId) {
        ctx.db.read {
            query("SELECT * FROM service_source WHERE user_id=? AND server=? ORDER BY place,instance", userId, id) { Source(it.string("instance"), it.string("service"), it.stringOrNull("account"), it.bool("own"), it.bool("working"), it.bool("nobodys")) }
        }
    }

    /** The services beyond [OFFERED] this Music Assistant has. */
    @Volatile var more: Map<String, ServiceKind> = emptyMap()
        private set

    val further get() = more.keys.toList()
    private fun kind(service: String) = ServiceKind.ALL[service] ?: more[service]

    private fun serviceName(service: String) = kind(service)?.name ?: ServiceKind.name(service)
    private fun problem(flow: Flow, said: String?) = ServiceWords.problem(flow.service, said, serviceName(flow.service))

    /** Asks Music Assistant who has what. What it says of a person stands until it is asked again. */
    internal suspend fun look() = looking.withLock {
        // It may have been replaced while this server ran on.
        if (ready && server() != id) ready = false
        begin()
        val known = ctx.db.read { query("SELECT user_id FROM service_person WHERE server=?", id) { it.string("user_id") } }.toSet()
        for (user in ctx.users.all()) if (user.id !in known && named(user.id)) attempt("somebody has no user at Music Assistant", user.id) { person(user.id) }
        val everything = admin.call("config/providers").objects()
        clear(everything)
        attempt("the services it has are not known") {
            val manifests = (admin.call("providers/manifests") as JsonArray).objects()
            val there = manifests.mapNotNullTo(HashSet()) { it.text("domain") }
            val knownMore = FURTHER.filter { it in there && (it != YOUTUBE || settings.youTubeHelper != null) }
            more = knownMore.associateWith { ServiceKind.ALL.getValue(it) } +
                manifests.mapNotNull { ServiceKind.fromManifest(it) }.sortedBy { it.name }.associateBy { it.id }
        }
        val ours = ctx.db.read { query("SELECT assistant_user FROM service_person WHERE server=?", id) { it.string("assistant_user") } }.toSet()
        val still = ctx.db.read { query("SELECT instance FROM service_quiet") { it.string("instance") } }.toSet()
        for (source in everything) {
            val instance = source.text("instance_id") ?: continue
            if ((source["access"] as? JsonObject)?.text("owner") in ours && instance !in still) attempt("the copying of a library was not switched off", instance) { quiet(instance, source) }
        }
        // A manifest going missing must not remove a connection that is still configured.
        val connected = ctx.db.read { query("SELECT DISTINCT service FROM service_source WHERE server=?", id) { it.string("service") } }.toSet()
        val sources = everything.filter { it.text("type") == "music" && it.text("domain")?.let { service -> kind(service) != null || service in connected } == true }
        val theirs = ctx.db.read { query("SELECT user_id,assistant_user FROM service_person WHERE server=?", id) { it.string("user_id") to it.string("assistant_user") } }
        for ((userId, assistantUser) in theirs) {
            val all = sources.mapNotNull { source ->
                val access = source["access"] as? JsonObject
                val owner = access?.text("owner")
                val own = owner == assistantUser
                val shared = owner == null && when (access?.text("sharing")) {
                    null, "everyone", "members" -> named(userId)
                    "selected" -> (access["shared_users"] as? JsonArray).orEmpty().any { (it as? JsonPrimitive)?.contentOrNull == assistantUser }
                    else -> false
                }
                // One of theirs that is switched off stays in sight, or nobody could take it away.
                if (!own && !(shared && source.text("enabled") == "true")) return@mapNotNull null
                Source(source.text("instance_id")!!, source.text("domain")!!, source.text("name")?.takeIf { it.isNotBlank() && it != source.text("default_name") }, own, working(source), owner == null)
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
        for (user in ctx.db.read { query("SELECT assistant_user FROM service_person_left WHERE server=?", id) { it.string("assistant_user") } }) {
            attempt("the services of a deleted account were not removed", user) {
                for (source in sources) if ((source["access"] as? JsonObject)?.text("owner") == user) admin.call("config/providers/remove") { put("instance_id", source.text("instance_id")) }
                if (exists(user)) admin.call("auth/user/delete") { put("user_id", user) }
                ctx.db.write { execute("DELETE FROM service_person_left WHERE assistant_user=?", user) }
            }
        }
    }

    private suspend fun exists(user: String) = admin.call("auth/users").objects().any { it.text("user_id") == user }

    /** One person's trouble is not everybody's: [block] is tried again the next time, and the log says so once. */
    private suspend fun attempt(what: String, about: String = "", block: suspend () -> Unit) {
        try { block() } catch (error: CancellationException) { throw error } catch (error: Exception) { if (said.add(what + about)) log.warn("{}: {}", what, reason(error)) }
    }

    private fun store(userId: String, now: List<Source>) {
        val before = of(userId)
        fun same(a: Source, b: Source) = a.instance == b.instance && a.own == b.own && a.working == b.working && a.nobodys == b.nobodys && a.label == b.label
        if (before.size == now.size && now.all { one -> before.any { same(it, one) } }) return
        val order = before.map { it.instance }
        put(userId, now.sortedBy { order.indexOf(it.instance).let { at -> if (at < 0) Int.MAX_VALUE else at } })
    }

    private fun put(userId: String, sources: List<Source>) {
        fun apple(sources: List<Source>) = sources.any { it.own && it.service == APPLE }
        val apart = apple(of(userId)) && !apple(sources)
        ctx.db.write {
            // What the device said they play came with that connection and goes with it.
            if (apart) { execute("DELETE FROM service_taste WHERE user_id=?", userId); execute("DELETE FROM service_loved WHERE user_id=?", userId) }
            execute("DELETE FROM service_source WHERE user_id=? AND server=?", userId, id)
            batch("INSERT INTO service_source(user_id,server,instance,service,account,own,working,nobodys,place) VALUES(?,?,?,?,?,?,?,?,?)", sources.mapIndexed { place, it -> listOf(userId, id, it.instance, it.service, it.label, if (it.own) 1 else 0, if (it.working) 1 else 0, if (it.nobodys) 1 else 0, place) })
            execute("UPDATE service_person SET changed=? WHERE user_id=?", System.currentTimeMillis(), userId)
        }
        held[userId] = sources
        changed(userId)
    }

    /** Whether songs can come from a connection at this moment. */
    internal suspend fun works(instance: String): Boolean = (admin.call("config/providers/get") { put("instance_id", instance) } as? JsonObject)?.let(::working) == true

    /**
     * Has a connection sign in anew, after songs from it did not start: Music Assistant takes a sign-in for good until it
     * has to use it, and a service that ended one answers as if the songs were gone. Whoever has to sign in again then sees it.
     */
    internal suspend fun check(userId: String, instance: String) {
        if (of(userId).none { it.instance == instance && it.own }) return
        if (works(instance)) try { admin.call("config/providers/reload") { put("instance_id", instance) } } catch (error: MusicAssistantFailure) { log.info("a service did not take its sign-in: {}", reason(error)) }
        look()
    }

    /** Switched on, loaded, and its sign-in taken. */
    private fun working(source: JsonObject) = source.text("enabled") == "true" && source.text("status") == "loaded" && source["last_error"].let { it == null || it is JsonNull }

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
        // One that is shared with them may take its place, and keeps the songs that were found.
        try { look() } catch (error: CancellationException) { throw error } catch (_: Exception) { }
        of(userId).let { left -> if (left.any { it.instance == source.instance }) put(userId, left.filter { it.instance != source.instance }) }
    }

    /** A song somebody plays elsewhere, and how much. */
    class Played(val artist: String, val title: String, val weight: Double)

    /**
     * Whom and what the person plays elsewhere, counted on their own device. It replaces what was said
     * before, and nobody else is told. Of the [songs] only those the library has are kept, by their ids
     * here; the others are forgotten at once.
     */
    fun plays(userId: String, artists: Map<String, Double>, songs: List<Played> = emptyList()) {
        val here = if (songs.isEmpty()) emptyMap() else ctx.radio.held(userId, songs)
        val known = ctx.db.write {
            if (string("SELECT instance FROM service_source WHERE user_id=? AND server=? AND service=? AND own=1 LIMIT 1", userId, id, APPLE) == null) return@write null
            (execute("DELETE FROM service_taste WHERE user_id=?", userId) > 0).also {
                batch("INSERT INTO service_taste(user_id,artist,weight) VALUES(?,?,?)", artists.map { (name, weight) -> listOf(userId, name, weight) })
                execute("DELETE FROM service_loved WHERE user_id=?", userId)
                batch("INSERT INTO service_loved(user_id,song_id,weight) VALUES(?,?,?)", here.map { (id, weight) -> listOf(userId, id, weight) })
            }
        }
        if (known == false && artists.isNotEmpty()) changed(userId)
    }

    // ---- the first time ------------------------------------------------------------------------

    /**
     * Sees that this server is signed on as an administrator. A Music Assistant nobody has set up yet gets
     * this server as its administrator, so nobody has to open it; that works for a while after it started.
     */
    internal suspend fun begin() { if (!ready) signingOn.withLock { if (!ready) signOn() } }

    private suspend fun signOn() {
        ready = false
        // Tokens are for the Music Assistant that gave them. Another one at the address gets none of them.
        val id = server()
        val before = ctx.db.read { string("SELECT value FROM meta WHERE key=?", SERVER) }
        ctx.db.write {
            // It may be there by mistake, with an empty data folder say. What people have at the one before waits for that one.
            if (before != null && before != id) execute("DELETE FROM meta WHERE key=?", TOKEN)
            execute("INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", SERVER, id)
        }
        this.id = id
        if (before != null && before != id) { people.clear(); held.clear(); more = emptyMap(); loginAgain = 0; admin.token = settings.apiKey }
        if (settings.apiKey == null) {
            admin.token = kept(TOKEN) ?: token()
            admin.renew = { old -> signingOn.withLock {
                // Refused, perhaps, because another Music Assistant is there now: it gets nothing meant for this one.
                if (server() != this.id) signOn()
                admin.token.takeIf { it != old } ?: token()
            } }
        }
        ready = true
    }

    /** An administrator's token at a Music Assistant this server set up, or sets up now. */
    private suspend fun token(): String {
        // Kept before it is used: if the answer is lost, the next try signs in with it.
        val key = "$PASSWORD:$id"
        val earlier = kept(key)
        val password = earlier ?: secret(24).also { keep(key, it) }
        val first = enter("/setup", JsonObject(mapOf("username" to JsonPrimitive(USER), "password" to JsonPrimitive(password), "device_name" to JsonPrimitive("Dulcet Server"))))
            ?: earlier?.takeIf { System.currentTimeMillis() >= loginAgain }?.let { kept ->
                enter("/auth/login", JsonObject(mapOf("credentials" to JsonObject(mapOf("username" to JsonPrimitive(USER), "password" to JsonPrimitive(kept))), "device_name" to JsonPrimitive("Dulcet Server"))))
                    .also { if (it == null) loginAgain = System.currentTimeMillis() + LOGIN_MILLIS }
            }
            ?: throw MusicAssistantFailure(0, "Music Assistant was set up by somebody else or started too long ago: start it anew, or give integration-music-assistant-api-key")
        return ((MusicAssistant(settings.url, first).call("auth/token/create") { put("name", "Dulcet Server") } as? JsonPrimitive)?.contentOrNull ?: throw MusicAssistantFailure(0, "auth/token/create: no token")).also { keep(TOKEN, it) }
    }

    /** The token Music Assistant answers [path] with, or null where it refuses. */
    private suspend fun enter(path: String, body: JsonObject): String? {
        val request = HttpRequest.newBuilder(URI(settings.url + path)).timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
        val answer = try { http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await() } catch (error: java.io.IOException) { throw MusicAssistantFailure(0, "$path: ${error.javaClass.simpleName}") }
        if (answer.statusCode() >= 500) throw MusicAssistantFailure(answer.statusCode(), "$path: status ${answer.statusCode()}")
        return (runCatching { json.parseToJsonElement(answer.body()) }.getOrNull() as? JsonObject)?.let { it.text("token") ?: it.text("access_token") }
    }

    /** Which Music Assistant answers at the address. */
    private suspend fun server(): String = (try { json.parseToJsonElement(get("/info")) } catch (error: CancellationException) { throw error } catch (error: Exception) { throw MusicAssistantFailure(0, "info: ${error.javaClass.simpleName}") } as? JsonObject)?.text("server_id") ?: throw MusicAssistantFailure(0, "info: no server_id")

    private suspend fun get(path: String): String = http.sendAsync(HttpRequest.newBuilder(URI(settings.url + path)).timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString()).await().body()

    private fun kept(key: String) = ctx.db.read { string("SELECT value FROM meta WHERE key=?", key) }?.let { sealed -> runCatching { ctx.users.vault.open(Base64.getDecoder().decode(sealed)) }.getOrNull() }
    private fun keep(key: String, value: String) = ctx.db.write { execute("INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", key, Base64.getEncoder().encodeToString(ctx.users.vault.seal(value))) }

    /** Has Music Assistant leave the person's library at the service alone: it copies it by default, and may write back. */
    private suspend fun quiet(instance: String, source: JsonObject) {
        val syncs = admin.call("config/providers/get_entries") { put("instance_id", instance) }.objects().filter { it.text("type") == "boolean" }.mapNotNull { it.text("key") }.filter { it.startsWith("library_sync") }
        // One that is still loading may not name its switches yet.
        if (syncs.isEmpty() && source.text("status") != "loaded") return
        if (syncs.isNotEmpty()) admin.call("config/providers/save") {
            put("provider_domain", source.text("domain")); put("instance_id", instance); putJsonObject("values") { syncs.forEach { put(it, false) } }
        }
        ctx.db.write { execute("INSERT OR IGNORE INTO service_quiet(instance) VALUES(?)", instance) }
    }

    // ---- a person at Music Assistant -----------------------------------------------------------

    /** Music Assistant as [userId] uses it. */
    internal suspend fun person(userId: String): MusicAssistant = people[userId] ?: making.withLock {
        people[userId] ?: run {
            val token = ctx.db.read { single("SELECT token FROM service_person WHERE user_id=? AND server=?", userId, id) { it.bytes("token") } }?.let { runCatching { ctx.users.vault.open(it) }.getOrNull() } ?: sign(userId)
            MusicAssistant(settings.url, token).also { person ->
                person.renew = { old -> making.withLock { person.token.takeIf { it != old } ?: sign(userId) } }
                people[userId] = person
            }
        }
    }

    /** A token for the person's user there, and the user first where there is none. */
    private suspend fun sign(userId: String): String {
        val name = ctx.users.byId(userId)?.name ?: throw SubsonicError.notFound("User")
        val held = ctx.db.read { string("SELECT assistant_user FROM service_person WHERE user_id=? AND server=?", userId, id) }
        suspend fun token(user: String) = (admin.call("auth/token/create") { put("name", "Dulcet Server"); put("user_id", user) } as? JsonPrimitive)?.contentOrNull ?: throw MusicAssistantFailure(0, "auth/token/create: no token")
        // Another user only when theirs is gone: what they connected hangs on it.
        val user = held?.takeIf { exists(it) } ?: (admin.call("auth/user/create") {
            put("username", "dulcet-" + secret(6).lowercase()); put("password", secret(24)); put("display_name", name)
        } as? JsonObject)?.text("user_id") ?: throw MusicAssistantFailure(0, "auth/user/create: no user")
        val token = token(user)
        ctx.db.write {
            // What a user who is gone had connected may still be there.
            if (held != null && held != user) execute("INSERT OR IGNORE INTO service_person_left(assistant_user,server) VALUES(?,?)", held, id)
            execute("INSERT INTO service_person(user_id,server,assistant_user,token,changed) VALUES(?,?,?,?,0) ON CONFLICT(user_id,server) DO UPDATE SET assistant_user=excluded.assistant_user,token=excluded.token", userId, id, user, ctx.users.vault.seal(token))
        }
        return token
    }

    /** A command as [userId]. */
    internal suspend fun ask(userId: String, command: String, timeout: Duration = Duration.ofSeconds(30), arguments: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonElement {
        begin()
        return person(userId).call(command, timeout, arguments)
    }

    // ---- connecting ----------------------------------------------------------------------------

    internal fun personName(userId: String) = ctx.db.read {
        string("""WITH people AS (
            SELECT u.id,u.name,COALESCE(NULLIF(TRIM(p.display_name),''),u.name) AS display
            FROM user u LEFT JOIN api_profile p ON p.user_id=u.id
        ) SELECT CASE WHEN EXISTS (SELECT 1 FROM people other WHERE other.id<>me.id AND other.display=me.display COLLATE NOCASE)
            THEN display || ' (' || name || ')' ELSE display END FROM people me WHERE id=?""", userId)
    }

    internal var ticketTime: () -> Long = System::currentTimeMillis

    private data class Paste(val key: String, val label: String, val link: String?, val linkTitle: String?, val help: String?)

    private fun pasteField(fields: List<JsonObject>): Paste? {
        val inputs = fields.filter { it.text("type") != "note" }
        if (inputs.any { PERSONAL.containsMatchIn("${it.text("key")} ${it.text("label")}") }) return null
        val field = inputs.singleOrNull { it.text("required") == "true" } ?: return null
        val key = field.text("key") ?: return null
        val address = key == "playback_callback_url" || key == "callback_url"
        val link = field.text("link")?.takeIf(::webAddress)
        if (link == null && !address) return null
        val label = field.text("label") ?: if (address) "Page address" else "Paste here"
        when (field.text("type")) {
            "text" -> Unit
            "secret" -> if (!address && !KEY.containsMatchIn("$key $label")) return null
            else -> return null
        }
        return Paste(key, label, link, field.text("linkTitle"), field.text("help"))
    }

    private class Visit(val issued: Long, step: JsonObject, val origin: String, val target: String?, val words: String?, until: Long?, val paste: Paste?) {
        val ticket = secret(24)
        val expires = minOf(until ?: Long.MAX_VALUE, issued + 10 * 60_000L)
        val image = step.text("image").takeIf { step.text("type") == "progress" }
        val code = step.text("copy_text")
        val type = step.text("type")
        private val entries = fields(step)
        private fun fields(step: JsonObject) = step["entries"].objects().map { field ->
            field.filterKeys { it in QUESTION }
        }
        private val id = step.text("step_id")
        private val url = step.text("url")
        fun matches(step: JsonObject) = type == step.text("type") && id == step.text("step_id") &&
            url == step.text("url") && entries == fields(step) && code == step.text("copy_text") && (type != "progress" || image == step.text("image"))
    }

    /** A connection being made. [relay] opens its pages on this server, for a browser that cannot reach Music Assistant. */
    private inner class Flow(val id: String, val userId: String, val service: String, val before: Set<String>, val repair: String?, val app: String) {
        val relay = secret(24)
        private val visits = mutableListOf<Visit>()

        @Synchronized fun observe(step: JsonObject) {
            if (visits.lastOrNull()?.matches(step) == false) visits.clear()
        }

        // Leave time for somebody who scanned the previous code to finish on their phone.
        @Synchronized fun address(origin: String, step: JsonObject, target: String?, words: String?, until: Long?, paste: Paste? = null): String {
            val now = ticketTime()
            observe(step)
            visits.removeAll { now >= it.expires }
            val page = visits.lastOrNull { it.origin == origin && it.target == target && it.paste == paste && now - it.issued <= 5 * 60_000L }
                ?: Visit(now, step, origin, target, words, until, paste).also { visits.add(it) }
            return "$origin$PATH/open/${page.ticket}"
        }

        @Synchronized fun page(ticket: String) = visits.firstOrNull {
            it.ticket == ticket && !expired && over == null && finish == null && ticketTime() < it.expires
        }

        val began = System.currentTimeMillis()
        /** Forms without a question answered so far. */
        var skipped = 0
        val answers = Mutex()
        var spotifyForm: String? = null
        var approval: String? = null
        @Volatile var developerToken: String? = null
        val ending = Mutex()
        /** How it ended, `done` or `failed`; kept for whoever asks once more. */
        @Volatile var over: JsonObject? = null
        val expired get() = System.currentTimeMillis() - began >= FLOW_MILLIS
        @Synchronized fun end(result: JsonObject) = over ?: result.also { over = it; visits.clear() }
        @Volatile var lost = 0L
        @Volatile var finish: JsonObject? = null
        var checkingSince = 0L
        var failure = ServiceWords.missing
        fun waitStep() = j("id" to id, "service" to service, "type" to "wait")
    }
    private val flows = ConcurrentHashMap<String, Flow>()
    private val starting = ConcurrentHashMap<String, Mutex>()

    private fun flow(userId: String, id: String) = flows[id]?.takeIf { it.userId == userId }?.also { if (it.expired) stop(it, "timed_out") } ?: throw SubsonicError.notFound("Connection")

    /** Begins to connect [service] and answers with its first step. [origin] is this server as the browser reaches it. */
    suspend fun connect(userId: String, service: String, origin: String, app: String? = null): JsonObject {
        if (service !in OFFERED && service !in further) throw SubsonicError.notFound("Service")
        val (flow, step) = starting.getOrPut(userId) { Mutex() }.withLock {
            for (earlier in flows.values) if (earlier.userId == userId && earlier.over == null) stop(earlier, "replaced")
            start(userId, service, if (app == "dulcet-dev") app else "dulcet")
        }
        val watcher = watch(flow)
        currentCoroutineContext().job.invokeOnCompletion { if (it != null) stop(flow, "aborted") }
        try {
            currentCoroutineContext().ensureActive()
            if (step.text("type") !in setOf("finish", "abort")) attempt("a sign-in could not be followed by its events") {
                val events = listen(flow)
                watcher.invokeOnCompletion { events.abort() }
            }
            val first = first(flow, step, origin)
            return flow.over ?: first
        } catch (error: Exception) {
            if (error is MusicAssistantFailure) return stop(flow, ServiceWords.failure(error))
            stop(flow, "aborted")
            throw error
        }
    }

    private suspend fun start(userId: String, service: String, app: String): Pair<Flow, JsonObject> {
        look()
        // One whose sign-in stopped working gets a new sign-in and keeps its place; whoever gives up halfway has lost nothing.
        val sources = of(userId)
        val stale = sources.firstOrNull { it.own && it.service == service && !it.working }?.instance
        // The copying is looked at once more when it is back.
        if (stale != null) ctx.db.write { execute("DELETE FROM service_quiet WHERE instance=?", stale) }
        val command = if (stale == null) "config/providers/setup" else "config/providers/reconfigure"
        val before = sources.mapTo(HashSet()) { it.instance }
        // Once the request goes out we need its answer even if the device hangs up.
        currentCoroutineContext().ensureActive()
        val step = withContext(NonCancellable) {
            ask(userId, command, Duration.ofSeconds(60)) { if (stale == null) put("provider_domain", service) else put("instance_id", stale) }
        } as? JsonObject ?: throw MusicAssistantFailure(0, "$command: no step")
        val id = step.text("flow_id")?.takeIf { it.isNotBlank() } ?: throw MusicAssistantFailure(0, "$command: no flow")
        val flow = Flow(id, userId, service, before, stale, app)
        flows[id] = flow
        scope.launch {
            delay(FLOW_MILLIS)
            stop(flow, "timed_out")
            delay(60_000)
            flows.remove(id, flow)
        }
        return flow to step
    }

    private suspend fun first(flow: Flow, step: JsonObject, origin: String): JsonObject {
        val service = flow.service
        // The apps open the browser as soon as they get its address.
        if (service == SPOTIFY && step.text("type") == "external" && step.text("step_id") == "authenticate") {
            return j("id" to flow.id, "service" to service, "type" to "form", "title" to "Sign In to Spotify",
                "fields" to listOf(j("key" to "network", "type" to "note", "label" to ServiceWords.SPOTIFY_NETWORK)))
        }
        return present(flow, step, origin)
    }

    /** A flow is gone by the next poll. Listen as its owner before the person can answer the first step. */
    private suspend fun listen(flow: Flow): WebSocket {
        val signedIn = CompletableFuture<Boolean>()
        val listener = object : WebSocket.Listener {
            private val message = StringBuilder()
            override fun onText(socket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                message.append(data)
                if (last) {
                    val event = runCatching { json.parseToJsonElement(message.toString()) as JsonObject }.getOrNull()
                    message.clear()
                    if (event?.text("message_id") == "auth") signedIn.complete((event["result"] as? JsonObject)?.text("authenticated") == "true")
                    if (event?.text("event") == "setup_flow_updated" && event.text("object_id") == flow.id) {
                        val step = event["data"] as? JsonObject
                        if (step != null) when (step.text("type")) {
                            "abort" -> stop(flow, step.text("reason"), closed = true)
                            "finish" -> scope.launch { confirm(flow, step) }
                            else -> if (step.text("type") != null) flow.observe(step)
                        }
                    }
                }
                socket.request(1)
                return null
            }
        }
        val address = URI(settings.url.replaceFirst("http", "ws") + "/ws")
        val socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(3)).buildAsync(address, listener).await()
        try {
            val auth = j("message_id" to "auth", "command" to "auth", "args" to j("token" to person(flow.userId).token, "locale" to "en"))
            socket.sendText(auth.toString(), true).await()
            check(signedIn.orTimeout(3, TimeUnit.SECONDS).await())
            return socket
        } catch (error: Exception) {
            socket.abort()
            throw error
        }
    }

    /**
     * Follows a connection to its end, whether or not the app still does: ten seconds after that Music
     * Assistant begins to copy the person's library, unless it has been told not to.
     */
    private fun watch(flow: Flow) = scope.launch {
        while (flows[flow.id] === flow && flow.over == null) {
            delay(2_000)
            if (flow.over != null) break
            attempt("a connection being made was not followed") {
                val step = current(flow) ?: return@attempt
                when (step.text("type")) {
                    "finish" -> confirm(flow, step)
                    "abort" -> stop(flow, step.text("reason"), closed = true)
                }
            }
        }
    }

    /** A poll after the last event finds no flow. Refresh to turn off copying even if we missed the event. */
    private suspend fun current(flow: Flow): JsonObject? {
        flow.finish?.let { return it }
        return try {
            (ask(flow.userId, "config/flows/get") { put("flow_id", flow.id) } as JsonObject).also { flow.lost = 0; flow.observe(it) }
        } catch (error: MusicAssistantFailure) {
            if (error.status in 400..499 && error.status != 429) {
                stop(flow, ServiceWords.failure(error))
                return null
            }
            if (flow.lost == 0L) flow.lost = System.currentTimeMillis()
            if (error.status == 500) attempt("a lost sign-in could not be checked") { look() }
            if (flow.finish == null && System.currentTimeMillis() - flow.lost >= LOST_MILLIS) {
                stop(flow, if (error.status == 500) ServiceWords.interrupted else ServiceWords.failure(error))
            }
            flow.finish
        }
    }

    /** A finish names the instance it saved. It may still be loading, or loaded but unavailable. */
    private suspend fun confirm(flow: Flow, step: JsonObject): JsonObject = flow.ending.withLock {
        flow.over?.let { return it }
        if (flow.finish == null) {
            flow.finish = step
            flow.checkingSince = System.currentTimeMillis()
        }
        val instance = (flow.finish?.get("result") as? JsonObject)?.text("instance_id")
        val left = LOAD_MILLIS - (System.currentTimeMillis() - flow.checkingSince)
        if (left <= 0) return stop(flow, flow.failure, closed = true)
        val ready = withTimeoutOrNull(left) {
            try {
                look()
                val source = of(flow.userId).firstOrNull { it.own && it.service == flow.service && it.instance == instance }
                flow.failure = ServiceWords.missing
                if (source == null) return@withTimeoutOrNull false
                if (flow.repair != null) {
                    if (source.instance != flow.repair) return@withTimeoutOrNull false
                } else if (source.instance in flow.before) return@withTimeoutOrNull false
                flow.failure = ServiceWords.reconnect(serviceName(flow.service))
                source.working && ask(flow.userId, "providers").objects().any { it.text("instance_id") == instance && it.text("available") == "true" }
            } catch (error: MusicAssistantFailure) {
                flow.failure = ServiceWords.failure(error)
                false
            }
        }
        when {
            ready == true -> {
                // Retry promptly if switching off the library copy failed on the first look.
                fun quiet() = ctx.db.read { long("SELECT COUNT(*) FROM service_quiet WHERE instance=?", instance) } > 0
                if (!quiet()) scope.launch {
                    repeat(3) {
                        delay(1_500)
                        attempt("the new connection could not be checked") { look() }
                        if (quiet()) return@launch
                    }
                }
                flow.end(j("id" to flow.id, "service" to flow.service, "type" to "done"))
            }
            ready == null -> stop(flow, ServiceWords.unavailable, closed = true)
            else -> flow.over ?: flow.waitStep()
        }
    }

    suspend fun step(userId: String, id: String, origin: String): JsonObject {
        val flow = flow(userId, id)
        return respond(flow) { read(flow, origin) }
    }

    private suspend fun read(flow: Flow, origin: String): JsonObject {
        return flow.over ?: current(flow)?.let { present(flow, it, origin) } ?: flow.over ?: flow.waitStep()
    }

    /** Answers a form with [values]; at Apple Music's sign-in, with the `music-user-token` the device was given. */
    suspend fun answer(userId: String, id: String, values: JsonObject, origin: String): JsonObject {
        val flow = flow(userId, id)
        return respond(flow) { answer(flow, values, origin) }
    }

    private suspend inline fun respond(flow: Flow, block: () -> JsonObject) = flow.answers.withLock {
        try {
            val page = block()
            flow.over ?: page
        } catch (error: MusicAssistantFailure) {
            flow.over ?: stop(flow, ServiceWords.failure(error))
        }
    }

    private suspend fun answer(flow: Flow, values: JsonObject, origin: String): JsonObject {
        flow.over?.let { return it }
        flow.finish?.let { return confirm(flow, it) }
        if (flow.service == APPLE) values.text(APPLE_TOKEN)?.let { token ->
            hand(flow, mapOf(APPLE_TOKEN to token, "$APPLE_TOKEN-timestamp" to Instant.now().epochSecond.toString()))
            return read(flow, origin)
        }
        if (flow.service == SPOTIFY) {
            val form = flow.spotifyForm ?: return read(flow, origin)
            if (form in PLAYER_FORMS) {
                val key = flow.approval
                if (key == null || values != j(key to true)) {
                    val page = read(flow, origin)
                    if (key == null || flow.approval != key || page.text("type") != "form") return page
                    val problem = ServiceWords.approve
                    return JsonObject(page + j("error" to problem.message, "reason" to problem.reason))
                }
                flow.approval = null
                // A stored key can skip the terms, so get approval before choosing the player.
                if (form == PLAYER) {
                    val next = submit(flow, j(PLAYER to "soloist"))
                    if (next.text("type") != "form" || next.text("step_id") != TERMS) return present(flow, next, origin)
                }
                return present(flow, submit(flow, j(CONSENT to true)), origin)
            }
            if (values.keys.any { it.startsWith(APPROVAL) || it == CONSENT || it == PLAYER }) return read(flow, origin)
        }
        val whole = when {
            // SoundCloud's web player says it to everybody; nobody should have to look for it.
            flow.service == SOUNDCLOUD && values.text(CLIENT_ID) == null -> JsonObject(values + (CLIENT_ID to JsonPrimitive(soundCloudClient())))
            // The name is only there to tell accounts apart, and there is one of a service for each person.
            flow.service == YOUTUBE -> JsonObject(values + mapOf("username" to JsonPrimitive("dulcet-${flow.userId}"), "po_token_server_url" to JsonPrimitive(settings.youTubeHelper.orEmpty())))
            else -> values
        }
        return present(flow, submit(flow, whole), origin)
    }

    private suspend fun soundCloudClient(): String {
        val page = try {
            http.sendAsync(HttpRequest.newBuilder(URI("https://soundcloud.com/")).timeout(Duration.ofSeconds(20)).header("User-Agent", "Mozilla/5.0").build(), HttpResponse.BodyHandlers.ofString()).await().body()
        } catch (error: java.io.IOException) { throw MusicAssistantFailure(0, "soundcloud.com: ${error.javaClass.simpleName}") }
        return SOUNDCLOUD_CLIENT.find(page)?.groupValues?.get(1) ?: throw MusicAssistantFailure(0, "soundcloud.com names no client")
    }

    fun cancel(userId: String, id: String) { stop(flow(userId, id), "aborted") }

    private fun stop(flow: Flow, reason: String?, closed: Boolean = false) =
        stop(flow, problem(flow, reason) ?: ServiceWords.interrupted, closed)

    private fun stop(flow: Flow, problem: ServiceWords.Problem, closed: Boolean = false): JsonObject {
        val failed = j("id" to flow.id, "service" to flow.service, "type" to "failed", "reason" to problem.reason, "error" to problem.message)
        val result = flow.end(failed)
        if (result === failed && !closed && flow.finish == null) scope.launch {
            // A missing flow and a server fault both give 500.
            withTimeoutOrNull(60_000) {
                var pause = 1_000L
                while (true) {
                    try {
                        ask(flow.userId, "config/flows/abort", Duration.ofSeconds(10)) { put("flow_id", flow.id) }
                        break
                    } catch (error: CancellationException) { throw error } catch (_: Exception) {
                        delay(pause)
                        pause = (pause * 2).coerceAtMost(10_000L)
                    }
                }
            }
        }
        return result
    }

    private suspend fun submit(flow: Flow, values: JsonObject): JsonObject {
        flow.over?.let { return it }
        flow.finish?.let { return it }
        return ask(flow.userId, "config/flows/submit", Duration.ofSeconds(90)) { put("flow_id", flow.id); put("values", values) } as? JsonObject
            ?: throw MusicAssistantFailure(0, "config/flows/submit: no step")
    }

    /** A step as the apps show it: a form to fill in, a page to open, something to wait for, or the end. */
    private suspend fun present(flow: Flow, step: JsonObject, origin: String): JsonObject {
        flow.over?.let { return it }
        flow.finish?.let { return confirm(flow, it) }
        flow.observe(step)
        val spotifyForm = step.text("step_id").takeIf { flow.service == SPOTIFY && step.text("type") == "form" }
        if (flow.spotifyForm != spotifyForm) flow.approval = null
        flow.spotifyForm = spotifyForm
        // Signed in to on the service's own page, whose cookies fill in the form.
        val isSignIn = BROWSER[flow.service]?.let { browser -> step["entries"].objects().any { it.text("key") in browser.cookies } } == true
        val text = ServiceWords.text(flow.service, step.text("step_id"), step.text("description"), isSignIn)
        val title = ServiceWords.title(flow.service, step.text("step_id"), step.text("title"), isSignIn, serviceName(flow.service))
        fun answer(type: String, vararg more: Pair<String, Any?>) = JsonObject(j(
            "id" to flow.id, "service" to flow.service, "type" to type, "title" to title, "text" to text, *more,
        ).filterValues { it != JsonNull })
        val expires = (step["expires_at"] as? JsonPrimitive)?.doubleOrNull?.let { (it * 1000).toLong() }
        val until = expires?.let { Instant.ofEpochMilli(it).toString() }
        return when (step.text("type")) {
            "form" -> {
                val browser = BROWSER[flow.service]
                val fields = step["entries"].objects().filter { it.text("key") !in OURS[flow.service].orEmpty() }
                val errors = step["errors"] as? JsonObject ?: JsonObject(emptyMap())
                val baseError = problem(flow, errors.text("base"))
                fun form(fields: List<JsonObject>, url: String? = null): JsonObject {
                    val paste = if (url == null) pasteField(fields) else null
                    val short = when {
                        url != null -> flow.address(origin, step, null, null, expires)
                        paste != null -> flow.address(origin, step, paste.link, text ?: paste.help, expires, paste)
                        else -> null
                    }
                    return answer("form", "error" to baseError?.message, "reason" to baseError?.reason, "url" to url, "fields" to fields, "shortUrl" to short)
                }
                if (spotifyForm in PLAYER_FORMS) {
                    val field = fields.firstOrNull { it.text("key") == PLAYER }
                    if (spotifyForm == PLAYER && (field?.text("value") ?: field?.text("default_value")) == "librespot") {
                        return present(flow, submit(flow, j(PLAYER to "librespot")), origin)
                    }
                    // Even older apps return the switch key unchanged and its value as a Boolean.
                    val key = flow.approval ?: (APPROVAL + secret(18)).also { flow.approval = it }
                    val approve = j("key" to key, "type" to "switch", "label" to "Allow the Spotify player download", "required" to true)
                    return form(listOf(approve))
                }
                val developer = spotifyForm == "developer_optin"
                // An empty answer keeps a previous opt-in when reconnecting.
                if (developer && errors.isEmpty()) return present(flow, submit(flow, j("use_developer_key" to false)), origin)
                // Older apps replace any error above a sign-in page with the same message.
                if (developer || isSignIn && flow.service == "deezer" && errors.text("base") != null) {
                    return stop(flow, errors.text("base"))
                }
                // Nothing to decide on it: Apple Music's first page only leads to the next one. A sign-in that stopped working is
                // asked for anew, though Music Assistant would do with the old one.
                val cookie = browser?.cookies?.keys?.firstOrNull()
                fun required(field: JsonObject) = field.text("required") == "true" || cookie != null && field.text("key") == cookie
                fun value(field: JsonObject) = (field.text("value") ?: field.text("default_value")).takeUnless { field.text("type") == "secure_string" }
                fun advanced(field: JsonObject) = field.text("advanced") == "true" && !(required(field) && value(field).isNullOrBlank())
                val asks = isSignIn || spotifyForm in SPOTIFY_QUESTIONS || fields.any { it.text("type") !in NOTES && !advanced(it) && (required(it) || it["options"].objects().isNotEmpty()) }
                if (!asks && errors.isEmpty() && flow.skipped++ < 3) return present(flow, submit(flow, JsonObject(emptyMap())), origin)
                val url = browser?.page?.takeIf { isSignIn }
                form(fields.map { field ->
                    val type = field.text("type")
                    val spotifyKey = flow.service == SPOTIFY && field.text("key") == SPOTIFY_KEY
                    JsonObject(j(
                        "key" to field.text("key"), "type" to if (field["options"].objects().isNotEmpty()) "choice" else when (type) { "secure_string" -> "secret"; "boolean" -> "switch"; in NOTES -> "note"; else -> "text" },
                        "cookie" to browser?.cookies?.get(field.text("key")), "whole" to (true.takeIf { flow.service == YOUTUBE && isSignIn }), "label" to ServiceWords.label(flow.service, field.text("key"), field.text("label")), "help" to ServiceWords.help(field.text("description")), "link" to (if (spotifyKey) SPOTIFY_KEYS else field.text("help_link")), "linkTitle" to "Open Spotify's Page".takeIf { spotifyKey }, "required" to required(field), "advanced" to advanced(field),
                        "value" to value(field), "error" to problem(flow, field.text("key")?.let(errors::text))?.message,
                        "options" to field["options"].objects().map { j("value" to it.text("value"), "title" to (it.text("title") ?: it.text("value"))) },
                    ).filterValues { it != JsonNull })
                }, url)
            }
            "external" -> {
                val url = step.text("url") ?: return stop(flow, ServiceWords.interrupted)
                val target = if (flow.service == APPLE) {
                    flow.developerToken = flow.developerToken ?: developerToken(url)
                    "$origin$PATH/sign-in/${flow.relay}"
                } else returning(url, "$origin$PATH/callback/${flow.relay}")
                if (!webAddress(target)) return stop(flow, ServiceWords.interrupted)
                val words = text ?: "Enter this code to sign in.".takeUnless { step.text("copy_text").isNullOrBlank() }
                val short = flow.address(origin, step, target, words, expires)
                answer("open", "url" to target, "shortUrl" to short, "code" to step.text("copy_text"), "developerToken" to flow.developerToken, "until" to until)
            }
            "progress" -> {
                val progress = ServiceWords.progress(flow.service, step.text("step_id"), step.text("progress_text"))
                val image = step.text("image")?.takeIf { it.isNotBlank() }
                    ?: return answer("wait", "progress" to progress, "until" to until)
                if (image.length > MAX_PICTURE || !PICTURE.containsMatchIn(image) || image.endsWith(',')) return stop(flow, ServiceWords.interrupted)
                val words = listOfNotNull(ServiceWords.help(step.text("title")), ServiceWords.help(step.text("description")), progress).distinct().joinToString(" ")
                val url = flow.address(origin, step, step.text("url")?.takeIf(::webAddress), words, expires)
                answer("open", "url" to url, "shortUrl" to url, "code" to step.text("copy_text"), "until" to until)
            }
            "finish" -> confirm(flow, step)
            else -> stop(flow, step.text("reason"), closed = step.text("type") == "abort")
        }
    }

    private fun webAddress(url: String) = runCatching {
        val uri = URI(url)
        uri.scheme?.lowercase() in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null
    }.getOrDefault(false)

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
        if (flow.over != null || flow.finish != null || flow.expired) throw SubsonicError.notFound("Connection")
        val body = JsonObject(values.mapValues { JsonPrimitive(it.value) }).toString()
        val request = HttpRequest.newBuilder(URI("${settings.url}/setup_flow/callback/${flow.id}")).timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val status = try { http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode() } catch (error: java.io.IOException) { throw MusicAssistantFailure(0, "sign-in callback: ${error.javaClass.simpleName}") }
        if (status !in 200..299) throw MusicAssistantFailure(status, "sign-in callback: status $status")
    }

    /** The pages a browser meets on the way. Their address is known only to who began the connection. */
    internal fun install(route: Route) {
        route.route("$PATH/open/{ticket}") { handle {
            call.response.header("Cache-Control", "no-store")
            call.response.header("Referrer-Policy", "no-referrer")
            val ticket = call.parameters["ticket"].orEmpty()
            suspend fun expired() = call.respondText(EXPIRED, ContentType.Text.Plain, HttpStatusCode.NotFound)
            val (flow, visit) = flows.values.firstNotNullOfOrNull { flow ->
                flow.page(ticket)?.let { flow to it }
            } ?: return@handle expired()
            val person = personName(flow.userId) ?: return@handle expired()
            val nonce = secret(18)
            call.response.header("Content-Security-Policy", "default-src 'none'; img-src data:; style-src 'nonce-$nonce'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")
            call.response.header("X-Content-Type-Options", "nosniff")
            var error: String? = null
            when (call.request.httpMethod) {
                HttpMethod.Get -> Unit
                HttpMethod.Post -> {
                    val field = visit.paste ?: return@handle expired()
                    val value = body(call)?.get("answer")?.trim()
                    if (value.isNullOrEmpty()) error = "Paste your answer first."
                    else {
                        val next = respond(flow) {
                            // A second tap can arrive after the app or another phone has answered.
                            if (current(flow) == null || flow.page(ticket) !== visit) return@handle expired()
                            answer(flow, j(field.key to value), visit.origin)
                        }
                        val problem = next.text("error") ?: next["fields"].objects().firstNotNullOfOrNull { it.text("error") }
                            ?: return@handle call.respondText("Continue on your television.", ContentType.Text.Plain)
                        error = if (value in problem) "That didn’t work. Check your answer and try again." else problem
                        if (flow.page(ticket) == null) return@handle call.respondText(error, ContentType.Text.Plain)
                    }
                }
                else -> return@handle expired()
            }
            call.respondText(connectPage(flow, person, visit, nonce, error), ContentType.Text.Html)
        } }
        route.route("$PATH/sign-in/{relay}") { handle { page(call) { flow -> flow.developerToken?.let { SIGN_IN.replace("%TOKEN%", JsonPrimitive(it).toString()).replace("%CALLBACK%", "../callback/${flow.relay}").replace("%NAME%", name(flow)) } } } }
        route.route("$PATH/callback/{relay}") { handle { page(call) { flow ->
            // Whoever signed in may have been sent here by somebody else, so the page says whose Dulcet this is and asks.
            if (call.request.httpMethod != HttpMethod.Post) {
                val back = call.request.queryParameters.entries().mapNotNull { (name, all) -> all.firstOrNull()?.let { name to it } }.toMap()
                if ("code" in back || "error" !in back) return@page CONFIRM.replace("%SERVICE%", Players.escape(serviceName(flow.service))).replace("%FIELDS%", back.entries.joinToString("") { (name, value) -> "<input type=hidden name=\"${Players.escape(name)}\" value=\"${Players.escape(value)}\">" }).replace("%NAME%", name(flow))
                hand(flow, back)
                return@page DONE
            }
            hand(flow, body(call) ?: return@page null)
            DONE
        } } }
    }

    private fun openApp(flow: Flow, person: String): String {
        val base = "${flow.app}://services/#s=${ctx.journal.serverId.encodeURLParameter()}&person=${flow.userId.encodeURLParameter()}"
        val link = "$base&personName=${person.encodeURLParameter()}".takeIf { it.length <= 600 } ?: base
        return """<p class="lede">Use Dulcet on this phone to sign in.</p>
            <a class="go" href="${Players.escape(link)}">Open in Dulcet</a>
            <a class="get" href="https://getdulcet.com/">I don’t have it yet</a>"""
    }

    private fun pasteForm(field: Paste, service: String, error: String?): String {
        val link = field.link?.let {
            """<a class="go source" href="${Players.escape(it)}" target="_blank" rel="noopener noreferrer">${Players.escape(field.linkTitle ?: "Open $service")}</a>"""
        }.orEmpty()
        val message = error?.let { """<p role="alert">${Players.escape(it)}</p>""" }.orEmpty()
        return """$link<form method="post" autocomplete="off">
            <label>${Players.escape(field.label)}<input name="answer" required autocapitalize="off" spellcheck="false"></label>
            $message<button class="go">Continue</button></form>"""
    }

    private fun connectPage(flow: Flow, person: String, visit: Visit, nonce: String, error: String?): String {
        val service = flow.service
        val kind = kind(service) ?: ServiceKind(service, ServiceKind.name(service), "#303036")
        val symbol = kind.symbol?.let { ServiceKind.symbol(it) }?.let {
            """<img alt="" src="data:image/png;base64,${Base64.getEncoder().encodeToString(it)}">"""
        } ?: Players.escape(kind.name.take(1).uppercase())
        val code = visit.code?.takeIf { it.isNotBlank() }?.let { """<strong dir="ltr">${Players.escape(it)}</strong>""" }.orEmpty()
        val image = visit.image?.let { """<img class="picture" alt="Sign-in code" src="${Players.escape(it)}">""" }.orEmpty()
        val words = visit.words?.takeIf { it.isNotBlank() }?.let { "<p>${Players.escape(it)}</p>" }.orEmpty()
        val button = when {
            visit.paste != null -> pasteForm(visit.paste, kind.name, error)
            visit.type == "form" -> openApp(flow, person)
            visit.target != null -> """<a class="go" href="${Players.escape(visit.target)}" rel="noreferrer">Continue</a>"""
            else -> ""
        }
        val body = """<section class="connect"><div class="symbol" aria-hidden="true">$symbol</div>
            <h1>Connect <bdi>${Players.escape(kind.name)}</bdi> for <bdi>${Players.escape(person)}</bdi></h1>
            $code$image$words$button</section>"""
        return StartPage.layout(body, "Connect ${Players.escape(kind.name)}", nonce, """
            .connect{width:100%;max-width:460px;overflow-wrap:anywhere}
            .symbol{display:grid;place-items:center;width:4rem;height:4rem;margin-bottom:20px;border-radius:24%;background:${kind.color};color:white;font-size:2rem;font-weight:700}
            .symbol img{width:75%}
            .source{color:var(--gold);background:transparent;border:1px solid currentColor;margin-bottom:24px}
            input,button{width:100%;font:inherit;border:none}
            input{display:block;margin:6px 0 12px;padding:14px;border-radius:12px}
            [role=alert]{color:var(--gold)}
            button{cursor:pointer}
            strong{display:block;font-size:2rem;letter-spacing:.06em;user-select:all}
            .picture{display:block;margin:1rem auto;width:90%;max-height:50vh;object-fit:contain;background:white;padding:4%}
        """)
    }

    private fun name(flow: Flow) = Players.escape(personName(flow.userId).orEmpty())

    /** What a page of ours sent; null when it can't be read, which is nobody's business to log. */
    private suspend fun body(call: ApplicationCall): Map<String, String>? {
        val text = (call.readBodyLimited(MAX_BODY) as? BodyRead.Ok)?.text ?: return null
        return runCatching {
            if (call.request.contentType().match(ContentType.Application.Json)) (json.parseToJsonElement(text) as JsonObject).mapNotNull { (name, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { name to it } }.toMap()
            else text.parseUrlEncodedParameters().entries().mapNotNull { (name, all) -> all.firstOrNull()?.let { name to it } }.toMap()
        }.getOrNull()
    }

    private suspend fun page(call: ApplicationCall, content: suspend (Flow) -> String?) {
        call.response.header("Cache-Control", "no-store"); call.response.header("Referrer-Policy", "no-referrer"); call.response.header("X-Frame-Options", "DENY")
        val flow = flows.values.firstOrNull { java.security.MessageDigest.isEqual(it.relay.toByteArray(), call.parameters["relay"].orEmpty().toByteArray()) && !it.expired }
        if (flow?.over?.text("reason") == "replaced") {
            call.respondText("<!doctype html>$STYLE<p>${ServiceWords.REPLACED}", ContentType.Text.Html)
            return
        }
        val text = try { flow?.takeIf { it.over == null && it.finish == null }?.let { content(it) } } catch (_: MusicAssistantFailure) { null } catch (_: SubsonicError) { null }
        if (text == null) call.respondText(EXPIRED, ContentType.Text.Plain, HttpStatusCode.NotFound) else call.respondText(text, ContentType.Text.Html)
    }

    companion object {
        private const val APPLE = "apple_music"
        private const val APPLE_TOKEN = "music-user-token"
        /** The services songs can come from, by their names at Music Assistant. */
        private val SERVICES = ServiceKind.ALL.keys
        /** Those somebody can connect from an app. */
        val OFFERED = listOf(APPLE, "spotify", "tidal", "deezer", "qobuz", "soundcloud")
        /** Offered below those where this Music Assistant has them: nobody here has an account to try them with. */
        private val FURTHER = SERVICES - OFFERED.toSet() - ServiceKind.TECHNICAL - ServiceKind.SILENT
        private val NOTES = setOf("alert", "label", "divider", "icon", "image", "url", "action", "unknown")
        private const val PATH = "/streaming"
        private const val TOKEN = "music_assistant_token"
        private const val PASSWORD = "music_assistant_password"
        private const val SERVER = "music_assistant_server"
        private const val USER = "dulcet"

        /** A service whose sign-in Music Assistant takes as cookies: where to sign in, and the cookie for each field. */
        private class Browser(val page: String, val cookies: Map<String, String>)
        private const val SOUNDCLOUD = "soundcloud"
        private const val SPOTIFY = "spotify"
        private const val YOUTUBE = "ytmusic"
        /** What a form asks and this server answers. */
        private val OURS = mapOf(SOUNDCLOUD to setOf(CLIENT_ID), YOUTUBE to setOf("username", "po_token_server_url"))
        private const val PLAYER = "playback_backend"
        private const val TERMS = "soloist_terms"
        private const val APPROVAL = "approve-"
        private const val CONSENT = "soloist_download_consent"
        private const val SPOTIFY_KEY = "soloist_api_key"
        private val PLAYER_FORMS = setOf(PLAYER, TERMS)
        private val SPOTIFY_QUESTIONS = setOf(SPOTIFY_KEY, "soloist_repair")
        private const val SPOTIFY_KEYS = "https://developer.spotify.com/dashboard/soloist"
        private const val CLIENT_ID = "client_id"
        private val SOUNDCLOUD_CLIENT = Regex(""""hydratable":"apiClient","data":\{"id":"(\w+)"""")
        private val BROWSER = mapOf(
            SOUNDCLOUD to Browser("https://soundcloud.com/signin", mapOf("authorization" to "oauth_token", "refresh_token" to "oauth_refresh_token")),
            // The cookie that comes last. All of the site's are needed.
            YOUTUBE to Browser("https://www.youtube.com/signin?next=https%3A%2F%2Fmusic.youtube.com%2F", mapOf("cookie" to "LOGIN_INFO")),
            "deezer" to Browser("https://account.deezer.com/en/login/", mapOf("arl_token" to "arl")),
        )
        internal fun needsApp(service: String) = service in BROWSER

        private val QUESTION = setOf("key", "type", "required", "help_link", "label", "options")
        private val PERSONAL = Regex("""(?i)password|passphrase|passwd|username|user[ _-]?id|e[ _-]?mail|\b(?:name|user|login|pwd)\b|_name\b""")
        private val KEY = Regex("""(?i)(?:^|[ _-])(?:key|code|token)(?:$|[ _-])""")
        private const val EXPIRED = "Scan the code on your television again to continue."
        private const val FLOW_MILLIS = 30 * 60_000L
        private const val LOAD_MILLIS = 20_000L
        private const val LOST_MILLIS = 10_000L
        private const val LOGIN_MILLIS = 60 * 60_000L
        private const val MAX_PICTURE = 512 * 1024
        private val PICTURE = Regex("""^data:image/(?:png|jpeg|webp|svg\+xml)(?:;charset=utf-8)?(?:;base64)?,""", RegexOption.IGNORE_CASE)
        private const val MAX_BODY = 64 * 1024
        private val STATE = Regex("([?&]state=)([A-Za-z0-9_-]+)")
        private val APP_TOKEN = Regex("app_token\\s*=\\s*\"([A-Za-z0-9_.-]+)\"")
        private fun secret(bytes: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(SecureRandom()::nextBytes)).replace('_', 'a').replace('-', 'b')

        private const val STYLE = "<meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'><meta name=color-scheme content='light dark'><style>body{font:17px -apple-system,system-ui,sans-serif;display:grid;place-items:center;min-height:90vh;margin:0;text-align:center}button{font:inherit;font-weight:600;color:#fff;background:#d6002f;border:0;border-radius:14px;padding:14px 28px}</style>"
        private const val SIGN_IN = "<!doctype html><title>Apple Music</title>$STYLE<script src=https://js-cdn.music.apple.com/musickit/v3/musickit.js></script><main><p>%NAME% in Dulcet</p><button id=b>Sign In to Apple Music</button></main><script>b.onclick=async()=>{await MusicKit.configure({developerToken:%TOKEN%,app:{name:'Dulcet',build:'1'}});const t=await MusicKit.getInstance().authorize();if(!t)return;const r=await fetch('%CALLBACK%',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({'music-user-token':t,'music-user-token-timestamp':Math.floor(Date.now()/1000)})});if(r.ok)document.body.textContent='Go back to Dulcet'}</script>"
        private const val DONE = "<!doctype html><title>Dulcet</title>$STYLE<p>Go back to Dulcet"
        private const val CONFIRM = "<!doctype html><title>Dulcet</title>$STYLE<form method=post action='?'><p>Connect %SERVICE% to %NAME% in Dulcet?</p>%FIELDS%<button>Connect</button></form>"

        internal fun install(session: Db.Session) = with(session) {
            execute("CREATE TABLE IF NOT EXISTS service_person(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE, server TEXT NOT NULL, assistant_user TEXT NOT NULL, token BLOB NOT NULL, changed INTEGER NOT NULL, PRIMARY KEY(user_id,server))")
            // The connections whose copying of a library was switched off.
            execute("CREATE TABLE IF NOT EXISTS service_quiet(instance TEXT PRIMARY KEY)")
            execute("CREATE TABLE IF NOT EXISTS service_person_left(assistant_user TEXT PRIMARY KEY, server TEXT)")
            execute("CREATE TRIGGER IF NOT EXISTS service_person_gone AFTER DELETE ON service_person BEGIN INSERT OR IGNORE INTO service_person_left VALUES(OLD.assistant_user,OLD.server); END")
            execute("""CREATE TABLE IF NOT EXISTS service_source(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE, server TEXT NOT NULL, instance TEXT NOT NULL, service TEXT NOT NULL, account TEXT,
                own INTEGER NOT NULL, working INTEGER NOT NULL, nobodys INTEGER NOT NULL, place INTEGER NOT NULL, PRIMARY KEY(user_id,server,instance))""")
        }
    }
}
