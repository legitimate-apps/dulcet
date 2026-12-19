#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// Strings are the core's ListenNowShelf identifiers; no ranking or protocol policy lives here.
public enum DulcetListenNowShelf: String, CaseIterable, Sendable, Hashable, Identifiable {
    case recent, recentPlaylists, frequent, newest, rediscover, dailyMix, favourites, artistStation, genreStation, random
    /// Answered only by a server that offers version 2 of its home; empty on every other.
    case newReleases, newSongs, essentials, topSongs, christmas, hiRes, hearTheRest, because1, because2, because3
    public var id: String { rawValue }

    /// Home's shelves, in the order they are drawn: only the listener's own music. New has the rest.
    static var home: [Self] {
#if os(tvOS)
        // Apple TV keeps one page, with the server's new and random music on it.
        [.recent, .recentPlaylists, .frequent, .newest, .rediscover, .dailyMix, .favourites, .artistStation, .genreStation, .random]
#else
        [.recent, .hearTheRest, .because1, .because2, .because3, .dailyMix, .recentPlaylists, .frequent,
         .rediscover, .favourites, .artistStation, .genreStation]
#endif
    }

    var title: String {
        switch self {
        case .recent: DulcetStrings.homeRecent
        case .recentPlaylists: DulcetStrings.homeRecentPlaylists
        case .frequent: DulcetStrings.homeFrequent
#if os(tvOS)
        case .newest: DulcetStrings.homeNewest
#else
        case .newest: DulcetStrings.newJustAdded
#endif
        case .rediscover: DulcetStrings.homeRediscover
        case .dailyMix: DulcetStrings.homeDailyMix
        case .favourites: DulcetStrings.homeFavourites
        case .artistStation: DulcetStrings.homeArtistStation
        case .genreStation: DulcetStrings.homeGenreStation
        case .random: DulcetStrings.homeRandom
        case .newReleases: DulcetStrings.newReleases
        case .newSongs: DulcetStrings.newSongs
        case .essentials: DulcetStrings.newEssentials
        case .topSongs: DulcetStrings.newTopSongs
        case .christmas: DulcetStrings.newChristmas
        case .hiRes: DulcetStrings.newHiRes
        case .hearTheRest: DulcetStrings.homeHearTheRest
        case .because1, .because2, .because3: DulcetStrings.homeBecauseYouPlayAnyone
        }
    }

    /// The line under the heading, where the heading alone leaves a question.
    var subtitle: String? {
        switch self {
        case .hearTheRest: DulcetStrings.homeHearTheRestSubtitle
        case .topSongs: DulcetStrings.newTopSongsSubtitle
        default: nil
        }
    }

    /// An album's line on these shelves: its artist. A library's year is often its edition's, and beside
    /// a record decades older it reads as a mistake; the album's own page has room to say which it is.
    func tileSubtitle(_ item: DulcetReaderItem) -> String? {
#if os(tvOS)
        nil
#else
        item.kind == .album ? item.artistName : nil
#endif
    }

    /// The artist a "Because You Play" shelf is drawn from: the list's first member, not one of its albums.
    func seedArtist(in items: [DulcetReaderItem]) -> DulcetReaderItem? {
        switch self {
        case .because1, .because2, .because3: items.first.flatMap { $0.kind == .artist ? $0 : nil }
        default: nil
        }
    }
}

struct DulcetListenNowView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var recentItems: [DulcetProviderItemID] = []
    @State private var shownShelves: Set<DulcetListenNowShelf> = []
    @State private var serverReadFailed = false
    /// What each shown shelf drew, from which the Top Picks are chosen.
    @State private var shownItems: [DulcetListenNowShelf: [DulcetReaderItem]] = [:]
#if !os(tvOS)
    @State private var outcomes: [DulcetListenNowShelf: DulcetShelfOutcome] = [:]
    /// How many songs of each Hear the Rest album are in the Library, by the album's id.
    @State private var savedSongs: [String: Int] = [:]
