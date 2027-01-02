import Foundation

/// Device preferences for one server account. Pinning does not add music to My Library.
public struct DulcetLibraryDepthState: Sendable {
    public var sorts: [String: String]
    public var filters: [String: String]
    public var pins: Set<String>
    public var recentSearches: [String]
    public var error: DulcetReaderErrorKind?

    public init(sorts: [String: String] = [:], filters: [String: String] = [:], pins: Set<String> = [], recentSearches: [String] = [], errorKind: String? = nil) {
        self.sorts = sorts; self.filters = filters; self.pins = pins; self.recentSearches = recentSearches
        error = errorKind.map { DulcetReaderErrorKind(coreName: $0) }
    }
    public func isPinned(_ item: DulcetReaderItem) -> Bool { pins.contains("\(item.kind.rawValue)\u{0}\(item.id.rawID)") }
}

@MainActor
public protocol DulcetLibraryDepthReading: AnyObject {
    func readLibraryDepth(_ completion: @escaping @MainActor (DulcetLibraryDepthState) -> Void)
    func setLibraryCategory(_ category: String, sort: String, filter: String) -> Bool
    func setLibraryPin(_ item: DulcetReaderItem, pinned: Bool) -> Bool
    func rememberSearch(_ text: String) -> Bool
    func rememberSearched(_ kind: DulcetReaderItemKind, rawID: String) -> Bool
    func clearRecentSearches() -> Bool
}

public extension DulcetLibrarySession {
    func refreshLibraryDepth() {
        guard let depth = reader as? any DulcetLibraryDepthReading else { return }
        let generation = readerGeneration
        libraryDepthReadGeneration += 1
        let readGeneration = libraryDepthReadGeneration
        depth.readLibraryDepth { [weak self] state in
            guard let self, self.readerGeneration == generation,
                  self.libraryDepthReadGeneration == readGeneration else { return }
            if let error = state.error {
                self.post(DulcetStrings.readerChangeNotSaved(DulcetStrings.readerErrorPhrase(error)))
                return
            }
            self.libraryDepth = state
            self.libraryDepthRevision += 1
        }
    }

    func setLibraryCategory(_ category: String, sort: String? = nil, filter: String? = nil) {
        guard let depth = reader as? any DulcetLibraryDepthReading else { return }
        let newSort = sort ?? libraryDepth.sorts[category] ?? "title"
        let newFilter = filter ?? libraryDepth.filters[category] ?? "all"
        if depth.setLibraryCategory(category, sort: newSort, filter: newFilter) {
            // The reader accepted the write. Keep the next gesture based on that write,
            // even when the confirming read has not returned yet.
            libraryDepth.sorts[category] = newSort
            libraryDepth.filters[category] = newFilter
            libraryDepthRevision += 1
            refreshLibraryDepth()
        } else { post(DulcetStrings.readerChangeNotRecorded) }
    }

    func toggleLibraryPin(_ item: DulcetReaderItem) {
        guard account?.providerInstanceID == item.id.providerInstanceID,
              !(item.kind == .playlist && item.local),
              let depth = reader as? any DulcetLibraryDepthReading else { return }
        let pinned = !libraryDepth.isPinned(item)
        if depth.setLibraryPin(item, pinned: pinned) {
            let key = "\(item.kind.rawValue)\u{0}\(item.id.rawID)"
            if pinned { libraryDepth.pins.insert(key) } else { libraryDepth.pins.remove(key) }
            libraryDepthRevision += 1
            refreshLibraryDepth()
        }
        else { post(DulcetStrings.readerChangeNotRecorded) }
    }

    func rememberSearch(_ text: String) {
        guard let depth = reader as? any DulcetLibraryDepthReading, depth.rememberSearch(text) else { return }
        refreshLibraryDepth()
    }

    /// Something opened from Search. The list of these publishes itself.
    func rememberSearched(_ kind: DulcetReaderItemKind, rawID: String) {
        _ = (reader as? any DulcetLibraryDepthReading)?.rememberSearched(kind, rawID: rawID)
    }

    /// The list's own filter, or nil while it shows everything.
    internal func filter(ofCategory category: String?) -> String? {
        guard let category, let filter = libraryDepth.filters[category], filter != "all" else { return nil }
        return filter
    }

