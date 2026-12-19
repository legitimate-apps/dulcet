#if os(macOS)
import AppKit
#endif
import CoreGraphics
import Foundation
import ObjectiveC
import os
import Testing
@testable import DulcetKit

@Test
func credentialBearingArtworkRequestCannotPrintCredentials() {
    let canaries = [
        "https://listener:secret@music.example.invalid",
        "artwork-print-username",
        "artwork-print-password",
    ]
    let request = DulcetArtworkFetchRequest(
        reference: DulcetArtworkReference(
            serverID: "provider-instance-fixture",
            artworkKey: "cover:opaque"
        ),
        sizeBucket: .pixels256,
        normalizedServerURL: canaries[0],
        username: canaries[1],
        password: canaries[2],
        allowLocalHTTP: false
    )
    var dumpValue = ""
    dump(request, to: &dumpValue)
    let rendered = [
        String(describing: request),
        String(reflecting: request),
        dumpValue,
    ]

    for canary in canaries {
        #expect(rendered.allSatisfy { !$0.contains(canary) })
    }
    #expect(rendered.allSatisfy { $0.contains("<redacted>") })
}

@Test
func resizedArtworkSurvivesAColdCacheReadWithoutTheServer() async throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let shown = DulcetArtworkCacheKey(serverID: "server", artworkKey: "album-cover", sizeBucket: .pixels256)
    let requested = DulcetArtworkCacheKey(serverID: shown.serverID, artworkKey: shown.artworkKey, sizeBucket: .pixels512)
    let otherAccount = DulcetArtworkCacheKey(serverID: "other", artworkKey: shown.artworkKey, sizeBucket: .pixels512)
    let data = Data([0xff, 0xd8, 0xff])
    let writer = DulcetArtworkDiskCache(rootDirectory: root)
    await writer.insert(data, for: shown)

    let offline = DulcetArtworkDiskCache(rootDirectory: root)
    #expect(await offline.saved(for: requested) == nil)
    let alternate = await offline.alternate(for: requested)
    #expect(alternate?.bucket == shown.sizeBucket)
    #expect(alternate?.saved.data == data)
    #expect(await offline.alternate(for: otherAccount) == nil)
    #expect(await offline.statistics().entryCount == 1)
}

@Test
func artworkDiskCacheUsesTheExactTripleAndEvictsLeastRecentlyUsedEntries() async throws {
    let root = FileManager.default.temporaryDirectory
        .appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let dates = TestDateSource()
    let cache = DulcetArtworkDiskCache(
        rootDirectory: root,
        maximumByteCount: 100,
        maximumEntryCount: 2,
        now: dates.next
    )
    let first = DulcetArtworkCacheKey(
        serverID: "server:opaque-A",
        artworkKey: "artwork:opaque",
        sizeBucket: .pixels96
    )
    let secondBucket = DulcetArtworkCacheKey(
        serverID: "server:opaque-A",
        artworkKey: "artwork:opaque",
        sizeBucket: .pixels256
    )
    let otherServer = DulcetArtworkCacheKey(
        serverID: "server:opaque-B",
        artworkKey: "artwork:opaque",
        sizeBucket: .pixels96
    )

    await cache.insert(Data([1]), for: first)
    await cache.insert(Data([2]), for: secondBucket)
    #expect(await cache.data(for: first) == Data([1]))
    await cache.insert(Data([3]), for: otherServer)

    #expect(await cache.data(for: first) == Data([1]))
    #expect(await cache.data(for: secondBucket) == nil)
    #expect(await cache.data(for: otherServer) == Data([3]))
    #expect(await cache.statistics() == .init(entryCount: 2, byteCount: 2))

    await cache.remove(serverID: "server:opaque-A")
    #expect(await cache.data(for: first) == nil)
    #expect(await cache.data(for: otherServer) == Data([3]))
}

@Test
func artworkDiskCacheEnforcesItsByteBound() async {
    let root = FileManager.default.temporaryDirectory
        .appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let dates = TestDateSource()
    let cache = DulcetArtworkDiskCache(
        rootDirectory: root,
        maximumByteCount: 5,
        maximumEntryCount: 10,
        now: dates.next
    )
    let keys = ["first", "second"].map {
        DulcetArtworkCacheKey(
            serverID: "server:opaque",
            artworkKey: $0,
            sizeBucket: .pixels512
        )
    }

    await cache.insert(Data(repeating: 1, count: 4), for: keys[0])
    await cache.insert(Data(repeating: 2, count: 4), for: keys[1])

    #expect(await cache.data(for: keys[0]) == nil)
    #expect(await cache.data(for: keys[1]) == Data(repeating: 2, count: 4))
    #expect(await cache.statistics() == .init(entryCount: 1, byteCount: 4))
}

