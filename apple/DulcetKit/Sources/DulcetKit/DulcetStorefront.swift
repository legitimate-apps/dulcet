#if os(macOS) || os(iOS)
import SwiftUI

/// The sizes behind New's cards and song grids.
enum DulcetStorefrontMetrics {
    /// A card's picture is wide, as Music's are: the shape an artist's photo keeps a face in.
    static let pictureHeightPerWidth: CGFloat = 0.62
    static let maximumCardWidth: CGFloat = 440
    static let cornerRadius: CGFloat = 12
    /// The album's cover over the corner of its artist's photo.
    static let cornerCoverSize: CGFloat = 48
    /// How far up a card its caption's shade reaches.
    static let shadeStart: CGFloat = 0.45
    static let shadeOpacity: CGFloat = 0.72
    /// Songs in one column before the grid continues to the side.
    static let songsPerColumn = 4
    static let rankColumnWidth: CGFloat = 24

    /// One card, or one column of songs, and a peek of the next.
    static func cardWidth(pageWidth: CGFloat, inset: CGFloat) -> CGFloat {
        max(200, min(maximumCardWidth, pageWidth - inset * 2 - DulcetListenNowHeroMetrics.nextCardPeek + DulcetSpacing.md))
    }
}

/// One of the wide cards at the top of New.
struct DulcetStorefrontCard: Identifiable, Hashable, Sendable {
    let label: String
    let item: DulcetReaderItem
    let caption: String
    var id: DulcetProviderItemID { item.id }

    /// How many cards each source gives.
    private static let newReleases = 3
    private static let fallback = 3

    /// Three new releases, one album worth meeting and one for the season. A server that offers none
    /// of those shelves gets cards from what was just added to it. Nothing until those shelves
    /// have answered, so a card is never swapped for another under the listener.
    static func plan(_ shelves: [DulcetListenNowShelf: [DulcetReaderItem]],
                     outcomes: [DulcetListenNowShelf: DulcetShelfOutcome],
                     now: Date = .now, calendar: Calendar = .current) -> [Self] {
        let sources: [DulcetListenNowShelf] = [.newReleases, .essentials, .christmas]
        guard sources.allSatisfy({ (outcomes[$0] ?? .waiting) != .waiting }) else { return [] }
        var used = Set<DulcetProviderItemID>()
        func take(_ shelf: DulcetListenNowShelf, _ count: Int, label: (DulcetReaderItem) -> String) -> [Self] {
            // An eager loop: a lazy filter asks its question of one item more than once, and `used`
            // would answer differently the second time.
            var cards: [Self] = []
            for item in shelves[shelf] ?? [] where cards.count < count && item.kind == .album {
                guard used.insert(item.id).inserted else { continue }
                cards.append(Self(label: label(item), item: item,
                    caption: caption(item, dated: shelf == .newReleases, now: now, calendar: calendar)))
            }
            return cards
        }
        let cards = take(.newReleases, newReleases, label: releaseLabel)
            + take(.essentials, 1) { _ in DulcetStrings.newLabelUnplayed }
            + take(.christmas, 1) { _ in DulcetStrings.newLabelSeason }
        guard cards.isEmpty else { return cards }
        return take(.newest, fallback) { _ in DulcetStrings.newLabelJustAdded }
            + take(.random, 1) { _ in DulcetStrings.newLabelFromServer }
    }

    private static func releaseLabel(_ item: DulcetReaderItem) -> String {
        let types = item.releaseTypes.map { $0.lowercased() }
        if types.contains("ep") { return DulcetStrings.newLabelEP }
        return types.contains("single") ? DulcetStrings.newLabelSingle : DulcetStrings.newLabelAlbum
    }

    private static func caption(_ item: DulcetReaderItem, dated: Bool, now: Date, calendar: Calendar) -> String {
        guard let count = item.songCount, count > 0 else { return String() }
        let songs = DulcetStrings.readerCount(.tracks, count)
        if dated, let date = DulcetReleaseDay.text(item.releaseDate, width: .wide, now: now, calendar: calendar) {
            return DulcetStrings.newOutOnServer(date, songs)
        }
        return DulcetStrings.newOnServer(songs)
    }
}

