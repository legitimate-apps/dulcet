#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

struct DulcetReaderCollectionRoot: View {
    @Environment(DulcetPresentationStore.self) private var store
    let destination: DulcetSidebarDestination
    var body: some View {
        if destination == .library {
            if store.myLibraryAvailable {
#if os(iOS)
                DulcetTouchLibraryRoot()
#else
                DulcetMyLibraryView()
#endif
            }
            else { DulcetPersonalLibraryRoot() }
        } else {
#if os(tvOS)
            DulcetReaderLibraryRoot()
                .dulcetNavigationTitle(destination.windowTitle, keepsTVNavigationBar: true)
#else
            DulcetStorefrontView()
#endif
        }
    }
}

struct DulcetMyLibraryButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    let target: DulcetFavouriteTarget
    var albumRawID: String? = nil
    var menu = false
    /// One-tap controls beside or on an item; nil is the plain toolbar or menu control.
    enum Style {
        /// A bare symbol beside a tile's caption.
        case glyph
        /// A disc in the corner of an album's cover.
        case cover
        /// A grey disc at the end of a song's row.
        case row
        /// A small symbol in a Mac's song rows, no taller than they are.
        case inline
        /// The bare symbol of a Mac page's toolbar.
        case toolbar
        /// A named button as wide as its place, on a sent song's sheet.
        case wide
    }
    var style: Style? = nil
    /// Draws nothing for what is already in My Library. What is added here keeps its check while on screen.
    var offersOnlyAdding = false
    /// Every song of an album, where the page has them all: an album whose songs were added one by one is in as well.
    var songs: [DulcetFavouriteTarget] = []
    var itemTitle: String? = nil
    /// What the last tap asked for, drawn until the Library publishes it: the change is recorded at
    /// once, but the whole Library is read again before it says so.
    @State private var answered: Bool?
    @State private var addedHere = false
    private static let answerHolds: Duration = .seconds(5)

    static func title(membership: DulcetMyLibraryMembership, trackHasOnlyAlbumMembership: Bool) -> String {
        if membership == .added {
            return trackHasOnlyAlbumMembership ? DulcetStrings.removeAlbumFromLibrary : DulcetStrings.removeFromLibrary
        }
        return DulcetStrings.addToLibrary
    }

    var body: some View {
        if let session = store.librarySession, store.libraryIsPicked {
            // Read the observable publication so a membership change invalidates this control.
            let _ = session.myLibrary
            let membership = session.myLibraryMembership(target, albumRawID: albumRawID)
            let on = membership == .added || (membership == .partial && !songs.isEmpty && songs.allSatisfy {
                session.myLibraryMembership($0, albumRawID: target.id.rawID) == .added
            })
            let inheritedOnly = on && target.kind == .track &&
                session.myLibraryTrackHasOnlyAlbumMembership(target, albumRawID: albumRawID)
            let title = Self.title(membership: on ? .added : membership, trackHasOnlyAlbumMembership: inheritedOnly)
            let identifier = style != nil ? "dulcet.membership.quick" : "dulcet.membership"
            if let style {
                let shown = answered ?? on
                let title = answered.map { $0 ? DulcetStrings.removeFromLibrary : DulcetStrings.addToLibrary } ?? title
                let hidden = offersOnlyAdding && shown && !addedHere
                Button {
                    guard session.setMyLibraryMembership(target, added: !shown, albumRawID: albumRawID) else { return }
                    DulcetHaptic.library.play()
                    addedHere = !shown
                    withAnimation(.snappy) { answered = !shown }
                } label: {
                    DulcetLibraryMark(style: style, isOn: shown)
                }
                .modifier(DulcetMembershipButtonShape(isBare: style != .wide))
                // It keeps its room, so the times above and below it stay in line.
                .opacity(hidden ? 0 : 1)
                .disabled(hidden)
                .accessibilityHidden(hidden)
                .onChange(of: on) { _, published in if published == answered { answered = nil } }
                .task(id: answered) {
                    // A change the Library never takes, such as one the server refused, shows as it is.
                    guard answered != nil, (try? await Task.sleep(for: Self.answerHolds)) != nil else { return }
                    answered = nil
                }
                .accessibilityLabel(itemTitle.map { DulcetStrings.readerRowAccessibility(title, $0) } ?? title)
                .accessibilityIdentifier("\(identifier).\(target.kind.rawValue).\(target.id.rawID)")
            } else {
                Button { session.toggleMyLibrary(target, albumRawID: albumRawID) } label: {
                    if menu { Label(title, systemImage: on ? "minus.circle" : "plus.circle") }
                    else { Image(systemName: on ? "checkmark.circle.fill" : "plus.circle") }
                }
                .accessibilityLabel(title)
                .accessibilityIdentifier("\(identifier).\(target.kind.rawValue).\(target.id.rawID)")
            }
            if menu && membership == .partial {
                Button(DulcetStrings.removeFromLibrary, systemImage: "minus.circle") {
                    session.setMyLibraryMembership(target, added: false)
                }
            }
        }
    }
}

/// + where something can be added to My Library, and a check once it is there.
struct DulcetLibraryMark: View {
    let style: DulcetMyLibraryButton.Style
    let isOn: Bool

    var body: some View {
        mark
            // A disc over a cover or at a row's end keeps its size; its name is spoken.
            .dynamicTypeSize(...(style == .glyph || style == .wide ? .accessibility5 : .xLarge))
            .contentTransition(.symbolEffect(.replace))
            .frame(minWidth: targetSize, minHeight: targetSize)
            .contentShape(Rectangle())
    }

    private var targetSize: CGFloat? {
        switch style {
        case .inline: DulcetMetrics.macRowMoreButtonSize
        case .wide: nil
        default: DulcetMetrics.minimumTouchTarget
        }
    }

