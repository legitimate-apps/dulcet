#if os(macOS)
import SwiftUI

enum DulcetMacArtistMetrics {
    /// The cover of the playlist beside Top Songs: as tall as the songs in a column.
    static let playlistArtworkSize: CGFloat = 132
    static let playlistColumnWidth: CGFloat = 280
    /// The page's width, less its insets, from which the playlist stands beside the songs.
    static let besideWidth: CGFloat = 640
    static let songColumnMinWidth: CGFloat = 280
    static let nextColumnPeek: CGFloat = 24
    static let songsBesidePlaylist = 3
    static let songsAlone = 4

    /// Whole columns of songs across `width`, and a peek of the next where there are more.
    static func songColumnWidth(across width: CGFloat, columns: Int) -> CGFloat {
        let fitting = max(1, Int((width + DulcetSpacing.lg) / (songColumnMinWidth + DulcetSpacing.lg)))
        let peek = columns > fitting ? nextColumnPeek + DulcetSpacing.lg : 0
        let shown = CGFloat(min(fitting, columns))
        return (width - peek - DulcetSpacing.lg * (shown - 1)) / shown
    }
}

/// The first row under an artist's photo: their playlist and their top songs beside it, as in Music.
struct DulcetMacArtistTop: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let id: DulcetProviderItemID
    let model: DulcetLibraryWindowModel
    let width: CGFloat

    private var inset: CGFloat { DulcetLibraryMetrics.horizontalInset(forWidth: width) }
    private var room: CGFloat { width - inset * 2 }

    var body: some View {
        let hasSongs = DulcetArtistTopSongs.showsSection(model.window)
        let recipe = store.playlistMaker?.recipe(ofArtist: id.rawID)
        if let recipe, hasSongs, room >= DulcetMacArtistMetrics.besideWidth, !dynamicTypeSize.isAccessibilitySize {
            HStack(alignment: .top, spacing: DulcetSpacing.lg) {
                DulcetMacFeaturedPlaylist(recipe: recipe)
                    .frame(width: DulcetMacArtistMetrics.playlistColumnWidth, alignment: .leading)
                songs(across: room - DulcetMacArtistMetrics.playlistColumnWidth - DulcetSpacing.lg,
                      perColumn: DulcetMacArtistMetrics.songsBesidePlaylist)
            }
            .padding(.bottom, DulcetSpacing.md)
        } else {
            if hasSongs {
                songs(across: room, perColumn: DulcetMacArtistMetrics.songsAlone).padding(.bottom, DulcetSpacing.md)
            }
            DulcetArtistPlaylistRow(id: id).padding(.bottom, DulcetSpacing.md)
        }
    }

    @ViewBuilder private func songs(across width: CGFloat, perColumn: Int) -> some View {
        if let window = model.window {
            let items = DulcetArtistTopSongs.displayItems(window.items)
            let columns = stride(from: 0, to: items.count, by: perColumn).map { $0 }
            let columnWidth = DulcetMacArtistMetrics.songColumnWidth(across: width, columns: columns.count)
            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                if items.count > perColumn {
                    DulcetShelfHeader(title: DulcetStrings.libraryTopSongs, identifier: "dulcet.artist.topSongs.seeAll") {
                        store.pushReaderPage(.artistTopSongs(id))
                    }
                } else {
                    DulcetMacShelfTitle(title: DulcetStrings.libraryTopSongs)
                }
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(alignment: .top, spacing: DulcetSpacing.lg) {
                        ForEach(columns, id: \.self) { start in
                            VStack(alignment: .leading, spacing: 0) {
                                ForEach(start..<min(start + perColumn, items.count), id: \.self) { index in
                                    DulcetReaderTrackRow(item: items[index], index: index + 1, showsIndex: false,
                                                         showsArtist: false, showsDuration: false) { track in
                                        store.playReaderTracks(window.playableTracks, startingAt: track, sourceKind: .artist,
                                                               sourceID: id, sourceName: DulcetStrings.libraryTopSongs)
                                    }
                                    .dulcetSongRowSeparator(above: index > start, songRowShowingIndex: false, artwork: true)
                                }
                            }
                            .frame(width: columnWidth)
                        }
                    }
                    .scrollTargetLayout()
                }
                .scrollTargetBehavior(.viewAligned)
                // Past the page's inset to the window's edge, as the shelves below run.
                .contentMargins(.trailing, inset, for: .scrollContent)
                .frame(width: width + inset)
            }
            .padding(.trailing, -inset)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.artist.topSongs")
        }
    }
}

