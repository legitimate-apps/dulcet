import Foundation

struct WatchAccount: Codable, Hashable {
    let provider: String
    // A new sign-in, even at the same address, cannot inherit a delayed transfer.
    var generation = UUID()
}

struct WatchSong: Codable, Hashable, Identifiable {
    let id: UUID
    let raw: String
    let title: String
    let artist: String
    var heart: Bool
}

struct WatchList: Codable, Equatable, Identifiable {
    var id = UUID()
    let account: WatchAccount
    enum Kind: String, Codable { case album, playlist, favorites }
    let kind: Kind
    let raw: String
    var title: String
    var songs: [WatchSong] = []
    var resolved = true

    func count(in files: [UUID: WatchFile]) -> Int {
        songs.lazy.filter { files[$0.id] != nil }.count
    }
}

struct WatchManifest: Codable, Equatable {
    var revision = UUID()
    var accounts: Set<WatchAccount> = []
    var originals = false
    var lists: [WatchList] = []

    var assets: [UUID] {
        var seen = Set<UUID>()
        return lists.flatMap { $0.songs.map(\.id) }.filter { seen.insert($0).inserted }
    }
}

struct WatchFile: Codable, Equatable {
    let id: UUID
    let bytes: Int64
    let suffix: String
    var name: String { id.uuidString + "." + suffix }
}

struct WatchReceipt: Codable {
    let revision: UUID
    // Same order as manifest.assets. Zero is missing.
    let sizes: [Int64]
}

struct WatchReport: Codable, Equatable {
    let account: WatchAccount
    let source: UUID
    let sequence: Int64
    let raw: String
    let began: Int64
    let heard: Int64
    let duration: Int64
    let heart: Bool?
}

struct WatchQueue: Codable {
    let listID: UUID
    let account: WatchAccount
    var songs: [WatchSong]
    var index: Int
    var position = 0.0
    var began: Int64 = 0
    var heard = 0.0
    var duration = 0.0
    var current: WatchSong { songs[index] }
}

struct WatchLibrary: Codable {
    var manifest = WatchManifest()
    var complete: [UUID: WatchList] = [:]
    var files: [UUID: WatchFile] = [:]
    var queue: WatchQueue?
    var pending: [WatchReport] = []
    private var sources: [WatchAccount: UUID] = [:]
    private var sequences: [WatchAccount: Int64] = [:]

    var receipt: WatchReceipt {
        .init(revision: manifest.revision, sizes: manifest.assets.map { files[$0]?.bytes ?? 0 })
    }

    func playable(_ list: WatchList) -> [WatchSong] {
        let available = complete[list.id]?.songs ?? list.songs.filter { files[$0.id] != nil }
        let taps = pending.filter { $0.account == list.account && $0.heart != nil }
        guard !taps.isEmpty else { return available }
        return available.map { song in
            var copy = song
            if let value = taps.last(where: { $0.raw == song.raw })?.heart { copy.heart = value }
            return copy
        }
    }

    mutating func report(_ account: WatchAccount, _ raw: String, began: Int64,
                         heard: Int64 = 0, duration: Int64 = 0, heart: Bool? = nil) {
        guard manifest.accounts.contains(account) else { return }
        let source = sources[account] ?? UUID()
        sources[account] = source
        sequences[account, default: 0] += 1
        pending.append(.init(account: account, source: source, sequence: sequences[account]!,
                             raw: raw, began: began, heard: heard, duration: duration, heart: heart))
    }

    mutating func replace(with next: WatchManifest) {
        manifest = next
        if let queue, !next.accounts.contains(queue.account) { self.queue = nil }
        pending.removeAll { !next.accounts.contains($0.account) }
        sources = sources.filter { next.accounts.contains($0.key) }
        sequences = sequences.filter { next.accounts.contains($0.key) }
        reconcile()
    }

    // Run after installation and queue changes. The caller commits JSON before unlinking orphans.
    mutating func reconcile() {
        var keep = Set(manifest.assets)
        complete = complete.filter { id, list in
            manifest.lists.contains { $0.id == id && $0.account == list.account }
                && list.count(in: files) == list.songs.count
        }
        for list in manifest.lists {
            if list.resolved && list.count(in: files) == list.songs.count { complete[list.id] = list }
            if let old = complete[list.id] { keep.formUnion(old.songs.map(\.id)) }
        }
        if let queue { keep.formUnion(queue.songs.map(\.id)) }
        files = files.filter { keep.contains($0.key) }
    }
}

enum WatchWire {
    static let manifest = "library1"
    static let receipt = "files1"
    static let reports = "reports1"
    static let ack = "accepted1"
    static let file = "song1"
    static let cover = "cover1"
    static let refresh = "refresh1"

    static func pack<T: Encodable>(_ value: T) throws -> Data {
        let data = try JSONEncoder().encode(value)
        return try (data as NSData).compressed(using: .lzfse) as Data
    }

    static func unpack<T: Decodable>(_ type: T.Type, _ data: Data?) -> T? {
        guard let data, let bytes = try? (data as NSData).decompressed(using: .lzfse) else { return nil }
        return try? JSONDecoder().decode(type, from: bytes as Data)
    }
}
