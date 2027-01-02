import Foundation

public enum DulcetDownloadState: String, Sendable, Hashable {
    case notDownloaded
    case queued
    case waitingForWiFi
    /// This device is full; it goes on by itself when there is room.
    case waitingForSpace
    case downloading
    case interrupted
    case missingFile
    case downloaded
    case cached
    case stale
    case failed

    public var isLocallyPlayable: Bool {
        self == .downloaded || self == .stale || self == .cached
    }
}

public struct DulcetDownloadRemovalOutcome: Sendable, Equatable {
    public let removedRawIDs: Set<String>
    public let retainedByAutomaticRawIDs: Set<String>
    public let deferredProtectedRawIDs: Set<String>

    public init(
        removedRawIDs: Set<String> = [],
        retainedByAutomaticRawIDs: Set<String> = [],
        deferredProtectedRawIDs: Set<String> = []
    ) {
        self.removedRawIDs = removedRawIDs
        self.retainedByAutomaticRawIDs = retainedByAutomaticRawIDs
        self.deferredProtectedRawIDs = deferredProtectedRawIDs
    }
}

public struct DulcetDownloadedAudioFormat: Sendable, Equatable {
    public let container: DulcetAudioContainer
    public let codec: String?
    public let bitRateKbps: Int?

    public init(container: DulcetAudioContainer, codec: String? = nil, bitRateKbps: Int? = nil) {
        self.container = container
        self.codec = codec
        self.bitRateKbps = bitRateKbps
    }
}

public struct DulcetOfflinePlaybackAsset: Sendable {
    public let expectedContainer: DulcetAudioContainer
    public let exactByteLength: Int64
    public let resource: any DulcetPlaybackResourceLoading
    /// A stream-cache recording, not a download the person asked for: never a response to a
    /// request for the Dolby Atmos mix (spec §29.4).
    public let cachedQuality: String?
    public let isStreamCache: Bool
    public let localMix: DulcetLocalMix?
    /// What a retained download actually holds (spec §14.5): codec wire name and cap bitrate when transcoded.
    public let deliveredCodec: String?
    public let deliveredBitRateKbps: Int?
    public var isAtmos: Bool { localMix != nil }

    public init(
        expectedContainer: DulcetAudioContainer,
        exactByteLength: Int64,
        resource: any DulcetPlaybackResourceLoading,
        isStreamCache: Bool = false,
        cachedQuality: String? = nil,
        localMix: DulcetLocalMix? = nil,
        deliveredCodec: String? = nil,
        deliveredBitRateKbps: Int? = nil
    ) {
        precondition(exactByteLength >= 0)
        self.expectedContainer = expectedContainer
        self.exactByteLength = exactByteLength
        self.resource = resource
        self.localMix = localMix
        self.cachedQuality = cachedQuality
        self.isStreamCache = isStreamCache
        self.deliveredCodec = deliveredCodec
        self.deliveredBitRateKbps = deliveredBitRateKbps
    }
}

