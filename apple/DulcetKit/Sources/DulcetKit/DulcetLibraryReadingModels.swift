import Foundation

// The reader's publications as Swift values (spec §7.1, §16.18).
//
// The core computes every rule -- freshness, coverage, playability, search scope, the overlay of a
// pending change -- and the facade hands each one across the Objective-C boundary as a closed
// vocabulary of strings. These types copy them, once, into Swift enums. Each initializer takes the
// facade's own primitive values, so the app target's copy is field-for-field forwarding and every
// decision about a word lives here, where `swift test` reaches it.
//
// A word the vocabulary does not contain never becomes a guess about the server: it becomes the
// reader's own failure (`internalFailure`), which the screens state as "something went wrong on
// this device" rather than inventing a freshness the core did not publish.

/// The reader facade's closed error vocabulary (§18.12).
public enum DulcetReaderErrorKind: String, Sendable, Hashable, CaseIterable {
    case cancelled
    case timeout
    case unreachable
    case tlsUntrusted
    case security
    case invalidCredentials
    case forbidden
    case authentication
    case `protocol`
    case serverIdentityChanged
    case serverBusy
    case notFound
    case server
    case playback
    case input
    case capability
    case internalFailure
    case closed

    /// A word outside the vocabulary is the reader's own failure, never a guessed server error.
    public init(coreName: String?) {
        self = coreName.flatMap(Self.init(rawValue:)) ?? .internalFailure
    }
}

/// Why cached content is showing (§16.14).
public enum DulcetReaderCachedReason: Sendable, Hashable {
    /// A live read is in flight.
    case revalidating
    /// The reader is offline.
    case offline
    /// The live read failed with this kind.
    case failed(DulcetReaderErrorKind)
    /// The catalog changed and no live read has landed yet.
    case stale
    /// Read live, but a "load more" or "load before" the screen owes is still to be made.
    case owed
    /// The reader itself failed.
    case internalFailure
}

/// Why a screen has nothing to show (§16.14).
public enum DulcetReaderUnavailableReason: Sendable, Hashable {
    case notCachedOffline
    case gone
    case failed(DulcetReaderErrorKind)
    case internalFailure
}

/// How current a publication is (§16.14).
public enum DulcetReaderFreshness: Sendable, Hashable {
    /// Read from the server in this session under the current epoch.
    case live
    /// Nothing cached, and a live read is in flight: the only state that may show a spinner.
    case loading
    /// Served from what this device has seen. `asOf` is the wall clock of that live read, or nil
    /// when its age is unknown.
    case cached(DulcetReaderCachedReason, asOf: Date?)
    /// Nothing cached and nothing can be read.
    case unavailable(DulcetReaderUnavailableReason)

    public init(kind: String, reason: String?, errorKind: String?, asOfEpochMillis: Int64?) {
        let error = DulcetReaderErrorKind(coreName: errorKind)
        switch kind {
        case "live":
            self = .live
        case "loading":
            self = .loading
        case "cached":
            let asOf = asOfEpochMillis.map { Date(timeIntervalSince1970: Double($0) / 1_000) }
            let cachedReason: DulcetReaderCachedReason = switch reason {
            case "revalidating": .revalidating
            case "offline": .offline
            case "failed": .failed(error)
            case "stale": .stale
            case "owed": .owed
            default: .internalFailure
            }
            self = .cached(cachedReason, asOf: asOf)
        case "unavailable":
            let unavailableReason: DulcetReaderUnavailableReason = switch reason {
            case "notCachedOffline": .notCachedOffline
            case "gone": .gone
            case "failed": .failed(error)
            default: .internalFailure
            }
            self = .unavailable(unavailableReason)
        default:
            self = .unavailable(.internalFailure)
        }
    }

    public var isLive: Bool { self == .live }

    /// The reader is not reading the server for this screen: offline, or held offline by a
    /// reconnect that failed.
    public var isOffline: Bool {
        switch self {
        case .cached(.offline, _), .unavailable(.notCachedOffline): true
        default: false
        }
    }

    /// Whether this screen offers "Try again" -- which is always the client's reconnect, never the
    /// screen's own refresh (§16.14): offline, a failure, or an extend still owed.
    public var offersRetry: Bool {
        switch self {
        case .live, .loading: false
        case let .cached(reason, _):
            switch reason {
            case .offline, .failed, .owed, .internalFailure: true
            case .revalidating, .stale: false
            }
        case let .unavailable(reason):
            switch reason {
            case .notCachedOffline, .failed, .internalFailure: true
            case .gone: false
            }
        }
    }
}

/// How much of a list the window holds, and whether it could be verified (§16.12).
public enum DulcetReaderCoverage: String, Sendable, Hashable, CaseIterable {
    case complete
    case open
    case unverifiedScanning
    case unverifiedNoEpoch
    case unverifiedChanging

    public init?(coreName: String?) {
        guard let coreName, let value = Self(rawValue: coreName) else { return nil }
        self = value
    }
}

/// Whether a track can play now (§16.14): both a badge and a filter.
public enum DulcetReaderPlayability: String, Sendable, Hashable, CaseIterable, Codable {
    case downloaded
    case streamable
    case unavailableOffline

    public init?(coreName: String?) {
        guard let coreName, let value = Self(rawValue: coreName) else { return nil }
        self = value
    }
}

public enum DulcetReaderItemsState: String, Sendable, Hashable {
    case present
    case loading
    case unavailable

    public init(coreName: String) {
        self = Self(rawValue: coreName) ?? .unavailable
    }
}

public enum DulcetReaderItemsOrder: String, Sendable, Hashable {
    case server
    /// Sorted on this device while offline, from what it has seen (§16.14).
    case localView

