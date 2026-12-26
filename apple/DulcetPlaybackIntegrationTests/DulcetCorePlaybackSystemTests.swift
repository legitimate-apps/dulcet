import DulcetCore
@testable import DulcetKit
import Observation
import MediaPlayer
import AVFoundation
import Network
import os
import XCTest

/// The production controller driving a recording engine: gapless preload wiring (spec §12.8),
/// the end-of-queue presentation (§14.3), queue editing (§14.1-14.2) and Now Playing artwork.
/// Recording, the core queue, resolution and publication are all production code; only the engine
/// is a fixture, and it emits nothing the test does not name.
@MainActor
final class DulcetCorePlaybackSystemTests: XCTestCase {
    /// Unique per test: `":memory:"` does not isolate queue databases between the tests in this
    /// process, so a fixed provider would let one test's queue decide what another test sees.
    private let provider = "system-provider-\(UUID().uuidString)"

    func testPendingAdditionSurvivesTheFirstAdditionToAnEmptyQueue() async throws {
        let fixture = makeFixture(tracks: ["x", "y"])
        let queue = fixture.controller.queueGeneration
        fixture.controller.edit(.playNext(fixture.addition(["x"])))
        _ = try await fixture.waitForPrepare(rawID: "x")
        XCTAssertEqual(fixture.controller.queueGeneration, queue)
        fixture.controller.edit(.playLater(fixture.addition(["y"])))
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.entries.map(\.rawId), ["x", "y"])
    }

    func testPendingAdditionBelongsToTheQueueAcrossNextButNotReplacement() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        let intent = fixture.intent(startIndex: 0)
        fixture.controller.replaceQueueAndPlay(intent)
        _ = try await fixture.waitForPrepare(rawID: "a")
        let queue = fixture.controller.queueGeneration
        fixture.controller.send(.next)
        _ = try await fixture.waitForPrepare(rawID: "b", after: 1)
        XCTAssertEqual(fixture.controller.queueGeneration, queue)
        fixture.controller.replaceQueueAndPlay(intent)
        XCTAssertNotEqual(fixture.controller.queueGeneration, queue)
    }

    func testRemotePreviousUsesThePendingScrubPosition() async throws {
        let fixture = try await previousFixture(index: 1, position: 1)
        fixture.engine.holdSeekCompletions = true
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        let router = try XCTUnwrap(fixture.engine.remoteRouter)
        let id = DulcetPlaybackSessionID(session.playbackSessionId)
        XCTAssertTrue(router.handleRemotePlaybackCommand(.seek(sessionID: id, position: 109)))
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.elapsed, .seconds(109))
        XCTAssertTrue(router.handleRemotePlaybackCommand(.previous(sessionID: id)))
        XCTAssertEqual(fixture.engine.commands.filter { $0.kind == "seek" }.compactMap(\.position), [109, 0])
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.elapsed, .zero)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds, 1_000)
    }

    func testPendingSeekOwnsElapsedUntilItsOwnResult() async throws {
        let fixture = makeFixture(tracks: ["a"])
        fixture.engine.holdSeekCompletions = true
        let store = try XCTUnwrap(fixture.store)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 6))
        fixture.emit(.positionChanged(attemptID: attempt, mediaPosition: 6,
            monotonicTime: .init(uptimeNanoseconds: 6_000_000_000)))
        await fixture.waitFor { store.playbackElapsed == .seconds(6) }
        fixture.emit(.positionChanged(attemptID: attempt, mediaPosition: 7,
            monotonicTime: .init(uptimeNanoseconds: 7_000_000_000)))
        fixture.controller.send(.seek(.seconds(109)))
        XCTAssertEqual(store.playbackElapsed, .seconds(109))
        // A long wait must not look like a song playing in silence. Pause stays available.
        XCTAssertEqual(store.snapshot.nowPlaying?.phase, .buffering)
        XCTAssertEqual(store.snapshot.nowPlaying?.isPlaying, true)
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 7000 }
        XCTAssertEqual(store.playbackElapsed, .seconds(109))
        fixture.controller.send(.seek(.seconds(85)))
        fixture.emit(.seekCompleted(attemptID: attempt, from: 7, to: 109))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 109000 }
        XCTAssertEqual(store.playbackElapsed, .seconds(85))
        fixture.emit(.seekFailed(attemptID: attempt, from: 109, to: 85))
        fixture.controller.send(.seek(.seconds(85)))
        await Task.yield()
        XCTAssertEqual(store.playbackElapsed, .seconds(85))
        fixture.emit(.seekFailed(attemptID: attempt, from: 109, to: 85))
        await fixture.waitFor { store.playbackElapsed == .seconds(109) }
        XCTAssertEqual(store.playbackElapsed, .seconds(109))
        XCTAssertEqual(store.snapshot.nowPlaying?.phase, .progressing)
        fixture.controller.send(.pause)
        fixture.emit(.paused(attemptID: attempt, position: 109))
        await fixture.waitFor { store.snapshot.nowPlaying?.phase == .paused }
        fixture.controller.send(.seek(.seconds(60)))
        XCTAssertEqual(store.playbackElapsed, .seconds(60))
        XCTAssertEqual(store.snapshot.nowPlaying?.phase, .paused)
    }

    func testCoalescedPositionSamplesDoNotInvalidateTheSearchSnapshot() async throws {
        let fixture = makeFixture(tracks: ["a"])
        let store = try XCTUnwrap(fixture.store)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 10))
        fixture.emit(.positionChanged(attemptID: attempt, mediaPosition: 10,
            monotonicTime: .init(uptimeNanoseconds: 10_000_000_000)))
        await fixture.waitFor { store.playbackElapsed == .seconds(10) }
        store.selectDestination(.search)

        var snapshotChanged = false
        withObservationTracking { _ = store.snapshot } onChange: {
            MainActor.assumeIsolated { snapshotChanged = true }
        }
        // One sample inside the core's cadence returns the previous position. The next
        // accepted sample proves the listener processed both, including the coalesced one.
        fixture.emit(.positionChanged(attemptID: attempt, mediaPosition: 10.499,
            monotonicTime: .init(uptimeNanoseconds: 10_499_000_000)))
        fixture.emit(.positionChanged(attemptID: attempt, mediaPosition: 11,
            monotonicTime: .init(uptimeNanoseconds: 11_000_000_000)))
        await fixture.waitFor { store.playbackElapsed == .seconds(11) }
        XCTAssertEqual(store.playbackElapsed, .seconds(11))
        XCTAssertFalse(snapshotChanged)
    }

    func testOriginalRoutePlanPreservesNativeSeekabilityAtZeroServerOffset() async throws {
        let fixture = makeFixture(tracks: ["a"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        await fixture.waitFor {
            fixture.queue.acceptsCommand(playbackSessionId: session.playbackSessionId, requiresSeekable: true)
        }
        XCTAssertTrue(fixture.queue.acceptsCommand(playbackSessionId: session.playbackSessionId, requiresSeekable: true),
            "An original has no server offset; its native Range seek must survive the controller")
    }

    func testRestoredQueueLooksUpAnUnreadSuccessorBeforeTheNaturalBoundary() async throws {
        let seed = makeFixture(tracks: ["a", "b"])
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        _ = try await seed.waitForPrepare(rawID: "a")

        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: [seed.tracks[0]])
        let clock = VirtualRecoveryClock()
        controller.routeRecoveryNow = { clock.now }
        defer { controller.disconnect(); queue.close() }
        var requested: [String] = []
        var replies: [String: @MainActor (DulcetTrack?) -> Void] = [:]
        var readerConnected = false
        controller.lookupQueuedTrack = { id, completion in
            guard readerConnected else { return nil }
            requested.append(id.rawID)
            replies[id.rawID] = completion
            return HeldQueueTrackLookup()
        }
        controller.configureOffline(account: account(provider))
        controller.configure(account: account(provider))
        XCTAssertTrue(requested.isEmpty)
        readerConnected = true
        controller.setServerAvailable(true)
        await seed.waitFor { requested.count == 2 }
        XCTAssertEqual(requested, ["a", "b"], "the selection first, then the row after it")
        XCTAssertEqual(engine.count("prepare"), 0)
        controller.setServerAvailable(false)
        try XCTUnwrap(replies.removeValue(forKey: "a"))(nil)
        controller.setServerAvailable(true)
        await seed.waitFor { requested.count == 4 }
        XCTAssertEqual(requested, ["a", "b", "a", "b"])
        try XCTUnwrap(replies.removeValue(forKey: "a"))(seed.tracks[0])
        await seed.waitFor { engine.count("prepare") == 1 }
        let restored = try XCTUnwrap(queue.snapshot().snapshot?.currentSession)
        let outgoing = DulcetPlaybackAttemptID(restored.attemptId)
        XCTAssertTrue(engine.emit(.ready(attemptID: outgoing, duration: 120, seekability: .seekable)))
        await seed.waitFor { controller.currentPresentation.nowPlaying?.phase == .paused }
        XCTAssertEqual(engine.count("play"), 0, "A cold restore stays paused")

        controller.send(.play)
        XCTAssertTrue(engine.emit(.playbackProgressBegan(attemptID: outgoing, wallClock: Date(), mediaPosition: 2)))
        await seed.waitFor { queue.snapshot().snapshot?.currentSession?.phase == "Progressing" }
        XCTAssertEqual(requested, ["a", "b", "a", "b"], "The preload waits for the answer already on its way")
        XCTAssertEqual(engine.count("preload"), 0, "The successor needs its own exact metadata")
        try XCTUnwrap(replies.removeValue(forKey: "b"))(nil)
        clock.advance(milliseconds: 5_000)
        XCTAssertTrue(engine.emit(.positionChanged(attemptID: outgoing, mediaPosition: 7,
            monotonicTime: .init(uptimeNanoseconds: 7_000_000_000))))
        await seed.waitFor { replies["b"] != nil }
        try XCTUnwrap(replies.removeValue(forKey: "b"))(nil)
        clock.advance(milliseconds: 30_000)
        XCTAssertTrue(engine.emit(.positionChanged(attemptID: outgoing, mediaPosition: 37,
            monotonicTime: .init(uptimeNanoseconds: 37_000_000_000))))
        await seed.waitFor { queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 37_000 }
        XCTAssertNil(replies["b"], "Active playback cannot poll repeatedly for a missing item")

        controller.setServerAvailable(false)
        controller.setServerAvailable(true)
        await seed.waitFor { replies["b"] != nil }
        XCTAssertEqual(requested, ["a", "b", "a", "b", "b", "b"])
        try XCTUnwrap(replies.removeValue(forKey: "b"))(seed.tracks[1])
        await seed.waitFor { engine.count("preload") == 1 }
        let next = try XCTUnwrap(engine.commands.first { $0.kind == "preload" })
        let incoming = DulcetPlaybackAttemptID(try XCTUnwrap(next.attempt))
        XCTAssertTrue(engine.emit(.endedNaturally(attemptID: outgoing, finalPosition: 120)))
        XCTAssertTrue(engine.emit(.advancedToPreloaded(oldAttemptID: outgoing, newAttemptID: incoming)))
        XCTAssertTrue(engine.emit(.playbackProgressBegan(attemptID: incoming, wallClock: Date(), mediaPosition: 1)))
        await seed.waitFor { controller.currentPresentation.nowPlaying?.current.id == seed.tracks[1].id }
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.current.id, seed.tracks[1].id)
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.isPlaying, true)
        XCTAssertEqual(engine.count("prepare"), 1, "The successor uses the native preload")
    }

    func testBoundaryLookupPreparesOnlyTheSelectedEntryAndHonorsPause() async throws {
        for pause in [false, true] {
            let (fixture, first) = try await playingWithUnreadSuccessor()
            let hidden = try XCTUnwrap(fixture.tracks.last)
            var lookups: [HeldQueueTrackLookup] = []
            var replies: [@MainActor (DulcetTrack?) -> Void] = []
            fixture.controller.lookupQueuedTrack = { id, reply in
                XCTAssertEqual(id, hidden.id)
                let request = HeldQueueTrackLookup()
                lookups.append(request)
                replies.append(reply)
                return request
            }
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { lookups.count == 1 }
            fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
            await fixture.waitFor { lookups.count == 2 }
            let selected = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
            XCTAssertEqual(selected.rawId, hidden.id.rawID)
            XCTAssertEqual(fixture.engine.count("prepare"), 1)
            if pause { fixture.controller.send(.pause) }
            let priorPlays = fixture.engine.count("play")
            try XCTUnwrap(replies.first)(hidden) // The fill's own answer names the row and starts nothing.
            XCTAssertEqual(fixture.engine.count("prepare"), 1)
            try XCTUnwrap(replies.last)(hidden)
            let incoming = try await fixture.waitForPrepare(rawID: hidden.id.rawID, after: 1)
            XCTAssertEqual(incoming.rawValue, selected.attemptId)
            fixture.emit(.ready(attemptID: incoming, duration: 120, seekability: .seekable))
            await fixture.waitFor {
                pause ? fixture.controller.currentPresentation.nowPlaying?.phase == .paused
                    : fixture.engine.count("play") > priorPlays
            }
            XCTAssertEqual(fixture.engine.count("play") - priorPlays, pause ? 0 : 1)
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId, selected.playbackSessionId)
        }
    }

    func testExplicitPlayCanFinishAnUnreadLookupAfterFiveSeconds() async throws {
        let seed = makeFixture(tracks: ["a"])
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        _ = try await seed.waitForPrepare(rawID: "a")

        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: [])
        defer { controller.disconnect(); queue.close() }
        controller.configure(account: account(provider))
        XCTAssertNil(queue.snapshot().snapshot?.currentSession)
        let lookup = HeldQueueTrackLookup()
        var reply: (@MainActor (DulcetTrack?) -> Void)?
        controller.lookupQueuedTrack = { _, completion in
            reply = completion
            return lookup
        }
        controller.send(.play)
        let finish = try XCTUnwrap(reply)
        try await Task.sleep(for: .seconds(5))
        XCTAssertFalse(lookup.cancelled)
        finish(seed.tracks[0])
        await seed.waitFor { engine.count("prepare") == 1 }
        let attempt = try XCTUnwrap(queue.snapshot().snapshot?.currentSession?.attemptId)
        XCTAssertTrue(engine.emit(.ready(attemptID: .init(attempt), duration: 120, seekability: .seekable)))
        await seed.waitFor { engine.count("play") == 1 }
        XCTAssertEqual(engine.count("play"), 1)
    }

    func testUnreadSuccessorRecoversAfterLookupFailureOrDeadlineOnASingleAddress() async throws {
        for timesOut in [false, true] {
            let (fixture, first) = try await playingWithUnreadSuccessor()
            let successor = try XCTUnwrap(fixture.tracks.last)
            let lookup = HeldQueueTrackLookup()
            var replies: [@MainActor (DulcetTrack?) -> Void] = []
            var expire: CheckedContinuation<Void, Never>?
            var delays: [Int64] = []
            fixture.controller.startTrackLookupSleep = {
                await withCheckedContinuation { expire = $0 }
            }
            fixture.controller.routeRecoverySleep = { delay in
                delays.append(delay)
                if delay > 0 { try await Task.sleep(for: .seconds(120)) }
            }
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
            fixture.controller.lookupQueuedTrack = { id, completion in
                XCTAssertEqual(id, successor.id)
                replies.append(completion)
                return replies.count == 1 ? lookup : HeldQueueTrackLookup()
            }
            fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
            await fixture.waitFor { expire != nil }
            let held = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
            XCTAssertEqual(held.rawId, successor.id.rawID)
            let expireFirst = try XCTUnwrap(expire)
            expire = nil
            if !timesOut { try XCTUnwrap(replies.first)(nil) }
            expireFirst.resume()
            await fixture.waitFor { !delays.isEmpty }
            if timesOut { XCTAssertTrue(lookup.cancelled) }
            XCTAssertGreaterThan(try XCTUnwrap(delays.first), 0)
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, held.attemptId)
            XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed)
            try XCTUnwrap(replies.first)(successor)
            XCTAssertEqual(fixture.engine.count("prepare"), 1, "The expired lookup is no longer authoritative")

            fixture.controller.setServerAvailable(true)
            await fixture.waitFor { replies.count == 2 && expire != nil }
            let expireRetry = try XCTUnwrap(expire)
            try XCTUnwrap(replies.last)(successor)
            expireRetry.resume()
            let retried = try await fixture.waitForPrepare(rawID: successor.id.rawID, after: 1)
            XCTAssertEqual(delays, [2_000, 0])
            XCTAssertNotEqual(retried.rawValue, held.attemptId)
            XCTAssertEqual(fixture.session(ofPrepare: retried), held.playbackSessionId)
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.queueEntryId, held.queueEntryId)
        }
    }

    func testAResumedStartSeedsRecoveryAtItsSavedPosition() async throws {
        let seed = makeFixture(tracks: ["a"])
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        let outgoing = try await seed.waitForPrepare(rawID: "a")
        seed.emit(.ready(attemptID: outgoing, duration: 120, seekability: .seekable))
        seed.emit(.playbackProgressBegan(attemptID: outgoing, wallClock: Date(), mediaPosition: 90))
        seed.emit(.paused(attemptID: outgoing, position: 90))
        await seed.waitFor { seed.queue.snapshot().snapshot?.currentSession?.phase == "Paused" }

        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: seed.tracks)
        defer { controller.disconnect(); queue.close() }
        controller.configure(account: account(provider))
        controller.restorePersistedQueue(with: seed.tracks, catalogCoverage: .wholeLibrary)
        await seed.waitFor { engine.count("prepare") == 1 }
        XCTAssertEqual(engine.count("prepare"), 1)
        XCTAssertEqual(controller.routeRecoveryFailedAtMilliseconds, 90_000,
                       "A failure before first audio must keep the resumed start's recovery baseline")
    }

    func testAutomaticOpeningCorrectionRestoresTheSavedPositionByRange() async throws {
        let url = try atmosServer().baseURL.absoluteString
        let seed = makeFixture(tracks: ["a"], serverURL: url)
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        let outgoing = try await seed.waitForPrepare(rawID: "a")
        seed.emit(.ready(attemptID: outgoing, duration: 120, seekability: .seekable))
        seed.emit(.playbackProgressBegan(attemptID: outgoing, wallClock: Date(), mediaPosition: 90))
        seed.emit(.paused(attemptID: outgoing, position: 90))
        await seed.waitFor { seed.queue.snapshot().snapshot?.currentSession?.phase == "Paused" }

        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: seed.tracks)
        defer { controller.disconnect(); queue.close() }
        controller.configure(account: atmosAccount(url))
        let suite = "quality-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        await seed.waitFor { controller.nextStreamingQuality == .automatic }
        controller.restorePersistedQueue(with: seed.tracks, catalogCoverage: .wholeLibrary)
        await seed.waitFor { engine.count("prepare") == 1 }
        let first = try XCTUnwrap(controller.currentRead)
        controller.mediaSample(first.attempt, kbps: 780, total: 30_000_000)
        await seed.waitFor { engine.count("prepare") == 2 }
        let corrected = try XCTUnwrap(controller.currentRead)
        XCTAssertNotEqual(first.attempt, corrected.attempt)
        corrected.delivery.record(.init(contentLength: 3_840_000, supportsByteRanges: true, container: .mp3))
        controller.receiveEngineEvent(.ready(attemptID: .init(corrected.attempt), duration: 120, seekability: .seekable))
        await seed.waitFor { engine.commands.last { $0.kind == "seek" }?.position == 90 }
        XCTAssertEqual(engine.commands.last { $0.kind == "seek" }?.position, 90)
    }

    /// A relaunch presents every persisted AutoPlay row, not only the ones the device cache can
    /// still name (OBSERVED on an iPhone, 2026-12-08: seven AutoPlay rows before the kill, one
    /// after). The core keeps all four rows; the catalog starts with just the current track and
    /// `ap-3`, as if only those were cached, and the queued-track lookup can answer for the rest.
    func testARelaunchedQueuePresentsEveryAutoPlayRow() async throws {
        let (seed, autoplayIDs) = try await seedPausedQueueWithFourAutoPlayRows()
        let relaunch = relaunchCachingOnlyCurrentAndAp3(seed)
        let controller = relaunch.controller, engine = relaunch.engine
        defer { controller.disconnect(); relaunch.queue.close() }
        var asked: [String] = []
        // Wired after configure: the launch's own unread-selection lookup must not stand in for
        // the metadata fill these rows need. It answers at once, as a cached reader can.
        controller.lookupQueuedTrack = { id, completion in
            asked.append(id.rawID)
            completion(seed.tracks.first { $0.id == id && $0.id.rawID.hasPrefix("ap-") })
            return HeldQueueTrackLookup()
        }
        controller.restorePersistedQueue(with: relaunch.cached, catalogCoverage: .wholeLibrary)
        controller.setServerAvailable(true)
        let restored = try XCTUnwrap(controller.currentPresentation.nowPlaying)
        XCTAssertEqual(restored.current.id.rawID, "current")
        XCTAssertEqual(restored.phase, .paused)
        XCTAssertFalse(restored.isPlaying, "a cold restore never starts playing")
        XCTAssertEqual(engine.count("play"), 0)

        await seed.waitFor {
            controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID)
                == ["current"] + autoplayIDs
        }
        XCTAssertEqual(
            controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID),
            ["current"] + autoplayIDs,
            "every persisted AutoPlay row is presented, in order"
        )
        XCTAssertEqual(asked.sorted(), ["ap-1", "ap-2", "ap-4"],
                       "each missing row is read once, though every answer arrives before the batch ends")
        XCTAssertEqual(engine.count("play"), 0, "filling missing metadata starts nothing")
        let after = try XCTUnwrap(controller.currentPresentation.nowPlaying)
        XCTAssertEqual(after.current.id.rawID, "current", "the restored selection is unchanged")
        XCTAssertEqual(after.elapsed, restored.elapsed, "the restored position is unchanged")
        XCTAssertEqual(after.phase, restored.phase, "the rows arrive without a new playback state")
        XCTAssertEqual(controller.routeRecoveryFailedAtMilliseconds, 90_000,
                       "the restored start still resumes from the saved position")
    }

    /// AutoPlay answers with eight tracks no library read has seen, then the app is killed. The
    /// relaunch has no network: a queued-track lookup is never answered. Every AutoPlay row is
    /// still named at once, in order, from what the device kept when the queue took the rows.
    func testAutoPlayRowsRestoreFromTheDeviceAfterARelaunchWithNoNetwork() async throws {
        let seed = makeFixture(tracks: ["only"])
        let autoplayIDs = (1...8).map { "unseen-\($0)" }
        let answer = autoplayIDs.map { rawID in
            DulcetTrack(
                id: DulcetProviderItemID(providerInstanceID: provider, rawID: rawID),
                title: "AutoPlay \(rawID)",
                credits: [DulcetCredit(role: .artist, name: "Artist \(rawID)",
                                       id: DulcetProviderItemID(providerInstanceID: provider, rawID: "artist-\(rawID)"))],
                albumTitle: "Album \(rawID)",
                duration: .seconds(200),
                sourceContainer: .flac,
                mediaSourceID: nil,
                artwork: DulcetArtwork(seed: rawID, palette: .indigoCoral,
                                       remoteReference: DulcetArtworkReference(serverID: provider, artworkKey: "cover-\(rawID)")),
                albumID: DulcetProviderItemID(providerInstanceID: provider, rawID: "album-\(rawID)")
            )
        }
        seed.controller.startAutoplayCandidates = { _, _, _, _, completion in
            completion(.init(tracks: answer, errorKind: nil, retryAfterMilliseconds: nil))
            return HeldAutoplayOperation()
        }
        enableAutoplay(seed)
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        let playing = try await seed.waitForPrepare(rawID: "only")
        seed.emit(.ready(attemptID: playing, duration: 120, seekability: .seekable))
        seed.emit(.playbackProgressBegan(attemptID: playing, wallClock: Date(), mediaPosition: 1))
        await seed.waitFor { seed.queue.snapshot().snapshot?.entries.count == 1 + autoplayIDs.count }
        XCTAssertEqual(seed.queue.snapshot().snapshot?.entries.map(\.rawId), ["only"] + autoplayIDs,
                       "the queue took every AutoPlay row")
        seed.emit(.paused(attemptID: playing, position: 30))
        await seed.waitFor { seed.queue.snapshot().snapshot?.currentSession?.phase == "Paused" }

        // The relaunch's reader knows only the track that was playing. A queued-track lookup is
        // never answered, as with no network; the server is marked available so that any row
        // still unnamed would be asked for, and be seen asking.
        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let cached = seed.tracks.filter { $0.id.rawID == "only" }
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: cached)
        defer { controller.disconnect(); queue.close() }
        controller.configure(account: account(provider))
        var asked: [String] = []
        controller.lookupQueuedTrack = { id, _ in
            asked.append(id.rawID)
            return HeldQueueTrackLookup()
        }
        controller.restorePersistedQueue(with: cached, catalogCoverage: .wholeLibrary)
        controller.setServerAvailable(true)

        let restored = try XCTUnwrap(controller.currentPresentation.nowPlaying)
        XCTAssertEqual(restored.queueEntries.map(\.track.id.rawID), ["only"] + autoplayIDs,
                       "every AutoPlay row is named at launch, in order, before any network read")
        let last = try XCTUnwrap(restored.queueEntries.last?.track)
        XCTAssertEqual(last.title, "AutoPlay unseen-8")
        XCTAssertEqual(last.credits.map(\.name), ["Artist unseen-8"])
        XCTAssertEqual(last.albumTitle, "Album unseen-8")
        XCTAssertEqual(last.albumID?.rawID, "album-unseen-8")
        XCTAssertEqual(last.artwork.remoteReference?.artworkKey, "cover-unseen-8")
        XCTAssertEqual(last.duration, .seconds(200))
        XCTAssertEqual(asked, [], "no row waited on a lookup")
        XCTAssertEqual(engine.count("play"), 0, "a cold restore never starts playing")
    }

    /// The server drops while the fill's reads are out and comes back before they answer. The
    /// late answers belong to the old connection and change nothing; the new connection reads
    /// the rows again and shows them.
    func testARelaunchFillInterruptedByAServerDropFillsOnTheNextConnection() async throws {
        let (seed, autoplayIDs) = try await seedPausedQueueWithFourAutoPlayRows()
        let relaunch = relaunchCachingOnlyCurrentAndAp3(seed)
        let controller = relaunch.controller
        defer { controller.disconnect(); relaunch.queue.close() }
        var held: [(id: DulcetProviderItemID, reply: @MainActor (DulcetTrack?) -> Void)] = []
        controller.lookupQueuedTrack = { id, completion in
            held.append((id, completion))
            return HeldQueueTrackLookup()
        }
        controller.restorePersistedQueue(with: relaunch.cached, catalogCoverage: .wholeLibrary)
        controller.setServerAvailable(true)
        XCTAssertFalse(held.isEmpty, "the fill reads the missing rows")
        let firstConnection = held
        held = []

        controller.setServerAvailable(false)
        controller.setServerAvailable(true)
        for lookup in firstConnection {
            lookup.reply(seed.tracks.first { $0.id == lookup.id })
        }
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID),
                       ["current", "ap-3"], "answers to the connection that ended change nothing")

        // The new connection asked again, and its answers are the ones that count.
        while let lookup = held.first {
            held.removeFirst()
            lookup.reply(seed.tracks.first { $0.id == lookup.id })
        }
        await seed.waitFor {
            controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID)
                == ["current"] + autoplayIDs
        }
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID),
                       ["current"] + autoplayIDs)
    }

    /// The reader can say "server available" while it is still connecting, and answer nothing.
    /// When it then connects without the server ever going away, the rows that answered nothing
    /// are read again, rather than staying hidden until the next disconnect.
    func testARelaunchFillAsksAgainWhenTheReaderFinishesConnecting() async throws {
        let (seed, autoplayIDs) = try await seedPausedQueueWithFourAutoPlayRows()
        let relaunch = relaunchCachingOnlyCurrentAndAp3(seed)
        let controller = relaunch.controller
        defer { controller.disconnect(); relaunch.queue.close() }
        var readerConnected = false
        controller.lookupQueuedTrack = { id, completion in
            completion(readerConnected ? seed.tracks.first { $0.id == id } : nil)
            return HeldQueueTrackLookup()
        }
        controller.restorePersistedQueue(with: relaunch.cached, catalogCoverage: .wholeLibrary)
        controller.setServerAvailable(true)
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID),
                       ["current", "ap-3"], "a reader still connecting names nothing")

        readerConnected = true
        controller.setServerAvailable(true)
        await seed.waitFor {
            controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID)
                == ["current"] + autoplayIDs
        }
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID),
                       ["current"] + autoplayIDs)
    }

    /// The last launch: `current` paused at 90 s with four AutoPlay rows behind it.
    private func seedPausedQueueWithFourAutoPlayRows() async throws -> (Fixture, [String]) {
        let seed = makeFixture(tracks: ["current", "ap-1", "ap-2", "ap-3", "ap-4"])
        let current = try XCTUnwrap(seed.tracks.first { $0.id.rawID == "current" })
        seed.controller.replaceQueueAndPlay(DulcetPlaybackQueueIntent(
            tracks: [current],
            sourceKind: .album,
            sourceID: DulcetProviderItemID(providerInstanceID: provider, rawID: "album"),
            sourceDisplayName: "System album",
            startIndex: 0,
            shuffle: false
        ))
        let playing = try await seed.waitForPrepare(rawID: "current")
        seed.emit(.ready(attemptID: playing, duration: 120, seekability: .seekable))
        seed.emit(.playbackProgressBegan(attemptID: playing, wallClock: Date(), mediaPosition: 90))
        seed.emit(.paused(attemptID: playing, position: 90))
        await seed.waitFor { seed.queue.snapshot().snapshot?.currentSession?.phase == "Paused" }
        XCTAssertEqual(seed.queue.snapshot().snapshot?.currentSession?.phase, "Paused")
        let autoplayIDs = ["ap-1", "ap-2", "ap-3", "ap-4"]
        XCTAssertNil(seed.queue.setAutoplay(enabled: true).errorKind)
        let ask = try XCTUnwrap(seed.queue.takeAutoplayRequest(), "the queue's tail asks AutoPlay for more")
        let appended = seed.queue.appendAutoplay(key: ask.key, items: autoplayIDs.map {
            ApplePlaybackQueueItemDto(providerInstanceId: provider, rawId: $0, durationMilliseconds: 120_000)
        })
        XCTAssertNil(appended.errorKind)
        XCTAssertEqual(seed.queue.snapshot().snapshot?.entries.map(\.rawId),
                       ["current"] + autoplayIDs, "the seed is what the relaunch must restore")
        return (seed, autoplayIDs)
    }

    /// The relaunch: only the current track and `ap-3` are cached, so only they are in the catalog.
    private func relaunchCachingOnlyCurrentAndAp3(_ seed: Fixture) -> (
        controller: DulcetCorePlaybackController, engine: RecordingCommandEngine,
        queue: ApplePlaybackQueueClient, cached: [DulcetTrack]
    ) {
        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let cached = seed.tracks.filter { ["current", "ap-3"].contains($0.id.rawID) }
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: cached)
        controller.configure(account: account(provider))
        return (controller, engine, queue, cached)
    }

    func testEditingAwayAnUnreadSuccessorRetiresItsPreloadRetry() async throws {
        for replace in [false, true] {
            let (fixture, first) = try await playingWithUnreadSuccessor()
            let successor = try XCTUnwrap(fixture.tracks.last)
            let clock = VirtualRecoveryClock()
            fixture.controller.routeRecoveryNow = { clock.now }
            var requested: [DulcetProviderItemID] = []
            fixture.controller.lookupQueuedTrack = { id, reply in
                requested.append(id)
                reply(nil)
                return HeldQueueTrackLookup()
            }
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { requested == [successor.id] }
            XCTAssertEqual(fixture.controller.preloadLookupRetry?.trackID, successor.id)
            if replace {
                XCTAssertTrue(fixture.controller.edit(.playNext(fixture.addition(["b"]))))
                _ = try await fixture.waitForPreload(rawID: "b")
            } else {
                XCTAssertTrue(fixture.controller.edit(.clearUpcoming))
            }
            XCTAssertNil(fixture.controller.preloadLookupRetry)
            clock.advance(milliseconds: 6_000)
            fixture.emit(.positionChanged(attemptID: first, mediaPosition: 7,
                monotonicTime: .init(uptimeNanoseconds: 7_000_000_000)))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 7_000 }
            XCTAssertEqual(requested, [successor.id])
        }
    }

    func testNextRetiresBoundaryLookupBeforeLateSuccess() async throws {
        let (fixture, first) = try await playingWithUnreadSuccessor()
        let hidden = try XCTUnwrap(fixture.tracks.last)
        let lookup = HeldQueueTrackLookup()
        var reply: (@MainActor (DulcetTrack?) -> Void)?
        fixture.controller.lookupQueuedTrack = { _, completion in
            reply = completion
            return lookup
        }
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        await fixture.waitFor { reply != nil }
        let handOvers = fixture.engine.handOvers.count
        fixture.controller.send(.next)
        let next = try await fixture.waitForPrepare(rawID: "b", after: 1)
        XCTAssertEqual(Array(fixture.engine.handOvers.dropFirst(handOvers)), [true])
        XCTAssertTrue(lookup.cancelled)
        try XCTUnwrap(reply)(hidden)
        await Task.yield()
        XCTAssertEqual(fixture.engine.count("prepare"), 2)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, next.rawValue)
    }

    private func playingWithUnreadSuccessor() async throws -> (Fixture, DulcetPlaybackAttemptID) {
        let fixture = makeFixture(tracks: ["a", "b", "x"], unreadRawID: "x")
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.engine.count("play") > 0 }
        let insertion = fixture.queue.enqueue(insertion: ApplePlaybackQueueInsertionDto(
            items: [ApplePlaybackQueueItemDto(providerInstanceId: provider, rawId: "x", durationMilliseconds: 120_000)],
            sourceKind: "search", sourceRawId: nil, sourceDisplayName: "Search", mode: "playNext"
        ), allowUnavailable: false)
        XCTAssertNil(insertion.errorKind)
        return (fixture, first)
    }

    func testColdTranscodeAtZeroServerOffsetNeverClaimsNativeSeekability() async throws {
        let fixture = makeFixture(tracks: ["a"], sourceContainer: .flac)
        let qualitySuite = "cold-route-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: qualitySuite))
        defer { defaults.removePersistentDomain(forName: qualitySuite) }
        let quality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        quality.setNetwork(.metered)
        quality.setPreference(DulcetStreamingQualityPreference(unmetered: .original, metered: .kbps96))
        fixture.controller.streamingQuality = quality
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
        await fixture.waitFor {
            fixture.queue.snapshot().snapshot?.currentSession?.seekability == "NotSeekable"
        }
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        XCTAssertEqual(session.seekability, "NotSeekable")
        XCTAssertFalse(fixture.queue.acceptsCommand(playbackSessionId: session.playbackSessionId, requiresSeekable: true),
            "A decoder's optimistic Ready cannot seek an absolute checkpoint into a fresh cold transcode")
        fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 1))
        fixture.emit(.failedAfterPartial(attemptID: attempt, position: 40, error: .protocolViolation))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        let prepares = fixture.engine.count("prepare"), plays = fixture.engine.count("play")
        fixture.controller.send(.retry)
        let retried = try await fixture.waitForPrepare(rawID: "a", after: prepares)
        fixture.emit(.ready(attemptID: retried, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.engine.count("play") > plays }
        XCTAssertEqual(fixture.engine.count("seek"), 0,
            "A zero-offset cold restart must not seek the old absolute checkpoint even when AVPlayer claims seekability")
        fixture.emit(.playbackProgressBegan(attemptID: retried, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor {
            fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 1_000
        }
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds, 1_000,
            "An unpositioned restart reports the decoder's true time, without an invented origin")
    }

    func testRunawayPreloadRefetchLoopStopsAtPerTrackCapWithoutStealingPlaybackRecovery() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        fixture.controller.maxAutomaticStreamRefetches = 2
        let clock = VirtualRecoveryClock()
        fixture.controller.routeRecoveryNow = { clock.now }
        fixture.controller.routeRecoverySleep = { ms in
            clock.advance(milliseconds: ms)
            await Task.yield()
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))

        // Routine credential refresh (.sourceRefreshRequired) and serverBusy (429) on preload
        // must NOT count against the preload cap.
        let refreshPreload = try await fixture.waitForPreload(rawID: "b", after: 0)
        fixture.emit(.sourceRefreshRequired(attemptID: refreshPreload.attempt, reason: .expired))
        await fixture.waitFor {
            fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == refreshPreload.attempt.rawValue }
        }
        fixture.controller.send(.setShuffle(false))

        let busyPreload = try await fixture.waitForPreload(rawID: "b", after: 1)
        fixture.emit(.failedBeforeStart(attemptID: busyPreload.attempt, error: .serverBusy(retryAfter: 5)))
        await fixture.waitFor {
            fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == busyPreload.attempt.rawValue }
        }
        clock.advance(milliseconds: 6_000)
        fixture.controller.send(.setShuffle(false))

        // Drive repeated preload failures of the song itself on track "b" up to the preload cap (2).
        for iteration in 1 ... 2 {
            let preload = try await fixture.waitForPreload(rawID: "b", after: iteration + 1)
            fixture.emit(.failedBeforeStart(attemptID: preload.attempt, error: .sourceUnavailable))
            await fixture.waitFor {
                fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == preload.attempt.rawValue }
            }
            if iteration == 1 {
                fixture.controller.send(.setShuffle(false))
            }
        }
        // Triggering preload again must now decline track "b" instead of re-fetching it a 3rd time.
        let preloadsBefore = fixture.engine.count("preload")
        fixture.controller.send(.setShuffle(false))
        await fixture.waitFor { fixture.controller.preloadLog.contains("declined-retry-limit") }
        XCTAssertEqual(fixture.engine.count("preload"), preloadsBefore,
            "capped track must not be preloaded again automatically")

        // B2: skipping to "b" gives it a fresh playback recovery budget — preload failures must
        // NEVER take away route recovery once "b" becomes the current track.
        fixture.controller.send(.next)
        let bAttempt = try await fixture.waitForPrepare(rawID: "b")
        fixture.emit(.ready(attemptID: bAttempt, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: bAttempt, wallClock: Date(), mediaPosition: 1))
        let preparesBeforeRecovery = fixture.engine.count("prepare")
        fixture.emit(.failedAfterPartial(attemptID: bAttempt, position: 35, error: .transport))
        let bRecovered = try await fixture.waitForPrepare(rawID: "b", after: preparesBeforeRecovery)
        XCTAssertNotEqual(bRecovered, bAttempt,
            "a song whose preload hit its cap must still get route recovery when current")
        XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed)
        fixture.emit(.ready(attemptID: bRecovered, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.engine.commands.last { $0.kind == "seek" }?.position == 35 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 35)

        // S3: an unrelated terminal error (e.g. .protocolViolation) on a track never reports
        // retryLimitReached even if episodes were previously recorded.
        fixture.emit(.playbackProgressBegan(attemptID: bRecovered, wallClock: Date(), mediaPosition: 35))
        fixture.emit(.failedAfterPartial(attemptID: bRecovered, position: 36, error: .protocolViolation))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        XCTAssertEqual(fixture.controller.currentPresentation.failure?.retryLimitReached, false,
            "non-counted failure kinds must not claim repeated-failure exhaustion")
    }

    func testTwoSeparateThirtySecondOutagesInOneSongBothRideOutAndResume() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        let clock = VirtualRecoveryClock()
        var recordedDelays: [Int64] = []
        fixture.controller.routeRecoveryNow = { clock.now }
        fixture.controller.routeRecoverySleep = { ms in
            recordedDelays.append(ms)
            clock.advance(milliseconds: ms)
            await Task.yield()
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        var attempt = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: attempt, duration: 240, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

        // Outage 1 at 40 s: lasts 30 s across four backoff probes (2 + 4 + 8 + 16 = 30 s), then recovers.
        var prepares = fixture.engine.count("prepare")
        fixture.emit(.failedAfterPartial(attemptID: attempt, position: 40, error: .transport))
        for probe in 1 ... 3 {
            let failedProbe = try await fixture.waitForPrepare(rawID: "a", after: prepares)
            prepares = fixture.engine.count("prepare")
            XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed, "probe \(probe) must stay in recovery")
            fixture.emit(.failedBeforeStart(attemptID: failedProbe, error: .transport))
        }
        let recovered1 = try await fixture.waitForPrepare(rawID: "a", after: prepares)
        fixture.emit(.ready(attemptID: recovered1, duration: 240, seekability: .seekable))
        await fixture.waitFor { fixture.engine.commands.last { $0.kind == "seek" }?.position == 40 }
        fixture.emit(.playbackProgressBegan(attemptID: recovered1, wallClock: Date(), mediaPosition: 40))
        // Sustained playback past the failure position (40 s -> 80 s) clears the recovery-episode budget.
        fixture.emit(.positionChanged(attemptID: recovered1, mediaPosition: 80, monotonicTime: .init(uptimeNanoseconds: 80_000_000_000)))
        attempt = recovered1

        // Outage 2 at 80 s in the same song: also lasts 30 s (4 probes) and must ride out and resume cleanly.
        prepares = fixture.engine.count("prepare")
        fixture.emit(.failedAfterPartial(attemptID: attempt, position: 80, error: .transport))
        for probe in 1 ... 3 {
            let failedProbe = try await fixture.waitForPrepare(rawID: "a", after: prepares)
            prepares = fixture.engine.count("prepare")
            XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed, "outage 2 probe \(probe) must stay in recovery")
            fixture.emit(.failedBeforeStart(attemptID: failedProbe, error: .transport))
        }
        let recovered2 = try await fixture.waitForPrepare(rawID: "a", after: prepares)
        fixture.emit(.ready(attemptID: recovered2, duration: 240, seekability: .seekable))
        await fixture.waitFor { fixture.engine.commands.last { $0.kind == "seek" }?.position == 80 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 80,
            "second 30 s outage in the same song must resume at its confirmed position")
        fixture.emit(.playbackProgressBegan(attemptID: recovered2, wallClock: Date(), mediaPosition: 80))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
        XCTAssertGreaterThanOrEqual(recordedDelays.count, 8, "both 30 s outages ran their full 4-probe backoff schedules")
    }

    func testStalledSeekReportsConfirmedZeroDuringRecovery() async throws {
        let fixture = try await previousFixture(index: 1, position: 12)
        defer { fixture.controller.disconnect() }
        fixture.controller.routeRecoverySleep = { _ in try await Task.sleep(for: .seconds(30)) }
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        let id = DulcetPlaybackAttemptID(session.attemptId)
        fixture.emit(.seekCompleted(attemptID: id, from: 12, to: 0))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.elapsed == .zero }
        fixture.engine.holdSeekCompletions = true
        fixture.controller.send(.seek(.seconds(85)))
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.elapsed, .seconds(85))
        fixture.emit(.failedAfterPartial(attemptID: id, position: 0, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.elapsed == .zero }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .buffering)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.elapsed, .zero)
    }

    func testRouteRecoveryHoldsResumesAtConfirmedPositionGivesUpAtSixtySecondsAndCapsRepeatLoop() async throws {
        // (a) Mid-song transport failure is held as buffering (not failed), then restarted at confirmed position.
        do {
            let fixture = makeFixture(tracks: ["a", "b"])
            let clock = VirtualRecoveryClock()
            var gateOpen = false
            fixture.controller.routeRecoveryNow = { clock.now }
            fixture.controller.routeRecoverySleep = { ms in
                clock.advance(milliseconds: ms)
                while !gateOpen { try await Task.sleep(for: .milliseconds(5)) }
            }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 180, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

            let preparesBefore = fixture.engine.count("prepare")
            fixture.emit(.failedAfterPartial(attemptID: first, position: 42, error: .transport))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .buffering }
            XCTAssertEqual(fixture.controller.currentPresentation.status, .ready,
                "mid-song transport failure must be held in buffering rather than failing immediately")
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .buffering)

            gateOpen = true
            let restarted = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
            XCTAssertNotEqual(restarted, first)
            fixture.emit(.ready(attemptID: restarted, duration: 180, seekability: .seekable))
            await fixture.waitFor { fixture.engine.commands.last { $0.kind == "seek" }?.position == 42 }
            XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 42,
                "route recovery must resume at the confirmed failure position")
        }

        // (b) Server staying down through a configured 60 s recovery budget transitions to .failed once spent.
        do {
            let fixture = makeFixture(tracks: ["a", "b"])
            let clock = VirtualRecoveryClock()
            fixture.controller.routeRecoveryBudgetMilliseconds = 60_000
            fixture.controller.routeRecoveryNow = { clock.now }
            fixture.controller.routeRecoverySleep = { ms in
                clock.advance(milliseconds: ms)
                await Task.yield()
            }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 180, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

            var prepares = fixture.engine.count("prepare")
            fixture.emit(.failedAfterPartial(attemptID: first, position: 40, error: .transport))
            // Keep failing every probe until the 60 s budget expires.
            for _ in 0 ..< 8 {
                if fixture.controller.currentPresentation.status == .failed { break }
                await fixture.waitFor {
                    fixture.engine.count("prepare") > prepares || fixture.controller.currentPresentation.status == .failed
                }
                if fixture.controller.currentPresentation.status == .failed { break }
                let probeAttempt = try await fixture.waitForPrepare(rawID: "a", after: prepares)
                prepares = fixture.engine.count("prepare")
                fixture.emit(.failedBeforeStart(attemptID: probeAttempt, error: .transport))
            }
            await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
            XCTAssertEqual(fixture.controller.currentPresentation.status, .failed,
                "recovery against a server that stays down must fail once the 60 s budget is spent")
            XCTAssertEqual(fixture.controller.currentPresentation.failure?.retryLimitReached, false,
                "spending a single 60 s outage budget is not a repeated-failure loop")
        }

        // (c) Repeated failures at the same position within 30 s stop at routeRecoveryRestartLimit (5)
        //     with retryLimitReached == true, and Next/Previous or manual Retry clears the cap.
        do {
            let fixture = makeFixture(tracks: ["a", "b"])
            let clock = VirtualRecoveryClock()
            fixture.controller.routeRecoveryNow = { clock.now }
            fixture.controller.routeRecoverySleep = { ms in
                clock.advance(milliseconds: ms)
                await Task.yield()
            }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            var attempt = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: attempt, duration: 180, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

            var restartsObserved = 0
            for cycle in 1 ... 8 {
                let preparesBefore = fixture.engine.count("prepare")
                fixture.emit(.failedAfterPartial(attemptID: attempt, position: 40 + TimeInterval(cycle - 1) * 0.5, error: .transport))
                await fixture.waitFor {
                    fixture.engine.count("prepare") > preparesBefore || fixture.controller.currentPresentation.status == .failed
                }
                if fixture.controller.currentPresentation.status == .failed { break }
                restartsObserved += 1
                attempt = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
                fixture.emit(.ready(attemptID: attempt, duration: 180, seekability: .seekable))
                fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 40))
            }
            XCTAssertEqual(restartsObserved, 5, "same-spot drop loop must stop at the 5-restart cap")
            XCTAssertEqual(fixture.controller.currentPresentation.status, .failed)
            XCTAssertEqual(fixture.controller.currentPresentation.failure?.retryLimitReached, true)

            // Explicit Next + Previous resets the entry's recovery count (not just the flag).
            let preparesBeforeNext = fixture.engine.count("prepare")
            fixture.controller.send(.next)
            _ = try await fixture.waitForPrepare(rawID: "b", after: preparesBeforeNext)
            let preparesBeforePrev = fixture.engine.count("prepare")
            fixture.controller.send(.previous)
            let restartedA = try await fixture.waitForPrepare(rawID: "a", after: preparesBeforePrev)
            fixture.emit(.ready(attemptID: restartedA, duration: 180, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: restartedA, wallClock: Date(), mediaPosition: 1))
            let preparesBeforeRecovered = fixture.engine.count("prepare")
            fixture.emit(.failedAfterPartial(attemptID: restartedA, position: 40, error: .transport))
            let recoveredAfterSkip = try await fixture.waitForPrepare(rawID: "a", after: preparesBeforeRecovered)
            XCTAssertNotEqual(recoveredAfterSkip, restartedA,
                "explicit Next/Previous must reset the recovery count so the song can recover again")
        }
    }

    /// With nothing further on this phone, a song ending or a Next during a dropout ended the queue:
    /// the music stopped for good and the server's return started nothing. The next song now waits
    /// for the server and plays when it is back.
    func testADropoutWithNothingSavedHoldsTheNextSongInsteadOfEndingTheQueue() async throws {
        for bySkip in [false, true] {
            let fixture = makeFixture(tracks: ["a", "b", "c"], downloadController: EmptyLocalDownloads())
            let clock = VirtualRecoveryClock()
            fixture.controller.routeRecoveryNow = { clock.now }
            fixture.controller.routeRecoverySleep = { ms in
                if ms > 0 { try await Task.sleep(for: .seconds(120)) }
            }
            fixture.controller.setServerAvailable(true)
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }

            fixture.controller.setServerAvailable(false)
            if bySkip { fixture.controller.send(.next) } else { fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120)) }
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.rawId == "b" }
            let held = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession, "skip \(bySkip): the queue ended in the dropout")
            XCTAssertEqual(held.rawId, "b")
            // Its request, where it makes one, meets the same dropout.
            await fixture.waitFor { fixture.engine.commands.contains { $0.kind == "prepare" && $0.title == "Track b" } }
            if fixture.engine.commands.contains(where: { $0.kind == "prepare" && $0.title == "Track b" }) {
                fixture.emit(.failedBeforeStart(attemptID: DulcetPlaybackAttemptID(held.attemptId), error: .transport))
            }
            try? await Task.sleep(for: .milliseconds(100))
            XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed, "skip \(bySkip)")
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.current.id, fixture.tracks[1].id)

            let prepares = fixture.engine.count("prepare")
            fixture.controller.setServerAvailable(true)
            let resumed = try await fixture.waitForPrepare(rawID: "b", after: prepares)
            fixture.emit(.ready(attemptID: resumed, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: resumed, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true, "skip \(bySkip)")
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.queueEntryId, held.queueEntryId)
        }
    }

    /// While the app signs in, a saved song plays and a streamed one is chosen: the saved one falls
    /// silent, since the screen and Pause are about the new one. Next, a call, and a song that ends
    /// by itself meanwhile do what they do for any song that is still opening.
    func testASongThatWaitsForTheSignInSilencesTheOneBeforeItAndObeysNextAndACall() async throws {
        enum Step { case tap, next, call, naturalEnd }
        for step in [Step.tap, .next, .call, .naturalEnd] {
            let downloads = try CacheBackedLocalDownloads(account: account(provider))
            defer { downloads.close() }
            try downloads.cache("saved")
            let fixture = makeFixture(tracks: ["saved", "remote", "later"], downloadController: downloads, configuresAccount: false)
            defer { fixture.controller.disconnect(); fixture.queue.close() }
            fixture.controller.configureOffline(account: account(provider))
            fixture.controller.setConnectionPending(true, triesAgain: false)
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let saved = try await fixture.waitForPrepare(rawID: "saved")
            fixture.emit(.ready(attemptID: saved, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: saved, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }

            let pauses = fixture.engine.count("pause")
            if step == .naturalEnd { fixture.emit(.endedNaturally(attemptID: saved, finalPosition: 120)) }
            else { fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 1)) }
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.rawId == "remote" }
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.rawId, "remote", "\(step)")
            XCTAssertGreaterThan(fixture.engine.count("pause"), pauses, "\(step): the saved song went on sounding")
            XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed, "\(step)")

            if step == .next {
                fixture.controller.send(.next)
                await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.rawId == "later" }
            }
            if step == .call {
                // The engine still names the saved song, the only one it has.
                fixture.emit(.interruptionBegan(attemptID: saved, shouldResume: false))
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == false }
            }
            let expected = step == .next ? "later" : "remote"
            let plays = fixture.engine.count("play")
            let handOvers = fixture.engine.handOvers.count
            fixture.controller.configure(account: account(provider))
            fixture.controller.setConnectionPending(false, triesAgain: false)
            let attempt = try await fixture.waitForPrepare(rawID: expected)
            // Opened paused until Ready, it read as paused in CarPlay for as long as it opened.
            XCTAssertEqual(Array(fixture.engine.handOvers.dropFirst(handOvers)), step == .call ? [] : [true], "\(step)")
            fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
            if step == .call {
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .paused }
                XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .paused)
                XCTAssertEqual(fixture.engine.count("play"), plays, "the call ended with music nobody asked for")
            } else {
                await fixture.waitFor { fixture.engine.count("play") > plays }
                XCTAssertGreaterThan(fixture.engine.count("play"), plays, "\(step)")
            }
        }
    }

    /// Play Next and Play Later while the server is away keep the song, as they say they did: the
    /// controller allowed it, and the core's Apple face used to drop that permission on the way.
    func testPlayNextAndPlayLaterDuringADropoutKeepTheirSongs() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"], downloadController: EmptyLocalDownloads())
        fixture.controller.setServerAvailable(true)
        fixture.controller.replaceQueueAndPlay(.init(tracks: [fixture.tracks[0]], sourceKind: .library, sourceID: nil,
            sourceDisplayName: "System album", startIndex: 0, shuffle: false))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
        fixture.controller.setServerAvailable(false)
        XCTAssertTrue(fixture.controller.edit(.playLater(fixture.addition(["b"]))))
        XCTAssertTrue(fixture.controller.edit(.playNext(fixture.addition(["c"]))))
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.entries.map(\.rawId), ["a", "c", "b"])
    }

    /// The app opens and signs in; a song tapped in that second or two waits and then plays. It
    /// used to say the server could not be reached.
    func testASongTappedWhileTheAppSignsInStartsWhenItHas() async throws {
        enum Ending { case connects, pausedThenConnects, fails }
        for ending in [Ending.connects, .pausedThenConnects, .fails] {
            let fixture = makeFixture(tracks: ["a", "b"], downloadController: EmptyLocalDownloads(), configuresAccount: false)
            fixture.controller.configureOffline(account: account(provider))
            fixture.controller.setConnectionPending(true, triesAgain: false)
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .buffering }
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .buffering, "\(ending)")
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.rawId, "a", "\(ending)")
            XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed, "\(ending)")
            XCTAssertEqual(fixture.engine.count("prepare"), 0, "\(ending): nothing may be asked before the sign-in")
            if ending == .pausedThenConnects { fixture.controller.send(.pause) }
            if ending == .fails {
                fixture.controller.setConnectionPending(false, triesAgain: false)
                await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
                XCTAssertEqual(fixture.controller.currentPresentation.status, .failed)
                XCTAssertEqual(fixture.engine.count("prepare"), 0)
                continue
            }
            fixture.controller.configure(account: account(provider))
            fixture.controller.setConnectionPending(false, triesAgain: false)
            let attempt = try await fixture.waitForPrepare(rawID: "a")
            XCTAssertEqual(fixture.engine.count("prepare"), 1, "\(ending)")
            fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
            if ending == .connects {
                fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 1))
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
                XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true)
            } else {
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .paused }
                XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .paused, "Pause while waiting is kept")
            }
        }
    }

    /// The app opens where the server does not answer, and signs in again by itself later. A song
    /// that already waits goes on waiting through those tries (OBSERVED on an iPhone 2026-12-22: it
    /// failed at the first, and nothing played once the connection was back). Next waits as it did.
    func testAWaitingSongOutlastsASignInThatFoundNoServer() async throws {
        enum Ending { case connects, previousThenConnects, nextThenConnects, jumpThenConnects, pausedThenConnects, podcastThenConnects, podcastThenPlay, refused, tooLate }
        for ending in [Ending.connects, .previousThenConnects, .nextThenConnects, .jumpThenConnects, .pausedThenConnects,
                       .podcastThenConnects, .podcastThenPlay, .refused, .tooLate] {
            let fixture = makeFixture(tracks: ["a", "b", "c"], downloadController: EmptyLocalDownloads(), configuresAccount: false)
            defer { fixture.controller.disconnect(); fixture.queue.close() }
            if ending == .tooLate { fixture.controller.routeRecoveryBudgetMilliseconds = 300 }
            fixture.controller.configureOffline(account: account(provider))
            fixture.controller.setConnectionPending(true, triesAgain: false)
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .buffering }
            fixture.controller.setConnectionPending(false, triesAgain: true)
            // The phone itself finds no network a little later, and what waits is not lost to that.
            fixture.controller.setNetworkAvailable(false)
            if ending != .tooLate { try await Task.sleep(for: .milliseconds(100)) }
            else { await fixture.waitFor { fixture.controller.currentPresentation.status == .failed } }
            // A song that waits is named and shown as opening.
            XCTAssertEqual(fixture.controller.currentPresentation.status == .failed, ending == .tooLate, "\(ending)")
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, ending == .tooLate ? nil : .buffering, "\(ending)")
            XCTAssertEqual(fixture.engine.count("prepare"), 0, "\(ending): nothing may be asked before the sign-in")
            if ending == .tooLate {
                // Hours later the server is back: a song nobody expects any more does not start by itself.
                fixture.controller.setNetworkAvailable(true)
                fixture.controller.configure(account: account(provider))
                fixture.controller.setConnectionPending(false, triesAgain: false)
                try await Task.sleep(for: .milliseconds(100))
                XCTAssertEqual(fixture.engine.count("play"), 0)
                continue
            }
            if ending == .refused {
                fixture.controller.setConnectionPending(false, triesAgain: false)
                await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
                XCTAssertEqual(fixture.controller.currentPresentation.status, .failed)
                XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.rawId, "a", "the song that waited says so")
                continue
            }
            if ending == .previousThenConnects {
                fixture.controller.send(.previous)
                XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .buffering, "still the song that waits")
            }
            if ending == .podcastThenConnects || ending == .podcastThenPlay { fixture.controller.otherAudioIsPlaying = { true } }
            if ending == .podcastThenPlay { fixture.controller.send(.pause); fixture.controller.send(.play) }
            let moves = ending == .nextThenConnects || ending == .jumpThenConnects
            if moves {
                if ending == .nextThenConnects { fixture.controller.send(.next) }
                else if let second = fixture.queue.snapshot().snapshot?.entries[1] {
                    XCTAssertTrue(fixture.controller.edit(.jump(.init(second.queueEntryId))))
                }
                await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.rawId == "b" }
                XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.rawId, "b", "\(ending)")
                XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .buffering, "\(ending): it waits too")
            }
            if ending == .pausedThenConnects { fixture.controller.send(.pause) }
            fixture.controller.setNetworkAvailable(true)
            fixture.controller.configure(account: account(provider))
            fixture.controller.setConnectionPending(false, triesAgain: false)
            let attempt = try await fixture.waitForPrepare(rawID: moves ? "b" : "a")
            XCTAssertEqual(fixture.engine.count("prepare"), 1, "\(ending)")
            fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
            if ending == .pausedThenConnects || ending == .podcastThenConnects {
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .paused }
                XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .paused, "\(ending)")
                XCTAssertEqual(fixture.engine.count("play"), 0, "\(ending)")
            } else {
                await fixture.waitFor { fixture.engine.count("play") > 0 }
                XCTAssertGreaterThan(fixture.engine.count("play"), 0, "\(ending)")
            }
        }
    }

    /// Next in a dead spot, on a server with one address: the song waits and starts when the server is back.
    func testNextWhilePlayingWaitsForAServerFoundAwayByThatStart() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        var delays: [Int64] = []
        fixture.controller.routeRecoverySleep = { delay in
            delays.append(delay)
            if delay > 0 { try await Task.sleep(for: .seconds(120)) }
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
        fixture.controller.send(.next)
        let next = try await fixture.waitForPrepare(rawID: "b", after: 1)
        fixture.emit(.failedBeforeStart(attemptID: next, error: .transport))
        await fixture.waitFor { delays == [2_000] }
        XCTAssertEqual(delays, [2_000])
        XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed)
        fixture.controller.setServerAvailable(true)
        let retry = try await fixture.waitForPrepare(rawID: "b", after: 2)
        XCTAssertNotEqual(retry, next)
    }

    func testRemotePauseKeepsTheUnheardSongPausedUntilPlayAfterTheNetworkReturns() async throws {
        let fixture = makeFixture(tracks: ["a", "b"], downloadController: EmptyLocalDownloads())
        let clock = VirtualRecoveryClock()
        fixture.controller.routeRecoveryNow = { clock.now }
        var cancelled = false
        fixture.controller.routeRecoverySleep = { delay in
            if delay > 0 {
                defer { cancelled = Task.isCancelled }
                try await Task.sleep(for: .seconds(120))
            }
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        fixture.controller.setNetworkAvailable(false)
        fixture.controller.send(.next)
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        XCTAssertEqual(session.rawId, "b")
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .buffering)
        let router = try XCTUnwrap(fixture.engine.remoteRouter)
        let id = DulcetPlaybackSessionID(session.playbackSessionId)
        XCTAssertTrue(router.handleRemotePlaybackCommand(.pause(sessionID: id)))
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .paused)
        clock.advance(milliseconds: 3_600_000)
        fixture.controller.setNetworkAvailable(true)
        await fixture.waitFor { cancelled }
        XCTAssertTrue(cancelled)
        fixture.controller.publish(fixture.queue.snapshot())
        let paused = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(paused.current.id, fixture.tracks[1].id)
        XCTAssertEqual(paused.elapsed, .zero)
        XCTAssertEqual(paused.phase, .paused)
        XCTAssertFalse(paused.isPlaying)
        XCTAssertFalse(paused.progressBegan)
        XCTAssertNil(fixture.controller.currentPresentation.failure)
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
        let handOvers = fixture.engine.handOvers.count
        XCTAssertTrue(router.handleRemotePlaybackCommand(.play(sessionID: id)))
        let retry = try await fixture.waitForPrepare(rawID: "b", after: 1)
        XCTAssertEqual(fixture.session(ofPrepare: retry), session.playbackSessionId)
        XCTAssertEqual(Array(fixture.engine.handOvers.dropFirst(handOvers)), [true])
    }

    /// The same while the first try still runs, once the phone itself has found no network.
    func testNextDuringTheFirstSignInWaitsWithNoNetworkToo() async throws {
        let fixture = makeFixture(tracks: ["a", "b"], downloadController: EmptyLocalDownloads(), configuresAccount: false)
        defer { fixture.controller.disconnect(); fixture.queue.close() }
        fixture.controller.configureOffline(account: account(provider))
        fixture.controller.setConnectionPending(true, triesAgain: false)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .buffering }
        fixture.controller.setNetworkAvailable(false)
        fixture.controller.send(.next)
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.rawId == "b" }
        fixture.controller.setConnectionPending(false, triesAgain: true)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .buffering)
        fixture.controller.setNetworkAvailable(true)
        fixture.controller.configure(account: account(provider))
        fixture.controller.setConnectionPending(false, triesAgain: false)
        _ = try await fixture.waitForPrepare(rawID: "b")
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
    }

    /// A song saved on the phone plays at once and ends the wait of the one before it. Once nothing
    /// waits and the server is known to be away, a song that needs it changes nothing, then or later.
    /// A song somebody tapped waits for its server until they put on another one. Play on a list goes on by itself with
    /// the next song that is on this device (§14.5.1).
    func testASavedSongEndsTheWaitAndNothingNewWaitsForAServerKnownToBeAway() async throws {
        for chosen in [true, false] {
            let downloads = try CacheBackedLocalDownloads(account: account(provider))
            defer { downloads.close() }
            try downloads.cache("saved")
            let fixture = makeFixture(tracks: ["remote", "saved"], downloadController: downloads, configuresAccount: false)
            defer { fixture.controller.disconnect(); fixture.queue.close() }
            fixture.controller.configureOffline(account: account(provider))
            fixture.controller.setConnectionPending(true, triesAgain: false)
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0, chosen: chosen))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .buffering }
            fixture.controller.setConnectionPending(false, triesAgain: true)
            if chosen {
                XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.rawId, "remote")
                fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 1))
            }
            _ = try await fixture.waitForPrepare(rawID: "saved")
            fixture.controller.replaceQueueAndPlay(.init(tracks: [fixture.tracks[0]], sourceKind: .library, sourceID: nil,
                sourceDisplayName: "System album", startIndex: 0, shuffle: false))
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.rawId, "saved")
            fixture.controller.configure(account: account(provider))
            fixture.controller.setConnectionPending(false, triesAgain: false)
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(fixture.engine.count("prepare"), 1, "the song that waited first is not started over the saved one")
        }
    }

    func testLongOutagePastSixtySecondsResumesAtConfirmedPositionWhenServerReturns() async throws {
        for pausedByListener in [false, true] {
            let fixture = makeFixture(tracks: ["a", "b"])
            let clock = VirtualRecoveryClock()
            var delays: [Int64] = []
            var waitingOnLastSleep = false
            var lastSleepCancelled = false
            var holdNextSleep = false
            fixture.controller.routeRecoveryNow = { clock.now }
            fixture.controller.routeRecoverySleep = { ms in
                delays.append(ms)
                if ms > 0 { clock.advance(milliseconds: ms) }
                if holdNextSleep && ms > 0 {
                    waitingOnLastSleep = true
                    defer { lastSleepCancelled = Task.isCancelled }
                    try await Task.sleep(for: .seconds(120))
                } else {
                    await Task.yield()
                }
            }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 240, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
            let initialSession = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)

            // Mid-song transport failure at 129 s, followed by a 10-minute (600 s) outage spanning
            // more than 5 failed probes while the OS path remains satisfied (e.g. dead cellular).
            var prepares = fixture.engine.count("prepare")
            fixture.emit(.failedAfterPartial(attemptID: first, position: 129, error: .transport))
            for probe in 1 ... 8 {
                let probeAttempt = try await fixture.waitForPrepare(rawID: "a", after: prepares)
                prepares = fixture.engine.count("prepare")
                XCTAssertEqual(fixture.controller.currentPresentation.status, .ready,
                    "long outage probe \(probe) must stay in recovery instead of failing")
                // Simulate a 10-minute outage elapsed well past the old 60 s budget.
                if probe == 8 {
                    clock.advance(milliseconds: 600_000)
                    holdNextSleep = true
                }
                fixture.emit(.failedBeforeStart(attemptID: probeAttempt, error: .transport))
            }

            await fixture.waitFor { waitingOnLastSleep }
            XCTAssertEqual(fixture.controller.currentPresentation.status, .ready,
                "a 10-minute outage must stay held in recovery until the server answers or the listener pauses")
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .buffering)
            XCTAssertEqual(fixture.controller.currentPresentation.failure?.retryLimitReached, nil)

            if pausedByListener {
                fixture.controller.send(.pause)
                fixture.controller.setServerAvailable(true)
                await fixture.waitFor { lastSleepCancelled }
                XCTAssertTrue(lastSleepCancelled)
                XCTAssertEqual(fixture.engine.count("prepare"), prepares,
                    "Pause during a long outage must prevent automatic resume when the server returns")
            } else {
                fixture.controller.setServerAvailable(true)
                let resumed = try await fixture.waitForPrepare(rawID: "a", after: prepares)
                XCTAssertEqual(delays.last, 0, "server return must wake the long outage immediately")
                XCTAssertNotEqual(resumed, first)
                XCTAssertEqual(fixture.session(ofPrepare: resumed), initialSession.playbackSessionId,
                    "long-outage recovery must keep the same playback session")
                XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.queueEntryId,
                    initialSession.queueEntryId,
                    "long-outage recovery must keep the same queue entry")
                fixture.emit(.ready(attemptID: resumed, duration: 240, seekability: .seekable))
                await fixture.waitFor { fixture.engine.commands.last { $0.kind == "seek" }?.position == 129 }
                XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 129)
                fixture.emit(.playbackProgressBegan(attemptID: resumed, wallClock: Date(), mediaPosition: 129))
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
            }
        }
    }

    func testEndlessOutageBacksOffAfterTenMinutesAndFailsAtThirtyMinutes() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        let clock = VirtualRecoveryClock()
        let outageStart = clock.now
        var scheduled: [(elapsedBeforeMs: Int64, delayMs: Int64)] = []
        fixture.controller.routeRecoveryNow = { clock.now }
        fixture.controller.routeRecoverySleep = { ms in
            let elapsedBefore = outageStart.duration(to: clock.now).components
            let elapsedMs = elapsedBefore.seconds * 1_000 + elapsedBefore.attoseconds / 1_000_000_000_000_000
            scheduled.append((elapsedMs, ms))
            if ms > 0 { clock.advance(milliseconds: ms) }
            await Task.yield()
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 240, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

        var prepares = fixture.engine.count("prepare")
        fixture.emit(.failedAfterPartial(attemptID: first, position: 75, error: .transport))

        // Cap the loop well past 30 min so an unbounded implementation fails cleanly instead of hanging.
        for _ in 0 ..< 160 {
            await fixture.waitFor {
                fixture.engine.count("prepare") > prepares || fixture.controller.currentPresentation.status == .failed
            }
            if fixture.controller.currentPresentation.status == .failed { break }
            let probeAttempt = try await fixture.waitForPrepare(rawID: "a", after: prepares)
            prepares = fixture.engine.count("prepare")
            fixture.emit(.failedBeforeStart(attemptID: probeAttempt, error: .transport))
        }

        let elapsedComponents = outageStart.duration(to: clock.now).components
        let totalElapsedMs = elapsedComponents.seconds * 1_000 + elapsedComponents.attoseconds / 1_000_000_000_000_000

        XCTAssertEqual(fixture.controller.currentPresentation.status, .failed,
            "an endless transport outage must stop and show the visible playback error at 30 minutes")
        XCTAssertEqual(fixture.controller.currentPresentation.failure?.retryLimitReached, false,
            "exhausting the 30-minute outage ceiling is not a repeated-failure loop")
        XCTAssertGreaterThanOrEqual(totalElapsedMs, 1_740_000,
            "outage must keep riding out until the 30-minute ceiling")
        XCTAssertLessThanOrEqual(totalElapsedMs, 1_800_000,
            "outage must give up at 30 minutes rather than probing past it")

        let slowPhaseDelays = scheduled.filter { $0.elapsedBeforeMs >= 600_000 && $0.elapsedBeforeMs <= 1_700_000 }.map(\.delayMs)
        XCTAssertFalse(slowPhaseDelays.isEmpty, "must run slow-phase probes between 10 and 30 minutes")
        XCTAssertTrue(slowPhaseDelays.allSatisfy { $0 == 60_000 },
            "probes after 10 minutes must back off to 60 s intervals, got \(slowPhaseDelays)")

        // Nothing restarts by itself if the server or network answers after the 30-minute give-up.
        let preparesAtFailure = fixture.engine.count("prepare")
        fixture.controller.setNetworkAvailable(false)
        fixture.controller.setNetworkAvailable(true)
        fixture.controller.setServerAvailable(true)
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(fixture.engine.count("prepare"), preparesAtFailure,
            "after giving up at 30 minutes, nothing may restart by itself when connectivity returns")
        XCTAssertEqual(fixture.controller.currentPresentation.status, .failed)

        // The person can press Play to retry manually.
        fixture.controller.send(.play)
        let manualRetry = try await fixture.waitForPrepare(rawID: "a", after: preparesAtFailure)
        XCTAssertNotEqual(manualRetry, first)
    }

    func testCertificateFailureDuringPlaybackSurfacesWithinSixtySecondBudget() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        let clock = VirtualRecoveryClock()
        let failureStart = clock.now
        fixture.controller.routeRecoveryConnectionsEnrolledOverride = true
        fixture.controller.routeRecoveryNow = { clock.now }
        fixture.controller.routeRecoverySleep = { ms in
            if ms > 0 { clock.advance(milliseconds: ms) }
            await Task.yield()
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 240, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

        var prepares = fixture.engine.count("prepare")
        fixture.emit(.failedAfterPartial(attemptID: first, position: 42, error: .tlsUntrusted))

        // Cap probes so an unbounded TLS loop fails cleanly instead of hanging.
        for _ in 0 ..< 15 {
            await fixture.waitFor {
                fixture.engine.count("prepare") > prepares || fixture.controller.currentPresentation.status == .failed
            }
            if fixture.controller.currentPresentation.status == .failed { break }
            let probeAttempt = try await fixture.waitForPrepare(rawID: "a", after: prepares)
            prepares = fixture.engine.count("prepare")
            fixture.emit(.failedBeforeStart(attemptID: probeAttempt, error: .tlsUntrusted))
        }

        let elapsedComponents = failureStart.duration(to: clock.now).components
        let totalElapsedMs = elapsedComponents.seconds * 1_000 + elapsedComponents.attoseconds / 1_000_000_000_000_000

        XCTAssertEqual(fixture.controller.currentPresentation.status, .failed,
            "a TLS/certificate failure during playback must surface an error within the 60 s budget")
        XCTAssertLessThanOrEqual(totalElapsedMs, 60_000,
            "certificate failure must stay within the 60 s budget, elapsed \(totalElapsedMs) ms")
        XCTAssertEqual(fixture.controller.currentPresentation.failure?.retryLimitReached, false)

        // Nothing restarts automatically later.
        let preparesAtFailure = fixture.engine.count("prepare")
        fixture.controller.setServerAvailable(true)
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(fixture.engine.count("prepare"), preparesAtFailure)
    }

    func testRemoteSuccessorRecoversBeforeItsFirstAudioAtANaturalBoundary() async throws {
        for pausedByListener in [false, true] {
            let (fixture, first) = try await playingWithUnreadSuccessor()
            let successor = try XCTUnwrap(fixture.tracks.last)
            var delays: [Int64] = []
            var backoffCancelled = false
            fixture.controller.routeRecoverySleep = { delay in
                delays.append(delay)
                if delay > 0 {
                    defer { backoffCancelled = Task.isCancelled }
                    try await Task.sleep(for: .seconds(120))
                }
            }
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
            // The unread successor can be looked up at the boundary after its earlier preload failed.
            fixture.controller.lookupQueuedTrack = { _, completion in
                completion(successor)
                return HeldQueueTrackLookup()
            }
            fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
            let attempt = try await fixture.waitForPrepare(rawID: successor.id.rawID, after: 1)
            let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
            let handOvers = fixture.engine.handOvers.count

            fixture.emit(.failedBeforeStart(attemptID: attempt, error: .transport))
            await fixture.waitFor { !delays.isEmpty }
            XCTAssertGreaterThan(try XCTUnwrap(delays.first), 0)
            if pausedByListener { fixture.controller.send(.pause) }
            fixture.controller.setServerAvailable(true)

            if pausedByListener {
                await fixture.waitFor { backoffCancelled }
                XCTAssertTrue(backoffCancelled)
                XCTAssertEqual(delays.count, 1)
                XCTAssertEqual(fixture.engine.count("prepare"), 2)
                // The person's own Play is no restart of recovery's: it opens as playing.
                fixture.controller.send(.play)
                _ = try await fixture.waitForPrepare(rawID: successor.id.rawID, after: 2)
                XCTAssertEqual(Array(fixture.engine.handOvers.dropFirst(handOvers)), [true])
            } else {
                let retry = try await fixture.waitForPrepare(rawID: successor.id.rawID, after: 2)
                XCTAssertNotEqual(retry, attempt)
                XCTAssertEqual(delays.last, 0)
                // The waiting song was shown as playing all along, and goes on so while it opens.
                XCTAssertEqual(Array(fixture.engine.handOvers.dropFirst(handOvers)), [true])
                XCTAssertEqual(fixture.session(ofPrepare: retry), session.playbackSessionId)
                XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.queueEntryId, session.queueEntryId)
                XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds, session.positionMilliseconds)
                XCTAssertEqual(fixture.engine.count("seek"), 0)
            }
        }
    }

    func testServerReturnWhileNetworkStaysSatisfiedWakesOnlyWantedPlayback() async throws {
        for pausedByListener in [false, true] {
            let fixture = makeFixture(tracks: ["a"])
            var delays: [Int64] = []
            var backoffCancelled = false
            fixture.controller.routeRecoverySleep = { delay in
                delays.append(delay)
                if delay > 0 {
                    defer { backoffCancelled = Task.isCancelled }
                    try await Task.sleep(for: .seconds(120))
                }
            }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let attempt = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

            // The network remains satisfied on cellular, but the home-only endpoint failed.
            fixture.emit(.failedAfterPartial(attemptID: attempt, position: 42, error: .transport))
            await fixture.waitFor { !delays.isEmpty }
            XCTAssertGreaterThan(try XCTUnwrap(delays.first), 0)
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .buffering)
            if pausedByListener { fixture.controller.send(.pause) }
            fixture.controller.setServerAvailable(true)

            if pausedByListener {
                await fixture.waitFor { backoffCancelled }
                XCTAssertTrue(backoffCancelled)
                XCTAssertEqual(delays.count, 1)
                XCTAssertEqual(fixture.engine.count("prepare"), 1)
            } else {
                let resumed = try await fixture.waitForPrepare(rawID: "a", after: 1)
                XCTAssertEqual(delays.last, 0)
                fixture.emit(.ready(attemptID: resumed, duration: 120, seekability: .seekable))
                await fixture.waitFor { fixture.engine.commands.last { $0.kind == "seek" }?.position == 42 }
                XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 42)
            }
        }
    }

    func testServerReturnCannotWakeAnArmedRecoveryForASupersededAttempt() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        var sleeping = false
        var cancelled = false
        fixture.controller.routeRecoverySleep = { delay in
            sleeping = true
            if delay > 0 {
                do { try await Task.sleep(for: .seconds(120)) }
                catch { cancelled = true; throw error }
            }
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        fixture.emit(.failedAfterPartial(attemptID: first, position: 42, error: .transport))
        await fixture.waitFor { sleeping }
        XCTAssertTrue(sleeping)

        // Move the core without sending a native control that independently cancels the task.
        let new = try XCTUnwrap(fixture.queue.next(shouldAutoPlay: true).startDirective)
        XCTAssertNotEqual(new.attemptId, first.rawValue)
        fixture.controller.setServerAvailable(true)
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertFalse(cancelled, "The server-return edge must leave the superseded attempt alone")
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, new.attemptId)
    }

    func testUnknownServerDurationReachesTheQueueAndDecoderDurationReachesPresentation() async throws {
        let databaseName = "durationless-model-\(UUID().uuidString).db"
        addTeardownBlock {
            let directory = FileManager.default.homeDirectoryForCurrentUser
                .appendingPathComponent("Library/Application Support/databases")
            for suffix in ["", "-wal", "-shm"] {
                try? FileManager.default.removeItem(at: directory.appendingPathComponent(databaseName + suffix))
            }
        }
        let fixture = makeFixture(tracks: ["a", "b"], duration: nil, databaseName: databaseName)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.durationMilliseconds, -1)
        fixture.emit(.ready(attemptID: attempt, duration: nil, seekability: .unknown))
        fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        let unknown = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertNil(unknown.duration)
        XCTAssertNil(unknown.remaining)
        XCTAssertNil(unknown.progressFraction)
        fixture.emit(.durationChanged(attemptID: attempt, duration: 40))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.duration == .seconds(40) }
        let known = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(known.duration, .seconds(40))
        XCTAssertEqual(known.remaining, .seconds(39))
        XCTAssertEqual(known.progressFraction, 0.025)
        XCTAssertEqual(known.sessionID, unknown.sessionID)
    }

    func testPreviousIsEnabledOnTheFirstEntry() async throws {
        let fixture = try await previousFixture(index: 0)
        XCTAssertTrue(try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying).canGoPrevious)
    }

    func testPreviousRestartsPastThreeSecondsWithoutReplacingPlaybackIdentities() async throws {
        let fixture = try await previousFixture(index: 1, position: 3.001)
        fixture.engine.holdSeekCompletions = true
        let before = try XCTUnwrap(fixture.queue.snapshot().snapshot)
        let session = try XCTUnwrap(before.currentSession)
        XCTAssertNil(fixture.queue.configureOfflineDelivery().errorKind)
        fixture.emit(.playbackProgressBegan(attemptID: .init(session.attemptId), wallClock: Date(), mediaPosition: 0))
        for second in 0...40 {
            fixture.emit(.positionChanged(attemptID: .init(session.attemptId), mediaPosition: Double(second),
                monotonicTime: .init(uptimeNanoseconds: UInt64(second) * 1_000_000_000)))
        }
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 40_000 }
        XCTAssertEqual(fixture.queue.deliveryReport().submittedPlaysPersisted, 0)
        let prepares = fixture.engine.count("prepare")
        fixture.controller.send(.previous)
        await fixture.waitFor { fixture.engine.count("seek") > 0 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 0)
        let after = try XCTUnwrap(fixture.queue.snapshot().snapshot)
        XCTAssertEqual(after.currentIndex, 1)
        XCTAssertEqual(after.currentSession?.playbackSessionId, session.playbackSessionId)
        XCTAssertEqual(after.currentSession?.attemptId, session.attemptId)
        XCTAssertEqual(after.entries.map(\.queueEntryId), before.entries.map(\.queueEntryId))
        XCTAssertEqual(fixture.engine.count("prepare"), prepares)
        fixture.emit(.seekCompleted(attemptID: .init(session.attemptId), from: 40, to: 0))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 0 }
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds, 0)
        XCTAssertEqual(fixture.queue.deliveryReport().submittedPlaysPersisted, 0, "The seek earns no listening")
        for second in 0...19 {
            fixture.emit(.positionChanged(attemptID: .init(session.attemptId), mediaPosition: Double(second),
                monotonicTime: .init(uptimeNanoseconds: UInt64(41 + second) * 1_000_000_000)))
        }
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 19_000 }
        XCTAssertEqual(fixture.queue.deliveryReport().submittedPlaysPersisted, 0)
        fixture.emit(.positionChanged(attemptID: .init(session.attemptId), mediaPosition: 20,
            monotonicTime: .init(uptimeNanoseconds: 61_000_000_000)))
        await fixture.waitFor { fixture.queue.deliveryReport().submittedPlaysPersisted == 1 }
        XCTAssertEqual(fixture.queue.deliveryReport().submittedPlaysPersisted, 1,
                       "40 seconds before restart plus 20 afterwards reaches the 60-second threshold once")
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds, 20_000)
    }

    func testPreviousRestartsJustOverThreeSeconds() async throws {
        let fixture = try await previousFixture(index: 1, position: 3.001)
        fixture.controller.send(.previous)
        XCTAssertEqual(fixture.engine.count("seek"), 1)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 1)
    }

    func testPreviousMovesAtExactlyThreeSeconds() async throws {
        let fixture = try await previousFixture(index: 1, position: 3)
        fixture.controller.send(.previous)
        _ = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0)
        XCTAssertEqual(fixture.engine.count("seek"), 0)
    }

    func testPreviousReplaysTheUnseekableFirstEntryFromZero() async throws {
        let fixture = try await previousFixture(index: 0, seekability: .notSeekable, position: 8)
        let old = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        fixture.emit(.paused(attemptID: .init(old.attemptId), position: 8))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Paused" }
        let seed = ApplePlaybackQueueClient(databaseName: ":memory:")
        XCTAssertEqual(seed.restoreCurrentPaused().startDirective?.resumePositionMilliseconds, 8_000,
                       "The persistent store must contain the old position before replay")
        seed.close()
        let before = try XCTUnwrap(fixture.queue.snapshot().snapshot)
        let prepares = fixture.engine.count("prepare"), plays = fixture.engine.count("play")
        fixture.controller.send(.previous)
        let attempt = try await fixture.waitForPrepare(rawID: "a", after: prepares)
        let after = try XCTUnwrap(fixture.queue.snapshot().snapshot)
        XCTAssertNotEqual(after.currentSession?.playbackSessionId, before.currentSession?.playbackSessionId)
        XCTAssertNotEqual(attempt.rawValue, before.currentSession?.attemptId)
        // Before Ready, the core uses -1 for an as-yet-unreported engine position.
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .notSeekable))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Ready" }
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.phase, "Ready")
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .paused)
        XCTAssertEqual(fixture.engine.count("play"), plays)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.elapsed, .zero)
        XCTAssertEqual(after.entries.map(\.queueEntryId), before.entries.map(\.queueEntryId))
        XCTAssertEqual(fixture.engine.count("seek"), 0)
        let restored = ApplePlaybackQueueClient(databaseName: ":memory:")
        XCTAssertEqual(restored.restoreCurrentPaused().startDirective?.resumePositionMilliseconds, -1,
                       "Previous must clear the saved position after the outgoing session writes it")
        restored.close()
    }

    func testPreviousRemoteCapabilityMatchesTheFirstEntryButton() async throws {
        let fixture = try await previousFixture(index: 0)
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        let capability = try XCTUnwrap(fixture.engine.remoteCapabilities.last)
        XCTAssertEqual(capability.0.rawValue, session.playbackSessionId)
        XCTAssertTrue(capability.1.allowsPrevious)
        let router = try XCTUnwrap(fixture.engine.remoteRouter)
        XCTAssertTrue(router.handleRemotePlaybackCommand(.previous(sessionID: .init(session.playbackSessionId))))
        await fixture.waitFor { fixture.engine.count("seek") > 0 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 0)
    }

    /// The production engine and MediaPlayer command centre must receive the terminal capability,
    /// including the first-entry case that changes an enabled Previous to disabled on failure.
    func testSystemNowPlayingPreviousCapabilityAfterFailureUsesCoreDecision() async throws {
        for index in [0, 1] {
            let fixture = makeFixture(tracks: ["a", "b", "c"])
            let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
            let engine = DulcetAVPlayerEngine(clock: CapabilityTestClock(), usesAVFoundationMediaStack: false)
            let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: fixture.tracks)
            controller.configure(account: account(provider))
            controller.replaceQueueAndPlay(fixture.intent(startIndex: index))
            let center = MPRemoteCommandCenter.shared()
            await fixture.waitFor { MPNowPlayingInfoCenter.default().nowPlayingInfo?[MPMediaItemPropertyTitle] as? String == (index == 0 ? "Track a" : "Track b") }
            XCTAssertEqual(MPNowPlayingInfoCenter.default().nowPlayingInfo?[MPMediaItemPropertyTitle] as? String,
                           index == 0 ? "Track a" : "Track b", "The production engine must have published the item")
            engine.reportCurrentItemReadyForTesting(duration: 120, seekability: .seekable)
            await fixture.waitFor { controller.currentPresentation.nowPlaying?.phase == .ready }
            XCTAssertTrue(center.previousTrackCommand.isEnabled, "A live first entry can restart")
            engine.reportCurrentItemFailedForTesting(.transport)
            await fixture.waitFor { controller.currentPresentation.status == .failed }
            XCTAssertEqual(controller.currentPresentation.status, .failed)
            XCTAssertEqual(center.previousTrackCommand.isEnabled, index > 0,
                           "A failed first entry cannot restart; an earlier entry remains reachable")
            XCTAssertNotNil(MPNowPlayingInfoCenter.default().nowPlayingInfo, "Failure retains the system item")
            controller.disconnect()
            queue.close()
        }
    }

    /// A Next while music plays, on the path with no preloaded item (the successor resolved
    /// after the press), through the production engine and its system controls. The lock screen,
    /// Control Center, headphones and the car read this entry, and the lock screen showed Play for
    /// 1.5 s while the skip opened (OBSERVED on the test iPhone, 2026-12-08). From the press to the
    /// new track's Ready, every write must say playing, and nothing may withdraw the entry.
    func testNextWhilePlayingNeverPublishesPausedBeforeTheNewTrackSounds() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let controls = SkipRecordingSystemControls()
        let engine = DulcetAVPlayerEngine(clock: CapabilityTestClock(), usesAVFoundationMediaStack: false,
            systemMediaControls: controls)
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: fixture.tracks)
        controller.configure(account: account(provider))
        defer { controller.disconnect(); queue.close() }

        controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        await fixture.waitFor { controls.writes.contains { $0.title == "Track a" } }
        engine.reportCurrentItemReadyForTesting(duration: 120, seekability: .seekable)
        await fixture.waitFor { controller.currentPresentation.nowPlaying?.isPlaying == true }
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.isPlaying, true, "Track a must be playing")
        let playing = try XCTUnwrap(queue.snapshot().snapshot?.currentSession)
        let pressed = controls.writes.count
        let clearsBefore = controls.clears

        XCTAssertTrue(controls.send(.next(sessionID: .init(playing.playbackSessionId))),
            "The system's Next must reach the queue")
        await fixture.waitFor { controls.writes.contains { $0.title == "Track b" } }
        let next = try XCTUnwrap(queue.snapshot().snapshot?.currentSession)
        XCTAssertNotEqual(next.playbackSessionId, playing.playbackSessionId)
        engine.reportCurrentItemReadyForTesting(duration: 120, seekability: .seekable)
        await fixture.waitFor { controller.currentPresentation.nowPlaying?.phase == .ready
            || controller.currentPresentation.nowPlaying?.isPlaying == true }
        try await Task.sleep(for: .milliseconds(100))

        let afterPress = Array(controls.writes.dropFirst(pressed))
        XCTAssertTrue(afterPress.contains { $0.title == "Track b" }, "The skip must publish the new track")
        XCTAssertEqual(afterPress.filter { !$0.isPlaying }.map(\.description), [],
            "A skip while playing wrote a paused entry")
        XCTAssertEqual(controls.clears, clearsBefore, "A skip must not withdraw the Now Playing entry")
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.isPlaying, true,
            "The skip keeps playing: the intent stays wanted")
    }

    /// Play on a new queue reaches the engine as one playing handover, as a skip does: no stop to
    /// wait for first, and no Ready round trip through the main actor before the engine plays.
    /// On the test iPhone this took a downloaded album from 0.68-0.78 s to 0.28-0.44 s to sound.
    func testPlayOnANewQueueHandsOverPlayingInOneEngineStep() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.engine.handOvers, [true], "Play on a new queue must hand over playing")
        XCTAssertEqual(fixture.engine.count("stop"), 1, "The handover is the only stop the start sends")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true)
    }

    /// A song tapped in Up Next, and one that follows a song which ended with nothing preloaded,
    /// open playing too: opened paused until Ready, the Lock Screen and CarPlay offered Play.
    func testASongFromUpNextAndOneAfterANaturalEndAreHandedOverPlaying() async throws {
        for jumps in [true, false] {
            let fixture = makeFixture(tracks: ["a", "b"])
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            let handOvers = fixture.engine.handOvers.count
            if jumps {
                let entry = try XCTUnwrap(fixture.queue.snapshot().snapshot?.entries.last)
                XCTAssertTrue(fixture.controller.edit(.jump(.init(entry.queueEntryId))))
            } else {
                fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
            }
            _ = try await fixture.waitForPrepare(rawID: "b", after: 1)
            XCTAssertEqual(Array(fixture.engine.handOvers.dropFirst(handOvers)), [true], "jumps=\(jumps)")
        }
    }

    /// A Pause pressed while a new queue's first track opens reaches the engine, which is already
    /// starting it, and Ready must not then play it.
    func testPauseWhileANewQueueOpensPausesTheEngineAndReadyDoesNotPlay() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.engine.handOvers, [true], "Play on a new queue must hand over playing")
        let plays = fixture.engine.count("play")
        fixture.controller.send(.pause)
        await fixture.waitFor { fixture.engine.count("pause") > 0 }
        XCTAssertEqual(fixture.engine.count("pause"), 1, "The opening start must be paused in the engine")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("play"), plays, "Ready after a Pause must not play the start")
        XCTAssertNotEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true)
    }

    /// Pause and then Play while a song from the top still opens: the engine plays it as soon as it
    /// can, as if it had never been paused. Told only at Ready, the system offered Play until then,
    /// though Play had been pressed. The same for a song that was paused before the engine had it.
    func testPlayAfterAPauseWhileASongOpensReachesTheEngineBeforeReady() async throws {
        for pausedBeforeTheEngineHadIt in [false, true] {
            let fixture = makeFixture(tracks: ["a", "b"])
            var release: (() -> Void)?
            fixture.controller.resolvePlayback = { client, request, completion in
                client.startResolve(request: request) { outcome in
                    Task { @MainActor in release = { completion(outcome) } }
                }
            }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            await fixture.waitFor { release != nil }
            if pausedBeforeTheEngineHadIt { fixture.controller.send(.pause) }
            try XCTUnwrap(release)()
            let first = try await fixture.waitForPrepare(rawID: "a")
            XCTAssertEqual(fixture.engine.handOvers, pausedBeforeTheEngineHadIt ? [] : [true])
            if !pausedBeforeTheEngineHadIt { fixture.controller.send(.pause) }
            XCTAssertEqual(fixture.engine.count("play"), 0)

            fixture.controller.send(.play)
            await fixture.waitFor { fixture.engine.count("play") > 0 }
            XCTAssertEqual(fixture.engine.count("play"), 1, "Play must not wait for Ready")
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true)

            // A second Pause reaches the engine as the first did, and Ready keeps to it.
            let pauses = fixture.engine.count("pause")
            fixture.controller.send(.pause)
            await fixture.waitFor { fixture.engine.count("pause") > pauses }
            XCTAssertEqual(fixture.engine.count("pause"), pauses + 1)
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(fixture.engine.count("play"), 1)
        }
    }

    /// A Play the engine refuses late, when another song was tapped meanwhile, stops only itself.
    func testARefusedPlayDoesNotStopTheSongThatFollowed() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        fixture.controller.send(.pause)
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == false }
        fixture.engine.holdPlayCompletions = true
        fixture.controller.send(.play)
        await fixture.waitFor { fixture.engine.heldPlayCount == 1 }

        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 1))
        let second = try await fixture.waitForPrepare(rawID: "b")
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
        fixture.engine.refuseHeldPlays()
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true)
        // Refused for itself, it does stop.
        fixture.controller.send(.pause)
        fixture.controller.send(.play)
        await fixture.waitFor { fixture.engine.heldPlayCount == 1 }
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, second.rawValue)
        fixture.engine.refuseHeldPlays()
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == false }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, false)
    }

    /// The other side of a handed-over skip: the engine is already starting the new track, so a
    /// Pause pressed while it opens must reach the engine, and Ready must not then play it.
    func testPauseWhileAHandedOverSkipOpensPausesTheEngineAndReadyDoesNotPlay() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
        let startHandOvers = fixture.engine.handOvers.count
        fixture.controller.send(.next)
        let next = try await fixture.waitForPrepare(rawID: "b", after: 1)
        XCTAssertEqual(Array(fixture.engine.handOvers.dropFirst(startHandOvers)), [true],
            "A playing skip is one handover that keeps playing")
        let plays = fixture.engine.count("play")
        fixture.controller.send(.pause)
        await fixture.waitFor { fixture.engine.count("pause") > 0 }
        XCTAssertEqual(fixture.engine.count("pause"), 1, "The opening skip must be paused in the engine")
        fixture.emit(.ready(attemptID: next, duration: 120, seekability: .seekable))
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("play"), plays, "Ready after a Pause must not play the skip")
        XCTAssertNotEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true)
    }

    /// A Pause pressed while a playing skip's plan is still resolving -- before anything reaches
    /// the engine -- wins: the next track opens paused and Ready does not play it. Handed over
    /// playing, it sounded while the app showed it paused.
    func testPauseWhileAPlayingSkipResolvesOpensTheNextTrackPaused() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        var releaseSecond: (() -> Void)?
        fixture.controller.resolvePlayback = { client, request, completion in
            if request.itemId.rawId == "b" {
                return client.startResolve(request: request) { outcome in
                    Task { @MainActor in releaseSecond = { completion(outcome) } }
                }
            }
            return client.startResolve(request: request, completion: completion)
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
        let startHandOvers = fixture.engine.handOvers.count
        fixture.controller.send(.next)
        await fixture.waitFor { releaseSecond != nil }
        let release = try XCTUnwrap(releaseSecond, "The skip's resolution must be held")

        fixture.controller.send(.pause)
        release()
        let next = try await fixture.waitForPrepare(rawID: "b", after: 1)

        XCTAssertEqual(Array(fixture.engine.handOvers.dropFirst(startHandOvers)), [],
            "A skip paused while it resolved must not be handed over playing")
        let plays = fixture.engine.count("play")
        fixture.emit(.ready(attemptID: next, duration: 120, seekability: .seekable))
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("play"), plays, "Ready after the Pause must not play the skip")
        XCTAssertNotEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true)
    }

#if !os(tvOS)
    func testPausedNextPublishesItsCachedArtworkAndCannotOverwriteAnUnreadSuccessor() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        _ = try await fixture.waitForPrepare(rawID: "a")
        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = DulcetAVPlayerEngine(clock: CapabilityTestClock(), usesAVFoundationMediaStack: false)
        let readTracks = Array(fixture.tracks.prefix(2))
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: readTracks)
        controller.configure(account: account(provider))
        defer { controller.disconnect(); queue.close() }

        let cover = try XCTUnwrap(Data(base64Encoded:
            "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAEElEQVR4nGMwTZgNRAwQCgAftgTBdUWg4wAAAABJRU5ErkJggg=="))
        controller.cachedSystemArtwork = { $0.artworkKey == "cover-b" ? cover : nil }
        var releaseSecond: (() -> Void)?
        controller.resolvePlayback = { client, request, completion in
            if request.itemId.rawId == "b" {
                return client.startResolve(request: request) { outcome in
                    Task { @MainActor in
                        XCTAssertNotNil(outcome.plan, "A successful late resolution is required")
                        releaseSecond = { completion(outcome) }
                    }
                }
            }
            return client.startResolve(request: request, completion: completion)
        }

        let center = MPNowPlayingInfoCenter.default()
        controller.restorePersistedQueue(with: readTracks, catalogCoverage: .partial)
        await fixture.waitFor { center.nowPlayingInfo?[MPMediaItemPropertyTitle] as? String == "Track a" }
        XCTAssertEqual(center.nowPlayingInfo?[MPMediaItemPropertyTitle] as? String, "Track a")
        XCTAssertNil(center.nowPlayingInfo?[MPMediaItemPropertyArtwork])
        controller.send(.pause)
        engine.reportCurrentItemReadyForTesting(duration: 120, seekability: .seekable)
        await fixture.waitFor { controller.currentPresentation.nowPlaying?.phase == .paused }
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.phase, .paused)

        controller.send(.next)

        let next = try XCTUnwrap(queue.snapshot().snapshot?.currentSession)
        let info = try XCTUnwrap(center.nowPlayingInfo)
        XCTAssertEqual(info[MPNowPlayingInfoPropertyExternalContentIdentifier] as? String, next.playbackSessionId)
        XCTAssertEqual(info[MPMediaItemPropertyTitle] as? String, "Track b")
        XCTAssertNotNil(info[MPMediaItemPropertyArtwork] as? MPMediaItemArtwork)
        XCTAssertEqual(info[MPNowPlayingInfoPropertyPlaybackRate] as? Double, 0)
        XCTAssertEqual(info[MPNowPlayingInfoPropertyElapsedPlaybackTime] as? Double, 0)

        await fixture.waitFor { releaseSecond != nil }
        let completeRetiredAttempt = try XCTUnwrap(releaseSecond)
        controller.send(.next)
        XCTAssertEqual(queue.snapshot().snapshot?.currentIndex, 2)
        XCTAssertEqual(controller.currentPresentation.status, .failed)
        XCTAssertNil(center.nowPlayingInfo)

        completeRetiredAttempt()
        await fixture.waitFor { center.nowPlayingInfo != nil }
        XCTAssertNil(center.nowPlayingInfo, "The held B resolution may not republish it over unread C")
    }
#endif

    func testRemotePreviousLeavesFailedPartialAttemptForEarlierEntry() async throws {
        let fixture = try await previousFixture(index: 1, position: 10)
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        fixture.emit(.failedAfterPartial(attemptID: .init(session.attemptId), position: 10, error: .protocolViolation))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        XCTAssertTrue(try XCTUnwrap(fixture.engine.remoteCapabilities.last).1.allowsPrevious)
        let router = try XCTUnwrap(fixture.engine.remoteRouter)
        XCTAssertTrue(router.handleRemotePlaybackCommand(.previous(sessionID: .init(session.playbackSessionId))))
        _ = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.engine.count("seek"), 0, "Previous must leave the dead attempt")
        XCTAssertNotEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, session.attemptId)
    }

    func testTerminalFirstEntryPreviousIsUnavailableAndDoesNotReplay() async throws {
        for terminal in ["failure", "stop"] {
            let fixture = try await previousFixture(index: 0, position: 10)
            let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
            let attempt = DulcetPlaybackAttemptID(session.attemptId)
            fixture.emit(terminal == "failure"
                ? .failedAfterPartial(attemptID: attempt, position: 10, error: .protocolViolation)
                : .skipped(attemptID: attempt, position: 10, reason: .user))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == (terminal == "failure" ? "Failed" : "Stopped") }
            let prepares = fixture.engine.count("prepare")
            XCTAssertFalse(try XCTUnwrap(fixture.engine.remoteCapabilities.last).1.allowsPrevious, terminal)
            XCTAssertFalse(try XCTUnwrap(fixture.engine.remoteRouter).handleRemotePlaybackCommand(
                .previous(sessionID: .init(session.playbackSessionId))), terminal)
            fixture.controller.send(.previous)
            XCTAssertEqual(fixture.engine.count("seek"), 0, terminal)
            XCTAssertEqual(fixture.engine.count("prepare"), prepares, terminal)
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, session.attemptId)
            if terminal == "stop" {
                XCTAssertFalse(try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying).canGoPrevious)
            }
        }
    }

    func testPreviousLeavesStoppedAttemptForEarlierEntry() async throws {
        let fixture = try await previousFixture(index: 1, position: 10)
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        fixture.emit(.skipped(attemptID: .init(session.attemptId), position: 10, reason: .user))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Stopped" }
        fixture.controller.send(.previous)
        _ = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.engine.count("seek"), 0)
    }

    func testPreviousDuringHeldNaturalEndMovesWithoutSeekingOutgoingAttempt() async throws {
        let fixture = try await previousFixture(index: 1, position: 10)
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        _ = try await fixture.waitForPreload(rawID: "c")
        await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }
        fixture.emit(.endedNaturally(attemptID: .init(session.attemptId), finalPosition: 120))
        await fixture.waitFor { fixture.controller.preloadLog.contains("end-held") }
        fixture.controller.send(.previous)
        _ = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.engine.count("seek"), 0)
    }

    func testPreviousAtFirstHeldNaturalEndIsUnavailableUntilPreloadAdvances() async throws {
        let fixture = try await previousFixture(index: 0, position: 10)
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        let preload = try await fixture.waitForPreload(rawID: "b")
        await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }
        fixture.emit(.endedNaturally(attemptID: .init(session.attemptId), finalPosition: 120))
        await fixture.waitFor { fixture.controller.preloadLog.contains("end-held") }
        XCTAssertFalse(try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying).canGoPrevious)
        XCTAssertFalse(try XCTUnwrap(fixture.engine.remoteCapabilities.last).1.allowsPrevious)
        XCTAssertFalse(try XCTUnwrap(fixture.engine.remoteRouter).handleRemotePlaybackCommand(
            .previous(sessionID: .init(session.playbackSessionId))))
        fixture.controller.send(.previous)
        XCTAssertEqual(fixture.engine.count("seek"), 0)
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
        fixture.emit(.advancedToPreloaded(oldAttemptID: .init(session.attemptId), newAttemptID: preload.attempt))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.attemptId == preload.attempt.rawValue }
        fixture.emit(.ready(attemptID: preload.attempt, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.canGoPrevious == true }
        XCTAssertTrue(try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying).canGoPrevious)
    }

    func testTwoPreviousPressesBeforeSeekCompletionRestartThenMove() async throws {
        let fixture = try await previousFixture(index: 1, position: 10)
        fixture.engine.holdSeekCompletions = true
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        fixture.controller.send(.previous)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds, 10_000,
                       "A pending seek is intent, not completed progress")
        fixture.controller.send(.previous)
        _ = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.engine.count("seek"), 1)
        fixture.emit(.seekCompleted(attemptID: .init(session.attemptId), from: 10, to: 0))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.rawId == "a" }
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.rawId, "a", "Late completion must not take the queue back")
    }

    func testFailedPreviousSeekCanRetryThenPendingRetryMoves() async throws {
        for failure in ["event", "command"] {
            let fixture = try await previousFixture(index: 1, position: 10)
            fixture.engine.holdSeekCompletions = true
            let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
            fixture.engine.rejectNextSeek = failure == "command"
            fixture.controller.send(.previous)
            if failure == "event" {
                let publications = fixture.engine.remoteCapabilities.count
                fixture.emit(.seekFailed(attemptID: .init(session.attemptId), from: 10, to: 0))
                await fixture.waitFor { fixture.engine.remoteCapabilities.count > publications }
            } else {
                // The controller receives a command rejection asynchronously, without an event.
                await Task.yield()
                try await Task.sleep(for: .milliseconds(30))
            }
            fixture.controller.send(.previous)
            XCTAssertEqual(fixture.engine.count("seek"), 2, "\(failure): rejection clears restart intent")
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds, 10_000)
            fixture.controller.send(.previous)
            _ = try await fixture.waitForPrepare(rawID: "a")
            XCTAssertEqual(fixture.engine.count("seek"), 2, "\(failure): the pending retry now moves")
        }
    }

    private func previousFixture(index: Int, seekability: DulcetPlaybackSeekability = .seekable,
                                 position: Double = 0) async throws -> Fixture {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: index))
        let attempt = try await fixture.waitForPrepare(rawID: index == 0 ? "a" : "b")
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: seekability))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .ready }
        if position > 0 {
            fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: position))
            await fixture.waitFor { (fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds ?? 0) >= Int64(position * 1000) }
        }
        return fixture
    }

    func testAutomaticFailedMP3FallsBackOnceInTheSameListen() async throws {
        for progressed in [false, true] {
            let fixture = makeFixture(tracks: ["a", "b"], sourceContainer: .flac, serverURL: try atmosServer().baseURL.absoluteString)
            let suite = "quality-" + UUID().uuidString
            let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
            defer { defaults.removePersistentDomain(forName: suite) }
            fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
            await fixture.waitFor { fixture.controller.nextStreamingQuality == .automatic }
            XCTAssertNil(fixture.queue.configureOfflineDelivery().errorKind)
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000)
            let mp3 = try await fixture.waitForPrepare(rawID: "a", after: 1)
            if progressed {
                fixture.emit(.ready(attemptID: mp3, duration: 120, seekability: .seekable))
                fixture.emit(.playbackProgressBegan(attemptID: mp3, wallClock: Date(), mediaPosition: 0))
                for second in 0...70 {
                    fixture.emit(.positionChanged(attemptID: mp3, mediaPosition: Double(second),
                        monotonicTime: .init(uptimeNanoseconds: UInt64(second) * 1_000_000_000)))
                }
                await fixture.waitFor { fixture.queue.deliveryReport().submittedPlaysPersisted == 1 }
                fixture.emit(.failedAfterPartial(attemptID: mp3, position: 70, error: .undecodable))
            } else {
                fixture.emit(.failedBeforeStart(attemptID: mp3, error: .server(code: 0)))
            }
            let fallback = try await fixture.waitForPrepare(rawID: "a", after: 2)
            XCTAssertEqual(fixture.session(ofPrepare: first), fixture.session(ofPrepare: fallback))
            XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .flac)
            fixture.controller.mediaSample(fallback.rawValue, kbps: 780, total: 30_000_000)
            if progressed {
                fixture.emit(.ready(attemptID: fallback, duration: 120, seekability: .seekable))
                await fixture.waitFor { fixture.engine.commands.last { $0.kind == "seek" }?.position == 70 }
                XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 70)
            }
            XCTAssertEqual(fixture.queue.deliveryReport().submittedPlaysPersisted, progressed ? 1 : 0)
            XCTAssertEqual(fixture.engine.count("prepare"), 3)
        }
    }

    func testAutomaticWithoutAnAdvertisementPlaysOriginal() async throws {
        let server = try atmosServer()
        server.mp3RangeVersion = 2 // A name alone cannot establish v1 support.
        let fixture = makeFixture(tracks: ["a"], sourceContainer: .flac, serverURL: server.baseURL.absoluteString)
        let defaults = UserDefaults(suiteName: UUID().uuidString)!
        fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        await fixture.waitFor { server.requestPaths.contains { $0.contains("getOpenSubsonicExtensions") } }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertNil(fixture.controller.currentRead)
        fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, first.rawValue)
    }

    func testAutomaticEmptyOpeningKeepsFailureAndRetriesLighter() async throws {
        let fixture = makeFixture(tracks: ["a"], sourceContainer: .flac, serverURL: try atmosServer().baseURL.absoluteString)
        let suite = "quality-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        await fixture.waitFor { fixture.controller.nextStreamingQuality == .automatic }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
        fixture.controller.send(.retry)
        let retry = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertEqual(fixture.session(ofPrepare: first), fixture.session(ofPrepare: retry))
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
    }

    func testAutomaticRetryDoesNotRaiseALowSource() async throws {
        let fixture = makeFixture(tracks: ["a"], sourceContainer: .flac, serverURL: try atmosServer().baseURL.absoluteString)
        let suite = "quality-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        await fixture.waitFor { fixture.controller.nextStreamingQuality == .automatic }
        fixture.controller.noteSourceRate(256, for: fixture.tracks[0].id)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        fixture.controller.send(.retry)
        _ = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .flac)
    }

    func testAutomaticProofIsVisibleAtTheEarliestReady() async throws {
        let fixture = makeFixture(tracks: ["a"], sourceContainer: .flac, serverURL: try atmosServer().baseURL.absoluteString)
        let suite = "quality-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        await fixture.waitFor { fixture.controller.nextStreamingQuality == .automatic }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000)
        let corrected = try await fixture.waitForPrepare(rawID: "a", after: 1)
        let read = try XCTUnwrap(fixture.controller.currentRead)
        // Deliberately no suspension between accepting the response and observing Ready.
        read.delivery.record(.init(contentLength: 3_840_000, supportsByteRanges: true, container: .mp3))
        fixture.controller.receiveEngineEvent(.ready(attemptID: corrected, duration: 120, seekability: .seekable))
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.audioFormat.codec, "MP3 256 kbps")
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.seekability, .seekable)
        XCTAssertEqual(fixture.engine.remoteCapabilities.last?.1.seekableAttempt, corrected)
    }

    func testAutomaticCorrectionKeepsTheListenAndLocksAtReady() async throws {
        let fixture = makeFixture(tracks: ["a"], sourceContainer: .flac, serverURL: try atmosServer().baseURL.absoluteString)
        let suite = "quality-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        await fixture.waitFor { fixture.controller.nextStreamingQuality == .automatic }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .flac)
        fixture.emit(.preparing(attemptID: first))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Preparing" }
        fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000)
        let corrected = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertNotEqual(first, corrected)
        XCTAssertEqual(fixture.session(ofPrepare: first), fixture.session(ofPrepare: corrected))
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
        XCTAssertNil(fixture.queue.configureOfflineDelivery().errorKind)
        fixture.emit(.ready(attemptID: corrected, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: corrected, wallClock: Date(), mediaPosition: 0))
        for second in 0...70 {
            fixture.emit(.positionChanged(attemptID: corrected, mediaPosition: Double(second),
                monotonicTime: .init(uptimeNanoseconds: UInt64(second) * 1_000_000_000)))
        }
        await fixture.waitFor { fixture.queue.deliveryReport().submittedPlaysPersisted == 1 }
        fixture.controller.mediaSample(corrected.rawValue, kbps: 10000, total: 3_840_000)
        fixture.controller.mediaSample(first.rawValue, kbps: 700, total: 30_000_000)
        XCTAssertEqual(fixture.engine.count("prepare"), 2)
        XCTAssertEqual(fixture.queue.deliveryReport().submittedPlaysPersisted, 1)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.seekability, .notSeekable)
        XCTAssertNil(fixture.engine.remoteCapabilities.last?.1.seekableAttempt)
    }

    private func automaticFixture(tracks: [String], server: ProductionPathLoopbackServer? = nil) async throws -> Fixture {
        let fixture = makeFixture(tracks: tracks, sourceContainer: .flac,
                                  serverURL: try (server ?? atmosServer()).baseURL.absoluteString)
        let suite = "quality-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        addTeardownBlock { UserDefaults.standard.removePersistentDomain(forName: suite) }
        fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        await fixture.waitFor { fixture.controller.nextStreamingQuality == .automatic }
        XCTAssertNil(fixture.queue.configureOfflineDelivery().errorKind)
        // It takes the queue offline; the controller, asked for the same, says afterwards what it knows.
        fixture.queue.setNetworkAvailable(available: true)
        return fixture
    }

    private func play(_ fixture: Fixture, _ attempt: DulcetPlaybackAttemptID, _ seconds: ClosedRange<Int>) {
        for second in seconds {
            fixture.emit(.positionChanged(attemptID: attempt, mediaPosition: Double(second),
                monotonicTime: .init(uptimeNanoseconds: UInt64(second) * 1_000_000_000)))
        }
    }

    func testAutomaticJudgesTheWholeOpeningNotOneBurst() async throws {
        let slow = try await automaticFixture(tracks: ["a"])
        slow.controller.replaceQueueAndPlay(slow.intent(startIndex: 0))
        let burst = try await slow.waitForPrepare(rawID: "a")
        slow.controller.mediaSample(burst.rawValue, kbps: 130_000, total: 30_000_000)
        XCTAssertEqual(slow.engine.count("prepare"), 1)
        slow.controller.mediaSample(burst.rawValue, kbps: 400, total: 30_000_000)
        let lighter = try await slow.waitForPrepare(rawID: "a", after: 1)
        XCTAssertEqual(slow.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
        XCTAssertEqual(slow.session(ofPrepare: burst), slow.session(ofPrepare: lighter))

        let fast = try await automaticFixture(tracks: ["a"])
        fast.controller.replaceQueueAndPlay(fast.intent(startIndex: 0))
        let steady = try await fast.waitForPrepare(rawID: "a")
        for kbps in [50_000.0, 50_000, 50_000, 1_300] {
            fast.controller.mediaSample(steady.rawValue, kbps: kbps, total: 30_000_000)
        }
        XCTAssertEqual(fast.queue.snapshot().snapshot?.currentSession?.attemptId, steady.rawValue, "one hiccup is not a slow link")
    }

    func testAutomaticStalledSongGoesOnLighterInTheSameListen() async throws {
        let fixture = try await automaticFixture(tracks: ["a"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let original = try await fixture.waitForPrepare(rawID: "a")
        fixture.controller.mediaSample(original.rawValue, kbps: 10_000, total: 30_000_000)
        fixture.emit(.ready(attemptID: original, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: original, wallClock: Date(), mediaPosition: 0))
        play(fixture, original, 0...40)
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 40_000 }
        for _ in 0..<3 { fixture.controller.mediaSample(original.rawValue, kbps: 780, total: 30_000_000) }
        XCTAssertEqual(fixture.engine.count("prepare"), 1, "a song that plays is left alone")
        fixture.emit(.buffering(attemptID: original, position: 40.5))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Buffering" }
        fixture.controller.mediaSample(original.rawValue, kbps: 780, total: 30_000_000)
        let lighter = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
        XCTAssertEqual(fixture.session(ofPrepare: original), fixture.session(ofPrepare: lighter))
        try XCTUnwrap(fixture.controller.currentRead).delivery.record(
            .init(contentLength: 3_840_000, supportsByteRanges: true, container: .mp3))
        fixture.emit(.ready(attemptID: lighter, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.engine.count("seek") == 1 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 40.5, "where it stopped, not the last sample")
        fixture.emit(.seekCompleted(attemptID: lighter, from: 0, to: 40.5))
        XCTAssertEqual(fixture.queue.deliveryReport().submittedPlaysPersisted, 0)
        fixture.emit(.playbackProgressBegan(attemptID: lighter, wallClock: Date(), mediaPosition: 40))
        play(fixture, lighter, 40...70)
        await fixture.waitFor { fixture.queue.deliveryReport().submittedPlaysPersisted == 1 }
        XCTAssertEqual(fixture.queue.deliveryReport().submittedPlaysPersisted, 1, "both halves are one listen")
        for _ in 0..<3 { fixture.controller.mediaSample(lighter.rawValue, kbps: 240, total: 3_840_000) }
        fixture.emit(.buffering(attemptID: lighter, position: 70))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Buffering" }
        XCTAssertEqual(fixture.engine.count("prepare"), 2)
        fixture.controller.mediaSample(lighter.rawValue, kbps: 240, total: 3_840_000)
        let lightest = try await fixture.waitForPrepare(rawID: "a", after: 2)
        XCTAssertEqual(fixture.controller.currentRead?.quality, .kbps128)
        XCTAssertEqual(fixture.session(ofPrepare: original), fixture.session(ofPrepare: lightest))
    }

    /// Either way the song goes on lighter. Only the silence before it tells whether that was read ahead.
    func testAutomaticReadsTheLighterVersionAheadOfTheSilence() async throws {
        let server = try ProductionPathLoopbackServer(audio: Self.shortMP3, holdStreams: true)
        server.advertisesAtmos = true
        addTeardownBlock { server.stop() }
        let fixture = try await automaticFixture(tracks: ["a"], server: server)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let original = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: original, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: original, wallClock: Date(), mediaPosition: 0))
        play(fixture, original, 0...5)
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 5_000 }
        fixture.engine.loadedUntil = 30
        for _ in 0..<3 { fixture.controller.mediaSample(original.rawValue, kbps: 240, total: 30_000_000) }
        await fixture.waitFor { server.requestQueries.contains { $0.contains("maxBitRate=128") } }
        XCTAssertTrue(server.requestQueries.contains { $0.contains("maxBitRate=128") }, "while the original still plays")
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
        fixture.emit(.buffering(attemptID: original, position: 30))
        let lighter = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
        XCTAssertEqual(fixture.controller.currentRead?.quality, .kbps128)
        XCTAssertEqual(fixture.session(ofPrepare: original), fixture.session(ofPrepare: lighter))
        fixture.controller.mediaSample(lighter.rawValue, kbps: 240, total: 1_920_000)
        XCTAssertEqual(fixture.engine.count("prepare"), 2)
    }

    func testAutomaticStallOnAFastLinkKeepsTheOriginal() async throws {
        let fixture = try await automaticFixture(tracks: ["a"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let original = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: original, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: original, wallClock: Date(), mediaPosition: 0))
        play(fixture, original, 0...10)
        for _ in 0..<3 { fixture.controller.mediaSample(original.rawValue, kbps: 10_000, total: 30_000_000) }
        fixture.emit(.buffering(attemptID: original, position: 10))
        fixture.controller.mediaSample(original.rawValue, kbps: 10_000, total: 30_000_000)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
    }

    func testAutomaticStallAfterAFailedMP3StaysOnTheOriginal() async throws {
        let fixture = try await automaticFixture(tracks: ["a"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000)
        let mp3 = try await fixture.waitForPrepare(rawID: "a", after: 1)
        fixture.emit(.failedBeforeStart(attemptID: mp3, error: .server(code: 0)))
        let original = try await fixture.waitForPrepare(rawID: "a", after: 2)
        fixture.emit(.ready(attemptID: original, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: original, wallClock: Date(), mediaPosition: 0))
        play(fixture, original, 0...10)
        for _ in 0..<3 { fixture.controller.mediaSample(original.rawValue, kbps: 780, total: 30_000_000) }
        fixture.emit(.buffering(attemptID: original, position: 10))
        fixture.controller.mediaSample(original.rawValue, kbps: 780, total: 30_000_000)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("prepare"), 3)
    }

    func testAutomaticJumpUnderWayIsNotLostToTheLighterCopy() async throws {
        let fixture = try await automaticFixture(tracks: ["a"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let original = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: original, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: original, wallClock: Date(), mediaPosition: 0))
        play(fixture, original, 0...10)
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 10_000 }
        for _ in 0..<3 { fixture.controller.mediaSample(original.rawValue, kbps: 780, total: 30_000_000) }
        fixture.engine.holdSeekCompletions = true
        fixture.controller.send(.seek(.seconds(80)))
        await fixture.waitFor { fixture.engine.count("seek") == 1 }
        fixture.emit(.buffering(attemptID: original, position: 80))
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("prepare"), 1, "the target is not recorded yet")
        fixture.emit(.seekCompleted(attemptID: original, from: 10, to: 80))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 80_000 }
        fixture.engine.holdSeekCompletions = false
        try await Task.sleep(for: .milliseconds(50))
        fixture.controller.mediaSample(original.rawValue, kbps: 780, total: 30_000_000)
        let lighter = try await fixture.waitForPrepare(rawID: "a", after: 1)
        try XCTUnwrap(fixture.controller.currentRead).delivery.record(
            .init(contentLength: 3_840_000, supportsByteRanges: true, container: .mp3))
        fixture.emit(.ready(attemptID: lighter, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.engine.count("seek") == 2 }
        XCTAssertEqual(fixture.engine.commands.filter { $0.kind == "seek" }.map(\.position), [80, 80], "the jump, then the MP3 at its target")
    }

    func testAutomaticLeavesASongThatIsNotWaitingForData() async throws {
        enum Case: CaseIterable { case playing, paused, failed, offline }
        for what in Case.allCases {
            let fixture = try await automaticFixture(tracks: ["a"])
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let original = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: original, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: original, wallClock: Date(), mediaPosition: 0))
            play(fixture, original, 0...10)
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 10_000 }
            if what != .playing {
                fixture.emit(.buffering(attemptID: original, position: 10))
                await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Buffering" }
            }
            switch what {
            case .playing: break
            case .paused:
                fixture.controller.send(.pause)
                fixture.emit(.paused(attemptID: original, position: 10))
                await fixture.waitFor { !fixture.controller.wantsPlaybackConnectionRecovery }
            case .failed:
                fixture.emit(.failedAfterPartial(attemptID: original, position: 10, error: .undecodable))
                await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Failed" }
            case .offline: fixture.controller.setNetworkAvailable(false)
            }
            let before = fixture.engine.count("prepare")
            for _ in 0..<4 { fixture.controller.mediaSample(original.rawValue, kbps: 780, total: 30_000_000) }
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(fixture.engine.count("prepare"), before, "\(what)")
        }
    }

    func testAutomaticLighterCopyThatMeetsADropoutIsRetriedNotFailed() async throws {
        let fixture = try await automaticFixture(tracks: ["a"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let original = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: original, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: original, wallClock: Date(), mediaPosition: 0))
        play(fixture, original, 0...10)
        fixture.emit(.buffering(attemptID: original, position: 10))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Buffering" }
        for _ in 0..<3 { fixture.controller.mediaSample(original.rawValue, kbps: 780, total: 30_000_000) }
        let lighter = try await fixture.waitForPrepare(rawID: "a", after: 1)
        fixture.emit(.failedBeforeStart(attemptID: lighter, error: .transport))
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed)
        let retry = try await fixture.waitForPrepare(rawID: "a", after: 2)
        XCTAssertEqual(fixture.session(ofPrepare: original), fixture.session(ofPrepare: retry))
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
        // The MP3 itself is broken, and the original then meets a dropout of its own.
        fixture.emit(.failedBeforeStart(attemptID: retry, error: .undecodable))
        let back = try await fixture.waitForPrepare(rawID: "a", after: 3)
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .flac)
        fixture.emit(.failedBeforeStart(attemptID: back, error: .transport))
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed)
    }

    func testAutomaticLateWindowDoesNotRestartAFailedOpening() async throws {
        for error in [DulcetPlaybackFailure.undecodable, .transport] {
            let fixture = try await automaticFixture(tracks: ["a"])
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let opening = try await fixture.waitForPrepare(rawID: "a")
            fixture.controller.mediaSample(opening.rawValue, kbps: 10_000, total: 30_000_000)
            fixture.emit(.failedBeforeStart(attemptID: opening, error: error))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Failed" }
            for _ in 0..<4 { fixture.controller.mediaSample(opening.rawValue, kbps: 200, total: 30_000_000) }
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(fixture.engine.count("prepare"), 1, "\(error)")
        }
    }

    func testAutomaticDefersCompetingPreloadUntilTheSongIsHereOrTheBoundaryWindow() async throws {
        for isHere in [true, false] {
            try await preloadWaits(isHere: isHere)
        }
    }

    private func preloadWaits(isHere: Bool) async throws {
        let fixture = makeFixture(tracks: ["a", "b"], sourceContainer: .flac, serverURL: try atmosServer().baseURL.absoluteString)
        let suite = "quality-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        await fixture.waitFor { fixture.controller.nextStreamingQuality == .automatic }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.controller.mediaSample(first.rawValue, kbps: 1500, total: 13_500_000)
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("preload"), 0)
        if isHere { fixture.engine.linkRoom = .all }
        let position: TimeInterval = isHere ? 20 : 105
        fixture.emit(.positionChanged(attemptID: first, mediaPosition: position,
            monotonicTime: .init(uptimeNanoseconds: UInt64(position) * 1_000_000_000)))
        _ = try await fixture.waitForPreload(rawID: "b")
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
    }

    func testAutomaticRechoosesPreloadWithoutTouchingPlayingItem() async throws {
        let fixture = makeFixture(tracks: ["a", "b"], sourceContainer: .flac, serverURL: try atmosServer().baseURL.absoluteString)
        let suite = "quality-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        await fixture.waitFor { fixture.controller.nextStreamingQuality == .automatic }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.controller.mediaSample(first.rawValue, kbps: 10000, total: 30_000_000)
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let original = try await fixture.waitForPreload(rawID: "b")
        fixture.emit(.positionChanged(attemptID: first, mediaPosition: 105, monotonicTime: .init(uptimeNanoseconds: 105_000_000_000)))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 105_000 }
        fixture.controller.noteSourceRate(2000, for: fixture.tracks[1].id)
        fixture.controller.mediaSample(original.attempt.rawValue, kbps: 400, total: 1_000_000)
        fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000, observed: .now.advanced(by: .seconds(-31)))
        for _ in 0..<2 { fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000) }
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("preload"), 1, "a preload is never a foreground window")
        fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000)
        await fixture.waitFor { fixture.engine.count("preload") == 2 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "preload" }?.container, .mp3)
        for _ in 0..<4 { fixture.controller.mediaSample(first.rawValue, kbps: 10000, total: 30_000_000) }
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("preload"), 2, "no third choice")
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
    }

    func testBufferingKeepsWholeAndStillFittingPreload() async throws {
        // Whole next song is never thrown away when the current song runs dry, even on a slow link.
        let whole = try await automaticFixture(tracks: ["a", "b"])
        whole.controller.replaceQueueAndPlay(whole.intent(startIndex: 0))
        let firstWhole = try await whole.waitForPrepare(rawID: "a")
        whole.controller.mediaSample(firstWhole.rawValue, kbps: 10_000, total: 3_000_000)
        whole.emit(.ready(attemptID: firstWhole, duration: 120, seekability: .seekable))
        whole.emit(.playbackProgressBegan(attemptID: firstWhole, wallClock: Date(), mediaPosition: 1))
        let nextWhole = try await whole.waitForPreload(rawID: "b")
        whole.controller.noteSourceRate(2000, for: whole.tracks[1].id)
        whole.engine.completes(nextWhole.attempt)
        whole.emit(.buffering(attemptID: firstWhole, position: 10))
        whole.controller.mediaSample(firstWhole.rawValue, kbps: 780, total: 3_000_000)
        whole.controller.mediaSample(firstWhole.rawValue, kbps: 780, total: 3_000_000)
        whole.emit(.bufferingEnded(attemptID: firstWhole, position: 10))
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(whole.engine.count("preload"), 1)
        XCTAssertFalse(whole.controller.preloadLog.contains("discarded:buffering"))

        // A partial next song stays paused through buffering, stays if the link is still fast,
        // and is replaced only once buffering ends if the quality rule now chooses a lighter copy.
        let partial = try await automaticFixture(tracks: ["a", "b"])
        partial.controller.replaceQueueAndPlay(partial.intent(startIndex: 0))
        let firstPartial = try await partial.waitForPrepare(rawID: "a")
        partial.controller.mediaSample(firstPartial.rawValue, kbps: 10_000, total: 3_000_000)
        partial.emit(.ready(attemptID: firstPartial, duration: 120, seekability: .seekable))
        partial.emit(.playbackProgressBegan(attemptID: firstPartial, wallClock: Date(), mediaPosition: 1))
        _ = try await partial.waitForPreload(rawID: "b")
        partial.controller.noteSourceRate(2000, for: partial.tracks[1].id)
        partial.emit(.buffering(attemptID: firstPartial, position: 10))
        partial.emit(.bufferingEnded(attemptID: firstPartial, position: 10))
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(partial.engine.count("preload"), 1)
        XCTAssertFalse(partial.controller.preloadLog.contains("discarded:buffering"))

        partial.emit(.buffering(attemptID: firstPartial, position: 20))
        partial.controller.mediaSample(firstPartial.rawValue, kbps: 780, total: 3_000_000)
        partial.controller.mediaSample(firstPartial.rawValue, kbps: 780, total: 3_000_000)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(partial.engine.count("preload"), 1, "kept paused while buffering")
        partial.emit(.bufferingEnded(attemptID: firstPartial, position: 20))
        await partial.waitFor { partial.engine.count("preload") == 2 }
        XCTAssertEqual(partial.engine.commands.last { $0.kind == "preload" }?.container, .mp3)
        XCTAssertTrue(partial.controller.preloadLog.contains("discarded:buffering"))
    }

    func testAutomaticOfflineCacheNamesTheDeliveredFileAndKeepsSeeking() async throws {
        for (quality, codec) in [("256", "MP3 256 kbps"), ("320", "MP3")] {
            let downloads = try CacheBackedLocalDownloads(account: account(provider))
            let fixture = makeFixture(tracks: ["a"], sourceContainer: .flac, downloadController: downloads)
            defer { fixture.controller.disconnect(); fixture.queue.close(); downloads.close() }
            try downloads.cacheMP3("a", quality: quality)
            fixture.controller.configureOffline(account: account(provider))
            let suite = "quality-" + UUID().uuidString
            let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
            defer { defaults.removePersistentDomain(forName: suite) }
            fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
            fixture.controller.setNetworkAvailable(false)
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .ready }
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.audioFormat.codec, codec)
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.seekability, .seekable)
        }
    }

    func testConnectionFailuresDoNotReplaceAutomaticMP3WithOriginal() async throws {
        for failure in [DulcetPlaybackFailure.transport, .tlsUntrusted, .authentication] {
            let fixture = makeFixture(tracks: ["a", "b"], sourceContainer: .flac,
                serverURL: try atmosServer().baseURL.absoluteString)
            let defaults = UserDefaults(suiteName: UUID().uuidString)!
            fixture.controller.streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
            await fixture.waitFor { fixture.controller.nextStreamingQuality == .automatic }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000)
            let mp3 = try await fixture.waitForPrepare(rawID: "a", after: 1)
            fixture.emit(.failedBeforeStart(attemptID: mp3, error: failure))
            await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
            XCTAssertEqual(fixture.engine.count("prepare"), 2)
            fixture.controller.send(.retry)
            _ = try await fixture.waitForPrepare(rawID: "a", after: 2)
            XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
        }
    }

    func testAutomaticCacheIdentityFollowsDeliveredContainer() {
        XCTAssertEqual(DulcetCoreDownloadController.cacheQuality(requested: "256", expected: .mp3, actual: .flac), "original")
        XCTAssertEqual(DulcetCoreDownloadController.cacheQuality(requested: "256", expected: .mp3, actual: .mp3), "256")
    }

    /// Spec §12.5: the quality for the network reaches each resolve. A change replaces a preload
    /// resolved at the old quality, so the next item plays at the new one, and never restarts or
    /// re-prepares what is playing. The choice is saved in the core's stored form.
    func testTheStreamingQualityReachesTheNextResolveAndAChangeReplacesTheStalePreload() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"], sourceContainer: .flac)
        let suite = "dulcet-quality-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        addTeardownBlock { UserDefaults().removePersistentDomain(forName: suite) }
        let quality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        quality.setNetwork(.metered)
        quality.setPreference(DulcetStreamingQualityPreference(unmetered: .original, metered: .kbps128))
        fixture.controller.streamingQuality = quality

        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3,
                       "on cellular the FLAC source is asked for as a capped MP3 stream")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let staleB = try await fixture.waitForPreload(rawID: "b")
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "preload" }?.container, .mp3)
        let prepares = fixture.engine.count("prepare")
        let stops = fixture.engine.count("stop")

        quality.setNetwork(.unmetered)

        await fixture.waitFor {
            fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == staleB.attempt.rawValue }
        }
        await fixture.waitFor {
            fixture.engine.commands.filter { $0.kind == "preload" && $0.title == "Track b" }.count == 2
        }
        let freshB = try XCTUnwrap(fixture.engine.commands.last { $0.kind == "preload" && $0.title == "Track b" })
        XCTAssertNotEqual(freshB.attempt, staleB.attempt.rawValue)
        XCTAssertEqual(freshB.container, .flac, "on Wi-Fi the next item is the original FLAC file")
        XCTAssertEqual(fixture.engine.count("prepare"), prepares, "what is playing is not re-prepared")
        XCTAssertEqual(fixture.engine.count("stop"), stops, "nor stopped")
        XCTAssertTrue(fixture.controller.preloadLog.contains("discarded:quality"))

        XCTAssertEqual(defaults.string(forKey: DulcetCoreStreamingQuality.defaultsKey), "unmetered=original;metered=128")
        XCTAssertEqual(
            DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false).preference,
            DulcetStreamingQualityPreference(unmetered: .original, metered: .kbps128),
            "the choice survives a relaunch"
        )
    }

    /// A quality change while the engine hands over to the preload must not discard it: the core
    /// holds the natural end for that preload, and discarding it would resume the held end and
    /// prepare the very track the engine is starting.
    func testAQualityChangeDuringTheHandoverKeepsThePreloadTheEngineIsStarting() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"], sourceContainer: .flac)
        let suite = "dulcet-quality-held-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        addTeardownBlock { UserDefaults().removePersistentDomain(forName: suite) }
        let quality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        quality.setNetwork(.unmetered)
        quality.setPreference(DulcetStreamingQualityPreference(unmetered: .original, metered: .kbps128))
        fixture.controller.streamingQuality = quality

        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "b")
        await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }
        let preparesBefore = fixture.engine.count("prepare")
        let discardsBefore = fixture.engine.count("discard")

        fixture.emit(.ready(attemptID: preload.attempt, duration: 120, seekability: .seekable))
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        await fixture.waitFor { fixture.controller.preloadLog.contains("end-held") }
        XCTAssertTrue(fixture.controller.preloadLog.contains("end-held"), "the handover must be under way")
        quality.setNetwork(.metered)
        await fixture.waitFor { fixture.controller.preloadLog.contains("quality-kept-at-handover") }

        fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: preload.attempt))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.current.id.rawID == "b" }
        XCTAssertEqual(fixture.engine.count("discard"), discardsBefore, "the handover's preload is kept")
        XCTAssertEqual(fixture.engine.count("prepare"), preparesBefore, "and the track is not prepared again")
        XCTAssertFalse(fixture.controller.preloadLog.contains("resumed-held-end"),
                       "\(fixture.controller.preloadLog)")
        XCTAssertTrue(fixture.controller.preloadLog.contains("advanced"))

        // The item after it is resolved at the new quality.
        fixture.emit(.playbackProgressBegan(attemptID: preload.attempt, wallClock: Date(), mediaPosition: 1))
        _ = try await fixture.waitForPreload(rawID: "c")
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "preload" }?.container, .mp3)
    }

    func testFirstUnlockRestoresOnlySettingsLeftAloneSinceLaunch() throws {
        let suite = "dulcet.tests.unlock.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        defer {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: root)
        }
        for changed in [false, true] {
            defaults.removePersistentDomain(forName: suite)
            let streaming = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
            let quality = DulcetCoreDownloadQuality(defaults: defaults)
            let downloads = DulcetCoreDownloadController(databaseName: suite, downloadRootURL: root,
                                                         sessionConfiguration: .ephemeral, defaults: defaults)
            if changed {
                streaming.setPreference(.init(unmetered: .original, metered: .kbps96))
                quality.setQuality(.kbps256)
                downloads.setAutomaticDownloadsOnCellular(false)
            }
            defaults.set("unmetered=original;metered=128", forKey: DulcetCoreStreamingQuality.defaultsKey)
            defaults.set("192", forKey: DulcetCoreDownloadQuality.defaultsKey)
            defaults.set(true, forKey: "dulcet.offline.automaticDownloadsOnCellular")
            streaming.restorePreference()
            quality.restoreQuality()
            downloads.restoreDownloadSettings()
            XCTAssertEqual(streaming.preference, .init(unmetered: .original, metered: changed ? .kbps96 : .kbps128))
            XCTAssertEqual(quality.quality, changed ? .kbps256 : .kbps192)
            XCTAssertEqual(downloads.automaticDownloadsOnCellular, !changed)
        }
    }

    func testAutomaticIsOnlyTheAppleDefaultForAnUnsavedDevice() throws {
        let suite = "dulcet.tests.quality.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let fresh = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        XCTAssertEqual(fresh.preference, .init(unmetered: .automatic, metered: .automatic))
        XCTAssertNil(defaults.string(forKey: DulcetCoreStreamingQuality.defaultsKey))
        for choice in DulcetStreamingQuality.allCases {
            let stored = "unmetered=original;metered=\(choice.rawValue)"
            defaults.set(stored, forKey: DulcetCoreStreamingQuality.defaultsKey)
            let restored = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
            XCTAssertEqual(restored.preference, .init(unmetered: .original, metered: choice))
            XCTAssertEqual(defaults.string(forKey: DulcetCoreStreamingQuality.defaultsKey), stored)
            restored.setPreference(.init(unmetered: choice, metered: .automatic))
            XCTAssertEqual(DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false).preference,
                           .init(unmetered: choice, metered: .automatic))
        }
    }

    /// Every choice the settings screen offers is a core choice with the same stored name.
    func testEveryStreamingQualityChoiceIsTheCoresOwn() {
        for choice in DulcetStreamingQuality.allCases {
            let core = DulcetCoreStreamingQuality.core(choice)
            XCTAssertEqual(core.wireName, choice.rawValue)
            XCTAssertEqual(core.maxBitRateKbps?.intValue, choice.maxBitRateKbps)
            XCTAssertEqual(DulcetCoreStreamingQuality.presentation(core), choice)
        }
        XCTAssertEqual(StreamingQuality.entries.count, DulcetStreamingQuality.allCases.count)
    }

    func testDownloadQualityDefaultsToOriginalRejectsAutomaticAndRoundTripsWithCore() throws {
        let suite = "dulcet.tests.download-quality.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let fresh = DulcetCoreDownloadQuality(defaults: defaults)
        XCTAssertEqual(fresh.quality, .original)
        XCTAssertNil(defaults.string(forKey: DulcetCoreDownloadQuality.defaultsKey))

        defaults.set("automatic", forKey: DulcetCoreDownloadQuality.defaultsKey)
        XCTAssertEqual(DulcetCoreDownloadQuality(defaults: defaults).quality, .original)

        for choice in DulcetDownloadQuality.allCases {
            let core = DulcetCoreDownloadQuality.core(choice)
            XCTAssertEqual(core.wireName, choice.rawValue)
            XCTAssertEqual(core.maxBitRateKbps?.intValue, choice.maxBitRateKbps)
            XCTAssertEqual(DulcetCoreDownloadQuality.presentation(core), choice)

            fresh.setQuality(choice)
            XCTAssertEqual(defaults.string(forKey: DulcetCoreDownloadQuality.defaultsKey), choice.rawValue)
            XCTAssertEqual(DulcetCoreDownloadQuality(defaults: defaults).quality, choice)
        }
        XCTAssertEqual(DownloadQuality.entries.count, DulcetDownloadQuality.allCases.count)
    }

    func testCappedDownloadRequestsPlaysOnlineAndOfflineShowsDeliveredFormatAndAppliesSettingChangesToQueuedOnly() async throws {
        let mp3 = Data("ID3".utf8) + Data(repeating: 0x11, count: 253)
        let flac = Data("fLaC".utf8) + Data(repeating: 0x22, count: 252)
        let server = try DownloadQualityLoopbackServer(
            mp3: mp3,
            flac: flac,
            bitRatesByID: ["hi": 960, "lo": 192, "next": 1000],
            advertisesMp3Ranges: false,
            mode: .chunkedNoLength
        )
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-dlq-e2e-\(UUID().uuidString)")
        let databaseName = "dulcet-dlq-e2e-\(UUID().uuidString).db"
        let suite = "dulcet-dlq-e2e-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        let downloadQuality = DulcetCoreDownloadQuality(defaults: defaults)
        downloadQuality.setQuality(.kbps256)
        let downloads = DulcetCoreDownloadController(
            databaseName: databaseName,
            downloadRootURL: root,
            sessionConfiguration: .ephemeral,
            defaults: defaults
        )
        downloads.downloadQuality = downloadQuality
        let account = DulcetPlaybackAccount(
            providerInstanceID: provider,
            normalizedServerURL: server.baseURL.absoluteString,
            username: "fixture",
            password: "fixture",
            allowLocalHTTP: true,
            credentialGeneration: 1
        )
        downloads.configure(account: account)
        downloads.setAutomaticDownloadsEnabled(false)
        let fixture = makeFixture(
            tracks: ["hi", "lo", "next"],
            sourceContainer: .flac,
            downloadController: downloads,
            databaseName: databaseName,
            serverURL: server.baseURL.absoluteString
        )
        let streamingQuality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        streamingQuality.setNetwork(.unmetered)
        streamingQuality.setPreference(.init(unmetered: .original, metered: .original))
        fixture.controller.streamingQuality = streamingQuality
        defer {
            fixture.controller.disconnect()
            downloads.disconnect()
            server.stop()
            try? FileManager.default.removeItem(at: root)
            UserDefaults().removePersistentDomain(forName: suite)
        }

        let hiTrack = try XCTUnwrap(fixture.tracks.first { $0.id.rawID == "hi" })
        let loTrack = try XCTUnwrap(fixture.tracks.first { $0.id.rawID == "lo" })
        let nextTrack = try XCTUnwrap(fixture.tracks.first { $0.id.rawID == "next" })

        // 1. High-bitrate FLAC under 256 kbps cap asks for MP3 256 (chunked, no Content-Length) and promotes.
        downloads.requestDownload(hiTrack)
        await fixture.waitFor { downloads.status(for: hiTrack.id) == .downloaded }
        let hiStreamQueries = server.streamQueries(for: "hi")
        XCTAssertFalse(hiStreamQueries.isEmpty)
        XCTAssertTrue(hiStreamQueries.allSatisfy { $0.contains("format=mp3") && $0.contains("maxBitRate=256") && !$0.contains("estimateContentLength") },
                      "capped download must ask for MP3 at 256 kbps without estimateContentLength: \(hiStreamQueries)")
        XCTAssertEqual(downloads.downloadedAudioFormat(for: hiTrack.id),
                       DulcetDownloadedAudioFormat(container: .mp3, codec: "mp3", bitRateKbps: 256))

        // 2. Song under the 256 kbps cap gets the original FLAC with format=raw.
        downloads.requestDownload(loTrack)
        await fixture.waitFor { downloads.status(for: loTrack.id) == .downloaded }
        let loStreamQueries = server.streamQueries(for: "lo")
        XCTAssertFalse(loStreamQueries.isEmpty)
        XCTAssertTrue(loStreamQueries.allSatisfy { $0.contains("format=raw") && !$0.contains("maxBitRate=") },
                      "song at or under cap must request the original file: \(loStreamQueries)")
        XCTAssertEqual(downloads.downloadedAudioFormat(for: loTrack.id),
                       DulcetDownloadedAudioFormat(container: .flac, codec: "flac", bitRateKbps: nil))

        // 3. Changing setting to 128 kbps leaves finished hiTrack alone and applies to newly queued nextTrack.
        downloadQuality.setQuality(.kbps128)
        XCTAssertEqual(downloads.status(for: hiTrack.id), .downloaded)
        XCTAssertEqual(downloads.downloadedAudioFormat(for: hiTrack.id)?.bitRateKbps, 256)

        downloads.requestDownload(nextTrack)
        await fixture.waitFor { downloads.status(for: nextTrack.id) == .downloaded }
        let nextStreamQueries = server.streamQueries(for: "next")
        XCTAssertTrue(nextStreamQueries.allSatisfy { $0.contains("format=mp3") && $0.contains("maxBitRate=128") },
                      "changed setting must apply to queued transfers that start afterwards: \(nextStreamQueries)")
        XCTAssertEqual(downloads.downloadedAudioFormat(for: nextTrack.id),
                       DulcetDownloadedAudioFormat(container: .mp3, codec: "mp3", bitRateKbps: 128))
        XCTAssertEqual(downloads.downloadedAudioFormat(for: hiTrack.id),
                       DulcetDownloadedAudioFormat(container: .mp3, codec: "mp3", bitRateKbps: 256),
                       "finished download must stay at 256 kbps after setting change")

        // 4. Online playback prefers the 256 kbps download even with streaming quality = Original,
        //    and Now Playing reports "MP3 256 kbps" (not "FLAC"), both while playing and at rest.
        let streamsBeforePlay = server.streamQueries(for: "hi").count
        let hiOnlyIntent = DulcetPlaybackQueueIntent(
            tracks: [hiTrack],
            sourceKind: .album,
            sourceID: DulcetProviderItemID(providerInstanceID: provider, rawID: "dlq-album"),
            sourceDisplayName: "Download Quality",
            startIndex: 0,
            shuffle: false
        )
        fixture.controller.replaceQueueAndPlay(hiOnlyIntent)
        let onlineAttempt = try await fixture.waitForPrepare(rawID: "hi")
        XCTAssertEqual(server.streamQueries(for: "hi").count, streamsBeforePlay,
                       "downloaded 256 kbps song must play locally online without streaming")
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
        fixture.emit(.ready(attemptID: onlineAttempt, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.audioFormat.codec == "MP3 256 kbps" }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.audioFormat.codec, "MP3 256 kbps")

        // Ended / at rest still shows the downloaded file's format.
        fixture.emit(.endedNaturally(attemptID: onlineAttempt, finalPosition: 120))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.sessionID == nil }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.audioFormat.codec, "MP3 256 kbps")

        // 5. Offline playback plays the same 256 kbps download and shows "MP3 256 kbps".
        fixture.controller.setNetworkAvailable(false)
        fixture.controller.setServerAvailable(false)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let offlineAttempt = try await fixture.waitForPrepare(rawID: "hi")
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .mp3)
        fixture.emit(.ready(attemptID: offlineAttempt, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.audioFormat.codec == "MP3 256 kbps" }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.audioFormat.codec, "MP3 256 kbps")

        // Original FLAC download shows "FLAC".
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 1))
        let loAttempt = try await fixture.waitForPrepare(rawID: "lo")
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "prepare" }?.container, .flac)
        fixture.emit(.ready(attemptID: loAttempt, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.audioFormat.codec == "FLAC" }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.audioFormat.codec, "FLAC")

        // 6. Remove Download cleans up file and row with nothing left behind.
        fixture.controller.disconnect()
        try? await Task.sleep(for: .milliseconds(50))
        _ = downloads.removeDownload(hiTrack.id)
        XCTAssertEqual(downloads.status(for: hiTrack.id), .notDownloaded)
        XCTAssertNil(downloads.downloadedAudioFormat(for: hiTrack.id))
        XCTAssertNil(downloads.offlinePlaybackAsset(for: hiTrack))
    }

    func testCappedDownloadRefusesTruncatedEnvelopeWrongContainerAndHonorsBusyRetryAfter() async throws {
        let mp3 = Data("ID3".utf8) + Data(repeating: 0x11, count: 253)
        let flac = Data("fLaC".utf8) + Data(repeating: 0x22, count: 252)
        let cases: [(name: String, mode: DownloadQualityLoopbackServer.Mode)] = [
            ("truncated", .truncatedExactLength),
            ("jsonEnvelope", .jsonErrorEnvelope),
            ("xmlEnvelope", .xmlErrorEnvelope),
            ("wrongContainer", .wrongContainerFlac),
            ("busy429", .http429RetryAfter(45)),
        ]
        for (name, mode) in cases {
            let server = try DownloadQualityLoopbackServer(
                mp3: mp3,
                flac: flac,
                bitRatesByID: [name: 960],
                advertisesMp3Ranges: false,
                mode: mode
            )
            let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-dlq-refuse-\(name)-\(UUID().uuidString)")
            let databaseName = "dulcet-dlq-refuse-\(name)-\(UUID().uuidString).db"
            let suite = "dulcet-dlq-refuse-\(name)-\(UUID().uuidString)"
            let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
            let quality = DulcetCoreDownloadQuality(defaults: defaults)
            quality.setQuality(.kbps256)
            let downloads = DulcetCoreDownloadController(
                databaseName: databaseName,
                downloadRootURL: root,
                sessionConfiguration: .ephemeral,
                defaults: defaults
            )
            downloads.downloadQuality = quality
            defer {
                downloads.disconnect()
                server.stop()
                try? FileManager.default.removeItem(at: root)
                UserDefaults().removePersistentDomain(forName: suite)
            }
            downloads.configure(account: DulcetPlaybackAccount(
                providerInstanceID: provider,
                normalizedServerURL: server.baseURL.absoluteString,
                username: "fixture",
                password: "fixture",
                allowLocalHTTP: true,
                credentialGeneration: 1
            ))
            downloads.setAutomaticDownloadsEnabled(false)
            let track = DulcetTrack(
                id: DulcetProviderItemID(providerInstanceID: provider, rawID: name),
                title: name,
                credits: [],
                albumTitle: nil,
                duration: .seconds(120),
                sourceContainer: .flac,
                mediaSourceID: nil,
                artwork: DulcetArtwork(seed: name, palette: .indigoCoral)
            )
            downloads.requestDownload(track)
            let deadline = ContinuousClock.now.advanced(by: .seconds(10))
            while ContinuousClock.now < deadline,
                  ![DulcetDownloadState.interrupted, .failed, .downloaded].contains(downloads.status(for: track.id)) {
                try? await Task.sleep(for: .milliseconds(25))
            }
            XCTAssertEqual(downloads.status(for: track.id), .interrupted, "case \(name) must be refused and interrupted")
            XCTAssertNil(downloads.offlinePlaybackAsset(for: track), "case \(name) must not become playable")
            XCTAssertEqual(downloads.offlineLibraryStorage.downloadBytes, 0, "case \(name) must store zero bytes")
        }
    }

    func testInterruptedTranscodedDownloadOnlyResumesWhenServerAdvertisesMp3Ranges() async throws {
        let mp3 = Data("ID3".utf8) + Data(repeating: 0x11, count: 253)
        let flac = Data("fLaC".utf8) + Data(repeating: 0x22, count: 252)

        for advertisesRanges in [false, true] {
            let server = try DownloadQualityLoopbackServer(
                mp3: mp3,
                flac: flac,
                bitRatesByID: ["r": 960],
                advertisesMp3Ranges: advertisesRanges,
                mode: .exactMp3
            )
            let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-dlq-resume-\(advertisesRanges)-\(UUID().uuidString)")
            let databaseName = "dulcet-dlq-resume-\(advertisesRanges)-\(UUID().uuidString).db"
            let client = AppleDownloadClient(
                account: PlaybackEndpointAccount(
                    providerInstanceId: provider,
                    normalizedBaseUrl: server.baseURL.absoluteString,
                    username: "fixture",
                    password: "fixture",
                    allowLocalHttp: true
                ),
                databaseName: databaseName,
                downloadRootPath: root.path
            )
            defer {
                client.close()
                server.stop()
                try? FileManager.default.removeItem(at: root)
            }
            _ = client.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 1)
            client.setDownloadQuality(qualityWireName: "256")
            XCTAssertTrue(client.enqueueOriginalDownload(
                rawId: "r",
                sourceContainer: .flac,
                durationMilliseconds: 120_000,
                credentialGeneration: 1,
                wallClockMilliseconds: 1_000,
                downloadNow: true
            ))
            struct PreparedSummary: Sendable {
                let downloadIdentifier: String
                let url: String
                let routeBaseUrl: String
                let isTranscoded: Bool
                let allowsResume: Bool
            }
            let dto: PreparedSummary? = await withCheckedContinuation { continuation in
                _ = client.prepareNextDownload(
                    wallClockMilliseconds: 1_000,
                    diskBudgetBytes: 100_000_000,
                    unknownLengthReservationBytes: 1_000_000,
                    allowAutomaticDownloads: true,
                    requireMeteredOverride: false,
                    prioritizeMeteredOverride: false
                ) { outcome in
                    continuation.resume(returning: outcome.prepared.map {
                        PreparedSummary(
                            downloadIdentifier: $0.downloadIdentifier,
                            url: $0.url, routeBaseUrl: $0.routeBaseUrl,
                            isTranscoded: $0.isTranscoded,
                            allowsResume: $0.allowsResume
                        )
                    })
                }
            }
            let prepared = try XCTUnwrap(dto)
            XCTAssertTrue(prepared.isTranscoded)
            XCTAssertEqual(prepared.allowsResume, advertisesRanges)
            XCTAssertEqual(client.allowsResume(downloadIdentifier: prepared.downloadIdentifier), advertisesRanges)

            let blob = Data("opaque-resume-blob".utf8)
            _ = client.recordResumeData(downloadIdentifier: prepared.downloadIdentifier, data: blob, routeBaseUrl: prepared.routeBaseUrl, receivedBytes: 1, wallClockMilliseconds: 2_000)
            let resume = client.resumeData(downloadIdentifier: prepared.downloadIdentifier, routeBaseUrl: prepared.routeBaseUrl, wallClockMilliseconds: 3_000)
            if advertisesRanges {
                XCTAssertFalse(resume.restartFromZero)
                XCTAssertEqual(resume.data as Data?, blob)
                // Changing quality before the next retry clears old resume data.
                client.setDownloadQuality(qualityWireName: "128")
                let retrySummary: PreparedSummary? = await withCheckedContinuation { continuation in
                    _ = client.prepareNextDownload(
                        wallClockMilliseconds: 60_000,
                        diskBudgetBytes: 100_000_000,
                        unknownLengthReservationBytes: 1_000_000,
                        allowAutomaticDownloads: true,
                        requireMeteredOverride: false,
                        prioritizeMeteredOverride: false
                    ) { outcome in
                        continuation.resume(returning: outcome.prepared.map {
                            PreparedSummary(
                                downloadIdentifier: $0.downloadIdentifier,
                                url: $0.url, routeBaseUrl: $0.routeBaseUrl,
                                isTranscoded: $0.isTranscoded,
                                allowsResume: $0.allowsResume
                            )
                        })
                    }
                }
                let retryDto = try XCTUnwrap(retrySummary)
                XCTAssertTrue(retryDto.url.contains("maxBitRate=128"))
                XCTAssertTrue(client.resumeData(downloadIdentifier: retryDto.downloadIdentifier, routeBaseUrl: retryDto.routeBaseUrl, wallClockMilliseconds: 61_000).restartFromZero)
            } else {
                XCTAssertTrue(resume.restartFromZero)
                XCTAssertNil(resume.data)
            }
        }
    }

    func testPreloadIsRegisteredAfterProgressAndTheBoundaryIsNotAStopOrAnEmptyScreen() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"], recordStatuses: true)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertTrue(fixture.engine.commands.contains { $0.kind == "preload" } == false,
                      "nothing is preloaded before current playback is established")

        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "b")
        let stopsBeforeBoundary = fixture.engine.count("stop")
        let preparesBeforeBoundary = fixture.engine.count("prepare")
        fixture.statuses.removeAll()

        // The engine reports the natural end, then takes over with the preloaded item.
        fixture.emit(.ready(attemptID: preload.attempt, duration: 120, seekability: .seekable))
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: preload.attempt))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.current.id.rawID == "b" }

        XCTAssertEqual(fixture.engine.count("stop"), stopsBeforeBoundary, "a gapless boundary issues no stop")
        XCTAssertEqual(fixture.engine.count("prepare"), preparesBeforeBoundary, "and no fresh prepare")
        XCTAssertFalse(fixture.statuses.contains(.unavailable),
                       "the boundary must not flash 'Nothing is playing' between two tracks")
        XCTAssertFalse(fixture.statuses.contains(.preparing), "nor a spinner")
        let nowPlaying = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(nowPlaying.sessionID?.rawValue, preload.session)
        XCTAssertEqual(nowPlaying.currentEntryIndex, 1)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 1)

        // The incoming session progresses on its own attempt and then preloads ITS successor.
        fixture.emit(.playbackProgressBegan(attemptID: preload.attempt, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        _ = try await fixture.waitForPreload(rawID: "c")
        XCTAssertEqual(fixture.controller.preloadLog.filter { $0 == "advanced" }.count, 1)
    }

    /// The app can be asleep for most of a pause. What was on its way when the pause began, and what is
    /// asked for during it, says nothing about the link, whether for the paused song or the one behind it.
    func testNoTransferThatMeetsAPauseIsTimed() async throws {
        let server = try ProductionPathLoopbackServer(audio: Self.shortMP3, holdStreams: true)
        addTeardownBlock { server.stop() }
        let fixture = makeFixture(tracks: ["a", "b"], serverURL: server.baseURL.absoluteString)
        fixture.engine.keepsResources = true
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let next = try await fixture.waitForPreload(rawID: "b")
        let timed = OSAllocatedUnfairLock(initialState: [0, 0]), ended = OSAllocatedUnfairLock(initialState: 0)
        let songs = try [first, next.attempt].enumerated().map { song, attempt in
            let plan = fixture.engine.commands.last { $0.attempt == attempt.rawValue }
            let resource = try XCTUnwrap(plan?.resource as? any DulcetPlaybackResourceLoading)
            XCTAssertTrue(resource.observeTransfers { _ in timed.withLock { $0[song] += 1 } })
            return resource
        }
        func read() {
            for song in songs {
                _ = song.load(.init(range: .init(start: 0, endInclusive: 4_095), requiresAudioSignature: true)) { outcome in
                    if case .loaded = outcome { ended.withLock { $0 += 1 } } else { XCTFail("\(outcome)") }
                }
            }
        }
        read()
        await fixture.waitFor { server.rangeHeaders.count == 2 }
        fixture.controller.send(.pause)
        fixture.emit(.paused(attemptID: first, position: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == false }
        server.releaseStreams()
        await fixture.waitFor { ended.withLock { $0 } == 2 }
        XCTAssertEqual(timed.withLock { $0 }, [0, 0], "on their way when the pause began")
        read()
        await fixture.waitFor { ended.withLock { $0 } == 4 }
        XCTAssertEqual(timed.withLock { $0 }, [0, 0], "asked for during the pause")
        fixture.controller.send(.play)
        read()
        await fixture.waitFor { ended.withLock { $0 } == 6 }
        XCTAssertEqual(timed.withLock { $0 }, [1, 1], "asked for with the music on again")
    }

    /// A song prepared during a pause is marked as paused with the one before it. Once it plays, its
    /// transfers count, however the music came back and whichever way it became the current one.
    func testASongPreparedDuringAPauseIsTimedOnceItPlays() async throws {
        let server = try ProductionPathLoopbackServer(audio: Self.shortMP3)
        addTeardownBlock { server.stop() }
        for way in ["Next while paused, then Play", "Next with the music on again", "the paused song's end"] {
            let fixture = makeFixture(tracks: ["a", "b", "c"], serverURL: server.baseURL.absoluteString)
            fixture.engine.keepsResources = true
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            _ = try await fixture.waitForPreload(rawID: "b")
            fixture.controller.send(.pause)
            fixture.emit(.paused(attemptID: first, position: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == false }
            let entries = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying?.queueEntries)
            fixture.controller.edit(.move(entries[2].id, toIndex: 1))
            var attempt = try await fixture.waitForPreload(rawID: "c").attempt
            fixture.engine.opens(attempt)
            func timings() async throws -> Int {
                let plan = fixture.engine.commands.last { $0.attempt == attempt.rawValue && $0.resource != nil }
                let resource = try XCTUnwrap(plan?.resource as? any DulcetPlaybackResourceLoading)
                let timed = OSAllocatedUnfairLock(initialState: 0)
                XCTAssertTrue(resource.observeTransfers { _ in timed.withLock { $0 += 1 } })
                let end: DulcetPlaybackResourceLoadOutcome = await withCheckedContinuation { ended in
                    _ = resource.load(.init(range: .init(start: 0, endInclusive: 4_095), requiresAudioSignature: true)) {
                        ended.resume(returning: $0)
                    }
                }
                guard case .loaded = end else { XCTFail("\(way): \(end)"); return 0 }
                return timed.withLock { $0 }
            }
            let during = try await timings()
            XCTAssertEqual(during, 0, "\(way): still paused")

            if way.hasPrefix("Next while paused") {
                fixture.controller.send(.next)
                attempt = try await fixture.waitForPrepare(rawID: "c", after: 1)
                fixture.controller.send(.play)
            } else {
                // The engine went on by itself: the time that moves is all the app hears of it.
                fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 2))
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == true }
                if way.hasPrefix("Next") {
                    fixture.controller.send(.next)
                    XCTAssertEqual(fixture.engine.count("take-over"), 1, way)
                } else { fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120)) }
                fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: attempt))
                XCTAssertEqual(fixture.engine.count("prepare"), 1, way)
            }
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.attemptId == attempt.rawValue }
            let after = try await timings()
            XCTAssertEqual(after, 1, way)

            // The skipped song's reads are over. One that ended by itself may still be fading out.
            let before = fixture.engine.commands.first { $0.attempt == first.rawValue && $0.resource != nil }
            let old = try XCTUnwrap(before?.resource as? any DulcetPlaybackResourceLoading)
            let end: DulcetPlaybackResourceLoadOutcome = await withCheckedContinuation { ended in
                _ = old.load(.init(range: .init(start: 0, endInclusive: 4_095), requiresAudioSignature: true)) {
                    ended.resume(returning: $0)
                }
            }
            var reads = false
            if case .loaded = end { reads = true }
            XCTAssertEqual(reads, !way.hasPrefix("Next"), "\(way): \(end)")
        }
    }

    private static let shortMP3 = (0..<100).reduce(into: Data()) { data, _ in
        data += Data([0xff, 0xfb, 0x90, 0]) + Data(count: 413)
    }

    /// A prepared song waits for its reads while the audible one needs the link. Once it is thrown away
    /// nobody listens for them, and nothing else would end them: they end at once, however it went, and so
    /// do those of the reader a FLAC has in front.
    func testASongThatIsThrownAwayWhilePreparedGivesUpWhatItWaitsFor() async throws {
        let ways: [(name: String, throwAway: (Fixture) throws -> Void)] = [
            ("an edit", { fixture in
                let entries = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying?.queueEntries)
                fixture.controller.edit(.move(entries[2].id, toIndex: 1))
            }),
            ("Sound Check", { _ in NotificationCenter.default.post(name: DulcetSoundCheckSetting.didChange, object: nil) }),
            ("another song starts", { fixture in
                let entries = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying?.queueEntries)
                fixture.controller.edit(.jump(entries[2].id))
            }),
        ]
        for way in ways {
            let fixture = makeFixture(tracks: ["a", "b", "c"])
            fixture.engine.keepsResources = true
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            let next = try await fixture.waitForPreload(rawID: "b")
            let prepared = fixture.engine.commands.last { $0.attempt == next.attempt.rawValue }?.resource
            let resource = try XCTUnwrap(prepared as? any DulcetPlaybackResourceLoading)
            resource.holdTransfers(true)
            let ended = OSAllocatedUnfairLock(initialState: [Bool]())
            let readers: [any DulcetPlaybackResourceLoading] = [resource, PaddedFLAC(resource)]
            for reader in readers {
                _ = reader.load(.init(range: .init(start: 0, endInclusive: 7), requiresAudioSignature: true)) { outcome in
                    if case .cancelled = outcome { ended.withLock { $0.append(true) } } else { ended.withLock { $0.append(false) } }
                }
            }
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(ended.withLock { $0 }, [], way.name)
            try way.throwAway(fixture)
            await fixture.waitFor { ended.withLock { $0.count } == 2 }
            XCTAssertEqual(ended.withLock { $0 }, [true, true], way.name)
        }
    }

    func testAnEditThatChangesWhatPlaysNextRemovesTheEnginePreloadAndPreloadsTheNewNext() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preloadB = try await fixture.waitForPreload(rawID: "b")

        // Through the presentation store, the route the UI uses.
        let entries = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying?.queueEntries)
        XCTAssertEqual(entries.map(\.track.id.rawID), ["a", "b", "c"])
        try XCTUnwrap(fixture.store).editQueue(.move(entries[2].id, toIndex: 1))

        await fixture.waitFor {
            fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == preloadB.attempt.rawValue }
        }
        XCTAssertEqual(
            fixture.controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID),
            ["a", "c", "b"]
        )
        let preloadC = try await fixture.waitForPreload(rawID: "c")
        XCTAssertNotEqual(preloadC.attempt, preloadB.attempt)

        // An edit that does not change what plays next leaves the preload alone.
        let discardsBefore = fixture.engine.count("discard")
        fixture.controller.edit(.playLater(fixture.addition(["b"])))
        await fixture.waitFor {
            fixture.controller.currentPresentation.nowPlaying?.queueEntries.count == 4
        }
        XCTAssertEqual(fixture.engine.count("discard"), discardsBefore)
    }

    func testAPreloadServerBusyHonoursRetryAfterAndTheBoundaryStartsFresh() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "b")

        fixture.emit(.failedBeforeStart(attemptID: preload.attempt, error: .serverBusy(retryAfter: 30)))
        await fixture.waitFor {
            fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == preload.attempt.rawValue }
        }
        XCTAssertTrue(fixture.controller.preloadLog.contains("busy"))
        XCTAssertEqual(
            fixture.controller.currentPresentation.nowPlaying?.current.id.rawID,
            "a",
            "a failed preload must not reach the current session"
        )
        XCTAssertEqual(fixture.controller.currentPresentation.status, .ready)

        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        let fresh = try await fixture.waitForPrepare(rawID: "b")
        XCTAssertNotEqual(fresh, preload.attempt, "the boundary starts b fresh, as a new attempt")

        // Retry-After is honoured: b's progress does not trigger a preload inside the 30 s window.
        let preloadsBefore = fixture.engine.count("preload")
        fixture.emit(.ready(attemptID: fresh, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: fresh, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertEqual(fixture.engine.count("preload"), preloadsBefore)
    }

    /// The server is away for a moment while the next song is already prepared: it is prepared again
    /// before its turn, after a wait that grows, and the song that plays hears nothing of it.
    func testAPreloadLostToAServerErrorIsPreparedAgainBeforeItsTurn() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        let clock = VirtualRecoveryClock()
        fixture.controller.routeRecoveryNow = { clock.now }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        var lost = try await fixture.waitForPreload(rawID: "b").attempt
        var position = 1.0
        for (failure, wait) in [(DulcetPlaybackFailure.unrecognizedServerError(code: 502), Int64(2)), (.transport, 4)] {
            fixture.emit(.ready(attemptID: lost, duration: 120, seekability: .seekable))
            let before = fixture.engine.count("preload")
            fixture.emit(.failedBeforeStart(attemptID: lost, error: failure))
            await fixture.waitFor { fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == lost.rawValue } }
            for (step, expected) in [(wait * 1_000 - 100, before), (200, before + 1)] {
                clock.advance(milliseconds: step)
                if expected == before { fixture.controller.send(.setShuffle(false)) } // other occasions wait too
                position += 1
                fixture.emit(.positionChanged(attemptID: first, mediaPosition: position,
                    monotonicTime: .init(uptimeNanoseconds: UInt64(position) * 1_000_000_000)))
                await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == Int64(position) * 1_000 }
                if expected > before { await fixture.waitFor { fixture.engine.count("preload") == expected } }
                XCTAssertEqual(fixture.engine.count("preload"), expected, "\(failure) after \(step) ms")
            }
            lost = DulcetPlaybackAttemptID(try XCTUnwrap(fixture.engine.commands.last { $0.kind == "preload" }?.attempt))
        }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.current.id.rawID, "a")
    }

    /// The engine held the preload, the current item ended, and then the preload FAILED -- so
    /// no AdvancedToPreloaded is coming. The next entry must start fresh, not leave silence under
    /// a "playing" presentation, and a Pause pressed in between holds for it.
    func testAPreloadFailingAtTheBoundaryStartsTheNextEntryFresh() async throws {
        for pauses in [false, true] {
            let fixture = makeFixture(tracks: ["a", "b"])
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            let preload = try await fixture.waitForPreload(rawID: "b")
            await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }

            let preparesBefore = fixture.engine.count("prepare")
            fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
            await fixture.waitFor { fixture.controller.preloadLog.contains("end-held") }
            // What a real player says of a song that ran out is no Pause.
            fixture.emit(.paused(attemptID: first, position: 120))
            await fixture.waitFor { !fixture.controller.wantsPlaybackConnectionRecovery }
            if pauses { fixture.controller.send(.pause) }
            fixture.emit(.failedBeforeStart(attemptID: preload.attempt, error: .transport))

            let fresh = try await fixture.waitForPrepare(rawID: "b", after: preparesBefore)
            XCTAssertNotEqual(fresh, preload.attempt)
            XCTAssertTrue(fixture.controller.preloadLog.contains("resumed-held-end"),
                          "the discard must be what restarted playback: \(fixture.controller.preloadLog)")
            XCTAssertEqual(fixture.controller.wantsPlaybackConnectionRecovery, !pauses, "a Pause between the two songs holds")
        }
    }

    /// The song's own failure says that the server is gone, or that something between answers in its place (a hotel's
    /// Wi-Fi). A tapped song stays, with Try Again; Play on a list goes on with the next one that is on this device, and
    /// plays it.
    func testASongWhoseServerIsGoneStaysWhenItWasTapped() async throws {
        for (chosen, error) in [(true, DulcetPlaybackFailure.transport), (false, .transport), (true, .tlsUntrusted)] {
            let downloads = try CacheBackedLocalDownloads(account: account(provider))
            defer { downloads.close() }
            try downloads.cache("saved")
            let fixture = makeFixture(tracks: ["remote", "saved"], downloadController: downloads)
            defer { fixture.controller.disconnect(); fixture.queue.close() }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0, chosen: chosen))
            let first = try await fixture.waitForPrepare(rawID: "remote")
            fixture.emit(.failedBeforeStart(attemptID: first, error: error))
            if chosen {
                await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
                XCTAssertEqual(fixture.controller.currentPresentation.status, .failed)
                XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.rawId, "remote")
            } else {
                _ = try await fixture.waitForPrepare(rawID: "saved")
                XCTAssertTrue(fixture.controller.wantsPlaybackConnectionRecovery, "it was started to play")
            }
        }
    }

    /// `Stopped` also follows a natural end. While a preload takes over, the ended session stays
    /// current, reading Stopped, until `AdvancedToPreloaded` -- and the lock screen already offers
    /// Play for it. A Play pressed in that gap (a remote Play, a media key, the app's own) is not
    /// Play after a stop: restarting there would discard the preload and replay the ended entry
    /// over the one about to play. It goes to the engine as a plain play, as it always did.
    func testAPlayWhileAnEndIsHeldForThePreloadDoesNotReplayTheEndedEntry() async throws {
        for press in ["remote", "app"] {
            let fixture = makeFixture(tracks: ["a", "b"])
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            let preload = try await fixture.waitForPreload(rawID: "b")
            await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }
            let endedSession = try XCTUnwrap(
                fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)

            fixture.emit(.ready(attemptID: preload.attempt, duration: 120, seekability: .seekable))
            fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Stopped" }
            // The held end is reached, or nothing below means anything.
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.phase, "Stopped", press)
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId,
                           endedSession, "\(press): the ended session is still current")
            XCTAssertTrue(fixture.controller.preloadLog.contains("in-engine"), press)

            let preparesBefore = fixture.engine.count("prepare")
            let playsBefore = fixture.engine.count("play")
            let stopsBefore = fixture.engine.count("stop")
            if press == "remote" {
                let router = try XCTUnwrap(fixture.engine.remoteRouter)
                XCTAssertTrue(router.handleRemotePlaybackCommand(.play(sessionID: .init(endedSession))), press)
            } else {
                fixture.controller.send(.play)
            }
            // A replay would prepare a again; give it the whole window to happen.
            await fixture.waitFor { fixture.engine.count("prepare") > preparesBefore }
            XCTAssertEqual(fixture.engine.count("prepare"), preparesBefore,
                           "\(press): the ended entry must not be prepared again")
            XCTAssertEqual(fixture.engine.count("discard"), 0, "\(press): the preload must not be dropped")
            XCTAssertEqual(fixture.engine.count("stop"), stopsBefore, "\(press): nor the engine stopped")
            XCTAssertFalse(fixture.controller.preloadLog.contains { $0.hasPrefix("discarded") },
                           "\(press): \(fixture.controller.preloadLog)")
            XCTAssertEqual(fixture.engine.count("play"), playsBefore + 1,
                           "\(press): the Play reaches the engine as a plain play, as before")

            fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: preload.attempt))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.current.id.rawID == "b" }
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.current.id.rawID, "b",
                           "\(press): the preload takes over")
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 1, press)
        }
    }

    /// Moves are expressed against what the app can SHOW; entries the catalog cannot name are
    /// absent there but present in the core, so the controller must map the position.
    func testAMoveAgainstAPresentationThatHidesAnEntryLandsWhereTheListShowsIt() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c", "d"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying != nil }
        // "hidden" is queued in the core but absent from the catalog, so it is not presented.
        let inserted = fixture.queue.enqueue(insertion: ApplePlaybackQueueInsertionDto(
            items: [ApplePlaybackQueueItemDto(
                providerInstanceId: fixture.tracks[0].id.providerInstanceID,
                rawId: "hidden",
                durationMilliseconds: 120_000
            )],
            sourceKind: "search", sourceRawId: nil, sourceDisplayName: "Search", mode: "playNext"
        ), allowUnavailable: false)
        fixture.controller.publish(inserted)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.entries.map(\.rawId), ["a", "hidden", "b", "c", "d"])
        let presented = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying?.queueEntries)
        XCTAssertEqual(presented.map(\.track.id.rawID), ["a", "b", "c", "d"], "the setup hides one entry")

        // Move d to presented index 2, where the list shows c. Unmapped, core index 2 would put
        // d before b (the hidden entry shifts it by one); mapped, it lands where the list shows.
        fixture.controller.edit(.move(presented[3].id, toIndex: 2))

        XCTAssertEqual(
            fixture.controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID),
            ["a", "b", "d", "c"],
            "core after: \(fixture.queue.snapshot().snapshot?.entries.map(\.rawId) ?? [])"
        )
    }

    /// The preload is registered in the core but the engine has not accepted it yet (resolution
    /// or the engine queue is slow) when the current item ends. Nothing will ever advance into
    /// it, so the core must start the next entry normally rather than wait for a boundary.
    func testAnEndBeforeThePreloadReachesTheEngineStartsTheNextEntryNormally() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.engine.holdPreloadCompletions = true
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let pending = try await fixture.waitForPreload(rawID: "b")
        XCTAssertFalse(fixture.controller.preloadLog.contains("in-engine"), "the engine has not accepted it")

        let preparesBefore = fixture.engine.count("prepare")
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        let fresh = try await fixture.waitForPrepare(rawID: "b", after: preparesBefore)
        XCTAssertNotEqual(fresh, pending.attempt)
        XCTAssertTrue(fixture.controller.preloadLog.contains("discarded:ended-before-delivery"))
        // The late acceptance of the abandoned preload must change nothing.
        fixture.engine.completeHeldPreloads()
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertFalse(fixture.controller.preloadLog.contains("in-engine"))
    }

    func testTheEndOfTheQueueKeepsTheLastTrackStoppedAndPlayReplaysIt() async throws {
        let fixture = makeFixture(tracks: ["only"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "only")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.sessionID == nil }

        let ended = fixture.controller.currentPresentation
        XCTAssertEqual(ended.status, .ready, "not 'Nothing is playing'")
        let stopped = try XCTUnwrap(ended.nowPlaying)
        XCTAssertEqual(stopped.current.id.rawID, "only")
        XCTAssertFalse(stopped.isPlaying)
        XCTAssertEqual(stopped.phase, .paused)
        XCTAssertEqual(stopped.elapsed, .zero)
        XCTAssertEqual(try XCTUnwrap(fixture.store).snapshot.state, .nowPlaying)

        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.send(.play)
        let replay = try await fixture.waitForPrepare(rawID: "only", after: preparesBefore)
        XCTAssertNotEqual(replay, first, "Play after the end is a new session and attempt")
    }

    /// Next is offered on a finished queue exactly when it can act: under repeat-all it starts
    /// the first entry as a new session, and without repeat there is nothing after the last
    /// entry, so it is disabled rather than enabled and inert.
    func testNextOnAFinishedQueueStartsTheFirstEntryUnderRepeatAllAndIsOtherwiseDisabled() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 1))
        let last = try await fixture.waitForPrepare(rawID: "b")
        fixture.emit(.ready(attemptID: last, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: last, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        fixture.emit(.endedNaturally(attemptID: last, finalPosition: 120))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.sessionID == nil }

        let finished = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(finished.current.id.rawID, "b")
        XCTAssertFalse(finished.canGoNext, "nothing follows the last entry without repeat")
        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.send(.next)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("prepare"), preparesBefore, "a disabled Next starts nothing")

        fixture.controller.send(.cycleRepeat)
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.repeatMode == .all }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.canGoNext, true)
        fixture.controller.send(.next)
        let restarted = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
        XCTAssertNotEqual(restarted, last)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0)
        XCTAssertNotNil(fixture.queue.snapshot().snapshot?.currentSession, "a new session")
    }

    /// A skip names the entry the queue moved to before its media is ready, as the system player
    /// does: title, artwork and queue position from the queue, Pause still showing, and the
    /// buffering phase left for surfaces to voice only if it lasts. Publishing nothing while the
    /// entry opened put "Loading…" and a blank cover in the mini player on every skip (OBSERVED
    /// on an iPhone, 2026-11-24).
    func testASkipNamesTheNextEntryBeforeItsMediaIsReady() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"], artwork: Data([0xFF, 0xD8, 0xFF, 0x02]))
        let store = try XCTUnwrap(fixture.store)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")

        // The very first entry is named while it opens, too.
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.phase, "Created",
                       "the entry must still be opening, or this proves nothing")
        let opening = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(opening.current.id.rawID, "a")
        XCTAssertTrue(opening.isPlaying, "Play was asked for: Pause shows while the entry opens")
        XCTAssertFalse(opening.progressBegan)
        XCTAssertEqual(fixture.artworkFetcher.requests.first?.reference.artworkKey, "cover-a",
                       "the cover is fetched as the entry opens, not once it is Ready")

        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

        let queued = try XCTUnwrap(fixture.queue.snapshot().snapshot)
        let expected = queued.entries[Int(queued.currentIndex) + 1].rawId
        XCTAssertEqual(expected, "b")
        fixture.controller.send(.next)
        let second = try await fixture.waitForPrepare(rawID: expected)

        let phase = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession?.phase)
        XCTAssertTrue(["Created", "Preparing"].contains(phase),
                      "the next entry must still be opening (\(phase)), or this proves nothing")
        XCTAssertEqual(fixture.controller.currentPresentation.status, .ready)
        let presented = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(presented.current.id.rawID, expected, "the queue's next entry, not the one that was playing")
        XCTAssertEqual(presented.sessionID?.rawValue, fixture.session(ofPrepare: second))
        XCTAssertEqual(presented.currentEntryIndex, 1)
        XCTAssertEqual(presented.phase, .buffering)
        XCTAssertTrue(presented.isPlaying, "a skip while playing keeps Pause")
        XCTAssertFalse(presented.progressBegan)
        XCTAssertEqual(presented.elapsed, .zero)

        // What the mini player reads.
        await fixture.waitFor { store.snapshot.nowPlaying?.current.id.rawID == expected }
        XCTAssertEqual(store.snapshot.nowPlaying?.current.title, "Track \(expected)")
        XCTAssertFalse(store.snapshot.playbackFailed)

        // Ready before media time moves: the same entry, and still no flash of Play.
        fixture.emit(.ready(attemptID: second, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .ready }
        let ready = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(ready.current.id.rawID, expected)
        XCTAssertTrue(ready.isPlaying)
        XCTAssertFalse(ready.progressBegan)
    }

    /// A Pause pressed after a skip and before the next entry's media opens is honoured: the entry
    /// opens paused, nothing plays, the transport offers Play, and Play then starts it. The skip
    /// offers Pause from the moment it names the entry, and the engine has no item yet to pause.
    func testAPauseWhileASkippedEntryOpensIsHonouredAndPlayStartsIt() async throws {
        try await assertAPauseWhileOpeningIsHonoured(pause: .pause)
    }

    /// The same through the toggle, which the bar's Play/Pause and a headset send.
    func testATogglePauseWhileASkippedEntryOpensIsHonouredAndPlayStartsIt() async throws {
        try await assertAPauseWhileOpeningIsHonoured(pause: .toggle)
    }

    private func assertAPauseWhileOpeningIsHonoured(pause: DulcetPlaybackControlIntent) async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

        fixture.controller.send(.next)
        let second = try await fixture.waitForPrepare(rawID: "b")
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true,
                       "the skip offers Pause while the entry opens, or this proves nothing")
        let plays = fixture.engine.count("play")
        fixture.controller.send(pause)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, false,
                       "Pause is shown taken at once")

        fixture.emit(.ready(attemptID: second, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .paused }
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(fixture.engine.count("play"), plays, "the paused entry must not start when it is ready")
        let paused = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(paused.current.id.rawID, "b")
        XCTAssertFalse(paused.isPlaying, "the transport offers Play")
        XCTAssertFalse(paused.progressBegan)

        fixture.controller.send(.play)
        await fixture.waitFor { fixture.engine.count("play") > plays }
        fixture.emit(.playbackProgressBegan(attemptID: second, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor {
            fixture.controller.currentPresentation.nowPlaying?.progressBegan == true
                && fixture.controller.currentPresentation.nowPlaying?.isPlaying == true
        }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.current.id.rawID, "b")
    }

    /// A skip changes the song, not whether it sounds (spec §14.1): paused, Next and Previous
    /// each reach their entry paused -- the presentation offers Play and the engine is never told
    /// to play -- whether they come from the app or from the lock screen and Control Center,
    /// which arrive through the engine's remote command router.
    func testASkipWhilePausedReachesTheEntryPausedFromTheAppAndTheLockScreen() async throws {
        for path in ["app", "remote"] {
            let fixture = makeFixture(tracks: ["a", "b", "c"])
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
            fixture.controller.send(.pause)
            fixture.emit(.paused(attemptID: first, position: 5))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == false }
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, false,
                           "\(path): paused before the skip, or this proves nothing")
            let plays = fixture.engine.count("play")

            try skip(.next, via: path, fixture)
            let second = try await fixture.waitForPrepare(rawID: "b")
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.current.id.rawID, "b", path)
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, false,
                           "\(path): the skip offers Play while the entry opens")
            fixture.emit(.ready(attemptID: second, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .paused }
            try await Task.sleep(for: .milliseconds(300))
            XCTAssertEqual(fixture.engine.count("play"), plays, "\(path): Next while paused must not start sound")
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, false, path)

            let prepares = fixture.engine.count("prepare")
            try skip(.previous, via: path, fixture)
            let back = try await fixture.waitForPrepare(rawID: "a", after: prepares)
            fixture.emit(.ready(attemptID: back, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .paused }
            try await Task.sleep(for: .milliseconds(300))
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.current.id.rawID, "a", path)
            XCTAssertEqual(fixture.engine.count("play"), plays, "\(path): Previous while paused must not start sound")

            // Play is the way to start: it plays the entry the skips reached.
            fixture.controller.send(.play)
            await fixture.waitFor { fixture.engine.count("play") > plays }
            XCTAssertGreaterThan(fixture.engine.count("play"), plays, path)
        }
    }

    /// `a` plays and `b` is open behind it. The player calls it ready only shortly before its turn.
    private func playingWithTheNextOpen(isReady: Bool = false) async throws
        -> (fixture: Fixture, first: DulcetPlaybackAttemptID, next: (attempt: DulcetPlaybackAttemptID, session: String)) {
        let fixture = makeFixture(tracks: ["a", "b", "c"], recordStatuses: true)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let next = try await fixture.waitForPreload(rawID: "b")
        fixture.engine.opens(next.attempt)
        if isReady { fixture.emit(.ready(attemptID: next.attempt, duration: 120, seekability: .seekable)) }
        play(fixture, first, 2...20)
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 20_000 }
        fixture.statuses.removeAll()
        return (fixture, first, next)
    }

    /// What the engine reports once it has taken the prepared song over.
    private func reportTakeOver(_ fixture: Fixture, _ first: DulcetPlaybackAttemptID, _ next: DulcetPlaybackAttemptID) {
        fixture.emit(.skipped(attemptID: first, position: 20, reason: .user))
        fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: next))
        fixture.emit(.playbackProgressBegan(attemptID: next, wallClock: Date(), mediaPosition: 0.2))
    }

    /// The song was read before Next was pressed, so nothing is asked for a second time.
    func testNextGoesOnWithThePreparedSong() async throws {
        for (path, isReady) in [("app", false), ("remote", false), ("app", true)] {
            let (fixture, first, next) = try await playingWithTheNextOpen(isReady: isReady)
            let stops = fixture.engine.count("stop")
            try skip(.next, via: path, fixture)
            XCTAssertEqual(fixture.engine.commands.last { $0.kind == "take-over" }?.attempt, next.attempt.rawValue, path)
            let shown = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
            XCTAssertEqual(shown.current.id.rawID, "b", path)
            XCTAssertEqual(shown.sessionID?.rawValue, next.session, path)
            XCTAssertEqual(shown.isPlaying, true, path)

            if !isReady { fixture.emit(.ready(attemptID: next.attempt, duration: 120, seekability: .seekable)) }
            reportTakeOver(fixture, first, next.attempt)
            let after = try await fixture.waitForPreload(rawID: "c")
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 1, "\(path): the late reports move nothing")
            XCTAssertEqual(fixture.engine.count("prepare"), 1, path)
            XCTAssertEqual(fixture.engine.count("stop"), stops, path)
            XCTAssertEqual(fixture.engine.count("take-over"), 1, path)
            XCTAssertFalse(fixture.statuses.contains(.unavailable) || fixture.statuses.contains(.preparing), path)

            // Twice quickly: nothing of the song after it is here yet, so it is opened as ever.
            try skip(.next, via: path, fixture)
            let third = try await fixture.waitForPrepare(rawID: "c", after: 1)
            XCTAssertNotEqual(third, after.attempt, path)
            XCTAssertEqual(fixture.engine.count("take-over"), 1, path)
        }
    }

    /// Taken over before the player calls it ready, and paused before that. The engine has nothing to
    /// report yet, so the button shows it by itself, and everything after it stays paused until Play.
    func testAPauseRightAfterATakeOverIsHonoured() async throws {
        for then in ["ready", "Play", "Next", "it fails"] {
            let (fixture, first, next) = try await playingWithTheNextOpen()
            fixture.controller.send(.next)
            fixture.emit(.skipped(attemptID: first, position: 20, reason: .user))
            fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: next.attempt))
            fixture.controller.send(.pause)
            XCTAssertEqual(fixture.engine.commands.last?.kind, "pause", then)
            let shown = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
            XCTAssertEqual(shown.current.id.rawID, "b", then)
            XCTAssertEqual(shown.isPlaying, false, "\(then): before the player calls it ready")
            let plays = fixture.engine.count("play")
            var song = "b", attempt = next.attempt
            switch then {
            case "Play":
                fixture.controller.send(.toggle)
                XCTAssertEqual(fixture.engine.count("play"), plays + 1)
                XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true)
                continue
            case "Next":
                fixture.controller.send(.next)
                (song, attempt) = ("c", try await fixture.waitForPrepare(rawID: "c", after: 1))
            case "it fails":
                fixture.emit(.failedBeforeStart(attemptID: next.attempt, error: .sourceUnavailable))
                (song, attempt) = ("c", try await fixture.waitForPrepare(rawID: "c", after: 1))
            default: break
            }
            fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
            try await Task.sleep(for: .milliseconds(200))
            XCTAssertEqual(fixture.engine.count("play"), plays, then)
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.current.id.rawID, song, then)
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, false, then)
        }
    }

    /// The engine takes a crossfade only for its current song, and the controller sends it once: sent
    /// before the takeover it is lost, and the song ends with a cut.
    func testTheFadeOfASongThatTookOverIsSentAfterTheTakeOver() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "x"])
        let settings = DulcetCoreListeningSettings(
            defaults: try XCTUnwrap(UserDefaults(suiteName: "dulcet.tests.takeover-fade.\(UUID().uuidString)")))
        settings.setListeningPreference(DulcetListeningPreference(autoplayEnabled: false, crossfadeSeconds: 6))
        fixture.controller.listeningSettings = settings
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        _ = try await fixture.waitForPreload(rawID: "b")
        // Between two songs of the album being played there is no fade; x is from another one.
        fixture.controller.edit(.playNext(fixture.addition(["x"])))
        let next = try await fixture.waitForPreload(rawID: "x").attempt
        fixture.engine.opens(next)
        fixture.controller.send(.next)
        reportTakeOver(fixture, first, next)
        await fixture.waitFor { fixture.engine.commands.contains { $0.kind == "crossfade" && $0.attempt == next.rawValue } }
        let kinds = fixture.engine.commands.filter { $0.attempt == next.rawValue && $0.kind != "preload" }.map(\.kind)
        XCTAssertEqual(kinds, ["take-over", "crossfade"])
    }

    func testPreviousAfterATakeOverOpensTheSongBefore() async throws {
        let (fixture, first, next) = try await playingWithTheNextOpen()
        fixture.controller.send(.next)
        reportTakeOver(fixture, first, next.attempt)
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        fixture.controller.send(.previous)
        let again = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertNotEqual(again, first)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0)
    }

    /// The song's own end and Next at the same moment are one step, not two.
    func testNextInTheMomentOfTheNaturalEndGoesOnByOneSong() async throws {
        let (fixture, first, next) = try await playingWithTheNextOpen()
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        await fixture.waitFor { fixture.controller.preloadLog.contains("end-held") }
        fixture.controller.send(.next)
        fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: next.attempt))
        fixture.emit(.playbackProgressBegan(attemptID: next.attempt, wallClock: Date(), mediaPosition: 0.2))
        _ = try await fixture.waitForPreload(rawID: "c")
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.current.id.rawID, "b")
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 1)
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
    }

    /// The prepared song is only taken over when it is the one Next goes to, is open, and the music is on.
    func testEveryOtherNextOpensTheEntryAfresh() async throws {
        let ways: [(name: String, song: String, before: (Fixture) throws -> Void)] = [
            ("an edit put another song next", "c", { fixture in
                let entries = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying?.queueEntries)
                fixture.controller.edit(.move(entries[2].id, toIndex: 1))
            }),
            ("nothing of it is here yet", "b", { $0.engine.closes() }),
            ("the engine refuses", "b", { $0.engine.refusesTakeOver = true }),
            ("paused", "b", { $0.controller.send(.pause) }),
        ]
        for way in ways {
            let (fixture, first, next) = try await playingWithTheNextOpen()
            try way.before(fixture)
            if way.name == "paused" {
                fixture.emit(.paused(attemptID: first, position: 20))
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == false }
            }
            fixture.controller.send(.next)
            let fresh = try await fixture.waitForPrepare(rawID: way.song, after: 1)
            XCTAssertNotEqual(fresh, next.attempt, way.name)
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, fresh.rawValue, way.name)
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 1, way.name)
            XCTAssertEqual(fixture.engine.count("prepare"), 2, way.name)
        }
    }

    /// The wait at the place a listener jumped to says nothing about the link, and the engine keeps the
    /// prepared song's reads back meanwhile. Later the same wait does say something.
    func testAutomaticKeepsThePreparedSongWhileAJumpWaits() async throws {
        let fixture = try await automaticFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.controller.mediaSample(first.rawValue, kbps: 10_000, total: 30_000_000)
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let next = try await fixture.waitForPreload(rawID: "b")
        fixture.controller.noteSourceRate(2000, for: fixture.tracks[1].id)
        fixture.controller.send(.seek(.seconds(80)))
        fixture.emit(.seekCompleted(attemptID: first, from: 1, to: 80))
        fixture.emit(.buffering(attemptID: first, position: 80))
        fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000)
        fixture.controller.mediaSample(first.rawValue, kbps: 780, total: 30_000_000)
        fixture.emit(.bufferingEnded(attemptID: first, position: 80))
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("discard"), 0)
        play(fixture, first, 81...83)
        fixture.emit(.buffering(attemptID: first, position: 83))
        fixture.emit(.bufferingEnded(attemptID: first, position: 83))
        await fixture.waitFor { fixture.engine.count("discard") == 1 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "discard" }?.attempt, next.attempt.rawValue)
    }

    /// The control for `testASkipWhilePausedReachesTheEntryPausedFromTheAppAndTheLockScreen`: the same
    /// skips while playing keep playing.
    func testASkipWhilePlayingKeepsPlayingFromTheAppAndTheLockScreen() async throws {
        for path in ["app", "remote"] {
            let fixture = makeFixture(tracks: ["a", "b", "c"])
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
            let plays = fixture.engine.count("play")

            try skip(.next, via: path, fixture)
            let second = try await fixture.waitForPrepare(rawID: "b")
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, true,
                           "\(path): a skip while playing keeps Pause")
            fixture.emit(.ready(attemptID: second, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.engine.count("play") > plays }
            XCTAssertGreaterThan(fixture.engine.count("play"), plays, "\(path): Next while playing plays the next entry")
        }
    }

    private func skip(_ intent: DulcetPlaybackControlIntent, via path: String, _ fixture: Fixture) throws {
        guard path == "remote" else { return fixture.controller.send(intent) }
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        let router = try XCTUnwrap(fixture.engine.remoteRouter)
        let id = DulcetPlaybackSessionID(session.playbackSessionId)
        XCTAssertTrue(router.handleRemotePlaybackCommand(intent == .next ? .next(sessionID: id) : .previous(sessionID: id)))
    }

    /// The same skip, read as the sequence of statuses the surfaces receive: none between the two
    /// tracks is the bare "preparing" that names nothing.
    func testASkipPublishesNoNamelessStatusBetweenTheTracks() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"], recordStatuses: true)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        fixture.statuses.removeAll()

        fixture.controller.send(.next)
        let second = try await fixture.waitForPrepare(rawID: "b")
        fixture.emit(.ready(attemptID: second, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: second, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor {
            fixture.controller.currentPresentation.nowPlaying?.current.id.rawID == "b"
                && fixture.controller.currentPresentation.nowPlaying?.progressBegan == true
        }

        XCTAssertFalse(fixture.statuses.isEmpty, "the skip must have published, or this proves nothing")
        XCTAssertEqual(Set(fixture.statuses), [.ready], "statuses across the skip: \(fixture.statuses)")
    }

    /// A track that fails is not a dead end: the failure names it and says whether Skip and
    /// Retry can act, Skip starts the next entry, and Retry after a failure before start is a new
    /// attempt inside the same session (spec §12.1), never a resumption of the failed attempt.
    /// The failure is the CONNECTION's, so nothing moves on its own (spec §12.12).
    func testAFailedTrackIsNamedAndSkipAndRetryStartTheRightEntries() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        XCTAssertFalse(fixture.engine.commands.contains { $0.kind == "prepare" && $0.title == "Track b" },
                       "a connection failure must not move the queue on its own")
        XCTAssertNil(fixture.controller.currentPresentation.skipNotice)

        let failure = try XCTUnwrap(fixture.controller.currentPresentation.failure)
        XCTAssertEqual(failure.track?.id.rawID, "a")
        XCTAssertTrue(failure.canSkip)
        XCTAssertTrue(failure.canRetry)
        XCTAssertEqual(try XCTUnwrap(fixture.store).snapshot.playbackFailure, failure)

        let failedSession = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)
        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.send(.retry)
        let retried = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
        XCTAssertNotEqual(retried, first, "Try Again is a new attempt")
        // ...of the SAME session (spec §12.1: a retry after FailedBeforeStart keeps the session and
        // its accumulator). Finalizing the failed session and starting another is the next-item
        // boundary, which a new attempt id alone cannot tell apart from this.
        XCTAssertEqual(fixture.session(ofPrepare: retried), failedSession,
                       "Try Again after a failure before start must keep the session")
        let retriedSession = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        XCTAssertEqual(retriedSession.playbackSessionId, failedSession)
        XCTAssertEqual(retriedSession.attemptId, retried.rawValue)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0)

        fixture.emit(.failedBeforeStart(attemptID: retried, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        let preparesBeforeSkip = fixture.engine.count("prepare")
        fixture.controller.send(.next)
        let lastAttempt = try await fixture.waitForPrepare(rawID: "b", after: preparesBeforeSkip)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 1)

        // The last entry failing has nowhere to skip to, and says so -- even as the track's own
        // failure, which would otherwise move the queue on (spec §12.12).
        fixture.emit(.failedBeforeStart(attemptID: lastAttempt, error: .sourceUnavailable))
        await fixture.waitFor { fixture.controller.currentPresentation.failure?.track?.id.rawID == "b" }
        XCTAssertEqual(fixture.controller.currentPresentation.failure?.canSkip, false)
    }

    /// A track that played and then stopped says it stopped partway, and Try Again keeps its
    /// session as any retry does (spec §12.1): a new attempt, resuming where the failure left off,
    /// so what was already heard still counts toward the one play this listen is.
    func testRetryAfterAPartialFailureKeepsTheSessionAndResumesWhereItStopped() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        let failedSession = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)
        XCTAssertEqual(fixture.engine.count("seek"), 0, "a fresh start does not seek")

        fixture.emit(.failedAfterPartial(attemptID: first, position: 40, error: .protocolViolation))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        let failure = try XCTUnwrap(fixture.controller.currentPresentation.failure)
        XCTAssertEqual(failure.track?.id.rawID, "a")
        XCTAssertTrue(failure.stoppedPartway, "the failure must be reported as stopped partway")
        XCTAssertTrue(failure.canRetry)
        XCTAssertTrue(failure.canSkip)
        // A dismissal is kept by these (§3.1), so they must name this failure and no other.
        XCTAssertEqual(failure.attemptID, first.rawValue, "the failure names the attempt that failed")
        XCTAssertEqual(failure.queueEntryID, fixture.queue.snapshot().snapshot?.entries.first?.queueEntryId)
        XCTAssertNotNil(failure.queueEntryID)

        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.send(.retry)
        let retried = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
        XCTAssertNotEqual(retried, first, "Try Again is a new attempt")
        XCTAssertEqual(fixture.session(ofPrepare: retried), failedSession,
                       "Try Again after a partial failure must keep the session")
        let retriedSession = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession)
        XCTAssertEqual(retriedSession.playbackSessionId, failedSession)
        XCTAssertEqual(retriedSession.attemptId, retried.rawValue)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0)

        fixture.emit(.ready(attemptID: retried, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.engine.count("seek") > 0 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 40,
                       "the retried attempt resumes where the failure left off")
    }

    func testResumeWithoutDurationStillPlaysWhenRestoreIsRefused() async throws {
        let fixture = makeFixture(tracks: ["a"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        fixture.emit(.failedAfterPartial(attemptID: first, position: 40, error: .protocolViolation))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        fixture.controller.send(.retry)
        let retry = try await fixture.waitForPrepare(rawID: "a", after: 1)
        let plays = fixture.engine.count("play")
        fixture.engine.rejectNextSeek = true
        fixture.emit(.ready(attemptID: retry, duration: nil, seekability: .unknown))
        await fixture.waitFor { fixture.engine.count("play") == plays + 1 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 40)
        XCTAssertEqual(fixture.engine.count("play"), plays + 1)
    }

    func testResumeSeekUsesTheLatestPlayIntent() async throws {
        try await checkResumeIntent(reset: false)
    }

    func testReplacementKeepsOneResumeRequest() async throws {
        try await checkResumeIntent(reset: true)
    }

    func testUnseekableReplacementBeforeRestoreRefusal() async throws {
        try await checkResumeIntent(reset: true, unseekable: true)
    }

    private func checkResumeIntent(reset: Bool, unseekable: Bool = false) async throws {
        for resume in [false, true] {
            let fixture = makeFixture(tracks: ["a"])
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            fixture.emit(.failedAfterPartial(attemptID: first, position: 40, error: .protocolViolation))
            await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
            fixture.engine.holdSeekCompletions = true
            fixture.controller.send(.retry)
            let retried = try await fixture.waitForPrepare(rawID: "a", after: 1)
            let plays = fixture.engine.count("play")
            fixture.emit(.ready(attemptID: retried, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.engine.count("seek") == 1 }
            XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 40)
            func observe(_ capability: DulcetPlaybackSeekability) {
                fixture.emit(.observationResynced(attemptID: retried, snapshot: .init(
                    status: .ready, mediaPosition: 0, duration: 120, seekability: capability, rate: 0)))
            }
            if unseekable {
                observe(.notSeekable)
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.seekability == .notSeekable }
                fixture.engine.refuseHeldSeek()
                await fixture.waitFor { fixture.engine.count("play") == plays + 1 }
                XCTAssertEqual(fixture.engine.count("play"), plays + 1)
                XCTAssertEqual(fixture.engine.count("seek"), 1)
                return
            }
            if reset {
                observe(.unknown)
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.seekability == .unknown }
                XCTAssertEqual(fixture.engine.count("play"), plays)
            }
            fixture.controller.send(.pause)
            if resume { fixture.controller.send(.play) }
            XCTAssertEqual(fixture.engine.count("play"), plays, "Wait for restoration before playing")
            if reset {
                observe(.seekable)
                observe(.seekable)
                await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.seekability == .seekable }
                XCTAssertEqual(fixture.engine.count("seek"), 1)
            }
            fixture.emit(.seekCompleted(attemptID: retried, from: 0, to: 40))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 40_000 }
            await Task.yield()
            XCTAssertEqual(fixture.engine.count("play") - plays, resume ? 1 : 0)
        }
    }

    /// A Play from outside the app -- the lock screen, Control Center, a headset or a keyboard's
    /// media key -- after a failure is that failure's Try Again, as the app's own Play is and as
    /// Android's is (spec §12.1, §15): a new attempt of the same session, not a bare play command
    /// addressed to an attempt that is over. It used to reach the engine as `.play` for the failed
    /// item, which AVPlayer ignores, so the system control did nothing at all.
    func testARemotePlayAfterAFailureIsTryAgain() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        let failedSession = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)

        fixture.emit(.failedAfterPartial(attemptID: first, position: 40, error: .protocolViolation))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        // A real player pauses after its item fails, and its observer can report it late. That
        // report must not take the attempt out of Failed, or there is nothing left to retry.
        fixture.emit(.paused(attemptID: first, position: 40))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase != "Failed" }
        // The failure state is reached, or nothing below means anything.
        XCTAssertEqual(fixture.controller.currentPresentation.status, .failed)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.phase, "Failed")
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId, failedSession)
        XCTAssertTrue(try XCTUnwrap(fixture.controller.currentPresentation.failure).canRetry)

        let router = try XCTUnwrap(fixture.engine.remoteRouter, "the controller must install its router")
        let preparesBefore = fixture.engine.count("prepare")
        let playsBefore = fixture.engine.count("play")
        XCTAssertTrue(router.handleRemotePlaybackCommand(.play(sessionID: .init(failedSession))),
                      "a remote Play on the failed session must be accepted")
        let retried = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
        XCTAssertNotEqual(retried, first, "a remote Play after a failure is a new attempt")
        XCTAssertEqual(fixture.session(ofPrepare: retried), failedSession,
                       "...of the same session, exactly as Try Again")
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, retried.rawValue)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0, "the failed entry, not the next")
        XCTAssertEqual(fixture.engine.count("play"), playsBefore,
                       "no bare play may be addressed to the attempt that failed")

        fixture.emit(.ready(attemptID: retried, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.engine.count("seek") > 0 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 40,
                       "the remote retry resumes where the failure left off, as Try Again does")
    }

    /// A headset's single button sends toggle, not play. After a failure nothing is playing, so
    /// toggle is Play, and Play is Try Again. Pause, by contrast, has nothing to act on and must
    /// not start anything.
    func testARemoteToggleAfterAFailureIsTryAgainAndPauseStartsNothing() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        XCTAssertEqual(fixture.controller.currentPresentation.status, .failed)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.phase, "Failed")
        let failedSession = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)
        let router = try XCTUnwrap(fixture.engine.remoteRouter, "the controller must install its router")

        let preparesBeforePause = fixture.engine.count("prepare")
        _ = router.handleRemotePlaybackCommand(.pause(sessionID: .init(failedSession)))
        await fixture.waitFor { fixture.engine.count("prepare") > preparesBeforePause }
        XCTAssertEqual(fixture.engine.count("prepare"), preparesBeforePause, "Pause must not retry")
        XCTAssertEqual(fixture.controller.currentPresentation.status, .failed)

        XCTAssertTrue(router.handleRemotePlaybackCommand(.toggle(sessionID: .init(failedSession))))
        let retried = try await fixture.waitForPrepare(rawID: "a", after: preparesBeforePause)
        XCTAssertNotEqual(retried, first)
        XCTAssertEqual(fixture.session(ofPrepare: retried), failedSession,
                       "a toggle after a failure before start keeps the session, as Try Again does")
    }

    /// The app's own Play goes the same way: one path, whichever control pressed it.
    func testTheAppsOwnPlayAfterAFailureIsTryAgain() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.phase, "Failed")
        let failedSession = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)

        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.send(.play)
        let retried = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
        XCTAssertNotEqual(retried, first)
        XCTAssertEqual(fixture.session(ofPrepare: retried), failedSession)
    }

    /// Play after a stop restarts the entry, as Android's does (spec §12.1): the engine's stop
    /// removed its item, so a bare play addressed to the stopped attempt would be refused and
    /// nothing would sound. The stopped entry is shown at rest, so Play is offered at all; Play
    /// and a toggle (a headset's one button) both start it again as a new session, resuming where
    /// the stop saved its position.
    func testPlayAfterAStopRestartsTheEntryAsANewSession() async throws {
        for press in ["play", "toggle"] {
            let fixture = makeFixture(tracks: ["a", "b"])
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
            let stoppedSession = try XCTUnwrap(
                fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)

            // What the engine's stop reports for the attempt it held.
            fixture.emit(.skipped(attemptID: first, position: 40, reason: .user))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Stopped" }
            // The stop is reached and keeps its session, or nothing below means anything.
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.phase, "Stopped", press)
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId,
                           stoppedSession, press)
            await fixture.waitFor { fixture.controller.currentPresentation.status == .ready }
            let atRest = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying,
                                       "\(press): the stopped entry is shown, so Play is offered")
            XCTAssertEqual(fixture.controller.currentPresentation.status, .ready, press)
            XCTAssertEqual(atRest.current.id.rawID, "a", press)
            XCTAssertFalse(atRest.isPlaying, press)
            XCTAssertEqual(atRest.elapsed, .seconds(40),
                           "\(press): shown where Play will resume, the position the stop saved")

            let preparesBefore = fixture.engine.count("prepare")
            let playsBefore = fixture.engine.count("play")
            fixture.controller.send(press == "play" ? .play : .toggle)
            let restarted = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
            XCTAssertNotEqual(restarted, first, "\(press): a new attempt")
            XCTAssertNotEqual(fixture.session(ofPrepare: restarted), stoppedSession,
                              "\(press): Play after Stop starts a new session, as on Android")
            XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0,
                           "\(press): the stopped entry, not the next")
            XCTAssertEqual(fixture.engine.count("play"), playsBefore,
                           "\(press): no bare play may be addressed to the stopped attempt")

            fixture.emit(.ready(attemptID: restarted, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.engine.count("seek") > 0 }
            XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 40,
                           "\(press): the restart resumes where the stop saved its position")
        }
    }

    /// A failure at the end left nothing to resume: Try Again replays the track as a new session,
    /// from the start (spec §12.1), so the second listen is a play of its own.
    func testRetryAfterAFailureAtTheEndReplaysInANewSessionFromTheStart() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        let failedSession = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)

        fixture.emit(.failedAfterPartial(attemptID: first, position: 120, error: .protocolViolation))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        XCTAssertTrue(try XCTUnwrap(fixture.controller.currentPresentation.failure).canRetry)

        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.send(.retry)
        let replay = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
        let replaySession = try XCTUnwrap(fixture.session(ofPrepare: replay))
        XCTAssertNotEqual(replaySession, failedSession, "a replay after a failure at the end is a new session")
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId, replaySession)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0, "the same entry, not the next")

        fixture.emit(.ready(attemptID: replay, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: replay, wallClock: Date(), mediaPosition: 0))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        XCTAssertEqual(fixture.engine.count("seek"), 0, "the replay starts from the beginning")
    }

    /// Every start stops the engine, and the engine's stop clears its Now Playing artwork, so a
    /// retry inside the same session must hand the artwork over again -- a session whose artwork
    /// was delivered once is not a session the engine still has artwork for.
    func testARetryInTheSameSessionDeliversItsArtworkAgain() async throws {
        let fixture = makeFixture(tracks: ["a", "b"], artwork: Data([0xFF, 0xD8, 0xFF, 0x02]))
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)
        await fixture.waitFor { fixture.engine.artwork.contains { $0.session == session } }
        XCTAssertEqual(fixture.engine.artwork.filter { $0.session == session }.count, 1,
                       "the case needs the artwork delivered once before the failure")

        fixture.emit(.failedAfterPartial(attemptID: first, position: 40, error: .protocolViolation))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.send(.retry)
        let retried = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
        XCTAssertEqual(fixture.session(ofPrepare: retried), session, "the retry keeps the session")
        fixture.emit(.ready(attemptID: retried, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: retried, wallClock: Date(), mediaPosition: 40))

        // The controller holds the cover it fetched, so the retried item carries it in its plan.
        let retriedPrepare = try XCTUnwrap(fixture.engine.commands.last {
            $0.kind == "prepare" && $0.attempt == retried.rawValue
        })
        XCTAssertEqual(retriedPrepare.artwork, Data([0xFF, 0xD8, 0xFF, 0x02]),
                       "the retried attempt's engine item must get the artwork again")
        XCTAssertEqual(fixture.engine.artwork.filter { $0.session == session }.count, 1,
                       "a cover the plan carried is not delivered a second time")
    }

    /// The only track of a repeating queue has nowhere else to go: Next would start the same
    /// failed track, so its failure offers Try Again and no Skip.
    func testTheOnlyTrackOfARepeatingQueueFailingOffersNoSkip() async throws {
        let fixture = makeFixture(tracks: ["only"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "only")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        fixture.controller.send(.cycleRepeat)
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.repeatMode == .all }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.repeatMode, .all,
                       "the case needs repeat-all on")

        fixture.emit(.failedAfterPartial(attemptID: first, position: 40, error: .sourceUnavailable))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        let failure = try XCTUnwrap(fixture.controller.currentPresentation.failure)
        XCTAssertEqual(failure.track?.id.rawID, "only")
        XCTAssertFalse(failure.canSkip, "Skip would start the failed track again")
        XCTAssertTrue(failure.canRetry)
    }

    /// Spec §12.12: the engine advances on its own into an entry it cannot decode. That failure is
    /// the track's own, so the queue moves past it as a next-item advance: the next entry starts
    /// in a session of its own, the failure line never appears for a track that is not playing,
    /// and the person is told which track was skipped.
    func testAnAutomaticAdvanceIntoAnUndecodableEntrySkipsItAndStartsTheNext() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "b")
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: preload.attempt))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentIndex == 1 }
        // The experiment is an AUTOMATIC advance: b became current through the engine's own
        // boundary, not through anything this test asked the controller for.
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId, preload.session,
                       "the case needs b current through the gapless boundary")
        XCTAssertNil(fixture.controller.currentPresentation.skipNotice, "nothing skipped yet")
        let preparesBefore = fixture.engine.count("prepare")

        fixture.emit(.failedBeforeStart(attemptID: preload.attempt, error: .undecodable))

        let third = try await fixture.waitForPrepare(rawID: "c", after: preparesBefore)
        let snapshot = try XCTUnwrap(fixture.queue.snapshot().snapshot)
        XCTAssertEqual(snapshot.currentIndex, 2, "the queue moved past b")
        let thirdSession = try XCTUnwrap(fixture.session(ofPrepare: third))
        XCTAssertNotEqual(thirdSession, preload.session, "a next-item advance: c has its own session")
        XCTAssertEqual(snapshot.currentSession?.playbackSessionId, thirdSession)
        XCTAssertFalse(fixture.queue.acceptsCommand(playbackSessionId: preload.session, requiresSeekable: false),
                       "b's session ended")
        XCTAssertNotEqual(fixture.controller.currentPresentation.status, .failed,
                          "the failure line is never left up for a track that is not playing")
        XCTAssertNil(fixture.controller.currentPresentation.failure)
        let notice = try XCTUnwrap(fixture.controller.currentPresentation.skipNotice, "the person is told")
        XCTAssertEqual(notice.title, "Track b")
        XCTAssertEqual(notice.message, "Couldn\u{2019}t play \u{201C}Track b\u{201D}. Skipped.")
        XCTAssertEqual(try XCTUnwrap(fixture.store).snapshot.playbackSkipNotice, notice)

        // c plays: the chain ended, and b is behind it in the queue like any entry passed.
        fixture.emit(.ready(attemptID: third, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: third, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        let nowPlaying = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(nowPlaying.current.id.rawID, "c")
        XCTAssertEqual(nowPlaying.queueEntries.prefix(2).map(\.track.id.rawID), ["a", "b"])
    }

    /// A notice belongs to the session that produced it: disconnecting -- which signing out does
    /// too, through account removal -- takes it away with everything else, so a later presentation
    /// never carries a skip from an account that is gone.
    func testDisconnectingClearsTheSkipNotice() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .undecodable))
        _ = try await fixture.waitForPrepare(rawID: "b")
        XCTAssertNotNil(fixture.controller.currentPresentation.skipNotice, "the case needs a notice up")

        fixture.controller.disconnect()

        XCTAssertNil(fixture.controller.currentPresentation.skipNotice)
        await fixture.waitFor { fixture.store?.snapshot.playbackSkipNotice == nil }
        XCTAssertNil(try XCTUnwrap(fixture.store).snapshot.playbackSkipNotice)
    }

    /// Reaching another server withdraws the notice too: it names a track of the queue left
    /// behind. Configuring the same server again -- a reconnect -- keeps it.
    func testConfiguringAnotherAccountClearsTheSkipNoticeAndTheSameOneKeepsIt() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .undecodable))
        _ = try await fixture.waitForPrepare(rawID: "b")
        let notice = try XCTUnwrap(fixture.controller.currentPresentation.skipNotice, "the case needs a notice up")

        fixture.controller.configure(account: account(provider))
        XCTAssertEqual(fixture.controller.currentPresentation.skipNotice, notice, "the same server keeps it")

        fixture.controller.configure(account: account("another-\(provider)"))

        XCTAssertNil(fixture.controller.currentPresentation.skipNotice)
        await fixture.waitFor { fixture.store?.snapshot.playbackSkipNotice == nil }
        XCTAssertNil(try XCTUnwrap(fixture.store).snapshot.playbackSkipNotice)
    }

    /// The person's Play reaches the core as they press it (spec §12.12 rule 4). A queue restored
    /// paused, Play pressed while its entry is still preparing -- the engine reports no `Resumed`
    /// before Ready -- then Ready and a decode failure: the next entry starts playing. The control
    /// is the same sequence with no Play, where the next entry is prepared and left paused.
    func testAPlayPressedBeforeARestoredEntryIsReadyLetsTheSkipPlayOn() async throws {
        for pressesPlay in [true, false] {
            let launched = makeFixture(tracks: ["a", "b", "c"])
            launched.controller.replaceQueueAndPlay(launched.intent(startIndex: 0))
            _ = try await launched.waitForPrepare(rawID: "a")

            // A relaunch: a new queue client and controller over the same database.
            let relaunched = makeFixture(tracks: ["a", "b", "c"])
            relaunched.controller.restorePersistedQueue(with: relaunched.tracks, catalogCoverage: .wholeLibrary)
            let restored = try await relaunched.waitForPrepare(rawID: "a")
            XCTAssertEqual(relaunched.engine.count("play"), 0, "the restore itself starts no sound")
            relaunched.emit(.preparing(attemptID: restored))
            if pressesPlay { relaunched.controller.send(.play) }
            relaunched.emit(.ready(attemptID: restored, duration: 120, seekability: .seekable))
            let playsBefore = relaunched.engine.count("play")

            relaunched.emit(.failedBeforeStart(attemptID: restored, error: .undecodable))
            let next = try await relaunched.waitForPrepare(rawID: "b")
            relaunched.emit(.ready(attemptID: next, duration: 120, seekability: .seekable))
            await relaunched.waitFor { relaunched.engine.count("play") > playsBefore }

            XCTAssertEqual(relaunched.controller.currentPresentation.skipNotice?.title, "Track a",
                           "pressesPlay=\(pressesPlay): the skip happened")
            XCTAssertEqual(relaunched.engine.count("play") - playsBefore, pressesPlay ? 1 : 0,
                           pressesPlay ? "the person pressed Play, so b starts playing"
                               : "nobody pressed Play, so b is prepared and left paused")
        }
    }

    /// An album's Play pressed while a relaunch is restoring the saved queue replaces it, at every
    /// point of the restoration: before its entry is prepared, while it prepares, once it is ready,
    /// once it is paused, and after. The restoration's late engine events and a second restore
    /// request (a screen showing more tracks) arrive after the Play, in that forced order, and
    /// neither takes the queue back (spec §14.1: recovery never applies to an existing session).
    func testAnAlbumPlayWinsOverARelaunchRestorationAtEveryStage() async throws {
        for stage in 0...5 {
            // The previous launch played a one-track queue and saved it mid-way.
            let launched = makeFixture(tracks: ["a", "b", "c", "p"])
            launched.controller.replaceQueueAndPlay(DulcetPlaybackQueueIntent(
                tracks: launched.tracks.filter { $0.id.rawID == "p" },
                sourceKind: .album,
                sourceID: DulcetProviderItemID(providerInstanceID: provider, rawID: "earlier"),
                sourceDisplayName: "Earlier",
                startIndex: 0,
                shuffle: false
            ))
            let saved = try await launched.waitForPrepare(rawID: "p")
            launched.emit(.ready(attemptID: saved, duration: 120, seekability: .seekable))
            launched.emit(.playbackProgressBegan(attemptID: saved, wallClock: Date(), mediaPosition: 1))
            launched.emit(.positionChanged(
                attemptID: saved,
                mediaPosition: 20,
                monotonicTime: DulcetMonotonicInstant(uptimeNanoseconds: 20_000_000_000)
            ))

            // The relaunch restores it, and the restoration is stopped at `stage`.
            let relaunched = makeFixture(tracks: ["a", "b", "c", "p"])
            relaunched.controller.restorePersistedQueue(with: relaunched.tracks, catalogCoverage: .partial)
            var restored: DulcetPlaybackAttemptID?
            if stage >= 1 { restored = try await relaunched.waitForPrepare(rawID: "p") }
            if stage >= 2, let restored { relaunched.emit(.preparing(attemptID: restored)) }
            if stage >= 3, let restored { relaunched.emit(.ready(attemptID: restored, duration: 120, seekability: .seekable)) }
            if stage >= 4, let restored { relaunched.emit(.paused(attemptID: restored, position: 20)) }
            if stage >= 5 { try await Task.sleep(for: .milliseconds(200)) }

            let before = relaunched.engine.commands.count
            relaunched.controller.replaceQueueAndPlay(DulcetPlaybackQueueIntent(
                tracks: relaunched.tracks.filter { $0.id.rawID != "p" },
                sourceKind: .album,
                sourceID: DulcetProviderItemID(providerInstanceID: provider, rawID: "album"),
                sourceDisplayName: "Album",
                startIndex: 0,
                shuffle: false
            ))
            // Forced after the Play: another restore request, then the restoration's late events.
            relaunched.controller.restorePersistedQueue(with: relaunched.tracks, catalogCoverage: .partial)
            if restored == nil {
                await relaunched.waitFor {
                    relaunched.engine.commands.contains { $0.kind == "prepare" && $0.title == "Track p" }
                }
                restored = relaunched.engine.commands.last { $0.kind == "prepare" && $0.title == "Track p" }?
                    .attempt.map(DulcetPlaybackAttemptID.init)
            }
            if let restored {
                relaunched.emit(.ready(attemptID: restored, duration: 120, seekability: .seekable))
                relaunched.emit(.paused(attemptID: restored, position: 20))
                relaunched.emit(.skipped(attemptID: restored, position: 20, reason: .user))
            }

            await relaunched.waitFor {
                relaunched.engine.commands.dropFirst(before).contains { $0.kind == "prepare" && $0.title == "Track a" }
            }
            let afterPlay = relaunched.engine.commands.dropFirst(before)
            let lastPrepare = afterPlay.last { $0.kind == "prepare" }
            XCTAssertEqual(lastPrepare?.title, "Track a", "stage \(stage): the album's first track is the last prepared")
            // Once, by the Play: a restore that went ahead after it would prepare it again, paused.
            XCTAssertEqual(
                afterPlay.filter { $0.kind == "prepare" && $0.title == "Track a" }.count, 1,
                "stage \(stage): only the Play prepares the album's first track; commands=\(afterPlay.map { "\($0.kind):\($0.title ?? "")" })"
            )
            let snapshot = relaunched.queue.snapshot().snapshot
            XCTAssertEqual(snapshot?.entries.map(\.rawId), ["a", "b", "c"], "stage \(stage): the album is the queue")
            XCTAssertEqual(snapshot?.currentIndex, 0, "stage \(stage)")
            guard let started = lastPrepare?.attempt.map(DulcetPlaybackAttemptID.init) else {
                XCTFail("stage \(stage): the album's first track was never prepared")
                continue
            }
            let playsBefore = relaunched.engine.count("play")
            relaunched.emit(.ready(attemptID: started, duration: 120, seekability: .seekable))
            await relaunched.waitFor { relaunched.engine.count("play") > playsBefore }
            XCTAssertGreaterThan(relaunched.engine.count("play"), playsBefore, "stage \(stage): the album plays")
            XCTAssertEqual(
                relaunched.controller.currentPresentation.nowPlaying?.current.id.rawID, "a",
                "stage \(stage): Now Playing names the album's first track"
            )
        }
    }

    /// A connection-class failure of the entry the engine advanced into stops there and is
    /// presented -- the same boundary as above, with the other side of the §12.12 rule.
    func testAnAutomaticAdvanceIntoAConnectionFailureStopsAndPresentsIt() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "b")
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: preload.attempt))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentIndex == 1 }

        fixture.emit(.failedBeforeStart(attemptID: preload.attempt, error: .engine))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }

        XCTAssertEqual(fixture.controller.currentPresentation.failure?.track?.id.rawID, "b")
        XCTAssertEqual(fixture.controller.currentPresentation.failure?.canSkip, true)
        XCTAssertFalse(fixture.engine.commands.contains { $0.kind == "prepare" && $0.title == "Track c" },
                       "the engine's own failure is not the track's: nothing skips")
        XCTAssertNil(fixture.controller.currentPresentation.skipNotice)
    }

    /// A queue edit the core refuses reports that it changed nothing, so the surface can say so.
    func testARefusedQueueEditReportsThatItChangedNothing() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        _ = try await fixture.waitForPrepare(rawID: "a")
        let current = try XCTUnwrap(fixture.queue.snapshot().snapshot?.entries.first?.queueEntryId)
        XCTAssertFalse(fixture.controller.edit(.remove(DulcetQueueEntryID(current))),
                       "the current entry cannot be removed")
        XCTAssertFalse(fixture.controller.edit(.jump(DulcetQueueEntryID("entry-never-queued"))))
        let upcoming = try XCTUnwrap(fixture.queue.snapshot().snapshot?.entries.last?.queueEntryId)
        XCTAssertTrue(fixture.controller.edit(.remove(DulcetQueueEntryID(upcoming))))
    }

    func testStreamCachedPlaybackReadsSystemArtworkOnADeviceOnlyAccount() async throws {
        let downloads = try CacheBackedLocalDownloads(account: account(provider))
        let cover = Data([0xff, 0xd8, 0xff, 0x03])
        let fixture = makeFixture(tracks: ["local"], artwork: cover, downloadController: downloads)
        defer { fixture.controller.disconnect(); fixture.queue.close(); downloads.close() }
        try downloads.cache("local")
        fixture.controller.configureOffline(account: account(provider))
        fixture.controller.setNetworkAvailable(false)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        _ = try await fixture.waitForPrepare(rawID: "local")
        await fixture.waitFor { fixture.engine.artwork.last?.data == cover }
        XCTAssertEqual(fixture.engine.artwork.last?.data, cover)
        XCTAssertEqual(fixture.artworkFetcher.requests.first?.cachedOnly, true)
    }

    func testSavedAccountReconnectLoadsThePausedSessionsRemoteOnlyCover() async throws {
        let saved = account(provider)
        let downloads = try CacheBackedLocalDownloads(account: saved)
        defer { downloads.close() }
        try downloads.cache("local")
        let cover = try XCTUnwrap(Data(base64Encoded:
            "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAEElEQVR4nGMwTZgNRAwQCgAftgTBdUWg4wAAAABJRU5ErkJggg=="))
        let fixture = makeFixture(tracks: ["local"], artwork: cover, downloadController: downloads, configuresAccount: false)
        fixture.artworkFetcher.hasCachedImage = false
        let connector = BindingSavedConnector()
        let credentials = BindingSavedCredentials(provider: provider, request: .init(
            serverURL: saved.normalizedServerURL, username: saved.username, password: saved.password,
            allowLocalHTTP: saved.allowLocalHTTP))
        let reader = DulcetLibrarySession(factory: nil)
        defer { reader.close() }
        let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
            artworkFetcher: fixture.artworkFetcher, playbackController: fixture.controller, librarySession: reader)
        var playbackAskedDuringInstallation = false
        fixture.controller.loadSystemArtwork = { [weak source] request, completion in
            guard let source else { return nil }
            if !request.cachedOnly && !source.currentSnapshot.accountConnected {
                playbackAskedDuringInstallation = true
                // An adjacent row disappearing during the same handoff must cancel before any disk or remote read.
                let row = DulcetArtworkReference(serverID: request.reference.serverID, artworkKey: "cancelled-row", isSong: true)
                source.loadArtwork(row, sizeBucket: .pixels96) { _ in XCTFail("Cancelled row delivered artwork") }?.cancel()
            }
            return source.loadArtwork(request.reference, sizeBucket: request.sizeBucket,
                cachedOnly: request.cachedOnly, completion: completion)
        }
        XCTAssertEqual(connector.requests.count, 1)
        XCTAssertEqual(source.currentSnapshot.accountConnection, .connecting)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "local")
        let session = try XCTUnwrap(fixture.session(ofPrepare: attempt))
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
        fixture.emit(.paused(attemptID: attempt, position: 20))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .paused }
        XCTAssertEqual(fixture.artworkFetcher.requests.map(\.cachedOnly), [true])
        XCTAssertNil(fixture.engine.artwork.last?.data)

        // The network path stays up throughout. Only the saved account negotiates access.
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: saved.normalizedServerURL)))
        reader.onServerConnectionChanged?(true) // The successful reader callback, after account negotiation.
        await fixture.waitFor { fixture.engine.artwork.last?.data == cover }
        XCTAssertTrue(playbackAskedDuringInstallation)
        XCTAssertTrue(source.currentSnapshot.accountConnected)
        XCTAssertFalse(fixture.artworkFetcher.requests.contains { $0.reference.artworkKey == "cancelled-row" })
        XCTAssertEqual(fixture.artworkFetcher.requests.filter { !$0.cachedOnly }.count, 1,
                       "A connected account must try the same session's missing cover remotely")
        XCTAssertEqual(fixture.engine.artwork.last?.session, session)
        XCTAssertEqual(fixture.engine.artwork.last?.data, cover)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .paused)
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
    }

    func testPausedStreamCachedSongCanRefreshItsSystemCoverWhenTheNetworkReturns() async throws {
        let downloads = try CacheBackedLocalDownloads(account: account(provider))
        let fixture = makeFixture(tracks: ["local"], artwork: Data([1, 2, 3]), downloadController: downloads)
        defer { fixture.controller.disconnect(); fixture.queue.close(); downloads.close() }
        try downloads.cache("local")
        fixture.controller.setNetworkAvailable(false)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "local")
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
        fixture.emit(.paused(attemptID: attempt, position: 20))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .paused }
        XCTAssertEqual(fixture.artworkFetcher.requests.map(\.cachedOnly), [true])
        fixture.controller.setNetworkAvailable(true)
        XCTAssertEqual(fixture.artworkFetcher.requests.map(\.cachedOnly), [true, false])
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
    }

    func testRejectedArtworkCompletionCannotReplacePausedPlayersExistingImage() async throws {
        let fixture = makeFixture(tracks: ["a"], artwork: Data([0xFF, 0xD8, 0xFF, 0x02]))
        defer { fixture.controller.disconnect(); fixture.queue.close() }
        defer { fixture.controller.disconnect(); fixture.queue.close() }
        fixture.artworkFetcher.holdReplies = true
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "a")
        let session = try XCTUnwrap(fixture.session(ofPrepare: attempt))
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
        fixture.emit(.paused(attemptID: attempt, position: 20))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .paused && !fixture.artworkFetcher.requests.isEmpty }
        XCTAssertEqual(fixture.artworkFetcher.requests.count, 1)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .paused, "The player must already be paused before rejection")
        let old = Data([0xFF, 0xD8, 0xFF, 0x01])
        fixture.engine.setNowPlayingArtwork(old, for: .init(session))
        let prepares = fixture.engine.count("prepare")
        fixture.controller.rejectServerIdentity()
        fixture.controller.setServerAvailable(true)
        fixture.artworkFetcher.releaseReplies() // deliberately delivers even after cancel
        for _ in 0..<20 { await Task.yield() }
        XCTAssertEqual(fixture.engine.artwork.count, 1, "A held remote reply must not replace the existing system image after rejection")
        XCTAssertEqual(fixture.engine.artwork.last?.data, old)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.phase, .paused)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.sessionID?.rawValue, session)
        XCTAssertEqual(fixture.engine.count("prepare"), prepares, "Quarantine must not restart the current player")
    }

    /// A skip -- from the app, the Lock Screen or Control Center -- whose next cover was fetched
    /// ahead carries it into the engine with the new item, so the system's first entry for the
    /// new song shows it. Publishing the entry without a cover and setting it at Ready left the
    /// Lock Screen blank for 1.1-1.4 s on every skip (OBSERVED on an iPhone, 2026-12-09).
    func testASkipCarriesTheNextCoverFetchedAheadIntoItsFirstEntry() async throws {
        let cover = Data([0xFF, 0xD8, 0xFF, 0x03])
        let fixture = makeFixture(tracks: ["a", "b", "c"], artwork: cover)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor {
            fixture.artworkFetcher.requests.contains { $0.reference.artworkKey == "cover-b" }
        }
        XCTAssertTrue(fixture.artworkFetcher.requests.contains { $0.reference.artworkKey == "cover-b" },
                      "the next entry's cover is fetched while the current one plays")
        // The fetcher answers on the main actor just after it is asked.
        try await Task.sleep(for: .milliseconds(100))

        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.send(.next)
        let second = try await fixture.waitForPrepare(rawID: "b", after: preparesBefore)
        let prepared = try XCTUnwrap(fixture.engine.commands.last {
            $0.kind == "prepare" && $0.attempt == second.rawValue
        })
        XCTAssertEqual(prepared.artwork, cover, "the new item reaches the engine with its cover")
        XCTAssertEqual(fixture.artworkFetcher.requests.filter { $0.reference.artworkKey == "cover-b" }.count, 1,
                       "a cover fetched ahead is not fetched again")
    }

    /// A real cover that replaces a made one reaches the playing song's system entry, and the song
    /// held ready behind it; covers the change is not about are left alone.
    func testAReplacedCoverRefreshesOnlyTheSongsItIsAbout() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"], artwork: Data([0xFF, 0xD8, 0xFF, 0x03]))
        defer { fixture.controller.disconnect(); fixture.queue.close() }
        let made = Data([0xFF, 0xD8, 0xFF, 0x07]), real = Data([0xFF, 0xD8, 0xFF, 0x08])
        var served = made
        var asked: [String] = []
        fixture.controller.loadSystemArtwork = { request, completion in
            asked.append(request.reference.artworkKey ?? "")
            completion(.loaded(served))
            return nil
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        let current = try XCTUnwrap(fixture.session(ofPrepare: first))
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preloaded = try await fixture.waitForPreload(rawID: "b").session
        await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") && asked.contains("cover-c") }
        XCTAssertEqual(fixture.engine.artwork.last { $0.session == current }?.data, made, "control: the made cover is shown")

        served = real
        asked = []
        replaceCover("cover-a", in: fixture.controller)
        XCTAssertEqual(asked, ["cover-a"])
        XCTAssertEqual(fixture.engine.artwork.last { $0.session == current }?.data, real)
        asked = []
        replaceCover("cover-b", in: fixture.controller)
        XCTAssertEqual(asked, ["cover-b"])
        XCTAssertEqual(fixture.engine.artwork.last { $0.session == preloaded }?.data, real)
        asked = []
        replaceCover("cover-elsewhere", in: fixture.controller)
        XCTAssertEqual(asked, [])
    }

    private func replaceCover(_ key: String, in controller: DulcetCorePlaybackController) {
        controller.systemArtworkWasReplaced(.init(serverID: provider, artworkKey: key, albumID: nil))
    }

    func testAListThumbnailInMemoryDoesNotStandInForTheSystemSizeCover() async throws {
        let cover = Data([0xFF, 0xD8, 0xFF, 0x05])
        let thumbnail = Data([0xFF, 0xD8, 0xFF, 0x06])
        let fixture = makeFixture(tracks: ["a", "b", "c"], artwork: cover)
        // A 256 px list thumbnail of b's cover is already in the app's memory cache.
        fixture.controller.cachedSystemArtwork = { $0.artworkKey == "cover-b" ? thumbnail : nil }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        await fixture.waitFor {
            fixture.artworkFetcher.requests.contains { $0.reference.artworkKey == "cover-b" }
        }
        XCTAssertEqual(fixture.artworkFetcher.requests.filter { $0.reference.artworkKey == "cover-b" }.map(\.sizeBucket),
                       [.pixels512], "the thumbnail does not stop the system-size cover being fetched ahead")
        try await Task.sleep(for: .milliseconds(100))

        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.send(.next)
        let second = try await fixture.waitForPrepare(rawID: "b", after: preparesBefore)
        let prepared = try XCTUnwrap(fixture.engine.commands.last {
            $0.kind == "prepare" && $0.attempt == second.rawValue
        })
        XCTAssertEqual(prepared.artwork, cover, "the skip carries the system-size cover, not the thumbnail")
    }

    func testArtworkReachesTheEngineAsValidatedBytesForItsOwnSession() async throws {
        let fixture = makeFixture(tracks: ["a", "b"], artwork: Data([0xFF, 0xD8, 0xFF, 0x01]))
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        let session = try XCTUnwrap(fixture.queue.snapshot().snapshot?.currentSession?.playbackSessionId)

        await fixture.waitFor { !fixture.engine.artwork.isEmpty }
        XCTAssertEqual(fixture.engine.artwork.first?.session, session)
        XCTAssertEqual(fixture.engine.artwork.first?.data, Data([0xFF, 0xD8, 0xFF, 0x01]))
        XCTAssertEqual(fixture.artworkFetcher.requests.first?.reference.artworkKey, "cover-a")

        // Republishing the same session does not refetch.
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        _ = try await fixture.waitForPreload(rawID: "b")
        await fixture.waitFor { fixture.artworkFetcher.requests.count >= 2 }
        XCTAssertEqual(fixture.artworkFetcher.requests.map(\.reference.artworkKey), ["cover-a", "cover-b"],
                       "one fetch per session: the current one, then the preloaded one")
    }

    func testPlayNextIntoAnEmptyPlayerStartsPlaybackAndIntoAQueueStartsNothing() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "x"])
        fixture.controller.edit(.playNext(fixture.addition(["x"])))
        let started = try await fixture.waitForPrepare(rawID: "x")

        // Still preparing -- the entry is named, its media not yet playing -- and Play Next must
        // ADD to what was just started, not replace it.
        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.edit(.playNext(fixture.addition(["a", "b"])))
        fixture.emit(.ready(attemptID: started, duration: 120, seekability: .seekable))
        await fixture.waitFor {
            fixture.controller.currentPresentation.nowPlaying?.queueEntries.count == 3
        }
        XCTAssertEqual(
            fixture.controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID),
            ["x", "a", "b"]
        )
        XCTAssertEqual(fixture.engine.count("prepare"), preparesBefore, "an edit starts nothing")
    }

    // MARK: Listening session (spec §12.13 sleep timer, §12.8 crossfade, §14.8 AutoPlay)

    /// End of track: the boundary stops instead of handing over. The next entry is prepared and
    /// never played, nothing is preloaded across the stop, and the timer is spent.
    func testASleepTimerAtTheEndOfTheTrackStopsWithTheNextEntryPreparedAndClears() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "b")

        fixture.controller.setSleepTimer(.endOfTrack)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.sleepTimer?.choice, .endOfTrack)
        await fixture.waitFor {
            fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == preload.attempt.rawValue }
        }
        XCTAssertTrue(
            fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == preload.attempt.rawValue },
            "the stop point owns the boundary: the engine must not hand over into b"
        )
        let preloadsAfterStopPoint = fixture.engine.count("preload")
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(fixture.engine.count("preload"), preloadsAfterStopPoint, "and nothing is preloaded again")

        let playsBefore = fixture.engine.count("play")
        let preparesBefore = fixture.engine.count("prepare")
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        let next = try await fixture.waitForPrepare(rawID: "b", after: preparesBefore)
        fixture.emit(.ready(attemptID: next, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.current.id.rawID == "b" }
        try await Task.sleep(for: .milliseconds(200))

        let stopped = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(stopped.current.id.rawID, "b", "the next entry waits, ready")
        XCTAssertFalse(stopped.isPlaying)
        XCTAssertEqual(fixture.engine.count("play"), playsBefore, "and is not played")
        XCTAssertNil(stopped.sleepTimer, "the timer is spent")
    }

    /// Signing out takes an end-of-track timer with it, in the core too: the next session's
    /// boundary hands over as usual instead of stopping with no timer shown.
    func testSigningOutClearsAnEndOfTrackStopPoint() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "b")
        fixture.controller.setSleepTimer(.endOfTrack)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.sleepTimer?.choice, .endOfTrack)
        await fixture.waitFor {
            fixture.engine.commands.contains { $0.kind == "discard" && $0.attempt == preload.attempt.rawValue }
        }
        let preloadsBefore = fixture.engine.count("preload")

        fixture.controller.disconnect()
        fixture.controller.configure(account: account(provider))
        let preparesBefore = fixture.engine.count("prepare")
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let replayed = try await fixture.waitForPrepare(rawID: "a", after: preparesBefore)
        fixture.emit(.ready(attemptID: replayed, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: replayed, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.engine.count("preload") > preloadsBefore }
        XCTAssertGreaterThan(fixture.engine.count("preload"), preloadsBefore, "a left-over stop point would own the boundary")
        XCTAssertNil(fixture.controller.currentPresentation.nowPlaying?.sleepTimer)
    }

    /// A timed choice fades the level through `setVolume`, pauses at the deadline and puts the
    /// level back, to the volume set in Dulcet, for the next play. Cancelling another one leaves
    /// playback alone.
    func testATimedSleepTimerFadesPausesAndRestoresTheLevel() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.sleepTimerTiming = (minute: 40, fade: 500) // 15 "minutes" = 600 ms
        fixture.controller.setOutputGain(0.25)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

        fixture.controller.setSleepTimer(.minutes15)
        let set = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying?.sleepTimer)
        XCTAssertEqual(set.choice, .minutes15)
        XCTAssertNotNil(set.endsAt, "a timed choice shows when it ends")
        XCTAssertEqual(fixture.engine.count("pause"), 0)

        await fixture.waitFor { fixture.engine.count("pause") == 1 }
        let commands = fixture.engine.commands
        let pauseIndex = try XCTUnwrap(commands.firstIndex { $0.kind == "pause" }, "the deadline pauses")
        let fade = commands[..<pauseIndex].filter { $0.kind == "volume" }.compactMap(\.position)
        XCTAssertFalse(fade.isEmpty, "the level falls before the pause")
        XCTAssertEqual(fade, fade.sorted(by: >), "and only falls")
        XCTAssertLessThan(try XCTUnwrap(fade.last), 0.25)
        let after = commands[(pauseIndex + 1)...].filter { $0.kind == "volume" }.compactMap(\.position)
        XCTAssertEqual(after, [0.25], "the level is restored once the music is paused")
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.sleepTimer == nil }
        XCTAssertNil(fixture.controller.currentPresentation.nowPlaying?.sleepTimer)

        // A second timer, cancelled before its fade, never pauses or touches the level.
        let volumesBefore = fixture.engine.count("volume")
        fixture.controller.setSleepTimer(.minutes60)
        fixture.controller.setSleepTimer(nil)
        try await Task.sleep(for: .milliseconds(400))
        XCTAssertEqual(fixture.engine.count("pause"), 1)
        XCTAssertEqual(fixture.engine.count("volume"), volumesBefore)
        XCTAssertNil(fixture.controller.currentPresentation.nowPlaying?.sleepTimer)
    }

    /// Crossfade is pushed per attempt only where the core asks for an overlap: never between
    /// two entries of the album being played, and at the join into something else.
    func testCrossfadeIsSentOnlyForABoundaryBetweenDifferentAlbums() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "x"])
        let defaults = try XCTUnwrap(UserDefaults(suiteName: "dulcet.tests.crossfade.\(UUID().uuidString)"))
        let settings = DulcetCoreListeningSettings(defaults: defaults)
        settings.setListeningPreference(DulcetListeningPreference(autoplayEnabled: false, crossfadeSeconds: 6))
        fixture.controller.listeningSettings = settings

        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        _ = try await fixture.waitForPreload(rawID: "b")
        XCTAssertEqual(fixture.engine.count("crossfade"), 0, "a and b are one album: gapless")

        // Play Next from search puts another album's track after a.
        fixture.controller.edit(.playNext(fixture.addition(["x"])))
        await fixture.waitFor { fixture.engine.count("crossfade") == 1 }
        let sent = try XCTUnwrap(fixture.engine.commands.last { $0.kind == "crossfade" })
        XCTAssertEqual(sent.attempt, first.rawValue, "for the current attempt")
        XCTAssertEqual(try XCTUnwrap(sent.position), 6, accuracy: 0.001)

        // Off again: one undo to zero for the same attempt, and nothing after that.
        settings.setListeningPreference(DulcetListeningPreference(autoplayEnabled: false, crossfadeSeconds: 0))
        await fixture.waitFor { fixture.engine.count("crossfade") == 2 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "crossfade" }?.position, 0)
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertEqual(fixture.engine.count("crossfade"), 2)
    }

    /// Play Next and Add to Queue into a playing queue are confirmed, each addition its own
    /// notice; an addition that starts an empty player is not.
    func testQueueAdditionsAreConfirmedOnlyWhenTheyJoinAQueue() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "x"])
        let store = try XCTUnwrap(fixture.store)
        store.editQueue(.playNext(fixture.addition(["x"])))
        let started = try await fixture.waitForPrepare(rawID: "x")
        XCTAssertNil(store.snapshot.queueEditConfirmation, "starting playback is its own feedback")
        fixture.emit(.ready(attemptID: started, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying != nil }

        store.editQueue(.playNext(fixture.addition(["a"])))
        await fixture.waitFor { store.snapshot.queueEditConfirmation != nil }
        let playNext = try XCTUnwrap(store.snapshot.queueEditConfirmation)
        XCTAssertEqual(playNext.placement, .playNext)
        XCTAssertEqual(playNext.trackCount, 1)
        XCTAssertEqual(playNext.title, "Track a")

        store.editQueue(.playLater(fixture.addition(["a", "b"])))
        await fixture.waitFor { store.snapshot.queueEditConfirmation?.sequence != playNext.sequence }
        let later = try XCTUnwrap(store.snapshot.queueEditConfirmation)
        XCTAssertEqual(later.placement, .addToQueue)
        XCTAssertEqual(later.trackCount, 2)
        XCTAssertGreaterThan(later.sequence, playNext.sequence)
        XCTAssertEqual(
            fixture.controller.currentPresentation.nowPlaying?.queueEntries.map(\.track.id.rawID),
            ["x", "a", "a", "b"],
            "Play Next lands after the current entry and Add to Queue at the end"
        )
    }

    /// With AutoPlay on and the queue on its last entry, the core's request is answered once.
    /// The deterministic candidate boundary answers with a successful empty search; failures
    /// have their own retry controls below.
    func testAutoplayAsksOnceWhenTheQueueRunsOutAndNotWhenItIsOff() async throws {
        let fixture = makeFixture(tracks: ["only"])
        fixture.controller.startAutoplayCandidates = { _, _, _, _, completion in
            completion(.init(tracks: [], errorKind: nil, retryAfterMilliseconds: nil))
            return HeldAutoplayOperation()
        }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: "dulcet.tests.autoplay.\(UUID().uuidString)"))
        let settings = DulcetCoreListeningSettings(defaults: defaults)
        settings.setListeningPreference(DulcetListeningPreference(autoplayEnabled: false, crossfadeSeconds: 0))
        fixture.controller.listeningSettings = settings

        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "only")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(fixture.controller.autoplayLog, [], "off asks nothing")

        settings.setListeningPreference(DulcetListeningPreference(autoplayEnabled: true, crossfadeSeconds: 0))
        let deadline = ContinuousClock.now.advanced(by: .seconds(10))
        while fixture.controller.autoplayLog.isEmpty, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        XCTAssertEqual(fixture.controller.autoplayLog, ["answered:0"], "one request, answered from the account's server")
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.queueEntries.count, 1)
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.autoplayActive, true,
                       "on, with Shuffle and Repeat off")
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(fixture.controller.autoplayLog.count, 1, "a key is answered once")
    }

    func testAutoplaySynchronousCompletionIsAccepted() async throws {
        let fixture = makeFixture(tracks: ["only", "x"])
        fixture.controller.startAutoplayCandidates = { _, _, _, _, completion in
            completion(.init(tracks: [], errorKind: nil, retryAfterMilliseconds: nil))
            return HeldAutoplayOperation()
        }
        enableAutoplay(fixture)
        try await beginAutoplayPlayback(fixture)
        XCTAssertEqual(fixture.controller.autoplayLog, ["answered:0"])
    }

    func testAutoplayCancellationReleasesTheKeyAndIgnoresTheRetiredCompletion() async throws {
        let fixture = makeFixture(tracks: ["only", "x"])
        var completions: [(DulcetCorePlaybackController.AutoplayAnswer) -> Void] = []
        var operations: [HeldAutoplayOperation] = []
        fixture.controller.startAutoplayCandidates = { _, _, _, _, completion in
            completions.append(completion)
            let operation = HeldAutoplayOperation()
            operations.append(operation)
            return operation
        }
        enableAutoplay(fixture)
        try await beginAutoplayPlayback(fixture)
        await fixture.waitFor { completions.count == 1 }
        XCTAssertEqual(completions.count, 1)
        fixture.controller.configure(account: account(provider))
        await fixture.waitFor { completions.count == 2 }
        XCTAssertEqual(completions.count, 2, "credential refresh must retry the same tail")
        XCTAssertTrue(operations[0].cancelled)
        guard completions.count == 2 else { return }
        completions[0](.init(tracks: [fixture.tracks[1]], errorKind: nil, retryAfterMilliseconds: nil))
        XCTAssertTrue(fixture.controller.autoplayLog.isEmpty, "the old answer cannot clear the new operation")
        completions[1](.init(tracks: [], errorKind: nil, retryAfterMilliseconds: nil))
        XCTAssertEqual(fixture.controller.autoplayLog, ["answered:0"])
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.entries.count, 1, "the cancelled answer appends nothing")
    }

    func testLateAutoplayCompletionCannotConsumeANewerOperationAfterSettingsAndConfigure() async throws {
        let fixture = makeFixture(tracks: ["only", "x"])
        var completions: [(DulcetCorePlaybackController.AutoplayAnswer) -> Void] = []
        fixture.controller.startAutoplayCandidates = { _, _, _, _, callback in
            completions.append(callback)
            return HeldAutoplayOperation()
        }
        enableAutoplay(fixture)
        try await beginAutoplayPlayback(fixture)
        XCTAssertEqual(completions.count, 1)
        fixture.controller.configureOffline(account: account(provider))
        let settings = try XCTUnwrap(fixture.controller.listeningSettings)
        settings.setListeningPreference(.init(autoplayEnabled: false, crossfadeSeconds: 0))
        settings.setListeningPreference(.init(autoplayEnabled: true, crossfadeSeconds: 0))
        fixture.controller.configure(account: account(provider))
        XCTAssertEqual(completions.count, 2)
        guard completions.count == 2 else { return }
        completions[0](.init(tracks: [fixture.tracks[1]], errorKind: nil, retryAfterMilliseconds: nil))
        XCTAssertTrue(fixture.controller.autoplayLog.isEmpty)
        completions[1](.init(tracks: [], errorKind: nil, retryAfterMilliseconds: nil))
        XCTAssertEqual(fixture.controller.autoplayLog, ["answered:0"])
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.entries.count, 1)
    }

    func testAutoplayAuthenticationRefusalReachesAccountStateWithoutStoppingTheTrack() async throws {
        let fixture = makeFixture(tracks: ["only"])
        var completion: ((DulcetCorePlaybackController.AutoplayAnswer) -> Void)?
        fixture.controller.startAutoplayCandidates = { _, _, _, _, callback in
            completion = callback
            return HeldAutoplayOperation()
        }
        let accountSource = DulcetAccountDataSource(
            connector: SystemTestsUnusedConnector(), playbackController: fixture.controller)
        enableAutoplay(fixture)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "only")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
        let stops = fixture.engine.count("stop")
        try XCTUnwrap(completion)(.init(tracks: nil, errorKind: "authentication", retryAfterMilliseconds: nil))
        guard case let .failed(failure) = accountSource.currentSnapshot.accountConnection else {
            return XCTFail("AutoPlay credentials refusal must reach the account connection")
        }
        XCTAssertEqual(failure.kind, .invalidCredentials)
        XCTAssertEqual(fixture.engine.count("stop"), stops)
        XCTAssertTrue(fixture.controller.currentPresentation.nowPlaying?.isPlaying == true)
    }

    func testAutoplayForbiddenStaysQuietWithoutClosingRemoteAccessOrChangingCredentials() async throws {
        let fixture = makeFixture(tracks: ["only"])
        var completions: [(DulcetCorePlaybackController.AutoplayAnswer) -> Void] = []
        fixture.controller.startAutoplayCandidates = { _, _, _, _, callback in
            completions.append(callback)
            return HeldAutoplayOperation()
        }
        var credentialFailures = 0
        fixture.controller.setAuthenticationFailureHandler { credentialFailures += 1 }
        enableAutoplay(fixture)
        try await beginAutoplayPlayback(fixture)
        try XCTUnwrap(completions.first)(.init(tracks: nil, errorKind: "forbidden", retryAfterMilliseconds: nil))
        fixture.controller.setServerAvailable(true)
        fixture.controller.setNetworkAvailable(true)
        XCTAssertEqual(credentialFailures, 0)
        XCTAssertEqual(completions.count, 1, "Permission refusal stays quiet across publications")
        XCTAssertTrue(fixture.controller.currentPresentation.nowPlaying?.isPlaying == true)
        fixture.controller.configure(account: account(provider))
        XCTAssertEqual(completions.count, 2, "Explicit accepted configuration can retry without closing remote access")
    }

    func testStaleAutoplayRefusalCannotCloseAReplacementAccountsRemoteAccess() async throws {
        for kind in ["authentication", "forbidden"] {
            let fixture = makeFixture(tracks: ["only"])
            var completion: ((DulcetCorePlaybackController.AutoplayAnswer) -> Void)?
            fixture.controller.startAutoplayCandidates = { _, _, _, _, callback in
                completion = callback
                return HeldAutoplayOperation()
            }
            var credentialFailures = 0
            fixture.controller.setAuthenticationFailureHandler { credentialFailures += 1 }
            enableAutoplay(fixture)
            try await beginAutoplayPlayback(fixture)
            let stale = try XCTUnwrap(completion)
            fixture.controller.configure(account: account("replacement-\(provider)"))
            let stops = fixture.engine.count("stop")
            stale(.init(tracks: nil, errorKind: kind, retryAfterMilliseconds: nil))
            XCTAssertEqual(credentialFailures, 0)
            XCTAssertEqual(fixture.engine.count("stop"), stops)
            XCTAssertTrue(fixture.controller.autoplayLog.isEmpty)
        }
    }

    func testAutoplayRetriesWhenAnAlreadyAvailableServerAnswersAgain() async throws {
        let fixture = makeFixture(tracks: ["only"])
        var completions: [(DulcetCorePlaybackController.AutoplayAnswer) -> Void] = []
        fixture.controller.startAutoplayCandidates = { _, _, _, _, callback in
            completions.append(callback)
            return HeldAutoplayOperation()
        }
        enableAutoplay(fixture)
        try await beginAutoplayPlayback(fixture)
        try XCTUnwrap(completions.first)(.init(tracks: nil, errorKind: "unreachable", retryAfterMilliseconds: nil))
        XCTAssertEqual(completions.count, 1)
        fixture.controller.setServerAvailable(true)
        XCTAssertEqual(completions.count, 2)
        try XCTUnwrap(completions.last)(.init(tracks: nil, errorKind: "serverBusy", retryAfterMilliseconds: 30_000))
        fixture.controller.setServerAvailable(true)
        XCTAssertEqual(completions.count, 2, "a server deadline still holds")
    }

    func testAutoplayBusyWaitsThenRetriesTheSameTail() async throws {
        try await proveAutoplayRetry(kind: "serverBusy")
    }

    func testAutoplayTransportFailureWaitsThenRetriesTheSameTail() async throws {
        try await proveAutoplayRetry(kind: "unreachable")
    }

    private func proveAutoplayRetry(kind: String) async throws {
        let fixture = makeFixture(tracks: ["only"])
        var completions: [(DulcetCorePlaybackController.AutoplayAnswer) -> Void] = []
        fixture.controller.startAutoplayCandidates = { _, _, _, _, callback in
            completions.append(callback)
            return HeldAutoplayOperation()
        }
        enableAutoplay(fixture)
        try await beginAutoplayPlayback(fixture)
        await fixture.waitFor { completions.count == 1 }
        XCTAssertEqual(completions.count, 1)
        try XCTUnwrap(completions.first)(.init(tracks: nil, errorKind: kind, retryAfterMilliseconds: 5_200))
        fixture.controller.configure(account: account(provider))
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(completions.count, 1, "configure must not bypass the server's wait")
        try await Task.sleep(for: .milliseconds(5_300))
        await fixture.waitFor { completions.count == 2 }
        XCTAssertEqual(completions.count, 2, "a failure must not consume the queue-tail key")
        if completions.count == 2 {
            completions[1](.init(tracks: [], errorKind: nil, retryAfterMilliseconds: nil))
        }
    }

    func testSettingEndOfTrackDuringAHeldHandoverStartsPausedAndSpendsTheTimer() async throws {
        let fixture = makeFixture(tracks: ["a", "b"])
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        _ = try await fixture.waitForPreload(rawID: "b")
        await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        await fixture.waitFor { fixture.controller.preloadLog.contains("end-held") }
        XCTAssertTrue(fixture.controller.preloadLog.contains("end-held"))
        let prepares = fixture.engine.count("prepare")
        let plays = fixture.engine.count("play")
        fixture.controller.setSleepTimer(.endOfTrack)
        let next = try await fixture.waitForPrepare(rawID: "b", after: prepares)
        fixture.emit(.ready(attemptID: next, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.current.id.rawID == "b" }
        XCTAssertNil(fixture.controller.currentPresentation.nowPlaying?.sleepTimer)
        XCTAssertEqual(fixture.engine.count("play"), plays)
    }

    private func beginAutoplayPlayback(_ fixture: Fixture) async throws {
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "only")
        fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 1))
        // Media time, not Play/Pause: the transport shows Pause from the moment play is asked for.
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
    }

    private func enableAutoplay(_ fixture: Fixture) {
        let suite = "dulcet-autoplay-followup-\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        addTeardownBlock { UserDefaults().removePersistentDomain(forName: suite) }
        let settings = DulcetCoreListeningSettings(defaults: defaults)
        settings.setListeningPreference(.init(autoplayEnabled: true, crossfadeSeconds: 0))
        fixture.controller.listeningSettings = settings
    }

    // MARK: Fixture

    private func atmosAccount(_ url: String) -> DulcetPlaybackAccount {
        DulcetPlaybackAccount(providerInstanceID: provider, normalizedServerURL: url,
            username: "fixture", password: "fixture-password", allowLocalHTTP: true)
    }

    // MARK: Dolby Atmos (spec §29.4)

    private func atmosSetting(_ mode: DulcetDolbyAtmosMode) -> DulcetCoreDolbyAtmos {
        let suite = "dulcet.atmos-tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        addTeardownBlock { defaults.removePersistentDomain(forName: suite) }
        let setting = DulcetCoreDolbyAtmos(defaults: defaults)
        setting.setMode(mode)
        return setting
    }

    /// A server that advertises `dulcetAtmos` v1; asking for a mix needs no other request.
    private func atmosServer() throws -> ProductionPathLoopbackServer {
        let server = try ProductionPathLoopbackServer(audio: Data([0, 1, 2, 3]))
        server.advertisesAtmos = true
        addTeardownBlock { server.stop() }
        return server
    }

    private func streamCacheCopy(only rawIDs: Set<String>? = nil) throws -> StreamCacheCopyDownloads {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("atmos-cache-\(UUID().uuidString).wav")
        try Data([0, 1, 2, 3]).write(to: file)
        addTeardownBlock { try? FileManager.default.removeItem(at: file) }
        return StreamCacheCopyDownloads(file: file, only: rawIDs)
    }

    private func prepared(_ attempt: DulcetPlaybackAttemptID, in fixture: Fixture) -> RecordedCommand? {
        fixture.engine.commands.last { ($0.kind == "prepare" || $0.kind == "preload") && $0.attempt == attempt.rawValue }
    }

    /// A stream-cache copy is held back only while the mix can be streamed: when the server's
    /// extension list cannot be read, the song plays the copy, not a remote stereo stream.
    func testAtmosPlaysTheStreamCacheCopyWhenTheExtensionReadFails() async throws {
        let fixture = makeFixture(tracks: ["a"], downloadController: try streamCacheCopy(), atmos: true)
        fixture.controller.dolbyAtmos = atmosSetting(.alwaysOn)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let attempt = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(prepared(attempt, in: fixture)?.container, .wav, "the device's copy plays")
    }

    /// The Atmos start fails because the server went away: the same song plays its cached copy.
    func testAFailedAtmosStartPlaysTheStreamCacheCopy() async throws {
        let server = try atmosServer()
        let fixture = makeFixture(tracks: ["a"], downloadController: try streamCacheCopy(), atmos: true,
                                  serverURL: server.baseURL.absoluteString)
        fixture.controller.dolbyAtmos = atmosSetting(.alwaysOn)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let atmos = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertEqual(prepared(atmos, in: fixture)?.container, .mp4, "the mix streams while the server answers")
        server.setOffline(true)
        fixture.emit(.failedBeforeStart(attemptID: atmos, error: .transport))
        let copy = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertEqual(prepared(copy, in: fixture)?.container, .wav)
        XCTAssertEqual(fixture.session(ofPrepare: copy), fixture.session(ofPrepare: atmos), "the same listen")
    }

    /// Error 70 on a resumed Atmos start: stereo starts where the Atmos start was to start.
    func testAMissingMixRestartsInStereoWhereTheStartWasToStart() async throws {
        let server = try atmosServer()
        let seed = makeFixture(tracks: ["a"], atmos: true)
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        let outgoing = try await seed.waitForPrepare(rawID: "a")
        seed.emit(.ready(attemptID: outgoing, duration: 120, seekability: .seekable))
        seed.emit(.playbackProgressBegan(attemptID: outgoing, wallClock: Date(), mediaPosition: 90))
        seed.emit(.paused(attemptID: outgoing, position: 90))
        await seed.waitFor { seed.queue.snapshot().snapshot?.currentSession?.phase == "Paused" }

        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: seed.tracks)
        defer { controller.disconnect(); queue.close() }
        controller.dolbyAtmos = atmosSetting(.alwaysOn)
        controller.configure(account: atmosAccount(server.baseURL.absoluteString))
        controller.restorePersistedQueue(with: seed.tracks, catalogCoverage: .wholeLibrary)
        await seed.waitFor { engine.count("prepare") == 1 }
        let atmos = try XCTUnwrap(engine.commands.last { $0.kind == "prepare" })
        XCTAssertEqual(atmos.container, .mp4)
        XCTAssertTrue(engine.emit(.failedBeforeStart(attemptID: .init(try XCTUnwrap(atmos.attempt)), error: .server(code: 70))))
        await seed.waitFor { engine.count("prepare") == 2 }
        let stereo = try XCTUnwrap(engine.commands.last { $0.kind == "prepare" })
        XCTAssertNotEqual(stereo.attempt, atmos.attempt)
        XCTAssertNotEqual(stereo.container, .mp4, "stereo")
        XCTAssertEqual(stereo.session, atmos.session, "the same listen")
        XCTAssertEqual(controller.routeRecoveryFailedAtMilliseconds, 90_000, "from the saved position, not the top")
    }

    /// The engine can promote a preload before it is ready: the mark waits for its own Ready.
    func testAPreloadPromotedBeforeItIsReadyShowsNoDolbyAtmosUntilItIs() async throws {
        let server = try atmosServer()
        let fixture = makeFixture(tracks: ["a", "b"], atmos: true, serverURL: server.baseURL.absoluteString)
        fixture.controller.dolbyAtmos = atmosSetting(.alwaysOn)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let next = try await fixture.waitForPreload(rawID: "b")
        XCTAssertEqual(prepared(next.attempt, in: fixture)?.container, .mp4)
        fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: next.attempt))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.attemptId == next.attempt.rawValue }
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.current.title == "Track b" }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.current.title, "Track b")
        XCTAssertNotEqual(fixture.controller.currentPresentation.nowPlaying?.audioFormat.isDolbyAtmos, true,
                          "not before the mix is ready")
        fixture.emit(.ready(attemptID: next.attempt, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.audioFormat.isDolbyAtmos == true }
        XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.audioFormat.isDolbyAtmos, true)
    }

    /// The switch in Now Playing: the song changes between the mix and stereo where it is, in the
    /// same listen, and the setting follows for the songs after it.
    func testSwitchingAtmosInNowPlayingChangesTheSongInPlace() async throws {
        for playing in [true, false] {
            let server = try atmosServer()
            let fixture = makeFixture(tracks: ["a"], atmos: true, serverURL: server.baseURL.absoluteString)
            let setting = atmosSetting(.alwaysOn)
            fixture.controller.dolbyAtmos = setting
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let mix = try await fixture.waitForPrepare(rawID: "a")
            XCTAssertEqual(prepared(mix, in: fixture)?.container, .mp4)
            fixture.emit(.ready(attemptID: mix, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: mix, wallClock: Date(), mediaPosition: 0))
            play(fixture, mix, 0...40)
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 40_000 }
            if !playing {
                fixture.controller.send(.pause)
                fixture.emit(.paused(attemptID: mix, position: 40))
                await fixture.waitFor { !fixture.controller.wantsPlaybackConnectionRecovery }
            }

            var shown: [Duration] = []
            fixture.controller.setPresentationHandler { shown.append($0.nowPlaying?.elapsed ?? .zero) }
            setting.switchPlaying(on: false)
            XCTAssertEqual(setting.mode, .off)
            let stereo = try await fixture.waitForPrepare(rawID: "a", after: 1)
            XCTAssertNotEqual(prepared(stereo, in: fixture)?.container, .mp4)
            XCTAssertEqual(fixture.session(ofPrepare: mix), fixture.session(ofPrepare: stereo), "one listen")
            fixture.emit(.ready(attemptID: stereo, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.engine.commands.contains { $0.kind == "seek" } }
            XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 40)
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.audioFormat.isDolbyAtmos == false }
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.audioFormat.isDolbyAtmos, false)
            let plays = fixture.engine.commands.drop { $0.attempt != stereo.rawValue }.contains { $0.kind == "play" }
            XCTAssertEqual(plays, playing, "it goes on as it was")
            fixture.emit(.seekCompleted(attemptID: stereo, from: 0, to: 40))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 40_000 }
            XCTAssertFalse(shown.isEmpty)
            XCTAssertEqual(shown.filter { $0 != .seconds(40) }, [], "the time row stays where it was")

            setting.switchPlaying(on: true)
            let again = try await fixture.waitForPrepare(rawID: "a", after: 2)
            XCTAssertEqual(prepared(again, in: fixture)?.container, .mp4)
            XCTAssertEqual(fixture.session(ofPrepare: mix), fixture.session(ofPrepare: again))
        }
    }

    /// The setting itself, and a song without a mix, leave what plays alone.
    func testOnlyTheSwitchInNowPlayingChangesTheSongThatPlays() async throws {
        for hasMix in [true, false] {
            let server = try atmosServer()
            let fixture = makeFixture(tracks: ["a"], atmos: hasMix, serverURL: server.baseURL.absoluteString)
            let setting = atmosSetting(.alwaysOn)
            fixture.controller.dolbyAtmos = setting
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 0))
            if hasMix { setting.setMode(.off) } else { setting.switchPlaying(on: false) }
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(fixture.engine.count("prepare"), 1)
            XCTAssertEqual(setting.mode, .off)
        }
    }

    func testAnAtmosSwitchDuringAJumpWaitsForTheJump() async throws {
        let server = try atmosServer()
        let fixture = makeFixture(tracks: ["a"], atmos: true, serverURL: server.baseURL.absoluteString)
        let setting = atmosSetting(.alwaysOn)
        fixture.controller.dolbyAtmos = setting
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let mix = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: mix, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: mix, wallClock: Date(), mediaPosition: 0))
        play(fixture, mix, 0...10)
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 10_000 }
        fixture.engine.holdSeekCompletions = true
        fixture.controller.send(.seek(.seconds(80)))
        await fixture.waitFor { fixture.engine.count("seek") == 1 }
        setting.switchPlaying(on: false)
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
        fixture.emit(.seekCompleted(attemptID: mix, from: 10, to: 80))
        let stereo = try await fixture.waitForPrepare(rawID: "a", after: 1)
        fixture.engine.holdSeekCompletions = false
        fixture.emit(.ready(attemptID: stereo, duration: 120, seekability: .seekable))
        await fixture.waitFor { fixture.engine.count("seek") == 2 }
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 80)
    }

    /// Used while the song still opens, or while its connection recovers, the switch is kept until
    /// the song is ready; it never reaches another song.
    func testAnAtmosSwitchWaitsForAnOpeningSongAndDiesWithItsListen() async throws {
        let server = try atmosServer()
        let fixture = makeFixture(tracks: ["a", "b"], atmos: true, serverURL: server.baseURL.absoluteString)
        let setting = atmosSetting(.alwaysOn)
        fixture.controller.dolbyAtmos = setting
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let mix = try await fixture.waitForPrepare(rawID: "a")
        setting.switchPlaying(on: false)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("prepare"), 1, "not while it opens")
        fixture.emit(.ready(attemptID: mix, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: mix, wallClock: Date(), mediaPosition: 0))
        let stereo = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertNotEqual(prepared(stereo, in: fixture)?.container, .mp4)

        // Asked for again while it opens, then the listener goes on to the next song.
        setting.switchPlaying(on: true)
        fixture.controller.send(.next)
        let next = try await fixture.waitForPrepare(rawID: "b", after: 2)
        XCTAssertEqual(prepared(next, in: fixture)?.container, .mp4, "the setting holds for the next song")
        fixture.emit(.ready(attemptID: next, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: next, wallClock: Date(), mediaPosition: 0))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.audioFormat.isDolbyAtmos == true }
        let prepares = fixture.engine.count("prepare")
        setting.setMode(.off)
        play(fixture, next, 0...5)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(fixture.engine.count("prepare"), prepares, "the old switch is gone")
    }

    /// A song that lost its connection and was paused before it sounded again still follows the switch.
    func testAnAtmosSwitchReachesARecoveredSongThatWasPaused() async throws {
        for pausedWhileOpening in [true, false] {
            let server = try atmosServer()
            let fixture = makeFixture(tracks: ["a"], atmos: true, serverURL: server.baseURL.absoluteString)
            fixture.controller.routeRecoverySleep = { _ in }
            let setting = atmosSetting(.alwaysOn)
            fixture.controller.dolbyAtmos = setting
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
            fixture.emit(.failedAfterPartial(attemptID: first, position: 42, error: .transport))
            let recovered = try await fixture.waitForPrepare(rawID: "a", after: 1)
            if pausedWhileOpening { fixture.controller.send(.pause) }
            fixture.emit(.ready(attemptID: recovered, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.engine.commands.last { $0.kind == "seek" }?.position == 42 }
            fixture.emit(.seekCompleted(attemptID: recovered, from: 0, to: 42))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 42_000 }

            let seeks = fixture.engine.count("seek")
            setting.switchPlaying(on: false)
            if !pausedWhileOpening {
                try await Task.sleep(for: .milliseconds(50))
                XCTAssertEqual(fixture.engine.count("prepare"), 2, "not before it sounds again")
                fixture.controller.send(.pause)
            }
            let stereo = try await fixture.waitForPrepare(rawID: "a", after: 2)
            XCTAssertNotEqual(prepared(stereo, in: fixture)?.container, .mp4)
            fixture.emit(.ready(attemptID: stereo, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.engine.count("seek") > seeks }
            XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 42)
            let plays = fixture.engine.commands.drop { $0.attempt != stereo.rawValue }.contains { $0.kind == "play" }
            XCTAssertFalse(plays, "it stays paused")
        }
    }

    /// A saved song shows its place before it is ready, and a switch made by then keeps it.
    func testAnAtmosSwitchKeepsARestoredSongsPlace() async throws {
        let url = try atmosServer().baseURL.absoluteString
        let seed = makeFixture(tracks: ["a"], atmos: true, serverURL: url)
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        let outgoing = try await seed.waitForPrepare(rawID: "a")
        seed.emit(.ready(attemptID: outgoing, duration: 120, seekability: .seekable))
        seed.emit(.playbackProgressBegan(attemptID: outgoing, wallClock: Date(), mediaPosition: 90))
        seed.emit(.paused(attemptID: outgoing, position: 90))
        await seed.waitFor { seed.queue.snapshot().snapshot?.currentSession?.phase == "Paused" }

        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: seed.tracks)
        defer { controller.disconnect(); queue.close() }
        controller.configure(account: atmosAccount(url))
        let setting = atmosSetting(.alwaysOn)
        controller.dolbyAtmos = setting
        controller.restorePersistedQueue(with: seed.tracks, catalogCoverage: .wholeLibrary)
        await seed.waitFor { engine.count("prepare") == 1 }
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.elapsed, .seconds(90), "shown where it will start")
        setting.switchPlaying(on: false)
        let first = try XCTUnwrap(engine.commands.last { $0.kind == "prepare" }?.attempt)
        engine.emit(.ready(attemptID: .init(first), duration: 120, seekability: .seekable))
        await seed.waitFor { engine.count("seek") == 1 }
        XCTAssertEqual(engine.count("prepare"), 1, "not before it has landed")
        engine.emit(.seekCompleted(attemptID: .init(first), from: 0, to: 90))
        await seed.waitFor { engine.count("prepare") == 2 }
        XCTAssertEqual(engine.count("prepare"), 2)
        let second = try XCTUnwrap(engine.commands.last { $0.kind == "prepare" }?.attempt)
        engine.emit(.ready(attemptID: .init(second), duration: 120, seekability: .seekable))
        await seed.waitFor { engine.commands.contains { $0.kind == "seek" && $0.attempt == second } }
        XCTAssertEqual(engine.commands.last { $0.kind == "seek" }?.position, 90)
    }

    /// A saved song whose stream cannot jump will play from the top, so it shows that.
    func testARestoredSongThatCannotJumpShowsTheTop() async throws {
        let seed = makeFixture(tracks: ["a"])
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        let outgoing = try await seed.waitForPrepare(rawID: "a")
        seed.emit(.ready(attemptID: outgoing, duration: 120, seekability: .seekable))
        seed.emit(.playbackProgressBegan(attemptID: outgoing, wallClock: Date(), mediaPosition: 90))
        seed.emit(.paused(attemptID: outgoing, position: 90))
        await seed.waitFor { seed.queue.snapshot().snapshot?.currentSession?.phase == "Paused" }
        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: seed.tracks)
        defer { controller.disconnect(); queue.close() }
        controller.configure(account: account(provider))
        controller.restorePersistedQueue(with: seed.tracks, catalogCoverage: .wholeLibrary)
        await seed.waitFor { engine.count("prepare") == 1 }
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.elapsed, .seconds(90))
        let attempt = try XCTUnwrap(engine.commands.last { $0.kind == "prepare" }?.attempt)
        engine.emit(.ready(attemptID: .init(attempt), duration: 120, seekability: .notSeekable))
        await seed.waitFor { controller.currentPresentation.nowPlaying?.elapsed == .zero }
        XCTAssertEqual(controller.currentPresentation.nowPlaying?.elapsed, .zero)
        XCTAssertEqual(engine.count("seek"), 0)
    }

    /// A capped stereo stream cannot jump: it is asked for from the position itself.
    func testSwitchingToACappedStereoStreamKeepsThePosition() async throws {
        let server = try atmosServer()
        let fixture = makeFixture(tracks: ["a"], atmos: true, serverURL: server.baseURL.absoluteString)
        let suite = "atmos-quality-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        addTeardownBlock { UserDefaults.standard.removePersistentDomain(forName: suite) }
        let quality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        quality.setPreference(.init(unmetered: .kbps128, metered: .kbps128))
        fixture.controller.streamingQuality = quality
        let setting = atmosSetting(.alwaysOn)
        fixture.controller.dolbyAtmos = setting
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let mix = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: mix, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: mix, wallClock: Date(), mediaPosition: 0))
        play(fixture, mix, 0...90)
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 90_000 }
        var shown: [Duration] = []
        fixture.controller.setPresentationHandler { shown.append($0.nowPlaying?.elapsed ?? .zero) }
        setting.switchPlaying(on: false)
        let stereo = try await fixture.waitForPrepare(rawID: "a", after: 1)
        fixture.emit(.ready(attemptID: stereo, duration: 30, seekability: .notSeekable))
        fixture.emit(.playbackProgressBegan(attemptID: stereo, wallClock: Date(), mediaPosition: 0))
        fixture.emit(.positionChanged(attemptID: stereo, mediaPosition: 1, monotonicTime: .init(uptimeNanoseconds: 200_000_000_000)))
        await fixture.waitFor { (fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds ?? 0) >= 91_000 }
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.positionMilliseconds, 91_000)
        XCTAssertEqual(shown.filter { $0 < .seconds(90) }, [], "the time row never drops back")
    }

    /// A preload is a guess about the next song: its failure falls back for that song only and
    /// says nothing about the server. B's Atmos preload fails on the network while A plays, B
    /// plays its cached copy, and C -- which the device does not have -- is still streamed.
    func testAFailedAtmosPreloadFallsBackForThatSongOnlyAndLeavesTheServerAvailable() async throws {
        let server = try atmosServer()
        let fixture = makeFixture(tracks: ["a", "b", "c", "d"], downloadController: try streamCacheCopy(only: ["b"]),
                                  atmos: true, serverURL: server.baseURL.absoluteString)
        fixture.controller.dolbyAtmos = atmosSetting(.alwaysOn)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let atmos = try await fixture.waitForPreload(rawID: "b")
        XCTAssertEqual(prepared(atmos.attempt, in: fixture)?.container, .mp4)
        fixture.emit(.failedBeforeStart(attemptID: atmos.attempt, error: .transport))
        let copy = try await fixture.waitForPreload(rawID: "b", after: 1)
        XCTAssertEqual(prepared(copy.attempt, in: fixture)?.container, .wav, "B plays the device's copy")
        fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: copy.attempt))
        await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.attemptId == copy.attempt.rawValue }
        fixture.emit(.ready(attemptID: copy.attempt, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: copy.attempt, wallClock: Date(), mediaPosition: 1))
        let next = try await fixture.waitForPreload(rawID: "c")
        XCTAssertEqual(prepared(next.attempt, in: fixture)?.container, .mp4, "C streams from the server")
        XCTAssertFalse(fixture.engine.commands.contains { $0.title == "Track d" }, "C is not skipped")
    }

    /// A capped, non-seekable stereo replacement asks the server for the saved position through
    /// the stream's time offset, and its clock reads from there.
    func testACappedStereoReplacementStartsAtTheSavedPositionThroughTheServerOffset() async throws {
        let server = try atmosServer()
        let seed = makeFixture(tracks: ["a"], sourceContainer: .flac, atmos: true)
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        let outgoing = try await seed.waitForPrepare(rawID: "a")
        seed.emit(.ready(attemptID: outgoing, duration: 120, seekability: .seekable))
        seed.emit(.playbackProgressBegan(attemptID: outgoing, wallClock: Date(), mediaPosition: 90))
        seed.emit(.paused(attemptID: outgoing, position: 90))
        await seed.waitFor { seed.queue.snapshot().snapshot?.currentSession?.phase == "Paused" }

        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: seed.tracks)
        defer { controller.disconnect(); queue.close() }
        let qualitySuite = "atmos-capped-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: qualitySuite))
        defer { defaults.removePersistentDomain(forName: qualitySuite) }
        let quality = DulcetCoreStreamingQuality(defaults: defaults, monitorsNetwork: false)
        quality.setNetwork(.metered)
        quality.setPreference(DulcetStreamingQualityPreference(unmetered: .original, metered: .kbps96))
        controller.streamingQuality = quality
        controller.dolbyAtmos = atmosSetting(.alwaysOn)
        controller.configure(account: atmosAccount(server.baseURL.absoluteString))
        controller.restorePersistedQueue(with: seed.tracks, catalogCoverage: .wholeLibrary)
        await seed.waitFor { engine.count("prepare") == 1 }
        let atmos = try XCTUnwrap(engine.commands.last { $0.kind == "prepare" })
        XCTAssertEqual(atmos.container, .mp4, "the cap does not apply to the mix")
        let reads = server.requestPaths.filter { $0.contains("getOpenSubsonicExtensions") }.count
        XCTAssertTrue(engine.emit(.failedBeforeStart(attemptID: .init(try XCTUnwrap(atmos.attempt)), error: .server(code: 70))))
        await seed.waitFor { engine.count("prepare") == 2 }
        let stereo = try XCTUnwrap(engine.commands.last { $0.kind == "prepare" })
        XCTAssertEqual(stereo.container, .mp3, "a capped stereo stream")
        XCTAssertGreaterThan(server.requestPaths.filter { $0.contains("getOpenSubsonicExtensions") }.count, reads,
            "the offset path asks whether the server offers transcodeOffset")
        let attempt = DulcetPlaybackAttemptID(try XCTUnwrap(stereo.attempt))
        XCTAssertTrue(engine.emit(.ready(attemptID: attempt, duration: 30, seekability: .seekable)))
        XCTAssertTrue(engine.emit(.playbackProgressBegan(attemptID: attempt, wallClock: Date(), mediaPosition: 1)))
        await seed.waitFor { queue.snapshot().snapshot?.currentSession?.positionMilliseconds == 91_000 }
        XCTAssertEqual(queue.snapshot().snapshot?.currentSession?.positionMilliseconds, 91_000,
            "the stream starts at 90 s, so its first second is 91 s")
        XCTAssertEqual(engine.count("seek"), 0, "no seek into a transcode")
    }

    /// Error 70 on the next song's preload: remembered at once, and the preload is made again in
    /// stereo while the current song plays on.
    func testAMissingMixOnThePreloadRebuildsItInStereoAtOnce() async throws {
        let server = try atmosServer()
        let fixture = makeFixture(tracks: ["a", "b"], atmos: true, serverURL: server.baseURL.absoluteString)
        fixture.controller.dolbyAtmos = atmosSetting(.alwaysOn)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let atmos = try await fixture.waitForPreload(rawID: "b")
        XCTAssertEqual(prepared(atmos.attempt, in: fixture)?.container, .mp4)
        fixture.emit(.failedBeforeStart(attemptID: atmos.attempt, error: .server(code: 70)))
        let stereo = try await fixture.waitForPreload(rawID: "b", after: 1)
        XCTAssertNotEqual(stereo.attempt, atmos.attempt)
        XCTAssertNotEqual(prepared(stereo.attempt, in: fixture)?.container, .mp4)
        XCTAssertEqual(fixture.engine.count("prepare"), 1, "the current song plays on")
    }

    private func account(_ providerInstanceID: String) -> DulcetPlaybackAccount {
        DulcetPlaybackAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: "http://127.0.0.1:9",
            username: "fixture",
            password: "fixture-password",
            allowLocalHTTP: true
        )
    }

    /// A healthy queue and a local asset cannot bypass failed submitted-play persistence.
    /// The injected result comes from the real facade with an unavailable database; only the
    /// delivery configuration fails, so a queue failure cannot mask unsafe engine preparation.
    /// The app opens with a song selected that isn't on this device, and the server doesn't let it
    /// in. Play names the song and says it didn't play; it once did nothing at all.
    func testPlayAfterARelaunchWithoutTheServerSaysTheSongDidNotPlay() async throws {
        let seed = makeFixture(tracks: ["a", "b"])
        seed.controller.replaceQueueAndPlay(seed.intent(startIndex: 0))
        _ = try await seed.waitForPrepare(rawID: "a")

        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let engine = RecordingCommandEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: seed.tracks)
        defer { controller.disconnect(); queue.close() }
        controller.configureOffline(account: account(provider))
        controller.restorePersistedQueue(with: seed.tracks, catalogCoverage: .wholeLibrary)
        let selected = try XCTUnwrap(queue.snapshot().snapshot)
        XCTAssertEqual(selected.entries[Int(selected.currentIndex)].rawId, "a", "control: the song is selected")
        XCTAssertNil(selected.currentSession, "control: and hasn't begun")

        controller.send(.play)
        XCTAssertEqual(controller.currentPresentation.status, .failed)
        XCTAssertEqual(controller.currentPresentation.failure?.track?.id.rawID, "a")
        XCTAssertEqual(controller.currentPresentation.failure?.canRetry, true)
        XCTAssertEqual(engine.count("prepare"), 0)
    }

    func testOfflinePersistenceFailureBlocksLocalPlaybackUntilReconnect() async throws {
        let track = DulcetTrack(
            id: DulcetProviderItemID(providerInstanceID: provider, rawID: "offline-persistence"),
            title: "Offline persistence fixture", credits: [], albumTitle: "Local album",
            duration: .seconds(120), sourceContainer: .mp3, mediaSourceID: nil,
            artwork: DulcetArtwork(seed: "offline-persistence", palette: .indigoCoral)
        )
        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        let unavailableDatabase = ApplePlaybackQueueClient(databaseName: "")
        defer { queue.close(); unavailableDatabase.close() }
        XCTAssertNil(queue.snapshot().errorKind, "control: queue storage remains usable")
        let failure = unavailableDatabase.configureOfflineDelivery()
        XCTAssertFalse(failure.configured)
        XCTAssertEqual(failure.errorKind, "persistence")
        let engine = RecordingCommandEngine()
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-local-\(UUID().uuidString)")
        try Data([0xff, 0xfb, 0x90, 0x00]).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let downloads = PersistenceFailureDownloads(file: file)
        var configurationAttempts = 0
        let controller = DulcetCorePlaybackController(
            queueClient: queue, engine: engine, catalog: [], downloadController: downloads,
            configureOfflineDelivery: {
                configurationAttempts += 1
                return failure
            }
        )
        let savedAccount = account(provider)
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(
            connector: SystemTestsUnusedConnector(), playbackController: controller
        ))
        store.selectDestination(.nowPlaying)
        let play = DulcetPlaybackQueueIntent(
            tracks: [track], sourceKind: .album,
            sourceID: DulcetProviderItemID(providerInstanceID: provider, rawID: "local-album"),
            sourceDisplayName: "Local album", startIndex: 0, shuffle: false
        )

        controller.configureOffline(account: savedAccount)
        XCTAssertEqual(configurationAttempts, 1, "the failure must actually be injected")
        controller.replaceQueueAndPlay(play)
        await Task.yield()
        XCTAssertEqual(engine.count("prepare"), 0, "offline audio must not start without durable plays")
        XCTAssertEqual(controller.currentPresentation.status, .failed)
        XCTAssertEqual(store.snapshot.state, .nowPlayingFailed, "Play must expose the failure to the person")

        // The same healthy queue/asset can prepare after explicit connected configuration.
        // No Ready/progress events are emitted, so this control sends no scrobble or stream.
        let preparesBeforeReconnect = engine.count("prepare")
        let assetsBeforeReconnect = downloads.assetRequests
        controller.configure(account: savedAccount)
        XCTAssertEqual(configurationAttempts, 1, "Reconnect uses the unchanged online configuration")
        controller.replaceQueueAndPlay(play)
        let deadline = ContinuousClock.now.advanced(by: .seconds(3))
        while engine.count("prepare") == preparesBeforeReconnect, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTAssertEqual(engine.count("prepare"), preparesBeforeReconnect + 1, "control: local playback is otherwise usable")
        XCTAssertEqual(downloads.assetRequests, assetsBeforeReconnect + 1)

        // Failure while replacing a configured session must stop its existing engine item too.
        let stops = engine.count("stop")
        controller.configureOffline(account: savedAccount)
        XCTAssertEqual(configurationAttempts, 2)
        XCTAssertEqual(engine.count("stop"), stops + 1)
        let commandsAfterStop = engine.commands.count
        controller.send(.play)
        controller.replaceQueueAndPlay(play)
        await Task.yield()
        XCTAssertEqual(engine.commands.count, commandsAfterStop, "neither resume nor a new Play can bypass the failure")
        XCTAssertEqual(controller.currentPresentation.status, .failed)
        XCTAssertEqual(store.snapshot.state, .nowPlayingFailed)
    }

    func testExplicitRetryReprobesAfterPassiveLocalOnlyFiltering() async throws {
        let fixture = makeFixture(tracks: ["a", "b"], downloadController: EmptyLocalDownloads())
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        let session = try XCTUnwrap(fixture.session(ofPrepare: first))
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0)
        let failure = try XCTUnwrap(fixture.controller.currentPresentation.failure)
        XCTAssertTrue(failure.canRetry, "The actual failure UI must offer the deliberate retry")
        XCTAssertFalse(failure.canSkip,
                       "Passive continuation must not try another remote-only item while the server is absent")
        XCTAssertEqual(fixture.engine.count("prepare"), 1)

        fixture.controller.send(.retry)
        let retried = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertNotEqual(retried, first)
        XCTAssertEqual(fixture.session(ofPrepare: retried), session,
                       "A deliberate retry still belongs to the interrupted listen")
    }

    func testANewSongAfterAFailedStartAsksTheServerAgain() async throws {
        let downloads = EmptyLocalDownloads()
        let fixture = makeFixture(tracks: ["a", "b"], downloadController: downloads)
        var checks = 0
        fixture.controller.onPlaybackGaveUpOnServer = { checks += 1 }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        XCTAssertEqual(checks, 1, "Nothing else asks the server again while the network path stays up")

        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 1))
        let second = try await fixture.waitForPrepare(rawID: "b", after: 1)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.entries.count, 2)
        XCTAssertEqual(downloads.acceptsLowerQuality.first, false)
        XCTAssertEqual(downloads.acceptsLowerQuality.last, true, "Any copy on the device comes before asking")
        fixture.emit(.failedBeforeStart(attemptID: second, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }

        let row = try XCTUnwrap(fixture.queue.snapshot().snapshot?.entries.first)
        XCTAssertTrue(fixture.controller.edit(.jump(DulcetQueueEntryID(row.queueEntryId))))
        _ = try await fixture.waitForPrepare(rawID: "a", after: 2)

        fixture.controller.setNetworkAvailable(false)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 1))
        await Task.yield()
        XCTAssertEqual(fixture.engine.count("prepare"), 3, "Without a network there is no server to ask")
    }

    /// Its plan came from before the password changed; without this the player couldn't say why, until some page read something.
    func testASongTheServerRefusesAsksWhetherTheSignInStillHolds() async throws {
        for (failure, asked) in [(DulcetPlaybackFailure.authentication, 1), (.sourceUnavailable, 0)] {
            let fixture = makeFixture(tracks: ["a"], downloadController: EmptyLocalDownloads())
            var checks = 0
            fixture.controller.onPlaybackGaveUpOnServer = { checks += 1 }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let attempt = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.failedBeforeStart(attemptID: attempt, error: failure))
            await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
            XCTAssertEqual(checks, asked, "\(failure)")
        }
    }

    func testExplicitRetryWaitsOfflineAndStartsWhenTheNetworkReturns() async throws {
        let fixture = makeFixture(tracks: ["a"], downloadController: EmptyLocalDownloads())
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        fixture.controller.setNetworkAvailable(false)
        fixture.controller.send(.retry)
        let waiting = try XCTUnwrap(fixture.controller.currentPresentation.nowPlaying)
        XCTAssertEqual(waiting.phase, .buffering)
        XCTAssertTrue(waiting.isPlaying)
        XCTAssertFalse(waiting.progressBegan)
        XCTAssertEqual(fixture.engine.count("prepare"), 1)

        fixture.controller.setNetworkAvailable(true)
        let retried = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertNotEqual(retried, first)
        XCTAssertEqual(fixture.session(ofPrepare: retried), fixture.session(ofPrepare: first))
    }

    func testExplicitRetryCannotOpenASavedDeviceOnlyAccountWire() async throws {
        let fixture = makeFixture(tracks: ["a"], downloadController: EmptyLocalDownloads())
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        fixture.controller.configureOffline(account: account(provider))
        fixture.controller.setNetworkAvailable(true)
        fixture.controller.send(.retry)
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(fixture.engine.count("prepare"), 1,
                       "OS connectivity does not authorize a saved account's server contact")
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentSession?.attemptId, first.rawValue)
    }

    func testAStaleFailureCannotDisableANewerRemoteAttemptWithLocalPlaybackEnabled() async throws {
        let fixture = makeFixture(tracks: ["a", "b", "c"], downloadController: EmptyLocalDownloads())
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let old = try await fixture.waitForPrepare(rawID: "a")
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 1))
        _ = try await fixture.waitForPrepare(rawID: "b", after: 1)
        fixture.emit(.failedBeforeStart(attemptID: old, error: .transport))
        // The event listener dispatches to the main actor; allow the obsolete report to arrive
        // before Next asks the core whether the next remote item is still eligible.
        try await Task.sleep(for: .milliseconds(50))
        let before = fixture.engine.count("prepare")
        fixture.controller.send(.next)
        _ = try await fixture.waitForPrepare(rawID: "c", after: before)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 2)
    }

    func testFailedPreloadCannotDisableFreshRemoteContinuationWithLocalPlaybackEnabled() async throws {
        let fixture = makeFixture(tracks: ["a", "b"], downloadController: EmptyLocalDownloads())
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "b")
        await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }
        let before = fixture.engine.count("prepare")
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        fixture.emit(.failedBeforeStart(attemptID: preload.attempt, error: .transport))
        let fresh = try await fixture.waitForPrepare(rawID: "b", after: before)
        XCTAssertNotEqual(fresh, preload.attempt)
        XCTAssertTrue(fixture.controller.preloadLog.contains("resumed-held-end"))
    }

    func testCachedRetryKeepsServerLossFilteringForPreloadAndNext() async throws {
        try await assertCachedRetryKeepsServerLossFiltering(naturalCompletion: false)
    }

    func testCachedRetryKeepsServerLossFilteringForNaturalCompletion() async throws {
        try await assertCachedRetryKeepsServerLossFiltering(naturalCompletion: true)
    }

    private func assertCachedRetryKeepsServerLossFiltering(naturalCompletion: Bool) async throws {
        let downloads = try CacheBackedLocalDownloads(account: account(provider))
        defer { downloads.close() }
        let fixture = makeFixture(tracks: ["a", "b", "c"], sourceContainer: .wav,
                                  downloadController: downloads)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        let session = try XCTUnwrap(fixture.session(ofPrepare: first))
        // Complete the same stream while its original remote attempt remains active. These are
        // validated cache rows in the queue's actual database, not a fake availability predicate.
        try downloads.cache("a")
        try downloads.cache("c")
        XCTAssertNil(downloads.client.localPlaybackPlan(rawId: "b").plan)
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        let looked = downloads.localAssetIDs.count
        fixture.controller.send(.retry)
        let retried = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertEqual(fixture.session(ofPrepare: retried), session)
        XCTAssertEqual(Array(downloads.localAssetIDs.dropFirst(looked)), ["a"], "Retry must actually select the validated cache")
        fixture.emit(.ready(attemptID: retried, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: retried, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "c")
        await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }
        if naturalCompletion {
            fixture.emit(.endedNaturally(attemptID: retried, finalPosition: 120))
            fixture.emit(.advancedToPreloaded(oldAttemptID: retried, newAttemptID: preload.attempt))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentIndex == 2 }
        } else {
            fixture.controller.send(.next)
            _ = try await fixture.waitForPrepare(rawID: "c", after: 2)
        }
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 2)
        XCTAssertFalse(fixture.engine.commands.contains {
            ($0.kind == "prepare" || $0.kind == "preload") && $0.title == "Track b"
        }, "Local retry progress must not advertise recovery and select the remote-only successor")
    }

    func testExplicitRetryWithMissingCachedFileCanProbeAndRemoteProgressRestoresContinuation() async throws {
        let downloads = try CacheBackedLocalDownloads(account: account(provider))
        defer { downloads.close() }
        let fixture = makeFixture(tracks: ["a", "b"], sourceContainer: .wav,
                                  downloadController: downloads)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        try downloads.cache("a")
        let cached = try XCTUnwrap(downloads.client.localPlaybackPlan(rawId: "a").plan)
        fixture.emit(.failedBeforeStart(attemptID: first, error: .transport))
        await fixture.waitFor { fixture.controller.currentPresentation.status == .failed }
        // The SQL availability row still exists, but actual local validation must reject the file.
        try FileManager.default.removeItem(atPath: cached.filePath)
        fixture.controller.setNetworkAvailable(false)
        fixture.controller.send(.retry)
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(fixture.engine.count("prepare"), 1,
                       "A stale SQL row must not authorize remote fallback while OS-offline")
        fixture.controller.setNetworkAvailable(true)
        fixture.controller.send(.retry)
        let retried = try await fixture.waitForPrepare(rawID: "a", after: 1)
        XCTAssertTrue(downloads.localAssetIDs.isEmpty, "The retry fell back to its authorized remote path")
        XCTAssertFalse(fixture.engine.commands.contains { $0.kind == "preload" && $0.title == "Track b" })
        fixture.emit(.ready(attemptID: retried, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: retried, wallClock: Date(), mediaPosition: 1))
        _ = try await fixture.waitForPreload(rawID: "b")
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0)
    }

    func testSoundCheckRouteRecoveryRetainsLevelUntilNextSong() async throws {
        let defaults = UserDefaults.standard
        let key = DulcetSoundCheckSetting.key
        let saved = defaults.object(forKey: key)
        defer { defaults.set(saved, forKey: key) }
        for enabled in [true, false] {
            defaults.set(enabled, forKey: key)
            let fixture = makeFixture(tracks: ["a", "b"], gains: ["a": -14, "b": -14])
            let clock = VirtualRecoveryClock()
            fixture.controller.routeRecoveryNow = { clock.now }
            fixture.controller.routeRecoverySleep = { ms in
                clock.advance(milliseconds: ms)
                await Task.yield()
            }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            let initial = try XCTUnwrap(fixture.engine.commands.last { $0.kind == "prepare" })
            XCTAssertEqual(initial.gain != nil, enabled)
            fixture.emit(.ready(attemptID: first, duration: 180, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }

            defaults.set(!enabled, forKey: key)
            NotificationCenter.default.post(name: DulcetSoundCheckSetting.didChange, object: nil)
            fixture.emit(.failedAfterPartial(attemptID: first, position: 42, error: .transport))
            let restarted = try await fixture.waitForPrepare(rawID: "a", after: 1)
            XCTAssertNotEqual(restarted, first)
            let replacement = try XCTUnwrap(fixture.engine.commands.last { $0.kind == "prepare" })
            XCTAssertEqual(replacement.session, initial.session)
            XCTAssertEqual(replacement.gain, initial.gain)
            fixture.emit(.ready(attemptID: restarted, duration: 180, seekability: .seekable))
            await fixture.waitFor { fixture.engine.commands.last { $0.kind == "seek" }?.position == 42 }
            XCTAssertEqual(fixture.engine.commands.last { $0.kind == "seek" }?.position, 42)
            fixture.emit(.playbackProgressBegan(attemptID: restarted, wallClock: Date(), mediaPosition: 43))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
            fixture.controller.send(.next)
            _ = try await fixture.waitForPrepare(rawID: "b")
            let next = try XCTUnwrap(fixture.engine.commands.last { $0.kind == "prepare" })
            XCTAssertNotEqual(next.session, initial.session)
            XCTAssertEqual(next.gain != nil, !enabled)
        }
    }

    func testSoundCheckLatePreloadBypassSurvivesRouteRecovery() async throws {
        let defaults = UserDefaults.standard
        let key = DulcetSoundCheckSetting.key
        let saved = defaults.object(forKey: key)
        defer { defaults.set(saved, forKey: key) }
        defaults.set(true, forKey: key)
        let fixture = makeFixture(tracks: ["a", "b"], gains: ["b": -14])
        let clock = VirtualRecoveryClock()
        fixture.controller.routeRecoveryNow = { clock.now }
        fixture.controller.routeRecoverySleep = { ms in
            clock.advance(milliseconds: ms)
            await Task.yield()
        }
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let preload = try await fixture.waitForPreload(rawID: "b")
        await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }
        let level = try XCTUnwrap(fixture.engine.commands.last { $0.kind == "preload" }?.soundCheck)
        XCTAssertNotNil(level.stereoGain)
        level.bypass() // Mix still opening when the outgoing track ends.
        fixture.emit(.endedNaturally(attemptID: first, finalPosition: 120))
        fixture.emit(.advancedToPreloaded(oldAttemptID: first, newAttemptID: preload.attempt))
        fixture.emit(.ready(attemptID: preload.attempt, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: preload.attempt, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.current.id.rawID == "b" }
        fixture.emit(.failedAfterPartial(attemptID: preload.attempt, position: 42, error: .transport))
        _ = try await fixture.waitForPrepare(rawID: "b")
        let replacement = try XCTUnwrap(fixture.engine.commands.last { $0.kind == "prepare" })
        XCTAssertNil(replacement.gain)
    }

    func testSoundCheckOfflineStartAndPreloadUseTheirOwnLevels() async throws {
        let defaults = UserDefaults.standard
        let key = DulcetSoundCheckSetting.key
        let saved = defaults.object(forKey: key)
        defer { defaults.set(saved, forKey: key) }
        defaults.set(true, forKey: key)
        let downloads = try CacheBackedLocalDownloads(account: account(provider))
        defer { downloads.close() }
        try downloads.cache("a")
        try downloads.cache("b")
        let fixture = makeFixture(tracks: ["a", "b"], sourceContainer: .wav,
                                  downloadController: downloads, gains: ["a": -8, "b": -14])
        fixture.controller.setNetworkAvailable(false)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        _ = try await fixture.waitForPreload(rawID: "b")
        let commands = fixture.engine.commands
        XCTAssertEqual(try XCTUnwrap(commands.first { $0.kind == "prepare" }?.gain), 0.501187, accuracy: 0.00001)
        XCTAssertEqual(try XCTUnwrap(commands.first { $0.kind == "preload" }?.gain), 0.251189, accuracy: 0.00001)
        defaults.set(false, forKey: key)
        NotificationCenter.default.post(name: DulcetSoundCheckSetting.didChange, object: nil)
        await fixture.waitFor { fixture.engine.count("preload") == 2 }
        XCTAssertNil(fixture.engine.commands.last { $0.kind == "preload" }?.gain)
        XCTAssertEqual(fixture.engine.count("prepare"), 1)
    }

    func testPasswordRefreshReopensAnUnresolvedSongWithTheLastPlayChoice() async throws {
        for play in [false, true] {
            let fixture = makeFixture(tracks: ["a"])
            var replies: [() -> Void] = []
            fixture.controller.resolvePlayback = { client, request, completion in
                client.startResolve(request: request) { outcome in
                    Task { @MainActor in replies.append { completion(outcome) } }
                }
            }
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            await fixture.waitFor { replies.count == 1 }
            fixture.controller.send(.pause)
            if play { fixture.controller.send(.play) }
            let original = account(provider)
            fixture.controller.configure(account: .init(providerInstanceID: provider,
                normalizedServerURL: original.normalizedServerURL, username: original.username,
                password: "refreshed-password", allowLocalHTTP: true))
            await fixture.waitFor { replies.count == 2 }
            try XCTUnwrap(replies.first)()
            await Task.yield()
            XCTAssertEqual(fixture.engine.count("prepare"), 0)
            try XCTUnwrap(replies.dropFirst().first)()
            let attempt = try await fixture.waitForPrepare(rawID: "a")
            XCTAssertEqual(fixture.engine.handOvers, play ? [true] : [])
            fixture.emit(.ready(attemptID: attempt, duration: 120, seekability: .seekable))
            await fixture.waitFor { fixture.queue.snapshot().snapshot?.currentSession?.phase == "Ready" }
            XCTAssertEqual(fixture.controller.currentPresentation.nowPlaying?.isPlaying, play)
        }
    }

    func testPasswordRefreshKeepsInstalledCurrentAndPreloadedLocalPlans() async throws {
        let downloads = try CacheBackedLocalDownloads(account: account(provider))
        defer { downloads.close() }
        try downloads.cache("a")
        try downloads.cache("b")
        let fixture = makeFixture(tracks: ["a", "b"], sourceContainer: .wav, downloadController: downloads)
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let first = try await fixture.waitForPrepare(rawID: "a")
        fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
        fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
        let next = try await fixture.waitForPreload(rawID: "b")
        await fixture.waitFor { fixture.controller.preloadLog.contains("in-engine") }
        let counts = ["prepare", "stop", "discard", "preload"].map(fixture.engine.count)
        let oldSession = fixture.session(ofPrepare: first)
        let original = account(provider)
        fixture.controller.configure(account: .init(providerInstanceID: provider,
            normalizedServerURL: original.normalizedServerURL, username: original.username,
            password: "refreshed-password", allowLocalHTTP: true))
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(["prepare", "stop", "discard", "preload"].map(fixture.engine.count), counts)
        XCTAssertEqual(fixture.session(ofPrepare: first), oldSession)
        XCTAssertEqual(fixture.engine.commands.last { $0.kind == "preload" }?.attempt, next.attempt.rawValue)
        XCTAssertEqual(fixture.queue.snapshot().snapshot?.currentIndex, 0)
    }

    func testHeldStopCompletionCannotPrepareTheOldBindingAfterRebindOrDisconnect() async throws {
        for disconnect in [false, true] {
            let downloads = try CacheBackedLocalDownloads(account: account(provider))
            defer { downloads.close() }
            try downloads.cache("a")
            try downloads.cache("b")
            let fixture = makeFixture(tracks: ["a", "b"], sourceContainer: .wav, downloadController: downloads)
            // A start that is to play hands over in one engine step; a Next while paused still
            // stops, then prepares.
            fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
            let first = try await fixture.waitForPrepare(rawID: "a")
            fixture.emit(.ready(attemptID: first, duration: 120, seekability: .seekable))
            fixture.emit(.playbackProgressBegan(attemptID: first, wallClock: Date(), mediaPosition: 1))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.progressBegan == true }
            fixture.controller.send(.pause)
            fixture.emit(.paused(attemptID: first, position: 5))
            await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.isPlaying == false }
            fixture.engine.holdStopCompletions = true
            let stops = fixture.engine.count("stop")
            let prepares = fixture.engine.count("prepare")
            fixture.controller.send(.next)
            await fixture.waitFor { fixture.engine.count("stop") > stops }
            XCTAssertGreaterThan(fixture.engine.count("stop"), stops, "the held stop must exist, or this proves nothing")
            XCTAssertEqual(fixture.engine.count("prepare"), prepares)
            if disconnect {
                fixture.controller.disconnect()
            } else {
                let original = account(provider)
                fixture.controller.configure(account: .init(providerInstanceID: provider,
                    normalizedServerURL: original.normalizedServerURL, username: "different-user",
                    password: original.password, allowLocalHTTP: true))
            }
            fixture.engine.completeHeldStops()
            try await Task.sleep(for: .milliseconds(50))
            XCTAssertEqual(fixture.engine.count("prepare"), prepares,
                "A delayed old stop completion must not prepare after account retirement")
        }
    }

    func testPlaybackControllerHoldsArtworkGateWhileOpeningAndReleasesOnReadyFailedStoppedReplacedAndStall() async throws {
        let gate = DulcetArtworkFetchGate { _, _ in {} }
        let fixture = makeFixture(tracks: ["a", "b"], artworkFetchGate: gate)

        // 1. Opening holds the gate; ready releases it.
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        XCTAssertTrue(gate.isHolding, "starting a song must hold the artwork gate")
        let attemptA = try await fixture.waitForPrepare(rawID: "a")
        XCTAssertTrue(gate.isHolding)
        fixture.emit(.ready(attemptID: attemptA, duration: 120, seekability: .seekable))
        await fixture.waitFor { !gate.isHolding }
        XCTAssertFalse(gate.isHolding, "ready must release the artwork gate")

        // 2. Mid-song stall holds the gate; bufferingEnded releases it.
        fixture.emit(.playbackProgressBegan(attemptID: attemptA, wallClock: Date(), mediaPosition: 1))
        await fixture.waitFor { fixture.controller.currentPresentation.nowPlaying?.phase == .progressing }
        fixture.emit(.buffering(attemptID: attemptA, position: 5))
        await fixture.waitFor { gate.isHolding }
        XCTAssertTrue(gate.isHolding, "stalling for data must hold the artwork gate")
        fixture.emit(.bufferingEnded(attemptID: attemptA, position: 5))
        await fixture.waitFor { !gate.isHolding }
        XCTAssertFalse(gate.isHolding, "bufferingEnded must release the artwork gate")

        // 3. Failure releases the gate.
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        XCTAssertTrue(gate.isHolding)
        let attemptFail = try await fixture.waitForPrepare(rawID: "a", after: 1)
        fixture.emit(.failedBeforeStart(attemptID: attemptFail, error: .engine))
        await fixture.waitFor { !gate.isHolding }
        XCTAssertFalse(gate.isHolding, "opening failure must release the artwork gate")

        // 4. Stop/disconnect releases the gate.
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        XCTAssertTrue(gate.isHolding)
        _ = try await fixture.waitForPrepare(rawID: "a", after: 2)
        fixture.controller.disconnect()
        XCTAssertFalse(gate.isHolding, "disconnect/stop must release the artwork gate")
    }

    func testPlaybackControllerReleasesArtworkGateWhenOpeningIsReplacedOrLocal() async throws {
        let downloads = try CacheBackedLocalDownloads(account: account(provider))
        defer { downloads.close() }
        try downloads.cache("local")
        let gate = DulcetArtworkFetchGate { _, _ in {} }
        let fixture = makeFixture(tracks: ["remote", "local"], downloadController: downloads, artworkFetchGate: gate)

        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        XCTAssertTrue(gate.isHolding)
        let remoteAttempt = try await fixture.waitForPrepare(rawID: "remote")

        // Replacing with an already-local song releases the gate immediately.
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 1))
        XCTAssertFalse(gate.isHolding, "local playback does not need the network link")

        // A stale attemptReplaced for an earlier opening also releases if that opening is still held.
        fixture.controller.replaceQueueAndPlay(fixture.intent(startIndex: 0))
        let secondRemote = try await fixture.waitForPrepare(rawID: "remote", after: 2)
        XCTAssertTrue(gate.isHolding)
        fixture.emit(.attemptReplaced(oldAttemptID: secondRemote, newAttemptID: remoteAttempt))
        await fixture.waitFor { !gate.isHolding }
        XCTAssertFalse(gate.isHolding)
    }

    private func makeFixture(
        tracks rawIDs: [String],
        artwork: Data? = nil,
        recordStatuses: Bool = false,
        sourceContainer: DulcetAudioContainer = .mp3,
        downloadController: (any DulcetDownloadControlling)? = nil,
        artworkFetchGate: DulcetArtworkFetchGate? = nil,
        duration: Duration? = .seconds(120),
        databaseName: String = ":memory:",
        unreadRawID: String? = nil,
        configuresAccount: Bool = true,
        atmos: Bool = false,
        gains: [String: Double] = [:],
        serverURL: String? = nil
    ) -> Fixture {
        let tracks = rawIDs.map { rawID in
            DulcetTrack(
                id: DulcetProviderItemID(providerInstanceID: provider, rawID: rawID),
                title: "Track \(rawID)",
                credits: [],
                albumTitle: "System album",
                duration: duration,
                sourceContainer: sourceContainer,
                mediaSourceID: nil,
                artwork: DulcetArtwork(
                    seed: rawID,
                    palette: .indigoCoral,
                    remoteReference: DulcetArtworkReference(serverID: provider, artworkKey: "cover-\(rawID)")
                ),
                hasAtmosMix: atmos, trackGainDb: gains[rawID]
            )
        }
        let queue = ApplePlaybackQueueClient(databaseName: databaseName)
        let engine = RecordingCommandEngine()
        let fetcher = RecordingArtworkFetcher(data: artwork)
        let controller = DulcetCorePlaybackController(
            queueClient: queue,
            engine: engine,
            catalog: tracks.filter { $0.id.rawID != unreadRawID },
            downloadController: downloadController,
            artworkFetcher: artwork == nil ? nil : fetcher,
            artworkFetchGate: artworkFetchGate,
            identityDatabaseName: databaseName
        )
        if configuresAccount { controller.configure(account: serverURL.map { atmosAccount($0) } ?? account(provider)) }
        // The store's data source installs the controller's single presentation handler. Tests
        // that read the published status SEQUENCE install a recorder instead and do without the
        // store; the two are never mixed, so neither observes a handler the other replaced.
        let store: DulcetPresentationStore? = recordStatuses ? nil : DulcetPresentationStore(
            source: DulcetAccountDataSource(
                connector: SystemTestsUnusedConnector(), playbackController: controller
            )
        )
        store?.selectDestination(.nowPlaying)
        let fixture = Fixture(
            controller: controller,
            queue: queue,
            engine: engine,
            store: store,
            tracks: tracks,
            artworkFetcher: fetcher
        )
        addTeardownBlock { @MainActor in
            controller.disconnect()
            queue.close()
        }
        if recordStatuses {
            controller.setPresentationHandler { [weak fixture] presentation in
                fixture?.statuses.append(presentation.status)
            }
        }
        return fixture
    }
}

@MainActor
private final class HeldQueueTrackLookup: DulcetLibraryReaderCancellable {
    private(set) var cancelled = false
    func cancel() { cancelled = true }
}

/// Only the OS engine is simulated: cache promotion and local validation use the exported
/// production client and the same SQLite database as the production queue facade.
@MainActor
private final class CacheBackedLocalDownloads: DulcetDownloadControlling {
    let downloadsEnabled = true
    let client: AppleDownloadClient
    private let root: URL
    private(set) var localAssetIDs: [String] = []

    init(account: DulcetPlaybackAccount) throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("retry-cache-\(UUID().uuidString)")
        client = AppleDownloadClient(account: PlaybackEndpointAccount(
            providerInstanceId: account.providerInstanceID, normalizedBaseUrl: account.normalizedServerURL,
            username: account.username, password: account.password, allowLocalHttp: account.allowLocalHTTP
        ), databaseName: ":memory:", downloadRootPath: root.path)
        XCTAssertNil(client.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 1).errorKind)
    }

    func cacheMP3(_ rawID: String, quality: String) throws {
        // MPEG-1 Layer III, 48 kHz, no padding or reservoir. Two silent frames.
        let frame = Data([0xff, 0xfb, quality == "256" ? 0xd4 : 0xe4, 0])
            + Data(repeating: 0, count: (quality == "256" ? 768 : 960) - 4)
        let bytes = frame + frame
        let write = try XCTUnwrap(client.beginStreamingCacheForQuality(rawId: rawID, container: .mp3,
            qualityWireName: quality, totalLength: Int64(bytes.count), durationMilliseconds: 120_000,
            rangeStart: 0, credentialGeneration: 1, wallClockMilliseconds: 1))
        XCTAssertTrue(client.appendStreamingCache(writeId: write, bytes: bytes, offset: 0))
        XCTAssertNil(client.localPlaybackPlan(rawId: rawID).plan)
        XCTAssertTrue(client.finishStreamingCache(writeId: write, totalLength: Int64(bytes.count), wallClockMilliseconds: 2))
        XCTAssertNil(client.localPlaybackPlanForQuality(rawId: rawID, preferredQualityWireName: "original",
            allowLowerQualityFallback: false).plan)
        XCTAssertEqual(client.localPlaybackPlanForQuality(rawId: rawID, preferredQualityWireName: "256",
            allowLowerQualityFallback: false).plan?.cachedQuality, quality)
    }

    func cache(_ rawID: String) throws {
        // Complete mono PCM WAV: eight 16-bit samples at 8 kHz.
        let bytes = Data([0x52,0x49,0x46,0x46,52,0,0,0,0x57,0x41,0x56,0x45,
                          0x66,0x6d,0x74,0x20,16,0,0,0,1,0,1,0,0x40,0x1f,0,0,
                          0x80,0x3e,0,0,2,0,16,0,0x64,0x61,0x74,0x61,16,0,0,0]
                         + [UInt8](repeating: 0, count: 16))
        let write = try XCTUnwrap(client.beginStreamingCache(rawId: rawID, container: .wav,
            totalLength: Int64(bytes.count), durationMilliseconds: 120_000, rangeStart: 0,
            credentialGeneration: 1, wallClockMilliseconds: 1))
        XCTAssertTrue(client.appendStreamingCache(writeId: write, bytes: bytes, offset: 0))
        XCTAssertTrue(client.finishStreamingCache(writeId: write, totalLength: Int64(bytes.count), wallClockMilliseconds: 2))
        XCTAssertNotNil(client.localPlaybackPlan(rawId: rawID).plan)
    }

    func close() {
        _ = client.removeAccountData()
        client.close()
        try? FileManager.default.removeItem(at: root)
    }
    func setStatusHandler(_ handler: @escaping @MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void) {}
    func configure(account: DulcetPlaybackAccount) {}
    func requestDownload(_ track: DulcetTrack) { XCTFail("This proof only retains streamed bytes") }
    func status(for id: DulcetProviderItemID) -> DulcetDownloadState { .notDownloaded }
    func offlinePlaybackAsset(for track: DulcetTrack) -> DulcetOfflinePlaybackAsset? {
        guard let plan = client.localPlaybackPlan(rawId: track.id.rawID).plan,
              ["Wav", "Mp3"].contains(plan.expectedContainer) else { return nil }
        localAssetIDs.append(track.id.rawID)
        return DulcetOfflinePlaybackAsset(expectedContainer: plan.expectedContainer == "Mp3" ? .mp3 : .wav,
            exactByteLength: plan.exactByteLength,
            resource: DulcetLocalFilePlaybackResource(fileURL: URL(fileURLWithPath: plan.filePath),
                                                     exactByteLength: plan.exactByteLength),
            isStreamCache: plan.isStreamCache, cachedQuality: plan.cachedQuality)
    }
    func removeAccountData() async -> Bool { false }
    func disconnect() {}
}

/// A verified stream-cache copy of every song (a stereo recording of an earlier stream).
@MainActor
private final class StreamCacheCopyDownloads: DulcetDownloadControlling {
    let downloadsEnabled = true
    private let file: URL
    private let rawIDs: Set<String>?
    init(file: URL, only rawIDs: Set<String>? = nil) { self.file = file; self.rawIDs = rawIDs }
    func setStatusHandler(_ handler: @escaping @MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void) {}
    func configure(account: DulcetPlaybackAccount) {}
    func requestDownload(_ track: DulcetTrack) { XCTFail("This proof plays a cached recording") }
    func status(for id: DulcetProviderItemID) -> DulcetDownloadState { .notDownloaded }
    func offlinePlaybackAsset(for track: DulcetTrack) -> DulcetOfflinePlaybackAsset? {
        if let rawIDs, !rawIDs.contains(track.id.rawID) { return nil }
        return DulcetOfflinePlaybackAsset(expectedContainer: .wav, exactByteLength: 4,
            resource: DulcetLocalFilePlaybackResource(fileURL: file, exactByteLength: 4), isStreamCache: true)
    }
    func removeAccountData() async -> Bool { false }
    func disconnect() {}
}

@MainActor
private final class EmptyLocalDownloads: DulcetDownloadControlling {
    let downloadsEnabled = true
    func setStatusHandler(_ handler: @escaping @MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void) {}
    func configure(account: DulcetPlaybackAccount) {}
    func requestDownload(_ track: DulcetTrack) { XCTFail("This proof does not request a download") }
    func status(for id: DulcetProviderItemID) -> DulcetDownloadState { .notDownloaded }
    func offlinePlaybackAsset(for track: DulcetTrack) -> DulcetOfflinePlaybackAsset? { nil }
    /// Whether each start would have taken a copy of a lower quality than the one asked for.
    private(set) var acceptsLowerQuality: [Bool] = []
    func offlinePlaybackAsset(for track: DulcetTrack, preferredQualityWireName: String,
                              allowLowerQualityFallback: Bool, asksForAtmos: Bool) -> DulcetOfflinePlaybackAsset? {
        acceptsLowerQuality.append(allowLowerQualityFallback)
        return nil
    }
    func removeAccountData() async -> Bool { false }
    func disconnect() {}
}

@MainActor
private final class PersistenceFailureDownloads: DulcetDownloadControlling {
    let downloadsEnabled = true
    private let file: URL
    private(set) var assetRequests = 0

    init(file: URL) { self.file = file }
    func setStatusHandler(_ handler: @escaping @MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void) {}
    func configure(account: DulcetPlaybackAccount) {}
    func requestDownload(_ track: DulcetTrack) { XCTFail("This proof uses a previously downloaded file") }
    func status(for id: DulcetProviderItemID) -> DulcetDownloadState { .downloaded }
    func offlinePlaybackAsset(for track: DulcetTrack) -> DulcetOfflinePlaybackAsset? {
        assetRequests += 1
        return DulcetOfflinePlaybackAsset(
            expectedContainer: .mp3, exactByteLength: 4,
            resource: DulcetLocalFilePlaybackResource(fileURL: file, exactByteLength: 4)
        )
    }
    func removeAccountData() async -> Bool { false }
    func disconnect() {}
}

@MainActor
private final class Fixture {
    let controller: DulcetCorePlaybackController
    let queue: ApplePlaybackQueueClient
    let engine: RecordingCommandEngine
    let store: DulcetPresentationStore?
    let tracks: [DulcetTrack]
    let artworkFetcher: RecordingArtworkFetcher
    var statuses: [DulcetPlaybackSurfaceStatus] = []

    init(
        controller: DulcetCorePlaybackController,
        queue: ApplePlaybackQueueClient,
        engine: RecordingCommandEngine,
        store: DulcetPresentationStore?,
        tracks: [DulcetTrack],
        artworkFetcher: RecordingArtworkFetcher
    ) {
        self.controller = controller
        self.queue = queue
        self.engine = engine
        self.store = store
        self.tracks = tracks
        self.artworkFetcher = artworkFetcher
    }

    func intent(startIndex: Int, chosen: Bool? = nil) -> DulcetPlaybackQueueIntent {
        DulcetPlaybackQueueIntent(
            tracks: tracks.filter { $0.id.rawID != "x" },
            sourceKind: .album,
            sourceID: DulcetProviderItemID(providerInstanceID: tracks[0].id.providerInstanceID, rawID: "album"),
            sourceDisplayName: "System album",
            startIndex: startIndex,
            isSongChosen: chosen,
            shuffle: false
        )
    }

    func addition(_ rawIDs: [String]) -> DulcetQueueAddition {
        DulcetQueueAddition(
            tracks: rawIDs.compactMap { rawID in tracks.first { $0.id.rawID == rawID } },
            sourceKind: .search,
            sourceID: nil,
            sourceDisplayName: "Search"
        )
    }

    func emit(_ event: DulcetPlaybackEvent) {
        XCTAssertTrue(engine.emit(event), "the controller must have installed its listener")
    }

    func waitFor(_ predicate: @MainActor () -> Bool) async {
        let deadline = ContinuousClock.now.advanced(by: .seconds(3))
        while !predicate(), ContinuousClock.now < deadline {
            try? await Task.sleep(for: .milliseconds(10))
        }
    }

    /// The attempt of the `after`-th-or-later prepare for `rawID`, read back from the core so the
    /// test never invents an identity the controller did not create.
    func waitForPrepare(rawID: String, after: Int = 0) async throws -> DulcetPlaybackAttemptID {
        await waitFor {
            self.engine.commands.enumerated().contains { offset, command in
                offset >= self.indexOfPrepare(after) && command.kind == "prepare" && command.title == "Track \(rawID)"
            }
        }
        let start = indexOfPrepare(after)
        let command = try XCTUnwrap(
            Array(engine.commands.dropFirst(start)).last { command in
                command.kind == "prepare" && command.title == "Track \(rawID)"
            },
            "no prepare for \(rawID)"
        )
        return DulcetPlaybackAttemptID(try XCTUnwrap(command.attempt))
    }

    /// The session the engine was told an attempt belongs to, as the prepare command carried it.
    func session(ofPrepare attempt: DulcetPlaybackAttemptID) -> String? {
        engine.commands.last { $0.kind == "prepare" && $0.attempt == attempt.rawValue }?.session
    }

    func waitForPreload(rawID: String, after prior: Int = 0) async throws -> (attempt: DulcetPlaybackAttemptID, session: String) {
        await waitFor {
            self.engine.commands.filter { $0.kind == "preload" && $0.title == "Track \(rawID)" }.count > prior
        }
        let command = try XCTUnwrap(
            engine.commands.last { $0.kind == "preload" && $0.title == "Track \(rawID)" },
            "no preload for \(rawID); log=\(controller.preloadLog)"
        )
        return (DulcetPlaybackAttemptID(try XCTUnwrap(command.attempt)), try XCTUnwrap(command.session))
    }

    private func indexOfPrepare(_ ordinal: Int) -> Int {
        guard ordinal > 0 else { return 0 }
        var seen = 0
        for (offset, command) in engine.commands.enumerated() where command.kind == "prepare" {
            seen += 1
            if seen == ordinal { return offset + 1 }
        }
        return engine.commands.count
    }
}

private struct RecordedCommand: Sendable {
    let kind: String
    let attempt: String?
    let session: String?
    let title: String?
    var position: TimeInterval? = nil
    var container: DulcetAudioContainer? = nil
    /// The cover the plan carried into the engine, for a prepare or a preload.
    var artwork: Data? = nil
    var gain: Float? = nil
    var soundCheck: DulcetSoundCheckSession? = nil
    var resource: (any DulcetPlaybackResource)? = nil
}

/// Accepts every command; emits nothing on its own.
private final class RecordingCommandEngine: DulcetCorePlaybackEngine, @unchecked Sendable {
    /// A resource in the record counts as in use: a download it reads from can't be removed.
    nonisolated(unsafe) var keepsResources = false
    func stopForAccountChange() { execute(.stop(commandID: .init("binding-stop"))) { _ in } }

    private let lock = NSLock()
    private var listener: DulcetPlaybackEventHandler?
    private var recorded: [RecordedCommand] = []
    private var artworkStorage: [(session: String, data: Data?)] = []
    private var heldPreloads: [(DulcetPlaybackCommandOutcome, DulcetPlaybackCommandCompletion)] = []
    /// When set, `preloadNext` is recorded but not answered until `completeHeldPreloads()`.
    var rejectNextSeek = false
    var holdSeekCompletions = false
    private var heldSeeks: [(DulcetPlaybackCommandID, DulcetPlaybackCommandCompletion)] = []
    var holdPreloadCompletions = false
    var holdStopCompletions = false
    var linkRoom = DulcetPlaybackLinkRoom.ample
    var loadedUntil: TimeInterval = 0
    /// As the engine does when it no longer holds the prepared song, or not in a state to play it.
    var refusesTakeOver = false
    /// The prepared songs whose first bytes are here. One that a test reports ready is among them.
    private var open: Set<DulcetPlaybackAttemptID> = []
    private var whole: Set<DulcetPlaybackAttemptID> = []
    func opens(_ attempt: DulcetPlaybackAttemptID) { lock.withLock { _ = open.insert(attempt) } }
    func completes(_ attempt: DulcetPlaybackAttemptID) { lock.withLock { _ = whole.insert(attempt) } }
    func closes() { lock.withLock { open = []; whole = [] } }
    func holdsOpenPreload(_ attemptID: DulcetPlaybackAttemptID) -> Bool { lock.withLock { open.contains(attemptID) } }
    func holdsWholePreload(_ attemptID: DulcetPlaybackAttemptID) -> Bool { lock.withLock { whole.contains(attemptID) } }
    /// When set, a play is recorded but not answered until `refuseHeldPlays()`.
    var holdPlayCompletions = false
    private var heldPlays: [(DulcetPlaybackCommandID, DulcetPlaybackCommandCompletion)] = []
    var heldPlayCount: Int { lock.withLock { heldPlays.count } }

    /// As the system does while a call keeps the audio.
    func refuseHeldPlays() {
        let held = lock.withLock { () -> [(DulcetPlaybackCommandID, DulcetPlaybackCommandCompletion)] in
            defer { heldPlays = [] }
            return heldPlays
        }
        held.forEach { commandID, completion in completion(.rejected(commandID: commandID, reason: .failed(.engine))) }
    }

    private var handOverPlaying: [Bool] = []
    /// One value per `handOver`, its `playing`.
    var handOvers: [Bool] { lock.withLock { handOverPlaying } }
    private var heldStops: [(DulcetPlaybackCommandOutcome, DulcetPlaybackCommandCompletion)] = []

    func completeHeldStops() {
        let held = lock.withLock { () -> [(DulcetPlaybackCommandOutcome, DulcetPlaybackCommandCompletion)] in
            defer { heldStops = [] }
            return heldStops
        }
        held.forEach { outcome, completion in completion(outcome) }
    }

    func completeHeldPreloads() {
        let held = lock.withLock { () -> [(DulcetPlaybackCommandOutcome, DulcetPlaybackCommandCompletion)] in
            defer { heldPreloads = [] }
            return heldPreloads
        }
        held.forEach { outcome, completion in completion(outcome) }
    }

    var commands: [RecordedCommand] { lock.withLock { recorded } }
    var artwork: [(session: String, data: Data?)] { lock.withLock { artworkStorage } }

    func count(_ kind: String) -> Int { commands.filter { $0.kind == kind }.count }

    func setEventListener(_ listener: DulcetPlaybackEventHandler?) {
        lock.withLock { self.listener = listener }
    }

    func refuseHeldSeek() {
        guard let (id, finish) = lock.withLock({ heldSeeks.isEmpty ? nil : heldSeeks.removeFirst() }) else {
            return XCTFail("Expected a pending restoration")
        }
        finish(.rejected(commandID: id, reason: .invalidState))
    }

    @discardableResult
    func emit(_ event: DulcetPlaybackEvent) -> Bool {
        if case let .ready(attempt, _, _) = event { opens(attempt) }
        guard let callback = lock.withLock({ listener }) else { return false }
        callback(event)
        switch event {
        case .seekCompleted, .seekFailed:
            if let (id, finish) = lock.withLock({ heldSeeks.isEmpty ? nil : heldSeeks.removeFirst() }) {
                if case .seekFailed = event { finish(.rejected(commandID: id, reason: .failed(.engine))) }
                else { finish(.completed(commandID: id, result: .withoutData)) }
            }
        default: break
        }
        return true
    }

    func execute(
        _ command: DulcetPlaybackCommand,
        completion: @escaping DulcetPlaybackCommandCompletion
    ) {
        if case let .handOver(commandID, plan, playing) = command {
            // A stop and a prepare in one step, as the engine does it; tests that count either
            // see both, and `handOvers` names the skips that kept playing.
            lock.withLock {
                recorded.append(.init(kind: "stop", attempt: nil, session: nil, title: nil))
                recorded.append(.init(kind: "prepare", attempt: plan.attemptID.rawValue,
                                      session: plan.playbackSessionID.rawValue, title: plan.metadata.title,
                                      container: plan.expectedContainer, artwork: plan.artworkImageData, gain: plan.soundCheckGain,
                                      resource: keepsResources ? plan.resource : nil))
                handOverPlaying.append(playing)
            }
            completion(.accepted(commandID: commandID))
            return
        }
        let entry: RecordedCommand
        let outcome: DulcetPlaybackCommandOutcome
        switch command {
        case let .prepare(commandID, plan):
            entry = .init(kind: "prepare", attempt: plan.attemptID.rawValue,
                          session: plan.playbackSessionID.rawValue, title: plan.metadata.title,
                          container: plan.expectedContainer, artwork: plan.artworkImageData, gain: plan.soundCheckGain,
                          resource: keepsResources ? plan.resource : nil)
            outcome = .accepted(commandID: commandID)
        case let .preloadNext(commandID, plan):
            entry = .init(kind: "preload", attempt: plan.attemptID.rawValue,
                          session: plan.playbackSessionID.rawValue, title: plan.metadata.title,
                          container: plan.expectedContainer, artwork: plan.artworkImageData, gain: plan.soundCheckGain,
                          soundCheck: plan.soundCheckSession, resource: keepsResources ? plan.resource : nil)
            outcome = .accepted(commandID: commandID)
        case let .discardPreloaded(commandID, attemptID):
            entry = .init(kind: "discard", attempt: attemptID.rawValue, session: nil, title: nil)
            outcome = .completed(commandID: commandID, result: .withoutData)
        case let .takeOverPreloaded(commandID, attemptID):
            entry = .init(kind: "take-over", attempt: attemptID.rawValue, session: nil, title: nil)
            outcome = refusesTakeOver ? .rejected(commandID: commandID, reason: .invalidState)
                : .completed(commandID: commandID, result: .withoutData)
        case let .play(commandID):
            entry = .init(kind: "play", attempt: nil, session: nil, title: nil)
            outcome = .completed(commandID: commandID, result: .withoutData)
        case let .stop(commandID):
            entry = .init(kind: "stop", attempt: nil, session: nil, title: nil)
            outcome = .completed(commandID: commandID, result: .withoutData)
        case let .seek(commandID, position):
            entry = .init(kind: "seek", attempt: nil, session: nil, title: nil, position: position)
            outcome = rejectNextSeek
                ? .rejected(commandID: commandID, reason: .failed(.engine))
                : .completed(commandID: commandID, result: .withoutData)
            rejectNextSeek = false
        case let .pause(commandID):
            entry = .init(kind: "pause", attempt: nil, session: nil, title: nil)
            outcome = .completed(commandID: commandID, result: .withoutData)
        case let .setVolume(commandID, volume):
            // `position` carries the level, so a test reads the fade as numbers.
            entry = .init(kind: "volume", attempt: nil, session: nil, title: nil, position: volume)
            outcome = .completed(commandID: commandID, result: .withoutData)
        case let .setCrossfade(commandID, attemptID, duration):
            entry = .init(kind: "crossfade", attempt: attemptID.rawValue, session: nil, title: nil,
                          position: duration)
            outcome = .completed(commandID: commandID, result: .withoutData)
        default:
            entry = .init(kind: "other", attempt: nil, session: nil, title: nil)
            outcome = .completed(commandID: command.commandID, result: .withoutData)
        }
        lock.withLock { recorded.append(entry) }
        if entry.kind == "seek", holdSeekCompletions, case .completed = outcome {
            lock.withLock { heldSeeks.append((command.commandID, completion)) }
            return
        }
        if entry.kind == "preload", holdPreloadCompletions {
            lock.withLock { heldPreloads.append((outcome, completion)) }
            return
        }
        if entry.kind == "play", holdPlayCompletions {
            lock.withLock { heldPlays.append((command.commandID, completion)) }
            return
        }
        if entry.kind == "stop", holdStopCompletions {
            lock.withLock { heldStops.append((outcome, completion)) }
            return
        }
        completion(outcome)
    }

    private var capabilityStorage: [(DulcetPlaybackSessionID, DulcetRemoteCommandCapabilities)] = []
    var remoteCapabilities: [(DulcetPlaybackSessionID, DulcetRemoteCommandCapabilities)] { lock.withLock { capabilityStorage } }

    private var router: (any DulcetRemotePlaybackCommandRouting)?

    /// The router the controller installed: what a system control reaches, and nothing else.
    var remoteRouter: (any DulcetRemotePlaybackCommandRouting)? { lock.withLock { router } }

    func setRemoteCommandRouter(_ router: (any DulcetRemotePlaybackCommandRouting)?) {
        lock.withLock { self.router = router }
    }

    func updateRemoteCommandCapabilities(
        _ capabilities: DulcetRemoteCommandCapabilities,
        for sessionID: DulcetPlaybackSessionID
    ) {
        lock.withLock { capabilityStorage.append((sessionID, capabilities)) }
    }

    func setNowPlayingArtwork(_ imageData: Data?, for sessionID: DulcetPlaybackSessionID) {
        lock.withLock { artworkStorage.append((sessionID.rawValue, imageData)) }
    }
}

@MainActor
private final class RecordingArtworkFetcher: DulcetArtworkFetching {
    private let data: Data?
    private(set) var requests: [DulcetArtworkFetchRequest] = []
    var holdReplies = false
    var hasCachedImage = true
    private var replies: [@MainActor () -> Void] = []
    func releaseReplies() { let pending = replies; replies = []; pending.forEach { $0() } }

    init(data: Data?) { self.data = data }

    func fetch(
        _ request: DulcetArtworkFetchRequest,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> any DulcetArtworkFetchOperation {
        requests.append(request)
        let outcome: DulcetArtworkFetchOutcome = request.cachedOnly && !hasCachedImage ? .unavailable : data.map { .loaded($0) } ?? .unavailable
        if holdReplies { replies.append { completion(outcome) } }
        else { Task { @MainActor in completion(outcome) } }
        return NoopArtworkOperation()
    }
}

@MainActor
private final class NoopArtworkOperation: DulcetArtworkFetchOperation {
    func cancel() {}
}

@MainActor
private final class SystemTestsUnusedConnector: DulcetAccountConnecting {
    func connect(
        _ request: DulcetAccountConnectRequest,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        fatalError("Playback system tests must not connect to a server")
    }
}

private final class HeldAutoplayOperation: NSObject, AppleLibraryBrowseOperation {
    private(set) var cancelled = false
    func cancel() { cancelled = true }
}

/// Readiness and failure are injected explicitly; no media or timer samples race the capability check.
/// Every write the engine makes to the system's Now Playing entry, publication or transport, in
/// order, with what the system would read from it.
private final class SkipRecordingSystemControls: DulcetSystemMediaControlling, @unchecked Sendable {
    struct Write: CustomStringConvertible {
        let title: String?
        let isPlaying: Bool
        let rate: Double
        var description: String { "\(title ?? "transport") playing=\(isPlaying) rate=\(rate)" }
    }

    private let lock = NSLock()
    private var handler: (@Sendable (DulcetRemotePlaybackCommand) -> Bool)?
    private var shown: (session: DulcetPlaybackSessionID, title: String)?
    private var writeStorage: [Write] = []
    private var clearStorage = 0

    var writes: [Write] { lock.withLock { writeStorage } }
    var clears: Int { lock.withLock { clearStorage } }

    func setCommandHandler(_ handler: (@Sendable (DulcetRemotePlaybackCommand) -> Bool)?) {
        lock.withLock { self.handler = handler }
    }

    func publish(_ state: DulcetSystemNowPlayingState) {
        lock.withLock {
            shown = (state.sessionID, state.metadata.title)
            writeStorage.append(.init(title: state.metadata.title, isPlaying: state.isPlaying,
                                      rate: state.isPlaying ? state.rate : 0))
        }
    }

    func updateTransport(sessionID: DulcetPlaybackSessionID, position: TimeInterval, rate: Double, isPlaying: Bool) {
        lock.withLock {
            // As the platform controls: a transport for an entry no longer shown writes nothing.
            guard shown?.session == sessionID else { return }
            writeStorage.append(.init(title: nil, isPlaying: isPlaying, rate: isPlaying ? rate : 0))
        }
    }

    func clear() {
        lock.withLock {
            clearStorage += 1
            shown = nil
        }
    }

    func send(_ command: DulcetRemotePlaybackCommand) -> Bool {
        let handler = lock.withLock { self.handler }
        return handler?(command) ?? false
    }
}

private struct CapabilityTestClock: DulcetAVPlayerEngineClock {
    var wallClockNow: Date { Date() }
    func sample(player: AVQueuePlayer) -> DulcetAVPlayerEngineClockSample {
        .init(isPlaying: false, mediaPosition: 0, monotonicTime: .init(uptimeNanoseconds: 0))
    }
    func startSampler(on queue: DispatchQueue, interval: TimeInterval,
                      handler: @escaping @Sendable () -> Void) -> @Sendable () -> Void { {} }
    func scheduleOnce(on queue: DispatchQueue, after interval: TimeInterval,
                      handler: @escaping @Sendable () -> Void) -> @Sendable () -> Void { {} }
}

private final class VirtualRecoveryClock: @unchecked Sendable {
    private let lock = NSLock()
    private var instant: ContinuousClock.Instant = ContinuousClock.now
    var now: ContinuousClock.Instant { lock.withLock { instant } }
    func advance(milliseconds: Int64) {
        lock.withLock { instant = instant.advanced(by: .milliseconds(milliseconds)) }
    }
}

private final class DownloadQualityLoopbackServer: @unchecked Sendable {
    enum Mode {
        case chunkedNoLength
        case exactMp3
        case truncatedExactLength
        case jsonErrorEnvelope
        case xmlErrorEnvelope
        case wrongContainerFlac
        case http429RetryAfter(Int)
    }

    private let mp3: Data
    private let flac: Data
    private let bitRatesByID: [String: Int]
    private let advertisesMp3Ranges: Bool
    private let mode: Mode
    private let listener: NWListener
    private let queue = DispatchQueue(label: "dulcet.test.dlq.loopback")
    private let lock = NSLock()
    private var queries: [String] = []
    private(set) var baseURL: URL = URL(string: "http://127.0.0.1:1")!

    init(
        mp3: Data,
        flac: Data,
        bitRatesByID: [String: Int],
        advertisesMp3Ranges: Bool,
        mode: Mode
    ) throws {
        self.mp3 = mp3
        self.flac = flac
        self.bitRatesByID = bitRatesByID
        self.advertisesMp3Ranges = advertisesMp3Ranges
        self.mode = mode
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: .any)
        listener = try NWListener(using: params)
        let ready = DispatchSemaphore(value: 0)
        listener.stateUpdateHandler = { state in
            if case .ready = state { ready.signal() }
            if case .failed = state { ready.signal() }
        }
        listener.newConnectionHandler = { [weak self] connection in
            self?.handle(connection)
        }
        listener.start(queue: queue)
        _ = ready.wait(timeout: .now() + 5)
        guard let port = listener.port else {
            listener.cancel()
            throw URLError(.cannotConnectToHost)
        }
        baseURL = URL(string: "http://127.0.0.1:\(port.rawValue)")!
    }

    func stop() { listener.cancel() }

    func streamQueries(for rawID: String) -> [String] {
        lock.withLock {
            queries.filter { $0.contains("/stream") && $0.contains("id=\(rawID)") }
        }
    }

    private func handle(_ connection: NWConnection) {
        connection.start(queue: queue)
        receive(connection, accumulated: Data())
    }

    private func receive(_ connection: NWConnection, accumulated: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            var buffer = accumulated
            if let data { buffer.append(data) }
            if buffer.range(of: Data("\r\n\r\n".utf8)) != nil {
                respond(connection, requestData: buffer)
            } else if error != nil || isComplete {
                connection.cancel()
            } else {
                receive(connection, accumulated: buffer)
            }
        }
    }

    private func respond(_ connection: NWConnection, requestData: Data) {
        let request = String(decoding: requestData, as: UTF8.self)
        let target = request.split(separator: " ").dropFirst().first.map(String.init) ?? ""
        lock.withLock { queries.append(target) }
        let path = target.split(separator: "?").first.map(String.init) ?? ""
        let items = URLComponents(string: "http://127.0.0.1\(target)")?.queryItems ?? []
        let queryMap = Dictionary(items.map { ($0.name, $0.value ?? "") }, uniquingKeysWith: { _, latest in latest })

        let response: Data
        if path.contains("ping") {
            let body = Data(#"{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"test"}}"#.utf8)
            response = httpResponse(status: "200 OK", contentType: "application/json", body: body)
        } else if path.contains("getOpenSubsonicExtensions") {
            let ext = advertisesMp3Ranges ? #"[{"name":"dulcetMp3Ranges","versions":[1]}]"# : "[]"
            let body = Data(#"{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonic":true,"openSubsonicExtensions":\#(ext)}}"#.utf8)
            response = httpResponse(status: "200 OK", contentType: "application/json", body: body)
        } else if path.contains("getSong") {
            let id = queryMap["id"] ?? ""
            let rate = bitRatesByID[id] ?? 960
            let body = Data(#"{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"\#(id)","bitRate":\#(rate)}}}"#.utf8)
            response = httpResponse(status: "200 OK", contentType: "application/json", body: body)
        } else if path.contains("stream") {
            if queryMap["format"] == "raw" {
                response = httpResponse(status: "200 OK", contentType: "audio/flac", body: flac)
            } else {
                switch mode {
                case .chunkedNoLength:
                    var chunked = Data("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".utf8)
                    chunked.append(Data("\(String(mp3.count, radix: 16))\r\n".utf8))
                    chunked.append(mp3)
                    chunked.append(Data("\r\n0\r\n\r\n".utf8))
                    response = chunked
                case .exactMp3:
                    response = httpResponse(status: "200 OK", contentType: "audio/mpeg", body: mp3)
                case .truncatedExactLength:
                    var truncated = Data("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nContent-Length: \(mp3.count + 200)\r\nConnection: close\r\n\r\n".utf8)
                    truncated.append(mp3)
                    response = truncated
                case .jsonErrorEnvelope:
                    let err = Data(#"{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":0,"message":"cannot transcode"}}}"#.utf8)
                    response = httpResponse(status: "200 OK", contentType: "audio/mpeg", body: err)
                case .xmlErrorEnvelope:
                    let err = Data(#"<?xml version="1.0" encoding="UTF-8"?><subsonic-response status="failed" version="1.16.1"><error code="50" message="denied"/></subsonic-response>"#.utf8)
                    response = httpResponse(status: "200 OK", contentType: "audio/mpeg", body: err)
                case .wrongContainerFlac:
                    response = httpResponse(status: "200 OK", contentType: "audio/flac", body: flac)
                case let .http429RetryAfter(seconds):
                    let err = Data(#"{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":0,"message":"busy"}}}"#.utf8)
                    var busy = Data("HTTP/1.1 429 Too Many Requests\r\nContent-Type: application/json\r\nRetry-After: \(seconds)\r\nContent-Length: \(err.count)\r\nConnection: close\r\n\r\n".utf8)
                    busy.append(err)
                    response = busy
                }
            }
        } else {
            response = httpResponse(status: "404 Not Found", contentType: "text/plain", body: Data())
        }
        connection.send(content: response, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
            connection.cancel()
        })
    }

    private func httpResponse(status: String, contentType: String, body: Data) -> Data {
        var data = Data("HTTP/1.1 \(status)\r\nContent-Type: \(contentType)\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n".utf8)
        data.append(body)
        return data
    }
}