    /// What a list says that its filter has emptied, with the way back: the list itself isn't empty.
    internal func emptiedByFilter(ofCategory category: String?) -> DulcetReaderEmptyState? {
        guard let category, let filter = filter(ofCategory: category) else { return nil }
        return DulcetReaderEmptyState(
            title: filter == "downloaded" ? DulcetStrings.filterNothingDownloaded : DulcetStrings.filterNoFavorites, hint: nil,
            systemImage: "line.3.horizontal.decrease",
            action: DulcetStateAction(DulcetStrings.filterShowAll, isDefaultAction: false,
                accessibilityIdentifier: "dulcet.filter.showAll") { [weak self] in self?.setLibraryCategory(category, filter: "all") })
    }

    /// Online, a fresh sample of the whole server. Offline, every song downloaded here, wherever it
    /// stands in the list; only a device without downloads falls back to the listed songs that play.
    func shuffleLibrarySongs(using store: DulcetPresentationStore) {
        shuffleSongs(of: serverAnswers ? .shuffleSongs : .downloaded, using: store)
    }

    private func shuffleSongs(of query: DulcetLibraryQuery, using store: DulcetPresentationStore) {
        let stillWanted = store.beginReaderPlay()
        resolveTracks(of: query, waitForFresh: query == .shuffleSongs) { [weak self, weak store] tracks, _ in
            guard stillWanted(), let self, let store else { return }
            // A server that went away mid-read leaves its sample empty, which is the offline case too.
            if tracks.isEmpty, let next: DulcetLibraryQuery = query == .shuffleSongs ? .downloaded : query == .downloaded ? .songs : nil {
                self.shuffleSongs(of: next, using: store)
                return
            }
            guard !tracks.isEmpty else {
                self.post(DulcetStrings.readerPlaysOnReconnect)
                return
            }
            let name = query == .downloaded ? DulcetStrings.libraryDownloaded : store.serverSourceName(orList: DulcetStrings.librarySongs)
            store.playReaderTracks(tracks, shuffle: true, sourceKind: .library, sourceID: nil, sourceName: name)
            if query == .shuffleSongs { store.queueFeeder.begin(.shuffle, named: name, queued: tracks, in: self) }
        }
    }

    func clearRecentSearches() {
        guard let depth = reader as? any DulcetLibraryDepthReading, depth.clearRecentSearches() else { return }
        refreshLibraryDepth()
    }
}

#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

struct DulcetLibraryPinControl: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    var menu = false
    /// The glyph's size beside a header's heart, so the two read as one row of controls.
    var size: Font = .body

    var body: some View {
        if item.kind != .genre, !(item.kind == .playlist && item.local), let session = store.librarySession {
            let pinned = session.libraryDepth.isPinned(item)
            Button { session.toggleLibraryPin(item) } label: {
                if menu { Label(pinned ? DulcetStrings.libraryUnpin : DulcetStrings.libraryPin, systemImage: pinned ? "pin.slash" : "pin") }
                else {
                    // The heart beside it is drawn in the accent; a header's controls share a tone.
                    Image(systemName: pinned ? "pin.fill" : "pin")
                        .font(size)
                        .dulcetForeground(.accentIconOnWindow)
                }
            }
            .buttonStyle(.borderless)
            .frame(minWidth: menu ? nil : 36, minHeight: menu ? nil : 36)
            .accessibilityLabel(DulcetStrings.libraryPinAccessibility(pinned: pinned, title: item.displayTitle))
            .accessibilityIdentifier("dulcet.pin.\(item.kind.rawValue).\(item.id.rawID)")
        }
    }
}

/// Device pins remain a personal collection, independent of server membership.
struct DulcetPinnedLibraryItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if !(store.librarySession?.libraryDepth.pins.isEmpty ?? true) {
                Text(DulcetStrings.libraryPinned).font(.title2.weight(.semibold)).accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("dulcet.library.pinned.title")
                DulcetReaderScreen(query: .pinned) { model in
                    // Mount a real view before the first window so ReaderScreen's onAppear
                    // opens the subscription even when there are no published rows yet.
                    VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                        if let window = model.window {
                            ForEach(window.items) { item in
                                if item.kind == .track {
                                    DulcetReaderTrackRow(item: item, index: 0, showsIndex: false) { track in
                                        store.playReaderTracks([track], sourceKind: .library, sourceID: nil, sourceName: DulcetStrings.libraryPinned)
                                    }
                                } else { DulcetReaderListRow(item: item) }
                            }
                        }
                        if model.window == nil { ProgressView().controlSize(.small) }
                    }
                }
                .id(store.librarySession?.libraryDepthRevision)
            }
        }
    }
}

