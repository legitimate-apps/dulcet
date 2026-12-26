import CryptoKit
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
        case albums(DulcetLibraryQuery)
        /// The songs of My Library, in the order they had there when the queue was started.
        case myLibrary

        var remembersDraws: Bool {
            switch self {
            case .shuffle, .songs(.songsByGenre): true
            default: false
            }
        }
    }

    /// Where the queue ends in its list. With nothing passed it is the list's top.
    struct Place: Codable, Equatable {
        /// The rows the queue holds or has been through, the last one last. Where the last has left the
        /// list since, one before it still says where to go on.
        private(set) var passed: [String] = []
        /// The place after them, as the list was when they were read.
        private(set) var offset = 0
        /// The list's sort and filter as it was started: the page's may change while it plays.
        private(set) var sort: String?
        private(set) var filter: String?

        @MainActor
        init(passed: [String] = [], offset: Int = 0, of query: DulcetLibraryQuery? = nil, in session: DulcetLibrarySession? = nil) {
            if let session, let category = query?.category {
                sort = session.libraryDepth.sorts[category] ?? "title"
                filter = session.libraryDepth.filters[category] ?? "all"
            }
            move(past: passed, to: offset)
        }

        mutating func move(past rows: [String], to offset: Int) {
            passed = (passed + rows).suffix(DulcetQueueFeeder.rememberedRows)
            self.offset = offset
        }

        mutating func returnToTop() { (passed, offset) = ([], 0) }
    }

    /// The queue as the player has it.
    struct Queue {
        /// The person's own entries in order, without AutoPlay's.
        var songs: [DulcetProviderItemID]
        /// The playing one's place in `songs`.
        var playing: Int
        var repeatsAll = false
        /// The sleep timer waits for the queue's end, so the queue has to have one.
        var stopsAtEnd = false
    }

    /// More songs are read once this many are left after the playing one.
    static let lowWater = 25
    static let songBatch = 200
    static let albumBatch = 10
    /// Draws with nothing new in them, after which the whole library has been in the queue.
    static let emptyDraws = 3
    /// Heard songs that stay in front of the playing one.
    static let keptHeard = 100
    nonisolated static let rememberedRows = 100
    /// A read that has not answered by then, or found nothing yet, is asked again at the next change.
    private static let patience = Duration.seconds(30)

    private struct Feed: Equatable {
        var source: Source
        /// What the player says the songs come from.
        var name: String
        var provider: String
        var username: String
        var place: Place
        /// The songs queued from the source last. A queue with none of them is not this one's any more.
        var lastBatch: Set<String>
        var drawn = Draws()
        /// My Library as its page showed it: every page of it sorts and filters the same songs anew.
        var order: [String] = []
        var partialOrder = false
        /// The list has nothing more.
        var ended = false
    }

    typealias GoOn = @MainActor ([DulcetTrack], _ sourceName: String) -> Void

    private var feed: Feed? { didSet { if feed != oldValue { save() } } }
    private var queue = Queue(songs: [], playing: 0)
    private var turn = 0
    private var readingSince: ContinuousClock.Instant?
    /// A song just added that the queue does not show yet.
    private var landing: String?
    private var defaults: UserDefaults?

    var isFeeding: Bool { feed.map { !$0.ended } ?? false }
    var isFed: Bool { feed != nil }
    var provider: String? { feed?.provider }

    func pause() { endRead() }

    /// Called after the queue was handed `tracks`, which end at `place` in their list.
    func begin(_ source: Source, named name: String, queued tracks: [DulcetTrack], endingAt place: Place = Place(),
               inOrder order: [String] = [], in session: DulcetLibrarySession) {
        stop()
        guard !tracks.isEmpty, let account = session.account else { return }
        let ids = tracks.map(\.id.rawID)
        feed = Feed(source: source, name: name, provider: account.providerInstanceID, username: account.username,
                    place: place, lastBatch: Set(ids), drawn: Draws(source.remembersDraws ? ids : []), order: order)
    }

    /// Another queue was started, this one was cleared, or its account is being removed.
    func stop() {
        endRead()
        feed = nil
        queue = Queue(songs: [], playing: 0)
    }

    /// The queue changed; `goOn` adds songs to it, and is not called before this returns.
    func queueChanged(_ queue: Queue, in session: DulcetLibrarySession, goOn: @escaping GoOn) {
        self.queue = queue
        guard let feed, let account = session.account else { return }
        guard account.providerInstanceID == feed.provider, account.username == feed.username else { return stop() }
        guard isThisQueue else { return }
        if let landing, queue.songs.contains(where: { $0.rawID == landing }) { endRead() }
        guard queue.songs.count - queue.playing - 1 <= Self.lowWater, !queue.stopsAtEnd, !feed.ended || queue.repeatsAll else { return }
        if let readingSince, readingSince.duration(to: .now) < Self.patience { return }
        endRead()
        readingSince = .now
        read(in: session, turn: turn, goOn: goOn)
    }

    private var isThisQueue: Bool {
        guard let feed else { return false }
        return queue.songs.contains { $0.providerInstanceID == feed.provider && feed.lastBatch.contains($0.rawID) }
    }

    // MARK: Reading on

    private func read(in session: DulcetLibrarySession, turn mine: Int, goOn: @escaping GoOn) {
        guard turn == mine, let feed else { return }
        switch feed.source {
        case .shuffle:
            draw(attempt: 1, in: session, turn: mine, goOn: goOn)
        case .myLibrary:
            readMyLibrary(feed.order, from: feed.place, in: session, turn: mine, goOn: goOn)
        case let .songs(query):
            readOn(query, count: Self.songBatch, in: session, turn: mine) { [weak self] run in
                let tracks = run.items.compactMap(\.playableTrack)
                let songs = feed.source.remembersDraws ? feed.drawn.newSongs(tracks) : tracks
                self?.take(songs, of: run, in: session, turn: mine, goOn: goOn)
            }
        case let .albums(query):
            readOn(query, count: Self.albumBatch, in: session, turn: mine) { [weak self] run in
                self?.readSongs(ofAlbumsIn: run, in: session, turn: mine, goOn: goOn)
            }
        }
    }

    /// Nothing is said while there is nothing to go on with now: the next change asks again.
    private func readOn(_ query: DulcetLibraryQuery, count: Int, in session: DulcetLibrarySession, turn mine: Int,
                        completion: @escaping @MainActor (DulcetListRun) -> Void) {
        guard let place = feed?.place else { return }
        session.reader?.readOn(query, after: place.passed.reversed(), offset: place.offset, count: count,
                               sort: place.sort, filter: place.filter) { [weak self] run in
            guard let run, self?.turn == mine else { return }
            completion(run)
        }
    }

    private func take(_ songs: [DulcetTrack], of run: DulcetListRun, in session: DulcetLibrarySession, turn mine: Int, goOn: @escaping GoOn) {
        guard turn == mine else { return }
        if !songs.isEmpty {
            add(songs, in: session, goOn: goOn) {
                $0.place.move(past: run.passed, to: run.nextOffset)
                if $0.source.remembersDraws { $0.drawn.append(songs.map(\.id.rawID)) }
            }
        } else if session.serverAnswers {
            // Without the server, what comes next may play later.
            if run.ends { end(in: session, goOn: goOn) } else { feed?.place.move(past: run.passed, to: run.nextOffset) }
        }
    }

    private func readSongs(ofAlbumsIn run: DulcetListRun, in session: DulcetLibrarySession, turn mine: Int, goOn: @escaping GoOn) {
        // A list in order of play puts an album just heard back at its top.
        let heard = Set(feed?.place.passed ?? [])
        let queries = run.items.filter { !heard.contains($0.id.rawID) }.compactMap(\.trackListQuery)
        guard !queries.isEmpty else { return take([], of: run, in: session, turn: mine, goOn: goOn) }
        var read: [Int: [DulcetTrack]] = [:]
        var failed = false
        for (position, album) in queries.enumerated() {
            session.resolveTracks(of: album) { [weak self] songs, window in
                read[position] = songs
                // An album that could not be read is not passed over.
                if window.itemsState != .present { failed = true }
                guard read.count == queries.count, !failed else { return }
                self?.take(queries.indices.flatMap { read[$0] ?? [] }, of: run, in: session, turn: mine, goOn: goOn)
            }
        }
    }

    private func readMyLibrary(_ order: [String], from place: Place, in session: DulcetLibrarySession, turn mine: Int, goOn: @escaping GoOn) {
        var all = session.myLibrary.songs
        if !order.isEmpty {
            let songs = Dictionary(session.myLibrary.unfilteredSongs.map { ($0.id.rawID, $0) }, uniquingKeysWith: { first, _ in first })
            // One taken out since keeps no place, so where the queue is comes from the songs still here.
            all = order.compactMap { songs[$0] }
            if feed?.partialOrder == true, let last = all.last {
                let library = session.myLibrary.unfilteredSongs
                if let end = library.firstIndex(where: { $0.id == last.id }) {
                    let saved = Set(order)
                    all += library[(end + 1)...].filter { !saved.contains($0.id.rawID) }
                }
            }
        }
        let places = Dictionary(all.enumerated().map { ($1.id.rawID, $0) }, uniquingKeysWith: { first, _ in first })
        // A library still being read has none of them yet.
        guard !all.isEmpty, let from = place.passed.isEmpty ? 0 : place.passed.reversed().lazy.compactMap({ places[$0] }).first.map({ $0 + 1 })
        else { return }
        var songs: [DulcetTrack] = []
        var next = from
        while next < all.count, songs.count < Self.songBatch {
            if let track = all[next].playableTrack, !all[next].isUnavailableOffline, track.availability == .playable { songs.append(track) }
            next += 1
        }
        take(songs, of: DulcetListRun(items: [], passed: all[from..<next].map(\.id.rawID), nextOffset: next, ends: next == all.count),
             in: session, turn: mine, goOn: goOn)
    }

    private func draw(attempt: Int, in session: DulcetLibrarySession, turn mine: Int, goOn: @escaping GoOn) {
        let online = session.serverAnswers
        session.resolveTracks(of: online ? .shuffleSongs : .downloaded, waitForFresh: online) { [weak self] tracks, window in
            guard let self, self.turn == mine, let feed = self.feed, !online || window.freshness == .live else { return }
            let new = feed.drawn.newSongs(online ? tracks : tracks.shuffled()).prefix(Self.songBatch)
            if !new.isEmpty {
                self.add(Array(new), in: session, goOn: goOn) { $0.drawn.append(new.map(\.id.rawID)) }
            } else if online, attempt < Self.emptyDraws {
                // Not from inside the answer to the read before.
                Task { @MainActor in self.draw(attempt: attempt + 1, in: session, turn: mine, goOn: goOn) }
            } else if online {
                self.end(in: session, goOn: goOn)
            }
        }
    }

    private func add(_ tracks: [DulcetTrack], in session: DulcetLibrarySession, goOn: @escaping GoOn, moving: (inout Feed) -> Void) {
        // The answer may come after the queue became another one, or the person signed out.
        guard var feed, isThisQueue, session.account?.providerInstanceID == feed.provider, !queue.stopsAtEnd else { return }
        moving(&feed)
        // The ones before stay, because these are in the queue only once it has taken them.
        feed.lastBatch = feed.lastBatch.intersection(queue.songs.map(\.rawID)).union(tracks.map(\.id.rawID))
        feed.ended = false
        endRead()
        readingSince = .now
        let asked = turn
        // Advance only when handing the batch to the player. Removal can pause us before then.
        Task { @MainActor [weak self] in
            guard let self, self.turn == asked else { return }
            self.feed = feed
            self.landing = tracks.last?.id.rawID
            goOn(tracks, feed.name)
        }
    }

    /// Nothing comes after the queue's last song. Repeat plays the list again from its top, which the
    /// queue itself may not reach back to.
    private func end(in session: DulcetLibrarySession, goOn: @escaping GoOn) {
        guard var feed else { return }
        endRead()
        guard queue.repeatsAll, !(feed.place.passed.isEmpty && feed.drawn.recent.isEmpty) else {
            feed.ended = true
            self.feed = feed
            return
        }
        feed.place.returnToTop()
        if feed.partialOrder {
            feed.order = []
            feed.partialOrder = false
        }
        feed.drawn = Draws()
        self.feed = feed
        readingSince = .now
        let again = turn
        Task { @MainActor [weak self] in self?.read(in: session, turn: again, goOn: goOn) }
    }

    private func endRead() {
        turn += 1
        readingSince = nil
        landing = nil
    }
}

