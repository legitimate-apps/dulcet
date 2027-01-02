#if os(iOS) || os(macOS)
import SwiftUI

/// Music from outside as a tile: the cover leads, the title and one quiet line sit under it, and whether it is here or
/// asked for is a small mark on the cover.
struct DulcetDiscoverShelfItem: View {
    static let tileSide = DulcetDiscoverMetrics.tileSide
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    @Environment(\.dulcetZoom) private var zoom
    @State private var zoomID = UUID()
    let model: DulcetDiscoverModel
    let item: DulcetDiscoverItem
    let source: DulcetWishSource
    let identifier: String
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
        store?.lastPageGrows(from: zoomID)
    }
    var body: some View {
        tile.dulcetZoomSource(zoomID, in: zoom).contextMenu {
            if canWish && !wished {
                Button(DulcetStrings.discoverWishFor(item.title), systemImage: "arrow.down.to.line") { model.add(item, source: source) }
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
                            if let artist = item.artist {
                                Text(verbatim: artist).font(.caption).lineLimit(1).dulcetForeground(.secondaryTextOnWindow)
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
    /// A wish already made, a held item, or the one quiet control to make a wish. Never a sentence.
    @ViewBuilder private var marks: some View {
        if canWish || (wished && !held) {
            DulcetRequestButton(item: item, model: model, source: source, identifiers: (identifier + ".wish", identifier + ".wished"))
        } else if held {
            badge("checkmark").accessibilityHidden(true).allowsHitTesting(false)
        }
    }
    private func badge(_ symbol: String) -> some View {
        Image(systemName: symbol).font(.footnote.weight(.semibold)).dulcetForeground(.primaryTextOnRegularMaterial)
            .frame(width: DulcetDiscoverMetrics.markSide, height: DulcetDiscoverMetrics.markSide).background(.regularMaterial, in: Circle())
            .padding(DulcetDiscoverMetrics.markHitInset).contentShape(Rectangle())
    }
    @ViewBuilder private var notes: some View {
        if row?.pending == true { Text(DulcetStrings.discoverWaiting).font(.caption) }
        if row?.error != nil || model.mutationError != nil { Text(DulcetStrings.discoverNotSaved).font(.caption) }
    }
}

/// A playlist from outside, by its picture.
struct DulcetDiscoverPlaylistTile: View {
    let summary: DulcetDiscoverPlaylistSummary
    let reader: any DulcetDiscoverReading
    var side: CGFloat = DulcetDiscoverMetrics.tileSide

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
            DulcetDiscoverArtworkView(reader: reader, artworkId: summary.artworkId, size: side, title: summary.title)
            VStack(alignment: .leading, spacing: DulcetDiscoverMetrics.captionLineSpacing) {
                Text(verbatim: summary.title).font(.subheadline.weight(.semibold)).lineLimit(1).dulcetForeground(.primaryTextOnWindow)
                if let creator = summary.creator { Text(verbatim: creator).font(.caption).lineLimit(1).dulcetForeground(.secondaryTextOnWindow) }
            }.frame(width: side, alignment: .leading)
        }.multilineTextAlignment(.leading).contentShape(Rectangle())
    }
}

/// The tile of a playlist from outside; its page grows out of it.
struct DulcetDiscoverPlaylistButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dulcetZoom) private var zoom
    @State private var zoomID = UUID()
    let summary: DulcetDiscoverPlaylistSummary
    let reader: any DulcetDiscoverReading
    let side: CGFloat

    var body: some View {
        Button { store.pushReaderPage(.discoverPage(.playlist(summary.id)), from: zoomID) } label: {
            DulcetDiscoverPlaylistTile(summary: summary, reader: reader, side: side)
        }
        .buttonStyle(.plain)
        .dulcetZoomSource(zoomID, in: zoom)
    }
}

