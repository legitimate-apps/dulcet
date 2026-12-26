import Foundation
import OSLog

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
        let text = Self.withoutAppName(words) ?? ""
        var plain = DulcetSpokenMatching.plain(text)
        for start in ["play ", "shuffle ", "listen to "] where plain.hasPrefix(start) { plain.removeFirst(start.count) }
        switch plain {
        case "", "music", "some music", "something", "anything", "dulcet", "dulcet dev", "a song", "some songs", "songs": self = .anything
        case "my music", "my library", "my songs", "all my music", "all my songs", "everything": self = .library
        case "favorites", "favourites", "my favorites", "my favourites", "favorite songs", "favourite songs", "my favorite songs",
             "my favourite songs", "my favorite music", "my favourite music", "songs i like", "songs i love", "music i like",
             "music i love", "my liked songs", "liked songs": self = .favourites
        case "more like this", "something like this", "music like this", "more music like this", "more songs like this", "songs like this",
             "similar music", "similar songs", "something similar": self = .similar
        default: self = .music(Self.readings(of: text))
        }
    }

    /// Siri may hand over the whole sentence, "play Johnny Cash in Dulcet", or take the app for a singer: "johnny cash, dulcet dev".
    public static func withoutAppName(_ words: String?) -> String? {
        let text = words?.trimmingCharacters(in: .whitespacesAndNewlines.union(.punctuationCharacters))
            .replacingOccurrences(of: "(?:^|[ ,]+(?:in|on|with|from|using) |^(?:in|on|with|from|using) |, *)dulcet(?: dev)?$", with: "",
                                  options: [.regularExpression, .caseInsensitive])
        return text?.isEmpty == false ? text : nil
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
            return found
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
                // "Black Album" is nearer to one of that name than to the album "Black".
                let rank = near + preference(match) + 0.0005 * Double(min(request.name.count, 30))
                if rank > (best?.rank ?? 0) { best = (match, near, rank) }
            }
        }
        // A performer on compilations alone can be missing from the album artist index.
        if best == nil {
            let names = Set(requests.filter { $0.artist == nil && ($0.kind == .artist || $0.kind == nil) }.map(\.name))
            if !names.isEmpty {
                for match in matches {
                    guard let track = match.track else { continue }
                    for credit in track.credits where credit.role == .artist {
                        guard let id = credit.id, names.contains(plain(credit.name)) else { continue }
                        return (.init(kind: .artist, id: id, title: credit.name, isOwn: match.isOwn), 1)
                    }
                }
            }
        }
        return best.map { ($0.match, $0.closeness) }
    }
}

private extension DulcetSpokenMatch {
    var sourceID: DulcetProviderItemID? { kind == .song || kind == .genre ? nil : id }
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

/// One looking: asks several places at once and keeps the best answer so far.
@MainActor
final class DulcetSpokenLooking {
    private let requests: [DulcetSpokenRequest]
    private let withoutArtist: [DulcetSpokenRequest]
    private(set) var fallback: DulcetSpokenMatch?
    private let session: DulcetLibrarySession
    private let generation: Int
    private let deadline: ContinuousClock.Instant
    private var known: [DulcetSpokenMatch] = []
    private var arrived: [[DulcetSpokenMatch]?] = []
    /// The place in `arrived` up to which nothing is waited for any more, and those before it that had not answered.
    private var counted = 0
    private var late: [Int] = []
    /// Answers that may not be complete, for when time runs out.
    private var spare: [DulcetSpokenMatch] = []
    private var asking: [Task<Void, Never>] = []
    private(set) var best: DulcetSpokenMatch?
    private(set) var closeness = 0.0

    init(_ requests: [DulcetSpokenRequest], session: DulcetLibrarySession, deadline: ContinuousClock.Instant) {
        let qualified = requests.filter { $0.artist != nil }
        self.requests = qualified.isEmpty ? requests : qualified
        withoutArtist = qualified.isEmpty ? [] : requests.map { .init(name: $0.name, kind: $0.kind) }
        self.session = session
        self.deadline = deadline
        generation = session.readerGeneration
    }

