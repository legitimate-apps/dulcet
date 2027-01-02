import AVFoundation
import Foundation
import OSLog
import os
#if !os(tvOS)
import DulcetDSP
#endif

/// The server's ReplayGain reference is -18 LUFS. Aim at -16, attenuating only.
/// A missing gain is distinct from a measured song that needs unity.
public enum DulcetSoundCheck {
    public static func gain(
        enabled: Bool, trackGainDb: Double?, trackPeak: Double?, isAtmos: Bool
    ) -> Float? {
        guard enabled, !isAtmos, let trackGainDb, (-40...40).contains(trackGainDb) else { return nil }
        let target = pow(10.0, max(-20, min(0, trackGainDb + 2)) / 20)
        guard let trackPeak, trackPeak > 1, trackPeak <= 10 else { return Float(target) }
        return Float(min(target, 1 / trackPeak))
    }
}

enum DulcetAVPlayerEngineQueueLiveness: Sendable {
    case responsive(turnaroundSeconds: TimeInterval)
    case notResponsive(waitedSeconds: TimeInterval)

    var diagnosticDescription: String {
        switch self {
        case let .responsive(turnaroundSeconds):
            "engine queue responsive; turnaround_seconds=\(Self.format(turnaroundSeconds))"
        case let .notResponsive(waitedSeconds):
            "engine queue not responsive; probe_wait_seconds=\(Self.format(waitedSeconds))"
        }
    }

    private static func format(_ seconds: TimeInterval) -> String {
        String(format: "%.3f", seconds)
    }
}

public final class DulcetAVPlayerEngine: DulcetApplePlaybackEngine, @unchecked Sendable {
    private static let log = Logger(subsystem: "com.legitimateapps.dulcet", category: "PlaybackEngine")
    public static let sampleInterval: TimeInterval = 0.5
    private static let maximumRate: Double = 2
    public static let cadenceMaximum: TimeInterval = 2
    public static let emptyQueueAudioSessionGracePeriod: TimeInterval = 10
    /// How long the system's Now Playing entry and the audio session outlive a `stop`. Every
    /// start -- a skip, a tap on another song -- stops the engine and then prepares the next entry,
    /// and the prepare that follows replaces the entry in place. Withdrawing it at the stop instead
    /// left the iPhone lock screen on "Not Playing" after a paused Next (OBSERVED 2026-11-27). Why is
    /// ASSUMED, not traced on a device: the deactivated session gave up Now Playing, and a paused
    /// prepare plays nothing to take it back.
    static let stopHandoverGracePeriod: TimeInterval = 2
    static let startupRecoveryDelay: TimeInterval = 2
    /// A song on this device, or one a fast server sends, is open before this and needs no silence.
    static let openingSilenceDelay: TimeInterval = 0.15
    /// How long a song that has begun may sit with its time still, while Play is wanted and the
    /// player is not paused, before the stall watchdog acts: first by asking the player to play
    /// again, then, after as long again, by reporting the song as failed so route recovery
    /// restarts it at the confirmed position (spec §12.9). Reads still outstanding belong to the
    /// loader's network-loss retry budget (up to 30 minutes) and keep the watchdog quiet.
    static let stallWatchdogInterval: TimeInterval = 15
    static let startupRecoveryVerdictBudget: TimeInterval = 120

    private let queue: DispatchQueue
    private let queueKey = DispatchSpecificKey<UInt8>()
    private let mediaSamplingQueue: DispatchQueue
    /// The queue AVFoundation hands every resource-loader callback to, separate from the engine
    /// queue so a range request is never held behind item teardown, audio-session activation or a
    /// Now Playing call, and none of those waits behind one. The delegate guards its own state.
    private let resourceLoaderQueue: DispatchQueue
    private var player: AVQueuePlayer
    private let clock: any DulcetAVPlayerEngineClock
    private let usesAVFoundationMediaStack: Bool
    private let discoverAudioTracks: @MainActor @Sendable (AVAsset) async throws -> [AVAssetTrack]
    private let makeCrossfadePlayer: @Sendable (AVPlayerItem) -> AVQueuePlayer
    private let audioSession: any DulcetAudioSessionManaging
    private let audioSessionGracePeriod: TimeInterval
    private let systemMediaControls: any DulcetSystemMediaControlling
    private let openingSilence: (any DulcetOpeningSilencing)?
    private weak var remoteCommandRouter: (any DulcetRemotePlaybackCommandRouting)?
    private var remoteCommandCapabilities: DulcetRemoteCommandCapabilities
    private var listener: DulcetPlaybackEventHandler?
    private var outputLostWithoutItem: (@Sendable () -> Void)?
    private var current: PlayerItemContext? {
        didSet {
            if current !== oldValue {
                settleMetadataRefills()
                room.withLock { $0 = (.ample, 0, 0) }
            }
            if current == nil { change = nil }
        }
    }
    private var handingOver = false
    private var metadataRefills: [(loaderID: UUID, start: PaddedFLAC.MetadataRefill)] = []
    private var preloaded: PlayerItemContext? { didSet { noteHeldPreload() } }
    private let heldPreload = OSAllocatedUnfairLock<(attemptID: DulcetPlaybackAttemptID,
        loader: DulcetAVAssetResourceLoaderDelegate)?>(initialState: nil)
    private let room = OSAllocatedUnfairLock(initialState: (link: DulcetPlaybackLinkRoom.ample, loadedUntil: 0.0, shift: 0.0))
    /// Seconds of the song that plays. With so many of them here the one behind it is read as well, and no longer once
    /// there are only so few.
    public static let plentyInHand: TimeInterval = 14
    private static let littleInHand: TimeInterval = 8
    /// An output that wants a song's beginning in one lot looks this far ahead.
    private static let outputReach: TimeInterval = 20
    private var needsWholeLink = false
    #if !os(tvOS)
    // Immutable tap references cross from MainActor to the engine queue.
    // Only EQSelect's atomic store touches the renderer from this queue.
    private struct TapHandles: @unchecked Sendable {
        let values: [MTAudioProcessingTap]
        init(_ mix: AVAudioMix) { values = mix.inputParameters.compactMap(\.audioTapProcessor) }
    }

    private var equalizer = DulcetEQ.saved()
    private var eqChanges: NSObjectProtocol?

    func selectEQ(_ name: String) {
        enqueue { engine in
            engine.equalizer = DulcetEQ.index(name)
            for case let context? in [engine.current, engine.preloaded, engine.overlap?.context] {
                engine.updateEQ(context)
            }
        }
    }

    private func updateEQ(_ context: PlayerItemContext) {
        guard usesAVFoundationMediaStack, !context.plan.isAtmosRendition,
              context.loadingMix == nil, !context.failureEmitted else { return }
        if !context.taps.isEmpty {
            // Leave this listen's tap in bypass after a fade to Off. Removing
            // the mix would force another AVFoundation reconfiguration.
            for tap in context.taps { EQSelect(tap, Int32(equalizer)) }
        } else if equalizer != 0, context.loadingEQ == nil {
            let item = context.item
            let selection = equalizer
            let gain = context.mixedVolume ?? 1
            let discover = discoverAudioTracks
            context.loadingEQ = Task { @MainActor [weak self, weak context] in
                let tracks = (try? await discover(item.asset)) ?? []
                guard !Task.isCancelled, let context else { return }
                let mix = Self.makeMix(tracks, gain: gain, selection: selection)
                let handles = TapHandles(mix)
                if !handles.values.isEmpty { item.audioMix = mix }
                self?.enqueue { engine in
                    guard context.item === item else { return }
                    context.loadingEQ = nil
                    guard !handles.values.isEmpty else { return }
                    context.mixedVolume = gain
                    context.taps = handles.values
                    for tap in context.taps { EQSelect(tap, Int32(engine.equalizer)) }
                    if context === engine.current {
                        context.leavesAt = nil
                        engine.settleExit()
                    }
                    engine.prepareCrossfadeIncomingIfNeeded()
                }
            }
        }
    }
    #endif

    private var group: ListenGroup?
    /// A player that was in a session ignores Play in the next one (iOS 27), so it is replaced
    /// before the first song after it.
    private var playerWasInGroup = false
    private var rateObserver: NSObjectProtocol?

    private var released = false
    #if DEBUG
    private var lastProgressLog: DulcetMonotonicInstant?
    #endif
    private var desiredRate: Float = 1
    private var masterVolume: Float = 1
    private var gainVerificationGeneration: UInt64 = 0
    private let gainVerificationInterval = DispatchTimeInterval.milliseconds(20)
    private static let gainVerificationAttempts = 100
    private var crossfadeDuration: TimeInterval = 0
    private var overlap: CrossfadeTail?
    /// Crossfade needs an incoming decoder before the native queue chooses to prepare its next
    /// item. This paused player becomes the main player at the boundary; it is never a throwaway.
    private var preparedCrossfadeIncoming: PreparedCrossfadeIncoming?
    /// What one song learns about the link, the next one starts with.
    private let linkPace: DulcetPlaybackLinkPace

    private final class PreparedCrossfadeIncoming: @unchecked Sendable {
        let player: AVQueuePlayer
        let context: PlayerItemContext
        var statusObserver: NSKeyValueObservation?
        var prerollToken: UUID?
        var isPrerolled = false
        var scheduledStart: CMTime?
        var silencingOverrun = false
        var rewinding = false

        init(player: AVQueuePlayer, context: PlayerItemContext) {
            self.player = player
            self.context = context
        }
    }
    private var crossfadeTimeObserver: Any?
    private var crossfadeBoundaryObserver: Any?
    private var crossfadeWindowObserver: Any?
    private var crossfadeWindowStart: TimeInterval?
    private var crossfadeObservationGeneration: UInt64 = 0
    private var crossfadeBoundaryRegistration: UInt64 = 0
    private var crossfadeWindowRegistration: UInt64 = 0
    private var crossfadeStartRequest: UUID?
    private static let crossfadeObservationInterval: TimeInterval = 0.05

    private struct CrossfadeTail {
        let player: AVQueuePlayer
        let context: PlayerItemContext
        let duration: TimeInterval
        var fraction: Float = 0
    }

    /// A change that is being heard. `current` is already the song that comes in, whose file begins with the last
    /// seconds of `before`. Everything told to the owner and the system is still about `before`.
    private struct Change {
        let before: DulcetPlaybackPlan
        let duration: TimeInterval?
        let entrance: DulcetPlaybackEntrance
        /// The queue no longer has the song that comes in: the one before is only played to its end.
        var leadsNowhere = false
    }
    private var change: Change? { didSet { noteHeldPreload() } }

    /// What a Next can go to at once: the preload or, while a change is heard, the song it brings in.
    private func noteHeldPreload() {
        let next = preloaded ?? (change?.leadsNowhere == false ? current : nil)
        let held = next.map { (attemptID: $0.plan.attemptID, loader: $0.loader) }
        heldPreload.withLock { $0 = held }
    }

    /// The change made for the song that plays, while the song it brings in is held.
    private var entrance: DulcetPlaybackEntrance? {
        guard let entrance = preloaded?.plan.entrance, entrance.after == current?.plan.playbackSessionID else { return nil }
        return entrance
    }

    /// Where in the playing file that change begins. A song that came in through a change itself plays from a file
    /// whose time isn't the song's.
    private var exit: TimeInterval? { entrance.map { $0.exitAt - (current?.plan.entrance?.offset ?? 0) } }

    func currentPlayerVolumeForTesting() -> Float {
        var volume: Float = 0
        performOnQueueSynchronously { [self] in volume = player.volume }
        return volume
    }

    func decoderItemsForTesting() -> [AVPlayerItem] {
        var items: [AVPlayerItem] = []
        performOnQueueSynchronously { [self] in items = [current?.item, preloaded?.item].compactMap { $0 } }
        return items
    }

    func currentPlayerRateForTesting() -> Float {
        var rate: Float = 0
        performOnQueueSynchronously { [self] in rate = player.rate }
        return rate
    }

    /// Transport/gain evidence from the actual players, read on the engine queue.
    func crossfadeStateForTesting() -> (incomingRate: Float, outgoingRate: Float,
                                      incomingVolume: Float, outgoingVolume: Float,
                                      outgoingPosition: Double, rampDuration: TimeInterval)? {
        var state: (Float, Float, Float, Float, Double, TimeInterval)?
        performOnQueueSynchronously { [self] in
            guard let overlap else { return }
            state = (player.rate, overlap.player.rate, player.volume, overlap.player.volume,
                     CMTimeGetSeconds(overlap.player.currentTime()), overlap.duration)
        }
        return state
    }
    /// Read-only decoder/ownership evidence. A tapped successor can be scheduled before promotion.
    func preparedCrossfadeStateForTesting() -> (playerIdentity: ObjectIdentifier,
        itemIdentity: ObjectIdentifier, assetIdentity: ObjectIdentifier,
        isReady: Bool, rate: Float, position: Double, loaderURL: URL?)? {
        var state: (ObjectIdentifier, ObjectIdentifier, ObjectIdentifier, Bool, Float, Double, URL?)?
        performOnQueueSynchronously { [self] in
            guard let prepared = preparedCrossfadeIncoming else { return }
            state = (ObjectIdentifier(prepared.player), ObjectIdentifier(prepared.context.item),
                     ObjectIdentifier(prepared.context.item.asset), prepared.isPrerolled,
                     prepared.player.rate, CMTimeGetSeconds(prepared.player.currentTime()),
                     (prepared.context.item.asset as? AVURLAsset)?.url)
        }
        return state
    }

    /// Counts live item-scoped registrations, including any fading tail, on the engine queue.
    func itemNotificationObserverCountForTesting() -> Int {
        var count = 0
        performOnQueueSynchronously { [self] in
            var visited: Set<ObjectIdentifier> = []
            for context in [current, preloaded, overlap?.context, preparedCrossfadeIncoming?.context].compactMap({ $0 }) {
                if visited.insert(ObjectIdentifier(context)).inserted {
                    count += context.notificationObservers.count
                }
            }
        }
        return count
    }

    func currentPlayerIdentityForTesting() -> ObjectIdentifier {
        var identity: ObjectIdentifier!
        performOnQueueSynchronously { [self] in identity = ObjectIdentifier(player) }
        return identity
    }

    func currentItemIdentityForTesting() -> ObjectIdentifier? {
        var identity: ObjectIdentifier?
        performOnQueueSynchronously { [self] in identity = current.map { ObjectIdentifier($0.item) } }
        return identity
    }

    func currentAssetIdentityForTesting() -> ObjectIdentifier? {
        var identity: ObjectIdentifier?
        performOnQueueSynchronously { [self] in identity = current.map { ObjectIdentifier($0.item.asset) } }
        return identity
    }

    /// Runs `command` in the same engine-queue turn that finds an overlap active, so a test cannot
    /// mistake a tail that ended on its own for one the command disposed. Returns false, without
    /// running the command, when no overlap is active.
    func executeDuringOverlapForTesting(
        _ command: DulcetPlaybackCommand,
        completion: @escaping DulcetPlaybackCommandCompletion
    ) -> Bool {
        var ran = false
        performOnQueueSynchronously { [self] in
            guard overlap != nil else { return }
            ran = true
            executeOnQueue(command, completion: completion)
        }
        return ran
    }
    private var playerObservers: [NSKeyValueObservation] = []
    private var notificationObservers: [NSObjectProtocol] = []
    private var cancelSampler: (@Sendable () -> Void)?
    private var cancelAudioSessionGrace: (@Sendable () -> Void)?
    private var activeAudioSessionID: DulcetPlaybackSessionID?
    private var interruptionWasPlaying = false
    /// The system took the session away -- an interruption began, or media services restarted --
    /// so it must be activated again before audio plays, whatever session it was activated for.
    private var audioSessionNeedsActivation = false
    private struct PendingPausedSelection {
        let attemptID: DulcetPlaybackAttemptID
        let state: DulcetSystemNowPlayingState
        /// A song that is to play and has nothing to play yet (``presentWaitingSelection``).
        var waits = false
        var isPlaying = false
    }

    /// While a song that waited is handed over: it goes on counting as playing while it opens, or the car
    /// would offer Play for a moment at each try, and iOS could suspend the app in a pocket.
    private var keepsOpeningSilence = false
    private var pendingPausedSelection: PendingPausedSelection?
    /// Validated artwork bytes per session: pruned to the current one at each advance and emptied
    /// whenever the engine lets go of its items.
    private var artworkBySession: [DulcetPlaybackSessionID: Data] = [:]
    private var resourceLoaderTraceHandler:
        (@Sendable (DulcetPlaybackResourceLoaderTraceEvent) -> Void)?

    public convenience init(
        player: AVQueuePlayer = AVQueuePlayer(),
        audioSession: any DulcetAudioSessionManaging = DulcetPlatformAudioSession(),
        audioSessionGracePeriod: TimeInterval = DulcetAVPlayerEngine.emptyQueueAudioSessionGracePeriod,
        systemMediaControls: any DulcetSystemMediaControlling = DulcetPlatformSystemMediaControls(),
        remoteCommandRouter: (any DulcetRemotePlaybackCommandRouting)? = nil,
        remoteCommandCapabilities: DulcetRemoteCommandCapabilities = .init()
    ) {
        #if os(iOS)
        let openingSilence: (any DulcetOpeningSilencing)? = DulcetOpeningSilence()
        #else
        let openingSilence: (any DulcetOpeningSilencing)? = nil
        #endif
        self.init(
            player: player,
            clock: DulcetAVPlayerEngineSystemClock(),
            usesAVFoundationMediaStack: true,
            audioSession: audioSession,
            audioSessionGracePeriod: audioSessionGracePeriod,
            systemMediaControls: systemMediaControls,
            openingSilence: openingSilence,
            remoteCommandRouter: remoteCommandRouter,
            remoteCommandCapabilities: remoteCommandCapabilities
        )
    }

    init(
        player: AVQueuePlayer = AVQueuePlayer(),
        clock: any DulcetAVPlayerEngineClock,
        usesAVFoundationMediaStack: Bool,
        discoverAudioTracks: @escaping @MainActor @Sendable (AVAsset) async throws -> [AVAssetTrack] = {
            try await $0.loadTracks(withMediaType: .audio)
        },
        makeCrossfadePlayer: @escaping @Sendable (AVPlayerItem) -> AVQueuePlayer = { AVQueuePlayer(items: [$0]) },
        audioSession: any DulcetAudioSessionManaging = DulcetPlatformAudioSession(),
        audioSessionGracePeriod: TimeInterval = DulcetAVPlayerEngine.emptyQueueAudioSessionGracePeriod,
        systemMediaControls: any DulcetSystemMediaControlling = DulcetPlatformSystemMediaControls(),
        openingSilence: (any DulcetOpeningSilencing)? = nil,
        linkPace: DulcetPlaybackLinkPace = DulcetPlaybackLinkPace(),
        remoteCommandRouter: (any DulcetRemotePlaybackCommandRouting)? = nil,
        remoteCommandCapabilities: DulcetRemoteCommandCapabilities = .init(),
        queue: DispatchQueue = DispatchQueue(label: "com.legitimateapps.dulcet.playback-engine"),
        mediaSamplingQueue: DispatchQueue = DispatchQueue(
            label: "com.legitimateapps.dulcet.playback-engine.media-sampling"
        ),
        resourceLoaderQueue: DispatchQueue = DispatchQueue(
            label: "com.legitimateapps.dulcet.playback-engine.resource-loader"
        )
    ) {
        self.player = player
        self.masterVolume = player.volume
        self.clock = clock
        self.usesAVFoundationMediaStack = usesAVFoundationMediaStack
        self.discoverAudioTracks = discoverAudioTracks
        self.makeCrossfadePlayer = makeCrossfadePlayer
        self.audioSession = audioSession
        self.audioSessionGracePeriod = max(0, audioSessionGracePeriod)
        self.systemMediaControls = systemMediaControls
        self.openingSilence = openingSilence
        self.linkPace = linkPace
        self.remoteCommandRouter = remoteCommandRouter
        self.remoteCommandCapabilities = remoteCommandCapabilities
        self.queue = queue
        self.mediaSamplingQueue = mediaSamplingQueue
        self.resourceLoaderQueue = resourceLoaderQueue
        superInitQueue()
        #if !os(tvOS)
        eqChanges = NotificationCenter.default.addObserver(forName: DulcetEQ.changed, object: nil, queue: nil) {
            [weak self] change in
            if let name = change.object as? String { self?.selectEQ(name) }
        }
        #endif
    }

    deinit {
        #if !os(tvOS)
        if let eqChanges { NotificationCenter.default.removeObserver(eqChanges) }
        #endif
        if let rateObserver { NotificationCenter.default.removeObserver(rateObserver) }
        tearDownWithoutEvent()
    }

    public func execute(
        _ command: DulcetPlaybackCommand,
        completion: @escaping DulcetPlaybackCommandCompletion
    ) {
        queue.async { [weak self] in
            guard let self else {
                completion(.rejected(commandID: command.commandID, reason: .engineReleased))
                return
            }
            self.executeOnQueue(command, completion: completion)
        }
    }

