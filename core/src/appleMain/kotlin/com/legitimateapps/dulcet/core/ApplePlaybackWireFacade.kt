package com.legitimateapps.dulcet.core

import kotlin.time.Duration.Companion.milliseconds

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import platform.Foundation.NSData
import platform.posix.memcpy

/** Synchronous cancellation handle for an exported playback wire operation. */
public interface ApplePlaybackWireOperation {
    public fun cancel()
}

/** Opaque wrapper around a core-owned resolved plan. */
public class AppleRemotePlaybackPlanDto internal constructor(
    internal val corePlan: RemotePlaybackWirePlan,
) {
    public val playbackSessionId: String get() = corePlan.playbackSessionId.value
    public val attemptId: String get() = corePlan.attemptId.value
    public val requestOriginMarker: String get() = corePlan.requestOriginMarker
    public val deliveryProtocol: String get() = corePlan.deliveryProtocol.name
    public val expectedContainer: String get() = corePlan.expectedContainer.name
    /** Whether the answer is made while it is sent, so no place in it can be asked for. A FLAC the server keeps whole isn't. */
    public val isTranscoded: Boolean get() = corePlan.isTranscoded() && !corePlan.isKeptWhole()
    public val mediaTimeOffsetMilliseconds: Long get() = corePlan.resolutionRequest.legacyTimeOffset?.inWholeMilliseconds ?: 0
    /** The plan asks for the song's Dolby Atmos mix (§29.4); it plays only once the server sent it. */
    public val isAtmos: Boolean get() = corePlan.parameters["rendition"] == "atmos"

    override fun toString(): String = "AppleRemotePlaybackPlanDto(<redacted>)"
}

/** A song and its file as the server describes them: 0 or null when it does not say. */
public class AppleSourceSong internal constructor(song: SourceSong) {
    public val bitRateKbps: Int = song.bitRateKbps ?: 0
    public val sampleRateHz: Int = song.sampleRateHz ?: 0
    public val bitDepth: Int = song.bitDepth ?: 0
    public val channels: Int = song.channels ?: 0
    public val sizeBytes: Long = song.sizeBytes ?: 0L
    public val year: Int = song.year ?: 0
    public val plays: Long = song.plays ?: 0L
    public val genre: String? = song.genre
    public val composer: String? = song.composer
    public val comment: String? = song.comment
    public val addedAtEpochMillis: Long = song.addedAtEpochMillis ?: 0L
    public val playedAtEpochMillis: Long = song.playedAtEpochMillis ?: 0L
}

public class ApplePlaybackResolutionOutcomeDto internal constructor(
    public val plan: AppleRemotePlaybackPlanDto?,
    public val errorKind: String?,
)

/** Signed request material. Its renderer never includes the credential-bearing URL. */
public class ApplePlaybackPreparedRequestDto internal constructor(
    public val url: String,
    public val hostHeader: String?,
    public val rangeHeader: String?,
    public val routeBaseUrl: String = "",
    public val routeGeneration: Long = -1,
    public val routeAttemptGeneration: Long = -1,
    public val authorization: String? = null,
) {
    override fun toString(): String = "ApplePlaybackPreparedRequestDto(<redacted>)"
}

public class ApplePlaybackRequestPreparationOutcomeDto internal constructor(
    public val request: ApplePlaybackPreparedRequestDto?,
    public val errorKind: String?,
)

public class ApplePlaybackValidationOutcomeDto internal constructor(
    public val accepted: Boolean,
    /** Total resource length, or -1 when the response does not establish one. */
    public val contentLength: Long,
    public val supportsByteRanges: Boolean,
    public val errorKind: String?,
    public val refreshReason: String?,
    public val responseShape: String?,
    /** Core-derived Retry-After duration, or -1 when absent/not applicable. */
    public val retryAfterMilliseconds: Long,
    /**
     * The container the accepted response is (an [AudioContainer] name), or null when rejected.
     * It differs from the plan's `expectedContainer` when a server ignored a legacy format hint
     * and sent the original file (spec §12.5); the engine is told what actually arrived.
     */
    public val container: String? = null,
)