    func know(_ matches: [DulcetSpokenMatch]) { known += matches }

    func keepSpare(_ matches: [DulcetSpokenMatch]) { spare += matches }

    func ask(_ place: @escaping @MainActor () async -> [DulcetSpokenMatch]) {
        let index = arrived.count
        arrived.append(nil)
        asking.append(Task { arrived[index] = await place() })
    }

    func end() { asking.forEach { $0.cancel() } }

    /// The first answer near enough, taking the places in the order they were asked. Nil when none is, or when time is up:
    /// then `best` is the best of all that came.
    func answer(atLeast enough: Double, within limit: Duration? = nil) async throws -> DulcetSpokenMatch? {
        let end = limit.map { min(deadline, .now + $0) } ?? deadline
        while true {
            let isLate = ContinuousClock.now >= end
            var new = known + late.flatMap { arrived[$0] ?? [] }
            known = []
            late.removeAll { arrived[$0] != nil }
            while counted < arrived.count, let matches = arrived[counted] {
                new += matches
                counted += 1
            }
            if isLate {
                new += arrived[counted...].flatMap { $0 ?? [] }
                late += (counted..<arrived.count).filter { arrived[$0] == nil }
                counted = arrived.count
                if end == deadline { new += spare }
            }
            if !new.isEmpty {
                let requests = requests, before = best.map { [$0] } ?? [], among = new
                let alternatives = withoutArtist, previous = fallback
                let (nearest, other) = await Task.detached(priority: .userInitiated) {
                    let nearest = DulcetSpokenMatching.best(for: requests, among: before + among)
                    // Keep title matches in reserve until every place has had a chance with the artist.
                    guard nearest == nil, !alternatives.isEmpty, previous?.isOwn != true else { return (nearest, previous) }
                    let other = DulcetSpokenMatching.best(for: alternatives, among: (previous.map { [$0] } ?? []) + among)
                    return (nearest, other?.match)
                }.value
                fallback = other
                (best, closeness) = (nearest?.match, nearest?.closeness ?? 0)
            }
            try Task.checkCancellation()
            guard session.readerGeneration == generation else { throw DulcetSystemActions.Failure.changedAccount }
            if closeness >= enough { return best }
            if isLate || counted == arrived.count { return nil }
            try await Task.sleep(for: .milliseconds(25))
        }
    }
}

extension DulcetSystemActions {
    /// Plays the nearest thing to what was asked for, and never asks back: somebody may be driving.
    public func play(_ wish: DulcetSpokenWish, shuffle: Bool = false, repeats: DulcetRepeatMode? = nil, next: Bool? = nil) async throws {
        let previousQueue = store?.currentQueueCheck()
        switch wish {
        case .anything where next == nil:
            try await playSomething()
            return await setRepeat(repeats, in: store?.currentQueueCheck())
        case .anything, .library: try await shuffleLibrary(next: next)
        case .favourites: try await playFavourites(shuffle: shuffle, next: next)
        case .similar: try await playSimilar(next: next)
        case let .music(requests):
            if let next {
                let (session, sameQueue) = try await readySessionForQueue(patience: 0)
                guard let match = try await searchMusic(requests, in: session) else { throw Failure.notFound }
                return try await add(match, next: next, in: session, into: sameQueue)
            }
            let choice = store?.notePlaybackChoice()
            guard let match = try await find(requests) else { throw Failure.notFound }
            return try await play(match, shuffle: shuffle, repeats: repeats, after: choice)
        }
        if next == nil, previousQueue?() != true { await setRepeat(repeats, in: store?.currentQueueCheck()) }
    }

    private static let log = Logger(subsystem: "com.legitimateapps.dulcet", category: "SpokenMusic")

    /// How long all the looking may take. Siri gives an app ten seconds, and its start counts too.
    static let searchLimit = Duration.seconds(5)

