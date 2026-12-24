#if os(macOS)
import AppKit
import SwiftUI
import Testing
@testable import DulcetKit

/// Draws the New page while its shelves answer one by one and looks at where each one is. The
/// promise is about pixels, so the test reads pixels: every shelf has covers of a colour of its own.
@Suite(.serialized)
@MainActor
struct ShelfPageHostingTests {
    private static let watched: [DulcetListenNowShelf] = [.newSongs, .newest, .topSongs, .hiRes, .random]
    private static let orders: [[DulcetListenNowShelf]] = {
        let page: [DulcetListenNowShelf] = [.newReleases, .essentials, .christmas, .newSongs, .newest, .topSongs, .hiRes, .random]
        return [page, page.reversed(), [.random, .hiRes, .newReleases, .topSongs, .christmas, .newest, .essentials, .newSongs],
                [.newest, .random, .essentials, .newSongs, .hiRes, .christmas, .topSongs, .newReleases]]
    }()

    @Test(arguments: 0..<4)
    func noShelfMovesOnceItIsShown(_ order: Int) async throws {
        try await withPage { source, hosting in
            var places: [DulcetListenNowShelf: Int] = [:]
            for shelf in Self.orders[order] {
                source.reader.answer(shelf)
                for _ in 0..<2 { try await settle(hosting) }
                for (shown, place) in try positions(in: hosting) {
                    if let before = places[shown] {
                        #expect(abs(before - place) <= 1, "\(shown) moved from \(before) to \(place) when \(shelf) answered")
                    }
                    places[shown] = place
                }
            }
            // Seeing nothing would pass too.
            #expect(places.count >= 2, "the page drew \(places)")
        }
    }

    /// A first visit fills wherever an answer is there, not from the top.
    @Test func aShelfWithAnAnswerIsVisibleAlthoughTheOnesAboveAreOpen() async throws {
        try await withPage { source, hosting in
            for shelf in [DulcetListenNowShelf.newest, .newSongs] {
                source.reader.answer(shelf)
                for _ in 0..<3 { try await settle(hosting) }
                #expect(try positions(in: hosting)[shelf] != nil, "\(shelf) has answered and is not on the page")
            }
        }
    }

    /// The line about the connection comes and goes by itself, so it may not push the page either.
    @Test func theConnectionMessageMovesNoShelf() async throws {
        try await withPage { source, hosting in
            for shelf in Self.orders[0] { source.reader.answer(shelf) }
            for _ in 0..<3 { try await settle(hosting) }
            let before = try positions(in: hosting)
            #expect(before.count >= 2, "the page drew \(before)")
            source.reader.refusesConnections = true
            source.librarySession?.reconnect()
            for _ in 0..<5 { try await settle(hosting) }
            #expect(source.librarySession?.connectionIndicator()?.cause == .connectionFailed)
            let after = try positions(in: hosting)
            for (shelf, place) in before {
                #expect(abs((after[shelf] ?? -1) - place) <= 1, "\(shelf) moved from \(place) to \(after[shelf] ?? -1)")
            }
        }
    }

    /// A tap aimed at a row of the Library reaches that row, whatever the connection says meanwhile.
    @Test(arguments: ["library", "browse"])
    func theConnectionMessageMovesNoRow(_ name: String) async throws {
        let source = ShelfPageSource()
        let store = DulcetPresentationStore(source: source)
        let page = name == "library" ? AnyView(DulcetMyLibraryView()) : AnyView(DulcetReaderHomeView())
        let (window, hosting) = host(page.environment(store), height: 900)
        defer { window.close(); source.librarySession?.close() }
        for _ in 0..<15 { try await settle(hosting) }
        let before = try rows(of: hosting)
        // An empty page would hold still too.
        #expect(Set(before).count > 20, "the page drew nothing")
        source.reader.refusesConnections = true
        source.librarySession?.reconnect()
        for _ in 0..<15 { try await settle(hosting) }
        #expect(source.librarySession?.connectionIndicator()?.cause == .connectionFailed)
        let after = try rows(of: hosting)
        #expect(after != before, "the message is not on the page")
        #expect(after.prefix(before.count * 3 / 4) == before.prefix(before.count * 3 / 4))
    }

