import Foundation

public struct DulcetPlaybackAccount: Sendable,
    CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let providerInstanceID: String
    public let normalizedServerURL: String
    public let username: String
    public let password: String
    public let allowLocalHTTP: Bool
    public let credentialGeneration: Int64

    public init(
        providerInstanceID: String,
        normalizedServerURL: String,
        username: String,
        password: String,
        allowLocalHTTP: Bool,
        credentialGeneration: Int64 = 0
    ) {
        self.providerInstanceID = providerInstanceID
        self.normalizedServerURL = normalizedServerURL
        self.username = username
        self.password = password
        self.allowLocalHTTP = allowLocalHTTP
        self.credentialGeneration = credentialGeneration
    }

    public var description: String { "DulcetPlaybackAccount(<redacted>)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror {
        Mirror(self, children: [("playbackAccount", "<redacted>" as Any)], displayStyle: .struct)
    }
}

public enum DulcetPlaybackQueueSourceKind: String, Sendable, Hashable {
    case library
    case album
    case search
    case playlist
    case artist
}

/// Where the current queue entry was played from, as the core records it: a page's Play compares
/// this with the page's own context to show Pause while its music plays.
public struct DulcetPlaybackSource: Sendable, Hashable {
    public let kind: DulcetPlaybackQueueSourceKind
    /// The source's own id; nil for `library` and `search`, which have none.
    public let id: DulcetProviderItemID?

    public let playlistCopy: Int?

    public init(kind: DulcetPlaybackQueueSourceKind, id: DulcetProviderItemID?, playlistCopy: Int? = nil) {
        self.kind = kind
        self.id = id
        self.playlistCopy = playlistCopy
    }

    /// Similar-song playback is not the seed artist's own Play or Shuffle collection.
    public static var station: DulcetPlaybackSource {
        DulcetPlaybackSource(kind: .library, id: nil)
    }
}

/// What a page's Play button stands for: a collection played from its start (an album, a playlist,
/// an artist), or one song (a search's Top Result).
public enum DulcetPlayTarget: Sendable, Hashable {
    case collection(DulcetPlaybackQueueSourceKind, DulcetProviderItemID)
    case song(DulcetProviderItemID)
}

extension DulcetNowPlaying {
    var playingSong: DulcetPlayTarget? { isPlaying ? .song(current.id) : nil }

    var playingCollection: DulcetPlayTarget? { isPlaying ? sourceCollection : nil }

    /// The collection the current entry came from, playing or paused.
    var sourceCollection: DulcetPlayTarget? {
        guard let source, let id = source.id else { return nil }
        return .collection(source.kind, id)
    }

    /// Whether this target's music is what is sounding now: the current entry was played from that
    /// collection, or is that song, and playback is running (or asked for). It decides a Play
    /// button's face -- Pause and a pause on press, or Play and a restart from the top -- and it
    /// never looks at Shuffle: a collection played shuffled is still that collection.
    public func isPlayingTarget(_ target: DulcetPlayTarget) -> Bool {
        switch target {
        case .collection: target == playingCollection
        case .song: target == playingSong
        }
    }
}

/// The station a queue plays (§29.4): where it comes from and its place in its order. The core
/// gives it; a shell only carries it from a station's start to the queue.
public struct DulcetStationQueue: Sendable, Hashable {
    public let source: String
    public let id: String
    public let title: String
    public let session: String
    public let nextOffset: Int

    public init(source: String, id: String, title: String, session: String, nextOffset: Int) {
        self.source = source
        self.id = id
        self.title = title
        self.session = session
        self.nextOffset = nextOffset
    }
}

public struct DulcetPlaybackQueueIntent: Sendable, Hashable {
    public let tracks: [DulcetTrack]
    public let sourceKind: DulcetPlaybackQueueSourceKind
    public let sourceID: DulcetProviderItemID?
    public let sourceDisplayName: String
    public let startIndex: Int?
    /// Somebody tapped the song at `startIndex` itself, rather than Play on the whole list.
    public let isSongChosen: Bool
    public let shuffle: Bool
    /// Set when the tracks are a station's first songs: the queue then grows from it.
    public let station: DulcetStationQueue?

    public init(
        tracks: [DulcetTrack],
        sourceKind: DulcetPlaybackQueueSourceKind,
        sourceID: DulcetProviderItemID?,
        sourceDisplayName: String,
        startIndex: Int?,
        isSongChosen: Bool? = nil,
        shuffle: Bool,
        station: DulcetStationQueue? = nil
    ) {
        self.station = station
        self.isSongChosen = isSongChosen ?? ((startIndex ?? 0) > 0)
        self.tracks = tracks
        self.sourceKind = sourceKind
        self.sourceID = sourceID
        self.sourceDisplayName = sourceDisplayName
        self.startIndex = startIndex
        self.shuffle = shuffle
    }
}

