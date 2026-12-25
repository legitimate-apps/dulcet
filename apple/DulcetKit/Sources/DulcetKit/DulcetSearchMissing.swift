#if os(iOS) || os(macOS)
import SwiftUI

/// Where Search looks for music the server doesn't have, and what opens one of its pages.
struct DulcetSearchMissingSource {
    let reader: any DulcetDiscoverReading
    let open: (DulcetDiscoverDestination) -> Void
}

/// Albums of which the server has only some songs, by their place in the library. They stand among the server's own results,
/// and the arrow in their row asks for the rest.
@MainActor @Observable
final class DulcetSearchRest {
    var items: [String: DulcetDiscoverItem] = [:]
    fileprivate(set) var reader: (any DulcetDiscoverReading)?
}

/// The arrow in a server album's row, when some of its songs are missing.
struct DulcetSearchRestButton: View {
    @Environment(DulcetSearchRest.self) private var rest: DulcetSearchRest?
    let result: DulcetSearchResult

    var body: some View {
        if result.kind == .album, let rest, let reader = rest.reader, let item = rest.items[result.id.rawID] {
            Request(item: item, reader: reader)
        }
    }

    private struct Request: View {
        let item: DulcetDiscoverItem
        @State private var model: DulcetDiscoverModel
        init(item: DulcetDiscoverItem, reader: any DulcetDiscoverReading) {
            self.item = item; _model = State(initialValue: DulcetDiscoverModel(reader: reader))
        }
        var body: some View {
            // The button is empty until the model is open, and an empty view never appears.
            ZStack { DulcetRequestButton(item: item, model: model) }.onAppear { model.open() }.onDisappear { model.close() }
        }
    }
}

/// Which of the answers are missing here, and in what order. A server that can fetch music gives one list with the likeliest
/// first, songs among the albums; from the others whatever is called exactly what was typed comes first, then albums, songs
/// and artists, each kind as it was answered.
enum DulcetSearchMissingItems {
    static let shown = 6
    /// Fewer letters say too little to ask another service about.
    static let letters = 3
    private static let kinds = ["album", "song", "artist"]

    static func items(_ publication: DulcetDiscoverPublication?, query: String) -> [DulcetDiscoverItem] {
        let typed = folded(query)
        guard let publication, !typed.isEmpty, folded(publication.query) == typed else { return [] }
        let missing = kinds.flatMap { kind in
            (publication.groups.first { $0.kind == kind }?.page?.items ?? []).filter(isMissing)
        }
        if publication.groups.count == 1 { return missing }
        return missing.filter { folded($0.title) == typed } + missing.filter { folded($0.title) != typed }
    }

    /// The answers the page already shows as albums of the server, by the album's place there.
    static func rest(_ items: [DulcetDiscoverItem], shown: Set<String>) -> [String: DulcetDiscoverItem] {
        var found: [String: DulcetDiscoverItem] = [:]
        for item in items where item.kind == "album" && item.availability.status == "partlyHeld" && item.availability.matchedTrackCount != nil {
            if let id = item.availability.libraryItems.map(\.id).first(where: shown.contains), found[id] == nil { found[id] = item }
        }
        return found
    }

    /// Nothing more is coming for this query.
    static func isSettled(_ publication: DulcetDiscoverPublication?, query: String) -> Bool {
        guard let publication, folded(publication.query) == folded(query), !publication.groups.isEmpty else { return false }
        return publication.groups.allSatisfy { !$0.loading && ($0.page != nil || $0.error != nil) }
    }

    /// The server has an artist or an album of exactly this name: most likely that is what was looked for.
    static func isAnswered(by results: [DulcetSearchResult], query: String) -> Bool {
        let typed = folded(query)
        return results.contains { $0.kind != .track && folded($0.displayTitle) == typed }
    }

    /// One of the server's own results has every word that was typed, or nearly. Without one they are only alike.
    static func isMet(by results: [DulcetSearchResult], query: String) -> Bool {
        let typed = words(query)
        return results.contains { result in
            if result.lyricLine != nil { return true }
            let has = ([result.displayTitle, result.albumTitle ?? ""] + result.credits.map(\.name)).flatMap(words)
            return typed.allSatisfy { word in has.contains { $0.hasPrefix(word) || isNear(word, $0) } }
        }
    }

