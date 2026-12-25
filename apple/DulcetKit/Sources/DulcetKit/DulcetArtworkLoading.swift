import CoreGraphics
import Foundation
import ImageIO
#if canImport(UIKit) && !os(watchOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

public struct DulcetArtworkFetchRequest: Sendable,
    CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let reference: DulcetArtworkReference
    public let sizeBucket: DulcetArtworkSizeBucket
    public let normalizedServerURL: String
    public let username: String
    public let password: String
    public let allowLocalHTTP: Bool
    /// Read only the device cache until account negotiation has succeeded.
    public let cachedOnly: Bool
    /// Buckets already examined for this key that contained a stand-in.
    public let excludedSizeBuckets: Set<DulcetArtworkSizeBucket>
    public let purpose: Purpose

    public enum Purpose: Sendable {
        case picture
        /// Ask the server again about a cover it answered with its stock image, whatever is saved.
        case recheck
        /// A photo to print on a made cover. Another album's cover standing in for an artist the
        /// server has no photo of is no answer.
        case photo
        /// A cover the app made and kept on this device. No server is ever asked for one.
        case made
    }

    public init(
        reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        normalizedServerURL: String,
        username: String,
        password: String,
        allowLocalHTTP: Bool,
        cachedOnly: Bool = false,
        excludedSizeBuckets: Set<DulcetArtworkSizeBucket> = [],
        purpose: Purpose = .picture
    ) {
        self.purpose = purpose
        self.reference = reference
        self.sizeBucket = sizeBucket
        self.normalizedServerURL = normalizedServerURL
        self.username = username
        self.password = password
        self.allowLocalHTTP = allowLocalHTTP
        self.cachedOnly = cachedOnly || purpose == .made || !excludedSizeBuckets.isEmpty
        self.excludedSizeBuckets = excludedSizeBuckets
    }

    func asking(for size: DulcetArtworkSizeBucket) -> Self {
        size == sizeBucket ? self : Self(reference: reference, sizeBucket: size, normalizedServerURL: normalizedServerURL,
            username: username, password: password, allowLocalHTTP: allowLocalHTTP, cachedOnly: cachedOnly,
            excludedSizeBuckets: excludedSizeBuckets, purpose: purpose)
    }

    public var description: String { "DulcetArtworkFetchRequest(<redacted>)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror {
        Mirror(self, children: [("artworkFetchRequest", "<redacted>" as Any)], displayStyle: .struct)
    }
}

public enum DulcetArtworkFetchOutcome: Sendable {
    case loaded(Data)
    case loadedFromOtherSize(Data, DulcetArtworkSizeBucket)
    case unavailable
    case failed
    case cancelled

    var imageData: Data? {
        switch self {
        case let .loaded(data), let .loadedFromOtherSize(data, _): data
        case .unavailable, .failed, .cancelled: nil
        }
    }
}

@MainActor
public protocol DulcetArtworkFetchOperation: AnyObject {
    func cancel()
}

@MainActor
public protocol DulcetArtworkFetching: AnyObject {
    func fetch(
        _ request: DulcetArtworkFetchRequest,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> any DulcetArtworkFetchOperation
}

/// A fetcher that stores pictures on this device. Only one of these can hold an old stock image
/// worth asking about again, or keep a cover the app made.
@MainActor
public protocol DulcetArtworkKeeping: DulcetArtworkFetching {
    func keepMadeCover(_ data: Data, for reference: DulcetArtworkReference)
}

/// A picture already handed out that has a better one now.
public struct DulcetArtworkChange: Sendable, Equatable {
    public let serverID: String
    public let artworkKey: String
    /// The album whose made cover it supersedes.
    public let albumID: String?

    public init(serverID: String, artworkKey: String, albumID: String?) {
        self.serverID = serverID
        self.artworkKey = artworkKey
        self.albumID = albumID
    }

    public func concerns(_ reference: DulcetArtworkReference) -> Bool {
        reference.serverID == serverID
            && (reference.artworkKey == artworkKey || albumID != nil && reference.albumID == albumID)
    }
}

@MainActor
public protocol DulcetArtworkLoading: AnyObject {
    /// Whether the picture now shown for `reference` is one the app made for an album without a cover.
    func isMadeCover(_ reference: DulcetArtworkReference) -> Bool
    /// Called when a picture already handed out has been replaced by a better one.
    func setArtworkReplacedHandler(_ handler: @escaping @MainActor () -> Void)