/// A full `YYYY-MM-DD` as a listener reads it: the year only when it is not this one.
enum DulcetReleaseDay {
    static func date(_ value: String?, calendar: Calendar = .current) -> Date? {
        let parts = (value ?? String()).split(separator: "-").compactMap { Int($0) }
        guard parts.count == 3 else { return nil }
        return calendar.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2]))
    }

    static func text(_ value: String?, width: Date.FormatStyle.Symbol.Month, now: Date = .now,
                     calendar: Calendar = .current) -> String? {
        guard let date = date(value, calendar: calendar) else { return nil }
        let style = Date.FormatStyle(calendar: calendar, timeZone: calendar.timeZone).month(width).day()
        return calendar.isDate(date, equalTo: now, toGranularity: .year) ? date.formatted(style) : date.formatted(style.year())
    }

    /// "Released Dec 4", or "Out Jan 8" for a record still to come.
    static func line(_ value: String?, now: Date = .now, calendar: Calendar = .current) -> String? {
        guard let date = date(value, calendar: calendar),
              let text = text(value, width: .abbreviated, now: now, calendar: calendar) else { return nil }
        return date > now ? DulcetStrings.newOut(text) : DulcetStrings.newReleased(text)
    }
}

/// New: what came out, what was added, and what on the server this listener has not met yet.
/// Every shelf is the same kind of shelf Home draws, and one the server has nothing for is absent.
struct DulcetStorefrontView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var serverReadFailed = false
    @State private var shownItems: [DulcetListenNowShelf: [DulcetReaderItem]] = [:]
    @State private var outcomes: [DulcetListenNowShelf: DulcetShelfOutcome] = [:]

    static let shelves: [DulcetListenNowShelf] = [.newSongs, .newReleases, .newest, .essentials, .topSongs, .christmas, .hiRes]
    private static let cardShelves: Set<DulcetListenNowShelf> = [.newReleases, .essentials, .christmas, .newest, .random]

    var body: some View {
        DulcetReaderPage(title: DulcetSidebarDestination.browse.windowTitle, sectionSpacing: 0) { width in
            DulcetStorefrontCards(cards: DulcetStorefrontCard.plan(shownItems, outcomes: outcomes), width: width)
            DulcetShelfPageState(outcomes: outcomes, shelves: Self.shelves + [.random]) { EmptyView() }
            ForEach(Self.shelves) { shelf in
                DulcetListenNowShelfView(shelf: shelf, width: width)
            }
            if store.librarySession?.discoverPublication?.access.discoverAvailable == true,
               let reader = store.librarySession?.discover {
                DulcetStorefrontNotOnServer(reader: reader, width: width)
                    .id(store.librarySession?.readerGeneration)
            }
            DulcetListenNowShelfView(shelf: .random, width: width)
            explore
        }
        .onPreferenceChange(DulcetListenNowShelfItems.self) { items in
            let items = items.filter { Self.cardShelves.contains($0.key) }
            if items != shownItems { shownItems = items }
        }
        .onPreferenceChange(DulcetShelfOutcomes.self) { if $0 != outcomes { outcomes = $0 } }
        .onPreferenceChange(DulcetReaderServerFailure.self) { serverReadFailed = $0 }
        .refreshable { store.librarySession?.reconnect() }
#if os(macOS)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button(DulcetStrings.homeRefresh, systemImage: "arrow.clockwise") { store.librarySession?.reconnect() }
                    .keyboardShortcut("r", modifiers: .command)
                    .accessibilityIdentifier("dulcet.new.refresh")
            }
        }
