import Foundation

/// All external playback surfaces enter the existing store; the queue and reader keep ownership.
@MainActor
public final class DulcetSystemActions {
    public static let shared = DulcetSystemActions()
    public weak var store: DulcetPresentationStore?
    public init(store: DulcetPresentationStore? = nil) { self.store = store }
    /// What was found last, with its song: the system asks for it to be played a moment later, by its token.
    var lastFound: DulcetSpokenMatch?

    public enum Failure: LocalizedError {
        case connect, nothingPlaying, notFound, noFavourites, ambiguous, unavailable, changedAccount
        case notInLibrary(String, canRequest: Bool), alreadyHere(String), notFoundAnywhere(String), notRequestable(String), requestFailed(String)
        public var errorDescription: String? {
            switch self {
            case .connect: "Open Dulcet and connect your music server first."
            case .nothingPlaying: "There is no song in the current queue."
            case .notFound: "I couldn't find that in your music."
            case .noFavourites: "You don't have any favorites yet."
            case .ambiguous: "Several items have that name. Choose one in Dulcet."
            case .unavailable: "That music or action is unavailable right now. Open Dulcet to try again."
            case .changedAccount: "The active account changed. Try again."
            case let .notInLibrary(title, canRequest): "“\(title)” isn't in your library.\(canRequest ? " You can request it." : "")"
            case let .alreadyHere(title): "“\(title)” is already on your server."
            case let .notFoundAnywhere(title): "“\(title)” was requested, but it couldn't be found."
            case let .notRequestable(title): "Your server doesn't take a request for “\(title)”."
            case let .requestFailed(title): "“\(title)” couldn't be requested. Try again."
            }
        }
    }

    public func transport(_ command: DulcetPlaybackControlIntent) async throws {
        _ = try await readySession()
        guard let store else { throw Failure.connect }
        guard store.snapshot.nowPlaying != nil else { throw Failure.nothingPlaying }
        store.sendPlaybackControl(command)
    }

    public func favouriteCurrent() async throws {
        _ = try await readySession()
        guard let store, let session = store.librarySession else { throw Failure.connect }
        guard let (target, favourite) = store.playingTrackFavourite else {
            guard let track = store.snapshot.nowPlaying?.current, track.streamed != nil else { throw Failure.nothingPlaying }
            let request = DulcetPlayingRequest(store: store)
            request.follow()
            defer { request.end() }
            throw Failure.notInLibrary(track.title, canRequest: request.state == .open)
        }
        // "Add" is idempotent, unlike the lock screen's toggle.
        if !favourite, !session.setFavourite(target, favourite: true) { throw Failure.unavailable }
    }

    /// Asks for the new song that plays, as its arrow in the player does. Answers with its title.
    public func requestCurrent() async throws -> String {
        _ = try await readySession()
        guard let store else { throw Failure.connect }
        guard let track = store.snapshot.nowPlaying?.current else { throw Failure.nothingPlaying }
        guard track.streamed != nil else { throw Failure.alreadyHere(track.title) }
        let request = DulcetPlayingRequest(store: store)
        request.follow()
        defer { request.end() }
        var hasAsked = false
        for _ in 0..<80 { // Siri gives up on an answer that takes longer.
            switch request.state {
            case .asked: return track.title
            case .here: throw Failure.alreadyHere(track.title)
            case .unavailable: throw Failure.notFoundAnywhere(track.title)
            case .open where !hasAsked, .failed where !hasAsked: hasAsked = true; request.ask()
            case .failed: throw Failure.requestFailed(track.title)
            case .open, nil: break
            }
            try await Task.sleep(for: .milliseconds(50))
        }
        throw hasAsked ? Failure.requestFailed(track.title) : Failure.notRequestable(track.title)
    }

