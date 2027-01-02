#if os(macOS) || os(iOS) || os(tvOS)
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
    /// How long an artist's photo takes to come up over the album's cover.
    static let photoFade: TimeInterval = 0.25
    /// How long a card waits to hear of a photo before it shows the album's cover instead.
    static let photoWait: Duration = .milliseconds(2500)
    /// The album's cover over the corner of its artist's photo.
#if os(tvOS)
    static let cornerCoverSize: CGFloat = 96
#else
    static let cornerCoverSize: CGFloat = 48
#endif
    /// The blur of a cover behind the cover itself, and the shade that keeps the caption readable on it.
    static let coverGroundBlur: CGFloat = 36
    static let coverGroundShade: CGFloat = 0.25
    /// The shade behind a card's caption: where it starts, and where it is full, at the caption's top.
    static let shadeStart: CGFloat = 0.5
    static let shadeFull: CGFloat = 0.8
    static let shadeOpacity: CGFloat = 0.62
    /// Songs in one column before the grid continues to the side.
    static let songsPerColumn = 4
#if os(tvOS)
    static let rankColumnWidth: CGFloat = 40
#else
    static let rankColumnWidth: CGFloat = 24
#endif

    /// One card, or one column of songs, and a peek of the next. Three and a peek on a television.
    static func cardWidth(pageWidth: CGFloat, inset: CGFloat) -> CGFloat {
#if os(tvOS)
        (pageWidth - inset * 2 - DulcetLibraryMetrics.shelfTileSpacing * 3) / 3
#else
        max(200, min(maximumCardWidth, pageWidth - inset * 2 - DulcetListenNowHeroMetrics.nextCardPeek + DulcetSpacing.md))
#endif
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

    /// Three new releases, one album worth meeting and one for the season, no two by one artist: a card is the
    /// artist's photo, and two of them side by side looked like a mistake. A server that offers none
    /// of those shelves gets cards from what was just added to it. The new releases are first, so
    /// they go up on their own answer; a later source only ever joins at the end, and none takes the
    /// place of another under the listener.
    static func plan(_ shelves: [DulcetListenNowShelf: [DulcetReaderItem]],
                     outcomes: [DulcetListenNowShelf: DulcetShelfOutcome],
                     now: Date = .now, calendar: Calendar = .current) -> [Self] {
        func isKnown(_ sources: DulcetListenNowShelf...) -> Bool { sources.allSatisfy { (outcomes[$0] ?? .waiting) != .waiting } }
        guard isKnown(.newReleases) else { return [] }
        var used: [DulcetReaderItem] = []
        func take(_ shelf: DulcetListenNowShelf, _ count: Int, label: (DulcetReaderItem) -> String) -> [Self] {
            let items = choose(count, from: shelves[shelf] ?? [], besides: used)
            used += items
            return items.map { Self(shelf: shelf, label: label($0), item: $0,
                                    caption: caption($0, dated: shelf == .newReleases, now: now, calendar: calendar)) }
        }
        var cards = take(.newReleases, newReleases, label: releaseLabel)
        if isKnown(.essentials) { cards += take(.essentials, 1) { _ in DulcetStrings.newLabelUnplayed } }
        if isKnown(.essentials, .christmas) { cards += take(.christmas, 1) { _ in DulcetStrings.newLabelSeason } }
        guard cards.isEmpty, isKnown(.essentials, .christmas) else { return cards }
        return take(.newest, fallback) { _ in DulcetStrings.newLabelJustAdded }
            + take(.random, 1) { _ in DulcetStrings.newLabelFromServer }
    }

    private static func choose(_ count: Int, from items: [DulcetReaderItem], besides used: [DulcetReaderItem]) -> [DulcetReaderItem] {
        var chosen: [DulcetReaderItem] = []
        for item in items where chosen.count < count && item.kind == .album {
            let isTaken = (used + chosen).contains { other in
                other.id == item.id || (other.artistID.map { $0 == item.artistID } ?? false)
            }
            if !isTaken { chosen.append(item) }
        }
        return chosen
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
        let onCards = cards.isEmpty ? Set(choose(newReleases, from: releases, besides: []).map(\.id)) : Set(cards.map(\.id))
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
    @Environment(\.displayScale) private var displayScale
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    var body: some View {
        let page = store.librarySession?.newPage
        DulcetReaderPage(title: DulcetSidebarDestination.browse.windowTitle, keepsTVNavigationBar: false, sectionSpacing: 0,
                         titleHeadsPage: true) { width in
            if let page { content(page, width: width) }
        }
        .dulcetShelfPage(page)
        .dulcetRefreshable(store) { await page?.refresh() }
        .dulcetMacRefresh { Task { await page?.refresh() } }
        .accessibilityIdentifier("dulcet.new")
        .dulcetAccountStatusBar(serverReadFailed: page?.serverReadFailed == true, floats: true)
        .environment(\.dulcetAccountMessageShown,
            store.readerConnectionIndicator(serverReadFailed: page?.serverReadFailed == true) != nil)
    }

    @ViewBuilder private func content(_ page: DulcetShelfPageModel, width: CGFloat) -> some View {
        // Before anything of the page is read: its first frame is made of what the device has.
        let _ = page.showStored(store: store, width: width, scale: displayScale,
                                accessibilityText: dynamicTypeSize.isAccessibilitySize)
        DulcetShelfPageTop(page: page)
        DulcetShelfPagePictures(page: page, next: store.librarySession?.homePage, width: width)
        let first = page.layout.shown.first
        DulcetShelfPagePart(page: page, slot: .cards, width: width) {
            DulcetStorefrontCards(page: page, width: width, takesArrivalFocus: first == .cards)
        }
        DulcetShelfPageState(page: page, shelves: DulcetListenNowShelf.storefront + [.random]) { EmptyView() }
#if os(tvOS)
        ForEach(DulcetListenNowShelf.storefront + [.random]) { shelf in
            DulcetListenNowShelfView(page: page, shelf: shelf, width: width, takesArrivalFocus: first == .shelf(shelf))
        }
#else
        DulcetRequestsShelf(page: page, width: width)
        ForEach(DulcetListenNowShelf.storefront) { DulcetListenNowShelfView(page: page, shelf: $0, width: width) }
        ForEach([DulcetDiscoverShelf.topSongs, .topAlbums, .newReleases, .topPlaylists], id: \.self) {
            DulcetOutsideShelf(page: page, shelf: $0, width: width)
        }
        DulcetListenNowShelfView(page: page, shelf: .random, width: width)
#endif
        // Where the page's shelves end. Until every one has been decided they may still go on.
        Color.clear.frame(height: 0).accessibilityHidden(true).dulcetShelfPagePlace(nil, in: page)
#if !os(tvOS)
        if page.layout.isComplete { explore }
#endif
        DulcetShelfPageFoot()
    }

#if !os(tvOS)
    /// The server's own lists. Apple TV has them in the column beside Library.
    private var explore: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(DulcetStrings.newMoreToExplore)
                .font(.title2.bold())
                .accessibilityAddTraits(.isHeader)
                .padding(.bottom, DulcetSpacing.xs)
#if os(macOS)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: DulcetMetrics.macPlaceMinimumWidth), spacing: DulcetSpacing.sm)],
                      spacing: DulcetSpacing.sm) {
                ForEach([DulcetLibrarySection.genres, .artists, .albums]) { section in
                    DulcetMacPlaceButton(title: section.title,
                        identifier: "dulcet.reader.section.\(section.rawValue)") { store.pushReaderPage(.section(section)) }
                }
                DulcetMacPlaceButton(title: DulcetStrings.librarySongs, identifier: "dulcet.library.songs") { store.pushReaderPage(.songs) }
            }
#else
            ForEach([DulcetLibrarySection.genres, .artists, .albums]) { section in
                DulcetReaderHomeLink(title: section.title, symbolName: section.symbolName,
                    identifier: "dulcet.reader.section.\(section.rawValue)") { store.pushReaderPage(.section(section)) }
            }
            DulcetReaderHomeLink(title: DulcetStrings.librarySongs, symbolName: "music.note",
                identifier: "dulcet.library.songs") { store.pushReaderPage(.songs) }
#endif
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.new.explore")
    }
