package com.legitimateapps.dulcet.core

import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.createClientPlugin
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.darwin.ChallengeHandler
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.KtorNSURLSessionDelegate
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge
import platform.Foundation.NSURLSessionConfiguration

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
internal actual fun createAccountHttpClient(
    transport: AccountClientTransport,
    strictMediaFraming: Boolean,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient = run {
    // Ktor owns the session lifetime. A media-only protocol preserves HTTP/1.1 framing;
    // ordinary account traffic retains the platform transport and challenge handling.
    val configuration = NSURLSessionConfiguration.defaultSessionConfiguration().apply {
        transport.diagnostics?.write(
            "account.phase event darwin-session-defaults requestSeconds=$timeoutIntervalForRequest " +
                "resourceSeconds=$timeoutIntervalForResource",
        )
        setHTTPCookieStorage(null)
        setURLCredentialStorage(null)
        // The default cache keeps every address on disk, and /rest's carry the sign-in. No address is asked twice, so it never answers either.
        setURLCache(null)
        if (strictMediaFraming) protocolClasses = listOf(StrictMediaProtocol)
        if (transport is AccountClientTransport.ForwardProxy) {
            val proxy = transport.proxy
            setConnectionProxyDictionary(
                mapOf(
                    "HTTPEnable" to 1,
                    "HTTPProxy" to proxy.host,
                    "HTTPPort" to proxy.port,
                    "HTTPSEnable" to 1,
                    "HTTPSProxy" to proxy.host,
                    "HTTPSPort" to proxy.port,
                ),
            )
        }
    }
    val challengeHandler: ChallengeHandler = { _, _, challenge, completionHandler ->
        transport.diagnostics?.write("account.phase event darwin-challenge-enter")
        if (challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust) {
            completionHandler(
                NSURLSessionAuthChallengePerformDefaultHandling,
                challenge.proposedCredential,
            )
        } else {
            transport.challengeTracker.markUnsupported()
            completionHandler(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
        }
        transport.diagnostics?.write("account.phase event darwin-challenge-completed")
    }
    val ktorDelegate = KtorNSURLSessionDelegate(challengeHandler)
    val session = NSURLSession.sessionWithConfiguration(
        configuration,
        ktorDelegate,
        delegateQueue = null,
    )
    HttpClient(Darwin) {
        engine {
            if (strictMediaFraming) {
                configureRequest {
                    platform.Foundation.NSURLProtocol.setProperty(transport.challengeTracker, STRICT_MEDIA_CHALLENGE_KEY, this)
                    if (transport is AccountClientTransport.ForwardProxy) {
                        platform.Foundation.NSURLProtocol.setProperty(true, STRICT_MEDIA_PROXY_KEY, this)
                    }
                }
            }
            usePreconfiguredSession(session, ktorDelegate)
        }
        if (!strictMediaFraming) installNetworkPathRefresh(session)
        configure()
    }
}

/** Strict media owns a fresh stream pair per request. Ordinary metadata retains a session. */
@OptIn(ExperimentalForeignApi::class)
private fun HttpClientConfig<*>.installNetworkPathRefresh(session: NSURLSession) {
    val mutex = Mutex()
    var observedTopology = ConnectionNetworkEvents.connections()
    install(createClientPlugin("DulcetNetworkPathRefresh") {
        onRequest { _, _ ->
            val version = ConnectionNetworkEvents.connections()
            mutex.withLock {
                if (version > observedTopology) {
                    // Foundation flushes transient caches and makes future requests use a new
                    // connection. It does not invalidate/cancel the active captured responses.
                    suspendCancellableCoroutine<Unit> { continuation ->
                        session.flushWithCompletionHandler {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    }
                    observedTopology = version
                }
            }
        }
    })
}

/**
 * Explicit forward-proxy connector used by the hosted Darwin wire conformance control.
 *
 * Production account setup continues to use the system URL-session proxy configuration. This seam
 * selects one deterministic loopback proxy without adding proxy credentials or changing challenge
 * handling, so the test exercises the same fail-closed delegate as production.
 */
public class DarwinForwardProxyAccountConnector(
    proxyHost: String,
    proxyPort: Int,
    saltSource: SaltSource? = null,
    logSink: LogSink? = null,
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
            logSink = logSink,
        )
    }

    public suspend fun connect(request: AccountConnectionRequest): AccountConnectionResult =
        connector.connect(request)
}
