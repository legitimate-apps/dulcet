import SwiftUI
import CoreGraphics

/// A queue row has different space constraints from a library row: its transport stays visible.
/// At accessibility sizes metadata gets the whole column and controls get a separate line.
struct DulcetPlayerQueueRow<MenuActions: View, EditingActions: View>: View {
    let track: DulcetTrack
    /// The queue's header already says "Playing from" this, so a row needn't repeat it as its album.
    var sourceDisplayName: String? = nil
    let accessibilityLayout: Bool
    let isEditing: Bool
    let activationIdentifier: String
    let moreIdentifier: String
    let onActivate: () -> Void
    @ViewBuilder let menuActions: () -> MenuActions
    @ViewBuilder let editingActions: () -> EditingActions
    /// Up Next's grabber, at the trailing edge where the system player's queue has it.
    var reorderHandle: AnyView? = nil
    @Environment(DulcetPresentationStore.self) private var store
    @State private var hovered = false
    @FocusState private var menuFocused: Bool

    var body: some View {
        Group {
            if accessibilityLayout {
                if isEditing {
                    VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                        activation
                        editingActions()
                    }
                } else {
                    // Words beside their cover, as at every other size: the text stops growing
                    // at this size so the title and artist fit beside More.
                    HStack(alignment: .top, spacing: DulcetSpacing.sm) {
                        DulcetPlayerQueueArtwork(artwork: track.artwork, size: 48)
#if os(iOS)
                        activation
#else
                        VStack(alignment: .leading, spacing: 4) {
                            activation
                            Text(track.duration.dulcetDuration).font(.caption).dulcetForeground(.primaryTextOnWindow)
                        }
#endif
                        more
                    }
                }
            } else {
                HStack(spacing: DulcetSpacing.sm) {
#if os(tvOS)
                    // Read from across a room, beside a row this tall.
                    DulcetPlayerQueueArtwork(artwork: track.artwork, size: 88)
#else
                    DulcetPlayerQueueArtwork(artwork: track.artwork, size: Self.compactArtworkSize)
#endif
                    activation
                    if !isEditing {
#if os(macOS)
                        // The time holds the row's trailing edge; More takes its place on hover,
                        // so a row at rest doesn't keep an empty column beyond the time.
                        ZStack(alignment: .trailing) {
                            Text(track.duration.dulcetDuration).font(.caption.monospacedDigit()).dulcetForeground(.primaryTextOnWindow)
                                .opacity(moreIsShown ? 0 : 1)
                            more
                        }
#else
#if os(tvOS)
                        Text(track.duration.dulcetDuration).font(.caption.monospacedDigit()).dulcetForeground(.primaryTextOnWindow)
#endif
                        more
                        if let reorderHandle { reorderHandle }
#endif
                    }
                }
            }
        }
        .padding(.vertical, accessibilityLayout ? DulcetSpacing.xs : Self.compactVerticalPadding)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
#if os(macOS)
        .onHover { hovered = $0 }
#endif
        .contextMenu { actions }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(activationIdentifier + ".container")
    }

    private var moreIsShown: Bool { hovered || menuFocused }

    /// A phone's queue is read down a long list, as the system player's Playing Next is: a row is
    /// its title and artist on one line each beside a small cover, about 56 points, so a 14-song
    /// queue shows seven rows where it showed four and a half (OBSERVED on iPhone, 2026-11-28: three
    /// lines and a 48-point cover made a 90-point row). The album is spoken, not shown. Elsewhere,
    /// and at accessibility sizes, the row keeps every line.
#if os(iOS)
    static var isCompact: Bool { true }
    static var compactArtworkSize: CGFloat { 40 }
    static var compactVerticalPadding: CGFloat { 0 }
#else
    static var isCompact: Bool { false }
    static var compactArtworkSize: CGFloat { 48 }
    static var compactVerticalPadding: CGFloat { DulcetSpacing.xs }