public class ApplePlaybackRedirectDecisionDto internal constructor(
    /** `preserve`, `strip`, or `reject`. */
    public val kind: String,
    public val queryItemNamesToStrip: List<String>,
)

/**
 * Objective-C-compatible access to core-owned request construction and validation.
 * Public methods convert every failure to closed DTOs; no Kotlin exception crosses into Swift.
 */
public class ApplePlaybackWireClient(
    private val account: PlaybackEndpointAccount,
) {
    private val scope: CoroutineScope = MainScope()
    /** Every piece of a song needs an address, and at a change of songs the main thread is busy with the screen. */
    private val addresses = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wireClient = PlaybackWireClient(account)
    private val atmosAdvertisement = wireClient.extensions
    private var discovery: Job? = null
    private var mp3Ranges: Boolean? = null

    /** Begin at account configuration. Playback never waits on discovery. */
    public fun discoverAutomaticQuality() {
        if (mp3Ranges != null || discovery?.isActive == true) return
        discovery = scope.launch {
            mp3Ranges = atmosAdvertisement.discover()?.let { 1 in it["dulcetMp3Ranges"].orEmpty() }
        }
    }

    public val supportsAutomaticQuality: Boolean get() = mp3Ranges == true

    public fun isTrackFailure(errorKind: String): Boolean =
        runCatching { playbackFailureOwner(errorKind.toClosedPlaybackDomainError()) == PlaybackFailureOwner.Track }
            .getOrDefault(false)

    private val requestClient = AuthenticatedEndpointClient(
        credentials = AuthenticatedEndpointCredentials(
            normalizedBaseUrl = account.normalizedBaseUrl,
            username = account.username,
            password = account.password,
            allowLocalHttp = account.allowLocalHttp,
        ),
        operationName = "playback.apple-resource",
    )

    /** A background successor has no opening payload yet. Read its catalog rate
     * before choosing a representation, without measuring the prefetch itself. */
    public fun startSourceBitRate(
        rawId: String,
        completion: (Int) -> Unit,
    ): ApplePlaybackWireOperation = ApplePlaybackWireOperationImpl(scope) {
        completion(wireClient.sourceBitRateKbps(rawId) ?: 0)
    }

    /** What Get Info shows of a song beyond what the device knows. Null without an answer. */
    public fun startSourceSong(
        rawId: String,
        completion: (AppleSourceSong?) -> Unit,
    ): ApplePlaybackWireOperation = ApplePlaybackWireOperationImpl(scope) {
        completion(wireClient.sourceSong(rawId)?.let(::AppleSourceSong))
    }

    /**
     * What the mixer behind the server has for the songs that come; null where there is none, or no answer. [mix] is the
     * change the first of them came in with, while it plays from that file.
     */
    public fun startDjRow(
        rawIds: List<String>,
        keep: Int,
        show: Int,
        fromMilliseconds: Long,
        gain: Double,
        mix: String?,
        completion: (DjRow?) -> Unit,
    ): ApplePlaybackWireOperation = ApplePlaybackWireOperationImpl(scope) {
        completion(wireClient.djRow(rawIds, keep, show, fromMilliseconds.milliseconds, gain, mix))
    }

    /** The same songs in the order in which each goes well into the next one, the first staying first; null without an answer. */
    public fun startDjOrder(
        rawIds: List<String>,
        completion: (List<String>?) -> Unit,
    ): ApplePlaybackWireOperation = ApplePlaybackWireOperationImpl(scope) {
        completion(wireClient.djOrder(rawIds))
    }

    public fun startResolve(
        request: PlaybackResolveRequest,
        completion: (ApplePlaybackResolutionOutcomeDto) -> Unit,
    ): ApplePlaybackWireOperation = resolveOperation(request, null, completion)

    public fun startResolveForRouteRecovery(
        request: PlaybackResolveRequest,
        confirmedPositionMilliseconds: Long,
        completion: (ApplePlaybackResolutionOutcomeDto) -> Unit,
    ): ApplePlaybackWireOperation = resolveOperation(request, confirmedPositionMilliseconds.coerceAtLeast(0), completion)

    private fun resolveOperation(
        request: PlaybackResolveRequest,
        confirmedPositionMilliseconds: Long?,
        completion: (ApplePlaybackResolutionOutcomeDto) -> Unit,
    ): ApplePlaybackWireOperation = ApplePlaybackWireOperationImpl(scope) {
        val outcome = try {
            // A song is asked for in Atmos only from a server that serves mixes (§29.4).
            val request = atmosAdvertisement.gate(request)
            val resolved = if (confirmedPositionMilliseconds == null) wireClient.resolve(request)
                else wireClient.resolveForRouteRecovery(request, confirmedPositionMilliseconds.milliseconds)
            when (val result = resolved) {
                is PlaybackResolutionResult.Resolved -> ApplePlaybackResolutionOutcomeDto(
                    plan = AppleRemotePlaybackPlanDto(result.plan),
                    errorKind = null,
                )
                is PlaybackResolutionResult.Failed -> ApplePlaybackResolutionOutcomeDto(
                    plan = null,
                    errorKind = result.error.wireErrorKind(),
                )
            }
        } catch (_: CancellationException) {
            ApplePlaybackResolutionOutcomeDto(null, "cancelled")
        } catch (failure: Throwable) {
            ApplePlaybackResolutionOutcomeDto(
                null,
                mapAccountConnectionFailure(failure).applePlaybackErrorKind(),
            )
        }
        completion(outcome)
    }

    public fun startPrepareRequest(
        plan: AppleRemotePlaybackPlanDto,
        rangeStart: Long,
        rangeEndInclusive: Long,
        completion: (ApplePlaybackRequestPreparationOutcomeDto) -> Unit,
    ): ApplePlaybackWireOperation = ApplePlaybackWireOperationImpl(addresses) {
        val outcome = try {
            val prepared = prepareResourceRequest(
                plan.corePlan,
                PlaybackByteRange(rangeStart, rangeEndInclusive),
            )
            ApplePlaybackRequestPreparationOutcomeDto(
                request = ApplePlaybackPreparedRequestDto(
                    prepared.url,
                    prepared.hostHeader,
                    prepared.rangeHeader,
                    prepared.routeBaseUrl,
                    prepared.routeGeneration ?: -1,
                    prepared.routeAttemptGeneration ?: -1,
                    prepared.authorization,
                ),
                errorKind = null,
            )
        } catch (_: CancellationException) {
            ApplePlaybackRequestPreparationOutcomeDto(null, "cancelled")
        } catch (failure: AuthenticatedEndpointFailure) {
            ApplePlaybackRequestPreparationOutcomeDto(
                null,
                failure.error.applePlaybackErrorKind(),
            )
        } catch (failure: LocalHttpPolicyFailure) {
            ApplePlaybackRequestPreparationOutcomeDto(
                null,
                failure.error.applePlaybackErrorKind(),
            )
        } catch (failure: Throwable) {
            ApplePlaybackRequestPreparationOutcomeDto(
                null,
                mapAccountConnectionFailure(failure).applePlaybackErrorKind(),
            )
        }
        completion(outcome)
    }

    /**
     * The request the Apple resource loader sends for one byte range: the plan's own request, which
     * never carries `estimateContentLength` (spec §12.5, §28 2026-10-04). Navidrome declares a cold
     * transcode's estimate as an HTTP Content-Length and refuses any write that would cross it, so
     * when the estimate is short of the real body the response stops at an arbitrary earlier write
     * and ends exactly as a complete body under an overshooting estimate does; no client can tell
     * the two apart. Without the flag the same cold transcode arrives complete as a chunked 200, and
     * a cached one answers ranges with an exact total.
     */
    internal suspend fun prepareResourceRequest(
        plan: RemotePlaybackWirePlan,
        range: PlaybackByteRange,
    ): AuthenticatedEndpointPreparedRequest = requestClient.prepareGetRequest(
        endpoint = plan.endpoint,
        parameters = plan.parameters,
        options = AuthenticatedEndpointRequestOptions(range.render()),
    )

    @OptIn(ExperimentalForeignApi::class)
    public fun validateResponse(
        plan: AppleRemotePlaybackPlanDto,
        statusCode: Int,
        contentType: String?,
        contentLength: Long,
        retryAfter: String?,
        acceptRanges: String?,
        contentRange: String?,
        body: NSData,
        requestedRangeStart: Long,
        requestedRangeEndInclusive: Long,
        requiresAudioSignature: Boolean,
    ): ApplePlaybackValidationOutcomeDto = try {
        val bytes = body.toByteArray()
        val headers = AuthenticatedEndpointResponseHeaders(
            contentType = contentType,
            // Every length is exact: the loader's request never asks for an estimate
            // (prepareResourceRequest), so a body short of its declared length is truncation.
            contentLength = contentLength.takeIf { it >= 0 }?.let(PlaybackContentLength::Exact),
            retryAfter = retryAfter,
            acceptRanges = acceptRanges,
            contentRange = contentRange,
        )
        val response = AuthenticatedEndpointResponse(
            statusCode = statusCode,
            body = bytes,
            redactedUrl = "<redacted-url>",
            headers = headers,
            requestTrace = syntheticApplePlaybackTrace(),
        )
        val validation = PlaybackStreamValidator.validate(
            response,
            plan.corePlan.acceptedContainers(),
            requiresAudioSignature,
        )
        if (validation is PlaybackStreamValidationResult.Failure) {
            val expired = statusCode == 400 &&
                plan.corePlan.path == PlaybackDeliveryPath.ExtensionTranscode
            return ApplePlaybackValidationOutcomeDto(
                accepted = false,
                contentLength = -1,
                supportsByteRanges = false,
                errorKind = validation.error.wireErrorKind(),
                refreshReason = when {
                    statusCode == 401 -> "Unauthorized"
                    expired -> "Expired"
                    else -> "ValidationFailed"
                },
                responseShape = validation.shape.name,
                retryAfterMilliseconds = (validation.error as? DomainError.Server.Busy)
                    ?.retryAfter
                    ?.inWholeMilliseconds
                    ?: -1,
            )
        }
        validation as PlaybackStreamValidationResult.Audio
        val range = PlaybackByteRange(requestedRangeStart, requestedRangeEndInclusive)
        val totalLength = validateAppleRangeAndTotalLength(
            statusCode = statusCode,
            contentRange = contentRange,
            declaredContentLength = validation.contentLength,
            bodyLength = bytes.size.toLong(),
            requestedRange = range,
        ) ?: return ApplePlaybackValidationOutcomeDto(
            accepted = false,
            contentLength = -1,
            supportsByteRanges = false,
            errorKind = "protocol",
            refreshReason = "ValidationFailed",
            responseShape = PlaybackErrorResponseShape.UnexpectedSuccessfulPayload.name,
            retryAfterMilliseconds = -1,
        )
        ApplePlaybackValidationOutcomeDto(
            accepted = true,
            contentLength = totalLength,
            supportsByteRanges = validation.supportsByteRanges,
            errorKind = null,
            refreshReason = null,
            responseShape = null,
            retryAfterMilliseconds = -1,
            container = validation.container.name,
        )
    } catch (_: Throwable) {
        ApplePlaybackValidationOutcomeDto(
            accepted = false,
            contentLength = -1,
            supportsByteRanges = false,
            errorKind = "protocol",
            refreshReason = "ValidationFailed",
            responseShape = PlaybackErrorResponseShape.UnexpectedSuccessfulPayload.name,
            retryAfterMilliseconds = -1,
        )
    }

    /**
     * Validate only a cold, exact-framed 200 prefix before incremental native delivery. The
     * transport still owns the terminal framing check and validateResponse checks the full body.
     * No length is invented for a close-delimited or unknown-length transcode.
     */
    public fun validateResponsePrefix(
        plan: AppleRemotePlaybackPlanDto,
        statusCode: Int,
        contentType: String?,
        contentLength: Long,
        body: NSData,
        acceptRanges: String? = null,
        contentRange: String? = null,
    ): ApplePlaybackValidationOutcomeDto = try {
        val bytes = body.toByteArray()
        val response = AuthenticatedEndpointResponse(
            statusCode = statusCode, body = bytes, redactedUrl = "<redacted-url>",
            headers = AuthenticatedEndpointResponseHeaders(contentType = contentType,
                contentLength = null, retryAfter = null, acceptRanges = acceptRanges, contentRange = contentRange),
            requestTrace = syntheticApplePlaybackTrace(),
        )
        val validation = PlaybackStreamValidator.validate(response, plan.corePlan.acceptedContainers())
        if (validation is PlaybackStreamValidationResult.Failure && bytes.size.toLong() == contentLength) {
            // The whole answer, and it is an error: it keeps its name, so a song that is gone is skipped (§12.12).
            ApplePlaybackValidationOutcomeDto(false, -1, false, validation.error.wireErrorKind(), "ValidationFailed",
                validation.shape.name, -1)
        } else if (statusCode != 200 || contentLength <= 0 || bytes.isEmpty() || bytes.size > 4_096 || bytes.size > contentLength ||
            validation !is PlaybackStreamValidationResult.Audio) {
            ApplePlaybackValidationOutcomeDto(false, -1, false, "protocol", "ValidationFailed",
                PlaybackErrorResponseShape.UnexpectedSuccessfulPayload.name, -1)
        } else {
            ApplePlaybackValidationOutcomeDto(true, contentLength, validation.supportsByteRanges, null, null, null, -1,
                validation.container.name)
        }
    } catch (_: Throwable) {
        ApplePlaybackValidationOutcomeDto(false, -1, false, "protocol", "ValidationFailed",
            PlaybackErrorResponseShape.UnexpectedSuccessfulPayload.name, -1)
    }

    public fun evaluateRedirect(
        sourceUrl: String,
        proposedUrl: String,
        redirectsAlreadyFollowed: Int,
    ): ApplePlaybackRedirectDecisionDto = try {
        when (
            val decision = AccountConnectionContract.redirectDecision(
                sourceUrl,
                proposedUrl,
                redirectsAlreadyFollowed,
            )
        ) {
            RedirectPolicyDecision.PreserveCredentials ->
                ApplePlaybackRedirectDecisionDto("preserve", emptyList())
            is RedirectPolicyDecision.Reject -> if (
                decision.reason == RedirectRejectionReason.CrossOrigin
            ) {
                ApplePlaybackRedirectDecisionDto("strip", listOf("u", "t", "s"))
            } else {
                ApplePlaybackRedirectDecisionDto("reject", emptyList())
            }
        }
    } catch (_: Throwable) {
        ApplePlaybackRedirectDecisionDto("reject", emptyList())
    }

    /** Report only a captured transport failure; semantic/auth/429 errors never cycle routes. */
    public fun startReportRouteFailure(
        routeBaseUrl: String, routeGeneration: Long, routeAttemptGeneration: Long,
        completion: () -> Unit,
    ): ApplePlaybackWireOperation = ApplePlaybackWireOperationImpl(scope) {
        ConnectionRouteRegistry.reportCapturedFailure(account.normalizedBaseUrl, account.username,
            routeBaseUrl, routeGeneration, routeAttemptGeneration)
        completion()
    }

    /** Monotonic native execution budget; route admission never resets server retry policy. */
    public fun routeRecoveryRetryDelay(errorKind: String, elapsedMilliseconds: Long, previousDelayMilliseconds: Long): Long {
        val error = when (errorKind) {
            "transport", "tlsUntrusted" -> DomainError.Transport.Unreachable
            "timeout" -> DomainError.Transport.Timeout
            else -> return -1
        }
        val decision = PlaybackRetryPolicy.decide(error, previousDelayMilliseconds.milliseconds,
            kotlin.time.Duration.ZERO, elapsedMilliseconds.coerceAtLeast(0).milliseconds)
        return (decision as? PlaybackRetryDecision.RetryAfter)?.delay?.inWholeMilliseconds ?: -1
    }

    public val connectionsEnrolled: Boolean
        get() = ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)

    public fun isPreparedRequestCurrent(routeBaseUrl: String, routeGeneration: Long): Boolean =
        ConnectionRequestAuthorization.isCurrent(account.normalizedBaseUrl, account.username,
            routeBaseUrl, routeGeneration.takeIf { it >= 0 })

    /** Request-scoped redirect guard; another admitted route needs a fresh request. */
    public fun evaluateScopedRedirect(
        routeBaseUrl: String,
        routeGeneration: Long,
        sourceUrl: String,
        proposedUrl: String,
        redirectsAlreadyFollowed: Int,
    ): ApplePlaybackRedirectDecisionDto {
        if (!isPreparedRequestCurrent(routeBaseUrl, routeGeneration)) return ApplePlaybackRedirectDecisionDto("reject", emptyList())
        if (!ConnectionRouteRegistry.isEnrolled(account.normalizedBaseUrl, account.username)) {
            return evaluateRedirect(sourceUrl, proposedUrl, redirectsAlreadyFollowed)
        }
        if (!routeBaseUrl.startsWith("https://") ||
            ConnectionResourcePolicy.resolve(routeBaseUrl, sourceUrl) == null ||
            ConnectionResourcePolicy.resolve(routeBaseUrl, proposedUrl) == null
        ) return ApplePlaybackRedirectDecisionDto("reject", emptyList())
        return evaluateRedirect(sourceUrl, proposedUrl, redirectsAlreadyFollowed)
    }

    /**
     * §12.8: may this plan be preloaded now? Direct play always may; a transcoded preload only while
     * the learned per-server budget has a slot beside current playback.
     */
    public fun mayPreload(
        plan: AppleRemotePlaybackPlanDto,
        currentPlaybackIsTranscoded: Boolean,
    ): Boolean = try {
        wireClient.transcodeBudget.maySchedule(
            purpose = PlaybackWireRequestPurpose.Preload,
            isTranscoded = plan.corePlan.isTranscoded(),
            active = ActiveTranscodeCounts(currentPlayback = if (currentPlaybackIsTranscoded) 1 else 0),
        )
    } catch (_: Throwable) {
        false
    }

    /**
     * Records that a preload failed. A `serverBusy` on a transcoded preload drops this server's
     * budget to one for the rest of the client's life, so transcoded preloads stop (§12.8).
     */
    public fun observePreloadFailure(plan: AppleRemotePlaybackPlanDto, errorKind: String) {
        try {
            if (errorKind != "serverBusy") return
            wireClient.transcodeBudget.observeFailure(
                purpose = PlaybackWireRequestPurpose.Preload,
                isTranscoded = plan.corePlan.isTranscoded(),
                error = DomainError.Server.Busy(null),
            )
        } catch (_: Throwable) {
            // Budget bookkeeping must never throw across the boundary.
        }
    }

    /** The learned per-server transcode budget, for diagnostics and tests. */
    public val maximumConcurrentTranscodes: Int
        get() = wireClient.transcodeBudget.maximumConcurrentTranscodes

    public fun close() {
        discovery?.cancel()
        requestClient.close()
        wireClient.close()
    }
}

