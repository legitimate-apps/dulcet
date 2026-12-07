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

    #if os(macOS)
    static func makeMacComposition() -> DulcetMacProductionComposition {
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
            artworkFetcher.cacheBudgetPlan = { [weak downloads] serverID, evictableBytes, pinnedBytes, intent in
                downloads?.artworkCachePlan(serverID: serverID, evictableBytes: evictableBytes,
                                           pinnedBytes: pinnedBytes, intent: intent)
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
        // One set of listening settings: Settings and Up Next write it, playback reads it.
        let listening = DulcetCoreListeningSettings()
        playbackController.listeningSettings = listening
        let connections = DulcetCoreConnectionsManager(databaseName: databaseName, credentialStore: credentialStore)
        _ = connections.restore()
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
                offlineLibraryHydration: {
                    #if os(macOS) || os(iOS)
                    (downloads as? DulcetCoreDownloadController)?.missingAutomaticDownloadDetails()
                    #else
                    nil
                    #endif
                },
                offlineLibraryChanged: {
                    #if os(macOS) || os(iOS)
                    (downloads as? DulcetCoreDownloadController)?.reconcileMyLibrary()
                    #endif
                }
            ),
            reachability: reachability,
            foreground: initialForeground
        )
        #if os(macOS) || os(iOS)
        let coreDownloads = downloads as? DulcetCoreDownloadController
        if let downloads = coreDownloads {
            reachability.onCostChange = { [weak downloads] metered in
                downloads?.setNetworkExpensiveOrConstrained(metered)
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
        _ = reachability.addStateObserver { [weak connections, weak downloads] state in
            guard state.isReachable else { return }
            connections?.recheckSelection()
            #if os(macOS) || os(iOS)
            (downloads as? DulcetCoreDownloadController)?.notifyNetworkOrRouteAvailable()
            #endif
        }
        connections.startRouteSwitchNotifications { [weak librarySession, weak downloads] switchedLabel, hasActiveRoute in
            if let switchedLabel {
                librarySession?.post(DulcetConnectionMessaging.switchedNotice(routeLabel: switchedLabel))
            }
            if hasActiveRoute {
                #if os(macOS) || os(iOS)
                (downloads as? DulcetCoreDownloadController)?.notifyNetworkOrRouteAvailable()
                #endif
                librarySession?.notifyRouteRecovered()
            }
        }
        let accountSource = DulcetAccountDataSource(
            connector: DulcetCoreAccountConnector(),
            credentialStore: credentialStore,
            libraryBrowser: DulcetCoreLibraryBrowser(databaseName: databaseName),
            artworkFetcher: artworkFetcher,
            serverSearch: DulcetCoreServerSearch(databaseName: databaseName),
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
            identityPolicy: DulcetAccountIdentityPolicy(samePrincipal: { oldURL, oldUser, newURL, newUser in
                SavedServerPolicy.shared.samePrincipal(savedUrl: oldURL, savedUsername: oldUser,
                    connectedUrl: newURL, confirmedUsername: newUser)
            }, isReplacement: { old, new in
                SavedServerPolicy.shared.isServerReplacement(savedServerIdentity: old, connectedServerIdentity: new)
            }),
            countAccountDownloads: { id in
                let count = Int(AppleMediaBindingClient.shared.downloadCount(databaseName: databaseName, providerInstanceId: id))
                return count >= 0 ? count : nil
            },
            removeSavedAccountData: { id in
                #if os(macOS) || os(iOS)
                if let downloads = downloads as? DulcetCoreDownloadController {
                    return await downloads.removeSavedAccountData(providerInstanceID: id)
                }
                #endif
                let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
                    .appendingPathComponent("Dulcet/Downloads", isDirectory: true)
                return AppleMediaBindingClient.shared.removeAccountData(databaseName: databaseName,
                    downloadRootPath: root.path, providerInstanceId: id)
            }
        )
        playbackController.cachedSystemArtwork = { [weak accountSource] reference in
            accountSource?.cachedSystemArtwork(reference)
        }
        let store = DulcetPresentationStore(source: accountSource)
        DulcetSystemActions.shared.store = store
        DulcetSurfacePublisher.shared.attach(store)
        store.likeCommandDriver = DulcetLikeCommandDriver(store: store)
        store.connectionsManager = connections
        store.streamingQualitySetting = streamingQuality
        store.listeningSetting = listening
        return store
    }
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
        let operation = client.startSearch(request: coreRequest) { outcome in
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
            albumID: result.albumRawId.map { DulcetProviderItemID(providerInstanceID: result.providerInstanceId, rawID: $0) }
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

// The Kotlin getter reads an atomic authority and is safe on the disk-cache actor too.
private final class DulcetArtworkAccountAccess: @unchecked Sendable {
    private let access: AppleServerIdentityAccess
    init(databaseName: String, serverID: String) {
        access = AppleServerIdentityAccess(databaseName: databaseName, providerInstanceId: serverID)
    }
    var authorized: Bool { access.authorized }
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
    private var reconcilingServers: Set<String> = []
    private var pendingReconcileServers: Set<String> = []

    func hasAttemptedLyricsSync(serverID: String, rawID: String) -> Bool {
        attemptedLyricsByServer[serverID]?.contains(rawID) == true
    }

    func markLyricsSyncAttempted(serverID: String, rawID: String) {
        attemptedLyricsByServer[serverID, default: []].insert(rawID)
    }

    func rejectServerIdentity(serverID: String) {
        guard rejectedServers.insert(serverID).inserted else { return }
        authorityGenerations[serverID, default: 0] &+= 1
        for operation in operations where operation.serverID == serverID && operation.isRemote { operation.cancel() }
        operations.removeAll { !$0.isActive }
        protectedFetchOperations.removeValue(forKey: serverID)?.values.forEach { $0.cancel() }
        failedProtectedArtworkByServer.removeValue(forKey: serverID)
        attemptedLyricsByServer.removeValue(forKey: serverID)
    }

    func acceptServerIdentity(serverID: String) {
        rejectedServers.remove(serverID)
    }
    var cacheBudgetPlan: (@MainActor (String, Int64, Int64, DulcetArtworkCacheIntent) -> ArtworkCacheBudgetPlan?)?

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
        let generation = authorityGenerations[serverID, default: 0]
        let accountAccess = DulcetArtworkAccountAccess(databaseName: databaseName, serverID: serverID)
        let operation = DulcetCoreArtworkFetchOperation(
            authorizeCacheWrite: { accountAccess.authorized },
            mayFetchRemote: { [weak self] in
                guard let self else { return false }
                return accountAccess.authorized && !rejectedServers.contains(serverID) && authorityGenerations[serverID, default: 0] == generation
            },
            client: client,
            cache: cache,
            request: request,
            reconcileCacheBudget: { [weak self] in
                await self?.scheduleBudgetReconcile(serverID: request.reference.serverID)
            },
            completion: completion
        )
        operations.removeAll { !$0.isActive }
        operations.append(operation)
        operation.start()
        return operation
    }

    /// Coalesces post-insert budget trims across concurrent artwork loads on the same screen.
    private func scheduleBudgetReconcile(serverID: String) async {
        guard cacheBudgetPlan != nil else { return }
        if reconcilingServers.contains(serverID) {
            pendingReconcileServers.insert(serverID)
            return
        }
        reconcilingServers.insert(serverID)
        defer { reconcilingServers.remove(serverID) }
        repeat {
            pendingReconcileServers.remove(serverID)
            await reconcileSharedCacheBudget(serverID: serverID)
        } while pendingReconcileServers.contains(serverID)
    }

    func reconcileSharedCacheBudget(serverID: String, intent: DulcetArtworkCacheIntent = .reconcile(reservationBytes: 0, budgetBytesOverride: nil)) async {
        guard let cacheBudgetPlan else { return }
        var usage = await cache.statistics(serverID: serverID)
        guard let initial = cacheBudgetPlan(serverID, Int64(usage.evictableByteCount),
                                           Int64(usage.protectedByteCount), intent) else { return }
        await cache.protectDownloadedArtwork(serverID: serverID, artworkKeys: initial.protectedArtworkKeys)
        usage = await cache.statistics(serverID: serverID)
        guard let plan = cacheBudgetPlan(serverID, Int64(usage.evictableByteCount),
                                        Int64(usage.protectedByteCount), intent) else { return }
        await cache.trim(serverID: serverID, evictableByteTarget: plan.targetEvictableBytes)
        usage = await cache.statistics(serverID: serverID)
        _ = cacheBudgetPlan(serverID, Int64(usage.evictableByteCount), Int64(usage.protectedByteCount), intent)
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
            await cache.insertProtected(existing.data, for: key, authorize: { accountAccess.authorized })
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
        let result: (data: Data?, cancelled: Bool) = await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let operation = client.startFetch(request: coreRequest) { [weak self] outcome in
                    Task { @MainActor [weak self] in
                        self?.protectedFetchOperations[serverID]?.removeValue(forKey: token)
                        continuation.resume(returning: (
                            outcome.data.map { $0 as Data },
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
        await cache.insertProtected(fetchedData, for: key, authorize: { accountAccess.authorized })
    }
}

extension DulcetCoreArtworkFetcher: DulcetArtworkCacheRemoving {
    func removeCachedArtwork(serverID: String) async {
        for operation in operations where operation.serverID == serverID { operation.cancel() }
        operations.removeAll { $0.serverID == serverID || !$0.isActive }
        protectedFetchOperations.removeValue(forKey: serverID)?.values.forEach { $0.cancel() }
        failedProtectedArtworkByServer.removeValue(forKey: serverID)
        attemptedLyricsByServer.removeValue(forKey: serverID)
        await cache.remove(serverID: serverID)
    }
}

@MainActor
private final class DulcetCoreArtworkFetchOperation: DulcetArtworkFetchOperation {
    private let client: AppleArtworkFetchClient
    private let cache: DulcetArtworkDiskCache
    private let request: DulcetArtworkFetchRequest
    private let authorizeCacheWrite: @Sendable () -> Bool
    private let mayFetchRemote: @MainActor () -> Bool
    private let reconcileCacheBudget: @MainActor () async -> Void
    private var completion: (@MainActor (DulcetArtworkFetchOutcome) -> Void)?
    private var task: Task<Void, Never>?
    private var coreOperation: (any AppleArtworkFetchOperation)?
    private var cancelled = false
    var isActive: Bool { completion != nil }
    var serverID: String { request.reference.serverID }
    var isRemote: Bool { !request.cachedOnly }

    init(
        authorizeCacheWrite: @escaping @Sendable () -> Bool,
        mayFetchRemote: @escaping @MainActor () -> Bool,
        client: AppleArtworkFetchClient,
        cache: DulcetArtworkDiskCache,
        request: DulcetArtworkFetchRequest,
        reconcileCacheBudget: @escaping @MainActor () async -> Void,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) {
        self.authorizeCacheWrite = authorizeCacheWrite
        self.mayFetchRemote = mayFetchRemote
        self.client = client
        self.cache = cache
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
            if let cached = await cache.saved(for: key) {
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
            if fallback == nil, let alternate = await cache.alternate(for: key),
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
            artworkKey: request.reference.artworkKey,
            sizeBucketPixels: Int32(request.sizeBucket.rawValue),
            normalizedBaseUrl: request.normalizedServerURL,
            username: request.username,
            password: request.password,
            allowLocalHttp: request.allowLocalHTTP
        )
        coreOperation = client.startFetch(request: coreRequest) { [weak self] outcome in
            guard let self, !cancelled, mayFetchRemote() else { return }
            coreOperation = nil
            if let foundationData = outcome.data {
                let data = foundationData as Data
                guard Self.isDecodableImage(data) else {
                    deliver(fallback ?? .unavailable)
                    return
                }
                let freshFor = outcome.freshForSeconds >= 0 ? TimeInterval(outcome.freshForSeconds) : nil
                task = Task { [weak self] in
                    guard let self, !Task.isCancelled, !cancelled, mayFetchRemote() else { return }
                    await cache.insert(data, for: key, freshFor: freshFor, authorize: authorizeCacheWrite)
                    await reconcileCacheBudget()
                    guard !Task.isCancelled, !cancelled, mayFetchRemote() else { return }
                    deliver(.loaded(data))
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
            artworkKey: request.reference.artworkKey,
            sizeBucket: request.sizeBucket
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
        let coreRequest = AccountConnectionRequest(
            serverUrl: request.serverURL,
            username: request.username,
            password: request.password,
            allowLocalHttp: request.allowLocalHTTP
        )
        let operation = client.startConnect(request: coreRequest) { outcome in
            if let account = outcome.account {
                completion(.connected(DulcetConnectedAccountSummary(
                    serverName: DulcetServerDisplayName.name(
                        serverType: account.serverType, serverURL: account.normalizedBaseUrl
                    ),
                    normalizedServerURL: account.normalizedBaseUrl,
                    canonicalUsername: account.canonicalUsername,
                    serverIdentity: account.serverIdentity
                )))
                return
            }

            guard let error = outcome.errorPresentation else {
                preconditionFailure("A failed account connection must carry its presentation key")
            }
            let context = DulcetAccountErrorContext(
                kind: DulcetAccountFailureKind(coreKind: error.kind),
                serverName: URL(string: request.serverURL)?.host ?? request.serverURL,
                targetHost: error.targetHost,
                invalidServerURLIsInternationalized:
                    error.invalidServerURLIsInternationalized
            )
            let presentation = DulcetAccountErrorPresenter.presentation(for: context)
            completion(.failed(DulcetAccountFailurePresentation(
                kind: presentation.kind, serverName: presentation.serverName,
                title: presentation.title, message: presentation.message,
                recovery: presentation.recovery, targetHost: presentation.targetHost,
                automaticRetryFloor: outcome.automaticRetryFloorMilliseconds >= 0
                    ? .milliseconds(outcome.automaticRetryFloorMilliseconds) : nil
            )))
        }
        return DulcetCoreAccountOperation(operation: operation)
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
    private let downloadRootPath: String?
    private let offlineLibraryChanged: @MainActor () -> Void
    private let offlineLibraryHydration: @MainActor () -> AppleOfflineLibraryHydrationDto?

    /// `readsDownloads`: whether this device keeps downloads, so the reader marks a track whose
    /// file is on the device as downloaded and lets it play offline (§14.5). tvOS keeps none.
    init(databaseName: String = "dulcet.db", readsDownloads: Bool = false,
         downloadRootPath: String? = nil,
         offlineLibraryHydration: @escaping @MainActor () -> AppleOfflineLibraryHydrationDto? = { nil },
         offlineLibraryChanged: @escaping @MainActor () -> Void = {}) {
        self.offlineLibraryHydration = offlineLibraryHydration
        self.databaseName = databaseName
        self.readsDownloads = readsDownloads
        self.downloadRootPath = downloadRootPath
        self.offlineLibraryChanged = offlineLibraryChanged
    }

    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading {
        DulcetCoreLibraryReader(serverID: account.providerInstanceID, client: AppleLibraryReaderClient(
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
        ), offlineLibraryHydration: offlineLibraryHydration, offlineLibraryChanged: offlineLibraryChanged)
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
    var myLibraryClient: AppleMyLibraryClient?
    var myLibraryPublication: AppleMyLibraryPublication?
    var myLibraryCoreSubscription: AppleMyLibrarySubscription?
    let myLibraryServerID: String
    let offlineLibraryChanged: @MainActor () -> Void
    let offlineLibraryHydration: @MainActor () -> AppleOfflineLibraryHydrationDto?
    var offlineHydrationOperation: AppleLibraryReaderOperation?
    var attemptedOfflineHydration = Set<String>()
    var automaticMembershipSignature: [String]?

    init(serverID: String, client: AppleLibraryReaderClient,
         offlineLibraryHydration: @escaping @MainActor () -> AppleOfflineLibraryHydrationDto? = { nil },
         offlineLibraryChanged: @escaping @MainActor () -> Void = {}) {
        self.offlineLibraryHydration = offlineLibraryHydration
        self.offlineLibraryChanged = offlineLibraryChanged
        self.myLibraryServerID = serverID
        self.client = client
    }

    func subscribeWindow(
        _ query: DulcetLibraryQuery,
        onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void
    ) -> any DulcetLibraryWindowSubscribing {
        let fields = query.request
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
            request: AppleLibraryWindowRequest(
                kind: fields.kind,
                rawId: fields.rawID,
                listType: fields.listType,
                genre: fields.genre,
                fromYear: fields.listType == "byYear" ? 9999 : 0,
                toYear: fields.listType == "byYear" ? 1 : 0,
                musicFolderId: nil
            ),
            listener: listener
        )
        return DulcetCoreWindowSubscription(subscription: subscription, listener: listener)
    }

    func subscribeSearch(
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> any DulcetLibrarySearchSubscribing {
        let listener = DulcetCoreSearchListener(handler: onPublication)
        return DulcetCoreSearchSubscription(
            subscription: client.subscribeSearch(listener: listener),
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

    func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        let operation = client.reconnect { connection in
            let copy = Self.copy(connection)
            MainActor.assumeIsolated { completion(copy) }
        }
        return DulcetCoreReaderCancellable(listener: nil) { operation.cancel() }
    }

    func downloadsChanged() {
        client.downloadsChanged()
        myLibraryClient?.refreshLocal()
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
        attemptedOfflineHydration = []
        client.networkPathRestored()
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

    nonisolated static func copy(_ connection: AppleLibraryReaderConnection) -> DulcetReaderConnection {
        DulcetReaderConnection(
            epochKnown: connection.epochKnown,
            serverReportsNoEpoch: connection.serverReportsNoEpoch,
            discardedPendingChanges: connection.discardedPendingChanges,
            errorKind: connection.errorKind
        )
    }

    nonisolated static func copy(_ publication: AppleLibraryWindowPublication) -> DulcetLibraryWindow {
        DulcetLibraryWindow(
            sequence: Int(publication.sequence),
            freshness: copy(publication.freshness),
            coverage: publication.coverage,
            total: publication.total?.intValue,
            leadingOffset: Int(publication.leadingOffset),
            header: publication.header.flatMap(copy(_:)),
            items: publication.items.compactMap(copy(_:)),
            itemsState: publication.itemsState,
            order: publication.order,
            anchorRawID: publication.anchorRawId,
            anchorIndex: publication.anchorIndex?.intValue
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
                relevanceRank: Int(row.relevanceRank)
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
            topResultIndex: top
        )
    }
}

// Unchecked because its one stored property is an immutable main-actor closure, and the facade
// delivers on the main thread (spec §16.18), where the closure is entered.
private final class DulcetCoreWindowListener: NSObject, AppleLibraryWindowListener, @unchecked Sendable {
    private let handler: @MainActor (DulcetLibraryWindow) -> Void

    init(handler: @escaping @MainActor (DulcetLibraryWindow) -> Void) {
        self.handler = handler
    }

    func onWindowPublication(publication: AppleLibraryWindowPublication) {
        let window = DulcetCoreLibraryReader.copy(publication)
        MainActor.assumeIsolated { handler(window) }
    }
}

private final class DulcetCoreSearchListener: NSObject, AppleLibrarySearchListener, @unchecked Sendable {
    private let handler: @MainActor (DulcetReaderSearchPublication) -> Void

    init(handler: @escaping @MainActor (DulcetReaderSearchPublication) -> Void) {
        self.handler = handler
    }

    func onSearchPublication(publication: AppleLibrarySearchPublication) {
        let copy = DulcetCoreLibraryReader.copy(publication)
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

/// The system's reachability, forwarded to the reader, downloads, and connection route selector
/// on every change (§16.14). Exposes ``currentState`` (`DulcetNetworkPathState`) and
/// ``addStateObserver(_:)`` so playback recovery and other subsystems can read and observe live
/// network reachability without duplicating `NWPathMonitor` or clobbering each other.
@MainActor
final class DulcetNetworkReachability: DulcetReachabilityMonitoring {
    private var monitor: NWPathMonitor?
    private var previousPath: NWPath?
    private var pathHandler: (@MainActor (Bool, Bool, Bool) -> Void)?
    private var lastSatisfiedMetered: Bool?
    private var hasObservedPath = false
    private var hasDeliveredInitialPath = false
    private var stateGeneration: UInt64 = 0
    private var stateObservers: [(id: UUID, handler: @MainActor (DulcetNetworkPathState) -> Void)] = []
    #if os(iOS) || os(tvOS)
    private var foregroundObserver: NSObjectProtocol?
    private var activeObserver: NSObjectProtocol?
    #endif

    /// Current live network path snapshot (readable by downloads, route selector, and playback).
    private(set) var currentState = DulcetNetworkPathState()

    /// Fired on every satisfied path change with whether automatic downloads should wait for Wi-Fi
    /// (cellular or expensive/hotspot only — never Wi-Fi Low Data Mode or transient unsatisfied paths).
    var onCostChange: (@MainActor (Bool) -> Void)? {
        didSet {
            if let metered = lastSatisfiedMetered {
                onCostChange?(metered)
            }
        }
    }

    /// Registers a reachability observer that receives the current state immediately (if observed)
    /// and every subsequent ``DulcetNetworkPathState`` change. Returns a token for removal.
    @discardableResult
    func addStateObserver(_ handler: @escaping @MainActor (DulcetNetworkPathState) -> Void) -> UUID {
        let id = UUID()
        stateObservers.append((id, handler))
        if hasObservedPath {
            handler(currentState)
        }
        return id
    }

    func removeStateObserver(_ id: UUID) {
        stateObservers.removeAll { $0.id == id }
    }

    func start(_ handler: @escaping @MainActor (Bool, Bool, Bool) -> Void) {
        stop()
        pathHandler = handler
        hasDeliveredInitialPath = false
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self, weak monitor] path in
            MainActor.assumeIsolated {
                guard let self, let monitor, self.monitor === monitor else { return }
                self.applyPath(path, source: "path")
            }
        }
        monitor.start(queue: .main)
        self.monitor = monitor
        #if os(iOS) || os(tvOS)
        foregroundObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.willEnterForegroundNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in self?.refreshCurrentPath() }
        }
        activeObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.didBecomeActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in self?.refreshCurrentPath() }
        }
        #endif
    }

    func refreshCurrentPath() {
        guard let monitor else { return }
        applyPath(monitor.currentPath, source: "refresh")
    }

    func stop() {
        monitor?.cancel()
        monitor = nil
        pathHandler = nil
        hasDeliveredInitialPath = false
        #if os(iOS) || os(tvOS)
        if let foregroundObserver { NotificationCenter.default.removeObserver(foregroundObserver) }
        if let activeObserver { NotificationCenter.default.removeObserver(activeObserver) }
        foregroundObserver = nil
        activeObserver = nil
        #endif
    }

    private func applyPath(_ path: NWPath, source: String) {
        let reachable = path.status == .satisfied
        let constrained = path.isConstrained || path.isExpensive
        let changed = previousPath != path
        let handoff = changed && previousPath?.status == .satisfied && reachable
        let firstObservation = !hasObservedPath
        let initialForHandler = !hasDeliveredInitialPath
        hasObservedPath = true
        hasDeliveredInitialPath = true
        if changed {
            previousPath = path
            stateGeneration &+= 1
            ConnectionNetworkEvents.shared.topologyChanged()
        }
        let nextState = DulcetNetworkPathState(
            isReachable: reachable,
            isExpensive: path.isExpensive,
            isConstrained: path.isConstrained,
            usesWiFi: path.usesInterfaceType(.wifi),
            usesCellular: path.usesInterfaceType(.cellular),
            usesWired: path.usesInterfaceType(.wiredEthernet),
            generation: stateGeneration
        )
        let stateChanged = firstObservation || nextState != currentState
        currentState = nextState
        if changed || firstObservation || initialForHandler {
            DulcetReachabilityLog.write("\(source) \(Self.describe(path))")
        }
        if reachable {
            let metered = nextState.isMeteredForDownloads
            let costChanged = lastSatisfiedMetered != metered
            lastSatisfiedMetered = metered
            if costChanged || firstObservation {
                onCostChange?(metered)
            }
        }
        if stateChanged {
            for observer in stateObservers {
                observer.handler(nextState)
            }
        }
        if changed || initialForHandler {
            pathHandler?(reachable, constrained, handoff)
        }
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
}


/// Owns route metadata only. The keychain account and every ownership DTO retain their saved URL.
@MainActor
final class DulcetCoreConnectionsManager: DulcetAccountConnectionsManaging {
    private let databaseName: String
    private let credentialStore: any DulcetProviderInstanceCredentialStoring
    private let client: AppleConnectionsClient
    private var operation: (any ApplePlaybackWireOperation)?
    private var recheckOperation: (any ApplePlaybackWireOperation)?
    private var appSwitchObservation: (any ApplePlaybackWireOperation)?
    private var lastObservedRouteByAccount: [String: String?] = [:]
    private let localAccess = DulcetConnectionAccessPresentation()
    private var selectionObserver: (id: UUID, changed: @MainActor () -> Void)?
    init(databaseName: String, credentialStore: any DulcetProviderInstanceCredentialStoring) {
        self.databaseName = databaseName; self.credentialStore = credentialStore
        client = AppleConnectionsClient(databaseName: databaseName)
    }
    private func saved() -> (String, DulcetAccountConnectRequest, String)? {
        guard let id = credentialStore.providerInstanceID, let request = try? credentialStore.load() else { return nil }
        let identity = AppleMediaBindingClient.shared.acceptedServerIdentity(databaseName: databaseName, providerInstanceId: id)
            ?? (credentialStore as? any DulcetSavedServerCredentialStoring)?.serverIdentity ?? ""
        return (id, request, identity)
    }
    private func ownership(_ saved: (String, DulcetAccountConnectRequest, String)) -> DulcetConnectionOwnership {
        DulcetConnectionOwnership(accountID: saved.0, anchorURL: saved.1.serverURL,
            username: saved.1.username, serverIdentity: saved.2)
    }
    var currentOwnership: DulcetConnectionOwnership? { saved().map(ownership) }
    private func state(_ value: AppleConnectionsOutcomeDto, ownership: DulcetConnectionOwnership, request: DulcetAccountConnectRequest) -> DulcetConnectionsState {
        let raw = DulcetConnectionsState(ownership: ownership, routes: value.routes.map {
            DulcetConnectionRow(id: $0.id, address: $0.baseUrl, label: $0.label,
                verifiedAtEnrollment: $0.verifiedAtEnrollment, removed: $0.removed, selected: $0.selected,
                checkResult: $0.checkResult, checkedAt: $0.checkedAtEpochMilliseconds.map { Date(timeIntervalSince1970: $0.doubleValue / 1000) },
                checkErrorKind: $0.checkErrorKind)
        }, enrolled: value.enrolled, canUpgrade: request.serverURL.lowercased().hasPrefix("http://"),
           error: value.errorKind.map { DulcetConnectionMessaging.errorMessage(for: $0) },
           isManual: value.isManual)
        guard let observer = selectionObserver else { return raw }
        return localAccess.refresh(raw, changed: observer.changed)
    }
    func restore() -> DulcetConnectionsState? {
        guard let (id, request, identity) = saved() else { return nil }
        return state(client.restore(accountId: id, anchorUrl: request.serverURL, username: request.username,
            serverIdentity: identity, allowLocalHttp: request.allowLocalHTTP),
            ownership: ownership((id, request, identity)), request: request)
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

    /// App-lifetime observer that detects automatic switches between routes for the active account
    /// without interfering with Settings's own view-scoped observer.
    func startRouteSwitchNotifications(_ handler: @escaping @MainActor (_ switchedRouteLabel: String?, _ hasActiveRoute: Bool) -> Void) {
        appSwitchObservation?.cancel()
        if let initial = restore(), initial.enrolled {
            let selected = initial.routes.first { $0.selected && !$0.removed }?.id
            lastObservedRouteByAccount[initial.ownership.accountID] = selected
        }
        appSwitchObservation = client.startObserveSelection { [weak self] in
            MainActor.assumeIsolated {
                guard let self, let current = self.restore() else { return }
                let accountID = current.ownership.accountID
                guard current.enrolled else {
                    self.lastObservedRouteByAccount.removeValue(forKey: accountID)
                    return
                }
                let selectedRoute = current.routes.first { $0.selected && !$0.removed }
                let newID = selectedRoute?.id
                let priorKnown = self.lastObservedRouteByAccount.index(forKey: accountID) != nil
                let oldID = priorKnown ? (self.lastObservedRouteByAccount[accountID] ?? nil) : nil
                self.lastObservedRouteByAccount[accountID] = newID
                guard priorKnown else { return }
                if let oldID, let newID, oldID != newID {
                    let label = selectedRoute?.label ?? selectedRoute?.id.capitalized
                    handler(label, true)
                } else if oldID == nil, newID != nil {
                    handler(nil, true)
                }
            }
        }
    }

    func recheckSelection() {
        guard let (id, request, identity) = saved() else { return }
        let snapshot = client.restore(accountId: id, anchorUrl: request.serverURL, username: request.username,
            serverIdentity: identity, allowLocalHttp: request.allowLocalHTTP)
        guard snapshot.enrolled else { return }
        recheckOperation?.cancel()
        recheckOperation = client.startRecheckSelection(anchorUrl: request.serverURL, username: request.username) { [weak self] _ in
            MainActor.assumeIsolated {
                self?.recheckOperation = nil
            }
        }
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
        guard operation == nil, let current = restore(), !current.enrolled, !current.canUpgrade,
              current.ownership.hasDulcetLineage else { return }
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
                        enrolled: durable.enrolled, canUpgrade: durable.canUpgrade, error: result.error,
                        isManual: durable.isManual))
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

    func saveHomeAway(
        ownership expected: DulcetConnectionOwnership,
        homeURL: String?,
        awayURL: String?,
        completion: @escaping @MainActor (DulcetConnectionsState?) -> Void
    ) {
        guard operation == nil, let (id, request, identity) = saved(),
              ownership((id, request, identity)) == expected else { completion(restore()); return }
        operation = client.startSaveHomeAway(
            accountId: id,
            anchorUrl: request.serverURL,
            username: request.username,
            serverIdentity: identity,
            password: request.password,
            allowLocalHttp: request.allowLocalHTTP,
            homeUrl: homeURL,
            awayUrl: awayURL
        ) { [weak self] value in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.operation = nil
                guard self.currentOwnership == expected else { completion(self.restore()); return }
                let result = self.state(value, ownership: expected, request: request)
                if result.error != nil, let durable = self.restore(), durable.ownership == expected {
                    completion(DulcetConnectionsState(ownership: expected, routes: durable.routes,
                        enrolled: durable.enrolled, canUpgrade: durable.canUpgrade, error: result.error,
                        isManual: durable.isManual))
                } else {
                    completion(result)
                }
            }
        }
    }

    func testConnections(
        ownership expected: DulcetConnectionOwnership,
        completion: @escaping @MainActor (DulcetConnectionsState?) -> Void
    ) {
        guard operation == nil, let (id, request, identity) = saved(),
              ownership((id, request, identity)) == expected else { completion(restore()); return }
        let current = restore()
        if current?.isServerDirectory == true {
            enroll(ownership: expected, httpsURL: nil, completion: completion)
            return
        }
        operation = client.startTestConnections(
            accountId: id,
            anchorUrl: request.serverURL,
            username: request.username,
            serverIdentity: identity,
            password: request.password,
            allowLocalHttp: request.allowLocalHTTP
        ) { [weak self] value in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.operation = nil
                guard self.currentOwnership == expected else { completion(self.restore()); return }
                let result = self.state(value, ownership: expected, request: request)
                if result.error != nil, let durable = self.restore(), durable.ownership == expected {
                    completion(DulcetConnectionsState(ownership: expected, routes: durable.routes,
                        enrolled: durable.enrolled, canUpgrade: durable.canUpgrade, error: result.error,
                        isManual: durable.isManual))
                } else {
                    completion(result)
                }
            }
        }
    }

    func remove(ownership expected: DulcetConnectionOwnership, routeID: String) -> DulcetConnectionsState? {
        guard let (id, request, identity) = saved(), ownership((id, request, identity)) == expected else { return restore() }
        return state(client.remove(accountId: id, anchorUrl: request.serverURL, username: request.username,
            serverIdentity: identity, routeId: routeID, allowLocalHttp: request.allowLocalHTTP),
            ownership: expected, request: request)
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
