import Foundation
import Testing
@testable import DulcetKit

@Suite("Artwork fetch coalescing and playback gate")
struct ArtworkFetchCoordinationTests {
    // MARK: - Coalescing

    @Test @MainActor
    func threeConcurrentAskersForTheSameCoverAndSizeShareOneTransfer() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let png = try artworkMemoryFixturePNG()
        let remote = ControlledRemoteTransfer()
        let pipeline = DulcetArtworkFetchPipeline(
            cache: DulcetArtworkDiskCache(rootDirectory: root),
            gate: DulcetArtworkFetchGate(),
            startRemoteFetch: remote.start
        )
        let request = makeRequest(key: "cover-shared", size: .pixels512)

        var outcomes: [DulcetArtworkFetchOutcome?] = [nil, nil, nil]
        let op1 = pipeline.fetch(request) { outcomes[0] = $0 }
        let op2 = pipeline.fetch(request) { outcomes[1] = $0 }
        let op3 = pipeline.fetch(request) { outcomes[2] = $0 }
        _ = (op1, op2, op3)

        await artworkSettles { remote.startedCount == 1 && pipeline.remoteAskerCount == 3 }
        #expect(remote.startedCount == 1, "three concurrent askers must share a single transfer")
        #expect(pipeline.remoteAskerCount == 3)
        #expect(remote.activeCount == 1)

        remote.complete(index: 0, with: .loaded(png, freshForSeconds: nil))
        await artworkSettles { outcomes.allSatisfy { $0 != nil } }