private class ApplePlaybackWireOperationImpl(
    scope: CoroutineScope,
    block: suspend () -> Unit,
) : ApplePlaybackWireOperation {
    private val job: Job = scope.launch(start = CoroutineStart.LAZY) { block() }

    init {
        scope.launch { job.start() }
    }

    override fun cancel() {
        job.cancel()
    }
}

internal fun validateAppleRangeAndTotalLength(
    statusCode: Int,
    contentRange: String?,
    declaredContentLength: PlaybackContentLength?,
    bodyLength: Long,
    requestedRange: PlaybackByteRange,
): Long? {
    if (bodyLength <= 0) return null
    val requestedEnd = requestedRange.endInclusive ?: return null
    if (statusCode == 206) {
        val match = CONTENT_RANGE_PATTERN.matchEntire(contentRange?.trim().orEmpty()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].toLongOrNull() ?: return null
        if (
            start != requestedRange.start ||
            end < start ||
            end > requestedEnd ||
            end - start + 1 != bodyLength ||
            total <= end
        ) {
            return null
        }
        return total
    }
    if (statusCode in 200..299 && requestedRange.start == 0L) {
        return when (declaredContentLength) {
            null -> bodyLength
            is PlaybackContentLength.Exact ->
                declaredContentLength.byteCount.takeIf { it == bodyLength }
            // Nothing on this path produces an estimate: validateResponse maps every declared
            // length to Exact. Were one to arrive, no body is accepted under it, short or not.
            is PlaybackContentLength.Estimated -> null
        }
    }
    return null
}