    /// My Library first, then the Server Library; without the server only what is on this device.
    /// After `searchLimit` the best there is by then is the answer.
    public func find(_ requests: [DulcetSpokenRequest]) async throws -> DulcetSpokenMatch? {
        let choice = store?.playbackChoice
        let match = try await searchMusic(requests)
        if let choice, store?.playbackChoice != choice { throw CancellationError() }
        prepare(match)
        return match
    }

    /// The songs of what was just found, on their way while Siri still decides to play it.
    private static var prepared: (id: DulcetProviderItemID, generation: Int, songs: Task<Songs, any Error>)?

    private func prepare(_ match: DulcetSpokenMatch?) {
        Self.prepared?.songs.cancel()
        Self.prepared = nil
        guard let match, [.artist, .album, .playlist].contains(match.kind), let session = store?.librarySession else { return }
        Self.prepared = (match.id, session.readerGeneration, Task { try await songs(of: match, in: session, startingQueue: true) })
    }

    private func preparedSongs(of match: DulcetSpokenMatch, in session: DulcetLibrarySession) async -> Songs? {
        guard let ready = Self.prepared else { return nil }
        Self.prepared = nil
        guard ready.id == match.id, ready.generation == session.readerGeneration else { ready.songs.cancel(); return nil }
        guard let songs = try? await ready.songs.value, !songs.first.isEmpty, ready.generation == session.readerGeneration else { return nil }
        return songs
    }

    private func searchMusic(_ requests: [DulcetSpokenRequest], in known: DulcetLibrarySession? = nil) async throws -> DulcetSpokenMatch? {
        let deadline = ContinuousClock.now + Self.searchLimit
        let session = if let known { known } else { try await readySession(patience: 0) }
        let looking = DulcetSpokenLooking(requests, session: session, deadline: deadline)
        defer { looking.end() }

        // What the person added is on the device, so it is there before the server is.
        while session.myLibrary.availability == .unknown, ContinuousClock.now < deadline - .seconds(3.5) { try await Task.sleep(for: .milliseconds(25)) }
        let mine = session.myLibrary
        if mine.availability == .available, !session.isDeviceOffline, isConnecting || session.serverAnswers { looking.know((mine.artists + mine.albums + mine.songs).compactMap { .init($0, isOwn: true) }) }
        let qualified = requests.contains { $0.artist != nil }
        if !qualified {
            looking.ask { [self] in ((try? await window(.playlists, patience: 100, in: session))?.items ?? []).compactMap { .init($0, isOwn: false) } }
        }
        let enough = qualified ? DulcetSpokenMatching.accepted : DulcetSpokenMatching.certain
        if let match = try await looking.answer(atLeast: enough, within: .seconds(1)) { return found(match) }

        // Signed in is not yet connected: until the reader's first answer every search would say what the device alone knows.
        while isConnecting || session.isReconnecting, !session.isDeviceOffline, ContinuousClock.now < deadline - .seconds(2) { try await Task.sleep(for: .milliseconds(25)) }
        guard session.serverAnswers else {
            for list in [DulcetLibraryQuery.downloadedArtists, .downloadedAlbums, .downloaded] {
                looking.ask { [self] in ((try? await window(list, patience: 100, in: session))?.items ?? []).compactMap { .init($0, isOwn: true) } }
            }
            return found(try await looking.answer(atLeast: DulcetSpokenMatching.certain) ?? looking.best ?? looking.fallback)
        }

        // The likeliest words first. All are asked at once; an answer counts when those before it are in.
        // The last readings are the ones with what is said around a name taken off.
        let named = requests.sorted { ($0.artist == nil ? 1 : 0) < ($1.artist == nil ? 1 : 0) }
        var asked: Set<String> = []
        func search(_ words: [String]) {
            for text in words where asked.insert(text.lowercased()).inserted {
                looking.ask { [self] in ((try? await rows(for: text, in: session) { looking.keepSpare($0.compactMap { .init($0) }) }) ?? []).compactMap { .init($0) } }
            }
        }
        search(Array(named.flatMap { request in request.artist.map { ["\(request.name) \($0)", request.name] } ?? [request.name] }.prefix(4)))
        if let match = try await looking.answer(atLeast: DulcetSpokenMatching.certain) { return found(match) }
        if looking.closeness >= 0.85 { return found(looking.best) }

        // Nothing is called that. Every artist's name is compared, and what single words of it find.
        let words = Set(requests.flatMap { DulcetSpokenMatching.plain($0.name).split(separator: " ").map(String.init) }.filter { $0.count > 3 })
        search(Array(words.sorted { ($0.count, $0) > ($1.count, $1) }.prefix(2)))
        if qualified {
            return found(try await looking.answer(atLeast: DulcetSpokenMatching.certain) ?? looking.best ?? looking.fallback)
        }
        if requests.contains(where: { $0.kind == nil || $0.kind == .genre }) {
            looking.ask { [self] in ((try? await window(.genres, patience: 100, in: session))?.items ?? []).compactMap { .init($0, isOwn: false) } }
            if let match = try await looking.answer(atLeast: DulcetSpokenMatching.certain) { return found(match) }
            if looking.best?.kind == .genre || requests.allSatisfy({ $0.kind == .genre }) { return found(looking.best) }
        }
        looking.ask { [self] in
            ((try? await window(.artists, patience: 100, in: session))?.items ?? []).compactMap { .init($0, isOwn: false) }
        }
        return found(try await looking.answer(atLeast: DulcetSpokenMatching.certain) ?? looking.best ?? looking.fallback)
    }

