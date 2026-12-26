#if (os(iOS) || os(macOS)) && canImport(MediaIntents)
import AppIntents
import DulcetKit
import Foundation
import MediaIntents

// "Play Johnny Cash in Dulcet", for a Siri with Apple Intelligence. DulcetSiriKit.swift answers the others.

/// Turns what Siri heard into the one thing to play. A single answer, so that Siri has nothing to ask back.
@available(iOS 27.0, macOS 27.0, *)
struct DulcetAudioQuery: IntentValueQuery {
    @MainActor func values(for input: AudioSearch) async throws -> [DulcetAudioItem] {
        let wish: DulcetSpokenWish = switch input.criteria {
        case let .searchQuery(words): DulcetSpokenWish(words)
        case .unspecified, .url: .anything
        @unknown default: .anything
        }
        guard case let .music(requests) = wish else { return [.songCollection(.init(wish))] }
        return try await DulcetSystemActions.shared.find(requests).map { [DulcetAudioItem($0)] } ?? []
    }
}

@available(iOS 27.0, macOS 27.0, *)
@AppIntent(schema: .audio.playAudio)
struct DulcetPlayAudioIntent: AudioPlaybackIntent {
    var audioEntity: DulcetAudioItem
    var playbackAttributes: Set<DulcetPlaybackAttribute>
    var warmupAudioQueueResult: DulcetWarmQueue?
    var queueLocation: DulcetQueuePlace?

    @MainActor func perform() async throws -> some IntentResult {
        let actions = DulcetSystemActions.shared, shuffle = playbackAttributes.contains(.shuffle)
        let isOneSong = if case .song = audioEntity { true } else { false }
        let repeats: DulcetRepeatMode? = playbackAttributes.contains(.repeat) ? (isOneSong ? .one : .all) : nil
        if let match = audioEntity.match {
            switch queueLocation {
            case .next?: try await actions.add(match, next: true)
            case .tail?: try await actions.add(match, next: false)
            case nil: try await actions.play(match, shuffle: shuffle, repeats: repeats)
            }
        } else {
            try await actions.play(audioEntity.wish, shuffle: shuffle, repeats: repeats, next: queueLocation.map { $0 == .next })
        }
        return .result()
    }
}

@available(iOS 27.0, macOS 27.0, *)
@AppIntent(schema: .audio.createStation)
struct DulcetCreateStationIntent: AudioPlaybackIntent {
    @MainActor func perform() async throws -> some IntentResult {
        try await DulcetSystemActions.shared.playSimilar()
        return .result()
    }
}

@available(iOS 27.0, macOS 27.0, *)
@AppEnum(schema: .audio.playbackAttributes)
enum DulcetPlaybackAttribute: String {
    case shuffle
    case `repeat`
    static let caseDisplayRepresentations: [Self: DisplayRepresentation] = [.shuffle: "Shuffle", .repeat: "Repeat"]
}

@available(iOS 27.0, macOS 27.0, *)
@AppEnum(schema: .audio.queueInsertionLocation)
enum DulcetQueuePlace: String {
    case next
    case tail
    static let caseDisplayRepresentations: [Self: DisplayRepresentation] = [.next: "Play Next", .tail: "Play Last"]
}

/// The schema asks for it; Dulcet's queue needs no warming up.
@available(iOS 27.0, macOS 27.0, *)
@AppEntity(schema: .audio.warmupAudioQueueResult)
struct DulcetWarmQueue {
    static let defaultQuery = WarmQueueQuery()
    let id: String
    var displayRepresentation: DisplayRepresentation { "Queue" }
    struct WarmQueueQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [DulcetWarmQueue] { [] }
        func entities(matching string: String) async throws -> [DulcetWarmQueue] { [] }
    }
}

@available(iOS 27.0, macOS 27.0, *)
@UnionValue
enum DulcetAudioItem {
    case song(DulcetSongEntity)
    case album(DulcetAlbumEntity)
    case artist(DulcetArtistEntity)
    case playlist(DulcetPlaylistEntity)
    case songCollection(DulcetSongCollectionEntity)
}

@available(iOS 27.0, macOS 27.0, *)
extension DulcetAudioItem {
    init(_ match: DulcetSpokenMatch) {
        self = switch match.kind {
        case .song: .song(.init(match))
        case .album: .album(.init(match))
        case .artist: .artist(.init(match))
        case .playlist: .playlist(.init(match))
        case .genre: .songCollection(.init(match))
        }
    }

    private var id: String {
        switch self {
        case let .song(entity): entity.id
        case let .album(entity): entity.id
        case let .artist(entity): entity.id
        case let .playlist(entity): entity.id
        case let .songCollection(entity): entity.id
        }
    }

    var match: DulcetSpokenMatch? { DulcetSpokenMatch(token: id) }

    /// Only for a collection that is no genre.
    var wish: DulcetSpokenWish {
        switch id {
        case "library": .library
        case "favourites": .favourites
        case "similar": .similar
        default: .anything
        }
    }
}

@available(iOS 27.0, macOS 27.0, *)
@AppEntity(schema: .audio.song)
struct DulcetSongEntity {
    static let defaultQuery = SongQuery()
    let id: String
    var title: String
    var artistName: String
    var composerName: String?
    var albumTitle: String?
    var artists: [DulcetArtistEntity]
    var album: DulcetAlbumEntity?
    var composers: [DulcetArtistEntity]
    var internationalStandardRecordingCode: String?
    var displayRepresentation: DisplayRepresentation { .init(title: "\(title)", subtitle: "\(artistName)") }

