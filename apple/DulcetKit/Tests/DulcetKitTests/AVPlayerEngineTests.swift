import AVFoundation
import Dispatch
import Foundation
import MediaPlayer
import Testing
@testable import DulcetKit

#if os(macOS)
import CoreAudio
import Network
import os
#endif

@Suite(.serialized)
@MainActor
struct SoundCheckEngineTests {
    @Test
    func corruptValuesCannotSilenceOrBoostPlayback() {
        func level(_ db: Double, _ peak: Double? = nil) -> Float? {
            DulcetSoundCheck.gain(enabled: true, trackGainDb: db, trackPeak: peak, isAtmos: false)
        }
        for db in [-10000.0, -1000, -41, 41, 1000, .infinity, -.infinity] {
            #expect(level(db) == nil)
        }
        for peak in [0.0, -1, 11, 1e100, .infinity, .nan] {
            #expect(level(-8, peak) == level(-8))
        }
        #expect(level(-40) == 0.1)
        #expect(level(40) == 1)
        #expect(level(0, 10) == 0.1)
    }

    @Test(arguments: [0.0, 1.0])
    func pendingMixCannotHoldNaturalEnd(fade: Double) async throws {
        let player = AVQueuePlayer()
        player.isMuted = true
        let clock = ManualAVPlayerEngineClock()
        let resource = SuspendedPlaybackResource()
        let events = PlaybackEventRecorder()
        let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: true,
            audioSession: RecordingAudioSession(), systemMediaControls: RecordingSystemMediaControls())
        engine.setEventListener { events.append($0) }
        defer {
            engine.execute(.release(commandID: .init("cleanup"))) { _ in }
            resource.resume(with: makePCMWave(duration: 4))
        }
        let first = plan()
        var next = plan(resource: resource, session: "second", attempt: "second")
        let listen = DulcetSoundCheckSession(stereoGain: 0.25)
        next.soundCheckSession = listen
        next.soundCheckGain = listen.stereoGain
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .setCrossfade(commandID: .init("fade"), attemptID: first.attemptID, duration: fade))
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        try await waitUntil("mix discovery must open the suspended resource", engine: engine) { resource.requestCount > 0 }
        _ = await execute(engine, .play(commandID: .init("play")))
        engine.reportCurrentItemEndedForTesting()
        #expect(events.containsAdvance(old: first.attemptID, new: next.attemptID))
        #expect(listen.stereoGain == nil)
        #expect(player.currentItem != nil && player.currentItem?.audioMix == nil)
        clock.advanceMonotonic(by: DulcetAVPlayerEngine.startupRecoveryVerdictBudget)
        #expect(clock.fireScheduledDeadline())
        #expect(events.snapshot.contains(.failedBeforeStart(attemptID: next.attemptID, error: .engine)))
    }

#if !os(tvOS)
    /// Two listeners, each with a file of their own, joined as SharePlay joins two devices. Apple TV has no listening together.
    @Test
    func twoListenersPauseSeekSkipAndEndTogether() async throws {
        guard #available(macOS 26, iOS 26, *) else { return }
        nonisolated(unsafe) let medium = AVPlaybackCoordinationMedium()
        struct Listener { let player: AVQueuePlayer, engine: DulcetAVPlayerEngine, events: PlaybackEventRecorder }
        let both: [Listener] = (0..<2).map { _ in
            let player = AVQueuePlayer()
            player.isMuted = true
            let events = PlaybackEventRecorder()
            let engine = DulcetAVPlayerEngine(player: player, clock: DulcetAVPlayerEngineSystemClock(), usesAVFoundationMediaStack: true,
                                              audioSession: RecordingAudioSession(), systemMediaControls: RecordingSystemMediaControls())
            engine.setEventListener { events.append($0) }
            engine.joinGroup(currentName: nil) { try? $0.coordinate(using: medium) }
            return Listener(player: player, engine: engine, events: events)
        }
        defer { for one in both { one.engine.execute(.release(commandID: .init("cleanup"))) { _ in } } }
        func song(_ name: String, _ who: Int, seconds: Double) -> DulcetPlaybackPlan {
            var song = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: seconds)),
                            session: "\(name)-\(who)", attempt: "\(name)-\(who)")
            song.sharedName = name
            return song
        }
        @Sendable func apart() -> Double { abs(both[0].player.currentTime().seconds - both[1].player.currentTime().seconds) }
        @Sendable func plays(_ who: Int) -> Bool { both[who].player.timeControlStatus == .playing }
        // The second joins a song that plays. Two Plays in the same hundredth of a second can leave one player waiting.
        for (who, one) in both.enumerated() {
            _ = await execute(one.engine, .prepare(commandID: .init("prepare"), plan: song("a#1", who, seconds: 60)))
            _ = await execute(one.engine, .play(commandID: .init("play")))
            try await waitUntil("listener \(who) never played", engine: one.engine) {
                one.events.snapshot.contains { if case .playbackProgressBegan = $0 { true } else { false } }
            }
        }
        try await waitUntil("the two never met", engine: both[1].engine) { plays(0) && plays(1) && apart() < 0.1 }

        _ = await execute(both[0].engine, .pause(commandID: .init("pause")))
        try await waitUntil("the pause never arrived", engine: both[1].engine) {
            both[1].events.snapshot.contains { if case .paused = $0 { true } else { false } }
        }
        // Nobody presses Play before the players stand still. Asked for within hundredths of a second, it can lose to the pause.
        try await waitUntil("the two never stood still", engine: both[0].engine) { both.allSatisfy { $0.player.timeControlStatus == .paused } }
        try await Task.sleep(for: .milliseconds(500))
        _ = await execute(both[1].engine, .play(commandID: .init("again")))
        try await waitUntil("the other's Play never arrived", engine: both[0].engine) {
            both[0].events.snapshot.contains { if case .resumed = $0 { true } else { false } }
        }
        _ = await execute(both[0].engine, .seek(commandID: .init("seek"), position: 40))
        try await waitUntil("the jump never arrived", engine: both[1].engine) {
            both[1].events.snapshot.contains { if case let .seekCompleted(_, _, to) = $0 { to > 39 } else { false } }
        }
        try await waitUntil("the two came apart", engine: both[1].engine) { plays(0) && plays(1) && apart() < 0.1 }

        // One skips; the other hears its song until the queue reaches it.
        _ = await execute(both[0].engine, .handOver(commandID: .init("skip"), plan: song("b#2", 0, seconds: 6), playing: true))
        try await Task.sleep(for: .milliseconds(700))
        #expect(!both[1].events.snapshot.contains { if case .skipped = $0 { true } else { false } })
        _ = await execute(both[1].engine, .handOver(commandID: .init("skip"), plan: song("b#2", 1, seconds: 6), playing: true))
        for (who, one) in both.enumerated() {
            _ = await execute(one.engine, .preloadNext(commandID: .init("next"), plan: song("c#3", who, seconds: 60)))
        }
        try await waitUntil("the song's own end did not lead on", engine: both[1].engine, timeout: 40) {
            both.enumerated().allSatisfy { $1.events.containsAdvance(old: .init("b#2-\($0)"), new: .init("c#3-\($0)")) }
        }
        try await waitUntil("the next song came apart", engine: both[1].engine) { plays(0) && plays(1) && apart() < 0.1 }

        // One lets go of its song; the other doesn't notice.
        let pauses = both[0].events.snapshot.count { if case .paused = $0 { true } else { false } }
        _ = await execute(both[1].engine, .stop(commandID: .init("missing")))
        try await Task.sleep(for: .seconds(1))
        #expect(plays(0) && both[0].events.snapshot.count { if case .paused = $0 { true } else { false } } == pauses)
    }
#endif

    /// The player reports an empty queue while the insertion is pending and again after a song that
    /// ended before its first progress sample. Neither is a dropped song, which would be put in again.
    @Test
    func aVeryShortSongThatTookOverPlaysOnce() async throws {
        let player = AVQueuePlayer()
        player.isMuted = true
        let events = PlaybackEventRecorder()
        let engine = DulcetAVPlayerEngine(player: player, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: true, discoverAudioTracks: { asset in
                try await Task.sleep(for: .seconds(60))
                return try await asset.loadTracks(withMediaType: .audio)
            }, audioSession: RecordingAudioSession(), systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        engine.setEventListener { events.append($0) }
        let first = plan()
        var next = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 0.3)),
                        session: "second", attempt: "second")
        next.soundCheckGain = 0.25
        let nextID = next.attemptID
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("the short song never took over", engine: engine, timeout: 60) {
            events.containsAdvance(old: first.attemptID, new: nextID)
        }
        try await waitUntil("the short song never ended", engine: engine, timeout: 60) {
            #expect(player.items().count <= 1)
            return events.snapshot.contains { if case .endedNaturally(nextID, _) = $0 { true } else { false } }
        }
        try await Task.sleep(for: .milliseconds(1500))
        try await requireEngineQueueDrain(engine)
        #expect(player.items().isEmpty)
        #expect(events.snapshot.filter { if case .endedNaturally(nextID, _) = $0 { true } else { false } }.count == 1)
    }

    /// A hosted simulator twice left the queue empty after this handover: the player's own advance
    /// past the ended song took the one just put in its place.
    @Test(arguments: [false, true])
    func naturalEndStartsPlayableSuccessorWithoutWaitingForDiscovery(playerDropsIt: Bool) async throws {
        let player = AVQueuePlayer()
        player.isMuted = true
        let events = PlaybackEventRecorder()
        let engine = DulcetAVPlayerEngine(player: player, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: true, discoverAudioTracks: { asset in
                try await Task.sleep(for: .seconds(60))
                return try await asset.loadTracks(withMediaType: .audio)
            }, audioSession: RecordingAudioSession(), systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        engine.setEventListener { events.append($0) }
        let first = plan()
        var next = plan(session: "second", attempt: "second")
        next.soundCheckGain = 0.25
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("no outgoing progress", engine: engine) { player.currentTime().seconds > 0 }
        let initial = ProcessInfo.processInfo.systemUptime - player.currentTime().seconds
        let nextID = next.attemptID
        if playerDropsIt {
            try await waitUntil("no handover", engine: engine, timeout: 60) {
                events.containsAdvance(old: first.attemptID, new: nextID) && !player.items().isEmpty
            }
            player.removeAllItems()
        }
        try await waitUntil("discovery held a playable successor", engine: engine, timeout: 8, mediaState: {
            "items=\(player.items().map(\.status.rawValue)) control=\(player.timeControlStatus.rawValue) events=\(events.snapshot)"
        }) {
            events.containsAdvance(old: first.attemptID, new: nextID) &&
                player.currentTime().seconds > 0
        }
        let second = ProcessInfo.processInfo.systemUptime - player.currentTime().seconds
        print("SOUND CHECK late fallback boundary_ms=\((second - initial - 2) * 1000)")
        #expect(player.currentItem != nil && player.currentItem?.audioMix == nil)
    }

    @Test
    func targetPeakAndBypass() throws {
        func gain(_ db: Double?, peak: Double? = nil, enabled: Bool = true, atmos: Bool = false) -> Float? {
            DulcetSoundCheck.gain(enabled: enabled, trackGainDb: db, trackPeak: peak, isAtmos: atmos)
        }
        let adjusted = try #require(gain(-8))
        #expect(abs(adjusted - 0.501187) < 0.00001)
        #expect(gain(-3, peak: 2) == 0.5)
        #expect(gain(4, peak: 0.2) == 1)
        #expect(gain(-8, peak: 0) == gain(-8))
        #expect(gain(nil, peak: 2) == nil)
        #expect(gain(.nan) == nil)
        #expect(gain(-8, enabled: false) == nil)
        #expect(gain(-8, atmos: true) == nil)
    }

    #if !os(tvOS)
    @Test
    func atmosBypassesLiveAndSavedEQ() async throws {
        let player = AVQueuePlayer()
        player.isMuted = true
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        engine.selectEQ("Pop")
        var song = plan()
        song.isAtmosRendition = true
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: song))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("no progress", engine: engine) { player.currentTime().seconds > 0 }
        engine.selectEQ("Rock")
        try await waitUntil("no progress", engine: engine) { player.currentTime().seconds > 0.5 }
        let item = try #require(player.currentItem)
        #expect(item.audioMix == nil)
    }

    @Test
    func equalizerChangesOnPlayingItem() async throws {
        let player = AVQueuePlayer()
        player.isMuted = true
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("no progress", engine: engine) { player.currentTime().seconds > 0 }
        let item = try #require(player.currentItem)
        #expect(item.audioMix == nil)
        engine.selectEQ("Rock")
        try await waitUntil("missing EQ", engine: engine) {
            item.audioMix?.inputParameters.first?.audioTapProcessor != nil
        }
        let tap = item.audioMix?.inputParameters.first?.audioTapProcessor
        engine.selectEQ("Jazz")
        try await waitUntil("no further playback", engine: engine) { player.currentTime().seconds > 0.5 }
        #expect(player.currentItem === item)
        #expect(item.audioMix?.inputParameters.first?.audioTapProcessor === tap)
    }
    #endif

    @Test
    func overlappingPlayersKeepBothItemMixes() async throws {
        let outgoing = AVQueuePlayer()
        let incoming = AVQueuePlayer()
        outgoing.isMuted = true
        incoming.isMuted = true
        let engine = DulcetAVPlayerEngine(player: outgoing, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: true, makeCrossfadePlayer: { item in
                incoming.insert(item, after: nil)
                return incoming
            }, audioSession: RecordingAudioSession(), systemMediaControls: RecordingSystemMediaControls())
        #if !os(tvOS)
        engine.selectEQ("Acoustic")
        #endif
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        var first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 6)))
        first.soundCheckGain = 0.25
        var next = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 6)),
                        session: "next", attempt: "next")
        next.soundCheckGain = 0.5
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .setCrossfade(commandID: .init("arm"), attemptID: first.attemptID, duration: 3))
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("both decoders must run during the fade", engine: engine, timeout: 15) {
            guard let fade = engine.crossfadeStateForTesting() else { return false }
            return fade.incomingRate > 0 && fade.outgoingRate > 0 &&
                fade.incomingVolume > 0 && fade.outgoingVolume > 0
        }
        #if !os(tvOS)
        #expect(outgoing.currentItem?.audioMix?.inputParameters.first?.audioTapProcessor != nil)
        #expect(incoming.currentItem?.audioMix?.inputParameters.first?.audioTapProcessor != nil)
        #endif
        #expect(volume(outgoing.currentItem) == 0.25)
        #expect(volume(incoming.currentItem) == 0.5)
    }

    private func volume(_ item: AVPlayerItem?) -> Float? {
        var value: Float = 0
        guard item?.audioMix?.inputParameters.first?.getVolumeRamp(
            for: .zero, startVolume: &value, endVolume: nil, timeRange: nil
        ) == true else { return nil }
        return value
    }

    @Test
    func compareMutedQueueTiming() async throws {
        // Sample media clocks, not rendered samples. Compare against the same silent PCM
        // without a mix. Subtract elapsed media time to reduce polling error at each end.
        for mixed in [false, true, true, false] {
            let player = AVQueuePlayer()
            player.isMuted = true
            let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
            defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
            var first = plan()
            var next = plan(session: "next", attempt: "next")
            if mixed { first.soundCheckGain = 0.25; next.soundCheckGain = 0.5 }
            let start = ProcessInfo.processInfo.systemUptime
            _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
            _ = await execute(engine, .play(commandID: .init("play")))
            try await waitUntil("no first progress", engine: engine) { player.currentTime().seconds > 0 }
            let initial = ProcessInfo.processInfo.systemUptime - player.currentTime().seconds
            let original = try #require(player.currentItem)
            _ = await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
            try await waitUntil("no queued item", engine: engine) { player.items().count == 2 }
            try await waitUntil("no advance", engine: engine) {
                player.currentItem !== original && player.currentTime().seconds > 0
            }
            let second = ProcessInfo.processInfo.systemUptime - player.currentTime().seconds
            let excess = second - initial - 2 // first fixture lasts exactly two seconds
            print("SOUND CHECK timing mixed=\(mixed) start_ms=\((initial - start) * 1000) boundary_ms=\(excess * 1000)")
            #expect(excess < 1, "a long pause cannot pass as a normal queue advance")
        }
    }

    #if !os(tvOS)
    enum RefreshScenario: CaseIterable, Sendable {
        case call, callWithReplacement, nativeAdvance, crossfade
    }

    @Test(arguments: RefreshScenario.allCases)
    func refreshWithEQOff(_ scenario: RefreshScenario) async throws {
        let session = RecordingAudioSession()
        let player = AVQueuePlayer()
        player.isMuted = true
        let engine = DulcetAVPlayerEngine(player: player, audioSession: session, systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        engine.selectEQ("")
        let first = plan()
        let next = plan(session: "next", attempt: "next")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("no start", engine: engine) { player.currentTime().seconds > 0.25 }
        let asset = try #require(player.currentItem?.asset as? AVURLAsset)
        let loader = try #require(asset.resourceLoader.delegate as? DulcetAVAssetResourceLoaderDelegate)
        let resumesManually = scenario == .nativeAdvance || scenario == .crossfade
        if resumesManually {
            if scenario == .crossfade {
                _ = await execute(engine, .setCrossfade(commandID: .init("fade"), attemptID: first.attemptID, duration: 0.5))
            }
            _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        } else {
            session.publish(.interruptionBegan)
            try await requireEngineQueueDrain(engine)
        }
        loader.failureHandler(first.attemptID, .authentication, .unauthorized)
        try await requireEngineQueueDrain(engine)
        try #require(events.snapshot.contains(.sourceRefreshRequired(attemptID: first.attemptID, reason: .unauthorized)))
        if resumesManually {
            _ = await execute(engine, .play(commandID: .init("again")))
            try await waitUntil("no advance after Play", engine: engine, timeout: 5) {
                events.containsAdvance(old: first.attemptID, new: next.attemptID)
            }
        } else {
            var resumedAttempt = first.attemptID
            if scenario == .callWithReplacement {
                let replacement = plan(session: "session", attempt: "replacement")
                let result = await execute(engine, .replaceCurrent(commandID: .init("replace"), plan: replacement))
                try #require(result == .accepted(commandID: .init("replace")))
                resumedAttempt = replacement.attemptID
            }
            session.publish(.interruptionEnded(systemAllowsResume: true))
            try await requireEngineQueueDrain(engine)
            #expect(events.snapshot.contains(.interruptionEnded(attemptID: resumedAttempt, shouldResume: true)))
            try await waitUntil("no resume after call", engine: engine, timeout: 3) { player.rate > 0 }
        }
    }

    @Test(arguments: [DulcetPlaybackSourceRefreshReason.unauthorized, .expired])
    func lateSourceRefreshSilencesScheduledSuccessor(_ reason: DulcetPlaybackSourceRefreshReason) async throws {
        let outgoing = AVQueuePlayer()
        let incoming = AVQueuePlayer()
        outgoing.isMuted = true
        incoming.isMuted = true
        let engine = DulcetAVPlayerEngine(player: outgoing, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: true, makeCrossfadePlayer: { item in
                incoming.insert(item, after: nil)
                return incoming
            }, audioSession: RecordingAudioSession(), systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        engine.selectEQ("Dance")
        let first = plan()
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("no start", engine: engine) { outgoing.currentTime().seconds > 0 }
        let asset = try #require(outgoing.currentItem?.asset as? AVURLAsset)
        let loader = try #require(asset.resourceLoader.delegate as? DulcetAVAssetResourceLoaderDelegate)
        let next = plan(session: "next", attempt: "next")
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        try await waitUntil("no scheduled start", engine: engine) {
            outgoing.currentTime().seconds >= 1.8 && incoming.rate > 0
        }
        _ = await execute(engine, .setVolume(commandID: .init("gain"), volume: 0.375))
        #expect(incoming.volume == 0.375)
        // Inject at the loader callback so the failure uses the normal engine queue.
        loader.failureHandler(first.attemptID, .authentication, reason)
        try await Task.sleep(for: .milliseconds(560))
        let elapsed = incoming.currentTime().seconds
        print("EQ refresh \(reason) gain=\(incoming.volume) rate=\(incoming.rate) elapsed=\(elapsed)")
        #expect(events.snapshot.contains(.sourceRefreshRequired(attemptID: first.attemptID, reason: reason)))
        #expect(engine.currentPlayerIdentityForTesting() == ObjectIdentifier(outgoing))
        #expect(outgoing.rate == 0)
        #expect(incoming.volume == 0)
        #expect(incoming.rate == 0)
        #expect(elapsed < 0.01)
    }

    @Test(arguments: [false, true])
    func scheduledStartWithOutgoingItemStillAttached(nativePause: Bool) async throws {
        let outgoing = AVQueuePlayer()
        let incoming = AVQueuePlayer()
        outgoing.isMuted = true
        incoming.isMuted = true
        let controls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(player: outgoing, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: true, makeCrossfadePlayer: { item in
                incoming.insert(item, after: nil)
                return incoming
            }, audioSession: RecordingAudioSession(), systemMediaControls: controls)
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        engine.selectEQ("Acoustic")
        let first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: nativePause ? 2 : 6)))
        let next = plan(session: "next", attempt: "next")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("no start", engine: engine) { outgoing.currentTime().seconds > 0 }
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        try await waitUntil("no preroll", engine: engine) { engine.preparedCrossfadeStateForTesting()?.isReady == true }
        if !nativePause {
            // Reproduce the clock/audio mismatch after an inaccurate FLAC seek.
            // Only the reported duration is short. Both decoders keep real time.
            engine.reportCurrentItemDurationForTesting(2, seekability: .seekable)
        }
        try await waitUntil("no scheduled start", engine: engine, timeout: 3) {
            outgoing.currentTime().seconds >= 1.8 && incoming.rate > 0
        }
        try #require(incoming.rate > 0)
        _ = await execute(engine, .setVolume(commandID: .init("gain"), volume: 0.375))
        #expect(incoming.volume == 0.375)
        if nativePause {
            outgoing.pause()
            try await Task.sleep(for: .milliseconds(600))
            #expect(engine.currentPlayerIdentityForTesting() == ObjectIdentifier(outgoing))
            #expect(incoming.rate == 0)
            #expect(incoming.volume == 0)
            #expect(incoming.currentTime().seconds < 0.01)
        } else {
            try await waitUntil("successor never started", engine: engine, timeout: 1) {
                incoming.currentTime().seconds > 0.05
            }
            // The decoder still runs during the grace period, but only the
            // successor should have gain, even if the listener changes volume.
            #expect(outgoing.rate > 0 && outgoing.volume == 0)
            _ = await execute(engine, .setVolume(commandID: .init("adjust"), volume: 0.5))
            #expect(outgoing.volume == 0 && incoming.volume == 0.5)
            try await waitUntil("no handoff despite scheduled playback", engine: engine, timeout: 1) {
                engine.currentPlayerIdentityForTesting() == ObjectIdentifier(incoming)
            }
            let elapsed = incoming.currentTime().seconds
            print("EQ overdue handoff elapsed=\(elapsed) outgoingRate=\(outgoing.rate)")
            // Handed over 270 ms after the deadline, plus what a busy host adds (0.304 s was seen).
            // Without the guard the outgoing song would hold it for its remaining four seconds.
            #expect(elapsed > 0 && elapsed <= 1)
            #expect(outgoing.rate == 0)
            #expect(outgoing.currentItem == nil)
            #expect(incoming.rate > 0 && incoming.volume == 0.5)
            #expect(events.containsAdvance(old: first.attemptID, new: next.attemptID))
            let publication = try #require(controls.publications.first { $0.sessionID == next.playbackSessionID })
            #expect(publication.position > 0 && publication.position <= 1)
        }
    }

    @Test(arguments: [false, true])
    func equalizedQueuePrerollsWithoutOverlap(delayedPromotion: Bool) async throws {
        let queue = DispatchQueue(label: "test.eq.handoff")
        let controls = RecordingSystemMediaControls()
        let outgoing = AVQueuePlayer()
        let incoming = AVQueuePlayer()
        outgoing.volume = 0.625
        outgoing.isMuted = true
        incoming.isMuted = true
        let engine = DulcetAVPlayerEngine(player: outgoing, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: true, makeCrossfadePlayer: { item in
                incoming.insert(item, after: nil)
                return incoming
            }, audioSession: RecordingAudioSession(), systemMediaControls: controls, queue: queue)
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        engine.selectEQ("Dance")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("no start", engine: engine) { outgoing.currentTime().seconds > 0 }
        let start = ProcessInfo.processInfo.systemUptime - outgoing.currentTime().seconds
        let next = plan(session: "next", attempt: "next")
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        try await waitUntil("no preroll", engine: engine) { engine.preparedCrossfadeStateForTesting()?.isReady == true }
        let queued = try #require(incoming.currentItem)
        #expect(queued.audioMix?.inputParameters.first?.audioTapProcessor != nil)
        engine.selectEQ("Rock")
        var observedPosition = 0.0
        if delayedPromotion {
            try await waitUntil("no scheduled start", engine: engine) {
                outgoing.currentTime().seconds >= 1.8 && incoming.rate > 0
            }
            // Leave AVFoundation running while the engine cannot process the end notification. The
            // engine is held until the next song is heard, however late a busy host starts it.
            let began = ProcessInfo.processInfo.systemUptime
            let hold = DispatchSemaphore(value: 0)
            queue.async { _ = hold.wait(timeout: .now() + 6) }
            defer { hold.signal() }
            var wrongGain: Float?
            while observedPosition <= 0.2, ProcessInfo.processInfo.systemUptime - began < 5 {
                let position = incoming.currentTime().seconds
                if outgoing.currentItem == nil && position > 0 {
                    if incoming.volume != 0.625 { wrongGain = incoming.volume }
                    observedPosition = position
                }
                try await Task.sleep(for: .milliseconds(2))
            }
            print("EQ delayed position=\(observedPosition) gain=\(incoming.volume)")
            #expect(observedPosition > 0.15)
            #expect(wrongGain == nil)
        }
        try await waitUntil("no promotion", engine: engine) {
            engine.currentPlayerIdentityForTesting() == ObjectIdentifier(incoming) &&
                incoming.volume > 0 && incoming.currentTime().seconds > 0
        }
        let excess = ProcessInfo.processInfo.systemUptime - incoming.currentTime().seconds - start - 2
        print("EQ queue boundary_ms=\(excess * 1000)")
        if delayedPromotion {
            let first = try #require(controls.publications.first { $0.sessionID == next.playbackSessionID })
            print("EQ first published position=\(first.position)")
            #expect(first.position >= observedPosition)
            #expect(first.position <= incoming.currentTime().seconds + 0.01)
        }
        #expect(incoming.currentItem === queued)
        #expect(engine.crossfadeStateForTesting() == nil)
        #expect(abs(excess) < 0.05)
    }
    #endif

    @Test
    func nativeQueueAdvanceKeepsIncomingMixFromTimeZero() async throws {
        let player = AVQueuePlayer()
        player.isMuted = true
        player.volume = 0.75
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        var first = plan()
        first.soundCheckGain = 0.25
        var next = plan(session: "next", attempt: "next")
        next.soundCheckGain = 0.5
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        try await waitUntil("first not attached", engine: engine) { player.currentItem != nil }
        _ = await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
        try await waitUntil("preload not attached", engine: engine) { player.items().count == 2 }
        #expect(volume(player.currentItem) == 0.25)
        #expect(volume(player.items().last) == 0.5)
        // Moving to the crossfade decoder and back creates two fresh items on the same asset.
        _ = await execute(engine, .setCrossfade(commandID: .init("arm"), attemptID: first.attemptID, duration: 1))
        #expect(engine.preparedCrossfadeStateForTesting() != nil)
        _ = await execute(engine, .setCrossfade(commandID: .init("zero"), attemptID: first.attemptID, duration: 0))
        #expect(volume(player.items().last) == 0.5)
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("incoming item never played", engine: engine, timeout: 15) {
            player.items().count == 1 && player.currentTime().seconds > 0
        }
        #expect(volume(player.currentItem) == 0.5)
        #expect(player.volume == 0.75)
    }
}

/// Real decoded PCM drives the boundary; these fail if overlap is merely reported without
/// running both players, if the gain ignores master volume, or if a tail leaks playback events.
@Suite(.serialized)
struct AVPlayerGainTests {
    /// AVPlayer has been seen to drop a write of `volume` under audio-device load: a newer value
    /// overtaken by an older one, still reported a second later (4 of 200 writes in two loaded
    /// runs before the engine verified its writes). Every gain the engine sets must take effect.
    @Test
    func everyVolumeWriteTakesEffectEvenWhenWritesFollowEachOtherClosely() async throws {
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        _ = await execute(engine, .prepare(commandID: .init("prepare"),
            plan: plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 30)))))
        _ = await execute(engine, .play(commandID: .init("play")))
        let targets: [Double] = [0, 0.4, 0, 0.02]
        for index in 0..<200 {
            let target = targets[index % targets.count]
            #expect(await execute(engine, .setVolume(commandID: .init("v\(index)"), volume: target)) ==
                .completed(commandID: .init("v\(index)"), result: .withoutData))
            try await waitUntil("write \(index) of \(target) never took effect", engine: engine, timeout: 1,
                                mediaState: { "player_volume=\(engine.currentPlayerVolumeForTesting())" }) {
                engine.currentPlayerVolumeForTesting() == Float(target)
            }
        }
    }
}

@Suite(.serialized)
struct AVPlayerCrossfadeTests {
    /// The owner decides what follows a song that never opened. The next one must not start by itself.
    @Test
    func aNextSongDoesNotStartOverOneThatFailedToOpen() async throws {
        let player = AVQueuePlayer()
        player.isMuted = true
        let events = PlaybackEventRecorder()
        let engine = DulcetAVPlayerEngine(player: player, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: true, discoverAudioTracks: { asset in
                let tracks = try await asset.loadTracks(withMediaType: .audio)
                guard try await asset.load(.duration).seconds > 3 else { return tracks }
                return []
            }, audioSession: RecordingAudioSession(), systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        engine.setEventListener { events.append($0) }
        var first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 6)))
        first.soundCheckGain = 0.25
        let held = SuspendedPlaybackResource()
        var next = plan(resource: held, session: "second", attempt: "second")
        next.soundCheckGain = 0.25
        let firstID = first.attemptID
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("the first song did not fail to open", engine: engine) {
            events.snapshot.contains { if case .failedBeforeStart(firstID, _) = $0 { true } else { false } }
        }
        held.resume(with: makePCMWave(duration: 1))
        try await Task.sleep(for: .seconds(2))
        #expect(player.items().isEmpty)
        #expect(!events.containsAdvance(old: firstID, new: next.attemptID))
    }

    #if !os(tvOS)
    /// Its address has to be renewed first; only the owner can bring it back.
    @Test
    func aNextSongWaitingForANewAddressStaysOutOfTheQueue() async throws {
        let player = AVQueuePlayer()
        player.isMuted = true
        let events = PlaybackEventRecorder()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        engine.setEventListener { events.append($0) }
        engine.selectEQ("Pop")
        let next = plan(resource: FailingPlaybackResource(error: .transport, refreshReason: .expired),
                        session: "second", attempt: "second")
        let nextID = next.attemptID
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        try await waitUntil("the next song's address did not expire", engine: engine) {
            events.snapshot.contains { if case .sourceRefreshRequired(nextID, _) = $0 { true } else { false } }
        }
        engine.selectEQ("")
        _ = await execute(engine, .replaceCurrent(commandID: .init("replace"), plan: plan(attempt: "replacement")))
        try await waitUntil("the replacement never joined the queue", engine: engine) { !player.items().isEmpty }
        try await requireEngineQueueDrain(engine)
        #expect(player.items().count == 1)
    }
    #endif

    /// A drained read answers AVFoundation with an error, which ends the opening of the whole
    /// asset. A takeover before the next song has opened must not leave it on that asset.
    @Test(arguments: ["crossfade", "end", "replacement"])
    func aTakeoverWhileTheNextSongOpensKeepsItPlayable(takeover: String) async throws {
        let player = AVQueuePlayer()
        player.isMuted = true
        let events = PlaybackEventRecorder()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        engine.setEventListener { events.append($0) }
        let first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: takeover == "end" ? 2 : 20)))
        let opening = SuspendedPlaybackResource()
        var next = plan(resource: opening, session: "second", attempt: "second")
        // Sound Check resolves the mix before the item joins the queue, so its discovery is what is open.
        if takeover != "crossfade" { next.soundCheckGain = 0.25 }
        let nextID = next.attemptID
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        // A queued item reads only once the queue plays. A discovery reads at once, and must, or a
        // slow host could end the short first song before there is an opening to interrupt.
        if takeover == "crossfade" { _ = await execute(engine, .play(commandID: .init("play"))) }
        try await waitUntil("the next song never asked for its first bytes", engine: engine, timeout: 60) {
            opening.requestCount > 0
        }
        if takeover != "crossfade" { _ = await execute(engine, .play(commandID: .init("play"))) }
        switch takeover {
        case "crossfade":
            _ = await execute(engine, .setCrossfade(commandID: .init("fade"), attemptID: first.attemptID, duration: 2))
        case "replacement":
            _ = await execute(engine, .replaceCurrent(commandID: .init("replace"), plan: plan(
                resource: InMemoryPlaybackResource(data: makePCMWave(duration: 20)), attempt: "replacement")))
        default:
            try await waitUntil("the first song never handed over", engine: engine, timeout: 60) {
                events.containsAdvance(old: first.attemptID, new: nextID)
            }
        }
        opening.resume(with: makePCMWave(duration: 6))
        try await waitUntil("the next song did not survive the takeover", engine: engine, timeout: 30,
                            mediaState: { "items=\(player.items().map(\.status.rawValue)) events=\(events.snapshot)" }) {
            switch takeover {
            case "crossfade": engine.preparedCrossfadeStateForTesting()?.isReady == true
            case "replacement": player.items().count == 2 && player.items().last?.audioMix != nil
                && player.currentItem?.audioMix == nil
            default: player.currentTime().seconds > 0
            }
        }
        #expect(!events.snapshot.contains {
            switch $0 {
            case let .failedBeforeStart(id, _), let .failedAfterPartial(id, _, _): id == nextID
            default: false
            }
        })
    }

    @Test
    func itemNotificationObserversLeaveWithDiscardedAndStoppedItems() async throws {
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let baseline = engine.itemNotificationObserverCountForTesting()
        _ = await execute(engine, .prepare(commandID: .init("current"),
            plan: plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 30)), attempt: "first")))
        let one = engine.itemNotificationObserverCountForTesting() - baseline
        #expect(one > 0)
        for index in 0..<12 {
            let attempt = "incoming-\(index)"
            _ = await execute(engine, .preloadNext(commandID: .init(attempt),
                plan: plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 30)), session: attempt, attempt: attempt)))
            #expect(engine.itemNotificationObserverCountForTesting() == baseline + 2 * one)
            _ = await execute(engine, .setCrossfade(commandID: .init("arm-\(index)"), attemptID: .init("first"), duration: 2))
            #expect(engine.itemNotificationObserverCountForTesting() == baseline + 2 * one,
                "cloned incoming item must replace its notification registrations")
            _ = await execute(engine, .setCrossfade(commandID: .init("gapless-\(index)"), attemptID: .init("first"), duration: 0))
            #expect(engine.itemNotificationObserverCountForTesting() == baseline + 2 * one)
            _ = await execute(engine, .discardPreloaded(commandID: .init("discard-\(index)"), attemptID: .init(attempt)))
            #expect(engine.itemNotificationObserverCountForTesting() == baseline + one)
        }
        _ = await execute(engine, .stop(commandID: .init("stop")))
        #expect(engine.itemNotificationObserverCountForTesting() == baseline)
    }

    @Test(arguments: [false, true])
    func aStarvedObservationWindowRetriesOnce(overlapStartedLate: Bool) async throws {
        let outgoing = DulcetPlaybackAttemptID("starved-outgoing")
        let incoming = DulcetPlaybackAttemptID("starved-incoming")
        let window = CrossfadeObservationWindow(outgoing: outgoing, incoming: incoming, start: 10,
                                               end: overlapStartedLate ? 18 : 12)
        func sample(_ id: DulcetPlaybackAttemptID, _ position: TimeInterval, at seconds: TimeInterval) -> DulcetPlaybackEvent {
            .positionChanged(attemptID: id, mediaPosition: position,
                             monotonicTime: .init(uptimeNanoseconds: UInt64(seconds * 1e9)))
        }
        // Replay the shapes of both tvOS failures. In the first, the outgoing clock jumped past
        // the physical end. In the second, the engine began the fade late during the poll gap.
        var events = [
            sample(outgoing, 1.4, at: 101.4),
            sample(outgoing, 8.65, at: 108.65),
        ]
        if !overlapStartedLate { events.append(sample(outgoing, 25.54, at: 125.54)) }
        events += [
            .endedNaturally(attemptID: outgoing, finalPosition: overlapStartedLate ? 12.04 : 12),
            .advancedToPreloaded(oldAttemptID: outgoing, newAttemptID: incoming),
            sample(incoming, 0.24, at: 126),
        ]
        let healthyPolls = Array(stride(from: 101.0, through: 126, by: 0.25))
        #expect(window.starvation(events: events, pollTimes: healthyPolls) == nil)
        #expect(window.starvation(events: events, pollTimes: [101, 108, 111, 126]) == nil,
                "A gap that starts after the fade should have begun cannot excuse missing it")
        let missedPolls: [TimeInterval] = [101, 108, 126]
        var observedProgress = events
        observedProgress.insert(sample(outgoing, 10.5, at: 110.5), at: 2)
        #expect(window.starvation(events: observedProgress, pollTimes: missedPolls) == nil)
        #expect(window.starvation(events: Array(events.dropLast()), pollTimes: missedPolls) == nil)

        let diagnostic = try #require(window.starvation(events: events, pollTimes: missedPolls))
        #expect(diagnostic.contains("DULCET_CROSSFADE_OBSERVATION_STARVED"))
        let starvation = CrossfadeObservationStarved(description: diagnostic)
        var attempts = 0
        try await retryCrossfadeAfterStarvation {
            attempts += 1
            if attempts == 1 { throw starvation }
        }
        #expect(attempts == 2)

        attempts = 0
        await #expect(throws: CrossfadeObservationStarved.self) {
            try await retryCrossfadeAfterStarvation {
                attempts += 1
                throw starvation
            }
        }
        #expect(attempts == 2, "A second missed window must fail")
    }

    @Test
    func crossfadeOverlapsRealPlayersAndEmitsOneBoundaryBeforeTheTailEnds() async throws {
        try await retryCrossfadeAfterStarvation { try await verifyOverlapAndBoundary() }
    }

    private func verifyOverlapAndBoundary() async throws {
        // Arm while paused: the engine must prepare its own incoming decoder before the
        // boundary, without depending on AVQueuePlayer making a queued item ready.
        //
        // Everything from the overlap check to the silenced gains below must happen while the
        // tail is still playing, and the tail lasts `crossfadeDuration` seconds of incoming media
        // time. Run 43894878547 found the overlap already over (media_state=nil) at both gain
        // waits with a two-second fade on a loaded runner. An eight-second fade gives those
        // reads and commands four times that window; the WINDOW line below records the margin.
        let fixture = try await CrossfadeFixture.start(warmTransport: true, crossfadeDuration: 8)
        let engine = fixture.engine
        let queuedIncoming = fixture.discardedQueuedIncoming
        defer {
            engine.execute(.release(commandID: .init("cleanup"))) { _ in }
            try? FileManager.default.removeItem(at: fixture.localURL)
        }
        let clock = ContinuousClock()
        // The state the wait observed, not a second read: a loaded host can end the overlap
        // between two reads.
        let state = try await waitForCrossfadeState("crossfade did not start", engine: engine,
                                                   events: fixture.events, window: fixture.observationWindow) {
            $0.incomingRate > 0 && $0.outgoingRate > 0 && $0.incomingVolume > 0.05 && $0.outgoingVolume > 0.05
        }
        #expect(abs(state.incomingRate - 1) < 0.01 && abs(state.outgoingRate - 1) < 0.01,
                "The actual overlap must run at normal rate")
        let overlapObserved = clock.now
        #expect(state.outgoingPosition < fixture.outgoingDuration, "the old decoder must still be before its physical end")
        #expect(engine.currentPlayerIdentityForTesting() == fixture.preparedPlayerIdentity,
                "The decoder prepared before the boundary must become the incoming player")
        #expect(engine.currentItemIdentityForTesting() == fixture.preparedItemIdentity,
                "The boundary must not replace the prepared item")
        #expect(engine.currentAssetIdentityForTesting() == fixture.preparedAssetIdentity,
                "The same asset and resource loader must survive the boundary")
        #expect(fixture.incomingResource.requests == fixture.incomingRequestsBeforePlayback,
                "The boundary must not fetch the incoming representation again")
        #expect(abs(state.incomingVolume + state.outgoingVolume - 1) < 0.02)
        #expect(fixture.controls.publications.last?.sessionID == fixture.next.playbackSessionID)
        let beforeDiscardedCallbacks = fixture.events.snapshot.count
        for name in [Notification.Name.AVPlayerItemDidPlayToEndTime,
                     .AVPlayerItemFailedToPlayToEndTime, .AVPlayerItemPlaybackStalled] {
            NotificationCenter.default.post(name: name, object: queuedIncoming)
        }
        // This read drains the engine queue after the notifications above. The discarded
        // queued item must not end, fail or buffer the context now backed by a fresh item.
        _ = engine.crossfadeStateForTesting()
        #expect(!fixture.events.snapshot.dropFirst(beforeDiscardedCallbacks).contains {
            switch $0 {
            case let .endedNaturally(id, _), let .failedBeforeStart(id, _),
                 let .failedAfterPartial(id, _, _), let .buffering(id, _):
                id == fixture.next.attemptID
            default: false
            }
        })
        // AVPlayer can drop a volume write (see the engine's applyFadeVolumes), so these wait for
        // the gains the players report rather than reading them once at the command's completion.
        // Each command runs in the engine-queue turn that finds the overlap active, so a window
        // that closed first fails here, by name, rather than as a gain that never arrived.
        let faded = try #require(await executeDuringOverlap(engine,
            .setVolume(commandID: .init("fade-master"), volume: 0.4)),
            "the overlap ended before the master volume could change during it")
        #expect(faded == .completed(commandID: .init("fade-master"), result: .withoutData))
        try await waitUntil("the overlap's gains never summed to the master volume", engine: engine, timeout: 2,
                            mediaState: { "\(String(describing: engine.crossfadeStateForTesting()))" }) {
            guard let faded = engine.crossfadeStateForTesting() else { return false }
            return abs(faded.incomingVolume + faded.outgoingVolume - 0.4) < 0.02 &&
                faded.incomingVolume > 0 && faded.outgoingVolume > 0
        }
        let silenced = try #require(await executeDuringOverlap(engine,
            .setVolume(commandID: .init("sleep-silence"), volume: 0)),
            "the overlap ended before the master volume could reach zero during it")
        #expect(silenced == .completed(commandID: .init("sleep-silence"), result: .withoutData))
        try await waitUntil("a player stayed audible at master volume zero", engine: engine, timeout: 2,
                            mediaState: { "\(String(describing: engine.crossfadeStateForTesting()))" }) {
            guard let silent = engine.crossfadeStateForTesting() else { return false }
            return silent.incomingVolume == 0 && silent.outgoingVolume == 0
        }
        let gainsSettled = clock.now
        let boundary = fixture.events.snapshot
        let endIndex = try #require(boundary.firstIndex {
            if case let .endedNaturally(id, _) = $0 { id == fixture.first.attemptID } else { false }
        })
        if case let .endedNaturally(_, position) = boundary[endIndex] {
            // Either media observer can trigger the handoff. Allow 250 ms for decoder and queue scheduling.
            #expect(abs(position - fixture.boundaryPosition) < 0.25)
        }
        #expect(boundary[endIndex + 1] == .advancedToPreloaded(
            oldAttemptID: fixture.first.attemptID, newAttemptID: fixture.next.attemptID))
        // The fade runs on incoming media time; this keeps the eight seconds of slack the
        // two-second fade had, past the fade itself.
        try await waitUntil("tail was not disposed after its fade", engine: engine,
                            timeout: fixture.crossfadeDuration + 8) {
            engine.crossfadeStateForTesting() == nil
        }
        // Wall time from the observed overlap to the silenced gains, and to the poll that found
        // the tail gone: the margin a loaded host left inside the fade.
        print("DULCET CROSSFADE WINDOW crossfade=\(fixture.crossfadeDuration) gains-settled-after=\(durationSeconds(overlapObserved.duration(to: gainsSettled))) tail-gone-after=\(durationSeconds(overlapObserved.duration(to: clock.now)))")
        let after = fixture.events.snapshot
        #expect(after.filter { if case let .endedNaturally(id, _) = $0 {
            id == fixture.first.attemptID
        } else { false } }.count == 1)
        #expect(after.filter { if case .advancedToPreloaded = $0 { true } else { false } }.count == 1)
        #expect(!after.dropFirst(endIndex + 2).contains { $0.attemptID == fixture.first.attemptID })
        #expect(fixture.originalPlayer.rate == 0)
    }

    @Test
    func aStreamWithoutByteRangesOverlapsWithoutReopeningTheOutgoingResource() async throws {
        try await retryCrossfadeAfterStarvation { try await verifyNoRangeOverlap() }
    }

    private func verifyNoRangeOverlap() async throws {
        // The original stream cannot seek or reopen. Arm while paused and let the engine
        // prepare its incoming decoder without consuming the original's playback window.
        let outgoingDuration: TimeInterval = 12
        let fadeDuration: TimeInterval = 2
        let resource = WholeRepresentationPlaybackResource(data: makePCMWave(duration: outgoingDuration))
        let incomingResource = WholeRepresentationPlaybackResource(data: makePCMWave(duration: 6))
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let first = plan(resource: resource, session: "no-range-a", attempt: "no-range-a")
        let next = plan(resource: incomingResource, session: "no-range-b", attempt: "no-range-b")
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        let original = try #require(player.currentItem)
        try #require(await execute(engine, .setCrossfade(commandID: .init("crossfade"),
            attemptID: first.attemptID, duration: fadeDuration)) ==
            .completed(commandID: .init("crossfade"), result: .withoutData))
        let ready = { @Sendable in
            original.status == .readyToPlay && player.currentItem === original &&
                engine.preparedCrossfadeStateForTesting()?.isReady == true
        }
        try await waitUntil("no-range stream did not prepare both real decoders while paused", engine: engine,
                            timeout: 30, mediaState: {
                                "original-status=\(original.status.rawValue) rate=\(player.rate) position=\(CMTimeGetSeconds(player.currentTime())) prepared=\(String(describing: engine.preparedCrossfadeStateForTesting())) events=\(events.snapshot)"
                            }, condition: ready)
        try #require(ready() && player.rate == 0 &&
            CMTimeGetSeconds(player.currentTime()) < outgoingDuration - fadeDuration,
                     "Both actual decoders must be ready with the original paused before the boundary")
        let prepared = try #require(engine.preparedCrossfadeStateForTesting())
        try #require(prepared.rate == 0 && abs(prepared.position) < 0.05 && !events.containsProgressBegan)
        let requestsBeforeBoundary = resource.requestCount
        let incomingRequestsBeforeBoundary = incomingResource.requests
        try #require(requestsBeforeBoundary > 0 && !incomingRequestsBeforeBoundary.isEmpty)
        print("DULCET NO-RANGE PREPARATION ready-decoders=2 paused=true outgoing-position=\(CMTimeGetSeconds(player.currentTime())) requests=\(requestsBeforeBoundary)")
        try #require(await execute(engine, .play(commandID: .init("play"))) ==
            .accepted(commandID: .init("play")))
        let window = CrossfadeObservationWindow(outgoing: first.attemptID, incoming: next.attemptID,
                                               start: outgoingDuration - fadeDuration, end: outgoingDuration)
        _ = try await waitForCrossfadeState("no-range stream did not overlap", engine: engine,
                                            events: events, window: window) {
            $0.incomingRate > 0 && $0.outgoingRate > 0 && $0.incomingVolume > 0 && $0.outgoingVolume > 0
        }
        #expect(resource.requestCount == requestsBeforeBoundary,
                "the outgoing stream must keep its decoder, with no reopen or seek request")
        #expect(engine.currentPlayerIdentityForTesting() == prepared.playerIdentity)
        #expect(engine.currentAssetIdentityForTesting() == prepared.assetIdentity)
        #expect(incomingResource.requests == incomingRequestsBeforeBoundary,
                "The incoming decoder must reuse its prepared bytes across the real boundary")
    }

    @Test(arguments: ["pause", "stop", "seek", "replace", "release"])
    func transportChangesDisposeTheOutgoingTail(action: String) async throws {
        try await retryCrossfadeAfterStarvation { try await verifyTransportDisposesTail(action: action) }
    }

    private func verifyTransportDisposesTail(action: String) async throws {
        // The command runs in the engine-queue turn that finds the overlap active. Otherwise a
        // loaded host can let the two-second tail end on its own first, and every expectation
        // below would pass without the command having disposed anything. When the overlap ends
        // before the command can be issued, the scenario did not happen; run it again.
        for attempt in 1...3 {
            let fixture = try await CrossfadeFixture.start(warmTransport: true)
            let engine = fixture.engine
            defer {
                engine.execute(.release(commandID: .init("cleanup"))) { _ in }
                try? FileManager.default.removeItem(at: fixture.localURL)
            }
            let overlap = try await waitForCrossfadeState("no overlap sample reached incoming gain above 0.05", engine: engine,
                                                         events: fixture.events, window: fixture.observationWindow) {
                $0.incomingVolume > 0.05
            }
            let command: DulcetPlaybackCommand
            switch action {
            case "pause": command = .pause(commandID: .init(action))
            case "stop": command = .stop(commandID: .init(action))
            case "seek": command = .seek(commandID: .init(action), position: 0.5)
            case "replace": command = .replaceCurrent(commandID: .init(action), plan: plan(
                session: "crossfade-b", attempt: "replacement"))
            default: command = .release(commandID: .init(action))
            }
            guard let outcome = await executeDuringOverlap(engine, command) else {
                #expect(attempt < 3, "the overlap ended before the command could be issued, 3 times")
                continue
            }
            print("DULCET CROSSFADE TRANSPORT action=\(action) command-during-overlap=true incoming-gain=\(overlap.incomingVolume) outgoing-gain=\(overlap.outgoingVolume)")
            #expect(!outcome.isRejectedForCrossfadeTest)
            #expect(engine.crossfadeStateForTesting() == nil)
            #expect(fixture.originalPlayer.rate == 0)
            #expect(fixture.originalPlayer.items().isEmpty)
            if ["pause", "stop", "release"].contains(action) {
                #expect(engine.currentPlayerRateForTesting() == 0)
            }
            return
        }
    }

    @Test
    func seekingBackBeforeTheBoundaryKeepsTheCrossfadeArmed() async throws {
        let fixture = try await CrossfadeFixture.start()
        let engine = fixture.engine
        defer {
            engine.execute(.release(commandID: .init("cleanup"))) { _ in }
            try? FileManager.default.removeItem(at: fixture.localURL)
        }
        try await waitUntil("current item was not ready for seeking", engine: engine, timeout: 30) {
            fixture.events.snapshot.contains {
                if case let .ready(id, _, seekability) = $0 {
                    id == fixture.first.attemptID && seekability == .seekable
                } else { false }
            }
        }
        // Seek while paused. Playing, a seek from 3 had one second of media before the boundary at
        // 4; a loaded host kept the backward seek pending for three, the item played out to 6 and
        // AVFoundation failed the seek on the item change. That raced the host, not the engine.
        #expect(await execute(engine, .pause(commandID: .init("hold"))) ==
            .completed(commandID: .init("hold"), result: .withoutData))
        let forward = await execute(engine, .seek(commandID: .init("forward"), position: 3))
        #expect(forward == .completed(commandID: .init("forward"), result: .withoutData), "forward=\(forward)")
        let back = await execute(engine, .seek(commandID: .init("back"), position: 0))
        #expect(back == .completed(commandID: .init("back"), result: .withoutData),
                "back=\(back); events=\(fixture.events.snapshot)")
        #expect(!fixture.events.containsAdvance(old: fixture.first.attemptID, new: fixture.next.attemptID))
        #expect(await execute(engine, .play(commandID: .init("resume"))) == .accepted(commandID: .init("resume")))
        try await waitUntil("backward seek lost the armed boundary", engine: engine, timeout: 30) {
            engine.crossfadeStateForTesting()?.incomingRate ?? 0 > 0
        }
        let ended = try #require(fixture.events.snapshot.first {
            if case let .endedNaturally(id, _) = $0 { id == fixture.first.attemptID } else { false }
        })
        if case let .endedNaturally(_, position) = ended { #expect(abs(position - 4) < 0.25) }
    }

    @Test(arguments: [false, true])
    func aBoundaryCallbackCannotOvertakeAPendingSeekOrReplayAfterIt(replaceDuringSeek: Bool) async throws {
        let player = DeferredCrossfadeSeekPlayer()
        player.recordTransportChanges()
        // Run 39191076357 missed the both-ready gate and later reported an original advance.
        // Prepare them with overlap disarmed, then hold the original until the seek is arranged.
        let fixture = try await CrossfadeFixture.start(player: player, warmTransport: true,
                                                      playAfterPreparation: false)
        let engine = fixture.engine
        defer {
            _ = player.finishSeek()
            engine.execute(.release(commandID: .init("cleanup"))) { _ in }
            try? FileManager.default.removeItem(at: fixture.localURL)
        }
        let original = try #require(player.currentItem)
        try #require(original.status == .readyToPlay && player.rate == 0 &&
                     engine.preparedCrossfadeStateForTesting()?.isReady == true,
                     "Both real decoders must be ready with the original held before arranging the seek")
        let boundaryTimestamp = CMTimeGetSeconds(original.duration) - 2 + 0.1
        try #require(boundaryTimestamp.isFinite && boundaryTimestamp > CMTimeGetSeconds(player.currentTime()))
        print("DULCET BOUNDARY SEEK PREPARATION ready-items=2 paused=true replace=\(replaceDuringSeek) stale-timestamp=\(boundaryTimestamp)")
        player.holdSeek()
        let seeking = Task { await execute(engine, .seek(commandID: .init("held-seek"), position: 0)) }
        try await waitUntil("native seek did not reach the held engine completion", engine: engine) { player.hasHeldSeek }
        try #require(player.hasHeldSeek && player.heldSeekSucceeded,
                     "The native seek must succeed while its engine completion remains outstanding")
        try #require(await execute(engine, .play(commandID: .init("play-during-held-seek"))) ==
            .accepted(commandID: .init("play-during-held-seek")))
        try #require(player.rate > 0 && player.currentItem === original && original.status == .readyToPlay
                     && engine.preparedCrossfadeStateForTesting()?.isReady == true,
                     "The injected boundary must face a playing original and a ready incoming item")
        print("DULCET BOUNDARY SEEK CALLBACK phase=held replace=\(replaceDuringSeek) ready-items=2 rate=\(player.rate)")
        // Supply the same boundary timestamp AVFoundation can enqueue while seek completion
        // is outstanding. The stored callback remains the pre-seek observer after rearming.
        try #require(player.deliverOriginalTimestamp(boundaryTimestamp),
                     "The stored pre-seek callback must actually be delivered during the held seek")
        #expect(engine.crossfadeStateForTesting() == nil)
        #expect(!fixture.events.containsAdvance(old: fixture.first.attemptID, new: fixture.next.attemptID))
        // The boundary proof needs active playback at both injections. Keep it running;
        // native seek completion is already held, so no extra Play/Pause interleaving is needed.
        try #require(await execute(engine, .setCrossfade(commandID: .init("policy-during-seek"),
            attemptID: fixture.first.attemptID, duration: 2)) ==
            .completed(commandID: .init("policy-during-seek"), result: .withoutData))
        player.captureLatestCallbackForReplay()
        var replayAttempt = fixture.first.attemptID
        if replaceDuringSeek {
            let replacement = plan(resource: DulcetLocalFilePlaybackResource(
                fileURL: fixture.localURL, exactByteLength: fixture.localByteLength),
                session: "crossfade-a", attempt: "replacement-during-seek")
            try #require(await execute(engine, .replaceCurrent(commandID: .init("replace-seeking"), plan: replacement)) ==
                .accepted(commandID: .init("replace-seeking")))
            replayAttempt = replacement.attemptID
            try #require(await execute(engine, .setCrossfade(commandID: .init("rearm-replacement"),
                attemptID: replacement.attemptID, duration: 2)) ==
                .completed(commandID: .init("rearm-replacement"), result: .withoutData))
        }
        let replayOriginal = try #require(player.currentItem)
        let replayReady = { @Sendable in
            replayOriginal.status == .readyToPlay && player.currentItem === replayOriginal &&
                engine.preparedCrossfadeStateForTesting()?.isReady == true
        }
        try await waitUntil("replay fixture did not prepare both real items while playing", engine: engine,
                            mediaState: {
                                "original-status=\(replayOriginal.status.rawValue) prepared=\(String(describing: engine.preparedCrossfadeStateForTesting())) rate=\(player.rate) control=\(player.timeControlStatus.rawValue) calls=\(player.transportTrace) events=\(fixture.events.snapshot)"
                            }) { replayReady() && player.rate > 0 }
        try #require(player.finishSeek(), "The real seek completion must actually be delivered")
        let expected: DulcetPlaybackCommandOutcome = replaceDuringSeek
            ? .rejected(commandID: .init("held-seek"), reason: .invalidState)
            : .completed(commandID: .init("held-seek"), result: .withoutData)
        try #require(await seeking.value == expected)
        try #require(replayReady() && player.rate > 0,
                     "The replayed callback must face ready items and active playback")
        print("DULCET BOUNDARY SEEK CALLBACK phase=replay replace=\(replaceDuringSeek) ready-items=2 rate=\(player.rate)")
        try #require(player.deliverOriginalTimestamp(boundaryTimestamp),
                     "The stored pre-seek callback must actually be replayed after completion")
        #expect(engine.crossfadeStateForTesting() == nil)
        #expect(!fixture.events.containsAdvance(old: replayAttempt, new: fixture.next.attemptID))
        try await waitUntil("seek did not rearm a fresh observer", engine: engine, timeout: 30) {
            engine.crossfadeStateForTesting()?.incomingRate ?? 0 > 0
        }
    }

    @Test
    func aBoundarySampleHeldOnTheCommandQueueUsesTheAppliedPosition() async throws {
        let proof = try await HeldCrossfadeBoundaryProof.start()
        defer { proof.cleanUp() }
        let originalPosition = proof.fixture.boundaryPosition + 0.01
        let appliedPosition = proof.fixture.boundaryPosition + 0.82
        // Hold the command queue once the sampler has obtained the first time. Only the
        // outgoing media clock and its sample age advance during this controlled interval.
        let commands = proof.commands
        proof.player.setPosition(originalPosition, afterFirstRead: { commands.suspend() })
        proof.boundary()
        proof.samples.sync {}
        let sampled = proof.player.didReadPosition
        if sampled {
            proof.clock.advanceMonotonic(by: 0.81)
            proof.player.setPosition(appliedPosition)
            proof.commands.resume()
        }
        try #require(sampled, "The old position must have entered the handoff")
        try await waitUntil("fresh boundary did not start the incoming player", engine: proof.fixture.engine) { [player = proof.player] in
            player.incomingPlayCount > 0
        }
        #expect(proof.player.incomingPlayCount == 1)
        let ended = proof.fixture.events.snapshot.filter { event in
            if case let .endedNaturally(id, _) = event { id == proof.fixture.first.attemptID } else { false }
        }
        #expect(ended == [.endedNaturally(attemptID: proof.fixture.first.attemptID, finalPosition: appliedPosition)])
        let overlap = try #require(proof.fixture.engine.crossfadeStateForTesting())
        #expect(abs(overlap.rampDuration - (proof.fixture.outgoingDuration - appliedPosition)) < 0.001)
    }

    @Test(arguments: ["pause", "seek", "policy change"])
    func aHeldBoundaryDoesNotStartTheIncomingPlayerAfterTransportOrRegistrationChanges(change: String) async throws {
        let proof = try await HeldCrossfadeBoundaryProof.start()
        defer { proof.cleanUp() }
        let command: DulcetPlaybackCommand
        switch change {
        case "pause":
            command = .pause(commandID: .init(change))
        case "seek":
            command = .seek(commandID: .init(change), position: 0)
        default:
            command = .setCrossfade(commandID: .init(change), attemptID: proof.fixture.first.attemptID, duration: 2.5)
        }
        let engine = proof.fixture.engine
        try #require(await execute(engine, command) == .completed(commandID: .init(change), result: .withoutData))
        // The old position still qualifies under either positive fade policy. Supplying it
        // with the held callback makes the seek and registration fences observable.
        proof.player.setPosition(proof.fixture.boundaryPosition + 0.82)
        proof.boundary()
        proof.samples.sync {}
        proof.commands.sync {}
        #expect(!proof.player.didReadPosition, "A fenced callback must not even request a sample")
        #expect(proof.player.incomingPlayCount == 0)
        #expect(engine.crossfadeStateForTesting() == nil)
        #expect(!proof.fixture.events.containsAdvance(old: proof.fixture.first.attemptID, new: proof.fixture.next.attemptID))
    }

    @Test
    func anUnreadyIncomingDecoderTakesOverAtNaturalEndAndProgressesWhenItsBytesArrive() async throws {
        let outgoingResource = WholeRepresentationPlaybackResource(data: makePCMWave(duration: 1))
        let incomingResource = SuspendedPlaybackResource()
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        defer {
            incomingResource.resume(with: makePCMWave(duration: 6))
            engine.execute(.release(commandID: .init("cleanup"))) { _ in }
        }
        let first = plan(resource: outgoingResource, session: "unready-a", attempt: "unready-a")
        let next = plan(resource: incomingResource, session: "unready-b", attempt: "unready-b")
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        try #require(await execute(engine, .setCrossfade(commandID: .init("arm"), attemptID: first.attemptID, duration: 0.5)) ==
            .completed(commandID: .init("arm"), result: .withoutData))
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        try await waitUntil("fallback fixture did not prepare outgoing media and request incoming bytes", engine: engine,
                            timeout: 30) {
            incomingResource.requestCount > 0 && events.snapshot.contains {
                if case let .ready(id, _, _) = $0 { id == first.attemptID } else { false }
            }
        }
        let prepared = try #require(engine.preparedCrossfadeStateForTesting())
        try #require(!prepared.isReady && incomingResource.requestCount > 0,
                     "The incoming decoder must actually be waiting for withheld bytes")
        let outgoingRequests = outgoingResource.requests
        try #require(!outgoingRequests.isEmpty && player.rate == 0)
        try #require(await execute(engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        try await waitUntil("natural end did not hand over to the waiting incoming decoder", engine: engine,
                            timeout: 30, mediaState: {
                                "rate=\(engine.currentPlayerRateForTesting()) prepared=\(String(describing: engine.preparedCrossfadeStateForTesting())) events=\(events.snapshot)"
                            }) { events.containsAdvance(old: first.attemptID, new: next.attemptID) }
        #expect(engine.currentPlayerIdentityForTesting() == prepared.playerIdentity)
        #expect(engine.currentItemIdentityForTesting() == prepared.itemIdentity)
        #expect(engine.currentAssetIdentityForTesting() == prepared.assetIdentity)
        #expect(engine.crossfadeStateForTesting() == nil && engine.preparedCrossfadeStateForTesting() == nil)
        #expect(!events.progressBeganAttemptIDs.contains(next.attemptID),
                "A waiting decoder must not report listening before its bytes arrive")
        let boundary = events.snapshot
        let ended = try #require(boundary.firstIndex {
            if case let .endedNaturally(id, _) = $0 { id == first.attemptID } else { false }
        })
        #expect(boundary[ended + 1] == .advancedToPreloaded(oldAttemptID: first.attemptID, newAttemptID: next.attemptID))
        if case let .endedNaturally(_, position) = boundary[ended] { #expect(abs(position - 1) < 0.1) }
        #expect(outgoingResource.requests == outgoingRequests, "The ended nonseekable outgoing stream must not reopen")
        incomingResource.resume(with: makePCMWave(duration: 6))
        try await waitUntil("incoming real media time did not advance after late bytes arrived", engine: engine,
                            timeout: 30, mediaState: { "events=\(events.snapshot)" }) {
            events.progressBeganAttemptIDs.contains(next.attemptID) && events.snapshot.contains {
                if case let .positionChanged(id, position, _) = $0 {
                    id == next.attemptID && position > 0.1
                } else { false }
            }
        }
        #expect(engine.currentPlayerIdentityForTesting() == prepared.playerIdentity)
        #expect(engine.currentAssetIdentityForTesting() == prepared.assetIdentity)
        #expect(engine.crossfadeStateForTesting() == nil)
        #expect(outgoingResource.requests == outgoingRequests)
        #expect(player.rate == 0 && player.items().isEmpty)
        let after = events.snapshot
        #expect(after.filter { if case let .endedNaturally(id, _) = $0 { id == first.attemptID } else { false } }.count == 1)
        #expect(after.filter { if case .advancedToPreloaded = $0 { true } else { false } }.count == 1)
        #expect(after.filter { if case let .playbackProgressBegan(id, _, _) = $0 { id == next.attemptID } else { false } }.count == 1)
        print("DULCET CROSSFADE UNREADY FALLBACK ended=1 advanced=1 same-prepared-player=true incoming-real-progress=true outgoing-requests=\(outgoingRequests)")
    }

    @Test
    func aRealOutgoingReadinessEventRearmsAnInterruptedPrerollWithoutPlaying() async throws {
        let resource = SuspendedPlaybackResource()
        let primaryPlayer = DeferredCrossfadeSeekPlayer()
        primaryPlayer.recordTransportChanges()
        let preparedPlayers = HeldPrerollPlayers()
        let events = PlaybackEventRecorder()
        let engine = DulcetAVPlayerEngine(player: primaryPlayer, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: true, makeCrossfadePlayer: { preparedPlayers.make(item: $0) },
            audioSession: RecordingAudioSession(), systemMediaControls: RecordingSystemMediaControls())
        engine.setEventListener { events.append($0) }
        defer {
            resource.resume(with: makePCMWave(duration: 12))
            engine.execute(.release(commandID: .init("cleanup"))) { _ in }
        }
        let first = plan(resource: resource, session: "readiness-a", attempt: "readiness-a")
        let next = plan(resource: WholeRepresentationPlaybackResource(data: makePCMWave(duration: 6)),
                        session: "readiness-b", attempt: "readiness-b")
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        try #require(await execute(engine, .setCrossfade(commandID: .init("arm"), attemptID: first.attemptID, duration: 2)) ==
            .completed(commandID: .init("arm"), result: .withoutData))
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        try await waitUntil("incoming decoder never requested its controlled first preroll", engine: engine, timeout: 30) {
            resource.requestCount > 0 && preparedPlayers.player?.hasHeldCompletion == true
        }
        let prepared = try #require(preparedPlayers.player)
        try #require(primaryPlayer.currentItem?.status == .unknown,
                     "Withheld outgoing bytes must actually prevent its readiness event")
        try #require(prepared.prerollCount == 1 && prepared.finishFirstPreroll(false))
        try await requireEngineQueueDrain(engine)
        #expect(prepared.prerollCount == 1)
        #expect(engine.preparedCrossfadeStateForTesting()?.isReady == false)
        #expect(!events.snapshot.contains { if case let .ready(id, _, _) = $0 { id == first.attemptID } else { false } })
        let originalPlayer = engine.currentPlayerIdentityForTesting()
        resource.resume(with: makePCMWave(duration: 12))
        try await waitUntil("real outgoing readiness did not rearm the native incoming preroll", engine: engine, timeout: 30) {
            events.snapshot.contains { if case let .ready(id, _, _) = $0 { id == first.attemptID } else { false } } &&
                engine.preparedCrossfadeStateForTesting()?.isReady == true
        }
        #expect(prepared.prerollCount == 2)
        #expect(engine.currentPlayerIdentityForTesting() == originalPlayer)
        #expect(primaryPlayer.transportTrace.filter { $0.hasPrefix("play(") }.isEmpty)
        try #require(primaryPlayer.timeControlStatus == .paused)
        let pausedTime = primaryPlayer.currentTime()
        try #require(CMTimeGetSeconds(pausedTime).isFinite)
        for sample in 0...5 {
            if sample > 0 { try await Task.sleep(nanoseconds: 200_000_000) }
            try await requireEngineQueueDrain(engine)
            let timebase = try #require(primaryPlayer.currentItem?.timebase)
            #expect(CMTimebaseGetEffectiveRate(timebase) == 0)
            #expect(CMTimeCompare(primaryPlayer.currentTime(), pausedTime) == 0)
            #expect(primaryPlayer.timeControlStatus == .paused)
        }
        #expect(prepared.prerollCount == 2, "Readiness must not spin repeated native preparation")
        #expect(primaryPlayer.transportTrace.filter { $0.hasPrefix("play(") }.isEmpty,
                "Completing preparation must not issue Play during the paused observation")
        print("DULCET PREROLL READINESS CONTROL outgoing-held=true false-completion=true real-outgoing-ready=true prerolls=2 play-calls=0 effective-rate=0 frozen-media=true")
    }

    @Test(arguments: ["play", "resume", "resumeForbidden", "pausedResume", "settledResume", "settledResumeForbidden"])
    func anInterruptedPrerollIsRearmedOnlyByAnAllowedPlaybackEvent(action: String) async throws {
        let settled = action.hasPrefix("settled")
        let allowsResume = action == "resume" || action == "settledResume"
        let startsBeforeInterruption = allowsResume || action == "resumeForbidden" || action == "settledResumeForbidden"
        let preparedPlayers = HeldPrerollPlayers()
        let events = PlaybackEventRecorder()
        let audioSession = RecordingAudioSession()
        let primaryPlayer = DeferredCrossfadeSeekPlayer()
        primaryPlayer.recordTransportChanges()
        let engine = DulcetAVPlayerEngine(player: primaryPlayer, clock: ManualAVPlayerEngineClock(), usesAVFoundationMediaStack: true,
            makeCrossfadePlayer: { preparedPlayers.make(item: $0) },
            audioSession: audioSession, systemMediaControls: RecordingSystemMediaControls())
        engine.setEventListener { events.append($0) }
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 12)),
                         session: "preroll-a", attempt: "preroll-a")
        let next = plan(resource: WholeRepresentationPlaybackResource(data: makePCMWave(duration: 6)),
                        session: "preroll-b", attempt: "preroll-b")
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        try #require(await execute(engine, .setCrossfade(commandID: .init("arm"), attemptID: first.attemptID, duration: 2)) ==
            .completed(commandID: .init("arm"), result: .withoutData))
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        try await waitUntil("real ready player never received its first preroll", engine: engine, timeout: 30) {
            preparedPlayers.player?.hasHeldCompletion == true
        }
        let preparedPlayer = try #require(preparedPlayers.player)
        try #require(preparedPlayer.status == .readyToPlay && preparedPlayer.currentItem?.status == .readyToPlay)
        let initialPreparation = try #require(engine.preparedCrossfadeStateForTesting())
        try #require(preparedPlayer.prerollCount == 1 && !initialPreparation.isReady)
        if startsBeforeInterruption {
            try #require(await execute(engine, .play(commandID: .init("before-interruption"))) ==
                .accepted(commandID: .init("before-interruption")))
        }
        if settled {
            try await waitUntil("settled interruption must begin after real outgoing playback", engine: engine, timeout: 30) {
                primaryPlayer.timeControlStatus == .playing && CMTimeGetSeconds(primaryPlayer.currentTime()) > 0.05
            }
            try #require(primaryPlayer.currentItem?.status == .readyToPlay)
            print("DULCET PREROLL SETTLED action=\(action) outgoing-real-progress=true")
        }
        if action != "play" {
            audioSession.publish(.interruptionBegan)
            try await requireEngineQueueDrain(engine)
        }
        // Preserve startup Play/interruption ordering, then consume the real outgoing Ready.
        // A late Ready is itself allowed to rearm preparation (covered separately above), so
        // inject the interrupted preroll only after that event has reached the engine queue.
        try await waitUntil("outgoing readiness never reached the engine before the injected interruption", engine: engine, timeout: 30) {
            events.snapshot.contains { if case let .ready(id, _, _) = $0 { id == first.attemptID } else { false } }
        }
        try await requireEngineQueueDrain(engine)
        // A Swift queue drain does not establish native transport state. Observe the actual
        // pause without sending another Pause; retain both startup-race and settled-play cases.
        try await waitUntil("interrupted outgoing transport did not become paused", engine: engine, timeout: 30) {
            primaryPlayer.timeControlStatus == .paused &&
                primaryPlayer.currentItem?.timebase.map { CMTimebaseGetEffectiveRate($0) == 0 } == true
        }
        let pausedPlayerIdentity = engine.currentPlayerIdentityForTesting()
        let pausedMediaTime = primaryPlayer.currentTime()
        try #require(CMTimeGetSeconds(pausedMediaTime).isFinite)
        let nativeStatesBeforeEnd = primaryPlayer.timeControlStates.count
        let playCallsAfterPause = primaryPlayer.transportTrace.filter { $0.hasPrefix("play(") }.count
        try #require(preparedPlayer.finishFirstPreroll(false), "The interrupted native preroll completion must be delivered")
        try await requireEngineQueueDrain(engine)
        try #require(preparedPlayer.status == .readyToPlay && preparedPlayer.currentItem?.status == .readyToPlay,
                     "A false preroll with unchanged ready statuses is the event-rearm regression")
        #expect(engine.preparedCrossfadeStateForTesting()?.isReady == false)
        if action == "play" {
            try #require(await execute(engine, .pause(commandID: .init("hold-interrupted"))) ==
                .completed(commandID: .init("hold-interrupted"), result: .withoutData))
        }
        // A paused fixture has no new readiness event. Merely draining the engine must not spin a retry.
        try await requireEngineQueueDrain(engine)
        #expect(preparedPlayer.prerollCount == 1)
        if action == "play" {
            try #require(await execute(engine, .play(commandID: .init("retry-preroll"))) ==
                .accepted(commandID: .init("retry-preroll")))
        } else {
            audioSession.publish(.interruptionEnded(systemAllowsResume: action != "resumeForbidden" && action != "settledResumeForbidden"))
            try await requireEngineQueueDrain(engine)
            if !allowsResume {
                #expect(primaryPlayer.transportTrace.filter { $0.hasPrefix("play(") }.count == playCallsAfterPause,
                        "A forbidden or previously paused interruption must not issue a native Play")
                #expect(preparedPlayer.prerollCount == 1,
                        "A forbidden or previously paused interruption must not rearm or start playback")
                // AVPlayer.rate is desired rate, not proof that media is moving. Observe
                // actual transport and its timebase throughout the forbidden-resume window.
                for sample in 0...5 {
                    if sample > 0 { try await Task.sleep(nanoseconds: 200_000_000) }
                    try await requireEngineQueueDrain(engine)
                    let timebase = try #require(primaryPlayer.currentItem?.timebase)
                    #expect(engine.currentPlayerIdentityForTesting() == pausedPlayerIdentity)
                    let nativeState = primaryPlayer.timeControlStatus
                    let effectiveRate = CMTimebaseGetEffectiveRate(timebase)
                    let mediaTime = CMTimeGetSeconds(primaryPlayer.currentTime())
                    if settled {
                        #expect(nativeState == .paused,
                                "Established playback must remain paused: \(primaryPlayer.transportTrace)")
                    } else if nativeState != .paused {
                        // During startup the native getter can briefly lag the effective
                        // transport. The cumulative frozen clock remains the effect oracle.
                        print("DULCET PREROLL STARTUP TRANSIENT action=\(action) sample=\(sample) native-state=\(nativeState.rawValue) desired-rate=\(primaryPlayer.rate) effective-rate=\(effectiveRate) media-time=\(mediaTime)")
                    }
                    #expect(CMTimebaseGetEffectiveRate(timebase) == 0)
                    #expect(CMTimeCompare(primaryPlayer.currentTime(), pausedMediaTime) == 0)
                }
                #expect(primaryPlayer.timeControlStatus == .paused,
                        "Native transport must settle paused without another Pause")
                if settled {
                    #expect(primaryPlayer.timeControlStates.dropFirst(nativeStatesBeforeEnd).allSatisfy {
                        $0 == AVPlayer.TimeControlStatus.paused.rawValue
                    }, "Established playback must have no transient waiting or playing state after interruption pause")
                }
                #expect(primaryPlayer.transportTrace.filter { $0.hasPrefix("play(") }.count == playCallsAfterPause,
                        "Forbidden resumption must not issue Play: \(primaryPlayer.transportTrace)")
                #expect(preparedPlayer.prerollCount == 1)
                try #require(await execute(engine, .play(commandID: .init("explicit-after-no-resume"))) ==
                    .accepted(commandID: .init("explicit-after-no-resume")))
            }
        }
        try await waitUntil("allowed playback event did not retry and complete actual native preroll", engine: engine,
                            timeout: 30) { engine.preparedCrossfadeStateForTesting()?.isReady == true }
        #expect(engine.preparedCrossfadeStateForTesting()?.isReady == true)
        #expect(preparedPlayer.prerollCount == 2, "Exactly one new native preroll follows the allowed event")
        try #require(await execute(engine, .play(commandID: .init("already-ready"))) ==
            .accepted(commandID: .init("already-ready")))
        #expect(preparedPlayer.prerollCount == 2, "An already-ready decoder must not preroll repeatedly")
        let positiveStart = CMTimeGetSeconds(pausedMediaTime)
        try await waitUntil("explicit positive Play must advance real outgoing media", engine: engine, timeout: 30) {
            primaryPlayer.timeControlStatus == .playing &&
                CMTimeGetSeconds(primaryPlayer.currentTime()) > positiveStart + 0.05
        }
        print("DULCET CROSSFADE PREROLL REARM action=\(action) first-finished=false native-ready=true calls=\(preparedPlayer.prerollCount)")
    }

    @Test(arguments: [false, true])
    func anArmedCrossfadePreparesItsIncomingDecoderBeforePlayback(armBeforePreload: Bool) async throws {
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 6)),
                         session: "prepared-a", attempt: "prepared-a")
        let resource = WholeRepresentationPlaybackResource(data: makePCMWave(duration: 6))
        let next = plan(resource: resource, session: "prepared-b", attempt: "prepared-b")
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        let original = try #require(player.currentItem)
        if armBeforePreload {
            try #require(await execute(engine, .setCrossfade(commandID: .init("arm"),
                attemptID: first.attemptID, duration: 2)) ==
                .completed(commandID: .init("arm"), result: .withoutData))
        }
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        if !armBeforePreload {
            try #require(await execute(engine, .setCrossfade(commandID: .init("arm"),
                attemptID: first.attemptID, duration: 2)) ==
                .completed(commandID: .init("arm"), result: .withoutData))
        }
        try await waitUntil("armed preload did not become decoder-ready while paused", engine: engine,
                            timeout: 30, mediaState: {
                                "prepared=\(String(describing: engine.preparedCrossfadeStateForTesting())) requests=\(resource.requestCount) events=\(events.snapshot)"
                            }) { engine.preparedCrossfadeStateForTesting()?.isReady == true }
        let prepared = try #require(engine.preparedCrossfadeStateForTesting())
        try #require(prepared.isReady && prepared.rate == 0 && abs(prepared.position) < 0.05)
        #expect(player.currentItem === original && player.rate == 0)
        #expect(player.items().count == 1, "A prepared incoming item belongs to its own player")
        #expect(prepared.playerIdentity != ObjectIdentifier(player))
        #expect(!resource.requests.isEmpty, "Actual decoder readiness must have consumed incoming bytes")
        #expect(!events.containsProgressBegan)
        #expect(!events.snapshot.contains { if case .advancedToPreloaded = $0 { true } else { false } })
        print("DULCET CROSSFADE INCOMING READY arm-before-preload=\(armBeforePreload) paused=true position=\(prepared.position) requests=\(resource.requestCount)")
    }

    @Test(arguments: ["zero", "discard", "preloadReplacement", "currentReplacement", "stop", "release"])
    func changingAnArmedPreloadDisposesOrReplacesItsPreparedDecoder(action: String) async throws {
        let fixture = try await CrossfadeFixture.start(warmTransport: true, playAfterPreparation: false)
        let engine = fixture.engine
        defer {
            engine.execute(.release(commandID: .init("cleanup"))) { _ in }
            try? FileManager.default.removeItem(at: fixture.localURL)
        }
        let previous = try #require(engine.preparedCrossfadeStateForTesting())
        try #require(previous.isReady && previous.rate == 0)
        let original = try #require(fixture.originalPlayer.currentItem)
        let command: DulcetPlaybackCommand
        switch action {
        case "zero": command = .setCrossfade(commandID: .init(action), attemptID: fixture.first.attemptID, duration: 0)
        case "discard": command = .discardPreloaded(commandID: .init(action), attemptID: fixture.next.attemptID)
        case "preloadReplacement": command = .preloadNext(commandID: .init(action), plan: plan(
            resource: WholeRepresentationPlaybackResource(data: makePCMWave(duration: 6)),
            session: "replacement-next", attempt: "replacement-next"))
        case "currentReplacement": command = .replaceCurrent(commandID: .init(action), plan: plan(
            resource: DulcetLocalFilePlaybackResource(fileURL: fixture.localURL, exactByteLength: fixture.localByteLength),
            session: "crossfade-a", attempt: "replacement-current"))
        case "stop": command = .stop(commandID: .init(action))
        default: command = .release(commandID: .init(action))
        }
        try #require(!(await execute(engine, command)).isRejectedForCrossfadeTest)
        if action == "preloadReplacement" {
            try await waitUntil("replacement preload did not prepare its own decoder", engine: engine,
                                timeout: 30) { engine.preparedCrossfadeStateForTesting()?.isReady == true }
            let replacement = try #require(engine.preparedCrossfadeStateForTesting())
            #expect(replacement.playerIdentity != previous.playerIdentity)
            #expect(replacement.itemIdentity != previous.itemIdentity)
            #expect(replacement.assetIdentity != previous.assetIdentity)
            #expect(replacement.rate == 0)
        } else {
            #expect(engine.preparedCrossfadeStateForTesting() == nil)
        }
        #expect(engine.crossfadeStateForTesting() == nil)
        #expect(engine.currentPlayerRateForTesting() == 0)
        if action == "zero" {
            let nativeItems = fixture.originalPlayer.items()
            try #require(nativeItems.count == 2 && nativeItems.first === original)
            let restoredAssetIdentity = await MainActor.run { ObjectIdentifier(nativeItems[1].asset) }
            #expect(restoredAssetIdentity == previous.assetIdentity,
                    "Zero restores the same incoming asset to the native gapless queue")
            try #require(await execute(engine, .play(commandID: .init("gapless-play"))) ==
                .accepted(commandID: .init("gapless-play")))
            try await waitUntil("zero did not advance through the original native queue", engine: engine,
                                timeout: 30) {
                fixture.events.containsAdvance(old: fixture.first.attemptID, new: fixture.next.attemptID)
            }
            #expect(engine.currentPlayerIdentityForTesting() == ObjectIdentifier(fixture.originalPlayer))
            #expect(engine.crossfadeStateForTesting() == nil)
            #expect(fixture.incomingResource.requests == fixture.incomingRequestsBeforePlayback,
                    "Returning to native gapless must not fetch the prepared incoming representation again")
            let boundary = try #require(fixture.events.snapshot.first {
                if case let .endedNaturally(id, _) = $0 { id == fixture.first.attemptID } else { false }
            })
            if case let .endedNaturally(_, position) = boundary { #expect(abs(position - 12) < 0.1) }
        }
        print("DULCET CROSSFADE PREPARED LIFECYCLE action=\(action) disposed-or-replaced=true")
    }

    @Test(arguments: ["zero", "discard", "release"])
    func lateIncomingBytesCannotResurrectACancelledPreparation(action: String) async throws {
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let resource = SuspendedPlaybackResource()
        defer {
            resource.resume(with: makePCMWave(duration: 6))
            engine.execute(.release(commandID: .init("cleanup"))) { _ in }
        }
        let first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 12)),
                         session: "late-a", attempt: "late-a")
        let next = plan(resource: resource, session: "late-b", attempt: "late-b")
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        try #require(await execute(engine, .setCrossfade(commandID: .init("arm"), attemptID: first.attemptID, duration: 2)) ==
            .completed(commandID: .init("arm"), result: .withoutData))
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        try await waitUntil("incoming preparation did not request real bytes", engine: engine, timeout: 30) {
            resource.requestCount > 0
        }
        try #require(resource.requestCount > 0 && engine.preparedCrossfadeStateForTesting() != nil)
        #expect(engine.preparedCrossfadeStateForTesting()?.isReady == false)
        let command: DulcetPlaybackCommand = action == "zero"
            ? .setCrossfade(commandID: .init(action), attemptID: first.attemptID, duration: 0)
            : action == "discard"
                ? .discardPreloaded(commandID: .init(action), attemptID: next.attemptID)
                : .release(commandID: .init(action))
        try #require(!(await execute(engine, command)).isRejectedForCrossfadeTest)
        let beforeLateBytes = events.snapshot.count
        resource.resume(with: makePCMWave(duration: 6))
        try await waitUntil("outgoing paused fixture did not become ready", engine: engine, timeout: 30) {
            action == "release" || events.containsReady(seekability: .seekable)
        }
        try await requireEngineQueueDrain(engine)
        #expect(engine.preparedCrossfadeStateForTesting() == nil)
        #expect(engine.crossfadeStateForTesting() == nil && engine.currentPlayerRateForTesting() == 0)
        #expect(!events.snapshot.dropFirst(beforeLateBytes).contains {
            switch $0 {
            case .advancedToPreloaded, .playbackProgressBegan: true
            default: false
            }
        })
    }

    @Test(arguments: [false, true])
    func aFailedIncomingPreparationDoesNotStopTheCurrentTrack(requiresRefresh: Bool) async throws {
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 12)),
                         session: "failure-current", attempt: "failure-current")
        let resource = FailingPlaybackResource(error: requiresRefresh ? .authentication : .undecodable,
                                              refreshReason: requiresRefresh ? .unauthorized : nil)
        let next = plan(resource: resource, session: "failure-next", attempt: "failure-next")
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        try #require(await execute(engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        try await waitUntil("current playback did not begin before failing its preload", engine: engine,
                            timeout: 30) { events.progressBeganAttemptIDs.contains(first.attemptID) }
        try #require(events.progressBeganAttemptIDs.contains(first.attemptID))
        try #require(await execute(engine, .setCrossfade(commandID: .init("arm"), attemptID: first.attemptID, duration: 2)) ==
            .completed(commandID: .init("arm"), result: .withoutData))
        let failureStart = events.snapshot.count
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        try await waitUntil("incoming failure was not emitted", engine: engine, timeout: 30) {
            events.snapshot.dropFirst(failureStart).contains {
                if requiresRefresh { return $0 == .sourceRefreshRequired(attemptID: next.attemptID, reason: .unauthorized) }
                if case let .failedBeforeStart(id, _) = $0 { return id == next.attemptID }
                return false
            }
        }
        #expect(engine.preparedCrossfadeStateForTesting() == nil)
        #expect(player.rate == 1 && engine.currentPlayerIdentityForTesting() == ObjectIdentifier(player))
        #expect(!events.snapshot.dropFirst(failureStart).contains {
            switch $0 {
            case .advancedToPreloaded: true
            case let .paused(id, _), let .failedBeforeStart(id, _), let .failedAfterPartial(id, _, _): id == first.attemptID
            default: false
            }
        })
        #expect(resource.requestCount == 1, "The adapter must leave retry/refresh decisions to the core")
    }

    @Test
    func staleAndInvalidCrossfadeCommandsAreRejectedAndZeroKeepsGapless() async throws {
        let player = AVQueuePlayer()
        player.volume = 0.7
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 6)))
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        #expect(await execute(engine, .setCrossfade(commandID: .init("stale"),
            attemptID: .init("stale"), duration: 1)) ==
            .rejected(commandID: .init("stale"), reason: .invalidState))
        #expect(await execute(engine, .setCrossfade(commandID: .init("invalid"),
            attemptID: first.attemptID, duration: .nan)) ==
            .rejected(commandID: .init("invalid"), reason: .invalidState))
        _ = await execute(engine, .setCrossfade(commandID: .init("arm"), attemptID: first.attemptID, duration: 1))
        #expect(await execute(engine, .setCrossfade(commandID: .init("zero"),
            attemptID: first.attemptID, duration: 0)) ==
            .completed(commandID: .init("zero"), result: .withoutData))
        let next = plan(session: "next", attempt: "next")
        _ = await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("gapless item never advanced", engine: engine, timeout: 30) {
            events.containsAdvance(old: first.attemptID, new: next.attemptID)
        }
        #expect(engine.crossfadeStateForTesting() == nil)
        #expect(player.currentItem != nil, "gapless continues on the original queue")
        #expect(abs(player.volume - 0.7) < 0.001, "zero keeps the existing player's gain")
        let ended = try #require(events.snapshot.first {
            if case let .endedNaturally(id, _) = $0 { id == first.attemptID } else { false }
        })
        if case let .endedNaturally(_, position) = ended { #expect(abs(position - 6) < 0.1) }
    }

    @Test
    func shortIncomingTrackEndsActiveCrossfadeOverlapAndRestoresFullVolume() async throws {
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let first = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 5)), session: "a", attempt: "a")
        let short = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 1.2)), session: "b", attempt: "b")
        let third = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 2)), session: "c", attempt: "c")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .setCrossfade(commandID: .init("cf"), attemptID: first.attemptID, duration: 2.5))
        _ = await execute(engine, .preloadNext(commandID: .init("preload-b"), plan: short))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("crossfade into short track never started", engine: engine, timeout: 20) {
            events.containsAdvance(old: first.attemptID, new: short.attemptID)
        }
        #expect(engine.crossfadeStateForTesting() != nil)
        _ = await execute(engine, .preloadNext(commandID: .init("preload-c"), plan: third))
        try await waitUntil("short track never advanced to third track", engine: engine, timeout: 20) {
            events.containsAdvance(old: short.attemptID, new: third.attemptID)
        }
        #expect(engine.crossfadeStateForTesting() == nil)
        try await waitUntil("full volume never restored after overlap ended", engine: engine, timeout: 5) {
            abs(engine.currentPlayerVolumeForTesting() - 1) < 0.01
        }
    }

    @Test
    func endedQueueStaysPausedThroughCapabilityUpdatesAndInterruptions() async throws {
        let audioSession = RecordingAudioSession()
        let clock = ManualAVPlayerEngineClock()
        let controls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(clock: clock, usesAVFoundationMediaStack: false,
            audioSession: audioSession, systemMediaControls: controls)
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let only = plan()
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: only)) ==
            .accepted(commandID: .init("prepare")))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        try #require(await execute(engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 1, monotonicUptimeNanoseconds: 1_000_000_000)
        engine.updateRemoteCommandCapabilities(
            DulcetRemoteCommandCapabilities(seekableAttempt: only.attemptID, allowsNext: false, allowsPrevious: true),
            for: only.playbackSessionID
        )
        try await requireEngineQueueDrain(engine)

        engine.reportCurrentItemEndedForTesting()
        engine.updateRemoteCommandCapabilities(
            DulcetRemoteCommandCapabilities(seekableAttempt: nil, allowsNext: false, allowsPrevious: false),
            for: only.playbackSessionID
        )
        try await requireEngineQueueDrain(engine)
        #expect(controls.publications.last?.isPlaying == false)
        #expect(controls.publications.last?.rate == 0)

        let activationsBefore = audioSession.activationCount
        let eventsBeforeInterruption = events.snapshot.count
        audioSession.publish(.interruptionBegan)
        audioSession.publish(.interruptionEnded(systemAllowsResume: true))
        try await requireEngineQueueDrain(engine)
        #expect(audioSession.activationCount == activationsBefore)
        #expect(controls.transportPlayingStates.last == false)
        #expect(!events.snapshot.dropFirst(eventsBeforeInterruption).contains {
            if case .resumed = $0 { return true }
            return false
        })
    }
}

/// Controls only the first preroll completion; the retry uses AVPlayer's actual preroll.
private final class HeldFirstPrerollPlayer: AVQueuePlayer, @unchecked Sendable {
    private nonisolated let prerollLock = NSLock()
    private nonisolated(unsafe) var calls = 0
    private nonisolated(unsafe) var heldCompletion: (@Sendable (Bool) -> Void)?
    nonisolated var prerollCount: Int { prerollLock.withLock { calls } }
    nonisolated var hasHeldCompletion: Bool { prerollLock.withLock { heldCompletion != nil } }

    nonisolated override func preroll(atRate rate: Float, completionHandler: (@Sendable (Bool) -> Void)? = nil) {
        let hold = prerollLock.withLock {
            calls += 1
            if calls == 1 {
                heldCompletion = completionHandler
                return true
            }
            return false
        }
        if !hold { super.preroll(atRate: rate, completionHandler: completionHandler) }
    }

    nonisolated func finishFirstPreroll(_ finished: Bool) -> Bool {
        let completion = prerollLock.withLock {
            let saved = heldCompletion
            heldCompletion = nil
            return saved
        }
        guard let completion else { return false }
        completion(finished)
        return true
    }
}

private final class HeldPrerollPlayers: @unchecked Sendable {
    private let lock = NSLock()
    private var storedPlayer: HeldFirstPrerollPlayer?
    var player: HeldFirstPrerollPlayer? { lock.withLock { storedPlayer } }
    func make(item: AVPlayerItem) -> AVQueuePlayer {
        let player = HeldFirstPrerollPlayer(items: [item])
        lock.withLock { storedPlayer = player }
        return player
    }
}

/// Retains real AVFoundation decoding while controlling only the interleaving of a seek
/// completion and an already-created media observer. Callbacks always run on the engine queue.
private final class DeferredCrossfadeSeekPlayer: AVQueuePlayer, @unchecked Sendable {
    private nonisolated let seekLock = NSLock()
    private nonisolated(unsafe) var transportCalls: [String] = []
    private nonisolated(unsafe) var transportObservation: NSKeyValueObservation?
    private nonisolated(unsafe) var timeControlObservation: NSKeyValueObservation?
    private nonisolated(unsafe) var storedTimeControlStates: [Int] = []
    nonisolated var timeControlStates: [Int] { seekLock.withLock { storedTimeControlStates } }
    nonisolated var transportTrace: [String] { seekLock.withLock { transportCalls } }

    nonisolated func recordTransportChanges() {
        timeControlObservation = observe(\.timeControlStatus, options: [.new]) { [weak self] _, change in
            guard let self, let state = change.newValue else { return }
            self.seekLock.withLock {
                self.storedTimeControlStates.append(state.rawValue)
                self.transportCalls.append("time-control=\(state.rawValue)@\(ProcessInfo.processInfo.systemUptime)")
            }
        }
        transportObservation = observe(\.rate, options: [.new]) { [weak self] _, change in
            guard let self else { return }
            self.seekLock.withLock {
                self.transportCalls.append("rate=\(change.newValue ?? -1)@\(ProcessInfo.processInfo.systemUptime)")
            }
        }
    }

    nonisolated override func playImmediately(atRate rate: Float) {
        seekLock.withLock { transportCalls.append("play(\(rate))@\(ProcessInfo.processInfo.systemUptime)") }
        super.playImmediately(atRate: rate)
    }

    nonisolated override func pause() {
        seekLock.withLock { transportCalls.append("pause@\(ProcessInfo.processInfo.systemUptime)") }
        super.pause()
    }
    private nonisolated(unsafe) var shouldHold = false
    private nonisolated(unsafe) var finishRequested = false
    private nonisolated(unsafe) var heldSeek: (Bool, @Sendable (Bool) -> Void)?
    private nonisolated(unsafe) var latestCallback: (@Sendable (CMTime) -> Void)?
    private nonisolated(unsafe) var originalCallback: (@Sendable (CMTime) -> Void)?
    private nonisolated(unsafe) var callbackQueue: DispatchQueue?

    nonisolated func holdSeek() {
        seekLock.withLock { shouldHold = true; finishRequested = false; originalCallback = latestCallback }
    }
    nonisolated var hasHeldSeek: Bool { seekLock.withLock { heldSeek != nil } }
    nonisolated var heldSeekSucceeded: Bool { seekLock.withLock { heldSeek?.0 == true } }
    nonisolated func captureLatestCallbackForReplay() {
        seekLock.withLock { originalCallback = latestCallback }
    }

    nonisolated override func seek(
        to time: CMTime, toleranceBefore: CMTime, toleranceAfter: CMTime,
        completionHandler: @escaping @Sendable (Bool) -> Void
    ) {
        let hold = seekLock.withLock {
            if shouldHold {
                shouldHold = false
                return true
            }
            return false
        }
        super.seek(to: time, toleranceBefore: toleranceBefore, toleranceAfter: toleranceAfter) { [weak self] success in
            guard let self, hold else { completionHandler(success); return }
            let deferred = self.seekLock.withLock {
                guard !self.finishRequested else { return false }
                self.heldSeek = (success, completionHandler)
                return true
            }
            if !deferred { completionHandler(success) }
        }
    }

    @discardableResult
    nonisolated func finishSeek() -> Bool {
        let held = seekLock.withLock {
            finishRequested = true
            let value = heldSeek
            heldSeek = nil
            return value
        }
        guard let (success, completion) = held else { return false }
        completion(success)
        return true
    }

    nonisolated override func addPeriodicTimeObserver(
        forInterval interval: CMTime, queue: DispatchQueue?, using block: @escaping @Sendable (CMTime) -> Void
    ) -> Any {
        seekLock.withLock {
            latestCallback = block
            callbackQueue = queue
        }
        return super.addPeriodicTimeObserver(forInterval: interval, queue: queue, using: block)
    }

    /// Far from the song change nothing samples the time; the start of the fade is then the observer a seek has to fence.
    nonisolated override func addBoundaryTimeObserver(
        forTimes times: [NSValue], queue: DispatchQueue?, using block: @escaping @Sendable () -> Void
    ) -> Any {
        seekLock.withLock {
            latestCallback = { _ in block() }
            callbackQueue = queue
        }
        return super.addBoundaryTimeObserver(forTimes: times, queue: queue, using: block)
    }

    nonisolated func deliverOriginalTimestamp(_ seconds: Double) -> Bool {
        let (queue, callback) = seekLock.withLock { (callbackQueue, originalCallback) }
        guard let queue, let callback else { return false }
        queue.sync { callback(CMTime(seconds: seconds, preferredTimescale: 1_000)) }
        return true
    }
}

/// Real decoders with manually delivered boundary observations and a scripted outgoing clock.
private final class HeldCrossfadeBoundaryPlayer: AVQueuePlayer, @unchecked Sendable {
    private nonisolated let lock = NSLock()
    private nonisolated(unsafe) var boundary: (@Sendable () -> Void)?
    private nonisolated(unsafe) var position: TimeInterval?
    private nonisolated(unsafe) var afterFirstRead: (@Sendable () -> Void)?
    private nonisolated(unsafe) var readPosition = false
    private nonisolated(unsafe) var incoming: DeferredCrossfadeSeekPlayer?

    nonisolated var capturedBoundary: (@Sendable () -> Void)? { lock.withLock { boundary } }
    nonisolated var didReadPosition: Bool { lock.withLock { readPosition } }
    nonisolated var incomingPlayCount: Int {
        let incoming = lock.withLock { self.incoming }
        return incoming?.transportTrace.count(where: { $0.hasPrefix("play(") }) ?? 0
    }

    nonisolated func makeIncoming(item: AVPlayerItem) -> AVQueuePlayer {
        let player = DeferredCrossfadeSeekPlayer(items: [item])
        lock.withLock { incoming = player }
        return player
    }

    nonisolated func setPosition(_ position: TimeInterval, afterFirstRead: (@Sendable () -> Void)? = nil) {
        lock.withLock {
            self.position = position
            self.afterFirstRead = afterFirstRead
            readPosition = false
        }
    }

    nonisolated override func currentTime() -> CMTime {
        let (position, afterRead) = lock.withLock {
            let action = afterFirstRead
            afterFirstRead = nil
            readPosition = position != nil
            return (position, action)
        }
        afterRead?()
        return position.map { CMTime(seconds: $0, preferredTimescale: 1_000) } ?? super.currentTime()
    }

    nonisolated override func addBoundaryTimeObserver(
        forTimes times: [NSValue], queue: DispatchQueue?, using block: @escaping @Sendable () -> Void
    ) -> Any {
        if let queue { lock.withLock { boundary = { queue.sync(execute: block) } } }
        return super.addBoundaryTimeObserver(forTimes: times, queue: queue, using: {})
    }

    nonisolated override func addPeriodicTimeObserver(
        forInterval interval: CMTime, queue: DispatchQueue?, using block: @escaping @Sendable (CMTime) -> Void
    ) -> Any {
        // Prevent the live periodic fallback from winning the deliberately arranged race.
        super.addPeriodicTimeObserver(forInterval: interval, queue: queue, using: { _ in })
    }
}

private struct HeldCrossfadeBoundaryProof {
    let fixture: CrossfadeFixture
    let player: HeldCrossfadeBoundaryPlayer
    let clock: ManualAVPlayerEngineClock
    let commands: DispatchQueue
    let samples: DispatchQueue
    let boundary: @Sendable () -> Void

    static func start() async throws -> Self {
        let player = HeldCrossfadeBoundaryPlayer()
        let clock = ManualAVPlayerEngineClock()
        let commands = DispatchQueue(label: "crossfade-boundary-proof.commands")
        let samples = DispatchQueue(label: "crossfade-boundary-proof.samples")
        let fixture = try await CrossfadeFixture.start(player: player, playAfterPreparation: false) { _, controls in
            DulcetAVPlayerEngine(
                player: player, clock: clock, usesAVFoundationMediaStack: true,
                makeCrossfadePlayer: { player.makeIncoming(item: $0) },
                systemMediaControls: controls, queue: commands, mediaSamplingQueue: samples
            )
        }
        var ready = false
        defer {
            if !ready {
                fixture.engine.execute(.release(commandID: .init("cleanup"))) { _ in }
                try? FileManager.default.removeItem(at: fixture.localURL)
            }
        }
        let boundary = try #require(player.capturedBoundary)
        try #require(await execute(fixture.engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        try #require(player.rate > 0 && player.incomingPlayCount == 0)
        ready = true
        return Self(fixture: fixture, player: player, clock: clock, commands: commands, samples: samples, boundary: boundary)
    }

    func cleanUp() {
        fixture.engine.execute(.release(commandID: .init("cleanup"))) { _ in }
        try? FileManager.default.removeItem(at: fixture.localURL)
    }
}

private extension DulcetPlaybackCommandOutcome {
    var isRejectedForCrossfadeTest: Bool {
        if case .rejected = self { return true }
        return false
    }
}

private struct CrossfadeFixture {
    let localURL: URL
    let localByteLength: Int64
    let engine: DulcetAVPlayerEngine
    let originalPlayer: AVQueuePlayer
    let events: PlaybackEventRecorder
    let controls: RecordingSystemMediaControls
    let first: DulcetPlaybackPlan
    let next: DulcetPlaybackPlan
    let discardedQueuedIncoming: AVPlayerItem
    let preparedPlayerIdentity: ObjectIdentifier
    let preparedItemIdentity: ObjectIdentifier
    let preparedAssetIdentity: ObjectIdentifier
    let incomingResource: WholeRepresentationPlaybackResource
    let incomingRequestsBeforePlayback: [DulcetPlaybackResourceLoadRequest]
    let outgoingDuration: TimeInterval
    let crossfadeDuration: TimeInterval
    /// Outgoing media position at which the overlap begins and the first attempt ends naturally.
    var boundaryPosition: TimeInterval { outgoingDuration - crossfadeDuration }
    var observationWindow: CrossfadeObservationWindow {
        .init(outgoing: first.attemptID, incoming: next.attemptID, start: boundaryPosition, end: outgoingDuration)
    }

    /// Playback always starts four seconds of media before the boundary, so a longer
    /// `crossfadeDuration` lengthens the outgoing file (and the incoming one) rather than
    /// shortening the playback that precedes the boundary.
    static func start(
        player: AVQueuePlayer = AVQueuePlayer(),
        outgoingResource: (any DulcetPlaybackResourceLoading)? = nil,
        warmTransport: Bool = false,
        playAfterPreparation: Bool = true,
        crossfadeDuration: TimeInterval = 2,
        makeEngine: (AVQueuePlayer, RecordingSystemMediaControls) -> DulcetAVPlayerEngine = {
            DulcetAVPlayerEngine(player: $0, systemMediaControls: $1)
        }
    ) async throws -> CrossfadeFixture {
        let controls = RecordingSystemMediaControls()
        let engine = makeEngine(player, controls)
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let remaining = 4 + crossfadeDuration
        let outgoingDuration: TimeInterval = warmTransport ? remaining + 6 : remaining
        let bytes = makePCMWave(duration: outgoingDuration)
        let localURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".wav")
        try bytes.write(to: localURL)
        var handedOff = false
        defer {
            if !handedOff {
                engine.execute(.release(commandID: .init("failed-fixture-cleanup"))) { _ in }
                try? FileManager.default.removeItem(at: localURL)
            }
        }
        let first = plan(resource: outgoingResource ?? DulcetLocalFilePlaybackResource(
            fileURL: localURL, exactByteLength: Int64(bytes.count)),
            session: "crossfade-a", attempt: "crossfade-a")
        let incomingResource = WholeRepresentationPlaybackResource(
            data: makePCMWave(duration: max(6, crossfadeDuration + 4)))
        let next = plan(resource: incomingResource, session: "crossfade-b", attempt: "crossfade-b")
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        let original = try #require(player.items().first)
        let discardedQueuedIncoming = try #require(player.items().last)
        try #require(player.items().count == 2)
        try #require(await execute(engine, .setCrossfade(commandID: .init("crossfade"),
            attemptID: first.attemptID, duration: crossfadeDuration)) ==
            .completed(commandID: .init("crossfade"), result: .withoutData))
        let ready = { @Sendable in
            original.status == .readyToPlay && player.currentItem === original &&
                engine.preparedCrossfadeStateForTesting()?.isReady == true
        }
        try await waitUntil("engine did not prepare its incoming decoder while paused", engine: engine,
                            timeout: 30,
                            mediaState: {
                                "outgoing-status=\(original.status.rawValue) original-current=\(player.currentItem === original) rate=\(player.rate) position=\(CMTimeGetSeconds(player.currentTime())) prepared=\(String(describing: engine.preparedCrossfadeStateForTesting())) events=\(events.snapshot)"
                            }, condition: ready)
        try #require(ready() && player.rate == 0,
                     "Both real decoders must be ready with the original paused")
        let prepared = try #require(engine.preparedCrossfadeStateForTesting())
        try #require(prepared.rate == 0 && abs(prepared.position) < 0.05,
                     "Preparation must not start or consume the incoming track")
        // A read cut off by the takeover gives the item a fresh asset, one step below the queued one.
        let queuedURL = try #require(await MainActor.run { (discardedQueuedIncoming.asset as? AVURLAsset)?.url })
        try #require(prepared.loaderURL?.host() == queuedURL.host() && prepared.loaderURL?.query() == queuedURL.query() &&
                     prepared.loaderURL?.path().hasPrefix(queuedURL.path()) == true,
                     "Preparation must keep the queued item's loader")
        try #require(!events.containsProgressBegan && !events.snapshot.contains {
            if case .advancedToPreloaded = $0 { true } else { false }
        }, "Paused preparation must not report listening progress or a queue boundary")
        if warmTransport {
            let start = outgoingDuration - remaining
            try #require(await execute(engine, .seek(commandID: .init("stage-boundary"), position: start)) ==
                .completed(commandID: .init("stage-boundary"), result: .withoutData))
            try #require(ready() && player.rate == 0 && abs(CMTimeGetSeconds(player.currentTime()) - start) < 0.05,
                         "The real paused seek must leave the staged remainder before the original ends")
            try #require(engine.preparedCrossfadeStateForTesting()?.playerIdentity == prepared.playerIdentity,
                         "Seeking the outgoing item must retain its prepared incoming decoder")
        }
        let incomingRequestsBeforePlayback = incomingResource.requests
        try #require(!incomingRequestsBeforePlayback.isEmpty)
        print("DULCET CROSSFADE PREPARATION ready-decoders=2 paused=true outgoing-position=\(CMTimeGetSeconds(player.currentTime())) incoming-position=\(prepared.position) incoming-rate=\(prepared.rate) remaining=\(remaining) crossfade=\(crossfadeDuration) incoming-requests=\(incomingRequestsBeforePlayback)")
        if playAfterPreparation {
            try #require(await execute(engine, .play(commandID: .init("play"))) ==
                .accepted(commandID: .init("play")))
        }
        handedOff = true
        return Self(localURL: localURL, localByteLength: Int64(bytes.count), engine: engine,
                    originalPlayer: player, events: events, controls: controls,
                    first: first, next: next, discardedQueuedIncoming: discardedQueuedIncoming,
                    preparedPlayerIdentity: prepared.playerIdentity, preparedItemIdentity: prepared.itemIdentity,
                    preparedAssetIdentity: prepared.assetIdentity, incomingResource: incomingResource,
                    incomingRequestsBeforePlayback: incomingRequestsBeforePlayback,
                    outgoingDuration: outgoingDuration, crossfadeDuration: crossfadeDuration)
    }
}

@Suite(.serialized)
struct AVPlayerResourceLoaderIntegrationTests {
    @Test
    func progressivePrepareRoutesAVFoundationRequestsThroughTheCustomLoader() async throws {
        let resource = InMemoryPlaybackResource(data: makePCMWave(duration: 2))
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())

        let outcome = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan(resource: resource)))
        #expect(outcome == .accepted(commandID: .init("prepare")))
        let playOutcome = await execute(engine, .play(commandID: .init("play")))
        #expect(playOutcome == .accepted(commandID: .init("play")))

        // This is intentionally an AVFoundation integration assertion on every Apple target. It
        // requests playback and stops at the first resource request rather than waiting for
        // simulator media readiness, which is a separate engine-state concern pinned below with
        // the manual clock.
        try await waitUntil(
            "AVFoundation did not route through the custom resource loader",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            !resource.requests.isEmpty
        }
        #expect(
            resource.requests.count > 0,
            Comment(rawValue: "custom loader received \(resource.requests.count) requests")
        )
        #expect(resource.requests.first?.range.start == 0)
        #expect(resource.requests.first?.requiresAudioSignature == true)

        _ = await execute(engine, .release(commandID: .init("release")))
    }
}

#if os(macOS)
/// Spec §12.5: a cold transcode honours no range. Navidrome answers the loader's first ranged read
/// with HTTP 200 and the whole representation (OBSERVED against Navidrome 0.63.2: a 2-minute
/// FLAC capped at 96 kbps answered `bytes=0-262143` with all 1,440,509 bytes). That body is longer
/// than the chunk the loader asked for and is still the resource from its first byte, so the item
/// must become ready from it rather than fail.
@Suite(.serialized)
struct AVPlayerWholeRepresentationTests {
    @Test
    func aWholeRepresentationLongerThanTheChunkMakesTheItemReady() async throws {
        let wave = makePCMWave(duration: 90)
        #expect(Int64(wave.count) > DulcetAVAssetResourceLoaderDelegate.maximumChunkLength,
                "The control: the body must outgrow one chunk")
        let resource = WholeRepresentationPlaybackResource(data: wave)
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let failures: @Sendable () -> [DulcetPlaybackFailure] = {
            events.snapshot.compactMap { event in
                switch event {
                case let .failedBeforeStart(_, error), let .failedAfterPartial(_, _, error): error
                default: nil
                }
            }
        }

        let ready: @Sendable () -> Bool = {
            events.snapshot.contains { if case .ready = $0 { true } else { false } }
        }

        _ = await execute(engine, .prepare(commandID: .init("whole-prepare"), plan: plan(resource: resource)))
        try await waitUntil(
            "AVPlayer neither became ready nor failed on a whole-representation answer",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            ready() || !failures().isEmpty
        }
        #expect(failures().isEmpty, "reported \(failures())")
        #expect(ready())
        #expect(resource.requestCount > 0)
        #expect(resource.requests.first?.range.length == DulcetAVAssetResourceLoaderDelegate.initialChunkLength)
        _ = await execute(engine, .release(commandID: .init("whole-release")))
    }
}

#endif

/// Answers every read, whatever its range, with the whole representation and no range support,
/// as a server does for a transcode it has not cached.
private final class WholeRepresentationPlaybackResource: DulcetPlaybackResourceLoading, @unchecked Sendable {
    private let data: Data
    private let lock = NSLock()
    private var requestStorage: [DulcetPlaybackResourceLoadRequest] = []

    init(data: Data) {
        self.data = data
    }

    var description: String { "WholeRepresentationPlaybackResource(<redacted>)" }

    var requestCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return requestStorage.count
    }

    var requests: [DulcetPlaybackResourceLoadRequest] {
        lock.lock()
        defer { lock.unlock() }
        return requestStorage
    }

    func load(
        _ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        lock.lock()
        requestStorage.append(request)
        lock.unlock()
        guard request.range.start == 0 else {
            completion(.failed(error: .protocolViolation, refreshReason: .validationFailed))
            return InMemoryPlaybackOperation()
        }
        completion(.loaded(
            data: data,
            contentInformation: .init(contentLength: Int64(data.count), supportsByteRanges: false)
        ))
        return InMemoryPlaybackOperation()
    }
}

/// Spec §12.12: a failure that belongs to the item moves the queue past it. AVFoundation failing
/// to decode an item's own media is that failure, so the engine must name it `.undecodable`
/// (which the core reads as `Playback.NoPlayableSource`), never `.engine`, which the queue stops on.
@Suite(.serialized)
struct AVPlayerDecodeFailureTests {
    /// Force the public state from the hosted failure: Play accepted, ready item, transport
    /// paused, no progress and no verdict. The recovery must ask the real decoder to render.
    @Test
    func lostStartupPlaySurfacesTheRealDecoderFailure() async throws {
        let player = StartupPlayDroppingPlayer(dropCount: 1)
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let resource = SuspendedPlaybackResource()
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan(
            resource: resource, expectedContainer: .mp3
        )))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("the decoder never requested the bytes", engine: engine,
                            timeout: realAVFoundationProgressTimeout) { resource.requestCount > 0 }
        resource.resume(with: mp3FramesWithUndecodablePayloads())
        try await waitUntil("the recovery never reached the real decoder", engine: engine,
                            timeout: undecodableVerdictTimeout) {
            events.snapshot.contains { if case .failedBeforeStart(_, .undecodable) = $0 { true } else { false } }
        }
        #expect(player.playRequestCount == 2, "one requested Play and one transport recovery")
        #expect(!events.containsProgressBegan)
        #expect(events.snapshot.filter { if case .failedBeforeStart = $0 { true } else { false } }.count == 1)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func lostStartupPlayStartsValidMediaAfterDelayedBytes() async throws {
        let player = StartupPlayDroppingPlayer(dropCount: 1)
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let resource = SuspendedPlaybackResource()
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan(resource: resource)))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("the loader never requested delayed bytes", engine: engine,
                            timeout: realAVFoundationProgressTimeout) { resource.requestCount > 0 }
        #expect(!events.containsReady)
        #expect(player.playRequestCount == 1)
        resource.resume(with: makePCMWave(duration: 4))
        try await waitUntil("the recovered valid item never progressed", engine: engine,
                            timeout: realAVFoundationProgressTimeout) { events.containsProgressBegan }
        #expect(player.playRequestCount == 2)
        #expect(!events.snapshot.contains { if case .failedBeforeStart = $0 { true } else { false } })
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test(arguments: DecodePlayTiming.allCases)
    func mediaAVFoundationCannotDecodeFailsAsUndecodable(playTiming: DecodePlayTiming) async throws {
        let bytes = mp3FramesWithUndecodablePayloads()
        let immediate = InMemoryPlaybackResource(data: bytes)
        let suspended = SuspendedPlaybackResource()
        let resource: any DulcetPlaybackResourceLoading = playTiming == .beforeBytes ? suspended : immediate
        let requestCount: @Sendable () -> Int = {
            playTiming == .beforeBytes ? suspended.requestCount : immediate.requests.count
        }
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan(resource: resource, expectedContainer: .mp3)

        let prepareOutcome = await execute(engine, .prepare(commandID: .init("undecodable-prepare"), plan: playbackPlan))
        #expect(prepareOutcome == .accepted(commandID: .init("undecodable-prepare")))
        let item = try #require(player.items().first)
        let diagnostics = DecodeVerdictDiagnostics(player: player, item: item)
        defer { diagnostics.invalidate() }
        if playTiming == .afterReady {
            try await waitUntil(
                "AVFoundation never made the item ready for the play-after-ready control",
                engine: engine,
                timeout: realAVFoundationProgressTimeout,
                mediaState: { diagnostics.describe() }
            ) { events.containsReady }
        }
        let playOutcome = await execute(engine, .play(commandID: .init("undecodable-play")))
        #expect(playOutcome == .accepted(commandID: .init("undecodable-play")))
        if playTiming == .beforeBytes {
            // Force play to arrive while the loader has not delivered even the header. This
            // controls the ordering without relying on a host being slow enough to hit it.
            try await waitUntil(
                "AVFoundation never requested the suspended undecodable bytes",
                engine: engine,
                timeout: realAVFoundationProgressTimeout,
                mediaState: { diagnostics.describe() }
            ) { suspended.requestCount > 0 }
            #expect(item.status == .unknown)
            suspended.resume(with: bytes)
        }
        let mediaState = PlayerMediaState(player: player, first: item, next: nil)
        let failures: @Sendable () -> [DulcetPlaybackFailure] = {
            events.snapshot.compactMap { event in
                switch event {
                case let .failedBeforeStart(_, error), let .failedAfterPartial(_, _, error): error
                default: nil
                }
            }
        }
        let describeState: @Sendable () -> String = {
            "\(mediaState.describe()) item_status=\(item.status.rawValue) " +
                "item_error=\(item.error.map { ($0 as NSError).code.description } ?? "none") " +
                "requests=\(requestCount()) events=\(events.snapshot.map(eventName)) " +
                "play_timing=\(playTiming.rawValue) \(diagnostics.describe())"
        }
        let verdictArrived: @Sendable () -> Bool = {
            mediaState.observe()
            return !failures().isEmpty
        }
        // AVFoundation reaches this verdict by rendering, and on a hosted simulator that can take
        // well over a minute while the engine queue answers in milliseconds. OBSERVED in CI: about
        // 65-70 s in #154 and #159, and about 88 s on #164's run 36660636272, where an independent
        // AudioQueue primed silence in 0.016 s once the old 60 s budget ran out -- so a working host audio output
        // does not bound the verdict's latency, and a probe of it cannot decide pass or fail.
        // Run 37944337563 subsequently emitted no verdict at all on tvOS Simulator within 270 s.
        // That remains undiagnosed: the independent signals below distinguish an engine missing
        // a notification from AVFoundation publishing none during observation (after prepare,
        // before play, through the verdict wait). Slow prior runs do not explain a paused player
        // at time zero. The deadline still has teeth: a verdict that never arrives, or arrives
        // as anything but `.undecodable`, fails.
        try await waitUntil(
            "AVFoundation never reported the undecodable item as failed",
            engine: engine,
            timeout: undecodableVerdictTimeout,
            mediaState: describeState,
            condition: verdictArrived
        )
        // The experiment is the one intended: the item was read through the loader, so the
        // failure is AVFoundation's verdict on these bytes, not a refusal before it saw them.
        #expect(requestCount() > 0)
        #expect(failures() == [.undecodable], "reported \(failures())")
        #expect(!events.containsProgressBegan)
        print("DULCET UNDECODABLE ENGINE OBSERVED failures=\(failures()) \(describeState())")
        _ = await execute(engine, .release(commandID: .init("undecodable-release")))
    }

    @Test
    func decodeDiagnosticsCaptureFailureSignalsWithoutCredentialStrings() {
        let item = AVPlayerItem(url: URL(string: "dulcet-test://diagnostics")!)
        let diagnostics = DecodeVerdictDiagnostics(player: AVQueuePlayer(), item: item)
        defer { diagnostics.invalidate() }
        let canary = "diagnostic-credential-canary"
        let error = NSError(
            domain: AVFoundationErrorDomain,
            code: AVError.Code.decodeFailed.rawValue,
            userInfo: [NSLocalizedDescriptionKey: canary,
                       NSUnderlyingErrorKey: NSError(domain: canary, code: -7)]
        )
        NotificationCenter.default.post(
            name: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            userInfo: [AVPlayerItemFailedToPlayToEndTimeErrorKey: error]
        )
        let description = diagnostics.describe()
        #expect(description.contains("AVPlayerItemFailedToPlayToEndTimeNotification error=AVFoundation:-11821/other:-7"))
        #expect(!description.contains(canary))
        // Transport noise may fill the bounded history before the wait expires. Keep the
        // failure evidence independently, or a missing engine event could look like a missing
        // AVFoundation notification once the history rolls over.
        for _ in 0..<40 {
            NotificationCenter.default.post(name: .AVPlayerItemPlaybackStalled, object: item)
        }
        let filled = diagnostics.describe()
        #expect(filled.contains("AVPlayerItemFailedToPlayToEndTimeNotification=1"))
        #expect(filled.contains("AVPlayerItemPlaybackStalledNotification=40"))
        #expect(filled.contains("latest_failure=AVFoundation:-11821/other:-7"))
        #expect(!filled.contains(canary))
        diagnostics.invalidate()
        NotificationCenter.default.post(name: .AVPlayerItemPlaybackStalled, object: item)
        #expect(diagnostics.describe() == filled, "invalidated diagnostics kept receiving notifications")
    }
}

@Suite(.serialized)
struct AVPlayerStartupRecoveryTests {
    @Test
    func remoteToggleGetsAFreshRecoveryAfterADeliberatePause() async throws {
        let clock = ManualAVPlayerEngineClock()
        let player = StartupPlayDroppingPlayer(dropCount: .max)
        let controls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: false,
                                         systemMediaControls: controls)
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        #expect(controls.send(.toggle(sessionID: .init("session"))))
        #expect(clock.fireScheduledDeadline())
        #expect(player.playRequestCount == 2)
        #expect(clock.scheduledDelay == DulcetAVPlayerEngine.startupRecoveryVerdictBudget - 2)
        #expect(controls.send(.toggle(sessionID: .init("session"))))
        #expect(!clock.fireScheduledDeadline())
        #expect(controls.send(.toggle(sessionID: .init("session"))))
        #expect(clock.scheduledDelay == DulcetAVPlayerEngine.startupRecoveryDelay)
        #expect(clock.fireScheduledDeadline())
        #expect(player.playRequestCount == 4)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func waitingForMediaDoesNotReassertPlayButHasAnAbsoluteFailureDeadline() async throws {
        let clock = ManualAVPlayerEngineClock()
        let player = StartupPlayDroppingPlayer(dropCount: .max, transportOverride: .waitingToPlayAtSpecifiedRate)
        let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: false, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        engine.reportPlayerTransportChangedForTesting()
        #expect(clock.fireScheduledDeadline())
        #expect(player.playRequestCount == 1)
        clock.advanceMonotonic(by: 118)
        #expect(clock.fireScheduledDeadline())
        #expect(clock.monotonicNow == 120)
        #expect(events.snapshot.last == .failedBeforeStart(attemptID: .init("attempt"), error: .engine))
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func aMissingVerdictIsBoundedAndIsNotInventedAsADecodeFailure() async throws {
        let clock = ManualAVPlayerEngineClock()
        let player = StartupPlayDroppingPlayer(dropCount: .max)
        let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: false, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan(
            resource: InMemoryPlaybackResource(data: makePCMWave(duration: 2))
        )))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        #expect(clock.scheduledDelay == DulcetAVPlayerEngine.startupRecoveryDelay)
        #expect(clock.fireScheduledDeadline())
        #expect(player.playRequestCount == 2)
        #expect(clock.scheduledDelay == DulcetAVPlayerEngine.startupRecoveryVerdictBudget - 2)
        #expect(clock.fireScheduledDeadline())
        #expect(events.snapshot.last == .failedBeforeStart(attemptID: .init("attempt"), error: .engine))
        engine.reportPlayerTransportChangedForTesting()
        #expect(!clock.fireScheduledDeadline(), "a failed attempt must not recover again")
        #expect(events.snapshot.filter { if case .failedBeforeStart = $0 { true } else { false } }.count == 1)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test(arguments: [false, true])
    func anOpenReadDefersRecoveryButCannotExtendThePlayBudget(completeRead: Bool) async throws {
        let clock = ManualAVPlayerEngineClock()
        let player = StartupPlayDroppingPlayer(dropCount: .max)
        let resource = SuspendedPlaybackResource()
        let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: true, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan(resource: resource)))
        _ = await execute(engine, .play(commandID: .init("play")))
        // This is a real AVAssetResourceLoadingRequest whose resource callback is held open.
        try await waitUntil("AVFoundation never opened the suspended read", engine: engine,
                            timeout: realAVFoundationProgressTimeout) { resource.requestCount > 0 }
        #expect(engine.currentItemHasPendingRequestsForTesting())
        // Inject Ready while keeping the real read open, so the pending-read guard itself
        // (rather than readiness gating) must prevent the otherwise eligible reassertion.
        engine.reportCurrentItemReadyForTesting(duration: 4, seekability: .seekable)
        #expect(clock.fireScheduledDeadline())
        #expect(clock.monotonicNow == 2)
        #expect(player.playRequestCount == 1, "an outstanding read must defer transport recovery")
        #expect(!events.snapshot.contains { if case .failedBeforeStart = $0 { true } else { false } })
        if completeRead {
            resource.resume(with: makePCMWave(duration: 4))
            try await waitUntil("the suspended read never finished", engine: engine,
                                timeout: realAVFoundationProgressTimeout) {
                events.containsReady && !engine.currentItemHasPendingRequestsForTesting()
            }
            #expect(clock.fireScheduledDeadline())
            #expect(clock.monotonicNow == 4)
            #expect(player.playRequestCount == 2, "delivery must allow the one recovery")
        }
        clock.advanceMonotonic(by: 119 - clock.monotonicNow)
        #expect(clock.fireScheduledDeadline())
        // If still polling an open read, the final callback is the remaining one second.
        if !completeRead { #expect(clock.fireScheduledDeadline()) }
        #expect(clock.monotonicNow == 120)
        #expect(events.snapshot.last == .failedBeforeStart(attemptID: .init("attempt"), error: .engine))
        if !completeRead {
            #expect(engine.currentItemHasPendingRequestsForTesting(), "no completion or didCancel rescued this read")
            #expect(player.playRequestCount == 1)
        }
        #expect(!clock.fireScheduledDeadline())
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func transportFlapsAndRepeatedPlayCannotResetTheDeadline() async throws {
        let clock = ManualAVPlayerEngineClock()
        let player = StartupPlayDroppingPlayer(dropCount: .max)
        let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: false, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        #expect(clock.fireScheduledDeadline())
        clock.advanceMonotonic(by: 58)
        player.setTransportOverride(.waitingToPlayAtSpecifiedRate)
        engine.reportPlayerTransportChangedForTesting()
        clock.advanceMonotonic(by: 59)
        player.setTransportOverride(.paused)
        engine.reportPlayerTransportChangedForTesting()
        _ = await execute(engine, .play(commandID: .init("play-again")))
        #expect(clock.fireScheduledDeadline())
        #expect(clock.monotonicNow == 120)
        #expect(events.snapshot.last == .failedBeforeStart(attemptID: .init("attempt"), error: .engine))
        #expect(!clock.fireScheduledDeadline())
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test(arguments: StartupRecoveryCancellation.allCases)
    func deliberateOrTerminalStateCancelsThePendingRecovery(reason: StartupRecoveryCancellation) async throws {
        let clock = ManualAVPlayerEngineClock()
        let player = StartupPlayDroppingPlayer(dropCount: .max)
        let audioSession = RecordingAudioSession()
        let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: false,
                                         audioSession: audioSession,
                                         systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 2)))
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        #expect(clock.scheduledDelay == DulcetAVPlayerEngine.startupRecoveryDelay)
        switch reason {
        case .pause: _ = await execute(engine, .pause(commandID: .init("pause")))
        case .interruption:
            audioSession.publish(.interruptionBegan)
            _ = await engine.probeQueueLivenessForTesting()
        case .route:
            audioSession.publish(.routeChanged(old: .bluetooth, new: .builtIn, becomingNoisy: true))
            _ = await engine.probeQueueLivenessForTesting()
        case .progress:
            clock.tick(isPlaying: true, mediaPosition: 0.5, monotonicUptimeNanoseconds: 500_000_000)
        case .failure: engine.reportCurrentItemFailedForTesting(.undecodable)
        case .replacement:
            _ = await execute(engine, .replaceCurrent(commandID: .init("replace"), plan: plan(
                resource: InMemoryPlaybackResource(data: makePCMWave(duration: 2)), attempt: "replacement"
            )))
        case .release: _ = await execute(engine, .release(commandID: .init("release")))
        }
        engine.reportPlayerTransportChangedForTesting()
        if case .replacement = reason {
            // Replacement retains accepted Play intent even when the old native Play was
            // dropped. Its own recovery is valid; the retired attempt must never fail later.
            try #require(player.playRequestCount == 2)
            engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
            try #require(clock.fireScheduledDeadline())
            #expect(player.playRequestCount == 3)
            try #require(clock.fireScheduledDeadline())
            #expect(events.snapshot.contains(.failedBeforeStart(attemptID: .init("replacement"), error: .engine)))
            #expect(!events.snapshot.contains {
                if case let .failedBeforeStart(id, .engine) = $0 { id == playbackPlan.attemptID } else { false }
            })
        } else {
            #expect(!clock.fireScheduledDeadline())
            #expect(player.playRequestCount == 1)
            #expect(!events.snapshot.contains { if case .failedBeforeStart(_, .engine) = $0 { true } else { false } })
        }
        _ = await execute(engine, .release(commandID: .init("cleanup")))
    }
}

enum StartupRecoveryCancellation: CaseIterable, Sendable {
    case pause, interruption, route, progress, failure, replacement, release
}

/// Injects a dropped initial Play; that cause of the hosted tvOS state remains ASSUMED.
/// Subsequent calls use AVFoundation unchanged, including the decoder's real error notification.
private final class StartupPlayDroppingPlayer: AVQueuePlayer, @unchecked Sendable {
    private nonisolated let lock = NSLock()
    private nonisolated let dropCount: Int
    private nonisolated(unsafe) var transportOverride: AVPlayer.TimeControlStatus? // protected by lock
    private nonisolated(unsafe) var count = 0 // protected by lock

    nonisolated init(dropCount: Int, transportOverride: AVPlayer.TimeControlStatus? = nil) {
        self.dropCount = dropCount
        self.transportOverride = transportOverride
        super.init()
    }

    nonisolated override var timeControlStatus: AVPlayer.TimeControlStatus {
        lock.lock()
        let value = transportOverride
        lock.unlock()
        return value ?? super.timeControlStatus
    }

    nonisolated func setTransportOverride(_ value: AVPlayer.TimeControlStatus) {
        lock.lock()
        transportOverride = value
        lock.unlock()
    }

    nonisolated var playRequestCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return count
    }

    nonisolated override func playImmediately(atRate rate: Float) {
        lock.lock()
        count += 1
        let drop = count <= dropCount
        lock.unlock()
        if !drop { super.playImmediately(atRate: rate) }
    }
}

enum DecodePlayTiming: String, CaseIterable, Sendable {
    case immediatelyAfterPrepare, afterReady, beforeBytes
}

/// Records AVFoundation's signals independently of the engine's observers. Only closed domain
/// names and numeric codes leave the errors: URLs, error comments and user-info strings may
/// contain stream credentials. Keep a bounded transition history, not a poll on every wait turn.
/// The observation window starts after prepare, before the test requests play.
private final class DecodeVerdictDiagnostics: @unchecked Sendable {
    private let player: AVQueuePlayer
    private let item: AVPlayerItem
    private let lock = NSLock()
    private let started = ContinuousClock().now
    private var signals: [String] = []
    private var signalCount = 0
    private var notificationCounts: [String: Int] = [:]
    private var latestFailure: String?
    private var observers: [NSKeyValueObservation] = []
    private var notifications: [NSObjectProtocol] = []

    init(player: AVQueuePlayer, item: AVPlayerItem) {
        self.player = player
        self.item = item
        observers.append(player.observe(\.timeControlStatus, options: [.initial, .new]) { [weak self] player, _ in
            self?.append("transport=\(player.timeControlStatus.rawValue) rate=\(player.rate)")
        })
        observers.append(item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
            self?.append("item_status=\(item.status.rawValue) error=\(Self.errorCodes(item.error))")
        })
        for name in [Notification.Name.AVPlayerItemFailedToPlayToEndTime,
                     .AVPlayerItemNewErrorLogEntry, .AVPlayerItemPlaybackStalled,
                     .AVPlayerItemDidPlayToEndTime] {
            notifications.append(NotificationCenter.default.addObserver(forName: name, object: item, queue: nil) {
                [weak self] notification in
                let error = notification.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
                let codes = Self.errorCodes(error)
                self?.append(
                    "\(notification.name.rawValue) error=\(codes)",
                    notificationName: notification.name.rawValue,
                    failureCodes: notification.name == .AVPlayerItemFailedToPlayToEndTime ? codes : nil
                )
            })
        }
    }

    func invalidate() {
        observers.forEach { $0.invalidate() }
        notifications.forEach(NotificationCenter.default.removeObserver)
        observers.removeAll()
        notifications.removeAll()
    }

    func describe() -> String {
        lock.lock()
        let history = signals
        let dropped = signalCount - history.count
        let counts = notificationCounts.keys.sorted().map { "\($0)=\(notificationCounts[$0]!)" }
        let failure = latestFailure ?? "none"
        lock.unlock()
        let log = item.errorLog()?.events.map {
            "\(Self.domainName($0.errorDomain)):\($0.errorStatusCode)"
        } ?? []
        return "player_status=\(player.status.rawValue) player_error=\(Self.errorCodes(player.error)) " +
            "signals=\(history) dropped_signals=\(dropped) notifications=\(counts) " +
            "latest_failure=\(failure) error_log=\(log)"
    }

    private func append(_ signal: String, notificationName: String? = nil, failureCodes: String? = nil) {
        lock.lock()
        defer { lock.unlock() }
        if let notificationName { notificationCounts[notificationName, default: 0] += 1 }
        if let failureCodes { latestFailure = failureCodes }
        signalCount += 1
        signals.append("t=\(formatSeconds(durationSeconds(started.duration(to: ContinuousClock().now)))) \(signal)")
        if signals.count > 32 { signals.removeFirst() }
    }

    private static func domainName(_ domain: String) -> String {
        switch domain {
        case AVFoundationErrorDomain: "AVFoundation"
        case NSURLErrorDomain: "URL"
        case NSOSStatusErrorDomain: "OSStatus"
        case "CoreMediaErrorDomain": "CoreMedia"
        default: "other"
        }
    }

    private static func errorCodes(_ error: Error?) -> String {
        var error = error as NSError?
        var codes: [String] = []
        while let current = error, codes.count < DulcetApplePlaybackErrorSanitizer.underlyingErrorDepth {
            codes.append("\(domainName(current.domain)):\(current.code)")
            error = current.userInfo[NSUnderlyingErrorKey] as? NSError
        }
        return codes.isEmpty ? "none" : codes.joined(separator: "/")
    }
}

/// Three times the longest verdict CI has shown (about 88 s on #164's run 36660636272).
private let undecodableVerdictTimeout: TimeInterval = 270

/// The case name alone: the associated attempt ids would bury the sequence a failure needs to show.
private func eventName(_ event: DulcetPlaybackEvent) -> String {
    String(String(describing: event).prefix { $0 != "(" })
}

/// An ID3 tag, then MP3 frame headers (MPEG-1 Layer III, 128 kbit/s, 44.1 kHz) each followed by a
/// payload that is not audio. OBSERVED on macOS: AVFoundation finds the frames, reports the item
/// ready, then posts `AVPlayerItemFailedToPlayToEndTime` with `decodeFailed` (-11821). Bytes that
/// hold no frame header at all are not this case -- AVFoundation plays them as a fraction of a
/// second of nothing and stops without an error.
private func mp3FramesWithUndecodablePayloads() -> Data {
    let title = Array("Undecodable".utf8)
    let body: [UInt8] = [0] + title
    var frame: [UInt8] = Array("TIT2".utf8)
    frame += withUnsafeBytes(of: UInt32(body.count).bigEndian, Array.init)
    frame += [0, 0] + body
    let size = frame.count
    var bytes: [UInt8] = Array("ID3".utf8) + [3, 0, 0]
    bytes += [UInt8((size >> 21) & 0x7F), UInt8((size >> 14) & 0x7F), UInt8((size >> 7) & 0x7F), UInt8(size & 0x7F)]
    bytes += frame
    var state: UInt32 = 12_345
    for _ in 0..<380 {
        bytes += [0xFF, 0xFB, 0x90, 0x64]
        for _ in 0..<413 {
            state = state &* 1_103_515_245 &+ 12_345
            bytes.append(UInt8(truncatingIfNeeded: (state & 0x7FFF_FFFF) >> 16))
        }
    }
    return Data(bytes)
}

@Suite(.serialized)
struct AVPlayerEngineTests {
    @Test
    func failedSeeksKeepTheLastObservedPositionIncludingAfterSupersession() async throws {
        let player = HeldSeekResultPlayer()
        let clock = ManualAVPlayerEngineClock()
        let controls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: false, systemMediaControls: controls)
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        engine.reportCurrentItemReadyForTesting(duration: 120, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 10, monotonicUptimeNanoseconds: 10_000_000_000)
        _ = await execute(engine, .pause(commandID: .init("pause")))
        for index in 0..<2 {
            let seek = Task { await execute(engine, .seek(commandID: .init("failed-\(index)"), position: 0)) }
            try await waitUntil("seek completion was not held", engine: engine) { player.pendingCount == 1 }
            #expect(controls.transports.last?.1 == 0)
            #expect(controls.transports.last?.2 == 0)
            player.finishFirst(success: false)
            #expect(await seek.value == .rejected(commandID: .init("failed-\(index)"), reason: .failed(.engine)))
            #expect(controls.transports.last?.1 == 10)
        }
        let failures = events.snapshot.compactMap { event -> Double? in
            if case let .seekFailed(_, from, _) = event { return from }; return nil
        }
        #expect(failures == [10, 10], "Neither rejected seek reached zero")
        let stale = Task { await execute(engine, .seek(commandID: .init("stale"), position: 0)) }
        try await waitUntil("stale seek was not held", engine: engine) { player.pendingCount == 1 }
        let winner = Task { await execute(engine, .seek(commandID: .init("winner"), position: 5)) }
        try await waitUntil("winner seek was not held", engine: engine) { player.pendingCount == 2 }
        player.finishFirst(success: false)
        #expect(await stale.value == .rejected(commandID: .init("stale"), reason: .invalidState))
        #expect(controls.transports.last?.1 == 5)
        player.finishFirst(success: true)
        #expect(await winner.value == .completed(commandID: .init("winner"), result: .withoutData))
        let last = Task { await execute(engine, .seek(commandID: .init("last"), position: 0)) }
        try await waitUntil("last seek was not held", engine: engine) { player.pendingCount == 1 }
        player.finishFirst(success: false)
        _ = await last.value
        #expect(events.snapshot.contains { if case let .seekFailed(_, from, _) = $0 { return from == 5 }; return false })
    }

    @Test @MainActor
    func bufferedDecoderRangesCannotAuthorizeSystemSeeking() async {
        let controls = RecordingSystemMediaControls()
        let router = RecordingRemoteCommandRouter()
        let engine = DulcetAVPlayerEngine(
            clock: ManualAVPlayerEngineClock(), usesAVFoundationMediaStack: false,
            systemMediaControls: controls, remoteCommandRouter: router
        )
        let item = plan()
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: item))
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        #expect(controls.publications.last?.seekability != .seekable)
        #expect(!controls.send(.seek(sessionID: item.playbackSessionID, position: 12)))
        #expect(router.commands.isEmpty)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test @MainActor
    func aMainThreadRemoteCommandCallsTheCoreRouterOutsideTheEngineQueue() async {
        let controls = RecordingSystemMediaControls()
        let queue = DispatchQueue(label: "dulcet.tests.remote-reentry")
        let router = ReentrantRemoteCommandRouter(queue: queue)
        let engine = DulcetAVPlayerEngine(
            clock: ManualAVPlayerEngineClock(), usesAVFoundationMediaStack: false,
            systemMediaControls: controls, remoteCommandRouter: router, queue: queue
        )
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        #expect(controls.send(.pause(sessionID: .init("session"))),
                "a main-thread command must reach the main-thread core router without a queue inversion")
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    #if !os(macOS)
    @Test
    func manuallyReportedReadinessPublishesSeekabilityWithoutAVFoundationTiming() async {
        let clock = ManualAVPlayerEngineClock()
        let engine = DulcetAVPlayerEngine(clock: clock, usesAVFoundationMediaStack: false, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }

        let outcome = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        #expect(outcome == .accepted(commandID: .init("prepare")))
        #expect(!events.containsReady)
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        #expect(events.containsReady(seekability: .seekable))

        _ = await execute(engine, .release(commandID: .init("release")))
    }
    #endif

    @Test
    func slowWaitDiagnosticReportsResponsiveEngineQueue() async {
        let queue = DispatchQueue(label: "com.legitimateapps.dulcet.tests.queue-responsive")
        let engine = DulcetAVPlayerEngine(
            clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: false,
            systemMediaControls: RecordingSystemMediaControls(),
            queue: queue
        )
        let clock = ContinuousClock()
        let started = clock.now
        try? await Task.sleep(for: .milliseconds(50))
        let waited = durationSeconds(started.duration(to: clock.now))
        let waitBudget: TimeInterval = 0.025

        let diagnostic = await waitFailureDiagnostic(
            "condition remained false",
            engine: engine,
            waitBudget: waitBudget,
            waited: waited,
            queueProbeTimeout: 5
        )

        #expect(waited >= waitBudget)
        #expect(diagnostic.contains("waited_seconds="))
        #expect(diagnostic.contains("engine queue responsive; turnaround_seconds="))
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func blockedWaitDiagnosticReportsUnresponsiveEngineQueue() async {
        let queue = DispatchQueue(label: "com.legitimateapps.dulcet.tests.queue-blocked")
        let engine = DulcetAVPlayerEngine(
            clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: false,
            systemMediaControls: RecordingSystemMediaControls(),
            queue: queue
        )
        let unblockQueue = DispatchSemaphore(value: 0)
        await withCheckedContinuation { blockerStarted in
            queue.async {
                blockerStarted.resume()
                unblockQueue.wait()
            }
        }

        let diagnostic = await waitFailureDiagnostic(
            "condition remained false",
            engine: engine,
            waitBudget: 0.05,
            waited: 0.05,
            queueProbeTimeout: 0.05
        )

        #expect(diagnostic.contains("engine queue not responsive; probe_wait_seconds="))
        unblockQueue.signal()
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func waitFailureDiagnosticsDistinguishProductFailuresFromCoreAudioHostOverload() {
        let responsive = classifiedWaitFailureDiagnostic(
            "interruption begin was not emitted",
            waitBudget: 20,
            waited: 20.025,
            queueProbeTimeout: 1,
            liveness: .responsive(turnaroundSeconds: 0.012)
        )
        let overloaded = classifiedWaitFailureDiagnostic(
            "interruption begin was not emitted",
            waitBudget: 20,
            waited: 20.025,
            queueProbeTimeout: 1,
            liveness: .notResponsive(waitedSeconds: 1.056)
        )

        #expect(responsive != overloaded)
        #expect(responsive.contains("failure_classification=DULCET_EXPECTATION_NOT_EMITTED"))
        #expect(responsive.contains("expected condition was not emitted despite a responsive engine queue"))
        #expect(!responsive.contains("DULCET_COREAUDIO_HOST_OVERLOAD"))
        #expect(overloaded.contains("failure_classification=DULCET_COREAUDIO_HOST_OVERLOAD"))
        #expect(overloaded.contains("cause=CoreAudio/host overload"))
        #expect(overloaded.contains("probe_timeout_seconds=1.000"))
        #expect(overloaded.contains("engine queue not responsive; probe_wait_seconds=1.056"))
        #expect(overloaded.contains("HALC_ProxyIOContext::IOWorkLoop: skipping cycle due to overload"))
    }

    @Test
    func blockedMediaSamplingDoesNotBlockReadyOrSeekableNowPlaying() async throws {
        let clock = BlockingSampleAVPlayerEngineClock()
        let mediaControls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            systemMediaControls: mediaControls
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }

        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        _ = await execute(engine, .play(commandID: .init("play")))
        let sampling = Task.detached { clock.fireSampler() }
        let samplingStarted = await Task.detached { clock.waitUntilSampleStarts() }.value
        #expect(samplingStarted, "the negative-control media sample did not start")

        let readiness = Task.detached {
            engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        }
        try await waitUntil(
            "readiness was never published while a media sample was blocked",
            engine: engine
        ) {
            events.containsReady(seekability: .seekable)
        }
        // Readiness above already proves the engine queue serviced work while the sample was
        // blocked, so this probe only has to distinguish "queue is blocked" from "queue is slow".
        // The blocked sample is held until `clock.unblockSample()` BELOW this assertion, so a queue
        // genuinely blocked by it stays blocked for the whole probe no matter how long the probe
        // waits -- a longer timeout therefore cannot turn a real block into a pass, and only stops
        // a loaded runner from reporting a responsive queue as a blocked one.
        let liveness = await engine.probeQueueLivenessForTesting(timeout: blockedQueueProbeTimeout)

        #expect(events.containsReady(seekability: .seekable))
        #expect(mediaControls.publications.last?.seekability == .seekable)
        if case .responsive = liveness {
            // Expected: media sampling is isolated from the serialized engine state machine.
        } else {
            #expect(Bool(false), "a blocked media sample also blocked the engine queue")
        }

        clock.unblockSample()
        _ = await sampling.value
        await readiness.value
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func delayedMediaSampleCannotCrossAnAttemptReplacement() async {
        let clock = BlockingSampleAVPlayerEngineClock(mediaPosition: 0.5)
        let engine = DulcetAVPlayerEngine(clock: clock, usesAVFoundationMediaStack: false, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let original = plan(session: "session", attempt: "original")
        let replacement = plan(session: "session", attempt: "replacement")

        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: original))
        _ = await execute(engine, .play(commandID: .init("play")))
        let delayedSample = Task.detached { clock.fireSampler() }
        let samplingStarted = await Task.detached { clock.waitUntilSampleStarts() }.value
        #expect(samplingStarted, "the delayed original-attempt sample did not start")

        _ = await execute(
            engine,
            .replaceCurrent(commandID: .init("replace"), plan: replacement)
        )
        _ = await execute(engine, .play(commandID: .init("replacement-play")))
        clock.unblockSample()
        _ = await delayedSample.value
        #expect(events.progressBeganAttemptIDs.isEmpty)

        #expect(clock.fireSampler(), "the replacement-attempt positive-control sample did not fire")
        #expect(events.progressBeganAttemptIDs == [replacement.attemptID])
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func progressBeginsOnlyAfterMediaTimeAdvancesAndUsesMonotonicSamples() async throws {
        #if os(macOS)
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        #else
        let startWallClock = Date(timeIntervalSince1970: 1_788_000_000)
        let clock = ManualAVPlayerEngineClock(wallClockNow: startWallClock)
        let engine = DulcetAVPlayerEngine(clock: clock, usesAVFoundationMediaStack: false, systemMediaControls: RecordingSystemMediaControls())
        #endif
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 3)))

        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))
        #if os(macOS)
        try await waitUntil(
            "AVPlayer did not become ready",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) { events.containsReady(seekability: .seekable) }
        #else
        engine.reportCurrentItemReadyForTesting(duration: 3, seekability: .seekable)
        #expect(events.containsReady(seekability: .seekable))
        #endif
        #expect(!events.containsProgressBegan)

        _ = await execute(engine, .play(commandID: .init("play")))
        #if os(macOS)
        try await waitUntil(
            "the monotonic sampler did not observe advancing media time",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            events.positionSamples.count >= 2
        }
        #else
        clock.tick(
            isPlaying: true,
            mediaPosition: 0,
            monotonicUptimeNanoseconds: 1_000_000_000
        )
        #expect(!events.containsProgressBegan)
        clock.tick(
            isPlaying: true,
            mediaPosition: 0.5,
            monotonicUptimeNanoseconds: 1_500_000_000
        )
        clock.tick(
            isPlaying: true,
            mediaPosition: 1,
            monotonicUptimeNanoseconds: 2_000_000_000
        )
        #expect(events.positionSamples.map(\.monotonic.uptimeNanoseconds) == [
            1_500_000_000,
            2_000_000_000,
        ])
        #expect(events.progressStartWallClock == startWallClock)
        #endif

        let snapshot = events.snapshot
        let progressIndex = try #require(snapshot.firstIndex { event in
            if case .playbackProgressBegan = event { true } else { false }
        })
        let firstPositionIndex = try #require(snapshot.firstIndex { event in
            if case .positionChanged = event { true } else { false }
        })
        #expect(progressIndex < firstPositionIndex)
        let samples = events.positionSamples
        #expect(samples.allSatisfy { $0.position > 0 })
        #expect(zip(samples, samples.dropFirst()).allSatisfy {
            $0.position < $1.position && $0.monotonic < $1.monotonic
        })
        #expect(zip(samples, samples.dropFirst()).allSatisfy {
            Double($1.monotonic.uptimeNanoseconds - $0.monotonic.uptimeNanoseconds) / 1_000_000_000
                <= DulcetAVPlayerEngine.cadenceMaximum
        })

        _ = await execute(engine, .release(commandID: .init("release")))
    }

    #if os(macOS)
    @Test
    func loopbackHTTPServerMatchesNavidromeRangeSemantics() async throws {
        let audio = try navidromeReferenceMP3Fixture()
        #expect(audio.count > 7_000_000)
        let server = try LoopbackRangeHTTPServer(audio: audio)
        defer { server.stop() }

        let twoByteProbe = try await loopbackResponse(from: server.url, range: "bytes=0-1")
        #expect(twoByteProbe.response.statusCode == 206)
        #expect(twoByteProbe.data.count == 2)
        #expect(twoByteProbe.response.value(forHTTPHeaderField: "Content-Length") == "2")
        #expect(
            twoByteProbe.response.value(forHTTPHeaderField: "Content-Range") ==
                "bytes 0-1/\(audio.count)"
        )
        #expect(twoByteProbe.response.value(forHTTPHeaderField: "Accept-Ranges") == "bytes")
        #expect(twoByteProbe.response.value(forHTTPHeaderField: "Content-Type") == "audio/mpeg")

        let firstKilobyte = try await loopbackResponse(from: server.url, range: "bytes=0-1023")
        #expect(firstKilobyte.response.statusCode == 206)
        #expect(firstKilobyte.data.count == 1_024)
        #expect(firstKilobyte.response.value(forHTTPHeaderField: "Content-Length") == "1024")
        #expect(
            firstKilobyte.response.value(forHTTPHeaderField: "Content-Range") ==
                "bytes 0-1023/\(audio.count)"
        )
        #expect(firstKilobyte.response.value(forHTTPHeaderField: "Accept-Ranges") == "bytes")

        let complete = try await loopbackResponse(from: server.url, range: nil)
        #expect(complete.response.statusCode == 200)
        #expect(complete.data.count == audio.count)
        #expect(
            complete.response.value(forHTTPHeaderField: "Content-Length") == String(audio.count)
        )
        #expect(complete.response.value(forHTTPHeaderField: "Content-Range") == nil)
        #expect(complete.response.value(forHTTPHeaderField: "Accept-Ranges") == "bytes")
    }

    @Test
    func loopbackHTTPRangeStreamBecomesReadyAndProgresses() async throws {
        let server = try LoopbackRangeHTTPServer(audio: navidromeReferenceMP3Fixture())
        defer { server.stop() }
        let resource = LoopbackHTTPPlaybackResource(url: server.url)
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }

        let playbackPlan = plan(resource: resource, expectedContainer: .mp3)
        let prepare = await execute(
            engine,
            .prepare(commandID: .init("loopback-prepare"), plan: playbackPlan)
        )
        #expect(prepare == .accepted(commandID: .init("loopback-prepare")))
        let play = await execute(engine, .play(commandID: .init("loopback-play")))
        #expect(play == .accepted(commandID: .init("loopback-play")))

        try await waitUntil(
            "AVPlayer did not become ready through loopback HTTP range loading",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            events.containsReady(seekability: .seekable)
        }
        try await waitUntil(
            "loopback HTTP playback never advanced media time",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            events.containsProgressBegan
        }
        #expect(server.requests.count > 0)
        #expect(server.requests.allSatisfy { $0.rangeHeader != nil })
        #expect(server.requests.first?.rangeHeader == "bytes=0-262143")

        _ = await execute(engine, .release(commandID: .init("loopback-release")))
    }

    /// Nothing may be said about an attempt after its failure. The core reads a `Paused` that
    /// follows `FailedAfterPartial` as the failed attempt pausing, which takes it out of Failed;
    /// Try Again and Play then have nothing to retry. On the real stack the player's
    /// time-control status goes on changing after the item fails, and its observer fires later,
    /// on its own schedule -- so this waits for KVO to deliver rather than reading synchronously.
    @Test
    func noEventFollowsTheFailureOfThePlayingItemOnTheRealStack() async throws {
        let engine = DulcetAVPlayerEngine(
            player: AVQueuePlayer(),
            systemMediaControls: RecordingSystemMediaControls()
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 20)))
        _ = await execute(engine, .prepare(commandID: .init("fail-prepare"), plan: playbackPlan))
        _ = await execute(engine, .play(commandID: .init("fail-play")))
        try await waitUntil(
            "the real player never advanced media time",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            events.containsProgressBegan
        }

        engine.reportCurrentItemFailedForTesting(.transport)
        let afterFailure = try #require(events.snapshot.lastIndex { event in
            if case .failedAfterPartial = event { true } else { false }
        }, "the failure state must be reached, or the rest proves nothing")
        // Long enough for the player's rate and time-control changes to be observed and for the
        // engine queue to run what they enqueued.
        try await Task.sleep(for: .seconds(2))
        _ = await engine.probeQueueLivenessForTesting(timeout: 5)
        let trailing = Array(events.snapshot.dropFirst(afterFailure + 1))
        #expect(trailing.isEmpty, "events after the failure: \(trailing)")
        _ = await execute(engine, .release(commandID: .init("fail-release")))
    }
    #endif

    @Test
    func hlsIsRejectedWithoutTouchingThePlaybackResource() async {
        let resource = InMemoryPlaybackResource(data: makePCMWave(duration: 1))
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let hlsPlan = plan(resource: resource, deliveryProtocol: .hls)

        let outcome = await execute(engine, .prepare(commandID: .init("hls"), plan: hlsPlan))

        #expect(outcome == .rejected(commandID: .init("hls"), reason: .unsupported))
        #expect(resource.requests.isEmpty)
        #expect(events.snapshot == [
            .failedBeforeStart(attemptID: hlsPlan.attemptID, error: .unsupportedPlan),
        ])
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// The gapless boundary must keep the music "requested". The sampler samples only a context
    /// whose play was requested, so an incoming item that did not inherit the request would play
    /// audibly and never report PlaybackProgressBegan -- and so never be scrobbled.
    ///
    /// The boundary is real: a real `AVQueuePlayer` holds both items and changes its current item,
    /// and the engine's own observation of that change makes the advance. What this test does not
    /// wait for is media time or AVPlayerItem decoder readiness. The exact incoming asset is
    /// explicitly loaded and required to be playable ten-minute PCM before the advance; decoder
    /// preparation has no role in the supplied-sample policy below. Every sample comes from the
    /// supplied clock, and a recording audio session prevents interruptions withdrawing the request.
    /// Waiting for real media time instead made this test measure the simulator's audio clock: on
    /// hosted iPhone simulators a 1 s item did not end within 60 s, and a 2 s preloaded item went
    /// 60 s without PlaybackProgressBegan, in each case with the engine queue still responsive.
    /// Progress is defined as media time advancing, so where media time does not advance the engine
    /// must report none. The real-media form runs on the macOS host below.
    @Test
    func aPreloadedAdvanceInheritsThePlayRequestAndReportsItsOwnProgress() async throws {
        let boundary = try await PreloadBoundary.start()
        defer { boundary.engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let (engine, clock, events, first, next) =
            (boundary.engine, boundary.clock, boundary.events, boundary.first, boundary.next)

        try await boundary.advance()

        // Below the outgoing item's last position, as an incoming item's first sample is: only the
        // incoming context can report it, because credited to the outgoing one it does not advance.
        // The supplied sample is the whole transport state the sampler reads; it does not consult
        // the real player's media position.
        clock.tick(isPlaying: true, mediaPosition: 0.25, monotonicUptimeNanoseconds: 1_500_000_000)
        #expect(events.progressBeganAttemptIDs == [first.attemptID, next.attemptID])

        let snapshot = events.snapshot
        let ended = try #require(snapshot.firstIndex {
            if case let .endedNaturally(attemptID, _) = $0 { attemptID == first.attemptID } else { false }
        })
        let advanced = try #require(snapshot.firstIndex(of: .advancedToPreloaded(
            oldAttemptID: first.attemptID,
            newAttemptID: next.attemptID
        )))
        let incomingProgress = try #require(snapshot.firstIndex {
            if case let .playbackProgressBegan(attemptID, _, _) = $0 { attemptID == next.attemptID } else { false }
        })
        #expect(ended < advanced, "the outgoing session ends before the boundary")
        #expect(advanced < incomingProgress)
        #expect(!snapshot.contains { if case .skipped = $0 { true } else { false } },
                "a gapless advance is not a stop")
        try boundary.verifyBoundaryAfterSamples()
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// The incoming item inherits the request; it is not granted one. An engine that marked every
    /// advanced-into item as requested would pass the test above, and would start reporting
    /// progress for music the listener had paused.
    @Test
    func aPreloadedAdvanceWhilePausedInheritsNoPlayRequest() async throws {
        let boundary = try await PreloadBoundary.start()
        defer { boundary.engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let (engine, clock, events, first, next) =
            (boundary.engine, boundary.clock, boundary.events, boundary.first, boundary.next)
        #expect(await execute(engine, .pause(commandID: .init("pause")))
            == .completed(commandID: .init("pause"), result: .withoutData))

        try await boundary.advance()

        clock.tick(isPlaying: true, mediaPosition: 0.25, monotonicUptimeNanoseconds: 1_500_000_000)
        #expect(events.progressBeganAttemptIDs == [first.attemptID],
                "an item advanced into while paused was sampled as if play had been requested")

        // Positive control: the same sample path reaches the incoming item once play IS requested,
        // so the silence above was the missing request and not an instrument that cannot reach it.
        #expect(await execute(engine, .play(commandID: .init("resume"))) == .accepted(commandID: .init("resume")))
        clock.tick(isPlaying: true, mediaPosition: 0.5, monotonicUptimeNanoseconds: 2_000_000_000)
        #expect(events.progressBeganAttemptIDs == [first.attemptID, next.attemptID])
        try boundary.verifyBoundaryAfterSamples()
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    #if os(macOS)
    /// Next onto the song that is open, from the queue's own player, which calls it ready only shortly
    /// before its turn, and from a player of its own: it plays with what it has read, and the one before it
    /// was skipped, not heard to its end.
    @Test(arguments: [false, true])
    func theOpenSongTakesOverAsASkip(hasOwnPlayer: Bool) async throws {
        let boundary = try await PreloadBoundary.start()
        let (engine, clock, events, first, next) =
            (boundary.engine, boundary.clock, boundary.events, boundary.first, boundary.next)
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        if hasOwnPlayer {
            _ = await execute(engine, .setCrossfade(commandID: .init("fade"), attemptID: first.attemptID, duration: 2))
        }
        try await waitUntil("the prepared song never opened", engine: engine) { engine.holdsOpenPreload(next.attemptID) }
        #expect(!engine.holdsOpenPreload(first.attemptID))
        #expect((engine.preparedCrossfadeStateForTesting() != nil) == hasOwnPlayer)
        clock.tick(isPlaying: true, mediaPosition: 30, monotonicUptimeNanoseconds: 1_250_000_000)
        let before = events.snapshot.count, id = DulcetPlaybackCommandID("next")
        #expect(await execute(engine, .takeOverPreloaded(commandID: id, attemptID: next.attemptID))
            == .completed(commandID: id, result: .withoutData))
        clock.tick(isPlaying: true, mediaPosition: 0.25, monotonicUptimeNanoseconds: 1_500_000_000)
        // The player's own notice of the change comes later, and a second Next may have been on its way.
        #expect(await execute(engine, .takeOverPreloaded(commandID: id, attemptID: next.attemptID)) == .accepted(commandID: id))
        try await Task.sleep(for: .milliseconds(300))
        let after = Array(events.snapshot.dropFirst(before))
        let skipped = try #require(after.firstIndex(of: .skipped(attemptID: first.attemptID, position: 30, reason: .user)))
        #expect(after[skipped + 1] == .advancedToPreloaded(oldAttemptID: first.attemptID, newAttemptID: next.attemptID))
        #expect(after.count { if case .advancedToPreloaded = $0 { true } else { false } } == 1)
        #expect(after.count { if case .skipped = $0 { true } else { false } } == 1)
        #expect(!after.contains { if case .endedNaturally = $0 { true } else { false } })
        #expect(events.progressBeganAttemptIDs == [first.attemptID, next.attemptID])
        #expect(!engine.holdsOpenPreload(next.attemptID), "it is the current one now")
    }

    /// The same in real time, over a server: nothing of the song is asked for twice, and the system shows
    /// it before the player calls it ready.
    @Test
    func theOpenSongIsHeardWithoutBeingReadAgain() async throws {
        let player = AVQueuePlayer(), controls = RecordingSystemMediaControls(), events = PlaybackEventRecorder()
        player.isMuted = true
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: controls)
        engine.setEventListener { events.append($0) }
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let link = PieceLink(wait: 0.5, bytesPerSecond: 4_000_000)
        let songs = [PieceSong(link, waitsFrom: .max), PieceSong(link, waitsFrom: .max)]
        let plans = ["a", "b"].enumerated().map { plan(resource: songs[$0].resource, expectedContainer: .mp3, session: $1, attempt: $1, title: $1) }
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plans[0]))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("the first song did not play", engine: engine) { events.containsProgressBegan }
        _ = await execute(engine, .preloadNext(commandID: .init("preload"), plan: plans[1]))
        try await waitUntil("the second did not open", engine: engine) { engine.holdsOpenPreload(plans[1].attemptID) }
        let id = DulcetPlaybackCommandID("next")
        #expect(await execute(engine, .takeOverPreloaded(commandID: id, attemptID: plans[1].attemptID))
            == .completed(commandID: id, result: .withoutData))
        #expect(controls.publications.last?.metadata.title == "b" && controls.publications.last?.isPlaying == true)
        try await waitUntil("the second song did not play", engine: engine) { events.progressBeganAttemptIDs.contains(plans[1].attemptID) }
        #expect(songs[1].ranges.filter { $0.start == 0 }.count == 1, "\(songs[1].ranges)")
        #expect(events.snapshot.count { if case .ready(plans[1].attemptID, _, _) = $0 { true } else { false } } == 1)
    }

    /// With the equalizer on, the prepared song's start is set for the natural end up to 0.8 s before it.
    /// Next in that window starts it at once.
    @Test
    func nextJustBeforeTheEndDoesNotWaitForIt() async throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".flac")
        defer { try? FileManager.default.removeItem(at: url) }
        try writeVariableFLAC(url)
        let events = PlaybackEventRecorder(), player = AVQueuePlayer()
        player.isMuted = true
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        engine.setEventListener { events.append($0) }
        engine.selectEQ("Dance")
        let first = plan(resource: InMemoryPlaybackResource(data: try Data(contentsOf: url)), expectedContainer: .flac)
        let next = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 5)), session: "next", attempt: "next")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        try await waitUntil("ready", engine: engine) { events.containsReady(seekability: .seekable) }
        _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
        try await waitUntil("preroll", engine: engine) { engine.preparedCrossfadeStateForTesting()?.isReady == true }
        _ = await execute(engine, .seek(commandID: .init("jump"), position: 34))
        _ = await execute(engine, .play(commandID: .init("play")))
        // 36 s long. A scheduled start shows as a rate before the time moves.
        try await waitUntil("the start was never set", engine: engine) { engine.preparedCrossfadeStateForTesting()?.rate ?? 0 > 0 }
        let left = 36 - player.currentTime().seconds
        try #require(left > 0.4, "too late to tell")
        let id = DulcetPlaybackCommandID("now"), pressed = Date()
        #expect(await execute(engine, .takeOverPreloaded(commandID: id, attemptID: next.attemptID))
            == .completed(commandID: id, result: .withoutData))
        while (engine.decoderItemsForTesting().first?.currentTime().seconds ?? 0) < 0.02 { try await Task.sleep(for: .milliseconds(5)) }
        #expect(Date().timeIntervalSince(pressed) < left - 0.2, "\(left) s before the end")
        try await waitUntil("the next song was not heard", engine: engine) { events.progressBeganAttemptIDs.contains(next.attemptID) }
    }

    /// DJ mode. A song that came in through a change plays from a file whose time isn't the song's, and it still has
    /// to leave where the next change begins: here 3 s into that file, which is 4 s into the song.
    @Test
    func aSongThatCameInThroughAChangeLeavesWhereTheNextOneBegins() async throws {
        let events = PlaybackEventRecorder(), player = AVQueuePlayer()
        player.isMuted = true
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        engine.setEventListener { events.append($0) }
        let wave = makePCMWave(duration: 9)
        let first = plan(resource: InMemoryPlaybackResource(data: wave))
        func song(_ name: String, comesIn entrance: DulcetPlaybackEntrance) -> DulcetPlaybackPlan {
            var song = plan(resource: InMemoryPlaybackResource(data: wave), session: name, attempt: name)
            song.entrance = entrance
            return song
        }
        let second = song("second", comesIn: .init(after: first.playbackSessionID, exitAt: 2, offset: 1, takesOver: 0.3))
        let third = song("third", comesIn: .init(after: second.playbackSessionID, exitAt: 4, offset: 0, takesOver: 0.3))
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .preloadNext(commandID: .init("second"), plan: second))
        try await waitUntil("preroll", engine: engine) { engine.preparedCrossfadeStateForTesting()?.isReady == true }
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("the second song did not take over", engine: engine) {
            events.containsAdvance(old: first.attemptID, new: second.attemptID)
        }
        let tookOver = ContinuousClock.now
        _ = await execute(engine, .preloadNext(commandID: .init("third"), plan: third))
        try await waitUntil("the third song did not take over", engine: engine) {
            events.containsAdvance(old: second.attemptID, new: third.attemptID)
        }
        let between = tookOver.duration(to: .now)
        #expect(between > .milliseconds(2_400) && between < .milliseconds(3_600), "\(between)")
    }

    /// A refusal changes nothing: the owner opens the entry afresh.
    @Test(arguments: ["not open", "another song", "paused"])
    func aSongThatCannotTakeOverIsRefused(why: String) async throws {
        let engine = DulcetAVPlayerEngine(player: AVQueuePlayer(), systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let media = makePCMWave(duration: 60)
        let first = plan(resource: InMemoryPlaybackResource(data: media), session: "a", attempt: "a")
        let next = why == "not open" ? plan(resource: SuspendedPlaybackResource(), session: "b", attempt: "b")
            : plan(resource: InMemoryPlaybackResource(data: media), session: "b", attempt: "b")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .play(commandID: .init("play")))
        _ = await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
        if why == "not open" { #expect(!engine.holdsOpenPreload(next.attemptID)) }
        else { try await waitUntil("the song never opened", engine: engine) { engine.holdsOpenPreload(next.attemptID) } }
        if why == "paused" { _ = await execute(engine, .pause(commandID: .init("pause"))) }
        let id = DulcetPlaybackCommandID("next")
        #expect(await execute(engine, .takeOverPreloaded(commandID: id,
            attemptID: why == "another song" ? .init("c") : next.attemptID)) == .rejected(commandID: id, reason: .invalidState))
        #expect(!events.snapshot.contains {
            switch $0 { case .skipped, .advancedToPreloaded: true; default: false }
        })
        // Still held, so it can be let go of as ever.
        #expect(await execute(engine, .discardPreloaded(commandID: id, attemptID: next.attemptID))
            == .completed(commandID: id, result: .withoutData))
    }

    /// The same boundary end to end on real media time: a natural end, the player's own advance,
    /// and the system clock's sampler reading the incoming item. It runs on the macOS host only.
    /// On hosted iPhone simulators these same waits ran out at 60 s with the engine queue
    /// responsive, twice alongside logged audio IO overload -- consistent with a stalled audio
    /// clock, though no run there reported the player's own media time. The tvOS simulator is left
    /// out too: its clean record (0 of 24) is what the iPhone rate (3 of 57) produces about a
    /// quarter of the time, so it does not show tvOS is different. The engine source itself has no
    /// platform conditionals.
    /// On failure the player's own media state is reported, so a clock that never moved and an
    /// engine that ignored one that did cannot be mistaken for each other.
    @Test
    func aNaturalEndIntoThePreloadReportsTheIncomingProgressFromRealMediaTime() async throws {
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let first = plan(
            resource: InMemoryPlaybackResource(data: makePCMWave(duration: 1)),
            session: "gapless-a",
            attempt: "gapless-attempt-a"
        )
        let next = plan(
            resource: InMemoryPlaybackResource(data: makePCMWave(duration: 2)),
            session: "gapless-b",
            attempt: "gapless-attempt-b"
        )

        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .play(commandID: .init("play")))
        #expect(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
            == .accepted(commandID: .init("preload")))
        let queued = player.items()
        try #require(queued.count == 2, "the real player must hold the current and the preloaded item")
        let mediaState = PlayerMediaState(player: player, first: queued[0], next: queued[1])

        try await waitUntil(
            "the first item never reached its natural end and advanced",
            engine: engine,
            timeout: realAVFoundationProgressTimeout,
            mediaState: { mediaState.describe() }
        ) {
            mediaState.observe()
            return events.containsAdvance(old: first.attemptID, new: next.attemptID)
        }
        try await waitUntil(
            "the preloaded item played but never reported progress",
            engine: engine,
            timeout: realAVFoundationProgressTimeout,
            mediaState: { mediaState.describe() }
        ) {
            mediaState.observe()
            return events.progressBeganAttemptIDs.contains(next.attemptID)
        }
        let snapshot = events.snapshot
        let ended = try #require(snapshot.firstIndex {
            if case let .endedNaturally(attemptID, _) = $0 { attemptID == first.attemptID } else { false }
        })
        let advanced = try #require(snapshot.firstIndex(of: .advancedToPreloaded(
            oldAttemptID: first.attemptID,
            newAttemptID: next.attemptID
        )))
        #expect(ended < advanced, "the outgoing session ends before the boundary")
        #expect(!snapshot.contains { if case .skipped = $0 { true } else { false } },
                "a gapless advance is not a stop")
        _ = await execute(engine, .release(commandID: .init("release")))
    }
    #endif

    @Test
    func removingThePreloadJustAfterItAdvancedStopsThatSong() async throws {
        let boundary = try await PreloadBoundary.start()
        let engine = boundary.engine
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        try await boundary.advance()
        let id = DulcetPlaybackCommandID("discard")
        #expect(await execute(engine, .discardPreloaded(commandID: id, attemptID: boundary.next.attemptID))
            == .completed(commandID: id, result: .withoutData))
        #expect(engine.currentItemIdentityForTesting() == nil)
        #expect(boundary.player.items().isEmpty)
    }

    @Test
    func aDiscardedPreloadIsNotAdvancedIntoAndCannotBeDiscardedTwice() async throws {
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let first = plan(
            resource: InMemoryPlaybackResource(data: makePCMWave(duration: 1)),
            session: "discard-a",
            attempt: "discard-attempt-a"
        )
        let next = plan(session: "discard-b", attempt: "discard-attempt-b")

        #expect(await execute(engine, .discardPreloaded(
            commandID: .init("discard-none"),
            attemptID: next.attemptID
        )) == .rejected(commandID: .init("discard-none"), reason: .invalidState))
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        _ = await execute(engine, .play(commandID: .init("play")))
        _ = await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
        #expect(player.items().count == 2)
        let mediaState = PlayerMediaState(player: player, first: try #require(player.items().first), next: nil)

        #expect(await execute(engine, .discardPreloaded(
            commandID: .init("discard"),
            attemptID: next.attemptID
        )) == .completed(commandID: .init("discard"), result: .withoutData))
        #expect(player.items().count == 1)
        #expect(await execute(engine, .discardPreloaded(
            commandID: .init("discard-again"),
            attemptID: next.attemptID
        )) == .rejected(commandID: .init("discard-again"), reason: .invalidState))

        // This wait still depends on real media time on every destination, so if it runs out the
        // report says whether the player's own clock moved.
        try await waitUntil(
            "the first item never ended",
            engine: engine,
            timeout: realAVFoundationProgressTimeout,
            mediaState: { mediaState.describe() }
        ) {
            mediaState.observe()
            return events.snapshot.contains {
                if case let .endedNaturally(attemptID, _) = $0 { attemptID == first.attemptID } else { false }
            }
        }
        #expect(!events.snapshot.contains {
            if case .advancedToPreloaded = $0 { true } else { false }
        })
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func nowPlayingArtworkIsPublishedForTheCurrentSessionOnlyAndCarriedAcrossTransportUpdates()
        async throws {
        let mediaControls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(systemMediaControls: mediaControls)
        let current = plan(session: "artwork-session", attempt: "artwork-attempt")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: current))
        try await waitUntil(
            "Ready did not publish now playing",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            mediaControls.publications.last?.seekability == .seekable
        }
        #expect(mediaControls.publications.last?.artworkImageData == nil)

        let image = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01])
        let published = mediaControls.publications.count
        engine.setNowPlayingArtwork(Data([0x00]), for: .init("some-other-session"))
        #expect(mediaControls.publications.count == published)
        #expect(!engine.holdsArtworkForTesting(.init("some-other-session")),
                "artwork for a session that is neither current nor preloaded is dropped")

        engine.setNowPlayingArtwork(image, for: current.playbackSessionID)
        // The write is enqueued rather than performed on the caller, so it lands when the engine
        // queue reaches it. Nothing between here and there touches the queue, so the wait observes
        // the publication this call caused, not one from other engine work.
        try await waitUntil("the artwork write never published", engine: engine, timeout: 5) {
            mediaControls.publications.count == published + 1
        }
        #expect(mediaControls.publications.last?.artworkImageData == image)
        #expect(mediaControls.publications.last?.metadata.title == current.metadata.title)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// A stall keeps the entry "playing" -- the pause button stays -- but the system must stop
    /// extrapolating elapsed time, or the lock-screen scrubber runs ahead of the audio.
    @Test
    func aStallKeepsTheSystemEntryPlayingAtRateZeroUntilPlaybackResumes() async throws {
        let mediaControls = RecordingSystemMediaControls()
        let clock = ManualAVPlayerEngineClock()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: RecordingAudioSession(),
            systemMediaControls: mediaControls
        )
        let current = plan(session: "stall-session", attempt: "stall-attempt")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: current))
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        // A stall mid-track: the audio has been heard.
        clock.tick(isPlaying: true, mediaPosition: 1, monotonicUptimeNanoseconds: 1_000_000_000)
        let before = mediaControls.transports.count

        engine.reportCurrentItemStalledForTesting()

        let stalled = try #require(mediaControls.transports.dropFirst(before).last)
        #expect(stalled.0 == current.playbackSessionID)
        #expect(stalled.3, "still playing to the listener")
        #expect(stalled.2 == 0, "but the system must not extrapolate while stalled")
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// The system counts the elapsed time up by itself at the published rate. Before the first
    /// progress nothing is heard, so every write says the song is playing and none lets it count.
    @Test
    func theElapsedTimeStandsUntilTheFirstProgress() async throws {
        let mediaControls = RecordingSystemMediaControls()
        let clock = ManualAVPlayerEngineClock()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: RecordingAudioSession(),
            systemMediaControls: mediaControls
        )
        let current = plan(session: "opening-session", attempt: "opening-attempt")
        _ = await execute(engine, .handOver(commandID: .init("start"), plan: current, playing: true))
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        engine.reportCurrentItemStalledForTesting()

        #expect(mediaControls.publications.count > 1 && !mediaControls.transports.isEmpty)
        #expect(mediaControls.publications.allSatisfy { $0.isPlaying && $0.rate == 0 && $0.position == 0 })
        #expect(mediaControls.transports.allSatisfy { $0.3 && $0.2 == 0 && $0.1 == 0 })

        // The first sample that moved starts the count, from where the song is.
        let next = plan(session: "next-session", attempt: "next-attempt")
        _ = await execute(engine, .handOver(commandID: .init("next"), plan: next, playing: true))
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        #expect(mediaControls.publications.last?.rate == 0)
        clock.tick(isPlaying: true, mediaPosition: 0.4, monotonicUptimeNanoseconds: 1_000_000_000)
        let begun = try #require(mediaControls.transports.last)
        #expect(begun.0 == next.playbackSessionID && begun.1 == 0.4 && begun.2 == 1 && begun.3)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// `.handOver` itself, as a playing Next sends it: the outgoing attempt is skipped by the
    /// person, its entry is never written paused, and the new entry is published playing. A Pause
    /// before the new item is Ready must reach the system at once, and Ready must not undo it.
    @Test
    func aPlayingHandOverPublishesTheNewTrackPlayingAndAPauseBeforeReadyShowsPaused() async throws {
        let mediaControls = RecordingSystemMediaControls()
        let clock = ManualAVPlayerEngineClock()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: RecordingAudioSession(),
            systemMediaControls: mediaControls
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let outgoing = plan(session: "outgoing-session", attempt: "outgoing-attempt", title: "Outgoing")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: outgoing))
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 1, monotonicUptimeNanoseconds: 1_000_000_000)
        let transportsBefore = mediaControls.transports.count
        let publicationsBefore = mediaControls.publications.count
        let incoming = plan(session: "incoming-session", attempt: "incoming-attempt", title: "Incoming")

        let outcome = await execute(engine, .handOver(commandID: .init("skip"), plan: incoming, playing: true))

        #expect(outcome == .accepted(commandID: .init("skip")))
        #expect(events.snapshot.contains {
            if case let .skipped(attemptID, _, reason) = $0 { attemptID == outgoing.attemptID && reason == .user }
            else { false }
        }, "The outgoing attempt is skipped by the person, as after a stop")
        let pausedTransports = mediaControls.transports.dropFirst(transportsBefore).filter { !$0.3 || $0.2 <= 0 }
        #expect(pausedTransports.isEmpty, "The outgoing entry must never be written paused")
        let opened = Array(mediaControls.publications.dropFirst(publicationsBefore))
        #expect(opened.map(\.metadata.title) == ["Incoming"])
        #expect(opened.allSatisfy { $0.isPlaying && $0.rate == 0 }, "The new entry is published playing, its time standing")

        _ = await execute(engine, .pause(commandID: .init("pause")))
        let paused = try #require(mediaControls.publications.last)
        #expect(paused.metadata.title == "Incoming")
        #expect(!paused.isPlaying, "A Pause before Ready must show Paused at once")

        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        let ready = try #require(mediaControls.publications.last)
        #expect(!ready.isPlaying, "Ready must not show the paused skip as playing")
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// A skip whose owner already holds the new track's cover publishes it in the new entry's
    /// first publication, so the Lock Screen never shows a blank cover between songs. A late
    /// cover for the session that was skipped away from is dropped; one for the current session
    /// replaces the cover in a single publication.
    @Test
    func aHandOverPublishesTheCarriedCoverFirstAndOnlyTheCurrentSessionsLateCover() async throws {
        let mediaControls = RecordingSystemMediaControls()
        let clock = ManualAVPlayerEngineClock()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: RecordingAudioSession(),
            systemMediaControls: mediaControls
        )
        let outgoingCover = Data([0x01, 0x01])
        let incomingCover = Data([0x02, 0x02])
        let lateCover = Data([0x03, 0x03])
        let outgoing = plan(session: "outgoing-session", attempt: "outgoing-attempt", title: "Outgoing")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: outgoing))
        engine.setNowPlayingArtwork(outgoingCover, for: outgoing.playbackSessionID)
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 1, monotonicUptimeNanoseconds: 1_000_000_000)
        try #require(mediaControls.publications.last?.artworkImageData == outgoingCover)
        let publicationsBefore = mediaControls.publications.count
        var incoming = plan(session: "incoming-session", attempt: "incoming-attempt", title: "Incoming")
        incoming.artworkImageData = incomingCover

        _ = await execute(engine, .handOver(commandID: .init("skip"), plan: incoming, playing: true))

        let opened = Array(mediaControls.publications.dropFirst(publicationsBefore))
        #expect(opened.first?.metadata.title == "Incoming")
        #expect(opened.first?.artworkImageData == incomingCover,
                "the new entry's first publication carries the cover the owner already held")
        #expect(!opened.contains { $0.metadata.title == "Incoming" && $0.artworkImageData == outgoingCover },
                "the previous song's cover is never shown on the new entry")

        let afterSkip = mediaControls.publications.count
        engine.setNowPlayingArtwork(lateCover, for: outgoing.playbackSessionID)
        _ = await execute(engine, .setVolume(commandID: .init("barrier"), volume: 1))
        #expect(mediaControls.publications.count == afterSkip, "a stale session's cover publishes nothing")
        #expect(!engine.holdsArtworkForTesting(outgoing.playbackSessionID))

        engine.setNowPlayingArtwork(lateCover, for: incoming.playbackSessionID)
        _ = await execute(engine, .setVolume(commandID: .init("barrier-2"), volume: 1))
        let late = Array(mediaControls.publications.dropFirst(afterSkip))
        #expect(late.count == 1, "a late cover re-publishes the current entry once")
        #expect(late.first?.metadata.title == "Incoming")
        #expect(late.first?.artworkImageData == lateCover)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// A preloaded next track's carried cover is held for it, and shown when it takes over.
    @Test
    func aPreloadedPlanCarriesItsCoverIntoTheHandOff() async throws {
        let mediaControls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(
            clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: false,
            audioSession: RecordingAudioSession(),
            systemMediaControls: mediaControls
        )
        let current = plan(session: "current-session", attempt: "current-attempt", title: "Current")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: current))
        var next = plan(session: "next-session", attempt: "next-attempt", title: "Next")
        next.artworkImageData = Data([0x04])
        try #require(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next)) ==
            .accepted(commandID: .init("preload")))
        #expect(engine.holdsArtworkForTesting(next.playbackSessionID),
                "the preloaded track's carried cover is held for the hand-off")
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// A handed-over track that stops before Ready -- it fails, a call takes the audio, the
    /// output is lost -- must stop showing Playing at once: a failure brings no Ready, and the
    /// entry published playing would otherwise stay Playing at rate 1 with nothing sounding.
    @Test(arguments: ["failure", "interruption", "lostOutput"])
    func aHandOverThatStopsBeforeReadyStopsShowingPlaying(_ cause: String) async throws {
        let mediaControls = RecordingSystemMediaControls()
        let clock = ManualAVPlayerEngineClock()
        let audioSession = RecordingAudioSession()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: audioSession,
            systemMediaControls: mediaControls
        )
        let outgoing = plan(session: "outgoing-session", attempt: "outgoing-attempt", title: "Outgoing")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: outgoing))
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 1, monotonicUptimeNanoseconds: 1_000_000_000)
        let incoming = plan(session: "incoming-session", attempt: "incoming-attempt", title: "Incoming")
        _ = await execute(engine, .handOver(commandID: .init("skip"), plan: incoming, playing: true))
        try #require(mediaControls.publications.last?.isPlaying == true)

        switch cause {
        case "failure":
            engine.reportCurrentItemFailedForTesting(.transport)
        case "interruption":
            audioSession.publish(.interruptionBegan)
            _ = await engine.probeQueueLivenessForTesting()
        default:
            audioSession.publish(.routeChanged(old: .bluetooth, new: .builtIn, becomingNoisy: true))
            _ = await engine.probeQueueLivenessForTesting()
        }

        let stopped = try #require(mediaControls.publications.last)
        #expect(stopped.metadata.title == "Incoming")
        #expect(!stopped.isPlaying, "\(cause) before Ready left the system showing Playing")

        if cause == "interruption" {
            // The skip was playing when the call came, so it resumes by itself when the system
            // allows it, before or after Ready, and says so.
            audioSession.publish(.interruptionEnded(systemAllowsResume: true))
            _ = await engine.probeQueueLivenessForTesting()
            #expect(mediaControls.publications.last?.isPlaying == true, "The resumed skip shows Playing")
        }
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// iOS offers Pause only while it counts one of the app's players as playing, and the song's own
    /// player does not count before its first bytes. The engine holds that open for a song that was
    /// asked to play and is slow to open, and lets go the moment the wait is over, however it ends.
    @Test(arguments: ["ready", "pause", "failure", "interruption", "lostOutput", "stop"])
    func aSongSlowToOpenHoldsTheSystemPlayingUntilTheWaitEnds(_ ending: String) async throws {
        let silence = RecordingOpeningSilence()
        let audioSession = RecordingAudioSession()
        let engine = DulcetAVPlayerEngine(
            clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: false,
            audioSession: audioSession,
            systemMediaControls: RecordingSystemMediaControls(),
            openingSilence: silence
        )
        _ = await execute(engine, .handOver(commandID: .init("start"), plan: plan(), playing: true))
        try await waitUntil("a slow start was never held", engine: engine) { silence.isPlaying }

        switch ending {
        case "ready": engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        case "pause": _ = await execute(engine, .pause(commandID: .init("pause")))
        case "failure": engine.reportCurrentItemFailedForTesting(.transport)
        case "stop": _ = await execute(engine, .stop(commandID: .init("stop")))
        case "interruption": audioSession.publish(.interruptionBegan)
        default: audioSession.publish(.routeChanged(old: .bluetooth, new: .builtIn, becomingNoisy: true))
        }
        _ = await engine.probeQueueLivenessForTesting()

        #expect(!silence.isPlaying, "\(ending) left the system showing a song that is not playing")
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// Nothing is held for a song nobody asked to play, nor for one that opens at once.
    @Test
    func aPausedOrQuickStartHoldsNothing() async throws {
        let silence = RecordingOpeningSilence()
        let engine = DulcetAVPlayerEngine(
            clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: false,
            audioSession: RecordingAudioSession(),
            systemMediaControls: RecordingSystemMediaControls(),
            openingSilence: silence
        )
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        try await Task.sleep(for: .seconds(DulcetAVPlayerEngine.openingSilenceDelay * 2))
        let quick = plan(session: "quick-session", attempt: "quick-attempt")
        _ = await execute(engine, .handOver(commandID: .init("start"), plan: quick, playing: true))
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        try await Task.sleep(for: .seconds(DulcetAVPlayerEngine.openingSilenceDelay * 2))
        _ = await engine.probeQueueLivenessForTesting()
        #expect(silence.begins == 0)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// The next song takes over while the one before it was still opening: the silence held for that
    /// one ends there. Kept, it would go on for as long as the new song plays, or until it ended.
    @Test
    func aPreloadedAdvanceEndsTheSilenceOfTheSongThatWasOpening() async throws {
        let silence = RecordingOpeningSilence()
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(
            player: player,
            clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: true,
            audioSession: RecordingAudioSession(),
            systemMediaControls: RecordingSystemMediaControls(),
            openingSilence: silence
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        // Neither song's bytes arrive, so neither is Ready before the silence is due.
        let opening = plan(resource: SuspendedPlaybackResource(), session: "session-a", attempt: "attempt-a")
        let next = plan(resource: SuspendedPlaybackResource(), session: "session-b", attempt: "attempt-b")
        _ = await execute(engine, .handOver(commandID: .init("start"), plan: opening, playing: true))
        _ = await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
        try await waitUntil("the opening song was never held", engine: engine) { silence.begins == 1 }

        player.advanceToNextItem()
        try await waitUntil("the preloaded song never took over", engine: engine) {
            events.containsAdvance(old: opening.attemptID, new: next.attemptID)
        }

        // This one is opening too, so it begins its own, which only follows an end of the first.
        try await waitUntil("the first silence was never ended", engine: engine) { silence.begins == 2 }
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        _ = await engine.probeQueueLivenessForTesting()
        #expect(!silence.isPlaying)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// It goes round, but an ordinary start should not even need that, and it must be silent.
    @Test
    func theOpeningSilenceOutlastsTheLongestStart() throws {
        let file = try AVAudioFile(forReading: #require(DulcetOpeningSilence.file))
        #expect(Double(file.length) / file.fileFormat.sampleRate > DulcetAVPlayerEngine.startupRecoveryVerdictBudget + 5)
        let buffer = try #require(AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: 1 << 16))
        while file.framePosition < file.length {
            try file.read(into: buffer)
            let samples = UnsafeBufferPointer(start: buffer.floatChannelData?[0], count: Int(buffer.frameLength))
            #expect(samples.allSatisfy { $0 == 0 })
        }
    }

    /// The type is part of the contract: an `AVPlayer` here takes the car's output from the song.
    @Test
    func theOpeningSilenceIsAPlayerThatPlays() async throws {
        let silence = DulcetOpeningSilence()
        silence.begin()
        let player: AVAudioPlayer = try #require(silence.playerForTesting())
        #expect(player.isPlaying)
        #expect(player.numberOfLoops == -1, "a song can wait for a network longer than any file")
        for _ in 0..<200 where player.currentTime == 0 { try await Task.sleep(for: .milliseconds(50)) }
        #expect(player.currentTime > 0)
        silence.end()
        #expect(silence.playerForTesting() == nil && !player.isPlaying)
    }

    @Test
    func attachingALateListenerImmediatelyResynchronizesTheCurrentAttempt() async throws {
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        let playbackPlan = plan()
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))
        let events = PlaybackEventRecorder()

        engine.setEventListener { events.append($0) }

        // The resync is delivered inside the call. The attempt is still preparing, so its own
        // progress may follow before the events are read (run 40042810849 read two); exactly one
        // event is not the contract, the resync first and only once is.
        let received = events.snapshot
        try #require(!received.isEmpty, "the resync must arrive before setEventListener returns")
        guard case let .observationResynced(attemptID, snapshot) = received[0] else {
            Issue.record("late listener did not receive ObservationResynced first")
            return
        }
        #expect(attemptID == playbackPlan.attemptID)
        #expect(snapshot.status == .preparing || snapshot.status == .ready)
        let resyncs = received.filter { event in
            if case .observationResynced = event { return true }
            return false
        }
        #expect(resyncs.count == 1, "one attach resynchronizes once: \(received)")
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func audioSessionActivatesOncePerSessionAndStopDeactivatesAfterTheHandoverGrace() async {
        let clock = ManualAVPlayerEngineClock()
        let audioSession = RecordingAudioSession()
        let mediaControls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: audioSession,
            systemMediaControls: mediaControls
        )
        let original = plan(session: "same-session", attempt: "attempt-one")
        let replacement = plan(session: "same-session", attempt: "attempt-two")

        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: original))
        _ = await execute(engine, .replaceCurrent(commandID: .init("replace"), plan: replacement))
        #expect(audioSession.activationCount == 1)
        #expect(audioSession.deactivationCount == 0)

        _ = await execute(engine, .stop(commandID: .init("stop")))
        #expect(audioSession.deactivationCount == 0, "a start may follow the stop and take the session over")
        #expect(mediaControls.clearCount == 0)
        #expect(clock.scheduledDelay == DulcetAVPlayerEngine.stopHandoverGracePeriod)
        #expect(clock.fireScheduledDeadline(), "no handover deadline was scheduled")
        #expect(audioSession.deactivationCount == 1, "no start followed: the session is released")
        #expect(mediaControls.clearCount == 1, "and the system entry withdrawn")
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// A paused skip, as the lock screen's Next sends it: the owner stops the engine and prepares
    /// the next entry without Play. The system entry must go straight from the old track to the
    /// new one, paused, and the audio session must stay active between them -- deactivating it
    /// gave up Now Playing, and the iPhone lock screen read "Not Playing" (OBSERVED 2026-11-27).
    @Test
    func aPausedSkipReplacesTheSystemEntryWithTheNextTrackPaused() async {
        let clock = ManualAVPlayerEngineClock()
        let audioSession = RecordingAudioSession()
        let mediaControls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: audioSession,
            systemMediaControls: mediaControls
        )
        let first = plan(session: "cut-your-hair", attempt: "attempt-one", title: "Cut Your Hair")
        let second = plan(session: "range-life", attempt: "attempt-two", title: "Range Life")

        _ = await execute(engine, .prepare(commandID: .init("prepare-1"), plan: first))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        _ = await execute(engine, .pause(commandID: .init("pause")))
        // The control: the first track is on the system entry before the skip.
        #expect(mediaControls.publications.last?.metadata.title == "Cut Your Hair")

        _ = await execute(engine, .stop(commandID: .init("replace")))
        _ = await execute(engine, .prepare(commandID: .init("prepare-2"), plan: second))

        #expect(mediaControls.clearCount == 0, "the entry is replaced, never withdrawn")
        #expect(audioSession.deactivationCount == 0, "the session stays the Now Playing app's")
        let shown = mediaControls.publications.last
        #expect(shown?.metadata.title == "Range Life")
        #expect(shown?.sessionID == second.playbackSessionID)
        #expect(shown?.isPlaying == false, "the skip kept the paused state")
        #expect(clock.scheduledDelay == nil, "the prepare cancelled the handover deadline")
        #expect(!clock.fireScheduledDeadline())
        #expect(mediaControls.clearCount == 0)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func pausedSelectionPublishesBeforePrepareAndRejectsSupersededCommandsAndArtwork() async {
        let clock = ManualAVPlayerEngineClock()
        let audioSession = RecordingAudioSession()
        let controls = RecordingSystemMediaControls()
        let router = RecordingRemoteCommandRouter()
        let engine = DulcetAVPlayerEngine(clock: clock, usesAVFoundationMediaStack: false,
            audioSession: audioSession, systemMediaControls: controls, remoteCommandRouter: router)
        let first = plan(session: "first", attempt: "first-attempt", title: "First")
        let second = plan(session: "second", attempt: "second-attempt", title: "Second")
        let third = plan(session: "third", attempt: "third-attempt", title: "Third")
        let secondCover = Data([1])
        let thirdCover = Data([2])
        func selection(_ plan: DulcetPlaybackPlan, cover: Data) -> DulcetSystemNowPlayingState {
            DulcetSystemNowPlayingState(sessionID: plan.playbackSessionID, metadata: plan.metadata,
                duration: 120, position: 0, rate: 0, isPlaying: false, seekability: .unknown,
                remoteCapabilities: .init(allowsNext: true), artworkImageData: cover)
        }

        _ = await execute(engine, .prepare(commandID: .init("first"), plan: first))
        #expect(controls.publications.last?.sessionID == first.playbackSessionID)
        #expect(engine.presentPausedSelection(selection(second, cover: secondCover), attemptID: second.attemptID))
        #expect(controls.publications.last == selection(second, cover: secondCover),
                "the first write for the next song includes its own cover and duration")
        #expect(!controls.send(.next(sessionID: first.playbackSessionID)))
        #expect(controls.send(.next(sessionID: second.playbackSessionID)))
        #expect(router.commands == [.next(sessionID: second.playbackSessionID)])

        #expect(engine.presentPausedSelection(selection(third, cover: thirdCover), attemptID: third.attemptID))
        engine.setNowPlayingArtwork(secondCover, for: second.playbackSessionID)
        engine.withdrawPausedSelection(for: second.attemptID)
        let stalePrepare = await execute(engine, .prepare(commandID: .init("stale"), plan: second))
        #expect(stalePrepare == .rejected(commandID: .init("stale"), reason: .invalidState))
        #expect(controls.publications.last == selection(third, cover: thirdCover))
        #expect(audioSession.deactivationCount == 0)
        #expect(controls.clearCount == 0)
        #expect(!clock.fireScheduledDeadline())

        _ = await execute(engine, .prepare(commandID: .init("third"), plan: third))
        #expect(controls.publications.last?.sessionID == third.playbackSessionID)
        #expect(controls.publications.last?.artworkImageData == thirdCover)
        #expect(controls.publications.last?.duration == 120)
        engine.reportCurrentItemReadyForTesting(duration: 118, seekability: .seekable)
        #expect(controls.publications.last?.duration == 118)
        #expect(controls.publications.last?.isPlaying == false)
        #expect(!engine.presentPausedSelection(nil, attemptID: .init("unknown")), "an unread entry cannot be published")
        #expect(controls.clearCount == 1, "the retired entry must be withdrawn immediately")
        #expect(!controls.send(.next(sessionID: third.playbackSessionID)))
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// In a dead spot the coming song stays on the Lock Screen and in the car until it can play.
    @Test
    func aSongThatWaitsForItsServerKeepsTheDisplayAndTheAudio() async throws {
        let clock = ManualAVPlayerEngineClock()
        let audioSession = RecordingAudioSession(), controls = RecordingSystemMediaControls(), silence = RecordingOpeningSilence()
        let engine = DulcetAVPlayerEngine(clock: clock, usesAVFoundationMediaStack: false,
            audioSession: audioSession, systemMediaControls: controls, openingSilence: silence)
        let first = plan(session: "first", attempt: "first-attempt"), next = plan(session: "next", attempt: "next-attempt", title: "Next")
        _ = await execute(engine, .handOver(commandID: .init("first"), plan: first, playing: true))
        engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
        let waiting = DulcetSystemNowPlayingState(sessionID: next.playbackSessionID, metadata: next.metadata,
            duration: 120, position: 0, rate: 0, isPlaying: false, seekability: .unknown,
            remoteCapabilities: .init(allowsNext: true), artworkImageData: nil)
        let clears = controls.clearCount

        engine.presentWaitingSelection(waiting, attemptID: next.attemptID, silencing: false)
        _ = await engine.probeQueueLivenessForTesting()
        #expect(controls.publications.last?.sessionID == first.playbackSessionID, "the old song still sounds")

        engine.presentWaitingSelection(waiting, attemptID: next.attemptID, silencing: true)
        try await waitUntil("the wait was not held", engine: engine) { silence.isPlaying }
        #expect(controls.publications.last?.sessionID == next.playbackSessionID)
        #expect(controls.publications.last?.isPlaying == true)
        #expect(controls.publications.last?.rate == 0)
        let begins = silence.begins
        _ = await execute(engine, .handOver(commandID: .init("try"), plan: next, playing: true))
        #expect(controls.publications.last?.isPlaying == true && silence.isPlaying && silence.begins == begins,
            "a try goes on as playing")
        engine.presentWaitingSelection(waiting, attemptID: next.attemptID, silencing: true)
        _ = await engine.probeQueueLivenessForTesting()
        #expect(!clock.fireScheduledDeadline(), "no deadline empties the display")

        audioSession.publish(.interruptionBegan)
        _ = await engine.probeQueueLivenessForTesting()
        #expect(controls.publications.last?.isPlaying == false && !silence.isPlaying, "a call pauses the wait")
        #expect(controls.publications.last?.sessionID == next.playbackSessionID)

        _ = await execute(engine, .handOver(commandID: .init("next"), plan: next, playing: true))
        #expect(controls.publications.last?.sessionID == next.playbackSessionID)
        #expect(controls.clearCount == clears, "the display was never empty")
        engine.presentWaitingSelection(waiting, attemptID: next.attemptID, silencing: true)
        engine.withdrawPausedSelection(for: next.attemptID)
        _ = await engine.probeQueueLivenessForTesting()
        #expect(controls.clearCount == clears + 1 && audioSession.deactivationCount == 1, "giving up lets go of both")

        let activations = audioSession.activationCount
        engine.presentWaitingSelection(waiting, attemptID: next.attemptID, silencing: true)
        _ = await engine.probeQueueLivenessForTesting()
        #expect(audioSession.activationCount == activations, "a passive retry cannot take the audio")
        engine.presentWaitingSelection(waiting, attemptID: next.attemptID, silencing: true) {
            Issue.record("The person's retry was refused")
        }
        try await waitUntil("Try Again did not hold the wait", engine: engine) { silence.isPlaying }
        #expect(audioSession.activationCount == activations + 1)
        #expect(controls.publications.last?.isPlaying == true)
        engine.setWaitingSelectionPlaying(false)
        _ = await engine.probeQueueLivenessForTesting()
        #expect(controls.publications.last?.isPlaying == false && !silence.isPlaying)
        #expect(clock.fireScheduledDeadline())
        #expect(audioSession.deactivationCount == 2 && controls.clearCount == clears + 1)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func aStagedSelectionWithdrawsWhenActivationFails() async {
        let audioSession = RecordingAudioSession()
        let controls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(clock: ManualAVPlayerEngineClock(), usesAVFoundationMediaStack: false,
            audioSession: audioSession, systemMediaControls: controls)
        let first = plan(session: "first", attempt: "first-attempt")
        let next = plan(session: "next", attempt: "next-attempt")
        _ = await execute(engine, .prepare(commandID: .init("first"), plan: first))
        let selection = DulcetSystemNowPlayingState(sessionID: next.playbackSessionID, metadata: next.metadata,
            duration: 120, position: 0, rate: 0, isPlaying: false, seekability: .unknown,
            remoteCapabilities: .init(allowsNext: true), artworkImageData: nil)
        #expect(engine.presentPausedSelection(selection, attemptID: next.attemptID))
        audioSession.failActivations()

        let (outcome, clears, deactivations): (DulcetPlaybackCommandOutcome, Int, Int) =
            await withCheckedContinuation { continuation in
                engine.execute(.prepare(commandID: .init("next"), plan: next)) { outcome in
                    continuation.resume(returning: (outcome, controls.clearCount, audioSession.deactivationCount))
                }
            }

        #expect(outcome == .rejected(commandID: .init("next"), reason: .failed(.engine)))
        #expect(clears == 1, "the staged entry is already withdrawn when preparation is rejected")
        #expect(deactivations == 1)
        #expect(!controls.send(.next(sessionID: next.playbackSessionID)))
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// A stop's handover outlives a next prepare whose session cannot activate: the old entry is
    /// still withdrawn when the handover ends, instead of staying on the lock screen for good.
    @Test
    func aStopsHandoverStillWithdrawsTheEntryWhenTheNextActivationFails() async {
        let clock = ManualAVPlayerEngineClock()
        let audioSession = RecordingAudioSession()
        let mediaControls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: audioSession,
            systemMediaControls: mediaControls
        )
        let first = plan(session: "cut-your-hair", attempt: "attempt-one", title: "Cut Your Hair")
        let second = plan(session: "range-life", attempt: "attempt-two", title: "Range Life")
        _ = await execute(engine, .prepare(commandID: .init("prepare-1"), plan: first))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        _ = await execute(engine, .stop(commandID: .init("replace")))
        #expect(clock.scheduledDelay == DulcetAVPlayerEngine.stopHandoverGracePeriod)

        audioSession.failActivations()
        let outcome = await execute(engine, .prepare(commandID: .init("prepare-2"), plan: second))

        #expect(outcome == .rejected(commandID: .init("prepare-2"), reason: .failed(.engine)))
        #expect(mediaControls.clearCount == 0, "the handover is still running")
        #expect(clock.scheduledDelay == DulcetAVPlayerEngine.stopHandoverGracePeriod,
                "the failed activation left the handover's deadline in place")
        #expect(clock.fireScheduledDeadline())
        #expect(mediaControls.clearCount == 1, "the old entry is withdrawn when the handover ends")
        #expect(audioSession.deactivationCount == 1)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func audioSessionActivationFailureIsClosedAndRejectsPreparation() async {
        let audioSession = RecordingAudioSession(failsActivation: true)
        let engine = DulcetAVPlayerEngine(audioSession: audioSession, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan()

        let outcome = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))

        #expect(outcome == .rejected(commandID: .init("prepare"), reason: .failed(.engine)))
        #expect(events.snapshot == [
            .failedBeforeStart(attemptID: playbackPlan.attemptID, error: .engine),
        ])
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test(arguments: ["pause", "remotePause", "noisyRoute", "failure", "stop"])
    func aNewerStopIntentRevokesAnInterruptionsPermissionToResume(action: String) async throws {
        let audioSession = RecordingAudioSession()
        let clock = ManualAVPlayerEngineClock()
        let controls = RecordingSystemMediaControls()
        let player = StartupPlayDroppingPlayer(dropCount: .max)
        let engine = DulcetAVPlayerEngine(player: player, clock: clock,
            usesAVFoundationMediaStack: false, audioSession: audioSession,
            systemMediaControls: controls)
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let first = plan()
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        try #require(await execute(engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 0.5, monotonicUptimeNanoseconds: 500_000_000)
        try #require(player.playRequestCount == 1 && events.containsProgressBegan,
                     "The interrupted attempt must have requested Play and begun progressing")
        audioSession.publish(.interruptionBegan)
        try await requireEngineQueueDrain(engine)
        try #require(events.snapshot.contains(.interruptionBegan(attemptID: first.attemptID, shouldResume: false)))
        var finalAttempt = first.attemptID
        switch action {
        case "remotePause": try #require(controls.send(.pause(sessionID: first.playbackSessionID)))
        case "noisyRoute":
            audioSession.publish(.routeChanged(old: .bluetooth, new: .builtIn, becomingNoisy: true))
            try await requireEngineQueueDrain(engine)
        case "failure":
            engine.reportCurrentItemFailedForTesting(.undecodable)
            try #require(events.snapshot.contains {
                if case let .failedAfterPartial(id, _, failure) = $0 {
                    return id == first.attemptID && failure == .undecodable
                }
                return false
            }, "The terminal failure must be observed before interruption-end")
        case "stop":
            try #require(await execute(engine, .stop(commandID: .init("stop"))) ==
                .completed(commandID: .init("stop"), result: .withoutData))
            let next = plan(session: "new-session", attempt: "new-attempt")
            try #require(await execute(engine, .prepare(commandID: .init("new"), plan: next)) == .accepted(commandID: .init("new")))
            engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
            finalAttempt = next.attemptID
        default:
            try #require(await execute(engine, .pause(commandID: .init("pause"))) ==
                .completed(commandID: .init("pause"), result: .withoutData))
        }
        let playCalls = player.playRequestCount
        let beforeEnd = events.snapshot.count
        audioSession.publish(.interruptionEnded(systemAllowsResume: true))
        try await requireEngineQueueDrain(engine)
        let expectedAfterEnd: [DulcetPlaybackEvent] = action == "failure" ? [] : [
            .interruptionEnded(attemptID: finalAttempt, shouldResume: false)
        ]
        #expect(Array(events.snapshot.dropFirst(beforeEnd)) == expectedAfterEnd)
        #expect(player.playRequestCount == playCalls, "The old interruption must not issue another Play after \(action)")
        #expect(controls.transportPlayingStates.last == false)
        if action != "failure" {
            try #require(await execute(engine, .play(commandID: .init("explicit-resume"))) ==
                .accepted(commandID: .init("explicit-resume")))
            #expect(player.playRequestCount == playCalls + 1, "A new explicit Play must still work")
        }
    }

    @Test
    func aLateNativePlayingReportCannotRestorePausedInterruptionIntent() async throws {
        let audioSession = RecordingAudioSession()
        let controls = RecordingSystemMediaControls()
        let player = StartupPlayDroppingPlayer(dropCount: .max)
        let engine = DulcetAVPlayerEngine(player: player, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: false,
            audioSession: audioSession, systemMediaControls: controls)
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let first = plan()
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        try #require(await execute(engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        try #require(await execute(engine, .pause(commandID: .init("pause"))) ==
            .completed(commandID: .init("pause"), result: .withoutData))
        player.setTransportOverride(.playing)
        try #require(player.timeControlStatus == .playing && player.playRequestCount == 1,
                     "The native status must lag the newer Pause without another engine Play")
        audioSession.publish(.interruptionBegan)
        try await requireEngineQueueDrain(engine)
        try #require(events.snapshot.contains(.interruptionBegan(attemptID: first.attemptID, shouldResume: false)))
        let beforeEnd = events.snapshot.count
        audioSession.publish(.interruptionEnded(systemAllowsResume: true))
        try await requireEngineQueueDrain(engine)
        #expect(Array(events.snapshot.dropFirst(beforeEnd)) == [
            .interruptionEnded(attemptID: first.attemptID, shouldResume: false)
        ])
        #expect(player.playRequestCount == 1)
        #expect(controls.transportPlayingStates.last == false)
        try #require(await execute(engine, .play(commandID: .init("explicit-resume"))) ==
            .accepted(commandID: .init("explicit-resume")))
        #expect(player.playRequestCount == 2)
    }

    @Test(arguments: [false, true])
    func aReplacementPreservesInterruptionIntentUnlessANewerPauseRevokesIt(paused: Bool) async throws {
        let audioSession = RecordingAudioSession()
        let controls = RecordingSystemMediaControls()
        let player = StartupPlayDroppingPlayer(dropCount: .max)
        let engine = DulcetAVPlayerEngine(player: player, clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: false, audioSession: audioSession, systemMediaControls: controls)
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let first = plan()
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: first)) ==
            .accepted(commandID: .init("prepare")))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        try #require(await execute(engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        audioSession.publish(.interruptionBegan)
        try await requireEngineQueueDrain(engine)
        try #require(events.snapshot.contains(.interruptionBegan(attemptID: first.attemptID, shouldResume: false)))
        if paused {
            try #require(await execute(engine, .pause(commandID: .init("pause"))) ==
                .completed(commandID: .init("pause"), result: .withoutData))
            player.setTransportOverride(.playing)
        }
        let replacement = plan(session: "session", attempt: "replacement")
        try #require(replacement.playbackSessionID == first.playbackSessionID)
        try #require(await execute(engine, .replaceCurrent(commandID: .init("replace"), plan: replacement)) ==
            .accepted(commandID: .init("replace")))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        try #require(player.playRequestCount == 1, "Replacement must remain held during the interruption")
        let beforeEnd = events.snapshot.count
        audioSession.publish(.interruptionEnded(systemAllowsResume: true))
        try await requireEngineQueueDrain(engine)
        #expect(Array(events.snapshot.dropFirst(beforeEnd)) == [
            .interruptionEnded(attemptID: replacement.attemptID, shouldResume: !paused)
        ])
        #expect(player.playRequestCount == (paused ? 1 : 2))
        #expect(controls.transportPlayingStates.last == !paused)
        if paused {
            try #require(await execute(engine, .play(commandID: .init("explicit-resume"))) ==
                .accepted(commandID: .init("explicit-resume")))
            #expect(player.playRequestCount == 2)
        }
    }

    @Test
    func losingOutputBeforeTheFirstItemReachesTheOwner() async throws {
        let audioSession = RecordingAudioSession()
        let engine = DulcetAVPlayerEngine(
            player: AVQueuePlayer(), clock: ManualAVPlayerEngineClock(), usesAVFoundationMediaStack: false,
            audioSession: audioSession, systemMediaControls: RecordingSystemMediaControls()
        )
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        try await confirmation("lost output") { lost in
            engine.setOutputLostWithoutItemHandler { lost() }
            audioSession.publish(.routeChanged(old: .builtIn, new: .bluetooth, becomingNoisy: false))
            audioSession.publish(.routeChanged(old: .bluetooth, new: .builtIn, becomingNoisy: true))
            try await requireEngineQueueDrain(engine)
        }
    }

    /// Route recovery restarts a failed song with Play unless something withdrew it. A lost
    /// output or an interruption while it waits is that something, so the engine must still
    /// report both after the failure -- and must not report the failed attempt as paused or
    /// resumed. Before this, both were dropped with every other event for a failed attempt,
    /// and the song started on the speaker when the network came back.
    @Test
    func deviceEventsStillReachTheOwnerAfterTheCurrentItemFails() async throws {
        let audioSession = RecordingAudioSession()
        let clock = ManualAVPlayerEngineClock()
        let engine = DulcetAVPlayerEngine(
            player: AVQueuePlayer(),
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: audioSession,
            systemMediaControls: RecordingSystemMediaControls()
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let playbackPlan = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 2)))
        try #require(await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan)) ==
            .accepted(commandID: .init("prepare")))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        try #require(await execute(engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 0.5, monotonicUptimeNanoseconds: 500_000_000)
        try #require(events.containsProgressBegan)

        engine.reportCurrentItemFailedForTesting(.transport)
        _ = await engine.probeQueueLivenessForTesting(timeout: 5)
        let afterFailure = try #require(events.snapshot.lastIndex { event in
            if case .failedAfterPartial = event { true } else { false }
        }, "the failure state must be reached, or the rest proves nothing")

        audioSession.publish(.routeChanged(old: .bluetooth, new: .builtIn, becomingNoisy: true))
        audioSession.publish(.interruptionBegan)
        audioSession.publish(.interruptionEnded(systemAllowsResume: true))
        try await waitUntil("device events after the failure were not emitted", engine: engine) {
            events.snapshot.count >= afterFailure + 3
        }
        _ = await engine.probeQueueLivenessForTesting(timeout: 5)
        #expect(Array(events.snapshot.dropFirst(afterFailure + 1)) == [
            .routeChanged(attemptID: playbackPlan.attemptID, old: .bluetooth, new: .builtIn,
                          didPause: false, lostOutput: true),
            .interruptionBegan(attemptID: playbackPlan.attemptID, shouldResume: false),
        ])
    }

    @Test
    func interruptionsAndNoisyRoutesPauseWithExplicitResumptionPolicy() async throws {
        let audioSession = RecordingAudioSession()
        let clock = ManualAVPlayerEngineClock()
        let mediaControls = RecordingSystemMediaControls()
        let player = AVQueuePlayer()
        let resource = InMemoryPlaybackResource(data: makePCMWave(duration: 2))
        // Dedicated integration tests cover real AVFoundation loading and media progression. This
        // policy test keeps the production engine queue and event handler, but inserts no player
        // item; the empty-item and zero-request assertions below guard that boundary.
        let engine = DulcetAVPlayerEngine(
            player: player,
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: audioSession,
            systemMediaControls: mediaControls
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan(resource: resource)

        let prepare = await execute(
            engine,
            .prepare(commandID: .init("prepare"), plan: playbackPlan)
        )
        #expect(prepare == .accepted(commandID: .init("prepare")))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        #expect(events.containsReady(seekability: .seekable))

        let play = await execute(engine, .play(commandID: .init("play")))
        #expect(play == .accepted(commandID: .init("play")))
        clock.tick(
            isPlaying: true,
            mediaPosition: 0.5,
            monotonicUptimeNanoseconds: 500_000_000
        )
        #expect(events.containsProgressBegan)
        #expect(player.items().isEmpty)
        #expect(resource.requests.isEmpty)

        let interruptionBeganIndex = events.snapshot.count
        audioSession.publish(.interruptionBegan)
        try await waitUntil("interruption begin was not emitted", engine: engine) {
            events.snapshot.count > interruptionBeganIndex
        }
        #expect(Array(events.snapshot.dropFirst(interruptionBeganIndex)) == [
            .interruptionBegan(attemptID: playbackPlan.attemptID, shouldResume: false),
        ])

        let interruptionEndedIndex = events.snapshot.count
        audioSession.publish(.interruptionEnded(systemAllowsResume: true))
        try await waitUntil("eligible interruption did not resume", engine: engine) {
            events.snapshot.count >= interruptionEndedIndex + 2
        }
        #expect(Array(events.snapshot.dropFirst(interruptionEndedIndex)) == [
            .interruptionEnded(attemptID: playbackPlan.attemptID, shouldResume: true),
            .resumed(attemptID: playbackPlan.attemptID, position: 0.5),
        ])

        let routeChangedIndex = events.snapshot.count
        audioSession.publish(.routeChanged(old: .bluetooth, new: .builtIn, becomingNoisy: true))
        try await waitUntil("becoming-noisy route did not pause", engine: engine) {
            events.snapshot.count > routeChangedIndex
        }
        #expect(Array(events.snapshot.dropFirst(routeChangedIndex)) == [
            .routeChanged(
                attemptID: playbackPlan.attemptID,
                old: .bluetooth,
                new: .builtIn,
                didPause: true,
                lostOutput: true
            ),
        ])
        #expect(mediaControls.transportPlayingStates == [true, true, false, true, false])

        let replay = await execute(engine, .play(commandID: .init("replay")))
        #expect(replay == .accepted(commandID: .init("replay")))
        let disallowedInterruptionIndex = events.snapshot.count
        audioSession.publish(.interruptionBegan)
        try await waitUntil("second interruption begin was not emitted", engine: engine) {
            events.snapshot.count > disallowedInterruptionIndex
        }
        #expect(Array(events.snapshot.dropFirst(disallowedInterruptionIndex)) == [
            .interruptionBegan(attemptID: playbackPlan.attemptID, shouldResume: false),
        ])

        let disallowedEndIndex = events.snapshot.count
        audioSession.publish(.interruptionEnded(systemAllowsResume: false))
        try await waitUntil("system-disallowed interruption end was not emitted", engine: engine) {
            events.snapshot.count > disallowedEndIndex
        }
        #expect(Array(events.snapshot.dropFirst(disallowedEndIndex)) == [
            .interruptionEnded(attemptID: playbackPlan.attemptID, shouldResume: false),
        ])
        #expect(mediaControls.transportPlayingStates == [
            true, true, false, true, false, true, false,
        ])

        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// A started policy engine with progress confirmed at 0.5 s and no player item (see
    /// `interruptionsAndNoisyRoutesPauseWithExplicitResumptionPolicy` for why no item).
    private func startedPolicyEngine(
        audioSession: RecordingAudioSession,
        mediaControls: RecordingSystemMediaControls,
        clock: ManualAVPlayerEngineClock = ManualAVPlayerEngineClock()
    ) async throws -> (DulcetAVPlayerEngine, PlaybackEventRecorder, DulcetPlaybackPlan) {
        let engine = DulcetAVPlayerEngine(
            player: AVQueuePlayer(),
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: audioSession,
            systemMediaControls: mediaControls
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 2)))
        #expect(await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))
            == .accepted(commandID: .init("prepare")))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        #expect(await execute(engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 0.5, monotonicUptimeNanoseconds: 500_000_000)
        try await waitUntil("progress did not begin", engine: engine) { events.containsProgressBegan }
        return (engine, events, playbackPlan)
    }

    @Test
    func aSongWhoseTimeStandsStillIsRestartedWithoutATap() async throws {
        // Play is wanted, the player's rate is above zero and every read is answered, yet time
        // does not move: nothing else would ever end this silence. The watchdog asks the player to
        // play again after 15 s, then reports a transport failure the owner restarts at 0.5 s.
        let clock = ManualAVPlayerEngineClock()
        let (engine, events, playbackPlan) = try await startedPolicyEngine(
            audioSession: RecordingAudioSession(), mediaControls: RecordingSystemMediaControls(), clock: clock)
        let failure = DulcetPlaybackEvent.failedAfterPartial(
            attemptID: playbackPlan.attemptID, position: 0.5, error: .transport)
        func still(at seconds: Double, playing: Bool = false) {
            clock.tick(isPlaying: playing, mediaPosition: 0.5,
                       monotonicUptimeNanoseconds: UInt64(seconds * 1_000_000_000))
        }
        #expect(!engine.currentItemHasPendingRequestsForTesting())

        // Control: time that moves again inside the window ends the watch and starts it afresh.
        // Held still from 16 s to 45 s, a watch that kept its 1 s start would have nudged at 16 s
        // and failed the song at 31 s; a fresh one nudges at 31 s and would fail only at 46 s.
        still(at: 1)
        still(at: 15)
        clock.tick(isPlaying: true, mediaPosition: 0.9, monotonicUptimeNanoseconds: 15_500_000_000)
        for second in stride(from: 16.0, through: 45.0, by: 1) {
            clock.tick(isPlaying: true, mediaPosition: 0.9,
                       monotonicUptimeNanoseconds: UInt64(second * 1_000_000_000))
        }
        try await Task.sleep(for: .milliseconds(100))
        #expect(!events.snapshot.contains(failure))
        #expect(!events.snapshot.contains { if case .failedAfterPartial = $0 { true } else { false } })

        // Control: a paused song is never woken.
        #expect(await execute(engine, .pause(commandID: .init("pause")))
            == .completed(commandID: .init("pause"), result: .withoutData))
        still(at: 46)
        still(at: 200)
        try await Task.sleep(for: .milliseconds(100))
        #expect(!events.snapshot.contains { if case .failedAfterPartial = $0 { true } else { false } })

        // The stall: Play wanted, time held at 0.9 s for 15 s, then 15 s more after the nudge.
        #expect(await execute(engine, .play(commandID: .init("play-again"))) == .accepted(commandID: .init("play-again")))
        let stuck = DulcetPlaybackEvent.failedAfterPartial(
            attemptID: playbackPlan.attemptID, position: 0.9, error: .transport)
        for second in stride(from: 201.0, through: 215.5, by: 0.5) {
            clock.tick(isPlaying: false, mediaPosition: 0.9,
                       monotonicUptimeNanoseconds: UInt64(second * 1_000_000_000))
        }
        try await Task.sleep(for: .milliseconds(100))
        #expect(!events.snapshot.contains(stuck), "the watchdog failed the song before nudging the player")
        for second in stride(from: 216.0, through: 231.0, by: 0.5) {
            clock.tick(isPlaying: false, mediaPosition: 0.9,
                       monotonicUptimeNanoseconds: UInt64(second * 1_000_000_000))
        }
        try await waitUntil("a silent stall was never recovered", engine: engine) {
            events.snapshot.contains(stuck)
        }
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// Publishes an interruption and waits until the engine has reported it.
    private func interrupt(
        _ audioSession: RecordingAudioSession, events: PlaybackEventRecorder, engine: DulcetAVPlayerEngine
    ) async throws {
        let mark = events.snapshot.count
        audioSession.publish(.interruptionBegan)
        try await waitUntil("interruption began was not emitted", engine: engine) { events.snapshot.count > mark }
    }

    @Test
    func resumingAfterAnInterruptionActivatesTheSessionFirstAndARefusedActivationStaysPaused() async throws {
        // A call deactivates the session. Resuming without activating it again can leave the lock
        // screen saying Playing over silence; if the system refuses the activation (another app
        // took the audio as the call ended), Dulcet must stay paused, as Music does.
        let audioSession = RecordingAudioSession()
        let mediaControls = RecordingSystemMediaControls()
        let (engine, events, playbackPlan) = try await startedPolicyEngine(
            audioSession: audioSession, mediaControls: mediaControls)
        #expect(audioSession.activationCount == 1)
        try await waitUntil("initial playing state was not published", engine: engine) {
            mediaControls.transportPlayingStates.last == true
        }

        // Control: a resumption the system allows activates once more, then resumes.
        try await interrupt(audioSession, events: events, engine: engine)
        try await waitUntil("paused state after interruption was not published", engine: engine) {
            mediaControls.transportPlayingStates.last == false
        }
        let allowedMark = events.snapshot.count
        audioSession.publish(.interruptionEnded(systemAllowsResume: true))
        try await waitUntil("allowed interruption end was not emitted", engine: engine) {
            events.snapshot.count >= allowedMark + 2
        }
        #expect(Array(events.snapshot.dropFirst(allowedMark)) == [
            .interruptionEnded(attemptID: playbackPlan.attemptID, shouldResume: true),
            .resumed(attemptID: playbackPlan.attemptID, position: 0.5),
        ])
        #expect(audioSession.activationCount == 2)
        try await waitUntil("resumed playing state was not published", engine: engine) {
            mediaControls.transportPlayingStates.last == true
        }

        // The system allows a resumption it then refuses to activate for.
        try await interrupt(audioSession, events: events, engine: engine)
        try await waitUntil("paused state after interruption was not published", engine: engine) {
            mediaControls.transportPlayingStates.last == false
        }
        audioSession.failActivations()
        let refusedMark = events.snapshot.count
        audioSession.publish(.interruptionEnded(systemAllowsResume: true))
        try await waitUntil("refused interruption end was not emitted", engine: engine) {
            events.snapshot.count > refusedMark
        }
        #expect(Array(events.snapshot.dropFirst(refusedMark)) == [
            .interruptionEnded(attemptID: playbackPlan.attemptID, shouldResume: false),
        ])
        #expect(audioSession.activationCount == 3)
        #expect(mediaControls.transportPlayingStates.last == false)

        // An explicit Play while the system still refuses is refused, not presented as playing.
        let mark = events.snapshot.count
        let refused = await execute(engine, .play(commandID: .init("refused")))
        #expect(refused == .rejected(commandID: .init("refused"), reason: .failed(.engine)))
        #expect(events.snapshot.count == mark)
        #expect(mediaControls.transportPlayingStates.last == false)

        // Once the system lets go, Play activates and resumes; a later Play activates nothing more.
        audioSession.allowActivations()
        #expect(await execute(engine, .play(commandID: .init("granted"))) == .accepted(commandID: .init("granted")))
        #expect(audioSession.activationCount == 5)
        #expect(events.snapshot.dropFirst(mark).contains(.resumed(attemptID: playbackPlan.attemptID, position: 0.5)))
        _ = await execute(engine, .pause(commandID: .init("pause")))
        _ = await execute(engine, .play(commandID: .init("again")))
        #expect(audioSession.activationCount == 5)

        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func connectingARouteNeverStartsPlayback() async throws {
        // Becoming noisy pauses; a route that APPEARS (headphones in, a car's Bluetooth) must not
        // start music by surprise, whether Dulcet was paused or playing.
        let audioSession = RecordingAudioSession()
        let mediaControls = RecordingSystemMediaControls()
        let (engine, events, playbackPlan) = try await startedPolicyEngine(
            audioSession: audioSession, mediaControls: mediaControls)
        _ = await execute(engine, .pause(commandID: .init("pause")))
        #expect(mediaControls.transportPlayingStates.last == false)

        for (old, new) in [(DulcetPlaybackRouteKind.builtIn, DulcetPlaybackRouteKind.bluetooth), (.builtIn, .wired)] {
            let mark = events.snapshot.count
            audioSession.publish(.routeChanged(old: old, new: new, becomingNoisy: false))
            try await waitUntil("route change was not emitted", engine: engine) { events.snapshot.count > mark }
            #expect(Array(events.snapshot.dropFirst(mark)) == [
                .routeChanged(attemptID: playbackPlan.attemptID, old: old, new: new, didPause: false, lostOutput: false),
            ])
            #expect(mediaControls.transportPlayingStates.last == false)
        }
        // Positive control: the same engine does play on an explicit Play.
        let mark = events.snapshot.count
        #expect(await execute(engine, .play(commandID: .init("play-again"))) == .accepted(commandID: .init("play-again")))
        #expect(events.snapshot.dropFirst(mark).contains(.resumed(attemptID: playbackPlan.attemptID, position: 0.5)))
        #expect(mediaControls.transportPlayingStates.last == true)

        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func aMediaServicesResetActivatesTheSessionAgainBeforeTheNextPlay() async throws {
        let audioSession = RecordingAudioSession()
        let (engine, _, _) = try await startedPolicyEngine(
            audioSession: audioSession, mediaControls: RecordingSystemMediaControls())
        _ = await execute(engine, .pause(commandID: .init("pause")))
        // Control: Play on a live session does not activate it again.
        _ = await execute(engine, .play(commandID: .init("live")))
        #expect(audioSession.activationCount == 1)
        _ = await execute(engine, .pause(commandID: .init("pause-2")))

        audioSession.publish(.mediaServicesReset)
        #expect(await execute(engine, .play(commandID: .init("rebuilt"))) == .accepted(commandID: .init("rebuilt")))
        #expect(audioSession.activationCount == 2)

        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func externalPrimaryPlaybackFinalizesTheCurrentSession() async throws {
        let audioSession = RecordingAudioSession()
        let engine = DulcetAVPlayerEngine(audioSession: audioSession, systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan()
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))

        audioSession.publish(.externalPlaybackBegan)

        try await waitUntil(
            "external playback did not finalize the engine session",
            engine: engine
        ) {
            events.snapshot.contains(.engineTornDown(
                attemptID: playbackPlan.attemptID,
                reason: .systemReclaimed
            ))
        }
        // Deactivation is a SIBLING of the teardown event, not its cause, so observing
        // engineTornDown does not guarantee the session has been deactivated yet. Asserting it
        // synchronously passed locally and failed on a loaded CI runner with deactivationCount 0.
        // Waiting on the asserted property keeps the assertion exactly as strong -- the count must
        // still reach 1 -- while not depending on an ordering nothing specifies.
        //
        // The three sibling `#expect(...count...)` assertions after a waitUntil in this file were
        // checked and left alone: each awaits an event that is CAUSED BY the thing it counts, so
        // the count is already guaranteed when the wait returns.
        try await waitUntil(
            "external playback did not deactivate the audio session",
            engine: engine
        ) {
            audioSession.deactivationCount == 1
        }
        let playOutcome = await execute(engine, .play(commandID: .init("play-after-takeover")))
        #expect(playOutcome == .rejected(commandID: .init("play-after-takeover"), reason: .invalidState))
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func anEmptyQueueDeactivatesAfterTheConfiguredGracePeriod() async throws {
        let audioSession = RecordingAudioSession()
        #if os(macOS)
        // macOS keeps the real path: a real AVQueuePlayer, the real end-of-item notification, and a
        // real 0.05s grace period elapsing. That is the coverage this test exists for.
        let player = AVQueuePlayer()
        let engine = DulcetAVPlayerEngine(
            player: player,
            audioSession: audioSession,
            audioSessionGracePeriod: 0.05,
            systemMediaControls: RecordingSystemMediaControls()
        )
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        let item = try #require(player.currentItem)

        NotificationCenter.default.post(name: .AVPlayerItemDidPlayToEndTime, object: item)
        player.removeAllItems()
        #else
        // The simulator's media stack is the unreliable part, and it is not what this test asserts:
        // the claim is that an empty queue deactivates the session after its grace period. Drive the
        // same itemEnded the notification observer drives, then fire the deadline instead of waiting
        // for wall time. This test timed out at 21.4s on a hosted iOS runner while macOS passed.
        let clock = ManualAVPlayerEngineClock()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: audioSession,
            audioSessionGracePeriod: 0.05,
            systemMediaControls: RecordingSystemMediaControls()
        )
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
        engine.reportCurrentItemEndedForTesting()
        #expect(clock.fireScheduledDeadline(), "no grace deadline was scheduled to fire")
        #endif

        try await waitUntil(
            "empty queue did not deactivate after its grace period",
            engine: engine
        ) {
            audioSession.deactivationCount == 1
        }
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func nowPlayingPublishesAtPreparingAndBecomesSeekableOnlyAfterReady() async throws {
        let mediaControls = RecordingSystemMediaControls()
        let suspended = SuspendedPlaybackResource()
        let engine = DulcetAVPlayerEngine(systemMediaControls: mediaControls)
        let playbackPlan = plan(resource: suspended, title: "Ordered metadata")

        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))
        #expect(mediaControls.publications.last?.metadata.title == "Ordered metadata")
        #expect(mediaControls.publications.last?.seekability == .unknown)

        suspended.resume(with: makePCMWave(duration: 2))
        try await waitUntil(
            "Ready did not publish Now Playing",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            mediaControls.publications.last?.seekability == .seekable
        }
        let state = try #require(mediaControls.publications.last)
        #expect(state.metadata.title == "Ordered metadata")
        #expect(state.seekability == .seekable)
        #expect(state.sessionID == playbackPlan.playbackSessionID)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func replacementPublishesMetadataAfterTheBoundaryAndBeforePreparingTheNewAttempt() async throws {
        let ordering = PlaybackSystemOrderingRecorder()
        let mediaControls = RecordingSystemMediaControls(ordering: ordering)
        let engine = DulcetAVPlayerEngine(systemMediaControls: mediaControls)
        engine.setEventListener { ordering.append(.event($0)) }
        let original = plan(session: "session", attempt: "original", title: "Original")
        let replacement = plan(session: "session", attempt: "replacement", title: "Replacement")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: original))
        try await waitUntil(
            "initial Ready did not publish metadata",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            mediaControls.publications.last?.seekability == .seekable
        }
        ordering.reset()

        _ = await execute(engine, .replaceCurrent(commandID: .init("replace"), plan: replacement))

        let snapshot = ordering.snapshot
        #expect(snapshot.count >= 3)
        #expect(snapshot[0] == .event(.attemptReplaced(
            oldAttemptID: original.attemptID,
            newAttemptID: replacement.attemptID
        )))
        #expect(snapshot[1] == .metadata("Replacement"))
        #expect(snapshot[2] == .event(.preparing(attemptID: replacement.attemptID)))
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func remoteCommandsRejectStaleSessionsAndRouteEveryCurrentCommand() async throws {
        let mediaControls = RecordingSystemMediaControls()
        let router = RecordingRemoteCommandRouter()
        let capabilities = DulcetRemoteCommandCapabilities(
            seekableAttempt: .init("current-attempt"),
            allowsNext: true,
            allowsPrevious: true,
            allowsRating: true,
            allowsFavourite: true
        )
        let engine = DulcetAVPlayerEngine(
            systemMediaControls: mediaControls,
            remoteCommandRouter: router,
            remoteCommandCapabilities: capabilities
        )
        let playbackPlan = plan(session: "current-session", attempt: "current-attempt")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))
        try await waitUntil(
            "Ready did not publish command availability",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            mediaControls.publications.last?.seekability == .seekable
        }

        #expect(!mediaControls.send(.play(sessionID: .init("stale-session"))))
        #expect(mediaControls.send(.pause(sessionID: playbackPlan.playbackSessionID)))
        #expect(mediaControls.send(.toggle(sessionID: playbackPlan.playbackSessionID)))
        #expect(mediaControls.send(.seek(sessionID: playbackPlan.playbackSessionID, position: 0.5)))
        #expect(mediaControls.send(.next(sessionID: playbackPlan.playbackSessionID)))
        #expect(mediaControls.send(.previous(sessionID: playbackPlan.playbackSessionID)))
        #expect(mediaControls.send(.rating(sessionID: playbackPlan.playbackSessionID, value: 4)))
        #expect(mediaControls.send(.favourite(
            sessionID: playbackPlan.playbackSessionID,
            isFavourite: true
        )))
        #expect(router.commands == [
            .pause(sessionID: playbackPlan.playbackSessionID),
            .toggle(sessionID: playbackPlan.playbackSessionID),
            .seek(sessionID: playbackPlan.playbackSessionID, position: 0.5),
            .next(sessionID: playbackPlan.playbackSessionID),
            .previous(sessionID: playbackPlan.playbackSessionID),
            .rating(sessionID: playbackPlan.playbackSessionID, value: 4),
            .favourite(sessionID: playbackPlan.playbackSessionID, isFavourite: true),
        ])
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// After the current item fails, the system must be told it is no longer playing -- so the
    /// lock screen, Control Center and a headset offer Play -- and that Play must still reach the
    /// owner's router, which turns it into Try Again (spec §12.1, §15). The engine does not retry
    /// by itself: only the core knows what a retry is. Left showing "playing", the system's one
    /// button was Pause, and the failed item's Now Playing entry went on counting up.
    @Test
    func aFailedCurrentItemTellsTheSystemItStoppedAndRoutesItsPlay() async throws {
        let clock = ManualAVPlayerEngineClock()
        let mediaControls = RecordingSystemMediaControls()
        let router = RecordingRemoteCommandRouter()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: RecordingAudioSession(),
            systemMediaControls: mediaControls,
            remoteCommandRouter: router
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan(
            resource: InMemoryPlaybackResource(data: makePCMWave(duration: 2)),
            session: "failing-session",
            attempt: "failing-attempt"
        )
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 0.5, monotonicUptimeNanoseconds: 500_000_000)
        #expect(events.containsProgressBegan)
        #expect(mediaControls.publications.last?.sessionID == playbackPlan.playbackSessionID)
        #expect(mediaControls.transportPlayingStates.last == true, "the case needs a playing entry")

        engine.reportCurrentItemFailedForTesting(.undecodable)
        // The failure state is reached, or the rest proves nothing.
        #expect(events.snapshot.last == .failedAfterPartial(
            attemptID: playbackPlan.attemptID,
            position: 0.5,
            error: .undecodable
        ))
        #expect(mediaControls.transportPlayingStates.last == false,
                "a failed item must not be shown to the system as playing")
        #expect(mediaControls.transports.last?.2 == 0, "nor as advancing")

        #expect(mediaControls.send(.play(sessionID: playbackPlan.playbackSessionID)))
        #expect(router.commands == [.play(sessionID: playbackPlan.playbackSessionID)],
                "a Play after the failure must reach the owner, which retries")
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    /// What a Stop leaves behind, which is why the owner answers Play after it by restarting
    /// the entry (spec §12.1, as Android does) and never by a bare play: the engine holds no item,
    /// so its own Play is refused, and the system's Now Playing entry is withdrawn, so a remote
    /// Play addressed to the stopped session is not the engine's to take and never reaches the
    /// owner through it. The stop is reported as the attempt's `.skipped`, which the core records
    /// as `Stopped` while keeping the session.
    @Test
    func aStopLeavesNoItemForAPlayToSoundAndWithdrawsTheSystemEntry() async throws {
        let clock = ManualAVPlayerEngineClock()
        let mediaControls = RecordingSystemMediaControls()
        let router = RecordingRemoteCommandRouter()
        let engine = DulcetAVPlayerEngine(
            clock: clock,
            usesAVFoundationMediaStack: false,
            audioSession: RecordingAudioSession(),
            systemMediaControls: mediaControls,
            remoteCommandRouter: router
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan(session: "stopped-session", attempt: "stopped-attempt")
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))
        engine.reportCurrentItemReadyForTesting(duration: 2, seekability: .seekable)
        _ = await execute(engine, .play(commandID: .init("play")))
        clock.tick(isPlaying: true, mediaPosition: 0.5, monotonicUptimeNanoseconds: 500_000_000)
        // A playing entry the system shows, whose remote Play reaches the owner, or the rest
        // proves nothing.
        #expect(events.containsProgressBegan)
        #expect(mediaControls.send(.play(sessionID: playbackPlan.playbackSessionID)))
        #expect(router.commands.count == 1, "the control: before the stop a remote Play is routed")
        let clearsBefore = mediaControls.clearCount

        #expect(await execute(engine, .stop(commandID: .init("stop")))
            == .completed(commandID: .init("stop"), result: .withoutData))
        #expect(events.snapshot.last == .skipped(
            attemptID: playbackPlan.attemptID,
            position: 0.5,
            reason: .user
        ))
        #expect(mediaControls.clearCount == clearsBefore,
                "the entry waits for the start a stop usually precedes")
        #expect(mediaControls.transports.last?.3 == false, "and reads paused meanwhile")
        #expect(clock.fireScheduledDeadline(), "no handover deadline was scheduled")
        #expect(mediaControls.clearCount == clearsBefore + 1, "the system entry is withdrawn")

        #expect(await execute(engine, .play(commandID: .init("play-after-stop")))
            == .rejected(commandID: .init("play-after-stop"), reason: .invalidState),
            "a bare Play after Stop has no item to play")
        #expect(!mediaControls.send(.play(sessionID: playbackPlan.playbackSessionID)),
                "a remote Play for the stopped session is not the engine's")
        #expect(router.commands.count == 1, "and does not reach the owner through the engine")
        #expect(events.snapshot.last == .skipped(
            attemptID: playbackPlan.attemptID,
            position: 0.5,
            reason: .user
        ), "nothing after the stop reports the stopped attempt as playing again")
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func allTenCommandsProduceExactlyOneCorrelatedOutcome() async throws {
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let current = plan(session: "session", attempt: "first")
        let replacement = plan(session: "session", attempt: "second")
        let next = plan(session: "next-session", attempt: "next")

        #expect(await execute(engine, .prepare(commandID: .init("prepare"), plan: current))
            == .accepted(commandID: .init("prepare")))
        try await waitUntil(
            "command fixture did not become ready",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            events.containsReady(seekability: .seekable)
        }
        #expect(await execute(engine, .play(commandID: .init("play")))
            == .accepted(commandID: .init("play")))
        #expect(await execute(engine, .pause(commandID: .init("pause")))
            == .completed(commandID: .init("pause"), result: .withoutData))
        #expect(await execute(engine, .seek(commandID: .init("seek"), position: 0.25))
            == .completed(commandID: .init("seek"), result: .withoutData))
        #expect(await execute(engine, .setVolume(commandID: .init("volume"), volume: 0.5))
            == .completed(commandID: .init("volume"), result: .withoutData))
        #expect(await execute(engine, .setRate(commandID: .init("rate"), rate: 1.25))
            == .completed(commandID: .init("rate"), result: .withoutData))
        #expect(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
            == .accepted(commandID: .init("preload")))
        #expect(await execute(engine, .replaceCurrent(commandID: .init("replace"), plan: replacement))
            == .accepted(commandID: .init("replace")))
        #expect(await execute(engine, .stop(commandID: .init("stop")))
            == .completed(commandID: .init("stop"), result: .withoutData))
        #expect(await execute(engine, .release(commandID: .init("release")))
            == .completed(commandID: .init("release"), result: .withoutData))
        #expect(await execute(engine, .play(commandID: .init("after-release")))
            == .rejected(commandID: .init("after-release"), reason: .engineReleased))
    }

    @Test
    func sourceExpiryRequestsCoreRefreshWithoutAnAdapterRetry() async throws {
        let resource = FailingPlaybackResource(
            error: .authentication,
            refreshReason: .unauthorized
        )
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        let playbackPlan = plan(resource: resource)

        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))

        try await waitUntil(
            "401 did not request a source refresh",
            engine: engine,
            timeout: realAVFoundationProgressTimeout
        ) {
            events.snapshot.contains(.sourceRefreshRequired(
                attemptID: playbackPlan.attemptID,
                reason: .unauthorized
            ))
        }
        #expect(resource.requestCount == 1)
        _ = await execute(engine, .release(commandID: .init("release")))
    }

    @Test
    func credentialBearingFoundationErrorsCollapseToClosedFailures() {
        let usernameCanary = "foundation-user-canary"
        let tokenCanary = "foundation-token-canary"
        let url = URL(
            string: "https://source.invalid/audio?u=\(usernameCanary)&t=\(tokenCanary)"
        )!
        let error = NSError(
            domain: NSURLErrorDomain,
            code: URLError.secureConnectionFailed.rawValue,
            userInfo: [
                NSURLErrorFailingURLErrorKey: url,
                NSURLErrorFailingURLStringErrorKey: url.absoluteString,
            ]
        )

        let avFailure = DulcetApplePlaybackErrorSanitizer.avFoundationFailure(error)
        let sessionFailure = DulcetApplePlaybackErrorSanitizer.urlSessionFailure(error)

        #expect(avFailure == .tlsUntrusted)
        #expect(sessionFailure == .tlsUntrusted)
        let surfaced = String(reflecting: [avFailure, sessionFailure])
        #expect(!surfaced.contains(usernameCanary))
        #expect(!surfaced.contains(tokenCanary))
        #expect(!surfaced.contains("?"))
    }

    /// Each of AVFoundation's failures of an item's own media is the item's (spec §12.12). They
    /// are named here one by one, not read from the set under test, so a code dropped from that
    /// set fails its own case.
    @Test(arguments: [
        AVError.Code.decodeFailed.rawValue,
        AVError.Code.decoderNotFound.rawValue,
        AVError.Code.fileFormatNotRecognized.rawValue,
        AVError.Code.fileFailedToParse.rawValue,
        AVError.Code.failedToParse.rawValue,
        AVError.Code.undecodableMediaData.rawValue,
    ])
    func anItemsOwnMediaFailureCrossesAsUndecodable(code: Int) {
        let error = NSError(domain: AVFoundationErrorDomain, code: code)
        #expect(DulcetApplePlaybackErrorSanitizer.avFoundationFailure(error) == .undecodable)
    }

    /// The control for the cases above: the system's failures are not the item's.
    @Test(arguments: [
        AVError.Code.unknown.rawValue,
        // Media services were reset, and an operation interrupted: declared only for iOS-family
        // SDKs, so named here by their raw values, which every platform's error can carry.
        -11_819,
        AVError.Code.decoderTemporarilyUnavailable.rawValue,
        -11_847,
    ])
    func theSystemsOwnFailureStaysTheEngines(code: Int) {
        let error = NSError(domain: AVFoundationErrorDomain, code: code)
        #expect(DulcetApplePlaybackErrorSanitizer.avFoundationFailure(error) == .engine)
    }

    /// A wrapped error is read through `NSUnderlyingErrorKey`, outermost first and a bounded
    /// number of levels deep: an AVFoundation error wrapping a certificate failure is the
    /// connection's, one wrapping a decode failure is the item's, and a chain deeper than the
    /// bound is the engine's. Nothing of any of them crosses but the closed name. Unreachable
    /// today -- the item's bytes arrive only through the resource loader -- and pinned so it
    /// stays right if that changes.
    @Test
    func wrappedFailuresAreReadThroughToABound() {
        let canary = "wrapped-token-canary"
        func wrapping(_ inner: NSError) -> NSError {
            NSError(
                domain: AVFoundationErrorDomain,
                code: AVError.Code.unknown.rawValue,
                userInfo: [NSUnderlyingErrorKey: inner]
            )
        }
        func wrapped(_ inner: NSError, levels: Int) -> NSError {
            (0..<levels).reduce(inner) { error, _ in wrapping(error) }
        }
        let untrusted = NSError(
            domain: NSURLErrorDomain,
            code: URLError.serverCertificateUntrusted.rawValue,
            userInfo: [NSURLErrorFailingURLStringErrorKey: "https://source.invalid/audio?t=\(canary)"]
        )
        let timedOut = NSError(domain: NSURLErrorDomain, code: URLError.timedOut.rawValue)
        let undecodable = NSError(domain: AVFoundationErrorDomain, code: AVError.Code.decodeFailed.rawValue)
        let sanitize = DulcetApplePlaybackErrorSanitizer.avFoundationFailure

        #expect(sanitize(wrapping(untrusted)) == .tlsUntrusted)
        #expect(sanitize(wrapping(timedOut)) == .transport)
        #expect(sanitize(wrapping(undecodable)) == .undecodable)
        // Eight errors are read, the outermost included: the eighth is, the ninth is not.
        #expect(sanitize(wrapped(undecodable, levels: 7)) == .undecodable, "the deepest error read")
        #expect(sanitize(wrapped(undecodable, levels: 8)) == .engine, "one level past the bound")
        #expect(!String(reflecting: sanitize(wrapping(untrusted))).contains(canary))
    }

    #if os(macOS)
    @Test
    func macCoreAudioRoutesClassifyNoisyDisconnectsWithoutTreatingHDMIAsAnInterruption() {
        #expect(DulcetMacAudioRouteClassifier.kind(
            transportType: kAudioDeviceTransportTypeBuiltIn
        ) == .builtIn)
        #expect(DulcetMacAudioRouteClassifier.kind(
            transportType: kAudioDeviceTransportTypeUSB
        ) == .wired)
        #expect(DulcetMacAudioRouteClassifier.kind(
            transportType: kAudioDeviceTransportTypeBluetooth
        ) == .bluetooth)
        #expect(DulcetMacAudioRouteClassifier.kind(
            transportType: kAudioDeviceTransportTypeHDMI
        ) == .hdmi)
        #expect(DulcetMacAudioRouteClassifier.kind(
            transportType: kAudioDeviceTransportTypeAirPlay
        ) == .remote)
        #expect(DulcetMacAudioRouteClassifier.becomingNoisy(old: .wired, new: .builtIn))
        #expect(DulcetMacAudioRouteClassifier.becomingNoisy(old: .bluetooth, new: .builtIn))
        #expect(!DulcetMacAudioRouteClassifier.becomingNoisy(old: .hdmi, new: .builtIn))
    }
    #endif

    /// The core calls these three from the main actor while publishing and starting a track, so
    /// each must hand its work to the engine queue and return, never wait for that queue. The
    /// device evidence for the wait: Play on a downloaded album spent 2.1 s in main-thread hangs
    /// before sound, and every Pause hung too, with the engine queue busy in item teardown,
    /// audio-session activation and Now Playing calls at those moments.
    ///
    /// Holding the engine queue with an operation that cannot finish is what proves the point:
    /// each call returns while the queue is still held, and the effects land in call order once
    /// the queue drains.
    @Test
    func nowPlayingUpdatesReachTheEngineQueueWithoutWaitingForIt() async throws {
        // A serial queue held by one blocked operation wears the shape of a busy engine queue
        // while AVPlayer tears an item down, and is the reason these calls must not wait for it.
        let queue = DispatchQueue(label: "com.legitimateapps.dulcet.tests.occupied-engine")
        let mediaControls = RecordingSystemMediaControls()
        let engine = DulcetAVPlayerEngine(
            clock: ManualAVPlayerEngineClock(),
            usesAVFoundationMediaStack: false,
            systemMediaControls: mediaControls,
            queue: queue
        )
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let playbackPlan = plan(
            session: "async-updates",
            attempt: "async-updates-attempt",
            title: "Async updates"
        )
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: playbackPlan))
        engine.reportCurrentItemReadyForTesting(duration: 120, seekability: .seekable)
        let published = mediaControls.publications.count

        // Occupy the engine queue: an operation that cannot finish until this test lets it go.
        let hold = EngineQueueHold()
        let occupied = await hold.occupy(queue)
        #expect(occupied, "the negative control did not start: the engine queue was never held")

        let firstCapabilities = DulcetRemoteCommandCapabilities(allowsNext: true, allowsPrevious: true)
        let secondCapabilities = DulcetRemoteCommandCapabilities(allowsNext: false, allowsPrevious: false)
        let artwork = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])

        // Each call signals before the next one starts, so their queue order is this order. A
        // call that waits for the queue is recorded as a failure rather than hanging the suite.
        let returned = DispatchSemaphore(value: 0)
        let clockNow = ContinuousClock()
        let started = clockNow.now
        let calls = Task.detached { () -> Void in
            engine.updateRemoteCommandCapabilities(firstCapabilities, for: playbackPlan.playbackSessionID)
            returned.signal()
            engine.setNowPlayingArtwork(artwork, for: playbackPlan.playbackSessionID)
            returned.signal()
        }
        let bothReturned = waitForSignal(returned) && waitForSignal(returned)
        let elapsed = durationSeconds(started.duration(to: clockNow.now))
        #expect(bothReturned, "the calls waited \(formatSeconds(elapsed)) s on the occupied engine queue")
        #expect(mediaControls.publications.count == published,
                "nothing may publish until the occupied queue drains")

        hold.release()
        _ = await calls.value
        try await waitUntil(
            "the queued updates never published",
            engine: engine,
            timeout: 5
        ) {
            mediaControls.publications.count >= published + 2
        }
        let landed = Array(mediaControls.publications.dropFirst(published))
        #expect(landed.first?.remoteCapabilities == firstCapabilities,
                "the capability write lands first")
        #expect(landed.first?.artworkImageData == nil,
                "and it lands before the artwork that followed it")
        #expect(landed.last?.artworkImageData == artwork, "the artwork lands after it")
        #expect(landed.last?.remoteCapabilities == firstCapabilities)
        #expect(engine.holdsArtworkForTesting(playbackPlan.playbackSessionID))

        // The same holds once the queue is free: a later write still lands, and a withdrawal
        // issued from outside the queue is still honoured.
        engine.updateRemoteCommandCapabilities(secondCapabilities, for: playbackPlan.playbackSessionID)
        try await waitUntil("the post-drain capability write never published", engine: engine, timeout: 5) {
            mediaControls.publications.last?.remoteCapabilities == secondCapabilities
        }

        // The third call the core makes from there, a paused-selection withdrawal.
        let next = plan(session: "async-next", attempt: "async-next-attempt", title: "Next")
        let selection = DulcetSystemNowPlayingState(
            sessionID: next.playbackSessionID,
            metadata: next.metadata,
            duration: 90,
            position: 0,
            rate: 0,
            isPlaying: false,
            seekability: .unknown,
            remoteCapabilities: .init(allowsNext: true),
            artworkImageData: Data([7])
        )
        #expect(engine.presentPausedSelection(selection, attemptID: next.attemptID))
        #expect(engine.holdsArtworkForTesting(next.playbackSessionID))
        let occupiedAgain = await hold.occupy(queue)
        #expect(occupiedAgain, "the negative control did not hold the engine queue again")
        let withdrew = DispatchSemaphore(value: 0)
        let withdrawal = Task.detached { () -> Void in
            engine.withdrawPausedSelection(for: next.attemptID)
            withdrew.signal()
        }
        let withdrawalReturned = waitForSignal(withdrew)
        #expect(withdrawalReturned, "the withdrawal waited on the occupied engine queue")
        hold.release()
        _ = await withdrawal.value
        try await waitUntil("the queued withdrawal never landed", engine: engine, timeout: 5) {
            !engine.holdsArtworkForTesting(next.playbackSessionID)
        }
    }
}

/// A serial queue held by one operation that cannot finish until the test lets it go: the shape
/// of a busy engine queue while AVPlayer tears an item down or the audio session activates.
private final class EngineQueueHold: @unchecked Sendable {
    private let held = DispatchSemaphore(value: 0)

    /// Return true only when the hold really started, which a queue that never took the
    /// operation would otherwise hide.
    func occupy(_ queue: DispatchQueue) async -> Bool {
        await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
            let started = DispatchSemaphore(value: 0)
            queue.async {
                started.signal()
                self.held.wait()
            }
            DispatchQueue.global(qos: .userInitiated).async {
                continuation.resume(returning: started.wait(timeout: .now() + 5) == .success)
            }
        }
    }

    func release() { held.signal() }
}

extension SharedSystemCenterTests {
    /// The engine through the real controls, reading what the system actually holds.
    @Suite
    struct AVPlayerEngineSystemCenterTests {
        @Test @MainActor
        func lateDurationEnablesTheSystemScrubberWithoutAnArtworkRefresh() async {
            let engine = DulcetAVPlayerEngine(
                clock: ManualAVPlayerEngineClock(), usesAVFoundationMediaStack: false,
                systemMediaControls: DulcetPlatformSystemMediaControls()
            )
            let center = MPNowPlayingInfoCenter.default()
            let commands = MPRemoteCommandCenter.shared()
            let events = PlaybackEventRecorder()
            engine.setEventListener { events.append($0) }
            _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
            engine.reportCurrentItemReadyForTesting(duration: nil, seekability: .unknown)
            #expect(center.nowPlayingInfo?[MPMediaItemPropertyPlaybackDuration] == nil)
            #expect(!commands.changePlaybackPositionCommand.isEnabled)
            engine.reportCurrentItemDurationForTesting(60, seekability: .seekable)
            #expect(center.nowPlayingInfo?[MPMediaItemPropertyPlaybackDuration] as? Double == 60)
            #expect(commands.changePlaybackPositionCommand.isEnabled)
            #expect(events.snapshot.contains {
                if case let .observationResynced(_, snapshot) = $0 {
                    return snapshot.seekability == .seekable && snapshot.duration == 60
                }
                return false
            }, "the core's command router must receive updated seekability too")
            #expect(center.nowPlayingInfo?[MPMediaItemPropertyArtwork] == nil,
                    "duration and scrubber do not depend on an artwork callback")
            _ = await execute(engine, .release(commandID: .init("release")))
        }

        @Test @MainActor
        func aColdPreparePublishesBeforeReadinessAndProgressRestoresAnEvictedEntry() async {
            let clock = ManualAVPlayerEngineClock()
            let engine = DulcetAVPlayerEngine(
                clock: clock, usesAVFoundationMediaStack: false,
                systemMediaControls: DulcetPlatformSystemMediaControls()
            )
            let center = MPNowPlayingInfoCenter.default()
            _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
            #expect(center.nowPlayingInfo?[MPMediaItemPropertyTitle] as? String == "Playback fixture",
                    "slow media and missing artwork must not delay publication")
            engine.reportCurrentItemReadyForTesting(duration: 60, seekability: .seekable)
            _ = await execute(engine, .play(commandID: .init("play")))
            center.nowPlayingInfo = nil
            clock.tick(isPlaying: true, mediaPosition: 0.5, monotonicUptimeNanoseconds: 500_000_000)
            #expect(center.nowPlayingInfo?[MPMediaItemPropertyTitle] as? String == "Playback fixture")
            #expect(center.nowPlayingInfo?[MPMediaItemPropertyPlaybackDuration] as? Double == 60)
            _ = await execute(engine, .release(commandID: .init("release")))
        }

        @Test
        func mediaPlayerCommandCenterExposesOnlyTheV1CommandSet() {
            let controls = DulcetPlatformSystemMediaControls()
            let center = MPRemoteCommandCenter.shared()
            controls.publish(DulcetSystemNowPlayingState(
                sessionID: .init("session"),
                metadata: .init(title: "Fixture"),
                duration: 60,
                position: 10,
                rate: 1,
                isPlaying: true,
                seekability: .seekable,
                remoteCapabilities: .init(
                    allowsNext: true,
                    allowsPrevious: true,
                    allowsRating: true,
                    allowsFavourite: true
                )
            ))

            #expect(center.playCommand.isEnabled)
            #expect(center.pauseCommand.isEnabled)
            #expect(center.togglePlayPauseCommand.isEnabled)
            #expect(center.nextTrackCommand.isEnabled)
            #expect(center.previousTrackCommand.isEnabled)
            #expect(center.changePlaybackPositionCommand.isEnabled)
            // Favourites and ratings are unbuilt, so the command centre must not offer them even
            // when a caller claims the capability: a lock-screen heart that does nothing is worse
            // than none.
            #expect(!center.ratingCommand.isEnabled)
            #expect(!center.likeCommand.isEnabled)
            #expect(!center.stopCommand.isEnabled)
            #expect(!center.changePlaybackRateCommand.isEnabled)
            #expect(!center.changeRepeatModeCommand.isEnabled)
            #expect(!center.changeShuffleModeCommand.isEnabled)
            #expect(!center.skipForwardCommand.isEnabled)
            #expect(!center.skipBackwardCommand.isEnabled)
            #expect(!center.seekForwardCommand.isEnabled)
            #expect(!center.seekBackwardCommand.isEnabled)
            #expect(!center.enableLanguageOptionCommand.isEnabled)
            #expect(!center.disableLanguageOptionCommand.isEnabled)
            controls.clear()
        }
    }
}

/// The core router enters MainActor, whose observation callbacks can reenter the engine. Prove
/// that the engine queue can service work while routing, without hanging the test on an actual
/// main/engine queue inversion. Thread.isMainThread alone cannot detect an inline dispatch sync.
private final class ReentrantRemoteCommandRouter: DulcetRemotePlaybackCommandRouting, Sendable {
    let queue: DispatchQueue
    init(queue: DispatchQueue) { self.queue = queue }
    func handleRemotePlaybackCommand(_ command: DulcetRemotePlaybackCommand) -> Bool {
        let serviced = DispatchSemaphore(value: 0)
        queue.async { serviced.signal() }
        return serviced.wait(timeout: .now() + 1) == .success
    }
}

/// True when the signal arrived within 2 s. A call that waits for the occupied engine queue waits
/// until the test releases it, which comes only after this, so the budget can be generous enough
/// for a loaded test host to schedule the calling task and still tell the two apart.
/// Synchronous on purpose: no async context may block on a semaphore.
private func waitForSignal(_ semaphore: DispatchSemaphore) -> Bool {
    semaphore.wait(timeout: .now() + 2) == .success
}

private func execute(
    _ engine: DulcetAVPlayerEngine,
    _ command: DulcetPlaybackCommand
) async -> DulcetPlaybackCommandOutcome {
    await withCheckedContinuation { continuation in
        engine.execute(command) { continuation.resume(returning: $0) }
    }
}

/// nil when no overlap was active, in which case the command did not run.
private func executeDuringOverlap(
    _ engine: DulcetAVPlayerEngine,
    _ command: DulcetPlaybackCommand
) async -> DulcetPlaybackCommandOutcome? {
    await withCheckedContinuation { continuation in
        let ran = engine.executeDuringOverlapForTesting(command) { continuation.resume(returning: $0) }
        if !ran { continuation.resume(returning: nil) }
    }
}

private typealias CrossfadeState = (incomingRate: Float, outgoingRate: Float,
                                    incomingVolume: Float, outgoingVolume: Float,
                                    outgoingPosition: Double, rampDuration: TimeInterval)

private struct CrossfadeObservationStarved: Error, CustomStringConvertible {
    let description: String
}

private func retryCrossfadeAfterStarvation(_ scenario: () async throws -> Void) async throws {
    do {
        try await scenario()
    } catch is CrossfadeObservationStarved {
        try await scenario()
    }
}

private struct CrossfadeObservationWindow {
    let outgoing: DulcetPlaybackAttemptID
    let incoming: DulcetPlaybackAttemptID
    let start: TimeInterval
    let end: TimeInterval

    /// The real players can advance through the fade while the test receives neither an
    /// overlap poll nor an outgoing position sample. Project the window at 1x from the last
    /// pre-boundary sample, then require both the poll gap and progress after the handover.
    /// A media sample gap alone can also occur when the engine is broken.
    func starvation(events: [DulcetPlaybackEvent], pollTimes: [TimeInterval]) -> String? {
        guard let endIndex = events.firstIndex(where: {
            if case let .endedNaturally(id, _) = $0 { id == outgoing } else { false }
        }), events.dropFirst(endIndex + 1).first == .advancedToPreloaded(
            oldAttemptID: outgoing, newAttemptID: incoming
        ) else { return nil }

        var anchor: (position: TimeInterval, uptime: TimeInterval)?
        for event in events.prefix(endIndex) where event.attemptID == outgoing {
            switch event {
            case let .positionChanged(_, position, time):
                if position >= start && position < end { return nil }
                if position < start { anchor = (position, Double(time.uptimeNanoseconds) / 1e9) }
            case .buffering, .paused, .seekCompleted:
                anchor = nil
            default:
                break
            }
        }
        guard let anchor else { return nil }
        let windowStart = anchor.uptime + (start - anchor.position)
        let windowEnd = anchor.uptime + (end - anchor.position)
        guard let gap = zip(pollTimes, pollTimes.dropFirst()).first(where: {
            $0.0 <= windowStart && $0.1 >= windowEnd
        }), let resumedAt = events.dropFirst(endIndex + 2).lazy.compactMap({ event -> TimeInterval? in
            guard case let .positionChanged(id, _, time) = event, id == incoming else { return nil }
            return Double(time.uptimeNanoseconds) / 1e9
        }).first, resumedAt >= windowEnd else { return nil }
        return "DULCET_CROSSFADE_OBSERVATION_STARVED; poll_gap_seconds=\(formatSeconds(gap.1 - gap.0)); " +
            "missed_media_window=\(start)..<\(end); last_outgoing_position=\(formatSeconds(anchor.position))"
    }
}

/// Return the first matching read. A second read could race the end of the overlap.
private func waitForCrossfadeState(
    _ failure: String,
    engine: DulcetAVPlayerEngine,
    timeout: TimeInterval = 30,
    events: PlaybackEventRecorder,
    window: CrossfadeObservationWindow,
    where predicate: @escaping @Sendable (CrossfadeState) -> Bool
) async throws -> CrossfadeState {
    let observed = ObservedCrossfadeState()
    let clock = ContinuousClock()
    let started = clock.now
    if try await pollUntil(deadline: started.advanced(by: .seconds(timeout)), condition: {
        let state = engine.crossfadeStateForTesting()
        observed.record(state)
        guard let state, predicate(state) else { return false }
        observed.set(state)
        return true
    }) {
        return try #require(observed.value)
    }

    let snapshot = events.snapshot
    if let starvation = window.starvation(events: snapshot, pollTimes: observed.pollTimes) {
        let diagnostic = "\(starvation); \(failure); \(observed.diagnostic)"
        print(diagnostic)
        throw CrossfadeObservationStarved(description: diagnostic)
    }
    let diagnostic = await waitFailureDiagnostic(
        failure, engine: engine, waitBudget: timeout, waited: durationSeconds(started.duration(to: clock.now))
    )
    return try #require(observed.value,
        Comment(rawValue: "\(diagnostic); media_state=crossfade_samples=\(observed.diagnostic) events=\(snapshot)"))
}

private final class ObservedCrossfadeState: @unchecked Sendable {
    private let lock = NSLock()
    private var state: CrossfadeState?
    private var pollUptimes: [TimeInterval] = []
    private var overlapSamples = 0
    private var firstSample: String?
    private var recentSamples: [String] = []
    var value: CrossfadeState? { lock.withLock { state } }
    var pollTimes: [TimeInterval] { lock.withLock { pollUptimes } }
    func set(_ newValue: CrossfadeState) { lock.withLock { if state == nil { state = newValue } } }
    func record(_ sample: CrossfadeState?) {
        lock.withLock {
            pollUptimes.append(Double(DispatchTime.now().uptimeNanoseconds) / 1e9)
            guard let sample else { return }
            overlapSamples += 1
            let description = "incomingRate=\(sample.incomingRate),outgoingRate=\(sample.outgoingRate),incomingGain=\(sample.incomingVolume),outgoingGain=\(sample.outgoingVolume),outgoingPosition=\(sample.outgoingPosition)"
            if firstSample == nil { firstSample = description }
            recentSamples.append(description)
            if recentSamples.count > 8 { recentSamples.removeFirst() }
        }
    }
    var diagnostic: String {
        lock.withLock { "polls=\(pollUptimes.count) overlap=\(overlapSamples) first=\(firstSample ?? "none") recent=\(recentSamples)" }
    }
}

// This budget is deliberately opt-in. Only waits driven by real AVFoundation loading, readyToPlay,
// or advancing media time use it; ordinary engine-event waits retain the 20-second default below.
// Run 33301231544 measured unrelated passing siblings at 28.139s and 10.789s, and the real custom-
// loader test at 8.859s, while this suite's first readiness wait failed after 29.662s on its former
// 20-second budget. Sixty seconds gives that measured contention headroom without changing what
// passes.
//
// The deadline keeps its teeth: if AVFoundation never requests the resource, never becomes ready,
// or media time never advances, the condition never becomes true and the test still fails, just
// later. On failure the queue probe below says whether the engine queue itself could service work.
private let realAVFoundationProgressTimeout: TimeInterval = 60

// Used as a pass/fail gate, not as a diagnostic, so it is deliberately far longer than the one
// second `waitFailureDiagnostic` spends classifying an already-failed wait. See the call site.
private let blockedQueueProbeTimeout: TimeInterval = 5

/// `mediaState`, when given, is appended to a failure. A responsive engine queue says only that
/// the engine could have acted; for a wait on real media time it cannot say whether media time
/// moved, and without that a frozen player clock reads exactly like an engine that ignored one.
private func requireEngineQueueDrain(_ engine: DulcetAVPlayerEngine) async throws {
    let liveness = await engine.probeQueueLivenessForTesting()
    let responsive: Bool
    switch liveness {
    case .responsive: responsive = true
    case .notResponsive: responsive = false
    }
    try #require(responsive, "The engine queue must process the preceding audio-session event")
}

private func waitUntil(
    _ failure: String,
    engine: DulcetAVPlayerEngine,
    timeout: TimeInterval = 20,
    mediaState: (@Sendable () -> String)? = nil,
    condition: @escaping @Sendable () -> Bool
) async throws {
    let clock = ContinuousClock()
    let started = clock.now
    if try await pollUntil(deadline: started.advanced(by: .seconds(timeout)), condition: condition) {
        return
    }

    var diagnostic = await waitFailureDiagnostic(
        failure,
        engine: engine,
        waitBudget: timeout,
        waited: durationSeconds(started.duration(to: clock.now))
    )
    if let mediaState {
        diagnostic += "; media_state=\(mediaState())"
    }
    #expect(Bool(false), Comment(rawValue: diagnostic))
}

private func pollUntil(
    deadline: ContinuousClock.Instant,
    condition: @Sendable () -> Bool
) async throws -> Bool {
    // A second evaluation after a match could miss a state that held only briefly.
    while ContinuousClock.now < deadline {
        if condition() { return true }
        try await Task.sleep(for: .milliseconds(20))
    }
    return condition()
}

private func waitFailureDiagnostic(
    _ failure: String,
    engine: DulcetAVPlayerEngine,
    waitBudget: TimeInterval,
    waited: TimeInterval,
    queueProbeTimeout: TimeInterval = 1
) async -> String {
    let liveness = await engine.probeQueueLivenessForTesting(timeout: queueProbeTimeout)
    return classifiedWaitFailureDiagnostic(
        failure,
        waitBudget: waitBudget,
        waited: waited,
        queueProbeTimeout: queueProbeTimeout,
        liveness: liveness
    )
}

private func classifiedWaitFailureDiagnostic(
    _ failure: String,
    waitBudget: TimeInterval,
    waited: TimeInterval,
    queueProbeTimeout: TimeInterval,
    liveness: DulcetAVPlayerEngineQueueLiveness
) -> String {
    let classification: [String]
    switch liveness {
    case .responsive:
        classification = [
            "failure_classification=DULCET_EXPECTATION_NOT_EMITTED",
            "cause=expected condition was not emitted despite a responsive engine queue",
        ]
    case .notResponsive:
        classification = [
            "failure_classification=DULCET_COREAUDIO_HOST_OVERLOAD",
            "cause=CoreAudio/host overload prevented the engine queue from servicing its liveness probe",
            "probe_timeout_seconds=\(formatSeconds(queueProbeTimeout))",
            "overload_evidence=engine queue not responsive; CoreAudio signature=HALC_ProxyIOContext::IOWorkLoop: skipping cycle due to overload",
        ]
    }

    return ([
        failure,
        "wait_budget_seconds=\(formatSeconds(waitBudget))",
        "waited_seconds=\(formatSeconds(waited))",
    ] + classification + [liveness.diagnosticDescription]).joined(separator: "; ")
}

private func durationSeconds(_ duration: Duration) -> TimeInterval {
    let components = duration.components
    return TimeInterval(components.seconds) +
        TimeInterval(components.attoseconds) / 1_000_000_000_000_000_000
}

private func formatSeconds(_ seconds: TimeInterval) -> String {
    String(format: "%.3f", seconds)
}

private func plan(
    resource: any DulcetPlaybackResourceLoading = InMemoryPlaybackResource(
        data: makePCMWave(duration: 2)
    ),
    deliveryProtocol: DulcetPlaybackDeliveryProtocol = .httpProgressive,
    expectedContainer: DulcetAudioContainer = .wav,
    session: String = "session",
    attempt: String = "attempt",
    title: String = "Playback fixture"
) -> DulcetPlaybackPlan {
    DulcetPlaybackPlan(
        playbackSessionID: .init(session),
        attemptID: .init(attempt),
        deliveryProtocol: deliveryProtocol,
        expectedContainer: expectedContainer,
        resource: resource,
        metadata: .init(title: title, artist: "Dulcet Tests")
    )
}

private final class SuspendedPlaybackResource: DulcetPlaybackResourceLoading, @unchecked Sendable {
    private let lock = NSLock()
    private var pending: [(
        DulcetPlaybackResourceLoadRequest,
        @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    )] = []
    private var data: Data?
    private var requests = 0

    var description: String { "SuspendedPlaybackResource(<redacted>)" }

    var requestCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return requests
    }

    func load(
        _ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        lock.lock()
        requests += 1
        if let data {
            lock.unlock()
            complete(request, from: data, completion: completion)
        } else {
            pending.append((request, completion))
            lock.unlock()
        }
        return InMemoryPlaybackOperation()
    }

    func resume(with data: Data) {
        lock.lock()
        self.data = data
        let pending = pending
        self.pending.removeAll()
        lock.unlock()
        pending.forEach { request, completion in
            complete(request, from: data, completion: completion)
        }
    }

    private func complete(
        _ request: DulcetPlaybackResourceLoadRequest,
        from data: Data,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) {
        let start = min(Int(request.range.start), data.count)
        let end = min(Int(request.range.endInclusive) + 1, data.count)
        completion(.loaded(
            data: start < end ? data.subdata(in: start..<end) : Data(),
            contentInformation: .init(
                contentLength: Int64(data.count),
                supportsByteRanges: true
            )
        ))
    }
}

private final class FailingPlaybackResource: DulcetPlaybackResourceLoading, @unchecked Sendable {
    private let error: DulcetPlaybackFailure
    private let refreshReason: DulcetPlaybackSourceRefreshReason?
    private let lock = NSLock()
    private var requests = 0

    init(error: DulcetPlaybackFailure, refreshReason: DulcetPlaybackSourceRefreshReason?) {
        self.error = error
        self.refreshReason = refreshReason
    }

    var description: String { "FailingPlaybackResource(<redacted>)" }

    var requestCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return requests
    }

    func load(
        _ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        lock.lock()
        requests += 1
        lock.unlock()
        completion(.failed(error: error, refreshReason: refreshReason))
        return InMemoryPlaybackOperation()
    }
}

private final class RecordingOpeningSilence: DulcetOpeningSilencing, @unchecked Sendable {
    private let lock = NSLock()
    private var playing = false
    private var started = 0
    var isPlaying: Bool { lock.withLock { playing } }
    var begins: Int { lock.withLock { started } }
    func begin() { lock.withLock { if !playing { playing = true; started += 1 } } }
    func end() { lock.withLock { playing = false } }
}

private final class RecordingSystemMediaControls: DulcetSystemMediaControlling,
    @unchecked Sendable {
    private let lock = NSLock()
    private let ordering: PlaybackSystemOrderingRecorder?
    private var handler: (@Sendable (DulcetRemotePlaybackCommand) -> Bool)?
    private var publicationStorage: [DulcetSystemNowPlayingState] = []
    private var transportStorage: [(DulcetPlaybackSessionID, TimeInterval, Double, Bool)] = []

    init(ordering: PlaybackSystemOrderingRecorder? = nil) {
        self.ordering = ordering
    }

    var publications: [DulcetSystemNowPlayingState] {
        lock.lock()
        defer { lock.unlock() }
        return publicationStorage
    }

    var transportPlayingStates: [Bool] {
        lock.lock()
        defer { lock.unlock() }
        return transportStorage.map { $0.3 }
    }

    var transports: [(DulcetPlaybackSessionID, TimeInterval, Double, Bool)] {
        lock.lock()
        defer { lock.unlock() }
        return transportStorage
    }

    func setCommandHandler(
        _ handler: (@Sendable (DulcetRemotePlaybackCommand) -> Bool)?
    ) {
        lock.lock()
        self.handler = handler
        lock.unlock()
    }

    func publish(_ state: DulcetSystemNowPlayingState) {
        lock.lock()
        publicationStorage.append(state)
        lock.unlock()
        ordering?.append(.metadata(state.metadata.title))
    }

    func updateTransport(
        sessionID: DulcetPlaybackSessionID,
        position: TimeInterval,
        rate: Double,
        isPlaying: Bool
    ) {
        lock.lock()
        transportStorage.append((sessionID, position, rate, isPlaying))
        lock.unlock()
    }

    private var clearStorage = 0

    var clearCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return clearStorage
    }

    func clear() {
        lock.lock()
        clearStorage += 1
        lock.unlock()
    }

    func send(_ command: DulcetRemotePlaybackCommand) -> Bool {
        lock.lock()
        let handler = handler
        lock.unlock()
        return handler?(command) ?? false
    }
}

private final class RecordingRemoteCommandRouter: DulcetRemotePlaybackCommandRouting,
    @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [DulcetRemotePlaybackCommand] = []

    var commands: [DulcetRemotePlaybackCommand] {
        lock.lock()
        defer { lock.unlock() }
        return storage
    }

    func handleRemotePlaybackCommand(_ command: DulcetRemotePlaybackCommand) -> Bool {
        lock.lock()
        storage.append(command)
        lock.unlock()
        return true
    }
}

private enum PlaybackSystemOrderingEntry: Equatable, Sendable {
    case event(DulcetPlaybackEvent)
    case metadata(String)
}

private final class PlaybackSystemOrderingRecorder: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [PlaybackSystemOrderingEntry] = []

    var snapshot: [PlaybackSystemOrderingEntry] {
        lock.lock()
        defer { lock.unlock() }
        return storage
    }

    func append(_ entry: PlaybackSystemOrderingEntry) {
        lock.lock()
        storage.append(entry)
        lock.unlock()
    }

    func reset() {
        lock.lock()
        storage.removeAll()
        lock.unlock()
    }
}

private final class InMemoryPlaybackResource: DulcetPlaybackResourceLoading, @unchecked Sendable {
    private var bytes: UInt64 = 0
    var receivedPlaybackBytes: UInt64 { lock.withLock { bytes } }
    func noteDelivery() { lock.withLock { bytes += 1 } }
    private let data: Data
    private let lock = NSLock()
    private var storage: [DulcetPlaybackResourceLoadRequest] = []

    init(data: Data) {
        self.data = data
    }

    var description: String { "InMemoryPlaybackResource(<redacted>)" }

    var requests: [DulcetPlaybackResourceLoadRequest] {
        lock.lock()
        defer { lock.unlock() }
        return storage
    }

    func load(
        _ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        lock.lock()
        storage.append(request)
        lock.unlock()
        let start = min(Int(request.range.start), data.count)
        let end = min(Int(request.range.endInclusive) + 1, data.count)
        let body = start < end ? data.subdata(in: start..<end) : Data()
        completion(.loaded(
            data: body,
            contentInformation: .init(
                contentLength: Int64(data.count),
                supportsByteRanges: true
            )
        ))
        return InMemoryPlaybackOperation()
    }
}

private final class InMemoryPlaybackOperation: DulcetPlaybackResourceLoadOperation,
    @unchecked Sendable {
    func cancel() {}
}

#if os(macOS)
private struct LoopbackHTTPRequest: Sendable {
    let rangeHeader: String?
}

private final class LoopbackRangeHTTPServer: @unchecked Sendable {
    private let audio: Data
    private let listener: NWListener
    private let queue = DispatchQueue(label: "com.legitimateapps.dulcet.tests.http-range-server")
    private let lock = NSLock()
    private var requestStorage: [LoopbackHTTPRequest] = []

    var url: URL {
        URL(string: "http://127.0.0.1:\(listener.port!.rawValue)/tone.mp3")!
    }

    init(audio: Data) throws {
        self.audio = audio
        listener = try NWListener(using: .tcp, on: .any)
        let startup = LoopbackHTTPServerStartup()
        listener.stateUpdateHandler = { state in
            switch state {
            case .ready:
                startup.complete()
            case let .failed(error):
                startup.complete(error: error)
            default:
                break
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            self?.accept(connection)
        }
        listener.start(queue: queue)
        guard startup.wait(timeout: 5) else {
            listener.cancel()
            throw LoopbackHTTPServerError.startupTimedOut
        }
        if let error = startup.error {
            listener.cancel()
            throw error
        }
        guard listener.port != nil else {
            listener.cancel()
            throw LoopbackHTTPServerError.missingPort
        }
    }

    var requests: [LoopbackHTTPRequest] {
        lock.lock()
        defer { lock.unlock() }
        return requestStorage
    }

    func stop() {
        listener.cancel()
    }

    private func accept(_ connection: NWConnection) {
        connection.start(queue: queue)
        receive(from: connection, accumulated: Data())
    }

    private func receive(from connection: NWConnection, accumulated: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) {
            [weak self, weak connection] data, _, isComplete, error in
            guard let self, let connection else { return }
            var requestData = accumulated
            if let data { requestData.append(data) }
            if requestData.range(of: Data("\r\n\r\n".utf8)) != nil {
                respond(to: connection, requestData: requestData)
            } else if error != nil || isComplete {
                connection.cancel()
            } else {
                receive(from: connection, accumulated: requestData)
            }
        }
    }

    private func respond(to connection: NWConnection, requestData: Data) {
        let request = String(decoding: requestData, as: UTF8.self)
        let rangeHeader = request
            .split(separator: "\r\n")
            .first { $0.lowercased().hasPrefix("range:") }
            .map { String($0.dropFirst("range:".count)).trimmingCharacters(in: .whitespaces) }
        lock.lock()
        requestStorage.append(LoopbackHTTPRequest(rangeHeader: rangeHeader))
        lock.unlock()

        let bounds = requestedBounds(from: rangeHeader)
        let body = audio.subdata(in: bounds.start..<(bounds.endInclusive + 1))
        let status = rangeHeader == nil ? "200 OK" : "206 Partial Content"
        var headers = [
            "HTTP/1.1 \(status)",
            audio.starts(with: Data("fLaC".utf8)) ? "Content-Type: audio/flac" : "Content-Type: audio/mpeg",
            "Content-Length: \(body.count)",
            "Accept-Ranges: bytes",
            "Connection: close",
        ]
        if rangeHeader != nil {
            headers.append(
                "Content-Range: bytes \(bounds.start)-\(bounds.endInclusive)/\(audio.count)"
            )
        }
        var response = Data((headers.joined(separator: "\r\n") + "\r\n\r\n").utf8)
        response.append(body)
        connection.send(content: response, completion: .contentProcessed { _ in
            connection.cancel()
        })
    }

    private func requestedBounds(from rangeHeader: String?) -> (start: Int, endInclusive: Int) {
        guard let rangeHeader,
              rangeHeader.lowercased().hasPrefix("bytes="),
              let separator = rangeHeader.firstIndex(of: "-") else {
            return (0, audio.count - 1)
        }
        let startText = rangeHeader[rangeHeader.index(rangeHeader.startIndex, offsetBy: 6)..<separator]
        let endText = rangeHeader[rangeHeader.index(after: separator)...]
        let start = min(Int(startText) ?? 0, audio.count - 1)
        let requestedEnd = Int(endText) ?? (audio.count - 1)
        return (start, min(max(start, requestedEnd), audio.count - 1))
    }
}

private final class LoopbackHTTPServerStartup: @unchecked Sendable {
    private let lock = NSLock()
    private let semaphore = DispatchSemaphore(value: 0)
    private var completed = false
    private var errorStorage: Error?

    var error: Error? {
        lock.lock()
        defer { lock.unlock() }
        return errorStorage
    }

    func complete(error: Error? = nil) {
        lock.lock()
        guard !completed else {
            lock.unlock()
            return
        }
        completed = true
        errorStorage = error
        lock.unlock()
        semaphore.signal()
    }

    func wait(timeout: TimeInterval) -> Bool {
        semaphore.wait(timeout: .now() + timeout) == .success
    }
}

private enum LoopbackHTTPServerError: Error {
    case startupTimedOut
    case missingPort
    case missingFixture
}

private func loopbackResponse(
    from url: URL,
    range: String?
) async throws -> (data: Data, response: HTTPURLResponse) {
    var request = URLRequest(url: url)
    if let range {
        request.setValue(range, forHTTPHeaderField: "Range")
    }
    let configuration = URLSessionConfiguration.ephemeral
    configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
    configuration.urlCache = nil
    let (data, response) = try await URLSession(configuration: configuration).data(for: request)
    guard let response = response as? HTTPURLResponse else {
        throw URLError(.badServerResponse)
    }
    return (data, response)
}

private func navidromeReferenceMP3Fixture() throws -> Data {
    guard let url = Bundle.module.url(
        forResource: "navidrome-reference",
        withExtension: "mp3",
        subdirectory: "Fixtures"
    ) else {
        throw LoopbackHTTPServerError.missingFixture
    }
    return try Data(contentsOf: url, options: .mappedIfSafe)
}

private final class LoopbackHTTPPlaybackResource: DulcetPlaybackResourceLoading,
    DulcetPlaybackRequestAuthorizing, DulcetPlaybackResponseValidating,
    DulcetPlaybackRedirectEvaluating, @unchecked Sendable {
    private let url: URL
    lazy var resource = DulcetURLSessionPlaybackResource(
        expectedContainer: container,
        authorizer: self,
        validator: self,
        redirectEvaluator: self
    )

    let container: DulcetAudioContainer
    init(url: URL, container: DulcetAudioContainer = .mp3) {
        self.container = container
        self.url = url
    }

    var description: String { "LoopbackHTTPPlaybackResource(<redacted>)" }

    func load(
        _ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        resource.load(request, completion: completion)
    }

    func authorize(
        range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (
            Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>
        ) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        var request = URLRequest(url: url)
        request.setValue("bytes=\(range.start)-\(range.endInclusive)", forHTTPHeaderField: "Range")
        completion(.success(DulcetPlaybackAuthorizedRequest(request: request)))
        return InMemoryPlaybackOperation()
    }

    func validate(
        response: DulcetPlaybackHTTPResponse,
        expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange,
        requiresAudioSignature: Bool
    ) -> DulcetPlaybackResponseValidation {
        guard response.statusCode == 206,
              response.contentType?.lowercased() == (container == .flac ? "audio/flac" : "audio/mpeg"),
              !response.body.isEmpty,
              response.body.count <= requestedRange.length,
              let totalText = response.contentRange?.split(separator: "/").last,
              let totalLength = Int64(totalText),
              !requiresAudioSignature || response.body.starts(with: Data((container == .flac ? "fLaC" : "ID3").utf8)) else {
            return .rejected(error: .protocolViolation, refreshReason: .validationFailed)
        }
        return .accepted(
            contentInformation: .init(contentLength: totalLength, supportsByteRanges: true)
        )
    }

    func evaluate(
        sourceURL: URL,
        proposedURL: URL,
        redirectsAlreadyFollowed: Int
    ) -> DulcetPlaybackRedirectDecision {
        .reject(.transport)
    }
}

private func makeMP3Tone() -> Data {
    Data(
        base64Encoded: """
        SUQzBAAAAAAAI1RTU0UAAAAPAAADTGF2ZjYyLjEyLjEwMgAAAAAAAAAAAAAA/+M4wAAAAAAAAAAAAEluZm8AAAAPAAAAHgAACUgAHx8fJiYmLi4uNjY2Nj4+PkVFRU1NTU1VVVVdXV1kZGRkbGxsdHR0fHx8fIODg4uLi5OTk5Obm5uioqKqqqqqsrKyurq6wcHBwcnJydHR0dnZ2dng4ODo6Ojw8PDw+Pj4////AAAAAExhdmM2Mi4yOAAAAAAAAAAAAAAAACQCwAAAAAAAAAlI/Z1OtAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/+MYxAAMSJKUeU8AAAQJKAL3ve973vSlKUpSlL3u/f337xKp8t4t4m4uZc1WGxACAYrB9//+U9/R/gQ5z/QqJoc4WcQ3/GVE/+MYxAkO8PKQAZRQACo5Qhb/Bt4P1A9yADKiJOAfEwHMjrA71MPfAlAKgKisIoRX/5CPR6RD4fAr/hIGhKEgauAgACHD/76v/+MYxAgMkJaOedUAAv//UpJ0hyhZQW6ANVQAwMEHEWN0wV/2BMp+7//+1d/0sXZ9WUq1///e2mr///fVSoGATChjLmDULzq6/+MYxBAK0KYwAAa8RAw3hfTfVtzNFwScwtwTjA+APKAFk2y6yQqw1ioAC2iX4SJwBH3sQ3MEAKMURnPYubN3RNMQgKAwRlrF/+MYxB8MYKJMeAC6QABncMRP////o/1f/Z//2//+nuoYAAADAW7/L//c7FndVtGQDnR0JowGlEDABB0KgC6SjA37eyT0T////+MYxCgMiKJWWA48YP/R/////d7///TVFAAGGAog/1//wsSdFrSgxcU3kMRhLPB7XNqA1Aw3DwIr3dOAojKu7//o////9v///+MYxDAMKKJSWBY6YHL///hhlagDjpyGAaAyYHQKxhaivm0xVGZ1oiphOAqGB6BOYDgCxmMBhpgMPxr///izTUFgMCmEC5hZ/+MYxDoLIKY0AAewSLGLQZgljtGYpw0Y14uRgZA3gUCgRgDpnjwAKZzNb9X///glbSDJboxoQ0gU6pIw5gZTghOJNIgEUFDD/+MYxEgKyKY0AAb8RAsEgYC4AIVAFQ8WywrX//////////SqAsHwS+HJE9SCMAANGBOEuZBygJiOg6mA8AsYAIAKARdjjvxL/+MYxFcMiKY0AAa8RPn/////////o9EYYCgD6RFRmhQIYBASIDB8wIwnDHmUoMQcHYwFgFy/0Azz8xaW90//9jv///+tB4IA/+MYxF8LeKZQGAB8QBeHf/769GT/WqOODW8OaCJnj3zmdcIs0/aArtP/dV7PYqy36/60Sno//9fQEAAAEEkcy//1bopdATGx/+MYxGwLcKZQeAT8RIAgAiyZiZ6YxiCBAEUzaxDkXnLf//dav//6tf/X/22b///R3QM///6Z9VzJigQExTDaxMF0NAzsmmjI/+MYxHkLuJaTGAF0DiQnjBIAjAQDTNYCZy5T+9//////////6KIL8PHHjjzfIiGCoBmKgmHxNvG+AcGI4Cg4IC16mbKH3iH//+MYxIUMuKJiWAB6Cv///+v///3f//9CgoAEjZ1/X+1f4I+a/UrgaGFEZJgMAMXEw+rJzCDEhMAYFQCgPgAAZDRINbjn3u76/+MYxI0LwKZEEAZ8RH1f/v///r/9Po//+6qAAAMKi0///wJLRLzAACZAeaM8cyWYZ4jhupRcGgqGwYVQGpgdgADQCiOiNqmT/+MYxJkLaKJMGAC6QAHP/aj////Z/7/9P///7tFAX+3/+G2XkBoAqVAOAHMDIC4wgwjzFeIWPAf+I2vBqjExCPMIQEwwRwOT/+MYxKYPEKY+UC68YHYTQQMEEvZTf/6rv/f////6a/KK2wAAotFg090+/+JizirqL3BY8K8GAMHeYe7vJg/BcgUC4kAJUoaY/+MYxKQPeKY2MD68YNXe2Rc/6P/92//b///y3roUAAAYYCbX//DR14msqCl8gEEJiSGR5FExtyEAYOpQCysDoPjEpn//u//6/+MYxKEPmKYkwG+yZP/////Z//7KOj5NjKCUxoB/wACQGfjmDoJIaS8fxlFByGDKCGYEgDBgHgFlk0FF1uRl///////8b/6f/+MYxJ0NoKZKWBZ8YF3DAADYCgDXT9f/Ey5yWJIJgoSYNRgQBhmOWxiYewSpgKgQBYAFskHNtAsWd/3+7///+pUP//++Cso6/+MYxKEMoKJSWAC6CAgoBMcDA1YFyTENAQOVwSIBU7CQ5ACCzMCIAoAAFCoAqfiju///+v1//////rX///h9giXaNIiANBAG/+MYxKkM6KY8EAU8RMYEYRphCEAGpD5gZbAyhg7hAmBgBwYDYD5rODoIVq4tf/////////9SG4FAg///8Y07LOkhgYEy6MCw/+MYxLAMkKJOWBZ8YCTMjVNUxMAbTAhASLiv9GXeh2Xc0/o////2f///6///+CGFpOJ6hwAosB+YKACBhxhDnAckeaP4NZhh/+MYxLgNIKYwIAa8RgDRglgGmA8AcYEBcKqi+8bUIADACiWyvq//3WT500EIBRQmAAM79YDCg+Aw4BAbODYKAzBFD3/ar////+MYxL4NaKYwAAewSP//r//6///vbTUAFgMYkIMD//995qMx6Nxr//+Z18nRcByV5e3E1+t+YorYerQoUvMucWuYX+pk03YA/+MYxMMMAKZQeAY8RNQBshJBgQuwm/+gzp2Qmw9SYxeK3Lv/unZt85CpVgV//KigVJCg///JBQCkgoaJKoB/UpSl4oUMrjGP/+MYxM4LMKY0AAewSJIkUaWRItKgiCJMqhQ54oSXUIpQgIGjwNB0qCqw1///0///////29XneWpMQU1FNC4wqqqqqqqqqqqq/+MYxNwNGKZyWVUAAqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq/+MYxOIYCZKdkZpoAKqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq/+MYxLwNYKJgGckAAKqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq
        """,
        options: .ignoreUnknownCharacters
    )!
}
#endif

private final class RecordingAudioSession: DulcetAudioSessionManaging, @unchecked Sendable {
    private let lock = NSLock()
    private var failsActivation: Bool
    private var handler: (@Sendable (DulcetAudioSessionEvent) -> Void)?
    private var activations = 0
    private var deactivations = 0

    init(failsActivation: Bool = false) {
        self.failsActivation = failsActivation
    }

    var activationCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return activations
    }

    /// Makes later activations fail, as an interruption or a system refusal does mid-session.
    func failActivations() {
        lock.lock()
        failsActivation = true
        lock.unlock()
    }

    func allowActivations() {
        lock.lock()
        failsActivation = false
        lock.unlock()
    }

    var deactivationCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return deactivations
    }

    func setEventHandler(_ handler: (@Sendable (DulcetAudioSessionEvent) -> Void)?) {
        lock.lock()
        self.handler = handler
        lock.unlock()
    }

    func activate() throws {
        lock.lock()
        activations += 1
        let fails = failsActivation
        lock.unlock()
        if fails { throw DulcetPlaybackFailure.engine }
    }

    func deactivate() {
        lock.lock()
        deactivations += 1
        lock.unlock()
    }

    func publish(_ event: DulcetAudioSessionEvent) {
        lock.lock()
        let handler = handler
        lock.unlock()
        handler?(event)
    }
}

/// A real `AVQueuePlayer` holding valid, long PCM items under an engine whose media-time samples
/// all come from a manual clock. Play has been requested and the
/// outgoing item has reported progress through that clock -- the positive control that the
/// supplied-sample path reaches the engine -- before `advance()` makes the real player move on.
private struct PreloadBoundary {
    let player: AVQueuePlayer
    let engine: DulcetAVPlayerEngine
    let clock: ManualAVPlayerEngineClock
    let events: PlaybackEventRecorder
    let first: DulcetPlaybackPlan
    let next: DulcetPlaybackPlan
    let incomingItem: AVPlayerItem

    static func start() async throws -> PreloadBoundary {
        let player = AVQueuePlayer()
        let clock = ManualAVPlayerEngineClock()
        let engine = DulcetAVPlayerEngine(
            player: player,
            clock: clock,
            usesAVFoundationMediaStack: true,
            audioSession: RecordingAudioSession(),
            systemMediaControls: RecordingSystemMediaControls()
        )
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        // A never-completing resource is not a stable native queue item: on iOS 27 the incoming
        // item was removed after the boundary, leaving currentItem nil in hosted run 40552454388.
        // Supply decodable bytes and ample duration; no assertion waits for the audio clock.
        let media = makePCMWave(duration: 600)
        let first = plan(resource: InMemoryPlaybackResource(data: media),
                         session: "gapless-a", attempt: "gapless-attempt-a")
        let next = plan(resource: InMemoryPlaybackResource(data: media),
                        session: "gapless-b", attempt: "gapless-attempt-b")

        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
        #expect(await execute(engine, .play(commandID: .init("play"))) == .accepted(commandID: .init("play")))
        #expect(await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
            == .accepted(commandID: .init("preload")))
        let queued = player.items()
        try #require(queued.count == 2, "the real player must hold the current and the preloaded item")

        clock.tick(isPlaying: true, mediaPosition: 0.5, monotonicUptimeNanoseconds: 1_000_000_000)
        try #require(events.progressBeganAttemptIDs == [first.attemptID],
                     "the supplied sample did not reach the engine for the outgoing item")
        return PreloadBoundary(
            player: player,
            engine: engine,
            clock: clock,
            events: events,
            first: first,
            next: next,
            incomingItem: queued[1]
        )
    }

    func advance() async throws {
        // Demand the asset properties explicitly. Native item preparation may remain unknown
        // even for a valid asset, and is not the engine's manual-clock inheritance contract.
        try await verifyIncomingAsset()
        player.advanceToNextItem()
        let (events, first, next) = (events, first, next)
        try await waitUntil(
            "the real AVQueuePlayer changed its current item but the engine made no boundary",
            engine: engine
        ) {
            events.containsAdvance(old: first.attemptID, new: next.attemptID)
        }
        try #require(player.currentItem === incomingItem, "the boundary under test is the preloaded item's")
        try #require(engine.currentItemIdentityForTesting() == ObjectIdentifier(incomingItem),
                     "the engine must promote that exact native incoming item")
    }

    @MainActor
    private func verifyIncomingAsset() async throws {
        let (playable, duration) = try await incomingItem.asset.load(.isPlayable, .duration)
        try #require(playable, "the incoming fixture must be playable PCM")
        try #require(abs(CMTimeGetSeconds(duration) - 600) < 0.01,
                     "the incoming fixture must contain ten minutes of PCM")
    }

    func verifyBoundaryAfterSamples() throws {
        try #require(player.currentItem === incomingItem,
                     "the native incoming item must remain current through the policy samples")
        try #require(engine.currentItemIdentityForTesting() == ObjectIdentifier(incomingItem),
                     "the policy samples must still belong to the exact native incoming item")
        try #require(incomingItem.status != .failed, "the incoming fixture must not fail decoding")
        try #require(!events.snapshot.contains {
            switch $0 {
            case .failedBeforeStart, .failedAfterPartial, .skipped: true
            default: false
            }
        }, "the real boundary must not fail or skip either item")
    }
}

/// What the player itself says about media time, read independently of the engine's sampler.
///
/// `observe()` runs on each 20 ms poll of a wait and keeps, per item, the furthest media time seen
/// while that item was the player's current item; `describe()` reports those marks and the state
/// at the deadline. A clock that never moved leaves its item current at about zero. An item that
/// played to its end and one removed or failed without playing both leave `current_item=none`, and
/// only the marks tell those apart.
private final class PlayerMediaState: @unchecked Sendable {
    private let player: AVQueuePlayer
    private let first: AVPlayerItem
    private let next: AVPlayerItem?
    private let lock = NSLock()
    private var firstHighWater: TimeInterval?
    private var nextHighWater: TimeInterval?

    init(player: AVQueuePlayer, first: AVPlayerItem, next: AVPlayerItem?) {
        self.player = player
        self.first = first
        self.next = next
    }

    func observe() {
        guard let item = player.currentItem, item === first || item === next else { return }
        let seconds = CMTimeGetSeconds(item.currentTime())
        guard seconds.isFinite else { return }
        lock.lock()
        if item === first {
            firstHighWater = max(firstHighWater ?? 0, seconds)
        } else {
            nextHighWater = max(nextHighWater ?? 0, seconds)
        }
        lock.unlock()
    }

    func describe() -> String {
        let item = player.currentItem
        let which = item == nil ? "none" : item === first ? "first" : item === next ? "preloaded" : "other"
        let transport = switch player.timeControlStatus {
        case .paused: "paused"
        case .playing: "playing"
        case .waitingToPlayAtSpecifiedRate:
            "waiting(\(player.reasonForWaitingToPlay?.rawValue ?? "unknown"))"
        @unknown default: "unknown"
        }
        let timebaseRate = item?.timebase.map { formatSeconds(CMTimebaseGetRate($0)) } ?? "none"
        lock.lock()
        let firstMark = firstHighWater.map(formatSeconds) ?? "never_seen_current"
        let nextMark = next == nil ? "no_preload" : nextHighWater.map(formatSeconds) ?? "never_seen_current"
        lock.unlock()
        return "current_item=\(which) media_time=\(formatSeconds(CMTimeGetSeconds(player.currentTime()))) " +
            "transport=\(transport) timebase_rate=\(timebaseRate) " +
            "first_media_time_high_water=\(firstMark) preloaded_media_time_high_water=\(nextMark)"
    }
}

private final class PlaybackEventRecorder: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [DulcetPlaybackEvent] = []

    func append(_ event: DulcetPlaybackEvent) {
        lock.lock()
        storage.append(event)
        lock.unlock()
    }

    var snapshot: [DulcetPlaybackEvent] {
        lock.lock()
        defer { lock.unlock() }
        return storage
    }

    var containsProgressBegan: Bool {
        snapshot.contains { if case .playbackProgressBegan = $0 { true } else { false } }
    }

    var progressBeganAttemptIDs: [DulcetPlaybackAttemptID] {
        snapshot.compactMap {
            if case let .playbackProgressBegan(attemptID, _, _) = $0 { attemptID } else { nil }
        }
    }

    var containsReady: Bool {
        snapshot.contains { if case .ready = $0 { true } else { false } }
    }

    var progressStartWallClock: Date? {
        snapshot.compactMap {
            if case let .playbackProgressBegan(_, wallClock, _) = $0 { wallClock } else { nil }
        }.first
    }

    func containsReady(seekability: DulcetPlaybackSeekability) -> Bool {
        snapshot.contains {
            if case let .ready(_, _, actual) = $0 { actual == seekability } else { false }
        }
    }

    func containsAdvance(old: DulcetPlaybackAttemptID, new: DulcetPlaybackAttemptID) -> Bool {
        snapshot.contains { $0 == .advancedToPreloaded(oldAttemptID: old, newAttemptID: new) }
    }

    var positionSamples: [(position: TimeInterval, monotonic: DulcetMonotonicInstant)] {
        snapshot.compactMap {
            if case let .positionChanged(_, position, monotonic) = $0 {
                (position, monotonic)
            } else {
                nil
            }
        }
    }
}

private final class ManualAVPlayerEngineClock: DulcetAVPlayerEngineClock, @unchecked Sendable {
    let wallClockNow: Date

    private let lock = NSLock()
    private var currentSample = DulcetAVPlayerEngineClockSample(
        isPlaying: false,
        mediaPosition: 0,
        monotonicTime: DulcetMonotonicInstant(uptimeNanoseconds: 0)
    )
    private var samplerQueue: DispatchQueue?
    private var samplerHandler: (@Sendable () -> Void)?
    private var deferredQueue: DispatchQueue?
    private var deferredHandler: (@Sendable () -> Void)?
    private var deferredDelay: TimeInterval?
    private var deferredFireAt: TimeInterval?
    private var monotonicTime: TimeInterval = 0

    var monotonicNow: TimeInterval {
        lock.lock()
        defer { lock.unlock() }
        return monotonicTime
    }

    func advanceMonotonic(by interval: TimeInterval) {
        lock.lock()
        monotonicTime += interval
        lock.unlock()
    }

    var scheduledDelay: TimeInterval? {
        lock.lock()
        defer { lock.unlock() }
        return deferredDelay
    }

    /// Fire the pending one-shot deadline (the audio-session grace period) without waiting for it.
    /// Returns false when nothing is scheduled, so a test cannot silently pass by firing nothing.
    @discardableResult
    func fireScheduledDeadline() -> Bool {
        lock.lock()
        let queue = deferredQueue
        let handler = deferredHandler
        if let deadline = deferredFireAt { monotonicTime = max(monotonicTime, deadline) }
        deferredQueue = nil
        deferredHandler = nil
        deferredDelay = nil
        deferredFireAt = nil
        lock.unlock()
        guard let queue, let handler else { return false }
        queue.sync(execute: handler)
        return true
    }

    func scheduleOnce(
        on queue: DispatchQueue,
        after interval: TimeInterval,
        handler: @escaping @Sendable () -> Void
    ) -> @Sendable () -> Void {
        lock.lock()
        deferredQueue = queue
        deferredHandler = handler
        deferredDelay = interval
        deferredFireAt = monotonicTime + interval
        lock.unlock()
        return { [weak self] in
            guard let self else { return }
            self.lock.lock()
            self.deferredQueue = nil
            self.deferredHandler = nil
            self.deferredDelay = nil
            self.deferredFireAt = nil
            self.lock.unlock()
        }
    }

    init(wallClockNow: Date = Date(timeIntervalSince1970: 1_788_000_000)) {
        self.wallClockNow = wallClockNow
    }

    func sample(player _: AVQueuePlayer) -> DulcetAVPlayerEngineClockSample {
        lock.lock()
        defer { lock.unlock() }
        return currentSample
    }

    func startSampler(
        on queue: DispatchQueue,
        interval _: TimeInterval,
        handler: @escaping @Sendable () -> Void
    ) -> @Sendable () -> Void {
        lock.lock()
        samplerQueue = queue
        samplerHandler = handler
        lock.unlock()
        return { [weak self] in
            guard let self else { return }
            lock.lock()
            samplerQueue = nil
            samplerHandler = nil
            lock.unlock()
        }
    }

    func tick(
        isPlaying: Bool,
        mediaPosition: TimeInterval,
        monotonicUptimeNanoseconds: UInt64
    ) {
        lock.lock()
        currentSample = DulcetAVPlayerEngineClockSample(
            isPlaying: isPlaying,
            mediaPosition: mediaPosition,
            monotonicTime: DulcetMonotonicInstant(
                uptimeNanoseconds: monotonicUptimeNanoseconds
            )
        )
        let queue = samplerQueue
        let handler = samplerHandler
        lock.unlock()
        queue?.sync { handler?() }
    }
}

private final class BlockingSampleAVPlayerEngineClock: DulcetAVPlayerEngineClock, @unchecked Sendable {
    let wallClockNow = Date(timeIntervalSince1970: 1_788_000_000)

    private let lock = NSLock()
    private let sampleStarted = DispatchSemaphore(value: 0)
    private let sampleMayFinish = DispatchSemaphore(value: 0)
    private let mediaPosition: TimeInterval
    private var samplerQueue: DispatchQueue?
    private var samplerHandler: (@Sendable () -> Void)?
    private var shouldBlockNextSample = true

    init(mediaPosition: TimeInterval = 0) {
        self.mediaPosition = mediaPosition
    }

    func sample(player _: AVQueuePlayer) -> DulcetAVPlayerEngineClockSample {
        lock.lock()
        let shouldBlock = shouldBlockNextSample
        shouldBlockNextSample = false
        lock.unlock()
        if shouldBlock {
            sampleStarted.signal()
            sampleMayFinish.wait()
        }
        return DulcetAVPlayerEngineClockSample(
            isPlaying: true,
            mediaPosition: mediaPosition,
            monotonicTime: DulcetMonotonicInstant(uptimeNanoseconds: 0)
        )
    }

    func startSampler(
        on queue: DispatchQueue,
        interval _: TimeInterval,
        handler: @escaping @Sendable () -> Void
    ) -> @Sendable () -> Void {
        lock.lock()
        samplerQueue = queue
        samplerHandler = handler
        lock.unlock()
        return { [weak self] in
            guard let self else { return }
            lock.lock()
            samplerQueue = nil
            samplerHandler = nil
            lock.unlock()
        }
    }

    func scheduleOnce(
        on _: DispatchQueue,
        after _: TimeInterval,
        handler _: @escaping @Sendable () -> Void
    ) -> @Sendable () -> Void {
        {}
    }

    func fireSampler() -> Bool {
        lock.lock()
        let queue = samplerQueue
        let handler = samplerHandler
        lock.unlock()
        guard let queue, let handler else { return false }
        queue.sync(execute: handler)
        return true
    }

    func waitUntilSampleStarts() -> Bool {
        sampleStarted.wait(timeout: .now() + 1) == .success
    }

    func unblockSample() {
        sampleMayFinish.signal()
    }
}

private func makePCMWave(duration: TimeInterval) -> Data {
    let sampleRate = 8_000
    let sampleCount = Int(duration * Double(sampleRate))
    let payloadLength = sampleCount * MemoryLayout<Int16>.size
    var bytes: [UInt8] = []
    func ascii(_ value: String) { bytes.append(contentsOf: value.utf8) }
    func littleEndian<T: FixedWidthInteger>(_ value: T) {
        var encoded = value.littleEndian
        withUnsafeBytes(of: &encoded) { bytes.append(contentsOf: $0) }
    }
    ascii("RIFF")
    littleEndian(UInt32(36 + payloadLength))
    ascii("WAVEfmt ")
    littleEndian(UInt32(16))
    littleEndian(UInt16(1))
    littleEndian(UInt16(1))
    littleEndian(UInt32(sampleRate))
    littleEndian(UInt32(sampleRate * 2))
    littleEndian(UInt16(2))
    littleEndian(UInt16(16))
    ascii("data")
    littleEndian(UInt32(payloadLength))
    bytes.append(contentsOf: repeatElement(0, count: payloadLength))
    return Data(bytes)
}

/// Controls native seek completion only; the engine still owns generations and sampled position.
private final class HeldSeekResultPlayer: AVQueuePlayer, @unchecked Sendable {
    private nonisolated let resultLock = NSLock()
    private nonisolated(unsafe) var pending: [@Sendable (Bool) -> Void] = []
    nonisolated var pendingCount: Int { resultLock.withLock { pending.count } }
    nonisolated override func seek(to time: CMTime, toleranceBefore: CMTime, toleranceAfter: CMTime,
                                   completionHandler: @escaping @Sendable (Bool) -> Void) {
        resultLock.withLock { pending.append(completionHandler) }
    }
    nonisolated func finishFirst(success: Bool) {
        let callback = resultLock.withLock { pending.removeFirst() }
        callback(success)
    }
}

@Suite(.serialized)
struct SoundCheckDiscoveryFailureTests {
    @Test
    func thrownTransportBeforeItemErrorKeepsRecoveryClassification() async throws {
        let engine = DulcetAVPlayerEngine(clock: ManualAVPlayerEngineClock(), usesAVFoundationMediaStack: true,
            discoverAudioTracks: { _ in throw URLError(.networkConnectionLost) },
            audioSession: RecordingAudioSession(), systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        var song = plan()
        song.soundCheckGain = 0.5
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: song))
        try await waitUntil("missing discovery failure", engine: engine) {
            events.snapshot.contains { if case .failedBeforeStart = $0 { true } else { false } }
        }
        #expect(events.snapshot.contains(.failedBeforeStart(attemptID: song.attemptID, error: .transport)))
    }

    @Test
    func loaderRefreshWinsOverTrackDiscoveryFailure() async throws {
        let resource = FailingPlaybackResource(error: .authentication, refreshReason: .unauthorized)
        let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
        defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
        let events = PlaybackEventRecorder()
        engine.setEventListener { events.append($0) }
        var song = plan(resource: resource)
        song.soundCheckGain = 0.5
        let id = song.attemptID
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: song))
        try await waitUntil("missing loader refresh", engine: engine) {
            events.snapshot.contains(.sourceRefreshRequired(attemptID: id, reason: .unauthorized))
        }
        #expect(!events.snapshot.contains { if case .failedBeforeStart = $0 { true } else { false } })
    }
}

#if os(macOS)
/// Write by source offset, including duplicate and out-of-order ranges. Only
/// publish a complete representation, just as the streaming cache does.
private final class FLACCacheWitness: @unchecked Sendable {
    private let lock = NSLock()
    private var coverage = IndexSet()
    private var storage: Data
    init(count: Int) { storage = Data(count: count) }

    func append(_ body: Data, at offset: Int) {
        lock.withLock {
            guard offset <= storage.count, body.count <= storage.count-offset else {
                Issue.record("Out-of-bounds cache range")
                return
            }
            let range = offset..<(offset+body.count)
            storage.replaceSubrange(range, with: body)
            coverage.insert(integersIn: range)
        }
    }

    var complete: Bool { lock.withLock { coverage.count == storage.count } }

    func verify(against source: Data, at url: URL) throws {
        try lock.withLock {
            try #require(coverage.count == source.count)
            try storage.write(to: url, options: .atomic)
            #expect(try Data(contentsOf: url) == source)
        }
    }
}

private final class FLACMonitor: @unchecked Sendable {
    private let lock = NSLock()
    private var end: Date?
    private var duration: Double?
    func record(_ event: DulcetPlaybackEvent) {
        lock.withLock {
            if case .endedNaturally = event { end = Date() }
            if case let .ready(_, length, .seekable) = event { duration = length }
        }
    }
    var length: Double? { lock.withLock { duration } }
    var ended: Date? { lock.withLock { end } }
}

private func writeVariableFLAC(_ url: URL, seconds: Int = 36) throws {
    do {
        let file = try AVAudioFile(forWriting: url, settings: [
            AVFormatIDKey: kAudioFormatFLAC, AVSampleRateKey: 44100,
            AVNumberOfChannelsKey: 2, AVEncoderBitDepthHintKey: 16
        ])
        let buffer = try #require(AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: 44100))
        buffer.frameLength = 44100
        var seed: UInt32 = 7
        for second in 0..<seconds {
            for channel in 0..<2 {
                for sample in 0..<44100 {
                    seed = seed &* 1664525 &+ 1013904223
                    buffer.floatChannelData![channel][sample] = second < 22 ? (sample % 100 < 50 ? 0.125 : -0.125) : Float(Int32(bitPattern: seed)) / 3e9
                }
            }
            try file.write(from: buffer)
        }
    }
}

@Test(arguments: [false, true])
@MainActor func variableBitrateFLACEndsOnTime(downloaded: Bool) async throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".flac")
    defer { try? FileManager.default.removeItem(at: url) }
    try writeVariableFLAC(url)
    // Model a large metadata block that should be skipped on open.
    var fixture = try Data(contentsOf: url)
    let last = fixture[4] & 128
    fixture[4] &= 127
    fixture.insert(contentsOf: Data([last | 1, 0, 64, 0]) + Data(count: 16384), at: 42)
    try fixture.write(to: url)
    let bytes = fixture
    let source = InMemoryPlaybackResource(data: bytes)
    let download = DulcetLocalFilePlaybackResource(fileURL: url, exactByteLength: Int64(bytes.count))
    let witness = FLACCacheWitness(count: bytes.count)
    let cachedURL = url.appendingPathExtension("cache")
    defer { try? FileManager.default.removeItem(at: cachedURL) }
    let cache = DulcetCachingPlaybackResource(source: DelayedFLACRead(source)) { request, data, info in
        let offset = Int(request.range.start)
        #expect(info.contentLength == bytes.count)
        #expect(data == bytes.dropFirst(offset).prefix(data.count))
        witness.append(data, at: offset)
    }
    let player = AVQueuePlayer()
    let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
    defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
    let monitor = FLACMonitor()
    engine.setEventListener { monitor.record($0) }
    _ = await execute(engine, .setVolume(commandID: .init("mute"), volume: 0))
    _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan(resource: downloaded ? download : cache, expectedContainer: .flac)))
    try await waitUntil("FLAC ready", engine: engine, timeout: 10) { monitor.length != nil }
    let original = engine.currentAssetIdentityForTesting()
    let result = await execute(engine, .seek(commandID: .init("jump"), position: 33))
    #expect(result == .completed(commandID: .init("jump"), result: .withoutData))
    #expect(engine.currentPlayerRateForTesting() == 0)
    #expect(engine.currentAssetIdentityForTesting() == original)
    let item = try #require(player.currentItem)
    _ = await execute(engine, .play(commandID: .init("play")))
    try await waitUntil("FLAC playing", engine: engine, timeout: 5) { player.currentTime().seconds > 33.03 }
    #expect(player.currentTime().seconds >= 33)
    try await waitUntil("FLAC ended", engine: engine, timeout: 7) { monitor.ended != nil }
    // Measure the retained item after AVQueuePlayer removes it. Delivery of
    // the end notification can lag the media clock under concurrent tests.
    try #require(monitor.ended != nil)
    // The item clock runs on for a buffer or two: 36.00 or 36.05 on a desk Mac, 0.107 off on a
    // hosted one. A misplaced ending is off by seconds.
    let end = item.currentTime().seconds
    #expect(abs(end - 36) < 0.25, "ended at \(end)")
    if !downloaded {
        // A seek can leave a hole. Deliver all original ranges through the
        // adapter in order and verify cache coverage including overlaps.
        var view: PaddedFLAC? = PaddedFLAC(cache)
        var at: Int64 = 0
        while true {
            let start = at
            let response = await withCheckedContinuation { c in
                _ = view!.load(.init(range: .init(start: start, endInclusive: start+131071),
                                    requiresAudioSignature: start == 0)) { c.resume(returning: $0) }
            }
            guard case let .loaded(data, info) = response, !data.isEmpty else {
                Issue.record("Missing padded audio")
                return
            }
            at += Int64(data.count)
            if at == info.contentLength { break }
        }
        view = nil
        #expect(at != bytes.count)
        try await waitUntil("original metadata cached", engine: engine, timeout: 2) { witness.complete }
        try witness.verify(against: bytes, at: cachedURL)
    }
    #expect(try Data(contentsOf: url) == bytes)
}
#endif

#if os(macOS)
@Test(arguments: [0.0, 0.4])
@MainActor func equalizedFLACSeekPreservesPreparedBoundary(fade: Double) async throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".flac")
    defer { try? FileManager.default.removeItem(at: url) }
    try writeVariableFLAC(url)
    let source = InMemoryPlaybackResource(data: try Data(contentsOf: url))
    let session = RecordingAudioSession()
    let events = PlaybackEventRecorder()
    let player = AVQueuePlayer()
    player.isMuted = true
    let engine = DulcetAVPlayerEngine(player: player, audioSession: session,
                                      systemMediaControls: RecordingSystemMediaControls())
    defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
    engine.setEventListener { events.append($0) }
    engine.selectEQ("Dance")
    var first = plan(resource: source, expectedContainer: .flac)
    first.soundCheckGain = 0.25
    let firstID = first.attemptID
    let next = plan(resource: InMemoryPlaybackResource(data: makePCMWave(duration: 5)),
                    session: "next", attempt: "next")
    _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: first))
    try await waitUntil("ready", engine: engine) { events.containsReady(seekability: .seekable) }
    let before = try #require(player.currentItem?.audioMix?.inputParameters.first?.audioTapProcessor)
    engine.selectEQ("Dance")
    _ = await execute(engine, .setCrossfade(commandID: .init("fade"), attemptID: first.attemptID, duration: fade))
    _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
    try await waitUntil("preroll", engine: engine) { engine.preparedCrossfadeStateForTesting()?.isReady == true }
    let prepared = try #require(engine.preparedCrossfadeStateForTesting()?.playerIdentity)
    #expect(player.currentItem?.audioMix?.inputParameters.first?.audioTapProcessor === before)
    func jump(_ position: Double) async throws {
        let old = engine.currentItemIdentityForTesting()
        let result = await execute(engine, .seek(commandID: .init("jump"), position: position))
        try #require(result == .completed(commandID: .init("jump"), result: .withoutData))
        #expect(engine.currentItemIdentityForTesting() == old)
        #expect(player.currentItem?.audioMix?.inputParameters.first?.audioTapProcessor === before)
        #expect(engine.preparedCrossfadeStateForTesting()?.playerIdentity == prepared)
    }
    try await jump(33)
    #expect(engine.currentPlayerRateForTesting() == 0)
    _ = await execute(engine, .play(commandID: .init("start")))
    try await waitUntil("last second", engine: engine) { player.currentTime().seconds >= 35.32 }
    try await jump(24)
    try await Task.sleep(for: .seconds(1))
    #expect(player.currentTime().seconds < 27)
    #expect(!events.containsAdvance(old: first.attemptID, new: next.attemptID))
    for loss in [false, true] {
        let result = await withCheckedContinuation { continuation in
            engine.execute(.seek(commandID: .init("during"), position: loss ? 22.5 : 34.5)) {
                continuation.resume(returning: $0)
            }
            session.publish(loss ? .routeChanged(old: .bluetooth, new: .builtIn, becomingNoisy: true) : .interruptionBegan)
        }
        #expect(result == .completed(commandID: .init("during"), result: .withoutData))
        #expect(engine.currentPlayerRateForTesting() == 0)
        if !loss {
            session.publish(.interruptionEnded(systemAllowsResume: true))
            try await waitUntil("allowed resume", engine: engine) { engine.currentPlayerRateForTesting() > 0 }
        }
    }
    try await jump(33)
    _ = await execute(engine, .play(commandID: .init("resume")))
    try await waitUntil("playing", engine: engine) { player.currentTime().seconds > 33.05 }
    let deadline = Date().addingTimeInterval(36 - fade - player.currentTime().seconds)
    try await waitUntil("advance", engine: engine, timeout: 6) {
        events.containsAdvance(old: firstID, new: next.attemptID)
    }
    let error = Date().timeIntervalSince(deadline)
    print("FLAC EQ fade=\(fade) handoff error=\(error)")
    #expect(abs(error) < 0.30)
    #expect(engine.currentPlayerIdentityForTesting() == prepared)
    try await Task.sleep(for: .milliseconds(500))
    #expect(events.snapshot.filter { if case .advancedToPreloaded = $0 { true } else { false } }.count == 1)
    #expect(events.snapshot.filter { if case .endedNaturally = $0 { true } else { false } }.count == 1)
}
#endif

#if os(macOS)
private final class RemovalWitness: AVQueuePlayer, @unchecked Sendable {
    private let lock = NSLock()
    private nonisolated(unsafe) var pending = Set<Int>()
    nonisolated func trace(_ event: DulcetPlaybackResourceLoaderTraceEvent) {
        lock.withLock {
            switch event {
            case let .started(id, _, _, _, _): pending.insert(id)
            case let .cancelled(id), let .finished(id), let .failed(id, _): pending.remove(id)
            default: break
            }
        }
    }
    nonisolated override func removeAllItems() {
        #expect(lock.withLock { pending.isEmpty })
        super.removeAllItems()
    }
}

@Test @MainActor func releaseAnswersWithheldFLACBeforeRemovingItem() async throws {
    let resource = SuspendedPlaybackResource()
    let player = RemovalWitness()
    let engine = DulcetAVPlayerEngine(player: player, systemMediaControls: RecordingSystemMediaControls())
    engine.setResourceLoaderTraceHandlerForTesting { player.trace($0) }
    _ = await execute(engine, .prepare(commandID: .init("prepare"),
                                        plan: plan(resource: resource, expectedContainer: .flac)))
    try await waitUntil("pending read", engine: engine) { resource.requestCount > 0 }
    let start = ContinuousClock.now
    _ = await execute(engine, .release(commandID: .init("release")))
    #expect(start.duration(to: .now) < .seconds(1))
    resource.resume(with: Data(count: 8192))
}
#endif

#if os(macOS)
@Test func flacRepeatedSeeksKeepTheRangeGuard() async throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".audio")
    let original = url.appendingPathExtension("flac")
    defer {
        try? FileManager.default.removeItem(at: url)
        try? FileManager.default.removeItem(at: original)
    }
    try writeVariableFLAC(original)
    try FileManager.default.moveItem(at: original, to: url)
    let server = try LoopbackRangeHTTPServer(audio: Data(contentsOf: url))
    defer { server.stop() }
    let wire = LoopbackHTTPPlaybackResource(url: server.url, container: .flac)
    let file = wire.resource
    let player = AVQueuePlayer()
    player.isMuted = true
    let events = PlaybackEventRecorder()
    let engine = DulcetAVPlayerEngine(player: player, audioSession: RecordingAudioSession(),
                                      systemMediaControls: RecordingSystemMediaControls())
    defer { engine.execute(.release(commandID: .init("cleanup"))) { _ in } }
    engine.setEventListener { events.append($0) }

    _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan(resource: file, expectedContainer: .flac)))
    try await waitUntil("ready", engine: engine) { events.containsReady(seekability: .seekable) }
    // A deterministic decoder re-read isolates the guard from AVFoundation's
    // OS-dependent choice of ranges. Within a generation the seventh still fails.
    var operations: [any DulcetPlaybackResourceLoadOperation] = []
    defer { withExtendedLifetime(operations) {} }
    func decoderRead() async -> Bool {
        await withCheckedContinuation { continuation in
            let op = file.load(.init(range: .init(start: 73, endInclusive: 99), requiresAudioSignature: false)) {
                if case .loaded = $0 { continuation.resume(returning: true) }
                else { continuation.resume(returning: false) }
            }
            operations.append(op)
        }
    }
    for i in 0..<13 {
        let result = await execute(engine, .seek(commandID: .init("repeat"), position: i % 2 == 0 ? 30 : 15))
        try #require(result == .completed(commandID: .init("repeat"), result: .withoutData))
        let accepted = await decoderRead()
        try #require(accepted, "identical read at seek \(i + 1)")
    }
    let counts = Dictionary(grouping: server.requests.filter { $0.rangeHeader != "bytes=73-99" }, by: { $0.rangeHeader ?? "" }).mapValues { $0.count }

    #expect((counts.values.max() ?? 0) <= 6)
    for _ in 0..<5 { try #require(await decoderRead()) }
    #expect(await !decoderRead())
}
#endif

#if os(macOS)
@Test func understatedFLACFrameSizeKeepsOneAsset() async throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".flac")
    defer { try? FileManager.default.removeItem(at: url) }
    try writeVariableFLAC(url)
    var bytes = try Data(contentsOf: url)
    // The opening passage fits. Later noise needs a larger frame than
    // the declared maximum, even though the file-wide average fits.
    bytes.replaceSubrange(15..<18, with: [0, 50, 0])
    let resource = InMemoryPlaybackResource(data: bytes)
    let events = PlaybackEventRecorder()
    let engine = DulcetAVPlayerEngine(systemMediaControls: RecordingSystemMediaControls())
    defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
    engine.setEventListener { events.append($0) }
    _ = await execute(engine, .prepare(commandID: .init("open"), plan: plan(resource: resource, expectedContainer: .flac)))
    let original = try #require(engine.currentAssetIdentityForTesting())
    try await waitUntil("initial readiness", engine: engine, timeout: 5) { events.containsReady(seekability: .seekable) }
    _ = await execute(engine, .seek(commandID: .init("late"), position: 30))
    #expect(engine.currentAssetIdentityForTesting() == original)
    #expect(engine.currentPlayerRateForTesting() == 0)
    #expect(events.snapshot.filter { if case .ready = $0 { true } else { false } }.count == 1)
}
#endif


#if os(macOS)
private final class DelayedFLACRead: DulcetPlaybackResourceLoading, @unchecked Sendable {
    let description = "delayed FLAC"
    private let source: InMemoryPlaybackResource
    init(_ source: InMemoryPlaybackResource) { self.source = source }
    private final class Delay: DulcetPlaybackResourceLoadOperation {
        init(task: Task<Void, Never>) { self.task = task }
        let task: Task<Void, Never>
        func cancel() { task.cancel() }
    }
    func load(_ request: DulcetPlaybackResourceLoadRequest,
              completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void)
        -> any DulcetPlaybackResourceLoadOperation {
        guard request.range.start == PaddedFLAC.firstRead else { return source.load(request, completion: completion) }
        return Delay(task: Task { [source] in
            try? await Task.sleep(for: .milliseconds(300))
            if !Task.isCancelled { _ = source.load(request, completion: completion) }
        })
    }
}

@Test func concurrentFLACOpenAndTaggedTailShareOneLength() async throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".flac")
    defer { try? FileManager.default.removeItem(at: url) }
    try writeVariableFLAC(url)
    var data = try Data(contentsOf: url)
    let end = data.count
    // The first frame begins behind the last metadata block; from there every frame's checksum comes out at zero.
    var start = 4, last = false
    while !last {
        last = data[start] & 128 != 0
        start += 4 + Int(data[start+1]) << 16 + Int(data[start+2]) << 8 + Int(data[start+3])
    }
    data += Data(count: 262144)
    data += Data("APETAGEX".utf8) + Data(count: 4) + Data([32, 0, 4, 0]) + Data(count: 16)
    data += Data("TAG".utf8) + Data(count: 125)
    #expect(PaddedFLAC.audioEnd(Array(data), from: start) == end)
    let tailBytes = Array(data.suffix(160))
    #expect(PaddedFLAC.audioEnd(Array(data.prefix(end+32)), from: start,
                                footer: tailBytes, length: data.count) == end)
    let index = try #require(FLACIndex(Array(data), length: data.count))
    let length = 42 + index.pitch * index.frames
    let view = PaddedFLAC(DelayedFLACRead(InMemoryPlaybackResource(data: data)))
    @Sendable func read(_ at: Int) async -> Int {
        let reply = await withCheckedContinuation { c in
            _ = view.load(.init(range: .init(start: Int64(at), endInclusive: Int64(at+41)),
                                requiresAudioSignature: at == 0)) { c.resume(returning: $0) }
        }
        guard case let .loaded(_, info) = reply else { return -1 }
        return Int(info.contentLength)
    }
    async let head = read(0)
    async let tail = read(length-42)
    let lengths = await [head, tail, read(0)]
    #expect(lengths == [length, length, length])
}
#endif

#if os(macOS)
@Test func damagedFLACPreservesLaterSlotsAndTruncatedReadsTerminate() async throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".flac")
    defer { try? FileManager.default.removeItem(at: url) }
    try writeVariableFLAC(url)
    let source = try Data(contentsOf: url)
    let index = try #require(FLACIndex(Array(source), length: source.count))
    let length = 42 + index.pitch * index.frames
    func readToEnd(_ data: Data) async throws -> Data {
        let view = PaddedFLAC(InMemoryPlaybackResource(data: data))
        var output = Data()
        while output.count < length {
            let at = Int64(output.count)
            let response = await withCheckedContinuation { c in
                _ = view.load(.init(range: .init(start: at, endInclusive: at+131071),
                                    requiresAudioSignature: at == 0)) { c.resume(returning: $0) }
            }
            guard case let .loaded(block, info) = response, !block.isEmpty,
                  info.contentLength == length else { throw URLError(.cannotDecodeRawData) }
            output.append(block)
        }
        return output
    }
    let intact = try await readToEnd(source)
    var damaged = source
    let mid = source.count / 2
    damaged.resetBytes(in: mid..<(mid+20000))
    let recovered = try await readToEnd(damaged)
    #expect(recovered.suffix(index.pitch * 8) == intact.suffix(index.pitch * 8))
    let truncated = try await readToEnd(source.dropLast(20000))
    #expect(truncated.count == length)
    #expect(truncated.prefix(length/2) == intact.prefix(length/2))
}
#endif

#if os(macOS)
private func flacWithEmbeddedFinalHeader() -> Data {
    func header(_ number: UInt8) -> [UInt8] {
        let bytes: [UInt8] = [255, 248, 201, 8, number]
        return bytes + [UInt8(FLACIndex.crc(bytes, width: 8, polynomial: 7))]
    }
    var file = Data([102, 76, 97, 67, 128, 0, 0, 34, 16, 0, 16, 0]) + Data(count: 6)
    let format = (UInt64(44100) << 44) | (UInt64(15) << 36) | UInt64(4096 * 30)
    file += withUnsafeBytes(of: format.bigEndian) { Data($0) }
    file += Data(count: 16)
    for n in UInt8(0)..<30 {
        var frame = header(n) + [2] + Array(repeating: n, count: 8192)
        // Verbatim PCM can contain a valid final header, without a frame CRC before it.
        if n == 3 { frame.replaceSubrange(101..<107, with: header(29)) }
        let crc = FLACIndex.crc(frame, width: 16, polynomial: 0x8005)
        file += Data(frame + [UInt8(crc >> 8), UInt8(truncatingIfNeeded: crc)])
    }
    return file
}

private func openingBytes(_ view: PaddedFLAC, count: Int) async -> Data? {
    let reply = await withCheckedContinuation { c in
        _ = view.load(.init(range: .init(start: 0, endInclusive: Int64(count-1)),
                            requiresAudioSignature: true)) { c.resume(returning: $0) }
    }
    guard case let .loaded(data, _) = reply else { return nil }
    return data
}

@Test func embeddedFinalFLACHeaderCannotCutHealthyFrame() async throws {
    let bytes = flacWithEmbeddedFinalHeader()
    let index = try #require(FLACIndex(Array(bytes), length: bytes.count))
    let view = PaddedFLAC(InMemoryPlaybackResource(data: bytes))
    let data = try #require(await openingBytes(view, count: 42 + 4 * index.pitch))
    let actual = data.dropFirst(42 + 3 * index.pitch).prefix(8201)
    let expected = bytes.dropFirst(42 + 3 * 8201).prefix(8201)
    #expect(actual.elementsEqual(expected))
}

private final class CancelFirstFLACRead: DulcetPlaybackResourceLoading, @unchecked Sendable {
    let description = "cancel first read"
    private let lock = NSLock()
    private var first = true
    private let source = InMemoryPlaybackResource(data: flacWithEmbeddedFinalHeader())

    func load(_ request: DulcetPlaybackResourceLoadRequest,
              completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void)
        -> any DulcetPlaybackResourceLoadOperation {
        if lock.withLock({ defer { first = false }; return first }) {
            completion(.cancelled)
            return InMemoryPlaybackOperation()
        }
        return source.load(request, completion: completion)
    }
}

@Test func cancelledFLACOpeningAllowsAnotherAttempt() async {
    let view = PaddedFLAC(CancelFirstFLACRead())
    #expect(await openingBytes(view, count: 42) == nil)
    #expect(await openingBytes(view, count: 42)?.count == 42)
}
#endif

#if os(macOS)
@Test(arguments: [true, false])
@MainActor func mediaServiceDeathRebuildsBothDecodersOnce(playing: Bool) async throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".flac")
    defer { try? FileManager.default.removeItem(at: url) }
    try writeVariableFLAC(url)
    let session = RecordingAudioSession()
    let events = PlaybackEventRecorder()
    let player = AVQueuePlayer()
    player.isMuted = true
    let engine = DulcetAVPlayerEngine(player: player, audioSession: session, systemMediaControls: RecordingSystemMediaControls())
    defer { engine.execute(.release(commandID: .init("end"))) { _ in } }
    engine.setEventListener { events.append($0) }
    let first = plan(resource: InMemoryPlaybackResource(data: try Data(contentsOf: url)), expectedContainer: .flac)
    _ = await execute(engine, .prepare(commandID: .init("open"), plan: first))
    try await waitUntil("ready", engine: engine) { events.containsReady(seekability: .seekable) }
    _ = await execute(engine, .seek(commandID: .init("jump"), position: 24))
    if playing { _ = await execute(engine, .play(commandID: .init("go"))) }
    let next = plan(session: "next", attempt: "next")
    _ = await execute(engine, .setCrossfade(commandID: .init("fade"), attemptID: first.attemptID, duration: 1))
    _ = await execute(engine, .preloadNext(commandID: .init("next"), plan: next))
    try await waitUntil("prepared", engine: engine) { engine.preparedCrossfadeStateForTesting()?.isReady == true }
    let old = engine.decoderItemsForTesting()
    try #require(old.count == 2)
    func crash(_ item: AVPlayerItem) {
        NotificationCenter.default.post(name: .AVPlayerItemFailedToPlayToEndTime, object: item,
            userInfo: [AVPlayerItemFailedToPlayToEndTimeErrorKey: NSError(domain: AVFoundationErrorDomain, code: -11819)])
    }
    if playing { session.publish(.mediaServicesReset) }
    crash(old[playing ? 0 : 1])
    crash(old[playing ? 1 : 0])
    if !playing { session.publish(.mediaServicesReset) }
    session.publish(.mediaServicesReset)
    try await waitUntil("recovered", engine: engine, timeout: 6) {
        let items = engine.decoderItemsForTesting()
        return items.count == 2 && items[0] !== old[0] && items[1] !== old[1] &&
            // A jump lands on the start of its packet, at most 93 ms before the place.
            items[0].currentTime().seconds >= (playing ? 24.05 : 23.9) &&
            engine.preparedCrossfadeStateForTesting()?.isReady == true
    }
    let replacements = engine.decoderItemsForTesting()
    let activations = session.activationCount
    session.publish(.mediaServicesReset)
    // Reading the items on the engine queue fences delivery of the late report.
    #expect(engine.decoderItemsForTesting() == replacements)
    #expect(session.activationCount == activations + (playing ? 1 : 0))
    for attempt in [first.attemptID, next.attemptID] {
        #expect(events.snapshot.filter { $0 == .preparing(attemptID: attempt) }.count == 1)
        #expect(events.snapshot.filter {
            if case let .ready(id, _, _) = $0 { return id == attempt }
            return false
        }.count == 1)
    }
    #expect((engine.currentPlayerRateForTesting() > 0) == playing)
    #expect(!events.snapshot.contains { if case .failedAfterPartial = $0 { true }
        else if case .failedBeforeStart = $0 { true } else { false } })
    crash(try #require(engine.decoderItemsForTesting().first))
    try await waitUntil("repeat crash capped", engine: engine) {
        events.snapshot.contains { if case .failedAfterPartial = $0 { true }
            else if case .failedBeforeStart = $0 { true } else { false } }
    }
}
#endif

#if os(macOS)
@Test
func mediaServiceDeathDuringOverlapKeepsTheFollowingFade() async throws {
    let session = RecordingAudioSession()
    let fixture = try await CrossfadeFixture.start(warmTransport: true, crossfadeDuration: 4) {
        DulcetAVPlayerEngine(player: $0, audioSession: session, systemMediaControls: $1)
    }
    let engine = fixture.engine
    defer {
        engine.execute(.release(commandID: .init("cleanup"))) { _ in }
        try? FileManager.default.removeItem(at: fixture.localURL)
    }
    _ = try await waitForCrossfadeState("no first overlap", engine: engine,
                                         events: fixture.events, window: fixture.observationWindow) {
        $0.incomingVolume > 0.05
    }
    let third = plan(session: "third", attempt: "third")
    _ = await execute(engine, .setCrossfade(commandID: .init("fade"), attemptID: fixture.next.attemptID, duration: 2))
    _ = await execute(engine, .preloadNext(commandID: .init("third"), plan: third))
    let old = try #require(engine.decoderItemsForTesting().first)
    try #require(engine.crossfadeStateForTesting() != nil)
    session.publish(.mediaServicesReset)
    try await waitUntil("reset left the original overlap in place", engine: engine, timeout: 3) {
        let items = engine.decoderItemsForTesting()
        return items.count == 2 && items[0] !== old && engine.crossfadeStateForTesting() == nil
    }
    try await waitUntil("replacement did not overlap the next song", engine: engine, timeout: 15) {
        engine.crossfadeStateForTesting() != nil &&
            fixture.events.snapshot.contains(.advancedToPreloaded(
                oldAttemptID: fixture.next.attemptID, newAttemptID: third.attemptID))
    }
}
#endif

@Test(arguments: [true, false])
func seekWithoutCallbackUsesClockOrStallWatchdog(advances: Bool) async throws {
    let player = HeldSeekResultPlayer()
    let clock = ManualAVPlayerEngineClock()
    let controls = RecordingSystemMediaControls()
    let events = PlaybackEventRecorder()
    let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: false,
                                      systemMediaControls: controls)
    engine.setEventListener { events.append($0) }
    defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
    let source = InMemoryPlaybackResource(data: makePCMWave(duration: 2))
    let song = plan(resource: source)
    _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: song))
    engine.reportCurrentItemReadyForTesting(duration: 120, seekability: .seekable)
    _ = await execute(engine, .play(commandID: .init("play")))
    func sample(_ second: UInt64, _ position: Double) {
        clock.tick(isPlaying: true, mediaPosition: position, monotonicUptimeNanoseconds: second * 1_000_000_000)
    }
    sample(1, 50)
    let task = Task { await execute(engine, .seek(commandID: .init("jump"), position: 10)) }
    try await waitUntil("held native seek", engine: engine) { player.pendingCount == 1 }
    sample(2, 50)
    sample(3, 50.5)
    #expect(controls.transports.last?.1 == 10)
    if advances {
        sample(4, 10)
        sample(5, 10.5)
        #expect(controls.transports.last?.1 == 10.5)
        #expect(controls.transports.last?.2 == 1)
    } else {
        source.noteDelivery()
        sample(17, 50.5)
        sample(32, 50.5)
        #expect(!events.snapshot.contains { if case .failedAfterPartial = $0 { true } else { false } })
        sample(47, 50.5)
        #expect(events.snapshot.contains(.failedAfterPartial(attemptID: song.attemptID, position: 50, error: .transport)))
        #expect(controls.transports.last?.1 == 50)
    }
    // A late native result cannot reverse either decision.
    player.finishFirst(success: !advances)
    let outcome = await task.value
    #expect(outcome == (advances ? .completed(commandID: .init("jump"), result: .withoutData)
                                : .rejected(commandID: .init("jump"), reason: .failed(.transport))))
    #expect(events.snapshot.filter { if case .seekCompleted = $0 { true } else { false } }.count == (advances ? 1 : 0))
}

@Test(arguments: [49.9, 50.1])
func oldPlaybackCannotConfirmShortSeek(target: Double) async throws {
    let events = PlaybackEventRecorder()
    let player = HeldSeekResultPlayer()
    let clock = ManualAVPlayerEngineClock()
    let controls = RecordingSystemMediaControls()
    let engine = DulcetAVPlayerEngine(player: player, clock: clock, usesAVFoundationMediaStack: false,
                                      systemMediaControls: controls)
    engine.setEventListener { events.append($0) }
    defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
    _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan()))
    engine.reportCurrentItemReadyForTesting(duration: 120, seekability: .seekable)
    _ = await execute(engine, .play(commandID: .init("play")))
    clock.tick(isPlaying: true, mediaPosition: 50, monotonicUptimeNanoseconds: 1_000_000_000)
    clock.advanceMonotonic(by: 1)
    let first = Task { await execute(engine, .seek(commandID: .init("first"), position: 109)) }
    try await waitUntil("first held seek", engine: engine) { player.pendingCount == 1 }
    let last = Task { await execute(engine, .seek(commandID: .init("last"), position: target)) }
    try await waitUntil("replacement held seek", engine: engine) { player.pendingCount == 2 }
    clock.tick(isPlaying: true, mediaPosition: 109.1, monotonicUptimeNanoseconds: 1_500_000_000)
    clock.tick(isPlaying: true, mediaPosition: 109.6, monotonicUptimeNanoseconds: 2_000_000_000)
    #expect(controls.transports.last?.1 == target)
    clock.tick(isPlaying: true, mediaPosition: 51.5, monotonicUptimeNanoseconds: 2_500_000_000)
    clock.tick(isPlaying: true, mediaPosition: 52, monotonicUptimeNanoseconds: 3_000_000_000)
    #expect(controls.transports.last?.1 == target)
    player.finishFirst(success: true)
    player.finishFirst(success: false)
    #expect(await first.value == .rejected(commandID: .init("first"), reason: .invalidState))
    #expect(await last.value == .rejected(commandID: .init("last"), reason: .failed(.engine)))
    #expect(events.snapshot.contains(.seekFailed(attemptID: .init("attempt"), from: 50, to: target)))
    #expect(controls.transports.last?.1 == 50)
}

#if os(macOS)
@Test @MainActor func serviceResetCarriesPendingSeek() async throws {
    let player = HeldSeekResultPlayer()
    player.isMuted = true
    let session = RecordingAudioSession()
    let events = PlaybackEventRecorder()
    let engine = DulcetAVPlayerEngine(player: player, audioSession: session, systemMediaControls: RecordingSystemMediaControls())
    engine.setEventListener { events.append($0) }
    defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
    _ = await execute(engine, .prepare(commandID: .init("open"), plan: plan()))
    try await waitUntil("ready", engine: engine) { events.containsReady(seekability: .seekable) }
    let seek = Task { await execute(engine, .seek(commandID: .init("restore"), position: 1)) }
    try await waitUntil("pending restore", engine: engine) { player.pendingCount == 1 }
    session.publish(.mediaServicesReset)
    _ = await execute(engine, .pause(commandID: .init("pause")))
    try await waitUntil("replacement restored to one second", engine: engine, timeout: 5) {
        (engine.decoderItemsForTesting().first?.currentTime().seconds ?? 0) >= 0.99
    }
    player.finishFirst(success: false)
    #expect(await seek.value == .completed(commandID: .init("restore"), result: .withoutData))
    #expect(engine.currentPlayerRateForTesting() == 0)
}
#endif

#if os(macOS)
@Test @MainActor func resetBetweenReadyAndRestoreKeepsTheDestination() async throws {
    let session = RecordingAudioSession()
    let events = PlaybackEventRecorder()
    let engine = DulcetAVPlayerEngine(audioSession: session, systemMediaControls: RecordingSystemMediaControls())
    defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
    engine.setEventListener { [weak engine] event in
        events.append(event)
        guard case .ready(_, _, .seekable) = event else { return }
        // Queue both operations before the replacement can report its own readiness.
        session.publish(.mediaServicesReset)
        engine?.execute(.seek(commandID: .init("restore"), position: 1)) { result in
            #expect(result == .completed(commandID: .init("restore"), result: .withoutData))
        }
    }
    _ = await execute(engine, .prepare(commandID: .init("open"), plan: plan()))
    try await waitUntil("restore lost between Ready and replacement", engine: engine, timeout: 5) {
        events.snapshot.contains(.seekCompleted(attemptID: .init("attempt"), from: 0, to: 1))
    }
    #expect(events.snapshot.filter { if case .seekCompleted = $0 { true } else { false } }.count == 1)
    #expect(engine.currentPlayerRateForTesting() == 0)
    #expect((engine.decoderItemsForTesting().first?.currentTime().seconds ?? 0) >= 0.99)
}
#endif

#if os(macOS)
@Test @MainActor func keptRestoreFallsBackWhenReplacementHasNoRanges() async throws {
    let session = RecordingAudioSession()
    let events = PlaybackEventRecorder()
    let engine = DulcetAVPlayerEngine(audioSession: session, systemMediaControls: RecordingSystemMediaControls())
    defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
    engine.setEventListener { events.append($0) }
    _ = await execute(engine, .prepare(commandID: .init("open"), plan: plan(resource: SuspendedPlaybackResource())))
    engine.reportCurrentItemReadyForTesting(duration: nil, seekability: .unknown)
    session.publish(.mediaServicesReset)
    let restore = DispatchGroup()
    restore.enter()
    engine.execute(.seek(commandID: .init("restore"), position: 1)) { [weak engine] result in
        #expect(result == .rejected(commandID: .init("restore"), reason: .invalidState))
        restore.leave()
        engine?.execute(.play(commandID: .init("start"))) { _ in }
    }
    engine.execute(.pause(commandID: .init("barrier"))) { _ in
        #expect(restore.wait(timeout: .now()) == .timedOut)
    }
    engine.reportCurrentItemReadyForTesting(duration: nil, seekability: .unknown)
    try await waitUntil("play from zero", engine: engine) {
        events.snapshot.contains(.resumed(attemptID: .init("attempt"), position: 0))
    }
}
#endif

#if os(macOS)
/// How much of a song each read asks for, and whose turn it is on the link (spec §12.5, §12.8). Every
/// answer goes the app's own way, through its session, its check of the range and its loader; only the
/// server is made up, and the link has a clock of its own: how long a piece takes is a number the test
/// chooses.
@Suite(.serialized)
struct PlaybackPieceTests {
    private static let kilobyte: Int64 = 1024
    private static let gate: Int64 = 2 * 1024 * 1024

    private func engine(_ link: PieceLink, _ player: AVQueuePlayer = AVQueuePlayer()) -> DulcetAVPlayerEngine {
        player.isMuted = true
        return DulcetAVPlayerEngine(player: player, clock: DulcetAVPlayerEngineSystemClock(),
            usesAVFoundationMediaStack: true, systemMediaControls: RecordingSystemMediaControls(),
            linkPace: DulcetPlaybackLinkPace(now: { link.now }))
    }

    private func play(_ song: PieceSong, on engine: DulcetAVPlayerEngine, _ events: PlaybackEventRecorder) async throws {
        engine.setEventListener { events.append($0) }
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan(resource: song.resource, expectedContainer: .mp3)))
        _ = await execute(engine, .play(commandID: .init("play")))
        try await waitUntil("the song did not play", engine: engine) { events.containsProgressBegan }
    }

    @Test
    func theNextPieceGrowsOnlyWhileWaitingForItIsSafe() {
        func next(_ kilobytes: Int64, _ link: DulcetPlaybackLink?, _ bytesPerSecond: Double?, lead: TimeInterval = 0,
                  fromTheTop: Bool = false) -> Int64 {
            DulcetPlaybackPieces.next(after: kilobytes * 1024, link: link, bytesPerSecond: bytesPerSecond, lead: lead,
                                      fromTheTop: fromTheTop) / 1024
        }
        let quick = DulcetPlaybackLink(wait: 0.25, secondsPerByte: 1 / 4_000_000)
        // Straight to the largest behind the opening, by doubling everywhere else.
        #expect(next(256, quick, 24_000, fromTheTop: true) == 1024)
        #expect([128, 256, 512, 1024].map { next($0, quick, 24_000) } == [256, 512, 1024, 1024])
        // 128 KB take 2.8 s, 256 KB 4.1 s, 512 KB 6.8 s: as much as the music to come allows, less two seconds.
        let slow = DulcetPlaybackLink(wait: 1.4, secondsPerByte: 1 / 97_000)
        #expect([0, 5.5, 6.5, 60].map { next(256, slow, 24_000, lead: $0) } == [128, 192, 256, 512])
        #expect(next(1024, slow, 24_000, lead: 9) == 512)
        // At a new place: 128 kbit/s, 256, 320, and what no MP3 has.
        #expect([16_000, 32_000, 40_000, 100_000].map { DulcetPlaybackPieces.first(bytesPerSecond: $0) / 1024 } == [128, 128, 192, 256])
        // Before the first sound twice the last piece, or more where the link carries it.
        func unheard(_ kilobytes: Int64, _ link: DulcetPlaybackLink?) -> Int64 {
            DulcetPlaybackPieces.next(after: kilobytes * 1024, link: link, bytesPerSecond: nil, lead: 0, fromTheTop: true,
                                      unheard: true) / 1024
        }
        #expect([slow, nil].map { unheard(128, $0) } == [256, 256])
        #expect(unheard(128, quick) == 1024)
        // Nobody listens to it yet, or nothing is known of the link.
        #expect(next(256, slow, nil, fromTheTop: true) == 128)
        #expect(next(256, nil, 24_000, fromTheTop: true) == 128)
    }

    /// 320 kbit/s over a link just fast enough for it, but only in large pieces: 512 KB last 13.11 s and
    /// take 13.28, 768 KB last 19.66 and take 19.52.
    @Test
    func noPieceIsTooSmallToCarryTheSong() {
        let link = DulcetPlaybackLink(wait: 0.8, secondsPerByte: 1 / 42_000)
        var length = DulcetPlaybackPieces.first(bytesPerSecond: 40_000), ahead: TimeInterval = 0
        for _ in 0..<200 {
            length = DulcetPlaybackPieces.next(after: length, link: link, bytesPerSecond: 40_000, lead: ahead, fromTheTop: false)
            #expect(length >= 768 * Self.kilobyte)
            ahead = max(0, ahead - link.seconds(for: length)) + Double(length) / 40_000
        }
        #expect(ahead > 30, "the song pulls away from the listener")
        // Slower than the song: gaps can't be avoided, and the pieces stay at a middle size.
        let hopeless = DulcetPlaybackLink(wait: 0.8, secondsPerByte: 1 / 30_000)
        #expect(DulcetPlaybackPieces.next(after: 128 * Self.kilobyte, link: hopeless, bytesPerSecond: 40_000, lead: 0, fromTheTop: false)
            == 256 * Self.kilobyte)
    }

    /// 128 kbit/s at 16,250 bytes a second: only 1 MB would carry it, and that takes 65 s.
    @Test(arguments: [(0, Int64(256)), (5, 256), (20, 256), (40, 512), (60, 1024)])
    func noSizeIsWorthALongSilence(lead: TimeInterval, kilobytes: Int64) {
        let link = DulcetPlaybackLink(wait: 0.8, secondsPerByte: 1 / 16_250)
        #expect(DulcetPlaybackPieces.next(after: 256 * Self.kilobyte, link: link, bytesPerSecond: 16_000, lead: lead, fromTheTop: false)
            == kilobytes * Self.kilobyte)
    }

    /// What is handed over counts from the first piece asked for with the music on, less what was heard,
    /// and a jump begins the count afresh.
    @Test
    func theLeadCountsFromTheMusicAndAfreshAfterAJump() {
        var lead = DulcetPlaybackLead(), listening = DulcetPlaybackListening()
        func seconds(_ kilobytes: Int64, played: TimeInterval) -> TimeInterval {
            listening.played = played
            return lead.seconds(at: kilobytes * 1000, bytesPerSecond: 20_000, listening)
        }
        #expect(seconds(200, played: 0) == 0)
        #expect(seconds(400, played: 1) == 0)
        #expect(seconds(1000, played: 6) == 25)
        listening.rate = 2
        #expect(seconds(1000, played: 7) == 27)
        listening.jumps = 1
        #expect(seconds(1200, played: 7) == 0)
        #expect(seconds(1400, played: 8) == 0)
        #expect(seconds(1600, played: 10) == 9)
    }

    @Test
    func aMeasurementOfAnotherNetworkIsForgotten() {
        let link = PieceLink(wait: 0, bytesPerSecond: 1), pace = DulcetPlaybackLinkPace(now: { link.now })
        let timing = DulcetPlaybackTransferTiming(bytes: 256 * Self.kilobyte, wait: 1, total: 3)
        pace.note(timing)
        #expect(pace.link != nil && pace.isSlow)
        pace.networkChanged()
        #expect(pace.link == nil)
        link.passes(2)
        pace.note(timing)
        #expect(pace.link == nil, "it was asked for on the network before")
        link.passes(2)
        pace.note(timing)
        #expect(pace.link != nil)
    }

    /// The phone leaves its Wi-Fi while the opening of the next song is on its way. What the Wi-Fi was
    /// like is no reason to ask for 1 MiB now.
    @Test
    func aSongThatOpensAcrossANetworkChangeGoesOnWithASmallPiece() async throws {
        let link = PieceLink(wait: 0.1, bytesPerSecond: 4_000_000)
        let first = PieceSong(link, waitsFrom: Self.gate), second = PieceSong(link, waitsFrom: Self.gate)
        let events = PlaybackEventRecorder(), engine = engine(link)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        try await play(first, on: engine, events)
        // Once the engine has done one more thing, it has told the song, too.
        second.halfwayThroughItsOpening { [weak engine] in
            link.changes(to: .init(wait: 1.4, bytesPerSecond: 97_000))
            engine?.wakeTransportRetries(topologyChanged: true)
            let told = DispatchSemaphore(value: 0)
            engine?.execute(.setRate(commandID: .init("same"), rate: 1)) { _ in told.signal() }
            #expect(told.wait(timeout: .now() + 10) == .success)
        }
        _ = await execute(engine, .handOver(commandID: .init("next"),
            plan: plan(resource: second.resource, expectedContainer: .mp3, session: "next", attempt: "next"), playing: true))
        let opening = 256 * Self.kilobyte
        try await waitUntil("nothing followed the opening", engine: engine) { second.ranges.contains { $0.start == opening } }
        #expect(second.ranges.filter { $0.start == 0 }.map(\.length) == [opening])
        #expect(second.ranges.first { $0.start == opening }?.length == 128 * Self.kilobyte)
    }

    /// Played twice as fast, the first piece at a new place lasts half as long.
    @Test
    func aJumpAsksForMoreOfASongThatIsPlayedFaster() async throws {
        let link = PieceLink(wait: 0.5, bytesPerSecond: 4_000_000)
        let song = PieceSong(link, waitsFrom: Self.gate, file: PieceSong.loudSilence, afterTheJump: 3_900_000)
        let events = PlaybackEventRecorder(), engine = engine(link)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        try await play(song, on: engine, events)
        song.answers(from: song.afterTheJump)
        _ = await execute(engine, .setRate(commandID: .init("faster"), rate: 2))
        #expect(await execute(engine, .seek(commandID: .init("jump"), position: 100))
            == .completed(commandID: .init("jump"), result: .withoutData))
        #expect(song.rangesAfterTheJump.first?.length == 256 * Self.kilobyte, "\(song.ranges)")
    }

    /// The player asks for two bytes first and then again from the top. The second answer comes from
    /// memory and says nothing about the link; the first one took 4.1 s.
    @Test
    func theFirstSongOnASlowLinkGoesOnWithASmallPiece() async throws {
        let link = PieceLink(wait: 1.4, bytesPerSecond: 97_000)
        let song = PieceSong(link, waitsFrom: Self.gate), events = PlaybackEventRecorder(), engine = engine(link)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        let questions = OSAllocatedUnfairLock(initialState: [Int64]())
        engine.setResourceLoaderTraceHandlerForTesting { event in
            if case let .started(_, offset, length, _, _) = event, offset == 0 { questions.withLock { $0.append(length) } }
        }
        try await play(song, on: engine, events)
        let opening = 256 * Self.kilobyte
        try await waitUntil("nothing followed the opening", engine: engine) { song.ranges.contains { $0.start == opening } }
        let lengths = questions.withLock { $0 }
        #expect(lengths.first == 2 && lengths.count >= 2, "the player asked for two bytes, and from the top again: \(lengths)")
        #expect(song.ranges.filter { $0.start == 0 }.map(\.length) == [opening], "one trip for both questions")
        #expect(song.ranges.first { $0.start == opening }?.length == 128 * Self.kilobyte)
    }

    /// 6 MB of cover come before the first sound. In pieces of 128 KB they would take more than the two
    /// minutes a start has.
    @Test
    func aLargeCoverOnASlowLinkComesInGrowingPieces() async throws {
        let link = PieceLink(wait: 1.4, bytesPerSecond: 97_000), cover: Int64 = 6 * 1024 * Self.kilobyte
        let song = PieceSong(link, waitsFrom: .max, file: PieceSong.silence(behindACoverOf: Int(cover)))
        let events = PlaybackEventRecorder(), engine = engine(link)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        let questions = OSAllocatedUnfairLock(initialState: [Int64]())
        engine.setResourceLoaderTraceHandlerForTesting { event in
            if case let .started(_, offset, _, _, _) = event { questions.withLock { $0.append(offset) } }
        }
        try await play(song, on: engine, events)
        let way = song.ranges.filter { $0.start < cover }
        #expect(way.prefix(5).map { $0.length / Self.kilobyte } == [256, 128, 256, 512, 1024])
        let seconds = way.reduce(0) { $0 + DulcetPlaybackLink(wait: 1.4, secondsPerByte: 1 / 97_000).seconds(for: $1.length) }
        #expect(seconds < 90, "\(way.map { $0.length / Self.kilobyte })")
        #expect(questions.withLock { $0 }.allSatisfy { $0 == 0 || $0 >= cover }, "the player reads through the cover in one go")
    }

    /// The same song while another one plays: its pieces stay small, or one of them could be what a jump in the
    /// audible song has to wait for. Once it is the one to be heard, they grow.
    @Test
    func aPreparedSongReadsItsCoverInSmallPiecesUntilItIsHeard() async throws {
        let link = PieceLink(wait: 1.4, bytesPerSecond: 97_000), cover: Int64 = 6 * 1024 * Self.kilobyte
        let first = PieceSong(link, waitsFrom: .max)
        let second = PieceSong(link, waitsFrom: 1024 * Self.kilobyte, file: PieceSong.silence(behindACoverOf: Int(cover)))
        let events = PlaybackEventRecorder(), player = AVQueuePlayer(), engine = engine(link, player)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        try await play(first, on: engine, events)
        let next = plan(resource: second.resource, expectedContainer: .mp3, session: "next", attempt: "next")
        _ = await execute(engine, .preloadNext(commandID: .init("preload"), plan: next))
        try await waitUntil("the next song did not get that far", engine: engine) { second.waits }
        let small = second.ranges.filter { $0.start > 0 }
        #expect(small.count >= 6 && small.allSatisfy { $0.length == 128 * Self.kilobyte }, "\(second.ranges)")

        player.advanceToNextItem()
        try await waitUntil("the next song did not take over", engine: engine) {
            events.containsAdvance(old: .init("attempt"), new: next.attemptID)
        }
        second.answersEverything()
        try await waitUntil("the next song did not play", engine: engine) { events.progressBeganAttemptIDs.contains(next.attemptID) }
        let last = try #require(small.last).start
        let grown = second.ranges.filter { $0.start > last && $0.start < cover }.map { $0.length / Self.kilobyte }
        #expect(grown.prefix(4) == [256, 512, 1024, 1024], "\(second.ranges)")
    }

    /// An M4A can have its index behind the music, with the cover in it. The player asks for it at a place
    /// of its own, and the song is no nearer to being heard there than at the top.
    @Test
    func aLargeCoverInAnIndexAtTheEndComesInGrowingPieces() async throws {
        let link = PieceLink(wait: 1.4, bytesPerSecond: 97_000), cover = 6 * 1024 * 1024
        let (file, index) = try await PieceSong.m4a(withACoverOf: cover)
        // The music in between stays away. Answered at once, as here, it can all be in before the player
        // turns to the index.
        let song = PieceSong(link, waitsFrom: 512 * Self.kilobyte, file: file, .mp4)
        song.answers(from: index - 128 * Self.kilobyte)
        let events = PlaybackEventRecorder(), engine = engine(link)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        engine.setEventListener { events.append($0) }
        _ = await execute(engine, .prepare(commandID: .init("prepare"), plan: plan(resource: song.resource, expectedContainer: .mp4)))
        try await waitUntil("the song did not open", engine: engine, mediaState: { "\(song.ranges)" }) {
            events.snapshot.contains { if case .ready = $0 { true } else { false } }
        }
        // It asks for the index a little before it begins, and once more a little on.
        let way = song.ranges.filter { $0.start > index - 128 * Self.kilobyte }.map { $0.length / Self.kilobyte }
        #expect(way.first == 128 && way.count { $0 == 1024 } >= 4, "\(song.ranges)")
        let seconds = song.ranges.reduce(0) { $0 + DulcetPlaybackLink(wait: 1.4, secondsPerByte: 1 / 97_000).seconds(for: $1.length) }
        #expect(seconds < 100, "\(song.ranges)")
    }

    enum Jump: CaseIterable {
        /// Every size is here in a moment.
        case quick
        /// 128 KB last 8.2 s and take 2.8.
        case slow
        /// 128 KB last 8.2 s and take 8.9. From 256 KB on, a piece lasts longer than it takes.
        case barelyFastEnough
        var speed: PieceLink.Speed {
            switch self {
            case .quick: .init(wait: 0.5, bytesPerSecond: 4_000_000)
            case .slow: .init(wait: 1.4, bytesPerSecond: 97_000)
            case .barelyFastEnough: .init(wait: 1.6, bytesPerSecond: 18_000)
            }
        }
    }

    @Test(arguments: Jump.allCases)
    func aJumpStartsWithASmallPieceAndGrowsAsTheLinkAllows(jump: Jump) async throws {
        let link = PieceLink(jump.speed)
        let song = PieceSong(link, waitsFrom: Self.gate), events = PlaybackEventRecorder()
        let engine = engine(link)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        try await play(song, on: engine, events)
        #expect(song.ranges.first?.length == 256 * Self.kilobyte)
        song.answers(from: song.afterTheJump)
        #expect(await execute(engine, .seek(commandID: .init("jump"), position: 400))
            == .completed(commandID: .init("jump"), result: .withoutData))
        try await waitUntil("the jump asked for too little", engine: engine, mediaState: { "\(song.ranges)" }) {
            song.rangesAfterTheJump.count >= 6
        }
        // The player sometimes looks at the first 64 KB on their own, or asks a second time a little on.
        let sizes = song.rangesAfterTheJump.map { $0.length / 1024 }.filter { $0 != 64 }
        let small = sizes.prefix { $0 == 128 }.count, further = Array(sizes.dropFirst(small))
        switch jump {
        case .quick: #expect((1...2).contains(small) && further.prefix(3) == [256, 512, 1024], "\(sizes)")
        case .slow: #expect(small >= 2 && sizes.prefix(4).allSatisfy { $0 <= 256 }, "\(sizes)")
        case .barelyFastEnough: #expect((1...2).contains(small) && further.count >= 2 && further.allSatisfy { $0 >= 256 }, "\(sizes)")
        }
    }

    /// The song after a slow one opens with a small piece, though nothing but the opening of the first one
    /// was ever read, and its two reads from the top still ask for the same bytes, which one answer serves.
    @Test
    func aSongOpensSmallOnALinkJustSeenToBeSlow() async throws {
        let link = PieceLink(wait: 1.4, bytesPerSecond: 97_000)
        let first = PieceSong(link, waitsFrom: 256 * Self.kilobyte), second = PieceSong(link, waitsFrom: Self.gate)
        let events = PlaybackEventRecorder(), engine = engine(link)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        try await play(first, on: engine, events)
        _ = await execute(engine, .handOver(commandID: .init("next"),
            plan: plan(resource: second.resource, expectedContainer: .mp3, session: "next", attempt: "next"), playing: true))
        try await waitUntil("the second song did not open", engine: engine) { second.ranges.count >= 3 }
        #expect(second.ranges.filter { $0.start == 0 }.map(\.length) == [128 * Self.kilobyte])
    }

    enum NextSong: CaseIterable { case mp3, flacWithCovers }

    /// The audible song has nothing to play after a jump: the one prepared behind it finishes the piece
    /// it is reading and asks for nothing more until the music is back. That holds for the reads a FLAC's
    /// own reader makes, too: behind the first 8 KB it wants the covers' surroundings.
    @Test(arguments: NextSong.allCases)
    func theNextSongLeavesTheLinkToASongThatWaitsForItsBytes(next: NextSong) async throws {
        let link = PieceLink(wait: 0.5, bytesPerSecond: 4_000_000)
        let first = PieceSong(link, waitsFrom: Self.gate), second = next == .mp3 ? PieceSong(link, waitsFrom: 0)
            : PieceSong(link, waitsFrom: 0, file: FLACOpeningTests.file([FLACOpeningTests.comments, FLACOpeningTests.cover,
                FLACOpeningTests.cover, FLACOpeningTests.padding], frames: 90), .flac)
        let events = PlaybackEventRecorder(), engine = engine(link)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        try await play(first, on: engine, events)
        _ = await execute(engine, .preloadNext(commandID: .init("preload"),
            plan: plan(resource: second.resource, expectedContainer: next == .mp3 ? .mp3 : .flac, session: "next", attempt: "next")))
        try await waitUntil("the next song was not prepared", engine: engine) { second.waits }
        async let jump = execute(engine, .seek(commandID: .init("jump"), position: 400))
        try await waitUntil("the jump asked for nothing", engine: engine) { !first.rangesAfterTheJump.isEmpty }

        second.answersEverything()
        // Long enough for a dozen pieces, had it gone on.
        try await Task.sleep(for: .milliseconds(400))
        #expect(second.ranges.count == 1, "\(second.ranges)")
        #expect(second.cancelled == 0, "the piece under way is not thrown away")

        first.answersEverything()
        #expect(await jump == .completed(commandID: .init("jump"), result: .withoutData))
        try await waitUntil("the next song did not go on", engine: engine) { second.ranges.count > 1 }
        #expect(second.cancelled == 0)
    }

    /// The player's notice of a stall can arrive when the music is back already, and no change of its
    /// status follows. Time that moves ends the wait then, for the listener and for the next song.
    @Test
    func aStallNoticeThatComesLateDoesNotStopTheNextSong() async throws {
        let link = PieceLink(wait: 0.5, bytesPerSecond: 4_000_000)
        let first = PieceSong(link, waitsFrom: Self.gate), second = PieceSong(link, waitsFrom: 0)
        let events = PlaybackEventRecorder(), player = AVQueuePlayer(), engine = engine(link, player)
        defer { engine.execute(.release(commandID: .init("release"))) { _ in } }
        try await play(first, on: engine, events)
        _ = await execute(engine, .preloadNext(commandID: .init("preload"),
            plan: plan(resource: second.resource, expectedContainer: .mp3, session: "next", attempt: "next")))
        try await waitUntil("the next song was not prepared", engine: engine) { second.waits }
        let before = events.snapshot.count, changes = OSAllocatedUnfairLock(initialState: 0)
        let status = player.observe(\.timeControlStatus) { _, _ in changes.withLock { $0 += 1 } }
        defer { status.invalidate() }
        engine.reportCurrentItemStalledForTesting()
        second.answersEverything()
        try await waitUntil("the next song did not go on", engine: engine, timeout: 10) { second.ranges.count > 1 }
        let stalls = events.snapshot.dropFirst(before).compactMap { event -> Bool? in
            switch event {
            case .buffering: true
            case .bufferingEnded: false
            default: nil
            }
        }
        #expect(stalls == [true, false])
        #expect(changes.withLock { $0 } == 0, "the player's own word can't have ended it")
    }
}

final class PieceLink: @unchecked Sendable {
    struct Speed: Sendable, CustomTestStringConvertible {
        let wait: TimeInterval
        let bytesPerSecond: Double
        var testDescription: String { "\(wait) s and \(Int(bytesPerSecond)) bytes/s" }
    }
    var speed: Speed { lock.withLock { current } }
    private var current: Speed
    private let lock = NSLock()
    private var instant = ContinuousClock.now
    init(_ speed: Speed) { current = speed }
    func changes(to speed: Speed) { lock.withLock { current = speed } }
    convenience init(wait: TimeInterval, bytesPerSecond: Double) { self.init(.init(wait: wait, bytesPerSecond: bytesPerSecond)) }
    var now: ContinuousClock.Instant { lock.withLock { instant } }
    func passes(_ seconds: TimeInterval) { lock.withLock { instant += .seconds(seconds) } }
}

/// A server with one song: eleven minutes of silence, unless it is given another file. It answers below
/// `waitsFrom`, and beyond it only once told to. The player looks at the end of a file before it plays
/// the beginning, so that is never kept waiting. Every answer takes a moment: from a source that takes
/// none, AVFoundation now and then reads on to a new place instead of asking there.
private final class PieceSong: @unchecked Sendable {
    /// 128 kbit/s, no tag: 417 bytes for every 26 ms.
    private static let silence: Data = {
        let frame = Data([0xff, 0xfb, 0x90, 0]) + Data(count: 413)
        return (0..<25_000).reduce(into: Data()) { data, _ in data += frame }
    }()
    static func silence(behindACoverOf count: Int) -> Data {
        func bytes(_ value: Int, bits: Int) -> [UInt8] { (0..<4).map { UInt8(value >> ((3 - $0) * bits) & (1 << bits - 1)) } }
        let picture = Data([0]) + Data("image/jpeg".utf8) + Data([0, 3, 0, 0xff, 0xd8, 0xff, 0xe0]) + Data(count: count)
        let frame = Data("APIC".utf8) + Data(bytes(picture.count, bits: 8)) + Data([0, 0]) + picture
        return Data("ID3".utf8) + Data([3, 0, 0]) + Data(bytes(frame.count, bits: 7)) + frame + silence
    }
    /// Two minutes of silence as AAC, then room for as much as 320 kbit/s would take, then the index with a
    /// cover in it, as an app writes a file it does not prepare for the network. With where the index begins.
    static func m4a(withACoverOf count: Int) async throws -> (file: Data, index: Int64) {
        func number(_ value: Int) -> Data { withUnsafeBytes(of: UInt32(value).bigEndian) { Data($0) } }
        func atom(_ name: String, _ body: Data) -> Data { number(body.count + 8) + Data(name.utf8) + body }
        func atoms(_ data: Data) -> [(name: String, body: Data)] {
            var found: [(String, Data)] = [], at = data.startIndex
            while at + 8 <= data.endIndex {
                var size = data[at..<at + 4].reduce(0) { $0 << 8 | Int($1) }, head = 8
                if size == 1 { size = data[at + 8..<at + 16].reduce(0) { $0 << 8 | Int($1) }; head = 16 }
                if size == 0 { size = data.endIndex - at }
                found.append((String(decoding: data[at + 4..<at + 8], as: UTF8.self), Data(data[at + head..<at + size])))
                at += size
            }
            return found
        }
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("\(UUID().uuidString).m4a")
        defer { try? FileManager.default.removeItem(at: url) }
        try {
            let audio = try AVAudioFile(forWriting: url, settings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 44_100,
                AVNumberOfChannelsKey: 2, AVEncoderBitRateKey: 128_000])
            let second = try #require(AVAudioPCMBuffer(pcmFormat: audio.processingFormat, frameCapacity: 44_100))
            second.frameLength = 44_100
            for _ in 0..<120 { try audio.write(from: second) }
        }()
        let written = try Data(contentsOf: url), parts = atoms(written)
        let index = try #require(parts.first { $0.name == "moov" }).body
        let cover = atom("data", number(13) + number(0) + Data([0xff, 0xd8, 0xff, 0xe0]) + Data(count: count))
        let handler = atom("hdlr", number(0) + number(0) + Data("mdirappl".utf8) + Data(count: 9))
        let tags = atom("udta", atom("meta", number(0) + handler + atom("ilst", atom("covr", cover))))
        let moov = atoms(index).filter { $0.name != "udta" }.reduce(into: Data()) { $0 += atom($1.name, $1.body) } + tags
        // What was the index is free space now. Nothing before it moves, so the places it names stay right.
        var file = written
        let old = try #require(file.range(of: Data("moov".utf8), options: parts.last?.name == "moov" ? .backwards : []))
        file.replaceSubrange(old, with: Data("free".utf8))
        file += atom("free", Data(count: 4_800_000))
        let place = Int64(file.count)
        return (file + atom("moov", moov), place)
    }
    /// 320 kbit/s for 130 s.
    static let loudSilence: Data = {
        let frame = Data([0xff, 0xfb, 0xe0, 0]) + Data(count: 1040)
        return (0..<5_000).reduce(into: Data()) { data, _ in data += frame }
    }()
    /// A little before the place the test jumps to: 400 s of the usual song.
    let afterTheJump: Int64
    let resource: DulcetURLSessionPlaybackResource
    private let link: PieceLink
    private let file: Data
    private let host = "\(UUID().uuidString.lowercased()).invalid"
    private let queue = DispatchQueue(label: "dulcet.tests.piece-song")
    private let checked = OSAllocatedUnfairLock(initialState: 0)
    private let lock = NSLock()
    private var waitsFrom: Int64
    private var answersFrom = Int64.max
    private var asked: [DulcetPlaybackByteRange] = []
    private var waiting: [PieceProtocol] = []
    private var given = 0
    private var opens: (@Sendable () -> Void)?

    init(_ link: PieceLink, waitsFrom: Int64, file: Data = PieceSong.silence, _ container: DulcetAudioContainer = .mp3,
         afterTheJump: Int64 = 6_300_000) {
        self.link = link
        self.afterTheJump = afterTheJump
        self.waitsFrom = waitsFrom
        self.file = file
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [PieceProtocol.self]
        let way = PieceWay(host)
        resource = DulcetURLSessionPlaybackResource(expectedContainer: container, authorizer: way,
            validator: RangeCheck { [checked] in checked.withLock { $0 += 1 } },
            redirectEvaluator: way, sessionConfiguration: configuration, transportRetry: .playback, monotonicNow: { link.now })
        PieceProtocol.songs.withLock { $0[host] = { [weak self] in self?.arrives($0) } }
    }
    deinit { PieceProtocol.songs.withLock { $0[host] = nil } }

    var ranges: [DulcetPlaybackByteRange] { lock.withLock { asked } }
    var rangesAfterTheJump: [DulcetPlaybackByteRange] {
        ranges.filter { $0.start >= afterTheJump && $0.start < file.count - 128 * 1024 }
    }
    var waits: Bool { lock.withLock { !waiting.isEmpty } }
    var cancelled: Int { lock.withLock { given } }

    /// Between the first bytes of its first answer from the top and the rest.
    func halfwayThroughItsOpening(_ work: @escaping @Sendable () -> Void) { lock.withLock { opens = work } }

    /// Beyond `start` at once from now on. What it was asked for before goes on waiting.
    func answers(from start: Int64) { lock.withLock { answersFrom = start } }

    func answersEverything() {
        let held = lock.withLock { () -> [PieceProtocol] in
            waitsFrom = .max
            defer { waiting = [] }
            return waiting
        }
        held.forEach { request in queue.async { self.answer(request) } }
    }

    private func arrives(_ request: PieceProtocol) {
        request.givenUp = { [weak self] in
            guard let self else { return }
            lock.withLock {
                if waiting.contains(where: { $0 === request }) { given += 1 }
                waiting.removeAll { $0 === request }
            }
        }
        let now = lock.withLock { () -> Bool in
            asked.append(request.range)
            let now = request.range.start < waitsFrom || request.range.start >= answersFrom
                || request.range.endInclusive == Int64(file.count) - 1
            if !now { waiting.append(request) }
            return now
        }
        if now { queue.asyncAfter(deadline: .now() + .milliseconds(20)) { self.answer(request) } }
    }

    /// The link's clock goes on only when the session has read it: for the head once bytes behind it are
    /// in, and for the end once the answer is checked.
    private func answer(_ request: PieceProtocol) {
        let start = Int(request.range.start), body = Data(file.dropFirst(start).prefix(Int(request.range.length)))
        let first = max(1, min(16 * 1024, body.count / 2)), received = resource.receivedPlaybackBytes
        link.passes(link.speed.wait)
        request.head("bytes \(start)-\(start + body.count - 1)/\(file.count)", body.count)
        request.body(body.prefix(first))
        request.goesOn { self.resource.receivedPlaybackBytes > received }
        let opens = start > 0 ? nil : lock.withLock { () -> (@Sendable () -> Void)? in
            defer { self.opens = nil }
            return self.opens
        }
        opens?()
        link.passes(Double(body.count) / link.speed.bytesPerSecond)
        let before = checked.withLock { $0 }
        request.body(body.dropFirst(first), isLast: true)
        request.goesOn { self.checked.withLock { $0 } > before }
    }
}

private final class PieceProtocol: URLProtocol, @unchecked Sendable {
    /// By host: what one test left running never reaches the next.
    static let songs = OSAllocatedUnfairLock<[String: @Sendable (PieceProtocol) -> Void]>(initialState: [:])
    var givenUp: (@Sendable () -> Void)?
    private var loop: RunLoop?
    private enum State { case running, finished, stopped }
    private let state = OSAllocatedUnfairLock(initialState: State.running)
    private var stopped: Bool { state.withLock { $0 == .stopped } }
    /// Not before `condition`, unless it was given up. The system also stops one that has finished.
    func goesOn(when condition: () -> Bool) {
        let deadline = Date(timeIntervalSinceNow: 5)
        while !condition(), !stopped, Date() < deadline { usleep(500) }
    }
    var range: DulcetPlaybackByteRange {
        let ends = (request.value(forHTTPHeaderField: "Range") ?? "").dropFirst(6).split(separator: "-").compactMap { Int64($0) }
        return .init(start: ends[0], endInclusive: ends[1])
    }
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        loop = .current
        Self.songs.withLock { $0[request.url?.host() ?? ""] }?(self)
    }
    override func stopLoading() {
        state.withLock { if $0 == .running { $0 = .stopped } }
        givenUp?()
    }
    func head(_ contentRange: String, _ length: Int) {
        loop?.perform { [self] in
            guard !stopped else { return }
            client?.urlProtocol(self, didReceive: HTTPURLResponse(url: request.url!, statusCode: 206, httpVersion: "HTTP/1.1",
                headerFields: ["Content-Length": "\(length)", "Content-Range": contentRange, "Accept-Ranges": "bytes"])!,
                cacheStoragePolicy: .notAllowed)
        }
    }
    func body(_ data: Data, isLast: Bool = false) {
        loop?.perform { [self] in
            guard !stopped else { return }
            if isLast { state.withLock { $0 = .finished } }
            client?.urlProtocol(self, didLoad: Data(data))
            if isLast { client?.urlProtocolDidFinishLoading(self) }
        }
    }
}

/// What the core checks of an answer before a byte of it is used: a refusal, an error the server wrote
/// into a good answer, that the bytes are the range that was asked for, and how a song begins.
private final class RangeCheck: DulcetPlaybackResponseValidating {
    private let asked: @Sendable () -> Void
    init(_ asked: @escaping @Sendable () -> Void) { self.asked = asked }
    func validate(response: DulcetPlaybackHTTPResponse, expectedContainer: DulcetAudioContainer,
        requestedRange: DulcetPlaybackByteRange, requiresAudioSignature: Bool) -> DulcetPlaybackResponseValidation {
        asked()
        if response.statusCode == 401 { return .rejected(error: .authentication, refreshReason: .unauthorized) }
        let refused = DulcetPlaybackResponseValidation.rejected(error: .protocolViolation, refreshReason: .validationFailed)
        if response.body.prefix(64).range(of: Data("subsonic-response".utf8)) != nil { return refused }
        let length: Int64
        switch response.statusCode {
        case 206:
            guard let match = response.contentRange?.wholeMatch(of: #/bytes (\d+)-(\d+)\/(\d+)/#), let start = Int64(match.1),
                  let end = Int64(match.2), let total = Int64(match.3), start == requestedRange.start,
                  end <= requestedRange.endInclusive, end - start + 1 == Int64(response.body.count), total > end else { return refused }
            length = total
        case 200:
            guard requestedRange.start == 0, response.contentLength ?? Int64(response.body.count) == Int64(response.body.count) else { return refused }
            length = Int64(response.body.count)
        default: return refused
        }
        let signature = switch expectedContainer {
        case .flac: response.body.starts(with: Data("fLaC".utf8))
        case .mp4: response.body.dropFirst(4).starts(with: Data("ftyp".utf8))
        default: response.body.starts(with: Data("ID3".utf8)) || response.body.starts(with: [0xff, 0xfb])
        }
        guard !requiresAudioSignature || signature else { return .rejected(error: .undecodable, refreshReason: nil) }
        return .accepted(contentInformation: .init(contentLength: length, supportsByteRanges: response.statusCode == 206,
            container: expectedContainer))
    }
}

private final class PieceWay: DulcetPlaybackRequestAuthorizing, DulcetPlaybackRedirectEvaluating {
    private final class Done: DulcetPlaybackResourceLoadOperation { func cancel() {} }
    private let host: String
    init(_ host: String) { self.host = host }
    func authorize(range: DulcetPlaybackByteRange,
        completion: @escaping @Sendable (Result<DulcetPlaybackAuthorizedRequest, DulcetPlaybackFailure>) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        var request = URLRequest(url: URL(string: "https://\(host)/stream")!, timeoutInterval: 60)
        request.setValue("bytes=\(range.start)-\(range.endInclusive)", forHTTPHeaderField: "Range")
        completion(.success(.init(request: request)))
        return Done()
    }
    func evaluate(sourceURL: URL, proposedURL: URL, redirectsAlreadyFollowed: Int) -> DulcetPlaybackRedirectDecision { .reject(.transport) }
}
#endif