    public init(coreName: String) {
        self = Self(rawValue: coreName) ?? .server
    }
}

public enum DulcetReaderItemKind: String, Sendable, Hashable, CaseIterable, Codable {
    case album
    case artist
    case track
    case playlist
    case genre
    /// One of the person's folders among their playlists. The core publishes none as an item: a page makes it of the
    /// folders that come with a list (`DulcetPlaylistFolderTree`).
    case playlistFolder
}

/// What a playlist is to the person looking at it, as their server says it: whose library it is in, and
/// what they may do with it (spec §29.9). Where the server has one list, every playlist is in My Library.
public struct DulcetPlaylistStanding: Sendable, Hashable, Codable {
    /// The maker's name as people know them; the item's `owner` is the account's.
    public var ownerName: String?
    public var isOwn: Bool
    public var inMyLibrary: Bool
    public var inServerLibrary: Bool
    /// Somebody else's, which the person can keep in My Library and let go again.
    public var isKeepable: Bool
    public var mayRename: Bool
    /// May put it in the Server Library, or take it out if it is there.
    public var mayPublish: Bool
    public var mayDelete: Bool
    /// How many people are in it, the maker included; 0 for a playlist nobody shares.
    public var people: Int
    /// The first of them by name, the maker first; empty where the server doesn't say.
    public var named: [DulcetPerson]
    /// Someone shared it with the person, who hasn't opened it yet.
    public var isNew: Bool
    /// The server keeps its songs to rules.
    public var isSmart: Bool
    public var mayEditRules: Bool

    public init(ownerName: String? = nil, isOwn: Bool = false, inMyLibrary: Bool = true, inServerLibrary: Bool = false,
                isKeepable: Bool = false, mayRename: Bool = false, mayPublish: Bool = false, mayDelete: Bool = false, people: Int = 0,
                named: [DulcetPerson] = [], isNew: Bool = false, isSmart: Bool = false, mayEditRules: Bool = false) {
        self.ownerName = ownerName
        self.isOwn = isOwn
        self.inMyLibrary = inMyLibrary
        self.inServerLibrary = inServerLibrary
        self.isKeepable = isKeepable
        self.mayRename = mayRename
        self.mayPublish = mayPublish
        self.mayDelete = mayDelete
        self.people = people
        self.named = named
        self.isNew = isNew
        self.isSmart = isSmart
        self.mayEditRules = mayEditRules
    }
}

/// One entity in a publication, as the core published it -- the pending-change overlay included.
public struct DulcetReaderItem: Identifiable, Sendable, Hashable, Codable {
    public let kind: DulcetReaderItemKind
    public let id: DulcetProviderItemID
    public let title: String?
    public let artistName: String?
    public let artistID: DulcetProviderItemID?
    public let albumTitle: String?
    public let albumID: DulcetProviderItemID?
    public let year: Int?
    public let originalReleaseDate: String?
    /// This edition's own date, `YYYY-MM-DD` when the server knows the day.
    public let releaseDate: String?
    public let releaseTypes: [String]
    public let discographyGroup: String?
    public let genre: String?
    public let duration: Duration?
    public let songCount: Int?
    public let albumCount: Int?
    public let discNumber: Int?
    public let trackNumber: Int?
    public let sourceContainer: DulcetAudioContainer?
    public let artworkKey: String?
    public let owner: String?
    /// Nil when the server never said.
    public let isFavourite: Bool?
    public let rating: Int?
    public let playCount: Int64?
    /// Tracks only.
    public let playability: DulcetReaderPlayability?
    /// Whether this album's track list has been read, which is how an album with no tracks is told
    /// from one whose tracks were never read -- never `songCount` (§16.11).
    public let detailComplete: Bool
    public let metadataMissing: Bool
    /// Playlists only (§18.6): the account may edit it. False for another user's playlist, which
    /// is drawn read-only with its owner shown -- no edit affordance at all.
    public let editable: Bool
    /// Playlists only: edits made on this device the server has not yet confirmed are shown.
    public let pendingChanges: Bool
    /// Playlists only: made on this device and not yet on the server; its id is a local one.
    public let local: Bool
    public let comment: String?
    public let isPublic: Bool?
    /// Playlists only: whose library it is in, and what the person may do with it.
    public let standing: DulcetPlaylistStanding
    /// Playlists only: what the picture is made of, once its songs have been read here.
    public let covers: [DulcetArtwork]
    /// Tracks only: whether the server has a Dolby Atmos mix of this song (spec §29.4). It says
    /// nothing about what is playing.
    public let hasAtmosMix: Bool
    public let trackGainDb: Double?
    public let trackPeak: Double?
    /// Tracks only: when this account last played it, as the server last said.
    public let lastPlayed: Date?
    /// Tracks only: set for a song the server does not have.
    public let streamed: DulcetStreamedSong?
    /// Only for a song of a playlist several people share: who put it in, where the server knows.
    public let addedBy: DulcetPerson?
    public let playlistEntryKey: String?
    /// Folders only: how many playlists are in it and in its own folders.
    public let playlistCount: Int?

