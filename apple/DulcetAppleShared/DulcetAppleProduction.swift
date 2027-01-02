import DulcetCore
import DulcetKit
import Foundation
import ImageIO
import Network
import Observation
#if os(iOS) || os(tvOS)
import UIKit
#endif

/// Shared production account composition for every native Apple shell.
@MainActor
enum DulcetAppleProduction {
    static func makePresentationStore() -> DulcetPresentationStore {
        #if os(macOS)
        return makeMacComposition().store
        #elseif os(iOS)
        return makeIOSComposition().store
        #elseif os(tvOS)
        return makeTVComposition().store
        #else
        let credentialStore = DulcetKeychainCredentialStore()
        let downloads: (any DulcetDownloadControlling)? = nil
        return makeStore(credentialStore: credentialStore, downloads: downloads)
        #endif
    }

    /// Builds up to 2026-12 let the system keep the server's answers, with the sign-in in their addresses. The files go
    /// once, before anything connects: emptying the cache instead would leave its rows readable in the file.
    private static func removeStoredAnswers() {
        let done = "dulcet.storedAnswersRemoved"
        guard !UserDefaults.standard.bool(forKey: done), let bundle = Bundle.main.bundleIdentifier,
              let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first else { return }
        let folder = caches.appendingPathComponent(bundle, isDirectory: true)
        let left = ["Cache.db", "Cache.db-wal", "Cache.db-shm", "fsCachedData"].map(folder.appendingPathComponent).filter {
            try? FileManager.default.removeItem(at: $0)
            return FileManager.default.fileExists(atPath: $0.path)
        }
        if left.isEmpty { UserDefaults.standard.set(true, forKey: done) }
    }

    #if os(macOS)
    static func makeMacComposition() -> DulcetMacProductionComposition {
        removeStoredAnswers()
        let credentialStore: any DulcetProviderInstanceCredentialStoring
        #if DEBUG
        // The handoff proof runs this app ad hoc signed, without the entitlement the
        // data-protection Keychain needs, and its relaunch must find the account it connected.
        credentialStore = DulcetDebugHandoffCredentialStore.whenProbing() ?? DulcetKeychainCredentialStore()
        #else
        credentialStore = DulcetKeychainCredentialStore()
        #endif
        let downloads = DulcetCoreDownloadController.production()
        return DulcetMacProductionComposition(
            store: makeStore(credentialStore: credentialStore, downloads: downloads),
            downloads: downloads
        )
    }
    #endif

    #if os(iOS)
    static func makeIOSComposition() -> DulcetiOSProductionComposition {
        removeStoredAnswers()
        let credentialStore: any DulcetProviderInstanceCredentialStoring
        #if DEBUG
        credentialStore = DulcetDebugHandoffCredentialStore.whenProbing() ?? DulcetKeychainCredentialStore()
        #else
        credentialStore = DulcetKeychainCredentialStore()
        #endif
        let downloads = DulcetCoreDownloadController.production()
        let artworkFetcher = DulcetCoreArtworkFetcher(databaseName: databaseName)
        let playbackController = DulcetCorePlaybackController(
            databaseName: databaseName,
            downloadController: downloads,
            artworkFetcher: artworkFetcher
        )
        return DulcetiOSProductionComposition(
            store: makeStore(
                credentialStore: credentialStore,
                downloads: downloads,
                playbackController: playbackController,
                artworkFetcher: artworkFetcher
            ),
            downloads: downloads,
            playbackController: playbackController
        )
    }
    #endif

    #if os(tvOS)
    static func makeTVComposition() -> DulcetTVProductionComposition {
        removeStoredAnswers()
        let credentialStore: any DulcetProviderInstanceCredentialStoring
        #if DEBUG
        credentialStore = DulcetDebugHandoffCredentialStore.whenProbing() ?? DulcetKeychainCredentialStore()
        #else
        credentialStore = DulcetKeychainCredentialStore()
        #endif
        let artworkFetcher = DulcetCoreArtworkFetcher(databaseName: databaseName)
        let playbackController = DulcetCorePlaybackController(
            downloadController: nil,
            artworkFetcher: artworkFetcher
        )
        return DulcetTVProductionComposition(
            store: makeStore(
                credentialStore: credentialStore,
                downloads: nil,
                playbackController: playbackController,
                artworkFetcher: artworkFetcher
            ),
            playbackController: playbackController
        )
    }
    #endif

    private static var initialForeground: Bool {
        #if os(iOS) || os(tvOS)
        UIApplication.shared.applicationState != .background
        #else
        true
        #endif
    }

    /// The one database every production component opens, so the reader sees what the
    /// downloads write.
    private static var databaseName: String {
        #if os(macOS) || os(iOS)
        DulcetCoreDownloadController.productionDatabaseName
        #else
        "dulcet.db"
        #endif
    }

