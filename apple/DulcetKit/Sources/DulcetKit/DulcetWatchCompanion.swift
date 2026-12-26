#if os(iOS)
import Observation
import UIKit
import WatchConnectivity

extension DulcetPresentationStore {
    public func connectWatch(downloads: any DulcetWatchDownloads, artwork: any DulcetStoredArtworkReading,
                             drain: @escaping () -> Void) {
        guard UIDevice.current.userInterfaceIdiom == .phone, WCSession.isSupported() else { return }
        watch = DulcetWatchCompanion(store: self, downloads: downloads, artwork: artwork, drain: drain)
    }
}

@MainActor @Observable
final class DulcetWatchCompanion: NSObject, WCSessionDelegate {
    private static let key = "watch.manifest.v1"
    private weak var store: DulcetPresentationStore?
    private let downloads: any DulcetWatchDownloads
    private let artwork: any DulcetStoredArtworkReading
    private let drain: () -> Void
    private let session = WCSession.default
    private(set) var installed = false
    private(set) var manifest: WatchManifest
    private(set) var sizes: [UUID: Int64] = [:]
    private var subscriptions: [UUID: any DulcetLibraryWindowSubscribing] = [:]
    private var tracks: [UUID: DulcetTrack] = [:]
    private var requested = Set<UUID>()
    private var sent = Set<UUID>()
    private var acknowledged: UUID?
    private var preparing = false
    private var scheduled = false
    private var inbox: [UUID: [WatchReport]] = [:]
    private var processing = false
    var failed = false

    init(store: DulcetPresentationStore, downloads: any DulcetWatchDownloads,
         artwork: any DulcetStoredArtworkReading, drain: @escaping () -> Void) {
        manifest = WatchWire.unpack(WatchManifest.self, UserDefaults.standard.data(forKey: Self.key)) ?? WatchManifest()
        self.store = store
        self.downloads = downloads
        self.artwork = artwork
        self.drain = drain
        super.init()
        session.delegate = self
        session.activate()
        observeReader()
    }

    private func observeReader() {
        withObservationTracking {
            _ = store?.librarySession?.readerGeneration
            _ = store?.librarySession?.mode
        } onChange: { [weak self] in
            Task { @MainActor in
                self?.observeReader()
                self?.subscribe()
                self?.receiveReports()
            }
        }
    }

    func choose(_ kind: WatchList.Kind, raw: String, title: String) {
        guard let provider = store?.librarySession?.account?.providerInstanceID else { return }
        let account = manifest.accounts.first { $0.provider == provider } ?? WatchAccount(provider: provider)
        manifest.accounts.insert(account)
        if !manifest.lists.contains(where: { $0.account == account && $0.kind == kind && $0.raw == raw }) {
            manifest.lists.append(WatchList(account: account, kind: kind, raw: raw, title: title, resolved: false))
            changed()
        }
        subscribe()
    }

    func remove(_ id: UUID) {
        manifest.lists.removeAll { $0.id == id }
        subscriptions.removeValue(forKey: id)?.close()
        changed()
    }

    func signOut(_ provider: String) {
        guard manifest.accounts.contains(where: { $0.provider == provider }) else { return }
        manifest.accounts = manifest.accounts.filter { $0.provider != provider }
        manifest.lists.removeAll { $0.account.provider == provider }
        inbox = inbox.filter { $0.value.first?.account.provider != provider }
        changed()
        subscribe()
    }

    func setOriginals(_ enabled: Bool) {
        manifest.originals = enabled
        let ids = Dictionary(uniqueKeysWithValues: manifest.assets.map { ($0, UUID()) })
        for i in manifest.lists.indices {
            manifest.lists[i].songs = manifest.lists[i].songs.map { song in
                WatchSong(id: ids[song.id]!, raw: song.raw, title: song.title, artist: song.artist, heart: song.heart)
            }
        }
        changed()
        subscribe()
    }

    private func subscribe() {
        subscriptions.values.forEach { $0.close() }
        subscriptions.removeAll()
        guard installed, let library = store?.librarySession, let reader = library.reader else { return }
        let generation = library.readerGeneration
        for list in manifest.lists where list.account.provider == library.account?.providerInstanceID {
            let query: DulcetLibraryQuery = switch list.kind {
            case .album: .album(rawID: list.raw)
            case .playlist: .playlist(rawID: library.playlists?.resolvedID(list.raw) ?? list.raw)
            case .favorites: .favourites
            }
            // Like a car display, this subscription must refresh with the phone locked.
            subscriptions[list.id] = reader.subscribeWindow(query, forCar: true) { [weak self, weak library] window in
                guard generation == library?.readerGeneration else { return }
                self?.update(list.id, from: window)
            }
        }
    }

