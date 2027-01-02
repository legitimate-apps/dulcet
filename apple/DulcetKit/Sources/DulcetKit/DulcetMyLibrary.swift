import Foundation

public enum DulcetMyLibraryAvailability: String, Sendable { case unknown, available, unavailable }
/// The two libraries: what the person added, and all the music on their server.
public enum DulcetLibraryPlace: String, Sendable, CaseIterable {
    case myLibrary, server

    var title: String {
        switch self {
        case .myLibrary: DulcetStrings.myLibraryTitle
        case .server: DulcetStrings.serverLibraryTitle
        }
    }
}
public enum DulcetMyLibrarySection: String, Sendable, CaseIterable, Identifiable {
    case recent, artists, albums, songs, playlists
    public var id: String { rawValue }
}
public enum DulcetMyLibrarySort: String, Sendable { case recentlyAdded, alphabetical }
public enum DulcetMyLibraryMembership: String, Sendable { case unknown, added, partial, notAdded }

/// How much music is on the server that this account may see.
public struct DulcetServerLibraryTotals: Equatable, Sendable {
    public var artists: Int
    public var albums: Int
    public var songs: Int
    public var genres: Int
    public var playlists: Int

    public init(artists: Int, albums: Int, songs: Int, genres: Int, playlists: Int) {
        self.artists = artists; self.albums = albums; self.songs = songs
        self.genres = genres; self.playlists = playlists
    }
}

/// Copied account publication; the core owns ordering, derived membership and pending overlays.
public struct DulcetMyLibrarySnapshot: Sendable {
    public var availability: DulcetMyLibraryAvailability
    public var syncState: String
    public var error: DulcetReaderErrorKind?
    public var lastReadAt: Date?
    public var albums: [DulcetReaderItem]
    public var artists: [DulcetReaderItem]
    public var songs: [DulcetReaderItem]
    /// Unfiltered collections when a category filter hid items; nil means `albums`/`artists`/`songs` are unfiltered.
    public var allAlbums: [DulcetReaderItem]? = nil
    public var allArtists: [DulcetReaderItem]? = nil
    public var allSongs: [DulcetReaderItem]? = nil
    public var unfilteredAlbums: [DulcetReaderItem] { allAlbums ?? albums }
    public var unfilteredArtists: [DulcetReaderItem] { allArtists ?? artists }
    public var unfilteredSongs: [DulcetReaderItem] { allSongs ?? songs }
    /// How many songs of each album are saved, by the album's id. `songs` also lists music that is only
    /// downloaded here, so counting it would call a downloaded album saved whole.
    public var savedSongCounts: [String: Int]
    /// The orders each of the three can be put in, by the core's names for them.
    public var albumOrders: [String] = []
    public var artistOrders: [String] = []
    public var songOrders: [String] = []
    /// When each album, or the newest saved song of it, was added, by the album's id. Empty where the server does not say.
    public var albumsAddedAt: [String: Date] = [:]
    /// The person has their Library show all the music on the server. What they added stays in
    /// `albums`, `artists` and `songs`, and shows again when they turn this off.
    public var showsEverything: Bool
    /// Its first read has not answered yet, so having nothing means nothing. A later read of an empty
    /// library leaves the page saying so.
    var isFillingFirst: Bool { syncState == "syncing" && lastReadAt == nil }
    /// The server keeps that choice.
    public var canChooseShows: Bool
    /// The server keeps playlists in both libraries, so each has a list of its own (spec §29.9).
    public var hasServerPlaylists: Bool
    /// This account may put playlists in the Server Library.
    public var publishesPlaylists: Bool
    /// Nil until the server has said, and from one that does not say.
    public var server: DulcetServerLibraryTotals?

    public init(availability: DulcetMyLibraryAvailability = .unknown, syncState: String = "never",
                error: DulcetReaderErrorKind? = nil, lastReadAt: Date? = nil,
                albums: [DulcetReaderItem] = [], artists: [DulcetReaderItem] = [], songs: [DulcetReaderItem] = [], savedSongCounts: [String: Int] = [:],
                showsEverything: Bool = false, canChooseShows: Bool = false,
                hasServerPlaylists: Bool = false, publishesPlaylists: Bool = false,
                server: DulcetServerLibraryTotals? = nil) {
        self.availability = availability; self.syncState = syncState
        self.error = error; self.lastReadAt = lastReadAt
        self.albums = albums; self.artists = artists; self.songs = songs
        self.savedSongCounts = savedSongCounts
        self.showsEverything = showsEverything; self.canChooseShows = canChooseShows
        self.hasServerPlaylists = hasServerPlaylists; self.publishesPlaylists = publishesPlaylists
        self.server = server
    }
}

