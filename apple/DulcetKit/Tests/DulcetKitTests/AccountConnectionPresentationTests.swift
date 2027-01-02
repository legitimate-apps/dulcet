import Observation
import Foundation
import CoreGraphics
import ImageIO
import Security
import Testing
@testable import DulcetKit

@MainActor
@Test
func openingAccountPreservesAnUnsubmittedDraftWithoutPublishingKeystrokes() {
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(connector: connector)
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "http://localhost:4533"
    store.accountUsername = "listener"
    store.accountPassword = "fixture"
    store.accountAllowLocalHTTP = true
    let draft = DulcetAccountConnectRequest(serverURL: store.accountServerURL,
        username: store.accountUsername, password: store.accountPassword, allowLocalHTTP: true)
    #expect(source.currentSnapshot.accountForm == draft)
    // The store's last published snapshot is unchanged while typing.
    #expect(store.snapshot.accountForm == .empty)
    store.selectDestination(.listenNow)
    store.selectDestination(.settings)
    #expect(store.accountServerURL == draft.serverURL)
    #expect(store.accountUsername == draft.username)
    #expect(store.accountPassword == draft.password)
    #expect(store.accountAllowLocalHTTP)
    #expect(store.snapshot.accountForm == draft)
}

@MainActor
@Test
func authenticatedCanonicalUsernameIsSavedAndUsedWithoutClientCaseFolding() throws {
    for canonical in ["Canonical-Alice", nil] as [String?] {
        let connector = ControlledAccountConnector()
        let credentials = MemoryCredentialStore(persisted: nil)
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials))
        store.accountServerURL = "https://music.example.invalid"
        store.accountUsername = "ALIce"
        store.accountPassword = "fixture"
        store.submitAccountConnection()
        connector.complete(.connected(DulcetConnectedAccountSummary(serverName: "Music",
            normalizedServerURL: "https://music.example.invalid", canonicalUsername: canonical)))
        #expect(try credentials.load()?.username == (canonical ?? "ALIce"))
        #expect(store.accountUsername == (canonical ?? "ALIce"))
    }
}

@Test
func credentialBearingPresentationValuesCannotPrintCredentials() {
    let credentialValues = [
        "https://listener:request-secret@music.example.invalid",
        "print-canary-username",
        "print-canary-password",
    ]
    let request = DulcetAccountConnectRequest(
        serverURL: credentialValues[0],
        username: credentialValues[1],
        password: credentialValues[2],
        allowLocalHTTP: false
    )
    let snapshot = DulcetSnapshot(
        state: .accountConnectIdle,
        selectedDestination: .settings,
        accountConnected: false,
        connectivity: .unavailable,
        albums: [],
        looseTracks: [],
        recentlyAddedTracks: [],
        captureDate: Date(timeIntervalSince1970: 0),
        accountForm: request
    )
    var requestDump = ""
    var snapshotDump = ""
    dump(request, to: &requestDump)
    dump(snapshot, to: &snapshotDump)
    let rendered = [
        String(describing: request),
        String(reflecting: request),
        requestDump,
        String(describing: snapshot),
        String(reflecting: snapshot),
        snapshotDump,
    ]

    for value in credentialValues {
        #expect(rendered.allSatisfy { !$0.contains(value) })
    }
    #expect(rendered.allSatisfy { $0.contains("<redacted>") })
}

// Conditional presentation coverage: connector outcomes are injected, not production-derived.
// The connector controls completion timing/outcomes; credential stores control load/save results.
@Test @MainActor
func accountPresentationTransitionsGivenConnectorOutcomes() {
    let request = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid", username: "listener",
        password: "fixture-password", allowLocalHTTP: false
    )
    let success = DulcetAccountConnectOutcome.connected(DulcetConnectedAccountSummary(
        serverName: "Music", normalizedServerURL: request.serverURL
    ))
    // Not reached here, deliberately: accountConnectEmpty and the tlsUntrusted* states are fixture
    // variants rather than distinct live states, and accountRemoving/accountRemovalError belong to
    // account removal.

    func makeStore(
        _ connector: ControlledAccountConnector,
        credentials: any DulcetCredentialStoring = MemoryCredentialStore(persisted: nil)
    ) -> DulcetPresentationStore {
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(
            connector: connector, credentialStore: credentials
        ))
        store.accountServerURL = request.serverURL
        store.accountUsername = request.username
        store.accountPassword = request.password
        return store
    }

    // Each step is checked against the one state it must produce. A set of observed states would
    // accept two outcomes swapping their states, because the set is the same either way.
    let connector = ControlledAccountConnector()
    let credentials = MemoryCredentialStore(persisted: nil)
    let store = makeStore(connector, credentials: credentials)
    #expect(store.snapshot.state == .accountConnectIdle)
    store.submitAccountConnection()
    #expect(connector.requests == [request])
    #expect(store.snapshot.state == .accountConnecting)
    connector.complete(success)
    // A connection asked for on Connection lands on the library; this source has no library
    // browser, so the library it lands on is the connected empty one.
    #expect(store.snapshot.state == .emptyLibraryConnected)
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.accountConnected)
    #expect(credentials.saved == [request])

    // Reconstruct from credentials actually saved by the successful production submission.
    let restoredConnector = ControlledAccountConnector()
    let restored = makeStore(restoredConnector, credentials: credentials)
    #expect(restored.snapshot.accountConnection == .connecting)
    #expect(restoredConnector.requests == [request])

    // The oracle is written out per failure kind, deliberately not derived from `kind.family`:
    // derived from production, it would move with a broken production mapping and still agree.
    // transportCancelled is not an error presentation, and credentialPersistenceFailed is reached
    // below through a failing credential save rather than injected.
    let expectedState: [DulcetAccountFailureKind: DulcetPresentationState] = [
        .invalidServerURL: .accountErrorInput,
        .transportUnreachable: .accountErrorTransport,
        .transportTimeout: .accountErrorTransport,
        .localNetworkAccessDenied: .accountErrorTransport,
        .tlsUntrusted: .accountErrorSecurity,
        .localNetworkPolicyRejected: .accountErrorSecurity,
        .redirectRejected: .accountErrorSecurity,
        .malformedEnvelope: .accountErrorProtocol,
        .incompatibleProtocol: .accountErrorProtocol,
        .notASubsonicServer: .accountErrorProtocol,
        .serverIdentityChanged: .accountErrorProtocol,
        // An answer larger than this build reads is a fault in what came back, not in reaching the
        // server or in the server's own verdict: a protocol error.
        .responseTooLarge: .accountErrorProtocol,
        .knownServerError: .accountErrorServer,
        .unknownServerError: .accountErrorServer,
        // A failure the core named but this build cannot: shown as the server's failure, with the
        // advice to update, never as a wrong specific cause.
        .unrecognizedFailure: .accountErrorServer,
        .invalidCredentials: .accountErrorAuthentication,
        .deviceRemoved: .accountErrorAuthentication,
        .tokenAuthenticationUnsupported: .accountErrorAuthentication,
        .forbidden: .accountErrorAuthentication,
        .unsupportedAuthenticationChallenge: .accountErrorAuthentication,
        .crossOriginRedirectRejected: .accountErrorAuthentication,
        .capabilityUnsupported: .accountErrorCapability,
        .localPersistenceFailed: .accountErrorPersistence,
    ]
    let injected = DulcetAccountFailureKind.allCases.filter {
        $0 != .transportCancelled && $0 != .credentialPersistenceFailed
    }
    #expect(Set(injected) == Set(expectedState.keys), "every injected failure kind has an expected state")
    for kind in injected {
        let failingConnector = ControlledAccountConnector()
        let failed = makeStore(failingConnector)
        failed.submitAccountConnection()
        #expect(failingConnector.requests == [request])
        failingConnector.complete(.failed(DulcetAccountErrorPresenter.presentation(
            for: DulcetAccountErrorContext(kind: kind, serverName: "Music")
        )))
        #expect(failed.snapshot.state == expectedState[kind], "\(kind)")
    }

    let persistenceConnector = ControlledAccountConnector()
    let persistenceFailed = makeStore(
        persistenceConnector, credentials: Conf09bFailingSaveCredentialStore()
    )
    persistenceFailed.submitAccountConnection()
    #expect(persistenceConnector.requests == [request])
    persistenceConnector.complete(success)
    #expect(persistenceFailed.snapshot.state == .accountErrorPersistence)
}

/// A saved account whose Keychain item cannot be read at launch -- the pointer survived and the
/// item did not, as a backup restored to another device leaves it, since the item is this-device-only
/// -- enters the persistence error, and says what happened: nothing was just accepted or saved, so
/// the save failure's copy, which says the server let the person in, would be false.
@Test @MainActor
func aSavedAccountThatCannotBeReadAtLaunchIsNotDescribedAsAFailedSave() {
    let unreadable = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        credentialStore: Conf09bUnreadableCredentialStore()
    ))
    #expect(unreadable.snapshot.state == .accountErrorPersistence)
    guard case let .failed(failure) = unreadable.snapshot.accountConnection else {
        Issue.record("An unreadable saved account must enter the persistence error; it entered \(unreadable.snapshot.accountConnection)")
        return
    }
    #expect(failure.kind == .credentialPersistenceFailed)
    #expect(failure.title == "Your Saved Account Could Not Be Opened")

    let saveFailure = DulcetAccountErrorPresenter.presentation(for: DulcetAccountErrorContext(
        kind: .credentialPersistenceFailed, serverName: "Music"
    ))
    #expect(saveFailure.title == "The Account Could Not Be Saved")
    #expect(failure.message != saveFailure.message)
    #expect(failure.recovery != saveFailure.recovery)
}

@MainActor
private final class Conf09bUnreadableCredentialStore: DulcetCredentialStoring {
    func load() throws -> DulcetAccountConnectRequest? {
        throw DulcetCredentialStoreError.credentialMissing
    }
    func save(_ request: DulcetAccountConnectRequest) throws {}
    func delete() throws {}
}

@MainActor
private final class Conf09bFailingSaveCredentialStore: DulcetCredentialStoring {
    func load() throws -> DulcetAccountConnectRequest? { nil }
    func save(_ request: DulcetAccountConnectRequest) throws {
        throw DulcetCredentialStoreError.missingDataProtectionKeychainEntitlement
    }
    func delete() throws {}
}

@Test @MainActor
func accountConnectSurfacePublishesProgressAndCancelsTheActiveOperation() {
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(connector: connector)
    let store = DulcetPresentationStore(source: source)

    #expect(store.snapshot.state == .accountConnectIdle)

    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "correct horse battery staple"
    store.submitAccountConnection()

    #expect(store.snapshot.state == .accountConnecting)
    #expect(connector.requests == [DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "correct horse battery staple",
        allowLocalHTTP: false
    )])
    #expect(connector.operation.cancelCount == 0)

    store.cancelAccountConnection()

    #expect(connector.operation.cancelCount == 1)
}

@Test @MainActor
func productionDataSourceKeepsDestinationAndRenderedStateInAgreement() {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)

    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))

    let expectations: [(DulcetSidebarDestination, DulcetPresentationState)] = [
        (.library, .libraryLoading),
        (.search, .searchIdle),
        (.nowPlaying, .nowPlayingUnavailable),
    ]
    for (destination, expectedState) in expectations {
        store.selectDestination(destination)

        #expect(store.snapshot.selectedDestination == destination)
        #expect(store.snapshot.state == expectedState)
    }
}

/// Connection reached from another destination publishes the state its account status renders. A
/// connection made on Connection lands on the library, so the person returns to Connection from
/// there: the surface shows "Connected to" and Sign Out, and the published state must say
/// connected too, not idle. Before this, every status reached Connection from the library as
/// `accountConnectIdle`.
@Test @MainActor
func connectionReachedFromTheLibraryPublishesTheStateItsStatusRenders() {
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: ControlledLibraryBrowser(),
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    #expect(store.snapshot.state == .accountConnectIdle)
    store.selectDestination(.library)
    store.selectDestination(.settings)
    #expect(store.snapshot.state == .accountConnectIdle, "the control: no account is idle from anywhere")

    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    #expect(store.snapshot.selectedDestination == .library, "a connection made on Connection lands on the library")

    store.selectDestination(.settings)
    #expect(store.snapshot.selectedDestination == .settings)
    #expect(store.snapshot.state == .accountConnected)
    guard case .connected = store.snapshot.accountConnection else {
        Issue.record("the account must still be connected; status \(store.snapshot.accountConnection)")
        return
    }
}

@Test @MainActor
func connectedLibraryPublishesReadThroughContentAndCancelsWhenLeaving() {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))

    store.selectDestination(.library)
    #expect(store.snapshot.state == .libraryLoading)
    #expect(libraryBrowser.requests.single?.providerInstanceID == "provider-instance-fixture")
    #expect(libraryBrowser.requests.single?.normalizedServerURL == "https://music.example.invalid")

    let album = fixtureLibraryAlbum()
    libraryBrowser.complete(.loaded(
        musicFolders: [DulcetMusicFolder(
            id: DulcetProviderItemID(
                providerInstanceID: "provider-instance-fixture",
                rawID: "folder:opaque"
            ),
            name: "Primary"
        )],
        artists: [DulcetArtist(
            id: DulcetProviderItemID(
                providerInstanceID: "provider-instance-fixture",
                rawID: "artist:opaque"
            ),
            name: "Opaque Artist",
            mediaSourceID: nil
        )],
        albums: [album]
    ))

    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.snapshot.albums == [album])
    #expect(store.snapshot.artists.map(\.name) == ["Opaque Artist"])

    // Re-entering a library that is already held redraws it without contacting the server, so
    // there is no second request and nothing in flight for the next departure to cancel. This
    // previously asserted the opposite — that re-entry starts a read and leaving cancels it —
    // which was the defect, not the contract. The cancellation control it carried now lives in
    // `leavingTheLibraryCancelsAReadThatHasNotFinished`, where a read really is in flight.
    store.selectDestination(.library)
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.snapshot.albums == [album])
    #expect(libraryBrowser.requests.count == 1)
    #expect(libraryBrowser.operations.last?.cancelCount == 0)
    store.selectDestination(.search)
    #expect(libraryBrowser.requests.count == 1)
    #expect(libraryBrowser.operations.last?.cancelCount == 0)
    #expect(store.snapshot.state == .searchIdle)
    #expect(store.snapshot.selectedDestination == .search)
}

@Test @MainActor
func playbackSurfaceIntentsReachTheSinglePlaybackControllerBoundary() throws {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        playbackController: playback,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    #expect(playback.configuredProviderInstanceID == "provider-instance-fixture")

    store.selectDestination(.library)
    let album = fixtureLibraryAlbum()
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [], albums: [album]))
    #expect(playback.restoredCatalogs.last?.map(\.id) == album.tracks.map(\.id))

    store.playLibrary(shuffle: true)
    let libraryIntent = try #require(playback.queueIntents.last)
    #expect(libraryIntent.sourceKind == .library)
    #expect(libraryIntent.sourceID == nil)
    #expect(libraryIntent.tracks.map(\.id) == album.tracks.map(\.id))
    #expect(libraryIntent.startIndex == nil)
    #expect(libraryIntent.shuffle)

    // A tap in Songs, the server's or a picked library's: the song with those around it.
    let songs = (0 ..< 2_000).map { index in
        DulcetTrack(id: .init(providerInstanceID: "server", rawID: "s\(index)"), title: "Song", credits: [], albumTitle: nil,
            duration: .seconds(1), mediaSourceID: nil, artwork: DulcetArtwork(seed: "s", palette: .indigoCoral))
    }
    store.playSong(songs[1_000], inMyLibrary: songs, sourceName: "Songs")
    let songIntent = try #require(playback.queueIntents.last)
    #expect(songIntent.tracks.map(\.id) == songs[900 ..< 1_500].map(\.id))
    #expect(songIntent.startIndex == 100)
    #expect(songIntent.isSongChosen)

    store.selectDestination(.library)
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [], albums: [album]))
    store.selectAlbum(album.id)
    #expect(store.snapshot.albums.map(\.id) == [album.id])
    store.playAlbum(album.id, shuffle: false)
    let albumIntent = try #require(playback.queueIntents.last)
    #expect(albumIntent.sourceKind == .album)
    #expect(albumIntent.sourceID == album.id)
    #expect(albumIntent.tracks.map(\.id) == album.tracks.map(\.id))
    #expect(albumIntent.startIndex == 0)
    #expect(!albumIntent.shuffle)

    store.selectDestination(.library)
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [], albums: [album]))
    store.selectAlbum(album.id)
    store.playAlbum(album.id, shuffle: true)
    let shuffledAlbumIntent = try #require(playback.queueIntents.last)
    #expect(shuffledAlbumIntent.sourceKind == .album)
    #expect(shuffledAlbumIntent.sourceID == album.id)
    #expect(shuffledAlbumIntent.startIndex == nil)
    #expect(shuffledAlbumIntent.shuffle)

    store.selectDestination(.library)
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [], albums: [album]))
    store.selectAlbum(album.id)
    store.activateTrack(albumID: album.id, trackID: album.tracks[0].id)
    let rowIntent = try #require(playback.queueIntents.last)
    #expect(rowIntent.sourceKind == .album)
    #expect(rowIntent.sourceID == album.id)
    #expect(rowIntent.startIndex == 0)
    #expect(!rowIntent.shuffle)

    let controls: [DulcetPlaybackControlIntent] = [
        .play,
        .pause,
        .next,
        .previous,
        .seek(.seconds(42)),
        .setShuffle(true),
        .cycleRepeat,
    ]
    for control in controls {
        store.sendPlaybackControl(control)
    }
    #expect(playback.controlIntents == controls)
}

@Test @MainActor
func downloadSurfaceIntentAndDurableStateReachTheDownloadControllerBoundary() throws {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let downloads = ControlledDownloadController()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        downloadController: downloads,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    #expect(store.downloadsEnabled)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    #expect(downloads.configuredAccount?.providerInstanceID == "provider-instance-fixture")

    store.selectDestination(.library)
    let album = fixtureLibraryAlbum()
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [], albums: [album]))
    store.downloadTrack(album.tracks[0].id)
    #expect(downloads.requestedTracks.map(\.id) == [album.tracks[0].id])

    downloads.publish(.downloaded, for: album.tracks[0].id)
    let renderedTrack = try #require(store.snapshot.albums.first?.tracks.first)
    #expect(renderedTrack.downloadState == .downloaded)

    downloads.downloadsEnabled = false
    #expect(!store.downloadsEnabled)
}

@Test @MainActor
func neverPlayedControllerRemainsUnavailableAfterConnectionAndLibraryLoad() {
    let connector = ControlledAccountConnector()
    let browser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: browser,
        playbackController: playback,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    ))
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.library)
    let album = fixtureLibraryAlbum()
    browser.complete(.loaded(musicFolders: [], artists: [], albums: [album]))

    #expect(playback.configuredProviderInstanceID == "provider-instance-fixture")
    #expect(playback.restoredCatalogs.count == 1)
    #expect(playback.restoredCatalogs.first == album.tracks)
    #expect(playback.queueIntents.isEmpty)
    #expect(playback.controlIntents.isEmpty)
    #expect(playback.currentPresentation == .unavailable)
    store.selectDestination(.nowPlaying)
    #expect(store.snapshot.selectedDestination == .nowPlaying)
    #expect(store.snapshot.state == .nowPlayingUnavailable)
    #expect(store.snapshot.nowPlaying == nil)
}

@Test(arguments: [DulcetPlaybackSurfaceStatus.ready, .failed]) @MainActor
func missingPreviouslyPresentedItemRemainsAPlaybackFailure(status: DulcetPlaybackSurfaceStatus) {
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: playback
    ))
    let album = fixtureLibraryAlbum()
    let item = DulcetNowPlaying(
        sessionID: DulcetPlaybackSessionID("session-before-item-loss"),
        current: album.tracks[0],
        queue: album.tracks,
        elapsed: .seconds(1),
        isPlaying: true,
        outputName: "Fixture output",
        volume: 1,
        audioFormat: DulcetAudioFormat(codec: "FLAC", sampleRateKilohertz: 44.1),
        phase: .progressing,
        seekability: .seekable,
        progressBegan: true
    )
    store.selectDestination(.nowPlaying)
    playback.publish(DulcetPlaybackPresentation(status: .ready, nowPlaying: item))
    #expect(store.snapshot.state == .nowPlaying)
    #expect(store.snapshot.nowPlaying?.sessionID == item.sessionID)
    #expect(store.snapshot.nowPlaying?.progressBegan == true)

    playback.publish(DulcetPlaybackPresentation(status: status, nowPlaying: nil))
    #expect(playback.currentPresentation.status == status)
    #expect(playback.currentPresentation.nowPlaying == nil)
    #expect(store.snapshot.state == .nowPlayingFailed)
    #expect(store.snapshot.nowPlaying == nil)
    store.selectDestination(.library)
    store.selectDestination(.nowPlaying)
    #expect(store.snapshot.state == .nowPlayingFailed)
}

@Test @MainActor
func nowPlayingMetadataIsWithheldUntilThePlaybackControllerPublishesReady() {
    let playback = ControlledPlaybackController()
    let source = DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: playback
    )
    let store = DulcetPresentationStore(source: source)
    let album = fixtureLibraryAlbum()
    let nowPlaying = DulcetNowPlaying(
        sessionID: DulcetPlaybackSessionID("session-ready"),
        current: album.tracks[0],
        queue: album.tracks,
        elapsed: .zero,
        isPlaying: true,
        outputName: "Fixture output",
        volume: 1,
        audioFormat: DulcetAudioFormat(codec: "FLAC", sampleRateKilohertz: 44.1),
        phase: .ready,
        seekability: .seekable,
        progressBegan: false
    )

    store.selectDestination(.nowPlaying)
    playback.publish(DulcetPlaybackPresentation(status: .preparing, nowPlaying: nowPlaying))
    #expect(store.snapshot.state == .nowPlayingPreparing)
    #expect(store.snapshot.nowPlaying == nil)

    playback.publish(DulcetPlaybackPresentation(status: .failed, nowPlaying: nowPlaying))
    #expect(store.snapshot.state == .nowPlayingFailed)
    #expect(store.snapshot.nowPlaying == nil)

    playback.publish(DulcetPlaybackPresentation(status: .ready, nowPlaying: nowPlaying))
    #expect(store.snapshot.state == .nowPlaying)
    #expect(store.snapshot.nowPlaying?.sessionID == DulcetPlaybackSessionID("session-ready"))

    store.sendPlaybackControl(.pause)
    #expect(playback.controlIntents == [.pause])
    #expect(store.snapshot.nowPlaying?.isPlaying == true)
}

@Test @MainActor
func serverSearchDebouncesCancelsAndPagesEachResultTypeIndependently() async throws {
    #expect(DulcetAccountDataSource.defaultSearchDebounce == .milliseconds(250))
    let connector = ControlledAccountConnector()
    let search = ControlledServerSearch()
    let source = DulcetAccountDataSource(
        connector: connector,
        serverSearch: search,
        searchDebounce: .zero,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.search)

    store.searchQuery = "a"
    await settleSearchTask()
    #expect(search.requests.isEmpty)
    #expect(store.snapshot.state == .searchIdle)

    store.searchQuery = "at"
    await settleSearchTask(until: { search.requests.count == 1 })
    // `#require`, not `#expect`: after an expired settle the subscripts below would trap, which
    // ends the whole test process with no test named.
    try #require(search.requests.count == 1)
    #expect(search.requests[0].query == "at")
    #expect(search.requests[0].artistCount == 20)
    #expect(search.requests[0].albumCount == 20)
    #expect(search.requests[0].trackCount == 20)

    store.searchQuery = "atlas"
    await settleSearchTask(until: { search.requests.count == 2 })
    try #require(search.requests.count == 2)
    try #require(search.operations.count == 2)
    #expect(search.operations[0].cancelCount == 1)
    #expect(search.requests[1].query == "atlas")
    #expect(search.requests[1].providerInstanceID == "provider-instance-fixture")
    #expect(search.requests[1].username == "listener")
    #expect(search.requests[1].password == "fixture-password")

    search.complete(at: 0, .loaded(searchPage(
        results: [searchResult(id: "stale", title: "Stale")]
    )))
    #expect(store.snapshot.state == .searchLoading)
    #expect(store.snapshot.searchResults.isEmpty)

    search.complete(at: 1, .loaded(searchPage(
        results: [searchResult(id: "track:one", title: "Atlas")],
        trackHasMore: true
    )))
    #expect(store.snapshot.state == .searchResults)
    #expect(store.snapshot.searchResults.map(\.id.rawID) == ["track:one"])
    #expect(store.snapshot.searchHasMoreKinds == [.track])

    store.loadMoreSearchResults(.track)
    try #require(search.requests.count == 3)
    #expect(search.requests[2].trackCount == 20)
    #expect(search.requests[2].trackOffset == 1)
    #expect(search.requests[2].artistCount == 0)
    #expect(search.requests[2].albumCount == 0)
    search.complete(at: 2, .loaded(searchPage(results: [
        searchResult(id: "track:one", title: "Atlas Updated"),
        searchResult(id: "track:two", title: "Atlas North"),
    ])))
    #expect(store.snapshot.searchResults.map(\.title) == ["Atlas Updated", "Atlas North"])
    #expect(store.snapshot.searchHasMoreKinds.isEmpty)

    store.searchQuery = "another"
    await settleSearchTask(until: { search.requests.count == 4 })
    try #require(search.requests.count == 4)
    try #require(search.operations.count == 4)
    store.selectDestination(.nowPlaying)
    #expect(search.operations[3].cancelCount == 1)
    #expect(store.snapshot.state == .nowPlayingUnavailable)
}

/// A person typing into search drives one store write per character, and every one of those
/// writes republishes a snapshot that carries a query string back to the text field. If a
/// publication ever carried a query composed before the character that triggered it, the field
/// would be reset to older text and the person would lose what they had just typed.
///
/// One apple-ci run read the field mid-typing and reported six of nine characters, which looks
/// exactly like that. It is not: traced against the app's own text binding on an iPad Pro 11-inch
/// (M5) simulator, with per-keystroke cost induced at 0, 20, 60, 150, 400 and 1000 ms, all 217
/// publications echoed the live query and no value regressed across 84 keystrokes. This pins that
/// property so a future change -- capturing the query when a request starts, say, instead of
/// reading it at publish time -- fails here in milliseconds rather than as a rare UI flake.
@Test @MainActor
func searchPublicationNeverCarriesAQueryOlderThanTheTypedText() async {
    let connector = ControlledAccountConnector()
    let search = ControlledServerSearch()
    let source = DulcetAccountDataSource(
        connector: connector,
        serverSearch: search,
        searchDebounce: .zero,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.search)

    // One write per character, as the text field produces them. Checking after every character is
    // the point: an overwrite would be repaired by the next character if only the end were
    // checked, so the final value alone cannot see it.
    var typed = ""
    for character in "atlas" {
        typed.append(character)
        store.searchQuery = typed
        #expect(store.searchQuery == typed)
        #expect(store.snapshot.searchQuery == typed)
    }

    // A publication that arrives after further typing must still carry the later text. The
    // in-flight request was composed for "atlas"; completing it once the person has typed more
    // must not put "atlas" back in the field.
    await settleSearchTask(until: { search.requests.count == 1 })
    #expect(search.requests.first?.query == "atlas")
    store.searchQuery = "atlas north"
    await settleSearchTask(until: { search.requests.count == 2 })
    search.complete(at: search.requests.count - 1, .loaded(searchPage(
        results: [searchResult(id: "track:one", title: "Atlas North")]
    )))
    #expect(store.snapshot.state == .searchResults)
    #expect(store.searchQuery == "atlas north")
    #expect(store.snapshot.searchQuery == "atlas north")

    // Clearing is a genuine source-initiated change and must still reach the field, so the
    // property above cannot be satisfied by refusing to apply snapshots at all.
    store.searchQuery = ""
    #expect(store.searchQuery.isEmpty)
    #expect(store.snapshot.searchQuery.isEmpty)
    #expect(store.snapshot.state == .searchIdle)
}