    /// Returns nil for a kind outside the vocabulary: the core never publishes one, and an item
    /// that cannot be named is not drawn as some other kind.
    public init?(
        kind: String,
        providerInstanceID: String,
        rawID: String,
        title: String?,
        artistName: String?,
        artistRawID: String?,
        albumTitle: String?,
        albumRawID: String?,
        year: Int?,
        genre: String?,
        durationMilliseconds: Int64?,
        songCount: Int?,
        albumCount: Int?,
        discNumber: Int?,
        trackNumber: Int?,
        sourceContainer: String?,
        artworkKey: String?,
        owner: String?,
        favourite: Bool?,
        rating: Int?,
        playCount: Int64?,
        playability: String?,
        detailComplete: Bool,
        metadataMissing: Bool,
        editable: Bool = false,
        pendingChanges: Bool = false,
        local: Bool = false,
        comment: String? = nil,
        isPublic: Bool? = nil,
        originalReleaseDate: String? = nil,
        releaseTypes: [String] = [],
        discographyGroup: String? = nil,
        releaseDate: String? = nil,
        hasAtmosMix: Bool = false,
        trackGainDb: Double? = nil,
        trackPeak: Double? = nil,
        lastPlayed: Date? = nil,
        streamed: DulcetStreamedSong? = nil,
        standing: DulcetPlaylistStanding? = nil,
        covers: [DulcetArtwork] = [],
        addedBy: DulcetPerson? = nil,
        playlistEntryKey: String? = nil,
        playlistCount: Int? = nil
    ) {
        guard let itemKind = DulcetReaderItemKind(rawValue: kind) else { return nil }
        self.kind = itemKind
        self.hasAtmosMix = hasAtmosMix
        self.trackGainDb = trackGainDb
        self.trackPeak = trackPeak
        self.lastPlayed = lastPlayed
        self.streamed = streamed
        id = DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: rawID)
        self.title = title
        self.artistName = artistName
        artistID = artistRawID.map { DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: $0) }
        self.albumTitle = albumTitle
        albumID = albumRawID.map { DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: $0) }
        self.year = year
        self.originalReleaseDate = originalReleaseDate
        self.releaseTypes = releaseTypes
        self.discographyGroup = discographyGroup
        self.releaseDate = releaseDate
        self.genre = genre
        duration = durationMilliseconds.flatMap { $0 > 0 ? .milliseconds($0) : nil }
        self.songCount = songCount
        self.albumCount = albumCount
        self.discNumber = discNumber
        self.trackNumber = trackNumber
        self.sourceContainer = sourceContainer.flatMap(DulcetAudioContainer.init(coreName:))
        self.artworkKey = artworkKey
        self.owner = owner
        isFavourite = favourite
        self.rating = rating
        self.playCount = playCount
        self.playability = DulcetReaderPlayability(coreName: playability)
        self.detailComplete = detailComplete
        self.metadataMissing = metadataMissing
        self.editable = itemKind == .playlist && editable
        self.pendingChanges = itemKind == .playlist && pendingChanges
        self.local = itemKind == .playlist && local
        self.comment = comment
        self.isPublic = isPublic
        self.standing = standing ?? .init(isOwn: self.editable, mayRename: self.editable, mayDelete: self.editable)
        self.covers = covers
        self.addedBy = addedBy
        self.playlistEntryKey = playlistEntryKey
        self.playlistCount = playlistCount
    }

    /// The covers of songs named as the core names them: track, album and picture in turn, empty where unknown.
    public static func covers(ofSongs names: [String], on server: String) -> [DulcetArtwork] {
        stride(from: 0, to: names.count - names.count % 3, by: 3).map { at in
            let album = names[at + 1], key = names[at + 2]
            return DulcetArtwork.derived(seed: names[at], serverID: server, artworkKey: key.isEmpty ? nil : key)
                .forTrack(.init(providerInstanceID: server, rawID: names[at]),
                          album: album.isEmpty ? nil : .init(providerInstanceID: server, rawID: album), artist: nil)
        }
    }

    /// An artist of whom no more is known than the photo.
    init?(artist: DulcetProviderItemID, name: String?, artworkKey: String?) {
        self.init(kind: "artist", providerInstanceID: artist.providerInstanceID, rawID: artist.rawID, title: name,
            artistName: nil, artistRawID: nil, albumTitle: nil, albumRawID: nil, year: nil, genre: nil,
            durationMilliseconds: nil, songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil,
            sourceContainer: nil, artworkKey: artworkKey, owner: nil, favourite: nil, rating: nil, playCount: nil,
            playability: nil, detailComplete: false, metadataMissing: false)
    }

    /// The name to draw. A genre's name is its id; an item whose name the server never gave says
    /// so rather than drawing an empty row.
    public var displayTitle: String {
        if let title, !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return title }
        return kind == .genre ? id.rawID : DulcetStrings.readerUntitled
    }

    public var artwork: DulcetArtwork {
        let art = DulcetArtwork.derived(seed: id.rawID, serverID: id.providerInstanceID, artworkKey: artworkKey)
        return switch kind {
        case .track: art.forTrack(id, album: albumID, artist: artistID)
        case .album: art.forAlbum(id)
        case .artist, .playlist, .genre, .playlistFolder: art
        }
    }

    /// Whether a favourite can be set on this kind (§16.20): artists, albums and tracks.
    public var favouriteTarget: DulcetFavouriteTarget? {
        let targetKind: DulcetFavouriteTargetKind
        switch kind {
        case .artist: targetKind = .artist
        case .album: targetKind = .album
        case .track: targetKind = .track
        case .playlist, .genre, .playlistFolder: return nil
        }
        return DulcetFavouriteTarget(kind: targetKind, id: id)
    }

    /// Offline, a track that cannot play is dimmed, badged and labelled (§16.14).
    public var isUnavailableOffline: Bool { playability == .unavailableOffline }

    /// What + and ✓ act on: somebody else's playlist in the Server Library.
    public var keepTarget: DulcetFavouriteTarget? {
        kind == .playlist && standing.isKeepable ? DulcetFavouriteTarget(kind: .playlist, id: id) : nil
    }

    /// The credits a track or album row can link from.
    public var credits: [DulcetCredit] {
        guard let artistName, !artistName.isEmpty else { return [] }
        let role: DulcetCreditRole = kind == .album ? .albumArtist : .artist
        return [DulcetCredit(role: role, name: artistName, id: artistID)]
    }

    /// The track the player needs, for a track the device knows how to ask the server for. Nil for
    /// anything else. An unknown duration is learned from the decoder after queueing.
    public var playableTrack: DulcetTrack? {
        track(availability: isUnavailableOffline ? .metadataOnly : .playable)
    }

    /// A known remote song can be requested even while it cannot play on this device.
    var downloadableTrack: DulcetTrack? {
        guard sourceContainer != nil else { return nil }
        return track(availability: .playable)
    }

    private func track(availability: DulcetMediaAvailability) -> DulcetTrack? {
        guard kind == .track else { return nil }
        return DulcetTrack(
            id: id,
            title: displayTitle,
            credits: credits,
            albumTitle: albumTitle,
            discNumber: discNumber,
            trackNumber: trackNumber,
            duration: duration,
            sourceContainer: sourceContainer,
            mediaSourceID: nil,
            artwork: artwork,
            availability: availability,
            isFavorite: isFavourite == true,
            albumID: albumID,
            hasAtmosMix: hasAtmosMix,
            trackGainDb: trackGainDb,
            trackPeak: trackPeak,
            streamed: streamed
        )
    }
}