        for (index, outcome) in outcomes.enumerated() {
            guard case let .loaded(data) = outcome else {
                Issue.record("asker \(index) did not receive the loaded cover: \(String(describing: outcome))")
                continue
            }
            #expect(data == png)
        }
        #expect(remote.startedCount == 1)
    }

    @Test @MainActor
    func threeConcurrentStoreLoadsForTheSameCoverAndSizeShareOneFetch() async throws {
        let png = try artworkMemoryFixturePNG()
        let fetcher = RecordingControlledFetcher()
        let source = connectedDataSource(fetcher: fetcher)
        let store = DulcetPresentationStore(source: source)
        let reference = DulcetArtworkReference(serverID: "art-provider", artworkKey: "cover-dup")

        var results: [Data?] = [nil, nil, nil]
        let op1 = store.loadArtwork(reference, sizeBucket: .pixels1024) { results[0] = $0.imageData }
        let op2 = store.loadArtwork(reference, sizeBucket: .pixels1024) { results[1] = $0.imageData }
        let op3 = store.loadArtwork(reference, sizeBucket: .pixels1024) { results[2] = $0.imageData }
        _ = (op1, op2, op3)

        #expect(fetcher.requests.count == 1, "three views asking for the same cover and size must issue one fetch")
        fetcher.complete(index: 0, with: .loaded(png))
        await artworkSettles { results.allSatisfy { $0 != nil } }
        #expect(results == [png, png, png])
    }

    @Test @MainActor
    func cancellingOneOfSeveralAskersKeepsTheTransferRunningForTheOthers() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let png = try artworkMemoryFixturePNG()
        let remote = ControlledRemoteTransfer()
        let pipeline = DulcetArtworkFetchPipeline(
            cache: DulcetArtworkDiskCache(rootDirectory: root),
            gate: DulcetArtworkFetchGate(),
            startRemoteFetch: remote.start
        )
        let request = makeRequest(key: "cover-partial-cancel", size: .pixels512)

        var firstCalled = false
        var second: DulcetArtworkFetchOutcome?
        var third: DulcetArtworkFetchOutcome?
        let op1 = pipeline.fetch(request) { _ in firstCalled = true }
        let op2 = pipeline.fetch(request) { second = $0 }
        let op3 = pipeline.fetch(request) { third = $0 }
        _ = (op2, op3)

        await artworkSettles { remote.startedCount == 1 && pipeline.remoteAskerCount == 3 }
        #expect(remote.startedCount == 1)
        #expect(pipeline.remoteAskerCount == 3)

        op1.cancel()
        #expect(remote.cancelledCount == 0, "cancelling one asker must not cancel the shared transfer")

        remote.complete(index: 0, with: .loaded(png, freshForSeconds: nil))
        await artworkSettles { second != nil && third != nil }

        #expect(!firstCalled)
        #expect(second?.imageData == png)
        #expect(third?.imageData == png)
    }

    @Test @MainActor
    func cancellingTheLastAskerStopsTheUnderlyingTransfer() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let remote = ControlledRemoteTransfer()
        let pipeline = DulcetArtworkFetchPipeline(
            cache: DulcetArtworkDiskCache(rootDirectory: root),
            gate: DulcetArtworkFetchGate(),
            startRemoteFetch: remote.start
        )
        let request = makeRequest(key: "cover-last-cancel", size: .pixels512)

        var delivered = 0
        let op1 = pipeline.fetch(request) { _ in delivered += 1 }
        let op2 = pipeline.fetch(request) { _ in delivered += 1 }
        let op3 = pipeline.fetch(request) { _ in delivered += 1 }

        await artworkSettles { remote.startedCount == 1 && pipeline.remoteAskerCount == 3 }
        #expect(remote.startedCount == 1)
        #expect(pipeline.remoteAskerCount == 3)

        op1.cancel()
        #expect(remote.cancelledCount == 0)
        op2.cancel()
        #expect(remote.cancelledCount == 0)
        op3.cancel()
        #expect(remote.cancelledCount == 1, "the transfer must stop when the last asker cancels")
        #expect(delivered == 0)
    }

    @Test @MainActor
    func aTransferFailureReachesAllAskersAndIsNotRemembered() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let png = try artworkMemoryFixturePNG()
        let remote = ControlledRemoteTransfer()
        let pipeline = DulcetArtworkFetchPipeline(
            cache: DulcetArtworkDiskCache(rootDirectory: root),
            gate: DulcetArtworkFetchGate(),
            startRemoteFetch: remote.start
        )
        let request = makeRequest(key: "cover-fails-then-recovers", size: .pixels512)

        var firstWave: [DulcetArtworkFetchOutcome?] = [nil, nil, nil]
        let ops = (0..<3).map { index in
            pipeline.fetch(request) { firstWave[index] = $0 }
        }
        _ = ops

        // All three have joined: one that asks after the failure rightly starts a transfer of its own.
        await artworkSettles { remote.startedCount == 1 && pipeline.remoteAskerCount == 3 }
        #expect(remote.startedCount == 1)
        #expect(pipeline.remoteAskerCount == 3)
        remote.complete(index: 0, with: .failed)
        await artworkSettles { firstWave.allSatisfy { $0 != nil } }

        for outcome in firstWave {
            guard case .failed = outcome else {
                Issue.record("expected .failed for every asker, got \(String(describing: outcome))")
                continue
            }
        }

        // Asking again starts a fresh transfer: the failure was not remembered.
        var retryOutcome: DulcetArtworkFetchOutcome?
        _ = pipeline.fetch(request) { retryOutcome = $0 }
        await artworkSettles { remote.startedCount == 2 }
        try #require(remote.startedCount == 2)
        remote.complete(index: 1, with: .loaded(png, freshForSeconds: nil))
        await artworkSettles { retryOutcome != nil }
        #expect(retryOutcome?.imageData == png)
    }

    @Test @MainActor
    func differentSizesOfTheSameCoverDownloadIndependently() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let remote = ControlledRemoteTransfer()
        let pipeline = DulcetArtworkFetchPipeline(
            cache: DulcetArtworkDiskCache(rootDirectory: root),
            gate: DulcetArtworkFetchGate(),
            startRemoteFetch: remote.start
        )

        _ = pipeline.fetch(makeRequest(key: "cover-sizes", size: .pixels256)) { _ in }
        _ = pipeline.fetch(makeRequest(key: "cover-sizes", size: .pixels1024)) { _ in }

        await artworkSettles { remote.startedCount == 2 }
        #expect(remote.startedCount == 2)
    }

    // MARK: - Playback opening and stall gate

    @Test @MainActor
    func coverDownloadsWaitWhileASongOpensAndStartWhenReady() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let remote = ControlledRemoteTransfer()
        let pipeline = DulcetArtworkFetchPipeline(
            cache: DulcetArtworkDiskCache(rootDirectory: root),
            gate: gate,
            startRemoteFetch: remote.start
        )

        gate.beginOpening(id: "attempt-ready")
        #expect(gate.isHolding)

        var outcome: DulcetArtworkFetchOutcome?
        _ = pipeline.fetch(makeRequest(key: "cover-waiting-ready", size: .pixels512)) { outcome = $0 }
        // Let the disk-cache lookup settle before asserting the network did not start.
        await settleDiskChecks()
        #expect(remote.startedCount == 0, "network cover download must wait while a song is opening")

        gate.end(id: "attempt-ready")
        #expect(!gate.isHolding)
        await artworkSettles { remote.startedCount == 1 }
        #expect(remote.startedCount == 1, "waiting download must start when the song is ready")

        let png = try artworkMemoryFixturePNG()
        remote.complete(index: 0, with: .loaded(png, freshForSeconds: nil))
        await artworkSettles { outcome != nil }
        #expect(outcome?.imageData == png)
    }

    @Test @MainActor
    func waitingCoverDownloadsAreReleasedWhenOpeningFails() async throws {
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let coalescer = DulcetArtworkFetchCoalescer<String, Int>(gate: gate)
        var started = 0

        gate.beginOpening(id: "attempt-fail")
        _ = coalescer.request(key: "k1", start: { finish in
            started += 1
            finish(1)
            return {}
        }, completion: { _ in })
        #expect(started == 0)

        // Opening fails -> controller ends the opening hold.
        gate.end(id: "attempt-fail")
        #expect(started == 1)
        #expect(!gate.isHolding)
        #expect(clock.pendingCount == 0, "deadline timer must be cancelled on release")
    }

    @Test @MainActor
    func waitingCoverDownloadsAreReleasedWhenOpeningStops() async throws {
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let coalescer = DulcetArtworkFetchCoalescer<String, Int>(gate: gate)
        var started = 0

        gate.beginOpening(id: "attempt-stop")
        _ = coalescer.request(key: "k1", start: { finish in
            started += 1
            finish(1)
            return {}
        }, completion: { _ in })
        #expect(started == 0)

        // Playback stops -> controller releases all holds.
        gate.endAll()
        #expect(started == 1)
        #expect(!gate.isHolding)
        #expect(clock.pendingCount == 0)
    }

    @Test @MainActor
    func waitingCoverDownloadsAreReleasedWhenOpeningIsReplaced() async throws {
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let coalescer = DulcetArtworkFetchCoalescer<String, Int>(gate: gate)
        var started = 0

        gate.beginOpening(id: "attempt-old")
        _ = coalescer.request(key: "k1", start: { finish in
            started += 1
            finish(1)
            return {}
        }, completion: { _ in })
        #expect(started == 0)

        // Old attempt is replaced by a local/paused selection or retired without a new remote opening.
        gate.end(id: "attempt-old")
        #expect(started == 1)
        #expect(!gate.isHolding)
    }

    @Test @MainActor
    func replacingAnOpeningWithAnotherOpeningKeepsWaitingAndResetsTheLimit() async throws {
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let coalescer = DulcetArtworkFetchCoalescer<String, Int>(gate: gate)
        var started = 0

        gate.beginOpening(id: "attempt-a")
        _ = coalescer.request(key: "k1", start: { finish in
            started += 1
            finish(1)
            return {}
        }, completion: { _ in })
        clock.advance(by: .seconds(3))
        #expect(started == 0)

        // Replaced by another remote opening: stays held and gets a fresh 4 s ceiling.
        gate.beginOpening(id: "attempt-b")
        // A late end for attempt-a must not release attempt-b.
        gate.end(id: "attempt-a")
        clock.advance(by: .seconds(2))
        #expect(started == 0, "old deadline and late attempt-a release must not open attempt-b's gate")

        gate.end(id: "attempt-b")
        #expect(started == 1)
    }

    @Test @MainActor
    func coverDownloadsWaitWhilePlaybackIsStalledAndStartWhenBufferingEnds() async throws {
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let coalescer = DulcetArtworkFetchCoalescer<String, Int>(gate: gate)
        var started = 0

        gate.beginStall(id: "attempt-playing")
        #expect(gate.isHolding)
        _ = coalescer.request(key: "k1", start: { finish in
            started += 1
            finish(1)
            return {}
        }, completion: { _ in })
        #expect(started == 0)

        gate.end(id: "attempt-playing")
        #expect(started == 1)
        #expect(!gate.isHolding)
    }

    @Test @MainActor
    func anOpeningNeverHoldsCoverDownloadsPastFourSeconds() async throws {
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let coalescer = DulcetArtworkFetchCoalescer<String, Int>(gate: gate)
        var started = 0

        gate.beginOpening(id: "attempt-broken")
        _ = coalescer.request(key: "k1", start: { finish in
            started += 1
            finish(1)
            return {}
        }, completion: { _ in })

        clock.advance(by: .milliseconds(3_999))
        #expect(started == 0, "must still wait just before the 4 s ceiling")
        #expect(gate.isHolding)

        clock.advance(by: .milliseconds(1))
        #expect(started == 1, "must release at the 4 s ceiling")
        #expect(!gate.isHolding)

        // Subsequent covers start immediately while the broken song still has not become ready.
        var immediateStarted = 0
        _ = coalescer.request(key: "k2", start: { finish in
            immediateStarted += 1
            finish(2)
            return {}
        }, completion: { _ in })
        #expect(immediateStarted == 1)
    }

    @Test @MainActor
    func coversWaitWhileTheSongArrivesAndThenComeTwoAtATime() {
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let coalescer = DulcetArtworkFetchCoalescer<Int, Int>(gate: gate)
        var finish: [Int: @MainActor (Int) -> Void] = [:]
        var started: [Int] = []
        var arrives = true
        gate.isSongArriving = { arrives }
        gate.note(.none, for: "song")
        let covers = (0..<5).map { key in
            coalescer.request(key: key, start: { started.append(key); finish[key] = $0; return {} }, completion: { _ in })
        }
        clock.advance(by: .seconds(12))
        #expect(started.isEmpty, "the song still gets its bytes")

        gate.note(.some, for: "song")
        #expect(started == [0, 1])
        finish[0]?(0)
        #expect(started == [0, 1, 2])
        covers[3].cancel()
        covers[1].cancel()
        #expect(started == [0, 1, 2, 4], "a download no longer wanted makes room too")

        gate.note(.none, for: "song")
        coalescer.request(key: 5, start: { _ in started.append(5); return {} }, completion: { _ in })
        coalescer.request(key: 6, start: { _ in started.append(6); return {} }, completion: { _ in })
        covers[2].cancel()
        covers[4].cancel()
        #expect(started == [0, 1, 2, 4])
        arrives = false
        clock.advance(by: .seconds(4))
        #expect(started == [0, 1, 2, 4, 5, 6], "nothing comes for the song")
    }

    /// The player, the Lock Screen and the car show it, and after a skip on a slow line it would be the last to come.
    @Test @MainActor
    func theSongsOwnCoverGoesFirstAndOnceIn512Pixels() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let gate = DulcetArtworkFetchGate(schedule: ManualGateClock().scheduler), remote = ControlledRemoteTransfer()
        let pipeline = DulcetArtworkFetchPipeline(cache: DulcetArtworkDiskCache(rootDirectory: root), gate: gate, startRemoteFetch: remote.start)
        gate.songCover = "own"
        gate.note(.none, for: "song")
        var own: [DulcetArtworkFetchOutcome] = []
        _ = pipeline.fetch(makeRequest(key: "other", size: .pixels256)) { _ in }
        for size in [DulcetArtworkSizeBucket.pixels256, .pixels1024, .pixels512] {
            _ = pipeline.fetch(makeRequest(key: "own", size: size)) { own.append($0) }
        }
        await settleDiskChecks()
        #expect(remote.startedCount == 0)
        gate.note(.little, for: "song")
        await artworkSettles { remote.startedCount == 1 }
        #expect(remote.sizes == [.pixels512])
        let png = try artworkMemoryFixturePNG()
        remote.complete(index: 0, with: .loaded(png, freshForSeconds: nil))
        await artworkSettles { own.count == 3 }
        #expect(own.allSatisfy { $0.imageData == png })
        #expect(remote.startedCount == 1, "the others still wait")
    }

    @Test @MainActor
    func aTransferAlreadyRunningFinishesWhenASongStartsOpening() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let remote = ControlledRemoteTransfer()
        let pipeline = DulcetArtworkFetchPipeline(
            cache: DulcetArtworkDiskCache(rootDirectory: root),
            gate: gate,
            startRemoteFetch: remote.start
        )

        var firstOutcome: DulcetArtworkFetchOutcome?
        _ = pipeline.fetch(makeRequest(key: "cover-in-flight", size: .pixels512)) { firstOutcome = $0 }
        await artworkSettles { remote.startedCount == 1 }

        // A song starts opening while the first transfer is already running.
        gate.beginOpening(id: "attempt-new")
        #expect(remote.cancelledCount == 0, "only a slow link calls back what is under way")

        // A second cover waits, while the already-running one completes normally.
        _ = pipeline.fetch(makeRequest(key: "cover-second", size: .pixels512)) { _ in }
        await settleDiskChecks()
        #expect(remote.startedCount == 1, "new uncached cover waits while already-running transfer finishes")

        let png = try artworkMemoryFixturePNG()
        remote.complete(index: 0, with: .loaded(png, freshForSeconds: nil))
        await artworkSettles { firstOutcome != nil }
        #expect(firstOutcome?.imageData == png)
        #expect(remote.cancelledCount == 0)
    }

    /// A song tapped at 3G stood behind the rest of its album's large cover for seconds. The cover must still come.
    @Test @MainActor
    func onASlowLinkACoverUnderWayStepsBackForASongAndComesAfterIt() {
        let gate = DulcetArtworkFetchGate(schedule: ManualGateClock().scheduler)
        let coalescer = DulcetArtworkFetchCoalescer<Int, Int>(gate: gate)
        var finish: [@MainActor (Int) -> Void] = []
        var stopped = 0
        var came: [Int] = []
        gate.isLinkSlow = { true }
        _ = coalescer.request(key: 0, start: { finish.append($0); return { stopped += 1 } }, completion: { came.append($0) })
        #expect(finish.count == 1)

        gate.beginOpening(id: "song")
        #expect(stopped == 1)
        finish[0](1)
        #expect(came.isEmpty, "the download that was called back no longer answers")

        gate.note(.some, for: "song")
        #expect(finish.count == 2)
        finish[1](2)
        #expect(came == [2])
        #expect(coalescer.activeCount == 0)
        #expect(!gate.isBusy)
    }

    @Test @MainActor
    func cancellingAllWaitersDuringTheGateWaitStartsNoTransferWhenReleased() async throws {
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let coalescer = DulcetArtworkFetchCoalescer<String, Int>(gate: gate)
        var started = 0

        gate.beginOpening(id: "attempt-opening")
        let op1 = coalescer.request(key: "k1", start: { _ in started += 1; return {} }, completion: { _ in })
        let op2 = coalescer.request(key: "k1", start: { _ in started += 1; return {} }, completion: { _ in })

        op1.cancel()
        op2.cancel()

        gate.end(id: "attempt-opening")
        #expect(started == 0, "cancelling all askers before release must not start a transfer")
    }

    @Test @MainActor
    func memoryAndDiskCachedCoversShowImmediatelyWhileASongOpens() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let png = try artworkMemoryFixturePNG()
        let clock = ManualGateClock()
        let gate = DulcetArtworkFetchGate(schedule: clock.scheduler)
        let cache = DulcetArtworkDiskCache(rootDirectory: root)
        let remote = ControlledRemoteTransfer()
        let pipeline = DulcetArtworkFetchPipeline(cache: cache, gate: gate, startRemoteFetch: remote.start)

        // Pre-populate one cover on disk before the song starts opening.
        let diskKey = DulcetArtworkCacheKey(serverID: "art-provider", artworkKey: "cover-on-disk", sizeBucket: .pixels512)
        await cache.insert(png, for: diskKey)

        // Pre-populate another cover in memory cache through DulcetAccountDataSource.
        let adapter = PipelineArtworkFetcherAdapter(pipeline: pipeline)
        let source = connectedDataSource(fetcher: adapter)
        let store = DulcetPresentationStore(source: source)
        let memRef = DulcetArtworkReference(serverID: "art-provider", artworkKey: "cover-in-memory")
        var warmLoaded = false
        _ = store.loadArtwork(memRef, sizeBucket: .pixels256) { _ in warmLoaded = true }
        await artworkSettles { remote.startedCount == 1 }
        remote.complete(index: 0, with: .loaded(png, freshForSeconds: nil))
        await artworkSettles { warmLoaded }
        #expect(store.cachedArtwork(memRef, sizeBucket: .pixels256) != nil)

        // Now a song starts opening: gate closes.
        gate.beginOpening(id: "attempt-opening")
        #expect(gate.isHolding)

        // 1. Memory-cached cover shows synchronously during the wait.
        var memOutcome: DulcetArtworkFetchOutcome?
        let memOp = store.loadArtwork(memRef, sizeBucket: .pixels256) { memOutcome = $0 }
        #expect(memOp == nil)
        #expect(memOutcome?.imageData == png)

        // 2. Disk-cached cover (cold in memory) still shows immediately during the wait.
        let diskRef = DulcetArtworkReference(serverID: "art-provider", artworkKey: "cover-on-disk")
        var diskOutcome: DulcetArtworkFetchOutcome?
        _ = store.loadArtwork(diskRef, sizeBucket: .pixels512) { diskOutcome = $0 }
        await artworkSettles { diskOutcome != nil }
        #expect(diskOutcome?.imageData == png, "disk-cached cover must not wait for the opening song")

        // 3. Uncached cover waits until the song finishes opening.
        let coldRef = DulcetArtworkReference(serverID: "art-provider", artworkKey: "cover-uncached")
        var coldOutcome: DulcetArtworkFetchOutcome?
        _ = store.loadArtwork(coldRef, sizeBucket: .pixels512) { coldOutcome = $0 }
        await settleDiskChecks()
        #expect(remote.startedCount == 1, "uncached cover must still wait on the closed gate")
        #expect(coldOutcome == nil)

        gate.end(id: "attempt-opening")
        await artworkSettles { remote.startedCount == 2 }
        remote.complete(index: 1, with: .loaded(png, freshForSeconds: nil))
        await artworkSettles { coldOutcome != nil }
        #expect(coldOutcome?.imageData == png)
    }

    @Test
    func transferKeyRedactsCredentialsAndURLs() {
        let key = DulcetArtworkTransferKey(
            serverID: "provider-fixture",
            artworkKey: "cover-key",
            sizeBucket: .pixels512,
            generation: 1,
            normalizedServerURL: "https://listener:secret@music.example.invalid",
            username: "canary-username",
            allowLocalHTTP: false
        )
        var dumped = ""
        dump(key, to: &dumped)
        for text in [String(describing: key), String(reflecting: key), dumped] {
            #expect(!text.contains("music.example.invalid"))
            #expect(!text.contains("canary-username"))
            #expect(!text.contains("secret"))
            #expect(text.contains("<redacted>"))
        }
    }

    // MARK: - Helpers

    private func makeRequest(key: String, size: DulcetArtworkSizeBucket) -> DulcetArtworkFetchRequest {
        DulcetArtworkFetchRequest(
            reference: DulcetArtworkReference(serverID: "art-provider", artworkKey: key),
            sizeBucket: size,
            normalizedServerURL: "https://music.example.invalid",
            username: "listener",
            password: "fixture-password",
            allowLocalHTTP: false
        )
    }

    @MainActor
    private func connectedDataSource(fetcher: any DulcetArtworkFetching) -> DulcetAccountDataSource {
        let connector = InstantConnector()
        let source = DulcetAccountDataSource(
            connector: connector,
            artworkFetcher: fetcher,
            providerInstanceIDFactory: { "art-provider" }
        )
        let store = DulcetPresentationStore(source: source)
        store.accountServerURL = "https://music.example.invalid"
        store.accountUsername = "listener"
        store.accountPassword = "fixture-password"
        store.submitAccountConnection()
        return source
    }

    @MainActor
    private func settleDiskChecks() async {
        for _ in 0..<10 { await Task.yield() }
        try? await Task.sleep(for: .milliseconds(20))
    }
}

