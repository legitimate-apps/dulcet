import Foundation

@MainActor
public struct DulcetDeterministicFixture {
    public init() {}

    public func snapshot(for state: DulcetPresentationState) -> DulcetSnapshot {
        snapshot(for: state, selectedDestination: nil)
    }

    fileprivate func snapshot(
        for state: DulcetPresentationState,
        selectedDestination: DulcetSidebarDestination?
    ) -> DulcetSnapshot {
        let library = Self.library
        let looseTracks = [Self.trackWithoutAlbum]
        let base = BaseSnapshot(
            state: state,
            destination: selectedDestination ?? destination(for: state),
            accountConnected: state != .emptyLibraryNoAccount
                && state != .accountSavedDisconnected,
            connectivity: connectivity(for: state),
            albums: state == .emptyLibraryNoAccount || state == .accountSavedDisconnected
                ? []
                : library,
            looseTracks: state == .emptyLibraryNoAccount || state == .accountSavedDisconnected
                ? []
                : looseTracks,
            recentlyAddedTracks: state == .emptyLibraryNoAccount
                || state == .accountSavedDisconnected
                ? []
                : Self.recentlyAddedTracks(in: library, looseTracks: looseTracks)
        )

        switch state {
        case .accountConnectIdle, .accountConnectEmpty, .accountConnecting, .accountConnected,
             .accountRemoving, .accountRemovalError,
             .accountErrorInput, .accountErrorTransport, .accountErrorSecurity,
             .accountErrorProtocol, .accountErrorServer, .accountErrorAuthentication,
             .accountErrorCapability, .accountErrorPersistence:
            return accountSnapshot(for: state)
        case .accountSavedDisconnected:
            return savedAccountSnapshot()
        case .emptyLibraryNoAccount, .libraryBrowse:
            return base.snapshot()
        case .emptyLibraryConnected, .libraryLoading, .libraryError:
            return base.snapshot()
        case .albumDetailMultiDisc:
            return base.snapshot(selectedAlbum: Self.doubleLines)
        case .artistDetail:
            return base.snapshot(selectedArtist: Self.fixtureArtist)
        case .nowPlaying:
            return base.snapshot(nowPlaying: Self.nowPlaying)
        case .nowPlayingPreparing, .nowPlayingFailed, .nowPlayingUnavailable:
            return base.snapshot()
        case .searchIdle:
            return base.snapshot()
        case .searchLoading:
            return base.snapshot(searchQuery: "atlas")
        case .searchResults:
            return base.snapshot(
                searchQuery: "atlas",
                searchResults: Self.searchResults,
                searchHasMoreKinds: [.track, .album]
            )
        case .searchEmpty:
            return base.snapshot(searchQuery: "zzzz")
        case .searchError:
            return base.snapshot(
                searchQuery: "atlas",
                searchFailure: DulcetSearchFailure(kind: .unreachable)
            )
        case .tlsUntrusted:
            return base.snapshot()
        case .tlsUntrustedPopulatedForm:
            return base.snapshot(accountForm: Self.populatedAccountForm)
        case .offlineMetadataOnly:
            let offlineAlbums = library.map { album in
                DulcetAlbum(
                    id: album.id,
                    title: album.title,
                    credits: album.credits,
                    year: album.year,
                    duration: album.duration,
                    mediaSourceID: album.mediaSourceID,
                    artwork: album.artwork,
                    tracks: album.tracks.map { $0.withAvailability(.metadataOnly) }
                )
            }
            return BaseSnapshot(
                state: state,
                destination: .library,
                accountConnected: true,
                connectivity: .offline(lastSyncedDescription: "Today at 14:28 UTC"),
                albums: offlineAlbums,
                looseTracks: looseTracks.map { $0.withAvailability(.metadataOnly) },
                recentlyAddedTracks: Self.recentlyAddedTracks(
                    in: offlineAlbums,
                    looseTracks: looseTracks.map { $0.withAvailability(.metadataOnly) }
                )
            ).snapshot()
        }
    }

    private func destination(for state: DulcetPresentationState) -> DulcetSidebarDestination {
        switch state {
        case .accountSavedDisconnected, .emptyLibraryNoAccount, .emptyLibraryConnected,
             .libraryLoading, .libraryError,
             .libraryBrowse, .albumDetailMultiDisc, .artistDetail, .offlineMetadataOnly:
            .library
        case .nowPlaying, .nowPlayingPreparing, .nowPlayingFailed, .nowPlayingUnavailable:
            .nowPlaying
        case .searchIdle, .searchLoading, .searchResults, .searchEmpty, .searchError:
            .search
        case .accountConnectIdle, .accountConnectEmpty, .accountConnecting, .accountConnected,
             .accountRemoving, .accountRemovalError,
             .accountErrorInput, .accountErrorTransport, .accountErrorSecurity,
             .accountErrorProtocol, .accountErrorServer, .accountErrorAuthentication,
             .accountErrorCapability, .accountErrorPersistence, .tlsUntrusted,
             .tlsUntrustedPopulatedForm:
            .settings
        }
    }

    private func connectivity(for state: DulcetPresentationState) -> DulcetConnectivity {
        switch state {
        case .accountConnected, .accountRemoving, .accountRemovalError:
            .online(serverName: "Listening Room")
        case .accountSavedDisconnected:
            .disconnected(serverName: "music.example.invalid")
        case .accountErrorInput, .accountErrorTransport, .accountErrorSecurity,
             .accountErrorProtocol, .accountErrorServer, .accountErrorAuthentication,
             .accountErrorCapability, .accountErrorPersistence:
            .connectionFailed(.account(Self.accountFailure(for: state)))
        case .accountConnectIdle, .accountConnectEmpty, .accountConnecting:
            .unavailable
        case .emptyLibraryNoAccount:
            .unavailable
        case .tlsUntrusted, .tlsUntrustedPopulatedForm:
            .connectionFailed(.tlsUntrusted(Self.tlsFailure))
        case .offlineMetadataOnly:
            .offline(lastSyncedDescription: "Today at 14:28 UTC")
        default:
            .online(serverName: "Listening Room")
        }
    }

