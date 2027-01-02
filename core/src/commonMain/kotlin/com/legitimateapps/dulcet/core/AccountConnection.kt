package com.legitimateapps.dulcet.core

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.api.SendingRequest
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.bodyAsChannel
import io.ktor.util.AttributeKey
import io.ktor.utils.io.readAvailable
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.encodedPath
import io.ktor.http.takeFrom
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Inputs required to establish and negotiate one Subsonic account. */
public data class AccountConnectionRequest(
    val serverUrl: String,
    val username: String,
    val password: String,
    val allowLocalHttp: Boolean = false,
) {
    override fun toString(): String = "AccountConnectionRequest(<redacted>)"
}

/** Authentication placement observed at the transport boundary, without retaining credential values. */
public enum class AuthenticationLocation {
    None,
    FormBody,
    Query,
    Header,
}

/** Closed credential-key identities; request traces never retain credential values. */
public enum class AuthenticationParameter {
    Username,
    SaltedToken,
    Salt,
    LegacyPassword,
    ApiKey,
}

/** Structural request locations observed before the engine sends a request. */
public enum class RequestChannelLocation {
    Header,
    Query,
    FormBody,
}

/** A value-free request channel identity; names are normalized to lowercase. */
public data class RequestChannel(
    val location: RequestChannelLocation,
    val name: String,
)

public enum class RequestObservationBoundary {
    KtorSendingRequest,
}

public enum class RedirectRejectionReason {
    HttpsDowngrade,
    LocalToPublic,
    CrossOrigin,
    UnsupportedInternationalizedHost,
    TooManyRedirects,
    InvalidLocation,
}

public sealed interface RedirectPolicyDecision {
    public data object PreserveCredentials : RedirectPolicyDecision
    public data class Reject(val reason: RedirectRejectionReason) : RedirectPolicyDecision
}

/** Redacted request evidence retained for diagnostics and conformance assertions. */
public class RequestTrace private constructor(
    public val endpoint: String,
    public val method: String,
    public val redactedUrl: String,
    public val authenticationLocation: AuthenticationLocation,
    public val queryAuthenticationParameters: Set<AuthenticationParameter>,
    public val formAuthenticationParameters: Set<AuthenticationParameter>,
    public val channels: Set<RequestChannel>,
    public val requestedProtocolVersion: String?,
    public val saltFingerprint: String?,
    public val observationBoundary: RequestObservationBoundary,
) {
    override fun toString(): String =
        "RequestTrace(endpoint=$endpoint, method=$method, redactedUrl=$redactedUrl, " +
            "authenticationLocation=$authenticationLocation, " +
            "queryAuthenticationParameters=$queryAuthenticationParameters, " +
            "formAuthenticationParameters=$formAuthenticationParameters, " +
            "channels=$channels, " +
            "requestedProtocolVersion=$requestedProtocolVersion, " +
            "saltFingerprint=$saltFingerprint, observationBoundary=$observationBoundary)"

    public companion object {
        internal fun observed(
            endpoint: String,
            method: String,
            redactedUrl: String,
            authenticationLocation: AuthenticationLocation,
            queryAuthenticationParameters: Set<AuthenticationParameter>,
            formAuthenticationParameters: Set<AuthenticationParameter>,
            channels: Set<RequestChannel>,
            requestedProtocolVersion: String?,
            saltFingerprint: String?,
        ): RequestTrace = RequestTrace(
            endpoint = endpoint,
            method = method,
            redactedUrl = redactedUrl,
            authenticationLocation = authenticationLocation,
            queryAuthenticationParameters = queryAuthenticationParameters,
            formAuthenticationParameters = formAuthenticationParameters,
            channels = channels,
            requestedProtocolVersion = requestedProtocolVersion,
            saltFingerprint = saltFingerprint,
            observationBoundary = RequestObservationBoundary.KtorSendingRequest,
        )
    }
}

public data class UserPermissions(
    val download: Boolean,
    val playlist: Boolean,
    val share: Boolean,
    val jukebox: Boolean,
    val admin: Boolean,
)

public data class CapabilitySet(
    val extensions: Map<String, Set<Int>>,
    val permissions: UserPermissions,
    val legacySubsonic: Boolean,
)

public data class ConnectedAccount(
    val normalizedBaseUrl: String,
    val allowsLocalHttp: Boolean,
    val protocolVersion: String,
    val openSubsonic: Boolean,
    val serverType: String,
    val serverVersion: String,
    val capabilities: CapabilitySet,
    val requests: List<RequestTrace>,
    /** Server-confirmed identity from authenticated getUser; absent servers retain exact input. */
    val canonicalUsername: String? = null,
    /** Stable server lineage. Software version is deliberately excluded. */
    val serverIdentity: String = ServerIdentityPolicy.identity(serverType),
    /** Older servers can omit the role. Their default must never overwrite a saved decision. */
    val downloadRole: Boolean? = capabilities.permissions.download,
    /** Prepended once, when a typed player key was accepted instead of a password. */
    val passwordPrefix: String = "",
)

public sealed interface AccountConnectionResult {
    public data class Connected(val account: ConnectedAccount) : AccountConnectionResult
    /** [plainHttpAddress]: nothing speaks HTTPS at the typed home address, but music answers here without encryption. A person decides. */
    public data class Failed(val error: DomainError, val plainHttpAddress: String? = null) : AccountConnectionResult
}

public enum class InvalidServerUrlReason {
    Empty,
    MalformedHost,
    UnsupportedInternationalizedHost,
    UnsupportedScheme,
    EmbeddedUserInfo,
}

public enum class TlsTrustFailure {
    CertificateChain,
    Hostname,
    ValidityPeriod,
    Other,
}

public enum class CapabilityFeature {
    AccountConnect,
    LibrarySync,
    SearchQuery,
    PlaybackStream,
    PlaybackScrobble,
    DownloadsOffline,

    /**
     * Writing a playlist's whole list — a reorder, an insert, or a mix of removals and additions
     * (spec §18.6) — to a server that does not advertise `formPost`, when the one request it takes
     * would not fit the query string a proxy can be assumed to accept. Appends and removals are sent
     * in batches instead and never meet this.
     */
    PlaylistWholeListWrite,

    /**
     * My Library (spec §29.9): the account's server does not advertise the `dulcetLibrary`
     * extension, so an add or remove queued while it did, or before it was known, cannot be sent.
     */
    MyLibrary,
}

/** Parsed protocol components retain no server-controlled source text. */
public data class ProtocolVersionLevel(
    val major: Int,
    val minor: Int,
)

/** Content-free marker used where the UI may say that server text was deliberately discarded. */
public object SuppressedServerText {
    public const val value: String = "<server-text-suppressed>"
    override fun toString(): String = value
}

/** Content-free marker used where the UI may say that a server URL was deliberately discarded. */
public object SuppressedServerUrl {
    public const val value: String = "?<redacted>"
    override fun toString(): String = value
}

/** Content-free redirect marker with no query syntax. */
public object SuppressedRedirectUrl {
    public const val value: String = "<redirect-url-suppressed>"
    override fun toString(): String = value
}

/**
 * Semantic failures safe for rendering, logging, exception wrapping, and diagnostic serialization.
 * Server-controlled messages and URLs are discarded before construction. Fields contain only closed
 * enums, numeric values, content-free markers, or the separately validated canonical target host
 * that the cross-origin refusal UI is explicitly allowed to display.
 */
public sealed interface DomainError {
    public sealed interface Input : DomainError {
        public data class InvalidServerUrl(val reason: InvalidServerUrlReason) : Input
    }

    public sealed interface Transport : DomainError {
        public data object Unreachable : Transport
        public data object Timeout : Transport
        public data object Cancelled : Transport
    }

    public sealed interface Security : DomainError {
        public data class TlsUntrusted(val reason: TlsTrustFailure) : Security
        public data object LocalExceptionViolated : Security
        /** A returned resource/redirect escaped the request route. Contains no raw URL. */
        public data object ResourceOutsideRoute : Security
        public data class RedirectRejected(
            val reason: RedirectRejectionReason,
            val redactedUrl: SuppressedRedirectUrl = SuppressedRedirectUrl,
        ) : Security
    }

    public sealed interface Protocol : DomainError {
        public data object MalformedEnvelope : Protocol
        public data class UnexpectedContentType(
            val actual: ObservedPlaybackContentType,
            val expected: AudioContainer,
        ) : Protocol
        public data object UnexpectedBinary : Protocol
        public data class Incompatible(
            val clientVersion: ProtocolVersionLevel,
            val serverVersion: ProtocolVersionLevel?,
        ) : Protocol
        public data object NotASubsonicServer : Protocol
        public data object ServerIdentityChanged : Protocol

        /**
         * A successful answer larger than this client accepts for the request, refused whole and
         * never stored: item-scoped, one pathological answer, so never counted against the
         * endpoint (§10.4). Raised for a lyrics answer none of whose main layers fits the document
         * caps on its own, or whose body exceeds the request's size limit (§18.4).
         */
        public data object TooLarge : Protocol
    }

    public sealed interface Server : DomainError {
        /** A transient server capacity limit. [retryAfter] is an interval, never a clock reading. */
        public data class Busy(val retryAfter: kotlin.time.Duration?) : Server {
            init {
                require(retryAfter == null || (!retryAfter.isNegative() && retryAfter.isFinite()))
            }
        }

        public data class Known(
            val code: Int,
            val message: SuppressedServerText = SuppressedServerText,
            val redactedUrl: SuppressedServerUrl = SuppressedServerUrl,
        ) : Server

        public data class Unknown(
            val code: Int,
            val message: SuppressedServerText = SuppressedServerText,
            val redactedUrl: SuppressedServerUrl = SuppressedServerUrl,
        ) : Server

