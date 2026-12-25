package com.legitimateapps.dulcet.core

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** No platform exception/cause or signed URI may cross into Media3's own diagnostics. */
internal class AndroidPlaybackIOException(val error: DomainError) : IOException("Playback resource rejected")

internal class AndroidPlaybackResponse(
    val status: Int,
    val headers: AuthenticatedEndpointResponseHeaders,
    val input: InputStream,
    val close: () -> Unit,
) {
    var authorizeRead: () -> Unit = {}
        private set
    /** Present only for an enrolled route; no caller receives a credential-bearing URL. */
    var routeTransportFailure: (() -> Unit)? = null

    constructor(status: Int, headers: AuthenticatedEndpointResponseHeaders, input: InputStream,
        authorizeRead: () -> Unit, close: () -> Unit) : this(status, headers, input, close) {
        this.authorizeRead = authorizeRead
    }
}

internal fun interface AndroidPlaybackResource {
    fun open(position: Long, length: Long): AndroidPlaybackResponse
}

/**
 * The factory belongs to an immutable attempt, including its signature witness. The resource is
 * the server's for a streamed plan and the promoted file's for a downloaded one; either way no byte
 * reaches the player before the prefix has matched the signature of one of [acceptedContainers].
 * There is more than one only where a server may ignore a legacy format hint and send the original
 * (spec §12.5). The container the first response proved is recorded in [arrivedContainer], and
 * every later range must be that same container.
 */
