package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Opaque server identity scoped to the locally-created provider instance. */
public data class ProviderItemId(
    val providerInstanceId: String,
    val rawId: String,
) {
    init {
        require(providerInstanceId.isNotBlank())
        require(rawId.isNotBlank())
    }
}

public enum class CreditRole {
    Artist,
    AlbumArtist,
}

public data class Credit(
    val role: CreditRole,
    val name: String,
    val id: ProviderItemId?,
)

internal data class LibraryMusicFolder(
    val id: ProviderItemId,
    val name: String,
)

internal data class LibraryArtist(
    val id: ProviderItemId,
    val name: String,
    val mediaSourceId: String?,
)

internal data class LibraryTrack(
    val id: ProviderItemId,
    val title: String,
    val credits: List<Credit>,
    val albumTitle: String?,
    val discNumber: Int?,
    val trackNumber: Int?,
    val duration: Duration,
    val sourceContainer: AudioContainer?,
    val mediaSourceId: String?,
    val artworkKey: String?,
    /** The track's album, when the server named it. */
    val albumRawId: String? = null,
    val atmos: Boolean = false,
    val trackGainDb: Double? = null,
    val trackPeak: Double? = null,
    /** The streaming service that plays it, for a song the server does not have (`dulcetService`). */
    val service: String? = null,
    /** Its recording code; what a request for the song names. */
    val isrc: String? = null,
    val mayPreload: Boolean = false,
)

/**
 * [trackCount] is the count the server declares for the album and is independent of [tracks]:
 * the album grid draws it before any track list has been read. [tracksLoaded] is the only thing
 * that separates "this album genuinely has no tracks" from "nobody has asked the server yet",
 * which are otherwise the same empty list.
 */
internal data class LibraryAlbum(
    val id: ProviderItemId,
    val title: String,
    val credits: List<Credit>,
    val year: Int?,
    val duration: Duration,
    val mediaSourceId: String?,
    val artworkKey: String?,
    val tracks: List<LibraryTrack>,
    val trackCount: Int = tracks.size,
    val tracksLoaded: Boolean = true,
) {
    init {
        require(trackCount >= 0)
        require(tracksLoaded || tracks.isEmpty()) {
            "an album that has not been read cannot already carry tracks"
        }
    }
}

internal data class LibraryBrowseSnapshot(
    val musicFolders: List<LibraryMusicFolder>,
    val artists: List<LibraryArtist>,
    val albums: List<LibraryAlbum>,
)

internal data class LibraryBrowseRequest(
    val providerInstanceId: String,
    val normalizedBaseUrl: String,
    val username: String,
    val password: String,
    val allowLocalHttp: Boolean,
) {
    override fun toString(): String = "LibraryBrowseRequest(<redacted>)"
}

internal sealed interface LibraryBrowseResult {
    data class Loaded(val snapshot: LibraryBrowseSnapshot) : LibraryBrowseResult
    data class Failed(val error: DomainError) : LibraryBrowseResult
}

/** One album's track list, read only when someone opens that album. */
internal sealed interface LibraryAlbumTracksResult {
    data class Loaded(val album: LibraryAlbum) : LibraryAlbumTracksResult
    data class Failed(val error: DomainError) : LibraryAlbumTracksResult
}

internal data class LibraryEndpointResponse(
    val statusCode: Int,
    val body: String,
    val redactedUrl: String,
    /**
     * The server's `X-Total-Count` header, when present and a non-negative integer. A window uses
     * it opportunistically as its total and never as its termination signal (spec §16.9, §16.12).
     */
    val totalCount: Int? = null,
    /** The server's `Retry-After` header, raw. A write only honours it on a 429 (§18.6). */
    val retryAfter: String? = null,
)

internal fun interface LibraryEndpointTransport {
    /** Byte-preserving request; JSON-only transports must explicitly opt in. */
    suspend fun requestBinary(endpoint: String, parameters: Map<String, String>, maxBodyBytes: Int): AuthenticatedEndpointResponse =
        throw LibraryRequestFailure(DomainError.Protocol.UnexpectedBinary)

    suspend fun request(endpoint: String, parameters: Map<String, String>): LibraryEndpointResponse

    /** Whether the server answers at all, asked on a connection of its own: the ones in use may hang. */
    suspend fun ping(): LibraryEndpointResponse = request("ping", emptyMap())

    /**
     * A request whose parameters may repeat a name, in order — playlist edits (spec §18.6). With
     * [formPost] the parameters travel as a form body (the OpenSubsonic `formPost` extension). A
     * transport that cannot repeat a parameter fails such a request; it never drops a value.
     */
    suspend fun requestRepeated(
        endpoint: String,
        parameters: List<Pair<String, String>>,
        formPost: Boolean,
    ): LibraryEndpointResponse {
        val single = parameters.toMap()
        check(single.size == parameters.size) { "this transport cannot repeat a request parameter" }
        return request(endpoint, single)
    }

    /**
     * [request] with the body limited to [maxBodyBytes]. A successful (2xx) body beyond it throws
     * [DomainError.Protocol.TooLarge], an item-scoped refusal; any other status's body beyond it is
     * classified by that status, as [okPayload] classifies a body that is not an envelope (see
     * [bodyBeyondLimit]). A transport that can stop reading at the limit overrides this, so
     * the limit bounds traffic and memory, not only what is kept; this default reads the whole
     * body first. 🚨 A transport that wraps another must forward this overload, or the wrapped
     * transport's early stop is silently lost.
     */
    suspend fun request(endpoint: String, parameters: Map<String, String>, maxBodyBytes: Int): LibraryEndpointResponse {
        val response = request(endpoint, parameters)
        if (response.body.encodeToByteArray().size > maxBodyBytes) {
            throw LibraryRequestFailure(bodyBeyondLimit(response.statusCode, response.retryAfter, endpoint.isLibraryRead))
        }
        return response
    }
}

/**
 * The failure for a body beyond a request's size limit (see [LibraryEndpointTransport.request]).
 * The status is read first, and the size only decides what a success means: a successful body is
 * [DomainError.Protocol.TooLarge], an item-scoped refusal. Any other status keeps the meaning
 * [okPayload] gives it — a 429 is the server asking for quiet, with its `Retry-After`, and a 401
 * refused credentials — since a body that large is never an envelope this client reads.
 */
internal fun bodyBeyondLimit(statusCode: Int, retryAfter: String?, read: Boolean = false): DomainError = when {
    statusCode in 200..299 -> DomainError.Protocol.TooLarge
    read -> readBusyStatus(statusCode, retryAfter) ?: statusWithoutEnvelope(statusCode, retryAfter)
    else -> statusWithoutEnvelope(statusCode, retryAfter)
}

/** A 429, named from the status whatever the body: the server asking for quiet (spec §18.6). */
internal fun busyStatus(statusCode: Int, retryAfter: String?): DomainError.Server.Busy? =
    if (statusCode == 429) DomainError.Server.Busy(parseRetryAfterSeconds(retryAfter)) else null

internal val String.isLibraryRead: Boolean
    get() = startsWith("get") || startsWith("search") || this == "ping" || this == "listenNow"

/** Only reads can treat a 503 as busy. A write may already have taken effect (§18.6). */
internal fun readBusyStatus(
    statusCode: Int, retryAfter: String?, body: String? = null, envelopeCode: Int? = null,
): DomainError.Server.Busy? {
    if (statusCode != 503) return busyStatus(statusCode, retryAfter)
    val wait = parseRetryAfterSeconds(retryAfter) ?: return null
    val code = envelopeCode ?: body?.let {
        val envelope = parseLibraryEnvelope(it)?.takeIf { answer -> answer.status == "failed" }
        (envelope?.payload?.get("error") as? JsonObject).int("code")
    }
    if (code != null && AccountConnectionContract.mapSubsonicError(code, "", "") is DomainError.Auth) return null
    return DomainError.Server.Busy(wait)
}

