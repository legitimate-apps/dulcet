import SwiftUI

enum DulcetSearchStartMetrics {
#if os(macOS)
    static let genreMinWidth: CGFloat = 210
    static let genreCover: CGFloat = 96
#elseif os(tvOS)
    static let genreMinWidth: CGFloat = 360
    static let genreCover: CGFloat = 128
#else
    /// Two beside each other on the narrowest phone.
    static let genreMinWidth: CGFloat = 150
    /// With room to spare a tile is wide enough for its name in whole words.
    static let regularGenreMinWidth: CGFloat = 210
    static let genreCover: CGFloat = 64
#endif
    /// One a row at the accessibility text sizes on a phone, so a name keeps whole words.
    static let largeTextGenreMinWidth: CGFloat = 300
#if os(tvOS)
    static let genreHeight: CGFloat = 160
    static let searchedTileWidth: CGFloat = 200
#else
    static let genreHeight: CGFloat = 96
#endif
    static let genreLimit = 24
    static let searchedCardWidth: CGFloat = 240
}

/// Search before anything is typed: what was opened from it last, and the library's own genres. The first
/// lead while the field is active, and always on a Mac.
struct DulcetSearchStart<Words: View, Empty: View>: View {
    let isTyping: Bool
    var offersGenres = true
    let hasWords: Bool
    let onOpen: (DulcetReaderItem) -> Void
    let onClear: () -> Void
    /// The words searched for before this device kept what was opened.
    @ViewBuilder let words: () -> Words
    /// Shown when there is nothing at all.
    @ViewBuilder let empty: () -> Empty

    var body: some View {
        DulcetReaderScreen(query: .recentlySearched) { searched in
            DulcetReaderScreen(query: .albums(.newest)) { albums in
                page(searched: searched.window?.items ?? [],
                     genres: offersGenres ? DulcetSearchGenre.genres(of: albums.window?.items ?? []) : [],
                     isReading: albums.window == nil || albums.window?.freshness == .loading)
            }
        }
    }

    @ViewBuilder private func page(searched: [DulcetReaderItem], genres: [DulcetSearchGenre], isReading: Bool) -> some View {
#if os(macOS)
        if searched.isEmpty, genres.isEmpty {
            if isReading { Color.clear } else { empty() }
        } else {
            GeometryReader { geometry in
                let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
                ScrollView {
                    VStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                        if !searched.isEmpty { searchedCards(searched, inset: inset) }
                        if !genres.isEmpty { DulcetSearchGenres(genres: genres) }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, inset)
                    .padding(.vertical, DulcetSpacing.lg)
                }
            }
        }
#elseif os(tvOS)
        if searched.isEmpty, genres.isEmpty {
            if isReading { Color.clear } else { empty() }
        } else {
            ScrollView {
                VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                    if !searched.isEmpty { searchedCovers(searched) }
                    if !genres.isEmpty { DulcetSearchGenres(genres: genres) }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, DulcetSpacing.lg)
                .padding(.bottom, DulcetSpacing.lg)
            }
        }
#else
        if !searched.isEmpty, isTyping || genres.isEmpty {
            searchedRows(searched, genres: genres)
        } else if hasWords, isTyping || genres.isEmpty {
            words()
        } else if !genres.isEmpty {
            ScrollView { DulcetSearchGenres(genres: genres).padding(.bottom, DulcetSpacing.lg) }
                .scrollDismissesKeyboard(.immediately)
                .modifier(DulcetSearchFieldEdge())
        } else if isReading {
            Color.clear
        } else {
            empty()
        }
#endif
    }

#if os(tvOS)
    private func searchedCovers(_ items: [DulcetReaderItem]) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            HStack(spacing: DulcetSpacing.md) {
                Text(DulcetStrings.searchedTitle).font(.title3.weight(.semibold)).accessibilityAddTraits(.isHeader)
                Button(DulcetStrings.searchRecentClear, action: onClear)
                    .buttonStyle(DulcetTVActionButtonStyle())
                    .accessibilityIdentifier("dulcet.search.recents.clear")
            }
            .focusSection()
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: DulcetSpacing.lg) {
                    ForEach(Array(items.enumerated()), id: \.element.searchedID) { place, item in
                        DulcetReaderTile(item: item, width: DulcetSearchStartMetrics.searchedTileWidth, subtitle: item.searchedDetail,
                                         action: { onOpen(item) })
                            .accessibilityIdentifier("dulcet.search.searched.\(place)")
                    }
                }
                .padding(.top, DulcetSpacing.md)
                .padding(.bottom, DulcetSpacing.xs)
            }
            .modifier(DulcetEdgeToEdgeShelf(inset: DulcetSpacing.lg))
            .focusSection()
        }
    }
#else
    private var header: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(DulcetStrings.searchedTitle).font(.title2.bold()).accessibilityAddTraits(.isHeader)
            Spacer(minLength: DulcetSpacing.xs)
            Button(DulcetStrings.searchRecentClear, action: onClear)
                .buttonStyle(.plain)
                .dulcetForeground(.accentTextOnWindow)
