import Foundation
import ImageIO
import os

/// What the song that plays needs of the link.
public enum DulcetSongLinkNeed: Sendable {
    case nothing
    /// It has enough in hand for now, and bytes to come on a slow link.
    case stillLoads
    /// It opens or has run dry.
    case now
}

/// Coordinates cover-art network starts against active song openings and data stalls so the song
/// gets the link first. Memory and disk cache hits never consult this gate. Transfers under way go on
/// when the gate closes, except on a slow link when a song starts to open: they begin anew after it.
@MainActor
public final class DulcetArtworkFetchGate {
    public typealias Scheduler = @MainActor (Duration, @escaping @MainActor () -> Void) -> (@MainActor () -> Void)

    public static let defaultMaximumWait: Duration = .seconds(4)
    private static let log = Logger(subsystem: "com.legitimateapps.dulcet", category: "ArtworkGate")

    public static let defaultScheduler: Scheduler = { delay, fire in
        let task = Task { @MainActor in
            do {
                try await Task.sleep(for: delay)
            } catch {
                return
            }
            guard !Task.isCancelled else { return }
            fire()
        }
        return { task.cancel() }
    }

    private enum HoldKind: Equatable {
        case opening
        case stall
    }

    private struct Hold {
        let id: String
        var kind: HoldKind
        let token: UUID
        let cancelDeadline: @MainActor () -> Void
    }

    private struct Waiter {
        let id: UUID
        let cover: DulcetArtworkCacheKey?
        /// Stops the download, which can begin anew. False when there is none to stop.
        let stepBack: (@MainActor () -> Bool)?
        let proceed: @MainActor (Turn) -> Void
    }

    private let maximumWait: Duration
    private let schedule: Scheduler
    private var activeHold: Hold? {
        didSet { songsNeed = activeHold != nil ? .now : isShared ? .stillLoads : .nothing }
    }
    private var expiredOpeningID: String?
    private var waiters: [Waiter] = []
    private var running: [UUID: (waiter: Waiter, since: ContinuousClock.Instant)] = [:] {
        didSet {
            let until = running.values.map(\.since).max().map { $0 + Self.countsFor }
            busyUntil.withLock { $0 = until }
        }
    }
    private nonisolated let busyUntil = OSAllocatedUnfairLock<ContinuousClock.Instant?>(initialState: nil)
    /// Covers are on their way. What is only read in advance waits meanwhile.
    public nonisolated var isBusy: Bool { busyUntil.withLock { $0.map { .now < $0 } ?? false } }
    private var isDraining = false
    private var room = DulcetPlaybackLinkRoom.ample {
        didSet { songsNeed = activeHold != nil ? .now : isShared ? .stillLoads : .nothing }
    }
    /// Downloads stand back for it.
    public private(set) var songsNeed = DulcetSongLinkNeed.nothing {
        didSet { if songsNeed != oldValue { songsNeedChanged?(songsNeed) } }
    }
    public var songsNeedChanged: (@MainActor (DulcetSongLinkNeed) -> Void)?
    private var isShared: Bool { room != .all && room != .ample }

    /// When a cover's turn has come: the largest size the link is good for now, and whether it had to wait.
    struct Turn {
        let most: DulcetArtworkSizeBucket
        let waited: Bool
    }

    private func lets(_ cover: DulcetArtworkCacheKey?) -> Bool {
        let underWay = running.values.filter { $0.since.duration(to: .now) < Self.countsFor }
        if let activeHold {
            return activeHold.kind == .stall && room == .little && isOfTheSong(cover) && underWay.isEmpty
        }
        // One size of a picture at a time: the others can use it.
        return !isShared || underWay.count < Self.besideASong
            && !underWay.contains { $0.waiter.cover != nil && $0.waiter.cover?.artworkKey == cover?.artworkKey }
    }

    private func isOfTheSong(_ cover: DulcetArtworkCacheKey?) -> Bool {
        songCover != nil && cover?.artworkKey == songCover
    }

    /// Those of the song that plays first, the largest before the others, and then who came first.
    private var next: Int? {
        let own = waiters.indices.filter { isOfTheSong(waiters[$0].cover) }
            .sorted { (waiters[$0].cover?.sizeBucket.rawValue ?? 0) > (waiters[$1].cover?.sizeBucket.rawValue ?? 0) }
        return (own + waiters.indices).first { lets(waiters[$0].cover) }
    }

