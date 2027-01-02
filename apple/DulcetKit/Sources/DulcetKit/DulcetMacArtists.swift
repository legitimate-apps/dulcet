#if os(macOS)
import SwiftUI

/// The artists, and beside them the page of the one chosen, as in Music.
struct DulcetMacArtistColumns: View {
    @Environment(DulcetPresentationStore.self) private var store
    let artists: [DulcetReaderItem]
    let title: String
    /// My Library's artists open on what the person has of them; the server's on everything there is.
    var isMyLibrary = false
    @ScaledMetric(relativeTo: .body) private var scaledArtworkSize = DulcetMetrics.macArtistRowArtworkSize

    var body: some View {
        DulcetMacListAndPage(items: artists, title: title, find: DulcetStrings.findInArtists,
                             symbol: "music.mic", chooseOne: DulcetStrings.artistsChooseOne, identifier: "dulcet.artists.list",
                             rowContentHeight: DulcetMacArtistRow.artworkSize(scaledArtworkSize) + 2 * DulcetSpacing.xs,
                             order: store.librarySession?.libraryDepth.sorts[isMyLibrary ? "myLibrary.artists" : "artists"] ?? "",
                             left: store.sidebarMemory?.artist, onShow: { store.sidebarMemory?.artist = $0 },
                             all: .init(DulcetStrings.allArtists, symbol: "music.mic")) { artist, choose in
            DulcetMacArtistRow(artist: artist, onPress: choose)
        } page: { id in
            if id == DulcetMacAllRow.id {
                DulcetMacAllArtistsPage(artists: artists, listTitle: title, isMyLibrary: isMyLibrary)
            } else if isMyLibrary {
                DulcetLibraryArtistPage(id: id, listTitle: title)
            } else {
                DulcetReaderArtistPage(id: id, listTitle: title)
            }
        }
    }
}

