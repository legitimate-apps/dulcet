import Foundation

/// Keeps a queue going that was started from a whole list. A queue takes only so many songs at once, so
/// when few are left this reads the list on from where the queue ends and adds what comes next.
/// It feeds only the queue it was begun for, and keeps where it is across a restart of the app.
@MainActor
final class DulcetQueueFeeder {
    enum Source: Equatable {
        /// Songs drawn from all the music on the server.
        case shuffle
        /// The songs of a list after the last one queued.
        case songs(DulcetLibraryQuery)
        /// The songs of a list's albums after the last album queued.
        case albums(DulcetLibraryQuery, after: DulcetProviderItemID)
        /// The songs of My Library, in the order they have there.
        case myLibrary
    }

    /// The queue as the player has it.
    struct Queue {
        /// The person's own entries in order, without AutoPlay's.
        var songs: [DulcetProviderItemID]
        /// The playing one's place in `songs`.
        var playing: Int
        var repeatsAll = false
        /// Every entry, for letting go of the ones long heard.
        var entries: [DulcetQueueEntryID] = []
        var playingEntry = 0
    }

    enum Change: Equatable {
        case add([DulcetTrack])
        case drop(DulcetQueueEntryID)
    }

    /// More songs are read once this many are left after the playing one.
    static let lowWater = 25
    static let songBatch = 200
    static let albumBatch = 10
    /// The pages one attempt reads looking for the song the queue ends with.
    static let searchedPages = 5
    /// Draws with nothing new in them, after which the whole library has been in the queue.
    static let emptyDraws = 3
    /// Heard songs that stay in front of the playing one.
    static let keptHeard = 100
    /// A read that has not answered by then is asked again at the next change.
    private static let patience = Duration.seconds(30)

    private struct Feed: Equatable {
        var source: Source
        var provider: String
        var username: String
        /// The songs queued from the source last. A queue with none of them is not this one's any more.
        var lastBatch: Set<String>
        /// Where the list is read on from; nil is its top.
        var lastSong: String?
        /// Everything Shuffle has put in this queue, oldest first.
        var drawn: [String] = []
        /// The list has nothing more.
        var ended = false
    }

    private var feed: Feed? { didSet { if feed != oldValue { save() } } }
    private var queue = Queue(songs: [], playing: 0)
    private var turn = 0
    private var readingSince: ContinuousClock.Instant?
    /// A song just added that the queue does not show yet.
    private var landing: String?
    private var list: (any DulcetLibraryWindowSubscribing)?
    private var lastTrimmed: DulcetQueueEntryID?
    private var defaults: UserDefaults?

    var isFeeding: Bool { feed.map { !$0.ended } ?? false }
    var isFed: Bool { feed != nil }

    /// Called after the queue was handed `tracks`.
    func begin(_ source: Source, queued tracks: [DulcetTrack], in session: DulcetLibrarySession) {
        stop()
        guard let last = tracks.last, let account = session.account else { return }
        let ids = tracks.map(\.id.rawID)
        feed = Feed(source: source, provider: account.providerInstanceID, username: account.username,
                    lastBatch: Set(ids), lastSong: last.id.rawID, drawn: source == .shuffle ? ids : [])
    }

    /// Another queue was started, or this one was cleared.
    func stop() {
        endRead()
        feed = nil
        queue = Queue(songs: [], playing: 0)
    }

    /// The queue changed; `apply` edits it, and is not called before this returns.
    func queueChanged(_ queue: Queue, in session: DulcetLibrarySession, apply: @escaping @MainActor (Change) -> Void) {
        self.queue = queue
        guard let feed, let account = session.account else { return }
        guard account.providerInstanceID == feed.provider, account.username == feed.username else { return stop() }
        guard isThisQueue else { return }
        trim(apply)
        if let landing, queue.songs.contains(where: { $0.rawID == landing }) { endRead() }
        guard queue.songs.count - queue.playing - 1 <= Self.lowWater, !feed.ended || queue.repeatsAll else { return }
        if let readingSince, readingSince.duration(to: .now) < Self.patience { return }
        endRead()
        readingSince = .now
        read(feed, in: session, turn: turn, apply: apply)
    }

