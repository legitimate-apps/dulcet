import AVFoundation

/// The queue on this device, as the link reads it: only songs that can be named to others.
public struct DulcetListenRows: Equatable, Sendable {
    public struct Row: Equatable, Sendable {
        public let id: String
        public let track: DulcetTrack
        public var autoplay: Bool
        public init(id: String, track: DulcetTrack, autoplay: Bool = false) {
            self.id = id
            self.track = track
            self.autoplay = autoplay
        }
    }
    public var rows: [Row]
    public var current: String?
    public var plays: Bool
    public var shuffled = false
    public var station: DulcetStationQueue?

    public init(rows: [Row], current: String?, plays: Bool, shuffled: Bool = false, station: DulcetStationQueue? = nil) {
        self.station = station
        self.shuffled = shuffled
        self.rows = rows
        self.current = current
        self.plays = plays
    }
}

/// This device's player, as a session drives it. Ids are those of its own queue entries.
@MainActor public protocol DulcetListenPlaying: AnyObject {
    var listenAccount: UUID { get }
    var listenProvider: String? { get }
    var listenRows: DulcetListenRows? { get }
    func listenShow(_ rows: [DulcetListenRows.Row], at index: Int, original: [String]?, station: DulcetStationQueue?, supplies: Bool, start: Bool, plays: Bool)
    /// Falls silent without stopping the others, until the next jump or start.
    func listenStepOut()
    func listenTrackEnded(beforeAutoplay: Bool)
    var listenPreparedName: String? { get }
    func listenRefreshPreload()
    /// Puts the player under the session's coordinator.
    func listenBegin(_ link: any DulcetListenObserving, hosts: Bool, connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) -> Bool
    func listenEnd()
    /// The songs on this account's server that could be the one another listener plays; nil when the
    /// server didn't answer.
    func listenCandidates(for text: String) async -> [DulcetTrack]?
}

public enum DulcetListenWait: Equatable, Sendable {
    case queue
    case lookingForSong(String)
    case server(String)
    case missing(String)
}

/// What the player tells the session while one is on.
@MainActor public protocol DulcetListenObserving: AnyObject {
    var supplies: Bool { get }
    var waiting: DulcetListenWait? { get }
    func accountEnding()
    var hasNext: Bool { get }
    var nextEntryID: String? { get }
    var hasPrevious: Bool { get }
    func step(forward: Bool, plays: Bool)
    func replay(plays: Bool)
    func pickedQueue()
    func pickedEntry()
    func add(_ tracks: [DulcetTrack], next: Bool) -> Bool
    func queueChanged(removing ids: [String], clear: Bool, page: Bool)
    func moved(_ ids: [String])
    func shuffled()
    func songFailed()
    func preloadAdvanced()
    @discardableResult func songEnded(at seconds: Double) -> Bool
    /// The name of a song's audio on every device; nil for one that is only this device's.
    func audioName(of id: String, next: Bool) -> String?
}

/// Only the player's explicit choices and the shared song's completion advance the group.
@MainActor final class DulcetListenLink: DulcetListenObserving {
    /// Fewer shared songs ahead than this, and the rest of a long queue follows.
    static let refillsBelow = 50
    static let endGrace = 2.0

    private(set) var queue: DulcetListenQueue
    /// The song everyone else hears now and this device doesn't have.
    private(set) var missing: Missing? { didSet { if missing != oldValue { onMissing?(missing) } } }
    private(set) var waiting: DulcetListenWait? = .queue {
        didSet { if waiting != oldValue { onWait?(waiting) } }
    }
    var onWait: ((DulcetListenWait?) -> Void)?
    var onAccountEnd: (() -> Void)?
    var onSend: ((DulcetListenState) -> Void)?
    var onMissing: ((Missing?) -> Void)?

    struct Missing: Equatable {
        let title: String
        /// Whether this device has the song after it.
        let hasNext: Bool
    }
    /// What this listener did, for the system's notice to the others.
    var onOwnChange: ((DulcetListenNotice) -> Void)?

    private weak var player: (any DulcetListenPlaying)?
    private let account: UUID
    private let token: String
    private let providerInstanceID: String
    private let candidates: (DulcetListenEntry) async -> [DulcetTrack]?

    weak var feeder: DulcetQueueFeeder?
    var onTakeOver: ((Data, [String]) -> Void)?
    var supplies: Bool { queue.state.source?.supplier == queue.me }
    private var remaining: ArraySlice<DulcetListenRows.Row> = []
    private var found: [String: DulcetTrack] = [:]
    private var absent: Set<String> = []
    private var search: Task<Void, Never>?
    private var shownTurn = 0
    private var awaitingName: String?
    private var failed: (id: String, turn: Int)?

