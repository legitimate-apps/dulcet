#if os(macOS) || os(iOS)
#if DEBUG
import CryptoKit
#endif
import DulcetCore
import DulcetKit
import Foundation
#if os(iOS)
import UIKit
#endif

/// The core's artwork trim inputs, handed from its completion -- which runs on the main thread --
/// to the main-actor caller awaiting it. Immutable, and only ever read on the main thread.
private struct MainThreadArtworkInputs: @unchecked Sendable {
    let value: ArtworkCacheInputs?
}

/// The same for the download states of many songs.
private struct MainThreadStatuses: @unchecked Sendable {
    let value: [AppleDownloadStatusOutcomeDto]?
}

struct DulcetDownloadedAssetTarget: Sendable, Hashable {
    let rawID: String
    let artist: String?
    let title: String?
    let artworkKey: String?
    let trackArtworkKey: String?
}

@MainActor
final class DulcetCoreDownloadController: NSObject, DulcetDownloadControlling, DulcetOfflineLibraryControlling,
    DulcetPlaylistDownloading {
    private var playbackCopies: [UUID: DulcetPlaybackCacheWrite] = [:]
    private var cacheWrites: [UUID: CacheWrite] = [:]
    private var cacheWriteTails: [UUID: Task<Void, Never>] = [:]
    private struct FramingVerification {
        let session: URLSession
        let downloadIdentifier: String
        let wifiOnly: Bool
    }
    private struct PendingFramingDownload {
        let task: URLSessionDownloadTask
        let authorizedGeneration: Int?
        let authority: DeliveryAuthority?
    }
    private var framingVerificationSessions: [UUID: FramingVerification] = [:]
    private var pendingFramingDownloads: [PendingFramingDownload] = []
    private var protectedPlayback: [UUID: String] = [:]
    @MainActor
    private final class FramingDownloadDelegate: NSObject, URLSessionTaskDelegate {
        private weak var owner: DulcetCoreDownloadController?
        private var redirects = 0
        private let routeBaseURL: String?
        private let routeGeneration: Int64
        init(owner: DulcetCoreDownloadController, routeBaseURL: String?, routeGeneration: Int64) {
            self.owner = owner
            self.routeBaseURL = routeBaseURL
            self.routeGeneration = routeGeneration
        }
        nonisolated func urlSession(_ session: URLSession, task: URLSessionTask,
            willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
            completionHandler: @escaping (URLRequest?) -> Void) {
            let completion = DulcetUncheckedSendable(completionHandler)
            MainActor.assumeIsolated {
                guard let client = owner?.client, let source = response.url, let target = request.url else {
                    task.cancel(); completion.value(nil); return
                }
                if routeBaseURL == nil && !client.allowsRestoredRequest(url: source.absoluteString) {
                    task.cancel(); completion.value(nil); return
                }
                let decision = if let routeBaseURL {
                    client.evaluateScopedRedirect(routeBaseUrl: routeBaseURL, routeGeneration: routeGeneration,
                        sourceUrl: source.absoluteString, proposedUrl: target.absoluteString,
                        redirectsAlreadyFollowed: Int32(redirects))
                } else {
                    client.evaluateRestoredRedirect(sourceUrl: source.absoluteString,
                        proposedUrl: target.absoluteString, redirectsAlreadyFollowed: Int32(redirects))
                }
                redirects += 1
                switch decision.kind {
                case "preserve": completion.value(request.keepingAuthorization(of: task.originalRequest))
                case "strip":
                    guard let sanitized = request.removingDownloadQueryItems(named: Set(decision.queryItemNamesToStrip)) else {
                        task.cancel(); completion.value(nil); return
                    }
                    completion.value(sanitized.keepingAuthorization(of: task.originalRequest))
                default: task.cancel(); completion.value(nil)
                }
            }
        }
    }
    private struct CacheWrite {
        let identifier: String
        let totalLength: Int64
        let container: DulcetAudioContainer
    }
    var reconcileArtworkCache: (@MainActor (String, DulcetArtworkCacheIntent) async -> Void)?
    var fetchDownloadedCover: (@MainActor (DulcetPlaybackAccount, String) async -> Void)?
    var syncDownloadedAssets: (@MainActor (DulcetPlaybackAccount, [DulcetDownloadedAssetTarget]) async -> Void)?
    private let databaseName: String
    private let downloadRootURL: URL
    private let sessionConfiguration: URLSessionConfiguration
    private let diskBudgetBytes: Int64
    private let unknownLengthReservationBytes: Int64
    private var freeSpace: (value: DulcetDownloadFreeSpace, readAt: ContinuousClock.Instant)?
    private var freeSpaceRead: Task<Void, Never>?
    private enum Hold {
        /// This device is full: every download waits.
        case deviceFull
        /// What loads by itself has reached the account's own limit; the rest is there to be asked for.
        case accountLimit
    }
    private var hold: Hold? {
        didSet { if hold != oldValue { notifyDownloadStateChanged() } }
    }
    private var startsSinceHold = 0
    private let defaults: UserDefaults
    private static let automaticDownloadsOnCellularKey = "dulcet.offline.automaticDownloadsOnCellular"
    private static let framingCutOffCountsKey = "dulcet.offline.framingCutOffCounts"
    private var choseCellular = false
    private(set) var automaticDownloadsOnCellular: Bool
    private(set) var networkExpensiveOrConstrained: Bool
    private var account: DulcetPlaybackAccount?
    private var client: AppleDownloadClient?
    private var statusHandler:
        (@MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void)?
    private var identityChangedHandler: (@MainActor () -> Void)?
    private var authenticationFailureHandler: (@MainActor () -> Void)?
    var refreshDownloadNetworkPath: (@MainActor () -> Void)?
    private var waitingAlbumIDs: Set<DulcetProviderItemID> = []
    private var waitingAlbumRefresh: Task<Void, Never>?
    private var stateRefreshHandler: (@MainActor () -> Void)?
    private var missingFilesHandler: (@MainActor (Int) -> Void)?
    private var downloadStoppedNoticeHandler: (@MainActor () -> Void)?
    private var missingFileRawIDs: Set<String> = []
    private var pendingMissingNoticeRawIDs: Set<String> = []
    private var stoppedNoticeRawIDs: Set<String> = []
    private var assetsSyncTask: Task<Void, Never>?
    private var assetsSyncPending = false
    private var needsInitialAssetSync = true
    private var mediaBindingWillChangeHandler: (@MainActor (DulcetPlaybackAccount) -> Void)?
    private var mediaBindingWillBeReplacedHandler: (@MainActor () -> Void)?
    private var pendingTracks: [(track: DulcetTrack, downloadNow: Bool)] = []
    private var pendingRemovals: Set<DulcetProviderItemID> = []
    private var networkReachable = true
    private var scheduleAfterPreparation = false
    // Tests can retain a completed core prepare while a secured delivery wins the race.
    var preparedDownloadDelivery: (@MainActor (@escaping @MainActor () -> Void) -> Void)?
    var completedDownloadDelivery: (@MainActor (@escaping @MainActor () -> Void) -> Void)?
    var remoteTaskEnumerationDelivery: (@MainActor (@escaping @MainActor () -> Void) -> Void)?
    var securedDownloadValidationDelivery: (@MainActor (String, @escaping @MainActor () -> Void) -> Void)?
    // Like pending tracks, a preference belongs to the configured URL/user binding. Repeated
    // same-binding reconciliation must not discard the listener's latest choice.
    private var pendingAutomaticDownloadsEnabled: Bool?
    private var completedTaskIdentifiers: Set<Int> = []
    // Only tasks started here after accepted identity carry this process-local proof.
    private var authorizedTaskGenerations: [Int: Int] = [:]
    private var resumedTaskIdentifiers: Set<Int> = []
    private var needsWholeDownload = Set<String>()
    /// Transfers the system ended before the rows were read, as it reports at the next start after the app was swiped away.
    private struct TransferEnd {
        let task: URLSessionTask
        let error: Error?
        let allowsResume: Bool?
        let base: String?
        let generation: Int64?
        let attempt: Int64?
        var receiptSaved = false

        var serverUnavailable: Bool {
            let response = task.response as? HTTPURLResponse
            if let status = response?.statusCode, status >= 300 {
                return status < 400 || status >= 500 || status == 429 || status == 408
            }
            guard let error = error as? URLError else { return response == nil && error == nil }
            switch error.code {
            case .backgroundSessionRequiresSharedContainer, .backgroundSessionInUseByAnotherProcess,
                 .backgroundSessionWasDisconnected, .timedOut, .cannotFindHost, .cannotConnectToHost,
                 .dnsLookupFailed, .notConnectedToInternet, .secureConnectionFailed,
                 .serverCertificateHasBadDate, .serverCertificateUntrusted, .serverCertificateHasUnknownRoot,
                 .serverCertificateNotYetValid, .cannotParseResponse, .badServerResponse, .httpTooManyRedirects:
                return true
            case .networkConnectionLost, .cancelled:
                return response == nil && task.countOfBytesReceived <= 0
            default: return false
            }
        }
    }
    private var earlyEnds: [TransferEnd] = []
    private var routeReports: [String: Int] = [:]
    private var waitingForReport: Set<String> = []
    private var removedTaskIdentifiers: Set<Int> = []
    // Includes restored tasks before any membership change can schedule cancellation.
    private var knownTasks: [Int: URLSessionTask] = [:]
    private var redirectsByTaskIdentifier: [Int: Int] = [:]
    private var routeBasesByTaskIdentifier: [Int: String] = [:]
    private var routeGenerationsByTaskIdentifier: [Int: Int64] = [:]
    private var routeAttemptsByTaskIdentifier: [Int: Int64] = [:]
    private var allowsResumeByTaskIdentifier: [Int: Bool] = [:]
    /// The device's download-quality setting (spec §14.5). Changes apply to transfers that start
    /// afterwards; finished and in-flight downloads keep their own quality.
    var downloadQuality: DulcetCoreDownloadQuality? {
        didSet {
            oldValue?.onQualityChange = nil
            downloadQuality?.onQualityChange = { [weak self] quality in
                self?.client?.setDownloadQuality(qualityWireName: quality.rawValue)
            }
            if let quality = downloadQuality?.quality {
                client?.setDownloadQuality(qualityWireName: quality.rawValue)
            }
        }
    }
    private struct DeliveryAuthority {
        let downloadIdentifier: String
        let token: UUID
        let routeBaseURL: String
        let routeGeneration: Int64
    }
    private var deliveryAuthorities: [Int: DeliveryAuthority] = [:]
    private var latestDeliveryTokens: [String: UUID] = [:]
    private var pendingRouteStarts: [String: (prepared: ApplePreparedDownloadDto, itemID: DulcetProviderItemID,
        request: URLRequest, generation: Int)] = [:]
    private var queuePrepareOperation: (any AppleDownloadOperation)?
    private var retryTask: Task<Void, Never>?
    private var serverCheck: URLSessionTask?
    private static let serverCheckPrefix = "\nserver-check:"
    private var restoredServerCheck: URLSessionTask?
    private var retryNotBeforeWallClock: Int64?
    private var backgroundEventsContinuation: CheckedContinuation<Void, Never>?
    private var backgroundEventsFinishedBeforeWait = false
    private var backgroundEventsDidFinish = false
    private var backgroundEventsWaitTask: Task<Void, Never>?
    private var pendingFramingValidations = 0
    private static let backgroundFramingWaitLimit: Duration = .seconds(20)
    private var changedFramingCounts = false
    private var framingCutOffCounts: [String: Int] = [:] { didSet { changedFramingCounts = true } }
    #if os(iOS)
    nonisolated(unsafe) private var appLifecycleObservers: [any NSObjectProtocol] = []
    #endif

    private var hasPendingBackgroundWork: Bool {
        (!reconciled && (client != nil || !waitingDeliveries.isEmpty)) ||
            !earlyEnds.isEmpty || hasActiveFramingVerifications || restoredServerCheck != nil ||
            awaitingInitialMembership || validatingRemoteAccess || !validatingDeliveries.isEmpty ||
            queuePrepareOperation != nil || freeSpaceRead != nil || !waitingForReport.isEmpty
    }

    private var hasActiveFramingVerifications: Bool {
        pendingFramingValidations > 0 || !framingVerificationSessions.isEmpty
            || (!pendingFramingDownloads.isEmpty && (validatingRemoteAccess || awaitingInitialMembership || !reconciled))
    }

    private var isAppActive: Bool {
        #if os(iOS)
        UIApplication.shared.applicationState == .active
        #else
        true
        #endif
    }
    private var reconciliationGeneration = 0 {
        didSet {
            cancelMixes()
            cancelDownloadedAssetsSync()
            cancelRemoteValidation()
            waitingDeliveries = []
            awaitingInitialMembership = false
            routeReports = [:]
            waitingForReport = []
            storedFilesVerification?.cancel()
            storedFilesVerification = nil
            storedFilesRead?.cancel()
            storedFilesRead = nil
            storedFilesVerifiedAt = nil
            myLibraryPlan?.cancel()
            myLibraryPlan = nil
            myLibraryPlanAgain = false
            automaticDownloadDetails = nil
        }
    }
    // My Library's reconcile, decided off the main thread (requestMyLibraryReconcile).
    private var awaitingInitialMembership = false
    private var myLibraryPlan: (any AppleDownloadOperation)?
    private var myLibraryPlanAgain = false
    private var automaticDownloadDetails: AppleOfflineLibraryHydrationDto?
    /// Counts for the coalescing seam: plans started, and reconciles run on the main thread.
    private(set) var myLibraryPlansStarted = 0
    private(set) var myLibraryReconcilesRun = 0
    /// Artwork trims' database reads started off the main thread, and plans that read on it.
    private(set) var artworkInputReadsStarted = 0
    private(set) var artworkMainThreadPlansRun = 0
    /// Called on the main thread when what the reader's detail warm-up should read has changed.
    var automaticDownloadDetailsChanged: (@MainActor () -> Void)?
    private var reconciled = false
    private var reconciledWithEnrolledConnections = false
    /// Starts waiting for this device's media to be read after a launch or an account change.
    private var localMediaWaiters: [@MainActor () -> Void] = []
    private var automaticDownloadContactPermitted = false
    private var remoteEligible = false
    private var identityRejected = false
    /// The server turned the sign-in down. Asking again in the background would only lock the account.
    private var signInRefused = false
    private var identityValidationOperation: (any AppleDownloadOperation)?
    private var identityValidationID: UUID?
    private var identityValidationWaiters: [@MainActor (Bool) -> Void] = []
    private var validatingRemoteAccess = false
    private var waitingDeliveries: Set<String> = []
    private var validatingDeliveries: Set<String> = []
    private var deferredPreparations: [(outcome: AppleDownloadPreparationOutcomeDto,
        itemID: DulcetProviderItemID?, generation: Int)] = []
    private var cacheBudgetRevision = 0

    private var credentialGeneration: Int64 {
        account?.credentialGeneration ?? 0
    }

    private lazy var session: URLSession = {
        sessionConfiguration.requestCachePolicy = .reloadIgnoringLocalCacheData
        sessionConfiguration.urlCache = nil
        sessionConfiguration.httpCookieStorage = nil
        sessionConfiguration.urlCredentialStorage = nil
        return URLSession(
            configuration: sessionConfiguration,
            delegate: self,
            delegateQueue: .main
        )
    }()

    let downloadsEnabled: Bool
    private(set) var canDownload = true

    func rememberDownloadAccess(_ allowed: Bool) {
        client?.rememberDownloadAccess(allowed: allowed)
        if let account { downloadAccessChanged(allowed, for: account.providerInstanceID) }
    }

    func downloadAccessChanged(_ allowed: Bool, for id: String) {
        guard account?.providerInstanceID == id, allowed != canDownload else { return }
        canDownload = allowed
        if allowed {
            needsInitialAssetSync = true
            requestMyLibraryReconcile()
            wakeDownloads()
        } else {
            cancelMixes()
            cancelDownloadedAssetsSync()
            cancelRetry()
            if remoteEligible { validatingRemoteAccess = false }
            remoteEligible = false
            for task in knownTasks.values where task.state == .running { task.suspend() }
        }
        notifyDownloadStateChanged()
    }

    static var productionBackgroundSessionIdentifier: String {
        let bundleIdentifier = Bundle.main.bundleIdentifier ?? "com.legitimateapps.dulcet"
        #if DEBUG
        if let namespace = DulcetDownloadHandoffProbe.namespace {
            return "\(bundleIdentifier).downloads.background.debug-handoff-\(namespace)"
        }
        #endif
        return "\(bundleIdentifier).downloads.background"
    }

    /// The database every production component of this app opens; one name, so the reader sees
    /// the rows the downloads write.
    static var productionDatabaseName: String {
        #if DEBUG
        if let namespace = DulcetDownloadHandoffProbe.namespace {
            return "dulcet-handoff-\(namespace).db"
        }
        #endif
        return "dulcet.db"
    }

    init(
        databaseName: String,
        downloadRootURL: URL,
        sessionConfiguration: URLSessionConfiguration,
        downloadsEnabled: Bool = true,
        diskBudgetBytes: Int64 = 10 * 1_024 * 1_024 * 1_024,
        unknownLengthReservationBytes: Int64 = 512 * 1_024 * 1_024,
        defaults: UserDefaults = .standard
    ) {
        precondition(downloadRootURL.isFileURL)
        self.databaseName = databaseName
        self.downloadRootURL = downloadRootURL
        self.sessionConfiguration = sessionConfiguration
        self.downloadsEnabled = downloadsEnabled
        #if DEBUG
        let forcedLimit = defaults.integer(forKey: "dulcet-debug-disk-budget-mb")
        self.diskBudgetBytes = forcedLimit > 0 ? Int64(forcedLimit) * 1_048_576 : diskBudgetBytes
        #else
        self.diskBudgetBytes = diskBudgetBytes
        #endif
        self.unknownLengthReservationBytes = unknownLengthReservationBytes
        self.defaults = defaults
        self.automaticDownloadsOnCellular = defaults.bool(forKey: Self.automaticDownloadsOnCellularKey)
        self.framingCutOffCounts = defaults.dictionary(forKey: Self.framingCutOffCountsKey) as? [String: Int] ?? [:]
        #if DEBUG
        self.networkExpensiveOrConstrained = ProcessInfo.processInfo.arguments.contains("-dulcet-debug-force-cellular-network")
        #else
        self.networkExpensiveOrConstrained = false
        #endif
        super.init()
        excludeDownloadRootFromBackup()
        #if os(iOS)
        appLifecycleObservers.append(
            NotificationCenter.default.addObserver(
                forName: UIApplication.didBecomeActiveNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated {
                    guard let self else { return }
                    self.retryStoppedAtLaunch()
                    self.clearFramingCutOffWaits()
                    if let boundary = self.retryNotBeforeWallClock, boundary <= Date().downloadWallClockMilliseconds {
                        self.wakeDownloads()
                    }
                }
            }
        )
        appLifecycleObservers.append(
            NotificationCenter.default.addObserver(
                forName: UIApplication.didEnterBackgroundNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated {
                    self?.pauseFramingVerificationsForBackground()
                    self?.leaveBackgroundWake()
                }
            }
        )
        #endif
    }

    #if os(iOS)
    deinit {
        for observer in appLifecycleObservers { NotificationCenter.default.removeObserver(observer) }
    }
    #endif

    var allowAutomaticDownloadsOnCurrentNetwork: Bool {
        automaticDownloadsOnCellular || !networkExpensiveOrConstrained
    }

    private var canStageWiFiOnlyTasks: Bool {
        #if DEBUG
        let arguments = ProcessInfo.processInfo.arguments
        if arguments.contains("-dulcet-debug-force-cellular-network") {
            #if targetEnvironment(simulator)
            // A loopback proof can stage real OS tasks while the app classifies the path as restricted.
            return sessionConfiguration.identifier != nil &&
                arguments.contains("-dulcet-debug-stage-forced-cellular-downloads")
            #else
            return false
            #endif
        }
        #endif
        // Background URLSession waits for a permitted network while the app is suspended.
        return sessionConfiguration.identifier != nil
    }

    private var hasWiFiStagingCapacity: Bool {
        guard canStageWiFiOnlyTasks else { return false }
        // Bound the work delegated to the OS while the path is restricted.
        return knownTasks.values.lazy.filter { [self] task in
            task.state != .completed && !removedTaskIdentifiers.contains(task.taskIdentifier) &&
                !completedTaskIdentifiers.contains(task.taskIdentifier) &&
                task.originalRequest?.allowsCellularAccess == false
        }.prefix(50).count < 50
    }

    func setNetworkExpensiveOrConstrained(_ constrained: Bool) {
        networkPathChanged(reachable: true, restricted: constrained)
    }

    func networkPathChanged(reachable: Bool, restricted: Bool, topologyChanged: Bool = false) {
        #if DEBUG
        let effective = ProcessInfo.processInfo.arguments.contains("-dulcet-debug-force-cellular-network") ? true : restricted
        #else
        let effective = restricted
        #endif
        let wasReachable = networkReachable
        let wasRestricted = networkExpensiveOrConstrained
        let wasAllowed = allowAutomaticDownloadsOnCurrentNetwork
        networkReachable = reachable
        // Unsatisfied paths have no usable cost classification. Retain the last satisfied cost.
        if reachable { networkExpensiveOrConstrained = effective }
        let isAllowed = allowAutomaticDownloadsOnCurrentNetwork
        if wasAllowed && !isAllowed { cancelDownloadedAssetsSync() }
        let pathChanged = topologyChanged || reachable != wasReachable || (reachable && wasRestricted != effective)
        if reachable && pathChanged { client?.tryNow() }
        if pathChanged { needsInitialAssetSync = true; cancelMixes(); restartRemoteValidation() }
        if reachable, pathChanged || !remoteEligible {
            if !canStageWiFiOnlyTasks, !isAllowed {
                updateTaskNetworkPolicy()
            }
            wakeDownloads()
            if !wasAllowed && isAllowed {
                automaticDownloadDetailsChanged?()
                scheduleDownloadedAssetsSync()
            }
        }
        if pathChanged { notifyDownloadStateChanged() }
    }

    func serverAnswersAgain() {
        guard canDownload, reconciled, client?.retryStoppedDownloads(explicit: false) == true else { return serverAnswered() }
        notifyDownloadStateChanged()
        client?.checkServerNow()
        wakeDownloads()
    }

    func serverAnswered() {
        guard !remoteEligible || (client?.serverNotBefore ?? 0) > Date().downloadWallClockMilliseconds else { return }
        client?.checkServerNow()
        wakeDownloads()
    }

    private func wakeDownloads() {
        guard canDownload, reconciled, networkReachable, !identityRejected else { return }
        if let client, client.serverNotBefore > Date().downloadWallClockMilliseconds {
            scheduleRetry(at: client.serverNotBefore)
            return
        }
        cancelRetry()
        if !remoteEligible {
            beginRemoteValidation()
        } else if queuePrepareOperation != nil {
            scheduleAfterPreparation = true
        } else {
            resumePendingDownloads()
        }
    }

    private func requiresWiFi(_ identifier: String) -> Bool {
        !automaticDownloadsOnCellular && client?.hasMeteredOverride(downloadIdentifier: identifier) != true
    }

    private func taskMatchesNetworkPolicy(_ task: URLSessionTask, wifiOnly: Bool) -> Bool {
        guard let request = task.originalRequest else { return false }
        return request.allowsCellularAccess == !wifiOnly &&
            request.allowsExpensiveNetworkAccess == !wifiOnly &&
            request.allowsConstrainedNetworkAccess == !wifiOnly
    }

    /// Replace tasks whose embedded transport policy no longer matches the current intent.
    private func updateTaskNetworkPolicy() {
        guard reconciled, let client else { return }
        let overrides = automaticDownloadsOnCellular ? [] : Set(client.meteredDownloadIdentifiers())
        for (token, transfer) in framingVerificationSessions {
            let wifiOnly = !automaticDownloadsOnCellular && !overrides.contains(transfer.downloadIdentifier)
            if wifiOnly != transfer.wifiOnly ||
                (wifiOnly && !allowAutomaticDownloadsOnCurrentNetwork && !canStageWiFiOnlyTasks) {
                framingVerificationSessions.removeValue(forKey: token)?.session.invalidateAndCancel()
                pauseDownloadForWiFi(identifier: transfer.downloadIdentifier)
            }
        }
        for (taskID, task) in knownTasks {
            guard let identifier = task.downloadIdentifier, !removedTaskIdentifiers.contains(taskID),
                  !completedTaskIdentifiers.contains(taskID), task.state != .completed,
                  client.ownsDownloadTask(downloadIdentifier: identifier) else { continue }
            let wifiOnly = !automaticDownloadsOnCellular && !overrides.contains(identifier)
            if !taskMatchesNetworkPolicy(task, wifiOnly: wifiOnly) ||
                (wifiOnly && !allowAutomaticDownloadsOnCurrentNetwork && !canStageWiFiOnlyTasks) {
                requeueForNetworkPolicy(task, identifier: identifier)
            }
        }
    }

    private func requeueForNetworkPolicy(_ task: URLSessionTask, identifier: String) {
        removedTaskIdentifiers.insert(task.taskIdentifier)
        resumedTaskIdentifiers.remove(task.taskIdentifier)
        task.cancel()
        pauseDownloadForWiFi(identifier: identifier)
    }

    private func pauseDownloadForWiFi(identifier: String, resumeData: Data? = nil, routeBaseURL: String? = nil, receivedBytes: Int64 = 0) {
        guard let client else { return }
        let outcome = client.pauseForUnmeteredNetwork(
            downloadIdentifier: identifier,
            resumeData: resumeData,
            routeBaseUrl: routeBaseURL,
            receivedBytes: receivedBytes,
            wallClockMilliseconds: Date().downloadWallClockMilliseconds
        )
        if outcome.state == "queued",
           let rawID = client.fileTarget(downloadIdentifier: identifier).rawId,
           let account {
            let itemID = DulcetProviderItemID(providerInstanceID: account.providerInstanceID, rawID: rawID)
            publish(status(for: itemID), for: itemID)
        }
        notifyDownloadStateChanged()
    }

    var downloadRootPath: String { downloadRootURL.path }
    var activeProviderInstanceID: String? { reconciled && !identityRejected ? account?.providerInstanceID : nil }

    private func excludeDownloadRootFromBackup() {
        try? FileManager.default.createDirectory(at: downloadRootURL, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var url = downloadRootURL
        try? url.setResourceValues(values)
    }

    static func production() -> DulcetCoreDownloadController? {
        guard let applicationSupport = FileManager.default.urls(
            for: .applicationSupportDirectory,
            in: .userDomainMask
        ).first else { return nil }
        var downloadsDirectory = "Downloads"
        #if DEBUG
        if let namespace = DulcetDownloadHandoffProbe.namespace {
            downloadsDirectory = "Downloads-handoff-\(namespace)"
        }
        #endif
        let root = applicationSupport
            .appendingPathComponent("Dulcet", isDirectory: true)
            .appendingPathComponent(downloadsDirectory, isDirectory: true)
        let configuration = URLSessionConfiguration.background(
            withIdentifier: productionBackgroundSessionIdentifier
        )
        configuration.sessionSendsLaunchEvents = true
        configuration.isDiscretionary = false
        let databaseName = productionDatabaseName
        return Self(
            databaseName: databaseName,
            downloadRootURL: root,
            sessionConfiguration: configuration
        )
    }

    func downloadCount(providerInstanceID: String) -> Int? {
        let count = Int(AppleMediaBindingClient.shared.downloadCount(databaseName: databaseName, providerInstanceId: providerInstanceID))
        return count >= 0 ? count : nil
    }

    var downloadCountToRemove: Int? { account.flatMap { downloadCount(providerInstanceID: $0.providerInstanceID) } }

    func removeSavedAccountData(providerInstanceID: String, deferFiles: Bool, beginDeletion: @MainActor () -> Int64) async -> Bool {
        if account?.providerInstanceID == providerInstanceID, client != nil {
            return await removeAccountData(beginDeletion: beginDeletion, deferFiles: deferFiles)
        }
        guard !Task.isCancelled else { return false }
        return AppleMediaBindingClient.shared.removeAccountData(databaseName: databaseName,
            downloadRootPath: downloadRootURL.path, providerInstanceId: providerInstanceID, timeoutMillis: beginDeletion(), deferFiles: deferFiles)
    }

    func setStatusHandler(
        _ handler: @escaping @MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void
    ) {
        statusHandler = handler
    }

    func setServerIdentityChangedHandler(_ handler: @escaping @MainActor () -> Void) {
        identityChangedHandler = handler
    }

    func setAuthenticationFailureHandler(_ handler: @escaping @MainActor () -> Void) {
        authenticationFailureHandler = handler
    }

    func setStateRefreshHandler(_ handler: @escaping @MainActor () -> Void) {
        stateRefreshHandler = handler
    }

    func setMissingFilesHandler(_ handler: @escaping @MainActor (Int) -> Void) {
        missingFilesHandler = handler
    }

    func setDownloadStoppedNoticeHandler(_ handler: @escaping @MainActor () -> Void) {
        downloadStoppedNoticeHandler = handler
    }

    private func notifyDownloadStopped(rawID: String) {
        guard stoppedNoticeRawIDs.insert(rawID).inserted else { return }
        downloadStoppedNoticeHandler?()
    }

    func setMediaBindingWillChangeHandler(_ handler: @escaping @MainActor (DulcetPlaybackAccount) -> Void) {
        mediaBindingWillChangeHandler = handler
    }

    func setMediaBindingWillBeReplacedHandler(_ handler: @escaping @MainActor () -> Void) {
        mediaBindingWillBeReplacedHandler = handler
    }

    private func endpointAccount(_ value: DulcetPlaybackAccount) -> PlaybackEndpointAccount {
        PlaybackEndpointAccount(providerInstanceId: value.providerInstanceID,
            normalizedBaseUrl: value.normalizedServerURL, username: value.username,
            password: value.password, allowLocalHttp: value.allowLocalHTTP)
    }

    func isSameMediaBinding(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool {
        guard MediaBindingIdentity.shared.isValidBinding(providerInstanceId: first.providerInstanceID,
            normalizedBaseUrl: first.normalizedServerURL, username: first.username),
            MediaBindingIdentity.shared.isValidBinding(providerInstanceId: second.providerInstanceID,
            normalizedBaseUrl: second.normalizedServerURL, username: second.username)
        else { return false }
        let first = endpointAccount(first)
        let second = endpointAccount(second)
        if let client { return client.isSameMediaBinding(first: first, second: second) }
        return AppleMediaBindingClient.shared.isSameMediaBinding(databaseName: databaseName,
            downloadRootPath: downloadRootURL.path, first: first, second: second)
    }

    private enum AdoptionFailure: Error { case persistence }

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

    func adoptAuthenticatedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws -> Bool {
        guard hasSameMediaOrigin(first: previous, second: confirmed) else { return false }
        let old = endpointAccount(previous)
        let new = endpointAccount(confirmed)
        let adopted: Bool
        if let client {
            adopted = client.adoptAuthenticatedAccount(previous: old, confirmed: new)
        } else {
            adopted = AppleMediaBindingClient.shared.adoptAuthenticatedAccount(databaseName: databaseName,
                downloadRootPath: downloadRootURL.path, previous: old, confirmed: new)
        }
        guard adopted else { throw AdoptionFailure.persistence }
        return true
    }

    func replaceUnconfirmedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws {
        guard MediaBindingIdentity.shared.isValidBinding(providerInstanceId: confirmed.providerInstanceID,
            normalizedBaseUrl: confirmed.normalizedServerURL, username: confirmed.username)
        else { throw AdoptionFailure.persistence }
        // This authenticated login did not prove continuity with saved credentials. Its name
        // may be an alias from an earlier login, so retirement cannot use alias equality.
        mediaBindingWillBeReplacedHandler?()
        automaticDownloadContactPermitted = false
        cancelFramingVerifications()
        reconciliationGeneration += 1
        pendingRouteStarts = [:]
        deliveryAuthorities = [:]
        latestDeliveryTokens = [:]
        deferredPreparations = []
        authorizedTaskGenerations = [:]
        allowsResumeByTaskIdentifier = [:]
        reconciled = false
        pendingAutomaticDownloadsEnabled = nil
        cacheWrites.values.forEach { client?.abortStreamingCache(writeId: $0.identifier) }
        cacheWrites = [:]
        cacheWriteTails = [:]
        protectedPlayback = [:]
        missingFileRawIDs = []
        pendingMissingNoticeRawIDs = []
        updatePlaybackProtection()
        pendingTracks = []
        pendingRemovals = []
        queuePrepareOperation?.cancel()
        queuePrepareOperation = nil
        cancelRetry()
        let taskIDs = Set(knownTasks.keys)
        let downloadIDs = Set(knownTasks.values.compactMap(\.downloadIdentifier))
        removedTaskIdentifiers.formUnion(taskIDs)
        // URLSession enumeration is asynchronous. Capture only the retired tasks, so a late
        // cancellation cannot affect a new binding; the closed client also rejects callbacks.
        session.getAllTasks { tasks in
            for task in tasks where taskIDs.contains(task.taskIdentifier) ||
                task.downloadIdentifier.map(downloadIDs.contains) == true { task.cancel() }
        }
        client?.close()
        client = nil
        account = nil
        guard AppleMediaBindingClient.shared.replaceUnconfirmedAccount(databaseName: databaseName,
            downloadRootPath: downloadRootURL.path, confirmed: endpointAccount(confirmed))
        else { throw AdoptionFailure.persistence }
        account = confirmed
        notifyDownloadStateChanged()
    }

    func configure(account: DulcetPlaybackAccount) {
        guard MediaBindingIdentity.shared.isValidBinding(
            providerInstanceId: account.providerInstanceID,
            normalizedBaseUrl: account.normalizedServerURL,
            username: account.username
        ) else { return }
        // Signing in to the account this launch already read keeps what was read: the files and rows
        // are the same, and a restored queue goes on finding its songs.
        // `setAutomaticDownloadContactPermitted` then validates the server and wakes the transfers.
        if standsReconciled(for: account) {
            automaticDownloadContactPermitted = false
            return
        }
        automaticDownloadContactPermitted = false
        remoteEligible = false
        identityRejected = false
        cancelRemoteValidation()
        validatingDeliveries = []
        let sameAccount = self.account.map { previous in
            MediaBindingIdentity.shared.sameBinding(
                firstProviderInstanceId: previous.providerInstanceID,
                firstNormalizedBaseUrl: previous.normalizedServerURL,
                firstUsername: previous.username,
                secondProviderInstanceId: account.providerInstanceID,
                secondNormalizedBaseUrl: account.normalizedServerURL,
                secondUsername: account.username
            ) || isSameMediaBinding(first: previous, second: account)
        } ?? false
        if !sameAccount {
            // This also covers downloads-first configuration: the engine must relinquish its
            // current and prepared items before the new client's eager bind can purge files.
            mediaBindingWillChangeHandler?(account)
            cacheWrites.values.forEach { client?.abortStreamingCache(writeId: $0.identifier) }
            cacheWrites = [:]
            protectedPlayback = [:]
            updatePlaybackProtection()
        }
        cancelFramingVerifications()
        reconciliationGeneration += 1
        pendingRouteStarts = [:]
        deliveryAuthorities = [:]
        latestDeliveryTokens = [:]
        deferredPreparations = []
        authorizedTaskGenerations = [:]
        allowsResumeByTaskIdentifier = [:]
        let generation = reconciliationGeneration
        reconciled = false
        queuePrepareOperation?.cancel()
        queuePrepareOperation = nil
        cancelRetry()
        client?.close()
        cacheWrites = [:]
        cacheWriteTails = [:]
        if !sameAccount {
            pendingAutomaticDownloadsEnabled = nil
            protectedPlayback = [:]
            pendingTracks = []
            pendingRemovals = []
            missingFileRawIDs = []
            pendingMissingNoticeRawIDs = []
            removedTaskIdentifiers.formUnion(knownTasks.keys)
        }
        self.account = account
        client = AppleDownloadClient(
            account: PlaybackEndpointAccount(
                providerInstanceId: account.providerInstanceID,
                normalizedBaseUrl: account.normalizedServerURL,
                username: account.username,
                password: account.password,
                allowLocalHttp: account.allowLocalHTTP
            ),
            databaseName: databaseName,
            downloadRootPath: downloadRootURL.path
        )
        canDownload = client?.canDownload ?? true
        if let quality = downloadQuality?.quality {
            client?.setDownloadQuality(qualityWireName: quality.rawValue)
        }
        session.getAllTasks { [weak self] tasks in
            Task { @MainActor [weak self] in
                guard let self, generation == reconciliationGeneration else { return }
                tasks.filter { task in task.downloadIdentifier.map { self.client?.ownsDownloadTask(downloadIdentifier: $0) == true } ?? false }
                    .forEach { if $0.state == .running { $0.suspend() } }
                finishReconciliation(tasks: tasks)
            }
        }
    }

    /// Whether the reconciled client already belongs to exactly this account: same address, same
    /// credentials, same media binding, a server identity still accepted, and the same answer to
    /// whether its connections are enrolled, which decides if restored tasks may go on.
    private func standsReconciled(for account: DulcetPlaybackAccount) -> Bool {
        guard reconciled, !identityRejected, let current = self.account, let client else { return false }
        return current.providerInstanceID == account.providerInstanceID &&
            current.normalizedServerURL == account.normalizedServerURL &&
            current.username == account.username && current.password == account.password &&
            current.allowLocalHTTP == account.allowLocalHTTP &&
            current.credentialGeneration == account.credentialGeneration &&
            client.isServerIdentityAccepted && client.isMediaBindingCurrent() &&
            client.connectionsEnrolled == reconciledWithEnrolledConnections
    }

    func requestDownload(_ track: DulcetTrack) {
        guard canDownload else { return }
        requestDownload(track, downloadNow: false)
    }

    func downloadNow(_ track: DulcetTrack) {
        guard canDownload else { return }
        requestDownload(track, downloadNow: true)
    }

    private func requestDownload(_ track: DulcetTrack, downloadNow: Bool) {
        guard downloadsEnabled, track.availability == .playable, !identityRejected,
              let account, track.id.providerInstanceID == account.providerInstanceID else { return }
        pendingRemovals.remove(track.id)
        missingFileRawIDs.remove(track.id.rawID)
        pendingMissingNoticeRawIDs.remove(track.id.rawID)
        stoppedNoticeRawIDs.remove(track.id.rawID)
        probe("download-requested item=\(track.id.rawID)")
        guard reconciled else {
            if let index = pendingTracks.firstIndex(where: { $0.track.id == track.id }) {
                if downloadNow { pendingTracks[index].downloadNow = true }
            } else {
                pendingTracks.append((track, downloadNow))
            }
            publish(state(of: track.id, nil), for: track.id)
            return
        }
        guard let sourceContainer = track.sourceContainer?.coreContainer,
              client?.enqueueOriginalDownload(
                  rawId: track.id.rawID,
                  sourceContainer: sourceContainer,
                  durationMilliseconds: track.duration?.downloadMilliseconds ?? -1,
                  credentialGeneration: credentialGeneration,
                  wallClockMilliseconds: Date().downloadWallClockMilliseconds,
                  downloadNow: downloadNow
              ) == true else {
            publish(.failed, for: track.id)
            return
        }
        publish(status(for: track.id), for: track.id)
        if downloadNow { updateTaskNetworkPolicy() }
        client?.tryNow()
        if !awaitingInitialMembership { wakeDownloads() }
    }

    @discardableResult
    func removeDownload(_ id: DulcetProviderItemID) -> DulcetDownloadRemovalOutcome {
        removeDownloads([id])
    }

    @discardableResult
    func removeDownloads(_ ids: [DulcetProviderItemID]) -> DulcetDownloadRemovalOutcome {
        guard let account else { return .init() }
        let matching = ids.filter { $0.providerInstanceID == account.providerInstanceID }
        let rawIDs = Array(Set(matching.map(\.rawID)))
        guard !rawIDs.isEmpty else { return .init() }
        for itemID in matching {
            missingFileRawIDs.remove(itemID.rawID)
            pendingMissingNoticeRawIDs.remove(itemID.rawID)
        }
        let removing = Set(matching)
        pendingTracks.removeAll { removing.contains($0.track.id) }
        guard reconciled, let client else {
            pendingRemovals.formUnion(removing)
            for id in removing { publish(status(for: id), for: id) }
            notifyDownloadStateChanged()
            return .init()
        }
        let outcome = client.removeDownloads(rawIds: rawIDs)
        guard outcome.errorKind == nil else { return .init() }
        let cancelled = Set(outcome.taskIdentifiersToCancel)
        if !cancelled.isEmpty {
            discardWaitingStarts(cancelled)
            cancelFramingVerifications(downloadIdentifiers: cancelled)
            removedTaskIdentifiers.formUnion(knownTasks.compactMap { taskID, task in
                task.downloadIdentifier.map(cancelled.contains) == true ? taskID : nil
            })
            let generation = reconciliationGeneration
            session.getAllTasks { [weak self] tasks in
                Task { @MainActor [weak self] in
                    guard let self, generation == reconciliationGeneration else { return }
                    let removed = tasks.filter { $0.downloadIdentifier.map(cancelled.contains) == true }
                    removedTaskIdentifiers.formUnion(removed.map(\.taskIdentifier))
                    removed.forEach { $0.cancel() }
                }
            }
        }
        for rawID in rawIDs {
            let itemID = DulcetProviderItemID(providerInstanceID: account.providerInstanceID, rawID: rawID)
            publish(status(for: itemID), for: itemID)
        }
        refreshArtworkBudget()
        notifyDownloadStateChanged()
        // The one that waited for room may be gone, or its room here.
        if hold != nil { scheduleNextDownload() }
        return DulcetDownloadRemovalOutcome(
            removedRawIDs: Set(outcome.removedRawIds),
            retainedByAutomaticRawIDs: Set(outcome.retainedByAutomaticRawIds),
            deferredProtectedRawIDs: Set(outcome.deferredProtectedRawIds)
        )
    }

    /// How often stored files are checked at most: every return to the foreground asks, and a
    /// library of thousands of files is not stat'ed each time.
    static let storedFilesVerificationInterval: Duration = .seconds(10 * 60)
    /// The last check, per client, on the monotonic clock; never persisted.
    private var storedFilesVerifiedAt: (client: ObjectIdentifier, at: ContinuousClock.Instant)?
    private var storedFilesVerification: Task<Void, Never>?
    private var storedFilesRead: (any AppleDownloadOperation)?

    private struct StoredFileCheck: Sendable {
        let downloadIdentifier: String
        let path: String
        let exactByteLength: Int64?
    }

    /// List files on the planner lane and check their sizes off the main actor. The core
    /// re-checks and repairs only the files that failed.
    func verifyStoredFiles() {
        guard reconciled, account != nil, let client, storedFilesVerification == nil else { return }
        let clientID = ObjectIdentifier(client)
        let now = ContinuousClock.now
        if let last = storedFilesVerifiedAt, last.client == clientID,
           last.at.duration(to: now) < Self.storedFilesVerificationInterval { return }
        let generation = reconciliationGeneration
        storedFilesVerification = Task { @MainActor [weak self] in
            guard let self, !Task.isCancelled else { return }
            let checks: [StoredFileCheck]? = await withCheckedContinuation { continuation in
                self.storedFilesRead = client.readStoredFileChecks { @Sendable rows in
                    continuation.resume(returning: rows?.map {
                        StoredFileCheck(downloadIdentifier: $0.downloadId.value, path: $0.path,
                                        exactByteLength: $0.exactByteLength?.int64Value)
                    })
                }
            }
            guard generation == reconciliationGeneration, self.client === client, reconciled else { return }
            storedFilesRead = nil
            guard let checks else {
                storedFilesVerification = nil
                return
            }
            storedFilesVerifiedAt = (clientID, now)
            let scan = Task.detached(priority: .utility) {
                Self.storedFilesFailingMetadata(checks)
            }
            let failing = await withTaskCancellationHandler {
                await scan.value
            } onCancel: {
                scan.cancel()
            }
            guard generation == reconciliationGeneration, self.client === client, reconciled else { return }
            storedFilesVerification = nil
            finishStoredFilesVerification(failing: failing)
        }
    }

    /// Size only, never contents: a regular, non-empty file at the recorded length.
    private nonisolated static func storedFilesFailingMetadata(_ checks: [StoredFileCheck]) -> [String] {
        var failing: [String] = []
        for check in checks {
            if Task.isCancelled { return [] }
            guard let attributes = try? FileManager.default.attributesOfItem(atPath: check.path),
                  attributes[.type] as? FileAttributeType == .typeRegular,
                  let size = (attributes[.size] as? NSNumber)?.int64Value, size > 0,
                  check.exactByteLength.map({ $0 == size }) ?? true
            else {
                failing.append(check.downloadIdentifier)
                continue
            }
        }
        return failing
    }

    private func finishStoredFilesVerification(failing: [String]) {
        guard !failing.isEmpty, let account, let client else { return }
        let outcome = client.verifyStoredFiles(
            wallClockMilliseconds: Date().downloadWallClockMilliseconds,
            downloadIdentifiers: failing
        )
        guard outcome.errorKind == nil else { return }
        let missing = Set(outcome.missingFileRawIds)
        let newlyMissing = missing.subtracting(missingFileRawIDs)
        missingFileRawIDs.formUnion(missing)
        if !missing.isEmpty || !outcome.removedCacheDownloadIdentifiers.isEmpty {
            for rawID in missing {
                publish(.missingFile, for: DulcetProviderItemID(providerInstanceID: account.providerInstanceID, rawID: rawID))
            }
            refreshArtworkBudget()
            notifyDownloadStateChanged()
        }
        if !newlyMissing.isEmpty {
            missingFilesHandler?(newlyMissing.count)
        }
    }

    func albumHasDownloadsWaitingForWiFi(_ albumID: DulcetProviderItemID) -> Bool {
        guard reconciled, !identityRejected, !allowAutomaticDownloadsOnCurrentNetwork,
              account?.providerInstanceID == albumID.providerInstanceID else { return false }
        return waitingAlbumIDs.contains(albumID)
    }

    func refreshWaitingAlbums() {
        guard waitingAlbumRefresh == nil else { return }
        waitingAlbumRefresh = Task { @MainActor [weak self] in
            guard let self else { return }
            waitingAlbumRefresh = nil
            let ids: Set<DulcetProviderItemID> = if reconciled, !identityRejected,
                !allowAutomaticDownloadsOnCurrentNetwork, let account, let client {
                Set(client.albumsWaitingForWiFi().map {
                    DulcetProviderItemID(providerInstanceID: account.providerInstanceID, rawID: $0)
                })
            } else {
                []
            }
            guard ids != waitingAlbumIDs else { return }
            waitingAlbumIDs = ids
            stateRefreshHandler?()
        }
    }

    private func notifyDownloadStateChanged(refreshMarks: Bool = true) {
        if let boundary = retryNotBeforeWallClock { scheduleRetry(at: boundary) }
        refreshWaitingAlbums()
        if refreshMarks { stateRefreshHandler?() }
    }

    func status(for id: DulcetProviderItemID) -> DulcetDownloadState {
        guard reconciled, let account, id.providerInstanceID == account.providerInstanceID else { return state(of: id, nil) }
        return state(of: id, client?.status(rawId: id.rawID, allowAutomaticDownloads: allowAutomaticDownloadsOnCurrentNetwork))
    }

    func readStatuses(for ids: [DulcetProviderItemID]) async -> [DulcetProviderItemID: DulcetDownloadState] {
        guard reconciled, let account, let client else { return statuses(for: ids) }
        let own = ids.filter { $0.providerInstanceID == account.providerInstanceID }
        let read = await withCheckedContinuation { (continuation: CheckedContinuation<MainThreadStatuses, Never>) in
            // Never cancelled: the completion always runs, closed client or not.
            _ = client.readStatuses(rawIds: own.map(\.rawID),
                                    allowAutomaticDownloads: allowAutomaticDownloadsOnCurrentNetwork) { statuses in
                continuation.resume(returning: MainThreadStatuses(value: statuses))
            }
        }.value
        guard reconciled, self.client === client, let read, read.count == own.count else { return statuses(for: ids) }
        var states: [DulcetProviderItemID: DulcetDownloadState] = [:]
        for (id, outcome) in zip(own, read) { states[id] = state(of: id, outcome) }
        for id in ids where states[id] == nil { states[id] = state(of: id, nil) }
        return states
    }

    private func state(of id: DulcetProviderItemID, _ outcome: AppleDownloadStatusOutcomeDto?) -> DulcetDownloadState {
        if outcome == nil || outcome?.errorKind != nil || outcome?.state == "notDownloaded",
           let pending = pendingTracks.first(where: { $0.track.id == id }) {
            return !pending.downloadNow && !allowAutomaticDownloadsOnCurrentNetwork ? .waitingForWiFi : .queued
        }
        guard let outcome, outcome.errorKind == nil else { return .notDownloaded }
        if outcome.state == "missingFile" {
            missingFileRawIDs.insert(id.rawID)
            return .missingFile
        }
        let parsed = DulcetDownloadState(rawValue: outcome.state) ?? .failed
        if parsed == .downloaded || parsed == .stale {
            missingFileRawIDs.remove(id.rawID)
            stoppedNoticeRawIDs.remove(id.rawID)
            return parsed
        }
        if parsed == .interrupted && missingFileRawIDs.contains(id.rawID) {
            return .missingFile
        }
        // What was asked for never waits for the account's limit, so there only songs nobody asked for are queued.
        if parsed == .queued, !awaitingInitialMembership, let hold { return hold == .deviceFull ? .waitingForSpace : .notDownloaded }
        return parsed
    }

    func downloadedAudioFormat(for id: DulcetProviderItemID) -> DulcetDownloadedAudioFormat? {
        guard reconciled,
              let account,
              id.providerInstanceID == account.providerInstanceID,
              let format = client?.downloadedFormat(rawId: id.rawID),
              let container = DulcetAudioContainer(coreName: format.container) else { return nil }
        return DulcetDownloadedAudioFormat(
            container: container,
            codec: format.codec,
            bitRateKbps: format.bitRateKbps > 0 ? Int(format.bitRateKbps) : nil
        )
    }

    func offlinePlaybackAsset(for track: DulcetTrack) -> DulcetOfflinePlaybackAsset? {
        offlinePlaybackAsset(
            for: track,
            preferredQualityWireName: StreamingQuality.original.wireName,
            allowLowerQualityFallback: true
        )
    }

    func offlinePlaybackAsset(for track: DulcetTrack, preferredQualityWireName: String,
                              allowLowerQualityFallback: Bool) -> DulcetOfflinePlaybackAsset? {
        offlinePlaybackAsset(for: track, preferredQualityWireName: preferredQualityWireName,
                             allowLowerQualityFallback: allowLowerQualityFallback, asksForAtmos: false)
    }

    func offlinePlaybackAsset(
        for track: DulcetTrack,
        preferredQualityWireName: String,
        allowLowerQualityFallback: Bool, asksForAtmos: Bool
    ) -> DulcetOfflinePlaybackAsset? {
        guard reconciled,
              let account,
              track.id.providerInstanceID == account.providerInstanceID,
              let outcome = client?.localPlaybackPlanForQuality(
                  rawId: track.id.rawID,
                  preferredQualityWireName: preferredQualityWireName,
                  allowLowerQualityFallback: allowLowerQualityFallback
              ),
              outcome.errorKind == nil else { return nil }
        if outcome.unavailableKind == "missingFile" || outcome.unavailableKind == "invalidFile" {
            let newlyMissing = missingFileRawIDs.insert(track.id.rawID).inserted
            publish(.missingFile, for: track.id)
            notifyDownloadStateChanged()
            if newlyMissing { missingFilesHandler?(1) }
            return nil
        }
        guard let plan = outcome.plan,
              let container = DulcetAudioContainer(coreName: plan.expectedContainer),
              plan.exactByteLength >= 0 else { return nil }
        if asksForAtmos, !plan.isStreamCache {
            let path = plan.filePath + ".atmos.m4a"
            let localMix = DulcetLocalMix(file: URL(fileURLWithPath: path))
            let bytes = (try? FileManager.default.attributesOfItem(atPath: path)[.size] as? NSNumber)?.int64Value ?? 0
            if let localMix, DulcetMixDownload.useMix(asks: asksForAtmos, stored: bytes > 0),
               client?.validateMix(path: path, contentType: "application/octet-stream", length: bytes) == "audio" {
                let mix = DulcetLocalFilePlaybackResource(fileURL: URL(fileURLWithPath: path), exactByteLength: bytes)
                return .init(expectedContainer: .mp4, exactByteLength: bytes,
                    resource: cachingResource(mix, track: track, expectedContainer: .mp4, cacheRemoteResponses: false),
                    localMix: localMix)
            }
            localMix?.invalidate()
        }
        let resource = DulcetLocalFilePlaybackResource(
            fileURL: URL(fileURLWithPath: plan.filePath),
            exactByteLength: plan.exactByteLength
        )
        return DulcetOfflinePlaybackAsset(
            expectedContainer: container,
            exactByteLength: plan.exactByteLength,
            resource: cachingResource(resource, track: track, expectedContainer: container, cacheRemoteResponses: false),
            isStreamCache: plan.isStreamCache,
            cachedQuality: plan.cachedQuality,
            deliveredCodec: plan.deliveredCodec,
            deliveredBitRateKbps: plan.deliveredBitRateKbps > 0 ? Int(plan.deliveredBitRateKbps) : nil
        )
    }

    /// True from configuring an account until its saved transfers have been reconciled: until
    /// then ``offlinePlaybackAsset(for:)`` cannot name a file that is on this device.
    var localMediaIsSettling: Bool { account != nil && client != nil && !reconciled }

    func whenLocalMediaSettles(_ body: @escaping @MainActor () -> Void) {
        guard localMediaIsSettling else { return body() }
        localMediaWaiters.append(body)
    }

    private func releaseLocalMediaWaiters() {
        let waiters = localMediaWaiters
        localMediaWaiters = []
        waiters.forEach { $0() }
    }

    private var streamingCacheBudgetBytes: Int64 {
        if reconciled, let settings = client?.offlineLibrarySettings() { return settings.cacheBudgetBytes }
        return DulcetOfflineLibraryStorage().cacheBudgetBytes
    }

    var hasStoppedDownloads: Bool { reconciled && client?.hasStoppedDownloads() == true }

    func retryStoppedDownloads() {
        guard canDownload, reconciled, client?.retryStoppedDownloads(explicit: true) == true else { return }
        stoppedNoticeRawIDs.removeAll()
        client?.tryNow()
        notifyDownloadStateChanged()
        wakeDownloads()
    }

    var downloadsLackSpace: Bool { reconciled && hold == .deviceFull }
    var downloadsLibraryAdditions: Bool {
        reconciled && hold != .accountLimit && client?.offlineLibrarySettings()?.automaticDownloadsEnabled == true
    }

    var offlineLibraryStorage: DulcetOfflineLibraryStorage {
        guard reconciled,
              let value = client?.offlineLibraryStorage(allowAutomaticDownloads: allowAutomaticDownloadsOnCurrentNetwork),
              value.errorKind == nil else {
            var storage = DulcetOfflineLibraryStorage(automaticDownloadsOnCellular: automaticDownloadsOnCellular)
            storage.downloadAtmos = downloadsAtmos
            return storage
        }
        var storage = DulcetOfflineLibraryStorage(
            automaticDownloadsEnabled: value.automaticDownloadsEnabled,
            automaticDownloadsOnCellular: automaticDownloadsOnCellular,
            cacheBudgetBytes: value.cacheBudgetBytes,
            downloadBytes: value.downloadBytes,
            cacheBytes: value.cacheBytes,
            artworkBytes: value.artworkBytes,
            queuedAutomaticCount: Int(value.queuedAutomaticCount),
            completedAutomaticCount: Int(value.completedAutomaticCount),
            waitingForWiFiAutomaticCount: Int(value.waitingForWiFiAutomaticCount)
        )
        storage.downloadAtmos = downloadsAtmos
        storage.automaticOnlyCount = Int(value.automaticOnlyCount)
        storage.automaticOnlyBytes = value.automaticOnlyBytes
        storage.lacksSpace = hold == .deviceFull
        storage.reachedLimit = hold == .accountLimit
        return storage
    }

    private var downloadsAtmos: Bool { defaults.bool(forKey: "Dulcet.downloadAtmos") }
    private var mixTask: Task<Void, Never>?
    private var mixPending = false
    private var mixGeneration = 0

    func setDownloadAtmos(_ enabled: Bool) {
        defaults.set(enabled, forKey: "Dulcet.downloadAtmos")
        if enabled { fillMixes() } else { cancelMixes() }
        notifyDownloadStateChanged()
    }

    private func cancelMixes() {
        mixGeneration += 1
        mixTask?.cancel()
        mixTask = nil
        mixPending = false
    }

    private var canSyncAssets: Bool {
        canDownload && reconciled && !identityRejected && networkReachable && allowAutomaticDownloadsOnCurrentNetwork &&
            (remoteEligible || automaticDownloadContactPermitted) &&
            (client?.serverNotBefore ?? 0) <= Date().downloadWallClockMilliseconds
    }

    private var canFill: Bool {
        downloadsAtmos && canSyncAssets && automaticDownloadContactPermitted
    }

    private func fillMixes() {
        guard canFill, let client, let account else { return }
        let retryKey = "Dulcet.mixRetryAfter." + account.providerInstanceID
        guard defaults.double(forKey: retryKey) <= Date().timeIntervalSince1970 else { return }
        guard mixTask == nil else { mixPending = true; return }
        let generation = mixGeneration
        mixTask = Task { @MainActor [weak self] in
            guard let self, generation == mixGeneration else { return }
            defer {
                if generation == mixGeneration {
                    mixTask = nil
                    if mixPending { mixPending = false; fillMixes() }
                }
            }
            let key = "Dulcet.missingMix." + account.providerInstanceID
            let rows = client.mixCandidates()
            var refused = Set(defaults.stringArray(forKey: key) ?? [])
            let cleared = Set(rows.filter { $0.marked == 0 }.map(\.rawId))
            let marked = refused.subtracting(cleared).union(rows.filter { $0.marked == 1 }.map(\.rawId))
            refused = DulcetMixDownload.refusals(previous: refused, marked: marked, missing: nil)
            defaults.set(Array(refused), forKey: key)
            let root = downloadRootURL
            for row in rows where row.marked == 1 && !refused.contains(row.rawId) {
                let space = await Task.detached(priority: .utility) { DulcetDownloadFreeSpace.read(at: root) }.value
                guard canFill, generation == mixGeneration, space.automatic >= unknownLengthReservationBytes else { return }
                let destination = URL(fileURLWithPath: row.stereoPath + ".atmos.m4a")
                let files = FileManager.default
                guard files.fileExists(atPath: row.stereoPath), !files.fileExists(atPath: destination.path) else { continue }
                let prepared: (url: String, hostHeader: String?, authorization: String?, routeBaseUrl: String, routeGeneration: Int64)? =
                    await withCheckedContinuation { continuation in
                        _ = client.prepareMix(rawId: row.rawId) { plan in
                            continuation.resume(returning: plan.map { ($0.url, $0.hostHeader, $0.authorization, $0.routeBaseUrl, $0.routeGeneration) })
                        }
                    }
                if generation == mixGeneration, !client.canDownload {
                    downloadAccessChanged(false, for: account.providerInstanceID)
                    return
                }
                guard canFill, generation == mixGeneration,
                      DulcetMixDownload.shouldFetch(enabled: downloadsAtmos, marked: row.marked == 1,
                        advertised: prepared != nil, stored: files.fileExists(atPath: destination.path),
                        refused: refused.contains(row.rawId)),
                      let prepared, let url = URL(string: prepared.url),
                      !waitingForRouteReport(prepared.routeBaseUrl),
                      client.isPreparedRequestCurrent(routeBaseUrl: prepared.routeBaseUrl, routeGeneration: prepared.routeGeneration)
                else { return }
                // A repair can reuse the original path during the network suspension.
                guard let original = try? files.attributesOfItem(atPath: row.stereoPath)[.systemFileNumber] as? NSNumber
                else { continue }
                var request = URLRequest(url: url)
                request.setValue(prepared.hostHeader, forHTTPHeaderField: "Host")
                request.setValue(prepared.authorization, forHTTPHeaderField: "Authorization")
                request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
                request.allowsCellularAccess = automaticDownloadsOnCellular
                request.allowsExpensiveNetworkAccess = automaticDownloadsOnCellular
                request.allowsConstrainedNetworkAccess = automaticDownloadsOnCellular
                let delegate = FramingDownloadDelegate(owner: self, routeBaseURL: prepared.routeBaseUrl,
                                                       routeGeneration: prepared.routeGeneration)
                let session = URLSession(configuration: .ephemeral, delegate: delegate, delegateQueue: .main)
                defer { session.invalidateAndCancel() }
                do {
                    let (temporary, response) = try await session.download(for: request)
                    defer { try? files.removeItem(at: temporary) }
                    guard canFill, generation == mixGeneration,
                          client.isPreparedRequestCurrent(routeBaseUrl: prepared.routeBaseUrl, routeGeneration: prepared.routeGeneration)
                    else { return }
                    guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
                    let result = client.validateMix(path: temporary.path, contentType: http.mimeType,
                                                    length: http.expectedContentLength)
                    if result == "forbidden" { rememberDownloadAccess(false); return }
                    let size = try files.attributesOfItem(atPath: temporary.path)[.size] as? NSNumber
                    let action = DulcetMixResponse.action(status: http.statusCode, validation: result,
                        declared: http.value(forHTTPHeaderField: "Content-Length"), bytes: size?.int64Value ?? 0,
                        retryAfter: http.value(forHTTPHeaderField: "Retry-After"))
                    if case let .wait(delay) = action {
                        defaults.set(Date().timeIntervalSince1970 + delay, forKey: retryKey)
                        mixPending = false
                        return
                    }
                    guard (try? files.attributesOfItem(atPath: row.stereoPath)[.systemFileNumber] as? NSNumber) == original,
                          client.mixCandidates().contains(where: { $0.stereoPath == row.stereoPath && $0.marked == 1 })
                    else { continue }
                    if action == .missing {
                        refused = DulcetMixDownload.refusals(previous: refused, marked: marked, missing: row.rawId)
                        defaults.set(Array(refused), forKey: key)
                    } else if let bytes = action.reservation {
                        guard client.reserveMixSpace(budget: accountLimit(space), bytes: bytes) else { continue }
                        try files.moveItem(at: temporary, to: destination)
                        notifyDownloadStateChanged()
                    }
                } catch {
                    // Neither cancellation nor a stale binding may throttle a replacement pass.
                    guard generation == mixGeneration, !Task.isCancelled else { return }
                    defaults.set(Date().timeIntervalSince1970 + 60, forKey: retryKey)
                    mixPending = false
                    return
                }
            }
        }
    }

    func restoreDownloadSettings() {
        if !choseCellular {
            automaticDownloadsOnCellular = defaults.bool(forKey: Self.automaticDownloadsOnCellularKey)
        }
        if !changedFramingCounts {
            framingCutOffCounts = defaults.dictionary(forKey: Self.framingCutOffCountsKey) as? [String: Int] ?? [:]
        }
    }

    func setAutomaticDownloadsOnCellular(_ enabled: Bool) {
        choseCellular = true
        guard automaticDownloadsOnCellular != enabled else { return }
        let wasAllowed = allowAutomaticDownloadsOnCurrentNetwork
        cancelMixes()
        automaticDownloadsOnCellular = enabled
        defaults.set(enabled, forKey: Self.automaticDownloadsOnCellularKey)
        if wasAllowed && !allowAutomaticDownloadsOnCurrentNetwork {
            cancelDownloadedAssetsSync()
        }
        updateTaskNetworkPolicy()
        wakeDownloads()
        if !wasAllowed && allowAutomaticDownloadsOnCurrentNetwork {
            automaticDownloadDetailsChanged?()
            scheduleDownloadedAssetsSync()
        }
        notifyDownloadStateChanged()
    }

    func setAutomaticDownloadsEnabled(_ enabled: Bool) {
        #if DEBUG
        NSLog("Dulcet offline setting requested=\(enabled) account=\(account != nil) reconciled=\(reconciled) client=\(client != nil)")
        #endif
        guard canDownload, account != nil else { return }
        pendingAutomaticDownloadsEnabled = enabled
        _ = flushPendingAutomaticDownloadsSetting(
            allowNewDownloads: automaticDownloadContactPermitted, scheduleDownloads: true)
    }

    @discardableResult
    private func flushPendingAutomaticDownloadsSetting(allowNewDownloads: Bool, scheduleDownloads: Bool) -> Bool {
        guard let enabled = pendingAutomaticDownloadsEnabled else { return true }
        guard reconciled, let client else { return false }
        let outcome = client.setAutomaticDownloadsEnabled(enabled: enabled, allowNewDownloads: allowNewDownloads,
            credentialGeneration: credentialGeneration,
            wallClockMilliseconds: Date().downloadWallClockMilliseconds)
        // Keep the latest intent after a persistence/binding failure. A later same-binding
        // reconciliation or setting action retries it without starting automatic work first.
        #if DEBUG
        NSLog("Dulcet offline setting flush=\(enabled) outcome=\(outcome.errorKind ?? "none") persisted=\(client.offlineLibrarySettings()?.automaticDownloadsEnabled == true)")
        #endif
        guard outcome.errorKind == nil else { return false }
        pendingAutomaticDownloadsEnabled = nil
        applyOfflineChange(outcome, scheduleDownloads: scheduleDownloads)
        return true
    }
    func setStreamingCacheBudgetBytes(_ bytes: Int64) {
        guard bytes >= 0, reconciled, let serverID = account?.providerInstanceID else { return }
        cacheBudgetRevision += 1
        let revision = cacheBudgetRevision
        let generation = reconciliationGeneration
        Task { @MainActor [weak self] in
            guard let self else { return }
            await reconcileArtworkCache?(serverID, .reconcile(reservationBytes: 0, budgetBytesOverride: bytes))
            guard generation == reconciliationGeneration, revision == cacheBudgetRevision,
                  serverID == account?.providerInstanceID,
                  client?.setCacheBudgetBytes(bytes: bytes) == true else { return }
            if bytes == 0 { playbackCopies.values.forEach { $0.abandon() } }
            await reconcileArtworkCache?(serverID, .reconcile(reservationBytes: 0, budgetBytesOverride: nil))
            notifyDownloadStateChanged()
        }
    }
    func clearStreamingCache() {
        guard reconciled, let serverID = account?.providerInstanceID else { return }
        let generation = reconciliationGeneration
        Task { @MainActor [weak self] in
            guard let self else { return }
            await reconcileArtworkCache?(serverID, .clear)
            guard generation == reconciliationGeneration, serverID == account?.providerInstanceID,
                  client?.clearStreamingCache() == true else { return }
            await reconcileArtworkCache?(serverID, .clear)
            notifyDownloadStateChanged()
        }
    }
    func playlistDownload(_ playlistRawID: String) -> DulcetPlaylistDownload? {
        guard reconciled,
              let value = client?.playlistDownload(
                  playlistId: playlistRawID,
                  allowAutomaticDownloads: allowAutomaticDownloadsOnCurrentNetwork
              ),
              value.errorKind == nil else { return nil }
        var download = DulcetPlaylistDownload(
            wanted: value.wanted,
            automatic: value.automatic,
            songCount: Int(value.songCount),
            downloadedCount: Int(value.downloadedCount),
            pendingCount: Int(value.pendingCount),
            songsKnown: value.songsKnown,
            waitingForWiFiCount: Int(value.waitingForWiFiCount),
            failedCount: Int(value.failedCount)
        )
        download.lacksSpace = hold == .deviceFull
        // Songs of it that are here stay; the others can be asked for, like any playlist's.
        if hold == .accountLimit, download.automatic, !download.isComplete { download.wanted = false }
        return download
    }
    func setPlaylistDownload(_ playlistRawID: String, wanted: Bool) {
        guard !wanted || canDownload, reconciled, let client,
              flushPendingAutomaticDownloadsSetting(
                allowNewDownloads: automaticDownloadContactPermitted, scheduleDownloads: false) else { return }
        let outcome = client.setPlaylistDownload(playlistId: playlistRawID, wanted: wanted,
            allowNewDownloads: canDownload && automaticDownloadContactPermitted, credentialGeneration: credentialGeneration,
            wallClockMilliseconds: Date().downloadWallClockMilliseconds)
        // The playlist's page has read its songs, so they queue now; songs not read yet queue
        // when the library's detail warm-up reads them (missingAutomaticDownloadDetails).
        applyOfflineChange(outcome, scheduleDownloads: !wanted)
        if wanted, outcome.errorKind == nil {
            client.tryNow()
            wakeDownloads()
        }
        notifyDownloadStateChanged()
    }
    func downloadPlaylistNow(_ playlistRawID: String) {
        guard canDownload, reconciled, !identityRejected,
              client?.allowPlaylistDownloadsNow(playlistId: playlistRawID,
                  wallClockMilliseconds: Date().downloadWallClockMilliseconds) == true else { return }
        updateTaskNetworkPolicy()
        client?.tryNow()
        wakeDownloads()
        notifyDownloadStateChanged()
    }

    /// What the reader's detail warm-up should read, as the latest plan found it: no database
    /// read here, since the reader asks on the main thread at every library page. Asking starts a
    /// plan when none is running; a plan that finds a change calls `automaticDownloadDetailsChanged`.
    func missingAutomaticDownloadDetails() -> AppleOfflineLibraryHydrationDto? {
        guard canDownload, reconciled, automaticDownloadContactPermitted, allowAutomaticDownloadsOnCurrentNetwork else { return nil }
        if myLibraryPlan == nil { requestMyLibraryReconcile() }
        return automaticDownloadDetails
    }

    /// The reader asks for this on every change My Library might follow: a library page, a My
    /// Library publication, a finished detail read. Whether the reconcile would change anything is
    /// read off the main thread, on the core's own connection (`planMyLibraryReconcile`); only a
    /// plan that finds a change runs `reconcileMyLibrary()` here, so a page that brings nothing My
    /// Library follows costs the main thread no SQLite at all. Requests made while a plan runs
    /// coalesce into one more plan after it, which reads every change made before it started.
    func requestMyLibraryReconcile() {
        guard canDownload, reconciled, let client else { return }
        // A setting still waiting to be written goes through the reconcile that writes it.
        guard pendingAutomaticDownloadsEnabled == nil else { reconcileMyLibrary(); return }
        guard myLibraryPlan == nil else { myLibraryPlanAgain = true; return }
        let generation = reconciliationGeneration
        myLibraryPlansStarted += 1
        myLibraryPlan = client.planMyLibraryReconcile(allowNewDownloads: automaticDownloadContactPermitted) { [weak self] plan in
            MainActor.assumeIsolated {
                guard let self, generation == self.reconciliationGeneration else { return }
                self.myLibraryPlan = nil
                // Every reconcile ends by asking the scheduler for the next download, and page
                // arrivals used to be what retried a stalled preparation; a plan with nothing to
                // change keeps that nudge. Preparing runs off the main thread.
                if plan.needsReconcile { self.reconcileMyLibrary() } else { self.scheduleNextDownload() }
                if self.awaitingInitialMembership {
                    self.awaitingInitialMembership = false
                    self.resumeAfterInitialMembership()
                    self.finishBackgroundEventsIfReady()
                }
                // A plan that could not read (no binding held yet, no settings row) says nothing
                // about the warm-up; ask the policy directly, as before plans existed.
                let details = plan.hydration
                    ?? (self.automaticDownloadContactPermitted ? self.client?.missingAutomaticDownloadDetails() : nil)
                self.updateAutomaticDownloadDetails(details)
                if self.myLibraryPlanAgain {
                    self.myLibraryPlanAgain = false
                    self.requestMyLibraryReconcile()
                }
            }
        }
    }

    private func updateAutomaticDownloadDetails(_ details: AppleOfflineLibraryHydrationDto?) {
        func same(_ a: AppleOfflineLibraryHydrationDto?, _ b: AppleOfflineLibraryHydrationDto?) -> Bool {
            guard let a, let b else { return a == nil && b == nil }
            return a.enabled == b.enabled && a.albumIds == b.albumIds && a.trackIds == b.trackIds && a.playlistIds == b.playlistIds
        }
        let changed = !same(automaticDownloadDetails, details)
        automaticDownloadDetails = details
        if canDownload, changed, details != nil, automaticDownloadContactPermitted { automaticDownloadDetailsChanged?() }
    }
    func reconcileMyLibrary() {
        guard canDownload, reconciled, let client,
              flushPendingAutomaticDownloadsSetting(
                allowNewDownloads: automaticDownloadContactPermitted, scheduleDownloads: false) else { return }
        myLibraryReconcilesRun += 1
        applyOfflineChange(client.reconcileMyLibrary(allowNewDownloads: automaticDownloadContactPermitted,
            credentialGeneration: credentialGeneration,
            wallClockMilliseconds: Date().downloadWallClockMilliseconds))
    }
    func setAutomaticDownloadContactPermitted(_ permitted: Bool) {
        if !permitted { cancelMixes() }
        if permitted && !automaticDownloadContactPermitted { needsInitialAssetSync = true }
        automaticDownloadContactPermitted = permitted
        if permitted {
            reconcileMyLibrary()
            wakeDownloads()
            notifyDownloadStateChanged()
        }
    }

    func rejectServerIdentity() {
        guard !identityRejected else { return }
        cancelMixes()
        identityRejected = true
        cancelDownloadedAssetsSync()
        cancelFramingVerifications()
        deferredPreparations = []
        authorizedTaskGenerations = [:]
        remoteEligible = false
        client?.rejectServerIdentity()
        // Retain the policy/local plans. Only remote work and its late completions are retired.
        queuePrepareOperation?.cancel()
        queuePrepareOperation = nil
        cancelRemoteValidation()
        cancelRetry()
        markPendingDeliveriesRejected()
        let owned = Set<Int>(knownTasks.compactMap { taskID, task in
            guard let identifier = task.downloadIdentifier else { return nil }
            return client?.ownsDownloadTask(downloadIdentifier: identifier) == true ? taskID : nil
        })
        removedTaskIdentifiers.formUnion(owned)
        let generation = reconciliationGeneration
        session.getAllTasks { [weak self] tasks in
            Task { @MainActor [weak self] in
                guard let self, generation == reconciliationGeneration, identityRejected else { return }
                for task in tasks where task.downloadIdentifier.map({ self.client?.ownsDownloadTask(downloadIdentifier: $0) == true }) ?? false {
                    removedTaskIdentifiers.insert(task.taskIdentifier)
                    task.cancel()
                }
            }
        }
        identityChangedHandler?()
    }

    private func cancelRemoteValidation() {
        identityValidationID = nil
        identityValidationOperation?.cancel()
        identityValidationOperation = nil
        identityValidationWaiters.removeAll()
        validatingRemoteAccess = false
        pendingFramingValidations = 0
        finishBackgroundEventsIfReady()
    }

    private func restartRemoteValidation() {
        identityValidationID = nil
        identityValidationOperation?.cancel()
        identityValidationOperation = nil
        if networkReachable, !identityValidationWaiters.isEmpty { startRemoteValidationFlight() }
    }

    private func validateRemoteAccess(_ completion: @escaping @MainActor (Bool) -> Void) {
        guard client != nil, !identityRejected else { completion(false); return }
        identityValidationWaiters.append(completion)
        if networkReachable, identityValidationOperation == nil { startRemoteValidationFlight() }
    }

    private func startRemoteValidationFlight() {
        guard let client else { return }
        let generation = reconciliationGeneration
        let validationID = UUID()
        identityValidationID = validationID
        signInRefused = false
        identityValidationOperation = client.startValidateServerIdentity { [weak self] error in
            Task { @MainActor [weak self] in
                guard let self, generation == reconciliationGeneration,
                      identityValidationID == validationID else { return }
                identityValidationOperation = nil
                identityValidationID = nil
                let waiters = identityValidationWaiters
                identityValidationWaiters = []
                if error == "serverIdentityChanged" {
                    rejectServerIdentity()
                } else if !client.canDownload, let account {
                    downloadAccessChanged(false, for: account.providerInstanceID)
                } else if let error {
                    validatingRemoteAccess = false
                    remoteEligible = false
                    session.getAllTasks { [weak self] tasks in
                        Task { @MainActor [weak self] in
                            guard let self, generation == reconciliationGeneration,
                                  identityValidationOperation == nil, !remoteEligible else { return }
                            tasks.filter { $0.downloadIdentifier.map { self.client?.ownsDownloadTask(downloadIdentifier: $0) == true } ?? false }
                                .forEach { if $0.state == .running { $0.suspend() } }
                        }
                    }
                    if client.serverNotBefore > Date().downloadWallClockMilliseconds {
                        scheduleRetry(at: client.serverNotBefore)
                    } else if error == "cancelled" {
                        scheduleRetry(at: Date().downloadWallClockMilliseconds + 1_000)
                    } else {
                        signInRefused = true
                    }
                }
                for waiter in waiters where generation == reconciliationGeneration {
                    waiter(error == nil && canDownload && !identityRejected)
                }
            }
        }
    }

    private func applyOfflineChange(_ outcome: AppleOfflineLibraryChangeDto, scheduleDownloads: Bool = true) {
        guard outcome.errorKind == nil else { return }
        let cancelled = Set(outcome.taskIdentifiersToCancel)
        if !cancelled.isEmpty {
            discardWaitingStarts(cancelled)
            cancelFramingVerifications(downloadIdentifiers: cancelled)
            // Mark known tasks before URLSession's asynchronous enumeration. Completion may
            // already be queued on the main actor when cancellation loses the race.
            removedTaskIdentifiers.formUnion(knownTasks.compactMap { taskID, task in
                task.downloadIdentifier.map(cancelled.contains) == true ? taskID : nil
            })
            let generation = reconciliationGeneration
            session.getAllTasks { [weak self] tasks in
                Task { @MainActor [weak self] in
                    guard let self, generation == reconciliationGeneration else { return }
                    let removed = tasks.filter { $0.downloadIdentifier.map(cancelled.contains) == true }
                    removedTaskIdentifiers.formUnion(removed.map(\.taskIdentifier))
                    removed.forEach { $0.cancel() }
                }
            }
        }
        if scheduleDownloads {
            if outcome.hasChanges && !remoteEligible { beginRemoteValidation() }
            else { scheduleNextDownload() }
        }
        if outcome.hasChanges { refreshArtworkBudget(); notifyDownloadStateChanged() }
    }

    /// A cache tap belongs to this playback resource, including preload/crossfade reuse. The
    /// core protects every currently retained local profile for its item until the resource dies.
    func cachingResource(_ resource: any DulcetPlaybackResourceLoading, track: DulcetTrack,
                         expectedContainer: DulcetAudioContainer,
                         qualityWireName: String = StreamingQuality.original.wireName,
                         cacheRemoteResponses: Bool = true) -> any DulcetPlaybackResourceLoading {
        let token = UUID()
        let generation = reconciliationGeneration
        protectedPlayback[token] = track.id.rawID
        updatePlaybackProtection()
        let cachesRemote = cacheRemoteResponses && track.streamed == nil && streamingCacheBudgetBytes > 0
        let copy = DulcetPlaybackCacheWrite { [weak self] in
            Task { @MainActor [weak self] in
                guard let self, let write = cacheWrites.removeValue(forKey: token) else { return }
                client?.abortStreamingCache(writeId: write.identifier)
                refreshArtworkBudget()
            }
        }
        if cachesRemote { playbackCopies[token] = copy }
        return DulcetCachingPlaybackResource(source: resource, cacheWrite: playbackCopies[token], observe: { [weak self] request, data, information in
            guard cachesRemote, copy.active else { return }
            Task { @MainActor [weak self] in
                guard let self, copy.active, generation == reconciliationGeneration else { return }
                let previous = self.cacheWriteTails[token]
                let step = Task { @MainActor [weak self] in
                    await previous?.value
                    guard let self, copy.active, generation == reconciliationGeneration else { return }
                    if self.cacheWrites[token] == nil {
                        await self.reconcileArtworkCache?(track.id.providerInstanceID, .reconcile(reservationBytes: information.contentLength, budgetBytesOverride: nil))
                    }
                    guard generation == reconciliationGeneration else { return }
                    await self.cacheValidatedBytes(copy: copy, token: token, track: track, expectedContainer: expectedContainer,
                                             qualityWireName: qualityWireName,
                                             request: request, data: data, information: information)
                }
                self.cacheWriteTails[token] = step
                await step.value
            }
        }, release: { [weak self] in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.playbackCopies[token] = nil
                let previous = self.cacheWriteTails[token]
                let step = Task { @MainActor [weak self] in
                    await previous?.value
                    // A same-binding credential refresh may keep this resource playing. A
                    // rebind clears its unique token, so an old account cannot publish a release.
                    guard let self, self.protectedPlayback[token] == track.id.rawID else { return }
                    if let write = self.cacheWrites.removeValue(forKey: token) { self.client?.abortStreamingCache(writeId: write.identifier) }
                    self.cacheWriteTails[token] = nil
                    self.protectedPlayback[token] = nil
                    // Frees what the cache holds over its budget. This runs while the next song's page is
                    // still moving, so what My Library follows is planned off the main thread.
                    self.updatePlaybackProtection()
                    self.requestMyLibraryReconcile()
                    self.refreshArtworkBudget()
                    self.notifyDownloadStateChanged()
                }
                self.cacheWriteTails[token] = step
                await step.value
            }
        })
    }
    private func updatePlaybackProtection() {
        client?.protectPlaybackItems(rawIds: Array(Set(protectedPlayback.values)))
    }
    static func cacheQuality(requested: String, expected: DulcetAudioContainer, actual: DulcetAudioContainer) -> String {
        // The server can ignore the legacy hint and deliver the source.
        actual == expected ? requested : StreamingQuality.original.wireName
    }

    private func cacheValidatedBytes(copy: DulcetPlaybackCacheWrite, token: UUID, track: DulcetTrack, expectedContainer: DulcetAudioContainer,
                                     qualityWireName: String,
                                     request: DulcetPlaybackResourceLoadRequest, data: Data,
                                     information: DulcetPlaybackContentInformation) async {
        guard copy.active, reconciled, track.streamed == nil, protectedPlayback[token] == track.id.rawID,
              track.id.providerInstanceID == account?.providerInstanceID, let client else { return }
        let container = information.container ?? expectedContainer
        let generation = reconciliationGeneration
        func reconcileCoverRelease(reservingAdditionalBytes bytes: Int64) async -> Bool {
            await reconcileArtworkCache?(track.id.providerInstanceID, .reconcile(reservationBytes: bytes, budgetBytesOverride: nil))
            return copy.active && self.client === client && self.reconciled && generation == self.reconciliationGeneration &&
                self.protectedPlayback[token] == track.id.rawID
        }
        while cacheWrites[token] == nil {
            if let identifier = client.beginStreamingCacheForQuality(
                rawId: track.id.rawID,
                container: container.coreContainer,
                qualityWireName: Self.cacheQuality(requested: qualityWireName, expected: expectedContainer, actual: container),
                totalLength: information.contentLength,
                durationMilliseconds: track.duration?.downloadMilliseconds ?? -1,
                rangeStart: request.range.start,
                credentialGeneration: credentialGeneration,
                wallClockMilliseconds: Date().downloadWallClockMilliseconds
            ) {
                cacheWrites[token] = CacheWrite(identifier: identifier, totalLength: information.contentLength,
                                              container: container)
                updatePlaybackProtection()
            } else {
                // The core had to release an older recording to admit this response. Present
                // the same bytes again after the disk executor has freed any orphaned cover.
                let revision = client.artworkOwnershipRevision
                guard client.needsArtworkRefresh, await reconcileCoverRelease(reservingAdditionalBytes: information.contentLength),
                      !client.needsArtworkRefresh || client.artworkOwnershipRevision != revision else { return }
            }
        }
        guard let write = cacheWrites[token] else { return }
        guard information.contentLength == write.totalLength, container == write.container else {
            client.abortStreamingCache(writeId: write.identifier)
            cacheWrites[token] = nil
            return
        }
        // AVFoundation reads metadata tails and seeks out of order. The common disk writer
        // merges absolute interval coverage, including overlaps, without issuing refill requests.
        while true {
            let result = client.appendStreamingCacheRange(writeId: write.identifier, bytes: data, offset: request.range.start)
            if result == .written { break }
            // This writer already reserved the entire resource, including the range held here.
            // The per-resource task chain keeps subsequent ranges behind this retry.
            if result == .deferred, await reconcileCoverRelease(reservingAdditionalBytes: 0),
               cacheWrites[token]?.identifier == write.identifier { continue }
            if cacheWrites[token]?.identifier == write.identifier {
                client.abortStreamingCache(writeId: write.identifier)
                cacheWrites[token] = nil
            }
            return
        }
        if client.isStreamingCacheWriteComplete(writeId: write.identifier) {
            let promoted = client.finishStreamingCache(writeId: write.identifier, totalLength: write.totalLength,
                                                       wallClockMilliseconds: Date().downloadWallClockMilliseconds)
            cacheWrites[token] = nil
            refreshArtworkBudget()
            if promoted { notifyDownloadStateChanged() }
        }
    }

    /// A planner for one artwork trim. What its plans read from the database -- the budget, the
    /// streamed cache's size and the artwork downloads keep -- is read once, off the main thread
    /// (`readArtworkCacheInputs`), so the plans a trim makes as it protects, trims and reports cost
    /// the main thread no SQLite. Each cover arriving used to plan three times on the main thread,
    /// a third of its time while scrolling covers in. Falls back to `artworkCachePlan` when the
    /// read could not answer (no binding held yet).
    func artworkCachePlanner(serverID: String, intent: DulcetArtworkCacheIntent) async -> DulcetArtworkCacheBudgetPlanning? {
        guard reconciled, serverID == account?.providerInstanceID, let client else { return nil }
        let revision = client.artworkOwnershipRevision
        artworkInputReadsStarted += 1
        let inputs = await withCheckedContinuation { (continuation: CheckedContinuation<MainThreadArtworkInputs, Never>) in
            // Never cancelled: the completion always runs, closed client or not.
            _ = client.readArtworkCacheInputs { inputs in continuation.resume(returning: MainThreadArtworkInputs(value: inputs)) }
        }.value
        // The inputs belong to the client that read them: a client replaced meanwhile drops the trim.
        guard reconciled, serverID == account?.providerInstanceID, self.client === client else { return nil }
        let (reservationBytes, budgetBytes): (Int64, Int64?) = switch intent {
        case let .reconcile(reservationBytes, budgetBytesOverride): (reservationBytes, budgetBytesOverride)
        case .clear: (0, 0)
        }
        return DulcetArtworkCacheBudgetPlanning(isCurrent: { [weak self, weak client] in
            guard let self, let client else { return false }
            return self.client === client && self.reconciled && client.artworkOwnershipRevision == revision
        }, finish: { [weak self, weak client] final in
            guard let self, let client, self.client === client else { return false }
            guard client.acknowledgeArtworkOwners(revision: revision,
                retainsStreamArtwork: !final.streamedArtworkKeys.isEmpty) else { return true }
            // A reservation only permits audio eviction once beginStreamingCache accepts the
            // request. Likewise a prospective budget takes effect once the setting is saved.
            guard intent == .reconcile(reservationBytes: 0, budgetBytesOverride: nil), final.needsMediaTrim,
                  client.trimStreamingCacheToBudget() else { return false }
            self.notifyDownloadStateChanged()
            return true
        }, plan: { [weak self, weak client] evictableBytes, pinnedBytes in
            guard let self, let client, self.client === client, self.reconciled,
                  serverID == self.account?.providerInstanceID else { return nil }
            guard let inputs else {
                return self.artworkCachePlan(serverID: serverID, evictableBytes: evictableBytes,
                    pinnedBytes: pinnedBytes, intent: intent)
            }
            return client.planArtworkCacheWithInputs(inputs: inputs, evictableBytes: evictableBytes,
                pinnedBytes: pinnedBytes, reservationBytes: reservationBytes, budgetBytes: budgetBytes ?? 0,
                overridesBudget: budgetBytes != nil)
        })
    }

    func artworkCachePlan(serverID: String, evictableBytes: Int64, pinnedBytes: Int64,
                          intent: DulcetArtworkCacheIntent) -> ArtworkCacheBudgetPlan? {
        guard reconciled, serverID == account?.providerInstanceID else { return nil }
        artworkMainThreadPlansRun += 1
        switch intent {
        case let .reconcile(reservationBytes, budgetBytesOverride):
            if let budgetBytesOverride {
                return client?.planArtworkCacheForBudget(evictableBytes: evictableBytes, pinnedBytes: pinnedBytes,
                    reservationBytes: reservationBytes, budgetBytes: budgetBytesOverride)
            }
            return client?.planArtworkCache(evictableBytes: evictableBytes, pinnedBytes: pinnedBytes,
                                            reservationBytes: reservationBytes)
        case .clear:
            return client?.planClearArtworkCache(evictableBytes: evictableBytes, pinnedBytes: pinnedBytes)
        }
    }
    private func refreshArtworkBudget() {
        guard let serverID = account?.providerInstanceID else { return }
        Task { @MainActor [weak self] in await self?.reconcileArtworkCache?(serverID, .reconcile(reservationBytes: 0, budgetBytesOverride: nil)) }
    }

    /// The cover (and on Download Now over cellular, lyrics too) of a song that just arrived.
    private func fetchCover(of rawID: String, allowOnCellular: Bool = false) {
        guard reconciled, remoteEligible, !identityRejected,
              allowAutomaticDownloadsOnCurrentNetwork || allowOnCellular,
              let account,
              let asset = client?.downloadedAsset(rawId: rawID) else { return }
        if allowOnCellular, !allowAutomaticDownloadsOnCurrentNetwork, let sync = syncDownloadedAssets {
            let target = DulcetDownloadedAssetTarget(
                rawID: asset.rawId,
                artist: asset.artist,
                title: asset.title,
                artworkKey: asset.artworkKey,
                trackArtworkKey: asset.trackArtworkKey
            )
            Task { @MainActor in await sync(account, [target]) }
            return
        }
        guard let fetch = fetchDownloadedCover else { return }
        let keys = [asset.artworkKey, asset.trackArtworkKey].compactMap(\.self).filter { !$0.isEmpty }
        Task { @MainActor in
            for key in keys { await fetch(account, key) }
        }
    }

    private func scheduleDownloadedAssetsSync() {
        guard canSyncAssets,
              account != nil, syncDownloadedAssets != nil else { return }
        if assetsSyncTask != nil {
            assetsSyncPending = true
            return
        }
        let generation = reconciliationGeneration
        assetsSyncTask = Task { @MainActor [weak self] in
            defer {
                if !Task.isCancelled {
                    self?.assetsSyncTask = nil
                    if self?.assetsSyncPending == true {
                        self?.assetsSyncPending = false
                        self?.scheduleDownloadedAssetsSync()
                    }
                }
            }
            guard let self, generation == reconciliationGeneration,
                  canSyncAssets,
                  let account = self.account,
                  let client = self.client,
                  let sync = self.syncDownloadedAssets else { return }
            let targets: [DulcetDownloadedAssetTarget] = await withCheckedContinuation { continuation in
                _ = client.readProtectedDownloadedAssets { @Sendable assets in
                    continuation.resume(returning: (assets ?? []).map {
                        DulcetDownloadedAssetTarget(rawID: $0.rawId, artist: $0.artist, title: $0.title,
                                                    artworkKey: $0.artworkKey, trackArtworkKey: $0.trackArtworkKey)
                    })
                }
            }
            guard !Task.isCancelled, generation == reconciliationGeneration, self.client === client,
                  canSyncAssets,
                  !targets.isEmpty else { return }
            await sync(account, targets)
        }
    }

    private func cancelDownloadedAssetsSync() {
        assetsSyncTask?.cancel()
        assetsSyncTask = nil
        assetsSyncPending = false
        stoppedNoticeRawIDs.removeAll()
    }

    func disconnect() {
        defer { releaseLocalMediaWaiters() }
        pendingAutomaticDownloadsEnabled = nil
        cancelFramingVerifications()
        reconciliationGeneration += 1
        pendingRouteStarts = [:]
        deliveryAuthorities = [:]
        latestDeliveryTokens = [:]
        deferredPreparations = []
        authorizedTaskGenerations = [:]
        allowsResumeByTaskIdentifier = [:]
        reconciled = false
        cacheWrites.values.forEach { client?.abortStreamingCache(writeId: $0.identifier) }
        cacheWrites = [:]
        cacheWriteTails = [:]
        protectedPlayback = [:]
        missingFileRawIDs = []
        pendingMissingNoticeRawIDs = []
        pendingTracks = []
        pendingRemovals = []
        queuePrepareOperation?.cancel()
        queuePrepareOperation = nil
        cancelRetry()
        removedTaskIdentifiers.formUnion(knownTasks.keys)
        let generation = reconciliationGeneration
        session.getAllTasks { [weak self] tasks in
            Task { @MainActor [weak self] in
                guard let self, generation == reconciliationGeneration else { return }
                removedTaskIdentifiers.formUnion(tasks.map(\.taskIdentifier))
                tasks.forEach { $0.cancel() }
            }
        }
        client?.close()
        client = nil
        account = nil
        clearStoredFramingCutOffCounts()
        notifyDownloadStateChanged()
    }

    func removeAccountData() async -> Bool {
        await removeAccountData(beginDeletion: { 30_000 })
    }

    private func removeAccountData(beginDeletion: @MainActor () -> Int64, deferFiles: Bool = false) async -> Bool {
        guard !Task.isCancelled else { return false }
        pendingAutomaticDownloadsEnabled = nil
        cancelFramingVerifications()
        reconciliationGeneration += 1
        pendingRouteStarts = [:]
        deliveryAuthorities = [:]
        latestDeliveryTokens = [:]
        deferredPreparations = []
        authorizedTaskGenerations = [:]
        allowsResumeByTaskIdentifier = [:]
        let removalGeneration = reconciliationGeneration
        reconciled = false
        cacheWrites.values.forEach { client?.abortStreamingCache(writeId: $0.identifier) }
        cacheWrites = [:]
        cacheWriteTails = [:]
        protectedPlayback = [:]
        missingFileRawIDs = []
        pendingMissingNoticeRawIDs = []
        pendingTracks = []
        pendingRemovals = []
        queuePrepareOperation?.cancel()
        queuePrepareOperation = nil
        cancelRetry()
        let tasks = await allSessionTasks()
        // URLSession's continuation does not cooperate with task cancellation. Recovery,
        // reconnect, disconnect or a newer removal can supersede us while it is suspended.
        // On the main actor this guard and all mutations below run without another await.
        guard !Task.isCancelled,
              removalGeneration == reconciliationGeneration else { return false }
        let timeout = beginDeletion()
        guard timeout > 0, let client else { return false }
        removedTaskIdentifiers.formUnion(tasks.map(\.taskIdentifier))
        tasks.forEach { $0.cancel() }
        let outcome = client.removeAccountDataWithin(timeoutMillis: timeout, deferFiles: deferFiles)
        guard outcome.errorKind == nil else { return false }
        removeSecuredDownloadInbox(deferFiles: deferFiles)
        client.close()
        self.client = nil
        account = nil
        clearStoredFramingCutOffCounts()
        notifyDownloadStateChanged()
        return true
    }

    func handleBackgroundSessionEvents() async {
        await withCheckedContinuation { continuation in
            if backgroundEventsFinishedBeforeWait {
                backgroundEventsFinishedBeforeWait = false
                continuation.resume()
                return
            }
            if let previous = backgroundEventsContinuation {
                backgroundEventsContinuation = nil
                previous.resume()
            }
            backgroundEventsContinuation = continuation
            _ = session
        }
    }

    func closeNetworkAccessForTesting() {
        client?.closeNetworkAccess()
    }

    private func finishReconciliation(tasks: [URLSessionTask]) {
        guard let client else { return }
        let checks = tasks.filter { $0.taskDescription?.hasPrefix(Self.serverCheckPrefix) == true }
        let ends = earlyEnds, endedTaskIdentifiers = Set(ends.map(\.task.taskIdentifier))
        let tasks = tasks.filter {
            $0.taskDescription?.hasPrefix(Self.serverCheckPrefix) != true && !endedTaskIdentifiers.contains($0.taskIdentifier)
        }
        // Keep running tasks whose address is still one of this account's saved addresses and whose
        // recorded credentials generation and server identity still fit.
        let currentIdentity = client.acceptedServerIdentity
        let rejected = tasks.filter { task in
            guard let address = task.restoredDownloadAddress,
                  client.allowsRestoredRequest(url: address) else { return true }
            let stamp = task.downloadTaskStamp
            if client.connectionsEnrolled {
                // Reject unstamped tasks from older app versions on enrolled accounts right away
                // so they do not download whole only to be refused at delivery.
                guard let stamp, stamp.credentialGeneration == credentialGeneration,
                      let recorded = stamp.serverIdentity, !recorded.isEmpty,
                      recorded == currentIdentity else { return true }
            } else if let stamp {
                if let gen = stamp.credentialGeneration, gen != credentialGeneration { return true }
                if let recorded = stamp.serverIdentity, recorded != currentIdentity { return true }
            }
            return false
        }
        let rejectedIDs = Set(rejected.map(\.taskIdentifier))
        for task in rejected {
            knownTasks[task.taskIdentifier] = task
            task.cancel()
        }
        removedTaskIdentifiers.formUnion(rejectedIDs)
        let admittedTasks = tasks.filter { !rejectedIDs.contains($0.taskIdentifier) }
        for task in admittedTasks {
            knownTasks[task.taskIdentifier] = task
        }
        let identifiers = admittedTasks.compactMap(\.downloadIdentifier)
        let outcome = client.reconcile(
            outstandingTaskIdentifiers: identifiers
                + ends.compactMap(\.task.downloadIdentifier)
                + pendingFramingDownloads.compactMap(\.task.downloadIdentifier),
            credentialGeneration: credentialGeneration,
            protectedRawIds: Array(Set(protectedPlayback.values))
        )
        guard outcome.errorKind == nil else {
            pendingTracks.forEach { publish(.failed, for: $0.track.id) }
            pendingTracks = []
            releaseLocalMediaWaiters()
            return
        }
        let cancel = Set(outcome.taskIdentifiersToCancel)
        cancelFramingVerifications(downloadIdentifiers: cancel)
        let removed = tasks.filter { task in
            guard let description = task.downloadIdentifier else { return true }
            return cancel.contains(description)
        }
        removedTaskIdentifiers.formUnion(removed.map(\.taskIdentifier))
        removed.forEach { $0.cancel() }
        reconciled = true
        awaitingInitialMembership = canDownload
        reconciledWithEnrolledConnections = client.connectionsEnrolled
        for task in checks where task.state != .completed && task.state != .canceling {
            guard canDownload, serverCheck == nil, let boundary = restoreServerWait(task) else { task.cancel(); continue }
            serverCheck = task
            scheduleRetry(at: boundary)
            if serverCheck?.state == .suspended { serverCheck?.resume() }
        }
        if let restoredServerCheck {
            if serverCheck == nil { _ = restoreServerWait(restoredServerCheck) }
            self.restoredServerCheck = nil
        }
        retryStoppedAtLaunch()
        excludeDownloadRootFromBackup()
        updatePlaybackProtection()
        if !pendingRemovals.isEmpty {
            let removals = pendingRemovals
            pendingRemovals = []
            removeDownloads(Array(removals))
        }
        releaseLocalMediaWaiters()
        let missingOnReconcile = Set(outcome.missingFileRawIds)
        let newlyMissingOnReconcile = missingOnReconcile.subtracting(missingFileRawIDs)
        missingFileRawIDs.formUnion(missingOnReconcile)
        if let account {
            for rawID in missingOnReconcile {
                publish(.missingFile, for: DulcetProviderItemID(providerInstanceID: account.providerInstanceID, rawID: rawID))
            }
        }
        func finishEarlyEnds() {
            restoreInterruptions(interrupted: Set(outcome.interruptedDownloadIdentifiers))
            // A song that is here, or asked for with another sign-in by now, has no use for what its transfer left.
            let settled = cancel.union(outcome.recoveredDownloadIdentifiers)
            for end in ends where end.task.downloadIdentifier.map(settled.contains) == false {
                finishTransfer(end)
            }
        }
        defer {
            earlyEnds = []
            finishBackgroundEventsIfReady()
        }
        let settingsApplied = flushPendingAutomaticDownloadsSetting(allowNewDownloads: false, scheduleDownloads: false)
        if settingsApplied {
            refreshArtworkBudget()
            processSecuredDownloads()
        }
        finishEarlyEnds()
        // Save explicit ownership now. Only dispatch waits for My Library.
        let queued = pendingTracks
        pendingTracks = []
        queued.forEach { requestDownload($0.track, downloadNow: $0.downloadNow) }
        guard settingsApplied else {
            awaitingInitialMembership = false
            notifyDownloadStateChanged()
            return
        }
        requestMyLibraryReconcile()
        probe("reconciled outstanding=\(identifiers.isEmpty ? "none" : identifiers.joined(separator: ",")) cancelled=\(cancel.count)")
        notifyDownloadStateChanged()
        if !newlyMissingOnReconcile.isEmpty {
            pendingMissingNoticeRawIDs.formUnion(newlyMissingOnReconcile)
        }
    }

    private func retryStoppedAtLaunch() {
        guard canDownload, reconciled, isAppActive, client?.retryStoppedDownloads(explicit: false) == true else { return }
        notifyDownloadStateChanged()
        if !awaitingInitialMembership { wakeDownloads() }
    }

    private func resumeAfterInitialMembership() {
        if isAppActive { clearFramingCutOffWaits(schedule: false) }
        beginRemoteValidation()
        if !networkReachable && !pendingFramingDownloads.isEmpty {
            requeuePendingFramingDownloads()
        }
    }

    private func flushPendingMissingNotice() {
        let remaining = pendingMissingNoticeRawIDs.intersection(missingFileRawIDs)
        pendingMissingNoticeRawIDs.removeAll()
        if !remaining.isEmpty {
            missingFilesHandler?(remaining.count)
        }
    }

    private var hasPendingDelivery: Bool {
        !waitingDeliveries.isEmpty || !validatingDeliveries.isEmpty || !pendingFramingDownloads.isEmpty ||
            hasActiveFramingVerifications || !deferredPreparations.isEmpty
    }

    private func beginRemoteValidation() {
        guard canDownload, reconciled, !awaitingInitialMembership, networkReachable, !identityRejected, !validatingRemoteAccess else { return }
        guard let validationClient = client else { return }
        let next = hasPendingDelivery ? 0 : validationClient.nextDownloadWork()
        guard next < Int64.max else {
            if needsInitialAssetSync, canSyncAssets {
                needsInitialAssetSync = false
                scheduleDownloadedAssetsSync()
                fillMixes()
            }
            flushPendingMissingNotice()
            return
        }
        let earliest = max(next, validationClient.serverNotBefore)
        guard earliest <= Date().downloadWallClockMilliseconds else { scheduleRetry(at: earliest); return }
        validatingRemoteAccess = true
        validateRemoteAccess { [weak self] valid in
            guard let self else { return }
            guard valid, canDownload, !identityRejected else {
                validatingRemoteAccess = false
                defer { finishBackgroundEventsIfReady() }
                self.requeuePendingFramingDownloads()
                self.flushPendingMissingNotice()
                return
            }
            remoteEligible = true
            if !stoppedNoticeRawIDs.isEmpty { notifyDownloadStateChanged() }
            // Register every already-secured receipt before opening any asynchronous window
            // in which membership changes or explicit requests could prepare a replacement.
            processSecuredDownloads()
            let deferredFraming = pendingFramingDownloads
            pendingFramingDownloads = []
            for pending in deferredFraming {
                verifyFramingAndDownload(
                    task: pending.task,
                    authorizedGeneration: pending.authorizedGeneration,
                    authority: pending.authority
                )
            }
            let generation = reconciliationGeneration
            session.getAllTasks { [weak self] tasks in
                Task { @MainActor [weak self] in
                    guard let self, generation == reconciliationGeneration, remoteEligible, !identityRejected else { return }
                    let deliver = { @MainActor [weak self] in
                        guard let self, generation == reconciliationGeneration, remoteEligible, !identityRejected else { return }
                        validatingRemoteAccess = false
                        defer { finishBackgroundEventsIfReady() }
                        let overrides: Set<String> = automaticDownloadsOnCellular ? [] : Set(client?.meteredDownloadIdentifiers() ?? [])
                        for task in tasks where !removedTaskIdentifiers.contains(task.taskIdentifier)
                            && (task.downloadIdentifier.map { self.client?.ownsDownloadTask(downloadIdentifier: $0) == true } ?? false) {
                            let current: Bool
                            var restoredOffCurrentRoute = false
                            if let base = routeBasesByTaskIdentifier[task.taskIdentifier] {
                                current = client?.isPreparedRequestCurrent(routeBaseUrl: base,
                                    routeGeneration: routeGenerationsByTaskIdentifier[task.taskIdentifier] ?? -1) == true
                            } else if let address = task.restoredDownloadAddress {
                                current = client?.allowsRestoredRequest(url: address) == true
                                if current, task.countOfBytesReceived == 0 {
                                    restoredOffCurrentRoute = client?.isRestoredRequestOnCurrentRoute(url: address) == false
                                }
                            } else { current = false }
                            guard current, let identifier = task.downloadIdentifier else { task.cancel(); continue }
                            if restoredOffCurrentRoute || (task.state == .suspended && waitingForRouteReport(task.restoredDownloadAddress)) {
                                requeueForNetworkPolicy(task, identifier: identifier)
                                continue
                            }
                            let wifiOnly = !automaticDownloadsOnCellular && !overrides.contains(identifier)
                            let needsMarker = client?.isDulcetServer == true && task.originalRequest?.url?.marksDownload != true
                            if needsMarker || !taskMatchesNetworkPolicy(task, wifiOnly: wifiOnly) {
                                requeueForNetworkPolicy(task, identifier: identifier)
                            } else if task.state == .suspended {
                                if allowAutomaticDownloadsOnCurrentNetwork || !wifiOnly || canStageWiFiOnlyTasks {
                                    guard client?.canStartDownload(downloadIdentifier: identifier) == true else { task.cancel(); continue }
                                    task.resume()
                                } else {
                                    requeueForNetworkPolicy(task, identifier: identifier)
                                }
                            }
                        }
                        processSecuredDownloads()
                        resumePendingDownloads()
                        scheduleDownloadedAssetsSync()
                    }
                    if let remoteTaskEnumerationDelivery { remoteTaskEnumerationDelivery(deliver) }
                    else { deliver() }
                }
            }
        }
    }

    private func resumePendingDownloads() {
        guard remoteEligible, !identityRejected, validatingDeliveries.isEmpty else { return }
        let prepared = deferredPreparations
        deferredPreparations = []
        for value in prepared where value.generation == reconciliationGeneration {
            handlePreparationOutcome(value.outcome, fallbackItemID: value.itemID)
        }
        scheduleNextDownload()
    }

    private func handlePreparationOutcome(
        _ outcome: AppleDownloadPreparationOutcomeDto,
        fallbackItemID: DulcetProviderItemID?
    ) {
        guard !identityRejected else { return }
        if !remoteEligible {
            if outcome.prepared != nil {
                deferredPreparations.append((outcome, fallbackItemID, reconciliationGeneration))
            }
            return
        }
        if outcome.errorKind == "serverIdentityChanged" { rejectServerIdentity(); return }
        if outcome.errorKind == "forbidden", client?.canDownload == false, let account {
            downloadAccessChanged(false, for: account.providerInstanceID)
            return
        }
        if outcome.errorKind == "authentication" { authenticationFailureHandler?() }
        // Preparation can have started before a restored receipt registered its validator.
        // Retain its result until the receipts commit, then reread the durable row in startTask.
        if outcome.prepared != nil, !validatingDeliveries.isEmpty {
            deferredPreparations.append((outcome, fallbackItemID, reconciliationGeneration))
            return
        }
        if let prepared = outcome.prepared,
           let url = URL(string: prepared.url),
           let account {
            // In the last room one song starts as another ends; two in a row mean there is room again.
            if hold != nil {
                startsSinceHold += 1
                if startsSinceHold > 1 { hold = nil }
            }
            var request = URLRequest(url: url)
            request.cachePolicy = .reloadIgnoringLocalCacheData
            prepared.hostHeader.map { request.setValue($0, forHTTPHeaderField: "Host") }
            prepared.authorization.map { request.setValue($0, forHTTPHeaderField: "Authorization") }
            prepared.rangeHeader.map { request.setValue($0, forHTTPHeaderField: "Range") }
            startTask(
                prepared: prepared,
                itemID: DulcetProviderItemID(
                    providerInstanceID: account.providerInstanceID,
                    rawID: prepared.rawId
                ),
                request: request
            )
            return
        }
        if let prepared = outcome.prepared {
            client?.releasePreparedDownload(downloadIdentifier: prepared.downloadIdentifier)
        }
        let targetItemID = fallbackItemID ?? outcome.failedRawId.flatMap { rawID in
            account.map { DulcetProviderItemID(providerInstanceID: $0.providerInstanceID, rawID: rawID) }
        }
        if outcome.terminalState == "downloaded", let targetItemID {
            missingFileRawIDs.remove(targetItemID.rawID)
            pendingMissingNoticeRawIDs.remove(targetItemID.rawID)
            stoppedNoticeRawIDs.remove(targetItemID.rawID)
            publish(.downloaded, for: targetItemID)
            fillMixes()
            refreshArtworkBudget()
            fetchCover(of: targetItemID.rawID, allowOnCellular: !allowAutomaticDownloadsOnCurrentNetwork)
            scheduleDownloadedAssetsSync()
            scheduleNextDownload()
            return
        }
        if let targetItemID {
            publish(
                outcome.retryExhausted
                    ? .failed
                    : (outcome.terminalState.flatMap(DulcetDownloadState.init(rawValue:))
                        ?? (outcome.errorKind == nil ? .queued : .failed)),
                for: targetItemID
            )
            if outcome.retryExhausted {
                notifyDownloadStopped(rawID: targetItemID.rawID)
            }
        }
        startsSinceHold = 0
        hold = outcome.terminalState == "waitingForSpace" ? .deviceFull
            : outcome.errorKind == "diskBudgetExceeded" ? .accountLimit : nil
        if outcome.retryExhausted {
            scheduleNextDownload()
        } else if hold == .deviceFull {
            // The system says nothing when room appears; look again now and then.
            scheduleRetry(at: Date().downloadWallClockMilliseconds + 60_000)
        } else {
            scheduleRetry(at: outcome.retryNotBeforeWallClock?.int64Value)
        }
    }

    /// One reading serves the songs handed over in the next two seconds; what they take is counted
    /// by the core.
    private var recentFreeSpace: DulcetDownloadFreeSpace? {
        freeSpace.flatMap { $0.readAt.duration(to: .now) < .seconds(2) ? $0.value : nil }
    }

    /// Where the system says what it can spare, that is the only limit; our own stands in where it doesn't.
    private func accountLimit(_ space: DulcetDownloadFreeSpace) -> Int64 {
        #if DEBUG
        if defaults.integer(forKey: "dulcet-debug-disk-budget-mb") > 0 { return diskBudgetBytes }
        #endif
        return space.isSystemAnswer ? .max : diskBudgetBytes
    }

    /// Off the main thread: the system may take a quarter of a second to answer.
    private func readFreeSpaceThenSchedule() {
        guard freeSpaceRead == nil else { return }
        let root = downloadRootURL
        freeSpaceRead = Task { @MainActor [weak self] in
            let value = await Task.detached(priority: .utility) { DulcetDownloadFreeSpace.read(at: root) }.value
            guard let self else { return }
            freeSpace = (value, .now)
            freeSpaceRead = nil
            scheduleNextDownload()
            finishBackgroundEventsIfReady()
        }
    }

    private func waitingForRouteReport(_ base: String?) -> Bool {
        guard let base, routeReports[base] != nil else { return false }
        waitingForReport.insert(base)
        return true
    }

    private func scheduleNextDownload() {
        guard reconciled, !awaitingInitialMembership, remoteEligible, networkReachable, !identityRejected, validatingDeliveries.isEmpty,
              pendingAutomaticDownloadsEnabled == nil, queuePrepareOperation == nil, let client else { return }
        if client.serverNotBefore > Date().downloadWallClockMilliseconds {
            scheduleRetry(at: client.serverNotBefore)
            return
        }
        if !routeReports.isEmpty, waitingForRouteReport(client.selectedDownloadRoute) { return }
        guard let freeSpace = recentFreeSpace else { return readFreeSpaceThenSchedule() }
        // The core takes off the whole size of a song on its way; what has arrived is already gone
        // from the free space.
        let arrived = knownTasks.values.reduce(Int64(0)) { $1.state == .running ? $0 + max(0, $1.countOfBytesReceived) : $0 }
        let generation = reconciliationGeneration
        scheduleAfterPreparation = false
        let operation = client.prepareNextDownload(
            wallClockMilliseconds: Date().downloadWallClockMilliseconds,
            diskBudgetBytes: accountLimit(freeSpace),
            unknownLengthReservationBytes: unknownLengthReservationBytes,
            allowAutomaticDownloads: true,
            requireMeteredOverride: !allowAutomaticDownloadsOnCurrentNetwork && !hasWiFiStagingCapacity,
            prioritizeMeteredOverride: !allowAutomaticDownloadsOnCurrentNetwork,
            automaticFreeBytes: freeSpace.automatic.addingClamped(arrived),
            requestedFreeBytes: freeSpace.requested.addingClamped(arrived)
        ) { [weak self] outcome in
            Task { @MainActor [weak self] in
                guard let self, generation == reconciliationGeneration else { return }
                let deliver = { @MainActor [weak self] in
                    guard let self, generation == reconciliationGeneration else { return }
                    queuePrepareOperation = nil
                    defer { finishBackgroundEventsIfReady() }
                    let wakeAgain = scheduleAfterPreparation
                    scheduleAfterPreparation = false
                    handlePreparationOutcome(outcome, fallbackItemID: nil)
                    if outcome.prepared == nil { flushPendingMissingNotice(); fillMixes() }
                    if wakeAgain || (outcome.terminalState == "waitingForWiFi" && allowAutomaticDownloadsOnCurrentNetwork) {
                        scheduleNextDownload()
                    }
                }
                if outcome.prepared != nil, let preparedDownloadDelivery { preparedDownloadDelivery(deliver) }
                else { deliver() }
            }
        }
        queuePrepareOperation = operation
    }

    private func scheduleRetry(at boundary: Int64?) {
        guard canDownload else { return }
        if reconciled, !hasPendingDelivery, client?.nextDownloadWork() == Int64.max {
            cancelRetry()
            return
        }
        let now = Date().downloadWallClockMilliseconds
        let wait = client?.serverNotBefore ?? 0
        let current = retryNotBeforeWallClock.flatMap { $0 > now ? $0 : nil }
        let boundary = wait > now ? wait : min(current ?? .max, boundary ?? .max)
        guard boundary < Int64.max else { return }
        scheduleServerCheck(at: boundary)
        guard current != boundary else { return }
        retryTask?.cancel()
        retryNotBeforeWallClock = boundary
        let delay = max(0, boundary - now)
        retryTask = Task { @MainActor [weak self] in
            if delay > 0 {
                try? await Task.sleep(for: .milliseconds(delay))
            } else {
                await Task.yield()
            }
            guard !Task.isCancelled, let self, isAppActive || serverCheck == nil else { return }
            wakeDownloads()
        }
    }

    private func scheduleServerCheck(at boundary: Int64) {
        // Room on the phone is nothing the server could tell about.
        guard sessionConfiguration.identifier != nil, hold == nil, let client, let account,
              let url = URL(string: client.serverCheckAddress) else { return }
        let metered = client.canCheckOnCellular(allowAll: automaticDownloadsOnCellular, boundary: boundary)
        let stamp = Self.serverCheckPrefix + "\(client.unavailableAttempts),\(boundary),\(client.requestedNotBefore)"
            + ",\(client.songsFail ? 1 : 0)\n\(account.providerInstanceID)"
        if let serverCheck {
            if serverCheck.taskDescription == stamp, serverCheck.originalRequest?.url == url,
               serverCheck.originalRequest?.httpMethod == "HEAD",
               taskMatchesNetworkPolicy(serverCheck, wifiOnly: !metered) { return }
            serverCheck.cancel()
        }
        var request = URLRequest(url: url, timeoutInterval: 10)
        request.httpMethod = "HEAD"
        request.allowsCellularAccess = metered
        request.allowsExpensiveNetworkAccess = metered
        request.allowsConstrainedNetworkAccess = metered
        let task = session.downloadTask(with: request)
        task.taskDescription = stamp
        task.earliestBeginDate = Date(timeIntervalSince1970: Double(boundary) / 1000)
        serverCheck = task
        task.resume()
    }

    private func restoreServerWait(_ task: URLSessionTask) -> Int64? {
        guard let stamp = task.taskDescription, let client else { return nil }
        let parts = stamp.dropFirst(Self.serverCheckPrefix.count).split(separator: "\n", maxSplits: 1)
        guard parts.count == 2, String(parts[1]) == account?.providerInstanceID else { return nil }
        let fields = parts[0].split(separator: ",")
        guard let first = fields.first, let attempts = Int32(first) else { return nil }
        let boundary = fields.count == 4 ? Int64(fields[1]) : task.earliestBeginDate?.downloadWallClockMilliseconds
        let requested = fields.count == 4 ? Int64(fields[2]) : 0
        client.restoreServerWait(attempts: attempts, notBefore: boundary ?? 0, requested: requested ?? 0,
                                 songsFail: fields.last == "1" && fields.count == 4)
        return boundary
    }

    private func cancelRetry() {
        serverCheck?.cancel()
        serverCheck = nil
        retryTask?.cancel()
        retryTask = nil
        retryNotBeforeWallClock = nil
    }

    private func downloadPart(_ id: String, client: AppleDownloadClient) -> DownloadPart? {
        guard let data = client.downloadPart(downloadIdentifier: id) as Data?,
              let part = try? JSONDecoder().decode(DownloadPart.self, from: data),
              part.server == client.acceptedServerIdentity, part.isValid else { return nil }
        return part
    }

    private func startTask(
        prepared: ApplePreparedDownloadDto,
        itemID: DulcetProviderItemID,
        request: URLRequest
    ) {
        guard let client else { return }
        guard client.serverNotBefore <= Date().downloadWallClockMilliseconds,
              !waitingForRouteReport(prepared.routeBaseUrl), remoteEligible, !identityRejected,
              client.canDispatchDownload(prepared: prepared) else {
            client.releasePreparedDownload(downloadIdentifier: prepared.downloadIdentifier)
            scheduleNextDownload()
            return
        }
        // A secured OS delivery may have promoted while preparation was suspended in identity
        // validation or URL resolution. Its committed bytes win over the stale prepared URL.
        let current = client.status(rawId: itemID.rawID)
        if current.errorKind == nil, ["downloaded", "stale"].contains(current.state) {
            missingFileRawIDs.remove(itemID.rawID)
            pendingMissingNoticeRawIDs.remove(itemID.rawID)
            publish(DulcetDownloadState(rawValue: current.state) ?? .downloaded, for: itemID)
            scheduleNextDownload()
            return
        }
        missingFileRawIDs.remove(itemID.rawID)
        pendingMissingNoticeRawIDs.remove(itemID.rawID)
        guard client.canStartDownload(downloadIdentifier: prepared.downloadIdentifier) else {
            client.releasePreparedDownload(downloadIdentifier: prepared.downloadIdentifier)
            scheduleNextDownload()
            return
        }
        if knownTasks.values.contains(where: { $0.downloadIdentifier == prepared.downloadIdentifier }) {
            pendingRouteStarts[prepared.downloadIdentifier] = (prepared, itemID, request, reconciliationGeneration)
            return
        }
        let wifiOnly = requiresWiFi(prepared.downloadIdentifier)
        guard !wifiOnly || allowAutomaticDownloadsOnCurrentNetwork || hasWiFiStagingCapacity else {
            pauseDownloadForWiFi(identifier: prepared.downloadIdentifier)
            return
        }
        var request = request
        request.allowsCellularAccess = !wifiOnly
        request.allowsExpensiveNetworkAccess = !wifiOnly
        request.allowsConstrainedNetworkAccess = !wifiOnly
        // A transcoded download restarts from byte zero unless the server serves MP3 byte ranges.
        let allowsResume = prepared.allowsResume
        let identifier = prepared.downloadIdentifier
        let part = downloadPart(identifier, client: client)
        let resume = !allowsResume || part != nil ? nil : client.resumeData(
            downloadIdentifier: prepared.downloadIdentifier,
            routeBaseUrl: prepared.routeBaseUrl,
            wallClockMilliseconds: Date().downloadWallClockMilliseconds
        )
        if !allowsResume {
            client.discardResumeData(downloadIdentifier: prepared.downloadIdentifier)
        }
        var resumableTask: URLSessionDownloadTask?
        if let resume, resume.errorKind == nil, let data = resume.data as Data? {
            // It keeps the network limits of the request it was cut from, which the setting may have changed since.
            let candidate = session.downloadTask(withResumeData: data)
            if let address = request.url?.downloadAddressWithoutQuery,
               candidate.originalRequest?.url?.marksDownload == request.url?.marksDownload,
               candidate.originalRequest?.url?.downloadAddressWithoutQuery == address,
               candidate.currentRequest?.url?.downloadAddressWithoutQuery == address,
               taskMatchesNetworkPolicy(candidate, wifiOnly: wifiOnly) {
                resumableTask = candidate
                resumedTaskIdentifiers.insert(candidate.taskIdentifier)
            } else {
                removedTaskIdentifiers.insert(candidate.taskIdentifier)
                candidate.cancel()
                client.discardResumeData(downloadIdentifier: prepared.downloadIdentifier)
            }
        }
        // A system resume request belongs to one address. With several addresses keep completed
        // ranges instead, so every request can be signed for the address in use now.
        if resumableTask == nil, allowsResume, client.hasSeveralDownloadRoutes,
           client.acceptedServerIdentity != nil, !needsWholeDownload.contains(identifier) {
            request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
            request.setValue(DownloadPart.range(after: part), forHTTPHeaderField: "Range")
            request.setValue(part?.tag, forHTTPHeaderField: "If-Range")
        }
        let task = resumableTask ?? session.downloadTask(with: request)
        task.taskDescription = DownloadTaskStamp(
            downloadIdentifier: prepared.downloadIdentifier,
            credentialGeneration: credentialGeneration,
            serverIdentity: client.acceptedServerIdentity,
            routeBaseURL: prepared.routeBaseUrl,
            providerInstanceID: itemID.providerInstanceID
        ).encoded
        knownTasks[task.taskIdentifier] = task
        allowsResumeByTaskIdentifier[task.taskIdentifier] = allowsResume
        routeBasesByTaskIdentifier[task.taskIdentifier] = prepared.routeBaseUrl
        routeGenerationsByTaskIdentifier[task.taskIdentifier] = prepared.routeGeneration
        routeAttemptsByTaskIdentifier[task.taskIdentifier] = prepared.routeAttemptGeneration
        let deliveryToken = UUID()
        latestDeliveryTokens[prepared.downloadIdentifier] = deliveryToken
        deliveryAuthorities[task.taskIdentifier] = DeliveryAuthority(downloadIdentifier: prepared.downloadIdentifier,
            token: deliveryToken, routeBaseURL: prepared.routeBaseUrl, routeGeneration: prepared.routeGeneration)
        publish(status(for: itemID), for: itemID)
        authorizedTaskGenerations[task.taskIdentifier] = reconciliationGeneration
        guard client.canStartDownload(downloadIdentifier: prepared.downloadIdentifier),
              !waitingForRouteReport(prepared.routeBaseUrl),
              client.canDispatchDownload(prepared: prepared) else {
            removedTaskIdentifiers.insert(task.taskIdentifier)
            client.releasePreparedDownload(downloadIdentifier: prepared.downloadIdentifier)
            task.cancel()
            return
        }
        task.resume()
        probe("task-started download=\(prepared.downloadIdentifier) item=\(itemID.rawID)")
        scheduleNextDownload()
    }

    private func handleCompletedDownload(
        task: URLSessionDownloadTask,
        location: URL,
        verifiedResponse: HTTPURLResponse? = nil,
        authorizedGenerationOverride: Int? = nil,
        deliveryAuthorityOverride: DeliveryAuthority? = nil
    ) {
        if removedTaskIdentifiers.contains(task.taskIdentifier) {
            try? FileManager.default.removeItem(at: location)
            return
        }
        let authority = deliveryAuthorityOverride ?? deliveryAuthorities[task.taskIdentifier]
        let authorizedGeneration = authorizedGenerationOverride ?? authorizedTaskGenerations.removeValue(forKey: task.taskIdentifier)
        let response = verifiedResponse ?? task.response as? HTTPURLResponse
        if verifiedResponse == nil, let response, (200 ... 299).contains(response.statusCode),
           response.value(forHTTPHeaderField: "Transfer-Encoding") != nil || response.value(forHTTPHeaderField: "Content-Length") == nil {
            // Background URLSession can call this delegate after EOF between whole chunks.
            // Its decoded file has no framing proof. Discard it and store only the bytes of a
            // new, strictly framed transfer. This is a replacement transfer, never a probe.
            try? FileManager.default.removeItem(at: location)
            completedTaskIdentifiers.insert(task.taskIdentifier)
            verifyFramingAndDownload(task: task, authorizedGeneration: authorizedGeneration, authority: authority)
            return
        }
        guard let secured = secureDownloadedFile(task: task, location: location, response: response,
                                                framingVerified: verifiedResponse != nil, authority: authority) else { return }
        probe(
            "delivered download=\(task.downloadIdentifier ?? "none") "
                + "status=\(secured.statusCode.map(String.init) ?? "none") bytes=\(secured.deliveredFileLength)"
        )
        completedTaskIdentifiers.insert(task.taskIdentifier)
        guard reconciled else {
            waitingDeliveries.insert(secured.identifier)
            return
        }
        let deliver = { @MainActor [weak self] in
            guard let self else { return }
            _ = self.processSecuredDownload(secured, authorizedGeneration: authorizedGeneration)
        }
        if let completedDownloadDelivery { completedDownloadDelivery(deliver) }
        else { deliver() }
    }

    private func cancelFramingVerifications() {
        let sessions = Array(framingVerificationSessions.values)
        framingVerificationSessions = [:]
        pendingFramingDownloads = []
        sessions.forEach { $0.session.invalidateAndCancel() }
        finishBackgroundEventsIfReady()
    }

    private func cancelFramingVerifications(downloadIdentifiers: Set<String>) {
        let tokens = framingVerificationSessions.compactMap { token, transfer in
            downloadIdentifiers.contains(transfer.downloadIdentifier) ? token : nil
        }
        for token in tokens { framingVerificationSessions.removeValue(forKey: token)?.session.invalidateAndCancel() }
        pendingFramingDownloads.removeAll { pending in
            pending.task.downloadIdentifier.map(downloadIdentifiers.contains) == true
        }
        finishBackgroundEventsIfReady()
    }

    private func requeuePendingFramingDownloads() {
        let pending = pendingFramingDownloads
        pendingFramingDownloads = []
        for entry in pending {
            if let identifier = entry.task.downloadIdentifier,
               client?.ownsDownloadTask(downloadIdentifier: identifier) == true {
                pauseDownloadForWiFi(identifier: identifier)
            }
        }
        finishBackgroundEventsIfReady()
    }

    // At suspension only a running transfer or a check entrusted to the system can bring us back.
    private func leaveBackgroundWake() {
        guard sessionConfiguration.identifier != nil, !identityRejected, !signInRefused, hold == nil, let client, serverCheck == nil else { return }
        let pending = hasPendingBackgroundWork || !waitingDeliveries.isEmpty
        if !pending && knownTasks.values.contains(where: { $0.state == .running && $0.downloadIdentifier != nil }) { return }
        let next = pending ? 0 : client.nextDownloadWork()
        guard next < Int64.max else { return }
        scheduleRetry(at: max(next, Date().downloadWallClockMilliseconds + 5_000))
    }

    private func completeBackgroundEvents() {
        leaveBackgroundWake()
        backgroundEventsWaitTask?.cancel()
        backgroundEventsWaitTask = nil
        backgroundEventsDidFinish = false
        if let continuation = backgroundEventsContinuation {
            backgroundEventsContinuation = nil
            continuation.resume()
        } else {
            backgroundEventsFinishedBeforeWait = true
        }
    }

    private func finishBackgroundEventsIfReady() {
        guard backgroundEventsDidFinish, !hasPendingBackgroundWork else { return }
        completeBackgroundEvents()
    }

    private func deferDownloadAfterFramingCutOff(identifier: String) {
        guard let client else { return }
        let count = (framingCutOffCounts[identifier] ?? 0) + 1
        framingCutOffCounts[identifier] = count
        defaults.set(framingCutOffCounts, forKey: Self.framingCutOffCountsKey)
        // Grow from 1 minute up to 1 hour without spending one of the five failure retries.
        let waitMilliseconds = min(Int64(60_000) << min(count - 1, 6), Int64(3_600_000))
        let now = Date().downloadWallClockMilliseconds
        let outcome = client.deferDownloadWithoutRetry(
            downloadIdentifier: identifier,
            waitMilliseconds: waitMilliseconds,
            wallClockMilliseconds: now
        )
        if outcome.state == "queued",
           let rawID = client.fileTarget(downloadIdentifier: identifier).rawId,
           let account {
            let itemID = DulcetProviderItemID(providerInstanceID: account.providerInstanceID, rawID: rawID)
            publish(status(for: itemID), for: itemID)
        }
        notifyDownloadStateChanged()
        scheduleRetry(at: now + waitMilliseconds)
    }

    private func clearFramingCutOffCount(for identifier: String) {
        guard framingCutOffCounts.removeValue(forKey: identifier) != nil else { return }
        if framingCutOffCounts.isEmpty { defaults.removeObject(forKey: Self.framingCutOffCountsKey) }
        else { defaults.set(framingCutOffCounts, forKey: Self.framingCutOffCountsKey) }
    }

    private func clearStoredFramingCutOffCounts() {
        guard !framingCutOffCounts.isEmpty else { return }
        framingCutOffCounts = [:]
        defaults.removeObject(forKey: Self.framingCutOffCountsKey)
    }

    private func clearFramingCutOffWaits(schedule: Bool = true) {
        guard reconciled, let client, !framingCutOffCounts.isEmpty else { return }
        let identifiers = Array(framingCutOffCounts.keys)
        clearStoredFramingCutOffCounts()
        let now = Date().downloadWallClockMilliseconds
        for identifier in identifiers where client.ownsDownloadTask(downloadIdentifier: identifier) {
            _ = client.deferDownloadWithoutRetry(
                downloadIdentifier: identifier,
                waitMilliseconds: 0,
                wallClockMilliseconds: now
            )
        }
        cancelRetry()
        if schedule { scheduleNextDownload() }
    }

    private func pauseFramingVerificationsForBackground() {
        guard !framingVerificationSessions.isEmpty else { return }
        let sessions = Array(framingVerificationSessions.values)
        framingVerificationSessions = [:]
        for transfer in sessions {
            transfer.session.invalidateAndCancel()
            deferDownloadAfterFramingCutOff(identifier: transfer.downloadIdentifier)
        }
        finishBackgroundEventsIfReady()
    }

    private func finishBackgroundEventsAfterFramingTimeout() {
        guard !isAppActive, reconciled, hasActiveFramingVerifications else {
            completeBackgroundEvents()
            return
        }
        let sessions = Array(framingVerificationSessions.values)
        framingVerificationSessions = [:]
        for transfer in sessions {
            transfer.session.invalidateAndCancel()
            deferDownloadAfterFramingCutOff(identifier: transfer.downloadIdentifier)
        }
        requeuePendingFramingDownloads()
        if backgroundEventsDidFinish { completeBackgroundEvents() }
        scheduleNextDownload()
    }

    private func isFramingCutOffInBackground(_ error: Error) -> Bool {
        guard let urlError = error as? URLError else { return false }
        switch urlError.code {
        case .cancelled, .networkConnectionLost, .timedOut, .notConnectedToInternet:
            return backgroundEventsDidFinish && !isAppActive
        default:
            return false
        }
    }

    private func framingVerificationFailed(task: URLSessionDownloadTask, error: Error) {
        completedTaskIdentifiers.remove(task.taskIdentifier)
        if isFramingCutOffInBackground(error), let identifier = task.downloadIdentifier {
            deferDownloadAfterFramingCutOff(identifier: identifier)
            scheduleNextDownload()
            return
        }
        handleTaskCompletion(task: task, error: error)
    }

    private func verifyFramingAndDownload(task: URLSessionDownloadTask, authorizedGeneration: Int?, authority: DeliveryAuthority?) {
        let generation = reconciliationGeneration
        if !reconciled || (!remoteEligible && !identityRejected) {
            // Keep the completed mark so didCompleteWithError does not count this relaunch
            // delivery as an interrupted failure while waiting for remote validation.
            if !reconciled || networkReachable {
                pendingFramingDownloads.append(
                    PendingFramingDownload(task: task, authorizedGeneration: authorizedGeneration, authority: authority)
                )
                beginRemoteValidation()
            } else if let identifier = task.downloadIdentifier,
                      client?.ownsDownloadTask(downloadIdentifier: identifier) == true {
                pauseDownloadForWiFi(identifier: identifier)
            }
            return
        }
        guard !identityRejected, let identifier = task.downloadIdentifier,
              client?.ownsDownloadTask(downloadIdentifier: identifier) == true,
              authorizedGeneration == nil || authorizedGeneration == generation else {
            if !identityRejected, let identifier = task.downloadIdentifier,
               client?.ownsDownloadTask(downloadIdentifier: identifier) == true {
                pauseDownloadForWiFi(identifier: identifier)
                scheduleNextDownload()
            }
            return
        }
        if authorizedGeneration == generation {
            startFramingVerification(task: task, authorizedGeneration: authorizedGeneration, authority: authority)
            return
        }
        // A restored background task proves no current server lineage. Its replacement is new
        // contact, so apply the same identity validation that protects every new download.
        pendingFramingValidations += 1
        validateRemoteAccess { [weak self] valid in
            guard let self else { return }
            self.pendingFramingValidations = max(0, self.pendingFramingValidations - 1)
            defer { self.finishBackgroundEventsIfReady() }
            guard generation == reconciliationGeneration else { return }
            guard valid, remoteEligible, !identityRejected,
                  client?.ownsDownloadTask(downloadIdentifier: identifier) == true else {
                framingVerificationFailed(task: task, error: URLError(.networkConnectionLost))
                return
            }
            startFramingVerification(task: task, authorizedGeneration: generation, authority: authority)
        }
    }

    private func startFramingVerification(task: URLSessionDownloadTask, authorizedGeneration: Int?, authority: DeliveryAuthority?) {
        guard var request = task.originalRequest, let downloadIdentifier = task.downloadIdentifier,
              let address = task.restoredDownloadAddress,
              client?.allowsRestoredRequest(url: address) == true else {
            framingVerificationFailed(task: task, error: URLError(.networkConnectionLost))
            return
        }
        guard client?.canStartDownload(downloadIdentifier: downloadIdentifier) == true else { return }
        if waitingForRouteReport(address) {
            client?.releasePreparedDownload(downloadIdentifier: downloadIdentifier)
            return
        }
        let token = UUID()
        let generation = reconciliationGeneration
        let configuration = URLSessionConfiguration.ephemeral
        configuration.connectionProxyDictionary = sessionConfiguration.connectionProxyDictionary
        configuration.allowsCellularAccess = sessionConfiguration.allowsCellularAccess
        configuration.allowsExpensiveNetworkAccess = sessionConfiguration.allowsExpensiveNetworkAccess
        configuration.allowsConstrainedNetworkAccess = sessionConfiguration.allowsConstrainedNetworkAccess
        DulcetMediaTransport.requireCompleteHTTPBodies(in: configuration)
        configuration.urlCache = nil
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        let verification = URLSession(configuration: configuration,
                                      delegate: FramingDownloadDelegate(owner: self,
                                        routeBaseURL: routeBasesByTaskIdentifier[task.taskIdentifier],
                                        routeGeneration: routeGenerationsByTaskIdentifier[task.taskIdentifier] ?? -1), delegateQueue: .main)
        let wifiOnly = requiresWiFi(downloadIdentifier)
        request.allowsCellularAccess = request.allowsCellularAccess && configuration.allowsCellularAccess && !wifiOnly
        request.allowsExpensiveNetworkAccess = request.allowsExpensiveNetworkAccess && configuration.allowsExpensiveNetworkAccess && !wifiOnly
        request.allowsConstrainedNetworkAccess = request.allowsConstrainedNetworkAccess && configuration.allowsConstrainedNetworkAccess && !wifiOnly
        framingVerificationSessions[token] = FramingVerification(session: verification, downloadIdentifier: downloadIdentifier, wifiOnly: wifiOnly)
        let replacement = verification.downloadTask(with: request) { [weak self] location, response, error in
            MainActor.assumeIsolated {
                guard let self, let transfer = self.framingVerificationSessions.removeValue(forKey: token) else { return }
                defer { self.finishBackgroundEventsIfReady() }
                transfer.session.finishTasksAndInvalidate()
                guard generation == self.reconciliationGeneration else { return }
                guard error == nil, let location, let response = response as? HTTPURLResponse else {
                    self.framingVerificationFailed(task: task, error: error ?? URLError(.networkConnectionLost))
                    return
                }
                self.handleCompletedDownload(task: task, location: location, verifiedResponse: response,
                                        authorizedGenerationOverride: authorizedGeneration, deliveryAuthorityOverride: authority)
            }
        }
        replacement.taskDescription = task.taskDescription
        guard generation == reconciliationGeneration, remoteEligible, !identityRejected,
              let identifier = task.downloadIdentifier, client?.ownsDownloadTask(downloadIdentifier: identifier) == true else {
            framingVerificationSessions.removeValue(forKey: token)?.session.invalidateAndCancel()
            if generation == reconciliationGeneration, !identityRejected,
               client?.ownsDownloadTask(downloadIdentifier: downloadIdentifier) == true {
                pauseDownloadForWiFi(identifier: downloadIdentifier)
                scheduleNextDownload()
            }
            finishBackgroundEventsIfReady()
            return
        }
        if let base = routeBasesByTaskIdentifier[task.taskIdentifier] {
            guard client?.isPreparedRequestCurrent(routeBaseUrl: base,
                routeGeneration: routeGenerationsByTaskIdentifier[task.taskIdentifier] ?? -1) == true else {
                framingVerificationSessions.removeValue(forKey: token)?.session.invalidateAndCancel()
                pauseDownloadForWiFi(identifier: downloadIdentifier)
                scheduleNextDownload()
                finishBackgroundEventsIfReady()
                return
            }
        } else if client?.allowsRestoredRequest(url: address) != true
                    || client?.isRestoredRequestOnCurrentRoute(url: address) != true {
            framingVerificationSessions.removeValue(forKey: token)?.session.invalidateAndCancel()
            pauseDownloadForWiFi(identifier: downloadIdentifier)
            scheduleNextDownload()
            finishBackgroundEventsIfReady()
            return
        }
        replacement.resume()
    }

    @discardableResult
    private func processSecuredDownload(_ secured: DulcetSecuredDownload, authorizedGeneration: Int? = nil) -> Bool {
        guard UUID(uuidString: secured.identifier) != nil, let client else { return false }
        guard let identifier = secured.downloadIdentifier else { return removeSecuredDownload(secured) }
        // Orphan cleanup is local and cannot promote anything, so it remains available offline.
        if client.fileTarget(downloadIdentifier: identifier).errorKind == "unknownDownload" {
            return removeSecuredDownload(secured)
        }
        guard !identityRejected, secured.identityRejected != true else { return false }
        if client.connectionsEnrolled {
            if let latest = latestDeliveryTokens[identifier], latest != secured.deliveryToken {
                return removeSecuredDownload(secured) // A late old completion cannot change the new attempt's row.
            }
            if let rawID = client.fileTarget(downloadIdentifier: identifier).rawId,
               ["downloaded", "stale"].contains(client.status(rawId: rawID).state) {
                return removeSecuredDownload(secured)
            }
            if let token = secured.deliveryToken, latestDeliveryTokens[identifier] == token {
                let routeCurrent = secured.routeBaseURL.flatMap { base in
                    secured.routeGeneration.map {
                        client.isPreparedRequestCurrent(routeBaseUrl: base, routeGeneration: $0)
                    }
                } == true
                // A file that arrived whole across a route switch (such as Wi-Fi to mobile)
                // still belongs to this account if its saved address and identity fit.
                guard routeCurrent || restoredDeliveryFitsAccount(secured, client: client) else {
                    return requeueRefusedSecuredDownload(secured, identifier: identifier)
                }
            } else {
                // Restored across a process restart: keep if its saved address, credentials
                // generation and server identity still fit; otherwise requeue without costing a retry.
                guard restoredDeliveryFitsAccount(secured, client: client) else {
                    return requeueRefusedSecuredDownload(secured, identifier: identifier)
                }
            }
        } else if restoredDeliveryMismatchesAccount(secured, client: client) {
            return requeueRefusedSecuredDownload(secured, identifier: identifier)
        }
        if let status = secured.statusCode, (200 ... 299).contains(status),
           secured.contentLength.flatMap(Int64.init) == nil, secured.framingVerified != true {
            let outcome = client.recordFailure(downloadIdentifier: identifier,
                                               wallClockMilliseconds: Date().downloadWallClockMilliseconds)
            if let rawID = client.fileTarget(downloadIdentifier: identifier).rawId, let account {
                publish(outcome.retryExhausted ? .failed : .interrupted,
                        for: .init(providerInstanceID: account.providerInstanceID, rawID: rawID))
                if outcome.retryExhausted { notifyDownloadStopped(rawID: rawID) }
            }
            _ = removeSecuredDownload(secured)
            if outcome.retryExhausted { scheduleNextDownload() }
            else { scheduleRetry(at: outcome.retryNotBeforeWallClock?.int64Value) }
            return true
        }
        if let authorizedGeneration, authorizedGeneration != reconciliationGeneration { return false }
        // Finishing an already-authorized transfer is local work even when new contact is
        // closed. Restored tasks and inbox metadata never manufacture this in-memory proof.
        if (authorizedGeneration == reconciliationGeneration && client.ownsDownloadTask(downloadIdentifier: identifier)) ||
            canPromoteRestoredDeliveryOffline(secured, identifier: identifier, client: client) {
            let promoted = promoteSecuredDownload(secured)
            if promoted { resumePendingDownloads() }
            return promoted
        }
        waitingDeliveries.insert(secured.identifier)
        guard remoteEligible else { beginRemoteValidation(); return false }
        guard !validatingDeliveries.contains(secured.identifier) else { return false }
        validatingDeliveries.insert(secured.identifier)
        validateRemoteAccess { [weak self] valid in
            guard let self else { return }
            let generation = reconciliationGeneration
            let deliver = { @MainActor [weak self] in
                guard let self, generation == reconciliationGeneration else { return }
                validatingDeliveries.remove(secured.identifier)
                defer { finishBackgroundEventsIfReady() }
                guard valid, !identityRejected else { return }
                waitingDeliveries.remove(secured.identifier)
                _ = promoteSecuredDownload(secured)
                resumePendingDownloads()
            }
            if let securedDownloadValidationDelivery { securedDownloadValidationDelivery(identifier, deliver) }
            else { deliver() }
        }
        return false
    }

    private func requeueRefusedSecuredDownload(_ secured: DulcetSecuredDownload, identifier: String) -> Bool {
        let removed = removeSecuredDownload(secured)
        pauseDownloadForWiFi(identifier: identifier)
        scheduleNextDownload()
        return removed
    }

    private func restoredDeliveryAddress(_ secured: DulcetSecuredDownload) -> String? {
        if let routeBase = secured.routeBaseURL, !routeBase.isEmpty {
            return URL(string: routeBase)?.downloadAddressWithoutQuery
        }
        return secured.requestURL.flatMap { URL(string: $0)?.downloadAddressWithoutQuery }
    }

    private func restoredDeliveryFitsAccount(_ secured: DulcetSecuredDownload, client: AppleDownloadClient) -> Bool {
        guard let address = restoredDeliveryAddress(secured), client.matchesAccountAddress(url: address),
              let recordedGeneration = secured.credentialGeneration, recordedGeneration == credentialGeneration,
              let recordedIdentity = secured.serverIdentity, !recordedIdentity.isEmpty,
              client.acceptedServerIdentity == recordedIdentity else { return false }
        return true
    }

    private func restoredDeliveryMismatchesAccount(_ secured: DulcetSecuredDownload, client: AppleDownloadClient) -> Bool {
        if let address = restoredDeliveryAddress(secured), !client.matchesAccountAddress(url: address) { return true }
        if let recordedGeneration = secured.credentialGeneration, recordedGeneration != credentialGeneration { return true }
        if let recordedIdentity = secured.serverIdentity, !recordedIdentity.isEmpty,
           client.acceptedServerIdentity != recordedIdentity { return true }
        return false
    }

    private func canPromoteRestoredDeliveryOffline(
        _ secured: DulcetSecuredDownload,
        identifier: String,
        client: AppleDownloadClient
    ) -> Bool {
        guard client.ownsDownloadTask(downloadIdentifier: identifier),
              let statusCode = secured.statusCode, (200 ... 299).contains(statusCode),
              let exactLength = secured.exactContentLength, exactLength > 0,
              secured.deliveredFileLength == exactLength,
              restoredDeliveryFitsAccount(secured, client: client),
              client.restoredDownloadMatchesCredentials(
                downloadIdentifier: identifier,
                credentialGeneration: credentialGeneration
              ) else { return false }
        return true
    }

    private func promoteSecuredDownload(_ secured: DulcetSecuredDownload) -> Bool {
        guard UUID(uuidString: secured.identifier) != nil, let client else { return false }
        guard let downloadIdentifier = secured.downloadIdentifier else {
            return removeSecuredDownload(secured)
        }
        let target = client.fileTarget(downloadIdentifier: downloadIdentifier)
        if target.errorKind == "unknownDownload" {
            // The durable row was removed (or belonged to a purged media binding). Only
            // this secured delivery is unowned; persistence failures remain retryable.
            return removeSecuredDownload(secured)
        }
        guard target.errorKind == nil,
              let temporaryFilePath = target.temporaryFilePath,
              let rawID = target.rawId,
              let account else { return false }
        let itemID = DulcetProviderItemID(providerInstanceID: account.providerInstanceID, rawID: rawID)
        let targetURL = URL(fileURLWithPath: temporaryFilePath)
        let payload = secured.payloadURL(in: downloadInboxURL)
        var contentLength = secured.exactContentLength
        if let range = secured.requestedPart, secured.statusCode == 416 || secured.statusCode == 400 ||
            (secured.statusCode == 206 && contentLength == nil) {
            func requestWholeFile() -> Bool {
                needsWholeDownload.insert(downloadIdentifier)
                client.discardResumeData(downloadIdentifier: downloadIdentifier)
                client.releasePreparedDownload(downloadIdentifier: downloadIdentifier)
                return removeSecuredDownload(secured)
            }
            let previous = downloadPart(downloadIdentifier, client: client)
            guard secured.statusCode == 206,
                  let identity = client.acceptedServerIdentity, identity == secured.serverIdentity,
                  let part = DownloadPart.answer(after: previous, request: range, server: identity,
                    tag: secured.entityTag, contentRange: secured.contentRange, length: secured.deliveredFileLength,
                    declared: secured.contentLength),
                  DownloadPart.save(payload, to: targetURL, after: previous) else {
                return requestWholeFile()
            }
            if part.received < part.total {
                guard let data = try? JSONEncoder().encode(part),
                      client.keepDownloadPart(downloadIdentifier: downloadIdentifier, part: data,
                                              receivedBytes: part.received) else { return requestWholeFile() }
                client.releasePreparedDownload(downloadIdentifier: downloadIdentifier)
                return removeSecuredDownload(secured)
            }
            try? FileManager.default.removeItem(at: payload)
            contentLength = part.total
        } else if !DownloadPart.save(payload, to: targetURL, after: nil) {
            return false
        }
        let statusCode = secured.statusCode ?? 0
        let wasMeteredOverride = client.hasMeteredOverride(downloadIdentifier: downloadIdentifier)
        let outcome = client.finishDownload(
            downloadIdentifier: downloadIdentifier,
            statusCode: Int32(statusCode),
            contentType: secured.contentType,
            contentLength: contentLength ?? -1,
            retryAfterMilliseconds: secured.retryAfterMilliseconds,
            wallClockMilliseconds: Date().downloadWallClockMilliseconds
        )
        if !(200 ... 299).contains(statusCode) || (statusCode == 206 && contentLength == nil) {
            try? FileManager.default.removeItem(at: targetURL)
        }
        removeSecuredMetadata(secured)
        if outcome.errorKind == "forbidden", !client.canDownload {
            downloadAccessChanged(false, for: account.providerInstanceID)
        }
        #if DEBUG
        probePromotion(downloadIdentifier: downloadIdentifier, rawID: rawID, state: outcome.state)
        #endif
        let publishedState = outcome.retryExhausted ? DulcetDownloadState.failed : (DulcetDownloadState(rawValue: outcome.state) ?? .failed)
        publish(publishedState, for: itemID)
        if outcome.errorKind == "authentication" { authenticationFailureHandler?() }
        if outcome.retryExhausted {
            notifyDownloadStopped(rawID: rawID)
        } else if publishedState == .downloaded || publishedState == .stale {
            needsWholeDownload.remove(downloadIdentifier)
            clearFramingCutOffCount(for: downloadIdentifier)
            stoppedNoticeRawIDs.remove(rawID)
            fillMixes()
            refreshArtworkBudget()
            fetchCover(of: rawID, allowOnCellular: wasMeteredOverride)
            scheduleDownloadedAssetsSync()
        }
        scheduleNextDownload()
        return true
    }

    private func handleTaskCompletion(task: URLSessionTask, error: Error?) {
        let capturedBase = routeBasesByTaskIdentifier[task.taskIdentifier]
        let capturedGeneration = routeGenerationsByTaskIdentifier[task.taskIdentifier]
        let capturedAttempt = routeAttemptsByTaskIdentifier[task.taskIdentifier]
        let capturedAllowsResume = allowsResumeByTaskIdentifier.removeValue(forKey: task.taskIdentifier)
        authorizedTaskGenerations[task.taskIdentifier] = nil
        deliveryAuthorities[task.taskIdentifier] = nil
        redirectsByTaskIdentifier[task.taskIdentifier] = nil
        knownTasks[task.taskIdentifier] = nil
        routeBasesByTaskIdentifier[task.taskIdentifier] = nil
        routeGenerationsByTaskIdentifier[task.taskIdentifier] = nil
        routeAttemptsByTaskIdentifier[task.taskIdentifier] = nil
        if removedTaskIdentifiers.remove(task.taskIdentifier) != nil {
            resumedTaskIdentifiers.remove(task.taskIdentifier)
            drainPendingRouteStarts()
            scheduleNextDownload()
            return
        }
        if completedTaskIdentifiers.remove(task.taskIdentifier) != nil {
            resumedTaskIdentifiers.remove(task.taskIdentifier)
            drainPendingRouteStarts()
            return
        }
        let end = TransferEnd(task: task, error: error, allowsResume: capturedAllowsResume,
                              base: capturedBase, generation: capturedGeneration, attempt: capturedAttempt)
        guard reconciled else {
            earlyEnds.append(end)
            return
        }
        finishTransfer(end)
    }

    private func finishTransfer(_ end: TransferEnd) {
        guard let error = end.error, Self.isRouteTransportFailure(error), let client,
              let base = end.base, let routeGeneration = end.generation, let attempt = end.attempt, attempt >= 0 else {
            let startsNext = finishInterruptedTask(end)
            drainPendingRouteStarts()
            if startsNext { scheduleNextDownload() }
            return
        }
        // Publishing the interruption can itself wake the scheduler.
        let generation = reconciliationGeneration
        routeReports[base, default: 0] += 1
        if finishInterruptedTask(end) { waitingForReport.insert(base) }
        drainPendingRouteStarts()
        _ = client.startReportRouteFailure(routeBaseUrl: base, routeGeneration: routeGeneration,
            routeAttemptGeneration: attempt) { [weak self] in
            MainActor.assumeIsolated {
                guard let self, generation == self.reconciliationGeneration else { return }
                self.routeReports[base, default: 0] -= 1
                guard self.routeReports[base] == 0 else { return }
                self.routeReports[base] = nil
                defer { self.finishBackgroundEventsIfReady() }
                if self.waitingForReport.remove(base) != nil {
                    if self.queuePrepareOperation != nil { self.scheduleAfterPreparation = true }
                    else { self.scheduleNextDownload() }
                }
            }
        }
    }

    private func discardWaitingStarts(_ identifiers: Set<String>) {
        for identifier in identifiers { pendingRouteStarts[identifier] = nil }
        deferredPreparations.removeAll { $0.outcome.prepared.map { identifiers.contains($0.downloadIdentifier) } == true }
    }

    private func drainPendingRouteStarts() {
        let outstanding = Set(knownTasks.values.compactMap(\.downloadIdentifier))
        let ready = pendingRouteStarts.filter { !outstanding.contains($0.key) }
        for (id, pending) in ready {
            pendingRouteStarts[id] = nil
            guard pending.generation == reconciliationGeneration else { continue }
            startTask(prepared: pending.prepared, itemID: pending.itemID, request: pending.request)
        }
    }

    private static func isRouteTransportFailure(_ error: Error) -> Bool {
        guard let url = error as? URLError else { return false }
        switch url.code {
        case .timedOut, .cannotFindHost, .cannotConnectToHost, .dnsLookupFailed,
             .networkConnectionLost, .notConnectedToInternet, .secureConnectionFailed,
             .serverCertificateHasBadDate, .serverCertificateUntrusted,
             .serverCertificateHasUnknownRoot, .serverCertificateNotYetValid: return true
        default: return false
        }
    }

    /// Saves what a transfer left. True when another one can start: not before a failed address is reported.
    private func finishInterruptedTask(_ end: TransferEnd) -> Bool {
        let task = end.task, error = end.error
        guard let downloadIdentifier = task.downloadIdentifier,
              let client else { return false }
        let canResume = end.allowsResume ?? client.allowsResume(downloadIdentifier: downloadIdentifier)
        probe("task-failed download=\(downloadIdentifier) error=\(error.map { "\(($0 as NSError).domain):\(($0 as NSError).code)" } ?? "none")")
        let target = client.fileTarget(downloadIdentifier: downloadIdentifier)
        guard target.errorKind == nil,
              let rawID = target.rawId,
              let account else { return false }
        let itemID = DulcetProviderItemID(
            providerInstanceID: account.providerInstanceID,
            rawID: rawID
        )
        // What was loaded so far. A resumed download that is cut again brings its data again; one that ends without any
        // had its data refused, and starts anew.
        let loaded = (error as NSError?)?.userInfo[NSURLSessionDownloadTaskResumeData] as? Data
        let stamp = task.downloadTaskStamp
        let routeBaseURL = end.base ?? stamp?.routeBaseURL
        let current = stamp?.credentialGeneration.map { $0 == credentialGeneration } ?? !client.connectionsEnrolled
        let resumeData = canResume && current && task.requestedPart == nil && loaded?.isEmpty == false ? loaded : nil
        let rejectedResumeData = resumedTaskIdentifiers.remove(task.taskIdentifier) != nil && resumeData == nil
        let outcome: AppleDownloadStatusOutcomeDto
        if let urlError = error as? URLError,
           let reason = urlError.networkUnavailableReason,
           reason == .cellular || reason == .expensive || reason == .constrained,
           requiresWiFi(downloadIdentifier) {
            pauseDownloadForWiFi(identifier: downloadIdentifier, resumeData: resumeData, routeBaseURL: routeBaseURL, receivedBytes: task.countOfBytesReceived)
            refreshDownloadNetworkPath?()
            // A task can be refused while the monitor still reports usable Wi-Fi. Retry after
            // a delay in that case so a stale reading cannot spin or permanently hold the row.
            if networkReachable, allowAutomaticDownloadsOnCurrentNetwork {
                scheduleRetry(at: Date().downloadWallClockMilliseconds + 30_000)
            }
            return false
        }
        if end.serverUnavailable {
            outcome = client.recordServerAway(downloadIdentifier: downloadIdentifier, resumeData: resumeData,
                routeBaseUrl: routeBaseURL, receivedBytes: task.countOfBytesReceived,
                wallClockMilliseconds: Date().downloadWallClockMilliseconds)
        } else if rejectedResumeData {
            let rejected = client.rejectResumeData(downloadIdentifier: downloadIdentifier)
            publish(rejected.retryExhausted ? .failed : .queued, for: itemID)
            if rejected.retryExhausted { notifyDownloadStopped(rawID: rawID) }
            return true
        } else {
            outcome = client.recordResumeData(downloadIdentifier: downloadIdentifier, data: resumeData,
                routeBaseUrl: routeBaseURL, receivedBytes: task.countOfBytesReceived,
                wallClockMilliseconds: Date().downloadWallClockMilliseconds)
        }
        publish(outcome.retryExhausted ? .failed : (DulcetDownloadState(rawValue: outcome.state) ?? .interrupted), for: itemID)
        if outcome.retryExhausted { notifyDownloadStopped(rawID: rawID) }
        else { scheduleRetry(at: outcome.retryNotBeforeWallClock?.int64Value) }
        return outcome.state != "queued"
    }

    private var downloadInboxURL: URL {
        downloadRootURL.appendingPathComponent(".incoming", isDirectory: true)
    }

    private struct SecuredInterruption: Codable {
        let downloadIdentifier: String
        let providerInstanceID: String?
        let serverIdentity: String?
        let credentialGeneration: Int64
        let routeBaseURL: String
        let receivedBytes: Int64
        let resumeData: Data?
        let savedAt: Int64
        let serverUnavailable: Bool?
    }

    private func secureEarlyEnds() -> Bool {
        guard earlyEnds.contains(where: { !$0.receiptSaved }) else { return true }
        let inbox = downloadInboxURL
        do {
            try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        } catch {
            return false
        }
        var options: Data.WritingOptions = .atomic
        #if os(iOS)
        options.insert(.completeFileProtectionUntilFirstUserAuthentication)
        #endif
        for index in earlyEnds.indices where !earlyEnds[index].receiptSaved {
            let end = earlyEnds[index]
            guard let stamp = end.task.downloadTaskStamp, let generation = stamp.credentialGeneration,
                  let base = end.base ?? stamp.routeBaseURL,
                  let address = URL(string: base)?.downloadAddressWithoutQuery else { continue }
            let data = (end.error as NSError?)?.userInfo[NSURLSessionDownloadTaskResumeData] as? Data
            let receipt = SecuredInterruption(downloadIdentifier: stamp.downloadIdentifier,
                providerInstanceID: stamp.providerInstanceID ?? account?.providerInstanceID,
                serverIdentity: stamp.serverIdentity, credentialGeneration: generation, routeBaseURL: address,
                receivedBytes: end.task.countOfBytesReceived, resumeData: end.allowsResume == false || end.task.requestedPart != nil ? nil : data,
                savedAt: Date().downloadWallClockMilliseconds, serverUnavailable: end.serverUnavailable)
            // One atomic file keeps opaque credentials out of the delivery metadata and database.
            let file = inbox.appendingPathComponent(UUID().uuidString + ".interruption")
            do {
                try PropertyListEncoder().encode(receipt).write(to: file, options: options)
                earlyEnds[index].receiptSaved = true
            } catch {
                continue
            }
        }
        return earlyEnds.allSatisfy(\.receiptSaved)
    }

    private func restoreInterruptions(interrupted: Set<String>) {
        guard let account, let client, !identityRejected,
              let files = try? FileManager.default.contentsOfDirectory(at: downloadInboxURL,
                  includingPropertiesForKeys: nil) else { return }
        // Live tasks and in-memory ends are outstanding at reconciliation and keep their own results.
        var remaining = interrupted
        let now = Date().downloadWallClockMilliseconds
        for file in files where file.pathExtension == "interruption" {
            guard let bytes = try? Data(contentsOf: file) else { continue }
            guard let receipt = try? PropertyListDecoder().decode(SecuredInterruption.self, from: bytes),
                  remaining.contains(receipt.downloadIdentifier),
                  receipt.savedAt <= now, receipt.savedAt >= now - 7 * 86_400_000,
                  receipt.providerInstanceID.map({ $0 == account.providerInstanceID }) ?? (receipt.serverIdentity != nil),
                  receipt.credentialGeneration == credentialGeneration,
                  receipt.serverIdentity == client.acceptedServerIdentity,
                  !client.connectionsEnrolled || receipt.serverIdentity != nil,
                  client.matchesInterruptedDownload(downloadIdentifier: receipt.downloadIdentifier,
                      credentialGeneration: credentialGeneration, routeBaseUrl: receipt.routeBaseURL) else {
                try? FileManager.default.removeItem(at: file)
                continue
            }
            let id = receipt.downloadIdentifier
            let outcome: AppleDownloadStatusOutcomeDto
            if receipt.serverUnavailable == true {
                outcome = client.recordServerAway(downloadIdentifier: id,
                    resumeData: client.allowsResume(downloadIdentifier: id) ? receipt.resumeData : nil,
                    routeBaseUrl: receipt.routeBaseURL, receivedBytes: receipt.receivedBytes,
                    wallClockMilliseconds: receipt.savedAt)
            } else {
                outcome = client.recordResumeData(downloadIdentifier: id, data: receipt.resumeData,
                    routeBaseUrl: receipt.routeBaseURL, receivedBytes: receipt.receivedBytes,
                    wallClockMilliseconds: receipt.savedAt)
            }
            guard outcome.errorKind == nil else { continue }
            remaining.remove(id)
            try? FileManager.default.removeItem(at: file)
            scheduleRetry(at: outcome.retryNotBeforeWallClock?.int64Value)
        }
    }

    private func secureDownloadedFile(
        task: URLSessionDownloadTask,
        location: URL,
        response: HTTPURLResponse?,
        framingVerified: Bool,
        authority: DeliveryAuthority?
    ) -> DulcetSecuredDownload? {
        let identifier = UUID().uuidString
        let stamp = task.downloadTaskStamp
        let routeBase = (authority?.routeBaseURL ?? stamp?.routeBaseURL)
            .flatMap { URL(string: $0)?.downloadAddressWithoutQuery }
        let secured = DulcetSecuredDownload(
            identifier: identifier,
            downloadIdentifier: stamp?.downloadIdentifier,
            statusCode: response?.statusCode,
            contentType: response?.value(forHTTPHeaderField: "Content-Type"),
            contentLength: response?.value(forHTTPHeaderField: "Content-Length"),
            contentRange: response?.value(forHTTPHeaderField: "Content-Range"),
            retryAfter: response?.value(forHTTPHeaderField: "Retry-After"),
            deliveredFileLength: (
                try? FileManager.default.attributesOfItem(atPath: location.path)[.size] as? NSNumber
            )?.int64Value ?? -1,
            framingVerified: framingVerified,
            routeBaseURL: routeBase,
            routeGeneration: authority?.routeGeneration,
            deliveryToken: authority?.token,
            requestURL: routeBase == nil ? task.originalRequest?.url?.downloadAddressWithoutQuery : nil,
            credentialGeneration: stamp?.credentialGeneration,
            serverIdentity: stamp?.serverIdentity,
            requestedPart: task.requestedPart,
            entityTag: task.requestedPart == nil ? nil : response?.value(forHTTPHeaderField: "ETag")
        )
        do {
            try FileManager.default.createDirectory(
                at: downloadInboxURL,
                withIntermediateDirectories: true
            )
            let payload = secured.payloadURL(in: downloadInboxURL)
            try JSONEncoder().encode(secured).write(
                to: secured.metadataURL(in: downloadInboxURL),
                options: .atomic
            )
            do {
                try FileManager.default.moveItem(at: location, to: payload)
            } catch {
                removeSecuredMetadata(secured)
                throw error
            }
            return secured
        } catch {
            return nil
        }
    }

    func processSecuredDownloads() {
        guard let files = try? FileManager.default.contentsOfDirectory(
            at: downloadInboxURL,
            includingPropertiesForKeys: nil
        ) else { return }
        for metadataURL in files where metadataURL.pathExtension == "json" {
            guard let data = try? Data(contentsOf: metadataURL),
                  var secured = try? JSONDecoder().decode(DulcetSecuredDownload.self, from: data),
                  UUID(uuidString: secured.identifier) != nil,
                  secured.metadataURL(in: downloadInboxURL).lastPathComponent == metadataURL.lastPathComponent else {
                continue
            }
            if let rawURL = secured.requestURL {
                let cleaned = URL(string: rawURL)?.downloadAddressWithoutQuery
                if cleaned != rawURL {
                    secured.requestURL = cleaned
                    if let encoded = try? JSONEncoder().encode(secured) {
                        try? encoded.write(to: metadataURL, options: .atomic)
                    }
                }
            }
            guard FileManager.default.fileExists(
                atPath: secured.payloadURL(in: downloadInboxURL).path
            ) else {
                removeSecuredMetadata(secured)
                continue
            }
            _ = processSecuredDownload(secured)
        }
    }

    private func markPendingDeliveriesRejected() {
        guard let files = try? FileManager.default.contentsOfDirectory(at: downloadInboxURL, includingPropertiesForKeys: nil) else { return }
        for file in files where file.pathExtension == "json" {
            guard let data = try? Data(contentsOf: file), var secured = try? JSONDecoder().decode(DulcetSecuredDownload.self, from: data),
                  let id = secured.downloadIdentifier, client?.ownsDownloadTask(downloadIdentifier: id) == true else { continue }
            secured.identityRejected = true
            if let marked = try? JSONEncoder().encode(secured) { try? marked.write(to: file, options: .atomic) }
        }
    }

    private func removeSecuredDownload(_ secured: DulcetSecuredDownload) -> Bool {
        guard UUID(uuidString: secured.identifier) != nil else { return false }
        do {
            let payload = secured.payloadURL(in: downloadInboxURL)
            if FileManager.default.fileExists(atPath: payload.path) {
                try FileManager.default.removeItem(at: payload)
            }
            // Keep metadata if payload removal fails, so reconciliation can retry cleanup.
            try FileManager.default.removeItem(at: secured.metadataURL(in: downloadInboxURL))
            waitingDeliveries.remove(secured.identifier)
            return true
        } catch {
            return false
        }
    }

    private func removeSecuredMetadata(_ secured: DulcetSecuredDownload) {
        waitingDeliveries.remove(secured.identifier)
        try? FileManager.default.removeItem(at: secured.metadataURL(in: downloadInboxURL))
    }

    private func removeSecuredDownloadInbox(deferFiles: Bool) {
        earlyEnds = []
        waitingDeliveries = []
        finishBackgroundEventsIfReady()
        if !deferFiles { try? FileManager.default.removeItem(at: downloadInboxURL) }
    }

    // The inbox is shared with the next sign-in. Receipts name the download, even after its row has gone.
    nonisolated static func removeRetiredDeliveries(root: String, serverID: String, names: [String]) -> Bool {
        let ids = Set(names.map { String($0.prefix { $0 != "." }) })
        let inbox = URL(fileURLWithPath: root).appendingPathComponent(".incoming", isDirectory: true)
        let manager = FileManager.default
        func remove(_ file: URL) throws {
            do { try manager.removeItem(at: file) }
            catch let error as CocoaError where error.code == .fileNoSuchFile {}
        }
        do {
            for file in try manager.contentsOfDirectory(at: inbox, includingPropertiesForKeys: nil) {
                guard file.pathExtension == "json" || file.pathExtension == "interruption" else { continue }
                guard let data = try? Data(contentsOf: file) else { continue }
                if file.pathExtension == "json" {
                    guard let delivery = try? JSONDecoder().decode(DulcetSecuredDownload.self, from: data),
                          let id = delivery.downloadIdentifier, ids.contains(id), UUID(uuidString: delivery.identifier) != nil,
                          delivery.metadataURL(in: inbox).lastPathComponent == file.lastPathComponent else { continue }
                    try remove(delivery.payloadURL(in: inbox))
                    try remove(file)
                } else {
                    guard let receipt = try? PropertyListDecoder().decode(SecuredInterruption.self, from: data),
                          receipt.providerInstanceID == serverID || ids.contains(receipt.downloadIdentifier) else { continue }
                    try remove(file)
                }
            }
            return true
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile { return true }
        catch { return false }
    }

    func allSessionTasks() async -> [URLSessionTask] {
        await withCheckedContinuation { continuation in
            session.getAllTasks { continuation.resume(returning: $0) }
        }
    }

    private func publish(_ state: DulcetDownloadState, for id: DulcetProviderItemID) {
        if state == .downloaded { refreshArtworkBudget() }
        statusHandler?(id, state)
        notifyDownloadStateChanged(refreshMarks: false)
    }

    /// One line in the handoff proof's marker file, in a DEBUG build with the proof's namespace
    /// active; nothing otherwise.
    private func probe(_ event: @autoclosure () -> String) {
        #if DEBUG
        DulcetDownloadHandoffProbe.record(event())
        #endif
    }

    #if DEBUG
    /// The promoted file as the core will play it: its length and digest, so the proof can hold
    /// them to the bytes the server sends for the same track.
    private func probePromotion(downloadIdentifier: String, rawID: String, state: String) {
        guard DulcetDownloadHandoffProbe.namespace != nil else { return }
        var bytes = "none"
        var digest = "none"
        if let plan = client?.localPlaybackPlan(rawId: rawID).plan,
           let data = FileManager.default.contents(atPath: plan.filePath) {
            bytes = String(data.count)
            digest = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        }
        // The durable row as the core reads it back, not the promotion's own answer.
        let row = client?.status(rawId: rawID).state ?? "none"
        DulcetDownloadHandoffProbe.record(
            "promoted download=\(downloadIdentifier) item=\(rawID) state=\(state) row=\(row) bytes=\(bytes) sha256=\(digest)"
        )
    }

    /// The background session's own tasks, as the system reports them: each task's download
    /// identifier and state, for the proof's outstanding-download witness.
    func debugSessionTasks() async -> [(download: String, state: URLSessionTask.State)] {
        // Before an account is configured the session is not made here: making it would change
        // when the system's events for it are delivered, which is what the proof observes.
        guard client != nil else { return [] }
        return await allSessionTasks().map { ($0.downloadIdentifier ?? "none", $0.state) }
    }
    #endif
}

extension DulcetCoreDownloadController: URLSessionDownloadDelegate, URLSessionTaskDelegate {
    nonisolated func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        MainActor.assumeIsolated { [weak self] in
            guard downloadTask.taskDescription?.hasPrefix(Self.serverCheckPrefix) != true else { return }
            self?.handleCompletedDownload(task: downloadTask, location: location)
        }
    }

    nonisolated func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didCompleteWithError error: Error?
    ) {
        MainActor.assumeIsolated { [weak self] in
            guard let self else { return }
            if task.taskDescription?.hasPrefix(Self.serverCheckPrefix) == true {
                guard (error as? URLError)?.code != .cancelled else { return }
                if !reconciled {
                    restoredServerCheck = task
                } else if task.taskIdentifier == serverCheck?.taskIdentifier {
                    serverCheck = nil
                    // The service itself can refuse a task before its start date.
                    if (retryNotBeforeWallClock ?? 0) <= Date().downloadWallClockMilliseconds { wakeDownloads() }
                }
                return
            }
            handleTaskCompletion(task: task, error: error)
        }
    }

    nonisolated func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
                                totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        ConnectionNetworkEvents.shared.heard()
    }

    nonisolated func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        MainActor.assumeIsolated { [weak self] in
            guard let self else { return }
            probe("finished-events")
            backgroundEventsDidFinish = true
            guard hasPendingBackgroundWork else {
                completeBackgroundEvents()
                return
            }
            guard backgroundEventsWaitTask == nil else { return }
            backgroundEventsWaitTask = Task { @MainActor [weak self] in
                let deadline = ContinuousClock.now.advanced(by: Self.backgroundFramingWaitLimit)
                try? await Task.sleep(until: deadline - .seconds(2), clock: .continuous)
                guard !Task.isCancelled, let self else { return }
                if !self.secureEarlyEnds() {
                    NSLog("Could not save all download interruptions")
                    try? await Task.sleep(until: deadline - .seconds(1), clock: .continuous)
                    guard !Task.isCancelled else { return }
                    if !self.secureEarlyEnds() {
                        NSLog("Download interruption retry failed")
                    }
                }
                try? await Task.sleep(until: deadline, clock: .continuous)
                guard !Task.isCancelled else { return }
                if self.identityValidationOperation != nil || self.queuePrepareOperation != nil {
                    self.client?.serverCheckTimedOut()
                    self.scheduleRetry(at: self.client?.serverNotBefore)
                }
                self.finishBackgroundEventsAfterFramingTimeout()
            }
        }
    }

    nonisolated func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        let completion = DulcetUncheckedSendable(completionHandler)
        MainActor.assumeIsolated { [weak self] in
            guard let self,
                  let sourceURL = response.url,
                  let proposedURL = request.url,
                  let client else {
                completion.value(nil)
                return
            }
            let redirects = redirectsByTaskIdentifier[task.taskIdentifier, default: 0]
            let decision = if let routeBaseURL = routeBasesByTaskIdentifier[task.taskIdentifier] {
                client.evaluateScopedRedirect(routeBaseUrl: routeBaseURL,
                    routeGeneration: routeGenerationsByTaskIdentifier[task.taskIdentifier] ?? -1,
                    sourceUrl: sourceURL.absoluteString, proposedUrl: proposedURL.absoluteString,
                    redirectsAlreadyFollowed: Int32(redirects))
            } else if client.allowsRestoredRequest(url: sourceURL.absoluteString) {
                client.evaluateRestoredRedirect(sourceUrl: sourceURL.absoluteString,
                    proposedUrl: proposedURL.absoluteString, redirectsAlreadyFollowed: Int32(redirects))
            } else {
                client.evaluateScopedRedirect(routeBaseUrl: "", routeGeneration: -1,
                    sourceUrl: sourceURL.absoluteString, proposedUrl: proposedURL.absoluteString,
                    redirectsAlreadyFollowed: Int32(redirects))
            }
            switch decision.kind {
            case "preserve":
                redirectsByTaskIdentifier[task.taskIdentifier] = redirects + 1
                completion.value(request.keepingAuthorization(of: task.originalRequest))
            case "strip":
                let names = Set(decision.queryItemNamesToStrip)
                guard let sanitized = request.removingDownloadQueryItems(named: names) else {
                    completion.value(nil)
                    return
                }
                redirectsByTaskIdentifier[task.taskIdentifier] = redirects + 1
                completion.value(sanitized.keepingAuthorization(of: task.originalRequest))
            default:
                completion.value(nil)
            }
        }
    }

    nonisolated func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        if challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust {
            completionHandler(.performDefaultHandling, nil)
        } else {
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }
}