#endif

    private var compact: Bool { Self.isCompact && !accessibilityLayout }

    private var albumLine: String? {
        guard let album = track.albumTitle, album != sourceDisplayName else { return nil }
        return album
    }

    private var activation: some View {
        Button(action: onActivate) {
            VStack(alignment: .leading, spacing: compact ? 1 : 4) {
                Text(track.title)
                    .font(compact ? .body : .headline)
                    .lineLimit(accessibilityLayout ? nil : (compact ? 1 : 2))
                    .fixedSize(horizontal: false, vertical: true)
                Text(DulcetStrings.artistNames(track.artistNames))
                    .font(.subheadline)
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(accessibilityLayout ? nil : 1)
                if !compact, let album = albumLine {
                    Text(album)
                        .font(.caption)
                        .dulcetForeground(.primaryTextOnWindow)
                        .lineLimit(accessibilityLayout ? nil : 1)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
#if os(iOS)
        .accessibilityValue(spokenDetails)
#endif
        .accessibilityIdentifier(activationIdentifier)
    }

#if os(iOS)
    private var spokenDetails: String {
        [compact ? albumLine : nil, track.duration.map { $0.dulcetDuration }]
            .compactMap { $0 }.joined(separator: ", ")
    }
#endif

    private var more: some View {
        Menu { actions } label: {
            Image(systemName: "ellipsis")
                .font(.body.weight(.semibold))
#if os(macOS)
                .opacity(moreIsShown ? 1 : 0)
#endif
                .frame(minWidth: 44, minHeight: 44)
                .contentShape(Rectangle())
        }
        .menuIndicator(.hidden)
#if os(tvOS)
        // The hero's More is this circle, so the panel has one family of buttons.
        .menuStyle(.button)
        .buttonStyle(DulcetTVActionButtonStyle(shape: .circle))
#else
        .buttonStyle(.plain)
#endif
        .focused($menuFocused)
        .accessibilityLabel(DulcetStrings.readerRowAccessibility(DulcetStrings.more, track.title))
        .accessibilityIdentifier(moreIdentifier)
    }

    @ViewBuilder private var actions: some View {
        DulcetTrackMenuItems(
            track: track.replacingDownloadState(store.downloadState(for: track)),
            onPlay: onActivate, queueAddition: nil, offersAlbum: true, publishedRating: nil,
            onDownload: store.downloadAction(for: track), onNavigate: {}
        )
        menuActions()
    }
}

/// Queue covers use the shared fetch/cache pipeline with a neutral loading and failure surface.
struct DulcetPlayerQueueArtwork: View {
    let artwork: DulcetArtwork
    let size: CGFloat
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.displayScale) private var displayScale
    @State private var decodedImage: CGImage?
    @State private var decodedReference: DulcetArtworkReference?
    @State private var operation: (any DulcetArtworkFetchOperation)?
    @State private var generation = 0
    @State private var retryTask: Task<Void, Never>?

    private var bucket: DulcetArtworkSizeBucket { .containing(pixelSize: size * displayScale) }
    private var image: CGImage? {
        guard let reference = artwork.remoteReference else { return nil }
        guard let image = (decodedReference == reference ? decodedImage : nil)
            ?? store.cachedArtwork(reference, sizeBucket: bucket) else { return nil }
        return DulcetStockAlbumImage.isStock(image) ? nil : image
    }

    var body: some View {
        DulcetArtworkSurface(
            artwork: artwork,
            size: size,
            image: image.map { Image(decorative: $0, scale: displayScale, orientation: .up) }
        )
        .clipShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous))
        .accessibilityHidden(true)
        .onAppear(perform: start)
        .onChange(of: artwork.remoteReference) { _, _ in start() }
        .onChange(of: bucket) { _, _ in start() }
        .onChange(of: store.snapshot.accountConnected) { _, _ in start() }
        .onDisappear(perform: cancel)
    }

    private func start() {
        cancel()
        decodedImage = nil
        decodedReference = artwork.remoteReference
        guard let reference = artwork.remoteReference else { return }
        if let cached = store.cachedArtwork(reference, sizeBucket: bucket, allowingOtherSizes: false) {
            decodedImage = cached
        } else {
            load(reference, attempt: 0)
        }
    }

    private func load(_ reference: DulcetArtworkReference, attempt: Int) {
        generation += 1
        let requestGeneration = generation
        operation = store.loadArtwork(reference, sizeBucket: bucket) { outcome in
            guard requestGeneration == generation else { return }
            operation = nil
            switch outcome {
            case .loaded, .loadedFromOtherSize:
                decodedReference = reference
                if let cached = store.cachedArtwork(reference, loadedAs: outcome, requested: bucket) {
                    decodedImage = cached
                } else if let data = outcome.imageData {
                    let pixels = bucket.rawValue
                    retryTask = Task { @MainActor in
                        let image = await DulcetArtworkMemoryCache.decodeOffMain(data, maximumPixelSize: pixels)
                        guard !Task.isCancelled, requestGeneration == generation else { return }
                        decodedImage = image
                    }
                }
            case .failed where attempt < DulcetArtworkView.transientRetryDelays.count:
                retryTask = Task { @MainActor in
                    try? await Task.sleep(for: DulcetArtworkView.transientRetryDelays[attempt])
                    guard !Task.isCancelled else { return }
                    load(reference, attempt: attempt + 1)
                }
            case .failed, .unavailable, .cancelled:
                break
            }
        }
    }

    private func cancel() {
        generation += 1
        retryTask?.cancel()
        retryTask = nil
        operation?.cancel()
        operation = nil
    }
}