#if os(tvOS)
/// Every library list sorts and filters the same way on Apple TV: a pill in the page naming what
/// is chosen, opening its choices. Horizontal presses on a segmented control would change the
/// sort on the way past it.
struct DulcetLibraryCategoryControls: View {
    @Environment(DulcetPresentationStore.self) private var store
    let category: String
    var offered: [String]? = nil
    var offersFilter = true
    /// Songs on a server that can't put this many in order.
    var isFixed = false

    var body: some View {
        HStack(spacing: DulcetSpacing.sm) {
            if !isFixed {
                let order = DulcetListOrderChoices.title(of: category, offered: offered, in: store)
                Menu {
                    DulcetListOrderChoices(category: category, offered: offered)
                } label: { Label(order, systemImage: "arrow.up.arrow.down") }
                .menuStyle(.button)
                .buttonStyle(DulcetTVActionButtonStyle())
                .accessibilityLabel(DulcetStrings.readerSortBy)
                .accessibilityValue(order)
                .accessibilityIdentifier("dulcet.library.\(category).sort")
            }
            if offersFilter {
                let filter = DulcetPresentationStore.filterTitle(store.listFilter(category))
                Menu {
                    DulcetListFilterChoices(category: category)
                } label: { Label(filter, systemImage: "line.3.horizontal.decrease") }
                .menuStyle(.button)
                .buttonStyle(DulcetTVActionButtonStyle())
                .accessibilityLabel(DulcetStrings.libraryFilter)
                .accessibilityValue(filter)
                .accessibilityIdentifier("dulcet.library.\(category).filter")
            }
        }
        .focusSection()
    }
}
#endif

extension DulcetPresentationStore {
    /// The order and filter chosen for a category's page, as one value.
    /// With rows on screen, the order they are in: the page starts at its top when the new ones are there.
    func listOrder(_ category: String, shown: String? = nil) -> String {
        "\(shown ?? librarySession?.libraryDepth.sorts[category] ?? "title") \(librarySession?.libraryDepth.filters[category] ?? "all")"
    }
}

struct DulcetLibrarySongsPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let downloaded: Bool
    /// Downloaded opens its songs from its own page; both lists are of songs.
    private var title: String { DulcetStrings.librarySongs }
    private var sourceName: String {
        downloaded ? DulcetStrings.libraryDownloaded : store.serverSourceName(orList: title)
    }

    private var scrollsStatus: Bool {
#if os(macOS)
        downloaded
#else
        false
#endif
    }

    /// The order the rows are in; until there are rows, the one chosen.
    private func songsSort(_ model: DulcetLibraryWindowModel) -> String {
        model.window?.songsOrder?.shown ?? store.librarySession?.libraryDepth.sorts["songs"] ?? "title"
    }

    var body: some View {
        DulcetReaderScreen(query: downloaded ? .downloaded : .songs, showsDestinationStatus: !scrollsStatus) { model in
#if os(macOS)
            if !downloaded, DulcetMacSongsPage.shows(model.window) {
                DulcetMacSongsPage(model: model, window: model.window, title: title)
                    .dulcetNavigationTitle(title)
                    .dulcetPageBarItem(.action) { shuffleAll(model).labelStyle(.iconOnly) }
                    .dulcetPageBarItem(.sort) { songsMenu(model) }
            } else {
                list(model)
            }
#else
            list(model)
#endif
        }
    }

    private func shuffle(_ model: DulcetLibraryWindowModel) {
        if downloaded {
            store.playReaderTracks(model.window?.playableTracks ?? [], shuffle: true, sourceKind: .library, sourceID: nil, sourceName: sourceName)
        } else { store.shuffleList(model, sourceName: sourceName) }
    }

    private func shuffleAll(_ model: DulcetLibraryWindowModel) -> some View {
        Button(DulcetStrings.libraryShuffleAll, systemImage: "shuffle") { shuffle(model) }
        // Offline, the downloads may stand anywhere in the list, not only among the rows read so far.
        .disabled(downloaded && (model.window?.playableTracks.isEmpty ?? true))
        .accessibilityIdentifier("dulcet.songs.shuffleAll")
    }

    private func tvControls(_ model: DulcetLibraryWindowModel) -> AnyView? {
#if os(tvOS)
        AnyView(HStack(spacing: DulcetSpacing.sm) {
            shuffleAll(model).buttonStyle(DulcetTVActionButtonStyle())
            if !downloaded { DulcetLibraryCategoryControls(category: "songs", offered: model.window?.orders, isFixed: isFixed(model)) }
        })
#else
        nil
#endif
    }

    private var category: String { downloaded ? "downloaded" : "songs" }

    /// There are more songs than can be put in another order here, and the server has none.
    private func isFixed(_ model: DulcetLibraryWindowModel) -> Bool { model.window?.songsOrder?.choosable == false }