    private func accountSnapshot(for state: DulcetPresentationState) -> DulcetSnapshot {
        let form = state == .accountConnectEmpty ? .empty : Self.populatedAccountForm
        let status: DulcetAccountConnectionStatus = switch state {
        case .accountConnectIdle, .accountConnectEmpty:
            .idle
        case .accountConnecting:
            .connecting
        case .accountConnected, .accountRemoving, .accountRemovalError:
            .connected(DulcetConnectedAccountSummary(
                serverName: "Listening Room",
                normalizedServerURL: "https://music.example.invalid"
            ))
        case .accountSavedDisconnected:
            .saved(serverName: "music.example.invalid")
        case .accountErrorInput, .accountErrorTransport, .accountErrorSecurity,
             .accountErrorProtocol, .accountErrorServer, .accountErrorAuthentication,
             .accountErrorCapability, .accountErrorPersistence:
            .failed(Self.accountFailure(for: state))
        case .emptyLibraryNoAccount, .emptyLibraryConnected, .libraryLoading, .libraryError,
             .libraryBrowse, .albumDetailMultiDisc, .artistDetail,
             .nowPlaying, .nowPlayingPreparing,
             .nowPlayingFailed, .nowPlayingUnavailable,
             .searchIdle, .searchLoading, .searchResults, .searchEmpty, .searchError,
             .tlsUntrusted, .tlsUntrustedPopulatedForm, .offlineMetadataOnly:
            .idle
        }
        let removal: DulcetAccountRemovalStatus = switch state {
        case .accountRemoving: .removing
        case .accountRemovalError: .failed
        default: .idle
        }
        return DulcetSnapshot(
            state: state,
            selectedDestination: .settings,
            accountConnected: state == .accountConnected
                || state == .accountRemoving
                || state == .accountRemovalError,
            connectivity: connectivity(for: state),
            albums: [],
            looseTracks: [],
            recentlyAddedTracks: [],
            captureDate: Self.captureDate,
            accountForm: form,
            accountConnection: status,
            accountRemoval: removal
        )
    }

    private func savedAccountSnapshot() -> DulcetSnapshot {
        let form = DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid",
            username: "listener",
            password: "fixture-password",
            allowLocalHTTP: false
        )
        return DulcetSnapshot(
            state: .accountSavedDisconnected,
            selectedDestination: .library,
            accountConnected: false,
            connectivity: .disconnected(serverName: "music.example.invalid"),
            albums: [],
            looseTracks: [],
            recentlyAddedTracks: [],
            captureDate: Self.captureDate,
            accountForm: form,
            accountConnection: .saved(serverName: "music.example.invalid")
        )
    }
}

/// Test and capture adapter that keeps scenario selection out of ``DulcetDataSource``.
@MainActor
public final class DulcetDeterministicDataSource: DulcetDataSource, DulcetLibraryNavigating, DulcetListeningSetting {
    private let fixture: DulcetDeterministicFixture
    private var snapshotHandler: (@MainActor (DulcetSnapshot) -> Void)?
    /// A queue started through this source. The fixture has no engine, so this is presentation
    /// only: it lets the shell's now-playing bar and full player be driven deterministically.
    private var playing: DulcetNowPlaying?
    /// The queue and position of a track that failed to play, while it is failed.
    private var failed: (queue: [DulcetTrack], index: Int, source: String, shuffle: Bool)?
    /// Tracks that fail the first time they are played, and play on Retry: what a server that
    /// could not open a file once looks like, deterministically.
    private var failingTrackTitles: Set<String>
    /// What starting playback does to the surface, as the production source is told it.
    private let playbackStartNavigation: DulcetPlaybackStartNavigation

    public private(set) var currentSnapshot: DulcetSnapshot
    public let downloadsEnabled = true
    /// Off by default, so the fixture's captures keep the read-only queue listing. Queue gesture proofs
    /// turn it on: the queue then carries entry identities and applies moves, removals and jumps.
    public let queueEditingEnabled: Bool
    /// Off by default, so existing captures and proofs see no AutoPlay rows. Queue gesture proofs
    /// turn it on to append deterministic AutoPlay entries after the album's tracks.
    public let autoplayEnabled: Bool
    public private(set) var listeningPreference: DulcetListeningPreference
    /// Started signed in, and stays so on every page: Settings shows the account, not the form.
    private let startsConnected: Bool

    public init(
        fixture: DulcetDeterministicFixture = DulcetDeterministicFixture(),
        initialState: DulcetPresentationState = .libraryBrowse,
        playbackStartNavigation: DulcetPlaybackStartNavigation = .platformDefault,
        failingTrackTitles: Set<String> = [],
        queueEditingEnabled: Bool = false,
        autoplayEnabled: Bool = false
    ) {
        self.queueEditingEnabled = queueEditingEnabled
        self.autoplayEnabled = autoplayEnabled
        self.listeningPreference = DulcetListeningPreference(autoplayEnabled: autoplayEnabled, crossfadeSeconds: 0)
        self.fixture = fixture
        self.playbackStartNavigation = playbackStartNavigation
        self.failingTrackTitles = failingTrackTitles
        startsConnected = initialState == .accountConnected
        currentSnapshot = fixture.snapshot(for: initialState)
    }

