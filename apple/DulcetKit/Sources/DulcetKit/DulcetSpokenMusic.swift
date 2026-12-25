import Foundation

/// Music somebody asked for out loud, as Siri writes it down: "Johnny Cash", "Hurt by Johnny Cash",
/// "my road trip playlist".
public struct DulcetSpokenRequest: Sendable, Hashable {
    public enum Kind: String, Sendable, Hashable { case song, album, artist, playlist, genre }

    public var name: String
    public var artist: String?
    public var kind: Kind?

    public init(name: String, artist: String? = nil, kind: Kind? = nil) {
        self.name = name
        self.artist = artist
        self.kind = kind
    }
}

/// What the words ask for.
public enum DulcetSpokenWish: Sendable, Equatable {
    /// "Play some music": go on with what was playing, or else shuffle the library.
    case anything
    case library
    case favourites
    /// "More like this".
    case similar
    /// The ways the words can be read, the likeliest first: "Black Album" may be named that, or be the album "Black".
    case music([DulcetSpokenRequest])

    public init(_ words: String) {
        let text = words.trimmingCharacters(in: .whitespacesAndNewlines.union(.punctuationCharacters))
        var plain = DulcetSpokenMatching.plain(text)
        for start in ["play ", "shuffle ", "listen to "] where plain.hasPrefix(start) { plain.removeFirst(start.count) }
        switch plain {
        case "", "music", "some music", "something", "anything", "dulcet", "a song", "some songs", "songs": self = .anything
        case "my music", "my library", "my songs", "all my music", "all my songs", "everything": self = .library
        case "favorites", "favourites", "my favorites", "my favourites", "favorite songs", "favourite songs", "my favorite songs",
             "my favourite songs", "my favorite music", "my favourite music", "songs i like", "songs i love", "music i like",
             "music i love", "my liked songs", "liked songs": self = .favourites
        case "more like this", "something like this", "music like this", "more music like this", "more songs like this", "songs like this",
             "similar music", "similar songs", "something similar": self = .similar
        default: self = .music(Self.readings(of: text))
        }
    }

    private static func readings(of text: String) -> [DulcetSpokenRequest] {
        typealias Kind = DulcetSpokenRequest.Kind
        var found: [DulcetSpokenRequest] = [.init(name: text)]
        func part(_ pattern: String, of text: String) -> [String]? {
            guard let regex = try? NSRegularExpression(pattern: "^\(pattern)$", options: .caseInsensitive),
                  let match = regex.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) else { return nil }
            return (1..<match.numberOfRanges).compactMap { Range(match.range(at: $0), in: text).map { String(text[$0]) } }
        }
        func add(_ name: String, artist: String? = nil, kind: Kind? = nil) {
            let request = DulcetSpokenRequest(name: name, artist: artist, kind: kind)
            if !name.isEmpty, !found.contains(request) { found.append(request) }
        }
        let text = part("(?:play |shuffle |listen to )(.+)", of: text)?.first ?? text
        add(text)
        // Whose music, and nothing about which.
        if let artist = part("(?:some |the |all )?(?:music|songs?|tracks?|something|anything|everything|hits|stuff) (?:by|from|of) (.+)", of: text)?.first {
            add(artist, kind: .artist)
        }
        /// "the album X", "my X playlist", "X".
        func named(_ text: String, artist: String?) {
            let kinds: [(String, Kind)] = [("album|record|ep", .album), ("song|track", .song), ("playlist|mix", .playlist), ("artist|band|group|singer", .artist)]
            for (words, kind) in kinds {
                if let name = part("(?:(?:the|my|an?|some) )?(?:\(words)) (?:called |named )?(.+)", of: text)?.first { add(name, artist: artist, kind: kind) }
                if let name = part("(?:(?:the|my|some) )?(.+?) (?:\(words))", of: text)?.first { add(name, artist: artist, kind: kind) }
            }
            if let name = part("(?:some |my |the )(.+)", of: text)?.first { add(name, artist: artist) }
            if let name = part("(?:some )?(.+?) (?:music|songs)", of: text)?.first {
                add(name, kind: .artist)
                add(name, kind: .genre)
            }
            add(text, artist: artist)
        }
        if let parts = part("(.+) (?:by|from) (.+)", of: text), parts.count == 2 { named(parts[0], artist: parts[1]) }
        named(text, artist: nil)
        return found
    }
}