    private static func makeStore(
        credentialStore: any DulcetProviderInstanceCredentialStoring,
        downloads: (any DulcetDownloadControlling)?,
        playbackController: DulcetCorePlaybackController? = nil,
        artworkFetcher: DulcetCoreArtworkFetcher = DulcetCoreArtworkFetcher(databaseName: DulcetAppleProduction.databaseName)
    ) -> DulcetPresentationStore {
        #if os(macOS) || os(iOS)
        if let downloads = downloads as? DulcetCoreDownloadController {
            artworkFetcher.cacheBudgetPlanner = { [weak downloads] serverID, intent in
                await downloads?.artworkCachePlanner(serverID: serverID, intent: intent)
            }
            downloads.reconcileArtworkCache = { [weak artworkFetcher] serverID, intent in
                await artworkFetcher?.reconcileSharedCacheBudget(serverID: serverID, intent: intent)
            }
        }
        #endif
        // One artwork fetcher, and so one disk cache, serves the library grid and the system Now
        // Playing entry: the lock-screen image is usually already cached by the time it is asked.
        //
        // Library and Search read through the library reader (spec §16.18). The committed
        // library browser stays only as the queue-restoration catalog for a queue saved before
        // the reader existed: it reads the local database and sends nothing, and no library sync
        // is started from any screen while the reader holds the account.
        let playbackController = playbackController ?? DulcetCorePlaybackController(
            databaseName: databaseName,
            downloadController: downloads,
            artworkFetcher: artworkFetcher
        )
        // One streaming-quality setting: the settings screen writes it, playback reads it (§12.5).
        let streamingQuality = DulcetCoreStreamingQuality()
        playbackController.streamingQuality = streamingQuality
        #if os(macOS) || os(iOS)
        // One download-quality setting: Settings writes it, new downloads read it (§14.5).
        let downloadQuality = DulcetCoreDownloadQuality()
        (downloads as? DulcetCoreDownloadController)?.downloadQuality = downloadQuality
        #endif
        // One set of listening settings: Settings and Up Next write it, playback reads it.
        let listening = DulcetCoreListeningSettings()
        playbackController.listeningSettings = listening
        // One Dolby Atmos setting: Settings writes it, playback decides each song from it (§29.4).
        let dolbyAtmos = DulcetCoreDolbyAtmos()
        playbackController.dolbyAtmos = dolbyAtmos
        let keychain = credentialStore as? DulcetKeychainCredentialStore
        let downloadRoot = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Dulcet/Downloads", isDirectory: true).path
        keychain?.trackRemovals(hasRows: { old in
            let count = AppleMediaBindingClient.shared.accountRowCount(databaseName: databaseName, providerInstanceId: old)
            return count < 0 ? nil : count > 0
        }, cleanFiles: { old, names in
            let artworkGone = await artworkFetcher.removeRetiredArtwork(serverID: old)
            let downloadsGone = await Task.detached(priority: .utility) {
                let removed = AppleMediaBindingClient.shared.deleteRetiredFiles(downloadRootPath: downloadRoot, names: names)
                #if os(macOS) || os(iOS)
                return DulcetCoreDownloadController.removeRetiredDeliveries(root: downloadRoot, serverID: old, names: names) && removed
                #else
                return removed
                #endif
            }.value
            return artworkGone && downloadsGone
        })
        let connections = DulcetCoreConnectionsManager(databaseName: databaseName, credentialStore: credentialStore)
        _ = connections.restore()
        connections.restoreOtherSavedLater()
        let reachability = DulcetNetworkReachability()
        let librarySession = DulcetLibrarySession(
            factory: DulcetCoreLibraryReaderFactory(
                databaseName: databaseName,
                readsDownloads: downloads != nil,
                downloadRootPath: {
                    #if os(macOS) || os(iOS)
                    (downloads as? DulcetCoreDownloadController)?.downloadRootPath
                    #else
                    nil
                    #endif
                }(),
                artworkFetchGate: artworkFetcher.artworkFetchGate,
                downloadAccessChanged: { id, allowed in
                    #if os(macOS) || os(iOS)
                    (downloads as? DulcetCoreDownloadController)?.downloadAccessChanged(allowed, for: id)
                    #endif
                },
                offlineLibraryHydration: {
                    #if os(macOS) || os(iOS)
                    (downloads as? DulcetCoreDownloadController)?.missingAutomaticDownloadDetails()
                    #else
                    nil
                    #endif
                },
                offlineLibraryChanged: {
                    #if os(macOS) || os(iOS)
                    // Planned off the main thread; reconciles here only when something changed.
                    (downloads as? DulcetCoreDownloadController)?.requestMyLibraryReconcile()
                    #endif
                }
            ),
            reachability: reachability,
            foreground: initialForeground
        )
        librarySession.pageFiles = .production()
        librarySession.wantsPlaybackConnectionRecovery = { [weak playbackController] in
            playbackController?.wantsPlaybackConnectionRecovery == true
        }
        playbackController.onPlaybackTransportRecovery = { [weak librarySession] in
            librarySession?.retryConnectionForPlayback()
        }
        playbackController.onAutoplayTransportRecovery = { [weak librarySession] in
            librarySession?.retryConnectionForAutoplay()
        }
        playbackController.onPlaybackGaveUpOnServer = { [weak librarySession] in
            librarySession?.checkConnectionAfterPlaybackFailure()
        }
        playbackController.isMeteredBackground = { [weak librarySession] in
            librarySession?.isMeteredBackground == true
        }
        reachability.onPlaybackPathChange = { [weak playbackController] reachable, changed in
            if reachable && changed {
                playbackController?.notifyNetworkTopologyChanged()
            }
        }
        playbackController.lookupQueuedTrack = { [weak librarySession] id, completion in
            guard let librarySession, librarySession.mode == .connected,
                  librarySession.account?.providerInstanceID == id.providerInstanceID,
                  let reader = librarySession.reader as? any DulcetLibrarySongLookingUp else { return nil }
            return reader.lookupLibrarySong(.init(providerInstanceId: id.providerInstanceID, type: "song", id: id.rawID)) {
                completion($0?.playableTrack)
            }
        }
        #if os(macOS) || os(iOS)
        if let downloads = downloads as? DulcetCoreDownloadController {
            downloads.automaticDownloadDetailsChanged = { [weak librarySession] in
                (librarySession?.reader as? DulcetCoreLibraryReader)?.warmAutomaticDownloadDetails()
            }
            reachability.onDownloadPathChange = { [weak downloads] reachable, restricted, changed in
                downloads?.networkPathChanged(reachable: reachable, restricted: restricted, topologyChanged: changed)
            }
            downloads.refreshDownloadNetworkPath = { [weak reachability] in
                reachability?.refreshCurrentPath()
            }
            downloads.fetchDownloadedCover = { [weak artworkFetcher] account, key in
                await artworkFetcher?.ensureProtectedArtwork(serverID: account.providerInstanceID, artworkKey: key, account: account)
            }
            downloads.syncDownloadedAssets = { [weak artworkFetcher, weak librarySession, weak downloads] account, targets in
                let serverID = account.providerInstanceID
                let accountAccess = DulcetArtworkAccountAccess(databaseName: databaseName, serverID: serverID)
                var seenArtworkKeys: Set<String> = []
                for target in targets {
                    guard !Task.isCancelled, accountAccess.authorized,
                          downloads?.activeProviderInstanceID == serverID else { return }
                    for candidate in [target.artworkKey, target.trackArtworkKey] {
                        guard !Task.isCancelled, accountAccess.authorized,
                              downloads?.activeProviderInstanceID == serverID else { return }
                        if let key = candidate, !key.isEmpty, seenArtworkKeys.insert(key).inserted {
                            await artworkFetcher?.ensureProtectedArtwork(
                                serverID: serverID,
                                artworkKey: key,
                                account: account
                            )
                        }
                    }
                }
                guard !Task.isCancelled, accountAccess.authorized,
                      downloads?.activeProviderInstanceID == serverID else { return }
                if !seenArtworkKeys.isEmpty {
                    await artworkFetcher?.reconcileSharedCacheBudget(serverID: serverID)
                }
                for target in targets {
                    guard !Task.isCancelled, accountAccess.authorized,
                          downloads?.activeProviderInstanceID == serverID,
                          let lyricsReader = librarySession?.reader as? any DulcetLyricsReading else { return }
                    if artworkFetcher?.hasAttemptedLyricsSync(serverID: serverID, rawID: target.rawID) == true {
                        continue
                    }
                    let request = DulcetLyricsRequest(
                        trackRawID: target.rawID,
                        artist: target.artist,
                        title: target.title
                    )
                    let cached: DulcetLyricsPublication = await withCheckedContinuation { continuation in
                        lyricsReader.readLyrics(request, mode: .cached) { publication in
                            continuation.resume(returning: publication)
                        }
                    }
                    guard !Task.isCancelled, accountAccess.authorized,
                          downloads?.activeProviderInstanceID == serverID else { return }
                    guard case .unavailable = cached.freshness else {
                        artworkFetcher?.markLyricsSyncAttempted(serverID: serverID, rawID: target.rawID)
                        continue
                    }
                    guard let liveLyricsReader = librarySession?.reader as? any DulcetLyricsReading else { return }
                    let _: DulcetLyricsPublication = await withCheckedContinuation { continuation in
                        liveLyricsReader.readLyrics(request, mode: .read) { publication in
                            continuation.resume(returning: publication)
                        }
                    }
                    artworkFetcher?.markLyricsSyncAttempted(serverID: serverID, rawID: target.rawID)
                }
            }
        }
        #endif
        let accountConnector = DulcetCoreAccountConnector()
        let serverSearch = DulcetCoreServerSearch(databaseName: databaseName)
        playbackController.listenSearch = serverSearch
        let accountSource = DulcetAccountDataSource(
            connector: accountConnector,
            credentialStore: credentialStore,
            libraryBrowser: DulcetCoreLibraryBrowser(databaseName: databaseName),
            artworkFetcher: artworkFetcher,
            serverSearch: serverSearch,
            playbackController: playbackController,
            downloadController: downloads,
            providerInstanceIDFactory: {
                UUID().uuidString
            },
            localNetworkAccess: DulcetNetworkLocalNetworkAccessProbe(),
            librarySession: librarySession,
            acceptServerIdentity: { id, identity in
                let accepted = AppleMediaBindingClient.shared.acceptServerIdentity(databaseName: databaseName,
                    providerInstanceId: id, identity: identity)
                if accepted {
                    #if os(tvOS)
                    // tvOS has no download controller to establish the fresh account's
                    // media epoch. Do so before enrollment and the first reader opens.
                    connections.initializeFreshOwnershipIfNeeded(providerInstanceID: id, serverIdentity: identity)
                    #endif
                    connections.enrollCurrentIfNeeded()
                }
                return accepted
            },
            readServerIdentity: { id in
                AppleMediaBindingClient.shared.acceptedServerIdentity(databaseName: databaseName, providerInstanceId: id)
            },
            seedServerIdentity: { id, identity in
                let seeded = AppleMediaBindingClient.shared.seedServerIdentity(databaseName: databaseName, providerInstanceId: id, identity: identity)
                _ = connections.restore()
                return seeded
            },
            readSavedPrincipal: { id in
                AppleMediaBindingClient.shared.savedPrincipal(databaseName: databaseName, providerInstanceId: id)
                    .map { (serverURL: $0.serverUrl, username: $0.username) }
            },
            checkLibrary: { id, savedIdentity, connectedIdentity, request, completion in
                accountConnector.checkLibrary(databaseName: databaseName, providerInstanceID: id,
                    savedIdentity: savedIdentity, connectedIdentity: connectedIdentity, request: request, completion: completion)
            },
            libraryQuestionAnswered: { accountConnector.libraryQuestionAnswered(providerInstanceID: $0) },
            identityPolicy: DulcetAccountIdentityPolicy(samePrincipal: { oldURL, oldUser, newURL, newUser in
                SavedServerPolicy.shared.samePrincipal(savedUrl: oldURL, savedUsername: oldUser,
                    connectedUrl: newURL, confirmedUsername: newUser)
            }, isReplacement: { old, new in
                SavedServerPolicy.shared.isServerReplacement(savedServerIdentity: old, connectedServerIdentity: new)
            }, joinedAddress: { saved, identity, joined in
                DulcetJoinedAddress(rawValue: SavedServerPolicy.shared.joinedAddress(savedUrl: saved.serverURL, savedUsername: saved.username,
                    savedServerIdentity: identity, joinedUrl: joined.serverURL, username: joined.username, deviceKey: joined.password).name) ?? .another
            }),
            countAccountDownloads: { id in
                let count = Int(AppleMediaBindingClient.shared.downloadCount(databaseName: databaseName, providerInstanceId: id))
                return count >= 0 ? count : nil
            },
            countAccountPendingChanges: { id in
                let count = AppleMediaBindingClient.shared.pendingChangeCount(databaseName: databaseName, providerInstanceId: id)
                return count >= 0 ? count : nil
            },
            removeSavedAccountData: { id, beginDeletion in
                @MainActor func begin() -> Int64 {
                    let timeout = beginDeletion()
                    guard timeout > 0, let keychain else { return timeout }
                    guard let names = AppleMediaBindingClient.shared.retiringDownloads(databaseName: databaseName, providerInstanceId: id)
                    else { return 0 }
                    do { try keychain.beginDeletion(id, downloads: names) } catch { return 0 }
                    return timeout
                }
                #if os(macOS) || os(iOS)
                if let downloads = downloads as? DulcetCoreDownloadController {
                    return await downloads.removeSavedAccountData(providerInstanceID: id, deferFiles: keychain != nil, beginDeletion: { begin() })
                }
                #endif
                return AppleMediaBindingClient.shared.removeAccountData(databaseName: databaseName,
                    downloadRootPath: downloadRoot, providerInstanceId: id, timeoutMillis: begin(), deferFiles: keychain != nil)
            },
            prepareSavedServerRoutes: { id in
                connections.restoreSavedServerIfNeeded(id)
            }
        )
        playbackController.loadSystemArtwork = { [weak accountSource] request, completion in
            guard let accountSource else { completion(.unavailable); return nil }
            return accountSource.loadArtwork(request.reference, sizeBucket: request.sizeBucket,
                cachedOnly: request.cachedOnly, completion: completion)
        }
        playbackController.cachedSystemArtwork = { [weak accountSource] reference in
            accountSource?.cachedSystemArtwork(reference)
        }
        accountSource.onArtworkReplaced = { [weak playbackController] in playbackController?.systemArtworkWasReplaced($0) }
        let store = DulcetPresentationStore(source: accountSource)
        playbackController.onRemotePlaybackChoice = { [weak store] in store?.notePlaybackChoice() }
        store.onPendingPlaybackChoice = { [weak playbackController] in playbackController?.stopWaitingForAutoplay() }
        DulcetSystemActions.shared.store = store
        store.keepQueueGoing(in: .standard)
        accountSource.onProtectedDataAvailable = { [weak store] in
            streamingQuality.restorePreference()
            store?.streamingQualitySetting = streamingQuality
            #if os(macOS) || os(iOS)
            downloadQuality.restoreQuality()
            store?.downloadQualitySetting = downloadQuality
            (downloads as? DulcetCoreDownloadController)?.restoreDownloadSettings()
            #endif
            store?.keepQueueGoing(in: .standard)
        }
        DulcetSurfacePublisher.shared.attach(store)
        store.likeCommandDriver = DulcetLikeCommandDriver(store: store)
        store.connectionsManager = connections
        let joining = DulcetJoinModel(serving: DulcetCoreJoining(credentials: credentialStore, connections: connections))
        store.joining = joining
        accountSource.onAccountEnding = { joining.leave() }
        accountSource.onKeyDropped = { joining.end($0) }
        #if os(iOS) || os(macOS)
        store.listenTogether = DulcetListening(player: playbackController) { [weak connections] in connections?.activeServer }
        #endif
        store.streamingQualitySetting = streamingQuality
        #if os(macOS)
        store.playerVolume.apply = { [weak playbackController] in playbackController?.setOutputGain($0) }
        store.songInfo.read = { [weak playbackController] in playbackController?.readSongFile($0, $1) }
        #endif
        #if os(macOS) || os(iOS)
        store.downloadQualitySetting = downloadQuality
        store.support = makeSupport()
        let serverAdmin = DulcetCoreServerAdministration.model(credentialStore: credentialStore)
        store.serverAdmin = serverAdmin
        accountSource.onAccountEnding = { serverAdmin.end(); joining.leave() }
        #endif
        store.listeningSetting = listening
        store.dolbyAtmosSetting = dolbyAtmos
        return store
    }

