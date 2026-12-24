#if os(iOS) || os(macOS)
import SwiftUI

struct DulcetDiscoverHomeView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var model: DulcetDiscoverModel
    @Bindable var navigation: DulcetDiscoverNavigation
    init(reader: any DulcetDiscoverReading, navigation: DulcetDiscoverNavigation,
         initialPublication: DulcetDiscoverPublication? = nil) {
        _model = State(initialValue: .init(reader: reader, initialPublication: initialPublication))
        self.navigation = navigation
    }
    var body: some View {
        let publication = model.publication
        let connection = publication?.connection ?? "online"
        let status = publication?.home.map { DulcetDiscoverStatus.home($0, connection: connection) }
            ?? DulcetDiscoverStatus(age: nil, error: nil, connection: connection)
        ScrollView {
            LazyVStack(alignment: .leading, spacing: DulcetSpacing.lg) {
#if os(macOS)
                // The Mac window's title bar is small, so the page carries its own large title.
                // On iPhone and iPad the navigation bar's large title is the page's one title.
                HStack {
                    Text(DulcetStrings.discoverTitle).font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                    Spacer()
                    refreshButton
                }
#endif
                DulcetDiscoverStatusView(status: status, prefix: "discover.home") { model.reader.refreshHome() }
                if let home = publication?.home {
                    let personal = home.shelves.first { $0.id == DulcetDiscoverShelf.similarArtists.rawValue }?
                        .page.map { !$0.items.isEmpty } == true
                    ForEach(DulcetDiscoverShelf.homeOrder(personalHasItems: personal), id: \.rawValue) { shelf in
                        if let state = home.shelves.first(where: { $0.id == shelf.rawValue }),
                           DulcetDiscoverShelfPresentation(state).phase != .waiting {
                            shelfView(shelf, state, leadsAsPersonal: personal && shelf == .similarArtists)
                                .id(shelf.rawValue)
                        }
                    }
                    if model.publication?.access.wishlistAvailable == true { wishes(home).id("recentWishes") }
                } else {
                    shelfView(.trendingArtists, .init(id: DulcetDiscoverShelf.trendingArtists.rawValue, loading: true))
                }
                Text(DulcetStrings.discoverCredit).font(.caption).dulcetForeground(.secondaryTextOnWindow)
                    .accessibilityIdentifier("discover.credit")
            }
            .padding(DulcetSpacing.md)
            .frame(maxWidth: .infinity, alignment: .leading)
            .scrollTargetLayout()
        }
        .modifier(DulcetSystemScrollChrome())
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: status.ageText != nil)
        .scrollPosition(id: $navigation.homeScroll, anchor: .top)
#if os(iOS)
        // A refresh is pulled, as in every iOS list; the shelves keep what they show meanwhile.
        .refreshable { await refreshHomeAndSettle() }
        // The player floats above the tab bar. Continue the window underneath it so shelf
        // links scroll out of view before they run behind its buttons.
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if store.showsNowPlayingBar {
                Color.dulcetWindow.frame(height: DulcetSpacing.sm)
                    .background(Color.dulcetWindow, ignoresSafeAreaEdges: .bottom)
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
            }
        }
        .toolbar { ToolbarItem(placement: .primaryAction) { refreshButton } }
