#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// The sizes behind Listen Now's Top Picks, kept apart from the views so each can be tested.
enum DulcetListenNowHeroMetrics {
    /// A card is a little taller than wide, the shape of Music's Top Picks: a square cover over a
    /// band of its own colour that carries the title.
    static let heightPerWidth: CGFloat = 1.34
    static let maximumCardWidth: CGFloat = 330
    /// A card's share of a phone's width: 255 points of 414, as Music's are, with the next one half in view.
    static let cardWidthPerPage: CGFloat = 0.616
#if os(tvOS)
    /// Four and a bit across a television, over the heading and the first covers of the shelf below.
    static let tvCardWidth: CGFloat = 372
#endif
    /// How much of the next card shows at the trailing edge when a card is as wide as a phone lets it be.
    static let nextCardPeek: CGFloat = 44
    static let cornerRadius: CGFloat = 22
    static let playButtonSize: CGFloat = 40
    static let shadowRadius: CGFloat = 14
    static let shadowOffset: CGFloat = 6
    /// How far a card's cover drifts against its card while the row pages (motion off: none).
    static let parallax: CGFloat = 40
    static let pressedScale: CGFloat = 0.97
    /// Pulled down, the row grows from its bottom edge by this fraction of the pull's distance.
    static let stretchPerPoint: CGFloat = 0.0012
    /// Scrolled up, the row fades out across this distance as the page passes over it.
    static let fadeDistance: CGFloat = 420

    /// The width of one card on a page `pageWidth` wide with `inset` margins, never wider than
    /// `maximumCardWidth`. The accessibility sizes take the width of the phone but a peek.
    static func cardWidth(pageWidth: CGFloat, inset: CGFloat, accessibilityText: Bool = false) -> CGFloat {
#if os(tvOS)
        return tvCardWidth
#else
#if os(macOS)
        // As in Music, three and a bit across, whatever the window's size: a small one still shows the shelf below.
        if !accessibilityText { return max(180, min(maximumCardWidth, pageWidth * 0.31)) }
#endif
        return max(200, min(maximumCardWidth, accessibilityText ? pageWidth - inset * 2 - nextCardPeek : pageWidth * cardWidthPerPage))
#endif
    }

    /// The row's scale for a top edge `offset` points below where it rests: up to grow on a pull,
    /// never below 1.
    static func stretchScale(offset: CGFloat) -> CGFloat {
        1 + max(0, offset) * stretchPerPoint
    }

    /// The row's opacity once it has scrolled `offset` points above where it rests.
    static func scrolledOpacity(offset: CGFloat) -> Double {
        Double(max(0.25, min(1, 1 + min(0, offset) / fadeDistance)))
    }
}

/// Listen Now's first section: a row of large cards made from the listener's own music, each
/// tinted with its artwork's colours, with a reason over it and a Play that plays it in one tap.
/// Hidden when nothing personal is known yet; the shelves below still show.
struct DulcetListenNowHero: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let page: DulcetShelfPageModel
    let width: CGFloat
    var takesArrivalFocus = false

    var body: some View {
        let picks = page.picks
        if !picks.isEmpty {
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
            let cardWidth = DulcetListenNowHeroMetrics.cardWidth(pageWidth: width, inset: inset,
                accessibilityText: dynamicTypeSize.isAccessibilitySize)
#if os(macOS)
            let motion = !reduceMotion
            let rest = DulcetSpacing.md + DulcetMacPageHeading.height
#elseif os(iOS)
            let motion = !reduceMotion
            let rest = DulcetSpacing.md
#endif
            VStack(alignment: .leading, spacing: 0) {
                Text(DulcetStrings.homeTopPicks)
#if os(tvOS)
                    .font(.title3.weight(.semibold))
                    .padding(.vertical, DulcetSpacing.xs)
#else
                    .font(.title2.bold())
#endif
                    .accessibilityAddTraits(.isHeader)
                ScrollView(.horizontal, showsIndicators: false) {
                    // Six cards at most. One whose words need more height at the largest sizes makes the row taller.
                    HStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                        ForEach(Array(picks.enumerated()), id: \.element.id) { index, pick in
                            DulcetListenNowPickCard(page: page, pick: pick, index: index, width: cardWidth)
                                .modifier(DulcetShelfArrivalFocus(active: takesArrivalFocus && index == 0))
                        }
                    }
                    .scrollTargetLayout()
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.vertical, DulcetSpacing.xs)
#if os(tvOS)
                    // The reason over the card in focus moves up with it.
                    .padding(.top, DulcetSpacing.sm)
#endif
                }
#if os(tvOS)
                .focusSection()
#else
                .scrollTargetBehavior(.viewAligned)
#endif
                .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
            }