    private func update(_ id: UUID, from window: DulcetLibraryWindow) {
        guard let index = manifest.lists.firstIndex(where: { $0.id == id }),
              !window.items.contains(where: { $0.kind == .track && $0.metadataMissing }),
              window.itemsState == .present, window.leadingOffset == 0, window.itemsUnavailable == nil,
              window.coverage != .unverifiedChanging, window.coverage != .unverifiedScanning else { return }
        if window.coverage == .open || (window.total ?? 0) > window.items.count {
            subscriptions[id]?.loadMore()
            return
        }
        var list = manifest.lists[index]
        var ids: [String: UUID] = [:]
        for other in manifest.lists where other.account == list.account {
            for song in other.songs { ids[song.raw] = song.id }
        }
        let songs = window.items.compactMap(\.downloadableTrack).filter {
            $0.streamed == nil && $0.id.providerInstanceID == list.account.provider
        }
        let next = songs.map { track in
            let raw = track.id.rawID
            let asset = ids[raw] ?? UUID()
            ids[raw] = asset
            tracks[asset] = track
            return WatchSong(id: asset, raw: raw, title: track.title,
                             artist: track.artistNames.joined(separator: ", "), heart: track.isFavorite)
        }
        // A cold cache can supply transfer inputs but cannot evict yesterday's live collection.
        if window.freshness == .live || list.songs.isEmpty {
            list.resolved = true
            list.songs = next
            if let title = window.header?.displayTitle { list.title = title }
            if list != manifest.lists[index] {
                manifest.lists[index] = list
                changed()
            }
        }
        schedule()
    }

    private func changed() {
        manifest.revision = UUID()
        acknowledged = nil
        let keep = Set(manifest.assets)
        tracks = tracks.filter { keep.contains($0.key) }
        sizes = sizes.filter { keep.contains($0.key) }
        requested.formIntersection(keep)
        sent.formIntersection(keep)
        if installed {
            for transfer in session.outstandingFileTransfers {
                if let file = WatchWire.unpack(WatchFile.self, transfer.file.metadata?[WatchWire.file] as? Data),
                   !keep.contains(file.id) { transfer.cancel() }
            }
        }
        publish()
    }

    private func publish() {
        do {
            let data = try WatchWire.pack(manifest)
            UserDefaults.standard.set(data, forKey: Self.key)
            if installed { try session.updateApplicationContext([WatchWire.manifest: data]) }
        } catch { failed = true }
    }

    private func received(_ data: Data?) {
        guard let receipt = WatchWire.unpack(WatchReceipt.self, data), receipt.revision == manifest.revision,
              receipt.sizes.count == manifest.assets.count else { return }
        acknowledged = receipt.revision
        sizes = Dictionary(uniqueKeysWithValues: zip(manifest.assets, receipt.sizes).filter { $0.1 > 0 })
        schedule()
    }

    func retry() {
        failed = false
        sent.removeAll()
        requested.removeAll()
        wake()
        publish()
        subscribe()
        schedule()
    }

    private func wake() {
        guard !manifest.accounts.isEmpty else { return }
        store?.wakeForWatch()
    }

    func schedule() {
        guard installed, !scheduled, !manifest.lists.isEmpty else { return }
        scheduled = true
        Task {
            try? await Task.sleep(for: .milliseconds(300))
            scheduled = false
            await withBackgroundTime("Watch transfer") { await self.prepare() }
        }
    }

    private func prepare() async {
        guard !preparing, installed, let store, let provider = store.librarySession?.account?.providerInstanceID else { return }
        preparing = true
        defer { preparing = false }
        let outstanding = Set(session.outstandingFileTransfers.compactMap {
            WatchWire.unpack(WatchFile.self, $0.file.metadata?[WatchWire.file] as? Data)?.id
        })
        for id in manifest.assets where sizes[id] == nil && !sent.contains(id) && !outstanding.contains(id) {
            guard !Task.isCancelled else { return }
            guard let track = tracks[id], track.id.providerInstanceID == provider else { continue }
            guard let download = downloads.watchDownload(track.id) else {
                if store.downloadsEnabled, requested.insert(id).inserted {
                    switch store.downloadState(for: track) {
                    case .queued, .downloading, .waitingForWiFi: break
                    default: store.requestDownload(track)
                    }
                }
                continue
            }
            guard acknowledged == manifest.revision, session.outstandingFileTransfers.count < 8 else { continue }
            do {
                let transfer = try await WatchTransfer.prepare(download, id: id, originals: manifest.originals)
                var metadata = [WatchWire.file: try WatchWire.pack(transfer.file)]
                metadata[WatchWire.cover] = await cover(track)
                guard !Task.isCancelled, installed, acknowledged == manifest.revision, tracks[id] != nil, sizes[id] == nil else {
                    try? FileManager.default.removeItem(at: transfer.url)
                    continue
                }
                session.transferFile(transfer.url, metadata: metadata)
                sent.insert(id)
            } catch {
                failed = true
                sent.insert(id)
            }
        }
    }

