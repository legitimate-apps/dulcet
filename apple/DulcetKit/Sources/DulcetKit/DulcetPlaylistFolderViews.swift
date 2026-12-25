import SwiftUI

/// A folder's picture: the covers of up to four playlists in it, as on a folder of apps. As small as in a sidebar it is
/// the folder alone.
struct DulcetPlaylistFolderArtwork: View {
    let covers: [DulcetArtwork]
    let size: CGFloat

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
        Group {
            if size < DulcetMetrics.denseRowArtworkSize {
                Image(systemName: "folder")
            } else {
                shape.fill(.quaternary).overlay {
                    if covers.isEmpty {
                        Image(systemName: "folder")
                            .font(.system(size: size * DulcetMetrics.folderSymbolShare))
                            .dulcetForeground(.secondaryTextOnWindow)
                    } else {
                        let gap = size * DulcetMetrics.folderGapShare
                        let cover = (size - 3 * gap) / 2
                        LazyVGrid(columns: [GridItem(.fixed(cover), spacing: gap), GridItem(.fixed(cover), spacing: gap)], alignment: .leading, spacing: gap) {
                            ForEach(Array(covers.prefix(4).enumerated()), id: \.offset) { DulcetArtworkView(artwork: $1, size: cover) }
                        }
                        .padding(gap)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                    }
                }
                .clipShape(shape)
            }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }
}

/// One row or tile on a page of playlists, and its place in the whole list, which a folder has none in.
struct DulcetPlaylistsPageItem: Identifiable {
    let item: DulcetReaderItem
    let place: Int?
    var id: DulcetProviderItemID { item.id }

    /// What a page lists of `window`: what is in `folder`, or `found` out of all folders where something was typed.
    @MainActor
    static func all(in window: DulcetLibraryWindow, folder: DulcetProviderItemID?, found: [DulcetReaderItem]? = nil, store: DulcetPresentationStore) -> [Self] {
        let places = Dictionary(window.items.enumerated().map { ($1.id, $0) }, uniquingKeysWith: { first, _ in first })
        let items = found ?? window.playlists(in: folder?.rawID, on: store.librarySession?.account?.providerInstanceID)
        return items.map { Self(item: $0, place: places[$0.id]) }
    }

    /// The line under its cover, where there is no end of a row to stand New at.
    func coverLine(in library: DulcetLibraryPlace) -> String {
        let line = item.kind == .playlistFolder ? item.playlistCount.map { DulcetStrings.readerCount(.playlists, $0) }
            : DulcetPlaylistPresentation.line(for: item, in: library)
        return [item.standing.isNew ? DulcetStrings.playlistIsNew : nil, line].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " \u{00B7} ")
    }
}

extension View {
    /// ``dulcetReaderRow(_:in:)`` for a row that may not be one of the list's own.
    @ViewBuilder func dulcetReaderRow(_ place: Int?, in model: DulcetLibraryWindowModel) -> some View {
        if let place { dulcetReaderRow(place, in: model) } else { self }
    }

    /// A folder's page closes when the folder is gone, deleted here or on another device.
    func dulcetLeavesDeletedFolder(_ folder: DulcetProviderItemID?, in window: DulcetLibraryWindow?, store: DulcetPresentationStore) -> some View {
        let isGone = if let folder, let window, window.freshness != .loading { window.playlistFolders?.folder(folder.rawID) == nil } else { false }
        return onChange(of: isGone, initial: true) { _, isGone in
            guard isGone, let folder, store.readerPath.last == .playlistFolder(folder) else { return }
            store.popReader(to: Array(store.readerPath.dropLast()))
        }
    }
}

/// An empty folder's page.
struct DulcetEmptyPlaylistFolder: View {
    let newPlaylist: (() -> Void)?

    var body: some View {
        DulcetStateMessage(symbol: "folder", title: DulcetStrings.folderEmpty, message: nil,
                           action: newPlaylist.map { DulcetStateAction(DulcetStrings.playlistNew, handler: $0) })
            .embeddedInScrollingPage()
#if os(tvOS)
            .focusable()
#endif
    }
}

#if os(macOS) || os(iOS)
/// + on a page of playlists: a new one, one with rules, and a new folder, where the server keeps these.
struct DulcetNewPlaylistControl: View {
    @Environment(DulcetPresentationStore.self) private var store
    let library: DulcetLibraryPlace
    let folder: DulcetProviderItemID?
    let newPlaylist: () -> Void