extension DulcetLibraryQuery {
    /// The page whose sort and filter this list follows.
    var category: String? {
        switch request.kind {
        case "songs": "songs"
        case "albumList": "albums"
        default: nil
        }
    }
}

// MARK: - Across a restart

extension DulcetQueueFeeder {
    private static let key = "dulcet.queue.feed"
    /// A long evening's draws stay a small setting.
    nonisolated private static let storedDraws = 5_000

    /// Keep recent draws exactly. A fixed-size Bloom filter for older ones can skip a new
    /// draw in a very long run, but never lets a song through twice after a restart.
    private struct Draws: Equatable {
        private static let byteCount = 128 * 1024
        var recent: [String] = []
        var earlier = Data()

        init(_ ids: [String] = [], earlier: Data? = nil) {
            if let earlier, earlier.count == Self.byteCount { self.earlier = earlier }
            append(ids)
        }

        mutating func append(_ ids: [String]) {
            recent += ids
            let excess = recent.count - DulcetQueueFeeder.storedDraws
            guard excess > 0 else { return }
            if earlier.isEmpty { earlier = Data(count: Self.byteCount) }
            for id in recent.prefix(excess) {
                for bit in bits(id) { earlier[bit / 8] |= 1 << (bit % 8) }
            }
            recent.removeFirst(excess)
        }

