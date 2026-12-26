import CryptoKit
import Darwin
import Foundation
import os

public struct DulcetArtworkCacheKey: Sendable, Hashable {
    public let serverID: String
    public let artworkKey: String
    public let sizeBucket: DulcetArtworkSizeBucket
    /// A cover the app drew. Server keys are opaque, so only a separate space keeps one of them from
    /// ever naming a made cover.
    public let isMade: Bool

    public init(
        serverID: String,
        artworkKey: String,
        sizeBucket: DulcetArtworkSizeBucket,
        isMade: Bool = false
    ) {
        self.isMade = isMade
        self.serverID = serverID
        self.artworkKey = artworkKey
        self.sizeBucket = sizeBucket
    }
}

/// A read-through artwork cache with an explicit global byte and entry bound.
///
/// Server and artwork identifiers are hashed only for filesystem-safe paths. They remain opaque
/// strings in the cache key and are never parsed, normalized, or reconstructed from item identity.
public actor DulcetArtworkDiskCache {
    public struct Statistics: Sendable, Equatable {
        public let entryCount: Int
        public let byteCount: Int
    }

    public struct AccountStatistics: Sendable, Equatable {
        public let evictableByteCount: Int
        public let protectedByteCount: Int
    }

    private struct Entry {
        let url: URL
        let byteCount: Int
        var lastAccess: Date
    }

    private let rootDirectory: URL
    public let protectedDirectory: URL
    private let maximumByteCount: Int
    private let maximumEntryCount: Int
    private let fileManager: FileManager
    private let now: @Sendable () -> Date
    private var indexedEntries: [String: Entry]?
    private var indexedByteCount = 0
    private var protectedPathsByServer: [String: Set<String>] = [:]
    private var streamOwners: [String: Set<String>] = [:]
    private var streamEntries: [String: [String: Entry]] = [:]
    private var streamInventoryDates: [String: Date] = [:]
    private var streamOwnershipNeedsRetry: Set<String> = []
    private(set) var directoryEnumerationCount = 0
    private var roughRead: Set<DulcetArtworkCacheKey> = []

    public init(
        rootDirectory: URL? = nil,
        protectedDirectory: URL? = nil,
        maximumByteCount: Int = 128 * 1024 * 1024,
        maximumEntryCount: Int = 2_048,
        fileManager: FileManager = .default,
        now: @escaping @Sendable () -> Date = Date.init
    ) {
        precondition(maximumByteCount > 0)
        precondition(maximumEntryCount > 0)
        self.fileManager = fileManager
        let resolvedRoot = (rootDirectory
            ?? fileManager.urls(for: .cachesDirectory, in: .userDomainMask)[0]
                .appendingPathComponent("DulcetArtwork", isDirectory: true))
            .standardizedFileURL.resolvingSymlinksInPath()
        self.rootDirectory = resolvedRoot
        let resolvedProtected: URL
        if let protectedDirectory {
            resolvedProtected = protectedDirectory
        } else if rootDirectory == nil,
                  let appSupport = fileManager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first {
            resolvedProtected = appSupport
                .appendingPathComponent("Dulcet", isDirectory: true)
                .appendingPathComponent("OfflineArtwork", isDirectory: true)
        } else {
            // Hidden sibling inside an injected test cache root so cache LRU enumeration ignores it.
            resolvedProtected = resolvedRoot.appendingPathComponent(".offline-protected", isDirectory: true)
        }
        self.protectedDirectory = resolvedProtected.standardizedFileURL.resolvingSymlinksInPath()
        self.maximumByteCount = maximumByteCount
        self.maximumEntryCount = maximumEntryCount
        self.now = now
        Self.excludeFromBackup(self.protectedDirectory, fileManager: fileManager)
    }

    private static func excludeFromBackup(_ directory: URL, fileManager: FileManager) {
        try? fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var url = directory
        try? url.setResourceValues(values)
    }

    /// A saved image and whether the server's short lifetime for it has run out.
    public struct Saved: Sendable, Equatable {
        public let data: Data
        /// The server said this image stays current only briefly (an artist's stand-in while a photo may
        /// still come) and that time has passed: ask again, and keep showing this only if asking fails.
        public let isStale: Bool
        /// Whether an artist's picture is a photo rather than another picture standing in for one;
        /// nil when it was saved before that was recorded.
        public var isPhoto: Bool? = true
    }

    /// A server gives a picture that only stands in for an artist's photo minutes to live, and a
    /// photo a day or no limit.
    public static func isStandIn(freshFor seconds: TimeInterval) -> Bool { seconds <= 3600 }

    public func data(for key: DulcetArtworkCacheKey) -> Data? {
        saved(for: key)?.data
    }

    public func saved(for key: DulcetArtworkCacheKey) -> Saved? {
        finishRemoval(key.serverID)
        let protected = protectedFileURL(for: key)
        if let protectedData = try? Data(contentsOf: protected), !protectedData.isEmpty {
            return Saved(data: protectedData, isStale: false, isPhoto: Self.photoMark(protected))
        }
        loadIndexIfNeeded()
        let url = fileURL(for: key)
        loadStreamIndex(for: key.serverID)
        if let entry = streamEntries[key.serverID]?[url.lastPathComponent] {
            do {
                let data = try Data(contentsOf: entry.url)
                if !data.isEmpty {
                    if Self.isRough(entry.url, key) { roughRead.insert(key) }
                    return Saved(data: data, isStale: Self.freshUntil(entry.url).map { now() >= $0 } ?? false,
                                 isPhoto: Self.isPhoto(entry.url))
                }
            } catch where Self.isMissingFile(error) {
                streamEntries[key.serverID]?[url.lastPathComponent] = nil
                streamOwnershipNeedsRetry.insert(key.serverID)
            } catch {
                // A temporarily unreadable file still occupies its bytes.
            }
        }
        guard let data = try? Data(contentsOf: url) else {
            forget(url)
            return nil
        }
        if Self.isRough(url, key) { roughRead.insert(key) }
        let access = now()
        let isStale = Self.freshUntil(url).map { access >= $0 } ?? false
        try? fileManager.setAttributes([.modificationDate: access], ofItemAtPath: url.path)
        remember(Entry(url: url, byteCount: data.count, lastAccess: access))
        return Saved(data: data, isStale: isStale, isPhoto: Self.isPhoto(url))
    }

    /// A small cover read from this cache that is from before 24 December 2026, when Dulcet Server shrank
    /// them roughly. It is shown as it is and fetched once more for the next time. Can go in the summer of
    /// 2027, when no device has one left.
    func takeRough(serverID: String) -> DulcetArtworkCacheKey? {
        roughRead.first { $0.serverID == serverID }.flatMap { roughRead.remove($0) }
    }

    /// Persists a full-size cover for a downloaded album outside purgeable `Caches/`, excluded
    /// from iCloud backup, so it survives storage pressure and offline use.
    public func insertProtected(
        _ data: Data,
        for key: DulcetArtworkCacheKey,
        isPhoto: Bool? = nil,
        authorize: @Sendable () -> Bool = { true }
    ) {
        guard !Task.isCancelled, authorize(), !data.isEmpty else { return }
        finishRemoval(key.serverID)
        Self.excludeFromBackup(protectedDirectory, fileManager: fileManager)
        var url = protectedFileURL(for: key)
        do {
            try fileManager.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: url, options: .atomic)
            if let isPhoto { Self.setIsPhoto(isPhoto, url) }
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try? url.setResourceValues(values)
            if streamOwners[key.serverID]?.contains(key.artworkKey) == true {
                retainStreamCopy(serverID: key.serverID, artworkKey: key.artworkKey)
            }
        } catch {
            try? fileManager.removeItem(at: url)
        }
    }

    public func hasProtectedArtwork(
        serverID: String,
        artworkKey: String,
        sizeBucket: DulcetArtworkSizeBucket = .pixels1024
    ) -> Bool {
        finishRemoval(serverID)
        let url = protectedFileURL(for: .init(serverID: serverID, artworkKey: artworkKey, sizeBucket: sizeBucket))
        guard let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
              values.isRegularFile == true,
              let size = values.fileSize,
              size > 0 else { return false }
        return true
    }

    /// Try the closest larger representation first, then the largest smaller one. Only the
    /// selected file is touched in the LRU, and reads never create aliases or duplicate bytes.
    public func alternate(for key: DulcetArtworkCacheKey, excluding rejected: Set<DulcetArtworkSizeBucket> = []) -> (bucket: DulcetArtworkSizeBucket, saved: Saved)? {
        let buckets = DulcetArtworkSizeBucket.allCases
        let candidates = buckets.filter { $0.rawValue > key.sizeBucket.rawValue }
            + buckets.reversed().filter { $0.rawValue < key.sizeBucket.rawValue }
        for bucket in candidates where !rejected.contains(bucket) {
            let alternate = DulcetArtworkCacheKey(serverID: key.serverID, artworkKey: key.artworkKey, sizeBucket: bucket,
                                                  isMade: key.isMade)
            if let saved = saved(for: alternate) { return (bucket, saved) }
        }
        return nil
    }

    /// `freshFor` is the server's short lifetime for the image in seconds (see `AppleArtworkFetchOutcome`),
    /// or nil for an image kept as long as its id. The file stays in the cache either way, so a stale image
    /// still shows offline; only its freshness is recorded beside it.
    /// Returns the bytes to display when this response completes.
    @discardableResult public func insert(
        _ data: Data, for key: DulcetArtworkCacheKey, freshFor: TimeInterval? = nil,
        authorize: @Sendable () -> Bool = { true }
    ) -> Data {
        finishRemoval(key.serverID)
        guard !Task.isCancelled, authorize(), !data.isEmpty, data.count <= maximumByteCount else { return data }
        loadIndexIfNeeded()
        let normal = fileURL(for: key)
        loadStreamIndex(for: key.serverID)
        let retained = streamEntries[key.serverID]?[normal.lastPathComponent]
        // A later server stand-in must not overwrite the stream's surviving picture.
        if let retained, Self.isStockImage(data) {
            guard let picture = try? Data(contentsOf: retained.url, options: .mappedIfSafe), !picture.isEmpty else { return data }
            if let freshFor, Self.freshUntil(retained.url) != nil {
                Self.setFreshUntil(now().addingTimeInterval(max(0, freshFor)), retained.url)
            }
            return picture
        }
        let url = retained?.url ?? normal
        do {
            try fileManager.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
            // An atomic write replaces the file, so a lifetime recorded for an earlier image goes with it.
            try data.write(to: url, options: .atomic)
            let access = now()
            if let freshFor {
                Self.setFreshUntil(access.addingTimeInterval(max(0, freshFor)), url)
            }
            let isPhoto = freshFor.map { !Self.isStandIn(freshFor: $0) } ?? true
            Self.setIsPhoto(isPhoto, url)
            if Self.isRough(url, key) { Self.setClean(url) }
            try fileManager.setAttributes([.modificationDate: access], ofItemAtPath: url.path)
            let entry = Entry(url: url, byteCount: data.count, lastAccess: access)
            if retained != nil {
                streamEntries[key.serverID]?[url.lastPathComponent] = entry
            } else {
                remember(entry)
                if !key.isMade, streamOwners[key.serverID]?.contains(key.artworkKey) == true {
                    retainStreamCopy(serverID: key.serverID, artworkKey: key.artworkKey)
                }
                evictIfNeeded()
            }
            // A protected copy may be the stock image or stand-in from before there was a real picture.
            let protected = protectedFileURL(for: key)
            if fileManager.fileExists(atPath: protected.path) {
                let mark = Self.photoMark(protected)
                if Self.isStockImage(at: protected) || isPhoto && mark != true, !Self.isStockImage(data) {
                    insertProtected(data, for: key, isPhoto: isPhoto, authorize: authorize)
                } else if mark == nil {
                    Self.setIsPhoto(isPhoto, protected)
                }
            }
        } catch {
            // An atomic replacement that failed leaves the previous cover available.
        }
        return data
    }

    private nonisolated let pendingRemovals = OSAllocatedUnfairLock(initialState: Set<String>())

    // Actor jobs need not run in submission order. A new read or write that overtakes
    // this job does the removal itself before touching the same directories.
    public nonisolated func scheduleRemoval(serverID: String) {
        pendingRemovals.withLock { _ = $0.insert(serverID) }
        Task { await finishRemoval(serverID) }
    }

    private func finishRemoval(_ serverID: String) {
        if pendingRemovals.withLock({ $0.remove(serverID) != nil }) { remove(serverID: serverID) }
    }

    @discardableResult
    public func remove(serverID: String) -> Bool {
        roughRead = roughRead.filter { $0.serverID != serverID }
        let directory = serverDirectory(for: serverID)
        protectedPathsByServer[serverID] = nil
        streamOwners[serverID] = nil
        streamEntries[serverID] = nil
        streamInventoryDates[serverID] = nil
        streamOwnershipNeedsRetry.remove(serverID)
        var removed = true
        for location in [streamDirectory(for: serverID), directory, protectedServerDirectory(for: serverID)] {
            do { try fileManager.removeItem(at: location) }
            catch let error as CocoaError where error.code == .fileNoSuchFile {}
            catch { removed = false }
        }
        for entry in (indexedEntries ?? [:]).values.filter({ $0.url.deletingLastPathComponent().path == directory.path }) {
            forget(entry.url)
        }
        return removed
    }

    public func remove(_ key: DulcetArtworkCacheKey) {
        loadIndexIfNeeded()
        let url = fileURL(for: key)
        try? fileManager.removeItem(at: url)
        try? fileManager.removeItem(at: protectedFileURL(for: key))
        loadStreamIndex(for: key.serverID)
        if let retained = streamEntries[key.serverID]?.removeValue(forKey: url.lastPathComponent) {
            try? fileManager.removeItem(at: retained.url)
        }
        forget(url)
    }

    public func statistics() -> Statistics {
        loadIndexIfNeeded()
        return Statistics(entryCount: indexedEntries?.count ?? 0, byteCount: indexedByteCount)
    }

    /// The shared core supplies downloaded album cover identities. Pins cached 256 px entries
    /// and removes durable full-size offline covers whose downloads were removed.
    public func protectDownloadedArtwork(serverID: String, artworkKeys: [String], streamedArtworkKeys: [String] = []) {
        protectedPathsByServer[serverID] = Set(artworkKeys.map {
            fileURL(for: .init(serverID: serverID, artworkKey: $0, sizeBucket: .pixels256)).path
        })
        retainStreamArtwork(serverID: serverID, artworkKeys: streamedArtworkKeys)
        let keepProtectedFiles = Set(artworkKeys.flatMap { key in
            DulcetArtworkSizeBucket.allCases.map {
                protectedFileURL(for: .init(serverID: serverID, artworkKey: key, sizeBucket: $0)).lastPathComponent
            }
        })
        let serverDir = protectedServerDirectory(for: serverID)
        if let contents = try? fileManager.contentsOfDirectory(at: serverDir, includingPropertiesForKeys: nil) {
            for file in contents where !keepProtectedFiles.contains(file.lastPathComponent) {
                try? fileManager.removeItem(at: file)
            }
            if keepProtectedFiles.isEmpty {
                try? fileManager.removeItem(at: serverDir)
            }
        }
        loadIndexIfNeeded()
    }

    /// Keep one existing representation per artwork key used by completed stream-cache audio.
    /// Move it out of purgeable Caches so it has the same lifetime as the audio. When the last
    /// stream using a key goes away, return its cover to the ordinary bounded LRU.
    private func retainStreamArtwork(serverID: String, artworkKeys: [String]) {
        let wanted = Set(artworkKeys)
        loadStreamIndex(for: serverID, checkForChanges: true)
        let needsRetry = streamOwnershipNeedsRetry.remove(serverID) != nil
        guard streamOwners[serverID] != wanted || needsRetry else { return }
        streamOwners[serverID] = wanted
        loadIndexIfNeeded()
        var keep = Set<String>()
        for key in wanted {
            if let file = retainStreamCopy(serverID: serverID, artworkKey: key) { keep.insert(file) }
        }
        let previouslyHeld = streamEntries[serverID] ?? [:]
        for file in previouslyHeld.keys where !keep.contains(file) {
            releaseStreamCopy(serverID: serverID, file: file)
        }
        evictIfNeeded()
    }

    /// Prefer the player's size, then its nearest larger representation, then the thumbnails.
    @discardableResult
    private func retainStreamCopy(serverID: String, artworkKey: String) -> String? {
        let buckets: [DulcetArtworkSizeBucket] = [.pixels512, .pixels1024, .pixels256, .pixels96]
        var chosen: String?
        for bucket in buckets {
            let key = DulcetArtworkCacheKey(serverID: serverID, artworkKey: artworkKey, sizeBucket: bucket)
            let regular = fileURL(for: key)
            let file = regular.lastPathComponent
            if let retained = streamEntries[serverID]?[file] {
                if chosen == nil, !Self.isStockImage(at: retained.url) {
                    chosen = file
                    continue
                }
                // Older releases could pin a stock note even if a real thumbnail was cached.
                releaseStreamCopy(serverID: serverID, file: file)
            }
            guard chosen == nil else { continue }
            let directory = streamDirectory(for: serverID)
            let destination = directory.appendingPathComponent(file)
            do {
                let bytes: Int
                if let cached = indexedEntries?[regular.path], !Self.isStockImage(at: regular) {
                    try fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
                    try fileManager.moveItem(at: regular, to: destination)
                    forget(regular)
                    bytes = cached.byteCount
                } else {
                    // An explicit download may already hold the only copy. A link survives the
                    // removal of either owner without copying the image or modifying its bytes.
                    let downloaded = protectedFileURL(for: key)
                    guard let size = try? downloaded.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                          !Self.isStockImage(at: downloaded) else { continue }
                    try fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
                    try fileManager.linkItem(at: downloaded, to: destination)
                    bytes = size
                }
                streamEntries[serverID, default: [:]][file] = Entry(url: destination, byteCount: bytes, lastAccess: now())
                chosen = file
            } catch {
                if !Self.isMissingFile(error) { streamOwnershipNeedsRetry.insert(serverID) }
            }
        }
        return chosen
    }

    private func releaseStreamCopy(serverID: String, file: String) {
        guard let entry = streamEntries[serverID]?[file] else { return }
        let directory = serverDirectory(for: serverID)
        let regular = directory.appendingPathComponent(file)
        do {
            try fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
            if fileManager.fileExists(atPath: regular.path) {
                try fileManager.removeItem(at: entry.url)
            } else {
                try fileManager.moveItem(at: entry.url, to: regular)
                remember(Entry(url: regular, byteCount: entry.byteCount, lastAccess: entry.lastAccess))
            }
            streamEntries[serverID]?[file] = nil
        } catch {
            // The move can fail on either path. Keep charging the source until the next
            // inventory can confirm its absence, and retry even with the same owner set.
            streamOwnershipNeedsRetry.insert(serverID)
        }
    }

    private func streamDirectory(for serverID: String) -> URL {
        protectedDirectory.appendingPathComponent(".streams", isDirectory: true)
            .appendingPathComponent(Self.digest(serverID), isDirectory: true)
    }

    private static func isMissingFile(_ error: Error) -> Bool {
        let error = error as NSError
        return (error.domain == NSCocoaErrorDomain && [NSFileNoSuchFileError, NSFileReadNoSuchFileError].contains(error.code))
            || (error.domain == NSPOSIXErrorDomain && error.code == Int(ENOENT))
    }

    private func loadStreamIndex(for serverID: String, checkForChanges: Bool = false) {
        let previous = streamEntries[serverID]
        guard previous == nil || checkForChanges else { return }
        let directory = streamDirectory(for: serverID)
        let properties: Set<URLResourceKey> = [.fileSizeKey, .contentModificationDateKey, .isRegularFileKey]
        let files: [URL]
        let modified: Date?
        do {
            // Budget planning measures several times per trim. Inventory again only after
            // a directory change, including removal of a cover outside this cache instance.
            modified = try directory.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate
            if let modified, modified == streamInventoryDates[serverID] { return }
            files = try fileManager.contentsOfDirectory(at: directory, includingPropertiesForKeys: Array(properties))
        } catch {
            if Self.isMissingFile(error) {
                if previous?.isEmpty == false { streamOwnershipNeedsRetry.insert(serverID) }
                streamEntries[serverID] = [:]
            }
            streamInventoryDates[serverID] = nil
            return
        }
        var index: [String: Entry] = [:]
        var complete = true
        for file in files {
            let name = file.lastPathComponent
            do {
                let info = try file.resourceValues(forKeys: properties)
                if info.isRegularFile == true, let size = info.fileSize {
                    index[name] = Entry(url: file, byteCount: size, lastAccess: info.contentModificationDate ?? .distantPast)
                }
            } catch {
                // Directory enumeration can race a removal. On other errors preserve the
                // last known size and retry the inventory on the next accounting pass.
                if !Self.isMissingFile(error) {
                    index[name] = previous?[name]
                    complete = false
                }
            }
        }
        if (previous ?? [:]).keys != index.keys { streamOwnershipNeedsRetry.insert(serverID) }
        streamEntries[serverID] = index
        streamInventoryDates[serverID] = complete ? modified : nil
    }

    public func statistics(serverID: String) -> AccountStatistics {
        loadIndexIfNeeded()
        let directory = serverDirectory(for: serverID).path
        let protected = protectedPathsByServer[serverID] ?? []
        var evictableBytes = 0
        loadStreamIndex(for: serverID, checkForChanges: true)
        var protectedBytes = streamEntries[serverID]?.values.reduce(0) { $0 + $1.byteCount } ?? 0
        for entry in (indexedEntries ?? [:]).values where entry.url.deletingLastPathComponent().path == directory {
            if protected.contains(entry.url.path) { protectedBytes += entry.byteCount }
            else { evictableBytes += entry.byteCount }
        }
        // Durable full-size covers under `protectedDirectory` belong to downloaded music storage,
        // not the evictable Streaming Cache budget, so they are excluded from Streaming Cache usage.
        return AccountStatistics(evictableByteCount: evictableBytes, protectedByteCount: protectedBytes)
    }

    /// Executes the core's account target. The adapter never decides which media class gives
    /// up space, and cannot cross into another account or a downloaded album's pinned cover.
    public func trim(serverID: String, evictableByteTarget: Int64) {
        loadIndexIfNeeded()
        let directory = serverDirectory(for: serverID).path
        let protected = protectedPathsByServer[serverID] ?? []
        let candidates = (indexedEntries ?? [:]).values.filter {
            $0.url.deletingLastPathComponent().path == directory && !protected.contains($0.url.path)
        }.sorted {
            $0.lastAccess == $1.lastAccess ? $0.url.path < $1.url.path : $0.lastAccess < $1.lastAccess
        }
        var bytes = Int64(candidates.reduce(0) { $0 + $1.byteCount })
        for entry in candidates {
            guard bytes > max(0, evictableByteTarget) else { break }
            do {
                try fileManager.removeItem(at: entry.url)
                forget(entry.url)
                bytes -= Int64(entry.byteCount)
            } catch { continue }
        }
    }

    /// Each cache owner inventories disk once. Inserts and hits update the index in constant
    /// time; only crossing a bound sorts it, evicting a small batch to avoid sorting per cover.
    private func loadIndexIfNeeded() {
        guard indexedEntries == nil else { return }
        let entries = entriesByLastAccess()
        indexedEntries = Dictionary(uniqueKeysWithValues: entries.map { ($0.url.path, $0) })
        indexedByteCount = entries.reduce(0) { $0 + $1.byteCount }
        // Inventory is read-only: the shared core installs downloaded/current artwork pins
        // after reading usage. Trimming here could erase those covers during cold launch.
    }

    private func remember(_ entry: Entry) {
        forget(entry.url)
        indexedEntries?[entry.url.path] = entry
        indexedByteCount += entry.byteCount
    }

    private func forget(_ url: URL) {
        if let entry = indexedEntries?.removeValue(forKey: url.path) { indexedByteCount -= entry.byteCount }
    }

    private func evictIfNeeded() {
        guard (indexedEntries?.count ?? 0) > maximumEntryCount || indexedByteCount > maximumByteCount else { return }
        let entryTarget = maximumEntryCount - maximumEntryCount / 10
        let byteTarget = maximumByteCount - maximumByteCount / 10
        let oldest = (indexedEntries ?? [:]).values.sorted {
            if $0.lastAccess == $1.lastAccess { return $0.url.path < $1.url.path }
            return $0.lastAccess < $1.lastAccess
        }
        let protected = protectedPathsByServer.values.reduce(into: Set<String>()) { $0.formUnion($1) }
        for entry in oldest {
            if (indexedEntries?.count ?? 0) <= entryTarget && indexedByteCount <= byteTarget { break }
            if protected.contains(entry.url.path) { continue }
            do {
                try fileManager.removeItem(at: entry.url)
                forget(entry.url)
            } catch { break }
        }
    }

    private func entriesByLastAccess() -> [Entry] {
        directoryEnumerationCount += 1
        guard let enumerator = fileManager.enumerator(
            at: rootDirectory,
            includingPropertiesForKeys: [
                .isRegularFileKey,
                .contentModificationDateKey,
                .fileSizeKey,
            ],
            options: [.skipsHiddenFiles]
        ) else { return [] }
        return enumerator.compactMap { element -> Entry? in
            guard let url = element as? URL,
                  let values = try? url.resourceValues(forKeys: [
                      .isRegularFileKey,
                      .contentModificationDateKey,
                      .fileSizeKey,
                  ]),
                  values.isRegularFile == true else { return nil }
            return Entry(
                // Enumeration can spell a system symlink differently from URL construction.
                url: url.standardizedFileURL.resolvingSymlinksInPath(),
                byteCount: values.fileSize ?? 0,
                lastAccess: values.contentModificationDate ?? .distantPast
            )
        }.sorted { lhs, rhs in
            if lhs.lastAccess == rhs.lastAccess {
                return lhs.url.path < rhs.url.path
            }
            return lhs.lastAccess < rhs.lastAccess
        }
    }

    private static func isStockImage(_ data: Data) -> Bool {
        guard let image = DulcetArtworkMemoryCache.decode(data, maximumPixelSize: 96) else { return false }
        return DulcetStockAlbumImage.measure(image) || DulcetStockArtistImage.measure(image)
    }

    // Only retention needs this disk verdict. It follows the file on move or hard link, survives
    // a cold launch, and is cleared naturally when an atomic write replaces the image.
    private static func isStockImage(at url: URL) -> Bool {
        let attribute = "com.legitimateapps.dulcet.stock-image-v2"
        return url.withUnsafeFileSystemRepresentation { path in
            guard let path else { return false }
            var verdict: UInt8 = 0
            if getxattr(path, attribute, &verdict, 1, 0, 0) == 1 { return verdict != 0 }
            guard let bytes = try? Data(contentsOf: url, options: .mappedIfSafe) else { return false }
            verdict = isStockImage(bytes) ? 1 : 0
            _ = setxattr(path, attribute, &verdict, 1, 0, 0)
            return verdict != 0
        }
    }

    private static let photoAttribute = "com.legitimateapps.dulcet.is-photo"

    private static func setIsPhoto(_ value: Bool, _ url: URL) {
        var verdict: UInt8 = value ? 1 : 0
        _ = url.withUnsafeFileSystemRepresentation { path in
            guard let path else { return Int32(-1) }
            return setxattr(path, photoAttribute, &verdict, 1, 0, 0)
        }
    }

    private static func photoMark(_ url: URL) -> Bool? {
        var verdict: UInt8 = 0
        let read = url.withUnsafeFileSystemRepresentation { path -> Int in
            guard let path else { return -1 }
            return getxattr(path, photoAttribute, &verdict, 1, 0, 0)
        }
        return read == 1 ? verdict != 0 : nil
    }

    private static func isPhoto(_ url: URL) -> Bool? {
        photoMark(url) ?? (freshUntil(url) == nil ? true : nil)
    }

    private static let cleanAttribute = "com.legitimateapps.dulcet.clean"

    private static func isRough(_ url: URL, _ key: DulcetArtworkCacheKey) -> Bool {
        guard key.sizeBucket.rawValue <= DulcetArtworkSizeBucket.pixels256.rawValue, !key.isMade else { return false }
        return url.withUnsafeFileSystemRepresentation { path in
            guard let path else { return false }
            return getxattr(path, cleanAttribute, nil, 0, 0, 0) < 0
        }
    }

    private static func setClean(_ url: URL) {
        var mark: UInt8 = 1
        _ = url.withUnsafeFileSystemRepresentation { path in
            guard let path else { return Int32(-1) }
            return setxattr(path, cleanAttribute, &mark, 1, 0, 0)
        }
    }

    private static let freshUntilAttribute = "com.legitimateapps.dulcet.fresh-until"

    /// The lifetime rides in an extended attribute, so the cache's inventory of image files is unchanged.
    private static func setFreshUntil(_ date: Date, _ url: URL) {
        var seconds = date.timeIntervalSinceReferenceDate
        _ = url.withUnsafeFileSystemRepresentation { path in
            guard let path else { return Int32(-1) }
            return setxattr(path, freshUntilAttribute, &seconds, MemoryLayout<Double>.size, 0, 0)
        }
    }

    private static func freshUntil(_ url: URL) -> Date? {
        var seconds: Double = 0
        let read = url.withUnsafeFileSystemRepresentation { path -> Int in
            guard let path else { return -1 }
            return getxattr(path, freshUntilAttribute, &seconds, MemoryLayout<Double>.size, 0, 0)
        }
        return read == MemoryLayout<Double>.size ? Date(timeIntervalSinceReferenceDate: seconds) : nil
    }

    private func fileURL(for key: DulcetArtworkCacheKey) -> URL {
        serverDirectory(for: key.serverID).appendingPathComponent(
            Self.fileName(for: key),
            isDirectory: false
        )
    }

    private static func fileName(for key: DulcetArtworkCacheKey) -> String {
        "\(key.isMade ? "made-" : "")\(digest(key.artworkKey + "\0" + String(key.sizeBucket.rawValue))).image"
    }

    private func serverDirectory(for serverID: String) -> URL {
        rootDirectory.appendingPathComponent(Self.digest(serverID), isDirectory: true)
    }

    private func protectedFileURL(for key: DulcetArtworkCacheKey) -> URL {
        protectedServerDirectory(for: key.serverID).appendingPathComponent(
            Self.fileName(for: key),
            isDirectory: false
        )
    }

    private func protectedServerDirectory(for serverID: String) -> URL {
        protectedDirectory.appendingPathComponent(Self.digest(serverID), isDirectory: true)
    }

    private static func digest(_ value: String) -> String {
        // Thousands of names are made while an account's songs download; String(format:) took most of that time.
        let digits = Array("0123456789abcdef".utf8)
        return String(decoding: SHA256.hash(data: Data(value.utf8)).flatMap { [digits[Int($0 >> 4)], digits[Int($0 & 15)]] },
                      as: UTF8.self)
    }
}