/**
 * What a status says of a response whose body is no envelope (spec §18.6): a 429 is busy, a 401
 * refused credentials, any other 4xx or 5xx that status, and anything else malformed.
 */
internal fun statusWithoutEnvelope(statusCode: Int, retryAfter: String?): DomainError =
    busyStatus(statusCode, retryAfter) ?: when (statusCode) {
        401 -> DomainError.Auth.InvalidCredentials
        in 400..599 -> DomainError.Server.HttpStatus(statusCode)
        else -> DomainError.Protocol.MalformedEnvelope
    }

/**
 * 🚨 **Retired by the reader (spec §16.18, phase R1b).** New code reads through [LibraryReader],
 * which publishes from the seen-cache with freshness, coverage and a window per list. This class
 * stays only while the Apple browse facade still calls it; it is deleted with that facade when the
 * shells move to the reader (R2a), and it gains no new callers in the meantime. The parsers below
 * it are kept: the reader uses them.
 *
 * One uncached, read-through library read.
 *
 * [browse] reads only what the album grid draws. It never issues `getAlbum`, so its request count
 * is a small constant plus one request per album *page* — it does not grow per album. Track lists
 * are read one album at a time by [albumTracks], when somebody opens that album.
 */
@Deprecated("Retired by LibraryReader (spec §16.18 R1b); kept only for the Apple browse facade until R2a.")
internal class LibraryBrowser private constructor(
    private val transportFactory: (LibraryBrowseRequest) -> LibraryEndpointTransport,
    private val albumPageSize: Int,
    private val albumConcurrency: Int,
    private val firstPaintBudget: Duration,
) {
    constructor(
        saltSource: SaltSource? = null,
        logSink: LogSink? = null,
        hostResolver: HostResolver = systemHostResolver(),
        firstPaintBudget: Duration = DEFAULT_FIRST_PAINT_BUDGET,
    ) : this(
        transportFactory = { request ->
            KtorLibraryEndpointTransport(request, saltSource, logSink, hostResolver)
        },
        albumPageSize = DEFAULT_ALBUM_PAGE_SIZE,
        albumConcurrency = DEFAULT_ALBUM_CONCURRENCY,
        firstPaintBudget = firstPaintBudget,
    )

    internal constructor(
        transport: LibraryEndpointTransport,
        albumPageSize: Int = DEFAULT_ALBUM_PAGE_SIZE,
        albumConcurrency: Int = DEFAULT_ALBUM_CONCURRENCY,
        firstPaintBudget: Duration = DEFAULT_FIRST_PAINT_BUDGET,
    ) : this({ transport }, albumPageSize, albumConcurrency, firstPaintBudget)

    init {
        // Subsonic documents 500 as the maximum for `getAlbumList2`'s `size`, and the reference
        // server enforces it silently (see [readAlbumSummaries]). Asking for more buys nothing
        // and makes the request describe something the protocol cannot deliver.
        require(albumPageSize in 1..MAX_ALBUM_PAGE_SIZE)
        require(albumConcurrency > 0)
        require(firstPaintBudget.isPositive() && firstPaintBudget.isFinite())
    }

    suspend fun browse(request: LibraryBrowseRequest): LibraryBrowseResult {
        val transport = transportFactory(request)
        return try {
            LibraryBrowseResult.Loaded(
                withTimeout(firstPaintBudget) { readFirstPaint(request, transport) },
            )
        } catch (failure: Throwable) {
            LibraryBrowseResult.Failed(failure.asLibraryError())
        } finally {
            (transport as? AutoCloseableLibraryTransport)?.close()
        }
    }

    /** Reads one album's tracks. Exactly one `getAlbum` request, under the same deadline. */
    suspend fun albumTracks(
        request: LibraryBrowseRequest,
        albumRawId: String,
    ): LibraryAlbumTracksResult {
        require(albumRawId.isNotBlank())
        val transport = transportFactory(request)
        return try {
            LibraryAlbumTracksResult.Loaded(
                withTimeout(firstPaintBudget) {
                    parseAlbum(
                        request.providerInstanceId,
                        AlbumSummary(
                            id = ProviderItemId(request.providerInstanceId, albumRawId),
                            title = albumRawId,
                            credits = emptyList(),
                            year = null,
                            duration = Duration.ZERO,
                            mediaSourceId = null,
                            artworkKey = null,
                        ),
                        transport.checkedRequest("getAlbum", mapOf("id" to albumRawId)),
                    )
                },
            )
        } catch (failure: Throwable) {
            LibraryAlbumTracksResult.Failed(failure.asLibraryError())
        } finally {
            (transport as? AutoCloseableLibraryTransport)?.close()
        }
    }

    private suspend fun readFirstPaint(
        request: LibraryBrowseRequest,
        transport: LibraryEndpointTransport,
    ): LibraryBrowseSnapshot = coroutineScope {
        val folders = async {
            parseMusicFolders(
                request.providerInstanceId,
                transport.checkedRequest("getMusicFolders"),
            )
        }
        val artists = async {
            parseArtists(request.providerInstanceId, transport.checkedRequest("getArtists"))
        }
        LibraryBrowseSnapshot(
            musicFolders = folders.await(),
            artists = artists.await(),
            albums = readAlbumSummaries(request.providerInstanceId, transport)
                .map(AlbumSummary::asUnreadAlbum),
        )
    }

    /**
     * Pages `getAlbumList2` to completion, learning the server's real page size rather than
     * assuming it honours the one we asked for.
     *
     * 🚨 **A server may silently return fewer albums than `size` asks for.** OBSERVED 2026-09-11
     * against the pinned reference server (Navidrome 0.63.2, 1,208 albums): `size=499` returns
     * 499, `size=500` returns 500, and `size=501`, `600`, `1000`, `5000` all return **500** with
     * `status="ok"` and no indication of truncation. So "the page was shorter than I asked for"
     * does NOT mean "that was the end" — measured through this client, a walk that believed it
     * reported `Loaded` with 500 of 1,208 albums.
     *
     * Two rules make a truncated read unrepresentable, and neither trusts the requested size:
     *
     * 1. **The offset advances by what the server actually returned**, never by what was asked
     *    for. Advancing by the request would have skipped albums 500..4,999 outright.
     * 2. **A page ends the walk only when it is empty, or shorter than the largest page this
     *    server has returned.** A cap reveals itself as a page that is short against the request
     *    but full against the server's own behaviour.
     *
     * The look-ahead window only opens once a page has come back at exactly the requested size —
     * that is the server proving it honours the request, which is what makes a computed offset
     * safe. Against a capping server the walk is sequential and slower; it is never short.
     *
     * The third stop is unchanged: a whole window that contributes no album id we have not
     * already seen. None of the three is a tolerance — each means the server has stopped offering
     * distinct albums. A server that keeps offering new ids forever is stopped by the caller's
     * deadline, as a reported timeout.
     */
    private suspend fun readAlbumSummaries(
        providerInstanceId: String,
        transport: LibraryEndpointTransport,
    ): List<AlbumSummary> {
        val summaries = mutableListOf<AlbumSummary>()
        val seenAlbumIds = mutableSetOf<String>()
        var offset = 0
        var stride = albumPageSize
        var windowSize = 1
        var largestPage = 0
        while (true) {
            val pages = coroutineScope {
                List(windowSize) { index -> offset + index * stride }
                    .map { pageOffset ->
                        async {
                            parseAlbumList(
                                providerInstanceId,
                                transport.checkedRequest(
                                    "getAlbumList2",
                                    mapOf(
                                        "type" to "alphabeticalByName",
                                        "size" to albumPageSize.toString(),
                                        "offset" to pageOffset.toString(),
                                    ),
                                ),
                            )
                        }
                    }.awaitAll()
            }
            var addedInWindow = 0
            var reachedEnd = false
            for (page in pages) {
                largestPage = maxOf(largestPage, page.size)
                page.forEach { album ->
                    if (seenAlbumIds.add(album.id.rawId)) {
                        summaries += album
                        addedInWindow += 1
                    }
                }
                if (page.size < largestPage) {
                    reachedEnd = true
                    break
                }
            }
            if (reachedEnd || addedInWindow == 0) break
            // The advance covers the pages just FETCHED, so it is computed before the window is
            // allowed to widen. Using the widened size here skips everything between.
            val fetchedPages = windowSize
            if (windowSize == 1) {
                // The first page is the only evidence of what this server is willing to serve.
                stride = largestPage
                if (largestPage == albumPageSize) windowSize = albumConcurrency
            }
            offset += fetchedPages * stride
        }
        return summaries
    }

    internal companion object {
        const val MAX_ALBUM_PAGE_SIZE = 500
        const val DEFAULT_ALBUM_PAGE_SIZE = MAX_ALBUM_PAGE_SIZE
        const val DEFAULT_ALBUM_CONCURRENCY = 4

        /**
         * One first paint gets the same budget as one HTTP request, deliberately.
         *
         * A first paint is a constant number of sequential PHASES, not a request per album:
         * `getMusicFolders` and `getArtists` together, then one `getAlbumList2` page, then
         * look-ahead windows of [DEFAULT_ALBUM_CONCURRENCY]. At the design's target scale
         * (spec §16, ~2,950 albums) that is 11 requests in 4 phases; at 12,000 albums, 27
         * requests in 8.
         *
         * OBSERVED 2026-09-10, driven through the production client against the pinned reference
         * server (Navidrome 0.63.2, loopback, 8 albums / 314 tracks): 4.1-7.9 ms over ten runs,
         * 204 ms on the first run of a cold process. That is 2 phases, so it does NOT establish
         * headroom at scale — an earlier version of this comment claimed "150x" from it, which
         * divided a 2-phase measurement into a budget that has to cover 4 or 8.
         *
         * The honest arithmetic: at 4 phases this budget allows 7.5 s per phase, and at 8 phases
         * 3.75 s. It is therefore TIGHTER than the 30 s each individual request is allowed by
         * [AuthenticatedEndpointClient], and will usually fire before a single stalled request
         * reaches its own deadline. That is the intent — the walk reports a stall sooner, and a
         * stall is what this budget exists to surface. Raising it to buy room for a slow phase
         * would be raising a timeout to hide one.
         *
         * Exceeding it surfaces [DomainError.Transport.Timeout], never a partial library
         * presented as complete.
         */
        val DEFAULT_FIRST_PAINT_BUDGET: Duration = 30.seconds
    }
}

