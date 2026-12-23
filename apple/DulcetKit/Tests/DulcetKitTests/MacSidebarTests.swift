#if os(macOS)
import Foundation
import Testing
@testable import DulcetKit

private let account = "sidebar"

@MainActor
private final class Cancel: DulcetLibraryReaderCancellable, DulcetAccountConnectOperation {
    func cancel() {}
}

private final class SidebarReader: DulcetLibraryReading {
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
private final class SidebarReaderFactory: DulcetLibraryReaderMaking {
    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading { SidebarReader() }
}

@MainActor
private final class SidebarReachability: DulcetReachabilityMonitoring {
    func start(_ handler: @escaping @MainActor (Bool, Bool, Bool) -> Void) { handler(true, false, false) }
    func stop() {}
}

@MainActor
private final class SidebarConnector: DulcetAccountConnecting {
    func connect(_ request: DulcetAccountConnectRequest, completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void)
        -> any DulcetAccountConnectOperation {
        completion(.connected(.init(serverName: "Music", normalizedServerURL: request.serverURL)))
        return Cancel()
    }
}

/// A store as the Mac's window sets it up, connected or not yet.
@MainActor
private func windowStore(connected: Bool = true) -> DulcetPresentationStore {
    let session = DulcetLibrarySession(factory: SidebarReaderFactory(), reachability: SidebarReachability(), unreachableGrace: .zero)
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: SidebarConnector(), credentialStore: nil, providerInstanceIDFactory: { account }, librarySession: session))
    store.sidebarListsLibrary = true
    store.searchKeepsPages = true
    if connected {
        connect(store)
        store.selectDestination(.listenNow)
    }
    return store
}

@MainActor
private func connect(_ store: DulcetPresentationStore) {
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    // The window does this when the account's reader opens.
    store.resetReaderNavigation()
}

private func id(_ raw: String) -> DulcetProviderItemID { .init(providerInstanceID: account, rawID: raw) }

private func item(_ kind: String, _ raw: String, title: String, local: Bool = false) -> DulcetReaderItem {
    DulcetReaderItem(kind: kind, providerInstanceID: account, rawID: raw, title: title, artistName: nil, artistRawID: nil,
                     albumTitle: nil, albumRawID: kind == "track" ? "album-of-\(raw)" : nil, year: nil, genre: nil,
                     durationMilliseconds: nil, songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil,
                     sourceContainer: nil, artworkKey: nil, owner: nil, favourite: nil, rating: nil, playCount: nil,
                     playability: nil, detailComplete: true, metadataMissing: false, local: local)!
}

private let albums = DulcetReaderRoute.myLibrarySection(.albums)
private let songs = DulcetReaderRoute.myLibrarySection(.songs)
private let allPlaylists = DulcetReaderRoute.myLibrarySection(.playlists)

@MainActor
@Test func eachLibraryRowKeepsThePagesOpenedOnItAndTheLitRowReturnsToItsFirst() {
    let store = windowStore()
    #expect(store.readerOwnsLibrary, "control: the reader is open")
    let album = DulcetReaderRoute.album(id("a"))
    store.chooseSidebarRow(.page(albums))
    #expect(store.readerPath == [albums])
    #expect(!store.canGoBackInLibrary, "a row's own page has no Back")
    store.pushReaderPage(album)
    #expect(store.canGoBackInLibrary)

    store.chooseSidebarRow(.page(songs))
    #expect(store.readerPath == [songs])
    store.chooseSidebarRow(.destination(.browse))
    store.showReaderPage(.artist(id("b")))
    store.chooseSidebarRow(.page(albums))
    #expect(store.readerPath == [albums, album], "the album left open is open again")
    #expect(store.sidebarRow == .page(albums))
    store.chooseSidebarRow(.page(albums))
    #expect(store.readerPath == [albums])
    store.goBackInLibrary()
    #expect(store.readerPath == [albums])

    store.chooseSidebarRow(.destination(.browse))
    #expect(store.readerPath == [.artist(id("b"))], "New keeps its own pages")
}

@MainActor
@Test func theStackNeverEmptiesARow() {
    let store = windowStore()
    store.chooseSidebarRow(.page(albums))
    store.pushReaderPage(.album(id("a")))
    store.navigate(to: .library)
    #expect(store.readerPath == [albums])
    store.resetReaderNavigation()
    #expect(store.readerPath == [.myLibrarySection(.recent)])
    store.selectDestination(.search)
    store.navigate(to: .library)
    #expect(store.readerPath == [.myLibrarySection(.recent)])
}

@MainActor
@Test func deletingTheOpenPlaylistOpensAllPlaylists() {
    let store = windowStore()
    let gone = DulcetReaderRoute.playlist(id("gone")), kept = DulcetReaderRoute.playlist(id("kept"))
    // From its own page.
    store.chooseSidebarRow(.page(gone))
    store.popReader(to: Array(store.readerPath.dropLast()))
    #expect(store.readerPath == [allPlaylists])
    // From the sidebar, or somewhere else.
    store.chooseSidebarRow(.page(gone))
    store.leaveDeletedPlaylist(before: [gone, kept], now: [gone])
    #expect(store.readerPath == [gone])
    store.leaveDeletedPlaylist(before: [gone, kept], now: [kept])
    #expect(store.readerPath == [allPlaylists])
    // Opened from another page, it only leaves that page's Back.
    store.chooseSidebarRow(.page(songs))
    store.pushReaderPage(gone)
    store.popReader(to: Array(store.readerPath.dropLast()))
    #expect(store.readerPath == [songs])
}

