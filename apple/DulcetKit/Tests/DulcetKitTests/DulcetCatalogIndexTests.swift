import Foundation
import Testing
@testable import DulcetKit

@Suite("Catalog A-Z index and live recovery")
struct DulcetCatalogIndexTests {
    @Test
    func letterMappingClampsAtEdgesAndMapsMiddle() {
        #expect(DulcetCatalogIndex.letter(atY: -10, height: 270) == "A")
        #expect(DulcetCatalogIndex.letter(atY: 0, height: 270) == "A")
        #expect(DulcetCatalogIndex.letter(atY: 125, height: 270) == "M")
        #expect(DulcetCatalogIndex.letter(atY: 269.9, height: 270) == "#")
        #expect(DulcetCatalogIndex.letter(atY: 500, height: 270) == "#")
        #expect(DulcetCatalogIndex.letter(atY: 10, height: 0) == nil)
    }

    @Test
    func indexAvailabilityMatchesAlphabeticalCatalogSorts() {
        #expect(DulcetCatalogIndex.isAvailable(for: .songs, songsSort: "title"))
        #expect(!DulcetCatalogIndex.isAvailable(for: .songs, songsSort: "artist"))
        #expect(!DulcetCatalogIndex.isAvailable(for: .songs, songsSort: "mostPlayed"))

        #expect(DulcetCatalogIndex.isAvailable(for: .artists, artistsSort: "title"))
        #expect(!DulcetCatalogIndex.isAvailable(for: .artists, artistsSort: "titleDescending"))

        #expect(DulcetCatalogIndex.isAvailable(for: .albums(.alphabeticalByName)))
        #expect(DulcetCatalogIndex.isAvailable(for: .albums(.alphabeticalByArtist)))
        #expect(!DulcetCatalogIndex.isAvailable(for: .albums(.newest)))
        #expect(!DulcetCatalogIndex.isAvailable(for: .genres))
    }

    @MainActor
    @Test
    func windowModelForwardsJumpToLetterAndClearsStaleConnectionFailureOnLive() {
        final class StubCancel: DulcetLibraryReaderCancellable { func cancel() {} }

        final class StubSubscription: DulcetLibraryWindowSubscribing {
            let publish: @MainActor (DulcetLibraryWindow) -> Void
            var jumpedLetters: [String] = []
            init(publish: @escaping @MainActor (DulcetLibraryWindow) -> Void) { self.publish = publish }
            func setViewport(first: Int, last: Int) {}
            func loadMore() {}
            func loadBefore() {}
            func refresh() {}
            func jumpToLetter(_ letter: String) { jumpedLetters.append(letter) }
            func close() {}
        }

        final class StubReader: DulcetLibraryReading {
            var lastSub: StubSubscription?
            func subscribeWindow(_ query: DulcetLibraryQuery, onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void) -> any DulcetLibraryWindowSubscribing {
                let sub = StubSubscription(publish: onPublication)
                lastSub = sub
                return sub
            }
            func subscribeSearch(onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void) -> any DulcetLibrarySearchSubscribing {
                fatalError("unused")
            }
            func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool { true }
            func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool { true }
            func subscribeFavouriteOutcomes(_ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void) -> any DulcetLibraryReaderCancellable {
                StubCancel()
            }
            func pendingChangeCount(completion: @escaping @MainActor (DulcetPendingChanges) -> Void) -> any DulcetLibraryReaderCancellable {
                StubCancel()
            }
            var connectCompletions: [@MainActor (DulcetReaderConnection) -> Void] = []
            func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
                connectCompletions.append(completion)
                return StubCancel()
            }
            func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
                StubCancel()
            }
            func setOnline(_ reachable: Bool) {}
            func setForeground(_ foreground: Bool) {}
            func setNetworkConstrained(_ constrained: Bool) {}
            func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable {
                completion(false)
                return StubCancel()
            }
            func close(completion: @escaping @MainActor () -> Void) { completion() }
        }

        final class StubFactory: DulcetLibraryReaderMaking {
            let reader = StubReader()
            func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { reader }
        }

        let factory = StubFactory()
        let session = DulcetLibrarySession(factory: factory)
        session.open(
            account: DulcetLibraryReaderAccount(
                providerInstanceID: "srv",
                normalizedServerURL: "http://127.0.0.1:4533",
                username: "u",
                password: "p",
                allowLocalHTTP: true
            ),
            mode: .connected
        )

        let model = DulcetLibraryWindowModel(query: .songs)
        model.open(in: session)

        // Simulate an earlier timed-out connect leaving a transport failure on the session, then a live window landing.
        factory.reader.connectCompletions.last?(
            DulcetReaderConnection(epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "timeout")
        )
        #expect(session.connectionIndicator()?.cause == .serverUnreachable)

        let liveWindow = DulcetLibraryWindow(
            sequence: 1,
            freshness: .live,
            coverage: "open",
            total: 500,
            leadingOffset: 0,
            header: nil,
            items: [],
            itemsState: "present",
            order: "server",
            anchorRawID: nil,
            anchorIndex: nil
        )
        factory.reader.lastSub?.publish(liveWindow)
        #expect(session.connectionIndicator() == nil, "a live window answer must clear a stale server-unreachable indicator")

        model.jumpToLetter("M")
        #expect(factory.reader.lastSub?.jumpedLetters == ["M"])
    }
}
