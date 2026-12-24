#if os(macOS)
import SwiftUI

/// The Mac's Library menu: the sidebar's rows in its order, by Command-number, Back by Command-[ as in
/// any browser of pages, and the playing song's heart; and New Playlist in the File menu. Each item
/// does exactly what its on-screen counterpart does, and is disabled when that counterpart is absent.
public struct DulcetLibraryCommands: Commands {
    private let store: DulcetPresentationStore

    public init(store: DulcetPresentationStore) {
        self.store = store
    }

    public var body: some Commands {
        // In views of their own, so they follow the store (see `DulcetPlaybackCommands`).
        CommandGroup(replacing: .newItem) {
            DulcetNewPlaylistMenuItem(store: store)
        }
        CommandMenu(DulcetStrings.library) {
            DulcetLibraryMenuItems(store: store)
        }
    }
}

private struct DulcetNewPlaylistMenuItem: View {
    let store: DulcetPresentationStore

    var body: some View {
        Button(DulcetStrings.playlistNewEllipsis) { store.playlistDialogs.namesNewIn = .myLibrary }
            .keyboardShortcut("n", modifiers: .command)
            .disabled(store.librarySession?.playlists == nil)
        Button(DulcetStrings.smartNewEllipsis) { store.playlistDialogs.smart = .init() }
            .keyboardShortcut("n", modifiers: [.command, .option])
            .disabled(!store.offersSmartPlaylists(in: .myLibrary) || !store.canChangeSmartPlaylists)
        Button(DulcetStrings.folderNewPlaylistFolder) { store.playlistDialogs.namesNewFolder = .init() }
            .disabled(store.librarySession?.playlistFolders?.tree == nil)
    }
}

private struct DulcetLibraryMenuItems: View {
    let store: DulcetPresentationStore

    var body: some View {
        let content = DulcetMacSidebarContent(store: store, playlists: [], serverPlaylists: [], pinned: [])
        ForEach([DulcetSidebarDestination.listenNow, .browse, .radio], id: \.self) { place in
            item(place.windowTitle, .destination(place))
        }
        Divider()
        let library = content.libraryRoutes + [DulcetMacSidebarContent.playlistsRoute]
        if content.hasMyLibrary {
            Section(DulcetLibraryPlace.myLibrary.title) { ForEach(library, id: \.self, content: page) }
            let server = content.serverRoutes + (content.hasServerPlaylists ? [DulcetMacSidebarContent.serverPlaylistsRoute] : [])
            Section(DulcetLibraryPlace.server.title) { ForEach(server, id: \.self, content: page) }
        } else {
            ForEach(library, id: \.self, content: page)
        }

        Divider()

        Button(DulcetStrings.menuBack) {
            store.goBackInLibrary()
        }
        .keyboardShortcut("[", modifiers: .command)
        .disabled(!store.canGoBackInLibrary)

        Divider()

        Button(favourite?.isFavourite == true
            ? DulcetStrings.menuUnfavoritePlaying
            : DulcetStrings.menuFavoritePlaying) {
            store.togglePlayingTrackFavourite()
        }
        .disabled(favourite == nil)
    }

    private func page(_ route: DulcetReaderRoute) -> some View {
        item(DulcetMacSidebarContent.name(of: route).title, .page(route))
    }

    private func item(_ title: String, _ row: DulcetMacSidebarRow) -> some View {
        Button(title) { store.chooseSidebarRow(row) }
            .keyboardShortcut(Self.numbered.firstIndex(of: row).map { KeyboardShortcut(KeyEquivalent(Character(String($0 + 1)))) })
            .disabled(!store.readerOwnsLibrary)
    }

    /// A row keeps its number when another is not offered.
    private static let numbered: [DulcetMacSidebarRow] = [
        .destination(.listenNow), .destination(.browse), .destination(.radio),
        .page(.myLibrarySection(.recent)), .page(.myLibrarySection(.artists)), .page(.myLibrarySection(.albums)),
        .page(.myLibrarySection(.songs)), .page(.section(.genres)), .page(.downloaded),
    ]

    private var favourite: (target: DulcetFavouriteTarget, isFavourite: Bool)? {
        store.playingTrackFavourite
    }
}
#endif
