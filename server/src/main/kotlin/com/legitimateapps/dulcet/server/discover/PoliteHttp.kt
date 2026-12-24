package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.USER_AGENT
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

interface DiscoverClock {
    fun wallMillis(): Long
    fun monotonicNanos(): Long
    suspend fun sleepMillis(millis: Long)
}
object SystemDiscoverClock : DiscoverClock {
    override fun wallMillis() = System.currentTimeMillis()
    override fun monotonicNanos() = System.nanoTime()
    override suspend fun sleepMillis(millis: Long) = delay(millis)
}
data class UpstreamResponse(val status: Int, val headers: Map<String,List<String>>, val body: ByteArray)
class UpstreamUnavailable(val retryAfterMillis: Long? = null, val reason: UpstreamFailure = UpstreamFailure.Unavailable) : RuntimeException("Discovery source unavailable")

/** A single shared instance owns every client's origin queue. The only caller headers accepted are the
 * credential headers of operator-configured integrations ([CREDENTIAL_HEADERS]) and the server operator's own
 * upstream `Authorization`; each goes only to the base it was configured for (redirects are never followed),
 * and none reaches a URL, a diagnostic line or an error message. */
class PoliteHttp(private val clock: DiscoverClock = SystemDiscoverClock, private val userAgent: String = USER_AGENT, private val diagnostics: DiscoverDiagnostics = DiscoverDiagnostics.shared) : AutoCloseable {
    private class Gate {
        /** Held only while a request waits for its turn to start; [atOnce] is how many may be under way. */
        val turn = Mutex(); val waiting = AtomicInteger()
        @Volatile var atOnce = Semaphore(1); @Volatile var timeoutSeconds = 10L
        var lastStart: Long? = null; @Volatile var blockedUntil = 0L; var gapMillis = 1000L
        /** Pictures have no gap between them: the Cover Art Archive sets no rate, and each can take many seconds. */
        val pictures = Semaphore(6)
    }
    private val gates = ConcurrentHashMap<UpstreamOrigin,Gate>()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()
    /** For the public sources: under load they can take 10 s to accept a connection (MusicBrainz, 2026-12-24). */
    private val patientClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NEVER).build() }
    @Volatile private var closed = false
    var onRequest: (() -> Unit)? = null
    private fun gate(uri: URI) = gates.computeIfAbsent(UpstreamOrigin.of(uri)) { Gate() }
    /** [gapMillis] lies between the starts of two requests. A [public] source gets more time, and up to four of them at once, so that a slow one is not a queue. */
    fun configureOrigin(baseUrl: String, gapMillis: Long, public: Boolean = false) {
        DiscoverSettings.validateBase(baseUrl)
        require(gapMillis >= 0)
        val uri=URI(baseUrl)
        require(!uri.host.lowercase().endsWith("musicbrainz.org") || gapMillis>=1000)
        gate(uri).let { it.gapMillis=gapMillis; if(public) { it.atOnce=Semaphore(4); it.timeoutSeconds=30 } }
    }
    companion object { val CREDENTIAL_HEADERS = setOf("X-Api-Key", "X-Emby-Token") }
    suspend fun get(baseUrl: String, path: String, query: Map<String,String>, maxBytes: Int = 8*1024*1024, credentials: Map<String,String> = emptyMap(), authorization: String? = null): UpstreamResponse {
        DiscoverSettings.validateBase(baseUrl)
        require(path.startsWith("/") && !path.startsWith("//") && '?' !in path && '#' !in path)
        require(maxBytes>0)
        val encoded=query.toSortedMap().entries.joinToString("&") { (k,v) -> "${URLEncoder.encode(k, Charsets.UTF_8)}=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        val uri=URI(baseUrl.trimEnd('/')+path+if(encoded.isEmpty()) "" else "?$encoded")
        return request(uri,maxBytes,credentials=credentials,authorization=authorization)
    }
    /** One call to a service beside this server that also changes something there. Never repeated and never queued behind the
     * polite gap: whoever calls decides what a lost answer means. Same rules for credentials and redirects as [get]. */
    suspend fun send(method: String, baseUrl: String, path: String, query: Map<String,String>, body: ByteArray?, credentials: Map<String,String>, timeoutSeconds: Long, maxBytes: Int = 32*1024*1024): UpstreamResponse {
        DiscoverSettings.validateBase(baseUrl)
        require(path.startsWith("/") && !path.startsWith("//") && '?' !in path && '#' !in path)
        require(credentials.keys.all { it in CREDENTIAL_HEADERS } && credentials.values.all { v -> v.isNotEmpty() && v.all { it.code in 0x21..0x7e } })
        if(closed) throw UpstreamUnavailable(reason=UpstreamFailure.Closed)
        val encoded=query.toSortedMap().entries.joinToString("&") { (k,v) -> "${URLEncoder.encode(k, Charsets.UTF_8)}=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        val request=HttpRequest.newBuilder(URI(baseUrl.trimEnd('/')+path+if(encoded.isEmpty()) "" else "?$encoded")).timeout(Duration.ofSeconds(timeoutSeconds)).header("User-Agent",userAgent).header("Accept","application/json")
            .apply { credentials.forEach { (k,v) -> header(k,v) }; if(body!=null) header("Content-Type","application/json") }
            .method(method,if(body==null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val sending=client.sendAsync(request,HttpResponse.BodyHandler { BoundedBody(maxBytes) })
        return try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { sending.cancel(true) }
                sending.copy().orTimeout(timeoutSeconds,java.util.concurrent.TimeUnit.SECONDS).whenComplete { value,error ->
                    if(error!=null) { sending.cancel(true); continuation.resumeWith(Result.failure(error)) }
                    else continuation.resumeWith(Result.success(UpstreamResponse(value.statusCode(),value.headers().map().mapKeys { it.key.lowercase() },value.body())))
                }
            }
        } catch(e: CancellationException) { currentCoroutineContext().ensureActive(); throw UpstreamUnavailable(reason=UpstreamFailure.Transport) }
          catch(_: Exception) { throw UpstreamUnavailable(reason=UpstreamFailure.Transport) }
    }
    suspend fun pause(millis: Long) = clock.sleepMillis(millis)
    /** With [pinned] it is a picture, and [pictureMillis] is how long its source may take over it. */
    internal suspend fun request(uri: URI, maxBytes: Int, pinned: java.net.InetAddress? = null, credentials: Map<String,String> = emptyMap(), authorization: String? = null, pictureMillis: Long = 10_000): UpstreamResponse {
        require(credentials.keys.all { it in CREDENTIAL_HEADERS } && credentials.values.all { v -> v.isNotEmpty() && v.all { it.code in 0x21..0x7e } })
        // Credentials go only to an operator origin over the ordinary client, never to a pinned image host.
        require((credentials.isEmpty() && authorization==null) || pinned==null)
        val started=clock.monotonicNanos()
        var status: Int?=null
        var outcome: UpstreamFailure?=null
        var appliedBackoff=false
        var sent=false
        val g=gate(uri)
        if(g.waiting.incrementAndGet()>65) {
            g.waiting.decrementAndGet()
            diagnostics.http(uri,clock.monotonicNanos()-started,null,UpstreamFailure.WaitingCap,false,false)
            throw UpstreamUnavailable(reason=UpstreamFailure.WaitingCap)
        }
        try {
            suspend fun send(): UpstreamResponse {
                if(closed) throw UpstreamUnavailable(reason=UpstreamFailure.Closed)
                fun checkBackoff() {
                    val remaining=g.blockedUntil-clock.monotonicNanos()
                    if(remaining>0) throw UpstreamUnavailable((remaining+999_999)/1_000_000,UpstreamFailure.Backoff)
                }
                fun start() { g.lastStart=clock.monotonicNanos(); sent=true; onRequest?.invoke() }
                if(pinned!=null) { checkBackoff(); start() } else g.turn.withLock {
                    checkBackoff()
                    g.lastStart?.let { start ->
                        val remaining=g.gapMillis*1_000_000-(clock.monotonicNanos()-start)
                        if(remaining>0) clock.sleepMillis((remaining+999_999)/1_000_000)
                    }
                    currentCoroutineContext().ensureActive(); checkBackoff(); start()
                }
                return try {
                    val response=if(pinned!=null) PinnedImageHttp.get(uri,pinned,maxBytes,userAgent,pictureMillis) else withContext(Dispatchers.IO) {
                        val req=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(g.timeoutSeconds)).header("User-Agent",userAgent).header("Accept","application/json, image/*").apply { credentials.forEach { (k,v) -> header(k,v) }; if(authorization!=null) header("Authorization",authorization) }.GET().build()
                        val sending=(if(g.timeoutSeconds>10) patientClient else client).sendAsync(req,HttpResponse.BodyHandler { info -> status=info.statusCode(); BoundedBody(maxBytes) })
                        val future=sending.copy().orTimeout(g.timeoutSeconds,java.util.concurrent.TimeUnit.SECONDS)
                        val received=suspendCancellableCoroutine<HttpResponse<ByteArray>> { continuation ->
                            continuation.invokeOnCancellation { sending.cancel(true) }
                            future.whenComplete { value,error ->
                                if(error!=null) { sending.cancel(true); continuation.resumeWith(Result.failure(error)) }
                                else continuation.resumeWith(Result.success(value))
                            }
                        }
                        UpstreamResponse(received.statusCode(),received.headers().map().mapKeys { it.key.lowercase() },received.body())
                    }
                    status=response.status
                    val headers=response.headers
                    val delay=backoff(response.status,headers)
                    if(delay!=null) {
                        g.blockedUntil=maxOf(g.blockedUntil,clock.monotonicNanos()+delay*1_000_000)
                        appliedBackoff=delay>0
                    }
                    if(response.status==429 || response.status==503) throw UpstreamUnavailable(delay,UpstreamFailure.HttpStatus)
                    val length=headers["content-length"]?.firstOrNull()?.toLongOrNull()
                    if(response.body.size>maxBytes || (length!=null && length!=response.body.size.toLong())) throw UpstreamUnavailable(reason=UpstreamFailure.Body)
                    response
                } catch(e: CancellationException) { throw e }
                  catch(e: UpstreamUnavailable) { throw e }
                  catch(e: Exception) {
                      val cause=generateSequence(e as Throwable) { it.cause }.take(8).last()
                      val timeout=cause is java.net.http.HttpTimeoutException || cause is java.util.concurrent.TimeoutException || cause is java.net.SocketTimeoutException
                      throw UpstreamUnavailable(reason=(cause as? UpstreamUnavailable)?.reason ?: if(timeout) UpstreamFailure.Timeout else UpstreamFailure.Transport)
                  }
            }
            return if(pinned!=null) g.pictures.withPermit { send() } else g.atOnce.withPermit { send() }
        } catch(e:CancellationException) { outcome=UpstreamFailure.Cancelled; throw e }
          catch(e:UpstreamUnavailable) { outcome=e.reason; throw e }
          finally {
              g.waiting.decrementAndGet()
              // Cancellation is classified separately, including whether a wire request started.
              diagnostics.http(uri,clock.monotonicNanos()-started,status,outcome,appliedBackoff,sent)
          }
    }
    private fun backoff(status: Int, headers: Map<String,List<String>>): Long? {
        fun seconds(name:String)=headers[name]?.firstOrNull()?.toLongOrNull()?.coerceAtLeast(0)?.coerceAtMost(7*86400)?.times(1000)
        val retry=headers["retry-after"]?.firstOrNull()?.let { value ->
            value.toLongOrNull()?.coerceAtLeast(0)?.coerceAtMost(7*86400)?.times(1000)
                ?: runCatching { (ZonedDateTime.parse(value,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()-clock.wallMillis()).coerceIn(0,7*86400_000L) }.getOrNull()
        }
        val exhausted=headers["x-ratelimit-remaining"]?.firstOrNull()=="0"
        val reset=if(exhausted) seconds("x-ratelimit-reset-in") ?: seconds("x-ratelimit-reset")?.let { (it-clock.wallMillis()).coerceAtLeast(0) } ?: 60_000L else null
        val limit=if(status==429 || status==503) retry ?: 60_000L else retry
        return listOfNotNull(limit,reset).maxOrNull()
    }
    private class BoundedBody(private val maxBytes:Int) : HttpResponse.BodySubscriber<ByteArray> {
        private val result=java.util.concurrent.CompletableFuture<ByteArray>()
        private val output=java.io.ByteArrayOutputStream()
        private lateinit var subscription: java.util.concurrent.Flow.Subscription
        override fun getBody(): java.util.concurrent.CompletionStage<ByteArray> = result
        override fun onSubscribe(value:java.util.concurrent.Flow.Subscription) { subscription=value; value.request(1) }
        override fun onNext(chunks:List<java.nio.ByteBuffer>) {
            if(chunks.sumOf { it.remaining().toLong() }+output.size()>maxBytes) {
                subscription.cancel(); result.completeExceptionally(UpstreamUnavailable(reason=UpstreamFailure.Body)); return
            }
            chunks.forEach { chunk -> val bytes=ByteArray(chunk.remaining()); chunk.get(bytes); output.write(bytes) }
            subscription.request(1)
        }
        override fun onError(error:Throwable) { result.completeExceptionally(error) }
        override fun onComplete() { result.complete(output.toByteArray()) }
    }
    override fun close() { closed=true }
}
