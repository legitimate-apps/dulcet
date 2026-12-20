#if os(iOS) || os(macOS)
import Foundation
import Testing
@testable import DulcetKit

private let server = "radio"

@MainActor
private final class Cancel: DulcetLibraryReaderCancellable, DulcetAccountConnectOperation {
    func cancel() {}
}

/// A reader whose station starts wait until the test answers them.
private final class RadioReader: DulcetLibraryReading, DulcetRadioReading {
    private(set) var held: [(DulcetRadioOutcome<DulcetRadioStart>) -> Void] = []

    func answer(_ start: DulcetRadioStart) {
        let answers = held
        held = []
        answers.forEach { $0(.answered(start)) }
    }

    func cachedRadioPage(_ completion: @escaping @MainActor ([DulcetRadioSection]?) -> Void) -> any DulcetLibraryReaderCancellable { Cancel() }
    func radioPage(_ completion: @escaping @MainActor (DulcetRadioOutcome<[DulcetRadioSection]>) -> Void)
        -> any DulcetLibraryReaderCancellable { Cancel() }
    func startStation(_ station: DulcetRadioStation, count: Int,
                      _ completion: @escaping @MainActor (DulcetRadioOutcome<DulcetRadioStart>) -> Void) -> any DulcetLibraryReaderCancellable {
        held.append { completion($0) }
        return Cancel()
    }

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

@MainActor
private final class RadioReaderFactory: DulcetLibraryReaderMaking {
    let reader: RadioReader
    init(_ reader: RadioReader) { self.reader = reader }
    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { reader }
}

@MainActor
private final class RadioReachability: DulcetReachabilityMonitoring {
    func start(_ handler: @escaping @MainActor (Bool, Bool, Bool) -> Void) { handler(true, false, false) }
    func stop() {}
}

@MainActor
private final class RadioConnector: DulcetAccountConnecting {
    func connect(_ request: DulcetAccountConnectRequest, completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void)
        -> any DulcetAccountConnectOperation {
        completion(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL)))
        return Cancel()
    }
}

@MainActor
private struct RadioApp {
    let reader = RadioReader()
    let session: DulcetLibrarySession
    let store: DulcetPresentationStore

    init() {
        session = DulcetLibrarySession(factory: RadioReaderFactory(reader), reachability: RadioReachability(), unreachableGrace: .zero)
        let source = DulcetAccountDataSource(connector: RadioConnector(), credentialStore: nil,
                                             providerInstanceIDFactory: { server }, librarySession: session)
        store = DulcetPresentationStore(source: source)
        store.accountServerURL = "https://music.example.invalid"
        store.accountUsername = "listener"
        store.accountPassword = "fixture-password"
        store.submitAccountConnection()
    }

    var start: DulcetRadioStart {
        DulcetRadioStart(tracks: [DulcetTrack(
            id: DulcetProviderItemID(providerInstanceID: server, rawID: "song-1"), title: "Song",
            credits: [DulcetCredit(role: .artist, name: "A", id: nil)], albumTitle: nil, discNumber: nil, trackNumber: nil,
            duration: .seconds(200), mediaSourceID: nil, artwork: DulcetArtwork(seed: "song-1", palette: .indigoCoral))],
            station: DulcetStationQueue(source: "server", id: "x:1", title: "Rock Station", session: "p", nextOffset: 1))
    }
}

private let rock = DulcetRadioStation(id: "x:1", title: "Rock", kind: "genre", source: "server", artworkKey: nil,
                                      artistID: nil, queueTitle: "Rock Station")

@MainActor
@Test func aStationStartsWhenNothingWasChosenWhileItsSongsLoaded() {
    let app = RadioApp()
    #expect(app.session.account?.providerInstanceID == server, "control: the reader is open")
    let starter = DulcetStationStarter()
    starter.play(rock, store: app.store)
    #expect(app.reader.held.count == 1)
    let before = app.store.playbackChoice
    app.reader.answer(app.start)
    #expect(app.store.playbackChoice == before + 1, "the station's songs were sent to play")
}

@MainActor
@Test func aStationWhoseSongsArriveAfterAnotherChoiceDoesNotTakeOver() {
    let app = RadioApp()
    let starter = DulcetStationStarter()
    starter.play(rock, store: app.store)
    // While the page loads the listener plays an album, then pauses.
    app.store.playAlbum(DulcetProviderItemID(providerInstanceID: server, rawID: "album-1"), shuffle: false)
    app.store.sendPlaybackControl(.pause)
    let before = app.store.playbackChoice
    app.reader.answer(app.start)
    #expect(app.store.playbackChoice == before, "the late station sent nothing to play")
    #expect(starter.startingID == nil)
}

@Test func stationsAreTheSameOnlyWithTheSameSourceAndID() {
    let artist = DulcetRadioStation(id: "1990", title: "Nineteen Ninety", kind: "artist", source: "artist", artworkKey: nil,
                                    artistID: "1990", queueTitle: "Nineteen Ninety Station")
    let decade = DulcetRadioStation(id: "1990", title: "1990s", kind: "decade", source: "decade", artworkKey: nil,
                                    artistID: nil, queueTitle: "1990s Station")
    #expect(artist.key != decade.key)
    #expect(artist.key == DulcetStationKey(source: "artist", id: "1990"))
}
#endif
