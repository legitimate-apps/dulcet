import SwiftUI

#if os(macOS)
/// The Mac window's sidebar: the places, then Library's pages, then the person's pins and playlists by
/// name, in Music's order.
struct DulcetMacSidebar: View {
    @Bindable var store: DulcetPresentationStore
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ScaledMetric(relativeTo: .body) private var rowHeight = DulcetMetrics.macSidebarRowHeight
    @ScaledMetric(relativeTo: .subheadline) private var headingHeight = DulcetMetrics.macSidebarHeadingHeight
    @State private var playlists = DulcetLibraryWindowModel(query: .playlists)
    @State private var pinned = DulcetLibraryWindowModel(query: .pinned)
    @State private var collapsed: Set<DulcetMacSidebarSection.ID> = []

    /// The column takes more room at the accessibility text sizes: at the default width the rows'
    /// labels wrapped inside words ("Li-brary").
    private var columnWidth: (min: CGFloat, ideal: CGFloat, max: CGFloat) {
        // Never wider than the smallest window can give it beside a page and an open panel.
        dynamicTypeSize.isAccessibilitySize ? (DulcetMetrics.sidebarMinWidth, 300, 560) : (DulcetMetrics.sidebarMinWidth, 232, 300)
    }

    private var content: DulcetMacSidebarContent {
        DulcetMacSidebarContent(store: store, playlists: playlists.window?.items ?? [], pinned: pinned.window?.items ?? [])
    }

    /// The account and its pins: what decides what the two lists read.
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
                collapsed: collapsed,
                rowHeight: rowHeight,
                headingHeight: headingHeight,
                onChoose: { row, byClick in
                    // As in Music, a click on Search is ready for typing.
                    if byClick, row == .destination(.search) { store.askForSearchFocus() }
                    store.chooseSidebarRow(row)
                },
                onCollapse: collapse,
                onDrop: { addition, playlist in store.playlistEditor?.perform(addition.edit(into: playlist.id.rawID)) }
            ) { section, entry, isLit in
                Group {
                    if let entry {
                        DulcetMacSidebarLabel(entry: entry, isLit: isLit)
                    } else {
                        DulcetMacSidebarHeading(section: section)
                    }
                }
                .environment(store)
            }
            .ignoresSafeArea(.container, edges: .top)
            DulcetSidebarServerStatus(store: store)
        }
        .navigationSplitViewColumnWidth(min: columnWidth.min, ideal: columnWidth.ideal, max: columnWidth.max)
        .onAppear {
            collapsed = store.sidebarMemory?.collapsed ?? []
            store.restoreSidebarRow()
        }
        .onChange(of: store.readerOwnsLibrary) { _, _ in store.restoreSidebarRow() }
        .onChange(of: store.sidebarRow) { _, row in store.rememberSidebarRow(row) }
        .onChange(of: Source(generation: store.librarySession?.readerGeneration,
                             pins: store.librarySession?.libraryDepthRevision), initial: true) { _, _ in read() }
        .onChange(of: content.savedPlaylistRows) { before, now in
            store.leaveDeletedPlaylist(before: before, now: now)
        }
        .onDisappear {
            playlists.close()
            pinned.close()
        }
    }

    private func read() {
        guard let session = store.librarySession else { return }
        playlists.open(in: session)
        // The pins are read once for each window that opens on them.
        pinned.close()
        if !session.libraryDepth.pins.isEmpty { pinned.open(in: session) }
    }

    private func collapse(_ section: DulcetMacSidebarSection.ID, _ isCollapsed: Bool) {
        if isCollapsed { collapsed.insert(section) } else { collapsed.remove(section) }
        store.sidebarMemory?.collapsed = collapsed
    }
}

#endif

// MARK: - What it lists

#if os(macOS) || os(iOS)
/// What the Mac's and the iPad's sidebars list.
struct DulcetMacSidebarContent {
    var hasLibrary = true
    /// The Library holds what the person added: the server's genres are then in New.
    var isPicked = false
    var offersDownloads = false
    var offersWishlist = false
    var playlists: [DulcetReaderItem] = []
    var pinned: [DulcetReaderItem] = []

