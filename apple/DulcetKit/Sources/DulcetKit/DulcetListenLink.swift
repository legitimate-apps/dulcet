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
    /// Puts the player under the session's coordinator.
    func listenBegin(_ link: any DulcetListenObserving, hosts: Bool, connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) -> Bool
    func listenEnd()
    /// The songs on this account's server that could be the one another listener plays; nil when the
    /// server didn't answer.
    func listenCandidates(for text: String) async -> [DulcetTrack]?
}

/// What the player tells the session while one is on.
@MainActor public protocol DulcetListenObserving: AnyObject {
    func accountEnding()
    func queueChanged()
    /// The song that is playing has come to its own end.
    func songEnded()
    /// The name of a song's audio on every device; nil for one that is only this device's.
    func audioName(of id: String, next: Bool) -> String?
}

/// Keeps this device's queue and the shared one the same. Whatever changes the queue here (a tap, a
/// drag, the lock screen, a song's own end) is read off the queue itself, so nothing that edits it
/// has to know about the session.
@MainActor final class DulcetListenLink: DulcetListenObserving {
    /// Fewer shared songs ahead than this, and the rest of a long queue follows.
    static let refillsBelow = 50
    /// How long the end of a song may come later here than on the device that reported it.
    static let endGrace = 2.0

    private(set) var queue: DulcetListenQueue
    /// The song everyone else hears now and this device doesn't have.
    private(set) var missing: Missing? { didSet { if missing != oldValue { onMissing?(missing) } } }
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

    /// Own queue entry to shared entry. Without an entry here both have the same id.
    private var sharedID: [String: String] = [:]
    private var localID: [String: String] = [:]
    private var found: [String: DulcetTrack] = [:]
    private var absent: Set<String> = []
    /// Every song that has been in the shared queue. The rest of a queue too long for one message never was.
    private var everShared: Set<String> = []
    private var search: Task<Void, Never>?
    /// The queue here when both were last the same.
    private var last: DulcetListenRows?
    private var shownList = 0
    private var shownTurn = 0
    private var applying = false
    private var endedAt: ContinuousClock.Instant?
    private var graceIsOver = false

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
        return player.listenBegin(self, hosts: !needsQueue, connect: connect)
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

    var needsQueue: Bool { queue.state.turn == 0 }

    func startWithOwnQueue() {
        guard active else { return }
        shareAll(player?.listenRows)
    }

    /// What someone who joins now needs: whether music sounds at this moment, not when the song began.
    var stateForNewcomers: DulcetListenState { queue.state.sounding(player?.listenRows?.plays ?? queue.state.playing) }

    func songEnded() { endedAt = .now }

    func audioName(of id: String, next: Bool) -> String? {
        // The queue may have changed without having been published yet.
        queueChanged()
        let id = shared(id)
        guard queue.state.entries.contains(where: { $0.id == id }) else { return nil }
        return queue.state.audioName(id, next: next)
    }

    func queueChanged() {
        guard active, !applying, queue.state.turn > 0, let rows = player?.listenRows else { return }
        guard let before = last else { return }
        guard rows != before else { return }
        last = rows
        guard let current = rows.current else { return }
        if rows.current != before.current, !queue.state.entries.contains(where: { $0.id == shared(current) }),
           !rows.rows.contains(where: { row in before.rows.contains { $0.id == row.id } }) {
            shareAll(rows)
            onOwnChange?(.changedQueue)
            return
        }
        // A removal can also refill the shared window. Send the resulting list once.
        let revision = queue.state.revision
        shareEdits(rows, before: before)
        shareTurn(rows, before: before)
        refill(rows)
        if queue.state.revision != revision { onSend?(queue.state) }
    }

    private func shareAll(_ rows: DulcetListenRows?) {
        guard let rows, let current = rows.current, let now = rows.rows.firstIndex(where: { $0.id == current }) else { return }
        search?.cancel()
        sharedID = [:]
        localID = [:]
        missing = nil
        last = rows
        let window = rows.rows[max(0, now - DulcetListenState.maximumPlayed)...min(rows.rows.count - 1, now + DulcetListenState.maximumUpcoming)]
        perform(.replace(window.map(entry), current: current))
        onSend?(queue.state)
    }

    private func shareEdits(_ rows: DulcetListenRows, before: DulcetListenRows) {
        let nowIDs = Set(rows.rows.map(\.id)), thenIDs = Set(before.rows.map(\.id))
        let gone = before.rows.map(\.id).filter { !nowIDs.contains($0) }.map(shared)
        if !gone.isEmpty { perform(.remove(gone)) }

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

        let kept = rows.rows.map(\.id).filter(thenIDs.contains)
        if kept != before.rows.map(\.id).filter(nowIDs.contains) { perform(.arrange(rows.rows.map { shared($0.id) })) }
    }