internal fun Throwable.asLibraryError(): DomainError = when (this) {
    // TimeoutCancellationException IS a CancellationException, so it has to be answered first or
    // a deadline that fired reads as "the user cancelled".
    is TimeoutCancellationException -> DomainError.Transport.Timeout
    is CancellationException -> DomainError.Transport.Cancelled
    is LibraryRequestFailure -> error
    is AuthenticatedEndpointFailure -> error
    else -> mapAccountConnectionFailure(this)
}

private fun AlbumSummary.asUnreadAlbum(): LibraryAlbum = LibraryAlbum(
    id = id,
    title = title,
    credits = credits,
    year = year,
    duration = duration,
    mediaSourceId = mediaSourceId,
    artworkKey = artworkKey,
    tracks = emptyList(),
    trackCount = trackCount ?: 0,
    tracksLoaded = false,
)

internal interface AutoCloseableLibraryTransport {
    fun close()
}

internal class KtorLibraryEndpointTransport(
    private val request: LibraryBrowseRequest,
    saltSource: SaltSource?,
    logSink: LogSink?,
    hostResolver: HostResolver,
    operationName: String = "library.browse",
) : LibraryEndpointTransport, AutoCloseableLibraryTransport {
    fun noteFormPost(supported: Boolean, remembered: Boolean = false) {
        if (storedApiKey(request.password) != null) {
            KnownServers.shared.noteFormPost(request.normalizedBaseUrl, supported, remembered)
        }
    }

    private val newClient = {
        AuthenticatedEndpointClient(
            credentials = request.endpointCredentials(),
            operationName = operationName,
            saltSource = saltSource,
            logSink = logSink,
            hostResolver = hostResolver,
        )
    }
    private val client = newClient()
    private val secondAsk = Mutex()

    override suspend fun request(
        endpoint: String,
        parameters: Map<String, String>,
    ): LibraryEndpointResponse = ask(endpoint, parameters, null)

    /** A read is asked again on a connection of its own when it stays silent ([askAgainWhenSilent]); a write goes out once. */
    private suspend fun ask(endpoint: String, parameters: Map<String, String>, maxBodyBytes: Int?): LibraryEndpointResponse {
        if (!endpoint.startsWith("get") && !endpoint.startsWith("search")) {
            return client.request(endpoint, parameters, AuthenticatedEndpointRequestOptions(maxBodyBytes = maxBodyBytes)).toLibraryResponse()
        }
        var own: AuthenticatedEndpointClient? = null
        try {
            return askAgainWhenSilent(secondAsk, ping = {
                own?.close()
                val fresh = newClient().also { own = it }
                try {
                    // Whatever it says, it has answered.
                    withTimeoutOrNull(PING_MILLIS) { fresh.request("ping", emptyMap()) } != null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
            }) { again, answering ->
                val options = AuthenticatedEndpointRequestOptions(maxBodyBytes = maxBodyBytes, answering = answering)
                (own?.takeIf { again } ?: client).request(endpoint, parameters, options).toLibraryResponse()
            }
        } finally {
            own?.close()
        }
    }

    override suspend fun ping(): LibraryEndpointResponse {
        val own = newClient()
        return try {
            own.request("ping", emptyMap()).toLibraryResponse()
        } finally {
            own.close()
        }
    }

    override suspend fun requestBinary(endpoint: String, parameters: Map<String, String>, maxBodyBytes: Int): AuthenticatedEndpointResponse =
        client.request(endpoint, parameters, AuthenticatedEndpointRequestOptions(maxBodyBytes = maxBodyBytes))


    /** Stops reading at the limit: see [AuthenticatedEndpointRequestOptions.maxBodyBytes]. */
    override suspend fun request(
        endpoint: String,
        parameters: Map<String, String>,
        maxBodyBytes: Int,
    ): LibraryEndpointResponse = ask(endpoint, parameters, maxBodyBytes)

    override suspend fun requestRepeated(
        endpoint: String,
        parameters: List<Pair<String, String>>,
        formPost: Boolean,
    ): LibraryEndpointResponse {
        val response = client.requestRepeated(endpoint, parameters, formPost)
        return LibraryEndpointResponse(
            response.statusCode,
            response.body.decodeToString(),
            response.redactedUrl,
            retryAfter = response.headers.retryAfter,
        )
    }

    private fun AuthenticatedEndpointResponse.toLibraryResponse() = LibraryEndpointResponse(
        statusCode,
        body.decodeToString(),
        redactedUrl,
        totalCount = headers.totalCount?.trim()?.toIntOrNull()?.takeIf { it >= 0 },
        retryAfter = headers.retryAfter,
    )

    override fun close() {
        client.close()
    }

    private companion object {
        const val PING_MILLIS = 6_000L
    }
}

private fun LibraryBrowseRequest.endpointCredentials() = AuthenticatedEndpointCredentials(
    normalizedBaseUrl = normalizedBaseUrl,
    username = username,
    password = password,
    allowLocalHttp = allowLocalHttp,
)

/**
 * A request that failed, as [error]. [mayHaveArrived] says, for a [DomainError.Transport.Unreachable],
 * that the request may have reached the server although no answer did — the connection was made and
 * then lost — so it proves nothing about whether the server applied it (§18.6). It is false for a
 * request refused unsent, or one whose connection was never made ([provesNeverConnected]). [reason] is
 * the word Dulcet Server's own endpoints give beside the code, such as `rate-limited`.
 */
internal open class LibraryRequestFailure(val error: DomainError, val mayHaveArrived: Boolean = false, val reason: String? = null) : Exception()

internal suspend fun LibraryEndpointTransport.checkedRequest(
    endpoint: String,
    parameters: Map<String, String> = emptyMap(),
): String {
    val response = request(endpoint, parameters)
    if (endpoint == "getArtists" && response.statusCode == 200 && response.body.hasArtistSuccessStatus()) return response.body
    response.okPayload(read = endpoint.isLibraryRead)
    return response.body
}

/**
 * The payload of this response's `ok` envelope, from one parse of the body. A failure envelope
 * throws its [DomainError]. A rate limit is named from the STATUS, whatever the body: the reference
 * server's own limiter answers 429 with an envelope carrying only the generic code 0, and its
 * `Retry-After` is carried for the caller to honour (the §18.6 flushes, the §10.4 breaker). An
 * error status with no envelope is the server or a proxy refusing the
 * HTTP request itself, and is named as such, never as a malformed answer (spec §18.6): a 401 as
 * refused credentials, as playback names it; anything else — a 414 for a URL too long, a 502 from
 * a gateway, a 403 or 407 from a proxy — by its status. Any other body that is not an envelope is
 * malformed. A read also honours a 503 wait unless the envelope refuses authentication.
 */
internal fun LibraryEndpointResponse.okPayload(read: Boolean = true): JsonObject {
    val busy = if (read) readBusyStatus(statusCode, retryAfter, body) else busyStatus(statusCode, retryAfter)
    if (busy != null) throw LibraryRequestFailure(busy)
    val envelope = parseLibraryEnvelope(body) ?: throw LibraryRequestFailure(statusWithoutEnvelope(statusCode, retryAfter))
    if (envelope.status != "ok") {
        val error = envelope.payload["error"] as? JsonObject
        val code = error.int("code") ?: -1
        val message = error?.string("message").orEmpty()
        throw LibraryRequestFailure(
            AccountConnectionContract.mapSubsonicError(code, message, redactedUrl, error?.string("reason")), reason = error?.string("reason"),
        )
    }
    return envelope.payload
}

internal data class LibraryEnvelope(val status: String, val payload: JsonObject)

internal val LIBRARY_JSON = Json { ignoreUnknownKeys = true }

internal fun parseLibraryEnvelope(body: String): LibraryEnvelope? = try {
    val root = LIBRARY_JSON.parseToJsonElement(body) as? JsonObject ?: return null
    val payload = root["subsonic-response"] as? JsonObject ?: return null
    LibraryEnvelope(payload.string("status") ?: return null, payload)
} catch (_: IllegalArgumentException) {
    null
}

internal fun parseMusicFolders(providerInstanceId: String, body: String): List<LibraryMusicFolder> {
    val payload = parseLibraryEnvelope(body)?.payload
        ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
    val container = payload["musicFolders"] as? JsonObject
        ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
    return container.arrayOrEmpty("musicFolder").map { element ->
        val folder = element as? JsonObject ?: malformed()
        LibraryMusicFolder(
            id = ProviderItemId(providerInstanceId, folder.requiredOpaqueId("id")),
            name = folder.requiredString("name"),
        )
    }
}

internal fun parseArtists(providerInstanceId: String, body: String): List<LibraryArtist> {
    val payload = parseLibraryEnvelope(body)?.payload
        ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
    val container = payload["artists"] as? JsonObject ?: malformed()
    return container.arrayOrEmpty("index").flatMap { indexElement ->
        val index = indexElement as? JsonObject ?: malformed()
        index.arrayOrEmpty("artist").map { artistElement ->
            val artist = artistElement as? JsonObject ?: malformed()
            LibraryArtist(
                id = ProviderItemId(providerInstanceId, artist.requiredOpaqueId("id")),
                name = artist.requiredString("name"),
                mediaSourceId = null,
            )
        }
    }.distinctBy { it.id.rawId }
}

/** [trackCount] is the server's declared `songCount`, or null when the server omitted it. */
internal data class AlbumSummary(
    val id: ProviderItemId,
    val title: String,
    val credits: List<Credit>,
    val year: Int?,
    val duration: Duration,
    val mediaSourceId: String?,
    val artworkKey: String?,
    val trackCount: Int? = null,
)

internal fun parseAlbumList(providerInstanceId: String, body: String): List<AlbumSummary> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val list = payload["albumList2"] as? JsonObject ?: malformed()
    return list.arrayOrEmpty("album").map { element ->
        val album = element as? JsonObject ?: malformed()
        AlbumSummary(
            id = ProviderItemId(providerInstanceId, album.requiredOpaqueId("id")),
            title = album.requiredString("name"),
            credits = album.credit(providerInstanceId, CreditRole.AlbumArtist),
            year = album.int("year"),
            duration = album.duration(),
            mediaSourceId = null,
            artworkKey = album.optionalOpaqueId("coverArt"),
            // getAlbumList2 already carries the album's track count, so the grid's "N tracks"
            // never needs the track list itself.
            trackCount = album.int("songCount")?.takeIf { it >= 0 },
        )
    }
}