internal class AndroidPlaybackDataSourceFactory(
    private val acceptedContainers: List<AudioContainer>,
    private val resource: AndroidPlaybackResource,
    private val observed: (Long) -> Unit = {},
    private val boundedOriginalRecovery: Boolean = false,
) : DataSource.Factory {
    constructor(expectedContainer: AudioContainer, resource: AndroidPlaybackResource, observed: (Long) -> Unit = {}) :
        this(listOf(expectedContainer), resource, observed)

    constructor(plan: RemotePlaybackWirePlan, resource: AndroidPlaybackResource, observed: (Long) -> Unit = {}) :
        this(plan.acceptedContainers(), resource, observed)

    constructor(plan: RemotePlaybackWirePlan, resource: AndroidPlaybackResource, observed: (Long) -> Unit = {},
        boundedOriginalRecovery: Boolean) :
        this(plan.acceptedContainers(), resource, observed, boundedOriginalRecovery && !plan.isTranscoded())

    init {
        require(acceptedContainers.isNotEmpty())
    }

    @Volatile private var signatureValidated = false

    /** The container the stream's leading bytes proved; null until they have. */
    @Volatile internal var arrivedContainer: AudioContainer? = null
        private set

    override fun createDataSource(): DataSource = object : BaseDataSource(true) {
        private var response: AndroidPlaybackResponse? = null
        private var spec: DataSpec? = null
        private var prefix = byteArrayOf()
        private var prefixOffset = 0
        private var remaining = C.LENGTH_UNSET.toLong()
        private var exactRemaining: Long? = null
        private var started = false
        private var deliveredThisOpen = 0L

        override fun open(dataSpec: DataSpec): Long = closed {
            check(response == null)
            // Reject raw URLs even when accidentally supplied by a caller.
            if (dataSpec.uri.scheme != "dulcet" || dataSpec.uri.query != null)
                throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            transferInitializing(dataSpec)
            // The extractor needs metadata before it can map the saved media time to bytes.
            // Bound this request and every continuation; never fetch a whole alternate from zero
            // merely to learn the seek map. Cold transcodes never enter this path.
            val requestedLength = if (boundedOriginalRecovery)
                if (dataSpec.length >= 0) minOf(dataSpec.length, RECOVERY_CHUNK) else RECOVERY_CHUNK
                else dataSpec.length
            val loaded = resource.open(dataSpec.position, requestedLength)
            response = loaded
            loaded.authorizeRead()
            spec = dataSpec
            val needsSignature = dataSpec.position == 0L
            if (!needsSignature && !signatureValidated)
                throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            val candidates = arrivedContainer?.let(::listOf) ?: acceptedContainers
            val validatedPrefix = readAndValidatePlaybackPrefix(candidates, loaded, needsSignature)
            prefix = validatedPrefix.bytes
            if (needsSignature) arrivedContainer = validatedPrefix.container
            if (boundedOriginalRecovery && loaded.status != 206)
                throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            val total = validateRange(loaded, dataSpec.position, requestedLength)
            if (dataSpec.position == 0L) signatureValidated = true
            remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong())
                minOf(dataSpec.length, total?.minus(dataSpec.position) ?: dataSpec.length)
                else total?.minus(dataSpec.position) ?: C.LENGTH_UNSET.toLong()
            exactRemaining = if (loaded.headers.contentLength is PlaybackContentLength.Exact)
                loaded.headers.contentLength.byteCount else null
            if (exactRemaining != null && prefix.size > exactRemaining!!)
                throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            prefixOffset = 0
            deliveredThisOpen = 0
            loaded.authorizeRead()
            transferStarted(dataSpec)
            started = true
            remaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = closed {
            checkNotNull(response).authorizeRead()
            if (length == 0) return@closed 0
            if (remaining == 0L) return@closed C.RESULT_END_OF_INPUT
            if (boundedOriginalRecovery && exactRemaining == 0L) {
                // A completed range may continue, but a short response below must fail to the
                // engine. Reuse the ordinary signature/envelope/framing and authorization checks.
                val continuation = checkNotNull(spec).buildUpon()
                    .setPosition(checkNotNull(spec).position + deliveredThisOpen)
                    .setLength(remaining).build()
                close()
                open(continuation)
            }
            val maximum = if (remaining >= 0) minOf(length.toLong(), remaining).toInt() else length
            val count = if (prefixOffset < prefix.size) {
                minOf(maximum, prefix.size - prefixOffset).also {
                    prefix.copyInto(buffer, offset, prefixOffset, prefixOffset + it)
                    prefixOffset += it
                }
            } else checkNotNull(response).input.read(buffer, offset, maximum)
            checkNotNull(response).authorizeRead()
            if (count < 0) {
                if (exactRemaining?.let { it > 0 } == true) {
                    val failedRoute = response?.routeTransportFailure
                    throw AndroidPlaybackIOException(if (failedRoute != null) DomainError.Transport.Unreachable
                        else DomainError.Protocol.UnexpectedBinary)
                }
                return@closed C.RESULT_END_OF_INPUT
            }
            if (remaining >= 0) remaining -= count
            exactRemaining = exactRemaining?.minus(count)
            deliveredThisOpen += count
            bytesTransferred(count)
            observed(count.toLong())
            count
        }

        override fun getUri(): Uri? = spec?.uri

        /** Names the file's kind, so the player opens it as that instead of trying every kind on its first bytes. */
        override fun getResponseHeaders(): Map<String, List<String>> =
            response?.headers?.contentType?.let { mapOf("Content-Type" to listOf(it)) }.orEmpty()

        override fun close() {
            try { response?.close?.invoke() } catch (_: Exception) { /* nothing diagnostic escapes */ }
            response = null
            spec = null
            prefix = byteArrayOf()
            if (started) transferEnded()
            started = false
        }

        private inline fun <T> closed(block: () -> T): T = try { block() }
        catch (error: AndroidPlaybackIOException) {
            if (error.error.isRouteTransportFailure()) response?.routeTransportFailure?.invoke()
            close(); throw error
        }
        catch (_: Exception) {
            response?.routeTransportFailure?.invoke()
            close(); throw AndroidPlaybackIOException(DomainError.Transport.Unreachable)
        }
    }

    private companion object {
        const val RECOVERY_CHUNK = 262144L
    }
}

internal class ValidatedPlaybackPrefix(val bytes: ByteArray, val container: AudioContainer, val hitEof: Boolean)

private const val MAX_PREFIX = 16 * 1024 * 1024