    private func shareTurn(_ rows: DulcetListenRows, before: DulcetListenRows) {
        guard let current = rows.current, rows.session != nil, rows.session != before.session else { return }
        // The last song of a queue ends with nothing after it, and what is chosen later is a choice.
        let ended = endedAt.map { .now - $0 < .seconds(5) } ?? false
        endedAt = nil
        // The same song under a new session without having ended is this device picking it up again.
        guard current != before.current || ended else { return }
        let state = queue.state
        if shownTurn < state.turn, shared(current) == state.current {
            // Another device reached this song a moment earlier and said so already.
            shownTurn = state.turn
            return
        }
        if ended, let next = state.upcoming.first, absent.contains(next.id), next.id != shared(current) {
            // Everyone else goes on to a song this device doesn't have, so its own queue passed over it.
            perform(.go(leaving: state.turn, to: next.id, playing: rows.plays, ended: true))
            shownTurn = state.turn
            show()
            return
        }
        missing = nil
        perform(.go(leaving: state.turn, to: shared(current), playing: rows.plays, ended: ended))
        if !ended, let title = rows.rows.first(where: { $0.id == current })?.track.title { onOwnChange?(.skipped(to: title)) }
    }

    /// Sends the next part of a queue longer than one message holds.
    private func refill(_ rows: DulcetListenRows) {
        guard queue.state.upcoming.count < Self.refillsBelow, let end = queue.state.entries.last?.id,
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
        everShared.formUnion(state.entries.map(\.id))
        shownList = state.list
        shownTurn = state.turn
    }

    // MARK: From the others to here

    func receive(_ state: DulcetListenState) {
        guard active else { return }
        if let reply = queue.receive(state) { onSend?(reply) }
        show()
    }

    /// Brings this device's queue to the shared one.
    private func show() {
        let state = queue.state
        guard active, let player, let current = state.current else { return }
        resolve(state.entries)
        everShared.formUnion(state.entries.map(\.id))
        let needsJump = shownTurn != state.turn || player.listenRows?.current.map(shared) != current || missing != nil
        guard shownList != state.list || needsJump || last == nil
                || known(state).map(\.id) != sharedOrder(state) || !takenOut(of: state).isEmpty else { return }
        if absent.contains(current) {
            if needsJump || shownList != state.list { change { player.listenStepOut() } }
            missing = state.entries.first { $0.id == current }.map { entry in
                Missing(title: entry.title, hasNext: state.upcoming.first.map { !absent.contains($0.id) } ?? false)
            }
            shownTurn = state.turn
            return
        }
        if state.ended, missing == nil, shownTurn == state.turn - 1, shownList == state.list, isAboutToPlay(current) {
            // This device's own song ends in the same moment. Starting the next one now would cut the
            // join between the two, so it only steps in if the end doesn't come.
            Task { [weak self] in
                try? await Task.sleep(for: .seconds(Self.endGrace))
                guard let self, self.queue.state.turn == state.turn, self.shownTurn < state.turn else { return }
                self.graceIsOver = true
                self.show()
                self.graceIsOver = false
            }
            return
        }
        // Still being looked for: whatever plays goes on until it is found.
        guard found[current] != nil else { return }
        let here = known(state)
        change {
            if shownList != state.list || last == nil || local(current) == nil {
                sharedID = [:]
                localID = [:]
                let index = here.firstIndex { $0.id == current } ?? 0
                player.listenStart(here.compactMap { found[$0.id] }, at: index, plays: state.playing) { learn($0, here) }
            } else {
                bringListTogether(state, here, player)
                if needsJump, let id = local(current) { player.listenJump(to: id, plays: state.playing) }
            }
        }
        missing = nil
        shownList = state.list
        shownTurn = state.turn
    }

    private func isAboutToPlay(_ id: String) -> Bool {
        guard !graceIsOver, let rows = player?.listenRows, let now = rows.rows.firstIndex(where: { $0.id == rows.current }),
              rows.rows.indices.contains(now + 1) else { return false }
        return shared(rows.rows[now + 1].id) == id
    }

    private func bringListTogether(_ state: DulcetListenState, _ here: [DulcetListenEntry], _ player: any DulcetListenPlaying) {
        let gone = takenOut(of: state)
        if !gone.isEmpty { player.listenRemove(gone) }
        let new = here.filter { local($0.id) == nil }
        if !new.isEmpty { player.listenAdd(new.compactMap { found[$0.id] }) { learn($0, new) } }
        player.listenArrange(here.compactMap { local($0.id) })
    }

    private func change(_ body: () -> Void) {
        applying = true
        body()
        applying = false
        endedAt = nil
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
        let ids = Set(state.entries.map(\.id))
        return (player?.listenRows?.rows ?? []).map { shared($0.id) }.filter(ids.contains)
    }

    /// Own entries still to come that somebody has taken out of the shared queue. Songs already heard may
    /// have left the message only because it has a limit.
    private func takenOut(of state: DulcetListenState) -> [String] {
        guard let rows = player?.listenRows, let now = rows.rows.firstIndex(where: { $0.id == rows.current }) else { return [] }
        let ids = Set(state.entries.map(\.id))
        return rows.rows[(now + 1)...].map(\.id).filter { everShared.contains(shared($0)) && !ids.contains(shared($0)) }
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
                var tracks = await candidates(entry)
                // Away from the server, the song may still be there. Everyone else plays on meanwhile.
                while tracks == nil, !Task.isCancelled {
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