/// The order the rows of Songs are in, which is not always the one chosen (§16.9): a server may list
/// its songs in an order of its own, and only a list held whole can be sorted here.
public struct DulcetSongsOrder: Sendable, Hashable {
    /// The sort the rows are in, or `server` for the server's own.
    public let shown: String
    /// Whether another sort can be chosen.
    public let choosable: Bool
    /// Every song is here, so the list does not grow.
    public let whole: Bool
    /// The orders to choose from are the server's, which has none by release date.
    public let byServer: Bool

    public init(shown: String, choosable: Bool, whole: Bool, byServer: Bool = false) {
        self.shown = shown
        self.choosable = choosable
        self.whole = whole
        self.byServer = byServer
    }
}

/// One publication of one screen (§16.18). A window publishes many times, and nothing about a
/// publication means "the open finished".
public struct DulcetLibraryWindow: Sendable, Hashable {
    public let sequence: Int
    public let freshness: DulcetReaderFreshness
    /// Lists only; for a detail screen nil, or `unverifiedScanning`.
    public let coverage: DulcetReaderCoverage?
    public let total: Int?
    /// The server position of `items[0]`. Above zero, rows precede the window that are not loaded.
    public let leadingOffset: Int
    public let atEnd: Bool
    /// A detail screen's own entity: the album, artist or playlist.
    public let header: DulcetReaderItem?
    public let items: [DulcetReaderItem]
    public let itemsState: DulcetReaderItemsState
    public let order: DulcetReaderItemsOrder
    public let anchorID: String?
    public let anchorIndex: Int?
    /// The anchor is a letter the person picked, so it goes to the top of the screen.
    public let anchorIsChosen: Bool
    /// Songs only.
    public let songsOrder: DulcetSongsOrder?
    /// Lists of the person's playlists only: what they sort them into, nil where the server keeps no folders.
    public let playlistFolders: DulcetPlaylistFolderTree?
    /// The order the rows are in, in the core's word, and those this list can be put in. Nil and none for a list with one order.
    public let listOrder: String?
    public let orders: [String]

    public init(
        sequence: Int,
        freshness: DulcetReaderFreshness,
        coverage: String?,
        total: Int?,
        leadingOffset: Int,
        atEnd: Bool = false,
        header: DulcetReaderItem?,
        items: [DulcetReaderItem],
        itemsState: String,
        order: String,
        anchorRawID: String?,
        anchorIndex: Int?,
        anchorIsChosen: Bool = false,
        songsOrder: DulcetSongsOrder? = nil,
        playlistFolders: DulcetPlaylistFolderTree? = nil,
        listOrder: String? = nil,
        orders: [String] = []
    ) {
        self.songsOrder = songsOrder
        self.playlistFolders = playlistFolders
        self.listOrder = listOrder
        self.orders = orders
        self.sequence = sequence
        self.freshness = freshness
        self.coverage = DulcetReaderCoverage(coreName: coverage)
        self.total = total
        self.atEnd = atEnd
        self.leadingOffset = max(0, leadingOffset)
        self.header = header
        self.items = items
        self.itemsState = DulcetReaderItemsState(coreName: itemsState)
        self.order = DulcetReaderItemsOrder(coreName: order)
        anchorID = anchorRawID
        self.anchorIndex = anchorIndex
        self.anchorIsChosen = anchorIsChosen
    }

    /// What a page's own file has of a shelf or an artist.
    init(stored items: [DulcetReaderItem], header: DulcetReaderItem?) {
        self.init(sequence: 0, freshness: .cached(.revalidating, asOf: nil), coverage: nil, total: nil, leadingOffset: 0,
                  header: header, items: items, itemsState: "present", order: "server", anchorRawID: nil, anchorIndex: nil)
    }

    /// The same window over other items: those of Recently Played with what was just played first.
    func showing(_ items: [DulcetReaderItem]) -> DulcetLibraryWindow {
        guard items != self.items else { return self }
        return DulcetLibraryWindow(sequence: sequence, freshness: freshness, coverage: coverage, total: total,
            leadingOffset: leadingOffset, atEnd: atEnd, header: header, items: items, itemsState: .present, order: order,
            anchorID: anchorID, anchorIndex: anchorIndex, anchorIsChosen: anchorIsChosen, songsOrder: songsOrder,
            playlistFolders: playlistFolders, listOrder: listOrder, orders: orders)
    }

