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
    func headingsFollowTheOrderTheListIsSortedIn() {
        let artists = ["Édith Piaf", "The Eagles", "Lé", "les Rita Mitsouko", "The", "Zed", "2Pac", "Кино"]
        #expect(artists.map { DulcetCatalogIndex.letter(of: $0, skipsArticle: true) } == ["E", "E", "L", "R", "T", "Z", "#", "#"])
        #expect(DulcetCatalogIndex.letter(of: "The End", skipsArticle: false) == "T", "a song keeps its article")

        #expect(DulcetCatalogIndex.begins("A", after: nil) && DulcetCatalogIndex.begins("B", after: "A"))
        #expect(DulcetCatalogIndex.begins("#", after: "Z") && DulcetCatalogIndex.begins("A", after: "#"))
        #expect(!DulcetCatalogIndex.begins("A", after: "A") && !DulcetCatalogIndex.begins("A", after: "B"))

        let marked = ["“Heroes”", "’Til I Can Make It on My Own", "¿Cómo así?", "(Sittin’ On) The Dock of the Bay",
                      "…Baby One More Time", "\u{2060}Alpha", "#1 Hit", "$ome $exy", "★★★", "&"]
        #expect(marked.map { DulcetCatalogIndex.letter(of: $0, skipsArticle: false) } == ["H", "T", "C", "S", "B", "A", "#", "#", "#", "#"])
        #expect(DulcetCatalogIndex.letter(of: "The “Heroes”", skipsArticle: true) == "H")
        #expect(DulcetCatalogIndex.letter(of: "“The Heroes”", skipsArticle: true) == "T")

        // Dulcet Server order: a mark-prefixed row joins its section or opens one confirmed by the next unmarked row.
        let dulcetOrder = ["Alpha", "“Heroes”", "Home", "Indigo", "“Intro”", "100 gecs"].map { ($0, false) }
        #expect(DulcetCatalogIndex.rowLetters(of: dulcetOrder) == ["A", "H", "H", "I", "I", "#"])
        let alone = ["Indigo", "“Jazz”", "Kite", "’Zoo", "100 gecs"]
        #expect(DulcetCatalogIndex.rowLetters(of: alone.map { ($0, false) }) == ["I", "J", "K", "Z", "#"])
        #expect(DulcetCatalogIndex.rowLetters(of: alone.reversed().map { ($0, false) }) == ["#", "Z", "K", "J", "I"])

        // Another server keeping marks in front: none of them starts a bogus letter heading ahead of A.
        let marksFirst = ["(Sittin’ On)", "“Heroes”", "“Alpha”", "#1 Hit", "Alpha", "Beta"].map { ($0, false) }
        #expect(DulcetCatalogIndex.rowLetters(of: marksFirst) == ["#", "#", "#", "#", "A", "B"])

        let byArtist = [("Zebra", "Aphex Twin"), ("Alpha", "The Beatles"), ("Outro", "The Beatles"), ("Beta", "100 gecs")].enumerated().map { idx, pair in
            DulcetReaderItem(
                kind: "track", providerInstanceID: "srv", rawID: "t-\(idx)", title: pair.0,
                artistName: pair.1, artistRawID: "ar-\(idx)", albumTitle: "Album", albumRawID: "al-1",
                year: nil, genre: nil, durationMilliseconds: 180_000, songCount: nil, albumCount: nil,
                discNumber: nil, trackNumber: nil, sourceContainer: nil, artworkKey: nil, owner: nil,
                favourite: nil, rating: nil, playCount: nil, playability: "streamable",
                detailComplete: true, metadataMissing: false, discographyGroup: nil
            )!
        }
        let artistHeadings = DulcetLetteredRow.rows(byArtist, lettered: true, byArtist: true).compactMap {
            if case let .heading(letter, _) = $0 { letter } else { nil }
        }
        #expect(artistHeadings == ["A", "B", "#"])
    }

    @Test
    func indexAvailabilityMatchesAlphabeticalCatalogSorts() {
        #expect(DulcetCatalogIndex.isAvailable(for: .songs, songsSort: "title"))
        #expect(DulcetCatalogIndex.isAvailable(for: .songs, songsSort: "artist"))
        #expect(!DulcetCatalogIndex.isAvailable(for: .songs, songsSort: "artistDescending"))
        #expect(!DulcetCatalogIndex.isAvailable(for: .songs, songsSort: "mostPlayed"))
        #expect(!DulcetCatalogIndex.isAvailable(for: .songs, songsSort: "server"), "no letter means a place in a server's own order")

        #expect(DulcetCatalogIndex.isAvailable(for: .artists, artistsSort: "title"))
        #expect(!DulcetCatalogIndex.isAvailable(for: .artists, artistsSort: "titleDescending"))

        #expect(DulcetCatalogIndex.isAvailable(for: .albums(.alphabeticalByName)))
        #expect(DulcetCatalogIndex.isAvailable(for: .albums(.alphabeticalByArtist)))
        #expect(!DulcetCatalogIndex.isAvailable(for: .albums(.newest)))
        #expect(!DulcetCatalogIndex.isAvailable(for: .genres))
    }

    @Test
    func songsHeldWholeNeitherGrowNorWaitForALetter() {
        func window(_ order: DulcetSongsOrder?) -> DulcetLibraryWindow {
            DulcetLibraryWindow(
                sequence: 1, freshness: DulcetReaderFreshness(kind: "live", reason: nil, errorKind: nil, asOfEpochMillis: nil),
                coverage: "unverifiedNoEpoch", total: nil, leadingOffset: 0, header: nil, items: [], itemsState: "present",
                order: "server", anchorRawID: nil, anchorIndex: nil, songsOrder: order
            )
        }
        #expect(!window(DulcetSongsOrder(shown: "title", choosable: true, whole: true)).growsAtEnd)
        #expect(window(DulcetSongsOrder(shown: "server", choosable: false, whole: false)).growsAtEnd)
        #expect(window(nil).growsAtEnd)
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

    @MainActor
    @Test
    func indexStripPlacesHashAfterZAndWindowModelAnchorsForBothServerOrders() {
        #expect(DulcetCatalogIndex.letters.first == "A")
        #expect(DulcetCatalogIndex.letters.last == "#")
        #expect(DulcetCatalogIndex.letters.dropLast().last == "Z")

        final class StubCancel: DulcetLibraryReaderCancellable { func cancel() {} }

        enum ServerOrder { case lettersFirst, nonLettersFirst }

        func makeTrack(_ serverID: String, _ rawID: String, _ title: String) -> DulcetReaderItem {
            DulcetReaderItem(
                kind: "track", providerInstanceID: serverID, rawID: rawID, title: title,
                artistName: "Artist", artistRawID: "ar-1", albumTitle: "Album", albumRawID: "al-1",
                year: 2020, genre: nil, durationMilliseconds: 180_000, songCount: nil, albumCount: nil,
                discNumber: 1, trackNumber: 1, sourceContainer: "Flac", artworkKey: nil, owner: nil,
                favourite: nil, rating: nil, playCount: nil, playability: "streamable",
                detailComplete: true, metadataMissing: false, discographyGroup: nil
            )!
        }

        func exercise(order: ServerOrder) {
            let serverID = "srv-\(order)"
            let alpha = makeTrack(serverID, "s-alpha", "Alpha")
            let hashItem = makeTrack(serverID, "s-bang", "!!!!!!!")

            final class OrderStubSub: DulcetLibraryWindowSubscribing {
                let order: ServerOrder
                let alpha: DulcetReaderItem
                let hashItem: DulcetReaderItem
                let publish: @MainActor (DulcetLibraryWindow) -> Void
                var sequence = 0
                init(order: ServerOrder, alpha: DulcetReaderItem, hashItem: DulcetReaderItem, publish: @escaping @MainActor (DulcetLibraryWindow) -> Void) {
                    self.order = order; self.alpha = alpha; self.hashItem = hashItem; self.publish = publish
                }
                func setViewport(first: Int, last: Int) {}
                func loadMore() {}
                func loadBefore() {}
                func refresh() {}
                func close() {}
                func jumpToLetter(_ letter: String) {
                    sequence += 1
                    switch (order, letter) {
                    case (.lettersFirst, "#"):
                        publish(DulcetLibraryWindow(sequence: sequence, freshness: .live, coverage: "open", total: 500, leadingOffset: 480, header: nil, items: [hashItem], itemsState: "present", order: "server", anchorRawID: hashItem.id.rawID, anchorIndex: 0, anchorIsChosen: true))
                    case (.lettersFirst, "A"):
                        publish(DulcetLibraryWindow(sequence: sequence, freshness: .live, coverage: "open", total: 500, leadingOffset: 0, header: nil, items: [alpha], itemsState: "present", order: "server", anchorRawID: alpha.id.rawID, anchorIndex: 0, anchorIsChosen: true))
                    case (.nonLettersFirst, "#"):
                        publish(DulcetLibraryWindow(sequence: sequence, freshness: .live, coverage: "open", total: 500, leadingOffset: 0, header: nil, items: [hashItem, alpha], itemsState: "present", order: "server", anchorRawID: hashItem.id.rawID, anchorIndex: 0, anchorIsChosen: true))
                    case (.nonLettersFirst, "A"):
                        publish(DulcetLibraryWindow(sequence: sequence, freshness: .live, coverage: "open", total: 500, leadingOffset: 0, header: nil, items: [hashItem, alpha], itemsState: "present", order: "server", anchorRawID: alpha.id.rawID, anchorIndex: 1, anchorIsChosen: true))
                    default:
                        break
                    }
                }
            }

            final class OrderStubReader: DulcetLibraryReading {
                let order: ServerOrder
                let alpha: DulcetReaderItem
                let hashItem: DulcetReaderItem
                init(order: ServerOrder, alpha: DulcetReaderItem, hashItem: DulcetReaderItem) {
                    self.order = order; self.alpha = alpha; self.hashItem = hashItem
                }
                func subscribeWindow(_ query: DulcetLibraryQuery, onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void) -> any DulcetLibraryWindowSubscribing {
                    OrderStubSub(order: order, alpha: alpha, hashItem: hashItem, publish: onPublication)
                }
                func subscribeSearch(onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void) -> any DulcetLibrarySearchSubscribing { fatalError() }
                func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool { true }
                func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool { true }
                func subscribeFavouriteOutcomes(_ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void) -> any DulcetLibraryReaderCancellable { StubCancel() }
                func pendingChangeCount(completion: @escaping @MainActor (DulcetPendingChanges) -> Void) -> any DulcetLibraryReaderCancellable { StubCancel() }
                func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable { StubCancel() }
                func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable { StubCancel() }
                func setOnline(_ reachable: Bool) {}
                func setForeground(_ foreground: Bool) {}
                func setNetworkConstrained(_ constrained: Bool) {}
                func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable { completion(false); return StubCancel() }
                func close(completion: @escaping @MainActor () -> Void) { completion() }
            }

            final class OrderStubFactory: DulcetLibraryReaderMaking {
                let reader: OrderStubReader
                init(_ reader: OrderStubReader) { self.reader = reader }
                func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { reader }
            }

            let session = DulcetLibrarySession(factory: OrderStubFactory(OrderStubReader(order: order, alpha: alpha, hashItem: hashItem)))
            session.open(
                account: DulcetLibraryReaderAccount(providerInstanceID: serverID, normalizedServerURL: "http://127.0.0.1:4533", username: "u", password: "p", allowLocalHTTP: true),
                mode: .connected
            )
            let model = DulcetLibraryWindowModel(query: .songs)
            model.open(in: session)

            model.jumpToLetter("#")
            #expect(model.anchorRequest?.id == hashItem.id)
            if order == .lettersFirst {
                #expect((model.window?.leadingOffset ?? 0) > 0)
            } else {
                #expect(model.window?.leadingOffset == 0)
            }

            model.jumpToLetter("A")
            #expect(model.anchorRequest?.id == alpha.id)
            #expect(model.window?.leadingOffset == 0)
        }

        exercise(order: .lettersFirst)
        exercise(order: .nonLettersFirst)
    }
}