#endif
    var body: some View {
#if os(tvOS)
        let picks: [DulcetListenNowPick] = []
#else
        let picks = DulcetListenNowPicks.plan(shownItems, savedSongs: savedSongs)
#endif
        let zoomOwners = zoomOwners(picks)
        let shownAbove = DulcetListenNowPicks.shownAboveHearTheRest(picks, recent: shownItems[.recent] ?? [])
        DulcetReaderPage(title: DulcetSidebarDestination.listenNow.windowTitle, sectionSpacing: 0) { width in
#if !os(tvOS)
            // Apple TV keeps its shelves first: its remote arrives on the first shelf's first tile.
            DulcetListenNowHero(picks: picks, width: width)
            DulcetShelfPageState(outcomes: outcomes, shelves: DulcetListenNowShelf.home) {
                DulcetStateMessage(
                    symbol: "music.note.house",
                    title: DulcetStrings.homeEmptyTitle,
                    message: DulcetStrings.homeEmptyBody,
                    action: DulcetStateAction(DulcetStrings.findMusic, isDefaultAction: false,
                        accessibilityIdentifier: "dulcet.listenNow.findMusic") { store.navigate(to: .browse) }
                )
                .embeddedInScrollingPage()
            }
#endif
            ForEach(DulcetListenNowShelf.home) { shelf in
                DulcetListenNowShelfView(shelf: shelf, width: width, recentItems: recentItems,
                    takesArrivalFocus: shelf == arrivalShelf,
                    zoomedElsewhere: { zoomOwners[$0].map { $0 != shelf } ?? false },
                    savedSongs: savedSongsOnShelf,
                    shownAbove: shelf == .hearTheRest ? shownAbove : [])
            }
#if !os(tvOS)
            DulcetListenNowFeed(shelf: .newReleases)
#endif
        }
        .onPreferenceChange(DulcetRecentlyPlayedItems.self) { recentItems = $0 }
        .onPreferenceChange(DulcetListenNowShelfItems.self) { items in
            if items != shownItems { shownItems = items }
        }
        .onPreferenceChange(DulcetShownListenNowShelves.self) { shownShelves = $0 }
        .onPreferenceChange(DulcetReaderServerFailure.self) { serverReadFailed = $0 }
#if !os(tvOS)
        .onPreferenceChange(DulcetShelfOutcomes.self) { if $0 != outcomes { outcomes = $0 } }
        .onChange(of: shownItems[.hearTheRest], initial: true) { _, _ in countSavedSongs() }
        .onChange(of: store.librarySession?.myLibrary.songs.count) { _, _ in countSavedSongs() }
        .refreshable { store.librarySession?.reconnect() }
#endif
#if os(macOS)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button(DulcetStrings.homeRefresh, systemImage: "arrow.clockwise") { store.librarySession?.reconnect() }
                    .keyboardShortcut("r", modifiers: .command)
                    .accessibilityIdentifier("dulcet.listenNow.refresh")
            }
        }
#endif
        .accessibilityIdentifier("dulcet.listenNow")
        // Content passes under the account's status as it does under the bars, and starts below
        // it at rest: an overlay drew the status over the first shelf's heading.
        .dulcetAccountStatusBar(serverReadFailed: serverReadFailed)
        .environment(\.dulcetAccountMessageShown,
            store.readerConnectionIndicator(serverReadFailed: serverReadFailed) != nil)
    }

    private var savedSongsOnShelf: [String: Int] {
#if os(tvOS)
        [:]
#else
        savedSongs
#endif
    }

#if !os(tvOS)
    private func countSavedSongs() {
        let albums = Set((shownItems[.hearTheRest] ?? []).map(\.id.rawID))
        var counts: [String: Int] = [:]
        if !albums.isEmpty {
            for song in store.librarySession?.myLibrary.songs ?? [] {
                if let album = song.albumID?.rawID, albums.contains(album) { counts[album, default: 0] += 1 }
            }
        }
        if counts != savedSongs { savedSongs = counts }
    }