    private init(sequence: Int, freshness: DulcetReaderFreshness, coverage: DulcetReaderCoverage?, total: Int?,
                 leadingOffset: Int, atEnd: Bool, header: DulcetReaderItem?, items: [DulcetReaderItem], itemsState: DulcetReaderItemsState,
                 order: DulcetReaderItemsOrder, anchorID: String?, anchorIndex: Int?, anchorIsChosen: Bool, songsOrder: DulcetSongsOrder?,
                 playlistFolders: DulcetPlaylistFolderTree?, listOrder: String?, orders: [String]) {
        self.sequence = sequence
        self.freshness = freshness
        self.coverage = coverage
        self.total = total
        self.atEnd = atEnd
        self.leadingOffset = leadingOffset
        self.header = header
        self.items = items
        self.itemsState = itemsState
        self.order = order
        self.anchorID = anchorID
        self.anchorIndex = anchorIndex
        self.anchorIsChosen = anchorIsChosen
        self.songsOrder = songsOrder
        self.playlistFolders = playlistFolders
        self.listOrder = listOrder
        self.orders = orders
    }

    /// Whether the list may still grow at its end, so a screen near its end asks for the next page:
    /// an open window, and one read while the server scans or reports no stamp, which append
    /// unguarded and say so (§16.12: refusing to append would freeze scrolling for as long as a scan
    /// runs). Not a complete window, and not one whose stamp kept moving, which waits for the next
    /// epoch reading to rebase it. The reader decides whether a page is read at all (never offline).
    public var growsAtEnd: Bool {
        if atEnd || songsOrder?.whole == true { return false }
        return switch coverage {
        case .open, .unverifiedNoEpoch: true
        // While the server scans, an album's or a playlist's own page says so too, with every song already here.
        case .unverifiedScanning: header == nil || (total ?? 0) > leadingOffset + items.count
        case .complete, .unverifiedChanging, nil: false
        }
    }

    /// How many rows the whole list has, where its rows stand at their server positions and more of
    /// them can be read. Nil where only the rows here can be shown: offline, a filtered or sorted view
    /// of this device's own, or a server that gives no total.
    var rowsInWholeList: Int? {
        guard let total, order == .server, songsOrder?.whole != true, !freshness.isOffline else { return nil }
        return max(total, leadingOffset + items.count)
    }

    /// Whether a list has nothing to draw. One of playlists can hold folders alone.
    var listsNothing: Bool { items.isEmpty && playlistFolders?.folders.isEmpty != false }

    /// Why the list can't be shown, a detail's under its header included: nothing of it is on this device.
    /// A list known to be empty has no reason.
    public var itemsUnavailable: DulcetReaderUnavailableReason? {
        switch freshness {
        case let .unavailable(reason): reason
        case .cached(.offline, _) where itemsState == .unavailable: .notCachedOffline
        case let .cached(.failed(kind), _) where itemsState == .unavailable: .failed(kind)
        case .cached(.internalFailure, _) where itemsState == .unavailable: .internalFailure
        default: nil
        }
    }

    /// Whether the screen has anything of its own to draw.
    public var hasContent: Bool { header != nil || !items.isEmpty }

    /// The tracks in this publication the player can be handed, in order.
    public var playableTracks: [DulcetTrack] {
        items.compactMap(\.playableTrack).filter { $0.availability == .playable }
    }
}

extension [DulcetReaderItem] {
    /// The playable tracks of these rows, and the tapped row's place among them.
    func playableStarting(at index: Int) -> (tracks: [DulcetTrack], startIndex: Int?) {
        var tracks: [DulcetTrack] = []
        var start: Int?
        for (offset, item) in enumerated() {
            guard let track = item.playableTrack, track.availability == .playable else { continue }
            if offset == index { start = tracks.count }
            tracks.append(track)
        }
        return (tracks, start)
    }
}

extension [DulcetTrack] {
    /// What a tap in Songs queues: the tapped song with those around it in list order, up to 100
    /// before it and 499 after (spec §14.1). Songs may hold 10,000, and every change to a queue
    /// that long is written whole.
    func songsRun(around track: DulcetTrack) -> [DulcetTrack] {
        guard let index = firstIndex(where: { $0.id == track.id }) else { return self }
        return songsRun(aroundIndex: index).tracks
    }

    func songsRun(aroundIndex index: Int) -> (tracks: [DulcetTrack], startIndex: Int) {
        guard indices.contains(index) else { return (self, 0) }
        let lower = Swift.max(0, index - 100)
        let upper = Swift.min(count, index + 500)
        return (Array(self[lower ..< upper]), index - lower)
    }
}

// MARK: - Requests

/// A `getAlbumList2` order (§16.9).
public enum DulcetAlbumListType: String, Sendable, Hashable, CaseIterable, Identifiable {
    case alphabeticalByName
    case alphabeticalByArtist
    case newest
    case recent
    case frequent
    case highest
    case starred
    case random
    case byYear

    public var id: String { rawValue }
}

/// The home screen's rows, each one subscription (CONF-86).
public enum DulcetHomeRow: String, Sendable, Hashable, CaseIterable, Identifiable {
    case recentlyAdded
    case recentlyPlayed
    case mostPlayed
    case favourites

    public var id: String { rawValue }

    /// The facade's `listType` for this row.
    public var listType: String {
        switch self {
        case .recentlyAdded: DulcetAlbumListType.newest.rawValue
        case .recentlyPlayed: DulcetAlbumListType.recent.rawValue
        case .mostPlayed: DulcetAlbumListType.frequent.rawValue
        case .favourites: "favourites"
        }
    }
}