    private func cover(_ track: DulcetTrack) async -> Data? {
        guard let ref = track.artwork.remoteReference else { return nil }
        var picture = store?.cachedArtwork(ref, sizeBucket: .pixels96).map { UIImage(cgImage: $0) }
        if picture == nil, let key = ref.artworkKey {
            let read = artwork.storedArtworkReader(serverID: ref.serverID)
            for size in DulcetArtworkSizeBucket.allCases {
                if let data = await read(.init(serverID: ref.serverID, artworkKey: key, sizeBucket: size)) {
                    picture = UIImage(data: data)
                    break
                }
            }
        }
        let edge = CGFloat(DulcetArtworkSizeBucket.pixels96.rawValue)
        return picture?.preparingThumbnail(of: CGSize(width: edge, height: edge))?.jpegData(compressionQuality: 0.75)
    }

    private func activate() {
        installed = session.activationState == .activated && session.isPaired && session.isWatchAppInstalled
        guard installed else { return }
        publish()
        received(session.receivedApplicationContext[WatchWire.receipt] as? Data)
        subscribe()
        wake()
        receiveReports()
    }

    nonisolated func session(_ session: WCSession, activationDidCompleteWith state: WCSessionActivationState,
                             error: (any Error)?) {
        Task { @MainActor in self.activate() }
    }

    nonisolated func sessionWatchStateDidChange(_ session: WCSession) {
        Task { @MainActor in self.activate() }
    }

    nonisolated func sessionDidBecomeInactive(_ session: WCSession) {
        Task { @MainActor in self.installed = false }
    }

    nonisolated func sessionDidDeactivate(_ session: WCSession) {
        Task { @MainActor in
            self.acknowledged = nil
            self.sent.removeAll()
            self.sizes.removeAll()
            self.session.activate()
        }
    }

    nonisolated func sessionReachabilityDidChange(_ session: WCSession) {
        if session.isReachable { Task { @MainActor in self.retry() } }
    }

    nonisolated func session(_ session: WCSession, didReceiveApplicationContext context: [String: Any]) {
        let data = context[WatchWire.receipt] as? Data
        Task { @MainActor in self.received(data) }
    }

    nonisolated func session(_ session: WCSession, didFinish fileTransfer: WCSessionFileTransfer, error: (any Error)?) {
        let file = fileTransfer.file
        try? FileManager.default.removeItem(at: file.fileURL)
        let failed = error != nil
        Task { @MainActor in
            if failed { self.failed = true }
            self.schedule()
        }
    }

    nonisolated func session(_ session: WCSession, didReceiveUserInfo info: [String: Any]) {
        let reports = WatchWire.unpack([WatchReport].self, info[WatchWire.reports] as? Data)
        let refresh = info[WatchWire.refresh] != nil
        Task { @MainActor in
            if refresh { self.retry() }
            guard let reports, let first = reports.first, self.manifest.accounts.contains(first.account) else { return }
            self.inbox[first.source] = reports
            self.wake()
            self.receiveReports()
        }
    }

    private func withBackgroundTime(_ name: String, work: @escaping @MainActor () async -> Void) async {
        let task = Task { await work() }
        let background = UIApplication.shared.beginBackgroundTask(withName: name) { task.cancel() }
        await task.value
        if background != .invalid { UIApplication.shared.endBackgroundTask(background) }
    }

    private func receiveReports() {
        guard !processing, !inbox.isEmpty, let library = store?.librarySession, let reader = library.reader as? any DulcetWatchReporting,
              let provider = library.account?.providerInstanceID else { return }
        processing = true
        Task {
            defer { processing = false }
            await withBackgroundTime("Watch history") { [self] in
                for (source, batch) in inbox where batch.first?.account.provider == provider {
                    for report in batch {
                        guard !Task.isCancelled, manifest.accounts.contains(report.account), report.account.provider == provider,
                              await reader.acceptWatchReport(provider: provider, raw: report.raw, source: report.source.uuidString,
                                  sequence: report.sequence, began: report.began, heard: report.heard, duration: report.duration,
                                  heart: report.heart.map { $0 ? 1 : 0 } ?? -1) else { return }
                    }
                    if let last = batch.last, let data = try? WatchWire.pack(last), installed {
                        session.transferUserInfo([WatchWire.ack: data])
                    }
                    if inbox[source] == batch { inbox[source] = nil }
                    drain()
                }
            }
        }
    }
}
#endif
