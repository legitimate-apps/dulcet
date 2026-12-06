import Foundation
import Testing
@testable import DulcetKit

@Suite
struct OfflineLibraryResourceTests {
    @Test func validatedRangeTeeUsesOneRequestAndReturnsSameBytesAndOperation() {
        let bytes = Data("ID3validated-audio".utf8)
        let source = OfflineResourceStub(outcome: .loaded(data: bytes, contentInformation:
            .init(contentLength: 7_000, supportsByteRanges: true, container: .mp3)))
        let observed = OfflineObservations()
        let tee = DulcetCachingPlaybackResource(source: source) { request, data, information in
            observed.record(request: request, data: data, length: information.contentLength)
        }
        let request = DulcetPlaybackResourceLoadRequest(range: .init(start: 256, endInclusive: 512), requiresAudioSignature: false)
        let operation = tee.load(request) { outcome in
            if case let .loaded(data, information) = outcome {
                #expect(data == bytes)
                #expect(information.contentLength == 7_000)
            } else { Issue.record("tee changed successful playback result") }
        }
        #expect(source.requests == [request])
        #expect(observed.count == 1)
        #expect(observed.bytes == bytes)
        #expect(observed.offset == 256)
        #expect(operation === source.operation)
        operation.cancel()
        #expect(source.operation.cancelled)
    }

    @Test func rejectedAndCancelledResponsesNeverBecomeCacheBytes() {
        for result in [DulcetPlaybackResourceLoadOutcome.failed(error: .unexpectedBinary, refreshReason: .validationFailed), .cancelled] {
            let source = OfflineResourceStub(outcome: result)
            let observed = OfflineObservations()
            let tee = DulcetCachingPlaybackResource(source: source) { request, data, information in
                observed.record(request: request, data: data, length: information.contentLength)
            }
            _ = tee.load(.init(range: .init(start: 0, endInclusive: 99), requiresAudioSignature: true)) { outcome in
                switch outcome {
                case .failed(error: .unexpectedBinary, refreshReason: .validationFailed), .cancelled: break
                default: Issue.record("cache wrapper changed failure")
                }
            }
            #expect(observed.count == 0)
            #expect(source.requests.count == 1)
        }
    }

    @Test func progressiveWholeRepresentationCachesEvenWhenSubscriberCancelsEarly() {
        let fullBytes = Data("ID3transcoded-cellular-stream-payload".utf8)
        let info = DulcetPlaybackContentInformation(
            contentLength: Int64(fullBytes.count),
            supportsByteRanges: false,
            container: .mp3
        )
        let source = ProgressiveWholeBodyStub()
        let observed = OfflineObservations()
        let tee = DulcetCachingPlaybackResource(source: source) { request, data, information in
            observed.record(request: request, data: data, length: information.contentLength)
        }
        let op = tee.loadProgressively(
            .init(range: .init(start: 0, endInclusive: 15), requiresAudioSignature: true),
            receive: { _, _ in },
            completion: { _ in }
        )
        // AVFoundation routinely cancels speculative reads before EOF.
        op.cancel()
        // When the single HTTP 200 transcoded transfer finishes and validates, the whole body is still observed.
        source.deliverValidatedWholeBody(fullBytes, information: info)
        #expect(observed.count == 1)
        #expect(observed.offset == 0)
        #expect(observed.bytes == fullBytes)
    }

    @Test func missingFileStateIsNeverLocallyPlayableAndShowsFailureIndicator() {
        #expect(!DulcetDownloadState.missingFile.isLocallyPlayable)
        #expect(DulcetDownloadIndicator(.missingFile) == .failed)
        let track = DulcetTrack(
            id: DulcetProviderItemID(providerInstanceID: "p", rawID: "missing-1"),
            title: "Missing Track",
            credits: [],
            albumTitle: "Album",
            discNumber: 1,
            trackNumber: 1,
            duration: .seconds(120),
            mediaSourceID: nil,
            artwork: DulcetArtwork(seed: "m", palette: .indigoCoral),
            downloadState: .missingFile
        )
        let toDownload = DulcetPresentationStore.tracksToDownload([track]) { _ in .missingFile }
        #expect(toDownload.map(\.id) == [track.id])
    }