#if !os(tvOS)
            // Pulled down, the cards grow toward the pull; scrolled away, they fade under the
            // page instead of sliding off as flat paper.
            .visualEffect { content, proxy in
                let offset = proxy.frame(in: .named("dulcet.detail.scroll")).minY - rest
                return content
                    .scaleEffect(motion ? DulcetListenNowHeroMetrics.stretchScale(offset: offset) : 1, anchor: .bottom)
                    .opacity(motion ? DulcetListenNowHeroMetrics.scrolledOpacity(offset: offset) : 1)
            }
#endif
            .padding(.bottom, DulcetSpacing.lg)
            .onChange(of: store.librarySession?.isOnline) { _, isOnline in if isOnline == true { page.askAgainForCovers(store) } }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.listenNow.hero")
        }
    }
}

/// One Top Pick: the reason above, then the card. The card opens its page; its Play plays it. On
/// Apple TV the remote has the Play.
private struct DulcetListenNowPickCard: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dulcetZoom) private var zoom
    @State private var zoomID = UUID()
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let page: DulcetShelfPageModel
    let pick: DulcetListenNowPick
    let index: Int
    let width: CGFloat

    private var height: CGFloat { width * DulcetListenNowHeroMetrics.heightPerWidth }

    var body: some View {
#if os(tvOS)
        Button {
            if let route = pick.route { store.pushReaderPage(route, from: zoomID) }
        } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                reason.dulcetTVClearsLiftedArtwork(width: height, above: true)
                card.dulcetTVArtworkFocusEffect(cornerRadius: DulcetListenNowHeroMetrics.cornerRadius)
            }
        }
        .dulcetMediaButtonStyle()
        .contextMenu { menuItems }
        .modifier(DulcetTVPlayKey(target: playTarget, play: togglePlay))
        .dulcetTakesFocusOnReturn(to: pick.route, tile: zoomID)
        .accessibilityLabel(DulcetStrings.homePickOpen(pick.reason.text, pick.title, pick.subtitle))
        .accessibilityIdentifier("dulcet.listenNow.hero.card.\(index)")
#else
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            reason
            ZStack(alignment: .bottomTrailing) {
                Button {
                    if let route = pick.route { store.pushReaderPage(route, from: zoomID) }
                } label: { card }
                .buttonStyle(DulcetPressedCardStyle(reduceMotion: reduceMotion))
                .dulcetHoverEffect(.lift)
                .accessibilityLabel(DulcetStrings.homePickOpen(pick.reason.text, pick.title, pick.subtitle))
                .accessibilityIdentifier("dulcet.listenNow.hero.card.\(index)")
                playButton
                    .padding(DulcetSpacing.sm)
            }
            .frame(width: width)
#if os(iOS)
            .contentShape(.contextMenuPreview, RoundedRectangle(cornerRadius: DulcetListenNowHeroMetrics.cornerRadius, style: .continuous))
#endif
            .contextMenu { menuItems }
            .dulcetSongShareHost()
            .dulcetZoomSource(zoomID, in: zoom)
        }