// Synthetic offset-respecting server rows, not an observed reference-server response.
@Test(arguments: [false, true]) @MainActor
func searchConsumedRowsReachLaterUniqueResultsForEveryKind(crossPageOverlap: Bool) async throws {
    // Internally unique pages with five cross-page overlaps exercise the caller's merge too.
    let firstPage: [String] = crossPageOverlap ? (0..<20).map { String($0) } : Array(repeating: "A", count: 20)
    let secondPage: [String] = crossPageOverlap ? (15..<35).map { String($0) } : Array(repeating: "B", count: 20)
    let rows = firstPage + secondPage + ["C"]
    let connector = ControlledAccountConnector()
    let search = ControlledServerSearch()
    let source = DulcetAccountDataSource(
        connector: connector, serverSearch: search, searchDebounce: .zero,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music", normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.search)
    store.searchQuery = "atlas"
    await settleSearchTask(until: { search.requests.count == 1 })

    func respond(_ index: Int) {
        guard search.requests.indices.contains(index) else {
            Issue.record("no search request at index \(index); \(search.requests.count) were issued")
            return
        }
        let request = search.requests[index]
        let artists = Array(rows.dropFirst(request.artistOffset).prefix(request.artistCount))
        let albums = Array(rows.dropFirst(request.albumOffset).prefix(request.albumCount))
        let tracks = Array(rows.dropFirst(request.trackOffset).prefix(request.trackCount))
        search.complete(at: index, .loaded(rawSearchPage(artists: artists, albums: albums, tracks: tracks)))
    }
    respond(0)
    for kind in [DulcetSearchResultKind.artist, .album, .track] {
        var offsets: [Int] = [0]
        // Bounded driver: with intra-page duplicates, the old caller stalls at 2 before C.
        for _ in 0..<5 where store.snapshot.searchHasMoreKinds.contains(kind) {
            let index = search.requests.count
            store.loadMoreSearchResults(kind)
            let request = try #require(search.requests.last)
            offsets.append(kind == .artist ? request.artistOffset : kind == .album ? request.albumOffset : request.trackOffset)
            respond(index)
        }
        #expect(offsets == [0, 20, 40])
        var seen: Set<String> = []
        let expectedIDs = rows.filter { seen.insert($0).inserted }.map { "\(kind)-\($0)" }
        #expect(store.snapshot.searchResults.filter { $0.kind == kind }.map(\.id.rawID) == expectedIDs)
        #expect(!store.snapshot.searchHasMoreKinds.contains(kind))
    }
}

@Test @MainActor
func searchRepeatedFullPagesAreOneRequestPerActivationAndFailuresPreserveCursors() async throws {
    let connector = ControlledAccountConnector()
    let search = ControlledServerSearch()
    let source = DulcetAccountDataSource(
        connector: connector, serverSearch: search, searchDebounce: .zero,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music", normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.search)
    store.searchQuery = "atlas"
    await settleSearchTask(until: { search.requests.count == 1 })
    let repeated = Array(repeating: "A", count: 20)
    search.complete(at: 0, .loaded(rawSearchPage(artists: repeated, albums: repeated, tracks: repeated)))
    for kind in [DulcetSearchResultKind.artist, .album, .track] {
        func offset(_ request: DulcetSearchPageRequest) -> Int {
            kind == .artist ? request.artistOffset : kind == .album ? request.albumOffset : request.trackOffset
        }
        for pageIndex in 1...5 {
            let index = search.requests.count
            store.loadMoreSearchResults(kind)
            #expect(search.requests.count == index + 1)
            #expect(offset(try #require(search.requests.last)) == pageIndex * 20)
            store.loadMoreSearchResults(kind)
            #expect(search.requests.count == index + 1, "in-flight activation must not start another request")
            search.complete(at: index, .loaded(rawSearchPage(
                artists: kind == .artist ? repeated : [],
                albums: kind == .album ? repeated : [],
                tracks: kind == .track ? repeated : []
            )))
            await settleSearchTask()
            #expect(search.requests.count == index + 1, "completion must not automatically page again")
            #expect(store.snapshot.searchHasMoreKinds.contains(kind))
        }
        let failedIndex = search.requests.count
        store.loadMoreSearchResults(kind)
        #expect(offset(try #require(search.requests.last)) == 120)
        search.complete(at: failedIndex, .failed(DulcetSearchFailure(kind: .timeout)))
        store.loadMoreSearchResults(kind)
        #expect(offset(try #require(search.requests.last)) == 120)
        search.complete(at: failedIndex + 1, .loaded(rawSearchPage(artists: [], albums: [], tracks: [])))
        #expect(!store.snapshot.searchHasMoreKinds.contains(kind))
    }
    // New query resets all cursors. A stale completion cannot advance the new generation.
    let initialIndex = search.requests.count
    store.searchQuery = "new query"
    await settleSearchTask(until: { search.requests.count == initialIndex + 1 })
    let request = try #require(search.requests.last)
    let resetOffsets: [Int] = [request.artistOffset, request.albumOffset, request.trackOffset]
    #expect(resetOffsets == [0, 0, 0])
    search.complete(at: 0, .loaded(rawSearchPage(artists: repeated, albums: repeated, tracks: repeated)))
    search.complete(at: initialIndex, .loaded(rawSearchPage(artists: ["Z"], albums: repeated, tracks: repeated)))
    for kind in [DulcetSearchResultKind.album, .track] {
        let index = search.requests.count
        store.loadMoreSearchResults(kind)
        let next = try #require(search.requests.last)
        #expect((kind == .album ? next.albumOffset : next.trackOffset) == 20)
        search.complete(at: index, .loaded(rawSearchPage(artists: [], albums: [], tracks: [])))
    }
}

/// Stands in for the core page DTO, which the app target conforms with an empty extension.
private struct SearchPageCountsFixture: DulcetSearchPageCounts {
    var artistResultCount: Int32 = 1
    var albumResultCount: Int32 = 2
    var trackResultCount: Int32 = 3
    var artistConsumedRowCount: Int32 = 20
    var albumConsumedRowCount: Int32 = 15
    var trackConsumedRowCount: Int32 = 7
    var artistHasMore = true
    var albumHasMore = false
    var trackHasMore = true
}

// Every count differs, so crossing any two kinds -- or a result count with a consumed-row count --
// reads back a different number. The data source advances each kind's cursor by the consumed-row
// count, so a crossed count here sends one kind's offset to another kind. Three booleans cannot all
// differ, so the has-more flags are checked once per kind with only that kind set: any two crossed
// kinds then move the one `true` in at least one of the three pages.
@Test
func searchPageCountsCrossTheCoreBoundaryUnderTheirOwnKinds() {
    let page = DulcetSearchPage(results: [], counts: SearchPageCountsFixture())
    let resultCounts: [Int] = [page.artistResultCount, page.albumResultCount, page.trackResultCount]
    let consumedRows: [Int] = [page.artistConsumedRowCount, page.albumConsumedRowCount, page.trackConsumedRowCount]
    #expect(resultCounts == [1, 2, 3])
    #expect(consumedRows == [20, 15, 7])

    for kind in 0..<3 {
        var fixture = SearchPageCountsFixture()
        fixture.artistHasMore = kind == 0
        fixture.albumHasMore = kind == 1
        fixture.trackHasMore = kind == 2
        let flagged = DulcetSearchPage(results: [], counts: fixture)
        let hasMore: [Bool] = [flagged.artistHasMore, flagged.albumHasMore, flagged.trackHasMore]
        #expect(hasMore == (0..<3).map { $0 == kind }, "has-more with only kind \(kind) set")
    }
}

@MainActor
private func rawSearchPage(artists: [String], albums: [String], tracks: [String]) -> DulcetSearchPage {
    func unique(_ rows: [String], _ kind: DulcetSearchResultKind) -> [DulcetSearchResult] {
        var seen: Set<String> = []
        return rows.filter { seen.insert($0).inserted }.map {
            searchResult(id: "\(kind)-\($0)", title: $0, kind: kind)
        }
    }
    let artistResults = unique(artists, .artist)
    let albumResults = unique(albums, .album)
    let trackResults = unique(tracks, .track)
    return DulcetSearchPage(
        results: artistResults + albumResults + trackResults,
        artistResultCount: artistResults.count,
        albumResultCount: albumResults.count,
        trackResultCount: trackResults.count,
        artistConsumedRowCount: artists.count,
        albumConsumedRowCount: albums.count,
        trackConsumedRowCount: tracks.count,
        artistHasMore: artists.count == 20,
        albumHasMore: albums.count == 20,
        trackHasMore: tracks.count == 20
    )
}

@Test(arguments: [DulcetPlaybackStartNavigation.stayOnCurrentSurface, .showNowPlaying]) @MainActor
func searchResultActivationRoutesTracksAlbumsAndArtistsThroughPresentationIntent(
    navigation: DulcetPlaybackStartNavigation
) async throws {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let search = ControlledServerSearch()
    let playback = ControlledPlaybackController()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        serverSearch: search,
        playbackController: playback,
        searchDebounce: .zero,
        providerInstanceIDFactory: { "provider-instance-fixture" },
        playbackStartNavigation: navigation
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))

    let album = fixtureLibraryAlbum()
    let artistID = try #require(album.credits.first?.id)
    let artist = DulcetArtist(id: artistID, name: "Opaque Artist", mediaSourceID: nil)
    store.selectDestination(.library)
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [artist], albums: [album]))

    store.selectDestination(.search)
    store.searchQuery = "opaque"
    await settleSearchTask(until: { search.requests.count == 1 })
    let firstTrack = searchResult(id: "track:search-one", title: "Opaque One")
    let secondTrack = searchResult(id: "track:search-two", title: "Opaque Two")
    let missingDurationTrack = searchResult(
        id: "track:missing-duration",
        title: "Missing Duration",
        duration: nil
    )
    let albumResult = searchResult(
        id: album.id.rawID,
        title: album.title,
        kind: .album,
        duration: album.duration
    )
    let artistResult = searchResult(
        id: artist.id.rawID,
        title: artist.name,
        kind: .artist,
        duration: nil
    )
    search.complete(at: 0, .loaded(searchPage(results: [
        firstTrack,
        secondTrack,
        missingDurationTrack,
        albumResult,
        artistResult,
    ])))

    store.activateSearchResult(missingDurationTrack.id)
    #expect(playback.queueIntents.last?.tracks.map(\.id) == [missingDurationTrack.id], "the song alone, not the other hits")
    #expect(playback.queueIntents.last?.startIndex == 0)
    #expect(playback.queueIntents.last?.tracks.last?.duration == nil)
    #expect(playback.queueIntents.count == 1)
    #expect(store.snapshot.selectedDestination == (navigation == .showNowPlaying ? .nowPlaying : .search))

    // TV opens Now Playing after Play; return to Search before activating another result.
    store.selectDestination(.search)
    store.activateSearchResult(secondTrack.id)
    #expect(playback.queueIntents.count == 2)
    let queueIntent = try #require(playback.queueIntents.last)
    #expect(queueIntent.sourceKind == .search)
    #expect(queueIntent.sourceID == nil)
    #expect(queueIntent.tracks.map(\.id) == [secondTrack.id])
    #expect(queueIntent.startIndex == 0)

    store.selectDestination(.search)
    store.activateSearchResult(albumResult.id)
    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.snapshot.selectedAlbum?.id == album.id)

    store.selectDestination(.search)
    store.activateSearchResult(artistResult.id)
    #expect(store.snapshot.state == .artistDetail)
    #expect(store.snapshot.selectedArtist == artist)
}

// Regression coverage for a navigation deadlock: PresentationStore.selectDestination moves its own
// `selectedDestination` before the data source has published anything, so any destination handler
// that silently returns without publishing leaves the sidebar highlight and the published snapshot
// disagreeing forever (only a relaunch clears it). openSearch()'s fast path used to be reachable
// with a stale `currentSnapshot.selectedDestination`, because it delegates to startInitialSearch(),
// which guards on that same snapshot before anything has republished it.
@Test @MainActor
func navigatingBackToSearchAfterCancellingAPendingQueryStillPublishesSearch() {
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(
        connector: connector,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))

    store.selectDestination(.search)
    store.searchQuery = "so"
    #expect(store.snapshot.state == .searchLoading)

    // Navigate away before the debounced request ever fires. cancelSearchRequest() cancels the
    // pending work but does not clear searchResults, so entry condition (a) is now armed: a
    // trimmed query of at least two characters, an empty result set, and no failure.
    store.selectDestination(.settings)
    #expect(store.snapshot.selectedDestination == .settings)

    store.selectDestination(.search)

    #expect(store.selectedDestination == .search)
    #expect(store.snapshot.selectedDestination == .search)
}

@Test @MainActor
func navigatingBackToSearchAfterAZeroResultQueryStillPublishesSearch() async {
    let connector = ControlledAccountConnector()
    let search = ControlledServerSearch()
    let source = DulcetAccountDataSource(
        connector: connector,
        serverSearch: search,
        searchDebounce: .zero,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))

    store.selectDestination(.search)
    store.searchQuery = "zz"
    await settleSearchTask(until: { search.requests.count == 1 })
    search.complete(at: 0, .loaded(searchPage(results: [])))

    #expect(store.snapshot.state == .searchEmpty)
    #expect(store.snapshot.searchResults.isEmpty)

    // Entry condition (b): a query that legitimately returned zero results leaves searchResults
    // empty and searchFailure nil, the same shape openSearch() reads to decide it can start a
    // fresh search inline instead of publishing the destination move itself.
    store.selectDestination(.settings)
    store.selectDestination(.search)

    #expect(store.selectedDestination == .search)
    #expect(store.snapshot.selectedDestination == .search)
}

@Test
func credentialBearingSearchRequestCannotPrintCredentials() {
    let request = DulcetSearchPageRequest(
        providerInstanceID: "provider-fixture",
        normalizedServerURL: "https://music.example.invalid",
        username: "search-user-canary",
        password: "search-password-canary",
        allowLocalHTTP: false,
        query: "atlas",
        artistCount: 20,
        artistOffset: 0,
        albumCount: 20,
        albumOffset: 0,
        trackCount: 20,
        trackOffset: 0
    )
    var renderedDump = ""
    dump(request, to: &renderedDump)
    let rendered = [String(describing: request), String(reflecting: request), renderedDump]

    #expect(rendered.allSatisfy { !$0.contains("search-user-canary") })
    #expect(rendered.allSatisfy { !$0.contains("search-password-canary") })
    #expect(rendered.allSatisfy { $0.contains("<redacted>") })
}

@Test @MainActor
func accountRemovalTimeoutRecoversFromUncooperativeDownloadCleanup() async throws {
    let connector = ControlledAccountConnector()
    let downloads = ControlledDownloadController()
    downloads.suspendRemoval = true
    let source = DulcetAccountDataSource(
        connector: connector,
        downloadController: downloads,
        accountRemovalTimeout: .milliseconds(50)
    )
    let store = DulcetPresentationStore(source: source)
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music", normalizedServerURL: "https://music.example.invalid"
    )))
    store.removeAccount()
    // This continuation ignores cancellation and does not return during the deadline.
    defer { downloads.removalContinuation?.resume(returning: true) }
    try await awaitAccountRemovalSettled(store)
    #expect(downloads.removeAccountDataCount == 1)
    #expect(store.snapshot.accountRemoval == .failed)
    #expect(store.snapshot.state == .accountRemovalError)
    store.dismissAccountRemovalFailure()
    store.selectDestination(.library)
    #expect(store.selectedDestination == .library)
    #expect(store.snapshot.accountRemoval == .idle)
}

@Test @MainActor
func accountRemovalCancellationRecoversBeforeUncooperativeCleanupReturns() async throws {
    let connector = ControlledAccountConnector()
    let credentials = MemoryCredentialStore(persisted: nil)
    let downloads = ControlledDownloadController()
    downloads.suspendRemoval = true
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials,
        downloadController: downloads,
        accountRemovalTimeout: .seconds(60)
    )
    let store = DulcetPresentationStore(source: source)
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music", normalizedServerURL: "https://music.example.invalid"
    )))
    store.removeAccount()
    let startDeadline = ContinuousClock.now + .seconds(5)
    while downloads.removalContinuation == nil && ContinuousClock.now < startDeadline {
        try await Task.sleep(for: .milliseconds(10))
    }
    #expect(downloads.removalContinuation != nil)
    source.cancelAccountRemoval()
    try await awaitAccountRemovalSettled(store)
    #expect(store.snapshot.accountRemoval == .failed)
    #expect(store.snapshot.state == .accountRemovalError)
    store.dismissAccountRemovalFailure()
    store.selectDestination(.library)
    #expect(store.selectedDestination == .library)
    // A late success from the cancelled adapter must not sign out the recovered account.
    downloads.removalContinuation?.resume(returning: true)
    downloads.removalContinuation = nil
    try await Task.sleep(for: .milliseconds(50))
    #expect(store.snapshot.accountConnected)
    #expect(try credentials.load() != nil)
    #expect(credentials.deleteCount == 0)
    #expect(store.snapshot.accountRemoval == .idle)
    #expect(store.selectedDestination == .library)
}

@Test @MainActor
func savedAccountCanSignOutWhileOffline() async throws {
    let connector = ControlledAccountConnector()
    let credentials = InstanceCredentialStore(
        persisted: DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid",
            username: "listener",
            password: "fixture-password",
            allowLocalHTTP: false
        ),
        providerInstanceID: "provider-offline-signout"
    )
    let downloads = ControlledDownloadController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials,
        downloadController: downloads
    ))
    #expect(!store.snapshot.accountConnected)
    #expect(store.canSignOut)
    store.removeAccount()
    try await awaitAccountRemovalSettled(store)
    #expect(downloads.removeAccountDataCount == 1)
    #expect((try? credentials.load()) == nil)
    #expect(!store.canSignOut)
}

@Test(arguments: [false, true]) @MainActor
func keepingAccountAfterCleanupFailurePreservesPersistedCredential(cleanupTimesOut: Bool) async throws {
    let connector = ControlledAccountConnector()
    let credentials = MemoryCredentialStore(persisted: nil)
    let downloads = ControlledDownloadController()
    downloads.removalResult = false
    downloads.suspendRemoval = cleanupTimesOut
    let artwork = ControlledArtworkFetcher()
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials,
        artworkFetcher: artwork,
        downloadController: downloads,
        accountRemovalTimeout: .milliseconds(50)
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music", normalizedServerURL: "https://music.example.invalid"
    )))
    let savedCredential = try #require(try credentials.load())
    store.removeAccount()
    defer { downloads.removalContinuation?.resume(returning: true) }
    try await awaitAccountRemovalSettled(store)
    #expect(store.snapshot.accountRemoval == .failed)
    store.dismissAccountRemovalFailure()
    #expect(store.snapshot.state == .accountConnected)
    #expect(store.snapshot.accountConnected)
    #expect(try credentials.load() == savedCredential)
    #expect(credentials.deleteCount == 0)
    // This download-stage failure occurs before artwork cleanup, so artwork is retained here.
    #expect(artwork.removedServerIDs.isEmpty)
    let relaunched = DulcetAccountDataSource(
        connector: ControlledAccountConnector(), credentialStore: credentials
    )
    #expect(relaunched.currentSnapshot.accountConnection == .connecting)
}

@Test @MainActor
func signOutAsksAboutTheLastPlayBeforeDeletingMusicThenCredentialsThenArtwork() async throws {
    var events: [String] = []
    let playback = ControlledPlaybackController()
    var pending: Int64 = 0
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser(onCancel: { events.append("library-cancel") })
    let artworkFetcher = ControlledArtworkFetcher(onRemove: { _ in events.append("artwork-remove") })
    let downloads = ControlledDownloadController(onRemove: { events.append("download-remove") })
    let credentials = MemoryCredentialStore(
        persisted: nil,
        deleteAction: { events.append("credential-delete") }
    )
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials,
        libraryBrowser: libraryBrowser,
        artworkFetcher: artworkFetcher,
        playbackController: playback,
        downloadController: downloads,
        providerInstanceIDFactory: { "provider-instance-fixture" },
        countAccountPendingChanges: { id in
            #expect(id == "provider-instance-fixture")
            return pending
        }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.library)
    #expect(libraryBrowser.operations.single?.cancelCount == 0)

    playback.onDisconnect = { pending = 1 }
    store.removeAccount()

    #expect(events == ["library-cancel"])
    #expect(credentials.deleteCount == 0)
    #expect(try credentials.load() != nil)
    #expect(store.snapshot.state == .accountRemoving)
    #expect(store.snapshot.accountRemoval == .removing)
    #expect(store.snapshot.accountConnected)
    store.selectDestination(.library)
    #expect(store.selectedDestination == .settings)
    #expect(libraryBrowser.requests.count == 1)

    await settleSearchTask(until: { store.signOutOffer != nil })
    #expect(store.signOutOffer?.pendingCount == 1)
    #expect(events == ["library-cancel"])
    #expect(try credentials.load() != nil)
    store.signOutDiscardingChanges()
    await settleSearchTask(until: { events.count == 4 })
    #expect(store.signOutOffer == nil)

    #expect(events == [
        "library-cancel",
        "download-remove",
        "credential-delete",
        "artwork-remove",
    ])
    #expect(credentials.deleteCount == 1)
    #expect(try credentials.load() == nil)
    #expect(downloads.removeAccountDataCount == 1)
    #expect(artworkFetcher.removedServerIDs == ["provider-instance-fixture"])
    #expect(store.snapshot.state == .accountConnectIdle)
    #expect(store.snapshot.accountRemoval == .idle)
    #expect(!store.snapshot.accountConnected)
    #expect(store.snapshot.albums.isEmpty)
    #expect(store.snapshot.searchResults.isEmpty)
    #expect(store.searchQuery.isEmpty)
    #expect(store.accountServerURL.isEmpty)
    #expect(store.accountUsername.isEmpty)
    #expect(store.accountPassword.isEmpty)
    store.selectDestination(.library)
    #expect(store.snapshot.state == .emptyLibraryNoAccount)
}

@Test @MainActor
func credentialErrorAfterRemovingMusicStillSignsOut() async throws {
    enum DeleteFailure: Error { case denied }
    let downloads = ControlledDownloadController()
    var events: [String] = []
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser(onCancel: { events.append("library-cancel") })
    let artworkFetcher = ControlledArtworkFetcher(onRemove: { _ in events.append("artwork-remove") })
    let credentials = MemoryCredentialStore(
        persisted: nil,
        deleteAction: {
            events.append("credential-delete")
            throw DeleteFailure.denied
        }
    )
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials,
        libraryBrowser: libraryBrowser,
        artworkFetcher: artworkFetcher,
        downloadController: downloads,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.library)
    let album = fixtureLibraryAlbum()
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [], albums: [album]))

    store.removeAccount()

    await settleSearchTask(until: { events.count == 2 })
    #expect(events == ["credential-delete", "artwork-remove"])
    #expect(credentials.deleteCount == 1)
    #expect(store.snapshot.state == .accountConnectIdle)
    #expect(!store.snapshot.accountConnected)
    #expect(store.snapshot.albums.isEmpty)
}

@Test @MainActor
func connectedAccountLoadsOnlyServerSuppliedArtworkKeysWithCurrentCredentials() async {
    let connector = ControlledAccountConnector()
    let artworkFetcher = ControlledArtworkFetcher()
    let source = DulcetAccountDataSource(
        connector: connector,
        artworkFetcher: artworkFetcher,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    let reference = DulcetArtworkReference(
        serverID: "provider-instance-fixture",
        artworkKey: "cover:opaque/song"
    )
    var outcome: DulcetArtworkFetchOutcome?

    let operation = store.loadArtwork(reference, sizeBucket: .pixels256) {
        outcome = $0
    }

    #expect(operation != nil)
    #expect(artworkFetcher.requests.count == 1)
    #expect(artworkFetcher.requests[0].reference == reference)
    #expect(artworkFetcher.requests[0].sizeBucket == .pixels256)
    #expect(artworkFetcher.requests[0].normalizedServerURL == "https://music.example.invalid")
    #expect(artworkFetcher.requests[0].username == "listener")
    #expect(artworkFetcher.requests[0].password == "fixture-password")
    artworkFetcher.complete(.loaded(Data([1, 2, 3])))
    await artworkSettles { outcome != nil }
    guard case let .loaded(data)? = outcome else {
        Issue.record("Artwork completion did not preserve the loaded bytes")
        return
    }
    #expect(data == Data([1, 2, 3]))

    var wrongServerOutcome: DulcetArtworkFetchOutcome?
    let wrongServerOperation = store.loadArtwork(DulcetArtworkReference(
        serverID: "another-provider-instance",
        artworkKey: reference.artworkKey
    ), sizeBucket: .pixels256) {
        wrongServerOutcome = $0
    }
    #expect(wrongServerOperation == nil)
    if case .unavailable = wrongServerOutcome {
        // Expected: a provider-scoped reference cannot cross into another account.
    } else {
        Issue.record("Cross-account artwork reference was not rejected")
    }
    #expect(artworkFetcher.requests.count == 1)
}

@Test @MainActor
func lateCancelSuppressesQueuedSuccessAndCredentialPersistence() {
    let connector = ControlledAccountConnector()
    let credentials = MemoryCredentialStore(persisted: nil)
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials
    )
    let store = DulcetPresentationStore(source: source)

    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()

    store.cancelAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))

    #expect(connector.operation.cancelCount == 1)
    #expect(store.snapshot.state == .accountConnectIdle)
    #expect(!store.snapshot.accountConnected)
    #expect(credentials.saved.isEmpty)
}

@Test @MainActor
func replacementSubmissionCancelsThePreviousOperationAndOwnsTheOutcome() {
    let connector = SequencedAccountConnector()
    let credentials = MemoryCredentialStore(persisted: nil)
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials
    )
    let first = DulcetAccountConnectRequest(
        serverURL: "https://first.example.invalid",
        username: "first-listener",
        password: "first-password",
        allowLocalHTTP: false
    )
    let second = DulcetAccountConnectRequest(
        serverURL: "https://second.example.invalid",
        username: "second-listener",
        password: "second-password",
        allowLocalHTTP: false
    )

    source.send(.submitAccountConnection(first))
    source.send(.submitAccountConnection(second))

    #expect(connector.requests == [first, second])
    #expect(connector.operations[0].cancelCount == 1)
    #expect(connector.operations[1].cancelCount == 0)

    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "First",
        normalizedServerURL: first.serverURL
    )), at: 0)
    #expect(credentials.saved.isEmpty)
    #expect(source.currentSnapshot.state == .accountConnecting)

    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Second",
        normalizedServerURL: second.serverURL
    )), at: 1)
    #expect(credentials.saved == [second])
    #expect(source.currentSnapshot.accountConnected)
    #expect(source.currentSnapshot.selectedDestination == .library)
    #expect(source.currentSnapshot.accountForm == second)
}

@Test
func accountDomainErrorsHaveATotalActionablePresentation() {
    let presentations = DulcetAccountFailureKind.allCases.map { kind in
        DulcetAccountErrorPresenter.presentation(for: DulcetAccountErrorContext(
            kind: kind,
            serverName: "Music server",
            targetHost: kind == .crossOriginRedirectRejected
                ? "login.example.invalid"
                : nil
        ))
    }

    #expect(Set(presentations.map(\.kind)) == Set(DulcetAccountFailureKind.allCases))
    #expect(presentations.allSatisfy {
        !$0.title.isEmpty && !$0.message.isEmpty && !$0.recovery.isEmpty
    })

    let tls = presentations.first { $0.kind == .tlsUntrusted }
    #expect(tls?.recovery.localizedCaseInsensitiveContains("install") == true)
    #expect(tls?.recovery.localizedCaseInsensitiveContains("CA") == true)

    let internationalizedHost = DulcetAccountErrorPresenter.presentation(
        for: DulcetAccountErrorContext(
            kind: .invalidServerURL,
            serverName: "müsik.example.invalid",
            invalidServerURLIsInternationalized: true
        )
    )
    #expect(internationalizedHost.recovery.contains("xn--msik-0ra.example.com"))

    let crossOrigin = presentations.first { $0.kind == .crossOriginRedirectRejected }
    #expect(crossOrigin?.message.contains("login.example.invalid") == true)
    #expect(crossOrigin?.recovery.contains("/rest/") == true)
    #expect(crossOrigin?.message.contains("/") == false)
    #expect(crossOrigin?.message.contains("?") == false)
}

@Test
func aKindTheCoreNamesIsReadSafelyAndNeverAsAMalformedServer() {
    for kind in DulcetAccountFailureKind.allCases {
        #expect(DulcetAccountFailureKind(coreKind: kind.rawValue) == kind)
    }
    #expect(DulcetAccountFailureKind(coreKind: "responseTooLarge") == .responseTooLarge)
    #expect(DulcetAccountFailureKind(coreKind: "aKindThisBuildHasNeverSeen") == .unrecognizedFailure)
    #expect(DulcetAccountFailureKind(coreKind: "") == .unrecognizedFailure)

    func presentation(_ kind: DulcetAccountFailureKind) -> DulcetAccountFailurePresentation {
        DulcetAccountErrorPresenter.presentation(
            for: DulcetAccountErrorContext(kind: kind, serverName: "Music server")
        )
    }
    let malformed = presentation(.malformedEnvelope)
    for kind in [DulcetAccountFailureKind.responseTooLarge, .unrecognizedFailure] {
        let shown = presentation(kind)
        #expect(shown.kind == kind)
        #expect(shown.title != malformed.title)
        #expect(shown.message != malformed.message)
        #expect(!shown.title.localizedCaseInsensitiveContains("malformed"))
        #expect(!shown.message.localizedCaseInsensitiveContains("malformed"))
        #expect(!shown.message.localizedCaseInsensitiveContains("envelope"))
    }
}

@Test @MainActor
func aLibraryOrSearchKindTheCoreNamesIsReadSafelyAndNeverAsAServerDulcetCouldNotRead() {
    let known = ["timeout", "unreachable", "tlsUntrusted", "security", "authentication", "protocol", "server", "input", "capability"]
    for raw in known {
        #expect(DulcetLibraryFailureKind(coreKind: raw).rawValue == raw)
        #expect(DulcetSearchFailureKind(coreKind: raw).rawValue == raw)
    }
    for raw in ["aKindThisBuildHasNeverSeen", ""] {
        #expect(DulcetLibraryFailureKind(coreKind: raw) == .unrecognized)
        #expect(DulcetSearchFailureKind(coreKind: raw) == .unrecognized)
    }
    // The control: the protocol kind really is explained as an unreadable response.
    let unreadable = DulcetLibraryErrorView.message(for: DulcetLibraryFailure(kind: .protocol))
    #expect(unreadable == DulcetStrings.libraryErrorProtocol)
    let unknown = DulcetLibraryErrorView.message(for: DulcetLibraryFailure(kind: DulcetLibraryFailureKind(coreKind: "aKindThisBuildHasNeverSeen")))
    #expect(unknown == DulcetStrings.libraryErrorGeneric)
    #expect(unknown != unreadable)
}

@Test @MainActor
func unentitledKeychainWriteFailsClosedWithoutLegacyFallback() throws {
    let identifier = UUID().uuidString
    let suiteName = "com.legitimateapps.dulcet.tests.\(identifier)"
    let service = "com.legitimateapps.dulcet.tests.\(identifier)"
    let activeAccountKey = "active-account"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    let store = DulcetKeychainCredentialStore(
        service: service,
        defaults: defaults,
        activeAccountKey: activeAccountKey
    )
    let request = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let legacyQuery: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: service,
        kSecMatchLimit as String: kSecMatchLimitOne,
    ]
    defer {
        try? store.delete()
        SecItemDelete(legacyQuery as CFDictionary)
        defaults.removePersistentDomain(forName: suiteName)
    }

    var observedError: DulcetCredentialStoreError?
    do {
        try store.save(request)
    } catch let error as DulcetCredentialStoreError {
        observedError = error
    } catch {
        throw error
    }

    #expect(observedError == .missingDataProtectionKeychainEntitlement)
    #expect(defaults.string(forKey: activeAccountKey) == nil)
    let legacyLookupStatus = SecItemCopyMatching(legacyQuery as CFDictionary, nil)
#if os(macOS)
    #expect(legacyLookupStatus == errSecItemNotFound)
#else
    #expect(legacyLookupStatus == errSecMissingEntitlement)
#endif
}