/// An artist's stand-in saved before a photo existed must not hide the photo for good (2026-11-26: Pavement's
/// page kept an album cover the server had since replaced). The server's short lifetime travels with the image;
/// past it the cache says "stale" (ask again) but still has the bytes, so offline the picture still shows.
@Test
func artworkDiskCacheMarksAShortLivedImageStaleOnlyAfterItsLifetimeAndKeepsItsBytes() async throws {
    let root = FileManager.default.temporaryDirectory
        .appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let clock = SettableDate()
    let cache = DulcetArtworkDiskCache(rootDirectory: root, now: clock.read)
    let standIn = DulcetArtworkCacheKey(serverID: "server:opaque", artworkKey: "ar-1", sizeBucket: .pixels1024)
    let lasting = DulcetArtworkCacheKey(serverID: "server:opaque", artworkKey: "al-1", sizeBucket: .pixels1024)

    await cache.insert(Data([1, 2, 3]), for: standIn, freshFor: 300)
    await cache.insert(Data([4, 5, 6]), for: lasting)
    #expect(await cache.saved(for: standIn) == .init(data: Data([1, 2, 3]), isStale: false, isPhoto: false))

    clock.now = clock.now.addingTimeInterval(299)
    #expect(await cache.saved(for: standIn)?.isStale == false)
    clock.now = clock.now.addingTimeInterval(1)
    #expect(await cache.saved(for: standIn) == .init(data: Data([1, 2, 3]), isStale: true, isPhoto: false))
    #expect(await cache.data(for: standIn) == Data([1, 2, 3]), "a stale image is still there to show offline")

    clock.now = clock.now.addingTimeInterval(10 * 365 * 86_400)
    #expect(await cache.saved(for: lasting) == .init(data: Data([4, 5, 6]), isStale: false), "no lifetime, kept as long as its id")

    // The photo that replaces the stand-in carries no short lifetime: the old one must not linger on it.
    await cache.insert(Data([7, 8, 9]), for: standIn)
    #expect(await cache.saved(for: standIn) == .init(data: Data([7, 8, 9]), isStale: false))
    clock.now = clock.now.addingTimeInterval(86_400)
    #expect(await cache.saved(for: standIn)?.isStale == false)

    // A fresh cache instance (the next launch) reads the same lifetime from disk.
    await cache.insert(Data([1]), for: standIn, freshFor: 60)
    clock.now = clock.now.addingTimeInterval(61)
    let relaunched = DulcetArtworkDiskCache(rootDirectory: root, now: clock.read)
    #expect(await relaunched.saved(for: standIn)?.isStale == true)
    #expect(await relaunched.statistics().entryCount == 2, "the lifetime adds no file to the cache's inventory")
}

private final class SettableDate: @unchecked Sendable {
    private let lock = NSLock()
    private var value = Date(timeIntervalSinceReferenceDate: 800_000_000)
    var now: Date {
        get { lock.lock(); defer { lock.unlock() }; return value }
        set { lock.lock(); value = newValue; lock.unlock() }
    }
    func read() -> Date { now }
}

private final class TestDateSource: @unchecked Sendable {
    private let lock = NSLock()
    private var tick: TimeInterval = 0

    func next() -> Date {
        lock.lock()
        defer { lock.unlock() }
        tick += 1
        return Date(timeIntervalSince1970: tick)
    }
}


