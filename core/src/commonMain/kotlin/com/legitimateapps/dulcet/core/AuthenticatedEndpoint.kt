package com.legitimateapps.dulcet.core

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.preparePost
import io.ktor.client.request.prepareGet
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import io.ktor.util.AttributeKey
import kotlin.concurrent.Volatile
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class AuthenticatedEndpointCredentials(
    val normalizedBaseUrl: String,
    val username: String,
    val password: String,
    val allowLocalHttp: Boolean,
) {
    override fun toString(): String = "AuthenticatedEndpointCredentials(<redacted>)"
}

internal data class AuthenticatedEndpointResponse(
    val statusCode: Int,
    val body: ByteArray,
    val redactedUrl: String,
    val headers: AuthenticatedEndpointResponseHeaders,
    val requestTrace: RequestTrace,
)

internal data class AuthenticatedEndpointResponseHeaders(
    val contentType: String?,
    val contentLength: PlaybackContentLength?,
    val retryAfter: String?,
    val acceptRanges: String?,
    val contentRange: String?,
    /** `X-Total-Count`, which `getAlbumList2` carries as a header and never in the body (spec §16.9). */
    val totalCount: String? = null,
    /** `Cache-Control`, read only by cover art to learn how long the server says an image stays current. */
    val cacheControl: String? = null,
    /** Strong `ETag` for `If-Range` continuation on original streams. */
    val etag: String? = null,
)

private data class AuthenticatedEndpointHttpSnapshot(
    val statusCode: Int,
    val body: ByteArray,
    val headers: AuthenticatedEndpointResponseHeaders,
    val location: String?,
)

internal data class AuthenticatedEndpointRequestOptions(
    /** An already-rendered HTTP byte range, for example `bytes=0-65535`. */
    val range: String? = null,
    /**
     * The most body bytes this request may read, or null for the whole body. Beyond it the request
     * fails with [bodyBeyondLimit] instead of reading on. For whole GET or form POST responses. How early it stops
     * depends on the engine (§18.4 residual 1). On the JVM engine a declared Content-Length beyond
     * the limit is refused before a byte of the body is read, and a body without one at the first
     * read past the limit. The Darwin engine hands over the headers only with the first body
     * bytes: a declared length is refused once some of the body has arrived, and a server that
     * declares a length and then sends nothing ends as [DomainError.Transport.Timeout], never as a
     * refusal.
     */
    val maxBodyBytes: Int? = null,
    /** Directory/discovery profiles never follow even a same-origin redirect. */
    val rejectRedirects: Boolean = false,
    /** Called when the answer has begun to arrive. */
    val answering: () -> Unit = {},
) {
    init {
        require(range == null || BYTE_RANGE_PATTERN.matches(range))
        require(maxBodyBytes == null || maxBodyBytes > 0)
        require(maxBodyBytes == null || range == null)
    }

    private companion object {
        val BYTE_RANGE_PATTERN = Regex("bytes=[0-9]+-(?:[0-9]+)?")
    }
}

/** Signed request material for a platform loader. Rendering is deliberately redacted. */
internal data class AuthenticatedEndpointPreparedRequest(
    val url: String,
    val hostHeader: String?,
    val rangeHeader: String?,
    /** Lease captured at preparation, used for every native redirect. Never an ownership URL. */
    val routeBaseUrl: String = "",
    val routeGeneration: Long? = null,
    val routeAttemptGeneration: Long? = null,
    /** The `Authorization` header of a device's own key. It goes to this address, never on to another host. */
    val authorization: String? = null,
    /** The network on which the saved address said who it is; null where nobody had to ask. */
    val askedOn: Long? = null,
) {
    override fun toString(): String = "AuthenticatedEndpointPreparedRequest(<redacted>)"
}

/**
 * The single authenticated request implementation used by OpenSubsonic endpoints.
 * Authentication, redirect handling, local-HTTP policy, and query redaction therefore cannot drift
 * between browse, artwork, and later endpoint-specific clients.
 */