    /// Account reconfiguration is a lifetime barrier, not an asynchronous transport command.
    /// Once this returns, no native player retains a current, queued, prepared or fading item.
    public func stopForAccountChange() {
        performOnQueueSynchronously { [self] in
            guard !released else { return }
            stop(reason: .user, withdrawsSystemEntry: .immediately)
        }
    }

    /// Puts the player under a session's coordinator, which from then on carries every play, pause and
    /// seek to the others and theirs to this player. `connect` is asked again for a new player.
    /// `currentName` is the shared name of the song that is open already. False when that song has to be
    /// opened again, because its player was in an earlier session.
    @discardableResult
    public func joinGroup(currentName: String?, _ connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) -> Bool {
        var joined = true
        performOnQueueSynchronously { [self] in
            guard !released else { return }
            cancelScheduledStart()
            endOverlap()
            crossfadeDuration = 0
            returnPreparedIncomingToNativeQueue()
            removeCrossfadeTimeObserver()
            group?.stepBackIn()
            let group = ListenGroup(connect: connect)
            self.group = group
            if playerWasInGroup {
                // The next song's opening brings the new player, and that one joins.
                joined = current == nil
            } else {
                group.join(player, currentName: currentName)
            }
        }
        return joined
    }

    /// The caller has already left the session.
    public func leaveGroup() {
        performOnQueueSynchronously { [self] in
            guard let group else { return }
            group.stepBackIn()
            self.group = nil
            playerWasInGroup = true
            if usesAVFoundationMediaStack { installCrossfadeTimeObserver() }
        }
    }

    private func replacePlayer() {
        playerWasInGroup = false
        let old = player
        playerObservers.forEach { $0.invalidate() }
        playerObservers.removeAll()
        removeCrossfadeTimeObserver()
        player = AVQueuePlayer()
        player.volume = old.volume
        player.isMuted = old.isMuted
        player.actionAtItemEnd = old.actionAtItemEnd
        #if os(macOS)
        player.audioOutputDeviceUniqueID = old.audioOutputDeviceUniqueID
        #endif
        old.pause()
        old.removeAllItems()
        observePlayer()
        group?.join(player)
    }

    public func setOutputLostWithoutItemHandler(_ handler: (@Sendable () -> Void)?) {
        performOnQueueSynchronously { self.outputLostWithoutItem = handler }
    }

    public func setEventListener(_ listener: DulcetPlaybackEventHandler?) {
        performOnQueueSynchronously { [self] in
            self.listener = listener
            guard listener != nil, let current else { return }
            emit(
                .observationResynced(
                    attemptID: current.plan.attemptID,
                    snapshot: current.snapshot()
                )
            )
        }
    }

    public func setRemoteCommandRouter(
        _ router: (any DulcetRemotePlaybackCommandRouting)?
    ) {
        performOnQueueSynchronously { [self] in
            remoteCommandRouter = router
        }
    }

    /// Wakes any active resource byte-range read that is waiting out a network loss.
    public func wakeTransportRetries(topologyChanged: Bool) {
        if topologyChanged { linkPace.networkChanged() }
        enqueue { engine in
            (engine.current?.plan.resource as? any DulcetPlaybackResourceLoading)?
                .wakeTransportRetries(topologyChanged: topologyChanged)
            (engine.preloaded?.plan.resource as? any DulcetPlaybackResourceLoading)?
                .wakeTransportRetries(topologyChanged: topologyChanged)
        }
    }

    func setResourceLoaderTraceHandlerForTesting(
        _ handler: (@Sendable (DulcetPlaybackResourceLoaderTraceEvent) -> Void)?
    ) {
        performOnQueueSynchronously { [self] in
            resourceLoaderTraceHandler = handler
        }
    }

    func reportCurrentItemReadyForTesting(
        duration: TimeInterval?,
        seekability: DulcetPlaybackSeekability
    ) {
        performOnQueueSynchronously { [self] in
            guard let current else { return }
            itemBecameReady(current, duration: duration, seekability: seekability)
        }
    }

    func reportCurrentItemDurationForTesting(
        _ duration: TimeInterval,
        seekability: DulcetPlaybackSeekability
    ) {
        performOnQueueSynchronously { [self] in
            guard let current else { return }
            updateDuration(current, duration: duration, seekability: seekability)
        }
    }

    /// Drive natural end-of-item on the non-AVFoundation test path.
    ///
    /// This calls exactly the `itemEnded` the `.AVPlayerItemDidPlayToEndTime` observer calls, so a
    /// test using it exercises the production path rather than a parallel one; only the trigger
    /// differs. The observer is not registered when the AVFoundation media stack is disabled, which
    /// is why the seam is needed at all. It mirrors `reportCurrentItemReadyForTesting`.
    func reportCurrentItemEndedForTesting() {
        performOnQueueSynchronously { [self] in
            guard let current else { return }
            itemEnded(current)
        }
    }

    /// Drives a failure of the current item on the non-AVFoundation test path through exactly the
    /// `itemFailed` the item-status and failed-to-play observers call; only the trigger differs.
    func reportCurrentItemFailedForTesting(_ failure: DulcetPlaybackFailure) {
        performOnQueueSynchronously { [self] in
            guard let current else { return }
            itemFailed(current, reported: failure)
        }
    }

    /// Drives a playback stall on the non-AVFoundation test path through exactly the
    /// `beginBuffering` the `.AVPlayerItemPlaybackStalled` observer calls.
    func reportCurrentItemStalledForTesting() {
        performOnQueueSynchronously { [self] in
            guard let current else { return }
            beginBuffering(current)
        }
    }

    func reportPlayerTransportChangedForTesting() {
        performOnQueueSynchronously { [self] in timeControlStatusChanged() }
    }

    func currentItemHasPendingRequestsForTesting() -> Bool {
        var pending = false
        performOnQueueSynchronously { [self] in pending = current?.loader.hasPendingRequests == true }
        return pending
    }

    /// Whether artwork is held for a session. Artwork for a session the engine does not hold is
    /// dropped, so the owner must deliver it after the engine accepted that session's plan.
    func holdsArtworkForTesting(_ sessionID: DulcetPlaybackSessionID) -> Bool {
        var held = false
        performOnQueueSynchronously { [self] in held = artworkBySession[sessionID] != nil }
        return held
    }

