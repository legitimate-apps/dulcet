#if os(macOS)
import AppKit
import SwiftUI
import Testing
@testable import DulcetKit

/// Search's results drawn by the production root, not just their value projection: every cover and
/// favourite indicator must receive the store the root supplies.
@Suite(.serialized)
@MainActor
struct MacGroupedSearchHostingTests {
    @Test(arguments: [false, true])
    func readerResultsOfEveryKindRenderThroughTheRoot(startWithResults: Bool) async throws {
        let source = GroupedSearchHostingSource(startWithResults: startWithResults)
        let store = DulcetPresentationStore(source: source)
        let hosting = NSHostingView(rootView: DulcetRootView(store: store))
        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 947, height: 728),
            styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false
        )
        window.isReleasedWhenClosed = false
        window.contentView = hosting
        window.makeKeyAndOrderFront(nil)
        defer {
            window.close()
            source.librarySession?.close()
        }

        // Do not add .environment(store) to the test host: the actual root owns injection.
        try await settle(hosting)
        if !startWithResults {
            #expect(source.artworkRequests.isEmpty)
            store.searchQuery = "Dulcet"
        }
        // The best matches are cards with a cover each, and the first songs are among them. The last song
        // is on no card, so its cover is asked for by the Songs group, the last one on the page.
        let last = GroupedSearchHostingReader.perKind - 1
        let expected: Set<String> = ["cover:artist:0", "cover:artist:\(last)", "cover:album:\(last)",
                                     "cover:track:0", "cover:track:\(last)"]
        for _ in 0..<100 where !source.artworkRequests.isSuperset(of: expected) { try await settle(hosting) }
        #expect(expected.subtracting(source.artworkRequests).isEmpty,
            "Artists, albums and songs must each draw their covers through the root's store")
        #expect(source.reader.queries.contains("Dulcet"))
    }

    /// A link comes from outside: it finds its song, and the rest waits for a tap.
    @Test func aSentSongIsFoundAndNothingElseHappens() async throws {
        let source = GroupedSearchHostingSource(startWithResults: false)
        defer { source.librarySession?.close() }
        let store = DulcetPresentationStore(source: source)
        let link = try #require(DulcetSongLink(title: "Dulcet track 9", artists: ["Fixture"], seconds: 180, songID: "track:9"))
        let model = DulcetSongLinkModel(link: link)
        defer { model.close() }
        let hosting = NSHostingView(rootView: DulcetSongLinkSheet(model: model, onNavigate: {}).environment(store))
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 380, height: 560),
                              styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.contentView = hosting
        defer { window.close() }
        // Its cover is asked for once the song is found.
        for _ in 0..<100 where !source.artworkRequests.contains("cover:track:9") { try await settle(hosting) }
        #expect(source.artworkRequests == ["cover:track:9"])
        #expect(source.actions.isEmpty)
        #expect(source.reader.writes == 0)
    }

    private func settle(_ hosting: NSView) async throws {
        hosting.layoutSubtreeIfNeeded()
        hosting.displayIfNeeded()
        // Yield the main actor so native cell hosting and SwiftUI transactions can complete.
        try await Task.sleep(for: .milliseconds(20))
    }
}

@MainActor
private final class GroupedSearchHostingSource: DulcetDataSource, DulcetLibrarySessionProviding, DulcetArtworkLoading {
    let reader: GroupedSearchHostingReader
    let librarySession: DulcetLibrarySession?
    private(set) var currentSnapshot: DulcetSnapshot
    private var snapshotHandler: (@MainActor (DulcetSnapshot) -> Void)?
    private(set) var artworkRequests: Set<String> = []
    private(set) var actions: [DulcetPresentationAction] = []