    /// Covers under way at once while a song on a slow link still has bytes to come. Only a song that starts to open calls
    /// them back, so they are few enough for this one to take the link again soon. One that takes long no longer counts: after a dead spot
    /// its connection can hang for a minute.
    private static let besideASong = 2, countsFor: Duration = .seconds(12)

    public var isHolding: Bool { activeHold != nil }
    /// Asked when a hold has lasted ``defaultMaximumWait``: does the song it is for still get its bytes? Then the covers
    /// wait on, or they would take the line from it.
    public var isSongArriving: (@MainActor () -> Bool)?
    /// Asked when a song starts to open. On a slow link its first bytes can take as long as that to come.
    public var isLinkSlow: (@MainActor () -> Bool)?
    /// The picture of the song that plays: the player, the Lock Screen and the car show it. It goes before all others,
    /// and doesn't wait until the song has plenty in hand.
    public var songCover: String? {
        didSet { if songCover != oldValue { drainWaiters() } }
    }

    public init(
        maximumWait: Duration = DulcetArtworkFetchGate.defaultMaximumWait,
        schedule: @escaping Scheduler = DulcetArtworkFetchGate.defaultScheduler
    ) {
        self.maximumWait = maximumWait
        self.schedule = schedule
    }

    /// Holds new cover downloads while `id` is opening. Replacing an earlier hold resets the
    /// per-opening wait ceiling without releasing queued waiters in between.
    public func beginOpening(id: String) {
        if activeHold?.id == id && activeHold?.kind == .opening { return }
        if expiredOpeningID == id { return }
        expiredOpeningID = nil
        assumeRoom()
        installHold(id: id, kind: .opening)
        if isShared { callBack() }
    }

    /// The rest of a large cover would keep the song waiting for seconds. They are the first to go on afterwards.
    private func callBack() {
        for (id, download) in running.sorted(by: { $0.value.since > $1.value.since }) where download.waiter.stepBack?() == true {
            running[id] = nil
            waiters.insert(download.waiter, at: 0)
            Self.log.info("cover steps back size=\(download.waiter.cover?.sizeBucket.rawValue ?? 0, privacy: .public)")
        }
    }

    /// The song prepared behind `id` took over from it.
    public func advanced(from id: String) {
        assumeRoom()
        end(id: id)
    }

    /// Until a song says what it leaves of the link, covers share a slow one with it.
    private func assumeRoom() { room = isLinkSlow?() == true ? .some : .ample }

    /// What the song `id`, the one that plays, leaves of the link. Said again and again while it plays.
    public func note(_ room: DulcetPlaybackLinkRoom, for id: String) {
        self.room = room
        if room == .none || room == .little { holdBehind(id: id) } else { end(id: id) }
        drainWaiters()
    }

    /// Holds new cover downloads while an already-open song `id` is stalled for data.
    public func beginStall(id: String) {
        if room == .little { room = .none }
        holdBehind(id: id)
    }

    private func holdBehind(id: String) {
        if activeHold?.id == id {
            activeHold?.kind = .stall
            return
        }
        installHold(id: id, kind: .stall)
    }

    /// Releases an opening or stall hold owned by `id` (ready, failed, stopped, or replaced).
    public func end(id: String) {
        if expiredOpeningID == id { expiredOpeningID = nil }
        guard activeHold?.id == id else { return }
        releaseHold()
    }

    /// Releases any active hold (stop, disconnect, pause, or binding change).
    public func endAll() {
        expiredOpeningID = nil
        room = .ample
        guard activeHold != nil else { return drainWaiters() }
        releaseHold()
    }

    /// Runs `proceed` immediately when the gate is open, or once it opens. The returned handle is cancelled once the
    /// download is over or no longer wanted: it makes room for the next one.
    public func whenOpen(_ proceed: @escaping @MainActor () -> Void) -> any DulcetArtworkFetchOperation {
        whenOpen(for: nil) { _ in proceed() }
    }

    func whenOpen(
        for cover: DulcetArtworkCacheKey?,
        stepBack: (@MainActor () -> Bool)? = nil,
        _ proceed: @escaping @MainActor (Turn) -> Void
    ) -> any DulcetArtworkFetchOperation {
        let waiter = Waiter(id: UUID(), cover: cover, stepBack: stepBack, proceed: proceed), token = waiter.id
        if lets(cover) { start(waiter, waited: false) } else { waiters.append(waiter) }
        return DulcetArtworkWait { [weak self] in
            guard let self else { return }
            waiters.removeAll { $0.id == token }
            running[token] = nil
            drainWaiters()
        }
    }

