#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

private extension DulcetSearchResult {
    var spokenSubtitle: String {
        guard let lyricLine else { return subtitle }
        return [subtitle, lyricLine].filter { !$0.isEmpty }.joined(separator: ", ")
    }
}

struct DulcetSearchLyric: View {
    @Environment(\.dynamicTypeSize) private var size
    let line: AttributedString

    init?(_ result: DulcetSearchResult, query: String) {
        guard let lyric = result.lyricLine else { return nil }
        var text = AttributedString(lyric)
        // The server supplies plain text, including for approximate matches. Only
        // emphasize whole words we can actually find in the query.
        func key(_ word: Substring) -> String {
            String(word).folding(options: [.caseInsensitive, .diacriticInsensitive], locale: .current)
        }
        let separator: (Character) -> Bool = { !$0.isLetter && !$0.isNumber }
        let words = Set(query.split(whereSeparator: separator).map(key))
        for word in lyric.split(whereSeparator: separator) where words.contains(key(word)) {
            if let range = Range(word.startIndex..<word.endIndex, in: text) {
                text[range].inlinePresentationIntent = .stronglyEmphasized
            }
        }
        line = AttributedString(DulcetStrings.lyrics + ": “") + text + AttributedString("”")
    }

    var body: some View {
        Text(line)
            .font(.caption)
            .dulcetForeground(.secondaryTextOnWindow)
#if os(tvOS)
            .lineLimit(size.isAccessibilitySize ? nil : 4)
#else
            .lineLimit(size.isAccessibilitySize ? nil : 2)
#endif
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityHidden(true)
    }
}

struct DulcetSearchView: View {
    @Environment(\.dulcetShellSearchField) private var shellSearchField
#if os(iOS)
    @FocusState private var searchFieldFocused: Bool
#endif
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
#if os(iOS)
    @Environment(\.isSearching) private var isSearching
#endif
    @State private var selectedGroup: DulcetSearchResultKind?
#if os(tvOS)
    @FocusState private var tvFocusedGroup: DulcetSearchResultKind?
#endif
    var recentSearches: [String] = []
    var onRememberSearch: (String) -> Void = { _ in }
    var onClearRecentSearches: () -> Void = {}
    /// Something found was opened or played.
    var onOpened: (DulcetReaderItemKind, String) -> Void = { _, _ in }
    /// Opens again what was opened from Search before.
    var onOpenAgain: (DulcetReaderItem) -> Void = { _ in }
    let snapshot: DulcetSnapshot
    @Binding var searchQuery: String
    let onLoadMore: (DulcetSearchResultKind) -> Void
    let onRetry: () -> Void
    let onActivateResult: (DulcetSearchResult.ID) -> Void
    /// A search command asked for the field's focus; `onFocusRequestHandled` clears the request.
    var focusRequested = false
    var onFocusRequestHandled: () -> Void = {}
    /// The reader's search, when the reader draws this screen (§16.15): rows from the first
    /// character, labelled with where they came from.
    var reader: DulcetReaderSearchContent?
    /// The genres are the server's, so they don't stand under My Library.
    var offersGenres = true
#if os(iOS) || os(macOS)
    /// Where to look for music the server doesn't have, once it has answered.
    var missing: DulcetSearchMissingSource?
    @State private var rest = DulcetSearchRest()
    /// The server keeps a My Library: every song and album says whether it is there, and a tap changes it.
    var offersAdd = false
    /// Where these results are from, when that is not the library that was chosen.
    var heading: String?
    /// The words for which the person went on to the last result.
    @State private var wentToEnd: String?
#if os(iOS) || os(macOS)
    /// For which words the music the server doesn't have goes first, or was too slow to.
    @State private var decided: (query: String, leads: Bool)?
#endif
#endif

    private enum Phase {
        case idle
        case loading(String)
        case results
        case empty
        case error
        /// The reader's server search failed and nothing on this device matches (§16.15).
        case readerFailed(DulcetReaderErrorKind)
        /// Offline, and nothing this device has seen matches.
        case readerOffline(DulcetReaderSeenCounts?)
    }

    /// The library's playlists, which the server's search leaves out, by the words typed.
    @State private var playlists: [DulcetReaderItem] = []
    private var foundPlaylists: [DulcetReaderItem] {
        let typed = DulcetMacTypedWords(searchQuery)
        return typed.findBeginnings(in: playlists)
    }

    private var phase: Phase {
        if case .empty = searchPhase, !foundPlaylists.isEmpty { return .results }
        return searchPhase
    }

    private var searchPhase: Phase {
        guard let reader else {
            return switch snapshot.state {
            case .searchLoading: .loading(DulcetStrings.searchLoading)
            case .searchResults: .results
            case .searchEmpty: .empty
            case .searchError: .error
            default: .idle
            }
        }
        return switch reader.presentation {
        case .idle: .idle
        case .waiting: .loading(DulcetStrings.searchLoading)
        case .checkingDevice: .loading(DulcetStrings.readerSearchCheckingDevice)
        case .rows: .results
        case .noMatches: .empty
        case let .failed(kind): .readerFailed(kind)
        case let .offlineNoMatches(seen): .readerOffline(seen)
        }
    }

    private var allResults: [DulcetSearchResult] {
        reader.map { $0.publication?.rankedResults ?? [] } ?? snapshot.searchResults
    }

    private let groupKinds: [DulcetSearchResultKind] = [.artist, .album, .track]

    private var results: [DulcetSearchResult] {
#if os(iOS)
        if let selectedGroup { return allResults.filter { $0.kind == selectedGroup } }
        return reader?.publication?.mixedResults ?? allResults
#else
        return groupKinds.filter { selectedGroup == nil || selectedGroup == $0 }.flatMap { kind in
            let rows = allResults.filter { $0.kind == kind }
#if os(macOS)
            let shown = DulcetMacSearchMetrics.shownPerKind
#else
            let shown = Self.tvShownPerKind
#endif
            return selectedGroup == nil ? Array(rows.prefix(shown)) : rows
        }
#endif
    }

    private func groupTitle(_ kind: DulcetSearchResultKind) -> String {
        switch kind {
        case .artist: DulcetStrings.readerArtists
        case .album: DulcetStrings.readerAlbums
        case .track: DulcetStrings.readerSongs
        }
    }

    private func readerRow(_ id: DulcetSearchResult.ID) -> DulcetReaderSearchRow? {
        reader?.publication?.rowsByID[id]
    }

    private func marksOnDevice(_ row: DulcetReaderSearchRow?) -> Bool {
        guard let row else { return false }
        return reader?.publication?.marksOnDevice(row) == true
    }

    private func activate(_ id: DulcetSearchResult.ID) {
        onRememberSearch(searchQuery)
        if let reader, let row = readerRow(id) {
            remember(row)
#if os(iOS) || os(macOS)
            // An album with songs missing opens whole, with those to ask for.
            if row.result.kind == .album, let missing, let item = rest.items[id.rawID] {
                missing.open(DulcetDiscoverDestination(item: item))
                return
            }
#endif
            reader.onActivate(row)
        } else {
            onActivateResult(id)
#if os(iOS)
            store.dismissSearchKeyboard()
#endif
        }
    }

