#if os(macOS)
import SwiftUI

/// All Playlists on the Mac: their covers in a grid, as in Music.
struct DulcetMacPlaylistsPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var naming = false
    @State private var text = ""

    var body: some View {
        DulcetReaderScreen(query: .playlists, showsDestinationStatus: true) { model in
            DulcetReaderPage(title: DulcetStrings.playlistsAll) { width in
                DulcetReaderListBody(model: model, emptyState: emptyState) { window in
                    let found = DulcetMacTypedWords(text).find(in: window.items)
                    if found.isEmpty, !window.items.isEmpty {
                        DulcetMacNothingFound()
                    } else {
                        DulcetArtworkGrid(items: found, width: width) { item, _, size in
                            DulcetReaderTile(item: item, width: size, titleLineLimit: 2)
                        }
                    }
                }
            }
            .dulcetMacFind($text, title: DulcetStrings.findInPlaylists)
            .toolbar {
                if store.playlistEditor != nil {
                    ToolbarItem(placement: .primaryAction) {
                        Button(DulcetStrings.playlistNewEllipsis, systemImage: "plus") { naming = true }
                            .help(DulcetStrings.playlistNewEllipsis)
                            .accessibilityIdentifier("dulcet.playlists.new")
                    }
                }
                ToolbarItem(placement: .primaryAction) { sortMenu.disabled(model.window?.items.isEmpty != false) }
            }
        }
        .dulcetPlaylistNamePrompt(isPresented: $naming, title: DulcetStrings.playlistNew, initial: "",
                                  confirm: DulcetStrings.playlistCreate) { name in
            store.playlistEditor?.createPlaylist(named: name, with: nil)
        }
    }

    private var sortMenu: some View {
        Menu(DulcetStrings.readerSortBy, systemImage: "arrow.up.arrow.down") {
            DulcetLibraryCategoryControls(category: "playlists", offersArtist: false, menuPresentation: true, offersFilter: false)
        }
        .dulcetToolbarMenuTint()
        .accessibilityIdentifier("dulcet.library.playlists.sort")
    }

    private var emptyState: DulcetReaderEmptyState {
        DulcetReaderEmptyState(title: DulcetStrings.readerNoPlaylists, hint: DulcetStrings.readerAddPlaylistsHint,
                               systemImage: "music.note.list")
    }
}
#endif
