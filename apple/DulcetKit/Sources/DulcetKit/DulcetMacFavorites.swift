#if os(macOS)
import SwiftUI

/// Favorites on the Mac, laid out like a playlist, as Music's Favorite Songs is: a cover, the name, then the
/// songs in columns. The artists and albums marked stand between.
struct DulcetMacFavoritesPage: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let model: DulcetLibraryWindowModel
    let window: DulcetLibraryWindow
    private var title: String { DulcetStrings.readerFavorites }

    var body: some View {
        let songs = window.items.filter { $0.kind == .track }
        DulcetMacPlaylistSongs(model: model, window: window, playlistID: nil, name: title, songs: songs,
                               find: DulcetStrings.findInFavorites, sourceKind: .library, sourceID: nil) { width in
            header(songs, width: width)
            ForEach([DulcetReaderItemKind.artist, .album], id: \.self) { kind in
                let marked = window.items.filter { $0.kind == kind }
                if !marked.isEmpty { shelf(kind == .artist ? DulcetStrings.readerArtists : DulcetStrings.readerAlbums, marked) }
            }
        }
    }

    private func header(_ songs: [DulcetReaderItem], width: CGFloat) -> some View {
        let accessibilitySize = dynamicTypeSize.isAccessibilitySize
        let arrangement = DulcetDetailHeaderArrangement.forWidth(width, accessibilitySize: accessibilitySize)
        return DulcetDetailHeader(
            title: title, titleIdentifier: "dulcet.favourites.title",
            metadata: songs.isEmpty ? nil : length(of: songs),
            arrangement: arrangement,
            artworkSize: arrangement.artworkSize(width: width, accessibilitySize: accessibilitySize)
        ) { size in
            Image(systemName: "heart.fill")
                .resizable()
                .scaledToFit()
                .dulcetForeground(.accentIconOnWindow)
                .frame(width: size / 2)
                .frame(width: size, height: size)
                .background(Color.dulcetPlate, in: RoundedRectangle(
                    cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous))
                .accessibilityHidden(true)
        } credit: {
            EmptyView()
        } accessory: {
            EmptyView()
        } actions: {
            let playable = window.playableTracks
            if !playable.isEmpty {
                DulcetTrackCollectionActions(tracks: playable, sourceName: title, identifier: "dulcet.favourites")
            }
        }
    }

    private func length(of songs: [DulcetReaderItem]) -> String {
        let count = DulcetStrings.readerCount(.tracks, songs.count)
        let durations = songs.compactMap(\.duration)
        let runtime = durations.count == songs.count ? DulcetPlaylistPresentation.runtime(durations.reduce(.zero, +)) : nil
        return runtime.map { DulcetStrings.playlistLength(songs: count, runtime: $0) } ?? count
    }

    private func shelf(_ name: String, _ items: [DulcetReaderItem]) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            Text(name).font(.title3.weight(.semibold)).accessibilityAddTraits(.isHeader)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: DulcetSpacing.md) {
                    ForEach(items) { DulcetReaderTile(item: $0, width: DulcetMetrics.macFavoriteTileWidth) }
                }
            }
            .scrollClipDisabled()
        }
        .padding(.top, DulcetSpacing.md)
    }
}
#endif
