#if os(macOS) || os(iOS)
import Foundation
import Testing
@testable import DulcetKit

struct ShelfPageLayoutTests {
    private typealias Layout = DulcetShelfPageLayout<Int>

    private func orders(_ items: [Int]) -> [[Int]] {
        guard let first = items.first else { return [[]] }
        return orders(Array(items.dropFirst())).flatMap { rest in
            (0...rest.count).map { Array(rest[..<$0]) + [first] + Array(rest[$0...]) }
        }
    }

    /// Every order five shelves can answer in, with every choice of which of them have something: each
    /// is up as soon as it has answered, in the place that was held for it.
    @Test func everyPartFillsItsOwnPlaceInAnyOrderOfAnswers() {
        for order in orders(Array(0..<5)) {
            for choice in 1..<32 {
                func answer(_ slot: Int) -> Layout.Answer { choice & (1 << slot) == 0 ? .nothing : .content }
                var layout = Layout(Array(0..<5))
                var answers: [Int: Layout.Answer] = [:]
                for slot in order {
                    answers[slot] = answer(slot)
                    layout.take(answers, mayClose: { _ in false }, mayMove: { _ in false })
                    #expect(layout.shown == (0..<5).filter { answers[$0] == .content })
                    // No place has come or gone.
                    #expect(layout.held.union(layout.shown) == Set(0..<5))
                    // What follows the shelves waits for every one of them.
                    #expect(layout.isComplete == (answers.count == 5))
                }
            }
        }
    }

    @Test func aPlaceWithNothingForItClosesOnlyWhereItMay() {
        var layout = Layout([0, 1, 2])
        let answers: [Int: Layout.Answer] = [0: .content, 1: .nothing, 2: .nothing]
        layout.take(answers, mayClose: { $0 == 2 }, mayMove: { _ in false })
        #expect(layout.shown == [0] && layout.held == [1] && layout.isComplete)
        layout.take(answers, mayClose: { _ in true }, mayMove: { _ in true })
        #expect(layout.held.isEmpty)
    }

    /// One of a height nobody knows joins only where it pushes nothing in sight.
    @Test func aPartWithoutAPlaceJoinsOutOfSight() {
        var layout = Layout([0, 1, 2], placeless: [1])
        #expect(layout.held == [0, 2])
        let answers: [Int: Layout.Answer] = [0: .content, 1: .content]
        layout.take(answers, mayClose: { _ in false }, mayMove: { _ in false })
        #expect(layout.shown == [0])
        layout.take(answers, mayClose: { _ in false }, mayMove: { $0 == 2 })
        #expect(layout.shown == [0, 1])
    }

    /// The largest text: what has answered waits for everything above it.
    @Test func inOrderThePageGrowsOnlyAtItsFoot() {
        for order in orders(Array(0..<5)) {
            for choice in 0..<32 {
                var layout = Layout(Array(0..<5), placeless: [3])
                var answers: [Int: Layout.Answer] = [:]
                for slot in order {
                    let before = layout.shown
                    answers[slot] = choice & (1 << slot) == 0 ? .nothing : .content
                    layout.take(answers, inOrder: true, mayClose: { _ in false }, mayMove: { _ in false })
                    #expect(Array(layout.shown.prefix(before.count)) == before)
                }
                #expect(layout.shown == (0..<5).filter { choice & (1 << $0) != 0 } && layout.held.isEmpty)
            }
        }
    }

    /// The page as it was: complete to its last stored shelf at once, whatever else is unknown.
    @Test func aStoredPageStandsAtOnce() {
        var layout = Layout(Array(0..<5))
        layout.restore([0: .content, 2: .content, 3: .nothing])
        #expect(layout.shown == [0, 2])
        #expect(!layout.isComplete)
        // One that has something after all waits until its place is out of sight.
        layout.take([0: .content, 1: .content, 2: .content, 3: .nothing, 4: .nothing], mayClose: { _ in true }, mayMove: { _ in false })
        #expect(layout.shown == [0, 2] && layout.isComplete)
        layout.take([0: .content, 1: .content, 2: .content, 3: .nothing, 4: .nothing], mayClose: { _ in true }, mayMove: { $0 == 2 })
        #expect(layout.shown == [0, 1, 2])
    }