    private var isConnecting: Bool { store?.snapshot.accountConnection == .connecting }

    private func found(_ match: DulcetSpokenMatch?) -> DulcetSpokenMatch? {
        lastFound = match
        Self.log.notice("start stage spoken found \(match?.kind.rawValue ?? "nothing", privacy: .public) own=\(match?.isOwn ?? false, privacy: .public)")
        return match
    }

    /// Words for a thing whose kind is known: what is said around the name doesn't change the kind.
    public func find(_ words: String, kind: DulcetSpokenRequest.Kind) async throws -> DulcetSpokenMatch? {
        guard case let .music(requests) = DulcetSpokenWish(words) else { return try await find([.init(name: words, kind: kind)]) }
        return try await find(requests.filter { $0.kind == nil || $0.kind == kind }.map { .init(name: $0.name, artist: $0.artist, kind: kind) })
    }

    /// What Search finds for `text`, once the server has answered. `onDevice` hears what the device alone knows.
    private func rows(for text: String, in session: DulcetLibrarySession, onDevice: @MainActor ([DulcetReaderSearchRow]) -> Void = { _ in }) async throws -> [DulcetReaderSearchRow] {
        var latest: DulcetReaderSearchPublication?
        guard let subscription = session.subscribeSearch(onPublication: { latest = $0 }) else { throw Failure.connect }
        defer { subscription.close() }
        subscription.updateQuery(text)
        var told = false
        for _ in 0..<240 {
            if let latest, latest.query == text {
                if latest.scope != .deviceWhileServerPending || !latest.serverPending { return latest.rankedRows }
                if !told, !latest.rankedRows.isEmpty { told = true; onDevice(latest.rankedRows) }
            }
            try await Task.sleep(for: .milliseconds(25))
        }
        return latest?.query == text ? latest?.rankedRows ?? [] : []
    }

    public func play(_ match: DulcetSpokenMatch, shuffle: Bool = false, repeats: DulcetRepeatMode? = nil) async throws {
        try await play(match, shuffle: shuffle, repeats: repeats, after: store?.notePlaybackChoice())
    }

