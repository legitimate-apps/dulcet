#if os(iOS)
import SwiftUI

/// The Library tab on iPhone and iPad where the server keeps a library of the person's own: theirs, then all
/// the music on the server, each under a heading that folds it.
struct DulcetTouchLibraryRoot: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    /// Nothing was theirs when the page opened. The server's newest albums then stay for as long as the page
    /// does, so adding the first one doesn't take the others away.
    @State private var startedEmpty = false
    @State private var rows = DulcetLibraryRows()
    @State private var isChoosingRows = false

    private var library: DulcetMyLibrarySnapshot { store.librarySession?.myLibrary ?? .init() }

    private var isEmpty: Bool { library.albums.isEmpty && library.artists.isEmpty && library.songs.isEmpty }

    /// Its first read has answered, so an empty library is known to be one.
    private var isKnownEmpty: Bool { isEmpty && !library.isFillingFirst && library.syncState != "never" }

    var body: some View {
        // Opened outside the List, whose lazy rows may never appear to start a read.
        DulcetReaderScreen(query: .playlistsIn(.myLibrary)) { playlists in
            DulcetReaderScreen(query: .homeRow(.recentlyAdded)) { newest in
                GeometryReader { geometry in
                    if isChoosingRows {
                        DulcetLibraryRowsList(rows: $rows, offered: { offered($0) })
                    } else {
                        list(playlistCount: playlists.window?.items.count, newest: newest.window, width: geometry.size.width)
                    }
                }
            }
        }
        .dulcetForeground(.primaryTextOnWindow)
        .dulcetNavigationTitle(DulcetStrings.library)
        .toolbar {
            if #available(iOS 26.0, *) {
                ToolbarItem(placement: .topBarTrailing) { chooseRows }
                ToolbarSpacer(.fixed, placement: .topBarTrailing)
                ToolbarItem(placement: .topBarTrailing) { DulcetAccountButton() }
            } else {
                ToolbarItem(placement: .topBarTrailing) { chooseRows }
                ToolbarItem(placement: .topBarTrailing) { DulcetAccountButton() }
            }
        }
        .accessibilityIdentifier("dulcet.myLibrary")
        .dulcetPageStatus { DulcetMyLibraryStatusLines(library: library, onRetry: refresh) }
        .onAppear(perform: open)
        .onChange(of: store.librarySession?.readerGeneration) { _, _ in
            startedEmpty = false
            open()
        }
        .onChange(of: isKnownEmpty, initial: true) { _, empty in if empty { startedEmpty = true } }
        .onChange(of: rows) { _, rows in rows.save() }
        .onDisappear {
            startedEmpty = false
            isChoosingRows = false
        }
    }

    private var chooseRows: some View {
        Button(isChoosingRows ? DulcetStrings.playlistDone : DulcetStrings.playlistEdit, systemImage: isChoosingRows ? "checkmark" : "checklist") {
            withAnimation(.snappy) { isChoosingRows.toggle() }
        }
        .accessibilityIdentifier("dulcet.library.rows.edit")
    }

    private func list(playlistCount: Int?, newest: DulcetLibraryWindow?, width: CGFloat) -> some View {
        List {
            if width >= DulcetLibraryMetrics.compactWidthThreshold, !dynamicTypeSize.isAccessibilitySize {
                HStack(alignment: .top, spacing: DulcetSpacing.xl) {
                    column(.myLibrary, folds: .library, playlistCount: playlistCount)
                    column(.server, folds: .server)
                }
                .listRowSeparator(.hidden)
                if !store.foldedLists.contains(.library) { pinned }
            } else {
                Section {
                    heading(.myLibrary, folds: .library)
                    if !store.foldedLists.contains(.library) {
                        ForEach(shown(.myLibrary), id: \.self) { page in
                            row(page.route(in: .myLibrary), count: page == .playlists && playlistCount != 0 ? playlistCount : nil)
                        }
                        pinned
                    }
                }
                Section {
                    heading(.server, folds: .server)
                    if !store.foldedLists.contains(.server) {
                        ForEach(shown(.server), id: \.self) { row($0.route(in: .server)) }
                    }
                }
            }
            if startedEmpty, let newest, newest.hasContent {
                DulcetLibraryShelf(title: DulcetStrings.newOnServer, identifier: "dulcet.serverLibrary.section.recent",
                    items: newest.items, width: width, offersAdd: true) { store.pushReaderPage(.serverSection(.recent)) }
            }
            if !library.albums.isEmpty {
                DulcetLibraryShelf(title: DulcetStrings.newInMyLibrary, identifier: "dulcet.myLibrary.section.recent",
                    items: library.albums, width: width, limit: Self.newestLimit) {
                    store.pushReaderPage(.myLibrarySection(.recent))
                }
            }
        }
        .listStyle(.plain)
        .modifier(DulcetSystemScrollChrome())
        .dulcetRefreshable(store) { refresh() }
    }

    @ViewBuilder private var pinned: some View {
        if !(store.librarySession?.libraryDepth.pins.isEmpty ?? true) {
            DulcetPinnedLibraryItems()
                .padding(.top, DulcetSpacing.sm)
                .listRowSeparator(.hidden)
        }
    }

    /// One library's pages where both stand side by side. Buttons, because a list opens every link in a row at once.
    private func column(_ place: DulcetLibraryPlace, folds list: DulcetMacSidebarSection.ID, playlistCount: Int? = nil) -> some View {
        VStack(spacing: 0) {
            heading(place, folds: list).padding(.bottom, DulcetSpacing.xs)
            if !store.foldedLists.contains(list) {
                ForEach(shown(place), id: \.self) { page in
                    let route = page.route(in: place), name = DulcetLibraryRowName(route)
                    let count = page == .playlists && playlistCount != 0 ? playlistCount ?? store.libraryCount(of: route) : store.libraryCount(of: route)
                    Button { store.pushReaderPage(route) } label: {
                        HStack(spacing: DulcetSpacing.xs) {
                            Label(name.title, systemImage: name.symbol)
                            Spacer(minLength: 0)
                            if let count { Text(count, format: .number).monospacedDigit().dulcetForeground(.secondaryTextOnWindow) }
                            Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).dulcetForeground(.secondaryTextOnWindow)
                                .accessibilityHidden(true)
                        }
                        .dulcetForeground(.primaryTextOnWindow)
                        .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                        .contentShape(Rectangle())
                    }
                    .dulcetRowButtonStyle()
                    .accessibilityIdentifier(name.identifier)
                    Divider()
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .top)
    }

    /// The pages there are right now, in the person's order.
    private func offered(_ place: DulcetLibraryPlace) -> [DulcetLibraryRows.Entry] {
        rows[place].filter { entry in
            switch entry.row {
            case .downloaded: store.downloadsEnabled
            case .requests: store.hasRequests
            case .playlists: place == .myLibrary || store.hasServerPlaylists
            default: true
            }
        }
    }

    private func shown(_ place: DulcetLibraryPlace) -> [DulcetLibraryRows.Row] {
        offered(place).filter(\.isShown).map(\.row)
    }

    /// How many of the person's newest albums stand on the page; the rest are behind the heading.
    private static let newestLimit = 40

    private func heading(_ place: DulcetLibraryPlace, folds list: DulcetMacSidebarSection.ID) -> some View {
        DulcetFoldingHeading(title: place.title, isFolded: store.foldedLists.contains(list), identifier: "dulcet.library.heading.\(list.name)") {
            withAnimation(.snappy) { store.fold(list, !store.foldedLists.contains(list)) }
        }
        .listRowSeparator(.hidden)
    }

    private func row(_ route: DulcetReaderRoute, count: Int? = nil) -> some View {
        let name = DulcetLibraryRowName(route)
        return DulcetReaderNavigationLink(title: name.title, symbol: name.symbol, route: route,
                                          identifier: name.identifier, count: count ?? store.libraryCount(of: route))
    }

    private func open() {
        (store.librarySession?.reader as? any DulcetMyLibraryReading)?.setMyLibrarySort(.recentlyAdded)
        refresh()
    }

    private func refresh() {
        guard let session = store.librarySession else { return }
        (session.reader as? any DulcetMyLibraryReading)?.refreshMyLibrary()
    }
}