#endif

    /// Which shelf a page opened from Home zooms out of when several show the same album. Nil is a
    /// Top Pick's card, which comes first; two sources for one page would zoom from the wrong one.
    private func zoomOwners(_ picks: [DulcetListenNowPick]) -> [DulcetReaderRoute: DulcetListenNowShelf?] {
        var owners: [DulcetReaderRoute: DulcetListenNowShelf?] = [:]
        for route in picks.compactMap(\.route) { owners[route] = .some(nil) }
        for shelf in DulcetListenNowShelf.home {
            for route in (shownItems[shelf] ?? []).compactMap(\.route) where owners[route] == nil { owners[route] = shelf }
        }
        return owners
    }

    /// Apple TV has no Refresh control (the section refreshes when it is entered, see
    /// `DulcetTVSectionNavigation`). Arrival focus lands on the first tile of the first shelf on
    /// the page instead.
    private var arrivalShelf: DulcetListenNowShelf? {
        DulcetListenNowShelf.home.first(where: shownShelves.contains)
    }
}

/// What one shelf came to, so a page of shelves that can each be empty knows when it has nothing.
enum DulcetShelfOutcome: Hashable, Sendable {
    case waiting, shown, empty
    case unavailable(DulcetReaderUnavailableReason)
}

struct DulcetShelfOutcomes: PreferenceKey {
    static let defaultValue: [DulcetListenNowShelf: DulcetShelfOutcome] = [:]
    static func reduce(value: inout [DulcetListenNowShelf: DulcetShelfOutcome],
                       nextValue: () -> [DulcetListenNowShelf: DulcetShelfOutcome]) {
        value.merge(nextValue()) { _, next in next }
    }
}

#if !os(tvOS)
/// What a page of shelves shows while none of them has anything: a spinner until every one has
/// answered, then why, or `empty`. Nothing at all once a shelf is up.
struct DulcetShelfPageState<Empty: View>: View {
    let outcomes: [DulcetListenNowShelf: DulcetShelfOutcome]
    let shelves: [DulcetListenNowShelf]
    @ViewBuilder let empty: () -> Empty

    var body: some View {
        let answers = shelves.map { outcomes[$0] ?? .waiting }
        if !answers.contains(.shown) {
            if answers.contains(.waiting) {
                ProgressView().frame(maxWidth: .infinity, minHeight: DulcetListenNowShelfMetrics.waitingHeight)
            } else if let reason = answers.lazy.compactMap({ answer -> DulcetReaderUnavailableReason? in
                if case let .unavailable(reason) = answer { reason } else { nil }
            }).first {
                // The account's own status at the top of the page speaks for a connection failure.
                if !reason.isConnectionFailure { DulcetReaderUnavailableView(reason: reason, subject: .list) }
            } else {
                empty()
            }
        }
    }
}

/// Reads a shelf that another page draws, for the cards at the top of this one.
struct DulcetListenNowFeed: View {
    @Environment(DulcetPresentationStore.self) private var store
    let shelf: DulcetListenNowShelf
    var body: some View {
        DulcetReaderScreen(query: .listenNow(shelf)) { model in
            let offline = store.librarySession?.ownsConnectionMessage == true
            Color.clear.frame(height: 0)
                .accessibilityHidden(true)
                .preference(key: DulcetListenNowShelfItems.self,
                    value: model.window.flatMap { $0.hasContent && !offline ? [shelf: $0.items] : nil } ?? [:])
        }
    }
}
#endif

enum DulcetListenNowShelfMetrics {
    /// The room a page keeps for its spinner before any shelf has answered.
    static let waitingHeight: CGFloat = 320
    /// Five and a half across a television: titles stay readable from the sofa, and the cut tile
    /// says the shelf scrolls.
    static let tvTileWidth: CGFloat = 300

    /// A tile's width on a page `width` wide: two and a bit across a phone, larger at the
    /// accessibility text sizes.
    static func tileWidth(pageWidth width: CGFloat, accessibilityText: Bool) -> CGFloat {
#if os(tvOS)
        tvTileWidth
#else
        accessibilityText ? min(260, width - 48) : min(200, max(140, (width - 48) / 2.2))
#endif
    }
}