/// The one thing that will be played.
public struct DulcetSpokenMatch: Sendable, Hashable {
    public let kind: DulcetSpokenRequest.Kind
    public let id: DulcetProviderItemID
    public let title: String
    public let artist: String?
    public let album: String?
    /// Songs only.
    let track: DulcetTrack?
    /// In My Library, or for a playlist the person's own.
    let isOwn: Bool

    init(kind: DulcetSpokenRequest.Kind, id: DulcetProviderItemID, title: String, artist: String? = nil, album: String? = nil,
         track: DulcetTrack? = nil, isOwn: Bool = false) {
        self.kind = kind; self.id = id; self.title = title; self.artist = artist; self.album = album
        self.track = track; self.isOwn = isOwn
    }

    init?(_ item: DulcetReaderItem, isOwn: Bool) {
        guard !item.isUnavailableOffline else { return nil }
        let kind: DulcetSpokenRequest.Kind
        switch item.kind {
        case .album: kind = .album
        case .artist: kind = .artist
        case .playlist: kind = .playlist
        case .genre: kind = .genre
        case .track: kind = .song
        case .playlistFolder: return nil
        }
        let track = item.kind == .track ? item.playableTrack : nil
        if kind == .song, track == nil { return nil }
        self.init(kind: kind, id: item.id, title: item.displayTitle, artist: item.artistName, album: item.albumTitle,
                  track: track, isOwn: kind == .playlist ? item.standing.isOwn : isOwn)
    }

    init?(_ row: DulcetReaderSearchRow) {
        // Found only in the words of a song.
        guard !row.isUnavailableOffline, row.result.lyricLine == nil else { return nil }
        let kind: DulcetSpokenRequest.Kind = switch row.result.kind { case .album: .album; case .artist: .artist; case .track: .song }
        let track = kind == .song ? row.result.playableTrack : nil
        if kind == .song, track == nil { return nil }
        let names = row.result.credits.map(\.name)
        self.init(kind: kind, id: row.id, title: row.result.title, artist: names.isEmpty ? nil : names.joined(separator: ", "),
                  album: row.result.albumTitle, track: track)
    }
}

/// How near a name is to what was heard. Siri writes what it hears, not what the library calls it.
enum DulcetSpokenMatching {
    /// Below this a name is another name.
    static let accepted = 0.72
    /// From here on nothing better is looked for.
    static let certain = 0.95

