import AVFoundation

/// The queue on this device, as the link reads it: only songs that can be named to others.
public struct DulcetListenRows: Equatable, Sendable {
    public struct Row: Equatable, Sendable {
        public let id: String
        public let track: DulcetTrack
        public init(id: String, track: DulcetTrack) { self.id = id; self.track = track }
    }
    public var rows: [Row]
    public var current: String?
    /// Changes with every start of a song, also when the same one starts again.
    public var session: String?
    public var plays: Bool

    public init(rows: [Row], current: String?, session: String?, plays: Bool) {
        self.rows = rows
        self.current = current
        self.session = session
        self.plays = plays
    }
}

/// This device's player, as a session drives it. Ids are those of its own queue entries.
@MainActor public protocol DulcetListenPlaying: AnyObject {
    var listenAccount: UUID { get }
    var listenProvider: String? { get }
    var listenRows: DulcetListenRows? { get }
    /// Starts these songs in place of the queue. `named` gets their ids in the same order, before any of
    /// them opens, because opening asks for the shared name.
    func listenStart(_ tracks: [DulcetTrack], at index: Int, plays: Bool, named: ([String]) -> Void)
    /// Adds at the end.
    func listenAdd(_ tracks: [DulcetTrack], named: ([String]) -> Void)
    func listenRemove(_ ids: [String])
    /// Brings what comes after the current song into this order.
    func listenArrange(_ ids: [String])
    func listenJump(to id: String, plays: Bool)
    /// Falls silent without stopping the others, until the next jump or start.
    func listenStepOut()
    var listenPreparedName: String? { get }
    func listenRefreshPreload()
    /// Puts the player under the session's coordinator.
    func listenBegin(_ link: any DulcetListenObserving, hosts: Bool, connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) -> Bool
    func listenSetAside() -> Bool
    func listenEnd(keepingQueue: Bool)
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
    var waiting: DulcetListenWait? { get }
    func accountEnding()
    var hasNext: Bool { get }
    var nextEntryID: String? { get }
    var hasPrevious: Bool { get }
    func step(forward: Bool, plays: Bool)
    func replay(plays: Bool)
    func pickedQueue()
    func pickedEntry()
    func queueChanged(removing ids: [String])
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
    var onSetAside: (() -> Void)?
    private var keepsQueue = false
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

