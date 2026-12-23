#if os(iOS) || os(macOS)
import SwiftUI

/// Where Search looks for music the server doesn't have, and what opens one of its pages.
struct DulcetSearchMissingSource {
    let reader: any DulcetDiscoverReading
    let open: (DulcetDiscoverDestination) -> Void
}

/// Which of the answers are missing here, and in what order: whatever is called exactly what was typed
/// first, then albums, songs and artists, each kind as it was answered.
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
        return missing.filter { folded($0.title) == typed } + missing.filter { folded($0.title) != typed }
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

    init(source: DulcetSearchMissingSource, query: String, leadsPage: Bool = false) {
        self.source = source; self.query = query; self.leadsPage = leadsPage
        _model = State(initialValue: DulcetDiscoverModel(reader: source.reader))
    }

    var body: some View {
        content
            .onChange(of: DulcetSearchMissingItems.items(model.publication, query: query).map(\.id)) { _, ids in
                places = places.filter(ids.contains) + ids.filter { !places.contains($0) }
            }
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

    @ViewBuilder private var content: some View {
        let items = DulcetSearchMissingItems.inPlace(DulcetSearchMissingItems.items(model.publication, query: query), after: places)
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
                    .scrollDismissesKeyboard(.interactively)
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
            LazyVGrid(columns: [GridItem(.adaptive(minimum: Self.columnWidth), spacing: DulcetSpacing.lg, alignment: .top)],
                      alignment: .leading, spacing: 0) {
                ForEach(showsAll ? items : Array(items.prefix(DulcetSearchMissingItems.shown)), id: \.id) { item in
                    DulcetSearchMissingRow(item: item, model: model) { source.open(DulcetDiscoverDestination(item: item)) }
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

    private static var columnWidth: CGFloat { 300 }
}

private struct DulcetSearchMissingRow: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let item: DulcetDiscoverItem
    let model: DulcetDiscoverModel
    let open: () -> Void
    private var metrics = DulcetSongRowMetrics()

    init(item: DulcetDiscoverItem, model: DulcetDiscoverModel, open: @escaping () -> Void) {
        self.item = item; self.model = model; self.open = open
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
        let held = item.availability.status == "partlyHeld" ? presentation.availabilityText : nil
        let year = DulcetReleaseDatePresentation.year(item.year, originalReleaseDate: item.releaseDate)?
            .formatted(.number.grouping(.never))
        return DulcetStrings.searchResultSubtitle(
            kind: kind, detail: [item.artist, held ?? year].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · "))
    }

    var body: some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs))
            : AnyLayout(HStackLayout(spacing: DulcetSpacing.xs))
        layout {
            Button(action: open) {
                HStack(spacing: DulcetSpacing.xs) {
                    DulcetDiscoverArtworkView(reader: model.reader, artworkId: item.artworkId, size: metrics.artworkSize,
                                              shape: item.kind == "artist" ? .circle : .rounded, title: item.title)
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
            DulcetRequestButton(item: item, model: model)
        }
        .modifier(DulcetSongRowHeight(artwork: true))
    }
}

/// Asks for music the server doesn't have, and then says what became of it.
struct DulcetRequestButton: View {
    let item: DulcetDiscoverItem
    let model: DulcetDiscoverModel

    var body: some View {
        if let row = model.row(for: item) {
            Menu {
                Button(DulcetStrings.discoverRemoveWish, systemImage: "xmark", role: .destructive) { model.remove(row.key) }
                    .disabled(model.publication?.access.canRemoveWish != true)
            } label: {
                Label(DulcetWishlistRowPresentation(row: row).stateTitle, systemImage: row.wish?.state == "unavailable" ? "xmark" : "checkmark")
                    .labelStyle(.titleAndIcon)
                    .font(.subheadline)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                    .contentShape(Rectangle())
            }
            .menuStyle(.button)
            .menuIndicator(.hidden)
            .buttonStyle(.plain)
            .fixedSize()
            .accessibilityIdentifier("dulcet.request.\(item.id)")
        } else if DulcetDiscoverItemPresentation(item: item).canWish, model.publication?.access.canAddWish == true {
            Button(DulcetStrings.discoverAddWish) {
                DulcetHaptic.library.play()
                model.add(item, source: .init(type: "search", id: item.id))
            }
            .font(.subheadline.weight(.semibold))
            .buttonStyle(.borderedProminent)
            .buttonBorderShape(.capsule)
            .fixedSize()
            .frame(minHeight: DulcetMetrics.minimumTouchTarget)
            .accessibilityLabel(DulcetStrings.readerRowAccessibility(DulcetStrings.discoverAddWish, item.title))
            .accessibilityIdentifier("dulcet.request.\(item.id)")
        }
    }
}
#endif
