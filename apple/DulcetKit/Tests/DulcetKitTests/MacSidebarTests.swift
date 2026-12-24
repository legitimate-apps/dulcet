#if os(macOS)
import AppKit
import SwiftUI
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

private func item(_ kind: String, _ raw: String, title: String, local: Bool = false, editable: Bool = false) -> DulcetReaderItem {
    DulcetReaderItem(kind: kind, providerInstanceID: account, rawID: raw, title: title, artistName: nil, artistRawID: nil,
                     albumTitle: nil, albumRawID: kind == "track" ? "album-of-\(raw)" : nil, year: nil, genre: nil,
                     durationMilliseconds: nil, songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil,
                     sourceContainer: nil, artworkKey: nil, owner: nil, favourite: nil, rating: nil, playCount: nil,
                     playability: nil, detailComplete: true, metadataMissing: false, editable: editable, local: local)!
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
@Test func openingAndFoldingTheSidebarKeepsThePageShowing() {
    let store = windowStore()
    store.sidebarBeganListingLibrary(false)
    let recent = DulcetReaderRoute.myLibrarySection(.recent)
    let album = DulcetReaderRoute.album(id("a"))
    store.navigate(to: .library)
    #expect(store.readerPath.isEmpty, "the tab bar's Library is a page of its own")

    store.sidebarBeganListingLibrary(true)
    #expect(store.readerPath == [recent])
    store.sidebarBeganListingLibrary(false)
    #expect(store.readerPath.isEmpty)

    store.pushReaderPage(songs)
    store.sidebarBeganListingLibrary(true)
    #expect(store.readerPath == [songs], "a page the sidebar lists becomes its row")
    store.sidebarBeganListingLibrary(false)
    #expect(store.readerPath == [songs])

    store.resetReaderNavigation()
    store.pushReaderPage(album)
    store.sidebarBeganListingLibrary(true)
    #expect(store.readerPath == [recent, album], "any other page stands on Recently Added")
    #expect(store.canGoBackInLibrary)
    store.sidebarBeganListingLibrary(false)
    #expect(store.readerPath == [album])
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
    store.leaveDeletedPlaylist(before: [gone: allPlaylists, kept: allPlaylists], now: [gone: allPlaylists])
    #expect(store.readerPath == [gone])
    store.leaveDeletedPlaylist(before: [gone: allPlaylists, kept: allPlaylists], now: [kept: allPlaylists])
    #expect(store.readerPath == [allPlaylists])
    // Its maker took it off the server.
    store.chooseSidebarRow(.page(gone))
    store.leaveDeletedPlaylist(before: [gone: .serverSection(.playlists)], now: [:])
    #expect(store.readerPath == [.serverSection(.playlists)])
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
    for row in [playlist, .page(.serverSection(.songs)), .page(.section(.genres)), .page(.downloaded), .page(songs), .destination(.radio)] {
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
    let early = windowStore(connected: false)
    early.sidebarMemory = DulcetMacSidebarMemory(defaults: defaults)
    early.chooseSidebarRow(.page(albums))
    connect(early)
    #expect(early.sidebarRow == .page(albums), "a click before the library is there is not taken back")
    let memory = DulcetMacSidebarMemory(defaults: defaults)
    memory.remember(playlist)
    #expect(memory.row(account: "another") == nil, "another account has no such playlist")
    DulcetFoldedLists.write([.playlists, .server], to: defaults)
    #expect(DulcetFoldedLists.read(from: defaults) == [.playlists, .server])
    let artist = DulcetProviderItemID(providerInstanceID: "server", rawID: "ar-1")
    memory.artist = artist
    #expect(DulcetMacSidebarMemory(defaults: defaults).artist == artist, "the artist whose page was open")
}

@MainActor
@Test func thePlaylistsStartOpenOnlyWhereTheServersLibraryStaysInSight() {
    func folded(_ count: Int, hasMyLibrary: Bool = true, room: CGFloat) -> Set<DulcetMacSidebarSection.ID> {
        DulcetMacSidebarContent(hasMyLibrary: hasMyLibrary, playlists: (0..<count).map { item("playlist", "p\($0)", title: "P\($0)") })
            .foldedToFit(room: room, rowHeight: 32, headingHeight: 24)
    }
    // Four places, six rows of My Library and four of the server's, and the two headings.
    let rows: CGFloat = 14 * 32 + 2 * (24 + DulcetMetrics.macSidebarHeadingGap)
    #expect(folded(3, room: rows + 3 * 32).isEmpty)
    #expect(folded(3, room: rows + 3 * 32 - 1) == [.playlists])
    #expect(folded(13, hasMyLibrary: false, room: rows).isEmpty, "the only library has nothing under its playlists")
}

@Test func theSidebarListsLibraryThenPlaylistsByName() {
    func titles(_ content: DulcetMacSidebarContent, _ id: DulcetMacSidebarSection.ID) -> [String]? {
        content.sections.first { $0.id == id }?.entries.map(\.title)
    }
    func byName(_ content: DulcetMacSidebarContent) -> [String]? {
        content.sections.flatMap(\.entries).compactMap(\.list).first { $0.id == .playlists }?.entries.map(\.title)
    }
    let playlists = [item("playlist", "3", title: "road 10"), item("playlist", "2", title: "Road 9"), item("playlist", "1", title: "Autumn")]
    let only = DulcetMacSidebarContent(offersDownloads: true, playlists: playlists)
    #expect(only.sections.map(\.id) == [.places, .library])
    #expect(only.sections.last?.title == "Library")
    #expect(titles(only, .places) == ["Search", "Home", "New", "Radio"])
    #expect(titles(only, .library) == ["Recently Added", "Artists", "Albums", "Songs", "Genres", "Downloaded", "Favorites", "Playlists"])
    #expect(byName(only) == ["Autumn", "Road 9", "road 10"])

    let both = DulcetMacSidebarContent(hasMyLibrary: true, offersDownloads: true, offersWishlist: true, playlists: playlists,
                                       pinned: [item("track", "t", title: "Song"), item("artist", "x", title: "Artist")])
    #expect(both.sections.compactMap(\.title) == ["My Library", "Server Library"])
    #expect(titles(both, .library) == ["Recently Added", "Artists", "Albums", "Songs", "Downloaded", "Favorites",
                                       DulcetStrings.wishlist, "Song", "Artist", "Playlists"])
    #expect(titles(both, .server) == ["Artists", "Albums", "Songs", "Genres"])
    let rows = both.sections.flatMap(\.listedEntries).map(\.id)
    let library = both.sections[1]
    #expect(library.listedEntries.count == library.listedEntries(folded: []).count)
    for row in rows {
        #expect(both.sections.filter { $0.holds(row.section) }.count == 1, "a row whose section is not found is drawn empty")
    }
    #expect(library.listedEntries(folded: [.playlists]).last?.title == "Playlists")
    #expect(library.listedEntries(folded: [.playlists], keeping: .init(section: .playlists, row: .page(.playlist(id("2"))))).last?.title == "Road 9", "the lit one stays")
    #expect(Set(rows.map(\.row)).count == rows.count, "a row of one library never lights the other's")
    #expect(rows.filter { $0.section == .pinned }.map(\.row) == [.page(.album(id("album-of-t"))), .page(.artist(id("x")))])

    #expect(titles(DulcetMacSidebarContent(hasLibrary: false), .places) == ["Search", "Home", "New", "Radio", "Library"])
    // A playlist made here changes its id when the server has it, which is not a deletion.
    let made = DulcetMacSidebarContent(playlists: [item("playlist", "local", title: "Made", local: true)] + playlists)
    #expect(made.savedPlaylists[.playlist(id("local"))] == nil)
}