#if os(iOS)
                .frame(minHeight: DulcetMetrics.minimumTouchTarget)
#endif
                .accessibilityIdentifier("dulcet.search.recents.clear")
        }
    }

#if os(macOS)
    private func searchedCards(_ items: [DulcetReaderItem], inset: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            header
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: DulcetSpacing.sm) {
                    ForEach(Array(items.enumerated()), id: \.element.searchedID) { place, item in
                        DulcetMacSearchCard { DulcetSearchedRow(item: item, place: place) { onOpen(item) } }
                            .frame(width: DulcetSearchStartMetrics.searchedCardWidth)
                    }
                }
            }
            .modifier(DulcetEdgeToEdgeShelf(inset: inset))
        }
    }
#else
    private func searchedRows(_ items: [DulcetReaderItem], genres: [DulcetSearchGenre]) -> some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 0) {
                header
                ForEach(Array(items.enumerated()), id: \.element.searchedID) { place, item in
                    DulcetSearchedRow(item: item, place: place) { onOpen(item) }
                        .dulcetSongRowSeparator(above: place > 0, songRowShowingIndex: false, artwork: true)
                }
                // A phone opens this page with the field active, so the genres would never be seen otherwise.
                if !genres.isEmpty { DulcetSearchGenres(genres: genres).padding(.top, DulcetSpacing.xl) }
            }
            .padding(.bottom, DulcetSpacing.lg)
        }
        .scrollDismissesKeyboard(.immediately)
        .modifier(DulcetSearchFieldEdge())
    }
#endif
#endif
}

extension DulcetReaderItem {
    /// An artist and an album may share an id on some servers.
    var searchedID: String { "\(kind.rawValue):\(id.rawID)" }

    /// What it is, and whose.
    var searchedDetail: String {
        let name = switch kind {
        case .artist: DulcetStrings.artist
        case .album: DulcetStrings.album
        case .track: DulcetStrings.track
        case .playlist: DulcetStrings.searchKindPlaylist
        case .playlistFolder: ""
        case .genre: DulcetStrings.readerGenres
        }
        return DulcetStrings.searchResultSubtitle(kind: name, detail: kind == .album || kind == .track ? artistName ?? "" : "")
    }
}

#if !os(tvOS)
/// Something opened from Search before: a tap opens it again, or plays it if it is a song.
private struct DulcetSearchedRow: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    let place: Int
    let onOpen: () -> Void
    private var metrics = DulcetSongRowMetrics()

    init(item: DulcetReaderItem, place: Int, onOpen: @escaping () -> Void) {
        self.item = item; self.place = place; self.onOpen = onOpen
    }

    var body: some View {
        if let track = item.playableTrack {
            songRow(track)
        } else {
            Button(action: onOpen) { label }
                .dulcetRowButtonStyle()
                .accessibilityLabel(DulcetStrings.readerRowAccessibility(item.displayTitle, item.searchedDetail))
                .accessibilityIdentifier("dulcet.search.searched.\(place)")
                .dulcetReaderItemContextMenu(item)
        }
    }

    private func songRow(_ track: DulcetTrack) -> some View {
#if os(macOS)
        let surface = DulcetTrackRowSurface.plate
#else
        let surface = DulcetTrackRowSurface.window
#endif
        return DulcetTrackRow(
            track: track.replacingDownloadState(store.downloadState(for: track)),
            showAlbum: true,
            index: place + 1,
            offline: item.isUnavailableOffline,
            surface: surface,
            isCurrent: store.isNowPlaying(track),
            showsIndex: false,
            queueAddition: .searchResult(track),
            onActivate: onOpen,
            onDownload: store.downloadAction(for: item.downloadableTrack ?? track),
            activationIdentifier: "dulcet.search.searched.\(place)"
        ) {
            if let target = item.favouriteTarget {
                DulcetFavouriteIndicator(target: target, published: item.isFavourite)
            }
        }
        .showingDuration(false)
        .searchPresentation(
            deviceOnly: false,
            label: DulcetStrings.readerRowAccessibility(item.displayTitle, item.searchedDetail),
            subtitleKind: DulcetStrings.track,
            lyric: nil
        ) {
            DulcetTrackMenuItems(
                track: track.replacingDownloadState(store.downloadState(for: track)),
                onPlay: item.isUnavailableOffline ? nil : onOpen,
                queueAddition: .searchResult(track),
                offersAlbum: true,
                publishedRating: item.rating,
                onDownload: store.downloadAction(for: item.downloadableTrack ?? track),
                onNavigate: {},
                unavailableOffline: item.isUnavailableOffline
            )
            .environment(store)
        }
    }

    private var label: some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs))
            : AnyLayout(HStackLayout(spacing: DulcetSpacing.xs))
        return HStack(spacing: DulcetSpacing.xs) {
            layout {
                DulcetReaderItemArtwork(item: item, size: metrics.artworkSize)
                    .clipShape(item.kind == .artist
                        ? AnyShape(Circle())
                        : AnyShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: metrics.artworkSize), style: .continuous)))
                VStack(alignment: .leading, spacing: 0) {
                    Text(item.displayTitle)
                        .font(DulcetSongRowMetrics.coverRowTitleFont)
                        .dulcetForeground(titlePair)
                    Text(item.searchedDetail)
                        .font(DulcetSongRowMetrics.coverRowDetailFont)
                        .dulcetForeground(detailPair)
                }
                .lineLimit(dynamicTypeSize >= .xxLarge ? nil : 1)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