/// Which screen to open (§16.9).
public enum DulcetLibraryQuery: Sendable, Hashable {
    case listenNow(DulcetListenNowShelf)
    case listenNowStation(DulcetProviderItemID)
    case albums(DulcetAlbumListType)
    /// Every album, in the order chosen for Albums.
    case allAlbums
    case artists
    case songs
    /// The songs and the albums the server finds for what is typed on their pages.
    case songsFound(String)
    case albumsFound(String)
    case shuffleSongs
    case downloaded
    /// Downloaded, browsed by album, artist or playlist (spec §14.5.2).
    case downloadedAlbums
    /// The same albums, the latest download first.
    case downloadedAlbumsRecent
    case downloadedArtists
    case downloadedPlaylists
    case pinned
    /// What was opened from Search on this device, the latest first.
    case recentlySearched
    case artistTopSongs(rawID: String)
    /// Artists on the server that sound like this one.
    case similarArtists(rawID: String)
    case artist(rawID: String)
    case album(rawID: String)
    /// An album as Downloaded shows it: only its songs downloaded on this device (spec §14.5.2).
    case downloadedAlbum(rawID: String)
    /// Every playlist; the filter typed on All Playlists hides nothing here.
    case playlists
    /// The playlists in one library. `isPage` is the list's own page, which alone follows what is typed there.
    case playlistsIn(DulcetLibraryPlace, isPage: Bool = false)
    case playlist(rawID: String)
    case favourites
    case genres
    case songsByGenre(String)
    case albumsByGenre(String)
    case homeRow(DulcetHomeRow)

    /// What is on this device, whichever way it is browsed.
    public var isDownloaded: Bool {
        switch self {
        case .downloaded, .downloadedAlbums, .downloadedAlbumsRecent, .downloadedArtists, .downloadedPlaylists, .downloadedAlbum: true
        default: false
        }
    }

    /// The facade request's fields, in the facade's words.
    public var request: (kind: String, rawID: String?, listType: String?, genre: String?) {
        switch self {
        case let .listenNow(shelf): ("listenNow", nil, shelf.rawValue, nil)
        case let .listenNowStation(seed): ("listenNow", seed.rawID, DulcetListenNowShelf.artistStation.rawValue, nil)
        case let .albums(type): ("albumList", nil, type.rawValue, nil)
        case .allAlbums: ("albums", nil, nil, nil)
        case .artists: ("artists", nil, nil, nil)
        case .songs: ("songs", nil, nil, nil)
        case let .songsFound(text): ("songs.found", nil, nil, text)
        case let .albumsFound(text): ("albums.found", nil, nil, text)
        case .shuffleSongs: ("shuffleSongs", nil, nil, nil)
        case .downloaded: ("downloaded", nil, nil, nil)
        case .downloadedAlbums: ("downloaded.albums", nil, nil, nil)
        case .downloadedAlbumsRecent: ("downloaded.albums.recent", nil, nil, nil)
        case .downloadedArtists: ("downloaded.artists", nil, nil, nil)
        case .downloadedPlaylists: ("downloaded.playlists", nil, nil, nil)
        case .pinned: ("pinned", nil, nil, nil)
        case .recentlySearched: ("searched", nil, nil, nil)
        case let .artistTopSongs(rawID): ("artistTopSongs", rawID, nil, nil)
        case let .similarArtists(rawID): ("similarArtists", rawID, nil, nil)
        case let .artist(rawID): ("artist", rawID, nil, nil)
        case let .album(rawID): ("album", rawID, nil, nil)
        case let .downloadedAlbum(rawID): ("album", rawID, "downloaded", nil)
        case .playlists: ("playlists", nil, nil, nil)
        case let .playlistsIn(library, isPage):
            ((library == .server ? "playlists.server" : "playlists.mine") + (isPage ? ".page" : ""), nil, nil, nil)
        case let .playlist(rawID): ("playlist", rawID, nil, nil)
        case .favourites: ("starred", nil, nil, nil)
        case .genres: ("genres", nil, nil, nil)
        case let .songsByGenre(genre): ("songsByGenre", nil, nil, genre)
        case let .albumsByGenre(genre): ("albumList", nil, "byGenre", genre)
        case let .homeRow(row): ("homeRow", nil, row.listType, nil)
        }
    }
}

// MARK: - Search

public enum DulcetReaderSearchScope: Sendable, Hashable {
    /// The server search completed and device rows were merged.
    case serverAndDevice
    /// Fewer than two characters, or the server request is in flight.
    case deviceWhileServerPending
    /// The server is unreachable; counts are what this device has seen.
    case deviceOffline(DulcetReaderSeenCounts?)
    /// The server search failed with this kind.
    case deviceServerFailed(DulcetReaderErrorKind, DulcetReaderSeenCounts?)

    public init(scope: String, errorKind: String?, seen: DulcetReaderSeenCounts?) {
        switch scope {
        case "serverAndDevice": self = .serverAndDevice
        case "deviceWhileServerPending": self = .deviceWhileServerPending
        case "deviceOffline": self = .deviceOffline(seen)
        default: self = .deviceServerFailed(DulcetReaderErrorKind(coreName: errorKind), seen)
        }
    }
}

public struct DulcetReaderSeenCounts: Sendable, Hashable {
    public let artists: Int64
    public let albums: Int64
    public let tracks: Int64

    /// Nil unless the core reported all three.
    public init?(artists: Int64?, albums: Int64?, tracks: Int64?) {
        guard let artists, let albums, let tracks else { return nil }
        self.artists = artists
        self.albums = albums
        self.tracks = tracks
    }
}

