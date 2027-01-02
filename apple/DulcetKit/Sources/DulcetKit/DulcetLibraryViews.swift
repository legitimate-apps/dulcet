#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// Library with nothing to list: no server yet (first run), or a connected server with no music.
/// The first-run action opens the account (Settings on the Mac).
struct DulcetEmptyLibraryView: View {
    @Environment(DulcetPresentationStore.self) private var store
    var connected = false
    /// Home, the first page a new person sees, also offers the demo.
    var offersDemo = false
    var onConnect: () -> Void = {}

    var body: some View {
        DulcetStateMessage(
            symbol: "music.note",
            title: connected ? DulcetStrings.connectedEmptyTitle : DulcetStrings.noServerTitle,
            message: connected ? nil : DulcetStrings.noServerBody
        ) {
            DulcetStateMessageAction(action: connected ? nil : DulcetStateAction(
                DulcetStrings.connectServer,
                accessibilityIdentifier: "dulcet.account.connectServer",
                handler: onConnect
            ))
            if offersDemo, !connected { DulcetDemoButton(store: store).buttonStyle(.bordered).controlSize(.large) }
        }
    }
}

struct DulcetLibraryLoadingView: View {
    var body: some View {
        DulcetStateMessage(progress: DulcetStrings.libraryLoadingTitle, message: DulcetStrings.libraryLoadingBody)
    }
}

/// A saved account Dulcet has not reached in this launch, with nothing cached to show.
struct DulcetSavedAccountLibraryView: View {
    let serverName: String
    let onReconnect: () -> Void

    var body: some View {
        DulcetStateMessage(
            symbol: "wifi.slash",
            title: DulcetStrings.serverUnreachableTitle(serverName),
            message: DulcetStrings.savedAccountDisconnectedFootnote,
            action: DulcetStateAction(
                DulcetStrings.tryAgain,
                systemImage: "arrow.clockwise",
                accessibilityIdentifier: "dulcet.library.reconnect",
                handler: onReconnect
            )
        )
        .identifyingUnreachableServer(serverName)
    }
}

struct DulcetLibraryErrorView: View {
    let failure: DulcetLibraryFailure?
    let onRetry: () -> Void

    var body: some View {
        DulcetStateMessage(
            symbol: "exclamationmark.triangle",
            title: DulcetStrings.libraryErrorTitle,
            message: Self.message(for: failure),
            action: DulcetStateAction(DulcetStrings.tryAgain, systemImage: "arrow.clockwise", handler: onRetry)
        )
    }

    /// Shared with the album-detail track-list failure so one library failure kind cannot be
    /// explained two different ways.
    static func message(for failure: DulcetLibraryFailure?) -> String {
        switch failure?.kind {
        case .timeout: DulcetStrings.libraryErrorTimeout
        case .authentication: DulcetStrings.libraryErrorAuthentication
        case .forbidden: DulcetStrings.readerErrorAccessRefused
        case .tlsUntrusted, .security: DulcetStrings.libraryErrorSecurity
        case .protocol, .server: DulcetStrings.libraryErrorProtocol
        case .unreachable, .input, .capability, .unrecognized, nil: DulcetStrings.libraryErrorGeneric
        }
    }
}

struct DulcetUnavailableDestinationView: View {
    let symbol: String
    let title: String
    let message: String

    var body: some View {
        DulcetStateMessage(symbol: symbol, title: title, message: message)
    }
}

enum DulcetResponsiveGridLayout {
    struct AlbumGeometry {
        let columns: Int
        let tileWidth: CGFloat
        let spacing: CGFloat

        var gridItems: [GridItem] {
            Array(repeating: GridItem(.fixed(tileWidth), spacing: spacing, alignment: .topLeading),
                  count: columns)
        }
    }

    /// The covers of a page of albums or playlists on this platform.
    static func covers(availableWidth: CGFloat, compact: Bool, accessibility: Bool) -> AlbumGeometry {
#if os(macOS)
        // The nearest size rather than a smallest one: a page a few points too narrow for a column more
        // would draw covers half as large again, and scroll bars that are always shown take that much.
        let width = max(0, availableWidth), spacing = DulcetMetrics.macCoverSpacing
        let cover = accessibility ? DulcetMetrics.macLargeTextCoverWidth : DulcetMetrics.macCoverWidth
        let columns = max(1, Int(((width + spacing) / (cover + spacing)).rounded()))
        return AlbumGeometry(columns: columns, tileWidth: max(0, (width - CGFloat(columns - 1) * spacing) / CGFloat(columns)),
                             spacing: spacing)
#else
        return albums(availableWidth: availableWidth, compact: compact, accessibility: accessibility)
#endif
    }

    /// The content width excludes the page's equal side insets. Divide the entire proposal,
    /// including fractional points, so the final cover ends at the trailing content edge.
    static func albums(
        availableWidth: CGFloat,
        compact: Bool,
        accessibility: Bool,
        spacing: CGFloat = 16,
        regularMinimum: CGFloat = 180
    ) -> AlbumGeometry {
        let width = max(0, availableWidth)
        let minimum: CGFloat = accessibility ? 260 : (compact ? 130 : regularMinimum)
        let count = compact && accessibility ? 1 : columnCount(
            availableWidth: width, minimumItemWidth: minimum, spacing: spacing
        )
        return AlbumGeometry(columns: count,
                             tileWidth: max(0, (width - CGFloat(count - 1) * spacing) / CGFloat(count)),
                             spacing: spacing)
    }

    static func columns(
        containerWidth: CGFloat,
        horizontalInsets: CGFloat,
        minimumItemWidth: CGFloat,
        spacing: CGFloat,
        alignment: Alignment
    ) -> [GridItem] {
        let availableWidth = max(0, containerWidth - horizontalInsets)
        let count = columnCount(
            availableWidth: availableWidth,
            minimumItemWidth: minimumItemWidth,
            spacing: spacing
        )
        return Array(
            repeating: GridItem(
                .flexible(minimum: min(minimumItemWidth, availableWidth)),
                spacing: spacing,
                alignment: alignment
            ),
            count: count
        )
    }

    static func columnCount(
        availableWidth: CGFloat,
        minimumItemWidth: CGFloat,
        spacing: CGFloat
    ) -> Int {
        max(1, Int((max(0, availableWidth) + spacing) / (minimumItemWidth + spacing)))
    }
}

struct DulcetLibraryBrowseView: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let snapshot: DulcetSnapshot
    var onSelectAlbum: (DulcetAlbum) -> Void = { _ in }
    var onSelectArtist: ((DulcetArtist) -> Void)?
    var onPlayAll: () -> Void = {}
    var onShuffle: () -> Void = {}

    private var totalTracks: Int {
        // The album list declares each album's track count, so this is right before any track
        // list has been read.
        snapshot.albums.reduce(0) { $0 + $1.trackCount } + snapshot.looseTracks.count
    }

    var body: some View {
        // Consume the screen's proposed width outside the ScrollView. Window resizing
        // remains responsive without feeding a measured child size back into view
        // selection or relying on GridItem.adaptive candidate resolution.
        GeometryReader { geometry in
            let insets = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
            ScrollView {
                VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                    DulcetLibraryHeader(
                        title: DulcetStrings.library,
                        subtitle: DulcetStrings.librarySummary(
                            albumCount: snapshot.albums.count,
                            trackCount: totalTracks
                        ),
                        // Offered whenever there is music: the source reads any track list it
                        // has not yet read when the button is pressed, so it is never shown
                        // disabled over a populated library.
                        playbackEnabled: !snapshot.albums.isEmpty || !snapshot.looseTracks.isEmpty,
                        onPlayAll: onPlayAll,
                        onShuffle: onShuffle
                    )

                    if !snapshot.musicFolders.isEmpty {
                        Text(DulcetStrings.musicFolderSummary(snapshot.musicFolders.map(\.name)))
                            .font(.subheadline)
                            .dulcetForeground(.secondaryTextOnWindow)
                    }

                    if !snapshot.artists.isEmpty {
                        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                            Text(DulcetStrings.artists)
                                .font(.title2.weight(.semibold))
                                .accessibilityAddTraits(.isHeader)
                            LazyVGrid(
                                columns: DulcetResponsiveGridLayout.columns(
                                    containerWidth: geometry.size.width,
                                    horizontalInsets: insets * 2,
                                    minimumItemWidth: 160,
                                    spacing: DulcetSpacing.xs,
                                    alignment: .leading
                                ),
                                alignment: .leading,
                                spacing: DulcetSpacing.xs
                            ) {
                                ForEach(snapshot.artists) { artist in
                                    DulcetArtistNameCell(artist: artist, onSelect: onSelectArtist)
                                }
                            }
                        }
                    }

                    VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                        Text(DulcetStrings.albums)
                            .font(.title2.weight(.semibold))
                            .accessibilityAddTraits(.isHeader)

                        let grid = DulcetResponsiveGridLayout.covers(
                            availableWidth: geometry.size.width - insets * 2,
                            compact: geometry.size.width < 600,
                            accessibility: dynamicTypeSize.isAccessibilitySize
                        )
                        LazyVGrid(
                            columns: grid.gridItems,
                            alignment: .leading,
                            spacing: DulcetSpacing.md
                        ) {
                            ForEach(snapshot.albums) { album in
                                DulcetAlbumShelfItem(
                                    album: album,
                                    tileWidth: grid.tileWidth
                                ) {
                                    onSelectAlbum(album)
                                }
                            }
                        }
                    }
                }
                .padding(.horizontal, insets)
                .padding(.vertical, DulcetSpacing.lg)
            }
        }
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
    }
}

/// Layout numbers the library surfaces share, derived from the width they were given rather than
/// from the platform, so a narrow iPad split column behaves like a phone and a wide one does not.
enum DulcetLibraryMetrics {
    /// Between a shelf's tiles. A television's focused tile grows into this gap, and must not
    /// reach its neighbour.
#if os(tvOS)
    static let shelfTileSpacing = DulcetSpacing.lg
#else
    static let shelfTileSpacing = DulcetSpacing.sm
#endif

    /// Below this width the header and album pages switch from side by side to one column.
    static let compactWidthThreshold: CGFloat = 600

    /// Forwards to `DulcetMetrics.contentMargin(forWidth:)`, the one content margin, until its
    /// callers move to it; then it goes. Apple TV keeps its earlier inset until the tvOS page
    /// frame moves to the safe area alone.
    static func horizontalInset(forWidth width: CGFloat) -> CGFloat {
#if os(tvOS)
        width < compactWidthThreshold ? DulcetSpacing.md : DulcetSpacing.lg
#else
        DulcetMetrics.contentMargin(forWidth: width)
#endif
    }


}

/// One artist in the library's artist list. A link to the artist's page when one can be shown.
private struct DulcetArtistNameCell: View {
    let artist: DulcetArtist
    let onSelect: ((DulcetArtist) -> Void)?

    var body: some View {
        if let onSelect {
            Button {
                onSelect(artist)
            } label: {
                HStack(spacing: DulcetSpacing.xxs) {
                    Text(artist.name)
                        .font(.headline)
                        .lineLimit(2)
                        .multilineTextAlignment(.leading)
                    Image(systemName: "chevron.forward")
                        .font(.caption.weight(.semibold))
                        .dulcetForeground(.secondaryTextOnWindow)
                        .accessibilityHidden(true)
                }
                .frame(maxWidth: .infinity, minHeight: 32, alignment: .leading)
                .contentShape(Rectangle())
            }
            .dulcetMediaButtonStyle()
            .accessibilityLabel(artist.name)
            .accessibilityAddTraits(.isLink)
            .accessibilityIdentifier("dulcet.library.artist")
        } else {
            Text(artist.name)
                .font(.headline)
                .lineLimit(nil)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

/// The library's heading with Play All and Shuffle.
///
/// Side by side when it fits; otherwise the title above two equal-width buttons. The decision is
/// ViewThatFits over the header's own ideal width, so a long localized title, a narrow phone, a
/// narrow iPad split column and a large Dynamic Type size all take the stacked form without a
/// platform check. The button labels never wrap: a label that does not fit on one line is the
/// signal to stack, not to break "Shuffle" one letter per line.
struct DulcetLibraryHeader: View {
    let title: String
    let subtitle: String
    var playbackEnabled = true
    var onPlayAll: () -> Void = {}
    var onShuffle: () -> Void = {}

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(alignment: .firstTextBaseline, spacing: DulcetSpacing.md) {
                heading
                Spacer(minLength: DulcetSpacing.md)
                HStack(spacing: DulcetSpacing.xs) {
                    playAllButton
                    shuffleButton
                }
                .fixedSize()
            }
            VStack(alignment: .leading, spacing: DulcetSpacing.md) {
                heading
                DulcetEqualWidthActions {
                    playAllButton
                } secondary: {
                    shuffleButton
                }
            }
        }
    }

    private var heading: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
#if !os(iOS)
            // On iOS the navigation bar's large title already says it.
            Text(title)
                .font(.largeTitle.weight(.bold))
                .lineLimit(nil)
                .accessibilityAddTraits(.isHeader)
#endif
            Text(subtitle)
                .font(.subheadline)
                .dulcetForeground(.secondaryTextOnWindow)
                .lineLimit(nil)
        }
    }

    /// Bordered, as Shuffle beside it and the detail headers' Play are: the pair reads as two
    /// equal actions.
    private var playAllButton: some View {
        DulcetHeaderPlayAction(
            title: DulcetStrings.playAll,
            isEnabled: playbackEnabled,
            isDefaultAction: true,
            fillsWidth: true,
            action: onPlayAll
        )
        .help(DulcetStrings.playAll)
        .accessibilityLabel(DulcetStrings.playAll)
        .accessibilityIdentifier("dulcet.library.playAll")
    }

    private var shuffleButton: some View {
        Button(action: onShuffle) {
            Label(DulcetStrings.shuffle, systemImage: "shuffle")
                .lineLimit(1)
                .frame(maxWidth: .infinity)
        }
        .buttonStyle(.bordered)
        .disabled(!playbackEnabled)
        .help(DulcetStrings.shuffle)
        .accessibilityLabel(DulcetStrings.shuffle)
        .accessibilityIdentifier("dulcet.library.shuffle")
    }
}