public enum DulcetPlaybackControlIntent: Sendable, Hashable {
    case play
    case pause
    case toggle
    case next
    case previous
    case seek(Duration)
    case setShuffle(Bool)
    case cycleRepeat
    /// Try Again, after the current entry failed to play. What that starts is the controller's
    /// decision (spec §12.1): a new attempt of the same session when it failed before starting,
    /// a new play from where it stopped when it failed partway.
    case retry
}

/// What the player can say, and offer, about a track that could not be played.
public struct DulcetFailedPlayback: Sendable, Hashable {
    /// The track that failed, when the controller can name it.
    public let track: DulcetTrack?
    /// Whether Skip has a different entry to go to: one follows the failed entry, or the queue
    /// repeats onto another. Never true for the only entry of a repeating queue, where Skip would
    /// start the failed track again.
    public let canSkip: Bool
    /// Whether the failed entry can be started again.
    public let canRetry: Bool
    /// The track played for a while and then stopped, rather than failing to start.
    public let stoppedPartway: Bool
    /// True when automatic retries stopped because the per-track retry limit was reached.
    public let retryLimitReached: Bool
    /// The queue entry and the attempt that failed, when the controller has them.
    public let queueEntryID: String?
    public let attemptID: String?
    private let serverCode: Int?

    public init(
        track: DulcetTrack?,
        canSkip: Bool,
        canRetry: Bool,
        stoppedPartway: Bool = false,
        retryLimitReached: Bool = false,
        queueEntryID: String? = nil,
        attemptID: String? = nil,
        serverCode: Int? = nil
    ) {
        self.track = track
        self.canSkip = canSkip
        self.canRetry = canRetry
        self.stoppedPartway = stoppedPartway
        self.retryLimitReached = retryLimitReached
        self.queueEntryID = queueEntryID
        self.attemptID = attemptID
        self.serverCode = serverCode
    }

    var serviceMessage: String? {
        guard let name = track?.streamed?.serviceName else { return nil }
        return switch serverCode {
        case 91: DulcetStrings.dynamicFormatted("service.playback.unavailable", fallback: "%@ couldn’t play this song. Try again shortly.", name)
        case 92: DulcetStrings.dynamicFormatted("service.playback.busy", fallback: "%@ is busy. Try again shortly.", name)
        case 93: DulcetStrings.dynamicFormatted("service.playback.elsewhere", fallback: "%@ is already playing on another device. Stop it there and try again.", name)
        case 94: DulcetStrings.dynamicFormatted("service.playback.signIn", fallback: "Reconnect %@ in Streaming Services.", name)
        case 95: DulcetStrings.dynamicFormatted("service.playback.account", fallback: "Check your %@ account in Streaming Services.", name)
        default: nil
        }
    }

    /// Which failure this is, apart from what can be done about it: the entry and the attempt
    /// that failed, and how. What Skip and Retry can do is left out, because a queue edit
    /// changes whether anything follows the failed entry without making it a different failure.
    /// The track stands in for the entry where the controller has no queue to name it by.
    public struct Identity: Sendable, Hashable {
        let queueEntryID: String?
        let attemptID: String?
        let trackID: DulcetProviderItemID?
        let stoppedPartway: Bool
    }

    public var identity: Identity {
        Identity(
            queueEntryID: queueEntryID,
            attemptID: attemptID,
            trackID: track?.id,
            stoppedPartway: stoppedPartway
        )
    }

    /// A failure the controller cannot describe: nothing to name, nowhere to go.
    public static let undescribed = Self(track: nil, canSkip: false, canRetry: false)
}

public enum DulcetPlaybackSurfaceStatus: Sendable, Hashable {
    case unavailable
    case preparing
    case ready
    case failed
}

public struct DulcetPlaybackPresentation: Sendable, Hashable {
    public let status: DulcetPlaybackSurfaceStatus
    public let nowPlaying: DulcetNowPlaying?
    /// Set with a `.failed` status: which track failed, and whether Skip and Retry can act.
    public let failure: DulcetFailedPlayback?
    /// The latest track skipped past because it could not be played (spec §12.12), whatever the
    /// status: the notice outlives the failure it reports, because the queue has moved on.
    public let skipNotice: DulcetSkippedTrackNotice?

    public init(
        status: DulcetPlaybackSurfaceStatus,
        nowPlaying: DulcetNowPlaying?,
        failure: DulcetFailedPlayback? = nil,
        skipNotice: DulcetSkippedTrackNotice? = nil
    ) {
        self.status = status
        self.nowPlaying = nowPlaying
        self.failure = status == .failed ? failure : nil
        self.skipNotice = skipNotice
    }

    /// This presentation with [notice] attached.
    public func carrying(skipNotice notice: DulcetSkippedTrackNotice?) -> Self {
        Self(status: status, nowPlaying: nowPlaying, failure: failure, skipNotice: notice)
    }