/** Reads and validates the response's leading bytes before any audio escapes to Media3. */
internal fun readAndValidatePlaybackPrefix(
    candidates: List<AudioContainer>,
    loaded: AndroidPlaybackResponse,
    requiresSignature: Boolean,
): ValidatedPlaybackPrefix {
    val buffer = ByteArrayOutputStream()
    val scratch = ByteArray(8192)
    var prefix = byteArrayOf()
    var arrived: AudioContainer? = null
    var hitEof = false
    while (buffer.size() < MAX_PREFIX && arrived == null) {
        val target = minOf(maxOf(scratch.size, buffer.size() * 2), MAX_PREFIX)
        while (buffer.size() < target) {
            val count = loaded.input.read(scratch, 0, minOf(scratch.size, target - buffer.size()))
            if (count < 0) { hitEof = true; break }
            if (count == 0) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            buffer.write(scratch, 0, count)
        }
        prefix = buffer.toByteArray()
        if (prefix.inspectSubsonicBinaryEnvelope() == SubsonicBinaryEnvelopeInspection.Unknown) {
            if (hitEof) {
                if (loaded.status in 200..299) throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
            } else continue
        }
        when (val validation = validateAndroidPlaybackPrefix(candidates, loaded, prefix, requiresSignature)) {
            is PlaybackStreamValidationResult.Audio -> arrived = validation.container
            is PlaybackStreamValidationResult.Failure -> {
                if (validation.error != DomainError.Protocol.UnexpectedBinary || hitEof ||
                    !requiresSignature || AudioContainer.Flac !in candidates ||
                    !prefix.take(3).toByteArray().contentEquals("ID3".toByteArray()))
                    throw AndroidPlaybackIOException(validation.error)
            }
        }
        if (hitEof) break
    }
    return ValidatedPlaybackPrefix(prefix, arrived ?: throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary), hitEof)
}

internal fun validateAndroidPlaybackPrefix(
    plan: RemotePlaybackWirePlan,
    response: AndroidPlaybackResponse,
    bytes: ByteArray,
    requiresSignature: Boolean,
): PlaybackStreamValidationResult = validateAndroidPlaybackPrefix(plan.acceptedContainers(), response, bytes, requiresSignature)

internal fun validateAndroidPlaybackPrefix(
    expectedContainer: AudioContainer,
    response: AndroidPlaybackResponse,
    bytes: ByteArray,
    requiresSignature: Boolean,
): PlaybackStreamValidationResult = validateAndroidPlaybackPrefix(listOf(expectedContainer), response, bytes, requiresSignature)

internal fun validateAndroidPlaybackPrefix(
    acceptedContainers: List<AudioContainer>,
    response: AndroidPlaybackResponse,
    bytes: ByteArray,
    requiresSignature: Boolean,
): PlaybackStreamValidationResult = PlaybackStreamValidator.validate(
    AuthenticatedEndpointResponse(
        response.status, bytes, "<redacted-url>",
        // Full-body integrity is checked as reads finish, not against this prefix.
        response.headers.copy(contentLength = null),
        RequestTrace.observed(
            endpoint = "playback-resource", method = "GET", redactedUrl = "<redacted-url>",
            authenticationLocation = AuthenticationLocation.Query,
            queryAuthenticationParameters = setOf(AuthenticationParameter.Username,
                AuthenticationParameter.SaltedToken, AuthenticationParameter.Salt),
            formAuthenticationParameters = emptySet(), channels = emptySet(),
            requestedProtocolVersion = AccountConnectionContract.protocolVersion, saltFingerprint = null,
        ),
    ), acceptedContainers, requiresSignature,
)

private fun validateRange(response: AndroidPlaybackResponse, position: Long, length: Long): Long? {
    if (response.status == 206) {
        val match = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
            .matchEntire(response.headers.contentRange.orEmpty())
            ?: throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
        val (start, end, total) = match.destructured.toList().map { it.toLongOrNull()
            ?: throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary) }
        if (start != position || end < start || total <= end ||
            // This loader does not concatenate partial responses. Refuse an unserved suffix.
            end - start + 1 != (if (length >= 0) minOf(length, total - start) else total - start) ||
            (response.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount != end - start + 1)
            throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
        return total
    }
    if (response.status != 200 || position != 0L)
        throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
    return (response.headers.contentLength as? PlaybackContentLength.Exact)?.byteCount
}

