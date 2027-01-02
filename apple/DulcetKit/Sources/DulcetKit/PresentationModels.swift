import Foundation

public enum DulcetPresentationState: String, CaseIterable, Identifiable, Sendable {
    case accountConnectIdle = "account-connect-idle"
    case accountConnectEmpty = "account-connect-empty"
    case accountConnecting = "account-connecting"
    case accountConnected = "account-connected"
    case accountRemoving = "account-removing"
    case accountRemovalError = "account-removal-error"
    case accountSavedDisconnected = "account-saved-disconnected"
    case accountErrorInput = "account-error-input"
    case accountErrorTransport = "account-error-transport"
    case accountErrorSecurity = "account-error-security"
    case accountErrorProtocol = "account-error-protocol"
    case accountErrorServer = "account-error-server"
    case accountErrorAuthentication = "account-error-authentication"
    case accountErrorCapability = "account-error-capability"
    case accountErrorPersistence = "account-error-persistence"
    case emptyLibraryNoAccount = "empty-library-no-account"
    case emptyLibraryConnected = "empty-library-connected"
    case libraryLoading = "library-loading"
    case libraryError = "library-error"
    case libraryBrowse = "library-browse"
    case albumDetailMultiDisc = "album-detail-multi-disc"
    case artistDetail = "artist-detail"
    case nowPlaying = "now-playing"
    case nowPlayingPreparing = "now-playing-preparing"
    case nowPlayingFailed = "now-playing-failed"
    case nowPlayingUnavailable = "now-playing-unavailable"
    case searchIdle = "search-idle"
    case searchLoading = "search-loading"
    case searchResults = "search-results"
    case searchEmpty = "search-empty"
    case searchError = "search-error"
    case tlsUntrusted = "error-tls-untrusted"
    case tlsUntrustedPopulatedForm = "error-tls-untrusted-populated-form"
    case offlineMetadataOnly = "offline-metadata-only"

    public var id: String { rawValue }
}

public enum DulcetSidebarDestination: String, CaseIterable, Identifiable, Sendable {
    case listenNow
    case library
    case browse
    /// Stations made from the server's music (§29.4). Not on Apple TV.
    case radio
    case search
    case nowPlaying
    case settings

    public var id: String { rawValue }
}

public enum DulcetConnectivity: Sendable, Hashable {
    case online(serverName: String)
    case disconnected(serverName: String)
    case connectionFailed(DulcetConnectionFailure)
    case offline(lastSyncedDescription: String)
    case unavailable
}

public enum DulcetConnectionFailure: Sendable, Hashable {
    case tlsUntrusted(DulcetTLSFailure)
    case account(DulcetAccountFailurePresentation)

    var isAnotherServer: Bool {
        if case let .account(failure) = self { return failure.kind == .serverIdentityChanged }
        return false
    }

    public var serverName: String {
        switch self {
        case let .tlsUntrusted(failure): failure.serverName
        case let .account(failure): failure.serverName
        }
    }
}

public struct DulcetAccountConnectRequest: Sendable, Hashable,
    CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let serverURL: String
    public let username: String
    public let password: String
    public let allowLocalHTTP: Bool

    public init(
        serverURL: String,
        username: String,
        password: String,
        allowLocalHTTP: Bool
    ) {
        self.serverURL = serverURL
        self.username = username
        self.password = password
        self.allowLocalHTTP = allowLocalHTTP
    }

    public static let empty = DulcetAccountConnectRequest(
        serverURL: "",
        username: "",
        password: "",
        allowLocalHTTP: false
    )

    public var description: String {
        "DulcetAccountConnectRequest(<redacted>)"
    }

    public var debugDescription: String { description }

    public var customMirror: Mirror {
        Mirror(
            self,
            children: [("accountConnectRequest", "<redacted>" as Any)],
            displayStyle: .struct
        )
    }
}

public struct DulcetConnectedAccountSummary: Sendable, Hashable {
    public let serverName: String
    public let normalizedServerURL: String
    public let canonicalUsername: String?
    public let serverIdentity: String
    public let canDownload: Bool?

    /// Prepended once to what was typed, when it was accepted as a player's key and not as a password.
    public let passwordPrefix: String

    public init(serverName: String, normalizedServerURL: String, canonicalUsername: String? = nil, serverIdentity: String = "",
                canDownload: Bool? = nil, passwordPrefix: String = "") {
        self.passwordPrefix = passwordPrefix
        self.serverName = serverName
        self.normalizedServerURL = normalizedServerURL
        self.canonicalUsername = canonicalUsername
        self.canDownload = canDownload
        self.serverIdentity = serverIdentity
    }
}

public enum DulcetAccountErrorFamily: String, CaseIterable, Sendable, Hashable {
    case input
    case transport
    case security
    case `protocol`
    case server
    case authentication
    case capability
    case persistence
}

