import Foundation
import SwiftUI

public struct DulcetOfflineLibraryStorage: Sendable, Equatable {
    public var downloadAtmos = false
    /// Downloads wait because this device is full.
    public var lacksSpace = false
    /// What loads by itself has reached the account's own limit, so nothing more comes by itself.
    public var reachedLimit = false
    /// Songs here that turning Automatic Downloads off removes, and their size.
    public var automaticOnlyCount = 0
    public var automaticOnlyBytes: Int64 = 0
    public var automaticDownloadsEnabled: Bool
    public var automaticDownloadsOnCellular: Bool
    public var cacheBudgetBytes: Int64
    public var downloadBytes: Int64
    public var cacheBytes: Int64
    public var artworkBytes: Int64
    public var queuedAutomaticCount: Int
    public var completedAutomaticCount: Int
    public var waitingForWiFiAutomaticCount: Int

    public init(automaticDownloadsEnabled: Bool = false, automaticDownloadsOnCellular: Bool = false,
                cacheBudgetBytes: Int64 = 512 * 1_024 * 1_024,
                downloadBytes: Int64 = 0, cacheBytes: Int64 = 0, artworkBytes: Int64 = 0,
                queuedAutomaticCount: Int = 0, completedAutomaticCount: Int = 0,
                waitingForWiFiAutomaticCount: Int = 0) {
        self.automaticDownloadsEnabled = automaticDownloadsEnabled
        self.automaticDownloadsOnCellular = automaticDownloadsOnCellular
        self.cacheBudgetBytes = cacheBudgetBytes
        self.downloadBytes = downloadBytes
        self.cacheBytes = cacheBytes
        self.artworkBytes = artworkBytes
        self.queuedAutomaticCount = queuedAutomaticCount
        self.completedAutomaticCount = completedAutomaticCount
        self.waitingForWiFiAutomaticCount = waitingForWiFiAutomaticCount
    }

    /// What is added to My Library is downloaded without being asked for.
    public var bringsMore: Bool { automaticDownloadsEnabled && !reachedLimit }
}

/// Artwork executors apply this shared-policy plan before the media cache is mutated.
public enum DulcetArtworkCacheIntent: Sendable, Equatable {
    case reconcile(reservationBytes: Int64, budgetBytesOverride: Int64?)
    case clear
}

@MainActor
public protocol DulcetOfflineLibraryControlling: AnyObject {
    var offlineLibraryStorage: DulcetOfflineLibraryStorage { get }
    var hasStoppedDownloads: Bool { get }
    func retryStoppedDownloads()
    var downloadsLackSpace: Bool { get }
    var downloadsLibraryAdditions: Bool { get }
    func setAutomaticDownloadsEnabled(_ enabled: Bool)
    func setDownloadAtmos(_ enabled: Bool)
    func setAutomaticDownloadsOnCellular(_ enabled: Bool)
    func setStreamingCacheBudgetBytes(_ bytes: Int64)
    func clearStreamingCache()
}

public extension DulcetOfflineLibraryControlling {
    var hasStoppedDownloads: Bool { false }
    func retryStoppedDownloads() {}
    var downloadsLackSpace: Bool { offlineLibraryStorage.lacksSpace }
    var downloadsLibraryAdditions: Bool { offlineLibraryStorage.bringsMore }
    func setDownloadAtmos(_ enabled: Bool) {}
    func setAutomaticDownloadsOnCellular(_ enabled: Bool) {}
}

/// One playlist's download as its page shows it (spec §14.5.2).
public struct DulcetPlaylistDownload: Sendable, Equatable {
    /// The playlist's songs are kept on this device: by its own Download or by Automatic Downloads.
    public var wanted: Bool
    /// Kept only because Automatic Downloads is on.
    public var automatic: Bool
    public var songCount: Int
    public var downloadedCount: Int
    public var pendingCount: Int
    /// False while this device has not read the playlist's songs yet.
    public var songsKnown: Bool
    /// Pending songs currently held on cellular until Wi-Fi is available.
    public var waitingForWiFiCount: Int
    /// Songs that aren't here and have used up their tries.
    public var failedCount: Int
    /// This device is full.
    public var lacksSpace = false

    public init(wanted: Bool, automatic: Bool = false, songCount: Int = 0, downloadedCount: Int = 0,
                pendingCount: Int = 0, songsKnown: Bool = true, waitingForWiFiCount: Int = 0, failedCount: Int = 0) {
        self.wanted = wanted
        self.automatic = automatic
        self.songCount = songCount
        self.downloadedCount = downloadedCount
        self.pendingCount = pendingCount
        self.songsKnown = songsKnown
        self.waitingForWiFiCount = waitingForWiFiCount
        self.failedCount = failedCount
    }

