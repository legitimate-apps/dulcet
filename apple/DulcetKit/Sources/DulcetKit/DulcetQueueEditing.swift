import Foundation

/// A queue entry's identity. Opaque: it is the core's `QueueEntryId`, and it is what an edit
/// names, because the same track can be queued more than once.
public struct DulcetQueueEntryID: Hashable, Sendable, CustomStringConvertible {
    public let rawValue: String

    public init(_ rawValue: String) {
        precondition(!rawValue.isEmpty)
        self.rawValue = rawValue
    }

    public var description: String { "DulcetQueueEntryID(<opaque>)" }
}

public struct DulcetQueueEntry: Identifiable, Hashable, Sendable {
    public let id: DulcetQueueEntryID
    public let track: DulcetTrack
    /// Added by AutoPlay (spec §14.8) rather than by the person: shown in its own section, after
    /// everything the person queued.
    public let isAutoplay: Bool

    public init(id: DulcetQueueEntryID, track: DulcetTrack, isAutoplay: Bool = false) {
        self.id = id
        self.track = track
        self.isAutoplay = isAutoplay
    }
}

/// Tracks to add to the existing queue, with where they came from (spec §14.1 `sourceContext`).
public struct DulcetQueueAddition: Sendable, Hashable {
    public let tracks: [DulcetTrack]
    public let sourceKind: DulcetPlaybackQueueSourceKind
    public let sourceID: DulcetProviderItemID?
    public let sourceDisplayName: String

    public init(
        tracks: [DulcetTrack],
        sourceKind: DulcetPlaybackQueueSourceKind,
        sourceID: DulcetProviderItemID?,
        sourceDisplayName: String
    ) {
        self.tracks = tracks
        self.sourceKind = sourceKind
        self.sourceID = sourceID
        self.sourceDisplayName = sourceDisplayName
    }
}

public enum DulcetQueueEditIntent: Sendable, Hashable {
    /// Immediately after the current entry, in the given order. Starts playback when nothing
    /// is queued, because "Play Next" with an empty player means "play this".
    case playNext(DulcetQueueAddition)
    /// At the end of the queue. Also starts playback when nothing is queued.
    case playLater(DulcetQueueAddition)
    /// The next songs of the list the queue was started from, after the person's own; of the songs already
    /// heard the last `keepingHeard` stay. Nobody asked for it, so nothing is said of it.
    case goOn(DulcetQueueAddition, keepingHeard: Int)
    /// Songs found late, each at its place in `order`, the list the queue was started from, whose unknown songs are
    /// empty. A queue that is another one by now is left as it is, and nothing is said of it.
    case place(DulcetQueueAddition, at: [Int], order: [String])
    /// Moves an entry to `toIndex` in `DulcetNowPlaying.queueEntries` -- the entries the app can
    /// show, which may omit ones the library has not read yet. The controller maps it to the
    /// core queue's position.
    case move(DulcetQueueEntryID, toIndex: Int)
    /// Removes an entry that is not the current one.
    case remove(DulcetQueueEntryID)
    /// Removes everything after the current entry.
    case clearUpcoming
    /// The station that plays goes on after this song in a new order. Nobody asked for it, so nothing is said of it.
    case renewStation
    /// Plays the named entry now, as a new playback session.
    case jump(DulcetQueueEntryID)
}

/// Rows dragged together to one gap, as moves of a single row.
enum DulcetRowMoves {
    /// `row` is where the row stood before any move; `from` and `to` are its places when its turn comes.
    struct Step: Equatable {
        let row: Int
        let from: Int
        let to: Int
    }

    /// `destination` is the gap as SwiftUI's `onMove` names it, counted with every row still in place.
    static func steps(count: Int, from source: IndexSet, to destination: Int) -> [Step] {
        let rows = source.filter { (0..<count).contains($0) }
        guard rows.count == source.count, (0...count).contains(destination) else { return [] }
        var order = Array(0..<count)
        var steps: [Step] = []
        // A row above the gap lands just before it; one below lands behind those already there.
        let targets = rows.filter { $0 < destination }.map { ($0, destination - 1) }
            + rows.filter { $0 >= destination }.enumerated().map { ($0.element, destination + $0.offset) }
        for (row, to) in targets {
            guard let from = order.firstIndex(of: row), from != to else { continue }
            order.remove(at: from)
            order.insert(row, at: to)
            steps.append(Step(row: row, from: from, to: to))
        }
        return steps
    }
}