@MainActor
@Test func eachLibraryNamesItsOwnPlaylistsInTheSidebar() throws {
    let mine = item("playlist", "mine", title: "Car Karaoke"), theirs = item("playlist", "theirs", title: "Christmas Dinner")
    let content = DulcetMacSidebarContent(hasMyLibrary: true, hasServerPlaylists: true, playlists: [mine], serverPlaylists: [theirs, mine])
    let server = try #require(content.sections.last)
    #expect(server.entries.map(\.title) == ["Artists", "Albums", "Songs", "Genres", "Playlists"])
    #expect(server.entries.last?.list?.entries.map(\.title) == ["Car Karaoke", "Christmas Dinner"])
    #expect(server.entries.last?.id.row == .page(.serverSection(.playlists)))
    // One of a person's own that is on the server too lights where it was chosen, and in My Library without a choice.
    let row = DulcetMacSidebarRow.page(.playlist(id("mine"))), onServer = DulcetMacSidebarEntry.ID(section: .serverPlaylists, row: row)
    #expect(content.entry(for: row, chosen: nil)?.section == .playlists)
    #expect(content.entry(for: row, chosen: onServer) == onServer)
    #expect(server.listedEntries(folded: [.serverPlaylists], keeping: content.entry(for: row, chosen: nil)).last?.title == "Playlists")
    #expect(content.savedPlaylists == [.playlist(id("mine")): allPlaylists, .playlist(id("theirs")): .serverSection(.playlists)])
    // A server without the feature has one list, in My Library.
    #expect(DulcetMacSidebarContent(hasMyLibrary: true, playlists: [mine]).sections.last?.entries.contains { $0.list != nil } == false)
}