    private func installHold(id: String, kind: HoldKind) {
        activeHold?.cancelDeadline()
        if activeHold == nil { Self.log.info("covers wait opening=\(kind == .opening, privacy: .public)") }
        let token = UUID()
        let deadlineBox = DeadlineCancelBox()
        activeHold = Hold(id: id, kind: kind, token: token, cancelDeadline: { deadlineBox.cancel() })
        let wait = kind == .opening && isLinkSlow?() == true ? maximumWait * 3 : maximumWait
        let stop = schedule(wait) { [weak self] in
            deadlineBox.expired = true
            self?.deadlineReached(token: token)
        }
        if deadlineBox.expired {
            stop()
        } else {
            deadlineBox.stop = stop
        }
    }

    private func deadlineReached(token: UUID) {
        guard let hold = activeHold, hold.token == token else { return }
        if isSongArriving?() == true { return installHold(id: hold.id, kind: hold.kind) }
        if hold.kind == .opening { expiredOpeningID = hold.id }
        // Its bytes can still come, and a page full of covers would keep them away for half a minute.
        if !isShared { room = .some }
        Self.log.info("nothing comes for the song")
        releaseHold()
    }

    private func releaseHold() {
        let hold = activeHold
        activeHold = nil
        hold?.cancelDeadline()
        Self.log.info("covers go on, waiting=\(self.waiters.count, privacy: .public) shared=\(self.isShared, privacy: .public)")
        drainWaiters()
    }

    private func drainWaiters() {
        guard !isDraining else { return }
        isDraining = true
        defer { isDraining = false }
        while let next { start(waiters.remove(at: next), waited: true) }
    }

    private func start(_ waiter: Waiter, waited: Bool) {
        running[waiter.id] = (waiter, .now)
        Self.log.debug("cover goes size=\(waiter.cover?.sizeBucket.rawValue ?? 0, privacy: .public) own=\(self.isOfTheSong(waiter.cover), privacy: .public) waited=\(waited, privacy: .public)")
        waiter.proceed(Turn(most: isShared ? .pixels512 : .pixels1024, waited: waited))
    }
}

@MainActor
private final class DeadlineCancelBox {
    var stop: (@MainActor () -> Void)?
    var expired = false
    func cancel() {
        let cancel = stop
        stop = nil
        cancel?()
    }
}

/// Exposes the shared fetch gate owned by an artwork fetcher so the playback controller opens and
/// closes the same gate without views knowing about it.
@MainActor
public protocol DulcetArtworkGateProviding: AnyObject {
    var artworkFetchGate: DulcetArtworkFetchGate { get }
}

/// Result of one underlying remote cover-art transfer before purpose-specific interpretation.
public enum DulcetArtworkRemoteTransferOutcome: Sendable, Equatable {
    case loaded(Data, freshForSeconds: TimeInterval?)
    /// Another size than the one asked for, which was good enough while a song needed the link.
    case loadedOtherSize(Data, DulcetArtworkSizeBucket)
    case unavailable
    case failed
    case cancelled
}

/// Key identifying one remote cover-art transfer. Redacted in descriptions and mirrors so server
/// addresses and usernames never appear in logs or diagnostics.
public struct DulcetArtworkTransferKey: Hashable, Sendable,
    CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let serverID: String
    public let artworkKey: String
    public let sizeBucket: DulcetArtworkSizeBucket
    public let generation: UInt64
    public let normalizedServerURL: String
    public let username: String
    public let allowLocalHTTP: Bool

    public init(
        serverID: String,
        artworkKey: String,
        sizeBucket: DulcetArtworkSizeBucket,
        generation: UInt64,
        normalizedServerURL: String,
        username: String,
        allowLocalHTTP: Bool
    ) {
        self.serverID = serverID
        self.artworkKey = artworkKey
        self.sizeBucket = sizeBucket
        self.generation = generation
        self.normalizedServerURL = normalizedServerURL
        self.username = username
        self.allowLocalHTTP = allowLocalHTTP
    }

    public var description: String { "DulcetArtworkTransferKey(<redacted>)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror {
        Mirror(self, children: [("artworkTransferKey", "<redacted>" as Any)], displayStyle: .struct)
    }
}