    public func setListeningPreference(_ preference: DulcetListeningPreference) {
        listeningPreference = preference
        if !preference.autoplayEnabled, let current = playing {
            let kept = current.queueEntries.filter { !$0.isAutoplay }
            if kept.count != current.queueEntries.count,
               let currentEntry = current.currentEntryIndex,
               current.queueEntries.indices.contains(currentEntry) {
                let currentID = current.queueEntries[currentEntry].id
                playing = current.replacing(
                    isPlaying: current.isPlaying,
                    queueEntries: kept,
                    currentEntryIndex: kept.firstIndex { $0.id == currentID }
                )
                currentSnapshot = currentSnapshot.replacingPlayback(presentation)
                snapshotHandler?(currentSnapshot)
            }
        }
    }

    public func setSnapshotHandler(
        _ handler: @escaping @MainActor (DulcetSnapshot) -> Void
    ) {
        snapshotHandler = handler
    }

    public func send(_ action: DulcetPresentationAction) {
        switch action {
        case let .selectDestination(destination):
            let state: DulcetPresentationState = switch destination {
            case .listenNow, .library, .browse, .radio: .libraryBrowse
            case .search: .searchResults
            case .nowPlaying: .nowPlaying
            case .settings:
                if case .saved = currentSnapshot.accountConnection {
                    .accountSavedDisconnected
                } else {
                    .accountConnectIdle
                }
            }
            // Listen Now shares this fixture's catalog data, not its selected tab. Publishing
            // Library here would undo the native tab selection and clear its saved album stack.
            currentSnapshot = fixture.snapshot(for: state, selectedDestination: destination)
        case let .updateSearchQuery(query):
            currentSnapshot = currentSnapshot.replacingSearchQuery(query)
        case .loadMoreSearchResults, .retrySearch, .downloadTrack, .requestDownload, .downloadNow, .removeDownloads,
             .verifyStoredDownloads, .activateSearchResult,
             .retryAlbumTracks, .reportRefusedQueueEdit, .setSleepTimer:
            // The fixture's albums always carry their tracks, so there is nothing to re-read.
            break
        case let .playLibrary(shuffle):
            let tracks = currentSnapshot.albums.flatMap(\.tracks)
            startPlaying(tracks, at: 0, source: DulcetStrings.library, shuffle: shuffle)
            followPlaybackStart()
        case let .playAlbum(id, shuffle):
            if let album = currentSnapshot.albums.first(where: { $0.id == id }) {
                startPlaying(album.tracks, at: 0, source: album.title, shuffle: shuffle)
                followPlaybackStart()
            }
        case let .activateTrack(albumID, trackID):
            if let album = currentSnapshot.albums.first(where: { $0.id == albumID }),
               let index = album.tracks.firstIndex(where: { $0.id == trackID }) {
                startPlaying(album.tracks, at: index, source: album.title, shuffle: false)
                followPlaybackStart()
            }
        case let .playbackControl(intent):
            applyPlaybackControl(intent)
        case let .editQueue(intent):
            applyQueueEdit(intent)
        case let .selectAlbum(id), let .showAlbum(id):
            if let album = currentSnapshot.albums.first(where: { $0.id == id })
                ?? DulcetDeterministicFixture.library.first(where: { $0.id == id }) {
                currentSnapshot = fixture.snapshot(for: .albumDetailMultiDisc)
                    .replacingSelectedAlbum(album)
            }
        case let .showArtist(id):
            if id == DulcetDeterministicFixture.fixtureArtist.id {
                currentSnapshot = fixture.snapshot(for: .artistDetail)
            }
        case let .editAccountForm(form):
            // Kept, and not republished: a snapshot per keystroke would write the field back
            // under the cursor.
            currentSnapshot = currentSnapshot.replacingAccountForm(form)
            return
        case let .submitAccountConnection(request):
            currentSnapshot = fixture.snapshot(for: .accountConnecting)
                .replacingAccountForm(request)
        case .cancelAccountConnection:
            currentSnapshot = fixture.snapshot(for: .accountConnectIdle)
        case .removeAccount:
            currentSnapshot = fixture.snapshot(for: .accountRemoving)
        case .dismissAccountRemovalFailure:
            currentSnapshot = fixture.snapshot(for: .accountConnected)
        case .playTracks:
            return
        }
        if playing != nil || failed != nil {
            currentSnapshot = currentSnapshot.replacingPlayback(presentation)
        }
        if startsConnected, currentSnapshot.accountConnection == .idle {
            currentSnapshot = currentSnapshot.replacingAccountForm(
                currentSnapshot.accountForm, connection: fixture.snapshot(for: .accountConnected).accountConnection
            )
        }
        snapshotHandler?(currentSnapshot)
    }

    private var presentation: DulcetPlaybackPresentation {
        if let playing { return DulcetPlaybackPresentation(status: .ready, nowPlaying: playing) }
        if let failed {
            return DulcetPlaybackPresentation(
                status: .failed,
                nowPlaying: nil,
                failure: DulcetFailedPlayback(
                    track: failed.queue[failed.index],
                    canSkip: failed.index + 1 < failed.queue.count,
                    canRetry: true
                )
            )
        }
        return .unavailable
    }

    /// Starting playback moves to Now Playing only where the production source would: the
    /// fixture follows the same setting, so a shell proof run on it measures the real behaviour
    /// rather than the fixture's.
    private func followPlaybackStart() {
        guard playbackStartNavigation == .showNowPlaying, playing != nil || failed != nil else {
            return
        }
        currentSnapshot = fixture.snapshot(for: playing == nil ? .nowPlayingFailed : .nowPlaying)
    }