#if os(iOS)
    private func songsMenu(_ model: DulcetLibraryWindowModel) -> some View { DulcetListFilterMenu(category: category) }
#elseif os(macOS)
    private func songsMenu(_ model: DulcetLibraryWindowModel) -> some View {
        DulcetMacListOrderMenu(category: category, offered: model.window?.orders, offersFilter: !downloaded, isFixed: isFixed(model))
    }
#endif

    private func list(_ model: DulcetLibraryWindowModel) -> some View {
            let sort = songsSort(model)
            let showsIndex = !downloaded && DulcetCatalogIndex.isAvailable(for: .songs, songsSort: sort)
            return DulcetReaderListPage(
                title: title,
                freshness: model.window?.freshness,
                windowModel: model,
                order: "\(sort) \(store.librarySession?.libraryDepth.filters["songs"] ?? "all")",
                catalogIndexModel: showsIndex ? model : nil,
                tvControls: tvControls(model)
            ) { _ in
                // Keep the Downloaded status in the scrolling document. Its intrinsic text
                // height must not become a minimum height for the Mac split-view column.
                DulcetReaderListHeader {
                    if scrollsStatus { DulcetReaderStatusView(window: model.window, localCollection: true) }
#if os(iOS)
                    if !downloaded || model.window?.hasContent == true {
                        DulcetListPlayActions(identifier: "dulcet.songs", isEnabled: model.window?.hasContent == true) {
                            // The downloads are all in the list, and nothing reads on after them.
                            if downloaded {
                                store.playReaderTracks(model.window?.playableTracks ?? [], sourceKind: .library, sourceID: nil, sourceName: sourceName)
                            } else {
                                store.playSongs(from: model, sourceName: sourceName)
                            }
                        } shuffle: { shuffle(model) }
                        if !isFixed(model) { DulcetListOrderBar(category: category, offered: model.window?.orders) }
                    }
#elseif os(macOS)
                    shuffleAll(model).buttonStyle(.dulcetProminent)
#endif
                }
#if os(iOS)
                DulcetReaderListRows(model: model,
                                     emptyState: store.librarySession?.emptiedByFilter(ofCategory: downloaded ? "downloaded" : "songs")) { window in
                    songRows(window, model: model).dulcetAwaitingOrder(store.awaitsOrder(category, model))
                }
#else
                DulcetReaderListBody(model: model) { window in
                    // Row appearances drive paging: offscreen songs must not report themselves
                    // as the viewport and eagerly extend the window to the whole catalogue.
                    LazyVStack(alignment: .leading, spacing: 0) {
                        songRows(window, model: model).dulcetAwaitingOrder(store.awaitsOrder(category, model))
                    }
                }
#endif
            }
#if !os(tvOS)
            .dulcetPageBarItem(.sort, isShown: !downloaded) { songsMenu(model) }
#endif
    }

    @ViewBuilder
    private func songRows(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel) -> some View {
#if os(iOS)
        let sort = songsSort(model)
        let lettered = !downloaded && DulcetCatalogIndex.isAvailable(for: .songs, songsSort: sort)
        ForEach(DulcetLetteredRow.rows(window.items, lettered: lettered, byArtist: sort.lowercased() == "artist")) { row in
            switch row {
            case let .heading(letter, over: item):
                DulcetLetterHeading(letter: letter).id(DulcetLetteredRow.HeadingID(item: item))
            case let .item(index, item, underHeading):
                songRow(item, at: index, in: window, model: model, isSeparated: index > 0 && !underHeading)
            }
        }
#else
        ForEach(Array(window.items.enumerated()), id: \.element.id) { index, item in
            songRow(item, at: index, in: window, model: model, isSeparated: index > 0)
        }
#endif
    }

    private func songRow(_ item: DulcetReaderItem, at index: Int, in window: DulcetLibraryWindow, model: DulcetLibraryWindowModel,
                         isSeparated: Bool) -> some View {
        DulcetReaderTrackRow(item: item, index: window.leadingOffset + index + 1, showsAlbum: false, showsLibraryQuickAction: !downloaded) { track in
            if downloaded {
                store.playReaderTracks(window.playableTracks, startingAt: track, sourceKind: .library, sourceID: nil, sourceName: sourceName)
            } else {
                store.playSong(track, in: window, of: model.query, sourceName: sourceName)
            }
        }
        .dulcetTakesFocusOnArrival(isEnabled: window.leadingOffset + index == 0)
        .id(item.id)
        .dulcetReaderRow(index, in: model)
        .dulcetSongRowSeparator(above: isSeparated, songRowShowingIndex: true, artwork: true)
    }
}
/// The ways Downloaded is browsed, as Music's Downloaded is.
public enum DulcetDownloadedSection: String, CaseIterable, Identifiable, Sendable {
    case albums, artists, playlists, songs
    public var id: String { rawValue }
    var title: String {
        switch self {
        case .albums: DulcetStrings.readerAlbums
        case .artists: DulcetStrings.readerArtists
        case .playlists: DulcetStrings.readerPlaylists
        case .songs: DulcetStrings.readerSongs
        }
    }
    var query: DulcetLibraryQuery {
        switch self {
        case .albums: .downloadedAlbums
        case .artists: .downloadedArtists
        case .playlists: .downloadedPlaylists
        case .songs: .downloaded
        }
    }
}

