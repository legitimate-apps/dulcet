import AVFoundation
import Combine
import DulcetCore
import DulcetKit
import Foundation
import OSLog

protocol DulcetCorePlaybackEngine: DulcetApplePlaybackEngine {
    func stopForAccountChange()
    func setOutputLostWithoutItemHandler(_ handler: (@Sendable () -> Void)?)
    func presentPausedSelection(_ selection: DulcetSystemNowPlayingState?, attemptID: DulcetPlaybackAttemptID) -> Bool
    func withdrawPausedSelection(for attemptID: DulcetPlaybackAttemptID?)
    func presentWaitingSelection(_ selection: DulcetSystemNowPlayingState, attemptID: DulcetPlaybackAttemptID,
        silencing: Bool, onActivationRefused: (@Sendable () -> Void)?)
    func setWaitingSelectionPlaying(_ isPlaying: Bool)
    func setRemoteCommandRouter(_ router: (any DulcetRemotePlaybackCommandRouting)?)
    func updateRemoteCommandCapabilities(
        _ capabilities: DulcetRemoteCommandCapabilities,
        for sessionID: DulcetPlaybackSessionID
    )
    func setNowPlayingArtwork(_ imageData: Data?, for sessionID: DulcetPlaybackSessionID)
    func wakeTransportRetries(topologyChanged: Bool)
    /// What the song that plays leaves of the link for covers and for the song behind it.
    var linkRoom: DulcetPlaybackLinkRoom { get }
    var isLinkSlow: Bool { get }
    /// The sound goes to CarPlay or an AirPlay speaker, which want a song's beginning in one lot.
    var beginsInOneLot: Bool { get }
    var outputName: String? { get }
    func spareLink(while wanted: @escaping @Sendable () -> Bool)
    /// Up to where in the song that plays the music is here.
    var loadedUntil: TimeInterval { get }
    /// Whether the engine holds that prepared song open, so that Next can use it (`takeOverPreloaded`).
    /// An engine that can't take a prepared song over on request always says no.
    func holdsOpenPreload(_ attemptID: DulcetPlaybackAttemptID) -> Bool
    func holdsWholePreload(_ attemptID: DulcetPlaybackAttemptID) -> Bool
    @discardableResult func joinGroup(currentName: String?, _ connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) -> Bool
    func leaveGroup()
}

extension DulcetCorePlaybackEngine {
    func setOutputLostWithoutItemHandler(_ handler: (@Sendable () -> Void)?) {}
    var linkRoom: DulcetPlaybackLinkRoom { .ample }
    var isLinkSlow: Bool { false }
    var beginsInOneLot: Bool { false }
    var outputName: String? { nil }
    func spareLink(while wanted: @escaping @Sendable () -> Bool) {}
    var loadedUntil: TimeInterval { 0 }
    func holdsOpenPreload(_ attemptID: DulcetPlaybackAttemptID) -> Bool { false }
    func holdsWholePreload(_ attemptID: DulcetPlaybackAttemptID) -> Bool { false }
    @discardableResult func joinGroup(currentName: String?, _ connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) -> Bool { true }
    func leaveGroup() {}
    func presentPausedSelection(_ selection: DulcetSystemNowPlayingState?, attemptID: DulcetPlaybackAttemptID) -> Bool { false }
    func withdrawPausedSelection(for attemptID: DulcetPlaybackAttemptID?) {}
    func presentWaitingSelection(_ selection: DulcetSystemNowPlayingState, attemptID: DulcetPlaybackAttemptID,
        silencing: Bool, onActivationRefused: (@Sendable () -> Void)?) {
        withdrawPausedSelection(for: nil)
    }
    func setWaitingSelectionPlaying(_ isPlaying: Bool) {}
    func setNowPlayingArtwork(_ imageData: Data?, for sessionID: DulcetPlaybackSessionID) {}
    func wakeTransportRetries(topologyChanged: Bool) {}
}

extension DulcetAVPlayerEngine: DulcetCorePlaybackEngine {}

/// What this process has done with scrobble effects, as counted by the core facade. Only
/// `submittedPlaysDelivered` says a play reached the server: it moves on an `ok` envelope for
/// `scrobble submission=true` and on nothing else. A persisted play is durable, not delivered.
struct DulcetScrobbleDeliveryReport: Equatable, Sendable {
    let submittedPlaysPersisted: Int
    let submittedPlaysDelivered: Int
    let submittedPlaysPending: Int
    let submittedPlayFailedAttempts: Int
    let nowPlayingSent: Int
    let nowPlayingDropped: Int
    /// Plays the server refused as its own three times (the track is gone) while it accepted others,
    /// and the outbox dropped. A diagnostic counter: only the debug marker shows it.
    let submittedPlaysRefusedDropped: Int

    init(_ dto: ApplePlaybackDeliveryReportDto) {
        submittedPlaysPersisted = Int(dto.submittedPlaysPersisted)
        submittedPlaysDelivered = Int(dto.submittedPlaysDelivered)
        submittedPlaysPending = Int(dto.submittedPlaysPending)
        submittedPlayFailedAttempts = Int(dto.submittedPlayFailedAttempts)
        nowPlayingSent = Int(dto.nowPlayingSent)
        nowPlayingDropped = Int(dto.nowPlayingDropped)
        submittedPlaysRefusedDropped = Int(dto.submittedPlaysRefusedDropped)
    }
}

/// A gapless preload in flight (spec §12.8): registered in the core, then resolved, then held by
/// the engine behind the current item until it reports `AdvancedToPreloaded`.
private struct DulcetPreloadInFlight {
    let attemptID: String
    let sessionID: String
    let track: DulcetTrack
    let soundCheck: DulcetSoundCheckSession
    var resolve: (any ApplePlaybackWireOperation)?
    weak var resource: DulcetURLSessionPlaybackResource?
    var qualityRead: DulcetQualityRead?
    var localCodec: String?
    var isStreamCache = false
    var corePlan: AppleRemotePlaybackPlanDto?
    /// Whether it was asked for in Dolby Atmos (spec §29.4), so a change of the setting or the
    /// output can tell whether it still says what the next song should be.
    var asksForAtmos = false
    var localMix: DulcetLocalMix?
    /// The engine reported it ready: the Dolby Atmos mark may show once it is promoted.
    var ready = false
    /// A stream-cache copy was held back for its Atmos request: if the mix does not come, the
    /// preload is made again from the copy.
    var heldCache = false
    var inEngine = false
    /// The current item has ended naturally and the core holds that end for this preload: the
    /// engine is handing over to it, and `AdvancedToPreloaded` is on its way.
    var endHeld = false
    /// Pause was pressed since, so the song that follows opens paused, also when it isn't this one.
    var isPausedAtEnd = false
    /// The current song ran dry while this partial preload was held; check quality once buffering ends.
    var recheckAfterBuffering = false
    /// It comes as a file that begins with the change into it (DJ mode).
    var mix: DjChange?
}

@MainActor
final class DulcetCorePlaybackController: DulcetPlaybackControlling, DulcetQueueEditing, DulcetQueueIdentifying, DulcetListenPlaying,
    DulcetSleepTimerControlling {
    private static let log = Logger(subsystem: "com.legitimateapps.dulcet", category: "PlaybackRecovery")
    /// One line per stage of a start, so a start can be timed stage by stage from the device log.
    private static let startLog = Logger(subsystem: "com.legitimateapps.dulcet", category: "PlaybackStart")
    private let identityDatabaseName: String
    private var accountIdentityAccess: AppleServerIdentityAccess?
    private var hasIdentityAuthority: Bool { !identityRejected && accountIdentityAccess?.authorized != false }
    private let queueClient: ApplePlaybackQueueClient
    private let engine: any DulcetCorePlaybackEngine
    private let configureOfflineDelivery: () -> ApplePlaybackDeliveryConfigurationOutcomeDto
    private let downloadController: (any DulcetDownloadControlling)?
    private let artworkFetcher: (any DulcetArtworkFetching)?
    private let artworkFetchGate: DulcetArtworkFetchGate?
    var loadSystemArtwork: ((DulcetArtworkFetchRequest, @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void) -> (any DulcetArtworkFetchOperation)?)?
    var cachedSystemArtwork: ((DulcetArtworkReference) -> Data?)?
    private var artworkOperations: [String: any DulcetArtworkFetchOperation] = [:]
    private var requestedDeviceOnlyArtwork = false
    private var artworkRequestedSessions: Set<String> = []
    /// System-size covers of the tracks around the current one, fetched ahead so a skip's first
    /// Now Playing entry already carries its cover. Bounded; oldest first.
    /// Covers fetched for the system's Now Playing; `systemSize` is false for a smaller copy
    /// the fetcher fell back to, which may paint first but never stops the system-size fetch.
    private var heldSystemArtwork: [(reference: DulcetArtworkReference, data: Data, systemSize: Bool)] = []
    /// Neighbour covers that found no system-size picture: not fetched again until the next start.
    private var artworkPrefetchMisses: Set<DulcetArtworkReference> = []
    private var artworkPrefetches: [DulcetArtworkReference: UInt64] = [:]
    private var artworkPrefetchOperations: [DulcetArtworkReference: any DulcetArtworkFetchOperation] = [:]
    private var artworkPrefetchToken: UInt64 = 0
    /// Sessions waiting on a prefetch already in flight for their cover, rather than fetching it twice.
    private var artworkPrefetchWaiters: [DulcetArtworkReference: Set<String>] = [:]
    private static let heldSystemArtworkLimit = 8
    private var preload: DulcetPreloadInFlight?
    /// The lighter version of the song that plays, read from where the original will have run dry (spec §12.5).
    private struct LighterAhead {
        let session: String
        let read: DulcetQualityRead
        var resolve: (any ApplePlaybackWireOperation)?
        var resource: DulcetURLSessionPlaybackResource?
        /// Nil until it is at hand, and for a version that is on this device anyway.
        var plan: DulcetPlaybackPlan?
    }
    private var lighterAhead: LighterAhead?
    /// Set after a preload met `Server.Busy`: no preload is attempted before this instant, so a
    /// busy server's own `Retry-After` is honoured rather than re-attacked (spec §12.2, §12.8).
    private var preloadSuppressedUntil: ContinuousClock.Instant?
    /// The next song, prepared and lost while its server was away for a moment, and when to prepare it again.
    private var preloadRetry: (itemID: DulcetProviderItemID, failures: Int, at: ContinuousClock.Instant?)?
    private weak var currentResource: DulcetURLSessionPlaybackResource?
    private var currentPlanIsTranscoded = false
    /// Only actual progress from this remote attempt can establish that the server returned.
    private var currentRemoteAttemptID: String?
    private let clock = ContinuousClock()
    /// Every preload lifecycle step, in order, for tests and diagnostics. Content-free.
    private(set) var preloadLog: [String] = []
    private var wireSource: DulcetCorePlaybackWireSource?
    private var wireAccessEnabled = false
    private var wireClient: ApplePlaybackWireClient? {
        wireAccessEnabled && hasIdentityAuthority ? wireSource?.select()?.client : nil
    }
    private var routeRecoveryTask: Task<Void, Never>?
    private var routeRecoveryBegan: ContinuousClock.Instant?
    /// The attempt recovery started by itself, rather than a person's Play or Try Again.
    private var attemptStartedByRecovery: String?
    private var routeRecoveryDelayMilliseconds: Int64 = 2_000
    private var heldRouteFailureAttempt: String?
    private var pausedRouteAttempt: String?
    /// Automatic recovery episodes route recovery has started for one queue entry, and the
    /// position the last one failed at. Progress resets the outage recovery clock, so a song that
    /// fails again at the same place (a stall the watchdog reports, a decoder that hangs) would
    /// otherwise be restarted forever, opening a new stream each time. Counting per recovery
    /// episode — rather than per failed probe inside one continuous outage — lets a single outage
    /// probe until the 30-minute ceiling while still capping repeated same-spot drop loops at 5.
    /// A failure more than 30 s of song past the previous one is a new loss and starts the count
    /// again.
    private var routeRecoveryRestarts: (queueEntryID: String, count: Int, failedAtMilliseconds: Int64)?
    private var boundaryTransportRecoveryAttempt: String?
    /// The attempt the engine last reported failed. The engine still reports device events
    /// (an interruption, a lost output) for it, which must reach recovery but not the core.
    private var lastFailedAttemptID: String?
    private var serverFailure: (attempt: String, code: Int)?
    /// Where the song stood when the failure route recovery now holds was reported.
    private(set) var routeRecoveryFailedAtMilliseconds: Int64 = 0
    private static let routeRecoveryRestartLimit = 5
    /// Per-queue-entry cap on automatic recovery episodes without sustained playback progress past
    /// the failure position, and separate per-item cap on failed preloads. Ordinary outages clear
    /// the episode count once recovered playback delivers real audio past the failure point;
    /// explicit Play, Retry, Next/Previous, natural completion, and sign-out also reset it.
    static let defaultMaxAutomaticStreamRefetches = 5
    static let sustainedRecoveryProgressMilliseconds: Int64 = 5_000
    var maxAutomaticStreamRefetches = defaultMaxAutomaticStreamRefetches
    private var automaticRecoveryEpisodesByEntry: [String: Int] = [:]
    private var recoveryConfirmBaselineByEntry: [String: Int64] = [:]
    private var automaticPreloadFailuresByItem: [DulcetProviderItemID: Int] = [:]
    private var retryLimitReachedForCurrentTrack = false
    /// Route-recovery monotonic clock, sleeper, and outage ceiling (spec §12.9). The ceiling and
    /// slow-probe threshold come from ``DulcetPlaybackTransportRetryPolicy`` and are never
    /// persisted; tests override the clock, sleeper, or budget for deterministic checks.
    private static let routeRecoverySlowProbeAfterMilliseconds: Int64 =
        Int64(DulcetPlaybackTransportRetryPolicy.outageSlowProbeAfter * 1_000)
    private static let routeRecoverySlowProbeIntervalMilliseconds: Int64 =
        Int64(DulcetPlaybackTransportRetryPolicy.outageSlowProbeInterval * 1_000)
    private static let tlsRecoveryBudgetMilliseconds: Int64 =
        Int64(DulcetPlaybackTransportRetryPolicy.tlsRecoveryBudget * 1_000)
    var routeRecoveryBudgetMilliseconds: Int64 =
        Int64(DulcetPlaybackTransportRetryPolicy.outageMaximumDuration * 1_000)
    var routeRecoveryConnectionsEnrolledOverride: Bool? = nil
    private var routeRecoveryError: DulcetPlaybackFailure = .transport
    var routeRecoveryNow: () -> ContinuousClock.Instant = { ContinuousClock.now }
    var routeRecoverySleep: @MainActor (Int64) async throws -> Void = { milliseconds in
        try await Task.sleep(for: .milliseconds(milliseconds))
    }
    private var serverOffsetAttempt: (id: String, milliseconds: Int64)?
    /// The listener's intent for the selection, including while its title or media is still opening.
    private var routePlaybackWanted = false
    /// The session that Play on a list, Next or the end of a song brought up. Nobody chose that song itself.
    private var takesAnySong: String?
    /// The session of a song somebody tapped. While it hasn't sounded, a lost server doesn't put another one in its place.
    private var chosenSong: String?
    /// Recovery can expire without the listener having asked for silence.
    private var failedWhilePlaying: String?
    var wantsPlaybackConnectionRecovery: Bool { routePlaybackWanted && wireClient != nil && hasIdentityAuthority }
    var onPlaybackTransportRecovery: (@MainActor () -> Void)?
    var onAutoplayTransportRecovery: (@MainActor () -> Void)?
    /// Playback gave up on the server while the device has a network. Nothing else would ask again:
    /// the path did not change, and an open screen may have no read of its own to fail.
    var onPlaybackGaveUpOnServer: (@MainActor () -> Void)?
    private var serverAvailable = true
    private var identityRejected = false
    private var networkAvailable = true
    private var resolving: (directive: ApplePlaybackStartDirectiveDto, operation: any ApplePlaybackWireOperation)?
    /// A restored queue can have entries chosen by a previous process whose metadata was never read.
    var lookupQueuedTrack: ((DulcetProviderItemID, @escaping @MainActor (DulcetTrack?) -> Void)
        -> (any DulcetLibraryReaderCancellable)?)?
    var startTrackLookupSleep: @MainActor () async throws -> Void = {
        // Bound automatic lookups while there is still time to retry during the engine's
        // ten-second empty-queue audio assertion.
        try await Task.sleep(for: .seconds(4))
    }
    private var startingTrackLookup: (id: UUID, operation: (any DulcetLibraryReaderCancellable)?, deadline: Task<Void, Never>?)?
    private var preloadingTrackLookup: (id: String, trackID: DulcetProviderItemID, operation: (any DulcetLibraryReaderCancellable)?)?
    private(set) var preloadLookupRetry: (trackID: DulcetProviderItemID, at: ContinuousClock.Instant?)?
    /// The preload needs a song the metadata fill is already asking for, and goes on with its answer.
    /// It outlives a lost connection: the fill asks again on the next one.
    private var preloadAwaitsFill = false
    private var restoringTrackLookup: (any DulcetLibraryReaderCancellable)?
    private var restoreLookupEntryID: String?
    /// Upcoming queue entries whose metadata was never read by a previous process (§14.8). The
    /// core keeps their identities; Up Next can only show an entry the catalog can name, so each
    /// is looked up once per playback binding and merged into the catalog (§14.8).
    private struct QueueMetadataFill {
        let trackID: DulcetProviderItemID
        var operation: (any DulcetLibraryReaderCancellable)?
    }
    /// At most this many entries after the current one are filled, as Android does.
    static let queueMetadataFillLimit = 25
    /// At most this many lookups are asked for at once. The reader answers four reads at a time,
    /// and the start and preload lookups, which playback waits on, must never queue behind these.
    static let queueMetadataFillConcurrency = 2
    private var queueMetadataFillLookups: [UUID: QueueMetadataFill] = [:]
    /// Rows asked since the last outside event, including every row with a lookup still out, so
    /// a fill continuing its own batch never asks a row twice.
    private var queueMetadataFillAttempted: Set<DulcetProviderItemID> = []
    /// Which server connection the lookups belong to: an answer to a connection that ended is
    /// dropped, and the next connection asks again.
    private var queueMetadataFillServerRun: UInt64 = 0
    /// Explicit fixture injection only; ordinary app composition leaves it absent.
    var fixtureRequestOrigin: ((AppleRemotePlaybackPlanDto) -> String?)?
    /// Allows native boundary tests to hold a real core result after cancellation.
    var resolvePlayback: (ApplePlaybackWireClient, PlaybackResolveRequest,
        @escaping (ApplePlaybackResolutionOutcomeDto) -> Void) -> any ApplePlaybackWireOperation = {
        $0.startResolve(request: $1, completion: $2)
    }
    private var account: PlaybackEndpointAccount?
    private var presentationAccount: DulcetPlaybackAccount?
    /// tvOS has no download owner; retain only aliases authenticated during this playback binding.
    private var authenticatedUsernameAliases: Set<String> = []
    private var catalog: [DulcetProviderItemID: DulcetTrack] = [:] {
        didSet { catalogRevision &+= 1 }
    }
    private var catalogRevision = 0
    private var progressingSessions: Set<String> = []
    private var restoredPausedSessions: Set<String> = []
    /// The attempt waiting for the download store to read this device's files (see `start`).
    private var attemptAwaitingLocalMedia: String?
    /// The attempt that already waited for the download store: it starts with what the store
    /// has, so a store that settles without reading its files (an error) cannot hold it.
    private var attemptSettledLocalMedia: String?
    /// The attempt waiting for the saved account to finish signing in, and how to start it then.
    private var startAwaitingConnection: (attemptID: String, overOtherAudio: Bool, start: @MainActor () -> Void)?
    /// Whether another app is playing. Only iOS says; a waiting song has no player item to be told.
    var otherAudioIsPlaying: @MainActor () -> Bool = {
        #if os(iOS)
        AVAudioSession.sharedInstance().isOtherAudioPlaying
        #else
        false
        #endif
    }
    /// Signing in to the saved account is under way, so this controller's wire is still to come.
    private var connectionPending = false
    /// The sign-in found no server and will be tried again while a song waits for it. That song goes
    /// on waiting, as one caught in a dropout does, for as long as a dropout is waited for.
    private var waitsForAnotherSignIn: Task<Void, Never>?
    /// The current start took the place of a song that waited for the sign-in, and may wait as it did.
    private var followsWaitingSong = false
    private var awaitsSignIn: Bool { connectionPending || waitsForAnotherSignIn != nil }
    /// How long a start waits for the download store before going ahead without it.
    var localMediaSettleLimit: Duration = .seconds(10)
    private var presentationHandler:
        (@MainActor (DulcetPlaybackPresentation) -> Void)?
    private var activeDirectiveIdentity: String?
    private var pendingStarts: [String: PendingStart] = [:]
    /// Fences event/completion tasks already dispatched by a retired account's engine work.
    private var mediaBindingGeneration: UInt64 = 0
    private var artworkAccessGeneration: UInt64 = 0
    var onRemotePlaybackChoice: (@MainActor () -> Void)?
    private lazy var remoteBridge = DulcetCoreRemoteCommandBridge { [weak self] command in
        self?.handleRemoteCommand(command) == true
    }

    private(set) var currentPresentation: DulcetPlaybackPresentation = .unavailable
    /// The latest track the core skipped past (spec §12.12). Every presentation carries it, so a
    /// surface sees a new one exactly once, by its sequence, whatever is published after it.
    private var skipNotice: DulcetSkippedTrackNotice?
    private var skipNoticeSequence = 0
    /// AutoPlay's track search (spec §14.8), one at a time.
    private lazy var autoplayClient = AppleAutoplayClient(databaseName: identityDatabaseName)
    private var autoplayOperation: (any AppleLibraryBrowseOperation)?
    private var autoplayToken: UUID?
    private var autoplayKey: String?
    private var autoplayAccessRefused = false
    private var autoplaySuppressedUntil: ContinuousClock.Instant?
    private var autoplayRetryAfter: ContinuousClock.Instant?
    private var autoplayRetry: Task<Void, Never>?
    private var autoplayFailures = 0
    private var autoplayHadSession = false
    private var autoplayWait: (session: ApplePlaybackCoreSessionDto, limit: Task<Void, Never>)?
    /// The boundary can complete synchronously or deliver after cancellation.
    struct AutoplayAnswer {
        let tracks: [DulcetTrack]?
        let errorKind: String?
        let retryAfterMilliseconds: Int64?
        /// A station's page: how many songs the server sent, and the order it pinned (§29.4).
        var station: (returned: Int, session: String?)? = nil
    }
    var startAutoplayCandidates: ((AppleLibraryBrowseRequest, String, [String], Int32,
        @escaping (AutoplayAnswer) -> Void) -> any AppleLibraryBrowseOperation)?
    private var authenticationFailureHandler: (@MainActor () -> Void)?

    func setAuthenticationFailureHandler(_ handler: @escaping @MainActor () -> Void) {
        authenticationFailureHandler = handler
    }

    /// The crossfade last told to the engine, per attempt (spec §12.8). Nothing is sent while
    /// every boundary is gapless, so an engine that never crossfades sees no new command.
    private var sentCrossfade: (attemptID: String, milliseconds: Int64)?
    /// The sleep timer (spec §12.13). A timed choice counts down on the continuous clock, which
    /// keeps counting while the device sleeps; the other two are the queue's stop point.
    private var sleepChoice: DulcetSleepTimerChoice?
    private var sleepEndsAt: Date?
    private var sleepCountdown = SleepTimerCountdown(fadeMilliseconds: 10_000)
    /// A minute and the fade, in milliseconds. Tests shorten them; nothing else changes them.
    var sleepTimerTiming: (minute: Int64, fade: Int64) = (60_000, 10_000)
    private lazy var sleepEpoch = clock.now
    private var sleepTicker: Task<Void, Never>?
    /// The gain the sleep fade last set; 1 is the engine's own level.
    private var sleepGain = 1.0
    /// Dulcet's own volume, which a Mac sets; the sleep fade works under it.
    private var outputGain = 1.0

    convenience init(
        databaseName: String = "dulcet.db",
        engine: DulcetAVPlayerEngine = DulcetAVPlayerEngine(),
        downloadController: (any DulcetDownloadControlling)? = nil,
        artworkFetcher: (any DulcetArtworkFetching)? = nil,
        artworkFetchGate: DulcetArtworkFetchGate? = nil
    ) {
        #if os(macOS) || os(iOS)
        let downloadRootPath = (downloadController as? DulcetCoreDownloadController)?.downloadRootPath
        #else
        let downloadRootPath: String? = nil
        #endif
        self.init(
            queueClient: ApplePlaybackQueueClient(databaseName: databaseName, downloadRootPath: downloadRootPath),
            engine: engine,
            catalog: [],
            downloadController: downloadController,
            artworkFetcher: artworkFetcher,
            artworkFetchGate: artworkFetchGate,
            identityDatabaseName: databaseName
        )
    }

    init(
        queueClient: ApplePlaybackQueueClient,
        engine: any DulcetCorePlaybackEngine,
        catalog tracks: [DulcetTrack],
        downloadController: (any DulcetDownloadControlling)? = nil,
        artworkFetcher: (any DulcetArtworkFetching)? = nil,
        artworkFetchGate: DulcetArtworkFetchGate? = nil,
        configureOfflineDelivery: (() -> ApplePlaybackDeliveryConfigurationOutcomeDto)? = nil,
        identityDatabaseName: String = ":memory:"
    ) {
        self.identityDatabaseName = identityDatabaseName
        self.queueClient = queueClient
        self.engine = engine
        self.configureOfflineDelivery = configureOfflineDelivery ?? { queueClient.configureOfflineDelivery() }
        // A queue may hold one song twice (a playlist, a station that came round): one catalog entry.
        catalog = Dictionary(tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest })
        self.downloadController = downloadController
        self.artworkFetcher = artworkFetcher
        self.artworkFetchGate = artworkFetchGate
            ?? (artworkFetcher as? any DulcetArtworkGateProviding)?.artworkFetchGate
        // Two songs that come in pieces of one size have as many bytes at the same moment of their starts.
        var arrived: (song: ObjectIdentifier?, bytes: UInt64) = (nil, 0)
        self.artworkFetchGate?.isSongArriving = { [weak self] in
            let resource = self?.currentResource
            let now = (song: resource.map(ObjectIdentifier.init), bytes: resource?.receivedPlaybackBytes ?? 0)
            defer { arrived = now }
            return now.bytes != 0 && now != arrived
        }
        self.artworkFetchGate?.isLinkSlow = { [weak self] in self?.engine.isLinkSlow == true || self?.pagesComeSlowly == true }
        engine.spareLink { [weak covers = self.artworkFetchGate] in covers?.isBusy == true }
        installEngineListener()
        engine.setRemoteCommandRouter(remoteBridge)
        soundCheckChanges = NotificationCenter.default.publisher(for: DulcetSoundCheckSetting.didChange)
            .sink { [weak self] _ in
                Task { @MainActor [weak self] in
                    guard let self, let preload = self.preload, !preload.endHeld, preload.mix == nil else { return }
                    self.discardPreload(preload, reason: "sound-check")
                    self.requestPreloadIfNeeded()
                }
            }
        downloadController?.setMediaBindingWillChangeHandler { [weak self] nextAccount in
            guard let self, !hasSameMediaBinding(as: nextAccount) else { return }
            invalidatePlaybackForMediaBindingChange()
        }
        downloadController?.setMediaBindingWillBeReplacedHandler { [weak self] in
            self?.invalidatePlaybackForMediaBindingChange()
        }
        #if os(tvOS)
        atmosOutput.setChangeHandler { [weak self] in
            Task { @MainActor [weak self] in self?.atmosInputsChanged(reason: "atmos-route") }
        }
        #endif
    }

    private func installEngineListener() {
        let generation = mediaBindingGeneration
        engine.setOutputLostWithoutItemHandler { [weak self] in
            Task { @MainActor [weak self] in
                guard let self, generation == mediaBindingGeneration else { return }
                _ = withdrawPlayForSystemPause(nil)
            }
        }
        engine.setEventListener { [weak self] event in
            Task { @MainActor [weak self] in
                guard let self, generation == mediaBindingGeneration else { return }
                receiveEngineEvent(event)
            }
        }
    }

    private func hasSameMediaBinding(as next: DulcetPlaybackAccount) -> Bool {
        guard let account else { return false }
        let identity = MediaBindingIdentity.shared
        if identity.sameBinding(
            firstProviderInstanceId: account.providerInstanceId,
            firstNormalizedBaseUrl: account.normalizedBaseUrl,
            firstUsername: account.username,
            secondProviderInstanceId: next.providerInstanceID,
            secondNormalizedBaseUrl: next.normalizedServerURL,
            secondUsername: next.username
        ) { return true }
        if let presentationAccount, let downloadController {
            return downloadController.isSameMediaBinding(first: presentationAccount, second: next)
        }
        return downloadController == nil && account.providerInstanceId == next.providerInstanceID &&
            authenticatedUsernameAliases.contains(account.username) &&
            authenticatedUsernameAliases.contains(next.username) &&
            identity.canonicalServerUrl(normalizedBaseUrl: account.normalizedBaseUrl) ==
                identity.canonicalServerUrl(normalizedBaseUrl: next.normalizedServerURL)
    }

    /// Must finish in the caller's MainActor turn, before the download adapter opens a new
    /// binding. Cancelled callbacks may still arrive; their generation cannot prepare old media.
    private func invalidatePlaybackForMediaBindingChange() {
        resetRouteRecovery()
        automaticRecoveryEpisodesByEntry = [:]
        recoveryConfirmBaselineByEntry = [:]
        automaticPreloadFailuresByItem = [:]
        retryLimitReachedForCurrentTrack = false
        routePlaybackWanted = false
        failedWhilePlaying = nil
        currentSoundCheck = nil
        pendingSeek = nil
        unreportedJump = nil
        atmosSwitchSession = nil
        queueGeneration += 1
        mediaBindingGeneration &+= 1
        engine.setEventListener(nil)
        engine.setOutputLostWithoutItemHandler(nil)
        retireStart()
        cancelQueueMetadataFill()
        abandonPreload(reason: "media-binding")
        cancelArtwork()
        cancelAutoplay(clearRetry: true)
        resetQualityHistory()
        forgetDJ()
        pendingStarts = [:]
        activeDirectiveIdentity = nil
        attemptAwaitingLocalMedia = nil
        startAwaitingConnection = nil
        waitsForAnotherSignIn?.cancel()
        waitsForAnotherSignIn = nil
        attemptSettledLocalMedia = nil
        currentRemoteAttemptID = nil
        let session = queueClient.snapshot().snapshot?.currentSession
        wireSource?.revoke()
        engine.stopForAccountChange()
        // The retired listener is deliberately fenced. Retire the core session synchronously
        // too, rather than leaving an old Progressing session behind the new delivery binding.
        // Only once: after a removal the same session would leave its place among the deleted rows.
        if let session, account != nil {
            _ = queueClient.recordSkipped(attemptId: session.attemptId,
                positionMilliseconds: max(0, session.positionMilliseconds), reason: "user")
        }
        wireSource = nil
        wireAccessEnabled = false
        account = nil
        presentationAccount = nil
        authenticatedUsernameAliases = []
        catalog = [:]
        progressingSessions = []
        restoredPausedSessions = []
        preloadSuppressedUntil = nil
        sentCrossfade = nil
        skipNotice = nil
        _ = queueClient.setStopPoint(stopPoint: nil)
        cancelSleepTimer()
        refreshQueueAvailability()
        emitPresentation(.unavailable)
        installEngineListener()
    }

    /// The device's streaming-quality setting (spec §12.5). Each resolve reads it; a change drops
    /// a gapless preload resolved at the old quality and asks for a new one, so the next item plays
    /// at the new quality. What is playing is never re-resolved or restarted for it.
    var streamingQuality: DulcetCoreStreamingQuality? {
        didSet {
            discoverAutomaticQuality()
            streamingQuality?.onPathChange = { [weak self] in
                guard let self else { return }
                invalidateMeasurements()
            }
            streamingQuality?.onQualityChange = { [weak self] in self?.streamingQualityChanged() }
        }
    }

    /// The device's AutoPlay and crossfade settings (spec §14.8, §12.8). Without one AutoPlay is
    /// off and every boundary is gapless.
    var listeningSettings: DulcetCoreListeningSettings? {
        didSet {
            listeningSettings?.onChange = { [weak self] in self?.applyListeningPreference() }
            applyListeningPreference()
        }
    }

    /// The device's Dolby Atmos setting (spec §29.4). Each start decides from it and the output
    /// at that moment; a change re-decides a preload decided the other way. Only the switch in Now
    /// Playing changes what is playing.
    var dolbyAtmos: DulcetCoreDolbyAtmos? {
        didSet {
            dolbyAtmos?.onChange = { [weak self] in self?.atmosInputsChanged(reason: "atmos-setting") }
            dolbyAtmos?.onSwitch = { [weak self] in self?.switchAtmos(on: $0) }
            atmosOutput.setChangeHandler { [weak self] in
                Task { @MainActor [weak self] in self?.atmosInputsChanged(reason: "atmos-route") }
            }
        }
    }
    // A retry changes attempt IDs. Keep the listen's original stereo level, including bypass.
    private var currentSoundCheck: (sessionID: String, level: DulcetSoundCheckSession)?
    private var soundCheckChanges: AnyCancellable?
    private lazy var atmosOutput = DulcetAtmosOutputMonitor()
    /// The attempt whose plan asked for the mix, and whether the engine has it ready: the mark
    /// shows only then, so a stereo fallback or a refused mix never shows it.
    private var atmosAttempt: (attemptID: String, item: DulcetProviderItemID, ready: Bool, localMix: DulcetLocalMix?)?
    /// Songs the server answered "no mix" for (error 70) since the app started, on the current
    /// song or the next one's preload: they play stereo.
    private var missingMixItems: Set<DulcetProviderItemID> = []
    /// Songs whose next start or preload is stereo once: their Atmos request did not come
    /// through while a stream-cache copy was held back, so the copy plays (spec §29.4).
    private var stereoOnceItems: Set<DulcetProviderItemID> = []
    /// The current attempt a stream-cache copy is held back for. Until it is ready, a failure or
    /// a stereo answer plays the copy instead.
    private var atmosHeldCache: (attemptID: String, item: DulcetProviderItemID)?
    /// The stereo replacement of an Atmos start: resolved from its position like a route
    /// recovery, so a capped stream starts there through the server's offset where it has one.
    private var stereoReplacementAttempt: String?

    private func asksForAtmos(_ track: DulcetTrack) -> Bool {
        guard let dolbyAtmos, !missingMixItems.contains(track.id), !stereoOnceItems.contains(track.id) else { return false }
        return DulcetAtmosDecision.asksForAtmos(mode: dolbyAtmos.mode, output: atmosOutput.current,
                                                songHasMix: track.hasAtmosMix)
    }

    private var currentOutputName: String { engine.outputName ?? DulcetPlaybackStrings.thisDevice }

    private func refreshOutputName() {
        guard let nowPlaying = currentPresentation.nowPlaying else { return }
        let name = currentOutputName
        guard nowPlaying.outputName != name else { return }
        emitPresentation(.init(status: currentPresentation.status, nowPlaying: nowPlaying.withOutputName(name)))
    }

    private func atmosInputsChanged(reason: String) {
        refreshOutputName()
        guard let preload, !preload.endHeld, preload.mix == nil, asksForAtmos(preload.track) != preload.asksForAtmos else { return }
        // The next song was decided for the old setting or output: decide it again. What plays
        // now goes on as it is.
        discardPreload(preload, reason: reason)
        requestPreloadIfNeeded()
    }

    /// The listen whose switch in Now Playing was used, until the song has followed it.
    private var atmosSwitchSession: String?

    /// On or Off in Now Playing. Unlike the setting's own change, the song that plays follows: the
    /// same listen, from the same place, playing or paused as it was.
    private func switchAtmos(on: Bool) {
        guard let dolbyAtmos else { return }
        let session = queueClient.snapshot().snapshot?.currentSession
        if on, let session {
            // Asked for by hand: ask the server again even if it had no mix the last time.
            missingMixItems.remove(.init(providerInstanceID: session.providerInstanceId, rawID: session.rawId))
        }
        dolbyAtmos.setMode(.switched(on: on, output: atmosOutput.current))
        atmosSwitchSession = session?.playbackSessionId
        settleAtmosSwitch()
    }

    /// Changes the song once it stands still: not while it opens, jumps, hands over or recovers.
    /// Each of those ends in an event or an outcome that asks again. A song that failed or ended
    /// starts by the new setting when it is played again.
    private func settleAtmosSwitch() {
        guard let wanted = atmosSwitchSession else { return }
        guard let session = queueClient.snapshot().snapshot?.currentSession, session.playbackSessionId == wanted,
              session.phase != Self.failedPhase, session.phase != Self.stoppedPhase,
              let track = catalog[.init(providerInstanceID: session.providerInstanceId, rawID: session.rawId)] else {
            atmosSwitchSession = nil
            return
        }
        guard pendingStarts[session.attemptId] == nil, attemptAwaitingLocalMedia != session.attemptId,
              startAwaitingConnection?.attemptID != session.attemptId,
              pendingSeek == nil, unreportedJump?.attemptID != session.attemptId,
              // A recovered song that was paused meanwhile keeps its hold until it plays again.
              routeRecoveryTask == nil, heldRouteFailureAttempt == nil || !routePlaybackWanted,
              preload?.endHeld != true else { return }
        atmosSwitchSession = nil
        let mix = asksForAtmos(track)
        guard mix != atmosPlaying(session.attemptId) else { return }
        Self.log.notice("atmos switched mix=\(mix, privacy: .public) playing=\(self.routePlaybackWanted, privacy: .public)")
        atmosAttempt = nil
        atmosHeldCache = nil
        _ = record(.failedBeforeStart(attemptID: .init(session.attemptId), error: .transport), awaitingRouteRecovery: true)
        let transition = queueClient.retryCurrentWithoutMix(failedAttemptId: session.attemptId,
            resumePositionMilliseconds: -1, shouldAutoPlay: routePlaybackWanted)
        guard transition.errorKind == nil, let directive = transition.startDirective else { publish(transition); return }
        // A capped stereo stream starts at the position itself: it cannot jump there.
        if !mix { stereoReplacementAttempt = directive.attemptId }
        execute(.stop(commandID: commandID("atmos-switch")))
        start(directive, allowsUnavailableServerProbe: true,
              continuingAtBoundary: progressingSessions.contains(session.playbackSessionId))
    }

    /// After the event or outcome at hand has been dealt with.
    private func settleAtmosSwitchNext() {
        guard atmosSwitchSession != nil else { return }
        Task { [weak self] in self?.settleAtmosSwitch() }
    }

    private(set) var currentRead: DulcetQualityRead?
    /// The listen whose opening goes out again, and what it asks for at most.
    private var automaticRetry: (session: String, quality: StreamingQuality)?
    private var committedQuality: (session: String, quality: StreamingQuality)?
    private var sourceRates: [DulcetProviderItemID: Int32] = [:]
    private var windows: [(instant: ContinuousClock.Instant, speed: Int32)] = []
    private var measurementStart = ContinuousClock.now
    private var choiceStart = ContinuousClock.now
    private var successorBytes: UInt64 = 0
    // Retain the decision across discard, deferred preparation and buffering retries.
    private var successorChoice: (session: String, id: DulcetProviderItemID, quality: StreamingQuality, replaced: Bool)?

    private var freshWindows: [(instant: ContinuousClock.Instant, speed: Int32)] { windows(within: .seconds(30)) }

    private func windows(within age: Duration) -> [(instant: ContinuousClock.Instant, speed: Int32)] {
        windows.filter { $0.instant.duration(to: clock.now) < age }
    }

    private func recentSpeed(within age: Duration = .seconds(30)) -> Int32 {
        let rates = windows(within: age).map(\.speed).sorted()
        return rates.isEmpty ? 0 : rates[rates.count / 2]
    }

    private static func wholeSpeed(_ kbps: Double) -> Int32 { Int32(min(Double(Int32.max), max(1, kbps.rounded()))) }

    /// What the last windows carried together, for a song that has run out of data.
    private var steadySpeed: Int32 {
        let speeds = freshWindows.map { Double($0.speed) }
        return speeds.isEmpty ? 0 : Self.wholeSpeed(Double(speeds.count) / speeds.reduce(0) { $0 + 1 / $1 })
    }

    /// The listen whose MP3 failed: it stays on the original however slow the link is.
    private var originalOnlySession: String?

    /// The song prepared behind the paused one waits with it. A pause is time for the original to arrive.
    private func setPlaybackPaused(_ paused: Bool) {
        if paused { goOnWithOriginal() }
        currentResource?.setPlaybackPaused(paused)
        preload?.resource?.setPlaybackPaused(paused)
    }

    private func invalidateMeasurements() {
        windows.removeAll()
        interruptMeasurements()
    }

    /// A window with a pause or a gap of the network in it says nothing about the link. Those before it still do.
    private func interruptMeasurements() {
        measurementStart = clock.now
        currentRead?.forgetOpening()
        currentResource?.discardMeasurementWindows()
        preload?.resource?.discardMeasurementWindows()
        lighterAhead?.resource?.discardMeasurementWindows()
    }
    private var cachedFormat: (attempt: String, codec: String)?
    private var deferredPreloadAttempt: String?
    private static let preloadWindowMilliseconds: Int64 = 18_000

    private func resetQualityHistory() {
        dropLighterAhead()
        currentRead = nil
        deferredPreloadAttempt = nil
        invalidateMeasurements()
        successorChoice = nil
        sourceRates = [:]
        committedQuality = nil
        automaticRetry = nil
        originalOnlySession = nil
        cachedFormat = nil
    }