    static func plain(_ text: String) -> String {
        let folded = DulcetListenMatch.withoutNotes(text).folding(options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive], locale: nil)
        let words = folded.replacingOccurrences(of: "&", with: " and ")
            .replacingOccurrences(of: "['’`.]", with: "", options: .regularExpression)
            .components(separatedBy: CharacterSet.alphanumerics.inverted).filter { !$0.isEmpty }.map { spelled[$0] ?? $0 }
        return words.isEmpty ? folded.trimmingCharacters(in: .whitespaces) : words.joined(separator: " ")
    }

    /// Siri writes some numbers as words and some as digits.
    private static let spelled: [String: String] = {
        let formatter = NumberFormatter()
        formatter.locale = Locale(identifier: "en_US")
        formatter.numberStyle = .spellOut
        return Dictionary(uniqueKeysWithValues: (0...100).compactMap { number in
            formatter.string(from: number as NSNumber).map { (String(number), $0.replacingOccurrences(of: "-", with: " ")) }
        })
    }()

    /// 1 for the same name, 0 for one that has nothing to do with it. Both are `plain`.
    static func closeness(_ heard: String, _ name: String) -> Double {
        if heard == name { return 1 }
        guard !heard.isEmpty, !name.isEmpty else { return 0 }
        let a = Array(withoutThe(heard).filter { $0 != " " }), b = Array(withoutThe(name).filter { $0 != " " })
        if a == b { return 0.99 }
        let short = Double(min(a.count, b.count)), long = Double(max(a.count, b.count))
        guard short > 0 else { return 0 }
        var best = 0.0
        // "Thriller" for "Thriller 25", and the other way about.
        if short >= 3 {
            if starts(name, with: heard) || starts(heard, with: name) { best = 0.75 + 0.2 * short / long }
            else if holds(name, heard) || holds(heard, name) { best = 0.62 + 0.2 * short / long }
        }
        guard short / long >= 0.6 else { return best }
        let written = 1 - Double(distance(a, b)) / long
        best = max(best, written)
        // "Sade" and "Shaday" differ on paper more than in the ear.
        if written >= 0.4 {
            let x = sounds(a), y = sounds(b)
            if x.count >= 3, x == y { best = max(best, 0.86) }
        }
        return best
    }

    private static func withoutThe(_ text: String) -> String { text.hasPrefix("the ") ? String(text.dropFirst(4)) : text }
    private static func starts(_ text: String, with start: String) -> Bool { text.hasPrefix(start + " ") }
    private static func holds(_ text: String, _ part: String) -> Bool { " \(text) ".contains(" \(part) ") }

    private static func distance(_ a: [Character], _ b: [Character]) -> Int {
        var row = Array(0...b.count)
        for i in a.indices {
            var corner = row[0]
            row[0] = i + 1
            for j in b.indices {
                let kept = corner + (a[i] == b[j] ? 0 : 1)
                corner = row[j + 1]
                row[j + 1] = min(kept, row[j] + 1, corner + 1)
            }
        }
        return row[b.count]
    }

    /// The consonants as they sound, each run of the same once.
    private static func sounds(_ letters: [Character]) -> String {
        var text = String(letters)
        for (written, heard) in [("ph", "f"), ("ck", "k"), ("qu", "k"), ("x", "ks"), ("sch", "s"), ("sh", "s"), ("ce", "s"), ("ci", "s"), ("c", "k"), ("z", "s"),
                                 ("gh", ""), ("wr", "r"), ("kn", "n"), ("d", "t"), ("v", "f"), ("b", "p")] {
            text = text.replacingOccurrences(of: written, with: heard)
        }
        var result = ""
        for (index, letter) in text.enumerated() where result.last != letter {
            if index == 0 || !"aeiouyhw".contains(letter) { result.append(letter) }
        }
        return result
    }

    /// Of names equally near: an artist, then one's own playlist, a song, an album, somebody else's playlist.
    private static func preference(_ match: DulcetSpokenMatch) -> Double {
        let kind = switch match.kind {
        case .artist: 0.012
        case .playlist: match.isOwn ? 0.010 : 0
        case .song: 0.006
        case .album: 0.004
        case .genre: 0.002
        }
        return kind + (match.isOwn ? 0.03 : 0)
    }

    static func best(for requests: [DulcetSpokenRequest], among matches: [DulcetSpokenMatch]) -> (match: DulcetSpokenMatch, closeness: Double)? {
        let requests = requests.map { (name: plain($0.name), artist: $0.artist.map(plain), kind: $0.kind) }
        var best: (match: DulcetSpokenMatch, closeness: Double, rank: Double)?
        for match in matches {
            let title = plain(match.title), artist = match.artist.map(plain)
            for request in requests where request.kind == nil || request.kind == match.kind {
                var near = closeness(request.name, title)
                if let wanted = request.artist {
                    guard match.kind == .song || match.kind == .album, let artist else { continue }
                    // One of several, "Johnny Cash, June Carter Cash", is that artist too.
                    let who = holds(artist, wanted) ? 1 : closeness(wanted, artist)
                    guard who >= accepted else { continue }
                    near = 0.7 * near + 0.3 * who
                } else if let artist, match.kind == .song || match.kind == .album {
                    // "Hurt Johnny Cash", without the "by".
                    near = max(near, 0.97 * max(closeness(request.name, title + " " + artist), closeness(request.name, artist + " " + title)))
                }
                guard near >= accepted else { continue }
                let rank = near + preference(match)
                if rank > (best?.rank ?? 0) { best = (match, near, rank) }
            }
        }
        return best.map { ($0.match, $0.closeness) }
    }
}

private extension DulcetSpokenMatch {
    var source: DulcetPlaybackQueueSourceKind {
        switch kind {
        case .song: .search
        case .album: .album
        case .artist: .artist
        case .playlist: .playlist
        case .genre: .library
        }
    }
}

extension DulcetSystemActions {
    /// Plays the nearest thing to what was asked for, and never asks back: somebody may be driving.
    public func play(_ wish: DulcetSpokenWish, shuffle: Bool = false) async throws {
        switch wish {
        case .anything: try await playSomething()
        case .library: try await shuffleLibrary()
        case .favourites: try await playFavourites(shuffle: shuffle)
        case .similar: try await playSimilar()
        case let .music(requests):
            guard let match = try await find(requests) else { throw Failure.notFound }
            try await play(match, shuffle: shuffle)
        }
    }

