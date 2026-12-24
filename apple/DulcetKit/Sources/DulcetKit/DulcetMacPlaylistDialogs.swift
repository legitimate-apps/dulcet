#if os(macOS) || os(iOS)
import Observation
import SwiftUI

/// What the menu bar and the sidebar ask for a playlist whose page may not be open.
@MainActor
@Observable
final class DulcetMacPlaylistDialogState {
    /// The library the new playlist is made for, while its name is asked for.
    var namesNewIn: DulcetLibraryPlace?
    var renames: DulcetReaderItem?
    var addsSongsTo: DulcetProviderItemID?
}

/// The window's New Playlist, Rename and Add Songs, for the menu bar and the sidebar. A playlist's own
/// page asks its questions itself.
struct DulcetMacPlaylistDialogs: ViewModifier {
    let store: DulcetPresentationStore

    func body(content: Content) -> some View {
        let dialogs = store.playlistDialogs
        content
            .dulcetPlaylistNamePrompt(
                isPresented: Binding(get: { dialogs.namesNewIn != nil }, set: { if !$0 { dialogs.namesNewIn = nil } }),
                title: DulcetStrings.playlistNew, initial: "", confirm: DulcetStrings.playlistCreate
            ) { [library = dialogs.namesNewIn] name in create(named: name, in: library ?? .myLibrary) }
            .dulcetPlaylistNamePrompt(
                isPresented: Binding(get: { dialogs.renames != nil }, set: { if !$0 { dialogs.renames = nil } }),
                title: DulcetStrings.playlistRename, initial: dialogs.renames?.displayTitle ?? "",
                confirm: DulcetStrings.playlistRename
            ) { [renamed = dialogs.renames] name in
                guard let renamed else { return }
                store.librarySession?.playlists?.perform(.rename(playlistID: renamed.id.rawID, name: name))
            }
            .sheet(isPresented: Binding(get: { dialogs.addsSongsTo != nil }, set: { if !$0 { dialogs.addsSongsTo = nil } })) {
                if let playlist = dialogs.addsSongsTo {
                    DulcetPlaylistSongPicker(playlistID: playlist).environment(store)
                }
            }
    }

    /// Makes the playlist and opens it, as Music does, ready for its first songs.
    private func create(named name: String, in library: DulcetLibraryPlace) {
        guard let session = store.librarySession, let account = session.account?.providerInstanceID else { return }
        session.playlists?.perform(.create(name: name, songs: [], inServerLibrary: library == .server), showsResult: true) { result in
            guard result.record == .pending, let playlist = result.localID else { return }
            store.openLibraryRow(.playlist(DulcetProviderItemID(providerInstanceID: account, rawID: playlist)))
        }
    }
}
#endif