// Keep the published test identity while reversing its expectation with the contract.
@Test(arguments: ["saved", "typed", "password", "endpoint", "superseded"]) @MainActor
func onlyAuthenticatedUnchangedSavedCredentialsMayAdoptServerUsernameSpelling(scenario: String) async throws {
    let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "Alice",
        password: "saved-password", allowLocalHTTP: false)
    let credentials = InstanceCredentialStore(persisted: request, providerInstanceID: "canonical-proof-provider")
    let connector = ControlledAccountConnector()
    let downloads = ControlledDownloadController()
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        downloadController: downloads, providerInstanceIDFactory: { "canonical-proof-provider" })
    let store = DulcetPresentationStore(source: source)
    #expect(connector.requests == [request])
    if scenario == "typed" || scenario == "password" || scenario == "endpoint" {
        store.cancelAccountConnection()
        if scenario == "typed" { store.accountUsername = "alice" }
        if scenario == "password" { store.accountPassword = "typed-other-password" }
        if scenario == "endpoint" { store.accountServerURL = "https://other.example.invalid" }
        store.submitAccountConnection()
    }
    if scenario == "superseded" {
        try credentials.save(.init(serverURL: request.serverURL, username: "different-principal",
            password: "other-secret", allowLocalHTTP: false))
    }
    let endpoint = scenario == "endpoint" ? "https://other.example.invalid" : request.serverURL
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: endpoint, canonicalUsername: "alice")))
    #expect(downloads.authenticatedAdoptions.count == (scenario == "saved" ? 1 : 0))
    #expect(downloads.unconfirmedReplacements.isEmpty, "Replacement waits for the person's consent")
    if ["typed", "password", "endpoint"].contains(scenario) {
        #expect(store.pendingDownloadRemovalCount == 0)
        #expect(downloads.removeAccountDataCount == 0)
        store.confirmServerReplacement()
        for _ in 0..<100 where downloads.removeAccountDataCount == 0 { await Task.yield() }
        #expect(downloads.removeAccountDataCount == 1)
    }
    if scenario == "saved", let adoption = downloads.authenticatedAdoptions.first {
        #expect(adoption.0.username == "Alice")
        #expect(adoption.1.username == "alice")
        #expect(adoption.0.password == request.password)
        #expect(adoption.0.providerInstanceID == adoption.1.providerInstanceID)
        #expect(try credentials.load()?.username == "alice")
        store.accountUsername = "Alice"
        store.submitAccountConnection()
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL, canonicalUsername: "Alice")))
        #expect(downloads.authenticatedAdoptions.count == 1, "Typed alias is not saved-credential authentication")
        #expect(downloads.unconfirmedReplacements.isEmpty)
        #expect(store.pendingDownloadRemovalCount == 0)
        #expect(try credentials.load()?.username == "alice", "Unproven different canonical identity waits for consent")
        store.cancelServerReplacement()
        #expect(try credentials.load()?.username == "alice")
    }
    if scenario == "superseded" { #expect(try credentials.load()?.username == "different-principal") }
}

@Test("Saved credentials reconnect without a tap") @MainActor
func relaunchPrefillsKeychainCredentialsButWaitsForExplicitReconnect() {
    let persisted = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let credentials = MemoryCredentialStore(persisted: persisted)
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials,
        libraryBrowser: libraryBrowser
    )
    let store = DulcetPresentationStore(source: source)

    #expect(store.snapshot.accountConnection == .connecting)
    #expect(store.snapshot.accountForm == persisted)
    #expect(!store.snapshot.accountConnected)
    #expect(store.snapshot.accountConnection == .connecting)

    #expect(connector.requests == [persisted])
    #expect(libraryBrowser.requests.isEmpty)

    store.selectDestination(.library)

    #expect(store.snapshot.accountConnection == .connecting)
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.accountConnection == .connecting)
    #expect(connector.requests == [persisted])
    #expect(libraryBrowser.requests.isEmpty)
    #expect(DulcetStrings.reconnectToServer("music.example.invalid") == "Reconnect to music.example.invalid")
    #expect(DulcetStrings.savedAccountDisconnectedBody.localizedCaseInsensitiveContains("saved"))
    #expect(!DulcetStrings.savedAccountDisconnectedBody.contains(DulcetStrings.firstRunTitle))

    store.submitAccountConnection()
    #expect(connector.requests == [persisted])
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: persisted.serverURL
    )))

    #expect(credentials.saved == [persisted])
    // The manual fallback joined the launch negotiation; success keeps Library selected.
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.state == .libraryLoading)
    #expect(libraryBrowser.requests.count == 1)
}

@Test @MainActor
func cancellingARestoredReconnectReturnsToSavedDisconnectedState() {
    let persisted = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: MemoryCredentialStore(persisted: persisted)
    )
    let store = DulcetPresentationStore(source: source)

    store.submitAccountConnection()
    store.cancelAccountConnection()

    #expect(connector.operation.cancelCount == 1)
    #expect(store.snapshot.state == .accountSavedDisconnected)
    #expect(store.snapshot.accountConnection == .saved(serverName: "music.example.invalid"))
    #expect(store.snapshot.connectivity == .disconnected(serverName: "music.example.invalid"))
}

/// A relaunch into a saved account reconciles that account's downloads at once, before any
/// Reconnect and with nothing sent to the connector (spec §14.5, CONF-10b): a transfer that
/// finished while the app was gone is reconciled by the replacement process, not left until the
/// server answers again. Without it a background download completed during process death stayed
/// "not downloaded" and unplayable offline until the person reconnected.
/// This fake observes configuration only; DownloadPolicyTest's relaunch recovery tests exercise
/// the real reconciliation and scheduling of missing files and changed credential generations.
@Test @MainActor
func aRelaunchIntoASavedAccountReconcilesItsDownloadsBeforeAnyReconnect() {
    let connector = ControlledAccountConnector()
    let downloads = ControlledDownloadController()
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: InstanceCredentialStore(
            persisted: DulcetAccountConnectRequest(
                serverURL: "http://127.0.0.1:4533",
                username: "listener",
                password: "fixture-password",
                allowLocalHTTP: true
            ),
            providerInstanceID: "provider-instance-saved"
        ),
        downloadController: downloads
    )
    _ = DulcetPresentationStore(source: source)

    let account = downloads.configuredAccount
    #expect(account?.providerInstanceID == "provider-instance-saved")
    #expect(account?.normalizedServerURL == "http://127.0.0.1:4533")
    #expect(account?.username == "listener")
    #expect(account?.password == "fixture-password")
    #expect(account?.allowLocalHTTP == true)
    #expect(!downloads.configuredBeforeStatusHandler,
            "a state the reconciliation publishes must reach the presentation")
    #expect(connector.requests.count == 1, "downloads reconcile while the saved account reconnects")
    #expect(!downloads.automaticContactPermitted, "Saved recovery must not permit new automatic library requests")
    connector.complete(.connected(DulcetConnectedAccountSummary(serverName: "Music", normalizedServerURL: "http://127.0.0.1:4533")))
    #expect(downloads.automaticContactPermitted, "A successful negotiation permits newly automatic members")
}

/// Saved playback knows the local account while network playback remains unconfigured.
@Test @MainActor
func aSavedLaunchConfiguresPlaybackOnlyForOfflineUse() {
    let playback = ControlledPlaybackController()
    let source = DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        credentialStore: InstanceCredentialStore(
            persisted: DulcetAccountConnectRequest(serverURL: "http://127.0.0.1:4891",
                username: "listener", password: "fixture-password", allowLocalHTTP: true),
            providerInstanceID: "provider-instance-saved"
        ),
        playbackController: playback
    )
    #expect(source.currentSnapshot.accountConnection.isConnected == false)
    #expect(playback.offlineConfiguredProviderInstanceID == "provider-instance-saved")
    #expect(playback.configuredProviderInstanceID == nil)
}

/// Download binding can retire the previous media lifetime; install it before restoring playback.
@Test @MainActor
func savedLaunchBindsDownloadsBeforeRestoringPlayback() {
    let downloads = ControlledDownloadController()
    let playback = ControlledPlaybackController()
    var bindingWasReady = false
    playback.onOfflineConfigure = { bindingWasReady = downloads.configuredAccount?.providerInstanceID == "provider-instance-saved" }
    let source = DulcetAccountDataSource(connector: ControlledAccountConnector(),
        credentialStore: InstanceCredentialStore(persisted: DulcetAccountConnectRequest(
            serverURL: "http://127.0.0.1:4891", username: "listener", password: "fixture", allowLocalHTTP: true),
            providerInstanceID: "provider-instance-saved"), playbackController: playback, downloadController: downloads)
    #expect(source.currentSnapshot.accountConnection.isConnected == false)
    #expect(bindingWasReady, "Launch restoration must see the download binding and its settling state")
    #expect(!downloads.configuredBeforeStatusHandler)
}

/// The control: with no saved account there is nothing to reconcile, and nothing is configured.
@Test @MainActor
func aLaunchWithoutASavedAccountConfiguresNoDownloads() {
    let downloads = ControlledDownloadController()
    _ = DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        credentialStore: MemoryCredentialStore(persisted: nil),
        downloadController: downloads
    )
    #expect(downloads.configuredAccount == nil)
}

/// A track a reader screen drew is downloaded as itself: the reader's pages are in no album list
/// the source holds, so a download asked for by identifier alone found nothing and did nothing.
@Test @MainActor
func aTrackFromAReaderScreenIsDownloadedAsItself() {
    let downloads = ControlledDownloadController()
    let connector = ControlledAccountConnector()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        credentialStore: MemoryCredentialStore(persisted: nil),
        downloadController: downloads
    ))
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music", normalizedServerURL: "https://music.example.invalid"
    )))
    let track = fixtureLibraryAlbum().tracks[0]

    store.requestDownload(track)
    #expect(downloads.requestedTracks.map(\.id) == [track.id])

    // The control: the same track by identifier alone reaches nothing, since no album list holds it.
    store.downloadTrack(track.id)
    #expect(downloads.requestedTracks.map(\.id) == [track.id])
}

/// A saved offline account can queue track downloads for when the server answers; signed out cannot.
@Test @MainActor
func aSavedLaunchDownloadTapQueuesForActiveAccountOnly() {
    let downloads = ControlledDownloadController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        credentialStore: InstanceCredentialStore(
            persisted: DulcetAccountConnectRequest(serverURL: "http://127.0.0.1:4891",
                username: "listener", password: "fixture-password", allowLocalHTTP: true),
            providerInstanceID: "provider-instance-saved"
        ),
        downloadController: downloads
    ))
    let track = fixtureLibraryAlbum().tracks[0]
    #expect(downloads.configuredAccount != nil, "control: downloads are configured at saved launch")
    store.requestDownload(track)
    #expect(downloads.requestedTracks.map(\.id) == [track.id])

    let signedOutDownloads = ControlledDownloadController()
    let signedOutStore = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        credentialStore: MemoryCredentialStore(persisted: nil),
        downloadController: signedOutDownloads
    ))
    signedOutStore.requestDownload(track)
    #expect(signedOutDownloads.requestedTracks.isEmpty)
}

/// Where a track's download stands is the controller's answer. A row is drawn again when its own
/// answer differs, once the controller says so or has read its downloads again, and not for another
/// song's: at every change of songs the downloads are read again.
@Test @MainActor
func aRowIsRedrawnWhenItsOwnDownloadStateChangesOnly() async {
    let downloads = ControlledDownloadController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        credentialStore: MemoryCredentialStore(persisted: nil),
        downloadController: downloads
    ))
    let track = fixtureLibraryAlbum().tracks[0]
    let other = DulcetTrack(
        id: DulcetProviderItemID(providerInstanceID: track.id.providerInstanceID, rawID: "track:other"),
        title: "Opaque Track",
        credits: [DulcetCredit(role: .artist, name: "Opaque Artist", id: nil)],
        albumTitle: "Opaque Album",
        discNumber: 1,
        trackNumber: 1,
        duration: .seconds(61),
        mediaSourceID: nil,
        artwork: DulcetArtwork(seed: "track:opaque", palette: .indigoCoral)
    )

    final class Flag: @unchecked Sendable { var raised = false }
    func watch(_ track: DulcetTrack) -> Flag {
        let changed = Flag()
        withObservationTracking { _ = store.downloadState(for: track) } onChange: { changed.raised = true }
        return changed
    }
    func readAgain() async {
        let revision = store.downloadStateRevision
        downloads.refresh()
        while store.downloadStateRevision == revision { await Task.yield() }
    }

    #expect(store.downloadState(for: track) == .notDownloaded)
    var (own, others) = (watch(track), watch(other))
    // Reconciled: the controller now knows the track was downloaded while the app was gone.
    downloads.statuses[track.id] = .downloaded
    await readAgain()
    #expect(own.raised && !others.raised)
    #expect(store.downloadState(for: track) == .downloaded)

    // One track's report.
    (own, others) = (watch(track), watch(other))
    downloads.publish(.downloading, for: track.id)
    #expect(own.raised && !others.raised)
    #expect(store.downloadState(for: track) == .downloading)
}

@MainActor
final class ControlledAccountConnector: DulcetAccountConnecting {
    let operation = ControlledAccountOperation()
    private(set) var requests: [DulcetAccountConnectRequest] = []
    /// The server each request has to find at its address, or "" where the person's word counts.
    private(set) var savedIdentities: [String] = []

    func connectAgain(
        _ request: DulcetAccountConnectRequest,
        savedIdentity: String,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        defer { savedIdentities[savedIdentities.count - 1] = savedIdentity }
        return connect(request, completion: completion)
    }
    private var completion: (@MainActor (DulcetAccountConnectOutcome) -> Void)?

    func connect(
        _ request: DulcetAccountConnectRequest,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        requests.append(request)
        savedIdentities.append("")
        self.completion = completion
        return operation
    }

    func complete(_ outcome: DulcetAccountConnectOutcome) {
        completion?(outcome)
        completion = nil
    }
}

@MainActor
final class ControlledAccountOperation: DulcetAccountConnectOperation {
    private(set) var cancelCount = 0

    func cancel() {
        cancelCount += 1
    }
}

@MainActor
private final class ControlledLibraryBrowser: DulcetLibraryBrowsing, DulcetAlbumTracksLoading {
    private let onCancel: @MainActor () -> Void
    private(set) var requests: [DulcetLibraryBrowseRequest] = []
    private(set) var operations: [ControlledLibraryOperation] = []
    private(set) var albumTrackRequests: [String] = []
    private var completions: [(@MainActor (DulcetLibraryBrowseOutcome) -> Void)] = []
    private var delivered: [(@MainActor (DulcetLibraryBrowseOutcome) -> Void)] = []
    private var albumTrackCompletions: [(@MainActor (DulcetAlbumTracksOutcome) -> Void)] = []

    init(onCancel: @escaping @MainActor () -> Void = {}) {
        self.onCancel = onCancel
    }

    func browse(
        _ request: DulcetLibraryBrowseRequest,
        completion: @escaping @MainActor (DulcetLibraryBrowseOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation {
        let operation = ControlledLibraryOperation(onCancel: onCancel)
        requests.append(request)
        operations.append(operation)
        completions.append(completion)
        return operation
    }

    func loadAlbumTracks(
        _ request: DulcetLibraryBrowseRequest,
        albumRawID: String,
        completion: @escaping @MainActor (DulcetAlbumTracksOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation {
        albumTrackRequests.append(albumRawID)
        albumTrackCompletions.append(completion)
        return ControlledLibraryOperation(onCancel: onCancel)
    }

    func complete(_ outcome: DulcetLibraryBrowseOutcome) {
        guard !completions.isEmpty else { return }
        let completion = completions.removeFirst()
        delivered.append(completion)
        completion(outcome)
    }

    /// The production browser answers one library open more than once — a fast preview, then the
    /// committed library — so a double is only faithful if it can do the same.
    func completeAgain(_ outcome: DulcetLibraryBrowseOutcome) {
        delivered.last?(outcome)
    }

    func completeAlbumTracks(_ outcome: DulcetAlbumTracksOutcome) {
        guard !albumTrackCompletions.isEmpty else { return }
        albumTrackCompletions.removeFirst()(outcome)
    }
}

@MainActor
private final class ControlledLibraryOperation: DulcetLibraryBrowseOperation {
    private let onCancel: @MainActor () -> Void
    private(set) var cancelCount = 0

    init(onCancel: @escaping @MainActor () -> Void = {}) {
        self.onCancel = onCancel
    }

    func cancel() {
        cancelCount += 1
        onCancel()
    }
}

@MainActor
private final class ControlledServerSearch: DulcetServerSearching {
    private(set) var requests: [DulcetSearchPageRequest] = []
    private(set) var operations: [ControlledSearchOperation] = []
    private var completions: [(@MainActor (DulcetSearchPageOutcome) -> Void)] = []

    func search(
        _ request: DulcetSearchPageRequest,
        completion: @escaping @MainActor (DulcetSearchPageOutcome) -> Void
    ) -> any DulcetSearchOperation {
        let operation = ControlledSearchOperation()
        requests.append(request)
        operations.append(operation)
        completions.append(completion)
        return operation
    }

    // An index with no request behind it is recorded as a failure rather than subscripted: a trap
    // here ends the whole test process, so every other test in the run reports nothing, and the
    // one line that names the cause is an `Index out of range` with no test attached.
    func complete(
        at index: Int,
        _ outcome: DulcetSearchPageOutcome,
        sourceLocation: SourceLocation = #_sourceLocation
    ) {
        guard completions.indices.contains(index) else {
            Issue.record(
                "no search request at index \(index); \(completions.count) were issued",
                sourceLocation: sourceLocation
            )
            return
        }
        completions[index](outcome)
    }
}

@MainActor
private final class ControlledSearchOperation: DulcetSearchOperation {
    private(set) var cancelCount = 0

    func cancel() {
        cancelCount += 1
    }
}

@MainActor
private final class ControlledArtworkFetcher: DulcetArtworkFetching, DulcetArtworkCacheRemoving {
    private let onRemove: @MainActor (String) -> Void
    private(set) var requests: [DulcetArtworkFetchRequest] = []
    private(set) var removedServerIDs: [String] = []
    private let operation = ControlledArtworkOperation()
    private var completion: (@MainActor (DulcetArtworkFetchOutcome) -> Void)?

    init(onRemove: @escaping @MainActor (String) -> Void = { _ in }) {
        self.onRemove = onRemove
    }

    func fetch(
        _ request: DulcetArtworkFetchRequest,
        completion: @escaping @MainActor (DulcetArtworkFetchOutcome) -> Void
    ) -> any DulcetArtworkFetchOperation {
        requests.append(request)
        self.completion = completion
        return operation
    }

    func complete(_ outcome: DulcetArtworkFetchOutcome) {
        completion?(outcome)
        completion = nil
    }

    func removeCachedArtwork(serverID: String) {
        removedServerIDs.append(serverID)
        onRemove(serverID)
    }
}

@MainActor
private final class ControlledArtworkOperation: DulcetArtworkFetchOperation {
    private(set) var cancelCount = 0

    func cancel() {
        cancelCount += 1
    }
}

@MainActor
private final class ControlledPlaybackController: DulcetPlaybackControlling {
    var onOfflineConfigure: (() -> Void)?
    var onDisconnect: (() -> Void)?
    private var handler: (@MainActor (DulcetPlaybackPresentation) -> Void)?
    private(set) var offlineConfiguredProviderInstanceID: String?
    private(set) var configuredProviderInstanceID: String?
    private(set) var queueIntents: [DulcetPlaybackQueueIntent] = []
    private(set) var controlIntents: [DulcetPlaybackControlIntent] = []
    private(set) var restoredCatalogs: [[DulcetTrack]] = []
    private(set) var restoredCoverages: [DulcetLibraryCatalogCoverage] = []
    private(set) var disconnectCount = 0
    private(set) var currentPresentation: DulcetPlaybackPresentation = .unavailable

    func setPresentationHandler(
        _ handler: @escaping @MainActor (DulcetPlaybackPresentation) -> Void
    ) {
        self.handler = handler
    }

    func configureOffline(account: DulcetPlaybackAccount) {
        offlineConfiguredProviderInstanceID = account.providerInstanceID
        onOfflineConfigure?()
    }

    private(set) var connectionSteps: [String] = []
    func setConnectionPending(_ pending: Bool, triesAgain: Bool) {
        connectionSteps.append(pending ? "pending" : triesAgain ? "tries again" : "ended")
    }

    func configure(account: DulcetPlaybackAccount) {
        configuredProviderInstanceID = account.providerInstanceID
        connectionSteps.append("connected")
    }

    func replaceQueueAndPlay(_ intent: DulcetPlaybackQueueIntent) {
        queueIntents.append(intent)
        publish(DulcetPlaybackPresentation(status: .preparing, nowPlaying: nil))
    }

    func restorePersistedQueue(
        with tracks: [DulcetTrack],
        catalogCoverage: DulcetLibraryCatalogCoverage
    ) {
        restoredCatalogs.append(tracks)
        restoredCoverages.append(catalogCoverage)
    }

    func send(_ intent: DulcetPlaybackControlIntent) {
        controlIntents.append(intent)
    }

    func disconnect() {
        disconnectCount += 1
        onDisconnect?()
        publish(.unavailable)
    }

    func publish(_ presentation: DulcetPlaybackPresentation) {
        currentPresentation = presentation
        handler?(presentation)
    }
}

@MainActor
final class ControlledDownloadController: DulcetDownloadControlling, DulcetOfflineLibraryControlling {
    private(set) var identityRejectionCount = 0
    func rejectServerIdentity() { identityRejectionCount += 1 }
    private(set) var authenticatedAdoptions: [(DulcetPlaybackAccount, DulcetPlaybackAccount)] = []
    private(set) var unconfirmedReplacements: [(DulcetPlaybackAccount, DulcetPlaybackAccount)] = []
    func replaceUnconfirmedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws {
        unconfirmedReplacements.append((previous, confirmed))
    }
    func hasSameMediaOrigin(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool {
        first.providerInstanceID == second.providerInstanceID && first.normalizedServerURL == second.normalizedServerURL
    }
    func adoptAuthenticatedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws -> Bool {
        guard previous.providerInstanceID == confirmed.providerInstanceID,
            previous.normalizedServerURL == confirmed.normalizedServerURL else { return false }
        authenticatedAdoptions.append((previous, confirmed))
        return true
    }
    private(set) var automaticContactPermitted = false
    func setAutomaticDownloadContactPermitted(_ permitted: Bool) { automaticContactPermitted = permitted }
    var offlineLibraryStorage = DulcetOfflineLibraryStorage(automaticDownloadsEnabled: true,
        downloadBytes: 123, cacheBytes: 456, artworkBytes: 12)
    private(set) var clearCacheCount = 0
    func setAutomaticDownloadsEnabled(_ enabled: Bool) { offlineLibraryStorage.automaticDownloadsEnabled = enabled }
    func setStreamingCacheBudgetBytes(_ bytes: Int64) { offlineLibraryStorage.cacheBudgetBytes = bytes }
    func clearStreamingCache() { clearCacheCount += 1; offlineLibraryStorage.cacheBytes = 0 }
    var downloadsEnabled = true
    private var handler: (@MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void)?
    private(set) var configuredAccount: DulcetPlaybackAccount?
    private(set) var requestedTracks: [DulcetTrack] = []
    var removalResult = true
    var suspendRemoval = false
    var removalContinuation: CheckedContinuation<Bool, Never>?
    private(set) var removeAccountDataCount = 0
    private let onRemove: @MainActor () -> Void

    init(onRemove: @escaping @MainActor () -> Void = {}) {
        self.onRemove = onRemove
    }

    private(set) var configuredBeforeStatusHandler = false

    func setStatusHandler(
        _ handler: @escaping @MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void
    ) {
        self.handler = handler
    }

    func configure(account: DulcetPlaybackAccount) {
        automaticContactPermitted = false
        if handler == nil { configuredBeforeStatusHandler = true }
        configuredAccount = account
    }

    func requestDownload(_ track: DulcetTrack) {
        requestedTracks.append(track)
    }

    var statuses: [DulcetProviderItemID: DulcetDownloadState] = [:]
    private(set) var statusReads = 0
    private var refreshHandler: (@MainActor () -> Void)?

    func status(for id: DulcetProviderItemID) -> DulcetDownloadState {
        statusReads += 1
        return statuses[id] ?? .notDownloaded
    }

    func setStateRefreshHandler(_ handler: @escaping @MainActor () -> Void) {
        refreshHandler = handler
    }

    /// As the production controller does once its downloads are reconciled.
    func refresh() {
        refreshHandler?()
    }

    func offlinePlaybackAsset(for track: DulcetTrack) -> DulcetOfflinePlaybackAsset? {
        nil
    }

    func removeAccountData() async -> Bool {
        removeAccountDataCount += 1
        onRemove()
        if suspendRemoval {
            return await withCheckedContinuation { removalContinuation = $0 }
        }
        if removalResult { configuredAccount = nil }
        return removalResult
    }

    func disconnect() {}

    func publish(_ state: DulcetDownloadState, for id: DulcetProviderItemID) {
        handler?(id, state)
    }
}

@Test @MainActor
func offlineStorageControlsReachTheSameAccountDownloadController() {
    let downloads = ControlledDownloadController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(), downloadController: downloads))
    #expect(store.offlineLibraryStorage?.downloadBytes == 123)
    #expect(store.offlineLibraryStorage?.artworkBytes == 12)
    store.setAutomaticDownloadsEnabled(false)
    let budget: Int64 = 256 * 1_024 * 1_024
    store.setStreamingCacheBudgetBytes(budget)
    store.clearStreamingCache()
    #expect(store.offlineLibraryStorage?.automaticDownloadsEnabled == false)
    #expect(store.offlineLibraryStorage?.cacheBudgetBytes == budget)
    #expect(store.offlineLibraryStorage?.cacheBytes == 0)
    #expect(store.offlineLibraryStorage?.downloadBytes == 123)
    #expect(downloads.clearCacheCount == 1)
    downloads.downloadsEnabled = false
    #expect(store.offlineLibraryStorage == nil, "A shell without offline storage does not expose its controls")
}

@MainActor
/// The album as the grid receives it after a first paint: the server's declared track count and
/// no track list at all.
private func fixtureUnreadAlbum(trackCount: Int = 12) -> DulcetAlbum {
    let album = fixtureLibraryAlbum()
    return DulcetAlbum(
        id: album.id,
        title: album.title,
        credits: album.credits,
        year: album.year,
        duration: album.duration,
        mediaSourceID: album.mediaSourceID,
        artwork: album.artwork,
        tracks: [],
        trackCount: trackCount,
        areTracksLoaded: false
    )
}

private func fixtureLibraryAlbum() -> DulcetAlbum {
    let providerID = "provider-instance-fixture"
    let artistID = DulcetProviderItemID(providerInstanceID: providerID, rawID: "artist:opaque")
    let credit = DulcetCredit(role: .albumArtist, name: "Opaque Artist", id: artistID)
    let track = DulcetTrack(
        id: DulcetProviderItemID(providerInstanceID: providerID, rawID: "track:opaque"),
        title: "Opaque Track",
        credits: [DulcetCredit(role: .artist, name: "Opaque Artist", id: artistID)],
        albumTitle: "Opaque Album",
        discNumber: 1,
        trackNumber: 1,
        duration: .seconds(61),
        mediaSourceID: nil,
        artwork: DulcetArtwork(seed: "track:opaque", palette: .indigoCoral)
    )
    return DulcetAlbum(
        id: DulcetProviderItemID(providerInstanceID: providerID, rawID: "album:opaque"),
        title: "Opaque Album",
        credits: [credit],
        year: 2026,
        duration: .seconds(61),
        mediaSourceID: nil,
        artwork: DulcetArtwork(seed: "album:opaque", palette: .indigoCoral),
        tracks: [track]
    )
}

@MainActor
// A fixed sleep is only long enough while nothing else is competing for the main actor, and that
// is not a property a test can rely on: Swift Testing runs the whole suite concurrently in one
// process, so any @MainActor test added later silently steals the window this one is counting on.
// That is not hypothetical — adding a test that builds a window per presentation state made the
// debounced-search assertions below fail, and the failure read as "search issued no request"
// rather than "the settle expired". Wait for the effect, with a deadline, so a genuine regression
// still fails and mere contention does not.
private func settleSearchTask(
    until condition: () -> Bool,
    sourceLocation: SourceLocation = #_sourceLocation
) async {
    let deadline = ContinuousClock.now + .seconds(5)
    while ContinuousClock.now < deadline {
        if condition() { return }
        try? await Task.sleep(for: .milliseconds(5))
    }
    // Returning silently let the caller go on to act on a request that was never issued.
    if !condition() {
        Issue.record("search condition not met within 5 s", sourceLocation: sourceLocation)
    }
}

// Account removal ends in `.failed` or `.idle` through a watchdog or a cancellation, each a task
// that needs the main actor. Under a loaded parallel run that can take longer than the wait; the
// expectations after it would then fail on the state alone, so the expiry is named here.
@MainActor
private func awaitAccountRemovalSettled(
    _ store: DulcetPresentationStore,
    sourceLocation: SourceLocation = #_sourceLocation
) async throws {
    let deadline = ContinuousClock.now + .seconds(5)
    while store.snapshot.accountRemoval == .removing && ContinuousClock.now < deadline {
        try await Task.sleep(for: .milliseconds(10))
    }
    if store.snapshot.accountRemoval == .removing {
        Issue.record("account removal was still in progress after 5 s", sourceLocation: sourceLocation)
    }
}

// Absence cannot be waited for, so this one still spends a fixed interval. It is only ever used to
// assert that nothing happened, where expiring early is the safe direction.
private func settleSearchTask() async {
    try? await Task.sleep(for: .milliseconds(20))
}

@MainActor
private func searchResult(
    id: String,
    title: String,
    kind: DulcetSearchResultKind = .track,
    duration: Duration? = .seconds(61)
) -> DulcetSearchResult {
    DulcetSearchResult(
        id: DulcetProviderItemID(
            providerInstanceID: "provider-instance-fixture",
            rawID: id
        ),
        title: title,
        kind: kind,
        credits: kind == .artist ? [] : [DulcetCredit(
            role: kind == .album ? .albumArtist : .artist,
            name: "Fixture Artist",
            id: nil
        )],
        albumTitle: "Fixture Album",
        year: 2026,
        duration: duration,
        mediaSourceID: nil,
        artwork: DulcetArtwork(seed: id, palette: .indigoCoral)
    )
}

@MainActor
private func searchPage(
    results: [DulcetSearchResult],
    trackHasMore: Bool = false
) -> DulcetSearchPage {
    DulcetSearchPage(
        results: results,
        artistResultCount: results.count { $0.kind == .artist },
        albumResultCount: results.count { $0.kind == .album },
        trackResultCount: results.count { $0.kind == .track },
        artistConsumedRowCount: results.count { $0.kind == .artist },
        albumConsumedRowCount: results.count { $0.kind == .album },
        trackConsumedRowCount: results.count { $0.kind == .track },
        artistHasMore: false,
        albumHasMore: false,
        trackHasMore: trackHasMore
    )
}

private extension Array {
    var single: Element? { count == 1 ? first : nil }
}

@MainActor
private final class SequencedAccountConnector: DulcetAccountConnecting {
    private(set) var requests: [DulcetAccountConnectRequest] = []
    private(set) var operations: [ControlledAccountOperation] = []
    private var completions: [Int: (@MainActor (DulcetAccountConnectOutcome) -> Void)] = [:]

    func connect(
        _ request: DulcetAccountConnectRequest,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        let index = requests.count
        let operation = ControlledAccountOperation()
        requests.append(request)
        operations.append(operation)
        completions[index] = completion
        return operation
    }

    func complete(_ outcome: DulcetAccountConnectOutcome, at index: Int) {
        completions.removeValue(forKey: index)?(outcome)
    }
}

@MainActor
private final class MemoryCredentialStore: DulcetCredentialStoring {
    private var persisted: DulcetAccountConnectRequest?
    private(set) var saved: [DulcetAccountConnectRequest] = []
    private(set) var deleteCount = 0
    private let deleteAction: @MainActor () throws -> Void

    init(
        persisted: DulcetAccountConnectRequest?,
        deleteAction: @escaping @MainActor () throws -> Void = {}
    ) {
        self.persisted = persisted
        self.deleteAction = deleteAction
    }

    func load() throws -> DulcetAccountConnectRequest? {
        persisted
    }

    func save(_ request: DulcetAccountConnectRequest) throws {
        saved.append(request)
        persisted = request
    }

    func delete() throws {
        deleteCount += 1
        try deleteAction()
        persisted = nil
    }
}

// MARK: - Lazy album track lists

@MainActor
private func connectedLibraryStore(
    connector: ControlledAccountConnector,
    libraryBrowser: ControlledLibraryBrowser,
    playback: ControlledPlaybackController
) -> DulcetPresentationStore {
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        playbackController: playback,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.library)
    return store
}

/// The control for the whole change on this side of the boundary: drawing the library must not
/// read a single album. Asserting "the library appeared" passed before this change too.
@Test @MainActor
func theAlbumGridIsDrawnWithoutReadingAnyAlbumsTrackList() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = connectedLibraryStore(
        connector: ControlledAccountConnector(),
        libraryBrowser: libraryBrowser,
        playback: playback
    )

    let albums = (0 ..< 25).map { index in
        let base = fixtureUnreadAlbum(trackCount: index + 1)
        return DulcetAlbum(
            id: DulcetProviderItemID(
                providerInstanceID: "provider-instance-fixture",
                rawID: "album:opaque-\(index)"
            ),
            title: base.title,
            credits: base.credits,
            year: base.year,
            duration: base.duration,
            mediaSourceID: base.mediaSourceID,
            artwork: base.artwork,
            tracks: [],
            trackCount: index + 1,
            areTracksLoaded: false
        )
    }
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: albums))

    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.snapshot.albums.count == 25)
    #expect(store.snapshot.albums.map(\.trackCount) == Array(1 ... 25))
    #expect(store.snapshot.albums.allSatisfy { $0.tracks.isEmpty })
    #expect(store.snapshot.albums.allSatisfy { !$0.areTracksLoaded })
    #expect(libraryBrowser.albumTrackRequests.isEmpty)

    // The instrument is not blind: opening one album moves the counter off zero, and by exactly
    // one, so the zero above is a measurement.
    store.selectAlbum(try #require(albums.first).id)
    #expect(libraryBrowser.albumTrackRequests == ["album:opaque-0"])
}