    init(me: UUID, player: any DulcetListenPlaying, token: String, providerInstanceID: String,
         candidates: @escaping (DulcetListenEntry) async -> [DulcetTrack]?) {
        queue = DulcetListenQueue(me: me)
        account = player.listenAccount
        self.player = player
        self.token = token
        self.providerInstanceID = providerInstanceID
        self.candidates = candidates
    }

    func begin(hosts: Bool, connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) -> Bool {
        guard active, let player else { return false }
        if hosts { startWithOwnQueue() }
        guard player.listenBegin(self, hosts: hosts && !needsQueue, connect: connect) else { return false }
        if !needsQueue { show(adopting: hosts) }
        return true
    }

    func accountEnding() {
        onAccountEnd?()
    }

    func stop() {
        search?.cancel()
        let current = active ? player : nil
        player = nil
        current?.listenEnd()
        onSend = nil
    }

    private var active: Bool { player?.listenAccount == account && player?.listenProvider == providerInstanceID }

    // MARK: From here to the others

    var needsQueue: Bool { active && queue.state.turn == 0 }

    func startWithOwnQueue() {
        guard active else { return }
        shareAll(player?.listenRows)
    }

    /// What someone who joins now needs: whether music sounds at this moment, not when the song began.
    var stateForNewcomers: DulcetListenState {
        !queue.state.finished && waiting == nil ? queue.state.sounding(player?.listenRows?.plays ?? queue.state.playing) : queue.state
    }

    func songFailed() {
        guard active, let current = queue.state.current, player?.listenRows?.current == current else { return }
        failed = (current, queue.state.turn)
        show()
    }

    /// True only when this device reached the end of the shared list.
    @discardableResult func songEnded(at seconds: Double) -> Bool {
        guard active, waiting == nil, let rows = player?.listenRows,
              let current = queue.state.entries.first(where: { $0.id == queue.state.current }),
              rows.current == current.id else { return false }
        // Servers often give whole seconds. A shorter copy finishing here cannot end the others' song.
        if let duration = current.seconds, seconds + 1 < duration {
            songFailed()
            return false
        }
        guard let next = queue.state.upcoming.first else {
            if let state = queue.perform(.finish(turn: queue.state.turn)) { onSend?(state) }
            return true
        }
        advance(to: next, plays: true, ended: true)
        return false
    }

    func preloadAdvanced() {
        guard active, let rows = player?.listenRows, rows.current == queue.state.current else { return }
        shownTurn = queue.state.turn
        show()
    }

    var hasNext: Bool { !queue.state.upcoming.isEmpty }
    var nextEntryID: String? {
        guard waiting == nil, let next = queue.state.upcoming.first,
              player?.listenRows?.current == queue.state.current else { return nil }
        return found[next.id] == nil ? nil : next.id
    }

    private var previous: DulcetListenEntry? {
        let state = queue.state
        guard let now = state.entries.firstIndex(where: { $0.id == state.current }), now > 0 else { return nil }
        return state.entries[now - 1]
    }
    var hasPrevious: Bool { previous != nil }

    func step(forward: Bool, plays: Bool) {
        if !forward, previous == nil { return replay(plays: plays) }
        guard active, let entry = forward ? queue.state.upcoming.first : previous else { return }
        advance(to: entry, plays: waiting == nil ? plays : queue.state.playing, ended: false)
    }

    func replay(plays: Bool) {
        guard active, waiting == nil || (!hasNext && failed?.turn == queue.state.turn),
              let current = queue.state.entries.first(where: { $0.id == queue.state.current }) else { return }
        advance(to: current, plays: plays, ended: false)
    }

    private func advance(to entry: DulcetListenEntry, plays: Bool, ended: Bool) {
        let turn = queue.state.turn
        guard queue.perform(.go(leaving: turn, to: entry.id, playing: plays, ended: ended)) != nil else { return }
        refill()
        onSend?(queue.state)
        if !ended { onOwnChange?(.skipped(to: entry.title)) }
        show()
    }

    func audioName(of id: String, next: Bool) -> String? {
        if next {
            guard waiting == nil, queue.state.upcoming.first?.id == id,
                  player?.listenRows?.current == queue.state.current else { return nil }
        } else if id != queue.state.current { return nil }
        return queue.state.audioName(id, next: next)
    }

    func pickedQueue() {
        shareAll(player?.listenRows, picked: true)
        show(force: true)
        onOwnChange?(.changedQueue)
    }

    func add(_ tracks: [DulcetTrack], next: Bool) -> Bool {
        guard active, let current = queue.state.current, let first = tracks.first else { return false }
        // Local rows can omit the playing song or the last songs in the shared order.
        let anchor = next ? current : queue.state.upcoming.prefix { !$0.autoplay }.last?.id ?? current
        let songs = tracks.map { entry(.init(id: UUID().uuidString, track: $0)) }
        guard let state = queue.perform(.add(songs, after: anchor)) else { return false }
        onSend?(state)
        onOwnChange?(next ? .playsNext(first.title) : .added(first.title))
        show()
        return true
    }