#endif
}

#if os(macOS)
/// What a place at the foot of New and Radio stands on, several across as in Music's More to Explore.
struct DulcetMacPlacePlate: ViewModifier {
    func body(content: Content) -> some View {
        content.background(Color.dulcetPlate, in: RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous))
    }
}

private struct DulcetMacPlaceButton: View {
    let title: String
    let identifier: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack {
                Text(title).dulcetForeground(.accentTextOnWindow).lineLimit(1)
                Spacer(minLength: DulcetSpacing.xs)
                Image(systemName: "chevron.forward")
                    .font(.footnote.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnWindow)
                    .accessibilityHidden(true)
            }
            .padding(.horizontal, DulcetSpacing.md)
            .frame(minHeight: DulcetMetrics.macPlaceHeight)
            .modifier(DulcetMacPlacePlate())
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(identifier)
    }
}
#endif

/// The wide cards that page sideways at the top of New.
private struct DulcetStorefrontCards: View {
    let page: DulcetShelfPageModel
    let width: CGFloat
    let takesArrivalFocus: Bool

    var body: some View {
        // Once up they stay for the visit. A photo learned later leads at the next visit.
        let cards = page.cards
        if !cards.isEmpty {
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
            let cardWidth = DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset)
            ScrollView(.horizontal, showsIndicators: false) {
                // Five cards at most. Their words can take different heights; the pictures line up.
                HStack(alignment: .bottom, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                    ForEach(Array(cards.enumerated()), id: \.element.id) { index, card in
                        DulcetStorefrontCardView(card: card, photo: page.photos[card.id], width: cardWidth, index: index)
                            .modifier(DulcetShelfArrivalFocus(active: takesArrivalFocus && index == 0))
                    }
                }
                .scrollTargetLayout()
            }
#if os(tvOS)
            .focusSection()
#else
            .scrollTargetBehavior(.viewAligned)
#endif
            .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
            .dulcetReleasesFarCovers()
            .background {
                ForEach(page.cardsToAsk) { card in
                    DulcetArtistPhotoQuestion(artist: card.item.artistID, size: cardWidth) { page.learned($0, for: card.id) }
                }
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
    @Environment(\.dulcetZoom) private var zoom
    @Environment(\.displayScale) private var displayScale
    @State private var zoomID = UUID()
    let card: DulcetStorefrontCard
    let photo: DulcetArtistPhoto?
    let width: CGFloat
    let index: Int

#if os(tvOS)
    private static let wordsFont = Font.callout
#else
    private static let wordsFont = Font.title3
#endif

    private var lines: Int { dynamicTypeSize.isAccessibilitySize ? 2 : 1 }
    private var spoken: String {
        [card.label, card.item.displayTitle, card.item.artistName ?? String(), card.caption]
            .filter { !$0.isEmpty }.joined(separator: ", ")
    }

    var body: some View {
        Button {
            if let route = card.item.route { store.pushReaderPage(route, from: zoomID) }
        } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                VStack(alignment: .leading, spacing: 0) {
                    Text(card.label.localizedUppercase)
                        .font(.caption2.weight(.semibold))
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(lines)
                    Text(verbatim: card.item.displayTitle)
                        .font(Self.wordsFont)
                        .dulcetForeground(.primaryTextOnWindow)
                        .lineLimit(lines)
                    Text(verbatim: card.item.artistName ?? String())
                        .font(Self.wordsFont)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(lines)
                }
                .multilineTextAlignment(.leading)
                .dulcetTVClearsLiftedArtwork(width: width * DulcetStorefrontMetrics.pictureHeightPerWidth, above: true)
                picture
                    .dulcetTVArtworkFocusEffect(cornerRadius: DulcetStorefrontMetrics.cornerRadius)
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
        .dulcetTVPlaysOnPlayPause(card.item)
        .dulcetTakesFocusOnReturn(to: card.item.route, tile: zoomID)
        .accessibilityLabel(spoken)
        .accessibilityIdentifier("dulcet.new.card.\(index)")
        .dulcetReaderItemContextMenu(card.item)
        .dulcetZoomSource(zoomID, in: zoom)
    }

    private var picture: some View {
        DulcetStorefrontPicture(card: card, photo: photo, width: width,
                                height: width * DulcetStorefrontMetrics.pictureHeightPerWidth)
            .clipShape(RoundedRectangle(cornerRadius: DulcetStorefrontMetrics.cornerRadius, style: .continuous))
#if !os(tvOS)
            // A photo taken against white has an edge on a white page, as covers do.
            .overlay {
                RoundedRectangle(cornerRadius: DulcetStorefrontMetrics.cornerRadius, style: .continuous)
                    .strokeBorder(Color.dulcetSeparator, lineWidth: 1 / displayScale)
            }
#endif
    }
}

/// What the server has for an artist's picture.
enum DulcetArtistPhoto: Equatable {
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
                    Color.clear.onChange(of: model.window, initial: true) { _, window in
                        switch window?.freshness {
                        case nil, .loading: break
                        case .unavailable: answer(.failed)
                        case .live: answer(.none)
                        // An artist the device knows only by name says nothing about a photo.
                        case .cached: if window?.itemsState == .present { answer(.none) }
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
        operation = store.loadPhoto(reference, sizeBucket: bucket) { outcome in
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

/// The artist's photo with the album's cover in its corner. When the server has no real photo, the cover
/// stands whole on a blur of itself: cut to this shape, it would lose the words printed on it. Quiet until that is known, for a moment;
/// then the cover stands in, and a photo that comes after all fades in over it. Otherwise a card keeps its picture for the visit.
private struct DulcetStorefrontPicture: View {
    private enum Picture: Equatable { case cover, photo(DulcetArtwork) }

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var kept: Picture?
    /// A photo the server is known to have may still not be on this device, and offline it won't come.
    @State private var photoArrived = false
    /// The cover is up because the answer took too long or the question failed, not because there is no photo.
    @State private var coverStandsIn = false
#if os(macOS)
    @Environment(\.dulcetKeptPage) private var keptPage
    private var isShown: Bool { keptPage?.isShown ?? true }
#else
    private let isShown = true
#endif
    let card: DulcetStorefrontCard
    let photo: DulcetArtistPhoto?
    let width: CGFloat
    let height: CGFloat

    private var known: Picture? { photo.map { answer in answer.artwork.map(Picture.photo) ?? .cover } }

    var body: some View {
        let picture = kept ?? known
        ZStack(alignment: .bottomLeading) {
            Group {
                switch picture {
                case let .photo(artist):
                    DulcetArtworkView(artwork: artist, size: width, role: .photo, roundsCorners: false,
                                      onNoPicture: { _ in kept = .cover }, onPicture: { photoArrived = true })
                case .cover:
                    DulcetArtworkView(artwork: card.item.artwork, size: width, role: .cover, roundsCorners: false)
                        .blur(radius: DulcetStorefrontMetrics.coverGroundBlur, opaque: true)
                        .overlay(.black.opacity(DulcetStorefrontMetrics.coverGroundShade))
                case nil: Rectangle().fill(.fill.tertiary).frame(width: width, height: width)
                }
            }
            .offset(y: (height - width) * DulcetStorefrontMetrics.photoCrop)
            .frame(width: width, height: height, alignment: .top)
            .clipped()
            .overlay {
                if captioned, picture != nil {
                    LinearGradient(stops: [
                        .init(color: .clear, location: DulcetStorefrontMetrics.shadeStart),
                        .init(color: .black.opacity(DulcetStorefrontMetrics.shadeOpacity), location: DulcetStorefrontMetrics.shadeFull),
                    ], startPoint: .top, endPoint: .bottom)
                }
            }
            HStack(alignment: picture == .cover ? .bottom : .center, spacing: DulcetSpacing.sm) {
                if let picture {
                    DulcetArtworkView(artwork: card.item.artwork, size: picture == .cover ? height - DulcetSpacing.sm * 2
                        : DulcetStorefrontMetrics.cornerCoverSize, showsBorder: true)
                }
                if captioned, picture != nil { caption }
            }
            .padding(DulcetSpacing.sm)
        }
        .frame(width: width, height: height)
        .animation(.easeInOut(duration: DulcetStorefrontMetrics.photoFade), value: picture)
        // On a page that stays open behind another, a photo that came too late takes its place unseen.
        .onChange(of: known, initial: true) { _, known in
            if case .photo = known, coverStandsIn { kept = known } else { kept = isShown ? kept ?? known : known }
            coverStandsIn = photo == .failed
        }
        .onChange(of: isShown) { _, isShown in if !isShown { kept = known } }
        .task(id: isShown) {
            guard isShown else { return }
            try? await Task.sleep(for: DulcetStorefrontMetrics.photoWait)
            if !Task.isCancelled, !photoArrived { (coverStandsIn, kept) = (known == nil, .cover) }
        }
    }

    private var captioned: Bool { !dynamicTypeSize.isAccessibilitySize && !card.caption.isEmpty }

    private var caption: some View {
        Text(card.caption)
#if os(tvOS)
            .font(.caption)
#else
            .font(.subheadline)
#endif
            .dulcetForeground(.primaryTextOnArtworkTint)
            // Beside the whole cover the line has half the card.
            .lineLimit(2)
            .minimumScaleFactor(0.8)
    }
}

/// Songs in columns of four that page sideways, as Music lists them. A tap plays from that song on.
struct DulcetShelfSongGrid: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let window: DulcetLibraryWindow
    let shelf: DulcetListenNowShelf
    let width: CGFloat
    var takesArrivalFocus = false

#if os(tvOS)
    private static let columnSpacing = DulcetLibraryMetrics.shelfTileSpacing
#else
    private static let columnSpacing = DulcetSpacing.md
#endif

    var body: some View {
        let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
        let columnWidth = DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset)
        let columns = stride(from: 0, to: window.items.count, by: DulcetStorefrontMetrics.songsPerColumn).map { $0 }
        ScrollView(.horizontal, showsIndicators: false) {
            row {
                ForEach(columns, id: \.self) { start in
                    VStack(spacing: 0) {
                        ForEach(start..<min(start + DulcetStorefrontMetrics.songsPerColumn, window.items.count), id: \.self) { index in
#if !os(tvOS)
                            if index > start { Divider() }
#endif
                            DulcetShelfSongRow(item: window.items[index], rank: shelf == .topSongs ? index + 1 : nil,
                                window: window, shelf: shelf, index: index)
                                .modifier(DulcetShelfArrivalFocus(active: takesArrivalFocus && index == 0))
                        }
                    }
                    .frame(width: columnWidth)
                }
            }
            .scrollTargetLayout()
        }
#if os(tvOS)
        .focusSection()
#else
        .scrollTargetBehavior(.viewAligned)
#endif
        .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
    }

    /// A lazy row takes its height from its first column, and every column is as tall as that one
    /// until the accessibility sizes let a title wrap.
    @ViewBuilder private func row<Columns: View>(@ViewBuilder _ columns: () -> Columns) -> some View {
        if dynamicTypeSize.isAccessibilitySize {
            HStack(alignment: .top, spacing: Self.columnSpacing, content: columns)
        } else {
            LazyHStack(alignment: .top, spacing: Self.columnSpacing, content: columns)
        }
    }
}

/// The one part of a shelf's song that a change of songs draws again.
private struct DulcetShelfSongTitle: View {
    @Environment(DulcetPresentationStore.self) private var store
    let title: String
    let track: DulcetTrack?
    let playable: Bool
    var body: some View {
        Text(verbatim: title)
            .font(.body)
            .dulcetForeground(!playable ? .secondaryTextOnWindow
                : track.map(store.isNowPlaying) == true ? .accentTextOnWindow : .primaryTextOnWindow)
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
#if os(tvOS)
        songButton(track, playable: playable)
            .buttonStyle(DulcetTVFocusedRowButtonStyle())
            .modifier(DulcetShelfSongMenu(item: item, play: play))
#else
        HStack(spacing: DulcetSpacing.xs) {
            songButton(track, playable: playable)
                .buttonStyle(.plain)
            if let target = item.favouriteTarget {
                DulcetMyLibraryButton(target: target, albumRawID: item.albumID?.rawID, style: .row, itemTitle: item.displayTitle)
            }
        }
        .padding(.vertical, DulcetSpacing.xxs)
        .frame(minHeight: DulcetMetrics.rowMinHeight(artwork: true))
        .modifier(DulcetShelfSongMenu(item: item, play: play))
#endif
    }

    private func songButton(_ track: DulcetTrack?, playable: Bool) -> some View {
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
                    DulcetShelfSongTitle(title: item.displayTitle, track: track, playable: playable)
                        .lineLimit(lines)
                    Text(verbatim: item.artistName ?? String())
#if os(tvOS)
                        .font(.caption)
#else
                        .font(.subheadline)
#endif
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(lines)
                }
                Spacer(minLength: 0)
            }
            .multilineTextAlignment(.leading)
#if os(tvOS)
            .frame(minHeight: DulcetMetrics.rowMinHeight(artwork: true))
#endif
            .contentShape(Rectangle())
        }
        .disabled(!playable)
        .accessibilityLabel(spoken)
        .accessibilityIdentifier("dulcet.listenNow.\(shelf.rawValue).track.\(index)")
    }

    private func play(_ track: DulcetTrack) {
        store.playReaderTracks(window.playableTracks, startingAt: track,
            sourceKind: .library, sourceID: nil,
            sourceName: DulcetListenNowPicks.mixTitle(shelf, tracks: window.items))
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
                onDownload: store.downloadAction(for: track), liftsCard: true)
        } else {
            content
        }
    }
}
#endif