internal fun parseAlbum(
    providerInstanceId: String,
    summary: AlbumSummary,
    body: String,
): LibraryAlbum {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val album = payload["album"] as? JsonObject ?: malformed()
    val rawId = album.requiredOpaqueId("id")
    if (rawId != summary.id.rawId) malformed()
    val tracks = album.arrayOrEmpty("song").map { element ->
        val track = element as? JsonObject ?: malformed()
        track.libraryTrack(providerInstanceId)
    }
    return LibraryAlbum(
        id = summary.id,
        title = album.string("name") ?: summary.title,
        credits = album.credit(providerInstanceId, CreditRole.AlbumArtist)
            .ifEmpty { summary.credits },
        year = album.int("year") ?: summary.year,
        duration = album.optionalDuration() ?: tracks.fold(Duration.ZERO) { total, track ->
            total + track.duration
        },
        mediaSourceId = null,
        artworkKey = album.optionalOpaqueId("coverArt") ?: summary.artworkKey,
        tracks = tracks,
        trackCount = tracks.size,
        tracksLoaded = true,
    )
}

// Read one payload only. An album value cannot stand in for an unmeasured song.
private fun JsonObject.finiteNumber(key: String): Double? =
    (this[key] as? JsonPrimitive)?.content?.toDoubleOrNull()?.takeIf { it.isFinite() }

internal fun JsonObject.songGainDb(): Double? {
    val loudness = this["loudness"] as? JsonObject
    val gain = if (loudness != null) loudness.finiteNumber("trackGainDb")
    else (this["replayGain"] as? JsonObject)?.finiteNumber("trackGain")
    return gain?.takeIf { it in -40.0..40.0 }
}

internal fun JsonObject.songPeak(): Double? =
    ((this["loudness"] as? JsonObject) ?: (this["replayGain"] as? JsonObject))
        ?.finiteNumber("trackPeak")?.takeIf { it > 0.0 && it <= 10.0 }

// booleanOrNull also accepts quoted booleans. Only a JSON literal advertises a mix.
internal fun JsonObject.hasAtmosMix(): Boolean = this["atmos"] == JsonPrimitive(true)

internal fun JsonObject.mayPreloadServiceSong(): Boolean = this["dulcetMayPreload"] == JsonPrimitive(true)

