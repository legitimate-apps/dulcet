import CryptoKit
import Foundation

/// A song as listeners name it to each other. It carries no server address, account or sign-in:
/// each device finds the song in its own library.
public struct DulcetListenEntry: Codable, Equatable, Identifiable, Sendable {
    /// The queue entry's own id on the device that added it.
    public let id: String
    public let title: String
    public let artists: [String]
    public let album: String?
    public let seconds: Double?
    /// The song's id on the server it was added from. Only a device on that server may use it.
    public let songID: String
    public let serverToken: String
    /// What a device on that same server needs to play the song without asking for it first.
    let media: Media?

    struct Media: Codable, Equatable, Sendable {
        var container: DulcetAudioContainer?
        /// The song's format is `other`: said apart, since an app from before that case couldn't read the song at all.
        var comesConverted: Bool?
        var albumID: String?
        var artistIDs: [String?]?
        var artworkKey: String?
        var atmos: Bool?
        var gain: Double?
        var peak: Double?
    }

    init(id: String, title: String, artists: [String], album: String?, seconds: Double?,
         songID: String, serverToken: String, media: Media? = nil) {
        self.id = id
        self.title = title
        self.artists = artists
        self.album = album
        self.seconds = seconds
        self.songID = songID
        self.serverToken = serverToken
        self.media = media
    }

    public init(id: String, _ track: DulcetTrack, serverToken: String) {
        let artists = track.credits.filter { $0.role == .artist }
        self.init(id: id, title: track.title, artists: artists.map(\.name), album: track.albumTitle,
                  seconds: track.duration.map { $0 / .seconds(1) }, songID: track.id.rawID, serverToken: serverToken,
                  media: Media(container: track.sourceContainer == .other ? nil : track.sourceContainer,
                               comesConverted: track.sourceContainer == .other ? true : nil, albumID: track.albumID?.rawID,
                               artistIDs: artists.map { $0.id?.rawID },
                               artworkKey: track.artwork.remoteReference?.artworkKey,
                               atmos: track.hasAtmosMix ? true : nil, gain: track.trackGainDb, peak: track.trackPeak))
    }