    func pickedEntry() {
        guard active, let rows = player?.listenRows, let current = rows.current else { return }
        addNewRows(rows)
        guard let entry = queue.state.entries.first(where: { $0.id == current }) else { return }
        shownTurn = queue.state.turn + 1
        waiting = nil
        missing = nil
        advance(to: entry, plays: true, ended: false)
    }

    private func shareAll(_ rows: DulcetListenRows?, picked: Bool = false) {
        guard let rows, let current = rows.current, let now = rows.rows.firstIndex(where: { $0.id == current }) else { return }
        search?.cancel()
        missing = nil
        waiting = nil
        // A list picked for everyone travels with the group. Only the invitation has a private tail.
        let end = picked ? rows.rows.count : min(rows.rows.count, now + 1 + DulcetListenState.maximumUpcoming)
        remaining = rows.rows[end...]
        let first = max(0, now - DulcetListenState.maximumPlayed)
        let songs = rows.rows[first..<end].map(entry)
        let source = DulcetListenSource(supplier: queue.me, server: token, station: rows.station,
                                        feed: feeder?.encoded(shared: rows.rows[..<end].map(\.track), remaining: remaining))
        _ = queue.perform(.replace(songs, current: current, shuffled: rows.shuffled, plays: picked || rows.plays, source: source))
        shownTurn = queue.state.turn
        onSend?(queue.state)
    }

    func participantsLeft(_ ids: Set<UUID>) {
        guard active, var source = queue.state.source, ids.contains(source.supplier),
              (source.station == nil && source.feed == nil) || (!token.isEmpty && source.server == token) else { return }
        if let data = source.feed {
            onTakeOver?(data, queue.state.entries.filter { $0.serverToken == token }.map(\.songID))
        }
        let previous = source.supplier
        source.supplier = queue.me
        if let state = queue.perform(.supply(source, replacing: previous)) { onSend?(state) }
        show(force: true)
    }

    func queueChanged(removing ids: [String], clear: Bool = false, page: Bool = false) {
        guard active, !needsQueue, let rows = player?.listenRows, rows.current == queue.state.current else { return }
        let continueAfterEnd = page && supplies && queue.state.finished && !hasNext && rows.plays
        let revision = queue.state.revision
        if clear {
            remaining = []
            _ = queue.perform(.clearUpcoming)
        } else if !ids.isEmpty {
            _ = queue.perform(.remove(ids))
        }
        addNewRows(rows)
        refill()
        if continueAfterEnd, let next = queue.state.upcoming.first { return advance(to: next, plays: true, ended: true) }
        if queue.state.revision != revision {
            onSend?(queue.state)
            show(force: clear)
        }
    }

    private func addNewRows(_ rows: DulcetListenRows) {
        if supplies, remaining.isEmpty, var source = queue.state.source {
            source.station = rows.station
            source.feed = feeder?.encoded()
            _ = queue.perform(.supply(source, replacing: queue.me))
        }
        let known = Set(queue.state.entries.map(\.id))
        let added = rows.rows.filter { !known.contains($0.id) }
        guard let first = added.first, let index = rows.rows.firstIndex(where: { $0.id == first.id }) else { return }
        let anchor = rows.rows[..<index].last?.id
        _ = queue.perform(.add(added.map(entry), after: anchor))
        onOwnChange?(anchor == rows.current ? .playsNext(first.track.title) : .added(first.track.title))
    }

    func moved(_ ids: [String]) {
        guard active, let rows = player?.listenRows?.rows,
              let end = rows.lastIndex(where: { ids.contains($0.id) }) else { return }
        if let state = queue.perform(.move(ids, before: rows[(end + 1)...].first?.id)) { onSend?(state) }
        show()
    }

    func shuffled() {
        guard active, let rows = player?.listenRows else { return }
        if let state = queue.perform(.shuffle(rows.rows.map(\.id), enabled: rows.shuffled)) { onSend?(state) }
        show()
    }

    private func refill() {
        guard !remaining.isEmpty, queue.state.upcoming.count < Self.refillsBelow else { return }
        let more = remaining.prefix(DulcetListenState.maximumUpcoming - queue.state.upcoming.count)
        remaining = remaining.dropFirst(more.count)
        _ = queue.perform(.add(more.map(entry), after: nil))
        if var source = queue.state.source, let feeder {
            source.feed = feeder.encoded(shared: more.map(\.track), remaining: remaining)
            _ = queue.perform(.supply(source, replacing: queue.me))
        }
    }

    private func entry(_ row: DulcetListenRows.Row) -> DulcetListenEntry {
        found[row.id] = row.track
        var entry = DulcetListenEntry(id: row.id, row.track, serverToken: token)
        entry.autoplay = row.autoplay
        return entry
    }