    @Test @MainActor func downloadActionOffersRemoveDownloadOfflineAndReDownloadOnline() {
        let trackID = DulcetProviderItemID(providerInstanceID: "p", rawID: "t-1")
        let track = DulcetTrack(
            id: trackID,
            title: "Track One",
            credits: [],
            albumTitle: "Album",
            discNumber: 1,
            trackNumber: 1,
            duration: .seconds(120),
            mediaSourceID: nil,
            artwork: DulcetArtwork(seed: "t", palette: .indigoCoral)
        )
        let source = DownloadActionTestSource(state: .downloaded)
        let store = DulcetPresentationStore(source: source)

        // Downloaded song always offers Remove Download (even if row is marked offline).
        let removeAction = store.downloadAction(for: track, unavailableOffline: true)
        #expect(removeAction != nil)
        removeAction?()
        #expect(source.actions == [.removeDownloads([trackID])])

        // Missing file offers Download Again online, never offline.
        source.actions = []
        source.state = .missingFile
        let onlineRedownload = store.downloadAction(for: track, unavailableOffline: false)
        #expect(onlineRedownload != nil)
        onlineRedownload?()
        #expect(source.actions == [.requestDownload(track)])
        #expect(store.downloadAction(for: track, unavailableOffline: true) == nil)
    }

    @Test @MainActor func waitingForWiFiStateShowsWaitingReasonAndOffersDownloadNow() {
        #expect(DulcetDownloadState.waitingForWiFi.isLocallyPlayable == false)
        let indicator = DulcetDownloadIndicator(.waitingForWiFi)
        #expect(indicator == .waitingForWiFi)
        #expect(indicator?.systemImage == "wifi")

        let trackID = DulcetProviderItemID(providerInstanceID: "p", rawID: "auto-1")
        let track = DulcetTrack(
            id: trackID,
            title: "Auto Track",
            credits: [],
            albumTitle: "Album",
            discNumber: 1,
            trackNumber: 1,
            duration: .seconds(120),
            mediaSourceID: nil,
            artwork: DulcetArtwork(seed: "t", palette: .indigoCoral)
        )
        let source = DownloadActionTestSource(state: .waitingForWiFi)
        let store = DulcetPresentationStore(source: source)
        let action = store.downloadAction(for: track, unavailableOffline: false)
        #expect(action != nil)
        action?()
        #expect(source.actions == [.requestDownload(track)])

        let playlist = DulcetPlaylistDownload(
            wanted: true,
            automatic: true,
            songCount: 3,
            downloadedCount: 1,
            pendingCount: 2,
            songsKnown: true,
            waitingForWiFiCount: 2
        )
        #expect(playlist.isWaitingForWiFi)
        #expect(!playlist.isDownloading)

        let failed = DulcetFailedPlayback(track: track, canSkip: false, canRetry: true, retryLimitReached: true)
        #if os(macOS) || os(iOS)
        #expect(DulcetNowPlayingBar.failureLine(for: failed) == DulcetStrings.playbackRetryStoppedShort)
        #endif
        #expect(DulcetPlaybackFailedView.message(for: failed) == DulcetStrings.playbackRetryStoppedBody)
    }

    @Test func repeatedIdenticalRangeRequestsOnPlaybackResourceStopAtCap() async {
        let sessionConfig = URLSessionConfiguration.ephemeral
        sessionConfig.protocolClasses = [StubRangeAudioURLProtocol.self]
        let clockBox = MonotonicClockBox(ContinuousClock.now)
        let authorizer = SucceedingCountingAuthorizer()
        let resource = DulcetURLSessionPlaybackResource(
            expectedContainer: .mp3,
            authorizer: authorizer,
            validator: AcceptingRangeValidator(),
            redirectEvaluator: AllowAllRedirects(),
            sessionConfiguration: sessionConfig,
            monotonicNow: { clockBox.now }
        )
        let range = DulcetPlaybackByteRange(start: 0, endInclusive: 15)
        let req = DulcetPlaybackResourceLoadRequest(range: range, requiresAudioSignature: true)

        var loadedCount = 0
        var operations: [any DulcetPlaybackResourceLoadOperation] = []
        // 6 identical range loads at t = 0 all succeed.
        for _ in 0 ..< 6 {
            let outcome: DulcetPlaybackResourceLoadOutcome = await withCheckedContinuation { continuation in
                let op = resource.load(req) { continuation.resume(returning: $0) }
                operations.append(op)
            }
            if case .loaded = outcome { loadedCount += 1 }
        }
        #expect(loadedCount == 6)
        #expect(authorizer.count == 6)

        // Advancing the monotonic clock past the 60 s window expires old timestamps cleanly.
        clockBox.advance(by: .seconds(61))
        var stoppedWithProtocolViolation = false
        for _ in 0 ..< 7 {
            let outcome: DulcetPlaybackResourceLoadOutcome = await withCheckedContinuation { continuation in
                let op = resource.load(req) { continuation.resume(returning: $0) }
                operations.append(op)
            }
            switch outcome {
            case .loaded:
                loadedCount += 1
            case .failed(error: .protocolViolation, _):
                stoppedWithProtocolViolation = true
            default:
                break
            }
        }
        _ = operations
        // 6 in the first window + 6 in the second window succeed; the 7th in the second window trips.
        #expect(loadedCount == 12)
        #expect(authorizer.count == 12)
        #expect(stoppedWithProtocolViolation)
    }
}