    @ViewBuilder private var mark: some View {
        switch style {
        case .glyph:
            Image(systemName: isOn ? "checkmark.circle.fill" : "plus.circle").font(.body.weight(.medium))
        case .cover:
            let symbol = Image(systemName: isOn ? "checkmark" : "plus").font(.footnote.weight(.bold))
            if isOn {
                symbol.dulcetForeground(.labelOnAccentFill)
                    .frame(width: DulcetMetrics.coverButtonSize, height: DulcetMetrics.coverButtonSize)
                    .background(Color.dulcetAccent, in: Circle())
            } else {
                symbol.dulcetForeground(.primaryTextOnRegularMaterial)
                    .frame(width: DulcetMetrics.coverButtonSize, height: DulcetMetrics.coverButtonSize)
                    .background(.regularMaterial, in: Circle())
                    // On a white cover the disc would otherwise have no edge.
                    .overlay { Circle().strokeBorder(.primary.opacity(0.12), lineWidth: 0.5) }
            }
        case .row:
            Image(systemName: isOn ? "checkmark" : "plus").font(.footnote.weight(.bold))
                .dulcetForeground(.accentIconOnWindow)
                .frame(width: DulcetMetrics.coverButtonSize, height: DulcetMetrics.coverButtonSize)
                .background(Color.dulcetControl, in: Circle())
        case .inline:
            Image(systemName: isOn ? "checkmark" : "plus").font(.callout.weight(.medium))
                .dulcetForeground(isOn ? .accentIconOnWindow : .secondaryTextOnWindow)
        case .toolbar:
            Image(systemName: isOn ? "checkmark" : "plus")
        case .wide:
#if os(tvOS)
            EmptyView()
#else
            DulcetWideActionLabel(DulcetStrings.library, systemImage: isOn ? "checkmark" : "plus")
#endif
        }
    }
}

/// Keeps somebody else's playlist in My Library, or lets it go; it stays their playlist (spec §29.9).
struct DulcetPlaylistKeepButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    /// Nil in a menu.
    var style: DulcetMyLibraryButton.Style? = nil

    var body: some View {
        if let target = item.keepTarget, let session = store.librarySession, store.isSessionItem(item.id) {
            let isKept = item.standing.inMyLibrary
            let title = isKept ? DulcetStrings.removeFromLibrary : DulcetStrings.addToLibrary
            Group {
                if let style {
                    Button {
                        guard session.setMyLibraryMembership(target, added: !isKept) else { return }
                        DulcetHaptic.library.play()
                    } label: { DulcetLibraryMark(style: style, isOn: isKept) }
                    .buttonStyle(.borderless)
                    .animation(.snappy, value: isKept)
                } else {
                    Button(title, systemImage: isKept ? "minus.circle" : "plus.circle") {
                        session.setMyLibraryMembership(target, added: !isKept)
                    }
                }
            }
            .accessibilityLabel(style == nil ? title : DulcetStrings.readerRowAccessibility(title, item.displayTitle))
            .accessibilityIdentifier("dulcet.playlist.keep.\(item.id.rawID)")
        }
    }
}

/// Bare on a row or a cover; a wide one is drawn like the buttons around it.
private struct DulcetMembershipButtonShape: ViewModifier {
    let isBare: Bool

    func body(content: Content) -> some View {
        if isBare { content.buttonStyle(.borderless) } else { content }
    }
}

extension DulcetMyLibrarySection {
    var title: String {
        switch self {
        case .recent: DulcetStrings.recentlyAdded
        case .artists: DulcetStrings.artists
        case .albums: DulcetStrings.albums
        case .songs: DulcetStrings.myLibrarySongs
        case .playlists: DulcetStrings.readerPlaylists
        }
    }

    /// The leading symbol of the section's row or pill, the same vocabulary Browse uses.
    var symbolName: String {
        switch self {
        case .recent: "clock"
        case .artists: "music.mic"
        case .albums: "square.stack"
        case .songs: "music.note"
        case .playlists: "music.note.list"
        }
    }
}

/// The sync status and failure lines a My Library surface states above its content.
struct DulcetMyLibraryStatusLines: View {
    /// Optional: a host with no store (a render test) draws the failure lines and no indicator.
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    let library: DulcetMyLibrarySnapshot
    let onRetry: () -> Void

    var body: some View {
        if let store, let indicator = store.readerConnectionIndicator(
            serverReadFailed: library.syncState == "offline" || library.error?.isTransportFailure == true) {
            let deviceOnly = store.librarySession?.mode == .deviceOnly
            DulcetConnectionStatus(indicator: indicator,
                identifier: deviceOnly ? "dulcet.reader.deviceOnly" : "dulcet.myLibrary.offline",
                retryIdentifier: deviceOnly ? "dulcet.reader.reconnect" : "dulcet.reader.retry",
                retry: { dulcetReaderRetry(store) }, accountBannerStyle: .page)
        } else if let error = library.error, library.syncState != "offline", !error.isTransportFailure {
            DulcetDestinationStatus(title: DulcetStrings.myLibraryRefreshFailedTitle,
                symbol: "exclamationmark.circle", floats: DulcetAccountBannerStyle.page == .floating, retry: onRetry)
                .accessibilityLabel(DulcetStrings.myLibraryRefreshFailed(DulcetStrings.readerErrorPhrase(error)))
                .modifier(DulcetAccountBannerFrame(style: .page))
        } else if library.syncState == "syncing", library.albums.isEmpty, library.artists.isEmpty, library.songs.isEmpty {
            // What the device has is on the page already, and a read of the same list says nothing: only the
            // first one, with nothing to show yet, does.
            ProgressView().modifier(DulcetAccountBannerFrame(style: .page))
        }
    }
}

/// The empty library's invitation; the Browse action reads and acts as a button. It follows the
/// Library's sections inside their scrolling page. On Library's home it is `compact`: a short
/// leading-aligned block, so that under the seven section rows the whole of it, Browse included,
/// sits above the tab bar and the playing bar instead of behind them.
struct DulcetMyLibraryEmptyState: View {
    @Environment(DulcetPresentationStore.self) private var store
    var compact = false