#if os(iOS)
/// The bottom edge of a page's title on the screen, for ``DulcetTitlePlaceReader``.
struct DulcetTitleBottomOnScreen: PreferenceKey {
    static let defaultValue: CGFloat = .infinity
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) { value = min(value, nextValue()) }
}
#endif

/// The bottom edge of the detail's title, measured in its own scrolling viewport.
struct DulcetDetailTitleBottom: PreferenceKey {
    static let defaultValue: CGFloat = .infinity
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) { value = min(value, nextValue()) }
}

extension View {
    @ViewBuilder
    func dulcetDetailNavigationTitle(
        _ title: String, visible: Bool, enabled: Bool = true, showsArtworkUnderBar: Bool = false
    ) -> some View {
        if enabled {
#if os(macOS)
            if #available(macOS 15.0, *) {
                // Removing the visible toolbar item keeps the name associated with the window.
                navigationTitle(title)
                    .toolbar(removing: visible ? nil : .title)
            } else {
                navigationTitle(title)
            }
#elseif os(iOS)
            if #available(iOS 26.0, *) {
                // The system's soft edge veils what passes under the name; a filled bar would cut the page's color.
                navigationTitle(visible ? title : "").toolbarTitleDisplayMode(.inline)
            } else {
                navigationTitle(visible ? title : "")
                    .toolbarTitleDisplayMode(.inline)
                    .toolbarBackground(visible ? Color.dulcetWindow : .clear, for: .navigationBar)
                    .toolbarBackground(visible ? .visible : (showsArtworkUnderBar ? .hidden : .automatic), for: .navigationBar)
                    .modifier(DulcetDetailBarColorScheme(visible: visible))
            }
#else
            self
#endif
        } else {
            self
        }
    }

    func dulcetDetailTitleMarker() -> some View {
        background {
            GeometryReader { geometry in
                Color.clear.preference(key: DulcetDetailTitleBottom.self,
                                       value: geometry.frame(in: .named("dulcet.detail.scroll")).maxY)
#if os(iOS)
                    .preference(key: DulcetTitleBottomOnScreen.self, value: geometry.frame(in: .global).maxY)
#endif
            }
        }
    }
}

#if os(iOS)
/// An opaque scrolled title bar must use the same contrast as its window background.
private struct DulcetDetailBarColorScheme: ViewModifier {
    @Environment(\.colorScheme) private var colorScheme
    let visible: Bool

    func body(content: Content) -> some View {
        content.toolbarColorScheme(visible ? colorScheme : nil, for: .navigationBar)
    }
}
#endif

/// Two actions of equal width across the available space. Stack them at iOS accessibility sizes
/// and whenever the horizontal arrangement cannot fit both labels on one line.
struct DulcetEqualWidthActions<Primary: View, Secondary: View>: View {
#if os(iOS)
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
#endif
    @ViewBuilder let primary: Primary
    @ViewBuilder let secondary: Secondary

    var body: some View {
        Group {
#if os(iOS)
            // A native List can accept the horizontal arrangement during measurement and
            // give it narrower bounds at placement, truncating the two button titles.
            if dynamicTypeSize.isAccessibilitySize {
                stackedActions
            } else {
                fittingActions
            }
#else
            fittingActions
#endif
        }
        .lineLimit(1)
        .controlSize(.large)
    }

    private var fittingActions: some View {
        ViewThatFits(in: .horizontal) {
            DulcetEqualWidthHStack(spacing: DulcetSpacing.xs) {
                primary
                secondary
            }
            stackedActions
        }
    }

    private var stackedActions: some View {
        VStack(spacing: DulcetSpacing.xs) {
            primary
            secondary
        }
    }
}

/// Lays its children out in one row of equal widths.
///
/// Its ideal width is the widest child's ideal width times the child count, so a ViewThatFits
/// around it falls back to another arrangement exactly when one child could not show its label
/// in an equal share. Given more room than that, it fills it, still in equal shares.
struct DulcetEqualWidthHStack: Layout {
    var spacing: CGFloat

    func sizeThatFits(
        proposal: ProposedViewSize,
        subviews: Subviews,
        cache: inout ()
    ) -> CGSize {
        guard !subviews.isEmpty else { return .zero }
        let ideal = subviews.map { $0.sizeThatFits(.unspecified) }
        let widest = ideal.map(\.width).max() ?? 0
        let tallest = ideal.map(\.height).max() ?? 0
        let minimum = widest * CGFloat(subviews.count) + totalSpacing(subviews.count)
        guard let proposed = proposal.width, proposed.isFinite else {
            return CGSize(width: minimum, height: tallest)
        }
        return CGSize(width: max(minimum, proposed), height: tallest)
    }

    func placeSubviews(
        in bounds: CGRect,
        proposal: ProposedViewSize,
        subviews: Subviews,
        cache: inout ()
    ) {
        guard !subviews.isEmpty else { return }
        let width = (bounds.width - totalSpacing(subviews.count)) / CGFloat(subviews.count)
        var x = bounds.minX
        for subview in subviews {
            subview.place(
                at: CGPoint(x: x, y: bounds.midY),
                anchor: .leading,
                proposal: ProposedViewSize(width: width, height: bounds.height)
            )
            x += width + spacing
        }
    }

    private func totalSpacing(_ count: Int) -> CGFloat {
        spacing * CGFloat(max(0, count - 1))
    }
}

struct DulcetAlbumShelfItem: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let album: DulcetAlbum
    var offline = false
    /// The grid's column width, when the tile should fill its column; otherwise the fixed shelf
    /// size.
    var tileWidth: CGFloat?
    var onSelect: () -> Void = {}

    private var width: CGFloat {
        tileWidth ?? (dynamicTypeSize.isAccessibilitySize ? 260 : 126)
    }

    var body: some View {
        Button(action: onSelect) {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                ZStack(alignment: .bottomTrailing) {
                    DulcetArtworkView(artwork: album.artwork, size: tileWidth ?? 126, muted: offline)
                    if offline {
                        Image(systemName: "icloud.slash.fill")
                            .font(.caption.weight(.bold))
                            .foregroundStyle(.white) // dulcet-contrast-waiver: decorative-artwork-overlay
                            .padding(6)
                            .background(Color.black.opacity(0.64), in: Circle())
                            .padding(6)
                            .accessibilityHidden(true)
                    }
                }

                Text(album.title)
                    .font(.headline)
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 2)
                Text(DulcetStrings.artistNames(album.albumArtists))
                    .font(.subheadline)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                Text(DulcetStrings.trackCount(album.trackCount))
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
            }
            .frame(width: width, alignment: .leading)
            .contentShape(Rectangle())
        }
        .dulcetMediaButtonStyle(hover: .lift)
        .accessibilityLabel(DulcetStrings.albumAccessibility(
            album.title,
            artists: DulcetStrings.artistNames(album.albumArtists),
            tracks: DulcetStrings.trackCount(album.trackCount)
        ))
        // The tile opens the album; Play is in its context menu and on the album page.
        .accessibilityHint(offline ? DulcetStrings.offlineUnavailable : DulcetStrings.openAlbumHint)
        .accessibilityIdentifier("dulcet.library.album")
        .dulcetAlbumContextMenu(album: album, isEnabled: !offline)
        // An album whose track list has not been read has nothing to queue yet.
        .dulcetQueueDragSource(
            store: store,
            artwork: album.artwork,
            title: album.title,
            isEnabled: !offline && !album.tracks.isEmpty
        ) { .album(album) }
    }
}

/// A leading number column -- a track number or a rank -- as wide as two digits at the column's
/// own font, whatever the text size, so the artwork and titles after it line up from row 9 to row
/// 10. A wider number (row 100) still draws whole; it only widens its own row.
struct DulcetNumberColumn<Content: View>: View {
    let font: Font
    @ViewBuilder let content: Content

    var body: some View {
        ZStack(alignment: .trailing) {
            Text(verbatim: "00").font(font).hidden()
            content
        }
        .frame(minWidth: 20, alignment: .trailing)
    }
}

/// The hairline between rows of a track listing. A television listing has none: its rows sit on
/// the page with nothing behind them, and the focused row alone lifts on a platter, as Music's do.
/// Between song rows it starts at the title's leading edge, as Music's do; `init()` is full width
/// for lists whose rows have no title column. Lists draw none after their last row.
struct DulcetTrackListSeparator: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    private var songRow: (showsIndex: Bool, showsArtwork: Bool)?
    private var metrics = DulcetSongRowMetrics()

    init() {}

    /// Inset to the title of a `DulcetTrackRow` drawn with the same `showsIndex`/`showsArtwork`.
    init(songRowShowingIndex showsIndex: Bool, artwork showsArtwork: Bool) {
        songRow = (showsIndex, showsArtwork)
    }

    var body: some View {
#if !os(tvOS)
        Divider()
            .padding(.leading, songRow.map {
                metrics.titleLeading(showsIndex: $0.showsIndex, showsArtwork: $0.showsArtwork,
                                     dynamicTypeSize: dynamicTypeSize)
            } ?? 0)
#endif
    }
}

extension View {
    /// A song-row separator drawn over this row's top edge. Lazy lists use it in place of a
    /// sibling view, so each item stays one view and its appearance still marks the viewport.
    func dulcetSongRowSeparator(above: Bool, songRowShowingIndex showsIndex: Bool, artwork showsArtwork: Bool) -> some View {
        overlay(alignment: .top) {
            if above {
                DulcetTrackListSeparator(songRowShowingIndex: showsIndex, artwork: showsArtwork)
            }
        }
    }
}

/// The song row's scaled columns, shared with its separator so the hairline meets the title.
struct DulcetSongRowMetrics: DynamicProperty {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    /// The title of a row that leads with a cover, and the line under it: songs in a list, every
    /// kind of search result, and a playlist's songs while it is edited.
    static let coverRowTitleFont: Font = .callout.weight(.medium)
    static let coverRowDetailFont: Font = .caption

    @ScaledMetric(relativeTo: .body) private var scaledArtworkSize = DulcetMetrics.rowArtworkSize
    @ScaledMetric(relativeTo: .callout) private var scaledIndexColumnWidth = DulcetMetrics.songRowIndexColumnWidth
    @ScaledMetric(relativeTo: .caption) private var scaledStatusGlyphSize = DulcetMetrics.songRowStatusGlyphSize
    @ScaledMetric(relativeTo: .caption) private var scaledPersonSize = DulcetMetrics.songRowPersonSize

    /// Artwork scales with text on iPhone and iPad up to `rowArtworkMaxSize`; Mac and TV fix it.
    var artworkSize: CGFloat {
#if os(iOS)
        min(scaledArtworkSize, DulcetMetrics.rowArtworkMaxSize)
#else
        DulcetMetrics.rowArtworkSize
#endif
    }

    var indexColumnWidth: CGFloat { scaledIndexColumnWidth }

    /// The download glyph grows with text only up to `songRowStatusGlyphMaxSize`.
    var statusGlyphSize: CGFloat { min(scaledStatusGlyphSize, DulcetMetrics.songRowStatusGlyphMaxSize) }

    /// Who put a song into a shared playlist. Beside the title it keeps its size, so the title keeps its room.
    var personSize: CGFloat { dynamicTypeSize.isAccessibilitySize ? scaledPersonSize : DulcetMetrics.songRowPersonSize }

    /// Only a row without artwork has a number column: an album's tracklist. A row with
    /// artwork marks the current song on the artwork, as Music's do, so no row of a list
    /// grows a column the others lack.
    static func hasNumberColumn(showsIndex: Bool, showsArtwork: Bool) -> Bool {
        !showsArtwork
    }

    /// Where the title starts, from the row's leading edge.
    func titleLeading(showsIndex: Bool, showsArtwork: Bool, dynamicTypeSize: DynamicTypeSize) -> CGFloat {
        if Self.hasNumberColumn(showsIndex: showsIndex, showsArtwork: showsArtwork) {
            return indexColumnWidth + DulcetSpacing.xs
        }
        // Stacked rows put their artwork above the title, on the same leading edge.
        return dynamicTypeSize.isAccessibilitySize ? 0 : artworkSize + DulcetSpacing.xs
    }
}