#endif
        .dulcetDiscoverConnection(status, prefix: "discover.home") { model.reader.refreshHome() }
        .accessibilityIdentifier("discover.home")
        .navigationTitle(DulcetStrings.discoverTitle)
        .dulcetForeground(.primaryTextOnWindow)
        .onAppear { model.open(); model.reader.openHome() }
        .onDisappear { model.close() }
    }
    private var refreshButton: some View {
        Button(DulcetStrings.homeRefresh, systemImage: "arrow.clockwise") { model.reader.refreshHome() }
            .accessibilityIdentifier("discover.home.refresh")
    }
    /// Holds the pull-to-refresh indicator until the shelves have answered, for at most ten seconds.
    private func refreshHomeAndSettle() async {
        model.reader.refreshHome()
        let deadline = ContinuousClock.now + .seconds(10)
        try? await Task.sleep(for: .milliseconds(300))
        while ContinuousClock.now < deadline, !Task.isCancelled,
              model.publication?.home?.shelves.contains(where: \.loading) == true {
            try? await Task.sleep(for: .milliseconds(150))
        }
    }
    private func shelfView(_ shelf: DulcetDiscoverShelf, _ state: DulcetDiscoverShelfState,
                           leadsAsPersonal: Bool = false) -> some View {
        let presentation = DulcetDiscoverShelfPresentation(state)
        let prefix = "discover.shelf.\(shelf.rawValue)"
        // An overdue shelf's age is read with its heading rather than printed under it.
        let shelfAge = DulcetDiscoverStatus(age: state.page?.age, error: state.page?.refreshError, connection: "online").accessibleAge ?? String()
        return VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if shelf == .trendingArtists {
                Text(DulcetStrings.discoverTrending).font(.title.bold()).accessibilityAddTraits(.isHeader)
            } else if leadsAsPersonal {
                Text(DulcetStrings.discoverForYou).font(.title.bold()).accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("discover.forYou")
            }
            if presentation.showsAll {
                DulcetShelfHeader(title: shelf.title, identifier: prefix + ".all") {
                    store.pushReaderPage(.discoverPage(shelf == .publicPlaylists ? .playlists : .shelf(shelf.rawValue)))
                }
                .accessibilityValue(shelfAge)
            } else {
                Text(shelf.title).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                    .accessibilityValue(shelfAge)
            }
            if shelf == .similarArtists {
                Text(DulcetStrings.discoverSuggestionsCredit).font(.caption).dulcetForeground(.secondaryTextOnWindow)
                    .accessibilityIdentifier("discover.suggestionsCredit")
            }
            if presentation.phase == .loading {
                loadingShelf(shelf, prefix: prefix)
            } else {
                DulcetDiscoverShelfPlaceholder(phase: presentation.phase,
                    emptyText: shelf.emptyText, prefix: prefix)
            }
            if presentation.phase == .content, let page = state.page {
                ScrollView(.horizontal) {
                    HStack(alignment: .top, spacing: DulcetSpacing.xs) {
                        ForEach(page.items, id: \.id) { item in
                            DulcetDiscoverShelfItem(model: model, item: item, source: presentation.source,
                                identifier: prefix + ".item." + item.id, style: .tile,
                                refreshedAt: page.age.fromDeviceCache || page.refreshError != nil ? nil : page.age.receivedAt, navigate: { store.pushReaderPage(.discoverPage(.metadata($0, presentation.source))) }, openLibrary: store.openDiscoverLibrary)
                        }
                        ForEach(page.playlists, id: \.id) { playlist in
                            playlistButton(playlist, prefix: prefix + ".playlist.")
                        }
                    }
                }
                .scrollClipDisabled()
            }
        }.accessibilityElement(children: .contain).accessibilityIdentifier(prefix)
    }
    private func loadingShelf(_ shelf: DulcetDiscoverShelf, prefix: String) -> some View {
        let side = DulcetDiscoverMetrics.tileSide
        let isArtist = shelf == .similarArtists || shelf == .trendingArtists
        let outline = isArtist ? AnyShape(Circle()) :
            AnyShape(RoundedRectangle(cornerRadius: DulcetDiscoverMetrics.artworkCornerRadius(forSize: side)))
        return ScrollView(.horizontal) {
            HStack(alignment: .top, spacing: DulcetSpacing.xs) {
                ForEach(0..<2) { index in
                    VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                        outline.fill(Color.dulcetControl)
                            .frame(width: side, height: side)
                            .overlay {
                                if index == 0 {
                                    ProgressView().accessibilityLabel(DulcetStrings.discoverLoading)
                                        .accessibilityIdentifier(prefix + ".loading")
                                }
                            }
                        Text(DulcetStrings.discoverLoading).font(.subheadline.weight(.semibold)).lineLimit(1)
                            .frame(width: side, alignment: isArtist ? .center : .leading)
                            .dulcetForeground(.secondaryTextOnWindow)
                            .opacity(index == 0 ? 1 : 0)
                            .accessibilityHidden(true)
                    }
                }
            }
        }
        .scrollDisabled(true)
    }

    private func playlistButton(_ playlist: DulcetDiscoverPlaylistSummary, prefix: String) -> some View {
        Button { store.pushReaderPage(.discoverPage(.playlist(playlist.id))) } label: { DulcetDiscoverPlaylistTile(summary: playlist) }
            .buttonStyle(.plain).accessibilityIdentifier(prefix + playlist.id)
    }
    @ViewBuilder private func wishes(_ home: DulcetDiscoverHome) -> some View {
        let phase = DulcetDiscoverSectionPhase(hasContent: !home.recentWishes.isEmpty, loading: home.wishesLoading,
                                               settled: home.wishesSettled, failed: home.wishesError != nil)
        if phase != .waiting {
            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                DulcetShelfHeader(title: DulcetStrings.discoverRecentWishes, identifier: "discover.recentWishes.all") {
                    store.openWishlist()
                }
                DulcetDiscoverShelfPlaceholder(phase: phase,
                    emptyText: DulcetStrings.discoverRecentWishesEmpty, prefix: "discover.recentWishes")
                ForEach(home.recentWishes, id: \.key) { row in
                    let value = DulcetWishlistRowPresentation(row: row)
                    Button { store.openWishlist(rowKey: row.key) } label: {
                        VStack(alignment: .leading) {
                            Text(verbatim: value.snapshot?.title ?? "").font(.headline)
                            if let artist = value.snapshot?.artist { Text(verbatim: artist) }
                            Text(value.stateTitle).font(.caption)
                            if let pending = value.pendingText { Text(pending) }
                            if let error = value.errorText { Text(error) }
                        }.frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                    }.buttonStyle(.plain).accessibilityIdentifier("discover.recentWishes.item." + row.key)
                }
            }.accessibilityElement(children: .contain).accessibilityIdentifier("discover.recentWishes")
        }
    }
}