/// All of a shelf from outside, or the songs of a playlist there.
struct DulcetDiscoverListView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Bindable var page: DulcetDiscoverListModel
    @State private var model: DulcetDiscoverModel
    init(page: DulcetDiscoverListModel) {
        self.page = page; _model = State(initialValue: .init(reader: page.reader))
    }
    private var shelf: DulcetDiscoverShelf? {
        if case let .shelf(id) = page.route { DulcetDiscoverShelf(rawValue: id) } else { nil }
    }
    private var prefix: String {
        switch page.route {
        case let .shelf(id): "discover.shelfList." + id
        case let .playlist(id): "discover.playlist." + id
        case .metadata: "discover.detail"
        }
    }
    private var title: String { shelf?.title ?? page.playlist?.summary.title ?? "" }
    private var status: DulcetDiscoverStatus {
        .init(age: page.age, error: page.error, connection: model.publication?.connection ?? "online")
    }
    var body: some View {
        DulcetReaderPage(title: title, titleInHeader: shelf == nil) { width in
            DulcetDiscoverStatusView(status: status, prefix: prefix) { page.again() }
            if page.hasPage {
                content(width: width)
                if page.nextCursor != nil {
                    // The list goes on by itself.
                    Group {
                        if page.error != nil {
                            Button(DulcetStrings.tryAgain) { page.again() }.dulcetForeground(.accentTextOnWindow)
                        } else {
                            ProgressView().onAppear { page.more() }
                        }
                    }
                    .frame(maxWidth: .infinity, minHeight: DulcetMetrics.minimumTouchTarget)
                    .accessibilityIdentifier(prefix + ".more")
                    .id(page.nextCursor)
                }
            } else if page.loading {
                ProgressView().frame(maxWidth: .infinity, minHeight: DulcetListenNowShelfMetrics.waitingHeight)
                    .accessibilityIdentifier(prefix + ".loading")
            }
        }
        .dulcetDiscoverConnection(status, prefix: prefix) { page.again() }
        .accessibilityIdentifier(prefix)
        .onAppear { model.open(); page.open() }.onDisappear { page.close(); model.close() }
        .onChange(of: store.librarySession?.isOnline) { _, online in
            if online == true, page.error?.code == "offline" { page.again() }
        }
    }

    @ViewBuilder private func content(width: CGFloat) -> some View {
        if let playlist = page.playlist {
            header(playlist.summary, songs: playlist.entries.map(\.item), width: width)
            songs(playlist.entries.map(\.item), name: playlist.summary.title)
        } else if shelf == .topSongs {
            songs(page.shelf?.items ?? [], name: title)
        } else if let answer = page.shelf {
            if !answer.playlists.isEmpty {
                DulcetArtworkGrid(items: answer.playlists, width: width) { playlist, _, side in
                    DulcetDiscoverPlaylistButton(summary: playlist, reader: model.reader, side: side)
                        .accessibilityIdentifier("discover.playlists.item." + playlist.id)
                }
            } else {
                DulcetArtworkGrid(items: shelf?.listed(answer.items) ?? answer.items, width: width) { item, _, side in
                    DulcetDiscoverShelfItem(model: model, item: item, source: page.source, identifier: prefix + ".item." + item.id, side: side,
                        releaseText: shelf == .newReleases ? DulcetReleaseDay.line(item.releaseDate) : nil,
                        navigate: { store.pushReaderPage(.discoverPage(.metadata($0, page.source))) }, openLibrary: store.openDiscoverLibrary)
                }
            }
        }
    }

    private func songs(_ songs: [DulcetDiscoverItem], name: String) -> some View {
        LazyVStack(alignment: .leading, spacing: 0) {
            Color.clear.frame(height: 0).dulcetServiceSongs()
            // A playlist can name one song twice: its place says which.
            ForEach(songs.indices, id: \.self) { index in
                if index > 0 { Divider() }
                DulcetOutsideSongRow(songs: songs, index: index, name: name, model: model, source: page.source)
            }
        }
    }

    private func header(_ summary: DulcetDiscoverPlaylistSummary, songs: [DulcetDiscoverItem], width: CGFloat) -> some View {
        let accessibilitySize = dynamicTypeSize.isAccessibilitySize
        let arrangement = DulcetDetailHeaderArrangement.forWidth(width, accessibilitySize: accessibilitySize)
        let service = store.serviceSongs
        let list = songs.map { DulcetOutsideSong(item: $0, ref: model.references(for: $0).first) }.filter { $0.ref != nil || service != nil }
        return DulcetDetailHeader(title: summary.title, titleIdentifier: "discover.playlist.title", arrangement: arrangement,
                                  artworkSize: arrangement.artworkSize(width: width, accessibilitySize: accessibilitySize)) { size in
            DulcetDiscoverArtworkView(reader: model.reader, artworkId: summary.artworkId, size: size, title: summary.title)
        } credit: {
            if let creator = summary.creator { Text(verbatim: creator).dulcetForeground(.secondaryTextOnWindow) }
        } accessory: {
            EmptyView()
        } actions: {
            if !list.isEmpty {
                HStack(spacing: DulcetSpacing.sm) {
                    DulcetHeaderPlayAction(isEnabled: true, isCollectionAction: true, isPlaying: false) { store.playOutside(list, name: summary.title) }
                        .accessibilityIdentifier("discover.playlist.play")
                    DulcetHeaderShuffleAction(isEnabled: true) { store.playOutside(list, shuffle: true, name: summary.title) }
                }
            }
        }
        .padding(.bottom, DulcetSpacing.md)
    }
}

struct DulcetDiscoverHomeDestination: View {
    @Environment(DulcetPresentationStore.self) private var store
    let route: DulcetDiscoverHomeRoute
    var body: some View {
        if let session = store.librarySession, let publication = session.discoverPublication,
           publication.access.discoverAvailable, let reader = session.discover {
            Group {
                if case let .metadata(destination, source) = route {
                    DulcetDiscoverDetailView(reader: reader, destination: destination, openLibrary: store.openDiscoverLibrary,
                        openMetadata: { store.pushReaderPage(.discoverPage(.metadata($0, source))) }, wishSourceOverride: source)
                } else {
                    DulcetDiscoverListView(page: store.discoverNavigation.page(route, reader: reader))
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
    static let markSide: CGFloat = 30
    /// Padding around the wish mark so the tap target reaches 44 pt.
    static let markHitInset: CGFloat = 7
    /// The default artwork side for a Discover row.
    static let rowArtworkSide: CGFloat = 48
    /// Corner radius for Discover artwork `size` points wide: 10 pt on tiles, 8 pt on rows.
    static func artworkCornerRadius(forSize size: CGFloat) -> CGFloat { size > 80 ? 10 : 8 }
}
#endif