    /// What each line of the page's pixels adds up to.
    private func rows(of view: NSView) throws -> [Int] {
        let bitmap = try #require(view.bitmapImageRepForCachingDisplay(in: view.bounds))
        view.cacheDisplay(in: view.bounds, to: bitmap)
        let pixels = try #require(bitmap.bitmapData)
        return (0..<bitmap.pixelsHigh).map { row in
            (0..<bitmap.bytesPerRow).reduce(0) { ($0 &* 31 &+ Int(pixels[row * bitmap.bytesPerRow + $1])) & 0xffff_ffff }
        }
    }

    private func host(_ view: some View, height: CGFloat) -> (NSWindow, NSView) {
        let hosting = NSHostingView(rootView: view)
        let size = NSSize(width: 420, height: height)
        let window = NSWindow(contentRect: NSRect(origin: .zero, size: size), styleMask: [.borderless], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.contentView = hosting
        window.setContentSize(size)
        window.orderFront(nil)
        return (window, hosting)
    }

    private func withPage(_ body: (ShelfPageSource, NSView) async throws -> Void) async throws {
        let source = ShelfPageSource()
        let store = DulcetPresentationStore(source: source)
        let (window, hosting) = host(DulcetStorefrontView().environment(store), height: 1300)
        defer { window.close(); source.librarySession?.close() }
        for _ in 0..<100 where source.reader.windows.count < 8 { try await settle(hosting) }
        try #require(source.reader.windows[.random] != nil)
        try await body(source, hosting)
    }

    private func settle(_ view: NSView) async throws {
        view.layoutSubtreeIfNeeded()
        view.displayIfNeeded()
        try await Task.sleep(for: .milliseconds(20))
    }

    /// The first row of pixels with each shelf's colour.
    private func positions(in view: NSView) throws -> [DulcetListenNowShelf: Int] {
        let bitmap = try #require(view.bitmapImageRepForCachingDisplay(in: view.bounds))
        view.cacheDisplay(in: view.bounds, to: bitmap)
        let scale = max(1, bitmap.pixelsHigh / Int(view.bounds.height))
        let pixels = try #require(bitmap.bitmapData)
        var found: [DulcetListenNowShelf: Int] = [:]
        for row in stride(from: 0, to: bitmap.pixelsHigh, by: scale) {
            let pixel = pixels + row * bitmap.bytesPerRow + 40 * scale * bitmap.bitsPerPixel / 8
            let colour = (0..<3).map { Double(pixel[$0]) / 255 }
            guard let high = colour.max(), let low = colour.min(), high > 0.4, (high - low) / high > 0.6 else { continue }
            let nearest = Self.watched.indices.min { Self.distance(colour, $0) < Self.distance(colour, $1) }!
            if found[Self.watched[nearest]] == nil { found[Self.watched[nearest]] = row / scale }
        }
        return found
    }

    private static let colours: [[Double]] = [[0.9, 0.1, 0.1], [0.8, 0.8, 0.1], [0.1, 0.8, 0.2], [0.1, 0.3, 0.9], [0.8, 0.1, 0.8]]

    private static func distance(_ colour: [Double], _ index: Int) -> Double {
        zip(colour, colours[index]).reduce(0) { $0 + ($1.0 - $1.1) * ($1.0 - $1.1) }
    }

    /// One colour for each shelf that is watched; the others are grey.
    static func colour(_ key: String) -> CGColor {
        guard let index = watched.firstIndex(where: { key.hasPrefix($0.rawValue + "-") }) else { return CGColor(gray: 0.5, alpha: 1) }
        return CGColor(srgbRed: colours[index][0], green: colours[index][1], blue: colours[index][2], alpha: 1)
    }
}

@MainActor
private final class ShelfPageSource: DulcetDataSource, DulcetLibrarySessionProviding, DulcetArtworkLoading {
    let reader = ShelfPageReader()
    let librarySession: DulcetLibrarySession?
    let currentSnapshot = DulcetSnapshot(state: .searchIdle, selectedDestination: .browse, accountConnected: true,
        connectivity: .online(serverName: "Fixture"), albums: [], looseTracks: [], recentlyAddedTracks: [],
        searchQuery: "", searchResults: [], captureDate: Date(timeIntervalSince1970: 0))

