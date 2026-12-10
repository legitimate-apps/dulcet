import CoreGraphics
import Foundation
import ImageIO
import Testing
@testable import DulcetKit

private let server = "library"

@MainActor
private final class Cancel: DulcetLibraryReaderCancellable, DulcetArtworkFetchOperation, DulcetAccountConnectOperation {
    func cancel() {}
}

/// A server and this device's disk, in one: what each cover key answers, and what has been kept.
@MainActor
private final class SleeveFetcher: DulcetArtworkKeeping {
    var served: [String: Data] = [:]
    /// Artist pictures that only stand in for a photo.
    var standIns: Set<String> = []
    private(set) var disk: [String: Data] = [:]
    private(set) var keptCovers = 0
    private(set) var requests: [DulcetArtworkFetchRequest] = []

    func fetch(_ request: DulcetArtworkFetchRequest, completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void)
        -> any DulcetArtworkFetchOperation {
        requests.append(request)
        let key = request.reference.artworkKey ?? ""
        let outcome: DulcetArtworkFetchOutcome
        if !request.excludedSizeBuckets.isEmpty || (request.purpose == .photo && standIns.contains(key)) {
            outcome = .unavailable
        } else if request.purpose != .recheck, let saved = disk[key] {
            outcome = .loaded(saved)
        } else if !request.cachedOnly, let data = served[key] {
            disk[key] = data
            outcome = .loaded(data)
        } else {
            outcome = .unavailable
        }
        Task { @MainActor in completion(outcome) }
        return Cancel()
    }

    func keepMadeCover(_ data: Data, for reference: DulcetArtworkReference) {
        keptCovers += 1
        disk[reference.artworkKey ?? ""] = data
    }
}

@MainActor
private final class SleeveReader: DulcetLibraryReading, DulcetArtworkMetadataReading {
    var keys: [String: String] = [:]
    var words: [String: DulcetAlbumSleeveWords] = [:]

    func artworkKey(for owner: DulcetArtworkOwner, rejecting: Set<String>, cachedOnly: Bool,
                    completion: @escaping @MainActor (DulcetArtworkOwnerLookup) -> Void) -> any DulcetLibraryReaderCancellable {
        let key = keys[owner.id.rawID]
        Task { @MainActor in completion(key.map { .key($0) } ?? .missing) }
        return Cancel()
    }
    func sleeveWords(forAlbum id: DulcetProviderItemID, cachedOnly: Bool,
                     completion: @escaping @MainActor (DulcetAlbumSleeveWords?) -> Void) {
        let found = words[id.rawID]
        Task { @MainActor in completion(found) }
    }

    func subscribeWindow(_ query: DulcetLibraryQuery, onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void)
        -> any DulcetLibraryWindowSubscribing { fatalError("unused") }
    func subscribeSearch(onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void)
        -> any DulcetLibrarySearchSubscribing { fatalError("unused") }
    func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool { false }
    func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool { false }
    func subscribeFavouriteOutcomes(_ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void)
        -> any DulcetLibraryReaderCancellable { Cancel() }
    func pendingChangeCount(completion: @escaping @MainActor (DulcetPendingChanges) -> Void)
        -> any DulcetLibraryReaderCancellable { Cancel() }
    func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable { Cancel() }
    func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable { Cancel() }
    func setOnline(_ reachable: Bool) {}
    func setForeground(_ foreground: Bool) {}
    func setNetworkConstrained(_ constrained: Bool) {}
    func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable { Cancel() }
    func close(completion: @escaping @MainActor () -> Void) { completion() }
}

@MainActor
private final class SleeveReaderFactory: DulcetLibraryReaderMaking {
    let reader: SleeveReader
    init(_ reader: SleeveReader) { self.reader = reader }
    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { reader }
}

@MainActor
private final class SleeveReachability: DulcetReachabilityMonitoring {
    var report: (@MainActor (Bool, Bool, Bool) -> Void)?
    func start(_ handler: @escaping @MainActor (Bool, Bool, Bool) -> Void) { report = handler; handler(true, false, false) }
    func stop() {}
}

@MainActor
private final class SleeveConnector: DulcetAccountConnecting {
    func connect(_ request: DulcetAccountConnectRequest, completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void)
        -> any DulcetAccountConnectOperation {
        completion(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL)))
        return Cancel()
    }
}

@MainActor
private struct SleeveApp {
    let fetcher = SleeveFetcher()
    let reader = SleeveReader()
    let reachability = SleeveReachability()
    let session: DulcetLibrarySession
    let source: DulcetAccountDataSource
    let store: DulcetPresentationStore
    let stock: Data