    /// `patience`: how many twentieths of a second it may take. `known`: the session, where it may still be connecting.
    public func window(_ query: DulcetLibraryQuery, minimumCount: Int = 0, patience: Int = 300, in known: DulcetLibrarySession? = nil) async throws -> DulcetLibraryWindow {
        let session = if let known { known } else { try await readySession() }
        let generation = session.readerGeneration
        var latest: DulcetLibraryWindow?
        guard let reader = session.reader else { throw Failure.connect }
        let subscription = reader.subscribeWindow(query) { latest = $0 }
        defer { subscription.close() }
        var extendedCount: Int?
        for _ in 0..<patience {
            try Task.checkCancellation()
            guard session.readerGeneration == generation else { throw Failure.changedAccount }
            if let latest {
                switch latest.freshness {
                case .live, .cached:
                    if latest.itemsState != .loading, query != .shuffleSongs || latest.freshness == .live {
                        if latest.items.count >= minimumCount || !latest.growsAtEnd { return latest }
                        if extendedCount != latest.items.count {
                            extendedCount = latest.items.count
                            subscription.setViewport(first: 0, last: max(0, latest.items.count - 1))
                            subscription.loadMore()
                        }
                    }
                case .unavailable: throw Failure.unavailable
                case .loading: break
                }
            }
            try await Task.sleep(for: .milliseconds(50))
        }
        throw Failure.unavailable
    }

    public func playPinned(provider: String, rawID: String, kind: String) async throws {
        let session = try await readySession()
        guard provider == session.account?.providerInstanceID else { throw Failure.changedAccount }
        let generation = session.readerGeneration
        let publication = try await window(.pinned)
        guard generation == session.readerGeneration else { throw Failure.changedAccount }
        guard let item = publication.items.first(where: {
            $0.id.providerInstanceID == provider && $0.id.rawID == rawID && $0.kind.rawValue == kind
                && session.libraryDepth.isPinned($0)
        }) else { throw Failure.unavailable }
        try await play(item)
    }

    public func playRecent(provider: String, rawID: String, name: String) async throws {
        let session = try await readySession()
        guard provider == session.account?.providerInstanceID else { throw Failure.changedAccount }
        let generation = session.readerGeneration
        var latest: DulcetReaderSearchPublication?
        guard let subscription = session.subscribeSearch(onPublication: { latest = $0 }) else { throw Failure.connect }
        defer { subscription.close() }
        subscription.updateQuery(name)
        for _ in 0..<300 {
            try Task.checkCancellation()
            guard generation == session.readerGeneration else { throw Failure.changedAccount }
            if let latest, latest.query == name {
                // Identity replay may use a cached ID even when a one-letter title cannot query the server.
                if let row = latest.rows.first(where: { $0.id.providerInstanceID == provider && $0.id.rawID == rawID && $0.result.kind == .track }) {
                    guard !row.isUnavailableOffline, let track = row.result.playableTrack else { throw Failure.unavailable }
                    try enqueue([track], kind: .library, name: name, id: nil)
                    return
                }
                if latest.scope != .deviceWhileServerPending || !latest.serverPending { throw Failure.unavailable }
            }
            try await Task.sleep(for: .milliseconds(50))
        }
        throw Failure.unavailable
    }

    /// Shortcuts names the kind apart from the name.
    public func play(kind: DulcetSpokenRequest.Kind, name: String) async throws {
        guard let match = try await find(name, kind: kind) else { throw Failure.notFound }
        try await play(match)
    }

    /// A song tapped in a list plays that list from there, as it does in the app: the rest of the
    /// album or playlist follows. `header` is the album, artist or playlist the list belongs to.
    public func play(_ item: DulcetReaderItem, among items: [DulcetReaderItem], of header: DulcetReaderItem?, named name: String, inSongs: Bool = false) throws {
        guard let track = item.playableTrack, !item.isUnavailableOffline else { throw Failure.unavailable }
        var tracks = items.compactMap(\.playableTrack).filter { $0.availability == .playable }
        if inSongs { tracks = tracks.songsRun(around: track) }
        guard let start = tracks.firstIndex(where: { $0.id == track.id }) else { throw Failure.unavailable }
        let kind: DulcetPlaybackQueueSourceKind = switch header?.kind {
        case .album: .album
        case .playlist: .playlist
        case .artist: .artist
        default: .library
        }
        try enqueue(tracks, kind: kind, name: header?.displayTitle ?? name, id: kind == .library ? nil : header?.id, startingAt: start)
    }