    /// Measures whether the serial engine queue can service newly submitted work.
    ///
    /// The timeout races on a separate queue, so this diagnostic still completes when the engine
    /// queue is blocked. The queued probe may run later, but the one-shot result cannot change after
    /// the timeout has reported the queue unresponsive.
    func probeQueueLivenessForTesting(
        timeout: TimeInterval = 1
    ) async -> DulcetAVPlayerEngineQueueLiveness {
        let clock = ContinuousClock()
        let started = clock.now
        let timeout = max(0.001, timeout)
        return await withCheckedContinuation { continuation in
            let result = QueueLivenessProbeResult(continuation: continuation)
            queue.async {
                result.resolve(.responsive(
                    turnaroundSeconds: Self.seconds(from: started.duration(to: clock.now))
                ))
            }
            DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + timeout) {
                result.resolve(.notResponsive(
                    waitedSeconds: Self.seconds(from: started.duration(to: clock.now))
                ))
            }
        }
    }

    /// The queue accepted a paused skip. Replace the system entry before stream resolution,
    /// keeping the audio session that owns the system controls throughout the handover.
    @discardableResult
    public func presentPausedSelection(
        _ selection: DulcetSystemNowPlayingState?, attemptID: DulcetPlaybackAttemptID
    ) -> Bool {
        var presented = false
        performOnQueueSynchronously { [self] in
            guard !released, activeAudioSessionID != nil else { return }
            // The queue can restore entries before their library metadata has been read.
            // Withdraw the retired entry when the new one cannot be named yet.
            guard let selection else {
                stop(reason: .user, withdrawsSystemEntry: .immediately)
                return
            }
            guard !selection.isPlaying else { return }
            if let pending = pendingPausedSelection, pending.attemptID == attemptID, !pending.waits {
                presented = true
                return
            }
            stop(reason: .user, withdrawsSystemEntry: .keepAudioSession)
            pendingPausedSelection = PendingPausedSelection(attemptID: attemptID, state: selection)
            artworkBySession[selection.sessionID] = selection.artworkImageData
            remoteCommandCapabilities = selection.remoteCapabilities
            publishPendingPausedSelection()
            presented = true
        }
        return presented
    }

    /// The song that is to play next, for as long as nothing of it is here: in a dead spot, or while its
    /// server is away. Its time stands still. Only a person's retry supplies `onActivationRefused`
    /// because it may take the audio session back to keep the wait alive with the phone locked.
    /// While the song before it still sounds, it keeps the display until the new one can take over, unless
    /// `silencing` says that nothing is about to: then the old one falls silent here.
    public func presentWaitingSelection(
        _ selection: DulcetSystemNowPlayingState, attemptID: DulcetPlaybackAttemptID, silencing: Bool,
        onActivationRefused: (@Sendable () -> Void)? = nil
    ) {
        enqueue { engine in
            engine.presentWaitingSelectionOnQueue(selection, attemptID: attemptID, silencing: silencing,
                onActivationRefused: onActivationRefused)
        }
    }

    private func presentWaitingSelectionOnQueue(
        _ selection: DulcetSystemNowPlayingState, attemptID: DulcetPlaybackAttemptID, silencing: Bool,
        onActivationRefused: (@Sendable () -> Void)?
    ) {
        dispatchPrecondition(condition: .onQueue(queue))
        let sounds = current.map { $0.playRequested && !$0.endEmitted && !$0.failureEmitted } == true
        guard !released, silencing || !sounds else {
            withdrawPausedSelectionOnQueue(for: nil)
            return
        }
        if activeAudioSessionID == nil || audioSessionNeedsActivation {
            guard let onActivationRefused else {
                if pendingPausedSelection?.state.sessionID != selection.sessionID { withdrawPausedSelectionOnQueue(for: nil) }
                return
            }
            do {
                try activateAudioSession(for: selection.sessionID)
            } catch {
                onActivationRefused()
                return
            }
        }
        cancelAudioSessionGrace?()
        cancelAudioSessionGrace = nil
        pendingPausedSelection = PendingPausedSelection(attemptID: attemptID, state: selection, waits: true, isPlaying: true)
        if let artwork = selection.artworkImageData { artworkBySession[selection.sessionID] = artwork }
        remoteCommandCapabilities = selection.remoteCapabilities
        publishPendingPausedSelection()
        // Keep the item until handover so its teardown cannot clear the waiting entry.
        if sounds, let current {
            endOverlap()
            current.playRequested = false
            updateSampler()
            current.cancelStartupRecovery()
            silencePlayer()
        }
        holdPlayingWhileWaiting(attemptID)
    }

    /// Pause and Play of a song that waits.
    public func setWaitingSelectionPlaying(_ isPlaying: Bool) {
        enqueue { [isPlaying] engine in engine.setWaitingSelectionPlayingOnQueue(isPlaying) }
    }

    private func setWaitingSelectionPlayingOnQueue(_ isPlaying: Bool) {
        guard let pending = pendingPausedSelection, pending.waits, pending.isPlaying != isPlaying else { return }
        pendingPausedSelection?.isPlaying = isPlaying
        if isPlaying {
            cancelAudioSessionGrace?()
            cancelAudioSessionGrace = nil
            holdPlayingWhileWaiting(pending.attemptID)
        } else {
            openingSilence?.end()
            if player.items().isEmpty { scheduleAudioSessionDeactivationAfterGrace() }
        }
        publishPendingPausedSelection()
    }

    private func holdPlayingWhileWaiting(_ attemptID: DulcetPlaybackAttemptID) {
        guard openingSilence != nil else { return }
        queue.asyncAfter(deadline: .now() + Self.openingSilenceDelay) { [weak self] in
            guard let self, !released, let pending = pendingPausedSelection, pending.attemptID == attemptID,
                  pending.waits, pending.isPlaying, !audioSessionNeedsActivation else { return }
            openingSilence?.begin()
        }
    }

    /// Enqueues the withdrawal and returns; its order against the engine's other work is the
    /// serial queue's. The core calls this on the main actor while starting and pausing, and
    /// waiting there for a queue busy with an item teardown or a session activation is what held
    /// the main thread for 0.4-0.6 s on every Pause (OBSERVED 2026-12-07).
    public func withdrawPausedSelection(for attemptID: DulcetPlaybackAttemptID?) {
        enqueue { [attemptID] engine in
            engine.withdrawPausedSelectionOnQueue(for: attemptID)
        }
    }

    private func withdrawPausedSelectionOnQueue(for attemptID: DulcetPlaybackAttemptID?) {
        dispatchPrecondition(condition: .onQueue(queue))
        guard let pendingPausedSelection, attemptID == nil || pendingPausedSelection.attemptID == attemptID else { return }
        if pendingPausedSelection.waits, current?.endEmitted == true, current?.plan.attemptID == pendingPausedSelection.attemptID {
            // AutoPlay kept the ended song on the Lock Screen while it looked for more.
            self.pendingPausedSelection = nil
            openingSilence?.end()
            if let current { updateSystemTransport(for: current, isPlaying: false) }
            scheduleAudioSessionDeactivationAfterGrace()
            return
        }
        stop(reason: .user, withdrawsSystemEntry: attemptID == nil ? .afterHandover : .immediately)
    }

    private func publishPendingPausedSelection() {
        guard let selection = pendingPausedSelection?.state else { return }
        systemMediaControls.publish(DulcetSystemNowPlayingState(
            sessionID: selection.sessionID,
            metadata: selection.metadata,
            duration: selection.duration,
            position: selection.position,
            rate: selection.rate,
            isPlaying: pendingPausedSelection?.isPlaying == true,
            seekability: .unknown,
            remoteCapabilities: remoteCommandCapabilities,
            artworkImageData: artworkBySession[selection.sessionID]
        ))
    }

    /// Applies queue/role capability changes to the named current session, including after
    /// failure. It enqueues the work and returns: the core calls it on every publication, and a
    /// synchronous wait there parked the main actor behind the engine queue. The `Bool` used to
    /// report whether the session was the engine's, read before this returned; nothing acts on it,
    /// and answering it would mean waiting for the queue again.
    public func updateRemoteCommandCapabilities(
        _ capabilities: DulcetRemoteCommandCapabilities,
        for sessionID: DulcetPlaybackSessionID
    ) {
        enqueue { [capabilities, sessionID] engine in
            engine.applyRemoteCommandCapabilitiesOnQueue(capabilities, for: sessionID)
        }
    }

    private func applyRemoteCommandCapabilitiesOnQueue(
        _ capabilities: DulcetRemoteCommandCapabilities,
        for sessionID: DulcetPlaybackSessionID
    ) {
        dispatchPrecondition(condition: .onQueue(queue))
        guard shownPlan?.playbackSessionID == sessionID || pendingPausedSelection?.state.sessionID == sessionID else { return }
        guard remoteCommandCapabilities != capabilities else { return }
        remoteCommandCapabilities = capabilities
        if let current, pendingPausedSelection?.waits != true { publishNowPlaying(current) }
        else { publishPendingPausedSelection() }
    }

    /// Supplies artwork for a session's system Now Playing entry. It may arrive before the session
    /// is current (a preloaded next item), in which case it is shown when the session takes over.
    /// Like the capability write, it enqueues: artwork resolution finishes on an engine callback
    /// while a start is still tearing down the previous item.
    public func setNowPlayingArtwork(_ imageData: Data?, for sessionID: DulcetPlaybackSessionID) {
        enqueue { [imageData, sessionID] engine in
            engine.applyNowPlayingArtworkOnQueue(imageData, for: sessionID)
        }
    }

    /// A cover carried by the plan is held for its session unless a cover for that session is
    /// already held, so the first publish for the session shows it.
    private func seedArtwork(from plan: DulcetPlaybackPlan) {
        guard let data = plan.artworkImageData, artworkBySession[plan.playbackSessionID] == nil else { return }
        artworkBySession[plan.playbackSessionID] = data
    }

    private func applyNowPlayingArtworkOnQueue(_ imageData: Data?, for sessionID: DulcetPlaybackSessionID) {
        dispatchPrecondition(condition: .onQueue(queue))
        guard current?.plan.playbackSessionID == sessionID ||
            preloaded?.plan.playbackSessionID == sessionID ||
            change?.before.playbackSessionID == sessionID ||
            pendingPausedSelection?.state.sessionID == sessionID else { return }
        artworkBySession[sessionID] = imageData
        if pendingPausedSelection?.state.sessionID == sessionID {
            publishPendingPausedSelection()
        } else if let current, shownPlan?.playbackSessionID == sessionID {
            publishNowPlaying(current)
        }
    }

    private func superInitQueue() {
        queue.setSpecific(key: queueKey, value: 1)
        player.actionAtItemEnd = .advance
        systemMediaControls.setCommandHandler { [weak self] command in
            self?.handleRemoteCommandSynchronously(command) ?? false
        }
        audioSession.setEventHandler { [weak self] event in
            self?.enqueue { $0.handleAudioSessionEvent(event) }
        }
        if usesAVFoundationMediaStack {
            observePlayer()
        }
    }

    private static func seconds(from duration: Duration) -> TimeInterval {
        let components = duration.components
        return TimeInterval(components.seconds) +
            TimeInterval(components.attoseconds) / 1_000_000_000_000_000_000
    }

    private func executeOnQueue(
        _ command: DulcetPlaybackCommand,
        completion: @escaping DulcetPlaybackCommandCompletion
    ) {
        dispatchPrecondition(condition: .onQueue(queue))
        if released {
            completion(.rejected(commandID: command.commandID, reason: .engineReleased))
            return
        }
        switch command {
        case let .prepare(commandID, plan):
            prepare(plan, replacing: false, commandID: commandID, completion: completion)
        case let .handOver(commandID, plan, playing):
            if let pendingPausedSelection, pendingPausedSelection.attemptID != plan.attemptID {
                // As `prepare` after a stop: a paused selection waiting for another attempt is
                // not this skip's to replace.
                completion(.rejected(commandID: commandID, reason: .invalidState))
                return
            }
            handingOver = true
            defer {
                handingOver = false
                settleMetadataRefills()
            }
            keepsOpeningSilence = playing && pendingPausedSelection.map { $0.waits && $0.isPlaying } == true
            stop(reason: .user, withdrawsSystemEntry: .handOver)
            keepsOpeningSilence = false
            prepare(plan, replacing: false, playing: playing, commandID: commandID, completion: completion)
            // Refused, nothing is left that would end the silence it was to take over.
            if current == nil { openingSilence?.end() }
        case let .play(commandID):
            guard let current else {
                completion(.rejected(commandID: commandID, reason: .invalidState))
                return
            }
            guard reactivateAudioSessionIfTakenAway() else {
                completion(.rejected(commandID: commandID, reason: .failed(.engine)))
                return
            }
            let wasRequested = current.playRequested
            Self.log.notice("start stage engine play ready=\(current.readyEmitted, privacy: .public)")
            requestStartupPlayback(current)
            prerollPreparedIncomingIfReady()
            playWhenRestored()
            updateStartupRecovery(current)
            updateSystemTransport(for: current, isPlaying: true)
            if current.readyEmitted && !wasRequested {
                emit(.resumed(
                    attemptID: current.plan.attemptID,
                    position: currentPosition(for: current)
                ))
            }
            completion(.accepted(commandID: commandID))
        case let .pause(commandID):
            guard let current else {
                completion(.rejected(commandID: commandID, reason: .invalidState))
                return
            }
            pause(context: current)
            completion(.completed(commandID: commandID, result: .withoutData))
        case let .stop(commandID):
            stop(reason: .user, withdrawsSystemEntry: .afterHandover)
            completion(.completed(commandID: commandID, result: .withoutData))
        case let .seek(commandID, position):
            guard let place = place(at: position) else {
                completion(.rejected(commandID: commandID, reason: .invalidState))
                return
            }
            seek(commandID: commandID, position: place, completion: completion)
        case let .setVolume(commandID, volume):
            guard volume.isFinite, (0...1).contains(volume) else {
                completion(.rejected(commandID: commandID, reason: .invalidState))
                return
            }
            masterVolume = Float(volume)
            applyFadeVolumes()
            completion(.completed(commandID: commandID, result: .withoutData))
        case let .setCrossfade(commandID, attemptID, duration):
            guard current?.plan.attemptID == attemptID, duration.isFinite, duration >= 0 else {
                completion(.rejected(commandID: commandID, reason: .invalidState))
                return
            }
            if duration > 0 { cancelScheduledStart() }
            crossfadeDuration = duration
            settleExit()
            if needsPreparedDecoder { prepareCrossfadeIncomingIfNeeded() }
            else { returnPreparedIncomingToNativeQueue() }
            if usesAVFoundationMediaStack {
                if needsPreparedDecoder || overlap != nil { installCrossfadeTimeObserver() }
                else { removeCrossfadeTimeObserver() }
            }
            completion(.completed(commandID: commandID, result: .withoutData))
        case let .setRate(commandID, rate):
            guard rate.isFinite, rate > 0, rate <= Self.maximumRate else {
                completion(.rejected(commandID: commandID, reason: .unsupported))
                return
            }
            cancelScheduledStart()
            desiredRate = Float(rate)
            if usesAVFoundationMediaStack { installCrossfadeTimeObserver() }
            if let prepared = preparedCrossfadeIncoming {
                prepared.prerollToken = nil
                prepared.isPrerolled = false
                prepared.player.cancelPendingPrerolls()
                prerollPreparedIncomingIfReady()
            }
            if player.timeControlStatus == .playing {
                player.rate = desiredRate
            }
            if let overlap, overlap.player.rate > 0 { overlap.player.rate = desiredRate }
            if let current {
                current.rate = rate
                current.loader.noteRate(rate)
                emit(.rateChanged(attemptID: current.plan.attemptID, rate: rate))
                updateSystemTransport(for: current, isPlaying: current.playRequested)
            }
            completion(.completed(commandID: commandID, result: .withoutData))
        case let .replaceCurrent(commandID, plan):
            guard let current, current.plan.playbackSessionID == plan.playbackSessionID else {
                completion(.rejected(commandID: commandID, reason: .invalidState))
                return
            }
            guard plan.deliveryProtocol == .httpProgressive,
                  plan.resource is any DulcetPlaybackResourceLoading else {
                emit(.failedBeforeStart(attemptID: plan.attemptID, error: .unsupportedPlan))
                completion(.rejected(commandID: commandID, reason: .unsupported))
                return
            }
            emit(
                .attemptReplaced(
                    oldAttemptID: current.plan.attemptID,
                    newAttemptID: plan.attemptID
                )
            )
            publishNowPlaying(
                plan: plan,
                duration: current.systemDuration,
                position: systemPosition(of: current),
                seekability: current.seekability,
                isPlaying: current.playRequested
            )
            prepare(plan, replacing: true, commandID: commandID, completion: completion)
        case let .preloadNext(commandID, plan):
            preload(plan, commandID: commandID, completion: completion)
        case let .discardPreloaded(commandID, attemptID):
            if change != nil, current?.plan.attemptID == attemptID {
                change?.leadsNowhere = true
                completion(.completed(commandID: commandID, result: .withoutData))
                return
            }
            if let preloaded, preloaded.plan.attemptID == attemptID {
                discardPreloadedItem(preloaded)
            } else if current?.plan.attemptID == attemptID {
                // The queue discarded this song before it heard of the advance. The outgoing
                // end already sent will start whatever now follows it, if anything.
                stop(reason: .user, withdrawsSystemEntry: .afterHandover)
            } else {
                completion(.rejected(commandID: commandID, reason: .invalidState))
                return
            }
            completion(.completed(commandID: commandID, result: .withoutData))
        case let .takeOverPreloaded(commandID, attemptID):
            if change != nil, current?.plan.attemptID == attemptID {
                leaveChange()
                completion(.completed(commandID: commandID, result: .withoutData))
            }
            // The end came first. The command only repeats what has happened.
            else if current?.plan.attemptID == attemptID { completion(.accepted(commandID: commandID)) }
            else if entrance != nil, preloaded?.plan.attemptID == attemptID {
                skipIntoChange { taken in
                    completion(taken ? .completed(commandID: commandID, result: .withoutData)
                        : .rejected(commandID: commandID, reason: .invalidState))
                }
            } else {
                completion(takeOverPreloaded(attemptID) ? .completed(commandID: commandID, result: .withoutData)
                    : .rejected(commandID: commandID, reason: .invalidState))
            }
        case let .release(commandID):
            releaseEngine()
            completion(.completed(commandID: commandID, result: .withoutData))
        }
    }

    private func prepare(
        _ plan: DulcetPlaybackPlan,
        replacing: Bool,
        playing: Bool? = nil,
        commandID: DulcetPlaybackCommandID,
        completion: @escaping DulcetPlaybackCommandCompletion
    ) {
        if let pendingPausedSelection, pendingPausedSelection.attemptID != plan.attemptID {
            completion(.rejected(commandID: commandID, reason: .invalidState))
            return
        }
        guard plan.deliveryProtocol == .httpProgressive else {
            withdrawPausedSelectionOnQueue(for: plan.attemptID)
            emit(.failedBeforeStart(attemptID: plan.attemptID, error: .unsupportedPlan))
            completion(.rejected(commandID: commandID, reason: .unsupported))
            return
        }
        guard let resource = plan.resource as? any DulcetPlaybackResourceLoading else {
            withdrawPausedSelectionOnQueue(for: plan.attemptID)
            emit(.failedBeforeStart(attemptID: plan.attemptID, error: .unsupportedPlan))
            completion(.rejected(commandID: commandID, reason: .unsupported))
            return
        }
        if !replacing, current != nil {
            completion(.rejected(commandID: commandID, reason: .invalidState))
            return
        }
        Self.log.notice("start stage engine prepare playing=\(playing ?? false, privacy: .public)")
        guard activateAudioSessionIfNeeded(for: plan, commandID: commandID, completion: completion) else { return }
        Self.log.notice("start stage engine session active")
        current?.loader.drain()
        preloaded?.loader.drain()
        cancelScheduledStart()
        endOverlap()
        discardPreparedIncomingPlayer()
        removeCrossfadeTimeObserver()
        crossfadeDuration = 0
        let wasPlaying = playing ?? (current?.playRequested == true)
        if !replacing { interruptionWasPlaying = false }
        let context = makeContext(plan: plan, resource: resource, isPreloaded: false)
        current?.invalidate()
        if playerWasInGroup { replacePlayer() }
        context.systemDurationHint = pendingPausedSelection?.state.duration
        pendingPausedSelection = nil
        current = context
        noteAudible(context)
        seedArtwork(from: plan)
        if usesAVFoundationMediaStack {
            player.removeAllItems()
            let discovering = preloaded?.loadingMix != nil
            if let next = preloaded {
                next.invalidate()
                next.cloneItem()
                observe(next)
                #if !os(tvOS)
                if !discovering { updateEQ(next) }
                #endif
            }
            attachWhenMixed(context)
            // The old discovery may have been reading for the asset just replaced. Until here it
            // kept the next song out of the queue the current one had not joined yet.
            if discovering, let next = preloaded, !next.failureEmitted, !next.waitingForRefresh {
                next.loadingMix = nil
                attachWhenMixed(next)
            }
        }
        if usesAVFoundationMediaStack { installCrossfadeTimeObserver() }
        emit(.preparing(attemptID: plan.attemptID))
        if wasPlaying {
            requestStartupPlayback(context)
            playWhenRestored()
            updateStartupRecovery(context)
        } else {
            // Paused with everyone else, who may press Play from here on.
            group?.stepBackIn(byPlay: false)
        }
        updateSampler()
        // Publish after activation, without waiting for stream readiness or artwork. Cold
        // transcodes and restored queues can spend time preparing an otherwise valid track.
        // After the play request: a replacement that keeps playing must never reach the system
        // as a paused entry, which the lock screen shows as Play for as long as the item opens.
        publishNowPlaying(context)
        completion(.accepted(commandID: commandID))
    }

    private func preload(
        _ plan: DulcetPlaybackPlan,
        rebuilding previous: PlayerItemContext? = nil,
        commandID: DulcetPlaybackCommandID,
        completion: @escaping DulcetPlaybackCommandCompletion
    ) {
        guard let current, plan.playbackSessionID != current.plan.playbackSessionID,
              !current.endEmitted else {
            // An item that already ended cannot be preloaded behind: AVQueuePlayer may have
            // removed it, and the boundary has passed. The owner falls back to a fresh start.
            completion(.rejected(commandID: commandID, reason: .invalidState))
            return
        }
        // A mixed current item can still be opening. Hold the preload until both are ready.
        if usesAVFoundationMediaStack, current.loadingMix == nil,
           !player.items().contains(where: { $0 === current.item }) {
            completion(.rejected(commandID: commandID, reason: .invalidState))
            return
        }
        guard plan.deliveryProtocol == .httpProgressive,
              let resource = plan.resource as? any DulcetPlaybackResourceLoading else {
            emit(.failedBeforeStart(attemptID: plan.attemptID, error: .unsupportedPlan))
            completion(.rejected(commandID: commandID, reason: .unsupported))
            return
        }
        if let existing = preloaded {
            discardPreloadedItem(existing)
        }
        let context = makeContext(plan: plan, resource: resource, isPreloaded: true)
        if let previous, previous.readyEmitted { context.previousSeekability = previous.seekability }
        preloaded = context
        settlePreparation()
        seedArtwork(from: plan)
        if usesAVFoundationMediaStack {
            attachWhenMixed(context)
        }
        if previous == nil { emit(.preparing(attemptID: plan.attemptID)) }
        completion(.accepted(commandID: commandID))
    }

    /// Resolve the mix before insertion. At natural end a still-opening preload instead
    /// starts a fresh item on this asset at unity for the whole listen.
    private func attachWhenMixed(_ context: PlayerItemContext) {
        let gain = context.plan.soundCheckGain.flatMap { (0.1..<1).contains($0) ? $0 : nil }
        #if os(tvOS)
        let selection = 0
        #else
        let selection = context.plan.isAtmosRendition ? 0 : equalizer
        #endif
        guard gain != nil || selection != 0 else {
            attach(context)
            return
        }
        let item = context.item
        let discover = discoverAudioTracks
        context.loadingMix = Task { @MainActor [weak self, weak context] in
            let tracks: [AVAssetTrack]
            let discoveryFailure: DulcetPlaybackFailure?
            let reset: Bool
            do {
                tracks = try await discover(item.asset)
                reset = false
                discoveryFailure = tracks.isEmpty ? .undecodable : nil
            } catch {
                tracks = []
                reset = Self.isReset(error)
                discoveryFailure = DulcetApplePlaybackErrorSanitizer.avFoundationFailure(error)
            }
            guard !Task.isCancelled, let context else { return }
            var volume: Float = 1
            let mix = Self.makeMix(tracks, gain: gain ?? 1, selection: selection)
            if !tracks.isEmpty { item.audioMix = mix }
            #if !os(tvOS)
            let handles = TapHandles(mix)
            #endif
            let mixed = item.audioMix?.inputParameters.first?.getVolumeRamp(
                for: .zero, startVolume: &volume, endVolume: nil, timeRange: nil
            ) == true
            // The loader enqueues its failure before finishing the AVFoundation request.
            // A refresh or terminal decision already made there takes precedence.
            self?.enqueue { [volume] engine in
                guard context.item === item, context.loadingMix != nil, engine.isActive(context),
                      !context.failureEmitted, !context.waitingForRefresh else { return }
                context.loadingMix = nil
                if reset { engine.resetMediaServices(); return }
                guard mixed else {
                    engine.itemFailed(context, reported: discoveryFailure ?? .engine)
                    return
                }
                context.mixedVolume = volume
                #if !os(tvOS)
                context.taps = handles.values
                for tap in context.taps { EQSelect(tap, Int32(engine.equalizer)) }
                if context.taps.isEmpty { engine.updateEQ(context) }
                #endif
                engine.attach(context)
                if context === engine.current, context.playRequested {
                    engine.playWhenRestored()
                }
            }
        }
    }

    @MainActor
    private static func makeMix(_ tracks: [AVAssetTrack], gain: Float, selection: Int) -> AVAudioMix {
        let mix = AVMutableAudioMix()
        mix.inputParameters = tracks.map { track in
            let input = AVMutableAudioMixInputParameters(track: track)
            input.setVolume(gain, at: .zero)
            #if !os(tvOS)
            if selection != 0 {
                input.audioTapProcessor = EQTap(DulcetEQ.values, Int32(DulcetEQ.presets.count), gain, Int32(selection))
            }
            #endif
            return input
        }
        return mix
    }

    private func attach(_ context: PlayerItemContext) {
        if context === current {
            player.insert(context.item, after: nil)
            if let preloaded, preloaded.loadingMix == nil,
               !preloaded.failureEmitted, !preloaded.waitingForRefresh {
                if needsPreparedDecoder { prepareCrossfadeIncomingIfNeeded() }
                else { player.insert(preloaded.item, after: context.item) }
            }
        } else if let current, current.loadingMix == nil, !current.failureEmitted {
            if player.currentItem == nil || current.endEmitted {
                // The outgoing song ended while the preload was opening.
                player.insert(context.item, after: nil)
                if current.playRequested { playWhenRestored() }
            } else if needsPreparedDecoder {
                prepareCrossfadeIncomingIfNeeded()
            } else {
                player.insert(context.item, after: current.item)
            }
        }
    }

    private func discardPreloadedItem(_ context: PlayerItemContext) {
        context.loader.drain()
        if preparedCrossfadeIncoming?.context === context { discardPreparedIncomingPlayer() }
        context.invalidate()
        if usesAVFoundationMediaStack, player.items().contains(where: { $0 === context.item }) {
            player.remove(context.item)
        }
        artworkBySession[context.plan.playbackSessionID] = nil
        if preloaded === context { preloaded = nil }
        // What was watched for was the place where the change would have begun.
        if context.plan.entrance != nil { installCrossfadeTimeObserver() }
    }

    private func seek(
        commandID: DulcetPlaybackCommandID,
        position: TimeInterval,
        completion: @escaping DulcetPlaybackCommandCompletion
    ) {
        guard let context = current,
              context.canSeek || (context.rebuilding && !context.readyEmitted &&
                                  context.previousSeekability != .notSeekable),
              position.isFinite,
              position >= 0 else {
            completion(.rejected(commandID: commandID, reason: .invalidState))
            return
        }
        cancelScheduledStart()
        endOverlap()
        context.cancelPendingSeek()
        context.pendingSeek = PendingSeek(id: commandID, target: position, completion: completion)
        updateSampler()
        settleExit()
        settlePreparation()
        // Ready may have reached the controller just before a reset. The replacement
        // consumes the same pending command in restoreCheckpoint when it becomes ready.
        if context.readyEmitted { issueSeek(context) }
    }

    private func issueSeek(_ context: PlayerItemContext) {
        guard let seek = context.pendingSeek else { return }
        guard context.knowsPackets || !usesAVFoundationMediaStack else {
            findPackets(context) { $0.issueSeek(context) }
            return
        }
        context.seekGeneration &+= 1
        let generation = context.seekGeneration
        context.stallSince = nil
        context.stallReasserted = false
        context.seekBytes = context.resourceBytes
        context.seekStarted = clock.monotonicNow
        context.seekSample = nil
        context.loader.noteJump()
        beginInOneLot(context)
        updateSystemTransport(for: context, isPlaying: context.playRequested)
        removeCrossfadeTimeObserver()
        if context.plan.expectedContainer == .flac {
            (context.plan.resource as? any DulcetPlaybackResourceLoading)?.beginPlaybackSeek()
        }
        player.seek(to: landing(seek.target, in: context), toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] success in
            self?.enqueue { engine in
                guard context.seekGeneration == generation else { return }
                engine.finishSeek(context, success: success)
            }
        }
    }

    /// Where a jump lands: at the beginning of a packet. From the middle of one iOS 27 leaves out twice what lies before
    /// the place asked for. The sound then runs up to 93 ms ahead of its clock, so an album has a hole before its next
    /// song, and a change made for this one doesn't meet it (OBSERVED with FLAC on an iPhone 11 Pro Max).
    private func landing(_ position: TimeInterval, in context: PlayerItemContext) -> CMTime {
        guard let packets = context.packets else { return CMTime(seconds: position, preferredTimescale: 1_000) }
        let frame = Int64((position * Double(packets.rate)).rounded(.down))
        return CMTime(value: frame - frame % packets.frames, timescale: packets.rate)
    }

    private func findPackets(_ context: PlayerItemContext, then next: @escaping @Sendable (DulcetAVPlayerEngine) -> Void = { _ in }) {
        let item = context.item
        let discover = discoverAudioTracks
        Task { @MainActor [weak self] in
            let format = try? await discover(item.asset).first?.load(.formatDescriptions).first
            let about = format.flatMap { CMAudioFormatDescriptionGetStreamBasicDescription($0)?.pointee }
            self?.enqueue { engine in
                context.knowsPackets = true
                if let about, about.mFramesPerPacket > 1, about.mSampleRate > 0,
                   [kAudioFormatFLAC, kAudioFormatMPEGLayer3].contains(about.mFormatID) {
                    context.packets = (Int64(about.mFramesPerPacket), CMTimeScale(about.mSampleRate), about.mFormatID)
                }
                next(engine)
            }
        }
    }

    private func finishSeek(_ context: PlayerItemContext, success: Bool) {
        guard current === context, let seek = context.pendingSeek else { return }
        context.pendingSeek = nil
        context.seekGeneration &+= 1
        context.stallSince = nil
        context.stallReasserted = false
        let from = context.lastSampledPosition
        if success {
            context.lastSampledPosition = seek.target
            context.hasJumped = seek.target > 0
        }
        settleExit()
        if usesAVFoundationMediaStack { installCrossfadeTimeObserver() }
        updateSampler()
        emit(success
            ? .seekCompleted(attemptID: context.plan.attemptID, from: from, to: seek.target)
            : .seekFailed(attemptID: context.plan.attemptID, from: from, to: seek.target))
        if context.rebuilding {
            // A refused restore leaves a playable replacement at its beginning.
            if !success { context.lastSampledPosition = 0 }
            finishRebuild(context)
        }
        updateSystemTransport(for: context, isPlaying: context.playRequested)
        seek.completion(success
            ? .completed(commandID: seek.id, result: .withoutData)
            : .rejected(commandID: seek.id, reason: .failed(.engine)))
    }

    private enum SystemEntryWithdrawal {
        /// Account change: nothing of the old account stays on the lock screen.
        case immediately
        /// A `stop` the next start may follow: the entry and the session stay for
        /// `stopHandoverGracePeriod`, and a prepare within it takes them over.
        case afterHandover
        /// A paused skip publishes the replacement entry synchronously.
        case keepAudioSession
        /// A playing skip (`handOver`): as `afterHandover`, except the outgoing entry is never
        /// written paused. The prepare that follows in the same step publishes the new entry as
        /// playing; should it be refused, the grace still withdraws the old one.
        case handOver
    }

    private func stop(reason: DulcetPlaybackSkipReason, withdrawsSystemEntry withdrawal: SystemEntryWithdrawal) {
        current?.loader.drain()
        preloaded?.loader.drain()
        // What takes the place of a song that waits is written over it, never after an empty display.
        let hadPendingSelection = pendingPausedSelection.map { !$0.waits } == true
        pendingPausedSelection = nil
        interruptionWasPlaying = false
        endOverlap()
        crossfadeDuration = 0
        discardPreparedIncomingPlayer()
        removeCrossfadeTimeObserver()
        // A skip leaves the others on their song until the queue reaches them: pausing would pause them.
        if withdrawal != .handOver || group == nil {
            silencePlayer()
        } else {
            cancelScheduledStart()
            if !keepsOpeningSilence { openingSilence?.end() }
        }
        if let current {
            let position = currentPosition(for: current)
            emit(.skipped(attemptID: current.plan.attemptID, position: position, reason: reason))
            if withdrawal == .afterHandover {
                // During the normal handover grace interval the retained entry reads paused.
                // An immediate replacement or withdrawal has no need to write the old entry again.
                systemMediaControls.updateTransport(
                    sessionID: (shownPlan ?? current.plan).playbackSessionID,
                    position: current.plan.mediaTimeOffset + shownTime(position, of: current),
                    rate: 0,
                    isPlaying: false
                )
            }
            current.invalidate()
            self.current = nil
        }
        updateSampler()
        preloaded?.invalidate()
        preloaded = nil
        artworkBySession = [:]
        player.removeAllItems()
        switch withdrawal {
        case .immediately:
            deactivateAudioSessionImmediately()
            systemMediaControls.clear()
        case .afterHandover, .handOver:
            if activeAudioSessionID == nil {
                systemMediaControls.clear()
            } else {
                if hadPendingSelection { systemMediaControls.clear() }
                scheduleAudioSessionDeactivationAfterGrace(
                    min(audioSessionGracePeriod, Self.stopHandoverGracePeriod)
                )
            }
        case .keepAudioSession:
            cancelAudioSessionGrace?()
            cancelAudioSessionGrace = nil
        }
    }

    private func releaseEngine() {
        guard !released else { return }
        current?.loader.drain()
        preloaded?.loader.drain()
        pendingPausedSelection = nil
        interruptionWasPlaying = false
        discardPreparedIncomingPlayer()
        endOverlap()
        removeCrossfadeTimeObserver()
        silencePlayer()
        if let current {
            emit(
                .engineTornDown(
                    attemptID: current.plan.attemptID,
                    reason: .released
                )
            )
        }
        current?.invalidate()
        preloaded?.invalidate()
        current = nil
        preloaded = nil
        artworkBySession = [:]
        player.removeAllItems()
        playerObservers.forEach { $0.invalidate() }
        playerObservers.removeAll()
        notificationObservers.forEach(NotificationCenter.default.removeObserver)
        notificationObservers.removeAll()
        cancelSampler?()
        cancelSampler = nil
        cancelAudioSessionGrace?()
        cancelAudioSessionGrace = nil
        deactivateAudioSessionImmediately()
        audioSession.setEventHandler(nil)
        systemMediaControls.setCommandHandler(nil)
        systemMediaControls.clear()
        released = true
    }

    private func tearDownWithoutEvent() {
        performOnQueueSynchronously { [self] in
            current?.loader.drain()
            preloaded?.loader.drain()
            for refill in metadataRefills { refill.start() }
            metadataRefills.removeAll()
            discardPreparedIncomingPlayer()
            endOverlap()
            removeCrossfadeTimeObserver()
            pausePlayer()
            current?.invalidate()
            preloaded?.invalidate()
            playerObservers.forEach { $0.invalidate() }
            notificationObservers.forEach(NotificationCenter.default.removeObserver)
            cancelSampler?()
            cancelAudioSessionGrace?()
            audioSession.deactivate()
            audioSession.setEventHandler(nil)
            systemMediaControls.setCommandHandler(nil)
            systemMediaControls.clear()
        }
    }

    private func makeContext(
        plan: DulcetPlaybackPlan,
        resource: any DulcetPlaybackResourceLoading,
        isPreloaded: Bool
    ) -> PlayerItemContext {
        let padded = plan.expectedContainer == .flac &&
            (resource as? any DulcetProgressivePlaybackResourceLoading)?.loadsWholeRepresentationProgressively != true
        // A decoder rebuild keeps its attempt ID. Fence already queued callbacks by loader too.
        let loaderID = UUID()
        let input: any DulcetPlaybackResourceLoading = padded ? PaddedFLAC(resource) { [weak self, queue] start in
            queue.async { [weak self] in
                guard let self else { return start() }
                self.metadataRefills.append((loaderID, start))
                self.settleMetadataRefills()
            }
        } : resource
        let loader = DulcetAVAssetResourceLoaderDelegate(
            resource: input,
            attemptID: plan.attemptID,
            expectedContainer: plan.expectedContainer,
            pace: linkPace,
            traceHandler: resourceLoaderTraceHandler
        ) { [weak self] attemptID, error, refreshReason in
            self?.enqueue {
                guard $0.context(for: attemptID)?.loaderID == loaderID else { return }
                $0.handleResourceFailure(
                    attemptID: attemptID,
                    error: error,
                    refreshReason: refreshReason
                )
            }
        }
        let opaqueURL = URL(
            string: "\(DulcetAVAssetResourceLoaderDelegate.scheme)://playback/\(loaderID.uuidString)"
        )!.appending(queryItems: [URLQueryItem(name: ListenGroup.nameKey, value: plan.sharedName ?? plan.playbackSessionID.rawValue)])
        let asset = AVURLAsset(url: opaqueURL)
        asset.resourceLoader.setDelegate(loader, queue: resourceLoaderQueue)
        let item = AVPlayerItem(asset: asset)
        let context = PlayerItemContext(
            plan: plan, loaderID: loaderID,
            item: item,
            loader: loader,
            isPreloaded: isPreloaded,
            rate: Double(desiredRate)
        )
        beginInOneLot(context)
        if !isPreloaded { loader.begin() }
        if usesAVFoundationMediaStack {
            observe(context)
        }
        return context
    }

    private func observePlayer() {
        playerObservers.append(player.observe(\.status, options: [.new]) { [weak self] observed, change in
            guard change.newValue == .failed else { return }
            let reset = Self.isReset(observed.error)
            self?.enqueue { engine in
                guard engine.player === observed else { return }
                if reset { engine.resetMediaServices() }
                else if let current = engine.current, current.recoveredReset {
                    engine.itemFailed(current, reported: .engine)
                }
            }
        })
        installCrossfadeTimeObserver()
        if let rateObserver { NotificationCenter.default.removeObserver(rateObserver) }
        rateObserver = NotificationCenter.default.addObserver(
            forName: AVPlayer.rateDidChangeNotification, object: player, queue: nil
        ) { [weak self] change in
            guard change.userInfo?[AVPlayer.rateDidChangeReasonKey] == nil,
                  let rate = (change.object as? AVPlayer)?.rate else { return }
            self?.enqueue { $0.groupChangedRate(to: rate) }
        }
        playerObservers.append(
            player.observe(\.timeControlStatus, options: [.initial, .new]) { [weak self] _, _ in
                self?.enqueue { $0.timeControlStatusChanged() }
            }
        )
        playerObservers.append(
            player.observe(\.currentItem, options: [.new]) { [weak self] _, _ in
                self?.enqueue { $0.currentItemChanged() }
            }
        )
    }

    /// Play or Pause pressed on another device. Its reason is missing, which tells it from this
    /// device's own (OBSERVED, macOS 27.3).
    private func groupChangedRate(to rate: Float) {
        guard group != nil, let current, !current.failureEmitted, !current.endEmitted,
              player.currentItem === current.item, player.rate == rate else { return }
        if rate > 0, !current.playRequested {
            guard reactivateAudioSessionIfTakenAway() else { silencePlayer(); return }
            requestStartupPlayback(current)
            updateStartupRecovery(current)
            updateSystemTransport(for: current, isPlaying: true)
            // Paused before its first moment: the status change says nothing about that.
            if current.readyEmitted, !current.pausedAfterProgress {
                emit(.resumed(attemptID: current.plan.attemptID, position: currentPosition(for: current)))
            }
        } else if rate == 0, current.playRequested {
            // A song that has run out stands still too.
            if let end = current.duration, let now = finiteSeconds(current.item.currentTime()), now >= end - 0.3 { return }
            pause(context: current)
            // Before its first moment a pause pressed here is known already. This one isn't.
            if !current.pausedAfterProgress {
                current.pausedAfterProgress = true
                emit(.paused(attemptID: current.plan.attemptID, position: currentPosition(for: current)))
            }
        }
    }

    /// Whether the time moved without this device, which happens only in a session.
    private func groupMovedTime(of context: PlayerItemContext, to position: TimeInterval) -> Bool {
        guard group != nil, context.progressBegan, context.seekTarget == nil, !context.isSeeking else { return false }
        let heard = context.playRequested ? context.lastSampleMonotonic.map {
            max(0, clock.monotonicNow - Double($0.uptimeNanoseconds) / 1_000_000_000)
        } ?? 0 : 0
        return position < context.lastSampledPosition - 0.3 || position > context.lastSampledPosition + heard * Double(desiredRate) + 1
    }

    /// Someone else's seek, or this device catching up. The time up to here was heard; the rest was not.
    private func followGroupTime(of context: PlayerItemContext) {
        guard current === context, !context.endEmitted, let now = finiteSeconds(context.item.currentTime()),
              groupMovedTime(of: context, to: now) else { return }
        let from = context.lastSampledPosition
        context.lastSampledPosition = now
        context.lastSampleMonotonic = .init(uptimeNanoseconds: UInt64(clock.monotonicNow * 1_000_000_000))
        context.stallSince = nil
        context.stallReasserted = false
        emit(.seekCompleted(attemptID: context.plan.attemptID, from: from, to: now))
        updateSystemTransport(for: context, isPlaying: context.playRequested)
    }

    private func observe(_ context: PlayerItemContext) {
        // A crossfade reuses this context with a fresh item on the same asset. Fence on the
        // engine queue as well as at delivery: the replaced item's callbacks may already queue.
        let observedItem = context.item
        context.observers.append(
            observedItem.observe(\.status, options: [.initial, .new]) { [weak self, weak context] item, _ in
                guard let context else { return }
                self?.enqueue {
                    guard context.item === item else { return }
                    $0.itemStatusChanged(context)
                }
            }
        )
        context.observers.append(
            observedItem.observe(\.duration, options: [.new]) { [weak self, weak context] item, _ in
                guard let context else { return }
                self?.enqueue {
                    guard context.item === item else { return }
                    $0.durationChanged(context)
                }
            }
        )
        context.observers.append(
            observedItem.observe(\.seekableTimeRanges, options: [.new]) { [weak self, weak context] item, _ in
                guard let context else { return }
                self?.enqueue {
                    guard context.item === item else { return }
                    $0.durationChanged(context)
                }
            }
        )
        let center = NotificationCenter.default
        context.notificationObservers.append(
            center.addObserver(
                forName: AVPlayerItem.timeJumpedNotification, object: observedItem, queue: nil
            ) { [weak self, weak context, weak observedItem] _ in
                guard let context, let observedItem else { return }
                self?.enqueue {
                    guard context.item === observedItem else { return }
                    $0.followGroupTime(of: context)
                }
            }
        )
        context.notificationObservers.append(
            center.addObserver(
                forName: .AVPlayerItemDidPlayToEndTime,
                object: observedItem,
                queue: nil
            ) { [weak self, weak context, weak observedItem] _ in
                guard let context, let observedItem else { return }
                self?.enqueue {
                    guard context.item === observedItem else { return }
                    $0.itemEnded(context)
                }
            }
        )
        context.notificationObservers.append(
            center.addObserver(
                forName: .AVPlayerItemFailedToPlayToEndTime,
                object: observedItem,
                queue: nil
            ) { [weak self, weak context, weak observedItem] notification in
                guard let context, let observedItem else { return }
                // A decode failure arrives HERE, with the item still `readyToPlay` and its
                // `error` nil: without this the engine reported it as its own `.engine` failure.
                let error = notification.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
                let reset = Self.isReset(error)
                let failure = error.map(DulcetApplePlaybackErrorSanitizer.avFoundationFailure)
                self?.enqueue {
                    guard context.item === observedItem else { return }
                    if reset, $0.isActive(context) { $0.resetMediaServices() }
                    else { $0.itemFailed(context, reported: failure) }
                }
            }
        )
        context.notificationObservers.append(
            center.addObserver(
                forName: .AVPlayerItemPlaybackStalled,
                object: observedItem,
                queue: nil
            ) { [weak self, weak context, weak observedItem] _ in
                guard let context, let observedItem else { return }
                self?.enqueue {
                    guard context.item === observedItem else { return }
                    $0.beginBuffering(context)
                }
            }
        )
    }

    private func itemStatusChanged(_ context: PlayerItemContext) {
        guard isActive(context) else { return }
        switch context.item.status {
        case .readyToPlay:
            prerollPreparedIncomingIfReady()
            if usesAVFoundationMediaStack, !context.knowsPackets { findPackets(context) }
            let duration = finiteSeconds(context.item.duration)
            itemBecameReady(context, duration: duration, seekability: seekability(context))
        case .failed:
            if Self.isReset(context.item.error) { resetMediaServices(); return }
            if droppedAtItsTurn(context) { openAgain(context) } else { itemFailed(context) }
        case .unknown:
            break
        @unknown default:
            itemFailed(context)
        }
    }

    private func itemBecameReady(
        _ context: PlayerItemContext,
        duration: TimeInterval?,
        seekability: DulcetPlaybackSeekability
    ) {
        guard isActive(context), !context.readyEmitted else { return }
        Self.log.notice("start stage engine ready")
        context.readyEmitted = true
        context.duration = duration
        context.seekability = seekability
        if current === context {
            noteAudible(context)
            noteLinkRoom(context, at: 0)
        }
        if context.rebuilding { restoreCheckpoint(context) }
        if context.previousSeekability != nil {
            // Both attempts already reported Ready before the reset.
            emit(.observationResynced(attemptID: context.plan.attemptID, snapshot: context.snapshot()))
            if current === context {
                openingSilence?.end()
                publishNowPlaying(context)
            }
            return
        }
        emit(
            .ready(
                attemptID: context.plan.attemptID,
                duration: duration,
                seekability: seekability
            )
        )
        if current === context {
            openingSilence?.end()
            installCrossfadeTimeObserver()
            publishNowPlaying(context)
            updateStartupRecovery(context)
        }
    }

    private func noteAudible(_ context: PlayerItemContext) {
        context.loader.noteAudible(duration: context.duration, rate: Double(desiredRate))
    }

    /// The sound goes to an output that wants a song's beginning in one lot (``DulcetPlaybackLot``).
    public var beginsInOneLot: Bool { audioSession.beginsInOneLot }
    /// The active external output's name, or nil for the device itself.
    public var outputName: String? { audioSession.outputName }
    private func beginInOneLot(_ context: PlayerItemContext) {
        context.loader.beginInOneLot(of: beginsInOneLot ? context.duration ?? context.plan.duration : nil)
    }

    /// What the song that plays left of the link when it was last looked at. The owner asks on its own thread.
    public var linkRoom: DulcetPlaybackLinkRoom { room.withLock { $0.link } }
    public var isLinkSlow: Bool { linkPace.isSlow }
    /// And up to where in it the music was here without a gap.
    public var loadedUntil: TimeInterval { room.withLock { $0.loadedUntil + $0.shift } }

    private let spares = OSAllocatedUnfairLock<@Sendable () -> Bool>(initialState: { false })
    /// While `wanted` says so, or in Low Data Mode, no more of the next song is read in advance than its beginning.
    public func spareLink(while wanted: @escaping @Sendable () -> Bool) { spares.withLock { $0 = wanted } }

    private func noteLinkRoom(_ context: PlayerItemContext, at position: TimeInterval) {
        let end = context.item.loadedTimeRanges.lazy.map(\.timeRangeValue)
            .first { $0.start.seconds <= position + 0.1 && $0.end.seconds > position }?.end.seconds ?? position
        needsWholeLink = !context.loader.leavesRoom && end - position < (needsWholeLink ? Self.plentyInHand : Self.littleInHand)
        let left = context.loader.room(inHand: end - position)
        let shift = shownTime(0, of: context, clamped: false)
        guard room.withLock({ was in defer { was = (left, end, shift) }; return was.link != left }) else { return }
        Self.log.info("room on the link=\(String(describing: left), privacy: .public) position=\(position, privacy: .public)")
    }

    private func settleMetadataRefills() {
        guard !handingOver, !metadataRefills.isEmpty else { return }
        let currentID = current?.loaderID
        let waitsForNext = preloaded?.loader.isWhole == false
        let waitsForCurrent = current.map {
            $0.endEmitted || $0.failureEmitted ? waitsForNext : $0.buffering || !$0.loader.isWhole
        } ?? false
        metadataRefills.removeAll { refill in
            if refill.loaderID == currentID ? waitsForNext : waitsForCurrent { return false }
            refill.start()
            return true
        }
    }

    /// Current playback comes before the preload (spec §12.8), on the link too. Everything that ends
    /// the wait is an event, so ``emit(_:)`` settles this each time.
    private func settlePreparation() {
        settleMetadataRefills()
        guard let preloaded else {
            current?.loader.stepAside(false)
            return
        }
        let waits = current.map {
            $0.playRequested && !$0.endEmitted && !$0.failureEmitted &&
                ($0.isSeeking || !$0.readyEmitted || $0.buffering || needsWholeLink)
        } ?? false
        preloaded.loader.setHeld(waits, interrupting: current?.buffering == true)
        // Its beginning has the link to itself, so that a Next finds it soon. The playing song has enough for that long.
        if let current {
            current.loader.stepAside(!waits && current.playRequested && current.progressBegan && preloaded.loader.awaitsFirstBytes
                && room.withLock { $0.loadedUntil } - current.lastSampledPosition >= Self.littleInHand)
        }
        // It goes on from this one without a gap, and the output wants that much ahead.
        if let current, let end = exit ?? current.duration, current.progressBegan,
           end - current.lastSampledPosition < Self.outputReach { preloaded.loader.beginInOneLot(of: nil) }
        if !waits, let current, current.progressBegan, current.loader.leavesRoom {
            preloaded.loader.readOn(whole: !current.loader.hasPendingRequests && !DulcetLowDataMode.isOn && !spares.withLock { $0 }(),
                duration: preloaded.duration ?? preloaded.plan.duration)
        }
    }

    private func durationChanged(_ context: PlayerItemContext) {
        guard isActive(context), let duration = finiteSeconds(context.item.duration) else { return }
        updateDuration(context, duration: duration, seekability: seekability(context))
    }

    private func updateDuration(
        _ context: PlayerItemContext,
        duration: TimeInterval,
        seekability: DulcetPlaybackSeekability
    ) {
        guard isActive(context), duration.isFinite, duration > 0 else { return }
        let durationChanged = context.duration == nil || abs((context.duration ?? 0) - duration) > 0.001
        let seekabilityChanged = context.seekability != seekability
        guard durationChanged || seekabilityChanged else { return }
        context.duration = duration
        context.seekability = seekability
        if durationChanged { emit(.durationChanged(attemptID: context.plan.attemptID, duration: duration)) }
        if seekabilityChanged, context.readyEmitted {
            // The core routes remote seeks from its observation, not command-center flags.
            // Resync the existing attempt without sending another Ready or resetting progress.
            emit(.observationResynced(attemptID: context.plan.attemptID, snapshot: context.snapshot()))
        }
        if current === context {
            noteAudible(context)
            if durationChanged {
                cancelScheduledStart()
                installCrossfadeTimeObserver()
            }
            if context.readyEmitted { publishNowPlaying(context) }
        }
    }

    private func itemEnded(_ context: PlayerItemContext) {
        if current === context, !context.endEmitted {
            Self.log.notice("item ended position=\(context.lastSampledPosition, privacy: .public)")
        }
        guard isActive(context), !context.endEmitted else { return }
        if current === context, entrance != nil {
            if beginChange(outgoing: context) { return }
            dropMissedChange()
        }
        context.endEmitted = true
        context.cancelStartupRecovery()
        emit(
            .endedNaturally(
                attemptID: context.plan.attemptID,
                finalPosition: finiteSeconds(context.item.duration) ?? context.lastSampledPosition
            )
        )
        updateSystemTransport(for: context, isPlaying: false)
        if current === context, let incoming = preloaded, incoming.loadingMix != nil,
           !incoming.failureEmitted, !incoming.waitingForRefresh {
            // Never hold an ended queue for track discovery. A completion already on the
            // main actor can only touch the discarded item. Reuse its loader.
            context.loader.drain()
            incoming.loader.drain()
            incoming.invalidate()
            incoming.loadingMix = nil
            incoming.plan.soundCheckSession?.bypass()
            player.removeAllItems()
            incoming.cloneItem()
            observe(incoming)
            player.insert(incoming.item, after: nil)
            promotePreloaded(outgoing: context, incoming: incoming, retainingTail: false)
            if incoming.playRequested { playWhenRestored() }
            confirmTakeover(incoming)
            return
        }
        if current === context, let incoming = preloaded,
           preparedCrossfadeIncoming?.context === incoming,
           !incoming.failureEmitted, !incoming.waitingForRefresh {
            // If the boundary arrives before preparation finishes, hand over without overlap.
            // The same player finishes preparing; the outgoing decoder is never reopened.
            promotePreparedIncoming(outgoing: context, incoming: incoming, retainingTail: false)
        }
        if current === context, preloaded == nil {
            context.playRequested = false
            if overlap != nil { endOverlap() }
            scheduleAudioSessionDeactivationAfterGrace()
        }
        updateSampler()
    }

    /// The player finishes its own advance past an ended song after reporting the end, and can take
    /// the song just put in its place with it: an empty queue and silence. Look only once it has
    /// settled. Until then it also reports an empty queue while the insertion is still pending, and
    /// a second item would play the song twice.
    private func confirmTakeover(_ context: PlayerItemContext, triesLeft: Int = 3) {
        guard triesLeft > 0 else { return }
        queue.asyncAfter(deadline: .now() + 1) { [weak self, weak context, item = context.item] in
            guard let self, let context, self.current === context, context.item === item,
                  self.player.items().isEmpty, !context.progressBegan, !context.endEmitted,
                  !context.failureEmitted, !context.waitingForRefresh, item.status != .failed,
                  // An item that ended keeps its last position, a dropped one stands at zero.
                  !(item.currentTime().seconds > 0) else { return }
            Self.log.notice("queue dropped the song that took over")
            self.openAgain(context)
            self.confirmTakeover(context, triesLeft: triesLeft - 1)
        }
    }

    private func openAgain(_ context: PlayerItemContext) {
        let dropped = context.item
        context.invalidate()
        context.cloneItem()
        observe(context)
        player.insert(context.item, after: nil)
        // Still in the queue, it would stand in front of its own second try.
        if player.items().contains(where: { $0 === dropped }) { player.remove(dropped) }
        if context.playRequested {
            requestStartupPlayback(context)
            playWhenRestored()
        }
        updateStartupRecovery(context)
    }

    /// OBSERVED on tvOS 27.0 (2026-12-25, a FLAC of 2 Mbit/s): when a song ends in the very moment the next one has become
    /// ready, AVPlayer fails to take that one over (-12860). Nothing is wrong with it, and opened once more it plays.
    private func droppedAtItsTurn(_ context: PlayerItemContext) -> Bool {
        guard current === context, preloaded == nil, !context.openedAgain, !context.progressBegan, !context.endEmitted,
              !context.failureEmitted, !context.waitingForRefresh,
              ((context.item.error as NSError?)?.userInfo[NSUnderlyingErrorKey] as? NSError)?.code == -12860 else { return false }
        Self.log.notice("the player failed to take over the next song; opened once more")
        context.openedAgain = true
        return true
    }

    private static func isReset(_ error: Error?) -> Bool {
        guard let error = error as NSError? else { return false }
        return error.domain == AVFoundationErrorDomain && error.code == -11819 // AVErrorMediaServicesWereReset (iOS)
    }

    // Item, player and session can report the same daemon death in either
    // order. Retire both decoders together. Their queued observers are
    // fenced by identity. Allow one rebuild per current attempt.
    private func resetMediaServices(notification: Bool = false) {
        guard usesAVFoundationMediaStack, let old = current, !old.failureEmitted,
              !old.endEmitted, !old.waitingForRefresh else { return }
        if notification && old.recoveredReset {
            // Session reports can outlive the entire rebuild. Only a failure from a
            // replacement decoder establishes another crash in this attempt.
            if old.playRequested { _ = reactivateAudioSessionIfTakenAway() }
            return
        }
        guard !old.recoveredReset else { itemFailed(old, reported: .engine); return }
        guard let resource = old.plan.resource as? any DulcetPlaybackResourceLoading else { return }
        audioSessionNeedsActivation = true
        let next = preloaded
        let checkpoint = old.lastSampledPosition
        // Transfer ownership before invalidating the old decoder. Its late callback
        // must neither reject the command nor trigger the owner's autoplay.
        let pending = old.pendingSeek
        old.pendingSeek = nil
        let previousPlayer = player
        playerObservers.forEach { $0.invalidate() }
        playerObservers.removeAll()
        old.loader.drain()
        preloaded?.loader.drain()
        endOverlap()
        discardPreparedIncomingPlayer()
        // Ending the tail can arm the next fade. Remove its observers on their original player.
        removeCrossfadeTimeObserver()
        old.invalidate()
        preloaded?.invalidate()
        preloaded = nil
        player = AVQueuePlayer()
        player.volume = previousPlayer.volume
        player.isMuted = previousPlayer.isMuted
        player.actionAtItemEnd = previousPlayer.actionAtItemEnd
        previousPlayer.pause()
        previousPlayer.removeAllItems()
        group?.join(player)
        openingSilence?.end()
        let fresh = makeContext(plan: old.plan, resource: resource, isPreloaded: false)
        fresh.recoveredReset = true
        fresh.lastSampledPosition = checkpoint
        fresh.pendingSeek = pending
        fresh.systemDurationHint = old.systemDuration
        fresh.progressStartWallClock = old.progressStartWallClock
        fresh.progressBegan = old.progressBegan
        fresh.pausedAfterProgress = old.pausedAfterProgress
        fresh.rebuilding = true
        fresh.previousSeekability = old.readyEmitted ? old.seekability : nil
        current = fresh
        noteAudible(fresh)
        observePlayer()
        if old.playRequested {
            guard reactivateAudioSessionIfTakenAway() else { itemFailed(fresh, reported: .engine); return }
            requestStartupPlayback(fresh)
            beginBuffering(fresh)
            updateStartupRecovery(fresh)
        }
        publishNowPlaying(fresh)
        updateSampler()
        attachWhenMixed(fresh)
        if let next { preload(next.plan, rebuilding: next, commandID: .init("reset-preload")) { _ in } }
    }

    private func restoreCheckpoint(_ context: PlayerItemContext) {
        guard current === context, !context.failureEmitted, !context.waitingForRefresh else { return }
        if context.canSeek {
            if context.isSeeking {
                issueSeek(context)
                return
            }
            if context.lastSampledPosition > 0 {
                seek(commandID: .init("reset-position"), position: context.lastSampledPosition) { _ in }
                return
            }
        }
        context.cancelPendingSeek()
        updateSampler()
        context.lastSampledPosition = 0
        finishRebuild(context)
    }

    private func finishRebuild(_ context: PlayerItemContext) {
        context.rebuilding = false
        guard context.playRequested, !context.failureEmitted, !context.waitingForRefresh else { return }
        playWhenRestored()
    }

    private func itemFailed(_ context: PlayerItemContext, reported: DulcetPlaybackFailure? = nil) {
        guard isActive(context), !context.failureEmitted, !context.waitingForRefresh else { return }
        let pending = context.pendingSeek
        context.pendingSeek = nil
        context.failureEmitted = true
        if preparedCrossfadeIncoming?.context === context { discardPreparedIncomingPlayer() }
        context.cancelStartupRecovery()
        stopPresentingAsPlaying(afterFailureOf: context)
        let failure = context.item.error.map { closedFailure(for: $0) } ?? reported ?? closedFailure(for: nil)
        Self.log.notice("item failed transport=\(failure == .transport, privacy: .public) position=\(context.lastSampledPosition, privacy: .public) current=\(self.current === context, privacy: .public)")
        if context.progressBegan {
            emit(
                .failedAfterPartial(
                    attemptID: context.plan.attemptID,
                    position: context.lastSampledPosition,
                    error: failure
                )
            )
        } else {
            emit(.failedBeforeStart(attemptID: context.plan.attemptID, error: failure))
        }
        pending?.reject(.failed(failure))
    }

    private func handleResourceFailure(
        attemptID: DulcetPlaybackAttemptID,
        error: DulcetPlaybackFailure,
        refreshReason: DulcetPlaybackSourceRefreshReason?
    ) {
        guard let context = context(for: attemptID), !context.failureEmitted else { return }
        Self.log.notice("resource failed transport=\(error == .transport, privacy: .public) position=\(context.lastSampledPosition, privacy: .public) current=\(self.current === context, privacy: .public)")
        if refreshReason == .unauthorized || refreshReason == .expired {
            context.cancelPendingSeek()
            context.waitingForRefresh = true
            if preparedCrossfadeIncoming?.context === context { discardPreparedIncomingPlayer() }
            context.cancelStartupRecovery()
            // Only the CURRENT item may pause the shared player. A preloaded item that needs a
            // refresh is reported and dropped by its owner; pausing here would silence the song
            // that is playing, with no Paused event, for a failure that is not its own.
            if context === current {
                context.playRequested = false
                updateSampler()
                endOverlap()
                silencePlayer()
                updateSystemTransport(for: context, isPlaying: false)
            }
            emit(
                .sourceRefreshRequired(
                    attemptID: attemptID,
                    reason: refreshReason!
                )
            )
            return
        }
        let pending = context.pendingSeek
        context.pendingSeek = nil
        context.failureEmitted = true
        if preparedCrossfadeIncoming?.context === context { discardPreparedIncomingPlayer() }
        context.cancelStartupRecovery()
        stopPresentingAsPlaying(afterFailureOf: context)
        if context.progressBegan {
            emit(
                .failedAfterPartial(
                    attemptID: attemptID,
                    position: context.lastSampledPosition,
                    error: error
                )
            )
        } else {
            emit(.failedBeforeStart(attemptID: attemptID, error: error))
        }
        pending?.reject(.failed(error))
    }

    /// A failed current item is not playing, and the system must not say it is: left as it was,
    /// the lock screen, Control Center and a headset kept offering Pause for an item that had
    /// stopped, and its elapsed time went on counting up. Shown as paused, the system offers Play,
    /// which the owner turns into Try Again (spec §12.1, §15). The player is paused too, so audio
    /// already buffered does not go on sounding under a failure. A failed PRELOADED item leaves
    /// the current one alone: its failure is not the current item's.
    private func stopPresentingAsPlaying(afterFailureOf context: PlayerItemContext) {
        guard context === current else { return }
        interruptionWasPlaying = false
        endOverlap()
        context.playRequested = false
        updateSampler()
        silencePlayer()
        updateSystemTransport(for: context, isPlaying: false, rateOverride: 0)
    }

    private func currentItemChanged() {
        guard let outgoing = current, let incoming = preloaded else { return }
        if entrance != nil {
            if player.currentItem == nil, !beginChange(outgoing: outgoing) { dropMissedChange() }
            return
        }
        if player.currentItem == nil, preparedCrossfadeIncoming?.context === incoming,
           !incoming.failureEmitted, !incoming.waitingForRefresh {
            promotePreparedIncoming(outgoing: outgoing, incoming: incoming, retainingTail: false)
            return
        }
        guard player.currentItem === incoming.item else { return }
        promotePreloaded(outgoing: outgoing, incoming: incoming, retainingTail: false)
    }

    // MARK: - A change made ahead (DJ mode)

    /// A change file begins in the sound of the song before and comes up in it, evenly, in this time. It is the shortest
    /// curve AVFoundation draws; from the sample it is set to (OBSERVED on macOS 27).
    private static let handover: TimeInterval = 0.025

    /// The song that plays goes down where the change made for it comes up, as long as the player that goes on from there
    /// stands ready. Otherwise it plays to its own end. By its volume curve: an end time set on a song that plays takes
    /// 70 to 200 ms out of it in that moment (OBSERVED on macOS 27), a curve takes nothing.
    private func settleExit() {
        guard usesAVFoundationMediaStack, let current else { return }
        var leaves: TimeInterval?
        if let exit, preparedCrossfadeIncoming?.isPrerolled == true,
           (current.seekTarget ?? current.lastSampledPosition) < exit - 0.2 {
            leaves = exit - current.ahead
        }
        guard current.leavesAt != leaves else { return }
        current.leavesAt = leaves
        let item = current.item
        let gain = current.mixedVolume ?? 1
        let way = leaves.map { CMTimeRange(start: exact($0), duration: exact(Self.handover)) }
        DispatchQueue.main.async { MainActor.assumeIsolated { Self.setCurve(item, gain: gain, down: way) } }
    }

    @MainActor private static func setCurve(_ item: AVPlayerItem, gain: Float, down way: CMTimeRange?) {
        #if !os(tvOS)
        let taps = item.audioMix?.inputParameters ?? []
        #endif
        let mix = AVMutableAudioMix()
        mix.inputParameters = item.tracks.compactMap(\.assetTrack).filter { $0.mediaType == .audio }.map { track in
            let input = AVMutableAudioMixInputParameters(track: track)
            input.setVolume(gain, at: .zero)
            if let way { input.setVolumeRamp(fromStartVolume: gain, toEndVolume: 0, timeRange: way) }
            #if !os(tvOS)
            input.audioTapProcessor = taps.first { $0.trackID == track.trackID }?.audioTapProcessor
            #endif
            return input
        }
        item.audioMix = mix
    }

    /// The song before has left off. False when it didn't do so where the change begins: the file would then
    /// repeat what was just heard.
    private func beginChange(outgoing: PlayerItemContext) -> Bool {
        guard let exit, let incoming = preloaded, !incoming.failureEmitted, !incoming.waitingForRefresh,
              preparedCrossfadeIncoming?.context === incoming, hasReached(exit, in: outgoing) else { return false }
        promotePreparedIncoming(outgoing: outgoing, incoming: incoming, retainingTail: false)
        return true
    }

    /// To the nearest millionth of a second: a hair less would cost a sample.
    private func exact(_ seconds: TimeInterval) -> CMTime {
        CMTime(value: Int64((seconds * 1_000_000).rounded()), timescale: 1_000_000)
    }

    private func hasReached(_ exit: TimeInterval, in outgoing: PlayerItemContext) -> Bool {
        let position = max(outgoing.lastSampledPosition, finiteSeconds(outgoing.item.currentTime()) ?? 0)
        return abs(position - exit) < 0.6
    }

    private func dropMissedChange() {
        guard let preloaded else { return }
        Self.log.notice("change missed")
        let attemptID = preloaded.plan.attemptID
        discardPreloadedItem(preloaded)
        emit(.failedBeforeStart(attemptID: attemptID, error: .unsupportedPlan))
    }

    /// The song that came in is the one that plays from now on.
    private func finishChange(skipped: Bool = false) {
        guard let change, let current else { return }
        let position = shownTime(current.lastSampledPosition, of: current)
        self.change = nil
        let before = change.before.attemptID
        emit(skipped ? .skipped(attemptID: before, position: position, reason: .user)
            : .endedNaturally(attemptID: before, finalPosition: position))
        if change.leadsNowhere {
            current.loader.drain()
            silencePlayer()
            player.removeAllItems()
            current.invalidate()
            self.current = nil
            scheduleAudioSessionDeactivationAfterGrace()
            return
        }
        emit(.advancedToPreloaded(oldAttemptID: before, newAttemptID: current.plan.attemptID))
        artworkBySession = artworkBySession.filter { $0.key == current.plan.playbackSessionID }
        if current.progressBegan {
            let now = clock.wallClockNow
            current.progressStartWallClock = now
            emit(.playbackProgressBegan(attemptID: current.plan.attemptID, wallClock: now,
                mediaPosition: current.lastSampledPosition))
        }
        publishNowPlaying(current)
        if crossfadeDuration == 0, overlap == nil, preparedCrossfadeIncoming == nil { removeCrossfadeTimeObserver() }
    }

    /// Next while a change is heard: straight to where the song that comes in stands alone.
    private func leaveChange() {
        guard let change, let current else { return }
        finishChange(skipped: true)
        guard !change.leadsNowhere, current.lastSampledPosition < change.entrance.takesOver else { return }
        seek(commandID: .init("leave-change"), position: change.entrance.takesOver) { _ in }
    }

    /// Next before the change has begun: the next song comes in where it takes over. The one that plays goes on
    /// until the other player stands there, so nothing falls silent in between.
    private func skipIntoChange(_ completion: @escaping @Sendable (Bool) -> Void) {
        guard let entrance, let incoming = preloaded, let outgoing = current, outgoing.playRequested,
              !outgoing.failureEmitted, !outgoing.rebuilding, !audioSessionNeedsActivation,
              !incoming.failureEmitted, !incoming.waitingForRefresh, incoming.canSeek,
              let prepared = preparedCrossfadeIncoming, prepared.context === incoming, !prepared.rewinding,
              prepared.player.status == .readyToPlay, incoming.item.status == .readyToPlay else {
            completion(false)
            return
        }
        cancelScheduledStart()
        prepared.rewinding = true
        prepared.isPrerolled = false
        prepared.prerollToken = nil
        prepared.player.cancelPendingPrerolls()
        settleExit()
        prepared.player.seek(to: landing(entrance.takesOver, in: incoming), toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] finished in
            guard let self else { completion(false); return }
            self.enqueue { engine in
                prepared.rewinding = false
                guard finished, engine.preparedCrossfadeIncoming === prepared, engine.current === outgoing,
                      engine.preloaded === incoming, outgoing.playRequested, !outgoing.endEmitted else {
                    completion(false)
                    return
                }
                outgoing.cancelPendingSeek()
                outgoing.cancelStartupRecovery()
                outgoing.endEmitted = true
                engine.emit(.skipped(attemptID: outgoing.plan.attemptID,
                    position: engine.currentPosition(for: outgoing), reason: .user))
                incoming.lastSampledPosition = entrance.takesOver
                engine.promotePreparedIncoming(outgoing: outgoing, incoming: incoming, retainingTail: false)
                completion(true)
            }
        }
    }

    /// The song a listener would name now.
    private var shownPlan: DulcetPlaybackPlan? { change?.before ?? current?.plan }

    /// A place in the file as the time of the song that shows.
    private func shownTime(_ place: TimeInterval, of context: PlayerItemContext, clamped: Bool = true) -> TimeInterval {
        guard let entrance = context.plan.entrance else { return place }
        if let change, context === current {
            let time = entrance.exitAt + place
            return clamped ? min(time, change.duration ?? time) : time
        }
        return clamped ? max(0, place + entrance.offset) : place + entrance.offset
    }

    /// Where in the file the song that shows is at `time`; nil for a part of it the file doesn't have.
    private func place(at time: TimeInterval) -> TimeInterval? {
        guard let entrance = current?.plan.entrance else { return time }
        // While a change is heard, the rest of the song before it is only in that song's own file.
        if change != nil { return (entrance.exitAt ..< entrance.exitAt + entrance.takesOver).contains(time) ? time - entrance.exitAt : nil }
        return time - entrance.offset >= entrance.takesOver ? time - entrance.offset : nil
    }

    /// An event of a file that begins with a change, in the time of the song that shows; nil for what nobody is told yet.
    private func told(_ event: DulcetPlaybackEvent) -> DulcetPlaybackEvent? {
        guard let context = context(for: event.attemptID), let entrance = context.plan.entrance else { return event }
        let running = change != nil && context === current
        let shown = running ? change!.before.attemptID : event.attemptID
        func time(_ place: TimeInterval) -> TimeInterval { shownTime(place, of: context) }
        func whole(_ duration: TimeInterval) -> TimeInterval { max(0, duration + entrance.offset) }
        switch event {
        case let .ready(attemptID, duration, seekability):
            return .ready(attemptID: attemptID, duration: duration.map(whole), seekability: seekability)
        case let .durationChanged(attemptID, duration):
            return .durationChanged(attemptID: attemptID, duration: whole(duration))
        case let .playbackProgressBegan(attemptID, wallClock, position):
            return running ? nil : .playbackProgressBegan(attemptID: attemptID, wallClock: wallClock, mediaPosition: time(position))
        case let .buffering(_, position): return .buffering(attemptID: shown, position: time(position))
        case let .bufferingEnded(_, position): return .bufferingEnded(attemptID: shown, position: time(position))
        case let .paused(_, position): return .paused(attemptID: shown, position: time(position))
        case let .resumed(_, position): return .resumed(attemptID: shown, position: time(position))
        case let .positionChanged(_, position, instant):
            return .positionChanged(attemptID: shown, mediaPosition: time(position), monotonicTime: instant)
        case let .seekCompleted(_, from, to): return .seekCompleted(attemptID: shown, from: time(from), to: time(to))
        case let .seekFailed(_, from, to): return .seekFailed(attemptID: shown, from: time(from), to: time(to))
        case let .endedNaturally(attemptID, position): return .endedNaturally(attemptID: attemptID, finalPosition: time(position))
        case let .skipped(_, position, reason): return .skipped(attemptID: shown, position: time(position), reason: reason)
        case let .failedAfterPartial(attemptID, position, error):
            return .failedAfterPartial(attemptID: attemptID, position: time(position), error: error)
        case let .routeChanged(_, old, new, didPause, lostOutput):
            return .routeChanged(attemptID: shown, old: old, new: new, didPause: didPause, lostOutput: lostOutput)
        case let .interruptionBegan(_, shouldResume): return .interruptionBegan(attemptID: shown, shouldResume: shouldResume)
        case let .interruptionEnded(_, shouldResume): return .interruptionEnded(attemptID: shown, shouldResume: shouldResume)
        case let .rateChanged(_, rate): return .rateChanged(attemptID: shown, rate: rate)
        case let .engineTornDown(_, reason): return .engineTornDown(attemptID: shown, reason: reason)
        case let .observationResynced(_, snapshot):
            return .observationResynced(attemptID: shown, snapshot: DulcetPlaybackObservationSnapshot(
                status: snapshot.status, mediaPosition: snapshot.mediaPosition.map(time),
                duration: running ? change?.duration : snapshot.duration.map(whole), seekability: snapshot.seekability,
                rate: snapshot.rate, progressStartWallClock: snapshot.progressStartWallClock))
        case .preparing, .failedBeforeStart, .attemptReplaced, .advancedToPreloaded, .sourceRefreshRequired, .entranceBegan:
            return event
        }
    }

    /// What the end of the current item would do, now, and with a skip in place of the end.
    private func takeOverPreloaded(_ attemptID: DulcetPlaybackAttemptID) -> Bool {
        guard let outgoing = current, outgoing.playRequested, !outgoing.failureEmitted, !outgoing.rebuilding,
              !audioSessionNeedsActivation, let incoming = preloaded, incoming.plan.attemptID == attemptID,
              incoming.isOpen, !incoming.failureEmitted, !incoming.waitingForRefresh,
              incoming.loadingMix == nil else { return false }
        let hasOwnPlayer = preparedCrossfadeIncoming?.context === incoming
        guard hasOwnPlayer || !usesAVFoundationMediaStack ||
                player.items().contains(where: { $0 === incoming.item }) else { return false }
        endOverlap()
        outgoing.cancelPendingSeek()
        outgoing.cancelStartupRecovery()
        if !outgoing.endEmitted {
            outgoing.endEmitted = true
            emit(.skipped(attemptID: outgoing.plan.attemptID, position: currentPosition(for: outgoing), reason: .user))
        }
        if hasOwnPlayer {
            if let prepared = preparedCrossfadeIncoming, let start = prepared.scheduledStart {
                // Its start was set for the natural end, up to 0.8 s from here.
                let now = CMClockGetTime(CMClockGetHostTimeClock())
                if start > now {
                    prepared.scheduledStart = now
                    prepared.player.setRate(desiredRate, time: .zero, atHostTime: now)
                }
            }
            promotePreparedIncoming(outgoing: outgoing, incoming: incoming, retainingTail: false)
        } else {
            beginInOneLot(incoming)
            if usesAVFoundationMediaStack, player.currentItem !== incoming.item { player.advanceToNextItem() }
            promotePreloaded(outgoing: outgoing, incoming: incoming, retainingTail: false)
            playWhenRestored()
            // The song before may have ended just now, and the player's own advance then takes this one along.
            if usesAVFoundationMediaStack { confirmTakeover(incoming) }
        }
        return true
    }

    /// Whether the prepared item has its opening, so that `takeOverPreloaded` makes sense. Asked by the
    /// owner on its own thread.
    public func holdsOpenPreload(_ attemptID: DulcetPlaybackAttemptID) -> Bool {
        heldPreload.withLock { $0?.attemptID == attemptID ? $0?.loader : nil }?.latestContentInformation != nil
    }

    public func holdsWholePreload(_ attemptID: DulcetPlaybackAttemptID) -> Bool {
        heldPreload.withLock { $0?.attemptID == attemptID ? $0?.loader : nil }?.isWhole == true
    }

    private func promotePreloaded(
        outgoing: PlayerItemContext, incoming: PlayerItemContext, retainingTail: Bool
    ) {
        // After a Next nothing of the song before is left to hear.
        let begun = outgoing.endEmitted ? nil : entrance
        if !outgoing.endEmitted {
            outgoing.endEmitted = true
            outgoing.cancelStartupRecovery()
            if begun == nil {
                emit(.endedNaturally(
                    attemptID: outgoing.plan.attemptID,
                    finalPosition: retainingTail ? outgoing.lastSampledPosition :
                        (finiteSeconds(outgoing.item.duration) ?? outgoing.lastSampledPosition)
                ))
            }
        }
        crossfadeDuration = 0
        if !retainingTail {
            if overlap != nil { endOverlap() }
            removeCrossfadeTimeObserver()
            outgoing.loader.drain()
        }
        outgoing.invalidate()
        if begun == nil {
            emit(.advancedToPreloaded(
                oldAttemptID: outgoing.plan.attemptID, newAttemptID: incoming.plan.attemptID
            ))
        }
        incoming.isPreloaded = false
        // The listener asked for music, not for one item: the preloaded item inherits the
        // outgoing item's play request. Without this the sampler -- which only samples a context
        // whose play was requested -- never sees the new item progress, so it never reports
        // PlaybackProgressBegan and the play is never scrobbled, while audio is plainly playing.
        incoming.playRequested = outgoing.playRequested
        // Its silence goes with the song that was opening. This one may already be past its Ready,
        // which would have ended it; if not, it begins its own.
        openingSilence?.end()
        if incoming.playRequested { requestStartupPlayback(incoming) }
        current = incoming
        preloaded = nil
        if let begun {
            change = Change(before: outgoing.plan, duration: outgoing.systemDuration, entrance: begun)
            Self.log.notice("change began position=\(incoming.lastSampledPosition, privacy: .public)")
            emit(.entranceBegan(attemptID: incoming.plan.attemptID))
        }
        updateSampler()
        outgoing.loader.stepAside(false)
        incoming.loader.setHeld(false)
        // The listener is waiting now: a read lost while the song was prepared goes out again at once.
        (incoming.plan.resource as? any DulcetPlaybackResourceLoading)?.wakeTransportRetries(topologyChanged: false)
        noteAudible(incoming)
        artworkBySession = artworkBySession.filter {
            $0.key == incoming.plan.playbackSessionID || $0.key == change?.before.playbackSessionID
        }
        activeAudioSessionID = incoming.plan.playbackSessionID
        cancelAudioSessionGrace?()
        cancelAudioSessionGrace = nil
        // The new song owns the controls even if its decoder is still opening.
        publishNowPlaying(incoming)
        updateStartupRecovery(incoming)
    }

    // A native advance between tapped items paused the media clock for
    // 240 ms on macOS. Preroll the next decoder even with no overlap.
    private var needsPreparedDecoder: Bool {
        // It is a second player, and the session holds the first.
        if group != nil { return false }
        if entrance != nil { return true }
        #if os(tvOS)
        return crossfadeDuration > 0
        #else
        return crossfadeDuration > 0 || current?.taps.isEmpty == false || preloaded?.taps.isEmpty == false
        #endif
    }

    /// When an item was already attached to the native queue, reuse its resource loader, and its
    /// asset unless a read was cut off. There is no second plan or fetcher.
    private func prepareCrossfadeIncomingIfNeeded() {
        guard usesAVFoundationMediaStack, needsPreparedDecoder,
              preparedCrossfadeIncoming == nil, let current, current.loadingMix == nil,
              let incoming = preloaded, incoming.loadingMix == nil,
              !incoming.failureEmitted, !incoming.waitingForRefresh else { return }
        if player.items().contains(where: { $0 === incoming.item }) {
            incoming.loader.drain()
            player.remove(incoming.item)
            incoming.invalidate()
            incoming.cloneItem()
            observe(incoming)
            #if !os(tvOS)
            updateEQ(incoming)
            #endif
        }
        let incomingPlayer = makeCrossfadePlayer(incoming.item)
        incomingPlayer.volume = 0
        incomingPlayer.actionAtItemEnd = .advance
        let prepared = PreparedCrossfadeIncoming(player: incomingPlayer, context: incoming)
        preparedCrossfadeIncoming = prepared
        if crossfadeDuration == 0 || entrance != nil { installCrossfadeTimeObserver() }
        prepared.statusObserver = incomingPlayer.observe(\.status, options: [.initial, .new]) {
            [weak self, weak prepared] observed, change in
            guard let prepared else { return }
            let reset = change.newValue == .failed && Self.isReset(observed.error)
            self?.enqueue {
                guard $0.preparedCrossfadeIncoming === prepared else { return }
                if reset { $0.resetMediaServices() }
                else { $0.prerollPreparedIncomingIfReady() }
            }
        }
        prerollPreparedIncomingIfReady()
    }

    private func prerollPreparedIncomingIfReady() {
        guard let prepared = preparedCrossfadeIncoming,
              !prepared.rewinding, !prepared.isPrerolled, prepared.prerollToken == nil,
              prepared.player.status == .readyToPlay,
              prepared.context.item.status == .readyToPlay,
              !prepared.context.failureEmitted, !prepared.context.waitingForRefresh else { return }
        let token = UUID()
        prepared.prerollToken = token
        prepared.player.preroll(atRate: desiredRate) { [weak self, weak prepared] finished in
            guard let prepared else { return }
            self?.enqueue { engine in
                guard engine.preparedCrossfadeIncoming === prepared,
                      prepared.prerollToken == token else { return }
                prepared.isPrerolled = finished
                if !finished { prepared.prerollToken = nil }
                engine.settleExit()
                // A failed/interrupted preroll stays unready until a readiness/rate or allowed Play/resume event.
                // It must not spin retries or make a partial preparation look complete.
            }
        }
    }

    private func discardPreparedIncomingPlayer() {
        guard let prepared = preparedCrossfadeIncoming else { return }
        prepared.context.loader.drain()
        if prepared.scheduledStart != nil { prepared.player.volume = 0 }
        preparedCrossfadeIncoming = nil
        if prepared.silencingOverrun { applyFadeVolumes() }
        prepared.statusObserver?.invalidate()
        prepared.player.cancelPendingPrerolls()
        prepared.player.pause()
        prepared.player.removeAllItems()
        settleExit()
    }

    private func returnPreparedIncomingToNativeQueue() {
        guard let prepared = preparedCrossfadeIncoming else { return }
        let incoming = prepared.context
        discardPreparedIncomingPlayer()
        guard preloaded === incoming, !incoming.failureEmitted, !incoming.waitingForRefresh else { return }
        incoming.invalidate()
        incoming.cloneItem()
        observe(incoming)
        #if !os(tvOS)
        updateEQ(incoming)
        #endif
        let after = current.flatMap { context in
            player.items().contains(where: { $0 === context.item }) ? context.item : nil
        }
        player.insert(incoming.item, after: after)
    }

    private func promotePreparedIncoming(
        outgoing: PlayerItemContext, incoming: PlayerItemContext, retainingTail: Bool,
        position: TimeInterval? = nil
    ) {
        guard let prepared = preparedCrossfadeIncoming, prepared.context === incoming else { return }
        let outgoingPlayer = player
        removeCrossfadeTimeObserver()
        playerObservers.forEach { $0.invalidate() }
        playerObservers.removeAll()
        preparedCrossfadeIncoming = nil
        prepared.statusObserver?.invalidate()
        if prepared.scheduledStart == nil { prepared.player.cancelPendingPrerolls() }
        player = prepared.player
        if retainingTail, let position, let duration = outgoing.duration {
            overlap = CrossfadeTail(player: outgoingPlayer, context: outgoing, duration: duration - position)
            outgoing.lastSampledPosition = position
        } else {
            outgoing.loader.drain()
            outgoingPlayer.pause()
            outgoingPlayer.removeAllItems()
        }
        // The host clock keeps running while the engine queue is busy. Seed
        // the new session before its first Now Playing publication.
        if prepared.scheduledStart != nil, let elapsed = finiteSeconds(player.currentTime()) {
            incoming.lastSampledPosition = elapsed
        }
        promotePreloaded(outgoing: outgoing, incoming: incoming, retainingTail: retainingTail)
        observePlayer()
        if prepared.scheduledStart != nil {
            player.automaticallyWaitsToMinimizeStalling = true
        } else if incoming.playRequested {
            playWhenRestored()
        }
        applyFadeVolumes()
    }

    private func playWhenRestored() {
        guard current?.rebuilding != true else { return }
        player.playImmediately(atRate: desiredRate)
        // Coming back lands on the others' position; the play above stays this device's own.
        group?.stepBackIn()
    }

    /// Stops the sound on this device for a reason that is only this device's: a call, headphones
    /// taken off, a song that failed. The others play on; Play or the next song joins them again.
    private func silencePlayer(untilPlay: Bool = false) {
        group?.stepOut(player, untilPlay: untilPlay)
        pausePlayer()
    }

    private func pausePlayer() {
        cancelScheduledStart()
        if !keepsOpeningSilence { openingSilence?.end() }
        player.pause()
    }

    private func cancelScheduledStart() {
        guard let prepared = preparedCrossfadeIncoming, prepared.scheduledStart != nil else { return }
        prepared.player.volume = 0
        prepared.scheduledStart = nil
        if prepared.silencingOverrun {
            prepared.silencingOverrun = false
            applyFadeVolumes()
        }
        prepared.isPrerolled = false
        prepared.prerollToken = nil
        prepared.rewinding = true
        prepared.player.pause()
        prepared.player.automaticallyWaitsToMinimizeStalling = true
        prepared.player.seek(to: .zero, toleranceBefore: .zero, toleranceAfter: .zero) {
            [weak self, weak prepared] finished in
            guard let prepared else { return }
            self?.enqueue { engine in
                guard engine.preparedCrossfadeIncoming === prepared else { return }
                prepared.rewinding = false
                if finished { engine.prerollPreparedIncomingIfReady() }
            }
        }
    }

    // Preroll alone still leaves the tap's output buffer latency at natural
    // end. Give AVPlayer a host-clock deadline while the outgoing item runs.
    private func scheduleAtNaturalEnd(_ context: PlayerItemContext, position: Double) {
        let entrance = entrance
        guard !audioSessionNeedsActivation, !context.buffering, !context.endEmitted,
              let prepared = preparedCrossfadeIncoming, prepared.isPrerolled,
              !prepared.context.failureEmitted, !prepared.context.waitingForRefresh,
              let end = exit ?? context.duration, player.timeControlStatus == .playing,
              player.currentItem === context.item, player.rate > 0 else { return }
        let remaining = (end - position) / Double(player.rate)
        guard remaining > 0, remaining < 0.8 else { return }
        let host = CMClockGetTime(CMClockGetHostTimeClock())
        var target = host + CMTime(seconds: remaining, preferredTimescale: 1_000_000_000)
        if entrance != nil, let timebase = context.item.timebase {
            // Mid-song a sampled position is not good enough: the two files have to meet to the sample.
            target = CMSyncConvertTime(exact(end - context.ahead), from: timebase, to: CMClockGetHostTimeClock())
        }
        if let start = prepared.scheduledStart {
            guard abs((target - start).seconds) > 0.05 else { return }
            cancelScheduledStart()
            return
        }
        prepared.player.automaticallyWaitsToMinimizeStalling = false
        prepared.scheduledStart = target
        // Arm gain before the clock. Waiting for promotion can mute the
        // opening if the engine queue is delayed past the deadline.
        applyFadeVolumes()
        prepared.player.setRate(desiredRate, time: .zero, atHostTime: target)

        // After an inaccurate seek the decoder can outlive its reported duration.
        // Silence only the overrun when the incoming clock starts. Leave
        // the outgoing timeline running so its normal end can still win.
        let deadline = DispatchTime.now() + max(0, (target - CMClockGetTime(CMClockGetHostTimeClock())).seconds)
        queue.asyncAfter(deadline: deadline) { [weak self, weak context, weak prepared] in
            guard let self, let context, let prepared, entrance == nil,
                  self.current === context, self.preparedCrossfadeIncoming === prepared,
                  prepared.scheduledStart == target, self.player.currentItem === context.item else { return }
            prepared.silencingOverrun = true
            self.applyFadeVolumes()
        }
        // Reserve 30 ms of the 300 ms budget for dispatch and publication. Into a change the song before leaves by its
        // curve and doesn't end, so this is what hands over.
        queue.asyncAfter(deadline: deadline + .milliseconds(entrance == nil ? 270 : 60)) { [weak self, weak context, weak prepared] in
            guard let self, let context, let prepared,
                  self.current === context, self.preparedCrossfadeIncoming === prepared,
                  prepared.scheduledStart == target else { return }
            self.promotePreparedIncoming(outgoing: context, incoming: prepared.context, retainingTail: false)
        }
    }

    /// Keep the existing outgoing decoder running, and reuse the already-prerolled incoming
    /// player/item/asset. With duration zero, a prepared decoder takes over only at natural end.
    private func updateCrossfade(at position: TimeInterval) {
        guard position.isFinite, let current, current.playRequested,
              !current.failureEmitted, !current.isSeeking else { return }
        if let change, position >= change.entrance.takesOver {
            current.lastSampledPosition = max(current.lastSampledPosition, position)
            finishChange()
            return
        }
        if var tail = overlap {
            // Incoming media time, rather than wall time, stops the ramp while it buffers.
            tail.fraction = Float(min(1, max(0, position / tail.duration)))
            overlap = tail
            applyFadeVolumes()
            if tail.fraction >= 1 || tail.player.currentItem == nil { endOverlap() }
            return
        }
        if crossfadeDuration == 0 || entrance != nil {
            if let leavesAt = current.leavesAt, position > leavesAt, preparedCrossfadeIncoming?.scheduledStart == nil {
                // Nothing came in there: it is heard again and goes on.
                current.lastSampledPosition = max(current.lastSampledPosition, position)
                settleExit()
            }
            scheduleAtNaturalEnd(current, position: position)
            return
        }
        guard isInCrossfadeWindow(position) else { return }
        requestCrossfadeStart()
    }

    private func isInCrossfadeWindow(_ position: TimeInterval) -> Bool {
        guard crossfadeDuration > 0, let duration = current?.duration else { return false }
        return position >= duration - crossfadeDuration && position < duration
    }

    private var crossfadeStartItems: (outgoing: PlayerItemContext, incoming: PlayerItemContext)? {
        guard !released, overlap == nil, crossfadeDuration > 0, entrance == nil,
              let current, current.playRequested, !current.failureEmitted, !current.isSeeking,
              player.rate > 0, !current.endEmitted,
              let incoming = preloaded, !incoming.failureEmitted, !incoming.waitingForRefresh,
              preparedCrossfadeIncoming?.context === incoming,
              preparedCrossfadeIncoming?.isPrerolled == true,
              incoming.item.status == .readyToPlay,
              player.currentItem === current.item else { return nil }
        return (current, incoming)
    }

    private func requestCrossfadeStart(boundaryRegistration: UInt64? = nil) {
        guard crossfadeStartRequest == nil, crossfadeStartItems != nil else { return }
        let request = UUID()
        crossfadeStartRequest = request
        let outgoing = player
        // Both observers are triggers. Read the outgoing clock after the command queue
        // receives the trigger, without making that queue wait on AVFoundation.
        mediaSamplingQueue.async { [weak self, weak outgoing] in
            guard let self, let outgoing else { return }
            let position = CMTimeGetSeconds(outgoing.currentTime())
            let sampledAt = self.clock.monotonicNow
            self.enqueue { engine in
                guard engine.crossfadeStartRequest == request else { return }
                engine.crossfadeStartRequest = nil
                guard boundaryRegistration == nil || engine.crossfadeBoundaryRegistration == boundaryRegistration,
                      let items = engine.crossfadeStartItems, engine.isInCrossfadeWindow(position) else { return }
                // If the return trip backed up, resample the same eligible handoff. An old
                // position would make the reported boundary early and the ramp too long.
                guard engine.clock.monotonicNow - sampledAt <= Self.crossfadeObservationInterval else {
                    engine.requestCrossfadeStart(boundaryRegistration: boundaryRegistration)
                    return
                }
                engine.promotePreparedIncoming(
                    outgoing: items.outgoing, incoming: items.incoming, retainingTail: true, position: position
                )
            }
        }
    }

    /// AVPlayer can drop a volume write: under audio-device load a newer value has been seen
    /// overtaken by an older one, and the player went on reporting the older gain for over a
    /// second (a 0.4 read back as 0.02, a 0 as the faded 0.38). Each write is therefore checked
    /// on the engine queue and written again until both players report the intended gain; a
    /// newer write supersedes the check, which gives up after `gainVerificationAttempts`.
    private func applyFadeVolumes() {
        writeFadeVolumes()
        gainVerificationGeneration &+= 1
        scheduleGainVerification(generation: gainVerificationGeneration, attempt: 1)
    }

    private func writeFadeVolumes() {
        let gains = intendedGains
        player.volume = gains.current
        if let prepared = preparedCrossfadeIncoming, prepared.scheduledStart != nil {
            prepared.player.volume = masterVolume
        }
        if let tail = overlap, let gain = gains.tail { tail.player.volume = gain }
    }

    private var intendedGains: (current: Float, tail: Float?) {
        if preparedCrossfadeIncoming?.silencingOverrun == true { return (0, nil) }
        let fraction = overlap?.fraction ?? 1
        return (masterVolume * fraction, overlap.map { _ in masterVolume * (1 - fraction) })
    }

    private var fadeVolumesApplied: Bool {
        let gains = intendedGains
        if let prepared = preparedCrossfadeIncoming, prepared.scheduledStart != nil,
           prepared.player.volume != masterVolume { return false }
        return player.volume == gains.current && overlap?.player.volume == gains.tail
    }

    private func scheduleGainVerification(generation: UInt64, attempt: Int) {
        queue.asyncAfter(deadline: .now() + gainVerificationInterval) { [weak self] in
            guard let self, !self.released, self.gainVerificationGeneration == generation,
                  !self.fadeVolumesApplied else { return }
            self.writeFadeVolumes()
            if attempt < Self.gainVerificationAttempts {
                self.scheduleGainVerification(generation: generation, attempt: attempt + 1)
            }
        }
    }

    private func endOverlap() {
        let tail = overlap
        if let tail {
            tail.context.loader.drain()
            tail.player.pause()
            tail.player.removeAllItems()
            tail.context.invalidate()
            overlap = nil
        }
        applyFadeVolumes()
        if crossfadeDuration == 0 && preparedCrossfadeIncoming == nil && change == nil { removeCrossfadeTimeObserver() }
        else if tail != nil {
            // The next fade can be configured while the preceding tail is winding down.
            installCrossfadeTimeObserver()
        }
    }

    private func installCrossfadeTimeObserver() {
        guard usesAVFoundationMediaStack, !released, current?.isSeeking != true,
              crossfadeDuration > 0 || overlap != nil || preparedCrossfadeIncoming != nil || change != nil else { return }
        let observedPlayer = player
        // An active overlap ramps volume immediately from the start of the incoming song, and a change that is heard
        // ends at a second of its file.
        if overlap != nil || change != nil {
            removeCrossfadeBoundaryObserver()
            removeCrossfadeWindowObserver()
            startPeriodicCrossfadeObserver()
            return
        }
        removeCrossfadeBoundaryObserver()
        removeCrossfadeWindowObserver()
        let entrance = entrance
        let crossfadeDuration = entrance == nil ? crossfadeDuration : 0
        guard let current, let duration = exit ?? current.duration, duration > 0 else {
            removePeriodicCrossfadeObserver()
            return
        }
        let scale = Double(max(desiredRate, 1))
        let windowStart: TimeInterval = crossfadeDuration > 0
            ? max(0, duration - crossfadeDuration - 2 * scale)
            : max(0, duration - 3 * scale)
        if currentPosition(for: current) >= windowStart {
            startPeriodicCrossfadeObserver()
        } else {
            removePeriodicCrossfadeObserver()
            crossfadeWindowStart = windowStart
            let registration = crossfadeWindowRegistration
            let wakeAt = CMTime(seconds: windowStart, preferredTimescale: 1_000_000)
            crossfadeWindowObserver = player.addBoundaryTimeObserver(
                forTimes: [NSValue(time: wakeAt)], queue: queue
            ) { [weak self, weak observedPlayer] in
                guard let self, self.player === observedPlayer,
                      self.crossfadeWindowRegistration == registration else { return }
                self.removeCrossfadeWindowObserver()
                self.startPeriodicCrossfadeObserver()
            }
        }
        guard crossfadeDuration > 0, duration > crossfadeDuration else { return }
        // A decoder crossing a known media-time boundary can notify the engine even when
        // periodic samples are sparse. Periodic observation still drives gains and handles
        // a seek past the boundary or a decoder whose preroll completes after it.
        let start = CMTime(seconds: duration - crossfadeDuration, preferredTimescale: 1_000_000)
        let registration = crossfadeBoundaryRegistration
        crossfadeBoundaryObserver = player.addBoundaryTimeObserver(
            forTimes: [NSValue(time: start)], queue: queue
        ) { [weak self, weak observedPlayer] in
            guard let self, self.player === observedPlayer,
                  self.crossfadeBoundaryRegistration == registration else { return }
            self.startPeriodicCrossfadeObserver()
            self.requestCrossfadeStart(boundaryRegistration: registration)
        }
    }

    private func startPeriodicCrossfadeObserver() {
        guard usesAVFoundationMediaStack, !released, current?.isSeeking != true,
              crossfadeTimeObserver == nil,
              crossfadeDuration > 0 || overlap != nil || preparedCrossfadeIncoming != nil || change != nil else { return }
        let observedPlayer = player
        let generation = crossfadeObservationGeneration
        crossfadeTimeObserver = player.addPeriodicTimeObserver(
            forInterval: CMTime(seconds: Self.crossfadeObservationInterval, preferredTimescale: 1_000),
            queue: queue
        ) { [weak self, weak observedPlayer] time in
            guard let self, self.player === observedPlayer,
                  self.crossfadeObservationGeneration == generation else { return }
            self.updateCrossfade(at: CMTimeGetSeconds(time))
        }
    }

    private func removePeriodicCrossfadeObserver() {
        if let observer = crossfadeTimeObserver {
            player.removeTimeObserver(observer)
            crossfadeTimeObserver = nil
        }
    }

    private func removeCrossfadeWindowObserver() {
        crossfadeWindowStart = nil
        guard let observer = crossfadeWindowObserver else { return }
        crossfadeWindowRegistration &+= 1
        player.removeTimeObserver(observer)
        crossfadeWindowObserver = nil
    }

    private func removeCrossfadeBoundaryObserver() {
        guard let observer = crossfadeBoundaryObserver else { return }
        crossfadeBoundaryRegistration &+= 1
        player.removeTimeObserver(observer)
        crossfadeBoundaryObserver = nil
    }

    private func removeCrossfadeTimeObserver() {
        // A seek or player change fences both queued observations from the old timeline.
        crossfadeObservationGeneration &+= 1
        crossfadeStartRequest = nil
        removeCrossfadeBoundaryObserver()
        removeCrossfadeWindowObserver()
        removePeriodicCrossfadeObserver()
    }

    private func timeControlStatusChanged() {
        // A failed item's player goes on changing status; none of it is news about the attempt.
        guard let current, !current.failureEmitted else { return }
        #if DEBUG
        Self.log.notice("transport state=\(self.player.timeControlStatus.rawValue, privacy: .public) rate=\(self.player.rate, privacy: .public) wanted=\(current.playRequested, privacy: .public) buffering=\(current.buffering, privacy: .public) position=\(current.lastSampledPosition, privacy: .public)")
        #endif
        switch player.timeControlStatus {
        case .waitingToPlayAtSpecifiedRate:
            beginBuffering(current)
        case .playing:
            // Claim the entry again when the player actually starts, after any activation /
            // readiness timing window, rather than relying on its first metadata write.
            publishNowPlaying(current)
            endBuffering(current)
            if current.pausedAfterProgress {
                current.pausedAfterProgress = false
                emit(
                    .resumed(
                        attemptID: current.plan.attemptID,
                        position: currentPosition(for: current)
                    )
                )
            }
        case .paused:
            // Nobody paused: the song has come to the place where the change goes on.
            if let exit, preparedCrossfadeIncoming?.scheduledStart != nil, hasReached(exit, in: current) { break }
            // Native pause keeps the outgoing item. Natural advance empties the queue.
            if preparedCrossfadeIncoming?.scheduledStart != nil, player.currentItem === current.item {
                cancelScheduledStart()
            }
            if current.progressBegan && !current.pausedAfterProgress && !current.buffering {
                current.pausedAfterProgress = true
                emit(
                    .paused(
                        attemptID: current.plan.attemptID,
                        position: currentPosition(for: current)
                    )
                )
            }
        @unknown default:
            break
        }
        updateStartupRecovery(current)
    }

    private func requestStartupPlayback(_ context: PlayerItemContext) {
        context.stallSince = nil
        context.stallReasserted = false
        if !context.playRequested || context.startupPlayRequestedAt == nil {
            context.startupRecoveryAttempted = false
            context.startupPlayRequestedAt = clock.monotonicNow
        }
        context.playRequested = true
        updateSampler()
        holdPlayingWhileOpening(context)
    }

    /// The song's own player is not counted as playing before its first bytes, so until Ready the
    /// system would offer Play for a song that is on its way. Ended by Ready and by `pausePlayer`,
    /// which every Pause, stop, call, lost output and failure of a song the engine has goes through.
    private func holdPlayingWhileOpening(_ context: PlayerItemContext) {
        guard openingSilence != nil, !context.readyEmitted else { return }
        queue.asyncAfter(deadline: .now() + Self.openingSilenceDelay) { [weak self, weak context] in
            guard let self, let context, !released, current === context, context.playRequested,
                  !context.readyEmitted, !context.failureEmitted, !context.waitingForRefresh,
                  !audioSessionNeedsActivation else { return }
            openingSilence?.begin()
        }
    }

    /// OBSERVED: requested playback can remain ready and paused at zero with no failure verdict.
    /// ASSUMED: a dropped/ignored Play caused run 38535897557; the controls inject that loss.
    /// Reassert transport once when ready/paused with no outstanding reads. If that does not
    /// help, fail as .engine by 120 s from Play (the former bound was approximately 122 s).
    /// Reads and transport flaps cannot reset the monotonic budget or invent a decoder error.
    private func updateStartupRecovery(_ context: PlayerItemContext) {
        guard needsStartupRecovery(context) else {
            context.cancelStartupRecovery()
            return
        }
        guard context.cancelStartupRecoveryTimer == nil else { return }
        let token = UUID()
        context.startupRecoveryToken = token
        let remaining = max(0, Self.startupRecoveryVerdictBudget -
            (clock.monotonicNow - (context.startupPlayRequestedAt ?? clock.monotonicNow)))
        let delay = context.startupRecoveryAttempted
            ? remaining : min(Self.startupRecoveryDelay, remaining)
        context.cancelStartupRecoveryTimer = clock.scheduleOnce(on: queue, after: delay) {
            [weak self, weak context] in
            guard let self, let context, context.startupRecoveryToken == token else { return }
            context.cancelStartupRecoveryTimer = nil
            context.startupRecoveryToken = nil
            guard self.needsStartupRecovery(context) else { return }
            let elapsed = self.clock.monotonicNow -
                (context.startupPlayRequestedAt ?? self.clock.monotonicNow)
            if elapsed >= Self.startupRecoveryVerdictBudget {
                // No progress within the Play budget is an engine failure, including when a
                // resource request never completes/cancels. It must stop, not skip, the queue.
                self.itemFailed(context, reported: .engine)
            } else {
                if !context.startupRecoveryAttempted && context.readyEmitted &&
                    self.player.timeControlStatus == .paused && !context.loader.hasPendingRequests &&
                    (!self.usesAVFoundationMediaStack || self.player.currentItem === context.item) {
                    context.startupRecoveryAttempted = true
                    self.playWhenRestored()
                }
                self.updateStartupRecovery(context)
            }
        }
    }

    private func needsStartupRecovery(_ context: PlayerItemContext) -> Bool {
        !released && current === context && context.playRequested &&
            !context.progressBegan && !context.endEmitted && !context.failureEmitted &&
            !context.waitingForRefresh && context.startupPlayRequestedAt != nil
    }

    private func beginBuffering(_ context: PlayerItemContext) {
        guard current === context, !context.buffering else { return }
        cancelScheduledStart()
        context.buffering = true
        emit(
            .buffering(
                attemptID: context.plan.attemptID,
                position: currentPosition(for: context)
            )
        )
        // Still "playing" to the listener (the pause button stays), but the elapsed time stands.
        updateSystemTransport(for: context, isPlaying: context.playRequested)
    }

    /// The one end of a stall. The player's status says so, or time that moves: a stall notice that
    /// arrives after the music is back is followed by no status of its own.
    private func endBuffering(_ context: PlayerItemContext) {
        guard current === context, context.buffering else { return }
        context.buffering = false
        emit(
            .bufferingEnded(
                attemptID: context.plan.attemptID,
                position: currentPosition(for: context)
            )
        )
        updateSystemTransport(for: context, isPlaying: context.playRequested)
    }

    private func pause(context: PlayerItemContext) {
        interruptionWasPlaying = false
        endOverlap()
        context.playRequested = false
        updateSampler()
        settlePreparation()
        crossfadeStartRequest = nil
        context.cancelStartupRecovery()
        pausePlayer()
        if crossfadeBoundaryObserver != nil || crossfadeWindowObserver != nil { installCrossfadeTimeObserver() }
        updateSystemTransport(for: context, isPlaying: false)
        if context.progressBegan && !context.pausedAfterProgress {
            context.pausedAfterProgress = true
            emit(
                .paused(
                    attemptID: context.plan.attemptID,
                    position: currentPosition(for: context)
                )
            )
        }
    }

    private var needsSampler: Bool {
        !released && current.map { !$0.failureEmitted && ($0.isSeeking || ($0.playRequested && !$0.endEmitted)) } == true
    }

    private func updateSampler() {
        dispatchPrecondition(condition: .onQueue(queue))
        if needsSampler {
            if cancelSampler == nil { startSampler() }
        } else if let cancel = cancelSampler {
            cancelSampler = nil
            cancel()
        }
    }

    private func startSampler() {
        cancelSampler = clock.startSampler(
            on: mediaSamplingQueue,
            interval: Self.sampleInterval
        ) { [weak self] in
            guard let self else { return }
            guard let (context, item, sampledPlayer, seekGeneration) = contextForPositionSampling() else { return }
            // Around a takeover the player can still be at the song before: that is not this one's time.
            if let playing = sampledPlayer.currentItem, playing !== item { return }
            let sample = clock.sample(player: sampledPlayer)
            performOnQueueSynchronously { [self] in
                guard context.seekGeneration == seekGeneration else { return }
                applyPositionSample(sample, for: context)
            }
        }
    }

    /// AVFoundation media-time reads can block while the host is overloaded. Keep those reads off
    /// the serialized state queue, and pin each result to the exact attempt that requested it so a
    /// late sample can never mutate a replacement attempt or a new playback session.
    private func contextForPositionSampling() -> (PlayerItemContext, AVPlayerItem, AVQueuePlayer, UInt64)? {
        var context: (PlayerItemContext, AVPlayerItem, AVQueuePlayer, UInt64)?
        performOnQueueSynchronously { [self] in
            guard !released, let current, current.playRequested || current.isSeeking else { return }
            context = (current, current.item, player, current.seekGeneration)
        }
        return context
    }

    private func activateAudioSession(for sessionID: DulcetPlaybackSessionID) throws {
        try audioSession.activate()
        activeAudioSessionID = sessionID
        audioSessionNeedsActivation = false
    }

    private func activateAudioSessionIfNeeded(
        for plan: DulcetPlaybackPlan,
        commandID: DulcetPlaybackCommandID,
        completion: @escaping DulcetPlaybackCommandCompletion
    ) -> Bool {
        guard activeAudioSessionID != plan.playbackSessionID || audioSessionNeedsActivation else {
            cancelAudioSessionGrace?()
            cancelAudioSessionGrace = nil
            return true
        }
        do {
            try activateAudioSession(for: plan.playbackSessionID)
            // Only now: a pending withdrawal -- a stop's handover among them -- must survive an
            // activation that fails, or the old entry would stay on the lock screen with nothing
            // left to clear it.
            cancelAudioSessionGrace?()
            cancelAudioSessionGrace = nil
            return true
        } catch {
            withdrawPausedSelectionOnQueue(for: plan.attemptID)
            emit(.failedBeforeStart(attemptID: plan.attemptID, error: .engine))
            completion(.rejected(commandID: commandID, reason: .failed(.engine)))
            return false
        }
    }

    private func scheduleAudioSessionDeactivationAfterGrace(_ grace: TimeInterval? = nil) {
        cancelAudioSessionGrace?()
        cancelAudioSessionGrace = clock.scheduleOnce(
            on: queue,
            after: grace ?? audioSessionGracePeriod
        ) { [weak self] in
            guard let self, self.preloaded == nil, self.player.items().isEmpty else { return }
            self.audioSession.deactivate()
            self.activeAudioSessionID = nil
            // A paused wait can outlive the audio session. Play still addresses that entry.
            if self.pendingPausedSelection == nil { self.systemMediaControls.clear() }
            self.cancelAudioSessionGrace?()
            self.cancelAudioSessionGrace = nil
        }
    }

    private func deactivateAudioSessionImmediately() {
        cancelAudioSessionGrace?()
        cancelAudioSessionGrace = nil
        guard activeAudioSessionID != nil else { return }
        audioSession.deactivate()
        activeAudioSessionID = nil
    }

    /// Activates the session again after the system took it away, before anything plays: a call
    /// or Siri deactivates it, and audio started on a deactivated session can stay silent while
    /// the lock screen says Playing. False when the system still refuses it (another app kept the
    /// audio): the caller stays paused.
    private func reactivateAudioSessionIfTakenAway() -> Bool {
        guard audioSessionNeedsActivation else { return true }
        do {
            try audioSession.activate()
            audioSessionNeedsActivation = false
            return true
        } catch {
            return false
        }
    }

    private func handleAudioSessionEvent(_ event: DulcetAudioSessionEvent) {
        switch event {
        case .interruptionBegan, .mediaServicesReset: audioSessionNeedsActivation = true
        default: break
        }
        switch event {
        case .interruptionBegan, .externalPlaybackBegan, .routeChanged(_, _, becomingNoisy: true):
            setWaitingSelectionPlayingOnQueue(false)
        default: break
        }
        guard let current else {
            switch event {
            case .routeChanged(_, _, becomingNoisy: true):
                outputLostWithoutItem?()
            case .interruptionBegan, .externalPlaybackBegan:
                if pendingPausedSelection?.waits == true { outputLostWithoutItem?() }
            default: break
            }
            if case .externalPlaybackBegan = event, pendingPausedSelection != nil {
                stop(reason: .user, withdrawsSystemEntry: .immediately)
            }
            return
        }
        switch event {
        case .interruptionBegan:
            endOverlap()
            // Native transport can lag a newer Pause. Only accepted Play intent may
            // grant automatic resumption; an old playing report cannot recreate it.
            interruptionWasPlaying = current.playRequested && !current.endEmitted
            current.playRequested = false
            updateSampler()
            current.cancelStartupRecovery()
            current.pausedAfterProgress = current.progressBegan
            silencePlayer(untilPlay: true)
            updateSystemTransport(for: current, isPlaying: false)
            emit(.interruptionBegan(attemptID: current.plan.attemptID, shouldResume: false))
        case let .interruptionEnded(systemAllowsResume):
            // The system may allow a resumption it then refuses to activate for: another app
            // took the audio as the interruption ended. Dulcet then stays paused, as Music does.
            let shouldResume = systemAllowsResume && interruptionWasPlaying && !current.endEmitted &&
                reactivateAudioSessionIfTakenAway()
            interruptionWasPlaying = false
            emit(.interruptionEnded(attemptID: current.plan.attemptID, shouldResume: shouldResume))
            if shouldResume {
                requestStartupPlayback(current)
                prerollPreparedIncomingIfReady()
                if current.progressBegan {
                    emit(.resumed(
                        attemptID: current.plan.attemptID,
                        position: currentPosition(for: current)
                    ))
                }
                current.pausedAfterProgress = false
                playWhenRestored()
                updateStartupRecovery(current)
                updateSystemTransport(for: current, isPlaying: true)
            }
        case let .routeChanged(old, new, becomingNoisy):
            // What was kept back for the car goes to the player once the sound goes elsewhere.
            [current, preloaded].compactMap { $0 }.forEach(beginInOneLot)
            let didPause = becomingNoisy &&
                (current.playRequested || player.timeControlStatus == .playing)
            if becomingNoisy {
                interruptionWasPlaying = false
                current.playRequested = false
                updateSampler()
                current.cancelStartupRecovery()
                current.pausedAfterProgress = current.progressBegan
                endOverlap()
                silencePlayer(untilPlay: true)
                updateSystemTransport(for: current, isPlaying: false)
            }
            #if os(macOS)
            // Core Audio can pause the player on either side of a default output change.
            if !becomingNoisy, current.playRequested, group == nil {
                queue.asyncAfter(deadline: .now() + .milliseconds(250)) { [weak self, weak current] in
                    guard let self, let current, self.current === current, current.playRequested,
                          !current.endEmitted, !current.failureEmitted, !current.waitingForRefresh,
                          !current.isSeeking, group == nil, player.currentItem === current.item else { return }
                    if player.status == .failed { resetMediaServices() }
                    else if player.timeControlStatus == .paused { playWhenRestored() }
                }
            }
            #endif
            emit(.routeChanged(
                attemptID: current.plan.attemptID,
                old: old,
                new: new,
                didPause: didPause,
                lostOutput: becomingNoisy
            ))
        case .externalPlaybackBegan:
            current.loader.drain()
            preloaded?.loader.drain()
            interruptionWasPlaying = false
            discardPreparedIncomingPlayer()
            endOverlap()
            current.playRequested = false
            silencePlayer(untilPlay: true)
            emit(.interruptionBegan(attemptID: current.plan.attemptID, shouldResume: false))
            emit(.engineTornDown(attemptID: current.plan.attemptID, reason: .systemReclaimed))
            current.invalidate()
            preloaded?.invalidate()
            self.current = nil
            preloaded = nil
            updateSampler()
            artworkBySession = [:]
            player.removeAllItems()
            deactivateAudioSessionImmediately()
            systemMediaControls.clear()
        case .mediaServicesReset:
            resetMediaServices(notification: true)
        }
    }

    /// The system counts the elapsed time up at this rate by itself, so it is zero whenever nothing
    /// is heard: before the first progress, while the song waits for data, during a jump. It does
    /// not decide whether iOS shows Play or Pause (see `DulcetOpeningSilence`).
    private func systemRate(for context: PlayerItemContext) -> Double {
        context.progressBegan && !context.endEmitted && !context.buffering && !context.isSeeking ? Double(desiredRate) : 0
    }

    private func publishNowPlaying(_ context: PlayerItemContext, isPlaying: Bool? = nil) {
        let changing = context === current ? change : nil
        publishNowPlaying(
            plan: changing?.before ?? context.plan,
            duration: changing == nil ? context.systemDuration : changing?.duration,
            position: systemPosition(of: context),
            seekability: context.seekability,
            isPlaying: isPlaying ?? (context.playRequested && !context.endEmitted)
        )
    }

    private func systemPosition(of context: PlayerItemContext) -> TimeInterval {
        context.plan.mediaTimeOffset + shownTime(context.seekTarget ?? currentPosition(for: context), of: context)
    }

    private func publishNowPlaying(
        plan: DulcetPlaybackPlan,
        duration: TimeInterval?,
        position: TimeInterval,
        seekability: DulcetPlaybackSeekability,
        isPlaying: Bool
    ) {
        guard pendingPausedSelection?.waits != true else { return }
        systemMediaControls.publish(DulcetSystemNowPlayingState(
            sessionID: plan.playbackSessionID,
            metadata: plan.metadata,
            duration: duration,
            position: position,
            rate: shownPlan?.playbackSessionID == plan.playbackSessionID ? current.map(systemRate) ?? 0 : 0,
            isPlaying: isPlaying,
            seekability: remoteCommandRouter == nil ? seekability :
                (remoteCommandCapabilities.seekableAttempt == plan.attemptID ? .seekable : .notSeekable),
            remoteCapabilities: remoteCommandCapabilities,
            artworkImageData: artworkBySession[plan.playbackSessionID]
        ))
    }

    private func updateSystemTransport(
        for context: PlayerItemContext? = nil,
        isPlaying: Bool,
        rateOverride: Double? = nil
    ) {
        guard let context = context ?? current, pendingPausedSelection?.waits != true else { return }
        guard context.readyEmitted else {
            // Before Ready there is no transport yet, only the entry published at Preparing. A
            // handed-over skip published it playing, so when it stops before Ready -- a Pause, a
            // failure, an expired source, a call, a lost output -- the entry is published again
            // now, or the system would show Playing with nothing sounding until a Ready that a
            // failure never brings.
            guard current === context else { return }
            publishNowPlaying(context, isPlaying: isPlaying)
            return
        }
        systemMediaControls.updateTransport(
            sessionID: (context === current ? shownPlan : nil)?.playbackSessionID ?? context.plan.playbackSessionID,
            position: systemPosition(of: context),
            rate: rateOverride ?? systemRate(for: context),
            isPlaying: isPlaying
        )
    }

    private func handleRemoteCommandSynchronously(_ command: DulcetRemotePlaybackCommand) -> Bool {
        var handled = false
        var router: (any DulcetRemotePlaybackCommandRouting)?
        performOnQueueSynchronously { [self] in
            guard !released else { return }
            if let remoteCommandRouter,
               shownPlan?.playbackSessionID == command.sessionID || pendingPausedSelection?.state.sessionID == command.sessionID {
                if case .seek = command {
                    guard let shownPlan, remoteCommandCapabilities.seekableAttempt == shownPlan.attemptID else { return }
                }
                router = remoteCommandRouter
                return
            }
            guard let current, shownPlan?.playbackSessionID == command.sessionID else { return }
            switch command {
            case .play:
                // As every Play does: a session the system took away is activated first, and a
                // refused activation leaves the song paused (handled: nothing else can play it).
                guard reactivateAudioSessionIfTakenAway() else { handled = true; return }
                requestStartupPlayback(current)
                playWhenRestored()
                updateStartupRecovery(current)
                updateSystemTransport(for: current, isPlaying: true)
                handled = true
            case .pause:
                pause(context: current)
                handled = true
            case .toggle:
                if current.playRequested {
                    pause(context: current)
                } else {
                    guard reactivateAudioSessionIfTakenAway() else { handled = true; return }
                    requestStartupPlayback(current)
                    playWhenRestored()
                    updateStartupRecovery(current)
                    updateSystemTransport(for: current, isPlaying: true)
                }
                handled = true
            case let .seek(_, position):
                guard current.seekability == .seekable, position.isFinite, position >= 0,
                      let position = place(at: position) else {
                    return
                }
                seek(
                    commandID: DulcetPlaybackCommandID("system-media-seek-\(UUID().uuidString)"),
                    position: position
                ) { _ in }
                handled = true
            case .next, .previous, .rating, .favourite:
                handled = false
            }
        }
        // The core router enters MainActor. Holding the engine queue while it waits on main
        // can deadlock a main-thread observation that synchronously updates this engine.
        // The core also checks the session identity, covering a transition after this snapshot.
        return router?.handleRemotePlaybackCommand(command) ?? handled
    }

    private func applyPositionSample(
        _ sample: DulcetAVPlayerEngineClockSample,
        for context: PlayerItemContext
    ) {
        guard current === context, !context.failureEmitted else { return }
        let position = sample.mediaPosition
        if let target = context.seekTarget {
            // A superseded jump can leave the clock far beyond this target. Look
            // for two advancing samples within reach of the requested position.
            let now = Double(sample.monotonicTime.uptimeNanoseconds) / 1_000_000_000
            let limit = target + (max(0, now - context.seekStarted) + Self.sampleInterval) * Double(desiredRate)
            // Old audio can pause or change speed. Exclude every position it could
            // reach from its last confirmed sample, even at the fastest allowed rate.
            let originTime = context.lastSampleMonotonic.map { Double($0.uptimeNanoseconds) / 1_000_000_000 }
                ?? context.seekStarted
            let oldLimit = context.lastSampledPosition + (max(0, now - originTime) + Self.sampleInterval) * Self.maximumRate
            let distinct = position < context.lastSampledPosition || position > oldLimit
            let previous = context.seekSample
            context.seekSample = context.readyEmitted && distinct && position >= target && position <= limit ? position : nil
            if sample.isPlaying, let previous, context.seekSample != nil, position > previous {
                finishSeek(context, success: true)
            } else {
                watchForSilentStall(context, at: sample.monotonicTime)
                return
            }
        }
        // The regular sample is often earlier than the notice of the jump.
        if groupMovedTime(of: context, to: position) { return followGroupTime(of: context) }
        guard context.playRequested else { return }
        guard sample.isPlaying, position > context.lastSampledPosition + 0.000_001 else {
            watchForSilentStall(context, at: sample.monotonicTime)
            return
        }
        context.stallSince = nil
        context.stallReasserted = false
        context.loader.notePlayed(position - context.lastSampledPosition)
        context.loader.beginInOneLot(of: nil)
        noteLinkRoom(context, at: position)
        #if DEBUG
        if !context.progressBegan || lastProgressLog.map({
            sample.monotonicTime.uptimeNanoseconds >= $0.uptimeNanoseconds + 15_000_000_000
        }) != false {
            Self.log.notice("progress position=\(position, privacy: .public) began=\(!context.progressBegan, privacy: .public)")
            lastProgressLog = sample.monotonicTime
        }
        #endif
        if !context.progressBegan {
            if context.plan.soundCheckGain != nil {
                let gain = context.mixedVolume ?? 1
                let mixed = context.mixedVolume != nil
                Self.log.notice("Sound Check start gain=\(gain, privacy: .public) mix=\(mixed, privacy: .public)")
            } else {
                Self.log.notice("Sound Check start bypass")
            }
            context.progressBegan = true
            context.cancelStartupRecovery()
            context.progressStartWallClock = clock.wallClockNow
            emit(
                .playbackProgressBegan(
                    attemptID: context.plan.attemptID,
                    wallClock: context.progressStartWallClock!,
                    mediaPosition: position
                )
            )
        }
        context.lastSampledPosition = position
        context.lastSampleMonotonic = sample.monotonicTime
        if usesAVFoundationMediaStack, crossfadeTimeObserver == nil,
           let windowStart = crossfadeWindowStart, position >= windowStart {
            removeCrossfadeWindowObserver()
            startPeriodicCrossfadeObserver()
            updateCrossfade(at: position)
        }
        endBuffering(context)
        emit(
            .positionChanged(
                attemptID: context.plan.attemptID,
                mediaPosition: position,
                monotonicTime: sample.monotonicTime
            )
        )
        updateSystemTransport(for: context, isPlaying: true)
    }

    /// A song that has begun, with Play wanted and the player's rate above zero, whose time does
    /// not move and whose reads are all answered, is stuck where no event will move it: AVPlayer
    /// says nothing, and the person would have to press Play. The watchdog asks the player to play
    /// once more; if time still does not move, it reports the song failed as a transport failure,
    /// which the owner recovers by restarting it at the confirmed position. During a seek,
    /// watch for new bytes even with reads outstanding. Never nudge a paused player.
    private func watchForSilentStall(_ context: PlayerItemContext, at time: DulcetMonotonicInstant) {
        guard !context.endEmitted, !context.failureEmitted, !context.waitingForRefresh else { return }
        if context.isSeeking {
            let resource = context.plan.resource as? any DulcetPlaybackResourceLoading
            guard context.playRequested, resource?.waitingForServerCapacity != true else {
                context.stallSince = nil
                context.stallReasserted = false
                return
            }
            let bytes = context.resourceBytes
            if bytes != context.seekBytes {
                context.seekBytes = bytes
                context.stallSince = nil
                context.stallReasserted = false
            }
        } else if !context.progressBegan || player.rate <= 0 || context.loader.hasPendingRequests
                    || player.reasonForWaitingToPlay == .waitingForCoordinatedPlayback {
            context.stallSince = nil
            return
        }
        let now = TimeInterval(time.uptimeNanoseconds) / 1_000_000_000
        guard let since = context.stallSince else {
            context.stallSince = now
            return
        }
        guard now - since >= Self.stallWatchdogInterval else { return }
        if !context.stallReasserted {
            context.stallReasserted = true
            context.stallSince = now
            if context.playRequested && player.rate > 0 { playWhenRestored() }
            return
        }
        context.stallSince = nil
        itemFailed(context, reported: .transport)
    }

    private func seekability(_ context: PlayerItemContext) -> DulcetPlaybackSeekability {
        guard finiteSeconds(context.item.duration) != nil else { return .unknown }
        if context.loader.latestContentInformation?.supportsByteRanges == true ||
            !context.item.seekableTimeRanges.isEmpty {
            return .seekable
        }
        return .notSeekable
    }

    private func currentPosition(for context: PlayerItemContext) -> TimeInterval {
        context.lastSampledPosition
    }

    private func finiteSeconds(_ time: CMTime) -> TimeInterval? {
        let seconds = CMTimeGetSeconds(time)
        return seconds.isFinite && seconds >= 0 ? seconds : nil
    }

    private func closedFailure(for error: Error?) -> DulcetPlaybackFailure {
        DulcetApplePlaybackErrorSanitizer.avFoundationFailure(error)
    }

    private func context(for attemptID: DulcetPlaybackAttemptID) -> PlayerItemContext? {
        if current?.plan.attemptID == attemptID { return current }
        if preloaded?.plan.attemptID == attemptID { return preloaded }
        return nil
    }

    private func isActive(_ context: PlayerItemContext) -> Bool {
        current === context || preloaded === context
    }

    private func emit(_ event: DulcetPlaybackEvent) {
        settlePreparation()
        dispatchPrecondition(condition: .onQueue(queue))
        if Self.describesPlayback(event), context(for: event.attemptID)?.failureEmitted == true {
            // A failed attempt is over. The player's status goes on changing after the item
            // fails -- it pauses, its time-control observer fires later -- and a Paused, Resumed
            // or position report for that attempt would read to the core as the attempt still
            // being played, taking it out of Failed so Try Again had nothing to retry.
            return
        }
        if change != nil, context(for: event.attemptID) === current {
            // What only the song that comes in can go through is told once it is the one that plays.
            switch event {
            case .endedNaturally, .failedBeforeStart, .failedAfterPartial, .sourceRefreshRequired: finishChange()
            default: break
            }
        }
        if let event = told(event) { listener?(event) }
    }

    /// Events that describe an attempt being played, as opposed to ending, failing or being
    /// replaced. None of these is true of an attempt after its failure. A lost output and the
    /// start of an interruption are facts about the device, not the attempt, and still reach
    /// the owner after a failure: they withdraw the Play a route recovery would restart the
    /// song with. A failed attempt was paused already, so its route change reports no pause.
    private static func describesPlayback(_ event: DulcetPlaybackEvent) -> Bool {
        switch event {
        case .ready, .playbackProgressBegan, .buffering, .bufferingEnded, .paused, .resumed,
             .positionChanged, .durationChanged, .seekCompleted, .seekFailed, .endedNaturally,
             .interruptionEnded, .rateChanged, .sourceRefreshRequired, .entranceBegan:
            true
        case .preparing, .skipped, .failedBeforeStart, .failedAfterPartial, .attemptReplaced,
             .advancedToPreloaded, .engineTornDown, .observationResynced, .routeChanged,
             .interruptionBegan:
            false
        }
    }

    private func enqueue(_ operation: @escaping @Sendable (DulcetAVPlayerEngine) -> Void) {
        queue.async { [weak self] in
            guard let self else { return }
            operation(self)
        }
    }

    private func performOnQueueSynchronously(_ work: () -> Void) {
        if DispatchQueue.getSpecific(key: queueKey) != nil {
            work()
        } else {
            queue.sync(execute: work)
        }
    }
}