    var body: some View {
#if !os(tvOS)
        if compact { compactInvitation } else { fullInvitation }
#else
        fullInvitation
#endif
    }

#if !os(tvOS)
    private var compactInvitation: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            Text(DulcetStrings.myLibraryEmptyTitle)
                .font(.headline)
                .fixedSize(horizontal: false, vertical: true)
            Text(DulcetStrings.myLibraryEmptyBody)
                .font(.subheadline)
                .dulcetForeground(.secondaryTextOnWindow)
                .fixedSize(horizontal: false, vertical: true)
            Button(DulcetStrings.findMusic, systemImage: DulcetSidebarDestination.browse.symbolName) { store.navigate(to: .browse) }
                .buttonStyle(.bordered)
                .padding(.top, DulcetSpacing.xs)
                .accessibilityIdentifier("dulcet.myLibrary.browse")
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.vertical, DulcetSpacing.md)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.myLibrary.invitation")
    }
#endif

    @ViewBuilder
    private var fullInvitation: some View {
#if os(tvOS)
        // Apple TV keeps the compact invitation until its page frame moves (tvOS polish): under
        // the seven section rows, the full state message's glyph would push Browse past the
        // bottom safe area before it can take focus.
        VStack(alignment: .center, spacing: DulcetSpacing.sm) {
            Text(DulcetStrings.myLibraryEmptyTitle).font(.title2.weight(.semibold))
            Text(DulcetStrings.myLibraryEmptyBody)
                .font(.callout)
                .dulcetForeground(.secondaryTextOnWindow)
                .multilineTextAlignment(.center)
                .frame(maxWidth: 1200)
            Button(DulcetStrings.browseSection) { store.navigate(to: .browse) }
                .buttonStyle(DulcetTVActionButtonStyle())
                .controlSize(.large)
                .accessibilityIdentifier("dulcet.myLibrary.browse")
        }
        .frame(maxWidth: .infinity)
        .padding(.top, DulcetSpacing.sm)
        // Keep its action inside the TV safe area even before it receives focus.
        .padding(.bottom, 80)
#else
        DulcetStateMessage(
            symbol: "music.note.house",
            title: DulcetStrings.myLibraryEmptyTitle,
            message: DulcetStrings.myLibraryEmptyBody,
            action: DulcetStateAction(
                DulcetStrings.findMusic,
                isDefaultAction: false,
                accessibilityIdentifier: "dulcet.myLibrary.browse"
            ) { store.navigate(to: .browse) }
        )
        .embeddedInScrollingPage()
#endif
    }
}

/// The albums, artists and songs of one My Library section, on the root or a pushed page.
struct DulcetMyLibraryCollection: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let library: DulcetMyLibrarySnapshot
    let section: DulcetMyLibrarySection
    let width: CGFloat
    var onFirstGridWidthChange: ((CGFloat) -> Void)? = nil

    var body: some View {
        switch section {
        // A song added on its own brings its album into the list.
        case .recent: tiles(library.albums, observesWidth: true)
        case .albums: tiles(library.albums)
        case .artists:
#if os(iOS)
            ForEach(library.artists) { artist in
                DulcetReaderListRow(item: artist, showsCounts: false, isSeparated: true)
            }
#else
            tiles(library.artists)
#endif
        case .songs: tracks(library.songs)
        case .playlists: EmptyView()
        }
    }

    @ViewBuilder
    private func tiles(_ items: [DulcetReaderItem], observesWidth: Bool = false) -> some View {
        let grid = DulcetArtworkGrid(items: items, width: width) { item, _, size in
            DulcetReaderTile(item: item, width: size)
        }
#if os(iOS)
        if #available(iOS 27, *), observesWidth, let onFirstGridWidthChange {
            grid.onGeometryChange(for: CGFloat.self) { proxy in
                proxy.size.width
            } action: { width in onFirstGridWidthChange(width) }
        } else { grid }
#else
        grid
#endif
    }

    @ViewBuilder
    private func tracks(_ items: [DulcetReaderItem]) -> some View {
#if os(iOS)
        trackRows(items)
#else
        LazyVStack(alignment: .leading, spacing: 0) {
            trackRows(items)
        }
#endif
    }

    @ViewBuilder
    private func trackRows(_ items: [DulcetReaderItem]) -> some View {
        ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
            DulcetReaderTrackRow(item: item, index: index + 1, showsAlbum: false) { track in
                store.playSong(track, inMyLibrary: items.compactMap(\.playableTrack), sourceName: DulcetLibraryPlace.myLibrary.title)
            }
            .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: true, artwork: true)
        }
    }
}