@MainActor
private final class ManualGateClock {
    private var now: Duration = .zero
    private var timers: [(id: UUID, deadline: Duration, fire: @MainActor () -> Void)] = []

    var pendingCount: Int { timers.count }

    var scheduler: DulcetArtworkFetchGate.Scheduler {
        { [weak self] delay, fire in
            let id = UUID()
            guard let self else { return {} }
            self.timers.append((id, self.now + delay, fire))
            return { [weak self] in
                self?.timers.removeAll { $0.id == id }
            }
        }
    }

    func advance(by delta: Duration) {
        now += delta
        while let index = timers.firstIndex(where: { $0.deadline <= now }) {
            let timer = timers.remove(at: index)
            timer.fire()
        }
    }
}

@MainActor
private final class ControlledRemoteTransfer {
    private final class Transfer {
        var completion: (@MainActor (DulcetArtworkRemoteTransferOutcome) -> Void)?
        var cancelled = false
    }

    private var transfers: [Transfer] = []
    private(set) var sizes: [DulcetArtworkSizeBucket] = []
    var startedCount: Int { transfers.count }
    var activeCount: Int { transfers.filter { $0.completion != nil && !$0.cancelled }.count }
    var cancelledCount: Int { transfers.filter(\.cancelled).count }

    func start(
        _ request: DulcetArtworkFetchRequest,
        _ artworkKey: String,
        _ completion: @escaping @MainActor (DulcetArtworkRemoteTransferOutcome) -> Void
    ) -> (@MainActor () -> Void) {
        let transfer = Transfer()
        transfer.completion = completion
        transfers.append(transfer)
        sizes.append(request.sizeBucket)
        return {
            guard !transfer.cancelled, transfer.completion != nil else { return }
            transfer.cancelled = true
            transfer.completion = nil
        }
    }