internal class AuthenticatedEndpointClient(
    private val credentials: AuthenticatedEndpointCredentials,
    private val operationName: String,
    saltSource: SaltSource? = null,
    private val logSink: LogSink? = null,
    private val hostResolver: HostResolver = systemHostResolver(),
    private val clientTransport: AccountClientTransport = AccountClientTransport.Default(),
    /** Explicit user-chosen enrollment bootstrap must not consult a previous route selection. */
    private val useEnrolledRoute: Boolean = true,
) {
    private val saltSource = saltSource ?: AccountConnectionContract.secureSaltSource()
    private val deviceKey = DeviceKey.of(credentials.password)
    private val localHttpPolicy = LocalHttpConnectionPolicy(hostResolver)
    /**
     * The client of the ordinary requests, a new one whenever [ConnectionNetworkEvents.connections] moves. An old one
     * can't be told to leave its connections: over HTTP/2 every request shares a single one, and neither
     * `URLSession.flush` nor `reset` gives it up (OBSERVED 2026-12-25), nor does OkHttp while a request is still on it.
     */
    private class Ordinary(val client: HttpClient, val connections: Long) { var requests = 0; var isRetired = false }
    private val ordinaryLock = Mutex()
    private var ordinary = Ordinary(endpointClient(strictMediaFraming = false), ConnectionNetworkEvents.connections())
    @Volatile private var isClosed = false

    /** Runs [request] on the present client; a retired one closes after its last request. */
    private suspend fun <T> onOrdinary(request: suspend (HttpClient) -> T): T {
        val held = ordinaryLock.withLock {
            val now = ConnectionNetworkEvents.connections()
            if (ordinary.connections < now && !isClosed) {
                val old = ordinary
                ordinary = Ordinary(endpointClient(strictMediaFraming = false), now)
                old.isRetired = true
                if (old.requests == 0) old.client.close()
                // Closed meanwhile, outside this lock.
                if (isClosed) ordinary.client.close()
            }
            ordinary.also { it.requests += 1 }
        }
        try {
            return request(held.client)
        } finally {
            withContext(NonCancellable) {
                ordinaryLock.withLock {
                    held.requests -= 1
                    if (held.isRetired && held.requests == 0) held.client.close()
                }
            }
        }
    }

    private val mediaClient = lazy { endpointClient(strictMediaFraming = true) }

    private fun endpointClient(strictMediaFraming: Boolean): HttpClient =
        createAccountHttpClient(clientTransport, strictMediaFraming) {
            expectSuccess = false
            followRedirects = false
            install(RequestTracePlugin) {
                observe = { request, content ->
                    val scope = request.attributes[ROUTE_SCOPE_ATTRIBUTE]
                    requireCurrent(scope)
                    scope.traceRecorder.observe(request, content)
                }
            }
            install(HttpTimeout) {
                connectTimeoutMillis = REQUEST_TIMEOUT_MILLIS
                requestTimeoutMillis = REQUEST_TIMEOUT_MILLIS
                socketTimeoutMillis = REQUEST_TIMEOUT_MILLIS
            }
        }

    suspend fun request(
        endpoint: String,
        parameters: Map<String, String>,
        options: AuthenticatedEndpointRequestOptions = AuthenticatedEndpointRequestOptions(),
    ): AuthenticatedEndpointResponse = execute(
        endpoint = endpoint,
        parameters = parameters,
        options = options,
        jsonBody = null,
    )

    /**
     * A request whose parameters repeat a name, in order (`songId`, `songIdToAdd`,
     * `songIndexToRemove` — spec §18.6). [formPost] sends every parameter, credentials included, as
     * an `application/x-www-form-urlencoded` body — the OpenSubsonic `formPost` extension — so a
     * long list never meets a proxy's URL-length limit and nothing rides in the URL at all.
     */
    suspend fun requestRepeated(
        endpoint: String,
        parameters: List<Pair<String, String>>,
        formPost: Boolean,
        options: AuthenticatedEndpointRequestOptions = AuthenticatedEndpointRequestOptions(),
    ): AuthenticatedEndpointResponse = execute(
        endpoint = endpoint,
        parameters = emptyMap(),
        options = options,
        jsonBody = null,
        repeated = parameters,
        formPost = formPost,
    )

    suspend fun postJson(
        endpoint: String,
        parameters: Map<String, String>,
        jsonBody: String,
        options: AuthenticatedEndpointRequestOptions = AuthenticatedEndpointRequestOptions(),
    ): AuthenticatedEndpointResponse {
        require(jsonBody.isNotBlank())
        require(options.maxBodyBytes == null)
        return execute(endpoint, parameters, options, jsonBody)
    }

    suspend fun prepareGetRequest(
        endpoint: String,
        parameters: Map<String, String>,
        options: AuthenticatedEndpointRequestOptions = AuthenticatedEndpointRequestOptions(),
    ): AuthenticatedEndpointPreparedRequest {
        val common = authenticatedParameters(parameters)
        val scope = requestRouteScope()
        val routeBase = scope.baseUrl
        val logicalUrl = "${routeBase}/rest/$endpoint.view"
        val target = localHttpPolicy.targetFor(logicalUrl, credentials.allowLocalHttp)
        val url = URLBuilder(target.url).apply {
            common.forEach { (name, value) -> this.parameters.append(name, value) }
        }.buildString()
        requireCurrent(scope)
        return AuthenticatedEndpointPreparedRequest(url, target.hostHeader, options.range, routeBase, scope.lease?.generation, scope.lease?.attemptGeneration, deviceKey?.authorization, scope.askedOn)
    }

    private suspend fun execute(
        endpoint: String,
        parameters: Map<String, String>,
        options: AuthenticatedEndpointRequestOptions,
        jsonBody: String?,
        repeated: List<Pair<String, String>> = emptyList(),
        formPost: Boolean = false,
    ): AuthenticatedEndpointResponse {
        require(!formPost || jsonBody == null)
        // Native engines may specialize media framing; JVM and Android use the strict,
        // hostname-validating engine for every request. Redirects keep using this same client.
        if (jsonBody == null && !formPost && endpoint in MEDIA_ENDPOINTS) {
            return execute(mediaClient.value, endpoint, parameters, options, null, repeated, false)
        }
        return onOrdinary { execute(it, endpoint, parameters, options, jsonBody, repeated, formPost) }
    }

    private suspend fun execute(
        client: HttpClient,
        endpoint: String,
        parameters: Map<String, String>,
        options: AuthenticatedEndpointRequestOptions,
        jsonBody: String?,
        repeated: List<Pair<String, String>>,
        formPost: Boolean,
    ): AuthenticatedEndpointResponse {
        val common = authenticatedParameters(parameters)
        val scope = requestRouteScope()
        val routeBase = scope.baseUrl
        var currentUrl = "${routeBase}/rest/$endpoint.view"
        var redirects = 0
        while (true) {
            requireCurrent(scope)
            val target = localHttpPolicy.targetFor(currentUrl, credentials.allowLocalHttp)
            requireCurrent(scope)
            // Streaming statements expose validated headers before saving the body. Eager get/post
            // can throw while saving a cut body before the caller ever sees its refusal status.
            var validatedRefusal: AuthenticatedEndpointHttpSnapshot? = null
            val snapshot = try {
                val statement = if (formPost) client.preparePost(target.url) {
                    attributes.put(ROUTE_SCOPE_ATTRIBUTE, scope)
                    scope.askedOn?.let { attributes.put(ASKED_ON_ATTRIBUTE, it) }
                    target.hostHeader?.let { header(HttpHeaders.Host, it) }
                    deviceKey?.let { header(HttpHeaders.Authorization, it.authorization) }
                    setBody(FormDataContent(Parameters.build {
                        common.forEach { (name, value) -> append(name, value) }
                        repeated.forEach { (name, value) -> append(name, value) }
                    }))
                } else if (jsonBody == null) client.prepareGet(target.url) {
                    attributes.put(ROUTE_SCOPE_ATTRIBUTE, scope)
                    scope.askedOn?.let { attributes.put(ASKED_ON_ATTRIBUTE, it) }
                    applyRequestParts(target.hostHeader, common, options, repeated)
                } else client.preparePost(target.url) {
                    attributes.put(ROUTE_SCOPE_ATTRIBUTE, scope)
                    scope.askedOn?.let { attributes.put(ASKED_ON_ATTRIBUTE, it) }
                    applyRequestParts(target.hostHeader, common, options)
                    contentType(ContentType.Application.Json)
                    setBody(jsonBody)
                }
                val answer = ConnectionNetworkEvents.pace.Answer()
                statement.execute read@{ response ->
                    // A probe must see its own verdict before a gateway's bytes can count as recovery.
                    val reportBytes = endpoint != "ping" || !response.status.value.isGatewayStatus
                    if (reportBytes) ConnectionNetworkEvents.heard()
                    options.answering()
                    // A directory refusal cannot supply routes, even if its body looks valid or exceeds the limit.
                    if (endpoint == "getDulcetConnections" && (response.status.value == 429 || response.status.value in 500..599)) {
                        return@read response.toSnapshot(ByteArray(0)).also { validatedRefusal = it }
                    }
                    val read = endpoint.isLibraryRead
                    if (response.status.value in setOf(401, 403, 429) ||
                        (read && readBusyStatus(response.status.value, response.headers[HttpHeaders.RetryAfter]) != null)
                    ) validatedRefusal = response.toSnapshot(ByteArray(0))
                    response.toSnapshot(response.bodyInPieces(options.maxBodyBytes, answer, read, reportBytes))
                }
            } catch (failure: Throwable) {
                if (clientTransport.challengeTracker.consumeUnsupported()) {
                    throw AuthenticatedEndpointFailure(
                        DomainError.Auth.UnsupportedAuthenticationChallenge,
                    )
                }
                if (failure is kotlinx.coroutines.CancellationException || failure is AuthenticatedEndpointFailure)
                    throw failure
                // This also covers statement cleanup throwing after a failed body read. A known
                // refusal is semantic feedback, never a reason to cool or replay another address.
                validatedRefusal ?: run {
                    scope.lease?.let { ConnectionRouteRegistry.transportFailed(credentials.normalizedBaseUrl,
                        credentials.username, it) }
                    throw failure
                }
            }
            requireCurrent(scope)
            val trace = scope.traceRecorder.latestTrace()
            if (snapshot.statusCode !in REDIRECT_STATUS_CODES) {
                return AuthenticatedEndpointResponse(
                    statusCode = snapshot.statusCode,
                    body = snapshot.body,
                    redactedUrl = trace.redactedUrl,
                    headers = snapshot.headers,
                    requestTrace = trace,
                )
            }
            if (options.rejectRedirects) throw AuthenticatedEndpointFailure(
                DomainError.Security.ResourceOutsideRoute,
            )
            val location = snapshot.location
                ?: return AuthenticatedEndpointResponse(
                    statusCode = snapshot.statusCode,
                    body = snapshot.body,
                    redactedUrl = trace.redactedUrl,
                    headers = snapshot.headers,
                    requestTrace = trace,
                )
            val nextUrl = resolveRedirectUrl(currentUrl, location)
                ?: throw AuthenticatedEndpointFailure(
                    DomainError.Security.RedirectRejected(RedirectRejectionReason.InvalidLocation),
                )
            if (scope.enrolled &&
                (ConnectionResourcePolicy.resolve(routeBase, location) == null ||
                    ConnectionResourcePolicy.resolve(routeBase, nextUrl) == null)) {
                throw AuthenticatedEndpointFailure(DomainError.Security.ResourceOutsideRoute)
            }
            if (localHttpPolicy.leavesLocalNetwork(currentUrl, nextUrl)) {
                throw AuthenticatedEndpointFailure(
                    DomainError.Auth.CrossOriginRedirectRejected(nextUrl.redirectTargetHost()),
                )
            }
            when (
                val decision = AccountConnectionContract.redirectDecision(
                    currentUrl,
                    nextUrl,
                    redirects,
                )
            ) {
                RedirectPolicyDecision.PreserveCredentials -> Unit
                is RedirectPolicyDecision.Reject -> throw AuthenticatedEndpointFailure(
                    if (decision.reason == RedirectRejectionReason.CrossOrigin) {
                        DomainError.Auth.CrossOriginRedirectRejected(nextUrl.redirectTargetHost())
                    } else {
                        DomainError.Security.RedirectRejected(decision.reason)
                    },
                )
            }
            if (scope.lease == null) scope.askedOn = askSavedAddress()
            currentUrl = nextUrl.withoutQuery()
            redirects += 1
        }
    }

    private inner class RequestRouteScope(val baseUrl: String, val lease: RouteLease?, val enrolled: Boolean, var askedOn: Long? = null) {
        // One request and its redirects. A client-wide recorder retains every send (even a
        // refused connection) and can return another concurrent request's trace.
        val traceRecorder = RequestTraceRecorder(logSink, operationName)
    }

    /**
     * The one saved address. Without encryption it says who it is before a sign-in goes there, and before each redirect is followed
     * ([KnownServers]). Returns the network on which it said so, or null where nobody had to ask.
     */
    internal suspend fun askSavedAddress(): Long? {
        val address = credentials.normalizedBaseUrl
        val word = KnownServers.shared.check(address, credentials.username, deviceKey?.instanceId) {
            AccountConnector(hostResolver = hostResolver, clientTransport = clientTransport).whoAnswers(address, credentials.allowLocalHttp)
        }
        word.error?.let { throw SavedAddressFailure(it) }
        return word.askedOn?.name
    }

    private suspend fun savedAddress() = RequestRouteScope(credentials.normalizedBaseUrl, null, false, askSavedAddress())

    private suspend fun requestRouteScope(): RequestRouteScope {
        if (!useEnrolledRoute) return savedAddress()
        val (enrolled, lease) = ConnectionRouteRegistry.acquireSelection(credentials.normalizedBaseUrl, credentials.username)
        if (lease == null && enrolled) throw AuthenticatedEndpointFailure(DomainError.Transport.Unreachable)
        if (!enrolled) return savedAddress()
        return RequestRouteScope(lease?.baseUrl ?: credentials.normalizedBaseUrl, lease, enrolled)
    }

    private fun requireCurrent(scope: RequestRouteScope) {
        if (!useEnrolledRoute) return
        val authorized = ConnectionRequestAuthorization.isCurrent(credentials.normalizedBaseUrl,
            credentials.username, scope.baseUrl, scope.lease?.generation)
        if (!authorized) {
            throw AuthenticatedEndpointFailure(DomainError.Transport.Cancelled)
        }
    }

    private fun io.ktor.client.statement.HttpResponse.toSnapshot(
        body: ByteArray,
    ) = AuthenticatedEndpointHttpSnapshot(
        statusCode = status.value,
        body = body,
        headers = AuthenticatedEndpointResponseHeaders(
            contentType = headers[HttpHeaders.ContentType],
            contentLength = headers[HttpHeaders.ContentLength]?.toLongOrNull()?.takeIf { it >= 0 }
                ?.let(PlaybackContentLength::Exact),
            retryAfter = headers[HttpHeaders.RetryAfter],
            acceptRanges = headers[HttpHeaders.AcceptRanges],
            contentRange = headers[HttpHeaders.ContentRange],
            totalCount = headers["X-Total-Count"],
            cacheControl = headers[HttpHeaders.CacheControl],
            etag = headers[HttpHeaders.ETag],
        ),
        location = headers[HttpHeaders.Location],
    )

    /**
     * The body piece by piece, because each says that the server is there ([ConnectionNetworkEvents.heard]), and read no
     * further than [limit] bytes where there is one (see [AuthenticatedEndpointRequestOptions.maxBodyBytes]).
     * Leaving the enclosing `execute` block by throwing cancels the response, so the connection is
     * closed rather than drained. On the JVM engine the rest of an oversized body is then never
     * downloaded, beyond what the sockets had already buffered. The Darwin engine keeps receiving
     * into its own buffer until the cancellation reaches the task, so several megabytes more cross
     * the network before the refusal (§18.4 residual 1 has the measurements).
     */
    private suspend fun io.ktor.client.statement.HttpResponse.bodyInPieces(
        limit: Int?, pace: LinePace.Answer, read: Boolean, reportBytes: Boolean,
    ): ByteArray {
        val refusal = bodyBeyondLimit(status.value, headers[HttpHeaders.RetryAfter], read)
        val declared = headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (limit != null && declared != null && declared > limit) throw AuthenticatedEndpointFailure(refusal)
        val channel = bodyAsChannel()
        // One that the system unpacked has no length left, and more bytes than the line carried.
        val answer = pace.takeIf { declared != null }
        val chunks = mutableListOf<ByteArray>()
        var total = 0L
        val scratch = ByteArray(16 * 1024)
        while (true) {
            val count = channel.readAvailable(scratch, 0, scratch.size)
            if (count < 0) break
            if (count == 0) continue
            if (reportBytes) ConnectionNetworkEvents.heard()
            answer?.piece(count)
            total += count
            if (limit != null && total > limit) throw AuthenticatedEndpointFailure(refusal)
            chunks += scratch.copyOf(count)
        }
        // readAvailable ends the same way for a body that is complete and one that broke off.
        channel.closedCause?.let { throw it }
        // An encoded body's declared length isn't the one read here.
        if (declared != null && declared > 0 && headers[HttpHeaders.ContentEncoding] == null)
            check(total == declared) { "The body ended after $total of $declared bytes" }
        answer?.ended()
        return concatenate(chunks, total.toInt())
    }

    private fun concatenate(chunks: List<ByteArray>, total: Int): ByteArray = ByteArray(total).also { result ->
        var offset = 0
        chunks.forEach { chunk ->
            chunk.copyInto(result, destinationOffset = offset)
            offset += chunk.size
        }
    }

    private fun authenticatedParameters(parameters: Map<String, String>): Map<String, String> {
        val common = linkedMapOf(
            "v" to AccountConnectionContract.protocolVersion,
            "c" to CLIENT_NAME,
            "f" to "json",
        ).apply { putAll(parameters) }
        if (deviceKey != null) return common
        val salt = saltSource.nextSalt()
        require(SALT_PATTERN.matches(salt)) {
            "SaltSource must return exactly 16 bytes as lowercase hex"
        }
        return common.apply {
            put("u", credentials.username)
            put("t", AccountConnectionContract.saltedToken(credentials.password, salt))
            put("s", salt)
        }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.applyRequestParts(
        hostHeader: String?,
        parameters: Map<String, String>,
        options: AuthenticatedEndpointRequestOptions,
        repeated: List<Pair<String, String>> = emptyList(),
    ) {
        hostHeader?.let { header(HttpHeaders.Host, it) }
        deviceKey?.let { header(HttpHeaders.Authorization, it.authorization) }
        parameters.forEach { (key, value) -> parameter(key, value) }
        repeated.forEach { (key, value) -> parameter(key, value) }
        options.range?.let { header(HttpHeaders.Range, it) }
    }

    fun close() {
        isClosed = true
        ordinary.client.close()
        if (mediaClient.isInitialized()) mediaClient.value.close()
    }

    private companion object {
        val ROUTE_SCOPE_ATTRIBUTE = AttributeKey<RequestRouteScope>("dulcet.connection.route-scope")
        const val CLIENT_NAME = "Dulcet"
        val MEDIA_ENDPOINTS = setOf("stream", "download", "getTranscodeStream")
        const val REQUEST_TIMEOUT_MILLIS = 30_000L
        val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        val SALT_PATTERN = Regex("[0-9a-f]{32}")
    }
}

internal open class AuthenticatedEndpointFailure(val error: DomainError) : Exception()

/** The saved address named another server, or none, before anything of the person's went there. */
internal class SavedAddressFailure(error: DomainError) : AuthenticatedEndpointFailure(error)
