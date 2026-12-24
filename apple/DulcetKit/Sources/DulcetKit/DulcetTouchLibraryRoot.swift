#if os(iOS)
import SwiftUI

/// The Library tab on iPhone and iPad where the server keeps a library of the person's own: theirs, then all
/// the music on the server, each under a heading that folds it.
struct DulcetTouchLibraryRoot: View {
    @Environment(DulcetPresentationStore.self) private var store
    /// Nothing was theirs when the page opened. The server's newest albums then stay for as long as the page
    /// does, so adding the first one doesn't take the others away.
    @State private var startedEmpty = false

    private var library: DulcetMyLibrarySnapshot { store.librarySession?.myLibrary ?? .init() }

    private var isEmpty: Bool { library.albums.isEmpty && library.artists.isEmpty && library.songs.isEmpty }

    /// Its first read has answered, so an empty library is known to be one.
    private var isKnownEmpty: Bool { isEmpty && library.syncState != "syncing" && library.syncState != "never" }

    var body: some View {
        // Opened outside the List, whose lazy rows may never appear to start a read.
        DulcetReaderScreen(query: .playlistsIn(.myLibrary)) { playlists in
            DulcetReaderScreen(query: .homeRow(.recentlyAdded)) { newest in
                GeometryReader { geometry in
                    list(playlistCount: playlists.window?.items.count, newest: newest.window, width: geometry.size.width)
                }
            }
        }
        .dulcetForeground(.primaryTextOnWindow)
        .dulcetNavigationTitle(DulcetStrings.library)
        .accessibilityIdentifier("dulcet.myLibrary")
        .dulcetPageStatus { DulcetMyLibraryStatusLines(library: library, onRetry: refresh) }
        .onAppear(perform: open)
        .onChange(of: store.librarySession?.readerGeneration) { _, _ in
            startedEmpty = false
            open()
        }
        .onChange(of: isKnownEmpty, initial: true) { _, empty in if empty { startedEmpty = true } }
        .onDisappear { startedEmpty = false }
    }

    private func list(playlistCount: Int?, newest: DulcetLibraryWindow?, width: CGFloat) -> some View {
        List {
            Section {
                heading(.myLibrary, folds: .library)
                if !store.foldedLists.contains(.library) {
                    row(.myLibrarySection(.playlists), count: playlistCount == 0 ? nil : playlistCount)
                    row(.myLibrarySection(.artists))
                    row(.myLibrarySection(.albums))
                    row(.myLibrarySection(.songs))
                    if store.downloadsEnabled { row(.downloaded) }
                    row(.section(.favourites))
                    if store.hasRequests { row(.wishlist) }
                    if !(store.librarySession?.libraryDepth.pins.isEmpty ?? true) {
                        DulcetPinnedLibraryItems()
                            .padding(.top, DulcetSpacing.sm)
                            .listRowSeparator(.hidden)
                    }
                }
            }
            Section {
                heading(.server, folds: .server)
                if !store.foldedLists.contains(.server) {
                    if store.hasServerPlaylists { row(.serverSection(.playlists)) }
                    row(.serverSection(.artists))
                    row(.serverSection(.albums))
                    row(.serverSection(.songs))
                    row(.section(.genres))
                }
            }
            if startedEmpty, let newest, newest.hasContent {
                DulcetLibraryShelf(title: DulcetStrings.newOnServer, identifier: "dulcet.serverLibrary.section.recent",
                    items: newest.items, width: width, offersAdd: true) { store.pushReaderPage(.serverSection(.recent)) }
            }
            if !library.albums.isEmpty {
                DulcetLibraryShelf(title: DulcetStrings.newInMyLibrary, identifier: "dulcet.myLibrary.section.recent",
                    items: library.albums, width: width, limit: Self.newestLimit) {
                    store.pushReaderPage(.myLibrarySection(.recent))
                }
            }
        }
        .listStyle(.plain)
        .modifier(DulcetSystemScrollChrome())
        .dulcetRefreshable(store) { refresh() }
    }

    /// How many of the person's newest albums stand on the page; the rest are behind the heading.
    private static let newestLimit = 40

    private func heading(_ place: DulcetLibraryPlace, folds list: DulcetMacSidebarSection.ID) -> some View {
        DulcetFoldingHeading(title: place.title, isFolded: store.foldedLists.contains(list), identifier: "dulcet.library.heading.\(list.rawValue)") {
            withAnimation(.snappy) { store.fold(list, !store.foldedLists.contains(list)) }
        }
        .listRowSeparator(.hidden)
    }

    private func row(_ route: DulcetReaderRoute, count: Int? = nil) -> some View {
        let name = DulcetLibraryRowName(route)
        return DulcetReaderNavigationLink(title: name.title, symbol: name.symbol, route: route,
                                          identifier: name.identifier, count: count ?? store.libraryCount(of: route))
    }

    private func open() {
        (store.librarySession?.reader as? any DulcetMyLibraryReading)?.setMyLibrarySort(.recentlyAdded)
        refresh()
    }

    private func refresh() {
        guard let session = store.librarySession else { return }
        (session.reader as? any DulcetMyLibraryReading)?.refreshMyLibrary()
    }
}

/// A heading that folds what stands under it. Its arrow always shows.
private struct DulcetFoldingHeading: View {
    let title: String
    let isFolded: Bool
    let identifier: String
    let toggle: () -> Void

    var body: some View {
        Button(action: toggle) {
            HStack(alignment: .firstTextBaseline) {
                Text(title).font(.title2.bold()).dulcetForeground(.primaryTextOnWindow)
                Spacer(minLength: DulcetSpacing.xs)
                Image(systemName: "chevron.down").font(.subheadline.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnWindow)
                    .rotationEffect(.degrees(isFolded ? -90 : 0))
            }
            .padding(.top, DulcetSpacing.xs)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(title)
        .accessibilityHint(isFolded ? DulcetStrings.unfold(title) : DulcetStrings.fold(title))
        .accessibilityAddTraits([.isHeader, .isButton])
        .accessibilityIdentifier(identifier)
    }
}

/// How a page of either library is called in the Library tab's list.
private struct DulcetLibraryRowName {
    let title: String
    let symbol: String
    let identifier: String

    init(_ route: DulcetReaderRoute) {
        switch route {
        case let .myLibrarySection(section):
            self.init(section.title, section.symbolName, "dulcet.myLibrary.section.\(section.rawValue)")
        case let .serverSection(section):
            self.init(section.title, section.symbolName, "dulcet.serverLibrary.section.\(section.rawValue)")
        case .section(.genres):
            self.init(DulcetStrings.readerGenres, DulcetLibrarySection.genres.symbolName, "dulcet.serverLibrary.section.genres")
        case .section(.favourites):
            self.init(DulcetStrings.readerFavorites, "heart", "dulcet.reader.section.favourites")
        case .downloaded: self.init(DulcetStrings.libraryDownloaded, "arrow.down.circle", "dulcet.library.downloaded")
        case .wishlist: self.init(DulcetStrings.wishlist, "arrow.down.to.line", "wishlist.destination")
        default: self.init(String(), "music.note", String())
        }
    }

    private init(_ title: String, _ symbol: String, _ identifier: String) {
        self.title = title
        self.symbol = symbol
        self.identifier = identifier
    }
}
#endif