/// Library › Downloaded: what is on this device, by album, artist, playlist or song, with Shuffle
/// All over every downloaded song. It never states the server library's freshness.
struct DulcetDownloadedPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    @SceneStorage("dulcet.downloaded.section") private var section = DulcetDownloadedSection.albums
    private var title: String { DulcetStrings.libraryDownloaded }

    var body: some View {
        DulcetReaderScreen(query: .downloaded) { songs in
            DulcetReaderListPage(title: title, freshness: songs.window?.freshness) { width in
                DulcetReaderListHeader {
                    Text(DulcetStrings.libraryDownloadedHint)
                        .font(.subheadline).dulcetForeground(.secondaryTextOnWindow)
                    Button(DulcetStrings.libraryShuffleAll, systemImage: "shuffle") {
                        store.playReaderTracks(songs.window?.playableTracks ?? [], shuffle: true, sourceKind: .library, sourceID: nil, sourceName: title)
                    }
                    .buttonStyle(.dulcetProminent)
                    .disabled(songs.window?.playableTracks.isEmpty ?? true)
                    .accessibilityIdentifier("dulcet.songs.shuffleAll")
                    Picker(title, selection: $section) {
                        ForEach(DulcetDownloadedSection.allCases) { Text($0.title).tag($0) }
                    }
                    .pickerStyle(.segmented)
                    .labelsHidden()
                    .accessibilityIdentifier("dulcet.downloaded.section")
                    if section == .songs {
#if os(tvOS)
                        DulcetLibraryCategoryControls(category: "downloaded", offersFilter: false)
#elseif os(iOS)
                        DulcetListOrderBar(category: "downloaded", offered: songs.window?.orders)
#endif
                    }
                }
                switch section {
                case .songs:
                    songList(songs)
                default:
                    DulcetDownloadedCollection(section: section, width: width)
                        .id(section)
                }
            }
        }
    }

    @ViewBuilder
    private func songList(_ model: DulcetLibraryWindowModel) -> some View {
#if os(iOS)
        DulcetReaderListRows(model: model, emptyState: Self.emptyState()) { window in
            downloadedSongRows(window, model: model)
        }
#else
        DulcetReaderListBody(model: model, emptyState: Self.emptyState()) { window in
            LazyVStack(alignment: .leading, spacing: 0) {
                downloadedSongRows(window, model: model)
            }
        }
#endif
    }

    @ViewBuilder
    private func downloadedSongRows(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel) -> some View {
        ForEach(Array(window.items.enumerated()), id: \.element.id) { index, item in
            DulcetReaderTrackRow(item: item, index: index + 1) { track in
                store.playReaderTracks(window.playableTracks, startingAt: track, sourceKind: .library, sourceID: nil, sourceName: title)
            }
            .dulcetReaderRow(index, in: model)
            .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: true, artwork: true)
        }
    }

    static func emptyState(lacksSpace: Bool = false) -> DulcetReaderEmptyState {
        DulcetReaderEmptyState(title: lacksSpace ? DulcetStrings.downloadNotEnoughSpace : DulcetStrings.downloadedEmptyTitle,
                               hint: nil, systemImage: "arrow.down.circle")
    }
}