#endif
    }

    private var reason: some View {
        Text(pick.reason.text)
#if os(tvOS)
            .font(.caption.weight(.semibold))
#else
            .font(.subheadline.weight(.semibold))
#endif
            .dulcetForeground(.secondaryTextOnWindow)
            .lineLimit(1)
            .frame(width: width, alignment: .leading)
            .accessibilityHidden(true)
    }

    private var card: some View {
        content
        // The card's colour is that of the cover it shows first: the field the player draws behind it.
        .background {
            DulcetPlayerBackdrop(artwork: pick.covers(withoutPicture: page.coverless).first ?? DulcetArtwork.derived(seed: pick.id, serverID: String(), artworkKey: nil))
        }
        .clipShape(RoundedRectangle(cornerRadius: DulcetListenNowHeroMetrics.cornerRadius, style: .continuous))
        .contentShape(RoundedRectangle(cornerRadius: DulcetListenNowHeroMetrics.cornerRadius, style: .continuous))
#if !os(tvOS)
        .shadow(color: .black.opacity(0.18), radius: DulcetListenNowHeroMetrics.shadowRadius,
                y: DulcetListenNowHeroMetrics.shadowOffset)
#endif
    }

    /// The words over the foot of the cover, or, at the accessibility sizes, under it on the plain colour.
    @ViewBuilder private var content: some View {
        if dynamicTypeSize.isAccessibilitySize {
            VStack(alignment: .leading, spacing: 0) {
                fadingCover
                caption.frame(maxHeight: .infinity, alignment: .topLeading)
            }
            .frame(width: width, alignment: .leading)
            .frame(minHeight: height, maxHeight: .infinity)
        } else {
            ZStack(alignment: .bottomLeading) {
                fadingCover.frame(maxHeight: .infinity, alignment: .top)
                caption
            }
            .frame(width: width, height: height)
        }
    }

    private var fadingCover: some View {
            cover
                .frame(width: width, height: width)
#if !os(tvOS)
                .scrollTransition(axis: .horizontal) { content, phase in
                    content.offset(x: reduceMotion ? 0 : phase.value * -DulcetListenNowHeroMetrics.parallax)
                }
#endif
                // The cover runs down into its colour rather than stopping at a hard edge.
                .mask {
                    LinearGradient(stops: [.init(color: .black, location: 0.6), .init(color: .clear, location: 1)],
                                   startPoint: .top, endPoint: .bottom)
                }
    }

    /// Clear of the Play button in the corner: beside it, or above it at the accessibility sizes, whose
    /// words need the whole width.
    private var caption: some View {
#if os(tvOS)
        let clearance = DulcetSpacing.md
#else
        let clearance = DulcetListenNowHeroMetrics.playButtonSize + DulcetSpacing.sm + DulcetSpacing.xs
#endif
        let large = dynamicTypeSize.isAccessibilitySize
        return DulcetListenNowPickCaption(title: pick.title, subtitle: pick.subtitle)
            .multilineTextAlignment(.leading)
            .padding(.leading, DulcetSpacing.md)
            .padding(.trailing, large ? DulcetSpacing.md : clearance)
            .padding(.bottom, large ? clearance : DulcetSpacing.md)
    }

    @ViewBuilder private var cover: some View {
        let artworks = pick.covers(withoutPicture: page.coverless)
        if artworks.count == 4 {
            // A mix shows four of the albums it plays, each one that has a picture.
            let half = width / 2
            VStack(spacing: 0) {
                HStack(spacing: 0) {
                    mosaicTile(artworks[0], size: half)
                    mosaicTile(artworks[1], size: half)
                }
                HStack(spacing: 0) {
                    mosaicTile(artworks[2], size: half)
                    mosaicTile(artworks[3], size: half)
                }
            }
        } else if let artwork = artworks.first {
            mosaicTile(artwork, size: width)
        }
    }

    private func mosaicTile(_ artwork: DulcetArtwork, size: CGFloat) -> some View {
        DulcetArtworkView(artwork: artwork, size: size, onNoPicture: { page.passOver($0) })
            .id(artwork) // a reused slot reports its new cover's outcome
    }

    private var isPlaying: Bool { playTarget.map { store.playsTarget($0) } ?? mixIsPlaying }

    private var canStart: Bool {
        switch pick.content {
        case .collection: true
        case .mix: !pick.playableMixTracks.isEmpty
        }
    }

    private func togglePlay() {
        if isPlaying {
            store.sendPlaybackControl(.pause)
        } else if canStart {
            store.pressPlay(playTarget) { play() }
        } else {
            // The iPhone dims its button; the remote's has nothing to dim.
            store.librarySession?.post(store.connectionTrouble ?? DulcetStrings.readerNothingPlayable)
        }
    }