    public func libraryArtistID(for credit: DulcetCredit) -> DulcetProviderItemID? {
        let artist = DulcetDeterministicFixture.fixtureArtist
        return credit.id == artist.id || credit.name == artist.name ? artist.id : nil
    }

    public func libraryAlbumID(for track: DulcetTrack) -> DulcetProviderItemID? {
        DulcetDeterministicFixture.library.first { album in
            album.tracks.contains { $0.id == track.id }
        }?.id
    }

    private func startPlaying(
        _ tracks: [DulcetTrack],
        at index: Int,
        source: String,
        shuffle: Bool,
        isPlaying: Bool = true
    ) {
        guard tracks.indices.contains(index) else { return }
        if failingTrackTitles.contains(tracks[index].title) {
            playing = nil
            failed = (tracks, index, source, shuffle)
            return
        }
        failed = nil
        // One identity per position: a track queued twice is two entries.
        var entries: [DulcetQueueEntry] = queueEditingEnabled
            ? tracks.enumerated().map { DulcetQueueEntry(id: DulcetQueueEntryID("fixture-\($0.offset)-\($0.element.id)"), track: $0.element) }
            : []
        let includeAutoplay = queueEditingEnabled && autoplayEnabled && listeningPreference.autoplayEnabled
        if includeAutoplay {
            let queuedIDs = Set(tracks.map(\.id))
            let autoplayTracks = DulcetDeterministicFixture.autoplayFixtureTracks.filter { !queuedIDs.contains($0.id) }
            entries.append(contentsOf: autoplayTracks.enumerated().map {
                DulcetQueueEntry(
                    id: DulcetQueueEntryID("fixture-autoplay-\($0.offset)-\($0.element.id)"),
                    track: $0.element,
                    isAutoplay: true
                )
            })
        }
        let queueTracks = entries.isEmpty ? tracks : entries.map(\.track)
        playing = DulcetNowPlaying(
            current: tracks[index],
            queue: queueTracks,
            currentIndex: index,
            sourceDisplayName: source,
            elapsed: .zero,
            isPlaying: isPlaying,
            outputName: DulcetPlaybackStrings.thisDevice,
            volume: 1,
            audioFormat: DulcetAudioFormat(codec: "FLAC", sampleRateKilohertz: 44.1),
            shuffleEnabled: shuffle,
            canGoNext: index + 1 < queueTracks.count,
            canGoPrevious: index > 0,
            queueEntries: entries,
            currentEntryIndex: entries.isEmpty ? nil : index,
            autoplayActive: includeAutoplay && !shuffle
        )
    }

    /// Edits use entry identities; Move and Remove keep the paused current entry stable for gesture proofs.
    private func applyQueueEdit(_ intent: DulcetQueueEditIntent) {
        guard queueEditingEnabled, let current = playing, let currentEntry = current.currentEntryIndex else { return }
        var entries = current.queueEntries
        switch intent {
        case let .move(id, toIndex):
            guard let from = entries.firstIndex(where: { $0.id == id }), entries.indices.contains(toIndex) else { return }
            let moved = entries.remove(at: from)
            entries.insert(moved, at: toIndex)
        case let .moveEntries(ids, before):
            let selected = Set(ids)
            let moved = entries.dropFirst(currentEntry + 1).filter { selected.contains($0.id) }
            let lifted = Set(moved.map(\.id))
            entries.removeAll { lifted.contains($0.id) }
            let target = entries.firstIndex { $0.id == before } ?? entries.endIndex
            entries.insert(contentsOf: moved, at: target)
        case let .removeEntries(ids):
            let removed = Set(ids).subtracting([entries[currentEntry].id])
            entries.removeAll { removed.contains($0.id) }
        case let .jump(id):
            guard let destination = entries.firstIndex(where: { $0.id == id }) else { return }
            playing = DulcetNowPlaying(
                current: entries[destination].track,
                queue: entries.map(\.track),
                currentIndex: destination,
                sourceDisplayName: current.sourceDisplayName,
                source: current.source,
                elapsed: .zero,
                isPlaying: true,
                outputName: current.outputName,
                volume: current.volume,
                audioFormat: current.audioFormat,
                seekability: current.seekability,
                repeatMode: current.repeatMode,
                shuffleEnabled: current.shuffleEnabled,
                canGoNext: destination + 1 < entries.count,
                canGoPrevious: destination > 0,
                queueEntries: entries,
                currentEntryIndex: destination,
                autoplayActive: current.autoplayActive,
                sleepTimer: current.sleepTimer
            )
            return
        default:
            return
        }
        let currentID = current.queueEntries[currentEntry].id
        playing = current.replacing(
            isPlaying: current.isPlaying,
            queueEntries: entries,
            currentEntryIndex: entries.firstIndex { $0.id == currentID }
        )
    }