    private var isThisQueue: Bool {
        guard let feed else { return false }
        return queue.songs.contains { $0.providerInstanceID == feed.provider && feed.lastBatch.contains($0.rawID) }
    }

    /// Two at each new song, so a queue that grows by one song a song also gets shorter after a jump.
    private func trim(_ apply: @escaping @MainActor (Change) -> Void) {
        guard queue.entries.indices.contains(queue.playingEntry), queue.playingEntry > Self.keptHeard else { return }
        let playing = queue.entries[queue.playingEntry]
        guard playing != lastTrimmed else { return }
        lastTrimmed = playing
        for entry in queue.entries.prefix(min(2, queue.playingEntry - Self.keptHeard)) {
            Task { @MainActor in apply(.drop(entry)) }
        }
    }

    // MARK: Reading on

    private func read(_ feed: Feed, in session: DulcetLibrarySession, turn mine: Int, apply: @escaping @MainActor (Change) -> Void) {
        switch feed.source {
        case .shuffle:
            draw(attempt: 1, in: session, turn: mine, apply: apply)
        case .myLibrary:
            let all = session.myLibrary.songs.filter(\.playsNow)
            let from = feed.lastSong.flatMap { last in all.firstIndex { $0.id.rawID == last } }.map { $0 + 1 } ?? 0
            let next = all[from...].prefix(Self.songBatch)
            guard let last = next.last else { return end(turn: mine, in: session, apply: apply) }
            add(next.compactMap(\.playableTrack), turn: mine, in: session, apply: apply) { $0.lastSong = last.id.rawID }
        case let .songs(query):
            readOn(query, after: feed.lastSong, count: Self.songBatch, songs: true, in: session, turn: mine) { [weak self] passed, songs in
                guard let self else { return }
                guard let last = passed.last, !songs.isEmpty else { return self.end(turn: mine, in: session, apply: apply) }
                self.add(songs.compactMap(\.playableTrack), turn: mine, in: session, apply: apply) { $0.lastSong = last.id.rawID }
            }
        case let .albums(query, after):
            readAlbums(of: query, after: feed.lastSong == nil ? nil : after.rawID, in: session, turn: mine, apply: apply)
        }
    }

    private func draw(attempt: Int, in session: DulcetLibrarySession, turn mine: Int, apply: @escaping @MainActor (Change) -> Void) {
        let online = session.isOnline
        session.resolveTracks(of: online ? .shuffleSongs : .downloaded, waitForFresh: online) { [weak self] tracks, window in
            guard let self, self.turn == mine, let feed = self.feed, !online || window.freshness == .live else { return }
            let drawn = Set(feed.drawn)
            let new = (online ? tracks : tracks.shuffled()).filter { !drawn.contains($0.id.rawID) }.prefix(Self.songBatch)
            if !new.isEmpty {
                self.add(Array(new), turn: mine, in: session, apply: apply) { $0.drawn += new.map(\.id.rawID) }
            } else if online, attempt < Self.emptyDraws {
                // Not from inside the answer to the read before.
                Task { @MainActor in self.draw(attempt: attempt + 1, in: session, turn: mine, apply: apply) }
            } else if online {
                self.end(turn: mine, in: session, apply: apply)
            }
        }
    }