    /// The core's best match and what it ranks after it, whatever kinds match.
    private var listedMatches: [DulcetSearchResult] {
        guard let publication = reader?.publication else { return [] }
        return [publication.topResult?.result].compactMap { $0 } + publication.mixedResults
    }

#if os(tvOS) || os(macOS)
    /// The best matches, when more than one kind matches: with only one, its own section says the same.
    private var bestMatches: [DulcetSearchResult] {
        Set(allResults.map(\.kind)).count > 1 ? listedMatches : []
    }
#endif

#if os(iOS) || os(macOS)
    private var offeredWords: [DulcetSearchWords] { DulcetSearchWords.offered(for: searchQuery, in: listedMatches) }

    /// One of the offered words was picked.
    private func search(for words: String) {
        searchQuery = words
        store.finishTypingSearch()
#if os(iOS)
        store.dismissSearchKeyboard()
#endif
    }
#endif

    private func remember(_ row: DulcetReaderSearchRow) {
        let kind: DulcetReaderItemKind = switch row.result.kind {
        case .track: .track
        case .album: .album
        case .artist: .artist
        }
        onOpened(kind, row.id.rawID)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
#if os(iOS)
            if !shellSearchField {
                fallbackSearchField
            }
#endif

            searchContent
                .frame(maxWidth: .infinity, maxHeight: .infinity)
#if os(iOS) || os(macOS)
                .environment(rest)
                .onChange(of: searchQuery) { _, _ in rest.items = [:] }
#endif
#if os(tvOS)
                // Results run off the bottom of the screen, as a shelf runs off its side, rather
                // than being cut along a line short of it through whatever heading is passing.
                .ignoresSafeArea(edges: .bottom)
#endif
        }
#if os(iOS)
        // Open at the bottom: results scroll under the player and the tab bar and fade with the
        // system's edge effect, rather than stopping along a hard line above them.
        .padding(.top, DulcetSpacing.lg)
        .dulcetContentMarginPadding()
#endif
        .background(Color.dulcetWindow)
#if !os(macOS)
        .dulcetForeground(.primaryTextOnWindow)
#endif
        .dulcetNavigationTitle(DulcetStrings.search)
        .onChange(of: searchQuery) { _, _ in selectedGroup = nil }
#if os(iOS)
        // A result was used: this page's own field (compact accessibility layouts) lets go of the
        // keyboard too. The system field is released by the shell, which owns its focus.
        .onChange(of: store.searchKeyboardDismissals) { _, _ in searchFieldFocused = false }
#endif
#if os(macOS)
        .modifier(DulcetMacSearchList(
            words: offeredWords,
            results: listedMatches, text: searchQuery, search: search, open: activate))
        // A page opened from a result was worth remembering, however it was opened.
        .onChange(of: store.readerPath.count) { before, now in
            guard before == 0, now > 0, !allResults.isEmpty || !foundPlaylists.isEmpty else { return }
            onRememberSearch(searchQuery)
            switch store.readerPath.last {
            case let .album(id): onOpened(.album, id.rawID)
            case let .artist(id): onOpened(.artist, id.rawID)
            case let .playlist(id): onOpened(.playlist, id.rawID)
            default: break
            }
        }
#endif
        .background {
            if reader != nil {
                DulcetReaderScreen(query: .playlists) { model in
                    Color.clear.onChange(of: model.window?.items, initial: true) { _, items in playlists = items ?? [] }
                }
            }
        }
    }

#if os(iOS)
    // Compact accessibility layouts and older shells keep the field in the page.
    private var fallbackSearchField: some View {
        HStack(spacing: DulcetSpacing.xxs) {
            Image(systemName: "magnifyingglass")
                .font(.callout)
                .dulcetForeground(.secondaryTextOnControl)
                .accessibilityHidden(true)
                .padding(.leading, DulcetSpacing.sm)
            TextField(DulcetStrings.searchPrompt, text: $searchQuery,
                      prompt: Text(DulcetStrings.searchPrompt).dulcetPromptForeground(.secondaryTextOnControl))
                .textFieldStyle(.plain)
                .dulcetForeground(.primaryTextOnControl)
                .focused($searchFieldFocused)
                .submitLabel(.search)
                .onSubmit {
                    store.finishTypingSearch()
                    searchFieldFocused = false
                }
                .onAppear(perform: takeRequestedFocus)
                .onChange(of: focusRequested) { _, _ in takeRequestedFocus() }
                .accessibilityLabel(DulcetStrings.searchPrompt)
                .accessibilityIdentifier("dulcet.search.field")
            if !searchQuery.isEmpty {
                Button {
                    searchQuery = ""
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .dulcetForeground(.secondaryTextOnControl)
                        .frame(minWidth: DulcetMetrics.minimumTouchTarget, minHeight: DulcetMetrics.minimumTouchTarget)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(DulcetStrings.searchClearQuery)
                .accessibilityShowsLargeContentViewer()
                .accessibilityIdentifier("dulcet.search.clearQuery")
            }
        }
        .padding(.trailing, searchQuery.isEmpty ? DulcetSpacing.sm : 0)
        .frame(minHeight: DulcetMetrics.minimumTouchTarget)
        .background(Color.dulcetControl, in: Capsule())
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    }
#endif

#if os(iOS)
    private func takeRequestedFocus() {
        guard focusRequested else { return }
        searchFieldFocused = true
        onFocusRequestHandled()
    }
#endif

    @ViewBuilder
    private var searchContent: some View {
        switch phase {
        case let .loading(message):
            VStack(spacing: DulcetSpacing.sm) {
                ProgressView()
                Text(message)
                    .dulcetForeground(.secondaryTextOnWindow)
            }
        case .results:
            resultsTable
        case .empty:
#if os(iOS) || os(macOS)
            if let missing, asksElsewhere {
                DulcetSearchMissing(source: missing, query: searchQuery, leadsPage: true)
            } else {
                nothingFound
            }
#else
            nothingFound
#endif
        case .error:
            searchMessage(
                symbol: "exclamationmark.magnifyingglass",
                title: DulcetStrings.searchErrorTitle,
                body: DulcetStrings.searchErrorBody,
                retry: true
            )
        case let .readerFailed(kind) where !kind.isTransportFailure && store.readerConnectionIndicator() == nil:
            // A failure is never drawn as "no matches": the server was not heard from.
            searchMessage(
                symbol: "exclamationmark.magnifyingglass",
                title: DulcetStrings.searchErrorTitle,
                body: DulcetStrings.readerSearchFailedBody(DulcetStrings.readerErrorPhrase(kind)),
                retry: true,
                identifier: "dulcet.search.failed"
            )
        case .readerOffline, .readerFailed:
            DulcetStateMessage(symbol: "magnifyingglass", title: DulcetStrings.readerSearchOfflineEmptyTitle)
        case .idle:
            if reader == nil {
                idleMessage
            } else {
                DulcetSearchStart(isTyping: isTyping, offersGenres: offersGenres, hasWords: !recentSearches.isEmpty, onOpen: onOpenAgain,
                                  onClear: onClearRecentSearches, words: { recentWords }) {
                    ContentUnavailableView(offersGenres ? DulcetStrings.searchIdleTitle : DulcetStrings.searchMyLibraryTitle,
                                           systemImage: "magnifyingglass")
                }
            }
        }
    }

    private var nothingFound: some View {
        searchMessage(symbol: "magnifyingglass", title: DulcetStrings.searchEmptyTitle, body: DulcetStrings.searchEmptyBody)
    }

#if os(iOS) || os(macOS)
    @ViewBuilder private var missingMusic: some View {
        if let missing, selectedGroup == nil, asksElsewhere {
            DulcetSearchMissing(source: missing, query: searchQuery, shown: Set(allResults.filter { $0.kind == .album }.map(\.id.rawID))) { found in
                if missingPlace == .awaited { decided = (searchQuery, found) }
            }
            .task(id: missingPlace == .awaited ? searchQuery : nil) {
                guard missingPlace == .awaited, (try? await Task.sleep(for: Self.patience)) != nil else { return }
                decided = (searchQuery, false)
            }
        }
    }

    /// The server's own results lead. When they are only alike to what was typed, they wait a moment, so what is really
    /// called that goes above them and nothing moves under a finger.
    private enum MissingPlace { case below, awaited, above }
    private static var patience: Duration { .seconds(3) }
    private var missingPlace: MissingPlace {
        guard missing != nil, selectedGroup == nil, asksElsewhere || isStillAsking, !allResults.isEmpty,
              !DulcetSearchMissingItems.isMet(by: allResults, query: searchQuery) else { return .below }
        guard let decided, decided.query == searchQuery else { return .awaited }
        return decided.leads ? .above : .below
    }

    /// This device answered and the server hasn't yet: what is only alike doesn't come up just to make way again.
    private var isStillAsking: Bool {
        guard let publication = reader?.publication, reader?.isHeldOver == false else { return false }
        return publication.scope == .deviceWhileServerPending && publication.serverPending && DulcetSearchMissingItems.isWorthAsking(searchQuery)
    }

    private var hasServerAnswer: Bool { reader?.publication?.scope == .serverAndDevice && reader?.isHeldOver == false }

    /// The server has answered, and it isn't plainly what was looked for. Going on to the end says it wasn't.
    private var asksElsewhere: Bool {
        hasServerAnswer && DulcetSearchMissingItems.isWorthAsking(searchQuery)
            && (wentToEnd == searchQuery || !DulcetSearchMissingItems.isAnswered(by: allResults, query: searchQuery))
    }

    @ViewBuilder private var pageHeading: some View {
        if let heading {
            Text(heading).font(.title2.bold())
#if os(iOS)
                .padding(.top, DulcetSpacing.md)
                .padding(.bottom, DulcetSpacing.xs)
#endif
                .accessibilityAddTraits(.isHeader).accessibilityIdentifier("dulcet.search.from")
        }
    }

    private func addTarget(_ row: DulcetReaderSearchRow?) -> DulcetFavouriteTarget? {
        offersAdd ? row?.favouriteTarget : nil
    }
#endif

#if os(iOS)
    private var isTyping: Bool { isSearching || searchFieldFocused }
#else
    private var isTyping: Bool { false }
#endif

#if !os(iOS)
    private var recentWords: some View { EmptyView() }
#else
    private var recentWords: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                recentSearchesHeader
                    .padding(.bottom, dynamicTypeSize.isAccessibilitySize ? DulcetSpacing.xs : 0)
                ForEach(recentSearches, id: \.self) { query in
                    Button { searchQuery = query } label: {
                        Label(query, systemImage: "clock.arrow.circlepath")
                            .frame(maxWidth: .infinity, minHeight: DulcetMetrics.minimumTouchTarget, alignment: .leading)
                            .contentShape(Rectangle())
                    }
                    .dulcetRowButtonStyle()
                    .accessibilityIdentifier("dulcet.search.recent.\(query)")
                }
            }
        }
    }
