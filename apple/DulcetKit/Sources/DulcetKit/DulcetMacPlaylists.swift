#if os(macOS)
import SwiftUI

/// Playlists on the Mac: their covers in a grid, as in Music.
struct DulcetMacPlaylistsPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let library: DulcetLibraryPlace
    /// Whose page this is; nil for the page of all of them.
    let folder: DulcetProviderItemID?
    @State private var naming = false
    @State private var text = ""

    var body: some View {
        DulcetReaderScreen(query: .playlistsIn(library), showsDestinationStatus: true) { model in
            DulcetReaderPage(title: folder.map { model.window?.playlistFolders?.folder($0.rawID)?.name ?? "" } ?? DulcetStrings.readerPlaylists) { width in
                if folder == nil, library == .myLibrary, text.isEmpty { DulcetPlaylistIdeasShelf(width: width) }
                DulcetReaderListBody(model: model, emptyState: emptyState) { window in
                    // A typed word looks through every folder.
                    let found = text.isEmpty ? nil : DulcetMacTypedWords(text).find(in: window.items)
                    let tiles = DulcetPlaylistsPageItem.all(in: window, folder: folder, found: found, store: store)
                    if tiles.isEmpty, found != nil {
                        DulcetMacNothingFound()
                    } else if tiles.isEmpty, folder != nil {
                        DulcetEmptyPlaylistFolder(newPlaylist: store.offersNewPlaylist(in: library) ? { naming = true } : nil)
                    } else {
                        let places = Dictionary(tiles.map { ($0.id, $0.place) }, uniquingKeysWith: { first, _ in first })
                        DulcetArtworkGrid(items: tiles.map(\.item), width: width) { item, _, size in
                            DulcetReaderTile(item: item, width: size, subtitle: subtitle(item),
                                             titleLineLimit: 2, showsLibraryButtonOnCover: library == .server)
                                .dulcetReaderRow(places[item.id] ?? nil, in: model)
                                .dulcetTakesPlaylists(into: item, store: store)
                        }
                    }
                }
            }
            .dulcetMacFind($text, title: DulcetStrings.findInPlaylists)
            .dulcetPageBarItem(.action, isShown: store.offersNewPlaylist(in: library)) {
                DulcetNewPlaylistControl(library: library, folder: folder) { naming = true }
                    .help(DulcetStrings.playlistNew)
                    .accessibilityIdentifier("dulcet.playlists.new")
            }
            .dulcetPageBarItem(.sort) { sortMenu.disabled(model.window?.items.isEmpty != false) }
            .dulcetPageBarItem(.more, isShown: folder != nil) { if let folder { DulcetPlaylistFolderMenu(folder: folder, window: model.window) } }
            .dulcetLeavesDeletedFolder(folder, in: model.window, store: store)
        }
        .dulcetReadsPlaylistIdeas(store, in: library)
        .dulcetPlaylistNamePrompt(isPresented: $naming, title: DulcetStrings.playlistNew, initial: "",
                                  confirm: DulcetStrings.playlistCreate) { name in
            store.playlistEditor?.createPlaylist(named: name, with: nil, inServerLibrary: library == .server, folder: folder?.rawID)
        }
    }

    /// A tile has no end of a row to stand New at.
    private func subtitle(_ item: DulcetReaderItem) -> String {
        let line = item.kind == .playlistFolder ? item.playlistCount.map { DulcetStrings.readerCount(.playlists, $0) }
            : DulcetPlaylistPresentation.line(for: item, in: library)
        return [item.standing.isNew ? DulcetStrings.playlistIsNew : nil, line].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " \u{00B7} ")
    }

    private var sortMenu: some View {
        Menu(DulcetStrings.readerSortBy, systemImage: "arrow.up.arrow.down") {
            DulcetLibraryCategoryControls(category: library.playlistsCategory, offersArtist: false, menuPresentation: true, offersFilter: false)
        }
        .dulcetToolbarMenuTint()
        .accessibilityIdentifier("dulcet.library.\(library.playlistsCategory).sort")
    }

    private var emptyState: DulcetReaderEmptyState {
        DulcetReaderEmptyState(title: DulcetStrings.readerNoPlaylists,
                               hint: library == .myLibrary ? DulcetStrings.readerAddPlaylistsHint : nil,
                               systemImage: "music.note.list")
    }
}
#endif