    /// My Library first, then the Server Library; without the server only what is on this device.
    public func find(_ requests: [DulcetSpokenRequest]) async throws -> DulcetSpokenMatch? {
        let session = try await readySession()
        let generation = session.readerGeneration
        func checked(_ found: (match: DulcetSpokenMatch, closeness: Double)?) throws -> (match: DulcetSpokenMatch, closeness: Double)? {
            try Task.checkCancellation()
            guard session.readerGeneration == generation else { throw Failure.changedAccount }
            return found
        }
        guard session.serverAnswers else {
            var here: [DulcetSpokenMatch] = []
            for list in [DulcetLibraryQuery.downloadedPlaylists, .downloadedArtists, .downloadedAlbums, .downloaded] {
                here += ((try? await window(list, patience: 40))?.items ?? []).compactMap { .init($0, isOwn: true) }
            }
            return try checked(await Self.nearest(requests, among: here))?.match
        }
        var known: [DulcetSpokenMatch] = []
        let mine = session.myLibrary
        if mine.availability == .available { known += (mine.artists + mine.albums + mine.songs).compactMap { .init($0, isOwn: true) } }
        known += ((try? await window(.playlists, patience: 60))?.items ?? []).compactMap { .init($0, isOwn: false) }
        var best = try checked(await Self.nearest(requests, among: known))
        if let best, best.closeness >= DulcetSpokenMatching.certain { return best.match }

        // The last readings are the ones with what is said around a name taken off.
        var asked: Set<String> = []
        func ask(_ words: [String]) async throws {
            for text in words where asked.insert(text.lowercased()).inserted {
                known += try await found(text).compactMap { .init($0) }
                best = try checked(await Self.nearest(requests, among: known))
                if let best, best.closeness >= DulcetSpokenMatching.certain { return }
            }
        }
        let named = requests.sorted { ($0.artist == nil ? 1 : 0) < ($1.artist == nil ? 1 : 0) }
        try await ask(Array(named.flatMap { request in request.artist.map { ["\(request.name) \($0)", request.name] } ?? [request.name] }.prefix(4)))
        if let best, best.closeness >= DulcetSpokenMatching.certain { return best.match }

        // Nothing is called that. Every artist's name is compared, and what single words of it find.
        known += ((try? await window(.artists, minimumCount: 5_000, patience: 60))?.items ?? []).compactMap { .init($0, isOwn: false) }
        known += ((try? await window(.genres, patience: 40))?.items ?? []).compactMap { .init($0, isOwn: false) }
        best = try checked(await Self.nearest(requests, among: known))
        if let best, best.closeness >= 0.85 { return best.match }
        let words = Set(requests.flatMap { DulcetSpokenMatching.plain($0.name).split(separator: " ").map(String.init) }.filter { $0.count > 3 })
        try await ask(Array(words.sorted { ($0.count, $0) > ($1.count, $1) }.prefix(2)))
        return best?.match
    }

    /// Words for a thing whose kind is known: what is said around the name doesn't change the kind.
    public func find(_ words: String, kind: DulcetSpokenRequest.Kind) async throws -> DulcetSpokenMatch? {
        guard case let .music(requests) = DulcetSpokenWish(words) else { return try await find([.init(name: words, kind: kind)]) }
        return try await find(requests.filter { $0.kind == nil || $0.kind == kind }.map { .init(name: $0.name, artist: $0.artist, kind: kind) })
    }

    private nonisolated static func nearest(_ requests: [DulcetSpokenRequest], among matches: [DulcetSpokenMatch]) async
        -> (match: DulcetSpokenMatch, closeness: Double)? {
        await Task.detached(priority: .userInitiated) { DulcetSpokenMatching.best(for: requests, among: matches) }.value
    }