@MainActor
public protocol DulcetQueueIdentifying: AnyObject {
    var queueGeneration: Int { get }
}

@MainActor
public protocol DulcetQueueEditing: AnyObject {
    /// Applies an edit, returning whether the queue accepted it. A refused edit -- an entry that
    /// is no longer queued, a move the queue cannot place -- changes nothing, and the caller says
    /// so rather than leaving the gesture unexplained.
    @discardableResult
    func edit(_ intent: DulcetQueueEditIntent) -> Bool
}

/// What an Up Next list shows and how its gestures become queue edits. A value derived from the
/// presentation, so a list can be tested without a view, and so every index translation between
/// "row in the Up Next section" and "position in the whole queue" lives in exactly one place.
public struct DulcetUpNextModel: Sendable, Hashable {
    public let history: [DulcetQueueEntry]
    public let current: DulcetQueueEntry?
    /// What the person queued, after the current entry.
    public let upcoming: [DulcetQueueEntry]
    /// What AutoPlay queued after everything the person did (spec §14.8). The queue keeps these
    /// last: Add to Queue lands before them, so the two never interleave.
    public let autoplay: [DulcetQueueEntry]
    public let sourceDisplayName: String?
    /// The queue is a station's, which grows by itself, so AutoPlay has nothing to add (§29.11).
    public let isStation: Bool

    public init(nowPlaying: DulcetNowPlaying?) {
        guard let nowPlaying else {
            history = []
            current = nil
            upcoming = []
            autoplay = []
            sourceDisplayName = nil
            isStation = false
            return
        }
        let entries = nowPlaying.queueEntries
        sourceDisplayName = nowPlaying.sourceDisplayName
        isStation = nowPlaying.stationID != nil
        let following: [DulcetQueueEntry]
        if let index = nowPlaying.currentEntryIndex, entries.indices.contains(index) {
            history = Array(entries[..<index])
            current = entries[index]
            following = Array(entries[(index + 1)...])
        } else {
            history = []
            current = nil
            following = entries
        }
        let split = following.firstIndex(where: \.isAutoplay) ?? following.endIndex
        upcoming = Array(following[..<split])
        autoplay = Array(following[split...])
    }

    /// The entries before the current one, nearest first: the order a history is read in. It is
    /// positional -- an entry jumped over or skipped past is here too (spec §3.1).
    public var recentHistory: [DulcetQueueEntry] { history.reversed() }

    /// Nothing the person queued is left: only AutoPlay's songs come next.
    public var onlyAutoplayFollows: Bool { upcoming.isEmpty && !autoplay.isEmpty && !isStation }

    private var upcomingBase: Int { history.count + (current == nil ? 0 : 1) }

    /// Translates a SwiftUI `onMove` inside the upcoming rows into a whole-queue move. SwiftUI's
    /// destination is an insertion offset in the list BEFORE removal, so moving a row down by one
    /// arrives as `destination == source + 2`.
    public func moveIntent(fromOffsets source: IndexSet, toOffset destination: Int)
        -> DulcetQueueEditIntent? {
        guard source.count == 1, let from = source.first, upcoming.indices.contains(from),
              (0...upcoming.count).contains(destination) else { return nil }
        let target = destination > from ? destination - 1 : destination
        guard target != from else { return nil }
        return .move(upcoming[from].id, toIndex: upcomingBase + target)
    }

    /// The same for several rows, which arrive together at the gap in the order they had: one move
    /// after the other, each named as the queue stands once the ones before it are made.
    public func moveIntents(fromOffsets source: IndexSet, toOffset destination: Int) -> [DulcetQueueEditIntent] {
        DulcetRowMoves.steps(count: upcoming.count, from: source, to: destination).map {
            .move(upcoming[$0.row].id, toIndex: upcomingBase + $0.to)
        }
    }

    public func removeIntents(atOffsets offsets: IndexSet) -> [DulcetQueueEditIntent] {
        offsets.compactMap { upcoming.indices.contains($0) ? .remove(upcoming[$0].id) : nil }
    }

    /// Removes rows of the AutoPlay section.
    public func removeAutoplayIntents(atOffsets offsets: IndexSet) -> [DulcetQueueEditIntent] {
        offsets.compactMap { autoplay.indices.contains($0) ? .remove(autoplay[$0].id) : nil }
    }

    public func jumpIntent(to entry: DulcetQueueEntry) -> DulcetQueueEditIntent {
        .jump(entry.id)
    }
}
