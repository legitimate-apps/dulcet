import XCTest
@testable import DulcetKit

/// Spec §29.4: whether a song is asked for in Dolby Atmos. The switch is Apple Music's: Always On
/// asks for every song with a mix, Off for none, Automatic only while the output can render it.
final class DolbyAtmosTests: XCTestCase {
    func testTheDecisionFollowsTheSwitchTheOutputAndTheSong() {
        let output = DulcetAtmosOutput(spatialAudioEnabled: false, outputChannels: 2)
        let spatial = DulcetAtmosOutput(spatialAudioEnabled: true, outputChannels: 2)
        let surround = DulcetAtmosOutput(spatialAudioEnabled: false, outputChannels: 6)
        for (mode, route, hasMix, expected) in [
            (DulcetDolbyAtmosMode.alwaysOn, output, true, true),
            (.alwaysOn, spatial, true, true),
            (.alwaysOn, output, false, false),
            (.off, spatial, true, false),
            (.off, surround, true, false),
            (.off, output, true, false),
            (.automatic, output, true, false),
            (.automatic, spatial, true, true),
            (.automatic, surround, true, true),
            (.automatic, spatial, false, false),
        ] {
            XCTAssertEqual(
                DulcetAtmosDecision.asksForAtmos(mode: mode, output: route, songHasMix: hasMix),
                expected, "\(mode) \(route) mix=\(hasMix)"
            )
        }
    }

    func testAutomaticIsTheDefaultAndStoredNamesRoundTrip() {
        XCTAssertEqual(DulcetDolbyAtmosMode(storedName: nil), .automatic)
        XCTAssertEqual(DulcetDolbyAtmosMode(storedName: "something-else"), .automatic)
        for mode in DulcetDolbyAtmosMode.allCases {
            XCTAssertEqual(DulcetDolbyAtmosMode(storedName: mode.rawValue), mode)
        }
        XCTAssertEqual(DulcetDolbyAtmosMode.allCases, [.automatic, .alwaysOn, .off],
                       "the order Apple Music lists them")
    }

    func testOnlyAMissingMixBeforeTheAtmosAttemptStartsFallsBackToStereo() {
        let song = DulcetProviderItemID(providerInstanceID: "server", rawID: "song")
        let atmos = (attemptID: "a1", item: song)
        let missing = DulcetPlaybackEvent.failedBeforeStart(attemptID: DulcetPlaybackAttemptID("a1"), error: .server(code: 70))
        XCTAssertEqual(DulcetAtmosFallback.itemFallingBack(missing, atmosAttempt: atmos), song)
        XCTAssertNil(DulcetAtmosFallback.itemFallingBack(missing, atmosAttempt: nil), "a stereo attempt is a missing song")
        XCTAssertNil(DulcetAtmosFallback.itemFallingBack(
            .failedBeforeStart(attemptID: DulcetPlaybackAttemptID("a2"), error: .server(code: 70)), atmosAttempt: atmos), "another attempt")
        XCTAssertNil(DulcetAtmosFallback.itemFallingBack(
            .failedBeforeStart(attemptID: DulcetPlaybackAttemptID("a1"), error: .transport), atmosAttempt: atmos), "a route failure recovers as one")
        XCTAssertNil(DulcetAtmosFallback.itemFallingBack(
            .failedAfterPartial(attemptID: DulcetPlaybackAttemptID("a1"), position: 30, error: .server(code: 70)),
            atmosAttempt: atmos), "once it has played, the mix was there")
    }

    func testAMacPlaysTheMixWhereAppleMusicDoes() {
        func plays(builtIn: Bool = false, speaker: Bool = false, bluetooth: Bool = false,
                   name: String = "", model: String = "", mac: String = "MacBook Air (M1, 2020)") -> Bool {
            DulcetAtmosOutput.macPlaysSpatialAudio(isBuiltIn: builtIn, isInternalSpeaker: speaker, isBluetooth: bluetooth,
                                                   name: name, model: model, macModel: mac)
        }
        XCTAssertTrue(plays(builtIn: true, speaker: true))
        XCTAssertTrue(plays(builtIn: true, speaker: true, mac: "MacBookPro16,1"))
        XCTAssertTrue(plays(builtIn: true, speaker: true, mac: "iMac (24-inch, M1, 2021)"))
        XCTAssertFalse(plays(builtIn: true, speaker: true, mac: "Mac Studio (2023)"), "one small speaker")
        XCTAssertFalse(plays(builtIn: true, name: "External Headphones"), "wired headphones need Always On")
        XCTAssertTrue(plays(bluetooth: true, name: "My buds", model: "2014 4c"))
        XCTAssertTrue(plays(bluetooth: true, name: "Sam’s AirPods Pro", model: "Headphones"))
        XCTAssertFalse(plays(bluetooth: true, name: "Other Speaker", model: "0a1b 87"))
        XCTAssertFalse(plays(name: "HDMI TV"))
    }

    func testOnInNowPlayingAlwaysGivesTheMix() {
        XCTAssertEqual(DulcetDolbyAtmosMode.switched(on: true, output: .init(spatialAudioEnabled: true, outputChannels: 2)), .automatic)
        XCTAssertEqual(DulcetDolbyAtmosMode.switched(on: true, output: .stereo), .alwaysOn)
        XCTAssertEqual(DulcetDolbyAtmosMode.switched(on: false, output: .stereo), .off)
    }