        /**
         * An HTTP error status (400–599) whose body is not a Subsonic envelope: the server or a proxy
         * in front of it refused the HTTP request itself. 413 and 414 mean the request was too large;
         * 502, 503 and 504 are a gateway that could not reach the server; 401, 403 and 407 refuse
         * access (spec §18.6). Produced by the library's checked request path, which serves
         * the library reader (browsing, playlists, favourites), the library sync, the catalog epoch's
         * reads and the legacy browse alike; it names a bare 401 [Auth.InvalidCredentials] and any 429
         * [Busy] instead, as playback does, and a 403 stays a status there, because [Auth.Forbidden]
         * is envelope code 50 — this user may not make this change — which an edit treats as a
         * refusal, not a hold.
         *
         * The other paths name a bare status their own way: playback maps 401, 403 and 429 to
         * [Auth.InvalidCredentials], [Auth.Forbidden] and [Busy], keeps a gateway's [HttpStatus]
         * and maps other statuses to [Unknown]. Artwork reports a 404 as unavailable and treats
         * a 503 with Retry-After as [Busy]. Search uses the same mapping as the library.
         */
        public data class HttpStatus(val status: Int) : Server
    }

    public sealed interface Auth : DomainError {
        public data object InvalidCredentials : Auth
        public data object TokenAuthUnsupported : Auth
        public data object Forbidden : Auth
        /**
         * Somebody took this device off the account's list. It is [InvalidCredentials] with another sentence: the account and the music
         * stay until somebody signs out here, since over http anybody on the network can say it, and use a key they read to cause it.
         */
        public data object DeviceRemoved : Auth
        /** The server or an intermediary requested an authentication mechanism Phase 1 does not support. */
        public data object UnsupportedAuthenticationChallenge : Auth
        /** Account connect refused to send a request across an origin boundary. */
        public data class CrossOriginRedirectRejected(
            val targetHost: RedirectTargetHost,
            val redactedUrl: SuppressedRedirectUrl = SuppressedRedirectUrl,
        ) : Auth
    }

    public sealed interface Playback : DomainError {
        public data object NoPlayableSource : Playback
    }

    public data class CapabilityUnsupported(val featureId: CapabilityFeature) : DomainError
}

/** A canonical host safe to show without exposing a redirect path, query, or user information. */
public data class RedirectTargetHost(public val value: String) {
    init {
        val canonical = value.canonicalRedirectHost()
        require(canonical is CanonicalRedirectHost.Canonical && canonical.value == value) {
            "RedirectTargetHost must be an already-canonical ASCII host"
        }
    }

    override fun toString(): String = "<redirect-host>"
}

private val DomainError.diagnosticKind: String
    get() = when (this) {
        is DomainError.Input.InvalidServerUrl -> "Input.InvalidServerUrl"
        DomainError.Transport.Unreachable -> "Transport.Unreachable"
        DomainError.Transport.Timeout -> "Transport.Timeout"
        DomainError.Transport.Cancelled -> "Transport.Cancelled"
        is DomainError.Security.TlsUntrusted -> "Security.TlsUntrusted"
        DomainError.Security.LocalExceptionViolated -> "Security.LocalExceptionViolated"
        DomainError.Security.ResourceOutsideRoute -> "Security.ResourceOutsideRoute"
        is DomainError.Security.RedirectRejected -> "Security.RedirectRejected"
        DomainError.Protocol.MalformedEnvelope -> "Protocol.MalformedEnvelope"
        is DomainError.Protocol.UnexpectedContentType -> "Protocol.UnexpectedContentType"
        DomainError.Protocol.UnexpectedBinary -> "Protocol.UnexpectedBinary"
        is DomainError.Protocol.Incompatible -> "Protocol.Incompatible"
        DomainError.Protocol.NotASubsonicServer -> "Protocol.NotASubsonicServer"
        DomainError.Protocol.ServerIdentityChanged -> "Protocol.ServerIdentityChanged"
        DomainError.Protocol.TooLarge -> "Protocol.TooLarge"
        is DomainError.Server.Busy -> "Server.Busy"
        is DomainError.Server.Known -> "Server.Known"
        is DomainError.Server.Unknown -> "Server.Unknown"
        is DomainError.Server.HttpStatus -> "Server.HttpStatus"
        DomainError.Auth.InvalidCredentials -> "Auth.InvalidCredentials"
        DomainError.Auth.TokenAuthUnsupported -> "Auth.TokenAuthUnsupported"
        DomainError.Auth.Forbidden -> "Auth.Forbidden"
        DomainError.Auth.DeviceRemoved -> "Auth.DeviceRemoved"
        DomainError.Auth.UnsupportedAuthenticationChallenge -> "Auth.UnsupportedAuthenticationChallenge"
        is DomainError.Auth.CrossOriginRedirectRejected -> "Auth.CrossOriginRedirectRejected"
        DomainError.Playback.NoPlayableSource -> "Playback.NoPlayableSource"
        is DomainError.CapabilityUnsupported -> "Capability.Unsupported"
    }

/** Explicit safe serialization path; no server-controlled source text is available to this mapper. */
public fun DomainError.toDiagnosticJson(): String {
    val fields = buildMap<String, JsonElement> {
        put("kind", JsonPrimitive(this@toDiagnosticJson.diagnosticKind))
        when (val error = this@toDiagnosticJson) {
            is DomainError.Input.InvalidServerUrl -> put("reason", JsonPrimitive(error.reason.name))
            is DomainError.Security.TlsUntrusted -> put("reason", JsonPrimitive(error.reason.name))
            is DomainError.Security.RedirectRejected -> put("reason", JsonPrimitive(error.reason.name))
            is DomainError.Protocol.Incompatible -> {
                put("clientMajor", JsonPrimitive(error.clientVersion.major))
                put("clientMinor", JsonPrimitive(error.clientVersion.minor))
                error.serverVersion?.let {
                    put("serverMajor", JsonPrimitive(it.major))
                    put("serverMinor", JsonPrimitive(it.minor))
                }
            }
            is DomainError.Server.Busy -> error.retryAfter?.let {
                put("retryAfterMilliseconds", JsonPrimitive(it.inWholeMilliseconds))
            }
            is DomainError.Server.Known -> put("code", JsonPrimitive(error.code))
            is DomainError.Server.Unknown -> put("code", JsonPrimitive(error.code))
            is DomainError.Server.HttpStatus -> put("status", JsonPrimitive(error.status))
            DomainError.Transport.Unreachable,
            DomainError.Transport.Timeout,
            DomainError.Transport.Cancelled,
            DomainError.Security.LocalExceptionViolated,
            DomainError.Security.ResourceOutsideRoute,
            DomainError.Protocol.MalformedEnvelope,
            is DomainError.Protocol.UnexpectedContentType,
            DomainError.Protocol.UnexpectedBinary,
            DomainError.Protocol.NotASubsonicServer,
            DomainError.Protocol.ServerIdentityChanged,
            DomainError.Protocol.TooLarge,
            DomainError.Auth.InvalidCredentials,
            DomainError.Auth.TokenAuthUnsupported,
            DomainError.Auth.Forbidden,
            DomainError.Auth.DeviceRemoved,
            DomainError.Auth.UnsupportedAuthenticationChallenge,
            is DomainError.Auth.CrossOriginRedirectRejected,
            DomainError.Playback.NoPlayableSource,
            -> Unit
            is DomainError.CapabilityUnsupported -> put(
                "featureId",
                JsonPrimitive(error.featureId.name),
            )
        }
    }
    return JsonObject(fields).toString()
}

public fun interface LogSink {
    public fun write(message: String)
}

public fun interface SaltSource {
    public fun nextSalt(): String
}