    #if os(macOS) || os(iOS)
    /// The optional ways to support Dulcet (spec §18.13), already listening for purchases when the
    /// first window opens.
    static func makeSupport() -> DulcetSupportModel {
        let productIDs = DulcetSupportProductIDs(bundleIdentifier: Bundle.main.bundleIdentifier ?? "")
        let support = DulcetSupportModel(
            storefront: DulcetStoreKitStorefront(productIDs: productIDs), productIDs: productIDs
        )
        support.start()
        return support
    }
    #endif
}

#if os(macOS)
@MainActor
struct DulcetMacProductionComposition {
    let store: DulcetPresentationStore
    let downloads: DulcetCoreDownloadController?
}
#endif

#if os(iOS)
@MainActor
struct DulcetiOSProductionComposition {
    let store: DulcetPresentationStore
    let downloads: DulcetCoreDownloadController?
    /// The same controller the store drives, exposed so the shell's debug hooks can observe
    /// scrobble delivery without a presentation field the product never needs.
    let playbackController: DulcetCorePlaybackController
}
#endif

#if os(tvOS)
@MainActor
struct DulcetTVProductionComposition {
    let store: DulcetPresentationStore
    /// The same controller the store drives, exposed for the shell's debug hooks, as on iOS.
    let playbackController: DulcetCorePlaybackController
}
#endif

#if DEBUG
/// Shared by the iPhone, iPad and Apple TV shells.
/// Text the UI proofs read to learn that a scrobble REACHED the server. The threshold is visible
/// in Now Playing; delivery is not, and a proof that returns on the threshold alone lets the test
/// runner kill the app before the request leaves (or before the accumulator, which counts from
/// the first sampled position, has crossed at all). Enabled only by its launch argument.
@Observable
final class DulcetDebugScrobbleDeliveryMarker {
    static let launchArgument = "-dulcet-debug-scrobble-delivery-marker"
    static let accessibilityIdentifier = "dulcet.debug.scrobble-delivery"

    var text = "dulcet-scrobble awaiting-report"

    func record(_ report: DulcetScrobbleDeliveryReport) {
        text = "dulcet-scrobble"
            + " persisted=\(report.submittedPlaysPersisted)"
            + " delivered=\(report.submittedPlaysDelivered)"
            + " pending=\(report.submittedPlaysPending)"
            + " failures=\(report.submittedPlayFailedAttempts)"
            + " now-playing=\(report.nowPlayingSent)"
            + " now-playing-dropped=\(report.nowPlayingDropped)"
            + " refused-dropped=\(report.submittedPlaysRefusedDropped)"
    }
}
#endif

/**
 The library the person sees, and the sync that keeps it durable — deliberately not the same read.

 Opening the library used to wait for a whole `LibrarySync` pass: folders, artists, album pages, a
 `getAlbum` per album, playlists, starred, genres, and a stability re-walk of each stage. At the
 design's target scale that is thousands of requests, and nothing was drawn until the last one
 answered. So `browse` now runs two things at once and publishes whichever is ready:

 - a **preview** from `AppleLibraryBrowseClient`, which is a constant handful of requests and
   carries every field the album grid draws. Track lists arrive per album, on open.
 - the **sync**, unchanged, which commits a generation and then publishes the committed snapshot
   with every track.

 The completion is therefore called **more than once** — the preview first when it wins, then the
 committed snapshot. A preview *failure* is never delivered: only the sync's outcome can put the
 library into an error state, so a preview that cannot reach the server does not flash an error
 over a sync that is still working.
 */