    func play(_ match: DulcetSpokenMatch, shuffle: Bool = false, repeats: DulcetRepeatMode? = nil, after choice: Int?) async throws {
        // Asking for an artist every morning shouldn't start with the same song every morning.
        let shuffle = shuffle || match.kind == .artist || match.kind == .genre
        let session = try await readySession(patience: 0)
        var songs = if let ready = await preparedSongs(of: match, in: session) { ready } else { try await songs(of: match, in: session, startingQueue: true) }
        Self.log.notice("start stage spoken songs \(songs.first.count, privacy: .public)")
        // A refused start leaves the previous queue in place. It must never receive the other albums.
        let previousQueue = store?.currentQueueCheck()
        try enqueue(songs.first, kind: match.source, name: match.title, id: match.sourceID, shuffle: shuffle, after: choice)
        let sameQueue = previousQueue?() == false ? store?.currentQueueCheck() : nil
        if let place = songs.genrePlace, let session = store?.librarySession {
            store?.queueFeeder.begin(.songs(.songsByGenre(match.title)), named: match.title, queued: songs.first, endingAt: place, in: session)
        }
        await setRepeat(repeats, in: sameQueue)
        guard let rest = songs.rest, let sameQueue else { return }
        songs.rest = nil
        Task { [weak store] in
            for await more in rest {
                guard let store, sameQueue() else { return }
                store.editQueue(.goOn(.init(tracks: shuffle ? more.shuffled() : more, sourceKind: match.source, sourceID: match.sourceID, sourceDisplayName: match.title),
                                       keepingHeard: DulcetQueueFeeder.keptHeard))
            }
        }
    }

    /// For the queue it was said about, and no other that comes meanwhile.
    private func setRepeat(_ wanted: DulcetRepeatMode?, in sameQueue: (@MainActor () -> Bool)?) async {
        guard let store, let wanted, let sameQueue else { return }
        for _ in 0..<60 {
            guard !Task.isCancelled, sameQueue() else { return }
            if let mode = store.snapshot.nowPlaying?.repeatMode {
                if mode == wanted { return }
                store.sendPlaybackControl(.cycleRepeat)
            }
            do { try await Task.sleep(for: .milliseconds(50)) } catch { return }
        }
    }

    /// "Play Hurt next."
    public func add(_ match: DulcetSpokenMatch, next: Bool) async throws {
        let (session, sameQueue) = try await readySessionForQueue(patience: 0)
        try await add(match, next: next, in: session, into: sameQueue)
    }

    private func add(_ match: DulcetSpokenMatch, next: Bool, in session: DulcetLibrarySession,
                     into sameQueue: @escaping @MainActor () -> Bool) async throws {
        let songs = try await songs(of: match, in: session)
        var tracks = songs.first
        if let rest = songs.rest { for await more in rest { tracks += more } }
        try enqueue(tracks, kind: match.source, name: match.title, id: match.sourceID, next: next, into: sameQueue)
    }

    /// What can start now, and what comes behind it.
    private struct Songs: Sendable {
        var first: [DulcetTrack]
        var rest: AsyncStream<[DulcetTrack]>?
        var genrePlace: DulcetQueueFeeder.Place?
    }

    private func songs(of match: DulcetSpokenMatch, in session: DulcetLibrarySession, startingQueue: Bool = false) async throws -> Songs {
        guard match.id.providerInstanceID == session.account?.providerInstanceID else { throw Failure.changedAccount }
        if match.kind == .song, let track = match.track ?? (lastFound?.id == match.id ? lastFound?.track : nil) { return .init(first: [track]) }
        if match.kind == .artist { return try await songs(ofArtist: match, in: session) }
        let raw = match.id.rawID
        let query: DulcetLibraryQuery
        switch match.kind {
        case .album: query = session.isDeviceOffline ? .downloadedAlbum(rawID: raw) : .album(rawID: raw)
        case .playlist: query = .playlist(rawID: raw)
        case .genre: query = .songsByGenre(match.title)
        case .song, .artist:
            // A song named by its token alone.
            await untilConnected(session)
            guard let row = try await rows(for: match.title, in: session).first(where: { $0.id == match.id && !$0.isUnavailableOffline }),
                  let track = row.result.playableTrack else { throw Failure.unavailable }
            return .init(first: [track])
        }
        func firstSongs(in page: DulcetLibraryWindow) async throws -> Songs {
            guard startingQueue, match.kind == .genre, let store else { return .init(first: page.playableTracks) }
            let generation = session.readerGeneration
            var first: DulcetListRun?
            store.readTop(of: query, shown: page, count: DulcetQueueFeeder.songBatch) { first = $0 }
            for _ in 0..<120 where first == nil { try await Task.sleep(for: .milliseconds(50)) }
            guard generation == session.readerGeneration else { throw Failure.changedAccount }
            guard let first else { throw Failure.unavailable }
            let tracks = first.items.compactMap(\.playableTrack).filter { $0.availability == .playable }
            return .init(first: tracks, genrePlace: .init(passed: first.passed, offset: first.nextOffset))
        }
        // What the device has of it doesn't wait for the server.
        if isConnecting, let page = try? await window(query, patience: 10, in: session) {
            let here = try await firstSongs(in: page)
            if !here.first.isEmpty { return here }
        }
        await untilConnected(session)
        return try await firstSongs(in: window(query, patience: 120, in: session))
    }