    private func readAlbums(of query: DulcetLibraryQuery, after album: String?, in session: DulcetLibrarySession, turn mine: Int,
                            apply: @escaping @MainActor (Change) -> Void) {
        readOn(query, after: album, count: Self.albumBatch, songs: false, in: session, turn: mine) { [weak self] albums, _ in
            guard let self else { return }
            let queries = albums.compactMap(\.trackListQuery)
            guard let last = albums.last, !queries.isEmpty else { return self.end(turn: mine, in: session, apply: apply) }
            var read: [Int: [DulcetTrack]] = [:]
            var failed = false
            for (position, tracks) in queries.enumerated() {
                session.resolveTracks(of: tracks) { [weak self] songs, window in
                    read[position] = songs
                    if case .unavailable = window.freshness { failed = true }
                    guard read.count == queries.count, !failed, let self, self.turn == mine else { return }
                    let songs = queries.indices.flatMap { read[$0] ?? [] }
                    if songs.isEmpty {
                        // Offline their songs may play later; online these albums have none.
                        guard session.isOnline else { return }
                        Task { @MainActor in self.readAlbums(of: query, after: last.id.rawID, in: session, turn: mine, apply: apply) }
                    } else {
                        self.add(songs, turn: mine, in: session, apply: apply) {
                            $0.source = .albums(query, after: last.id)
                            $0.lastSong = songs.last?.id.rawID
                        }
                    }
                }
            }
        }
    }

    /// The items of `query` after the one named, or from its top, until `count` of them can play or the list
    /// ends: the ones passed, and those of them that can play.
    private func readOn(_ query: DulcetLibraryQuery, after rawID: String?, count: Int, songs: Bool, in session: DulcetLibrarySession,
                        turn mine: Int, completion: @escaping @MainActor ([DulcetReaderItem], [DulcetReaderItem]) -> Void) {
        guard let reader = session.reader else { return }
        var latest: DulcetLibraryWindow?
        var askedAt: Int?
        var missed = 0
        let look: @MainActor () -> Void = { [weak self] in
            guard let self, self.turn == mine, let list = self.list, let window = latest else { return }
            switch window.freshness {
            case .loading, .unavailable: return
            case .live, .cached: break
            }
            guard window.itemsState != .loading else { return }
            let from: Int? = if let rawID {
                window.items.firstIndex { $0.id.rawID == rawID }.map { $0 + 1 }
            } else {
                window.leadingOffset == 0 ? 0 : nil
            }
            // A list moved to another letter holds another stretch. It is the one on the person's
            // screen, so it is not moved back: the next change tries again.
            if from == nil, window.leadingOffset > 0 || (window.growsAtEnd && missed == Self.searchedPages) {
                list.close()
                self.list = nil
                return
            }
            var passed: [DulcetReaderItem] = []
            var playable: [DulcetReaderItem] = []
            for item in from.map({ window.items[$0...] }) ?? [] where playable.count < count {
                passed.append(item)
                if !songs || item.playsNow { playable.append(item) }
            }
            // Offline the list grows no further, so what is on the device goes in now, or nothing yet.
            if playable.count == count || !window.growsAtEnd || (!session.isOnline && !playable.isEmpty) {
                if playable.isEmpty, !session.isOnline { return }
                list.close()
                self.list = nil
                completion(passed, playable)
            } else if askedAt != window.items.count {
                askedAt = window.items.count
                if from == nil { missed += 1 }
                list.setViewport(first: max(0, window.items.count - 1), last: max(0, window.items.count - 1))
                list.loadMore()
            }
        }
        list = reader.subscribeWindow(query) { window in
            latest = window
            look()
        }
        // What the list already held was delivered before there was a subscription to read on with.
        look()
    }

    private func add(_ tracks: [DulcetTrack], turn mine: Int, in session: DulcetLibrarySession, apply: @escaping @MainActor (Change) -> Void,
                     moving: (inout Feed) -> Void) {
        // The answer may come after the queue became another one, or the person signed out.
        guard turn == mine, var feed, isThisQueue, !tracks.isEmpty, session.account?.providerInstanceID == feed.provider else { return }
        moving(&feed)
        // The ones before stay, because these are in the queue only once the edit has been made.
        feed.lastBatch = feed.lastBatch.intersection(queue.songs.map(\.rawID)).union(tracks.map(\.id.rawID))
        feed.ended = false
        self.feed = feed
        endRead()
        readingSince = .now
        landing = tracks.last?.id.rawID
        let asked = turn
        // Not in the middle of taking a snapshot: the edit publishes one of its own.
        Task { @MainActor [weak self] in if self?.turn == asked { apply(.add(tracks)) } }
    }