/// A list of names, and beside it the page of the one chosen.
struct DulcetMacListAndPage<Row: View, Page: View>: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let items: [DulcetReaderItem]
    let title: String
    let find: String
    /// What the page says before anything is chosen.
    let symbol: String
    let chooseOne: String
    let identifier: String
    /// How tall a row's own content is. A list guesses 24 points for every row it has not drawn, and measures again
    /// whenever its rows change: with names above the ones on screen, they would slide for seconds.
    let rowContentHeight: CGFloat
    var order = ""
    /// The one that was open when the page was left.
    var left: DulcetProviderItemID? = nil
    var onShow: (DulcetProviderItemID) -> Void = { _ in }
    /// The row over the names whose page has all of them.
    var all: DulcetMacAllRow? = nil
    @ViewBuilder let row: (DulcetReaderItem, _ choose: @escaping () -> Void) -> Row
    @ViewBuilder let page: (DulcetProviderItemID) -> Page
    @State private var chosen: DulcetProviderItemID?
    /// The one whose page is open. It follows the choice once the arrow keys come to rest: every page
    /// passed on the way would be read from the server.
    @State private var shown: DulcetProviderItemID?
    @State private var text = ""

    var body: some View {
        GeometryReader { geometry in
            HStack(spacing: 0) {
                list.frame(width: DulcetMacColumnWidth.list(in: geometry.size.width, largeText: dynamicTypeSize.isAccessibilitySize))
                Divider().ignoresSafeArea()
                Group {
                    if let shown {
                        page(shown).id(shown)
                    } else {
                        DulcetStateMessage(symbol: symbol, title: chooseOne)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
        .dulcetNavigationTitle(title)
        .dulcetMacFind($text, title: find)
        .task(id: chosen) {
            guard let chosen, chosen != shown else { return }
            if shown != nil { try? await Task.sleep(for: .milliseconds(150)) }
            guard !Task.isCancelled else { return }
            shown = chosen
            onShow(chosen)
        }
    }

    private var list: some View {
        ScrollViewReader { proxy in
            let found = DulcetMacTypedWords(text).find(in: items)
            let all = text.isEmpty ? all : nil
            List(selection: $chosen) {
                if let all {
                    all.frame(height: rowContentHeight)
                        .accessibilityAction(.default) { chosen = DulcetMacAllRow.id }
                        .tag(DulcetMacAllRow.id)
                }
                ForEach(found) { item in
                    row(item) { chosen = item.id }
                        .contextMenu { DulcetReaderItemMenuItems(item: item) }
                        .dulcetSongShareHost()
                }
            }
            .listStyle(.inset)
            .environment(\.defaultMinListRowHeight, rowContentHeight + DulcetMetrics.macInsetListRowMargins)
            .background {
                DulcetMacListKeepsPlace(ids: (all == nil ? [] : [DulcetMacAllRow.id]) + found.map(\.id),
                                        rowHeight: rowContentHeight + DulcetMetrics.macInsetListRowMargins,
                                        shows: order + "\n" + text)
            }
            // Not the table's own search: it starts under the marked row, and a page opening between two letters
            // could leave it on another artist than the page beside it.
            .dulcetMacTyping { typed in
                guard let named = DulcetMacAlbumNames.album(typed, in: found) else { return }
                chosen = named
                proxy.scrollTo(named)
            }
            .overlay { if found.isEmpty { DulcetMacNothingFound() } }
            .scrollContentBackground(.hidden)
            .accessibilityLabel(title)
            .accessibilityIdentifier(identifier)
            .onAppear {
                guard chosen == nil, let left, left == DulcetMacAllRow.id && all != nil || items.contains(where: { $0.id == left }) else { return }
                chosen = left
                proxy.scrollTo(left, anchor: .center)
            }
        }
    }
}

/// "All Artists", the first row of the list, as in Music.
struct DulcetMacAllRow: View {
    static let id = DulcetProviderItemID(providerInstanceID: "", rawID: "all")
    let title: String
    let symbol: String

    init(_ title: String, symbol: String) { (self.title, self.symbol) = (title, symbol) }

    var body: some View {
        HStack(spacing: DulcetSpacing.xs) {
            // In the row's own colour, which turns white on the selection.
            Image(systemName: symbol)
                .font(.title2)
                .frame(width: DulcetMetrics.macArtistRowArtworkSize)
                .accessibilityHidden(true)
            Text(title).font(.body).lineLimit(1)
            Spacer(minLength: 0)
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(title)
        .accessibilityAddTraits(.isButton)
        .accessibilityIdentifier("dulcet.library.all")
    }
}

/// Every artist after the other, each with their albums and the songs of them.
struct DulcetMacAllArtistsPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let artists: [DulcetReaderItem]
    let listTitle: String
    let isMyLibrary: Bool

    var body: some View {
        if isMyLibrary { mine } else { server }
    }

    private var mine: some View {
        GeometryReader { geometry in
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
            let found = store.librarySession.map { DulcetLibraryArtistAlbum.albumsByArtist(in: $0) } ?? [:]
            ScrollView {
                LazyVStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                    ForEach(artists) { artist in
                        if let albums = found[artist.id], !albums.isEmpty {
                            DulcetAlbumsHeader(title: artist.displayTitle, identifier: "dulcet.artists.all") { shuffle in
                                store.playMyLibraryArtist(artist, albums, shuffle: shuffle)
                            } menu: {
                                DulcetLibraryArtistMenu(artist: artist)
                            }
                            ForEach(albums) { album in
                                DulcetLibraryArtistAlbumView(album: album, width: geometry.size.width - 2 * inset)
                            }
                        }
                    }
                }
                .padding(.horizontal, inset)
                .padding(.vertical, DulcetSpacing.lg)
            }
            .modifier(DulcetSystemScrollChrome())
        }
        .accessibilityIdentifier("dulcet.artists.all")
    }

    private var server: some View {
        DulcetReaderScreen(query: .albums(.alphabeticalByArtist)) { model in
            DulcetReaderPage(title: listTitle, windowModel: model) { width in
                DulcetReaderListBody(model: model) { window in
                    LazyVStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                        ForEach(Array(window.items.enumerated()), id: \.element.id) { index, album in
                            VStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                                if index == 0 || window.items[index - 1].artistID != album.artistID {
                                    header(of: album)
                                }
                                DulcetLibraryArtistAlbumView(
                                    album: .init(item: album, songs: nil, isMyLibrary: false),
                                    width: width - 2 * DulcetLibraryMetrics.horizontalInset(forWidth: width)
                                )
                            }
                            .id(album.id)
                            .dulcetReaderRow(index, in: model)
                        }
                    }
                }
            }
        }
        .accessibilityIdentifier("dulcet.artists.all")
    }

    private func header(of album: DulcetReaderItem) -> some View {
        let artist = artists.first { $0.id == album.artistID }
        return DulcetAlbumsHeader(title: artist?.displayTitle ?? album.artistName ?? "", identifier: "dulcet.artists.all",
                                  isEmpty: album.artistID == nil) { shuffle in
            guard let id = album.artistID else { return }
            let stillWanted = store.beginReaderPlay()
            store.librarySession?.resolveTracks(of: .artist(rawID: id.rawID)) { _, window in
                guard stillWanted() else { return }
                store.playArtist(id: id, name: window.header?.displayTitle ?? album.artistName ?? "", topSongs: [],
                                 albums: window.items.filter { $0.kind == .album }, shuffle: shuffle)
            }
        } menu: {
            if let artist { DulcetReaderItemMenuItems(item: artist) }
        }
    }
}

enum DulcetMacColumnWidth {
    /// Music's width, and less of a window that has less to give.
    static func list(in available: CGFloat, largeText: Bool) -> CGFloat {
        min(max(available / 3, DulcetMetrics.macArtistListMinWidth),
            largeText ? DulcetMetrics.macArtistListLargeTextWidth : DulcetMetrics.macArtistListWidth)
    }
}

private struct DulcetMacArtistRow: View {
    @ScaledMetric(relativeTo: .body) private var scaledArtworkSize = DulcetMetrics.macArtistRowArtworkSize
    let artist: DulcetReaderItem
    /// For VoiceOver's press; a click is the list's own.
    let onPress: () -> Void

    static func artworkSize(_ scaled: CGFloat) -> CGFloat { min(scaled, DulcetMetrics.macArtistRowArtworkSize * 2) }
    private var artworkSize: CGFloat { Self.artworkSize(scaledArtworkSize) }

    var body: some View {
        HStack(spacing: DulcetSpacing.xs) {
            DulcetArtworkView(artwork: artist.artwork, size: artworkSize, role: .artist)
                .clipShape(Circle())
            Text(artist.displayTitle).font(.body).lineLimit(1)
            Spacer(minLength: 0)
        }
        .padding(.vertical, DulcetSpacing.xs)
        .contentShape(Rectangle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(artist.displayTitle)
        .accessibilityAddTraits(.isButton)
        .accessibilityAction(.default, onPress)
        .accessibilityIdentifier("dulcet.library.artist")
    }
}
#endif
