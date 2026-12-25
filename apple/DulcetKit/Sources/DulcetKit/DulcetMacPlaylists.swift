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
                        DulcetArtworkGrid(items: tiles, width: width) { tile, _, size in
                            DulcetReaderTile(item: tile.item, width: size, subtitle: tile.coverLine(in: library),
                                             titleLineLimit: 2, showsLibraryButtonOnCover: library == .server)
                                .dulcetReaderRow(tile.place, in: model)
                                .dulcetTakesPlaylists(into: tile.item, store: store)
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

    private var sortMenu: some View {
        Menu(DulcetStrings.readerSortBy, systemImage: "arrow.up.arrow.down") {
            DulcetLibraryCategoryControls(category: library.playlistsCategory, offersArtist: false, menuPresentation: true, offersFilter: false)
        }
        .dulcetToolbarMenuTint()
        .accessibilityIdentifier("dulcet.library.\(library.playlistsCategory).sort")
    }

    private var emptyState: DulcetReaderEmptyState {
        DulcetReaderEmptyState(title: DulcetStrings.readerNoPlaylists,
                               hint: nil,
                               systemImage: "music.note.list")
    }
}
#endif
