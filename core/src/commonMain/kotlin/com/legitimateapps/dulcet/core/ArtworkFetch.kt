package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal enum class ArtworkSizeBucket(val pixels: Int) {
    Px96(96),
    Px256(256),
    Px512(512),
    Px1024(1024),
}

internal data class ArtworkFetchRequest(
    val providerInstanceId: String,
    val artworkKey: String,
    val sizeBucket: ArtworkSizeBucket,
    val normalizedBaseUrl: String,
    val username: String,
    val password: String,
    val allowLocalHttp: Boolean,
) {
    init {
        require(providerInstanceId.isNotBlank())
        require(artworkKey.isNotBlank())
    }

    override fun toString(): String = "ArtworkFetchRequest(<redacted>)"
}

internal sealed interface ArtworkFetchResult {
    /**
     * [freshForSeconds] is how long the server says the image stays current, when it says so for a short while
     * (under [ARTWORK_LASTING_SECONDS]); null means keep it as long as the id. Dulcet Server answers an artist's
     * stand-in (an album cover while a photo may still come) with five minutes, so a device that saved it can ask
     * again rather than show the stand-in for good.
     */
    data class Loaded(val bytes: ByteArray, val freshForSeconds: Long? = null) : ArtworkFetchResult {
        override fun equals(other: Any?): Boolean =
            other is Loaded && bytes.contentEquals(other.bytes) && freshForSeconds == other.freshForSeconds

        override fun hashCode(): Int = bytes.contentHashCode() * 31 + freshForSeconds.hashCode()
    }

    data object Unavailable : ArtworkFetchResult
    data class Failed(val error: DomainError) : ArtworkFetchResult
}

internal data class ArtworkEndpointResponse(
    val statusCode: Int,
    val body: ByteArray,
    val redactedUrl: String,
    val cacheControl: String? = null,
    val retryAfter: String? = null,
)

/** A lifetime at or past this (a day) is treated as lasting: the id, not the clock, says when the image changes. */
internal const val ARTWORK_LASTING_SECONDS = 86_400L

/**
 * The `max-age` of a `Cache-Control` value when it is shorter than [ARTWORK_LASTING_SECONDS]; `no-cache` and
 * `no-store` count as zero. Anything else, absent or unreadable, is null: keep the image under its id.
 */
internal fun artworkFreshForSeconds(cacheControl: String?): Long? {
    val directives = cacheControl?.split(',')?.map { it.trim().lowercase() } ?: return null
    if (directives.any { it == "no-cache" || it == "no-store" }) return 0
    val maxAge = directives.firstOrNull { it.startsWith("max-age=") }?.removePrefix("max-age=")?.trim('"')?.toLongOrNull()
        ?: return null
    return maxAge.coerceAtLeast(0).takeIf { it < ARTWORK_LASTING_SECONDS }
}

internal fun interface ArtworkEndpointTransport {
    suspend fun request(parameters: Map<String, String>): ArtworkEndpointResponse
}