/// A My Library section pushed on the reader's stack: a compact Library root's rows open these.
struct DulcetMyLibrarySectionPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    /// The page's own large title has left the screen.
    @State private var titleAboveViewport = false
    let section: DulcetMyLibrarySection

    private var title: String { section.title }

    var body: some View {
        if !store.libraryIsPicked {
            DulcetServerSectionPage(section: section)
        } else {
            picked
        }
    }

    /// The Mac has the artists beside the page of the one chosen.
    private var artistsBesideTheirPages: [DulcetReaderItem]? {
#if os(macOS)
        guard section == .artists, let artists = store.librarySession?.myLibrary.artists, !artists.isEmpty else { return nil }
        return artists
#else
        nil
#endif
    }

    /// The Mac's pages of what is in the library; an empty one keeps the page below.
    private var macPage: AnyView? {
#if os(macOS)
        guard let library = store.librarySession?.myLibrary else { return nil }
        switch section {
        case .songs where !library.songs.isEmpty: return AnyView(DulcetMacMyLibrarySongsPage(songs: library.songs, title: title))
        case .albums where !library.albums.isEmpty: return AnyView(DulcetMacMyLibraryAlbumsPage(albums: library.albums))
        case .recent where !library.albums.isEmpty: return AnyView(DulcetMacMyLibraryAlbumsPage(albums: library.albums, added: library.albumsAddedAt, find: DulcetStrings.findInRecentlyAdded))
        default: return nil
        }
#else
        nil
#endif
    }

    /// Nothing to put in order yet.
    private var isEmpty: Bool {
        guard let library = store.librarySession?.myLibrary else { return true }
        return switch section {
        case .albums: library.albums.isEmpty
        case .artists: library.artists.isEmpty
        case .songs: library.songs.isEmpty
        default: false
        }
    }

    private var picked: some View {
        Group {
            if section == .playlists {
                DulcetPlaylistsView()
            } else if let artists = artistsBesideTheirPages {
#if os(macOS)
                DulcetMacArtistColumns(artists: artists, title: title, isMyLibrary: true)
#endif
            } else if let page = macPage {
                page
            } else {
                GeometryReader { geometry in
#if os(iOS)
                    let inset = DulcetSpacing.md
                    List {
                        Group {
                            DulcetLibraryLineRow(title: title)
                            if let library = store.librarySession?.myLibrary {
                                if section == .songs && !library.songs.isEmpty {
                                    let songs = library.songs.compactMap(\.playableTrack).filter { $0.availability == .playable }
                                    DulcetListPlayActions(identifier: "dulcet.myLibrary", isEnabled: !songs.isEmpty) {
                                        if let first = songs.first { store.playSong(first, inMyLibrary: songs, sourceName: DulcetLibraryPlace.myLibrary.title) }
                                    } shuffle: {
                                        store.playReaderTracks(songs, shuffle: true, sourceKind: .library, sourceID: nil,
                                                               sourceName: DulcetLibraryPlace.myLibrary.title)
                                    }
                                    .padding(.bottom, DulcetSpacing.md)
                                }
                                collection(library, width: max(0, geometry.size.width - inset * 2))
                            }
                        }
                        .listRowInsets(EdgeInsets(top: 0, leading: inset, bottom: 0, trailing: inset))
                        .listRowSeparator(.hidden)
                        .listRowBackground(Color.clear)
                    }
                    .listStyle(.plain)
                    .scrollContentBackground(.hidden)
                    .environment(\.defaultMinListRowHeight, 0)
                    .modifier(DulcetListMargins())
                    .modifier(DulcetSystemScrollChrome())
                    .coordinateSpace(name: "dulcet.detail.scroll")
                    .onPreferenceChange(DulcetDetailTitleBottom.self) { bottom in
                        if bottom.isFinite { titleAboveViewport = bottom < 0 }
                    }
                    .dulcetRefreshable(store) { refresh() }
                    .id(store.listOrder("myLibrary.\(section.rawValue)"))
#else
                    ScrollView {
                        VStack(alignment: .leading, spacing: DulcetSpacing.md) {
                            if let library = store.librarySession?.myLibrary {
                                if section == .songs && !library.songs.isEmpty { DulcetMyLibraryShuffle(songs: library.songs) }
                                collection(library, width: geometry.size.width)
                            }
                        }
                        .padding(DulcetSpacing.md)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .modifier(DulcetSystemScrollChrome())
#if !os(tvOS)
                    .dulcetRefreshable(store) { refresh() }
#endif
#endif
                }
            }
        }
        .dulcetPageStatus(keepsRoom: section != .playlists) {
            // Playlists is a reader screen with its own status: two statements of one state
            // stacked over it were the offline page's second "You're offline".
            if section != .playlists, let library = store.librarySession?.myLibrary {
                DulcetMyLibraryStatusLines(library: library, onRetry: refresh)
            }
        }
        .dulcetForeground(.primaryTextOnWindow)
        .modifier(DulcetLargePageTitle(title: title, keepsTVNavigationBar: section == .songs,
                                       scrolledAway: titleAboveViewport, isNamedInside: section == .playlists))
        .accessibilityIdentifier("dulcet.myLibrary.sectionPage.\(section.rawValue)")
        .dulcetPageBarItem(.sort, isShown: section != .recent && section != .playlists && !isEmpty) {
            Menu {
                DulcetLibraryCategoryControls(category: "myLibrary.\(section.rawValue)", offersArtist: section != .artists, menuPresentation: true)
            } label: { Label(DulcetStrings.readerSortBy, systemImage: "arrow.up.arrow.down") }
            .dulcetToolbarMenuTint()
            .accessibilityIdentifier("dulcet.myLibrary.\(section.rawValue).options")
        }
#if os(macOS)
        .dulcetPageBarItem(.action, isShown: section == .songs) {
            DulcetMyLibraryShuffle(songs: store.librarySession?.myLibrary.songs ?? [], inToolbar: true)
        }
        .dulcetMacRefresh(refresh)
#endif
        .onAppear {
            applySort()
#if os(macOS)
            // Elsewhere the Library's own page, passed on the way here, reads it again.
            refresh()
#endif
        }
        .onChange(of: store.librarySession?.readerGeneration) { _, _ in applySort() }
    }

    @ViewBuilder private func collection(_ library: DulcetMyLibrarySnapshot, width: CGFloat) -> some View {
#if os(macOS)
        if section == .albums, library.albums.isEmpty, library.syncState != "syncing" {
            nothingYet(DulcetStrings.myLibraryAlbumHint, buttonTitle: DulcetStrings.browseServerAlbums,
                       identifier: "dulcet.myLibrary.albums.browse") { store.showServerAlbums() }
        } else if section == .artists, library.artists.isEmpty, library.syncState != "syncing" {
            nothingYet(nil, buttonTitle: DulcetStrings.browseServerArtists,
                       identifier: "dulcet.myLibrary.artists.browse") { store.showServerArtists() }
        } else if section == .songs, library.songs.isEmpty, library.syncState != "syncing" {
            nothingYet(DulcetStrings.myLibrarySongHint, buttonTitle: DulcetStrings.findMusic,
                       identifier: "dulcet.myLibrary.songs.empty") { store.navigate(to: .browse) }
        } else {
            rows(library, width: width)
        }
#else
        rows(library, width: width)
#endif
    }

#if os(macOS)
    /// In the middle, as Recently Added has it: at the top left it read as the page's first line.
    private func nothingYet(_ hint: String?, buttonTitle: String, identifier: String, action: @escaping () -> Void) -> some View {
        DulcetStateMessage(
            symbol: section.symbolName,
            title: DulcetStrings.readerEmptyList,
            message: hint,
            action: DulcetStateAction(buttonTitle, isDefaultAction: false, accessibilityIdentifier: identifier, handler: action)
        )
        .embeddedInScrollingPage()
    }
#endif

#if os(iOS)
    @ViewBuilder private func rows(_ library: DulcetMyLibrarySnapshot, width: CGFloat) -> some View {
        if let nothing = nothing(in: library) {
            if library.syncState != "syncing" {
                DulcetStateMessage(
                    symbol: section.symbolName,
                    title: nothing,
                    action: DulcetStateAction(DulcetStrings.openServerLibrary, isDefaultAction: false,
                                              accessibilityIdentifier: "dulcet.myLibrary.\(section.rawValue).browse") {
                        store.pushReaderPage(.serverSection(section))
                    }
                )
                .embeddedInScrollingPage()
            }
        } else {
            DulcetMyLibraryCollection(library: library, section: section, width: width)
        }
    }

    /// What an empty list says, or nil while it has something.
    private func nothing(in library: DulcetMyLibrarySnapshot) -> String? {
        switch section {
        case .artists: library.artists.isEmpty ? DulcetStrings.noArtists : nil
        case .songs: library.songs.isEmpty ? DulcetStrings.noSongs : nil
        case .albums, .recent: library.albums.isEmpty ? DulcetStrings.noAlbums : nil
        case .playlists: nil
        }
    }
#else
    @ViewBuilder private func rows(_ library: DulcetMyLibrarySnapshot, width: CGFloat) -> some View {
#if !os(tvOS)
        if section == .albums {
            DulcetMyLibraryCollection(library: library, section: section, width: width)
            if library.albums.count <= 2 && (library.syncState != "syncing" || !library.albums.isEmpty) {
                browseInvitation(
                    DulcetStrings.myLibraryAlbumHint,
                    buttonTitle: DulcetStrings.browseServerAlbums,
                    identifier: "dulcet.myLibrary.albums.browse"
                ) {
                    store.showServerAlbums()
                }
            }
        } else if section == .artists {
            if library.artists.count > 2 {
                browseShortcut(DulcetStrings.browseServerArtists, identifier: "dulcet.myLibrary.artists.browse") {
                    store.showServerArtists()
                }
                .padding(.bottom, DulcetSpacing.sm)
            }
            DulcetMyLibraryCollection(library: library, section: section, width: width)
            if library.artists.count <= 2 && (library.syncState != "syncing" || !library.artists.isEmpty) {
                browseShortcut(DulcetStrings.browseServerArtists, identifier: "dulcet.myLibrary.artists.browse") {
                    store.showServerArtists()
                }
                .padding(.top, DulcetSpacing.md)
            }
        } else if section == .songs && library.songs.isEmpty && library.syncState != "syncing" {
            browseInvitation(
                DulcetStrings.myLibrarySongHint,
                buttonTitle: DulcetStrings.findMusic,
                identifier: "dulcet.myLibrary.songs.empty"
            ) {
                store.navigate(to: .browse)
            }
        } else if library.albums.isEmpty && library.artists.isEmpty && library.songs.isEmpty {
            if library.syncState != "syncing" { DulcetMyLibraryEmptyState() }
        } else {
            DulcetMyLibraryCollection(library: library, section: section, width: width)
        }
#else
        if section == .songs && library.songs.isEmpty && library.syncState != "syncing" {
            DulcetStateMessage(symbol: "music.note", title: DulcetStrings.readerEmptyList,
                               accessibilityIdentifier: "dulcet.myLibrary.songs.empty")
                .embeddedInScrollingPage()
        } else if library.albums.isEmpty && library.artists.isEmpty && library.songs.isEmpty {
            if library.syncState != "syncing" { DulcetMyLibraryEmptyState() }
        } else {
            DulcetMyLibraryCollection(library: library, section: section, width: width)
        }
#endif
    }
#endif

#if os(macOS)
    private func browseInvitation(
        _ hint: String,
        buttonTitle: String,
        identifier: String,
        action: @escaping () -> Void
    ) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
            Text(hint)
                .font(.subheadline)
                .dulcetForeground(.secondaryTextOnWindow)
            browseShortcut(buttonTitle, identifier: identifier, action: action)
        }
        .padding(.top, DulcetSpacing.md)
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func browseShortcut(_ title: String, identifier: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(title, systemImage: "globe")
                .dulcetForeground(.accentTextOnWindow)
                .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                .contentShape(Rectangle())
        }
        .buttonStyle(.borderless)
        .accessibilityIdentifier(identifier)
    }
