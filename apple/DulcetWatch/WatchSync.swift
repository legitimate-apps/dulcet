import AVFoundation
import Combine
import WatchConnectivity

@MainActor
final class WatchSync: NSObject, ObservableObject, WCSessionDelegate {
    static let shared = WatchSync()
    let root = URL.applicationSupportDirectory.appending(path: "Downloads", directoryHint: .isDirectory)
    // The half-second player sample changes position without redrawing every cover.
    var library: WatchLibrary
    @Published var failed = false
    var stopPlayback: (() -> Void)?
    private let session = WCSession.default
    private var validating = 0
    private var json: URL { root.appending(path: "Library.json") }

    override init() {
        library = WatchLibrary()
        super.init()
        try? FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        var folder = root
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? folder.setResourceValues(values)
        if let data = try? Data(contentsOf: json) {
            do { library = try JSONDecoder().decode(WatchLibrary.self, from: data) }
            catch { failed = true }
        }
        library.files = library.files.filter { _, file in
            (try? root.appending(path: file.name).resourceValues(forKeys: [.fileSizeKey]).fileSize) == Int(exactly: file.bytes)
        }
        if let queue = library.queue, queue.songs.contains(where: { library.files[$0.id] == nil }) {
            library.queue = nil
        }
        library.reconcile()
        session.delegate = self
        session.activate()
    }

    func audio(_ id: UUID) -> URL? {
        library.files[id].map { root.appending(path: $0.name) }
    }

    func cover(_ id: UUID) -> URL { root.appending(path: id.uuidString + ".jpg") }

    @discardableResult
    func save(clean: Bool = false) -> Bool {
        do {
            if clean { library.reconcile() }
            objectWillChange.send()
            try JSONEncoder().encode(library).write(to: json, options: .atomic)
            if clean {
                let names = Set(library.files.values.flatMap { [$0.name, cover($0.id).lastPathComponent] })
                for url in (try? FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)) ?? []
                    where url.lastPathComponent != json.lastPathComponent && !names.contains(url.lastPathComponent) {
                    try? FileManager.default.removeItem(at: url)
                }
            }
            return true
        } catch {
            failed = true
            return false
        }
    }

    func refresh() {
        guard session.activationState == .activated else { return }
        failed = false
        session.transferUserInfo([WatchWire.refresh: true])
        publish()
    }

    private func publish() {
        guard session.activationState == .activated, let data = try? WatchWire.pack(library.receipt) else { return }
        do { try session.updateApplicationContext([WatchWire.receipt: data]) }
        catch { failed = true }
        sendReports()
    }

    func sendReports() {
        guard session.activationState == .activated else { return }
        for account in Set(library.pending.map(\.account)) {
            let batch = Array(library.pending.lazy.filter { $0.account == account }.prefix(32))
            guard let data = try? WatchWire.pack(batch),
                  !session.outstandingUserInfoTransfers.contains(where: {
                      WatchWire.unpack([WatchReport].self, $0.userInfo[WatchWire.reports] as? Data)?.first?.source == batch.first?.source
                  })
            else { continue }
            session.transferUserInfo([WatchWire.reports: data])
        }
    }

    private func apply(_ data: Data?) {
        guard let next = WatchWire.unpack(WatchManifest.self, data) else { return }
        if let queue = library.queue, !next.accounts.contains(queue.account) { stopPlayback?() }
        for transfer in session.outstandingUserInfoTransfers {
            if let report = WatchWire.unpack([WatchReport].self, transfer.userInfo[WatchWire.reports] as? Data)?.first,
               !next.accounts.contains(report.account) { transfer.cancel() }
        }
        library.replace(with: next)
        if save(clean: true) { publish() }
    }

    private func receive(_ url: URL, file: WatchFile, artwork: Data?) async {
        defer { try? FileManager.default.removeItem(at: url) }
        guard library.manifest.assets.contains(file.id), library.files[file.id] == nil else { publish(); return }
        validating += 1
        defer { validating -= 1 }
        do {
            guard file.bytes > 0, try url.resourceValues(forKeys: [.fileSizeKey]).fileSize == Int(exactly: file.bytes),
                  try await AVURLAsset(url: url).load(.isPlayable) else { throw CocoaError(.fileReadCorruptFile) }
            let audio = try AVAudioFile(forReading: url)
            guard audio.length > 0, audio.processingFormat.channelCount <= 2 else { throw CocoaError(.fileReadCorruptFile) }
            audio.close()
            guard library.manifest.assets.contains(file.id), library.files[file.id] == nil else { return }
            let destination = root.appending(path: file.name)
            if FileManager.default.fileExists(atPath: destination.path) {
                _ = try FileManager.default.replaceItemAt(destination, withItemAt: url)
            } else {
                try FileManager.default.moveItem(at: url, to: destination)
            }
            if let artwork { try? artwork.write(to: cover(file.id), options: .atomic) }
            let previous = library
            library.files[file.id] = file
            guard save(clean: true) else {
                library = previous
                try? FileManager.default.removeItem(at: destination)
                try? FileManager.default.removeItem(at: cover(file.id))
                return
            }
            publish()
        } catch { failed = true }
    }

    func finishBackgroundDelivery() async {
        while session.activationState != .activated || session.hasContentPending || validating > 0 {
            do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
        }
    }

    nonisolated func session(_ session: WCSession, activationDidCompleteWith state: WCSessionActivationState,
                             error: (any Error)?) {
        Task { @MainActor in
            self.apply(self.session.receivedApplicationContext[WatchWire.manifest] as? Data)
            if self.session.receivedApplicationContext.isEmpty { self.refresh() }
            else { self.publish() }
        }
    }

    nonisolated func session(_ session: WCSession, didReceiveApplicationContext context: [String: Any]) {
        let data = context[WatchWire.manifest] as? Data
        Task { @MainActor in self.apply(data) }
    }

    nonisolated func session(_ session: WCSession, didReceiveUserInfo info: [String: Any]) {
        guard let ack = WatchWire.unpack(WatchReport.self, info[WatchWire.ack] as? Data) else { return }
        Task { @MainActor in
            self.library.pending.removeAll { $0.source == ack.source && $0.sequence <= ack.sequence }
            if self.save() { self.sendReports() }
        }
    }

    nonisolated func session(_ session: WCSession, didReceive file: WCSessionFile) {
        guard let song = WatchWire.unpack(WatchFile.self, file.metadata?[WatchWire.file] as? Data),
              ["mp3", "m4a", "flac", "aac", "wav", "aiff", "caf"].contains(song.suffix) else { return }
        let url = URL.temporaryDirectory.appending(path: UUID().uuidString + "." + song.suffix)
        let artwork = file.metadata?[WatchWire.cover] as? Data
        // WCSession deletes the incoming URL as soon as this delegate returns.
        do { try FileManager.default.moveItem(at: file.fileURL, to: url) }
        catch { Task { @MainActor in self.failed = true }; return }
        Task { @MainActor in await self.receive(url, file: song, artwork: artwork) }
    }
}