        func newSongs(_ tracks: [DulcetTrack]) -> [DulcetTrack] {
            var drawn = Set(recent)
            return tracks.filter { drawn.insert($0.id.rawID).inserted && !heardEarlier($0.id.rawID) }
        }

        private func heardEarlier(_ id: String) -> Bool {
            !earlier.isEmpty && bits(id).allSatisfy { earlier[$0 / 8] & (1 << ($0 % 8)) != 0 }
        }

        private func bits(_ id: String) -> [Int] {
            let digest = Array(SHA256.hash(data: Data(id.utf8)))
            return stride(from: 0, to: 24, by: 3).map { i in
                let index = Int(digest[i]) << 16 | Int(digest[i + 1]) << 8 | Int(digest[i + 2])
                return index % (Self.byteCount * 8)
            }
        }
    }

    private struct Stored: Codable {
        var kind: String
        var list: String?
        var detail: String?
        var name: String
        var provider: String
        var username: String
        var place: Place
        var lastBatch: [String]
        var drawn: [String]
        var earlier: Data?
        var order: [String]?
        var partialOrder: Bool?
        var ended: Bool
    }

    /// Goes on with the queue the app had when it was last open, and keeps later ones in `defaults`.
    func remember(in defaults: UserDefaults) {
        self.defaults = defaults
        // A stop while the phone was locked supersedes even a feed we couldn't read yet.
        guard feed == nil, turn == 0, let data = defaults.data(forKey: Self.key),
              let stored = try? JSONDecoder().decode(Stored.self, from: data),
              let source = Self.source(stored) else { return }
        feed = Feed(source: source, name: stored.name, provider: stored.provider, username: stored.username, place: stored.place,
                    lastBatch: Set(stored.lastBatch), drawn: Draws(stored.drawn, earlier: stored.earlier),
                    order: stored.order ?? [],
                    partialOrder: stored.partialOrder ?? false, ended: stored.ended)
    }