    // MARK: From the others to here

    func receive(_ state: DulcetListenState) {
        guard active, state.format == DulcetListenState.currentFormat else { return }
        let before = queue.state
        if before.isNewer(than: state) {
            onSend?(stateForNewcomers)
            return
        }
        let reply = queue.receive(state)
        guard before != queue.state else { return }
        if before.listID != queue.state.listID || !supplies || queue.state.source?.continuesList == false {
            feeder?.stop()
            remaining = []
        }
        let revision = queue.state.revision
        refill()
        if reply != nil || revision != queue.state.revision { onSend?(queue.state) }
        show(force: before.source != queue.state.source)
    }

    /// Brings this device's queue to the shared one.
    private func show(afterGrace: Bool = false, resolved: Bool = false, adopting: Bool = false, force: Bool = false) {
        let state = queue.state
        guard active, let player, let current = state.current else { return }
        if state.ended, shownTurn > 0, shownTurn != state.turn {
            player.listenTrackEnded(beforeAutoplay: state.entries.first { $0.id == current }?.autoplay == true)
        }
        let name = state.audioName(current)
        if !afterGrace, state.ended, waiting == nil, shownTurn + 1 == state.turn,
           player.listenPreparedName == name {
            // The other player's end can arrive before our own handover. Give it time to finish.
            guard awaitingName != name else { return }
            awaitingName = name
            Task { [weak self] in
                try? await Task.sleep(for: .seconds(Self.endGrace))
                guard let self, self.awaitingName == name else { return }
                self.show(afterGrace: true)
            }
            return
        }
        awaitingName = nil
        defer { player.listenRefreshPreload() }
        if !resolved { resolve(state.entries) }
        let rows = player.listenRows
        let needsJump = !adopting && (shownTurn != state.turn || rows?.current != current || waiting != nil)
        let unavailable = absent.contains(current) || (failed?.id == current && failed?.turn == state.turn)
        guard let song = state.entries.first(where: { $0.id == current }) else { return }
        if unavailable || found[current] == nil {
            if shownTurn != state.turn || waiting == nil { player.listenStepOut() }
            if unavailable {
                missing = Missing(title: song.title, hasNext: state.upcoming.first.map { found[$0.id] != nil } ?? false)
                waiting = .missing(song.title)
            } else {
                missing = nil
                waiting = .lookingForSong(song.title)
            }
            shownTurn = state.turn
            return
        }
        let here = state.entries.compactMap { entry in
            found[entry.id].map { DulcetListenRows.Row(id: entry.id, track: $0, autoplay: entry.autoplay) }
        }
        missing = nil
        waiting = nil
        shownTurn = state.turn
        guard force || adopting || needsJump || rows?.rows.map(\.id) != here.map(\.id) || rows?.shuffled != (state.original != nil),
              let index = here.firstIndex(where: { $0.id == current }) else { return }
        player.listenShow(here, at: index, original: state.original, station: state.source?.station,
                          supplies: supplies, start: needsJump && !state.finished, plays: state.playing)
    }

    /// Finds every song on this device's server: at once when the server is the same, otherwise by
    /// asking, the one that is playing first.
    private func resolve(_ entries: [DulcetListenEntry]) {
        search?.cancel()
        for entry in entries where found[entry.id] == nil && !token.isEmpty && entry.serverToken == token && entry.media != nil {
            found[entry.id] = entry.track(onServer: providerInstanceID)
        }
        let now = entries.firstIndex { $0.id == queue.state.current } ?? 0
        let open = (Array(entries[now...]) + Array(entries[..<now])).filter { found[$0.id] == nil && !absent.contains($0.id) }
        guard !open.isEmpty else { return }
        search = Task { [weak self, candidates] in
            for (place, entry) in open.enumerated() {
                guard !Task.isCancelled else { return }
                var tracks = await candidates(entry)
                // Away from the server, the song may still be there. Everyone else plays on meanwhile.
                while tracks == nil, !Task.isCancelled {
                    if self?.queue.state.current == entry.id { self?.waiting = .server(entry.title) }
                    try? await Task.sleep(for: .seconds(3))
                    guard !Task.isCancelled else { return }
                    tracks = await candidates(entry)
                }
                guard !Task.isCancelled, let self else { return }
                if let track = DulcetListenMatch.best(entry, in: tracks ?? []) { self.found[entry.id] = track } else { self.absent.insert(entry.id) }
                // The first song as soon as it is known; the others in a few steps, not one by one.
                if place == 0 || place % 10 == 9 || place == open.count - 1 { self.show(resolved: true) }
            }
        }
    }
}

/// What a listener did, in the words the system can show the others beside their name.
public enum DulcetListenNotice: Equatable, Sendable {
    case skipped(to: String)
    case playsNext(String)
    case added(String)
    case changedQueue
}