/// The items each shelf drew, for the Top Picks over them.
struct DulcetListenNowShelfItems: PreferenceKey {
    static let defaultValue: [DulcetListenNowShelf: [DulcetReaderItem]] = [:]
    static func reduce(value: inout [DulcetListenNowShelf: [DulcetReaderItem]],
                       nextValue: () -> [DulcetListenNowShelf: [DulcetReaderItem]]) {
        value.merge(nextValue()) { _, next in next }
    }
}

/// The shelves that drew content, so the page knows which one is first.
struct DulcetShownListenNowShelves: PreferenceKey {
    static let defaultValue: Set<DulcetListenNowShelf> = []
    static func reduce(value: inout Set<DulcetListenNowShelf>, nextValue: () -> Set<DulcetListenNowShelf>) {
        value.formUnion(nextValue())
    }
}

/// Apple TV: the first tile of the first shelf takes focus from the section bar when the section
/// arrives without the person choosing it there. Elsewhere it changes nothing.
private struct DulcetListenNowArrivalFocus: ViewModifier {
    let active: Bool
#if os(tvOS)
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(DulcetArrivalFocus.self) private var arrivalFocus: DulcetArrivalFocus?
    @Environment(\.dulcetTVArrivalScope) private var arrivalScope
    @Environment(\.resetFocus) private var resetFocus
    @FocusState private var focused: Bool
#endif

    // One structure whether or not this tile is the claimant. Which shelf comes first changes as
    // shelves publish, and an if/else here would replace a tile that holds focus with a new view.
    @ViewBuilder func body(content: Content) -> some View {
#if os(tvOS)
        content
            .focused($focused)
            .modifier(DulcetListenNowDefaultFocus(active: active, scope: arrivalScope))
            .onAppear { if active { claimFocus() } }
            // Shelves publish in any order. Focus the page placed follows the first shelf up; left
            // on a later one, the remote starts three shelves down with the first scrolled away.
            .onChange(of: active) { _, isActive in
                if isActive, arrivalFocus?.focusIsStillTheApps == true, store.readerPath.isEmpty {
                    focused = true
                }
            }
            .onChange(of: arrivalFocus?.wantsSectionFocus == true) { _, wants in
                if wants, active { claimFocus() }
            }
            // A claim made before the native bar has finished its launch restoration is dropped
            // with no callback, which left launch focus on the bar. Ask again while the bar holds
            // focus and arrival is open; any move by the person closes arrival and ends this.
            .task(id: active && arrivalFocus?.wantsSectionFocus == true) {
                guard active, arrivalFocus?.wantsSectionFocus == true else { return }
                for _ in 0..<40 {
                    try? await Task.sleep(for: .milliseconds(500))
                    guard !Task.isCancelled, arrivalFocus?.wantsSectionFocus == true else { return }
                    claimFocus()
                    if let arrivalScope { resetFocus(in: arrivalScope) }
                }
            }
            // A claim made before the native bar has finished its launch restoration is dropped
            // with no callback, which left launch focus on the bar. Ask again while the bar holds
            // focus and arrival is open; any move by the person closes arrival and ends this.
            .task(id: arrivalFocus?.wantsSectionFocus == true) {
                guard arrivalFocus?.wantsSectionFocus == true else { return }
                for _ in 0..<40 {
                    try? await Task.sleep(for: .milliseconds(500))
                    guard !Task.isCancelled, arrivalFocus?.wantsSectionFocus == true else { return }
                    claimFocus()
                    if let arrivalScope { resetFocus(in: arrivalScope) }
                }
            }
            .onChange(of: focused) { _, value in
                if value { arrivalFocus?.sectionControlFocused() }
            }
#else
        content
#endif
    }
#if os(tvOS)
    private func claimFocus() {
        guard let arrivalFocus, arrivalFocus.pending, store.readerPath.isEmpty else { return }
        if focused {
            // A UIKit tab restoration does not necessarily clear SwiftUI's focus binding.
            // Reissue the request on the next view update, only while arrival is still open.
            focused = false
            DispatchQueue.main.async {
                if arrivalFocus.wantsSectionFocus { focused = true }
            }
        } else {
            focused = true
        }
    }
#endif
}

