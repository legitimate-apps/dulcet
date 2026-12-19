#if os(macOS) || os(iOS)
import SwiftUI

/// The sizes behind New's cards and song grids.
enum DulcetStorefrontMetrics {
    /// A card's picture is wide, as Music's are: the shape an artist's photo keeps a face in.
    static let pictureHeightPerWidth: CGFloat = 0.62
    static let maximumCardWidth: CGFloat = 440
    static let cornerRadius: CGFloat = 12
    /// Where a square photo is cut to that shape: the share of what is lost that goes from the top.
    /// Faces sit a little above the middle, and the caption covers the bottom.
    static let photoCrop: CGFloat = 0.4
    /// How long the first cards wait to learn which artists have a photo.
    static let photoWait: Duration = .seconds(4)
    /// The album's cover over the corner of its artist's photo.
    static let cornerCoverSize: CGFloat = 48
    /// The shade behind a card's caption: where it starts, and where it is full, at the caption's top.
    static let shadeStart: CGFloat = 0.5
    static let shadeFull: CGFloat = 0.8
    static let shadeOpacity: CGFloat = 0.62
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
    let shelf: DulcetListenNowShelf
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
                cards.append(Self(shelf: shelf, label: label(item), item: item,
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

    /// The same cards with those of an artist whose photo the server has ahead of the others from
    /// their shelf: the row opens on a face when it can.
    static func leadingWithPhotos(_ cards: [Self], photos: [DulcetProviderItemID: Bool]) -> [Self] {
        var shelves: [DulcetListenNowShelf] = []
        for card in cards where !shelves.contains(card.shelf) { shelves.append(card.shelf) }
        return shelves.flatMap { shelf in
            let group = cards.filter { $0.shelf == shelf }
            // One still unanswered comes before one known to have none.
            return [true, nil, false].flatMap { answer in group.filter { photos[$0.id] == answer } }
        }
    }

    /// The albums a shelf of New puts last, because the cards above it have them. Until every source of
    /// the cards has answered, the newest releases stand in for them: they are always the first cards.
    /// Just Added also leaves the first two of New Releases, drawn right above it, for later.
    static func shownAbove(_ shelf: DulcetListenNowShelf, cards: [Self],
                           shelves: [DulcetListenNowShelf: [DulcetReaderItem]]) -> Set<DulcetProviderItemID> {
        guard shelf == .newReleases || shelf == .newest else { return [] }
        let releases = shelves[.newReleases] ?? []
        let onCards = cards.isEmpty ? Set(releases.prefix(newReleases).map(\.id)) : Set(cards.map(\.id))
        guard shelf == .newest else { return onCards }
        return onCards.union(DulcetListenNowPicks.arranged(releases, shownAbove: onCards).prefix(2).map(\.id))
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
            return DulcetStrings.newCardCaption(date, songs)
        }
        return songs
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
            let cards = DulcetStorefrontCard.plan(shownItems, outcomes: outcomes)
            DulcetStorefrontCards(cards: cards, width: width)
            DulcetShelfPageState(outcomes: outcomes, shelves: Self.shelves + [.random]) { EmptyView() }
            ForEach(Self.shelves) { shelf in
                DulcetListenNowShelfView(shelf: shelf, width: width,
                    shownAbove: DulcetStorefrontCard.shownAbove(shelf, cards: cards, shelves: shownItems))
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
    /// Which cards' artists have a photo, as each answer comes.
    @State private var photos: [DulcetProviderItemID: DulcetArtistPhoto] = [:]
    /// The cards whose order is settled. Until then quiet shapes hold their place, so none trades
    /// places under the listener.
    @State private var settled: [DulcetStorefrontCard] = []

    private var leadingGroup: [DulcetStorefrontCard] { cards.filter { $0.shelf == cards.first?.shelf } }

    private func settle() {
        settled = DulcetStorefrontCard.leadingWithPhotos(cards, photos: photos.mapValues { $0.artwork != nil })
    }

    private func settleWhenKnown() {
        if Set(settled) != Set(cards), leadingGroup.allSatisfy({ photos[$0.id] != nil }) { settle() }
    }

    var body: some View {
        if !cards.isEmpty {
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
            let cardWidth = DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset)
            let ready = Set(settled) == Set(cards)
            ScrollView(.horizontal, showsIndicators: false) {
                // Five cards at most. Their words can take different heights; the pictures line up.
                HStack(alignment: .bottom, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                    ForEach(Array((ready ? settled : cards).enumerated()), id: \.element.id) { index, card in
                        DulcetStorefrontCardView(card: card, photo: photos[card.id], width: cardWidth, index: index)
                    }
                }
                .scrollTargetLayout()
            }
            .scrollTargetBehavior(.viewAligned)
            .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
            .dulcetReleasesFarCovers()
            .opacity(ready ? 1 : 0)
            .overlay(alignment: .bottomLeading) {
                if !ready {
                    HStack(spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                        ForEach(0..<2, id: \.self) { _ in
                            RoundedRectangle(cornerRadius: DulcetStorefrontMetrics.cornerRadius, style: .continuous)
                                .fill(Color.dulcetControl)
                                .frame(width: cardWidth, height: cardWidth * DulcetStorefrontMetrics.pictureHeightPerWidth)
                        }
                    }
                    .frame(width: width, alignment: .leading)
                    .accessibilityHidden(true)
                }
            }
            .background {
                ForEach(cards) { card in
                    DulcetArtistPhotoQuestion(artist: card.item.artistID, size: cardWidth) { photos[card.id] = $0 }
                }
            }
            .onChange(of: photos) { _, _ in settleWhenKnown() }
            .task(id: cards) {
                settleWhenKnown()
                try? await Task.sleep(for: DulcetStorefrontMetrics.photoWait)
                if !Task.isCancelled, Set(settled) != Set(cards) { settle() }
            }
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
    let photo: DulcetArtistPhoto?
    let width: CGFloat
    let index: Int

    private var lines: Int { dynamicTypeSize.isAccessibilitySize ? 2 : 1 }
    private var spoken: String {
        [card.label, card.item.displayTitle, card.item.artistName ?? String(), card.caption]
            .filter { !$0.isEmpty }.joined(separator: ", ")
    }

    var body: some View {
        Button {
            if let route = card.item.route { store.pushReaderPage(route) }
        } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                VStack(alignment: .leading, spacing: 0) {
                    Text(card.label.localizedUppercase)
                        .font(.caption2.weight(.semibold))
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(lines)
                    Text(verbatim: card.item.displayTitle)
                        .font(.title3)
                        .dulcetForeground(.primaryTextOnWindow)
                        .lineLimit(lines)
                    Text(verbatim: card.item.artistName ?? String())
                        .font(.title3)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(lines)
                }
                .multilineTextAlignment(.leading)
                picture
                // At the accessibility sizes the line would cover the picture, so it goes under it.
                if dynamicTypeSize.isAccessibilitySize, !card.caption.isEmpty {
                    Text(card.caption)
                        .font(.subheadline)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .frame(width: width, alignment: .leading)
            .contentShape(Rectangle())
        }
        .dulcetMediaButtonStyle(hover: .lift)
        .accessibilityElement(children: .ignore)
        .accessibilityAddTraits(.isButton)
        .accessibilityLabel(spoken)
        .accessibilityIdentifier("dulcet.new.card.\(index)")
        .dulcetReaderItemContextMenu(card.item)
    }

    private var picture: some View {
        DulcetStorefrontPicture(card: card, photo: photo, width: width,
                                height: width * DulcetStorefrontMetrics.pictureHeightPerWidth)
            .clipShape(RoundedRectangle(cornerRadius: DulcetStorefrontMetrics.cornerRadius, style: .continuous))
    }
}

/// What the server has for an artist's picture.
private enum DulcetArtistPhoto: Equatable {
    case photo(DulcetArtwork)
    /// The server has none, or only its stock one.
    case none
    /// The question could not be answered; a later try may still find a photo.
    case failed

    var artwork: DulcetArtwork? { if case let .photo(artwork) = self { artwork } else { nil } }
}

/// Asks whether the server has a real photo of an artist, which also has it ready for the card.
private struct DulcetArtistPhotoQuestion: View {
    let artist: DulcetProviderItemID?
    let size: CGFloat
    let answer: (DulcetArtistPhoto) -> Void

    var body: some View {
        if let artist {
            DulcetReaderScreen(query: .artist(rawID: artist.rawID)) { model in
                if let artwork = model.window?.header?.artwork, artwork.remoteReference != nil {
                    DulcetArtistPhotoLoad(artwork: artwork, size: size, answer: answer)
                } else {
                    Color.clear.onChange(of: model.window?.freshness, initial: true) { _, freshness in
                        switch freshness {
                        case nil, .loading: break
                        case .unavailable: answer(.failed)
                        case .live, .cached: answer(.none)
                        }
                    }
                }
            }
            .frame(width: 0, height: 0)
            .accessibilityHidden(true)
        } else {
            Color.clear.onAppear { answer(.none) }
        }
    }
}

private struct DulcetArtistPhotoLoad: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.displayScale) private var displayScale
    let artwork: DulcetArtwork
    let size: CGFloat
    let answer: (DulcetArtistPhoto) -> Void
    @State private var operation: (any DulcetArtworkFetchOperation)?
    @State private var tries = 0
    @State private var retry: Task<Void, Never>?

    var body: some View {
        Color.clear
            .onAppear(perform: load)
            .onChange(of: store.librarySession?.isOnline) { _, online in
                if online == true, operation == nil { tries = 0; load() }
            }
            .onDisappear { operation?.cancel(); operation = nil; retry?.cancel() }
    }

    private func load() {
        guard let reference = artwork.remoteReference else { return answer(.none) }
        let bucket = DulcetArtworkSizeBucket.containing(pixelSize: size * displayScale)
        if let image = store.cachedArtwork(reference, sizeBucket: bucket) {
            return answer(DulcetStockArtistImage.isStock(image) ? .none : .photo(artwork))
        }
        operation = store.loadArtwork(reference, sizeBucket: bucket) { outcome in
            operation = nil
            switch outcome {
            case .loaded, .loadedFromOtherSize:
                let stock = store.cachedArtwork(reference, sizeBucket: bucket).map(DulcetStockArtistImage.isStock) ?? false
                answer(stock ? .none : .photo(artwork))
            case .unavailable:
                answer(.none)
            case .failed:
                answer(.failed)
                guard tries < DulcetArtworkView.transientRetryDelays.count else { return }
                let delay = DulcetArtworkView.transientRetryDelays[tries]
                tries += 1
                retry = Task { @MainActor in
                    if (try? await Task.sleep(for: delay)) != nil { load() }
                }
            case .cancelled:
                break
            }
        }
    }
}

/// The artist's photo with the album's cover in its corner, or the cover itself when the server has
/// no real photo, cut to the same shape over one line of text. Quiet until that is known.
private struct DulcetStorefrontPicture: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let card: DulcetStorefrontCard
    let photo: DulcetArtistPhoto?
    let width: CGFloat
    let height: CGFloat

    var body: some View {
        ZStack(alignment: .bottomLeading) {
            Group {
                if let photo {
                    DulcetArtworkView(artwork: photo.artwork ?? card.item.artwork, size: width,
                                      role: photo.artwork == nil ? .cover : .artist, roundsCorners: false)
                        .offset(y: (height - width) * DulcetStorefrontMetrics.photoCrop)
                } else {
                    DulcetPlayerBackdrop.brightestField
                }
            }
            .frame(width: width, height: height, alignment: .top)
            .clipped()
            .overlay {
                if captioned {
                    LinearGradient(stops: [
                        .init(color: .clear, location: DulcetStorefrontMetrics.shadeStart),
                        .init(color: .black.opacity(DulcetStorefrontMetrics.shadeOpacity), location: DulcetStorefrontMetrics.shadeFull),
                    ], startPoint: .top, endPoint: .bottom)
                }
            }
            HStack(spacing: DulcetSpacing.sm) {
                if photo?.artwork != nil {
                    DulcetArtworkView(artwork: card.item.artwork, size: DulcetStorefrontMetrics.cornerCoverSize, showsBorder: true)
                }
                if captioned { caption }
            }
            .padding(DulcetSpacing.sm)
        }
        .frame(width: width, height: height)
    }

    private var captioned: Bool { !dynamicTypeSize.isAccessibilitySize && !card.caption.isEmpty }

    private var caption: some View {
        Text(card.caption)
            .font(.subheadline)
            .dulcetForeground(.primaryTextOnArtworkTint)
            .lineLimit(1)
            .minimumScaleFactor(0.8)
    }
}

/// Songs in columns of four that page sideways, as Music lists them. A tap plays from that song on.
struct DulcetShelfSongGrid: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let window: DulcetLibraryWindow
    let shelf: DulcetListenNowShelf
    let width: CGFloat