#if os(macOS)
    /// What the server says of a song, for Get Info. Nothing comes back without a server or an answer.
    func readSongFile(_ id: DulcetProviderItemID, _ done: @escaping @MainActor (DulcetSongFile) -> Void) {
        guard networkAvailable, serverAvailable, id.providerInstanceID == account?.providerInstanceId, let wireClient else { return }
        _ = wireClient.startSourceSong(rawId: id.rawID) { song in
            guard let song else { return }
            func date(_ milliseconds: Int64) -> Date? { milliseconds > 0 ? Date(timeIntervalSince1970: Double(milliseconds) / 1_000) : nil }
            let file = DulcetSongFile(
                bitRateKbps: Int(song.bitRateKbps), sampleRateHz: Int(song.sampleRateHz), bitDepth: Int(song.bitDepth),
                channels: Int(song.channels), sizeBytes: song.sizeBytes, year: Int(song.year), plays: song.plays,
                genre: song.genre, composer: song.composer, comment: song.comment,
                added: date(song.addedAtEpochMillis), lastPlayed: date(song.playedAtEpochMillis))
            Task { @MainActor in done(file) }
        }
    }
#endif

    func noteSourceRate(_ rate: Int32, for id: DulcetProviderItemID) {
        if rate > 0 { sourceRates[id] = rate }
    }

    /// A song that was complete long ago says nothing new about the link. What it said last is a better guess
    /// for the next one than none, and none would open the original.
    /// Before the first song there is what the pages' answers came with, where that is too little for a lossless one.
    private func measuredQuality(_ track: DulcetTrack, speed: Int32? = nil) -> StreamingQuality {
        let speed = speed ?? recentSpeed(within: .seconds(300))
        return StreamingQuality.automatic.resolved(
            sourceKbps: sourceRate(track),
            speedKbps: speed == 0 && pagesComeSlowly ? ConnectionNetworkEvents.shared.paceKbps() : speed)
    }

    private func sourceRate(_ track: DulcetTrack) -> Int32 {
        let known = sourceRates[track.id]
        // It comes as a FLAC, however small its own file is.
        if track.sourceContainer == .other { return max(known ?? 0, Self.usualFLAC) }
        return known ?? (track.sourceContainer == .flac ? Self.usualFLAC : 0)
    }

    /// Kilobits per second of a FLAC whose rate nobody has said yet. Half of them have more.
    private static let usualFLAC: Int32 = 900
    /// Too slowly for a lossless song. Beside songs that load, a page gets only a part of the link: their own speed says more.
    private var pagesComeSlowly: Bool {
        recentSpeed(within: .seconds(300)) == 0 && (1..<Self.usualFLAC * 2).contains(ConnectionNetworkEvents.shared.paceKbps())
    }

    private static func kbps(_ quality: StreamingQuality) -> Int32 { quality.maxBitRateKbps?.int32Value ?? .max }

    /// A little more than the lot, or its last bytes cost a trip of their own.
    private static func openingLength(_ quality: StreamingQuality) -> Int64 {
        Int64((DulcetPlaybackLot.whole + 0.25) * Double(kbps(quality)) * 125)
    }

    /// A lighter version of a song that is opening comes as a whole lot of its own, after another trip.
    private func isSooner(_ lighter: StreamingQuality, than read: DulcetQualityRead, speed: Int32) -> Bool {
        guard let opening = read.openingLength, let here = currentResource?.receivedPlaybackBytes else { return true }
        return opening - Int64(here) > Self.openingLength(lighter) + Int64(speed) * 125
    }

    /// `fromTheTop`: a song that goes on elsewhere needs of its beginning only what opens it.
    private func automaticRead(_ track: DulcetTrack, attempt: String, quality: StreamingQuality, fromTheTop: Bool = true) -> DulcetQualityRead {
        let read = DulcetQualityRead(attempt: attempt, track: track, quality: quality)
        if engine.beginsInOneLot, quality != .original, fromTheTop {
            read.openingLength = Self.openingLength(quality)
        }
        read.sample = { [weak self, weak read] kbps, total in
            let observed = ContinuousClock.now
            Task { @MainActor [weak self, weak read] in
                guard let self, let read, observed >= measurementStart,
                      observed.duration(to: clock.now) < .seconds(2) else { return }
                if currentRead === read { return mediaSample(read.attempt, kbps: kbps, total: total, observed: observed) }
                // A song read ahead tells of the link too, once the playing one leaves all of it. It may be here as a
                // whole before its turn, and the one behind it would then go by a speed from minutes ago.
                if preload?.qualityRead === read, engine.linkRoom == .all {
                    noteSpeed(kbps, at: observed)
                    reconsiderSuccessor(byItself: true)
                }
                if lighterAhead?.read === read, currentResource?.isReading != true, let playing = currentRead {
                    noteSpeed(kbps, at: observed)
                    // The link carries the original again.
                    if freshWindows.count == 3, !freshWindows.contains(where: { isTooSlow($0.speed, for: playing) }) { goOnWithOriginal() }
                }
            }
        }
        return read
    }

    private func noteSpeed(_ kbps: Double, at instant: ContinuousClock.Instant) {
        guard kbps.isFinite, kbps > 0 else { return }
        windows = Array((windows + [(instant, Self.wholeSpeed(kbps))]).suffix(3))
    }

    /// Every window until the song is ready can replace an opening item, and later ones a song that
    /// has run out of data. They also inform the successor, including one waiting in the engine.
    func mediaSample(_ attempt: String, kbps: Double, total: Int64, observed: ContinuousClock.Instant = .now) {
        guard hasIdentityAuthority, kbps.isFinite, kbps > 0,
              let read = currentRead, read.attempt == attempt else { return }
        if read.quality == .original, total > 0, let seconds = read.track.duration?.playbackTimeInterval, seconds > 0 {
            sourceRates[read.track.id] = Int32(min(Double(Int32.max), (Double(total) * 0.008 / seconds).rounded()))
        }
        noteSpeed(kbps, at: observed)
        if !read.committed {
            if continueLighter(read, speed: Self.wholeSpeed(read.openingSpeed(adding: kbps))) { return }
        } else if continueLighter(read, speed: steadySpeed) {
            return
        } else {
            readLighterAhead(read)
        }
        reconsiderSuccessor(byItself: false)
    }

    private func isTooSlow(_ speed: Int32, for read: DulcetQualityRead) -> Bool {
        Self.kbps(measuredQuality(read.track, speed: speed)) < Self.kbps(read.quality)
    }

    /// The link won't bring the rest of the song in time. While what is here still plays, the lighter version is read from
    /// where that ends, and the original asks for nothing more. Only when the time for it has come: a link can recover.
    private func readLighterAhead(_ read: DulcetQualityRead) {
        guard read.track.streamed == nil, lighterAhead == nil, nextStreamingQuality == .automatic,
              freshWindows.count == 3, freshWindows.allSatisfy({ isTooSlow($0.speed, for: read) }),
              routePlaybackWanted, pendingSeek == nil, unreportedJump == nil, let wireClient,
              let container = read.track.sourceContainer?.coreContainer,
              let duration = read.track.duration?.playbackTimeInterval,
              let rate = read.quality == .original ? sourceRates[read.track.id].map({ _ in sourceRate(read.track) })
                  : Self.kbps(read.quality),
              let session = queueClient.snapshot().snapshot?.currentSession, session.attemptId == read.attempt,
              session.phase == Self.progressingPhase, originalOnlySession != session.playbackSessionId else { return }
        let speed = steadySpeed, until = engine.loadedUntil
        let inHand = until - Double(session.positionMilliseconds) / 1_000
        // The rest takes longer than all that plays meanwhile. The lighter one needs three trips and some hundred
        // kilobytes, beside a last piece of the original.
        guard inHand > 0, (duration - until) * (Double(rate) / Double(speed) - 1) > inHand,
              inHand < 10 + 6_000 / Double(speed) else { return }
        let quality = measuredQuality(read.track, speed: speed)
        let ahead = automaticRead(read.track, attempt: read.attempt, quality: quality, fromTheTop: false)
        lighterAhead = .init(session: session.playbackSessionId, read: ahead)
        guard downloadController?.offlinePlaybackAsset(for: read.track, preferredQualityWireName: quality.wireName,
            allowLowerQualityFallback: false, asksForAtmos: false) == nil else { return }
        let request = PlaybackResolveRequest(
            playbackSessionId: PlaybackSessionId(value: session.playbackSessionId),
            attemptId: AttemptId(value: UUID().uuidString),
            itemId: ProviderItemId(providerInstanceId: session.providerInstanceId, rawId: session.rawId),
            sourceContainer: container,
            supportsTranscodingExtension: false,
            deviceProfile: Self.deviceProfile,
            legacyPreference: LegacyPlaybackPreference(format: .mp3, maxBitRateKbps: KotlinInt(int: 256)),
            legacyTimeOffset: nil,
            atmos: false
        ).withStreamingQuality(quality: quality)
        let wireSource = self.wireSource
        let identityAccess = accountIdentityAccess
        // The player stops a little before the last it has.
        let offset = Int64(max(0, until - 4) * Double(Self.kbps(quality)) * 125)
        let resolve = resolvePlayback(wireClient, request) { [weak self] outcome in
            Task { @MainActor [weak self] in
                guard let self, lighterAhead?.read === ahead, !identityRejected, identityAccess?.authorized != false else { return }
                lighterAhead?.resolve = nil
                guard let corePlan = outcome.plan, corePlan.isTranscoded, wireClient.mayPreload(plan: corePlan,
                    currentPlaybackIsTranscoded: currentPlanIsTranscoded) else { return }
                var resource: DulcetURLSessionPlaybackResource?
                let plan = DulcetCorePlaybackPlanFactory.makePlan(
                    client: wireClient,
                    corePlan: corePlan,
                    metadata: DulcetNowPlayingMetadata(
                        title: read.track.title,
                        artist: read.track.artistNames.joined(separator: ", "),
                        albumTitle: read.track.albumTitle
                    ),
                    duration: duration,
                    retaining: wireSource,
                    fixtureRequestOrigin: fixtureRequestOrigin?(corePlan),
                    qualityRead: ahead,
                    prefetch: true,
                    onResource: { resource = $0 },
                    wrapResource: cacheWrapper(for: read.track, qualityWireName: quality.wireName)
                )
                lighterAhead?.plan = plan
                lighterAhead?.resource = resource
                currentResource?.holdTransfers(true)
                Self.log.notice("lighter read ahead to=\(Self.kbps(quality), privacy: .public) speed=\(speed, privacy: .public) from=\(until, privacy: .public)")
                resource?.readAhead(from: offset) { [weak self] in
                    Task { @MainActor [weak self] in
                        guard let self, let failed = lighterAhead, failed.read === ahead else { return }
                        goOnWithOriginal()
                        // Not again for every window of this song.
                        lighterAhead = .init(session: failed.session, read: ahead)
                    }
                }
                goOnWithLighterAhead()
            }
        }
        lighterAhead?.resolve = resolve
    }

    /// Does nothing unless the song has run dry and the lighter version is at hand.
    private func goOnWithLighterAhead() {
        if lighterAhead?.plan != nil, let currentRead { _ = continueLighter(currentRead, speed: steadySpeed) }
    }

    private func goOnWithOriginal() {
        guard lighterAhead != nil else { return }
        dropLighterAhead()
        currentResource?.holdTransfers(false)
    }

    private func dropLighterAhead() {
        guard let ahead = lighterAhead else { return }
        lighterAhead = nil
        ahead.resolve?.cancel()
        ahead.resource?.cancelPlayback()
    }

    /// The last three windows all say that the next song was asked for as the wrong thing. If they are its own
    /// (`byItself`), it has the whole link: a lighter one is then worth it while there is time to open that, and as long
    /// as less than half of the song is here. A better one is not: what is here plays through the next dead spot.
    private func isWholePreload(_ next: DulcetPreloadInFlight) -> Bool {
        next.isStreamCache || (next.inEngine && engine.holdsWholePreload(DulcetPlaybackAttemptID(next.attemptID)))
    }

    private func reconsiderSuccessor(byItself: Bool) {
        guard let next = preload, !next.endHeld, !isWholePreload(next), next.qualityRead != nil,
              nextStreamingQuality == .automatic, sourceRates[next.track.id] != nil,
              let choice = successorChoice, choice.id == next.track.id, !choice.replaced else { return }
        if byItself {
            // Covers beside it make a few windows slow, too; a whole piece says it of the link.
            guard engine.isLinkSlow, let session = queueClient.snapshot().snapshot?.currentSession,
                  session.durationMilliseconds - session.positionMilliseconds > Self.preloadWindowMilliseconds,
                  let here = next.resource?.receivedPlaybackBytes, let seconds = next.track.duration?.playbackTimeInterval,
                  Double(here) * 0.008 < seconds / 2 * Double(min(sourceRates[next.track.id] ?? 0, Self.kbps(choice.quality)))
            else { return }
        } else if choice.quality == .original, let here = next.resource?.receivedPlaybackBytes {
            // It starts at once with ten seconds of it here. While its beginning comes, the playing song has
            // only a part of the link, which says nothing against the original.
            if here >= UInt64(max(0, sourceRates[next.track.id] ?? 0)) * 1_250 { return }
            if here != successorBytes {
                successorBytes = here
                choiceStart = clock.now
                return
            }
        }
        let evidence = freshWindows
        guard evidence.count == 3, evidence.allSatisfy({
            let fitting = measuredQuality(next.track, speed: $0.speed)
            guard $0.instant > choiceStart, fitting != choice.quality else { return false }
            // A light version that was begun stays until the link carries the original, or can't carry even this one.
            return choice.quality == .original || $0.speed < Self.kbps(choice.quality) || fitting == .original && !byItself
        }) else { return }
        successorChoice = (choice.session, choice.id, measuredQuality(next.track), true)
        discardPreload(next, reason: "quality")
        requestPreloadIfNeeded()
    }

    /// The link cannot carry it: go on as a lighter MP3 in the same listen, from the same place.
    /// Only a window of data that just arrived asks, so a link that is gone stays with route
    /// recovery, and a song that is ready changes only while the core has it waiting for data:
    /// not while it plays, is paused or has failed.
    private func continueLighter(_ read: DulcetQualityRead, speed: Int32) -> Bool {
        // What was read ahead plays without the link, too.
        let atHand = lighterAhead?.plan != nil
        let lighter = lighterAhead?.plan == nil ? measuredQuality(read.track, speed: speed) : lighterAhead?.read.quality ?? read.quality
        guard nextStreamingQuality == .automatic, Self.kbps(lighter) < Self.kbps(read.quality),
              let session = queueClient.snapshot().snapshot?.currentSession, session.attemptId == read.attempt,
              originalOnlySession != session.playbackSessionId,
              // A late window of an attempt that failed must not start it again.
              session.phase != Self.failedPhase, session.phase != Self.stoppedPhase,
              heldRouteFailureAttempt != read.attempt, routeRecoveryTask == nil, networkAvailable || atHand,
              // A jump knows its target before the core does.
              pendingSeek == nil, unreportedJump?.attemptID != read.attempt else { return false }
        let pending = pendingStarts[read.attempt]
        if read.committed {
            guard session.phase == Self.bufferingPhase, pending == nil, routePlaybackWanted, serverAvailable || atHand,
                  routeRecoveryBegan == nil, heldRouteFailureAttempt == nil,
                  preload?.endHeld != true else { return false }
            committedQuality = (session.playbackSessionId, lighter)
        } else {
            // An original that is opening stays with less than it takes to choose one: the first windows of a fast link
            // say too little of it. A light version stays, unless the link can't carry it at all and a lighter one is
            // here sooner.
            guard read.quality == .original ? Int64(speed) * 10 < Int64(sourceRate(read.track)) * 13
                      : speed < Self.kbps(read.quality) && isSooner(lighter, than: read, speed: speed),
                  isCurrentStart(read.attempt), pending != nil,
                  !progressingSessions.contains(session.playbackSessionId),
                  automaticRetry?.session != session.playbackSessionId,
                  committedQuality?.session != session.playbackSessionId else { return false }
            automaticRetry = (session.playbackSessionId, lighter)
        }
        Self.log.notice("quality lighter to=\(Self.kbps(lighter), privacy: .public) speed=\(speed, privacy: .public) rate=\(self.sourceRates[read.track.id] ?? 0, privacy: .public) ready=\(read.committed, privacy: .public) ahead=\(atHand, privacy: .public)")
        // Reuse the same-session replacement used for a missing mix. The old attempt never
        // reaches the failure surface, and the listen keeps the time already heard.
        _ = record(.failedBeforeStart(attemptID: .init(read.attempt), error: .transport), awaitingRouteRecovery: true)
        let transition = queueClient.retryCurrentWithoutMix(failedAttemptId: read.attempt,
            resumePositionMilliseconds: pending?.resumePositionMilliseconds ?? -1,
            shouldAutoPlay: routePlaybackWanted)
        guard let directive = transition.startDirective else { publish(transition); return true }
        execute(.stop(commandID: commandID("quality-correction")))
        start(directive, allowsUnavailableServerProbe: true, preservingRouteRecovery: !read.committed,
              continuingAtBoundary: read.committed)
        return true
    }

    private static func formattedAudioCodec(
        container: DulcetAudioContainer,
        bitRateKbps: Int?
    ) -> String {
        guard let bitRateKbps, bitRateKbps > 0 else { return container.displayName }
        return DulcetPlaybackStrings.audioFormatBitrate(codec: container.displayName, kbps: bitRateKbps)
    }

    // A local file names what is on disk: for a downloaded transcode, MP3 <kbps> kbps rather than
    // the server's FLAC; for a stream-cache copy, its recorded representation.
    private func localCodec(_ asset: DulcetOfflinePlaybackAsset) -> String? {
        if asset.isAtmos { return nil }
        if asset.isStreamCache {
            guard let name = asset.cachedQuality,
                  let cap = DulcetStreamingQuality(rawValue: name)?.maxBitRateKbps else { return nil }
            return Self.formattedAudioCodec(container: asset.expectedContainer,
                bitRateKbps: cap == 256 && asset.expectedContainer == .mp3 ? cap : nil)
        }
        return Self.formattedAudioCodec(
            container: asset.expectedContainer,
            bitRateKbps: asset.deliveredBitRateKbps
        )
    }

    private func displayedCodec(_ attempt: String, track: DulcetTrack) -> String {
        if atmosPlaying(attempt) { return DulcetPlaybackStrings.dolbyAtmosCodec }
        if let cachedFormat, cachedFormat.attempt == attempt { return cachedFormat.codec }
        if let read = currentRead, read.attempt == attempt {
            // A smaller stream is what the server made, not the file it was made from.
            if read.quality != .original, let made = read.delivery.information?.container {
                return Self.formattedAudioCodec(container: made,
                    bitRateKbps: made == .mp3 ? read.quality.maxBitRateKbps?.intValue : nil)
            }
            if !read.committed { return DulcetPlaybackStrings.unknownAudioFormat }
        }
        return formatName(of: track)
    }

    /// The format a song comes in: of one no player knows, what the server makes of it.
    private func formatName(of track: DulcetTrack) -> String {
        guard track.sourceContainer == .other else {
            return track.sourceContainer?.displayName ?? DulcetPlaybackStrings.unknownAudioFormat
        }
        // What a small file has lost, a FLAC made of it lacks as well.
        if let rate = sourceRates[track.id], rate > 0, rate <= 320 { return DulcetPlaybackStrings.unknownAudioFormat }
        return (wireClient?.supportsAutomaticQuality == true ? DulcetAudioContainer.flac : .mp3).displayName
    }

    /// The quality the next resolve applies; Original where no setting is installed.
    private func discoverAutomaticQuality() {
        if streamingQuality?.currentQuality == .automatic { wireClient?.discoverAutomaticQuality() }
    }

    var nextStreamingQuality: StreamingQuality {
        let choice = streamingQuality?.currentQuality ?? .original
        return choice == .automatic && wireClient?.supportsAutomaticQuality != true ? .original : choice
    }

    private func streamingQualityChanged() {
        discoverAutomaticQuality()
        if nextStreamingQuality != .automatic { goOnWithOriginal() }
        successorChoice = nil
        // A downloaded file's preload carries no server plan and does not follow streaming quality.
        guard let preload, preload.mix == nil, preload.resolve != nil || preload.corePlan != nil || preload.isStreamCache else { return }
        // Once the engine is handing over to the preload, it IS the next item playing: discarding
        // it would resume the held end and prepare that same track again. It plays at the quality
        // it was resolved at, and the item after it at the new one.
        guard !preload.endHeld else {
            preloadLog.append("quality-kept-at-handover")
            return
        }
        discardPreload(preload, reason: "quality")
        requestPreloadIfNeeded()
    }

    func setPresentationHandler(
        _ handler: @escaping @MainActor (DulcetPlaybackPresentation) -> Void
    ) {
        presentationHandler = handler
    }

    /// Receives the current report immediately and every later change, on the main actor. The
    /// presentation never carries this: a shell that wants to say "played" must wait for it here,
    /// because the ingestion path returns once the play is persisted, before any request leaves.
    func setScrobbleDeliveryHandler(
        _ handler: (@MainActor (DulcetScrobbleDeliveryReport) -> Void)?
    ) {
        guard let handler else {
            queueClient.setDeliveryReportObserver(observer: nil)
            return
        }
        queueClient.setDeliveryReportObserver { dto in
            let report = DulcetScrobbleDeliveryReport(dto)
            if Thread.isMainThread {
                MainActor.assumeIsolated { handler(report) }
            } else {
                DispatchQueue.main.async { handler(report) }
            }
        }
    }

    func configure(account presentationAccount: DulcetPlaybackAccount) {
        configure(account: presentationAccount, allowsServerAccess: true)
    }

    func configureOffline(account presentationAccount: DulcetPlaybackAccount) {
        configure(account: presentationAccount, allowsServerAccess: false)
    }

    func hasSameMediaOrigin(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool {
        let identity = MediaBindingIdentity.shared
        return identity.isValidBinding(providerInstanceId: first.providerInstanceID,
            normalizedBaseUrl: first.normalizedServerURL, username: first.username) &&
            identity.isValidBinding(providerInstanceId: second.providerInstanceID,
            normalizedBaseUrl: second.normalizedServerURL, username: second.username) &&
            first.providerInstanceID == second.providerInstanceID &&
            identity.canonicalServerUrl(normalizedBaseUrl: first.normalizedServerURL) ==
                identity.canonicalServerUrl(normalizedBaseUrl: second.normalizedServerURL)
    }

    func adoptAuthenticatedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) -> Bool {
        guard hasSameMediaOrigin(first: previous, second: confirmed),
            hasSameMediaBinding(as: previous), let current = account
        else { return false }
        let confirmedAccount = PlaybackEndpointAccount(providerInstanceId: confirmed.providerInstanceID,
            normalizedBaseUrl: confirmed.normalizedServerURL, username: confirmed.username,
            password: confirmed.password, allowLocalHttp: confirmed.allowLocalHTTP)
        if let wireSource,
           !wireSource.adoptAuthenticatedAccount(previous: current, confirmed: confirmedAccount) { return false }
        account = confirmedAccount
        discoverAutomaticQuality()
        presentationAccount = confirmed
        authenticatedUsernameAliases.formUnion([previous.username, confirmed.username])
        return true
    }

    private func configure(account presentationAccount: DulcetPlaybackAccount, allowsServerAccess: Bool) {
        guard MediaBindingIdentity.shared.isValidBinding(
            providerInstanceId: presentationAccount.providerInstanceID,
            normalizedBaseUrl: presentationAccount.normalizedServerURL,
            username: presentationAccount.username
        ) else { return }
        let sameBinding = hasSameMediaBinding(as: presentationAccount)
        let openedWire = allowsServerAccess && !wireAccessEnabled
        cancelAutoplay(clearRetry: !sameBinding)
        autoplayAccessRefused = false
        identityRejected = false // Only explicit accepted account configuration opens a new lifetime.
        accountIdentityAccess = AppleServerIdentityAccess(databaseName: identityDatabaseName,
            providerInstanceId: presentationAccount.providerInstanceID)
        if account != nil, !sameBinding {
            invalidatePlaybackForMediaBindingChange()
        }
        let reopening = sameBinding ? resolving?.directive : nil
        resolving?.operation.cancel()
        resolving = nil
        if !sameBinding {
            cancelQueueMetadataLookups()
            cancelQueueMetadataFill()
        }
        // An installed representation belongs to the unchanged media binding, not a password.
        // Only an unresolved candidate needs the refreshed credentials for a new resolve.
        if let preload, !sameBinding || !preload.inEngine {
            discardPreload(preload, reason: "configure", startsHeldEnd: false)
        }
        cancelArtwork()
        preloadSuppressedUntil = nil
        if !sameBinding {
            wireSource?.revoke()
            wireSource = nil
            catalog = [:]
            resetQualityHistory()
            progressingSessions = []
            restoredPausedSessions = []
            pendingStarts = [:]
            currentRemoteAttemptID = nil
            activeDirectiveIdentity = nil
        }
        // A notice names a track of the account's queue, so reaching another server withdraws it
        // (§12.12 rule 5). Configuring the same server again keeps it.
        if self.presentationAccount?.providerInstanceID != presentationAccount.providerInstanceID {
            skipNotice = nil
            // A sleep timer set for the end of a track or of the queue belongs to the queue left.
            if sleepChoice == .endOfTrack || sleepChoice == .endOfQueue {
                _ = queueClient.setStopPoint(stopPoint: nil)
                cancelSleepTimer()
            }
        }
        if !sameBinding {
            _ = queueClient.selectAccount(providerInstanceId: presentationAccount.providerInstanceID)
        }
        let coreAccount = PlaybackEndpointAccount(
            providerInstanceId: presentationAccount.providerInstanceID,
            normalizedBaseUrl: presentationAccount.normalizedServerURL,
            username: presentationAccount.username,
            password: presentationAccount.password,
            allowLocalHttp: presentationAccount.allowLocalHTTP
        )
        if sameBinding, let account, account.username != coreAccount.username {
            _ = wireSource?.adoptAuthenticatedAccount(previous: account, confirmed: coreAccount)
        }
        account = coreAccount
        self.presentationAccount = presentationAccount
        if !sameBinding { authenticatedUsernameAliases = [presentationAccount.username] }
        serverAvailable = allowsServerAccess
        if allowsServerAccess {
            // Installed resources share this source and select refreshed credentials on their
            // next open; an in-flight authorization retains its previous selection.
            if wireSource?.replace(account: coreAccount) != true {
                wireSource = DulcetCorePlaybackWireSource(account: coreAccount, identityAccess: accountIdentityAccess)
            }
            wireAccessEnabled = true
            discoverAutomaticQuality()
            _ = queueClient.configureDelivery(account: coreAccount)
        } else {
            wireAccessEnabled = false
            // Local audio is safe only once submitted plays have a durable destination.
            // Disconnect also stops an existing item and clears the configured account.
            guard configureOfflineDelivery().configured else {
                disconnect()
                return
            }
        }
        if !sameBinding {
            sentCrossfade = nil
            nameQueueFromDevice(coreAccount)
        }
        refreshQueueAvailability()
        applyListeningPreference()
        publish(queueClient.snapshot())
        if !sameBinding || (openedWire && !otherAudioIsPlaying()) {
            restorePersistedQueue(with: [], catalogCoverage: .partial)
        } else if openedWire {
            restoreUnreadSelection()
        }
        if let reopening, isCurrentStart(reopening.attemptId) {
            start(reopening, allowsUnavailableServerProbe: allowsServerAccess,
                preservingRouteRecovery: true, presentsPausedSelection: !routePlaybackWanted,
                continuingAtBoundary: boundaryTransportRecoveryAttempt == reopening.attemptId, plays: routePlaybackWanted)
        }
        startWhatAwaitedConnection()
    }

    /// Signing in to the saved account began or ended. `configure(account:)` ends it well; ended
    /// here with a song still waiting, the sign-in failed. A server that did not answer is asked
    /// again later (`triesAgain`), and the song waits for that; otherwise its own start says why.
    func setConnectionPending(_ pending: Bool, triesAgain: Bool) {
        connectionPending = pending
        if triesAgain, startAwaitingConnection != nil || attemptAwaitingLocalMedia != nil {
            if waitsForAnotherSignIn == nil { waitForAnotherSignIn() }
        } else { stopWaitingForAnotherSignIn() }
        refreshQueueAvailability()
        if !pending {
            goOnWithWhatIsHere()
            startWhatAwaitedConnection()
        }
    }

    /// Its own failure said that the server is gone. False when a song that is here has taken its place by now: nothing more
    /// is said or decided about this one.
    private func staysAfterServerLoss(_ attemptID: String) -> Bool {
        setServerAvailable(false)
        return queueClient.snapshot().snapshot?.currentSession?.attemptId == attemptID
    }

    /// Nothing comes from the server, and the song that was to play hasn't sounded yet. If nobody chose that one, the next
    /// song that is on this device plays instead of a wait as long as the dead spot. The core finds it: without the server
    /// only what is here can be skipped to. An app without downloads has no such song, and its queue counts as playable.
    private func goOnWithWhatIsHere() {
        guard let downloadController, routePlaybackWanted, !connectionPending, attemptAwaitingLocalMedia == nil,
              !(networkAvailable && serverAvailable && wireClient != nil), listenLink == nil,
              let snapshot = queueClient.snapshot().snapshot, snapshot.canSkipPastCurrent, let session = snapshot.currentSession,
              session.playbackSessionId == takesAnySong, !progressingSessions.contains(session.playbackSessionId) else { return }
        let id = DulcetProviderItemID(providerInstanceID: session.providerInstanceId, rawID: session.rawId)
        guard catalog[id].flatMap({ downloadController.offlinePlaybackAsset(for: $0) }) == nil else { return }
        Self.log.notice("goes on with a song that is here")
        clearCurrentEntryRecoveryBudget()
        startOrStop(queueClient.nextForSession(playbackSessionId: session.playbackSessionId, shouldAutoPlay: true,
            takesOverPreloaded: false), asksServer: true)
    }

    /// Each song has the whole limit, counted from when it began to wait for another try.
    private func waitForAnotherSignIn() {
        waitsForAnotherSignIn?.cancel()
        let limit = Duration.milliseconds(routeRecoveryBudgetMilliseconds)
        waitsForAnotherSignIn = Task { [weak self] in
            try? await Task.sleep(for: limit)
            guard !Task.isCancelled else { return }
            self?.stopWaitingForAnotherSignIn()
        }
    }

    private func stopWaitingForAnotherSignIn() {
        guard let waits = waitsForAnotherSignIn else { return }
        waits.cancel()
        waitsForAnotherSignIn = nil
        refreshQueueAvailability()
        startWhatAwaitedConnection()
    }

    private func startWhatAwaitedConnection() {
        guard let waiting = startAwaitingConnection,
              wireClient != nil || !awaitsSignIn else { return }
        startAwaitingConnection = nil
        guard isCurrentStart(waiting.attemptID) else { return }
        // The person gave up on it and put something else on in another app: it opens, but paused.
        if !waiting.overOtherAudio, otherAudioIsPlaying(), let session = queueClient.snapshot().snapshot?.currentSession {
            routePlaybackWanted = false
            _ = queueClient.recordStartPauseRequested(playbackSessionId: session.playbackSessionId, attemptId: waiting.attemptID)
        }
        waiting.start()
    }

    func setNetworkAvailable(_ available: Bool) {
        Self.log.notice("network available=\(available, privacy: .public)")
        let returned = available && !networkAvailable
        let lost = networkAvailable && !available
        networkAvailable = available
        refreshQueueAvailability()
        if available {
            if returned { resetAutoplayBackoff() }
            serviceAutoplay()
            wakeTransportRetries(topologyChanged: returned)
        } else if lost {
            askDeviceForAutoplay()
            goOnWithWhatIsHere()
        }
        if returned {
            discoverAutomaticQuality()
            retryDeviceOnlyArtworkIfConnected()
            retryRouteRecoveryNow()
            fillQueueMetadata(afresh: true)
        }
    }

    func localMediaChanged() {
        queueClient.localMediaChanged()
    }

    /// The OS reported a different usable network path (for example, cellular to Wi-Fi): wake
    /// any byte-range read or held route recovery immediately so it moves to the new path.
    func notifyNetworkTopologyChanged() {
        Self.log.notice("network topology changed")
        interruptMeasurements()
        goOnWithOriginal()
        wakeTransportRetries(topologyChanged: true)
        retryRouteRecoveryNow()
        if networkAvailable {
            resetAutoplayBackoff()
            serviceAutoplay()
        }
    }

    private func wakeTransportRetries(topologyChanged: Bool) {
        engine.wakeTransportRetries(topologyChanged: topologyChanged)
        lighterAhead?.resource?.wakeTransportRetries(topologyChanged: topologyChanged)
    }

    /// The network came back while a recovery waits out its backoff: ask now rather than at the
    /// end of a delay that grew while there was nothing to reach.
    private func retryRouteRecoveryNow() {
        if preloadRetry?.at != nil { preloadRetry?.at = routeRecoveryNow() }
        guard routeRecoveryTask != nil, routePlaybackWanted,
              let attemptID = heldRouteFailureAttempt,
              queueClient.snapshot().snapshot?.currentSession?.attemptId == attemptID else { return }
        routeRecoveryTask?.cancel()
        routeRecoveryTask = nil
        scheduleRouteRecovery(attemptID: attemptID, error: routeRecoveryError, immediately: true)
    }
    /// The server answers after a silence without a change of the network, as at the end of a dead spot.
    func serverAnswersAgain() {
        guard hasIdentityAuthority else { return }
        wakeTransportRetries(topologyChanged: false)
        retryRouteRecoveryNow()
        if networkAvailable && wireClient != nil {
            queueClient.drainPendingPlays(clearTransportBackoff: true)
        }
        resetAutoplayBackoff()
        serviceAutoplay()
    }

    func retirePlayDelivery(serverID: String) async {
        await withCheckedContinuation { done in
            queueClient.retirePlayDelivery(providerInstanceId: serverID) { done.resume() }
        }
    }

    func drainPendingPlays() {
        guard hasIdentityAuthority, networkAvailable, wireClient != nil else { return }
        queueClient.drainPendingPlays(clearTransportBackoff: false)
    }

    func setServerAvailable(_ available: Bool) {
        guard hasIdentityAuthority else { return }
        if available && serverAvailable {
            // A failed AutoPlay read can be the only sign the server was away.
            resetAutoplayBackoff()
            serviceAutoplay()
            restoreUnreadSelection()
            fillQueueMetadata(afresh: true)
            return
        }
        Self.log.notice("server available=\(available, privacy: .public)")
        let returned = available && !serverAvailable
        let lost = serverAvailable && !available
        serverAvailable = available
        refreshQueueAvailability()
        guard available else {
            // A lookup out on a connection that ended can name nothing this queue can use, and
            // its row was never answered: the next connection asks again.
            cancelQueueMetadataFill()
            if lost {
                askDeviceForAutoplay()
                goOnWithWhatIsHere()
            }
            return
        }
        if returned { resetAutoplayBackoff() }
        serviceAutoplay()
        if returned && networkAvailable {
            discoverAutomaticQuality()
            retryDeviceOnlyArtworkIfConnected()
            // Wi-Fi and cellular can both be satisfied while only Wi-Fi reaches this server.
            wakeTransportRetries(topologyChanged: false)
            retryRouteRecoveryNow()
            if wireClient != nil { queueClient.drainPendingPlays(clearTransportBackoff: true) }
            if preloadLookupRetry != nil {
                preloadLookupRetry = nil
                requestPreloadIfNeeded()
            }
        }
        // Playback can be configured before the library reader opens its connection.
        // A successful reader publication can make the lookup possible without a false-to-true edge.
        restoreUnreadSelection()
        // The reader can begin answering without a false-to-true edge, so a row that answered
        // nothing while it was still connecting is asked again here.
        fillQueueMetadata(afresh: true)
    }

    func rejectServerIdentity() {
        guard !identityRejected else { return }
        identityRejected = true
        currentResource?.cancelPlayback()
        cancelArtwork()
        if let presentationAccount {
            (artworkFetcher as? any DulcetArtworkRemoteAccessControlling)?.rejectServerIdentity(serverID: presentationAccount.providerInstanceID)
        }
        serverAvailable = false
        wireAccessEnabled = false
        // Keep submitted plays durable, but retire a sender suspended in capability discovery.
        _ = configureOfflineDelivery()
        if resolving != nil || startingTrackLookup != nil, let activeDirectiveIdentity {
            pendingStarts[activeDirectiveIdentity] = nil
            engine.withdrawPausedSelection(for: .init(activeDirectiveIdentity))
        }
        if let activeDirectiveIdentity { engine.withdrawPausedSelection(for: .init(activeDirectiveIdentity)) }
        activeDirectiveIdentity = nil
        resolving?.operation.cancel()
        resolving = nil
        cancelQueueMetadataLookups()
        cancelQueueMetadataFill()
        if let preload, preload.resolve != nil || preload.corePlan != nil {
            discardPreload(preload, reason: "server-identity", startsHeldEnd: false)
        }
        cancelAutoplay(clearRetry: true)
        wireSource?.revoke()
        refreshQueueAvailability()
    }

    private func refreshQueueAvailability() {
        // Without local playback, a connection failure keeps the existing Retry/Skip behavior.
        // With it, passive continuation considers only local files while the server is absent.
        queueClient.setNetworkAvailable(available:
            networkAvailable && (serverAvailable || downloadController == nil) && wireClient != nil)
        queueClient.setWaitsForServer(waits: wireClient != nil || awaitsSignIn)
    }

    private func cacheWrapper(
        for track: DulcetTrack,
        qualityWireName: String,
        cacheRemoteResponses: Bool = true
    ) -> (@MainActor (any DulcetPlaybackResourceLoading, DulcetAudioContainer) -> any DulcetPlaybackResourceLoading)? {
        #if os(macOS) || os(iOS)
        guard let downloads = downloadController as? DulcetCoreDownloadController else { return nil }
        return { [weak downloads] resource, container in
            downloads?.cachingResource(
                resource,
                track: track,
                expectedContainer: container,
                qualityWireName: qualityWireName,
                cacheRemoteResponses: cacheRemoteResponses
            ) ?? resource
        }
        #else
        return nil
        #endif
    }

    private(set) var queueGeneration = 0

    func replaceQueueAndPlay(_ intent: DulcetPlaybackQueueIntent) {
        replaceQueueAndPlay(intent, fromAddition: false)
    }

    private func replaceQueueAndPlay(_ intent: DulcetPlaybackQueueIntent, fromAddition: Bool) {
        guard account != nil, !intent.tracks.isEmpty else {
            publishFailure()
            return
        }
        Self.startLog.notice("start stage request tracks=\(intent.tracks.count, privacy: .public) shuffle=\(intent.shuffle, privacy: .public)")
        automaticRecoveryEpisodesByEntry = [:]
        recoveryConfirmBaselineByEntry = [:]
        automaticPreloadFailuresByItem = [:]
        retryLimitReachedForCurrentTrack = false
        catalog.merge(
            Dictionary(intent.tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest }),
            uniquingKeysWith: { _, latest in latest }
        )
        let request = ApplePlaybackQueueRequestDto(
            items: intent.tracks.map { track in
                Self.queueItem(track)
            },
            sourceKind: intent.sourceKind.rawValue,
            sourceRawId: intent.sourceID?.rawID,
            sourceDisplayName: intent.sourceDisplayName,
            startIndex: Int32(intent.startIndex ?? -1),
            shuffle: intent.shuffle,
            station: intent.station.map {
                AppleQueueStationDto(source: $0.source, id: $0.id, title: $0.title, session: $0.session,
                                     nextOffset: Int32(clamping: $0.nextOffset))
            }
        )
        // A station's songs come from no album or playlist this device holds: the queue keeps
        // their metadata, as AutoPlay's, so a relaunch names every row.
        let transition = intent.station == nil
            ? queueClient.replaceAndStart(request: request, allowUnavailable: permitsRemoteProbe)
            : queueClient.replaceAndStart(request: request, account: account, tracks: Self.remembered(intent.tracks),
                                          allowUnavailable: permitsRemoteProbe)
        guard transition.errorKind == nil else {
            publishFailure()
            return
        }
        if !fromAddition { queueGeneration += 1 }
        queuedByHand = []
        if intent.shuffle { wantDJOrder() }
        Self.startLog.notice("start stage directive")
        if let directive = transition.startDirective, directive.shouldAutoPlay {
            artworkFetchGate?.beginOpening(id: directive.attemptId)
        }
        publishPreparing()
        // A new queue opens playing in one engine step, as a skip does (`handOver`): no separate
        // stop to wait for first, and the engine plays as soon as the item can, rather than
        // after Ready reaches the main actor and an autoplay goes back to the engine.
        takesAnySong = intent.isSongChosen ? nil : transition.startDirective?.playbackSessionId
        chosenSong = intent.isSongChosen ? transition.startDirective?.playbackSessionId : nil
        start(transition.startDirective, allowsUnavailableServerProbe: permitsRemoteProbe)
        goOnWithWhatIsHere()
    }

    /// Restores the saved queue from the tracks the library can currently speak for.
    ///
    /// The core reads the supplied catalog as "what can resolve now" and clears the saved
    /// selection when the current entry is missing from it, so no launch keeps trying to start
    /// something unresolvable. That is right only when the catalog is authoritative. Track lists
    /// are now read one album at a time, so right after a first paint the catalog is empty
    /// because nobody has read any album — not because the queue is gone. Under
    /// `.partial` coverage this therefore says nothing at all until the catalog can speak about
    /// the current entry, and the library calls it again as each album's tracks arrive. Under
    /// `.wholeLibrary` the behaviour is unchanged.
    func restorePersistedQueue(
        with tracks: [DulcetTrack],
        catalogCoverage: DulcetLibraryCatalogCoverage
    ) {
        guard let account else { return }
        catalog.merge(
            Dictionary(tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest }),
            uniquingKeysWith: { _, latest in latest }
        )
        if catalogCoverage == .partial, !catalogCoversPersistedSelection() {
            restoreUnreadSelection()
            return
        }
        let transition = queueClient.restoreCurrentPausedWithCatalog(
            providerInstanceId: account.providerInstanceId,
            availableRawIds: (catalogCoverage == .partial ? Array(catalog.values) : tracks).filter {
                $0.id.providerInstanceID == account.providerInstanceId && $0.sourceContainer != nil
            }.map { $0.id.rawID }
        )
        guard transition.errorKind == nil else {
            publishFailure()
            return
        }
        // The selected entry starts first; the rest of the saved queue's titles follow behind it
        // (§14.8), so Up Next shows every row the core kept.
        guard let directive = transition.startDirective else {
            fillQueueMetadata(afresh: true)
            return
        }
        start(directive)
        // A partial catalog that did not cover the selection restores nothing yet, and the fill
        // would have only the current entry to look at. Every other restore has a queue to fill.
        if catalogCoversPersistedSelection() { fillQueueMetadata(afresh: true) }
    }

    /// Whether the merged catalog holds the entry the saved queue is currently pointing at.
    /// A queue with no saved selection has nothing to restore either way.
    private func catalogCoversPersistedSelection() -> Bool {
        guard let persisted = queueClient.snapshot().snapshot else { return false }
        let currentIndex = Int(persisted.currentIndex)
        guard currentIndex >= 0, currentIndex < persisted.entries.count else { return false }
        let entry = persisted.entries[currentIndex]
        return catalog[DulcetProviderItemID(
            providerInstanceID: entry.providerInstanceId,
            rawID: entry.rawId
        )] != nil
    }

    private func restoreUnreadSelection() {
        guard networkAvailable, serverAvailable, wireClient != nil, let lookupQueuedTrack,
              let snapshot = queueClient.snapshot().snapshot, snapshot.currentSession == nil,
              snapshot.entries.indices.contains(Int(snapshot.currentIndex)) else { return }
        let selection = snapshot.entries[Int(snapshot.currentIndex)]
        let entryID = selection.queueEntryId
        let id = DulcetProviderItemID(providerInstanceID: selection.providerInstanceId, rawID: selection.rawId)
        guard catalog[id] == nil, restoreLookupEntryID != entryID else { return }
        restoreLookupEntryID = entryID
        let operation = lookupQueuedTrack(id) { [weak self] track in
            guard let self, restoreLookupEntryID == entryID else { return }
            restoreLookupEntryID = nil
            restoringTrackLookup = nil
            guard hasIdentityAuthority,
                  let snapshot = queueClient.snapshot().snapshot, snapshot.currentSession == nil,
                  snapshot.entries.indices.contains(Int(snapshot.currentIndex)),
                  snapshot.entries[Int(snapshot.currentIndex)].queueEntryId == entryID,
                  let track, track.id == id else { return }
            restorePersistedQueue(with: [track], catalogCoverage: .partial)
        }
        if restoreLookupEntryID == entryID {
            restoringTrackLookup = operation
            if operation == nil { restoreLookupEntryID = nil }
        }
    }

    /// Upcoming entries a previous process queued as identities alone: the core persisted them,
    /// but their titles were only ever in that process's memory (AutoPlay's, and a station's songs
    /// from a streaming service, which are never cached), so Up Next showed nothing for them
    /// (§14.8). Read each missing one and merge it into the catalog, then refresh Up Next's rows,
    /// so the row appears where the queue says it is.
    /// This starts nothing: no play, and the restored selection, position and paused state are
    /// untouched. A lookup that returns nil leaves its row hidden, as before.
    ///
    /// `afresh` marks an outside event that can make a lookup answer where it answered nothing
    /// before (the reader connecting, the server or network returning, a restore): rows that
    /// answered nothing are asked again. A fill continuing its own batch never re-asks them, so a
    /// song the server no longer has costs one read per such event and cannot loop.
    private func fillQueueMetadata(afresh: Bool = false) {
        if afresh {
            let inFlight = Set(queueMetadataFillLookups.values.map(\.trackID))
            queueMetadataFillAttempted.formIntersection(inFlight)
        }
        guard serverAvailable, networkAvailable, wireClient != nil, let lookupQueuedTrack,
              let account, let snapshot = queueClient.snapshot().snapshot else { return }
        let currentIndex = Int(snapshot.currentIndex)
        // A queue with no selected entry is not one anybody is listening to.
        guard snapshot.entries.indices.contains(currentIndex) else { return }
        // Counted once per row for the whole connection, so a row is never read twice while the
        // reader can answer; the next connection asks again.
        let budget = Self.queueMetadataFillLimit - queueMetadataFillAttempted.count
        guard budget > 0, queueMetadataFillLookups.count < Self.queueMetadataFillConcurrency else {
            return
        }
        var missing: [DulcetProviderItemID] = []
        for entry in snapshot.entries[(currentIndex + 1)...].prefix(Self.queueMetadataFillLimit) {
            let trackID = DulcetProviderItemID(providerInstanceID: entry.providerInstanceId,
                rawID: entry.rawId)
            // A start, preload or restored-selection lookup already asking for this row is left
            // alone: the fill never asks the same entry twice while a lookup is in flight.
            guard trackID.providerInstanceID == account.providerInstanceId,
                  catalog[trackID] == nil,
                  trackID != preloadingTrackLookup?.trackID,
                  !queueMetadataFillAttempted.contains(trackID)
            else { continue }
            missing.append(trackID)
            if missing.count == budget { break }
        }
        guard !missing.isEmpty else { return }
        Self.log.notice("queue metadata fill asks \(missing.count, privacy: .public) rows")
        let generation = mediaBindingGeneration
        let serverRun = queueMetadataFillServerRun
        for trackID in missing {
            // A lookup that answers synchronously re-enters this function, which may already have
            // asked for or named the rest of this batch, or ended the binding or the connection
            // the batch belongs to.
            guard mediaBindingGeneration == generation, queueMetadataFillServerRun == serverRun else { return }
            guard catalog[trackID] == nil, !queueMetadataFillAttempted.contains(trackID),
                  queueMetadataFillLookups.count < Self.queueMetadataFillConcurrency
            else { continue }
            let lookupID = UUID()
            queueMetadataFillAttempted.insert(trackID)
            queueMetadataFillLookups[lookupID] = QueueMetadataFill(trackID: trackID, operation: nil)
            let complete: @MainActor (DulcetTrack?) -> Void = { [weak self] track in
                // The lookup leaves the in-flight set whatever it answered, so a late answer never
                // holds a slot, or keeps its row hidden, on a later connection.
                guard let self, let fill = queueMetadataFillLookups.removeValue(forKey: lookupID),
                      mediaBindingGeneration == generation,
                      queueMetadataFillServerRun == serverRun else { return }
                // A queue replaced while this lookup was out no longer has the entry, and a
                // track it does not show must not reach the next queue's catalog.
                let stillQueued = queueClient.snapshot().snapshot?.entries.contains {
                    $0.providerInstanceId == fill.trackID.providerInstanceID
                        && $0.rawId == fill.trackID.rawID
                } ?? false
                if hasIdentityAuthority, let track, track.id == fill.trackID, stillQueued {
                    if catalog[track.id] == nil {
                        catalog[track.id] = track
                        Self.log.notice("queue metadata filled")
                        republishQueueRows()
                    }
                }
                if preloadAwaitsFill {
                    preloadAwaitsFill = false
                    requestPreloadIfNeeded()
                }
                // A window larger than the concurrency continues with the next batch. An entry
                // that answered nothing stays attempted until the next server connection asks
                // again, so a missing song cannot loop.
                fillQueueMetadata()
            }
            if let operation = lookupQueuedTrack(trackID, complete) {
                if queueMetadataFillLookups[lookupID] != nil {
                    queueMetadataFillLookups[lookupID]?.operation = operation
                }
            } else {
                // No reader can answer yet: this row was never asked, so a later fill (the
                // reader connecting, the server returning) may ask it.
                queueMetadataFillLookups[lookupID] = nil
                queueMetadataFillAttempted.remove(trackID)
            }
        }
    }

    func send(_ intent: DulcetPlaybackControlIntent) {
        // A failed offline setup leaves no account, even if the core retains an old session.
        guard account != nil else { return publishFailure() }
        guard let snapshot = queueClient.snapshot().snapshot else { return }
        guard let session = snapshot.currentSession else {
            if autoplayWait != nil, intent == .pause || intent == .toggle {
                return stopWaitingForAutoplay()
            }
            // A finished queue keeps its last entry selected with no session (spec §14.3), and so
            // does an engine teardown. Play starts it again as a new session, resuming the listen
            // a teardown cut off (a finished queue keeps no position to resume, spec §15.5).
            // Previous, which in Music replays, restarts it from the top instead.
            switch intent {
            case .play, .toggle:
                let transition = queueClient.startCurrent()
                guard transition.errorKind == nil else { return publishFailure() }
                startSelected(transition, in: snapshot)
            case .previous:
                let transition = queueClient.replayCurrent(shouldAutoPlay: autoplayWait != nil)
                guard transition.errorKind == nil else { return publishFailure() }
                startSelected(transition, in: snapshot)
            case .next:
                // Next goes where the queue would have gone: round to the first entry under
                // repeat-all. The presentation offers Next exactly when this can act, so an
                // enabled button is never one that does nothing.
                guard hasEntryAfterCurrent(snapshot) else { return }
                let transition = queueClient.next(shouldAutoPlay: autoplayWait != nil)
                guard transition.errorKind == nil else { return publishFailure() }
                start(transition.startDirective)
            case .retry:
                retryCurrentEntry()
            case let .setShuffle(enabled):
                setShuffle(enabled)
            case .cycleRepeat:
                applyEdit(queueClient.cycleRepeatMode())
            case .pause, .seek:
                break
            }
            return
        }
        let sessionID = session.playbackSessionId
        switch intent {
        case .play:
            listenWaitsForPlay = false
            if attemptAwaitingLocalMedia == session.attemptId {
                routePlaybackWanted = true
                engine.setWaitingSelectionPlaying(true)
                _ = queueClient.recordPlayRequested(playbackSessionId: sessionID)
                return
            }
            if startAwaitingConnection?.attemptID == session.attemptId {
                routePlaybackWanted = true
                // Play is about what sounds now: it asks for the song over the other app too.
                startAwaitingConnection?.overOtherAudio = otherAudioIsPlaying()
                engine.setWaitingSelectionPlaying(true)
                _ = queueClient.recordPlayRequested(playbackSessionId: sessionID)
                publishPreparing()
                return
            }
            guard queueClient.acceptsCommand(
                playbackSessionId: sessionID,
                requiresSeekable: false
            ) else { return }
            // After a failure, Play is Try Again (spec §12.1), as it is on Android: the failed
            // attempt is over, and a play addressed to it reaches an engine item that will never
            // sound. One path for every Play -- the app's own, and the lock screen's, Control
            // Center's, a headset's and a media key's, which all arrive here through
            // `handleRemoteCommand` -- so none of them can do less than Try Again does.
            setPlaybackPaused(false)
            routePlaybackWanted = true
            preload?.isPausedAtEnd = false
            if session.phase == Self.failedPhase { return retryCurrentEntry() }
            pausedRouteAttempt = nil
            // The core hears the person's Play as they press it (§12.12 rule 4): before the engine
            // is ready the engine reports nothing, and a failure can come before Ready.
            _ = queueClient.recordPlayRequested(playbackSessionId: sessionID)
            // The entry is still opening, so the engine has no item to play: the start plays it
            // once Ready (`completePendingStart`), as a Pause pressed in the same window stops it.
            if resumePendingStart(session) { return }
            // `Stopped` is two things. After a STOP the engine holds nothing -- its stop removed
            // the item and withdrew the system's Now Playing entry -- so a play addressed to the
            // stopped attempt is refused and nothing sounds; Play restarts the entry instead, as
            // Android's Play after Stop does, and the Play reported above began a new pass
            // (§12.12). After a NATURAL END the session reads Stopped too, and while a preload
            // takes over the ended session stays current until `AdvancedToPreloaded`: restarting
            // there would replay the ended entry over the one about to play. The core tells the
            // two apart and restarts only after a stop; otherwise Play goes to the engine as before.
            // (No preload check here: after a real stop the controller may still hold a
            // registration the engine's stop already removed; the core's check is the one that
            // knows whether an end is held.)
            if session.phase == Self.stoppedPhase, restartStoppedEntry() { return }
            execute(.play(commandID: commandID("play"))) { [weak self] outcome in
                self?.withdrawRefusedPlay(outcome, of: session.attemptId)
            }
            publishBeforeFirstProgress(session)
        case .pause:
            failedWhilePlaying = nil
            setPlaybackPaused(true)
            interruptMeasurements()
            artworkFetchGate?.end(id: session.attemptId)
            if attemptAwaitingLocalMedia == session.attemptId {
                routePlaybackWanted = false
                engine.setWaitingSelectionPlaying(false)
                _ = queueClient.recordStartPauseRequested(playbackSessionId: sessionID, attemptId: session.attemptId)
                return
            }
            if startAwaitingConnection?.attemptID == session.attemptId {
                routePlaybackWanted = false
                engine.setWaitingSelectionPlaying(false)
                _ = queueClient.recordStartPauseRequested(playbackSessionId: sessionID, attemptId: session.attemptId)
                publishPreparing()
                return
            }
            // A skip names its entry while the media opens, with Pause on offer; the engine has no
            // item yet and would refuse a pause, and the start would then play regardless. The
            // pending start takes the Pause instead: the entry opens paused, and Play starts it.
            if pauseRouteRecovery(session) || holdPendingStart(session) { return }
            guard queueClient.acceptsCommand(
                playbackSessionId: sessionID,
                requiresSeekable: false
            ) else { return }
            routePlaybackWanted = false
            if preload?.endHeld == true { preload?.isPausedAtEnd = true }
            execute(.pause(commandID: commandID("pause")))
            _ = queueClient.recordStartPauseRequested(playbackSessionId: sessionID, attemptId: session.attemptId)
            publishBeforeFirstProgress(session)
            settleAtmosSwitchNext()
        case .toggle:
            // The button does what it shows; a song that can't be named yet goes by what was last asked for.
            send(currentPresentation.nowPlaying?.isPlaying ?? routePlaybackWanted ? .pause : .play)
        case .next:
            clearCurrentEntryRecoveryBudget()
            let transition = queueClient.nextForSession(playbackSessionId: sessionID,
                shouldAutoPlay: session.phase == Self.failedPhase ? failedWhilePlaying == session.attemptId : routePlaybackWanted,
                takesOverPreloaded: canTakeOverPreload)
            if let next = preload, next.attemptID == transition.takeOverAttemptId { takeOver(next, transition) }
            else {
                startOrStop(transition, asksServer: true)
                takesAnySong = transition.startDirective?.playbackSessionId
            }
        case .previous:
            clearCurrentEntryRecoveryBudget()
            guard queueClient.acceptsCommand(playbackSessionId: sessionID, requiresSeekable: false) else { return }
            switch previousAction(for: session) {
            case "seek":
                seek(to: .zero, session: session)
            case "move":
                pendingSeek = nil
                startOrStop(queueClient.previousForSession(playbackSessionId: sessionID,
                    shouldAutoPlay: routePlaybackWanted), asksServer: true)
            case "replay" where listenLink != nil:
                // Back to its start for everyone, which the session carries as a jump.
                seek(to: .zero, session: session)
            case "replay":
                pendingSeek = nil
                startOrStop(queueClient.replayCurrent(shouldAutoPlay: routePlaybackWanted))
            default:
                return
            }
        case let .seek(position):
            guard queueClient.acceptsCommand(
                playbackSessionId: sessionID,
                requiresSeekable: true
            ) else { return }
            seek(to: position, session: session)
        case let .setShuffle(enabled):
            setShuffle(enabled)
        case .cycleRepeat:
            applyEdit(queueClient.cycleRepeatMode())
        case .retry:
            retryCurrentEntry()
        }
    }

    /// Whether Next has an entry to go to: one follows the current entry, or repeat-all wraps to
    /// the first. The same predicate decides the presentation's `canGoNext` without a session.
    private func hasEntryAfterCurrent(_ snapshot: ApplePlaybackQueueSnapshotDto) -> Bool {
        let index = Int(snapshot.currentIndex), entries = presentedQueue(snapshot).all
        guard entries.indices.contains(index) else { return false }
        return index + 1 < entries.count
            || DulcetRepeatMode(rawValue: snapshot.repeatMode) == .all
    }

    private func askWhetherServerAnswers() {
        guard networkAvailable, permitsRemoteProbe, !serverAvailable else { return }
        onPlaybackGaveUpOnServer?()
    }

    /// A person's own Play or Try Again may ask the server even when it last failed to answer: that
    /// failure may be old. Play Next and Play Later keep their rows by the same rule. It authorizes
    /// only that action, so passive continuation keeps its observed availability. Saved/device-only accounts have no wire; OS-offline
    /// devices cannot authorize a probe.
    /// While the saved account is still signing in, a song tapped then waits for it (`startKnownTrack`);
    /// while a song already waits for the next try, so does what follows it, with no network too.
    private var permitsRemoteProbe: Bool {
        waitsForAnotherSignIn != nil || startAwaitingConnection != nil
            || networkAvailable && (wireClient != nil || connectionPending)
    }

    /// Try Again. The core decides what that is (spec §12.1): after a failure before start, a new
    /// attempt inside the same session; after a track that stopped partway, a new attempt inside
    /// the same session, resuming from where it stopped, with the accumulator carried across;
    /// with no session, the selected entry's start. A session that has not failed has nothing to
    /// try again.
    private func retryCurrentEntry() {
        guard account != nil else { return }
        clearCurrentEntryRecoveryBudget()
        // An offline retry may select the song now. Permission to contact the server still waits.
        let allowUnavailable = permitsRemoteProbe || (!networkAvailable && wireClient != nil)
        var transition: ApplePlaybackQueueTransitionDto
        var recoveringHeldRoute = heldRouteFailureAttempt != nil &&
            heldRouteFailureAttempt == queueClient.snapshot().snapshot?.currentSession?.attemptId
        if recoveringHeldRoute {
            transition = queueClient.retryCurrentForRouteRecovery(shouldAutoPlay: true)
            if transition.errorKind == nil && transition.startDirective == nil {
                recoveringHeldRoute = false
                transition = allowUnavailable ? queueClient.retryCurrentAllowingUnavailableCurrent() : queueClient.retryCurrent()
            }
        } else {
            transition = allowUnavailable ? queueClient.retryCurrentAllowingUnavailableCurrent() : queueClient.retryCurrent()
        }
        guard transition.errorKind == nil else { return publishFailure() }
        guard let directive = transition.startDirective else { return }
        routePlaybackWanted = directive.shouldAutoPlay
        if directive.shouldAutoPlay {
            artworkFetchGate?.beginOpening(id: directive.attemptId)
        }
        if recoveringHeldRoute { resetRouteRecoveryClock() }
        publishPreparing()
        start(directive, allowsUnavailableServerProbe: permitsRemoteProbe,
            preservingRouteRecovery: recoveringHeldRoute, isRetry: true)
    }

    /// Play after a stop: the selected entry again, as a new session (spec §12.1), resuming where
    /// the stop saved its position -- the same listen picked up again, one of the few starts that
    /// resume (spec §15.5). The core decides; a session that was not
    /// stopped -- one that ended naturally, above all one whose end is held for a preload -- has
    /// nothing to restart. Returns whether this handled the Play.
    private func restartStoppedEntry() -> Bool {
        guard account != nil else { return false }
        let transition = queueClient.restartStoppedCurrent()
        guard transition.errorKind == nil else {
            publishFailure()
            return true
        }
        guard transition.startDirective != nil else { return false }
        if let directive = transition.startDirective, directive.shouldAutoPlay {
            artworkFetchGate?.beginOpening(id: directive.attemptId)
        }
        publishPreparing()
        start(transition.startDirective)
        return true
    }

    /// Next past the last entry finalizes the session and starts nothing; the engine must then
    /// stop too, or the audio would keep playing under a stopped presentation.
    /// `asksServer` for Next and Previous: with nothing further on this device the queue moves to
    /// the next song anyway and asks for it, and a skip while playing then waits out a dropout as
    /// a song reached by itself does, rather than ending the music. In a dead spot the app often learns
    /// only from this very start that the server is away.
    private func startOrStop(_ transition: ApplePlaybackQueueTransitionDto, asksServer: Bool = false) {
        if transition.startDirective == nil, transition.snapshot?.currentSession == nil {
            retireStart()
            engine.withdrawPausedSelection(for: nil)
            abandonPreload(reason: "queue-finished")
            execute(.stop(commandID: commandID("queue-finished")))
        }
        let plays = transition.startDirective?.shouldAutoPlay == true
        start(transition.startDirective, allowsUnavailableServerProbe: asksServer && permitsRemoteProbe,
            presentsPausedSelection: transition.startDirective?.shouldAutoPlay == false,
            continuingAtBoundary: asksServer && plays)
    }

    /// The engine holds the next song open, at the quality wanted now, and nothing about the current
    /// one is still being settled. Whether it is the song Next goes to, the core says.
    private var canTakeOverPreload: Bool {
        guard let preload, preload.inEngine,
              engine.holdsOpenPreload(DulcetPlaybackAttemptID(preload.attemptID)) else { return false }
        return routeRecoveryTask == nil && heldRouteFailureAttempt == nil && pendingStarts.isEmpty
            && startAwaitingConnection == nil && startingTrackLookup == nil && attemptAwaitingLocalMedia == nil
    }

    /// Next onto the prepared song. The queue is at it already; the engine follows, and what it then
    /// reports of the song before is over for the core. Should it no longer be able to, the entry
    /// starts afresh, as after any other Next.
    private func takeOver(_ next: DulcetPreloadInFlight, _ transition: ApplePlaybackQueueTransitionDto) {
        let outgoing = currentResource
        pendingSeek = nil
        retryLimitReachedForCurrentTrack = false
        routePlaybackWanted = true
        adopt(next)
        // Before publishing, which sends the new song's crossfade and what the lock screen may offer
        // for it: the engine takes neither for a song that is not its current one.
        execute(.takeOverPreloaded(commandID: commandID("take-over"),
            attemptID: DulcetPlaybackAttemptID(next.attemptID))) { [weak self] outcome in
            // A skipped song needs no more bytes. One that ended by itself may still be fading out.
            if case .accepted = outcome {} else { outgoing?.cancelPlayback() }
            guard let self, case .rejected = outcome,
                  queueClient.snapshot().snapshot?.currentSession?.attemptId == next.attemptID else { return }
            preloadLog.append("take-over-refused")
            let again = queueClient.replayCurrent(shouldAutoPlay: routePlaybackWanted)
            startOrStop(again, asksServer: true)
            takesAnySong = again.startDirective?.playbackSessionId
        }
        publish(transition)
    }

    /// The prepared song is the current one from here on, whether the one before it ended or was skipped.
    private func adopt(_ next: DulcetPreloadInFlight) {
        dropLighterAhead()
        takesAnySong = next.sessionID
        currentResource = next.resource
        currentRead = next.localCodec == nil ? next.qualityRead : nil
        currentRead?.committed = true
        currentResource?.promoteFromPrefetch()
        // It can have been prepared during a pause that nobody has ended for it since.
        currentResource?.setPlaybackPaused(!routePlaybackWanted)
        if let currentRead { committedQuality = (next.sessionID, currentRead.quality) }
        cachedFormat = next.localCodec.map { (next.attemptID, $0) }
        currentSoundCheck = (next.sessionID, next.soundCheck)
        currentMix = next.mix.map { (next.sessionID, $0) }
        djRow.changing = nil
        preloadLog.append("advanced")
        automaticPreloadFailuresByItem[next.track.id] = nil
        currentRemoteAttemptID = next.corePlan == nil ? nil : next.attemptID
        boundaryTransportRecoveryAttempt = routePlaybackWanted ? next.attemptID : nil
        routeRecoveryFailedAtMilliseconds = 0
        currentPlanIsTranscoded = next.corePlan?.isTranscoded ?? false
        // Promoted before its own Ready, the mark waits for that Ready (§29.4).
        atmosAttempt = next.localMix != nil || next.corePlan?.isAtmos == true
            ? (next.attemptID, next.track.id, next.ready, next.localMix) : nil
        atmosHeldCache = next.heldCache && !next.ready ? (next.attemptID, next.track.id) : nil
        // A Pause pressed between the two songs holds for this one, and for the next if this one fails.
        if next.isPausedAtEnd { _ = queueClient.recordStartPauseRequested(playbackSessionId: next.sessionID, attemptId: next.attemptID) }
        preload = nil
    }

    // MARK: Queue editing (spec §14.1, §14.2)

    @discardableResult
    func edit(_ intent: DulcetQueueEditIntent) -> Bool {
        switch intent {
        case let .playNext(addition):
            return enqueue(addition, mode: "playNext")
        case let .playLater(addition):
            return enqueue(addition, mode: "playLater")
        case let .goOn(addition, keptHeard):
            // A queue that is gone by now is not started again.
            guard let account, let queued = queueClient.snapshot().snapshot, !addition.tracks.isEmpty,
                  queued.entries.first?.providerInstanceId == account.providerInstanceId else { return false }
            let before = Set(queued.entries.map(\.queueEntryId))
            let transition = queueClient.goOn(insertion: ApplePlaybackQueueInsertionDto(
                items: addition.tracks.map { Self.queueItem($0) }, sourceKind: addition.sourceKind.rawValue,
                sourceRawId: addition.sourceID?.rawID, sourceDisplayName: addition.sourceDisplayName, mode: "playLater"
            ), keptHeard: Int32(clamping: keptHeard))
            guard transition.snapshot?.entries.contains(where: { !before.contains($0.queueEntryId) }) == true else { return false }
            catalog.merge(addition.tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest })
            defer { wantDJOrder(keeping: Self.djSongs) }
            return applyEdit(transition)
        case let .place(addition, places, order):
            guard let account, let queued = queueClient.snapshot().snapshot, !addition.tracks.isEmpty,
                  queued.entries.first?.providerInstanceId == account.providerInstanceId else { return false }
            catalog.merge(addition.tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest })
            return applyEdit(queueClient.place(insertion: ApplePlaybackQueueInsertionDto(
                items: addition.tracks.map { Self.queueItem($0) }, sourceKind: addition.sourceKind.rawValue, sourceRawId: addition.sourceID?.rawID,
                sourceDisplayName: addition.sourceDisplayName, mode: "playLater"
            ), at: places.map { KotlinInt(int: Int32(clamping: $0)) }, order: order))
        case let .move(entryID, toIndex):
            guard let coreIndex = coreIndex(forPresentedIndex: toIndex),
                  let snapshot = queueClient.snapshot().snapshot else { return false }
            let current = Int(snapshot.currentIndex)
            if current >= 0 {
                let from = snapshot.entries.firstIndex { $0.queueEntryId == entryID.rawValue }
                if (from != nil && from! <= current) || coreIndex <= current { return false }
            }
            return applyEdit(queueClient.moveEntry(
                queueEntryId: entryID.rawValue,
                toIndex: Int32(coreIndex)
            ))
        case let .moveEntries(ids, before):
            return applyEdit(queueClient.moveEntries(queueEntryIds: ids.map(\.rawValue), beforeEntryId: before?.rawValue))
        case let .removeEntries(ids):
            return applyEdit(queueClient.removeEntries(queueEntryIds: ids.map(\.rawValue)))
        case .clearUpcoming:
            stopWaitingForAutoplay()
            return applyEdit(queueClient.clearUpcoming())
        case .renewStation:
            return applyEdit(queueClient.renewStation())
        case let .jump(entryID):
            let transition = queueClient.jumpTo(queueEntryId: entryID.rawValue, allowUnavailable: permitsRemoteProbe)
            // Without a network, a song that isn't here starts nothing: what plays goes on, and the list says why.
            guard transition.errorKind == nil, transition.startDirective != nil else { return false }
            if let directive = transition.startDirective, directive.shouldAutoPlay {
                artworkFetchGate?.beginOpening(id: directive.attemptId)
            }
            chosenSong = transition.startDirective?.playbackSessionId
            publishPreparing()
            start(transition.startDirective, allowsUnavailableServerProbe: permitsRemoteProbe)
            return true
        }
    }

    /// `queueEntries` omits entries the catalog cannot name yet, so a position in it is not a
    /// position in the core queue. The core position is the one the entry now shown at that
    /// presented position occupies: moving onto it lands after it when moving down and before it
    /// when moving up, which is what the presented list shows.
    private func coreIndex(forPresentedIndex presented: Int) -> Int? {
        guard let entries = currentPresentation.nowPlaying?.queueEntries,
              entries.indices.contains(presented),
              let core = queueClient.snapshot().snapshot?.entries.firstIndex(where: {
                  $0.queueEntryId == entries[presented].id.rawValue
              }) else { return nil }
        return core
    }

    private func enqueue(_ addition: DulcetQueueAddition, mode: String) -> Bool {
        guard account != nil, !addition.tracks.isEmpty else { return false }
        let playInstead = DulcetPlaybackQueueIntent(
            tracks: addition.tracks,
            sourceKind: addition.sourceKind,
            sourceID: addition.sourceID,
            sourceDisplayName: addition.sourceDisplayName,
            startIndex: 0,
            shuffle: false
        )
        // "Play Next" into an empty player means "play this": there is no queue to add to. The
        // core's queue decides emptiness, not the presentation -- a track that is still
        // preparing presents no now-playing item, and replacing its queue then would throw away
        // what the person just started.
        guard let queued = queueClient.snapshot().snapshot, !queued.entries.isEmpty,
              queued.entries.first?.providerInstanceId == account?.providerInstanceId else {
            replaceQueueAndPlay(playInstead, fromAddition: true)
            return true
        }
        catalog.merge(
            Dictionary(addition.tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest }),
            uniquingKeysWith: { _, latest in latest }
        )
        let before = Set(queued.entries.map(\.queueEntryId))
        defer { queuedByHand.formUnion(queueClient.snapshot().snapshot?.entries.map(\.queueEntryId).filter { !before.contains($0) } ?? []) }
        return applyEdit(queueClient.enqueue(insertion: ApplePlaybackQueueInsertionDto(
            items: addition.tracks.map { track in
                Self.queueItem(track)
            },
            sourceKind: addition.sourceKind.rawValue,
            sourceRawId: addition.sourceID?.rawID,
            sourceDisplayName: addition.sourceDisplayName,
            mode: mode
        ), allowUnavailable: permitsRemoteProbe))
    }

    /// Publishes the whole edit, including a spent stop point, then resumes a held end when
    /// its discarded preload can no longer take over.
    @discardableResult
    private func applyEdit(_ transition: ApplePlaybackQueueTransitionDto) -> Bool {
        guard transition.errorKind == nil else { return false }
        let held = preload.flatMap { $0.endHeld ? $0 : nil }
        handleDiscardedPreload(transition.discardedPreloadAttemptId)
        publish(transition)
        if let directive = transition.startDirective {
            // The edit discarded a preload the core had held a natural end for: the next entry
            // starts now, or nothing ever would.
            if let held { startAfterHeldEnd(directive, of: held) } else { start(directive, continuingAtBoundary: true) }
            return true
        }
        if dj.isOn { askDJ() }
        requestPreloadIfNeeded()
        return true
    }

    func disconnect() {
        invalidatePlaybackForMediaBindingChange()
    }

    // MARK: Listening together

    private weak var listenLink: (any DulcetListenObserving)?
    /// A call or lost headphones silenced this device alone. The others' next song must not sound here.
    private var listenWaitsForPlay = false
    /// The queue from before the session, which comes back paused where it was.
    private var ownQueue: (tracks: [DulcetTrack], index: Int, position: Int64, name: String)?
    /// Finds the others' songs in this device's library.
    var listenSearch: (any DulcetServerSearching)?
    private var restoredStart: (attemptID: String, position: Int64)?

    /// Where a start begins. In a session the others' position counts, and the coordinator brings it.
    private func startPosition(_ directive: ApplePlaybackStartDirectiveDto) -> Int64 {
        if let restoredStart, restoredStart.attemptID == directive.attemptId { return restoredStart.position }
        return listenLink == nil ? directive.resumePositionMilliseconds : 0
    }

    private func listenName(for playbackSessionID: String) -> String? {
        guard let listenLink, let snapshot = queueClient.snapshot().snapshot else { return nil }
        if let session = snapshot.currentSession, session.playbackSessionId == playbackSessionID {
            return listenLink.audioName(of: session.queueEntryId, next: false)
        }
        let next = Int(snapshot.currentIndex) + 1
        guard snapshot.entries.indices.contains(next) else { return nil }
        return listenLink.audioName(of: snapshot.entries[next].queueEntryId, next: true)
    }

    var listenRows: DulcetListenRows? {
        guard account != nil, let snapshot = queueClient.snapshot().snapshot else { return nil }
        let queue = presentedQueue(snapshot)
        return DulcetListenRows(
            rows: queue.entries.map { .init(id: $0.id.rawValue, track: $0.track) },
            current: queue.currentEntryIndex.map { queue.entries[$0].id.rawValue },
            session: snapshot.currentSession?.playbackSessionId,
            plays: listenWaitsForPlay || routePlaybackWanted
        )
    }

    func listenBegin(_ link: any DulcetListenObserving, connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) {
        ownQueue = nil
        listenWaitsForPlay = false
        listenLink = link
        // Prepared under a name of its own, which no other device knows.
        if let preload, !preload.endHeld { discardPreload(preload, reason: "listening") }
        let session = queueClient.snapshot().snapshot?.currentSession
        let name = session.flatMap { link.audioName(of: $0.queueEntryId, next: false) }
        let joined = engine.joinGroup(currentName: name, connect)
        applyListeningPreference()
        if !joined, name != nil, let session {
            let again = queueClient.jumpTo(queueEntryId: session.queueEntryId, allowUnavailable: permitsRemoteProbe)
            guard again.errorKind == nil else { return }
            if let attempt = again.startDirective?.attemptId { restoredStart = (attempt, session.positionMilliseconds) }
            startShared(again, plays: routePlaybackWanted)
        }
    }

    func listenEnd() {
        guard listenLink != nil else { return }
        listenLink = nil
        listenWaitsForPlay = false
        engine.leaveGroup()
        applyListeningPreference()
        guard let own = ownQueue else { return requestPreloadIfNeeded() }
        ownQueue = nil
        startQueue(own.tracks, at: own.index, plays: false, name: own.name, position: own.position) { _ in }
    }

    func listenStart(_ tracks: [DulcetTrack], at index: Int, plays: Bool, setsOwnAside: Bool, named: ([String]) -> Void) {
        if setsOwnAside, let snapshot = queueClient.snapshot().snapshot, let rows = listenRows,
           let index = rows.rows.firstIndex(where: { $0.id == rows.current }) {
            ownQueue = (rows.rows.map(\.track), index, snapshot.currentSession?.positionMilliseconds ?? 0,
                        snapshot.entries.first?.sourceDisplayName ?? "")
        }
        startQueue(tracks, at: index, plays: plays && !listenWaitsForPlay, name: DulcetPlaybackStrings.listeningTogether,
                   position: 0, named: named)
    }

    func listenAdd(_ tracks: [DulcetTrack], named: ([String]) -> Void) {
        let before = Set(queueClient.snapshot().snapshot?.entries.map(\.queueEntryId) ?? [])
        catalog.merge(tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest })
        let transition = queueClient.enqueue(insertion: ApplePlaybackQueueInsertionDto(
            items: tracks.map { Self.queueItem($0) }, sourceKind: DulcetPlaybackQueueSourceKind.library.rawValue, sourceRawId: nil,
            sourceDisplayName: DulcetPlaybackStrings.listeningTogether, mode: "playLater"
        ), allowUnavailable: permitsRemoteProbe)
        guard transition.errorKind == nil else { return }
        named(queueClient.snapshot().snapshot?.entries.map(\.queueEntryId).filter { !before.contains($0) } ?? [])
        applyEdit(transition)
    }

    func listenRemove(_ ids: [String]) {
        edit(.removeEntries(ids.map(DulcetQueueEntryID.init)))
    }

    func listenArrange(_ ids: [String]) {
        guard let snapshot = queueClient.snapshot().snapshot else { return }
        let upcoming = snapshot.entries.dropFirst(Int(snapshot.currentIndex) + 1).map(\.queueEntryId)
        let available = Set(upcoming)
        let wanted = ids.filter(available.contains)
        guard !upcoming.starts(with: wanted) else { return }
        applyEdit(queueClient.arrangeUpcoming(queueEntryIds: wanted))
    }

    func listenJump(to id: String, plays: Bool) {
        let transition = queueClient.jumpTo(queueEntryId: id, allowUnavailable: permitsRemoteProbe)
        guard transition.errorKind == nil else { return }
        startShared(transition, plays: plays && !listenWaitsForPlay)
    }

    func listenStepOut() {
        retireStart()
        abandonPreload(reason: "listening-missing")
        execute(.stop(commandID: commandID("listening-missing")))
    }

    private func startQueue(_ tracks: [DulcetTrack], at index: Int, plays: Bool, name: String, position: Int64,
                            named: ([String]) -> Void) {
        guard account != nil, !tracks.isEmpty else { return }
        catalog.merge(tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest })
        let transition = queueClient.replaceAndStart(request: ApplePlaybackQueueRequestDto(
            items: tracks.map { Self.queueItem($0) }, sourceKind: DulcetPlaybackQueueSourceKind.library.rawValue,
            sourceRawId: nil, sourceDisplayName: name, startIndex: Int32(index), shuffle: false, station: nil
        ), allowUnavailable: permitsRemoteProbe)
        guard transition.errorKind == nil else { return publishFailure() }
        queueGeneration += 1
        named(queueClient.snapshot().snapshot?.entries.map(\.queueEntryId) ?? [])
        if position > 0, let attempt = transition.startDirective?.attemptId { restoredStart = (attempt, position) }
        startShared(transition, plays: plays)
    }

    private func startShared(_ transition: ApplePlaybackQueueTransitionDto, plays: Bool) {
        if !plays, let directive = transition.startDirective {
            // As a Pause pressed while the song opens: it opens paused.
            _ = queueClient.recordStartPauseRequested(playbackSessionId: directive.playbackSessionId, attemptId: directive.attemptId)
        }
        publishPreparing()
        start(transition.startDirective, allowsUnavailableServerProbe: permitsRemoteProbe, plays: plays)
    }

    func listenCandidates(for text: String) async -> [DulcetTrack]? {
        guard let account = presentationAccount, networkAvailable, let search = listenSearch else { return nil }
        return await withCheckedContinuation { answer in
            _ = search.search(DulcetSearchPageRequest(
                providerInstanceID: account.providerInstanceID, normalizedServerURL: account.normalizedServerURL,
                username: account.username, password: account.password, allowLocalHTTP: account.allowLocalHTTP,
                query: text, artistCount: 0, artistOffset: 0, albumCount: 0, albumOffset: 0, trackCount: 20, trackOffset: 0
            )) { outcome in
                guard case let .loaded(page) = outcome else { return answer.resume(returning: nil) }
                answer.resume(returning: page.results.compactMap(\.playableTrack))
            }
        }
    }

    private func retireStart(releasingArtworkGate: Bool = true) {
        currentResource?.cancelPlayback()
        currentResource = nil
        boundaryTransportRecoveryAttempt = nil
        if let activeDirectiveIdentity { pendingStarts[activeDirectiveIdentity] = nil }
        activeDirectiveIdentity = nil
        resolving?.operation.cancel()
        resolving = nil
        cancelQueueMetadataLookups()
        if releasingArtworkGate {
            artworkFetchGate?.endAll()
        }
    }

    private func cancelQueueMetadataLookups() {
        restoreLookupEntryID = nil
        let start = startingTrackLookup
        startingTrackLookup = nil
        start?.deadline?.cancel()
        start?.operation?.cancel()
        let preload = preloadingTrackLookup
        preloadingTrackLookup = nil
        preload?.operation?.cancel()
        preloadLookupRetry = nil
        restoringTrackLookup?.cancel()
        restoringTrackLookup = nil
    }

    /// A replaced queue or account's AutoPlay fill can change nothing when it lands, and its
    /// lookups must not linger against a server this binding no longer speaks to.
    private func cancelQueueMetadataFill() {
        for fill in queueMetadataFillLookups.values { fill.operation?.cancel() }
        queueMetadataFillLookups = [:]
        queueMetadataFillAttempted = []
        queueMetadataFillServerRun &+= 1
    }

    /// A queued row the catalog has just learned to name changes only which rows Up Next shows.
    /// The status, the track playing, its position and the engine's commands stay as last
    /// published: a full publish here would show a route recovery's held failure, show a gapless
    /// handover as stopped, and send crossfade before the engine has an item. With nothing
    /// presented, or a presentation for another entry, the next publication shows the rows.
    private func republishQueueRows() {
        guard let nowPlaying = currentPresentation.nowPlaying,
              let shown = nowPlaying.currentEntryIndex, nowPlaying.queueEntries.indices.contains(shown),
              let snapshot = queueClient.snapshot().snapshot else { return }
        let queue = presentedQueue(snapshot)
        guard let current = queue.currentEntryIndex,
              queue.entries[current].id == nowPlaying.queueEntries[shown].id else { return }
        emitPresentation(.init(status: currentPresentation.status,
            nowPlaying: nowPlaying.withQueueRows(queue.entries, currentEntryIndex: current)))
    }

    private func isCurrentStart(_ attemptID: String) -> Bool {
        activeDirectiveIdentity == attemptID &&
            queueClient.snapshot().snapshot?.currentSession?.attemptId == attemptID
    }

    private func start(_ directive: ApplePlaybackStartDirectiveDto?, allowsUnavailableServerProbe: Bool = false,
        preservingRouteRecovery: Bool = false, presentsPausedSelection: Bool = false,
        continuingAtBoundary: Bool = false, isRetry: Bool = false, plays: Bool? = nil) {
        if directive != nil, autoplayWait != nil { cancelAutoplay(clearRetry: true) }
        let waiting = startAwaitingConnection, settling = attemptAwaitingLocalMedia
        followsWaitingSong = waiting != nil
        attemptAwaitingLocalMedia = nil
        startAwaitingConnection = nil
        // What follows a waiting song waits as it did. A song that needs no server ends the wait.
        defer { if startAwaitingConnection == nil, attemptAwaitingLocalMedia == nil { stopWaitingForAnotherSignIn() } }
        startsAt = directive.flatMap { startPosition($0) > 0 ? ($0.attemptId, startPosition($0)) : nil }
        if lighterAhead?.plan == nil || lighterAhead?.session != directive?.playbackSessionId ||
            originalOnlySession == directive?.playbackSessionId || nextStreamingQuality != .automatic { dropLighterAhead() }
        guard let directive else {
            // Nothing took the place of the song that waits (Previous on it starts nothing while its
            // server is away): it goes on waiting, as it is still shown.
            if let waiting, isCurrentStart(waiting.attemptID) { startAwaitingConnection = waiting }
            if let settling, isCurrentStart(settling) { attemptAwaitingLocalMedia = settling }
            artworkFetchGate?.endAll()
            publish(queueClient.snapshot())
            return
        }
        let shouldAutoPlay = plays ?? directive.shouldAutoPlay
        if shouldAutoPlay {
            artworkFetchGate?.beginOpening(id: directive.attemptId)
        } else {
            artworkFetchGate?.endAll()
        }
        retireStart(releasingArtworkGate: false)
        activeDirectiveIdentity = directive.attemptId
        if continuingAtBoundary || isRetry { boundaryTransportRecoveryAttempt = directive.attemptId }
        retryLimitReachedForCurrentTrack = false
        if !preservingRouteRecovery {
            resetRouteRecovery()
            routeRecoveryRestarts = nil
            routeRecoveryFailedAtMilliseconds = max(0, directive.resumePositionMilliseconds)
            // Preload failures for a track must never restrict it once it becomes current.
            let startingItem = DulcetProviderItemID(
                providerInstanceID: directive.providerInstanceId,
                rawID: directive.rawId
            )
            automaticPreloadFailuresByItem[startingItem] = nil
            preloadRetry = nil
        }
        routePlaybackWanted = shouldAutoPlay
        currentRemoteAttemptID = nil
        // Replacing the engine item also removes its preloaded item. The core discarded its
        // registration when it began this session.
        abandonPreload(reason: "start")
        // And it starts from its own file, at its own level, whatever it came in with before.
        if currentMix?.sessionID == directive.playbackSessionId { currentSoundCheck = nil }
        currentMix = nil
        djRow.changing = nil
        // A replacement retires the engine's artwork. A retry keeps its session (§12.1);
        // let the next attempt fetch artwork for that session again.
        cancelArtwork(sessionID: directive.playbackSessionId)
        let nextTrack = catalog[DulcetProviderItemID(providerInstanceID: directive.providerInstanceId, rawID: directive.rawId)]
        if shouldAutoPlay {
            presentWaitingSelection(nextTrack, directive: directive, isRetry: isRetry)
        } else if presentsPausedSelection && nextTrack == nil {
            _ = presentPausedSelection(nil, directive: directive)
        } else if !presentsPausedSelection {
            engine.withdrawPausedSelection(for: nil)
        }
        if shouldAutoPlay {
            restoredPausedSessions.remove(directive.playbackSessionId)
        } else {
            restoredPausedSessions.insert(directive.playbackSessionId)
        }
        let trackID = DulcetProviderItemID(providerInstanceID: directive.providerInstanceId, rawID: directive.rawId)
        guard let track = nextTrack else {
            let attemptID = directive.attemptId
            let generation = mediaBindingGeneration
            pendingStarts[attemptID] = PendingStart(resumePositionMilliseconds: startPosition(directive))
            let usesLookupDeadline = continuingAtBoundary || preservingRouteRecovery
            let lookupID = UUID()
            startingTrackLookup = (lookupID, nil, nil)
            publishPreparing()
            let complete: @MainActor (DulcetTrack?) -> Void = { [weak self] track in
                guard let self, let lookup = startingTrackLookup, lookup.id == lookupID else { return }
                startingTrackLookup = nil
                lookup.deadline?.cancel()
                let pending = pendingStarts.removeValue(forKey: attemptID)
                guard mediaBindingGeneration == generation, hasIdentityAuthority, isCurrentStart(attemptID),
                      pending != nil else {
                    if activeDirectiveIdentity == attemptID { activeDirectiveIdentity = nil }
                    artworkFetchGate?.end(id: attemptID)
                    return
                }
                guard let track = catalog[trackID] ?? track, track.id == trackID else {
                    // An automatic start without metadata can retry this entry. Let the next
                    // authenticated server answer wake it even if the network path stayed up.
                    if usesLookupDeadline && routePlaybackWanted {
                        guard staysAfterServerLoss(attemptID) else { return }
                    }
                    recordStartFailure(attemptId: attemptID, errorKind: "transport")
                    return
                }
                catalog[trackID] = track
                if routePlaybackWanted { presentWaitingSelection(track, directive: directive, isRetry: false) }
                Self.log.notice("queue metadata recovered for start")
                startKnownTrack(track, directive: directive, shouldAutoPlay: routePlaybackWanted,
                    allowsUnavailableServerProbe: allowsUnavailableServerProbe,
                    presentsPausedSelection: presentsPausedSelection)
            }
            guard let operation = lookupQueuedTrack?(trackID, complete) else {
                complete(nil)
                return
            }
            guard startingTrackLookup?.id == lookupID else { return }
            startingTrackLookup?.operation = operation
            // Explicit Play keeps the reader's normal timeout.
            guard usesLookupDeadline else { return }
            let sleep = startTrackLookupSleep
            let deadline = Task { @MainActor [weak self] in
                do { try await sleep() } catch { return }
                guard !Task.isCancelled, self?.startingTrackLookup?.id == lookupID else { return }
                Self.log.notice("queue metadata lookup reached its start deadline")
                complete(nil)
                operation.cancel()
            }
            startingTrackLookup?.deadline = deadline
            return
        }
        startKnownTrack(track, directive: directive, shouldAutoPlay: shouldAutoPlay,
            allowsUnavailableServerProbe: allowsUnavailableServerProbe, presentsPausedSelection: presentsPausedSelection)
    }

    private func startKnownTrack(_ track: DulcetTrack, directive: ApplePlaybackStartDirectiveDto,
        shouldAutoPlay: Bool, allowsUnavailableServerProbe: Bool, presentsPausedSelection: Bool) {
        // Every start that is to play, whatever it follows -- a tap, a skip, a sign-in, the song
        // before it (spec §14.1): the engine replaces its item in one step and plays it as soon as
        // it can, so the system never sees the old entry paused, nor the new one paused for as
        // long as it opens. For attenuation the engine loads tracks
        // and installs the audio mix on the main actor before attaching the item.
        // Only from the top: a resumed start must not sound its first moments before the seek.
        // A restart that route recovery makes by itself takes the place of the waiting song, which
        // the system already shows as playing (`presentWaitingEntry`). On Apple TV nothing shows it,
        // so there each of many restarts would read as a song playing, and they open paused.
        var handOverPlaying = shouldAutoPlay && startPosition(directive) <= 0
#if os(tvOS)
        if attemptStartedByRecovery == directive.attemptId { handOverPlaying = false }
#endif
        routePlaybackWanted = shouldAutoPlay
        let staged = presentsPausedSelection && !shouldAutoPlay && presentPausedSelection(track, directive: directive)
        if staged {
            fetchArtwork(for: track, sessionID: directive.playbackSessionId)
        }
        guard let sourceContainer = track.sourceContainer?.coreContainer else {
            // The server named no format for this item: nothing to resolve,
            // and nothing about the connection -- the item's own failure.
            recordStartFailure(attemptId: directive.attemptId, errorKind: "sourceUnavailable")
            return
        }
        if let ahead = lighterAhead, let plan = ahead.plan, !asksForAtmos(track) {
            goOn(with: ahead, plan, for: track, directive: directive, shouldAutoPlay: shouldAutoPlay)
            return
        }
        // What this device holds is chosen by whether the server answers, never by permission to
        // ask it: a copy of any quality, or one the store has yet to read, comes before a probe.
        let serverAnswers = networkAvailable && (serverAvailable || downloadController == nil) && wireClient != nil
        let canReachServer = serverAnswers || (allowsUnavailableServerProbe && permitsRemoteProbe)
        currentRead = nil
        cachedFormat = nil
        let atmos = asksForAtmos(track)
        let automatic = nextStreamingQuality == .automatic && !atmos
        let requestedQuality: StreamingQuality
        if !automatic {
            requestedQuality = nextStreamingQuality == .automatic ? .original : nextStreamingQuality
        } else if let committedQuality, committedQuality.session == directive.playbackSessionId {
            requestedQuality = committedQuality.quality
        } else {
            let measured = measuredQuality(track)
            if let retry = automaticRetry, retry.session == directive.playbackSessionId,
               Self.kbps(retry.quality) < min(Self.kbps(measured), sourceRates[track.id] ?? .max) {
                requestedQuality = retry.quality
            } else {
                requestedQuality = measured
            }
        }
        if automatic {
            Self.log.notice("quality opening=\(Self.kbps(requestedQuality), privacy: .public) speed=\(self.recentSpeed(within: .seconds(300)), privacy: .public) pages=\(ConnectionNetworkEvents.shared.paceKbps(), privacy: .public) rate=\(self.sourceRates[track.id] ?? 0, privacy: .public)")
            currentRead = automaticRead(track, attempt: directive.attemptId, quality: requestedQuality,
                                        fromTheTop: startPosition(directive) <= 0)
        }
        stereoOnceItems.remove(track.id)
        atmosAttempt = nil
        atmosHeldCache = nil
        let offline = downloadController?.offlinePlaybackAsset(
            for: track,
            preferredQualityWireName: requestedQuality.wireName,
            allowLowerQualityFallback: !serverAnswers, asksForAtmos: atmos
        )
        // A stream-cache recording is stereo, so a
        // song asked for in Atmos streams the mix -- but only while the server is known to answer,
        // and the copy is kept until the mix is ready: an unreachable server, a failed extension
        // read or a failed start plays the copy (§29.4).
        let holdsCacheForAtmos = atmos && canReachServer && serverAvailable && offline?.isStreamCache == true
        if let offline, !holdsCacheForAtmos {
            artworkFetchGate?.end(id: directive.attemptId)
            if offline.isAtmos { atmosAttempt = (directive.attemptId, track.id, false, offline.localMix) }
            currentRead = nil
            cachedFormat = localCodec(offline).map { (directive.attemptId, $0) }
            currentPlanIsTranscoded = false
            pendingStarts[directive.attemptId] = PendingStart(resumePositionMilliseconds: startPosition(directive))
            if !shouldAutoPlay {
                restoredPausedSessions.insert(directive.playbackSessionId)
            }
            publishPreparing()
            let plan = DulcetPlaybackPlan(
                playbackSessionID: DulcetPlaybackSessionID(directive.playbackSessionId),
                attemptID: DulcetPlaybackAttemptID(directive.attemptId),
                deliveryProtocol: .httpProgressive,
                expectedContainer: offline.expectedContainer,
                resource: offline.resource,
                metadata: DulcetNowPlayingMetadata(
                    title: track.title,
                    artist: track.artistNames.joined(separator: ", "),
                    albumTitle: track.albumTitle
                )
            )
            Self.startLog.notice("start stage plan source=local atmos=\(offline.isAtmos, privacy: .public) asked=\(atmos, privacy: .public)")
            if staged {
                prepare(plan, for: track)
            } else if handOverPlaying {
                handOver(plan, for: track)
            } else {
                execute(.stop(commandID: commandID("replace"))) { [weak self] _ in
                    guard let self, isCurrentStart(directive.attemptId) else { return }
                    prepare(plan, for: track)
                }
            }
            return
        }
        if !serverAnswers, let downloads = downloadController, downloads.localMediaIsSettling,
           attemptSettledLocalMedia != directive.attemptId {
            artworkFetchGate?.end(id: directive.attemptId)
            // Just after a launch the download store has not yet read which files are on this
            // device, so no local file is not the same as none. Offline, starting now presented
            // a downloaded track restored at launch as one that could not play (OBSERVED in
            // the iPhone design tour's offline relaunch). Wait for the store, then start.
            attemptAwaitingLocalMedia = directive.attemptId
            publishPreparing()
            let generation = mediaBindingGeneration
            // Once, from whichever comes first: the store settling, or the limit. The store can
            // settle without having read its files, and can be superseded before it settles.
            let resume: @MainActor () -> Void = { [weak self] in
                guard let self, self.mediaBindingGeneration == generation,
                      self.attemptAwaitingLocalMedia == directive.attemptId else { return }
                self.attemptSettledLocalMedia = directive.attemptId
                self.start(directive, allowsUnavailableServerProbe: allowsUnavailableServerProbe,
                           preservingRouteRecovery: self.routeRecoveryBegan != nil,
                           presentsPausedSelection: presentsPausedSelection,
                           continuingAtBoundary: self.boundaryTransportRecoveryAttempt == directive.attemptId, plays: self.routePlaybackWanted)
                self.goOnWithWhatIsHere()
            }
            downloads.whenLocalMediaSettles(resume)
            let limit = localMediaSettleLimit
            Task { @MainActor in
                try? await Task.sleep(for: limit)
                resume()
            }
            return
        }
        if wireClient == nil, waitsForAnotherSignIn != nil || connectionPending && (networkAvailable || followsWaitingSong),
           allowsUnavailableServerProbe || boundaryTransportRecoveryAttempt == directive.attemptId {
            artworkFetchGate?.end(id: directive.attemptId)
            // The app has just opened and is still signing in. The song is the queue's already, so
            // it is shown as opening, and starts the moment this controller may ask the server --
            // or says why it can't, if the server refuses the sign-in.
            Self.startLog.notice("start stage waits for sign-in")
            if waitsForAnotherSignIn != nil { waitForAnotherSignIn() }
            startAwaitingConnection = (directive.attemptId, otherAudioIsPlaying(), { [weak self] in
                guard let self else { return }
                self.start(directive, allowsUnavailableServerProbe: allowsUnavailableServerProbe,
                    presentsPausedSelection: presentsPausedSelection,
                    continuingAtBoundary: self.boundaryTransportRecoveryAttempt == directive.attemptId, plays: self.routePlaybackWanted)
            })
            // The song before this one falls silent now: the wait can be long, and the screen and
            // Pause are already about the new song. Paused and not stopped, because the engine
            // reports a call or an unplugged headphone only for an item it still has.
            execute(.pause(commandID: commandID("await-sign-in")))
            publishPreparing()
            return
        }
        Self.log.notice("start source eligibility remote=\(canReachServer, privacy: .public) network=\(self.networkAvailable, privacy: .public) server=\(self.serverAvailable, privacy: .public) wanted=\(shouldAutoPlay, privacy: .public)")
        guard canReachServer, let wireClient else {
            // An invalid local file cannot turn passive continuation or an OS-offline retry
            // into a new remote probe. Only this contact-authorized explicit retry may probe.
            // No connection to the server at all: that is never the item's own failure, so it
            // must not read as one and send the queue skipping (spec §12.12).
            recordStartFailure(attemptId: directive.attemptId, errorKind: "transport")
            return
        }
        pendingStarts[directive.attemptId] = PendingStart(resumePositionMilliseconds: startPosition(directive))
        if !shouldAutoPlay {
            restoredPausedSessions.insert(directive.playbackSessionId)
        }
        if holdsCacheForAtmos { atmosHeldCache = (directive.attemptId, track.id) }
        // The copy plays instead of whatever went wrong with the mix: the same directive again,
        // stereo this once, which finds the copy.
        let playHeldCache: @MainActor () -> Bool = { [weak self] in
            guard let self, holdsCacheForAtmos, atmosHeldCache?.attemptID == directive.attemptId else { return false }
            atmosHeldCache = nil
            stereoOnceItems.insert(track.id)
            pendingStarts[directive.attemptId] = nil
            Self.log.notice("atmos start did not come through; playing the stream-cache copy")
            startKnownTrack(track, directive: directive, shouldAutoPlay: routePlaybackWanted,
                allowsUnavailableServerProbe: false, presentsPausedSelection: false)
            return true
        }
        publishPreparing()
        // With no known rate the ordinary cap checks getSong and drops the hint for an
        // original already at or below 256. A FLAC is above that, and its first tap waits.
        let request = PlaybackResolveRequest(
            playbackSessionId: PlaybackSessionId(value: directive.playbackSessionId),
            attemptId: AttemptId(value: directive.attemptId),
            itemId: ProviderItemId(
                providerInstanceId: directive.providerInstanceId,
                rawId: directive.rawId
            ),
            sourceContainer: sourceContainer,
            supportsTranscodingExtension: false,
            deviceProfile: Self.deviceProfile,
            legacyPreference: automatic && requestedQuality != .original
                && (sourceRates[track.id] != nil || track.sourceContainer == .flac)
                ? LegacyPlaybackPreference(format: .mp3, maxBitRateKbps: KotlinInt(int: 256))
                : LegacyPlaybackPreference(format: nil, maxBitRateKbps: nil),
            legacyTimeOffset: nil,
            atmos: atmos
        ).withStreamingQuality(quality: requestedQuality)
        let wireSource = self.wireSource
        let identityAccess = accountIdentityAccess
        // Automatic only uses complete, byte-addressable representations.
        let recoveryPosition = !automatic && (heldRouteFailureAttempt != nil || stereoReplacementAttempt == directive.attemptId)
            ? startPosition(directive) : 0
        let resolve: (PlaybackResolveRequest, @escaping (ApplePlaybackResolutionOutcomeDto) -> Void) -> any ApplePlaybackWireOperation = { [resolvePlayback] request, completion in
            if recoveryPosition > 0 {
                return wireClient.startResolveForRouteRecovery(request: request,
                    confirmedPositionMilliseconds: recoveryPosition, completion: completion)
            }
            return resolvePlayback(wireClient, request, completion)
        }
        Self.startLog.notice("start stage resolve")
        let operation = resolve(request) { [weak self] outcome in
            Task { @MainActor [weak self] in
                guard let self,
                      // A refreshed sign-in reopens the same attempt with a new authority.
                      self.accountIdentityAccess === identityAccess, self.hasIdentityAuthority,
                      self.isCurrentStart(directive.attemptId) else { return }
                self.resolving = nil
                guard let corePlan = outcome.plan else {
                    // A withdrawn request is not a failure: it is neither presented nor skipped
                    // past (spec §12.12). Every withdrawal here also retires this directive, so
                    // the identity check above already drops it; this keeps that true should a
                    // withdrawal ever arrive for a directive that is still current.
                    guard outcome.errorKind != "cancelled" else {
                        self.artworkFetchGate?.end(id: directive.attemptId)
                        return
                    }
                    if self.fallBackToOriginal(directive.attemptId, error: outcome.errorKind ?? "") { return }
                    if outcome.errorKind == "transport" || outcome.errorKind == "tlsUntrusted" {
                        guard self.staysAfterServerLoss(directive.attemptId) else { return }
                    }
                    if playHeldCache() { return }
                    self.recordStartFailure(
                        attemptId: directive.attemptId,
                        errorKind: Self.closedFailureKind(outcome.errorKind)
                    )
                    return
                }
                // The server answered in stereo (no mix advertised, or its list could not be read):
                // the device's copy is that same stereo song.
                if !corePlan.isAtmos, playHeldCache() { return }
                self.serverOffsetAttempt = corePlan.mediaTimeOffsetMilliseconds > 0
                    ? (directive.attemptId, corePlan.mediaTimeOffsetMilliseconds) : nil
                if corePlan.mediaTimeOffsetMilliseconds > 0, self.pendingStarts[directive.attemptId] != nil {
                    self.pendingStarts[directive.attemptId] = PendingStart(resumePositionMilliseconds: 0)
                }
                self.currentRemoteAttemptID = directive.attemptId
                self.currentPlanIsTranscoded = corePlan.isTranscoded
                self.atmosAttempt = corePlan.isAtmos ? (directive.attemptId, track.id, false, nil) : nil
                Self.startLog.notice("start stage resolved atmos=\(corePlan.isAtmos, privacy: .public) asked=\(atmos, privacy: .public)")
                let plan = DulcetCorePlaybackPlanFactory.makePlan(
                    client: wireClient,
                    corePlan: corePlan,
                    metadata: DulcetNowPlayingMetadata(
                        title: track.title,
                        artist: track.artistNames.joined(separator: ", "),
                        albumTitle: track.albumTitle
                    ),
                    duration: track.duration?.playbackTimeInterval,
                    retaining: wireSource,
                    fixtureRequestOrigin: self.fixtureRequestOrigin?(corePlan),
                    qualityRead: self.currentRead,
                    onResource: { resource in
                        self.currentResource = resource
                        if !self.routePlaybackWanted { resource.setPlaybackPaused(true) }
                    },
                    wrapResource: self.cacheWrapper(
                        for: track,
                        qualityWireName: corePlan.isTranscoded ? requestedQuality.wireName : StreamingQuality.original.wireName,
                        // A request for the mix (rendition=atmos) is never cached: it would play
                        // for a listener who turned Atmos off (§29.4).
                        cacheRemoteResponses: corePlan.mediaTimeOffsetMilliseconds == 0 && !corePlan.isAtmos
                    )
                )
                Self.startLog.notice("start stage plan source=remote")
                if staged {
                    self.prepare(plan, for: track)
                } else if handOverPlaying, self.routePlaybackWanted {
                    // Read again here, not when the skip was pressed: a Pause, a call or a lost
                    // output while the plan resolved withdrew the autoplay, and the skip then
                    // opens paused through the stop-then-prepare below.
                    self.handOver(plan, for: track)
                } else {
                    self.execute(.stop(commandID: self.commandID("replace"))) { [weak self] _ in
                        guard let self, !identityRejected, identityAccess?.authorized != false,
                              isCurrentStart(directive.attemptId) else { return }
                        prepare(plan, for: track)
                    }
                }
            }
        }
        resolving = (directive, operation)
    }

    /// The same listen goes on with the version that was read ahead: its bytes are here or on their way.
    private func goOn(with ahead: LighterAhead, _ made: DulcetPlaybackPlan, for track: DulcetTrack,
        directive: ApplePlaybackStartDirectiveDto, shouldAutoPlay: Bool) {
        lighterAhead = nil
        ahead.read.attempt = directive.attemptId
        currentRead = ahead.read
        cachedFormat = nil
        currentResource = ahead.resource
        ahead.resource?.promoteFromPrefetch()
        ahead.resource?.setPlaybackPaused(!shouldAutoPlay)
        currentRemoteAttemptID = directive.attemptId
        currentPlanIsTranscoded = true
        atmosAttempt = nil
        atmosHeldCache = nil
        pendingStarts[directive.attemptId] = PendingStart(resumePositionMilliseconds: startPosition(directive))
        if !shouldAutoPlay { restoredPausedSessions.insert(directive.playbackSessionId) }
        publishPreparing()
        let plan = DulcetPlaybackPlan(playbackSessionID: made.playbackSessionID, attemptID: .init(directive.attemptId),
            deliveryProtocol: made.deliveryProtocol, expectedContainer: made.expectedContainer,
            resource: made.resource, metadata: made.metadata)
        execute(.stop(commandID: commandID("replace"))) { [weak self] _ in
            guard let self, hasIdentityAuthority, isCurrentStart(directive.attemptId) else { return }
            prepare(plan, for: track)
        }
    }

    private func presentPausedSelection(_ track: DulcetTrack?, directive: ApplePlaybackStartDirectiveDto) -> Bool {
#if os(iOS) || os(macOS)
        guard let snapshot = queueClient.snapshot().snapshot, let session = snapshot.currentSession,
              session.attemptId == directive.attemptId else { return false }
        let attemptID = DulcetPlaybackAttemptID(directive.attemptId)
        guard let track else { return engine.presentPausedSelection(nil, attemptID: attemptID) }
        return engine.presentPausedSelection(systemSelection(track, snapshot: snapshot, session: session,
            position: directive.resumePositionMilliseconds), attemptID: attemptID)
#else
        return false
#endif
    }

    /// The coming song on the Lock Screen and in the car while nothing of it is here yet.
    private func presentWaitingSelection(_ track: DulcetTrack?, directive: ApplePlaybackStartDirectiveDto, isRetry: Bool) {
#if os(iOS) || os(macOS)
        guard let snapshot = queueClient.snapshot().snapshot, let session = snapshot.currentSession,
              session.attemptId == directive.attemptId else { return engine.withdrawPausedSelection(for: nil) }
        let attempt = directive.attemptId
        let refused: @Sendable () -> Void = { [weak self] in
            Task { @MainActor [weak self] in
                guard let self, isCurrentStart(attempt), routePlaybackWanted else { return }
                send(.pause)
            }
        }
        engine.presentWaitingSelection(systemSelection(track, snapshot: snapshot, session: session,
            position: directive.resumePositionMilliseconds), attemptID: .init(attempt), silencing: listenLink == nil,
            onActivationRefused: isRetry ? refused : nil)
#else
        engine.withdrawPausedSelection(for: nil)
#endif
    }

    /// A recovery can wait at the start of the song or at the last position it reached.
    private func presentWaitingEntry() {
#if os(iOS) || os(macOS)
        guard routePlaybackWanted, routeRecoveryTask != nil,
              let snapshot = queueClient.snapshot().snapshot, let session = snapshot.currentSession,
              let track = catalog[DulcetProviderItemID(providerInstanceID: session.providerInstanceId, rawID: session.rawId)]
        else { return }
        engine.presentWaitingSelection(systemSelection(track, snapshot: snapshot, session: session,
            position: presentedElapsed(session).playbackMilliseconds), attemptID: .init(session.attemptId),
            silencing: listenLink == nil, onActivationRefused: nil)
#endif
    }

    private func systemSelection(_ track: DulcetTrack?, snapshot: ApplePlaybackQueueSnapshotDto,
        session: ApplePlaybackCoreSessionDto, position: Int64) -> DulcetSystemNowPlayingState {
        DulcetSystemNowPlayingState(
            sessionID: .init(session.playbackSessionId),
            metadata: .init(title: track?.title ?? "", artist: track?.artistNames.joined(separator: ", "), albumTitle: track?.albumTitle),
            duration: track?.duration?.playbackTimeInterval,
            position: Double(max(0, position)) / 1_000,
            rate: 0,
            isPlaying: false,
            seekability: .unknown,
            remoteCapabilities: snapshot.awaitingAutoplay ? .init() : remoteCapabilities(snapshot, session: session),
            artworkImageData: track?.artwork.remoteReference.flatMap { firstPaintArtwork(for: $0) }
        )
    }

    private func prepare(_ plan: DulcetPlaybackPlan, for track: DulcetTrack) {
        Self.startLog.notice("start stage prepare")
        let plan = configuredPlan(plan, for: track, isAtmos: atmosAttempt?.attemptID == plan.attemptID.rawValue)
        pendingStarts[plan.attemptID.rawValue]?.isInEngine = true
        execute(.prepare(commandID: commandID("prepare"), plan: plan)) { [weak self] outcome in
            guard case .accepted = outcome else {
                self?.pendingStarts[plan.attemptID.rawValue] = nil
                self?.artworkFetchGate?.end(id: plan.attemptID.rawValue)
                return
            }
        }
        startArtwork(for: track, plan: plan)
    }

    /// The stop and the prepare of a playing skip as one engine step. Being one step, no later
    /// start can come between them, which a separate stop's completion has to check for.
    private func handOver(_ plan: DulcetPlaybackPlan, for track: DulcetTrack) {
        Self.startLog.notice("start stage handover")
        let plan = configuredPlan(plan, for: track, isAtmos: atmosAttempt?.attemptID == plan.attemptID.rawValue)
        pendingStarts[plan.attemptID.rawValue]?.engineAutoplays = true
        pendingStarts[plan.attemptID.rawValue]?.isInEngine = true
        execute(.handOver(commandID: commandID("skip"), plan: plan, playing: true)) { [weak self] outcome in
            guard case .accepted = outcome else {
                self?.pendingStarts[plan.attemptID.rawValue] = nil
                self?.artworkFetchGate?.end(id: plan.attemptID.rawValue)
                return
            }
        }
        startArtwork(for: track, plan: plan)
    }

    private func execute(
        _ command: DulcetPlaybackCommand,
        completion: (@MainActor (DulcetPlaybackCommandOutcome) -> Void)? = nil
    ) {
        let generation = mediaBindingGeneration
        engine.execute(command) { [weak self] outcome in
            guard let completion else { return }
            Task { @MainActor [weak self] in
                guard let self, generation == mediaBindingGeneration else { return }
                completion(outcome)
            }
        }
    }

    // MARK: DJ mode

    /// What the mixer behind the server has for the songs that come.
    private struct DJRow {
        /// What it was asked for. Another order, another dial or another song is another row.
        struct Question: Equatable {
            var session: String
            var songs: [String]
            var keep, show: Int
            /// The file the first song plays from, if it came in through a change.
            var mix: String?
        }
        var question: Question?
        /// The first place in the playing song at which a change may begin, in milliseconds.
        var from: Int64 = 0
        var gain = 0.0
        var changes: [DjChange] = []
        var isMixerThere = false
        var operation: (any ApplePlaybackWireOperation)?
        /// Tells a late answer from the one waited for.
        var asked = 0
        var nextAsk: ContinuousClock.Instant?
        /// Until then an answer may well come, and the next song is not prepared for nothing.
        var waitsUntil: ContinuousClock.Instant?
        /// The next song isn't prepared yet, because its change is being made.
        var holdsPreload = false
        /// The listen whose change is being heard.
        var changing: String?
    }
    private var djRow = DJRow()
    /// The change that the playing song came in with, as long as its file plays.
    private var currentMix: (sessionID: String, change: DjChange)?

    /// As many songs as are made ahead.
    private static let djSongs = 5
    /// With less of a song left than this, the next one is prepared as it is, whatever may still come.
    private static let djPatience: Int64 = 25_000
    /// A file needs this long to be there and ready.
    private static let djLead: Int64 = 8_000

    private var dj: DulcetDJ { listeningSettings?.listeningPreference.dj ?? DulcetDJ() }
    /// Listening together, every device would need the same file in the same moment. A limit for streaming holds for a
    /// mixed file too, which is never a small one.
    private var canDJ: Bool {
        listenLink == nil && networkAvailable && serverAvailable && wireClient != nil && !DulcetLowDataMode.isOn &&
            (nextStreamingQuality == .original || nextStreamingQuality == .automatic && !isLinkTooSlowForDJ)
    }
    private var isLinkTooSlowForDJ: Bool { (1..<Self.usualFLAC * 2).contains(recentSpeed(within: .seconds(300))) }

    /// Asks again what there is for the coming songs, if what was asked last is no longer it or is still being made.
    private func askDJ() {
        guard canDJ, let wireClient, let snapshot = queueClient.snapshot().snapshot,
              let session = snapshot.currentSession, djRow.changing != session.playbackSessionId else { return }
        let setting = dj
        var songs: [String] = []
        if setting.isOn, snapshot.repeatMode != DulcetRepeatMode.one.rawValue {
            let entries = presentedQueue(snapshot).all, index = Int(snapshot.currentIndex)
            if entries.indices.contains(index) {
                songs = entries[index...].prefix(Self.djSongs).prefix { $0.providerInstanceId == session.providerInstanceId }.map(\.rawId)
            }
            if songs.first != session.rawId || songs.count < 2 { songs = [] }
        }
        let came = currentMix?.sessionID == session.playbackSessionId ? currentMix?.change : nil
        let question = DJRow.Question(session: session.playbackSessionId, songs: songs, keep: setting.keep, show: setting.show, mix: came?.id)
        if question != djRow.question {
            let isSameSong = djRow.question?.session == question.session && djRow.question?.songs.prefix(2) == songs.prefix(2)
            djRow.question = question
            djRow.changes = []
            djRow.operation?.cancel()
            djRow.waitsUntil = routeRecoveryNow().advanced(by: .seconds(12))
            if !isSameSong {
                // The change into this song needs its time, and so does making the next one.
                djRow.from = max((came.map { $0.showsAt + $0.offset } ?? 0) + 12_000, session.positionMilliseconds + 20_000)
                djRow.gain = came?.gain ?? currentSoundCheck?.level.stereoGain.map { 20 * log10(Double(max($0, 0.001))) } ?? 0
            }
        } else if djRow.operation != nil { return
        } else if let at = djRow.nextAsk, routeRecoveryNow() < at { return }
        djRow.asked += 1
        djRow.nextAsk = nil
        let asked = djRow.asked
        djRow.operation = wireClient.startDjRow(rawIds: songs, keep: Int32(question.keep), show: Int32(question.show),
            fromMilliseconds: djRow.from, gain: djRow.gain, mix: question.mix) { [weak self] row in
            Task { @MainActor [weak self] in self?.receiveDJ(row, asked: asked) }
        }
    }

    private func receiveDJ(_ row: DjRow?, asked: Int) {
        guard djRow.asked == asked else { return }
        djRow.operation = nil
        let wait: Duration = row == nil ? .seconds(30) : row!.changes.contains(where: \.isComing) ? .milliseconds(3_500)
            : dj.isOn ? .seconds(60) : .seconds(300)
        djRow.nextAsk = routeRecoveryNow().advanced(by: wait)
        if let row {
            djRow.isMixerThere = row.isMixerThere
            djRow.changes = row.changes
        }
        orderForDJ()
        settleDJ()
        publishAfterDJ()
    }

    /// Only the marks in the queue can have changed: where nothing shows, nothing is published.
    private func publishAfterDJ() {
        guard currentPresentation.nowPlaying != nil, let snapshot = queueClient.snapshot().snapshot,
              currentPresentation.nowPlaying?.dj != djMarks(snapshot) else { return }
        publish(queueClient.snapshot())
    }

    private func djMarks(_ snapshot: ApplePlaybackQueueSnapshotDto) -> DulcetDJRow? {
        guard djRow.isMixerThere || dj.isOn, listenLink == nil, wireClient != nil else { return nil }
        guard dj.isOn, let question = djRow.question, question.session == snapshot.currentSession?.playbackSessionId else { return DulcetDJRow() }
        let entries = presentedQueue(snapshot).all, index = Int(snapshot.currentIndex)
        var marks = DulcetDJRow(isMaking: djRow.changes.contains(where: \.isComing))
        for (step, change) in djRow.changes.enumerated() where change.id != nil {
            let to = index + step + 1
            guard entries.indices.contains(to), entries[to].rawId == change.to, entries[to - 1].rawId == change.from else { break }
            // Too late for this one: the next song comes in as it is.
            if step == 0, djRow.changing == nil, preload?.mix == nil,
               change.exitAt < snapshot.currentSession?.positionMilliseconds ?? 0 { continue }
            marks.mixed[DulcetQueueEntryID(entries[to].queueEntryId)] = TimeInterval(change.showsAt) / 1_000
        }
        return marks
    }

    private enum DJTurn { case plain, wait, mix(DjChange) }

    /// How the song that follows is to come in, as far as that is known now.
    private func djTurn(into next: String, after session: ApplePlaybackCoreSessionDto) -> DJTurn {
        guard dj.isOn, canDJ, let question = djRow.question, question.session == session.playbackSessionId,
              question.songs.dropFirst().first == next else { return .plain }
        let mayWait = djRow.waitsUntil.map { routeRecoveryNow() < $0 } == true
            && session.durationMilliseconds - session.positionMilliseconds > Self.djPatience
        guard let change = djRow.changes.first else { return djRow.operation != nil && mayWait ? .wait : .plain }
        guard change.from == session.rawId, change.to == next else { return .plain }
        if change.id != nil {
            return change.exitAt > session.positionMilliseconds + Self.djLead && change.exitAt <= session.durationMilliseconds ? .mix(change) : .plain
        }
        return change.isComing && mayWait ? .wait : .plain
    }

    /// Something new about the change that comes next, or about how long there still is for it.
    private func settleDJ() {
        guard let snapshot = queueClient.snapshot().snapshot, let session = snapshot.currentSession,
              djRow.changing != session.playbackSessionId else { return }
        guard let next = preload else {
            guard djRow.holdsPreload else { return }
            if case .wait = djTurn(into: djRow.question?.songs.dropFirst().first ?? "", after: session) { return }
            djRow.holdsPreload = false
            requestPreloadIfNeeded()
            return
        }
        guard !next.endHeld else { return }
        if let mix = next.mix, session.positionMilliseconds > mix.exitAt + 700 {
            // It wasn't there in time. This song plays to its end, or to a later change.
            djRow.question = nil
            discardPreload(next, reason: "mix-missed")
            requestPreloadIfNeeded()
            return
        }
        switch djTurn(into: next.track.id.rawID, after: session) {
        case let .mix(change) where change.id != next.mix?.id:
            discardPreload(next, reason: "mix")
            requestPreloadIfNeeded()
        case .plain where next.mix != nil && !dj.isOn:
            discardPreload(next, reason: "mix-off")
            requestPreloadIfNeeded()
        default: break
        }
    }

    /// A file that begins with a change doesn't have all of its song, nor of the one before. What it hasn't got is
    /// played from the song's own file: the same listen, from where the listener wants to be.
    private func leaveMix(for position: Int64, session: ApplePlaybackCoreSessionDto) -> Bool {
        guard currentMix?.sessionID == session.playbackSessionId || djRow.changing == session.playbackSessionId else { return false }
        _ = record(.failedBeforeStart(attemptID: .init(session.attemptId), error: .transport), awaitingRouteRecovery: true)
        let transition = queueClient.retryCurrentWithoutMix(failedAttemptId: session.attemptId,
            resumePositionMilliseconds: max(0, position), shouldAutoPlay: routePlaybackWanted)
        guard transition.errorKind == nil, let directive = transition.startDirective else { publish(transition); return true }
        preloadLog.append("mix-left")
        // The core would go on from the last place that was heard.
        restoredStart = (directive.attemptId, max(0, position))
        execute(.stop(commandID: commandID("leave-mix")))
        start(directive, allowsUnavailableServerProbe: true,
              continuingAtBoundary: progressingSessions.contains(session.playbackSessionId))
        return true
    }

    private func forgetDJ() {
        djRow.operation?.cancel()
        djRow = DJRow()
        djOrder.operation?.cancel()
        djOrder = DJOrder()
        currentMix = nil
    }

    // MARK: The DJ's order

    /// A shuffle has no order anybody asked for, so the DJ picks one: the same songs, each after one it goes well with.
    private struct DJOrder {
        var isWanted = false
        /// So many of the coming songs stay where they are, because what joins them is made already.
        var keeps = 0
        var operation: (any ApplePlaybackWireOperation)?
        /// Tells a late answer from the one waited for.
        var asked = 0
    }
    private var djOrder = DJOrder()
    /// Songs put into this queue by hand. They play where the listener put them.
    private var queuedByHand: Set<String> = []
    private var wasDJ: Bool?
    /// As many songs as are put in order at once. What lies behind them is hours away.
    private static let djOrderedSongs = 256

    private func setShuffle(_ enabled: Bool) {
        if applyEdit(queueClient.setShuffle(enabled: enabled)), enabled { wantDJOrder() }
    }

    private func wantDJOrder(keeping: Int = 0) {
        djOrder.asked += 1
        djOrder.operation?.cancel()
        djOrder.operation = nil
        djOrder.isWanted = queueClient.snapshot().snapshot?.shuffleEnabled == true
        djOrder.keeps = keeping
        orderForDJ()
    }

    private func orderForDJ() {
        guard djOrder.isWanted, dj.isOn, djRow.isMixerThere, canDJ, let wireClient, let snapshot = queueClient.snapshot().snapshot,
              snapshot.shuffleEnabled, let session = snapshot.currentSession, djRow.changing != session.playbackSessionId else { return }
        // The next song is about to come in. It does, and the order begins behind it.
        let leaves = djRow.changes.first.flatMap { $0.id == nil ? nil : $0.exitAt } ?? session.durationMilliseconds
        guard leaves <= 0 || leaves - session.positionMilliseconds > 15_000 else { return }
        djOrder.isWanted = false
        let index = Int(snapshot.currentIndex)
        guard snapshot.entries.indices.contains(index) else { return }
        let coming = snapshot.entries[(index + 1)...]
        let staying = max(djOrder.keeps, coming.prefix { queuedByHand.contains($0.queueEntryId) }.count)
        let open = Array(coming.dropFirst(staying).prefix(Self.djOrderedSongs)
            .prefix { $0.providerInstanceId == session.providerInstanceId && !queuedByHand.contains($0.queueEntryId) })
        guard open.count > 1 else { return }
        let first = staying == 0 ? snapshot.entries[index] : coming[coming.startIndex + staying - 1]
        djOrder.asked += 1
        let asked = djOrder.asked
        djOrder.operation = wireClient.startDjOrder(rawIds: [first.rawId] + open.map(\.rawId)) { [weak self] order in
            Task { @MainActor [weak self] in self?.receiveDJOrder(order, of: open, asked: asked) }
        }
    }

    private func receiveDJOrder(_ order: [String]?, of songs: [ApplePlaybackQueueEntryDto], asked: Int) {
        guard djOrder.asked == asked else { return }
        djOrder.operation = nil
        guard let order, dj.isOn, listenLink == nil, let snapshot = queueClient.snapshot().snapshot, snapshot.shuffleEnabled else { return }
        let coming = snapshot.entries.dropFirst(Int(snapshot.currentIndex) + 1).map(\.queueEntryId), ids = songs.map(\.queueEntryId)
        guard let start = coming.firstIndex(of: ids[0]), coming[start...].starts(with: ids) else {
            // The first of them plays already: the others are asked for anew. After any other edit the listener's order counts.
            if coming.starts(with: ids.dropFirst()) { wantDJOrder(keeping: djOrder.keeps) }
            return
        }
        var places = Dictionary(grouping: songs.reversed(), by: \.rawId).mapValues { $0.map(\.queueEntryId) }
        let wanted = order.dropFirst().compactMap { places[$0]?.popLast() }
        guard wanted.count == ids.count, wanted != ids else { return }
        applyEdit(queueClient.arrangeUpcoming(queueEntryIds: coming[..<start] + wanted))
    }

    func receiveEngineEvent(_ event: DulcetPlaybackEvent) {
        if let pendingSeek, pendingSeek.attemptID == event.attemptID.rawValue {
            switch event {
            case .failedBeforeStart, .failedAfterPartial,
                 .skipped, .endedNaturally, .engineTornDown, .attemptReplaced:
                self.pendingSeek = nil
            default: break
            }
        }
        switch event {
        case .failedBeforeStart, .failedAfterPartial: lastFailedAttemptID = event.attemptID.rawValue
        default: break
        }
        // Device events, not attempt events: they withdraw Play whichever attempt the engine
        // still names. After a recovery restart that failed before the engine prepared it, the
        // engine's item is the original failed attempt, and the guard below would drop it.
        if isSystemPause(event) {
            if withdrawPlayForSystemPause(event.attemptID) { return }
            // A failed attempt is over. The core would read an interruption as the attempt
            // being paused, taking it out of Failed so Try Again had nothing to retry.
            if event.attemptID.rawValue == lastFailedAttemptID { return }
        }
        if case let .entranceBegan(attemptID) = event {
            // The change is heard, and the song before it is still the one that plays.
            if preload?.attemptID == attemptID.rawValue { djRow.changing = queueClient.snapshot().snapshot?.currentSession?.playbackSessionId }
            return
        }
        if let preload, event.attemptID.rawValue == preload.attemptID,
           handlePreloadedAttemptEvent(event, preload: preload) {
            return
        }
        guard queueClient.snapshot().snapshot?.currentSession?.attemptId == event.attemptID.rawValue || {
            if case let .advancedToPreloaded(_, next) = event { return preload?.attemptID == next.rawValue }
            return false
        }() else {
            updateArtworkFetchGate(for: event, isCurrent: false)
            _ = record(event) // Core still receives stale observations; native intent/seek do not.
            return
        }
        if let read = currentRead, read.attempt == event.attemptID.rawValue,
           let session = queueClient.snapshot().snapshot?.currentSession {
            switch event {
            case .ready, .playbackProgressBegan:
                read.committed = true
                committedQuality = (session.playbackSessionId, read.quality)
            case let .failedBeforeStart(_, error), let .failedAfterPartial(_, _, error):
                if fallBackToOriginal(read.attempt, error: error.coreName) { return }
                if case .failedBeforeStart(_, .transport) = event { noteOpeningTransportFailure(read.attempt) }
            case .buffering:
                // Keep a prepared next song paused while this one runs dry; once buffering ends,
                // replace a partial one only if the quality rule now chooses a lighter version.
                if let next = preload, !next.endHeld, next.qualityRead != nil,
                   jumpWithoutMusic != read.attempt, !isWholePreload(next) {
                    self.preload?.recheckAfterBuffering = true
                }
            case .bufferingEnded:
                if let next = preload, next.recheckAfterBuffering {
                    self.preload?.recheckAfterBuffering = false
                    if !next.endHeld, !isWholePreload(next), let currentQuality = next.qualityRead?.quality {
                        let chosen = measuredQuality(next.track)
                        if Self.kbps(chosen) < Self.kbps(currentQuality) {
                            successorChoice = (session.playbackSessionId, next.track.id, chosen, true)
                            discardPreload(next, reason: "buffering")
                            requestPreloadIfNeeded()
                        }
                    }
                } else {
                    requestPreloadIfNeeded()
                }
            default: break
            }
        }
        if case .ready = event, atmosAttempt?.attemptID == event.attemptID.rawValue {
            atmosAttempt?.ready = true
        }
        if case .ready = event, atmosHeldCache?.attemptID == event.attemptID.rawValue { atmosHeldCache = nil }
        if let held = atmosHeldCache, case let .failedBeforeStart(attemptID, error) = event,
           attemptID.rawValue == held.attemptID {
            // The mix did not start and the device has the song: play the copy.
            if error == .transport || error == .tlsUntrusted { setServerAvailable(false) }
            fallBackToStereo(held.item, attemptID: event.attemptID, mixIsMissing: error == .server(code: 70))
            return
        }
        if let attempt = atmosAttempt,
           attempt.localMix?.retryStereo(event, attempt: attempt.attemptID, preloaded: false) == .restart {
            fallBackToStereo(attempt.item, attemptID: event.attemptID, mixIsMissing: false)
            return
        }
        if let item = DulcetAtmosFallback.itemFallingBack(event, atmosAttempt: atmosAttempt.map { ($0.attemptID, $0.item) }) {
            fallBackToStereo(item, attemptID: event.attemptID, mixIsMissing: true)
            return
        }
        updateArtworkFetchGate(for: event, isCurrent: true)
        if queueClient.snapshot().snapshot?.currentSession?.attemptId == event.attemptID.rawValue {
            switch event {
            case let .failedBeforeStart(_, error), let .failedAfterPartial(_, _, error):
                if error == .transport || error == .tlsUntrusted {
                    guard staysAfterServerLoss(event.attemptID.rawValue) else { return }
                }
            default: break
            }
        }
        if case .engineTornDown = event {
            abandonPreload(reason: "engine-torn-down")
        }
        if case .endedNaturally = event { listenLink?.songEnded() }
        var endedSession: ApplePlaybackCoreSessionDto?
        var holdingForPreload = false
        var continuingAtBoundary = false
        if case let .endedNaturally(attemptID, _) = event,
           let snapshot = queueClient.snapshot().snapshot, let session = snapshot.currentSession,
           session.attemptId == attemptID.rawValue {
            // A queue that reached its last song offline may never have asked. Only a request
            // outstanding before the end can start a song when the answer comes.
            if snapshot.autoplayActive, routePlaybackWanted, !networkAvailable || wireClient == nil,
               Int(snapshot.currentIndex) == snapshot.entries.count - 1, let request = queueClient.takeAutoplayRequest() {
                queueClient.releaseAutoplayRequest(key: request.key)
            }
            endedSession = session
            continuingAtBoundary = progressingSessions.contains(session.playbackSessionId)
            automaticRecoveryEpisodesByEntry[session.queueEntryId] = nil
            recoveryConfirmBaselineByEntry[session.queueEntryId] = nil
            let endedItem = DulcetProviderItemID(providerInstanceID: session.providerInstanceId, rawID: session.rawId)
            automaticPreloadFailuresByItem[endedItem] = nil
            retryLimitReachedForCurrentTrack = false
            if let preload {
                if preload.inEngine {
                    // The engine takes over with `AdvancedToPreloaded`. Between the two events the
                    // outgoing session reads Stopped, and presenting that would flash "Nothing is
                    // playing" between two tracks of one album.
                    holdingForPreload = true
                    if !preload.endHeld { preloadLog.append("end-held") }
                    self.preload?.endHeld = true
                } else {
                    // Registered but not yet in the engine: nothing will advance into it, so let the
                    // core start the next entry normally rather than wait for a boundary that is
                    // never coming.
                    discardPreload(preload, reason: "ended-before-delivery")
                }
            }
        }
        let recoveryError: DulcetPlaybackFailure?
        var failedAfterProgress = false
        switch event {
        case let .failedBeforeStart(_, error): recoveryError = error
        case let .failedAfterPartial(_, _, error): recoveryError = error; failedAfterProgress = true
        default: recoveryError = nil
        }
        let recovering = recoveryError.map {
            canRecoverRoute(attemptID: event.attemptID.rawValue, error: $0, afterProgress: failedAfterProgress)
        } == true
        if let recoveryError {
            if case let .unrecognizedServerError(code) = recoveryError {
                serverFailure = (event.attemptID.rawValue, code)
            }
            failedWhilePlaying = routePlaybackWanted ? event.attemptID.rawValue : nil
            Self.log.notice("engine failure kind=\(recoveryError.coreName, privacy: .public) recovering=\(recovering, privacy: .public) wanted=\(self.routePlaybackWanted, privacy: .public) afterProgress=\(failedAfterProgress, privacy: .public)")
        }
        let isLostOpening = (recoveryError == .transport || recoveryError == .tlsUntrusted) && !failedAfterProgress
        let transition = record(event, awaitingRouteRecovery: recovering || isLostOpening && keepsChosenSong(event.attemptID.rawValue))
        if let endedSession, let snapshot = transition.snapshot, snapshot.awaitingAutoplay,
           routePlaybackWanted, !autoplayAccessRefused {
            waitForAutoplay(after: endedSession, in: snapshot)
        }
        switch event {
        case let .playbackProgressBegan(attemptID, _, _):
            if startsAt?.attemptID == attemptID.rawValue { startsAt = nil }
        case let .seekCompleted(attemptID, _, position):
            if startsAt?.attemptID == attemptID.rawValue { startsAt = nil }
            if let jump = unreportedJump, jump.attemptID == attemptID.rawValue,
               abs(position.playbackMilliseconds - jump.target) < 500 { unreportedJump = nil }
        case let .seekFailed(attemptID, _, _):
            if unreportedJump?.attemptID == attemptID.rawValue { unreportedJump = nil }
        case let .positionChanged(attemptID, _, _):
            if unreportedJump?.attemptID != attemptID.rawValue { jumpWithoutMusic = nil }
        default: break
        }
        settleAtmosSwitchNext()
        if recovering, let recoveryError {
            if case let .failedAfterPartial(attemptID, position, _) = event {
                routeRecoveryFailedAtMilliseconds = absoluteMediaMilliseconds(position, attemptID: attemptID)
            }
            heldRouteFailureAttempt = event.attemptID.rawValue
            scheduleRouteRecovery(attemptID: event.attemptID.rawValue, error: recoveryError)
            presentWaitingEntry()
        } else if let recoveryError,
                  (recoveryError == .transport || recoveryError == .tlsUntrusted) {
            if hasExhaustedRecoveryEpisodesForCurrentEntry() {
                retryLimitReachedForCurrentTrack = true
            }
            routePlaybackWanted = false
            resetRouteRecoveryClock()
            askWhetherServerAnswers()
            engine.withdrawPausedSelection(for: event.attemptID)
        } else if recoveryError == .authentication {
            // The song itself was refused, so the plan came from before: one question says whether the sign-in still holds.
            onPlaybackGaveUpOnServer?()
        }
        switch event {
        case .paused:
            setPlaybackPaused(true)
            interruptMeasurements()
            routePlaybackWanted = false; routeRecoveryTask?.cancel(); routeRecoveryTask = nil
        case let .resumed(attemptID, _) where transition.snapshot?.currentSession?.attemptId == attemptID.rawValue:
            #if !os(macOS)
            guard listenLink != nil else { break }
            #endif
            setPlaybackPaused(false)
            routePlaybackWanted = true
        case .interruptionEnded(_, shouldResume: true):
            listenWaitsForPlay = false
            setPlaybackPaused(false)
            // The engine resumed by the system's hint, which it does only for a song that was
            // playing and only once the session is active again.
            routePlaybackWanted = true
        default: break
        }
        noteSkippedAfterFailure(transition)
        if case let .advancedToPreloaded(_, newAttemptID) = event,
           let currentPreload = preload,
           currentPreload.attemptID == newAttemptID.rawValue {
            adopt(currentPreload)
        }
        if case let .playbackProgressBegan(attemptID, _, mediaPosition) = event,
           let session = transition.snapshot?.currentSession,
           session.attemptId == attemptID.rawValue {
            // Resolution can merely construct a URL. Remote playback progress, unlike a local
            // retry or a stale/preloaded event, demonstrates a successful current wire attempt.
            if currentRemoteAttemptID == attemptID.rawValue, session.phase == Self.progressingPhase,
               networkAvailable, wireClient != nil {
                downloadController?.serverAnswered()
                if !serverAvailable { setServerAvailable(true) }
            }
            resetRouteRecovery()
            noteRecoveryProgress(attemptID: attemptID, mediaPosition: mediaPosition, entryID: session.queueEntryId, beganProgress: true)
            routePlaybackWanted = true
            progressingSessions.insert(session.playbackSessionId)
            restoredPausedSessions.remove(session.playbackSessionId)
        }
        if case let .positionChanged(attemptID, mediaPosition, _) = event,
           let session = transition.snapshot?.currentSession,
           session.attemptId == attemptID.rawValue {
            noteRecoveryProgress(attemptID: attemptID, mediaPosition: mediaPosition, entryID: session.queueEntryId, beganProgress: false)
            if dj.isOn {
                if let at = djRow.nextAsk, routeRecoveryNow() >= at { askDJ() }
                settleDJ()
                orderForDJ()
            }
            if deferredPreloadAttempt == attemptID.rawValue, routePlaybackWanted, !isTooEarlyToPreload(session) {
                requestPreloadIfNeeded()
            }
            if routePlaybackWanted, networkAvailable, serverAvailable,
               let retryAt = preloadLookupRetry?.at, routeRecoveryNow() >= retryAt {
                requestPreloadIfNeeded()
            }
            if preload == nil, routePlaybackWanted, networkAvailable, serverAvailable,
               let retryAt = preloadRetry?.at, routeRecoveryNow() >= retryAt {
                requestPreloadIfNeeded()
            }
        }
        if recovering && routePlaybackWanted { publishPreparing() }
        else if !(holdingForPreload && transition.startDirective == nil) {
            publish(transition)
        } else if let snapshot = transition.snapshot, let session = snapshot.currentSession {
            // Keep the gapless presentation while withdrawing actions on the ended attempt.
            emitPresentation(.init(status: currentPresentation.status,
                nowPlaying: currentPresentation.nowPlaying?.withPreviousAvailability(previousAction(for: session) != "none")))
            updateRemoteCapabilities(snapshot)
        }
        if case let .ready(attemptID, _, seekability) = event {
            completePendingStart(attemptID: attemptID, seekability: seekability)
        }
        if let directive = transition.startDirective {
            if endedSession != nil { takesAnySong = directive.playbackSessionId }
            start(directive, presentsPausedSelection: recoveryError != nil && !directive.shouldAutoPlay,
                continuingAtBoundary: continuingAtBoundary)
        } else if case let .playbackProgressBegan(attemptID, _, _) = event,
                  transition.snapshot?.currentSession?.attemptId == attemptID.rawValue {
            // Current playback is established before its successor may compete for the server
            // (spec §12.8: current playback > preload).
            askDJ()
            requestPreloadIfNeeded()
        }
        if case .buffering = event { goOnWithLighterAhead() }
    }

    // MARK: Listening session: AutoPlay, crossfade, sleep timer (spec §14.8, §12.8, §12.13)

    private static func queueItem(_ track: DulcetTrack) -> ApplePlaybackQueueItemDto {
        ApplePlaybackQueueItemDto(
            providerInstanceId: track.id.providerInstanceID,
            rawId: track.id.rawID,
            durationMilliseconds: track.duration?.playbackMilliseconds ?? -1,
            albumRawId: track.albumID?.rawID
        )
    }

    /// Hands the settings to the queue. AutoPlay switched off removes what it queued; the
    /// crossfade length applies from the next boundary.
    private func applyListeningPreference() {
        // Listening together, the queue is everyone's and every device changes songs at the same moment.
        let preference = listenLink == nil ? listeningSettings?.listeningPreference : nil
        if let preference {
            // Switched on now, not at the start of the app: a queue that comes back keeps the order it had.
            if preference.dj.isOn, wasDJ == false { wantDJOrder() }
            wasDJ = preference.dj.isOn
            askDJ()
            settleDJ()
            publishAfterDJ()
        }
        let autoplay = queueClient.setAutoplay(enabled: preference?.autoplayEnabled ?? false)
        let crossfade = queueClient.setCrossfadeSeconds(seconds: Int32(preference?.crossfadeSeconds ?? 0))
        if preference?.autoplayEnabled != true { cancelAutoplay(clearRetry: false) }
        if account != nil {
            // Keep the transition's directive and stop-point acknowledgement together.
            applyEdit(autoplay)
            applyEdit(crossfade)
        } else {
            handleDiscardedPreload(autoplay.discardedPreloadAttemptId)
            handleDiscardedPreload(crossfade.discardedPreloadAttemptId)
        }
    }

    private func waitForAutoplay(after session: ApplePlaybackCoreSessionDto, in snapshot: ApplePlaybackQueueSnapshotDto) {
        let track = catalog[DulcetProviderItemID(providerInstanceID: session.providerInstanceId, rawID: session.rawId)]
        engine.presentWaitingSelection(systemSelection(track, snapshot: snapshot, session: session,
            position: max(session.durationMilliseconds, session.positionMilliseconds)), attemptID: .init(session.attemptId),
            silencing: false, onActivationRefused: nil)
        let budget = Duration.milliseconds(routeRecoveryBudgetMilliseconds)
        autoplayWait = (session, Task { @MainActor [weak self] in
            try? await Task.sleep(for: budget)
            guard !Task.isCancelled else { return }
            self?.stopWaitingForAutoplay()
        })
    }

    private func endAutoplayWait(handingOver: Bool = false) {
        guard let wait = autoplayWait else { return }
        autoplayWait = nil
        wait.limit.cancel()
        if !handingOver { engine.withdrawPausedSelection(for: .init(wait.session.attemptId)) }
    }

    func stopWaitingForAutoplay() {
        guard autoplayWait != nil else { return }
        routePlaybackWanted = false
        cancelAutoplay(clearRetry: true)
        if let snapshot = queueClient.snapshot().snapshot { publishWithoutSession(snapshot) }
    }

    private func afterPublishing(_ snapshot: ApplePlaybackQueueSnapshotDto) {
        sendCrossfadeIfChanged(snapshot)
        listenLink?.queueChanged()
        // Give the queue one early retry at the boundary.
        if autoplayHadSession, snapshot.currentSession == nil, let deadline = autoplaySuppressedUntil {
            autoplayFailures = min(autoplayFailures, 1)
            let early = clock.now.advanced(by: .seconds(3))
            if deadline > early { scheduleAutoplayRetry(until: early) }
        }
        autoplayHadSession = snapshot.currentSession != nil
        serviceAutoplay()
        // An advance into the preload, a queue edit or a cleared cache moves the neighbours.
        prefetchNeighbourArtwork(snapshot)
    }

    /// Tells the engine how long the current item's end overlaps the next one. Zero -- the same
    /// album, a short track, a stop point, crossfade off -- is gapless, and is sent only to undo
    /// an overlap already sent for this attempt.
    private func sendCrossfadeIfChanged(_ snapshot: ApplePlaybackQueueSnapshotDto) {
        // A sleep stop publishes the new selection before the engine has installed its item.
        guard let session = snapshot.currentSession, session.phase != "Created" else { return }
        let milliseconds = snapshot.crossfadeIntoNextMilliseconds
        let previous = sentCrossfade
        if previous?.attemptID == session.attemptId, previous?.milliseconds == milliseconds { return }
        sentCrossfade = (session.attemptId, milliseconds)
        let undoes = previous?.attemptID == session.attemptId && (previous?.milliseconds ?? 0) > 0
        guard milliseconds > 0 || undoes else { return }
        execute(.setCrossfade(
            commandID: commandID("crossfade"),
            attemptID: DulcetPlaybackAttemptID(session.attemptId),
            duration: TimeInterval(milliseconds) / 1_000
        ))
    }

    /// Answers the queue's AutoPlay request, if it has one: similar music from the person's own
    /// server, never anywhere else. Where the server can't be asked, songs on this device carry on;
    /// with none here, the request waits.
    private func serviceAutoplay() {
        if answerAutoplayFromDevice() { return }
        guard !autoplayAccessRefused, autoplayToken == nil, routePlaybackWanted,
              networkAvailable, wireClient != nil, let account,
              autoplaySuppressedUntil.map({ clock.now >= $0 }) != false,
              let request = queueClient.takeAutoplayRequest() else { return }
        guard serverAvailable else {
            // Leave the tail outstanding across a natural end. Background reconnects run out
            // after a few attempts, even when the network path never changes.
            queueClient.releaseAutoplayRequest(key: request.key)
            scheduleAutoplayRetry(until: clock.now.advanced(by: .seconds(15)))
            onAutoplayTransportRecovery?()
            return
        }
        let key = request.key
        let token = UUID()
        autoplayToken = token
        autoplayKey = key
        let identityAccess = accountIdentityAccess
        let generation = mediaBindingGeneration
        let completion: (AutoplayAnswer) -> Void = { [weak self] outcome in
            if Thread.isMainThread {
                MainActor.assumeIsolated {
                    guard let self, !self.identityRejected, identityAccess?.authorized != false, generation == self.mediaBindingGeneration else { return }
                    self.receiveAutoplay(key: key, token: token, outcome)
                }
            } else {
                DispatchQueue.main.async {
                    guard let self, !self.identityRejected, identityAccess?.authorized != false, generation == self.mediaBindingGeneration else { return }
                    self.receiveAutoplay(key: key, token: token, outcome)
                }
            }
        }
        let browseRequest = AppleLibraryBrowseRequest(
            providerInstanceId: account.providerInstanceId,
            normalizedBaseUrl: account.normalizedBaseUrl,
            username: account.username,
            password: account.password,
            allowLocalHttp: account.allowLocalHttp
        )
        let operation: any AppleLibraryBrowseOperation
        if let startAutoplayCandidates {
            operation = startAutoplayCandidates(browseRequest, request.seedRawId,
                request.excludedRawIds, request.count, completion)
        } else if let station = request.station {
            // A station's next page, from its place in its order (§29.4).
            let lastArtist = catalog[DulcetProviderItemID(providerInstanceID: account.providerInstanceId,
                                                          rawID: request.seedRawId)]?.credits.first?.name
            operation = autoplayClient.startStationSongs(request: browseRequest, station: station,
                heardRawIds: request.excludedRawIds, count: request.count, afterArtist: lastArtist) { outcome in
                completion(AutoplayAnswer(tracks: outcome.tracks?.map { DulcetCoreLibraryTrackCopy.track($0) },
                    errorKind: outcome.error?.kind, retryAfterMilliseconds: outcome.retryAfterMilliseconds?.int64Value,
                    station: (Int(outcome.returned), outcome.session)))
            }
        } else {
            operation = autoplayClient.startCandidates(request: browseRequest,
                seedRawId: request.seedRawId, excludedRawIds: request.excludedRawIds, count: request.count) { outcome in
                completion(AutoplayAnswer(tracks: outcome.tracks?.map { DulcetCoreLibraryTrackCopy.track($0) },
                    errorKind: outcome.error?.kind, retryAfterMilliseconds: outcome.retryAfterMilliseconds?.int64Value))
            }
        }
        // A synchronous completion may already have finished or started another operation.
        if autoplayToken == token { autoplayOperation = operation }
    }

    /// The server just stopped answering: a request still out to it would only run into its timeout.
    private func askDeviceForAutoplay() {
        cancelAutoplay(clearRetry: false)
        serviceAutoplay()
    }

    /// The core answers only while the queue plays from this device alone. A song that is playing
    /// is the one time it matters: a queue restored paused, or a sign-in under way, waits.
    private func answerAutoplayFromDevice() -> Bool {
        let signingIn = networkAvailable && connectionPending && waitsForAnotherSignIn == nil
        guard routePlaybackWanted, !signingIn else { return false }
        return addAutoplayFromDevice(serverDidNotAnswer: false)
    }

    private func addAutoplayFromDevice(serverDidNotAnswer: Bool) -> Bool {
        guard hasIdentityAuthority, autoplayToken == nil, let account,
              let transition = queueClient.answerAutoplayFromDevice(serverDidNotAnswer: serverDidNotAnswer) else { return false }
        nameQueueFromDevice(account)
        return applyEdit(transition)
    }

    private func nameQueueFromDevice(_ account: PlaybackEndpointAccount) {
        let tracks = queueClient.cachedQueueTracks(account: account)
            .compactMap { DulcetReaderItem(core: $0)?.playableTrack }
        catalog.merge(Dictionary(tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest }),
                      uniquingKeysWith: { _, fresh in fresh })
    }

    private func scheduleAutoplayRetry(until earliest: ContinuousClock.Instant) {
        let deadline = max(earliest, autoplayRetryAfter ?? earliest)
        autoplaySuppressedUntil = deadline
        autoplayRetry?.cancel()
        autoplayRetry = Task { @MainActor [weak self] in
            do { try await ContinuousClock().sleep(until: deadline) } catch { return }
            guard let self, !Task.isCancelled else { return }
            self.autoplayRetry = nil
            self.serviceAutoplay()
        }
    }

    private func resetAutoplayBackoff() {
        autoplayFailures = 0
        if let deadline = autoplayRetryAfter, deadline > clock.now {
            scheduleAutoplayRetry(until: deadline)
            return
        }
        autoplayRetryAfter = nil
        autoplayRetry?.cancel()
        autoplayRetry = nil
        autoplaySuppressedUntil = nil
    }

    private func cancelAutoplay(clearRetry: Bool) {
        let operation = autoplayOperation
        let key = autoplayKey
        autoplayToken = nil
        autoplayKey = nil
        autoplayOperation = nil
        if clearRetry { endAutoplayWait() }
        if let key { queueClient.releaseAutoplayRequest(key: key) }
        operation?.cancel()
        if clearRetry {
            autoplayRetryAfter = nil
            resetAutoplayBackoff()
        }
    }

    private func receiveAutoplay(key: String, token: UUID, _ outcome: AutoplayAnswer) {
        guard hasIdentityAuthority, autoplayToken == token, autoplayKey == key else { return }
        autoplayToken = nil
        autoplayKey = nil
        autoplayOperation = nil
        guard routePlaybackWanted || queueClient.snapshot().snapshot?.currentSession != nil else {
            queueClient.releaseAutoplayRequest(key: key)
            return
        }
        if let errorKind = outcome.errorKind {
            autoplayLog.append("failed")
            queueClient.releaseAutoplayRequest(key: key)
            if errorKind == "forbidden" {
                autoplayAccessRefused = true
                stopWaitingForAutoplay()
                return
            }
            if errorKind == "authentication" {
                stopWaitingForAutoplay()
                wireAccessEnabled = false
                serverAvailable = false
                _ = configureOfflineDelivery()
                refreshQueueAvailability()
                authenticationFailureHandler?()
                return
            }
            // The player learns that a server is away only from what fails, and this did.
            if ["timeout", "unreachable", "server"].contains(errorKind), outcome.retryAfterMilliseconds == nil,
               addAutoplayFromDevice(serverDidNotAnswer: true) { return }
            // A transient failure leaves the request unanswered. Wait on the monotonic clock;
            // regular playback publications and credential refresh cannot bypass this deadline.
            autoplayFailures = queueClient.snapshot().snapshot?.currentSession == nil ? 1 : autoplayFailures + 1
            let backoff = min(Int64(60_000), Int64(5_000) << min(autoplayFailures - 1, 4))
            let now = clock.now
            autoplayRetryAfter = outcome.retryAfterMilliseconds.map { now.advanced(by: .milliseconds($0)) }
            scheduleAutoplayRetry(until: now.advanced(by: .milliseconds(backoff)))
            return
        }
        resetAutoplayBackoff()
        let tracks = outcome.tracks ?? []
        autoplayLog.append(outcome.tracks == nil ? "failed" : "answered:\(tracks.count)")
        catalog.merge(
            Dictionary(tracks.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest }),
            uniquingKeysWith: { current, _ in current }
        )
        // An answer to a request the queue has moved past (AutoPlay switched off and on, the
        // queue replaced) is ignored by the core; this republishes either way.
        // The queue keeps the metadata of the rows it takes, so a relaunch names every one of
        // them from this device, online or offline.
        if let station = outcome.station {
            applyEdit(queueClient.appendStationPage(key: key, items: tracks.map(Self.queueItem),
                                                    returned: Int32(clamping: station.returned), session: station.session,
                                                    account: account, tracks: Self.remembered(tracks)))
            return
        }
        applyEdit(queueClient.appendAutoplay(key: key, items: tracks.map(Self.queueItem), account: account,
                                             tracks: Self.remembered(tracks)))
    }

    /// What this device remembers of a station's songs. One from a streaming service is not part of
    /// the library, so a relaunch asks the server for it again.
    private static func remembered(_ tracks: [DulcetTrack]) -> [ApplePlaybackAutoplayTrackDto] {
        tracks.filter { $0.streamed == nil }.map(autoplayTrack)
    }

    private static func autoplayTrack(_ track: DulcetTrack) -> ApplePlaybackAutoplayTrackDto {
        ApplePlaybackAutoplayTrackDto(
            rawId: track.id.rawID,
            title: track.title,
            credits: track.credits.map { credit in
                ApplePlaybackQueueCreditDto(role: credit.role == .albumArtist ? "AlbumArtist" : "Artist",
                                            name: credit.name, artistRawId: credit.id?.rawID)
            },
            albumTitle: track.albumTitle,
            albumRawId: track.albumID?.rawID,
            discNumber: Int32(clamping: track.discNumber ?? -1),
            trackNumber: Int32(clamping: track.trackNumber ?? -1),
            durationMilliseconds: track.duration?.playbackMilliseconds ?? -1,
            sourceContainer: track.sourceContainer?.coreContainer.name,
            artworkKey: track.artwork.remoteReference?.artworkKey,
            atmos: track.hasAtmosMix,
            trackGainDb: track.trackGainDb.map { KotlinDouble(value: $0) },
            trackPeak: track.trackPeak.map { KotlinDouble(value: $0) }
        )
    }

    private var sleepTimerState: DulcetSleepTimerState? {
        sleepChoice.map { DulcetSleepTimerState(choice: $0, endsAt: sleepEndsAt) }
    }

    func setSleepTimer(_ choice: DulcetSleepTimerChoice?) {
        guard account != nil else { return }
        let hadStopPoint = sleepChoice == .endOfTrack || sleepChoice == .endOfQueue
        cancelSleepTimer()
        sleepChoice = choice
        switch choice {
        case .endOfTrack, .endOfQueue:
            applyEdit(queueClient.setStopPoint(stopPoint: choice?.rawValue))
        case let timed?:
            if hadStopPoint { _ = queueClient.setStopPoint(stopPoint: nil) }
            let length = Int64(timed.minutes ?? 0) * sleepTimerTiming.minute
            sleepCountdown = SleepTimerCountdown(fadeMilliseconds: sleepTimerTiming.fade)
            sleepCountdown.start(lengthMilliseconds: length, nowMilliseconds: monotonicMilliseconds())
            sleepEndsAt = Date().addingTimeInterval(TimeInterval(length) / 1_000)
            startSleepTicker()
            applyEdit(queueClient.snapshot())
        case nil:
            applyEdit(hadStopPoint ? queueClient.setStopPoint(stopPoint: nil) : queueClient.snapshot())
        }
    }

    /// Forgets the timer and puts the engine's level back. The queue's stop point is the
    /// caller's to clear.
    private func cancelSleepTimer() {
        sleepTicker?.cancel()
        sleepTicker = nil
        sleepCountdown.cancel()
        sleepChoice = nil
        sleepEndsAt = nil
        restoreSleepGain()
    }

    private func restoreSleepGain() {
        guard sleepGain != 1 else { return }
        sleepGain = 1
        applyGain("sleep-restore")
    }

    func setOutputGain(_ gain: Double) {
        outputGain = min(1, max(0, gain))
        applyGain("output-gain")
    }

    private func applyGain(_ reason: String) {
        execute(.setVolume(commandID: commandID(reason), volume: outputGain * sleepGain))
    }

    private func monotonicMilliseconds() -> Int64 {
        let elapsed = sleepEpoch.duration(to: clock.now)
        return elapsed.components.seconds * 1_000 + elapsed.components.attoseconds / 1_000_000_000_000_000
    }

    private func startSleepTicker() {
        sleepTicker = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                guard let wait = self?.sleepTick() else { return }
                try? await Task.sleep(for: wait)
            }
        }
    }

    /// One reading of the countdown: the fade's gain, or the pause at the deadline. Returns how
    /// long to wait before the next reading, or nil once the timer is over.
    private func sleepTick() -> Duration? {
        let now = monotonicMilliseconds()
        if sleepCountdown.expire(nowMilliseconds: now) {
            sleepTicker = nil
            sleepChoice = nil
            sleepEndsAt = nil
            send(.pause)
            restoreSleepGain()
            applyEdit(queueClient.snapshot())
            return nil
        }
        guard sleepCountdown.isRunning else { return nil }
        let gain = sleepCountdown.gain(nowMilliseconds: now)
        if abs(gain - sleepGain) >= 0.01 {
            sleepGain = min(max(gain, 0), 1)
            applyGain("sleep-fade")
        }
        let remaining = sleepCountdown.remainingMilliseconds(nowMilliseconds: now)?.int64Value ?? 0
        let untilFade = remaining - sleepTimerTiming.fade
        return untilFade > 0 ? .milliseconds(min(untilFade, 30_000)) : .milliseconds(200)
    }

    /// Every AutoPlay answer, in order, for tests and diagnostics. Content-free.
    private(set) var autoplayLog: [String] = []

    // MARK: Gapless preload (spec §12.8)

    /// Events for the preloaded attempt. A failure there must not reach the current session: the
    /// preload is dropped and the boundary falls back to a normal start. Returns whether the
    /// event was fully handled.
    private func handlePreloadedAttemptEvent(
        _ event: DulcetPlaybackEvent,
        preload: DulcetPreloadInFlight
    ) -> Bool {
        if case .ready = event {
            automaticPreloadFailuresByItem[preload.track.id] = nil
            preloadRetry?.at = nil
            if self.preload?.attemptID == preload.attemptID { self.preload?.ready = true }
            return false
        }
        if preload.localMix?.retryStereo(event, attempt: preload.attemptID, preloaded: true) == .rebuild {
            stereoOnceItems.insert(preload.track.id)
            discardPreload(preload, reason: "local-atmos-stereo")
            if !preload.endHeld { requestPreloadIfNeeded() }
            return true
        }
        if case let .failedBeforeStart(_, error) = event, preload.corePlan?.isAtmos == true,
           error == .server(code: 70) || preload.heldCache {
            // No mix after all, or the mix failed while the device has the song: decide this
            // preload again now, in stereo, charging the song nothing (§29.4).
            // A preload is a guess about the next song: its failure says nothing about the server
            // for the rest of the queue, so availability is left to real starts and reachability.
            if error == .server(code: 70) { missingMixItems.insert(preload.track.id) }
            else { stereoOnceItems.insert(preload.track.id) }
            discardPreload(preload, reason: "atmos-stereo")
            if !preload.endHeld { requestPreloadIfNeeded() }
            return true
        }
        let failure: DulcetPlaybackFailure?
        let countsAgainstPreloadCap: Bool
        var serverAway = false
        switch event {
        case let .failedBeforeStart(_, error), let .failedAfterPartial(_, _, error):
            failure = error
            serverAway = Self.isServerAway(error)
            if case .serverBusy = error {
                countsAgainstPreloadCap = false
            } else {
                countsAgainstPreloadCap = !serverAway
            }
        case .sourceRefreshRequired:
            failure = .transport
            countsAgainstPreloadCap = false
        default:
            failure = nil
            countsAgainstPreloadCap = false
        }
        guard let failure else { return false }
        if countsAgainstPreloadCap {
            automaticPreloadFailuresByItem[preload.track.id, default: 0] += 1
        }
        if case let .serverBusy(retryAfter) = failure {
            if let corePlan = preload.corePlan {
                wireClient?.observePreloadFailure(plan: corePlan, errorKind: "serverBusy")
            }
            // At least the server's own recovery time; five seconds when it named none, which is
            // what the reference server sends (docs/TRAPS.md trap 24).
            let wait = max(retryAfter ?? Self.defaultBusyBackoff, Self.minimumBusyBackoff)
            preloadSuppressedUntil = routeRecoveryNow().advanced(by: .milliseconds(Int64(wait * 1_000)))
            preloadLog.append("busy")
        }
        discardPreload(preload, reason: "failed")
        if serverAway, !preload.endHeld { retryPreloadSoon(preload.track.id) }
        return true
    }

    /// No answer, or a server that couldn't give one just now: says nothing about the song.
    private static func isServerAway(_ error: DulcetPlaybackFailure) -> Bool {
        if case let .unrecognizedServerError(code) = error { return code >= 500 }
        return error == .transport
    }

    /// Prepares the next song again while the one before it still plays, after 2, 4, 8 ... 30 s.
    private func retryPreloadSoon(_ itemID: DulcetProviderItemID) {
        let failures = preloadRetry?.itemID == itemID ? (preloadRetry?.failures ?? 0) + 1 : 1
        preloadRetry = (itemID, failures, routeRecoveryNow().advanced(by: .seconds(min(30, 1 << min(failures, 5)))))
    }

    /// The one that plays has enough in hand for the next one to begin: the engine makes that one wait as soon as it hasn't.
    private func isTooEarlyToPreload(_ session: ApplePlaybackCoreSessionDto) -> Bool {
        session.durationMilliseconds - session.positionMilliseconds > Self.preloadWindowMilliseconds && engine.linkRoom != .all
            && engine.loadedUntil - Double(session.positionMilliseconds) / 1_000 < DulcetAVPlayerEngine.plentyInHand
    }

    private func requestPreloadIfNeeded() {
        guard preload == nil, account != nil else { return }
        if let until = preloadSuppressedUntil, routeRecoveryNow() < until { return }
        guard let snapshot = queueClient.snapshot().snapshot,
              let session = snapshot.currentSession, djRow.changing != session.playbackSessionId,
              progressingSessions.contains(session.playbackSessionId) else { return }
        // Two unconstrained decoders can split a single connection evenly despite
        // URLSession priority. Require room for both with overhead, or give the current
        // item a head start until it has plenty, or the final 18 s (12 s fade + 6 s to open).
        // Check the controller clock again after a seek, never start a wall timer.
        if let read = currentRead, read.attempt == session.attemptId,
           nextStreamingQuality == .automatic, isTooEarlyToPreload(session),
           let rate = read.quality == .original ? sourceRates[read.track.id] : Self.kbps(read.quality),
           Int64(recentSpeed()) < 3 * Int64(rate) {
            deferredPreloadAttempt = session.attemptId
            return
        }
        deferredPreloadAttempt = nil
        let transition = queueClient.preloadNextForSession(playbackSessionId: session.playbackSessionId)
        guard transition.errorKind == nil else { return }
        handleDiscardedPreload(transition.discardedPreloadAttemptId)
        guard let directive = transition.preloadDirective else {
            preloadLookupRetry = nil
            preloadRetry = nil
            return
        }
        let trackID = DulcetProviderItemID(providerInstanceID: directive.providerInstanceId, rawID: directive.rawId)
        askDJ()
        var mix: DjChange?
        switch djTurn(into: directive.rawId, after: session) {
        case .plain: break
        case let .mix(change): mix = change
        case .wait:
            djRow.holdsPreload = true
            _ = queueClient.discardPreload(attemptId: directive.attemptId)
            return
        }
        djRow.holdsPreload = false
        if preloadLookupRetry?.trackID != trackID { preloadLookupRetry = nil }
        guard let track = catalog[trackID] else {
            // Do this while the current item holds the audio assertion. Leaving the core
            // preload registered without an engine item would hold an end we cannot hand over.
            _ = queueClient.discardPreload(attemptId: directive.attemptId)
            guard networkAvailable, serverAvailable else {
                preloadLookupRetry = (trackID, routeRecoveryNow())
                return
            }
            guard wireClient != nil, preloadingTrackLookup?.trackID != trackID else { return }
            // A song that starts sounding has the fill ask for the rows after it first.
            if queueMetadataFillLookups.values.contains(where: { $0.trackID == trackID }) {
                preloadLookupRetry = nil
                preloadAwaitsFill = true
                return
            }
            let isRetry = preloadLookupRetry?.trackID == trackID
            if !isRetry, queueMetadataFillAttempted.contains(trackID) {
                // The fill was just told nothing: ask once more in a while, not at once.
                preloadLookupRetry = (trackID, routeRecoveryNow().advanced(by: .seconds(5)))
                return
            }
            if isRetry {
                guard let at = preloadLookupRetry?.at, routeRecoveryNow() >= at else { return }
            }
            preloadLookupRetry = nil
            let oldLookup = preloadingTrackLookup
            let lookupID = directive.attemptId
            preloadingTrackLookup = (lookupID, trackID, nil)
            oldLookup?.operation?.cancel()
            let generation = mediaBindingGeneration
            let complete: @MainActor (DulcetTrack?) -> Void = { [weak self] track in
                guard let self, preloadingTrackLookup?.id == lookupID else { return }
                preloadingTrackLookup = nil
                guard mediaBindingGeneration == generation, hasIdentityAuthority else { return }
                guard let track, track.id == trackID else {
                    // A missing item can stay missing. Retry once during playback, then wait for
                    // a fresh server connection or let the actual boundary resolve the item.
                    preloadLookupRetry = (trackID, isRetry ? nil : routeRecoveryNow().advanced(by: .seconds(5)))
                    return
                }
                catalog[trackID] = catalog[trackID] ?? track
                Self.log.notice("queue metadata recovered for preload")
                requestPreloadIfNeeded()
            }
            if let operation = lookupQueuedTrack?(trackID, complete) {
                if preloadingTrackLookup?.id == lookupID { preloadingTrackLookup?.operation = operation }
            } else {
                complete(nil)
            }
            return
        }
        preloadLookupRetry = nil
        if let streamed = track.streamed, streamed.mayPreload != true {
            _ = queueClient.discardPreload(attemptId: directive.attemptId)
            return
        }
        guard let sourceContainer = track.sourceContainer?.coreContainer else {
            _ = queueClient.discardPreload(attemptId: directive.attemptId)
            preloadLog.append("declined-unresolvable")
            return
        }
        if automaticPreloadFailuresByItem[track.id, default: 0] >= maxAutomaticStreamRefetches {
            _ = queueClient.discardPreload(attemptId: directive.attemptId)
            preloadLog.append("declined-retry-limit")
            return
        }
        if preloadRetry?.itemID != track.id { preloadRetry = nil }
        if let retryAt = preloadRetry?.at, routeRecoveryNow() < retryAt {
            _ = queueClient.discardPreload(attemptId: directive.attemptId)
            preloadLog.append("declined-server-away")
            return
        }
        preloadRetry?.at = nil
        prepareSuccessor(directive, track: track, sourceContainer: sourceContainer,
            session: session.playbackSessionId, checkedRate: false, mix: mix)
    }

    private func prepareSuccessor(_ directive: ApplePlaybackStartDirectiveDto, track: DulcetTrack,
        sourceContainer: AudioContainer, session: String, checkedRate: Bool, mix: DjChange? = nil) {
        var inFlight = DulcetPreloadInFlight(
            attemptID: directive.attemptId,
            sessionID: directive.playbackSessionId,
            track: track,
            // A mixed file has its level already.
            soundCheck: mix == nil ? newSoundCheckSession(for: track) : DulcetSoundCheckSession(stereoGain: nil)
        )
        inFlight.mix = mix
        if !checkedRate { preloadLog.append("registered") }
        let metadata = DulcetNowPlayingMetadata(
            title: track.title,
            artist: track.artistNames.joined(separator: ", "),
            albumTitle: track.albumTitle
        )
        let atmos = mix == nil && asksForAtmos(track)
        let automatic = nextStreamingQuality == .automatic && !atmos && mix == nil
        let requestedQuality: StreamingQuality
        if automatic {
            if let choice = successorChoice, choice.session == session, choice.id == track.id {
                requestedQuality = choice.quality
            } else {
                requestedQuality = measuredQuality(track)
            }
            inFlight.qualityRead = automaticRead(track, attempt: directive.attemptId, quality: requestedQuality)
        } else {
            requestedQuality = nextStreamingQuality == .automatic ? .original : nextStreamingQuality
        }
        stereoOnceItems.remove(track.id)
        inFlight.asksForAtmos = atmos
        let remote = networkAvailable && serverAvailable ? wireClient : nil
        let offline = mix != nil ? nil : downloadController?.offlinePlaybackAsset(
            for: track,
            preferredQualityWireName: requestedQuality.wireName,
            allowLowerQualityFallback: remote == nil, asksForAtmos: atmos
        )
        inFlight.heldCache = atmos && remote != nil && offline?.isStreamCache == true
        // A prefetch cannot measure its own link. Resolve a missing source rate
        // before opening a remote successor, without delaying the playing song.
        if automatic, offline == nil, !checkedRate, sourceRates[track.id] == nil,
           let wireClient = remote {
            inFlight.resolve = wireClient.startSourceBitRate(rawId: track.id.rawID) { [weak self] value in
                let rate = value.int32Value
                Task { @MainActor [weak self] in
                    guard let self, hasIdentityAuthority, let pending = preload,
                          pending.attemptID == directive.attemptId else { return }
                    if pending.endHeld { discardPreload(pending, reason: "metadata-at-end"); return }
                    noteSourceRate(rate, for: track.id)
                    prepareSuccessor(directive, track: track, sourceContainer: sourceContainer,
                        session: session, checkedRate: true)
                }
            }
            preload = inFlight
            return
        }
        if automatic {
            if successorChoice?.session != session || successorChoice?.id != track.id {
                successorChoice = (session, track.id, requestedQuality, false)
            }
            choiceStart = clock.now
        }
        if let offline, !inFlight.heldCache {
            inFlight.isStreamCache = offline.isStreamCache
            inFlight.localCodec = localCodec(offline)
            if !offline.isStreamCache || inFlight.localCodec == nil { inFlight.qualityRead = nil }
            inFlight.localMix = offline.localMix
            preload = inFlight
            deliverPreload(DulcetPlaybackPlan(
                playbackSessionID: DulcetPlaybackSessionID(directive.playbackSessionId),
                attemptID: DulcetPlaybackAttemptID(directive.attemptId),
                deliveryProtocol: .httpProgressive,
                expectedContainer: offline.expectedContainer,
                resource: offline.resource,
                metadata: metadata
            ))
            return
        }
        guard let wireClient = remote else {
            preload = nil
            _ = queueClient.discardPreload(attemptId: directive.attemptId)
            retryPreloadSoon(track.id)
            preloadLog.append("declined-server-away")
            return
        }
        let request = PlaybackResolveRequest(
            playbackSessionId: PlaybackSessionId(value: directive.playbackSessionId),
            attemptId: AttemptId(value: directive.attemptId),
            itemId: ProviderItemId(
                providerInstanceId: directive.providerInstanceId,
                rawId: directive.rawId
            ),
            sourceContainer: sourceContainer,
            supportsTranscodingExtension: false,
            deviceProfile: Self.deviceProfile,
            legacyPreference: automatic && requestedQuality != .original
                ? LegacyPlaybackPreference(format: .mp3, maxBitRateKbps: KotlinInt(int: 256))
                : LegacyPlaybackPreference(format: nil, maxBitRateKbps: nil),
            legacyTimeOffset: nil,
            atmos: atmos,
            mix: mix?.id
        ).withStreamingQuality(quality: mix == nil ? requestedQuality : .original)
        let wireSource = self.wireSource
        let identityAccess = accountIdentityAccess
        inFlight.resolve = resolvePlayback(wireClient, request) { [weak self] outcome in
            Task { @MainActor [weak self] in
                guard let self, let current = self.preload,
                      !self.identityRejected, identityAccess?.authorized != false,
                      current.attemptID == directive.attemptId else { return }
                self.preload?.resolve = nil
                // The mix did not come while the device has the song: preload the copy instead.
                // For this song only: server availability is not changed by a preload.
                if current.heldCache, outcome.errorKind != "cancelled", outcome.plan?.isAtmos != true {
                    self.stereoOnceItems.insert(current.track.id)
                    self.discardPreload(current, reason: "atmos-cache")
                    if !current.endHeld { self.requestPreloadIfNeeded() }
                    return
                }
                guard let corePlan = outcome.plan else {
                    let away = Self.isServerAway(DulcetPlaybackFailure(coreKind: outcome.errorKind))
                    if outcome.errorKind != "serverBusy" && outcome.errorKind != "authentication" && !away {
                        self.automaticPreloadFailuresByItem[current.track.id, default: 0] += 1
                    }
                    self.discardPreload(current, reason: "resolve-failed")
                    if away, !current.endHeld { self.retryPreloadSoon(current.track.id) }
                    return
                }
                // Direct play never consumes a transcode slot; a transcoded preload only while
                // the learned budget has one beside current playback.
                guard wireClient.mayPreload(
                    plan: corePlan,
                    currentPlaybackIsTranscoded: self.currentPlanIsTranscoded
                ) else {
                    self.discardPreload(current, reason: "budget")
                    return
                }
                self.preload?.corePlan = corePlan
                var plan = DulcetCorePlaybackPlanFactory.makePlan(
                    client: wireClient,
                    corePlan: corePlan,
                    metadata: metadata,
                    duration: mix.map { TimeInterval($0.duration) / 1_000 } ?? track.duration?.playbackTimeInterval,
                    retaining: wireSource,
                    fixtureRequestOrigin: self.fixtureRequestOrigin?(corePlan),
                    qualityRead: current.qualityRead,
                    prefetch: true,
                    onResource: { resource in
                        self.preload?.resource = resource
                        if !self.routePlaybackWanted { resource.setPlaybackPaused(true) }
                    },
                    // A song's own file is what the cache and the downloads have.
                    wrapResource: mix != nil ? nil : self.cacheWrapper(
                        for: track,
                        qualityWireName: corePlan.isTranscoded ? requestedQuality.wireName : StreamingQuality.original.wireName,
                        cacheRemoteResponses: corePlan.mediaTimeOffsetMilliseconds == 0 && !corePlan.isAtmos
                    )
                )
                plan.entrance = mix.map {
                    DulcetPlaybackEntrance(after: .init(session), exitAt: TimeInterval($0.exitAt) / 1_000,
                        offset: TimeInterval($0.offset) / 1_000, takesOver: TimeInterval($0.showsAt) / 1_000)
                }
                self.deliverPreload(plan)
            }
        }
        preload = inFlight
    }

    private func deliverPreload(_ plan: DulcetPlaybackPlan) {
        let attemptID = plan.attemptID.rawValue
        var plan = plan
        if let preload, preload.attemptID == attemptID {
            plan = configuredPlan(plan, for: preload.track,
                                  isAtmos: preload.localMix != nil || preload.corePlan?.isAtmos == true,
                                  preloadedLevel: preload.soundCheck)
        }
        let carriesArtwork = preload.map { carriesSystemSizeArtwork(plan, for: $0.track) } ?? false
        let carriesFirstPaint = plan.artworkImageData != nil
        execute(.preloadNext(commandID: commandID("preload"), plan: plan)) { [weak self] outcome in
            guard let self, let current = self.preload, current.attemptID == attemptID else { return }
            guard case .accepted = outcome else {
                self.discardPreload(current, reason: "engine-refused")
                return
            }
            self.preload?.inEngine = true
            self.preloadLog.append("in-engine")
            // Only now: the engine drops artwork for a session it does not hold, and a disk-cache
            // hit can complete before an in-flight preloadNext has reached the engine queue.
            if carriesArtwork { self.markArtworkRequested(current.sessionID) }
            self.fetchArtwork(for: current.track, sessionID: current.sessionID, carriedFirstPaint: carriesFirstPaint)
        }
    }

    /// Drops a preload from the core and the engine. The core then starts the next entry
    /// normally at the boundary.
    private func discardPreload(
        _ preload: DulcetPreloadInFlight,
        reason: String,
        startsHeldEnd: Bool = true
    ) {
        preload.resolve?.cancel()
        // Also what it still waits for: nothing ends a read that is held back for a song that is gone.
        preload.resource?.cancelPlayback()
        let held = self.preload.flatMap { $0.attemptID == preload.attemptID ? $0 : nil } ?? preload
        if self.preload?.attemptID == preload.attemptID { self.preload = nil }
        let transition = queueClient.discardPreload(attemptId: preload.attemptID)
        cancelArtwork(sessionID: preload.sessionID)
        execute(.discardPreloaded(
            commandID: commandID("discard-preload"),
            attemptID: DulcetPlaybackAttemptID(preload.attemptID)
        ))
        Self.log.notice("preload discarded reason=\(reason, privacy: .public)")
        preloadLog.append("discarded:\(reason)")
        if startsHeldEnd, let directive = transition.startDirective {
            // The end was already held for this preload; nothing else will advance the queue.
            preloadLog.append("resumed-held-end")
            startAfterHeldEnd(directive, of: held)
        }
    }

    /// The song that follows one whose end was held for a prepared song that isn't coming. Nobody chose it, and a Pause
    /// pressed meanwhile holds for it.
    private func startAfterHeldEnd(_ directive: ApplePlaybackStartDirectiveDto, of preload: DulcetPreloadInFlight) {
        takesAnySong = directive.playbackSessionId
        if preload.isPausedAtEnd {
            _ = queueClient.recordStartPauseRequested(playbackSessionId: directive.playbackSessionId, attemptId: directive.attemptId)
        }
        start(directive, presentsPausedSelection: preload.isPausedAtEnd, continuingAtBoundary: true, plays: preload.isPausedAtEnd ? false : nil)
    }

    /// The core already discarded it (a queue edit changed what plays next): remove it from the
    /// engine and forget it here.
    private func handleDiscardedPreload(_ attemptID: String?) {
        guard let attemptID, let preload, preload.attemptID == attemptID else { return }
        preload.resolve?.cancel()
        preload.resource?.cancelPlayback()
        self.preload = nil
        cancelArtwork(sessionID: preload.sessionID)
        execute(.discardPreloaded(
            commandID: commandID("discard-preload"),
            attemptID: DulcetPlaybackAttemptID(attemptID)
        ))
        preloadLog.append("discarded:edit")
    }

    /// Forgets a preload whose engine item is being removed anyway (a stop, a new account).
    private func abandonPreload(reason: String) {
        guard let preload else { return }
        preload.resolve?.cancel()
        preload.resource?.cancelPlayback()
        self.preload = nil
        preloadLog.append("abandoned:\(reason)")
    }

    // MARK: Now Playing artwork

    private func requestSystemArtwork(_ request: DulcetArtworkFetchRequest,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void) -> (any DulcetArtworkFetchOperation)? {
        if request.cachedOnly { requestedDeviceOnlyArtwork = true }
        if let loadSystemArtwork { return loadSystemArtwork(request, completion) }
        guard let artworkFetcher else { completion(.unavailable); return nil }
        return artworkFetcher.fetch(request, completion: completion)
    }

    /// A local-only request may have found no picture, an album in place of its song, or a
    /// thumbnail. Keep the engine's visible picture until the reconnected lookup delivers.
    private func retryDeviceOnlyArtworkIfConnected() {
        guard requestedDeviceOnlyArtwork, networkAvailable, serverAvailable, wireClient != nil,
              let snapshot = queueClient.snapshot().snapshot else { return }
        cancelArtwork()
        if let session = snapshot.currentSession,
           let track = catalog[DulcetProviderItemID(providerInstanceID: session.providerInstanceId, rawID: session.rawId)] {
            fetchArtwork(for: track, sessionID: session.playbackSessionId, carriedFirstPaint: true)
        }
        prefetchNeighbourArtwork(snapshot)
    }

    /// A picture already handed out has a better one. The playing song, the one held ready behind
    /// it and covers fetched ahead are asked for again if it is theirs; the rest stay. What the
    /// Lock Screen shows stays until the new one is delivered.
    func systemArtworkWasReplaced(_ change: DulcetArtworkChange) {
        guard let snapshot = queueClient.snapshot().snapshot else { return }
        heldSystemArtwork.removeAll { change.concerns($0.reference) }
        artworkPrefetchMisses = artworkPrefetchMisses.filter { !change.concerns($0) }
        for reference in artworkPrefetches.keys.filter({ change.concerns($0) }) {
            artworkPrefetches[reference] = nil
            artworkPrefetchWaiters[reference] = nil
            artworkPrefetchOperations.removeValue(forKey: reference)?.cancel()
        }
        var affected: [(track: DulcetTrack, sessionID: String)] = []
        if let session = snapshot.currentSession,
           let track = catalog[DulcetProviderItemID(providerInstanceID: session.providerInstanceId, rawID: session.rawId)] {
            affected.append((track, session.playbackSessionId))
        }
        // One the engine does not hold yet takes the new cover with its plan, or just after it.
        if let preload, preload.inEngine { affected.append((preload.track, preload.sessionID)) }
        for (track, sessionID) in affected where track.artwork.remoteReference.map(change.concerns) == true {
            cancelArtwork(sessionID: sessionID)
            fetchArtwork(for: track, sessionID: sessionID, carriedFirstPaint: true)
        }
        prefetchNeighbourArtwork(snapshot)
    }

    /// Loads artwork through the core's validated artwork path and hands the engine bytes, never
    /// a URL. Keyed by session so a late image for an earlier track cannot land on a later one.
    private func fetchArtwork(for track: DulcetTrack, sessionID: String, carriedFirstPaint: Bool = false) {
        if sessionID != preload?.sessionID { artworkFetchGate?.songCover = track.artwork.remoteReference?.artworkKey }
        guard !identityRejected, loadSystemArtwork != nil || artworkFetcher != nil,
              !artworkRequestedSessions.contains(sessionID),
              let presentationAccount,
              let reference = track.artwork.remoteReference,
              reference.serverID == presentationAccount.providerInstanceID else { return }
        markArtworkRequested(sessionID)
        if let held = systemSizeArtwork(for: reference) {
            engine.setNowPlayingArtwork(held, for: DulcetPlaybackSessionID(sessionID))
            return
        }
        if !carriedFirstPaint, let firstPaint = firstPaintArtwork(for: reference) {
            // A smaller copy paints now; the system-size cover below replaces it.
            engine.setNowPlayingArtwork(firstPaint, for: DulcetPlaybackSessionID(sessionID))
        }
        if artworkPrefetches[reference] != nil {
            artworkPrefetchWaiters[reference, default: []].insert(sessionID)
            return
        }
        let generation = mediaBindingGeneration
        let artworkGeneration = artworkAccessGeneration
        let identityAccess = accountIdentityAccess
        let operation = requestSystemArtwork(DulcetArtworkFetchRequest(
            reference: reference,
            sizeBucket: .pixels512,
            normalizedServerURL: presentationAccount.normalizedServerURL,
            username: presentationAccount.username,
            password: presentationAccount.password,
            allowLocalHTTP: presentationAccount.allowLocalHTTP,
            cachedOnly: !networkAvailable || !serverAvailable || wireClient == nil
        )) { [weak self] outcome in
            guard let self, !identityRejected, identityAccess?.authorized != false, generation == mediaBindingGeneration,
                  artworkGeneration == artworkAccessGeneration else { return }
            self.artworkOperations[sessionID] = nil
            switch outcome {
            case let .loaded(data), let .loadedFromOtherSize(data, _):
                self.holdArtwork(data, for: reference, systemSize: outcome.isSystemSize)
                // Keyed by session: if this session is no longer current or preloaded, the engine
                // drops the cover rather than showing it on another song.
                self.engine.setNowPlayingArtwork(data, for: DulcetPlaybackSessionID(sessionID))
            case .unavailable, .failed, .cancelled:
                break
            }
        }
        artworkOperations[sessionID] = operation
    }

    private func newSoundCheckSession(for track: DulcetTrack) -> DulcetSoundCheckSession {
        // Remember the stereo level even for a mix request, in case it falls back.
        DulcetSoundCheckSession(stereoGain: DulcetSoundCheck.gain(
            enabled: DulcetSoundCheckSetting.isEnabled, trackGainDb: track.trackGainDb,
            trackPeak: track.trackPeak, isAtmos: false
        ))
    }

    /// Use the delivered rendition even when the original request asked for Atmos.
    /// The item needs its level whether or not artwork is already available.
    private func configuredPlan(_ plan: DulcetPlaybackPlan, for track: DulcetTrack, isAtmos: Bool,
                                preloadedLevel: DulcetSoundCheckSession? = nil) -> DulcetPlaybackPlan {
        var plan = plan
        let sessionID = plan.playbackSessionID.rawValue
        if let preloadedLevel {
            plan.soundCheckSession = preloadedLevel
        } else {
            if currentSoundCheck?.sessionID != sessionID {
                currentSoundCheck = (sessionID, newSoundCheckSession(for: track))
            }
            plan.soundCheckSession = currentSoundCheck?.level
        }
        plan.isAtmosRendition = isAtmos
        plan.sharedName = listenName(for: sessionID)
        plan.soundCheckGain = isAtmos ? nil : plan.soundCheckSession?.stereoGain
        guard plan.artworkImageData == nil, let reference = track.artwork.remoteReference,
              let data = firstPaintArtwork(for: reference) else { return plan }
        plan.artworkImageData = data
        return plan
    }

    /// After a start reaches the engine: a carried cover needs no fetch; otherwise the fetch
    /// starts now rather than at Ready, and the neighbours' covers are fetched ahead.
    private func startArtwork(for track: DulcetTrack, plan: DulcetPlaybackPlan) {
        let sessionID = plan.playbackSessionID.rawValue
        if carriesSystemSizeArtwork(plan, for: track) {
            markArtworkRequested(sessionID)
        } else {
            // The engine command above was enqueued first, so the engine holds this session by
            // the time the cover arrives. A smaller carried copy is replaced when it does.
            fetchArtwork(for: track, sessionID: sessionID, carriedFirstPaint: plan.artworkImageData != nil)
        }
        artworkPrefetchMisses = []
        prefetchNeighbourArtwork()
    }

    /// Whether the plan's cover is the system-size one, so no fetch is owed for its session.
    private func carriesSystemSizeArtwork(_ plan: DulcetPlaybackPlan, for track: DulcetTrack) -> Bool {
        guard let carried = plan.artworkImageData, let reference = track.artwork.remoteReference else { return false }
        return systemSizeArtwork(for: reference) == carried
    }

    private func markArtworkRequested(_ sessionID: String) {
        if artworkRequestedSessions.count > 64 { artworkRequestedSessions = [] }
        artworkRequestedSessions.insert(sessionID)
    }

    /// The system-size cover fetched for this reference, if one is held.
    private func systemSizeArtwork(for reference: DulcetArtworkReference) -> Data? {
        heldSystemArtwork.last(where: { $0.reference == reference && $0.systemSize })?.data
    }

    /// Any copy that can paint at once: the system-size one, else a smaller one held or still in
    /// the app's memory cache (a list thumbnail), which a system-size fetch then replaces.
    private func firstPaintArtwork(for reference: DulcetArtworkReference) -> Data? {
        if let held = heldSystemArtwork.last(where: { $0.reference == reference }) {
            return systemSizeArtwork(for: reference) ?? held.data
        }
        return cachedSystemArtwork?(reference)
    }

    private func holdArtwork(_ data: Data, for reference: DulcetArtworkReference, systemSize: Bool) {
        if !systemSize, systemSizeArtwork(for: reference) != nil { return }
        heldSystemArtwork.removeAll { $0.reference == reference }
        heldSystemArtwork.append((reference, data, systemSize))
        if heldSystemArtwork.count > Self.heldSystemArtworkLimit {
            heldSystemArtwork.removeFirst(heldSystemArtwork.count - Self.heldSystemArtworkLimit)
        }
    }

    /// True when the app is not in front on a metered network (e.g. phone locked in CarPlay on cellular).
    var isMeteredBackground: () -> Bool = { false }

    /// The covers of the entries either side of the current one, so Next and Previous -- from
    /// the app, the Lock Screen or Control Center -- publish their cover at once.
    private func prefetchNeighbourArtwork(_ published: ApplePlaybackQueueSnapshotDto? = nil) {
        guard let snapshot = published ?? queueClient.snapshot().snapshot else { return }
        // Every read of `snapshot.entries` copies the whole list across from the core.
        let index = Int(snapshot.currentIndex), entries = presentedQueue(snapshot).all
        let offsets = isMeteredBackground() ? [index + 1] : [index + 1, index - 1, index + 2]
        for offset in offsets where entries.indices.contains(offset) {
            let entry = entries[offset]
            if let track = catalog[DulcetProviderItemID(providerInstanceID: entry.providerInstanceId, rawID: entry.rawId)] {
                prefetchArtwork(for: track)
            }
        }
    }

    private func prefetchArtwork(for track: DulcetTrack) {
        guard !identityRejected, loadSystemArtwork != nil || artworkFetcher != nil,
              let presentationAccount,
              let reference = track.artwork.remoteReference,
              reference.serverID == presentationAccount.providerInstanceID,
              artworkPrefetches[reference] == nil,
              systemSizeArtwork(for: reference) == nil,
              !artworkPrefetchMisses.contains(reference),
              artworkPrefetches.count < Self.heldSystemArtworkLimit else { return }
        let generation = mediaBindingGeneration
        let artworkGeneration = artworkAccessGeneration
        let identityAccess = accountIdentityAccess
        artworkPrefetchToken &+= 1
        let token = artworkPrefetchToken
        artworkPrefetches[reference] = token
        let operation = requestSystemArtwork(DulcetArtworkFetchRequest(
            reference: reference,
            sizeBucket: .pixels512,
            normalizedServerURL: presentationAccount.normalizedServerURL,
            username: presentationAccount.username,
            password: presentationAccount.password,
            allowLocalHTTP: presentationAccount.allowLocalHTTP,
            cachedOnly: !networkAvailable || !serverAvailable || wireClient == nil
        )) { [weak self] outcome in
            guard let self, !identityRejected, identityAccess?.authorized != false, generation == mediaBindingGeneration,
                  artworkGeneration == artworkAccessGeneration,
                  self.artworkPrefetches[reference] == token else { return }
            self.artworkPrefetches[reference] = nil
            self.artworkPrefetchOperations[reference] = nil
            let waiters = self.artworkPrefetchWaiters.removeValue(forKey: reference) ?? []
            switch outcome {
            case let .loaded(data), let .loadedFromOtherSize(data, _):
                self.holdArtwork(data, for: reference, systemSize: outcome.isSystemSize)
                if !outcome.isSystemSize { self.noteArtworkPrefetchMiss(reference) }
                for sessionID in waiters {
                    self.engine.setNowPlayingArtwork(data, for: DulcetPlaybackSessionID(sessionID))
                }
            case .unavailable, .failed, .cancelled:
                self.noteArtworkPrefetchMiss(reference)
                // A waiting session may fetch again at its next Ready publish.
                for sessionID in waiters { self.artworkRequestedSessions.remove(sessionID) }
            }
        }
        // A fetcher answering at once has already completed; only a fetch still in flight is kept.
        if artworkPrefetches[reference] == token { artworkPrefetchOperations[reference] = operation }
    }

    private func noteArtworkPrefetchMiss(_ reference: DulcetArtworkReference) {
        if artworkPrefetchMisses.count > 64 { artworkPrefetchMisses = [] }
        artworkPrefetchMisses.insert(reference)
    }

    private func cancelArtwork(sessionID: String? = nil) {
        if let sessionID {
            artworkOperations.removeValue(forKey: sessionID)?.cancel()
            artworkRequestedSessions.remove(sessionID)
            for reference in artworkPrefetchWaiters.keys { artworkPrefetchWaiters[reference]?.remove(sessionID) }
        } else {
            artworkAccessGeneration &+= 1
            requestedDeviceOnlyArtwork = false
            artworkOperations.values.forEach { $0.cancel() }
            artworkOperations = [:]
            artworkRequestedSessions = []
            artworkPrefetchOperations.values.forEach { $0.cancel() }
            artworkPrefetchOperations = [:]
            artworkPrefetches = [:]
            artworkPrefetchWaiters = [:]
            heldSystemArtwork = []
            artworkPrefetchMisses = []
        }
    }

    /// The engine reports a Pause or a Play only of a song that has been heard. Until then the button
    /// and the next skip learn of it here.
    private func publishBeforeFirstProgress(_ session: ApplePlaybackCoreSessionDto) {
        guard !progressingSessions.contains(session.playbackSessionId),
              session.phase != Self.failedPhase, session.phase != Self.stoppedPhase else { return }
        publish(queueClient.snapshot())
    }

    /// Keep the failed attempt for the core's same-session retry. A decoder Pause here would
    /// address either that finished attempt or the song before it.
    private func pauseRouteRecovery(_ session: ApplePlaybackCoreSessionDto) -> Bool {
        guard heldRouteFailureAttempt != nil else { return false }
        if session.phase == Self.failedPhase {
            guard heldRouteFailureAttempt == session.attemptId,
                  routeRecoveryTask != nil || pausedRouteAttempt == session.attemptId else { return false }
        }
        resetRouteRecoveryClock()
        clearCurrentEntryRecoveryBudget()
        pausedRouteAttempt = session.attemptId
        routePlaybackWanted = false
        engine.setWaitingSelectionPlaying(false)
        guard session.phase == Self.failedPhase else { return false }
        publishPreparing()
        return true
    }

    /// A Pause while the current entry's media is still opening: the start will not play it.
    private func holdPendingStart(_ session: ApplePlaybackCoreSessionDto) -> Bool {
        // Only Ready consumes the pending start. A finished attempt can still have one,
        // but its Pause belongs to recovery if it waits, and otherwise changes nothing.
        guard pendingStarts[session.attemptId] != nil,
              session.phase != Self.failedPhase, session.phase != Self.stoppedPhase else { return false }
        artworkFetchGate?.end(id: session.attemptId)
        if pendingStarts[session.attemptId]?.engineAutoplays == true || pendingStarts[session.attemptId]?.isInEngine == false {
            // Until handover the engine may still have the outgoing song.
            pendingStarts[session.attemptId]?.engineAutoplays = false
            execute(.pause(commandID: commandID("pause")))
        }
        _ = queueClient.recordStartPauseRequested(playbackSessionId: session.playbackSessionId, attemptId: session.attemptId)
        engine.setWaitingSelectionPlaying(false)
        routePlaybackWanted = false
        restoredPausedSessions.insert(session.playbackSessionId)
        publishPreparing()
        return true
    }

    /// A Play while the current entry's media is still opening. From the top the engine plays it as
    /// soon as it can, as a start that was never paused; a resumed one plays from its position once
    /// Ready, and one whose media is still being asked for when it reaches the engine.
    private func resumePendingStart(_ session: ApplePlaybackCoreSessionDto) -> Bool {
        guard pendingStarts[session.attemptId] != nil,
              session.phase != Self.failedPhase, session.phase != Self.stoppedPhase else { return false }
        engine.setWaitingSelectionPlaying(true)
        restoredPausedSessions.remove(session.playbackSessionId)
        publishPreparing()
        if let pending = pendingStarts[session.attemptId], pending.isInEngine, pending.resumePositionMilliseconds <= 0 {
            pendingStarts[session.attemptId]?.engineAutoplays = true
            execute(.play(commandID: commandID("play"))) { [weak self] outcome in
                self?.withdrawRefusedPlay(outcome, of: session.attemptId)
            }
        }
        return true
    }

    /// The system kept the audio (a call still under way) and the engine refused a Play: it
    /// stays paused, so nothing may go on wanting Play -- not a later route recovery, not the
    /// presentation's buffering cue. A refusal that arrives after another song took over says
    /// nothing about that one.
    private func withdrawRefusedPlay(_ outcome: DulcetPlaybackCommandOutcome, of attemptID: String) {
        guard case .rejected(_, .failed(.engine)) = outcome,
              let session = queueClient.snapshot().snapshot?.currentSession, session.attemptId == attemptID else { return }
        // Refused while the song was still opening: Ready must not play it either.
        _ = queueClient.recordStartPauseRequested(playbackSessionId: session.playbackSessionId, attemptId: session.attemptId)
        routePlaybackWanted = false
        routeRecoveryTask?.cancel(); routeRecoveryTask = nil
        publish(queueClient.snapshot())
        settleAtmosSwitchNext()
    }

    /// The system paused (a call, Siri, another app's audio, an unplugged or dropped output). A
    /// lost output is reported without a pause when nothing was sounding -- a song that failed
    /// and waits for recovery, a restart still opening -- since the engine had nothing to pause;
    /// Music would not start on the speaker later either. A route the person chose (the iPhone
    /// speaker picked in Control Center) is not a lost output and withdraws nothing.
    private func isSystemPause(_ event: DulcetPlaybackEvent) -> Bool {
        switch event {
        case .interruptionBegan, .routeChanged(_, _, _, didPause: true, _): return true
        case .routeChanged(_, _, _, didPause: false, lostOutput: true): return true
        default: return false
        }
    }

    /// True when recovery took the Pause. The engine may still name the previous song,
    /// and the core needs the failed attempt intact for Play to retry it at its place.
    private func withdrawPlayForSystemPause(_ engineAttempt: DulcetPlaybackAttemptID?) -> Bool {
        failedWhilePlaying = nil
        routePlaybackWanted = false
        setPlaybackPaused(true)
        interruptMeasurements()
        listenWaitsForPlay = listenLink != nil
        stopWaitingForAutoplay()
        // A station page already on its way can start the next song even without a session.
        cancelAutoplay(clearRetry: false)
        artworkFetchGate?.endAll()
        let session = queueClient.snapshot().snapshot?.currentSession
        if let session, pauseRouteRecovery(session) { return true }
        if let session, session.attemptId != engineAttempt?.rawValue, holdPendingStart(session) { return false }
        if let session {
            _ = queueClient.recordStartPauseRequested(playbackSessionId: session.playbackSessionId, attemptId: session.attemptId)
        }
        // A start that still waits for the download store or the sign-in has no pending start yet.
        if let session, attemptAwaitingLocalMedia == session.attemptId || startAwaitingConnection?.attemptID == session.attemptId {
            publishPreparing()
        }
        return false
    }

    private func completePendingStart(
        attemptID: DulcetPlaybackAttemptID,
        seekability: DulcetPlaybackSeekability
    ) {
        guard let pending = pendingStarts[attemptID.rawValue], !pending.restoringPosition else { return }
        Self.startLog.notice("start stage ready autoplay=\(self.routePlaybackWanted, privacy: .public) engineAutoplays=\(pending.engineAutoplays, privacy: .public)")
        let finish: @MainActor () -> Void = { [weak self] in
            defer { self?.settleAtmosSwitchNext() }
            guard let self, pendingStarts.removeValue(forKey: attemptID.rawValue) != nil, routePlaybackWanted,
                  let session = queueClient.snapshot().snapshot?.currentSession,
                  session.attemptId == attemptID.rawValue,
                  session.phase != Self.failedPhase, session.phase != Self.stoppedPhase else { return }
            Self.startLog.notice("start stage play")
            self.execute(.play(commandID: self.commandID("autoplay"))) { [weak self] outcome in
                self?.withdrawRefusedPlay(outcome, of: attemptID.rawValue)
            }
        }
        let capability = effectiveSeekability(seekability, attemptID: attemptID)
        guard pending.resumePositionMilliseconds > 0, capability != .notSeekable else {
            finish()
            if pending.resumePositionMilliseconds > 0 { showStartFromTheTop(attemptID) }
            return
        }
        // Keep the start open through a decoder rebuild. Pause and Play still edit its
        // intent, and neither should start the decoder before it reaches the saved position.
        pendingStarts[attemptID.rawValue]?.restoringPosition = true
        let command = commandID("restore-position")
        unreportedJump = (attemptID.rawValue, command, pending.resumePositionMilliseconds)
        execute(.seek(
            commandID: command,
            position: TimeInterval(pending.resumePositionMilliseconds) / 1_000
        )) { [weak self] outcome in
            // A newer jump may have replaced this one.
            guard case .rejected = outcome, let self else { finish(); return }
            if unreportedJump?.commandID == command { unreportedJump = nil }
            finish()
            showStartFromTheTop(attemptID)
        }
    }

    private func effectiveSeekability(_ seekability: DulcetPlaybackSeekability,
        attemptID: DulcetPlaybackAttemptID) -> DulcetPlaybackSeekability {
        // Only a transcode needs extra range proof. A server that reports a
        // smaller source during retry can resolve the capped request directly.
        let isPreload = preload?.attemptID == attemptID.rawValue
        let transcoded = isPreload ? preload?.corePlan?.isTranscoded == true :
            currentRemoteAttemptID == attemptID.rawValue && currentPlanIsTranscoded
        guard transcoded else { return seekability }
        let read = isPreload ? preload?.qualityRead : currentRead
        return read?.attempt == attemptID.rawValue && read?.hasRanges == true ? seekability : .notSeekable
    }

    private func absoluteMediaMilliseconds(_ decoderTime: TimeInterval, attemptID: DulcetPlaybackAttemptID) -> Int64 {
        decoderTime.playbackMilliseconds + (serverOffsetAttempt?.id == attemptID.rawValue ? serverOffsetAttempt?.milliseconds ?? 0 : 0)
    }

    private func record(_ event: DulcetPlaybackEvent, awaitingRouteRecovery: Bool = false) -> ApplePlaybackQueueTransitionDto {
        switch event {
        case let .preparing(attemptID):
            queueClient.recordPreparing(attemptId: attemptID.rawValue)
        case let .ready(attemptID, duration, seekability):
            queueClient.recordReady(
                attemptId: attemptID.rawValue,
                durationMilliseconds: duration.map { absoluteMediaMilliseconds($0, attemptID: attemptID) } ?? -1,
                seekability: effectiveSeekability(seekability, attemptID: attemptID).coreName
            )
        case let .playbackProgressBegan(attemptID, wallClock, mediaPosition):
            queueClient.recordPlaybackProgressBegan(
                attemptId: attemptID.rawValue,
                wallClockEpochMilliseconds: Int64(wallClock.timeIntervalSince1970 * 1_000),
                mediaPositionMilliseconds: absoluteMediaMilliseconds(mediaPosition, attemptID: attemptID)
            )
        case let .buffering(attemptID, position):
            queueClient.recordBuffering(
                attemptId: attemptID.rawValue,
                positionMilliseconds: absoluteMediaMilliseconds(position, attemptID: attemptID)
            )
        case let .bufferingEnded(attemptID, position):
            queueClient.recordBufferingEnded(
                attemptId: attemptID.rawValue,
                positionMilliseconds: absoluteMediaMilliseconds(position, attemptID: attemptID)
            )
        case let .paused(attemptID, position):
            queueClient.recordPaused(
                attemptId: attemptID.rawValue,
                positionMilliseconds: absoluteMediaMilliseconds(position, attemptID: attemptID)
            )
        case let .resumed(attemptID, position):
            queueClient.recordResumed(
                attemptId: attemptID.rawValue,
                positionMilliseconds: absoluteMediaMilliseconds(position, attemptID: attemptID)
            )
        case let .positionChanged(attemptID, mediaPosition, monotonicTime):
            queueClient.recordPositionChanged(
                attemptId: attemptID.rawValue,
                mediaPositionMilliseconds: absoluteMediaMilliseconds(mediaPosition, attemptID: attemptID),
                monotonicUptimeNanoseconds: Int64(
                    min(monotonicTime.uptimeNanoseconds, UInt64(Int64.max))
                )
            )
        case let .durationChanged(attemptID, duration):
            queueClient.recordDurationChanged(
                attemptId: attemptID.rawValue,
                durationMilliseconds: absoluteMediaMilliseconds(duration, attemptID: attemptID)
            )
        case let .seekCompleted(attemptID, from, to):
            queueClient.recordSeekCompleted(
                attemptId: attemptID.rawValue,
                fromMilliseconds: absoluteMediaMilliseconds(from, attemptID: attemptID),
                toMilliseconds: absoluteMediaMilliseconds(to, attemptID: attemptID)
            )
        case let .seekFailed(attemptID, from, to):
            queueClient.recordSeekFailed(
                attemptId: attemptID.rawValue,
                fromMilliseconds: absoluteMediaMilliseconds(from, attemptID: attemptID),
                toMilliseconds: absoluteMediaMilliseconds(to, attemptID: attemptID)
            )
        case let .endedNaturally(attemptID, finalPosition):
            queueClient.recordEndedNaturally(
                attemptId: attemptID.rawValue,
                finalPositionMilliseconds: absoluteMediaMilliseconds(finalPosition, attemptID: attemptID)
            )
        case let .skipped(attemptID, position, reason):
            queueClient.recordSkipped(
                attemptId: attemptID.rawValue,
                positionMilliseconds: absoluteMediaMilliseconds(position, attemptID: attemptID),
                reason: reason.coreName
            )
        case let .failedBeforeStart(attemptID, error):
            if awaitingRouteRecovery {
                queueClient.recordRouteFailedBeforeStart(attemptId: attemptID.rawValue, errorKind: error.coreName)
            } else {
                queueClient.recordFailedBeforeStart(attemptId: attemptID.rawValue, errorKind: error.coreName)
            }
        case let .failedAfterPartial(attemptID, position, error):
            if awaitingRouteRecovery {
                queueClient.recordRouteFailedAfterPartial(attemptId: attemptID.rawValue,
                    positionMilliseconds: absoluteMediaMilliseconds(position, attemptID: attemptID), errorKind: error.coreName)
            } else {
                queueClient.recordFailedAfterPartial(attemptId: attemptID.rawValue,
                    positionMilliseconds: absoluteMediaMilliseconds(position, attemptID: attemptID), errorKind: error.coreName)
            }
        case let .routeChanged(attemptID, old, new, didPause, _):
            queueClient.recordRouteChanged(
                attemptId: attemptID.rawValue,
                oldRoute: old.coreName,
                newRoute: new.coreName,
                didPause: didPause
            )
        case let .interruptionBegan(attemptID, shouldResume):
            queueClient.recordInterruptionBegan(
                attemptId: attemptID.rawValue,
                shouldResume: shouldResume
            )
        case let .interruptionEnded(attemptID, shouldResume):
            queueClient.recordInterruptionEnded(
                attemptId: attemptID.rawValue,
                shouldResume: shouldResume
            )
        case let .attemptReplaced(oldAttemptID, newAttemptID):
            queueClient.recordAttemptReplaced(
                oldAttemptId: oldAttemptID.rawValue,
                newAttemptId: newAttemptID.rawValue
            )
        case let .advancedToPreloaded(oldAttemptID, newAttemptID):
            queueClient.recordAdvancedToPreloaded(
                oldAttemptId: oldAttemptID.rawValue,
                newAttemptId: newAttemptID.rawValue
            )
        case let .rateChanged(attemptID, rate):
            queueClient.recordRateChanged(attemptId: attemptID.rawValue, rate: rate)
        case .entranceBegan: queueClient.snapshot()
        case let .engineTornDown(attemptID, reason):
            queueClient.recordEngineTornDown(
                attemptId: attemptID.rawValue,
                reason: reason.coreName
            )
        case let .sourceRefreshRequired(attemptID, reason):
            queueClient.recordSourceRefreshRequired(
                attemptId: attemptID.rawValue,
                reason: reason.coreName
            )
        case let .observationResynced(attemptID, snapshot):
            queueClient.recordObservationResynced(
                attemptId: attemptID.rawValue,
                status: snapshot.status.coreName,
                mediaPositionMilliseconds: snapshot.mediaPosition.map { absoluteMediaMilliseconds($0, attemptID: attemptID) } ?? -1,
                durationMilliseconds: snapshot.duration.map { absoluteMediaMilliseconds($0, attemptID: attemptID) } ?? -1,
                seekability: effectiveSeekability(snapshot.seekability, attemptID: attemptID).coreName,
                rate: snapshot.rate,
                progressStartWallClockEpochMilliseconds: snapshot.progressStartWallClock.map {
                    Int64($0.timeIntervalSince1970 * 1_000)
                } ?? -1
            )
        }
    }

    func publish(_ transition: ApplePlaybackQueueTransitionDto) {
        guard transition.errorKind == nil, let snapshot = transition.snapshot else {
            publishFailure()
            return
        }
        if !snapshot.awaitingAutoplay { endAutoplayWait(handingOver: transition.startDirective?.shouldAutoPlay == true) }
        if transition.stopPointReached, sleepChoice == .endOfTrack || sleepChoice == .endOfQueue {
            // The queue carried the timer out (§12.13): it stopped, so the timer is spent.
            sleepChoice = nil
        }
        defer {
            afterPublishing(snapshot)
            updateRemoteCapabilities(snapshot)
        }
        guard let session = snapshot.currentSession else {
            if autoplayWait == nil { routePlaybackWanted = false }
            publishWithoutSession(snapshot)
            return
        }
        // Every PlaybackAttemptPhase is named here, and tools/verify-playback-phase-parity fails
        // when the Kotlin enum carries a case this switch does not name. This was a four-name
        // allow-list with an `else` that published `.preparing`, which put FOUR phases behind one
        // presentation -- and three of them are not "preparing" in any sense a person would
        // recognise. `Stopped` and `TornDown` mean nothing is playing and nothing is coming, so
        // the spinner they produced could never resolve.
        switch session.phase {
        case "Failed":
            let waitsForRoute = heldRouteFailureAttempt == session.attemptId &&
                (pausedRouteAttempt == session.attemptId || (routeRecoveryTask != nil && routePlaybackWanted))
            waitsForRoute ? publishPreparing() : publishFailure()
            return
        case "Created", "Preparing":
            publishPreparing()
            return
        case "Stopped", "TornDown":
            // Reached on every stop, including the one `disconnect()` issues itself. The engine
            // emits `.skipped` from its stop implementation and the event listener delivers it
            // through `Task { @MainActor }`, so it lands AFTER `disconnect()` has published
            // `.unavailable` and overwrites it. Mapping the phase correctly removes the harm
            // rather than ordering around it: both paths now publish the same thing.
            if preload?.endHeld != true { routePlaybackWanted = false }
            publishStopped(snapshot)
            return
        case "Ready", "Progressing", "Buffering", "Paused":
            break
        default:
            // A phase this shell does not know, which the parity gate exists to make impossible.
            // `.preparing` is the worst available guess: it is the one presentation that never
            // resolves on its own, so an unknown phase would strand the person on a spinner.
            publishUnavailable()
            return
        }
        guard let current = catalog[DulcetProviderItemID(
                providerInstanceID: session.providerInstanceId,
                rawID: session.rawId
              )] else {
            publishPreparing()
            return
        }
        fetchArtwork(for: current, sessionID: session.playbackSessionId)
        let phase: DulcetPlaybackPresentationPhase = switch session.phase {
        // AVPlayer still says it is playing while a jump waits for its bytes.
        case "Progressing": pendingTarget(for: session) == nil ? .progressing : .buffering
        case "Buffering": .buffering
        case "Paused": .paused
        default:
            restoredPausedSessions.contains(session.playbackSessionId) ? .paused
                // A restart that route recovery made is still waiting for its audio: it reads as
                // buffering until media time moves, not as a song playing in silence.
                : heldRouteFailureAttempt != nil && routePlaybackWanted ? .buffering : .ready
        }
        let didProgress = progressingSessions.contains(session.playbackSessionId)
        emitPresentation(.init(
            status: .ready,
            nowPlaying: nowPlaying(
                current: current,
                session: session,
                snapshot: snapshot,
                phase: phase,
                // Before media time moves, Play/Pause follows what was asked for, as it does
                // while the entry opens (`publishPreparing`): a skip while playing keeps Pause
                // rather than flashing Play until the first progress.
                isPlaying: (didProgress || routePlaybackWanted) && phase != .paused,
                progressBegan: didProgress
            )
        ))
    }

    /// Where an entry was played from, as the core recorded it. The source lives on the account
    /// that owns the entry, so its id borrows the entry's provider instance.
    static func source(of entry: ApplePlaybackQueueEntryDto) -> DulcetPlaybackSource? {
        guard let kind = DulcetPlaybackQueueSourceKind(rawValue: entry.sourceKind) else { return nil }
#if os(macOS)
        let copy = kind == .playlist ? Int(entry.playlistCopy) : nil
#else
        let copy: Int? = nil
#endif
        return DulcetPlaybackSource(
            kind: kind,
            id: entry.sourceRawId.map {
                DulcetProviderItemID(providerInstanceID: entry.providerInstanceId, rawID: $0)
            },
            playlistCopy: copy
        )
    }

    /// The session's entry as the queue knows it: title, artwork, position in the queue. Shared
    /// by a session that is playing and one whose media is still opening, so a skip names the
    /// next entry the moment the queue moves rather than when the engine is ready.
    private func nowPlaying(
        current: DulcetTrack,
        session: ApplePlaybackCoreSessionDto,
        snapshot: ApplePlaybackQueueSnapshotDto,
        phase: DulcetPlaybackPresentationPhase,
        isPlaying: Bool,
        progressBegan: Bool
    ) -> DulcetNowPlaying {
        let queue = presentedQueue(snapshot)
        let repeatMode = DulcetRepeatMode(rawValue: snapshot.repeatMode) ?? .off
        let index = Int(snapshot.currentIndex)
        let selected = queue.all.indices.contains(index) ? queue.all[index] : nil
        return DulcetNowPlaying(
            sessionID: DulcetPlaybackSessionID(session.playbackSessionId),
            current: current,
            // The rows and the current row's place among them, as every other publication gives
            // them: an entry the catalog cannot name yet is left out, so the snapshot's index would
            // mark a later row whenever one before the current entry is unnamed.
            queue: queue.tracks,
            currentIndex: queue.currentEntryIndex ?? index,
            sourceDisplayName: selected?.sourceDisplayName,
            source: selected.flatMap(Self.source(of:)),
            elapsed: presentedElapsed(session),
            decodedDuration: session.durationMilliseconds > 0 ? .milliseconds(session.durationMilliseconds) : nil,
            isPlaying: isPlaying,
            outputName: currentOutputName,
            volume: 1,
            audioFormat: DulcetAudioFormat(
                codec: displayedCodec(session.attemptId, track: current),
                sampleRateKilohertz: 0,
                isDolbyAtmos: atmosPlaying(session.attemptId)
            ),
            phase: phase,
            seekability: session.seekability.presentationSeekability,
            progressBegan: progressBegan,
            repeatMode: repeatMode,
            shuffleEnabled: snapshot.shuffleEnabled,
            canGoNext: index >= 0 && (
                index + 1 < queue.all.count || repeatMode == .all
            ),
            canGoPrevious: previousAction(for: session) != "none",
            queueEntries: queue.entries,
            currentEntryIndex: queue.currentEntryIndex,
            autoplayActive: snapshot.autoplayActive,
            sleepTimer: sleepTimerState,
            stationID: snapshot.station.map { DulcetStationKey(source: $0.source, id: $0.id) },
            dj: djMarks(snapshot)
        )
    }

    /// The time row's position. While route recovery holds an entry, the failed attempt's position
    /// is unknown until the restart reports one; the row keeps the last confirmed position for that
    /// same entry rather than dropping to 0:00 (OBSERVED on an iPhone simulator, 2026-12-06).
    private func presentedElapsed(_ session: ApplePlaybackCoreSessionDto) -> Duration {
        if let target = pendingTarget(for: session) { return .milliseconds(target) }
        if let startsAt = unreportedStart(of: session) { return startsAt }
        let reported = Duration.milliseconds(max(0, session.positionMilliseconds))
        guard heldRouteFailureAttempt != nil, session.positionMilliseconds <= 0,
              let previous = currentPresentation.nowPlaying,
              let index = previous.currentEntryIndex, previous.queueEntries.indices.contains(index),
              previous.queueEntries[index].id.rawValue == session.queueEntryId else {
            return reported
        }
        return .milliseconds(routeRecoveryFailedAtMilliseconds)
    }

    /// Where an attempt that begins inside its song begins, until it has reported a position itself.
    /// Without it the time row drops to 0:00 and comes back while a song restarts in place.
    private var startsAt: (attemptID: String, milliseconds: Int64)?

    private func unreportedStart(of session: ApplePlaybackCoreSessionDto?) -> Duration? {
        guard let session, let startsAt, startsAt.attemptID == session.attemptId, session.positionMilliseconds <= 0 else { return nil }
        return .milliseconds(startsAt.milliseconds)
    }

    /// The song cannot jump to its saved place: it plays from the top, and the time row says so.
    private func showStartFromTheTop(_ attemptID: DulcetPlaybackAttemptID) {
        guard startsAt?.attemptID == attemptID.rawValue else { return }
        startsAt = nil
        publish(queueClient.snapshot())
    }

    /// The catalog can omit entries, so keep the displayed position for each core position.
    /// Skipping a song then needs only a lookup, even when the same track occurs twice.
    private struct PresentedQueue {
        let entriesRevision: Int64
        let catalogRevision: Int
        var currentIndex: Int32
        /// Every entry, as the core holds them.
        let all: [ApplePlaybackQueueEntryDto]
        /// Entry identities aligned with the tracks the catalog can speak for. An entry the catalog
        /// cannot resolve is left out of BOTH lists, so an index into one is never an index into a
        /// different entry of the other.
        let entries: [DulcetQueueEntry]
        let tracks: [DulcetTrack]
        let displayedIndices: [Int?]
        var currentEntryIndex: Int? {
            let index = Int(currentIndex)
            return displayedIndices.indices.contains(index) ? displayedIndices[index] : nil
        }
    }

    private var lastPresentedQueue: PresentedQueue?

    private func presentedQueue(_ snapshot: ApplePlaybackQueueSnapshotDto) -> PresentedQueue {
        if var last = lastPresentedQueue, last.entriesRevision == snapshot.entriesRevision,
           last.catalogRevision == catalogRevision {
            last.currentIndex = snapshot.currentIndex
            return last
        }
        let all = snapshot.entries
        var entries: [DulcetQueueEntry] = []
        entries.reserveCapacity(all.count)
        var displayedIndices = [Int?](repeating: nil, count: all.count)
        for (offset, entry) in all.enumerated() {
            guard let track = catalog[DulcetProviderItemID(
                providerInstanceID: entry.providerInstanceId,
                rawID: entry.rawId
            )] else { continue }
            displayedIndices[offset] = entries.count
            entries.append(DulcetQueueEntry(
                id: DulcetQueueEntryID(entry.queueEntryId),
                track: track,
                isAutoplay: entry.isAutoplay
            ))
        }
        let presented = PresentedQueue(entriesRevision: snapshot.entriesRevision, catalogRevision: catalogRevision,
            currentIndex: snapshot.currentIndex, all: all, entries: entries, tracks: entries.map(\.track),
            displayedIndices: displayedIndices)
        lastPresentedQueue = presented
        return presented
    }

    /// A session whose attempt is over: stopped, or ended (a held end for a preload is never
    /// published; see `receiveEngineEvent`). With the account still here the queue is too, so
    /// the entry is shown at rest, as a finished queue's is, and Play is offered -- and after a
    /// stop, Play restarts it (`send`). `disconnect()` forgets the account before it issues its
    /// stop, so that stop, landing late, still publishes `.unavailable`.
    private func publishStopped(_ snapshot: ApplePlaybackQueueSnapshotDto) {
        guard account != nil else { return publishUnavailable() }
        publishWithoutSession(snapshot)
    }

    /// Where Play will start the entry shown at rest. A stopped session saved its position and
    /// the restart resumes there (§12.1), so that is what is shown. A stop at or past a known end
    /// is shown at the start: the core clears that position once the play has counted, so the
    /// restart then begins at zero. With no session, a finished queue replays from the start.
    private func restartPosition(of session: ApplePlaybackCoreSessionDto?) -> Duration {
        guard let session else { return .milliseconds(queueClient.selectedResumePositionMilliseconds()) }
        guard session.phase == Self.stoppedPhase, session.positionMilliseconds > 0 else {
            return .zero
        }
        if session.durationMilliseconds > 0, session.positionMilliseconds >= session.durationMilliseconds {
            return .zero
        }
        return .milliseconds(session.positionMilliseconds)
    }

    /// No session, or one whose attempt is over. After a queue finishes the core keeps the last
    /// entry selected (spec §14.3), so this presents that track at rest at its start -- as Music
    /// does -- instead of "Nothing is playing"; a stopped session's entry is presented the same
    /// way, at the position Play will resume from. With no selection, or a selection the catalog
    /// cannot name, nothing is playing.
    private func publishWithoutSession(_ snapshot: ApplePlaybackQueueSnapshotDto) {
        let index = Int(snapshot.currentIndex)
        let queue = presentedQueue(snapshot)
        guard queue.all.indices.contains(index),
              let current = catalog[DulcetProviderItemID(
                  providerInstanceID: queue.all[index].providerInstanceId,
                  rawID: queue.all[index].rawId
              )] else {
            publishUnavailable()
            return
        }
        let repeatMode = DulcetRepeatMode(rawValue: snapshot.repeatMode) ?? .off
        emitPresentation(.init(
            status: .ready,
            nowPlaying: DulcetNowPlaying(
                sessionID: nil,
                current: current,
                queue: queue.tracks,
                currentIndex: queue.currentEntryIndex ?? index,
                sourceDisplayName: queue.all[index].sourceDisplayName,
                source: Self.source(of: queue.all[index]),
                elapsed: unreportedStart(of: snapshot.currentSession) ?? restartPosition(of: snapshot.currentSession),
                isPlaying: autoplayWait != nil,
                outputName: currentOutputName,
                volume: 1,
                audioFormat: DulcetAudioFormat(
                    codec: downloadController?.downloadedAudioFormat(for: current.id).map {
                        Self.formattedAudioCodec(container: $0.container, bitRateKbps: $0.bitRateKbps)
                    } ?? formatName(of: current),
                    sampleRateKilohertz: 0
                ),
                phase: autoplayWait == nil ? .paused : .buffering,
                seekability: .unknown,
                progressBegan: false,
                repeatMode: repeatMode,
                shuffleEnabled: snapshot.shuffleEnabled,
                canGoNext: hasEntryAfterCurrent(snapshot),
                canGoPrevious: snapshot.currentSession.map { previousAction(for: $0) != "none" } ?? true,
                queueEntries: queue.entries,
                currentEntryIndex: queue.currentEntryIndex,
                autoplayActive: snapshot.autoplayActive,
                sleepTimer: sleepTimerState,
                stationID: snapshot.station.map { DulcetStationKey(source: $0.source, id: $0.id) },
                dj: djMarks(snapshot)
            )
        ))
    }

    private func emitPresentation(_ next: DulcetPlaybackPresentation) {
        let presentation = next.carrying(skipNotice: skipNotice)
        // A coalesced position sample returns the last core position. An identical account
        // snapshot is a general refresh, so stop that playback echo before it reaches the source.
        guard presentation != currentPresentation else { return }
        currentPresentation = presentation
        presentationHandler?(presentation)
    }

    /// The core moved past a track whose failure was its own (spec §12.12): say which, once.
    private func noteSkippedAfterFailure(_ transition: ApplePlaybackQueueTransitionDto) {
        guard let entryID = transition.skippedAfterFailureQueueEntryId else { return }
        let entry = transition.snapshot?.entries.first { $0.queueEntryId == entryID }
        let title = entry.flatMap {
            catalog[DulcetProviderItemID(providerInstanceID: $0.providerInstanceId, rawID: $0.rawId)]?.title
        }
        skipNoticeSequence += 1
        skipNotice = DulcetSkippedTrackNotice(sequence: skipNoticeSequence, title: title)
    }

    /// The lighter representation failed. Pin Original for this listen, including
    /// subsequent route retries, so another slow read cannot select the failed MP3.
    private func fallBackToOriginal(_ attempt: String, error: String) -> Bool {
        guard let read = currentRead, read.attempt == attempt, read.quality != .original,
              let session = queueClient.snapshot().snapshot?.currentSession,
              session.attemptId == attempt else { return false }
        guard wireClient?.isTrackFailure(errorKind: error) == true else {
            automaticRetry = (session.playbackSessionId, read.quality)
            return false
        }
        let pending = pendingStarts[attempt]
        // Like a missing Atmos mix, only the representation failed. Recording
        // the track error here would finalize the listen and skip the entry.
        _ = record(.failedBeforeStart(attemptID: .init(attempt), error: .transport), awaitingRouteRecovery: true)
        let retry = queueClient.retryCurrentWithoutMix(failedAttemptId: attempt,
            resumePositionMilliseconds: pending?.resumePositionMilliseconds ?? -1,
            shouldAutoPlay: routePlaybackWanted)
        guard let directive = retry.startDirective else { publish(retry); return true }
        committedQuality = (session.playbackSessionId, .original)
        originalOnlySession = session.playbackSessionId
        execute(.stop(commandID: commandID("original-fallback")))
        start(directive, allowsUnavailableServerProbe: true,
              continuingAtBoundary: progressingSessions.contains(session.playbackSessionId))
        return true
    }

    private func noteOpeningTransportFailure(_ attempt: String) {
        guard nextStreamingQuality == .automatic,
              let session = queueClient.snapshot().snapshot?.currentSession, session.attemptId == attempt,
              committedQuality?.session != session.playbackSessionId else { return }
        automaticRetry = (session.playbackSessionId, .kbps256)
    }

    /// A start that failed before the engine had it. Its transition can already be a skip past
    /// that entry (spec §12.12). A route failure can instead leave the same song waiting or paused.
    /// The recursion through `start` is bounded by the core's chain guard.
    private func recordStartFailure(attemptId: String, errorKind: String) {
        defer { settleAtmosSwitchNext() }
        failedWhilePlaying = routePlaybackWanted ? attemptId : nil
        artworkFetchGate?.end(id: attemptId)
        Self.log.notice("start failed kind=\(Self.closedFailureKind(errorKind), privacy: .public)")
        if errorKind == "transport" || errorKind == "timeout" { noteOpeningTransportFailure(attemptId) }
        let recoveryError: DulcetPlaybackFailure = errorKind == "tlsUntrusted" ? .tlsUntrusted : .transport
        let recoverable = ["transport", "timeout", "tlsUntrusted"].contains(errorKind) &&
            canRecoverRoute(attemptID: attemptId, error: recoveryError)
        let unavailableOffset = (heldRouteFailureAttempt != nil || stereoReplacementAttempt == attemptId)
            && errorKind.hasPrefix("capabilityUnsupported:")
        if unavailableOffset { heldRouteFailureAttempt = attemptId; routePlaybackWanted = false; pausedRouteAttempt = nil }
        let keepsSong = ["transport", "timeout", "tlsUntrusted"].contains(errorKind) && keepsChosenSong(attemptId)
        let transition = (recoverable || unavailableOffset || keepsSong)
            ? queueClient.recordRouteFailedBeforeStart(attemptId: attemptId, errorKind: errorKind)
            : queueClient.recordFailedBeforeStart(attemptId: attemptId, errorKind: errorKind)
        if recoverable {
            heldRouteFailureAttempt = attemptId
            scheduleRouteRecovery(attemptID: attemptId, error: recoveryError)
            if routeRecoveryTask == nil, pausedRouteAttempt != attemptId {
                engine.withdrawPausedSelection(for: .init(attemptId))
            }
            presentWaitingEntry()
            if routePlaybackWanted { publishPreparing() }
            else { publish(transition) }
            return
        }
        if ["transport", "timeout", "tlsUntrusted"].contains(errorKind) {
            if hasExhaustedRecoveryEpisodesForCurrentEntry() {
                retryLimitReachedForCurrentTrack = true
            }
            routePlaybackWanted = false
            resetRouteRecoveryClock()
            askWhetherServerAnswers()
        }
        // The server didn't take this account: one look at the connection says why, in the account.
        if errorKind == "authentication" { onPlaybackGaveUpOnServer?() }
        noteSkippedAfterFailure(transition)
        if transition.errorKind == nil, let directive = transition.startDirective {
            start(directive, presentsPausedSelection: directive.shouldAutoPlay == false)
        } else {
            engine.withdrawPausedSelection(for: .init(attemptId))
            // The song before it may still sound, and the screen and Pause are already about this one.
            if transition.errorKind == nil { execute(.stop(commandID: commandID("start-failed"))) }
            publishFailure()
        }
    }

    private func resetRouteRecovery() {
        resetRouteRecoveryClock()
        heldRouteFailureAttempt = nil
    }

    private func resetRouteRecoveryClock() {
        routeRecoveryTask?.cancel(); routeRecoveryTask = nil
        routeRecoveryBegan = nil; routeRecoveryDelayMilliseconds = 2_000
        routeRecoveryError = .transport
        pausedRouteAttempt = nil
    }

    private func effectiveRouteRecoveryBudgetMilliseconds(for error: DulcetPlaybackFailure) -> Int64 {
        if error == .tlsUntrusted {
            return min(routeRecoveryBudgetMilliseconds, Self.tlsRecoveryBudgetMilliseconds)
        }
        return routeRecoveryBudgetMilliseconds
    }

    private func routeRecoveryElapsedMilliseconds() -> Int64 {
        guard let began = routeRecoveryBegan else { return 0 }
        let elapsed = began.duration(to: routeRecoveryNow()).components
        return max(0, elapsed.seconds * 1_000 + elapsed.attoseconds / 1_000_000_000_000_000)
    }

    private func currentQueueEntryIDForSession() -> String? {
        queueClient.snapshot().snapshot?.currentSession?.queueEntryId
    }

    private func clearCurrentEntryRecoveryBudget() {
        if let session = queueClient.snapshot().snapshot?.currentSession {
            automaticRecoveryEpisodesByEntry[session.queueEntryId] = nil
            recoveryConfirmBaselineByEntry[session.queueEntryId] = nil
            let itemID = DulcetProviderItemID(providerInstanceID: session.providerInstanceId, rawID: session.rawId)
            automaticPreloadFailuresByItem[itemID] = nil
        }
        routeRecoveryRestarts = nil
        retryLimitReachedForCurrentTrack = false
    }

    private func noteRecoveryProgress(
        attemptID: DulcetPlaybackAttemptID,
        mediaPosition: TimeInterval,
        entryID: String,
        beganProgress: Bool
    ) {
        guard let baseline = recoveryConfirmBaselineByEntry[entryID] else { return }
        let positionMs = absoluteMediaMilliseconds(mediaPosition, attemptID: attemptID)
        if positionMs - baseline >= Self.sustainedRecoveryProgressMilliseconds {
            automaticRecoveryEpisodesByEntry[entryID] = nil
            recoveryConfirmBaselineByEntry[entryID] = nil
        } else if beganProgress,
                  currentPlanIsTranscoded,
                  serverOffsetAttempt?.id != attemptID.rawValue,
                  positionMs < baseline {
            // A zero-offset transcoded restart replays from 0 rather than the failed checkpoint;
            // measure sustained audio delivery from where this restarted attempt began progressing.
            recoveryConfirmBaselineByEntry[entryID] = positionMs
        }
    }

    private func hasExhaustedRecoveryEpisodesForCurrentEntry() -> Bool {
        guard let entryID = currentQueueEntryIDForSession() else { return false }
        return automaticRecoveryEpisodesByEntry[entryID, default: 0] >= maxAutomaticStreamRefetches
    }

    /// A song somebody tapped, and its server is gone before it sounded: it stays, with Try Again. Another one would answer
    /// the tap with a song nobody picked.
    private func keepsChosenSong(_ attemptID: String) -> Bool {
        guard let chosenSong, let session = queueClient.snapshot().snapshot?.currentSession else { return false }
        return session.playbackSessionId == chosenSong && session.attemptId == attemptID
    }

    /// Whether a transport failure is recovered automatically: the current entry starts again at
    /// its confirmed position once the network answers (spec §12.9), the way Music carries on
    /// after a dropout. An enrolled account may also move to another admitted route. Every other
    /// account -- one address, plain http on a home network among them -- recovers a song that
    /// had begun playing, its naturally reached successor (including a failed metadata read), a
    /// song that Next or Previous went to while the music played,
    /// a person's retry and a recovery already under way. A first explicit start on a single address reports its
    /// failure normally. A certificate failure only recovers where another route exists.
    private func canRecoverRoute(attemptID: String, error: DulcetPlaybackFailure, afterProgress: Bool = false) -> Bool {
        guard let wireClient else { return false }
        let enrolled = routeRecoveryConnectionsEnrolledOverride ?? wireClient.connectionsEnrolled
        let continuingQueue = routePlaybackWanted && boundaryTransportRecoveryAttempt == attemptID
        let recoverable = enrolled ? (error == .transport || error == .tlsUntrusted)
            : error == .transport && (afterProgress || continuingQueue || heldRouteFailureAttempt != nil)
        let allowedByEpisodeCap = routeRecoveryBegan != nil || !hasExhaustedRecoveryEpisodesForCurrentEntry()
        let withinBudget = routeRecoveryElapsedMilliseconds() < effectiveRouteRecoveryBudgetMilliseconds(for: error)
        return recoverable && hasIdentityAuthority &&
            queueClient.snapshot().snapshot?.currentSession?.attemptId == attemptID &&
            withinBudget &&
            allowedByEpisodeCap
    }

    private func expireRouteRecovery(attemptID: String) {
        routePlaybackWanted = false
        routeRecoveryBegan = nil; routeRecoveryDelayMilliseconds = 2_000
        routeRecoveryError = .transport
        askWhetherServerAnswers()
        engine.withdrawPausedSelection(for: .init(attemptID))
        publishFailure()
    }

    private func scheduleRouteRecovery(
        attemptID: String,
        error: DulcetPlaybackFailure,
        immediately: Bool = false,
        countingAttempt: Bool = true
    ) {
        guard routePlaybackWanted, routeRecoveryTask == nil, let client = wireClient else { return }
        let startingNewEpisode = routeRecoveryBegan == nil
        if countingAttempt, startingNewEpisode, let entryID = currentQueueEntryIDForSession() {
            let nextCount = automaticRecoveryEpisodesByEntry[entryID, default: 0] + 1
            if nextCount > maxAutomaticStreamRefetches {
                retryLimitReachedForCurrentTrack = true
                routePlaybackWanted = false
                engine.withdrawPausedSelection(for: .init(attemptID))
                publishFailure()
                return
            }
            let failedAt = routeRecoveryFailedAtMilliseconds
            let restarts = if let previous = routeRecoveryRestarts, previous.queueEntryID == entryID,
                failedAt - previous.failedAtMilliseconds <= 30_000 { previous.count + 1 } else { 1 }
            if restarts > Self.routeRecoveryRestartLimit {
                retryLimitReachedForCurrentTrack = true
                routePlaybackWanted = false
                engine.withdrawPausedSelection(for: .init(attemptID))
                publishFailure()
                return
            }
            routeRecoveryRestarts = (entryID, restarts, failedAt)
            automaticRecoveryEpisodesByEntry[entryID] = nextCount
            recoveryConfirmBaselineByEntry[entryID] = failedAt
        }
        if startingNewEpisode {
            routeRecoveryBegan = routeRecoveryNow()
            routeRecoveryError = error
            if error == .transport { onPlaybackTransportRecovery?() }
        } else if error == .tlsUntrusted {
            routeRecoveryError = .tlsUntrusted
        }
        let elapsed = routeRecoveryElapsedMilliseconds()
        let budget = effectiveRouteRecoveryBudgetMilliseconds(for: error)
        let remaining = budget - elapsed
        let scheduled = client.routeRecoveryRetryDelay(errorKind: error.coreName,
            elapsedMilliseconds: elapsed, previousDelayMilliseconds: routeRecoveryDelayMilliseconds)
        var delay: Int64
        if budget <= Self.tlsRecoveryBudgetMilliseconds {
            // Bounded 60 s schedule (TLS/certificate failures or tests pinning a short budget):
            // follow core's backoff and refuse once the budget is spent.
            delay = immediately && scheduled >= 0 ? 0 : scheduled
            if delay < 0, remaining > 2_000 { delay = immediately ? 0 : remaining - 1_000 }
        } else if remaining <= 0 {
            delay = -1
        } else if immediately {
            delay = 0
        } else {
            // Prolonged transport-outage ride-out (spec §12.9): ramp through core's schedule
            // (2, 4, 8 s), probe every 15 s through 10 minutes, then back off to 60 s probes
            // until the 30-minute ceiling.
            let steadyInterval: Int64 = elapsed >= Self.routeRecoverySlowProbeAfterMilliseconds
                ? Self.routeRecoverySlowProbeIntervalMilliseconds
                : 15_000
            let candidate: Int64 = (scheduled >= 0 && scheduled < steadyInterval) ? scheduled : steadyInterval
            delay = min(candidate, remaining)
        }
        // Leave time for the last probe to wake before the deadline.
        if delay == remaining, remaining > 1_000 { delay -= 1_000 }
        Self.log.notice("retry schedule delay_ms=\(delay, privacy: .public) elapsed_ms=\(elapsed, privacy: .public) remaining_ms=\(remaining, privacy: .public) network=\(self.networkAvailable, privacy: .public) server=\(self.serverAvailable, privacy: .public)")
        guard delay >= 0, remaining > 0 else { return expireRouteRecovery(attemptID: attemptID) }
        routeRecoveryDelayMilliseconds = min(30_000, routeRecoveryDelayMilliseconds * 2)
        let binding = mediaBindingGeneration
        routeRecoveryTask = Task { @MainActor [weak self] in
            do { try await self?.routeRecoverySleep(delay) } catch { return }
            guard let self, !Task.isCancelled, mediaBindingGeneration == binding else { return }
            routeRecoveryTask = nil
            guard routePlaybackWanted, hasIdentityAuthority, wireClient != nil,
                  queueClient.snapshot().snapshot?.currentSession?.attemptId == attemptID else {
                engine.withdrawPausedSelection(for: .init(attemptID))
                return
            }
            guard routeRecoveryElapsedMilliseconds() <= effectiveRouteRecoveryBudgetMilliseconds(for: error) else {
                return expireRouteRecovery(attemptID: attemptID)
            }
            guard networkAvailable else {
                scheduleRouteRecovery(attemptID: attemptID, error: error, countingAttempt: false)
                return
            }
            Self.log.notice("retry begin position_ms=\(self.routeRecoveryFailedAtMilliseconds, privacy: .public)")
            let transition = queueClient.retryCurrentForRouteRecovery(shouldAutoPlay: routePlaybackWanted)
            guard transition.errorKind == nil, let directive = transition.startDirective else {
                routePlaybackWanted = false
                engine.withdrawPausedSelection(for: .init(attemptID))
                publish(transition)
                return
            }
            if let directive = transition.startDirective, directive.shouldAutoPlay {
                artworkFetchGate?.beginOpening(id: directive.attemptId)
            }
            publishPreparing()
            attemptStartedByRecovery = directive.attemptId
            start(directive, allowsUnavailableServerProbe: true, preservingRouteRecovery: true)
        }
    }

    private func updateArtworkFetchGate(for event: DulcetPlaybackEvent, isCurrent: Bool) {
        guard let artworkFetchGate else { return }
        switch event {
        case let .ready(attemptID, _, _),
             let .playbackProgressBegan(attemptID, _, _),
             let .positionChanged(attemptID, _, _),
             let .bufferingEnded(attemptID, _):
            let id = attemptID.rawValue
            guard isCurrent else { return artworkFetchGate.end(id: id) }
            // The player can call a song playing before it is ready. Until then it leaves nothing of the link.
            if case .ready = event {} else if pendingStarts[id] != nil { return }
            artworkFetchGate.note(routePlaybackWanted && currentRemoteAttemptID == id ? engine.linkRoom : .all, for: id)
        case let .failedBeforeStart(attemptID, _),
             let .failedAfterPartial(attemptID, _, _),
             let .skipped(attemptID, _, _),
             let .endedNaturally(attemptID, _),
             let .engineTornDown(attemptID, _),
             let .paused(attemptID, _):
            if isCurrent { artworkFetchGate.note(.all, for: attemptID.rawValue) } else { artworkFetchGate.end(id: attemptID.rawValue) }
        case let .attemptReplaced(oldAttemptID, _):
            artworkFetchGate.end(id: oldAttemptID.rawValue)
        case let .advancedToPreloaded(oldAttemptID, _):
            artworkFetchGate.advanced(from: oldAttemptID.rawValue)
        case let .buffering(attemptID, _):
            let id = attemptID.rawValue
            guard isCurrent, routePlaybackWanted, currentRemoteAttemptID == id,
                  pendingStarts[id] == nil else { return }
            artworkFetchGate.beginStall(id: id)
        default:
            break
        }
    }

    /// The Atmos start did not come through (spec §29.4): the server has no mix after all (error
    /// 70), a local mix failed, or a stream-cache copy was held back. The same song plays again in
    /// stereo -- the copy when there is one -- in the same listen, from where the Atmos start was
    /// to start; a Pause during that start holds. The core is told of a route failure, which keeps
    /// the queue on this song instead of skipping it as a missing one.
    private func fallBackToStereo(_ item: DulcetProviderItemID, attemptID: DulcetPlaybackAttemptID, mixIsMissing: Bool) {
        if mixIsMissing { missingMixItems.insert(item) } else { stereoOnceItems.insert(item) }
        atmosAttempt = nil
        atmosHeldCache = nil
        let pending = pendingStarts.removeValue(forKey: attemptID.rawValue)
        Self.log.notice("atmos start fell back to stereo missing=\(mixIsMissing, privacy: .public)")
        _ = record(.failedBeforeStart(attemptID: attemptID, error: .transport), awaitingRouteRecovery: true)
        let transition = queueClient.retryCurrentWithoutMix(
            failedAttemptId: attemptID.rawValue,
            resumePositionMilliseconds: pending?.resumePositionMilliseconds ?? -1,
            shouldAutoPlay: routePlaybackWanted
        )
        guard transition.errorKind == nil, let directive = transition.startDirective else {
            publish(transition)
            return
        }
        stereoReplacementAttempt = directive.attemptId
        start(directive, allowsUnavailableServerProbe: true)
    }

    private func publishUnavailable() {
        emitPresentation(.unavailable)
    }

    private func publishPreparing() {
        // Naming a restored track is independent of preparing its resource. A paused saved
        // selection stays visible while the download index or decoder catches up.
        if let snapshot = queueClient.snapshot().snapshot, let session = snapshot.currentSession,
           (restoredPausedSessions.contains(session.playbackSessionId) || attemptAwaitingLocalMedia == session.attemptId) {
            publishWithoutSession(snapshot)
            return
        }
        // The queue already knows the entry it moved to, so name it now -- title, artwork, its
        // place in the queue -- as the system player does, and let the audio catch up. Publishing
        // nothing here put "Loading…" and a blank cover in the bar on every skip (OBSERVED on an
        // iPhone, 2026-11-24). The phase reads as buffering, a cue surfaces show only once it
        // lasts; Play/Pause follows what the person asked for.
        if let snapshot = queueClient.snapshot().snapshot, let session = snapshot.currentSession,
           let current = catalog[DulcetProviderItemID(
               providerInstanceID: session.providerInstanceId,
               rawID: session.rawId
           )] {
            emitPresentation(.init(
                status: .ready,
                nowPlaying: nowPlaying(
                    current: current,
                    session: session,
                    snapshot: snapshot,
                    phase: routePlaybackWanted ? .buffering : .paused,
                    isPlaying: routePlaybackWanted,
                    progressBegan: false
                )
            ))
            return
        }
        emitPresentation(.init(status: .preparing, nowPlaying: nil))
    }

    private func publishFailure() {
        emitPresentation(.init(
            status: .failed,
            nowPlaying: nil,
            failure: failedEntry()
        ))
    }

    /// The entry a failure belongs to: the queue's current session, when that session is the
    /// one that failed. Anything else -- a queue operation refused, no account -- is a failure
    /// with no entry to name, skip past or retry, and says so rather than guessing.
    private func failedEntry() -> DulcetFailedPlayback {
        guard account != nil,
              let snapshot = queueClient.snapshot().snapshot,
              snapshot.currentSession?.phase == Self.failedPhase else { return .undescribed }
        let index = Int(snapshot.currentIndex)
        guard snapshot.entries.indices.contains(index) else { return .undescribed }
        let entry = snapshot.entries[index]
        return DulcetFailedPlayback(
            track: catalog[DulcetProviderItemID(
                providerInstanceID: entry.providerInstanceId,
                rawID: entry.rawId
            )],
            // The core's answer (spec §12.12), published with the queue, so the shell never
            // computes a second one. Skip asks it forward; an automatic skip asks the same core
            // function in its direction of travel.
            canSkip: snapshot.canSkipPastCurrent,
            canRetry: true,
            stoppedPartway: snapshot.currentSession?.failure == "afterPartial",
            retryLimitReached: retryLimitReachedForCurrentTrack,
            queueEntryID: entry.queueEntryId,
            attemptID: snapshot.currentSession?.attemptId,
            serverCode: serverFailure?.attempt == snapshot.currentSession?.attemptId ? serverFailure?.code : nil
        )
    }

    /// Starts the selected song. One that isn't on this device, with nobody to get it from, begins no session: then this says so.
    private func startSelected(_ transition: ApplePlaybackQueueTransitionDto, in snapshot: ApplePlaybackQueueSnapshotDto) {
        guard transition.startDirective == nil, snapshot.entries.indices.contains(Int(snapshot.currentIndex)) else {
            return start(transition.startDirective)
        }
        let entry = snapshot.entries[Int(snapshot.currentIndex)]
        emitPresentation(.init(status: .failed, nowPlaying: nil, failure: DulcetFailedPlayback(
            track: catalog[DulcetProviderItemID(providerInstanceID: entry.providerInstanceId, rawID: entry.rawId)],
            canSkip: snapshot.canSkipPastCurrent, canRetry: true, queueEntryID: entry.queueEntryId)))
    }

    private func handleRemoteCommand(_ command: DulcetRemotePlaybackCommand) -> Bool {
        if autoplayWait?.session.playbackSessionId == command.sessionID.rawValue {
            switch command {
            case .pause, .toggle:
                onRemotePlaybackChoice?()
                stopWaitingForAutoplay()
            case .play:
                onRemotePlaybackChoice?()
                send(.play)
            default: return false
            }
            return true
        }
        guard queueClient.acceptsCommand(
            playbackSessionId: command.sessionID.rawValue,
            requiresSeekable: {
                if case .seek = command { return true }
                return false
            }()
        ) else { return false }
        let intent: DulcetPlaybackControlIntent
        switch command {
        case .play: intent = .play
        case .pause: intent = .pause
        case .toggle: intent = .toggle
        case .next: intent = .next
        case .previous:
            guard let session = queueClient.snapshot().snapshot?.currentSession,
                  previousAction(for: session) != "none" else { return false }
            intent = .previous
        case let .seek(_, position):
            send(.seek(.milliseconds(position.playbackMilliseconds)))
            return true
        case .rating, .favourite:
            return false
        }
        onRemotePlaybackChoice?()
        send(intent)
        return true
    }

    // The drag preview ends synchronously. Keep its target through queued samples and
    // metadata updates without crediting unconfirmed time to the listen.
    private var pendingSeek: (attemptID: String, commandID: DulcetPlaybackCommandID, target: Int64)?
    /// The last jump until the engine has reported where it landed. That report and the command's
    /// outcome reach the main actor separately, so the outcome alone does not prove the core has it.
    private var unreportedJump: (attemptID: String, commandID: DulcetPlaybackCommandID, target: Int64)?
    /// The attempt that jumped and has not been heard at its new place yet.
    private var jumpWithoutMusic: String?

    private func seek(to position: Duration, session: ApplePlaybackCoreSessionDto) {
        goOnWithOriginal()
        let command = commandID("seek")
        pendingSeek = (session.attemptId, command, position.playbackMilliseconds)
        unreportedJump = (session.attemptId, command, position.playbackMilliseconds)
        jumpWithoutMusic = session.attemptId
        publish(queueClient.snapshot())
        // The engine emits the position result first. Only the command outcome identifies
        // which drag ended when two consecutive seeks have the same destination.
        execute(.seek(commandID: command, position: position.playbackTimeInterval)) { [weak self] outcome in
            guard let self, pendingSeek?.commandID == command else { return }
            pendingSeek = nil
            if case .rejected = outcome, unreportedJump?.commandID == command {
                unreportedJump = nil
                if leaveMix(for: position.playbackMilliseconds, session: session) { return }
            }
            publish(queueClient.snapshot())
            settleAtmosSwitchNext()
        }
    }

    private func pendingTarget(for session: ApplePlaybackCoreSessionDto) -> Int64? {
        pendingSeek?.attemptID == session.attemptId ? pendingSeek?.target : nil
    }

    private func previousAction(for session: ApplePlaybackCoreSessionDto) -> String {
        queueClient.previousAction(playbackSessionId: session.playbackSessionId,
            pendingPositionMilliseconds: pendingTarget(for: session) ?? -1)
    }

    private func updateRemoteCapabilities(_ snapshot: ApplePlaybackQueueSnapshotDto) {
        guard let session = snapshot.currentSession else { return }
        engine.updateRemoteCommandCapabilities(remoteCapabilities(snapshot, session: session),
                                               for: .init(session.playbackSessionId))
    }

    private func remoteCapabilities(_ snapshot: ApplePlaybackQueueSnapshotDto,
                                    session: ApplePlaybackCoreSessionDto) -> DulcetRemoteCommandCapabilities {
        .init(seekableAttempt: session.seekability.presentationSeekability == .seekable ? .init(session.attemptId) : nil,
              allowsNext: hasEntryAfterCurrent(snapshot), allowsPrevious: previousAction(for: session) != "none")
    }

    private func commandID(_ purpose: String) -> DulcetPlaybackCommandID {
        DulcetPlaybackCommandID("\(purpose)-\(UUID().uuidString)")
    }

    /// The wire name of the core's `PlaybackAttemptPhase.Failed`: the facade sends the enum
    /// case's own name, and tools/verify-playback-phase-parity holds the phase switch in
    /// `publish` to the enum. Decisions outside that switch read the name from here.
    private static let failedPhase = "Failed"
    /// The wire name of `PlaybackAttemptPhase.Stopped`: a stop, or a natural end (the core tells
    /// them apart). Named from the enum as `failedPhase` is. (A teardown leaves no session.)
    private static let stoppedPhase = "Stopped"
    /// The wire name of `PlaybackAttemptPhase.Buffering`: ready or playing, and waiting for data.
    private static let bufferingPhase = "Buffering"
    private static let progressingPhase = "Progressing"

    private static let defaultBusyBackoff: TimeInterval = 5
    private static let minimumBusyBackoff: TimeInterval = 1

    private static func closedFailureKind(_ value: String?) -> String {
        DulcetPlaybackFailure(coreKind: value).coreName
    }

    private func atmosPlaying(_ attemptID: String) -> Bool {
        atmosAttempt?.attemptID == attemptID && atmosAttempt?.ready == true
    }

    private static let deviceProfile = PlaybackDeviceProfile(
        name: "Dulcet Apple",
        platform: {
#if os(macOS)
            "macOS"
#elseif os(iOS)
            "iOS"
#else
            "tvOS"
#endif
        }(),
        maxAudioBitrate: 1_536_000,
        maxTranscodingAudioBitrate: 320_000,
        directPlayProfiles: [
            DirectPlayAudioProfile(
                containers: [.mp3, .mp4, .wav, .flac, .ogg, .adtsaac],
                // E-AC-3 is a Dolby Atmos mix's codec (§29.4): listed so no decision turns one into MP3.
                audioCodecs: ["mp3", "aac", "alac", "flac", "opus", "vorbis", "pcm", "eac3"],
                protocols: ["http"],
                maxAudioChannels: 8
            ),
        ],
        transcodingProfiles: [
            TranscodingAudioProfile(
                container: .mp3,
                audioCodec: "mp3",
                protocol: "http",
                maxAudioChannels: 2
            ),
        ]
    )
}