public enum DulcetAccountFailureKind: String, CaseIterable, Sendable, Hashable {
    case invalidServerURL
    case transportUnreachable
    case transportTimeout
    case transportCancelled
    /// The system's local-network privacy stopped the connection: access was refused, or the
    /// person has not yet answered the prompt asking for it.
    case localNetworkAccessDenied
    case tlsUntrusted
    case localNetworkPolicyRejected
    case redirectRejected
    case malformedEnvelope
    case serverIdentityChanged
    case incompatibleProtocol
    case notASubsonicServer
    case responseTooLarge
    case knownServerError
    case unknownServerError
    case invalidCredentials
    /// Somebody removed this device from the account's list, and the server it knows said so.
    case deviceRemoved
    case tokenAuthenticationUnsupported
    case forbidden
    case unsupportedAuthenticationChallenge
    case crossOriginRedirectRejected
    case capabilityUnsupported
    case credentialPersistenceFailed
    /// Local library or server-identity data could not be read or updated.
    case localPersistenceFailed
    /// A kind the core named that this build has no copy for. Never sent by the core on purpose;
    /// it is what ``init(coreKind:)`` answers for a name it does not know.
    case unrecognizedFailure

    /// The kind the core named, or ``unrecognizedFailure`` for a name this build does not know, so
    /// a kind added to the core before its copy exists shows a generic failure instead of ending
    /// the process or borrowing another kind's explanation.
    public init(coreKind: String) {
        self = DulcetAccountFailureKind(rawValue: coreKind) ?? .unrecognizedFailure
    }

    public var family: DulcetAccountErrorFamily {
        switch self {
        case .invalidServerURL:
            .input
        case .transportUnreachable, .transportTimeout, .transportCancelled,
             .localNetworkAccessDenied:
            .transport
        case .tlsUntrusted, .localNetworkPolicyRejected, .redirectRejected:
            .security
        case .malformedEnvelope, .serverIdentityChanged, .incompatibleProtocol, .notASubsonicServer, .responseTooLarge:
            .protocol
        case .knownServerError, .unknownServerError, .unrecognizedFailure:
            .server
        case .invalidCredentials, .deviceRemoved, .tokenAuthenticationUnsupported, .forbidden,
             .unsupportedAuthenticationChallenge, .crossOriginRedirectRejected:
            .authentication
        case .capabilityUnsupported:
            .capability
        case .credentialPersistenceFailed, .localPersistenceFailed:
            .persistence
        }
    }
}

public struct DulcetAccountFailurePresentation: Sendable, Hashable {
    public let kind: DulcetAccountFailureKind
    public let serverName: String
    public let title: String
    public let message: String
    public let recovery: String
    public let targetHost: String?
    /// Nil means this failure waits for a person or lifecycle event, never a timer.
    public let automaticRetryFloor: Duration?
    /// Nothing speaks HTTPS at the typed home address, but music answers here without encryption. A person decides.
    public let plainHTTPAddress: String?

    public init(
        kind: DulcetAccountFailureKind,
        serverName: String,
        title: String,
        message: String,
        recovery: String,
        targetHost: String? = nil,
        automaticRetryFloor: Duration? = nil,
        plainHTTPAddress: String? = nil
    ) {
        self.automaticRetryFloor = automaticRetryFloor
        self.plainHTTPAddress = plainHTTPAddress
        self.kind = kind
        self.serverName = serverName
        self.title = title
        self.message = message
        self.recovery = recovery
        self.targetHost = targetHost
    }
}

public enum DulcetAccountConnectOutcome: Sendable, Hashable {
    case connected(DulcetConnectedAccountSummary)
    case failed(DulcetAccountFailurePresentation)
}

public extension DulcetAccountConnectionStatus {
    var isConnected: Bool {
        if case .connected = self { return true }
        return false
    }
}

public enum DulcetAccountConnectionStatus: Sendable, Hashable {
    case idle
    case saved(serverName: String)
    case connecting
    case connected(DulcetConnectedAccountSummary)
    case failed(DulcetAccountFailurePresentation)
}

public enum DulcetAccountRemovalStatus: Sendable, Hashable {
    case idle
    case removing
    case failed
}

public enum DulcetMediaAvailability: String, Sendable, Hashable {
    case playable
    case metadataOnly
}

public enum DulcetArtworkPalette: String, Sendable, Hashable, CaseIterable, Codable {
    case indigoCoral
    case mossGold
    case plumIce
    case oceanMint
    case emberRose
    case duskLavender
    case slateApricot
    case tealSun
}

public struct DulcetArtwork: Sendable, Hashable, Codable {
    public let seed: String
    public let palette: DulcetArtworkPalette
    public let remoteReference: DulcetArtworkReference?

    public init(
        seed: String,
        palette: DulcetArtworkPalette,
        remoteReference: DulcetArtworkReference? = nil
    ) {
        self.seed = seed
        self.palette = palette
        self.remoteReference = remoteReference
    }
}

public struct DulcetArtworkReference: Sendable, Hashable, Codable {
    public let serverID: String
    /// Only a key the server supplied to getCoverArt. Album and artist IDs are metadata lookups.
    public let artworkKey: String?
    public let albumID: String?
    public let artistID: String?