/** Signed requests stay wholly in this loader; ExoPlayer only sees dulcet://resource. */
internal class AndroidHttpPlaybackResource(
    private val account: PlaybackEndpointAccount,
    private val plan: RemotePlaybackWirePlan,
    private val authorizer: AuthenticatedEndpointClient,
    /** Internal fixture seam; absent from every production construction path. */
    private val fixtureRequestOrigin: String? = null,
    private val currentAuthorizer: (() -> AuthenticatedEndpointClient?)? = null,
) : AndroidPlaybackResource {
    override fun open(position: Long, length: Long): AndroidPlaybackResponse = try {
        val authorization = AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
            ?: throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
        fun requireAuthorization() {
            if (authorization != AndroidServerIdentity.authorizationEpoch(account.providerInstanceId) ||
                (currentAuthorizer != null && currentAuthorizer.invoke() == null))
                throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
        }
        val range = if (position > 0 || length >= 0) "bytes=$position-" +
            if (length >= 0) Math.addExact(position, length - 1).toString() else "" else null
        // Select once per HTTP open. A seek can use refreshed same-account credentials without
        // replacing its installed resource or disturbing any response already being consumed.
        val selectedAuthorizer = if (currentAuthorizer == null) authorizer
            else currentAuthorizer.invoke() ?: throw AndroidPlaybackIOException(DomainError.Transport.Cancelled)
        val prepared = runBlocking { selectedAuthorizer.prepareGetRequest(plan.endpoint, plan.parameters,
            AuthenticatedEndpointRequestOptions(range = range)) }
        requireAuthorization()
        fun requireRouteAuthorization() {
            if (!ConnectionRequestAuthorization.isCurrent(account.normalizedBaseUrl, account.username,
                    prepared.routeBaseUrl, prepared.routeGeneration)) {
                throw AndroidPlaybackIOException(DomainError.Security.ResourceOutsideRoute)
            }
        }
        requireRouteAuthorization()
        fun reportRouteFailure() {
            if (prepared.routeGeneration != null && prepared.routeAttemptGeneration != null) runBlocking {
                ConnectionRouteRegistry.reportCapturedFailure(account.normalizedBaseUrl, account.username,
                    prepared.routeBaseUrl, prepared.routeGeneration, prepared.routeAttemptGeneration)
            }
        }
        var url = prepared.url
        var hostHeader = prepared.hostHeader
        // This device's own key, where it has one.
        var keyHeader = prepared.authorization
        // Origins are compared on the address the account names, never on the pinned IP the
        // connection uses: judged by IP, a redirect to another name on the same address would keep
        // credentials, and one back to the account's own name would lose them.
        var logical = playbackLogicalUrl(url, hostHeader)
        var askedOn = prepared.askedOn
        var redirects = 0
        while (true) {
            requireAuthorization()
            requireRouteAuthorization()
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                connection.useCaches = false
                hostHeader?.let { connection.setRequestProperty("Host", it) }
                keyHeader?.let { connection.setRequestProperty("Authorization", it) }
                range?.let { connection.setRequestProperty("Range", it) }
                connection.setRequestProperty("Accept-Encoding", "identity")
                fixtureRequestOrigin?.let { connection.setRequestProperty("X-Dulcet-Playback-Origin", it) }
                if (askedOn != null) {
                    // Android sends a request again by itself when a connection it used before has died, by then perhaps over another
                    // network. So each one is new, and nothing is sent on it before it stands on the network the server was asked on.
                    // (Not bound to that network: a server behind the phone's own hotspot can't be reached that way.)
                    connection.setRequestProperty("Connection", "close")
                    connection.connect()
                    if (!ConnectionNetworkEvents.stillOn(askedOn)) throw IOException("The network changed")
                }
                val status = connection.responseCode
                requireAuthorization()
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")
                        ?: throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                    requireRouteAuthorization()
                    var proposed = URL(URL(logical), location).toString()
                    if (ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username) &&
                        (ConnectionResourcePolicy.resolve(prepared.routeBaseUrl, logical) == null ||
                            ConnectionResourcePolicy.resolve(prepared.routeBaseUrl, proposed) == null)) {
                        throw AndroidPlaybackIOException(DomainError.Security.ResourceOutsideRoute)
                    }
                    when (val decision = AccountConnectionContract.redirectDecision(logical, proposed, redirects)) {
                        RedirectPolicyDecision.PreserveCredentials ->
                            if (prepared.routeGeneration == null) askedOn = runBlocking { selectedAuthorizer.askSavedAddress() }
                        is RedirectPolicyDecision.Reject -> {
                            if (decision.reason != RedirectRejectionReason.CrossOrigin)
                                throw AndroidPlaybackIOException(DomainError.Protocol.UnexpectedBinary)
                            val parsed = Uri.parse(proposed)
                            val rebuilt = parsed.buildUpon().clearQuery()
                            parsed.queryParameterNames.filterNot { it.lowercase() in ANDROID_PLAYBACK_CREDENTIAL_QUERY_NAMES }
                                .forEach { name -> parsed.getQueryParameters(name).forEach { rebuilt.appendQueryParameter(name, it) } }
                            proposed = rebuilt.build().toString()
                            keyHeader = null
                        }
                    }
                    val target = runBlocking { LocalHttpConnectionPolicy(systemHostResolver())
                        .targetFor(proposed, account.allowLocalHttp) }
                    url = Uri.parse(target.url).buildUpon()
                        .encodedQuery(Uri.parse(proposed).encodedQuery).build().toString()
                    hostHeader = target.hostHeader
                    logical = proposed
                    redirects++
                    connection.disconnect()
                    continue
                }
                val declaredLength = connection.getHeaderField("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 }
                val headers = AuthenticatedEndpointResponseHeaders(
                    connection.contentType,
                    // Exact, always: no plan asks for an estimate (spec §12.5), so a body that ends
                    // short of its declared length fails rather than ending the track early.
                    declaredLength?.let(PlaybackContentLength::Exact),
                    connection.getHeaderField("Retry-After"), connection.getHeaderField("Accept-Ranges"),
                    connection.getHeaderField("Content-Range"),
                )
                val input = if (status >= 400) connection.errorStream ?: java.io.ByteArrayInputStream(byteArrayOf())
                    else connection.inputStream
                requireAuthorization()
                val guardedInput = object : java.io.FilterInputStream(input) {
                    override fun read(): Int {
                        requireAuthorization()
                        return super.read().also { requireAuthorization() }
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        requireAuthorization()
                        return input.read(buffer, offset, length).also { requireAuthorization() }
                    }
                }
                return AndroidPlaybackResponse(status, headers, guardedInput, {
                    requireAuthorization(); requireRouteAuthorization()
                }) {
                    try { input.close() } finally { connection.disconnect() }
                }.also { response ->
                    if (prepared.routeGeneration != null) response.routeTransportFailure = ::reportRouteFailure
                }
            } catch (error: Exception) {
                connection.disconnect()
                if (error is AndroidPlaybackIOException) {
                    if (error.error.isRouteTransportFailure()) reportRouteFailure()
                } else if (error is IOException) reportRouteFailure()
                throw error
            }
        }
        @Suppress("UNREACHABLE_CODE") throw IllegalStateException()
    } catch (error: AndroidPlaybackIOException) { throw error }
    catch (error: AuthenticatedEndpointFailure) { throw AndroidPlaybackIOException(error.error) }
    catch (_: Exception) { throw AndroidPlaybackIOException(DomainError.Transport.Unreachable) }
}

/** The URL as the account names it: the pinned connection URL with its logical authority restored. */
internal fun playbackLogicalUrl(url: String, hostHeader: String?): String =
    if (hostHeader == null) url else Uri.parse(url).buildUpon().encodedAuthority(hostHeader).build().toString()

// Exhaustive over the client's credential vocabulary: adding an authentication kind forces a
// redirect-policy decision at compile time. Wire tests separately inventory every emitted key.
internal val ANDROID_PLAYBACK_CREDENTIAL_QUERY_NAMES = AuthenticationParameter.entries.map {
    when (it) {
        AuthenticationParameter.Username -> "u"
        AuthenticationParameter.SaltedToken -> "t"
        AuthenticationParameter.Salt -> "s"
        AuthenticationParameter.LegacyPassword -> "p"
    }
}.toSet()