#endif

    private func applySort() {
        (store.librarySession?.reader as? any DulcetMyLibraryReading)?.setMyLibrarySort(section == .recent ? .recentlyAdded : .alphabetical)
    }
    private func refresh() { (store.librarySession?.reader as? any DulcetMyLibraryReading)?.refreshMyLibrary() }
}

/// What Library's home shows under its sections. My Library starts empty on purpose: it is what
/// each person adds, never seeded from their playlists, plays or downloads. Until they add
/// something, the home still shows music that is already theirs -- their playlists and what is
/// on this device -- and invites them to Browse only when there is none.
enum DulcetLibraryHomeContent: Equatable {
    /// A read the decision depends on has not answered yet: draw nothing rather than a poster
    /// that a moment later gives way to the person's music.
    case waiting
    case recentlyAdded
    case yourMusic(playlists: Bool, downloads: Bool)
    case invitation

    /// The most tiles one playlists or downloads shelf shows; See All opens the rest.
    static let shelfLimit = 8

    enum Shelf: Equatable {
        case pending
        case empty
        case filled

        init(_ window: DulcetLibraryWindow?) {
            guard let window else { self = .pending; return }
            if !window.items.isEmpty { self = .filled }
            else if window.freshness == .loading || window.itemsState == .loading { self = .pending }
            else { self = .empty }
        }
    }