    func cachedArtwork(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        allowingOtherSizes: Bool
    ) -> CGImage?

    @discardableResult
    func loadArtwork(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> (any DulcetArtworkFetchOperation)?

    /// An artist's photo, or `unavailable` where the server only has another picture standing in for one.
    @discardableResult
    func loadPhoto(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> (any DulcetArtworkFetchOperation)?

    /// Brings pictures this device has into memory before it returns, as many as `limit` allows, for
    /// a page whose first frame is being made. The server is not asked.
    func bringStoredArtwork(_ pictures: [(reference: DulcetArtworkReference, bucket: DulcetArtworkSizeBucket)], within limit: Duration)
    /// The picture shown for `reference`, as it came from the server or was drawn, and what it is
    /// known by. Of another size where only that one is in memory.
    func artworkData(_ reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket) -> (key: DulcetArtworkCacheKey, data: Data)?
    /// Takes in pictures that are already decoded, for the frame being made now.
    func bringArtwork(_ pictures: [DulcetReadPicture])
}

/// A fetcher whose stored pictures can be read without the main thread taking part.
public protocol DulcetStoredArtworkReading: AnyObject {
    /// The picture as it was saved, or nil when there is none or it is due to be asked for again.
    @MainActor func storedArtworkReader(serverID: String) -> @Sendable (DulcetArtworkCacheKey) async -> Data?
}

@MainActor
public protocol DulcetArtworkCacheRemoving: AnyObject {
    func removeCachedArtwork(serverID: String) async
}

public extension DulcetArtworkLoading {
    func artworkData(_ reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket) -> (key: DulcetArtworkCacheKey, data: Data)? { nil }
    func bringArtwork(_ pictures: [DulcetReadPicture]) {}
    func bringStoredArtwork(_ pictures: [(reference: DulcetArtworkReference, bucket: DulcetArtworkSizeBucket)], within limit: Duration) {}
    @discardableResult
    func loadPhoto(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> (any DulcetArtworkFetchOperation)? {
        loadArtwork(reference, sizeBucket: sizeBucket, completion: completion)
    }
    func isMadeCover(_ reference: DulcetArtworkReference) -> Bool { false }
    func setArtworkReplacedHandler(_ handler: @escaping @MainActor () -> Void) {}
    func cachedArtwork(
        _ reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        allowingOtherSizes: Bool
    ) -> CGImage? { nil }
}

/// A device-session LRU shared by artwork views. Admission accounts for both encoded bytes and
/// decoded pixels; an exact entry supplies bytes without another disk read, and another bucket
/// can paint immediately while the requested bucket loads.
///
/// It holds pixels already decoded: decoding happens off the main actor
/// (``decodeOffMain(_:maximumPixelSize:)``), because a cover decoded on it as a row scrolled
/// stalled the frame it arrived in.
///
/// The default bounds are sized for Listen Now on an iPhone, whose rows of 161 pt cards draw the
/// 512 px bucket: such a cover costs about 1 MB of pixels plus its encoded bytes, so the old
/// 32 MB held about 30 and scrolling back fetched and decoded again. 160 MB holds about 140 of
/// them -- every row of the screen with room to scroll back -- and 400 entries leaves room for
/// the small list and queue thumbnails beside them. It gives that memory back when it is wanted:
/// all of it when the system reports memory pressure, and all but the most recent
/// ``backgroundByteCount`` when the app goes to the background, where it may play for hours and
/// the system ends the largest apps first. A Mac app stays open behind other windows for days, so
/// there it gives all of it back when another app comes forward; the covers in view stay, because
/// their tiles hold them.
///
/// Core Animation keeps its own copy of a picture it has drawn for as long as the picture lives, so
/// a full cache costs about twice its bound. The Mac's bound is smaller for that reason: about 45
/// covers to scroll back over, and the disk cache behind them.
@MainActor
final class DulcetArtworkMemoryCache {
    private struct Entry {
        let data: Data
        let image: CGImage
        let cost: Int
        var access: UInt64
    }
    private var entries: [DulcetArtworkCacheKey: Entry] = [:]
    private var clock: UInt64 = 0
    private(set) var byteCount = 0
    var entryCount: Int { entries.count }
    private let maximumByteCount: Int
    private let maximumEntryCount: Int

    /// What a cache keeps while the app is in the background: the covers last drawn, such as the
    /// queue's and the player's, for the moment the app comes back. A Mac's window is still there
    /// with its covers, so it needs none.
#if os(macOS)
    static let backgroundByteCount = 0
#else
    static let backgroundByteCount = 32 * 1024 * 1024
#endif
    nonisolated(unsafe) private let memoryPressure: any DispatchSourceMemoryPressure
    nonisolated(unsafe) private var backgroundObserver: (any NSObjectProtocol)?

#if os(macOS)
    nonisolated static let defaultByteCount = 48 * 1024 * 1024
#else
    nonisolated static let defaultByteCount = 160 * 1024 * 1024
#endif

    init(maximumByteCount: Int = DulcetArtworkMemoryCache.defaultByteCount, maximumEntryCount: Int = 400) {
        precondition(maximumByteCount > 0 && maximumEntryCount > 0)
        self.maximumByteCount = maximumByteCount
        self.maximumEntryCount = maximumEntryCount
        memoryPressure = DispatchSource.makeMemoryPressureSource(eventMask: [.warning, .critical], queue: .main)
        memoryPressure.setEventHandler { [weak self] in
            MainActor.assumeIsolated { self?.trim(toByteCount: 0) }
        }
        memoryPressure.resume()
        #if canImport(UIKit) && !os(watchOS)
        let leftForeground = UIApplication.didEnterBackgroundNotification
        #elseif os(macOS)
        let leftForeground = NSApplication.didResignActiveNotification
        #endif
        #if !os(watchOS)
        backgroundObserver = NotificationCenter.default.addObserver(
            forName: leftForeground, object: nil, queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated { self?.trim(toByteCount: Self.backgroundByteCount) }
        }
        #endif
    }

    deinit {
        memoryPressure.cancel()
        if let backgroundObserver { NotificationCenter.default.removeObserver(backgroundObserver) }
    }

    /// Drops the least recently used entries until at most `limit` bytes remain.
    func trim(toByteCount limit: Int) {
        guard byteCount > limit else { return }
        for key in entries.sorted(by: { $0.value.access < $1.value.access }).map(\.key) {
            guard byteCount > limit else { return }
            remove(key)
        }
    }

    /// Decodes on a background thread, and measures the picture against the servers' stock
    /// pictures there too, so a view that then asks ``DulcetStockAlbumImage/isStock(_:)`` or
    /// ``DulcetStockArtistImage/isStock(_:)`` while drawing gets a remembered answer.
    nonisolated static func decodeOffMain(_ data: Data, maximumPixelSize: Int) async -> CGImage? {
        await Task.detached(priority: .userInitiated) { decodeForDrawing(data, maximumPixelSize: maximumPixelSize) }.value
    }

    nonisolated static func decodeForDrawing(_ data: Data, maximumPixelSize: Int) -> CGImage? {
        guard let image = decode(data, maximumPixelSize: maximumPixelSize) else { return nil }
        _ = DulcetStockAlbumImage.isStock(image)
        _ = DulcetStockArtistImage.isStock(image)
        return image
    }

    nonisolated static func decode(
        _ data: Data,
        maximumByteCount: Int = 32 * 1024 * 1024,
        maximumPixelSize: Int = 1024
    ) -> CGImage? {
        guard data.count < maximumByteCount, maximumPixelSize > 0,
              let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any],
              let width = (properties[kCGImagePropertyPixelWidth as String] as? NSNumber)?.intValue,
              let height = (properties[kCGImagePropertyPixelHeight as String] as? NSNumber)?.intValue,
              width > 0, height > 0,
              // Reserve up to four 32-bit channels before asking ImageIO to allocate pixels.
              width <= (maximumByteCount - data.count) / 16 / height else { return nil }
        return CGImageSourceCreateThumbnailAtIndex(source, 0, [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: maximumPixelSize,
            kCGImageSourceShouldCacheImmediately: true,
        ] as CFDictionary)
    }

    /// Admits `image`, decoded from `data` by ``decodeOffMain(_:maximumPixelSize:)``.
    func insert(_ data: Data, image: CGImage, for key: DulcetArtworkCacheKey) {
        let cost = data.count + image.bytesPerRow * image.height
        guard cost <= maximumByteCount else { return }
        remove(key)
        clock &+= 1
        entries[key] = Entry(data: data, image: image, cost: cost, access: clock)
        byteCount += cost
        while entries.count > maximumEntryCount || byteCount > maximumByteCount {
            guard let oldest = entries.min(by: { $0.value.access < $1.value.access })?.key else { break }
            remove(oldest)
        }
    }

    func data(for key: DulcetArtworkCacheKey, allowingOtherSizes: Bool = false) -> Data? {
        entry(for: key, allowingOtherSizes: allowingOtherSizes)?.data
    }

    func image(for key: DulcetArtworkCacheKey, allowingOtherSizes: Bool = true) -> CGImage? {
        entry(for: key, allowingOtherSizes: allowingOtherSizes)?.image
    }

    private func entry(for key: DulcetArtworkCacheKey, allowingOtherSizes: Bool) -> Entry? {
        guard let match = matchingKey(key, allowingOtherSizes: allowingOtherSizes) else { return nil }
        return touch(match)
    }

    func alternate(for key: DulcetArtworkCacheKey) -> DulcetArtworkFetchOutcome? {
        guard let match = matchingKey(key, allowingOtherSizes: true), match != key, let entry = touch(match) else { return nil }
        return .loadedFromOtherSize(entry.data, match.sizeBucket)
    }

    func cachedBuckets(for key: DulcetArtworkCacheKey) -> [DulcetArtworkSizeBucket] {
        DulcetArtworkSizeBucket.allCases.filter { bucket in
            entries[.init(serverID: key.serverID, artworkKey: key.artworkKey, sizeBucket: bucket, isMade: key.isMade)] != nil
        }
    }

    func matchingKey(_ key: DulcetArtworkCacheKey, allowingOtherSizes: Bool,
                     accepting: (CGImage) -> Bool = { _ in true }) -> DulcetArtworkCacheKey? {
        if let entry = entries[key], accepting(entry.image) { return key }
        guard allowingOtherSizes else { return nil }
        let larger = DulcetArtworkSizeBucket.allCases.filter { $0.rawValue > key.sizeBucket.rawValue }
        let smaller = DulcetArtworkSizeBucket.allCases.reversed().filter { $0.rawValue < key.sizeBucket.rawValue }
        return (larger + smaller).lazy.map { DulcetArtworkCacheKey(serverID: key.serverID, artworkKey: key.artworkKey, sizeBucket: $0,
                                                                  isMade: key.isMade) }
            .first { candidate in
                guard let entry = self.entries[candidate] else { return false }
                return accepting(entry.image)
            }
    }

    /// Drops the sizes of one of the server's covers that `isUnwanted` picks out.
    func remove(artworkKey: String, serverID: String, where isUnwanted: (CGImage) -> Bool) {
        for (key, entry) in entries where !key.isMade && key.artworkKey == artworkKey && key.serverID == serverID && isUnwanted(entry.image) {
            remove(key)
        }
    }

    func remove(serverID: String) {
        for key in entries.keys.filter({ $0.serverID == serverID }) { remove(key) }
    }

    private func touch(_ key: DulcetArtworkCacheKey) -> Entry? {
        guard var entry = entries[key] else { return nil }
        clock &+= 1
        entry.access = clock
        entries[key] = entry
        return entry
    }

    private func remove(_ key: DulcetArtworkCacheKey) {
        if let old = entries.removeValue(forKey: key) { byteCount -= old.cost }
    }
}

/// Revokes remote requests without removing artwork already accepted into the local cache.
@MainActor
public protocol DulcetArtworkRemoteAccessControlling: AnyObject {
    func rejectServerIdentity(serverID: String)
    func acceptServerIdentity(serverID: String)
}

/// An album or artist whose metadata names a cover. Its ID is never a getCoverArt key.
public enum DulcetArtworkOwner: Hashable, Sendable {
    case album(DulcetProviderItemID)
    case artist(DulcetProviderItemID)

    public var id: DulcetProviderItemID {
        switch self { case let .album(id), let .artist(id): return id }
    }
}

extension DulcetArtworkReference {
    var owners: [DulcetArtworkOwner] {
        let album = albumID.map { DulcetArtworkOwner.album(.init(providerInstanceID: serverID, rawID: $0)) }
        let artist = artistID.map { DulcetArtworkOwner.artist(.init(providerInstanceID: serverID, rawID: $0)) }
        return [album, artist].compactMap { $0 }
    }
}

public enum DulcetArtworkOwnerLookup: Sendable {
    case key(String)
    case missing
    case failed
}

/// What is printed on a made cover, read from the album itself so that every surface, whichever
/// song or tile it starts from, prints the same thing.
public struct DulcetAlbumSleeveWords: Sendable, Equatable {
    public let title: String
    public let artist: String?
    public let artistID: String?
    /// False when only a song on the album could be read; the cover is made again once the album can.
    public let fromAlbum: Bool

    public init(title: String, artist: String?, artistID: String?, fromAlbum: Bool) {
        self.title = title
        self.artist = artist
        self.artistID = artistID
        self.fromAlbum = fromAlbum
    }
}

@MainActor
public protocol DulcetArtworkMetadataReading: AnyObject {
    /// `rejecting` holds the keys that already answered with a stand-in.
    func artworkKey(for owner: DulcetArtworkOwner, rejecting: Set<String>, cachedOnly: Bool,
                    completion: @escaping @MainActor (DulcetArtworkOwnerLookup) -> Void) -> any DulcetLibraryReaderCancellable
    func sleeveWords(forAlbum id: DulcetProviderItemID, cachedOnly: Bool,
                     completion: @escaping @MainActor (DulcetAlbumSleeveWords?) -> Void) -> any DulcetLibraryReaderCancellable
}

/// Walks one song's or album's references in order: its own cover, its album's, the cover made for
/// the album, and the artist only where no album is known. Metadata is opened only after the
/// previous picture missed. A synchronous memory hit can finish or advance the walk before a
/// handle returns.
@MainActor
final class DulcetSongArtworkLoad: DulcetArtworkFetchOperation {
    typealias Lookup = (DulcetArtworkOwner, Set<String>, @escaping @MainActor (DulcetArtworkOwnerLookup) -> Void) -> (any DulcetLibraryReaderCancellable)?
    typealias Load = (String, Set<DulcetArtworkSizeBucket>, @escaping @MainActor (DulcetArtworkFetchOutcome, Bool) -> Void) -> (any DulcetArtworkFetchOperation)?
    /// Offered once the album's own covers have missed, with the keys that missed; the flag says a
    /// stock image was seen for them. Nil when no cover can be made.
    typealias Sleeve = (Set<String>, Bool, @escaping @MainActor (DulcetArtworkFetchOutcome?) -> Void) -> (any DulcetArtworkFetchOperation)?
    private let requestedSize: DulcetArtworkSizeBucket
    private let lookup: Lookup
    private var sleeve: Sleeve?
    private var sawStandIn = false
    private let load: Load
    private var owners: ArraySlice<DulcetArtworkOwner>
    private var tried: Set<String> = []
    private var completion: (@MainActor (DulcetArtworkFetchOutcome) -> Void)?
    private var failed = false
    private var step = 0
    private var stopStep: (() -> Void)?

    init(reference: DulcetArtworkReference, sizeBucket: DulcetArtworkSizeBucket, startAfterCurrentTurn: Bool = false,
         lookup: @escaping Lookup, load: @escaping Load, sleeve: Sleeve? = nil,
         completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void) {
        self.requestedSize = sizeBucket
        self.lookup = lookup
        self.load = load
        self.sleeve = reference.albumID == nil ? nil : sleeve
        self.completion = completion
        owners = reference.owners[...]
        if startAfterCurrentTurn {
            Task { @MainActor in
                guard self.completion != nil else { return } // Cancelled before the account was ready.
                self.tryKey(reference.artworkKey)
            }
        } else {
            tryKey(reference.artworkKey)
        }
    }

    private func tryKey(_ key: String?) {
        guard let key, tried.insert(key).inserted else { return nextOwner() }
        loadKey(key, excluding: [])
    }

    private func loadKey(_ key: String, excluding rejected: Set<DulcetArtworkSizeBucket>) {
        step += 1
        let current = step
        let operation = load(key, rejected) { [self] outcome, hasPicture in
            guard completion != nil, step == current else { return }
            if hasPicture { finish(outcome); return }
            if case .cancelled = outcome { finish(.cancelled); return }
            if case .failed = outcome { failed = true }
            if outcome.imageData != nil {
                sawStandIn = true
                let actual = if case let .loadedFromOtherSize(_, bucket) = outcome { bucket } else { requestedSize }
                var rejected = rejected
                if rejected.insert(actual).inserted, rejected.count < DulcetArtworkSizeBucket.allCases.count {
                    loadKey(key, excluding: rejected)
                    return
                }
            }
            nextOwner()
        }
        if current == step { stopStep = { operation?.cancel() } }
    }

    private func nextOwner() {
        if let sleeve, !owners.contains(where: { if case .album = $0 { true } else { false } }) {
            self.sleeve = nil
            // A cover that could not be asked for may exist: that is retried, not papered over.
            if failed, !sawStandIn { return finish(.failed) }
            step += 1
            let current = step
            let operation = sleeve(tried, sawStandIn) { [self] outcome in
                guard completion != nil, step == current else { return }
                if let outcome { finish(outcome) } else { nextOwner() }
            }
            if current == step { stopStep = { operation?.cancel() } }
            return
        }
        guard let owner = owners.popFirst() else { return finish(failed ? .failed : .unavailable) }
        step += 1
        let current = step
        let operation = lookup(owner, tried) { [self] result in
            guard completion != nil, step == current else { return }
            switch result {
            case let .key(key): tryKey(key)
            case .missing: nextOwner()
            case .failed:
                failed = true
                nextOwner()
            }
        }
        if current == step { stopStep = { operation?.cancel() } }
    }

    private func finish(_ outcome: DulcetArtworkFetchOutcome) {
        let deliver = completion
        completion = nil
        step += 1
        stopStep = nil
        deliver?(outcome)
    }

    func cancel() {
        step += 1
        completion = nil
        stopStep?()
        stopStep = nil
    }
}

/// Stops waiting for a picture that others may still be waiting for.
@MainActor
final class DulcetArtworkWait: DulcetArtworkFetchOperation, DulcetLibraryReaderCancellable {
    private var stop: (() -> Void)?
    init(_ stop: @escaping () -> Void) { self.stop = stop }
    func cancel() { stop?(); stop = nil }
}

/// Waits for one callback. Cancelling the task stops the work and ends the wait at once, whether or
/// not the callback ever comes.
@MainActor
func dulcetAnswer<Value: Sendable>(
    ifCancelled cancelled: Value,
    _ start: @MainActor (@escaping @MainActor (Value) -> Void) -> (@MainActor () -> Void)?
) async -> Value {
    let wait = DulcetAnswerWait<Value>()
    return await withTaskCancellationHandler {
        await withCheckedContinuation { continuation in
            wait.continuation = continuation
            guard !Task.isCancelled else { return wait.finish(cancelled) }
            let stop = start { wait.finish($0) }
            if wait.continuation != nil { wait.stop = stop }
        }
    } onCancel: {
        Task { @MainActor in
            let stop = wait.stop
            wait.finish(cancelled)
            stop?()
        }
    }
}

@MainActor
private final class DulcetAnswerWait<Value: Sendable> {
    var continuation: CheckedContinuation<Value, Never>?
    var stop: (@MainActor () -> Void)?

    func finish(_ value: Value) {
        stop = nil
        continuation?.resume(returning: value)
        continuation = nil
    }
}

/// One album's cover being made, and everyone waiting for it.
@MainActor
final class DulcetMadeCoverJob {
    let album: String
    let server: String
    let localOnly: Bool
    var waiters: [UUID: (bucket: DulcetArtworkSizeBucket, answer: @MainActor (DulcetArtworkFetchOutcome?) -> Void)] = [:]
    var task: Task<Void, Never>?

    init(album: String, server: String, localOnly: Bool) {
        self.album = album
        self.server = server
        self.localOnly = localOnly
    }
}