    init() throws {
        stock = try png(serverStockAlbumLike(96))
        session = DulcetLibrarySession(factory: SleeveReaderFactory(reader), reachability: reachability, unreachableGrace: .zero)
        source = DulcetAccountDataSource(connector: SleeveConnector(), artworkFetcher: fetcher,
                                         providerInstanceIDFactory: { server }, librarySession: session)
        store = DulcetPresentationStore(source: source)
        store.accountServerURL = "https://music.example.invalid"
        store.accountUsername = "listener"
        store.accountPassword = "fixture-password"
        store.submitAccountConnection()
        #expect(store.snapshot.accountConnected)
        #expect(session.account?.providerInstanceID == server, "control: the reader is open")
    }

    func load(_ artwork: DulcetArtwork, _ bucket: DulcetArtworkSizeBucket = .pixels256) async throws -> Data? {
        let reference = try #require(artwork.remoteReference)
        var outcome: DulcetArtworkFetchOutcome?
        _ = store.loadArtwork(reference, sizeBucket: bucket) { outcome = $0 }
        await artworkSettles { outcome != nil }
        return try #require(outcome).imageData
    }
}

private func png(_ image: CGImage) throws -> Data {
    let data = NSMutableData()
    let destination = try #require(CGImageDestinationCreateWithData(data, "public.png" as CFString, 1, nil))
    CGImageDestinationAddImage(destination, image, nil)
    #expect(CGImageDestinationFinalize(destination))
    return data as Data
}

private func plain(_ red: CGFloat, _ blue: CGFloat) throws -> Data {
    let context = try #require(CGContext(data: nil, width: 64, height: 64, bitsPerComponent: 8, bytesPerRow: 0,
        space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    context.setFillColor(CGColor(red: red, green: 0.3, blue: blue, alpha: 1))
    context.fill(CGRect(x: 0, y: 0, width: 64, height: 64))
    context.setFillColor(CGColor(red: blue, green: 0.8, blue: red, alpha: 1))
    context.fill(CGRect(x: 10, y: 10, width: 30, height: 20))
    return try png(#require(context.makeImage()))
}

private func art(_ key: String?) -> DulcetArtwork { .derived(seed: "s", serverID: server, artworkKey: key) }
private func id(_ raw: String) -> DulcetProviderItemID { .init(providerInstanceID: server, rawID: raw) }

@Test @MainActor
func anAlbumWithoutACoverShowsOnePictureFromEveryPlaceThatNamesIt() async throws {
    let app = try SleeveApp()
    app.fetcher.served = ["al-friends": app.stock, "ar-willie": try plain(0.9, 0.1), "ar-guest": try plain(0.1, 0.9)]
    app.reader.keys = ["friends": "al-friends", "willie": "ar-willie", "guest": "ar-guest"]
    app.reader.words = ["friends": .init(title: "Willie & Friends", artist: "Willie Nelson", artistID: "willie", fromAlbum: true)]

    let tile = art("al-friends").forAlbum(id("friends"))
    // The song's own artist is a guest, and its row may not name a cover at all.
    let song = art("al-friends").forTrack(id("t1"), album: id("friends"), artist: id("guest"))
    let bareSong = art(nil).forTrack(id("t2"), album: id("friends"), artist: id("guest"))

    let shown = try #require(try await app.load(tile))
    #expect(shown != app.stock)
    #expect(try await app.load(song, .pixels512) == shown)
    #expect(try await app.load(bareSong, .pixels1024) == shown)
    #expect(app.fetcher.keptCovers == 1, "drawn once, not once per place")
    for artwork in [tile, song, bareSong] {
        let reference = try #require(artwork.remoteReference)
        #expect(app.source.cachedSystemArtwork(reference) == shown, "the Lock Screen has the same picture")
        #expect(app.source.cachedArtwork(reference, sizeBucket: .pixels256, allowingOtherSizes: true) != nil)
        #expect(app.store.isMadeCover(reference))
    }
    #expect(app.fetcher.requests.allSatisfy { !($0.reference.artworkKey ?? "").hasPrefix("dulcet-sleeve") || $0.cachedOnly },
            "the app's own name for a made cover never goes to the server")
    #expect(!app.fetcher.requests.contains { $0.reference.artworkKey == "ar-guest" })
}