@Test @MainActor
func decodedArtworkMemoryCacheReusesPixelsAcrossSizesAndStaysBounded() throws {
    let cache = DulcetArtworkMemoryCache(maximumByteCount: 1_000, maximumEntryCount: 2)
    let png = try artworkMemoryFixturePNG()
    let first = DulcetArtworkCacheKey(serverID: "art-A", artworkKey: "cover-A", sizeBucket: .pixels256)
    let second = DulcetArtworkCacheKey(serverID: "art-A", artworkKey: "cover-B", sizeBucket: .pixels96)
    let third = DulcetArtworkCacheKey(serverID: "art-B", artworkKey: "cover-C", sizeBucket: .pixels96)
    func insert(_ cache: DulcetArtworkMemoryCache, _ key: DulcetArtworkCacheKey) throws {
        let image = try #require(DulcetArtworkMemoryCache.decode(png, maximumPixelSize: key.sizeBucket.rawValue))
        cache.insert(png, image: image, for: key)
    }
    try insert(cache, first)
    try insert(cache, second)
    let image = try #require(cache.image(for: first))
    let fallback = try #require(cache.image(for: .init(serverID: first.serverID,
        artworkKey: first.artworkKey, sizeBucket: .pixels512)))
    #expect(image === fallback, "Another size reuses the decoded pixels for the first paint")
    try insert(cache, third)
    #expect(cache.data(for: second) == nil)
    #expect(cache.data(for: first) == png)
    #expect(cache.entryCount == 2)
    #expect(cache.byteCount <= 1_000)
    #expect(cache.image(for: .init(serverID: "art-A", artworkKey: "cover-C", sizeBucket: .pixels512)) == nil)
    cache.remove(serverID: "art-A")
    #expect(cache.data(for: first) == nil)
    #expect(cache.data(for: third) == png)
    let tooSmall = DulcetArtworkMemoryCache(maximumByteCount: png.count, maximumEntryCount: 2)
    #expect(DulcetArtworkMemoryCache.decode(png, maximumByteCount: png.count) == nil)
    try insert(tooSmall, first)
    #expect(tooSmall.entryCount == 0, "Encoded bytes plus decoded pixels must fit the byte bound")
}

/// Giving memory back keeps what was drawn last: the background trim keeps the queue's and the
/// player's covers for the moment the app returns, and a trim to zero empties the cache.
@Test @MainActor
func trimmingTheMemoryCacheKeepsTheMostRecentlyUsedCovers() throws {
    let cache = DulcetArtworkMemoryCache(maximumByteCount: 1_000_000, maximumEntryCount: 10)
    let png = try artworkMemoryFixturePNG()
    let keys = (0..<3).map {
        DulcetArtworkCacheKey(serverID: "art-A", artworkKey: "cover-\($0)", sizeBucket: .pixels96)
    }
    for key in keys {
        let image = try #require(DulcetArtworkMemoryCache.decode(png, maximumPixelSize: key.sizeBucket.rawValue))
        cache.insert(png, image: image, for: key)
    }
    let one = cache.byteCount / 3
    _ = cache.image(for: keys[0], allowingOtherSizes: false)
    cache.trim(toByteCount: one)
    #expect(cache.entryCount == 1)
    #expect(cache.data(for: keys[0]) == png, "the cover used last is the one kept")
    cache.trim(toByteCount: 0)
    #expect(cache.entryCount == 0 && cache.byteCount == 0)
}

#if os(macOS)
/// The Mac has no background to go to, so recent covers are given back when another app comes
/// forward. The covers in view are held by their tiles.
@Test @MainActor
func aMacAppBehindAnotherGivesBackItsRecentCovers() throws {
    let cache = DulcetArtworkMemoryCache()
    let image = try #require(DulcetArtworkMemoryCache.decode(artworkMemoryFixturePNG(), maximumPixelSize: 96))
    let encoded = Data(count: 8 * 1024 * 1024)
    for index in 0..<4 {
        cache.insert(encoded, image: image, for: DulcetArtworkCacheKey(
            serverID: "art-A", artworkKey: "cover-\(index)", sizeBucket: .pixels96))
    }
    #expect(cache.entryCount == 4)
    NotificationCenter.default.post(name: NSApplication.didResignActiveNotification, object: nil)
    #expect(cache.entryCount == 0 && cache.byteCount == 0)
}
#endif

@Test
func aTileFarFromTheVisiblePartOfItsShelfIsOutOfReach() {
    let tile = CGRect(x: 0, y: 0, width: 200, height: 200)
    let page = CGRect(x: -100, y: -300, width: 1000, height: 800)
    #expect(DulcetViewportReach.contains(tile, vertical: nil, horizontal: nil))
    #expect(DulcetViewportReach.contains(tile, vertical: page, horizontal: page))
    // Half a viewport away is near enough to have its cover ready; further is not.
    #expect(DulcetViewportReach.contains(tile, vertical: page.offsetBy(dx: 0, dy: -850), horizontal: page))
    #expect(!DulcetViewportReach.contains(tile, vertical: page.offsetBy(dx: 0, dy: -950), horizontal: page))
    #expect(!DulcetViewportReach.contains(tile, vertical: page.offsetBy(dx: 0, dy: 950), horizontal: page))
    #expect(!DulcetViewportReach.contains(tile, vertical: page, horizontal: page.offsetBy(dx: -1500, dy: 0)))
    #expect(!DulcetViewportReach.contains(tile, vertical: page, horizontal: page.offsetBy(dx: 900, dy: 0)))
}