    private static func words(_ text: String) -> [String] {
        folded(text).replacingOccurrences(of: "['’.]", with: "", options: .regularExpression)
            .split { !$0.isLetter && !$0.isNumber }.map(String.init)
    }

    /// A slip or two in typing.
    private static func isNear(_ typed: String, _ word: String) -> Bool {
        let slips = typed.count < 4 ? 0 : typed.count < 8 ? 1 : 2
        guard slips > 0, abs(typed.count - word.count) <= slips else { return false }
        let letters = Array(word)
        var row = Array(0...letters.count)
        for (i, letter) in typed.enumerated() {
            var next = [i + 1]
            for j in letters.indices { next.append(min(next[j] + 1, row[j + 1] + 1, row[j] + (letters[j] == letter ? 0 : 1))) }
            row = next
        }
        return row[letters.count] <= slips
    }

    static func isWorthAsking(_ query: String) -> Bool { folded(query).count >= letters }

    /// What is on the page keeps its place; what a later answer adds goes under it.
    static func inPlace(_ items: [DulcetDiscoverItem], after shown: [String]) -> [DulcetDiscoverItem] {
        let byID = Dictionary(items.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        return shown.compactMap { byID[$0] } + items.filter { !shown.contains($0.id) }
    }

    /// It was asked and could not say, but may in a moment.
    static func isBusy(_ publication: DulcetDiscoverPublication?, query: String) -> Bool {
        isSettled(publication, query: query) && publication?.groups.contains { $0.error?.retryable == true } == true
    }

    private static func isMissing(_ item: DulcetDiscoverItem) -> Bool {
        item.target != nil && ["notHeld", "partlyHeld"].contains(item.availability.status)
    }

    private static func folded(_ text: String) -> String {
        text.trimmingCharacters(in: .whitespacesAndNewlines)
            .folding(options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive], locale: nil)
    }
}

/// Music the server doesn't have. One tap asks for it.
struct DulcetSearchMissing: View {
    private let source: DulcetSearchMissingSource
    private let query: String
    private let leadsPage: Bool
    /// The server's albums on the page.
    private let shown: Set<String>
    /// Called with the answer: whether there is anything to show.
    private let onAnswer: ((Bool) -> Void)?
    @Environment(DulcetSearchRest.self) private var rest: DulcetSearchRest?
    @State private var model: DulcetDiscoverModel
    @State private var showsAll = false
    /// The query last asked, so a page that is only pausing between letters doesn't say "no results".
    @State private var asked: String?
    @State private var places: [String] = []

    /// Other services answer this, so it waits for a longer pause in typing than the server's own search. With the
    /// reader's own wait it comes to 0.6 seconds.
    private static var pause: Duration { .milliseconds(250) }
    private static var retries: Int { 4 }
    private static var betweenTries: Duration { .milliseconds(1500) }

    init(source: DulcetSearchMissingSource, query: String, leadsPage: Bool = false, shown: Set<String> = [],
         onAnswer: ((Bool) -> Void)? = nil) {
        self.source = source; self.query = query; self.leadsPage = leadsPage; self.shown = shown; self.onAnswer = onAnswer
        _model = State(initialValue: DulcetDiscoverModel(reader: source.reader))
    }

    var body: some View {
        content
            .onChange(of: DulcetSearchMissingItems.items(model.publication, query: query).map(\.id)) { _, ids in
                places = places.filter(ids.contains) + ids.filter { !places.contains($0) }
            }
            .onChange(of: inResults, initial: true) { _, items in rest?.reader = source.reader; rest?.items = items }
            .onChange(of: answer, initial: true) { _, found in if let found { onAnswer?(found) } }
            .dulcetServiceSongs()
            .onAppear { model.open() }
            .onDisappear { model.close() }
            .onChange(of: query) { _, _ in showsAll = false; places = [] }
            .task(id: query) {
                guard (try? await Task.sleep(for: Self.pause)) != nil else { return }
                model.reader.setQuery(query)
                // The catalogue these answers come from is often busy for a moment.
                for _ in 0..<Self.retries {
                    guard (try? await Task.sleep(for: Self.betweenTries)) != nil else { return }
                    if DulcetSearchMissingItems.isBusy(model.publication, query: query) { model.reader.setQuery(query) }
                }
                asked = query
            }
    }