struct DulcetAVPlayerEngineClockSample: Sendable {
    let isPlaying: Bool
    let mediaPosition: TimeInterval
    let monotonicTime: DulcetMonotonicInstant
}

protocol DulcetAVPlayerEngineClock: Sendable {
    var wallClockNow: Date { get }
    var monotonicNow: TimeInterval { get }

    func sample(player: AVQueuePlayer) -> DulcetAVPlayerEngineClockSample

    func startSampler(
        on queue: DispatchQueue,
        interval: TimeInterval,
        handler: @escaping @Sendable () -> Void
    ) -> @Sendable () -> Void

    /// Schedule one deferred callback and return its cancel closure.
    ///
    /// The audio-session grace period used a `DispatchSourceTimer` built inline, which made
    /// `anEmptyQueueDeactivatesAfterTheConfiguredGracePeriod` depend on real elapsed time on a
    /// simulator whose media stack is the unreliable part. Routing it through the clock lets a test
    /// fire the deadline instead of waiting for one.
    func scheduleOnce(
        on queue: DispatchQueue,
        after interval: TimeInterval,
        handler: @escaping @Sendable () -> Void
    ) -> @Sendable () -> Void
}

extension DulcetAVPlayerEngineClock {
    var monotonicNow: TimeInterval {
        Double(DispatchTime.now().uptimeNanoseconds) / 1_000_000_000
    }
}