@Test
func artworkDiskCacheInventoriesOnceAndTracksReplacementRemovalAndRelaunch() async throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let cache = DulcetArtworkDiskCache(rootDirectory: root, maximumByteCount: 50, maximumEntryCount: 10)
    let keys = (0..<20).map {
        DulcetArtworkCacheKey(serverID: "art-provider", artworkKey: "cover-\($0)", sizeBucket: .pixels96)
    }
    for key in keys { await cache.insert(Data([1, 2, 3]), for: key) }
    let last = try #require(keys.last)
    await cache.insert(Data(repeating: 7, count: 15), for: last)
    #expect(await cache.data(for: last) == Data(repeating: 7, count: 15))
    let stats = await cache.statistics()
    #expect(stats.entryCount <= 10 && stats.byteCount <= 50)
    #expect(await cache.directoryEnumerationCount == 1)
    let reopened = DulcetArtworkDiskCache(rootDirectory: root, maximumByteCount: 50, maximumEntryCount: 10)
    #expect(await reopened.statistics() == stats)
    #expect(await reopened.data(for: last) == Data(repeating: 7, count: 15))
    await reopened.remove(last)
    #expect(await reopened.statistics().entryCount == stats.entryCount - 1)
    await reopened.remove(serverID: "art-provider")
    #expect(await reopened.statistics() == .init(entryCount: 0, byteCount: 0))
    #expect(await reopened.directoryEnumerationCount == 1)
}


@Test
func cancelledArtworkWriteCannotRecreateADeletedServerCache() async {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let cache = DulcetArtworkDiskCache(rootDirectory: root)
    let key = DulcetArtworkCacheKey(serverID: "art-provider", artworkKey: "late-cover", sizeBucket: .pixels96)
    let gate = ArtworkCacheWriteGate()
    let write = Task {
        await gate.wait() // Intentionally resumes even after cancellation, like a late adapter.
        await cache.insert(Data([1, 2, 3]), for: key)
    }
    while !(await gate.isWaiting) { await Task.yield() }
    write.cancel()
    await cache.remove(serverID: key.serverID)
    await gate.release()
    await write.value
    #expect(await cache.data(for: key) == nil)
    #expect(await cache.statistics() == .init(entryCount: 0, byteCount: 0))
}

@Test
func artworkSharedBudgetTrimIsScopedAndPreservesDownloadedAlbumCover() async {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let cache = DulcetArtworkDiskCache(rootDirectory: root)
    let pinned = DulcetArtworkCacheKey(serverID: "provider-A", artworkKey: "album-cover", sizeBucket: .pixels256)
    let unpinned = DulcetArtworkCacheKey(serverID: "provider-A", artworkKey: "album-cover", sizeBucket: .pixels512)
    let otherAccount = DulcetArtworkCacheKey(serverID: "provider-B", artworkKey: "album-cover", sizeBucket: .pixels512)
    await cache.protectDownloadedArtwork(serverID: "provider-A", artworkKeys: ["album-cover"])
    await cache.insert(Data([1, 2]), for: pinned)
    await cache.insert(Data([3, 4, 5]), for: unpinned)
    await cache.insert(Data([6]), for: otherAccount)
    #expect(await cache.statistics(serverID: "provider-A") == .init(evictableByteCount: 3, protectedByteCount: 2))
    await cache.trim(serverID: "provider-A", evictableByteTarget: 0)
    #expect(await cache.data(for: unpinned) == nil)
    #expect(await cache.data(for: pinned) == Data([1, 2]))
    #expect(await cache.data(for: otherAccount) == Data([6]))
    await cache.protectDownloadedArtwork(serverID: "provider-A", artworkKeys: [])
    await cache.trim(serverID: "provider-A", evictableByteTarget: 0)
    #expect(await cache.data(for: pinned) == nil)
    #expect(await cache.data(for: otherAccount) == Data([6]))
}