#if os(iOS)
            Image(systemName: "chevron.forward")
                .font(.caption.weight(.semibold))
                .dulcetForeground(.secondaryTextOnWindow)
                .accessibilityHidden(true)
#endif
        }
        .modifier(DulcetSongRowHeight(artwork: true))
        .contentShape(Rectangle())
    }

#if os(macOS)
    private var titlePair: DulcetRegisteredContrastPair { DulcetTrackRowSurface.plate.primaryPair }
    private var detailPair: DulcetRegisteredContrastPair { DulcetTrackRowSurface.plate.secondaryPair }
#else
    private var titlePair: DulcetRegisteredContrastPair { .primaryTextOnWindow }
    private var detailPair: DulcetRegisteredContrastPair { .secondaryTextOnWindow }
#endif
}
#endif

private struct DulcetSearchGenres: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
#if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
#endif
    @Environment(DulcetPresentationStore.self) private var store
    let genres: [DulcetSearchGenre]

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            DulcetShelfHeader(title: DulcetStrings.readerGenres, identifier: "dulcet.search.genres") {
                store.pushReaderPage(.section(.genres))
            }
            LazyVGrid(columns: [GridItem(.adaptive(minimum: tileMinWidth), spacing: tileSpacing)], spacing: tileSpacing) {
                ForEach(genres) { DulcetSearchGenreTile(genre: $0) }
            }
        }
    }

    private var tileSpacing: CGFloat {
#if os(tvOS)
        // Room for the tile the remote lifts.
        DulcetSpacing.lg
#else
        DulcetSpacing.sm
#endif
    }

    private var tileMinWidth: CGFloat {
        if dynamicTypeSize.isAccessibilitySize { return DulcetSearchStartMetrics.largeTextGenreMinWidth }
#if os(iOS)
        if horizontalSizeClass == .regular { return DulcetSearchStartMetrics.regularGenreMinWidth }
#endif
        return DulcetSearchStartMetrics.genreMinWidth
    }
}

/// A genre the library has, with one of its own covers.
struct DulcetSearchGenre: Identifiable, Equatable {
    let name: String
    let album: DulcetReaderItem
    var id: String { name }

    /// The genres of these albums, the one with the most albums first, each with a cover no other shows.
    static func genres(of albums: [DulcetReaderItem]) -> [DulcetSearchGenre] {
        let named = Dictionary(grouping: albums.filter { !($0.genre ?? "").isEmpty }) { $0.genre ?? "" }
        var used = Set<String>()
        return named.sorted { ($1.value.count, $0.key) < ($0.value.count, $1.key) }
            .prefix(DulcetSearchStartMetrics.genreLimit)
            .compactMap { name, albums in
                guard let album = albums.first(where: { !used.contains($0.artworkKey ?? $0.id.rawID) }) ?? albums.first else { return nil }
                used.insert(album.artworkKey ?? album.id.rawID)
                return DulcetSearchGenre(name: name, album: album)
            }
    }
}

private struct DulcetSearchGenreTile: View {
    @Environment(DulcetPresentationStore.self) private var store
    let genre: DulcetSearchGenre

    var body: some View {
        let height = DulcetSearchStartMetrics.genreHeight
        let cover = DulcetSearchStartMetrics.genreCover
        Button { store.pushReaderPage(.genre(genre.name)) } label: {
            HStack(alignment: .bottom, spacing: 0) {
                Text(genre.name)
                    .font(.headline)
                    .dulcetForeground(.primaryTextOnArtworkTint)
                    .lineLimit(3)
                    .minimumScaleFactor(0.8)
                    .multilineTextAlignment(.leading)
                    .padding(DulcetSpacing.sm)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
                DulcetArtworkView(artwork: genre.album.artwork, size: cover, role: .cover, roundsCorners: false)
            }
            .frame(height: height)
            .background { DulcetPlayerBackdrop(artwork: genre.album.artwork) }
            .clipShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous))
            // A white cover ends at the tile's edge, not somewhere on the page.
            .overlay {
                RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous)
                    .strokeBorder(Color.dulcetSeparator, lineWidth: 0.5)
            }
            .contentShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous))
            .dulcetTVArtworkFocusEffect()
        }
        .dulcetMediaButtonStyle(hover: .lift)
        .dulcetTakesFocusOnReturn(to: .genre(genre.name))
        .accessibilityLabel(genre.name)
        .accessibilityIdentifier("dulcet.search.genre.\(genre.name)")
    }
}