    static func resolve(library: DulcetMyLibrarySnapshot, playlists: Shelf, downloads: Shelf) -> Self {
        if !(library.albums.isEmpty && library.artists.isEmpty && library.songs.isEmpty) { return .recentlyAdded }
        if playlists == .filled || downloads == .filled {
            return .yourMusic(playlists: playlists == .filled, downloads: downloads == .filled)
        }
        if library.syncState == "syncing" || playlists == .pending || downloads == .pending { return .waiting }
        return .invitation
    }
}

struct DulcetMyLibraryView: View {
    @Environment(DulcetPresentationStore.self) private var store
    private var section: DulcetMyLibrarySection { store.myLibrarySection }
    @Environment(\.displayScale) private var gridDisplayScale
    @State private var recentGridWidth: CGFloat?
    @State private var recentGridGeneration = 0
#if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    /// A phone lists the sections as rows that push their pages; a regular width has the sidebar's.
    private var listsSections: Bool { horizontalSizeClass == .compact }
#endif
#if os(tvOS)
    @Environment(DulcetArrivalFocus.self) private var arrivalFocus: DulcetArrivalFocus?
    @FocusState private var focusedSection: DulcetMyLibrarySection?
#endif
    private var title: String { DulcetStrings.library }

    var body: some View {
        root
            .dulcetForeground(.primaryTextOnWindow)
            .dulcetNavigationTitle(title, keepsTVNavigationBar: true)
            .accessibilityIdentifier("dulcet.myLibrary")
            .dulcetPageStatus {
                if let library = store.librarySession?.myLibrary {
                    DulcetMyLibraryStatusLines(library: library, onRetry: refresh)
                }
            }
            .onAppear {
                applySort()
                refresh()
#if os(tvOS)
                claimArrivalFocus()
#endif
            }
#if os(tvOS)
            .onChange(of: arrivalFocus?.wantsSectionFocus == true) { _, wants in
                if wants { claimArrivalFocus() }
            }
            .onChange(of: focusedSection) { _, current in
                if current != nil { arrivalFocus?.sectionControlFocused() }
            }
#endif
            .onChange(of: section) { _, _ in applySort() }
            .onChange(of: store.librarySession?.readerGeneration) { _, _ in
                applySort()
                refresh()
            }
    }

    private var root: some View { compactHome }

    /// One personal root on every platform; category selection opens an actual page.
    ///
    /// Under the sections it shows the person's own music: Recently Added once they have added
    /// something; before that, the playlists and downloads they already have; the invitation only
    /// when there is none of these. Playlists and downloads are read outside the List: an empty
    /// conditional row inside it never receives the appearance that would start its read.
    private var compactHome: some View {
        DulcetReaderScreen(query: .playlistsIn(.myLibrary)) { playlists in
            DulcetReaderScreen(query: .downloadedAlbums) { downloads in
                homeList(playlists: playlists.window, downloads: store.downloadsEnabled ? downloads.window : nil)
            }
        }
    }

    private func homeList(playlists: DulcetLibraryWindow?, downloads: DulcetLibraryWindow?) -> some View {
        GeometryReader { geometry in
            List {
                Section {
                    ForEach([DulcetMyLibrarySection.playlists, .artists, .albums, .songs]) { choice in
                        DulcetReaderNavigationLink(title: choice.title, symbol: choice.symbolName,
                            route: .myLibrarySection(choice), identifier: "dulcet.myLibrary.section.\(choice.rawValue)")
                    }
                    DulcetPersonalLibraryLinks()
                } header: {
                    Text(DulcetLibraryPlace.myLibrary.title).textCase(nil)
                }
                Section {
                    ForEach([DulcetMyLibrarySection.artists, .albums, .songs]) { choice in
                        DulcetReaderNavigationLink(title: choice.title, symbol: choice.symbolName,
                            route: .serverSection(choice), identifier: "dulcet.serverLibrary.section.\(choice.rawValue)")
                    }
                    DulcetReaderNavigationLink(title: DulcetStrings.readerGenres, symbol: DulcetLibrarySection.genres.symbolName,
                        route: .section(.genres), identifier: "dulcet.serverLibrary.section.genres")
                } header: {
                    Text(DulcetLibraryPlace.server.title).textCase(nil)
                }
                if !(store.librarySession?.libraryDepth.pins.isEmpty ?? true) {
                    DulcetPinnedLibraryItems().dulcetHideListRowSeparator()
                }
                if let library = store.librarySession?.myLibrary {
                    let content = DulcetLibraryHomeContent.resolve(
                        library: library,
                        playlists: DulcetLibraryHomeContent.Shelf(playlists),
                        downloads: store.downloadsEnabled ? DulcetLibraryHomeContent.Shelf(downloads) : .empty
                    )
                    switch content {
                    case .waiting:
                        EmptyView()
                    case .invitation:
                        DulcetMyLibraryEmptyState(compact: true)
                            .dulcetHideListRowSeparator()
                    case .recentlyAdded:
                        Section {
                            DulcetMyLibraryCollection(library: library, section: .recent, width: geometry.size.width,
                                onFirstGridWidthChange: recordRecentGridWidth)
                                .id(recentGridGeneration)
                                .dulcetHideListRowSeparator()
                        } header: {
                            DulcetShelfHeader(title: DulcetStrings.recentlyAdded,
                                identifier: "dulcet.myLibrary.section.recent") {
                                store.pushReaderPage(.myLibrarySection(.recent))
                            }
                            .textCase(nil)
                        }
                    case let .yourMusic(showsPlaylists, showsDownloads):
                        if showsPlaylists, let playlists {
                            homeShelf(DulcetStrings.readerPlaylists, identifier: "dulcet.myLibrary.home.playlists",
                                items: playlists.items, width: geometry.size.width, observesWidth: true) {
                                store.pushReaderPage(.myLibrarySection(.playlists))
                            }
                        }
                        if showsDownloads, let downloads {
                            homeShelf(DulcetStrings.libraryDownloaded, identifier: "dulcet.myLibrary.home.downloaded",
                                items: downloads.items, width: geometry.size.width, observesWidth: !showsPlaylists) {
                                store.pushReaderPage(.downloaded)
                            }
                        }
                    }
                }
            }
            .listStyle(.plain)
            .modifier(DulcetSystemScrollChrome())
#if !os(tvOS)
            .dulcetRefreshable(store) { refresh() }
#endif
        }
    }

