package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope

/** Exactly one of [tracks] and [error] is populated. */
public class AppleAutoplayOutcome internal constructor(
    public val tracks: List<AppleLibraryTrackDto>?,
    public val error: AppleLibraryBrowseErrorDto?,
    public val retryAfterMilliseconds: Long? = null,
    /** For a station's songs: how many the server sent, readable or not. */
    public val returned: Int = 0,
    /** For a station's songs: the order the server pinned, to send back with the next page. */
    public val session: String? = null,
)

/** Objective-C-compatible completion-handler facade for AutoPlay's track search (§14.8). */
public class AppleAutoplayClient(private val databaseName: String) {
    public constructor() : this("dulcet.db")
    private val scope: CoroutineScope = MainScope()

    public fun startCandidates(
        request: AppleLibraryBrowseRequest,
        seedRawId: String,
        excludedRawIds: List<String>,
        count: Int,
        completion: (AppleAutoplayOutcome) -> Unit,
    ): AppleLibraryBrowseOperation {
        val authorization = AppleLibraryReaderIdentityAuthorization.capture(databaseName, request.providerInstanceId)
        val operation = AppleLibraryOperationImpl(
            scope = scope,
            completion = completion,
            cancelledOutcome = { failed(DomainError.Transport.Cancelled) },
            failureOutcome = { failure -> failed(failure.asLibraryError()) },
        ) {
            val coreRequest = request.toCoreRequest()
            val transport = KtorLibraryEndpointTransport(
                coreRequest,
                saltSource = null,
                logSink = null,
                hostResolver = systemHostResolver(),
                operationName = "playback.autoplay",
            )
            try {
                val tracks = AutoplayCandidateSource(coreRequest.providerInstanceId, transport) {
                    if (authorization.currentToken() == null) throw AuthenticatedEndpointFailure(DomainError.Protocol.ServerIdentityChanged)
                }
                    .candidates(seedRawId, excludedRawIds.toSet(), count)
                AppleAutoplayOutcome(tracks.map(LibraryTrack::toAppleDto), null)
            } finally {
                transport.close()
            }
        }
        operation.start()
        return operation
    }

    /** A station's next songs from its place (§29.4), leaving out [heardRawIds] where it has no order of its own. */
    public fun startStationSongs(
        request: AppleLibraryBrowseRequest,
        station: AppleQueueStationDto,
        heardRawIds: List<String>,
        count: Int,
        /** The artist of the queue's last song, so a page does not open on them again. */
        afterArtist: String?,
        completion: (AppleAutoplayOutcome) -> Unit,
    ): AppleLibraryBrowseOperation {
        val authorization = AppleLibraryReaderIdentityAuthorization.capture(databaseName, request.providerInstanceId)
        val operation = AppleLibraryOperationImpl(
            scope = scope,
            completion = completion,
            cancelledOutcome = { failed(DomainError.Transport.Cancelled) },
            failureOutcome = { failure -> failed(failure.asLibraryError()) },
        ) {
            val coreRequest = request.toCoreRequest()
            val transport = KtorLibraryEndpointTransport(
                coreRequest,
                saltSource = null,
                logSink = null,
                hostResolver = systemHostResolver(),
                operationName = "playback.station",
            )
            try {
                val page = RadioSource(coreRequest.providerInstanceId, transport) {
                    if (authorization.currentToken() == null) throw AuthenticatedEndpointFailure(DomainError.Protocol.ServerIdentityChanged)
                }.songs(station.toStation(), heardRawIds.toSet(), count, afterArtist)
                AppleAutoplayOutcome(page.songs.map(LibraryTrack::toAppleDto), null, returned = page.returned, session = page.session)
            } finally {
                transport.close()
            }
        }
        operation.start()
        return operation
    }

    private fun failed(error: DomainError) = AppleAutoplayOutcome(null, AppleLibraryBrowseErrorDto(error.appleLibraryKind()),
        (error as? DomainError.Server.Busy)?.retryAfter?.inWholeMilliseconds)
}