private struct DulcetDiscoverShelfPlaceholder: View {
    let phase: DulcetDiscoverSectionPhase
    let emptyText: String
    let prefix: String

    var body: some View {
        switch phase {
        case .loading:
            ProgressView(DulcetStrings.discoverLoading).accessibilityIdentifier(prefix + ".loading")
        case .empty, .unavailable:
            Text(phase == .empty ? emptyText : DulcetStrings.discoverSectionUnavailable)
                .font(.subheadline)
                .dulcetForeground(.secondaryTextOnWindow)
                .accessibilityIdentifier(prefix + (phase == .empty ? ".empty" : ".unavailable"))
        case .content, .waiting:
            EmptyView()
        }
    }
}

/// One Discover entry. On the home shelves it is an artwork tile: the cover leads, the title and one
/// quiet line sit under it, and the library and wish state are small marks on the cover rather than
/// a sentence and a button under every tile. In lists it is a row with the same marks trailing.
struct DulcetDiscoverShelfItem: View {
    enum Style { case tile, row }
    static let tileSide = DulcetDiscoverMetrics.tileSide
    let model: DulcetDiscoverModel
    let item: DulcetDiscoverItem
    let source: DulcetWishSource
    let identifier: String
    var style: Style = .row
    /// A tile's width, where its neighbours on another page are not Discover's own.
    var side: CGFloat = Self.tileSide
    var refreshedAt: Date? = nil
    /// When the record came out or will, under the artist on a tile; nil draws no line.
    var releaseText: String? = nil
    let navigate: (DulcetDiscoverDestination) -> Void
    let openLibrary: (DulcetDiscoverLibraryRef) -> Void
    private var row: DulcetWishRow? { model.row(for: item) }
    private var accessibilityTitle: String {
        [item.title, item.artist, DulcetDiscoverItemPresentation(item: item).availabilityText,
         row?.pending == true ? DulcetStrings.discoverWaiting : nil].compactMap { $0 }.joined(separator: ", ")
    }
    private var wished: Bool { row?.wish != nil || row?.pending == true }
    private var held: Bool { item.availability.status == "held" }
    private var canWish: Bool { model.publication?.access.canAddWish == true && DulcetDiscoverItemPresentation(item: item).canWish }
    /// The one library reference that a tap or the menu may open, as the tap has always required.
    private var libraryReference: DulcetDiscoverLibraryRef? {
        guard item.target?.kind == item.kind, ["artist", "album", "song"].contains(item.kind),
              held, (item.kind != "album" || item.availability.completeness == "known"),
              item.availability.libraryItems.count == 1 else { return nil }
        return item.availability.libraryItems.first
    }
    private func open() {
        if let libraryReference { openLibrary(libraryReference) } else { navigate(.init(item: item, source: source)) }
    }
    private var subtitle: String? {
        if let artist = item.artist { return artist }
        return item.listenCount.map { DulcetStrings.discoverListens($0) }
    }
    var body: some View {
        Group {
            switch style {
            case .tile: tile
            case .row: listRow
            }
        }
        .contextMenu {
            if canWish && !wished {
                Button(DulcetStrings.discoverWishFor(item.title), systemImage: "bookmark") { model.add(item, source: source) }
            }
            if let libraryReference {
                Button(DulcetStrings.discoverOpenLibrary, systemImage: "music.note.list") { openLibrary(libraryReference) }
            }
        }
    }
    private var tile: some View {
        let circle = item.kind == "artist"
        return VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
            ZStack(alignment: .topLeading) {
                Button(action: open) {
                    VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                        DulcetDiscoverArtworkView(reader: model.reader, artworkId: item.artworkId, size: side,
                                                  shape: circle ? .circle : .rounded, title: item.title, refreshedAt: refreshedAt)
                        VStack(alignment: circle ? .center : .leading, spacing: DulcetDiscoverMetrics.captionLineSpacing) {
                            Text(verbatim: item.title).font(.subheadline.weight(.semibold)).lineLimit(1)
                                .dulcetForeground(.primaryTextOnWindow)
                            if let subtitle {
                                Text(verbatim: subtitle).font(.caption).lineLimit(1).dulcetForeground(.secondaryTextOnWindow)
                            }
                            if let releaseText {
                                Text(verbatim: releaseText).font(.caption).lineLimit(1).dulcetForeground(.secondaryTextOnWindow)
                            }
                        }.frame(width: side, alignment: circle ? .center : .leading)
                         .multilineTextAlignment(circle ? .center : .leading)
                    }.contentShape(Rectangle())
                }.buttonStyle(.plain).accessibilityIdentifier(identifier).accessibilityLabel(accessibilityTitle)
                marks.padding(circle ? DulcetDiscoverMetrics.circleMarkInset : 0).frame(width: side, height: side, alignment: .bottomTrailing)
            }
            notes
        }.frame(width: side, alignment: .leading)
    }
    private var listRow: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
            HStack(spacing: 0) {
                Button(action: open) { DulcetDiscoverItemRow(item: item, reader: model.reader, quietAvailability: true) }
                    .buttonStyle(.plain).accessibilityIdentifier(identifier).accessibilityLabel(accessibilityTitle)
                marks.padding(.leading, DulcetSpacing.xxs)
            }
            notes
        }.fixedSize(horizontal: false, vertical: true)
    }
    /// A wish already made, a held item, or the one quiet control to make a wish. Never a sentence.
    @ViewBuilder private var marks: some View {
        if wished {
            badge("bookmark.fill").accessibilityLabel(DulcetStrings.discoverWishedFor(item.title))
                .accessibilityIdentifier(identifier + ".wished").allowsHitTesting(false)
        } else if canWish {
            Button { model.add(item, source: source) } label: { badge("bookmark") }
                .buttonStyle(.plain).accessibilityLabel(DulcetStrings.discoverWishFor(item.title))
                .accessibilityIdentifier(identifier + ".wish")
        } else if held {
            badge("checkmark").accessibilityHidden(true).allowsHitTesting(false)
        }
    }
    private func badge(_ symbol: String) -> some View {
        Image(systemName: symbol).font(.footnote.weight(.semibold)).dulcetForeground(.primaryTextOnRegularMaterial)
            .frame(width: 30, height: 30).background(.regularMaterial, in: Circle())
            .padding(DulcetDiscoverMetrics.markHitInset).contentShape(Rectangle())
    }
    @ViewBuilder private var notes: some View {
        if row?.pending == true { Text(DulcetStrings.discoverWaiting).font(.caption) }
        if row?.error != nil || model.mutationError != nil { Text(DulcetStrings.discoverNotSaved).font(.caption) }
    }
}