    /// One shelf of the person's own playlists or downloads, as artwork tiles under a See All heading.
    private func homeShelf(_ title: String, identifier: String, items: [DulcetReaderItem], width: CGFloat,
                           observesWidth: Bool, seeAll: @escaping () -> Void) -> some View {
        Section {
            let grid = DulcetArtworkGrid(items: Array(items.prefix(DulcetLibraryHomeContent.shelfLimit)), width: width) { item, _, size in
                DulcetReaderTile(item: item, width: size)
            }
            Group {
#if os(iOS)
                if #available(iOS 27, *), observesWidth {
                    grid.onGeometryChange(for: CGFloat.self) { proxy in proxy.size.width } action: { recordRecentGridWidth($0) }
                } else { grid }
#else
                grid
#endif
            }
            .id(recentGridGeneration)
            .dulcetHideListRowSeparator()
        } header: {
            DulcetShelfHeader(title: title, identifier: identifier, onSeeAll: seeAll)
                .textCase(nil)
        }
    }

    private func recordRecentGridWidth(_ width: CGFloat) {
#if os(iOS)
        guard #available(iOS 27, *), width.isFinite else { return }
        // Initial narrow-to-wide proposals can stale the lazy grid's accessibility node.
        // List owns the scroll offset, so observe width rather than its moving viewport origin.
        let pixelWidth = (width * gridDisplayScale).rounded() / gridDisplayScale
        guard recentGridWidth != pixelWidth else { return }
        if recentGridWidth != nil { recentGridGeneration += 1 }
        recentGridWidth = pixelWidth
#endif
    }

    /// The whole Library for one section, chosen by the sidebar or the television's section row.
    @ViewBuilder
    private func sectionContent(_ section: DulcetMyLibrarySection) -> some View {
        if section == .playlists {
            DulcetPlaylistsView()
        } else {
            GeometryReader { geometry in
                ScrollView {
                    VStack(alignment: .leading, spacing: DulcetSpacing.md) {
#if os(macOS)
                        Button(DulcetStrings.myLibraryRefresh, systemImage: "arrow.clockwise") { refresh() }
                            .accessibilityIdentifier("dulcet.myLibrary.refresh")
#endif
                        DulcetLibraryDepthHome(width: geometry.size.width)
                        if section != .recent {
                            DulcetLibraryCategoryControls(category: "myLibrary.\(section.rawValue)", offersArtist: section != .artists)
                        }
                        if let library = store.librarySession?.myLibrary {
                            if (section == .songs || section == .recent) && !library.songs.isEmpty { DulcetMyLibraryShuffle(songs: library.songs) }
                            DulcetMyLibraryStatusLines(library: library, onRetry: refresh)
                            if library.albums.isEmpty && library.artists.isEmpty && library.songs.isEmpty {
                                DulcetMyLibraryEmptyState()
                            } else {
                                DulcetMyLibraryCollection(library: library, section: section, width: geometry.size.width)
                            }
                        }
                    }
                    .padding(DulcetSpacing.md)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
#if !os(tvOS)
                .dulcetRefreshable(store) { refresh() }
#endif
            }
        }
    }

#if os(tvOS)
    /// The sections and Refresh across the top of Library, as the reader's own bar lays them out:
    /// one horizontal, scrollable row of focusable items -- never wrapped pills.
    private var sectionBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: DulcetSpacing.xs) {
                ForEach(DulcetMyLibrarySection.allCases) { choice in
                    Button {
                        store.selectMyLibrarySection(choice)
                    } label: {
                        Label(choice.title, systemImage: choice.symbolName)
                            .font(.callout.weight(section == choice ? .semibold : .regular))
                    }
                    .buttonStyle(.bordered)
                    .focused($focusedSection, equals: choice)
                    .accessibilityIdentifier("dulcet.myLibrary.section.\(choice.rawValue)")
                    .accessibilityAddTraits(section == choice ? .isSelected : [])
                }
                Button {
                    refresh()
                } label: {
                    Label(DulcetStrings.myLibraryRefresh, systemImage: "arrow.clockwise")
                        .font(.callout)
                }
                .buttonStyle(.bordered)
                .accessibilityIdentifier("dulcet.myLibrary.refresh")
            }
            .padding(.horizontal, DulcetSpacing.lg)
            .padding(.vertical, DulcetSpacing.xs)
        }
        .focusSection()
    }

    private func claimArrivalFocus() {
        guard let arrivalFocus, arrivalFocus.pending, store.readerPath.isEmpty else { return }
        focusedSection = section
    }
#endif

    /// The section whose content the root draws: always Recently Added on a phone, where the rows
    /// push their pages; elsewhere the sidebar's or section row's choice.
    private var shownSection: DulcetMyLibrarySection {
#if os(iOS)
        if listsSections { return .recent }
#endif
        return section
    }

    private func applySort() {
        (store.librarySession?.reader as? any DulcetMyLibraryReading)?.setMyLibrarySort(shownSection == .recent ? .recentlyAdded : .alphabetical)
    }
    private func refresh() { (store.librarySession?.reader as? any DulcetMyLibraryReading)?.refreshMyLibrary() }
}
/// One section of everything on the server.
struct DulcetServerSectionPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let section: DulcetMyLibrarySection

    var body: some View {
        switch section {
        case .recent:
#if os(macOS)
            DulcetMacAlbumsPage(type: .newest, title: section.title, category: nil, find: DulcetStrings.findInRecentlyAdded)
#else
            DulcetReaderAlbumGridView(type: .newest, title: section.title)
#endif
        case .artists: DulcetReaderSectionView(section: .artists)
        case .albums: DulcetReaderSectionView(section: .albums)
        case .songs: DulcetLibrarySongsPage(downloaded: false)
        // A server with one list has it here too.
        case .playlists:
            // After a first sign-in the server says only once it has answered that it has a list of its own, and
            // a page keeps the list it started with.
            DulcetPlaylistsView(library: store.hasServerPlaylists ? .server : .myLibrary).id(store.hasServerPlaylists)
        }
    }
}