@Test @MainActor
func aMadeCoverIsTheSamePictureOfflineAfterARelaunch() async throws {
    let online = try SleeveApp()
    online.fetcher.served = ["al-friends": online.stock, "ar-willie": try plain(0.9, 0.1)]
    let words = DulcetAlbumSleeveWords(title: "Willie & Friends", artist: "Willie Nelson", artistID: "willie", fromAlbum: true)
    online.reader.keys = ["friends": "al-friends", "willie": "ar-willie"]
    online.reader.words = ["friends": words]
    let tile = art("al-friends").forAlbum(id("friends"))
    let shown = try #require(try await online.load(tile))

    let offline = try SleeveApp()
    // The made cover is kept; the stock image and the photo may have been evicted.
    for (key, data) in online.fetcher.disk where key.hasPrefix("dulcet-sleeve") {
        offline.fetcher.keepMadeCover(data, for: .init(serverID: server, artworkKey: key))
    }
    offline.reader.keys = online.reader.keys
    offline.reader.words = ["friends": words]
    offline.reachability.report?(false, false, true)
    await artworkSettles { offline.session.isDeviceOffline }
    #expect(offline.session.isDeviceOffline)
    #expect(try await offline.load(art(nil).forTrack(id("t1"), album: id("friends"), artist: id("guest"))) == shown)
    #expect(offline.fetcher.requests.allSatisfy { $0.cachedOnly })
}

@Test @MainActor
func aRealCoverReplacesTheMadeOneWithoutARelaunch() async throws {
    let app = try SleeveApp()
    app.reader.keys = ["craze": "al-craze"]
    app.reader.words = ["craze": .init(title: "Latest Craze, Part 1", artist: "Peven Everett", artistID: nil, fromAlbum: true)]
    let tile = art("al-craze").forAlbum(id("craze"))
    let song = art("al-craze").forTrack(id("t1"), album: id("craze"), artist: nil)
    // The device still holds the stock image from before the cover was added.
    app.fetcher.served = ["al-craze": app.stock]
    _ = app.fetcher.fetch(.init(reference: .init(serverID: server, artworkKey: "al-craze"), sizeBucket: .pixels256,
        normalizedServerURL: "", username: "", password: "", allowLocalHTTP: false)) { _ in }
    let real = try plain(0.5, 0.6)
    app.fetcher.served = ["al-craze": real]
    var systemRefreshes = 0
    app.source.onArtworkReplaced = { systemRefreshes += 1 }

    let first = try #require(try await app.load(tile))
    #expect(first != app.stock && first != real, "control: the made cover is shown first")
    await artworkSettles { app.store.artworkRevision > 0 }
    #expect(app.store.artworkRevision == 1, "pictures on screen ask again")
    #expect(systemRefreshes == 1, "so does the Lock Screen")
    #expect(try await app.load(tile) == real)
    #expect(try await app.load(song) == real)
    let songReference = try #require(song.remoteReference), tileReference = try #require(tile.remoteReference)
    #expect(app.source.cachedSystemArtwork(songReference) == real)
    #expect(!app.store.isMadeCover(tileReference))
}

@Test @MainActor
func theServerIsAskedAgainAboutAMissingCoverOnlyOnceAnHour() async throws {
    let app = try SleeveApp()
    app.reader.words = ["craze": .init(title: "Latest Craze, Part 1", artist: "Peven Everett", artistID: nil, fromAlbum: true)]
    app.fetcher.served = ["al-craze": app.stock]
    let tile = art("al-craze").forAlbum(id("craze"))
    for _ in 0..<5 { _ = try await app.load(tile) }
    #expect(app.fetcher.requests.filter { $0.purpose == .recheck }.count == 1)
    #expect(app.store.artworkRevision == 0)
}

@Test @MainActor
func aSongsStockImageDoesNotHideItsAlbumsOwnCover() async throws {
    let app = try SleeveApp()
    let real = try plain(0.2, 0.7)
    app.fetcher.served = ["song-cover": app.stock, "album-cover": real]
    app.session.onArtworkOwnerSeen?(.album(id("album")), "song-cover")
    app.reader.keys = ["album": "album-cover"]
    #expect(try await app.load(art("song-cover").forTrack(id("t"), album: id("album"), artist: nil)) == real)
}

@Test @MainActor
func anotherPictureStandingInForAnArtistIsNotPrintedOnASleeve() async throws {
    let app = try SleeveApp()
    app.fetcher.served = ["al-craze": app.stock, "ar-peven": try plain(0.9, 0.2)]
    app.fetcher.standIns = ["ar-peven"]
    app.reader.keys = ["peven": "ar-peven"]
    app.reader.words = ["craze": .init(title: "Latest Craze, Part 1", artist: "Peven Everett", artistID: "peven", fromAlbum: true)]
    #expect(try await app.load(art("al-craze").forAlbum(id("craze"))) ==
            DulcetAlbumSleeve(title: "Latest Craze, Part 1", artist: "Peven Everett").render(photo: nil))
}