struct DulcetAVPlayerEngineSystemClock: DulcetAVPlayerEngineClock {
    func scheduleOnce(
        on queue: DispatchQueue,
        after interval: TimeInterval,
        handler: @escaping @Sendable () -> Void
    ) -> @Sendable () -> Void {
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + interval)
        // The handler captures the timer so the timer stays alive until it fires, and releases it
        // by cancelling afterwards. Without that, the returned cancel closure would be the only
        // strong reference and a caller who discarded it would get a timer that is deallocated
        // before its deadline and silently never fires. OBSERVED by mutation while adding this.
        timer.setEventHandler {
            handler()
            timer.cancel()
        }
        timer.resume()
        return { timer.cancel() }
    }

    var wallClockNow: Date { Date() }

    func sample(player: AVQueuePlayer) -> DulcetAVPlayerEngineClockSample {
        let seconds = CMTimeGetSeconds(player.currentTime())
        return DulcetAVPlayerEngineClockSample(
            isPlaying: player.timeControlStatus == .playing,
            mediaPosition: seconds.isFinite && seconds >= 0 ? seconds : 0,
            monotonicTime: DulcetMonotonicInstant(
                uptimeNanoseconds: DispatchTime.now().uptimeNanoseconds
            )
        )
    }

    func startSampler(
        on queue: DispatchQueue,
        interval: TimeInterval,
        handler: @escaping @Sendable () -> Void
    ) -> @Sendable () -> Void {
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(
            deadline: .now() + interval,
            repeating: interval,
            leeway: .milliseconds(50)
        )
        timer.setEventHandler(handler: handler)
        timer.resume()
        return { timer.cancel() }
    }
}

