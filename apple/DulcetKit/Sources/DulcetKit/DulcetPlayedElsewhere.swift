import Foundation
#if os(iOS)
import MediaPlayer
#endif

/// Whom somebody plays in the music library on this device, as weights of artists. The counting stays
/// here; only the names and weights go to the person's own server, once Apple Music is connected.
struct DulcetPlayedElsewhere: Codable, Equatable, Sendable {
    struct Song: Sendable {
        let id: UInt64
        let artist: String
        let plays: Int
        let lastPlayed: Date?
        let added: Date
    }
    struct Heard: Codable, Equatable, Sendable {
        var plays: Int
        var weight: Double
        var at: Date
    }
    /// By the song's id in the library: how often it had been played when last looked at, and what that says today.
    var songs: [String: Heard] = [:]

    /// Half of what a play says is gone after this many days: people move on.
    private static let halfLife = 90.0
    /// What was last played longer ago than this says nothing of these days.
    private static let recent = 240.0

    /// Takes in how often each song has been played by now. The first time, a song counts by all its
    /// plays, less when it was added long ago: an old favourite keeps its count for years. From then
    /// on only new plays count. A song heard once speaks for nobody.
    mutating func look(at library: [Song], now: Date) {
        let isFirst = songs.isEmpty
        var next: [String: Heard] = [:]
        for song in library where song.plays > 0 {
            let key = String(song.id)
            func age(_ date: Date) -> Double { max(0, now.timeIntervalSince(date) / 86_400) }
            if let held = songs[key] {
                let new = max(0, song.plays - held.plays)
                next[key] = Heard(plays: song.plays, weight: held.weight * pow(0.5, age(held.at) / Self.halfLife) + (song.plays >= 2 && new > 0 ? Double(new).squareRoot() : 0), at: now)
            } else {
                var weight = 0.0
                if song.plays >= 2, let last = song.lastPlayed, age(last) <= Self.recent {
                    weight = Double(song.plays).squareRoot() * pow(0.5, age(last) / Self.halfLife) * (isFirst && age(song.added) > 730 ? 0.25 : 1)
                }
                next[key] = Heard(plays: song.plays, weight: weight, at: now)
            }
        }
        songs = next
    }

    /// The artists played most, with their weights.
    func artists(of library: [Song], most: Int = 60) -> [String: Double] {
        var sums: [String: Double] = [:]
        for song in library {
            guard let weight = songs[String(song.id)]?.weight, weight > 0.05, let first = Self.first(of: song.artist) else { continue }
            sums[first, default: 0] += weight
        }
        return Dictionary(uniqueKeysWithValues: sums.sorted { ($0.value, $1.key) > ($1.value, $0.key) }.prefix(most).map { ($0.key, ($0.value * 1000).rounded() / 1000) })
    }

    /// Without the guests of one song. Whether "A, B" is one act or two is for the server to find out.
    private static func first(of artist: String) -> String? {
        var name = artist
        for mark in [" feat. ", " ft. ", " (feat"] {
            if let range = name.range(of: mark, options: .caseInsensitive) { name = String(name[..<range.lowerBound]) }
        }
        name = name.trimmingCharacters(in: .whitespaces)
        return name.isEmpty || name.count > 200 ? nil : name
    }
}

@MainActor
enum DulcetMusicLibrary {
    /// Every song with a play count; nil without permission. Reads only.
    static func songs() async -> [DulcetPlayedElsewhere.Song]? {
#if os(iOS)
        guard MPMediaLibrary.authorizationStatus() == .authorized else { return nil }
        return await Task.detached(priority: .utility) {
            (MPMediaQuery.songs().items ?? []).compactMap { item in
                guard item.playCount > 0, let artist = item.artist, !artist.isEmpty else { return nil }
                return .init(id: item.persistentID, artist: artist, plays: item.playCount, lastPlayed: item.lastPlayedDate, added: item.dateAdded)
            }
        }.value
#else
        nil
#endif
    }
}