/// The height and touch area of a song row, shared by the albums and artists listed among songs.
struct DulcetSongRowHeight: ViewModifier {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let artwork: Bool

    func body(content: Content) -> some View {
        content
            .padding(.vertical, dynamicTypeSize.isAccessibilitySize ? DulcetSpacing.xs : DulcetMetrics.denseRowVerticalPadding)
            .frame(minHeight: DulcetMetrics.rowMinHeight(artwork: artwork))
            .contentShape(Rectangle())
    }
}

enum DulcetTrackRowSurface {
    case window
    case control
    case regularMaterial
    /// The selected song's row on the Mac, filled with the accent colour.
    case selection
#if os(macOS)
    /// The same row while the keyboard is elsewhere.
    case unfocusedSelection
    /// Search's best matches and recent searches.
    case plate
#endif

    var primaryPair: DulcetRegisteredContrastPair {
        switch self {
        case .window: .primaryTextOnWindow
        case .control: .primaryTextOnControl
        case .regularMaterial: .primaryTextOnRegularMaterial
        case .selection: .labelOnAccentFill
#if os(macOS)
        case .unfocusedSelection: .primaryTextOnUnfocusedSelection
        case .plate: .primaryTextOnPlate
#endif
        }
    }

    var secondaryPair: DulcetRegisteredContrastPair {
        switch self {
        case .window: .secondaryTextOnWindow
        case .control: .secondaryTextOnControl
        case .regularMaterial: .secondaryTextOnRegularMaterial
        case .selection: .labelOnAccentFill
#if os(macOS)
        case .unfocusedSelection: .secondaryTextOnUnfocusedSelection
        case .plate: .secondaryTextOnPlate
#endif
        }
    }

    /// A failed download's mark: the danger colour where the row sits on the window, where it has
    /// a registered pair; the row's secondary colour on other surfaces.
    var failurePair: DulcetRegisteredContrastPair {
        switch self {
        case .window: .dangerIconOnWindow
        default: secondaryPair
        }
    }
}

/// What a track row's trailing mark says about its download. Waiting and transferring differ:
/// a queued song shows a still, dotted download mark, a transfer in progress a spinning one. A
/// failed download is filled and in the danger colour, so it never reads as information. The
/// transfer has no byte progress to draw a determinate ring from.
enum DulcetDownloadIndicator: Equatable {
    case waiting
    case waitingForWiFi
    case transferring
    case downloaded
    case failed
    case updateAvailable

    init?(_ state: DulcetDownloadState) {
        switch state {
        case .notDownloaded, .cached: return nil
        case .queued, .waitingForSpace: self = .waiting
        case .waitingForWiFi: self = .waitingForWiFi
        case .downloading: self = .transferring
        case .downloaded: self = .downloaded
        case .interrupted, .failed, .missingFile: self = .failed
        case .stale: self = .updateAvailable
        }
    }

    /// The symbol drawn; nil where a system progress indicator is drawn instead.
    var systemImage: String? {
        switch self {
        // A Wi-Fi symbol beside a song read as if the song itself waited to play.
        case .waiting, .waitingForWiFi: "arrow.down.circle.dotted"
        case .transferring: nil
        case .downloaded: "arrow.down.circle.fill"
        case .failed: "exclamationmark.circle.fill"
        case .updateAvailable: "exclamationmark.arrow.triangle.2.circlepath"
        }
    }

    var isFailure: Bool { self == .failed }
}

#if os(macOS) || os(iOS)
/// A row's menu button, there on every row as in Music: shown only under the pointer it left its column
/// empty, and the times beside it looked out of line.
struct DulcetRowMore<Items: View>: View {
    let title: String
    let pair: DulcetRegisteredContrastPair
    let identifier: String
    @ViewBuilder let items: () -> Items
#if os(macOS)
    private let size = DulcetMetrics.macRowMoreButtonSize
#else
    private let size = DulcetMetrics.minimumTouchTarget
#endif

    var body: some View {
        Menu(content: items) {
            Image(systemName: "ellipsis")
                .font(.body)
                .frame(width: size, height: size)
                .contentShape(Rectangle())
        }
        // A plain button-style menu preserves SwiftUI label opacity when AppKit paints it.
        .menuStyle(.button)
        .buttonStyle(.plain)
        .menuIndicator(.hidden)
        .dulcetForeground(pair)
        .fixedSize()
        .accessibilityLabel(DulcetStrings.readerRowAccessibility(DulcetStrings.more, title))
        .accessibilityIdentifier(identifier)
    }
}
#endif

func dulcetTrackSubtitle(artists: [String], album: String, showsArtist: Bool) -> String {
    guard showsArtist else { return album }
    return DulcetStrings.trackSubtitle(artists: DulcetStrings.artistNames(artists), album: album)
}

struct DulcetTrackRowSelection {
    let isSelected: Bool
    let identifier: String
    let accessibilityLabel: String
    let accessibilityHint: String
    let accessibilityValue: String?
}

struct DulcetTrackRow<Trailing: View>: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.dulcetNumberOnPage) private var numberOnPage
#if os(macOS)
    @Environment(\.dulcetMacSongList) private var songList
#endif
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack
    let showAlbum: Bool
    let index: Int
    var offline = false
    var surface: DulcetTrackRowSurface = .window
    var isCurrent = false
    /// Album pages number their rows and leave artwork to the header, as a track listing does.
    var showsArtwork = true
    var showsIndex = true
    var showsArtist = true
    /// A compact Top Songs row leaves the duration out so its title and album stay readable.
    private var showsDuration = true
    private var offersAlbum: Bool?
    /// The album's own artists, for a row without artwork: the row names its artists only when
    /// they differ.
    var albumArtists: [String] = []
    var queueAddition: DulcetQueueAddition?
    var onActivate: (() -> Void)?
    var onDownload: (() -> Void)?
    private var publishedRating: Int?
    /// Trailing content -- the reader's favourite heart. At the accessibility text sizes the row
    /// stacks and it sits on the meta line under the full-width title instead of crowding it.
    let trailing: Trailing
    private var libraryQuickTarget: DulcetFavouriteTarget?
    private var libraryQuickOnlyAdds = false
    private var showsAdder = false
    private var adder: DulcetPerson?
#if os(tvOS)
    @State private var trackMenuPresented = false
#endif
#if os(macOS)
    @State private var hovering = false
    @FocusState private var rowFocused: Bool
    @Environment(\.controlActiveState) private var controlActiveState
#endif
    private var metrics = DulcetSongRowMetrics()
    private var extraMenuActions = AnyView(EmptyView())
    private var allowsTrackDrag = true
    private var onUnavailable: (() -> Void)?
    private var activationIdentifier: String?
    private var selection: DulcetTrackRowSelection?
    private var moreIdentifier = "dulcet.track.more"
    private var searchPresentation: SearchPresentation?
#if os(macOS)
    private var macList: DulcetMacListRow?

    /// The row of a list that chooses its rows itself: clicks, keys and the menu are the list's.
    func inMacList(_ list: DulcetMacListRow?) -> Self {
        var row = self
        row.macList = list
        return row
    }
#endif

    private struct SearchPresentation {
        let deviceOnly: Bool
        let label: String
        let subtitleKind: String?
        let lyric: DulcetSearchLyric?
        let menu: AnyView
    }

    /// Search keeps its own actions and ranked identity while using the song row's columns.
    func searchPresentation<MenuItems: View>(
        deviceOnly: Bool,
        label: String,
        subtitleKind: String?,
        lyric: DulcetSearchLyric?,
        @ViewBuilder menu: () -> MenuItems
    ) -> Self {
        var row = self
        row.searchPresentation = SearchPresentation(
            deviceOnly: deviceOnly, label: label,
            subtitleKind: subtitleKind, lyric: lyric, menu: AnyView(menu())
        )
        return row
    }

    /// `onlyAdds` on a page whose own check already stands for its songs.
    func libraryQuickAction(_ target: DulcetFavouriteTarget?, onlyAdds: Bool = false) -> Self {
        var copy = self
        copy.libraryQuickTarget = target
        copy.libraryQuickOnlyAdds = onlyAdds
        return copy
    }

    /// Who put the song into a playlist several people share. A row whose adder nobody knows keeps the room, so the columns line up.
    func showingAdder(_ shows: Bool, _ person: DulcetPerson?) -> Self {
        var row = self
        row.showsAdder = shows
        row.adder = person
        return row
    }

    /// Go to Album in the menu, whether or not the row names the album.
    func offeringAlbum(_ offers: Bool?) -> Self {
        var row = self
        row.offersAlbum = offers
        return row
    }

    /// The main row can explain an offline song while More remains a separate control.
    func onUnavailableTap(_ action: @escaping () -> Void) -> Self {
        var row = self
        row.onUnavailable = action
        return row
    }

    func showingArtist(_ shows: Bool) -> Self {
        var row = self
        row.showsArtist = shows
        return row
    }

    /// Leaves the duration off the row's trailing edge.
    func showingDuration(_ shows: Bool) -> Self {
        var row = self
        row.showsDuration = shows
        return row
    }

    /// Queue-entry actions are distinct from the track's library and playback actions.
    func additionalMenuActions<Actions: View>(@ViewBuilder _ actions: () -> Actions) -> Self {
        var row = self
        row.extraMenuActions = AnyView(actions())
        return row
    }

    /// A queue entry moves an existing entry; dragging a catalog track adds another one.
    /// The queue owner installs its entry drag behavior outside this row.
    func queueEntry(activationIdentifier: String, moreIdentifier: String) -> Self {
        var row = self
        row.allowsTrackDrag = false
        row.activationIdentifier = activationIdentifier
        row.moreIdentifier = moreIdentifier
        return row
    }

    init(
        track: DulcetTrack,
        showAlbum: Bool,
        index: Int,
        offline: Bool = false,
        surface: DulcetTrackRowSurface = .window,
        isCurrent: Bool = false,
        showsArtwork: Bool = true,
        showsIndex: Bool = true,
        albumArtists: [String] = [],
        queueAddition: DulcetQueueAddition? = nil,
        onActivate: (() -> Void)? = nil,
        onDownload: (() -> Void)? = nil,
        publishedRating: Int? = nil,
        activationIdentifier: String? = nil,
        selection: DulcetTrackRowSelection? = nil,
        @ViewBuilder trailing: () -> Trailing
    ) {
        self.track = track
        self.showAlbum = showAlbum
        self.index = index
        self.offline = offline
        self.surface = surface
        self.isCurrent = isCurrent
        self.showsArtwork = showsArtwork
        self.showsIndex = showsIndex
        self.albumArtists = albumArtists
        self.queueAddition = queueAddition
        self.onActivate = onActivate
        self.onDownload = onDownload
        self.publishedRating = publishedRating
        self.activationIdentifier = activationIdentifier
        self.selection = selection
        self.trailing = trailing()
    }

    private var unavailableOffline: Bool {
        offline && (onUnavailable != nil || searchPresentation != nil || !track.downloadState.isLocallyPlayable)
    }

    /// On the Mac a song that cannot play now is still selected by a click, for its menu and Get Info.
    private var selectsUnavailable: Bool {
#if os(macOS)
        unavailableOffline && selection == nil && searchPresentation == nil && macList == nil
#else
        false
#endif
    }

    private var unavailabilityLabel: String {
        DulcetReaderCopy.trackUnavailable(deviceOffline: store.librarySession?.isDeviceOffline ?? true)
    }

    private var resolvedQueueAddition: DulcetQueueAddition {
        queueAddition ?? .track(track, in: store)
    }

    @MainActor
    static func offersQueueSwipeActions(
        track: DulcetTrack,
        addition: DulcetQueueAddition,
        in store: DulcetPresentationStore,
        offline: Bool = false,
        isSearchResult: Bool = false,
        hasActivation: Bool = true,
        allowsTrackDrag: Bool = true
    ) -> Bool {
        let unavailable = offline && (isSearchResult || !track.downloadState.isLocallyPlayable || !hasActivation)
        return allowsTrackDrag
            && track.availability == .playable
            && DulcetQueueInsertionMenuItems.isOffered(
                addition: addition,
                in: store,
                unavailableOffline: unavailable
            )
    }

    private var offersQueueSwipeActions: Bool {
        selection == nil && Self.offersQueueSwipeActions(
            track: track,
            addition: resolvedQueueAddition,
            in: store,
            offline: offline,
            isSearchResult: searchPresentation != nil,
            hasActivation: onActivate != nil,
            allowsTrackDrag: allowsTrackDrag
        )
    }

    var body: some View {
#if os(macOS)
        Group {
            if macList == nil {
                // Asked for here, not in the menu: only then is the menu made anew when the selection changes.
                let several = songList == nil ? nil : store.songSelection.menuForSeveral(with: track.id, in: songList)
                rowControls.contextMenu { if let several { several } else { trackMenuItems } }
            } else {
                rowControls
            }
        }
        .dulcetSongShareHost()
#else
        rowControls
#if os(iOS)
            .contextMenu { if selection == nil { trackMenuItems } }
            .dulcetRowSwipe(edge: .leading, allowsFullSwipe: false) {
                if selection == nil {
                    DulcetFavouriteMenuItem(target: .init(kind: .track, id: track.id), published: track.isFavorite)
                        .tint(.accentColor)
                }
            }
            .dulcetRowSwipe(edge: .trailing, allowsFullSwipe: true) {
                if offersQueueSwipeActions {
                    DulcetQueueInsertionMenuItems(
                        addition: resolvedQueueAddition,
                        haptic: .queue,
                        tintsForSwipe: true
                    )
                }
            }
            .dulcetSongShareHost()
#endif
#endif
    }

    private var rowControls: some View {
        HStack(alignment: dynamicTypeSize.isAccessibilitySize ? .top : .center, spacing: DulcetSpacing.xxs) {
            identifiedRow
                .frame(maxWidth: .infinity, alignment: .leading)
#if !os(tvOS)
            if let selection {
                Button(action: performActivation) {
                    Image(systemName: selection.isSelected ? "checkmark.circle.fill" : "plus.circle")
                        .font(.title3)
                        .frame(minWidth: DulcetMetrics.minimumTouchTarget, minHeight: DulcetMetrics.minimumTouchTarget)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.borderless)
                .dulcetForeground(selection.isSelected ? .accentTextOnWindow : .primaryTextOnWindow)
                .accessibilityLabel(selection.accessibilityLabel)
                .accessibilityHint(selection.accessibilityHint)
                .accessibilityValue(selection.accessibilityValue ?? String())
                .accessibilityAddTraits(selection.isSelected ? .isSelected : [])
                .accessibilityIdentifier(selection.identifier)
            } else {
#if os(macOS)
                if let libraryQuickTarget {
                    DulcetMyLibraryButton(
                        target: libraryQuickTarget,
                        albumRawID: store.libraryAlbumID(for: track)?.rawID,
                        style: .inline,
                        offersOnlyAdding: true,
                        itemTitle: track.title
                    )
                }
                DulcetRowMore(title: track.title, pair: drawnSurface.secondaryPair,
                                 identifier: moreIdentifier) {
                    trackMenuItems
                }
#else
                if let libraryQuickTarget {
                    DulcetMyLibraryButton(
                        target: libraryQuickTarget,
                        albumRawID: store.libraryAlbumID(for: track)?.rawID,
                        style: .glyph,
                        offersOnlyAdding: libraryQuickOnlyAdds,
                        itemTitle: track.title
                    )
                }
                Menu {
                    trackMenuItems
                } label: {
                    Image(systemName: "ellipsis")
                        .font(.body.weight(.semibold))
                        .frame(minWidth: DulcetMetrics.minimumTouchTarget, minHeight: DulcetMetrics.minimumTouchTarget)
                        .contentShape(Rectangle())
                }
                .menuStyle(.borderlessButton)
                // Music draws a row's More in the label colour on touch: an accent glyph on every
                // row was the busiest thing in a track list, and on iOS it stayed saturated under the
                // bars' scroll edge effect while the row's text faded beside it.
                .dulcetForeground(.primaryTextOnWindow)
                .fixedSize()
                .accessibilityLabel(DulcetStrings.readerRowAccessibility(DulcetStrings.more, track.title))
                .accessibilityIdentifier(moreIdentifier)
#endif
            }
#endif
        }
#if os(macOS)
        .onHover { hovering = $0 }
        .background {
            if isSelectedMacRow {
                // Past the text on both sides, as Music draws it, so the row's columns do not move.
                RoundedRectangle(cornerRadius: DulcetMetrics.macRowSelectionCornerRadius, style: .continuous)
                    .fill(drawnSurface == .selection ? Color.dulcetAccent : Color.dulcetUnfocusedSelection)
                    .padding(.horizontal, -DulcetSpacing.xs)
            }
        }
#endif
    }

    @ViewBuilder
    private var identifiedRow: some View {
        if let activationIdentifier {
            labelledRow.accessibilityIdentifier(activationIdentifier)
        } else {
            labelledRow
        }
    }

    @ViewBuilder
    private var labelledRow: some View {
        if selectsUnavailable {
#if os(macOS)
            playableMacRow
#endif
        } else if unavailableOffline, let onUnavailable {
            Button(action: onUnavailable) { rowContent.contentShape(Rectangle()) }
                .dulcetRowButtonStyle()
                .dulcetForeground(drawnSurface.primaryPair)
                .accessibilityLabel(rowAccessibilityLabel)
        } else if unavailableOffline && searchPresentation == nil {
            rowContent
                .accessibilityElement(children: .ignore)
                .dulcetForeground(drawnSurface.primaryPair)
                .accessibilityLabel(rowAccessibilityLabel)
                .accessibilityHint(selection?.accessibilityHint ?? String())
#if os(iOS)
                .contentShape(Rectangle())
                .onTapGesture { store.connectionNotice.say(toSong: true) }
#endif
        } else if onActivate == nil {
            rowContent
                .dulcetForeground(drawnSurface.primaryPair)
                .accessibilityLabel(rowAccessibilityLabel)
        } else {
        #if os(macOS)
            if selection == nil {
                playableMacRow
            } else {
                // A list to pick songs from: a click adds the song or takes it out.
                rowContent
                    .contentShape(Rectangle())
                    .onTapGesture { performActivation() }
                    .focusable()
                    .focused($rowFocused)
                    .onKeyPress(keys: [.return, .space]) { _ in
                        performActivation()
                        return .handled
                    }
                    .modifier(macRowAccessibility)
            }
        #else
            if allowsTrackDrag && selection == nil {
                touchActivation.dulcetQueueDragSource(
                    store: store,
                    artwork: track.artwork,
                    title: track.title,
                    isEnabled: track.availability == .playable && !unavailableOffline
                ) { queueAddition ?? .track(track, in: store) }
            } else {
                touchActivation
            }
        #endif
        }
    }