@MainActor
public protocol DulcetDownloadControlling: AnyObject {
    var downloadsEnabled: Bool { get }
    var canDownload: Bool { get }
    func rememberDownloadAccess(_ allowed: Bool)
    /// Exact durable download count; nil refuses destructive replacement until readable.
    var downloadCountToRemove: Int? { get }
    func setStatusHandler(
        _ handler: @escaping @MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void
    )
    /// Invoked synchronously before an actual binding change can remove media.
    func setMediaBindingWillChangeHandler(_ handler: @escaping @MainActor (DulcetPlaybackAccount) -> Void)
    /// Forced replacement also retires a previously authenticated alias.
    func setMediaBindingWillBeReplacedHandler(_ handler: @escaping @MainActor () -> Void)
    func configure(account: DulcetPlaybackAccount)
    /// Stops remote transfers and late promotions after a known server replacement, retaining local media.
    func rejectServerIdentity()
    func serverAnswered()
    func serverAnswersAgain()
    /// Authenticated saved-credential continuity, committed before saving its canonical name.
    /// False means another provider/endpoint; a failed eligible adoption throws without purging.
    func adoptAuthenticatedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws -> Bool
    /// A different, unproven login must retire old media even if its spelling was an alias.
    func replaceUnconfirmedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws
    /// True only when both exact usernames own the current durable media epoch.
    func isSameMediaBinding(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool
    /// Shared canonical provider/endpoint comparison; no ownership or authentication is implied.
    func hasSameMediaOrigin(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool
    /// New automatic library intent may contact the server only after account negotiation.
    /// Existing durable downloads retain their saved-launch recovery exception.
    func setAutomaticDownloadContactPermitted(_ permitted: Bool)
    func requestDownload(_ track: DulcetTrack)
    func downloadNow(_ track: DulcetTrack)
    @discardableResult
    func removeDownload(_ id: DulcetProviderItemID) -> DulcetDownloadRemovalOutcome
    @discardableResult
    func removeDownloads(_ ids: [DulcetProviderItemID]) -> DulcetDownloadRemovalOutcome
    func verifyStoredFiles()
    func albumHasDownloadsWaitingForWiFi(_ albumID: DulcetProviderItemID) -> Bool
    func refreshWaitingAlbums()
    func status(for id: DulcetProviderItemID) -> DulcetDownloadState
    /// `status(for:)` of many songs, read together away from the main thread.
    func readStatuses(for ids: [DulcetProviderItemID]) async -> [DulcetProviderItemID: DulcetDownloadState]
    /// Stored container, codec and bitrate for a completed download without opening its file.
    func downloadedAudioFormat(for id: DulcetProviderItemID) -> DulcetDownloadedAudioFormat?
    func offlinePlaybackAsset(for track: DulcetTrack) -> DulcetOfflinePlaybackAsset?
    func offlinePlaybackAsset(for track: DulcetTrack, preferredQualityWireName: String,
                              allowLowerQualityFallback: Bool, asksForAtmos: Bool) -> DulcetOfflinePlaybackAsset?
    func offlinePlaybackAsset(
        for track: DulcetTrack,
        preferredQualityWireName: String,
        allowLowerQualityFallback: Bool
    ) -> DulcetOfflinePlaybackAsset?
    /// True while the store has not yet read which files are on this device, as just after a
    /// launch: a nil ``offlinePlaybackAsset(for:)`` then says nothing about the track.
    var localMediaIsSettling: Bool { get }
    /// Runs `body` once the store can answer ``offlinePlaybackAsset(for:)``, at once if it can now.
    func whenLocalMediaSettles(_ body: @escaping @MainActor () -> Void)
    /// Cancels account-owned tasks and deletes its downloaded files and durable rows.
    func removeAccountData() async -> Bool
    func disconnect()
    /// Called whenever `status(for:)` may have changed for items no status report named: once
    /// the downloads are reconciled, and when they are put away.
    func setServerIdentityChangedHandler(_ handler: @escaping @MainActor () -> Void)
    func setAuthenticationFailureHandler(_ handler: @escaping @MainActor () -> Void)
    func setStateRefreshHandler(_ handler: @escaping @MainActor () -> Void)
    /// Called when stored-file verification or reconciliation finds downloaded tracks whose files
    /// vanished from disk, passing the count of newly discovered missing tracks.
    func setMissingFilesHandler(_ handler: @escaping @MainActor (Int) -> Void)
    /// Called when a download stops automatically after reaching the per-track retry ceiling.
    func setDownloadStoppedNoticeHandler(_ handler: @escaping @MainActor () -> Void)
}

public extension DulcetDownloadControlling {
    var canDownload: Bool { downloadsEnabled }
    func rememberDownloadAccess(_ allowed: Bool) {}
    func readStatuses(for ids: [DulcetProviderItemID]) async -> [DulcetProviderItemID: DulcetDownloadState] { statuses(for: ids) }
    func statuses(for ids: [DulcetProviderItemID]) -> [DulcetProviderItemID: DulcetDownloadState] {
        Dictionary(ids.map { ($0, status(for: $0)) }, uniquingKeysWith: { first, _ in first })
    }
    func downloadNow(_ track: DulcetTrack) { requestDownload(track) }
    func albumHasDownloadsWaitingForWiFi(_ albumID: DulcetProviderItemID) -> Bool { false }
    func refreshWaitingAlbums() {}

    func serverAnswered() {}
    func serverAnswersAgain() {}
    func rejectServerIdentity() {}
    func setAuthenticationFailureHandler(_ handler: @escaping @MainActor () -> Void) {}
    var downloadCountToRemove: Int? { 0 }
    func adoptAuthenticatedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws -> Bool { false }
    func replaceUnconfirmedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws {}
    func isSameMediaBinding(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool { false }
    func hasSameMediaOrigin(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool { false }
    func setMediaBindingWillChangeHandler(_ handler: @escaping @MainActor (DulcetPlaybackAccount) -> Void) {}
    func setMediaBindingWillBeReplacedHandler(_ handler: @escaping @MainActor () -> Void) {}
    func setAutomaticDownloadContactPermitted(_ permitted: Bool) {}
    @discardableResult
    func removeDownload(_ id: DulcetProviderItemID) -> DulcetDownloadRemovalOutcome { removeDownloads([id]) }
    @discardableResult
    func removeDownloads(_ ids: [DulcetProviderItemID]) -> DulcetDownloadRemovalOutcome { .init() }
    func verifyStoredFiles() {}
    func downloadedAudioFormat(for id: DulcetProviderItemID) -> DulcetDownloadedAudioFormat? { nil }
    func offlinePlaybackAsset(for track: DulcetTrack, preferredQualityWireName: String,
                              allowLowerQualityFallback: Bool, asksForAtmos: Bool) -> DulcetOfflinePlaybackAsset? {
        offlinePlaybackAsset(for: track, preferredQualityWireName: preferredQualityWireName,
                             allowLowerQualityFallback: allowLowerQualityFallback)
    }
    func offlinePlaybackAsset(
        for track: DulcetTrack,
        preferredQualityWireName: String,
        allowLowerQualityFallback: Bool
    ) -> DulcetOfflinePlaybackAsset? {
        offlinePlaybackAsset(for: track)
    }
    func setServerIdentityChangedHandler(_ handler: @escaping @MainActor () -> Void) {}
    func setStateRefreshHandler(_ handler: @escaping @MainActor () -> Void) {}
    func setMissingFilesHandler(_ handler: @escaping @MainActor (Int) -> Void) {}
    func setDownloadStoppedNoticeHandler(_ handler: @escaping @MainActor () -> Void) {}
    var localMediaIsSettling: Bool { false }
    func whenLocalMediaSettles(_ body: @escaping @MainActor () -> Void) { body() }
}

/// A range-readable local file. Its description deliberately omits the container path.
public final class DulcetLocalFilePlaybackResource: DulcetPlaybackResourceLoading,
    @unchecked Sendable {
    private let fileURL: URL
    private let exactByteLength: Int64
    private let queue = DispatchQueue(label: "com.legitimateapps.dulcet.local-playback")

    public init(fileURL: URL, exactByteLength: Int64) {
        precondition(fileURL.isFileURL)
        precondition(exactByteLength >= 0)
        self.fileURL = fileURL
        self.exactByteLength = exactByteLength
    }

    public var description: String { "DulcetLocalFilePlaybackResource(<local-file>)" }

    public func load(
        _ request: DulcetPlaybackResourceLoadRequest,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        let operation = DulcetLocalFileLoadOperation()
        queue.async { [fileURL, exactByteLength] in
            guard !operation.isCancelled else {
                completion(.cancelled)
                return
            }
            guard request.range.start < exactByteLength else {
                completion(.failed(error: .sourceUnavailable, refreshReason: nil))
                return
            }
            let readableEnd = min(request.range.endInclusive, exactByteLength - 1)
            let readableLength = readableEnd - request.range.start + 1
            do {
                let handle = try FileHandle(forReadingFrom: fileURL)
                defer { try? handle.close() }
                try handle.seek(toOffset: UInt64(request.range.start))
                let data = try handle.read(upToCount: Int(readableLength)) ?? Data()
                guard !operation.isCancelled else {
                    completion(.cancelled)
                    return
                }
                guard data.count == Int(readableLength) else {
                    completion(.failed(error: .sourceUnavailable, refreshReason: nil))
                    return
                }
                completion(.loaded(
                    data: data,
                    contentInformation: DulcetPlaybackContentInformation(
                        contentLength: exactByteLength,
                        supportsByteRanges: true
                    )
                ))
            } catch {
                completion(.failed(error: .sourceUnavailable, refreshReason: nil))
            }
        }
        return operation
    }
}

private final class DulcetLocalFileLoadOperation: DulcetPlaybackResourceLoadOperation,
    @unchecked Sendable {
    private let lock = NSLock()
    private var cancelled = false

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    func cancel() {
        lock.lock()
        cancelled = true
        lock.unlock()
    }
}

/// The mix supplements a completed original. A fill clears a refusal only when it observes the mark clear.
public enum DulcetMixDownload {
    public static func shouldFetch(enabled: Bool, marked: Bool, advertised: Bool, stored: Bool, refused: Bool) -> Bool {
        enabled && marked && advertised && !stored && !refused
    }

    public static func refusals(previous: Set<String>, marked: Set<String>, missing: String?) -> Set<String> {
        var result = previous.intersection(marked)
        if let missing { result.insert(missing) }
        return result
    }

    public static func useMix(asks: Bool, stored: Bool) -> Bool { asks && stored }
}

public struct DulcetLocalMix: Sendable {
    public enum Recovery: Sendable { case restart, rebuild }
    private let file: URL
    private let inode: UInt64

    public init?(file: URL) {
        guard file.path.hasSuffix(".atmos.m4a"), let inode = Self.identity(file) else { return nil }
        self.file = file
        self.inode = inode
    }

    private static func identity(_ file: URL) -> UInt64? {
        (try? FileManager.default.attributesOfItem(atPath: file.path)[.systemFileNumber] as? NSNumber)?.uint64Value
    }

    /// A late failure must not remove a replacement downloaded to the same path.
    public func invalidate() {
        if Self.identity(file) == inode { try? FileManager.default.removeItem(at: file) }
    }

    public func retryStereo(_ event: DulcetPlaybackEvent, attempt: String, preloaded: Bool) -> Recovery? {
        guard case let .failedBeforeStart(id, _) = event, id.rawValue == attempt else { return nil }
        invalidate()
        return preloaded ? .rebuild : .restart
    }
}

public enum DulcetMixResponse: Equatable, Sendable {
    case keep(Int64), missing, wait(TimeInterval)

    /// Only a validated response can put pressure on the stream cache.
    public var reservation: Int64? {
        guard case let .keep(bytes) = self else { return nil }
        return bytes
    }

    public static func action(status: Int, validation: String, declared: String? = nil, bytes: Int64 = 0,
                              retryAfter: String? = nil, now: Date = Date()) -> Self {
        if status != 429, status < 500, validation == "missing" { return .missing }
        if status == 200, validation == "audio", bytes > 0 {
            if let declared, Int64(declared.trimmingCharacters(in: .whitespacesAndNewlines)) != bytes {
                return .wait(TimeInterval.retryDelay(retryAfter, now: now, fallback: 60))
            }
            return .keep(bytes)
        }
        return .wait(TimeInterval.retryDelay(retryAfter, now: now, fallback: 60))
    }

}

extension TimeInterval {
    public static func parsedRetryAfter(_ header: String?, now: Date) -> TimeInterval? {
        guard let value = header?.trimmingCharacters(in: .whitespacesAndNewlines), !value.isEmpty else { return nil }
        if let seconds = UInt64(value) { return max(1, TimeInterval(seconds)) }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss z"
        guard let date = formatter.date(from: value) else { return nil }
        return max(1, date.timeIntervalSince(now))
    }

    static func retryDelay(_ header: String?, now: Date, fallback: TimeInterval) -> TimeInterval {
        parsedRetryAfter(header, now: now) ?? fallback
    }
}