/** The recording code of a song from a streaming service, the first where a server names several. */
internal fun JsonObject.streamedIsrc(): String? = if (string("dulcetService") == null) null else
    (this["isrc"] as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonPrimitive)?.takeIf { code -> code.isString }?.content?.takeIf(String::isNotBlank) }

/** One OpenSubsonic `song` object as a track; a song without an id or title is malformed. */
internal fun JsonObject.libraryTrack(providerInstanceId: String): LibraryTrack = LibraryTrack(
    id = ProviderItemId(providerInstanceId, requiredOpaqueId("id")),
    title = requiredString("title"),
    credits = credit(providerInstanceId, CreditRole.Artist),
    albumTitle = string("album"),
    discNumber = int("discNumber"),
    trackNumber = int("track"),
    duration = duration(),
    sourceContainer = libraryAudioContainer(),
    atmos = hasAtmosMix(),
    trackGainDb = songGainDb(),
    trackPeak = songPeak(),
    mediaSourceId = null,
    artworkKey = optionalOpaqueId("coverArt"),
    albumRawId = optionalOpaqueId("albumId"),
    service = string("dulcetService")?.takeIf(String::isNotBlank),
    isrc = streamedIsrc(), mayPreload = mayPreloadServiceSong(),
)

private fun JsonObject.libraryAudioContainer(containerKey: String = "suffix"): AudioContainer? =
    audioContainerOf(string(containerKey), string("contentType"))