/// What stands under the photo comes at once with Top Songs, which would push the albums down if they came after them.
/// Songs that take longer are not waited for.
struct DulcetMacArrivesTogether<Content: View>: View {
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

/// An artist's "… Essentials" as Music shows a featured playlist: its cover, its name, one button.
private struct DulcetMacFeaturedPlaylist: View {
    @Environment(DulcetPresentationStore.self) private var store
    let recipe: DulcetPlaylistRecipe

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            DulcetMacShelfTitle(title: DulcetStrings.artistFeaturedPlaylist)
            Button { store.openPlaylistRecipe(recipe) } label: {
                HStack(spacing: DulcetSpacing.md) {
                    DulcetPlaylistRecipeArtwork(recipe: recipe, size: DulcetMacArtistMetrics.playlistArtworkSize)
                    Text(recipe.displayTitle)
                        .font(.headline)
                        .dulcetForeground(.primaryTextOnWindow)
                        .multilineTextAlignment(.leading)
                        .lineLimit(3)
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(recipe.isOutline ? DulcetStrings.playlistMakeNamed(recipe.displayTitle) : recipe.displayTitle)
            .accessibilityIdentifier("dulcet.artist.essentials")
        }
    }
}

/// A shelf's name where there is nothing more behind it.
private struct DulcetMacShelfTitle: View {
    let title: String

    var body: some View {
        Text(title).font(.title2.bold()).dulcetForeground(.primaryTextOnWindow).accessibilityAddTraits(.isHeader)
    }
}

/// Releases side by side under a heading, which opens all of them once they no longer fit.
struct DulcetMacReleaseShelf: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let title: String
    let identifier: String
    let items: [DulcetReaderItem]
    let width: CGFloat
    let seeAll: () -> Void

    var body: some View {
        let tileWidth = DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: dynamicTypeSize.isAccessibilitySize)
        let room = width - DulcetLibraryMetrics.horizontalInset(forWidth: width) * 2
        let taken = CGFloat(items.count) * (tileWidth + DulcetLibraryMetrics.shelfTileSpacing) - DulcetLibraryMetrics.shelfTileSpacing
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if taken > room {
                DulcetShelfHeader(title: title, identifier: "\(identifier).all", onSeeAll: seeAll)
            } else {
                DulcetMacShelfTitle(title: title)
            }
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                    ForEach(items) { item in
                        DulcetReaderTile(item: item, width: tileWidth, subtitle: item.displayReleaseText ?? DulcetStrings.libraryDateUnknown,
                                         showsLibraryButtonOnCover: true)
                    }
                }
                .padding(.vertical, DulcetSpacing.xs)
            }
            .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
        }
        .padding(.bottom, DulcetSpacing.md)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(identifier)
    }
}

/// An artist's releases, a shelf for each kind.
struct DulcetMacArtistShelves: View {
    @Environment(DulcetPresentationStore.self) private var store
    let id: DulcetProviderItemID
    let items: [DulcetReaderItem]
    let width: CGFloat

    var body: some View {
        ForEach(DulcetArtistDiscography.groups, id: \.self) { group in
            let releases = items.filter { DulcetArtistDiscography.group(for: $0) == group }
            if !releases.isEmpty {
                DulcetMacReleaseShelf(title: DulcetArtistDiscography.title(group), identifier: "dulcet.artist.\(group)",
                                      items: releases, width: width) {
                    store.pushReaderPage(.artistReleases(id, group: group))
                }
            }
        }
    }
}

