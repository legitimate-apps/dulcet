#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// Strings are the core's ListenNowShelf identifiers; no ranking or protocol policy lives here.
public enum DulcetListenNowShelf: String, CaseIterable, Sendable, Hashable, Identifiable {
    case recent, recentPlaylists, frequent, newest, rediscover, dailyMix, favourites, artistStation, genreStation, random
    /// Answered only by a server that offers version 2 of its home; empty on every other.
    case newReleases, newSongs, essentials, topSongs, christmas, hiRes, hearTheRest, because1, because2, because3
    public var id: String { rawValue }

    /// Home's shelves, in the order they are drawn: only the listener's own music. New has the rest.
    static let home: [Self] = [.recent, .hearTheRest, .because1, .because2, .because3, .dailyMix, .recentPlaylists, .frequent,
                               .rediscover, .favourites, .artistStation, .genreStation]

    /// New's shelves, in the order they are drawn, under its cards.
    static let storefront: [Self] = [.newSongs, .newReleases, .newest, .essentials, .topSongs, .christmas, .hiRes]

    /// Whether this shelf lists songs, for the shape that holds its place until it has answered.
    var isUsuallySongs: Bool {
        [.newSongs, .topSongs, .dailyMix, .favourites, .artistStation, .genreStation].contains(self)
    }