    @Test func aShelfLeavesOnlyFromBelowTheScreen() {
        var layout = Layout([0, 1, 2])
        layout.take([0: .content, 1: .content, 2: .content], mayClose: { _ in true }, mayMove: { _ in false })
        let emptied: [Int: Layout.Answer] = [0: .content, 1: .nothing, 2: .nothing]
        layout.take(emptied, mayClose: { _ in true }, mayMove: { $0 == 2 })
        #expect(layout.shown == [0, 1])
        layout.take(emptied, mayClose: { _ in true }, mayMove: { _ in true })
        #expect(layout.shown == [0])
    }

    /// Nothing was up, so nothing is held still: a page that was empty offline holds its places again.
    @Test func anEmptyPageStartsAgain() {
        var layout = Layout([0, 1])
        layout.take([0: .nothing, 1: .nothing], mayClose: { _ in true }, mayMove: { _ in false })
        #expect(layout.isComplete)
        layout.take([0: .waiting, 1: .content], mayClose: { _ in true }, mayMove: { _ in false })
        #expect(layout.shown == [1] && layout.held == [0])
        layout.take([0: .content, 1: .content], mayClose: { _ in true }, mayMove: { _ in false })
        #expect(layout.shown == [0, 1])
    }
}

@MainActor
struct ShelfPageModelTests {
    private func account(_ username: String) -> DulcetLibraryReaderAccount {
        DulcetLibraryReaderAccount(providerInstanceID: "server", normalizedServerURL: "https://music.example.invalid",
            username: username, password: "fixture", allowLocalHTTP: false)
    }

    private func open(_ reader: StoredPageReader, files: DulcetPageFiles? = nil, username: String = "fixture") -> DulcetLibrarySession {
        let session = DulcetLibrarySession(factory: reader, reachabilityLog: { _ in })
        session.pageFiles = files
        session.open(account: account(username), mode: .deviceOnly)
        session.setConnectionPending(true)
        return session
    }

    private func wait(_ ready: () -> Bool) async throws {
        for _ in 0..<200 where !ready() { try await Task.sleep(for: .milliseconds(10)) }
        #expect(ready())
    }

    /// Both pages are asked for before any of them is drawn, and before the reader's other work.
    @Test func theStoredPageIsThereBeforeItsPageOpens() async throws {
        let reader = StoredPageReader(stored: [.newReleases: 8, .newest: 8, .random: 8, .recent: 6])
        let session = open(reader)
        defer { session.close() }
        #expect(reader.firstRequestWasTheStoredPages)
        let page = try #require(session.newPage)
        try await wait { page.storedPageWasRead }
        #expect(page.layout.shown == [.cards, .shelf(.newReleases), .shelf(.newest), .shelf(.random)])
        #expect(page.layout.isComplete)
        #expect(page.drawn[.newReleases]?.items.count == 8)
        #expect(session.homePage?.layout.shown.contains(.shelf(.recent)) == true)
        // A page nobody looks at follows nothing.
        #expect(reader.open == 0)
    }

#if os(iOS) || os(macOS)
    /// The next start has the page from its own file. The database behind it says nothing here, as on a
    /// phone that is still opening it.
    @Test func theNextStartHasThePageWithoutTheDatabase() async throws {
        let files = DulcetPageFiles(folder: FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString))
        defer { files.removeAll() }
        let store = DulcetPresentationStore(source: SilentSource())
        let first = open(StoredPageReader(stored: [.recent: 6, .newest: 8, .newReleases: 8, .hearTheRest: 4]), files: files)
        let shown = try #require(first.homePage)
        let started = "\(DulcetListenNowShelf.hearTheRest.rawValue)-0"
        shown.savedSongs = [started: 1, "not on the page": 2]
        try await wait { shown.storedPageWasRead }
        shown.showStored(store: store, width: 402, scale: 3, accessibilityText: false)
        shown.isInBackground = true
        files.finishWriting()