    init(startWithResults: Bool) {
        currentSnapshot = Self.snapshot(query: startWithResults ? "Dulcet" : "")
        let reader = GroupedSearchHostingReader()
        self.reader = reader
        let session = DulcetLibrarySession(factory: reader)
        librarySession = session
        session.open(account: DulcetLibraryReaderAccount(
            providerInstanceID: "grouped-search-hosting", normalizedServerURL: "https://music.example.invalid",
            username: "fixture", password: "fixture", allowLocalHTTP: false
        ), mode: .connected)
    }

    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void) { snapshotHandler = handler }

    func send(_ action: DulcetPresentationAction) {
        actions.append(action)
        guard case let .updateSearchQuery(query) = action else { return }
        currentSnapshot = Self.snapshot(query: query)
        snapshotHandler?(currentSnapshot)
    }

    func loadArtwork(
        _ reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> (any DulcetArtworkFetchOperation)? {
        if let key = reference.artworkKey { artworkRequests.insert(key) }
        completion(.unavailable)
        return nil
    }

    private static func snapshot(query: String) -> DulcetSnapshot {
        DulcetSnapshot(
            state: query.isEmpty ? .searchIdle : .searchResults, selectedDestination: .search,
            accountConnected: true, connectivity: .online(serverName: "Fixture"),
            albums: [], looseTracks: [], recentlyAddedTracks: [], searchQuery: query,
            searchResults: query.isEmpty ? [] : GroupedSearchHostingReader.rows.map(\.result),
            captureDate: Date(timeIntervalSince1970: 0)
        )
    }
}

@MainActor
private final class GroupedSearchHostingReader: DulcetLibraryReaderMaking, DulcetLibraryReading {
    private(set) var queries: [String] = []
    private(set) var writes = 0

    /// More than fit on the cards of the best matches.
    static let perKind = 10

    // Songs first, so the cards are songs.
    static var rows: [DulcetReaderSearchRow] {
        ["track", "album", "artist"].flatMap { kind in
            (0..<perKind).map { index in
                DulcetReaderSearchRow(
                    kind: kind, providerInstanceID: "grouped-search-hosting", rawID: "\(kind):\(index)",
                    title: "Dulcet \(kind) \(index)", credits: [(role: "artist", name: "Fixture", rawID: nil)], albumTitle: nil, year: 2026,
                    durationMilliseconds: kind == "track" ? 180_000 : nil,
                    discNumber: nil, trackNumber: nil, sourceContainer: nil, mediaSourceID: nil,
                    artworkKey: "cover:\(kind):\(index)", source: "server", favourite: true,
                    rating: nil, playability: nil
                )!
            }
        }
    }

    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { self }
    func subscribeSearch(
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> any DulcetLibrarySearchSubscribing {
        GroupedSearchHostingSubscription { [weak self] query in
            guard let self else { return }
            queries.append(query)
            onPublication(DulcetReaderSearchPublication(
                query: query, sequence: queries.count, scope: .serverAndDevice, rows: query.isEmpty ? [] : Self.rows
            ))
        }
    }
    func subscribeWindow(
        _ query: DulcetLibraryQuery, onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void
    ) -> any DulcetLibraryWindowSubscribing { GroupedSearchHostingSubscription { _ in } }
    func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool { writes += 1; return true }
    func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool { writes += 1; return true }
    func subscribeFavouriteOutcomes(
        _ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void
    ) -> any DulcetLibraryReaderCancellable { GroupedSearchHostingSubscription { _ in } }
    func pendingChangeCount(
        completion: @escaping @MainActor (DulcetPendingChanges) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        completion(DulcetPendingChanges(count: 0))
        return GroupedSearchHostingSubscription { _ in }
    }
    func connect(
        completion: @escaping @MainActor (DulcetReaderConnection) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        completion(DulcetReaderConnection(epochKnown: true, serverReportsNoEpoch: false,
            discardedPendingChanges: 0, errorKind: nil))
        return GroupedSearchHostingSubscription { _ in }
    }
    func reconnect(
        completion: @escaping @MainActor (DulcetReaderConnection) -> Void
    ) -> any DulcetLibraryReaderCancellable { connect(completion: completion) }
    func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable {
        completion(false)
        return GroupedSearchHostingSubscription { _ in }
    }
    func setOnline(_ reachable: Bool) {}
    func setForeground(_ foreground: Bool) {}
    func setNetworkConstrained(_ constrained: Bool) {}
    func close(completion: @escaping @MainActor () -> Void) { completion() }
}

@MainActor
private final class GroupedSearchHostingSubscription:
    DulcetLibrarySearchSubscribing, DulcetLibraryWindowSubscribing, DulcetLibraryReaderCancellable {
    private var update: (@MainActor (String) -> Void)?
    init(update: @escaping @MainActor (String) -> Void) { self.update = update }
    func updateQuery(_ text: String) { update?(text) }
    func refresh() {}
    func loadMore() {}
    func loadBefore() {}
    func setViewport(first: Int, last: Int) {}
    func close() { update = nil }
    func cancel() { close() }
}
#endif
