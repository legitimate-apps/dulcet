import CryptoKit
import Foundation

/// A song as listeners name it to each other. It carries no server address, account or sign-in:
/// each device finds the song in its own library.
public struct DulcetListenEntry: Codable, Equatable, Identifiable, Sendable {
    public let id: UUID
    public let title: String
    public let artists: [String]
    public let album: String?
    public let seconds: Double?
    /// The song's id on the server it was added from. Only a device on that server may use it.
    public let songID: String
    public let serverToken: String

    public init(id: UUID = UUID(), title: String, artists: [String], album: String?, seconds: Double?,
                songID: String, serverToken: String) {
        self.id = id
        self.title = title
        self.artists = artists
        self.album = album
        self.seconds = seconds
        self.songID = songID
        self.serverToken = serverToken
    }

    public init(_ track: DulcetTrack, serverToken: String) {
        self.init(title: track.title, artists: track.artistNames, album: track.albumTitle,
                  seconds: track.duration.map { Double($0.components.seconds) + Double($0.components.attoseconds) / 1e18 },
                  songID: track.id.rawID, serverToken: serverToken)
    }

    /// Names a server only within one session: the same server gives another token in the next
    /// session, so nobody can recognise a household from an earlier one. An unknown server gives
    /// an empty token, which matches nothing.
    public static func serverToken(serverIdentity: String, session: UUID) -> String {
        guard !serverIdentity.isEmpty else { return "" }
        let key = SymmetricKey(data: Data(session.uuidString.utf8))
        return HMAC<SHA256>.authenticationCode(for: Data(serverIdentity.utf8), using: key)
            .map { String(format: "%02x", $0) }.joined()
    }
}

/// One listener's change to the shared queue.
public enum DulcetListenChange: Codable, Equatable, Sendable {
    /// Starts something else for everyone.
    case replace([DulcetListenEntry], current: UUID?)
    /// Adds after the named song, or at the end when it is nil or gone.
    case add([DulcetListenEntry], after: UUID?)
    case remove(UUID)
    case move(UUID, after: UUID?)
    /// Skip, Previous, a tapped song or a song's own end. It names the song it leaves, so two
    /// people who skip the same song at once skip one song.
    case go(from: UUID?, to: UUID?)
}

/// The queue everyone in the session shares. Always sent whole, so whoever joins late or misses a
/// message is right again with the next one.
public struct DulcetListenState: Codable, Equatable, Sendable {
    public static let currentFormat = 1
    /// Keeps a message well under the size the system allows for one.
    public static let maximumUpcoming = 150
    public static let maximumPlayed = 20

    public private(set) var format = Self.currentFormat
    public fileprivate(set) var revision = 0
    public fileprivate(set) var author: UUID
    public fileprivate(set) var entries: [DulcetListenEntry] = []
    public fileprivate(set) var current: UUID?
    /// The number of each listener's newest change this queue contains.
    fileprivate var applied: [String: Int] = [:]

    fileprivate init(author: UUID) { self.author = author }

    /// Every device orders any two states the same way, so all settle on one.
    fileprivate func isNewer(than other: Self) -> Bool {
        (revision, author.uuidString) > (other.revision, other.author.uuidString)
    }

    fileprivate mutating func apply(_ change: DulcetListenChange) {
        switch change {
        case let .replace(new, start):
            entries = new
            current = new.contains { $0.id == start } ? start : new.first?.id
        case let .add(new, anchor):
            let fresh = new.filter { item in !entries.contains { $0.id == item.id } }
            entries.insert(contentsOf: fresh, at: position(after: anchor) ?? entries.endIndex)
            current = current ?? fresh.first?.id
        case let .remove(id):
            // The song that is playing leaves by a skip, never by being removed under everyone.
            guard id != current else { return }
            entries.removeAll { $0.id == id }
        case let .move(id, anchor):
            guard id != anchor, let from = entries.firstIndex(where: { $0.id == id }) else { return }
            let entry = entries.remove(at: from)
            entries.insert(entry, at: position(after: anchor) ?? entries.endIndex)
        case let .go(from, to):
            guard current == from, to == nil || entries.contains(where: { $0.id == to }) else { return }
            current = to
        }
        trim()
    }

    private func position(after id: UUID?) -> Int? {
        id.flatMap { id in entries.firstIndex { $0.id == id } }.map { $0 + 1 }
    }

    private mutating func trim() {
        guard let now = entries.firstIndex(where: { $0.id == current }) else {
            entries = Array(entries.suffix(Self.maximumPlayed))
            return
        }
        entries = Array(entries[max(0, now - Self.maximumPlayed)...min(entries.count - 1, now + Self.maximumUpcoming)])
    }
}

/// One device's copy of the shared queue. Hands back what to send; never sends by itself.
public struct DulcetListenQueue: Sendable {
    /// How many of its own changes a device can still repeat after someone else's state overtook them.
    private static let remembered = 50

