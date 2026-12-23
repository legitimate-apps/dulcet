#if os(macOS)
import AppKit
import SwiftUI

enum DulcetMacSearchMetrics {
    static let cardMinWidth: CGFloat = 230
    static let cardRows = 2
    static let songColumnMinWidth: CGFloat = 300
    static let songsPerColumn = 4
    static let albumWidth: CGFloat = 170
    static let artistWidth: CGFloat = 120
    /// The matches of one kind on the page of everything found. See All shows the rest.
    static let shownPerKind = 12
    static let genreMinWidth: CGFloat = 210
    static let genreHeight: CGFloat = 96
    static let genreLimit = 24

    static func tileWidth(_ kind: DulcetSearchResultKind) -> CGFloat { kind == .artist ? artistWidth : albumWidth }

    /// How many columns at least `width` wide fit side by side.
    static func columns(_ width: CGFloat, in available: CGFloat, spacing: CGFloat) -> Int {
        max(1, Int((available + spacing) / (width + spacing)))
    }
}

/// Search's field on the Mac: in the middle of the toolbar, where Music has it, with the keyboard as soon
/// as Search is chosen. Back to what was found leaves the keyboard alone.
struct DulcetMacSearchField: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    @Binding var text: String
    let onSubmit: () -> Void
    @State private var requests = 0

    func body(content: Content) -> some View {
        titleless(content)
            .searchable(text: $text, placement: .toolbarPrincipal, prompt: Text(DulcetStrings.searchPrompt))
            .onSubmit(of: .search, onSubmit)
            .background { DulcetMacToolbarFieldFocus(prompt: DulcetStrings.searchPrompt, requests: requests) }
            .onAppear(perform: takeRequestedFocus)
            .onChange(of: store.searchFocusRequested) { _, _ in takeRequestedFocus() }
    }

    private func takeRequestedFocus() {
        guard store.searchFocusRequested else { return }
        store.searchFocusRequestHandled()
        requests += 1
    }

    /// The field says what the page is.
    @ViewBuilder private func titleless(_ content: Content) -> some View {
        if #available(macOS 15, *) { content.toolbar(removing: .title) } else { content }
    }
}

/// Gives the toolbar's search field the keyboard each time `requests` goes up. SwiftUI's own `isPresented`
/// does so only when it turns from false to true, and it is already true for a field that still holds text.
struct DulcetMacToolbarFieldFocus: NSViewRepresentable {
    /// Which field: the page before may still have its own in the toolbar.
    let prompt: String
    let requests: Int

    func makeNSView(context: Context) -> DulcetMacToolbarFieldFocusView { DulcetMacToolbarFieldFocusView() }

    func updateNSView(_ view: DulcetMacToolbarFieldFocusView, context: Context) {
        guard requests > view.answered else { return }
        view.answered = requests
        view.focus(prompt)
    }
}

final class DulcetMacToolbarFieldFocusView: NSView {
    fileprivate var answered = 0
    private var attempt: Task<Void, Never>?

    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    /// A page that has just opened gets its toolbar a moment later.
    fileprivate func focus(_ prompt: String) {
        attempt?.cancel()
        attempt = Task { [weak self] in
            for _ in 0..<50 {
                if let self, let window = self.window,
                   let field = window.toolbar?.items.lazy.compactMap(\.dulcetSearchField)
                       .first(where: { $0.placeholderString == prompt && $0.window === window }) {
                    // Again for a field with the keyboard selects its text, as in Music.
                    window.makeFirstResponder(field)
                    return
                }
                try? await Task.sleep(for: .milliseconds(20))
                if Task.isCancelled { return }
            }
        }
    }
}

extension NSToolbarItem {
    /// Its search field: at the toolbar's end AppKit's own item holds one, in the middle a view of SwiftUI's.
    var dulcetSearchField: NSSearchField? {
        if let item = self as? NSSearchToolbarItem { return item.searchField }
        func field(in view: NSView) -> NSSearchField? {
            (view as? NSSearchField) ?? view.subviews.lazy.compactMap(field(in:)).first
        }
        return view.flatMap(field(in:))
    }
}

/// Search before anything is typed: what was searched for last, and the library's own genres.
struct DulcetMacSearchStart<Empty: View>: View {
    @Environment(DulcetPresentationStore.self) private var store
    let recentSearches: [String]
    let onChoose: (String) -> Void
    let onClear: () -> Void
    /// Shown when there is neither.
    @ViewBuilder let empty: () -> Empty