    init() {
        let session = DulcetLibrarySession(factory: reader)
        librarySession = session
        session.open(account: DulcetLibraryReaderAccount(providerInstanceID: "shelves",
            normalizedServerURL: "https://music.example.invalid", username: "fixture", password: "fixture",
            allowLocalHTTP: false), mode: .connected)
    }

    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void) {}
    func send(_ action: DulcetPresentationAction) {}

    func cachedArtwork(_ reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket,
                       allowingOtherSizes: Bool) -> CGImage? {
        guard let key = reference.artworkKey, let context = CGContext(data: nil, width: 64, height: 64,
            bitsPerComponent: 8, bytesPerRow: 256, space: CGColorSpace(name: CGColorSpace.sRGB)!,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        context.setFillColor(ShelfPageHostingTests.colour(key))
        context.fill(CGRect(x: 0, y: 0, width: 64, height: 64))
        return context.makeImage()
    }

    func loadArtwork(_ reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket,
                     completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void) -> (any DulcetArtworkFetchOperation)? {
        completion(.unavailable)
        return nil
    }
}

@MainActor
private final class ShelfPageReader: DulcetLibraryReaderMaking, DulcetLibraryReading {
    private(set) var windows: [DulcetListenNowShelf: @MainActor (DulcetLibraryWindow) -> Void] = [:]
    var refusesConnections = false

    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { self }

    func answer(_ shelf: DulcetListenNowShelf) {
        let albums = (0..<8).map { index in
            DulcetReaderItem(kind: shelf.isUsuallySongs ? "track" : "album", providerInstanceID: "shelves", rawID: "\(shelf.rawValue)-\(index)",
                title: "Album \(index)", artistName: "Artist", artistRawID: nil, albumTitle: nil, albumRawID: nil,
                year: 2026, genre: nil, durationMilliseconds: nil, songCount: 9, albumCount: nil, discNumber: nil,
                trackNumber: nil, sourceContainer: nil, artworkKey: "\(shelf.rawValue)-\(index)", owner: nil,
                favourite: nil, rating: nil, playCount: nil, playability: shelf.isUsuallySongs ? "streamable" : nil, detailComplete: false, metadataMissing: false)!
        }
        windows[shelf]?(DulcetLibraryWindow(sequence: 1, freshness: .live, coverage: "complete", total: 8,
            leadingOffset: 0, header: nil, items: albums, itemsState: "present", order: "server",
            anchorRawID: nil, anchorIndex: nil))
    }

    func subscribeWindow(_ query: DulcetLibraryQuery,
                         onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void) -> any DulcetLibraryWindowSubscribing {
        if case let .listenNow(shelf) = query { windows[shelf] = onPublication }
        return ShelfPageNothing()
    }
    func subscribeSearch(onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void) -> any DulcetLibrarySearchSubscribing { ShelfPageNothing() }
    func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool { true }
    func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool { true }
    func subscribeFavouriteOutcomes(_ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void) -> any DulcetLibraryReaderCancellable { ShelfPageNothing() }
    func pendingChangeCount(completion: @escaping @MainActor (DulcetPendingChanges) -> Void) -> any DulcetLibraryReaderCancellable { ShelfPageNothing() }
    func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        completion(DulcetReaderConnection(epochKnown: !refusesConnections, serverReportsNoEpoch: false, discardedPendingChanges: 0,
            errorKind: refusesConnections ? "authentication" : nil))
        return ShelfPageNothing()
    }
    func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable { connect(completion: completion) }
    func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable { completion(false); return ShelfPageNothing() }
    func setOnline(_ reachable: Bool) {}
    func setForeground(_ foreground: Bool) {}
    func setNetworkConstrained(_ constrained: Bool) {}
    func close(completion: @escaping @MainActor () -> Void) { completion() }
}

@MainActor
private final class ShelfPageNothing: DulcetLibrarySearchSubscribing, DulcetLibraryWindowSubscribing, DulcetLibraryReaderCancellable {
    func updateQuery(_ text: String) {}
    func refresh() {}
    func loadMore() {}
    func loadBefore() {}
    func setViewport(first: Int, last: Int) {}
    func close() {}
    func cancel() {}
}
#endif
