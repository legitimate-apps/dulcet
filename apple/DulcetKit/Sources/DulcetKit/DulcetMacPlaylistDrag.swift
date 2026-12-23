#if os(macOS)
import AppKit
import SwiftUI

/// Songs or an album on their way to a playlist in the sidebar. The drag carries only its kind: what is
/// dragged stays in this process, so nothing about the library is on the shared drag pasteboard and a
/// drop from another app holds nothing.
@MainActor
enum DulcetMacPlaylistDrag {
    static let type = NSPasteboard.PasteboardType("com.legitimateapps.dulcet.playlist-addition")
    private(set) static var addition: DulcetPlaylistAddition?

    static func begin(_ addition: DulcetPlaylistAddition?) { self.addition = addition }

    /// What a drop from this drag adds, or nil for a drag of anything else.
    static func addition(on pasteboard: NSPasteboard) -> DulcetPlaylistAddition? {
        pasteboard.availableType(from: [type]) == nil ? nil : addition
    }

    static func pasteboardItem() -> NSPasteboardItem {
        let item = NSPasteboardItem()
        item.setData(marker, forType: type)
        return item
    }

    fileprivate static func provider(for addition: DulcetPlaylistAddition?) -> NSItemProvider {
        begin(addition)
        let provider = NSItemProvider()
        guard addition != nil else { return provider }
        provider.registerDataRepresentation(forTypeIdentifier: type.rawValue, visibility: .all) { completion in
            completion(marker, nil)
            return nil
        }
        return provider
    }

    nonisolated private static let marker = Data([1])
}

extension View {
    /// Lets a song or an album be dragged onto a playlist in the sidebar, where its menu has Add to Playlist.
    func dulcetMacPlaylistDragSource(
        store: DulcetPresentationStore, id: DulcetProviderItemID, artwork: DulcetArtwork, addition: DulcetPlaylistAddition
    ) -> some View {
        onDrag {
            DulcetMacPlaylistDrag.provider(for: store.playlistEditor != nil && store.isSessionItem(id) ? addition : nil)
        } preview: {
            DulcetQueueDragPreview(store: store, artwork: artwork, title: addition.title, refused: false)
        }
    }
}
#endif