internal class ArtworkFetcher private constructor(
    private val transportFactory: (ArtworkFetchRequest) -> ArtworkEndpointTransport,
) {
    constructor(
        saltSource: SaltSource? = null,
        logSink: LogSink? = null,
        hostResolver: HostResolver = systemHostResolver(),
    ) : this(
        transportFactory = SharedArtworkEndpointTransportFactory(saltSource, logSink, hostResolver)::transportFor,
    )

    internal constructor(transport: ArtworkEndpointTransport) : this({ transport })

    suspend fun fetchWhenReady(request: ArtworkFetchRequest, authorized: () -> Boolean = { true }): ArtworkFetchResult {
        val id = request.providerInstanceId
        val entry = lock.withLock { queues.getOrPut(id) { Entry() }.also { it.users++ } }
        try {
            return entry.queue.load {
                if (authorized()) fetch(request) else ArtworkFetchResult.Failed(DomainError.Transport.Cancelled)
            }
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    entry.users -= 1
                    if (entry.users == 0) queues.remove(id)
                }
            }
        }
    }

    private class Entry {
        val queue = ArtworkQueue()
        var users = 0
    }

    private companion object {
        val lock = Mutex()
        val queues = mutableMapOf<String, Entry>()
    }

    suspend fun fetch(request: ArtworkFetchRequest): ArtworkFetchResult {
        val transport = transportFactory(request)
        return try {
            val response = transport.request(
                mapOf(
                    "id" to request.artworkKey,
                    "size" to request.sizeBucket.pixels.toString(),
                ),
            )
            busyStatus(response.statusCode, response.retryAfter)?.let { return ArtworkFetchResult.Failed(it) }
            if (response.statusCode == 503 && response.retryAfter != null) {
                return ArtworkFetchResult.Failed(DomainError.Server.Busy(parseRetryAfterSeconds(response.retryAfter)))
            }
            when (val envelope = response.body.inspectSubsonicBinaryEnvelope()) {
                is SubsonicBinaryEnvelopeInspection.Error -> {
                    if (envelope.code == ARTWORK_NOT_FOUND_ERROR_CODE) {
                        ArtworkFetchResult.Unavailable
                    } else {
                        ArtworkFetchResult.Failed(
                            AccountConnectionContract.mapSubsonicError(
                                envelope.code,
                                message = "",
                                requestUrl = response.redactedUrl,
                            ),
                        )
                    }
                }
                SubsonicBinaryEnvelopeInspection.Malformed -> ArtworkFetchResult.Failed(
                    DomainError.Protocol.MalformedEnvelope,
                )
                SubsonicBinaryEnvelopeInspection.Unknown,
                SubsonicBinaryEnvelopeInspection.NotEnvelope -> when {
                    response.statusCode == 404 -> ArtworkFetchResult.Unavailable
                    response.statusCode !in 200..299 -> ArtworkFetchResult.Failed(
                        DomainError.Server.Unknown(response.statusCode),
                    )
                    response.body.hasRecognizedArtworkSignature() -> {
                        ArtworkFetchResult.Loaded(response.body, artworkFreshForSeconds(response.cacheControl))
                    }
                    else -> ArtworkFetchResult.Failed(DomainError.Protocol.MalformedEnvelope)
                }
            }
        } catch (_: CancellationException) {
            ArtworkFetchResult.Failed(DomainError.Transport.Cancelled)
        } catch (failure: AuthenticatedEndpointFailure) {
            ArtworkFetchResult.Failed(failure.error)
        } catch (failure: Throwable) {
            ArtworkFetchResult.Failed(mapAccountConnectionFailure(failure))
        } finally {
            (transport as? AutoCloseableArtworkTransport)?.close()
        }
    }
}

/** Tiles, saved covers and the player share the wait. Only one cover tests whether the server is ready again. */
internal class ArtworkQueue(private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic) {
    // A phone's screen of covers at once; more only meets a server that is already busy.
    private val slots = Semaphore(16)
    private val trial = Mutex()
    private class Hold(val until: ComparableTimeMark, val floor: Duration)
    private val hold = MutableStateFlow<Hold?>(null)

    suspend fun load(fetch: suspend () -> ArtworkFetchResult): ArtworkFetchResult {
        suspend fun attempt(expected: Hold?): ArtworkFetchResult? = slots.withPermit {
            if (hold.value !== expected) return@withPermit null
            val result = fetch()
            val error = (result as? ArtworkFetchResult.Failed)?.error
            if (error !is DomainError.Server.Busy) {
                if (expected != null && error == null) hold.compareAndSet(expected, null)
                return@withPermit result
            }
            // Only the trial doubles the pause. Late answers from the same burst can extend it.
            val floor = expected?.let { (it.floor * 2).coerceAtMost(60.seconds) } ?: LIBRARY_BUSY_FLOOR
            val end = clock.markNow() + (error.retryAfter ?: floor).coerceIn(floor, LIBRARY_BUSY_CAP)
            hold.update { old -> Hold(maxOf(old?.until ?: end, end), maxOf(old?.floor ?: floor, floor)) }
            null
        }

        while (true) {
            val result = if (hold.value == null) attempt(null) else trial.withLock {
                val waiting = hold.value ?: return@withLock null
                delay(-waiting.until.elapsedNow())
                attempt(waiting)
            }
            if (result != null) return result
        }
    }
}