@Test @MainActor
func openingAnAlbumReadsItsTracksAndReRunsQueueRestoration() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = connectedLibraryStore(
        connector: ControlledAccountConnector(),
        libraryBrowser: libraryBrowser,
        playback: playback
    )
    let album = fixtureUnreadAlbum()
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [album]))

    // The first paint knows no tracks, so the catalog handed to the controller is empty — and it
    // is declared PARTIAL, because "not in the catalog" here means "not read yet", not "gone".
    #expect(playback.restoredCatalogs.last?.isEmpty == true)
    #expect(playback.restoredCoverages.last == .partial)

    store.selectAlbum(album.id)
    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.snapshot.selectedAlbum?.areTracksLoaded == false)
    #expect(store.snapshot.selectedAlbumTracksFailure == nil)
    #expect(libraryBrowser.albumTrackRequests == ["album:opaque"])

    let tracks = fixtureLibraryAlbum().tracks
    libraryBrowser.completeAlbumTracks(.loaded(tracks))

    let selected = try #require(store.snapshot.selectedAlbum)
    #expect(selected.areTracksLoaded)
    #expect(selected.tracks.map(\.id) == tracks.map(\.id))
    #expect(selected.trackCount == tracks.count)
    #expect(store.snapshot.albums.first?.tracks.map(\.id) == tracks.map(\.id))
    // The saved queue can now be restored, because these tracks are known — and with every album
    // read, the catalog is authoritative again.
    #expect(playback.restoredCatalogs.last?.map(\.id) == tracks.map(\.id))
    #expect(playback.restoredCoverages.last == .wholeLibrary)
}

@Test @MainActor
func aFailedTrackReadIsShownOnTheAlbumAndTheRetryReadsItAgain() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = connectedLibraryStore(
        connector: ControlledAccountConnector(),
        libraryBrowser: libraryBrowser,
        playback: playback
    )
    let album = fixtureUnreadAlbum()
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [album]))

    store.selectAlbum(album.id)
    libraryBrowser.completeAlbumTracks(.failed(DulcetLibraryFailure(kind: .timeout)))

    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.snapshot.selectedAlbumTracksFailure?.kind == .timeout)
    #expect(store.snapshot.selectedAlbum?.areTracksLoaded == false)

    store.retryAlbumTracks()
    #expect(store.snapshot.selectedAlbumTracksFailure == nil)
    #expect(libraryBrowser.albumTrackRequests == ["album:opaque", "album:opaque"])

    let tracks = fixtureLibraryAlbum().tracks
    libraryBrowser.completeAlbumTracks(.loaded(tracks))
    #expect(store.snapshot.selectedAlbum?.tracks.map(\.id) == tracks.map(\.id))
    #expect(store.snapshot.selectedAlbumTracksFailure == nil)
}

/// A library open publishes more than once now — a fast preview, then the committed library. The
/// later one must not throw someone out of the album they are reading.
@Test @MainActor
func aSecondLibraryPublicationKeepsThePersonOnTheAlbumTheyAreReading() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = connectedLibraryStore(
        connector: ControlledAccountConnector(),
        libraryBrowser: libraryBrowser,
        playback: playback
    )
    let album = fixtureUnreadAlbum()
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [album]))
    store.selectAlbum(album.id)
    #expect(store.snapshot.state == .albumDetailMultiDisc)

    let complete = fixtureLibraryAlbum()
    libraryBrowser.completeAgain(.loaded(musicFolders: [], artists: [], albums: [complete]))
    #expect(libraryBrowser.albumTrackRequests == ["album:opaque"])

    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.snapshot.selectedAlbum?.id == album.id)
    #expect(store.snapshot.selectedAlbum?.areTracksLoaded == true)
    #expect(store.snapshot.selectedAlbum?.tracks.map(\.id) == complete.tracks.map(\.id))
}

// MARK: - A preview is not the end of a library open

@MainActor
private final class CountingLibraryRefreshScheduler: DulcetLibraryRefreshScheduling {
    private(set) var scheduledCount = 0
    private(set) var scheduledDelays: [Duration] = []
    private var actions: [@MainActor () -> Void] = []

    func schedule(
        after delay: Duration,
        action: @escaping @MainActor () -> Void
    ) -> any DulcetLibraryRefreshOperation {
        scheduledCount += 1
        scheduledDelays.append(delay)
        actions.append(action)
        return CountingLibraryRefreshOperation()
    }

    func fireMostRecent() {
        guard let action = actions.popLast() else { return }
        action()
    }
}

@MainActor
private final class CountingLibraryRefreshOperation: DulcetLibraryRefreshOperation {
    func cancel() {}
}

@MainActor
private func connectedLibraryStore(
    libraryBrowser: ControlledLibraryBrowser,
    refreshScheduler: CountingLibraryRefreshScheduler
) -> DulcetPresentationStore {
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        libraryRefreshCadence: .seconds(60),
        libraryRefreshScheduler: refreshScheduler,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.library)
    return store
}

/// The refresh cadence means "re-read the library this long after it was last read in full". A
/// preview has not read it in full — the authoritative read is still running — so arming the
/// cadence there measures from first paint instead, and a read slower than the cadence gets a
/// refresh fired on top of it, which opens the library again while it is still opening.
@Test @MainActor
func aPreviewDoesNotStartTheLibraryRefreshCadence() {
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let store = connectedLibraryStore(
        libraryBrowser: libraryBrowser,
        refreshScheduler: refreshScheduler
    )
    let album = fixtureUnreadAlbum()

    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [album]))
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(refreshScheduler.scheduledCount == 0)

    libraryBrowser.completeAgain(.loaded(
        musicFolders: [],
        artists: [],
        albums: [fixtureLibraryAlbum()]
    ))
    #expect(refreshScheduler.scheduledCount == 1)
    #expect(refreshScheduler.scheduledDelays == [.seconds(60)])

    // One open arms the cadence exactly once, so a refresh cannot be double-booked.
    #expect(libraryBrowser.requests.count == 1)
}

/// The preview arriving must not release the operation: the authoritative read is still in
/// flight, and the operation is the only handle that can cancel it. Releasing it leaves a sync
/// that nothing can stop, still holding the server, whose eventual result the presentation then
/// discards because a newer open has superseded it.
@Test @MainActor
func aLibraryOpenIsStillCancellableAfterItsPreviewArrives() {
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let store = connectedLibraryStore(
        libraryBrowser: libraryBrowser,
        refreshScheduler: refreshScheduler
    )

    libraryBrowser.complete(.preview(
        musicFolders: [],
        artists: [],
        albums: [fixtureUnreadAlbum()]
    ))
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(libraryBrowser.operations.last?.cancelCount == 0)

    store.selectDestination(.search)
    #expect(libraryBrowser.operations.last?.cancelCount == 1)
}

/// The final publication does release it, or every completed open would leak its handle.
@Test @MainActor
func aFinishedLibraryOpenReleasesItsOperation() {
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let store = connectedLibraryStore(
        libraryBrowser: libraryBrowser,
        refreshScheduler: refreshScheduler
    )

    libraryBrowser.complete(.preview(
        musicFolders: [],
        artists: [],
        albums: [fixtureUnreadAlbum()]
    ))
    libraryBrowser.completeAgain(.loaded(
        musicFolders: [],
        artists: [],
        albums: [fixtureLibraryAlbum()]
    ))

    store.selectDestination(.search)
    #expect(libraryBrowser.operations.last?.cancelCount == 0)
}

// MARK: - Re-entering the library

/// The control for the operator's "when i tap out and tap in it has to refresh". Asserting that
/// the library is shown passes before and after the fix, so this asserts the REQUEST COUNT across
/// navigate-away-and-back cycles: it must not grow.
@Test @MainActor
func reEnteringTheLibraryRedrawsItWithoutAskingTheServerAgain() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let store = connectedLibraryStore(
        libraryBrowser: libraryBrowser,
        refreshScheduler: refreshScheduler
    )
    let album = fixtureLibraryAlbum()
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [], albums: [album]))
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(libraryBrowser.requests.count == 1)

    for destination in [DulcetSidebarDestination.search, .nowPlaying, .settings] {
        store.selectDestination(destination)
        store.selectDestination(.library)
        #expect(store.snapshot.state == .libraryBrowse, "returning from \(destination)")
        #expect(store.snapshot.albums == [album], "returning from \(destination)")
        #expect(libraryBrowser.requests.count == 1, "returning from \(destination)")
    }

    // The cadence keeps running across navigation, because it measures time since the last full
    // read — not time since the person last looked at the screen.
    #expect(refreshScheduler.scheduledCount == 1)
}

/// The instrument is not blind: the counter does move when a read is genuinely required.
@Test @MainActor
func reconnectingReadsTheLibraryAgainEvenWhenOneIsHeld() throws {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        libraryRefreshCadence: .seconds(60),
        libraryRefreshScheduler: refreshScheduler,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.library)
    libraryBrowser.complete(.loaded(
        musicFolders: [],
        artists: [],
        albums: [fixtureLibraryAlbum()]
    ))
    #expect(libraryBrowser.requests.count == 1)

    store.selectDestination(.library)
    #expect(libraryBrowser.requests.count == 1)

    // Connecting again describes a different session, so the held library stops being an answer
    // and the connection itself reads — the person pressed Reconnect on the library screen.
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    #expect(libraryBrowser.requests.count == 2)
    libraryBrowser.complete(.loaded(
        musicFolders: [],
        artists: [],
        albums: [fixtureLibraryAlbum()]
    ))

    // And once that read has finished, re-entry is free again.
    store.selectDestination(.search)
    store.selectDestination(.library)
    #expect(libraryBrowser.requests.count == 2)
}

/// 🚨 The window this protects is everything between the preview painting and the sync
/// committing. Its DURATION is a property of the sync's transport, not of this behaviour, and it
/// has already changed once by about two orders of magnitude — so this control deliberately does
/// not depend on it, and neither does the guard it covers.
///
/// `selectDestination(.library)` is this surface's ONLY way back out of an album detail; there is
/// no separate back action, which `republishHeldLibrary` says in so many words. During that window
/// `libraryReadCompleted` is still false, so backing out fell straight through the held-data guard,
/// cancelled the whole in-flight pair, and started a second one — replacing the grid the person was
/// looking at with a loading spinner and re-reading the entire library.
///
/// Asserting that the grid is shown passes identically before and after the fix, so this asserts
/// the REQUEST COUNT, and also that the live operation was never cancelled: the outcome and the
/// process, because the outcome alone is satisfied by a cancel-and-restart that lands on the same
/// albums.
@Test @MainActor
func backingOutOfAnAlbumWhileTheFirstReadRunsDoesNotStartASecondWalk() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let store = connectedLibraryStore(
        libraryBrowser: libraryBrowser,
        refreshScheduler: refreshScheduler
    )
    let album = fixtureUnreadAlbum()

    // The preview paints. The sync behind it has not finished, so the operation is still live and
    // `libraryReadCompleted` is still false — this is the whole window under test.
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [album]))
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(libraryBrowser.requests.count == 1)

    store.selectAlbum(album.id)
    #expect(store.snapshot.state == .albumDetailMultiDisc)

    store.selectDestination(.library)

    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.snapshot.albums == [album])
    #expect(libraryBrowser.requests.count == 1)
    #expect(libraryBrowser.operations.last?.cancelCount == 0)

    // The read that was left alone still finishes, and still replaces the preview with the
    // committed library. Guarding initiation must not cost the answer.
    libraryBrowser.completeAgain(.loaded(
        musicFolders: [],
        artists: [],
        albums: [fixtureLibraryAlbum()]
    ))
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.snapshot.albums == [fixtureLibraryAlbum()])
    #expect(libraryBrowser.requests.count == 1)
    #expect(refreshScheduler.scheduledCount == 1)
}

/// Nothing has been drawn yet, so there is no grid to redraw — but there is also nothing to
/// restart. Re-entering during the blank part of the window must keep showing the loading surface
/// rather than publishing an empty library over a read that is still running.
@Test @MainActor
func reEnteringBeforeThePreviewArrivesKeepsLoadingRatherThanRereading() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let store = connectedLibraryStore(
        libraryBrowser: libraryBrowser,
        refreshScheduler: refreshScheduler
    )
    #expect(store.snapshot.state == .libraryLoading)
    #expect(libraryBrowser.requests.count == 1)

    store.selectDestination(.library)

    #expect(store.snapshot.state == .libraryLoading)
    #expect(libraryBrowser.requests.count == 1)
    #expect(libraryBrowser.operations.last?.cancelCount == 0)
}

/// A read that failed is not a library, so the error surface's Try Again — which re-enters the
/// destination — must reach the server.
@Test @MainActor
func aFailedLibraryReadIsRetriedWhenTheLibraryIsEnteredAgain() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let store = connectedLibraryStore(
        libraryBrowser: libraryBrowser,
        refreshScheduler: refreshScheduler
    )
    libraryBrowser.complete(.failed(DulcetLibraryFailure(kind: .timeout)))
    #expect(store.snapshot.state == .libraryError)
    #expect(libraryBrowser.requests.count == 1)

    store.selectDestination(.library)
    #expect(libraryBrowser.requests.count == 2)
    #expect(store.snapshot.state == .libraryLoading)
}

/// A read interrupted part way through is not a library either: leaving cancels it, and coming
/// back must read rather than redraw a half-answered one.
@Test @MainActor
func leavingTheLibraryCancelsAReadThatHasNotFinished() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let store = connectedLibraryStore(
        libraryBrowser: libraryBrowser,
        refreshScheduler: refreshScheduler
    )
    #expect(store.snapshot.state == .libraryLoading)

    store.selectDestination(.search)
    #expect(libraryBrowser.operations.last?.cancelCount == 1)

    store.selectDestination(.library)
    #expect(libraryBrowser.requests.count == 2)
    #expect(store.snapshot.state == .libraryLoading)
}

/// Connecting from Settings does not itself open the library — only a Reconnect pressed ON the
/// library screen does that. So the held library has to be invalidated by the connection, or
/// walking to Library afterwards would redraw the previous session's albums without asking.
/// Found by mutation: removing that invalidation left every other test green.
@Test @MainActor
func connectingFromSettingsInvalidatesTheHeldLibrary() throws {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        libraryRefreshCadence: .seconds(60),
        libraryRefreshScheduler: refreshScheduler,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.library)
    libraryBrowser.complete(.loaded(
        musicFolders: [],
        artists: [],
        albums: [fixtureLibraryAlbum()]
    ))
    #expect(libraryBrowser.requests.count == 1)

    // Connect again from Settings: the connection lands on Library, which reads the new server
    // rather than showing the library held from the old one.
    store.selectDestination(.settings)
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Other",
        normalizedServerURL: "https://other.example.invalid"
    )))
    #expect(libraryBrowser.requests.count == 2)
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.state == .libraryLoading)
}

/// A search can return an album the last library read did not include — the server has it and we
/// simply have not looked since. Held data answers navigation only when it can actually answer it,
/// so that case reads rather than dropping the person on a grid they did not ask for.
@Test @MainActor
func activatingASearchResultAbsentFromTheHeldLibraryReadsAgain() async throws {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let search = ControlledServerSearch()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        serverSearch: search,
        searchDebounce: .zero,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    let album = fixtureLibraryAlbum()
    store.selectDestination(.library)
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [], albums: [album]))
    #expect(libraryBrowser.requests.count == 1)

    store.selectDestination(.search)
    store.searchQuery = "opaque"
    await settleSearchTask(until: { search.requests.count == 1 })
    let held = searchResult(id: album.id.rawID, title: album.title, kind: .album)
    let absent = searchResult(id: "album:not-in-the-held-library", title: "Newer", kind: .album)
    search.complete(at: 0, .loaded(searchPage(results: [held, absent])))

    // An album the held library does contain is navigation, and costs nothing.
    store.activateSearchResult(held.id)
    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.snapshot.selectedAlbum?.id == album.id)
    #expect(libraryBrowser.requests.count == 1)

    // One it does not contain must reach the server rather than silently show the grid.
    store.selectDestination(.search)
    store.activateSearchResult(absent.id)
    #expect(libraryBrowser.requests.count == 2)
    #expect(store.snapshot.state == .libraryLoading)
}

/// `.preview` makes "a preview is not an ending" unrepresentable. This is the other half: an
/// ending is final. A preview arriving after the authoritative result would blank the library —
/// tracks back to zero, restoration coverage back to partial — and ordering across two HTTP
/// clients is not something the consumer can assume.
@Test @MainActor
func aPreviewArrivingAfterTheAuthoritativeResultIsIgnored() throws {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let refreshScheduler = CountingLibraryRefreshScheduler()
    let source = DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        playbackController: playback,
        libraryRefreshCadence: .seconds(60),
        libraryRefreshScheduler: refreshScheduler,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    )
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    store.selectDestination(.library)

    let complete = fixtureLibraryAlbum()
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [fixtureUnreadAlbum()]))
    libraryBrowser.completeAgain(.loaded(musicFolders: [], artists: [], albums: [complete]))
    #expect(store.snapshot.albums.first?.areTracksLoaded == true)
    #expect(store.snapshot.albums.first?.tracks.count == 1)
    #expect(playback.restoredCoverages.last == .wholeLibrary)

    // A preview for the same open, delivered late.
    libraryBrowser.completeAgain(.preview(
        musicFolders: [],
        artists: [],
        albums: [fixtureUnreadAlbum()]
    ))

    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.snapshot.albums.first?.areTracksLoaded == true)
    #expect(store.snapshot.albums.first?.tracks.count == 1)
    #expect(store.snapshot.albums.map(\.id) == [complete.id])
    #expect(playback.restoredCoverages.last == .wholeLibrary)
}

// MARK: - Library-wide playback before track lists exist

/// The predicate behind the Play All / Shuffle enablement. The review found that removing all
/// four `.disabled(...)` modifiers still passed the whole suite, because nothing asserted either
/// the decision or what it protects. This asserts the decision.
@Test @MainActor
func wholeLibraryPlaybackIsOnlyPossibleOnceSomeTrackListExists() {
    func snapshot(albums: [DulcetAlbum], looseTracks: [DulcetTrack] = []) -> DulcetSnapshot {
        DulcetSnapshot(
            state: .libraryBrowse,
            selectedDestination: .library,
            accountConnected: true,
            connectivity: .online(serverName: "Music"),
            albums: albums,
            looseTracks: looseTracks,
            recentlyAddedTracks: [],
            captureDate: Date(timeIntervalSince1970: 0)
        )
    }
    let unread = fixtureUnreadAlbum()
    let complete = fixtureLibraryAlbum()

    #expect(!snapshot(albums: []).canPlayWholeLibrary)
    #expect(!snapshot(albums: [unread]).canPlayWholeLibrary)
    #expect(!snapshot(albums: [unread, unread]).canPlayWholeLibrary)
    #expect(snapshot(albums: [complete]).canPlayWholeLibrary)
    #expect(snapshot(albums: [unread, complete]).canPlayWholeLibrary)
    #expect(snapshot(albums: [unread], looseTracks: complete.tracks).canPlayWholeLibrary)
}

/// And this asserts what it protects: with no track list anywhere, the action reaches the
/// playback boundary as nothing at all rather than as an empty queue.
@Test @MainActor
func playingTheWholeLibraryBeforeTrackListsExistQueuesNothing() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = connectedLibraryStore(
        connector: ControlledAccountConnector(),
        libraryBrowser: libraryBrowser,
        playback: playback
    )
    let album = fixtureUnreadAlbum()
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [album]))
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(!store.snapshot.canPlayWholeLibrary)

    store.playLibrary(shuffle: false)
    store.playLibrary(shuffle: true)
    store.playAlbum(album.id, shuffle: false)
    #expect(playback.queueIntents.isEmpty)

    // The instrument is not blind: once the tracks arrive the same actions do build a queue.
    libraryBrowser.completeAgain(.loaded(
        musicFolders: [],
        artists: [],
        albums: [fixtureLibraryAlbum()]
    ))
    #expect(store.snapshot.canPlayWholeLibrary)
    store.playLibrary(shuffle: false)
    #expect(playback.queueIntents.count == 1)
}

/// Play All is offered over a library whose track lists nobody has read: pressing it reads
/// them, and the queue is built once, from every track, when the last read answers.
@Test @MainActor
func playingTheWholeLibraryReadsUnreadTrackListsThenQueuesOnce() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = connectedLibraryStore(
        connector: ControlledAccountConnector(),
        libraryBrowser: libraryBrowser,
        playback: playback
    )
    let album = fixtureUnreadAlbum()
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [album]))
    #expect(!store.snapshot.canPlayWholeLibrary)

    store.playLibrary(shuffle: false)
    #expect(libraryBrowser.albumTrackRequests == [album.id.rawID])
    #expect(playback.queueIntents.isEmpty, "Nothing plays before the read answers")

    libraryBrowser.completeAlbumTracks(.loaded(fixtureLibraryAlbum().tracks))
    #expect(playback.queueIntents.count == 1)
    let intent = try #require(playback.queueIntents.first)
    #expect(intent.tracks.map(\.id) == fixtureLibraryAlbum().tracks.map(\.id))
    #expect(intent.sourceKind == .library)
    #expect(libraryBrowser.albumTrackRequests.count == 1, "Each unread album is read once")
}

/// Two presses before the reads answer: the first press's reads are abandoned, so only the
/// second builds a queue.
@Test @MainActor
func aSecondPlayAllAbandonsTheFirstPressReads() throws {
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = connectedLibraryStore(
        connector: ControlledAccountConnector(),
        libraryBrowser: libraryBrowser,
        playback: playback
    )
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [fixtureUnreadAlbum()]))

    store.playLibrary(shuffle: false)
    store.playLibrary(shuffle: true)
    #expect(libraryBrowser.albumTrackRequests.count == 2)
    // The first press's read answers: abandoned, it adopts nothing and queues nothing.
    libraryBrowser.completeAlbumTracks(.loaded(fixtureLibraryAlbum().tracks))
    #expect(playback.queueIntents.isEmpty)
    libraryBrowser.completeAlbumTracks(.loaded(fixtureLibraryAlbum().tracks))
    #expect(playback.queueIntents.count == 1)
    #expect(playback.queueIntents.first?.shuffle == true)
}

/// Every read failed: there is nothing to play, and nothing reaches the playback boundary.
@Test @MainActor
func playAllWhoseEveryReadFailsQueuesNothing() {
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = connectedLibraryStore(
        connector: ControlledAccountConnector(),
        libraryBrowser: libraryBrowser,
        playback: playback
    )
    libraryBrowser.complete(.preview(musicFolders: [], artists: [], albums: [fixtureUnreadAlbum()]))
    store.playLibrary(shuffle: false)
    libraryBrowser.completeAlbumTracks(.failed(DulcetLibraryFailure(kind: .unreachable)))
    #expect(libraryBrowser.albumTrackRequests.count == 1)
    #expect(playback.queueIntents.isEmpty)
}

// MARK: - Shell navigation: playback leaves the person where they are

@MainActor
private func connectedShellStore(
    navigation: DulcetPlaybackStartNavigation
) -> (DulcetPresentationStore, ControlledPlaybackController, DulcetAlbum, DulcetArtist) {
    let connector = ControlledAccountConnector()
    let libraryBrowser = ControlledLibraryBrowser()
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        libraryBrowser: libraryBrowser,
        playbackController: playback,
        providerInstanceIDFactory: { "provider-instance-fixture" },
        playbackStartNavigation: navigation
    ))
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    let album = fixtureLibraryAlbum()
    let artist = DulcetArtist(
        id: try! #require(album.credits.first?.id),
        name: "Opaque Artist",
        mediaSourceID: nil
    )
    store.selectDestination(.library)
    libraryBrowser.complete(.loaded(musicFolders: [], artists: [artist], albums: [album]))
    return (store, playback, album, artist)
}

@MainActor
private func readyPresentation(for album: DulcetAlbum) -> DulcetPlaybackPresentation {
    DulcetPlaybackPresentation(status: .ready, nowPlaying: DulcetNowPlaying(
        sessionID: DulcetPlaybackSessionID("session-shell"),
        current: album.tracks[0],
        queue: album.tracks,
        elapsed: .seconds(3),
        isPlaying: true,
        outputName: "Fixture output",
        volume: 1,
        audioFormat: DulcetAudioFormat(codec: "FLAC", sampleRateKilohertz: 44.1)
    ))
}

@Test @MainActor
func playingATrackLeavesTheAlbumPageShowingAndCarriesNowPlayingEverywhere() {
    let (store, playback, album, _) = connectedShellStore(navigation: .stayOnCurrentSurface)
    store.selectAlbum(album.id)
    #expect(store.snapshot.state == .albumDetailMultiDisc)

    store.activateTrack(albumID: album.id, trackID: album.tracks[0].id)
    #expect(playback.queueIntents.count == 1)
    // Still on the album: the bar says what is playing, the page does not go away.
    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.selectedAlbum?.id == album.id)
    #expect(store.snapshot.playbackStatus == .preparing)

    playback.publish(readyPresentation(for: album))
    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.snapshot.nowPlaying?.current.id == album.tracks[0].id)

    // Every later publication carries it -- navigation used to drop it until the next tick.
    store.selectDestination(.search)
    #expect(store.snapshot.selectedDestination == .search)
    #expect(store.snapshot.nowPlaying?.current.id == album.tracks[0].id)
    store.selectDestination(.library)
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.snapshot.nowPlaying?.current.id == album.tracks[0].id)
    store.selectDestination(.settings)
    #expect(store.snapshot.nowPlaying?.current.id == album.tracks[0].id)

    playback.publish(.unavailable)
    #expect(store.snapshot.nowPlaying == nil)
    #expect(store.snapshot.playbackStatus == .unavailable)
}

@Test @MainActor
func showNowPlayingNavigationStillMovesToNowPlayingForTV() {
    let (store, playback, album, _) = connectedShellStore(navigation: .showNowPlaying)
    store.selectAlbum(album.id)
    store.activateTrack(albumID: album.id, trackID: album.tracks[0].id)
    #expect(store.snapshot.selectedDestination == .nowPlaying)
    playback.publish(readyPresentation(for: album))
    #expect(store.snapshot.state == .nowPlaying)
}