/// The stock-image checks look for flat fields and simple shapes, which is also what a sleeve is.
@Test
func noSleeveIsMistakenForAStockImage() throws {
    let photo = try #require(DulcetArtworkMemoryCache.decode(plain(0.8, 0.2)))
    for index in 0..<24 {
        let sleeve = DulcetAlbumSleeve(title: "Album \(index)", artist: "Artist \(index % 7)")
        let data = try #require(sleeve.render(photo: index.isMultiple(of: 2) ? nil : photo))
        let image = try #require(DulcetArtworkMemoryCache.decode(data, maximumPixelSize: 256))
        #expect(!DulcetStockAlbumImage.isStock(image), "sleeve \(index)")
        #expect(!DulcetStockArtistImage.isStock(image), "sleeve \(index)")
    }
}

@Test
func albumsByOneArtistGetDifferentSleeves() throws {
    let titles = ["Latest Craze, Part 1", "Laws Of Gravity", "The Realness", "Kissing Game"]
    let drawn = titles.compactMap { DulcetAlbumSleeve(title: $0, artist: "Peven Everett").render(photo: nil) }
    #expect(Set(drawn).count == titles.count)
    #expect(drawn.first == DulcetAlbumSleeve(title: titles[0], artist: "Peven Everett").render(photo: nil),
            "the same words always draw the same sleeve")
}

@Test
func aRealCoverReplacesADownloadsProtectedStockImage() async throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let cache = DulcetArtworkDiskCache(rootDirectory: root.appendingPathComponent("cache"),
                                       protectedDirectory: root.appendingPathComponent("kept"))
    let key = DulcetArtworkCacheKey(serverID: server, artworkKey: "al-1", sizeBucket: .pixels512)
    let stock = try png(serverStockAlbumLike(96))
    let real = try plain(0.4, 0.4)
    await cache.insertProtected(stock, for: key)
    #expect(await cache.saved(for: key)?.data == stock)
    await cache.insert(real, for: key)
    #expect(await cache.saved(for: key)?.data == real)
}

/// Online the server's short lifetime gives a stand-in away. Offline only the saved copy can, wherever it is kept.
@Test
func aStandInIsStillAStandInWhenItIsKeptForAStreamOrADownload() async throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let cache = DulcetArtworkDiskCache(rootDirectory: root.appendingPathComponent("cache"),
                                       protectedDirectory: root.appendingPathComponent("kept"))
    func key(_ name: String) -> DulcetArtworkCacheKey { .init(serverID: server, artworkKey: name, sizeBucket: .pixels1024) }
    await cache.insert(try plain(0.1, 0.2), for: key("standin"), freshFor: 300)
    await cache.insert(try plain(0.3, 0.4), for: key("photo"))
    await cache.protectDownloadedArtwork(serverID: server, artworkKeys: [], streamedArtworkKeys: ["standin", "photo"])
    #expect(await cache.saved(for: key("standin"))?.isPhoto == false)
    #expect(await cache.saved(for: key("photo"))?.isPhoto == true)

    let downloaded = key("downloaded")
    await cache.insertProtected(try plain(0.5, 0.6), for: downloaded)
    #expect(await cache.saved(for: downloaded)?.isPhoto != true)
    await cache.insert(try plain(0.5, 0.6), for: downloaded, freshFor: 300)
    #expect(await cache.saved(for: downloaded)?.isPhoto == false)
    await cache.insert(try plain(0.5, 0.6), for: downloaded)
    #expect(await cache.saved(for: downloaded)?.isPhoto == true)
}

@Test
func theDiskRemembersWhichArtistPicturesAreStandIns() async throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let cache = DulcetArtworkDiskCache(rootDirectory: root)
    func key(_ name: String) -> DulcetArtworkCacheKey { .init(serverID: server, artworkKey: name, sizeBucket: .pixels1024) }
    await cache.insert(try plain(0.1, 0.2), for: key("standin"), freshFor: 300)
    await cache.insert(try plain(0.3, 0.4), for: key("photo"))
    #expect(await cache.saved(for: key("standin"))?.isPhoto == false)
    #expect(await cache.saved(for: key("photo"))?.isPhoto == true)
}