#if os(macOS)
    private var macRow: DulcetMacSongSelection.Row { .init(song: track.id, index: index) }

    private var isSelectedMacRow: Bool {
        if let macList { return macList.surface != .window }
        return selection == nil && (onActivate != nil || selectsUnavailable) && store.songSelection.holds(macRow)
    }

    @ViewBuilder
    private var playableMacRow: some View {
        let row = rowContent
            .dulcetMacSongRow(macRow, in: store.songSelection, track: track, focus: $rowFocused, menu: { AnyView(trackMenuItems) }, play: performActivation)
        if macList != nil {
            rowContent.modifier(macRowAccessibility)
        } else if allowsTrackDrag {
            row.dulcetMacPlaylistDragSource(store: store, id: track.id, artwork: track.artwork,
                                            addition: draggedSongs)
                .modifier(macRowAccessibility)
        } else {
            row.modifier(macRowAccessibility)
        }
    }

    /// Every song chosen, when the drag starts on one of them.
    private var draggedSongs: DulcetPlaylistAddition {
        guard let several = store.songSelection.several(with: macRow) else { return .songs([track.id.rawID], title: track.title) }
        return .songs(several.map(\.id.rawID), title: DulcetStrings.trackCount(several.count))
    }

    private var macRowAccessibility: MacRowAccessibility {
        MacRowAccessibility(
            label: rowAccessibilityLabel, value: rowAccessibilityValue, pair: drawnSurface.primaryPair,
            isSelected: isSelectedMacRow, activate: performActivation
        )
    }

    private struct MacRowAccessibility: ViewModifier {
        let label: String
        let value: String
        let pair: DulcetRegisteredContrastPair
        let isSelected: Bool
        let activate: () -> Void

        func body(content: Content) -> some View {
            content
                .accessibilityElement(children: .ignore)
                .accessibilityAddTraits(isSelected ? [.isButton, .isSelected] : .isButton)
                .accessibilityAction { activate() }
                .dulcetForeground(pair)
                .accessibilityLabel(label)
                .accessibilityValue(value)
                .accessibilityHint(DulcetStrings.play)
        }
    }
#endif

    /// The selected row's text sits on the selection's fill, any other on the list's own surface.
    private var drawnSurface: DulcetTrackRowSurface {
#if os(macOS)
        if let macList { return macList.surface }
        if isSelectedMacRow { return showsKeyboardSelection ? .selection : .unfocusedSelection }
#endif
        return surface
    }

#if !os(macOS)
    private var touchActivation: some View {
        Button(action: performActivation) { rowContent }
#if os(tvOS)
            .buttonStyle(DulcetTVFocusedRowButtonStyle(keepsFocusAppearance: trackMenuPresented))
            .contextMenu {
                trackMenuItems
                    .onAppear { trackMenuPresented = true }
                    .onDisappear { trackMenuPresented = false }
            }
#else
            .dulcetRowButtonStyle()
#endif
            .dulcetForeground(drawnSurface.primaryPair)
            .accessibilityLabel(rowAccessibilityLabel)
            .accessibilityValue(rowAccessibilityValue)
            .accessibilityHint(selection?.accessibilityHint ?? DulcetStrings.play)
    }
#endif

    @ViewBuilder
    private var trackMenuItems: some View {
#if os(macOS)
        if let macList {
            macList.menu
        } else {
            songMenuItems
        }
#else
        songMenuItems
#endif
    }

    @ViewBuilder
    private var songMenuItems: some View {
        if let searchPresentation {
            searchPresentation.menu
        } else {
            DulcetTrackMenuItems(track: track, onPlay: unavailableOffline ? nil : onActivate,
                queueAddition: queueAddition, offersAlbum: offersAlbum ?? (showAlbum || showsArtwork), publishedRating: publishedRating,
                onDownload: onDownload,
                onNavigate: {}, unavailableOffline: unavailableOffline)
            extraMenuActions
        }
    }

    private var rowContent: some View {
        Group {
            if dynamicTypeSize.isAccessibilitySize {
                // A large type size cannot carry one line: the title takes the full width beside
                // the number or artwork, and the duration and status move under it. Words then
                // fit whole -- the cramped line hyphenated them ("Twen-ty Nine Sec-onds").
                stackedRowContent
            } else {
                inlineRowContent
            }
        }
        // No horizontal padding: the row's first column starts on the page's content margin,
        // with the headers and section titles above it.
        .modifier(DulcetSongRowHeight(artwork: showsArtwork))
    }

    private var inlineRowContent: some View {
        HStack(alignment: .center, spacing: DulcetSpacing.xs) {
            numberColumn
            if showsArtwork {
                artwork
            }
#if os(macOS)
            if let columns = macList?.columns, let artist = columns.artist, let album = columns.album {
                styledTitle.frame(maxWidth: .infinity, alignment: .leading)
                columnText(DulcetStrings.artistNames(track.artistNames)).frame(width: artist, alignment: .leading)
                columnText(track.albumTitle ?? String()).frame(width: album, alignment: .leading)
            } else {
                titleStack
                Spacer(minLength: DulcetSpacing.xs)
            }
#else
            titleStack
            Spacer(minLength: DulcetSpacing.xs)
#endif
#if os(macOS)
            // In a list with columns the slot stays, or the columns before it would move over.
            if macList != nil { ZStack { statusGlyph }.frame(width: DulcetMetrics.trailingStatusSlotWidth) } else { statusSlot }
#else
            statusSlot
#endif
            if showsAdder {
                adderDisc.frame(width: metrics.personSize)
            }
            durationOrOffline
        }
    }

#if os(macOS)
    private func columnText(_ text: String) -> some View {
        Text(text)
            .font(.callout)
            .dulcetForeground(drawnSurface.secondaryPair)
            .lineLimit(1)
    }