    public let me: UUID
    public private(set) var state: DulcetListenState
    private var mine: [(number: Int, change: DulcetListenChange)] = []
    private var count = 0

    public init(me: UUID) {
        self.me = me
        state = DulcetListenState(author: me)
    }

    /// Applies this listener's change and returns the state for everyone, or nil when it changed
    /// nothing (a second skip of a song that has already ended).
    public mutating func perform(_ change: DulcetListenChange) -> DulcetListenState? {
        var next = state
        next.apply(change)
        guard next.entries != state.entries || next.current != state.current else { return nil }
        count += 1
        mine.append((count, change))
        mine = Array(mine.suffix(Self.remembered))
        return publish(next, containing: count)
    }

    /// Takes in someone else's state. Returns a state to send when theirs was made without knowing
    /// of a change of this listener's, so that two songs added at the same moment both stay.
    public mutating func receive(_ other: DulcetListenState) -> DulcetListenState? {
        guard other.format == DulcetListenState.currentFormat, other.isNewer(than: state) else { return nil }
        state = other
        let known = other.applied[me.uuidString] ?? 0
        var next = other
        for item in mine where item.number > known { next.apply(item.change) }
        guard next.entries != other.entries || next.current != other.current else { return nil }
        return publish(next, containing: count)
    }

    private mutating func publish(_ next: DulcetListenState, containing number: Int) -> DulcetListenState {
        state = next
        state.revision += 1
        state.author = me
        state.applied[me.uuidString] = number
        return state
    }

    /// The one device that does what must happen once: AutoPlay's next songs, and sending the
    /// queue to someone who has just joined.
    public static func speaker(among participants: some Sequence<UUID>) -> UUID? {
        participants.min { $0.uuidString < $1.uuidString }
    }
}

/// Finds a listener's song in this device's own library.
public enum DulcetListenMatch {
    static let durationTolerance = 4.0

    /// Whether `track`, looked up by the entry's own id on the same server, is that song.
    public static func confirms(_ track: DulcetTrack, _ entry: DulcetListenEntry) -> Bool {
        plain(track.title) == plain(entry.title) && sharesArtist(track, entry)
    }

    public static func searchText(_ entry: DulcetListenEntry) -> String {
        ([withoutNotes(entry.title)] + entry.artists.prefix(1)).joined(separator: " ")
    }

    /// The same song among search results, or nil. Title and artist must agree. Length tells a
    /// studio song from a live one; without a length on both sides only the same album will do.
    public static func best(_ entry: DulcetListenEntry, in tracks: [DulcetTrack]) -> DulcetTrack? {
        let ranked = tracks.compactMap { track -> (track: DulcetTrack, sameAlbum: Bool, gap: Double)? in
            guard track.availability == .playable, confirms(track, entry) else { return nil }
            let sameAlbum = entry.album.map(plain).map { $0 == plain(track.albumTitle ?? "") } ?? false
            guard let theirs = entry.seconds, let ours = track.duration.map({ $0 / .seconds(1) }) else {
                return sameAlbum ? (track, true, durationTolerance) : nil
            }
            let gap = abs(theirs - ours)
            return gap <= durationTolerance ? (track, sameAlbum, gap) : nil
        }
        return ranked.min { ($0.sameAlbum ? 0 : 1, $0.gap) < ($1.sameAlbum ? 0 : 1, $1.gap) }?.track
    }

    private static func sharesArtist(_ track: DulcetTrack, _ entry: DulcetListenEntry) -> Bool {
        let ours = Set(track.artistNames.map(plain)), theirs = Set(entry.artists.map(plain))
        return ours.isEmpty && theirs.isEmpty || !ours.isDisjoint(with: theirs)
    }

    /// Titles differ between libraries in guests and remaster years, not in what the song is.
    /// "Live", "Acoustic" and "Remix" stay, because those are other recordings.
    private static func withoutNotes(_ title: String) -> String {
        title.replacingOccurrences(
            of: #"\s*(?:[\(\[](?:feat\.?|ft\.?|featuring|with|(?:\d{4}\s+)?remaster(?:ed)?)\b[^\)\]]*[\)\]]|\s-\s(?:\d{4}\s+)?remaster(?:ed)?\b.*$)"#,
            with: "", options: [.regularExpression, .caseInsensitive])
    }

    private static func plain(_ text: String) -> String {
        let folded = withoutNotes(text).folding(options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive], locale: nil)
        let words = folded.replacingOccurrences(of: "&", with: " and ")
            .replacingOccurrences(of: #"['’`]"#, with: "", options: .regularExpression)
            .components(separatedBy: CharacterSet.alphanumerics.inverted).filter { !$0.isEmpty }
        // A title made of signs alone ("!!!") would otherwise equal every other such title.
        return words.isEmpty ? folded : words.joined(separator: " ")
    }
}