#endif
        .accessibilityIdentifier("dulcet.new")
        .dulcetAccountStatusBar(serverReadFailed: serverReadFailed)
        .environment(\.dulcetAccountMessageShown,
            store.readerConnectionIndicator(serverReadFailed: serverReadFailed) != nil)
    }

    private var explore: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(DulcetStrings.newMoreToExplore)
                .font(.title2.bold())
                .accessibilityAddTraits(.isHeader)
                .padding(.bottom, DulcetSpacing.xs)
            ForEach([DulcetLibrarySection.genres, .artists, .albums]) { section in
                DulcetReaderHomeLink(title: section.title, symbolName: section.symbolName,
                    identifier: "dulcet.reader.section.\(section.rawValue)") { store.pushReaderPage(.section(section)) }
            }
            DulcetReaderHomeLink(title: DulcetStrings.librarySongs, symbolName: "music.note",
                identifier: "dulcet.library.songs") { store.pushReaderPage(.songs) }
            if store.librarySession?.discoverPublication?.access.discoverAvailable == true {
                DulcetReaderHomeLink(title: DulcetStrings.discoverTitle, symbolName: DulcetSidebarDestination.discover.symbolName,
                    identifier: "discover.destination") { store.pushReaderPage(.discoverPage(nil)) }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.new.explore")
    }
}

/// The wide cards that page sideways at the top of New.
private struct DulcetStorefrontCards: View {
    let cards: [DulcetStorefrontCard]
    let width: CGFloat

    var body: some View {
        if !cards.isEmpty {
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
            let cardWidth = DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                    ForEach(Array(cards.enumerated()), id: \.element.id) { index, card in
                        DulcetStorefrontCardView(card: card, width: cardWidth, index: index)
                    }
                }
                .scrollTargetLayout()
            }
            .scrollTargetBehavior(.viewAligned)
            .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
            .dulcetReleasesFarCovers()
            .padding(.bottom, DulcetSpacing.lg)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.new.cards")
        }
    }
}

private struct DulcetStorefrontCardView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let card: DulcetStorefrontCard
    let width: CGFloat
    let index: Int

    private var lines: Int { dynamicTypeSize.isAccessibilitySize ? 2 : 1 }

    var body: some View {
        Button {
            if let route = card.item.route { store.pushReaderPage(route) }
        } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                // Every card's words take the same room, so the pictures stay on one line.
                VStack(alignment: .leading, spacing: 0) {
                    Text(card.label.localizedUppercase)
                        .font(.caption2.weight(.semibold))
                        .dulcetForeground(.accentTextOnWindow)
                        .lineLimit(lines, reservesSpace: true)
                    Text(verbatim: card.item.displayTitle)
                        .font(.title3)
                        .dulcetForeground(.primaryTextOnWindow)
                        .lineLimit(lines, reservesSpace: true)
                    Text(verbatim: card.item.artistName ?? String())
                        .font(.title3)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(lines, reservesSpace: true)
                }
                .multilineTextAlignment(.leading)
                picture
            }
            .frame(width: width, alignment: .leading)
            .contentShape(Rectangle())
        }
        .dulcetMediaButtonStyle(hover: .lift)
        .accessibilityElement(children: .ignore)
        .accessibilityAddTraits(.isButton)
        .accessibilityLabel([card.label, card.item.displayTitle, card.item.artistName ?? String(), card.caption]
            .filter { !$0.isEmpty }.joined(separator: ", "))
        .accessibilityIdentifier("dulcet.new.card.\(index)")
        .dulcetReaderItemContextMenu(card.item)
    }

    @ViewBuilder private var picture: some View {
        let height = width * DulcetStorefrontMetrics.pictureHeightPerWidth
        Group {
            if let artist = card.item.artistID {
                DulcetReaderScreen(query: .artist(rawID: artist.rawID)) { model in
                    DulcetStorefrontPicture(card: card, photo: model.window?.header?.artwork, width: width, height: height)
                }
            } else {
                DulcetStorefrontPicture(card: card, photo: nil, width: width, height: height)
            }
        }
        .frame(width: width, height: height)
        .clipShape(RoundedRectangle(cornerRadius: DulcetStorefrontMetrics.cornerRadius, style: .continuous))
    }
}