/// Provenance carried in `URLSessionTask.taskDescription` across process restarts without a schema migration.
private struct DownloadTaskStamp {
    let downloadIdentifier: String
    let credentialGeneration: Int64?
    let serverIdentity: String?
    let routeBaseURL: String?
    var providerInstanceID: String? = nil

    var encoded: String {
        let serverIdentity = serverIdentity ?? ""
        guard let credentialGeneration,
              !downloadIdentifier.contains("\n"), !serverIdentity.contains("\n") else {
            return downloadIdentifier
        }
        if let routeBaseURL, !routeBaseURL.isEmpty, !routeBaseURL.contains("\n") {
            let stamp = "\(downloadIdentifier)\n\(credentialGeneration)\n\(serverIdentity)\n\(routeBaseURL)"
            if let providerInstanceID, !providerInstanceID.contains("\n") { return stamp + "\n" + providerInstanceID }
            return stamp
        }
        return "\(downloadIdentifier)\n\(credentialGeneration)\n\(serverIdentity)"
    }

    static func decode(_ value: String) -> DownloadTaskStamp? {
        guard !value.isEmpty else { return nil }
        let parts = value.split(separator: "\n", maxSplits: 4, omittingEmptySubsequences: false)
        guard let first = parts.first, !first.isEmpty else { return nil }
        if parts.count >= 3, let generation = Int64(parts[1]) {
            let route = parts.count >= 4 && !parts[3].isEmpty ? String(parts[3]) : nil
            return DownloadTaskStamp(
                downloadIdentifier: String(first),
                credentialGeneration: generation,
                serverIdentity: parts[2].isEmpty ? nil : String(parts[2]),
                routeBaseURL: route,
                providerInstanceID: parts.count == 5 ? String(parts[4]) : nil
            )
        }
        return DownloadTaskStamp(
            downloadIdentifier: String(first),
            credentialGeneration: nil,
            serverIdentity: nil,
            routeBaseURL: nil
        )
    }
}