    public static let unavailable = Self(status: .unavailable, nowPlaying: nil)
}

/// A track the queue moved past because its failure was its own (spec §12.12). `sequence` grows
/// with every skip, so two skips of one track are two notices.
public struct DulcetSkippedTrackNotice: Sendable, Hashable {
    public let sequence: Int
    /// The skipped track's title, when the controller can name it.
    public let title: String?

    public init(sequence: Int, title: String?) {
        self.sequence = sequence
        self.title = title
    }

    /// The whole sentence the notice shows and VoiceOver announces.
    public var message: String {
        title.map(DulcetStrings.playbackSkippedAfterFailure(title:)) ?? DulcetStrings.playbackSkippedAfterFailureUntitled
    }
}

/// How much of the library the catalog handed to restoration can speak for.
///
/// Absence means two different things and they must not share one value. Under `wholeLibrary`,
/// a queue entry missing from the catalog cannot resolve, and the saved selection is cleared so
/// no launch tries to start it again. Under `partial` the catalog is whatever track lists have
/// been read so far, so absence proves nothing — clearing a saved position on that basis would
/// throw away a good position from no evidence at all.
public enum DulcetLibraryCatalogCoverage: Sendable, Hashable {
    /// Every album's track list is present, so the catalog is authoritative about absence.
    case wholeLibrary
    /// Some albums have not been read, so absence is unknown rather than gone.
    case partial
}

@MainActor
public protocol DulcetPlaybackControlling: AnyObject {
    var currentPresentation: DulcetPlaybackPresentation { get }
    func setPresentationHandler(
        _ handler: @escaping @MainActor (DulcetPlaybackPresentation) -> Void
    )
    func setAuthenticationFailureHandler(_ handler: @escaping @MainActor () -> Void)
    func configure(account: DulcetPlaybackAccount)
    /// Called only after successful saved-credential authentication and durable media adoption.
    func adoptAuthenticatedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) -> Bool
    func hasSameMediaOrigin(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool
    /// Configures local playback and durable plays, holding server requests until account negotiation succeeds.
    func configureOffline(account: DulcetPlaybackAccount)
    func setNetworkAvailable(_ available: Bool)
    func setServerAvailable(_ available: Bool)
    /// The server answers after a silence: what waits for its next try is asked for at once.
    func serverAnswersAgain()
    /// Sends waiting offline plays once when the app returns to the foreground.
    func drainPendingPlays()
    func retirePlayDelivery(serverID: String) async
    /// Whether the app has just opened and is still signing in to the saved account. A song asked
    /// for meanwhile waits for the sign-in instead of failing. `triesAgain`: it ended because the
    /// server did not answer, and will be tried again; what already waits goes on waiting.
    func setConnectionPending(_ pending: Bool, triesAgain: Bool)
    /// A download finished, was removed or was evicted: offline eligibility reads the files again.
    func localMediaChanged()
    /// Retains local playback while permanently retiring this rejected server's remote work.
    func rejectServerIdentity()
    func restorePersistedQueue(
        with tracks: [DulcetTrack],
        catalogCoverage: DulcetLibraryCatalogCoverage
    )
    func replaceQueueAndPlay(_ intent: DulcetPlaybackQueueIntent)
    func send(_ intent: DulcetPlaybackControlIntent)
    func disconnect()
}

public extension DulcetPlaybackControlling {
    func setAuthenticationFailureHandler(_ handler: @escaping @MainActor () -> Void) {}
    func adoptAuthenticatedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) -> Bool { false }
    func hasSameMediaOrigin(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool { false }
    func configureOffline(account: DulcetPlaybackAccount) {}
    func setNetworkAvailable(_ available: Bool) {}
    func setServerAvailable(_ available: Bool) {}
    func serverAnswersAgain() {}
    func drainPendingPlays() {}
    func retirePlayDelivery(serverID: String) async {}
    func setConnectionPending(_ pending: Bool, triesAgain: Bool) {}
    func localMediaChanged() {}
    func rejectServerIdentity() { setServerAvailable(false) }
}

/// What starting playback does to the surface the person is looking at.
///
/// Where a persistent now-playing bar exists (iPhone, iPad, Mac), playing a track leaves the
/// person where they were — on the album, the artist or the search results — and the bar shows
/// what is playing; the full player is one tap on that bar away. tvOS has no such bar, so there
/// starting playback still moves the app to Now Playing, which is the only place its transport
/// controls live.
public enum DulcetPlaybackStartNavigation: Sendable, Hashable {
    case showNowPlaying
    case stayOnCurrentSurface

    public static var platformDefault: Self {
#if os(tvOS)
        .showNowPlaying
#else
        .stayOnCurrentSurface
#endif
    }
}