/// The Library tab's pages as a list to choose from and to order, as Music's Library has it.
private struct DulcetLibraryRowsList: View {
    private struct ID: Identifiable {
        let place: DulcetLibraryPlace
        let row: DulcetLibraryRows.Row
        let isShown: Bool
        var id: String { "\(place.rawValue).\(row.rawValue)" }
    }

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Binding var rows: DulcetLibraryRows
    let offered: (DulcetLibraryPlace) -> [DulcetLibraryRows.Entry]

    var body: some View {
        List {
            ForEach(DulcetLibraryPlace.allCases, id: \.self) { place in
                Section {
                    let entries = offered(place)
                    ForEach(entries.map { ID(place: place, row: $0.row, isShown: $0.isShown) }) { row($0) }
                    .onMove { from, to in
                        var order = entries.map(\.row)
                        order.move(fromOffsets: from, toOffset: to)
                        rows.order(order, in: place)
                    }
                } header: {
                    Text(place.title).font(.title2.bold()).dulcetForeground(.primaryTextOnWindow).textCase(nil)
                }
            }
        }
        .listStyle(.plain)
        .environment(\.editMode, .constant(.active))
        .modifier(DulcetSystemScrollChrome())
    }

    /// A check of its own, not the list's selection: iOS drags all selected rows at once.
    private func row(_ id: ID) -> some View {
        let name = DulcetLibraryRowName(id.row.route(in: id.place))
        return Button { rows.show(!id.isShown, id.row, in: id.place) } label: {
            HStack(spacing: DulcetSpacing.md) {
                Image(systemName: id.isShown ? "checkmark.circle.fill" : "circle").font(.title3)
                    .dulcetForeground(id.isShown ? .primaryTextOnWindow : .secondaryTextOnWindow)
                // As on the page itself, large text stands without its symbol.
                Group {
                    if dynamicTypeSize.isAccessibilitySize { Text(name.title) } else { Label(name.title, systemImage: name.symbol) }
                }
                .dulcetForeground(.primaryTextOnWindow)
                Spacer(minLength: 0)
            }
            .frame(minHeight: DulcetMetrics.minimumTouchTarget)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .listRowInsets(EdgeInsets(top: DulcetSpacing.xxs, leading: DulcetSpacing.md, bottom: DulcetSpacing.xxs, trailing: DulcetSpacing.md))
        .accessibilityLabel(name.title)
        .accessibilityAddTraits(id.isShown ? .isSelected : [])
    }
}

private extension DulcetLibraryRows.Row {
    func route(in place: DulcetLibraryPlace) -> DulcetReaderRoute {
        switch self {
        case .playlists: section(.playlists, in: place)
        case .artists: section(.artists, in: place)
        case .albums: section(.albums, in: place)
        case .songs: section(.songs, in: place)
        case .genres: .section(.genres)
        case .downloaded: .downloaded
        case .favorites: .section(.favourites)
        case .requests: .wishlist
        }
    }