private extension URL {
    var marksDownload: Bool {
        URLComponents(url: self, resolvingAgainstBaseURL: false)?.queryItems?.contains(
            URLQueryItem(name: "dulcetDownload", value: "true")) == true
    }

    /// Keeps scheme, host, port and path only so sign-in parameters never leave memory.
    var downloadAddressWithoutQuery: String? {
        guard var components = URLComponents(url: self, resolvingAgainstBaseURL: false),
              let scheme = components.scheme, !scheme.isEmpty,
              let host = components.host, !host.isEmpty else { return nil }
        components.user = nil
        components.password = nil
        components.query = nil
        components.fragment = nil
        return components.url?.absoluteString
    }
}

private extension URLSessionTask {
    var downloadTaskStamp: DownloadTaskStamp? { taskDescription.flatMap(DownloadTaskStamp.decode) }
    var downloadIdentifier: String? { downloadTaskStamp?.downloadIdentifier }
    var requestedPart: String? {
        guard let range = originalRequest?.value(forHTTPHeaderField: "Range"), !range.hasSuffix("-") else { return nil }
        return range
    }
    var restoredDownloadAddress: String? {
        downloadTaskStamp?.routeBaseURL ?? originalRequest?.url?.downloadAddressWithoutQuery
    }
}

struct DownloadPart: Codable {
    let server: String
    let tag: String
    let total: Int64
    let received: Int64