    /// Song and album pictures reject stock images, even when their metadata names no other owner.
    public let isSong: Bool

    public init(serverID: String, artworkKey: String?, albumID: String? = nil, artistID: String? = nil, isSong: Bool = false) {
        self.serverID = serverID
        self.artworkKey = artworkKey
        self.isSong = isSong || albumID != nil || artistID != nil
        self.albumID = albumID
        self.artistID = artistID
    }
}

public enum DulcetArtworkSizeBucket: Int, Sendable, Hashable, CaseIterable {
    case pixels96 = 96
    case pixels256 = 256
    case pixels512 = 512
    case pixels1024 = 1024

    public static func containing(pixelSize: CGFloat) -> Self {
        switch pixelSize {
        case ...96: .pixels96
        case ...256: .pixels256
        case ...512: .pixels512
        default: .pixels1024
        }
    }
}

public struct DulcetProviderItemID: Sendable, Hashable, Codable {
    public let providerInstanceID: String
    public let rawID: String

    public init(providerInstanceID: String, rawID: String) {
        self.providerInstanceID = providerInstanceID
        self.rawID = rawID
    }
}

public enum DulcetCreditRole: String, Sendable, Hashable {
    case artist
    case albumArtist
}

public struct DulcetCredit: Sendable, Hashable {
    public let role: DulcetCreditRole
    public let name: String
    public let id: DulcetProviderItemID?

    public init(role: DulcetCreditRole, name: String, id: DulcetProviderItemID?) {
        self.role = role
        self.name = name
        self.id = id
    }
}

public struct DulcetMusicFolder: Identifiable, Sendable, Hashable {
    public let id: DulcetProviderItemID
    public let name: String

    public init(id: DulcetProviderItemID, name: String) {
        self.id = id
        self.name = name
    }
}

public struct DulcetArtist: Identifiable, Sendable, Hashable {
    public let id: DulcetProviderItemID
    public let name: String
    public let mediaSourceID: String?

    public init(id: DulcetProviderItemID, name: String, mediaSourceID: String?) {
        self.id = id
        self.name = name
        self.mediaSourceID = mediaSourceID
    }
}

/// Where a song the server does not have comes from. It is for listening: it plays through the
/// server and is not kept, so nothing that keeps, marks or files a song is offered for it.
public struct DulcetStreamedSong: Sendable, Hashable, Codable {
    public let service: String
    /// The recording code a request for the song names; nil when the service gave none.
    public let isrc: String?

    public let mayPreload: Bool?

    public init?(service: String?, isrc: String?, mayPreload: Bool = false) {
        guard let service, !service.isEmpty else { return nil }
        self.service = service
        self.isrc = isrc
        self.mayPreload = mayPreload
    }

    public var serviceName: String { Self.name(of: service) }

    /// The name people know a service by.
    public static func name(of service: String) -> String {
        return switch service {
        case "apple_music": "Apple Music"
        case "spotify": "Spotify"
        case "tidal": "TIDAL"
        case "ytmusic": "YouTube Music"
        case "deezer": "Deezer"
        case "qobuz": "Qobuz"
        case "soundcloud": "SoundCloud"
        default: service.replacingOccurrences(of: "_", with: " ").capitalized
        }
    }
}

public struct DulcetTrack: Identifiable, Sendable, Hashable {
    public let id: DulcetProviderItemID
    public let title: String
    public let credits: [DulcetCredit]
    public let albumTitle: String?
    public let discNumber: Int?
    public let trackNumber: Int?
    public let duration: Duration?
    public let sourceContainer: DulcetAudioContainer?
    public let mediaSourceID: String?
    public let artwork: DulcetArtwork
    public let availability: DulcetMediaAvailability
    public let isFavorite: Bool
    public let downloadState: DulcetDownloadState
    /// The album this track belongs to, when the source that produced it knows. The reader's
    /// tracks carry it, so Go to Album needs no library held in memory to find it.
    public let albumID: DulcetProviderItemID?
    /// Whether the server has a Dolby Atmos mix of this song (spec §29.4). It says nothing about
    /// what is playing.
    public let hasAtmosMix: Bool
    public let trackGainDb: Double?
    public let trackPeak: Double?
    /// Set for a song the server does not have, which a streaming service of this person's plays.
    public let streamed: DulcetStreamedSong?
    var serviceName: String? {
        guard let streamed else { return nil }
        return DulcetStreamingKind.name(of: streamed.service, on: id.providerInstanceID) ?? streamed.serviceName
    }