#endif

    private var idleMessage: some View {
        searchMessage(
            symbol: "magnifyingglass",
            title: DulcetStrings.searchIdleTitle,
            body: reader == nil ? DulcetStrings.searchIdleBody : DulcetStrings.readerSearchIdleBody
        )
    }

#if os(iOS)
    @ViewBuilder
    private var recentSearchesHeader: some View {
        if dynamicTypeSize.isAccessibilitySize {
            stackedRecentSearchesHeader
        } else {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: DulcetSpacing.sm) {
                    recentSearchesTitle.fixedSize()
                    Spacer(minLength: 0)
                    clearRecentSearchesButton.fixedSize()
                }
                stackedRecentSearchesHeader
            }
        }
    }

    private var stackedRecentSearchesHeader: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            recentSearchesTitle
            clearRecentSearchesButton
        }
    }

    private var recentSearchesTitle: some View {
        Text(DulcetStrings.searchRecentTitle)
            .font(.title2.weight(.semibold))
            .accessibilityAddTraits(.isHeader)
    }

    private var clearRecentSearchesButton: some View {
        Button(DulcetStrings.searchRecentClear, action: onClearRecentSearches)
            .dulcetForeground(.accentTextOnWindow)
            .accessibilityIdentifier("dulcet.search.recents.clear")
    }
#endif