@MainActor
final class DulcetCoreLibraryBrowser: DulcetLibraryBrowsing, DulcetCommittedLibraryBrowsing,
    DulcetAlbumTracksLoading {
    private let client: AppleLibrarySyncClient
    private let databaseName: String
    private let previewClient = AppleLibraryBrowseClient()

    private(set) var startedSyncCount = 0
    private(set) var completedSyncGenerations: [Int64] = []
    private(set) var displayedCommittedGenerations: [Int64] = []
    private(set) var deliveredPreviewCount = 0
    /// `"preview"` / `"committed"`, in delivery order. A test that only checks the committed
    /// result passes whether or not the preview ever ran, which is the whole point of it.
    private(set) var publicationOrder: [String] = []
    /// The album order the preview published, so a proof can require it to match the committed
    /// order rather than leaving the two free to disagree unobserved.
    private(set) var previewAlbumOrder: [String] = []

    init(databaseName: String = "dulcet.db") {
        self.databaseName = databaseName
        client = AppleLibrarySyncClient(
            databaseName: databaseName,
            maximumInFlightPerServer: 4
        )
    }

    func loadAlbumTracks(
        _ request: DulcetLibraryBrowseRequest,
        albumRawID: String,
        completion: @escaping @MainActor (DulcetAlbumTracksOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation {
        let authority = AppleServerIdentityAccess(databaseName: databaseName, providerInstanceId: request.providerInstanceID)
        guard authority.authorized else { completion(.cancelled); return DulcetCompletedLibraryOperation() }
        let operation = previewClient.startAlbumTracks(
            request: request.coreBrowseRequest,
            albumRawId: albumRawID
        ) { outcome in
            guard authority.authorized else { completion(.cancelled); return }
            if let album = outcome.album {
                completion(.loaded(Self.copyAlbum(album).tracks))
                return
            }
            guard let kind = outcome.error?.kind else {
                preconditionFailure("An album track outcome must carry an album or an error")
            }
            if kind == "cancelled" {
                completion(.cancelled)
                return
            }
            completion(.failed(DulcetLibraryFailure(kind: Self.failureKind(kind))))
        }
        return DulcetCoreBrowseOperation(operation: operation)
    }

    func browse(
        _ request: DulcetLibraryBrowseRequest,
        completion: @escaping @MainActor (DulcetLibraryBrowseOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation {
        let authority = AppleServerIdentityAccess(databaseName: databaseName, providerInstanceId: request.providerInstanceID)
        guard authority.authorized else { completion(.cancelled); return DulcetCompletedLibraryOperation() }
        startedSyncCount += 1
        var syncFinished = false
        var previewDelivered = false
        // A preview FAILURE is deliberately dropped: only the sync can put the library into an
        // error state, so a preview that cannot reach the server never flashes an error over a
        // sync that is still working.
        let preview = previewClient.startBrowse(request: request.coreBrowseRequest) {
            [weak self] outcome in
            guard let self, authority.authorized, !syncFinished, let snapshot = outcome.snapshot else { return }
            previewDelivered = true
            self.deliveredPreviewCount += 1
            self.publicationOrder.append("preview")
            let outcome = Self.previewOutcome(snapshot)
            if case let .preview(_, _, albums) = outcome {
                self.previewAlbumOrder = albums.map(\.id.rawID)
            }
            completion(outcome)
        }
        let coreRequest = AppleLibrarySyncRequest(
            providerInstanceId: request.providerInstanceID,
            normalizedBaseUrl: request.normalizedServerURL,
            username: request.username,
            password: request.password,
            allowLocalHttp: request.allowLocalHTTP
        )
        let operation = client.startSync(
            request: coreRequest,
            restart: false,
            progress: { _ in }
        ) { [weak self] outcome in
            guard let self else { return }
            syncFinished = true
            preview.cancel()
            guard authority.authorized else { completion(.cancelled); return }
            if let success = outcome.success {
                self.completedSyncGenerations.append(success.generation)
                self.completeFromCommitted(
                    providerInstanceID: request.providerInstanceID,
                    requiredGeneration: success.generation,
                    fallbackErrorKind: nil,
                    completion: completion
                )
                return
            }
            guard let error = outcome.error else {
                preconditionFailure("A library sync outcome must carry success or a closed error")
            }
            if error.kind == "cancelled" {
                completion(.cancelled)
                return
            }
            // A preview already put a real, live read of this server on screen. Replacing it with
            // "the library could not be loaded" would discard a good result and describe the
            // screen wrongly, so a sync failure only speaks when nothing else can. When the
            // preview failed too, nothing was delivered and the failure is delivered here.
            self.completeFromCommitted(
                providerInstanceID: request.providerInstanceID,
                requiredGeneration: nil,
                fallbackErrorKind: previewDelivered ? nil : error.kind,
                completion: completion
            )
        }
        return DulcetCoreLibraryPairOperation(sync: operation, preview: preview)
    }

    func browseCommitted(
        providerInstanceID: String,
        completion: @escaping @MainActor (DulcetLibraryBrowseOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation {
        completeFromCommitted(
            providerInstanceID: providerInstanceID,
            requiredGeneration: nil,
            fallbackErrorKind: "unreachable",
            completion: completion
        )
        return DulcetCompletedLibraryOperation()
    }

    private func completeFromCommitted(
        providerInstanceID: String,
        requiredGeneration: Int64?,
        fallbackErrorKind: String?,
        completion: @escaping @MainActor (DulcetLibraryBrowseOutcome) -> Void
    ) {
        let outcome = client.readCommitted(providerInstanceId: providerInstanceID)
        if let snapshot = outcome.snapshot,
           snapshot.generation > 0,
           requiredGeneration == nil || snapshot.generation == requiredGeneration {
            displayedCommittedGenerations.append(snapshot.generation)
            publicationOrder.append("committed")
            completion(Self.copyCommitted(snapshot.library))
            return
        }
        guard let errorKind = outcome.error?.kind ?? fallbackErrorKind else {
            // The caller asked for no failure to be reported, because something better is
            // already on screen.
            return
        }
        completion(.failed(DulcetLibraryFailure(kind: Self.failureKind(errorKind))))
    }

    /// A preview is delivered as `.preview`, never as `.loaded`. The distinction is what tells
    /// the caller that this operation will deliver again — so it keeps the handle that cancels
    /// the still-running sync, and does not start the refresh cadence from a first paint.
    /// The albums keep `areTracksLoaded` as the core reported it, so the UI can tell an album
    /// nobody has read from an album with no tracks.
    private static func previewOutcome(
        _ snapshot: AppleLibraryBrowseSnapshotDto
    ) -> DulcetLibraryBrowseOutcome {
        guard case let .loaded(musicFolders, artists, albums) = copyCommitted(snapshot) else {
            preconditionFailure("copyCommitted always produces a loaded outcome")
        }
        // The grid's order is the CLIENT's, not whichever source answered. The server returns
        // `alphabeticalByName` using its own collation; the committed read returns
        // `ORDER BY title COLLATE NOCASE, raw_id` (Library.sq). Left alone the two disagree, and
        // the grid visibly reshuffles under the reader seconds-to-minutes after it paints —
        // OBSERVED, and invisible until something compared them. The preview adopts the
        // committed order so the later publication cannot move anything.
        return .preview(
            musicFolders: musicFolders,
            artists: artists,
            albums: albums.sorted(by: Self.precedesInLibraryOrder)
        )
    }

    /// `title COLLATE NOCASE, raw_id`, which is what `Library.sq` orders the committed read by.
    /// SQLite's NOCASE folds ASCII only, so the fold here is ASCII-only too — a Unicode-aware
    /// fold would silently disagree on exactly the titles that make ordering visible.
    private static func precedesInLibraryOrder(_ left: DulcetAlbum, _ right: DulcetAlbum) -> Bool {
        let leftTitle = asciiCaseFolded(left.title)
        let rightTitle = asciiCaseFolded(right.title)
        if leftTitle != rightTitle { return leftTitle < rightTitle }
        return left.id.rawID < right.id.rawID
    }

    private static func asciiCaseFolded(_ value: String) -> String {
        String(value.unicodeScalars.map { scalar in
            scalar.value >= 65 && scalar.value <= 90
                ? Character(Unicode.Scalar(scalar.value + 32)!)
                : Character(scalar)
        })
    }

    private static func copyCommitted(
        _ snapshot: AppleLibraryBrowseSnapshotDto
    ) -> DulcetLibraryBrowseOutcome {
        .loaded(
            musicFolders: snapshot.musicFolders.map { folder in
                DulcetMusicFolder(
                    id: DulcetProviderItemID(
                        providerInstanceID: folder.providerInstanceId,
                        rawID: folder.rawId
                    ),
                    name: folder.name
                )
            },
            artists: snapshot.artists.map { artist in
                DulcetArtist(
                    id: DulcetProviderItemID(
                        providerInstanceID: artist.providerInstanceId,
                        rawID: artist.rawId
                    ),
                    name: artist.name,
                    mediaSourceID: artist.mediaSourceId
                )
            },
            albums: snapshot.albums.map(copyAlbum)
        )
    }

    /// A kind this build does not know is `.unrecognized`, a generic failure: never a trap, and
    /// never explained as a server Dulcet could not read.
    private static func failureKind(_ coreKind: String) -> DulcetLibraryFailureKind {
        if coreKind == "unsupported" {
            return .capability
        }
        return DulcetLibraryFailureKind(coreKind: coreKind)
    }

    private static func copyAlbum(_ album: AppleLibraryAlbumDto) -> DulcetAlbum {
        DulcetAlbum(
            id: DulcetProviderItemID(
                providerInstanceID: album.providerInstanceId,
                rawID: album.rawId
            ),
            title: album.title,
            credits: album.credits.map(copyCredit),
            year: album.year?.intValue ?? 0,
            duration: .milliseconds(album.durationMilliseconds),
            mediaSourceID: album.mediaSourceId,
            artwork: artwork(
                fallbackSeed: album.rawId,
                providerInstanceID: album.providerInstanceId,
                artworkKey: album.artworkKey
            ),
            tracks: album.tracks.map { copyTrack($0, fallbackArtworkKey: album.artworkKey) },
            trackCount: Int(album.trackCount),
            areTracksLoaded: album.tracksLoaded
        )
    }

    /// One track as the core read it, retaining its album identity for queue policy.
    /// An album's tracks fall back to the album's artwork.
    static func copyTrack(
        _ track: AppleLibraryTrackDto,
        fallbackArtworkKey: String? = nil
    ) -> DulcetTrack {
        DulcetCoreLibraryTrackCopy.track(track, fallbackArtworkKey: fallbackArtworkKey)
    }

    private static func copyCredit(_ credit: AppleLibraryCreditDto) -> DulcetCredit {
        DulcetCoreLibraryTrackCopy.credit(credit)
    }

    private static func artwork(
        fallbackSeed: String,
        providerInstanceID: String,
        artworkKey: String?
    ) -> DulcetArtwork {
        let palettes = DulcetArtworkPalette.allCases
        let index = fallbackSeed.unicodeScalars.reduce(0) {
            ($0 + Int($1.value)) % palettes.count
        }
        return DulcetArtwork(
            seed: fallbackSeed,
            palette: palettes[index],
            remoteReference: artworkKey.map {
                DulcetArtworkReference(serverID: providerInstanceID, artworkKey: $0)
            }
        )
    }
}

/// Deliberately empty: the requirements are this DTO's own property names and types, so the per-kind
/// mapping lives in DulcetKit (`DulcetSearchPage.init(results:counts:)`), where a test reaches it.
/// Retroactive because both sides are imported; DulcetCore cannot see DulcetKit, so it can never
/// declare this conformance itself.
extension AppleSearchPageDto: @retroactive DulcetSearchPageCounts {}

@MainActor
final class DulcetCoreServerSearch: DulcetServerSearching {
    private let client = AppleSearchClient()
    private let databaseName: String
    init(databaseName: String = "dulcet.db") { self.databaseName = databaseName }

    func search(
        _ request: DulcetSearchPageRequest,
        completion: @escaping @MainActor (DulcetSearchPageOutcome) -> Void
    ) -> any DulcetSearchOperation {
        let authority = AppleServerIdentityAccess(databaseName: databaseName, providerInstanceId: request.providerInstanceID)
        guard authority.authorized else { completion(.cancelled); return DulcetCompletedSearchOperation() }
        let coreRequest = AppleSearchPageRequest(
            providerInstanceId: request.providerInstanceID,
            normalizedBaseUrl: request.normalizedServerURL,
            username: request.username,
            password: request.password,
            allowLocalHttp: request.allowLocalHTTP,
            query: request.query,
            artistCount: Int32(request.artistCount),
            artistOffset: Int32(request.artistOffset),
            albumCount: Int32(request.albumCount),
            albumOffset: Int32(request.albumOffset),
            trackCount: Int32(request.trackCount),
            trackOffset: Int32(request.trackOffset)
        )
        let operation = client.startSearch(request: coreRequest, authority: authority) { outcome in
            guard authority.authorized else { completion(.cancelled); return }
            if let page = outcome.page {
                completion(.loaded(DulcetSearchPage(
                    results: page.results.compactMap(Self.copyResult),
                    counts: page
                )))
                return
            }
            guard let error = outcome.error else {
                preconditionFailure("A search outcome must carry a page or a closed error")
            }
            if error.kind == "cancelled" {
                completion(.cancelled)
                return
            }
            completion(.failed(DulcetSearchFailure(kind: DulcetSearchFailureKind(coreKind: error.kind))))
        }
        return DulcetCoreSearchOperation(operation: operation)
    }

    /// Nil for a result type this build does not know: it is left out, never a trap.
    private static func copyResult(_ result: AppleSearchResultItemDto) -> DulcetSearchResult? {
        let kind: DulcetSearchResultKind
        switch result.type {
        case "Track": kind = .track
        case "Album": kind = .album
        case "Artist": kind = .artist
        default: return nil
        }
        let duration = result.durationMilliseconds.map { value in
            Duration.milliseconds(value.int64Value)
        }
        return DulcetSearchResult(
            id: DulcetProviderItemID(
                providerInstanceID: result.providerInstanceId,
                rawID: result.rawId
            ),
            title: result.title,
            kind: kind,
            credits: result.credits.map(copyCredit),
            albumTitle: result.albumTitle,
            year: result.year?.intValue,
            duration: duration,
            mediaSourceID: result.mediaSourceId,
            artwork: artwork(
                fallbackSeed: result.rawId,
                providerInstanceID: result.providerInstanceId,
                artworkKey: result.artworkKey
            ),
            discNumber: result.discNumber?.intValue,
            trackNumber: result.trackNumber?.intValue,
            sourceContainer: result.sourceContainer.flatMap(DulcetAudioContainer.init(coreName:)),
            albumID: result.albumRawId.map { DulcetProviderItemID(providerInstanceID: result.providerInstanceId, rawID: $0) },
            hasAtmosMix: result.atmos,
            trackGainDb: result.trackGainDb?.doubleValue,
            trackPeak: result.trackPeak?.doubleValue
        )
    }

    private static func copyCredit(_ credit: AppleSearchCreditDto) -> DulcetCredit {
        let role: DulcetCreditRole = credit.role == "AlbumArtist" ? .albumArtist : .artist
        let id: DulcetProviderItemID? = if let providerInstanceID = credit.providerInstanceId,
                    let rawID = credit.rawId {
            DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: rawID)
        } else {
            nil
        }
        return DulcetCredit(role: role, name: credit.name, id: id)
    }

    private static func artwork(
        fallbackSeed: String,
        providerInstanceID: String,
        artworkKey: String?
    ) -> DulcetArtwork {
        let palettes = DulcetArtworkPalette.allCases
        let index = fallbackSeed.unicodeScalars.reduce(0) {
            ($0 + Int($1.value)) % palettes.count
        }
        return DulcetArtwork(
            seed: fallbackSeed,
            palette: palettes[index],
            remoteReference: artworkKey.map {
                DulcetArtworkReference(serverID: providerInstanceID, artworkKey: $0)
            }
        )
    }
}

@MainActor
private final class DulcetCoreSearchOperation: DulcetSearchOperation {
    private let operation: any AppleSearchOperation

    init(operation: any AppleSearchOperation) {
        self.operation = operation
    }

    func cancel() {
        operation.cancel()
    }
}

@MainActor
final class DulcetCoreLibraryOperation: DulcetLibraryBrowseOperation {
    private let operation: any AppleLibrarySyncOperation

    init(operation: any AppleLibrarySyncOperation) {
        self.operation = operation
    }

    func cancel() {
        operation.cancel()
    }
}

@MainActor
private final class DulcetCompletedLibraryOperation: DulcetLibraryBrowseOperation {
    func cancel() {}
}

@MainActor
private final class DulcetCompletedSearchOperation: DulcetSearchOperation {
    func cancel() {}
}

@MainActor
private final class DulcetCoreBrowseOperation: DulcetLibraryBrowseOperation {
    private let operation: any AppleLibraryBrowseOperation

    init(operation: any AppleLibraryBrowseOperation) {
        self.operation = operation
    }

    func cancel() {
        operation.cancel()
    }
}

/// One library open is a preview read and a sync. Cancelling it has to reach both, or a cancelled
/// library open keeps a sync running against the server.
@MainActor
private final class DulcetCoreLibraryPairOperation: DulcetLibraryBrowseOperation {
    private let sync: any AppleLibrarySyncOperation
    private let preview: any AppleLibraryBrowseOperation

    init(sync: any AppleLibrarySyncOperation, preview: any AppleLibraryBrowseOperation) {
        self.sync = sync
        self.preview = preview
    }

    func cancel() {
        preview.cancel()
        sync.cancel()
    }
}

private extension DulcetLibraryBrowseRequest {
    var coreBrowseRequest: AppleLibraryBrowseRequest {
        AppleLibraryBrowseRequest(
            providerInstanceId: providerInstanceID,
            normalizedBaseUrl: normalizedServerURL,
            username: username,
            password: password,
            allowLocalHttp: allowLocalHTTP
        )
    }
}

@MainActor
final class DulcetCoreAccountConnector: DulcetAccountConnecting {
    private let client = AppleAccountConnectionClient()

    func connect(
        _ request: DulcetAccountConnectRequest,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        connect(request, savedIdentity: "", typed: true, completion: completion)
    }

    func connectAgain(
        _ request: DulcetAccountConnectRequest,
        savedIdentity: String,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        connect(request, savedIdentity: savedIdentity, typed: false, completion: completion)
    }

    private func connect(
        _ request: DulcetAccountConnectRequest,
        savedIdentity: String,
        typed: Bool,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        let coreRequest = AccountConnectionRequest(
            serverUrl: request.serverURL,
            username: request.username,
            password: request.password,
            allowLocalHttp: request.allowLocalHTTP
        )
        let operation = client.startConnect(request: coreRequest, savedIdentity: savedIdentity, typed: typed) { outcome in
            if let account = outcome.account {
                completion(.connected(DulcetConnectedAccountSummary(
                    serverName: DulcetServerDisplayName.name(
                        serverType: account.serverType, serverURL: account.normalizedBaseUrl
                    ),
                    normalizedServerURL: account.normalizedBaseUrl,
                    canonicalUsername: account.canonicalUsername,
                    serverIdentity: account.serverIdentity,
                    canDownload: account.downloadRole?.boolValue,
                    passwordPrefix: account.passwordPrefix
                )))
                return
            }

            guard let failure = Self.failure(outcome, request: request) else {
                preconditionFailure("A failed account connection must carry its presentation key")
            }
            completion(.failed(failure))
        }
        return DulcetCoreAccountOperation(operation: operation)
    }

    /// Whether the server a saved account's address now answers for still holds its library.
    func checkLibrary(
        databaseName: String,
        providerInstanceID: String,
        savedIdentity: String,
        connectedIdentity: String,
        request: DulcetAccountConnectRequest,
        completion: @escaping @MainActor (DulcetLibraryCheckOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        let operation = client.startLibraryCheck(databaseName: databaseName, providerInstanceId: providerInstanceID,
            savedIdentity: savedIdentity, connectedIdentity: connectedIdentity, request: AccountConnectionRequest(serverUrl: request.serverURL,
                username: request.username, password: request.password, allowLocalHttp: request.allowLocalHTTP)) { outcome in
            if outcome.errorPresentation?.kind == "serverIdentityChanged" { completion(.otherLibrary) }
            else if let failure = Self.failure(outcome, request: request) { completion(.failed(failure)) }
            else { completion(.sameLibrary) }
        }
        return DulcetCoreAccountOperation(operation: operation)
    }

    func libraryQuestionAnswered(providerInstanceID: String) {
        client.libraryQuestionAnswered(providerInstanceId: providerInstanceID)
    }

    private static func failure(_ outcome: AppleAccountConnectOutcome,
                                request: DulcetAccountConnectRequest) -> DulcetAccountFailurePresentation? {
        guard let error = outcome.errorPresentation else { return nil }
        let presentation = DulcetAccountErrorPresenter.presentation(for: DulcetAccountErrorContext(
            kind: DulcetAccountFailureKind(coreKind: error.kind),
            serverName: URL(string: request.serverURL)?.host ?? request.serverURL,
            targetHost: error.targetHost,
            invalidServerURLIsInternationalized: error.invalidServerURLIsInternationalized
        ))
        return DulcetAccountFailurePresentation(
            kind: presentation.kind, serverName: presentation.serverName,
            title: presentation.title, message: presentation.message,
            recovery: presentation.recovery, targetHost: presentation.targetHost,
            automaticRetryFloor: outcome.automaticRetryFloorMilliseconds >= 0
                ? .milliseconds(outcome.automaticRetryFloorMilliseconds) : nil,
            plainHTTPAddress: outcome.plainHttpAddress
        )
    }
}

@MainActor
final class DulcetCoreAccountOperation: DulcetAccountConnectOperation {
    private let operation: any AppleAccountConnectOperation

    init(operation: any AppleAccountConnectOperation) {
        self.operation = operation
    }

    func cancel() {
        operation.cancel()
    }
}

// MARK: - The library reader

/// Makes one `AppleLibraryReaderClient` per account over the app's database.
@MainActor
final class DulcetCoreLibraryReaderFactory: DulcetLibraryReaderMaking {
    private let databaseName: String
    private let readsDownloads: Bool
    private let downloadAccessChanged: @MainActor (String, Bool) -> Void
    private let downloadRootPath: String?
    private let offlineLibraryChanged: @MainActor () -> Void
    private let offlineLibraryHydration: @MainActor () -> AppleOfflineLibraryHydrationDto?
    private let artworkFetchGate: DulcetArtworkFetchGate?

    /// `readsDownloads`: whether this device keeps downloads, so the reader marks a track whose
    /// file is on the device as downloaded and lets it play offline (§14.5). tvOS keeps none.
    init(databaseName: String = "dulcet.db", readsDownloads: Bool = false,
         downloadRootPath: String? = nil, artworkFetchGate: DulcetArtworkFetchGate? = nil,
         downloadAccessChanged: @escaping @MainActor (String, Bool) -> Void = { _, _ in },
         offlineLibraryHydration: @escaping @MainActor () -> AppleOfflineLibraryHydrationDto? = { nil },
         offlineLibraryChanged: @escaping @MainActor () -> Void = {}) {
        self.artworkFetchGate = artworkFetchGate
        self.offlineLibraryHydration = offlineLibraryHydration
        self.databaseName = databaseName
        self.readsDownloads = readsDownloads
        self.downloadAccessChanged = downloadAccessChanged
        self.downloadRootPath = downloadRootPath
        self.offlineLibraryChanged = offlineLibraryChanged
    }

    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading {
        let client = AppleLibraryReaderClient(
            databaseName: databaseName,
            account: AppleLibraryReaderAccount(
                providerInstanceId: account.providerInstanceID,
                normalizedBaseUrl: account.normalizedServerURL,
                username: account.username,
                password: account.password,
                allowLocalHttp: account.allowLocalHTTP
            ),
            foreground: foreground,
            readsDownloads: readsDownloads,
            downloadRootPath: downloadRootPath
        )
        if readsDownloads {
            client.observeDownloadAccess { [downloadAccessChanged, id = account.providerInstanceID] allowed in
                MainActor.assumeIsolated { downloadAccessChanged(id, allowed.boolValue) }
            }
        }
        return DulcetCoreLibraryReader(serverID: account.providerInstanceID, client: client,
            artworkFetchGate: artworkFetchGate, offlineLibraryHydration: offlineLibraryHydration,
            offlineLibraryChanged: offlineLibraryChanged)
    }
}

/// `DulcetLibraryReading` over the core's facade. Each publication is copied field for field into
/// DulcetKit's values, whose initializers own every decision about a word (§7.1). The facade
/// delivers on the main thread; the listeners assert it rather than hop.
@MainActor
final class DulcetCoreLibraryReader: DulcetLibraryReading {
    /// Read by the playlist and lyrics adapters (DulcetCorePlaylistsLyrics.swift).
    let client: AppleLibraryReaderClient
    /// Made on first use, one per reader (DulcetCorePlaylistsLyrics.swift).
    var playlistClient: AppleLibraryPlaylistClient?
    var lyricsClient: AppleLibraryLyricsClient?
    var discoverAdapter: DulcetCoreDiscover?
    let artworkFetchGate: DulcetArtworkFetchGate?
    var myLibraryClient: AppleMyLibraryClient?
    var myLibraryPublication: AppleMyLibraryPublication?
    var myLibraryCoreSubscription: AppleMyLibrarySubscription?
    let myLibraryServerID: String
    let offlineLibraryChanged: @MainActor () -> Void
    let offlineLibraryHydration: @MainActor () -> AppleOfflineLibraryHydrationDto?
    var offlineHydrationOperation: AppleLibraryReaderOperation?
    var attemptedOfflineHydration = Set<String>()
    var automaticMembershipSignature: [String]?

    init(serverID: String, client: AppleLibraryReaderClient, artworkFetchGate: DulcetArtworkFetchGate? = nil,
         offlineLibraryHydration: @escaping @MainActor () -> AppleOfflineLibraryHydrationDto? = { nil },
         offlineLibraryChanged: @escaping @MainActor () -> Void = {}) {
        self.offlineLibraryHydration = offlineLibraryHydration
        self.offlineLibraryChanged = offlineLibraryChanged
        self.myLibraryServerID = serverID
        self.client = client
        self.artworkFetchGate = artworkFetchGate
    }

    func subscribeWindow(
        _ query: DulcetLibraryQuery,
        onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void
    ) -> any DulcetLibraryWindowSubscribing {
        subscribeWindow(query, forCar: false, onPublication: onPublication)
    }

    func subscribeWindow(
        _ query: DulcetLibraryQuery,
        forCar: Bool,
        onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void
    ) -> any DulcetLibraryWindowSubscribing {
        let listener = DulcetCoreWindowListener { [weak self] publication in
            // Reconcile after live metadata changes; local download status publications do not
            // enqueue the whole personal library again.
            if publication.itemsState == .present, publication.freshness == .live {
                self?.offlineLibraryChanged()
                self?.warmAutomaticDownloadDetails()
            }
            onPublication(publication)
        }
        let subscription = client.subscribeLibraryWindow(
            request: Self.request(query),
            forCar: forCar,
            listener: listener
        )
        return DulcetCoreWindowSubscription(subscription: subscription, listener: listener)
    }

    func readOn(
        _ query: DulcetLibraryQuery, after: [String], offset: Int, count: Int, sort: String?, filter: String?,
        completion: @escaping @MainActor (DulcetListRun?) -> Void
    ) {
        _ = client.readOn(
            request: Self.request(query), after: after, offset: Int32(clamping: offset), count: Int32(clamping: count),
            sort: sort, filter: filter
        ) { run in
            let copy = run.map {
                DulcetListRun(items: $0.items.compactMap(Self.copy), passed: $0.passed, nextOffset: Int($0.nextOffset), ends: $0.ends)
            }
            MainActor.assumeIsolated { completion(copy) }
        }
    }

    nonisolated fileprivate static func request(_ query: DulcetLibraryQuery) -> AppleLibraryWindowRequest {
        let fields = query.request
        return AppleLibraryWindowRequest(
            kind: fields.kind,
            rawId: fields.rawID,
            listType: fields.listType,
            genre: fields.genre,
            fromYear: fields.listType == "byYear" ? 9999 : 0,
            toYear: fields.listType == "byYear" ? 1 : 0,
            musicFolderId: nil
        )
    }

    func subscribeSearch(
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> any DulcetLibrarySearchSubscribing {
        subscribeSearch(inMyLibrary: false, onPublication: onPublication)
    }

    func subscribeSearch(
        inMyLibrary: Bool,
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> any DulcetLibrarySearchSubscribing {
        let listener = DulcetCoreSearchListener(handler: onPublication)
        return DulcetCoreSearchSubscription(
            subscription: client.subscribeSearch(inMyLibrary: inMyLibrary, listener: listener),
            listener: listener
        )
    }

    func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool {
        client.setFavourite(kind: target.kind.rawValue, rawId: target.id.rawID, favourite: favourite)
    }

    func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool {
        client.setRating(kind: target.kind.rawValue, rawId: target.id.rawID, rating: Int32(rating))
    }

    func subscribeFavouriteOutcomes(
        _ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        let listener = DulcetCoreOutcomeListener(handler: handler)
        let subscription = client.subscribeFavouriteOutcomes(listener: listener)
        return DulcetCoreReaderCancellable(listener: listener) { subscription.close() }
    }

    func pendingChangeCount(
        completion: @escaping @MainActor (DulcetPendingChanges) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        let operation = client.pendingChangeCount { pending in
            let copy = DulcetPendingChanges(count: pending.count?.int64Value)
            MainActor.assumeIsolated { completion(copy) }
        }
        return DulcetCoreReaderCancellable(listener: nil) { operation.cancel() }
    }

    func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        let operation = client.connect { connection in
            let copy = Self.copy(connection)
            MainActor.assumeIsolated { completion(copy) }
        }
        return DulcetCoreReaderCancellable(listener: nil) { operation.cancel() }
    }

    func expectServer(_ expected: Bool) {
        client.expectServer(expected: expected)
    }

    func observeServerAnswers(_ listener: @escaping @MainActor () -> Void) {
        client.observeServerAnswers { MainActor.assumeIsolated { listener() } }
    }

    func songWaits(_ waits: Bool) {
        client.songWaits(waits: waits)
    }

    func observeServerAway(_ listener: @escaping @MainActor (Bool) -> Void) {
        client.observeServerAway { away in MainActor.assumeIsolated { listener(away.boolValue) } }
    }

    func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        reconnect(onlyCar: false, completion: completion)
    }

    func reconnect(onlyCar: Bool, completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        let operation = client.reconnect(onlyCar: onlyCar) { connection in
            let copy = Self.copy(connection, revalidatesMyLibrary: !onlyCar)
            MainActor.assumeIsolated { completion(copy) }
        }
        return DulcetCoreReaderCancellable(listener: nil) { operation.cancel() }
    }

    func submitPendingChanges(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        let operation = client.submitPendingChanges { connection in
            let copy = Self.copy(connection)
            MainActor.assumeIsolated { completion(copy) }
        }
        return DulcetCoreReaderCancellable(listener: nil) { operation.cancel() }
    }

    func downloadsChanged() {
        // The reader's own `downloadsChanged()` already tells My Library its local set changed
        // (§16.14, round 18): a second publish here made every download event rebuild the
        // snapshot twice.
        client.downloadsChanged()
    }

    func rejectServerIdentity() {
        client.rejectServerIdentity()
    }

    func setOnline(_ reachable: Bool) {
        if reachable { attemptedOfflineHydration = [] }
        client.setOnline(reachable: reachable)
        myLibraryClient?.refreshLocal()
    }

    func networkPathRestored() {
        networkPathRestored(onlyCar: false)
    }

    func networkPathRestored(onlyCar: Bool) {
        attemptedOfflineHydration = []
        client.networkPathRestored(onlyCar: onlyCar)
        myLibraryClient?.refreshLocal()
    }

    func setForeground(_ foreground: Bool) {
        client.setForeground(foreground: foreground)
    }

    func setNetworkConstrained(_ constrained: Bool) {
        client.setNetworkConstrained(constrained: constrained)
    }

    func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable {
        // Only `internalFailure` is a failed build; `closed` and `cancelled` are not, or a reader
        // closed during a swap would be made again.
        let operation = client.setupOutcome { kind in
            let failed = kind == "internalFailure"
            MainActor.assumeIsolated { completion(failed) }
        }
        return DulcetCoreReaderCancellable(listener: nil) { operation.cancel() }
    }

    func close(completion: @escaping @MainActor () -> Void) {
        discoverAdapter?.close()
        discoverAdapter = nil
        client.close {
            MainActor.assumeIsolated { completion() }
        }
    }

    nonisolated static func copy(_ connection: AppleLibraryReaderConnection, revalidatesMyLibrary: Bool = false) -> DulcetReaderConnection {
        DulcetReaderConnection(
            epochKnown: connection.epochKnown,
            serverReportsNoEpoch: connection.serverReportsNoEpoch,
            discardedPendingChanges: connection.discardedPendingChanges,
            errorKind: connection.errorKind,
            revalidatesMyLibrary: revalidatesMyLibrary
        )
    }

    nonisolated static func copy(
        _ publication: AppleLibraryWindowPublication, items: [DulcetReaderItem]? = nil
    ) -> DulcetLibraryWindow {
        DulcetLibraryWindow(
            sequence: Int(publication.sequence),
            freshness: copy(publication.freshness),
            coverage: publication.coverage,
            total: publication.total?.intValue,
            leadingOffset: Int(publication.leadingOffset),
            atEnd: publication.atEnd,
            header: publication.header.flatMap(copy(_:)),
            items: items ?? publication.items.compactMap(copy(_:)),
            itemsState: publication.itemsState,
            order: publication.order,
            anchorRawID: publication.anchorRawId,
            anchorIndex: publication.anchorIndex?.intValue,
            anchorIsChosen: publication.anchorIsChosen,
            songsOrder: publication.songsOrder.map {
                DulcetSongsOrder(shown: $0, choosable: publication.songsSortable, whole: publication.songsWhole,
                                 byServer: publication.songsSortedByServer)
            },
            playlistFolders: publication.playlistFolders.map { tree in
                DulcetPlaylistFolderTree(folders: tree.folders.map { .init(id: $0.id, name: $0.name, parent: $0.parent) }, places: tree.places)
            },
            listOrder: publication.listOrder,
            orders: publication.orders
        )
    }

    nonisolated static func copy(_ freshness: AppleLibraryReaderFreshness) -> DulcetReaderFreshness {
        DulcetReaderFreshness(
            kind: freshness.kind,
            reason: freshness.reason,
            errorKind: freshness.errorKind,
            asOfEpochMillis: freshness.asOfEpochMillis?.int64Value
        )
    }

    nonisolated static func copy(_ item: AppleLibraryReaderItem) -> DulcetReaderItem? {
        DulcetReaderItem(core: item)
    }

    nonisolated static func copy(_ publication: AppleLibrarySearchPublication) -> DulcetReaderSearchPublication {
        // A row the app cannot draw is dropped, so the core's index is carried to the row's place
        // among those kept.
        let coreTop = publication.topResultIndex?.intValue
        var rows: [DulcetReaderSearchRow] = []
        var top: Int?
        for (index, row) in publication.rows.enumerated() {
            guard let copy = DulcetReaderSearchRow(
                kind: row.kind,
                providerInstanceID: row.providerInstanceId,
                rawID: row.rawId,
                title: row.title,
                credits: row.credits.map { (role: $0.role, name: $0.name, rawID: $0.rawId) },
                albumTitle: row.albumTitle,
                year: row.year?.intValue,
                durationMilliseconds: row.durationMilliseconds?.int64Value,
                discNumber: row.discNumber?.intValue,
                trackNumber: row.trackNumber?.intValue,
                sourceContainer: row.sourceContainer,
                mediaSourceID: row.mediaSourceId,
                artworkKey: row.artworkKey,
                source: row.source,
                favourite: row.favourite?.boolValue,
                rating: row.rating?.intValue,
                playability: row.playability,
                albumRawID: row.albumRawId,
                relevanceRank: Int(row.relevanceRank),
                hasAtmosMix: row.atmos,
                trackGainDb: row.trackGainDb?.doubleValue,
                trackPeak: row.trackPeak?.doubleValue,
                lyricLine: row.lyricLine
            ) else { continue }
            if index == coreTop { top = rows.count }
            rows.append(copy)
        }
        return DulcetReaderSearchPublication(
            query: publication.query,
            sequence: Int(publication.sequence),
            scope: DulcetReaderSearchScope(
                scope: publication.scope,
                errorKind: publication.errorKind,
                seen: DulcetReaderSeenCounts(
                    artists: publication.seenArtistCount?.int64Value,
                    albums: publication.seenAlbumCount?.int64Value,
                    tracks: publication.seenTrackCount?.int64Value
                )
            ),
            rows: rows,
            topResultIndex: top,
            serverPending: publication.serverPending
        )
    }
}

// Unchecked: the closure is immutable and entered on the main thread, where the facade delivers
// (spec §16.18); `rows` and `copies` are used only on the reader's thread; the lock guards the rest.
extension DulcetCoreLibraryReader: DulcetStoredPageReading {
    func readStoredPages(_ first: [DulcetLibraryQuery], then second: [DulcetLibraryQuery]) -> (DulcetStoredPages, DulcetStoredPages) {
        let pages = (DulcetStoredPages(first), DulcetStoredPages(second))
        Self.read(first, into: pages.0, then: second, into: pages.1, client: client)
        return pages
    }

    // Not on the main actor, and no closure in here is: each runs on the reader's thread.
    private nonisolated static func read(_ first: [DulcetLibraryQuery], into firstPage: DulcetStoredPages,
                                         then second: [DulcetLibraryQuery], into secondPage: DulcetStoredPages,
                                         client: AppleLibraryReaderClient) {
        read(first, into: firstPage, client: client) {
            firstPage.finish()
            read(second, into: secondPage, client: client) {
                let artists = secondPage.cardArtists
                guard !artists.isEmpty else { return secondPage.finish() }
                secondPage.expect(artists)
                read(artists, into: secondPage, client: client) { secondPage.finish() }
            }
        }
    }

    /// The reader is offline then: each question is answered once, from the device.
    private nonisolated static func read(_ queries: [DulcetLibraryQuery], into pages: DulcetStoredPages,
                                         client: AppleLibraryReaderClient, then next: @escaping () -> Void) {
        for query in queries {
            client.readStoredWindow(request: request(query), listener: DulcetCoreStoredWindowListener { window in
                if pages.take(window, for: query) { next() }
            })
        }
    }
}

private final class DulcetCoreStoredWindowListener: NSObject, AppleLibraryWindowListener, @unchecked Sendable {
    private let handler: (DulcetLibraryWindow) -> Void
    init(handler: @escaping (DulcetLibraryWindow) -> Void) { self.handler = handler }
    func prepareWindowPublication(publication: AppleLibraryWindowPublication) { handler(DulcetCoreLibraryReader.copy(publication)) }
    func onWindowPublication(publication: AppleLibraryWindowPublication) {}
}

private final class DulcetCoreWindowListener: NSObject, AppleLibraryWindowListener, @unchecked Sendable {
    private let handler: @MainActor (DulcetLibraryWindow) -> Void
    /// The last publication's rows and their copies. The core hands out the same object for a row
    /// that did not change, and one of these is held as long as it is compared.
    private var rows: [AppleLibraryReaderItem] = []
    private var copies: [DulcetReaderItem?] = []
    private let lock = NSLock()
    private var prepared: [Int32: DulcetLibraryWindow] = [:]

    init(handler: @escaping @MainActor (DulcetLibraryWindow) -> Void) {
        self.handler = handler
    }

    func prepareWindowPublication(publication: AppleLibraryWindowPublication) {
        let rows = publication.items
        var places: [ObjectIdentifier: Int]?
        let copies = rows.enumerated().map { index, row -> DulcetReaderItem? in
            if index < self.rows.count, self.rows[index] === row { return self.copies[index] }
            if places == nil {
                places = Dictionary(self.rows.enumerated().map { (ObjectIdentifier($1), $0) }, uniquingKeysWith: { first, _ in first })
            }
            return places?[ObjectIdentifier(row)].map { self.copies[$0] } ?? DulcetCoreLibraryReader.copy(row)
        }
        (self.rows, self.copies) = (rows, copies)
        let window = DulcetCoreLibraryReader.copy(publication, items: copies.compactMap { $0 })
        lock.withLock { prepared[publication.sequence] = window }
    }

    func onWindowPublication(publication: AppleLibraryWindowPublication) {
        let window = lock.withLock {
            defer { prepared = prepared.filter { $0.key > publication.sequence } }
            return prepared[publication.sequence]
        } ?? DulcetCoreLibraryReader.copy(publication)
        MainActor.assumeIsolated { handler(window) }
    }
}

private final class DulcetCoreSearchListener: NSObject, AppleLibrarySearchListener, @unchecked Sendable {
    private let handler: @MainActor (DulcetReaderSearchPublication) -> Void
    private let lock = NSLock()
    private var prepared: [Int32: DulcetReaderSearchPublication] = [:]

    init(handler: @escaping @MainActor (DulcetReaderSearchPublication) -> Void) {
        self.handler = handler
    }

    func prepareSearchPublication(publication: AppleLibrarySearchPublication) {
        let copy = DulcetCoreLibraryReader.copy(publication)
        lock.withLock { prepared[publication.sequence] = copy }
    }

    func onSearchPublication(publication: AppleLibrarySearchPublication) {
        // A subscription opened on a closed client gets an empty answer without visiting the reader.
        let copy = lock.withLock { prepared.removeValue(forKey: publication.sequence) }
            ?? DulcetCoreLibraryReader.copy(publication)
        MainActor.assumeIsolated { handler(copy) }
    }
}

private final class DulcetCoreOutcomeListener: NSObject, AppleLibraryFavouriteOutcomeListener, @unchecked Sendable {
    private let handler: @MainActor (DulcetFavouriteOutcome) -> Void

    init(handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void) {
        self.handler = handler
    }

    func onOutcome(outcome: AppleLibraryFavouriteOutcome) {
        let copy = DulcetFavouriteOutcome(
            kind: outcome.kind,
            targetKind: outcome.targetKind,
            rawID: outcome.rawId,
            field: outcome.field,
            errorKind: outcome.errorKind,
            value: outcome.value?.intValue,
            serverValue: outcome.serverValue?.intValue
        )
        MainActor.assumeIsolated { handler(copy) }
    }
}

@MainActor
private final class DulcetCoreWindowSubscription: DulcetLibraryWindowSubscribing {
    private let subscription: AppleLibraryWindowSubscription
    /// Held so the listener lives exactly as long as the subscription the facade delivers to.
    private let listener: DulcetCoreWindowListener

    init(subscription: AppleLibraryWindowSubscription, listener: DulcetCoreWindowListener) {
        self.subscription = subscription
        self.listener = listener
    }

    func loadMore() { subscription.loadMore() }
    func loadBefore() { subscription.loadBefore() }
    func jumpToLetter(_ letter: String) { subscription.jumpToLetter(letter: letter) }
    func jumpToPositions(first: Int, last: Int) {
        subscription.jumpToPositions(first: Int32(clamping: first), last: Int32(clamping: last))
    }
    func setCovered(_ covered: Bool) { subscription.setCovered(value: covered) }
    func setViewport(first: Int, last: Int) {
        subscription.setViewport(first: Int32(clamping: first), last: Int32(clamping: last))
    }
    func close() { subscription.close() }
}

@MainActor
private final class DulcetCoreSearchSubscription: DulcetLibrarySearchSubscribing {
    private let subscription: AppleLibrarySearchSubscription
    private let listener: DulcetCoreSearchListener

    init(subscription: AppleLibrarySearchSubscription, listener: DulcetCoreSearchListener) {
        self.subscription = subscription
        self.listener = listener
    }

    func updateQuery(_ text: String) { subscription.updateQuery(text: text) }
    func refresh() { subscription.refresh() }
    func close() { subscription.close() }
}

@MainActor
private final class DulcetCoreReaderCancellable: DulcetLibraryReaderCancellable {
    private let listener: AnyObject?
    private var action: (() -> Void)?

    init(listener: AnyObject?, action: @escaping () -> Void) {
        self.listener = listener
        self.action = action
    }

    func cancel() {
        action?()
        action = nil
    }
}

/// The system's reachability, forwarded to the reader on every change (§16.14). "Reachable" is
/// the path's own verdict; a constrained or expensive path is Low Data Mode or a metered network,
/// which stops speculative reads (§16.13).
@MainActor
final class DulcetNetworkReachability: DulcetReachabilityMonitoring {
    private var monitor: NWPathMonitor?
    /// The route last reported, not the whole path: an interface the path does not use blinking
    /// beside the one it does is not a change (§16.14, round 18).
    private var previousRoute: DulcetRouteKey?
    private var lastUsableRoute: DulcetRouteKey?
    private var deliverPath: (@Sendable (NWPath) -> Void)?
    var onDownloadPathChange: (@MainActor (Bool, Bool, Bool) -> Void)?
    var onPlaybackPathChange: (@MainActor (Bool, Bool) -> Void)?

    func start(_ handler: @escaping @MainActor (Bool, Bool, Bool) -> Void) {
        stop()
        let monitor = NWPathMonitor()
        let deliver: @Sendable (NWPath) -> Void = { [weak self, weak monitor] path in
#if DEBUG
            let reachable = path.status == .satisfied && Self.debugWord != "none"
            DulcetLowDataMode.isOn = path.isConstrained || Self.debugWord == "low"
#else
            let reachable = path.status == .satisfied
            DulcetLowDataMode.isOn = path.isConstrained
#endif
            let constrained = path.isConstrained || path.isExpensive
            let cellularOnly = path.usesInterfaceType(.cellular) && !path.usesInterfaceType(.wifi) &&
                !path.usesInterfaceType(.wiredEthernet)
            let downloadRestricted = path.isConstrained || path.isExpensive || cellularOnly
            let route = Self.route(of: path)
            let report = Self.describe(path)
            MainActor.assumeIsolated {
                guard let self, let monitor, self.monitor === monitor else { return }
                let changed = self.previousRoute != route
                let handoff = changed && self.previousRoute?.status == .satisfied && reachable
                if changed {
                    self.previousRoute = route
                    if route.status == .satisfied {
                        let isOther = self.lastUsableRoute.map { !route.isSameNetwork(as: $0) } == true
                        self.lastUsableRoute = route
                        if isOther { ConnectionNetworkEvents.shared.networkChanged() } else { ConnectionNetworkEvents.shared.topologyChanged() }
                    } else {
                        ConnectionNetworkEvents.shared.topologyChanged()
                    }
                }
                DulcetReachabilityLog.write("path \(report)")
                self.onDownloadPathChange?(reachable, downloadRestricted, changed)
                self.onPlaybackPathChange?(reachable, changed)
                handler(reachable, constrained, handoff)
            }
        }
        DulcetServerSigns.heard = { ConnectionNetworkEvents.shared.heard() }
        monitor.pathUpdateHandler = deliver
        deliverPath = deliver
        self.monitor = monitor
        monitor.start(queue: .main)
#if DEBUG
        watchDebugCut()
#endif
    }

#if DEBUG
    /// A simulator has its Mac's network, which can't be taken away. With `-dulcet-debug-network-file PATH` there is none
    /// while that file says "none", and it is in Low Data Mode while it says "low".
    private nonisolated static var debugWord: String? {
        guard let path = UserDefaults.standard.string(forKey: "dulcet-debug-network-file") else { return nil }
        return (try? String(contentsOfFile: path, encoding: .utf8))?.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func watchDebugCut() {
        guard UserDefaults.standard.string(forKey: "dulcet-debug-network-file") != nil else { return }
        Task { [weak self, weak monitor] in
            var word = Self.debugWord
            while let self, let monitor, self.monitor === monitor {
                if Self.debugWord != word {
                    word = Self.debugWord
                    previousRoute = nil
                    refreshCurrentPath()
                }
                try? await Task.sleep(for: .milliseconds(300))
            }
        }
    }
#endif

    func refreshCurrentPath() {
        if let monitor { deliverPath?(monitor.currentPath) }
    }

    func stop() {
        monitor?.cancel()
        monitor = nil
        deliverPath = nil
    }

    /// The path in words for the log: its status, why it is unsatisfied, and the kinds of
    /// interface it uses — never an address or a name.
    private nonisolated static func describe(_ path: NWPath) -> String {
        let status: String
        switch path.status {
        case .satisfied: status = "satisfied"
        case .unsatisfied: status = "unsatisfied"
        case .requiresConnection: status = "requiresConnection"
        @unknown default: status = "unknown"
        }
        var words = ["status=\(status)"]
        if path.status != .satisfied {
            let reason: String
            switch path.unsatisfiedReason {
            case .notAvailable: reason = "notAvailable"
            case .cellularDenied: reason = "cellularDenied"
            case .wifiDenied: reason = "wifiDenied"
            case .localNetworkDenied: reason = "localNetworkDenied"
            case .vpnInactive: reason = "vpnInactive"
            @unknown default: reason = "other"
            }
            words.append("reason=\(reason)")
        }
        let kinds: [(NWInterface.InterfaceType, String)] = [
            (.wifi, "wifi"), (.wiredEthernet, "wired"), (.cellular, "cellular"), (.loopback, "loopback"), (.other, "other"),
        ]
        let used = kinds.filter { path.usesInterfaceType($0.0) }.map(\.1)
        words.append("interfaces=\(used.isEmpty ? "none" : used.joined(separator: ","))")
        words.append("constrained=\(path.isConstrained) expensive=\(path.isExpensive)")
        return words.joined(separator: " ")
    }

    /// The route of a path as a comparable key (§16.14). Only what the path uses, plus its
    /// gateways: the cellular interface that blinks beside working Wi-Fi is not part of it.
    private nonisolated static func route(of path: NWPath) -> DulcetRouteKey {
        DulcetRouteKey(path: path)
    }
}


/// Owns route metadata only. The keychain account and every ownership DTO retain their saved URL.
@MainActor
final class DulcetCoreConnectionsManager: DulcetAccountConnectionsManaging {
    private let databaseName: String
    private let credentialStore: any DulcetProviderInstanceCredentialStoring
    private let client: AppleConnectionsClient
    private var operation: (any ApplePlaybackWireOperation)?
    private let localAccess = DulcetConnectionAccessPresentation()
    private var selectionObserver: (id: UUID, changed: @MainActor () -> Void)?
    private var restoredServerIDs: Set<String> = []
    private var backgroundRestoreTask: Task<Void, Never>?
    init(databaseName: String, credentialStore: any DulcetProviderInstanceCredentialStoring) {
        self.databaseName = databaseName; self.credentialStore = credentialStore
        client = AppleConnectionsClient(databaseName: databaseName)
    }
    private func saved() -> (String, DulcetAccountConnectRequest, String)? {
        guard let request = try? credentialStore.load(), let id = credentialStore.providerInstanceID else { return nil }
        let identity = AppleMediaBindingClient.shared.acceptedServerIdentity(databaseName: databaseName, providerInstanceId: id)
            ?? (credentialStore as? any DulcetSavedServerCredentialStoring)?.serverIdentity ?? ""
        return (id, request, identity)
    }
    /// The active account's server as it names itself; empty for a server that has no name of its own.
    var activeServer: (providerInstanceID: String, serverIdentity: String)? { saved().map { ($0.0, $0.2) } }

    private func ownership(_ saved: (String, DulcetAccountConnectRequest, String)) -> DulcetConnectionOwnership {
        DulcetConnectionOwnership(accountID: saved.0, anchorURL: saved.1.serverURL,
            username: saved.1.username, serverIdentity: saved.2)
    }
    var currentOwnership: DulcetConnectionOwnership? { saved().map(ownership) }
    var currentAccountID: String? { credentialStore.providerInstanceID }
    private func state(_ value: AppleConnectionsOutcomeDto, ownership: DulcetConnectionOwnership, request: DulcetAccountConnectRequest) -> DulcetConnectionsState {
        let raw = DulcetConnectionsState(ownership: ownership, routes: value.routes.map {
            DulcetConnectionRow(id: $0.id, address: $0.baseUrl, label: $0.label,
                verifiedAtEnrollment: $0.verifiedAtEnrollment, removed: $0.removed, selected: $0.selected,
                checkResult: $0.checkResult, checkedAt: $0.checkedAtEpochMilliseconds.map { Date(timeIntervalSince1970: $0.doubleValue / 1000) })
        }, enrolled: value.enrolled, canUpgrade: request.serverURL.lowercased().hasPrefix("http://"),
           error: value.errorKind == nil ? nil : "Connections could not be verified. Your saved library is unchanged.")
        guard let observer = selectionObserver else { return raw }
        return localAccess.refresh(raw, changed: observer.changed)
    }
    func restore() -> DulcetConnectionsState? {
        guard let (id, request, identity) = saved() else { return nil }
        restoredServerIDs.insert(id)
        return state(client.restore(accountId: id, anchorUrl: request.serverURL, username: request.username,
            serverIdentity: identity), ownership: ownership((id, request, identity)), request: request)
    }
    func restoreSavedServerIfNeeded(_ id: String) {
        guard !restoredServerIDs.contains(id),
              let multi = credentialStore as? any DulcetSavedServerCredentialStoring else { return }
        let principal: (serverURL: String, username: String)? = (try? multi.load(providerInstanceID: id)).map { ($0.serverURL, $0.username) }
            ?? AppleMediaBindingClient.shared.savedPrincipal(databaseName: databaseName, providerInstanceId: id).map { ($0.serverUrl, $0.username) }
        guard let principal else { return }
        restoredServerIDs.insert(id)
        let identity = AppleMediaBindingClient.shared.acceptedServerIdentity(databaseName: databaseName, providerInstanceId: id)
            ?? (try? multi.serverIdentity(providerInstanceID: id)) ?? ""
        _ = client.restore(accountId: id, anchorUrl: principal.serverURL, username: principal.username, serverIdentity: identity)
    }
    func restoreOtherSavedLater() {
        guard let multi = credentialStore as? any DulcetSavedServerCredentialStoring else { return }
        let otherIDs = multi.savedProviderInstanceIDs.filter { !restoredServerIDs.contains($0) }
        guard !otherIDs.isEmpty else { return }
        backgroundRestoreTask?.cancel()
        backgroundRestoreTask = Task(priority: .utility) { @MainActor [weak self] in
            try? await Task.sleep(for: .milliseconds(100))
            for id in otherIDs {
                guard let self, !Task.isCancelled else { return }
                await Task.yield()
                self.restoreSavedServerIfNeeded(id)
            }
        }
    }
    func observeSelection(_ changed: @escaping @MainActor () -> Void) -> (any DulcetAccountConnectOperation)? {
        let id = UUID()
        localAccess.cancel()
        selectionObserver = (id, changed)
        return DulcetCoreConnectionObservation(client.startObserveSelection {
            MainActor.assumeIsolated { changed() }
        }, onCancel: { [weak self] in
            guard let self, self.selectionObserver?.id == id else { return }
            self.selectionObserver = nil
            self.localAccess.cancel()
        })
    }
    #if os(tvOS)
    func initializeFreshOwnershipIfNeeded(providerInstanceID expectedID: String, serverIdentity expectedIdentity: String) {
        guard let (id, request, identity) = saved(), id == expectedID, identity == expectedIdentity else { return }
        // The saved address remains the ownership anchor, including for an HTTP account
        // that will later upgrade. The core helper refuses any existing owned namespace.
        _ = client.initializeFreshOwnership(accountId: id, anchorUrl: request.serverURL,
            username: request.username, serverIdentity: identity)
    }
    #endif
    func enrollCurrentIfNeeded() {
        guard operation == nil, let current = restore(), !current.enrolled, !current.canUpgrade else { return }
        enroll(ownership: current.ownership, httpsURL: nil) { _ in }
    }
    func enroll(ownership expected: DulcetConnectionOwnership, httpsURL: String?, completion: @escaping @MainActor (DulcetConnectionsState?) -> Void) {
        guard operation == nil, let (id, request, identity) = saved(),
              ownership((id, request, identity)) == expected else { completion(restore()); return }
        guard let bootstrap = httpsURL ?? restore()?.verificationAddress else { completion(restore()); return }
        let receive: (AppleConnectionsOutcomeDto) -> Void = { [weak self] value in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.operation = nil
                guard self.currentOwnership == expected else { completion(self.restore()); return }
                let result = self.state(value, ownership: expected, request: request)
                if result.error != nil, let durable = self.restore(), durable.ownership == expected {
                    // A refused Add changes no enrolled routes. The failure-only wire DTO
                    // must not temporarily hide the current durable account presentation.
                    completion(DulcetConnectionsState(ownership: expected, routes: durable.routes,
                        enrolled: durable.enrolled, canUpgrade: durable.canUpgrade, error: result.error))
                } else {
                    completion(result)
                }
            }
        }
        if httpsURL != nil {
            operation = client.startAdd(accountId: id, anchorUrl: request.serverURL,
                username: request.username, serverIdentity: identity, bootstrapUrl: bootstrap, password: request.password, completion: receive)
        } else {
            operation = client.startEnroll(accountId: id, anchorUrl: request.serverURL,
                username: request.username, serverIdentity: identity, bootstrapUrl: bootstrap, password: request.password, completion: receive)
        }
    }
    func remove(ownership expected: DulcetConnectionOwnership, routeID: String) -> DulcetConnectionsState? {
        guard let (id, request, identity) = saved(), ownership((id, request, identity)) == expected else { return restore() }
        return state(client.remove(accountId: id, anchorUrl: request.serverURL, username: request.username,
            serverIdentity: identity, routeId: routeID), ownership: expected, request: request)
    }
}

@MainActor
private final class DulcetCoreConnectionObservation: DulcetAccountConnectOperation {
    private let operation: any ApplePlaybackWireOperation
    private var onCancel: (@MainActor () -> Void)?
    init(_ operation: any ApplePlaybackWireOperation, onCancel: @escaping @MainActor () -> Void = {}) {
        self.operation = operation; self.onCancel = onCancel
    }
    func cancel() { operation.cancel(); let callback = onCancel; onCancel = nil; callback?() }
}


extension DulcetCoreLibraryReader: DulcetArtworkMetadataReading {
    func sleeveWords(forAlbum id: DulcetProviderItemID, cachedOnly: Bool,
                     completion: @escaping @MainActor (DulcetAlbumSleeveWords?) -> Void) -> any DulcetLibraryReaderCancellable {
        let operation = client.albumSleeveWords(providerInstanceId: id.providerInstanceID, rawId: id.rawID, cachedOnly: cachedOnly) { words in
            MainActor.assumeIsolated {
                completion(words.map { DulcetAlbumSleeveWords(title: $0.title, artist: $0.artist,
                                                              artistID: $0.artistRawId, fromAlbum: $0.fromAlbum) })
            }
        }
        return DulcetDiscoverCancellation { operation.cancel() }
    }

    func artworkKey(for owner: DulcetArtworkOwner, rejecting: Set<String>, cachedOnly: Bool,
                    completion: @escaping @MainActor (DulcetArtworkOwnerLookup) -> Void) -> any DulcetLibraryReaderCancellable {
        let kind: String = switch owner { case .album: "album"; case .artist: "artist" }
        let operation = client.artworkOwnerKey(providerInstanceId: owner.id.providerInstanceID, kind: kind,
            rawId: owner.id.rawID, rejectedKeys: Array(rejecting), cachedOnly: cachedOnly) { result in
            MainActor.assumeIsolated {
                if let key = result.key { completion(.key(key)) }
                else { completion(result.retryable ? .failed : .missing) }
            }
        }
        return DulcetDiscoverCancellation { operation.cancel() }
    }
}
