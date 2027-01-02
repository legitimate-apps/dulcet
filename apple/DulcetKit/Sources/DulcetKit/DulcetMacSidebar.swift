import SwiftUI

#if os(macOS)
/// The Mac window's sidebar: the places, then My Library with the person's pins, then Server Library, each
/// with its playlists by name.
struct DulcetMacSidebar: View {
    @Bindable var store: DulcetPresentationStore
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ScaledMetric(relativeTo: .body) private var rowHeight = DulcetMetrics.macSidebarRowHeight
    @ScaledMetric(relativeTo: .headline) private var headingHeight = DulcetMetrics.macSidebarHeadingHeight
    @State private var playlists = DulcetLibraryWindowModel(query: .playlistsIn(.myLibrary))
    @State private var serverPlaylists = DulcetLibraryWindowModel(query: .playlistsIn(.server))
    @State private var pinned = DulcetLibraryWindowModel(query: .pinned)
    @State private var room: CGFloat = 0

    /// The column takes more room at the accessibility text sizes: at the default width the rows'
    /// labels wrapped inside words ("Li-brary").
    private var columnWidth: (min: CGFloat, ideal: CGFloat, max: CGFloat) {
        // Never wider than the smallest window can give it beside a page and an open panel.
        dynamicTypeSize.isAccessibilitySize ? (DulcetMetrics.sidebarMinWidth, 300, 560) : (DulcetMetrics.sidebarMinWidth, 232, 300)
    }

    private var content: DulcetMacSidebarContent {
        DulcetMacSidebarContent(store: store, playlists: playlists.window?.items ?? [], folders: playlists.window?.playlistFolders,
                                serverPlaylists: serverPlaylists.window?.items ?? [], pinned: pinned.window?.items ?? [])
    }

    /// The account and its pins: what decides what the lists read.
    private struct Source: Hashable {
        var generation: Int?
        var pins: Int?
    }

    var body: some View {
        let content = content
        VStack(spacing: 0) {
            DulcetMacSidebarOutline(
                sections: content.sections,
                selection: store.sidebarRow,
                collapsed: content.folded,
                rowHeight: rowHeight,
                headingHeight: headingHeight,
                onChoose: { row, byClick in
                    // As in Music, a click on Search is ready for typing.
                    if byClick, row == .destination(.search) { store.askForSearchFocus() }
                    store.chooseSidebarRow(row)
                },
                onCollapse: store.fold,
                onDrop: { addition, playlist in store.playlistEditor?.perform(addition.edit(into: playlist.id.rawID)) },
                folders: content.folders,
                onMove: { item, folder in store.librarySession?.playlistFolders?.put(item, into: folder) }
            ) { section, entry, isLit in
                Group {
                    if let entry {
                        DulcetMacSidebarLabel(entry: entry, count: entry.list == nil ? store.libraryCount(of: entry.id.row) : nil, isLit: isLit)
                    } else {
                        DulcetMacSidebarHeading(section: section)
                    }
                }
                .environment(store)
            }
            .ignoresSafeArea(.container, edges: .top)
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { room = $0 }
            DulcetSidebarServerStatus(store: store)
        }
        // Before the width: set after it, the column forgets its width and is 140 points (OBSERVED on macOS 26.7).
        .toolbar(removing: store.selectedDestination == .nowPlaying ? .sidebarToggle : nil)
        .navigationSplitViewColumnWidth(min: columnWidth.min, ideal: columnWidth.ideal, max: columnWidth.max)
        .onAppear {
            store.restoreSidebarRow()
        }
        .onChange(of: store.readerOwnsLibrary) { _, _ in store.restoreSidebarRow() }
        .onChange(of: store.sidebarRow) { _, row in store.rememberSidebarRow(row) }
        .onChange(of: Source(generation: store.librarySession?.readerGeneration,
                             pins: store.librarySession?.libraryDepthRevision), initial: true) { _, _ in read() }
        .onChange(of: Fit(room: room, library: store.librarySession?.myLibrary.availability, hasPlaylists: playlists.window.map { !$0.items.isEmpty || $0.freshness == .live } ?? false),
                  initial: true) { _, fit in foldToFit(fit) }
        .onChange(of: content.savedPlaylists) { before, now in
            store.leaveDeletedPlaylist(before: before, now: now)
        }
        .onDisappear {
            playlists.close()
            serverPlaylists.close()
            pinned.close()
        }
    }

    private struct Fit: Equatable {
        let room: CGFloat
        let library: DulcetMyLibraryAvailability?
        let hasPlaylists: Bool
    }