@MainActor
public protocol DulcetMyLibraryReading: AnyObject {
    func subscribeMyLibrary(_ handler: @escaping @MainActor (DulcetMyLibrarySnapshot) -> Void) -> any DulcetLibraryReaderCancellable
    func setMyLibrarySort(_ sort: DulcetMyLibrarySort)
    func refreshMyLibrary()
    func refreshMyLibrary(completion: @escaping @MainActor (Bool) -> Void)
    func myLibraryMembership(_ target: DulcetFavouriteTarget) -> DulcetMyLibraryMembership
    func myLibraryMembership(_ target: DulcetFavouriteTarget, albumRawID: String?) -> DulcetMyLibraryMembership
    func myLibraryTrackHasOnlyAlbumMembership(_ target: DulcetFavouriteTarget, albumRawID: String?) -> Bool
    func setMyLibraryMembership(_ target: DulcetFavouriteTarget, added: Bool) -> Bool
    func setMyLibraryMembership(_ target: DulcetFavouriteTarget, added: Bool, albumRawID: String?) -> Bool
    /// Answers false when the server did not take it.
    func setMyLibraryShowsEverything(_ value: Bool, completion: @escaping @MainActor (Bool) -> Void)
}

public extension DulcetMyLibraryReading {
    func setMyLibrarySort(_ sort: DulcetMyLibrarySort) {}
    func refreshMyLibrary(completion: @escaping @MainActor (Bool) -> Void) {
        refreshMyLibrary()
        completion(false)
    }
    func myLibraryMembership(_ target: DulcetFavouriteTarget, albumRawID: String?) -> DulcetMyLibraryMembership {
        myLibraryMembership(target)
    }
    func myLibraryTrackHasOnlyAlbumMembership(_ target: DulcetFavouriteTarget, albumRawID: String?) -> Bool { false }
    func setMyLibraryShowsEverything(_ value: Bool, completion: @escaping @MainActor (Bool) -> Void) { completion(false) }
    func setMyLibraryMembership(_ target: DulcetFavouriteTarget, added: Bool, albumRawID: String?) -> Bool {
        setMyLibraryMembership(target, added: added)
    }
}

public extension DulcetLibrarySession {
    func myLibraryMembership(_ target: DulcetFavouriteTarget, albumRawID: String? = nil) -> DulcetMyLibraryMembership {
        guard account?.providerInstanceID == target.id.providerInstanceID else { return .unknown }
        return (reader as? any DulcetMyLibraryReading)?.myLibraryMembership(target, albumRawID: albumRawID) ?? .unknown
    }

    func myLibraryTrackHasOnlyAlbumMembership(_ target: DulcetFavouriteTarget, albumRawID: String?) -> Bool {
        guard target.kind == .track, account?.providerInstanceID == target.id.providerInstanceID else { return false }
        return (reader as? any DulcetMyLibraryReading)?.myLibraryTrackHasOnlyAlbumMembership(target, albumRawID: albumRawID) ?? false
    }

    /// Whether the Library holds the whole server or what the person added.
    func setMyLibraryShowsEverything(_ value: Bool, completion: @escaping @MainActor (Bool) -> Void) {
        guard myLibrary.canChooseShows, let library = reader as? any DulcetMyLibraryReading else { completion(false); return }
        library.setMyLibraryShowsEverything(value) { [weak self] accepted in
            if !accepted { self?.post(DulcetStrings.readerChangeNotRecorded) }
            completion(accepted)
        }
    }

    @discardableResult
    func toggleMyLibrary(_ target: DulcetFavouriteTarget, albumRawID: String? = nil) -> Bool {
        setMyLibraryMembership(target, added: myLibraryMembership(target, albumRawID: albumRawID) != .added, albumRawID: albumRawID)
    }

    @discardableResult
    func setMyLibraryMembership(_ target: DulcetFavouriteTarget, added: Bool, albumRawID: String? = nil) -> Bool {
        guard myLibrary.availability == .available,
              account?.providerInstanceID == target.id.providerInstanceID,
              let library = reader as? any DulcetMyLibraryReading else { return false }
        let accepted = library.setMyLibraryMembership(target, added: added, albumRawID: albumRawID)
        if !accepted { post(DulcetStrings.readerChangeNotRecorded) }
        return accepted
    }

    /// Whether these are all in My Library and can leave without taking an album along.
    internal func canRemoveFromMyLibrary(_ songs: [DulcetReaderItem]) -> Bool {
        !songs.isEmpty && songs.allSatisfy { song in
            guard let target = song.favouriteTarget else { return false }
            return myLibraryMembership(target, albumRawID: song.albumID?.rawID) == .added
                && !myLibraryTrackHasOnlyAlbumMembership(target, albumRawID: song.albumID?.rawID)
        }
    }

    internal func removeFromMyLibrary(_ songs: [DulcetReaderItem]) {
        for song in songs {
            guard let target = song.favouriteTarget,
                  setMyLibraryMembership(target, added: false, albumRawID: song.albumID?.rawID) else { return }
        }
    }
}