    var isValid: Bool {
        !server.isEmpty && received > 0 && received <= total &&
            tag.utf8.count >= 2 && tag.first == "\"" && tag.last == "\"" &&
            tag.utf8.dropFirst().dropLast().allSatisfy { $0 == 33 || (35...126).contains($0) }
    }

    static func range(after part: Self?) -> String {
        let start = part?.received ?? 0
        let size: Int64 = part == nil ? 524_288 : 4_194_304
        return "bytes=\(start)-\(min(start.addingClamped(size), part?.total ?? .max) - 1)"
    }

    static func answer(after part: Self?, request: String, server: String, tag: String?,
                       contentRange: String?, length: Int64, declared: String?) -> Self? {
        guard let tag, let contentRange, let total = Int64(contentRange.split(separator: "/").last ?? ""),
              total > 0, length > 0, declared.flatMap(Int64.init) == length,
              request == range(after: part), let requestedEnd = Int64(request.split(separator: "-").last ?? "") else { return nil }
        let start = part?.received ?? 0
        let end = min(total - 1, requestedEnd)
        guard end >= start, end - start + 1 == length, contentRange == "bytes \(start)-\(end)/\(total)" else { return nil }
        if let part, !part.isValid || part.server != server || part.total != total || part.tag != tag { return nil }
        let next = Self(server: server, tag: tag, total: total, received: end + 1)
        return next.isValid ? next : nil
    }