/// A public playlist as a tile on the home shelf: no cover to show, so a quiet square with the list mark.
struct DulcetDiscoverPlaylistTile: View {
    let summary: DulcetDiscoverPlaylistSummary
    var body: some View {
        let side = DulcetDiscoverShelfItem.tileSide
        VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
            Color.dulcetControl.frame(width: side, height: side)
                .overlay { Image(systemName: "music.note.list").font(.system(size: side * 0.3)).dulcetForeground(.secondaryTextOnControl) }
                .clipShape(RoundedRectangle(cornerRadius: DulcetDiscoverMetrics.artworkCornerRadius(forSize: side), style: .continuous)).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: DulcetDiscoverMetrics.captionLineSpacing) {
                Text(verbatim: summary.title).font(.subheadline.weight(.semibold)).lineLimit(1).dulcetForeground(.primaryTextOnWindow)
                if let creator = summary.creator { Text(verbatim: creator).font(.caption).lineLimit(1).dulcetForeground(.secondaryTextOnWindow) }
            }.frame(width: side, alignment: .leading)
        }.multilineTextAlignment(.leading).contentShape(Rectangle())
    }
}

struct DulcetDiscoverPlaylistLabel: View {
    let summary: DulcetDiscoverPlaylistSummary
    var body: some View {
        HStack {
            Image(systemName: "music.note.list").accessibilityHidden(true)
            VStack(alignment: .leading) {
                Text(verbatim: summary.title).font(.headline)
                if let creator = summary.creator { Text(verbatim: creator).font(.subheadline) }
                if let count = summary.trackCount { Text(DulcetStrings.discoverSongCount(count)).font(.caption) }
            }
            Spacer(minLength: 0)
        }.multilineTextAlignment(.leading).padding(.vertical, DulcetSpacing.sm).contentShape(Rectangle())
    }
}