    /// Until the person folds or opens a list, the playlists are open only where they leave the server's
    /// library in sight. Settled once, when all of it is known.
    private func foldToFit(_ fit: Fit) {
        guard !store.hasFittedSidebar, !DulcetFoldedLists.isChosen else { return }
        guard fit.hasPlaylists, fit.room > 0, let library = fit.library, library != .unknown else { return }
        store.hasFittedSidebar = true
        store.foldedLists = content.foldedToFit(room: fit.room, rowHeight: rowHeight, headingHeight: headingHeight)
    }

    private func read() {
        guard let session = store.librarySession else { return }
        playlists.open(in: session)
        serverPlaylists.open(in: session)
        // The pins are read once for each window that opens on them.
        pinned.close()
        if !session.libraryDepth.pins.isEmpty { pinned.open(in: session) }
    }
}

#endif

// MARK: - What it lists

#if os(macOS) || os(iOS)
/// What the Mac's and the iPad's sidebars list.
struct DulcetMacSidebarContent {
    var hasLibrary = true
    /// The server keeps a library of the person's own, so there are two: theirs and all of the server's.
    var hasMyLibrary = false
    /// Server Library has playlists of its own.
    var hasServerPlaylists = false
    var offersDownloads = false
    var offersWishlist = false
    var playlists: [DulcetReaderItem] = []
    /// What the person sorts their playlists into; nil where the server keeps no folders.
    var folders: DulcetPlaylistFolderTree?
    /// The account its folders are on.
    var account: String?
    var serverPlaylists: [DulcetReaderItem] = []
    var pinned: [DulcetReaderItem] = []
    /// The lists that are folded, a folder until it is opened here.
    var folded: Set<DulcetMacSidebarSection.ID> = []

    @MainActor init(store: DulcetPresentationStore, playlists: [DulcetReaderItem], folders: DulcetPlaylistFolderTree? = nil,
                    serverPlaylists: [DulcetReaderItem], pinned: [DulcetReaderItem]) {
        let session = store.librarySession
        hasLibrary = store.readerOwnsLibrary
        hasMyLibrary = store.myLibraryAvailable
        hasServerPlaylists = store.hasServerPlaylists
        offersDownloads = store.downloadsEnabled
        offersWishlist = store.hasRequests
        // A list read for one account is never shown under another.
        let account = session?.account?.providerInstanceID
        self.playlists = playlists.filter { $0.id.providerInstanceID == account }
        self.folders = folders
        self.account = account
        folded = store.foldedLists.union((folders?.folders ?? []).map { .folder($0.id) }.filter(store.isFolded))
        self.serverPlaylists = serverPlaylists.filter { $0.id.providerInstanceID == account }
        self.pinned = session?.libraryDepth.pins.isEmpty == false
            ? pinned.filter { $0.id.providerInstanceID == account } : []
    }

    init(hasLibrary: Bool = true, hasMyLibrary: Bool = false, hasServerPlaylists: Bool = false, offersDownloads: Bool = false, offersWishlist: Bool = false,
         playlists: [DulcetReaderItem] = [], folders: DulcetPlaylistFolderTree? = nil, serverPlaylists: [DulcetReaderItem] = [], pinned: [DulcetReaderItem] = []) {
        self.folders = folders
        self.hasLibrary = hasLibrary
        self.hasMyLibrary = hasMyLibrary
        self.hasServerPlaylists = hasServerPlaylists
        self.offersDownloads = offersDownloads
        self.offersWishlist = offersWishlist
        self.playlists = playlists
        self.serverPlaylists = serverPlaylists
        self.pinned = pinned
    }

    var sections: [DulcetMacSidebarSection] {
        let places: [DulcetSidebarDestination] = [.search, .listenNow, .browse, .radio]
        guard hasLibrary else {
            return [.init(id: .places, entries: (places + [.library]).map(Self.place))]
        }
        var sections = [
            DulcetMacSidebarSection(id: .places, entries: places.map(Self.place)),
        ]
        sections.append(.init(
            id: .library, title: hasMyLibrary ? DulcetLibraryPlace.myLibrary.title : DulcetStrings.library,
            entries: libraryRoutes.map { Self.page($0, in: .library) }
                + pinned.compactMap { Self.item($0, in: .pinned) }
                + [Self.row(Self.playlistsRoute, in: .library, over: playlists, sortedInto: folders, on: account, as: .playlists)]
        ))
        if hasMyLibrary {
            sections.append(.init(
                id: .server, title: DulcetLibraryPlace.server.title,
                entries: serverRoutes.map { Self.page($0, in: .server) }
                    + (hasServerPlaylists ? [Self.row(Self.serverPlaylistsRoute, in: .server, over: serverPlaylists, as: .serverPlaylists)] : [])
            ))
        }
        return sections
    }

