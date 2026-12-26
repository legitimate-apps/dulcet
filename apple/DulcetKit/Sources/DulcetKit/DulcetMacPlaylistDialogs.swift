#if os(macOS) || os(iOS)
import Observation
import SwiftUI

/// What the menu bar and the sidebar ask for a playlist whose page may not be open.
@MainActor
@Observable
final class DulcetMacPlaylistDialogState {
    /// The library the new playlist is made for, while its name is asked for.
    var namesNewIn: DulcetLibraryPlace?
    /// The folder it goes into.
    var newPlaylistFolder: String?
    var renames: DulcetReaderItem?
    var addsSongsTo: DulcetProviderItemID?
    /// The folder a new one is made in, and the playlists that go into it.
    struct NewFolder { var parent: String?; var playlists: [String] = [] }
    var namesNewFolder: NewFolder?
    var renamesFolder: DulcetReaderItem?
    var deletesFolder: DulcetReaderItem?
    /// The rules of a playlist, or of a new one.
    var smart: DulcetSmartPlaylistSubject?
}

/// The window's New Playlist, Rename and Add Songs, for the menu bar and the sidebar. A playlist's own
/// page asks its questions itself.
struct DulcetMacPlaylistDialogs: ViewModifier {
    let store: DulcetPresentationStore

    func body(content: Content) -> some View {
        let dialogs = store.playlistDialogs
        content
            .dulcetPlaylistNamePrompt(
                isPresented: Binding(get: { dialogs.namesNewIn != nil }, set: { if !$0 { dialogs.namesNewIn = nil; dialogs.newPlaylistFolder = nil } }),
                title: DulcetStrings.playlistNew, initial: "", confirm: DulcetStrings.playlistCreate
            ) { [library = dialogs.namesNewIn, folder = dialogs.newPlaylistFolder] name in
                guard store.playlistDialogs === dialogs, let library else { return }
                create(named: name, in: library, folder: folder)
            }
            .dulcetPlaylistNamePrompt(
                isPresented: Binding(get: { dialogs.renames != nil }, set: { if !$0 { dialogs.renames = nil } }),
                title: DulcetStrings.playlistRename, initial: dialogs.renames?.displayTitle ?? "",
                confirm: DulcetStrings.playlistRename
            ) { [renamed = dialogs.renames] name in
                guard store.playlistDialogs === dialogs, let renamed, store.isSessionItem(renamed.id) else { return }
                store.librarySession?.playlists?.perform(.rename(playlistID: renamed.id.rawID, name: name))
            }
            .sheet(isPresented: Binding(get: { dialogs.addsSongsTo != nil }, set: { if !$0 { dialogs.addsSongsTo = nil } })) {
                if let playlist = dialogs.addsSongsTo, store.isSessionItem(playlist) {
                    DulcetPlaylistSongPicker(playlistID: playlist).environment(store)
                }
            }
            .dulcetPlaylistNamePrompt(
                isPresented: Binding(get: { dialogs.namesNewFolder != nil }, set: { if !$0 { dialogs.namesNewFolder = nil } }),
                title: DulcetStrings.folderNew, field: DulcetStrings.folderName, initial: "", confirm: DulcetStrings.playlistCreate
            ) { [new = dialogs.namesNewFolder] name in
                guard store.playlistDialogs === dialogs, let new else { return }
                store.librarySession?.playlistFolders?.create(name, in: new.parent, holding: new.playlists)
            }
            .dulcetPlaylistNamePrompt(
                isPresented: Binding(get: { dialogs.renamesFolder != nil }, set: { if !$0 { dialogs.renamesFolder = nil } }),
                title: DulcetStrings.playlistRename, field: DulcetStrings.folderName, initial: dialogs.renamesFolder?.displayTitle ?? "",
                confirm: DulcetStrings.playlistRename
            ) { [renamed = dialogs.renamesFolder] name in
                guard store.playlistDialogs === dialogs, let renamed, store.isSessionItem(renamed.id) else { return }
                store.librarySession?.playlistFolders?.rename(renamed.id.rawID, to: name)
            }
            .alert(DulcetStrings.folderDeleteQuestion(dialogs.deletesFolder?.displayTitle ?? String()),
                   isPresented: Binding(get: { dialogs.deletesFolder != nil }, set: { if !$0 { dialogs.deletesFolder = nil } }),
                   presenting: dialogs.deletesFolder) { folder in
                Button(DulcetStrings.folderDelete, role: .destructive) {
                    guard store.playlistDialogs === dialogs, store.isSessionItem(folder.id) else { return }
                    store.librarySession?.playlistFolders?.delete(folder.id.rawID)
                }
                    .accessibilityIdentifier("dulcet.folder.delete.confirm")
                Button(DulcetStrings.playlistCancel, role: .cancel) {}
            } message: { _ in
                Text(DulcetStrings.folderDeleteKeeps)
            }
            .sheet(item: Binding(get: { dialogs.smart }, set: { dialogs.smart = $0 })) { subject in
                if store.playlistDialogs === dialogs, let smart = store.librarySession?.smartPlaylists,
                   subject.playlist.map({ store.isSessionItem($0.id) }) ?? true {
                    DulcetSmartPlaylistSheet(smart: smart, subject: subject).environment(store)
                }
            }
    }

    /// Makes the playlist and opens it, as Music does, ready for its first songs.
    private func create(named name: String, in library: DulcetLibraryPlace, folder: String?) {
        guard let session = store.librarySession, let account = session.account?.providerInstanceID else { return }
        session.playlists?.perform(.create(name: name, songs: [], inServerLibrary: library == .server), showsResult: true) { result in
            guard session.account?.providerInstanceID == account, result.record == .pending, let playlist = result.localID else { return }
            if let folder { session.playlistFolders?.put(newPlaylist: playlist, into: folder) }
            store.openNewPlaylist(DulcetProviderItemID(providerInstanceID: account, rawID: playlist))
        }
    }
}

extension DulcetPresentationStore {
    /// In the sidebar's row where it lists the library, otherwise on top of the page it was made on.
    func openNewPlaylist(_ id: DulcetProviderItemID) {
        if sidebarListsLibrary { openLibraryRow(.playlist(id)) } else { pushReaderPage(.playlist(id)) }
    }
}
#endif
