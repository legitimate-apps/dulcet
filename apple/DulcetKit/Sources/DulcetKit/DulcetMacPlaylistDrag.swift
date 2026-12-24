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

    static func provider(for addition: DulcetPlaylistAddition?) -> NSItemProvider {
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

    /// A playlist or a folder on its way into another folder.
    static let placeType = NSPasteboard.PasteboardType("com.legitimateapps.dulcet.playlist-place")
    private static var moved: DulcetReaderItem?

    static func moved(on pasteboard: NSPasteboard) -> DulcetReaderItem? {
        pasteboard.availableType(from: [placeType]) == nil ? nil : moved
    }

    static func pasteboardItem(moving item: DulcetReaderItem) -> NSPasteboardItem {
        moved = item
        let pasted = NSPasteboardItem()
        pasted.setData(marker, forType: placeType)
        return pasted
    }

    static func provider(moving item: DulcetReaderItem?) -> NSItemProvider {
        moved = item
        let provider = NSItemProvider()
        guard item != nil else { return provider }
        provider.registerDataRepresentation(forTypeIdentifier: placeType.rawValue, visibility: .all) { completion in
            completion(marker, nil)
            return nil
        }
        return provider
    }

    /// What is dragged can go into `folder`.
    static func canMove(into folder: String?, of tree: DulcetPlaylistFolderTree?) -> DulcetReaderItem? {
        moved.flatMap { tree?.takes($0, into: folder) == true ? $0 : nil }
    }
}

private struct DulcetMacFolderDrop: ViewModifier {
    let folder: DulcetReaderItem
    let store: DulcetPresentationStore
    @State private var isOver = false

    func body(content: Content) -> some View {
        content.overlay {
            ZStack {
                if isOver {
                    RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous)
                        .strokeBorder(.tint, lineWidth: DulcetMetrics.dropOutlineWidth)
                        .padding(-DulcetSpacing.xs)
                }
                DulcetMacFolderDropArea(folder: folder.id.rawID, folders: store.librarySession?.playlistFolders, isOver: $isOver)
            }
        }
    }
}

/// SwiftUI's own drop takes only types the app declares in its Info.plist, and this one never leaves the app.
private struct DulcetMacFolderDropArea: NSViewRepresentable {
    let folder: String
    let folders: DulcetPlaylistFolders?
    @Binding var isOver: Bool

    func makeNSView(context: Context) -> Area { Area(area: self) }
    func updateNSView(_ view: Area, context: Context) { view.area = self }

    final class Area: NSView {
        var area: DulcetMacFolderDropArea

        init(area: DulcetMacFolderDropArea) {
            self.area = area
            super.init(frame: .zero)
            registerForDraggedTypes([DulcetMacPlaylistDrag.placeType])
        }

        @available(*, unavailable) required init?(coder: NSCoder) { nil }

        /// Clicks are the tile's.
        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        override func draggingEntered(_ sender: any NSDraggingInfo) -> NSDragOperation {
            area.isOver = DulcetMacPlaylistDrag.canMove(into: area.folder, of: area.folders?.tree) != nil
            return area.isOver ? .move : []
        }

        override func draggingExited(_ sender: (any NSDraggingInfo)?) { area.isOver = false }
        override func draggingEnded(_ sender: any NSDraggingInfo) { area.isOver = false }

        override func performDragOperation(_ sender: any NSDraggingInfo) -> Bool {
            guard let item = DulcetMacPlaylistDrag.canMove(into: area.folder, of: area.folders?.tree) else { return false }
            area.folders?.put(item, into: area.folder)
            return true
        }
    }
}

extension View {
    /// Lets a playlist of the person's library, or one of their folders, be dragged into a folder.
    func dulcetMacPlaylistMoveSource(store: DulcetPresentationStore, item: DulcetReaderItem) -> some View {
        onDrag {
            let isMovable = store.librarySession?.playlistFolders?.tree != nil && store.isSessionItem(item.id)
                && (item.kind == .playlistFolder || item.standing.inMyLibrary)
            return DulcetMacPlaylistDrag.provider(moving: isMovable ? item : nil)
        } preview: {
            DulcetQueueDragPreview(store: store, artwork: item.covers.first ?? item.artwork, title: item.displayTitle, refused: false)
        }
    }

    /// Lets what is dragged be dropped on a folder's tile.
    @ViewBuilder func dulcetTakesPlaylists(into item: DulcetReaderItem, store: DulcetPresentationStore) -> some View {
        if item.kind == .playlistFolder { modifier(DulcetMacFolderDrop(folder: item, store: store)) } else { self }
    }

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