/// Coalesces concurrent artwork work sharing a key so only one underlying transfer runs at a time,
/// optionally waiting for a ``DulcetArtworkFetchGate`` before starting that transfer.
///
/// Every asker receives the result. One asker cancelling leaves the transfer running for the rest;
/// cancelling the last asker cancels the gate wait or underlying transfer. Outcomes (including
/// failures) are never retained after delivery.
@MainActor
public final class DulcetArtworkFetchCoalescer<Key: Hashable, Value: Sendable> {
    private final class Entry {
        var waiters: [(id: UUID, deliver: @MainActor (Value) -> Void)] = []
        var gateWait: (any DulcetArtworkFetchOperation)?
        var stopTransfer: (@MainActor () -> Void)?
        var finished = false
        var cancelledByWaiters = false
        /// Counts the transfers begun and called back, so that one called back can't answer any more.
        var round = 0
    }

    private var inFlight: [Key: Entry] = [:]
    public let gate: DulcetArtworkFetchGate?

    public init(gate: DulcetArtworkFetchGate? = nil) {
        self.gate = gate
    }

    public var activeCount: Int { inFlight.count }
    /// Everyone waiting for a transfer. An asker joins only after its own look on disk.
    var askerCount: Int { inFlight.values.reduce(0) { $0 + $1.waiters.count } }

    @discardableResult
    public func request(
        key: Key,
        waitsForGate: Bool = true,
        start: @escaping @MainActor (@escaping @MainActor (Value) -> Void) -> (@MainActor () -> Void),
        completion: @escaping @MainActor (Value) -> Void
    ) -> any DulcetArtworkFetchOperation {
        request(key: key, waitsForGate: waitsForGate, cover: nil, start: { _, finish in start(finish) }, completion: completion)
    }

    func request(
        key: Key,
        waitsForGate: Bool = true,
        cover: DulcetArtworkCacheKey?,
        start: @escaping @MainActor (DulcetArtworkFetchGate.Turn, @escaping @MainActor (Value) -> Void) -> (@MainActor () -> Void),
        completion: @escaping @MainActor (Value) -> Void
    ) -> any DulcetArtworkFetchOperation {
        let waiterID = UUID()
        if let existing = inFlight[key] {
            existing.waiters.append((waiterID, completion))
            return makeCancelHandle(key: key, entry: existing, waiterID: waiterID)
        }
        let entry = Entry()
        entry.waiters.append((waiterID, completion))
        inFlight[key] = entry

        let beginTransfer: @MainActor (DulcetArtworkFetchGate.Turn) -> Void = { [weak self, weak entry] turn in
            guard let self, let entry, !entry.finished, self.inFlight[key] === entry else { return }
            entry.round += 1
            let round = entry.round
            let stop = start(turn) { [weak self, weak entry] value in
                guard let self, let entry, !entry.finished, entry.round == round, self.inFlight[key] === entry else { return }
                entry.finished = true
                self.inFlight[key] = nil
                entry.stopTransfer = nil
                entry.gateWait?.cancel()
                entry.gateWait = nil
                let snapshot = entry.waiters.map(\.id)
                for id in snapshot {
                    guard let index = entry.waiters.firstIndex(where: { $0.id == id }) else { continue }
                    let waiter = entry.waiters.remove(at: index)
                    waiter.deliver(value)
                }
            }
            if entry.finished {
                if entry.cancelledByWaiters { stop() }
            } else {
                entry.stopTransfer = stop
            }
        }

        if waitsForGate, let gate {
            let wait = gate.whenOpen(for: cover, stepBack: { [weak entry] in
                guard let entry, !entry.finished, let stop = entry.stopTransfer else { return false }
                entry.stopTransfer = nil
                entry.round += 1
                stop()
                return true
            }, beginTransfer)
            if entry.finished { wait.cancel() } else { entry.gateWait = wait }
        } else {
            beginTransfer(.init(most: .pixels1024, waited: false))
        }

        return makeCancelHandle(key: key, entry: entry, waiterID: waiterID)
    }

    /// Attaches a waiter to an already in-flight transfer matching `predicate`, if one exists.
    func joinExisting(
        where predicate: (Key) -> Bool,
        completion: @escaping @MainActor (Key, Value) -> Void
    ) -> (any DulcetArtworkFetchOperation)? {
        guard let (key, existing) = inFlight.first(where: { !$0.value.finished && predicate($0.key) }) else {
            return nil
        }
        let waiterID = UUID()
        existing.waiters.append((waiterID, { value in completion(key, value) }))
        return makeCancelHandle(key: key, entry: existing, waiterID: waiterID)
    }