/** Account-connect entry point shared by every platform shell. */
public class AccountConnector internal constructor(
    private val saltSource: SaltSource? = null,
    private val logSink: LogSink? = null,
    hostResolver: HostResolver = systemHostResolver(),
    private val clientTransport: AccountClientTransport,
) {
    public constructor(
        saltSource: SaltSource? = null,
        logSink: LogSink? = null,
        hostResolver: HostResolver = systemHostResolver(),
    ) : this(
        saltSource = saltSource,
        logSink = logSink,
        hostResolver = hostResolver,
        clientTransport = AccountClientTransport.Default(diagnostics = logSink as? AccountConnectionDiagnostics),
    )

    internal constructor(
        forwardProxy: AccountForwardProxy,
        saltSource: SaltSource? = null,
        logSink: LogSink? = null,
        hostResolver: HostResolver = systemHostResolver(),
    ) : this(
        saltSource = saltSource,
        logSink = logSink,
        hostResolver = hostResolver,
        clientTransport = AccountClientTransport.ForwardProxy(
            forwardProxy,
            diagnostics = logSink as? AccountConnectionDiagnostics,
        ),
    )

    private val localHttpPolicy = LocalHttpConnectionPolicy(hostResolver)

    /**
     * [savedIdentity] is what a saved account knows about its server, when the app connects by itself: an address without encryption
     * then says first who it is, and gets no sign-in if that is somebody else. Without it a person has just typed the sign-in for
     * whatever answers there. [typed]: a person just entered this address and may be asked about a home without encryption.
     */
    public suspend fun connect(request: AccountConnectionRequest, savedIdentity: String = "", typed: Boolean = false): AccountConnectionResult =
        logSink.accountPhase("connect") {
            if (!typed) connectThroughSavedRoute(request, false, savedIdentity)
            else offeringPlainHttp(request, ::askPlain) { connectThroughSavedRoute(it, false, savedIdentity) }
        }

    /** What is at [baseUrl], a home address without encryption. It hears nothing about the account. */
    private suspend fun askPlain(baseUrl: String): PlainAnswer {
        val client = createAccountHttpClient(clientTransport) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = PLAIN_QUESTION_TIMEOUT_MILLIS
                requestTimeoutMillis = PLAIN_QUESTION_TIMEOUT_MILLIS
                socketTimeoutMillis = PLAIN_QUESTION_TIMEOUT_MILLIS
            }
        }
        return try {
            val target = localHttpPolicy.targetFor("$baseUrl/rest/ping.view", allowLocalHttp = true)
            client.prepareGet(target.url) {
                target.hostHeader?.let { header(HttpHeaders.Host, it) }
                parameter("v", AccountConnectionContract.protocolVersion)
                parameter("c", CLIENT_NAME)
                parameter("f", "json")
            }.execute { response ->
                if (response.status.value in 300..399) httpsOnTheSameMachine(baseUrl, response.headers[HttpHeaders.Location])
                else if (parseEnvelope(smallBody(response)) != null) PlainAnswer.Music(baseUrl)
                else PlainAnswer.None
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            PlainAnswer.None
        } finally {
            client.close()
        }
    }

    /** Which server is at [baseUrl]. Nothing about the account goes there. */
    internal suspend fun whoAnswers(baseUrl: String, allowLocalHttp: Boolean): ServerAnswer {
        val client = createAccountHttpClient(clientTransport) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = ACCOUNT_REQUEST_TIMEOUT_MILLIS
                requestTimeoutMillis = ACCOUNT_REQUEST_TIMEOUT_MILLIS
                socketTimeoutMillis = ACCOUNT_REQUEST_TIMEOUT_MILLIS
            }
        }
        return try {
            ServerAnswer.Named(discoverInstanceId(client, baseUrl, allowLocalHttp, firstContact = true))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RedirectPolicyFailure) {
            if (failure.error is DomainError.Server) ServerAnswer.Failed(failure.error) else ServerAnswer.Nameless
        } catch (failure: LocalHttpPolicyFailure) {
            ServerAnswer.Failed(failure.error)
        } catch (failure: Throwable) {
            ServerAnswer.Failed(mapAccountConnectionFailure(failure))
        } finally {
            client.close()
        }
    }

    /** Authenticated identity-only probe for reconnects; permissions and canonical spelling are
     * negotiated on the account form, never needed to decide whether old opaque IDs can be sent. */
    internal suspend fun identify(request: AccountConnectionRequest, expectedIdentity: String = ""): AccountConnectionResult =
        connectThroughSavedRoute(request, true, expectedIdentity)

    /** Asks about [rawIds] on the address that answers for the account, together with who it is. */
    internal suspend fun heldSongs(request: AccountConnectionRequest, expectedIdentity: String,
        rawIds: List<String>): HeldSongResult {
        val songs = HeldSongLookup(rawIds)
        return when (val result = connectThroughSavedRoute(request, true, expectedIdentity, songs)) {
            is AccountConnectionResult.Failed -> HeldSongResult.Failed(result.error)
            is AccountConnectionResult.Connected ->
                HeldSongResult.Answered(HeldSongAnswers(result.account.serverIdentity, songs.answers))
        }
    }

    private class HeldSongLookup(val rawIds: List<String>) {
        val answers = mutableMapOf<String, CacheTrackRecord?>()
    }

    /** An explicitly entered enrollment origin is authenticated there, never at an old selection. */
    internal suspend fun connectBootstrap(request: AccountConnectionRequest): AccountConnectionResult =
        connectObserved(request)

    private suspend fun connectThroughSavedRoute(request: AccountConnectionRequest,
        identityOnly: Boolean, expectedIdentity: String, songs: HeldSongLookup? = null): AccountConnectionResult {
        val (enrolled, savedLease) = ConnectionRouteRegistry.acquireSelection(request.serverUrl, request.username)
        if (!enrolled) return connectObserved(request, identityOnly, expectedIdentity,
            SavedRouteScope(request.serverUrl, request.username, null), songs)
        // Every address answers as another instance: ask one of them who it is, or the account would
        // look unreachable for good. Its reply decides nothing by itself (ServerIdentityGate).
        val identityRoute = if (savedLease != null) null
            else ConnectionRouteRegistry.identityRoute(request.serverUrl, request.username)
        val lease = savedLease ?: identityRoute
            ?: return AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
        val result = connectObserved(request.copy(serverUrl = lease.baseUrl, allowLocalHttp = false),
            identityOnly, expectedIdentity, SavedRouteScope(request.serverUrl, request.username, lease,
                asksIdentity = identityRoute != null), songs)
        if (if (identityRoute != null) !ConnectionRouteRegistry.isIdentityRoute(request.serverUrl, request.username, lease)
            else !ConnectionRequestAuthorization.isCurrent(request.serverUrl, request.username, lease.baseUrl, lease.generation)) {
            return AccountConnectionResult.Failed(DomainError.Transport.Cancelled)
        }
        return when (result) {
            is AccountConnectionResult.Failed -> {
                if (result.error.isRouteTransportFailure())
                    ConnectionRouteRegistry.transportFailed(request.serverUrl, request.username, lease)
                result
            }
            is AccountConnectionResult.Connected -> AccountConnectionResult.Connected(result.account.copy(
                normalizedBaseUrl = request.serverUrl, allowsLocalHttp = request.allowLocalHttp))
        }
    }

    private data class SavedRouteScope(val anchorBase: String, val username: String, val lease: RouteLease?,
        val asksIdentity: Boolean = false) {
        /** The network on which the saved address said who it is ([KnownServers]). */
        var askedOn: Long? = null
        fun checkCurrent() {
            if (lease == null) {
                // Fresh input may be scheme-less or carry a legacy spelling. Its parser owns
                // normalization and local-HTTP consent; it is not a prepared absolute resource.
                // Still fence a concurrent enrollment under every address this input can name.
                val candidates = (normalizeServerUrl(anchorBase, allowLocalHttp = true) as? NormalizedServerUrl.Valid)
                    ?.candidates.orEmpty()
                if (candidates.any { ConnectionRouteRegistry.isEnrolled(it, username) })
                    throw RedirectPolicyFailure(DomainError.Transport.Cancelled)
            } else if (asksIdentity) {
                if (!ConnectionRouteRegistry.isIdentityRoute(anchorBase, username, lease))
                    throw RedirectPolicyFailure(DomainError.Transport.Cancelled)
            } else if (!ConnectionRequestAuthorization.isCurrent(anchorBase, username, lease.baseUrl, lease.generation)) {
                throw RedirectPolicyFailure(DomainError.Transport.Cancelled)
            }
        }
        fun checkResource(resource: String) {
            checkCurrent()
            if (lease != null && ConnectionResourcePolicy.resolve(lease.baseUrl, resource) == null) {
                throw RedirectPolicyFailure(DomainError.Security.ResourceOutsideRoute)
            }
        }
    }

    private suspend fun connectObserved(request: AccountConnectionRequest,
        identityOnly: Boolean = false, expectedIdentity: String = "",
        routeScope: SavedRouteScope? = null, songs: HeldSongLookup? = null): AccountConnectionResult {
        val normalized = normalizeServerUrl(request.serverUrl, request.allowLocalHttp)
        if (normalized is NormalizedServerUrl.Invalid) {
            return AccountConnectionResult.Failed(normalized.error)
        }
        normalized as NormalizedServerUrl.Valid

        val traceRecorder = RequestTraceRecorder(logSink)
        val client = logSink.accountPhase("client-create") {
            createAccountHttpClient(clientTransport) {
                expectSuccess = false
                followRedirects = false
                install(RequestTracePlugin) {
                    observe = { request, content ->
                        (logSink as? AccountConnectionDiagnostics)?.observeRequest(request.executionContext)
                        routeScope?.checkResource(request.url.toString())
                        traceRecorder.observe(request, content)
                    }
                }
                install(HttpTimeout) {
                    connectTimeoutMillis = ACCOUNT_REQUEST_TIMEOUT_MILLIS
                    requestTimeoutMillis = ACCOUNT_REQUEST_TIMEOUT_MILLIS
                    socketTimeoutMillis = ACCOUNT_REQUEST_TIMEOUT_MILLIS
                }
            }
        }
        return try {
            var lastResult: AccountConnectionResult =
                AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
            normalized.candidates.forEachIndexed { index, baseUrl ->
                traceRecorder.clear()
                val result = try {
                    connectNormalized(client, baseUrl, request, traceRecorder, identityOnly, expectedIdentity, routeScope, songs)
                } catch (_: UnsupportedAuthenticationChallengeFailure) {
                    AccountConnectionResult.Failed(
                        DomainError.Auth.UnsupportedAuthenticationChallenge,
                    )
                } catch (failure: RedirectPolicyFailure) {
                    AccountConnectionResult.Failed(failure.error)
                } catch (failure: LocalHttpPolicyFailure) {
                    AccountConnectionResult.Failed(failure.error)
                } catch (_: CancellationException) {
                    return AccountConnectionResult.Failed(DomainError.Transport.Cancelled)
                } catch (failure: Throwable) {
                    val unsupportedChallenge =
                        clientTransport.challengeTracker.consumeUnsupported()
                    AccountConnectionResult.Failed(
                        if (unsupportedChallenge) {
                            DomainError.Auth.UnsupportedAuthenticationChallenge
                        } else {
                            mapAccountConnectionFailure(failure)
                        },
                    )
                }
                lastResult = result
                val mayTryLocalHttp = index < normalized.candidates.lastIndex &&
                    result is AccountConnectionResult.Failed &&
                    (result.error is DomainError.Transport.Unreachable ||
                        result.error is DomainError.Transport.Timeout ||
                        result.error is DomainError.Security.TlsUntrusted)
                if (!mayTryLocalHttp) return result
            }
            lastResult
        } finally {
            logSink.accountPhase("client-close") { client.close() }
        }
    }

    private suspend fun connectNormalized(
        client: HttpClient,
        baseUrl: String,
        request: AccountConnectionRequest,
        traceRecorder: RequestTraceRecorder,
        identityOnly: Boolean = false,
        expectedIdentity: String = "",
        routeScope: SavedRouteScope? = null,
        songs: HeldSongLookup? = null,
    ): AccountConnectionResult {
        val deviceKey = DeviceKey.of(request.password)
        // A key goes only to the server it came from, and a saved password without encryption only to the one it was saved for, so that
        // one says first who it is.
        val expected = deviceKey?.instanceId ?: ConnectionEnrollmentStore.lineage(expectedIdentity)
            .takeIf { it.isNotBlank() && KnownServers.isPlain(baseUrl) }
        val asked = KnownServers.shared.moment()
        val confirmed = expected?.let {
            try { discoverInstanceId(client, baseUrl, request.allowLocalHttp, routeScope, firstContact = true) }
            catch (failure: RedirectPolicyFailure) {
                // Some other machine's page at the saved address: the server isn't here, and nothing says it was replaced.
                throw if (deviceKey == null && failure.error is DomainError.Protocol) RedirectPolicyFailure(DomainError.Transport.Unreachable) else failure
            }
        }
        if (confirmed != expected) return AccountConnectionResult.Failed(DomainError.Protocol.ServerIdentityChanged)
        if (confirmed != null) {
            KnownServers.shared.saw(baseUrl, confirmed, asked)
            if (KnownServers.isPlain(baseUrl)) routeScope?.askedOn = asked.name
        }
        val newKey = PLAYER_KEY.matches(request.password)
        val usesKey = newKey || storedApiKey(request.password) != null
        val extensionResponse = if (identityOnly && !usesKey) WireResponse(404, "", "") else request(
            client = client,
            baseUrl = baseUrl,
            endpoint = "getOpenSubsonicExtensions",
            endpointParameters = emptyMap(),
            credentials = null,
            formPost = false,
            allowLocalHttp = request.allowLocalHttp,
            traceRecorder = traceRecorder,
            routeScope = routeScope,
        )
        val extensionEnvelope = parseEnvelope(extensionResponse.body)
        if (usesKey) {
            if (extensionEnvelope?.status == "failed") {
                return AccountConnectionResult.Failed(mapEnvelopeError(extensionEnvelope, extensionResponse.logicalRequestUrl))
            }
            if (extensionResponse.statusCode !in 200..299 || extensionEnvelope?.status != "ok") {
                return AccountConnectionResult.Failed(statusWithoutEnvelope(extensionResponse.statusCode, extensionResponse.retryAfter))
            }
        }
        val extensionListUnavailable = extensionResponse.statusCode == 404 || extensionEnvelope == null
        val extensions = if (extensionEnvelope?.status == "ok") {
            extensionEnvelope.payload["openSubsonicExtensions"].toExtensionMapOrNull()
                ?: return AccountConnectionResult.Failed(DomainError.Protocol.MalformedEnvelope)
        } else {
            emptyMap()
        }
        val formPost = extensions["formPost"]?.contains(1) == true

        if (usesKey && 1 !in extensions["apiKeyAuthentication"].orEmpty()) {
            return AccountConnectionResult.Failed(DomainError.Auth.TokenAuthUnsupported)
        }
        if (usesKey) KnownServers.shared.noteFormPost(baseUrl, formPost)
        val credentials = if (newKey) request.copy(password = API_KEY_PREFIX + request.password) else request
        suspend fun ask(endpoint: String) = authenticatedRequest(client, baseUrl, endpoint, emptyMap(),
            credentials, formPost, traceRecorder, routeScope)

        val ping = ask("ping")
        if (identityOnly) {
            // Reconnect previously used the library transport. Keep its status-first busy and
            // gateway semantics so a maintenance page remains retryable instead of appearing
            // to be an unrelated server. A valid protocol error still has its protocol meaning.
            try {
                LibraryEndpointResponse(ping.statusCode, ping.body, ping.logicalRequestUrl,
                    retryAfter = ping.retryAfter).okPayload()
            } catch (failure: LibraryRequestFailure) {
                return AccountConnectionResult.Failed(failure.error)
            }
        }
        val pingEnvelope = parseEnvelope(ping.body)
            ?: return AccountConnectionResult.Failed(
                if (extensionListUnavailable) {
                    DomainError.Protocol.NotASubsonicServer
                } else {
                    DomainError.Protocol.MalformedEnvelope
                },
            )
        if (pingEnvelope.status != "ok") {
            return AccountConnectionResult.Failed(
                mapEnvelopeError(pingEnvelope, ping.logicalRequestUrl),
            )
        }
        val serverProtocolVersion = pingEnvelope.string("version")
            ?: return AccountConnectionResult.Failed(DomainError.Protocol.MalformedEnvelope)
        val protocolCompatible = AccountConnectionContract.isCompatibleVersion(
            AccountConnectionContract.protocolVersion,
            serverProtocolVersion,
        )
        if (!protocolCompatible) {
            return AccountConnectionResult.Failed(
                DomainError.Protocol.Incompatible(
                    clientVersion = AccountConnectionContract.protocolVersionLevel,
                    serverVersion = serverProtocolVersion.parseProtocolVersion(),
                ),
            )
        }
        if (
            !pingEnvelope.payload.hasOptionalBoolean("openSubsonic") ||
            !pingEnvelope.payload.hasOptionalString("type") ||
            !pingEnvelope.payload.hasOptionalString("serverVersion")
        ) {
            return AccountConnectionResult.Failed(DomainError.Protocol.MalformedEnvelope)
        }

        val effectiveExtensions = if (extensionListUnavailable) emptyMap() else extensions
        val serverType = pingEnvelope.string("type").orEmpty()
        // Dulcet advertises its public discovery document through its implementation identifier;
        // other implementations may advertise the explicit extension. Plain REST stays unchanged.
        val instanceId = confirmed ?: if (serverType.trim().lowercase() in DULCET_SERVER_TYPES ||
            1 in extensions["dulcetDiscovery"].orEmpty() || ServerIdentityPolicy.requiresDiscovery(expectedIdentity, serverType)
        ) discoverInstanceId(client, baseUrl, request.allowLocalHttp, routeScope) else ""
        songs?.rawIds?.forEach { rawId ->
            val song = authenticatedRequest(client, baseUrl, "getSong", mapOf("id" to rawId), credentials, formPost,
                traceRecorder, routeScope)
            songs.answers[rawId] = try {
                LibraryEndpointResponse(song.statusCode, song.body, song.logicalRequestUrl, retryAfter = song.retryAfter).okPayload()
                parseLookupSong(song.body, rawId)
                    ?: return AccountConnectionResult.Failed(DomainError.Protocol.MalformedEnvelope)
            } catch (failure: LibraryRequestFailure) {
                // "No such song" is an answer; anything else says nothing about the library.
                if (!failure.error.isNotFound()) return AccountConnectionResult.Failed(failure.error)
                null
            }
        }
        if (identityOnly) return AccountConnectionResult.Connected(ConnectedAccount(
            normalizedBaseUrl = baseUrl, allowsLocalHttp = request.allowLocalHttp,
            protocolVersion = serverProtocolVersion, openSubsonic = pingEnvelope.boolean("openSubsonic") ?: false,
            serverType = serverType, serverVersion = pingEnvelope.string("serverVersion").orEmpty(),
            capabilities = CapabilitySet(emptyMap(), UserPermissions(false, false, false, false, false), true),
            downloadRole = null,
            requests = traceRecorder.snapshot(), serverIdentity = ServerIdentityPolicy.identity(serverType, instanceId),
        ))

        val username = if (!usesKey) request.username else {
            val info = ask("tokenInfo")
            val envelope = parseEnvelope(info.body)
                ?: return AccountConnectionResult.Failed(DomainError.Protocol.MalformedEnvelope)
            if (envelope.status != "ok") return AccountConnectionResult.Failed(mapEnvelopeError(envelope, info.logicalRequestUrl))
            (envelope.payload["tokenInfo"] as? JsonObject)?.string("username")?.takeIf(String::isNotBlank)
                ?: return AccountConnectionResult.Failed(DomainError.Protocol.MalformedEnvelope)
        }
        val userResponse = authenticatedRequest(
            client = client,
            baseUrl = baseUrl,
            endpoint = "getUser",
            endpointParameters = mapOf("username" to username),
            credentials = credentials,
            formPost = formPost,
            traceRecorder = traceRecorder,
            routeScope = routeScope,
        )
        val userEnvelope = parseEnvelope(userResponse.body)
            ?: return AccountConnectionResult.Failed(DomainError.Protocol.MalformedEnvelope)
        if (userEnvelope.status != "ok") {
            return AccountConnectionResult.Failed(
                mapEnvelopeError(userEnvelope, userResponse.logicalRequestUrl),
            )
        }
        val user = userEnvelope.payload["user"] as? JsonObject
            ?: return AccountConnectionResult.Failed(DomainError.Protocol.MalformedEnvelope)
        if (
            !user.hasOptionalString("username") ||
            listOf("downloadRole", "playlistRole", "shareRole", "jukeboxRole", "adminRole")
                .any { !user.hasOptionalCompatibleRoleBoolean(it) }
        ) {
            return AccountConnectionResult.Failed(DomainError.Protocol.MalformedEnvelope)
        }

        return AccountConnectionResult.Connected(
            ConnectedAccount(
                normalizedBaseUrl = baseUrl,
                allowsLocalHttp = request.allowLocalHttp,
                protocolVersion = serverProtocolVersion,
                openSubsonic = pingEnvelope.boolean("openSubsonic") ?: false,
                serverType = serverType,
                serverIdentity = ServerIdentityPolicy.identity(serverType, instanceId),
                serverVersion = pingEnvelope.string("serverVersion").orEmpty(),
                capabilities = CapabilitySet(
                    extensions = effectiveExtensions,
                    permissions = UserPermissions(
                        download = user.downloadRole() ?: true,
                        playlist = user.compatibleRoleBoolean("playlistRole") ?: false,
                        share = user.compatibleRoleBoolean("shareRole") ?: false,
                        jukebox = user.compatibleRoleBoolean("jukeboxRole") ?: false,
                        admin = user.compatibleRoleBoolean("adminRole") ?: false,
                    ),
                    legacySubsonic = extensionListUnavailable,
                ),
                requests = traceRecorder.snapshot(),
                downloadRole = user.downloadRole(),
                canonicalUsername = user.string("username")?.takeIf { it.isNotBlank() } ?: username.takeIf { it != request.username },
                passwordPrefix = if (newKey) API_KEY_PREFIX else "",
            ),
        )
    }

    /** What a machine nobody knows yet says, 64 KB at most. */
    private suspend fun smallBody(response: HttpResponse): String {
        if ((response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) > 65_536) {
            throw RedirectPolicyFailure(DomainError.Protocol.TooLarge)
        }
        val bytes = ByteArray(65_537)
        var size = 0
        val channel = response.bodyAsChannel()
        while (true) {
            val count = channel.readAvailable(bytes, size, bytes.size - size)
            if (count < 0) break
            size += count
            if (size > 65_536) throw RedirectPolicyFailure(DomainError.Protocol.TooLarge)
        }
        return try { bytes.decodeToString(0, size, throwOnInvalidSequence = true) }
        catch (_: Exception) { throw RedirectPolicyFailure(DomainError.Protocol.MalformedEnvelope) }
    }

    /** Same-origin, unauthenticated, no redirects: discovery cannot forward credentials or trust
     * another host's lineage. TLS/local-network policy is the account connection's own policy. */
    private suspend fun discoverInstanceId(client: HttpClient, baseUrl: String, allowLocalHttp: Boolean,
        routeScope: SavedRouteScope? = null, firstContact: Boolean = false): String {
        val origin = "${baseUrl.trimEnd('/')}/.well-known/dulcet"
        val target = localHttpPolicy.targetFor(origin, allowLocalHttp)
        val body = client.prepareGet(target.url) {
            target.hostHeader?.let { header(HttpHeaders.Host, it) }
            // Everything else waits for this word.
            if (firstContact) timeout {
                connectTimeoutMillis = FIRST_CONTACT_TIMEOUT_MILLIS
                requestTimeoutMillis = FIRST_CONTACT_TIMEOUT_MILLIS
                socketTimeoutMillis = FIRST_CONTACT_TIMEOUT_MILLIS
            }
        }.execute { response ->
            if (response.status.value.let { it == 429 || it in 500..599 })
                throw RedirectPolicyFailure(readBusyStatus(response.status.value, response.headers[HttpHeaders.RetryAfter])
                    ?: statusWithoutEnvelope(response.status.value, response.headers[HttpHeaders.RetryAfter]))
            if (response.status.value != 200) throw RedirectPolicyFailure(DomainError.Protocol.MalformedEnvelope)
            smallBody(response)
        }
        routeScope?.checkCurrent()
        val document = try { Json.parseToJsonElement(body) as? JsonObject } catch (_: Exception) { null }
        val server = document?.get("server") as? JsonObject
        val instance = server?.get("instanceId") as? JsonPrimitive
        if (document?.get("standard") != JsonPrimitive("dulcet") || instance == null || !instance.isString ||
            instance.content.isBlank() || instance.content.length > 512 || instance.content.any { it.isISOControl() }
        ) throw RedirectPolicyFailure(DomainError.Protocol.MalformedEnvelope)
        return instance.content
    }

    private suspend fun authenticatedRequest(
        client: HttpClient,
        baseUrl: String,
        endpoint: String,
        endpointParameters: Map<String, String>,
        credentials: AccountConnectionRequest,
        formPost: Boolean,
        traceRecorder: RequestTraceRecorder,
        routeScope: SavedRouteScope? = null,
    ): WireResponse {
        DeviceKey.of(credentials.password)?.let { key ->
            return request(client, baseUrl, endpoint, endpointParameters, null, formPost, credentials.allowLocalHttp, traceRecorder,
                routeScope, key.authorization)
        }
        return request(
            client = client,
            baseUrl = baseUrl,
            endpoint = endpoint,
            endpointParameters = endpointParameters,
            credentials = restAuthentication(credentials.username, credentials.password, saltSource ?: AccountConnectionContract.secureSaltSource()),
            formPost = formPost,
            allowLocalHttp = credentials.allowLocalHttp,
            traceRecorder = traceRecorder,
            routeScope = routeScope,
        )
    }

    private suspend fun request(
        client: HttpClient,
        baseUrl: String,
        endpoint: String,
        endpointParameters: Map<String, String>,
        credentials: Map<String, String>?,
        formPost: Boolean,
        allowLocalHttp: Boolean,
        traceRecorder: RequestTraceRecorder,
        routeScope: SavedRouteScope? = null,
        authorization: String? = null,
    ): WireResponse {
        val endpointUrl = "$baseUrl/rest/$endpoint.view"
        val commonParameters = linkedMapOf(
            "v" to AccountConnectionContract.protocolVersion,
            "c" to CLIENT_NAME,
            "f" to "json",
        )
        commonParameters.putAll(endpointParameters)
        val authentication = credentials.orEmpty()
        val useForm = (credentials != null || authorization != null) && formPost
        var currentUrl = endpointUrl
        var queryParameters = Parameters.build {
            if (!useForm) {
                commonParameters.forEach { (key, value) -> append(key, value) }
                authentication.forEach { (key, value) -> append(key, value) }
            }
        }
        var formParameters = Parameters.build {
            if (useForm) {
                commonParameters.forEach { (key, value) -> append(key, value) }
                authentication.forEach { (key, value) -> append(key, value) }
            }
        }
        var followedRedirects = 0
        while (true) {
            val response = logSink.accountPhase("$endpoint.send") {
                sendRequest(
                    client = client,
                    url = currentUrl,
                    queryParameters = queryParameters,
                    formParameters = formParameters,
                    useForm = useForm,
                    allowLocalHttp = allowLocalHttp,
                    authorization = authorization,
                    askedOn = routeScope?.askedOn,
                )
            }
            routeScope?.checkCurrent()
            if (response.status.value == 407) {
                logSink.accountPhase("$endpoint.body") { response.bodyAsText() }
                throw UnsupportedAuthenticationChallengeFailure()
            }
            if (response.status.value !in REDIRECT_STATUS_CODES) {
                val status = response.status.value
                val body = logSink.accountPhase("$endpoint.body") { response.bodyAsText() }
                val retryAfter = response.headers[HttpHeaders.RetryAfter]
                readBusyStatus(status, retryAfter, body)?.let { throw RedirectPolicyFailure(it) }
                if (status.isGatewayStatus && parseEnvelope(body) == null)
                    throw RedirectPolicyFailure(DomainError.Server.HttpStatus(status))
                return WireResponse(
                    statusCode = status,
                    body = body,
                    logicalRequestUrl = traceRecorder.latestRedactedUrl(),
                    retryAfter = retryAfter,
                )
            }

            val location = response.headers[HttpHeaders.Location]
                ?: return WireResponse(
                    statusCode = response.status.value,
                    body = logSink.accountPhase("$endpoint.body") { response.bodyAsText() },
                    logicalRequestUrl = traceRecorder.latestRedactedUrl(),
                )
            logSink.accountPhase("$endpoint.body") { response.bodyAsText() }
            if (routeScope?.lease != null) {
                if (endpoint == "getOpenSubsonicExtensions") {
                    throw RedirectPolicyFailure(DomainError.Security.ResourceOutsideRoute)
                }
                routeScope.checkResource(location)
            }
            val nextUrl = resolveRedirectUrl(currentUrl, location)
                ?: throw RedirectPolicyFailure(
                    DomainError.Security.RedirectRejected(
                        RedirectRejectionReason.InvalidLocation,
                        SuppressedRedirectUrl,
                    ),
                )
            if (logSink.accountPhase("redirect-policy") {
                    localHttpPolicy.leavesLocalNetwork(currentUrl, nextUrl)
                }) {
                throw RedirectPolicyFailure(
                    DomainError.Auth.CrossOriginRedirectRejected(
                        targetHost = nextUrl.redirectTargetHost(),
                        redactedUrl = SuppressedRedirectUrl,
                    ),
                )
            }
            when (
                val decision = AccountConnectionContract.redirectDecision(
                    currentUrl = currentUrl,
                    targetUrl = nextUrl,
                    redirectsAlreadyFollowed = followedRedirects,
                )
            ) {
                RedirectPolicyDecision.PreserveCredentials -> Unit
                is RedirectPolicyDecision.Reject -> {
                    val error = if (decision.reason == RedirectRejectionReason.CrossOrigin) {
                        DomainError.Auth.CrossOriginRedirectRejected(
                            targetHost = nextUrl.redirectTargetHost(),
                            redactedUrl = SuppressedRedirectUrl,
                        )
                    } else {
                        DomainError.Security.RedirectRejected(
                            decision.reason,
                            SuppressedRedirectUrl,
                        )
                    }
                    throw RedirectPolicyFailure(error)
                }
            }
            currentUrl = nextUrl.withoutQuery()
            followedRedirects += 1
        }
    }

    private suspend fun sendRequest(
        client: HttpClient,
        url: String,
        queryParameters: Parameters,
        formParameters: Parameters,
        useForm: Boolean,
        allowLocalHttp: Boolean,
        authorization: String?,
        askedOn: Long?,
    ): HttpResponse {
        val target = logSink.accountPhase("local-http-policy") {
            localHttpPolicy.targetFor(url, allowLocalHttp)
        }
        return if (useForm) {
            client.submitForm(
                url = target.url,
                formParameters = formParameters,
                encodeInQuery = false,
            ) {
                askedOn?.let { attributes.put(ASKED_ON_ATTRIBUTE, it) }
                target.hostHeader?.let { header(HttpHeaders.Host, it) }
                authorization?.let { header(HttpHeaders.Authorization, it) }
                queryParameters.entries().forEach { (key, values) ->
                    values.forEach { value -> parameter(key, value) }
                }
            }
        } else {
            client.get(target.url) {
                askedOn?.let { attributes.put(ASKED_ON_ATTRIBUTE, it) }
                target.hostHeader?.let { header(HttpHeaders.Host, it) }
                authorization?.let { header(HttpHeaders.Authorization, it) }
                queryParameters.entries().forEach { (key, values) ->
                    values.forEach { value -> parameter(key, value) }
                }
            }
        }
    }

    private fun mapEnvelopeError(envelope: SubsonicEnvelope, requestUrl: String): DomainError {
        val error = envelope.payload["error"] as? JsonObject
        val code = error?.int("code") ?: -1
        val message = error?.string("message").orEmpty()
        return when (code) {
            30 -> DomainError.Protocol.Incompatible(
                clientVersion = AccountConnectionContract.protocolVersionLevel,
                serverVersion = envelope.string("version")?.parseProtocolVersion(),
            )
            else -> AccountConnectionContract.mapSubsonicError(code, message, requestUrl, error?.string("reason"))
        }
    }

    private data class WireResponse(
        val statusCode: Int,
        val body: String,
        val logicalRequestUrl: String,
        val retryAfter: String? = null,
    )

    private companion object {
        const val CLIENT_NAME = "Dulcet"
        const val ACCOUNT_REQUEST_TIMEOUT_MILLIS = 30_000L
        const val FIRST_CONTACT_TIMEOUT_MILLIS = 10_000L
        const val PLAIN_QUESTION_TIMEOUT_MILLIS = 5_000L
        val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    }
}