    static func save(_ source: URL, to destination: URL, after previous: Self?) -> Bool {
        do {
            if let previous {
                let file = try FileHandle(forWritingTo: destination)
                defer { try? file.close() }
                guard try file.seekToEnd() == UInt64(previous.received) else { return false }
                try file.write(contentsOf: Data(contentsOf: source, options: .mappedIfSafe))
            } else {
                try FileManager.default.createDirectory(at: destination.deletingLastPathComponent(), withIntermediateDirectories: true)
                if FileManager.default.fileExists(atPath: destination.path) {
                    try FileManager.default.removeItem(at: destination)
                }
                try FileManager.default.moveItem(at: source, to: destination)
            }
            return true
        } catch { return false }
    }
}

private struct DulcetSecuredDownload: Codable {
    let identifier: String
    let downloadIdentifier: String?
    let statusCode: Int?
    let contentType: String?
    let contentLength: String?
    let contentRange: String?
    let retryAfter: String?
    let deliveredFileLength: Int64
    var identityRejected: Bool? = nil
    var framingVerified: Bool? = nil
    var routeBaseURL: String? = nil
    var routeGeneration: Int64? = nil
    var deliveryToken: UUID? = nil
    var requestURL: String? = nil
    var credentialGeneration: Int64? = nil
    var serverIdentity: String? = nil
    var requestedPart: String? = nil
    var entityTag: String? = nil