public enum DulcetReaderSearchSource: String, Sendable, Hashable {
    case server
    case device
}

public struct DulcetReaderSearchRow: Identifiable, Sendable, Hashable {
    public let result: DulcetSearchResult
    public let source: DulcetReaderSearchSource
    public let isFavourite: Bool?
    public let rating: Int?
    public let playability: DulcetReaderPlayability?
    let relevanceRank: Int?

    public var id: DulcetProviderItemID { result.id }

    public init?(
        kind: String,
        providerInstanceID: String,
        rawID: String,
        title: String,
        credits: [(role: String, name: String, rawID: String?)],
        albumTitle: String?,
        year: Int?,
        durationMilliseconds: Int64?,
        discNumber: Int?,
        trackNumber: Int?,
        sourceContainer: String?,
        mediaSourceID: String?,
        artworkKey: String?,
        source: String,
        favourite: Bool?,
        rating: Int?,
        playability: String?,
        albumRawID: String? = nil,
        relevanceRank: Int? = nil,
        hasAtmosMix: Bool = false,
        trackGainDb: Double? = nil,
        trackPeak: Double? = nil,
        lyricLine: String? = nil
    ) {
        guard let resultKind = DulcetSearchResultKind(rawValue: kind) else { return nil }
        result = DulcetSearchResult(
            id: DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: rawID),
            title: title,
            kind: resultKind,
            credits: credits.map { credit in
                DulcetCredit(
                    role: credit.role == "albumArtist" ? .albumArtist : .artist,
                    name: credit.name,
                    id: credit.rawID.map { DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: $0) }
                )
            },
            albumTitle: albumTitle,
            year: year,
            duration: durationMilliseconds.map { .milliseconds($0) },
            mediaSourceID: mediaSourceID,
            artwork: DulcetArtwork.derived(seed: rawID, serverID: providerInstanceID, artworkKey: artworkKey),
            discNumber: discNumber,
            trackNumber: trackNumber,
            sourceContainer: sourceContainer.flatMap(DulcetAudioContainer.init(coreName:)),
            albumID: albumRawID.map { DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: $0) },
            hasAtmosMix: hasAtmosMix,
            trackGainDb: trackGainDb,
            trackPeak: trackPeak,
            lyricLine: lyricLine
        )
        self.source = source == "device" ? .device : .server
        isFavourite = favourite
        self.rating = rating
        self.playability = DulcetReaderPlayability(coreName: playability)
        self.relevanceRank = relevanceRank
    }

    public var isUnavailableOffline: Bool { playability == .unavailableOffline }

    public var favouriteTarget: DulcetFavouriteTarget? {
        let kind: DulcetFavouriteTargetKind = switch result.kind {
        case .artist: .artist
        case .album: .album
        case .track: .track
        }
        return DulcetFavouriteTarget(kind: kind, id: id)
    }
}

public struct DulcetReaderSearchPublication: Sendable, Hashable {
    public let query: String
    public let sequence: Int
    public let scope: DulcetReaderSearchScope
    public let rows: [DulcetReaderSearchRow]
    let rowsByID: [DulcetSearchResult.ID: DulcetReaderSearchRow]
    /// Every row in the core's ranking, for the lists people see: `rows` keeps the order rows arrived in.
    let rankedRows: [DulcetReaderSearchRow]
    let rankedResults: [DulcetSearchResult]
    /// The place in `rows` of the core's best match for the query, or nil when none leads. The
    /// core chooses it (`topResultIndex`); the rows keep their order.
    public let topResultIndex: Int?
    /// With `.deviceWhileServerPending`: whether the server is asked at all. Some want a second letter first.
    public let serverPending: Bool

    public init(
        query: String, sequence: Int, scope: DulcetReaderSearchScope, rows: [DulcetReaderSearchRow],
        topResultIndex: Int? = nil, serverPending: Bool = true
    ) {
        self.query = query
        self.sequence = sequence
        self.scope = scope
        self.rows = rows
        self.rowsByID = Dictionary(rows.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        self.rankedRows = rows.enumerated()
            .sorted { ($0.element.relevanceRank ?? Int.max, $0.offset) < ($1.element.relevanceRank ?? Int.max, $1.offset) }
            .map(\.element)
        self.rankedResults = rankedRows.map(\.result)
        self.topResultIndex = topResultIndex
        self.serverPending = serverPending
    }

    /// The row that leads the results, when the core named one that is in `rows`.
    public var topResult: DulcetReaderSearchRow? {
        guard let topResultIndex, rows.indices.contains(topResultIndex) else { return nil }
        return rows[topResultIndex]
    }

    /// Whether `row` says it is on this device: only while the server cannot be reached, where it
    /// tells what still plays. Otherwise where a row was found is nobody's concern (§16.15).
    func marksOnDevice(_ row: DulcetReaderSearchRow) -> Bool {
        scope.isConnectionFailure && row.source == .device && !row.isUnavailableOffline
    }

    /// The lead is shown once in its own card. Remaining matches follow the core's ranking.
    var mixedResults: [DulcetSearchResult] {
        let leadID = topResult?.id
        return rankedResults.filter { $0.id != leadID }
    }
}

// MARK: - Favourites

public enum DulcetFavouriteTargetKind: String, Sendable, Hashable {
    case artist
    case album
    case track
    /// Kept in My Library; never a favourite.
    case playlist
}

public struct DulcetFavouriteTarget: Sendable, Hashable {
    public let kind: DulcetFavouriteTargetKind
    public let id: DulcetProviderItemID