#if os(tvOS)
    private static let tvShownPerKind = 12

    /// Results as tvOS Music draws them: the best matches first, then a plain heading per kind, each over a
    /// shelf of focusable artwork that runs off the screen edge. `rank` stays the row's place in `results`.
    private var resultsTable: some View {
        ScrollView {
            // Tight enough that the first row under a second heading shows on the first screen.
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                if selectedGroup == nil, !bestMatches.isEmpty {
                    tvHeading(DulcetStrings.searchTopResults)
                    tvShelf {
                        ForEach(Array(bestMatches.prefix(Self.tvShownPerKind).enumerated()), id: \.element.id) { place, result in
                            resultTile(result, identifier: "dulcet.search.best.\(place)", namesKind: true)
                        }
                    }
                }
                ForEach(groupKinds, id: \.rawValue) { kind in
                    let ranked = Array(results.enumerated()).filter { $0.element.kind == kind }
                    if !ranked.isEmpty {
                        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                            DulcetShelfHeader(title: groupTitle(kind), identifier: "dulcet.search.group.\(kind.rawValue)",
                                              isOpen: selectedGroup == kind) {
                                selectedGroup = selectedGroup == nil ? kind : nil
                            }
                            .focused($tvFocusedGroup, equals: kind)
                            if selectedGroup == nil {
                                tvShelf {
                                    ForEach(ranked, id: \.element.id) { rank, result in
                                        resultTile(result, identifier: "dulcet.search.result.\(rank)")
                                    }
                                }
                            } else {
                                LazyVGrid(columns: Array(repeating: GridItem(.fixed(Self.tvTileWidth), spacing: DulcetSpacing.lg, alignment: .topLeading),
                                                         count: Self.tvTilesAcross), alignment: .leading, spacing: DulcetSpacing.lg) {
                                    ForEach(ranked, id: \.element.id) { rank, result in
                                        resultTile(result, identifier: "dulcet.search.result.\(rank)")
                                    }
                                }
                                .padding(.top, DulcetSpacing.md)
                                .focusSection()
                            }
                        }
                    }
                }
                if selectedGroup == nil, !foundPlaylists.isEmpty {
                    tvHeading(DulcetStrings.readerPlaylists)
                    tvShelf {
                        ForEach(foundPlaylists) { DulcetReaderTile(item: $0, width: Self.tvTileWidth) }
                    }
                }
                loadMoreRow
            }
            // The page's side inset lives inside the scroll view, so a shelf can reach past it.
            .padding(.horizontal, DulcetSpacing.lg)
            .padding(.bottom, DulcetSpacing.lg)
        }
        // Back from every artist is all results again, on the heading that led there.
        .onExitCommand(perform: selectedGroup.map { kind in { selectedGroup = nil; tvFocusedGroup = kind } })
    }

    /// Several shelves share the screen here.
    private static let tvTileWidth: CGFloat = 260
    private static let tvTilesAcross = 5

    private func tvHeading(_ title: String) -> some View {
        Text(title).font(.title3.weight(.semibold)).accessibilityAddTraits(.isHeader)
    }

    private func tvShelf(@ViewBuilder tiles: () -> some View) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            LazyHStack(alignment: .top, spacing: DulcetSpacing.lg, content: tiles)
                .padding(.top, DulcetSpacing.md)
                .padding(.bottom, DulcetSpacing.xs)
        }
        .modifier(DulcetEdgeToEdgeShelf(inset: DulcetSpacing.lg))
        .focusSection()
    }

    private func resultTile(_ result: DulcetSearchResult, identifier: String, namesKind: Bool = false) -> some View {
        let line = namesKind ? DulcetStrings.searchResultSubtitle(kind: result.kind.displayTitle, detail: result.subtitle) : result.subtitle
        let row = readerRow(result.id)
        let muted = row?.isUnavailableOffline == true
        let readerItem = DulcetReaderItem(found: result, row: row)
        let route: DulcetReaderRoute? = switch result.kind {
        case .album: .album(result.id)
        case .artist: .artist(result.id)
        case .track: nil
        }
        return Button {
            activate(result.id)
        } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                DulcetArtworkView(artwork: result.artwork, size: Self.tvTileWidth, muted: muted, role: result.kind == .artist ? .artist : .cover)
                    .clipShape(result.kind == .artist
                        ? AnyShape(Circle())
                        : AnyShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: Self.tvTileWidth), style: .continuous)))
                    .dulcetTVArtworkFocusEffect(circular: result.kind == .artist)
                VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                    Text(result.displayTitle)
                        .font(.subheadline.weight(.medium))
                        .dulcetForeground(.primaryTextOnWindow)
                        .lineLimit(1)
                    if !line.isEmpty {
                        Text(line)
                            .font(.caption)
                            .dulcetForeground(.secondaryTextOnWindow)
                            .lineLimit(1)
                    }
                    DulcetSearchLyric(result, query: searchQuery)
                    if muted {
                        Text(DulcetStrings.readerNotAvailableOffline)
                            .font(.caption2.weight(.medium))
                            .dulcetForeground(.secondaryTextOnWindow)
                            .lineLimit(1)
                    }
                }
                .dulcetTVClearsLiftedArtwork(width: Self.tvTileWidth)
            }
            .frame(width: Self.tvTileWidth, alignment: .leading)
        }
        .dulcetMediaButtonStyle(hover: .lift, circular: result.kind == .artist)
        .dulcetTakesFocusOnReturn(to: route)
        .modifier(DulcetTVSearchTileActions(result: result, readerItem: readerItem, readerRow: row) {
            activate(result.id)
        })
        .accessibilityIdentifier(identifier)
        .accessibilityLabel(DulcetStrings.searchResultAccessibility(
            title: result.displayTitle,
            subtitle: result.spokenSubtitle,
            kind: result.kind.displayTitle
        ))
    }

    private struct DulcetTVSearchTileActions: ViewModifier {
        let result: DulcetSearchResult
        let readerItem: DulcetReaderItem?
        let readerRow: DulcetReaderSearchRow?
        let activate: () -> Void

        @ViewBuilder func body(content: Content) -> some View {
            if let readerItem {
                content
                    .dulcetTVPlaysOnPlayPause(readerItem)
                    .dulcetReaderItemContextMenu(readerItem)
            } else {
                content
                    .modifier(DulcetTVPlayKey(target: .song(result.id), play: activate))
                    .contextMenu {
                        DulcetSearchResultMenuItems(result: result, readerRow: readerRow, onActivate: activate)
                    }
            }
        }
    }
#elseif os(macOS)
    /// What was found as Music shows it: the best matches on plates, then artists, albums and songs, each
    /// drawn as everywhere else in the app. The page is a column of sections, so one more goes on top.
    private var resultsTable: some View {
        GeometryReader { geometry in
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
            let width = geometry.size.width - inset * 2
            ScrollView {
                VStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                    pageHeading
                    if let selectedGroup {
                        everyMatch(selectedGroup, width: width)
                    } else {
                        let place = missingPlace
                        if place != .below {
                            // The artist is here even when what was typed isn't, so the page isn't empty while the rest waits.
                            matches(.artist, width: width, inset: inset)
                            missingMusic
                        }
                        if place != .awaited {
                            if !bestMatches.isEmpty { bestMatchCards(width: width) }
                            if place == .below { matches(.artist, width: width, inset: inset) }
                            matches(.album, width: width, inset: inset)
                            if !foundPlaylists.isEmpty {
                                section(DulcetStrings.readerPlaylists) {
                                    shelf(inset: inset) {
                                        ForEach(foundPlaylists) { DulcetReaderTile(item: $0, width: DulcetMacSearchMetrics.albumWidth) }
                                    }
                                }
                            }
                            matches(.track, width: width, inset: inset)
                        }
                        if place == .below { missingMusic }
                    }
                    if !pagedKinds.isEmpty || snapshot.searchLoadingMoreKind != nil { loadMoreRow }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, inset)
                .padding(.vertical, DulcetSpacing.lg)
            }
            .modifier(DulcetSearchEnd(query: searchQuery, isAnswered: hasServerAnswer && !store.isTypingSearch) { wentToEnd = searchQuery })
        }
    }

    private func bestMatchCards(width: CGFloat) -> some View {
        let columns = DulcetMacSearchMetrics.columns(DulcetMacSearchMetrics.cardMinWidth, in: width, spacing: DulcetSpacing.sm)
        let shown = bestMatches.prefix(columns * DulcetMacSearchMetrics.cardRows)
        return section(DulcetStrings.searchTopResults) {
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: DulcetSpacing.sm), count: columns),
                      spacing: DulcetSpacing.sm) {
                ForEach(Array(shown.enumerated()), id: \.element.id) { place, result in
                    DulcetMacSearchCard {
                        if let track = result.playableTrack {
                            songRow(track, result: result, rank: place, subtitleKind: result.kind.displayTitle, isCard: true)
                        } else {
                            DulcetSearchResultIdentity(
                                result: result, place: place, readerRow: readerRow(result.id),
                                addTarget: result.kind == .album ? addTarget(readerRow(result.id)) : nil
                            ) { activate(result.id) }
                        }
                    }
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.search.topResults")
    }

    @ViewBuilder private func matches(_ kind: DulcetSearchResultKind, width: CGFloat, inset: CGFloat) -> some View {
        let shown = Array(results.enumerated()).filter { $0.element.kind == kind }
        let all = allResults.count { $0.kind == kind }
        if !shown.isEmpty {
            section(groupTitle(kind), seeAll: all > shown.count ? kind : nil) {
                if kind == .track {
                    songColumns(shown, width: width)
                } else {
                    shelf(inset: inset) { ForEach(shown, id: \.element.id) { tile($0.element, rank: $0.offset) } }
                }
            }
        }
    }

    private func section(_ title: String, seeAll: DulcetSearchResultKind? = nil,
                         @ViewBuilder content: () -> some View) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if let seeAll {
                DulcetShelfHeader(title: title, identifier: "dulcet.search.group.\(seeAll.rawValue)") { selectedGroup = seeAll }
            } else {
                Text(title).font(.title2.bold()).accessibilityAddTraits(.isHeader)
            }
            content()
        }
    }

    private func shelf(inset: CGFloat, @ViewBuilder tiles: () -> some View) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing, content: tiles)
        }
        .modifier(DulcetEdgeToEdgeShelf(inset: inset))
    }

    /// Songs run down a column and on into the next, as on New.
    private func songColumns(_ songs: [(offset: Int, element: DulcetSearchResult)], width: CGFloat) -> some View {
        let columns = DulcetMacSearchMetrics.columns(DulcetMacSearchMetrics.songColumnMinWidth, in: width, spacing: DulcetSpacing.lg)
        let rows = max(DulcetMacSearchMetrics.songsPerColumn, Int((Double(songs.count) / Double(columns)).rounded(.up)))
        return HStack(alignment: .top, spacing: DulcetSpacing.lg) {
            ForEach(0..<columns, id: \.self) { column in
                VStack(spacing: 0) {
                    ForEach(songs.dropFirst(column * rows).prefix(rows), id: \.element.id) { songResult($0.element, rank: $0.offset) }
                }
                .frame(maxWidth: .infinity, alignment: .top)
            }
        }
    }

    @ViewBuilder private func songResult(_ result: DulcetSearchResult, rank: Int) -> some View {
        if let track = result.playableTrack { songRow(track, result: result, rank: rank) }
    }

    @ViewBuilder private func tile(_ result: DulcetSearchResult, rank: Int) -> some View {
        if let item = DulcetReaderItem(found: result, row: readerRow(result.id)) {
            DulcetReaderTile(item: item, width: DulcetMacSearchMetrics.tileWidth(result.kind), showsLibraryButtonOnCover: offersAdd)
                .accessibilityLabel(resultAccessibilityLabel(result))
                .accessibilityIdentifier("dulcet.search.result.\(rank)")
        }
    }

    /// See All: every match of one kind.
    private func everyMatch(_ kind: DulcetSearchResultKind, width: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            Button { selectedGroup = nil } label: {
                Label(DulcetStrings.searchAllResults, systemImage: "chevron.backward")
            }
            .buttonStyle(.plain)
            .dulcetForeground(.accentTextOnWindow)
            .accessibilityIdentifier("dulcet.search.group.all")
            Text(groupTitle(kind)).font(.title2.bold()).accessibilityAddTraits(.isHeader)
            let found = Array(results.enumerated())
            if kind == .track {
                LazyVStack(spacing: 0) {
                    ForEach(found, id: \.element.id) { songResult($0.element, rank: $0.offset) }
                }
            } else {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: DulcetMacSearchMetrics.tileWidth(kind)), spacing: DulcetSpacing.md, alignment: .topLeading)],
                          alignment: .leading, spacing: DulcetSpacing.lg) {
                    ForEach(found, id: \.element.id) { tile($0.element, rank: $0.offset) }
                }
            }
        }
    }
