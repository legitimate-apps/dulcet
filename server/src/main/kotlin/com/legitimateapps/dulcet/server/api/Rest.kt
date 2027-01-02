package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.plain
import com.legitimateapps.dulcet.server.media.RequestFiles
import com.legitimateapps.dulcet.server.SERVER_VERSION
import com.legitimateapps.dulcet.server.auth.AccountGuesses
import com.legitimateapps.dulcet.server.auth.AuthOutcome
import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.auth.Users
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.server.request.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.request.httpMethod
import io.ktor.server.request.queryString
import java.io.ByteArrayOutputStream
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.http.HttpMethod
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.ApiAuth
import com.legitimateapps.dulcet.server.v1.BodyRead
import com.legitimateapps.dulcet.server.v1.DeviceKey
import com.legitimateapps.dulcet.server.v1.hasBody
import com.legitimateapps.dulcet.server.v1.withBodyLimited
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory

/** A Subsonic error: answered as a `status="failed"` envelope with this code. */
class SubsonicError(val code: Int, override val message: String, val reason:String?=null, val retryAfterSeconds:Long?=null, val replacedBy: String?=null) : Exception(message) {
    companion object {
        fun missing(name: String) = SubsonicError(10, "Required parameter is missing: $name")
        fun notFound(what: String = "Data") = SubsonicError(70, "$what not found")
        fun notAuthorized() = SubsonicError(50, "User is not authorized for the given operation")
        val wrongCredentials = SubsonicError(40, "Wrong username or password")
    }
}

enum class Format { XML, JSON, JSONP }

/** One `/rest` request, authenticated, with its parameters merged from the query and a form body. */
class Call(
    val ktor: ApplicationCall,
    val method: String,
    private val parameters: Map<String, List<String>>,
    val format: Format,
    val callback: String?,
    val user: User,
    val body: String?,
    /** Whether whoever asked is still signed in, for an answer that takes a while. */
    val stillIn: () -> Boolean = { true },
) {
    fun param(name: String): String? = parameters[name]?.firstOrNull()
    fun params(name: String): List<String> = parameters[name].orEmpty()
    fun required(name: String): String = param(name)?.takeIf(String::isNotEmpty) ?: throw SubsonicError.missing(name)

    fun int(name: String, default: Int): Int = param(name)?.toIntOrNull() ?: default
    fun intOrNull(name: String): Int? = param(name)?.toIntOrNull()
    fun long(name: String): Long? = param(name)?.toLongOrNull()
    fun bool(name: String, default: Boolean): Boolean = param(name)?.let { it.equals("true", true) || it == "1" } ?: default

    /** `size`-style parameter clamped to [0, max]. */
    fun size(name: String, default: Int, max: Int = 500): Int = int(name, default).coerceIn(0, max)
}

sealed interface Reply {
    class Envelope(val node: Node) : Reply
    /** The handler already answered (binary bodies). */
    data object Handled : Reply
}

typealias Handler = suspend (Call) -> Reply

object Envelope {
    val JSONP_CALLBACK = Regex("[A-Za-z_$][A-Za-z0-9_$.]*")
    const val API_VERSION = "1.16.1"
    const val NAMESPACE = "http://subsonic.org/restapi"

    fun root(status: String): Node = Node("subsonic-response").apply {
        this["status"] = status
        this["version"] = API_VERSION
        this["type"] = "dulcet"
        this["serverVersion"] = SERVER_VERSION
        this["openSubsonic"] = true
    }

    fun error(code: Int, message: String, reason:String?=null, retryAfterSeconds:Long?=null, replacedBy: String?=null): Node = root("failed").apply {
        child("error") {
            this["code"] = code
            this["message"] = message
            this["reason"] = reason
            this["retryAfterSeconds"] = retryAfterSeconds
            this["dulcetReplacedBy"] = replacedBy
        }
    }