#if os(tvOS)
private struct DulcetListenNowDefaultFocus: ViewModifier {
    let active: Bool
    let scope: Namespace.ID?
    @ViewBuilder func body(content: Content) -> some View {
        if let scope { content.prefersDefaultFocus(active, in: scope) } else { content }
    }
}
#endif

private struct DulcetRecentlyPlayedItems: PreferenceKey {
    static let defaultValue: [DulcetProviderItemID] = []
    static func reduce(value: inout [DulcetProviderItemID], nextValue: () -> [DulcetProviderItemID]) {
        let next = nextValue()
        if !next.isEmpty { value = next }
    }
}

/// One shelf of Home or New, read, cached and hidden the same way on both.
struct DulcetListenNowShelfView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var textSize
    @Environment(\.dulcetListenNowZoom) private var zoom
    @State private var missingMixPictures: Set<DulcetArtworkReference> = []
    let shelf: DulcetListenNowShelf
    let width: CGFloat
    var recentItems: [DulcetProviderItemID] = []
    var takesArrivalFocus = false
    /// Whether a page already zooms out of a Top Pick or an earlier shelf; this tile then leaves it to them.
    var zoomedElsewhere: (DulcetReaderRoute) -> Bool = { _ in false }
    /// How many songs of an album are in the Library, by the album's id, for Hear the Rest.
    var savedSongs: [String: Int] = [:]
    /// Albums this page has drawn higher up: the shelf keeps them, after the rest.
    var shownAbove: Set<DulcetProviderItemID> = []
    var body: some View {
        DulcetReaderScreen(query: .listenNow(shelf)) { model in
            // Keep a concrete view alive before the first publication. An EmptyView does not
            // receive the reader's onAppear, so it can never open the query that would fill it.
            VStack(alignment: .leading, spacing: 0) {
            if let window = model.window {
                // A shelf the server doesn't offer, or has nothing for, takes no space.
                if shows(window) {
                    VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                        DulcetShelfHeader(title: DulcetListenNowPicks.shelfTitle(shelf, items: window.items),
                            subtitle: shelf.subtitle, identifier: "dulcet.listenNow.\(shelf.rawValue).all") {
                            store.pushReaderPage(.listenNowShelf(shelf))
                        }
#if !os(tvOS)
                        if shelf == .newSongs || shelf == .topSongs {
                            DulcetShelfSongGrid(window: window, shelf: shelf, width: width)
                        } else {
                            tiles(window, model: model)
                        }
#else
                        tiles(window, model: model)
#endif
                    }
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("dulcet.listenNow.\(shelf.rawValue)")
                    .dulcetReaderFreshness(window.freshness)
                    .dulcetReleasesFarCovers()
                    // Only a shown shelf is spaced: hidden ones between two shelves once added
                    // a stack gap each, three of them about 50 points of blank page.
                    .padding(.bottom, DulcetSpacing.md)
                }
            }
#if os(tvOS)
            if shelf == .newest, model.window.map(shows) != true { tvNewestState(model.window) }
#endif
            }
            .onChange(of: store.librarySession?.isOnline) { _, _ in missingMixPictures = [] }
            .preference(key: DulcetRecentlyPlayedItems.self,
                value: shelf == .recent ? model.window?.items.map(\.id) ?? [] : [])
            .preference(key: DulcetReaderServerFailure.self, value: model.window?.freshness.isConnectionFailure == true)
            .preference(key: DulcetShelfOutcomes.self, value: [shelf: outcome(model.window)])
            .preference(key: DulcetShownListenNowShelves.self,
                value: model.window.map(shows) == true ? [shelf] : [])
            // The hero can still open a saved shelf whose standalone row is hidden offline.
            .preference(key: DulcetListenNowShelfItems.self,
                value: model.window.flatMap { $0.hasContent ? [shelf: $0.items] : nil } ?? [:])
        }
    }
    private func tiles(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel) -> some View {
        let seeds = shelf.seedArtist(in: window.items) == nil ? 0 : 1
        return ScrollView(.horizontal, showsIndicators: false) {
            LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                ForEach(Array(shelfItems(window.items).enumerated()), id: \.element.id) { index, item in
                    if item.kind == .track, let track = item.playableTrack {
                        Button {
                            store.playReaderTracks(window.playableTracks, startingAt: track,
                                sourceKind: .library, sourceID: nil, sourceName: shelf.title)
                        } label: {
                            VStack(alignment: .leading) {
                                DulcetArtworkView(artwork: item.artwork, size: tileWidth,
                                    onNoPicture: shelf == .dailyMix ? { if !store.isMadeCover($0) { missingMixPictures.insert($0) } } : nil)
                                Text(item.displayTitle).lineLimit(textSize.isAccessibilitySize ? nil : 2)
                                Text(verbatim: item.artistName ?? "").font(.caption)
                            }.frame(width: tileWidth, alignment: .leading)
                        }
                        .dulcetMediaButtonStyle(hover: .lift)
                        .accessibilityLabel(DulcetStrings.homePlay(item.displayTitle))
                        .accessibilityIdentifier("dulcet.listenNow.\(shelf.rawValue).track.\(index)")
                        .modifier(DulcetListenNowArrivalFocus(active: takesArrivalFocus && index == 0))
                    } else {
                        DulcetReaderTile(item: item, width: tileWidth, subtitle: shelf.tileSubtitle(item),
                            showsLibraryButtonOnCover: true, detail: detail(item))
                            .dulcetZoomSource(item.route.flatMap { zoomedElsewhere($0) ? nil : $0 }, in: zoom)
                            .modifier(DulcetListenNowArrivalFocus(active: takesArrivalFocus && index == 0))
                            .dulcetReaderRow(index + seeds, in: model)
                    }
                }
            }
            .padding(.vertical, DulcetSpacing.xs)
        }
        // The shelf runs to the page's edges and scrolls under them, its first
        // tile still on the page's leading inset (Music's shelves do the same).
        .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