    private func applyPlaybackControl(_ intent: DulcetPlaybackControlIntent) {
        if let failed {
            switch intent {
            case .retry:
                // Fails once, then plays: Retry has an effect a proof can observe.
                failingTrackTitles.remove(failed.queue[failed.index].title)
                startPlaying(failed.queue, at: failed.index, source: failed.source, shuffle: failed.shuffle)
            case .next where failed.index + 1 < failed.queue.count:
                startPlaying(
                    failed.queue,
                    at: failed.index + 1,
                    source: failed.source,
                    shuffle: failed.shuffle
                )
            default:
                break
            }
            return
        }
        guard let current = playing else { return }
        switch intent {
        case .play:
            playing = current.replacing(isPlaying: true)
        case .pause:
            playing = current.replacing(isPlaying: false)
        case .toggle:
            playing = current.replacing(isPlaying: !current.isPlaying)
        case .next where current.currentIndex + 1 < current.queue.count:
            startPlaying(
                current.queue,
                at: current.currentIndex + 1,
                source: current.sourceDisplayName ?? "",
                shuffle: current.shuffleEnabled,
                // A skip keeps the play state, as the real controller's does (spec §14.1).
                isPlaying: current.isPlaying
            )
        case .previous where current.currentIndex > 0:
            startPlaying(
                current.queue,
                at: current.currentIndex - 1,
                source: current.sourceDisplayName ?? "",
                shuffle: current.shuffleEnabled,
                // A skip keeps the play state, as the real controller's does (spec §14.1).
                isPlaying: current.isPlaying
            )
        case let .seek(position):
            playing = current.replacing(isPlaying: current.isPlaying, elapsed: min(current.duration ?? position, max(.zero, position)))
        case .next, .previous, .setShuffle, .cycleRepeat, .retry:
            break
        }
    }
}

private extension DulcetNowPlaying {
    func replacing(
        isPlaying: Bool,
        elapsed newElapsed: Duration? = nil,
        queueEntries newEntries: [DulcetQueueEntry]? = nil,
        currentEntryIndex newCurrentEntry: Int? = nil
    ) -> DulcetNowPlaying {
        let entries = newEntries ?? queueEntries
        let entryIndex = newEntries == nil ? currentEntryIndex : newCurrentEntry
        return DulcetNowPlaying(
            sessionID: sessionID,
            current: current,
            queue: newEntries.map { $0.map(\.track) } ?? queue,
            currentIndex: entryIndex ?? currentIndex,
            sourceDisplayName: sourceDisplayName,
            elapsed: newElapsed ?? elapsed,
            isPlaying: isPlaying,
            outputName: outputName,
            volume: volume,
            audioFormat: audioFormat,
            phase: isPlaying ? .progressing : .paused,
            seekability: seekability,
            progressBegan: progressBegan,
            repeatMode: repeatMode,
            shuffleEnabled: shuffleEnabled,
            canGoNext: canGoNext,
            canGoPrevious: canGoPrevious,
            queueEntries: entries,
            currentEntryIndex: entryIndex,
            autoplayActive: autoplayActive
        )
    }
}

private extension DulcetSnapshot {
    func replacingSelectedAlbum(_ album: DulcetAlbum) -> DulcetSnapshot {
        DulcetSnapshot(
            state: .albumDetailMultiDisc,
            selectedDestination: .library,
            accountConnected: accountConnected,
            connectivity: connectivity,
            albums: albums,
            musicFolders: musicFolders,
            artists: artists,
            looseTracks: looseTracks,
            recentlyAddedTracks: recentlyAddedTracks,
            selectedAlbum: album,
            selectedArtist: selectedArtist,
            captureDate: captureDate,
            accountForm: accountForm,
            accountConnection: accountConnection,
            accountRemoval: accountRemoval
        )
    }

    func replacingPlayback(_ presentation: DulcetPlaybackPresentation) -> DulcetSnapshot {
        DulcetSnapshot(
            state: state,
            selectedDestination: selectedDestination,
            accountConnected: accountConnected,
            connectivity: connectivity,
            albums: albums,
            musicFolders: musicFolders,
            artists: artists,
            looseTracks: looseTracks,
            recentlyAddedTracks: recentlyAddedTracks,
            selectedAlbum: selectedAlbum,
            selectedArtist: selectedArtist,
            nowPlaying: presentation.nowPlaying,
            playbackStatus: presentation.status,
            playbackFailure: presentation.failure,
            searchQuery: searchQuery,
            searchResults: searchResults,
            searchHasMoreKinds: searchHasMoreKinds,
            searchLoadingMoreKind: searchLoadingMoreKind,
            searchFailure: searchFailure,
            captureDate: captureDate,
            accountForm: accountForm,
            accountConnection: accountConnection,
            accountRemoval: accountRemoval
        )
    }

        func replacingSearchQuery(_ query: String) -> DulcetSnapshot {
        DulcetSnapshot(
            state: state,
            selectedDestination: selectedDestination,
            accountConnected: accountConnected,
            connectivity: connectivity,
            albums: albums,
            looseTracks: looseTracks,
            recentlyAddedTracks: recentlyAddedTracks,
            selectedAlbum: selectedAlbum,
            selectedArtist: selectedArtist,
            nowPlaying: nowPlaying,
            searchQuery: query,
            searchResults: searchResults,
            searchHasMoreKinds: searchHasMoreKinds,
            searchLoadingMoreKind: searchLoadingMoreKind,
            searchFailure: searchFailure,
            captureDate: captureDate,
            accountForm: accountForm,
            accountConnection: accountConnection,
            accountRemoval: accountRemoval
        )
    }

    func replacingAccountForm(
        _ form: DulcetAccountConnectRequest, connection: DulcetAccountConnectionStatus? = nil
    ) -> DulcetSnapshot {
        DulcetSnapshot(
            state: state,
            selectedDestination: selectedDestination,
            accountConnected: connection == nil ? accountConnected : true,
            connectivity: connectivity,
            albums: albums,
            looseTracks: looseTracks,
            recentlyAddedTracks: recentlyAddedTracks,
            selectedAlbum: selectedAlbum,
            selectedArtist: selectedArtist,
            nowPlaying: nowPlaying,
            searchQuery: searchQuery,
            searchResults: searchResults,
            searchHasMoreKinds: searchHasMoreKinds,
            searchLoadingMoreKind: searchLoadingMoreKind,
            searchFailure: searchFailure,
            captureDate: captureDate,
            accountForm: form,
            accountConnection: connection ?? accountConnection,
            accountRemoval: accountRemoval
        )
    }
}