    /// The lists by name that would push a row of the libraries out of a sidebar of this height.
    func foldedToFit(room: CGFloat, rowHeight: CGFloat, headingHeight: CGFloat) -> Set<DulcetMacSidebarSection.ID> {
        let sections = sections
        // Nothing stands under the list at the very end, so it pushes nothing out.
        let last = sections.last?.entries.last?.list?.id
        var free = sections.reduce(room) { free, section in
            free - CGFloat(section.entries.count) * rowHeight - (section.title == nil ? 0 : headingHeight + DulcetMetrics.macSidebarHeadingGap)
        }
        return Set(sections.flatMap(\.entries).compactMap(\.list).filter { list in
            let height = CGFloat(list.entries.flatMap { $0.listed(folded: folded) }.count) * rowHeight
            guard list.id != last else { return false }
            guard height <= free else { return true }
            free -= height
            return false
        }.map(\.id))
    }

    /// The pages of the person's own library, or of the only one, in the order the sidebar and the
    /// Library menu list them. The pins and the playlists follow them.
    var libraryRoutes: [DulcetReaderRoute] {
        [.myLibrarySection(.recent), .myLibrarySection(.artists), .myLibrarySection(.albums), .myLibrarySection(.songs)]
            + (hasMyLibrary ? [] : [.section(.genres)])
            + (offersDownloads ? [.downloaded] : [])
            + [.section(.favourites)]
            + (offersWishlist ? [.wishlist] : [])
    }

    /// The pages of everything on the server, where the person has a library beside it. Its playlists follow them.
    var serverRoutes: [DulcetReaderRoute] {
        hasMyLibrary ? [.serverSection(.artists), .serverSection(.albums), .serverSection(.songs), .section(.genres)] : []
    }

    /// The entry that stands for `row`. A playlist can be pinned or on the server too: the one it was chosen in keeps it.
    func entry(for row: DulcetMacSidebarRow, chosen: DulcetMacSidebarEntry.ID?) -> DulcetMacSidebarEntry.ID? {
        let entries = sections.flatMap(\.listedEntries).map(\.id).filter { $0.row == row }
        return entries.first { $0 == chosen } ?? entries.last { $0.section != .serverPlaylists } ?? entries.last
    }

    static let playlistsRoute = DulcetReaderRoute.myLibrarySection(.playlists)
    static let serverPlaylistsRoute = DulcetReaderRoute.serverSection(.playlists)

    /// Every playlist the server has, with the page that lists it. One not there yet only changes its id when it is.
    var savedPlaylists: [DulcetReaderRoute: DulcetReaderRoute] {
        let listed = playlists.map { ($0, Self.playlistsRoute) } + serverPlaylists.map { ($0, Self.serverPlaylistsRoute) }
        return Dictionary(listed.filter { !$0.0.local }.map { (.playlist($0.0.id), $0.1) }, uniquingKeysWith: { own, _ in own })
    }

    private static func isBefore(_ a: DulcetReaderItem, _ b: DulcetReaderItem) -> Bool {
        switch a.displayTitle.localizedStandardCompare(b.displayTitle) {
        case .orderedAscending: true
        case .orderedDescending: false
        case .orderedSame: a.id.rawID < b.id.rawID
        }
    }

    private static func place(_ destination: DulcetSidebarDestination) -> DulcetMacSidebarEntry {
        .init(id: .init(section: .places, row: .destination(destination)), title: destination.windowTitle,
              symbol: destination.symbolName, identifier: "dulcet.sidebar.\(destination.rawValue)")
    }

    private static func page(_ route: DulcetReaderRoute, in section: DulcetMacSidebarSection.ID) -> DulcetMacSidebarEntry {
        let name = route.libraryRowName
        return .init(id: .init(section: section, row: .page(route)), title: name.title, symbol: name.symbol, identifier: name.identifier)
    }