private class UnsupportedAuthenticationChallengeFailure : Exception()

internal fun mapAccountConnectionFailure(failure: Throwable): DomainError = when {
    failure is HttpRequestTimeoutException ||
        failure is ConnectTimeoutException ||
        failure is SocketTimeoutException -> DomainError.Transport.Timeout
    else -> tlsTrustFailureOrNull(failure)?.let {
        DomainError.Security.TlsUntrusted(it)
    } ?: DomainError.Transport.Unreachable
}

internal class RequestTracePluginConfig {
    lateinit var observe: (HttpRequestBuilder, OutgoingContent) -> Unit
}

/** The network on which the address said who it is. An engine that can compares it once more when the connection stands. */
internal val ASKED_ON_ATTRIBUTE = AttributeKey<Long>("dulcet.askedOn")

internal expect fun createAccountHttpClient(
    transport: AccountClientTransport,
    strictMediaFraming: Boolean = false,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient

internal data class AccountForwardProxy(
    val host: String,
    val port: Int,
)

internal sealed interface AccountClientTransport {
    val challengeTracker: UnsupportedAuthenticationChallengeTracker
    val diagnostics: AccountConnectionDiagnostics?

    class Default(
        override val diagnostics: AccountConnectionDiagnostics? = null,
        override val challengeTracker: UnsupportedAuthenticationChallengeTracker =
            UnsupportedAuthenticationChallengeTracker(),
    ) : AccountClientTransport

    data class ForwardProxy(
        val proxy: AccountForwardProxy,
        override val diagnostics: AccountConnectionDiagnostics? = null,
        override val challengeTracker: UnsupportedAuthenticationChallengeTracker =
            UnsupportedAuthenticationChallengeTracker(),
    ) : AccountClientTransport
}

internal val RequestTracePlugin = createClientPlugin("DulcetRequestTrace", ::RequestTracePluginConfig) {
    val observe = pluginConfig.observe
    on(SendingRequest) { request, content -> observe(request, content) }
}

internal class RequestTraceRecorder(
    private val logSink: LogSink?,
    private val operationName: String = "account.connect",
) {
    private val traces = mutableListOf<RequestTrace>()

    fun clear() {
        traces.clear()
    }

    fun observe(request: HttpRequestBuilder, content: OutgoingContent) {
        val query = request.url.parameters
        val form = (content as? FormDataContent)?.formData ?: Parameters.Empty
        val queryAuthenticationParameters = authenticationParameters(
            username = query["u"],
            saltedToken = query["t"],
            salt = query["s"],
            legacyPassword = query["p"],
            apiKey = query["apiKey"],
        )
        val formAuthenticationParameters = authenticationParameters(
            username = form["u"],
            saltedToken = form["t"],
            salt = form["s"],
            legacyPassword = form["p"],
            apiKey = form["apiKey"],
        )
        val channels = buildSet {
            request.headers.names().forEach { name ->
                add(RequestChannel(RequestChannelLocation.Header, name.lowercase()))
            }
            query.names().forEach { name ->
                add(RequestChannel(RequestChannelLocation.Query, name.lowercase()))
            }
            form.names().forEach { name ->
                add(RequestChannel(RequestChannelLocation.FormBody, name.lowercase()))
            }
        }
        val authenticationLocation = when {
            queryAuthenticationParameters.isNotEmpty() -> AuthenticationLocation.Query
            formAuthenticationParameters.isNotEmpty() -> AuthenticationLocation.FormBody
            HttpHeaders.Authorization in request.headers -> AuthenticationLocation.Header
            else -> AuthenticationLocation.None
        }
        val salt = query["s"] ?: form["s"]
        val trace = RequestTrace.observed(
            endpoint = request.url.encodedPath.substringAfterLast('/').removeSuffix(".view"),
            method = request.method.value,
            redactedUrl = Redactor.redactUrl(request.url.buildString()),
            authenticationLocation = authenticationLocation,
            queryAuthenticationParameters = queryAuthenticationParameters,
            formAuthenticationParameters = formAuthenticationParameters,
            channels = channels,
            requestedProtocolVersion = query["v"] ?: form["v"],
            saltFingerprint = salt?.let { md5Hex("salt:$it") },
        )
        traces += trace
        logSink?.write(
            "$operationName endpoint=${trace.endpoint} method=${trace.method} url=${trace.redactedUrl}",
        )
    }

    fun latestRedactedUrl(): String = traces.lastOrNull()?.redactedUrl
        ?: error("Ktor send boundary did not observe the completed request")

    fun latestTrace(): RequestTrace = traces.lastOrNull()
        ?: error("Ktor send boundary did not observe the completed request")

    fun snapshot(): List<RequestTrace> = traces.toList()
}

private val SALT_PATTERN = Regex("[0-9a-f]{32}")

// The password slot stays a string. Older clients salt the whole marked value and fail sign-in.
private const val API_KEY_PREFIX = "dulcet_api_key:"

private val PLAYER_KEY = Regex("nds_[a-zA-Z0-9]{22}")

internal fun storedApiKey(password: String): String? =
    password.takeIf { it.startsWith(API_KEY_PREFIX) }?.removePrefix(API_KEY_PREFIX)?.takeIf(PLAYER_KEY::matches)

internal fun restAuthentication(username: String, password: String, source: SaltSource): Map<String, String> {
    storedApiKey(password)?.let { return mapOf("apiKey" to it) }
    val salt = source.nextSalt()
    require(SALT_PATTERN.matches(salt)) { "SaltSource must return exactly 16 bytes as lowercase hex" }
    return linkedMapOf("u" to username, "t" to AccountConnectionContract.saltedToken(password, salt), "s" to salt)
}

private fun authenticationParameters(
    username: String?,
    saltedToken: String?,
    salt: String?,
    legacyPassword: String?,
    apiKey: String?,
): Set<AuthenticationParameter> = buildSet {
    if (username != null) add(AuthenticationParameter.Username)
    if (saltedToken != null) add(AuthenticationParameter.SaltedToken)
    if (salt != null) add(AuthenticationParameter.Salt)
    if (legacyPassword != null) add(AuthenticationParameter.LegacyPassword)
    if (apiKey != null) add(AuthenticationParameter.ApiKey)
}

private class RedirectPolicyFailure(val error: DomainError) : Exception()

internal fun resolveRedirectUrl(currentUrl: String, location: String): String? = try {
    URLBuilder().apply {
        takeFrom(currentUrl)
        parameters.clear()
        fragment = ""
        takeFrom(location)
        parameters.clear()
        fragment = ""
    }.buildString()
} catch (_: IllegalArgumentException) {
    null
}

internal fun String.withoutQuery(): String = URLBuilder().apply {
    takeFrom(this@withoutQuery)
    parameters.clear()
    fragment = ""
}.buildString()

internal fun String.redirectTargetHost(): RedirectTargetHost {
    val canonical = Url(this).host.canonicalRedirectHost()
    check(canonical is CanonicalRedirectHost.Canonical) {
        "Cross-origin decisions require a canonical target host"
    }
    return RedirectTargetHost(canonical.value)
}

private fun Url.normalizedRedirectPort(): Int? = when {
    protocol.name == "http" && port == 80 -> null
    protocol.name == "https" && port == 443 -> null
    else -> port
}

internal sealed interface CanonicalRedirectHost {
    data class Canonical(val value: String) : CanonicalRedirectHost
    data object UnsupportedInternationalizedHost : CanonicalRedirectHost
    data object Invalid : CanonicalRedirectHost
}

internal fun String.canonicalRedirectHost(): CanonicalRedirectHost {
    val decoded = decodePercentEncodedAsciiRegName()
        ?: return CanonicalRedirectHost.Invalid
    if (decoded.any { it.code > 0x7f }) {
        return CanonicalRedirectHost.UnsupportedInternationalizedHost
    }

    val bracketedIpv6 = decoded.startsWith('[') && decoded.endsWith(']')
    val unbracketed = if (bracketedIpv6) decoded.substring(1, decoded.lastIndex) else decoded
    if (bracketedIpv6 || ':' in unbracketed) {
        val zoneDelimiter = unbracketed.indexOf('%')
        val address = if (zoneDelimiter >= 0) unbracketed.substring(0, zoneDelimiter) else unbracketed
        val zone = if (zoneDelimiter >= 0) {
            unbracketed.substring(zoneDelimiter + 1)
                .takeIf { it.isValidIpv6ZoneIdentifier() }
                ?: return CanonicalRedirectHost.Invalid
        } else {
            null
        }
        val groups = address.parseIpv6Groups() ?: return CanonicalRedirectHost.Invalid
        val canonicalAddress = groups.joinToString(":") {
            it.toString(16).padStart(4, '0')
        }
        val canonicalZone = zone?.let { "%$it" }.orEmpty()
        return CanonicalRedirectHost.Canonical("[$canonicalAddress$canonicalZone]")
    }

    val withoutRootMarker = decoded.removeSuffix(".")
    if (withoutRootMarker.isEmpty() || !withoutRootMarker.isValidUrlRegName()) {
        return CanonicalRedirectHost.Invalid
    }
    return CanonicalRedirectHost.Canonical(withoutRootMarker.lowercaseAscii())
}

private fun String.parseIpv6Groups(): List<Int>? {
    val compressionIndex = indexOf("::")
    if (compressionIndex >= 0 && indexOf("::", compressionIndex + 2) >= 0) return null

    if (compressionIndex < 0) {
        val groups = parseIpv6GroupSequence(allowEmbeddedIpv4 = true) ?: return null
        return groups.takeIf { it.size == 8 }
    }

    val left = substring(0, compressionIndex)
        .parseIpv6GroupSequence(allowEmbeddedIpv4 = false)
        ?: return null
    val right = substring(compressionIndex + 2)
        .parseIpv6GroupSequence(allowEmbeddedIpv4 = true)
        ?: return null
    val omittedGroupCount = 8 - left.size - right.size
    if (omittedGroupCount < 1) return null
    return left + List(omittedGroupCount) { 0 } + right
}

private fun String.parseIpv6GroupSequence(allowEmbeddedIpv4: Boolean): List<Int>? {
    if (isEmpty()) return emptyList()
    val parts = split(':')
    if (parts.any(String::isEmpty)) return null
    return buildList {
        parts.forEachIndexed { index, part ->
            if ('.' in part) {
                if (!allowEmbeddedIpv4 || index != parts.lastIndex) return null
                val octets = part.parseIpv4() ?: return null
                add(octets[0] shl 8 or octets[1])
                add(octets[2] shl 8 or octets[3])
            } else {
                if (part.length !in 1..4 || part.any { !it.isAsciiHexDigit() }) return null
                add(part.toInt(16))
            }
        }
    }
}

private fun String.lowercaseAscii(): String = buildString(length) {
    this@lowercaseAscii.forEach { character ->
        append(
            if (character in 'A'..'Z') {
                (character.code + ('a'.code - 'A'.code)).toChar()
            } else {
                character
            },
        )
    }
}

/** Stable protocol functions shared by transport, tests, and future account refreshes. */
public object AccountConnectionContract {
    public const val protocolVersion: String = "1.16.1"
    public val protocolVersionLevel: ProtocolVersionLevel = ProtocolVersionLevel(1, 16)

    public fun secureSaltSource(): SaltSource = SecureSaltSource

    public fun saltedToken(password: String, salt: String): String =
        md5Hex(password + salt)

    public fun isCompatibleVersion(clientVersion: String, serverVersion: String): Boolean {
        val client = clientVersion.parseProtocolVersion() ?: return false
        val server = serverVersion.parseProtocolVersion() ?: return false
        return client.major == server.major && client.minor <= server.minor
    }

    public fun redirectDecision(
        currentUrl: String,
        targetUrl: String,
        redirectsAlreadyFollowed: Int,
    ): RedirectPolicyDecision {
        if (redirectsAlreadyFollowed >= MAX_REDIRECTS) {
            return RedirectPolicyDecision.Reject(RedirectRejectionReason.TooManyRedirects)
        }
        val current = try {
            Url(currentUrl)
        } catch (_: IllegalArgumentException) {
            return RedirectPolicyDecision.Reject(RedirectRejectionReason.InvalidLocation)
        }
        val target = try {
            Url(targetUrl)
        } catch (_: IllegalArgumentException) {
            return RedirectPolicyDecision.Reject(RedirectRejectionReason.InvalidLocation)
        }
        if (current.protocol.name == "https" && target.protocol.name == "http") {
            return RedirectPolicyDecision.Reject(RedirectRejectionReason.HttpsDowngrade)
        }
        val currentHost = current.host.canonicalRedirectHost()
        val targetHost = target.host.canonicalRedirectHost()
        if (
            currentHost is CanonicalRedirectHost.UnsupportedInternationalizedHost ||
            targetHost is CanonicalRedirectHost.UnsupportedInternationalizedHost
        ) {
            return RedirectPolicyDecision.Reject(
                RedirectRejectionReason.UnsupportedInternationalizedHost,
            )
        }
        if (
            currentHost !is CanonicalRedirectHost.Canonical ||
            targetHost !is CanonicalRedirectHost.Canonical
        ) {
            return RedirectPolicyDecision.Reject(RedirectRejectionReason.InvalidLocation)
        }
        val sameAuthority = currentHost.value == targetHost.value &&
            current.normalizedRedirectPort() == target.normalizedRedirectPort()
        val sameOrigin = current.protocol == target.protocol && sameAuthority
        val sameAuthorityUpgrade = current.protocol.name == "http" &&
            target.protocol.name == "https" &&
            sameAuthority
        return if (sameOrigin || sameAuthorityUpgrade) {
            RedirectPolicyDecision.PreserveCredentials
        } else {
            RedirectPolicyDecision.Reject(RedirectRejectionReason.CrossOrigin)
        }
    }

    public fun mapSubsonicError(
        code: Int,
        message: String,
        requestUrl: String,
        reason: String? = null,
    ): DomainError {
        // These attacker-controlled values are accepted at the mapping boundary only. They are
        // intentionally not retained by any DomainError subtype.
        return when (code) {
            40 -> DomainError.Auth.InvalidCredentials
            // A device's own key that is no good (docs/dulcet-api, "A key for each device").
            44 -> if (reason == "device-removed") DomainError.Auth.DeviceRemoved else DomainError.Auth.InvalidCredentials
            41 -> DomainError.Auth.TokenAuthUnsupported
            50 -> DomainError.Auth.Forbidden
            in KNOWN_SUBSONIC_ERROR_CODES -> DomainError.Server.Known(code)
            else -> DomainError.Server.Unknown(code)
        }
    }

    public fun isPermittedLocalHttpAddress(address: String): Boolean =
        address.isPermittedLocalHttpAddress()

    private const val MAX_REDIRECTS = 5
    private val KNOWN_SUBSONIC_ERROR_CODES = setOf(0, 10, 20, 30, 40, 41, 50, 60, 70)
}

/** The only URL representation allowed into logs. Domain errors retain no URL content. */
public object Redactor {
    public fun redactUrl(url: String): String {
        val schemeDelimiter = url.indexOf("://")
        if (schemeDelimiter <= 0) return UNRENDERABLE_URL
        val authorityStart = schemeDelimiter + 3
        val authorityEnd = url.indexOfFirstFrom(authorityStart) { character ->
            character == '/' || character == '?' || character == '#'
        }.let { if (it < 0) url.length else it }
        if (authorityEnd == authorityStart) return UNRENDERABLE_URL
        val authority = url.substring(authorityStart, authorityEnd)
        if (!authority.isStructurallyValidUrlAuthority()) return UNRENDERABLE_URL
        val parsed = try {
            Url(url)
        } catch (_: Exception) {
            return UNRENDERABLE_URL
        }
        if (parsed.protocol.name.isBlank() || parsed.host.isBlank()) return UNRENDERABLE_URL
        val renderedHost = if (':' in parsed.host) "[${parsed.host}]" else parsed.host
        val queryMarker = if ('?' in url.substringBefore('#')) "?<redacted>" else ""
        return "${parsed.protocol.name}://$renderedHost:${parsed.port}${parsed.encodedPath}$queryMarker"
    }

    private const val UNRENDERABLE_URL = "<unrenderable-url>"
}

private fun String.isStructurallyValidUrlAuthority(): Boolean {
    if (
        isBlank() || any { it.isWhitespace() || it.isISOControl() } ||
        '@' in this || '\\' in this
    ) {
        return false
    }
    if (startsWith('[')) {
        val closingBracket = indexOf(']')
        if (closingBracket <= 1 || indexOf('[', startIndex = 1) >= 0) return false
        if (indexOf(']', startIndex = closingBracket + 1) >= 0) return false
        val literal = substring(1, closingBracket)
        val address = literal.substringBefore('%').lowercase()
        if (!address.isValidIpv6Literal()) return false
        if ('%' in literal && !literal.substringAfter('%').isValidRawIpv6ZoneSuffix()) return false
        val suffix = substring(closingBracket + 1)
        return suffix.isEmpty() || suffix.isValidExplicitUrlPort()
    }
    if ('[' in this || ']' in this || count { it == ':' } > 1) return false
    val host = substringBefore(':')
    if (host.isBlank()) return false
    if (!host.isValidUrlRegName()) return false
    if ('.' in host && host.all { it == '.' || it in '0'..'9' } && host.parseIpv4() == null) {
        return false
    }
    val suffix = removePrefix(host)
    return suffix.isEmpty() || suffix.isValidExplicitUrlPort()
}

private fun String.isStructurallyValidInternationalizedHostAuthority(): Boolean {
    if (
        isBlank() || any { it.isWhitespace() || it.isISOControl() } ||
        '@' in this || '\\' in this || startsWith('[') || '[' in this || ']' in this ||
        count { it == ':' } > 1
    ) {
        return false
    }
    val host = substringBefore(':')
    if (host.isBlank()) return false
    val decodedHost = host.decodePercentEncodedAsciiRegName() ?: return false
    if (decodedHost.none { it.code > 0x7f }) return false
    if (!decodedHost.isValidUrlRegName(allowNonAscii = true)) return false
    val suffix = removePrefix(host)
    return suffix.isEmpty() || suffix.isValidExplicitUrlPort()
}

private fun String.decodePercentEncodedAsciiRegName(): String? {
    if (any { it.code > 0x7f }) return this
    val bytes = ByteArray(length)
    var byteCount = 0
    var index = 0
    while (index < length) {
        val character = this[index]
        if (character == '%') {
            if (
                index + 2 >= length ||
                !this[index + 1].isAsciiHexDigit() ||
                !this[index + 2].isAsciiHexDigit()
            ) {
                return null
            }
            bytes[byteCount] = (
                this[index + 1].asciiHexValue() * 16 + this[index + 2].asciiHexValue()
                ).toByte()
            byteCount += 1
            index += 3
        } else {
            bytes[byteCount] = character.code.toByte()
            byteCount += 1
            index += 1
        }
    }
    return try {
        bytes.decodeToString(endIndex = byteCount, throwOnInvalidSequence = true)
    } catch (_: Exception) {
        null
    }
}

private fun String.isValidRawIpv6ZoneSuffix(): Boolean =
    (if (startsWith("25")) drop(2) else this).isValidIpv6ZoneIdentifier()

private fun String.isValidIpv6ZoneIdentifier(): Boolean {
    if (isEmpty()) return false
    var index = 0
    while (index < length) {
        val character = this[index]
        when {
            character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' ||
                character in "-._~" -> index += 1

            character == '%' -> {
                if (
                    index + 2 >= length ||
                    !this[index + 1].isAsciiHexDigit() ||
                    !this[index + 2].isAsciiHexDigit()
                ) {
                    return false
                }
                if (substring(index + 1, index + 3).equals("25", ignoreCase = true)) {
                    return false
                }
                index += 3
            }

            else -> return false
        }
    }
    return true
}

private fun String.isValidUrlRegName(allowNonAscii: Boolean = false): Boolean {
    var index = 0
    while (index < length) {
        val character = this[index]
        when {
            character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' ||
                character in "-._~!$&'()*+,;=" -> index += 1

            allowNonAscii && character.code > 0x7f -> index += 1

            character == '%' -> {
                if (
                    index + 2 >= length ||
                    !this[index + 1].isAsciiHexDigit() ||
                    !this[index + 2].isAsciiHexDigit()
                ) {
                    return false
                }
                index += 3
            }

            else -> return false
        }
    }
    return true
}

private fun Char.isAsciiHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private fun Char.asciiHexValue(): Int = when (this) {
    in '0'..'9' -> code - '0'.code
    in 'a'..'f' -> code - 'a'.code + 10
    else -> code - 'A'.code + 10
}

private fun String.isValidExplicitUrlPort(): Boolean {
    if (!startsWith(':')) return false
    val digits = drop(1)
    if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return false
    val port = digits.toIntOrNull() ?: return false
    return port in 0..65_535
}

private inline fun String.indexOfFirstFrom(startIndex: Int, predicate: (Char) -> Boolean): Int {
    for (index in startIndex until length) {
        if (predicate(this[index])) return index
    }
    return -1
}

private object SecureSaltSource : SaltSource {
    override fun nextSalt(): String = secureRandomBytes(16).toLowerHex()
}

internal sealed interface NormalizedServerUrl {
    data class Valid(val candidates: List<String>) : NormalizedServerUrl
    data class Invalid(val error: DomainError) : NormalizedServerUrl
}

/** Legacy secure records can contain the originally submitted address rather than its reached
 * base URL. Compare its parser candidates only after the caller authenticated the saved user. */
internal fun savedServerEndpointMatches(savedInput: String, connectedUrl: String): Boolean =
    (normalizeServerUrl(savedInput, allowLocalHttp = true) as? NormalizedServerUrl.Valid)
        ?.candidates?.any { MediaBindingIdentity.sameEndpoint(it, connectedUrl) } == true

internal fun normalizeServerUrl(input: String, allowLocalHttp: Boolean): NormalizedServerUrl {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) {
        return NormalizedServerUrl.Invalid(
            DomainError.Input.InvalidServerUrl(InvalidServerUrlReason.Empty),
        )
    }
    val suppliedScheme = SCHEME_PATTERN.containsMatchIn(trimmed)
    val withScheme = if (suppliedScheme) trimmed else "https://$trimmed"
    val match = URL_PATTERN.matchEntire(withScheme)
        ?: return NormalizedServerUrl.Invalid(
            DomainError.Input.InvalidServerUrl(
                InvalidServerUrlReason.MalformedHost,
            ),
        )
    val scheme = match.groupValues[1].lowercase()
    if (scheme != "https" && scheme != "http") {
        return NormalizedServerUrl.Invalid(
            DomainError.Input.InvalidServerUrl(
                InvalidServerUrlReason.UnsupportedScheme,
            ),
        )
    }
    val authority = match.groupValues[2]
    if ('@' in authority) {
        return NormalizedServerUrl.Invalid(
            DomainError.Input.InvalidServerUrl(
                InvalidServerUrlReason.EmbeddedUserInfo,
            ),
        )
    }
    if (authority.isStructurallyValidInternationalizedHostAuthority()) {
        return NormalizedServerUrl.Invalid(
            DomainError.Input.InvalidServerUrl(
                InvalidServerUrlReason.UnsupportedInternationalizedHost,
            ),
        )
    }
    if (!authority.isStructurallyValidUrlAuthority()) {
        return NormalizedServerUrl.Invalid(
            DomainError.Input.InvalidServerUrl(InvalidServerUrlReason.MalformedHost),
        )
    }
    val parsed = try {
        Url(withScheme)
    } catch (_: Exception) {
        return NormalizedServerUrl.Invalid(
            DomainError.Input.InvalidServerUrl(InvalidServerUrlReason.MalformedHost),
        )
    }
    if (parsed.host.isBlank()) {
        return NormalizedServerUrl.Invalid(
            DomainError.Input.InvalidServerUrl(InvalidServerUrlReason.MalformedHost),
        )
    }
    if (scheme == "http" && !allowLocalHttp) {
        return NormalizedServerUrl.Invalid(DomainError.Security.LocalExceptionViolated)
    }

    var path = match.groupValues[3].substringBefore('?').substringBefore('#').trimEnd('/')
    if (path.substringAfterLast('/').endsWith(".view", ignoreCase = true)) {
        path = path.substringBeforeLast('/', missingDelimiterValue = "")
    }
    path = path.trimEnd('/')
    if (path.endsWith("/rest", ignoreCase = true)) {
        path = path.dropLast(5).trimEnd('/')
    }
    val secureBaseUrl = "$scheme://$authority$path"
    val candidates = if (!suppliedScheme && allowLocalHttp) {
        listOf(secureBaseUrl, "http://$authority$path")
    } else {
        listOf(secureBaseUrl)
    }
    return NormalizedServerUrl.Valid(candidates)
}