    public init(
        id: DulcetProviderItemID,
        title: String,
        credits: [DulcetCredit],
        albumTitle: String?,
        discNumber: Int? = nil,
        trackNumber: Int? = nil,
        duration: Duration?,
        sourceContainer: DulcetAudioContainer? = .mp3,
        mediaSourceID: String?,
        artwork: DulcetArtwork,
        availability: DulcetMediaAvailability = .playable,
        isFavorite: Bool = false,
        downloadState: DulcetDownloadState = .notDownloaded,
        albumID: DulcetProviderItemID? = nil,
        hasAtmosMix: Bool = false,
        trackGainDb: Double? = nil,
        trackPeak: Double? = nil,
        streamed: DulcetStreamedSong? = nil
    ) {
        self.id = id
        self.title = title
        self.credits = credits
        self.albumTitle = albumTitle
        self.discNumber = discNumber
        self.trackNumber = trackNumber
        self.duration = duration.flatMap { $0 > .zero ? $0 : nil }
        self.sourceContainer = sourceContainer
        self.mediaSourceID = mediaSourceID
        self.artwork = artwork.forTrack(id, album: albumID, artist: credits.first { $0.role == .artist }?.id)
        self.availability = availability
        self.isFavorite = isFavorite
        self.downloadState = downloadState
        self.albumID = albumID
        self.hasAtmosMix = hasAtmosMix
        self.trackGainDb = trackGainDb
        self.trackPeak = trackPeak
        self.streamed = streamed
    }

    public var artistNames: [String] {
        credits.filter { $0.role == .artist }.map(\.name)
    }

    init(
        id: String,
        title: String,
        artistNames: [String],
        albumTitle: String?,
        discNumber: Int? = nil,
        trackNumber: Int? = nil,
        duration: Duration?,
        artwork: DulcetArtwork,
        availability: DulcetMediaAvailability = .playable,
        isFavorite: Bool = false,
        downloadState: DulcetDownloadState = .notDownloaded
    ) {
        self.init(
            id: DulcetProviderItemID(providerInstanceID: "deterministic-fixture", rawID: id),
            title: title,
            credits: artistNames.map { DulcetCredit(role: .artist, name: $0, id: nil) },
            albumTitle: albumTitle,
            discNumber: discNumber,
            trackNumber: trackNumber,
            duration: duration,
            mediaSourceID: nil,
            artwork: artwork,
            availability: availability,
            isFavorite: isFavorite,
            downloadState: downloadState
        )
    }
}

public struct DulcetAlbum: Identifiable, Sendable, Hashable {
    public let id: DulcetProviderItemID
    public let title: String
    public let credits: [DulcetCredit]
    public let year: Int
    public let duration: Duration
    public let mediaSourceID: String?
    public let artwork: DulcetArtwork
    /// What the server declares for this album. The grid draws it without a track list.
    public let trackCount: Int
    /// Whether this album's track list has been read. `tracks` is empty either way when it is
    /// `false`, so without this flag "no tracks" and "not read yet" are the same value.
    public let areTracksLoaded: Bool
    public let tracks: [DulcetTrack]

    public init(
        id: DulcetProviderItemID,
        title: String,
        credits: [DulcetCredit],
        year: Int,
        duration: Duration,
        mediaSourceID: String?,
        artwork: DulcetArtwork,
        tracks: [DulcetTrack],
        trackCount: Int? = nil,
        areTracksLoaded: Bool = true
    ) {
        self.id = id
        self.title = title
        self.credits = credits
        self.year = year
        self.duration = duration
        self.mediaSourceID = mediaSourceID
        self.artwork = artwork.forAlbum(id)
        self.trackCount = trackCount ?? tracks.count
        self.areTracksLoaded = areTracksLoaded
        self.tracks = tracks
    }

    public var albumArtists: [String] {
        credits.filter { $0.role == .albumArtist }.map(\.name)
    }

    /// The album list carries the album's own duration, so this stays right before the track
    /// list is read and switches to the sum once it has been.
    public var totalDuration: Duration? {
        guard areTracksLoaded else { return duration > .zero ? duration : nil }
        guard tracks.allSatisfy({ $0.duration != nil }) else { return nil }
        return tracks.reduce(.zero) { $0 + ($1.duration ?? .zero) }
    }

    public var discNumbers: [Int] {
        Array(Set(tracks.map { $0.discNumber ?? 1 })).sorted()
    }

    init(
        id: String,
        title: String,
        albumArtists: [String],
        year: Int,
        artwork: DulcetArtwork,
        tracks: [DulcetTrack]
    ) {
        self.init(
            id: DulcetProviderItemID(providerInstanceID: "deterministic-fixture", rawID: id),
            title: title,
            credits: albumArtists.map { DulcetCredit(role: .albumArtist, name: $0, id: nil) },
            year: year,
            duration: tracks.reduce(.zero) { $0 + ($1.duration ?? .zero) },
            mediaSourceID: nil,
            artwork: artwork,
            tracks: tracks
        )
    }
}

extension DulcetAlbum {
    /// Replaces the track list without claiming it has been read — used to restate download
    /// state on tracks already present.
    func replacingTracks(_ tracks: [DulcetTrack]) -> Self {
        Self(
            id: id,
            title: title,
            credits: credits,
            year: year,
            duration: duration,
            mediaSourceID: mediaSourceID,
            artwork: artwork,
            tracks: tracks,
            trackCount: trackCount,
            areTracksLoaded: areTracksLoaded
        )
    }

