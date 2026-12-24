#if os(macOS)
import SwiftUI

/// Playlists on the Mac: their covers in a grid, as in Music.
struct DulcetMacPlaylistsPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let library: DulcetLibraryPlace
    @State private var naming = false
    @State private var text = ""

    var body: some View {
        DulcetReaderScreen(query: .playlistsIn(library), showsDestinationStatus: true) { model in
            DulcetReaderPage(title: DulcetStrings.readerPlaylists) { width in
                if library == .myLibrary, text.isEmpty { DulcetPlaylistIdeasShelf(width: width) }
                DulcetReaderListBody(model: model, emptyState: emptyState) { window in
                    let found = DulcetMacTypedWords(text).find(in: window.items)
                    if found.isEmpty, !window.items.isEmpty {
                        DulcetMacNothingFound()
                    } else {
                        DulcetArtworkGrid(items: found, width: width) { item, _, size in
                            DulcetReaderTile(item: item, width: size, subtitle: DulcetPlaylistPresentation.line(for: item, in: library),
                                             titleLineLimit: 2, showsLibraryButtonOnCover: library == .server)
                        }
                    }
                }
            }
            .dulcetMacFind($text, title: DulcetStrings.findInPlaylists)
            .dulcetPageBarItem(.action, isShown: store.offersNewPlaylist(in: library)) {
                Button(DulcetStrings.playlistNewEllipsis, systemImage: "plus") { naming = true }
                    .help(DulcetStrings.playlistNewEllipsis)
                    .accessibilityIdentifier("dulcet.playlists.new")
            }
            .dulcetPageBarItem(.sort) { sortMenu.disabled(model.window?.items.isEmpty != false) }
        }
        .dulcetPlaylistNamePrompt(isPresented: $naming, title: DulcetStrings.playlistNew, initial: "",
                                  confirm: DulcetStrings.playlistCreate) { name in
            store.playlistEditor?.createPlaylist(named: name, with: nil, inServerLibrary: library == .server)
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
                               hint: library == .myLibrary ? DulcetStrings.readerAddPlaylistsHint : nil,
                               systemImage: "music.note.list")
    }
}
#endif