#endif

    /// At the accessibility sizes the number or artwork tops the first title line, and the
    /// duration and status share a line under the title.
    private var stackedRowContent: some View {
        HStack(alignment: .top, spacing: DulcetSpacing.xs) {
            // A number is narrow enough to stay beside the title; artwork is not -- beside it
            // the title fell to a word a line -- so artwork takes a line of its own above.
            numberColumn
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                if showsArtwork {
                    artwork
                        .padding(.bottom, DulcetSpacing.xxs)
                }
                titleStack
                HStack(alignment: .center, spacing: DulcetSpacing.xs) {
                    statusGlyph
                    adderDisc
                    // Leading-aligned under the title: the inline row's fixed column would
                    // right-align the time inside it and open a gap after the status glyph.
                    durationText(fixedColumn: false)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private var adderDisc: some View {
        if showsAdder, let adder { DulcetPersonDisc(person: adder, size: metrics.personSize) }
    }

    /// A fixed-width slot before the duration. Without a status there is no slot: no glyph is no view.
    private var statusSlot: some View {
        statusGlyph
            .frame(width: DulcetMetrics.trailingStatusSlotWidth)
    }

    @ViewBuilder
    private var statusGlyph: some View {
        if (!unavailableOffline || track.downloadState == .missingFile),
           DulcetDownloadIndicator(track.downloadState) != nil {
            downloadStateGlyph
        } else {
            trailing
        }
    }

    /// The number column, kept even when empty so titles line up row to row.
    @ViewBuilder
    private var numberColumn: some View {
        if DulcetSongRowMetrics.hasNumberColumn(showsIndex: showsIndex, showsArtwork: showsArtwork) {
            ZStack(alignment: .trailing) {
                if showsHoverPlay {
                    // The button fills what it is given: a cover, or this column.
                    hoverPlay.frame(width: metrics.indexColumnWidth)
                } else if isCurrent {
                    // Smaller than the numbers' font: wider than the column, it pushed its row's
                    // title out of line with the titles beside it.
                    Image(systemName: "speaker.wave.2.fill")
                        .font(.caption)
                        .dulcetForeground(drawnSurface.primaryPair)
                } else if showsIndex {
                    Text(String(numberOnPage ?? track.trackNumber.map { showsArtwork ? index : $0 } ?? index))
                        .font(indexFont)
                        .dulcetForeground(drawnSurface.secondaryPair)
                }
            }
            .frame(minWidth: metrics.indexColumnWidth, alignment: .trailing)
            .accessibilityHidden(true)
        }
    }

    /// On the Mac a click selects, so the row under the pointer offers Play where its number or cover
    /// is, and Pause on the song that is playing.
    private var showsHoverPlay: Bool {
#if os(macOS)
        hovering && selection == nil && onActivate != nil && !unavailableOffline
#else
        false
#endif
    }

    @ViewBuilder
    private var hoverPlay: some View {
#if os(macOS)
        let isPlaying = store.playsTarget(.song(track.id))
        Button {
            if isCurrent {
                store.sendPlaybackControl(isPlaying ? .pause : .play)
            } else {
                performActivation()
            }
        } label: {
            Image(systemName: isPlaying ? "pause.fill" : "play.fill")
                .font(.callout)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .dulcetForeground(showsArtwork ? .primaryTextOnWindow : drawnSurface.primaryPair)
        .accessibilityHidden(true)
#endif
    }

    private var indexFont: Font {
        showsArtwork ? .caption.monospacedDigit() : .callout.monospacedDigit()
    }

    private var artwork: some View {
        DulcetArtworkView(
            artwork: track.artwork,
            size: metrics.artworkSize,
            muted: unavailableOffline
        )
        .opacity(unavailableOffline ? DulcetMetrics.unavailableArtworkOpacity : 1)
        .overlay {
            if isCurrent || showsHoverPlay {
                // The current song's mark sits on its artwork under a window-coloured scrim.
                RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: metrics.artworkSize), style: .continuous)
                    .fill(Color.dulcetWindow.opacity(0.72))
                    .overlay {
                        if showsHoverPlay {
                            hoverPlay
                        } else {
                            Image(systemName: "speaker.wave.2.fill")
                                .font(.system(size: metrics.artworkSize * 0.36))
                                .dulcetForeground(.primaryTextOnWindow)
                        }
                    }
                    .accessibilityHidden(true)
            }
        }
    }

    private var titleStack: some View {
        VStack(alignment: .leading, spacing: 0) {
            styledTitle
            if showsArtwork || showsArtistLine {
                subtitleText
                    .font(DulcetSongRowMetrics.coverRowDetailFont)
                    .dulcetForeground(drawnSurface.secondaryPair)
                    .lineLimit(dynamicTypeSize >= .xxLarge ? nil : 1)
            }
            searchPresentation?.lyric
        }
    }

    @ViewBuilder
    private var subtitleText: some View {
#if os(iOS)
        if searchPresentation != nil, showAlbum {
            // One line, so every result is as tall as the next: the artist leads and a long album's name is cut off.
            if dynamicTypeSize.isAccessibilitySize {
                splitSearchSubtitle
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                Text(searchPresentation?.subtitleKind.map {
                    DulcetStrings.searchResultSubtitle(kind: $0, detail: trackSubtitle)
                } ?? trackSubtitle)
            }
        } else {
            Text(trackSubtitle)
        }
#else
        Text(searchPresentation?.subtitleKind.map {
            DulcetStrings.searchResultSubtitle(kind: $0, detail: DulcetStrings.artistNames(track.artistNames))
        } ?? trackSubtitle)
#endif
    }

#if os(iOS)
    private var splitSearchSubtitle: some View {
        VStack(alignment: .leading, spacing: 0) {
            if let kind = searchPresentation?.subtitleKind {
                Text(DulcetStrings.searchResultSubtitle(kind: kind, detail: DulcetStrings.artistNames(track.artistNames)))
            } else if !track.artistNames.isEmpty {
                Text(DulcetStrings.artistNames(track.artistNames))
            }
            Text(track.albumTitle ?? DulcetStrings.withoutAlbum)
        }
    }
#endif

    private var styledTitle: some View {
        Text(track.title)
            .font(showsArtwork ? DulcetSongRowMetrics.coverRowTitleFont : .body)
            .dulcetForeground(unavailableOffline ? drawnSurface.secondaryPair : drawnSurface.primaryPair)
            .lineLimit(dynamicTypeSize >= .xxLarge ? nil : 1)
    }

    @ViewBuilder
    private var durationOrOffline: some View { durationText(fixedColumn: true) }

    @ViewBuilder
    private func durationText(fixedColumn: Bool) -> some View {
        if showsDuration {
            // A fixed column as wide as "00:00", trailing-aligned, so a short value or a dash
            // leaves the status slot where every other row has it; a longer time still fits.
            ZStack(alignment: .trailing) {
                if fixedColumn { Text(verbatim: "00:00").hidden() }
                Text(track.duration.dulcetDuration)
                    .dulcetForeground(drawnSurface.secondaryPair)
            }
            .font(.subheadline.monospacedDigit())
            .fixedSize()
            .layoutPriority(1)
        }
    }

    private func performActivation() {
#if os(iOS)
        if DulcetOpenSwipe.close() { return }
#endif
#if os(macOS)
        if selectsUnavailable { onUnavailable?(); return }
#endif
        guard !unavailableOffline || searchPresentation != nil else { return }
        onActivate?()
    }

    /// An album listing repeats the album artist on every row only when this track's artists
    /// differ from it, which is when the line carries information.
    private var showsArtistLine: Bool {
        showsArtist && !track.artistNames.isEmpty && Set(track.artistNames) != Set(albumArtists)
    }

    private var trackSubtitle: String {
        let artists = showsArtist ? DulcetStrings.artistNames(track.artistNames) : ""
        if showAlbum, let album = track.albumTitle {
            return dulcetTrackSubtitle(artists: track.artistNames, album: album, showsArtist: showsArtist)
        }
        if !showsArtist { return "" }
        if track.albumTitle == nil {
            return DulcetStrings.trackSubtitle(artists: artists, album: DulcetStrings.withoutAlbum)
        }
        return artists
    }

    private var accessibilityLabel: String {
        if unavailableOffline {
            return DulcetStrings.unavailableTrackAccessibility(
                title: track.title,
                subtitle: trackSubtitle,
                duration: track.duration.dulcetDuration,
                availability: unavailabilityLabel
            )
        }
        return DulcetStrings.trackAccessibility(
            title: track.title,
            subtitle: trackSubtitle,
            duration: track.duration.dulcetDuration
        )
    }

    private var rowAccessibilityLabel: String {
        if let searchPresentation { return searchPresentation.label }
        let label = isCurrent ? DulcetStrings.currentTrackAccessibility(accessibilityLabel) : accessibilityLabel
        guard showsAdder, let adder else { return label }
        return DulcetStrings.readerRowAccessibility(label, adder.isMe ? DulcetStrings.playlistAddedByYou : DulcetStrings.playlistAddedBy(adder.name))
    }

    private var rowAccessibilityValue: String {
        if let value = selection?.accessibilityValue { return value }
        guard let searchPresentation else { return downloadStateAccessibilityValue }
        if unavailableOffline { return unavailabilityLabel }
        return [
            track.duration == nil ? nil : track.duration.dulcetDuration,
            searchPresentation.deviceOnly ? DulcetStrings.readerSearchRowDevice : nil,
            downloadStateAccessibilityValue.isEmpty ? nil : downloadStateAccessibilityValue,
        ].compactMap { $0 }.joined(separator: ", ")
    }

    /// Where this row's download stands, read with the row: nothing until a download exists. It
    /// does not ask for `onDownload`: a queued or downloading song has nothing to offer in its
    /// menu, and those are the states a person waits on.
    private var downloadStateAccessibilityValue: String {
        if track.downloadState == .missingFile { return DulcetStrings.downloadMissing }
        guard !offline || track.downloadState == .downloaded || track.downloadState == .stale
            || track.downloadState == .waitingForWiFi || track.downloadState == .waitingForSpace else { return "" }
        switch track.downloadState {
        case .notDownloaded: return ""
        case .cached: return "Cached for offline playback"
        case .queued: return DulcetStrings.downloadQueued
        case .waitingForWiFi: return DulcetStrings.downloadWaitingForWiFi
        case .waitingForSpace: return DulcetStrings.downloadNotEnoughSpace
        case .downloading: return DulcetStrings.downloading
        case .downloaded: return DulcetStrings.downloaded
        case .interrupted, .failed: return DulcetStrings.downloadFailed
        case .missingFile: return DulcetStrings.downloadMissing
        case .stale: return DulcetStrings.downloadUpdateAvailable
        }
    }

    @ViewBuilder
    private var downloadStateGlyph: some View {
        Group {
            switch DulcetDownloadIndicator(track.downloadState) {
            case nil:
                EmptyView()
            case .transferring?:
                ProgressView()
                    .controlSize(.small)
            case let indicator?:
                if let symbol = indicator.systemImage {
                    Image(systemName: symbol)
                        .dulcetForeground(downloadIndicatorPair(indicator))
                }
            }
        }
        .font(.system(size: metrics.statusGlyphSize))
        .accessibilityHidden(true)
    }

    private func downloadIndicatorPair(_ indicator: DulcetDownloadIndicator) -> DulcetRegisteredContrastPair {
        indicator.isFailure ? drawnSurface.failurePair : drawnSurface.secondaryPair
    }

#if os(macOS)
    /// Whether the selection takes the accent colour: the keyboard is in this row, in the front window.
    private var showsKeyboardSelection: Bool {
        (rowFocused || !store.songSelection.others.isEmpty && store.songSelection.keyboardRow != nil) && controlActiveState != .inactive
    }
#endif

    #if os(macOS)
    @ViewBuilder
    private func downloadControl(action: @escaping () -> Void) -> some View {
        downloadControlContent(action: action)
            .accessibilityIdentifier("dulcet.track.download")
    }

    @ViewBuilder
    private func downloadControlContent(action: @escaping () -> Void) -> some View {
        switch track.downloadState {
        case .notDownloaded, .cached:
            Button(DulcetStrings.download, systemImage: "arrow.down.circle", action: action)
                .labelStyle(.iconOnly)
                .buttonStyle(.borderless)
                .help(DulcetStrings.download)
                .accessibilityLabel(DulcetStrings.download)
        case .queued, .downloading:
            ProgressView()
                .controlSize(.small)
                .help(DulcetStrings.downloading)
                .accessibilityLabel(DulcetStrings.downloading)
        case .waitingForWiFi:
            Button(DulcetStrings.downloadNow, systemImage: "arrow.down.circle.dotted", action: action)
                .labelStyle(.iconOnly)
                .buttonStyle(.borderless)
                .help(DulcetStrings.downloadWaitingForWiFi)
                .accessibilityLabel(DulcetStrings.downloadWaitingForWiFi)
        case .waitingForSpace:
            Button(DulcetStrings.download, systemImage: "arrow.down.circle.dotted", action: action)
                .labelStyle(.iconOnly)
                .buttonStyle(.borderless)
                .help(DulcetStrings.downloadNotEnoughSpace)
                .accessibilityLabel(DulcetStrings.downloadNotEnoughSpace)
        case .interrupted, .failed:
            Button(DulcetStrings.retryDownload, systemImage: "arrow.clockwise", action: action)
                .labelStyle(.iconOnly)
                .buttonStyle(.borderless)
                .help(DulcetStrings.retryDownload)
                .accessibilityLabel(DulcetStrings.retryDownload)
        case .missingFile:
            Button(DulcetStrings.downloadAgain, systemImage: "arrow.down.circle", action: action)
                .labelStyle(.iconOnly)
                .buttonStyle(.borderless)
                .help(DulcetStrings.downloadAgain)
                .accessibilityLabel(DulcetStrings.downloadAgain)
        case .downloaded:
            Image(systemName: "checkmark.circle.fill")
                .dulcetForeground(drawnSurface.secondaryPair)
                .help(DulcetStrings.downloaded)
                .accessibilityLabel(DulcetStrings.downloaded)
        case .stale:
            Image(systemName: "exclamationmark.arrow.triangle.2.circlepath")
                .dulcetForeground(drawnSurface.secondaryPair)
                .help(DulcetStrings.downloadUpdateAvailable)
                .accessibilityLabel(DulcetStrings.downloadUpdateAvailable)
        }
    }
    #endif
}

extension DulcetTrackRow where Trailing == EmptyView {
    init(
        track: DulcetTrack,
        showAlbum: Bool,
        index: Int,
        offline: Bool = false,
        surface: DulcetTrackRowSurface = .window,
        isCurrent: Bool = false,
        showsArtwork: Bool = true,
        showsIndex: Bool = true,
        albumArtists: [String] = [],
        queueAddition: DulcetQueueAddition? = nil,
        onActivate: (() -> Void)? = nil,
        onDownload: (() -> Void)? = nil,
        publishedRating: Int? = nil,
        activationIdentifier: String? = nil
    ) {
        self.init(
            track: track,
            showAlbum: showAlbum,
            index: index,
            offline: offline,
            surface: surface,
            isCurrent: isCurrent,
            showsArtwork: showsArtwork,
            showsIndex: showsIndex,
            albumArtists: albumArtists,
            queueAddition: queueAddition,
            onActivate: onActivate,
            onDownload: onDownload,
            publishedRating: publishedRating,
            activationIdentifier: activationIdentifier,
            trailing: { EmptyView() }
        )
    }
}

struct DulcetAlbumDetailView: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let album: DulcetAlbum
    var tracksFailure: DulcetLibraryFailure?
    var onPlay: () -> Void = {}
    var onShuffle: () -> Void = {}
    var onActivateTrack: (DulcetTrack) -> Void = { _ in }
    var onRetryTracks: () -> Void = {}

    @State private var titleAboveViewport = false

    var body: some View {
        // The width is read before the ScrollView, as the library grid does, so the header's
        // arrangement follows the space the page was given and nothing measured inside it.
        GeometryReader { geometry in
            let width = geometry.size.width
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
#if os(iOS)
            List {
                Group {
                    DulcetAlbumHeader(
                        album: album,
                        layout: Self.headerLayout(
                            width: width,
                            accessibilitySize: dynamicTypeSize.isAccessibilitySize
                        ),
                        artworkSize: Self.artworkSize(
                            width: width,
                            inset: inset,
                            accessibilitySize: dynamicTypeSize.isAccessibilitySize
                        ),
                        onPlay: onPlay,
                        onShuffle: onShuffle,
                        isPlaying: store.playsTarget(.collection(.album, album.id))
                    )
                    .padding(.bottom, DulcetSpacing.lg)

                    if let tracksFailure {
                        trackListFailure(tracksFailure)
                            .padding(.bottom, DulcetSpacing.lg)
                    } else if !album.areTracksLoaded {
                        trackListLoading
                            .padding(.bottom, DulcetSpacing.lg)
                    }

                    trackListingRows
                }
                .listRowInsets(EdgeInsets(top: 0, leading: inset, bottom: 0, trailing: inset))
                .listRowSeparator(.hidden)
                .listRowBackground(Color.clear)
            }
            .listStyle(.plain)
            .scrollContentBackground(.hidden)
            .environment(\.defaultMinListRowHeight, 0)
            .contentMargins(.vertical, DulcetSpacing.lg, for: .scrollContent)
            .coordinateSpace(name: "dulcet.detail.scroll")
            .onPreferenceChange(DulcetDetailTitleBottom.self) { bottom in
                if bottom.isFinite { titleAboveViewport = bottom < 0 }
            }
#else
            ScrollView {
                VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                    DulcetAlbumHeader(
                        album: album,
                        layout: Self.headerLayout(
                            width: width,
                            accessibilitySize: dynamicTypeSize.isAccessibilitySize
                        ),
                        artworkSize: Self.artworkSize(
                            width: width,
                            inset: inset,
                            accessibilitySize: dynamicTypeSize.isAccessibilitySize
                        ),
                        onPlay: onPlay,
                        onShuffle: onShuffle,
                        isPlaying: store.playsTarget(.collection(.album, album.id))
                    )

                    if let tracksFailure {
                        trackListFailure(tracksFailure)
                    } else if !album.areTracksLoaded {
                        trackListLoading
                    }

                    trackListing
                }
                .padding(.horizontal, inset)
                .padding(.vertical, DulcetSpacing.lg)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .coordinateSpace(name: "dulcet.detail.scroll")
            .onPreferenceChange(DulcetDetailTitleBottom.self) { titleAboveViewport = $0 < 0 }
#endif
        }
#if os(iOS)
        .background {
            DulcetPlayerBackdrop(artwork: album.artwork, style: .album)
                .ignoresSafeArea(.container, edges: .top)
        }
#endif
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
        .dulcetDetailNavigationTitle(album.title, visible: titleAboveViewport, showsArtworkUnderBar: true)
#if !os(tvOS)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                DulcetPageMoreMenu(identifier: "dulcet.album.more") { DulcetShareMenuItem(album: album) }
                    .dulcetSongShareHost()
                    .dulcetToolbarMenuTint()
            }
        }
