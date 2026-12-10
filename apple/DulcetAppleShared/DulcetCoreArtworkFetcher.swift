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
final class DulcetCoreArtworkFetcher: DulcetArtworkFetching, DulcetArtworkRemoteAccessControlling {
    private let client: AppleArtworkFetchClient
    private let cache: DulcetArtworkDiskCache
    private let databaseName: String
    private var operations: [DulcetCoreArtworkFetchOperation] = []
    private var protectedFetchOperations: [String: [UUID: any AppleArtworkFetchOperation]] = [:]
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
        protectedFetchOperations.removeValue(forKey: serverID)?.values.forEach { $0.cancel() }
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
        databaseName: String = "dulcet.db"
    ) {
        self.databaseName = databaseName
        self.client = client
        self.cache = cache
    }

    func fetch(
        _ request: DulcetArtworkFetchRequest,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> any DulcetArtworkFetchOperation {
        let serverID = request.reference.serverID
        guard let artworkKey = request.reference.artworkKey else {
            completion(.unavailable)
            return DulcetFinishedArtworkFetch()
        }
        let generation = authorityGenerations[serverID, default: 0]
        let accountAccess = DulcetArtworkAccountAccess(databaseName: databaseName, serverID: serverID)
        let operation = DulcetCoreArtworkFetchOperation(
            artworkKey: artworkKey,
            authorizeCacheWrite: { accountAccess.authorized },
            mayFetchRemote: { [weak self] in
                guard let self else { return false }
                return accountAccess.authorized && !rejectedServers.contains(serverID) && authorityGenerations[serverID, default: 0] == generation
            },
            client: client,
            cache: cache,
            request: request,
            reconcileCacheBudget: { [weak self] in
                self?.scheduleBudgetReconcile(serverID: request.reference.serverID)
            },
            completion: completion
        )
        operations.removeAll { !$0.isActive }
        operations.append(operation)
        operation.start()
        return operation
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
           DulcetCoreArtworkFetchOperation.isDecodableImage(existing.data) {
            durableArtworkWrites[serverID, default: 0] &+= 1
            await cache.insertProtected(existing.data, for: key, isPhoto: existing.isPhoto, authorize: { accountAccess.authorized })
            return
        }
        guard !Task.isCancelled, accountAccess.authorized,
              !rejectedServers.contains(serverID),
              authorityGenerations[serverID, default: 0] == generation else { return }
        let coreRequest = AppleArtworkFetchRequest(
            providerInstanceId: serverID,
            artworkKey: artworkKey,
            sizeBucketPixels: Int32(DulcetArtworkSizeBucket.pixels1024.rawValue),
            normalizedBaseUrl: account.normalizedServerURL,
            username: account.username,
            password: account.password,
            allowLocalHttp: account.allowLocalHTTP
        )
        let token = UUID()
        let result: (data: Data?, isPhoto: Bool, cancelled: Bool) = await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let operation = client.startFetch(request: coreRequest) { [weak self] outcome in
                    Task { @MainActor [weak self] in
                        self?.protectedFetchOperations[serverID]?.removeValue(forKey: token)
                        continuation.resume(returning: (
                            outcome.data.map { $0 as Data },
                            outcome.freshForSeconds < 0
                                || !DulcetArtworkDiskCache.isStandIn(freshFor: TimeInterval(outcome.freshForSeconds)),
                            outcome.error?.kind == "cancelled"
                        ))
                    }
                }
                self.protectedFetchOperations[serverID, default: [:]][token] = operation
            }
        } onCancel: {
            Task { @MainActor [weak self] in
                self?.protectedFetchOperations[serverID]?.removeValue(forKey: token)?.cancel()
            }
        }
        guard !Task.isCancelled,
              !result.cancelled,
              !rejectedServers.contains(serverID),
              authorityGenerations[serverID, default: 0] == generation,
              accountAccess.authorized else { return }
        guard let fetchedData = result.data,
              DulcetCoreArtworkFetchOperation.isDecodableImage(fetchedData) else {
            failedProtectedArtworkByServer[serverID, default: []].insert(artworkKey)
            return
        }
        durableArtworkWrites[serverID, default: 0] &+= 1
        await cache.insertProtected(fetchedData, for: key, isPhoto: result.isPhoto, authorize: { accountAccess.authorized })
    }
}