#if os(tvOS)
        .focusSection()
#endif
    }
    private func shelfItems(_ items: [DulcetReaderItem]) -> [DulcetReaderItem] {
        if shelf.seedArtist(in: items) != nil { return Array(items.dropFirst()) }
        if !shownAbove.isEmpty {
            return items.filter { !shownAbove.contains($0.id) } + items.filter { shownAbove.contains($0.id) }
        }
        guard shelf == .dailyMix else { return items }
        func hasCandidate(_ item: DulcetReaderItem) -> Bool {
            item.artwork.remoteReference.map { !missingMixPictures.contains($0) } ?? false
        }
        return items.filter(hasCandidate) + items.filter { !hasCandidate($0) }
    }

    private func shows(_ window: DulcetLibraryWindow) -> Bool {
        let offline = store.librarySession?.ownsConnectionMessage == true
#if os(tvOS)
        if offline && shelf == .newest { return false }
#endif
        if offline && [.random, .rediscover].contains(shelf) { return false }
        return !shelfItems(window.items).isEmpty && !(shelf == .frequent && window.items.map(\.id) == recentItems)
    }
#if os(tvOS)
    /// Apple TV's page has no state of its own: its newest shelf stands in for the page.
    @ViewBuilder private func tvNewestState(_ window: DulcetLibraryWindow?) -> some View {
        if case let .unavailable(reason) = window?.freshness {
            if !reason.isConnectionFailure { DulcetReaderUnavailableView(reason: reason, subject: .list) }
        } else if window == nil || window?.freshness == .loading {
            ProgressView().frame(maxWidth: .infinity, minHeight: 100)
        }
    }