private fun JsonObject.credit(providerInstanceId: String, role: CreditRole): List<Credit> {
    val name = string("artist")?.takeIf(String::isNotBlank)
    val artists = (get("artists") as? JsonArray).orEmpty().mapNotNull { entry ->
        val artist = entry as? JsonObject ?: return@mapNotNull null
        val id = (artist["id"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val display = artist.string("name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        Credit(role, display, ProviderItemId(providerInstanceId, id))
    }
    val primary = name?.let { Credit(role, it, optionalOpaqueId("artistId")?.let { id -> ProviderItemId(providerInstanceId, id) }) }
    if (artists.isEmpty()) return listOfNotNull(primary)
    return artists.distinctBy { it.id }
}

private fun JsonObject.duration(): Duration = optionalDuration() ?: Duration.ZERO

private fun JsonObject.optionalDuration(): Duration? = when (val seconds = int("duration")) {
    null -> null
    in 0..Int.MAX_VALUE -> seconds.seconds
    else -> malformed()
}

private fun JsonObject.arrayOrEmpty(name: String): JsonArray = when (val value = get(name)) {
    null -> JsonArray(emptyList())
    is JsonArray -> value
    else -> malformed()
}

private fun JsonObject.requiredString(name: String): String =
    string(name)?.takeIf(String::isNotBlank) ?: malformed()

private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.requiredOpaqueId(name: String): String =
    optionalOpaqueId(name) ?: malformed()

private fun JsonObject.optionalOpaqueId(name: String): String? {
    val value = get(name) ?: return null
    val primitive = value as? JsonPrimitive ?: malformed()
    return primitive.contentOrNull?.takeIf(String::isNotBlank) ?: malformed()
}

private fun JsonObject?.int(name: String): Int? =
    (this?.get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private fun malformed(): Nothing =
    throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)

// ---- Reader parsers (spec §16.9) -------------------------------------------------------------------
//
// These produce the seen-cache's records directly, including the per-user state every catalog
// payload carries for the reading user (§16.10). In a LIVE response an absent `starred`,
// `userRating` or `playCount` is a known value — not starred, unrated, never played — which is why
// these map absence to false/0, while rows seeded on upgrade keep them unknown (NULL).

/** One `getScanStatus` reading. [lastScan] is the raw string; it is compared, never parsed. */
/** [songs]: how many the server has written by now. A first import grows for hours under one [lastScan]. */
internal data class ScanStatusReading(val lastScan: String?, val scanning: Boolean, val songs: Long? = null)

internal fun parseScanStatus(body: String): ScanStatusReading = LibraryEndpointResponse(200, body, "").scanStatus()

internal fun LibraryEndpointResponse.omitsScanStatus(serverType: String?): Boolean {
    val envelope = parseLibraryEnvelope(body)
    if (envelope == null) return statusCode == 501 ||
        (statusCode == 404 && serverType in setOf("astiga", "funkwhale"))
    if (statusCode !in 200..299 || envelope.status != "failed") return false
    val error = envelope.payload["error"] as? JsonObject ?: return false
    return error.string("message")?.trim()?.lowercase() in setOf(
        "unknown method: getscanstatus", "unknown endpoint: getscanstatus",
        "getscanstatus is not supported", "getscanstatus is not implemented",
    )
}

internal fun LibraryEndpointResponse.scanStatus(): ScanStatusReading {
    val payload = okPayload()
    if (statusCode !in 200..299) throw LibraryRequestFailure(statusWithoutEnvelope(statusCode, retryAfter))
    val status = payload["scanStatus"] as? JsonObject ?: malformed()
    val scanning = (status["scanning"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        ?: malformed()
    val songs = (status["count"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
    return ScanStatusReading(lastScan = status.string("lastScan")?.takeIf(String::isNotBlank), scanning = scanning, songs = songs)
}

internal fun parseReaderMusicFolderIds(body: String): Set<String> =
    parseMusicFolders("reader", body).mapTo(mutableSetOf()) { it.id.rawId }

internal fun parseReaderAlbumList(body: String): List<CacheAlbumRecord> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val list = payload["albumList2"] as? JsonObject ?: malformed()
    return list.arrayOrEmpty("album").map { (it as? JsonObject ?: malformed()).readerAlbum() }
}

internal fun parseReaderAlbum(body: String, expectedRawId: String): Pair<CacheAlbumRecord, List<CacheTrackRecord>> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val album = payload["album"] as? JsonObject ?: malformed()
    val record = album.readerAlbum()
    if (record.rawId != expectedRawId) malformed()
    val tracks = album.arrayOrEmpty("song").map { (it as? JsonObject ?: malformed()).readerTrack(record.rawId) }
    return record to tracks
}

// getArtists is unpaged. Check the status without building a JSON tree for every artist,
// then decode just one artist object at a time with the same fields as the detail reader.
@Serializable private class ArtistEnvelope<T>(@SerialName("subsonic-response") val response: T)
@Serializable private class ArtistStatus(val status: String)
@Serializable private class ArtistResponse<T>(val artists: ArtistIndex<T>)
@Serializable private class ArtistIndex<T>(val index: List<ArtistGroup<T>> = emptyList())
@Serializable private class ArtistGroup<T>(val artist: List<T> = emptyList())

private class ArtistRow(private val accept: (CacheArtistRecord) -> Unit) : KSerializer<Unit> {
    override val descriptor = JsonObject.serializer().descriptor
    override fun deserialize(decoder: Decoder) = accept(JsonObject.serializer().deserialize(decoder).readerArtist())
    override fun serialize(encoder: Encoder, value: Unit): Unit = error("Read only")
}

private fun String.hasArtistSuccessStatus(): Boolean = try {
    LIBRARY_JSON.decodeFromString(ArtistEnvelope.serializer(ArtistStatus.serializer()), this).response.status == "ok"
} catch (_: IllegalArgumentException) {
    false
}

internal fun readArtists(body: String, accept: (CacheArtistRecord) -> Unit) {
    val seen = mutableSetOf<String>()
    val row = ArtistRow { if (seen.add(it.rawId)) accept(it) }
    try {
        LIBRARY_JSON.decodeFromString(ArtistEnvelope.serializer(ArtistResponse.serializer(row)), body)
    } catch (_: kotlinx.serialization.SerializationException) {
        malformed()
    }
}

internal fun parseReaderArtists(body: String): List<CacheArtistRecord> = buildList {
    readArtists(body) { add(it) }
}

/** `getArtistInfo2`'s similar artists. A server without any leaves the list out; one it does not hold has no id. */
internal fun parseReaderSimilarArtists(body: String): List<CacheArtistRecord> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val info = payload["artistInfo2"] as? JsonObject ?: return emptyList()
    return info.arrayOrEmpty("similarArtist").mapNotNull { it as? JsonObject }
        .filter { !(it["id"] as? JsonPrimitive)?.content.isNullOrBlank() }
        .map { it.readerArtist() }.distinctBy { it.rawId }
}

internal fun parseReaderArtist(body: String, expectedRawId: String): Pair<CacheArtistRecord, List<CacheAlbumRecord>> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val artist = payload["artist"] as? JsonObject ?: malformed()
    val record = artist.readerArtist()
    if (record.rawId != expectedRawId) malformed()
    return record to artist.arrayOrEmpty("album").map { (it as? JsonObject ?: malformed()).readerAlbum() }
}

internal fun parseReaderPlaylists(body: String): List<CachePlaylistRecord> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val container = payload["playlists"] as? JsonObject ?: malformed()
    return container.arrayOrEmpty("playlist").map { (it as? JsonObject ?: malformed()).readerPlaylist() }
}

internal fun parseReaderPlaylistFolders(body: String): PlaylistFoldersRead =
    ((parseLibraryEnvelope(body)?.payload ?: malformed())["playlists"] as? JsonObject ?: malformed()).readerPlaylistFolders()

internal fun parseReaderPlaylist(body: String, expectedRawId: String): Pair<CachePlaylistRecord, List<CacheTrackRecord>> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val playlist = payload["playlist"] as? JsonObject ?: malformed()
    val record = playlist.readerPlaylist()
    if (record.rawId != expectedRawId) malformed()
    val songs = playlist.arrayOrEmpty("entry").map { it as? JsonObject ?: malformed() }
    val tracks = songs.map { it.readerTrack(null) }
    val adders = buildMap { songs.forEachIndexed { at, song -> song.playlistAdder()?.let { put(at.toString(), it) } } }
    val ids = songs.mapNotNull { it.optionalOpaqueId("dulcetEntryId") }.takeIf { it.isNotEmpty() && it.size == songs.size && it.toSet().size == it.size }
    return record.copy(places = PlaylistPlaces(ids, adders)) to tracks
}

internal suspend fun LibraryReader.confirms(change: PendingMutation): Boolean {
    val id = change.target.rawId
    val kind = when (change.target.kind) {
        LibraryEntityKind.Artist -> "artist"
        LibraryEntityKind.Album -> "album"
        LibraryEntityKind.Track -> "song"
        LibraryEntityKind.Playlist -> return false
    }
    val endpoint = "get" + kind.replaceFirstChar { it.uppercaseChar() }
    val item = send(endpoint, mapOf("id" to id)).response.okPayload()[kind] as? JsonObject ?: malformed()
    if (item.requiredOpaqueId("id") != id) malformed()
    return when (change.field) {
        MutationField.Starred -> "starred" in item && (item.string("starred") ?: malformed()).isNotBlank()
        MutationField.Rating -> "userRating" in item && (item.int("userRating") ?: malformed()) == change.value
        MutationField.InLibrary -> error("membership has its own delivery")
    }
}

/** `getStarred2`, in the server's order: artists, then albums, then songs. */
internal fun parseReaderStarred(body: String): CacheEntities {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val starred = payload["starred2"] as? JsonObject ?: malformed()
    // Membership is explicit even on servers that omit the starred timestamp.
    return CacheEntities(
        artists = starred.arrayOrEmpty("artist").map {
            val artist = (it as? JsonObject ?: malformed()).readerArtist()
            artist.copy(userState = artist.userState.copy(starred = true))
        },
        albums = starred.arrayOrEmpty("album").map {
            val album = (it as? JsonObject ?: malformed()).readerAlbum()
            album.copy(userState = album.userState.copy(starred = true))
        },
        tracks = starred.arrayOrEmpty("song").map {
            val track = (it as? JsonObject ?: malformed()).readerTrack(null)
            track.copy(userState = track.userState.copy(starred = true))
        },
    )
}

/** Keep the matched text with this query only. The song follows the same decoder as search3. */
internal fun parseReaderLyricsSearch(body: String): List<Pair<CacheTrackRecord, String>> {
    val result = parseLibraryEnvelope(body)?.payload?.get("dulcetLyricsSearch") as? JsonObject ?: malformed()
    return result.arrayOrEmpty("song").map { value ->
        val song = value as? JsonObject ?: malformed()
        song.readerTrack(null) to song.requiredString("line")
    }.distinctBy { it.first.rawId }
}

/** `search3` as seen-cache records, for the search write-through of §16.15 (R1c). */
internal fun parseReaderSearch3(body: String): CacheEntities {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val result = payload["searchResult3"] as? JsonObject ?: malformed()
    return CacheEntities(
        artists = result.arrayOrEmpty("artist").map { (it as? JsonObject ?: malformed()).readerArtist() }.distinctBy { it.rawId },
        albums = result.arrayOrEmpty("album").map { (it as? JsonObject ?: malformed()).readerAlbum() }.distinctBy { it.rawId },
        tracks = result.arrayOrEmpty("song").map { (it as? JsonObject ?: malformed()).readerTrack(null) }.distinctBy { it.rawId },
    )
}

/**
 * The `dulcetListens` figure of each song, album ([ALBUM_LISTENS]) and artist ([ARTIST_LISTENS]) in a `search3` answer: worldwide listens, written by Dulcet Server from the
 * artist's stored popularity (spec §28, 2026-11-26). Songs without the field, and every other server, are absent from the
 * map, never zero. It only orders search results ([BoundSeenCache.rememberListens] keeps it for the next search), so a
 * malformed figure is skipped rather than failing the search.
 */
internal fun parseReaderSearch3Listens(body: String): Map<String, Long> {
    val result = parseLibraryEnvelope(body)?.payload?.get("searchResult3") as? JsonObject ?: return emptyMap()
    val listens = HashMap<String, Long>()
    for ((kind, prefix) in listOf("song" to "", "album" to ALBUM_LISTENS, "artist" to ARTIST_LISTENS)) for (item in result.arrayOrEmpty(kind)) {
        val row = item as? JsonObject ?: continue
        val id = row.string("id")?.takeIf(String::isNotBlank) ?: continue
        row.long("dulcetListens")?.takeIf { it > 0 }?.let { listens[prefix + id] = it }
    }
    return listens
}

/** One `getDulcetLibrary` page (spec §29.9), as seen-cache records plus the library's totals, clock and `shows` mode. */
internal data class DulcetLibraryPageBody(
    val libraryClock: String?,
    val artistCount: Int,
    val albumCount: Int,
    val songCount: Int,
    val entities: CacheEntities,
    val showsEverything: Boolean? = null,
    /** `dulcetLibrary` version 4: this account may put playlists in the Server Library. */
    val publishesPlaylists: Boolean = false,
    /** Version 4: the figure over the playlists this account can see. */
    val playlistSet: String? = null,
    /** Version 3 only: the figure over the ids of every song in the library. */
    val songSet: String? = null,
    /** Version 3 only: the listed songs that are in through their album alone. */
    val songsByAlbum: Set<String> = emptySet(),
    /** Version 3 only: when each listed item came into the library. */
    val addedAt: Map<Pair<CacheItemKind, String>, Long> = emptyMap(),
    val serverTotals: ServerLibraryTotals? = null,
)

/** How much music is on the server that this account may see. */
internal data class ServerLibraryTotals(
    val artists: Int, val albums: Int, val songs: Int, val genres: Int, val playlists: Int,
    /** A figure over the albums as their list shows them; null from a server that has none. */
    val albumSet: String? = null,
)

/** Null unless the server states all of them: Dulcet Server does since it counts them once for each scan. */
private fun JsonObject.serverLibraryTotals(): ServerLibraryTotals? {
    val server = this["server"] as? JsonObject ?: return null
    fun count(name: String): Int? = server.int(name)?.takeIf { it >= 0 }
    return ServerLibraryTotals(
        artists = count("artistCount") ?: return null,
        albums = count("albumCount") ?: return null,
        songs = count("songCount") ?: return null,
        genres = count("genreCount") ?: return null,
        playlists = count("playlistCount") ?: return null,
        albumSet = server.string("albumSet")?.takeIf(String::isNotBlank),
    )
}

internal fun parseReaderDulcetLibrary(body: String): DulcetLibraryPageBody {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val library = payload["dulcetLibrary"] as? JsonObject ?: malformed()
    fun count(name: String): Int = library.int(name)?.takeIf { it >= 0 } ?: malformed()
    val showsEverything = when (library.string("shows")) {
        "everything" -> true
        "added" -> false
        else -> null
    }
    val songsByAlbum = mutableSetOf<String>()
    val addedAt = mutableMapOf<Pair<CacheItemKind, String>, Long>()
    for ((name, kind) in listOf("artist" to CacheItemKind.Artist, "album" to CacheItemKind.Album, "song" to CacheItemKind.Track)) {
        library.arrayOrEmpty(name).forEach { element ->
            val item = element as? JsonObject ?: return@forEach
            val id = item.string("id") ?: return@forEach
            item.string("dulcetAdded")?.let(::parseIsoInstantMillis)?.let { addedAt[kind to id] = it }
            if (item["dulcetInLibraryByAlbum"] == JsonPrimitive(true)) songsByAlbum += id
        }
    }
    return DulcetLibraryPageBody(
        libraryClock = library.string("changed")?.takeIf(String::isNotBlank),
        artistCount = count("artistCount"),
        albumCount = count("albumCount"),
        songCount = count("songCount"),
        entities = CacheEntities(
            artists = library.arrayOrEmpty("artist").map { (it as? JsonObject ?: malformed()).readerArtist() }.distinctBy { it.rawId },
            albums = library.arrayOrEmpty("album").map { (it as? JsonObject ?: malformed()).readerAlbum() }.distinctBy { it.rawId },
            tracks = library.arrayOrEmpty("song").map { (it as? JsonObject ?: malformed()).readerTrack(null) }.distinctBy { it.rawId },
        ),
        showsEverything = showsEverything,
        publishesPlaylists = library.readerBoolean("publishesPlaylists") == true,
        playlistSet = library.string("playlistSet")?.takeIf(String::isNotBlank),
        songSet = library.string("songSet")?.takeIf(String::isNotBlank),
        songsByAlbum = songsByAlbum,
        addedAt = addedAt,
        serverTotals = library.serverLibraryTotals(),
    )
}

internal fun parseReaderGenres(body: String): List<String> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val container = payload["genres"] as? JsonObject ?: malformed()
    return container.arrayOrEmpty("genre").mapNotNull { element ->
        (element as? JsonObject ?: malformed()).string("value")?.takeIf(String::isNotBlank)
    }.distinct()
}