private final class MonotonicClockBox: @unchecked Sendable {
    private let lock = NSLock()
    private var instant: ContinuousClock.Instant
    init(_ initial: ContinuousClock.Instant) { self.instant = initial }
    var now: ContinuousClock.Instant { lock.withLock { instant } }
    func advance(by duration: Duration) { lock.withLock { instant = instant.advanced(by: duration) } }
}

private final class StubRangeAudioURLProtocol: URLProtocol, @unchecked Sendable {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        let body = Data("ID30123456789abc".utf8)
        let response = HTTPURLResponse(
            url: request.url ?? URL(string: "http://127.0.0.1/stream")!,
            statusCode: 206,
            httpVersion: "HTTP/1.1",
            headerFields: [
                "Content-Type": "audio/mpeg",
                "Content-Length": "\(body.count)",
                "Content-Range": "bytes 0-\(body.count - 1)/1024",
            ]
        )!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}

private final class SucceedingCountingAuthorizer: DulcetPlaybackRequestAuthorizing, @unchecked Sendable {
    private let lock = NSLock()
    private var _count = 0
    var count: Int { lock.withLock { _count } }
    func authorize(
        range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        lock.withLock { _count += 1 }
        let request = URLRequest(url: URL(string: "http://127.0.0.1/rest/stream?id=loop-track")!)
        completion(.success(DulcetPlaybackAuthorizedRequest(request: request)))
        return OfflineResourceOperation()
    }
}

private final class AcceptingRangeValidator: DulcetPlaybackResponseValidating, @unchecked Sendable {
    func validate(
        response: DulcetPlaybackHTTPResponse,
        expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange,
        requiresAudioSignature: Bool
    ) -> DulcetPlaybackResponseValidation {
        .accepted(contentInformation: DulcetPlaybackContentInformation(
            contentLength: 1024,
            supportsByteRanges: true,
            container: expectedContainer
        ))
    }
}

private final class AllowAllRedirects: DulcetPlaybackRedirectEvaluating, @unchecked Sendable {
    func evaluate(sourceURL: URL, proposedURL: URL, redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision {
        .followPreservingRequest
    }
}

private final class ProgressiveWholeBodyStub: DulcetProgressivePlaybackResourceLoading, @unchecked Sendable {
    var loadsWholeRepresentationProgressively: Bool { true }
    private var observer: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?
    var description: String { "progressive stub" }
    func setWholeRepresentationObserver(_ observer: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?) {
        self.observer = observer
    }
    func load(_ request: DulcetPlaybackResourceLoadRequest,
              completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void) -> any DulcetPlaybackResourceLoadOperation {
        OfflineResourceOperation()
    }
    func loadProgressively(_ request: DulcetPlaybackResourceLoadRequest,
                           receive: @escaping @Sendable (Data, DulcetPlaybackContentInformation) -> Void,
                           completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void) -> any DulcetPlaybackResourceLoadOperation {
        OfflineResourceOperation()
    }
    func deliverValidatedWholeBody(_ data: Data, information: DulcetPlaybackContentInformation) {
        observer?(data, information)
    }
}

@MainActor
private final class DownloadActionTestSource: DulcetDataSource, DulcetDownloadStateReading {
    var currentSnapshot: DulcetSnapshot = DulcetDeterministicFixture().snapshot(for: .nowPlaying)
    var downloadsEnabled: Bool { true }
    var state: DulcetDownloadState
    var actions: [DulcetPresentationAction] = []
    init(state: DulcetDownloadState) { self.state = state }
    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void) {}
    func send(_ action: DulcetPresentationAction) { actions.append(action) }
    func downloadState(for id: DulcetProviderItemID) -> DulcetDownloadState { state }
    func setDownloadStateChangeHandler(_ handler: @escaping @MainActor () -> Void) {}
}

private final class OfflineResourceStub: DulcetPlaybackResourceLoading, @unchecked Sendable {
    let outcome: DulcetPlaybackResourceLoadOutcome
    let operation = OfflineResourceOperation()
    var requests: [DulcetPlaybackResourceLoadRequest] = []
    init(outcome: DulcetPlaybackResourceLoadOutcome) { self.outcome = outcome }
    var description: String { "test resource" }
    func load(_ request: DulcetPlaybackResourceLoadRequest,
              completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void) -> any DulcetPlaybackResourceLoadOperation {
        requests.append(request)
        completion(outcome)
        return operation
    }
}
private final class OfflineResourceOperation: DulcetPlaybackResourceLoadOperation, @unchecked Sendable {
    var cancelled = false
    func cancel() { cancelled = true }
}
private final class OfflineObservations: @unchecked Sendable {
    var count = 0
    var bytes = Data()
    var offset: Int64 = -1
    func record(request: DulcetPlaybackResourceLoadRequest, data: Data, length: Int64) {
        count += 1; bytes = data; offset = request.range.start
    }
}