        let reader = StoredPageReader(stored: [:], isStuck: true)
        let next = open(reader, files: files)
        let page = try #require(next.homePage)
        #expect(!page.isReady && !page.layout.held.isEmpty)
        page.showStored(store: store, width: 402, scale: 3, accessibilityText: false)
        // Read on a thread of its own; the page never waits for it.
        try await wait { page.isReady }
        #expect(page.layout.shown == shown.layout.shown && page.picks == shown.picks)
        #expect(page.drawn.mapValues(\.items) == shown.drawn.mapValues(\.items))
        #expect(page.savedSongs == [started: 1])
        #expect(page.picks.contains { $0.subtitle == DulcetStrings.homePickSongsSaved("Artist", DulcetStrings.homeSongsSaved(1, of: 9)) })

        // Another account never sees it, and signing out leaves nothing.
        let other = open(reader, files: files, username: "another")
        try #require(other.homePage).showStored(store: store, width: 402, scale: 3, accessibilityText: false)
        #expect(other.homePage?.layout.shown.isEmpty == true)
        next.close()
        #expect(files.read("home", account: account("fixture")) == nil)
    }
#endif

    /// Home is what the app opens on. It has its stored page while New's is still being read, and New
    /// holds its places without keeping anybody waiting.
    @Test func homeDoesNotWaitForNew() throws {
        let session = open(StoredPageReader(stored: [.recent: 6, .newest: 8], otherPageIsSlow: true))
        defer { session.close() }
        let store = DulcetPresentationStore(source: SilentSource())
        let home = try #require(session.homePage)
        home.showStored(store: store, width: 402, scale: 3, accessibilityText: false)
        #expect(home.isReady && home.layout.shown.contains(.shelf(.recent)))
        let new = try #require(session.newPage)
        let start = ContinuousClock.now
        new.showStored(store: store, width: 402, scale: 3, accessibilityText: false)
        #expect(ContinuousClock.now - start < .milliseconds(100))
        #expect(!new.isReady && !new.layout.held.isEmpty)
    }

    /// The refresh answers in place. What came or went above the last shelf waits for the next visit.
    @Test func aRefreshMovesNothingUntilTheNextVisit() async throws {
        let reader = StoredPageReader(stored: [.newReleases: 8, .newest: 8, .random: 8])
        let session = open(reader)
        defer { session.close() }
        let page = try #require(session.newPage)
        try await wait { page.storedPageWasRead }
        page.appear()
        let before = page.layout.shown
        let cards = page.plannedCards.map(\.id)
        let random = page.drawn[.random]?.items.map(\.id)
        reader.publish(.newSongs, count: 8)
        reader.publish(.newest, count: 0)
        reader.publish(.random, count: 5, from: 100)
        #expect(page.layout.shown == before)
        #expect(page.plannedCards.map(\.id) == cards)
        #expect(page.drawn[.newest]?.items.count == 8)
        #expect(page.drawn[.random]?.items.map(\.id) == random)
        page.disappear()
        page.appear()
        #expect(page.layout.shown == [.cards, .shelf(.newSongs), .shelf(.newReleases), .shelf(.random)])
        #expect(page.drawn[.random]?.items.count == 5)
    }

    /// Nothing stored and the server not reached yet: every place is held, and nothing is called empty.
    @Test func aPageNeverShownHoldsItsPlaces() async throws {
        let reader = StoredPageReader(stored: [:])
        let session = open(reader)
        defer { session.close() }
        let page = try #require(session.newPage)
        try await wait { page.storedPageWasRead }
        #expect(page.isReady && page.layout.shown.isEmpty && !page.layout.isComplete)
        #expect(page.layout.held.count == page.layout.slots.filter { !$0.isPlaceless }.count)
        session.setConnectionPending(false)
        page.update()
        #expect(page.layout.isComplete)
    }

    /// New Releases alone is stored when Home was here first: it is there, and the others hold their places.
    @Test func aShelfOfAnotherPageFillsItsPlaceOnAFirstVisit() async throws {
        let reader = StoredPageReader(stored: [.newReleases: 8])
        let session = open(reader)
        defer { session.close() }
        let page = try #require(session.newPage)
        try await wait { page.storedPageWasRead }
        // The cards come from the same answer, and no photo holds them back.
        #expect(page.layout.shown == [.cards, .shelf(.newReleases)] && !page.cards.isEmpty)
        #expect( page.layout.held.contains(.shelf(.newSongs)))
    }

    /// Before the listener touches the page an empty place closes; afterwards it stays for the visit.
    @Test func aTouchedPageKeepsItsEmptyPlaces() async throws {
        let reader = StoredPageReader(stored: [:])
        let session = open(reader)
        defer { session.close() }
        let page = try #require(session.newPage)
        try await wait { page.storedPageWasRead }
        page.appear()
        reader.publish(.hiRes, count: 8)
        reader.publish(.newSongs, count: 0)
        #expect(!page.layout.held.contains(.shelf(.newSongs)))
        page.wasTouched = true
        reader.publish(.newest, count: 0)
        #expect(page.layout.held.contains(.shelf(.newest)))
        page.belowScreen[.shelf(.topSongs)] = true
        reader.publish(.topSongs, count: 0)
        #expect(!page.layout.held.contains(.shelf(.topSongs)))
        page.disappear()
        page.appear()
        #expect(!page.layout.held.contains(.shelf(.newest)))
    }

    /// Home's cards go up once the first of them are certain, and later ones only join at the end.
    @Test func homesCardsOnlyGrowAtTheirEnd() {
        func tracks(_ name: String) -> [DulcetReaderItem] { (0..<4).map { StoredPageReader.item("track", "\(name)-\($0)") } }
        let shelves: [DulcetListenNowShelf: [DulcetReaderItem]] = [
            .hearTheRest: [StoredPageReader.item("album", "rest")], .dailyMix: tracks("daily"),
            .recent: [StoredPageReader.item("album", "recent")], .artistStation: tracks("artist"),
            .rediscover: [StoredPageReader.item("album", "again")], .genreStation: tracks("genre"),
            .favourites: tracks("loved"), .frequent: [StoredPageReader.item("album", "often")],
        ]
        let whole = DulcetListenNowPicks.plan(shelves).map(\.id)
        var answered: Set<DulcetListenNowShelf> = []
        var last: [String] = []
        for shelf in [.genreStation, .recent, .favourites, .hearTheRest, .rediscover, .dailyMix, .recentPlaylists, .frequent,
                      .because1, .because2, .because3, .newReleases, .artistStation] as [DulcetListenNowShelf] {
            answered.insert(shelf)
            let now = DulcetListenNowPicks.plan(shelves.filter { answered.contains($0.key) }, answered: answered).map(\.id)
            #expect(Array(now.prefix(last.count)) == last)
            last = now
        }
        #expect(last == whole && whole.count > 3)
    }
}