private fun String.parseProtocolVersion(): ProtocolVersionLevel? {
    val parts = split('.')
    if (parts.size < 2) return null
    return ProtocolVersionLevel(
        major = parts[0].toIntOrNull() ?: return null,
        minor = parts[1].toIntOrNull() ?: return null,
    )
}

private data class SubsonicEnvelope(
    val status: String,
    val payload: JsonObject,
) {
    fun string(name: String): String? = payload.string(name)
    fun boolean(name: String): Boolean? = payload.boolean(name)
}

private val ENVELOPE_JSON = Json { ignoreUnknownKeys = true }

private fun parseEnvelope(body: String): SubsonicEnvelope? {
    return try {
        val root = ENVELOPE_JSON.parseToJsonElement(body) as? JsonObject ?: return null
        val payload = root["subsonic-response"] as? JsonObject ?: return null
        SubsonicEnvelope(payload.string("status") ?: return null, payload)
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun JsonElement?.toExtensionMapOrNull(): Map<String, Set<Int>>? {
    val list = this as? JsonArray ?: return null
    val result = mutableMapOf<String, Set<Int>>()
    list.forEach { element ->
        val extension = element as? JsonObject ?: return null
        val name = extension.string("name")?.takeIf(String::isNotBlank) ?: return null
        val versionElements = extension["versions"] as? JsonArray ?: return null
        val versions = mutableSetOf<Int>()
        versionElements.forEach { versionElement ->
            val version = (versionElement as? JsonPrimitive)
                ?.takeUnless { it.isString }
                ?.intOrNull
                ?: return null
            versions += version
        }
        if (result.put(name, versions) != null) return null
    }
    return result
}

private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.boolean(name: String): Boolean? =
    (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

internal fun JsonObject.downloadRole(): Boolean? = compatibleRoleBoolean("downloadRole")

internal fun downloadRole(status: Int, body: String): Boolean? {
    if (status !in 200..299) return null
    val envelope = parseLibraryEnvelope(body)?.takeIf { it.status == "ok" } ?: return null
    return (envelope.payload["user"] as? JsonObject)?.downloadRole()
}

private fun JsonObject.compatibleRoleBoolean(name: String): Boolean? {
    val value = get(name) as? JsonPrimitive ?: return null
    if (!value.isString) return value.booleanOrNull
    return when {
        value.content.equals("true", ignoreCase = true) -> true
        value.content.equals("false", ignoreCase = true) -> false
        else -> null
    }
}

private fun JsonObject.hasOptionalString(name: String): Boolean =
    name !in this || string(name) != null

private fun JsonObject.hasOptionalBoolean(name: String): Boolean =
    name !in this || boolean(name) != null

private fun JsonObject.hasOptionalCompatibleRoleBoolean(name: String): Boolean =
    name !in this || compatibleRoleBoolean(name) != null

private fun JsonObject.int(name: String): Int? =
    (get(name) as? JsonPrimitive)?.intOrNull

private val SCHEME_PATTERN = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
private val URL_PATTERN = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#]+)([/?#].*)?$")