    public func play(_ item: DulcetReaderItem, shuffle: Bool = false) async throws {
        guard item.id.providerInstanceID == store?.librarySession?.account?.providerInstanceID else { throw Failure.changedAccount }
        switch item.kind {
        case .album: try await playContainer(.album(rawID: item.id.rawID), name: item.displayTitle, kind: .album, id: item.id, shuffle: shuffle)
        case .playlist: try await playContainer(.playlist(rawID: item.id.rawID), name: item.displayTitle, kind: .playlist, id: item.id, shuffle: shuffle)
        case .artist: try await playArtist(try await window(.artist(rawID: item.id.rawID)), name: item.displayTitle, id: item.id, shuffle: shuffle)
        case .track:
            guard let track = item.playableTrack, !item.isUnavailableOffline else { throw Failure.unavailable }
            try enqueue([track], kind: .library, name: item.displayTitle, id: nil)
        case .genre, .playlistFolder: throw Failure.unavailable
        }
    }

    public func shuffleLibrary() async throws {
        let session = try await readySession()
        let generation = session.readerGeneration
        for _ in 0..<100 where session.myLibrary.availability == .unknown {
            try Task.checkCancellation()
            guard session.readerGeneration == generation else { throw Failure.changedAccount }
            try await Task.sleep(for: .milliseconds(50))
        }
        if session.myLibrary.availability == .available, !session.myLibrary.songs.isEmpty {
            try enqueue(session.myLibrary.songs.filter { !$0.isUnavailableOffline }.compactMap(\.playableTrack), kind: .library, name: DulcetStrings.myLibraryTitle, id: nil, shuffle: true)
            return
        }
        guard session.myLibrary.availability != .unknown else { throw Failure.unavailable }
        try await shuffleServerLibrary()
    }

    /// All the music on the server, on and on, as Shuffle on the Songs page plays it. Without the server, what is downloaded here.
    public func shuffleServerLibrary() async throws {
        let session = try await readySession()
        if session.serverAnswers, let songs = try? await window(.shuffleSongs).playableTracks, !songs.isEmpty, let store {
            let name = store.serverSourceName(orList: DulcetStrings.librarySongs)
            try enqueue(songs, kind: .library, name: name, id: nil, shuffle: true)
            store.queueFeeder.begin(.shuffle, named: name, queued: songs, in: session)
            return
        }
        try Task.checkCancellation()
        try enqueue(try await window(.downloaded).playableTracks, kind: .library, name: DulcetStrings.libraryDownloaded, id: nil, shuffle: true)
    }

    /// Starts a station, or goes on with it where it is the one that is paused.
    public func play(_ station: DulcetRadioStation) async throws {
        _ = try await readySession()
        guard let store else { throw Failure.connect }
        if let player = store.snapshot.nowPlaying, player.stationID == station.key {
            if !player.isPlaying { store.sendPlaybackControl(.play) }
            return
        }
        let starter = DulcetStationStarter.shared
        starter.play(station, store: store)
        while starter.startingID == station.key { try await Task.sleep(for: .milliseconds(50)) }
        for _ in 0..<20 where store.snapshot.nowPlaying?.stationID != station.key { try await Task.sleep(for: .milliseconds(50)) }
        guard store.snapshot.nowPlaying?.stationID == station.key else { throw Failure.unavailable }
    }