@MainActor
@Test func thePlayerCoversThePlaceItWasOpenedFrom() {
    let store = windowStore()
    let album = DulcetReaderRoute.album(id("a"))
    store.chooseSidebarRow(.page(albums))
    store.pushReaderPage(album)
    store.selectDestination(.nowPlaying)
    #expect(store.sidebarRow == .page(albums))
    #expect(store.canGoBackInLibrary)
    store.goBackInLibrary()
    #expect(store.selectedDestination == .library)
    #expect(store.readerPath == [albums, album])

    store.selectDestination(.nowPlaying)
    store.chooseSidebarRow(.page(albums))
    #expect(store.readerPath == [albums, album], "the lit row uncovers its page before it goes to its first")

    store.chooseSidebarRow(.destination(.radio))
    store.selectDestination(.nowPlaying)
    store.showReaderPage(.artist(id("b")))
    #expect(store.selectedDestination == .radio, "the player's artist opens where the player was opened")
    #expect(store.readerPath == [.artist(id("b"))])
}

@MainActor
@Test func theWindowOpensOnTheRowItWasLeftOn() throws {
    let defaults = try #require(UserDefaults(suiteName: "MacSidebarTests"))
    defaults.removePersistentDomain(forName: "MacSidebarTests")
    defer { defaults.removePersistentDomain(forName: "MacSidebarTests") }
    let playlist = DulcetMacSidebarRow.page(.playlist(id("p")))
    for row in [playlist, .page(.section(.genres)), .page(.downloaded), .page(songs), .destination(.radio)] {
        DulcetMacSidebarMemory(defaults: defaults).remember(row)
        let store = windowStore(connected: false)
        store.sidebarMemory = DulcetMacSidebarMemory(defaults: defaults)
        store.restoreSidebarRow()
        #expect(store.sidebarRow != row, "nothing to open before the library is there")
        store.rememberSidebarRow(.destination(.listenNow))
        connect(store)
        #expect(store.sidebarRow == row)
        store.chooseSidebarRow(.destination(.browse))
        store.restoreSidebarRow()
        #expect(store.sidebarRow == .destination(.browse), "once")
    }
    let memory = DulcetMacSidebarMemory(defaults: defaults)
    memory.remember(playlist)
    #expect(memory.row(account: "another") == nil, "another account has no such playlist")
    memory.collapsed = [.playlists]
    #expect(DulcetMacSidebarMemory(defaults: defaults).collapsed == [.playlists])
    let artist = DulcetProviderItemID(providerInstanceID: "server", rawID: "ar-1")
    memory.artist = artist
    #expect(DulcetMacSidebarMemory(defaults: defaults).artist == artist, "the artist whose page was open")
}

@MainActor
@Test func theSidebarListsLibraryThenPlaylistsByName() {
    func titles(_ content: DulcetMacSidebarContent, _ id: DulcetMacSidebarSection.ID) -> [String]? {
        content.sections.first { $0.id == id }?.entries.map(\.title)
    }
    let playlists = [item("playlist", "3", title: "road 10"), item("playlist", "2", title: "Road 9"), item("playlist", "1", title: "Autumn")]
    let everything = DulcetMacSidebarContent(offersDownloads: true, playlists: playlists)
    #expect(everything.sections.map(\.id) == [.places, .library, .playlists])
    #expect(titles(everything, .places) == ["Search", "Home", "New", "Radio"])
    #expect(titles(everything, .library) == ["Recently Added", "Artists", "Albums", "Songs", "Genres", "Downloaded"])
    #expect(titles(everything, .playlists) == ["All Playlists", "Favorites", "Autumn", "Road 9", "road 10"])

    let picked = DulcetMacSidebarContent(isPicked: true, pinned: [item("track", "t", title: "Song"), item("artist", "x", title: "Artist")])
    #expect(titles(picked, .library) == ["Recently Added", "Artists", "Albums", "Songs"])
    #expect(titles(picked, .playlists) == ["All Playlists", "Favorites"])
    #expect(picked.sections.first { $0.id == .pinned }?.entries.map(\.id.row) == [.page(.album(id("album-of-t"))), .page(.artist(id("x")))])

    #expect(titles(DulcetMacSidebarContent(hasLibrary: false), .places) == ["Search", "Home", "New", "Radio", "Library"])
    // A playlist made here changes its id when the server has it, which is not a deletion.
    let made = DulcetMacSidebarContent(playlists: [item("playlist", "local", title: "Made", local: true)] + playlists)
    #expect(!made.savedPlaylistRows.contains(.playlist(id("local"))))
}

@Test func aRowsPagesAreDrawnWithItsFirstPage() {
    typealias Presentation = DulcetReaderStackPresentation<String, String>
    var presentation = Presentation()
    presentation.request(.init(context: "albums", path: ["album"]))
    let other = Presentation.Request(context: "songs", path: ["song album"])
    #expect(presentation.displayedPath(for: other).isEmpty)
    #expect(presentation.displayedPath(for: other, showsAnyContextAtOnce: true) == ["song album"])
}
#endif
