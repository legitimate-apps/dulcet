#if os(iOS)
import SwiftUI

/// The core's best match leads the mixed list and offers direct Play for songs and albums.
struct DulcetSearchTopResultCard: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let row: DulcetReaderSearchRow
    let accessibilityLabel: String
    let onOpen: () -> Void
    let onPlay: () -> Void
    /// The card's own music is sounding: its button reads Pause and pauses.
    var isPlaying = false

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
                    VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                        Text(result.displayTitle)
                            .font(.body.weight(.semibold))
                            .dulcetForeground(.primaryTextOnWindow)
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                        Text(detail)
                            .font(.caption)
                            .dulcetForeground(.secondaryTextOnWindow)
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .contentShape(Rectangle())
            }
            .dulcetRowButtonStyle()
            .accessibilityLabel(accessibilityLabel)
            .accessibilityIdentifier("dulcet.search.topResult")
            if hasPlay {
                Button(action: onPlay) {
                    Image(systemName: isPlaying ? "pause.fill" : "play.fill")
                        .font(.body.weight(.semibold))
                        .frame(width: DulcetMetrics.minimumTouchTarget, height: DulcetMetrics.minimumTouchTarget)
                }
                .modifier(DulcetTopResultPlayStyle())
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
        [result.kind.displayTitle, result.subtitle].filter { !$0.isEmpty }.joined(separator: " \u{00B7} ")
    }
}

private struct DulcetTopResultPlayStyle: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content.buttonStyle(.glassProminent).buttonBorderShape(.circle)
        } else {
            content.buttonStyle(.borderedProminent).buttonBorderShape(.circle)
        }
    }
}
#endif