#else
    /// While typing, the words it could become stand over the results; once Search is pressed, the filters do.
    private var offersWords: Bool { reader != nil && store.isTypingSearch }

    private var resultsTable: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            if !offersWords { searchTypeChips }
            if selectedGroup != nil {
                Text(DulcetStrings.searchResultCount(results.count))
                    .font(.footnote)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .accessibilityIdentifier("dulcet.search.resultCount")
            }
            // Selection is the macOS Table's idiom; touch shares the library's single-activation
            // idiom instead -- one press on a row routes its semantic action (play a track, open
            // an album or artist) through onActivateResult. A plain List hosts the rows on iOS so
            // song rows carry their leading Favorite and trailing queue swipe actions.
            List {
                if offersWords {
                    DulcetSearchWordRows(words: offeredWords, choose: search)
                        .listRowInsets(EdgeInsets())
                        .listRowSeparator(.hidden)
                        .listRowBackground(Color.clear)
                }
                if heading != nil {
                    pageHeading
                        .listRowInsets(EdgeInsets())
                        .listRowSeparator(.hidden)
                        .listRowBackground(Color.clear)
                }
                topResultCard
                    .padding(.top, offersWords && !offeredWords.isEmpty ? DulcetSpacing.xs : 0)
                    .listRowInsets(EdgeInsets())
                    .listRowSeparator(.hidden)
                    .listRowBackground(Color.clear)
                let place = missingPlace
                if place != .below {
                    missingMusic
                        .padding(.bottom, DulcetSpacing.lg)
                        .listRowInsets(EdgeInsets())
                        .listRowSeparator(.hidden)
                        .listRowBackground(Color.clear)
                }
                if place != .awaited {
                    let rows = Array(results.enumerated())
                    let playlists = selectedGroup == nil ? playlistPlaces : (first: [], later: [])
                    Group {
                        ForEach(playlists.first) { DulcetReaderListRow(item: $0) }
                        resultRows(rows.prefix(Self.rowsBeforePlaylists))
                        ForEach(playlists.later) { DulcetReaderListRow(item: $0) }
                        resultRows(rows.dropFirst(Self.rowsBeforePlaylists))
                    }
                    .listRowInsets(EdgeInsets())
                    .listRowSeparator(.hidden)
                    .listRowBackground(Color.clear)
                }
                if place == .below {
                    missingMusic
                        .padding(.top, DulcetSpacing.lg)
                        .listRowInsets(EdgeInsets())
                        .listRowSeparator(.hidden)
                        .listRowBackground(Color.clear)
                }
            }
            .id(selectedGroup)
            .listStyle(.plain)
            .scrollContentBackground(.hidden)
            .environment(\.defaultMinListRowHeight, 0)
            .contentMargins(.zero, for: .scrollContent)
            // `automatic` would already dismiss on scroll here - it only keeps the keyboard for
            // a TextEditor, and this is plain scrollable content. What `interactively` adds is that
            // the keyboard tracks the drag itself, so a partial drag can be reversed to cancel the
            // dismissal instead of committing to it the moment the scroll begins.
            .scrollDismissesKeyboard(.immediately)
            .modifier(DulcetSearchFieldEdge())
            .modifier(DulcetSearchEnd(query: searchQuery, isAnswered: hasServerAnswer && !store.isTypingSearch) { wentToEnd = searchQuery })
            // An inset rather than a sibling, which would part the scroll view from the screen's
            // bottom edge; it stays reachable however far the rows have scrolled.
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if !pagedKinds.isEmpty || snapshot.searchLoadingMoreKind != nil {
                    loadMoreRow
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.vertical, DulcetSpacing.xs)
                        .background(Color.dulcetWindow)
                }
            }
        }
    }

    private static let shownPlaylists = 3
    /// The best artists, songs and albums come before most playlists.
    private static let rowsBeforePlaylists = 6

    /// Playlists called what was typed come first. Of those that only begin so, one does, and none for a single letter,
    /// which nearly every library has several playlists for.
    private var playlistPlaces: (first: [DulcetReaderItem], later: [DulcetReaderItem]) {
        let typed = DulcetMacTypedWords(searchQuery)
        let found = foundPlaylists
        let named = found.filter { typed.isName(of: $0) }
        let others = found.filter { !typed.isName(of: $0) }
        let leading = named.isEmpty && typed.isEnoughForServer ? 1 : 0
        let first = named + others.prefix(leading)
        return (first, Array(others.dropFirst(leading).prefix(max(0, Self.shownPlaylists - first.count))))
    }

    private var searchTypeChips: some View {
        let availableKinds = groupKinds.filter { kind in allResults.contains { $0.kind == kind } }
        return ViewThatFits(in: .horizontal) {
            HStack(spacing: DulcetSpacing.xs) {
                searchTypeChip(nil, title: DulcetStrings.searchAllResults, suffix: "all")
                ForEach(availableKinds, id: \.rawValue) { kind in
                    searchTypeChip(kind, title: groupTitle(kind), suffix: kind.rawValue)
                }
            }
            Menu {
                Picker(DulcetStrings.searchAllResults, selection: $selectedGroup) {
                    Text(DulcetStrings.searchAllResults).tag(DulcetSearchResultKind?.none)
                    ForEach(availableKinds, id: \.rawValue) { kind in
                        Text(groupTitle(kind)).tag(Optional(kind))
                    }
                }
            } label: {
                Label(selectedGroup.map(groupTitle) ?? DulcetStrings.searchAllResults, systemImage: "chevron.up.chevron.down")
                    .font(.subheadline.weight(.semibold))
                    .padding(.horizontal, DulcetSpacing.sm)
                    .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                    .dulcetForeground(.primaryTextOnControl)
                    .background(Color.dulcetControl, in: Capsule())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("dulcet.search.group.menu")
        }
    }

    private func searchTypeChip(_ kind: DulcetSearchResultKind?, title: String, suffix: String) -> some View {
        let isSelected = selectedGroup == kind
        return Button {
            selectedGroup = kind
        } label: {
            Text(title)
                .font(.subheadline.weight(.semibold))
                .lineLimit(1)
                .fixedSize()
                .padding(.horizontal, DulcetSpacing.sm)
                .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                .dulcetForeground(isSelected ? .labelOnAccentFill : .primaryTextOnControl)
                .background(isSelected ? Color.accentColor : Color.dulcetControl, in: Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
        .accessibilityIdentifier("dulcet.search.group.\(suffix)")
    }

    /// The core's best match leads the page, over the groups. Not drawn inside one kind's list, and
    /// not when the core named no row that leads.
    @ViewBuilder
    private var topResultCard: some View {
        if selectedGroup == nil, let reader, let publication = reader.publication, let row = publication.topResult {
            DulcetSearchTopResultCard(
                row: row,
                lyric: DulcetSearchLyric(row.result, query: searchQuery),
                accessibilityLabel: resultAccessibilityLabel(row.result),
                addTarget: row.result.kind == .artist ? nil : addTarget(row),
                marksOnDevice: publication.marksOnDevice(row),
                onOpen: { activate(row.id) },
                onPlay: {
                    if !store.playsTopResult(row) {
                        onRememberSearch(searchQuery)
                        remember(row)
                    }
                    store.playSearchTopResult(row)
                },
                isPlaying: store.playsTopResult(row)
            ) {
                DulcetSearchResultMenuItems(result: row.result, readerRow: row) { activate(row.id) }
            }
        }
    }

    private func resultRows(_ rows: ArraySlice<EnumeratedSequence<[DulcetSearchResult]>.Element>) -> some View {
        ForEach(Array(rows), id: \.element.id) { index, result in
            DulcetTouchSearchResultCell {
                if let track = result.playableTrack {
                    songRow(track, result: result, rank: index,
                            subtitleKind: selectedGroup == nil ? result.kind.displayTitle : nil)
                        .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: false, artwork: true)
                } else {
                    let row = readerRow(result.id)
                    HStack(spacing: DulcetSpacing.xs) {
                        Button {
                            activate(result.id)
                        } label: {
                            DulcetSearchResultRowLabel(
                                result: result, readerRow: row, showsKind: selectedGroup == nil
                            )
                        }
                        .dulcetRowButtonStyle()
                        .accessibilityIdentifier("dulcet.search.result.\(index)")
                        .accessibilityLabel(resultAccessibilityLabel(result))
                        .contextMenu {
                            DulcetSearchResultMenuItems(result: result, readerRow: row) { activate(result.id) }
                        }
                        .dulcetSongShareHost()
                        .modifier(DulcetSearchRowQueueDrag(result: result, isUnavailableOffline: row?.isUnavailableOffline == true))
                        DulcetSearchRestButton(result: result)
                        if result.kind == .album, let target = addTarget(row) {
                            DulcetMyLibraryButton(target: target, style: .glyph, itemTitle: result.displayTitle)
                        }
                    }
                    .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: false, artwork: true)
                }
            }
        }
    }
#endif

#if os(iOS) || os(macOS)
    private func songRow(
        _ track: DulcetTrack,
        result: DulcetSearchResult,
        rank: Int,
        subtitleKind: String? = nil,
        /// A second place for the same song, on a plate of the best matches: a row of its own.
        isCard: Bool = false
    ) -> some View {
        let row = readerRow(result.id)
        let downloadState = store.downloadState(for: track)
#if os(macOS)
        let surface: DulcetTrackRowSurface = isCard ? .plate : .window
#else
        let surface = DulcetTrackRowSurface.window
#endif
        return DulcetTrackRow(
            track: track.replacingDownloadState(downloadState),
            showAlbum: true,
            index: isCard ? -rank - 1 : rank + 1,
            offline: row?.isUnavailableOffline == true,
            surface: surface,
            isCurrent: store.isNowPlaying(track),
            showsIndex: false,
            queueAddition: .searchResult(track),
            onActivate: { activate(result.id) },
            onDownload: store.downloadAction(for: track),
            activationIdentifier: isCard ? "dulcet.search.top.\(rank)" : "dulcet.search.result.\(rank)"
        ) {
            if let row, let target = row.favouriteTarget {
                DulcetFavouriteIndicator(target: target, published: row.isFavourite)
            }
        }
        .showingDuration(false)
        .libraryQuickAction(addTarget(row))
        .searchPresentation(
            deviceOnly: marksOnDevice(row),
            label: resultAccessibilityLabel(result),
            subtitleKind: subtitleKind,
            lyric: DulcetSearchLyric(result, query: searchQuery)
        ) {
            DulcetSearchResultMenuItems(result: result, readerRow: row) { activate(result.id) }
                .environment(store)
        }
    }

    private func resultAccessibilityLabel(_ result: DulcetSearchResult) -> String {
        var label = DulcetStrings.searchResultAccessibility(
            title: result.displayTitle,
            subtitle: result.spokenSubtitle,
            kind: result.kind.displayTitle
        )
        // What the row shows under its title, said too: never availability by dimming alone.
        let row = readerRow(result.id)
        if result.kind != .track, row?.isUnavailableOffline == true {
            label += ", " + DulcetStrings.readerNotAvailableOffline
        } else if result.kind != .track, marksOnDevice(row) {
            label += ", " + DulcetStrings.readerSearchRowDevice
        }
        return label
    }
#endif

    private var loadMoreRow: some View {
#if os(macOS)
        let spacing = DulcetSpacing.md
#else
        let spacing = DulcetSpacing.xs
#endif
        return HStack(spacing: spacing) {
            ForEach(pagedKinds, id: \.rawValue) { kind in
                Button(loadMoreTitle(for: kind)) {
                    onLoadMore(kind)
                }
                .disabled(snapshot.searchLoadingMoreKind != nil)
            }
            if snapshot.searchLoadingMoreKind != nil {
                ProgressView()
                    .controlSize(.small)
                Text(DulcetStrings.loadingMore)
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
            }
        }
    }

    private var pagedKinds: [DulcetSearchResultKind] {
        // The reader's search has no per-kind paging (§16.15): what it holds is what it shows.
        guard reader == nil else { return [] }
        return [.track, .album, .artist].filter(snapshot.searchHasMoreKinds.contains)
    }

    private func loadMoreTitle(for kind: DulcetSearchResultKind) -> String {
        switch kind {
        case .track: DulcetStrings.searchShowMoreSongs
#if os(macOS)
        case .album: DulcetStrings.searchShowMoreAlbums
        case .artist: DulcetStrings.searchShowMoreArtists
#else
        case .album: DulcetStrings.loadMoreAlbums
        case .artist: DulcetStrings.loadMoreArtists
#endif
        }
    }

    /// Every search state without results is the shared state message, so the field's page reads
    /// like every other empty page and scrolls when the keyboard and a large text size leave it
    /// no room.
    private func searchMessage(
        symbol: String,
        title: String,
        body: String,
        retry: Bool = false,
        identifier: String? = nil
    ) -> some View {
        DulcetStateMessage(
            symbol: symbol,
            title: title,
            message: body,
            accessibilityIdentifier: identifier,
            action: retry ? DulcetStateAction(DulcetStrings.searchRetry, isDefaultAction: false, handler: onRetry) : nil
        )
    }
}