    /// Nothing comes after the queue's last song. Repeat plays the list again from its top, which the
    /// queue itself may not reach back to.
    private func end(turn mine: Int, in session: DulcetLibrarySession, apply: @escaping @MainActor (Change) -> Void) {
        guard turn == mine, var feed else { return }
        endRead()
        guard queue.repeatsAll, !(feed.lastSong == nil && feed.drawn.isEmpty) else {
            feed.ended = true
            self.feed = feed
            return
        }
        feed.lastSong = nil
        feed.drawn = []
        self.feed = feed
        readingSince = .now
        let again = turn
        Task { @MainActor [weak self] in
            guard let self, self.turn == again, let feed = self.feed else { return }
            self.read(feed, in: session, turn: again, apply: apply)
        }
    }

    private func endRead() {
        turn += 1
        readingSince = nil
        landing = nil
        list?.close()
        list = nil
    }
}

private extension DulcetReaderItem {
    var playsNow: Bool { !isUnavailableOffline && playableTrack?.availability == .playable }
}

// MARK: - Across a restart

extension DulcetQueueFeeder {
    private static let key = "dulcet.queue.feed"
    /// A long evening's draws stay a small setting.
    private static let storedDraws = 5_000

    private struct Stored: Codable {
        var kind: String
        var list: String?
        var detail: String?
        var album: String?
        var provider: String
        var username: String
        var lastBatch: [String]
        var lastSong: String?
        var drawn: [String]
        var ended: Bool
    }

    /// Goes on with the queue the app had when it was last open, and keeps later ones in `defaults`.
    func remember(in defaults: UserDefaults) {
        self.defaults = defaults
        guard feed == nil, let data = defaults.data(forKey: Self.key),
              let stored = try? JSONDecoder().decode(Stored.self, from: data),
              let source = Self.source(stored) else { return }
        feed = Feed(source: source, provider: stored.provider, username: stored.username, lastBatch: Set(stored.lastBatch),
                    lastSong: stored.lastSong, drawn: stored.drawn, ended: stored.ended)
    }

    private func save() {
        guard let defaults else { return }
        guard let feed else { return defaults.removeObject(forKey: Self.key) }
        var stored = Stored(kind: "shuffle", provider: feed.provider, username: feed.username, lastBatch: feed.lastBatch.sorted(),
                            lastSong: feed.lastSong, drawn: feed.drawn.suffix(Self.storedDraws), ended: feed.ended)
        switch feed.source {
        case .shuffle: break
        case .myLibrary: stored.kind = "myLibrary"
        case let .songs(query):
            stored.kind = "songs"
            stored.list = query.request.kind
            stored.detail = query.request.genre
        case let .albums(query, after):
            stored.kind = "albums"
            stored.list = query.request.kind
            stored.detail = query.request.listType ?? query.request.genre
            stored.album = after.rawID
        }
        // A list that can't be named again is fed until the app closes.
        guard Self.source(stored) == feed.source, let data = try? JSONEncoder().encode(stored) else {
            return defaults.removeObject(forKey: Self.key)
        }
        defaults.set(data, forKey: Self.key)
    }

    private static func source(_ stored: Stored) -> Source? {
        switch stored.kind {
        case "shuffle": return .shuffle
        case "myLibrary": return .myLibrary
        case "songs":
            return switch (stored.list, stored.detail) {
            case ("songs", _): .songs(.songs)
            case let ("songs.found", text?): .songs(.songsFound(text))
            case let ("songsByGenre", genre?): .songs(.songsByGenre(genre))
            default: nil
            }
        case "albums":
            guard let album = stored.album else { return nil }
            let after = DulcetProviderItemID(providerInstanceID: stored.provider, rawID: album)
            return switch (stored.list, stored.detail) {
            case let ("albumList", type?): DulcetAlbumListType(rawValue: type).map { .albums(.albums($0), after: after) }
            case let ("albums.found", text?): .albums(.albumsFound(text), after: after)
            default: nil
            }
        default: return nil
        }
    }
}