private fun syntheticApplePlaybackTrace(): RequestTrace = RequestTrace.observed(
    endpoint = "playback-resource",
    method = "GET",
    redactedUrl = "<redacted-url>",
    authenticationLocation = AuthenticationLocation.Query,
    queryAuthenticationParameters = setOf(
        AuthenticationParameter.Username,
        AuthenticationParameter.SaltedToken,
        AuthenticationParameter.Salt,
    ),
    formAuthenticationParameters = emptySet(),
    channels = emptySet(),
    requestedProtocolVersion = AccountConnectionContract.protocolVersion,
    saltFingerprint = null,
)

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    if (length == 0UL) return ByteArray(0)
    val result = ByteArray(length.toInt())
    result.usePinned { pinned ->
        memcpy(pinned.addressOf(0), bytes, length)
    }
    return result
}

/**
 * The Apple shell's spelling of a playback failure. It is relayed back through
 * `ApplePlaybackQueueClient.recordFailed*`, so every distinction §12.12 classifies on survives
 * the round trip: a Server code, the two item-content failures, and an unsupported capability each
 * keep their own spelling. Collapsing them turned a server's refusal into "no playable source",
 * which would be skipped past as the track's own.
 */
internal fun DomainError.applePlaybackErrorKind(): String = when (this) {
    DomainError.Transport.Cancelled -> "cancelled"
    DomainError.Transport.Timeout,
    DomainError.Transport.Unreachable,
    -> "transport"
    is DomainError.Security.TlsUntrusted -> "tlsUntrusted"
    is DomainError.Security -> "security"
    DomainError.Auth.InvalidCredentials -> "authentication"
    DomainError.Auth.Forbidden -> "forbidden"
    is DomainError.Auth -> "authentication"
    is DomainError.Server.Busy -> "serverBusy"
    is DomainError.Server.Known -> "$SERVER_KNOWN_KIND:$code"
    is DomainError.Server.Unknown -> "$SERVER_UNKNOWN_KIND:$code"
    // Playback names a bare HTTP status Unknown with the status as its code, so a library path's
    // HttpStatus is spelled the same way and round-trips to the same §12.12 owner.
    is DomainError.Server.HttpStatus -> "$SERVER_UNKNOWN_KIND:$status"
    is DomainError.Protocol.UnexpectedContentType ->
        "$UNEXPECTED_CONTENT_TYPE_KIND:${actual.name}:${expected.name}"
    DomainError.Protocol.UnexpectedBinary -> UNEXPECTED_BINARY_KIND
    // Item-scoped, as §12.12 classifies it (the item's own answer is too large), so it travels as
    // the shell's existing item-scoped spelling rather than "protocol", which comes back as a
    // malformed envelope and would stop the queue. Playback never raises it today.
    DomainError.Protocol.TooLarge -> "unsupportedPlan"
    is DomainError.Protocol -> "protocol"
    DomainError.Playback.NoPlayableSource -> "unsupportedPlan"
    is DomainError.Input.InvalidServerUrl -> "protocol"
    is DomainError.CapabilityUnsupported -> "$CAPABILITY_UNSUPPORTED_KIND:${featureId.name}"
}

internal const val SERVER_KNOWN_KIND = "serverKnown"
internal const val SERVER_UNKNOWN_KIND = "serverUnknown"
internal const val UNEXPECTED_CONTENT_TYPE_KIND = "unexpectedContentType"
internal const val UNEXPECTED_BINARY_KIND = "unexpectedBinary"
internal const val CAPABILITY_UNSUPPORTED_KIND = "capabilityUnsupported"

private val CONTENT_RANGE_PATTERN = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)

private fun DomainError.wireErrorKind(): String = if (isGatewayFailure) "transport" else applePlaybackErrorKind()