    /// For at most three seconds.
    private func untilConnected(_ session: DulcetLibrarySession) async {
        for _ in 0..<120 where isConnecting && !session.isDeviceOffline { try? await Task.sleep(for: .milliseconds(25)) }
    }

    /// The artist's top songs, or those of My Library when the server takes longer than two seconds.
    private func songs(ofArtist artist: DulcetSpokenMatch, in session: DulcetLibrarySession) async throws -> Songs {
        let raw = artist.id.rawID, name = DulcetSpokenMatching.plain(artist.title)
        func of(_ tracks: [DulcetTrack]) -> [DulcetTrack] { tracks.filter { $0.artistNames.contains { DulcetSpokenMatching.plain($0) == name } } }
        if !session.isDeviceOffline {
            if let top = try? await window(.artistTopSongs(rawID: raw), patience: 40, in: session).playableTracks, !top.isEmpty { return .init(first: top) }
        }
        let own = of(session.myLibrary.songs.filter { !$0.isUnavailableOffline }.compactMap(\.playableTrack))
        if !own.isEmpty { return .init(first: own) }
        await untilConnected(session)
        guard session.serverAnswers else { return .init(first: of(try await window(.downloaded, patience: 60, in: session).playableTracks)) }
        let albums = try await window(.artist(rawID: raw), patience: 60, in: session).items.filter { $0.kind == .album }.prefix(10)
        let (stream, arrivals) = AsyncStream.makeStream(of: [DulcetTrack].self)
        guard !albums.isEmpty else { throw Failure.unavailable }
        var open = albums.count
        for album in albums {
            Task {
                if let tracks = try? await window(.album(rawID: album.id.rawID), in: session).playableTracks, !tracks.isEmpty { arrivals.yield(tracks) }
                open -= 1
                if open == 0 { arrivals.finish() }
            }
        }
        var iterator = stream.makeAsyncIterator()
        return .init(first: await iterator.next() ?? [], rest: stream)
    }

    /// Goes on where the music stopped, or shuffles the library where nothing did.
    public func playSomething() async throws {
        let choice = store?.playbackChoice
        _ = try await readySession(patience: 40)
        guard let store else { throw Failure.connect }
        // Paused, or something else played, during the wait.
        if let choice, store.playbackChoice != choice { throw CancellationError() }
        if store.snapshot.nowPlaying != nil { store.sendPlaybackControl(.play) } else { try await shuffleLibrary() }
    }

    /// A station from the song that plays.
    public func playSimilar(next: Bool? = nil) async throws {
        let choice = next == nil ? store?.notePlaybackChoice() : nil, playing = store?.snapshot.nowPlaying?.current
        let (_, sameQueue) = try await readySessionForQueue()
        if let choice, store?.playbackChoice != choice { throw CancellationError() }
        guard let store, let track = playing ?? store.snapshot.nowPlaying?.current else { throw Failure.nothingPlaying }
        let songs = try await window(.listenNowStation(track.id)).playableTracks
        try enqueue(songs, kind: DulcetPlaybackSource.station.kind, name: DulcetStrings.stationName(track.title), id: DulcetPlaybackSource.station.id,
                    after: choice, next: next, into: sameQueue)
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