    var body: some View {
        DulcetReaderScreen(query: .albums(.newest)) { model in
            let genres = DulcetMacSearchGenre.genres(of: model.window?.items ?? [])
            if recentSearches.isEmpty, genres.isEmpty {
                if model.window == nil || model.window?.freshness == .loading { Color.clear } else { empty() }
            } else {
                GeometryReader { geometry in
                    let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
                    ScrollView {
                        VStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                            if !recentSearches.isEmpty { recents(inset: inset) }
                            if !genres.isEmpty { tiles(genres) }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, inset)
                        .padding(.vertical, DulcetSpacing.lg)
                    }
                }
            }
        }
    }

    private func recents(inset: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            HStack(alignment: .firstTextBaseline) {
                Text(DulcetStrings.searchRecentTitle).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                Spacer(minLength: DulcetSpacing.xs)
                Button(DulcetStrings.searchRecentClear, action: onClear)
                    .buttonStyle(.plain)
                    .dulcetForeground(.accentTextOnWindow)
                    .accessibilityIdentifier("dulcet.search.recents.clear")
            }
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: DulcetSpacing.xs) {
                    ForEach(recentSearches, id: \.self) { query in
                        Button { onChoose(query) } label: {
                            Label(query, systemImage: "clock.arrow.circlepath")
                                .lineLimit(1)
                                .padding(.horizontal, DulcetSpacing.sm)
                                .padding(.vertical, DulcetSpacing.xs)
                                .dulcetForeground(DulcetTrackRowSurface.unfocusedSelection.primaryPair)
                                .background(Color.dulcetUnfocusedSelection, in: Capsule())
                                .contentShape(Capsule())
                        }
                        .buttonStyle(.plain)
                        .accessibilityIdentifier("dulcet.search.recent.\(query)")
                    }
                }
            }
            .modifier(DulcetEdgeToEdgeShelf(inset: inset))
        }
    }

    private func tiles(_ genres: [DulcetMacSearchGenre]) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            DulcetShelfHeader(title: DulcetStrings.readerGenres, identifier: "dulcet.search.genres") {
                store.pushReaderPage(.section(.genres))
            }
            LazyVGrid(columns: [GridItem(.adaptive(minimum: DulcetMacSearchMetrics.genreMinWidth), spacing: DulcetSpacing.sm)],
                      spacing: DulcetSpacing.sm) {
                ForEach(genres) { DulcetMacGenreTile(genre: $0) }
            }
        }
    }
}

/// A genre the library has, with one of its own covers.
struct DulcetMacSearchGenre: Identifiable, Equatable {
    let name: String
    let album: DulcetReaderItem
    var id: String { name }

    /// The genres of these albums, the one with the most albums first, each with a cover no other shows.
    static func genres(of albums: [DulcetReaderItem]) -> [DulcetMacSearchGenre] {
        let named = Dictionary(grouping: albums.filter { !($0.genre ?? "").isEmpty }) { $0.genre ?? "" }
        var used = Set<String>()
        return named.sorted { ($1.value.count, $0.key) < ($0.value.count, $1.key) }
            .prefix(DulcetMacSearchMetrics.genreLimit)
            .compactMap { name, albums in
                guard let album = albums.first(where: { !used.contains($0.artworkKey ?? $0.id.rawID) }) ?? albums.first else { return nil }
                used.insert(album.artworkKey ?? album.id.rawID)
                return DulcetMacSearchGenre(name: name, album: album)
            }
    }
}

private struct DulcetMacGenreTile: View {
    @Environment(DulcetPresentationStore.self) private var store
    let genre: DulcetMacSearchGenre

    var body: some View {
        let height = DulcetMacSearchMetrics.genreHeight
        Button { store.pushReaderPage(.genre(genre.name)) } label: {
            HStack(spacing: 0) {
                Text(genre.name)
                    .font(.headline)
                    .dulcetForeground(.primaryTextOnArtworkTint)
                    .lineLimit(3)
                    .multilineTextAlignment(.leading)
                    .padding(DulcetSpacing.sm)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
                DulcetArtworkView(artwork: genre.album.artwork, size: height, role: .cover, roundsCorners: false)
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
        }
        .dulcetMediaButtonStyle(hover: .lift)
        .accessibilityLabel(genre.name)
        .accessibilityIdentifier("dulcet.search.genre.\(genre.name)")
    }
}

/// One of the best matches, whatever its kind: a plate with its cover and what it is.
struct DulcetMacSearchCard<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        content()
            .padding(.horizontal, DulcetSpacing.xs)
            .padding(.vertical, DulcetSpacing.xxs)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.dulcetUnfocusedSelection, in: RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous))
    }
}

extension DulcetReaderItem {
    /// An artist or album that was found, as the library's own tiles draw it, with their menu and drag.
    init?(found result: DulcetSearchResult, row: DulcetReaderSearchRow?) {
        guard result.kind != .track else { return nil }
        let artist = result.credits.first { $0.role == .albumArtist } ?? result.credits.first
        self.init(
            kind: result.kind == .artist ? "artist" : "album",
            providerInstanceID: result.id.providerInstanceID, rawID: result.id.rawID, title: result.title,
            artistName: result.kind == .album ? artist?.name : nil,
            artistRawID: result.kind == .album ? artist?.id?.rawID : nil,
            albumTitle: nil, albumRawID: nil, year: result.year, genre: nil, durationMilliseconds: nil,
            songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil, sourceContainer: nil,
            artworkKey: result.artwork.remoteReference?.artworkKey, owner: nil,
            favourite: row?.isFavourite, rating: row?.rating, playCount: nil, playability: nil,
            detailComplete: false, metadataMissing: false
        )
    }
}
#endif