#if os(iOS)
/// One list cell per result, regardless of kind. The list can find its cells without
/// building every song row and looking up its download state on the main actor.
private struct DulcetTouchSearchResultCell<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        VStack(spacing: 0, content: content)
    }
}
#endif

/// Over the keyboard the iPhone's search field floats and takes no room from the page: what stands at its foot moves up.
struct DulcetAboveSearchField: ViewModifier {
#if os(iOS)
    @State private var keyboardIsUp = false
    @Environment(\.isSearching) private var isSearching
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
#endif

    func body(content: Content) -> some View {
#if os(iOS)
        content
            .padding(.bottom, keyboardIsUp && isSearching && horizontalSizeClass == .compact ? DulcetMetrics.minimumTouchTarget + DulcetSpacing.md : 0)
            .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillShowNotification)) { _ in keyboardIsUp = true }
            .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillHideNotification)) { _ in keyboardIsUp = false }
#else
        content
#endif
    }
}

#if os(iOS) || os(macOS)
/// Tells when the person has scrolled to the end. A page that fits on the screen has no end to go to.
/// Tells when a person has gone on to the end of the results, or has all of them in view after Search was pressed.
private struct DulcetSearchEnd: ViewModifier {
    let query: String
    let isAnswered: Bool
    let reached: () -> Void
    @State private var fits = false

