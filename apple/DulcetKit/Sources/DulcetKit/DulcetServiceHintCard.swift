#if os(iOS) || os(macOS)
import SwiftUI

/// The hint that a station would play new songs with a streaming service, wearing the covers of the songs it means:
/// over the lower part of the player's cover, and above the small player on a page.
struct DulcetServiceHintCard: View {
    enum Place { case player, page }

    let place: Place
    @Environment(DulcetPresentationStore.self) private var store
    @ScaledMetric(relativeTo: .callout) private var wordsWidth = DulcetMetrics.serviceHintWordsWidth

    private var hint: DulcetServiceHint { store.serviceHint }

    var body: some View {
        Group {
            switch place {
            case .player: onCover
            case .page: abovePlayer
            }
        }
        // It stands on something else and passes, like the notices, so its text stops growing where theirs does,
        // and on a cover, which large text makes smaller, before that.
        .dynamicTypeSize(...(place == .player ? .xxxLarge : DulcetPlaybackNoticeStack.largestTextSize))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.service-hint")
    }

    // MARK: On the player's cover

    private var onCover: some View {
        // A small phone's cover, or large text, leaves out what the button can do without.
        ViewThatFits(in: [.horizontal, .vertical]) {
            onCover(covers: 3, names: true)
            onCover(covers: 3, names: false)
            onCover(covers: 1, names: true)
            onCover(covers: 1, names: false)
            onCover(covers: 0, names: false)
            onCover(covers: 0, names: false, isShort: true)
        }
        .background {
            let shape = RoundedRectangle(cornerRadius: DulcetMetrics.serviceHintCornerRadius, style: .continuous)
            shape.fill(.ultraThinMaterial)
                .overlay { shape.fill(Color.black.opacity(0.6)) }
                .overlay { shape.stroke(Color.white.opacity(0.22), lineWidth: 0.5) }
        }
        .environment(\.colorScheme, .dark)
        .tint(.white)
    }

    private func onCover(covers: Int, names: Bool, isShort: Bool = false) -> some View {
        VStack(spacing: DulcetSpacing.sm) {
            HStack(alignment: .top, spacing: DulcetSpacing.sm) {
                HStack(spacing: DulcetSpacing.sm) {
                    fan(covers, size: DulcetMetrics.serviceHintCoverSize, overlap: DulcetMetrics.serviceHintCoverOverlap)
                    Text(isShort ? DulcetStrings.serviceHintTitle : DulcetStrings.serviceHintStation)
                        .font(.callout.weight(.semibold))
                        .dulcetForeground(.primaryTextOnArtworkTint)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(idealWidth: wordsWidth, maxWidth: .infinity, alignment: .leading)
                }
                close(.primaryTextOnArtworkTint, fill: .white.opacity(0.16))
            }
            VStack(spacing: DulcetSpacing.xs) {
                Button { hint.connect() } label: {
                    Text(DulcetStrings.serviceHintConnect)
                        .fontWeight(.semibold)
                        .minimumScaleFactor(0.7)
                        .lineLimit(1)
                        // It shrinks a little before the covers beside the words go.
                        .frame(idealWidth: 0, maxWidth: .infinity)
                        .padding(.vertical, DulcetSpacing.xxs)
                }
                .buttonStyle(.dulcetProminent)
                .buttonBorderShape(.capsule)
                .accessibilityIdentifier("dulcet.service-hint.connect")
                if names, let line = DulcetStrings.serviceNames(hint.offered, most: 3) {
                    Text(line)
                        .font(.footnote)
                        .dulcetForeground(.secondaryTextOnArtworkTint)
                        .lineLimit(1)
                        .minimumScaleFactor(0.8)
                        .frame(idealWidth: 0, maxWidth: .infinity)
                }
            }
        }
        .padding(DulcetSpacing.sm)
    }

    // MARK: Above the small player