/// The artist's photo with the album's cover in its corner, or the cover on its own colour when
/// the server has no real photo.
private struct DulcetStorefrontPicture: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let card: DulcetStorefrontCard
    let photo: DulcetArtwork?
    let width: CGFloat
    let height: CGFloat
    @State private var withoutPhoto: DulcetArtworkReference?

    var body: some View {
        ZStack(alignment: .bottomLeading) {
            if let photo, let reference = photo.remoteReference, reference != withoutPhoto {
                DulcetArtworkView(artwork: photo, size: width, role: .artist, roundsCorners: false,
                                  onNoPicture: { withoutPhoto = $0 })
                    // Faces sit in the upper half of a portrait.
                    .frame(width: width, height: height, alignment: .top)
                    .clipped()
                    .overlay {
                        LinearGradient(stops: [
                            .init(color: .clear, location: DulcetStorefrontMetrics.shadeStart),
                            .init(color: .black.opacity(DulcetStorefrontMetrics.shadeOpacity), location: 1),
                        ], startPoint: .top, endPoint: .bottom)
                    }
                HStack(spacing: DulcetSpacing.sm) {
                    DulcetArtworkView(artwork: card.item.artwork, size: DulcetStorefrontMetrics.cornerCoverSize)
                    caption(lines: 2)
                }
                .padding(DulcetSpacing.sm)
            } else {
                DulcetPlayerBackdrop(artwork: card.item.artwork)
                HStack(spacing: DulcetSpacing.md) {
                    DulcetArtworkView(artwork: card.item.artwork, size: height, roundsCorners: false)
                    caption(lines: 5).padding(.trailing, DulcetSpacing.sm)
                    Spacer(minLength: 0)
                }
            }
        }
        .frame(width: width, height: height)
        .onChange(of: store.librarySession?.isOnline) { _, _ in withoutPhoto = nil }
    }

    private func caption(lines: Int) -> some View {
        Text(card.caption)
            .font(.subheadline)
            .dulcetForeground(.primaryTextOnArtworkTint)
            .multilineTextAlignment(.leading)
            .lineLimit(dynamicTypeSize.isAccessibilitySize ? lines + 1 : lines)
            .minimumScaleFactor(0.7)
    }
}

/// Songs in columns of four that page sideways, as Music lists them. A tap plays from that song on.
struct DulcetShelfSongGrid: View {
    let window: DulcetLibraryWindow
    let shelf: DulcetListenNowShelf
    let width: CGFloat

    var body: some View {
        let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
        let columnWidth = DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset)
        let columns = stride(from: 0, to: window.items.count, by: DulcetStorefrontMetrics.songsPerColumn).map { $0 }
        ScrollView(.horizontal, showsIndicators: false) {
            LazyHStack(alignment: .top, spacing: DulcetSpacing.md) {
                ForEach(columns, id: \.self) { start in
                    VStack(spacing: 0) {
                        ForEach(start..<min(start + DulcetStorefrontMetrics.songsPerColumn, window.items.count), id: \.self) { index in
                            if index > start { Divider() }
                            DulcetShelfSongRow(item: window.items[index], rank: shelf == .topSongs ? index + 1 : nil,
                                window: window, shelf: shelf, index: index)
                        }
                    }
                    .frame(width: columnWidth)
                }
            }
            .scrollTargetLayout()
        }
        .scrollTargetBehavior(.viewAligned)
        .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
    }
}