    var body: some View {
        let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
        let columnWidth = DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset)
        let columns = stride(from: 0, to: window.items.count, by: DulcetStorefrontMetrics.songsPerColumn).map { $0 }
        ScrollView(.horizontal, showsIndicators: false) {
            row {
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

    /// A lazy row takes its height from its first column, and every column is as tall as that one
    /// until the accessibility sizes let a title wrap.
    @ViewBuilder private func row<Columns: View>(@ViewBuilder _ columns: () -> Columns) -> some View {
        if dynamicTypeSize.isAccessibilitySize {
            HStack(alignment: .top, spacing: DulcetSpacing.md, content: columns)
        } else {
            LazyHStack(alignment: .top, spacing: DulcetSpacing.md, content: columns)
        }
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
    private var spoken: String {
        [rank.map { $0.formatted() } ?? String(), item.displayTitle, item.artistName ?? String()]
            .filter { !$0.isEmpty }.joined(separator: ", ")
    }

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
                    // At the accessibility sizes the words need the cover's room.
                    if !dynamicTypeSize.isAccessibilitySize {
                        DulcetArtworkView(artwork: item.artwork, size: DulcetMetrics.rowArtworkSize, muted: !playable)
                    }
                    VStack(alignment: .leading, spacing: 0) {
                        Text(verbatim: item.displayTitle)
                            .font(.body)
                            .dulcetForeground(!playable ? .secondaryTextOnWindow
                                : track.map(store.isNowPlaying) == true ? .accentTextOnWindow : .primaryTextOnWindow)
                            .lineLimit(lines)
                        Text(verbatim: item.artistName ?? String())
                            .font(.subheadline)
                            .dulcetForeground(.secondaryTextOnWindow)
                            .lineLimit(lines)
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
            .accessibilityLabel(spoken)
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
struct DulcetStorefrontNotOnServer: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var model: DulcetDiscoverModel
    let width: CGFloat
    private var tileWidth: CGFloat {
        DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: dynamicTypeSize.isAccessibilitySize)
    }

    init(reader: any DulcetDiscoverReading, width: CGFloat) {
        _model = State(initialValue: .init(reader: reader))
        self.width = width
    }

    /// Discover's own list is everybody's new releases. The heading here promises artists the listener already has
    /// and records the server doesn't, so a server that does not say whose artists it holds gets no shelf.
    static func shown(_ items: [DulcetDiscoverItem]) -> [DulcetDiscoverItem] {
        items.filter { $0.artistHeld && !["held", "partlyHeld"].contains($0.availability.status) }
    }

    var body: some View {
        let shelf = DulcetDiscoverShelf.newReleases
        let state = model.publication?.home?.shelves.first { $0.id == shelf.rawValue }
        // A concrete view stays up before the first answer, so `onAppear` can ask for it.
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if let page = state?.page, case let items = Self.shown(page.items), !items.isEmpty {
                let source = DulcetWishSource(type: "shelf", id: shelf.rawValue)
                DulcetShelfHeader(title: DulcetStrings.newNotOnServer,
                                  identifier: "dulcet.new.notOnServer.all") {
                    store.pushReaderPage(.discoverPage(nil))
                }
                ScrollView(.horizontal, showsIndicators: false) {
                    LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                        ForEach(items, id: \.id) { item in
                            DulcetDiscoverShelfItem(model: model, item: item, source: source,
                                identifier: "dulcet.new.notOnServer.item.\(item.id)", style: .tile, side: tileWidth,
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