    private struct Look: Equatable { let query: String, isWhole: Bool }

    func body(content: Content) -> some View {
        if #available(iOS 18.0, macOS 15.0, *) {
            content
                .onScrollPhaseChange { before, now, context in
                    let page = context.geometry
                    guard before != .idle, now == .idle, page.contentOffset.y > 0,
                          page.visibleRect.maxY >= page.contentSize.height - DulcetSpacing.xl else { return }
                    reached()
                }
                .onScrollGeometryChange(for: Bool.self) {
                    $0.contentSize.height + $0.contentInsets.top + $0.contentInsets.bottom <= $0.containerSize.height
                } action: { _, now in fits = now }
                .task(id: Look(query: query, isWhole: fits && isAnswered)) {
                    guard fits, isAnswered else { return }
                    // The rows of the words before may still stand there for a moment.
                    try? await Task.sleep(for: .milliseconds(400))
                    if !Task.isCancelled { reached() }
                }
        } else {
            content
        }
    }
}

/// A track in the results drags as itself; an album drags whole, its tracks read when it is
/// dropped. An artist has no tracks of its own and lifts a card that says so. Chosen by the
/// result's kind, which a row never changes.
struct DulcetSearchRowQueueDrag: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    let result: DulcetSearchResult
    let isUnavailableOffline: Bool

    @ViewBuilder
    func body(content: Content) -> some View {
        if result.kind == .album {
            content.dulcetDeferredQueueDragSource(
                store: store,
                artwork: result.artwork,
                title: result.displayTitle,
                isEnabled: !isUnavailableOffline
            ) { completion in
                store.resolveReaderAddition(
                    query: .album(rawID: result.id.rawID),
                    kind: .album,
                    id: result.id,
                    title: result.displayTitle,
                    completion: completion
                )
            }
        } else {
            content.dulcetQueueDragSource(
                store: store,
                artwork: result.artwork,
                title: result.displayTitle,
                isEnabled: result.playableTrack != nil && !isUnavailableOffline
            ) { result.playableTrack.map(DulcetQueueAddition.searchResult) }
        }
    }
}

/// A search result's context menu: its own activation (play a track, open an album or artist),
/// then Go to Album and Go to Artist where the library has those pages.
/// On iPhone the system's search field floats above the keyboard, over the results. Its glass alone let a
/// row's words show through what is typed; the hard edge effect takes the rows away beneath it.
struct DulcetSearchFieldEdge: ViewModifier {
#if os(iOS)
    @Environment(\.isSearching) private var isSearching
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
#endif

    func body(content: Content) -> some View {
#if os(iOS)
        if #available(iOS 26.0, *) {
            content.scrollEdgeEffectStyle(isSearching && horizontalSizeClass == .compact ? .hard : .soft, for: .bottom)
        } else {
            content
        }
#else
        content
#endif
    }
}
#endif

private struct DulcetSearchResultMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    let result: DulcetSearchResult
    var readerRow: DulcetReaderSearchRow?
    let onActivate: () -> Void

    var body: some View {
        switch result.kind {
        case .track:
            if let track = result.playableTrack {
                let unavailable = readerRow?.isUnavailableOffline == true
                let presented = track.replacingDownloadState(store.downloadState(for: track))
                DulcetTrackMenuItems(
                    track: presented,
                    onPlay: unavailable ? nil : onActivate,
                    queueAddition: .searchResult(track),
                    offersAlbum: true,
                    publishedRating: readerRow?.rating,
                    onDownload: store.downloadAction(for: track),
                    onNavigate: {},
                    unavailableOffline: unavailable
                )
            }
        case .album:
#if !os(tvOS)
            if let item = DulcetReaderItem(found: result, row: readerRow) { DulcetShareCollectionMenuItem(item: item) }
#endif
            Button(DulcetStrings.goToAlbum, systemImage: "square.stack", action: onActivate)
        case .artist:
            Button(DulcetStrings.goToArtist, systemImage: "music.mic", action: onActivate)
        }
        if result.kind != .track, let readerRow, let target = readerRow.favouriteTarget {
            DulcetMyLibraryButton(target: target, albumRawID: result.albumID?.rawID, menu: true)
            DulcetFavouriteMenuItem(target: target, published: readerRow.isFavourite)
        }
        if result.kind == .album {
            ForEach(artistTargets, id: \.id) { target in
                Button(
                    artistTargets.count == 1 ? DulcetStrings.goToArtist : target.name,
                    systemImage: "music.mic"
                ) {
                    store.showArtist(target.id)
                }
            }
        }
    }

    private var artistTargets: [(name: String, id: DulcetProviderItemID)] {
        var seen = Set<DulcetProviderItemID>()
        return result.credits.compactMap { credit in
            guard let id = store.libraryArtistID(for: credit), seen.insert(id).inserted else {
                return nil
            }
            return (credit.name, id)
        }
    }
}

#if !os(tvOS)
/// A search result's picture: a circle for an artist, a cover for everything else.
private struct DulcetSearchResultCover: View {
    let result: DulcetSearchResult
    let size: CGFloat
    let muted: Bool