    /// Every song the device knows is here.
    public var isComplete: Bool { wanted && songsKnown && songCount > 0 && downloadedCount >= songCount }
    /// Nothing is on its way any more and songs have failed: only another Download brings them.
    public var hasGivenUp: Bool { wanted && !isComplete && pendingCount == 0 && failedCount > 0 }
    /// Songs wait for room on this device.
    public var isWaitingForSpace: Bool { wanted && !isComplete && lacksSpace && pendingCount > waitingForWiFiCount }
    /// Songs are held on cellular waiting for Wi-Fi.
    public var isWaitingForWiFi: Bool { wanted && !isComplete && waitingForWiFiCount > 0 && pendingCount == waitingForWiFiCount }
    /// Songs are still on their way.
    public var isDownloading: Bool { wanted && !isComplete && !isWaitingForWiFi && !isWaitingForSpace && (pendingCount > 0 || !songsKnown) }
}

@MainActor
public protocol DulcetPlaylistDownloading: AnyObject {
    /// Nil where this device keeps no downloads or cannot read them now.
    func playlistDownload(_ playlistRawID: String) -> DulcetPlaylistDownload?
    /// Download the playlist, or remove its download. Songs downloaded on their own stay.
    func setPlaylistDownload(_ playlistRawID: String, wanted: Bool)
    func downloadPlaylistNow(_ playlistRawID: String)
}

public extension DulcetPlaylistDownloading {
    func downloadPlaylistNow(_ playlistRawID: String) {}
}

/// Shared with queued writes so a discarded copy cannot be opened again.
public final class DulcetPlaybackCacheWrite: @unchecked Sendable {
    private let lock = NSLock()
    private var abort: (@Sendable () -> Void)?

    public init(abort: @escaping @Sendable () -> Void = {}) { self.abort = abort }
    public var active: Bool { lock.withLock { abort != nil } }

    public func abandon() {
        let action = lock.withLock {
            defer { abort = nil }
            return abort
        }
        action?()
    }
}

/// Observes the already validated engine response. It neither creates a request nor changes the
/// result, range, completion timing, or cancellation delivered to the player.
public final class DulcetCachingPlaybackResource: DulcetProgressivePlaybackResourceLoading, @unchecked Sendable {
    private let source: any DulcetPlaybackResourceLoading
    let cacheWrite: DulcetPlaybackCacheWrite?
    public var cachesRemoteResponses: Bool { cacheWrite?.active == true }
    private let observe: @Sendable (DulcetPlaybackResourceLoadRequest, Data, DulcetPlaybackContentInformation) -> Void
    private let release: @Sendable () -> Void

    public init(source: any DulcetPlaybackResourceLoading,
                cacheWrite: DulcetPlaybackCacheWrite? = DulcetPlaybackCacheWrite(),
                observe: @escaping @Sendable (DulcetPlaybackResourceLoadRequest, Data, DulcetPlaybackContentInformation) -> Void,
                release: @escaping @Sendable () -> Void = {}) {
        self.source = source
        self.cacheWrite = cacheWrite
        self.observe = observe
        self.release = release
        if let cacheWrite, let progressive = source as? any DulcetProgressivePlaybackResourceLoading,
           progressive.loadsWholeRepresentationProgressively {
            progressive.setWholeRepresentationObserver { data, information in
                guard cacheWrite.active, !data.isEmpty, Int64(data.count) == information.contentLength else { return }
                let wholeRequest = DulcetPlaybackResourceLoadRequest(
                    range: DulcetPlaybackByteRange(start: 0, endInclusive: information.contentLength - 1),
                    requiresAudioSignature: true
                )
                observe(wholeRequest, data, information)
            }
        }
    }
    public var loadsWholeRepresentationProgressively: Bool {
        (source as? any DulcetProgressivePlaybackResourceLoading)?.loadsWholeRepresentationProgressively ?? false
    }
    public func setWholeRepresentationObserver(
        _ observer: (@Sendable (Data, DulcetPlaybackContentInformation) -> Void)?
    ) {
        (source as? any DulcetProgressivePlaybackResourceLoading)?.setWholeRepresentationObserver(observer)
    }
    public func loadProgressively(_ request: DulcetPlaybackResourceLoadRequest,
        receive: @escaping @Sendable (Data, DulcetPlaybackContentInformation) -> Void,
        completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void
    ) -> any DulcetPlaybackResourceLoadOperation {
        guard let progressive = source as? any DulcetProgressivePlaybackResourceLoading else {
            return load(request) { outcome in
                if case let .loaded(data, information) = outcome { receive(data, information) }
                completion(outcome)
            }
        }
        guard let cacheWrite, cacheWrite.active else {
            return progressive.loadProgressively(request, receive: receive, completion: completion)
        }
        let received = ProgressiveCacheWindow()
        return progressive.loadProgressively(request, receive: { data, information in
            if cacheWrite.active { received.append(data) }
            receive(data, information)
        }, completion: { [observe] outcome in
            if cacheWrite.active, case let .loaded(_, information) = outcome, !received.data.isEmpty {
                observe(request, received.data, information)
            }
            completion(outcome)
        })
    }