#endif
#if os(iOS)
        .toolbarTitleDisplayMode(.inline)
#endif
    }

    /// The album page's arrangement is the shared detail header's.
    typealias HeaderLayout = DulcetDetailHeaderArrangement

    /// One decision, on the width the page was given (`DulcetDetailHeaderArrangement.forWidth`).
    static func headerLayout(width: CGFloat, accessibilitySize: Bool) -> HeaderLayout {
        .forWidth(width, accessibilitySize: accessibilitySize)
    }

    /// The shared header's artwork size, never wider than the column inside the page's insets.
    static func artworkSize(width: CGFloat, inset: CGFloat, accessibilitySize: Bool) -> CGFloat {
        let layout = headerLayout(width: width, accessibilitySize: accessibilitySize)
        return min(
            layout.artworkSize(width: width, accessibilitySize: accessibilitySize),
            max(0, width - 2 * inset)
        )
    }

#if os(iOS)
    @ViewBuilder
    private var trackListingRows: some View {
        let multipleDiscs = album.discNumbers.count > 1
        ForEach(album.discNumbers, id: \.self) { disc in
            if multipleDiscs {
                Text(DulcetStrings.discTitle(disc))
                    .font(.headline)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .padding(.top, disc == album.discNumbers.first ? 0 : DulcetSpacing.lg)
                    .padding(.bottom, DulcetSpacing.xs)
                    .accessibilityAddTraits(.isHeader)
            }
            let tracks = album.tracks.filter { ($0.discNumber ?? 1) == disc }
            ForEach(Array(tracks.enumerated()), id: \.element.id) { index, track in
                let track = track.replacingDownloadState(store.downloadState(for: track))
                DulcetTrackRow(
                    track: track,
                    showAlbum: false,
                    index: index + 1,
                    surface: .window,
                    isCurrent: store.isNowPlaying(track),
                    showsArtwork: false,
                    albumArtists: album.albumArtists,
                    onActivate: { onActivateTrack(track) },
                    onDownload: store.downloadAction(for: track)
                )
                .showingDuration(false)
                .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: true, artwork: false)
            }
        }
    }
#else
    @ViewBuilder
    private var trackListing: some View {
        let multipleDiscs = album.discNumbers.count > 1
        ForEach(album.discNumbers, id: \.self) { disc in
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                if multipleDiscs {
                    Text(DulcetStrings.discTitle(disc))
                        .font(.headline)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .accessibilityAddTraits(.isHeader)
                }

                VStack(spacing: 0) {
                    let tracks = album.tracks.filter { ($0.discNumber ?? 1) == disc }
                    ForEach(Array(tracks.enumerated()), id: \.element.id) { index, track in
                        let track = track.replacingDownloadState(store.downloadState(for: track))
                        DulcetTrackRow(
                            track: track,
                            showAlbum: false,
                            index: index + 1,
                            surface: .window,
                            isCurrent: store.isNowPlaying(track),
                            showsArtwork: false,
                            albumArtists: album.albumArtists,
                            onActivate: { onActivateTrack(track) },
                            onDownload: store.downloadAction(for: track)
                        )
                        .dulcetTrackContextMenu(
                            track: track,
                            onPlay: { onActivateTrack(track) },
                            offersAlbum: false,
                            onDownload: store.downloadAction(for: track)
                        )
                        if track.id != tracks.last?.id {
                            DulcetTrackListSeparator(songRowShowingIndex: true, artwork: false)
                        }
                    }
                }
            }
        }
    }
#endif

    private var trackListLoading: some View {
        HStack(spacing: DulcetSpacing.sm) {
            ProgressView()
                .controlSize(.small)
                .accessibilityHidden(true)
            Text(DulcetStrings.albumTracksLoading)
                .dulcetForeground(.secondaryTextOnWindow)
        }
        .frame(maxWidth: .infinity)
        .accessibilityElement(children: .combine)
        .accessibilityLabel(DulcetStrings.albumTracksLoading)
    }

    private func trackListFailure(_ failure: DulcetLibraryFailure) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            Label(DulcetStrings.albumTracksErrorTitle, systemImage: "exclamationmark.triangle")
                .font(.headline)
            Text(DulcetLibraryErrorView.message(for: failure))
                .dulcetForeground(.secondaryTextOnWindow)
                .lineLimit(nil)
            Button(DulcetStrings.albumTracksRetry, systemImage: "arrow.clockwise", action: onRetryTracks)
                .buttonStyle(.bordered)
                .accessibilityLabel(DulcetStrings.albumTracksRetry)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// An album page's header without a reader session, drawn by the shared `DulcetDetailHeader`.
struct DulcetAlbumHeader: View {
    let album: DulcetAlbum
    let layout: DulcetAlbumDetailView.HeaderLayout
    let artworkSize: CGFloat
    let onPlay: () -> Void
    let onShuffle: () -> Void
    var isPlaying = false

    var body: some View {
        DulcetDetailHeader(
            title: album.title,
            titleIdentifier: "dulcet.album.title",
            metadata: DulcetStrings.albumMetadata(year: album.year, trackCount: album.trackCount,
                dolbyAtmos: album.tracks.contains(where: \.hasAtmosMix)),
            arrangement: layout,
            artworkSize: artworkSize
        ) { size in
            DulcetArtworkView(artwork: album.artwork, size: size)
                .accessibilityIdentifier("dulcet.album.artwork")
        } credit: {
            DulcetArtistLink(
                credits: album.credits.filter { $0.role == .albumArtist },
                font: .title3
            )
            .accessibilityIdentifier("dulcet.album.artist")
        } accessory: {
            EmptyView()
        } actions: {
            DulcetCollectionActions { playButton } secondary: { shuffleButton }
        }
    }

    private var playButton: some View {
        DulcetHeaderPlayAction(
            isEnabled: !album.tracks.isEmpty,
            isDefaultAction: true,
            isCollectionAction: true,
            isPlaying: isPlaying,
            action: onPlay
        )
        .accessibilityLabel(isPlaying ? DulcetStrings.pause : DulcetStrings.play)
        .accessibilityIdentifier("dulcet.album.play")
    }

    private var shuffleButton: some View {
        DulcetHeaderShuffleAction(isEnabled: !album.tracks.isEmpty, action: onShuffle)
        .accessibilityIdentifier("dulcet.album.shuffle")
    }
}

/// Artist names that lead to the artist's page when the library has one.
///
/// One linkable artist is a button; several are a menu naming each; none is plain text. A name
/// is never styled as a link unless following it shows a page.
struct DulcetArtistLink: View {
    @Environment(DulcetPresentationStore.self) private var store
    let credits: [DulcetCredit]
    var font: Font = .body
    var onNavigate: () -> Void = {}

    var body: some View {
        let names = DulcetStrings.artistNames(credits.map(\.name))
#if os(tvOS)
        // Not a focus stop on TV (the album's More reaches the artist), so not link-tinted; the
        // label colour, as Music's TV header sets its artist line, rather than a faded grey.
        Text(names)
            .font(font)
            .dulcetForeground(.primaryTextOnWindow)
            .lineLimit(nil)
#else
        let targets = linkTargets
        if targets.count == 1, let target = targets.first {
            Button {
                onNavigate()
                store.showArtist(target.id)
            } label: {
                Text(names).font(font)
            }
            .buttonStyle(.plain)
            .dulcetHoverEffect()
            .dulcetForeground(.accentTextOnWindow)
            .accessibilityAddTraits(.isLink)
            .accessibilityHint(DulcetStrings.goToArtist)
        } else if targets.count > 1 {
            Menu {
                ForEach(targets, id: \.id) { target in
                    Button(target.name) {
                        onNavigate()
                        store.showArtist(target.id)
                    }
                }
            } label: {
                Text(names).font(font)
            }
            .menuStyle(.button)
            .buttonStyle(.plain)
            .dulcetHoverEffect()
            .fixedSize()
            .dulcetForeground(.accentTextOnWindow)
            .accessibilityHint(DulcetStrings.goToArtist)
        } else {
            plain(names)
        }
#endif
    }

    private func plain(_ names: String) -> some View {
        Text(names)
            .font(font)
            .dulcetForeground(.secondaryTextOnWindow)
            .lineLimit(nil)
    }

    private var linkTargets: [(name: String, id: DulcetProviderItemID)] {
        var seen = Set<DulcetProviderItemID>()
        return credits.compactMap { credit in
            guard let id = store.libraryArtistID(for: credit), seen.insert(id).inserted else {
                return nil
            }
            return (credit.name, id)
        }
    }
}

/// An album title that leads to the album's page when the library can identify it.
struct DulcetAlbumLink: View {
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack
    let title: String
    var onNavigate: () -> Void = {}