/// Downloaded albums or playlists as tiles, artists as rows.
struct DulcetDownloadedCollection: View {
    let section: DulcetDownloadedSection
    let width: CGFloat

    var body: some View {
        DulcetReaderScreen(query: section.query) { model in
#if os(iOS)
            if section == .albums, model.window?.hasContent == true {
                DulcetListOrderBar(category: "downloaded.albums", offered: model.window?.orders).padding(.bottom, DulcetSpacing.xs)
            }
#endif
            DulcetReaderListBody(model: model, emptyState: DulcetDownloadedPage.emptyState()) { window in
                if section == .artists {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(Array(window.items.enumerated()), id: \.element.id) { index, item in
                            DulcetReaderListRow(item: item, showsCounts: false, isSeparated: true)
                                .dulcetReaderRow(index, in: model)
#if !os(iOS)
                            DulcetTrackListSeparator()
#endif
                        }
                    }
                } else {
                    // An album opened here shows what is downloaded of it, as Music's Downloaded does.
                    DulcetReaderGrid(model: model, width: width, tileSubtitle: DulcetListOrder.albumLine(model.window?.listOrder), opens: { item in
                        item.kind == .album ? .downloadedAlbum(item.id) : item.route
                    })
                }
            }
        }
    }
}

enum DulcetArtistTopSongs {
    static let previewLimit = 4
#if os(tvOS)
    static let displayLimit = 12
#else
    static let displayLimit = 20
#endif

#if os(tvOS)
    static let headingFont = Font.title3.weight(.semibold)
#else
    static let headingFont = Font.title2.weight(.semibold)
#endif

    /// Top Songs shows itself only once it has a song to show.
    nonisolated static func showsSection(_ window: DulcetLibraryWindow?) -> Bool {
        guard let window else { return false }
        return !window.items.isEmpty
    }

    nonisolated static func previewItems(_ items: [DulcetReaderItem]) -> [DulcetReaderItem] {
        Array(items.prefix(previewLimit))
    }

    nonisolated static func displayItems(_ items: [DulcetReaderItem]) -> [DulcetReaderItem] {
        Array(items.prefix(displayLimit))
    }

    nonisolated static func showsSeeAll(_ items: [DulcetReaderItem]) -> Bool {
#if os(tvOS)
        false
#else
        items.count > previewLimit
#endif
    }
}

#if !os(tvOS)
/// What stands under the photo comes at once with Top Songs, which would push the albums down if they came after them.
/// Songs that take longer are not waited for.
struct DulcetArrivesTogether<Content: View>: View {
    let isReady: Bool
    @ViewBuilder let content: () -> Content
    @State private var hasCome = false

    var body: some View {
        if isReady || hasCome {
            content().onAppear { hasCome = true }
        } else {
            Color.clear.frame(height: 0).task {
                if (try? await Task.sleep(for: .milliseconds(500))) != nil { hasCome = true }
            }
        }
    }
}

private struct DulcetTakesLatePartsKey: EnvironmentKey { static let defaultValue = true }

private extension EnvironmentValues {
    /// The page rests, and its top, where a late part goes, is on the screen.
    var dulcetTakesLateParts: Bool {
        get { self[DulcetTakesLatePartsKey.self] }
        set { self[DulcetTakesLatePartsKey.self] = newValue }
    }
}

/// Goes on a page's scroll view. Earlier systems don't say when it moves; there it counts as resting.
struct DulcetTakesLateParts: ViewModifier {
    let topIsShown: Bool
    @State private var isMoving = false

    func body(content: Content) -> some View {
        reading(content).environment(\.dulcetTakesLateParts, topIsShown && !isMoving)
    }