private extension DulcetDeterministicFixture {
    struct BaseSnapshot {
        let state: DulcetPresentationState
        let destination: DulcetSidebarDestination
        let accountConnected: Bool
        let connectivity: DulcetConnectivity
        let albums: [DulcetAlbum]
        let looseTracks: [DulcetTrack]
        let recentlyAddedTracks: [DulcetTrack]

        @MainActor
        func snapshot(
            selectedAlbum: DulcetAlbum? = nil,
            selectedArtist: DulcetArtist? = nil,
            nowPlaying: DulcetNowPlaying? = nil,
            searchQuery: String = "",
            searchResults: [DulcetSearchResult] = [],
            searchHasMoreKinds: Set<DulcetSearchResultKind> = [],
            searchFailure: DulcetSearchFailure? = nil,
            accountForm: DulcetAccountConnectRequest = .empty
        ) -> DulcetSnapshot {
            DulcetSnapshot(
                state: state,
                selectedDestination: destination,
                accountConnected: accountConnected,
                connectivity: connectivity,
                albums: albums,
                looseTracks: looseTracks,
                recentlyAddedTracks: recentlyAddedTracks,
                selectedAlbum: selectedAlbum,
                selectedArtist: selectedArtist,
                nowPlaying: nowPlaying,
                searchQuery: searchQuery,
                searchResults: searchResults,
                searchHasMoreKinds: searchHasMoreKinds,
                searchFailure: searchFailure,
                captureDate: DulcetDeterministicFixture.captureDate,
                accountForm: accountForm
            )
        }
    }