internal fun parseReaderSongsByGenre(body: String): List<CacheTrackRecord> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val container = payload["songsByGenre"] as? JsonObject ?: malformed()
    return container.arrayOrEmpty("song").map { (it as? JsonObject ?: malformed()).readerTrack(null) }
}

// A Dulcet API v1 GET /tracks/{trackId} response is the track itself.
private fun JsonObject.lookupV1Track(rawId: String): CacheTrackRecord? {
    if (string("type") != "track" || string("id") != rawId || rawId.isBlank()) return null
    val album = this["album"] as? JsonObject
    val audio = this["audio"] as? JsonObject
    val artists = (this["credits"] as? JsonArray)?.mapNotNull {
        val credit = it as? JsonObject ?: return@mapNotNull null
        if (credit.string("role") != "artist") return@mapNotNull null
        val artist = credit["artist"] as? JsonObject
        val name = credit.string("creditedAs") ?: artist?.string("name") ?: return@mapNotNull null
        CacheCredit(CreditRole.Artist, name, artist?.string("id"))
    }.orEmpty()
    val state = this["userState"] as? JsonObject
    val favorite = state?.string("favoritedAt")
    return CacheTrackRecord(
        rawId = rawId,
        albumRawId = album?.string("id"),
        title = string("title") ?: return null,
        albumTitle = album?.string("title"),
        credits = artists.ifEmpty {
            listOfNotNull(string("artistDisplay")?.let { CacheCredit(CreditRole.Artist, it, null) })
        },
        discNumber = int("discNumber"),
        trackNumber = int("trackNumber"),
        durationMilliseconds = long("durationMs")?.takeIf { it >= 0 },
        sourceContainer = audio?.libraryAudioContainer("container"),
        atmos = audio?.hasAtmosMix() == true,
        trackGainDb = songGainDb(),
        trackPeak = songPeak(),
        sourceSizeBytes = audio?.long("sizeBytes")?.takeIf { it >= 0 },
        sourceBitRateKbps = audio?.int("bitrate")?.div(1_000)?.takeIf { it > 0 },
        artworkKey = (this["artwork"] as? JsonObject)?.string("id"),
        userState = CacheUserState(
            starred = state?.let { favorite != null },
            starredAt = favorite,
            userRating = state.int("rating")?.takeIf { it in 0..10 }?.let { (it + 1) / 2 },
            playCount = state?.long("playCount")?.takeIf { it >= 0 },
            played = state?.string("lastPlayedAt"),
        ),
    )
}

/**
 * What `getSong` or a Dulcet v1 track response says about [rawId], for a download's own metadata (spec §16.13), or null when it
 * has an invalid envelope or a mismatched song identity. Tolerant where the library's strict parsers are not: a download needs only
 * `stream`, so an untagged file or a server's empty field must never make this lookup fail. Each
 * field is kept when it reads and dropped when it does not; a blank `albumId` or `coverArt` is
 * absent, not malformed. The answer is not evidence the file still exists (§16.11 rule 4), so it is
 * written as a song lookup, which never clears `gone`.
 */
