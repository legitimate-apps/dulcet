package com.legitimateapps.dulcet.core

import android.os.Looper
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import okhttp3.CookieJar
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Protocol
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import io.ktor.http.Url
import io.ktor.http.HttpStatusCode
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.URLProtocol
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.withContext

/** From Ktor to OkHttp, inside this process only: the first interceptor takes it off. */
private const val ASKED_ON_HEADER = "X-Dulcet-Asked-On"
private class AskedOn(val network: Long)

private const val MAX_IDLE_CONNECTIONS = 5
private const val IDLE_CONNECTION_SECONDS = 30L

internal actual fun createAccountHttpClient(
    transport: AccountClientTransport,
    strictMediaFraming: Boolean,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient = run {
    // A request is never sent again by itself, so none may go out on a connection the server has already
    // closed: the next song would fail after a long one. Dulcet Server closes an idle one after 45 seconds.
    val pool = ConnectionPool(MAX_IDLE_CONNECTIONS, IDLE_CONNECTION_SECONDS, TimeUnit.SECONDS)
    val observedTopology = AtomicLong(ConnectionNetworkEvents.generation())
    HttpClient(OkHttp) {
        engine {
            // Use one hostname-validating transport for account and media requests.
            // Ambient authentication, cookies, retries and redirects remain disabled.
            config {
                retryOnConnectionFailure(false)
                connectionPool(pool)
                // First, so it wraps the body every other layer hands back, gzip included.
                addInterceptor { chain -> chain.proceed(chain.request()).withBodyClosedOffMain() }
                addInterceptor { chain ->
                    // Retire idle sockets only. Active held responses keep their captured route and
                    // finish normally; the next demand after a topology change dials afresh.
                    val version = ConnectionNetworkEvents.generation()
                    while (true) {
                        val previous = observedTopology.get()
                        if (version <= previous) break
                        if (observedTopology.compareAndSet(previous, version)) {
                            pool.evictAll()
                            break
                        }
                    }
                    chain.proceed(chain.request())
                }
                addInterceptor { chain ->
                    val askedOn = chain.request().header(ASKED_ON_HEADER)?.toLong() ?: return@addInterceptor chain.proceed(chain.request())
                    chain.proceed(chain.request().newBuilder().removeHeader(ASKED_ON_HEADER).tag(AskedOn::class.java, AskedOn(askedOn)).build())
                }
                eventListenerFactory { Http10PersistenceListener() }
                followRedirects(false)
                followSslRedirects(false)
                authenticator(Authenticator.NONE)
                proxyAuthenticator(Authenticator.NONE)
                cookieJar(CookieJar.NO_COOKIES)
                // OkHttp otherwise retries 503 + Retry-After: 0 even with connection retries
                // disabled, and consumes a direct 407 as an impossible proxy challenge. Shared
                // status/retry policy owns both. The typed per-call tag keeps the original status
                // out of headers and restores it before Ktor can observe the response.
                addInterceptor { chain ->
                    val status = ExplicitStatusPolicy()
                    val request = chain.request().newBuilder().tag(ExplicitStatusPolicy::class.java, status).build()
                    val response = chain.proceed(request)
                    status.original?.let { response.newBuilder().code(it).build() } ?: response
                }
                addNetworkInterceptor { chain ->
                    // The connection stands. A request may have waited in line for it, and what an address said about itself is true on
                    // one network only.
                    if (!ConnectionNetworkEvents.stillOn(chain.request().tag(AskedOn::class.java)?.network)) throw IOException("The network changed")
                    val response = chain.proceed(chain.request())
                    if (response.code == 503 || response.code == 407) {
                        val status = requireNotNull(chain.request().tag(ExplicitStatusPolicy::class.java))
                        status.original = response.code
                        response.newBuilder().code(599).build()
                    } else response
                }
            }
            proxy = Proxy.NO_PROXY
            if (transport is AccountClientTransport.ForwardProxy) {
                proxy = ProxyBuilder.http(
                    Url("http://${transport.proxy.host}:${transport.proxy.port}/"),
                )
            }
        }
        installProxyChallengeMarker(transport)
        configure()
    }.also { client ->
        client.plugin(HttpSend).intercept { request ->
            request.attributes.getOrNull(ASKED_ON_ATTRIBUTE)?.let { request.headers[ASKED_ON_HEADER] = it.toString() }
            execute(request)
        }
        if (transport is AccountClientTransport.ForwardProxy) {
            // An HTTPS request through the proxy starts with CONNECT. Both engines can fail that
            // tunnel with an IOException before exposing its status, so the response observer
            // never sees the 407. A failed connection alone does not prove a challenge.
            // After such a failure, ask the proxy the same CONNECT once, with no credentials, and read its
            // status line: only a proxy that answers 407 is marked, and a dead one stays unreachable.
            client.plugin(HttpSend).intercept { request ->
                try {
                    execute(request)
                } catch (failure: Throwable) {
                    if (failure !is CancellationException && request.url.protocol == URLProtocol.HTTPS &&
                        proxyDemandsAuthenticationForTunnel(transport.proxy, request.url.host, request.url.port)
                    ) {
                        transport.challengeTracker.markUnsupported()
                    }
                    throw failure
                }
            }
        }
    }
}

private fun HttpClientConfig<*>.installProxyChallengeMarker(transport: AccountClientTransport) {
    // Mark a proxy challenge the way the Darwin delegate does. Without this the tracker is never
    // set on Android, `consumeUnsupported()` stays false, and a 407 falls through as a transport
    // failure -- OBSERVED via CONF-10c, which saw Transport.Unreachable where Darwin reports
    // Auth.UnsupportedAuthenticationChallenge. That mistranslation is user-visible and wrong: it
    // tells someone their server is unreachable when a proxy actually demanded credentials they
    // were never asked for.
    //
    // A visible HTTP proxy challenge is observed without answering it. Tunnel failures are
    // checked separately because an engine can fail before exposing a response:
    // marking it is what makes the request fail CLOSED with a typed error.
    install(createClientPlugin("DulcetProxyChallengeMarker") {
        onResponse { response ->
            if (response.status == HttpStatusCode.ProxyAuthenticationRequired) {
                transport.challengeTracker.markUnsupported()
            }
        }
    })
}

/**
 * Whether [proxy] answers a credential-free `CONNECT host:port` with 407. Any failure to ask — a proxy
 * that is down, slow or speaks something else — is false: only an observed 407 is a challenge.
 */
internal suspend fun proxyDemandsAuthenticationForTunnel(proxy: AccountForwardProxy, host: String, port: Int): Boolean =
    withContext(Dispatchers.IO) {
        try {
            Socket(Proxy.NO_PROXY).use { socket ->
                socket.connect(InetSocketAddress(proxy.host, proxy.port), PROXY_PROBE_TIMEOUT_MILLIS)
                socket.soTimeout = PROXY_PROBE_TIMEOUT_MILLIS
                val authority = "$host:$port"
                socket.getOutputStream().apply {
                    write("CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val statusLine = StringBuilder()
                val input = socket.getInputStream()
                while (statusLine.length < MAX_STATUS_LINE) {
                    val byte = input.read()
                    if (byte < 0 || byte == '\n'.code) break
                    statusLine.append(byte.toChar())
                }
                statusLine.split(' ').getOrNull(1)?.trim() == "407"
            }
        } catch (_: IOException) {
            false
        }
    }

private const val PROXY_PROBE_TIMEOUT_MILLIS = 5_000
private const val MAX_STATUS_LINE = 256

/**
 * Explicit forward-proxy connector used by the hosted Android wire conformance control.
 *
 * Production account setup does not discover or attach proxy credentials. This seam selects one
 * deterministic loopback proxy without installing Ktor Auth or a Proxy-Authorization header, so
 * the control exercises the same CIO account client while a JVM ambient Authenticator is present.
 */
public class AndroidForwardProxyAccountConnector(
    proxyHost: String,
    proxyPort: Int,
    saltSource: SaltSource? = null,
) {
    private val connector: AccountConnector

    init {
        require(proxyHost.isNotBlank() && proxyHost.none(Char::isWhitespace)) {
            "proxyHost must be a nonblank host without whitespace"
        }
        require(proxyPort in 1..65535) { "proxyPort must be in 1..65535" }
        connector = AccountConnector(
            forwardProxy = AccountForwardProxy(proxyHost, proxyPort),
            saltSource = saltSource,
        )
    }

    public suspend fun connect(request: AccountConnectionRequest): AccountConnectionResult =
        connector.connect(request)
}

private class ExplicitStatusPolicy(var original: Int? = null)

/**
 * Whether this is Android's main thread. A plain JVM host has an android.jar whose every method throws, and no main
 * thread: the question must never stop a close from releasing the body and its connection.
 */
private fun onAndroidMainThread(): Boolean = try {
    Looper.getMainLooper()?.isCurrentThread == true
} catch (_: RuntimeException) {
    false
}

/**
 * Ktor 3.5.2 can finish a cancelled request on the thread that cancelled it, and closing a response
 * body there reads the socket to salvage the connection: on Android's main thread, a fatal
 * NetworkOnMainThreadException. A close on main moves to the IO pool, where failures stay quiet as
 * every other caller of close expects; off main it stays synchronous. KTOR-9773 fixes the close
 * upstream (ASSUMED to ship in Ktor 3.6), and this can go when the pin reaches it.
 */
internal fun Response.withBodyClosedOffMain(): Response {
    val original = body
    val source = object : ForwardingSource(original.source()) {
        override fun close() {
            if (!onAndroidMainThread()) return super.close()
            Dispatchers.IO.asExecutor().execute {
                try {
                    super.close()
                } catch (_: Exception) {
                    // Nobody is left to tell: the request was already abandoned on main.
                }
            }
        }
    }.buffer()
    return newBuilder().body(
        object : ResponseBody() {
            override fun contentType(): MediaType? = original.contentType()
            override fun contentLength(): Long = original.contentLength()
            override fun source(): BufferedSource = source
        },
    ).build()
}

/** HTTP/1.0 is non-persistent unless the peer explicitly opts into keep-alive. */
private class Http10PersistenceListener : EventListener() {
    private var connection: Connection? = null
    private var retireAfterBody = false

    override fun connectionAcquired(call: Call, connection: Connection) {
        this.connection = connection
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        val tokens = response.headers.values("Connection").flatMap { it.split(',') }.map { it.trim().lowercase() }
        retireAfterBody = response.protocol == Protocol.HTTP_1_0 && ("keep-alive" !in tokens || "close" in tokens)
    }

    override fun responseBodyEnd(call: Call, byteCount: Long) {
        // This event precedes releasing the connection to the pool. Closing after the complete
        // body preserves framing while preventing a later request from hitting a retired socket.
        if (retireAfterBody) try { connection?.socket()?.close() } catch (_: java.io.IOException) { }
    }
}