@Test
func playbackStartNavigationDefaultsStayPutWhereANowPlayingBarExists() {
#if os(tvOS)
    #expect(DulcetPlaybackStartNavigation.platformDefault == .showNowPlaying)
#else
    #expect(DulcetPlaybackStartNavigation.platformDefault == .stayOnCurrentSurface)
#endif
}

@Test @MainActor
func aPlaybackTickDoesNotEmptyTheArtistPage() {
    let (store, playback, album, artist) = connectedShellStore(navigation: .stayOnCurrentSurface)
    store.showArtist(artist.id)
    #expect(store.snapshot.state == .artistDetail)
    #expect(store.snapshot.selectedArtist?.id == artist.id)
    playback.publish(readyPresentation(for: album))
    #expect(store.snapshot.state == .artistDetail)
    #expect(store.snapshot.selectedArtist?.id == artist.id)
}

@Test @MainActor
func artistAndAlbumLinksResolveOnlyToPagesTheLibraryHolds() {
    let (store, _, album, artist) = connectedShellStore(navigation: .stayOnCurrentSurface)
    let track = album.tracks[0]

    // By identity, then by an unambiguous name; never to an artist the library does not list.
    #expect(store.libraryArtistID(for: DulcetCredit(role: .artist, name: "x", id: artist.id)) == artist.id)
    #expect(store.libraryArtistID(for: DulcetCredit(role: .artist, name: artist.name, id: nil)) == artist.id)
    #expect(store.libraryArtistID(for: DulcetCredit(role: .artist, name: "Nobody", id: nil)) == nil)
    #expect(store.libraryArtistID(for: DulcetCredit(
        role: .artist,
        name: "Featured",
        id: DulcetProviderItemID(providerInstanceID: "provider-instance-fixture", rawID: "artist:unlisted")
    )) == nil)

    #expect(store.libraryAlbumID(for: track) == album.id)
    let unknown = DulcetTrack(
        id: DulcetProviderItemID(providerInstanceID: "p", rawID: "t:other"),
        title: "Other",
        credits: [],
        albumTitle: "Some Other Album",
        duration: .seconds(1),
        mediaSourceID: nil,
        artwork: DulcetArtwork(seed: "o", palette: .tealSun)
    )
    #expect(store.libraryAlbumID(for: unknown) == nil)

    store.selectDestination(.search)
    store.showArtist(artist.id)
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.state == .artistDetail)
    store.showAlbum(album.id)
    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.snapshot.selectedAlbum?.id == album.id)
}

@Test @MainActor
func queueEditingIsOfferedOnlyWhenTheControllerCanEdit() {
    let (store, _, _, _) = connectedShellStore(navigation: .stayOnCurrentSurface)
    #expect(!store.queueEditingEnabled)

    let editing = EditingPlaybackController()
    let editingStore = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: editing
    ))
    #expect(editingStore.queueEditingEnabled)
    let album = fixtureLibraryAlbum()
    let addition = DulcetQueueAddition.album(album)
    editingStore.editQueue(.playNext(addition))
    #expect(editing.edits == [.playNext(addition)])
}

@Test @MainActor
func trackRowQueueSwipeWiringReusesQueueEditsPlaysLightHapticAndSkipsUnavailableOfflineRows() throws {
    let (nonEditingStore, _, _, _) = connectedShellStore(navigation: .stayOnCurrentSurface)
    let editing = EditingPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: editing
    ))
    let baseTrack = try #require(fixtureLibraryAlbum().tracks.first)
    let addition = DulcetQueueAddition.track(baseTrack, in: store)
    let searchAddition = DulcetQueueAddition.searchResult(baseTrack)

    // Without a queue-editing playback controller, no swipe queue action is offered.
    #expect(!DulcetTrackRow<EmptyView>.offersQueueSwipeActions(
        track: baseTrack,
        addition: addition,
        in: nonEditingStore
    ))

    // Online playable catalog and search rows offer trailing queue swipe actions; queue entries do not.
    #expect(DulcetTrackRow<EmptyView>.offersQueueSwipeActions(
        track: baseTrack,
        addition: addition,
        in: store
    ))
    #expect(DulcetTrackRow<EmptyView>.offersQueueSwipeActions(
        track: baseTrack,
        addition: searchAddition,
        in: store,
        offline: false,
        isSearchResult: true
    ))
    #expect(!DulcetTrackRow<EmptyView>.offersQueueSwipeActions(
        track: baseTrack,
        addition: addition,
        in: store,
        allowsTrackDrag: false
    ))

    // Offline rows offer queue actions only when locally playable and activatable.
    for state in [DulcetDownloadState.notDownloaded, .queued, .downloading, .failed, .interrupted] {
        let notLocal = baseTrack.replacingDownloadState(state)
        #expect(!DulcetTrackRow<EmptyView>.offersQueueSwipeActions(
            track: notLocal,
            addition: DulcetQueueAddition.track(notLocal, in: store),
            in: store,
            offline: true
        ))
    }
    for state in [DulcetDownloadState.downloaded, .cached, .stale] {
        let local = baseTrack.replacingDownloadState(state)
        #expect(DulcetTrackRow<EmptyView>.offersQueueSwipeActions(
            track: local,
            addition: DulcetQueueAddition.track(local, in: store),
            in: store,
            offline: true,
            hasActivation: true
        ))
        // If the reader still marks the row unavailable offline (no activation), do not offer queue actions.
        #expect(!DulcetTrackRow<EmptyView>.offersQueueSwipeActions(
            track: local,
            addition: DulcetQueueAddition.track(local, in: store),
            in: store,
            offline: true,
            hasActivation: false
        ))
    }
    // An offline-unavailable search result row never offers queue actions.
    #expect(!DulcetTrackRow<EmptyView>.offersQueueSwipeActions(
        track: baseTrack.replacingDownloadState(.downloaded),
        addition: searchAddition,
        in: store,
        offline: true,
        isSearchResult: true
    ))
    // An unplayable track never offers queue actions.
    let unplayable = DulcetTrack(
        id: baseTrack.id,
        title: baseTrack.title,
        credits: baseTrack.credits,
        albumTitle: baseTrack.albumTitle,
        discNumber: baseTrack.discNumber,
        trackNumber: baseTrack.trackNumber,
        duration: baseTrack.duration,
        sourceContainer: baseTrack.sourceContainer,
        mediaSourceID: baseTrack.mediaSourceID,
        artwork: baseTrack.artwork,
        availability: .metadataOnly,
        isFavorite: baseTrack.isFavorite,
        downloadState: .downloaded,
        albumID: baseTrack.albumID
    )
    #expect(!DulcetTrackRow<EmptyView>.offersQueueSwipeActions(
        track: unplayable,
        addition: DulcetQueueAddition(tracks: [unplayable], sourceKind: .library, sourceID: nil, sourceDisplayName: "Library"),
        in: store
    ))

    #if DEBUG
    let wasEnabled = DulcetUIProofMarkers.isEnabled
    DulcetUIProofMarkers.isEnabled = true
    defer { DulcetUIProofMarkers.isEnabled = wasEnabled }
    let markerBaseline = DulcetUIProofMarkers.log.entries.count
    #endif

    // Swipe actions fire the light queue haptic and forward Play Next / Add to Queue.
    DulcetQueueInsertionMenuItems.playNext(addition, in: store, haptic: .queue)
    DulcetQueueInsertionMenuItems.addToQueue(searchAddition, in: store, haptic: .queue)
    // Context and More menus leave haptic nil, keeping menu actions silent.
    DulcetQueueInsertionMenuItems.playNext(addition, in: store)
    // Unavailable-offline calls neither edit the queue nor fire a haptic.
    DulcetQueueInsertionMenuItems.playNext(addition, in: store, unavailableOffline: true, haptic: .queue)
    DulcetQueueInsertionMenuItems.addToQueue(addition, in: nonEditingStore, haptic: .queue)

    #expect(editing.edits == [
        .playNext(addition),
        .playLater(searchAddition),
        .playNext(addition),
    ])
    #if DEBUG
    let haptics = DulcetUIProofMarkers.log.entries.dropFirst(markerBaseline).filter { $0.hasPrefix("haptic:") }
    #expect(Array(haptics) == ["haptic:queue", "haptic:queue"])
    #endif
}

@Test @MainActor
func droppingDraggedItemsOntoTheQueueAddsEachResolvableOneToTheEnd() throws {
    DulcetQueueDragRegistry.removeAll()
    let editing = EditingPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: editing
    ))
    let album = fixtureLibraryAlbum()
    let albumAddition = DulcetQueueAddition.album(album)
    let trackAddition = DulcetQueueAddition.searchResult(try #require(album.tracks.first))

    let albumDrag = DulcetQueueDragRegistry.register(albumAddition)
    let trackDrag = DulcetQueueDragRegistry.register(trackAddition)
    let nothing = DulcetQueueDragRegistry.register(nil)
    let foreign = DulcetQueueDragItem(ticket: UUID())

    // Order is the drop's, and tickets the process never issued, or issued for nothing, add
    // nothing rather than failing the whole drop.
    #expect(DulcetQueueDragRegistry.dropOntoQueue([trackDrag, foreign, nothing, albumDrag], store: store))
    #expect(editing.edits == [.playLater(trackAddition), .playLater(albumAddition)])

    // A drop made only of unresolvable tickets reports that it did nothing.
    #expect(!DulcetQueueDragRegistry.dropOntoQueue([foreign, nothing], store: store))
    #expect(editing.edits.count == 2)
}

@Test @MainActor
func aDragWhoseTracksAreReadOnDropReadsOnlyWhenDroppedAndQueuesWhatTheReadReturns() throws {
    DulcetQueueDragRegistry.removeAll()
    let editing = EditingPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: editing
    ))
    let album = fixtureLibraryAlbum()
    let read = DulcetQueueAddition.album(album)
    let trackAddition = DulcetQueueAddition.searchResult(try #require(album.tracks.first))

    var reads = 0
    var finish: [@MainActor (DulcetQueueAddition?) -> Void] = []
    let deferred = DulcetQueueDragRegistry.register(deferred: { completion in
        reads += 1
        finish.append(completion)
    })
    // Lifting reads nothing, and the drag already counts as one the queue would take.
    #expect(reads == 0)
    #expect(DulcetQueueDragRegistry.activeDragCarriesAddition)
    #expect(DulcetQueueDragRegistry.addition(for: deferred) == nil)

    // A drop is accepted at once and reads once; nothing is queued until the read answers, and
    // the entry resolved at the time goes first, as the drop's order says.
    let track = DulcetQueueDragRegistry.register(trackAddition)
    #expect(DulcetQueueDragRegistry.dropOntoQueue([deferred, track], store: store))
    #expect(reads == 1)
    #expect(editing.edits == [.playLater(trackAddition)])
    finish[0](read)
    #expect(editing.edits == [.playLater(trackAddition), .playLater(read)])

    // A read with nothing to add (it has said so itself) queues nothing and does not refuse again.
    #expect(DulcetQueueDragRegistry.dropOntoQueue([deferred], store: store))
    finish[1](nil)
    #expect(editing.edits.count == 2)
    #expect(store.snapshot.refusedQueueEdits == 0)

    // A drag that cannot be added is a ticket for nothing, refused out loud on the drop.
    let refused = DulcetQueueDragRegistry.register(deferred: nil)
    #expect(!DulcetQueueDragRegistry.activeDragCarriesAddition)
    #expect(!DulcetQueueDragRegistry.dropOntoQueue([refused], store: store))
    #expect(reads == 2)
    #expect(store.snapshot.refusedQueueEdits == 1)
}

@Test @MainActor
func theDragRegistryForgetsAbandonedDragsBeyondItsCapacity() {
    DulcetQueueDragRegistry.removeAll()
    let addition = DulcetQueueAddition.album(fixtureLibraryAlbum())
    let first = DulcetQueueDragRegistry.register(addition)
    let rest = (0..<DulcetQueueDragRegistry.capacity).map { _ in DulcetQueueDragRegistry.register(addition) }
    #expect(DulcetQueueDragRegistry.addition(for: first) == nil)
    #expect(DulcetQueueDragRegistry.addition(for: rest[0]) == addition)
    #expect(DulcetQueueDragRegistry.addition(for: rest[rest.count - 1]) == addition)
}

@Test @MainActor
func aDropCannotEditAQueueTheControllerCannotEdit() {
    DulcetQueueDragRegistry.removeAll()
    let (store, _, _, _) = connectedShellStore(navigation: .stayOnCurrentSurface)
    let drag = DulcetQueueDragRegistry.register(.album(fixtureLibraryAlbum()))
    #expect(!DulcetQueueDragRegistry.dropOntoQueue([drag], store: store))
}

@Test @MainActor
func theSearchCommandAsksTheFieldForFocusUntilTheFieldTakesIt() {
    let (store, _, _, _) = connectedShellStore(navigation: .stayOnCurrentSurface)
    #expect(!store.searchFocusRequested)
    store.focusSearch()
    #expect(store.selectedDestination == .search)
    #expect(store.searchFocusRequested)
    // Already on Search: the command still asks, because the field may have lost focus.
    store.searchFocusRequestHandled()
    store.focusSearch()
    #expect(store.searchFocusRequested)
    store.searchFocusRequestHandled()
    #expect(!store.searchFocusRequested)
}

@MainActor
private final class EditingPlaybackController: DulcetPlaybackControlling, DulcetQueueEditing {
    private(set) var edits: [DulcetQueueEditIntent] = []
    var refusesEdits = false
    var currentPresentation: DulcetPlaybackPresentation = .unavailable
    func setPresentationHandler(_ handler: @escaping @MainActor (DulcetPlaybackPresentation) -> Void) {}
    func configure(account: DulcetPlaybackAccount) {}
    func restorePersistedQueue(with tracks: [DulcetTrack], catalogCoverage: DulcetLibraryCatalogCoverage) {}
    func replaceQueueAndPlay(_ intent: DulcetPlaybackQueueIntent) {}
    func send(_ intent: DulcetPlaybackControlIntent) {}
    func disconnect() {}
    func edit(_ intent: DulcetQueueEditIntent) -> Bool {
        edits.append(intent)
        return !refusesEdits
    }
}

// MARK: Local-network access

@MainActor
private final class ControlledLocalNetworkAccess: DulcetLocalNetworkAccessProbing {
    final class Watch: DulcetLocalNetworkAccessWatch {
        var cancelled = false
        func cancel() { cancelled = true }
    }

    private(set) var watchedURLs: [String] = []
    private(set) var watches: [Watch] = []
    private var onChange: (@MainActor (DulcetLocalNetworkAccess) -> Void)?

    func watch(
        serverURL: String,
        onChange: @escaping @MainActor (DulcetLocalNetworkAccess) -> Void
    ) -> any DulcetLocalNetworkAccessWatch {
        watchedURLs.append(serverURL)
        self.onChange = onChange
        let watch = Watch()
        watches.append(watch)
        return watch
    }

    func answer(_ access: DulcetLocalNetworkAccess) {
        onChange?(access)
    }
}

@MainActor
private func localNetworkStore() -> (DulcetPresentationStore, ControlledAccountConnector, ControlledLocalNetworkAccess) {
    let connector = ControlledAccountConnector()
    let probe = ControlledLocalNetworkAccess()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        localNetworkAccess: probe
    ))
    store.accountServerURL = "http://10.0.0.20:4533"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.accountAllowLocalHTTP = true
    return (store, connector, probe)
}

private func accountFailure(_ kind: DulcetAccountFailureKind) -> DulcetAccountFailurePresentation {
    DulcetAccountErrorPresenter.presentation(for: DulcetAccountErrorContext(kind: kind, serverName: "10.0.0.20"))
}

@MainActor
private func shownFailureKind(_ store: DulcetPresentationStore) -> DulcetAccountFailureKind? {
    if case let .failed(failure) = store.snapshot.accountConnection { return failure.kind }
    return nil
}

@Test @MainActor
func aLocalServerBlockedByLocalNetworkPrivacySaysSoAndConnectsOnceAccessIsGranted() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))

    // The system is asked before the server is blamed, and the spinner stays up meanwhile.
    #expect(probe.watchedURLs == ["http://10.0.0.20:4533"])
    #expect(store.snapshot.state == .accountConnecting)

    probe.answer(.denied)
    #expect(shownFailureKind(store) == .localNetworkAccessDenied)
    #expect(connector.requests.count == 1)

    // Granting access -- answering the prompt, or turning the switch on -- retries by itself.
    probe.answer(.notDenied)
    #expect(connector.requests.count == 2)
    #expect(store.snapshot.state == .accountConnecting)

    // Once per request: a server still unreachable after the grant is reported, not retried
    // again every time the permission is toggled.
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    probe.answer(.notDenied)
    #expect(connector.requests.count == 2)
}

@Test @MainActor
func anUnreachableServerThatPrivacyDidNotBlockKeepsItsOwnFailure() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportTimeout)))
    probe.answer(.notDenied)
    #expect(shownFailureKind(store) == .transportTimeout)
    #expect(connector.requests.count == 1)
}

@Test @MainActor
func onlyTransportFailuresConsultLocalNetworkPrivacy() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.invalidCredentials)))
    #expect(probe.watchedURLs.isEmpty)
    #expect(shownFailureKind(store) == .invalidCredentials)
}

@Test @MainActor
func aNewSubmissionStopsWatchingForTheOldOnesAccess() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    store.submitAccountConnection()
    #expect(probe.watches.first?.cancelled == true)
    // A late grant for the superseded request starts nothing.
    probe.answer(.notDenied)
    #expect(connector.requests.count == 2)
}

@Test
func localNetworkDenialHasCatalogedCopy() {
    let presentation = DulcetAccountErrorPresenter.presentation(for: DulcetAccountErrorContext(
        kind: .localNetworkAccessDenied,
        serverName: "10.0.0.20"
    ))
    #expect(presentation.title == "Allow Dulcet to Find Devices on Your Local Network")
    #expect(presentation.kind.family == .transport)
}

// MARK: - Per-destination navigation (a tab bar and a sidebar keep each place as it was left)

@Test @MainActor
func libraryComesBackAsItWasLeftAndChoosingItAgainReturnsToTheGrid() {
    let (store, _, album, artist) = connectedShellStore(navigation: .stayOnCurrentSurface)
    store.showArtist(artist.id)
    store.selectAlbum(album.id)
    #expect(store.libraryPath == [.artist(artist.id), .album(album.id)])
    #expect(store.snapshot.state == .albumDetailMultiDisc)

    // Away and back: the stack is kept while away, and the album is what comes back.
    store.navigate(to: .search)
    #expect(store.snapshot.selectedDestination == .search)
    #expect(store.libraryPath == [.artist(artist.id), .album(album.id)])
    store.navigate(to: .library)
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.snapshot.selectedAlbum?.id == album.id)
    #expect(store.libraryPath == [.artist(artist.id), .album(album.id)])

    // Back pops one page -- to the artist, not the grid.
    store.popLibrary(to: [.artist(artist.id)])
    #expect(store.snapshot.state == .artistDetail)
    #expect(store.snapshot.selectedArtist?.id == artist.id)
    #expect(store.libraryPath == [.artist(artist.id)])

    // Choosing the destination already showing returns it to its root.
    store.navigate(to: .library)
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.libraryPath.isEmpty)
    // And a root stays a root when the person leaves and returns.
    store.navigate(to: .settings)
    store.navigate(to: .library)
    #expect(store.snapshot.state == .libraryBrowse)
}

@Test @MainActor
func aPageOpenedFromAnotherDestinationStartsTheLibraryStackOnTheGrid() {
    let (store, _, album, artist) = connectedShellStore(navigation: .stayOnCurrentSurface)
    store.showArtist(artist.id)
    store.navigate(to: .search)
    // "Go to Album" from the player or a search result: the album on the grid, not on top of
    // an artist page the person left somewhere else.
    store.showAlbum(album.id)
    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.libraryPath == [.album(album.id)])
    store.popLibrary(to: [])
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(store.libraryPath.isEmpty)
}

@Test @MainActor
func aBackGestureThatIsNotAPopChangesNothing() {
    let (store, _, album, _) = connectedShellStore(navigation: .stayOnCurrentSurface)
    store.selectAlbum(album.id)
    // The navigation stack reporting the path it already holds, or one it never held, is not a
    // request to go anywhere.
    store.popLibrary(to: [.album(album.id)])
    store.popLibrary(to: [.artist(album.id)])
    #expect(store.snapshot.state == .albumDetailMultiDisc)
    #expect(store.libraryPath == [.album(album.id)])
}

@Test @MainActor
func theFixtureKeepsLibraryPagesPerDestinationToo() throws {
    let store = DulcetPresentationStore(source: DulcetDeterministicDataSource())
    let album = try #require(store.snapshot.albums.first)
    store.selectAlbum(album.id)
    store.navigate(to: .search)
    store.navigate(to: .library)
    #expect(store.snapshot.selectedAlbum?.id == album.id)
    store.navigate(to: .library)
    #expect(store.snapshot.state == .libraryBrowse)
}

@Test @MainActor
func theFixtureKeepsTheChosenContentTabAndItsPlayingAlbum() throws {
    let source = DulcetDeterministicDataSource(playbackStartNavigation: .stayOnCurrentSurface)
    let store = DulcetPresentationStore(source: source)
    let album = try #require(store.snapshot.albums.first { !$0.tracks.isEmpty })
    store.selectAlbum(album.id)
    store.activateTrack(albumID: album.id, trackID: album.tracks[0].id)
    store.navigate(to: .search)
    store.navigate(to: .listenNow)
    #expect(store.selectedDestination == .listenNow)
    #expect(source.currentSnapshot.selectedDestination == .listenNow)
    #expect(store.libraryPath == [.album(album.id)])
    #expect(store.showsNowPlayingBar)
    #expect(store.snapshot.nowPlaying?.current.id == album.tracks[0].id)
    store.navigate(to: .library)
    #expect(store.snapshot.selectedAlbum?.id == album.id)
    store.navigate(to: .library)
    #expect(store.libraryPath.isEmpty)
}

// MARK: - Playback start navigation reaches the fixture's shell proofs

@Test @MainActor
func theFixtureFollowsThePlaybackStartNavigationItIsGiven() throws {
    for navigation in [DulcetPlaybackStartNavigation.stayOnCurrentSurface, .showNowPlaying] {
        let store = DulcetPresentationStore(source: DulcetDeterministicDataSource(
            playbackStartNavigation: navigation
        ))
        let album = try #require(store.snapshot.albums.first { !$0.tracks.isEmpty })
        store.selectAlbum(album.id)
        store.activateTrack(albumID: album.id, trackID: album.tracks[0].id)
        #expect(store.snapshot.nowPlaying?.current.id == album.tracks[0].id)
        #expect(store.snapshot.selectedDestination
            == (navigation == .showNowPlaying ? .nowPlaying : .library))
    }
}

// MARK: - A failed track is not a dead end

@Test @MainActor
func aFailedTrackNamesItselfAndSkipAndRetryReachPlayback() throws {
    let source = DulcetDeterministicDataSource(failingTrackTitles: ["Disc 1 Track 1"])
    let store = DulcetPresentationStore(source: source)
    let album = try #require(store.snapshot.albums.first { $0.tracks.first?.title == "Disc 1 Track 1" })
    store.activateTrack(albumID: album.id, trackID: album.tracks[0].id)
    #expect(store.snapshot.playbackFailed)
    #expect(store.snapshot.playbackFailure?.track?.title == "Disc 1 Track 1")
    #expect(store.snapshot.playbackFailure?.canSkip == true)
    #expect(store.snapshot.playbackFailure?.canRetry == true)
    #expect(store.showsNowPlayingBar)

    // Dismissed, the bar goes away -- until playback does anything else.
    store.dismissPlaybackFailure()
    #expect(!store.showsNowPlayingBar)
    store.sendPlaybackControl(.retry)
    #expect(!store.snapshot.playbackFailed)
    #expect(store.snapshot.nowPlaying?.current.title == "Disc 1 Track 1")
    #expect(store.showsNowPlayingBar)
}

@Test @MainActor
func aNewFailureAfterADismissalShowsTheBarAgain() throws {
    let source = DulcetDeterministicDataSource(failingTrackTitles: ["Disc 1 Track 1"])
    let store = DulcetPresentationStore(source: source)
    let album = try #require(store.snapshot.albums.first { $0.tracks.first?.title == "Disc 1 Track 1" })
    store.activateTrack(albumID: album.id, trackID: album.tracks[0].id)
    store.dismissPlaybackFailure()
    #expect(!store.showsNowPlayingBar)
    // The fixture goes from failed straight to failed again, with no playing or preparing
    // snapshot in between: the person starting it is what makes it a new failure to show.
    store.activateTrack(albumID: album.id, trackID: album.tracks[0].id)
    #expect(store.snapshot.playbackFailed)
    #expect(store.showsNowPlayingBar)
}

@Test @MainActor
func skippingAFailedTrackPlaysTheNextEntry() throws {
    let store = DulcetPresentationStore(source: DulcetDeterministicDataSource(
        failingTrackTitles: ["Disc 1 Track 1"]
    ))
    let album = try #require(store.snapshot.albums.first { $0.tracks.first?.title == "Disc 1 Track 1" })
    store.activateTrack(albumID: album.id, trackID: album.tracks[0].id)
    store.sendPlaybackControl(.next)
    #expect(!store.snapshot.playbackFailed)
    #expect(store.snapshot.nowPlaying?.current.id == album.tracks[1].id)
}

@Test(arguments: [DulcetPlaybackSurfaceStatus.ready, .failed]) @MainActor
func everySurfaceReadsOneFailurePredicate(status: DulcetPlaybackSurfaceStatus) {
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: playback
    ))
    // `.ready` with nothing to present is an item that went missing: the Mac and tvOS surface
    // already called it a failure, and the iPhone and iPad player and bar must agree.
    playback.publish(DulcetPlaybackPresentation(status: status, nowPlaying: nil))
    #expect(store.snapshot.playbackFailed)
    #expect(store.showsNowPlayingBar)
    store.selectDestination(.nowPlaying)
    #expect(store.snapshot.state == .nowPlayingFailed)
}

// MARK: - A refused queue edit says so

@Test @MainActor
func aRefusedQueueEditIsCountedOnTheSnapshot() {
    let editing = EditingPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: editing
    ))
    let entry = DulcetQueueEntryID("entry-gone")
    store.editQueue(.remove(entry))
    #expect(store.snapshot.refusedQueueEdits == 0)
    editing.refusesEdits = true
    store.editQueue(.remove(entry))
    store.editQueue(.clearUpcoming)
    #expect(store.snapshot.refusedQueueEdits == 2)
    #expect(editing.edits.count == 3)
}

@Test @MainActor
func aMoveAtOrBeforeTheCurrentSongIsIgnoredWithoutARefusalNotice() {
    let editing = EditingPlaybackController()
    let tracks = ["a", "b", "c", "d"].map { raw in
        DulcetTrack(
            id: DulcetProviderItemID(providerInstanceID: "fixture", rawID: raw),
            title: raw.uppercased(), credits: [], albumTitle: nil, duration: .seconds(60),
            mediaSourceID: nil, artwork: DulcetArtwork(seed: raw, palette: .indigoCoral)
        )
    }
    let entries = tracks.enumerated().map { DulcetQueueEntry(id: .init("e-\($0)"), track: $1) }
    editing.currentPresentation = DulcetPlaybackPresentation(
        status: .ready,
        nowPlaying: DulcetNowPlaying(
            current: tracks[1], queue: tracks, currentIndex: 1, elapsed: .zero, isPlaying: true,
            outputName: "Speaker", volume: 1,
            audioFormat: DulcetAudioFormat(codec: "FLAC", sampleRateKilohertz: 44.1),
            queueEntries: entries, currentEntryIndex: 1
        )
    )
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: editing
    ))

    store.editQueue(.move(.init("e-1"), toIndex: 2))
    store.editQueue(.move(.init("e-0"), toIndex: 2))
    store.editQueue(.move(.init("e-2"), toIndex: 1))
    #expect(editing.edits.isEmpty)
    #expect(store.snapshot.refusedQueueEdits == 0)

    store.editQueue(.move(.init("e-3"), toIndex: 2))
    #expect(editing.edits == [.move(.init("e-3"), toIndex: 2)])

    editing.refusesEdits = true
    store.editQueue(.move(.init("e-3"), toIndex: 2))
    #expect(store.snapshot.refusedQueueEdits == 0)
}

// MARK: - A late local-network grant connects where the person is

@Test @MainActor
func accessGrantedAfterThePersonMovedOnConnectsWithoutTakingThemBack() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    #expect(store.snapshot.selectedDestination == .settings)

    store.navigate(to: .library)
    let libraryState = store.snapshot.state
    #expect(store.snapshot.selectedDestination == .library)

    probe.answer(.notDenied)
    #expect(connector.requests.count == 2)
    #expect(store.snapshot.selectedDestination == .library, "no spinner on Settings")
    #expect(store.snapshot.state == libraryState)

    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "http://10.0.0.20:4533"
    )))
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.accountConnected)
    #expect(store.snapshot.state == .emptyLibraryConnected, "the library opens on the connection")
}

@Test @MainActor
func anInPlaceRetryThatFailsIsRecordedWhereSettingsShowsIt() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    store.navigate(to: .search)
    probe.answer(.notDenied)
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    #expect(store.snapshot.selectedDestination == .search)
    #expect(shownFailureKind(store) == .transportUnreachable)
    store.navigate(to: .settings)
    #expect(shownFailureKind(store) == .transportUnreachable)
}

// MARK: - The failure message offers only what is there

@MainActor
private func failure(canSkip: Bool, canRetry: Bool = true, stoppedPartway: Bool = false) -> DulcetFailedPlayback {
    DulcetFailedPlayback(
        track: fixtureLibraryAlbum().tracks[0],
        canSkip: canSkip,
        canRetry: canRetry,
        stoppedPartway: stoppedPartway
    )
}