    /// The song itself, on a device whose own server is the one it was added from.
    func track(onServer providerInstanceID: String) -> DulcetTrack {
        func id(_ raw: String) -> DulcetProviderItemID { .init(providerInstanceID: providerInstanceID, rawID: raw) }
        let artistIDs = media?.artistIDs ?? []
        return DulcetTrack(
            id: id(songID), title: title,
            credits: artists.enumerated().map { place, name in
                DulcetCredit(role: .artist, name: name, id: artistIDs.indices.contains(place) ? artistIDs[place].map(id) : nil)
            },
            albumTitle: album, duration: seconds.map { .seconds($0) },
            sourceContainer: media?.comesConverted == true ? .other : media?.container, mediaSourceID: nil,
            artwork: DulcetArtwork(seed: songID, palette: .indigoCoral, remoteReference: media?.artworkKey.map {
                DulcetArtworkReference(serverID: providerInstanceID, artworkKey: $0, albumID: media?.albumID, isSong: true)
            }),
            albumID: media?.albumID.map(id), hasAtmosMix: media?.atmos ?? false,
            trackGainDb: media?.gain, trackPeak: media?.peak)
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
public enum DulcetListenChange: Equatable, Sendable {
    /// Starts something else for everyone.
    case replace([DulcetListenEntry], current: String?)
    /// Adds after the named song, or at the end when it is nil or gone.
    case add([DulcetListenEntry], after: String?)
    case remove([String])
    /// The order of the named songs. Songs it does not name keep their places after the one before them.
    case arrange([String])
    /// Skip, Previous, a tapped song or a song's own end. It names the turn it leaves, so two
    /// people who skip the same song at once skip one song. `playing` is whether music sounds then,
    /// `ended` that the song before it came to its own end, as it is about to on every device.
    case go(leaving: Int, to: String, playing: Bool, ended: Bool)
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
    public fileprivate(set) var current: String?
    /// Counts the songs begun. The system remembers the time of a song by its name, and would take a
    /// song that comes round again to the time it had before, so every turn has a name of its own.
    public fileprivate(set) var turn = 0
    /// Counts the queues begun, so that a device knows a new one from changes to the one it has.
    public fileprivate(set) var list = 0
    public fileprivate(set) var playing = true
    /// This turn followed the one before it by itself.
    public fileprivate(set) var ended = false
    /// The number of each listener's newest change this queue contains.
    fileprivate var applied: [String: Int] = [:]

    fileprivate init(author: UUID) { self.author = author }

    public var upcoming: ArraySlice<DulcetListenEntry> {
        entries.firstIndex { $0.id == current }.map { entries[($0 + 1)...] } ?? []
    }

    /// The name every device gives the audio of `entry` in this turn, or in the one after it.
    public func audioName(_ entry: String, next: Bool = false) -> String { "\(entry)#\(turn + (next ? 1 : 0))" }

    func sounding(_ playing: Bool) -> Self {
        var copy = self
        copy.playing = playing
        return copy
    }

    /// Every device orders any two states the same way, so all settle on one.
    fileprivate func isNewer(than other: Self) -> Bool {
        (revision, author.uuidString) > (other.revision, other.author.uuidString)
    }

    fileprivate mutating func apply(_ change: DulcetListenChange) {
        switch change {
        case let .replace(new, start):
            entries = new
            current = new.contains { $0.id == start } ? start : new.first?.id
            turn += 1
            list += 1
            playing = true
            ended = false
        case let .add(new, anchor):
            let fresh = new.filter { item in !entries.contains { $0.id == item.id } }
            entries.insert(contentsOf: fresh, at: position(after: anchor) ?? entries.endIndex)
        case let .remove(ids):
            // The song that is playing leaves by a skip, never by being removed under everyone.
            let removed = Set(ids)
            entries.removeAll { $0.id != current && removed.contains($0.id) }
        case let .arrange(ids):
            arrange(ids)
        case let .go(leaving, to, plays, byItself):
            guard turn == leaving, entries.contains(where: { $0.id == to }) else { return }
            current = to
            turn += 1
            playing = plays
            ended = byItself
        }
        trim()
    }

    private func position(after id: String?) -> Int? {
        id.flatMap { id in entries.firstIndex { $0.id == id } }.map { $0 + 1 }
    }

    /// Puts the named songs, in their order, into the places those songs hold now.
    private mutating func arrange(_ ids: [String]) {
        let known = Dictionary(entries.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        var seen: Set<String> = []
        let wanted = ids.filter { known[$0] != nil && seen.insert($0).inserted }
        let places = entries.indices.filter { seen.contains(entries[$0].id) }
        for (place, id) in zip(places, wanted) { entries[place] = known[id]! }
    }

    private mutating func trim() {
        guard let now = entries.firstIndex(where: { $0.id == current }) else {
            entries = Array(entries.prefix(Self.maximumUpcoming))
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
        guard next != state else { return nil }
        count += 1
        mine.append((count, change))
        mine = Array(mine.suffix(Self.remembered))
        return publish(next, containing: count)
    }

    /// Takes in someone else's state. Returns a state to send when theirs was made without knowing
    /// of a change of this listener's, so that two songs added at the same moment both stay.
    public mutating func receive(_ other: DulcetListenState) -> DulcetListenState? {
        guard other.format == DulcetListenState.currentFormat, other.isNewer(than: state) else { return nil }
        let sameList = other.list == state.list
        state = other
        let known = other.applied[me.uuidString] ?? 0
        var next = other
        for item in mine where item.number > known {
            // A queue begun meanwhile by someone else stands: this one's was for the old queue.
            if case .replace = item.change, !sameList { continue }
            next.apply(item.change)
        }
        guard next != other else { return nil }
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
        confirms(title: track.title, artists: track.artistNames, entry)
    }

    static func confirms(title: String, artists: [String], _ entry: DulcetListenEntry) -> Bool {
        guard plain(title) == plain(entry.title) else { return false }
        let ours = Set(artists.map(plain)), theirs = Set(entry.artists.map(plain))
        return ours.isEmpty && theirs.isEmpty || !ours.isDisjoint(with: theirs)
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

    /// Titles differ between libraries in guests and remaster years, not in what the song is.
    /// "Live", "Acoustic" and "Remix" stay, because those are other recordings.
    static func withoutNotes(_ title: String) -> String {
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