struct DulcetDiscoverListView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Bindable var page: DulcetDiscoverListModel
    @State private var model: DulcetDiscoverModel
    init(page: DulcetDiscoverListModel) {
        self.page = page; _model = State(initialValue: .init(reader: page.reader))
    }
    private var prefix: String {
        switch page.route {
        case let .shelf(id): "discover.shelfList." + id
        case .playlists: "discover.playlists"
        case let .playlist(id): "discover.playlist." + id
        case .metadata: "discover.detail"
        }
    }
    private var title: String {
        switch page.route {
        case let .shelf(id): DulcetDiscoverShelf(rawValue: id)?.title ?? DulcetStrings.discoverTitle
        case .playlists: "Public playlists"
        case .playlist: page.playlist?.summary.title ?? "Public playlist"
        case .metadata: DulcetStrings.discoverTitle
        }
    }
    private var emptyText: String {
        switch page.route {
        case let .shelf(id): DulcetDiscoverShelf(rawValue: id)?.emptyText ?? ""
        case .playlists: "No public playlists found."
        case .playlist: "This playlist has no songs."
        case .metadata: ""
        }
    }
    private var placeholderPhase: DulcetDiscoverSectionPhase {
        if page.loading && !page.hasPage { return .loading }
        // The status above the list presents a failed read, including its retry action.
        guard page.hasPage, !page.loading, page.error == nil else { return .waiting }
        let hasRows = page.shelf?.items.isEmpty == false || page.playlists?.items.isEmpty == false ||
            page.playlist?.entries.isEmpty == false
        return hasRows ? .content : .empty
    }
    private var status: DulcetDiscoverStatus {
        .init(age: page.age, error: page.error, connection: model.publication?.connection ?? "online")
    }
    var body: some View {
        VStack(alignment: .leading) {
            if page.route == .playlists {
                HStack {
                    TextField(DulcetStrings.discoverPlaylistSearchPrompt, text: $page.query).textFieldStyle(.roundedBorder)
                        .onSubmit { page.submitQuery() }.accessibilityIdentifier("discover.playlists.query")
                    Button(DulcetStrings.search) { page.submitQuery() }.accessibilityIdentifier("discover.playlists.submit")
                }.padding(.horizontal, DulcetSpacing.md)
            }
            ScrollView {
                LazyVStack(alignment: .leading, spacing: DulcetSpacing.md) {
                    if page.route == .playlists, page.hasPage, page.answerQuery != page.submittedQuery {
                        Text(page.answerQuery.isEmpty ? DulcetStrings.discoverShowingAllPlaylists : DulcetStrings.discoverShowingResults(page.answerQuery)).font(.caption)
                    }
                    if let summary = page.playlist?.summary { DulcetDiscoverPlaylistLabel(summary: summary) }
                    DulcetDiscoverStatusView(status: status, prefix: prefix) { page.load() }
                    DulcetDiscoverShelfPlaceholder(phase: placeholderPhase,
                        emptyText: emptyText, prefix: prefix)
                    ForEach(page.shelf?.items ?? [], id: \.id) { item in
                        itemView(item, id: prefix + ".item." + item.id).id(item.id)
                    }
                    ForEach(page.playlists?.items ?? [], id: \.id) { summary in
                        Button { store.pushReaderPage(.discoverPage(.playlist(summary.id))) } label: { DulcetDiscoverPlaylistLabel(summary: summary) }
                            .buttonStyle(.plain).accessibilityIdentifier("discover.playlists.item." + summary.id).id(summary.id)
                    }
                    ForEach(page.playlist?.entries ?? [], id: \.position) { entry in
                        VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                            Text(DulcetStrings.discoverSongPosition(entry.position)).font(.caption).dulcetForeground(.secondaryTextOnWindow)
                            itemView(entry.item, id: prefix + ".entry.\(entry.position)")
                        }.id(String(entry.position))
                    }
                    if page.nextCursor != nil {
                        Button(DulcetStrings.discoverLoadMore) { page.more() }.disabled(page.loading).accessibilityIdentifier(prefix + ".more").id("more")
                    }
                    Text(DulcetStrings.discoverCredit).font(.caption)
                }.padding(DulcetSpacing.md).frame(maxWidth: .infinity, alignment: .leading).scrollTargetLayout()
            }.scrollPosition(id: $page.scrollID, anchor: .top)
        }
        .dulcetDiscoverConnection(status, prefix: prefix) { page.load() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(prefix).navigationTitle(title).dulcetForeground(.primaryTextOnWindow)
        .onAppear { model.open(); page.open() }.onDisappear { page.close(); model.close() }
        .onChange(of: store.librarySession?.isOnline) { _, online in
            if online == true, page.error?.code == "offline" { page.load() }
        }
    }
    private func itemView(_ item: DulcetDiscoverItem, id: String) -> some View {
        DulcetDiscoverShelfItem(model: model, item: item, source: page.source, identifier: id,
            navigate: { store.pushReaderPage(.discoverPage(.metadata($0, page.source))) }, openLibrary: store.openDiscoverLibrary)
    }
}

