#if os(macOS)
import SwiftUI

/// Downloaded on the Mac: what is on it, as albums, artists, playlists or the table of songs, each with the
/// find field and Shuffle in the toolbar like the library's other pages.
struct DulcetMacDownloadedPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    @SceneStorage("dulcet.downloaded.section") private var section = DulcetDownloadedSection.albums
    @State private var text = ""
    private static let category = "downloaded"
    private var title: String { DulcetStrings.libraryDownloaded }
    private var lacksSpace: Bool { store.downloadsLackSpace }

    var body: some View {
        DulcetReaderScreen(query: .downloaded) { songs in
            let playable = songs.window?.playableTracks ?? []
            let isEmpty = songs.window?.items.isEmpty == true
            VStack(spacing: 0) {
                if !isEmpty {
                    Picker(title, selection: $section) {
                        ForEach(DulcetDownloadedSection.allCases) { Text($0.title).tag($0) }
                    }
                    .pickerStyle(.segmented)
                    .labelsHidden()
                    .fixedSize()
                    .padding(.vertical, DulcetSpacing.sm)
                    .accessibilityIdentifier("dulcet.downloaded.section")
                }
                if store.hasStoppedDownloads {
                    DulcetDownloadButton(action: store.retryStoppedDownloads)
                        .accessibilityIdentifier("dulcet.downloaded.retry")
                        .padding(.vertical, DulcetSpacing.sm)
                }
                if lacksSpace, !isEmpty {
                    DulcetNotEnoughSpaceLine().padding(.vertical, DulcetSpacing.sm)
                }
                if section == .songs || isEmpty { songList(songs) } else {
                    DulcetMacDownloadedCollection(section: section, title: title, typed: DulcetMacTypedWords(text)).id(section)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Color.dulcetWindow)
            .dulcetForeground(.primaryTextOnWindow)
            .dulcetNavigationTitle(title)
            .dulcetReaderFreshness(songs.window?.freshness)
            .dulcetPageBarItem(.action, isShown: !isEmpty) {
                Button(DulcetStrings.libraryShuffleAll, systemImage: "shuffle") {
                    store.playReaderTracks(playable, shuffle: true, sourceKind: .library, sourceID: nil, sourceName: title)
                }
                .help(DulcetStrings.libraryShuffleAll)
                .disabled(playable.isEmpty)
                .accessibilityIdentifier("dulcet.songs.shuffleAll")
            }
            .dulcetPageBarItem(.sort, isShown: section == .songs && !isEmpty) {
                Menu(DulcetStrings.readerSortBy, systemImage: "arrow.up.arrow.down") {
                    DulcetLibraryCategoryControls(category: Self.category, menuPresentation: true, offersFilter: false)
                }
                .dulcetToolbarMenuTint()
                .accessibilityIdentifier("dulcet.downloaded.sort")
            }
            .dulcetMacFind($text, title: section.findTitle, isShown: !isEmpty)
        }
        .onChange(of: section) { _, _ in text = "" }
    }

    @ViewBuilder private func songList(_ model: DulcetLibraryWindowModel) -> some View {
        let songs = model.window?.items ?? []
        let typed = DulcetMacTypedWords(text)
        let found = typed.find(in: songs)
        if songs.isEmpty {
            DulcetReaderPage(title: title) { _ in
                DulcetReaderListBody(model: model, emptyState: DulcetDownloadedPage.emptyState(lacksSpace: lacksSpace)) { _ in EmptyView() }
            }
        } else if found.isEmpty {
            DulcetMacNothingFound().frame(maxHeight: .infinity)
        } else {
            DulcetMacSongTable(songs: found, sort: store.librarySession?.libraryDepth.sorts[Self.category] ?? "title",
                               category: Self.category, sourceName: title, typed: typed.text)
                .dulcetMacTypingGoesToList()
        }
    }
}

/// Downloaded albums or playlists as covers, artists as rows.
private struct DulcetMacDownloadedCollection: View {
    let section: DulcetDownloadedSection
    let title: String
    let typed: DulcetMacTypedWords

    var body: some View {
        DulcetReaderScreen(query: section.query) { model in
            DulcetReaderPage(title: title) { width in
                DulcetReaderListBody(model: model, emptyState: section.emptyState) { window in
                    let found = typed.find(in: window.items)
                    if found.isEmpty, !window.items.isEmpty {
                        DulcetMacNothingFound()
                    } else if section == .artists {
                        LazyVStack(alignment: .leading, spacing: 0) {
                            ForEach(found) { item in
                                DulcetReaderListRow(item: item)
                                DulcetTrackListSeparator()
                            }
                        }
                    } else {
                        // An album opened here shows what is downloaded of it, as Music's Downloaded does.
                        DulcetArtworkGrid(items: found, width: width) { item, _, size in
                            DulcetReaderTile(item: item, width: size, titleLineLimit: section == .playlists ? 2 : 1,
                                             opens: item.kind == .album ? .downloadedAlbum(item.id) : item.route)
                        }
                    }
                }
            }
        }
    }
}

private extension DulcetDownloadedSection {
    /// Songs are here, but none in this kind of list.
    var emptyState: DulcetReaderEmptyState {
        let title = switch self {
        case .albums: DulcetStrings.noAlbums
        case .artists: DulcetStrings.noArtists
        case .playlists: DulcetStrings.readerNoPlaylists
        case .songs: DulcetStrings.downloadedEmptyTitle
        }
        return DulcetReaderEmptyState(title: title, hint: nil, systemImage: "arrow.down.circle")
    }

    var findTitle: String {
        switch self {
        case .albums: DulcetStrings.findInAlbums
        case .artists: DulcetStrings.findInArtists
        case .playlists: DulcetStrings.findInPlaylists
        case .songs: DulcetStrings.findInSongs
        }
    }
}
#endif