    public func playFavourites(shuffle: Bool = false) async throws {
        let publication = try await window(.favourites)
        guard !publication.items.isEmpty else { throw Failure.noFavourites }
        try enqueue(publication.playableTracks, kind: .library, name: DulcetStrings.readerFavorites, id: nil, shuffle: shuffle)
    }

    public func addCurrent(toPlaylist name: String) async throws {
        guard let track = store?.snapshot.nowPlaying?.current else { throw Failure.nothingPlaying }
        let list = try await window(.playlists)
        let matches = list.items.filter { $0.editable && Self.sameName($0.title ?? "", name) }
        guard matches.count == 1, let playlist = matches.first else {
            throw matches.isEmpty ? Failure.notFound : Failure.ambiguous
        }
        guard track.id.providerInstanceID == store?.librarySession?.account?.providerInstanceID,
              let editor = store?.librarySession?.playlists else { throw Failure.changedAccount }
        var outcome: DulcetPlaylistEditResult?
        editor.perform(.append(playlistID: playlist.id.rawID, songs: [track.id.rawID])) { outcome = $0 }
        for _ in 0..<200 {
            try Task.checkCancellation()
            guard track.id.providerInstanceID == store?.librarySession?.account?.providerInstanceID else { throw Failure.changedAccount }
            if let outcome {
                guard outcome.record == .pending || outcome.record == .unchanged else { throw Failure.unavailable }
                return
            }
            try await Task.sleep(for: .milliseconds(50))
        }
        throw Failure.unavailable
    }

    /// With a `patience` the session is handed over once that is over, connected or not: what is on the device plays without the server.
    func readySession(patience: Int? = nil) async throws -> DulcetLibrarySession {
        var prepared = false
        for turn in 0..<200 {
            try Task.checkCancellation()
            if let store, !prepared {
                prepared = true
                store.prepareForExternalPlayback()
                if store.librarySession?.account == nil, store.snapshot.accountConnection != .connecting { throw Failure.connect }
            }
            if let session = store?.librarySession, session.reader != nil,
               store?.snapshot.accountConnection != .connecting || patience.map({ turn >= $0 }) == true { return session }
            try await Task.sleep(for: .milliseconds(50))
        }
        throw Failure.connect
    }

    func playContainer(_ query: DulcetLibraryQuery, name: String, kind: DulcetPlaybackQueueSourceKind, id: DulcetProviderItemID, shuffle: Bool = false) async throws {
        let publication = try await window(query)
        try enqueue(publication.playableTracks, kind: kind, name: name, id: id, shuffle: shuffle)
    }

    private func playArtist(_ artist: DulcetLibraryWindow, name: String, id: DulcetProviderItemID, shuffle: Bool = false) async throws {
        var tracks: [DulcetTrack] = []
        for album in artist.items where album.kind == .album {
            tracks += try await window(.album(rawID: album.id.rawID)).playableTracks
        }
        try enqueue(tracks, kind: .artist, name: name, id: id, shuffle: shuffle)
    }

    func enqueue(_ tracks: [DulcetTrack], kind: DulcetPlaybackQueueSourceKind, name: String, id: DulcetProviderItemID?, shuffle: Bool = false, startingAt start: Int = 0) throws {
        guard let store, !tracks.isEmpty else { throw Failure.unavailable }
        guard tracks.allSatisfy({ $0.id.providerInstanceID == store.librarySession?.account?.providerInstanceID }) else { throw Failure.changedAccount }
        store.playTracks(.init(tracks: tracks, sourceKind: kind, sourceID: id, sourceDisplayName: name, startIndex: shuffle ? nil : start, shuffle: shuffle))
    }

    nonisolated static func sameName(_ lhs: String, _ rhs: String) -> Bool {
        lhs.folding(options: [.caseInsensitive, .diacriticInsensitive], locale: .current)
            == rhs.trimmingCharacters(in: .whitespacesAndNewlines).folding(options: [.caseInsensitive, .diacriticInsensitive], locale: .current)
    }
}