    /// The row of a library's playlists, with each of them by name under it.
    private static func row(_ route: DulcetReaderRoute, in section: DulcetMacSidebarSection.ID, over playlists: [DulcetReaderItem],
                            sortedInto folders: DulcetPlaylistFolderTree? = nil, on account: String? = nil, as list: DulcetMacSidebarSection.ID) -> DulcetMacSidebarEntry {
        let playlists = playlists.sorted(by: isBefore)
        func entries(in folder: String?, depth: Int) -> [DulcetMacSidebarEntry] {
            let items = account.flatMap { folders?.items(in: folder, of: playlists, on: $0) } ?? playlists
            return items.compactMap { item in
                guard var entry = Self.item(item, in: folder.map { .folder($0) } ?? list, named: list) else { return nil }
                entry.depth = depth
                if item.kind == .playlistFolder {
                    entry.list = .init(id: .folder(item.id.rawID), entries: entries(in: item.id.rawID, depth: depth + 1))
                }
                return entry
            }
        }
        var entry = page(route, in: section)
        entry.list = .init(id: list, entries: entries(in: nil, depth: 1))
        return entry
    }

    /// A pinned song has no page of its own, so its row opens its album.
    private static func item(_ item: DulcetReaderItem, in section: DulcetMacSidebarSection.ID, named list: DulcetMacSidebarSection.ID? = nil) -> DulcetMacSidebarEntry? {
        guard let route = item.route ?? item.albumID.map(DulcetReaderRoute.album) else { return nil }
        let isFolder = item.kind == .playlistFolder
        return .init(id: .init(section: section, row: .page(route)), title: item.displayTitle, symbol: isFolder ? "folder" : "music.note",
                     identifier: isFolder ? "dulcet.sidebar.playlistFolder.\(item.id.rawID)"
                         : "dulcet.sidebar.\((list ?? section).name).\(item.kind.rawValue).\(item.id.rawID)", item: item)
    }
}

#endif

#if os(macOS) || os(iOS) || os(tvOS)
extension DulcetReaderRoute {
    /// What a row that opens this page is called, in the sidebar and in Apple TV's column.
    var libraryRowName: (title: String, symbol: String, identifier: String) {
        switch self {
        case .myLibrarySection(.playlists):
            (DulcetStrings.readerPlaylists, "music.note.list", "dulcet.sidebar.myLibrary.playlists")
        case .serverSection(.playlists):
            (DulcetStrings.readerPlaylists, "music.note.list", "dulcet.sidebar.server.playlists")
        case let .myLibrarySection(section):
            (section.title, section.symbolName, "dulcet.sidebar.myLibrary.\(section.rawValue)")
        case let .serverSection(section):
            (section.title, section.symbolName, "dulcet.sidebar.server.\(section.rawValue)")
        case let .section(section):
            (section.title, section.symbolName, "dulcet.sidebar.section.\(section.rawValue)")
        case .downloaded: (DulcetStrings.libraryDownloaded, "arrow.down.circle", "dulcet.sidebar.downloaded")
#if !os(tvOS)
        case .wishlist: (DulcetStrings.wishlist, "arrow.down.to.line", "wishlist.destination")
#endif
        default: ("", "music.note", "")
        }
    }
}
#endif

// MARK: - Its rows

#if os(macOS)
private struct DulcetMacSidebarLabel: View {
    @Environment(DulcetPresentationStore.self) private var store
    let entry: DulcetMacSidebarEntry
    let count: Int?
    let isLit: Bool
    @ScaledMetric(relativeTo: .body) private var iconColumnWidth = DulcetMetrics.macSidebarIconColumnWidth
    @ScaledMetric(relativeTo: .body) private var artworkSize = DulcetMetrics.macSidebarArtworkSize
    /// Somebody shared it and the person hasn't opened it yet.
    private var isNew: Bool { entry.item?.standing.isNew == true }

