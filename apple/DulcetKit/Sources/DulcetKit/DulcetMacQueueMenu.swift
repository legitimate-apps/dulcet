#if os(macOS)
import AppKit
import SwiftUI

/// The rows chosen in the queue, and what a chosen one stands on.
struct DulcetMacQueueChoice {
    var rows: Set<DulcetQueueEntryID> = []
    var hasKeyboard = false

    func menuEntries(for entry: DulcetQueueEntry, in model: DulcetUpNextModel) -> [DulcetQueueEntry] {
        guard rows.count > 1, rows.contains(entry.id) else { return [entry] }
        return (model.upcoming + model.autoplay).filter { rows.contains($0.id) }
    }

    func surface(of row: DulcetQueueEntryID) -> DulcetTrackRowSurface {
        !rows.contains(row) ? .window : hasKeyboard ? .selection : .unfocusedSelection
    }
}

extension EnvironmentValues {
    /// Brings the library window forward for pages and sheets opened from Mini Player.
    @Entry var dulcetShowsLibrary: @MainActor () -> Void = {}
}

/// The menu of the songs chosen in the queue: leaving the queue first, as in Music's Playing Next.
struct DulcetMacQueueMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dulcetShowsLibrary) private var showsLibrary
    let entries: [DulcetQueueEntry]
    /// Songs already played can only be played again.
    let removes: Bool
    let onEdit: (DulcetQueueEditIntent) -> Void

    var body: some View {
        if removes {
            Section {
                Button(DulcetQueueStrings.removeFromQueue, systemImage: "minus.circle") {
                    DulcetHaptic.remove.play()
                    onEdit(.removeEntries(entries.map(\.id)))
                }
            }
            .dulcetMenuGlyphs()
        }
        if let entry = entries.first, entries.count == 1 {
            DulcetTrackMenuItems(
                track: entry.track.replacingDownloadState(store.downloadState(for: entry.track)),
                onPlay: { onEdit(.jump(entry.id)) }, queueAddition: nil, offersAlbum: true, publishedRating: nil,
                onDownload: store.downloadAction(for: entry.track), onNavigate: { showsLibrary() }
            )
        } else {
            DulcetMacSongsPlaylistMenuItem(songs: entries.map(\.track.id))
                .dulcetMenuGlyphs()
        }
    }
}

/// Add to Playlist… for several songs at once.
struct DulcetMacSongsPlaylistMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dulcetShowsLibrary) private var showsLibrary
    let songs: [DulcetProviderItemID]
    /// A service's songs are in no library, and a playlist holds the library's.
    private var areTheServers: Bool { songs.allSatisfy { !$0.rawID.hasPrefix("svc-") && store.isSessionItem($0) } }

    var body: some View {
        if let editor = store.playlistEditor, areTheServers {
            Button(DulcetStrings.playlistAddToEllipsis, systemImage: "text.badge.plus") {
                showsLibrary()
                editor.addition = .songs(songs.map(\.rawID), title: DulcetStrings.trackCount(songs.count))
            }
        }
    }
}
#endif
