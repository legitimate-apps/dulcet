package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** Synchronous cancellation handle for one Apple server-search page. */
public interface AppleSearchOperation {
    public fun cancel()
}

/** Credential-bearing search input copied from Swift and never rendered or logged. */
public class AppleSearchPageRequest(
    public val providerInstanceId: String,
    public val normalizedBaseUrl: String,
    public val username: String,
    public val password: String,
    public val allowLocalHttp: Boolean,
    public val query: String,
    public val artistCount: Int,
    public val artistOffset: Int,
    public val albumCount: Int,
    public val albumOffset: Int,
    public val trackCount: Int,
    public val trackOffset: Int,
) {
    override fun toString(): String = "AppleSearchPageRequest(<redacted>)"
}

public class AppleSearchCreditDto internal constructor(
    public val role: String,
    public val name: String,
    public val providerInstanceId: String?,
    public val rawId: String?,
)

public class AppleSearchResultItemDto internal constructor(
    public val providerInstanceId: String,
    public val rawId: String,
    public val type: String,
    public val title: String,
    public val credits: List<AppleSearchCreditDto>,
    public val albumTitle: String?,
    public val year: Int?,
    public val durationMilliseconds: Long?,
    public val discNumber: Int?,
    public val trackNumber: Int?,
    public val sourceContainer: String?,
    public val mediaSourceId: String?,
    public val artworkKey: String?,
    public val albumRawId: String?,
    public val atmos: Boolean = false,
    public val trackGainDb: Double? = null,
    public val trackPeak: Double? = null,
)

public class AppleSearchPageDto internal constructor(
    public val results: List<AppleSearchResultItemDto>,
    public val artistResultCount: Int,
    public val albumResultCount: Int,
    public val trackResultCount: Int,
    public val artistConsumedRowCount: Int,
    public val albumConsumedRowCount: Int,
    public val trackConsumedRowCount: Int,
    public val artistHasMore: Boolean,
    public val albumHasMore: Boolean,
    public val trackHasMore: Boolean,
)

/** A closed presentation discriminator containing no server text or URL. */
public class AppleSearchErrorDto internal constructor(public val kind: String)

/** Exactly one of [page] and [error] is populated. */
public class AppleSearchOutcome internal constructor(
    public val page: AppleSearchPageDto?,
    public val error: AppleSearchErrorDto?,
)

/** Objective-C-compatible completion-handler facade for one read-through search page. */
public class AppleSearchClient internal constructor(
    private val search: ServerSearch,
) {
    public constructor() : this(ServerSearch())

    private val scope: CoroutineScope = MainScope()

    public fun startSearch(
        request: AppleSearchPageRequest,
        authority: AppleServerIdentityAccess,
        completion: (AppleSearchOutcome) -> Unit,
    ): AppleSearchOperation {
        val operation = AppleSearchOperationImpl(scope, search, request, authority, completion)
        operation.start()
        return operation
    }
}

private class AppleSearchOperationImpl(
    private val scope: CoroutineScope,
    private val search: ServerSearch,
    private val request: AppleSearchPageRequest,
    private val authority: AppleServerIdentityAccess,
    private val completion: (AppleSearchOutcome) -> Unit,
) : AppleSearchOperation {
    private var delivered = false
    private val job: Job = scope.launch(start = CoroutineStart.LAZY) {
        val result = try {
            val page = request.toCoreRequest()
            suspend fun ask(): SearchPageResult {
                if (!authority.authorized) return SearchPageResult.Failed(DomainError.Transport.Cancelled)
                return search.search(page)
            }
            // Bounds only the asking again: an answer that is merely slow is still taken.
            val deadline = TimeSource.Monotonic.markNow() + LibrarySearchConfig().serverAnswerDeadlineMillis.milliseconds
            var answer = ask()
            var floor = LIBRARY_BUSY_FLOOR
            while (answer is SearchPageResult.Failed) {
                val busy = answer.error as? DomainError.Server.Busy ?: break
                val wait = (busy.retryAfter ?: floor).coerceIn(floor, LIBRARY_BUSY_CAP)
                if ((deadline - wait).hasPassedNow()) break
                delay(wait)
                floor *= 2
                answer = ask()
            }
            answer
        } catch (_: CancellationException) {
            SearchPageResult.Failed(DomainError.Transport.Cancelled)
        } catch (failure: Throwable) {
            SearchPageResult.Failed(mapAccountConnectionFailure(failure))
        }
        deliver(result.toAppleOutcome())
    }.also { operationJob ->
        operationJob.invokeOnCompletion { failure ->
            if (failure is CancellationException) {
                scope.launch {
                    deliver(SearchPageResult.Failed(DomainError.Transport.Cancelled).toAppleOutcome())
                }
            }
        }
    }

    fun start() {
        scope.launch { job.start() }
    }

    override fun cancel() {
        job.cancel()
    }

    private fun deliver(outcome: AppleSearchOutcome) {
        if (delivered) return
        delivered = true
        completion(outcome)
    }
}