@Test @MainActor
func theLastEntrysFailureDoesNotOfferASkipThatIsNotThere() {
    // The last entry with repeat off, and a one-track queue under repeat-all, both reach the
    // player as a failure that cannot skip: nothing else follows the failed track.
    let message = DulcetPlaybackFailedView.message(for: failure(canSkip: false))
    #expect(message == "Dulcet couldn’t start this song. Try it again.")
    #expect(!message.localizedCaseInsensitiveContains("skip"))
}

@Test @MainActor
func aFailureWithSomewhereToGoOffersBoth() {
    #expect(DulcetPlaybackFailedView.message(for: failure(canSkip: true))
        == "Dulcet couldn’t start this song. Try it again, or skip to the next one.")
}

@Test @MainActor
func aTrackThatStoppedPartwayIsNotSaidToHaveFailedToStart() {
    let withSkip = DulcetPlaybackFailedView.message(for: failure(canSkip: true, stoppedPartway: true))
    let withoutSkip = DulcetPlaybackFailedView.message(for: failure(canSkip: false, stoppedPartway: true))
    #expect(withSkip == "This song stopped partway through. Try it again, or skip to the next one.")
    #expect(withoutSkip == "This song stopped partway through. Try it again.")
    #expect(![withSkip, withoutSkip].contains { $0.contains("start") })
}

@Test @MainActor
func aFailureWithNothingOnOfferSendsThePersonBackToTheLibrary() {
    #expect(DulcetPlaybackFailedView.message(for: .undescribed)
        == "Return to your library and choose another song.")
    #expect(DulcetPlaybackFailedView.message(for: failure(canSkip: true, canRetry: false))
        == "Dulcet couldn’t start this song. Skip to the next one.")
}

// MARK: - Only the failure dismissed stays away

@Test @MainActor
func aDismissedFailureComesBackWhenPlaybackStartsWithoutTheStore() {
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: playback
    ))
    let failed = DulcetPlaybackPresentation(status: .failed, nowPlaying: nil, failure: failure(canSkip: true))
    playback.publish(failed)
    store.dismissPlaybackFailure()
    #expect(!store.showsNowPlayingBar)
    // Started from the lock screen or a headset: nothing goes through the store, and the same
    // track fails again. Playback did something else in between, so this is a new failure.
    playback.publish(DulcetPlaybackPresentation(status: .preparing, nowPlaying: nil))
    playback.publish(failed)
    #expect(store.showsNowPlayingBar)
}

@Test @MainActor
func aDifferentFailureAfterADismissalShowsTheBarWithNothingInBetween() {
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: playback
    ))
    playback.publish(DulcetPlaybackPresentation(status: .failed, nowPlaying: nil, failure: failure(canSkip: true)))
    store.dismissPlaybackFailure()
    #expect(!store.showsNowPlayingBar)
    // The same failure republished stays dismissed...
    playback.publish(DulcetPlaybackPresentation(status: .failed, nowPlaying: nil, failure: failure(canSkip: true)))
    #expect(!store.showsNowPlayingBar)
    // ...but another track failing is not the failure the person put away.
    let otherTrack = DulcetTrack(
        id: DulcetProviderItemID(providerInstanceID: "provider-instance-fixture", rawID: "track:other"),
        title: "Other Track",
        credits: [],
        albumTitle: "Opaque Album",
        duration: .seconds(90),
        mediaSourceID: nil,
        artwork: DulcetArtwork(seed: "track:other", palette: .indigoCoral)
    )
    let other = DulcetFailedPlayback(track: otherTrack, canSkip: false, canRetry: true)
    playback.publish(DulcetPlaybackPresentation(status: .failed, nowPlaying: nil, failure: other))
    #expect(store.snapshot.playbackFailure == other)
    #expect(store.showsNowPlayingBar)
}

@MainActor
private func failure(
    entry: String,
    attempt: String,
    canSkip: Bool,
    stoppedPartway: Bool = false
) -> DulcetPlaybackPresentation {
    DulcetPlaybackPresentation(status: .failed, nowPlaying: nil, failure: DulcetFailedPlayback(
        track: fixtureLibraryAlbum().tracks[0],
        canSkip: canSkip,
        canRetry: true,
        stoppedPartway: stoppedPartway,
        queueEntryID: entry,
        attemptID: attempt
    ))
}

@Test @MainActor
func aQueueEditThatChangesWhatSkipCanDoLeavesADismissedFailureAway() {
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: playback
    ))
    playback.publish(failure(entry: "entry:1", attempt: "attempt:1", canSkip: false))
    store.dismissPlaybackFailure()
    #expect(!store.showsNowPlayingBar)
    // Adding a track after the failed one gives Skip somewhere to go. The failure is the same
    // one the person put away, so the bar stays away.
    playback.publish(failure(entry: "entry:1", attempt: "attempt:1", canSkip: true))
    #expect(store.snapshot.playbackFailure?.canSkip == true)
    #expect(!store.showsNowPlayingBar)
}

@Test @MainActor
func anotherAttemptOrAnotherKindOfFailureIsNotTheOneDismissed() {
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: playback
    ))
    playback.publish(failure(entry: "entry:1", attempt: "attempt:1", canSkip: true))
    store.dismissPlaybackFailure()
    #expect(!store.showsNowPlayingBar)
    // The same entry and track, a later attempt: a new failure.
    playback.publish(failure(entry: "entry:1", attempt: "attempt:2", canSkip: true))
    #expect(store.showsNowPlayingBar)

    store.dismissPlaybackFailure()
    #expect(!store.showsNowPlayingBar)
    // The same attempt, now reported as having stopped partway: a different failure.
    playback.publish(failure(entry: "entry:1", attempt: "attempt:2", canSkip: true, stoppedPartway: true))
    #expect(store.showsNowPlayingBar)

    store.dismissPlaybackFailure()
    // The same track at another place in the queue: a different entry, so a different failure.
    playback.publish(failure(entry: "entry:2", attempt: "attempt:2", canSkip: true, stoppedPartway: true))
    #expect(store.showsNowPlayingBar)
}

#if os(macOS)
/// The system mini player keeps one height, so a failed track's bar must too: a title and status
/// that wrapped to two lines each spilled out of the capsule over the page (round 11 iPhone frames).
@Test @MainActor
func aFailedTracksBarKeepsOneLineEachAtAnyWidth() {
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: playback
    ))
    playback.publish(failure(entry: "entry:1", attempt: "attempt:1", canSkip: true))
    #expect(store.snapshot.playbackFailed)
    func height(width: CGFloat) -> CGFloat {
        let host = NSHostingView(rootView: DulcetNowPlayingBar(store: store, onOpen: {})
            .environment(store)
            .frame(width: width))
        host.frame = NSRect(x: 0, y: 0, width: width, height: 400)
        host.layoutSubtreeIfNeeded()
        return host.fittingSize.height
    }
    let wide = height(width: 900)
    let narrow = height(width: 250)
    #expect(wide > 0)
    #expect(narrow == wide, "the failed bar grew from \(wide) to \(narrow) pt when narrow")
}
#endif

// MARK: - The bar and the player say the same thing

// tvOS has no now-playing bar, so there is nothing there for the player to agree with.
#if os(macOS) || os(iOS)
@Test @MainActor
func theBarAndThePlayerAgreeThatATrackStoppedPartway() {
    let partway = failure(canSkip: true, stoppedPartway: true)
    let title = fixtureLibraryAlbum().tracks[0].title
    #expect(DulcetNowPlayingBar.failureLine(for: partway) == "Stopped partway through")
    #expect(DulcetNowPlayingBar.failureAnnouncement(for: partway)
        == "\u{201C}\(title)\u{201D} stopped partway through")
    #expect(DulcetPlaybackFailedView.message(for: partway).contains("stopped partway"))
    // None of the three says it could not play, or could not start.
    for text in [
        DulcetNowPlayingBar.failureLine(for: partway),
        DulcetNowPlayingBar.failureAnnouncement(for: partway),
        DulcetPlaybackFailedView.message(for: partway),
    ] {
        #expect(!text.localizedCaseInsensitiveContains("couldn\u{2019}t"), "\(text)")
    }

    let beforeStart = failure(canSkip: true)
    #expect(DulcetNowPlayingBar.failureLine(for: beforeStart) == "Couldn’t play this song")
    #expect(DulcetNowPlayingBar.failureAnnouncement(for: beforeStart)
        == "Couldn\u{2019}t play \u{201C}\(title)\u{201D}")
    for text in [
        DulcetNowPlayingBar.failureLine(for: beforeStart),
        DulcetNowPlayingBar.failureAnnouncement(for: beforeStart),
        DulcetPlaybackFailedView.message(for: beforeStart),
    ] {
        #expect(!text.contains("partway"), "\(text)")
    }
}
#endif

// MARK: - A drop that carries nothing is refused out loud

@Test @MainActor
func aDropThatCarriesNothingIsRefusedOutLoud() throws {
    DulcetQueueDragRegistry.removeAll()
    let editing = EditingPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ControlledAccountConnector(),
        playbackController: editing
    ))
    // A disabled tile -- offline, or its track list not read yet -- still lifts, so the drag
    // interaction keeps one identity; what it carries is nothing, and the drag says so.
    let nothing = DulcetQueueDragRegistry.register(nil)
    #expect(!DulcetQueueDragRegistry.activeDragCarriesAddition)
    #expect(!DulcetQueueDragRegistry.dropOntoQueue([nothing], store: store))
    #expect(editing.edits.isEmpty)
    #expect(store.snapshot.refusedQueueEdits == 1, "a drop that adds nothing must not be silent")

    // A drag that carries something is not refused.
    let addition = DulcetQueueAddition.album(fixtureLibraryAlbum())
    let something = DulcetQueueDragRegistry.register(addition)
    #expect(DulcetQueueDragRegistry.activeDragCarriesAddition)
    #expect(DulcetQueueDragRegistry.dropOntoQueue([something], store: store))
    #expect(store.snapshot.refusedQueueEdits == 1)
}

// MARK: - An in-place local-network retry never moves the person

@Test @MainActor
func anInPlaceRetryNeverMovesThePersonAndConnectionShowsItConnecting() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    store.navigate(to: .library)
    probe.answer(.notDenied)
    #expect(connector.requests.count == 2, "the grant retried in place")
    #expect(store.snapshot.selectedDestination == .library)

    // The person opens Connection while the retry runs: it is connecting, not refused.
    store.navigate(to: .settings)
    #expect(shownFailureKind(store) == nil, "the refusal no longer applies")
    #expect(store.snapshot.accountConnection == .connecting)
    #expect(store.snapshot.state == .accountConnecting)

    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "http://10.0.0.20:4533"
    )))
    #expect(store.snapshot.selectedDestination == .settings, "an in-place retry never moves them")
    #expect(store.snapshot.accountConnected)
    #expect(store.snapshot.state == .accountConnected)
}

/// The grant is answered by the live watch, not by whatever the account status happens to show:
/// opening a saved account's library replaces the refusal on the status with "saved", and the
/// person who went there is the one most waiting for the connection.
@Test @MainActor
func accessGrantedAfterASavedAccountsLibraryReplacedTheRefusalStillConnects() {
    let connector = ControlledAccountConnector()
    let probe = ControlledLocalNetworkAccess()
    let saved = DulcetAccountConnectRequest(
        serverURL: "http://10.0.0.20:4533",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: true
    )
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        credentialStore: MemoryCredentialStore(persisted: saved),
        localNetworkAccess: probe
    ))
    #expect(store.snapshot.accountConnection == .connecting, "the saved account reconnects at launch")
    store.navigate(to: .settings)
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    #expect(shownFailureKind(store) == .localNetworkAccessDenied)
    store.navigate(to: .library)
    // Navigation preserves the refusal until the grant retries in place.
    #expect(shownFailureKind(store) == .localNetworkAccessDenied)

    probe.answer(.notDenied)
    #expect(connector.requests.count == 2, "the grant retried the connection")
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.accountConnection == .connecting)

    // Opening Library again while it runs does not make the account look saved and idle, so
    // Connection still shows the connection running, with Cancel.
    store.navigate(to: .library)
    #expect(store.snapshot.accountConnection == .connecting)
    store.navigate(to: .settings)
    #expect(store.snapshot.state == .accountConnecting)
    store.navigate(to: .library)

    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "http://10.0.0.20:4533"
    )))
    #expect(store.snapshot.accountConnected)
    #expect(store.snapshot.selectedDestination == .library)
    #expect(store.snapshot.state != .accountSavedDisconnected)
    #expect(connector.requests.count == 2, "retried once, not again")
}

/// Playback knows the saved account is signing in as the app opens, so a song tapped then waits
/// for it. A server that does not answer is tried again, and playback hears that once: a song that
/// already waits goes on waiting. Its end is a connection or a refusal.
@Test(arguments: ["connects", "refused", "away then connects", "away then refused", "away then cancelled"]) @MainActor
func playbackWaitsForTheFirstSignInAfterOpening(ending: String) {
    let connector = ControlledAccountConnector()
    let playback = ControlledPlaybackController()
    let saved = DulcetAccountConnectRequest(
        serverURL: "http://10.0.0.20:4533",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: true
    )
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        credentialStore: InstanceCredentialStore(persisted: saved, providerInstanceID: "server-a"),
        playbackController: playback
    ))
    let connected = DulcetAccountConnectOutcome.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "http://10.0.0.20:4533"
    ))
    // As the connector reports a server that did not answer: it may be asked again.
    let away = DulcetAccountConnectOutcome.failed(DulcetAccountFailurePresentation(kind: .transportUnreachable,
        serverName: "Music", title: "Offline", message: "Offline", recovery: "Reconnect", automaticRetryFloor: .zero))
    #expect(store.snapshot.accountConnection == .connecting)
    #expect(playback.connectionSteps == ["pending"])
    guard ending.hasPrefix("away") else {
        connector.complete(ending == "connects" ? connected : .failed(accountFailure(.invalidCredentials)))
        #expect(playback.connectionSteps == (ending == "connects" ? ["pending", "connected", "ended"] : ["pending", "ended"]))
        return
    }
    for _ in 0 ..< 2 {
        connector.complete(away)
        #expect(playback.connectionSteps == ["pending", "tries again"], "said once, however often it is tried")
        store.submitAccountConnection()
        #expect(store.snapshot.accountConnection == .connecting)
        #expect(playback.connectionSteps == ["pending", "tries again"])
    }
    if ending == "away then cancelled" {
        // Nothing is tried again until the person or the network asks for it.
        store.cancelAccountConnection()
        #expect(playback.connectionSteps == ["pending", "tries again", "ended"])
        return
    }
    connector.complete(ending == "away then connects" ? connected : .failed(accountFailure(.invalidCredentials)))
    #expect(playback.connectionSteps == ["pending", "tries again"] + (ending == "away then connects" ? ["connected", "ended"] : ["ended"]))
}

@MainActor
private final class CommittedLibraryBrowser: DulcetLibraryBrowsing, DulcetCommittedLibraryBrowsing {
    private(set) var committedReads: [@MainActor (DulcetLibraryBrowseOutcome) -> Void] = []

    func browse(
        _ request: DulcetLibraryBrowseRequest,
        completion: @escaping @MainActor (DulcetLibraryBrowseOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation {
        ControlledLibraryOperation()
    }

    func browseCommitted(
        providerInstanceID: String,
        completion: @escaping @MainActor (DulcetLibraryBrowseOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation {
        committedReads.append(completion)
        return ControlledLibraryOperation()
    }
}

@MainActor
private final class InstanceCredentialStore: DulcetProviderInstanceCredentialStoring {
    private var persisted: DulcetAccountConnectRequest?
    private(set) var providerInstanceID: String?

    init(persisted: DulcetAccountConnectRequest, providerInstanceID: String) {
        self.persisted = persisted
        self.providerInstanceID = providerInstanceID
    }

    func load() throws -> DulcetAccountConnectRequest? { persisted }
    func save(_ request: DulcetAccountConnectRequest) throws { persisted = request }
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String) throws {
        persisted = request
        self.providerInstanceID = providerInstanceID
    }
    func stageReplacement(_ request: DulcetAccountConnectRequest, id: String, serverIdentity: String,
                          replacing old: String) throws -> @MainActor (Bool) -> Void {
        { [self] committed in if committed { try? save(request, providerInstanceID: id) } }
    }
    func delete() throws { persisted = nil }
}

/// The same retry where the saved account's library is read from what is held on the device: a
/// read begun while the retry ran must not overwrite how the retry ended.
@Test @MainActor
func aHeldLibraryReadDoesNotOverwriteHowAnInPlaceRetryEnded() {
    let connector = ControlledAccountConnector()
    let probe = ControlledLocalNetworkAccess()
    let browser = CommittedLibraryBrowser()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        credentialStore: InstanceCredentialStore(
            persisted: DulcetAccountConnectRequest(
                serverURL: "http://10.0.0.20:4533",
                username: "listener",
                password: "fixture-password",
                allowLocalHTTP: true
            ),
            providerInstanceID: "provider-instance-held"
        ),
        libraryBrowser: browser,
        localNetworkAccess: probe
    ))
    store.navigate(to: .settings)
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    store.navigate(to: .library)
    probe.answer(.notDenied)
    #expect(connector.requests.count == 2, "the grant retried the connection")
    // Library is opened again while the retry runs: a held read begins, and the status still
    // says the connection is running.
    store.navigate(to: .library)
    #expect(browser.committedReads.count == 2, "the experiment needs a held read in flight")
    #expect(store.snapshot.accountConnection == .connecting)

    connector.complete(.failed(accountFailure(.transportUnreachable)))
    #expect(shownFailureKind(store) == .transportUnreachable)
    browser.committedReads[1](.loaded(musicFolders: [], artists: [], albums: []))
    #expect(store.snapshot.state != .libraryLoading, "the held read landed")
    #expect(shownFailureKind(store) == .transportUnreachable, "the retry's outcome stands")
    store.navigate(to: .settings)
    #expect(store.snapshot.state != .accountConnecting, "nothing is connecting any more")
}

/// The person corrects the address while the refusal shows, and has not pressed Connect yet.
@Test @MainActor
func editingTheAddressWhileTheRefusalShowsEndsItAndKeepsTheEdit() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    #expect(shownFailureKind(store) == .localNetworkAccessDenied, "the experiment needs the refusal showing")

    store.accountServerURL = "http://10.0.0.99:4533"
    #expect(probe.watches.last?.cancelled == true, "the edit ends the watch")
    #expect(shownFailureKind(store) == nil, "Connection no longer promises to connect on its own")
    #expect(store.snapshot.selectedDestination == .settings)

    // A grant from the ended watch retries nothing, and the edit stays in the field.
    probe.answer(.notDenied)
    #expect(connector.requests.count == 1)
    #expect(store.accountServerURL == "http://10.0.0.99:4533")
    // ...and is still there after the person goes somewhere and comes back.
    store.navigate(to: .library)
    store.navigate(to: .settings)
    #expect(store.accountServerURL == "http://10.0.0.99:4533")

    // Connect sends what was edited.
    store.submitAccountConnection()
    #expect(connector.requests.last?.serverURL == "http://10.0.0.99:4533")
}

/// An edit that changes nothing is not an edit: the retry still comes.
@Test @MainActor
func settingTheAddressToWhatItAlreadyIsKeepsTheRetry() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    store.accountServerURL = "http://10.0.0.20:4533"
    #expect(probe.watches.last?.cancelled == false)
    probe.answer(.notDenied)
    #expect(connector.requests.count == 2, "the grant retried the connection")
}

/// The privacy check can take as long as the person takes to answer the system's prompt; someone
/// who has left the spinner meanwhile is not pulled back to Connection by its answer.
@Test @MainActor
func thePrivacyChecksAnswerArrivingAfterThePersonLeftDoesNotMoveThem() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    #expect(store.snapshot.state == .accountConnecting, "the spinner waits for the privacy check")
    store.navigate(to: .library)
    probe.answer(.denied)
    #expect(store.snapshot.selectedDestination == .library, "a denial does not move them")
    #expect(shownFailureKind(store) == .localNetworkAccessDenied, "it is recorded on the status")
    store.navigate(to: .settings)
    #expect(shownFailureKind(store) == .localNetworkAccessDenied, "Connection shows it")
    probe.answer(.notDenied)
    #expect(connector.requests.count == 2, "the grant still retries")

    // The other answer -- privacy was never the obstacle -- is recorded the same way.
    let (other, otherConnector, otherProbe) = localNetworkStore()
    other.submitAccountConnection()
    otherConnector.complete(.failed(accountFailure(.transportUnreachable)))
    other.navigate(to: .search)
    otherProbe.answer(.notDenied)
    #expect(other.snapshot.selectedDestination == .search)
    #expect(shownFailureKind(other) == .transportUnreachable)
    other.navigate(to: .settings)
    #expect(shownFailureKind(other) == .transportUnreachable)
}

@Test @MainActor
func anInPlaceRetryCanBeCancelledFromConnection() {
    let (store, connector, probe) = localNetworkStore()
    store.submitAccountConnection()
    connector.complete(.failed(accountFailure(.transportUnreachable)))
    probe.answer(.denied)
    store.navigate(to: .search)
    probe.answer(.notDenied)
    store.navigate(to: .settings)
    store.cancelAccountConnection()
    #expect(store.snapshot.selectedDestination == .settings)
    #expect(store.snapshot.state != .accountConnecting)
    // A completion arriving after the cancel changes nothing.
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "http://10.0.0.20:4533"
    )))
    #expect(!store.snapshot.accountConnected)
    #expect(store.snapshot.selectedDestination == .settings)
}

#if os(macOS)
import AppKit
import SwiftUI

/// A cover drawn before the account had connected -- the player restored at launch, a page drawn
/// while the connection was still being made -- was answered unavailable and stayed a placeholder
/// for as long as the view lived. Once the account connects, a view still showing its
/// placeholder asks again.
@Test @MainActor
func anArtworkViewDrawnBeforeTheAccountConnectedLoadsOnceItConnects() async {
    let connector = ControlledAccountConnector()
    let artworkFetcher = ControlledArtworkFetcher()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        artworkFetcher: artworkFetcher,
        providerInstanceIDFactory: { "provider-instance-fixture" }
    ))
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()

    let artwork = DulcetArtwork(
        seed: "late",
        palette: .indigoCoral,
        remoteReference: DulcetArtworkReference(
            serverID: "provider-instance-fixture",
            artworkKey: "cover:late"
        )
    )
    let hostingView = NSHostingView(rootView: DulcetArtworkView(artwork: artwork, size: 120)
        .environment(store))
    let window = NSWindow(
        contentRect: NSRect(x: 0, y: 0, width: 200, height: 200),
        styleMask: [.titled],
        backing: .buffered,
        defer: false
    )
    window.isReleasedWhenClosed = false
    window.contentView = hostingView
    window.orderFront(nil)
    defer { window.close() }
    hostingView.layoutSubtreeIfNeeded()
    for _ in 0..<20 { try? await Task.sleep(for: .milliseconds(10)) }
    #expect(!store.snapshot.accountConnected, "control: the view was drawn while connecting")
    #expect(artworkFetcher.requests.isEmpty, "control: nothing was fetched before the connection")

    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Music",
        normalizedServerURL: "https://music.example.invalid"
    )))
    for _ in 0..<50 where artworkFetcher.requests.isEmpty {
        try? await Task.sleep(for: .milliseconds(10))
    }
    #expect(store.snapshot.accountConnected)
    #expect(artworkFetcher.requests.map(\.reference.artworkKey) == ["cover:late"])
}
#endif

@Test @MainActor
func savedAccountLoadsDeviceArtworkBeforeNegotiation() async throws {
    let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid",
        username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let connector = ControlledAccountConnector()
    let fetcher = ControlledArtworkFetcher()
    let source = DulcetAccountDataSource(connector: connector,
        credentialStore: InstanceCredentialStore(persisted: request, providerInstanceID: "art-provider"),
        artworkFetcher: fetcher)
    let reference = DulcetArtworkReference(serverID: "art-provider", artworkKey: "cover:versioned")
    let png = try artworkMemoryFixturePNG()
    var loaded: Data?
    _ = source.loadArtwork(reference, sizeBucket: .pixels256) {
        if case let .loaded(data) = $0 { loaded = data }
    }
    #expect(connector.requests.count == 1)
    #expect(fetcher.requests.count == 1)
    fetcher.complete(.loaded(png))
    await artworkSettles { loaded != nil }
    #expect(loaded == png)
    #expect(fetcher.requests.first?.cachedOnly == true)
    var second: Data?
    _ = source.loadArtwork(reference, sizeBucket: .pixels256) {
        if case let .loaded(data) = $0 { second = data }
    }
    #expect(second == png)
    #expect(fetcher.requests.count == 1)
    connector.complete(.connected(DulcetConnectedAccountSummary(serverName: "Music",
        normalizedServerURL: "https://music.example.invalid")))
    _ = source.loadArtwork(reference, sizeBucket: .pixels256) { _ in }
    #expect(fetcher.requests.count == 1, "Connecting must not refetch a cached cover")
}

@Test @MainActor
func aSeenCoverIsServedSynchronouslyWithoutAnotherArtworkRead() async throws {
    let connector = ControlledAccountConnector()
    let fetcher = ControlledArtworkFetcher()
    let source = DulcetAccountDataSource(connector: connector, artworkFetcher: fetcher,
        providerInstanceIDFactory: { "art-provider" })
    let store = DulcetPresentationStore(source: source)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(serverName: "Music",
        normalizedServerURL: "https://music.example.invalid")))
    let reference = DulcetArtworkReference(serverID: "art-provider", artworkKey: "cover:versioned")
    let png = try artworkMemoryFixturePNG()
    var first = false
    _ = store.loadArtwork(reference, sizeBucket: .pixels256) { _ in first = true }
    fetcher.complete(.loaded(png))
    await artworkSettles { first }
    var loaded: Data?
    let second = store.loadArtwork(reference, sizeBucket: .pixels256) {
        if case let .loaded(data) = $0 { loaded = data }
    }
    #expect(second == nil)
    #expect(loaded == png)
    #expect(fetcher.requests.count == 1)
}

/// Fetched covers are decoded off the main actor before the cache admits them and the caller
/// hears, so a test waits for that hop.
@MainActor
func artworkSettles(_ condition: () -> Bool) async {
    for _ in 0..<200 where !condition() {
        try? await Task.sleep(for: .milliseconds(10))
    }
}

func artworkMemoryFixturePNG() throws -> Data {
    let context = try #require(CGContext(data: nil, width: 2, height: 2, bitsPerComponent: 8,
        bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    context.setFillColor(CGColor(red: 0.9, green: 0.1, blue: 0.2, alpha: 1))
    context.fill(CGRect(x: 0, y: 0, width: 2, height: 2))
    return try encodedArtworkFixture(#require(context.makeImage()))
}

private func encodedArtworkFixture(_ image: CGImage) throws -> Data {
    let png = NSMutableData()
    let destination = try #require(CGImageDestinationCreateWithData(png, "public.png" as CFString, 1, nil))
    CGImageDestinationAddImage(destination, image, nil)
    #expect(CGImageDestinationFinalize(destination))
    return png as Data
}


@Test
func streamedCoverKeepsTheRealSizeWhenStockImagesArriveBeforeAndAfterRetention() async throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let disposable = root.appendingPathComponent("cache")
    let durable = root.appendingPathComponent("retained")
    let writer = DulcetArtworkDiskCache(rootDirectory: disposable, protectedDirectory: durable)
    let large = DulcetArtworkCacheKey(serverID: "s", artworkKey: "album", sizeBucket: .pixels512)
    let small = DulcetArtworkCacheKey(serverID: "s", artworkKey: "album", sizeBucket: .pixels256)
    let stock = try encodedArtworkFixture(serverStockAlbumLike(96))
    let photo = try artworkMemoryFixturePNG()
    await writer.insert(stock, for: large)
    await writer.insert(photo, for: small, freshFor: 0)
    await writer.protectDownloadedArtwork(serverID: "s", artworkKeys: [], streamedArtworkKeys: ["album"])
    #expect(await writer.saved(for: small)?.isStale == true)
    // A later answer at exactly the retained size may also be the server's stock note.
    let refresh = await writer.insert(stock, for: small, freshFor: 60)
    #expect(refresh == photo)
    try FileManager.default.removeItem(at: disposable)

    let cold = DulcetArtworkDiskCache(rootDirectory: disposable, protectedDirectory: durable)
    let retained = await cold.saved(for: small)
    #expect(retained?.data == photo)
    #expect(retained?.isStale == false)
    #expect(await cold.statistics(serverID: "s").protectedByteCount == photo.count)
}