    fun render(node: Node, format: Format, callback: String?): TextContent = when (format) {
        Format.XML -> {
            val out = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
            node.writeXml(out, NAMESPACE)
            TextContent(out.toString(), ContentType.parse("application/xml; charset=utf-8"))
        }
        Format.JSON -> TextContent(
            kotlinx.serialization.json.JsonObject(mapOf("subsonic-response" to node.toJson())).toString(),
            ContentType.parse("application/json; charset=utf-8"),
        )
        Format.JSONP -> TextContent(
            "${callback?.takeIf { JSONP_CALLBACK.matches(it) } ?: "callback"}(" + kotlinx.serialization.json.JsonObject(mapOf("subsonic-response" to node.toJson())) + ");",
            ContentType.parse("application/javascript; charset=utf-8"),
        )
    }
}

/** Thrown when a caller or account has exceeded its password-guess limit. */
internal class RateLimitedException(val retryAfterSeconds: Long) : RuntimeException("Too many attempts")

/**
 * The `/rest` dispatcher. Every endpoint answers at `/rest/<name>` and `/rest/<name>.view`, by
 * GET or by POST with a form body (the `formPost` extension). Authentication is checked here once;
 * only `getOpenSubsonicExtensions` is open, as the OpenSubsonic spec requires.
 */