    /// What Search finds for `text`: everything once the server has answered, or what there is after three seconds.
    private func found(_ text: String) async throws -> [DulcetReaderSearchRow] {
        guard let session = store?.librarySession else { throw Failure.connect }
        var latest: DulcetReaderSearchPublication?
        guard let subscription = session.subscribeSearch(onPublication: { latest = $0 }) else { throw Failure.connect }
        defer { subscription.close() }
        subscription.updateQuery(text)
        for _ in 0..<60 {
            try Task.checkCancellation()
            if let latest, latest.query == text, latest.scope != .deviceWhileServerPending || !latest.serverPending { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        guard let latest, latest.query == text else { return [] }
        return latest.rankedRows
    }

    public func play(_ match: DulcetSpokenMatch, shuffle: Bool = false) async throws {
        // Asking for an artist every morning shouldn't start with the same song every morning.
        try enqueue(try await songs(of: match), kind: match.source, name: match.title, id: match.source == .search || match.source == .library ? nil : match.id,
                    shuffle: shuffle || match.kind == .artist || match.kind == .genre)
    }

    /// "Play Hurt next."
    public func add(_ match: DulcetSpokenMatch, next: Bool) async throws {
        let songs = try await songs(of: match)
        guard let store, !songs.isEmpty else { throw Failure.unavailable }
        let addition = DulcetQueueAddition(tracks: songs, sourceKind: match.source, sourceID: match.source == .search || match.source == .library ? nil : match.id,
                                           sourceDisplayName: match.title)
        store.editQueue(next ? .playNext(addition) : .playLater(addition))
    }

    private func songs(of match: DulcetSpokenMatch) async throws -> [DulcetTrack] {
        let session = try await readySession()
        guard match.id.providerInstanceID == session.account?.providerInstanceID else { throw Failure.changedAccount }
        let raw = match.id.rawID, online = session.serverAnswers
        switch match.kind {
        case .song:
            if let track = match.track { return [track] }
            // Named by its token alone.
            guard let row = try await found(match.title).first(where: { $0.id == match.id && !$0.isUnavailableOffline }),
                  let track = row.result.playableTrack else { throw Failure.unavailable }
            return [track]
        case .album: return try await window(online ? .album(rawID: raw) : .downloadedAlbum(rawID: raw)).playableTracks
        case .playlist: return try await window(.playlist(rawID: raw)).playableTracks
        case .genre: return try await window(.songsByGenre(match.title)).playableTracks
        case .artist: return try await songs(of: match, online: online)
        }
    }

    private func songs(of artist: DulcetSpokenMatch, online: Bool) async throws -> [DulcetTrack] {
        guard online else {
            let name = DulcetSpokenMatching.plain(artist.title)
            return try await window(.downloaded).playableTracks.filter { $0.artistNames.contains { DulcetSpokenMatching.plain($0) == name } }
        }
        if let top = try? await window(.artistTopSongs(rawID: artist.id.rawID), patience: 80).playableTracks, !top.isEmpty { return top }
        var tracks: [DulcetTrack] = []
        for album in try await window(.artist(rawID: artist.id.rawID)).items.filter({ $0.kind == .album }).prefix(10) {
            tracks += (try? await window(.album(rawID: album.id.rawID), patience: 60).playableTracks) ?? []
        }
        return tracks
    }

    /// Goes on where the music stopped, or shuffles the library where nothing did.
    public func playSomething() async throws {
        _ = try await readySession()
        guard let store else { throw Failure.connect }
        if store.snapshot.nowPlaying != nil { store.sendPlaybackControl(.play) } else { try await shuffleLibrary() }
    }

    /// A station from the song that plays.
    public func playSimilar() async throws {
        _ = try await readySession()
        guard let store else { throw Failure.connect }
        guard let track = store.snapshot.nowPlaying?.current else { throw Failure.nothingPlaying }
        let songs = try await window(.listenNowStation(track.id)).playableTracks
        try enqueue(songs, kind: DulcetPlaybackSource.station.kind, name: DulcetStrings.stationName(track.title), id: DulcetPlaybackSource.station.id)
    }
}

extension DulcetSpokenMatch {
    /// A name the system keeps between finding something and playing it. It says enough to play without looking again.
    public var token: String {
        let parts = [kind.rawValue, id.providerInstanceID, id.rawID, title, artist ?? "", album ?? ""]
        return (try? JSONEncoder().encode(parts).base64EncodedString()) ?? ""
    }

    public init?(token: String) {
        guard let data = Data(base64Encoded: token), let parts = try? JSONDecoder().decode([String].self, from: data),
              parts.count == 6, let kind = DulcetSpokenRequest.Kind(rawValue: parts[0]) else { return nil }
        self.init(kind: kind, id: .init(providerInstanceID: parts[1], rawID: parts[2]), title: parts[3],
                  artist: parts[4].isEmpty ? nil : parts[4], album: parts[5].isEmpty ? nil : parts[5])
    }
}