    /// Records the track list the server answered with. This is the only thing that turns
    /// `areTracksLoaded` on.
    func adoptingLoadedTracks(_ tracks: [DulcetTrack]) -> Self {
        Self(
            id: id,
            title: title,
            credits: credits,
            year: year,
            duration: duration,
            mediaSourceID: mediaSourceID,
            artwork: artwork,
            tracks: tracks,
            trackCount: tracks.count,
            areTracksLoaded: true
        )
    }
}

extension DulcetTrack {
    func replacingFavorite(_ favorite: Bool) -> Self {
        Self(
            id: id,
            title: title,
            credits: credits,
            albumTitle: albumTitle,
            discNumber: discNumber,
            trackNumber: trackNumber,
            duration: duration,
            sourceContainer: sourceContainer,
            mediaSourceID: mediaSourceID,
            artwork: artwork,
            availability: availability,
            isFavorite: favorite,
            downloadState: downloadState,
            albumID: albumID,
            hasAtmosMix: hasAtmosMix,
            trackGainDb: trackGainDb,
            trackPeak: trackPeak,
            streamed: streamed
        )
    }

    func replacingDownloadState(_ state: DulcetDownloadState) -> Self {
        Self(
            id: id,
            title: title,
            credits: credits,
            albumTitle: albumTitle,
            discNumber: discNumber,
            trackNumber: trackNumber,
            duration: duration,
            sourceContainer: sourceContainer,
            mediaSourceID: mediaSourceID,
            artwork: artwork,
            availability: availability,
            isFavorite: isFavorite,
            downloadState: state,
            albumID: albumID,
            hasAtmosMix: hasAtmosMix,
            trackGainDb: trackGainDb,
            trackPeak: trackPeak,
            streamed: streamed
        )
    }
}

public enum DulcetSearchResultKind: String, Sendable, Hashable {
    case track
    case album
    case artist
}

public struct DulcetSearchResult: Identifiable, Sendable, Hashable {
    public let id: DulcetProviderItemID
    public let lyricLine: String?
    public let title: String
    public let kind: DulcetSearchResultKind
    public let credits: [DulcetCredit]
    public let albumTitle: String?
    public let albumID: DulcetProviderItemID?
    public let year: Int?
    public let duration: Duration?
    public let discNumber: Int?
    public let trackNumber: Int?
    public let sourceContainer: DulcetAudioContainer?
    public let mediaSourceID: String?
    public let artwork: DulcetArtwork
    /// Whether the server has a Dolby Atmos mix of this song (spec §29.4). It says nothing about
    /// what is playing.
    public let hasAtmosMix: Bool
    public let trackGainDb: Double?
    public let trackPeak: Double?

    public init(
        id: DulcetProviderItemID,
        title: String,
        kind: DulcetSearchResultKind,
        credits: [DulcetCredit],
        albumTitle: String?,
        year: Int?,
        duration: Duration?,
        mediaSourceID: String?,
        artwork: DulcetArtwork,
        discNumber: Int? = nil,
        trackNumber: Int? = nil,
        sourceContainer: DulcetAudioContainer? = nil,
        albumID: DulcetProviderItemID? = nil,
        hasAtmosMix: Bool = false,
        trackGainDb: Double? = nil,
        trackPeak: Double? = nil,
        lyricLine: String? = nil
    ) {
        self.id = id
        self.title = title
        self.lyricLine = kind == .track ? lyricLine : nil
        self.kind = kind
        self.hasAtmosMix = hasAtmosMix
        self.trackGainDb = trackGainDb
        self.trackPeak = trackPeak
        self.credits = credits
        self.albumTitle = albumTitle
        self.albumID = albumID
        self.year = year
        self.duration = duration
        self.discNumber = discNumber
        self.trackNumber = trackNumber
        self.sourceContainer = sourceContainer
        self.mediaSourceID = mediaSourceID
        self.artwork = switch kind {
        case .track: artwork.forTrack(id, album: albumID, artist: credits.first { $0.role == .artist }?.id)
        case .album: artwork.forAlbum(id)
        default: artwork
        }
    }

    public var displayTitle: String {
        title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? DulcetStrings.readerUntitled : title
    }

    public var subtitle: String {
        let creditNames = credits.map(\.name).joined(separator: ", ")
        return [creditNames, albumTitle]
            .compactMap { value in value?.isEmpty == false ? value : nil }
            .joined(separator: " · ")
    }

    public var playableTrack: DulcetTrack? {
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
            mediaSourceID: mediaSourceID,
            artwork: artwork,
            albumID: albumID,
            hasAtmosMix: hasAtmosMix,
            trackGainDb: trackGainDb,
            trackPeak: trackPeak
        )
    }
}