private struct PendingStart {
    var restoringPosition = false
    let resumePositionMilliseconds: Int64
    /// The engine was handed this start playing (`handOver`), so it sounds without waiting for
    /// the autoplay after Ready, and a Pause while it opens must reach the engine.
    var engineAutoplays = false
    /// The engine was given this start's media, playing or not, so a Play can reach it there.
    var isInEngine = false
}

private final class DulcetCoreRemoteCommandBridge: DulcetRemotePlaybackCommandRouting,
    @unchecked Sendable {
    private let handler: @MainActor (DulcetRemotePlaybackCommand) -> Bool

    init(handler: @escaping @MainActor (DulcetRemotePlaybackCommand) -> Bool) {
        self.handler = handler
    }

    func handleRemotePlaybackCommand(_ command: DulcetRemotePlaybackCommand) -> Bool {
        if Thread.isMainThread {
            return MainActor.assumeIsolated { handler(command) }
        }
        return DispatchQueue.main.sync {
            MainActor.assumeIsolated { handler(command) }
        }
    }
}

private extension Duration {
    var playbackMilliseconds: Int64 {
        let parts = components
        let fractional = Double(parts.attoseconds) / 1_000_000_000_000_000
        return max(0, Int64((Double(parts.seconds) * 1_000 + fractional).rounded()))
    }