#if !os(tvOS)
    private var playButton: some View {
        let playing = isPlaying
        return Button {
            DulcetHaptic.playPause.play()
            togglePlay()
        } label: {
            Image(systemName: playing ? "pause.fill" : "play.fill")
                .font(.title3.weight(.semibold))
                .dulcetForeground(.primaryTextOnArtworkTint)
                .frame(width: DulcetListenNowHeroMetrics.playButtonSize, height: DulcetListenNowHeroMetrics.playButtonSize)
                .contentTransition(.symbolEffect(.replace))
                .dulcetHeroGlassCircle()
                .contentShape(Circle().inset(by: (DulcetListenNowHeroMetrics.playButtonSize - DulcetMetrics.minimumTouchTarget) / 2))
        }
        .buttonStyle(DulcetPressedCardStyle(reduceMotion: reduceMotion))
        .accessibilityLabel(playing ? DulcetStrings.pause : DulcetStrings.homePlay(pick.title))
        .accessibilityIdentifier("dulcet.listenNow.hero.play.\(index)")
        .disabled(!playing && !canStart)
    }
#endif

    /// A mix has no id the core records it by: it is the library source it was started as, under
    /// this card's name, sounding one of this card's tracks. That is what the card's Pause means.
    private var mixIsPlaying: Bool {
        guard case let .mix(_, tracks) = pick.content, let now = store.snapshot.nowPlaying,
              now.isPlaying, now.source?.kind == .library, now.source?.id == nil,
              now.sourceDisplayName == pick.title else { return false }
        return tracks.contains { $0.playableTrack?.id == now.current.id }
    }

    /// An album or a server playlist shows Pause while its own music plays, as its page's Play does.
    private var playTarget: DulcetPlayTarget? {
        guard case let .collection(item) = pick.content, let id = item.playbackSourceID,
              item.playbackSourceKind != .library else { return nil }
        return .collection(item.playbackSourceKind, id)
    }

    /// An album's or playlist's own menu; a mix, which is on no server, plays and queues.
    @ViewBuilder private var menuItems: some View {
        switch pick.content {
        case let .collection(item):
            DulcetReaderItemMenuItems(item: item)
        case .mix:
            let tracks = pick.playableMixTracks
            if !tracks.isEmpty {
                Section {
                    Button(DulcetStrings.play, systemImage: "play") { play() }
                    Button(DulcetStrings.shuffle, systemImage: "shuffle") {
                        store.playReaderTracks(tracks, shuffle: true, sourceKind: .library, sourceID: nil, sourceName: pick.title)
                    }
                }
                Section { DulcetQueueInsertionMenuItems(addition: DulcetQueueAddition(
                    tracks: tracks, sourceKind: .library, sourceID: nil, sourceDisplayName: pick.title)) }
            }
        }
    }

    private func play() {
        switch pick.content {
        case let .collection(item):
            store.resolveAndPlay(item, shuffle: false)
        case .mix:
            store.playReaderTracks(pick.playableMixTracks, sourceKind: .library, sourceID: nil,
                                   sourceName: pick.title)
        }
    }
}