    func payloadURL(in inbox: URL) -> URL {
        inbox.appendingPathComponent("\(identifier).download")
    }

    func metadataURL(in inbox: URL) -> URL {
        inbox.appendingPathComponent("\(identifier).json")
    }

    var exactContentLength: Int64? {
        parsedDownloadExactContentLength(
            statusCode: statusCode ?? -1,
            contentRange: contentRange,
            contentLength: contentLength,
            deliveredFileLength: deliveredFileLength
        )
    }

    var retryAfterMilliseconds: Int64 {
        guard let seconds = TimeInterval.parsedRetryAfter(retryAfter, now: Date()) else { return -1 }
        return Int64(exactly: (seconds * 1_000).rounded(.up)) ?? .max
    }
}

private struct DulcetUncheckedSendable<Value>: @unchecked Sendable {
    let value: Value

    init(_ value: Value) {
        self.value = value
    }
}

private extension URLRequest {
    func removingDownloadQueryItems(named names: Set<String>) -> URLRequest? {
        guard let url, var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return nil
        }
        components.queryItems = components.queryItems?.filter { !names.contains($0.name) }
        guard let sanitizedURL = components.url else { return nil }
        var copy = self
        copy.url = sanitizedURL
        return copy
    }
}

extension HTTPURLResponse {
    func downloadExactContentLength(deliveredFileLength: Int64) -> Int64? {
        parsedDownloadExactContentLength(
            statusCode: statusCode,
            contentRange: value(forHTTPHeaderField: "Content-Range"),
            contentLength: value(forHTTPHeaderField: "Content-Length"),
            deliveredFileLength: deliveredFileLength
        )
    }
}