@Test func aRowsPagesAreDrawnWithItsFirstPage() {
    typealias Presentation = DulcetReaderStackPresentation<String, String>
    var presentation = Presentation()
    presentation.request(.init(context: "albums", path: ["album"]))
    let other = Presentation.Request(context: "songs", path: ["song album"])
    #expect(presentation.displayedPath(for: other).isEmpty)
    #expect(presentation.displayedPath(for: other, showsAnyContextAtOnce: true) == ["song album"])
}

@MainActor
private final class Drag: NSObject, @preconcurrency NSDraggingInfo {
    let draggingPasteboard = NSPasteboard.withUniqueName()
    var draggingLocation = NSPoint.zero
    var draggingDestinationWindow: NSWindow?
    let draggingSourceOperationMask = NSDragOperation.copy
    var draggedImageLocation: NSPoint { draggingLocation }
    let draggedImage: NSImage? = nil
    let draggingSource: Any? = nil
    let draggingSequenceNumber = 1
    var draggingFormation = NSDraggingFormation.default
    var animatesToDestination = false
    var numberOfValidItemsForDrop = 1
    let springLoadingHighlight = NSSpringLoadingHighlight.none
    func slideDraggedImage(to screenPoint: NSPoint) {}
    func enumerateDraggingItems(options: NSDraggingItemEnumerationOptions, for view: NSView?, classes: [AnyClass],
                                searchOptions: [NSPasteboard.ReadingOptionKey: Any],
                                using block: (NSDraggingItem, Int, UnsafeMutablePointer<ObjCBool>) -> Void) {}
    func resetSpringLoading() {}
}

@MainActor
@Test func draggedSongsAreAddedOnlyToAPlaylistThePersonCanChange() throws {
    let content = DulcetMacSidebarContent(playlists: [item("playlist", "mine", title: "Mine", editable: true), item("playlist", "theirs", title: "Theirs")])
    var dropped: [String] = []
    let window = NSWindow(contentRect: CGRect(x: 0, y: 0, width: 240, height: 700), styleMask: [.borderless], backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    defer { window.close() }
    window.contentView = NSHostingView(rootView: DulcetMacSidebarOutline(
        sections: content.sections, selection: nil, collapsed: [], rowHeight: 24, headingHeight: 24, onChoose: { _, _ in },
        onCollapse: { _, _ in }, onDrop: { addition, playlist in dropped.append("\(addition.id) \(playlist.id.rawID)") },
        folders: nil, onMove: { _, _ in }
    ) { _, entry, _ in Text(entry?.title ?? "") })
    window.contentView?.layoutSubtreeIfNeeded()
    func outline(in view: NSView?) -> NSOutlineView? { (view as? NSOutlineView) ?? view?.subviews.lazy.compactMap(outline(in:)).first }
    let sidebar = try #require(outline(in: window.contentView))
    let source = try #require(sidebar.dataSource)

    func drop(_ drag: Drag, on title: String) throws -> Bool {
        let row = try #require((0..<sidebar.numberOfRows).first {
            sidebar.delegate?.outlineView?(sidebar, typeSelectStringFor: nil, item: sidebar.item(atRow: $0) as Any) == title
        })
        let middle = sidebar.rect(ofRow: row)
        drag.draggingLocation = sidebar.convert(NSPoint(x: middle.midX, y: middle.midY), to: nil)
        guard source.outlineView?(sidebar, validateDrop: drag, proposedItem: nil, proposedChildIndex: 0) == .copy else { return false }
        return source.outlineView?(sidebar, acceptDrop: drag, item: sidebar.item(atRow: row), childIndex: -1) == true
    }

    let songs = Drag()
    songs.draggingPasteboard.writeObjects([DulcetMacPlaylistDrag.pasteboardItem()])
    DulcetMacPlaylistDrag.begin(.songs(["b", "a"], title: "2 songs"))
    #expect(try !drop(songs, on: "Theirs"))
    #expect(try !drop(songs, on: "Songs"))
    let text = Drag()
    text.draggingPasteboard.setString("b", forType: .string)
    #expect(try !drop(text, on: "Mine"), "what another app drags is not a song")
    #expect(try drop(songs, on: "Mine"))
    #expect(dropped == ["songs:b,a mine"], "in the order they were dragged")
    #expect(try !drop(songs, on: "Mine"), "a drag is dropped once")
}