@Test @MainActor
func stockAtTheExactSizeUsesTheSameCoversRealCachedSizeForLoadingAndFirstPaint() async throws {
    let connector = ControlledAccountConnector()
    let fetcher = ControlledArtworkFetcher()
    let account = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid",
        username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let source = DulcetAccountDataSource(connector: connector,
        credentialStore: InstanceCredentialStore(persisted: account, providerInstanceID: "library"),
        artworkFetcher: fetcher)
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: account.serverURL)))
    let song = DulcetArtworkReference(serverID: "library", artworkKey: "track", albumID: "album")
    let key = DulcetArtworkCacheKey(serverID: "library", artworkKey: "track", sizeBucket: .pixels512)
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let cacheRoot = root.appendingPathComponent("cache")
    let durableRoot = root.appendingPathComponent("durable")
    let writer = DulcetArtworkDiskCache(rootDirectory: cacheRoot, protectedDirectory: durableRoot)
    let stock = try encodedArtworkFixture(serverStockAlbumLike(96))
    let photo = try artworkMemoryFixturePNG()
    await writer.insert(stock, for: key)
    await writer.insert(stock, for: .init(serverID: "library", artworkKey: "track", sizeBucket: .pixels1024))
    await writer.insert(photo, for: .init(serverID: "library", artworkKey: "track", sizeBucket: .pixels256))

    let cache = DulcetArtworkDiskCache(rootDirectory: cacheRoot, protectedDirectory: durableRoot)
    var result: DulcetArtworkFetchOutcome?
    _ = source.loadArtwork(song, sizeBucket: .pixels512) { result = $0 }
    fetcher.complete(.loaded(try #require(await cache.data(for: key))))
    for rejected: Set<DulcetArtworkSizeBucket> in [[.pixels512], [.pixels512, .pixels1024]] {
        await artworkSettles { fetcher.requests.count == 1 + rejected.count }
        let request = try #require(fetcher.requests.last)
        #expect(request.reference.artworkKey == "track")
        #expect(request.cachedOnly)
        #expect(request.excludedSizeBuckets == rejected)
        let sibling = try #require(await cache.alternate(for: key, excluding: request.excludedSizeBuckets))
        fetcher.complete(.loadedFromOtherSize(sibling.saved.data, sibling.bucket))
    }
    await artworkSettles { result != nil }
    guard case let .loadedFromOtherSize(data, .pixels256) = result else {
        Issue.record("Expected the song's 256-pixel image from disk")
        return
    }
    #expect(data == photo)
    #expect(source.cachedArtwork(song, sizeBucket: .pixels512, allowingOtherSizes: false) == nil)
    #expect(source.cachedArtwork(song, sizeBucket: .pixels512, allowingOtherSizes: true)?.width == 2)
    #expect(source.cachedSystemArtwork(song) == photo)
    var warm: DulcetArtworkFetchOutcome?
    _ = source.loadArtwork(song, sizeBucket: .pixels512) { warm = $0 }
    guard case let .loadedFromOtherSize(data, .pixels256) = warm else {
        Issue.record("Expected the cached photo to complete synchronously")
        return
    }
    #expect(data == photo)
    #expect(fetcher.requests.count == 3)
}

@Test @MainActor
func signOutClearsDecodedArtworkAndRejectsLateArtworkCompletion() async throws {
    let connector = ControlledAccountConnector()
    let fetcher = ControlledArtworkFetcher()
    let credentials = MemoryCredentialStore(persisted: nil)
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        artworkFetcher: fetcher, providerInstanceIDFactory: { "art-provider" })
    let store = DulcetPresentationStore(source: source)
    func connect() {
        store.accountServerURL = "https://music.example.invalid"
        store.accountUsername = "listener"
        store.accountPassword = "fixture-password"
        store.submitAccountConnection()
        connector.complete(.connected(DulcetConnectedAccountSummary(serverName: "Music",
            normalizedServerURL: "https://music.example.invalid")))
    }
    connect()
    let seen = DulcetArtworkReference(serverID: "art-provider", artworkKey: "seen-cover")
    let pending = DulcetArtworkReference(serverID: "art-provider", artworkKey: "pending-cover")
    let png = try artworkMemoryFixturePNG()
    _ = store.loadArtwork(seen, sizeBucket: .pixels256) { _ in }
    fetcher.complete(.loaded(png))
    await artworkSettles { store.cachedArtwork(seen, sizeBucket: .pixels256) != nil }
    #expect(store.cachedArtwork(seen, sizeBucket: .pixels256) != nil)
    var lateWasDelivered = false
    _ = store.loadArtwork(pending, sizeBucket: .pixels256) { _ in lateWasDelivered = true }
    store.removeAccount()
    for _ in 0..<30 { await Task.yield() }
    #expect(try credentials.load() == nil)
    #expect(fetcher.removedServerIDs == ["art-provider"])
    fetcher.complete(.loaded(png))
    for _ in 0..<20 { try await Task.sleep(for: .milliseconds(10)) }
    #expect(!lateWasDelivered)
    // Reusing the fixture provider id makes this detect retained pixels, rather than merely
    // passing because the source rejects a reference after its account id is cleared.
    connect()
    #expect(store.cachedArtwork(seen, sizeBucket: .pixels256) == nil)
    #expect(store.cachedArtwork(pending, sizeBucket: .pixels256) == nil)
}

@Test @MainActor
func serverConfirmedIdenticalCanonicalUsernameRetainsMediaAfterTypedCaseChanges() throws {
    let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice",
        password: "fixture-password", allowLocalHTTP: false)
    let credentials = InstanceCredentialStore(persisted: request, providerInstanceID: "canonical-case-provider")
    let connector = ControlledAccountConnector()
    let downloads = ControlledDownloadController()
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector,
        credentialStore: credentials, playbackController: playback, downloadController: downloads))
    store.cancelAccountConnection()
    store.accountUsername = "Alice"
    store.submitAccountConnection()
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL, canonicalUsername: "alice")))
    #expect(downloads.unconfirmedReplacements.isEmpty)
    #expect(downloads.removeAccountDataCount == 0)
    #expect(playback.disconnectCount == 0)
    #expect(downloads.configuredAccount?.providerInstanceID == "canonical-case-provider")
    #expect(try credentials.load()?.username == "alice")
}


@MainActor
final class SavedServerMemoryCredentials: DulcetSavedServerCredentialStoring {
    private var records: [String: (DulcetAccountConnectRequest, String)] = [:]
    var refuseReplacement = false
    func stageReplacement(_ request: DulcetAccountConnectRequest, id: String, serverIdentity: String,
                          replacing old: String) throws -> @MainActor (Bool) -> Void {
        if refuseReplacement { throw DulcetCredentialStoreError.interactionNotAllowed }
        records[id] = (request, serverIdentity)
        return { [self] committed in
            if committed {
                savedProviderInstanceIDs.append(id)
                providerInstanceID = id
            } else { records[id] = nil }
        }
    }
    private(set) var savedProviderInstanceIDs: [String] = []
    var providerInstanceID: String?
    var serverIdentity: String { providerInstanceID.flatMap { records[$0]?.1 } ?? "" }
    /// What the Keychain answers instead of an account's entry, until that account is saved again.
    var failures: [String: DulcetCredentialStoreError] = [:]
    func load() throws -> DulcetAccountConnectRequest? {
        if let failure = providerInstanceID.flatMap({ failures[$0] }) { throw failure }
        return providerInstanceID.flatMap { records[$0]?.0 }
    }
    func load(providerInstanceID: String) throws -> DulcetAccountConnectRequest {
        if let failure = failures[providerInstanceID] { throw failure }
        guard let record = records[providerInstanceID] else { throw DulcetCredentialStoreError.credentialMissing }
        return record.0
    }
    func serverIdentity(providerInstanceID: String) throws -> String { records[providerInstanceID]?.1 ?? "" }
    func activate(providerInstanceID: String) throws { self.providerInstanceID = providerInstanceID }
    func save(_ request: DulcetAccountConnectRequest) throws {
        try save(request, providerInstanceID: providerInstanceID ?? "server-a", serverIdentity: serverIdentity)
    }
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String) throws {
        try save(request, providerInstanceID: providerInstanceID, serverIdentity: serverIdentity)
    }
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String, serverIdentity: String) throws {
        records[providerInstanceID] = (request, serverIdentity)
        failures[providerInstanceID] = nil
        if !savedProviderInstanceIDs.contains(providerInstanceID) { savedProviderInstanceIDs.append(providerInstanceID) }
        self.providerInstanceID = providerInstanceID
    }
    func delete() throws { if let providerInstanceID { try delete(providerInstanceID: providerInstanceID) } }
    func delete(providerInstanceID: String) throws {
        records[providerInstanceID] = nil
        savedProviderInstanceIDs.removeAll { $0 == providerInstanceID }
        if self.providerInstanceID == providerInstanceID { self.providerInstanceID = nil }
    }
}

@Test @MainActor
func leavingConnectingDemoRestoresRefusedAccount() throws {
    let credentials = SavedServerMemoryCredentials()
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener",
        password: "fixture", allowLocalHTTP: false)
    try credentials.save(saved, providerInstanceID: "kept", serverIdentity: "original")
    let connector = ControlledAccountConnector()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        removeSavedAccountData: { _, _ in Issue.record("The real account must never start deletion"); return false }))
    connector.complete(.failed(accountFailure(.invalidCredentials)))
    let before = store.snapshot
    store.submitDemo(.init(serverURL: DulcetDemoMusic.serverURL, username: "guest-test", password: "guest", allowLocalHTTP: false))
    #expect(store.isDemoGuest)
    store.leaveDemo()
    #expect(store.snapshot == before)
    #expect(try credentials.load() == saved)
}

@Test("serverReplacementAsksWithCountAndCancelKeepsAccountUnchanged",
      arguments: [("navidrome", "dulcet"), ("dulcet", "navidrome")]) @MainActor
func serverReplacementAsksWithCountAndCancelKeepsAccountUnchanged(identities: (String, String)) async throws {
    let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice",
        password: "fixture", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(request, providerInstanceID: "server-a", serverIdentity: identities.0)
    let connector = ControlledAccountConnector()
    let downloads = ControlledDownloadController()
    let playback = ControlledPlaybackController()
    var removed: [String] = []
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        playbackController: playback, downloadController: downloads, providerInstanceIDFactory: { "replacement-id" },
        countAccountDownloads: { _ in 7 }, removeSavedAccountData: { id, _ in
            #expect(playback.disconnectCount > 0, "The player must retire before deletion starts")
            #expect(credentials.providerInstanceID == "server-a")
            #expect((try? credentials.load(providerInstanceID: "replacement-id")) == request)
            removed.append(id)
            return true
        })
    let store = DulcetPresentationStore(source: source)
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL,
        canonicalUsername: "alice", serverIdentity: identities.0)))
    let before = store.snapshot
    store.submitAccountConnection()
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL,
        canonicalUsername: "alice", serverIdentity: identities.1)))
    #expect(store.pendingDownloadRemovalCount == 7)
    #expect(removed.isEmpty)
    #expect(playback.disconnectCount == 0)
    #expect(credentials.providerInstanceID == "server-a")
    #expect(credentials.serverIdentity == identities.0)
    store.cancelServerReplacement()
    #expect(store.snapshot == before)
    #expect(try credentials.load() == request)
    #expect(credentials.serverIdentity == identities.0)
    #expect(removed.isEmpty)
    store.submitAccountConnection()
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL,
        canonicalUsername: "alice", serverIdentity: identities.1)))
    credentials.refuseReplacement = true
    store.confirmServerReplacement()
    #expect(store.snapshot.accountRemoval == .failed)
    #expect(removed.isEmpty)
    #expect(playback.disconnectCount == 0)
    #expect(try credentials.load() == request)
    #expect(credentials.serverIdentity == identities.0)
    credentials.refuseReplacement = false
    #expect(source.retryFailedReplacement())
    for _ in 0..<100 where credentials.providerInstanceID != "replacement-id" { await Task.yield() }
    #expect(removed == ["server-a"])
    #expect(credentials.providerInstanceID == "replacement-id")
    #expect(credentials.serverIdentity == identities.1)
    #expect(credentials.savedProviderInstanceIDs == ["replacement-id"])
    #expect(downloads.configuredAccount?.providerInstanceID == "replacement-id")
}

@Test @MainActor
func addingServerKeepsItsDraftIdleWhileTypingBesideASavedAccount() throws {
    let saved = DulcetAccountConnectRequest(serverURL: "https://one.example.invalid",
        username: "alice", password: "one", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(saved, providerInstanceID: "server-a", serverIdentity: "navidrome")
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials)
    let store = DulcetPresentationStore(source: source)
    connector.complete(.connected(.init(serverName: "Navidrome", normalizedServerURL: saved.serverURL,
        canonicalUsername: saved.username, serverIdentity: "navidrome")))
    store.selectDestination(.settings)
    store.addServer()
    #expect(store.snapshot.accountConnection == .idle)
    // A native field publishes each keystroke. Changing idle to saved here replaces the form
    // and sends focus to Reconnect, interrupting the rest of a person's address (UT-017).
    for character in "https://two.example.invalid" {
        store.accountServerURL.append(character)
        #expect(store.snapshot.accountConnection == .idle)
        #expect(source.currentSnapshot.accountForm.serverURL == store.accountServerURL)
    }
    #expect(try credentials.load() == saved)
    #expect(credentials.savedProviderInstanceIDs == ["server-a"])
    #expect(connector.requests.count == 1)
}

@Test @MainActor
func theAccountIsBackOnceItsPageCloses() throws {
    let saved = DulcetAccountConnectRequest(serverURL: "https://one.example.invalid",
        username: "alice", password: "one", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(saved, providerInstanceID: "server-a", serverIdentity: "navidrome")
    let connector = ControlledAccountConnector()
    let covers = ControlledArtworkFetcher()
    let network = ControlledLocalNetworkAccess(), delays = ManualDelays()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        artworkFetcher: covers, localNetworkAccess: network, reconnectDelays: delays))
    // Somebody types into the page while the app is still connecting, and closes it.
    store.accountPassword.append("x")
    store.accountPageClosed()
    #expect(connector.requests == [saved, saved])
    connector.complete(.connected(.init(serverName: "Navidrome", normalizedServerURL: saved.serverURL,
        canonicalUsername: saved.username, serverIdentity: "navidrome")))
    #expect(store.snapshot.accountConnection.isConnected)

    store.addServer()
    store.accountServerURL = "https://two.example.invalid"
    _ = store.loadArtwork(.init(serverID: "server-a", artworkKey: "al-1"), sizeBucket: .pixels256) { _ in }
    #expect(covers.requests.last?.normalizedServerURL == saved.serverURL && covers.requests.last?.password == saved.password)
    #expect(covers.requests.last?.cachedOnly == false)
    store.submitAccountConnection()
    // Closed before the answer: the sign-in goes on.
    store.accountPageClosed()
    #expect(store.snapshot.accountConnection == .connecting)
    connector.complete(.failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .invalidCredentials, serverName: "Two"))))
    #expect(store.accountServerURL == "https://two.example.invalid")
    store.accountPageClosed()
    #expect(store.snapshot.accountConnection.isConnected)
    #expect(store.accountServerURL == saved.serverURL && store.accountPassword == saved.password)

    // A server that can't be reached is asked about the local network first; that brings the page back as well, and isn't tried again.
    store.selectDestination(.library)
    store.addServer()
    store.accountServerURL = "https://three.example.invalid"
    store.submitAccountConnection()
    store.selectDestination(.library)
    store.accountPageClosed()
    connector.complete(.failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .transportUnreachable, serverName: "Three"))))
    network.answer(.notDenied)
    #expect(store.snapshot.selectedDestination == .settings)
    #expect(shownFailureKind(store) == .transportUnreachable)
    #expect(delays.pending == 0)

    // Another library answers at the open account's own address: it isn't online any more, whatever it was before.
    store.accountPageClosed()
    #expect(store.snapshot.accountConnection.isConnected)
    store.addServer()
    store.accountServerURL = saved.serverURL
    store.accountUsername = saved.username
    store.accountPassword = "typed"
    store.submitAccountConnection()
    connector.complete(.connected(.init(serverName: "Navidrome", normalizedServerURL: saved.serverURL,
        canonicalUsername: saved.username, serverIdentity: "dulcet")))
    store.cancelServerReplacement()
    store.accountPageClosed()
    #expect(!store.snapshot.accountConnection.isConnected && connector.requests.last == saved)
}

/// It could open somebody else's account.
@Test @MainActor
func whatWasCancelledIsNotTriedByItselfAndASignOutMeansTheOpenAccount() async throws {
    let saved = DulcetAccountConnectRequest(serverURL: "https://one.example.invalid",
        username: "alice", password: "one", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(saved, providerInstanceID: "server-a", serverIdentity: "navidrome")
    let connector = ControlledAccountConnector()
    let session = DulcetLibrarySession(factory: nil)
    var removed: [String] = []
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials, librarySession: session,
        reconnectDelays: ManualDelays(), removeSavedAccountData: { id, _ in removed.append(id); return true })
    let store = DulcetPresentationStore(source: source)
    connector.complete(.failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .transportUnreachable, serverName: "One"))))
    store.selectDestination(.settings)
    store.accountServerURL = "https://two.example.invalid"
    store.accountUsername = "bob"
    store.accountPassword = "two"
    store.submitAccountConnection()
    let asked = connector.requests.count
    #expect(connector.requests.last?.username == "bob")
    store.cancelAccountConnection()
    session.onSavedReconnectRequested?()
    #expect(connector.requests.count == asked, "somebody comes back to the app")
    #expect(store.accountUsername == "bob")
    store.accountPageClosed()
    #expect(connector.requests.count == asked + 1 && connector.requests.last == saved)
    connector.complete(.connected(.init(serverName: "Navidrome", normalizedServerURL: saved.serverURL,
        canonicalUsername: saved.username, serverIdentity: "navidrome")))

    // Add Server was tapped while the changes were still being counted.
    store.addServer()
    source.signOut(discarding: 0) { _ in }
    for _ in 0 ..< 200 where credentials.providerInstanceID != nil { try await Task.sleep(for: .milliseconds(10)) }
    #expect(removed == ["server-a"] && credentials.providerInstanceID == nil)
}

@Test @MainActor
func savedServerSwitcherKeepsEachAccountNamespaceAndNeverDeletesOnSwitch() throws {
    let first = DulcetAccountConnectRequest(serverURL: "https://one.example.invalid", username: "alice", password: "one", allowLocalHTTP: false)
    let second = DulcetAccountConnectRequest(serverURL: "https://two.example.invalid", username: "bob", password: "two", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(first, providerInstanceID: "server-a", serverIdentity: "navidrome")
    let connector = ControlledAccountConnector()
    let downloads = ControlledDownloadController()
    let playback = ControlledPlaybackController()
    var deletions = 0
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector,
        credentialStore: credentials, playbackController: playback, downloadController: downloads,
        providerInstanceIDFactory: { "server-b" }, removeSavedAccountData: { _, _ in deletions += 1; return true }))
    connector.complete(.connected(.init(serverName: "Navidrome", normalizedServerURL: first.serverURL, canonicalUsername: first.username, serverIdentity: "navidrome")))
    store.selectDestination(.settings)
    store.addServer()
    store.accountServerURL = second.serverURL
    store.accountUsername = second.username
    store.accountPassword = second.password
    store.submitAccountConnection()
    connector.complete(.connected(.init(serverName: "Dulcet", normalizedServerURL: second.serverURL, canonicalUsername: second.username, serverIdentity: "dulcet")))
    #expect(store.savedServers.count == 2)
    #expect(credentials.providerInstanceID == "server-b")
    #expect(try credentials.load(providerInstanceID: "server-a") == first)
    store.selectSavedServer("server-a")
    #expect(connector.requests.last == first)
    connector.complete(.connected(.init(serverName: "Navidrome", normalizedServerURL: first.serverURL, canonicalUsername: first.username, serverIdentity: "navidrome")))
    #expect(playback.configuredProviderInstanceID == "server-a")
    #expect(downloads.configuredAccount?.providerInstanceID == "server-a")
    store.selectSavedServer("server-b")
    connector.complete(.connected(.init(serverName: "Dulcet", normalizedServerURL: second.serverURL, canonicalUsername: second.username, serverIdentity: "dulcet")))
    #expect(playback.configuredProviderInstanceID == "server-b")
    #expect(downloads.configuredAccount?.providerInstanceID == "server-b")
    #expect(deletions == 0)
    #expect(store.pendingDownloadRemovalCount == nil)
    #expect(credentials.savedProviderInstanceIDs == ["server-a", "server-b"])
}

@Test @MainActor
func sameServerUpgradeOrRestartKeepsAccountAndMediaNamespace() throws {
    let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice", password: "fixture", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(request, providerInstanceID: "server-a", serverIdentity: "same-stable-lineage")
    let connector = ControlledAccountConnector()
    let downloads = ControlledDownloadController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials, downloadController: downloads))
    for version in ["Navidrome 1.0", "Navidrome 2.0", "Navidrome restarted"] {
        if connector.requests.count > 1 || store.snapshot.accountConnected { store.submitAccountConnection() }
        connector.complete(.connected(.init(serverName: version, normalizedServerURL: request.serverURL,
            canonicalUsername: "alice", serverIdentity: "same-stable-lineage")))
        #expect(store.pendingDownloadRemovalCount == nil)
        #expect(credentials.providerInstanceID == "server-a")
        #expect(downloads.configuredAccount?.providerInstanceID == "server-a")
    }
    #expect(downloads.removeAccountDataCount == 0)
}

#if os(macOS)
import SwiftUI
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// The shipping root and account view, with a controlled server response and in-memory secrets.
/// Native accessibility activation exercises the same Button action as touch, keyboard or remote.
@Test @MainActor
func savedServerChooserIsReachableFromAccountAndActivatesItsEntry() async throws {
    let first = DulcetAccountConnectRequest(serverURL: "https://one.example.invalid", username: "alice", password: "fixture-a", allowLocalHTTP: false)
    let second = DulcetAccountConnectRequest(serverURL: "https://two.example.invalid", username: "bob", password: "fixture-b", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(second, providerInstanceID: "server-b", serverIdentity: "dulcet")
    try credentials.save(first, providerInstanceID: "server-a", serverIdentity: "navidrome")
    let connector = ControlledAccountConnector()
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector,
        credentialStore: credentials, playbackController: playback))
    connector.complete(.connected(.init(serverName: "Navidrome", normalizedServerURL: first.serverURL,
        canonicalUsername: first.username, serverIdentity: "navidrome")))
#if os(macOS)
    _ = NSApplication.shared
    let enhanced = NSAccessibility.Attribute(rawValue: "AXEnhancedUserInterface")
    let previous = NSApp.accessibilityAttributeValue(enhanced) ?? false
    NSApp.accessibilitySetValue(true, forAttribute: enhanced)
    defer { NSApp.accessibilitySetValue(previous, forAttribute: enhanced) }
    let host = NSHostingView(rootView: DulcetSettingsView(store: store))
    let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1180, height: 900),
        styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentView = host
    window.makeKeyAndOrderFront(nil)
    defer { window.close() }
    let root: NSObject = host
    let accountID = "Settings Account pane"
#else
    let controller = UIHostingController(rootView: DulcetRootView(store: store))
#if os(tvOS)
    let size = CGSize(width: 1920, height: 1080)
#else
    let size = UIScreen.main.bounds.size
#endif
    let window = UIWindow(frame: CGRect(origin: .zero, size: size))
    window.rootViewController = controller
    window.makeKeyAndVisible()
    controller.loadViewIfNeeded()
    controller.view.frame = window.bounds
    controller.view.layoutIfNeeded()
    defer { window.isHidden = true }
    let root: NSObject = controller.view
#if os(iOS)
    let accountID = "dulcet.account.open"
#else
    let accountID = "dulcet.tab.settings"
#endif
#endif
    func element(_ id: String) async -> NSObject? {
        let end = ContinuousClock.now.advanced(by: .seconds(5))
        repeat {
            if let found = savedServerAccessibilityDescendants(root).first(where: {
                savedServerAccessibilityValue("accessibilityIdentifier", $0) as? String == id
            }) { return found }
            try? await Task.sleep(for: .milliseconds(25))
        } while ContinuousClock.now < end
        return nil
    }
#if !os(macOS)
    let account = try #require(await element(accountID), "Root offers Account directly")
    savedServerAccessibilityActivate(account)
#endif
    let entry = try #require(await element("dulcet.account.server.server-b"), "Account shows the second saved server")
    let add = try #require(await element("dulcet.account.add-server"), "Account offers Add Server beside saved servers")
    #expect(savedServerAccessibilityValue("accessibilityLabel", add) != nil)
    savedServerAccessibilityActivate(entry)
    #expect(connector.requests.last == second, "Native activation must connect the chosen saved account")
    connector.complete(.connected(.init(serverName: "Dulcet", normalizedServerURL: second.serverURL,
        canonicalUsername: second.username, serverIdentity: "dulcet")))
    #expect(playback.configuredProviderInstanceID == "server-b")
    #expect(credentials.savedProviderInstanceIDs.count == 2)
    print("DULCET SAVED SERVER UI PASS root=\(accountID) selected=server-b kept=2")
}

@MainActor
private func savedServerAccessibilityValue(_ name: String, _ object: NSObject) -> Any? {
    let selector = NSSelectorFromString(name)
    guard object.responds(to: selector) else { return nil }
    return object.perform(selector)?.takeUnretainedValue()
}

@MainActor
private func savedServerAccessibilityDescendants(_ root: NSObject) -> [NSObject] {
    var result: [NSObject] = []
    var pending = [root]
    var visited: Set<ObjectIdentifier> = []
    while let next = pending.popLast() {
        guard visited.insert(ObjectIdentifier(next)).inserted else { continue }
        result.append(next)
#if os(macOS)
        pending.append(contentsOf: savedServerAccessibilityValue("accessibilityChildren", next) as? [NSObject] ?? [])
        if let view = next as? NSView { pending.append(contentsOf: view.subviews) }
#else
        if let view = next as? UIView { pending.append(contentsOf: view.subviews) }
        if let children = next.accessibilityElements as? [NSObject] { pending.append(contentsOf: children) }
        let count = next.accessibilityElementCount()
        if count > 0 && count < 2000 {
            for index in 0..<count {
                if let child = next.accessibilityElement(at: index) as? NSObject { pending.append(child) }
            }
        }
#endif
    }
    return result
}

@MainActor
private func savedServerAccessibilityActivate(_ object: NSObject) {
#if os(macOS)
    let selector = #selector(NSAccessibilityProtocol.accessibilityPerformPress)
    #expect(object.responds(to: selector))
    _ = object.perform(selector)
#else
    #expect(object.accessibilityActivate())
#endif
}
#endif


@Test @MainActor
func savedServerCanSwitchToItsOfflineLibraryWithoutNetworkAndAuthenticationFailuresStayVisible() throws {
    let first = DulcetAccountConnectRequest(serverURL: "https://one.example.invalid", username: "alice", password: "fixture-a", allowLocalHTTP: false)
    let second = DulcetAccountConnectRequest(serverURL: "https://two.example.invalid", username: "bob", password: "fixture-b", allowLocalHTTP: false)
    for failureKind in [DulcetAccountFailureKind.transportUnreachable, .invalidCredentials] {
        let credentials = SavedServerMemoryCredentials()
        try credentials.save(second, providerInstanceID: "server-b", serverIdentity: "dulcet")
        try credentials.save(first, providerInstanceID: "server-a", serverIdentity: "navidrome")
        let connector = ControlledAccountConnector()
        let playback = ControlledPlaybackController()
        let downloads = ControlledDownloadController()
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector,
            credentialStore: credentials, playbackController: playback, downloadController: downloads))
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: first.serverURL, canonicalUsername: first.username, serverIdentity: "navidrome")))
        store.selectSavedServer("server-b")
        connector.complete(.failed(accountFailure(failureKind)))
        if failureKind == .transportUnreachable {
            #expect(credentials.providerInstanceID == "server-b")
            #expect(playback.offlineConfiguredProviderInstanceID == "server-b")
            #expect(downloads.configuredAccount?.providerInstanceID == "server-b")
            #expect(!downloads.automaticContactPermitted)
            #expect(store.selectedDestination == .listenNow)
        } else {
            #expect(credentials.providerInstanceID == "server-a")
            store.accountPassword = "n"
        }
        #expect(shownFailureKind(store) == failureKind, "Typing the new password changes nothing on the page, or the cursor leaves its field")
        #expect(downloads.removeAccountDataCount == 0)
        #expect(credentials.savedProviderInstanceIDs.count == 2)
    }
}

#if os(iOS) || os(tvOS)
import SwiftUI

/// The UIKit Kit targets are hostless. This verifies the account action boundary and root
/// composition; native touch/remote accessibility activation requires an app-hosted UI proof.
@Test @MainActor
func savedServerChooserAccountActionsSelectEntryAndKeepBothServers() throws {
    let first = DulcetAccountConnectRequest(serverURL: "https://one.example.invalid", username: "alice", password: "fixture-a", allowLocalHTTP: false)
    let second = DulcetAccountConnectRequest(serverURL: "https://two.example.invalid", username: "bob", password: "fixture-b", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(second, providerInstanceID: "server-b", serverIdentity: "dulcet")
    try credentials.save(first, providerInstanceID: "server-a", serverIdentity: "navidrome")
    let connector = ControlledAccountConnector()
    let playback = ControlledPlaybackController()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector,
        credentialStore: credentials, playbackController: playback))
    connector.complete(.connected(.init(serverName: "Navidrome", normalizedServerURL: first.serverURL,
        canonicalUsername: first.username, serverIdentity: "navidrome")))
    _ = DulcetRootView(store: store)
    store.navigate(to: .settings)
    #expect(store.selectedDestination == .settings)
    #expect(store.savedServers.map(\.id).sorted() == ["server-a", "server-b"])
    store.selectSavedServer("server-b")
    #expect(connector.requests.last == second)
    connector.complete(.connected(.init(serverName: "Dulcet", normalizedServerURL: second.serverURL,
        canonicalUsername: second.username, serverIdentity: "dulcet")))
    #expect(playback.configuredProviderInstanceID == "server-b")
    #expect(credentials.savedProviderInstanceIDs.count == 2)
    print("DULCET SAVED SERVER ACTIONS PASS selected=server-b kept=2 native-ui=unproven")
}
#endif

@Test @MainActor
func detectedServerReplacementQuarantinesDownloadsBeforeNegotiationAndCancelKeepsMedia() throws {
    let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice", password: "fixture", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(request, providerInstanceID: "server-a", serverIdentity: "navidrome")
    let connector = ControlledAccountConnector()
    let downloads = ControlledDownloadController()
    let session = DulcetLibrarySession(factory: nil)
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        playbackController: ControlledPlaybackController(), downloadController: downloads, librarySession: session,
        countAccountDownloads: { _ in 7 })
    let store = DulcetPresentationStore(source: source)
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL,
        canonicalUsername: "alice", serverIdentity: "navidrome")))
    session.onServerIdentityChanged?()
    #expect(downloads.identityRejectionCount == 1, "Quarantine must precede even the account negotiation answer")
    #expect(downloads.removeAccountDataCount == 0)
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL,
        canonicalUsername: "alice", serverIdentity: "dulcet")))
    #expect(store.pendingDownloadRemovalCount == 7)
    let rejectionCount = downloads.identityRejectionCount
    store.cancelServerReplacement()
    #expect(downloads.identityRejectionCount == rejectionCount && rejectionCount > 0, "Cancel cannot reopen a known rejected remote namespace")
    #expect(downloads.removeAccountDataCount == 0)
    #expect(credentials.providerInstanceID == "server-a")
    #expect(credentials.serverIdentity == "navidrome")
    #expect(downloads.offlineLibraryStorage.downloadBytes == 123)
}