private actor ArtworkCacheWriteGate {
    private var continuation: CheckedContinuation<Void, Never>?
    var isWaiting: Bool { continuation != nil }
    func wait() async { await withCheckedContinuation { continuation = $0 } }
    func release() { continuation?.resume(); continuation = nil }
}

@Test
func artworkColdInventoryPreservesCoverUntilSharedPinsAreRestored() async {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let pinned = DulcetArtworkCacheKey(serverID: "provider-A", artworkKey: "kept-cover", sizeBucket: .pixels256)
    let expendable = DulcetArtworkCacheKey(serverID: "provider-A", artworkKey: "grid-cover", sizeBucket: .pixels512)
    let writer = DulcetArtworkDiskCache(rootDirectory: root, maximumByteCount: 100)
    await writer.insert(Data(repeating: 1, count: 20), for: pinned)
    await writer.insert(Data(repeating: 2, count: 20), for: expendable)
    // A cold process can inventory a cache above its current bound before core restores pins.
    let reopened = DulcetArtworkDiskCache(rootDirectory: root, maximumByteCount: 30)
    #expect(await reopened.statistics(serverID: "provider-A").evictableByteCount == 40)
    await reopened.protectDownloadedArtwork(serverID: "provider-A", artworkKeys: ["kept-cover"])
    await reopened.trim(serverID: "provider-A", evictableByteTarget: 0)
    #expect(await reopened.data(for: pinned) == Data(repeating: 1, count: 20))
    #expect(await reopened.data(for: expendable) == nil)
    #expect(await reopened.statistics(serverID: "provider-A") == .init(evictableByteCount: 0, protectedByteCount: 20))
}

@Test
func downloadedAlbumFullSizeCoverLivesOutsideCachesExcludedFromBackupAndRemovedWithDownload() async throws {
    let tempBase = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let cachesDir = tempBase.appendingPathComponent("Caches", isDirectory: true)
    let durableDir = tempBase.appendingPathComponent("OfflineArtwork", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: tempBase) }

    let cache = DulcetArtworkDiskCache(rootDirectory: cachesDir, protectedDirectory: durableDir)
    let fullKey = DulcetArtworkCacheKey(serverID: "provider-A", artworkKey: "downloaded-album-cover", sizeBucket: .pixels1024)
    let thumbKey = DulcetArtworkCacheKey(serverID: "provider-A", artworkKey: "downloaded-album-cover", sizeBucket: .pixels256)
    let fullImageBytes = Data(repeating: 0xAB, count: 4096)

    await cache.insertProtected(fullImageBytes, for: fullKey)
    #expect(await cache.hasProtectedArtwork(serverID: "provider-A", artworkKey: "downloaded-album-cover", sizeBucket: .pixels1024))
    let backupValues = try durableDir.resourceValues(forKeys: [.isExcludedFromBackupKey])
    #expect(backupValues.isExcludedFromBackup == true)
    let protectedFiles = (FileManager.default.enumerator(
        at: durableDir,
        includingPropertiesForKeys: [.isRegularFileKey, .isExcludedFromBackupKey]
    )?.allObjects as? [URL] ?? []).filter {
        (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true
    }
    #expect(protectedFiles.count == 1)
    for file in protectedFiles {
        #expect(try file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    }

    // Simulate iOS purging the entire Caches/ directory: full-size cover and smaller alternate lookups still succeed.
    try? FileManager.default.removeItem(at: cachesDir)
    #expect(await cache.data(for: fullKey) == fullImageBytes)
    let alternate = await cache.alternate(for: thumbKey)
    #expect(alternate?.bucket == .pixels1024)
    #expect(alternate?.saved.data == fullImageBytes)

    // Removing the download clears its protected artwork key and removes the durable full-size cover file.
    await cache.protectDownloadedArtwork(serverID: "provider-A", artworkKeys: [])
    #expect(await cache.hasProtectedArtwork(serverID: "provider-A", artworkKey: "downloaded-album-cover", sizeBucket: .pixels1024) == false)
    #expect(await cache.data(for: fullKey) == nil)
}

@Test @MainActor
func songArtworkUsesTheArtistsPictureAfterBothCoversReturnTheSameStockImage() {
    let reference = DulcetArtworkReference(serverID: "library", artworkKey: "stock-cover",
        albumID: "release", artistID: "performer")
    var metadata: [DulcetArtworkOwner] = []
    var keys: [String] = []
    var delivered: Data?
    _ = DulcetSongArtworkLoad(reference: reference, sizeBucket: .pixels512, lookup: { owner, _, answer in
        metadata.append(owner)
        switch owner {
        case .album: answer(.key("stock-cover"))
        case .artist: answer(.key("portrait-version"))
        }
        return nil
    }, load: { key, rejected, answer in
        if !rejected.isEmpty { answer(.unavailable, false); return nil }
        keys.append(key)
        let portrait = key == "portrait-version"
        answer(.loaded(Data([portrait ? 2 : 1])), portrait)
        return nil
    }, completion: { delivered = $0.imageData })
    #expect(metadata == [.album(.init(providerInstanceID: "library", rawID: "release")),
                         .artist(.init(providerInstanceID: "library", rawID: "performer"))])
    #expect(keys == ["stock-cover", "portrait-version"])
    #expect(delivered == Data([2]))
}

