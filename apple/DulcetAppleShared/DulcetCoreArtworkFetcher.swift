import DulcetCore
import DulcetKit
import Foundation
import ImageIO

// The Kotlin getter reads an atomic authority and is safe on the disk-cache actor too.
final class DulcetArtworkAccountAccess: @unchecked Sendable {
    private let access: AppleServerIdentityAccess
    init(databaseName: String, serverID: String) {
        access = AppleServerIdentityAccess(databaseName: databaseName, providerInstanceId: serverID)
    }
    var authorized: Bool { access.authorized }
}

/// Plans one artwork trim from the disk cache's usage alone (evictable, pinned bytes): what it
/// reads from the database was read before, off the main thread.
@MainActor
struct DulcetArtworkCacheBudgetPlanning {
    let isCurrent: () -> Bool
    /// True if a fresh ownership read is needed before this trim can finish.
    let finish: (ArtworkCacheBudgetPlan) -> Bool
    let plan: (Int64, Int64) -> ArtworkCacheBudgetPlan?

    func callAsFunction(_ evictable: Int64, _ pinned: Int64) -> ArtworkCacheBudgetPlan? {
        plan(evictable, pinned)
    }
}

@MainActor
final class DulcetCoreArtworkFetcher: DulcetArtworkFetching, DulcetArtworkRemoteAccessControlling,
    DulcetArtworkGateProviding {
    private let client: AppleArtworkFetchClient
    private let cache: DulcetArtworkDiskCache
    let artworkFetchGate: DulcetArtworkFetchGate
    private lazy var pipeline = DulcetArtworkFetchPipeline(
        cache: cache,
        gate: artworkFetchGate,
        reconcileCacheBudget: { [weak self] serverID in
            self?.scheduleBudgetReconcile(serverID: serverID)
        },
        startRemoteFetch: { [client] request, artworkKey, completion in
            let coreRequest = AppleArtworkFetchRequest(
                providerInstanceId: request.reference.serverID,
                artworkKey: artworkKey,
                sizeBucketPixels: Int32(request.sizeBucket.rawValue),
                normalizedBaseUrl: request.normalizedServerURL,
                username: request.username,
                password: request.password,
                allowLocalHttp: request.allowLocalHTTP
            )
            let operation = client.startFetch(request: coreRequest) { outcome in
                let mapped: DulcetArtworkRemoteTransferOutcome
                if let foundationData = outcome.data {
                    let freshFor = outcome.freshForSeconds >= 0 ? TimeInterval(outcome.freshForSeconds) : nil
                    mapped = .loaded(foundationData as Data, freshForSeconds: freshFor)
                } else if outcome.error?.kind == "cancelled" {
                    mapped = .cancelled
                } else if outcome.error != nil {
                    mapped = .failed
                } else {
                    mapped = .unavailable
                }
                if Thread.isMainThread {
                    MainActor.assumeIsolated { completion(mapped) }
                } else {
                    Task { @MainActor in completion(mapped) }
                }
            }
            return { operation.cancel() }
        }
    )
    private let databaseName: String
    private var operations: [TrackedArtworkFetchOperation] = []
    private var protectedFetchCancellers: [String: [UUID: @MainActor () -> Void]] = [:]
    private var failedProtectedArtworkByServer: [String: Set<String>] = [:]
    private var attemptedLyricsByServer: [String: Set<String>] = [:]
    private var rejectedServers: Set<String> = []
    private var authorityGenerations: [String: UInt64] = [:]
    /// Counts durable offline covers saved per account. A trim protects with keys read before it
    /// started, and protecting deletes durable covers missing from the list, so a trim that sees
    /// this move starts again from a fresh read instead.
    private var durableArtworkWrites: [String: UInt64] = [:]
    /// Trims after covers arrive, one per server at a time: a burst of covers shares one.
    let budgetReconciles = DulcetCoalescedRuns<String>(settle: .milliseconds(250))

    func hasAttemptedLyricsSync(serverID: String, rawID: String) -> Bool {
        attemptedLyricsByServer[serverID]?.contains(rawID) == true
    }

    func markLyricsSyncAttempted(serverID: String, rawID: String) {
        attemptedLyricsByServer[serverID, default: []].insert(rawID)
    }

    func rejectServerIdentity(serverID: String) {
        guard rejectedServers.insert(serverID).inserted else { return }
        authorityGenerations[serverID, default: 0] &+= 1
        for operation in operations where operation.serverID == serverID && operation.isRemote { operation.retire() }
        operations.removeAll { !$0.isActive }
        protectedFetchCancellers.removeValue(forKey: serverID)?.values.forEach { $0() }
        pipeline.drop(serverID: serverID)
        failedProtectedArtworkByServer.removeValue(forKey: serverID)
        attemptedLyricsByServer.removeValue(forKey: serverID)
    }

    func acceptServerIdentity(serverID: String) {
        rejectedServers.remove(serverID)
    }
    /// A planner for one trim, its database reads made off the main thread
    /// (`DulcetCoreDownloadController.artworkCachePlanner`).
    var cacheBudgetPlanner: (@MainActor (String, DulcetArtworkCacheIntent) async -> DulcetArtworkCacheBudgetPlanning?)?

    private var accountTrims: [String: (id: UUID, task: Task<Void, Never>)] = [:]

    init(
        client: AppleArtworkFetchClient = AppleArtworkFetchClient(),
        cache: DulcetArtworkDiskCache = DulcetArtworkDiskCache(),
        databaseName: String = "dulcet.db",
        gate: DulcetArtworkFetchGate? = nil
    ) {
        self.databaseName = databaseName
        self.client = client
        self.cache = cache
        self.artworkFetchGate = gate ?? DulcetArtworkFetchGate()
    }

    func fetch(
        _ request: DulcetArtworkFetchRequest,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> any DulcetArtworkFetchOperation {
        let serverID = request.reference.serverID
        guard request.reference.artworkKey != nil else {
            completion(.unavailable)
            return DulcetFinishedArtworkFetch()
        }
        let generation = authorityGenerations[serverID, default: 0]
        let accountAccess = DulcetArtworkAccountAccess(databaseName: databaseName, serverID: serverID)
        let tracked = TrackedArtworkFetchOperation(
            serverID: serverID,
            isRemote: !request.cachedOnly,
            completion: completion
        )
        operations.removeAll { !$0.isActive }
        operations.append(tracked)
        let inner = pipeline.fetch(
            request,
            generation: generation,
            authorizeCacheWrite: { accountAccess.authorized },
            mayFetchRemote: { [weak self] in
                guard let self else { return false }
                return accountAccess.authorized
                    && !self.rejectedServers.contains(serverID)
                    && self.authorityGenerations[serverID, default: 0] == generation
            },
            completion: { [weak tracked] outcome in
                tracked?.deliver(outcome)
            }
        )
        tracked.attach(inner)
        return tracked
    }

    /// Coalesces post-insert budget trims across concurrent artwork loads on the same screen. The
    /// cover is shown without waiting for the trim.
    private func scheduleBudgetReconcile(serverID: String) {
        guard cacheBudgetPlanner != nil else { return }
        budgetReconciles.request(serverID) { [weak self] serverID in
            await self?.reconcileSharedCacheBudget(serverID: serverID)
        }
    }

    func reconcileSharedCacheBudget(serverID: String, intent: DulcetArtworkCacheIntent = .reconcile(reservationBytes: 0, budgetBytesOverride: nil)) async {
        // A clear, a reservation and an arriving cover can all request trims. Each owner set
        // is read after its predecessor has finished applying its set and trimming the files.
        let previous = accountTrims[serverID]?.task
        let id = UUID()
        let task = Task { @MainActor [weak self] in
            await previous?.value
            await self?.trimCache(serverID: serverID, intent: intent)
        }
        accountTrims[serverID] = (id, task)
        await task.value
        if accountTrims[serverID]?.id == id { accountTrims[serverID] = nil }
    }

    private func trimCache(serverID: String, intent: DulcetArtworkCacheIntent) async {
        guard let cacheBudgetPlanner else { return }
        while true {
            let durableWrites = durableArtworkWrites[serverID, default: 0]
            guard let plan = await cacheBudgetPlanner(serverID, intent) else { return }
            var usage = await cache.statistics(serverID: serverID)
            guard plan.isCurrent(), durableArtworkWrites[serverID, default: 0] == durableWrites else { continue }
            guard let initial = plan(Int64(usage.evictableByteCount), Int64(usage.protectedByteCount)) else { return }
            await cache.protectDownloadedArtwork(serverID: serverID, artworkKeys: initial.protectedArtworkKeys,
                streamedArtworkKeys: initial.streamedArtworkKeys)
            usage = await cache.statistics(serverID: serverID)
            guard plan.isCurrent(), durableArtworkWrites[serverID, default: 0] == durableWrites else { continue }
            guard let trim = plan(Int64(usage.evictableByteCount), Int64(usage.protectedByteCount)) else { return }
            await cache.trim(serverID: serverID, evictableByteTarget: trim.targetEvictableBytes)
            usage = await cache.statistics(serverID: serverID)
            guard plan.isCurrent() else { continue }
            guard let final = plan(Int64(usage.evictableByteCount), Int64(usage.protectedByteCount)) else { return }
            if !plan.finish(final) { return }
        }
    }

    /// Ensures a downloaded album's full-size cover (1024 px) is stored in the durable,
    /// backup-excluded offline artwork directory outside purgeable `Caches/`.
    func ensureProtectedArtwork(
        serverID: String,
        artworkKey: String,
        account: DulcetPlaybackAccount
    ) async {
        guard !Task.isCancelled,
              !rejectedServers.contains(serverID),
              !artworkKey.isEmpty,
              failedProtectedArtworkByServer[serverID]?.contains(artworkKey) != true else { return }
        let generation = authorityGenerations[serverID, default: 0]
        let accountAccess = DulcetArtworkAccountAccess(databaseName: databaseName, serverID: serverID)
        guard accountAccess.authorized else { return }
        if await cache.hasProtectedArtwork(serverID: serverID, artworkKey: artworkKey, sizeBucket: .pixels1024) {
            return
        }
        guard !Task.isCancelled, accountAccess.authorized,
              !rejectedServers.contains(serverID),
              authorityGenerations[serverID, default: 0] == generation else { return }
        let key = DulcetArtworkCacheKey(serverID: serverID, artworkKey: artworkKey, sizeBucket: .pixels1024)
        if let existing = await cache.saved(for: key), !existing.isStale,
           DulcetArtworkFetchPipeline.isDecodableImage(existing.data) {
            durableArtworkWrites[serverID, default: 0] &+= 1
            await cache.insertProtected(existing.data, for: key, isPhoto: existing.isPhoto, authorize: { accountAccess.authorized })
            return
        }
        guard !Task.isCancelled, accountAccess.authorized,
              !rejectedServers.contains(serverID),
              authorityGenerations[serverID, default: 0] == generation else { return }
        let request = DulcetArtworkFetchRequest(
            reference: DulcetArtworkReference(serverID: serverID, artworkKey: artworkKey),
            sizeBucket: .pixels1024,
            normalizedServerURL: account.normalizedServerURL,
            username: account.username,
            password: account.password,
            allowLocalHTTP: account.allowLocalHTTP
        )
        let token = UUID()
        let result: (data: Data?, isPhoto: Bool, cancelled: Bool) = await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let resumed = ProtectedContinuationBox(continuation: continuation)
                let operation = pipeline.fetchRemoteCoalesced(
                    request: request,
                    artworkKey: artworkKey,
                    generation: generation,
                    authorizeCacheWrite: { accountAccess.authorized },
                    mayFetchRemote: { [weak self] in
                        guard let self else { return false }
                        return accountAccess.authorized
                            && !self.rejectedServers.contains(serverID)
                            && self.authorityGenerations[serverID, default: 0] == generation
                    }
                ) { [weak self] outcome in
                    self?.protectedFetchCancellers[serverID]?.removeValue(forKey: token)
                    switch outcome {
                    case let .loaded(data, freshFor):
                        let isPhoto = freshFor.map { !DulcetArtworkDiskCache.isStandIn(freshFor: $0) } ?? true
                        resumed.finish((data, isPhoto, false))
                    case .cancelled, .loadedOtherSize:
                        resumed.finish((nil, true, true))
                    case .unavailable, .failed:
                        resumed.finish((nil, true, false))
                    }
                }
                if !resumed.done {
                    self.protectedFetchCancellers[serverID, default: [:]][token] = {
                        operation.cancel()
                        resumed.finish((nil, true, true))
                    }
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in
                self?.protectedFetchCancellers[serverID]?.removeValue(forKey: token)?()
            }
        }
        guard !Task.isCancelled,
              !result.cancelled,
              !rejectedServers.contains(serverID),
              authorityGenerations[serverID, default: 0] == generation,
              accountAccess.authorized else { return }
        guard let fetchedData = result.data,
              DulcetArtworkFetchPipeline.isDecodableImage(fetchedData) else {
            failedProtectedArtworkByServer[serverID, default: []].insert(artworkKey)
            return
        }
        durableArtworkWrites[serverID, default: 0] &+= 1
        await cache.insertProtected(fetchedData, for: key, isPhoto: result.isPhoto, authorize: { accountAccess.authorized })
    }
}