    private func section(_ section: DulcetMyLibrarySection, in place: DulcetLibraryPlace) -> DulcetReaderRoute {
        place == .server ? .serverSection(section) : .myLibrarySection(section)
    }
}

/// A heading that folds what stands under it. Its arrow always shows.
private struct DulcetFoldingHeading: View {
    let title: String
    let isFolded: Bool
    let identifier: String
    let toggle: () -> Void

    var body: some View {
        Button(action: toggle) {
            HStack(alignment: .firstTextBaseline) {
                Text(title).font(.title2.bold()).dulcetForeground(.primaryTextOnWindow)
                Spacer(minLength: DulcetSpacing.xs)
                Image(systemName: "chevron.down").font(.subheadline.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnWindow)
                    .rotationEffect(.degrees(isFolded ? -90 : 0))
            }
            .padding(.top, DulcetSpacing.xs)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(title)
        .accessibilityHint(isFolded ? DulcetStrings.unfold(title) : DulcetStrings.fold(title))
        .accessibilityAddTraits([.isHeader, .isButton])
        .accessibilityIdentifier(identifier)
    }
}

/// How a page of either library is called in the Library tab's list.
private struct DulcetLibraryRowName {
    let title: String
    let symbol: String
    let identifier: String

    init(_ route: DulcetReaderRoute) {
        switch route {
        case let .myLibrarySection(section):
            self.init(section.title, section.symbolName, "dulcet.myLibrary.section.\(section.rawValue)")
        case let .serverSection(section):
            self.init(section.title, section.symbolName, "dulcet.serverLibrary.section.\(section.rawValue)")
        case .section(.genres):
            self.init(DulcetStrings.readerGenres, DulcetLibrarySection.genres.symbolName, "dulcet.serverLibrary.section.genres")
        case .section(.favourites):
            self.init(DulcetStrings.readerFavorites, "heart", "dulcet.reader.section.favourites")
        case .downloaded: self.init(DulcetStrings.libraryDownloaded, "arrow.down.circle", "dulcet.library.downloaded")
        case .wishlist: self.init(DulcetStrings.wishlist, "arrow.down.to.line", "wishlist.destination")
        default: self.init(String(), "music.note", String())
        }
    }

    private init(_ title: String, _ symbol: String, _ identifier: String) {
        self.title = title
        self.symbol = symbol
        self.identifier = identifier
    }
}
#endif