    /// Nil while it is still asked.
    private var answer: Bool? {
        if !DulcetSearchMissingItems.items(model.publication, query: query).isEmpty { return true }
        return DulcetSearchMissingItems.isSettled(model.publication, query: query) && !DulcetSearchMissingItems.isBusy(model.publication, query: query) ? false : nil
    }

    private var inResults: [String: DulcetDiscoverItem] {
        rest == nil ? [:] : DulcetSearchMissingItems.rest(DulcetSearchMissingItems.items(model.publication, query: query), shown: shown)
    }

    @ViewBuilder private var content: some View {
        let above = Set(inResults.values.map(\.id))
        let items = DulcetSearchMissingItems.inPlace(DulcetSearchMissingItems.items(model.publication, query: query), after: places)
            .filter { !above.contains($0.id) }
        let busy = DulcetSearchMissingItems.isBusy(model.publication, query: query)
        // A busy answer is final only after the last try.
        let isSettled = DulcetSearchMissingItems.isSettled(model.publication, query: query) && (!busy || asked == query)
        let failed = isSettled && items.isEmpty && model.publication?.groups.contains { $0.error != nil } == true
        if leadsPage {
            if !items.isEmpty {
                ScrollView { section(items).padding(.vertical, DulcetSpacing.lg) }
#if os(macOS)
                    .contentMargins(.horizontal, DulcetSpacing.lg, for: .scrollContent)
#else
                    .scrollDismissesKeyboard(.immediately)
#endif
            } else if isSettled {
                ContentUnavailableView {
                    Label(failed ? DulcetStrings.searchElsewhereFailed : DulcetStrings.searchEmptyTitle, systemImage: "magnifyingglass")
                } actions: {
                    if failed { retry }
                }
            } else {
                ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        } else if !items.isEmpty {
            section(items)
        } else if failed {
            HStack(spacing: DulcetSpacing.sm) {
                Text(DulcetStrings.searchElsewhereFailed).dulcetForeground(.secondaryTextOnWindow)
                retry
            }
            .frame(maxWidth: .infinity, minHeight: DulcetMetrics.minimumTouchTarget, alignment: .leading)
        } else if !isSettled {
            ProgressView().frame(maxWidth: .infinity, minHeight: DulcetMetrics.minimumTouchTarget)
        }
    }

    private var retry: some View {
        Button(DulcetStrings.tryAgain) { model.reader.setQuery(query) }.accessibilityIdentifier("dulcet.search.elsewhere.retry")
    }

    private func section(_ items: [DulcetDiscoverItem]) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            Text(DulcetStrings.searchNotOnServer)
                .font(.title2.bold())
                .accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("dulcet.search.missing")
            LazyVGrid(columns: Self.columns,
                      alignment: .leading, spacing: 0) {
                ForEach(showsAll ? items : Array(items.prefix(DulcetSearchMissingItems.shown)), id: \.id) { item in
                    DulcetSearchMissingRow(item: item, model: model, openPage: source.open) { source.open(DulcetDiscoverDestination(item: item)) }
                }
            }
            if !showsAll, items.count > DulcetSearchMissingItems.shown {
                Button(DulcetStrings.searchShowMore) { showsAll = true }
                    .buttonStyle(.borderless)
                    .dulcetForeground(.accentTextOnWindow)
                    .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                    .accessibilityIdentifier("dulcet.search.missing.more")
            }
            if let error = model.mutationError, error.code != "cancelled" {
                Text(DulcetStrings.discoverNotSaved).font(.callout).dulcetForeground(.secondaryTextOnWindow)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .dulcetForeground(.primaryTextOnWindow)
    }

    /// As wide as the results around them: columns on the Mac, whole rows on iPhone and iPad.
    private static var columns: [GridItem] {
#if os(macOS)
        [GridItem(.adaptive(minimum: columnWidth), spacing: DulcetSpacing.lg, alignment: .top)]
#else
        [GridItem(.flexible(), alignment: .top)]
#endif
    }

    private static var columnWidth: CGFloat { 300 }
}

/// Something from outside the server's library: what it is, and the button that asks for it.
struct DulcetSearchMissingRow: View {
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let item: DulcetDiscoverItem
    let model: DulcetDiscoverModel
    /// The artist whose page this row stands on; its rows don't repeat the name.
    let artistPage: String?
    let open: () -> Void
    /// Opens another page from the row's menu.
    let openPage: ((DulcetDiscoverDestination) -> Void)?
    private var metrics = DulcetSongRowMetrics()

