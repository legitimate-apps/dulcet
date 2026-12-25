#if os(iOS)
import SwiftUI

/// The core's best match leads the mixed list and offers direct Play for songs and albums.
struct DulcetSearchTopResultCard<MenuItems: View>: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let row: DulcetReaderSearchRow
    let lyric: DulcetSearchLyric?
    let accessibilityLabel: String
    var addTarget: DulcetFavouriteTarget?
    let marksOnDevice: Bool
    let onOpen: () -> Void
    let onPlay: () -> Void
    /// The card's own music is sounding: its button reads Pause and pauses.
    var isPlaying = false
    @ViewBuilder let menuItems: () -> MenuItems

    private var result: DulcetSearchResult { row.result }
    private var unavailableOffline: Bool { row.isUnavailableOffline }
    /// An artist opens its page; a song or an album plays.
    private var hasPlay: Bool { result.kind != .artist && !unavailableOffline }

    var body: some View {
        let artworkSize = DulcetSongRowMetrics().artworkSize
        let identityLayout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs))
            : AnyLayout(HStackLayout(spacing: DulcetSpacing.xs))
        HStack(spacing: DulcetSpacing.xs) {
            Button(action: onOpen) {
                identityLayout {
                    DulcetArtworkView(
                        artwork: result.artwork, size: artworkSize,
                        muted: unavailableOffline, role: result.kind == .artist ? .artist : .cover
                    )
                    .clipShape(result.kind == .artist
                        ? AnyShape(Circle())
                        : AnyShape(RoundedRectangle(
                            cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: artworkSize),
                            style: .continuous)))
                    .opacity(unavailableOffline ? DulcetMetrics.unavailableArtworkOpacity : 1)
                    VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                        Text(result.displayTitle)
                            .font(.body.weight(.semibold))
                            .dulcetForeground(unavailableOffline ? .secondaryTextOnWindow : .primaryTextOnWindow)
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                        Text(detail)
                            .font(.caption)
                            .dulcetForeground(.secondaryTextOnWindow)
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                        lyric
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .contentShape(Rectangle())
            }
            .dulcetRowButtonStyle()
            .accessibilityLabel(accessibilityLabel)
            .accessibilityValue(trackAccessibilityValue)
            .accessibilityIdentifier("dulcet.search.topResult")
            .contextMenu(menuItems: menuItems)
            .dulcetSongShareHost()
            .modifier(DulcetSearchRowQueueDrag(result: result, isUnavailableOffline: unavailableOffline))
            DulcetSearchRestButton(result: result)
            if let addTarget {
                DulcetMyLibraryButton(target: addTarget, albumRawID: result.albumID?.rawID, style: .glyph, itemTitle: result.displayTitle)
            }
            if hasPlay {
                Button(action: onPlay) {
                    Image(systemName: isPlaying ? "pause.fill" : "play.fill")
                        .font(.body.weight(.semibold))
                        .frame(width: DulcetMetrics.minimumTouchTarget, height: DulcetMetrics.minimumTouchTarget)
                }
                .buttonStyle(.dulcetProminentGlass)
                .buttonBorderShape(.circle)
                .accessibilityLabel(isPlaying ? DulcetStrings.pause : DulcetStrings.play)
                .accessibilityIdentifier("dulcet.search.topResult.play")
            }
        }
        .padding(DulcetSpacing.xs)
        .background(Color.dulcetControl, in: RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous))
        .padding(.bottom, DulcetSpacing.xs)
    }

    /// What it is, then whose: "Song · Pavement", "Album · Soccer Mommy", "Artist".
    private var detail: String {
        DulcetStrings.searchResultSubtitle(kind: result.kind.displayTitle, detail: result.subtitle)
    }

    private var trackAccessibilityValue: String {
        guard result.kind == .track else { return "" }
        if unavailableOffline { return DulcetStrings.readerNotAvailableOffline }
        return [
            result.duration == nil ? nil : result.duration.dulcetDuration,
            marksOnDevice ? DulcetStrings.readerSearchRowDevice : nil,
        ].compactMap { $0 }.joined(separator: ", ")
    }
}
#endif
