import Foundation
import Observation
import os

// The Swift face of the library reader (spec §16.18, the Apple paragraph).
//
// `DulcetLibraryReading` is what the shells need from one account's reader. The app target adapts
// the core's `AppleLibraryReaderClient` to it; tests adapt a fake. Everything here runs on the main
// actor, which is where the facade delivers every publication and completion.
//
// `DulcetLibrarySession` owns the reader for the account the app has, whether or not that account
// is connected in this launch, and is the one place that tells it about reachability and the
// foreground. Screens open `DulcetLibraryWindowModel`s against it while they are visible.

@MainActor
public protocol DulcetLibraryWindowSubscribing: AnyObject {
    func loadMore()
    func loadBefore()
    func jumpToLetter(_ letter: String)
    /// Server positions, none of which is in the latest publication.
    func jumpToPositions(first: Int, last: Int)
    /// Indexes into the latest publication this subscription delivered.
    func setViewport(first: Int, last: Int)
    func setCovered(_ covered: Bool)
    func close()
}

public extension DulcetLibraryWindowSubscribing {
    func setCovered(_ covered: Bool) {}
    func jumpToLetter(_ letter: String) {}
    func jumpToPositions(first: Int, last: Int) {}
}

@MainActor
public protocol DulcetLibrarySearchSubscribing: AnyObject {
    func updateQuery(_ text: String)
    /// Runs the current query again, as if retyped; with no search session, the reader answers
    /// again for the query in the field (§16.15).
    func refresh()
    func close()
}

@MainActor
public protocol DulcetLibraryReaderCancellable: AnyObject {
    func cancel()
}

/// The account a reader reads as. Credential-bearing: never rendered, logged or compared by text.
public struct DulcetLibraryReaderAccount: Sendable, Hashable,
    CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let providerInstanceID: String
    public let normalizedServerURL: String
    public let username: String
    public let password: String
    public let allowLocalHTTP: Bool

    public init(
        providerInstanceID: String,
        normalizedServerURL: String,
        username: String,
        password: String,
        allowLocalHTTP: Bool
    ) {
        self.providerInstanceID = providerInstanceID
        self.normalizedServerURL = normalizedServerURL
        self.username = username
        self.password = password
        self.allowLocalHTTP = allowLocalHTTP
    }

    public var description: String { "DulcetLibraryReaderAccount(<redacted>)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror {
        Mirror(self, children: [("account", "<redacted>" as Any)], displayStyle: .struct)
    }
}