extension DulcetCoreArtworkFetcher: DulcetStoredArtworkReading {
    func storedArtworkReader(serverID: String) -> @Sendable (DulcetArtworkCacheKey) async -> Data? {
        let accountAccess = DulcetArtworkAccountAccess(databaseName: databaseName, serverID: serverID)
        let cache = cache
        return { key in
            guard accountAccess.authorized, let saved = await cache.saved(for: key), !saved.isStale else { return nil }
            return saved.data
        }
    }
}

extension DulcetCoreArtworkFetcher: DulcetArtworkKeeping {
    func keepMadeCover(_ data: Data, for reference: DulcetArtworkReference) {
        guard let artworkKey = reference.artworkKey else { return }
        let serverID = reference.serverID
        let accountAccess = DulcetArtworkAccountAccess(databaseName: databaseName, serverID: serverID)
        let key = DulcetArtworkCacheKey(serverID: serverID, artworkKey: artworkKey, sizeBucket: .pixels1024, isMade: true)
        let generation = authorityGenerations[serverID, default: 0]
        Task {
            guard authorityGenerations[serverID, default: 0] == generation else { return }
            await cache.insert(data, for: key, authorize: { accountAccess.authorized })
            scheduleBudgetReconcile(serverID: serverID)
        }
    }
}

