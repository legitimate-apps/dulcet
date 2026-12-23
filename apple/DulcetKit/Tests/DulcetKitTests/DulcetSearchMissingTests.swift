#if os(iOS) || os(macOS)
import Foundation
import Testing
@testable import DulcetKit

@Suite struct DulcetSearchMissingTests {
    private func item(_ kind: String, _ title: String, _ status: String = "notHeld", target: Bool = true) -> DulcetDiscoverItem {
        DulcetDiscoverItem(id: "\(kind)-\(title)", kind: kind, target: target ? .init(kind: kind, mbid: "\(kind)-\(title)") : nil,
                           title: title, wishable: true, availability: .init(status: status, completeness: "complete"))
    }

    private func group(_ kind: String, _ items: [DulcetDiscoverItem]?, loading: Bool = false) -> DulcetDiscoverGroup {
        DulcetDiscoverGroup(kind: kind, page: items.map { DulcetDiscoverPage(items: $0, age: .init(receivedAt: Date(timeIntervalSince1970: 0))) },
                            loading: loading)
    }

    private func answer(_ query: String, _ groups: [DulcetDiscoverGroup]) -> DulcetDiscoverPublication {
        DulcetDiscoverPublication(providerInstanceId: "p", generation: 1, access: .init(detection: "available", discoverAvailable: true),
                                  connection: "online", query: query, groups: groups)
    }

    @Test func onlyWhatTheServerLacksIsShown() {
        let publication = answer("fix", [
            group("artist", [item("artist", "Held Artist", "held"), item("artist", "Missing Artist")]),
            group("album", [item("album", "Held", "held"), item("album", "Half", "partlyHeld"), item("album", "Unsure", "unknown"),
                            item("album", "No Address", target: false), item("album", "Missing")]),
        ])
        #expect(DulcetSearchMissingItems.items(publication, query: "fix").map(\.title) == ["Half", "Missing", "Missing Artist"])
    }

    @Test func theExactNameLeadsWhateverItsKind() {
        let publication = answer("Bjork", [
            group("album", [item("album", "Best of Björk")]), group("artist", [item("artist", "Björk")]),
        ])
        #expect(DulcetSearchMissingItems.items(publication, query: " bjork ").map(\.kind) == ["artist", "album"])
    }

    @Test func anAnswerToOtherWordsIsNeitherShownNorTheLastWord() {
        let publication = answer("ol", [group("album", [item("album", "Old")])])
        #expect(DulcetSearchMissingItems.items(publication, query: "old").isEmpty)
        #expect(!DulcetSearchMissingItems.isSettled(publication, query: "old"))
        #expect(DulcetSearchMissingItems.items(publication, query: "").isEmpty)
    }

    @Test func onlyAnAnswerThatMayComeLaterIsAskedForAgain() {
        func failed(_ retryable: Bool) -> DulcetDiscoverPublication {
            answer("a", [group("album", [item("album", "A")]),
                         DulcetDiscoverGroup(kind: "song", error: .init(code: "upstream-unavailable", retryable: retryable))])
        }
        #expect(DulcetSearchMissingItems.isBusy(failed(true), query: "a"))
        #expect(!DulcetSearchMissingItems.isBusy(failed(false), query: "a"))
        #expect(DulcetSearchMissingItems.items(failed(true), query: "a").count == 1, "what was found shows meanwhile")
    }

    @Test func nothingIsFinalWhileAKindIsStillComing() {
        #expect(!DulcetSearchMissingItems.isSettled(answer("a", [group("album", []), group("song", nil, loading: true)]), query: "a"))
        #expect(!DulcetSearchMissingItems.isSettled(answer("a", []), query: "a"))
        #expect(DulcetSearchMissingItems.isSettled(answer("a", [group("album", []), group("song", [])]), query: "a"))
    }

    @Test func anAnswerThatComesLaterGoesUnderWhatIsAlreadyThere() {
        let albums = [item("album", "One"), item("album", "Two")]
        #expect(DulcetSearchMissingItems.inPlace([item("artist", "New")] + albums, after: ["album-Two", "album-Gone", "album-One"]).map(\.title)
            == ["Two", "One", "New"])
    }

    @Test func aNameTheServerHasAndAWordTooShortAskNobodyElse() {
        func result(_ kind: DulcetSearchResultKind, _ title: String) -> DulcetSearchResult {
            DulcetSearchResult(id: .init(providerInstanceID: "p", rawID: title), title: title, kind: kind,
                               credits: [], albumTitle: nil, year: nil, duration: nil, mediaSourceID: nil, artwork: DulcetArtwork(seed: title, palette: .indigoCoral))
        }
        #expect(DulcetSearchMissingItems.isAnswered(by: [result(.artist, "Björk")], query: "bjork "))
        #expect(!DulcetSearchMissingItems.isAnswered(by: [result(.track, "Bjork"), result(.album, "Best of Bjork")], query: "bjork"))
        #expect(DulcetSearchMissingItems.isWorthAsking("abc"))
        #expect(!DulcetSearchMissingItems.isWorthAsking(" ab "))
    }
}
#endif