class RestApi(private val users: Users, private val handlers: Map<String, Handler>, private val open: Set<String>, private val db: Db? = null, private val clientAddresses: com.legitimateapps.dulcet.server.auth.ClientAddresses = com.legitimateapps.dulcet.server.auth.ClientAddresses(),
    private val auth: ApiAuth? = null, private val clock: () -> Long = System::nanoTime, private val accountGuesses: AccountGuesses = AccountGuesses(clock = clock), private val bodyTimeoutMillis: Long? = null) {
    private val log = LoggerFactory.getLogger(RestApi::class.java)
    private val failures = LinkedHashMap<String, Pair<Int, Long>>()
    private fun secondsLeft(started: Long, now: Long): Long =
        ((60_000_000_000L - (now - started) + 999_999_999L) / 1_000_000_000L).coerceIn(1L, 60L)
    private fun blocked(peer: String): Long? = synchronized(failures) {
        val entry = failures[peer] ?: return@synchronized null
        val now = clock()
        if (now - entry.second >= 60_000_000_000L) { failures.remove(peer); null }
        else if (entry.first >= 10) secondsLeft(entry.second, now) else null
    }
    private fun recordFailure(peer: String) = synchronized(failures) {
        val now = clock()
        if (failures.size >= 4096 && peer !in failures) {
            failures.entries.removeIf { now - it.value.second >= 60_000_000_000L }
            if (failures.size >= 4096) failures.entries.minWithOrNull(compareBy<Map.Entry<String, Pair<Int, Long>>> { it.value.first }.thenBy { it.value.second })?.let { failures.remove(it.key) }
        }
        val prior = failures[peer]?.takeIf { now - it.second < 60_000_000_000L }
        failures[peer] = ((prior?.first ?: 0) + 1) to (prior?.second ?: now)
    }

    /** Networks that got into an account since the server started, so a flood elsewhere does not cut them off. */
    private val letIn = object : LinkedHashMap<String, Unit>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > 4096
    }

    /** Somebody with many addresses is stopped here, and whoever was in before goes on listening meanwhile. */
    private fun besieged(peer: String, name: String, account: String): Long? {
        if (synchronized(letIn) { "$peer $account" in letIn }) return null
        return accountGuesses.retryAfterSeconds(name)
    }

    fun install(route: Route) {
        for (method in listOf("stream", "getTranscodeStream", "connectDulcetStreaming")) for (suffix in listOf("", ".view")) {
            route.route("/rest/$method$suffix") {
                install(HttpRequestLifecycle) { cancelCallOnClose = true }
                handle { dispatch(call, method) }
            }
        }
        route.route("/rest/{method}") {
            handle { dispatch(call, call.parameters["method"].orEmpty().removeSuffix(".view")) }
        }
    }

    private suspend fun dispatch(call: ApplicationCall, method: String) {
        val handler = handlers[method]
        if (handler == null) {
            call.respondText("404 page not found\n", ContentType.Text.Plain, HttpStatusCode.NotFound)
            return
        }
        val lyricSearch = method == "searchDulcetLyrics"
        if (lyricSearch && call.request.queryString().length > 65536) {
            call.respond(io.ktor.http.HttpStatusCode.PayloadTooLarge)
            return
        }
        val directory = method == "getDulcetConnections"
        if (directory) {
            call.response.headers.append("Cache-Control", "private, no-store")
            if (call.request.httpMethod != HttpMethod.Post || call.request.queryString().isNotEmpty() ||
                !call.request.contentType().match(ContentType.Application.FormUrlEncoded)) {
                call.respond(Envelope.render(Envelope.error(10, "Directory requires form POST without query parameters"), Format.JSON, null))
                return
            }
        }
        val merged = LinkedHashMap<String, MutableList<String>>()
        // Parsed here rather than by Ktor, whose parsers keep only the first 1000 parameters: a
        // playlist replace sends one songId per entry.
        fun merge(encoded: String): Boolean {
            fun decode(text: String) = runCatching { java.net.URLDecoder.decode(text, Charsets.UTF_8) }.getOrDefault(text)
            var start = 0
            while (start <= encoded.length) {
                val amp = encoded.indexOf('&', start).let { if (it < 0) encoded.length else it }
                if (amp > start) {
                    // Looked for in this field only: over the whole body, fields without a = take quadratic time.
                    val field = encoded.substring(start, amp)
                    val eq = field.indexOf('=')
                    val key = decode(if (eq < 0) field else field.substring(0, eq))
                    if (key !in merged && merged.size >= MAX_REST_FIELDS) return false
                    merged.getOrPut(key) { ArrayList() }.add(if (eq < 0) "" else decode(field.substring(eq + 1)))
                }
                start = amp + 1
            }
            return true
        }
        if (!merge(call.request.queryString())) { call.respond(HttpStatusCode.BadRequest); return }
        val peer = clientAddresses.bucketKey(call)
        val key = call.request.headers[io.ktor.http.HttpHeaders.Authorization]
        var body: String? = null
        if (call.request.httpMethod == HttpMethod.Post && call.request.hasBody()) {
            val type = call.request.contentType()
            val form = type.match(ContentType.Application.FormUrlEncoded)
            if (!form && lyricSearch) {
                call.respond(HttpStatusCode.UnsupportedMediaType)
                return
            }
            val limit = if (directory || lyricSearch) 65536 else MAX_REST_BODY
            // Hold any large-body slot until form decoding completes so expanded fields stay bounded too.
            val ok = call.withBodyLimited(limit, peer = peer, timeoutMillis = bodyTimeoutMillis, authenticated = { auth?.deviceKey(key) is DeviceKey.Good }) { read ->
                when (read) {
                    is BodyRead.Ok -> if (form) {
                        if (!merge(read.text)) { call.respond(HttpStatusCode.BadRequest); false } else true
                    } else {
                        body = read.text; true
                    }
                    BodyRead.TooLarge -> { call.respond(HttpStatusCode.PayloadTooLarge); false }
                    BodyRead.TimedOut -> { call.response.headers.append(io.ktor.http.HttpHeaders.RetryAfter, "5"); call.respondText("Request body timed out", ContentType.Text.Plain, HttpStatusCode.TooManyRequests); false }
                    BodyRead.Busy -> { call.response.headers.append(io.ktor.http.HttpHeaders.RetryAfter, "5"); call.respondText("Too many large requests", ContentType.Text.Plain, HttpStatusCode.TooManyRequests); false }
                }
            }
            if (!ok) return
        }
        val format = when (merged["f"]?.firstOrNull()) {
            "json" -> Format.JSON
            "jsonp" -> Format.JSONP
            else -> Format.XML
        }
        if (directory && (format != Format.JSON || !ApiAuth.holdsDeviceKey(key) &&
            (merged["p"] != null || merged["t"]?.size != 1 || merged["s"]?.size != 1 || merged["u"]?.size != 1))) {
            call.respond(Envelope.render(Envelope.error(10, "Directory requires JSON and salted token form authentication"), Format.JSON, null)); return
        }
        val callback = merged["callback"]?.firstOrNull()
        if (format == Format.JSONP && callback != null && !Envelope.JSONP_CALLBACK.matches(callback)) {
            call.respond(Envelope.render(Envelope.error(10, "Invalid JSONP callback"), Format.JSON, null))
            return
        }
        val reply: Node = try {
            suspend fun answer(): Reply {
                val device = if (method in open) null else device(merged, key)
                val user = device?.user ?: if (method in open) anonymous else authenticate(merged, peer)
                return handler(Call(call, method, merged, format, callback, user, body, if (device == null) ({ true }) else ({ auth!!.isActive(device.id) })))
            }
            val result = when {
                db == null || method in OUTSIDE || method in open -> answer()
                // One transaction, with the password in it: the answer is one state of the server, and a
                // write follows from what the caller may do when it is made. A read that writes after all
                // is run again as a write. Nothing in it may change threads, hence runBlocking.
                else -> {
                    if (method in WRITING) db.read { device(merged, key) ?: authenticate(merged, peer) }
                    RequestFiles.answer {
                        fun transaction() = RequestFiles.attempt { runBlocking { answer() } }
                        if (method in WRITING) db.write { transaction() } else db.read { transaction() }
                    }
                }
            }
            when (result) {
                is Reply.Envelope -> result.node
                Reply.Handled -> return
            }
        } catch (error: RateLimitedException) {
            call.response.headers.append(io.ktor.http.HttpHeaders.RetryAfter, error.retryAfterSeconds.toString())
            call.respondText("Too many attempts", ContentType.Text.Plain, HttpStatusCode.TooManyRequests)
            return
        } catch (error: com.legitimateapps.dulcet.server.media.TranscodeBusyException) {
            call.response.headers.append(io.ktor.http.HttpHeaders.RetryAfter, "1")
            call.respondText("Transcode capacity reached", ContentType.Text.Plain, HttpStatusCode.TooManyRequests)
            return
        } catch (error: SubsonicError) {
            if (method == "stream" && error.retryAfterSeconds != null && error.reason?.startsWith("service-") == true) {
                call.response.headers.append(io.ktor.http.HttpHeaders.RetryAfter, error.retryAfterSeconds.toString())
                call.response.headers.append("Dulcet-Reason", error.reason)
                call.respondText(error.message, ContentType.Text.Plain, HttpStatusCode.TooManyRequests)
                return
            }
            if (method == "stream" && "mix" in merged && error.code == 70) call.response.status(HttpStatusCode.NotFound)
            Envelope.error(error.code, error.message, error.reason, error.retryAfterSeconds, error.replacedBy)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            // Range readers routinely disconnect on seek. A committed binary reply cannot
            // become a second, XML response (and the peer may already have gone away).
            if (call.response.isCommitted) throw error
            // Never echo the request (its query carries credentials); the method name is enough.
            log.error("{} failed: {}", method, error.plain())
            Envelope.error(0, "Internal server error")
        }
        call.respondCompressed(Envelope.render(reply, format, callback))
    }

    /** A list of 500 albums is 340 KB of text and a fifteenth of that compressed, which counts on mobile data. */
    private suspend fun ApplicationCall.respondCompressed(content: TextContent) {
        val plain = content.bytes()
        if (plain.size < 1024) return respond(content)
        response.headers.append(io.ktor.http.HttpHeaders.Vary, io.ktor.http.HttpHeaders.AcceptEncoding)
        val accepted = io.ktor.http.parseHeaderValue(request.headers[io.ktor.http.HttpHeaders.AcceptEncoding]).any { it.value.equals("gzip", ignoreCase = true) && it.quality > 0 }
        if (!accepted) return respond(content)
        val packed = ByteArrayOutputStream(plain.size / 8)
        java.util.zip.GZIPOutputStream(packed).use { it.write(plain) }
        response.headers.append(io.ktor.http.HttpHeaders.ContentEncoding, "gzip")
        respondBytes(packed.toByteArray(), content.contentType)
    }

    /**
     * Who asks, when a device's own key is in the header. Null without one. The key never stands in an address, and a wrong one doesn't
     * count towards [blocked]: it can't be guessed, and a device that was taken out and keeps asking would shut out everybody behind
     * the same router.
     */
    private fun device(parameters: Map<String, List<String>>, header: String?): DeviceKey.Good? {
        val key = auth?.deviceKey(header) ?: return null
        if (listOf("u", "t", "s", "p", "apiKey").any { it in parameters }) throw SubsonicError(43, "Multiple conflicting authentication mechanisms provided")
        listOf("v", "c").forEach { if (parameters[it]?.firstOrNull().isNullOrEmpty()) throw SubsonicError.missing(it) }
        return when (key) {
            is DeviceKey.Good -> key
            DeviceKey.Removed -> throw SubsonicError(44, "This device was removed from the account", "device-removed")
            DeviceKey.SignInAgain -> throw SubsonicError(44, "This device has to sign in again", "sign-in-again")
        }
    }

    private fun authenticate(parameters: Map<String, List<String>>, peer: String): User {
        fun one(name: String) = parameters[name]?.firstOrNull()
        if (one("apiKey") != null) throw SubsonicError(42, "Authentication mechanism not supported")
        val name = one("u")?.takeIf(String::isNotEmpty) ?: throw SubsonicError.missing("u")
        if (one("v").isNullOrEmpty()) throw SubsonicError.missing("v")
        if (one("c").isNullOrEmpty()) throw SubsonicError.missing("c")
        val token = one("t")
        val salt = one("s")
        val password = one("p")
        blocked(peer)?.let { throw RateLimitedException(it) }
        val account = AccountGuesses.key(name)
        besieged(peer, name, account)?.let { throw RateLimitedException(it) }
        val outcome = when {
            token != null && salt != null -> users.authenticateToken(name, token, salt)
            password != null -> users.authenticatePassword(name, password)
            else -> throw SubsonicError(10, "Required parameter is missing: p or t and s")
        }
        return when (outcome) {
            is AuthOutcome.Ok -> outcome.user.also { synchronized(letIn) { letIn["$peer $account"] = Unit } }
            AuthOutcome.WrongCredentials -> { recordFailure(peer); accountGuesses.recordFailure(name); throw SubsonicError.wrongCredentials }
        }
    }

    companion object {
        private const val MAX_REST_BODY = 2 * 1024 * 1024
        private const val MAX_REST_FIELDS = 100
        val anonymous = User(id = "", name = "", isAdmin = false)

        /** Answered with files, ffmpeg, somebody else's server or work on another thread, which no transaction may wait for. */
        private val OUTSIDE = setOf(
            "getDulcetStation", "stream", "download", "getCoverArt", "getTranscodeDecision", "getTranscodeStream", "getLyrics", "getLyricsBySongId",
            "searchDulcetDiscover", "getDulcetDiscoverShelf", "getDulcetDiscoverArtist", "getDulcetDiscoverArtistAlbums", "getDulcetDiscoverAlbum",
            "getDulcetDiscoverAlbumTracks", "getDulcetCompleteAlbum", "searchDulcetDiscoverPlaylists", "getDulcetDiscoverPlaylist", "getDulcetDiscoverCoverArt",
            // These may read the whole library, on another thread and in transactions of their own.
            "getDulcetDjChanges", "getDulcetPlaylistMaker", "setDulcetPlaylistMaker", "getDulcetPlaylistRecipes", "getDulcetPlaylistRecipe", "getDulcetPlaylistIngredients",
            "saveDulcetPlaylistRecipe", "removeDulcetPlaylistRecipe", "askDulcetPlaylistQuestions", "makeDulcetPlaylist", "cancelDulcetPlaylist", "undoDulcetPlaylist",
            // Music Assistant answers these, and may take a minute.
            "getDulcetStreaming", "getDulcetStreamingFinds", "findDulcetStreamingSongs", "orderDulcetStreaming", "disconnectDulcetStreaming", "connectDulcetStreaming", "getDulcetStreamingStep", "answerDulcetStreamingStep",
            "cancelDulcetStreamingStep", "setDulcetStreamingTaste",
        )
        private val WRITING = setOf(
            "star", "unstar", "setRating", "scrobble", "createPlaylist", "updatePlaylist", "deletePlaylist", "setDulcetLibraryShows",
            "addToDulcetLibrary", "removeFromDulcetLibrary", "addToDulcetWishlist", "removeFromDulcetWishlist", "rejectDulcetDiscoverMatch", "getDulcetConnections",
            "createDulcetPlaylistFolder", "updateDulcetPlaylistFolder", "deleteDulcetPlaylistFolder", "moveDulcetPlaylists",
            "createDulcetSmartPlaylist", "updateDulcetSmartPlaylist",
        )
    }
}

fun ok(build: Node.() -> Unit = {}): Reply = Reply.Envelope(Envelope.root("ok").apply(build))