private final class QueueLivenessProbeResult: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<DulcetAVPlayerEngineQueueLiveness, Never>?

    init(continuation: CheckedContinuation<DulcetAVPlayerEngineQueueLiveness, Never>) {
        self.continuation = continuation
    }

    func resolve(_ result: DulcetAVPlayerEngineQueueLiveness) {
        lock.lock()
        let continuation = continuation
        self.continuation = nil
        lock.unlock()
        continuation?.resume(returning: result)
    }
}

private struct PendingSeek {
    let id: DulcetPlaybackCommandID
    let target: TimeInterval
    let completion: DulcetPlaybackCommandCompletion

    func reject(_ reason: DulcetPlaybackCommandRejectionReason) {
        completion(.rejected(commandID: id, reason: reason))
    }
}

private final class PlayerItemContext: @unchecked Sendable {
    let plan: DulcetPlaybackPlan
    var item: AVPlayerItem
    var loadingMix: Task<Void, Never>?
    #if !os(tvOS)
    var taps: [MTAudioProcessingTap] = []
    var loadingEQ: Task<Void, Never>?
    #endif
    var mixedVolume: Float?
    /// Where it falls silent for the change made for it.
    var leavesAt: TimeInterval?
    /// The packets its sound lies in, as far as a jump has to know them.
    var packets: (frames: Int64, rate: CMTimeScale, format: AudioFormatID)?
    var knowsPackets = false
    var hasJumped = false
    /// How far its sound runs ahead of its clock: for MP3 on iOS 27 by half a packet, after a jump by one more
    /// (OBSERVED: 576 and 1,729 samples).
    var ahead: TimeInterval {
        #if os(macOS)
        return 0
        #else
        guard let packets, packets.format == kAudioFormatMPEGLayer3 else { return 0 }
        return Double(packets.frames / 2 + (hasJumped ? packets.frames + 1 : 0)) / Double(packets.rate)
        #endif
    }
    let loaderID: UUID
    let loader: DulcetAVAssetResourceLoaderDelegate
    var isPreloaded: Bool
    var observers: [NSKeyValueObservation] = []
    var notificationObservers: [NSObjectProtocol] = []
    var readyEmitted = false
    var playRequested = false
    var progressBegan = false
    var progressStartWallClock: Date?
    var buffering = false
    var pausedAfterProgress = false
    var endEmitted = false
    var failureEmitted = false
    var waitingForRefresh = false
    var startupRecoveryAttempted = false
    /// Monotonic seconds since the watchdog first saw this song's time stand still, and whether it
    /// has already asked the player to play again (``DulcetAVPlayerEngine/stallWatchdogInterval``).
    var stallSince: TimeInterval?
    var stallReasserted = false
    var startupPlayRequestedAt: TimeInterval?
    var startupRecoveryToken: UUID?
    var cancelStartupRecoveryTimer: (@Sendable () -> Void)?
    var pendingSeek: PendingSeek?
    var seekTarget: TimeInterval? { pendingSeek?.target }
    var isSeeking: Bool { pendingSeek != nil }
    var seekStarted: TimeInterval = 0
    var seekSample: TimeInterval?
    var seekBytes: UInt64 = 0
    var resourceBytes: UInt64 {
        (plan.resource as? any DulcetPlaybackResourceLoading)?.receivedPlaybackBytes ?? 0
    }
    var rebuilding = false
    var recoveredReset = false
    var openedAgain = false
    var previousSeekability: DulcetPlaybackSeekability?
    var seekGeneration: UInt64 = 0
    var lastSampledPosition: TimeInterval = 0
    var lastSampleMonotonic: DulcetMonotonicInstant?
    var duration: TimeInterval?
    var systemDurationHint: TimeInterval?
    var systemDuration: TimeInterval? {
        duration.map { $0 + plan.mediaTimeOffset + (plan.entrance?.offset ?? 0) } ?? systemDurationHint ?? (plan.mediaTimeOffset > 0 ? plan.duration : nil)
    }
    var seekability: DulcetPlaybackSeekability = .unknown
    // Ready can precede duration. Byte ranges allow restoration before the
    // scrubber has a duration, even if one never arrives.
    var canSeek: Bool {
        seekability == .seekable ||
            (seekability == .unknown && loader.latestContentInformation?.supportsByteRanges == true)
    }
    var rate: Double