private interface AutoCloseableArtworkTransport {
    fun close()
}

/**
 * Reuses one [AuthenticatedEndpointClient] (and its underlying HTTP/2 / keep-alive session) across
 * artwork requests for the same account credentials instead of creating a new session per thumbnail.
 */
private class SharedArtworkEndpointTransportFactory(
    private val saltSource: SaltSource?,
    private val logSink: LogSink?,
    private val hostResolver: HostResolver,
) {
    private class Held(
        val credentials: AuthenticatedEndpointCredentials,
        val client: AuthenticatedEndpointClient,
    ) {
        var requests = 0
        var retired = false
    }

    private val lock = Mutex()
    private var cached: Held? = null

    fun transportFor(request: ArtworkFetchRequest): ArtworkEndpointTransport {
        val credentials = AuthenticatedEndpointCredentials(
            normalizedBaseUrl = request.normalizedBaseUrl,
            username = request.username,
            password = request.password,
            allowLocalHttp = request.allowLocalHttp,
        )
        return ArtworkEndpointTransport { parameters ->
            val held = lock.withLock {
                val current = cached
                if (current != null && current.credentials == credentials) {
                    current
                } else {
                    if (current != null) {
                        current.retired = true
                        if (current.requests == 0) current.client.close()
                    }
                    Held(
                        credentials,
                        AuthenticatedEndpointClient(
                            credentials = credentials,
                            operationName = "artwork.fetch",
                            saltSource = saltSource,
                            logSink = logSink,
                            hostResolver = hostResolver,
                        ),
                    ).also { cached = it }
                }.also { it.requests += 1 }
            }
            try {
                val response = held.client.request("getCoverArt", parameters)
                ArtworkEndpointResponse(
                    statusCode = response.statusCode,
                    body = response.body,
                    redactedUrl = response.redactedUrl,
                    cacheControl = response.headers.cacheControl,
                    retryAfter = response.headers.retryAfter,
                )
            } finally {
                withContext(NonCancellable) {
                    lock.withLock {
                        held.requests -= 1
                        if (held.retired && held.requests == 0) held.client.close()
                    }
                }
            }
        }
    }
}

private const val ARTWORK_NOT_FOUND_ERROR_CODE = 70
private val HEIF_ARTWORK_BRANDS = setOf(
    "avif",
    "avis",
    "heic",
    "heix",
    "hevc",
    "hevx",
    "mif1",
    "msf1",
)

private fun ByteArray.hasRecognizedArtworkSignature(): Boolean =
    size >= 3 && matchesBytes(0, 0xFF, 0xD8, 0xFF) ||
        matchesBytes(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) ||
        matchesAscii(0, "GIF87a") ||
        matchesAscii(0, "GIF89a") ||
        (matchesAscii(0, "RIFF") && matchesAscii(8, "WEBP")) ||
        (size >= 8 && matchesBytes(0, 0x49, 0x49, 0x2A, 0x00)) ||
        (size >= 8 && matchesBytes(0, 0x4D, 0x4D, 0x00, 0x2A)) ||
        (size >= 14 && matchesAscii(0, "BM")) ||
        (size >= 6 && matchesBytes(0, 0x00, 0x00, 0x01, 0x00)) ||
        hasRecognizedHeifBrand()

private fun ByteArray.hasRecognizedHeifBrand(): Boolean {
    if (!matchesAscii(4, "ftyp") || size < 12) return false
    val brand = buildString(4) {
        for (index in 8 until 12) append(this@hasRecognizedHeifBrand[index].toInt().toChar())
    }
    return brand in HEIF_ARTWORK_BRANDS
}