    var body: some View {
        let offersFolders = library == .myLibrary && store.librarySession?.playlistFolders?.tree != nil
        if offersFolders || store.offersSmartPlaylists(in: library) {
            Menu(DulcetStrings.playlistNew, systemImage: "plus") {
                Button(DulcetStrings.playlistNewEllipsis, systemImage: "music.note.list", action: newPlaylist)
                    .accessibilityIdentifier("dulcet.playlists.menu.playlist")
                DulcetNewSmartPlaylistButton(store: store, library: library, folder: folder?.rawID)
                if offersFolders {
                    Button(DulcetStrings.folderNewEllipsis, systemImage: "folder.badge.plus") {
                        store.playlistDialogs.namesNewFolder = .init(parent: folder?.rawID)
                    }
                    .accessibilityIdentifier("dulcet.playlists.menu.folder")
                }
            }
#if os(macOS)
            .menuIndicator(.hidden)
#endif
        } else {
            Button(DulcetStrings.playlistNew, systemImage: "plus", action: newPlaylist)
        }
    }
}

/// Where a playlist of the person's library, or one of their folders, goes.
struct DulcetMoveToFolderMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem

    var body: some View {
        let isFolder = item.kind == .playlistFolder
        if let folders = store.librarySession?.playlistFolders, let tree = folders.tree, store.isSessionItem(item.id), isFolder || item.standing.inMyLibrary {
            let now = tree.place(of: item)
            let choices = tree.fromTheTop.filter { $0.id == now || tree.takes(item, into: $0.id) }
            if !isFolder || !choices.isEmpty {
                Menu(DulcetStrings.folderMove, systemImage: "folder") {
                    ForEach(choices) { folder in
                        let path = tree.path(to: folder.id).map(\.name).joined(separator: " \u{203A} ")
                        Toggle(path,
                               isOn: Binding(get: { folder.id == now }, set: { _ in folders.put(item, into: folder.id) }))
                    }
                    if let current = tree.folder(now) {
                        Button(DulcetStrings.folderRemove(current.name), systemImage: "folder.badge.minus") { folders.put(item, into: nil) }
                    }
                    if !isFolder {
                        Section {
                            Button(DulcetStrings.folderNewEllipsis, systemImage: "folder.badge.plus") {
                                store.playlistDialogs.namesNewFolder = .init(parent: now, playlists: [item.id.rawID])
                            }
                        }
                    }
                }
                .accessibilityIdentifier("dulcet.playlist.folder")
            }
        }
    }
}

/// The menu of a folder, on its row and its page.
struct DulcetPlaylistFolderMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    /// Its page has + for these.
    var offersNew = true

    var body: some View {
        let dialogs = store.playlistDialogs
        if offersNew {
            Section {
                if store.offersNewPlaylist(in: .myLibrary) {
                    Button(DulcetStrings.playlistNewEllipsis, systemImage: "plus") {
                        dialogs.newPlaylistFolder = item.id.rawID
                        dialogs.namesNewIn = .myLibrary
                    }
                }
                DulcetNewSmartPlaylistButton(store: store, library: .myLibrary, folder: item.id.rawID)
                Button(DulcetStrings.folderNewEllipsis, systemImage: "folder.badge.plus") { dialogs.namesNewFolder = .init(parent: item.id.rawID) }
            }
        }
        Section {
            Button(DulcetStrings.playlistRenameEllipsis, systemImage: "character.cursor.ibeam") { dialogs.renamesFolder = item }
                .accessibilityIdentifier("dulcet.folder.rename")
            DulcetMoveToFolderMenu(item: item)
        }
        Section {
            Button(DulcetStrings.folderDelete, systemImage: "trash", role: .destructive) { store.askToDelete(folder: item) }
                .accessibilityIdentifier("dulcet.folder.delete")
        }
    }
}

/// More on a folder's page.
struct DulcetPlaylistFolderMenu: View {
    let folder: DulcetProviderItemID
    let window: DulcetLibraryWindow?

    var body: some View {
        if let named = window?.playlistFolders?.folder(folder.rawID),
           let item = DulcetReaderItem(folder: named, holding: [], on: folder.providerInstanceID) {
            Menu(DulcetStrings.more, systemImage: "ellipsis") {
#if os(iOS)
                Menu(DulcetStrings.readerSortBy, systemImage: "arrow.up.arrow.down") {
                    DulcetLibraryCategoryControls(category: DulcetLibraryPlace.myLibrary.playlistsCategory, offersArtist: false,
                                                  menuPresentation: true, offersFilter: false)
                }
#endif
                DulcetPlaylistFolderMenuItems(item: item, offersNew: false)
            }
            .dulcetToolbarMenuTint()
            .accessibilityLabel(DulcetStrings.more)
            .accessibilityIdentifier("dulcet.folder.more")
        }
    }
}

extension DulcetPresentationStore {
    /// An empty folder goes at once.
    func askToDelete(folder item: DulcetReaderItem) {
        guard let folders = librarySession?.playlistFolders, let tree = folders.tree else { return }
        if tree.folders(in: item.id.rawID).isEmpty, !tree.places.values.contains(item.id.rawID) { folders.delete(item.id.rawID) }
        else { playlistDialogs.deletesFolder = item }
    }
}
#endif