    var title: String {
        switch self {
        case .recent: DulcetStrings.homeRecent
        case .recentPlaylists: DulcetStrings.homeRecentPlaylists
        case .frequent: DulcetStrings.homeFrequent
        case .newest: DulcetStrings.newJustAdded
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

    /// An album's line on these shelves: its artist. A library's year is often its edition's, and beside
    /// a record decades older it reads as a mistake; the album's own page has room to say which it is.
    func tileSubtitle(_ item: DulcetReaderItem) -> String? {
        item.kind == .album ? item.artistName : nil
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
    @Environment(\.displayScale) private var displayScale
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    var body: some View {
        let page = store.librarySession?.homePage
        DulcetReaderPage(title: DulcetSidebarDestination.listenNow.windowTitle, keepsTVNavigationBar: false, sectionSpacing: 0,
                         titleHeadsPage: true) { width in
            if let page { content(page, width: width) }
        }
        .preference(key: DulcetListenNowShelfItems.self, value: page?.drawn.mapValues(\.items) ?? [:])
        .dulcetShelfPage(page, savedSongs: savedSongs)
#if !os(tvOS)
        .dulcetRefreshable(store) { await page?.refresh() }
#endif
        .dulcetMacRefresh { Task { await page?.refresh() } }
        .accessibilityIdentifier("dulcet.listenNow")
        // The status comes by itself, so over shelves it floats. A Mac's Home with none says it at the top.
        .dulcetAccountStatusBar(serverReadFailed: page?.serverReadFailed == true, floats: page?.statusFloats == true)
        .environment(\.dulcetAccountMessageShown,
            store.readerConnectionIndicator(serverReadFailed: page?.serverReadFailed == true) != nil)
    }

    @ViewBuilder private func content(_ page: DulcetShelfPageModel, width: CGFloat) -> some View {
        // Before anything of the page is read: its first frame is made of what the device has.
        let _ = page.showStored(store: store, width: width, scale: displayScale,
                                accessibilityText: dynamicTypeSize.isAccessibilitySize)
        DulcetShelfPageTop(page: page)
        DulcetShelfPagePictures(page: page, next: store.librarySession?.newPage, width: width)
        let first = page.layout.shown.first
        DulcetShelfPagePart(page: page, slot: .cards, width: width) {
            DulcetListenNowHero(page: page, width: width, takesArrivalFocus: first == .cards)
        }
        DulcetShelfPageState(page: page, shelves: DulcetListenNowShelf.home, beginsWithoutAll: true) { DulcetHomeStart(page: page, width: width) }
        ForEach(DulcetListenNowShelf.home) { shelf in
            DulcetListenNowShelfView(page: page, shelf: shelf, width: width,
                takesArrivalFocus: first == .shelf(shelf),
                savedSongs: page.savedSongs)
        }
#if !os(tvOS)
        DulcetOutsideShelf(page: page, shelf: .similarArtists, width: width)
#endif
        DulcetListenNowServerShelf(page: page, width: width)
        Color.clear.frame(height: 0).accessibilityHidden(true).dulcetShelfPagePlace(nil, in: page)
        DulcetShelfPageFoot()
    }

    /// How many songs of each album are in the Library, by the album's id. A Library that shows
    /// everything has them all. Nil until the Library has been read: the page keeps what it had.
    private var savedSongs: [String: Int]? {
        guard let library = store.librarySession?.myLibrary, library.availability != .unknown else { return nil }
        return store.libraryIsPicked ? library.savedSongCounts : [:]
    }
}

/// The server's newest albums, at the foot of a Home that has little of the listener's own yet. It
/// waits until every shelf has answered: it is the last thing on the page, so nothing moves for it.
private struct DulcetListenNowServerShelf: View {
    /// With this many shelves of their own a Home is full.
    private static let enoughShelves = 4
    @Environment(DulcetPresentationStore.self) private var store
    @State private var model = DulcetLibraryWindowModel(query: .listenNow(.newest))
    let page: DulcetShelfPageModel
    let width: CGFloat

    private var isWanted: Bool {
        let shelves = page.layout.shown.filter { $0 != .cards }.count
        return page.layout.isComplete && !page.layout.shown.isEmpty && shelves < Self.enoughShelves
            && store.librarySession?.isSettledOffline != true
    }

    var body: some View {
        if isWanted {
            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                if let window = model.window, window.hasContent {
                    DulcetLibraryShelf(title: DulcetStrings.newOnServer, identifier: "dulcet.listenNow.server.all",
                        items: window.items, width: width, offersAdd: true,
                        subtitle: DulcetListenNowShelf.newest.tileSubtitle) {
                        store.pushReaderPage(.serverSection(.recent))
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .onAppear(perform: open)
            .onDisappear { model.close() }
            .onChange(of: store.librarySession?.readerGeneration) { _, _ in open() }
        }
    }

    private func open() {
        if let session = store.librarySession { model.open(in: session) }
    }
}

/// What one shelf came to, so a page of shelves that can each be empty knows when it has nothing.
enum DulcetShelfOutcome: Hashable, Sendable {
    case waiting, shown, empty
    case unavailable(DulcetReaderUnavailableReason)
}

/// The Home of somebody who hasn't played anything: music of the server's to begin with, until they have
/// shelves of their own. Only a server without music leaves the message.
private struct DulcetHomeStart: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var newest = DulcetLibraryWindowModel(query: .listenNow(.newest))
    @State private var random = DulcetLibraryWindowModel(query: .listenNow(.random))
    /// Never drawn. A shelf doesn't say that the server is still scanning; a list does.
    @State private var albums = DulcetLibraryWindowModel(query: .albums(.newest))
    let page: DulcetShelfPageModel
    let width: CGFloat
    private static let shelfLimit = 6

    private func isEmpty(_ model: DulcetLibraryWindowModel) -> Bool {
        guard let window = model.window, !window.hasContent else { return false }
        return window.freshness != .loading
    }

    /// The server answered, and has no music yet.
    private var hasNoMusic: Bool { isEmpty(newest) && isEmpty(random) && unanswered == nil }

    /// A new server is still reading its music.
    private var isScanning: Bool { albums.window?.coverage == .unverifiedScanning }

    /// Nobody can say that there is nothing on a server that didn't answer.
    private var unanswered: DulcetReaderUnavailableReason? {
        for model in [random, newest] {
            if case let .unavailable(reason)? = model.window?.freshness { return reason }
        }
        return nil
    }

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xl) {
            if isEmpty(newest), isEmpty(random), let unanswered {
                DulcetReaderUnavailableView(reason: unanswered, subject: .list)
            } else if hasNoMusic, isScanning {
                DulcetStateMessage(symbol: "music.note.house", title: DulcetStrings.homeScanningTitle)
                    .embeddedInScrollingPage()
            } else if hasNoMusic {
                DulcetStateMessage(symbol: "music.note.house", title: DulcetStrings.homeEmptyTitle) {
                    DulcetStateMessageAction(action: DulcetStateAction(DulcetStrings.findMusic, isDefaultAction: false,
                        accessibilityIdentifier: "dulcet.listenNow.findMusic") { store.navigate(to: .browse) })
                        // Nothing else here can be pressed, so Apple TV's remote starts on it.
                        .modifier(DulcetShelfArrivalFocus(active: true))
                }
                .embeddedInScrollingPage()
            }
            shelf(random, .random, title: store.isDemoGuest ? DulcetStrings.demoRandom : DulcetStrings.homeRandom, all: .listenNowShelf(.random))
            shelf(newest, .newest, title: store.isDemoGuest ? DulcetStrings.demoNewest : DulcetStrings.newOnServer, all: .serverSection(.recent))
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .onAppear(perform: open)
        .onDisappear { newest.close(); random.close(); albums.close() }
        .onChange(of: hasNoMusic) { _, _ in openAlbums() }
        // Chance draws other albums each time it is read, and a new server is read again and again. A full
        // row stays as it is until the next visit, so no cover changes under a finger.
        .onChange(of: random.window) { _, window in
            if let window, window.freshness == .live, window.items.count >= Self.shelfLimit { random.close() }
        }
        .onChange(of: newest.window?.hasContent == true || random.window?.hasContent == true, initial: true) { page.showsServerMusic = $1 }
        .onChange(of: store.librarySession?.readerGeneration) { _, _ in open() }
    }

    @ViewBuilder private func shelf(_ model: DulcetLibraryWindowModel, _ kind: DulcetListenNowShelf, title: String,
                                    all: DulcetReaderRoute) -> some View {
        if let window = model.window, window.hasContent {
            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                DulcetLibraryShelf(title: title, identifier: "dulcet.listenNow.start.\(kind.rawValue).all", items: window.items,
                    width: width, limit: Self.shelfLimit, offersAdd: true, subtitle: kind.tileSubtitle,
                    takesArrivalFocus: kind == .random || isEmpty(random)) { store.pushReaderPage(all) }
            }
        }
    }

    private func open() {
        guard let session = store.librarySession else { return }
        newest.open(in: session); random.open(in: session)
        openAlbums()
    }

    /// Only a page without any music asks whether some is coming.
    private func openAlbums() {
        if hasNoMusic, let session = store.librarySession { albums.open(in: session) } else { albums.close() }
    }
}

/// What a page of shelves says when every one has answered and none has anything: why, or `empty`.
struct DulcetShelfPageState<Empty: View>: View {
    let page: DulcetShelfPageModel
    let shelves: [DulcetListenNowShelf]
    /// `empty` has music of its own to ask for, so one shelf the server failed at doesn't speak for the page.
    var beginsWithoutAll = false
    @ViewBuilder let empty: () -> Empty

    /// On iPhone and iPad the page has no status at its top that goes on saying why it is empty.
    private var saysConnection: Bool {
#if os(iOS)
        true
#else
        false
#endif
    }

    var body: some View {
        let answers = shelves.map { page.outcomes[$0] ?? .waiting }
        if page.layout.isComplete, page.layout.shown.isEmpty, !answers.contains(.shown), !answers.contains(.waiting) {
            if let reason = answers.lazy.compactMap({ answer -> DulcetReaderUnavailableReason? in
                if case let .unavailable(reason) = answer { reason } else { nil }
            }).first(where: { $0.isConnectionFailure || !beginsWithoutAll }) {
                // The account's own status at the top of the page speaks for a connection failure.
                if saysConnection || !reason.isConnectionFailure { DulcetReaderUnavailableView(reason: reason, subject: .list) }
            } else {
                empty()
            }
        }
    }
}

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
#elseif os(macOS)
        // Four and a bit across, smaller in a small window, as the cards over them.
        accessibilityText ? min(260, width - 48) : min(200, max(130, width * 0.215))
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

/// Apple TV: the page's first card or tile takes focus from the section bar when the section arrives
/// without the person choosing it there. Elsewhere it changes nothing.
struct DulcetShelfArrivalFocus: ViewModifier {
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
            // Shelves publish in any order. Focus the page placed follows the first shelf up; left
            // on a later one, the remote starts three shelves down with the first scrolled away.
            .onAppear { if active { claimFocus() } }
            .task(id: active) {
                guard active else { return }
                await dulcetHoldFocus($focused, unlessMoved: arrivalFocus) {
                    arrivalFocus?.focusIsStillTheApps == true && store.readerPath.isEmpty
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

/// One shelf of Home or New, read, cached and hidden the same way on both.
struct DulcetListenNowShelfView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var textSize
    @State private var missingMixPictures: Set<DulcetArtworkReference> = []
    let page: DulcetShelfPageModel
    let shelf: DulcetListenNowShelf
    let width: CGFloat
    var takesArrivalFocus = false
    /// How many songs of an album are in the Library, by the album's id, for Hear the Rest.
    var savedSongs: [String: Int] = [:]
    /// Albums this page has drawn higher up: the shelf keeps them, after the rest.
    private var shownAbove: Set<DulcetProviderItemID> { page.above[shelf] ?? [] }
    var body: some View {
        DulcetShelfPagePart(page: page, slot: .shelf(shelf), width: width) { content }
    }

    @ViewBuilder private var content: some View {
        // The page decides whether this shelf is up. One the server doesn't offer, or has nothing
        // for, takes no space.
        if page.layout.shown.contains(.shelf(shelf)), let window = page.drawn[shelf], let model = page.windows[shelf] {
            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                DulcetShelfHeader(title: DulcetListenNowPicks.shelfTitle(shelf, items: window.items),
                    identifier: "dulcet.listenNow.\(shelf.rawValue).all") {
                    store.pushReaderPage(.listenNowShelf(shelf))
                }
                // One line, as its place had. The accessibility sizes let it wrap.
                .lineLimit(textSize.isAccessibilitySize ? nil : 1)
                .minimumScaleFactor(textSize.isAccessibilitySize ? 1 : 0.8)
                // Songs are rows wherever they are: a cover on its own looks like an album, and opens one.
                if window.items.allSatisfy({ $0.kind == .track }) {
                    DulcetShelfSongGrid(window: window, shelf: shelf, width: width, takesArrivalFocus: takesArrivalFocus)
                } else {
                    tiles(window, model: model)
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.listenNow.\(shelf.rawValue)")
            .dulcetReaderFreshness(window.freshness)
            .dulcetReleasesFarCovers()
            // Only a shown shelf is spaced: hidden ones between two shelves once added
            // a stack gap each, three of them about 50 points of blank page.
            .padding(.bottom, DulcetSpacing.md)
            .onChange(of: store.librarySession?.isOnline) { _, _ in missingMixPictures = [] }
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
                        .modifier(DulcetShelfArrivalFocus(active: takesArrivalFocus && index == 0))
                    } else {
                        DulcetReaderTile(item: item, width: tileWidth, subtitle: shelf.tileSubtitle(item),
                            showsLibraryButtonOnCover: true, detail: detail(item))
                            .modifier(DulcetShelfArrivalFocus(active: takesArrivalFocus && index == 0))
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
        if !shownAbove.isEmpty { return DulcetListenNowPicks.arranged(items, shownAbove: shownAbove) }
        guard shelf == .dailyMix else { return items }
        func hasCandidate(_ item: DulcetReaderItem) -> Bool {
            item.artwork.remoteReference.map { !missingMixPictures.contains($0) } ?? false
        }
        return items.filter(hasCandidate) + items.filter { !hasCandidate($0) }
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
    /// Opened from its card on Home, whose name it has.
    var isMix = false
    var body: some View {
        DulcetReaderScreen(query: .listenNow(shelf), showsDestinationStatus: true) { model in
            let items = model.window?.items ?? handedOver
            let title = isMix ? DulcetListenNowPicks.mixTitle(shelf, tracks: items) : DulcetListenNowPicks.shelfTitle(shelf, items: items)
            let mix = (isMix || shelf == .dailyMix) && items.first?.kind == .track ? items.first : nil
#if os(tvOS)
            if let mix, !dynamicTypeSize.isAccessibilitySize {
                DulcetTVDetailColumns(title: title, ground: mix.artwork) {
                    DulcetTVDetailHeader(title: title, titleIdentifier: "dulcet.mix.title") {
                        mixCover(items, fallback: mix.artwork, size: DulcetTVDetailMetrics.artworkSize)
                    } detail: {
                        Text(verbatim: DulcetListenNowPicks.artistsLine(items))
                            .font(.caption)
                            .dulcetForeground(.secondaryTextOnWindow)
                    } actions: {
                        mixActions(items)
                    }
                } content: { width in
                    DulcetReaderListBody(model: model) { window in
                        shelfRows(window, model: model, width: width)
                    }
                }
            } else {
                list(model, title: title)
            }
#else
            list(model, title: title, mix: mix, items: items)
#endif
        }
    }

    private func list(_ model: DulcetLibraryWindowModel, title: String, mix: DulcetReaderItem? = nil, items: [DulcetReaderItem] = []) -> some View {
        DulcetReaderListPage(title: title, titleInHeader: mix != nil, freshness: model.window?.freshness) { width in
#if !os(tvOS)
            if let mix {
                mixHeader(title: title, fallback: mix.artwork, items: items, width: width)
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

    private func mixCover(_ items: [DulcetReaderItem], fallback: DulcetArtwork, size: CGFloat) -> some View {
        DulcetCollectionArtwork(covers: DulcetPlaylistPresentation.mosaicCandidates(in: items), fallback: fallback, size: size)
    }

    private func mixActions(_ items: [DulcetReaderItem]) -> some View {
        DulcetTrackCollectionActions(tracks: items.compactMap(\.playableTrack).filter { $0.availability == .playable },
                                     sourceName: sourceName(items), identifier: "dulcet.mix")
    }

    private func sourceName(_ items: [DulcetReaderItem]) -> String {
        DulcetListenNowPicks.mixTitle(shelf, tracks: items)
    }

#if !os(tvOS)
    private func mixHeader(title: String, fallback: DulcetArtwork, items: [DulcetReaderItem], width: CGFloat) -> some View {
        let accessibilitySize = dynamicTypeSize.isAccessibilitySize
        let arrangement = DulcetDetailHeaderArrangement.forWidth(width, accessibilitySize: accessibilitySize)
        return DulcetDetailHeader(
            title: title,
            titleIdentifier: "dulcet.mix.title",
            arrangement: arrangement,
            artworkSize: arrangement.artworkSize(width: width, accessibilitySize: accessibilitySize)
        ) { size in
            mixCover(items, fallback: fallback, size: size)
        } credit: {
            EmptyView()
        } accessory: {
            EmptyView()
        } actions: {
            mixActions(items)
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
            DulcetReaderTrackRow(item: item, index: index + 1, showsLibraryQuickAction: true) { track in
                store.playReaderTracks(items.compactMap(\.playableTrack), startingAt: track,
                    sourceKind: .library, sourceID: nil, sourceName: sourceName(items))
            }
            .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: true, artwork: true)
        }
    }
#endif

    @ViewBuilder
    private func shelfRows(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel, width: CGFloat) -> some View {
        if window.items.first?.kind == .track {
            ForEach(Array(window.items.enumerated()), id: \.element.id) { index, item in
                DulcetReaderTrackRow(item: item, index: index + 1, showsLibraryQuickAction: true) { track in
                    store.playReaderTracks(window.playableTracks, startingAt: track,
                        sourceKind: .library, sourceID: nil, sourceName: sourceName(window.items))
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