#endif

    private func outcome(_ window: DulcetLibraryWindow?) -> DulcetShelfOutcome {
        guard let window else { return .waiting }
        if shows(window) { return .shown }
        switch window.freshness {
        case .loading: return .waiting
        case let .unavailable(reason): return .unavailable(reason)
        case .live, .cached: return .empty
        }
    }

    /// "3 of 10 songs" under the artist, once the Library says how many it has.
    private func detail(_ item: DulcetReaderItem) -> String? {
        guard shelf == .hearTheRest, let total = item.songCount, let saved = savedSongs[item.id.rawID],
              saved < total else { return nil }
        return DulcetStrings.homeSongsSaved(saved, of: total)
    }

    private var tileWidth: CGFloat {
        DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: textSize.isAccessibilitySize)
    }
}
struct DulcetListenNowShelfPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.dulcetListenNowShown) private var shown
    let shelf: DulcetListenNowShelf
    var body: some View {
        DulcetReaderScreen(query: .listenNow(shelf), showsDestinationStatus: true) { model in
            let items = model.window?.items ?? handedOver
            let title = DulcetListenNowPicks.shelfTitle(shelf, items: items)
#if os(tvOS)
            let showsMixHeader = false
#else
            let showsMixHeader = shelf == .dailyMix && items.first?.kind == .track
#endif
            DulcetReaderListPage(title: title, titleInHeader: showsMixHeader, freshness: model.window?.freshness) { width in
#if !os(tvOS)
                if showsMixHeader, let first = items.first {
                    mixHeader(title: title, fallback: first.artwork, items: items, width: width)
                        .padding(.bottom, DulcetSpacing.md)
                }
#endif
#if os(iOS)
                if model.window == nil, !handedOver.isEmpty {
                    // The page opens as it zooms out of its card: the tracks Listen Now already
                    // drew stand in for the few frames its own window takes to open, rather than
                    // a spinner on an empty page.
                    handedOverRows
                } else {
                    DulcetReaderListRows(model: model) { window in
                        shelfRows(window, model: model, width: width)
                    }
                }
#else
                DulcetReaderListBody(model: model) { window in
                    shelfRows(window, model: model, width: width)
                }
#endif
            }
        }
    }

#if !os(tvOS)
    private func mixHeader(title: String, fallback: DulcetArtwork, items: [DulcetReaderItem], width: CGFloat) -> some View {
        let accessibilitySize = dynamicTypeSize.isAccessibilitySize
        let arrangement = DulcetDetailHeaderArrangement.forWidth(width, accessibilitySize: accessibilitySize)
        return DulcetDetailHeader(
            title: title,
            titleIdentifier: "dulcet.dailyMix.title",
            arrangement: arrangement,
            artworkSize: arrangement.artworkSize(width: width, accessibilitySize: accessibilitySize)
        ) { size in
            DulcetCollectionArtwork(covers: DulcetPlaylistPresentation.mosaicCandidates(in: items),
                                    fallback: fallback, size: size)
        } credit: {
            EmptyView()
        } accessory: {
            EmptyView()
        } actions: {
            DulcetTrackCollectionActions(tracks: items.compactMap(\.playableTrack).filter { $0.availability == .playable },
                                         sourceName: shelf.title, identifier: "dulcet.dailyMix")
        }
    }
#endif

    /// What Listen Now showed of this shelf, when it is tracks.
    private var handedOver: [DulcetReaderItem] {
        let items = shown[shelf] ?? []
        return items.first?.kind == .track ? items : []
    }

#if os(iOS)
    private var handedOverRows: some View {
        let items = handedOver
        return ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
            DulcetReaderTrackRow(item: item, index: index + 1) { track in
                store.playReaderTracks(items.compactMap(\.playableTrack), startingAt: track,
                    sourceKind: .library, sourceID: nil, sourceName: shelf.title)
            }
            .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: true, artwork: true)
        }
    }
#endif

    @ViewBuilder
    private func shelfRows(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel, width: CGFloat) -> some View {
        if window.items.first?.kind == .track {
            ForEach(Array(window.items.enumerated()), id: \.element.id) { index, item in
                DulcetReaderTrackRow(item: item, index: index + 1) { track in
                    store.playReaderTracks(window.playableTracks, startingAt: track,
                        sourceKind: .library, sourceID: nil, sourceName: shelf.title)
                }
                .dulcetReaderRow(index, in: model)
                .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: true, artwork: true)
            }
        } else {
            DulcetReaderGrid(model: model, width: width,
                tileSubtitle: shelf.tileSubtitle,
                leadingItemsToSkip: shelf.seedArtist(in: window.items) == nil ? 0 : 1)
        }
    }
}
#endif