extension DulcetCoreArtworkFetcher: DulcetArtworkCacheRemoving {
    func removeRetiredArtwork(serverID: String) async -> Bool {
        await cache.remove(serverID: serverID)
    }

    func removeCachedArtwork(serverID: String) {
        authorityGenerations[serverID, default: 0] &+= 1
        for operation in operations where operation.serverID == serverID { operation.retire() }
        operations.removeAll { $0.serverID == serverID || !$0.isActive }
        protectedFetchCancellers.removeValue(forKey: serverID)?.values.forEach { $0() }
        pipeline.drop(serverID: serverID)
        failedProtectedArtworkByServer.removeValue(forKey: serverID)
        attemptedLyricsByServer.removeValue(forKey: serverID)
        cache.scheduleRemoval(serverID: serverID)
    }
}

@MainActor
private final class DulcetFinishedArtworkFetch: DulcetArtworkFetchOperation {
    func cancel() {}
}

@MainActor
private final class ProtectedContinuationBox {
    private var continuation: CheckedContinuation<(data: Data?, isPhoto: Bool, cancelled: Bool), Never>?
    var done: Bool { continuation == nil }
    init(continuation: CheckedContinuation<(data: Data?, isPhoto: Bool, cancelled: Bool), Never>) {
        self.continuation = continuation
    }
    func finish(_ value: (data: Data?, isPhoto: Bool, cancelled: Bool)) {
        continuation?.resume(returning: value)
        continuation = nil
    }
}

@MainActor
private final class TrackedArtworkFetchOperation: DulcetArtworkFetchOperation {
    let serverID: String
    let isRemote: Bool
    private var completion: (@MainActor (DulcetArtworkFetchOutcome) -> Void)?
    private var inner: (any DulcetArtworkFetchOperation)?
    private var cancelled = false

    var isActive: Bool { completion != nil }

    init(
        serverID: String,
        isRemote: Bool,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) {
        self.serverID = serverID
        self.isRemote = isRemote
        self.completion = completion
    }

    func attach(_ operation: any DulcetArtworkFetchOperation) {
        if cancelled {
            operation.cancel()
        } else if completion != nil {
            inner = operation
        }
    }

    func deliver(_ outcome: DulcetArtworkFetchOutcome) {
        guard !cancelled, let completion else { return }
        self.completion = nil
        inner = nil
        completion(outcome)
    }

    /// Ended by the account going away, not by whoever asked: they are told.
    func retire() {
        let completion = completion
        cancel()
        completion?(.cancelled)
    }

    func cancel() {
        guard !cancelled else { return }
        cancelled = true
        completion = nil
        let operation = inner
        inner = nil
        operation?.cancel()
    }
}