    /// Stops matching in-flight work without notifying its waiters (used when an account retires).
    public func drop(where predicate: (Key) -> Bool) {
        let matching = inFlight.keys.filter(predicate)
        for key in matching {
            guard let entry = inFlight.removeValue(forKey: key), !entry.finished else { continue }
            entry.finished = true
            entry.cancelledByWaiters = true
            entry.waiters.removeAll()
            let gateWait = entry.gateWait
            entry.gateWait = nil
            let stop = entry.stopTransfer
            entry.stopTransfer = nil
            gateWait?.cancel()
            stop?()
        }
    }

    private func makeCancelHandle(key: Key, entry: Entry, waiterID: UUID) -> any DulcetArtworkFetchOperation {
        DulcetArtworkWait { [weak self, weak entry] in
            guard let entry else { return }
            entry.waiters.removeAll { $0.id == waiterID }
            guard entry.waiters.isEmpty, !entry.finished else { return }
            entry.finished = true
            entry.cancelledByWaiters = true
            if let self, self.inFlight[key] === entry {
                self.inFlight[key] = nil
            }
            let gateWait = entry.gateWait
            entry.gateWait = nil
            let stop = entry.stopTransfer
            entry.stopTransfer = nil
            gateWait?.cancel()
            stop?()
        }
    }
}

/// Disk-cached, coalesced, gate-respecting artwork fetch pipeline shared by native artwork fetchers.
///
/// Disk hits complete immediately without consulting the gate. Remote transfers coalesce by
/// ``DulcetArtworkTransferKey`` and wait for ``gate`` before starting, writing a validated image to
/// ``cache`` once before notifying every waiting caller.
@MainActor
public final class DulcetArtworkFetchPipeline {
    public typealias RemoteStarter = @MainActor (
        DulcetArtworkFetchRequest,
        String,
        @escaping @MainActor (DulcetArtworkRemoteTransferOutcome) -> Void
    ) -> (@MainActor () -> Void)

    public let cache: DulcetArtworkDiskCache
    public let gate: DulcetArtworkFetchGate
    private let coalescer: DulcetArtworkFetchCoalescer<DulcetArtworkTransferKey, DulcetArtworkRemoteTransferOutcome>
    private let reconcileCacheBudget: (@MainActor (String) -> Void)?
    private let startRemoteFetch: RemoteStarter
    private var isRenewing = false

    public init(
        cache: DulcetArtworkDiskCache,
        gate: DulcetArtworkFetchGate? = nil,
        reconcileCacheBudget: (@MainActor (String) -> Void)? = nil,
        startRemoteFetch: @escaping RemoteStarter
    ) {
        self.cache = cache
        let gate = gate ?? DulcetArtworkFetchGate()
        self.gate = gate
        self.coalescer = DulcetArtworkFetchCoalescer(gate: gate)
        self.reconcileCacheBudget = reconcileCacheBudget
        self.startRemoteFetch = startRemoteFetch
    }

    var remoteAskerCount: Int { coalescer.askerCount }

