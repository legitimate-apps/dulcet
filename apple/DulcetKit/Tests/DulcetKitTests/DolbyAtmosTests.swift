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