@Test @MainActor
func missingSongCoverUsesTheAlbumsCachedSizeAndDoesNotOpenTheArtist() {
    let reference = DulcetArtworkReference(serverID: "library", artworkKey: "track-version",
        albumID: "release", artistID: "performer")
    var delivered: DulcetArtworkFetchOutcome?
    var keys: [String] = []
    _ = DulcetSongArtworkLoad(reference: reference, sizeBucket: .pixels512, lookup: { owner, _, answer in
        #expect(owner == .album(.init(providerInstanceID: "library", rawID: "release")))
        answer(.key("album-version"))
        return nil
    }, load: { key, rejected, answer in
        #expect(rejected.isEmpty)
        keys.append(key)
        if key == "track-version" { answer(.unavailable, false) }
        else { answer(.loadedFromOtherSize(Data([1]), .pixels256), true) }
        return nil
    }, completion: { delivered = $0 })
    #expect(keys == ["track-version", "album-version"])
    guard case .loadedFromOtherSize(_, .pixels256) = delivered else {
        Issue.record("The album must retain its actual cache bucket")
        return
    }
}

@Test
func streamedArtworkSurvivesCachePurgeAndIsReleasedWithItsLastStream() async throws {
    let parent = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: parent) }
    let disposable = parent.appendingPathComponent("Caches")
    let durable = parent.appendingPathComponent("OfflineArtwork")
    let cache = DulcetArtworkDiskCache(rootDirectory: disposable, protectedDirectory: durable)
    let small = DulcetArtworkCacheKey(serverID: "s", artworkKey: "cover", sizeBucket: .pixels96)
    let player = DulcetArtworkCacheKey(serverID: "s", artworkKey: "cover", sizeBucket: .pixels512)
    let request = DulcetArtworkCacheKey(serverID: "s", artworkKey: "cover", sizeBucket: .pixels1024)
    await cache.insert(Data([1]), for: small)
    await cache.protectDownloadedArtwork(serverID: "s", artworkKeys: [], streamedArtworkKeys: ["cover"])
    #expect(await cache.statistics(serverID: "s") == .init(evictableByteCount: 0, protectedByteCount: 1))

    // A better size may arrive after the audio promotes. Only one size remains protected.
    await cache.insert(Data([2, 3]), for: player)
    #expect(await cache.statistics(serverID: "s") == .init(evictableByteCount: 1, protectedByteCount: 2))
    try FileManager.default.removeItem(at: disposable)
    let cold = DulcetArtworkDiskCache(rootDirectory: disposable, protectedDirectory: durable)
    #expect(await cold.alternate(for: request)?.saved.data == Data([2, 3]))
    #expect(await cold.data(for: small) == nil)
    #expect(await cold.hasProtectedArtwork(serverID: "s", artworkKey: "cover") == false)

    await cold.protectDownloadedArtwork(serverID: "s", artworkKeys: [], streamedArtworkKeys: [])
    #expect(await cold.statistics(serverID: "s") == .init(evictableByteCount: 2, protectedByteCount: 0))
    await cold.trim(serverID: "s", evictableByteTarget: 0)
    #expect(await cold.alternate(for: request) == nil)
}