    static let captureDate: Date = {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 0)!
        return calendar.date(from: DateComponents(
            timeZone: calendar.timeZone,
            year: 2026,
            month: 8,
            day: 21,
            hour: 14,
            minute: 32
        ))!
    }()

    static let doubleLinesArtwork = DulcetArtwork(seed: "double-lines", palette: .indigoCoral)
    static let pagingArtwork = DulcetArtwork(seed: "paging-atlas", palette: .mossGold)
    static let unicodeArtwork = DulcetArtwork(seed: "etude-tokyo", palette: .plumIce)
    static let severalArtistsArtwork = DulcetArtwork(seed: "several-artists", palette: .oceanMint)
    static let longTitleArtwork = DulcetArtwork(seed: "long-title", palette: .emberRose)
    static let fixtureArtist = DulcetArtist(
        id: DulcetProviderItemID(
            providerInstanceID: "deterministic-fixture",
            rawID: "artist-dulcet-fixtures"
        ),
        name: "Dulcet Fixtures",
        mediaSourceID: nil
    )

    static let doubleLines: DulcetAlbum = {
        let tracks: [DulcetTrack] = (1...2).flatMap { (disc: Int) -> [DulcetTrack] in
            (1...2).map { (track: Int) -> DulcetTrack in
                let durationSeconds = 196 + (disc * 13) + (track * 7)
                return DulcetTrack(
                    id: "double-lines-d\(disc)-t\(track)",
                    title: "Disc \(disc) Track \(track)",
                    artistNames: ["Dulcet Fixtures"],
                    albumTitle: "Double Lines",
                    discNumber: disc,
                    trackNumber: track,
                    duration: .seconds(durationSeconds),
                    artwork: doubleLinesArtwork,
                    isFavorite: disc == 1 && track == 2,
                    // One failed download, so the album page renders the failed mark.
                    downloadState: disc == 2 && track == 2 ? .failed : .notDownloaded
                )
            }
        }
        return DulcetAlbum(
            id: "album-double-lines",
            title: "Double Lines",
            albumArtists: ["Dulcet Fixtures"],
            year: 2026,
            artwork: doubleLinesArtwork,
            tracks: tracks
        )
    }()

    static let pagingAtlas: DulcetAlbum = {
        let tracks = (1...300).map { track in
            DulcetTrack(
                id: String(format: "paging-%03d", track),
                title: String(format: "Paging Track %03d", track),
                artistNames: ["Dulcet Fixtures"],
                albumTitle: "Paging Atlas",
                discNumber: 1,
                trackNumber: track,
                duration: .seconds(15 + (track % 19)),
                artwork: pagingArtwork
            )
        }
        return DulcetAlbum(
            id: "album-paging-atlas",
            title: "Paging Atlas",
            albumArtists: ["Dulcet Fixtures"],
            year: 2026,
            artwork: pagingArtwork,
            tracks: tracks
        )
    }()

    static let unicodeAlbum = album(
        id: "album-etudes-between-stations",
        title: "Études Between Stations",
        artists: ["Aiko Laurent"],
        year: 2025,
        artwork: unicodeArtwork,
        titles: ["Étude 東京", "Après la pluie", "Lueur № 7", "Faint Signals"]
    )

    static let severalAlbumArtists = DulcetAlbum(
        id: "album-several-artists",
        title: "Several Album Artists",
        albumArtists: ["Alpha Ensemble", "Beta Ensemble", "Gamma Ensemble"],
        year: 2024,
        artwork: severalArtistsArtwork,
        tracks: [
            DulcetTrack(
                id: "shared-credit",
                title: "Shared Credit",
                artistNames: ["Alpha Ensemble", "Beta Ensemble", "Gamma Ensemble"],
                albumTitle: "Several Album Artists",
                trackNumber: 1,
                duration: .seconds(243),
                artwork: severalArtistsArtwork
            )
        ]
    )

    static let longTitleAlbum = DulcetAlbum(
        id: "album-long-titles",
        title: "Long Titles",
        albumArtists: ["Dulcet Fixtures"],
        year: 2026,
        artwork: longTitleArtwork,
        tracks: [
            DulcetTrack(
                id: "deliberately-long-title",
                title: "A deliberately long title " + String(repeating: "0123456789", count: 32),
                artistNames: ["Dulcet Fixtures"],
                albumTitle: "Long Titles",
                trackNumber: 1,
                duration: .seconds(287),
                artwork: longTitleArtwork
            )
        ]
    )

    static let thresholdBoundary = album(
        id: "album-threshold-boundary",
        title: "Threshold Boundary",
        artists: ["Dulcet Fixtures"],
        year: 2026,
        artwork: DulcetArtwork(seed: "threshold-boundary", palette: .slateApricot),
        titles: ["Twenty Nine Seconds", "Thirty One Seconds"],
        durations: [29, 31]
    )

    static let library: [DulcetAlbum] = [
        unicodeAlbum,
        doubleLines,
        pagingAtlas,
        severalAlbumArtists,
        longTitleAlbum,
        thresholdBoundary,
        album(id: "album-night-glass", title: "Night Glass", artists: ["Rhea Vale"], year: 2026, artwork: DulcetArtwork(seed: "night-glass", palette: .duskLavender), titles: ["Low Orbit", "Soft Relay", "Almost Awake"]),
        album(id: "album-mosslight", title: "Mosslight", artists: ["Orchard Static"], year: 2023, artwork: DulcetArtwork(seed: "mosslight", palette: .mossGold), titles: ["Verdant Signal", "Open Field"]),
        album(id: "album-paper-satellites", title: "Paper Satellites", artists: ["Mara North"], year: 2022, artwork: DulcetArtwork(seed: "paper-satellites", palette: .oceanMint), titles: ["Fold", "Transit", "Blue Thread"]),
        album(id: "album-arcs-embers", title: "Arcs & Embers", artists: ["Juniper Set"], year: 2025, artwork: DulcetArtwork(seed: "arcs-embers", palette: .emberRose), titles: ["Kindling", "Wide Arc"]),
        album(id: "album-field-notes", title: "Field Notes, Vol. 3", artists: ["Common Hours"], year: 2024, artwork: DulcetArtwork(seed: "field-notes", palette: .tealSun), titles: ["Margin", "Index", "Pressed Flower"]),
        album(id: "album-quiet-machines", title: "Quiet Machines", artists: ["Nia Form"], year: 2021, artwork: DulcetArtwork(seed: "quiet-machines", palette: .plumIce), titles: ["Idle State", "Copper Sleep"]),
    ]

    static let autoplayFixtureTracks: [DulcetTrack] =
        Array(library.dropFirst(6).prefix(4)).flatMap(\.tracks)

    static let trackWithoutAlbum = DulcetTrack(
        id: "track-no-album",
        title: "No Album",
        artistNames: ["Dulcet Fixtures"],
        albumTitle: nil,
        duration: .seconds(174),
        artwork: DulcetArtwork(seed: "no-album", palette: .slateApricot)
    )

    static let nowPlaying = DulcetNowPlaying(
        current: unicodeAlbum.tracks[0],
        queue: [
            severalAlbumArtists.tracks[0],
            longTitleAlbum.tracks[0],
            doubleLines.tracks[0],
        ],
        sourceDisplayName: unicodeAlbum.title,
        elapsed: .seconds(142),
        isPlaying: true,
        outputName: "Studio Display",
        volume: 0.68,
        audioFormat: DulcetAudioFormat(codec: "FLAC", sampleRateKilohertz: 44.1),
        // Shuffle on photographs the transport's active (accent) state beside its idle peers.
        shuffleEnabled: true
    )

    static func recentlyAddedTracks(
        in albums: [DulcetAlbum],
        looseTracks: [DulcetTrack]
    ) -> [DulcetTrack] {
        let requestedIDs = [
            "album-etudes-between-stations-track-1",
            "double-lines-d1-t2",
            "shared-credit",
            "track-no-album",
            "deliberately-long-title",
            "paging-150",
        ]
        let all = albums.flatMap(\.tracks) + looseTracks
        return requestedIDs.compactMap { id in all.first { $0.id.rawID == id } }
    }

    static let searchResults: [DulcetSearchResult] = [
        searchResult(
            id: "paging-001", title: "Paging Track 001", kind: .track,
            artist: "Dulcet Fixtures", album: "Paging Atlas", duration: .seconds(188),
            artwork: pagingArtwork
        ),
        searchResult(
            id: "album-paging-atlas", title: "Paging Atlas", kind: .album,
            artist: "Dulcet Fixtures", album: nil, duration: .seconds(3_600),
            artwork: pagingArtwork
        ),
        searchResult(
            id: "artist-atlas-rooms", title: "Atlas Rooms", kind: .artist,
            artist: nil, album: nil, duration: nil,
            artwork: DulcetArtwork(seed: "atlas-rooms", palette: .tealSun)
        ),
        searchResult(
            id: "track-atlas-after-dark", title: "Atlas After Dark", kind: .track,
            artist: "Rhea Vale", album: "Night Glass", duration: .seconds(204),
            artwork: DulcetArtwork(seed: "atlas-after-dark", palette: .duskLavender)
        ),
        searchResult(
            id: "album-atlas-archive", title: "The Atlas Archive", kind: .album,
            artist: "North Window", album: nil, duration: .seconds(2_940),
            artwork: DulcetArtwork(seed: "atlas-archive", palette: .slateApricot)
        ),
        searchResult(
            id: "track-atlas-north", title: "Atlas North", kind: .track,
            artist: "Signal Coast", album: "Bearings", duration: .seconds(231),
            artwork: DulcetArtwork(seed: "atlas-north", palette: .mossGold)
        ),
    ]

    static let tlsFailure = DulcetTLSFailure(
        serverName: "Listening Room",
        reason: "The certificate expired on 14 August 2026.",
        technicalDetail: "macOS stopped the connection because it could not establish an OS-trusted certificate chain."
    )

    static let populatedAccountForm = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )

    static func accountFailure(
        for state: DulcetPresentationState
    ) -> DulcetAccountFailurePresentation {
        let fixture: (DulcetAccountFailureKind, String, String, String, String?) = switch state {
        case .accountErrorInput:
            (
                .invalidServerURL,
                "This server address isn’t supported",
                "Enter a complete HTTP or HTTPS OpenSubsonic server address.",
                "Check the address and try again.",
                nil
            )
        case .accountErrorTransport:
            (
                .transportTimeout,
                "The server took too long to respond",
                "Dulcet stopped this connection attempt after the server did not respond in time.",
                "Check that the server is awake and reachable, then try again.",
                nil
            )
        case .accountErrorSecurity:
            (
                .tlsUntrusted,
                "This server’s certificate isn’t trusted",
                "macOS could not establish an operating-system-trusted certificate chain.",
                "Install the private certificate authority in macOS, then try again.",
                nil
            )
        case .accountErrorProtocol:
            (
                .malformedEnvelope,
                "The server returned invalid account information",
                "Dulcet reached the server, but its successful response was not a valid Subsonic envelope.",
                "Check for a proxy login page or update the server, then try again.",
                nil
            )
        case .accountErrorServer:
            (
                .knownServerError,
                "The server could not complete account setup",
                "The server returned a recognised Subsonic error.",
                "Review the server configuration and try again.",
                nil
            )
        case .accountErrorAuthentication:
            (
                .crossOriginRedirectRejected,
                "The server redirected account setup to another host",
                "Dulcet did not send credentials to login.example.invalid.",
                "Exclude /rest/ from the SSO sign-in layer, or enter an endpoint that is not behind it.",
                "login.example.invalid"
            )
        case .accountErrorCapability:
            (
                .capabilityUnsupported,
                "Account connection isn’t available",
                "This build cannot complete the requested account capability.",
                "Update Dulcet and try again.",
                nil
            )
        case .accountErrorPersistence:
            (
                .credentialPersistenceFailed,
                "Dulcet couldn’t save these credentials",
                "The server accepted the account, but the system Keychain did not save it.",
                "Unlock the Keychain and try connecting again.",
                nil
            )
        case .accountConnectIdle, .accountConnectEmpty, .accountConnecting, .accountConnected,
             .accountRemoving, .accountRemovalError, .accountSavedDisconnected,
             .emptyLibraryNoAccount, .emptyLibraryConnected, .libraryLoading, .libraryError,
             .libraryBrowse, .albumDetailMultiDisc, .artistDetail,
             .nowPlaying, .nowPlayingPreparing,
             .nowPlayingFailed, .nowPlayingUnavailable,
             .searchIdle, .searchLoading, .searchResults, .searchEmpty, .searchError,
             .tlsUntrusted, .tlsUntrustedPopulatedForm, .offlineMetadataOnly:
            (
                .transportUnreachable,
                "Can’t reach the server",
                "Dulcet could not establish a connection.",
                "Check the address and network, then try again.",
                nil
            )
        }
        return DulcetAccountFailurePresentation(
            kind: fixture.0,
            serverName: "music.example.invalid",
            title: fixture.1,
            message: fixture.2,
            recovery: fixture.3,
            targetHost: fixture.4
        )
    }

    static func album(
        id: String,
        title: String,
        artists: [String],
        year: Int,
        artwork: DulcetArtwork,
        titles: [String],
        durations: [Int]? = nil
    ) -> DulcetAlbum {
        let tracks = titles.enumerated().map { index, trackTitle in
            DulcetTrack(
                id: "\(id)-track-\(index + 1)",
                title: trackTitle,
                artistNames: artists,
                albumTitle: title,
                discNumber: 1,
                trackNumber: index + 1,
                duration: .seconds(durations?[index] ?? 188 + (index * 23)),
                artwork: artwork
            )
        }
        return DulcetAlbum(
            id: id,
            title: title,
            albumArtists: artists,
            year: year,
            artwork: artwork,
            tracks: tracks
        )
    }

    static func searchResult(
        id: String,
        title: String,
        kind: DulcetSearchResultKind,
        artist: String?,
        album: String?,
        duration: Duration?,
        artwork: DulcetArtwork
    ) -> DulcetSearchResult {
        DulcetSearchResult(
            id: DulcetProviderItemID(
                providerInstanceID: "deterministic-fixture",
                rawID: id
            ),
            title: title,
            kind: kind,
            credits: artist.map {
                [DulcetCredit(
                    role: kind == .album ? .albumArtist : .artist,
                    name: $0,
                    id: nil
                )]
            } ?? [],
            albumTitle: album,
            year: nil,
            duration: duration,
            mediaSourceID: nil,
            artwork: artwork
        )
    }
}

private extension DulcetTrack {
    func withAvailability(_ availability: DulcetMediaAvailability) -> DulcetTrack {
        DulcetTrack(
            id: id,
            title: title,
            credits: credits,
            albumTitle: albumTitle,
            discNumber: discNumber,
            trackNumber: trackNumber,
            duration: duration,
            mediaSourceID: mediaSourceID,
            artwork: artwork,
            availability: availability,
            isFavorite: isFavorite
        )
    }
}