private fun AppleSearchPageRequest.toCoreRequest(): SearchPageRequest = SearchPageRequest(
    providerInstanceId = providerInstanceId,
    normalizedBaseUrl = normalizedBaseUrl,
    username = username,
    password = password,
    allowLocalHttp = allowLocalHttp,
    query = query,
    artistCount = artistCount,
    artistOffset = artistOffset,
    albumCount = albumCount,
    albumOffset = albumOffset,
    trackCount = trackCount,
    trackOffset = trackOffset,
)

// Internal, not private, so `AppleSearchFacadeTest` can pin the per-kind counts crossing to Swift.
internal fun SearchPageResult.toAppleOutcome(): AppleSearchOutcome = when (this) {
    is SearchPageResult.Loaded -> AppleSearchOutcome(page.toAppleDto(), null)
    is SearchPageResult.Failed -> AppleSearchOutcome(null, AppleSearchErrorDto(error.appleSearchKind()))
}

private fun SearchPage.toAppleDto(): AppleSearchPageDto = AppleSearchPageDto(
    results = results.map { result ->
        AppleSearchResultItemDto(
            providerInstanceId = result.id.providerInstanceId,
            rawId = result.id.rawId,
            type = result.type.name,
            title = result.title,
            credits = result.credits.map { credit ->
                AppleSearchCreditDto(
                    role = credit.role.name,
                    name = credit.name,
                    providerInstanceId = credit.id?.providerInstanceId,
                    rawId = credit.id?.rawId,
                )
            },
            albumTitle = result.albumTitle,
            year = result.year,
            durationMilliseconds = result.duration?.inWholeMilliseconds,
            discNumber = result.discNumber,
            trackNumber = result.trackNumber,
            sourceContainer = result.sourceContainer?.name,
            atmos = result.atmos,
            trackGainDb = result.trackGainDb, trackPeak = result.trackPeak,
            mediaSourceId = result.mediaSourceId,
            artworkKey = result.artworkKey,
            albumRawId = result.albumRawId,
        )
    },
    artistResultCount = artistResultCount,
    albumResultCount = albumResultCount,
    trackResultCount = trackResultCount,
    artistConsumedRowCount = artistConsumedRowCount,
    albumConsumedRowCount = albumConsumedRowCount,
    trackConsumedRowCount = trackConsumedRowCount,
    artistHasMore = artistHasMore,
    albumHasMore = albumHasMore,
    trackHasMore = trackHasMore,
)

private fun DomainError.appleSearchKind(): String = when (this) {
    DomainError.Transport.Cancelled -> "cancelled"
    DomainError.Transport.Timeout -> "timeout"
    DomainError.Transport.Unreachable -> "unreachable"
    is DomainError.Security.TlsUntrusted -> "tlsUntrusted"
    is DomainError.Security -> "security"
    is DomainError.Auth -> "authentication"
    is DomainError.Protocol -> "protocol"
    is DomainError.Server.Busy -> "busy"
    is DomainError.Server -> "server"
    is DomainError.Playback -> "playback"
    is DomainError.Input.InvalidServerUrl -> "input"
    is DomainError.CapabilityUnsupported -> "capability"
}