private func parsedDownloadExactContentLength(
    statusCode: Int,
    contentRange: String?,
    contentLength: String?,
    deliveredFileLength: Int64
) -> Int64? {
    if statusCode != 206 {
        guard let contentLength,
              let length = Int64(contentLength.trimmingCharacters(in: .whitespacesAndNewlines)),
              length >= 0 else { return nil }
        return length
    }

    guard let contentRange else { return nil }
    let tokens = contentRange
        .trimmingCharacters(in: .whitespacesAndNewlines)
        .split(whereSeparator: \Character.isWhitespace)
    guard tokens.count == 2, tokens[0].lowercased() == "bytes" else { return nil }
    let rangeAndTotal = tokens[1].split(separator: "/", omittingEmptySubsequences: false)
    guard rangeAndTotal.count == 2,
          rangeAndTotal[1] != "*",
          let total = Int64(rangeAndTotal[1]),
          total == deliveredFileLength else { return nil }
    let bounds = rangeAndTotal[0].split(separator: "-", omittingEmptySubsequences: false)
    guard bounds.count == 2,
          let start = Int64(bounds[0]),
          let end = Int64(bounds[1]),
          start >= 0,
          end >= start,
          end < total else { return nil }
    if let contentLength {
        guard let deliveredRangeLength = Int64(
            contentLength.trimmingCharacters(in: .whitespacesAndNewlines)
        ), deliveredRangeLength == end - start + 1 else { return nil }
    }
    return total
}