    deinit { release() }
    public var description: String { "DulcetCachingPlaybackResource(<redacted>)" }
    public func load(_ request: DulcetPlaybackResourceLoadRequest,
                     completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void) -> any DulcetPlaybackResourceLoadOperation {
        guard let cacheWrite, cacheWrite.active else { return source.load(request, completion: completion) }
        return source.load(request) { [observe] outcome in
            if cacheWrite.active, case let .loaded(data, information) = outcome { observe(request, data, information) }
            completion(outcome)
        }
    }
    public var receivedPlaybackBytes: UInt64 { source.receivedPlaybackBytes }
    public var waitingForServerCapacity: Bool { source.waitingForServerCapacity }
    public func beginPlaybackSeek() { source.beginPlaybackSeek() }
    public func observeTransfers(_ observer: @escaping @Sendable (DulcetPlaybackTransferTiming) -> Void) -> Bool {
        source.observeTransfers(observer)
    }
    public func holdTransfers(_ held: Bool, interrupting: Bool) {
        source.holdTransfers(held, interrupting: interrupting)
    }
    public func wakeTransportRetries(topologyChanged: Bool) {
        source.wakeTransportRetries(topologyChanged: topologyChanged)
    }
}

struct DulcetDownloadButton: View {
    let action: () -> Void

    var body: some View {
        Button(DulcetStrings.download, systemImage: "arrow.down.circle", action: action)
    }
}

/// Said where the downloads are, while one waits because the device is full.
struct DulcetNotEnoughSpaceLine: View {
    var body: some View {
        Label(DulcetStrings.downloadNotEnoughSpace, systemImage: "exclamationmark.circle")
            .accessibilityIdentifier("dulcet.downloads.notEnoughSpace")
    }
}

struct DulcetOfflineLibrarySection: View {
    @Bindable var store: DulcetPresentationStore
    @State private var confirmsClearCache = false
    @State private var confirmsAutomaticOff = false
    private var storage: DulcetOfflineLibraryStorage { store.offlineLibraryStorage ?? .init() }
    var body: some View {
        if store.offersOfflineStorage {
            // Three groups, as the system's storage pages have: what is kept offline, what it
            // occupies, and the streaming cache with its own action. A Form gives each control
            // its own row; one shared row would let a picker's hit area take a neighbour's tap.
            Section {
                if store.canDownload {
                    automaticDownloadsToggle
#if !os(macOS)
                    automaticDownloadsOnCellularToggle
#endif
                    downloadAtmosToggle
                } else {
                    Text(DulcetStrings.downloadsOff)
                }
            } header: {
                Text(DulcetStrings.offlineMusic)
            } footer: {
                if store.canDownload { automaticProgress }
            }
            .accessibilityElement(children: .contain)
            Section(DulcetStrings.offlineStorage) {
                storageSizes
            }
            Section(DulcetStrings.offlineCacheSection) {
                cacheSizePicker
                clearCacheAction
            }
        }
    }

    @ViewBuilder private var downloadAtmosToggle: some View {
        #if !os(tvOS)
        Toggle(DulcetStrings.downloadAtmos, isOn: Binding(
            get: { storage.downloadAtmos }, set: { store.setDownloadAtmos($0) }
        ))
        .accessibilityIdentifier("dulcet.offline.downloadAtmos")
        #endif
    }

    private var automaticDownloadsToggle: some View {
        Toggle(DulcetStrings.offlineAutomaticDownloads, isOn: Binding(
            get: { storage.automaticDownloadsEnabled },
            set: { on in
                // Off takes what came by itself off this device, so it says how much first.
                if on || storage.automaticOnlyCount == 0 { store.setAutomaticDownloadsEnabled(on) } else { confirmsAutomaticOff = true }
            }
        ))
        .accessibilityIdentifier("dulcet.offline.automaticDownloads")
        .alert(DulcetStrings.automaticDownloadsOffTitle, isPresented: $confirmsAutomaticOff) {
            Button(DulcetStrings.turnOff, role: .destructive) { store.setAutomaticDownloadsEnabled(false) }
            Button(DulcetStrings.cancel, role: .cancel) {}
        } message: {
            Text(DulcetStrings.automaticDownloadsOffBody(songs: storage.automaticOnlyCount, size: bytes(storage.automaticOnlyBytes)))
        }
    }

#if !os(macOS)
    private var automaticDownloadsOnCellularToggle: some View {
        Toggle(DulcetStrings.offlineAutomaticDownloadsOnCellular, isOn: Binding(
            get: { storage.automaticDownloadsOnCellular },
            set: { store.setAutomaticDownloadsOnCellular($0) }
        )).accessibilityIdentifier("dulcet.offline.automaticDownloadsOnCellular")
    }
#endif