@MainActor
@Test func aChosenRowIsLitBeforeItsPageIsAskedFor() async throws {
    let content = DulcetMacSidebarContent(playlists: [])
    var chosen: [DulcetMacSidebarRow] = []
    let window = NSWindow(contentRect: CGRect(x: 0, y: 0, width: 240, height: 700), styleMask: [.borderless], backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    defer { window.close() }
    func root() -> some View {
        DulcetMacSidebarOutline(sections: content.sections, selection: nil, collapsed: [], rowHeight: 24, headingHeight: 24,
                                onChoose: { row, _ in chosen.append(row) }, onCollapse: { _, _ in }, onDrop: { _, _ in }, folders: nil, onMove: { _, _ in }
        ) { _, entry, _ in Text(entry?.title ?? "") }
    }
    let host = NSHostingView(rootView: root())
    window.contentView = host
    host.layoutSubtreeIfNeeded()
    func outline(in view: NSView?) -> NSOutlineView? { (view as? NSOutlineView) ?? view?.subviews.lazy.compactMap(outline(in:)).first }
    let sidebar = try #require(outline(in: host))

    sidebar.selectRowIndexes([1], byExtendingSelection: false)
    sidebar.selectRowIndexes([2], byExtendingSelection: false)
    #expect(sidebar.selectedRow == 2 && chosen.isEmpty, "lit, and no page asked for in the same turn")
    host.rootView = root()
    host.layoutSubtreeIfNeeded()
    #expect(sidebar.selectedRow == 2, "an update that still has the row before it does not take the light away")
    while chosen.isEmpty { try await Task.sleep(for: .milliseconds(10)) }
    #expect(chosen == [try #require(content.sections.first).entries[2].id.row], "passing over a row asks for no page")
}

@Observable private final class ShownPage { var name = "songs" }

/// Two pages of a stack, each with its own words typed into Find. The second hides its title, as an album does.
private struct TwoPages: View {
    struct Page: View {
        let name: String
        @State var typed = ""

        @ViewBuilder var body: some View {
            if name == "songs" { bar(Button(name, systemImage: "arrow.up.arrow.down") {}) } else { bar(Text(name)) }
        }

        private func bar(_ sort: some View) -> some View {
            Color.clear
                .dulcetDetailNavigationTitle(name, visible: name == "songs")
                .dulcetPageBarItem(.sort) { sort }
                .transformPreference(DulcetMacPageBar.self) { $0.find = .init(text: $typed, title: "Find in \(name)") }
        }
    }

    let shown: ShownPage

    var body: some View {
        NavigationSplitView { Color.clear } detail: {
            NavigationStack {
                ZStack { Page(name: shown.name, typed: shown.name == "songs" ? "aria" : "").id(shown.name) }
                    .modifier(DulcetMacShowsPageBar())
            }
        }
    }
}

@MainActor
@Test func theToolbarStaysWhenThePageChanges() async throws {
    let shown = ShownPage()
    let controller = NSHostingController(rootView: TwoPages(shown: shown))
    controller.sceneBridgingOptions = [.toolbars, .title]
    let window = NSWindow(contentRect: CGRect(x: 0, y: 0, width: 900, height: 600), styleMask: [.titled, .resizable], backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentViewController = controller
    defer { window.close() }
    func field(_ prompt: String) async -> NSSearchField? {
        for _ in 0..<200 {
            controller.view.layoutSubtreeIfNeeded()
            if let found = window.toolbar?.items.lazy.compactMap(\.dulcetSearchField).first(where: { $0.placeholderString == prompt }) { return found }
            try? await Task.sleep(for: .milliseconds(10))
        }
        return nil
    }

    let songs = try #require(await field("Find in songs"))
    #expect(songs.stringValue == "aria")
    let items = window.toolbar?.items ?? []

    shown.name = "albums"
    let albums = try #require(await field("Find in albums"))
    #expect(albums === songs)
    #expect(albums.stringValue.isEmpty)
    #expect(window.toolbar?.items.elementsEqual(items, by: ===) == true)
    #expect(window.titleVisibility == .hidden)
    // The page's own items have a UUID for a name.
    let first = try #require(items.firstIndex { UUID(uuidString: $0.itemIdentifier.rawValue) != nil })
    #expect(items[max(0, first - 1)].itemIdentifier == .flexibleSpace, "without a title the buttons would go to the left edge")
}
#endif