public enum DulcetSearchFailureKind: String, Sendable, Hashable {
    case timeout
    case unreachable
    case tlsUntrusted
    case security
    case authentication
    case `protocol`
    case busy
    case server
    case input
    case capability
    /// A kind the core named that this build does not know. Never sent by the core on purpose;
    /// it is what ``init(coreKind:)`` answers for a name it does not know.
    case unrecognized

    /// The kind the core named, or ``unrecognized`` for a name this build does not know, so a
    /// search failure kind added to the core before this build knows it shows a generic failure
    /// instead of ending the process or being explained as a server Dulcet could not read.
    public init(coreKind: String) {
        self = DulcetSearchFailureKind(rawValue: coreKind) ?? .unrecognized
    }
}

public struct DulcetSearchFailure: Sendable, Hashable {
    public let kind: DulcetSearchFailureKind

    public init(kind: DulcetSearchFailureKind) {
        self.kind = kind
    }
}

public struct DulcetNowPlaying: Sendable, Hashable {
    public let sessionID: DulcetPlaybackSessionID?
    public let current: DulcetTrack
    public private(set) var queue: [DulcetTrack]
    public private(set) var currentIndex: Int
    public let sourceDisplayName: String?
    /// Where the current entry was played from, kind and id, when the player knows.
    public let source: DulcetPlaybackSource?
    public internal(set) var elapsed: Duration
    /// The current decoder's duration, falling back to positive server metadata until Ready.
    public let duration: Duration?
    public var remaining: Duration? { duration.map { max(.zero, $0 - elapsed) } }
    public var progressFraction: Double? { progressFraction(at: elapsed) }
    /// The fraction at a live position (``DulcetPresentationStore/playbackElapsed``).
    public func progressFraction(at elapsed: Duration) -> Double? {
        guard let duration, duration > .zero else { return nil }
        return min(1, max(0, elapsed.dulcetSeconds / duration.dulcetSeconds))
    }
    public let isPlaying: Bool
    public internal(set) var outputName: String
    public let volume: Double
    public let audioFormat: DulcetAudioFormat
    public let phase: DulcetPlaybackPresentationPhase
    public let seekability: DulcetPlaybackSeekability
    public let progressBegan: Bool
    public let repeatMode: DulcetRepeatMode
    public let shuffleEnabled: Bool
    public let canGoNext: Bool
    public private(set) var canGoPrevious: Bool
    /// The queue with its entry identities, aligned with each other: a track may appear twice,
    /// so an edit must name the entry, never the track. Empty where the source has no identities.
    public private(set) var queueEntries: [DulcetQueueEntry]
    /// Index of the current entry within `queueEntries`, or nil when none is current.
    public private(set) var currentEntryIndex: Int?
    /// Whether AutoPlay can add music now: it is on, and Shuffle and Repeat are off (§14.8).
    public let autoplayActive: Bool
    /// The sleep timer that is set, if one is (§12.13).
    public let sleepTimer: DulcetSleepTimerState?
    /// The station the queue plays, if it is one (§29.4). Shuffle and Repeat do not apply to it.
    /// The station this queue is, by its source and id together: two sources can share an id.
    public let stationID: DulcetStationKey?
    public let dj: DulcetDJRow?

    public init(
        sessionID: DulcetPlaybackSessionID? = nil,
        current: DulcetTrack,
        queue: [DulcetTrack],
        currentIndex: Int = 0,
        sourceDisplayName: String? = nil,
        source: DulcetPlaybackSource? = nil,
        elapsed: Duration,
        decodedDuration: Duration? = nil,
        isPlaying: Bool,
        outputName: String,
        volume: Double,
        audioFormat: DulcetAudioFormat,
        phase: DulcetPlaybackPresentationPhase = .progressing,
        seekability: DulcetPlaybackSeekability = .seekable,
        progressBegan: Bool = true,
        repeatMode: DulcetRepeatMode = .off,
        shuffleEnabled: Bool = false,
        canGoNext: Bool = true,
        canGoPrevious: Bool = true,
        queueEntries: [DulcetQueueEntry] = [],
        currentEntryIndex: Int? = nil,
        autoplayActive: Bool = false,
        sleepTimer: DulcetSleepTimerState? = nil,
        stationID: DulcetStationKey? = nil,
        dj: DulcetDJRow? = nil
    ) {
        self.dj = dj
        self.sessionID = sessionID
        self.current = current
        self.queue = queue
        self.currentIndex = currentIndex
        self.sourceDisplayName = sourceDisplayName
        self.source = source
        self.elapsed = max(.zero, elapsed)
        self.duration = decodedDuration.flatMap { $0 > .zero ? $0 : nil } ?? current.duration
        self.isPlaying = isPlaying
        self.outputName = outputName
        self.volume = volume
        self.audioFormat = audioFormat
        self.phase = phase
        self.seekability = seekability
        self.progressBegan = progressBegan
        self.repeatMode = repeatMode
        self.shuffleEnabled = shuffleEnabled
        self.canGoNext = canGoNext
        self.canGoPrevious = canGoPrevious
        self.queueEntries = queueEntries
        self.currentEntryIndex = currentEntryIndex
        self.autoplayActive = autoplayActive
        self.sleepTimer = sleepTimer
        self.stationID = stationID
    }