extension DulcetCoreArtworkFetcher: DulcetArtworkKeeping {
    func keepMadeCover(_ data: Data, for reference: DulcetArtworkReference) {
        guard let artworkKey = reference.artworkKey else { return }
        let serverID = reference.serverID
        let accountAccess = DulcetArtworkAccountAccess(databaseName: databaseName, serverID: serverID)
        let key = DulcetArtworkCacheKey(serverID: serverID, artworkKey: artworkKey, sizeBucket: .pixels1024, isMade: true)
        Task {
            await cache.insert(data, for: key, authorize: { accountAccess.authorized })
            scheduleBudgetReconcile(serverID: serverID)
        }
    }
}

extension DulcetCoreArtworkFetcher: DulcetArtworkCacheRemoving {
    func removeCachedArtwork(serverID: String) async {
        for operation in operations where operation.serverID == serverID { operation.retire() }
        operations.removeAll { $0.serverID == serverID || !$0.isActive }
        protectedFetchOperations.removeValue(forKey: serverID)?.values.forEach { $0.cancel() }
        failedProtectedArtworkByServer.removeValue(forKey: serverID)
        attemptedLyricsByServer.removeValue(forKey: serverID)
        await cache.remove(serverID: serverID)
    }
}

@MainActor
private final class DulcetFinishedArtworkFetch: DulcetArtworkFetchOperation {
    func cancel() {}
}

@MainActor
private final class DulcetCoreArtworkFetchOperation: DulcetArtworkFetchOperation {
    private let artworkKey: String
    private let client: AppleArtworkFetchClient
    private let cache: DulcetArtworkDiskCache
    private let request: DulcetArtworkFetchRequest
    private let authorizeCacheWrite: @Sendable () -> Bool
    private let mayFetchRemote: @MainActor () -> Bool
    private let reconcileCacheBudget: @MainActor () -> Void
    private var completion: (@MainActor (DulcetArtworkFetchOutcome) -> Void)?
    private var task: Task<Void, Never>?
    private var coreOperation: (any AppleArtworkFetchOperation)?
    private var cancelled = false
    var isActive: Bool { completion != nil }
    var serverID: String { request.reference.serverID }
    var isRemote: Bool { !request.cachedOnly }

    init(
        artworkKey: String,
        authorizeCacheWrite: @escaping @Sendable () -> Bool,
        mayFetchRemote: @escaping @MainActor () -> Bool,
        client: AppleArtworkFetchClient,
        cache: DulcetArtworkDiskCache,
        request: DulcetArtworkFetchRequest,
        reconcileCacheBudget: @escaping @MainActor () -> Void,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) {
        self.authorizeCacheWrite = authorizeCacheWrite
        self.mayFetchRemote = mayFetchRemote
        self.client = client
        self.cache = cache
        self.artworkKey = artworkKey
        self.request = request
        self.reconcileCacheBudget = reconcileCacheBudget
        self.completion = completion
    }

    func start() {
        let key = cacheKey
        task = Task { [weak self] in
            guard let self else { return }
            guard !Task.isCancelled, !cancelled else { return }
            var fallback: DulcetArtworkFetchOutcome?
            if request.purpose == .recheck {
                guard !request.cachedOnly, mayFetchRemote() else { deliver(.unavailable); return }
                startNetworkRequest(key: key, fallback: nil)
                return
            }
            if request.purpose == .photo {
                await startPhoto(key: key)
                return
            }
            if !request.excludedSizeBuckets.contains(key.sizeBucket), let cached = await cache.saved(for: key) {
                guard !Task.isCancelled, !cancelled else { return }
                if Self.isDecodableImage(cached.data) {
                    // A stand-in past the server's short lifetime is asked for again; until an answer
                    // replaces it (or when none can be had) it is still the picture to show.
                    guard cached.isStale, !request.cachedOnly, mayFetchRemote() else {
                        deliver(.loaded(cached.data))
                        return
                    }
                    fallback = .loaded(cached.data)
                } else {
                    await cache.remove(key)
                }
            }
            if fallback == nil, let alternate = await cache.alternate(for: key, excluding: request.excludedSizeBuckets),
               Self.isDecodableImage(alternate.saved.data) {
                fallback = .loadedFromOtherSize(alternate.saved.data, alternate.bucket)
                if alternate.bucket.rawValue > key.sizeBucket.rawValue, !alternate.saved.isStale {
                    deliver(fallback ?? .unavailable)
                    return
                }
            }
            guard !Task.isCancelled, !cancelled else { return }
            guard !request.cachedOnly, mayFetchRemote() else { deliver(fallback ?? .unavailable); return }
            startNetworkRequest(key: key, fallback: fallback)
        }
    }