    var body: some View {
        let row = HStack(spacing: DulcetSpacing.xs) {
            Group {
                if let item = entry.item {
                    DulcetReaderItemArtwork(item: item, size: artworkSize)
                } else {
                    Image(systemName: entry.symbol)
                }
            }
            .frame(width: iconColumnWidth)
            .accessibilityHidden(true)
            Text(entry.title).lineLimit(1)
            Spacer(minLength: 0)
            if entry.list == nil, let count {
                Text(DulcetStrings.groupedNumber(count))
                    .font(.subheadline.monospacedDigit())
                    .dulcetForeground(.secondaryTextOnWindow)
                    .fixedSize()
            } else if isNew {
                DulcetNewMark()
            }
        }
        .dulcetForeground(isLit ? .accentTextOnSidebarSelection : .primaryTextOnWindow)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .contentShape(Rectangle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(entry.title)
        .accessibilityValue(count.map { DulcetStrings.groupedNumber($0) } ?? (isNew ? DulcetStrings.playlistIsNew : String()))
        .accessibilityAddTraits(isLit ? [.isStaticText, .isSelected] : .isStaticText)
        .accessibilityIdentifier(entry.identifier)
        // A playlist by name stands under the row that lists them all, or under its folder.
        .padding(.leading, CGFloat(entry.depth) * DulcetSpacing.md)
        if let item = entry.item {
            HStack(spacing: 0) {
                row
                if let list = entry.list, !list.entries.isEmpty { DulcetMacSidebarFoldButton(list: list.id, title: entry.title) }
            }
            .help(entry.title)
            .contextMenu { DulcetMacSidebarItemMenu(item: item) }
            .dulcetSongShareHost()
        } else if let list = entry.list {
            HStack(spacing: 0) {
                row
                if store.offersNewPlaylist(in: list.id.library) {
                    Button(DulcetStrings.playlistNew, systemImage: "plus") { store.playlistDialogs.namesNewIn = list.id.library }
                        .labelStyle(.iconOnly)
                        .buttonStyle(.borderless)
                        .help(DulcetStrings.playlistNew)
                        .accessibilityIdentifier(list.id.library.newPlaylistIdentifier)
                        .frame(width: DulcetMetrics.macSidebarControlWidth)
                }
                if list.entries.isEmpty {
                    Color.clear.frame(width: DulcetMetrics.macSidebarControlWidth)
                } else {
                    DulcetMacSidebarFoldButton(list: list.id, title: entry.title)
                }
            }
            .contextMenu {
                if store.offersNewPlaylist(in: list.id.library) {
                    Button(DulcetStrings.playlistNewEllipsis, systemImage: "plus") { store.playlistDialogs.namesNewIn = list.id.library }
                }
                DulcetNewSmartPlaylistButton(store: store, library: list.id.library)
                if list.id == .playlists, store.librarySession?.playlistFolders?.tree != nil {
                    Button(DulcetStrings.folderNewEllipsis, systemImage: "folder.badge.plus") { store.playlistDialogs.namesNewFolder = .init() }
                }
            }
        } else {
            row
        }
    }
}

/// Folds a library or a list of playlists. It shows without the pointer over it.
private struct DulcetMacSidebarFoldButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    let list: DulcetMacSidebarSection.ID
    let title: String

    var body: some View {
        let isFolded = store.isFolded(list)
        Button {
            store.fold(list, !isFolded)
        } label: {
            Image(systemName: "chevron.down")
                .font(.caption.weight(.semibold))
                .dulcetForeground(.secondaryTextOnWindow)
                .rotationEffect(.degrees(isFolded ? -90 : 0))
                .frame(width: DulcetMetrics.macSidebarControlWidth)
                .frame(maxHeight: .infinity)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(isFolded ? DulcetStrings.unfold(title) : DulcetStrings.fold(title))
        .accessibilityIdentifier("dulcet.sidebar.fold.\(list.name)")
    }
}

private struct DulcetMacSidebarHeading: View {
    @Environment(DulcetPresentationStore.self) private var store
    let section: DulcetMacSidebarSection

    var body: some View {
        if let title = section.title {
            HStack(spacing: 0) {
                Text(title)
                    // Stronger than Music's: gray and small, the two libraries' names were looked straight past.
                    .font(.headline)
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(1)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("dulcet.sidebar.heading.\(section.id.name)")
                Spacer(minLength: 0)
                DulcetMacSidebarFoldButton(list: section.id, title: title)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
            .contentShape(Rectangle())
            .onTapGesture { store.fold(section.id, !store.foldedLists.contains(section.id)) }
        }
    }
}
#endif

#if os(macOS) || os(iOS)
/// The menu of a playlist or pinned item in the sidebar.
struct DulcetMacSidebarItemMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem

    var body: some View {
        switch item.kind {
        case .playlist:
            DulcetPlaylistMenuItems(
                item: item,
                addSongs: { store.playlistDialogs.addsSongsTo = item.id },
                rename: { store.playlistDialogs.renames = item },
                delete: { store.librarySession?.playlists?.requestDeletion(of: item.id.rawID, named: item.displayTitle) }
            )
        case .track:
            if let track = item.playableTrack {
                Button(DulcetStrings.play, systemImage: "play") {
                    store.playReaderTracks([track], sourceKind: .library, sourceID: nil, sourceName: DulcetStrings.libraryPinned)
                }
            }
            DulcetLibraryPinControl(item: item, menu: true)
        default:
            DulcetReaderItemMenuItems(item: item)
        }
    }
}
#endif