    @ViewBuilder
    private var automaticProgress: some View {
        if storage.automaticDownloadsEnabled {
            Text(storage.waitingForWiFiAutomaticCount > 0
                 ? DulcetStrings.offlineDownloadWaitingForWiFi(
                    completed: storage.completedAutomaticCount,
                    waiting: storage.waitingForWiFiAutomaticCount
                 )
                 : DulcetStrings.offlineDownloadProgress(
                    completed: storage.completedAutomaticCount,
                    remaining: storage.reachedLimit ? 0 : storage.queuedAutomaticCount
                 ))
                .accessibilityIdentifier("dulcet.offline.progress")
        }
    }

    @ViewBuilder
    private var storageSizes: some View {
        if storage.lacksSpace { DulcetNotEnoughSpaceLine() }
        LabeledContent(DulcetStrings.offlineDownloads, value: bytes(storage.downloadBytes))
        LabeledContent(DulcetStrings.offlineStreamingCache, value: bytes(storage.cacheBytes))
        LabeledContent(DulcetStrings.offlineArtworkCache, value: bytes(storage.artworkBytes))
    }

    private var cacheSizePicker: some View {
        Picker(DulcetStrings.offlineCacheSize, selection: Binding(get: { storage.cacheBudgetBytes },
                                                set: { store.setStreamingCacheBudgetBytes($0) })) {
            Text(DulcetStrings.offlineCacheOff).tag(Int64(0))
            Text(DulcetStrings.offlineCache256MB).tag(Int64(256 * 1_024 * 1_024))
            Text(DulcetStrings.offlineCache512MB).tag(Int64(512 * 1_024 * 1_024))
            Text(DulcetStrings.offlineCache1GB).tag(Int64(1_024 * 1_024 * 1_024))
            Text(DulcetStrings.offlineCache2GB).tag(Int64(2 * 1_024 * 1_024 * 1_024))
        }.pickerStyle(.menu).accessibilityIdentifier("dulcet.offline.cacheSize")
    }

    /// A Mac form carries an ordinary push button at the row's trailing edge; a phone, tablet or
    /// TV form carries a destructive row. Both confirm, naming the cache and the space it frees.
    @ViewBuilder
    private var clearCacheAction: some View {
#if os(macOS)
        HStack {
            Spacer()
            Button(DulcetStrings.offlineClearCache) { confirmsClearCache = true }
                .disabled(storage.cacheBytes == 0)
                .accessibilityIdentifier("dulcet.offline.clearCache")
        }
        .modifier(clearCacheConfirmation)
#else
        Button(role: .destructive) { confirmsClearCache = true } label: {
            Text(DulcetStrings.offlineClearCache)
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
        }
        .disabled(storage.cacheBytes == 0)
        .accessibilityIdentifier("dulcet.offline.clearCache")
        .modifier(clearCacheConfirmation)
#endif
    }

    private var clearCacheConfirmation: DulcetClearCacheConfirmation {
        DulcetClearCacheConfirmation(
            isPresented: $confirmsClearCache,
            message: storage.cacheBytes > 0
                ? DulcetStrings.clearCacheBody(size: bytes(storage.cacheBytes))
                : DulcetStrings.clearCacheBody,
            clear: { store.clearStreamingCache() }
        )
    }

    private func bytes(_ value: Int64) -> String { Self.sizeText(value) }

    /// A size in digits at every value: "0 KB" sits beside the screen's other figures, where the
    /// formatter's default says "Zero KB".
    nonisolated static func sizeText(_ value: Int64) -> String {
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        formatter.allowsNonnumericFormatting = false
        return formatter.string(fromByteCount: value)
    }
}

private final class ProgressiveCacheWindow: @unchecked Sendable {
    private let lock = NSLock()
    private var bytes = Data()
    var data: Data { lock.lock(); defer { lock.unlock() }; return bytes }
    func append(_ data: Data) { lock.lock(); bytes.append(data); lock.unlock() }
}

private struct DulcetClearCacheConfirmation: ViewModifier {
    @Binding var isPresented: Bool
    let message: String
    let clear: () -> Void

    func body(content: Content) -> some View {
        content.confirmationDialog(DulcetStrings.clearCacheTitle, isPresented: $isPresented, titleVisibility: .visible) {
            Button(DulcetStrings.offlineClearCache, role: .destructive, action: clear)
            Button(DulcetStrings.cancel, role: .cancel) {}.dulcetDefaultActionShortcut()
        } message: { Text(message) }
    }
}