    @MainActor init(store: DulcetPresentationStore, playlists: [DulcetReaderItem], pinned: [DulcetReaderItem]) {
        let session = store.librarySession
        hasLibrary = store.readerOwnsLibrary
        isPicked = store.libraryIsPicked
        offersDownloads = store.downloadsEnabled
        offersWishlist = session?.discoverPublication?.access.showsWishlistDestination == true
        // A list read for one account is never shown under another.
        let account = session?.account?.providerInstanceID
        self.playlists = playlists.filter { $0.id.providerInstanceID == account }
        self.pinned = session?.libraryDepth.pins.isEmpty == false
            ? pinned.filter { $0.id.providerInstanceID == account } : []
    }

    init(hasLibrary: Bool = true, isPicked: Bool = false, offersDownloads: Bool = false, offersWishlist: Bool = false,
         playlists: [DulcetReaderItem] = [], pinned: [DulcetReaderItem] = []) {
        self.hasLibrary = hasLibrary
        self.isPicked = isPicked
        self.offersDownloads = offersDownloads
        self.offersWishlist = offersWishlist
        self.playlists = playlists
        self.pinned = pinned
    }

    var sections: [DulcetMacSidebarSection] {
        let places: [DulcetSidebarDestination] = [.search, .listenNow, .browse, .radio]
        guard hasLibrary else {
            return [.init(id: .places, entries: (places + [.library]).map(Self.place))]
        }
        var sections = [
            DulcetMacSidebarSection(id: .places, entries: places.map(Self.place)),
            DulcetMacSidebarSection(id: .library, title: DulcetStrings.library, entries: libraryRoutes.map(Self.page)),
        ]
        let pins = pinned.compactMap { Self.item($0, in: .pinned) }
        if !pins.isEmpty { sections.append(.init(id: .pinned, title: DulcetStrings.libraryPinned, entries: pins)) }
        sections.append(.init(
            id: .playlists, title: DulcetStrings.readerPlaylists,
            entries: Self.playlistRoutes.map { Self.page($0, in: .playlists) }
                + playlists.sorted(by: Self.isBefore).compactMap { Self.item($0, in: .playlists) }
        ))
        return sections
    }

    /// The pages of the Library, in the order the sidebar and the Library menu list them.
    var libraryRoutes: [DulcetReaderRoute] {
        [.myLibrarySection(.recent), .myLibrarySection(.artists), .myLibrarySection(.albums), .myLibrarySection(.songs)]
            + (isPicked ? [] : [.section(.genres)])
            + (offersDownloads ? [.downloaded] : [])
            + (offersWishlist ? [.wishlist] : [])
    }

    /// The entry that stands for `row`. A pinned playlist is in two sections: the one it was chosen in keeps it.
    func entry(for row: DulcetMacSidebarRow, chosen: DulcetMacSidebarEntry.ID?) -> DulcetMacSidebarEntry.ID? {
        let entries = sections.flatMap(\.entries).map(\.id).filter { $0.row == row }
        return entries.first { $0 == chosen } ?? entries.last
    }

    static let playlistRoutes: [DulcetReaderRoute] = [.myLibrarySection(.playlists), .section(.favourites)]

    /// The server's playlists. One not there yet only changes its id when it is.
    var savedPlaylistRows: [DulcetReaderRoute] { playlists.filter { !$0.local }.map { .playlist($0.id) } }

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

    private static func page(_ route: DulcetReaderRoute) -> DulcetMacSidebarEntry { page(route, in: .library) }

    private static func page(_ route: DulcetReaderRoute, in section: DulcetMacSidebarSection.ID) -> DulcetMacSidebarEntry {
        let name = name(of: route)
        return .init(id: .init(section: section, row: .page(route)), title: name.title, symbol: name.symbol, identifier: name.identifier)
    }