    var body: some View {
        DulcetArtworkView(artwork: result.artwork, size: size, muted: muted,
                          role: result.kind == .artist ? .artist : .cover)
            .clipShape(result.kind == .artist
                ? AnyShape(Circle())
                : AnyShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)))
            .opacity(muted ? DulcetMetrics.unavailableArtworkOpacity : 1)
    }
}
#endif

#if os(iOS)
/// One search result on a phone or tablet: artwork the size of the library's rows and a circle for
/// an artist. At accessibility sizes the art sits over the
/// words, so a title keeps the full width and never breaks inside a word.
private struct DulcetSearchResultRowLabel: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    private var metrics = DulcetSongRowMetrics()
    let result: DulcetSearchResult
    var readerRow: DulcetReaderSearchRow?
    let showsKind: Bool

    private var unavailableOffline: Bool { readerRow?.isUnavailableOffline == true }

    private var detail: String {
        showsKind ? DulcetStrings.searchResultSubtitle(kind: result.kind.displayTitle, detail: result.subtitle)
                  : result.subtitle
    }

    var body: some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs))
            : AnyLayout(HStackLayout(spacing: DulcetSpacing.xs))
        HStack(spacing: DulcetSpacing.xs) {
            layout {
                // The song row's artwork column, so search rows and song rows share one anatomy.
                DulcetSearchResultCover(result: result, size: metrics.artworkSize, muted: unavailableOffline)
                VStack(alignment: .leading, spacing: 0) {
                    Text(result.displayTitle)
                        .font(DulcetSongRowMetrics.coverRowTitleFont)
                        .dulcetForeground(unavailableOffline ? .secondaryTextOnWindow : .primaryTextOnWindow)
                        .lineLimit(dynamicTypeSize >= .xxLarge ? nil : 1)
                    if !detail.isEmpty {
                        Text(detail)
                            .font(DulcetSongRowMetrics.coverRowDetailFont)
                            .dulcetForeground(.secondaryTextOnWindow)
                            .lineLimit(dynamicTypeSize >= .xxLarge ? nil : 1)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            if let readerRow, let target = readerRow.favouriteTarget {
                DulcetFavouriteIndicator(target: target, published: readerRow.isFavourite)
            }
        }
        .modifier(DulcetSongRowHeight(artwork: true))
    }
}
#endif

#if os(macOS)
/// An artist or album among the best matches: its cover, its name and what it is. A click opens it.
private struct DulcetSearchResultIdentity: View {
    @Environment(DulcetPresentationStore.self) private var store
    let result: DulcetSearchResult
    let place: Int
    let readerRow: DulcetReaderSearchRow?
    /// An album's + or ✓, where a song's stands.
    let addTarget: DulcetFavouriteTarget?
    let onActivate: () -> Void
    private var metrics = DulcetSongRowMetrics()

    init(result: DulcetSearchResult, place: Int, readerRow: DulcetReaderSearchRow?, addTarget: DulcetFavouriteTarget?,
         onActivate: @escaping () -> Void) {
        self.result = result; self.place = place; self.readerRow = readerRow; self.addTarget = addTarget
        self.onActivate = onActivate
    }

    private var unavailableOffline: Bool { readerRow?.isUnavailableOffline == true }

    private var spoken: String {
        let label = DulcetStrings.searchResultAccessibility(
            title: result.displayTitle, subtitle: result.spokenSubtitle, kind: result.kind.displayTitle)
        return unavailableOffline ? DulcetStrings.readerRowAccessibility(label, DulcetStrings.readerNotAvailableOffline) : label
    }

    private var subtitle: String {
        DulcetStrings.searchResultSubtitle(kind: result.kind.displayTitle, detail: result.subtitle)
    }

    var body: some View {
        HStack(spacing: DulcetSpacing.xxs) {
            Button(action: onActivate) {
                HStack(spacing: DulcetSpacing.xs) {
                    DulcetSearchResultCover(result: result, size: metrics.artworkSize, muted: unavailableOffline)
                    VStack(alignment: .leading, spacing: 0) {
                        Text(result.displayTitle)
                            .font(DulcetSongRowMetrics.coverRowTitleFont)
                            .dulcetForeground(unavailableOffline ? DulcetTrackRowSurface.plate.secondaryPair : DulcetTrackRowSurface.plate.primaryPair)
                        Text(subtitle)
                            .font(DulcetSongRowMetrics.coverRowDetailFont)
                            .dulcetForeground(DulcetTrackRowSurface.plate.secondaryPair)
                    }
                    .lineLimit(1)
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(spoken)
            .accessibilityIdentifier("dulcet.search.top.\(place)")
            DulcetSearchRestButton(result: result)
            if let addTarget { DulcetMyLibraryButton(target: addTarget, style: .inline, itemTitle: result.displayTitle) }
            DulcetRowMore(title: result.displayTitle, pair: DulcetTrackRowSurface.plate.secondaryPair, identifier: "dulcet.search.more.\(place)") {
                menuItems
            }
        }
        .frame(minHeight: DulcetMetrics.rowMinHeight(artwork: true))
        .contextMenu { menuItems }
        .dulcetSongShareHost()
    }

    @ViewBuilder private var menuItems: some View {
        if let item = DulcetReaderItem(found: result, row: readerRow) { DulcetReaderItemMenuItems(item: item) }
    }
}
#endif

/// What the reader's search shows, and what activating a row does.
struct DulcetReaderSearchContent {
    let query: String
    let publication: DulcetReaderSearchPublication?
    var isDeviceOnly = false
    var isSettlingConnection = false
    /// These rows are for the words before; they stay until those for the new ones are there.
    var isHeldOver = false
    /// This device's own first answer is a moment away. The page from before the first letter stays for it.
    var isAboutToAnswer = false
    let onActivate: (DulcetReaderSearchRow) -> Void

    /// What the screen says for the reader's search (§16.15).
    enum Presentation: Equatable {
        /// Nothing typed.
        case idle
        /// No row yet, and the server's answer is still coming.
        case waiting
        /// Only the device can answer, and its first result is on the way.
        case checkingDevice
        /// Rows to draw; their scope label says where they came from.
        case rows
        /// The server answered, and nothing matches.
        case noMatches
        /// The server's search failed (a timeout included) and nothing on this device matches.
        case failed(DulcetReaderErrorKind)
        /// Offline, and nothing this device has seen matches.
        case offlineNoMatches(DulcetReaderSeenCounts?)
    }

    var presentation: Presentation {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty { return .idle }
        guard let publication else { return isAboutToAnswer ? .idle : isDeviceOnly ? .checkingDevice : .waiting }
        if !publication.rows.isEmpty { return .rows }
        if isSettlingConnection, !isDeviceOnly, publication.scope.isConnectionFailure { return .waiting }
        switch publication.scope {
        case .deviceWhileServerPending:
            if isDeviceOnly { return .offlineNoMatches(nil) }
            // Nothing on the device yet; the server's answer is still coming for a query it is
            // asked. The core bounds this wait (LibrarySearchConfig.serverAnswerDeadlineMillis).
            return publication.serverPending ? .waiting : .noMatches
        case .serverAndDevice:
            return .noMatches
        case let .deviceServerFailed(kind, _):
            return .failed(kind)
        case let .deviceOffline(seen):
            return .offlineNoMatches(seen)
        }
    }
}

extension DulcetSearchResultKind {
    var displayTitle: String {
        switch self {
        case .track: DulcetStrings.track
        case .album: DulcetStrings.album
        case .artist: DulcetStrings.artist
        }
    }
}
#endif