    private var abovePlayer: some View {
        ViewThatFits(in: .horizontal) {
            row(covers: 3)
            row(covers: 2)
            row(covers: 1)
            row(covers: 0)
            stacked
        }
        .padding(DulcetSpacing.sm)
        .frame(maxWidth: DulcetMetrics.serviceHintMaxWidth)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: DulcetMetrics.serviceHintCornerRadius, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: DulcetMetrics.serviceHintCornerRadius, style: .continuous)
                .stroke(Color.dulcetSeparator.opacity(0.45), lineWidth: 0.5)
        }
        .shadow(color: .black.opacity(0.2), radius: 14, y: 6)
    }

    private func row(covers: Int) -> some View {
        HStack(spacing: DulcetSpacing.xs) {
            fan(covers, size: DulcetMetrics.serviceHintSmallCoverSize, overlap: DulcetMetrics.serviceHintSmallCoverOverlap)
            words(wraps: false)
            connectButton
            close(.primaryTextOnRegularMaterial, fill: .primary.opacity(0.08))
        }
    }

    /// Large text: the words over the button, each with the whole width.
    private var stacked: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            HStack(alignment: .top, spacing: DulcetSpacing.sm) {
                words(wraps: true)
                close(.primaryTextOnRegularMaterial, fill: .primary.opacity(0.08))
            }
            connectButton
        }
    }

    private func words(wraps: Bool) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(DulcetStrings.serviceHintTitle)
                .font(.subheadline.weight(.semibold))
                .dulcetForeground(.primaryTextOnRegularMaterial)
                .fixedSize(horizontal: !wraps, vertical: true)
            if let line = DulcetStrings.serviceNames(hint.offered, most: 2) {
                Text(DulcetStrings.serviceHintWith(line))
                    .font(.footnote)
                    .dulcetForeground(.secondaryTextOnRegularMaterial)
                    .lineLimit(wraps ? 3 : 2)
                    .fixedSize(horizontal: false, vertical: true)
                    // The title decides how wide the words are; this line breaks under it.
                    .frame(idealWidth: 0, maxWidth: .infinity, alignment: .leading)
            }
        }
    }

    private var connectButton: some View {
        Button { hint.connect() } label: { Text(DulcetStrings.serviceHintConnectShort).fontWeight(.semibold).fixedSize() }
            .buttonStyle(.dulcetProminent)
            .buttonBorderShape(.capsule)
            .accessibilityLabel(DulcetStrings.serviceHintConnect)
            .accessibilityIdentifier("dulcet.service-hint.connect")
    }

    // MARK: Parts

    @ViewBuilder
    private func fan(_ count: Int, size: CGFloat, overlap: CGFloat) -> some View {
        let songs = hint.songs.prefix(count)
        if !songs.isEmpty {
            let server = store.librarySession?.account?.providerInstanceID
            HStack(spacing: -overlap) {
                ForEach(songs) { song in
                    DulcetArtworkView(artwork: DulcetArtwork(
                        seed: song.id, palette: .indigoCoral,
                        remoteReference: server.flatMap { server in song.artworkID.map { DulcetArtworkReference(serverID: server, artworkKey: $0) } }), size: size)
                        .padding(DulcetMetrics.serviceHintCoverRing)
                        .background(Color.dulcetWindow, in: RoundedRectangle(
                            cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size) + DulcetMetrics.serviceHintCoverRing, style: .continuous))
                        .padding(-DulcetMetrics.serviceHintCoverRing)
                }
            }
            .accessibilityHidden(true)
        }
    }

    private func close(_ pair: DulcetRegisteredContrastPair, fill: Color) -> some View {
        Button { hint.close() } label: {
            Image(systemName: "xmark")
                .font(.caption.weight(.bold))
                .dulcetForeground(pair)
                .frame(width: DulcetMetrics.coverButtonSize, height: DulcetMetrics.coverButtonSize)
                .background(fill, in: .circle)
                // Drawn small, taken over a finger's width.
                .padding((DulcetMetrics.minimumTouchTarget - DulcetMetrics.coverButtonSize) / 2)
                .contentShape(.circle)
                .padding(-(DulcetMetrics.minimumTouchTarget - DulcetMetrics.coverButtonSize) / 2)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(DulcetStrings.close)
        .accessibilityIdentifier("dulcet.service-hint.close")
    }
}

/// The hint on the player's cover, as wide as the cover less a margin, up to a card's width, and never taller; past its edges on a very small one.
struct DulcetServiceHintOnCover: ViewModifier {
    let size: CGFloat
    let scale: CGFloat
    let isHidden: Bool
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        let isShown = store.serviceHint.isShown && !isHidden
        let width = size < DulcetMetrics.serviceHintSmallestCover ? DulcetMetrics.serviceHintWidthPastCover : size
        content.overlay {
            ZStack(alignment: .bottom) {
                if isShown {
                    DulcetServiceHintCard(place: .player)
                        // The player opens from a small cover, and the version that fitted there stayed.
                        .id(size)
                        .frame(maxWidth: DulcetMetrics.serviceHintMaxWidth)
                        .frame(maxHeight: .infinity, alignment: .bottom)
                        .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
                }
            }
            .padding(DulcetSpacing.xs)
            .frame(width: width, height: size)
            .clipShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous))
            // It belongs to the cover, and shrinks with it while paused.
            .scaleEffect(scale)
            .animation(reduceMotion ? nil : DulcetPlayerCover.spring, value: scale)
            .animation(reduceMotion ? .easeInOut(duration: 0.2) : .snappy, value: isShown)
        }
    }
}

/// What a page shows along its bottom edge: the playback notices, and under them the hint above the small player.
struct DulcetPageBottomNotices: View {
    let store: DulcetPresentationStore
    let notices: DulcetPlaybackNotices
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        // Where the player is a page of its own, the hint is on its cover.
        let isShown = store.serviceHint.isShown && store.showsNowPlayingBar && store.selectedDestination != .nowPlaying
        VStack(spacing: 0) {
            DulcetPlaybackNoticeRegion { DulcetPlaybackNoticeStack(notices: notices) }
            if isShown {
                DulcetServiceHintCard(place: .page)
                    .environment(store)
                    .padding(.horizontal, DulcetSpacing.sm)
                    .padding(.bottom, DulcetSpacing.xs)
                    .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
            }
        }
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : .snappy, value: isShown)
    }
}
#endif