@Test(arguments: [true, false])
func missingStreamArtworkStopsCountingWhileTheCacheIsOpen(readBeforeReconcile: Bool) async throws {
    let parent = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: parent) }
    let durable = parent.appendingPathComponent("OfflineArtwork")
    let cache = DulcetArtworkDiskCache(rootDirectory: parent.appendingPathComponent("Caches"), protectedDirectory: durable)
    let key = DulcetArtworkCacheKey(serverID: "s", artworkKey: "cover", sizeBucket: .pixels512)
    await cache.insert(Data([1, 2, 3]), for: key)
    await cache.protectDownloadedArtwork(serverID: "s", artworkKeys: [], streamedArtworkKeys: ["cover"])
    #expect(await cache.statistics(serverID: "s").protectedByteCount == 3)
    let streams = durable.appendingPathComponent(".streams")
    let server = try #require(FileManager.default.contentsOfDirectory(at: streams, includingPropertiesForKeys: nil).first)
    let file = try #require(FileManager.default.contentsOfDirectory(at: server, includingPropertiesForKeys: nil).first)
    try FileManager.default.removeItem(at: file)

    if readBeforeReconcile { #expect(await cache.data(for: key) == nil) }
    #expect(await cache.statistics(serverID: "s").protectedByteCount == 0)
    await cache.protectDownloadedArtwork(serverID: "s", artworkKeys: [], streamedArtworkKeys: [])
    #expect(await cache.statistics(serverID: "s") == .init(evictableByteCount: 0, protectedByteCount: 0))
}

@Test
func streamArtworkReleaseRetriesAfterTheCacheDirectoryIsWritableAgain() async throws {
    let parent = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: parent) }
    let disposable = parent.appendingPathComponent("Caches")
    let cache = DulcetArtworkDiskCache(rootDirectory: disposable, protectedDirectory: parent.appendingPathComponent("OfflineArtwork"))
    let key = DulcetArtworkCacheKey(serverID: "s", artworkKey: "cover", sizeBucket: .pixels512)
    let bytes = Data([1, 2, 3])
    await cache.insert(bytes, for: key)
    await cache.protectDownloadedArtwork(serverID: "s", artworkKeys: [], streamedArtworkKeys: ["cover"])
    try FileManager.default.removeItem(at: disposable)
    try Data([0]).write(to: disposable)

    await cache.protectDownloadedArtwork(serverID: "s", artworkKeys: [], streamedArtworkKeys: [])
    #expect(await cache.statistics(serverID: "s") == .init(evictableByteCount: 0, protectedByteCount: bytes.count))
    #expect(await cache.data(for: key) == bytes)

    try FileManager.default.removeItem(at: disposable)
    await cache.protectDownloadedArtwork(serverID: "s", artworkKeys: [], streamedArtworkKeys: [])
    #expect(await cache.statistics(serverID: "s") == .init(evictableByteCount: bytes.count, protectedByteCount: 0))
    #expect(await cache.data(for: key) == bytes)
}

/// Counts the pictures still alive: the marker is attached to a picture and goes with it.
private final class PictureMarker: @unchecked Sendable {
    nonisolated(unsafe) static var key: UInt8 = 0
    let gone: @Sendable () -> Void
    init(gone: @escaping @Sendable () -> Void) { self.gone = gone }
    deinit { gone() }
}

@Test
func askingWhetherAPictureIsStockDoesNotKeepThePicture() throws {
    let released = OSAllocatedUnfairLock(initialState: 0)
    for index in 0..<40 {
        try autoreleasepool {
            let context = try #require(CGContext(
                data: nil, width: 64, height: 64, bitsPerComponent: 8, bytesPerRow: 256,
                space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ))
            context.setFillColor(CGColor(red: Double(index) / 40, green: 0.2, blue: 0.6, alpha: 1))
            context.fill(CGRect(x: 0, y: 0, width: 64, height: 64))
            let image = try #require(context.makeImage())
            objc_setAssociatedObject(image, &PictureMarker.key, PictureMarker { released.withLock { $0 += 1 } },
                                     .OBJC_ASSOCIATION_RETAIN)
            #expect(!DulcetStockAlbumImage.isStock(image))
            #expect(!DulcetStockArtistImage.isStock(image))
            // The second answer comes from memory and must match the first.
            #expect(!DulcetStockAlbumImage.isStock(image))
            #expect(!DulcetStockArtistImage.isStock(image))
        }
    }
    #expect(released.withLock { $0 } == 40)
}