    public init(kind: DulcetFavouriteTargetKind, id: DulcetProviderItemID) {
        self.kind = kind
        self.id = id
    }
}

/// How one favourite or rating change ended, or why it waits (§16.20, §18.3).
public enum DulcetFavouriteOutcomeKind: Sendable, Hashable {
    case saved
    /// Refused, or failed too often: the server's value shows again, and the person is told.
    case notSaved(DulcetReaderErrorKind)
    /// Kept unsent: the account was refused access, or the server asked to wait.
    case held(DulcetReaderErrorKind)
    /// Changed elsewhere after this device last saw it; the server's value wins.
    case superseded
    /// This device could not record it.
    case notRecorded
}

public enum DulcetFavouriteField: String, Sendable, Hashable {
    case favourite
    case rating
    case inLibrary
}

public struct DulcetFavouriteOutcome: Sendable, Hashable {
    public let kind: DulcetFavouriteOutcomeKind
    public let targetRawID: String
    public let targetKind: DulcetFavouriteTargetKind?
    public let field: DulcetFavouriteField
    /// For `saved`, the value now on the server; nil when the core did not say.
    public let value: Int?
    /// For `superseded`, the server's value, which wins (§18.3).
    public let serverValue: Int?

    public init(
        kind: String,
        targetKind: String,
        rawID: String,
        field: String,
        errorKind: String?,
        value: Int? = nil,
        serverValue: Int? = nil
    ) {
        self.value = value
        self.serverValue = serverValue
        let error = DulcetReaderErrorKind(coreName: errorKind)
        self.kind = switch kind {
        case "saved": .saved
        case "notSaved": .notSaved(error)
        case "held": .held(error)
        case "superseded": .superseded
        default: .notRecorded
        }
        targetRawID = rawID
        self.targetKind = DulcetFavouriteTargetKind(rawValue: targetKind)
        self.field = DulcetFavouriteField(rawValue: field) ?? .favourite
    }
}

// MARK: - Connection

public struct DulcetReaderConnection: Sendable, Hashable {
    /// This call read the catalog epoch. After a reconnect the reader is online and the screen
    /// was revalidated.
    public let epochKnown: Bool
    /// The server reports no scan stamp at all: stated once for the account (§16.12).
    public let serverReportsNoEpoch: Bool
    /// Changes queued as a different username, discarded by this session's binding (§16.10).
    public let discardedPendingChanges: Int64
    public let error: DulcetReaderErrorKind?

    public let revalidatesMyLibrary: Bool

    public init(epochKnown: Bool, serverReportsNoEpoch: Bool, discardedPendingChanges: Int64, errorKind: String?, revalidatesMyLibrary: Bool = false) {
        self.revalidatesMyLibrary = revalidatesMyLibrary
        self.epochKnown = epochKnown
        self.serverReportsNoEpoch = serverReportsNoEpoch
        self.discardedPendingChanges = discardedPendingChanges
        error = errorKind.map { DulcetReaderErrorKind(coreName: $0) }
    }
}

/// The changes that have not reached the server, for the sign-out offer (§14.7 step 2). `count` is
/// nil when it could not be read -- never a guessed zero, because a zero says nothing will be lost.
public struct DulcetPendingChanges: Sendable, Hashable {
    public let count: Int64?

    public init(count: Int64?) {
        self.count = count
    }
}

// MARK: - Shared helpers

public extension DulcetAudioContainer {
    /// The core's container names, as every facade sends them.
    init?(coreName: String) {
        switch coreName {
        case "Mp3": self = .mp3
        case "Mp4": self = .mp4
        case "Wav": self = .wav
        case "Flac": self = .flac
        case "Ogg": self = .ogg
        case "AdtsAac": self = .adtsAAC
        case "Other": self = .other
        default: return nil
        }
    }
}

public extension DulcetArtwork {
    internal func forTrack(_ track: DulcetProviderItemID, album: DulcetProviderItemID?, artist: DulcetProviderItemID?) -> Self {
        let server = track.providerInstanceID
        guard remoteReference == nil || remoteReference?.serverID == server else { return self }
        let albumID = album?.providerInstanceID == server ? album?.rawID : nil
        let artistID = artist?.providerInstanceID == server ? artist?.rawID : nil
        guard remoteReference?.artworkKey != nil || albumID != nil || artistID != nil else { return self }
        return .init(seed: seed, palette: palette, remoteReference: .init(serverID: server,
            artworkKey: remoteReference?.artworkKey, albumID: albumID, artistID: artistID, isSong: true))
    }

    /// An album's picture names its album, as its songs' pictures do, so that all of them end at the
    /// same cover when the server has none.
    internal func forAlbum(_ album: DulcetProviderItemID) -> Self {
        let server = album.providerInstanceID
        guard !album.rawID.isEmpty, remoteReference == nil || remoteReference?.serverID == server else { return self }
        return .init(seed: seed, palette: palette, remoteReference: .init(serverID: server,
            artworkKey: remoteReference?.artworkKey, albumID: album.rawID))
    }

    /// Artwork for an item: the server's image when it has a key, over a palette chosen from the
    /// item's id so the placeholder is stable across launches.
    static func derived(seed: String, serverID: String, artworkKey: String?) -> DulcetArtwork {
        let palettes = DulcetArtworkPalette.allCases
        let index = seed.unicodeScalars.reduce(0) { ($0 + Int($1.value)) % palettes.count }
        return DulcetArtwork(
            seed: seed,
            palette: palettes[index],
            remoteReference: artworkKey.map { DulcetArtworkReference(serverID: serverID, artworkKey: $0) }
        )
    }
}