    var playbackTimeInterval: TimeInterval {
        TimeInterval(playbackMilliseconds) / 1_000
    }
}

private extension TimeInterval {
    var playbackMilliseconds: Int64 {
        guard isFinite else { return 0 }
        return max(0, Int64((self * 1_000).rounded()))
    }
}

private extension DulcetAudioContainer {
    var coreContainer: AudioContainer {
        switch self {
        case .mp3: .mp3
        case .mp4: .mp4
        case .wav: .wav
        case .flac: .flac
        case .ogg: .ogg
        case .adtsAAC: .adtsaac
        case .other: .other
        }
    }
}

private extension DulcetPlaybackSeekability {
    var coreName: String {
        switch self {
        case .seekable: "seekable"
        case .notSeekable: "notSeekable"
        case .unknown: "unknown"
        }
    }
}

private extension String {
    var presentationSeekability: DulcetPlaybackSeekability {
        switch self {
        case "Seekable": .seekable
        case "NotSeekable": .notSeekable
        default: .unknown
        }
    }
}

private extension DulcetPlaybackSkipReason {
    var coreName: String {
        switch self {
        case .user: "user"
        case .autoAdvance: "autoAdvance"
        case .queueReplacement: "queueReplacement"
        }
    }
}

private extension DulcetPlaybackRouteKind {
    var coreName: String {
        switch self {
        case .builtIn: "builtIn"
        case .wired: "wired"
        case .bluetooth: "bluetooth"
        case .hdmi: "hdmi"
        case .remote: "remote"
        case .unknown: "unknown"
        }
    }
}