@MainActor
private final class SilentSource: DulcetDataSource {
    let currentSnapshot = DulcetSnapshot(state: .searchIdle, selectedDestination: .browse, accountConnected: true,
        connectivity: .online(serverName: "Fixture"), albums: [], looseTracks: [], recentlyAddedTracks: [],
        searchQuery: "", searchResults: [], captureDate: Date(timeIntervalSince1970: 0))
    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void) {}
    func send(_ action: DulcetPresentationAction) {}
}

@MainActor
private final class StoredPageReader: DulcetLibraryReaderMaking, DulcetLibraryReading, DulcetStoredPageReading {
    private let stored: [DulcetListenNowShelf: Int]
    private var listeners: [DulcetListenNowShelf: @MainActor (DulcetLibraryWindow) -> Void] = [:]
    private var sequence = 1
    private(set) var open = 0
    private var asked: [String] = []
    var firstRequestWasTheStoredPages: Bool { asked.first == "stored" }

    private let otherPageIsSlow: Bool

    /// A database that is still being opened: nothing it is asked is answered.
    private let isStuck: Bool

    init(stored: [DulcetListenNowShelf: Int], otherPageIsSlow: Bool = false, isStuck: Bool = false) {
        self.isStuck = isStuck
        self.stored = stored
        self.otherPageIsSlow = otherPageIsSlow
    }

