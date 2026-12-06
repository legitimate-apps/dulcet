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