    /// `queue` becomes the rows' tracks, so the current track's index in it is its row index.
    public func withQueueRows(_ rows: [DulcetQueueEntry], currentEntryIndex: Int) -> Self {
        var copy = self
        copy.queue = rows.map(\.track)
        copy.currentIndex = currentEntryIndex
        copy.queueEntries = rows
        copy.currentEntryIndex = currentEntryIndex
        return copy
    }

    public func withPreviousAvailability(_ available: Bool) -> Self {
        var copy = self
        copy.canGoPrevious = available
        return copy
    }

    public func withOutputName(_ outputName: String) -> Self {
        var copy = self
        copy.outputName = outputName
        return copy
    }
}

public enum DulcetPlaybackPresentationPhase: String, Sendable, Hashable {
    case ready
    case progressing
    case buffering
    case paused
}

public enum DulcetRepeatMode: String, Sendable, Hashable {
    case off
    case all
    case one
}

public enum DulcetLibraryFailureKind: String, Sendable, Hashable {
    case timeout
    case unreachable
    case tlsUntrusted
    case security
    case authentication
    case forbidden
    case `protocol`
    case server
    case input
    case capability
    /// A kind the core named that this build does not know. Never sent by the core on purpose;
    /// it is what ``init(coreKind:)`` answers for a name it does not know.
    case unrecognized

    /// The kind the core named, or ``unrecognized`` for a name this build does not know, so a
    /// library failure kind added to the core before this build knows it shows a generic failure
    /// instead of ending the process or being explained as a server Dulcet could not read.
    public init(coreKind: String) {
        self = DulcetLibraryFailureKind(rawValue: coreKind) ?? .unrecognized
    }
}

public struct DulcetLibraryFailure: Sendable, Hashable {
    public let kind: DulcetLibraryFailureKind

    public init(kind: DulcetLibraryFailureKind) {
        self.kind = kind
    }
}

public struct DulcetAudioFormat: Sendable, Hashable {
    public let codec: String
    public let sampleRateKilohertz: Double
    /// The song's Dolby Atmos mix is what plays (spec §29.4): the plan the server accepted asked
    /// for the mix, after any fallback to stereo. Never just the song having one.
    public let isDolbyAtmos: Bool

    /// What plays has lost nothing: a file of one of these kinds, not a smaller copy made from it.
    var isLossless: Bool {
        !isDolbyAtmos && ["FLAC", "ALAC", "WAV", "AIFF"].contains(codec.prefix { $0 != " " }.uppercased())
    }

    public init(codec: String, sampleRateKilohertz: Double, isDolbyAtmos: Bool = false) {
        self.codec = codec
        self.sampleRateKilohertz = sampleRateKilohertz
        self.isDolbyAtmos = isDolbyAtmos
    }
}

public struct DulcetTLSFailure: Sendable, Hashable {
    public let serverName: String
    public let reason: String
    public let technicalDetail: String

    public init(serverName: String, reason: String, technicalDetail: String) {
        self.serverName = serverName
        self.reason = reason
        self.technicalDetail = technicalDetail
    }
}