/// All of an artist's releases of one kind.
struct DulcetMacArtistReleasesPage: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let id: DulcetProviderItemID
    let group: String

    var body: some View {
        DulcetReaderScreen(query: .artist(rawID: id.rawID), showsDestinationStatus: true) { model in
            DulcetReaderPage(title: DulcetArtistDiscography.title(group)) { width in
                DulcetReaderListBody(model: model) { window in
                    let grid = DulcetResponsiveGridLayout.covers(
                        availableWidth: width - DulcetLibraryMetrics.horizontalInset(forWidth: width) * 2,
                        compact: false, accessibility: dynamicTypeSize.isAccessibilitySize
                    )
                    LazyVGrid(columns: grid.gridItems, alignment: .leading, spacing: DulcetSpacing.md) {
                        ForEach(window.items.filter { DulcetArtistDiscography.group(for: $0) == group }) { item in
                            DulcetReaderTile(item: item, width: grid.tileWidth,
                                             subtitle: item.displayReleaseText ?? DulcetStrings.libraryDateUnknown,
                                             showsLibraryButtonOnCover: true)
                        }
                    }
                }
            }
            .navigationSubtitle(model.window?.header?.displayTitle ?? String())
        }
    }
}

/// Under an album's songs: what else there is by its artist.
struct DulcetMacMoreByArtist: View {
    @Environment(DulcetPresentationStore.self) private var store
    let album: DulcetReaderItem
    let width: CGFloat

    /// Whose album it is; one by many has nobody to show more of.
    private var artist: (id: DulcetProviderItemID, name: String)? {
        guard let credit = album.credits.first(where: { $0.id != nil }), let id = credit.id, credit.name != "Various Artists" else { return nil }
        return (id, credit.name)
    }

    var body: some View {
        if let artist {
            DulcetReaderScreen(query: .artist(rawID: artist.id.rawID)) { model in
                let others = (model.window?.items ?? []).filter {
                    $0.kind == .album && $0.id != album.id && DulcetArtistDiscography.group(for: $0) != "appearsOn"
                }
                DulcetMacLateShelf {
                    if !others.isEmpty {
                        DulcetMacReleaseShelf(title: DulcetStrings.moreBy(artist.name), identifier: "dulcet.album.moreBy",
                                              items: others, width: width) {
                            store.pushReaderPage(.artist(artist.id))
                        }
                        .padding(.top, DulcetSpacing.lg)
                    }
                }
            }
        }
    }
}

/// Room for a shelf that may turn out empty: a page asks for a row only once the row is there.
private struct DulcetMacLateShelf<Shelf: View>: View {
    @ViewBuilder let shelf: () -> Shelf

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Color.clear.frame(height: 0)
            shelf()
        }
    }
}

/// The last row of an artist's page: who else here sounds like them, from three on.
struct DulcetMacSimilarArtists: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let id: DulcetProviderItemID
    let width: CGFloat
    private static let fewest = 3

    var body: some View {
        DulcetReaderScreen(query: .similarArtists(rawID: id.rawID)) { model in
            let artists = (model.window?.items ?? []).filter { $0.kind == .artist }
            DulcetMacLateShelf {
                if artists.count >= Self.fewest {
                    let tileWidth = DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: dynamicTypeSize.isAccessibilitySize)
                    VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                        DulcetMacShelfTitle(title: DulcetStrings.artistSimilar)
                        ScrollView(.horizontal, showsIndicators: false) {
                            LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                                ForEach(artists) { DulcetReaderTile(item: $0, width: tileWidth, subtitle: String()) }
                            }
                            .padding(.vertical, DulcetSpacing.xs)
                        }
                        .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
                    }
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("dulcet.artist.similar")
                }
            }
        }
    }
}
#endif