    init(item: DulcetDiscoverItem, model: DulcetDiscoverModel, artistPage: String? = nil,
         openPage: ((DulcetDiscoverDestination) -> Void)? = nil, open: @escaping () -> Void) {
        self.item = item; self.model = model; self.artistPage = artistPage; self.openPage = openPage; self.open = open
    }

    /// Set where a tap plays the song from the person's streaming service.
    private var service: DulcetServiceSongs? { item.kind == "song" ? store?.serviceSongs : nil }

    private func tap() {
        guard let store, service != nil else { return open() }
        store.playOutside([DulcetOutsideSong(item: item)], sourceKind: .search, name: DulcetStrings.search) { open() }
    }

    /// Where a tap led before it played.
    @ViewBuilder private var pages: some View {
        if service != nil {
            Button(DulcetStrings.goToAlbum, systemImage: "square.stack", action: open)
            if let artist = item.artistItem {
                Button(DulcetStrings.goToArtist, systemImage: "music.mic") { store?.openDiscoverLibrary(artist) }
            } else if let target = item.artistTarget, let name = item.artist, let openPage {
                Button(DulcetStrings.goToArtist, systemImage: "music.mic") {
                    openPage(.artist(mbid: target.mbid, known: .init(id: target.mbid, kind: "artist", target: target, title: name,
                                                                     availability: .init(status: "unknown", completeness: "unknown"))))
                }
            }
        }
    }

    private var kind: String {
        switch item.kind {
        case "artist": DulcetStrings.artist
        case "song": DulcetStrings.track
        default: DulcetStrings.album
        }
    }

    private var detail: String {
        let presentation = DulcetDiscoverItemPresentation(item: item)
        let held = ["held", "partlyHeld"].contains(item.availability.status) ? presentation.availabilityText : nil
        let year = DulcetReleaseDatePresentation.year(item.year, originalReleaseDate: item.releaseDate)?
            .formatted(.number.grouping(.never))
        if let artistPage {
            return [item.artist == artistPage ? nil : item.artist, year, held].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ")
        }
        return DulcetStrings.searchResultSubtitle(
            kind: kind, detail: [item.artist, held ?? year].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · "))
    }

    var body: some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs))
            : AnyLayout(HStackLayout(spacing: DulcetSpacing.xs))
        layout {
            Button(action: tap) {
                HStack(spacing: DulcetSpacing.xs) {
                    DulcetDiscoverArtworkView(reader: model.reader, artworkId: item.artworkId, size: metrics.artworkSize,
                                              shape: item.kind == "artist" ? .circle : .rounded, title: item.title)
                        .overlay {
                            DulcetOutsideSongMark(isPlaying: service?.track(item).map { store?.isNowPlaying($0) == true } == true,
                                                  isLooking: service?.looking == item.id, size: metrics.artworkSize)
                        }
                    VStack(alignment: .leading, spacing: 0) {
                        Text(verbatim: item.title)
                            .font(DulcetSongRowMetrics.coverRowTitleFont)
                            .dulcetForeground(.primaryTextOnWindow)
                        Text(verbatim: detail)
                            .font(DulcetSongRowMetrics.coverRowDetailFont)
                            .dulcetForeground(.secondaryTextOnWindow)
                    }
                    .lineLimit(dynamicTypeSize >= .xxLarge ? nil : 1)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(DulcetStrings.readerRowAccessibility(item.title, detail))
            .accessibilityIdentifier("discover.item.\(item.id)")
            DulcetRequestButton(item: item, model: model, source: artistPage == nil ? nil : .init(type: "artist", id: item.id))
        }
        .modifier(DulcetSongRowHeight(artwork: true))
        .contextMenu { pages }
    }
}
#endif