/// A card's title and subtitle on its artwork's colour field.
struct DulcetListenNowPickCaption: View {
    let title: String
    let subtitle: String
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
            Text(verbatim: title)
#if os(tvOS)
                .font(.callout.bold())
#else
                .font(.title3.bold())
#endif
                .lineLimit(dynamicTypeSize.isAccessibilitySize ? 3 : 2)
                .dulcetForeground(.primaryTextOnArtworkTint)
            if !subtitle.isEmpty {
                Text(verbatim: subtitle)
#if os(tvOS)
                    .font(.caption)
#else
                    .font(.subheadline)
#endif
                    .lineLimit(dynamicTypeSize.isAccessibilitySize ? 4 : 2)
                    .dulcetForeground(.secondaryTextOnArtworkTint)
            }
        }
    }
}

#if !os(tvOS)
/// A card or a button that gives under the finger, as Music's do, and springs back.
private struct DulcetPressedCardStyle: ButtonStyle {
    let reduceMotion: Bool
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduceMotion ? DulcetListenNowHeroMetrics.pressedScale : 1)
            .opacity(configuration.isPressed && reduceMotion ? 0.7 : 1)
            .animation(reduceMotion ? nil : .spring(response: 0.28, dampingFraction: 0.62), value: configuration.isPressed)
    }
}

private extension View {
    /// The Play button's disc: Liquid Glass where the system draws it, a dark material before.
    @ViewBuilder func dulcetHeroGlassCircle() -> some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            glassEffect(.regular.tint(.black.opacity(0.18)).interactive(), in: .circle)
        } else {
            background(.ultraThinMaterial, in: Circle())
        }
    }
}
#endif

// MARK: - Zoom from a tile into the page it opens

/// A pushed page that grows out of the tile that opened it, and closes back into it. The choice is
/// made once, as the page is created: the path changes under a page while it is popped, and a
/// transition that changed then would replace the page mid-gesture.
struct DulcetZoomPage: ViewModifier {
    let namespace: Namespace.ID
    @State private var tile: UUID?

    init(tile: UUID?, namespace: Namespace.ID) {
        self.namespace = namespace
        _tile = State(initialValue: tile)
    }

    func body(content: Content) -> some View {
#if os(iOS)
        if #available(iOS 18.0, *), let tile {
            content.navigationTransition(.zoom(sourceID: tile, in: namespace))
        } else {
            content
        }
#else
        content
#endif
    }
}

private struct DulcetZoomKey: EnvironmentKey {
    static let defaultValue: Namespace.ID? = nil
}

private struct DulcetListenNowShownKey: EnvironmentKey {
    static let defaultValue: [DulcetListenNowShelf: [DulcetReaderItem]] = [:]
}

extension EnvironmentValues {
    /// The namespace a stack's tiles register themselves in. Nil outside a stack of pages.
    var dulcetZoom: Namespace.ID? {
        get { self[DulcetZoomKey.self] }
        set { self[DulcetZoomKey.self] = newValue }
    }

    /// What each Listen Now shelf last drew, handed to the page it opens so that page has rows
    /// from its first frame.
    var dulcetListenNowShown: [DulcetListenNowShelf: [DulcetReaderItem]] {
        get { self[DulcetListenNowShownKey.self] }
        set { self[DulcetListenNowShownKey.self] = newValue }
    }
}

extension View {
    /// Registers this view as the tile a page grows out of. iPhone and iPad on iOS 18 and later;
    /// elsewhere the page pushes as before.
    @ViewBuilder func dulcetZoomSource(_ tile: UUID, in namespace: Namespace.ID?) -> some View {
#if os(iOS)
        if #available(iOS 18.0, *), let namespace {
            matchedTransitionSource(id: tile, in: namespace)
        } else {
            self
        }
#else
        self
#endif
    }
}
#endif