    public func fetch(
        _ request: DulcetArtworkFetchRequest,
        generation: UInt64 = 0,
        authorizeCacheWrite: @escaping @Sendable () -> Bool = { true },
        mayFetchRemote: @escaping @MainActor () -> Bool = { true },
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> any DulcetArtworkFetchOperation {
        guard let artworkKey = request.reference.artworkKey else {
            completion(.unavailable)
            return DulcetArtworkWait {}
        }
        let operation = PipelineFetchOperation(
            pipeline: self,
            artworkKey: artworkKey,
            generation: generation,
            request: request,
            authorizeCacheWrite: authorizeCacheWrite,
            mayFetchRemote: mayFetchRemote,
            completion: completion
        )
        operation.start()
        return operation
    }

    /// Joins or starts a coalesced, gate-respecting remote transfer for `(serverID, artworkKey, sizeBucket)`
    /// and caches the validated image on disk before delivering the outcome.
    /// - Parameter takesOtherSizes: while a song needs the link, 512 pixels do for a page that would show more, and so
    ///   does a copy that came while this one waited.
    public func fetchRemoteCoalesced(
        request: DulcetArtworkFetchRequest,
        artworkKey: String,
        generation: UInt64,
        takesOtherSizes: Bool = false,
        authorizeCacheWrite: @escaping @Sendable () -> Bool,
        mayFetchRemote: @escaping @MainActor () -> Bool,
        completion: @escaping @MainActor (DulcetArtworkRemoteTransferOutcome) -> Void
    ) -> any DulcetArtworkFetchOperation {
        let transferKey = DulcetArtworkTransferKey(
            serverID: request.reference.serverID,
            artworkKey: artworkKey,
            sizeBucket: request.sizeBucket,
            generation: generation,
            normalizedServerURL: request.normalizedServerURL,
            username: request.username,
            allowLocalHTTP: request.allowLocalHTTP
        )
        if takesOtherSizes,
           let joined = coalescer.joinExisting(where: { existing in
               existing.serverID == transferKey.serverID &&
               existing.artworkKey == transferKey.artworkKey &&
               existing.generation == transferKey.generation &&
               existing.normalizedServerURL == transferKey.normalizedServerURL &&
               existing.username == transferKey.username &&
               existing.allowLocalHTTP == transferKey.allowLocalHTTP &&
               existing.sizeBucket.rawValue >= transferKey.sizeBucket.rawValue
           }, completion: { existingKey, outcome in
               if existingKey.sizeBucket != transferKey.sizeBucket,
                  case let .loaded(data, _) = outcome {
                   completion(.loadedOtherSize(data, existingKey.sizeBucket))
               } else {
                   completion(outcome)
               }
           }) {
            return joined
        }
        let cacheKey = DulcetArtworkCacheKey(
            serverID: request.reference.serverID,
            artworkKey: artworkKey,
            sizeBucket: request.sizeBucket,
            isMade: request.purpose == .made
        )
        return coalescer.request(key: transferKey, cover: cacheKey, start: { [weak self] turn, finish in
            guard let self else { finish(.cancelled); return {} }
            guard mayFetchRemote() else { finish(.cancelled); return {} }
            let state = RemoteTransferState()
            let size = takesOtherSizes && turn.most.rawValue < request.sizeBucket.rawValue ? turn.most : request.sizeBucket
            let key = DulcetArtworkCacheKey(serverID: cacheKey.serverID, artworkKey: artworkKey, sizeBucket: size, isMade: cacheKey.isMade)
            let transfer: @MainActor () -> Void = { [weak self] in
                self?.transfer(request.asking(for: size), artworkKey: artworkKey, as: key, state: state, authorizeCacheWrite: authorizeCacheWrite,
                               mayFetchRemote: mayFetchRemote) { outcome in
                    if size != request.sizeBucket, case let .loaded(picture, _) = outcome {
                        finish(.loadedOtherSize(picture, size))
                    } else { finish(outcome) }
                }
            }
            guard takesOtherSizes, turn.waited || size != request.sizeBucket else { transfer(); return { state.cancel() } }
            state.task = Task { @MainActor [cache] in
                let same = await cache.saved(for: key).map { (bucket: size, saved: $0) }
                let found = if let same { same } else { await cache.alternate(for: key) }
                guard !Task.isCancelled, !state.cancelled else { return }
                guard let found, found.bucket.rawValue >= size.rawValue, !found.saved.isStale,
                      Self.isDecodableImage(found.saved.data) else { return transfer() }
                finish(found.bucket == request.sizeBucket ? .loaded(found.saved.data, freshForSeconds: nil)
                    : .loadedOtherSize(found.saved.data, found.bucket))
            }
            return { state.cancel() }
        }, completion: completion)
    }

    private func transfer(
        _ request: DulcetArtworkFetchRequest,
        artworkKey: String,
        as cacheKey: DulcetArtworkCacheKey,
        state: RemoteTransferState,
        authorizeCacheWrite: @escaping @Sendable () -> Bool,
        mayFetchRemote: @escaping @MainActor () -> Bool,
        finish: @escaping @MainActor (DulcetArtworkRemoteTransferOutcome) -> Void
    ) {
        let stopRemote = startRemoteFetch(request, artworkKey) { [weak self] remoteOutcome in
            guard !state.cancelled, !state.completed else { return }
            state.completed = true
            state.stopRemote = nil
            guard let self, mayFetchRemote() else { finish(.cancelled); return }
            switch remoteOutcome {
            case let .loaded(data, freshFor):
                guard Self.isDecodableImage(data) else {
                    finish(.unavailable)
                    return
                }
                state.task = Task { @MainActor [weak self] in
                    guard let self, !Task.isCancelled, !state.cancelled else { return }
                    guard mayFetchRemote() else { finish(.cancelled); return }
                    let picture = await self.cache.insert(
                        data,
                        for: cacheKey,
                        freshFor: freshFor,
                        authorize: authorizeCacheWrite
                    )
                    self.reconcileCacheBudget?(request.reference.serverID)
                    guard !Task.isCancelled, !state.cancelled else { return }
                    guard mayFetchRemote() else { finish(.cancelled); return }
                    finish(.loaded(picture, freshForSeconds: freshFor))
                }
            case .loadedOtherSize, .unavailable, .failed, .cancelled:
                finish(remoteOutcome)
            }
        }
        if state.cancelled {
            stopRemote()
        } else if !state.completed {
            state.stopRemote = stopRemote
        }
    }

    /// Fetches the rough covers read so far once more, one after another, so that no cover somebody waits
    /// for stands behind them. Asked after every load, because at launch covers are read before the server
    /// may be asked.
    fileprivate func renewRoughCovers(
        like request: DulcetArtworkFetchRequest,
        generation: UInt64,
        authorizeCacheWrite: @escaping @Sendable () -> Bool,
        mayFetchRemote: @escaping @MainActor () -> Bool
    ) {
        guard !isRenewing, !request.cachedOnly, request.purpose != .made, mayFetchRemote() else { return }
        isRenewing = true
        Task { @MainActor [weak self] in
            guard let self else { return }
            guard let key = await self.cache.takeRough(serverID: request.reference.serverID) else {
                self.isRenewing = false
                return
            }
            _ = self.fetchRemoteCoalesced(
                request: DulcetArtworkFetchRequest(
                    reference: DulcetArtworkReference(serverID: key.serverID, artworkKey: key.artworkKey),
                    sizeBucket: key.sizeBucket,
                    normalizedServerURL: request.normalizedServerURL,
                    username: request.username,
                    password: request.password,
                    allowLocalHTTP: request.allowLocalHTTP
                ),
                artworkKey: key.artworkKey,
                generation: generation,
                authorizeCacheWrite: authorizeCacheWrite,
                mayFetchRemote: mayFetchRemote
            ) { [weak self] _ in
                self?.isRenewing = false
                self?.renewRoughCovers(like: request, generation: generation, authorizeCacheWrite: authorizeCacheWrite,
                                       mayFetchRemote: mayFetchRemote)
            }
        }
    }

    /// Stops all in-flight remote transfers for `serverID` without notifying waiters.
    public func drop(serverID: String) {
        isRenewing = false
        coalescer.drop { $0.serverID == serverID }
    }

    public static func isDecodableImage(_ data: Data) -> Bool {
        CGImageSourceCreateWithData(data as CFData, nil) != nil
    }
}

@MainActor
private final class RemoteTransferState {
    var cancelled = false
    var completed = false
    var stopRemote: (@MainActor () -> Void)?
    var task: Task<Void, Never>?