    init(
        plan: DulcetPlaybackPlan, loaderID: UUID,
        item: AVPlayerItem,
        loader: DulcetAVAssetResourceLoaderDelegate,
        isPreloaded: Bool,
        rate: Double
    ) {
        self.plan = plan
        self.item = item
        self.loaderID = loaderID
        self.loader = loader
        self.isPreloaded = isPreloaded
        self.rate = rate
    }

    func cloneItem() {
        leavesAt = nil
        hasJumped = false
        if loader.admitNewDecoder(), let opened = item.asset as? AVURLAsset {
            let asset = AVURLAsset(url: opened.url.appendingPathComponent(UUID().uuidString))
            asset.resourceLoader.setDelegate(loader, queue: opened.resourceLoader.delegateQueue)
            let fresh = AVPlayerItem(asset: asset)
            // The mix names its track by ID, which the same bytes give again.
            fresh.audioMix = mixedVolume == nil ? nil : item.audioMix
            item = fresh
            return
        }
        // AVPlayerItem's NSCopying implementation keeps the asset and the installed audio mix.
        if mixedVolume != nil, let copy = item.copy() as? AVPlayerItem { item = copy }
        else { item = AVPlayerItem(asset: item.asset) }
    }

    /// The server has answered for it and its first bytes are here.
    var isOpen: Bool { loader.latestContentInformation != nil }