public struct DulcetSnapshot: Sendable, Hashable,
    CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let state: DulcetPresentationState
    public let selectedDestination: DulcetSidebarDestination
    public let accountConnected: Bool
    public let connectivity: DulcetConnectivity
    public let albums: [DulcetAlbum]
    public let musicFolders: [DulcetMusicFolder]
    public let artists: [DulcetArtist]
    public let looseTracks: [DulcetTrack]
    public let recentlyAddedTracks: [DulcetTrack]
    public let selectedAlbum: DulcetAlbum?
    public let selectedArtist: DulcetArtist?
    public internal(set) var nowPlaying: DulcetNowPlaying?
    /// The playback surface's status, carried on every snapshot whatever the destination, so a
    /// persistent now-playing bar can say "preparing" or "failed" rather than vanishing.
    public let playbackStatus: DulcetPlaybackSurfaceStatus
    /// Which track failed and what can be done about it, while `playbackFailed`.
    public let playbackFailure: DulcetFailedPlayback?
    /// How many queue edits the playback controller has refused. It only grows: a surface that
    /// sees it change says the edit did not happen, rather than leaving a gesture that did
    /// nothing unexplained.
    public let refusedQueueEdits: Int
    /// The latest Play Next or Add to Queue that took. Surfaces confirm it briefly, once per new
    /// `sequence`.
    public let queueEditConfirmation: DulcetQueueEditConfirmation?
    /// The latest track the queue skipped past because it could not be played (spec §12.12).
    /// Surfaces show and announce it once per new `sequence`.
    public let playbackSkipNotice: DulcetSkippedTrackNotice?
    public let searchQuery: String
    public let searchResults: [DulcetSearchResult]
    public let searchHasMoreKinds: Set<DulcetSearchResultKind>
    public let searchLoadingMoreKind: DulcetSearchResultKind?
    public let searchFailure: DulcetSearchFailure?
    public let captureDate: Date
    // Sources retain keystrokes without publishing a new surface under the field's cursor.
    public internal(set) var accountForm: DulcetAccountConnectRequest
    public let accountConnection: DulcetAccountConnectionStatus
    public let accountRemoval: DulcetAccountRemovalStatus
    public let libraryFailure: DulcetLibraryFailure?
    /// Set when the selected album's track list could not be read. The album detail view offers
    /// a retry; the rest of the library stays usable.
    public let selectedAlbumTracksFailure: DulcetLibraryFailure?

    public init(
        state: DulcetPresentationState,
        selectedDestination: DulcetSidebarDestination,
        accountConnected: Bool,
        connectivity: DulcetConnectivity,
        albums: [DulcetAlbum],
        musicFolders: [DulcetMusicFolder] = [],
        artists: [DulcetArtist] = [],
        looseTracks: [DulcetTrack],
        recentlyAddedTracks: [DulcetTrack],
        selectedAlbum: DulcetAlbum? = nil,
        selectedArtist: DulcetArtist? = nil,
        nowPlaying: DulcetNowPlaying? = nil,
        playbackStatus: DulcetPlaybackSurfaceStatus? = nil,
        playbackFailure: DulcetFailedPlayback? = nil,
        refusedQueueEdits: Int = 0,
        queueEditConfirmation: DulcetQueueEditConfirmation? = nil,
        playbackSkipNotice: DulcetSkippedTrackNotice? = nil,
        searchQuery: String = "",
        searchResults: [DulcetSearchResult] = [],
        searchHasMoreKinds: Set<DulcetSearchResultKind> = [],
        searchLoadingMoreKind: DulcetSearchResultKind? = nil,
        searchFailure: DulcetSearchFailure? = nil,
        captureDate: Date,
        accountForm: DulcetAccountConnectRequest = .empty,
        accountConnection: DulcetAccountConnectionStatus = .idle,
        accountRemoval: DulcetAccountRemovalStatus = .idle,
        libraryFailure: DulcetLibraryFailure? = nil,
        selectedAlbumTracksFailure: DulcetLibraryFailure? = nil
    ) {
        self.state = state
        self.selectedDestination = selectedDestination
        self.accountConnected = accountConnected
        self.connectivity = connectivity
        self.albums = albums
        self.musicFolders = musicFolders
        self.artists = artists
        self.looseTracks = looseTracks
        self.recentlyAddedTracks = recentlyAddedTracks
        self.selectedAlbum = selectedAlbum
        self.selectedArtist = selectedArtist
        self.nowPlaying = nowPlaying
        // A snapshot built with a now-playing value and no status is ready by construction.
        self.playbackStatus = playbackStatus ?? (nowPlaying == nil ? .unavailable : .ready)
        self.playbackFailure = playbackFailure
        self.refusedQueueEdits = refusedQueueEdits
        self.queueEditConfirmation = queueEditConfirmation
        self.playbackSkipNotice = playbackSkipNotice
        self.searchQuery = searchQuery
        self.searchResults = searchResults
        self.searchHasMoreKinds = searchHasMoreKinds
        self.searchLoadingMoreKind = searchLoadingMoreKind
        self.searchFailure = searchFailure
        self.captureDate = captureDate
        self.accountForm = accountForm
        self.accountConnection = accountConnection
        self.accountRemoval = accountRemoval
        self.libraryFailure = libraryFailure
        self.selectedAlbumTracksFailure = selectedAlbumTracksFailure
    }

    /// Whether library-wide playback can actually build a queue right now.
    ///
    /// Library-wide playback needs real track identities, which only arrive with the track lists.
    /// Before they do, the actions would silently do nothing, so they are disabled instead — and
    /// this is the predicate that decides it, on the snapshot rather than inside the view, so it
    /// can be asserted.
    public var canPlayWholeLibrary: Bool {
        albums.contains { !$0.tracks.isEmpty } || !looseTracks.isEmpty
    }

    /// Whether playback failed: the controller said so, or said it was ready with nothing to
    /// present, which is an item that went missing. One predicate, so the now-playing bar, the
    /// iPhone and iPad player and the Mac and tvOS Now Playing surface cannot disagree about it.
    public var playbackFailed: Bool {
        playbackStatus == .failed || (playbackStatus == .ready && nowPlaying == nil)
    }

    public var description: String {
        "DulcetSnapshot(state=\(state.rawValue), accountConnected=\(accountConnected), "
            + "accountForm=<redacted>)"
    }

    public var debugDescription: String { description }

    public var customMirror: Mirror {
        Mirror(
            self,
            children: [
                ("state", state.rawValue as Any),
                ("accountConnected", accountConnected as Any),
                ("accountForm", "<redacted>" as Any),
            ],
            displayStyle: .struct
        )
    }
}