    var body: some View {
#if os(tvOS)
        plain
#else
        if let id = store.libraryAlbumID(for: track) {
            Button {
                onNavigate()
                store.showAlbum(id)
            } label: {
                Text(title).font(.subheadline)
            }
            .buttonStyle(.plain)
            .dulcetHoverEffect()
            .dulcetForeground(.secondaryTextOnWindow)
            .accessibilityAddTraits(.isLink)
            .accessibilityHint(DulcetStrings.goToAlbum)
        } else {
            plain
        }
#endif
    }

    private var plain: some View {
        Text(title)
            .font(.subheadline)
            .dulcetForeground(.secondaryTextOnWindow)
            .lineLimit(nil)
    }
}

extension View {
    /// Play, Play Next, Add to Queue, Rating, Go to Album and Go to Artist for one track — each
    /// only when it can act. `publishedRating` is the rating in the row being drawn, when the row
    /// carries one. On tvOS the menu opens on a press and hold of the remote's clickpad.
    func dulcetTrackContextMenu(
        track: DulcetTrack,
        onPlay: (() -> Void)? = nil,
        queueAddition: DulcetQueueAddition? = nil,
        offersAlbum: Bool = true,
        publishedRating: Int? = nil,
        onDownload: (() -> Void)? = nil,
        liftsCard: Bool = false,
        onNavigate: @escaping () -> Void = {}
    ) -> some View {
        modifier(DulcetTrackContextMenu(
            track: track,
            onPlay: onPlay,
            queueAddition: queueAddition,
            offersAlbum: offersAlbum,
            publishedRating: publishedRating,
            onDownload: onDownload,
            liftsCard: liftsCard,
            onNavigate: onNavigate
        ))
    }

    /// Play, Shuffle, Play Next, Add to Queue and Go to Artist for one album, each only when it
    /// can act: an album whose track list has not been read yet has nothing to play.
    func dulcetAlbumContextMenu(album: DulcetAlbum, isEnabled: Bool = true) -> some View {
        modifier(DulcetAlbumContextMenu(album: album, isEnabled: isEnabled))
    }
}

private struct DulcetTrackContextMenu: ViewModifier {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack
    let onPlay: (() -> Void)?
    let queueAddition: DulcetQueueAddition?
    let offersAlbum: Bool
    let publishedRating: Int?
    let onDownload: (() -> Void)?
    /// A song that stands outside a list and is no drag source lifts as a card of its own. Lifted bare, its words
    /// lay over the page's; a list gives its rows a card, and a drag source can't have one of its own (TRAPS 48).
    let liftsCard: Bool
    let onNavigate: () -> Void

    func body(content: Content) -> some View {
        menu(on: content)
#if !os(tvOS)
            .dulcetSongShareHost()
#endif
    }

    @ViewBuilder private func menu(on content: Content) -> some View {
#if os(iOS)
        if liftsCard {
            content.contextMenu { items } preview: { DulcetSongMenuCard(store: store, track: track) }
        } else {
            content.contextMenu { items }
        }
#else
        content.contextMenu { items }
#endif
    }

    private var items: some View {
        DulcetTrackMenuItems(track: track, onPlay: onPlay, queueAddition: queueAddition,
            offersAlbum: offersAlbum, publishedRating: publishedRating,
            onDownload: onDownload, onNavigate: onNavigate)
    }
}

/// The same download labels for the full track menu and the offline row's smaller menu.
struct DulcetTrackDownloadMenuItem: View {
    let state: DulcetDownloadState
    let onDownload: (() -> Void)?
    var downloadIdentifier: String = "dulcet.track.download"
    /// The one word under an icon.
    var short = false

    var body: some View {
        if let onDownload {
            switch state {
            case .notDownloaded, .cached, .waitingForSpace:
                Button(DulcetStrings.download, systemImage: "arrow.down.circle", action: onDownload)
                    .accessibilityIdentifier(downloadIdentifier)
            case .waitingForWiFi:
                Button(DulcetStrings.downloadNow, systemImage: "arrow.down.circle", action: onDownload)
                    .accessibilityIdentifier(downloadIdentifier)
            case .interrupted, .failed:
                Button(DulcetStrings.retryDownload, systemImage: "arrow.clockwise", action: onDownload)
                    .accessibilityIdentifier(downloadIdentifier)
            case .missingFile:
                Button(DulcetStrings.downloadAgain, systemImage: "arrow.down.circle", action: onDownload)
                    .accessibilityIdentifier(downloadIdentifier)
            case .downloaded, .stale:
                Button(short ? DulcetStrings.remove : DulcetStrings.removeDownload, systemImage: "minus.circle", role: .destructive, action: onDownload)
                    .accessibilityLabel(DulcetStrings.removeDownload)
                    .accessibilityIdentifier(downloadIdentifier)
            case .queued, .downloading:
                EmptyView()
            }
        }
    }
}

/// One action vocabulary for the row's More button and its context menu.
struct DulcetTrackMenuItems: View {
#if os(macOS)
    @Environment(\.dulcetShowsLibrary) private var showsLibrary
#endif
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack
    let onPlay: (() -> Void)?
    let queueAddition: DulcetQueueAddition?
    let offersAlbum: Bool
    let publishedRating: Int?
    let onDownload: (() -> Void)?
    let onNavigate: () -> Void
    var unavailableOffline = false
    var nowPlaying = false

    private var downloadIdentifier: String {
        nowPlaying ? "dulcet.now-playing.download" : "dulcet.track.download"
    }

    var body: some View {
        Group { items }.dulcetMenuGlyphs()
    }

    @ViewBuilder
    private var items: some View {
        if track.streamed != nil {
            // Not the library's: there is nothing to keep, mark, file or go to.
            if !nowPlaying {
                if let onPlay { Button(DulcetStrings.play, systemImage: "play", action: onPlay) }
                DulcetQueueInsertionMenuItems(addition: queueAddition ?? .track(track, in: store), unavailableOffline: unavailableOffline)
            }
        } else {
            libraryItems
        }
    }

    @ViewBuilder
    private var libraryItems: some View {
#if os(iOS)
        if dynamicTypeSize.isAccessibilitySize {
            // Four lines fill the screen at these sizes: the rest waits one step further.
            playButton
            places
            DulcetAddTrackToPlaylistMenuItem(track: track)
            Menu { largeTextMoreItems } label: { Label(DulcetStrings.more, systemImage: "ellipsis.circle") }
        } else {
            fullMenuItems
        }
#else
        fullMenuItems
#endif
    }

    @ViewBuilder private var playButton: some View {
        if !nowPlaying, let onPlay, track.availability == .playable {
            Button(DulcetStrings.play, systemImage: "play", action: onPlay)
        }
    }

    @ViewBuilder private var queueItems: some View {
        if !nowPlaying {
            DulcetQueueInsertionMenuItems(addition: queueAddition ?? .track(track, in: store), unavailableOffline: unavailableOffline)
        }
    }

    private var places: some View {
        DulcetSongPlacesMenuItems(track: track, offersAlbum: offersAlbum, onNavigate: onNavigate)
    }

    private var libraryItem: some View {
        DulcetMyLibraryButton(
            target: DulcetFavouriteTarget(kind: .track, id: track.id),
            albumRawID: store.libraryAlbumID(for: track)?.rawID,
            menu: true
        )
    }

    private func downloadItem(short: Bool = false) -> some View {
        DulcetTrackDownloadMenuItem(state: track.downloadState, onDownload: onDownload, downloadIdentifier: downloadIdentifier, short: short)
    }

    private func favouriteItem(short: Bool = false) -> some View {
        DulcetFavouriteMenuItem(target: .init(kind: .track, id: track.id), published: track.isFavorite, short: short)
    }

    @ViewBuilder private var ratingItem: some View {
        if nowPlaying {
            DulcetPlayerRatingMenu(track: track)
        } else {
            DulcetRatingMenu(target: DulcetFavouriteTarget(kind: .track, id: track.id), published: publishedRating)
        }
    }

    @ViewBuilder private var listenTogetherItem: some View {
#if !os(tvOS)
        if nowPlaying { DulcetListenTogetherMenuItem(track: track) }
#endif
    }

#if os(iOS)
    @ViewBuilder private var largeTextMoreItems: some View {
        queueItems
        DulcetCreateStationMenuItem(song: track)
        Section {
            libraryItem
            downloadItem()
            DulcetShareMenuItem(link: DulcetSongLink(track), artwork: track.artwork)
            listenTogetherItem
        }
        Section {
            favouriteItem()
            ratingItem
        }
    }

    /// As in Music: three icons in one row, no Play, since a tap plays, and the page's name under each link. A
    /// longer menu runs past an iPhone's screen, and nothing says that it scrolls.
    @ViewBuilder private var fullMenuItems: some View {
        ControlGroup {
            downloadItem(short: true)
            favouriteItem(short: true)
            DulcetShareMenuItem(link: DulcetSongLink(track), artwork: track.artwork, short: true)
        }
        Section { queueItems }
        Section { places }
        Section {
            DulcetAddTrackToPlaylistMenuItem(track: track)
            libraryItem
            listenTogetherItem
        }
        Section {
            DulcetCreateStationMenuItem(song: track)
            ratingItem
        }
#if os(macOS)
        Section {
            Button(DulcetStrings.getInfo, systemImage: "info.circle") {
                guard store.isSessionItem(track.id) else { return }
                showsLibrary()
                store.songInfo.shown = track
            }
                .keyboardShortcut("i", modifiers: .command)
        }
#endif
    }
#else
    @ViewBuilder private var fullMenuItems: some View {
        Section {
            playButton
            queueItems
        }
        Section { places }
        Section {
            DulcetAddTrackToPlaylistMenuItem(track: track)
            libraryItem
            downloadItem()
#if os(macOS)
            DulcetShareMenuItem(link: DulcetSongLink(track), artwork: track.artwork)
#endif
            listenTogetherItem
        }
        Section {
            favouriteItem()
            ratingItem
            DulcetCreateStationMenuItem(song: track)
        }
    }
#endif
}

private struct DulcetAlbumContextMenu: ViewModifier {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let album: DulcetAlbum
    let isEnabled: Bool

    func body(content: Content) -> some View {
#if os(tvOS)
        if isEnabled {
            content.contextMenu { menuItems }
        } else {
            content
        }
#else
        if isEnabled {
            // The system preview: the tile is also a drag source onto the queue, which a custom
            // preview stops from lifting out of the open menu (as for a track's menu). The
            // shape gives the lifted tile its artwork's corner rather than the system default.
            content
#if os(iOS)
                .contentShape(.contextMenuPreview, RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous))
#endif
                .contextMenu { menuItems }
                .dulcetSongShareHost()
        } else {
            content
        }
#endif
    }

    private var menuItems: some View {
        Group { groupedMenuItems }.dulcetMenuGlyphs()
    }

    @ViewBuilder
    private var groupedMenuItems: some View {
#if os(iOS)
        if dynamicTypeSize.isAccessibilitySize, !album.tracks.isEmpty {
            Section { Menu { playbackMenuItems } label: { Label(DulcetStrings.play, systemImage: "play") } }
        } else {
            playbackMenuItems
        }
#else
        playbackMenuItems
#endif
        Section {
#if !os(tvOS)
            DulcetShareMenuItem(album: album)
#endif
            DulcetGoToArtistMenuItems(
                credits: album.credits.filter { $0.role == .albumArtist }
            )
        }
    }

    @ViewBuilder
    private var playbackMenuItems: some View {
        if !album.tracks.isEmpty {
            Section {
                Button(DulcetStrings.play, systemImage: "play") {
                    store.playAlbum(album.id, shuffle: false)
                }
                Button(DulcetStrings.shuffle, systemImage: "shuffle") {
                    store.playAlbum(album.id, shuffle: true)
                }
            }
            Section { DulcetQueueInsertionMenuItems(addition: .album(album)) }
        }
    }
}

#if os(iOS)
/// What a long press lifts: the item's artwork at a size worth recognising, with its name,
/// rather than the row or tile it came from. The preview is drawn outside the view it belongs
/// to, so it is handed the store its artwork loads through.
struct DulcetContextMenuPreview: View {
    let store: DulcetPresentationStore
    let artwork: DulcetArtwork
    let title: String
    let subtitle: String
    /// An artist lifts as a circle with its name centred under it, the shape the app keeps for
    /// artists; a cover lifts as a rounded square.
    var role: DulcetArtworkView.Role = .cover

    var body: some View {
        VStack(alignment: role == .artist ? .center : .leading, spacing: DulcetSpacing.xs) {
            if role == .artist {
                DulcetArtworkView(artwork: artwork, size: DulcetMetrics.contextMenuArtistPreviewSize, role: .artist)
                    .clipShape(Circle())
            } else {
                DulcetArtworkView(artwork: artwork, size: DulcetMetrics.contextMenuCoverPreviewSize)
            }
            Text(title)
                .font(.headline)
                .dulcetForeground(.primaryTextOnWindow)
                .multilineTextAlignment(role == .artist ? .center : .leading)
                .lineLimit(2)
            if !subtitle.isEmpty {
                Text(subtitle)
                    .font(.subheadline)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .multilineTextAlignment(role == .artist ? .center : .leading)
                    .lineLimit(2)
            }
        }
        .padding(DulcetSpacing.md)
        .frame(width: DulcetMetrics.contextMenuCoverPreviewSize + DulcetSpacing.md * 2,
               alignment: role == .artist ? .center : .leading)
        .background(Color.dulcetWindow)
        .environment(store)
    }
}
#endif

