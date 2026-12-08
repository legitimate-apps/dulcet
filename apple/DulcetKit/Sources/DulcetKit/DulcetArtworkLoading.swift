import CoreGraphics
import Foundation
import ImageIO
#if canImport(UIKit) && !os(watchOS)
import UIKit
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

    public init(
        reference: DulcetArtworkReference,
        sizeBucket: DulcetArtworkSizeBucket,
        normalizedServerURL: String,
        username: String,
        password: String,
        allowLocalHTTP: Bool,
        cachedOnly: Bool = false
    ) {
        self.reference = reference
        self.sizeBucket = sizeBucket
        self.normalizedServerURL = normalizedServerURL
        self.username = username
        self.password = password
        self.allowLocalHTTP = allowLocalHTTP
        self.cachedOnly = cachedOnly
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

@MainActor
public protocol DulcetArtworkLoading: AnyObject {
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
}

@MainActor
public protocol DulcetArtworkCacheRemoving: AnyObject {
    func removeCachedArtwork(serverID: String) async
}

public extension DulcetArtworkLoading {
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
/// the system ends the largest apps first.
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
    /// queue's and the player's, for the moment the app comes back.
    static let backgroundByteCount = 32 * 1024 * 1024
    nonisolated(unsafe) private let memoryPressure: any DispatchSourceMemoryPressure
    nonisolated(unsafe) private var backgroundObserver: (any NSObjectProtocol)?

    init(maximumByteCount: Int = 160 * 1024 * 1024, maximumEntryCount: Int = 400) {
        precondition(maximumByteCount > 0 && maximumEntryCount > 0)
        self.maximumByteCount = maximumByteCount
        self.maximumEntryCount = maximumEntryCount
        memoryPressure = DispatchSource.makeMemoryPressureSource(eventMask: [.warning, .critical], queue: .main)
        memoryPressure.setEventHandler { [weak self] in
            MainActor.assumeIsolated { self?.trim(toByteCount: 0) }
        }
        memoryPressure.resume()
        #if canImport(UIKit) && !os(watchOS)
        backgroundObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main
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
        await Task.detached(priority: .userInitiated) {
            guard let image = decode(data, maximumPixelSize: maximumPixelSize) else { return nil }
            _ = DulcetStockAlbumImage.isStock(image)
            _ = DulcetStockArtistImage.isStock(image)
            return image
        }.value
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
        if let exact = touch(key) { return exact }
        guard allowingOtherSizes,
              let fallback = entries.keys.filter({
                  $0.serverID == key.serverID && $0.artworkKey == key.artworkKey
              }).min(by: {
                  abs($0.sizeBucket.rawValue - key.sizeBucket.rawValue)
                    < abs($1.sizeBucket.rawValue - key.sizeBucket.rawValue)
              }) else { return nil }
        return touch(fallback)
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