    private func save() {
        guard let defaults else { return }
        guard let feed else { return defaults.removeObject(forKey: Self.key) }
        var stored = Stored(kind: "shuffle", name: feed.name, provider: feed.provider, username: feed.username, place: feed.place,
                            lastBatch: feed.lastBatch.sorted(), drawn: feed.drawn.recent,
                            earlier: feed.drawn.earlier.isEmpty ? nil : feed.drawn.earlier, ended: feed.ended)
        switch feed.source {
        case .shuffle: break
        case .myLibrary:
            stored.kind = "myLibrary"
            // From a little before where the queue is: a whole library doesn't fit an Apple TV's settings.
            stored.partialOrder = feed.partialOrder || feed.order.count > Self.storedDraws
            if feed.order.count > Self.storedDraws {
                let here = feed.place.passed.last.flatMap { feed.order.firstIndex(of: $0) } ?? 0
                stored.order = Array(feed.order.dropFirst(max(0, here - Self.songBatch)).prefix(Self.storedDraws))
            } else {
                stored.order = feed.order
            }
        case let .songs(query):
            stored.kind = "songs"
            stored.list = query.request.kind
            stored.detail = query.request.genre
        case let .albums(query):
            stored.kind = "albums"
            stored.list = query.request.kind
            stored.detail = query.request.listType ?? query.request.genre
        }
        // A list that can't be named again is fed until the app closes.
        guard Self.source(stored) == feed.source, let data = try? JSONEncoder().encode(stored) else {
            return defaults.removeObject(forKey: Self.key)
        }
        defaults.set(data, forKey: Self.key)
    }

    private static func source(_ stored: Stored) -> Source? {
        switch (stored.kind, stored.list, stored.detail) {
        case ("shuffle", _, _): .shuffle
        case ("myLibrary", _, _): .myLibrary
        case ("songs", "songs", _): .songs(.songs)
        case let ("songs", "songs.found", text?): .songs(.songsFound(text))
        case let ("songs", "songsByGenre", genre?): .songs(.songsByGenre(genre))
        case let ("albums", "albumList", type?): DulcetAlbumListType(rawValue: type).map { .albums(.albums($0)) }
        case let ("albums", "albums.found", text?): .albums(.albumsFound(text))
        default: nil
        }
    }
}