#if os(iOS)
/// What a held song lifts where no list stands behind it, as in Music: its cover, larger than in the row, beside its
/// title, artist and album. Drawn outside the page, so it is handed the store its cover loads through.
struct DulcetSongMenuCard: View {
    let store: DulcetPresentationStore
    let track: DulcetTrack

    var body: some View {
        HStack(spacing: DulcetSpacing.sm) {
            DulcetArtworkView(artwork: track.artwork, size: DulcetMetrics.contextMenuSongCoverSize)
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                Text(verbatim: track.title)
                    .font(.headline)
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(2)
                if !track.artistNames.isEmpty { line(DulcetStrings.artistNames(track.artistNames)) }
                if let album = track.albumTitle { line(album) }
            }
            Spacer(minLength: 0)
        }
        .padding(DulcetSpacing.sm)
        .frame(width: DulcetMetrics.contextMenuSongCardWidth, alignment: .leading)
        .background(Color.dulcetWindow)
        .environment(store)
    }

    private func line(_ text: String) -> some View {
        Text(verbatim: text)
            .font(.subheadline)
            .dulcetForeground(.secondaryTextOnWindow)
            .lineLimit(1)
    }
}
#endif

/// Play Next and Add to Queue, offered only while the playback controller can edit the queue.
/// Both start playback when nothing is queued, as the edit intents define.
struct DulcetQueueInsertionMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    let addition: DulcetQueueAddition
    var haptic: DulcetHaptic? = nil
    var tintsForSwipe = false
    var unavailableOffline = false

    @MainActor
    static func isOffered(
        addition: DulcetQueueAddition,
        in store: DulcetPresentationStore,
        unavailableOffline: Bool = false
    ) -> Bool {
        store.queueEditingEnabled
            && !unavailableOffline
            && addition.tracks.contains { $0.availability == .playable }
    }

    @MainActor
    static func playNext(
        _ addition: DulcetQueueAddition,
        in store: DulcetPresentationStore,
        unavailableOffline: Bool = false,
        haptic: DulcetHaptic? = nil
    ) {
        guard isOffered(addition: addition, in: store, unavailableOffline: unavailableOffline) else { return }
        haptic?.play()
        store.editQueue(.playNext(addition))
    }

    @MainActor
    static func addToQueue(
        _ addition: DulcetQueueAddition,
        in store: DulcetPresentationStore,
        unavailableOffline: Bool = false,
        haptic: DulcetHaptic? = nil
    ) {
        guard isOffered(addition: addition, in: store, unavailableOffline: unavailableOffline) else { return }
        haptic?.play()
        store.editQueue(.playLater(addition))
    }

    var body: some View {
        if Self.isOffered(addition: addition, in: store, unavailableOffline: unavailableOffline) {
            if tintsForSwipe {
                playNextButton.tint(.indigo)
                addToQueueButton.tint(.orange)
            } else {
                playNextButton
                addToQueueButton
            }
        }
    }

    private var playNextButton: some View {
        Button(DulcetStrings.playNext, systemImage: "text.line.first.and.arrowtriangle.forward") {
            Self.playNext(addition, in: store, unavailableOffline: unavailableOffline, haptic: haptic)
        }
    }

    private var addToQueueButton: some View {
        Button(DulcetStrings.addToQueue, systemImage: "text.line.last.and.arrowtriangle.forward") {
            Self.addToQueue(addition, in: store, unavailableOffline: unavailableOffline, haptic: haptic)
        }
    }
}

extension DulcetQueueAddition {
    /// One track, attributed to its album when the library can identify it.
    @MainActor
    static func track(_ track: DulcetTrack, in store: DulcetPresentationStore) -> Self {
        let albumID = store.libraryAlbumID(for: track)
        return DulcetQueueAddition(
            tracks: [track],
            sourceKind: albumID == nil ? .library : .album,
            sourceID: albumID,
            sourceDisplayName: track.albumTitle ?? DulcetStrings.library
        )
    }

    /// A track found by search, attributed to the search rather than to an album.
    static func searchResult(_ track: DulcetTrack) -> Self {
        DulcetQueueAddition(
            tracks: [track],
            sourceKind: .search,
            sourceID: nil,
            sourceDisplayName: DulcetStrings.search
        )
    }

    static func album(_ album: DulcetAlbum) -> Self {
        DulcetQueueAddition(
            tracks: album.tracks,
            sourceKind: .album,
            sourceID: album.id,
            sourceDisplayName: album.title
        )
    }
}

/// Go to Album and Go to Artist for one song, in every menu a song has.
struct DulcetSongPlacesMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
#if os(iOS)
    @Environment(\.dulcetPlayerTransition) private var playerTransition
#endif
    let track: DulcetTrack
    var offersAlbum = true
    var onNavigate: () -> Void = {}

    var body: some View {
        if offersAlbum, let albumID = store.libraryAlbumID(for: track) {
            Button {
                leave()
                store.showAlbum(albumID)
            } label: {
                DulcetPlaceLabel(title: DulcetStrings.goToAlbum, name: track.albumTitle, symbol: "square.stack")
            }
        }
        DulcetGoToArtistMenuItems(credits: track.credits.filter { $0.role == .artist }, namesArtist: true, onNavigate: leave)
    }

    /// The page opens under the player, so a menu in Up Next closes it too.
    private func leave() {
        onNavigate()
#if os(iOS)
        if playerTransition?.isPresented == true { playerTransition?.close() }
#endif
    }
}

/// "Go to Album" over the album's name, as Music's menu has it. At the accessibility sizes the lines are few and big.
struct DulcetPlaceLabel: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let title: String
    let name: String?
    let symbol: String

    var body: some View {
        Text(title)
        if let name, !name.isEmpty, !dynamicTypeSize.isAccessibilitySize { Text(name) }
        Image(systemName: symbol)
    }
}

private struct DulcetGoToArtistMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    let credits: [DulcetCredit]
    var namesArtist = false
    var onNavigate: () -> Void = {}

    var body: some View {
        let targets = credits.compactMap { credit in
            store.libraryArtistID(for: credit).map { (name: credit.name, id: $0) }
        }
        if targets.count == 1, let target = targets.first {
            Button {
                onNavigate()
                store.showArtist(target.id)
            } label: {
                DulcetPlaceLabel(title: DulcetStrings.goToArtist, name: namesArtist ? target.name : nil, symbol: "music.mic")
            }
        } else if targets.count > 1 {
            Menu(DulcetStrings.goToArtist, systemImage: "music.mic") {
                ForEach(targets, id: \.id) { target in
                    Button(target.name) {
                        onNavigate()
                        store.showArtist(target.id)
                    }
                }
            }
        }
    }
}

struct DulcetArtistDetailView: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let artist: DulcetArtist
    let albums: [DulcetAlbum]
    var onSelectAlbum: (DulcetAlbum) -> Void = { _ in }

    @State private var titleAboveViewport = false

    var body: some View {
        GeometryReader { geometry in
            let insets = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
            let grid = DulcetResponsiveGridLayout.covers(
                availableWidth: geometry.size.width - insets * 2,
                compact: geometry.size.width < 600,
                accessibility: dynamicTypeSize.isAccessibilitySize
            )
            ScrollView {
                VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                    // The detail header's title and metadata line, as an album's: no eyebrow.
                    VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                        Text(artist.name)
                            .dulcetDetailTitleMarker()
                            .font(.largeTitle.weight(.bold))
                            .lineLimit(nil)
                            .accessibilityAddTraits(.isHeader)
                        Text(DulcetStrings.albumCount(albums.count))
                            .font(.subheadline)
                            .dulcetForeground(.secondaryTextOnWindow)
                    }

                    if !albums.isEmpty {
                        Text(DulcetStrings.albums)
                            .font(.title2.weight(.semibold))
                            .accessibilityAddTraits(.isHeader)
                        LazyVGrid(
                            columns: grid.gridItems,
                            alignment: .leading,
                            spacing: DulcetSpacing.md
                        ) {
                            ForEach(albums) { album in
                                DulcetAlbumShelfItem(
                                    album: album,
                                    tileWidth: grid.tileWidth
                                ) {
                                    onSelectAlbum(album)
                                }
                            }
                        }
                    }
                }
                .padding(.horizontal, insets)
                .padding(.vertical, DulcetSpacing.lg)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .coordinateSpace(name: "dulcet.detail.scroll")
            .onPreferenceChange(DulcetDetailTitleBottom.self) { titleAboveViewport = $0 < 0 }
        }
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
        .dulcetDetailNavigationTitle(artist.name, visible: titleAboveViewport)
#if os(iOS)
        .toolbarTitleDisplayMode(.inline)
#endif
    }
}

extension DulcetAlbum {
    func belongs(to artist: DulcetArtist) -> Bool {
        let credits = credits + tracks.flatMap(\.credits)
        return credits.contains { credit in
            credit.id == artist.id || (credit.id == nil && credit.name == artist.name)
        }
    }
}

struct DulcetOfflineLibraryView: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let snapshot: DulcetSnapshot
    var onActivateTrack: (DulcetTrack) -> Void = { _ in }

    var body: some View {
        // This reader consumes the outer proposal before the vertical ScrollView,
        // so only the stable container width participates in the column decision.
        GeometryReader { geometry in
            ScrollView {
                VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                    offlineBanner

                    HStack(alignment: .firstTextBaseline) {
                        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                            Text(DulcetStrings.library)
                                .font(.largeTitle.weight(.bold))
                            if case let .offline(lastSynced) = snapshot.connectivity {
                                Text(DulcetStrings.lastSynced(lastSynced))
                                    .font(.subheadline)
                                    .dulcetForeground(.secondaryTextOnWindow)
                                    .lineLimit(nil)
                            }
                        }
                        Spacer()
                        DulcetProminentAction(
                            DulcetStrings.tryAgain,
                            systemImage: "arrow.clockwise",
                            isDefaultAction: true
                        ) {}
                        .accessibilityLabel(DulcetStrings.tryAgain)
                    }

                    if dynamicTypeSize.isAccessibilitySize {
                        let grid = DulcetResponsiveGridLayout.albums(
                            availableWidth: geometry.size.width - DulcetSpacing.lg * 2,
                            compact: geometry.size.width < 600, accessibility: true,
                            spacing: DulcetSpacing.md
                        )
                        LazyVGrid(columns: grid.gridItems, alignment: .leading, spacing: DulcetSpacing.md) {
                            ForEach(snapshot.albums.prefix(6)) { album in
                                DulcetAlbumShelfItem(album: album, offline: true, tileWidth: grid.tileWidth)
                            }
                        }
                    } else {
                        ScrollView(.horizontal) {
                            HStack(alignment: .top, spacing: DulcetSpacing.md) {
                                ForEach(snapshot.albums.prefix(6)) { album in
                                    DulcetAlbumShelfItem(album: album, offline: true)
                                }
                            }
                            .padding(.bottom, DulcetSpacing.xs)
                        }
                        .scrollIndicators(.hidden)
                        .scrollClipDisabled()
                    }

                    VStack(spacing: 0) {
                        let tracks = Array(snapshot.albums.prefix(3).flatMap(\.tracks).prefix(5))
                        ForEach(Array(tracks.enumerated()), id: \.element.id) { index, track in
                            DulcetTrackRow(
                                track: track,
                                showAlbum: true,
                                index: index + 1,
                                offline: true,
                                surface: .control,
                                onActivate: track.downloadState.isLocallyPlayable
                                    ? { onActivateTrack(track) }
                                    : nil
                            )
                            if track.id != tracks.last?.id {
                                DulcetTrackListSeparator(songRowShowingIndex: true, artwork: true)
                            }
                        }
                    }
                    .background(
                        Color.dulcetControl.opacity(0.52),
                        in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                    )
                }
                .padding(DulcetSpacing.lg)
            }
        }
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
    }

    private var offlineBanner: some View {
        HStack(alignment: .top, spacing: DulcetSpacing.md) {
            Image(systemName: "wifi.slash")
                .font(.title2.weight(.semibold))
                .dulcetForeground(.offlineIconOnTint)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                Text(DulcetStrings.offlineTitle)
                    .font(.headline)
                    .dulcetForeground(.primaryTextOnOfflineTint)
                Text(DulcetStrings.offlineBody)
                    .font(.body)
                    .dulcetForeground(.secondaryTextOnOfflineTint)
                    .lineLimit(nil)
            }
            Spacer(minLength: 0)
        }
        .padding(DulcetSpacing.md)
        .background(Color.dulcetOffline.opacity(0.10), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .stroke(Color.dulcetOffline.opacity(0.35), lineWidth: 1)
        }
        .accessibilityElement(children: .combine)
    }
}
extension View {
    /// A menu's glyphs in the label colour, as system menus draw them. The window's accent tint
    /// otherwise reaches every icon of a context or More menu on iOS while its text stays white.
    func dulcetMenuGlyphs() -> some View {
#if os(iOS)
        tint(.primary)
#else
        self
#endif
    }
}
#endif