private extension DulcetPlaybackEngineTeardownReason {
    var coreName: String {
        switch self {
        case .backgroundLimit: "backgroundLimit"
        case .lifecycle: "lifecycle"
        case .systemReclaimed: "systemReclaimed"
        case .released: "released"
        case .unknown: "unknown"
        }
    }
}

private extension DulcetPlaybackSourceRefreshReason {
    var coreName: String {
        switch self {
        case .unauthorized: "unauthorized"
        case .expired: "expired"
        case .validationFailed: "validationFailed"
        }
    }
}

private extension DulcetPlaybackObservationStatus {
    var coreName: String {
        switch self {
        case .preparing: "preparing"
        case .ready: "ready"
        case .progressing: "progressing"
        case .buffering: "buffering"
        case .paused: "paused"
        case .stopped: "stopped"
        case .failed: "failed"
        }
    }
}

// The same metadata copy serves screen publications and a queue restored before any screen
// opens its reader. It lives with playback so the standalone integration host also uses it.
extension DulcetReaderItem {
    nonisolated init?(core item: AppleLibraryReaderItem) {
        self.init(
            kind: item.kind,
            providerInstanceID: item.providerInstanceId,
            rawID: item.rawId,
            title: item.title,
            artistName: item.artistName,
            artistRawID: item.artistRawId,
            albumTitle: item.albumTitle,
            albumRawID: item.albumRawId,
            year: item.year?.intValue,
            genre: item.genre,
            durationMilliseconds: item.durationMilliseconds?.int64Value,
            songCount: item.songCount?.intValue,
            albumCount: item.albumCount?.intValue,
            discNumber: item.discNumber?.intValue,
            trackNumber: item.trackNumber?.intValue,
            sourceContainer: item.sourceContainer,
            artworkKey: item.artworkKey,
            owner: item.owner,
            favourite: item.favourite?.boolValue,
            rating: item.rating?.intValue,
            playCount: item.playCount?.int64Value,
            playability: item.playability,
            detailComplete: item.detailComplete,
            metadataMissing: item.metadataMissing,
            editable: item.editable,
            pendingChanges: item.pendingChanges,
            local: item.local,
            comment: item.comment,
            isPublic: item.isPublic?.boolValue,
            originalReleaseDate: item.originalReleaseDate,
            releaseTypes: item.releaseTypes.split(separator: ",").map(String.init),
            discographyGroup: item.discographyGroup,
            releaseDate: item.releaseDate,
            hasAtmosMix: item.atmos,
            trackGainDb: item.trackGainDb?.doubleValue,
            trackPeak: item.trackPeak?.doubleValue,
            lastPlayed: item.playedAtMilliseconds.map { Date(timeIntervalSince1970: $0.doubleValue / 1_000) },
            streamed: DulcetStreamedSong(service: item.service, isrc: item.isrc, mayPreload: item.mayPreload),
            standing: item.kind == "playlist" ? DulcetPlaylistStanding(
                ownerName: item.ownerName, isOwn: item.own, inMyLibrary: item.inMyLibrary, inServerLibrary: item.inServerLibrary,
                isKeepable: item.keepable, mayRename: item.mayRename, mayPublish: item.mayPublish, mayDelete: item.mayDelete,
                people: Int(item.people),
                named: stride(from: 0, to: item.peopleNames.count - item.peopleNames.count % 3, by: 3).map {
                    DulcetPerson(id: item.peopleNames[$0], name: item.peopleNames[$0 + 1], isMe: item.peopleNames[$0 + 2] == "me")
                },
                isNew: item.isNew, isSmart: item.smart, mayEditRules: item.mayEditRules
            ) : nil,
            covers: DulcetReaderItem.covers(ofSongs: item.covers, on: item.providerInstanceId),
            addedBy: item.addedByMe || !item.addedByName.isEmpty
                ? DulcetPerson(id: item.addedById, name: item.addedByName, isMe: item.addedByMe) : nil,
            playlistEntryKey: item.playlistEntryKey
        )
    }

}

private extension DulcetArtworkFetchOutcome {
    /// The fetch answered at the system size it was asked for, or larger; not a smaller copy.
    var isSystemSize: Bool {
        switch self {
        case .loaded: true
        case let .loadedFromOtherSize(_, bucket): bucket.rawValue >= DulcetArtworkSizeBucket.pixels512.rawValue
        case .unavailable, .failed, .cancelled: false
        }
    }
}