internal fun parseLookupSong(body: String, rawId: String): CacheTrackRecord? {
    val root = try {
        LIBRARY_JSON.parseToJsonElement(body) as? JsonObject ?: return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    if ("subsonic-response" !in root) return root.lookupV1Track(rawId)
    val payload = root["subsonic-response"] as? JsonObject ?: return null
    if (payload.string("status") != "ok") return null
    return (payload["song"] as? JsonObject)?.takeIf { it.string("id") == rawId }?.lookupTrack(rawId)
}

/** An OpenSubsonic `song` as [parseLookupSong] reads it. */
internal fun JsonObject.lookupTrack(rawId: String): CacheTrackRecord {
    val song = this
    val title = song.string("title").orEmpty()
    fun lenientId(name: String): String? =
        (song[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank)
    fun <T> tolerant(read: () -> T): T? = try { read() } catch (_: Exception) { null }
    val credits = tolerant { song.readerCredits(CreditRole.Artist) }
        ?: song.string("artist")?.takeIf(String::isNotBlank)
            ?.let { listOf(CacheCredit(CreditRole.Artist, it, lenientId("artistId"))) }
        ?: emptyList()
    return CacheTrackRecord(
        rawId = rawId,
        albumRawId = lenientId("albumId"),
        title = title,
        albumTitle = song.string("album")?.takeIf(String::isNotBlank),
        credits = credits,
        discNumber = song.int("discNumber"),
        trackNumber = song.int("track"),
        durationMilliseconds = tolerant { song.optionalDuration() }?.inWholeMilliseconds,
        sourceContainer = tolerant { song.libraryAudioContainer() },
        atmos = song.hasAtmosMix(),
        trackGainDb = song.songGainDb(),
        trackPeak = song.songPeak(),
        genre = song.string("genre")?.takeIf(String::isNotBlank),
        service = song.string("dulcetService")?.takeIf(String::isNotBlank), isrc = song.streamedIsrc(),
        mayPreload = song.mayPreloadServiceSong(),
        sourceSizeBytes = song.long("size")?.takeIf { it >= 0 },
        sourceBitRateKbps = song.int("bitRate")?.takeIf { it > 0 },
        artworkKey = lenientId("coverArt"),
        added = song.string("created"),
        userState = tolerant { song.readerUserState(withPlays = true) } ?: CacheUserState(),
    )
}

private fun JsonObject.readerUserState(withPlays: Boolean): CacheUserState {
    val starredAt = string("starred")?.takeIf(String::isNotBlank)
    return CacheUserState(
        starred = starredAt != null,
        starredAt = starredAt,
        userRating = int("userRating")?.takeIf { it in 0..5 } ?: 0,
        playCount = if (withPlays) (long("playCount")?.takeIf { it >= 0 } ?: 0L) else null,
        played = if (withPlays) string("played")?.takeIf(String::isNotBlank) else null,
        inLibrary = (get(DULCET_IN_LIBRARY_ATTRIBUTE) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true,
    )
}

private fun JsonObject.readerAlbum(): CacheAlbumRecord = CacheAlbumRecord(
    rawId = requiredOpaqueId("id"),
    title = string("name")?.takeIf(String::isNotBlank) ?: requiredString("title"),
    credits = readerCredits(CreditRole.AlbumArtist),
    year = int("year"),
    genre = string("genre"),
    durationMilliseconds = optionalDuration()?.inWholeMilliseconds,
    songCount = int("songCount")?.takeIf { it >= 0 },
    artworkKey = optionalOpaqueId("coverArt"),
    userState = readerUserState(withPlays = true),
    added = string("created"),
    releaseTypes = arrayOrEmpty("releaseTypes").mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
    originalReleaseDate = readerItemDate("originalReleaseDate"),
    releaseDate = readerItemDate("releaseDate"),
)

/** An OpenSubsonic ItemDate as `YYYY`, `YYYY-MM` or `YYYY-MM-DD`, as far as the server knows it. */
private fun JsonObject.readerItemDate(key: String): String? {
    val date = get(key) as? JsonObject ?: return null
    val year = date.int("year")?.takeIf { it in 1..9999 } ?: return null
    val month = date.int("month")?.takeIf { it in 1..12 }
    val day = date.int("day")?.takeIf { it in 1..31 }
    return year.toString().padStart(4, '0') + (month?.let { "-" + it.toString().padStart(2, '0') } ?: "") +
        (if (month != null) day?.let { "-" + it.toString().padStart(2, '0') } ?: "" else "")
}

internal fun parseReaderAllSongs(body: String): List<CacheTrackRecord> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val result = payload["searchResult3"] as? JsonObject ?: malformed()
    return result.arrayOrEmpty("song").map { (it as? JsonObject ?: malformed()).readerTrack(null) }
}

internal fun parseReaderFoundAlbums(body: String): List<CacheAlbumRecord> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val result = payload["searchResult3"] as? JsonObject ?: malformed()
    return result.arrayOrEmpty("album").map { (it as? JsonObject ?: malformed()).readerAlbum() }
}

internal fun parseReaderRandomSongs(body: String): List<CacheTrackRecord> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val result = payload["randomSongs"] as? JsonObject ?: malformed()
    return result.arrayOrEmpty("song").map { (it as? JsonObject ?: malformed()).readerTrack(null) }
}

internal const val TOP_SONGS_BY_ID = "topSongsByArtistId"

internal fun JsonObject.creditsArtist(artistId: String): Boolean {
    fun JsonObject.id(field: String) = (get(field) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    val ids = (get("artists") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.id("id") }
    val primary = id("artistId")
    return primary == artistId || artistId in ids || (primary == null && ids.isEmpty())
}

internal fun parseReaderTopSongs(body: String, artistId: String?): List<CacheTrackRecord> {
    val payload = parseLibraryEnvelope(body)?.payload ?: malformed()
    val top = payload["topSongs"] as? JsonObject ?: malformed()
    return top.arrayOrEmpty("song").mapNotNull {
        (it as? JsonObject ?: malformed()).takeIf { song -> artistId == null || song.creditsArtist(artistId) }?.readerTrack(null)
    }
}

private fun JsonObject.readerTrack(albumRawId: String?): CacheTrackRecord = CacheTrackRecord(
    rawId = requiredOpaqueId("id"),
    albumRawId = albumRawId ?: optionalOpaqueId("albumId"),
    title = string("title").orEmpty(),
    albumTitle = string("album"),
    credits = readerCredits(CreditRole.Artist),
    discNumber = int("discNumber"),
    trackNumber = int("track"),
    durationMilliseconds = optionalDuration()?.inWholeMilliseconds,
    sourceContainer = libraryAudioContainer(),
    atmos = hasAtmosMix(),
    trackGainDb = songGainDb(),
    trackPeak = songPeak(),
    genre = string("genre")?.takeIf(String::isNotBlank),
    sourceSizeBytes = long("size")?.takeIf { it >= 0 },
    sourceBitRateKbps = int("bitRate")?.takeIf { it > 0 },
    artworkKey = optionalOpaqueId("coverArt"),
    userState = readerUserState(withPlays = true),
    added = string("created"),
)

private fun JsonObject.readerArtist(): CacheArtistRecord = CacheArtistRecord(
    rawId = requiredOpaqueId("id"),
    name = requiredString("name"),
    albumCount = int("albumCount")?.takeIf { it >= 0 },
    artworkKey = optionalOpaqueId("coverArt"),
    added = string("dulcetNewest"),
    userState = readerUserState(withPlays = false).copy(played = string("dulcetPlayed"), playCount = long("dulcetPlays")),
)

private fun JsonObject.readerPlaylist(): CachePlaylistRecord = CachePlaylistRecord(
    rawId = requiredOpaqueId("id"),
    name = requiredString("name"),
    songCount = int("songCount")?.takeIf { it >= 0 },
    durationMilliseconds = optionalDuration()?.inWholeMilliseconds,
    owner = string("owner"),
    artworkKey = optionalOpaqueId("coverArt"),
    comment = string("comment"),
    isPublic = readerBoolean("public"),
    readonly = readerBoolean("readonly"),
    ownerName = string("dulcetOwnerName")?.takeIf(String::isNotBlank),
    inLibrary = readerBoolean("dulcetInLibrary"),
    shared = readerBoolean("dulcetShared"),
    mayRename = readerBoolean("dulcetMayRename"),
    mayPublish = readerBoolean("dulcetMayPublish"),
    mayDelete = readerBoolean("dulcetMayDelete"),
    people = int("dulcetPeople")?.takeIf { it > 1 },
    peopleNames = playlistPeopleNames(),
    isNew = readerBoolean("dulcetNew") == true,
    created = string("created"), changed = string("changed"), played = string("dulcetPlayed"),
)

/** A JSON boolean; a string or number spelling is not one (null: "not stated"). */
private fun JsonObject.readerBoolean(name: String): Boolean? =
    (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private fun JsonObject.readerCredits(role: CreditRole): List<CacheCredit> =
    credit("reader", role).map { CacheCredit(it.role, it.name, it.id?.rawId) }

private fun JsonObject.long(name: String): Long? =
    (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