    func complete(index: Int, with outcome: DulcetArtworkRemoteTransferOutcome) {
        let transfer = transfers[index]
        guard !transfer.cancelled, let completion = transfer.completion else { return }
        transfer.completion = nil
        completion(outcome)
    }
}

@MainActor
private final class PipelineArtworkFetcherAdapter: DulcetArtworkFetching, DulcetArtworkGateProviding {
    private let pipeline: DulcetArtworkFetchPipeline
    var artworkFetchGate: DulcetArtworkFetchGate { pipeline.gate }

    init(pipeline: DulcetArtworkFetchPipeline) {
        self.pipeline = pipeline
    }

    func fetch(
        _ request: DulcetArtworkFetchRequest,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> any DulcetArtworkFetchOperation {
        pipeline.fetch(request, completion: completion)
    }
}

@MainActor
private final class RecordingControlledFetcher: DulcetArtworkFetching {
    private final class Entry: DulcetArtworkFetchOperation {
        var completion: (@MainActor (DulcetArtworkFetchOutcome) -> Void)?
        var cancelled = false
        func cancel() { cancelled = true; completion = nil }
    }

    private(set) var requests: [DulcetArtworkFetchRequest] = []
    private var entries: [Entry] = []

    func fetch(
        _ request: DulcetArtworkFetchRequest,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> any DulcetArtworkFetchOperation {
        requests.append(request)
        let entry = Entry()
        entry.completion = completion
        entries.append(entry)
        return entry
    }

    func complete(index: Int, with outcome: DulcetArtworkFetchOutcome) {
        let entry = entries[index]
        guard !entry.cancelled, let completion = entry.completion else { return }
        entry.completion = nil
        completion(outcome)
    }
}

@MainActor
private final class InstantConnector: DulcetAccountConnecting {
    private final class Op: DulcetAccountConnectOperation { func cancel() {} }
    func connect(
        _ request: DulcetAccountConnectRequest,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        completion(.connected(DulcetConnectedAccountSummary(
            serverName: "Music",
            normalizedServerURL: request.serverURL
        )))
        return Op()
    }
}