    func cancel() {
        guard !cancelled else { return }
        cancelled = true
        let stop = stopRemote
        stopRemote = nil
        stop?()
        task?.cancel()
        task = nil
    }
}

@MainActor
private final class PipelineFetchOperation: DulcetArtworkFetchOperation {
    private weak var pipeline: DulcetArtworkFetchPipeline?
    private let artworkKey: String
    private let generation: UInt64
    private let request: DulcetArtworkFetchRequest
    private let authorizeCacheWrite: @Sendable () -> Bool
    private let mayFetchRemote: @MainActor () -> Bool
    private var completion: (@MainActor (DulcetArtworkFetchOutcome) -> Void)?
    private var diskTask: Task<Void, Never>?
    private var transferOperation: (any DulcetArtworkFetchOperation)?
    private var cancelled = false

    init(
        pipeline: DulcetArtworkFetchPipeline,
        artworkKey: String,
        generation: UInt64,
        request: DulcetArtworkFetchRequest,
        authorizeCacheWrite: @escaping @Sendable () -> Bool,
        mayFetchRemote: @escaping @MainActor () -> Bool,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) {
        self.pipeline = pipeline
        self.artworkKey = artworkKey
        self.generation = generation
        self.request = request
        self.authorizeCacheWrite = authorizeCacheWrite
        self.mayFetchRemote = mayFetchRemote
        self.completion = completion
    }

