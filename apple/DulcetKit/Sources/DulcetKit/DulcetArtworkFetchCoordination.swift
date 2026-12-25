import Foundation
import ImageIO

/// Coordinates cover-art network starts against active song openings and data stalls so the song
/// gets the link first. Memory and disk cache hits never consult this gate, and transfers already
/// running are never cancelled when the gate closes.
@MainActor
public final class DulcetArtworkFetchGate {
    public typealias Scheduler = @MainActor (Duration, @escaping @MainActor () -> Void) -> (@MainActor () -> Void)

    public static let defaultMaximumWait: Duration = .seconds(4)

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

    private let maximumWait: Duration
    private let schedule: Scheduler
    private var activeHold: Hold?
    private var expiredOpeningID: String?
    private var waiters: [(id: UUID, proceed: @MainActor () -> Void)] = []
    private var running: [UUID: ContinuousClock.Instant] = [:]
    private var isDraining = false
    private var isOpen: Bool {
        activeHold == nil &&
            (!sharesLink || running.values.count { $0.duration(to: .now) < Self.countsFor } < Self.besideASong)
    }
    /// Covers under way at once while a song on a slow link still has bytes to come. They can't be called back, so they
    /// are few enough for the song to take the link again soon. One that takes long no longer counts: after a dead spot
    /// its connection can hang for a minute.
    private static let besideASong = 2, countsFor: Duration = .seconds(12)

    public var isHolding: Bool { activeHold != nil }
    /// Asked when a hold has lasted ``defaultMaximumWait``: does the song it is for still get its bytes? Then the covers
    /// wait on, or they would take the line from it.
    public var isSongArriving: (@MainActor () -> Bool)?
    /// The song that plays still has bytes to come on a slow link. Set again and again while it plays.
    public var sharesLink = false {
        didSet { drainWaiters() }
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
        installHold(id: id, kind: .opening)
    }

    /// Holds new cover downloads while an already-open song `id` is stalled for data, or soon would be.
    public func beginStall(id: String) {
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
        sharesLink = false
        guard activeHold != nil else { return }
        releaseHold()
    }

    /// Runs `proceed` immediately when the gate is open, or once it opens. The returned handle is cancelled once the
    /// download is over or no longer wanted: it makes room for the next one.
    public func whenOpen(_ proceed: @escaping @MainActor () -> Void) -> any DulcetArtworkFetchOperation {
        let token = UUID()
        if isOpen {
            running[token] = .now
            proceed()
        } else {
            waiters.append((token, proceed))
        }
        return DulcetArtworkWait { [weak self] in
            guard let self else { return }
            waiters.removeAll { $0.id == token }
            running[token] = nil
            drainWaiters()
        }
    }

    private func installHold(id: String, kind: HoldKind) {
        activeHold?.cancelDeadline()
        let token = UUID()
        let deadlineBox = DeadlineCancelBox()
        activeHold = Hold(id: id, kind: kind, token: token, cancelDeadline: { deadlineBox.cancel() })
        let stop = schedule(maximumWait) { [weak self] in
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
        releaseHold()
    }

    private func releaseHold() {
        let hold = activeHold
        activeHold = nil
        hold?.cancelDeadline()
        drainWaiters()
    }

    private func drainWaiters() {
        guard !isDraining else { return }
        isDraining = true
        defer { isDraining = false }
        while isOpen, !waiters.isEmpty {
            let waiter = waiters.removeFirst()
            running[waiter.id] = .now
            waiter.proceed()
        }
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
        let waiterID = UUID()
        if let existing = inFlight[key] {
            existing.waiters.append((waiterID, completion))
            return makeCancelHandle(key: key, entry: existing, waiterID: waiterID)
        }
        let entry = Entry()
        entry.waiters.append((waiterID, completion))
        inFlight[key] = entry

        let beginTransfer: @MainActor () -> Void = { [weak self, weak entry] in
            guard let self, let entry, !entry.finished, self.inFlight[key] === entry else { return }
            let stop = start { [weak self, weak entry] value in
                guard let self, let entry, !entry.finished, self.inFlight[key] === entry else { return }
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
            let wait = gate.whenOpen(beginTransfer)
            if entry.finished { wait.cancel() } else { entry.gateWait = wait }
        } else {
            beginTransfer()
        }

        return makeCancelHandle(key: key, entry: entry, waiterID: waiterID)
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
    public func fetchRemoteCoalesced(
        request: DulcetArtworkFetchRequest,
        artworkKey: String,
        generation: UInt64,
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
        let cacheKey = DulcetArtworkCacheKey(
            serverID: request.reference.serverID,
            artworkKey: artworkKey,
            sizeBucket: request.sizeBucket,
            isMade: request.purpose == .made
        )
        return coalescer.request(key: transferKey, waitsForGate: true, start: { [weak self] finish in
            guard let self else { finish(.cancelled); return {} }
            guard mayFetchRemote() else { finish(.cancelled); return {} }
            let state = RemoteTransferState()
            let stopRemote = self.startRemoteFetch(request, artworkKey) { [weak self] remoteOutcome in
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
                    state.insertTask = Task { @MainActor [weak self] in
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
                case .unavailable, .failed, .cancelled:
                    finish(remoteOutcome)
                }
            }
            if state.cancelled {
                stopRemote()
            } else if !state.completed {
                state.stopRemote = stopRemote
            }
            return { state.cancel() }
        }, completion: completion)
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
    var insertTask: Task<Void, Never>?

    func cancel() {
        guard !cancelled else { return }
        cancelled = true
        let stop = stopRemote
        stopRemote = nil
        stop?()
        insertTask?.cancel()
        insertTask = nil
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