private extension Date {
    var downloadWallClockMilliseconds: Int64 {
        Int64((timeIntervalSince1970 * 1_000).rounded())
    }
}

private extension Duration {
    var downloadMilliseconds: Int64 {
        let value = components
        let fractional = Double(value.attoseconds) / 1_000_000_000_000_000
        return max(0, Int64((Double(value.seconds) * 1_000 + fractional).rounded()))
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

#if DEBUG
/// DEBUG ONLY: the instrument of the killed-process download handoff proof (spec §14.5,
/// `docs/download-background-blockers.md`).
///
/// A launch argument names a namespace. The app keeps it in its defaults for a quarter of an hour, so a
/// launch nobody passes arguments to -- the system's own relaunch for the background session
/// included -- still has it. While it is active the app keeps its background session, database and
/// downloads apart under that namespace, and appends each step of the download handoff to a marker
/// file the proof reads: the step, the process, an opaque download identifier, an item identifier,
/// byte counts and digests. Never a URL, a query or a credential.
enum DulcetDownloadHandoffProbe {
    static let launchArgument = "-dulcet-debug-download-handoff"
    static let clearArgument = "-dulcet-debug-download-handoff-clear"
    static let dumpArgument = "-dulcet-debug-download-handoff-dump"
    private static let defaultsKey = "com.legitimateapps.dulcet.debug.download-handoff"
    private static let lifetime: TimeInterval = 15 * 60

    /// Resolved once per process, on first use, so the session identifier cannot change under a
    /// running app when the quarter hour runs out.
    static let namespace: String? = resolve(
        arguments: ProcessInfo.processInfo.arguments,
        defaults: .standard,
        now: Date(),
        bundlePath: bundleCopyPath
    )

    /// macOS copies share preferences, so bind the probe to the launched copy. On iOS the
    /// preferences are already isolated by the app's data container. A literal bundle path
    /// there rejected an OS relaunch after an Xcode launch (hosted run 37927554714), making
    /// the replacement select the ordinary session instead of the outstanding probe session.
    private static var bundleCopyPath: String? {
        #if os(macOS)
        Bundle.main.bundlePath
        #else
        nil
        #endif
    }

    /// `nil` means the app's data container supplies the preferences isolation (iOS).
    /// A path keeps separately launched macOS copies from taking one another's namespace.
    static func resolve(arguments: [String], defaults: UserDefaults, now: Date, bundlePath: String?) -> String? {
        var dumpedNamespace: String?
        if let index = arguments.firstIndex(of: dumpArgument),
           arguments.indices.contains(index + 1), isValid(arguments[index + 1]) {
            dumpedNamespace = arguments[index + 1]
            logMarkers(namespace: arguments[index + 1])
        }
        if arguments.contains(clearArgument) {
            // Cleanup is the last launch even after a failed proof. Preserve the previous
            // process's trail in the xcresult's app/system log before removing its namespace.
            if let previous = defaults.dictionary(forKey: defaultsKey)?["namespace"] as? String,
               isValid(previous), previous != dumpedNamespace {
                logMarkers(namespace: previous)
            }
            defaults.removeObject(forKey: defaultsKey)
        }
        if let index = arguments.firstIndex(of: launchArgument),
           arguments.indices.contains(index + 1),
           isValid(arguments[index + 1]) {
            defaults.set(
                [
                    "namespace": arguments[index + 1],
                    "expires": now.addingTimeInterval(lifetime).timeIntervalSince1970,
                    "bundle": bundlePath ?? "app-container",
                ],
                forKey: defaultsKey
            )
        }
        let stored = defaults.dictionary(forKey: defaultsKey)
        // This runs even when the probe is inactive: otherwise the replacement that selected
        // the ordinary session leaves no evidence of why it rejected the probe's namespace.
        // Booleans only; bundle paths, defaults values and launch arguments are never logged.
        let harness = arguments.contains(launchArgument)
        let cleared = arguments.contains(clearArgument)
        let bundleMatches = bundlePath.map { stored?["bundle"] as? String == $0 } ?? true
        func diagnostic(_ result: String) {
            NSLog("%@", "DULCET HANDOFF resolution harness=\(harness) cleared=\(cleared)"
                  + " stored=\(stored != nil) bundle-match=\(bundleMatches) result=\(result)")
        }
        guard let stored,
              let namespace = stored["namespace"] as? String,
              let expires = stored["expires"] as? Double,
              isValid(namespace) else {
            diagnostic(stored == nil ? "missing" : "invalid-record")
            return nil
        }
        guard bundleMatches else {
            diagnostic("bundle-mismatch")
            return nil
        }
        guard now.timeIntervalSince1970 < expires else {
            diagnostic("expired")
            defaults.removeObject(forKey: defaultsKey)
            return nil
        }
        diagnostic("active")
        return namespace
    }

    /// The marker writer admits only public-safe proof fields (never URLs or credentials).
    /// Log the trail independently of `namespace`, which cleanup is about to clear and which
    /// a failed replacement may never have resolved in the first place.
    private static func logMarkers(namespace: String) {
        guard let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
        else { return }
        let file = support.appendingPathComponent("Dulcet/DebugDownloadHandoff/\(namespace)/markers.log")
        guard let text = try? String(contentsOf: file, encoding: .utf8) else { return }
        for line in text.split(separator: "\n") {
            NSLog("%@", "DULCET HANDOFF marker \(line)")
        }
    }

    static func isValid(_ namespace: String) -> Bool {
        (1 ... 48).contains(namespace.count)
            && namespace.unicodeScalars.allSatisfy {
                CharacterSet.alphanumerics.contains($0) && $0.isASCII || $0 == "-"
            }
    }

    /// `Application Support/Dulcet/DebugDownloadHandoff/<namespace>`, or nil when inactive.
    static var directoryURL: URL? {
        guard let namespace,
              let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
        else { return nil }
        return support
            .appendingPathComponent("Dulcet", isDirectory: true)
            .appendingPathComponent("DebugDownloadHandoff", isDirectory: true)
            .appendingPathComponent(namespace, isDirectory: true)
    }

    static var markersURL: URL? {
        directoryURL?.appendingPathComponent("markers.log")
    }

    /// Appends `<wall-clock ms> pid=<pid> <event>`; does nothing when inactive.
    static func record(_ event: String) {
        guard let markersURL, let directoryURL else { return }
        let milliseconds = Int64((Date().timeIntervalSince1970 * 1_000).rounded())
        let line = Data("\(milliseconds) pid=\(getpid()) \(event)\n".utf8)
        try? FileManager.default.createDirectory(at: directoryURL, withIntermediateDirectories: true)
        if let handle = try? FileHandle(forWritingTo: markersURL) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: line)
        } else {
            try? line.write(to: markersURL, options: .atomic)
        }
    }

    /// Every line recorded so far.
    static func markers() -> [String] {
        guard let markersURL, let text = try? String(contentsOf: markersURL, encoding: .utf8) else { return [] }
        return text.split(separator: "\n").map(String.init)
    }
}
#endif
#endif