@Test @MainActor
func learnedLegacyServerIdentityRequiresConsentAndSavedMetadataCannotReplaceIt() throws {
    for (learned, replacement) in [("navidrome", "dulcet"), ("dulcet-instance-a", "dulcet-instance-b")] {
        let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice", password: "fixture", allowLocalHTTP: false)
        let credentials = SavedServerMemoryCredentials()
        try credentials.save(request, providerInstanceID: "legacy", serverIdentity: "")
        let connector = ControlledAccountConnector()
        var accepted: [String] = []
        let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
            acceptServerIdentity: { _, identity in accepted.append(identity); return true },
            readServerIdentity: { _ in learned }, countAccountDownloads: { _ in 3 })
        let store = DulcetPresentationStore(source: source)
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL,
            canonicalUsername: "alice", serverIdentity: replacement)))
        #expect(store.pendingDownloadRemovalCount == 3)
        #expect(accepted.isEmpty, "An empty legacy Keychain identity cannot overwrite learned lineage")
        store.cancelServerReplacement()
        #expect(credentials.providerInstanceID == "legacy")
        #expect(credentials.serverIdentity.isEmpty)
        #expect(accepted.isEmpty)
    }
}

/// Two saved accounts on a device set up from a backup; the active one's Keychain entry is `failure`.
@MainActor
private func restoredDevice(_ failure: DulcetCredentialStoreError) throws
    -> (SavedServerMemoryCredentials, ControlledAccountConnector, DulcetPresentationStore) {
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(DulcetAccountConnectRequest(serverURL: "https://other.example.invalid", username: "alice",
        password: "other", allowLocalHTTP: false), providerInstanceID: "other", serverIdentity: "other-server")
    try credentials.save(DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice",
        password: "before", allowLocalHTTP: false), providerInstanceID: "restored", serverIdentity: "server")
    credentials.failures["restored"] = failure
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        providerInstanceIDFactory: { "new" }, readServerIdentity: { $0 == "restored" ? "server" : "other-server" },
        readSavedPrincipal: { ($0 == "restored" ? "https://music.example.invalid" : "https://other.example.invalid", "alice") },
        countAccountDownloads: { _ in 3 })
    return (credentials, connector, DulcetPresentationStore(source: source))
}

@Test @MainActor
func aMissingKeychainEntryNeedsOnlyThePasswordAndKeepsTheAccount() throws {
    for username in ["alice", "bob"] {
        let (credentials, connector, store) = try restoredDevice(.credentialMissing)
        #expect(store.accountServerURL == "https://music.example.invalid")
        #expect(store.accountUsername == "alice")
        #expect(store.accountPassword.isEmpty)
        #expect(Set(store.savedServers.map(\.id)) == ["restored", "other"])
        store.accountUsername = username
        store.accountPassword = "after"
        store.submitAccountConnection()
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: "https://music.example.invalid",
            canonicalUsername: username, serverIdentity: "server")))
        #expect(try credentials.load(providerInstanceID: "other").password == "other")
        if username == "alice" {
            #expect(store.pendingDownloadRemovalCount == nil)
            #expect(credentials.providerInstanceID == "restored")
            #expect(try credentials.load(providerInstanceID: "restored").password == "after")
            #expect(store.snapshot.accountConnection.isConnected)
        } else {
            #expect(store.pendingDownloadRemovalCount == 3, "Another person's sign-in asks first, as with a readable entry")
        }
    }
}

@Test @MainActor
func aKeychainThatCannotAnswerIsNotTakenForAMissingEntry() throws {
    for failure in [DulcetCredentialStoreError.unexpectedStatus(errSecInteractionNotAllowed), .malformedRecord] {
        let (credentials, connector, store) = try restoredDevice(failure)
        store.accountServerURL = "https://music.example.invalid"
        store.accountUsername = "alice"
        store.accountPassword = "after"
        store.submitAccountConnection()
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: "https://music.example.invalid",
            canonicalUsername: "alice", serverIdentity: "server")))
        #expect(!store.snapshot.accountConnection.isConnected)
        #expect(store.pendingDownloadRemovalCount == nil)
        #expect(credentials.failures["restored"] == failure, "Nothing was saved over the entry")
        credentials.failures = [:]
        #expect(try credentials.load(providerInstanceID: "restored").password == "before")
        #expect(Set(credentials.savedProviderInstanceIDs) == ["restored", "other"])
    }
}

@Test @MainActor
func aLockedKeychainWaitsWithoutErrorAndRestoresOnceWhenUnlocked() throws {
    final class Cancel: DulcetLibraryReaderCancellable { func cancel() {} }
    final class StubReader: DulcetLibraryReading {
        func subscribeWindow(_ query: DulcetLibraryQuery, onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void)
            -> any DulcetLibraryWindowSubscribing { fatalError("unused") }
        func subscribeSearch(onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void)
            -> any DulcetLibrarySearchSubscribing { fatalError("unused") }
        func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool { false }
        func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool { false }
        func subscribeFavouriteOutcomes(_ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void)
            -> any DulcetLibraryReaderCancellable { Cancel() }
        func pendingChangeCount(completion: @escaping @MainActor (DulcetPendingChanges) -> Void)
            -> any DulcetLibraryReaderCancellable { Cancel() }
        func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable { Cancel() }
        func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable { Cancel() }
        func setOnline(_ reachable: Bool) {}
        func setForeground(_ foreground: Bool) {}
        func setNetworkConstrained(_ constrained: Bool) {}
        func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable { Cancel() }
        func close(completion: @escaping @MainActor () -> Void) { Task { @MainActor in completion() } }
    }
    @MainActor final class StubFactory: DulcetLibraryReaderMaking {
        var openedAccounts: [DulcetLibraryReaderAccount] = []
        func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading {
            openedAccounts.append(account)
            return StubReader()
        }
    }

    let credentials = SavedServerMemoryCredentials()
    try credentials.save(
        DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid",
            username: "alice",
            password: "secret",
            allowLocalHTTP: false
        ),
        providerInstanceID: "locked",
        serverIdentity: "server-id"
    )
    credentials.failures["locked"] = .interactionNotAllowed
    let connector = ControlledAccountConnector()
    let downloads = ControlledDownloadController()
    let playback = ControlledPlaybackController()
    var offlineConfigureCount = 0
    playback.onOfflineConfigure = { offlineConfigureCount += 1 }
    let factory = StubFactory()
    let session = DulcetLibrarySession(factory: factory, foreground: false)
    var seededIdentities: [String] = []
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials,
        playbackController: playback,
        downloadController: downloads,
        librarySession: session,
        seedServerIdentity: { _, identity in seededIdentities.append(identity); return true }
    )
    let store = DulcetPresentationStore(source: source)

    var settingsReads = 0
    source.onProtectedDataAvailable = {
        #expect(downloads.configuredAccount == nil)
        #expect(factory.openedAccounts.isEmpty)
        settingsReads += 1
    }
    // Before first unlock: no lost-password or persistence error, nothing configured yet.
    #expect(store.snapshot.state == .accountConnectIdle)
    #expect(store.snapshot.accountConnection == .idle)
    #expect(downloads.configuredAccount == nil)
    #expect(playback.offlineConfiguredProviderInstanceID == nil)
    #expect(factory.openedAccounts.isEmpty)

    // Coming to the front while still locked keeps waiting without showing an error.
    session.setForeground(true)
    #expect(store.snapshot.state == .accountConnectIdle)
    #expect(store.snapshot.accountConnection == .idle)

    #expect(settingsReads == 0)
    // Once Keychain answers and the app comes to the front, everything restores once.
    credentials.failures = [:]
    session.setForeground(false)
    session.setForeground(true)
    #expect(store.snapshot.state == .libraryBrowse)
    #expect(factory.openedAccounts.count == 1)
    #expect(factory.openedAccounts.first?.providerInstanceID == "locked")
    #expect(downloads.configuredAccount?.providerInstanceID == "locked")
    #expect(playback.offlineConfiguredProviderInstanceID == "locked")
    #expect(offlineConfigureCount == 1)
    #expect(seededIdentities == ["server-id"])
    #expect(connector.requests.count == 1)

    // A later foreground transition does not restore a second time.
    session.setForeground(false)
    session.setForeground(true)
    #expect(factory.openedAccounts.count == 1)
    #expect(offlineConfigureCount == 1)
    #expect(settingsReads == 1)
}

@Test @MainActor
func destructiveSignInAndReplacementOfferPendingChangesAndCheckDatabaseWithoutReader() async throws {
    final class Cancel: DulcetLibraryReaderCancellable { func cancel() {} }
    final class PendingReader: DulcetLibraryReading {
        var pending: Int64 = 2
        var submits = 0
        func subscribeWindow(_ query: DulcetLibraryQuery, onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void)
            -> any DulcetLibraryWindowSubscribing { fatalError("unused") }
        func subscribeSearch(onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void)
            -> any DulcetLibrarySearchSubscribing { fatalError("unused") }
        func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool { false }
        func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool { false }
        func subscribeFavouriteOutcomes(_ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void)
            -> any DulcetLibraryReaderCancellable { Cancel() }
        func pendingChangeCount(completion: @escaping @MainActor (DulcetPendingChanges) -> Void)
            -> any DulcetLibraryReaderCancellable {
            completion(.init(count: pending))
            return Cancel()
        }
        func submitPendingChanges(completion: @escaping @MainActor (DulcetReaderConnection) -> Void)
            -> any DulcetLibraryReaderCancellable {
            submits += 1
            pending = 0
            completion(.init(epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
            return Cancel()
        }
        func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void)
            -> any DulcetLibraryReaderCancellable {
            completion(.init(epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
            return Cancel()
        }
        func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void)
            -> any DulcetLibraryReaderCancellable {
            completion(.init(epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
            return Cancel()
        }
        func setOnline(_ reachable: Bool) {}
        func setForeground(_ foreground: Bool) {}
        func setNetworkConstrained(_ constrained: Bool) {}
        func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable { Cancel() }
        func close(completion: @escaping @MainActor () -> Void) { completion() }
    }
    @MainActor final class PendingFactory: DulcetLibraryReaderMaking {
        let reader = PendingReader()
        func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { reader }
    }

    // 1. Another user signing in while the retiring account is online offers sending changes first.
    let alice = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice", password: "pw", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(alice, providerInstanceID: "alice-id", serverIdentity: "server-1")
    let connector = ControlledAccountConnector()
    let factory = PendingFactory()
    let session = DulcetLibrarySession(factory: factory)
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials,
        librarySession: session,
        readServerIdentity: { _ in "server-1" },
        countAccountDownloads: { _ in 0 },
        removeSavedAccountData: { _, _ in true }
    )
    let store = DulcetPresentationStore(source: source)
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: alice.serverURL,
        canonicalUsername: "alice", serverIdentity: "server-1")))
    #expect(session.isOnline)

    store.accountUsername = "bob"
    store.accountPassword = "pw2"
    store.submitAccountConnection()
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: alice.serverURL,
        canonicalUsername: "bob", serverIdentity: "server-1")))
    #expect(store.pendingDownloadRemovalCount == 0)
    #expect(store.pendingReplacementChanges?.pendingCount == 2)
    #expect(store.pendingReplacementChanges?.phase == .asking(online: true))

    store.sendChangesThenConfirmReplacement()
    #expect(factory.reader.submits == 1)
    #expect(store.pendingReplacementChanges == nil)
    await Task.yield()
    await Task.yield()
    #expect(store.snapshot.accountConnection.isConnected)

    // 2. Server replacement with no open reader counts from the database and does not offer sending.
    let offlineCreds = SavedServerMemoryCredentials()
    try offlineCreds.save(alice, providerInstanceID: "old-id", serverIdentity: "server-old")
    let offlineConnector = ControlledAccountConnector()
    let offlineSource = DulcetAccountDataSource(
        connector: offlineConnector,
        credentialStore: offlineCreds,
        readServerIdentity: { _ in "server-old" },
        countAccountDownloads: { _ in 1 },
        countAccountPendingChanges: { $0 == "old-id" ? 3 : 0 },
        removeSavedAccountData: { _, _ in true }
    )
    let offlineStore = DulcetPresentationStore(source: offlineSource)
    offlineStore.removeAccount()
    #expect(offlineStore.signOutOffer?.pendingCount == 3)
    #expect(offlineStore.signOutOffer?.phase == .asking(online: false))
    offlineStore.dismissSignOutOffer()

    offlineConnector.complete(.connected(.init(serverName: "Music", normalizedServerURL: alice.serverURL,
        canonicalUsername: "alice", serverIdentity: "server-new")))
    #expect(offlineStore.pendingDownloadRemovalCount == 1)
    #expect(offlineStore.pendingReplacementChanges?.pendingCount == 3)
    #expect(offlineStore.pendingReplacementChanges?.phase == .asking(online: false))
}

@Test @MainActor
func confirmingReplacementReasksWhenPendingChangesGrowWhilePromptIsOpen() async throws {
    let alice = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice", password: "pw", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(alice, providerInstanceID: "old-id", serverIdentity: "server-old")
    let connector = ControlledAccountConnector()
    var pendingCount: Int64 = 0
    var removedIDs: [String] = []
    let source = DulcetAccountDataSource(
        connector: connector,
        credentialStore: credentials,
        readServerIdentity: { _ in "server-old" },
        countAccountDownloads: { _ in 2 },
        countAccountPendingChanges: { $0 == "old-id" ? pendingCount : 0 },
        removeSavedAccountData: { id, _ in removedIDs.append(id); return true }
    )
    let store = DulcetPresentationStore(source: source)
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: alice.serverURL,
        canonicalUsername: "alice", serverIdentity: "server-new")))
    #expect(store.pendingDownloadRemovalCount == 2)
    #expect(store.pendingReplacementChanges == nil)

    // Music keeps playing and records a new play while the alert is open.
    pendingCount = 1
    store.confirmServerReplacement()
    #expect(removedIDs.isEmpty, "must not delete the new unsent play without asking again")
    #expect(store.pendingDownloadRemovalCount == 2)
    #expect(store.pendingReplacementChanges?.pendingCount == 1)
    #expect(store.pendingReplacementChanges?.phase == .asking(online: false))

    // Confirming again with no further growth proceeds.
    store.confirmServerReplacement()
    await Task.yield()
    await Task.yield()
    #expect(removedIDs == ["old-id"])
    #expect(store.pendingDownloadRemovalCount == nil)
    #expect(store.pendingReplacementChanges == nil)
    #expect(store.snapshot.accountConnection.isConnected)
}

@Test @MainActor
func onlyAnotherLibraryAsksBeforeReplacingASavedServer() throws {
    final class Check: DulcetAccountConnectOperation { func cancel() {} }
    let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice", password: "fixture", allowLocalHTTP: false)
    let failure = DulcetAccountErrorPresenter.presentation(for: .init(kind: .transportTimeout, serverName: "Music",
        targetHost: nil, invalidServerURLIsInternationalized: false))
    let outcomes: [DulcetLibraryCheckOutcome] = [.sameLibrary, .otherLibrary, .failed(failure)]
    for (index, outcome) in outcomes.enumerated() {
        let credentials = SavedServerMemoryCredentials()
        try credentials.save(request, providerInstanceID: "saved", serverIdentity: "before")
        let connector = ControlledAccountConnector()
        var accepted = "before"
        var answered: [String] = []
        var finish: (@MainActor (DulcetLibraryCheckOutcome) -> Void)?
        let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
            acceptServerIdentity: { _, identity in accepted = identity; return true },
            readServerIdentity: { _ in accepted }, checkLibrary: { _, _, _, _, completion in finish = completion; return Check() },
            libraryQuestionAnswered: { answered.append($0) }, countAccountDownloads: { _ in 3 })
        let store = DulcetPresentationStore(source: source)
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL,
            canonicalUsername: "alice", serverIdentity: "restored")))
        #expect(store.pendingDownloadRemovalCount == nil, "Nothing is asked while the songs are compared")
        if index == 0 { accepted = "restored" } // the core accepts it in the same transaction
        let answer = try #require(finish)
        answer(outcome)
        #expect(store.pendingDownloadRemovalCount == (index == 1 ? 3 : nil))
        #expect(credentials.providerInstanceID == "saved")
        #expect(credentials.serverIdentity == (index == 0 ? "restored" : "before"))
        #expect(accepted == (index == 0 ? "restored" : "before"))
        store.cancelServerReplacement()
        #expect(answered == (index == 1 ? ["saved"] : []))
    }
}

@Test
func rejectedConnectionAddSurvivesRuntimeSelectionRefreshWithoutFreezingRoutes() {
    let owner = DulcetConnectionOwnership(accountID: "saved-account", anchorURL: "http://bootstrap.example.invalid",
                                         username: "listener", serverIdentity: "instance-a")
    let oldHome = DulcetConnectionRow(id: "home", address: "https://home.example.invalid", label: nil,
                                     verifiedAtEnrollment: true, removed: false, selected: true)
    // Deliver the rejected explicit Add result, then the runtime observer's newer selection.
    var displayed = DulcetConnectionsState(ownership: owner, routes: [oldHome], enrolled: true,
                                          canUpgrade: true, error: "Different server refused")
    let checkedAt = Date(timeIntervalSince1970: 123)
    let failedHome = DulcetConnectionRow(id: "home", address: oldHome.address, label: nil,
                                        verifiedAtEnrollment: true, removed: false, selected: false,
                                        checkResult: "Unavailable", checkedAt: checkedAt)
    let liveTunnel = DulcetConnectionRow(id: "tunnel", address: "https://tunnel.example.invalid", label: nil,
                                        verifiedAtEnrollment: false, removed: false, selected: true,
                                        checkResult: "Ready", checkedAt: checkedAt)
    let refreshed = DulcetConnectionsState(ownership: owner, routes: [failedHome, liveTunnel], enrolled: true,
                                          canUpgrade: false)
    let selectionChanged = { displayed = displayed.mergingRuntimeRefresh(refreshed) }
    selectionChanged()
    #expect(displayed.error == "Different server refused")
    #expect(displayed.enrolled && !displayed.canUpgrade)
    #expect(displayed.routes.map(\.id) == ["home", "tunnel"])
    #expect(displayed.routes.first?.checkResult == "Unavailable")
    #expect(displayed.routes.last?.checkedAt == checkedAt)
    #expect(displayed.routes.last?.selected == true)
    #expect(displayed.verificationAddress == liveTunnel.address)
}

@Test
func connectionRuntimeRefreshDoesNotCarryRejectedAddAcrossSavedOwners() {
    let first = DulcetConnectionOwnership(accountID: "first", anchorURL: "https://first.example.invalid",
                                         username: "listener", serverIdentity: "instance-a")
    let second = DulcetConnectionOwnership(accountID: "second", anchorURL: "https://second.example.invalid",
                                          username: "listener", serverIdentity: "instance-b")
    let rejected = DulcetConnectionsState(ownership: first, routes: [], enrolled: true, canUpgrade: false,
                                         error: "Different server refused")
    let next = DulcetConnectionsState(ownership: second, routes: [], enrolled: false, canUpgrade: false)
    let displayed = rejected.mergingRuntimeRefresh(next)
    #expect(displayed.ownership == second)
    #expect(displayed.error == nil)
    #expect(!displayed.enrolled)
}

@Test
func newExplicitConnectionIntentClearsPriorErrorAndKeepsSavedRoutes() {
    let owner = DulcetConnectionOwnership(accountID: "saved-account", anchorURL: "http://bootstrap.example.invalid",
                                         username: "listener", serverIdentity: "instance-a")
    let route = DulcetConnectionRow(id: "home", address: "https://home.example.invalid", label: nil,
                                   verifiedAtEnrollment: true, removed: false, selected: true, checkResult: "Ready")
    let rejected = DulcetConnectionsState(ownership: owner, routes: [route], enrolled: true, canUpgrade: true,
                                         error: "Different server refused")
    let retrying = rejected.clearingOperationError()
    #expect(retrying.error == nil)
    #expect(retrying.ownership == owner)
    #expect(retrying.enrolled && retrying.canUpgrade)
    #expect(retrying.routes.map(\.id) == ["home"])
    #expect(retrying.routes.first?.selected == true)
    #expect(retrying.routes.first?.checkResult == "Ready")
}

@Test func accountAddressNamesTheActualHostPortAndBasePathWithoutCredentials() {
    #expect(DulcetServerAddressDisplay.text("https://user:canary@music.example.invalid:443/music/?u=canary&t=canary#token") == "music.example.invalid/music")
    #expect(DulcetServerAddressDisplay.text("http://127.0.0.1:49309") == "127.0.0.1:49309")
    #expect(DulcetServerAddressDisplay.text("http://[::1]:4533/") == "[::1]:4533")
    #expect(DulcetServerAddressDisplay.text("malformed user:canary@music.invalid?token=canary#secret") == "music.invalid")
}

/// A connected server is named as its product spells itself, never the ping's lowercase
/// identifier, and by its host when it names no product.
@Test
func aConnectedServerGoesByItsProductsOwnName() {
    #expect(DulcetServerDisplayName.name(serverType: "navidrome", serverURL: "http://127.0.0.1:4533") == "Navidrome")
    #expect(DulcetServerDisplayName.name(serverType: "dulcet", serverURL: "https://m.example.invalid") == "Dulcet Server")
    #expect(DulcetServerDisplayName.name(serverType: "gonic", serverURL: "https://m.example.invalid") == "gonic")
    #expect(DulcetServerDisplayName.name(serverType: "mystery", serverURL: "https://m.example.invalid") == "Mystery")
    #expect(DulcetServerDisplayName.name(serverType: "MyServer", serverURL: "https://m.example.invalid") == "MyServer")
    #expect(DulcetServerDisplayName.name(serverType: " ", serverURL: "https://music.example.invalid:8443/base")
        == "music.example.invalid")
}

/// The connected server's row in Servers goes by the product name its card shows, with who and
/// where under it; a server not connected now goes by its address, since only the connected
/// server's product is known.
@Test
@MainActor
func savedServerRowsNameTheConnectedServerAsItsCardDoes() {
    let active = DulcetSavedServer(id: "a", serverURL: "http://127.0.0.1:4533", username: "ana", isActive: true)
    let other = DulcetSavedServer(id: "b", serverURL: "https://music.example.invalid", username: "ben", isActive: false)
    #expect(DulcetSavedServerRowText(active, connectedName: "Navidrome")
        == DulcetSavedServerRowText(title: "Navidrome", subtitle: "ana · 127.0.0.1:4533"))
    #expect(DulcetSavedServerRowText(other, connectedName: "Navidrome")
        == DulcetSavedServerRowText(title: "music.example.invalid", subtitle: "ben"))
    // Not connected, or a server whose name is only its host: the address, never twice.
    #expect(DulcetSavedServerRowText(active, connectedName: nil).title == "127.0.0.1:4533")
    #expect(DulcetSavedServerRowText(active, connectedName: "127.0.0.1:4533")
        == DulcetSavedServerRowText(title: "127.0.0.1:4533", subtitle: "ana"))
}

/// At accessibility sizes who and where get lines of their own, and the address breaks only
/// between its parts: round 11's XXXL row wrapped as "dulcet- / admin · / 127.0.0.1:49 / 322".
@Test
@MainActor
func aSavedServersWhoAndWhereSplitIntoLinesThatBreakBetweenAddressParts() {
    let active = DulcetSavedServer(id: "a", serverURL: "http://127.0.0.1:49322", username: "dulcet-admin", isActive: true)
    let text = DulcetSavedServerRowText(active, connectedName: "Navidrome")
    #expect(text.subtitleLines == ["dulcet-admin", "127.0.0.1:49322"])
    #expect(DulcetSavedServerRowText(title: "x", subtitle: "ben").subtitleLines == ["ben"])
    let breakable = DulcetServerAddressDisplay.breakable("127.0.0.1:49322")
    #expect(breakable == "127.\u{200B}0.\u{200B}0.\u{200B}1:\u{200B}49322")
    #expect(breakable.replacingOccurrences(of: "\u{200B}", with: "") == "127.0.0.1:49322")
}

/// Apple TV lists saved servers with a selection mark only while a session is live: a saved
/// account that has not reconnected, a failure or no account at all marks none. The name the
/// page knows still heads the row.
@Test
@MainActor
func savedServerRowsMarkTheServerInUseOnlyWhileConnected() {
    let active = DulcetSavedServer(id: "a", serverURL: "http://127.0.0.1:4533", username: "ana", isActive: true)
    let other = DulcetSavedServer(id: "b", serverURL: "https://music.example.invalid", username: "ben", isActive: false)
    let connected = DulcetAccountConnectionStatus.connected(DulcetConnectedAccountSummary(
        serverName: "Navidrome", normalizedServerURL: "http://127.0.0.1:4533"
    ))
    #expect(DulcetSavedServerRow(active, connection: connected)
        == DulcetSavedServerRow(text: .init(title: "Navidrome", subtitle: "ana · 127.0.0.1:4533"), isSelected: true))
    #expect(DulcetSavedServerRow(other, connection: connected).isSelected == false)
    let signedOut: [DulcetAccountConnectionStatus] = [
        .saved(serverName: "Navidrome"), .saved(serverName: "127.0.0.1:4533"), .idle, .connecting,
        .failed(DulcetAccountFailurePresentation(kind: .transportUnreachable, serverName: "Navidrome", title: "t", message: "m", recovery: "r")),
    ]
    for status in signedOut {
        #expect(DulcetSavedServerRow(active, connection: status).isSelected == false, "\(status)")
        #expect(DulcetSavedServerRow(other, connection: status).isSelected == false, "\(status)")
    }
    // A saved account whose name is known goes by it; one known only by its host, by the address.
    #expect(DulcetSavedServerRow(active, connection: .saved(serverName: "Navidrome")).text.title == "Navidrome")
    #expect(DulcetSavedServerRow(active, connection: .saved(serverName: "127.0.0.1:4533")).text
        == DulcetSavedServerRowText(title: "127.0.0.1:4533", subtitle: "ana"))
    #expect(DulcetSavedServerRow(active, connection: .idle).text.title == "127.0.0.1:4533")
}

/// Upgrade or Add on Connections is usable only with an HTTPS address typed and no enrollment
/// running: an empty field disables it.
@Test
func connectionsEnrollmentNeedsAnHTTPSAddressAndNoRunningEnrollment() {
    #expect(!DulcetConnectionsEnrollmentInput.canSubmit(address: "", enrolling: false))
    #expect(!DulcetConnectionsEnrollmentInput.canSubmit(address: "http://music.example.invalid", enrolling: false))
    #expect(!DulcetConnectionsEnrollmentInput.canSubmit(address: "music.example.invalid", enrolling: false))
    #expect(DulcetConnectionsEnrollmentInput.canSubmit(address: "https://music.example.invalid", enrolling: false))
    #expect(DulcetConnectionsEnrollmentInput.canSubmit(address: "HTTPS://music.example.invalid", enrolling: false))
    #expect(!DulcetConnectionsEnrollmentInput.canSubmit(address: "https://music.example.invalid", enrolling: true))
}

/// A wrong password returns focus to Password and a bad address to Server Address, the fields
/// the person must change; any other failure focuses its retry. A TV has its retry above the fields
/// and brings only a refused password up to it.
@Test
func aFailedConnectionFocusesTheFieldItNames() {
    #expect(DulcetAccountConnectionFocus.after(.invalidCredentials, fieldsShown: true) == .password)
    #expect(DulcetAccountConnectionFocus.after(.invalidServerURL, fieldsShown: true) == .serverAddress)
    #expect(DulcetAccountConnectionFocus.after(.transportUnreachable, fieldsShown: true) == .tryAgain)
    #expect(DulcetAccountConnectionFocus.after(.invalidCredentials, fieldsShown: false) == .password)
    #expect(DulcetAccountConnectionFocus.after(.invalidServerURL, fieldsShown: false) == .tryAgain)
}

@Test @MainActor
func accountDatabaseReadFailureDoesNotBlameAReadableKeychain() throws {
    let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice",
        password: "fixture", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(request, providerInstanceID: "saved-server", serverIdentity: "same-server")
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        readServerIdentity: { _ in nil })
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL,
        serverIdentity: "same-server")))
    guard case let .failed(failure) = source.currentSnapshot.accountConnection else {
        Issue.record("The database read failure must prevent a connected state")
        return
    }
    #expect(failure.kind == .localPersistenceFailed)
    #expect(failure.title == "The Local Library Could Not Be Updated")
    #expect(!failure.message.contains("Keychain"))
    #expect(!failure.recovery.contains("Keychain"))
    #expect(try credentials.load() == request)
    #expect(credentials.providerInstanceID == "saved-server")
}

@Test @MainActor
func accountDatabaseWriteFailureDoesNotClaimSuccessfullySavedCredentialsWereLost() throws {
    let request = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "alice",
        password: "fixture", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    let connector = ControlledAccountConnector()
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        acceptServerIdentity: { _, _ in false })
    source.send(.submitAccountConnection(request))
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL,
        serverIdentity: "same-server")))
    guard case let .failed(failure) = source.currentSnapshot.accountConnection else {
        Issue.record("The database write failure must prevent a connected state")
        return
    }
    #expect(failure.kind == .localPersistenceFailed)
    #expect(failure.title == "The Local Library Could Not Be Updated")
    #expect(!failure.message.contains("Keychain"))
    #expect(!failure.recovery.contains("Keychain"))
    #expect(try credentials.load() == request)
    #expect(credentials.savedProviderInstanceIDs.count == 1)
}

#if os(macOS)
/// The Mac Account pane fits the screen it opens on: a 1024x768 screen with the menu bar and a
/// Dock (about 668 visible points) leaves the whole window above the Dock, a large display stops
/// at the ceiling, and a tiny one keeps a few rows.
@Test
func macAccountPaneHeightFitsTheVisibleScreen() {
    #expect(DulcetSettingsView.accountPaneHeight(visibleHeight: 668) == 460)
    #expect(DulcetSettingsView.accountPaneHeight(visibleHeight: 668) + 88 + 91 < 705)
    #expect(DulcetSettingsView.accountPaneHeight(visibleHeight: 1415) == 720)
    #expect(DulcetSettingsView.accountPaneHeight(visibleHeight: 400) == 360)
}
#endif