    init(_ match: DulcetSpokenMatch) {
        id = match.token
        title = match.title
        artistName = match.artist ?? ""
        albumTitle = match.album
        artists = []
        composers = []
    }

    struct SongQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [DulcetSongEntity] {
            identifiers.compactMap { DulcetSpokenMatch(token: $0) }.map(DulcetSongEntity.init)
        }

        @MainActor func entities(matching string: String) async throws -> [DulcetSongEntity] {
            try await DulcetSystemActions.shared.find(string, kind: .song).map { [DulcetSongEntity($0)] } ?? []
        }
    }
}

@available(iOS 27.0, macOS 27.0, *)
@AppEntity(schema: .audio.album)
struct DulcetAlbumEntity {
    static let defaultQuery = AlbumQuery()
    let id: String
    var title: String
    var artistName: String
    var artists: [DulcetArtistEntity]
    var universalProductCode: String?
    var displayRepresentation: DisplayRepresentation { .init(title: "\(title)", subtitle: "\(artistName)") }

    init(_ match: DulcetSpokenMatch) {
        id = match.token
        title = match.title
        artistName = match.artist ?? ""
        artists = []
    }

    struct AlbumQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [DulcetAlbumEntity] {
            identifiers.compactMap { DulcetSpokenMatch(token: $0) }.map(DulcetAlbumEntity.init)
        }

        @MainActor func entities(matching string: String) async throws -> [DulcetAlbumEntity] {
            try await DulcetSystemActions.shared.find(string, kind: .album).map { [DulcetAlbumEntity($0)] } ?? []
        }
    }
}

@available(iOS 27.0, macOS 27.0, *)
@AppEntity(schema: .audio.artist)
struct DulcetArtistEntity {
    static let defaultQuery = ArtistQuery()
    let id: String
    var name: String
    var displayRepresentation: DisplayRepresentation { .init(title: "\(name)") }

    init(_ match: DulcetSpokenMatch) {
        id = match.token
        name = match.title
    }

    struct ArtistQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [DulcetArtistEntity] {
            identifiers.compactMap { DulcetSpokenMatch(token: $0) }.map(DulcetArtistEntity.init)
        }

        @MainActor func entities(matching string: String) async throws -> [DulcetArtistEntity] {
            try await DulcetSystemActions.shared.find(string, kind: .artist).map { [DulcetArtistEntity($0)] } ?? []
        }
    }
}

@available(iOS 27.0, macOS 27.0, *)
@UnionValue
enum DulcetPlaylistOwner {
    case person(IntentPerson)
    case name(String)
}

@available(iOS 27.0, macOS 27.0, *)
@AppEntity(schema: .audio.playlist)
struct DulcetPlaylistEntity {
    static let defaultQuery = PlaylistQuery()
    let id: String
    var title: String
    var owner: DulcetPlaylistOwner?
    var createdByMe: Bool?
    var curatedForMe: Bool?
    var displayRepresentation: DisplayRepresentation { .init(title: "\(title)") }

    init(_ match: DulcetSpokenMatch) {
        id = match.token
        title = match.title
    }

    struct PlaylistQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [DulcetPlaylistEntity] {
            identifiers.compactMap { DulcetSpokenMatch(token: $0) }.map(DulcetPlaylistEntity.init)
        }

        @MainActor func entities(matching string: String) async throws -> [DulcetPlaylistEntity] {
            try await DulcetSystemActions.shared.find(string, kind: .playlist).map { [DulcetPlaylistEntity($0)] } ?? []
        }
    }
}

/// A genre, the favorites, the library, or whatever comes.
@available(iOS 27.0, macOS 27.0, *)
@AppEntity(schema: .audio.songCollection)
struct DulcetSongCollectionEntity {
    static let defaultQuery = CollectionQuery()
    let id: String
    var title: String?
    var displayRepresentation: DisplayRepresentation { .init(title: "\(title ?? "Music")") }

    init(_ match: DulcetSpokenMatch) {
        id = match.token
        title = match.title
    }

    init(_ wish: DulcetSpokenWish) {
        switch wish {
        case .library: (id, title) = ("library", "My Library")
        case .favourites: (id, title) = ("favourites", "Favorites")
        case .similar: (id, title) = ("similar", "Similar Songs")
        case .anything, .music: (id, title) = ("anything", "Music")
        }
    }

    struct CollectionQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [DulcetSongCollectionEntity] {
            identifiers.map { id in
                switch id {
                case "library": .init(.library)
                case "favourites": .init(.favourites)
                case "similar": .init(.similar)
                default: DulcetSpokenMatch(token: id).map { .init($0) } ?? .init(.anything)
                }
            }
        }

        @MainActor func entities(matching string: String) async throws -> [DulcetSongCollectionEntity] {
            let wish = DulcetSpokenWish(string)
            guard case .music = wish else { return [.init(wish)] }
            return try await DulcetSystemActions.shared.find(string, kind: .genre).map { [.init($0)] } ?? []
        }
    }
}
#endif
