#if os(macOS)
import AppKit
import SwiftUI

/// The rows chosen in the queue, and what a chosen one stands on.
struct DulcetMacQueueChoice {
    var rows: Set<DulcetQueueEntryID> = []
    var hasKeyboard = false

    func surface(of row: DulcetQueueEntryID) -> DulcetTrackRowSurface {
        !rows.contains(row) ? .window : hasKeyboard ? .selection : .unfocusedSelection
    }
}

/// The menu of the songs chosen in the queue: leaving the queue first, as in Music's Playing Next.
struct DulcetMacQueueMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    let entries: [DulcetQueueEntry]
    /// Songs already played can only be played again.
    let removes: Bool
    let onEdit: (DulcetQueueEditIntent) -> Void

    var body: some View {
        if removes {
            Section {
                Button(DulcetQueueStrings.removeFromQueue, systemImage: "minus.circle") {
                    DulcetHaptic.remove.play()
                    entries.forEach { onEdit(.remove($0.id)) }
                }
            }
            .dulcetMenuGlyphs()
        }
        if let entry = entries.first, entries.count == 1 {
            DulcetTrackMenuItems(
                track: entry.track.replacingDownloadState(store.downloadState(for: entry.track)),
                onPlay: { onEdit(.jump(entry.id)) }, queueAddition: nil, offersAlbum: true, publishedRating: nil,
                onDownload: store.downloadAction(for: entry.track), onNavigate: {}
            )
        } else {
            DulcetMacSongsPlaylistMenuItem(tracks: entries.map(\.track))
                .dulcetMenuGlyphs()
        }
    }
}

/// Add to Playlist… for several songs at once.
struct DulcetMacSongsPlaylistMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    let tracks: [DulcetTrack]

    var body: some View {
        if let editor = store.playlistEditor, tracks.allSatisfy({ store.isSessionItem($0.id) }) {
            Button(DulcetStrings.playlistAddToEllipsis, systemImage: "text.badge.plus") {
                editor.addition = .songs(tracks.map(\.id.rawID), title: DulcetStrings.trackCount(tracks.count))
            }
        }
    }
}

/// Leaves the fill of the chosen rows to the rows, so a list here looks like every other list of songs.
struct DulcetMacListKeepsOwnFill: NSViewRepresentable {
    func makeNSView(context: Context) -> Finder { Finder() }
    func updateNSView(_ view: Finder, context: Context) { view.find() }

    final class Finder: NSView {
        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            find()
        }

        /// The list's table is built beside this view, in the same turn or the next.
        func find() {
            Task { [weak self] in
                for _ in 0..<20 {
                    guard let self, self.window != nil else { return }
                    if let table = self.tableBeside() {
                        if table.selectionHighlightStyle != .none { table.selectionHighlightStyle = .none }
                        return
                    }
                    try? await Task.sleep(for: .milliseconds(20))
                }
            }
        }

        private func tableBeside() -> NSTableView? {
            let place = convert(bounds, to: nil)
            var parent = superview
            while let view = parent {
                if let table = Self.table(in: view, at: place) { return table }
                parent = view.superview
            }
            return nil
        }

        private static func table(in view: NSView, at place: NSRect) -> NSTableView? {
            if let table = view as? NSTableView {
                let frame = (table.enclosingScrollView ?? table).convert((table.enclosingScrollView ?? table).bounds, to: nil)
                return frame.intersects(place) ? table : nil
            }
            for child in view.subviews {
                if let table = table(in: child, at: place) { return table }
            }
            return nil
        }
    }
}
#endif