/// One account's reader.
@MainActor
public protocol DulcetLibraryReading: AnyObject {
    /// The first publication is the cached content if there is any, before any request (CONF-76).
    func subscribeWindow(
        _ query: DulcetLibraryQuery,
        onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void
    ) -> any DulcetLibraryWindowSubscribing
    func subscribeWindow(
        _ query: DulcetLibraryQuery,
        forCar: Bool,
        onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void
    ) -> any DulcetLibraryWindowSubscribing
    /// The next rows of a list for a queue started from it: those after the first of `after` the list still
    /// holds, else from `offset`, until `count` of them can play. No page showing the list is moved.
    /// Nil when that can't be said now, as offline with nothing further here.
    func readOn(
        _ query: DulcetLibraryQuery, after: [String], offset: Int, count: Int, sort: String?, filter: String?,
        completion: @escaping @MainActor (DulcetListRun?) -> Void
    )
    func subscribeSearch(
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> any DulcetLibrarySearchSubscribing
    /// `inMyLibrary` finds only what the person added, where the server keeps that.
    func subscribeSearch(
        inMyLibrary: Bool,
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> any DulcetLibrarySearchSubscribing
    /// The change is in the next publication of every open screen showing it, before any request.
    /// False when the reader could not take it.
    func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool
    /// A rating of 1 to 5, or 0 to remove it; the same outbox as a favourite (§18.3), and its
    /// outcomes arrive on the same subscription. False when the reader could not take it.
    func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool
    func subscribeFavouriteOutcomes(
        _ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void
    ) -> any DulcetLibraryReaderCancellable
    @discardableResult
    func pendingChangeCount(
        completion: @escaping @MainActor (DulcetPendingChanges) -> Void
    ) -> any DulcetLibraryReaderCancellable
    @discardableResult
    func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable
    @discardableResult
    func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable
    @discardableResult
    func reconnect(onlyCar: Bool, completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable
    @discardableResult
    func submitPendingChanges(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable
    /// Republishes local download playability without contacting the server.
    func downloadsChanged()
    func rejectServerIdentity()
    func setOnline(_ reachable: Bool)
    func networkPathRestored()
    func networkPathRestored(onlyCar: Bool)
    /// Whether signing in to the saved account is under way: songs that would stream then read as
    /// playable, though the reader sends nothing yet.
    func expectServer(_ expected: Bool)
    /// Told each time a reconnect finds the server there, before the open screens are read again.
    func observeServerAnswers(_ listener: @escaping @MainActor () -> Void)
    /// Whether a song waits for its sound, so that a line that brings nothing is noticed for it too.
    func songWaits(_ waits: Bool)
    /// Told when nothing gets through to the server although the device has a network, and when something does again.
    func observeServerAway(_ listener: @escaping @MainActor (Bool) -> Void)
    func setForeground(_ foreground: Bool)
    func setNetworkConstrained(_ constrained: Bool)
    /// Whether this reader's setup failed -- its database or session could not be built -- said
    /// once, after the setup has run. False for a reader that was built, or closed before it
    /// answered. A reader builds its session once, so the session retries a failed setup with a new
    /// reader for the same account (§16.18, the Apple paragraph).
    @discardableResult
    func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable
    /// The completion runs once the reader's own thread has stopped (§14.7 step 6).
    func close(completion: @escaping @MainActor () -> Void)
}

public extension DulcetLibraryReading {
    func subscribeWindow(
        _ query: DulcetLibraryQuery,
        forCar: Bool,
        onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void
    ) -> any DulcetLibraryWindowSubscribing {
        subscribeWindow(query, onPublication: onPublication)
    }
    func reconnect(onlyCar: Bool, completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        reconnect(completion: completion)
    }
    func readOn(
        _ query: DulcetLibraryQuery, after: [String], offset: Int, count: Int, sort: String?, filter: String?,
        completion: @escaping @MainActor (DulcetListRun?) -> Void
    ) { completion(nil) }
    func downloadsChanged() {}
    func networkPathRestored() { setOnline(true) }
    func networkPathRestored(onlyCar: Bool) { networkPathRestored() }
    func expectServer(_ expected: Bool) {}
    func observeServerAnswers(_ listener: @escaping @MainActor () -> Void) {}
    func songWaits(_ waits: Bool) {}
    func observeServerAway(_ listener: @escaping @MainActor (Bool) -> Void) {}
    func rejectServerIdentity() { setOnline(false) }
    func submitPendingChanges(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        completion(.init(epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "internalFailure"))
        return DulcetTaskCancellable(nil)
    }
}

/// Part of a list, read for a queue.
public struct DulcetListRun: Sendable {
    /// The rows that can play.
    public let items: [DulcetReaderItem]
    /// Every row gone through to find them, and the place after the last.
    public let passed: [String]
    public let nextOffset: Int
    /// The list has nothing after these.
    public let ends: Bool

    public init(items: [DulcetReaderItem], passed: [String], nextOffset: Int, ends: Bool) {
        self.items = items
        self.passed = passed
        self.nextOffset = nextOffset
        self.ends = ends
    }
}

@MainActor
public protocol DulcetLibraryReaderMaking: AnyObject {
    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading
}

/// What the platform reports about the network, forwarded to the reader (§16.14). The app target
/// adapts the system's path monitor; tests drive it by hand.
@MainActor
public protocol DulcetReachabilityMonitoring: AnyObject {
    /// Starts reporting; the handler receives the current state at once and every change after.
    func start(_ handler: @escaping @MainActor (_ reachable: Bool, _ constrained: Bool, _ pathChanged: Bool) -> Void)
    func stop()
    func refreshCurrentPath()
}

public extension DulcetReachabilityMonitoring {
    func refreshCurrentPath() {}
}

/// Runs an action once, after a delay measured by the monotonic clock, on the main actor. The
/// session's unreachable grace (§16.14) waits through it; tests advance it by hand.
@MainActor
public protocol DulcetDelayScheduling: AnyObject {
    func schedule(after delay: Duration, _ action: @escaping @MainActor () -> Void) -> any DulcetLibraryReaderCancellable
}

/// The production scheduler: a main-actor task that sleeps on the continuous clock.
@MainActor
public final class DulcetTaskDelayScheduler: DulcetDelayScheduling {
    public init() {}

    public func schedule(after delay: Duration, _ action: @escaping @MainActor () -> Void) -> any DulcetLibraryReaderCancellable {
        let task = Task { @MainActor in
            try? await Task.sleep(for: delay, clock: .continuous)
            guard !Task.isCancelled else { return }
            action()
        }
        return DulcetTaskCancellable(task)
    }
}

@MainActor
private final class DulcetTaskCancellable: DulcetLibraryReaderCancellable {
    private let task: Task<Void, Never>?
    init(_ task: Task<Void, Never>?) { self.task = task }
    func cancel() { task?.cancel() }
}

/// Optional capability of a data source: the library reader session its Library and Search
/// surfaces read from.
@MainActor
public protocol DulcetLibrarySessionProviding: AnyObject {
    var librarySession: DulcetLibrarySession? { get }
}

// MARK: - The session

/// Whether the reader may read the server.
public enum DulcetLibraryReaderMode: Sendable, Hashable {
    /// No account: nothing to read.
    case none
    /// Saved credentials are being negotiated. The reader paints the device library;
    /// successful account negotiation authorizes its reconnect (CONF-10b).
    case deviceOnly
    /// Connected: the reader follows reachability and the foreground.
    case connected
}

/// A short statement about a favourite change the person should hear about, and the entity it
/// concerns. `id` increases with each one, so two identical notices are two events.
public struct DulcetLibraryNotice: Sendable, Hashable, Identifiable {
    public let id: Int
    public let message: String
}

/// A screen that reads through the session, for telling one screen's fault from the server's.
enum DulcetReaderSurface: Hashable {
    case discoverHome
    case radio
    /// A library window or search model, forgotten when it opens or closes.
    case model(ObjectIdentifier)

    init(_ model: AnyObject) { self = .model(ObjectIdentifier(model)) }
}

/// The reader for the app's account, and everything about it that outlives one screen.
@MainActor
@Observable
public final class DulcetLibrarySession {
    @ObservationIgnored private let factory: (any DulcetLibraryReaderMaking)?
    @ObservationIgnored private let reachability: (any DulcetReachabilityMonitoring)?
    @ObservationIgnored private var outcomeSubscription: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored private var setupCheck: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored private var windows = NSHashTable<DulcetLibraryWindowModel>.weakObjects()
    @ObservationIgnored private var foreground: Bool
    /// Observable phone/app foreground state, distinct from `isInFrontInCar`.
    public private(set) var isAppInFront: Bool
    /// Observable metered/constrained network state from reachability.
    public private(set) var isMeteredNetwork = false
    public var isMeteredBackground: Bool { isMeteredNetwork && !isAppInFront }
    /// The car's screen shows the app, with the phone locked perhaps. The saved sign-in is tried for it as well;
    /// what is watched and asked again goes by the device's own screen (§16.14).
    @ObservationIgnored private var isInFrontInCar = false
    /// Observed: `isOnline` reads it, and a view that draws `isOnline` must redraw when only the
    /// network changed.
    private var lastReachable: Bool?
    @ObservationIgnored private let delays: any DulcetDelayScheduling
    @ObservationIgnored private let unreachableGrace: Duration
    @ObservationIgnored private let reachabilityLog: @MainActor (String) -> Void
    /// An unreachable report not yet acted on, and when it arrived (for the log only).
    private var heldUnreachable: (timer: any DulcetLibraryReaderCancellable, since: ContinuousClock.Instant)?
    private var recoveryGrace: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored private var connectionAttempt = 0
    /// The reader generation of a reconnect this session started and has not seen answered, and
    /// whether another request arrived while it ran (§16.14, round 18): many requests during one
    /// reconnect make one follow-up, not one each, and a request answered straight away never
    /// starts a follow-up. Keyed on the generation because a replaced reader's reconnect is never
    /// answered to this session: a plain flag would stay set and swallow every later reconnect.
    /// Observed: the connection's message reads it.
    private var reconnectInFlightGeneration: Int?
    @ObservationIgnored private var reconnectFollowUp = false
    @ObservationIgnored private var reconnectTriggerCount = 0
    @ObservationIgnored private var requestedInitialMyLibraryRefresh = false
    @ObservationIgnored private var refreshedMyLibraryInCar = false
    @ObservationIgnored private var serverAnswerRevision = 0
    @ObservationIgnored private var surfaceFailureRevision = 0
    @ObservationIgnored private var surfaceFailedDuringHeldLoss = false
    /// Share one retry across all screens and playback. Only a new path or a playback failure
    /// grants the locked app a bounded retry budget.
    @ObservationIgnored private var recoveryRetry: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored private var recoveryDelay: Duration = .seconds(1)
    @ObservationIgnored private var recoveryElapsed: Duration = .zero
    @ObservationIgnored private var backgroundRecoveryRetries = 0
    /// Screens whose reads got no answer. An answered reconnect does not clear a screen: the server
    /// answered that, and the screen failed again.
    @ObservationIgnored private var failingSurfaces: [DulcetReaderSurface: SurfaceFailures] = [:]
    /// Observed: a page that reads once and failed reads again when the server has answered.
    public private(set) var answeredReconnects = 0
    @ObservationIgnored private var recoveryRetryWait: Duration = .zero
    @ObservationIgnored private var discoverHomeFailed = false
    private static let backgroundRecoveryRetryLimit = 3
    @ObservationIgnored private var noticeSequence = 0
    /// The reader to make once the previous one has closed.
    @ObservationIgnored private var awaitingOpen: OpenRequest?
    /// Completions waiting for every reader this session closed to stop.
    @ObservationIgnored private var closesInFlight: [@MainActor () -> Void] = []
    @ObservationIgnored private var closesPending = 0
    /// Playlist questions the last reader's editor left unanswered, for the next one of that
    /// account: a create in doubt deleted here is not in the core's outbox to be asked again.
    @ObservationIgnored private var carriedPlaylistQuestions: (account: DulcetLibraryReaderAccount, questions: [DulcetPlaylistQuestion])?

    public internal(set) var libraryDepth = DulcetLibraryDepthState()
    public internal(set) var libraryDepthRevision = 0
    @ObservationIgnored var libraryDepthReadGeneration = 0
    public private(set) var discoverPublication: DulcetDiscoverPublication?
    @ObservationIgnored private var discoverSubscription: (any DulcetLibraryReaderCancellable)?
    public private(set) var myLibrary = DulcetMyLibrarySnapshot()
    /// What the saved pages show of My Library, until the library itself has answered.
    var libraryAsLeft: Set<String>?
    @ObservationIgnored private var myLibrarySubscription: (any DulcetLibraryReaderCancellable)?

    private var serverIdentityRejected = false
    public private(set) var reader: (any DulcetLibraryReading)?
    public internal(set) var waitingForFirstUnlock = false
    /// CarPlay retains even hidden templates. Clear them before the next reader can publish.
    @ObservationIgnored public var onCarAccountChange: (() -> Void)?
#if os(macOS) || os(iOS)
    @ObservationIgnored var onAccountChange: (() -> Void)?
#endif
    public private(set) var account: DulcetLibraryReaderAccount? {
        didSet {
            // Named here before the last account's reader has stopped, so nothing later can tell the two apart.
            if account?.providerInstanceID != oldValue?.providerInstanceID || account?.username != oldValue?.username {
                playedAlbums = DulcetPlayedAlbums()
#if os(macOS) || os(iOS)
                onAccountChange?()
#endif
                onCarAccountChange?()
            }
        }
    }
    public private(set) var mode: DulcetLibraryReaderMode = .none
    /// Changes whenever a different reader takes over, so screens drop another account's rows.
    public private(set) var readerGeneration = 0
    /// The current reader's setup failed (its database or session could not be built), so every
    /// screen says the reader failed. Try Again, Reconnect, a return to the foreground and the
    /// network coming back retry it with a new reader for the same account (§16.18).
    public private(set) var readerSetupFailed = false
    /// Why the last reconnect could not read the server, while that keeps the reader offline.
    public private(set) var connectionFailure: DulcetReaderErrorKind?
    /// The server reports no scan stamp: stated once for the account, never per list.
    public private(set) var serverReportsNoEpoch = false
    /// Unsent changes queued as another user, discarded when this account bound the cache.
    public private(set) var discardedChanges: Int64 = 0
    /// Favourites tapped whose send has not ended, keyed by entity: the value tapped.
    public private(set) var pendingFavourites: [DulcetFavouriteKey: Bool] = [:]
    /// Favourites kept unsent (§18.3 `held`), and why.
    public private(set) var heldFavourites: [DulcetFavouriteKey: DulcetReaderErrorKind] = [:]
    /// The favourite state the server is last known to hold for each entity, keyed by kind and id.
    /// Never the value tapped. Now Playing and the lock screen read it: a queued track's own copy
    /// is as old as the queue.
    public private(set) var knownFavourites: [DulcetFavouriteKey: Bool] = [:]
    /// Ratings set whose send has not ended, keyed by entity: the value set (0 removes it).
    public private(set) var pendingRatings: [DulcetFavouriteKey: Int] = [:]
    /// Ratings kept unsent (§18.3 `held`), and why.
    public private(set) var heldRatings: [DulcetFavouriteKey: DulcetReaderErrorKind] = [:]
    /// Every value set for an entity since its ratings last settled, not only the latest: a
    /// publication of any of them may be this session's own overlay arriving late (tap 4, tap 5,
    /// then the overlay of the 4), so none of them is taken as the server's value until an outcome
    /// says what the server holds.
    private var tappedRatings: [DulcetFavouriteKey: Set<Int>] = [:]
    /// The rating the SERVER is last known to hold for each entity, keyed by kind and id: what a
    /// screen published while no rating change of this session was pending for it, a saved change's
    /// value, or a superseding server value. Never the value tapped, and never a guess: an entity
    /// with no entry is unknown, not unrated. Now Playing reads it, because a queued track carries
    /// no rating of its own.
    public private(set) var knownRatings: [DulcetFavouriteKey: Int] = [:]
    /// The latest statement about a change or an unplayable row, for the shell to show briefly.
    public private(set) var notice: DulcetLibraryNotice?
    /// Playlist editing for the current reader, when it can edit playlists (§18.6).
    public private(set) var playlists: DulcetPlaylistEditor?
    /// Playlists made on request, for a reader whose server can have them made (§30.6).
    public private(set) var playlistMaker: DulcetPlaylistMaker?
    /// Where Radio's new songs come from; offers nothing on a server that plays from no service.
    public private(set) var streamingServices: DulcetStreamingServices?
    /// Who is in a playlist; it has nothing to say where the server keeps one list of them.
    public private(set) var playlistPeople: DulcetPlaylistPeople?
    /// What the person sorts their playlists into, for a reader that can keep folders.
    public private(set) var playlistFolders: DulcetPlaylistFolders?
    /// Playlists with rules, for a reader that can have the server keep them.
    public private(set) var smartPlaylists: DulcetSmartPlaylists?
    /// Negotiation and lifecycle reports for the saved account, before the reader may send.
    @ObservationIgnored public var onSavedReconnectRequested: (@MainActor () -> Void)?
    @ObservationIgnored public var onServerIdentityChanged: (@MainActor () -> Void)?
    @ObservationIgnored public var onServerConnectionChanged: (@MainActor (Bool) -> Void)?
    /// The server didn't take this account's sign-in, for the connection or for a page.
    @ObservationIgnored public var onSignInRefused: (@MainActor () -> Void)?
    @ObservationIgnored var onFreshServerAnswer: (@MainActor () -> Void)?
    /// The server was away and answers again.
    @ObservationIgnored public var onServerAnswersAgain: (@MainActor () -> Void)?
    @ObservationIgnored public var wantsPlaybackConnectionRecovery: (@MainActor () -> Bool)?
    @ObservationIgnored public var onConnectionEnvironmentChanged: (@MainActor (Bool, Bool) -> Void)?
    /// Receives the playable tracks of every screen publication, for queue restoration.
    @ObservationIgnored var onArtworkOwnerSeen: (@MainActor (DulcetArtworkOwner, String?) -> Void)?
    @ObservationIgnored public var onTracksSeen: (@MainActor ([DulcetTrack]) -> Void)?

    public init(
        factory: (any DulcetLibraryReaderMaking)?,
        reachability: (any DulcetReachabilityMonitoring)? = nil,
        foreground: Bool = true,
        delays: any DulcetDelayScheduling = DulcetTaskDelayScheduler(),
        unreachableGrace: Duration = DulcetLibrarySession.defaultUnreachableGrace,
        reachabilityLog: @escaping @MainActor (String) -> Void = { DulcetReachabilityLog.write($0) }
    ) {
        self.reachabilityLog = reachabilityLog
        self.factory = factory
        self.reachability = reachability
        self.foreground = foreground
        self.isAppInFront = foreground
        self.delays = delays
        self.unreachableGrace = unreachableGrace
    }

    /// How long a platform report that nothing is reachable must stand before the reader is told
    /// (§16.14, "A reachability report is a hint"). ASSUMED: it covers a Wi-Fi handoff, a VPN
    /// reconnect or a simulator's network churn, and is short enough that a real loss is said soon.
    public nonisolated static let defaultUnreachableGrace: Duration = .seconds(5)

    /// Whether this app reads its library through a reader at all.
    public var isAvailable: Bool { factory != nil }
    /// Whether somebody looks at the app, here or in the car.
    public var isForeground: Bool { foreground || isInFrontInCar }
    /// The account banner owns this message; shelves retain their independent list errors.
    public var ownsConnectionMessage: Bool {
        mode == .deviceOnly || connectionFailure != nil || isDeviceOffline
    }

    /// The saved account's first sign-in is still on its way, so nothing is known of the server yet.
    private var awaitsFirstAnswer = false
    /// The server is away as far as anyone can tell now, rather than not reached yet.
    var isSettledOffline: Bool { serverIsAway || ownsConnectionMessage && !(mode == .deviceOnly && awaitsFirstAnswer && !isDeviceOffline) }

    /// Home and New, made with each reader so that neither starts empty when the device has it.
    private(set) var homePage: DulcetShelfPageModel?
    private(set) var newPage: DulcetShelfPageModel?
    /// Where both are kept for the next start. Nil keeps nothing.
    @ObservationIgnored public var pageFiles: DulcetPageFiles?
#if os(iOS) || os(macOS)
    /// The mini player's cover, for the app's first frame.
    @ObservationIgnored private(set) var playerCover: DulcetPlayerCoverFile?
#endif

    /// What was played here and the server's Recently Played may not say yet.
    @ObservationIgnored private(set) var playedAlbums = DulcetPlayedAlbums()

    @ObservationIgnored private var networkIsConstrained = false
    @ObservationIgnored private var playbackIsLoading = false

    /// While a song is being loaded nothing is read ahead for later, as on a constrained network.
    func playbackLoads(_ loads: Bool) {
        guard loads != playbackIsLoading else { return }
        playbackIsLoading = loads
        limitReadingAhead()
        reader?.songWaits(loads)
    }

    /// In the car behind a locked phone the line belongs to the music as well.
    private func limitReadingAhead() {
        reader?.setNetworkConstrained(networkIsConstrained || playbackIsLoading || isOnlyInCar)
    }

    private var isOnlyInCar: Bool { isInFrontInCar && !foreground }

    /// Told of the song that is playing, and how far it is.
    func played(_ playing: DulcetNowPlaying) {
        let song = playing.current
        guard playing.isPlaying, playing.progressBegan, let album = song.albumID,
              album.providerInstanceID == account?.providerInstanceID else { return }
        if playedAlbums.heard(song.id, of: album, at: playing.elapsed, length: playing.duration, item: {
            knownAlbum(album) ?? .album(of: song)
        }) {
            homePage?.showPlayed(playedAlbums)
            windows.allObjects.forEach { $0.showPlayed(playedAlbums) }
        }
    }

    /// The album as an open screen or a shelf has it, which says more than one of its songs does.
    private func knownAlbum(_ id: DulcetProviderItemID) -> DulcetReaderItem? {
        for window in windows.allObjects + [homePage, newPage].compactMap({ $0 }).flatMap({ Array($0.windows.values) }) {
            guard let shown = window.window else { continue }
            if let header = shown.header, header.id == id, header.kind == .album { return header }
            if let item = shown.items.first(where: { $0.id == id && $0.kind == .album }) { return item }
        }
        return nil
    }

    func recentlyPlayedAnswered(_ window: DulcetLibraryWindow) {
        if window.freshness == .live { playedAlbums.answered(window.items) }
    }

    /// The player came up over the pages, or went away again: the next look at them is a new visit.
    func pagesCovered(_ covered: Bool) {
        homePage?.isCovered = covered
        newPage?.isCovered = covered
    }

    func logPage(_ line: String) { reachabilityLog("page " + line) }

    /// The platform has reported no network path for longer than the unreachable grace. This is
    /// the device's own state, never the server's: with a path, an unanswered server is
    /// "unreachable" instead. nil (no report yet) and a report still inside the grace are not
    /// offline.
    public var isDeviceOffline: Bool { lastReachable == false }

    /// Nothing gets through to the server, though the device has a network.
    private(set) var serverIsAway = false

    /// Presentations keep any rows they have while the path changes and the reader reconnects.
    var isSettlingConnection: Bool { heldUnreachable != nil || recoveryGrace != nil }

    /// A reconnect is under way and nothing has failed. A reader that was offline says so until the server's first
    /// answers are in, which on a slow line takes seconds.
    var isReconnecting: Bool {
        mode == .connected && reconnectInFlightGeneration == readerGeneration && connectionFailure == nil && !serverIsAway
    }

    /// The one connection indicator every screen draws, or nil when there is nothing to say.
    /// `connecting` is the account's own reconnect in flight (the store knows it, the session does
    /// not).
    public func connectionIndicator(connecting: Bool = false, serverReadFailed: Bool = false) -> DulcetConnectionIndicator? {
        let indicator = DulcetConnectionIndicator.choose(
            mode: mode, deviceOffline: isDeviceOffline, connectionFailure: connectionFailure,
            connecting: connecting, serverReadFailed: serverReadFailed)
        guard indicator?.cause == .serverUnreachable else { return indicator }
        if isSettlingConnection { return nil }
        return isReconnecting ? .init(cause: .connecting) : indicator
    }

    /// Whether the reader may read the server now, as far as this session knows: connected, and
    /// not kept offline by a failed reconnect or by the network.
    public var isOnline: Bool {
        !serverIdentityRejected && mode == .connected && connectionFailure == nil && lastReachable != false
    }

    /// Online, and the server is not known to be away: a read would bring something.
    var serverAnswers: Bool { isOnline && !serverIsAway }

    // MARK: Lifecycle

    /// Opens (or keeps) the reader for `account`. `deviceOnly` paints what the device has seen and
    /// sends nothing; `connected` lets it read. A different account closes the old reader first.
    public func open(account: DulcetLibraryReaderAccount, mode requested: DulcetLibraryReaderMode) {
        guard let factory, requested != .none else { return }
        if let reader, self.account == account, !serverIdentityRejected {
            if requested == .connected, mode != .connected {
                mode = .connected
                connectionFailure = nil
                // Reachability is already running for the saved account.
                // Reachable while offline requests the reconnect: flush, epoch, then the screens.
                reader.setOnline(true)
                reconnect()
            }
            return
        }
        if let reader {
            // Two readers over one namespace would write the same cache from two threads, so
            // the new one is made only once the old one's thread has stopped. Screens keep their
            // last rows meanwhile; nothing can be read or changed until it opens.
            replaceReader(reader, with: OpenRequest(account: account, mode: requested))
            return
        }
        if closesPending > 0 {
            // A close is still running: the newest request is the one made when it ends.
            awaitingOpen = OpenRequest(account: account, mode: requested)
            self.account = account
            mode = requested
            return
        }
        awaitingOpen = nil
        makeAndOpen(account: account, mode: requested, factory: factory)
    }

    private struct OpenRequest: Equatable {
        let account: DulcetLibraryReaderAccount
        let mode: DulcetLibraryReaderMode
    }

    /// Closes `reader` and, once its thread has stopped, makes the newest reader asked for
    /// meanwhile: `target`, or a later `open` that arrived during the close. A `close` in between
    /// makes none.
    private func replaceReader(_ reader: any DulcetLibraryReading, with target: OpenRequest) {
        awaitingOpen = target
        detachReader()
        // The session already speaks for the new account and mode, so the shells keep the
        // reader's surfaces through the swap rather than falling back to another path.
        self.reader = nil
        self.account = target.account
        mode = target.mode
        closeDetachedReader(reader) {}
    }

    /// Retries a setup that failed (§16.18, the Apple paragraph): the failed reader is closed and a
    /// new one for the same account and mode is made through the same path as any other, so every
    /// open screen, the reachability and foreground reports, favourite outcomes and playlist
    /// editing are wired to it exactly as after a first setup.
    private func retrySetup() {
        guard readerSetupFailed, let reader, let account else { return }
        reconnectTriggerCount += 1
        readerSetupFailed = false
        replaceReader(reader, with: OpenRequest(account: account, mode: mode))
    }

    private func makeAndOpen(
        account: DulcetLibraryReaderAccount,
        mode requested: DulcetLibraryReaderMode,
        factory: any DulcetLibraryReaderMaking
    ) {
        let made = factory.makeReader(account: account, foreground: foreground)
        if requested == .deviceOnly {
            // Before any screen subscribes: the reader starts connected, and a window opened
            // before this call could read before saved-account negotiation succeeded.
            made.setOnline(false)
        }
        serverIdentityRejected = false
        reader = made
        self.account = account
        libraryDepth = DulcetLibraryDepthState()
        mode = requested
        connectionFailure = nil
        serverReportsNoEpoch = false
        pendingFavourites = [:]
        heldFavourites = [:]
        knownFavourites = [:]
        pendingRatings = [:]
        heldRatings = [:]
        tappedRatings = [:]
        knownRatings = [:]
        readerGeneration += 1
        readerSetupFailed = false
        let generation = readerGeneration
        forgetSurfaceFailures()
        // Before anything else the reader is asked for: its one thread answers in order, and the
        // page that is about to be drawn should not wait for the whole library to be counted.
        openPages(storedFirst: requested == .deviceOnly, reader: made)
        refreshLibraryDepth()
#if !os(tvOS)
        discoverHomeFailed = false
        if let discover = (made as? any DulcetDiscoverProviding)?.openDiscover() {
            discoverSubscription = discover.observe { [weak self] publication in
                guard let self, self.readerGeneration == generation,
                      self.account?.providerInstanceID == publication.providerInstanceId else { return }
                guard publication.generation > (self.discoverPublication?.generation ?? -1) else { return }
                self.discoverPublication = publication
                self.homePage?.update()
                self.newPage?.update()
                // A publication repeats the failure it still shows; only a new one is news.
                guard let home = publication.home else { return }
                let failed = DulcetDiscoverStatus.home(home, connection: publication.connection).serverReadFailed
                let isNew = failed && !self.discoverHomeFailed
                self.discoverHomeFailed = failed
                if isNew {
                    self.noteSurfaceTransportFailure(from: .discoverHome)
                } else if !failed, !home.wishesLoading, !home.shelves.contains(where: \.loading) {
                    self.noteSurfaceAnswered(.discoverHome)
                }
            }
            // Negotiate extensions only; wishes are read once a wishlist page is on screen.
            discover.detect()
        }
#endif
        myLibrary = DulcetMyLibrarySnapshot()
        requestedInitialMyLibraryRefresh = false
        refreshedMyLibraryInCar = false
        if let library = made as? any DulcetMyLibraryReading {
            myLibrarySubscription = library.subscribeMyLibrary { [weak self] publication in
                guard let self, self.readerGeneration == generation else { return }
                let previous = self.myLibrary
                self.myLibrary = publication
                self.observeMyLibraryUserState(publication, previous: previous)
            }
        }
        setupCheck = made.setupFailed { [weak self] failed in
            guard failed, let self, self.readerGeneration == generation, self.reader === made else { return }
            self.readerSetupFailed = true
        }
        reachabilityLog("reader opened generation=\(readerGeneration) mode=\(requested)")
        outcomeSubscription = made.subscribeFavouriteOutcomes { [weak self] outcome in
            self?.receive(outcome)
        }
        made.observeServerAnswers { [weak self] in
            guard let self, self.readerGeneration == generation, !self.serverIdentityRejected else { return }
            // The reconnect's own answer comes once every open screen has been read again.
            self.noteFreshServerAnswer(notifyAlways: true)
            self.smartPlaylists?.look()
        }
        serverIsAway = false
        made.observeServerAway { [weak self] away in
            guard let self, self.readerGeneration == generation else { return }
            let wasAway = self.serverIsAway
            self.serverIsAway = away
            // On the way to the background, and without a network, it is taken back unanswered.
            if wasAway, !away, self.foreground, self.lastReachable != false { self.onServerAnswersAgain?() }
        }
        if playbackIsLoading { made.songWaits(true) }
        let carried = carriedPlaylistQuestions?.account == account ? carriedPlaylistQuestions?.questions ?? [] : []
        carriedPlaylistQuestions = nil
        playlists = (made as? any DulcetPlaylistEditing).map { DulcetPlaylistEditor(editing: $0, session: self, carried: carried) }
        playlistMaker = (made as? any DulcetPlaylistMaking).map { DulcetPlaylistMaker(making: $0) { [weak self] in self?.post($0) } }
        streamingServices = (made as? any DulcetStreamingConnecting).map { DulcetStreamingServices(server: $0) }
        playlistPeople = (made as? any DulcetPlaylistPeopleReading).map { DulcetPlaylistPeople(reading: $0) }
        playlistFolders = (made as? any DulcetPlaylistFolderKeeping).map { DulcetPlaylistFolders(keeping: $0) { [weak self] in self?.post($0) } }
        smartPlaylists = (made as? any DulcetSmartPlaylistKeeping).map { DulcetSmartPlaylists(keeping: $0) }
        startReachability()
        if requested == .connected {
            observeConnection(start: made.connect)
        }
        for window in windows.allObjects {
            window.readerChanged()
        }
    }

    func shows(_ page: DulcetShelfPageModel) -> Bool { page === homePage || page === newPage }

    private func openPages(storedFirst: Bool, reader: any DulcetLibraryReading) {
        let home = DulcetShelfPageModel(kind: .home, session: self)
#if !os(tvOS)
        // Its small file first: the player's bar is what is drawn first.
        playerCover = account.flatMap { account in pageFiles.map { DulcetPlayerCoverFile(files: $0, account: account) } }
#endif
        let new = DulcetShelfPageModel(kind: .new, session: self)
        if storedFirst, let reader = reader as? any DulcetStoredPageReading {
            let stored = reader.readStoredPages(DulcetShelfPageModel.storedQueries(.home), then: DulcetShelfPageModel.storedQueries(.new))
            home.start(from: account.flatMap { pageFiles?.read(home.fileName, account: $0) } ?? stored.0)
            new.start(from: account.flatMap { pageFiles?.read(new.fileName, account: $0) } ?? stored.1)
        } else {
            for page in [home, new] { page.startEmpty() }
        }
        newPage = new
        homePage = home
    }

    /// The saved account's sign-in began, or ended without a connection. Once connected, the
    /// reader's own first answer ends it.
    public func setConnectionPending(_ pending: Bool) {
        awaitsFirstAnswer = pending
        guard mode == .deviceOnly else { return }
        reader?.expectServer(pending)
    }

    /// Stops reading the server without closing the reader: the account went back to saved.
    public func disconnect() {
        guard mode == .connected, let reader else { return }
        stopReachability()
        mode = .deviceOnly
        reader.setOnline(false)
    }

    func discardStoredPages() {
        pageFiles?.removeAll()
    }

    /// Closes the reader. `completion` runs once its thread has stopped, which is when the
    /// account's rows may be deleted (§14.7 step 6).
    public func close(discardPages: Bool = true, completion: @escaping @MainActor () -> Void = {}) {
        // Closing is what comes before an account's rows are deleted.
#if !os(tvOS)
        playerCover = nil
#endif
        if discardPages { discardStoredPages() }
        // A reader waiting for the previous one to close is never made.
        awaitingOpen = nil
#if !os(tvOS)
        leftContent = DulcetLeftContent()
#endif
        guard let reader else {
            account = nil
            mode = .none
            waitForDetachedReaders(completion)
            return
        }
        detachReader()
        self.reader = nil
        homePage = nil
        newPage = nil
        awaitsFirstAnswer = false
        libraryDepth = DulcetLibraryDepthState()
        libraryDepthRevision += 1
        account = nil
        mode = .none
        readerSetupFailed = false
        connectionFailure = nil
        serverReportsNoEpoch = false
        pendingFavourites = [:]
        heldFavourites = [:]
        knownFavourites = [:]
        pendingRatings = [:]
        heldRatings = [:]
        tappedRatings = [:]
        knownRatings = [:]
        readerGeneration += 1
        reachabilityLog("reader closed generation=\(readerGeneration)")
        for window in windows.allObjects {
            window.readerChanged()
        }
        closeDetachedReader(reader, completion: completion)
    }

    /// An inactive account may still have a reader finishing its last write.
    func waitForDetachedReaders(_ completion: @escaping @MainActor () -> Void) {
        if closesPending == 0 { completion() } else { closesInFlight.append(completion) }
    }

    private func detachReader() {
        closesPending += 1
        stopReachability()
        discoverSubscription?.cancel()
        discoverSubscription = nil
        discoverPublication = nil
        myLibrarySubscription?.cancel()
        myLibrarySubscription = nil
        myLibrary = DulcetMyLibrarySnapshot()
        libraryAsLeft = nil
        setupCheck?.cancel()
        setupCheck = nil
        outcomeSubscription?.cancel()
        outcomeSubscription = nil
        if let account, let playlists, !playlists.unansweredDeletionQuestions.isEmpty {
            carriedPlaylistQuestions = (account, playlists.unansweredDeletionQuestions)
        }
        playlists?.close()
        playlists = nil
        playlistMaker?.close()
        playlistMaker = nil
        streamingServices?.close()
        streamingServices = nil
        playlistPeople?.close()
        playlistPeople = nil
        playlistFolders = nil
        smartPlaylists = nil
        for window in windows.allObjects {
            window.dropSubscription()
        }
    }

    private func closeDetachedReader(_ reader: any DulcetLibraryReading, completion: @escaping @MainActor () -> Void) {
        closesInFlight.append(completion)
        reader.close { [weak self] in
            guard let self else {
                completion()
                return
            }
            self.closesPending -= 1
            guard self.closesPending == 0 else { return }
            let waiting = self.closesInFlight
            self.closesInFlight = []
            for waiter in waiting { waiter() }
            guard self.closesPending == 0, let next = self.awaitingOpen else { return }
            self.awaitingOpen = nil
            self.open(account: next.account, mode: next.mode)
        }
    }

    // MARK: Reachability and foreground

    /// Whether the car's screen shows the app.
    public func setInFrontInCar(_ inFront: Bool) {
        guard inFront != isInFrontInCar else { return }
        isInFrontInCar = inFront
        limitReadingAhead()
        onConnectionEnvironmentChanged?(isForeground, lastReachable != false)
        if !inFront {
            refreshedMyLibraryInCar = false
            if !canRetryConnection() { endRecoveryRetries() }
        } else if mode == .deviceOnly {
            onSavedReconnectRequested?()
        } else if connectionFailure?.isTransportFailure == true {
            // What failed while nobody looked: with the phone locked nothing else would ask again.
            reconnect()
        }
    }

    /// The app's foreground state; call it on every change (§16.14).
    public func setForeground(_ foreground: Bool) {
        guard foreground != self.foreground else { return }
        self.foreground = foreground
        self.isAppInFront = foreground
        if foreground { restartRecoveryWait() }
        if isInFrontInCar { limitReadingAhead() }
        reader?.setForeground(foreground)
        onConnectionEnvironmentChanged?(isForeground, lastReachable != false)
        if foreground {
            let triggersBefore = reconnectTriggerCount
            reachability?.refreshCurrentPath()
            forgetSurfaceFailures()
            if reconnectTriggerCount == triggersBefore {
                reconnect()
            }
        } else if !canRetryConnection() {
            endRecoveryRetries()
        }
    }

    /// "Try again" on any screen: the reconnect, which re-reads every visible screen and makes any
    /// extend they owe -- never a screen's own refresh (§16.14). A saved account requests its
    /// negotiation first; a running negotiation is joined. A reader whose
    /// setup failed has nothing to reconnect: it is replaced by a new one, which connects.
    public func reconnect() {
        reconnectTriggerCount += 1
        failedWindowReconnectRearms = 0
        forgetSurfaceFailures()
        if reconnectInFlightGeneration == readerGeneration {
            // A reconnect is running: whatever is asked for now is answered by one follow-up
            // when it answers, however many arrive (§16.14, round 18).
            reconnectFollowUp = true
            return
        }
        performReconnect()
    }

    private func performReconnect() {
        if serverIdentityRejected || mode == .deviceOnly {
            onSavedReconnectRequested?()
            return
        }
        guard mode == .connected, let reader else { return }
        if readerSetupFailed {
            retrySetup()
            return
        }
        let generation = readerGeneration
        reconnectInFlightGeneration = generation
        reconnectFollowUp = false
        let onlyCar = !foreground
        observeConnection(start: { reader.reconnect(onlyCar: onlyCar, completion: $0) }) { [weak self] _ in
            // Only the reconnect this state belongs to clears it: an answer for a reader that was
            // replaced meanwhile is not this one's, and the new reader is not waiting on it.
            guard let self, self.reconnectInFlightGeneration == generation,
                  self.readerGeneration == generation, self.reader === reader else { return }
            self.reconnectInFlightGeneration = nil
            guard self.reconnectFollowUp else { return }
            self.reconnectFollowUp = false
            self.performReconnect()
        }
    }

    private func observeConnection(
        start: (@escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable,
        completion: (@MainActor (DulcetReaderConnection) -> Void)? = nil
    ) {
        connectionAttempt += 1
        let attempt = connectionAttempt
        let generation = readerGeneration
        let serverAnswer = serverAnswerRevision
        let surfaceFailure = surfaceFailureRevision
        _ = start { [weak self] connection in
            if let self, self.readerGeneration == generation, self.connectionAttempt == attempt,
               (connection.error?.isTransportFailure != true && connection.error != .serverBusy) || self.serverAnswerRevision == serverAnswer {
                self.receive(connection, surfaceFailedDuringAttempt: self.surfaceFailureRevision != surfaceFailure)
            }
            completion?(connection)
        }
    }

    private func startReachability() {
        guard let reachability else { return }
        releaseHeldUnreachable()
        reachability.start { [weak self] reachable, constrained, pathChanged in
            guard let self, self.mode != .none, let reader = self.reader else { return }
            self.networkIsConstrained = constrained
            if self.isMeteredNetwork != constrained { self.isMeteredNetwork = constrained }
            self.limitReadingAhead()
            self.receiveReachability(reachable, pathChanged: pathChanged, reader: reader)
        }
    }

    /// A reachability report is a hint (§16.14): "unreachable" is told to the reader only once it
    /// has stood for `unreachableGrace`, and a "reachable" inside the grace withdraws it, so a blip
    /// leaves the reader — and every screen and Play — exactly as they were. A real loss is still
    /// told when the grace ends; a read made meanwhile fails and says so by itself.
    private func receiveReachability(_ reachable: Bool, pathChanged: Bool, reader: any DulcetLibraryReading) {
        if reachable {
            let regained = lastReachable == false
            let returningFromBlip = heldUnreachable != nil
            if let held = heldUnreachable {
                releaseHeldUnreachable()
                reachabilityLog(
                    "reachable again after \(Self.milliseconds(since: held.since)) ms unreachable; the reader stayed online")
            }
            let recovers = regained || (pathChanged && lastReachable == true)
                || (returningFromBlip && (surfaceFailedDuringHeldLoss || recoveryRetry != nil || serverIdentityRejected
                    || connectionFailure?.isTransportFailure == true))
            guard lastReachable != true || recovers else { return }
            lastReachable = true
            if regained, readerSetupFailed {
                reachabilityLog("reachable; the reader's setup failed, so it is made again")
                retrySetup()
                return
            }
            if !returningFromBlip {
                reachabilityLog(recovers ? "reachable; the reader is told and reconnects" : "reachable")
            }
            onConnectionEnvironmentChanged?(isForeground, true)
            if mode == .deviceOnly {
                if recovers {
                    reconnectTriggerCount += 1
                    onSavedReconnectRequested?()
                }
            } else {
                if recovers, !serverIdentityRejected {
                    beginRecoveryGrace()
                    // A new path retires a reconnect still running on the old one, which then
                    // answers "unreachable" about a route the phone has left. The attempt moves on so
                    // that answer is dropped, as a fresh reconnect's start would have dropped it; the
                    // reconnect asked for below runs as its follow-up once it has answered.
                    if reconnectInFlightGeneration == readerGeneration { connectionAttempt += 1 }
                    reader.networkPathRestored(onlyCar: !foreground)
                    reconnect()
                } else {
                    reader.setOnline(true)
                    // Without encryption another network can have another server at the address, and this one the person's own again.
                    if recovers, account?.normalizedServerURL.lowercased().hasPrefix("http://") == true { onServerIdentityChanged?() }
                }
            }
            return
        }
        guard lastReachable != false, heldUnreachable == nil else { return }
        reachabilityLog("unreachable reported; held for \(Self.milliseconds(unreachableGrace)) ms before the reader is told")
        surfaceFailedDuringHeldLoss = false
        let generation = readerGeneration
        let timer = delays.schedule(after: unreachableGrace) { [weak self] in
            guard let self, let held = self.heldUnreachable else { return }
            self.heldUnreachable = nil
            guard self.mode != .none, self.readerGeneration == generation, let reader = self.reader else { return }
            self.reachabilityLog(
                "unreachable for \(Self.milliseconds(since: held.since)) ms; the reader is told and goes offline")
            self.lastReachable = false
            self.connectionAttempt += 1
            self.releaseRecoveryGrace()
            self.endRecoveryRetries()
            self.onConnectionEnvironmentChanged?(self.isForeground, false)
            reader.setOnline(false)
        }
        heldUnreachable = (timer, ContinuousClock.now)
    }

    private func releaseHeldUnreachable() {
        heldUnreachable?.timer.cancel()
        heldUnreachable = nil
    }

    private func beginRecoveryGrace() {
        releaseRecoveryGrace()
        endRecoveryRetries()
        forgetSurfaceFailures()
        backgroundRecoveryRetries = Self.backgroundRecoveryRetryLimit
        if connectionFailure?.isTransportFailure == true { connectionFailure = nil }
        recoveryGrace = delays.schedule(after: Self.defaultRecoveryGrace) { [weak self] in
            self?.recoveryGrace = nil
        }
    }

    private func releaseRecoveryGrace() {
        recoveryGrace?.cancel()
        recoveryGrace = nil
    }

    nonisolated static let defaultRecoveryGrace: Duration = .seconds(5)

    private static func milliseconds(since instant: ContinuousClock.Instant) -> Int64 {
        milliseconds(ContinuousClock.now - instant)
    }

    private static func milliseconds(_ duration: Duration) -> Int64 {
        let parts = duration.components
        return parts.seconds * 1000 + parts.attoseconds / 1_000_000_000_000_000
    }

    private func stopReachability() {
        reachability?.stop()
        releaseHeldUnreachable()
        releaseRecoveryGrace()
        forgetSurfaceFailures()
        endRecoveryRetries()
        lastReachable = nil
    }

    private static let failedWindowReconnectRearmLimit = 1
    private var failedWindowReconnectRearms = 0

    /// The next wait is short again; the tries kept for music behind a locked screen stay.
    private func restartRecoveryWait() {
        recoveryRetry?.cancel()
        recoveryRetry = nil
        recoveryDelay = .seconds(1)
        recoveryElapsed = .zero
    }

    private func endRecoveryRetries() {
        restartRecoveryWait()
        backgroundRecoveryRetries = 0
        failedWindowReconnectRearms = 0
    }

    /// The media stream can fail on an unchanged network before an open library surface notices.
    public func retryConnectionForPlayback() {
        guard wantsPlaybackConnectionRecovery?() == true else { return }
        backgroundRecoveryRetries = Self.backgroundRecoveryRetryLimit
        scheduleRecoveryRetry()
    }

    /// AutoPlay keeps its own timer. Give it one prompt check without taking retries from a playing song.
    public func retryConnectionForAutoplay() {
        guard wantsPlaybackConnectionRecovery?() == true else { return }
        backgroundRecoveryRetries = max(backgroundRecoveryRetries, 1)
        scheduleRecoveryRetry(after: .seconds(1))
    }

    /// Playback gave up on a server the library last heard from. One answer settles whether it is
    /// gone; without it, playback would stay on device files until the network path changed.
    public func checkConnectionAfterPlaybackFailure() {
        guard isForeground else { return }
        scheduleRecoveryRetry()
    }

    fileprivate func noteWindowTransportFailure(_ window: DulcetLibraryWindowModel) {
        guard foreground || window.forCar else { return }
        noteSurfaceTransportFailure(from: DulcetReaderSurface(window))
    }

    /// A screen's read got no answer. The first failures ask for a reconnect at once, because the
    /// server may have gone. A screen that fails again after each answered reconnect has a fault of
    /// its own, and every reconnect re-reads every screen, so that screen then asks ever less often.
    /// Another screen's failure, the connection's and playback's keep their own prompt retries.
    func noteSurfaceTransportFailure(from surface: DulcetReaderSurface) {
        if heldUnreachable != nil { surfaceFailedDuringHeldLoss = true }
        surfaceFailureRevision += 1
        var failures = failingSurfaces[surface] ?? SurfaceFailures()
        failures.settling?.cancel()
        failures.settling = nil
        if failures.answeredReconnects != answeredReconnects {
            failures.answeredReconnects = answeredReconnects
            failures.count += 1
        }
        failingSurfaces[surface] = failures
        let slowRetries = failures.count - Self.promptSurfaceRetries
        guard slowRetries > 0 else { return scheduleRecoveryRetry() }
        scheduleRecoveryRetry(after: min(.seconds(30 * (1 << min(slowRetries - 1, 8))), .seconds(600)))
    }

    /// The screen has its answer. It is well once it keeps it: a screen can read one page and
    /// fail on the next after every reconnect.
    func noteSurfaceAnswered(_ surface: DulcetReaderSurface) {
        guard let failures = failingSurfaces[surface], failures.settling == nil else { return }
        failingSurfaces[surface]?.settling = delays.schedule(after: Self.surfaceSettledPeriod) { [weak self] in
            self?.failingSurfaces[surface] = nil
        }
    }

    private struct SurfaceFailures {
        var count = 0
        /// ``answeredReconnects`` at the last failure counted: several failures of one screen
        /// between two reconnects are one.
        var answeredReconnects = -1
        var settling: (any DulcetLibraryReaderCancellable)?
    }

    private static let promptSurfaceRetries = 3
    private static let surfaceSettledPeriod: Duration = .seconds(90)

    /// A screen that closed leaves its wait behind it.
    func forgetSurface(_ surface: DulcetReaderSurface) {
        failingSurfaces.removeValue(forKey: surface)?.settling?.cancel()
    }

    private func forgetSurfaceFailures() {
        failingSurfaces.values.forEach { $0.settling?.cancel() }
        failingSurfaces = [:]
    }

    func noteFreshServerAnswer(notifyAlways: Bool = false) {
        serverAnswerRevision += 1
        let recovered = connectionFailure?.isTransportFailure == true || connectionFailure == .serverBusy
        if recovered { connectionFailure = nil }
        if recovered || notifyAlways { onServerConnectionChanged?(true) }
        else { onFreshServerAnswer?() }
    }

    private func canRetryConnection() -> Bool {
        if wantsPlaybackConnectionRecovery?() != true {
            backgroundRecoveryRetries = 0
        }
        return isForeground || backgroundRecoveryRetries > 0
    }

    private static let promptRecoveryDuration: Duration = .seconds(120)

    private func scheduleRecoveryRetry(after slow: Duration? = nil) {
        guard canRetryConnection(), lastReachable == true, heldUnreachable == nil,
              mode == .connected, !serverIdentityRejected else { return }
        let wait = slow ?? (isOnlyInCar ? min(recoveryDelay, .seconds(12)) : recoveryDelay)
        if let recoveryRetry {
            // A screen's slow retry never holds back one the connection or playback needs sooner.
            guard wait < recoveryRetryWait else { return }
            recoveryRetry.cancel()
        }
        let generation = readerGeneration
        recoveryRetryWait = wait
        // Stay up to 3 s for the first two minutes on the phone, then grow to 30 s; in the car stay at 12 s.
        if slow == nil {
            recoveryElapsed += wait
            let cap: Duration = isOnlyInCar ? .seconds(12)
                : (recoveryElapsed >= Self.promptRecoveryDuration ? .seconds(30) : .seconds(3))
            recoveryDelay = min(recoveryDelay * 2, cap)
        }
        recoveryRetry = delays.schedule(after: wait) { [weak self] in
            guard let self else { return }
            self.recoveryRetry = nil
            // The reconnect this retry owed is made when the path returns, if it only blinked.
            if self.heldUnreachable != nil { self.surfaceFailedDuringHeldLoss = true }
            guard self.readerGeneration == generation, self.canRetryConnection(), !self.serverIdentityRejected,
                  self.lastReachable == true, self.heldUnreachable == nil, self.mode == .connected else { return }
            if !self.isForeground { self.backgroundRecoveryRetries -= 1 }
            self.reachabilityLog("server retry while foreground=\(self.foreground) car=\(self.isInFrontInCar)")
            self.performReconnect()
        }
    }

    /// Lasting rejection is distinct from a reachability update and survives foreground retries.
    public func rejectServerIdentity() {
        guard !serverIdentityRejected else { return }
        serverIdentityRejected = true
        reader?.rejectServerIdentity()
        connectionFailure = .serverIdentityChanged
        onServerConnectionChanged?(false)
    }

    private func receive(_ connection: DulcetReaderConnection, surfaceFailedDuringAttempt: Bool) {
        guard !serverIdentityRejected || connection.error == .serverIdentityChanged else { return }
        // A list that fails in the car mustn't take the coming songs out of the queue: the player finds out by itself.
        if !isOnlyInCar || connection.error?.isTransportFailure != true {
            onServerConnectionChanged?(connection.error == nil && !serverIdentityRejected)
        }
        if connection.error == .serverIdentityChanged {
            rejectServerIdentity()
            onServerIdentityChanged?()
        }
        // Initial connection and car-only reconnects skip the reader's normal surface refresh.
        if connection.error == nil, !connection.revalidatesMyLibrary,
           foreground || (isInFrontInCar && !refreshedMyLibraryInCar),
           !requestedInitialMyLibraryRefresh || myLibrary.availability != .unavailable,
           let library = reader as? any DulcetMyLibraryReading {
            requestedInitialMyLibraryRefresh = true
            let generation = readerGeneration
            library.refreshMyLibrary { [weak self] succeeded in
                guard succeeded, let self, self.readerGeneration == generation, self.isInFrontInCar else { return }
                self.refreshedMyLibraryInCar = true
            }
        }
        if connection.epochKnown {
            answeredReconnects += 1
            connectionFailure = nil
            serverReportsNoEpoch = connection.serverReportsNoEpoch
            let hasFailedWindow = surfaceFailedDuringAttempt ||
                windows.allObjects.contains { $0.window?.freshness.isConnectionFailure == true }
            if !hasFailedWindow {
                endRecoveryRetries()
            } else if recoveryRetry == nil, failedWindowReconnectRearms < Self.failedWindowReconnectRearmLimit {
                failedWindowReconnectRearms += 1
                scheduleRecoveryRetry()
            } else if recoveryRetry == nil {
                endRecoveryRetries()
            }
        } else if let error = connection.error, error != .cancelled, error != .closed {
            connectionFailure = error
            if error.isTransportFailure {
                // The server itself has gone, so the screens' failures are the outage's.
                forgetSurfaceFailures()
                scheduleRecoveryRetry()
            } else {
                endRecoveryRetries()
                if error.isRefusedSignIn { onSignInRefused?() }
            }
        }
        if connection.discardedPendingChanges > 0 {
            discardedChanges = connection.discardedPendingChanges
            post(DulcetStrings.readerDiscardedChanges(Int(clamping: connection.discardedPendingChanges)))
        }
    }

    // MARK: Windows

#if !os(tvOS)
    /// What the pages left last showed, so that opening one again does not start with an empty page.
    @ObservationIgnored var leftContent = DulcetLeftContent()
#endif

    func register(_ window: DulcetLibraryWindowModel) {
        forgetSurface(DulcetReaderSurface(window))
        windows.add(window)
    }

    func unregister(_ window: DulcetLibraryWindowModel) {
        windows.remove(window)
        forgetSurface(DulcetReaderSurface(window))
    }

    /// Records the favourite state of every entity a screen was shown, so surfaces that hold an
    /// older copy of a track -- Now Playing, the lock screen -- say what the screens say.
#if !os(tvOS)
    /// Albums and artists the pages have shown, so that one opened from there has its name and picture at once.
    @ObservationIgnored private var itemsSeen: [DulcetProviderItemID: DulcetReaderItem] = [:]
    private static let itemsSeenLimit = 1_000

    private func noteSeen(_ item: DulcetReaderItem) {
        if itemsSeen.count >= Self.itemsSeenLimit { itemsSeen.removeAll(keepingCapacity: true) }
        itemsSeen[item.id] = item
    }

    /// An album or artist the pages show now or have shown.
    private func itemShown(_ id: DulcetProviderItemID, else added: [DulcetReaderItem]) -> DulcetReaderItem? {
        if let seen = itemsSeen[id] { return seen }
        let shown = windows.allObjects.lazy.compactMap { $0.window?.items.first { $0.id == id } }.first
            ?? added.first { $0.id == id }
        if let shown { noteSeen(shown) }
        return shown
    }

    /// An album's page before its songs are read, or an artist's before their albums are. Nil for one no page has shown.
    func pageBeforeItIsRead(_ query: DulcetLibraryQuery) -> DulcetLibraryWindow? {
        guard let account else { return nil }
        func shown(_ rawID: String, else added: [DulcetReaderItem]) -> DulcetReaderItem? {
            itemShown(DulcetProviderItemID(providerInstanceID: account.providerInstanceID, rawID: rawID), else: added)
        }
        let header: DulcetReaderItem? = switch query {
        case let .album(rawID): shown(rawID, else: myLibrary.albums)
        case let .artist(rawID): shown(rawID, else: myLibrary.artists)
        default: nil
        }
        guard let header else { return nil }
        return DulcetLibraryWindow(sequence: 0, freshness: .loading, coverage: nil, total: nil, leadingOffset: 0,
                                   header: header, items: [], itemsState: "loading", order: "server",
                                   anchorRawID: nil, anchorIndex: nil)
    }
#endif

    func observe(_ items: [DulcetReaderItem]) {
#if !os(tvOS)
        // A whole library would push out everything else, itself included; its page is asked instead.
        if items.count < Self.itemsSeenLimit {
            for item in items where item.kind == .album || item.kind == .artist { noteSeen(item) }
        }
#endif
        var tracks: [DulcetTrack] = []
        for item in items where item.kind == .track || item.kind == .album || item.kind == .artist {
            if item.kind == .track, let track = item.playableTrack { tracks.append(track) }
            if item.kind == .album { onArtworkOwnerSeen?(.album(item.id), item.artworkKey) }
            if item.kind == .artist { onArtworkOwnerSeen?(.artist(item.id), item.artworkKey) }
            guard let target = item.favouriteTarget else { continue }
            let key = DulcetFavouriteKey(target)
            recordPublishedRating(item.rating, for: key)
            guard let favourite = item.isFavourite, knownFavourites[key] != favourite,
                  pendingFavourites[key] == nil else { continue }
            knownFavourites[key] = favourite
        }
        if !tracks.isEmpty { onTracksSeen?(tracks) }
    }

    private func observeMyLibraryUserState(_ publication: DulcetMyLibrarySnapshot, previous: DulcetMyLibrarySnapshot) {
        let lists: [[DulcetReaderItem]] = [
            publication.unfilteredAlbums != previous.unfilteredAlbums ? publication.unfilteredAlbums : [],
            publication.unfilteredArtists != previous.unfilteredArtists ? publication.unfilteredArtists : [],
            publication.unfilteredSongs != previous.unfilteredSongs ? publication.unfilteredSongs : [],
        ]
        guard lists.contains(where: { !$0.isEmpty }) else { return }
        var nextFavourites = knownFavourites
        var nextRatings = knownRatings
        var favouritesChanged = false
        var ratingsChanged = false
        for items in lists {
            for item in items {
                guard let target = item.favouriteTarget else { continue }
                let key = DulcetFavouriteKey(target)
                if let rating = item.rating, nextRatings[key] != rating,
                   pendingRatings[key] == nil || tappedRatings[key]?.contains(rating) != true {
                    nextRatings[key] = rating
                    ratingsChanged = true
                }
                if let favourite = item.isFavourite, nextFavourites[key] != favourite,
                   pendingFavourites[key] == nil {
                    nextFavourites[key] = favourite
                    favouritesChanged = true
                }
            }
        }
        if ratingsChanged { knownRatings = nextRatings }
        if favouritesChanged { knownFavourites = nextFavourites }
    }

    func observe(_ rows: [DulcetReaderSearchRow]) {
#if !os(tvOS)
        for row in rows {
            if let item = DulcetReaderItem(found: row.result, row: row) { noteSeen(item) }
        }
#endif
        for row in rows {
            guard let target = row.favouriteTarget else { continue }
            let key = DulcetFavouriteKey(target)
            recordPublishedRating(row.rating, for: key)
            guard let favourite = row.isFavourite, knownFavourites[key] != favourite,
                  pendingFavourites[key] == nil else { continue }
            knownFavourites[key] = favourite
        }
    }

    // MARK: Search

    public func subscribeSearch(
        inMyLibrary: Bool = false,
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> (any DulcetLibrarySearchSubscribing)? {
        let generation = readerGeneration
        var lastSequence: Int?
        return reader?.subscribeSearch(inMyLibrary: inMyLibrary) { [weak self] publication in
            guard let self, self.readerGeneration == generation,
                  lastSequence.map({ publication.sequence > $0 }) ?? true else { return }
            lastSequence = publication.sequence
            self.observe(publication.rows)
            onPublication(publication)
        }
    }

    // MARK: Favourites

    /// The favourite state to draw for an entity: the tap, while it is pending, then what the
    /// screens last published. `published` is the value in the row being drawn.
    public func isFavourite(_ target: DulcetFavouriteTarget, published: Bool?) -> Bool {
        let key = DulcetFavouriteKey(target)
        if let pending = pendingFavourites[key] { return pending }
        return published ?? knownFavourites[key] ?? false
    }

    public func isFavourite(_ id: DulcetProviderItemID, published: Bool?) -> Bool {
        isFavourite(DulcetFavouriteTarget(kind: .track, id: id), published: published)
    }

    /// Whether a change for this entity is waiting to be sent, or held.
    public func favouriteState(_ target: DulcetFavouriteTarget) -> DulcetFavouriteChangeState {
        let key = DulcetFavouriteKey(target)
        if let error = heldFavourites[key] { return .held(error) }
        if pendingFavourites[key] != nil { return .pending }
        return .settled
    }

    /// Makes the entity a favourite, or not. Shown at once; the outcome arrives later.
    @discardableResult
    public func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool {
        guard let reader, account?.providerInstanceID == target.id.providerInstanceID else {
            post(DulcetStrings.readerChangeNotRecorded)
            return false
        }
        let key = DulcetFavouriteKey(target)
        guard reader.setFavourite(target, favourite: favourite) else {
            post(DulcetStrings.readerChangeNotRecorded)
            return false
        }
        pendingFavourites[key] = favourite
        heldFavourites[key] = nil
        return true
    }

    /// Flips what the person sees.
    @discardableResult
    public func toggleFavourite(_ target: DulcetFavouriteTarget, published: Bool?) -> Bool {
        setFavourite(target, favourite: !isFavourite(target, published: published))
    }

    // MARK: Ratings

    /// The rating to draw for an entity -- 0 is unrated, nil is UNKNOWN: the value set, while it is
    /// pending, then the row's own published value, then what the server is last known to hold.
    /// A track no screen of this session has published (a restored queue's) is unknown, never 0.
    public func rating(_ target: DulcetFavouriteTarget, published: Int?) -> Int? {
        let key = DulcetFavouriteKey(target)
        if let pending = pendingRatings[key] { return pending }
        return published ?? knownRatings[key]
    }

    public func rating(_ id: DulcetProviderItemID, published: Int?) -> Int? {
        rating(DulcetFavouriteTarget(kind: .track, id: id), published: published)
    }

    /// A published rating is the server's unless it may be this session's own overlay: while a
    /// change is pending, a publication showing ANY value set since the ratings last settled may be
    /// an overlay (the latest, or an earlier one published late), and one showing any other value is
    /// the server's (the core overlays every publication while a change is pending, so a value this
    /// session never set means the change has already ended there -- the core republishes BEFORE it
    /// tells the outcome).
    private func recordPublishedRating(_ rating: Int?, for key: DulcetFavouriteKey) {
        guard let rating, knownRatings[key] != rating else { return }
        if pendingRatings[key] != nil, tappedRatings[key]?.contains(rating) == true { return }
        knownRatings[key] = rating
    }

    /// The entity's ratings have settled: nothing is pending, and no value set is still in flight.
    private func settleRatings(_ key: DulcetFavouriteKey) {
        pendingRatings[key] = nil
        heldRatings[key] = nil
        tappedRatings[key] = nil
    }

    /// Whether a rating for this entity is waiting to be sent, or held.
    public func ratingState(_ target: DulcetFavouriteTarget) -> DulcetFavouriteChangeState {
        let key = DulcetFavouriteKey(target)
        if let error = heldRatings[key] { return .held(error) }
        if pendingRatings[key] != nil { return .pending }
        return .settled
    }

    /// Rates the entity 1 to 5, or removes its rating with 0. Shown at once; the outcome arrives
    /// later. Any other value is refused here and nothing is recorded.
    @discardableResult
    public func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool {
        guard DulcetRating.range.contains(rating) else { return false }
        guard let reader, account?.providerInstanceID == target.id.providerInstanceID else {
            post(DulcetStrings.readerChangeNotRecorded)
            return false
        }
        let key = DulcetFavouriteKey(target)
        guard reader.setRating(target, rating: rating) else {
            post(DulcetStrings.readerChangeNotRecorded)
            return false
        }
        pendingRatings[key] = rating
        heldRatings[key] = nil
        tappedRatings[key, default: []].insert(rating)
        return true
    }

    private func receiveRating(_ outcome: DulcetFavouriteOutcome, key: DulcetFavouriteKey) {
        // What the server is known to hold is never erased here: the core republishes before it
        // tells the outcome, so a screen may already have recorded the server's value; and where no
        // screen shows the track, the value known before the change is still the server's.
        switch outcome.kind {
        case .saved:
            if let saved = outcome.value ?? pendingRatings[key] { knownRatings[key] = saved }
            if let saved = outcome.value, let pending = pendingRatings[key], saved != pending {
                // An earlier value reached the server while a later one is still on its way (tap 4,
                // tap 5, then Saved(4)): the server holds 4 now, and the 5 stays pending -- shown,
                // and still held if it was -- until its own outcome.
                tappedRatings[key]?.remove(saved)
                break
            }
            settleRatings(key)
        case let .notSaved(error):
            settleRatings(key)
            post(DulcetStrings.readerChangeNotSaved(DulcetStrings.readerErrorPhrase(error)))
        case let .held(error):
            heldRatings[key] = error
            if error.isRefusedSignIn { onSignInRefused?() }
            post(error == .serverBusy
                ? DulcetStrings.readerChangeHeldBusy
                : DulcetStrings.readerChangeHeldRefused(DulcetStrings.readerHeldPhrase(error)))
        case .superseded:
            // The server's value wins, and is what shows.
            if let server = outcome.serverValue { knownRatings[key] = server }
            settleRatings(key)
            post(DulcetStrings.readerChangeSuperseded)
        case .notRecorded:
            settleRatings(key)
            post(DulcetStrings.readerChangeNotRecorded)
        }
    }

    private func receive(_ outcome: DulcetFavouriteOutcome) {
        if outcome.field == .inLibrary {
            switch outcome.kind {
            case .saved: break
            case let .notSaved(error): post(DulcetStrings.readerChangeNotSaved(DulcetStrings.readerErrorPhrase(error)))
            case let .held(error):
                if error.isRefusedSignIn { onSignInRefused?() }
                post(error == .serverBusy ? DulcetStrings.readerChangeHeldBusy : DulcetStrings.readerChangeHeldRefused(DulcetStrings.readerHeldPhrase(error)))
            case .superseded: post(DulcetStrings.readerChangeSuperseded)
            case .notRecorded: post(DulcetStrings.readerChangeNotRecorded)
            }
            return
        }
        if outcome.field == .rating, let targetKind = outcome.targetKind,
           let providerInstanceID = account?.providerInstanceID {
            receiveRating(
                outcome,
                key: DulcetFavouriteKey(kind: targetKind, providerInstanceID: providerInstanceID, rawID: outcome.targetRawID)
            )
            return
        }
        guard outcome.field == .favourite, let targetKind = outcome.targetKind,
              let providerInstanceID = account?.providerInstanceID else { return }
        let key = DulcetFavouriteKey(
            kind: targetKind,
            providerInstanceID: providerInstanceID,
            rawID: outcome.targetRawID
        )
        switch outcome.kind {
        case .saved:
            let savedFavourite = outcome.value.map { $0 != 0 } ?? pendingFavourites[key]
            if let savedFavourite { knownFavourites[key] = savedFavourite }
            if outcome.value != nil, let savedFavourite,
               let pending = pendingFavourites[key], savedFavourite != pending {
                break
            }
            pendingFavourites[key] = nil
            heldFavourites[key] = nil
        case let .notSaved(error):
            pendingFavourites[key] = nil
            heldFavourites[key] = nil
            post(DulcetStrings.readerChangeNotSaved(DulcetStrings.readerErrorPhrase(error)))
        case let .held(error):
            heldFavourites[key] = error
            if error.isRefusedSignIn { onSignInRefused?() }
            post(error == .serverBusy
                ? DulcetStrings.readerChangeHeldBusy
                : DulcetStrings.readerChangeHeldRefused(DulcetStrings.readerHeldPhrase(error)))
        case .superseded:
            if let server = outcome.serverValue { knownFavourites[key] = server != 0 }
            pendingFavourites[key] = nil
            heldFavourites[key] = nil
            post(DulcetStrings.readerChangeSuperseded)
        case .notRecorded:
            pendingFavourites[key] = nil
            heldFavourites[key] = nil
            post(DulcetStrings.readerChangeNotRecorded)
        }
    }

    // MARK: Sign-out

    /// The changes that have not reached the server, for the sign-out offer (§14.7 step 2).
    public func pendingChangeCount(completion: @escaping @MainActor (DulcetPendingChanges) -> Void) {
        guard let reader else {
            completion(DulcetPendingChanges(count: 0))
            return
        }
        reader.pendingChangeCount(completion: completion)
    }

    /// An outbox flush says nothing about the catalog epoch or the open screens.
    public func submitPendingChanges(completion: @escaping @MainActor (Bool) -> Void) {
        guard mode == .connected, let reader else {
            completion(false)
            return
        }
        reader.submitPendingChanges { connection in
            completion(connection.error == nil)
        }
    }

    // MARK: Notices

    /// Says something about a change or a row, briefly (§16.14: tapping an unavailable row says
    /// something rather than doing nothing).
    public func post(_ message: String) {
        noticeSequence += 1
        notice = DulcetLibraryNotice(id: noticeSequence, message: message)
    }

    public func dismissNotice(_ id: Int) {
        guard notice?.id == id else { return }
        notice = nil
    }

    /// Opens a transient window to read the tracks of an album or playlist -- a tile's Play, a
    /// context menu's Play Next -- and hands them over once its track list is known. Cached
    /// tracks answer at once; nothing is played from a list still loading.
    public func resolveTracks(
        of query: DulcetLibraryQuery,
        waitForFresh: Bool = false,
        completion: @escaping @MainActor ([DulcetTrack], DulcetLibraryWindow) -> Void
    ) {
        guard let reader else { return }
        var subscription: (any DulcetLibraryWindowSubscribing)?
        var finished = false
        subscription = reader.subscribeWindow(query) { [weak self] window in
            guard !finished else { return }
            self?.observe(window.items)
            let settled: Bool = switch window.freshness {
            case .loading: false
            case .unavailable: true
            case .cached(.revalidating, _): !waitForFresh && window.itemsState != .loading
            case .live, .cached: window.itemsState != .loading
            }
            guard settled else { return }
            finished = true
            subscription?.close()
            subscription = nil
            completion(window.playableTracks, window)
        }
        if finished {
            subscription?.close()
        }
    }
}

public enum DulcetFavouriteChangeState: Sendable, Hashable {
    case settled
    /// Tapped, not yet acknowledged.
    case pending
    /// Kept unsent, and why (§18.3).
    case held(DulcetReaderErrorKind)
}

/// One favourite target, keyed by kind and id: an outcome names exactly these (§28 R3 item 34).
public struct DulcetFavouriteKey: Sendable, Hashable {
    public let kind: DulcetFavouriteTargetKind
    public let providerInstanceID: String
    public let rawID: String

    public init(kind: DulcetFavouriteTargetKind, providerInstanceID: String, rawID: String) {
        self.kind = kind
        self.providerInstanceID = providerInstanceID
        self.rawID = rawID
    }

    public init(kind: DulcetFavouriteTargetKind, id: DulcetProviderItemID) {
        self.init(kind: kind, providerInstanceID: id.providerInstanceID, rawID: id.rawID)
    }

    public init(_ target: DulcetFavouriteTarget) {
        self.init(kind: target.kind, providerInstanceID: target.id.providerInstanceID, rawID: target.id.rawID)
    }
}

// MARK: - One screen

/// A row a list should bring to one edge, or the middle, of the screen.
public struct DulcetListAnchorRequest: Sendable, Equatable {
    /// The three places an iPhone `List` can scroll a row to. It rounds any other to one of these.
    public enum Alignment: Sendable, CaseIterable { case top, middle, bottom }

    public let id: DulcetProviderItemID
    public let sequence: Int
    public var alignment = Alignment.top
    /// The person picked this row, as a letter does. Otherwise rows arrived above what they were
    /// looking at, and the list is only holding its place.
    public var isChosen = false
}

/// One visible screen's window. A view owns it, opens it on appear and closes it on disappear; it
/// keeps its last publication across a close, so a screen shown again paints at once and is then
/// brought up to date by the cached-first open (CONF-76).
@MainActor
@Observable
public final class DulcetLibraryWindowModel {
    public let query: DulcetLibraryQuery
    public let forCar: Bool
    @ObservationIgnored private var coveredInCar = false
    public private(set) var window: DulcetLibraryWindow?
    /// Set by each publication that asks the list to move: to a letter, or to hold its place when
    /// rows arrive above what is on screen (§16.12's rebase).
    public private(set) var anchorRequest: DulcetListAnchorRequest?

#if os(macOS)
    @ObservationIgnored private var scrollsAsked = 0
#endif
    @ObservationIgnored private weak var session: DulcetLibrarySession?
    @ObservationIgnored private var subscription: (any DulcetLibraryWindowSubscribing)?
    @ObservationIgnored private var subscribedGeneration: Int?
    @ObservationIgnored private var subscriptionRevision = 0
    @ObservationIgnored private var lastWindowSequence: Int?
    /// Recently Played as the reader said it, before what was just played here is put first.
    @ObservationIgnored private var said: DulcetLibraryWindow?
    /// The rows on screen, by identity: a jump replaces every row at once, and the old rows leave
    /// after the new ones arrive, under positions the new ones already hold.
    @ObservationIgnored private var visible: [DulcetProviderItemID: VisibleRow] = [:]
    /// Where the list is on screen, and its visible rows while more can arrive above them.
    @ObservationIgnored var listFrame = CGRect.zero
    @ObservationIgnored private var rowFrames: [DulcetProviderItemID: CGRect] = [:]
    @ObservationIgnored private var lastChosen: (id: DulcetProviderItemID, at: ContinuousClock.Instant)?
    @ObservationIgnored private var viewportScheduled = false
    @ObservationIgnored private var lastViewport: (Int, Int)?
    /// The window's shape -- its length and its start -- when the screen last asked for more.
    @ObservationIgnored private var requestedMoreAtShape: WindowShape?
    @ObservationIgnored private var requestedBeforeAtOffset: Int?
    /// Called after each publication, for a page that decides what of itself to show.
    @ObservationIgnored var onPublication: (() -> Void)?

    public init(query: DulcetLibraryQuery, forCar: Bool = false) {
        self.query = query
        self.forCar = forCar
    }

    /// Opens the window on `session`'s reader, if it is not already open there.
    public func open(in session: DulcetLibrarySession) {
        if self.session !== session {
            self.session?.unregister(self)
            self.session = session
        }
        session.register(self)
#if !os(tvOS)
        startWhereLeft(in: session)
#endif
        subscribe()
        if coveredInCar {
            coveredInCar = false
            subscription?.setCovered(false)
        }
        showPlayed(session.playedAlbums)
    }

    /// Home's list, and the long one in the car.
    private var listsRecentlyPlayed: Bool { query == .listenNow(.recent) || query == .albums(.recent) }

    /// Puts what was just played here first in Recently Played.
    func showPlayed(_ played: DulcetPlayedAlbums) {
        guard listsRecentlyPlayed, let said else { return }
        let next = said.showing(played.leading(said.items))
        guard next != window else { return }
        window = next
        onPublication?()
    }

#if !os(tvOS)
    /// The rows shown are the page's last ones, and the reader has not answered yet.
    @ObservationIgnored private var showsLeftContent = false
    /// Whose rows these are. The session names a new account before the page has let go of the old one's rows.
    @ObservationIgnored private var rowsOwner: String?

    /// Gives a window that has no rows yet what the page last showed, or an album's name and cover. The
    /// iPhone and iPad open a list at its top, so only their albums start so.
    func startWhereLeft(in session: DulcetLibrarySession) {
#if os(iOS)
        guard case .album = query else { return }
#endif
        guard window == nil,
              let left = session.leftContent.window(for: query, of: session.account?.providerInstanceID)
                  ?? session.pageBeforeItIsRead(query) else { return }
        window = left
        showsLeftContent = true
    }
#endif

    public func coverInCar() {
        guard forCar else { return }
        coveredInCar = true
        session?.unregister(self)
        subscription?.setCovered(true)
    }

    /// Closes the subscription and keeps the last publication.
    public func close() {
#if !os(tvOS)
        if let window, let session, let rowsOwner, rowsOwner == session.account?.providerInstanceID {
            session.leftContent.keep(window, for: query, of: rowsOwner)
        }
#endif
#if os(iOS)
        // An album that grows out of its cover leaves the list standing under it: its rows do not appear again.
        let left = (visible, rowFrames)
        rowsLeft = lastViewport ?? rowsLeft
        dropSubscription()
        (visible, rowFrames) = left
#else
        dropSubscription()
#endif
        session?.unregister(self)
    }

#if os(iOS)
    /// The rows on screen when the page was left. A list opened again without them is read from its start,
    /// and one left at a letter would then stand at A.
    @ObservationIgnored private var rowsLeft: (first: Int, last: Int)?
#endif

    func readerChanged() {
        dropSubscription()
        window = nil
        said = nil
        anchorRequest = nil
#if os(iOS)
        rowsLeft = nil
#endif
        subscribe()
    }

    func dropSubscription() {
        subscriptionRevision += 1
        lastWindowSequence = nil
        subscription?.close()
        subscription = nil
        subscribedGeneration = nil
        visible = [:]
        rowFrames = [:]
        lastChosen = nil
        lastViewport = nil
        requestedMoreAtShape = nil
        requestedBeforeAtOffset = nil
    }

    private func subscribe() {
        guard let session, let reader = session.reader else { return }
        guard subscription == nil || subscribedGeneration != session.readerGeneration else { return }
#if os(iOS)
        let kept = subscription == nil && window != nil ? (visible, rowFrames) : ([:], [:])
        dropSubscription()
        (visible, rowFrames) = kept
#else
        dropSubscription()
#endif
        let generation = session.readerGeneration
        let revision = subscriptionRevision
        subscribedGeneration = generation
#if !os(tvOS)
        rowsOwner = session.account?.providerInstanceID
#endif
        subscription = reader.subscribeWindow(query, forCar: forCar) { [weak self] window in
            guard let self, self.subscriptionRevision == revision,
                  self.session?.readerGeneration == generation else { return }
            self.receive(window)
        }
#if os(iOS)
        if let rowsLeft, window != nil { subscription?.setViewport(first: rowsLeft.first, last: rowsLeft.last) }
        rowsLeft = nil
#endif
    }

    private func receive(_ published: DulcetLibraryWindow) {
        var window = published
        if let lastWindowSequence, window.sequence < lastWindowSequence { return }
        lastWindowSequence = window.sequence
#if !os(tvOS)
        // A reader that is still looking has nothing better to show than the page's last rows.
        if showsLeftContent, window.items.isEmpty, window.freshness == .loading || window.itemsState == .loading { return }
        showsLeftContent = false
#endif
        // A list left at a letter is still stored from there on. A page opened again starts at the top,
        // which is being read; until then it is loading, not a list that begins at P.
        if self.window == nil, window.leadingOffset > 0, case .cached(.revalidating, _) = window.freshness { return }
        if !coveredInCar, window.freshness.isConnectionFailure, !(window.freshness.isOffline && session?.isReconnecting == true) {
            session?.noteWindowTransportFailure(self)
        } else if window.freshness.isRefusedSignIn {
            if self.window?.freshness.isRefusedSignIn != true { session?.onSignInRefused?() }
        } else if window.freshness == .live, self.window?.freshness != .live {
            session?.noteFreshServerAnswer()
            session?.noteSurfaceAnswered(DulcetReaderSurface(self))
        }
        session?.observe(window.items)
        if case .playlistsIn(.myLibrary, _) = query, window.freshness != .loading { session?.playlistFolders?.listed(window.playlistFolders) }
        if listsRecentlyPlayed {
            said = window
            session?.recentlyPlayedAnswered(window)
            if let session { window = window.showing(session.playedAlbums.leading(window.items)) }
        }
        if let header = window.header { session?.observe([header]) }
        let atStart = self.window?.leadingOffset == 0 && window.leadingOffset == 0
            && visible.values.contains { $0.index == 0 }
        let rowsMoved = placeVisibleRows(in: window) || visible.isEmpty && anchoredRowMoved(in: window)
        // A page with no rows yet has no place to hold.
        if self.window != nil || window.anchorIsChosen, let request = anchorRequest(for: window, holdsPlace: rowsMoved && !atStart) {
            anchorRequest = request
        }
        // A publication that changes the list's start re-arms load before; load more re-arms on a
        // change of length or start (`reportViewport`). Every publication re-checks the viewport.
        if window.leadingOffset != self.window?.leadingOffset {
            requestedBeforeAtOffset = nil
            lastViewport = nil
        }
        self.window = window
        scheduleViewport()
        onPublication?()
    }

    /// Gives a window that has not been opened yet what the device had of it at launch.
    func startFrom(_ stored: DulcetLibraryWindow) {
        if window == nil { window = stored; said = stored }
    }

    public func loadMore() { subscription?.loadMore() }

    public func jumpToLetter(_ letter: String) { subscription?.jumpToLetter(letter) }

    // MARK: Scrolling

    /// A row came on screen.
    public func rowAppeared(_ index: Int) { rowAppeared(index, id: rowID(at: index)) }

    public func rowDisappeared(_ index: Int) { rowDisappeared(id: rowID(at: index)) }

    func rowID(at index: Int) -> DulcetProviderItemID? {
        guard let items = window?.items, items.indices.contains(index) else { return nil }
        return items[index].id
    }

    func rowAppeared(_ index: Int, id: DulcetProviderItemID?) {
        guard let id else { return }
        visible[id] = VisibleRow(index: index, views: (visible[id]?.views ?? 0) + 1)
        scheduleViewport()
    }

    func rowDisappeared(id: DulcetProviderItemID?) {
        guard let id, var row = visible[id] else { return }
        row.views -= 1
        visible[id] = row.views > 0 ? row : nil
        if row.views <= 0 { rowFrames[id] = nil }
        scheduleViewport()
    }

#if os(macOS)
    /// Has the reader load the rows a table came to rest on.
    func jumpToPositions(_ rows: Range<Int>) {
        guard let first = rows.first, let last = rows.last else { return }
        subscription?.jumpToPositions(first: first, last: last)
    }

    /// Asks the page to scroll to a row it has.
    func scroll(to id: DulcetProviderItemID) {
        scrollsAsked += 1
        anchorRequest = DulcetListAnchorRequest(id: id, sequence: -scrollsAsked, isChosen: true)
    }

#endif

    /// A table, or a page in the car, says at once which rows it shows, and holds its own place when rows arrive above them.
    public func showsRows(_ rows: Range<Int>) {
        guard let items = window?.items else { return }
        visible = Dictionary(rows.clamped(to: items.indices).map { (items[$0].id, VisibleRow(index: $0, views: 1)) },
                             uniquingKeysWith: { first, _ in first })
        scheduleViewport()
    }

    func rowMoved(id: DulcetProviderItemID?, to frame: CGRect?) {
        guard let id else { return }
        rowFrames[id] = frame
    }

    /// Whether the list already shows the row where it was asked to. Nil until the row is laid out.
    func distance(from request: DulcetListAnchorRequest) -> (points: CGFloat, rowHeight: CGFloat)? {
        guard let frame = rowFrames[request.id], listFrame.height > 0 else { return nil }
        return (distance(of: frame, from: request.alignment), frame.height)
    }

    private func distance(of row: CGRect, from alignment: DulcetListAnchorRequest.Alignment) -> CGFloat {
        switch alignment {
        case .top: abs(row.minY - listFrame.minY)
        case .middle: abs(row.midY - listFrame.midY)
        case .bottom: abs(row.maxY - listFrame.maxY)
        }
    }

    /// Finds the visible rows in the window about to be shown, and drops those it no longer holds.
    /// Returns whether any row's position in the list changed.
    private func placeVisibleRows(in next: DulcetLibraryWindow) -> Bool {
        let shift = (window?.leadingOffset ?? next.leadingOffset) - next.leadingOffset
        var missing = Set<DulcetProviderItemID>()
        var moved = false
        for (id, row) in visible {
            let known = [row.index, row.index + shift].first {
                next.items.indices.contains($0) && next.items[$0].id == id
            }
            if let known {
                moved = moved || known != row.index
                visible[id]?.index = known
            } else {
                missing.insert(id)
            }
        }
        guard !missing.isEmpty else { return moved }
        for (index, item) in next.items.enumerated() where missing.contains(item.id) {
            visible[item.id]?.index = index
            missing.remove(item.id)
            if missing.isEmpty { break }
        }
        for id in missing {
            visible[id] = nil
            rowFrames[id] = nil
        }
        return true
    }

    /// Whether the row the reader holds stands elsewhere in the window about to be shown. Behind another
    /// tab no row is on screen, and the list keeps its own place unless rows arrived above it.
    private func anchoredRowMoved(in next: DulcetLibraryWindow) -> Bool {
        guard let held = next.anchorID, let window else { return true }
        return window.items.firstIndex { $0.id.rawID == held } != next.items.firstIndex { $0.id.rawID == held }
    }

    private func anchorRequest(for window: DulcetLibraryWindow, holdsPlace: Bool) -> DulcetListAnchorRequest? {
        let anchored = window.anchorID.flatMap { raw in window.items.first { $0.id.rawID == raw }?.id }
            ?? window.anchorIndex.flatMap { window.items.indices.contains($0) ? window.items[$0].id : nil }
        let now = ContinuousClock.now
        if window.anchorIsChosen {
            guard let anchored else { return nil }
            lastChosen = (anchored, now)
            return DulcetListAnchorRequest(id: anchored, sequence: window.sequence, isChosen: true)
        }
        // The rows above a letter often arrive while the list is still scrolling to it.
        if let lastChosen, now - lastChosen.at < .milliseconds(500),
           window.items.contains(where: { $0.id == lastChosen.id }) {
            return DulcetListAnchorRequest(id: lastChosen.id, sequence: window.sequence, isChosen: true)
        }
        // Nothing to do when no row moved, or at the start of the list, where new rows should show.
        guard holdsPlace else { return nil }
        if let nearest = nearestPlace() {
            return DulcetListAnchorRequest(id: nearest.id, sequence: window.sequence, alignment: nearest.alignment)
        }
        return anchored.map { DulcetListAnchorRequest(id: $0, sequence: window.sequence) }
    }

    /// The row nearest a place the list can scroll to: held there, nothing appears to move.
    private func nearestPlace() -> (id: DulcetProviderItemID, alignment: DulcetListAnchorRequest.Alignment)? {
        var nearest: (id: DulcetProviderItemID, alignment: DulcetListAnchorRequest.Alignment, points: CGFloat)?
        for (id, _) in visible.sorted(by: { $0.value.index < $1.value.index }) {
            guard let frame = rowFrames[id], frame.intersects(listFrame) else { continue }
            for alignment in DulcetListAnchorRequest.Alignment.allCases {
                let points = distance(of: frame, from: alignment)
                if points < nearest?.points ?? .infinity { nearest = (id, alignment, points) }
            }
        }
        return nearest.map { ($0.id, $0.alignment) }
    }

    private func scheduleViewport() {
        guard !viewportScheduled else { return }
        viewportScheduled = true
        Task { @MainActor [weak self] in
            self?.viewportScheduled = false
            self?.reportViewport()
        }
    }

    private func reportViewport() {
        guard let subscription, let window, let first = visible.values.map(\.index).min(),
              let last = visible.values.map(\.index).max() else { return }
        // A device preview has no server positions. Report the viewport once the real page lands.
        guard window.itemsState != .loading || window.order != .localView else { return }
        if lastViewport.map({ $0 != (first, last) }) ?? true {
            lastViewport = (first, last)
            subscription.setViewport(first: first, last: last)
        }
        // The window never loads more than a page beyond the viewport; the reader enforces it, and
        // asking again for the same end before the list grows would only be refused. The ask re-arms
        // when the window's length or start changes: a window rebased deeper at the same length, or
        // given back to what fits the screen, can show its end with nothing left to scroll and must
        // still grow. A publication changing only freshness or coverage (a failed page) re-arms
        // nothing, or a failing page would be asked for in a loop.
        let nearEnd = last >= window.items.count - 8
        let shape = WindowShape(count: window.items.count, leadingOffset: window.leadingOffset)
        if nearEnd, window.growsAtEnd, requestedMoreAtShape != shape {
            requestedMoreAtShape = shape
            subscription.loadMore()
        }
        if first <= 4, window.leadingOffset > 0, requestedBeforeAtOffset != window.leadingOffset {
            requestedBeforeAtOffset = window.leadingOffset
            subscription.loadBefore()
        }
    }
}

/// A row on screen: its place in the window, and how many views show it (a playlist can hold a
/// song twice).
private struct VisibleRow {
    var index: Int
    var views: Int
}

/// A window's length and start: what a load more was asked for at.
private struct WindowShape: Equatable {
    let count: Int
    let leadingOffset: Int
}

// MARK: - Search

/// The search screen's subscription (§16.15). It answers from this device from the first
/// character, and from the server alongside when the reader can reach it.
@MainActor
@Observable
public final class DulcetReaderSearchModel {
    public private(set) var publication: DulcetReaderSearchPublication? {
        didSet {
            guard let publication else { previous = nil; return }
            if !publication.rows.isEmpty { previous = publication } else if publication.scope != .deviceWhileServerPending { previous = nil }
        }
    }
    /// The last answer with rows. The screen keeps it while the next words are looked up, so it doesn't go blank with each letter.
    public private(set) var previous: DulcetReaderSearchPublication?
    public private(set) var query = ""

    @ObservationIgnored private weak var session: DulcetLibrarySession?
    @ObservationIgnored private var subscription: (any DulcetLibrarySearchSubscribing)?
    @ObservationIgnored private var subscribedGeneration: Int?
    @ObservationIgnored private var subscriptionRevision = 0
    /// The session and reader generation the held publication was answered by: rows are kept across
    /// a reopen only for the reader that answered them, never another account's or server's.
    @ObservationIgnored private var publicationSource: (session: ObjectIdentifier, generation: Int)?
    /// Whether the open subscription has answered yet. Rows kept across a reopen were the last
    /// subscription's, so the reopened one's first server answer is still a fresh one.
    @ObservationIgnored private var subscriptionAnswered = false
    private let inMyLibrary: Bool

    public init(inMyLibrary: Bool = false) { self.inMyLibrary = inMyLibrary }

    public func open(in session: DulcetLibrarySession, query: String) {
        self.session = session
        self.query = query
        if subscription == nil || subscribedGeneration != session.readerGeneration {
            close()
            let revision = subscriptionRevision
            // Coming back to Search with the same text keeps the answer held for it: the reader is
            // asked again, but the screen does not flash "Searching the server..." and wait for an
            // answer it already has (§16.15, round 18). Another text's answer is not kept, nor one
            // a replaced reader gave (another account or server): that reader answered nothing for
            // this one.
            let source = (session: ObjectIdentifier(session), generation: session.readerGeneration)
            if publication?.query != query || publicationSource?.session != source.session
                || publicationSource?.generation != source.generation {
                publication = nil
                publicationSource = nil
            }
            subscribedGeneration = session.readerGeneration
            subscriptionAnswered = false
            subscription = session.subscribeSearch(inMyLibrary: inMyLibrary) { [weak self, weak session] publication in
                guard let self, let session, self.subscriptionRevision == revision,
                      publication.query == self.query else { return }
                if publication.scope.isConnectionFailure {
                    session.noteSurfaceTransportFailure(from: DulcetReaderSurface(self))
                } else if case let .deviceServerFailed(kind, _) = publication.scope, kind.isRefusedSignIn {
                    session.onSignInRefused?()
                } else if publication.scope == .serverAndDevice,
                          self.current?.scope != .serverAndDevice || !self.subscriptionAnswered {
                    session.noteFreshServerAnswer()
                    session.noteSurfaceAnswered(DulcetReaderSurface(self))
                }
                self.publication = publication
                self.publicationSource = source
                self.subscriptionAnswered = true
            }
        }
        subscription?.updateQuery(query)
    }

    /// Text typed into the field. A screen still being typed into is on show, so a subscription
    /// its disappearance closed is opened again: SwiftUI can report the screen gone while it is
    /// still showing (on Apple TV, choosing Search with a Library page pushed ran onAppear and
    /// then onDisappear with no second onAppear), which left the field waiting for an answer that
    /// could never arrive.
    public func updateQuery(_ query: String) {
        guard query != self.query else { return }
        if subscription == nil, let session {
            open(in: session, query: query)
            return
        }
        self.query = query
        if query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { previous = nil }
        subscription?.updateQuery(query)
    }

    public func close() {
        subscriptionRevision += 1
        subscription?.close()
        subscription = nil
        subscribedGeneration = nil
        session?.forgetSurface(DulcetReaderSurface(self))
    }

    /// It has been asked, and answers from this device at once.
    var isListening: Bool { subscription != nil }

    /// The publication for the text in the field: an older query's rows are not shown under a
    /// newer one.
    public var current: DulcetReaderSearchPublication? {
        guard let publication, publication.query == query else { return nil }
        return publication
    }

    /// Try Again on a failed search (§16.15). A failure of the reader itself is retried by the
    /// search: the reconnect re-runs a search by the core session's own scope, which a failure the
    /// facade states does not change, so it could leave this one as it is. Every other failure is
    /// the reconnect's, which re-runs the search after the epoch read (§16.14).
    /// A reader whose setup failed is retried by the reconnect, which makes a new reader (§16.18).
    public func retry(reconnect: () -> Void) {
        if session?.readerSetupFailed == true {
            reconnect()
        } else if case let .deviceServerFailed(kind, _)? = current?.scope, kind == .internalFailure {
            subscription?.refresh()
        } else {
            reconnect()
        }
    }
}

/// Reachability transitions (§16.14), in the unified log under the app's bundle identifier,
/// category `reachability`: the platform's reports and what the session did with each. A line names
/// the transition and a duration, never a server, a URL or a credential, so it is logged public.
@MainActor
public enum DulcetReachabilityLog {
    private static let logger = Logger(subsystem: Bundle.main.bundleIdentifier ?? "Dulcet", category: "reachability")

    public static func write(_ line: String) {
        logger.notice("\(line, privacy: .public)")
    }
}

public extension DulcetLibraryReading {
    func subscribeSearch(
        inMyLibrary: Bool,
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> any DulcetLibrarySearchSubscribing { subscribeSearch(onPublication: onPublication) }
}

extension DulcetReaderItem {
    /// An artist or album that was found, as the library's own tiles draw it, with their menu and drag.
    init?(found result: DulcetSearchResult, row: DulcetReaderSearchRow?) {
        guard result.kind != .track else { return nil }
        let artist = result.credits.first { $0.role == .albumArtist } ?? result.credits.first
        self.init(
            kind: result.kind == .artist ? "artist" : "album",
            providerInstanceID: result.id.providerInstanceID, rawID: result.id.rawID, title: result.title,
            artistName: result.kind == .album ? artist?.name : nil,
            artistRawID: result.kind == .album ? artist?.id?.rawID : nil,
            albumTitle: nil, albumRawID: nil, year: result.year, genre: nil, durationMilliseconds: nil,
            songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil, sourceContainer: nil,
            artworkKey: result.artwork.remoteReference?.artworkKey, owner: nil,
            favourite: row?.isFavourite, rating: row?.rating, playCount: nil, playability: nil,
            detailComplete: false, metadataMissing: false
        )
    }
}