    static func item(_ kind: String, _ id: String) -> DulcetReaderItem {
        DulcetReaderItem(kind: kind, providerInstanceID: "server", rawID: id, title: id, artistName: "Artist",
            artistRawID: nil, albumTitle: nil, albumRawID: nil, year: 2026, genre: nil, durationMilliseconds: 180_000,
            songCount: 9, albumCount: nil, discNumber: nil, trackNumber: nil, sourceContainer: nil, artworkKey: nil,
            owner: nil, favourite: nil, rating: nil, playCount: nil, playability: kind == "track" ? "streamable" : nil,
            detailComplete: false, metadataMissing: false)!
    }

    private func window(_ shelf: DulcetListenNowShelf, _ count: Int, from first: Int = 0,
                        _ freshness: DulcetReaderFreshness) -> DulcetLibraryWindow {
        sequence += 1
        return DulcetLibraryWindow(sequence: sequence, freshness: freshness, coverage: "complete", total: count, leadingOffset: 0,
            header: nil, items: (first..<(first + count)).map { Self.item("album", "\(shelf.rawValue)-\($0)") },
            itemsState: "present", order: "server", anchorRawID: nil, anchorIndex: nil)
    }

    func publish(_ shelf: DulcetListenNowShelf, count: Int, from first: Int = 0) {
        listeners[shelf]?(window(shelf, count, from: first, .live))
    }

    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { self }
    func readStoredPages(_ first: [DulcetLibraryQuery], then second: [DulcetLibraryQuery]) -> (DulcetStoredPages, DulcetStoredPages) {
        asked.append("stored")
        if isStuck { return (DulcetStoredPages(first), DulcetStoredPages(second)) }
        // The other page's part may take as long as it likes.
        return (pages(first), otherPageIsSlow ? DulcetStoredPages(second) : pages(second))
    }

    private func pages(_ queries: [DulcetLibraryQuery]) -> DulcetStoredPages {
        let pages = DulcetStoredPages(queries)
        for query in queries {
            guard case let .listenNow(shelf) = query else { continue }
            _ = pages.take(stored[shelf].map { window(shelf, $0, .cached(.offline, asOf: nil)) }
                ?? window(shelf, 0, .unavailable(.notCachedOffline)), for: query)
        }
        pages.finish()
        return pages
    }
    func subscribeWindow(_ query: DulcetLibraryQuery,
                         onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void) -> any DulcetLibraryWindowSubscribing {
        asked.append("window")
        open += 1
        if case let .listenNow(shelf) = query {
            listeners[shelf] = onPublication
            onPublication(stored[shelf].map { window(shelf, $0, .cached(.offline, asOf: nil)) }
                ?? window(shelf, 0, .unavailable(.notCachedOffline)))
        }
        return StoredPageSubscription { [weak self] in self?.open -= 1 }
    }
    func subscribeSearch(onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void) -> any DulcetLibrarySearchSubscribing { StoredPageSubscription {} }
    func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool { true }
    func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool { true }
    func subscribeFavouriteOutcomes(_ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void) -> any DulcetLibraryReaderCancellable { StoredPageSubscription {} }
    func pendingChangeCount(completion: @escaping @MainActor (DulcetPendingChanges) -> Void) -> any DulcetLibraryReaderCancellable { asked.append("pending"); return StoredPageSubscription {} }
    func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable { StoredPageSubscription {} }
    func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable { StoredPageSubscription {} }
    func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable { asked.append("setup"); return StoredPageSubscription {} }
    func setOnline(_ reachable: Bool) {}
    func setForeground(_ foreground: Bool) {}
    func setNetworkConstrained(_ constrained: Bool) {}
    func close(completion: @escaping @MainActor () -> Void) { completion() }
}

@MainActor
private final class StoredPageSubscription: DulcetLibrarySearchSubscribing, DulcetLibraryWindowSubscribing, DulcetLibraryReaderCancellable {
    private var closed: (@MainActor () -> Void)?
    init(_ closed: @escaping @MainActor () -> Void) { self.closed = closed }
    func updateQuery(_ text: String) {}
    func refresh() {}
    func loadMore() {}
    func loadBefore() {}
    func setViewport(first: Int, last: Int) {}
    func close() { closed?(); closed = nil }
    func cancel() { close() }
}
#endif
