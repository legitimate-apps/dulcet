#if os(macOS)
import SwiftUI

/// The genres, and beside them the albums of the one chosen, as in Music.
struct DulcetMacGenreColumns: View {
    let genres: [DulcetReaderItem]
    let title: String

    var body: some View {
        DulcetMacListAndPage(items: genres, title: title, find: DulcetStrings.findInGenres,
                             symbol: "guitars", chooseOne: DulcetStrings.genresChooseOne, identifier: "dulcet.genres.list",
                             rowContentHeight: DulcetMetrics.rowMinHeight(artwork: true)) { genre, choose in
            Text(genre.displayTitle)
                .font(.body)
                .lineLimit(1)
                .frame(maxWidth: .infinity, minHeight: DulcetMetrics.rowMinHeight(artwork: true), alignment: .leading)
                .contentShape(Rectangle())
                .accessibilityAddTraits(.isButton)
                .accessibilityAction(.default, choose)
                .accessibilityIdentifier("dulcet.library.genre")
        } page: { id in
            if let genre = genres.first(where: { $0.id == id }) {
                DulcetMacGenrePage(name: genre.displayTitle, songCount: genre.songCount, listTitle: title)
            }
        }
    }
}

/// A genre: its albums, each with its songs.
struct DulcetMacGenrePage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let name: String
    var songCount: Int? = nil
    /// The list it stands beside keeps the window's title.
    var listTitle: String? = nil

    var body: some View {
        DulcetReaderScreen(query: .albumsByGenre(name), showsDestinationStatus: listTitle == nil) { model in
            DulcetReaderPage(title: listTitle ?? name, titleInHeader: listTitle == nil, windowModel: model) { width in
                DulcetAlbumsHeader(title: name, summary: summary(model.window), identifier: "dulcet.genre",
                                      isEmpty: isEmpty(model.window)) { shuffle in
                    play(shuffle: shuffle)
                } menu: {
                    Button(DulcetStrings.play, systemImage: "play") { play(shuffle: false) }
                    Button(DulcetStrings.shuffle, systemImage: "shuffle") { play(shuffle: true) }
                }
                DulcetReaderListBody(model: model) { window in
                    LazyVStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                        ForEach(Array(window.items.enumerated()), id: \.element.id) { index, album in
                            DulcetLibraryArtistAlbumView(
                                album: .init(item: album, songs: nil, isMyLibrary: false, namesArtist: true),
                                width: width - 2 * DulcetLibraryMetrics.horizontalInset(forWidth: width)
                            )
                            .id(album.id)
                            .dulcetReaderRow(index, in: model)
                        }
                    }
                    .padding(.top, DulcetSpacing.md)
                }
            }
        }
    }

    /// Nothing to play, known only once the page has its answer.
    private func isEmpty(_ window: DulcetLibraryWindow?) -> Bool {
        guard let window else { return false }
        return window.items.isEmpty && window.freshness != .loading && window.itemsState != .loading
    }

    private func summary(_ window: DulcetLibraryWindow?) -> String {
        [window?.total.map { DulcetStrings.readerCount(.albums, $0) }, songCount.map { DulcetStrings.readerCount(.tracks, $0) }]
            .compactMap { $0 }.formatted(.list(type: .and, width: .narrow))
    }

    private func play(shuffle: Bool) {
        let stillWanted = store.beginReaderPlay()
        store.librarySession?.resolveTracks(of: .songsByGenre(name)) { tracks, _ in
            guard stillWanted() else { return }
            store.playReaderTracks(tracks, shuffle: shuffle, sourceKind: .library, sourceID: nil, sourceName: name)
        }
    }
}
#endif