    func cancelPendingSeek() {
        let pending = pendingSeek
        pendingSeek = nil
        pending?.reject(.invalidState)
    }

    func invalidate() {
        cancelPendingSeek()
        loadingMix?.cancel()
        #if !os(tvOS)
        loadingEQ?.cancel()
        loadingEQ = nil
        #endif
        cancelStartupRecovery()
        observers.forEach { $0.invalidate() }
        observers.removeAll()
        notificationObservers.forEach(NotificationCenter.default.removeObserver)
        notificationObservers.removeAll()
    }

    func cancelStartupRecovery() {
        startupPlayRequestedAt = nil
        startupRecoveryToken = nil
        cancelStartupRecoveryTimer?()
        cancelStartupRecoveryTimer = nil
    }

    func snapshot() -> DulcetPlaybackObservationSnapshot {
        let status: DulcetPlaybackObservationStatus = if failureEmitted {
            .failed
        } else if buffering {
            .buffering
        } else if pausedAfterProgress {
            .paused
        } else if progressBegan {
            .progressing
        } else if readyEmitted {
            .ready
        } else {
            .preparing
        }
        return DulcetPlaybackObservationSnapshot(
            status: status,
            mediaPosition: lastSampledPosition,
            duration: duration,
            seekability: seekability,
            rate: rate,
            progressStartWallClock: progressStartWallClock
        )
    }
}
