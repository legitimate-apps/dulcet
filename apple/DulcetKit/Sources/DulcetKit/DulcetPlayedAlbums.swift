import Foundation

/// The albums played here that the server's Recently Played may not say yet, newest first. The app
/// knows them itself, so Home shows them without asking.
///
/// They lead the server's list until the server names them in the same places. From then on its
/// order stands alone, so music played on another device moves up again.
struct DulcetPlayedAlbums: Equatable, Sendable {
    /// The server counts a song from half its length, or from this long.
    static let counts: Duration = .seconds(240)

    private struct Play: Equatable, Sendable {
        let album: DulcetReaderItem
        var song: DulcetProviderItemID
        /// Whether a song of it was heard for long enough to count as played.
        var counted: Bool
    }
    private var plays: [Play] = []

    var albums: [DulcetReaderItem] { plays.map(\.album) }

    /// `song` of `album` is playing. Returns whether the order changed.
    mutating func heard(_ song: DulcetProviderItemID, of album: DulcetProviderItemID, at elapsed: Duration, length: Duration?,
                        item: () -> DulcetReaderItem?) -> Bool {
        let counts = elapsed >= min(Self.counts, length.map { $0 / 2 } ?? Self.counts)
        if let first = plays.first, first.album.id == album {
            plays[0].song = song
            if counts { plays[0].counted = true }
            return false
        }
        let known = plays.first { $0.album.id == album }
        guard let item = known?.album ?? item() else { return false }
        // One skipped before it counted never reaches the server's list, so it leaves this one.
        plays.removeAll { !$0.counted || $0.album.id == album }
        plays.insert(Play(album: item, song: song, counted: counts || known?.counted == true), at: 0)
        return true
    }

    /// The server's own answer: what it names in the same places needs no telling any more.
    mutating func answered(_ items: [DulcetReaderItem]) {
        let served = items.map(\.id), told = plays.map(\.album.id)
        if let first = told.indices.first(where: { served.starts(with: told[$0...]) }) { plays.removeSubrange(first...) }
    }

    func leading(_ items: [DulcetReaderItem]) -> [DulcetReaderItem] {
        guard !plays.isEmpty else { return items }
        let served = Dictionary(items.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let told = Set(plays.map(\.album.id))
        return plays.map { served[$0.album.id] ?? $0.album } + items.filter { !told.contains($0.id) }
    }
}

extension DulcetReaderItem {
    /// The album a song is from, as far as the song itself says.
    static func album(of track: DulcetTrack) -> DulcetReaderItem? {
        guard let album = track.albumID else { return nil }
        let artist = track.credits.first { $0.role == .artist }
        return DulcetReaderItem(kind: DulcetReaderItemKind.album.rawValue, providerInstanceID: album.providerInstanceID,
            rawID: album.rawID, title: track.albumTitle, artistName: track.artistNames.isEmpty ? nil : track.artistNames.joined(separator: ", "),
            artistRawID: artist?.id?.rawID, albumTitle: nil, albumRawID: nil, year: nil, genre: nil,
            durationMilliseconds: nil, songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil,
            sourceContainer: nil, artworkKey: track.artwork.remoteReference?.artworkKey, owner: nil, favourite: nil,
            rating: nil, playCount: nil, playability: nil, detailComplete: false, metadataMissing: false)
    }
}