    func start() {
        let key = cacheKey
        diskTask = Task { @MainActor in
            defer {
                self.diskTask = nil
                self.pipeline?.renewRoughCovers(like: self.request, generation: self.generation,
                                                authorizeCacheWrite: self.authorizeCacheWrite, mayFetchRemote: self.mayFetchRemote)
            }
            guard let pipeline = self.pipeline else { return }
            guard !Task.isCancelled, !self.cancelled else { return }
            var fallback: DulcetArtworkFetchOutcome?
            if self.request.purpose == .recheck {
                guard !self.request.cachedOnly, self.mayFetchRemote() else { self.deliver(.unavailable); return }
                self.startNetworkRequest(pipeline: pipeline, fallback: nil)
                return
            }
            if self.request.purpose == .photo {
                await self.startPhoto(pipeline: pipeline, key: key)
                return
            }
            if !self.request.excludedSizeBuckets.contains(key.sizeBucket),
               let cached = await pipeline.cache.saved(for: key) {
                guard !Task.isCancelled, !self.cancelled else { return }
                if DulcetArtworkFetchPipeline.isDecodableImage(cached.data) {
                    guard cached.isStale, !self.request.cachedOnly, self.mayFetchRemote() else {
                        self.deliver(.loaded(cached.data))
                        return
                    }
                    fallback = .loaded(cached.data)
                } else {
                    await pipeline.cache.remove(key)
                }
            }
            if fallback == nil,
               let alternate = await pipeline.cache.alternate(for: key, excluding: self.request.excludedSizeBuckets),
               DulcetArtworkFetchPipeline.isDecodableImage(alternate.saved.data) {
                fallback = .loadedFromOtherSize(alternate.saved.data, alternate.bucket)
                if alternate.bucket.rawValue > key.sizeBucket.rawValue, !alternate.saved.isStale {
                    self.deliver(fallback ?? .unavailable)
                    return
                }
            }
            guard !Task.isCancelled, !self.cancelled else { return }
            guard !self.request.cachedOnly, self.mayFetchRemote() else {
                self.deliver(fallback ?? .unavailable)
                return
            }
            self.startNetworkRequest(pipeline: pipeline, fallback: fallback)
        }
    }

    private func startPhoto(pipeline: DulcetArtworkFetchPipeline, key: DulcetArtworkCacheKey) async {
        let saved = await pipeline.cache.saved(for: key)
        guard !Task.isCancelled, !cancelled else { return }
        if let saved, saved.isPhoto == true, !saved.isStale || request.cachedOnly {
            deliver(.loaded(saved.data))
            return
        }
        var fallback = saved.flatMap { $0.isPhoto == true ? DulcetArtworkFetchOutcome.loaded($0.data) : nil }
        if fallback == nil, let alternate = await pipeline.cache.alternate(for: key), alternate.saved.isPhoto == true {
            fallback = .loadedFromOtherSize(alternate.saved.data, alternate.bucket)
        }
        guard !Task.isCancelled, !cancelled else { return }
        guard !request.cachedOnly, mayFetchRemote() else { deliver(fallback ?? .unavailable); return }
        startNetworkRequest(pipeline: pipeline, fallback: fallback)
    }

    private func startNetworkRequest(pipeline: DulcetArtworkFetchPipeline, fallback: DulcetArtworkFetchOutcome?) {
        diskTask = nil
        let operation = pipeline.fetchRemoteCoalesced(
            request: request,
            artworkKey: artworkKey,
            generation: generation,
            takesOtherSizes: request.purpose == .picture,
            authorizeCacheWrite: authorizeCacheWrite,
            mayFetchRemote: mayFetchRemote
        ) { outcome in
            guard !self.cancelled else { return }
            self.transferOperation = nil
            guard self.mayFetchRemote() else { self.deliver(.cancelled); return }
            switch outcome {
            case let .loaded(picture, freshFor):
                let isStandIn = self.request.purpose == .photo
                    && freshFor.map(DulcetArtworkDiskCache.isStandIn) == true
                self.deliver(isStandIn ? .unavailable : .loaded(picture))
            case let .loadedOtherSize(picture, bucket):
                self.deliver(.loadedFromOtherSize(picture, bucket))
            case .cancelled:
                self.deliver(.cancelled)
            case .failed:
                self.deliver(fallback ?? .failed)
            case .unavailable:
                self.deliver(fallback ?? .unavailable)
            }
        }
        if !cancelled, completion != nil {
            transferOperation = operation
        }
    }

    func cancel() {
        guard !cancelled else { return }
        cancelled = true
        diskTask?.cancel()
        diskTask = nil
        transferOperation?.cancel()
        transferOperation = nil
        completion = nil
    }

    private var cacheKey: DulcetArtworkCacheKey {
        DulcetArtworkCacheKey(
            serverID: request.reference.serverID,
            artworkKey: artworkKey,
            sizeBucket: request.sizeBucket,
            isMade: request.purpose == .made
        )
    }

    private func deliver(_ outcome: DulcetArtworkFetchOutcome) {
        guard !cancelled, let completion else { return }
        self.completion = nil
        diskTask = nil
        transferOperation = nil
        completion(outcome)
    }
}