    @ViewBuilder private func reading(_ content: Content) -> some View {
        if #available(iOS 18.0, macOS 15.0, *) {
            content.onScrollPhaseChange { _, phase in isMoving = phase != .idle }
        } else { content }
    }
}

/// A part of the page that can come later than what stands below it, on a slow line or when the connection is back. Then it
/// joins softly, and only where it moves nothing under a finger and nothing away that is being read.
struct DulcetJoinsLate<Late: View, Rest: View>: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private let hasCome: Bool
    private let late: () -> Late
    private let rest: () -> Rest
    @State private var isShown: Bool

    init(hasCome: Bool, @ViewBuilder late: @escaping () -> Late, @ViewBuilder rest: @escaping () -> Rest) {
        self.hasCome = hasCome
        self.late = late
        self.rest = rest
        _isShown = State(initialValue: hasCome)
    }

    var body: some View {
        if isShown, hasCome { late().transition(.opacity) }
        rest().background {
            if hasCome, !isShown {
                DulcetLatePartWaits { withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.3)) { isShown = true } }
            }
        }
    }
}

/// The only view that hears of every start and stop of the page's scrolling, and it is there only while a part waits.
private struct DulcetLatePartWaits: View {
    @Environment(\.dulcetTakesLateParts) private var takesLateParts
    let join: () -> Void

    var body: some View {
        Color.clear.onChange(of: takesLateParts, initial: true) { _, takes in if takes { join() } }
    }
}
#endif

/// Top Songs drawn from a subscription the page already holds.
struct DulcetArtistTopSongsSection: View {
    @Environment(DulcetPresentationStore.self) private var store
    let id: DulcetProviderItemID
    let model: DulcetLibraryWindowModel
    /// Apple TV: the page's width, for songs in columns that go on to the side.
    var pageWidth: CGFloat? = nil

    var body: some View {
        // An artist page leaves out a section with nothing in it, as Music does: no heading
        // over a spinner or an empty-state view in the middle of a page that has albums.
        if DulcetArtistTopSongs.showsSection(model.window) {
#if os(tvOS)
            let limit = DulcetArtistTopSongs.displayLimit
#else
            let limit = DulcetArtistTopSongs.previewLimit
#endif
            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                if DulcetArtistTopSongs.showsSeeAll(model.window?.items ?? []) {
                    DulcetShelfHeader(title: DulcetStrings.libraryTopSongs,
                                      identifier: "dulcet.artist.topSongs.seeAll") {
                        store.pushReaderPage(.artistTopSongs(id))
                    }
                } else {
                    Text(DulcetStrings.libraryTopSongs).font(DulcetArtistTopSongs.headingFont).accessibilityAddTraits(.isHeader)
                }
                DulcetReaderListBody(model: model, displayLimit: limit) { window in
#if os(tvOS)
                    let items = DulcetArtistTopSongs.displayItems(window.items)
#else
                    let items = DulcetArtistTopSongs.previewItems(window.items)
#endif
#if os(tvOS)
                    if let pageWidth {
                        let columnWidth = DulcetStorefrontMetrics.cardWidth(
                            pageWidth: pageWidth, inset: DulcetLibraryMetrics.horizontalInset(forWidth: pageWidth))
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                                ForEach(Array(stride(from: 0, to: items.count, by: DulcetStorefrontMetrics.songsPerColumn)), id: \.self) { start in
                                    rows(items, start..<min(start + DulcetStorefrontMetrics.songsPerColumn, items.count), of: window)
                                        .frame(width: columnWidth)
                                }
                            }
                        }
                        .focusSection()
                        .modifier(DulcetEdgeToEdgeShelf(pageWidth: pageWidth))
                    } else {
                        rows(items, items.indices, of: window)
                    }
#else
                    rows(items, items.indices, of: window)
#endif
                }
            }
            .padding(.bottom, DulcetSpacing.md)
        }
    }

    /// One row pitch with every other song list: no stack spacing between rows.
    private func rows(_ items: [DulcetReaderItem], _ range: Range<Int>, of window: DulcetLibraryWindow) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            ForEach(Array(items.enumerated())[range], id: \.element.id) { index, item in
                DulcetReaderTrackRow(item: item, index: index + 1, showsArtist: false, showsDuration: false, showsLibraryQuickAction: true) { track in
                    store.playReaderTracks(window.playableTracks, startingAt: track, sourceKind: .artist,
                                           sourceID: id, sourceName: DulcetStrings.libraryTopSongs)
                }
                .dulcetSongRowSeparator(above: index > range.lowerBound, songRowShowingIndex: true, artwork: true)
            }
        }
    }
}

struct DulcetArtistTopSongsPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let id: DulcetProviderItemID

    var body: some View {
        DulcetReaderScreen(query: .artistTopSongs(rawID: id.rawID), showsDestinationStatus: true) { model in
            DulcetReaderListPage(title: DulcetStrings.libraryTopSongs) { _ in
#if os(iOS)
                DulcetReaderListRows(model: model, displayLimit: DulcetArtistTopSongs.displayLimit) { window in
                    rows(window)
                }
#else
                DulcetReaderListBody(model: model, displayLimit: DulcetArtistTopSongs.displayLimit) { window in
                    rows(window)
                }
#endif
            }
        }
    }

    @ViewBuilder private func rows(_ window: DulcetLibraryWindow) -> some View {
        ForEach(Array(DulcetArtistTopSongs.displayItems(window.items).enumerated()), id: \.element.id) { index, item in
            DulcetReaderTrackRow(item: item, index: index + 1, showsArtist: false, showsLibraryQuickAction: true) { track in
                store.playReaderTracks(window.playableTracks, startingAt: track, sourceKind: .artist,
                                       sourceID: id, sourceName: DulcetStrings.libraryTopSongs)
            }
            .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: true, artwork: true)
        }
    }
}

extension DulcetLibraryWindow {
    /// An artist's "9 releases": the server's number, or how many the page lists when it lists all of them.
    var releaseCountLabel: String? {
        DulcetArtistDiscography.releaseCountLabel(coverage == .open ? [] : items.filter { $0.kind == .album }, publishedCount: header?.albumCount)
    }
}

struct DulcetArtistDiscography: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let items: [DulcetReaderItem]
    let width: CGFloat

    private static let albumsGroup = "albums"
    static let groups = [albumsGroup, "epsSingles", "compilations", "appearsOn"]

    static func group(for item: DulcetReaderItem) -> String {
        item.discographyGroup ?? albumsGroup
    }

    static func releaseCountLabel(_ albums: [DulcetReaderItem], publishedCount: Int?) -> String? {
        let count = publishedCount ?? albums.count
        return count > 0 ? DulcetStrings.artistReleaseCount(count) : nil
    }
    static func title(_ group: String) -> String {
        switch group {
        case "epsSingles": DulcetStrings.libraryEpsSingles
        case "compilations": DulcetStrings.libraryCompilations
        case "appearsOn": DulcetStrings.libraryAppearsOn
        default: DulcetStrings.readerAlbums
        }
    }

    var body: some View {
        ForEach(Self.groups, id: \.self) { group in
            let albums = items.filter { Self.group(for: $0) == group }
            if !albums.isEmpty {
                Text(Self.title(group)).font(DulcetArtistTopSongs.headingFont).accessibilityAddTraits(.isHeader)
#if os(tvOS)
                ScrollView(.horizontal, showsIndicators: false) {
                    LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                        ForEach(albums) { albumTile($0, width: DulcetListenNowShelfMetrics.tvTileWidth) }
                    }
                    .padding(.vertical, DulcetSpacing.xs)
                }
                .focusSection()
                .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
#else
                let grid = DulcetResponsiveGridLayout.covers(
                    availableWidth: width - DulcetLibraryMetrics.horizontalInset(forWidth: width) * 2,
                    compact: width < 600, accessibility: dynamicTypeSize.isAccessibilitySize
                )
                LazyVGrid(columns: grid.gridItems, alignment: .leading, spacing: DulcetSpacing.md) {
                    ForEach(albums) { item in
                        albumTile(item, width: grid.tileWidth)
                    }
                }
#endif
            }
        }
    }

    private func albumTile(_ item: DulcetReaderItem, width: CGFloat) -> some View {
#if os(tvOS)
        // Beside an artist's short column of albums, a second line beats a shortened name.
        let titleLineLimit = 2
#else
        let titleLineLimit = 1
#endif
        return DulcetReaderTile(item: item, width: width,
                                subtitle: item.displayReleaseText ?? DulcetStrings.libraryDateUnknown,
                                titleLineLimit: titleLineLimit, showsLibraryQuickAction: true)
    }
}
#endif