    func testAnOutputRendersAtmosWithSpatialAudioOrMoreThanTwoChannels() {
        XCTAssertFalse(DulcetAtmosOutput(spatialAudioEnabled: false, outputChannels: 2).rendersAtmos)
        XCTAssertFalse(DulcetAtmosOutput(spatialAudioEnabled: false, outputChannels: 1).rendersAtmos)
        XCTAssertTrue(DulcetAtmosOutput(spatialAudioEnabled: true, outputChannels: 2).rendersAtmos)
        XCTAssertTrue(DulcetAtmosOutput(spatialAudioEnabled: false, outputChannels: 8).rendersAtmos)
    }
}

extension DolbyAtmosTests {
    func testMixPlanAndFill() {
        for mask in 0..<32 {
            XCTAssertEqual(DulcetMixDownload.shouldFetch(enabled: mask & 1 != 0, marked: mask & 2 != 0,
                advertised: mask & 4 != 0, stored: mask & 8 != 0, refused: mask & 16 != 0), mask == 7)
        }
    }

    func testRefusalResetsOnlyWithMark() {
        var refused = DulcetMixDownload.refusals(previous: [], marked: ["a", "b"], missing: "a")
        XCTAssertEqual(refused, ["a"])
        refused = DulcetMixDownload.refusals(previous: refused, marked: ["a"], missing: nil)
        XCTAssertEqual(refused, ["a"])
        XCTAssertTrue(DulcetMixDownload.refusals(previous: refused, marked: [], missing: nil).isEmpty)
    }

    func testLocalMixChoice() {
        let spatial = DulcetAtmosOutput(spatialAudioEnabled: true, outputChannels: 2)
        for mode in DulcetDolbyAtmosMode.allCases {
            let asks = DulcetAtmosDecision.asksForAtmos(mode: mode, output: spatial, songHasMix: true)
            XCTAssertEqual(DulcetMixDownload.useMix(asks: asks, stored: true), mode != .off)
            XCTAssertFalse(DulcetMixDownload.useMix(asks: asks, stored: false))
        }
    }
}

extension DolbyAtmosTests {
    func testDirectLocalDecoderFailureDeletesOnlyTheMixAndRetriesOnce() throws {
        try checkLocalFailure(preloaded: false, error: .undecodable)
    }

    func testPreloadLocalFailureDeletesOnlyTheMixAndRetriesOnce() throws {
        try checkLocalFailure(preloaded: true, error: .transport)
    }

    private func checkLocalFailure(preloaded: Bool, error: DulcetPlaybackFailure) throws {
        let stereo = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let mix = stereo.appendingPathExtension("atmos.m4a")
        defer { try? FileManager.default.removeItem(at: stereo); try? FileManager.default.removeItem(at: mix) }
        try Data("stereo".utf8).write(to: stereo)
        try Data("0000ftypM4A ".utf8).write(to: mix)
        let id = DulcetPlaybackAttemptID("mix")
        let failure = DulcetPlaybackEvent.failedBeforeStart(attemptID: id, error: error)
        let local = try XCTUnwrap(DulcetLocalMix(file: mix))
        XCTAssertNil(local.retryStereo(.ready(attemptID: id, duration: nil, seekability: .unknown), attempt: "mix", preloaded: preloaded))
        XCTAssertNil(local.retryStereo(failure, attempt: "stale", preloaded: preloaded))
        XCTAssertEqual(local.retryStereo(failure, attempt: "mix", preloaded: preloaded), preloaded ? .rebuild : .restart)
        XCTAssertFalse(FileManager.default.fileExists(atPath: mix.path))
        XCTAssertEqual(try Data(contentsOf: stereo), Data("stereo".utf8))
        XCTAssertNil(local.retryStereo(failure, attempt: "stereo", preloaded: preloaded))
    }

    func testMixRejectsTruncationEvenWhenTransportReportsDeliveredLength() {
        XCTAssertEqual(DulcetMixResponse.action(status: 200, validation: "audio", declared: "100", bytes: 12), .wait(60))
    }

    func testNoCachePressureUntilMixHasValidatedBytes() {
        XCTAssertNil(DulcetMixResponse.action(status: 0, validation: "invalid").reservation)
        XCTAssertEqual(DulcetMixResponse.action(status: 200, validation: "audio", declared: "25", bytes: 25).reservation, 25)
    }

    func testPassStopsOnTransportOrServerFailureAndOnly70IsPerSong() {
        for status in [0, 403, 500, 503] {
            XCTAssertEqual(DulcetMixResponse.action(status: status, validation: "invalid"), .wait(60))
        }
        XCTAssertEqual(DulcetMixResponse.action(status: 429, validation: "missing", retryAfter: "123"), .wait(123))
        XCTAssertEqual(DulcetMixResponse.action(status: 503, validation: "invalid",
            retryAfter: "Thu, 01 Jan 1970 00:02:00 GMT", now: Date(timeIntervalSince1970: 0)), .wait(120))
        XCTAssertEqual(DulcetMixResponse.action(status: 200, validation: "missing"), .missing)
    }
}