private struct DulcetShelfSongRow: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ScaledMetric(relativeTo: .body) private var rankWidth = DulcetStorefrontMetrics.rankColumnWidth
    private var metrics = DulcetSongRowMetrics()
    let item: DulcetReaderItem
    let rank: Int?
    let window: DulcetLibraryWindow
    let shelf: DulcetListenNowShelf
    let index: Int

    init(item: DulcetReaderItem, rank: Int?, window: DulcetLibraryWindow, shelf: DulcetListenNowShelf, index: Int) {
        self.item = item; self.rank = rank; self.window = window; self.shelf = shelf; self.index = index
    }

    private var lines: Int { dynamicTypeSize.isAccessibilitySize ? 2 : 1 }

    var body: some View {
        let track = item.playableTrack
        let playable = track != nil && !item.isUnavailableOffline
        HStack(spacing: DulcetSpacing.xs) {
            Button { if let track { play(track) } } label: {
                HStack(spacing: DulcetSpacing.sm) {
                    if let rank {
                        Text(rank.formatted())
                            .font(.body.weight(.semibold).monospacedDigit())
                            .dulcetForeground(.primaryTextOnWindow)
                            .frame(minWidth: rankWidth)
                    }
                    DulcetArtworkView(artwork: item.artwork, size: DulcetMetrics.rowArtworkSize, muted: !playable)
                    VStack(alignment: .leading, spacing: 0) {
                        Text(verbatim: item.displayTitle)
                            .font(.body)
                            .dulcetForeground(!playable ? .secondaryTextOnWindow
                                : track.map(store.isNowPlaying) == true ? .accentTextOnWindow : .primaryTextOnWindow)
                            .lineLimit(lines, reservesSpace: true)
                        Text(verbatim: item.artistName ?? String())
                            .font(.subheadline)
                            .dulcetForeground(.secondaryTextOnWindow)
                            .lineLimit(1, reservesSpace: true)
                    }
                    Spacer(minLength: 0)
                }
                .multilineTextAlignment(.leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(!playable)
            .accessibilityElement(children: .ignore)
            .accessibilityAddTraits(.isButton)
            .accessibilityLabel([rank.map { $0.formatted() } ?? String(), item.displayTitle, item.artistName ?? String()]
                .filter { !$0.isEmpty }.joined(separator: ", "))
            .accessibilityIdentifier("dulcet.listenNow.\(shelf.rawValue).track.\(index)")
            if let target = item.favouriteTarget {
                DulcetMyLibraryButton(target: target, albumRawID: item.albumID?.rawID, style: .row, itemTitle: item.displayTitle)
            }
        }
        .padding(.vertical, DulcetSpacing.xxs)
        .frame(minHeight: DulcetMetrics.rowMinHeight(artwork: true))
        .modifier(DulcetShelfSongMenu(item: item, play: play))
    }

    private func play(_ track: DulcetTrack) {
        store.playReaderTracks(window.playableTracks, startingAt: track,
            sourceKind: .library, sourceID: nil, sourceName: shelf.title)
    }
}

private struct DulcetShelfSongMenu: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    let play: (DulcetTrack) -> Void
    @ViewBuilder func body(content: Content) -> some View {
        if let track = item.playableTrack {
            content.dulcetTrackContextMenu(track: track.replacingDownloadState(store.downloadState(for: track)),
                onPlay: item.isUnavailableOffline ? nil : { play(track) }, publishedRating: item.rating,
                onDownload: store.downloadAction(for: track))
        } else {
            content
        }
    }
}

/// Discover's new releases by artists already on the server, each with its wish button.
private struct DulcetStorefrontNotOnServer: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var model: DulcetDiscoverModel
    let width: CGFloat

    init(reader: any DulcetDiscoverReading, width: CGFloat) {
        _model = State(initialValue: .init(reader: reader))
        self.width = width
    }

    var body: some View {
        let shelf = DulcetDiscoverShelf.newReleases
        let state = model.publication?.home?.shelves.first { $0.id == shelf.rawValue }
        // A concrete view stays up before the first answer, so `onAppear` can ask for it.
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if let page = state?.page, !page.items.isEmpty {
                let source = DulcetWishSource(type: "shelf", id: shelf.rawValue)
                DulcetShelfHeader(title: DulcetStrings.newNotOnServer, subtitle: DulcetStrings.newNotOnServerSubtitle,
                                  identifier: "dulcet.new.notOnServer.all") {
                    store.pushReaderPage(.discoverPage(nil))
                }
                ScrollView(.horizontal, showsIndicators: false) {
                    LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                        ForEach(page.items, id: \.id) { item in
                            DulcetDiscoverShelfItem(model: model, item: item, source: source,
                                identifier: "dulcet.new.notOnServer.item.\(item.id)", style: .tile,
                                refreshedAt: page.age.fromDeviceCache || page.refreshError != nil ? nil : page.age.receivedAt,
                                releaseText: DulcetReleaseDay.line(item.releaseDate),
                                navigate: { store.pushReaderPage(.discoverPage(.metadata($0, source))) },
                                openLibrary: store.openDiscoverLibrary)
                        }
                    }
                }
                .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
                .padding(.bottom, DulcetSpacing.md)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.new.notOnServer")
        .onAppear { model.open(); model.reader.openHome() }
        .onDisappear { model.close() }
    }
}
#endif