    private func startPhoto(key: DulcetArtworkCacheKey) async {
        let saved = await cache.saved(for: key)
        guard !Task.isCancelled, !cancelled else { return }
        if let saved, saved.isPhoto == true, !saved.isStale || request.cachedOnly { deliver(.loaded(saved.data)); return }
        var fallback = saved.flatMap { $0.isPhoto == true ? DulcetArtworkFetchOutcome.loaded($0.data) : nil }
        if fallback == nil, let alternate = await cache.alternate(for: key), alternate.saved.isPhoto == true {
            fallback = .loadedFromOtherSize(alternate.saved.data, alternate.bucket)
        }
        guard !Task.isCancelled, !cancelled else { return }
        guard !request.cachedOnly, mayFetchRemote() else { deliver(fallback ?? .unavailable); return }
        startNetworkRequest(key: key, fallback: fallback)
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
        task?.cancel()
        task = nil
        coreOperation?.cancel()
        coreOperation = nil
        completion = nil
    }

    private func startNetworkRequest(key: DulcetArtworkCacheKey, fallback: DulcetArtworkFetchOutcome?) {
        let coreRequest = AppleArtworkFetchRequest(
            providerInstanceId: request.reference.serverID,
            artworkKey: artworkKey,
            sizeBucketPixels: Int32(request.sizeBucket.rawValue),
            normalizedBaseUrl: request.normalizedServerURL,
            username: request.username,
            password: request.password,
            allowLocalHttp: request.allowLocalHTTP
        )
        coreOperation = client.startFetch(request: coreRequest) { [weak self] outcome in
            guard let self, !cancelled else { return }
            guard mayFetchRemote() else { deliver(.cancelled); return }
            coreOperation = nil
            if let foundationData = outcome.data {
                let data = foundationData as Data
                guard Self.isDecodableImage(data) else {
                    deliver(fallback ?? .unavailable)
                    return
                }
                let freshFor = outcome.freshForSeconds >= 0 ? TimeInterval(outcome.freshForSeconds) : nil
                task = Task { [weak self] in
                    guard let self, !Task.isCancelled, !cancelled else { return }
                    guard mayFetchRemote() else { deliver(.cancelled); return }
                    let picture = await cache.insert(data, for: key, freshFor: freshFor, authorize: authorizeCacheWrite)
                    reconcileCacheBudget()
                    guard !Task.isCancelled, !cancelled else { return }
                    guard mayFetchRemote() else { deliver(.cancelled); return }
                    let isStandIn = request.purpose == .photo && freshFor.map(DulcetArtworkDiskCache.isStandIn) == true
                    deliver(isStandIn ? .unavailable : .loaded(picture))
                }
                return
            }
            if outcome.error?.kind == "cancelled" {
                deliver(.cancelled)
            } else if let fallback {
                deliver(fallback)
            } else if outcome.error != nil {
                deliver(.failed)
            } else {
                deliver(.unavailable)
            }
        }
    }

    private var cacheKey: DulcetArtworkCacheKey {
        DulcetArtworkCacheKey(
            serverID: request.reference.serverID,
            artworkKey: artworkKey,
            sizeBucket: request.sizeBucket,
            isMade: request.purpose == .made
        )
    }

    fileprivate static func isDecodableImage(_ data: Data) -> Bool {
        CGImageSourceCreateWithData(data as CFData, nil) != nil
    }

    private func deliver(_ outcome: DulcetArtworkFetchOutcome) {
        guard !cancelled, let completion else { return }
        self.completion = nil
        task = nil
        coreOperation = nil
        completion(outcome)
    }
}