    /// Own queue entry to shared entry. Without an entry here both have the same id.
    private var sharedID: [String: String] = [:]
    private var localID: [String: String] = [:]
    private var found: [String: DulcetTrack] = [:]
    private var absent: Set<String> = []
    private var suppliesQueue = false
    private var search: Task<Void, Never>?
    /// The queue here when both were last the same.
    private var last: DulcetListenRows?
    private var shownList = 0
    private var shownTurn = 0
    private var applying = false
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
        keepsQueue = hosts
        if hosts { startWithOwnQueue() }
        return player.listenBegin(self, hosts: hosts, connect: connect)
    }

    func accountEnding() {
        onAccountEnd?()
    }

    func stop() {
        search?.cancel()
        let current = active ? player : nil
        player = nil
        current?.listenEnd(keepingQueue: keepsQueue)
        onSend = nil
    }

    private var active: Bool { player?.listenAccount == account && player?.listenProvider == providerInstanceID }

    // MARK: From here to the others

    var needsQueue: Bool { active && queue.state.turn == 0 }

    func askIfNeeded(_ ask: () -> Void) -> Bool {
        guard needsQueue else { return false }
        ask()
        return true
    }

    func startWithOwnQueue() {
        guard active else { return }
        shareAll(player?.listenRows)
    }

    /// What someone who joins now needs: whether music sounds at this moment, not when the song began.
    var stateForNewcomers: DulcetListenState {
        waiting == nil ? queue.state.sounding(player?.listenRows?.plays ?? queue.state.playing) : queue.state
    }

    func songFailed() {
        guard active, let current = queue.state.current, player?.listenRows?.current.map(shared) == current else { return }
        failed = (current, queue.state.turn)
        show()
    }

    /// True only when this device reached the end of the shared list.
    @discardableResult func songEnded(at seconds: Double) -> Bool {
        guard active, waiting == nil, let rows = player?.listenRows,
              let current = queue.state.entries.first(where: { $0.id == queue.state.current }),
              rows.current.map(shared) == current.id else { return false }
        // Servers often give whole seconds. A shorter copy finishing here cannot end the others' song.
        if let duration = current.seconds, seconds + 1 < duration {
            songFailed()
            return false
        }
        if !hasNext { refill(rows) }
        guard let next = queue.state.upcoming.first else { return true }
        advance(to: next, plays: true, ended: true)
        return false
    }

    func preloadAdvanced() {
        guard active, let rows = player?.listenRows, rows.current.map(shared) == queue.state.current else { return }
        last = rows
        shownTurn = queue.state.turn
        show()
    }

    var hasNext: Bool { !queue.state.upcoming.isEmpty }
    var nextEntryID: String? {
        guard waiting == nil, let next = queue.state.upcoming.first,
              player?.listenRows?.current.map(shared) == queue.state.current else { return nil }
        return local(next.id)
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
        guard active, waiting == nil, let current = queue.state.entries.first(where: { $0.id == queue.state.current }) else { return }
        advance(to: current, plays: plays, ended: false)
    }

    private func advance(to entry: DulcetListenEntry, plays: Bool, ended: Bool) {
        let turn = queue.state.turn
        guard queue.perform(.go(leaving: turn, to: entry.id, playing: plays, ended: ended)) != nil else { return }
        if let rows = player?.listenRows, waiting == nil { refill(rows) }
        onSend?(queue.state)
        if !ended { onOwnChange?(.skipped(to: entry.title)) }
        show()
    }

    func audioName(of id: String, next: Bool) -> String? {
        let id = shared(id)
        if next {
            guard waiting == nil, queue.state.upcoming.first?.id == id,
                  player?.listenRows?.current.map(shared) == queue.state.current else { return nil }
        } else if id != queue.state.current { return nil }
        return queue.state.audioName(id, next: next)
    }

    func pickedQueue() {
        guard active, !applying else { return }
        shareAll(player?.listenRows)
        onOwnChange?(.changedQueue)
    }

    func pickedEntry() {
        guard active, !applying, let rows = player?.listenRows, let current = rows.current else { return }
        guard let entry = queue.state.entries.first(where: { $0.id == shared(current) }) else {
            return shareAll(rows, sameQueue: true)
        }
        last = rows
        waiting = nil
        missing = nil
        perform(.go(leaving: queue.state.turn, to: entry.id, playing: true, ended: false))
        refill(rows)
        onSend?(queue.state)
        onOwnChange?(.skipped(to: entry.title))
    }

    func queueChanged(removing ids: [String]) {
        guard active, !applying, !needsQueue, let rows = player?.listenRows, let before = last, rows != before else { return }
        last = rows
        // A removal can also refill the shared window. Send the resulting list once.
        let revision = queue.state.revision
        if !ids.isEmpty { perform(.remove(ids.map(shared))) }
        shareEdits(rows, before: before)
        refill(rows)
        if queue.state.revision != revision { onSend?(queue.state) }
    }

    private func shareAll(_ rows: DulcetListenRows?, sameQueue: Bool = false) {
        guard let rows, let current = rows.current, let now = rows.rows.firstIndex(where: { $0.id == current }) else { return }
        search?.cancel()
        if !sameQueue {
            sharedID = [:]
            localID = [:]
        }
        suppliesQueue = true
        missing = nil
        waiting = nil
        last = rows
        let window = rows.rows[max(0, now - DulcetListenState.maximumPlayed)...min(rows.rows.count - 1, now + DulcetListenState.maximumUpcoming)]
        perform(.replace(window.map(entry), current: shared(current), sameQueue: sameQueue))
        onSend?(queue.state)
    }

    private func shareEdits(_ rows: DulcetListenRows, before: DulcetListenRows) {
        let thenIDs = Set(before.rows.map(\.id))
        let known = Set(queue.state.entries.map(\.id))
        let limit = rows.rows.firstIndex { $0.id == rows.current }.map { $0 + DulcetListenState.maximumUpcoming } ?? 0
        var anchor: String?, group: [DulcetListenRows.Row] = [], added: [DulcetListenRows.Row] = [], next = false
        func flush() {
            guard !group.isEmpty else { return }
            perform(.add(group.map(entry), after: anchor))
            next = next || anchor == rows.current.map(shared)
            added += group
            group = []
        }
        for row in rows.rows.prefix(limit + 1) {
            if thenIDs.contains(row.id) || known.contains(shared(row.id)) {
                flush()
                anchor = shared(row.id)
            } else {
                group.append(row)
            }
        }
        flush()
        if let first = added.first { onOwnChange?(next ? .playsNext(first.track.title) : .added(first.track.title)) }
    }

    func moved(_ ids: [String]) {
        guard active, !applying, let rows = player?.listenRows else { return }
        last = rows
        let lifted = Set(ids)
        guard let end = rows.rows.lastIndex(where: { lifted.contains($0.id) }) else { return }
        let before = rows.rows[(end + 1)...].first.map { shared($0.id) }
        let upcoming = Set(queue.state.upcoming.map(\.id))
        let outside = ids.filter { !upcoming.contains(shared($0)) }
        if !outside.isEmpty || (suppliesQueue && before.map { !upcoming.contains($0) } == true) {
            return shareOrder(rows, bringing: Set(outside))
        }
        let revision = queue.state.revision
        perform(.move(ids.map(shared), before: before))
        if queue.state.revision != revision { onSend?(queue.state) }
    }

    func shuffled() {
        guard active, !applying, let rows = player?.listenRows else { return }
        last = rows
        shareOrder(rows)
    }

    private func shareOrder(_ rows: DulcetListenRows, bringing: Set<String> = []) {
        let state = queue.state
        guard let now = rows.rows.firstIndex(where: { $0.id == rows.current }),
              shared(rows.rows[now].id) == state.current else { return }
        let known = Dictionary(state.entries.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let window: [DulcetListenEntry]
        if suppliesQueue {
            let first = max(0, now - DulcetListenState.maximumPlayed)
            window = rows.rows[first...min(rows.rows.count - 1, now + DulcetListenState.maximumUpcoming)]
                .map { known[shared($0.id)] ?? entry($0) }
        } else {
            // A guest shuffles the songs they have. Leave missing copies in their slots.
            let upcoming = Set(state.upcoming.map(\.id))
            let ordered = rows.rows[(now + 1)...].compactMap { row -> DulcetListenEntry? in
                let id = shared(row.id)
                if upcoming.contains(id) { return known[id] }
                return bringing.contains(row.id) && known[id] == nil ? entry(row) : nil
            }
            let present = Set(ordered.map(\.id))
            var order = ordered.makeIterator()
            let arranged = state.entries.map { present.contains($0.id) ? (order.next() ?? $0) : $0 }
            window = arranged + Array(order)
        }
        if queue.perform(.reorder(turn: state.turn, entries: window)) != nil { onSend?(queue.state) }
    }

    /// Sends the next part of a queue longer than one message holds.
    private func refill(_ rows: DulcetListenRows) {
        guard suppliesQueue, queue.state.upcoming.count < Self.refillsBelow, let end = queue.state.entries.last?.id,
              let place = rows.rows.firstIndex(where: { shared($0.id) == end }) else { return }
        let more = rows.rows[(place + 1)...].prefix(DulcetListenState.maximumUpcoming - Self.refillsBelow)
        if !more.isEmpty { perform(.add(more.map(entry), after: end)) }
    }

    private func entry(_ row: DulcetListenRows.Row) -> DulcetListenEntry {
        DulcetListenEntry(id: shared(row.id), row.track, serverToken: token)
    }

    private func shared(_ id: String) -> String { sharedID[id] ?? id }

    private func perform(_ change: DulcetListenChange) {
        guard let state = queue.perform(change) else { return }
        switch change {
        case .replace, .go:
            shownList = state.list
            shownTurn = state.turn
        default: break
        }
    }

    // MARK: From the others to here

    func receive(_ state: DulcetListenState) {
        guard active else { return }
        let before = queue.state
        let reply = queue.receive(state)
        if queue.state.replaces(before) { suppliesQueue = false }
        if keepsQueue, queue.state.replaces(before) {
            guard player?.listenSetAside() == true else { return accountEnding() }
            keepsQueue = false
            last = nil
            onSetAside?()
        }
        let revision = queue.state.revision
        show()
        // The owner of a long list may be following someone else's skip.
        if waiting == nil, shownList == queue.state.list, let rows = player?.listenRows { refill(rows) }
        if reply != nil || revision != queue.state.revision { onSend?(queue.state) }
    }

    /// Brings this device's queue to the shared one.
    private func show(afterGrace: Bool = false) {
        let state = queue.state
        guard active, let player, let current = state.current else { return }
        let name = state.audioName(current)
        if !afterGrace, state.ended, waiting == nil, shownList == state.list, shownTurn + 1 == state.turn,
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
        resolve(state.entries)
        let needsJump = shownTurn != state.turn || player.listenRows?.current.map(shared) != current || waiting != nil
        let unavailable = absent.contains(current) || (failed?.id == current && failed?.turn == state.turn)
        guard unavailable || shownList != state.list || needsJump || last == nil
                || known(state).map(\.id) != sharedOrder(state) || !takenOut(of: state).isEmpty else { return }
        guard let song = state.entries.first(where: { $0.id == current }) else { return }
        if unavailable || found[current] == nil {
            if shownTurn != state.turn || waiting == nil { change { player.listenStepOut() } }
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
        let here = known(state)
        missing = nil
        waiting = nil
        change {
            if last == nil || (!keepsQueue && (shownList != state.list || local(current) == nil)) {
                sharedID = [:]
                localID = [:]
                let index = here.firstIndex { $0.id == current } ?? 0
                player.listenStart(here.compactMap { found[$0.id] }, at: index, plays: state.playing) { learn($0, here) }
            } else {
                bringListTogether(state, here, player)
                if needsJump, let id = local(current) { player.listenJump(to: id, plays: state.playing) }
            }
        }
        shownList = state.list
        shownTurn = state.turn
    }

    private func bringListTogether(_ state: DulcetListenState, _ here: [DulcetListenEntry], _ player: any DulcetListenPlaying) {
        let gone = takenOut(of: state)
        if !gone.isEmpty { player.listenRemove(gone) }
        let new = here.filter { local($0.id) == nil }
        if !new.isEmpty { player.listenAdd(new.compactMap { found[$0.id] }) { learn($0, new) } }
        // A jump can trim the history. Leave the intervening songs in place.
        if here.map(\.id) != sharedOrder(state) {
            player.listenArrange(here.compactMap { local($0.id) })
        }
    }

    private func change(_ body: () -> Void) {
        applying = true
        body()
        applying = false
        last = player?.listenRows
    }

    private func learn(_ ids: [String], _ entries: [DulcetListenEntry]) {
        for (id, entry) in zip(ids, entries) {
            sharedID[id] = entry.id
            localID[entry.id] = id
        }
    }

    /// The id here of a shared entry, if this device's queue has it.
    private func local(_ id: String) -> String? {
        let id = localID[id] ?? id
        return player?.listenRows?.rows.contains { $0.id == id } == true ? id : nil
    }

    private func known(_ state: DulcetListenState) -> [DulcetListenEntry] { state.entries.filter { found[$0.id] != nil } }

    /// The shared songs in the order of this device's queue.
    private func sharedOrder(_ state: DulcetListenState) -> [String] {
        guard let rows = player?.listenRows else { return [] }
        let ids = Set(state.entries.map(\.id))
        let order = rows.rows.map { shared($0.id) }
        if rows.current.map(shared) == state.current, let now = order.firstIndex(where: { $0 == state.current }) {
            // A new window can have the right relative order but sit behind the old one.
            let upcoming = state.upcoming.map(\.id).filter { found[$0] != nil }
            if !order[(now + 1)...].starts(with: upcoming) { return [] }
        }
        return order.filter(ids.contains)
    }

    private func takenOut(of state: DulcetListenState) -> [String] {
        guard let removed = state.removed, let rows = player?.listenRows else { return [] }
        let gone = Set(removed).subtracting(state.entries.map(\.id))
        return rows.rows.map(\.id).filter { $0 != rows.current && gone.contains(shared($0)) }
    }

    /// Finds every song on this device's server: at once when the server is the same, otherwise by
    /// asking, the one that is playing first.
    private func resolve(_ entries: [DulcetListenEntry]) {
        for row in player?.listenRows?.rows ?? [] where found[shared(row.id)] == nil { found[shared(row.id)] = row.track }
        for entry in entries where found[entry.id] == nil && !token.isEmpty && entry.serverToken == token && entry.media != nil {
            found[entry.id] = entry.track(onServer: providerInstanceID)
        }
        let now = entries.firstIndex { $0.id == queue.state.current } ?? 0
        let open = (Array(entries[now...]) + Array(entries[..<now])).filter { found[$0.id] == nil && !absent.contains($0.id) }
        guard !open.isEmpty else { return }
        search?.cancel()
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
                if place == 0 || place % 10 == 9 || place == open.count - 1 { self.show() }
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