    static func name(of route: DulcetReaderRoute) -> (title: String, symbol: String, identifier: String) {
        switch route {
        case .myLibrarySection(.playlists):
            (DulcetStrings.playlistsAll, "square.grid.3x3", "dulcet.sidebar.myLibrary.playlists")
        case let .myLibrarySection(section):
            (section.title, section.symbolName, "dulcet.sidebar.myLibrary.\(section.rawValue)")
        case let .section(section):
            (section.title, section.symbolName, "dulcet.sidebar.section.\(section.rawValue)")
        case .downloaded: (DulcetStrings.libraryDownloaded, "arrow.down.circle", "dulcet.sidebar.downloaded")
        case .wishlist: (DulcetStrings.wishlist, "bookmark", "wishlist.destination")
        default: ("", "music.note", "")
        }
    }

    /// A pinned song has no page of its own, so its row opens its album.
    private static func item(_ item: DulcetReaderItem, in section: DulcetMacSidebarSection.ID) -> DulcetMacSidebarEntry? {
        guard let route = item.route ?? item.albumID.map(DulcetReaderRoute.album) else { return nil }
        return .init(id: .init(section: section, row: .page(route)), title: item.displayTitle, symbol: "music.note",
                     identifier: "dulcet.sidebar.\(section.rawValue).\(item.kind.rawValue).\(item.id.rawID)", item: item)
    }
}

#endif

// MARK: - Its rows

#if os(macOS)
private struct DulcetMacSidebarLabel: View {
    let entry: DulcetMacSidebarEntry
    let isLit: Bool
    @ScaledMetric(relativeTo: .body) private var iconColumnWidth = DulcetMetrics.macSidebarIconColumnWidth
    @ScaledMetric(relativeTo: .body) private var artworkSize = DulcetMetrics.macSidebarArtworkSize

    var body: some View {
        let row = HStack(spacing: DulcetSpacing.xs) {
            Group {
                if let item = entry.item {
                    DulcetArtworkView(artwork: item.artwork, size: artworkSize, role: item.kind == .artist ? .artist : .cover)
                } else {
                    Image(systemName: entry.symbol)
                }
            }
            .frame(width: iconColumnWidth)
            .accessibilityHidden(true)
            Text(entry.title).lineLimit(1)
            Spacer(minLength: 0)
        }
        .dulcetForeground(isLit ? .accentTextOnSidebarSelection : .primaryTextOnWindow)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .contentShape(Rectangle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(entry.title)
        .accessibilityAddTraits(isLit ? [.isStaticText, .isSelected] : .isStaticText)
        .accessibilityIdentifier(entry.identifier)
        if let item = entry.item {
            row.help(entry.title).contextMenu { DulcetMacSidebarItemMenu(item: item) }
        } else {
            row
        }
    }
}

private struct DulcetMacSidebarHeading: View {
    @Environment(DulcetPresentationStore.self) private var store
    let section: DulcetMacSidebarSection

    var body: some View {
        let heading = HStack(spacing: DulcetSpacing.xs) {
            if let title = section.title {
                Text(title)
                    .font(.subheadline.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(1)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("dulcet.sidebar.heading.\(section.id.rawValue)")
            }
            Spacer(minLength: 0)
            if section.id == .playlists, store.librarySession?.playlists != nil {
                Button(DulcetStrings.playlistNew, systemImage: "plus") { store.playlistDialogs.namesNew = true }
                    .labelStyle(.iconOnly)
                    .buttonStyle(.borderless)
                    .help(DulcetStrings.playlistNew)
                    .accessibilityIdentifier("dulcet.sidebar.newPlaylist")
                    // The outline shows the heading's own arrow at the trailing edge under the pointer.
                    .padding(.trailing, DulcetSpacing.lg)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .contentShape(Rectangle())
        switch section.id {
        case .playlists where store.librarySession?.playlists != nil:
            heading.contextMenu {
                Button(DulcetStrings.playlistNewEllipsis, systemImage: "plus") { store.playlistDialogs.namesNew = true }
            }
        case .library where store.offersLibraryShows:
            heading.contextMenu { DulcetLibraryShowsPicker() }
        default:
            heading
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