struct DulcetDiscoverHomeDestination: View {
    @Environment(DulcetPresentationStore.self) private var store
    var route: DulcetDiscoverHomeRoute?
    var body: some View {
        if let session = store.librarySession, let publication = session.discoverPublication,
           publication.access.discoverAvailable, let reader = session.discover {
            Group {
                if let route {
                    switch route {
                    case let .metadata(destination, source):
                        DulcetDiscoverDetailView(reader: reader, destination: destination, openLibrary: store.openDiscoverLibrary,
                            openMetadata: { store.pushReaderPage(.discoverPage(.metadata($0, source))) }, wishSourceOverride: source)
                    default: DulcetDiscoverListView(page: store.discoverNavigation.page(route, reader: reader))
                    }
                } else {
                    DulcetDiscoverHomeView(reader: reader, navigation: store.discoverNavigation,
                                           initialPublication: publication)
                }
            }.id(session.readerGeneration)
        }
    }
}
/// Discover's own layout tokens: the cover-led tile, its caption and the wish mark on the cover.
enum DulcetDiscoverMetrics {
    /// A shelf tile's cover, square, or a circle for an artist.
    static let tileSide: CGFloat = 156
    /// Between a tile's title and its quiet second line.
    static let captionLineSpacing: CGFloat = 2
    /// Pulls the wish mark in from the edge of a circular artist cover so it sits on the circle.
    static let circleMarkInset: CGFloat = 6
    /// Padding around the 30 pt wish mark so the tap target reaches 44 pt.
    static let markHitInset: CGFloat = 7
    /// The default artwork side for a Discover row.
    static let rowArtworkSide: CGFloat = 48
    /// Corner radius for Discover artwork `size` points wide: 10 pt on tiles, 8 pt on rows.
    static func artworkCornerRadius(forSize size: CGFloat) -> CGFloat { size > 80 ? 10 : 8 }
}
#endif