struct DulcetMyLibraryShuffle: View {
    @Environment(DulcetPresentationStore.self) private var store
    let songs: [DulcetReaderItem]
    var inToolbar = false
    var body: some View {
        if inToolbar { button.labelStyle(.iconOnly) } else { button.buttonStyle(.bordered) }
    }
    private var button: some View {
        Button(DulcetStrings.libraryShufflePersonal, systemImage: "shuffle") {
            store.playReaderTracks(songs.compactMap(\.playableTrack).filter { $0.availability == .playable }, shuffle: true,
                                   sourceKind: .library, sourceID: nil, sourceName: DulcetLibraryPlace.myLibrary.title)
        }
        .disabled(songs.compactMap(\.playableTrack).allSatisfy { $0.availability != .playable })
        .accessibilityIdentifier("dulcet.myLibrary.shuffleAll")
    }
}
/// Personal destinations available without the membership extension.
/// Library on a server that keeps no personal one (Navidrome and other OpenSubsonic servers): all of
/// its music, as a Library that shows everything lists it.
struct DulcetPersonalLibraryRoot: View {
    @Environment(DulcetPresentationStore.self) private var store
    var body: some View {
        // Open the publications outside the List's lazy row lifecycle. An empty conditional
        // section inside a List can otherwise never receive the appearance that starts it.
        DulcetReaderScreen(query: .homeRow(.recentlyAdded)) { newest in
            personalList(newest: newest.window)
        }
    }

    private func personalList(newest: DulcetLibraryWindow?) -> some View {
        GeometryReader { geometry in
            list(newest: newest, width: geometry.size.width)
        }
        .dulcetNavigationTitle(DulcetStrings.library, keepsTVNavigationBar: true)
        .safeAreaInset(edge: .top, spacing: 0) { DulcetReaderAccountBanner() }
    }

    private func list(newest: DulcetLibraryWindow?, width: CGFloat) -> some View {
        List {
            DulcetReaderNavigationLink(title: DulcetStrings.readerPlaylists, symbol: "music.note.list",
                route: .section(.playlists), identifier: "dulcet.reader.section.playlists")
            ForEach([DulcetMyLibrarySection.artists, .albums, .songs]) { choice in
                DulcetReaderNavigationLink(title: choice.title, symbol: choice.symbolName,
                    route: .myLibrarySection(choice), identifier: "dulcet.myLibrary.section.\(choice.rawValue)")
            }
            DulcetPersonalLibraryLinks()
            if !(store.librarySession?.libraryDepth.pins.isEmpty ?? true) {
                DulcetPinnedLibraryItems().dulcetHideListRowSeparator()
            }
            if let newest, newest.hasContent {
                DulcetLibraryShelf(title: DulcetStrings.recentlyAdded, identifier: "dulcet.myLibrary.section.recent",
                    items: newest.items, width: width) { store.pushReaderPage(.myLibrarySection(.recent)) }
            }
        }
        .listStyle(.plain)
        .modifier(DulcetSystemScrollChrome())
#if !os(tvOS)
        .dulcetRefreshable(store) { store.librarySession?.reconnect() }
#endif
    }
}

/// One shelf in Library, as artwork tiles under a See All heading.
struct DulcetLibraryShelf: View {
    let title: String
    let identifier: String
    let items: [DulcetReaderItem]
    let width: CGFloat
    var limit = DulcetLibraryHomeContent.shelfLimit
    /// The covers carry the + that adds an album to My Library.
    var offersAdd = false
    let seeAll: () -> Void
    @Environment(\.displayScale) private var displayScale
    @State private var settledWidth: CGFloat?
    @State private var generation = 0

    var body: some View {
        Section {
#if os(iOS)
            // A row, as the headings above it are: a list's own header would stay at the top with the covers under it.
            header.dulcetHideListRowSeparator()
#endif
            let grid = DulcetArtworkGrid(items: Array(items.prefix(limit)), width: width) { item, _, size in
                DulcetReaderTile(item: item, width: size, showsLibraryButtonOnCover: offersAdd)
            }
            Group {
#if os(iOS)
                if #available(iOS 27, *) {
                    grid.onGeometryChange(for: CGFloat.self) { proxy in proxy.size.width } action: { settle($0) }
                } else { grid }
#else
                grid
#endif
            }
            .id(generation)
            .dulcetHideListRowSeparator()
        } header: {
#if !os(iOS)
            header
#endif
        }
    }

    private var header: some View {
        DulcetShelfHeader(title: title, identifier: identifier, onSeeAll: seeAll).textCase(nil)
    }

    /// On iOS 27 a grid first laid out at another width keeps its old accessibility nodes, so it is
    /// made again once its width has changed.
    private func settle(_ width: CGFloat) {
        guard width.isFinite else { return }
        let pixelWidth = (width * displayScale).rounded() / displayScale
        guard settledWidth != pixelWidth else { return }
        if settledWidth != nil { generation += 1 }
        settledWidth = pixelWidth
    }
}

struct DulcetPersonalLibraryLinks: View {
    @Environment(DulcetPresentationStore.self) private var store
    var body: some View {
        if store.downloadsEnabled {
            DulcetReaderNavigationLink(title: DulcetStrings.libraryDownloaded, symbol: "arrow.down.circle",
                route: .downloaded, identifier: "dulcet.library.downloaded")
        }
        DulcetReaderNavigationLink(title: DulcetStrings.readerFavorites, symbol: "heart",
            route: .section(.favourites), identifier: "dulcet.reader.section.favourites")
#if !os(tvOS)
        if store.librarySession?.discoverPublication?.access.showsWishlistDestination == true {
            DulcetReaderNavigationLink(title: DulcetStrings.wishlist, symbol: "bookmark",
                route: .wishlist, identifier: "wishlist.destination")
        }
#endif
    }
}
#endif
