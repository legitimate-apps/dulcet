#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// Where the player's cover, its title column and its footer -- the last row of controls -- are
/// laid out, for layout tests that check the cover spans the column and the footer is on screen.
enum DulcetPlayerLayoutPart: Hashable { case cover, column, footer }

struct DulcetPlayerLayoutKey: PreferenceKey {
    static let defaultValue: [DulcetPlayerLayoutPart: Anchor<CGRect>] = [:]
    static func reduce(
        value: inout [DulcetPlayerLayoutPart: Anchor<CGRect>],
        nextValue: () -> [DulcetPlayerLayoutPart: Anchor<CGRect>]
    ) {
        value.merge(nextValue()) { first, _ in first }
    }
}

/// A one-column panel page, Lyrics or Up Next, has no scroll view at its top. On a Mac the column
/// then keeps its toolbar band for itself, a pale strip the player's backdrop never reaches
/// (OBSERVED in macOS captures); the player's own scroll view and the side-by-side layout's do not.
/// A page-sized scroll view that never scrolls gives the backdrop the toolbar. Elsewhere it adds nothing.
private struct DulcetPlayerPanelPage: ViewModifier {
    let height: CGFloat

    func body(content: Content) -> some View {
#if os(macOS)
        ScrollView {
            content.frame(height: height)
        }
        .scrollDisabled(true)
#else
        content
#endif
    }
}

struct DulcetNowPlayingView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    enum Presentation {
        /// A navigation destination: the sidebar's Now Playing on iPad and Mac, the tvOS section.
        case destination
        /// Compact styling for the player presented from the now-playing bar.
        case sheet
        /// Regular-width styling for the player presented from its now-playing bar.
        case fullScreen
    }

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
#if os(iOS)
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @Environment(\.dulcetPlayerTransition) private var playerTransition
    /// The cover is on its way between its place on the player and the small one over lyrics and Up Next.
    @State private var coverTravels = false
    @State private var coverTrips = 0
    @State private var largeCoverSize = DulcetNowPlayingView.lyricsHeaderArtworkSize
    @Namespace private var coverPlaces
#endif
    @State private var scrubPreview: (selection: DulcetScrubSelection, seconds: Double)?
    /// Whether this entry has buffered long enough to say so (``DulcetBufferingCue``).
    @State private var bufferingCueShown = false
    @State private var showingQueue = false
    @State private var regularLayout = false
    @State private var hidingSideColumn = false
    /// The lyrics panel in place of the queue beside the player, or of the cover in one column.
    @State private var showingLyrics = false
    @State private var lyricsAreKnownAbsent = false
#if os(tvOS)
    /// Remote focus on the footer's controls. Showing or hiding lyrics swaps the layout under the
    /// control that did it, so focus is put back on that control rather than wherever the focus
    /// engine lands in the new layout.
    @FocusState private var focusedFooterControl: FooterControl?
    /// Remote focus on play/pause, where Now Playing puts it when it arrives without the person
    /// choosing it -- a search result activated, the control that held focus gone with Search.
    @FocusState private var playPauseFocused: Bool
    @Environment(DulcetArrivalFocus.self) private var arrivalFocus: DulcetArrivalFocus?
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOverRuns
    /// Nobody has touched the remote for a while: the cover and the title are all there is.
    @State private var isCalm = false
    @State private var remoteUses = 0
    @State private var remoteIsElsewhere = false
#endif
    /// The side-by-side player's own height, cover to footer, once laid out.
    @State private var sideBySidePlayerHeight: CGFloat?
    /// Everything under the cover -- title, scrubber, transport, footer -- as laid out. The cover
    /// takes what the height leaves after it, so no control is ever below the screen's edge.
    @State private var playerChromeHeight: CGFloat?
    let player: DulcetNowPlaying
    // Preview/capture input only; live lyrics continue to come from the account reader.
    var lyricsPresentation: DulcetLyricsPanelState? = nil
    /// Opens with Up Next showing, as `lyricsPresentation` opens with lyrics.
    var opensQueue = false
#if os(tvOS)
    /// Whether the controls step aside while nobody touches the remote, as in Music on Apple TV.
    var growsCalm = false
#endif
    var presentation: Presentation = .destination
    var onControl: (DulcetPlaybackControlIntent) -> Void = { _ in }
    /// Queue edits from Up Next: jump, reorder, remove, clear.
    var onEdit: (DulcetQueueEditIntent) -> Void = { _ in }
    /// Runs before following a link out of the player, so a sheet can get out of the way.
    var onNavigate: () -> Void = {}
    /// A full-screen cover has no sheet to drag, so a downward swipe on the artwork closes it.
    var onDismiss: (() -> Void)?

    var body: some View {
        page.dulcetSongRequests(for: [player.current] + player.queue)
    }

    private var page: some View {
        // The reader consumes the proposal before any ScrollView, so the layout decision below
        // depends only on the width the surface was given.
        GeometryReader { geometry in
            let width = geometry.size.width
            let padding = horizontalPadding(for: width)
            if liesOnItsSide(geometry.size) {
                sidewaysPage(geometry.size, padding: padding)
            } else if sideBySide(geometry.size) {
                let showsSideColumn = showingLyrics || !hidingSideColumn
                let artworkSize = Self.fittedArtworkSize(
                    // Half the room at most, or a narrow window squeezes the queue beside the cover.
                    widthLimit: showsSideColumn
                        ? min(520, (width - 2 * padding - Self.playerToQueueSpacing) / 2) : 520,
                    availableHeight: geometry.size.height - 2 * DulcetSpacing.xl,
                    chromeHeight: playerChromeHeight,
                    minimum: Self.sideBySideMinimumArtwork,
                    unmeasured: Self.sideBySideArtworkSize(height: geometry.size.height)
                )
                // Centred together: the queue sits beside the cover and controls it belongs to,
                // not pinned to the window's top with the space under it empty.
                HStack(alignment: .center, spacing: Self.playerToQueueSpacing) {
                    ScrollView {
                        playerPanel(
                            artworkSize: artworkSize,
                            alignment: .center,
                            showsQueueToggle: true
                        )
                        // Measured, not estimated: the queue column beside it takes this height.
                        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: {
                            sideBySidePlayerHeight = $0
                        }
                        .padding(.vertical, DulcetSpacing.xl)
                        // Centred in the window's height when it fits; it scrolls only when it
                        // does not.
                        .frame(minHeight: geometry.size.height, alignment: .center)
                    }
                    // A player that fits does not rubber-band, so a downward swipe on the
                    // artwork reaches the dismissal rather than bouncing the scroll view.
                    .scrollBounceBehavior(.basedOnSize)
                    // The artwork's shadow reaches past the column; clipping it drew a band.
                    .scrollClipDisabled()
                    .frame(maxWidth: 520)
                    if showsSideColumn {
                        sideColumn
                        .frame(maxWidth: 520)
                        .frame(height: Self.sideBySideQueueHeight(
                            windowHeight: geometry.size.height,
                            playerHeight: sideBySidePlayerHeight
                        ))
                    }

                }
                .padding(.horizontal, padding)
                .frame(maxWidth: .infinity)
            } else if showingLyrics {
#if os(tvOS)
                // A lyrics screen, not a list adrift on an empty screen: the cover, the track's
                // name and the transport stay on the leading side -- the way back to the
                // transport the lyrics button left -- and the lines take the rest of the screen
                // at a size that reads from a sofa.
                HStack(alignment: .center, spacing: DulcetSpacing.xxl) {
                    televisionColumn
                    lyricsPanel
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
                .padding(.horizontal, padding)
                .frame(maxWidth: .infinity)
                .frame(maxHeight: .infinity, alignment: .center)
                .padding(.vertical, DulcetSpacing.lg)

#else
                // As the system player's lyrics: the track named small at the top, the lines
                // taking the screen over the cover's colours, and the scrubber and transport kept
                // at the bottom, so pausing or skipping never means leaving the lyrics.
                VStack(alignment: .leading, spacing: DulcetSpacing.md) {
                    compactIdentity
                    lyricsPanel
                    oneColumnControls
                }
                .padding(.horizontal, padding)
                .padding(.top, DulcetSpacing.sm)
                .padding(.bottom, oneColumnBottomPadding)
                .frame(maxWidth: oneColumnWidth(for: width))
                .frame(maxWidth: .infinity)
                .modifier(DulcetPlayerPanelPage(height: geometry.size.height))

#endif
            } else if showingQueue {
#if os(tvOS)
                HStack(alignment: .center, spacing: DulcetSpacing.xxl) {
                    televisionColumn
                    queueColumn
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .focusSection()
                }
                .padding(.horizontal, padding)
                .padding(.vertical, DulcetSpacing.lg)
#else
                VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                    compactIdentity
                        .padding(.horizontal, padding)
                        .padding(.top, DulcetSpacing.sm)
                    // The list insets its rows itself; together they reach the column's edge.
                    queueColumn
                        .padding(.horizontal, max(0, padding - DulcetUpNextList.rowInset))
                    oneColumnControls
                        .padding(.horizontal, padding)
                        .padding(.bottom, oneColumnBottomPadding)
                }
                .frame(maxWidth: oneColumnWidth(for: width))
                .frame(maxWidth: .infinity)
                .modifier(DulcetPlayerPanelPage(height: geometry.size.height))
#endif
            } else {
#if os(tvOS)
                // A television is wide and short: the cover beside everything else, sized from
                // the height, so the transport and the heart under it sit on screen, where the
                // remote reaches them. Stacked, they fell below the bottom edge of a 1080-point
                // screen, and Down from the section bar found nothing to land on. The pair leads
                // from the edge and the controls take the width the cover leaves, as the system's
                // TV player lays it out; centred in a narrow column, the screen's trailing half
                // sat empty (observed).
                ScrollView {
                    HStack(alignment: .center, spacing: DulcetSpacing.xxl) {
                        playerCover(size: Self.televisionArtworkSize(height: geometry.size.height))
                            .overlay(alignment: .bottom) { DulcetTVServiceHint() }
                            .scaleEffect(isCalm ? 1.1 : 1)
                            .focusSection()
                        VStack(alignment: .leading, spacing: Self.coverToTitleSpacing) {
                            if isCalm {
                                identityText
                            } else {
                                trackIdentity(alignment: .leading)
                                playbackProgress
                                transportControls
                                footer(alignment: .leading, showsQueueToggle: true)
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .padding(.horizontal, padding)
                    .frame(maxWidth: .infinity)
                    .frame(minHeight: geometry.size.height, alignment: .center)
                    // Down from the bar goes to Play, not to the heart, which lies nearer.
                    .focusSection()
                    .defaultFocus($playPauseFocused, true, priority: .userInitiated)
                }
                .scrollBounceBehavior(.basedOnSize)
                // It all fits but for the largest text. OBSERVED on tvOS 27.0: after a few presses of Up the page
                // stood 615 points past its end, the heart that had the focus above the screen.
                .scrollDisabled(!dynamicTypeSize.isAccessibilitySize)
                .overlay { if isCalm { calmRemote } }
#else
                let verticalPadding = presentation == .sheet ? Self.sheetVerticalPadding : DulcetSpacing.xl
                let bottomPadding = oneColumnBottomPadding
                let panelHeight = geometry.size.height - verticalPadding - bottomPadding
                let stackedCover = stackedArtworkSize(
                    innerWidth: max(0, min(oneColumnWidth(for: width), width) - 2 * padding),
                    availableHeight: panelHeight
                )
                ScrollView {
                    playerPanel(
                        artworkSize: stackedCover,
                        coverTopInset: fillsPage
                            ? Self.sheetCoverTopInset(
                                availableHeight: panelHeight,
                                chromeHeight: playerChromeHeight,
                                coverSize: stackedCover
                            )
                            : 0,
                        alignment: fillsPage ? .leading : .center,
                        controlsAtBottom: fillsPage,
                        showsQueueToggle: true
                    )
                    .frame(maxWidth: max(0, oneColumnWidth(for: width) - 2 * padding))
                    // The controls sit at the bottom, where Up Next and lyrics keep
                    // theirs, so toggling a panel does not move them under the thumb.
                    .frame(minHeight: fillsPage
                        ? max(0, geometry.size.height - verticalPadding - bottomPadding) : nil, alignment: .top)
                    .padding(.horizontal, padding)
                    .padding(.top, verticalPadding)
                    .padding(.bottom, bottomPadding)
                    .frame(maxWidth: .infinity)
                }
                .scrollBounceBehavior(.basedOnSize)
#endif
            }
        }
#if os(iOS)
        .overlay(alignment: .topLeading) { travellingCover }
#endif
        // While the cover travels between the mini player and here, everything but the backdrop
        // stands aside, and arrives once the cover lands (`DulcetPlayerMorph`).
        .modifier(DulcetPlayerMorphFade(hidden: morphHidesContent, fade: morphFade))
        .onAppear {
            if lyricsPresentation != nil { showingLyrics = true }
            if opensQueue { showingQueue = true }
        }
        .background { DulcetPlayerBackdrop(artwork: player.current.artwork).ignoresSafeArea() }
        .dulcetForeground(.primaryTextOnWindow)
        .tint(.white)
        .accentColor(.white)
        .environment(\.colorScheme, .dark)
        .onChange(of: player.current.id) { _, _ in lyricsAreKnownAbsent = false }
        .dulcetNavigationTitle(presentation == .destination ? DulcetStrings.nowPlaying : "")
        .onGeometryChange(for: Bool.self) { sideBySide($0.size) } action: {
            regularLayout = $0
            if $0, showingQueue { hidingSideColumn = false }
        }
#if os(macOS)
        .onChange(of: showingLyrics ? DulcetMacSidePanel.lyrics : queueIsVisible ? .queue : nil, initial: true) { store.playerPanel = $1 }
        .onChange(of: store.askedPlayerPanel) { _, asked in
            guard let asked else { return }
            store.askedPlayerPanel = nil
            if asked == .queue { toggleUpNext() } else { toggleLyrics() }
        }
#endif
#if os(tvOS)
        .onExitCommand(perform: closePanel)
        .onAppear(perform: claimArrivalFocus)
        // The focus engine can fall back to the section bar after this appeared.
        .onChange(of: arrivalFocus?.wantsSectionFocus == true) { _, wants in
            if wants { claimArrivalFocus() }
        }
        .onChange(of: playPauseFocused) { _, focused in
            if focused { arrivalFocus?.sectionControlFocused() }
        }
        .background {
            if growsCalm {
                DulcetTVRemoteWatch { remoteIsElsewhere = !$0 } used: { remoteUses += 1 }
            }
        }
        .task(id: calmWait) {
            guard calmWait.canCome else { return showControls(focused: !remoteIsElsewhere) }
            guard !isCalm, (try? await Task.sleep(for: Self.calmAfter)) != nil else { return }
            withAnimation(.easeInOut(duration: 0.6)) { isCalm = true }
        }
#endif
    }

    private var morphFade: Animation? {
#if os(iOS)
        playerTransition?.morph.fade
#else
        nil
#endif
    }

    private var morphHidesContent: Bool {
#if os(iOS)
        presentation != .destination && playerTransition?.morph.contentHidden == true
#else
        false
#endif
    }

#if os(tvOS)
    private static let calmAfter: Duration = .seconds(12)

    /// What the calm waits for: 12 s without any of it changing.
    private struct CalmWait: Equatable {
        let canCome: Bool, uses: Int, song: DulcetProviderItemID?
    }

    private var calmWait: CalmWait {
        CalmWait(canCome: growsCalm && player.isPlaying && scrubPreview?.selection != DulcetScrubSelection(player)
                     && !showingLyrics && !showingQueue && !remoteIsElsewhere && !voiceOverRuns
                     // In the calm, Left is the song before, and never comes to the hint's button.
                     && !store.serviceHint.isShown && !dynamicTypeSize.isAccessibilitySize,
                 // A song that ends by itself leaves the calm alone.
                 uses: remoteUses, song: isCalm ? nil : player.current.id)
    }

    /// As Apple's guide has it for Music: right is the next song, left the song's beginning or the one before, the middle pauses, and
    /// anything else brings the controls back. They come with a pause too, and Back leaves the player.
    private var calmRemote: some View {
        DulcetTVCalmRemote { press in
            switch press {
            case .right where player.canGoNext: onControl(.next)
            case .left where player.canGoPrevious: onControl(.previous)
            case .middle: onControl(.pause)
            default: showControls(focused: true)
            }
        }
    }

    private func showControls(focused: Bool) {
        guard isCalm else { return }
        withAnimation(.easeOut(duration: 0.25)) { isCalm = false }
        guard focused else { return }
        Task { await dulcetHoldFocus($playPauseFocused, unlessMoved: arrivalFocus, while: { !isCalm }) }
    }

    private func claimArrivalFocus() {
        guard let arrivalFocus, arrivalFocus.pending, !showingLyrics, !showingQueue else { return }
        playPauseFocused = true
    }
#endif

    /// The gaps between the cover and the nearest text on every side. The cover's glow reaches
    /// less far than the smallest of them (``DulcetArtworkGlow/reach``), so no text on the player
    /// ever sits on cover colour: every text colour here is a registered contrast pair measured
    /// against the window colour (spec §3.1).
    static let coverToTitleSpacing = DulcetSpacing.lg
    /// The fixed gaps under the cover: title to scrubber, scrubber to transport, transport to
    /// footer. Tight, as the system player sets them, so on a phone the cover keeps the column's
    /// full width and the controls still fit beneath it; each shrinks where the rows themselves
    /// carry air (the transport's and the footer's 44-point targets around smaller glyphs). Not
    /// the cover's own gap, which the glow sets. Apple TV's player keeps its wider gaps.
#if os(tvOS)
    static let titleToScrubberSpacing = coverToTitleSpacing
    static let scrubberToTransportSpacing = coverToTitleSpacing
    static let transportToFooterSpacing = coverToTitleSpacing
#else
    static let titleToScrubberSpacing = DulcetSpacing.sm
    static let scrubberToTransportSpacing = DulcetSpacing.xs
    static let transportToFooterSpacing = DulcetSpacing.xxs
#endif
    /// Under a phone sheet's player: the home indicator's own inset already clears the footer.
    static let sheetBottomPadding = DulcetSpacing.xxs
    static let playerToQueueSpacing = DulcetSpacing.xl
    static let sheetVerticalPadding = DulcetSpacing.md
    /// One target size for the player footer's marks -- heart, each star, lyrics, Up Next: a
    /// touch target, and on a television a focus target. One size for all of them, so their
    /// focus platters match and the row's spacing keeps every platter clear of the next.
    /// On a television `title3` filled the footer's platters, where the heart and More beside
    /// them keep a margin.
    static var footerGlyphFont: Font {
#if os(tvOS)
        .system(size: 28, weight: .medium)
#else
        .title3
#endif
    }

    static var footerControlSide: CGFloat {
#if os(tvOS)
        64
#else
        44
#endif
    }
    /// Between the footer's rows. On a television a focused mark's platter reaches past its
    /// target, and the format badge under the stars sat inside that reach (observed).
    static var footerStackSpacing: CGFloat {
#if os(tvOS)
        DulcetSpacing.md
#else
        // Each mark is a 44-point target around a smaller glyph, so the targets' own margins
        // already set the rows apart; a wider gap only pushed the cover smaller.
        DulcetSpacing.xxs
#endif
    }
    static let minimumHorizontalPadding = DulcetSpacing.lg

    /// One column, margins included: a phone's or a narrow window's width whichever of the cover,
    /// the lyrics or Up Next fills its upper part, so opening a panel leaves the scrubber's width
    /// alone. On a television, wide enough that a line set large enough to read across a room is
    /// not broken after two words.
    static var oneColumnLyricsMaxWidth: CGFloat {
#if os(tvOS)
        1_200
#else
        600
#endif
    }
    static let queueFadeHeight: CGFloat = 28

    /// The controls in the player's footer row, in order.
    enum FooterControl: Hashable {
        /// The playing track's heart (§16.20).
        case favourite
        /// The playing track's stars, always directly after the heart (§16.20).
        case rating
        case airPlay
        /// The sleep timer's menu (§12.13).
        case sleepTimer
        case lyrics
        case upNext
    }

    /// Mode switches stay available independently of server-side track actions.
    static func footerControls(offersFavourite: Bool, showsQueueToggle: Bool) -> [FooterControl] {
        [.lyrics, .airPlay] + (showsQueueToggle ? [.upNext] : [])
    }

    static func footerRows(_ controls: [FooterControl]) -> [[FooterControl]] { [controls] }

    /// Side by side only when both panels fit at their natural widths; otherwise one column.
    /// Dynamic Type at accessibility sizes always gets one column, whatever the width.
    static func usesSideBySideLayout(width: CGFloat, accessibilitySize: Bool) -> Bool {
        !accessibilitySize && width >= 820
    }

    /// The side-by-side cover before the controls under it have been measured: an estimate
    /// from the height alone. Once measured, ``fittedArtworkSize(widthLimit:availableHeight:chromeHeight:minimum:unmeasured:)``
    /// decides.
    static func sideBySideArtworkSize(height: CGFloat) -> CGFloat {
        min(520, max(280, height - 380))
    }

    static let sideBySideMinimumArtwork: CGFloat = 160
    static let stackedMinimumArtwork: CGFloat = 80

    /// The cover as large as the width allows while the title, scrubber, transport and footer
    /// -- `chromeHeight`, as laid out -- still fit beneath it without scrolling. The system player
    /// shrinks its artwork the same way at large text sizes, so no control is ever pushed below
    /// the screen's edge. A height too short even for the `minimum` cover keeps the minimum and
    /// scrolls. Until the controls have been measured, `unmeasured`.
    static func fittedArtworkSize(
        widthLimit: CGFloat,
        availableHeight: CGFloat,
        chromeHeight: CGFloat?,
        minimum: CGFloat,
        unmeasured: CGFloat
    ) -> CGFloat {
        guard let chromeHeight else { return unmeasured }
        let left = availableHeight - chromeHeight - coverToTitleSpacing
        return max(minimum, min(widthLimit, left)).rounded(.down)
    }

    /// Apple TV's cover, beside the controls: as large as the height allows after the vertical
    /// margins, and never so large that the controls' column is squeezed, or so small it stops
    /// reading as the cover from across a room.
    static func televisionArtworkSize(height: CGFloat) -> CGFloat {
        min(640, max(280, height - 2 * DulcetSpacing.xl - 120))
    }

    /// The lyrics screen's player column on Apple TV: the small cover, the track's name and the
    /// transport, wide enough for the transport's slots and the footer's row of marks.
    static let televisionLyricsColumnWidth: CGFloat = 700

    /// The small cover on Apple TV's lyrics screen; the lines, not the cover, are the screen.
    static let televisionLyricsArtworkSize: CGFloat = 240

    /// A transport control's slot on a television. A focused glyph's platter is drawn at several
    /// times the glyph (measured ≈3x on tvOS 26), so adjacent slots' centers sit further apart
    /// than the platters reach; jammed together, the focused Play/Pause pill overlapped Previous
    /// and Next (observed).
    static let televisionTransportPlayPauseSlot: CGFloat = 144
    static let televisionTransportSkipSlot: CGFloat = 120
    static let televisionTransportEdgeSlot: CGFloat = 108
    static let televisionTransportSlotHeight: CGFloat = 96

    /// The queue column spans the player beside it -- cover, title, scrubber, transport and
    /// footer, as measured -- rather than the whole window, so the two read as one row; a window
    /// too short for that gives the queue all of it. Until the player has been measured, the
    /// whole window.
    static func sideBySideQueueHeight(windowHeight: CGFloat, playerHeight: CGFloat?) -> CGFloat {
        min(windowHeight, playerHeight ?? windowHeight)
    }

    /// A phone held sideways: too short for a cover, a name and controls under one another.
    private func liesOnItsSide(_ size: CGSize) -> Bool {
#if os(iOS)
        presentation != .destination && verticalSizeClass == .compact && size.width > size.height
#else
        false
#endif
    }

    /// The cover, the lyrics or Up Next in one half, the name and the controls in the other, where
    /// they stay while the first half changes.
    @ViewBuilder
    private func sidewaysPage(_ size: CGSize, padding: CGFloat) -> some View {
#if os(iOS)
        let half = max(0, (size.width - 2 * padding - Self.playerToQueueSpacing) / 2)
        HStack(spacing: Self.playerToQueueSpacing) {
            Group {
                if showingLyrics {
                    lyricsPanel
                } else if showingQueue {
                    queueColumn
                } else {
                    playerCover(size: max(Self.stackedMinimumArtwork, min(half, size.height - DulcetSpacing.md)).rounded(.down))
                }
            }
            .frame(width: half)
            .frame(maxHeight: .infinity)
            ScrollView {
                VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                    if showsPanel { compactIdentity } else {
                        // Like the small header, it stops growing where the controls would leave the screen.
                        trackIdentity(alignment: .leading, actionsBeside: true).dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                    }
                    oneColumnControls
                }
                .frame(minHeight: size.height, alignment: .center)
            }
            .scrollBounceBehavior(.basedOnSize)
            .frame(width: half)
        }
        .padding(.horizontal, padding)
        .frame(maxWidth: .infinity)
#endif
    }

    private func sideBySide(_ size: CGSize) -> Bool {
#if os(tvOS)
        false
#else
        // A phone has its own page when it is held sideways (`sidewaysPage`).
        presentation != .sheet && !liesOnItsSide(size)
            && !(fillsPage && size.height > size.width)
            && Self.usesSideBySideLayout(
                width: size.width,
                accessibilitySize: dynamicTypeSize.isAccessibilitySize
            )
#endif
    }

    /// One column takes the whole page, the cover as large as fits and the controls at the bottom:
    /// a phone, and an iPad held upright, as the system player.
    private var fillsPage: Bool {
#if os(iOS)
        presentation != .destination
#else
        presentation == .sheet
#endif
    }

    /// Margins included. An iPad's column grows with the page, to the share the system player takes.
    private func oneColumnWidth(for width: CGFloat) -> CGFloat {
        guard fillsPage, presentation != .sheet else { return Self.oneColumnLyricsMaxWidth }
        return max(Self.oneColumnLyricsMaxWidth, (width * 0.81).rounded() + 2 * horizontalPadding(for: width))
    }

    private func horizontalPadding(for width: CGFloat) -> CGFloat {
        width < 500 ? Self.minimumHorizontalPadding : DulcetSpacing.xl
    }

    /// Beside the player: the lyrics when shown, else Up Next.
    @ViewBuilder
    private var sideColumn: some View {
        if showingLyrics { lyricsPanel } else { queueColumn }
    }

    /// Queue and lyrics keep the current track and its actions above their scrollable content.
    private var compactIdentity: some View {
        HStack(spacing: DulcetSpacing.sm) {
            DulcetArtworkView(artwork: player.current.artwork, size: Self.lyricsHeaderArtworkSize)
#if os(iOS)
                .dulcetPlayerMorphAnchor(.playerArtwork)
                .animation(nil) { $0.opacity(coverTravels ? 0 : 1) }
                .matchedGeometryEffect(id: CoverPlace.panel, in: coverPlaces)
#endif
            VStack(alignment: .leading, spacing: 2) {
                Text(player.current.title)
                    .font(.headline)
                    .lineLimit(2)
                    // Not the player's title: tests read `dulcet.now-playing.title` as "the player
                    // column is on screen", and in one column the lyrics take its place.
                    .accessibilityIdentifier("dulcet.lyrics.header.title")
                DulcetPlayerArtistLink(
                    credits: player.current.credits.filter { $0.role == .artist },
                    font: .subheadline,
                    onNavigate: onNavigate
                )
                .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            moreMenu
        }
        // The header is the track's name, not a reading surface: it stops growing at the
        // largest standard size and leaves the screen to the lines.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    }

    static let lyricsHeaderArtworkSize: CGFloat = 56

#if os(iOS)
    private enum CoverPlace { case player, panel }

    private var showsPanel: Bool { showingLyrics || showingQueue }

    /// The one cover seen while lyrics or Up Next opens or closes: it moves and shrinks between the two places
    /// instead of one cover fading over the other. It waits unseen, at the place in use.
    private var travellingCover: some View {
        let small = showsPanel
        let size = largeCoverSize
        let corner = DulcetMetrics.artworkCornerRadius(forSize: small ? Self.lyricsHeaderArtworkSize : size)
        return GeometryReader { place in
            DulcetArtworkView(artwork: player.current.artwork, size: size, roundsCorners: false)
                .scaleEffect(place.size.width / max(1, size), anchor: .topLeading)
        }
        .clipShape(RoundedRectangle(cornerRadius: corner, style: .continuous))
        .shadow(color: .black.opacity(small ? 0 : player.isPlaying ? 0.28 : 0.14), radius: 18, y: 8)
        .scaleEffect(small ? 1 : coverScale)
        .matchedGeometryEffect(id: small ? CoverPlace.panel : .player, in: coverPlaces, isSource: false)
        .animation(nil) { $0.opacity(coverTravels ? 1 : 0) }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
#endif

    /// Opens or closes lyrics or Up Next.
    private func switchPanel(shows: Bool, _ change: @escaping () -> Void) {
#if os(iOS)
        if !regularLayout, !reduceMotion, shows != showsPanel {
            coverTravels = true
            coverTrips += 1
            // An update later: a cover that leaves with its page keeps the look it had before.
            DispatchQueue.main.async {
                withAnimation(.snappy) { change() } completion: {
                    coverTrips -= 1
                    if coverTrips == 0 { coverTravels = false }
                }
            }
            return
        }
#endif
        withAnimation(reduceMotion ? nil : .snappy) { change() }
    }

    private var lyricsPanel: some View {
        DulcetLivePlaybackTime(store: store) { elapsed in
            DulcetLyricsPanel(
                track: player.current,
                elapsed: elapsed,
                isPlaying: player.isPlaying,
                progressing: player.phase == .progressing,
                lineColor: .primaryTextOnArtworkTint,
                canSeek: player.seekability == .seekable,
                presentationState: lyricsPresentation,
                onSeek: { onControl(.seek($0)) },
                onAvailabilityChanged: { lyricsAreKnownAbsent = $0 }
            )
        }
#if os(iOS)
            .dulcetPlayerGestureRegion()
#endif
#if os(tvOS)
            // A section, so Right from the footer reaches the panel's lines and Try Again: they
            // sit high in the right column, out of the footer's row, and without a section the
            // focus engine found nothing to the right (OBSERVED on tvOS 26.5: four presses of
            // Right left focus on the lyrics toggle).
            .focusSection()
#endif
    }

    /// A selected footer control's fill. On a television it stands down under focus: over the
    /// focus platter it greyed the white the remote's position is read from.
    private func showsFooterSelection(_ selected: Bool, _ control: FooterControl) -> Bool {
#if os(tvOS)
        selected && focusedFooterControl != control
#else
        selected
#endif
    }

    private func toggleLyrics() {
        switchPanel(shows: !showingLyrics) {
            showingLyrics.toggle()
            if showingLyrics {
                showingQueue = false
                hidingSideColumn = false
            }
        }
#if os(tvOS)
        // The layout under the button changes; keep the remote on it, so the same press
        // closes what it opened.
        DispatchQueue.main.async { focusedFooterControl = .lyrics }
#endif
    }

    private var lyricsToggle: some View {
        Button(action: toggleLyrics) {
            Image(systemName: showingLyrics ? "quote.bubble.fill" : "quote.bubble")
                .font(Self.footerGlyphFont)
                .frame(minWidth: Self.footerControlSide, minHeight: Self.footerControlSide)
                .background(showsFooterSelection(showingLyrics, .lyrics) ? Color.primary.opacity(0.12) : .clear, in: Circle())
                .contentShape(Rectangle())
        }
        // Open, it still closes them.
        .disabled(lyricsAreKnownAbsent && !showingLyrics)
        .accessibilityAddTraits(showingLyrics ? .isSelected : [])
#if os(tvOS)
        .buttonStyle(DulcetTVActionButtonStyle(shape: .circle))
        .focused($focusedFooterControl, equals: .lyrics)
#else
        .dulcetMediaButtonStyle()
#endif
        .accessibilityLabel(showingLyrics ? DulcetStrings.lyricsHide : DulcetStrings.lyricsShow)
        .accessibilityIdentifier("dulcet.now-playing.lyrics")
    }

    private var favouriteButton: some View {
#if os(tvOS)
        // The shared heart keeps Apple TV's one action treatment under focus.
        Group {
            if player.current.streamed != nil { DulcetStreamedSongRequest(track: player.current) }
            else { DulcetNowPlayingFavouriteButton(track: player.current, size: .title3, minimumSide: Self.footerControlSide) }
        }
        .focused($focusedFooterControl, equals: .favourite)
#else
        DulcetPlayerNowPlayingFavouriteButton(track: player.current, size: .title3, minimumSide: Self.footerControlSide)
#endif
    }

    /// The playing track's stars (§16.20), beside the heart.
    private var ratingControl: some View {
        DulcetNowPlayingRatingControl(track: player.current, size: .title3, minimumSide: Self.footerControlSide)
    }

    /// The sleep timer: a length, the end of this track or of the queue, or off. While one is set
    /// the moon is filled, and its label says until when.
    private var sleepTimerMenu: some View {
        DulcetNowPlayingSleepTimerMenu(timer: player.sleepTimer)
#if os(tvOS)
            .focused($focusedFooterControl, equals: .sleepTimer)
#endif
    }

    /// What the sleep timer's control says it is set to.
    static func sleepTimerValue(_ timer: DulcetSleepTimerState?) -> String {
        guard let timer else { return DulcetStrings.sleepTimerOff }
        switch timer.choice {
        case .endOfTrack: return DulcetStrings.sleepTimerAfterTrack
        case .endOfQueue: return DulcetStrings.sleepTimerAfterQueue
        default:
            guard let endsAt = timer.endsAt else { return timer.choice.label }
            return DulcetStrings.sleepTimerUntil(endsAt.formatted(date: .omitted, time: .shortened))
        }
    }

    private var queueIsVisible: Bool {
        regularLayout ? !hidingSideColumn && !showingLyrics : showingQueue
    }

    private func toggleUpNext() {
        switchPanel(shows: !showingQueue) {
            if regularLayout {
                hidingSideColumn = showingLyrics ? false : !hidingSideColumn
                // Hidden here, it doesn't come back when the window is narrow again.
                if hidingSideColumn { showingQueue = false }
                showingLyrics = false
            } else {
                showingQueue.toggle()
                if showingQueue { showingLyrics = false }
            }
        }
#if os(tvOS)
        // As lyrics: the same press closes what it opened (OBSERVED: focus fell to Shuffle).
        DispatchQueue.main.async { focusedFooterControl = .upNext }
#endif
    }

#if os(tvOS)
    /// Back takes one step: lyrics or Up Next first, then the player.
    private var closePanel: (() -> Void)? {
        if showingLyrics { return toggleLyrics }
        if showingQueue { return toggleUpNext }
        return nil
    }
#endif

    private var upNextToggle: some View {
        Button(action: toggleUpNext) {
            Image(systemName: "list.bullet")
                .font(Self.footerGlyphFont)
                .frame(minWidth: Self.footerControlSide, minHeight: Self.footerControlSide)
                .background(showsFooterSelection(queueIsVisible, .upNext) ? Color.primary.opacity(0.12) : .clear, in: Circle())
                .contentShape(Rectangle())
        }
#if os(tvOS)
        .buttonStyle(DulcetTVActionButtonStyle(shape: .circle))
        .focused($focusedFooterControl, equals: .upNext)
#else
        .dulcetMediaButtonStyle()
#endif
        .accessibilityAddTraits(queueIsVisible ? .isSelected : [])
        .accessibilityLabel(queueIsVisible ? DulcetStrings.hideUpNext : DulcetStrings.showUpNext)
        .accessibilityIdentifier("dulcet.now-playing.up-next")
    }

    @ViewBuilder
    private func footerControl(_ control: FooterControl) -> some View {
        switch control {
        case .favourite: favouriteButton
        case .rating: ratingControl
        case .sleepTimer: sleepTimerMenu
        case .lyrics: lyricsToggle
        case .upNext: upNextToggle
        case .airPlay:
#if os(macOS)
            DulcetPlayerRoutePicker().frame(width: 44, height: 44)
#else
            DulcetAirPlayRoutePicker(tint: .primary)
#endif
        }
    }

    private func footerControls(showsQueueToggle: Bool) -> [FooterControl] {
        Self.footerControls(
            offersFavourite: store.nowPlayingFavourite(for: player.current) != nil,
            showsQueueToggle: showsQueueToggle
        )
    }

#if !os(tvOS)
    /// Scrubber, transport and footer as the cover's column spaces them, so opening lyrics or Up
    /// Next on a phone leaves them where they were, under the thumb.
    private var oneColumnControls: some View {
        VStack(alignment: .leading, spacing: 0) {
            playbackProgress
            transportControls
                .padding(.top, Self.scrubberToTransportSpacing)
            footer(alignment: .leading, showsQueueToggle: true)
                .padding(.top, Self.transportToFooterSpacing)
        }
    }

    private var oneColumnBottomPadding: CGFloat {
        presentation == .sheet ? Self.sheetBottomPadding : DulcetSpacing.xl
    }
#endif

    /// Up Next, editable, when the queue carries entry identities -- a track can be queued twice,
    /// so edits name entries. A source without identities gets the read-only listing instead.
    @ViewBuilder
    private var queueColumn: some View {
        Group {
            if player.queueEntries.isEmpty {
                ScrollView { queuePanel.padding(DulcetSpacing.lg) }
            } else {
                DulcetUpNextList(
                    nowPlaying: player,
                    onEdit: onEdit,
                    autoplay: store.listening.map { listening in
                        DulcetAutoplayToggle(
                            isOn: listening.autoplayEnabled,
                            isActive: player.autoplayActive,
                            set: { store.setAutoplay($0) }
                        )
                    },
                    showsCurrentTrack: false,
                    currentNowPlaying: { [store] in store.snapshot.nowPlaying }
                )
#if !os(tvOS)
                    .scrollContentBackground(.hidden)
                    // The header starts where the empty queue's does, and rows leave through a
                    // fade rather than a cut, with room to scroll the last one clear of it.
                    .contentMargins(.top, DulcetUpNextList.topMargin, for: .scrollContent)
                    .contentMargins(.bottom, Self.queueFadeHeight, for: .scrollContent)
                    .mask {
                        VStack(spacing: 0) {
                            Color.black
                            LinearGradient(colors: [.black, .clear], startPoint: .top, endPoint: .bottom)
                                .frame(height: Self.queueFadeHeight)
                        }
                    }
                    .dulcetQueueDropTarget(store: store, cornerRadius: 12)
#endif
            }
        }
#if os(iOS)
        .dulcetPlayerGestureRegion()
#endif
    }

    /// The share of a phone sheet's spare height that goes above the cover; the rest stays between
    /// the cover and the title. A cover pinned to the top with the controls pinned to the bottom
    /// left all of it in one band under the cover (observed on an iPhone 11 Pro Max: ~130 pt of
    /// empty window between cover and title). Weighted to the top, so the title still sits close
    /// under the cover, as the system player sets it, and the cover has room to breathe from the
    /// close button.
    static let sheetSpareHeightAboveCover: CGFloat = 0.6

    /// How far a phone sheet's cover is pushed down from the top of its page: its share
    /// (``sheetSpareHeightAboveCover``) of the height the cover, the gap and the controls leave
    /// unused. Nothing until the controls have been measured, and nothing when there is none.
    static func sheetCoverTopInset(
        availableHeight: CGFloat,
        chromeHeight: CGFloat?,
        coverSize: CGFloat
    ) -> CGFloat {
        guard let chromeHeight else { return 0 }
        let spare = availableHeight - chromeHeight - coverToTitleSpacing - coverSize
        return max(0, (spare * sheetSpareHeightAboveCover).rounded(.down))
    }

    private func stackedArtworkSize(innerWidth: CGFloat, availableHeight: CGFloat) -> CGFloat {
        // A phone's cover takes the whole column -- the same edges as the title and the
        // scrubber -- as the system player's does; a wider window keeps the cover from
        // outgrowing the lines of text beside it.
        let cap: CGFloat = dynamicTypeSize.isAccessibilitySize ? 220
            : fillsPage ? .infinity : 360
        let widthLimit = max(Self.stackedMinimumArtwork, min(innerWidth, cap))
        return Self.fittedArtworkSize(
            widthLimit: widthLimit,
            availableHeight: availableHeight,
            chromeHeight: playerChromeHeight,
            minimum: Self.stackedMinimumArtwork,
            unmeasured: widthLimit
        )
    }

    private func playerPanel(
        artworkSize: CGFloat,
        coverTopInset: CGFloat = 0,
        alignment: HorizontalAlignment,
        controlsAtBottom: Bool = false,
        showsQueueToggle: Bool
    ) -> some View {
        VStack(alignment: alignment, spacing: Self.coverToTitleSpacing) {
            playerCover(size: artworkSize)
                .anchorPreference(key: DulcetPlayerLayoutKey.self, value: .bounds) { [.cover: $0] }
                .frame(maxWidth: .infinity)
                .padding(.top, coverTopInset)

            VStack(alignment: alignment, spacing: 0) {
                trackIdentity(alignment: alignment)
                    .anchorPreference(key: DulcetPlayerLayoutKey.self, value: .bounds) { [.column: $0] }

                playbackProgress
                    .padding(.top, Self.titleToScrubberSpacing)

                transportControls
                    .padding(.top, Self.scrubberToTransportSpacing)

                footer(alignment: alignment, showsQueueToggle: showsQueueToggle)
                    .padding(.top, Self.transportToFooterSpacing)
            }
            // Measured, not estimated: the cover's size is the height this leaves. Its width is
            // the column's, never the cover's, so the measurement does not feed back into itself.
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: {
                playerChromeHeight = $0
            }
            .frame(maxHeight: controlsAtBottom ? .infinity : nil, alignment: .bottom)
        }
    }

    private func playerCover(size: CGFloat) -> some View {
        DulcetPlayerCover(
            artwork: player.current.artwork,
            size: size,
            isPlaying: player.isPlaying,
            scale: coverScale
        )
#if os(iOS)
        .animation(nil) { $0.opacity(coverTravels ? 0 : 1) }
        .matchedGeometryEffect(id: CoverPlace.player, in: coverPlaces)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { largeCoverSize = $0 }
        .modifier(DulcetServiceHintOnCover(size: size, scale: coverScale, isHidden: coverTravels))
#elseif os(macOS)
        .modifier(DulcetServiceHintOnCover(size: size, scale: coverScale, isHidden: false))
#endif
        .modifier(DulcetArtworkSwipes(player: player, onControl: onControl, onDismiss: onDismiss))
    }

    /// Reduce Motion keeps the cover still: the play state is carried by the control.
    private var coverScale: CGFloat {
        player.isPlaying || presentation == .destination || reduceMotion ? 1 : DulcetPlayerCover.pausedScale
    }

    private func trackIdentity(alignment: HorizontalAlignment, actionsBeside: Bool = false) -> some View {
        let actionsBeside = actionsBeside || !dynamicTypeSize.isAccessibilitySize
        return VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
#if os(iOS) || os(macOS)
            // A row of its own: the cover gives way for it where there is no room to spare.
            DulcetListeningLine()
#endif
            HStack(spacing: DulcetSpacing.sm) {
                identityText
                if actionsBeside { identityActions }
            }
            if !actionsBeside { identityActions }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
#if os(tvOS)
        // The heart and More sit past Repeat's right edge, out of its column. Without a section,
        // Up from the transport finds nothing and neither control can be reached (OBSERVED on
        // tvOS 27: focus stayed on Repeat for every press).
        .focusSection()
#endif
    }

    private var identityText: some View {
        VStack(alignment: .leading, spacing: 4) {
#if os(iOS)
            DulcetGlidingTitle(title: player.current.title)
                .accessibilityIdentifier("dulcet.now-playing.title")
#else
            Text(player.current.title)
                .font(.title2.weight(.bold))
#if os(macOS)
                .lineLimit(1)
                .truncationMode(.tail)
#endif
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier("dulcet.now-playing.title")
#endif
            DulcetPlayerArtistLink(
                credits: player.current.credits.filter { $0.role == .artist },
                font: .title3,
                onNavigate: onNavigate
            )
#if os(macOS)
            .lineLimit(1)
#elseif os(iOS)
            .lineLimit(2)
#endif
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var identityActions: some View {
        HStack(spacing: DulcetSpacing.sm) {
#if !os(macOS)
            favouriteButton
#endif
            moreMenu
        }
        // The title grows; its two actions stay in proportion with the transport below them.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
#if os(tvOS)
        // The bar lies under them. While a song can't be moved in there is nothing down there: they sit past
        // Repeat's right edge, and sections alone left Down from them going nowhere (OBSERVED on tvOS 27).
        .onMoveCommand { if $0 == .down, !canScrub { playPauseFocused = true } }
#endif
    }

    private var moreMenu: some View {
        var menu = DulcetNowPlayingMoreMenu(player: player, onNavigate: onNavigate)
#if os(iOS) || os(macOS)
        menu.isListening = store.listenTogether?.isOn == true
#else
        if player.current.hasAtmosMix, store.dolbyAtmos != nil { menu.playsMix = player.audioFormat.isDolbyAtmos }
#endif
        return menu.equatable()
    }

#if os(tvOS)
    /// The player beside lyrics or Up Next. From any line there Left comes to Play, also from one above every control.
    private var televisionColumn: some View {
        VStack(alignment: .leading, spacing: Self.coverToTitleSpacing) {
            playerCover(size: Self.televisionLyricsArtworkSize)
            trackIdentity(alignment: .leading)
            playbackProgress
            transportControls
            footer(alignment: .leading, showsQueueToggle: true)
        }
        .frame(width: Self.televisionLyricsColumnWidth)
        .focusSection()
        .defaultFocus($playPauseFocused, true, priority: .userInitiated)
    }
#endif

    private var transportControls: some View {
#if os(tvOS)
        // A remote's transport: each control in a slot whose center sits further from its
        // neighbours than a focused glyph's platter reaches (observed: jammed together, the
        // focused Play/Pause pill overlapped Previous and Next), at glyph sizes that read from
        // across a room.
        HStack(spacing: 0) {
            controlButton(
                symbol: "shuffle",
                font: .title3,
                label: DulcetStrings.shuffle,
                enabled: player.stationID == nil,
                value: player.shuffleEnabled ? DulcetStrings.controlOn : DulcetStrings.controlOff
            ) {
                onControl(.setShuffle(!player.shuffleEnabled))
            }
            .dulcetForeground(.primaryTextOnWindow)
            .background(player.shuffleEnabled ? Color.primary.opacity(0.12) : .clear, in: RoundedRectangle(cornerRadius: 12))
            .frame(width: Self.televisionTransportEdgeSlot, height: Self.televisionTransportSlotHeight)
            controlButton(
                symbol: "backward.fill",
                font: .system(size: 34, weight: .medium),
                label: DulcetStrings.previous,
                enabled: player.canGoPrevious
            ) {
                DulcetHaptic.skip.play()
                onControl(.previous)
            }
            .frame(width: Self.televisionTransportSkipSlot, height: Self.televisionTransportSlotHeight)
            // The glyph itself, as the system player draws it: no disc behind play/pause.
            controlButton(
                symbol: player.isPlaying ? "pause.fill" : "play.fill",
                font: .system(size: 44, weight: .medium),
                label: player.isPlaying ? DulcetStrings.pause : DulcetStrings.play
            ) {
                DulcetHaptic.playPause.play()
                onControl(player.isPlaying ? .pause : .play)
            }
            .accessibilityIdentifier("dulcet.now-playing.play-pause")
            .focused($playPauseFocused)
            .frame(width: Self.televisionTransportPlayPauseSlot, height: Self.televisionTransportSlotHeight)
            controlButton(
                symbol: "forward.fill",
                font: .system(size: 34, weight: .medium),
                label: DulcetStrings.next,
                enabled: player.canGoNext
            ) {
                DulcetHaptic.skip.play()
                onControl(.next)
            }
            .frame(width: Self.televisionTransportSkipSlot, height: Self.televisionTransportSlotHeight)
            controlButton(
                symbol: repeatSymbol,
                font: .title3,
                label: DulcetStrings.repeatMode,
                enabled: player.stationID == nil,
                value: repeatAccessibilityValue
            ) {
                onControl(.cycleRepeat)
            }
            .dulcetForeground(.primaryTextOnWindow)
            .background(player.repeatMode != .off ? Color.primary.opacity(0.12) : .clear, in: RoundedRectangle(cornerRadius: 12))
            .frame(width: Self.televisionTransportEdgeSlot, height: Self.televisionTransportSlotHeight)
        }
        // Centred on the scrubber above it and the controls below it.
        .frame(maxWidth: .infinity)
        // From above and from below the remote comes to Play, not to whichever control lies nearest.
        .focusSection()
        .defaultFocus($playPauseFocused, true, priority: .userInitiated)
#else
        HStack(spacing: 0) {
            controlButton(
                symbol: "shuffle",
                font: .title3,
                label: DulcetStrings.shuffle,
                // A station has its own order (§29.4).
                enabled: player.stationID == nil,
                value: player.shuffleEnabled ? DulcetStrings.controlOn : DulcetStrings.controlOff
            ) {
                onControl(.setShuffle(!player.shuffleEnabled))
            }
            .dulcetForeground(.primaryTextOnWindow)
            .background(player.shuffleEnabled ? Color.primary.opacity(0.12) : .clear, in: RoundedRectangle(cornerRadius: 12))
            Spacer(minLength: DulcetSpacing.xs)
            controlButton(
                symbol: "backward.fill",
                font: .title,
                label: DulcetStrings.previous,
                enabled: player.canGoPrevious
            ) {
                DulcetHaptic.skip.play()
                onControl(.previous)
            }
            Spacer(minLength: DulcetSpacing.xs)
            // The glyph itself, as the system player draws it: no disc behind play/pause.
            controlButton(
                symbol: player.isPlaying ? "pause.fill" : "play.fill",
                font: .system(size: 44, weight: .medium),
                label: player.isPlaying ? DulcetStrings.pause : DulcetStrings.play
            ) {
                DulcetHaptic.playPause.play()
                onControl(player.isPlaying ? .pause : .play)
            }
            .accessibilityIdentifier("dulcet.now-playing.play-pause")
            Spacer(minLength: DulcetSpacing.xs)
            controlButton(
                symbol: "forward.fill",
                font: .title,
                label: DulcetStrings.next,
                enabled: player.canGoNext
            ) {
                DulcetHaptic.skip.play()
                onControl(.next)
            }
            Spacer(minLength: DulcetSpacing.xs)
            controlButton(
                symbol: repeatSymbol,
                font: .title3,
                label: DulcetStrings.repeatMode,
                enabled: player.stationID == nil,
                value: repeatAccessibilityValue
            ) {
                onControl(.cycleRepeat)
            }
            .dulcetForeground(.primaryTextOnWindow)
            .background(player.repeatMode != .off ? Color.primary.opacity(0.12) : .clear, in: RoundedRectangle(cornerRadius: 12))
        }
        .frame(maxWidth: 420)
        .frame(maxWidth: .infinity)
        // Five controls in one row: at the accessibility text sizes their symbols outgrew an
        // iPhone's width and the outer ones were pushed off screen. The row stops growing at the
        // largest standard size; the title above still grows. ASSUMED, not compared: that the
        // system player caps its transport row the same way.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
#endif
    }

    @ViewBuilder
    private func controlButton(
        symbol: String,
        font: Font,
        label: String,
        enabled: Bool = true,
        value: String? = nil,
        action: @escaping () -> Void
    ) -> some View {
        let button = Button(action: action) {
            Image(systemName: symbol)
                .font(font)
                .symbolRenderingMode(.hierarchical)
                .contentTransition(.symbolEffect(.replace))
                .frame(width: Self.footerControlSide, height: Self.footerControlSide)
                .contentShape(Circle())
        }
#if os(tvOS)
        // One focus treatment for the player: a white circle with room around a clear glyph.
        .buttonStyle(DulcetTVActionButtonStyle(shape: .circle, side: 88, hasRestingPlate: false))
        .disabled(!enabled)
#else
        .dulcetMediaButtonStyle()
        // A plain style does not grey its own label when disabled; a control that cannot act
        // is dimmed, as the system player's are.
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.3)
#endif
        .accessibilityLabel(label)
        if let value {
            button.accessibilityValue(value)
        } else {
            button
        }
    }

    private func footer(alignment: HorizontalAlignment, showsQueueToggle: Bool) -> some View {
        VStack(spacing: DulcetSpacing.sm) {
#if !os(tvOS)
            // At accessibility sizes the queue needs that height: one row fitted above the controls.
            if !(queueIsVisible && dynamicTypeSize.isAccessibilitySize) {
                DulcetPlayerVolumeControl()
#if os(iOS)
                    .dulcetPlayerGestureRegion()
#endif
            }
#endif
#if os(tvOS)
            // Two controls side by side, not the ends of a row laid out for three.
            HStack(spacing: DulcetSpacing.xl) {
                ForEach(footerControls(showsQueueToggle: showsQueueToggle), id: \.self) { control in
                    footerControl(control)
                }
            }
            .frame(maxWidth: .infinity)
            .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
            .focusSection()
#else
            HStack(spacing: 0) {
                ForEach(footerControls(showsQueueToggle: showsQueueToggle), id: \.self) { control in
                    footerControl(control)
                        .frame(maxWidth: .infinity)
                }
            }
            .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
#endif
#if os(tvOS)
            // tvOS routes and sets volume with the remote and the TV, so it names the output.
            Label(DulcetStrings.playingOn(player.outputName), systemImage: "hifispeaker.2")
                .font(.caption)
                .dulcetForeground(.primaryTextOnWindow)
#endif
        }
        .frame(maxWidth: .infinity)
        .anchorPreference(key: DulcetPlayerLayoutKey.self, value: .bounds) { [.footer: $0] }
    }

    private var playbackProgress: some View {
#if os(tvOS)
        let timesGap = DulcetSpacing.xs
#else
        let timesGap = DulcetSpacing.xxs
#endif
        return VStack(spacing: timesGap) {
            // From the first moment, also while the song is still opening: nothing below it moves when it starts.
            // The state is read here, so a scrub redraws the player; the position is read
            // inside, so a playback tick redraws only the progress and the times.
            let preview = scrubPreview?.selection == DulcetScrubSelection(player) ? scrubPreview?.seconds : nil
            let cueShown = bufferingCueShown
            DulcetLivePlaybackTime(store: store) { elapsed in
                progressRows(seconds: displayedSeconds(elapsed: elapsed, preview: preview), cueShown: cueShown)
            }
        }
        .dulcetBufferingCue(for: player, shown: $bufferingCueShown)
    }

    private var losslessMark: some View {
        Text(DulcetStrings.lossless)
            .font(.caption.weight(.semibold))
            .lineLimit(1)
            .accessibilityIdentifier("dulcet.now-playing.lossless")
    }

    /// The progress line and the times at `seconds`, the live or scrubbed position.
    @ViewBuilder
    private func progressRows(seconds: Double, cueShown: Bool) -> some View {
        VStack(spacing: 0) {
            playbackProgressIndicator(seconds: seconds)
                .accessibilityLabel(DulcetStrings.nowPlaying)
                .accessibilityValue(DulcetStrings.playbackProgress(
                    elapsed: displayedElapsed(seconds).dulcetDuration,
                    duration: player.duration.dulcetDuration
                ))
            HStack {
                Text(displayedElapsed(seconds).dulcetDuration)
                    .accessibilityLabel(DulcetStrings.elapsedTime)
                    .accessibilityValue(displayedElapsed(seconds).dulcetDuration)
                Spacer()
                // Between the times, as Apple Music shows it. The buffering cue takes the same
                // place and wins while it shows.
                if !(player.phase == .buffering && cueShown) {
                    if let streamed = player.current.streamed {
                        DulcetStreamedSongMark(song: streamed)
                        Spacer()
                    }
#if os(tvOS)
                    // Nothing between the times takes the remote: the choice of the two is in More.
                    if player.audioFormat.isDolbyAtmos {
                        DulcetDolbyAtmosMark(pair: .primaryTextOnWindow)
                        Spacer()
                    } else if player.audioFormat.isLossless {
                        losslessMark
                        Spacer()
                    }
#else
                    // A song that is still opening does not say yet which of the two it plays.
                    if player.audioFormat.isDolbyAtmos || (player.current.hasAtmosMix && store.dolbyAtmos != nil
                        && (player.progressBegan || player.phase == .paused)) {
                        DulcetDolbyAtmosSwitch(playsMix: player.audioFormat.isDolbyAtmos)
                        Spacer()
                    } else if player.audioFormat.isLossless {
                        losslessMark
                        Spacer()
                    }
#endif
                }
                Text(displayedRemaining(seconds).map { DulcetStrings.remaining($0.dulcetDuration) } ?? DulcetStrings.readerTrackDurationUnknown)
                    .accessibilityLabel(DulcetStrings.remainingTime)
                    .accessibilityValue(displayedRemaining(seconds).dulcetDuration)
            }
            .font(.caption.monospacedDigit())
            .dulcetForeground(.primaryTextOnWindow)
            // They grow with the text into the accessibility sizes, as the title does, and
            // stop at the second: capped at xxxLarge they stayed about default size while
            // the title doubled (round 11 XXXL frames), and uncapped they outgrew the
            // queue's own capped titles.
            .dynamicTypeSize(...DynamicTypeSize.accessibility2)
            .overlay {
                if player.phase == .buffering, cueShown {
                    HStack(spacing: DulcetSpacing.xs) {
                        ProgressView().controlSize(.mini)
                        Text(store.connectionTrouble ?? DulcetStrings.buffering).font(.caption).lineLimit(1).minimumScaleFactor(0.8)
                    }
                    // Between the times.
                    .padding(.horizontal, DulcetSpacing.xxl)
                    .accessibilityIdentifier("dulcet.now-playing.buffering")
                }
            }
        }
    }

    @ViewBuilder
    private func playbackProgressIndicator(seconds: Double) -> some View {
#if os(tvOS)
        DulcetTVScrubber(value: scrubValue(player.duration == nil ? 0 : seconds), duration: durationSeconds,
                         song: DulcetScrubSelection(player), isSeekable: canScrub, onEditingChanged: scrubEditingChanged) {
            onControl(player.isPlaying ? .pause : .play)
        }
        .onDisappear { scrubPreview = nil }
#else
        if player.seekability == .seekable, player.duration != nil {
#if os(macOS)
            Slider(value: scrubValue(seconds), in: 0...durationSeconds, onEditingChanged: scrubEditingChanged)
            .accessibilityLabel(DulcetStrings.nowPlaying)
#else
            DulcetScrubber(
                value: scrubValue(seconds),
                in: 0...durationSeconds,
                onEditingChanged: scrubEditingChanged
            )
            .id(DulcetScrubSelection(player))
            .opacity(0.65)
#if os(iOS)
            .dulcetPlayerGestureRegion()
#endif
#endif
        } else {
#if os(macOS)
            // As tall as the slider that takes its place.
            Slider(value: .constant(0)).hidden().accessibilityHidden(true)
                .overlay { ProgressView(value: player.duration == nil ? 0 : seconds, total: durationSeconds) }
#else
            ProgressView(value: player.duration == nil ? 0 : seconds, total: durationSeconds)
#if os(iOS)
                .frame(height: DulcetScrubber.rowHeight)
#endif
#endif
        }
#endif
    }

#if os(tvOS)
    private var canScrub: Bool { player.seekability == .seekable && player.duration != nil }
#endif

    private func scrubValue(_ seconds: Double) -> Binding<Double> {
        Binding(get: { seconds }, set: { scrubPreview = (DulcetScrubSelection(player), $0) })
    }

    private func scrubEditingChanged(_ editing: Bool) {
        guard !editing, let preview = scrubPreview, preview.selection == DulcetScrubSelection(player) else { return }
        scrubPreview = nil
        guard let current = store.snapshot.nowPlaying, preview.selection == DulcetScrubSelection(current) else { return }
        onControl(.seek(.milliseconds(Int64((preview.seconds * 1_000).rounded()))))
    }

    private func displayedSeconds(elapsed: Duration, preview: Double?) -> Double {
        min(max(0, preview ?? elapsed.dulcetSeconds), player.duration?.dulcetSeconds ?? .infinity)
    }

    private func displayedElapsed(_ seconds: Double) -> Duration {
        .milliseconds(Int64((seconds * 1_000).rounded()))
    }

    private func displayedRemaining(_ seconds: Double) -> Duration? {
        player.duration.map { max(.zero, $0 - displayedElapsed(seconds)) }
    }

    private var durationSeconds: Double {
        player.duration?.dulcetSeconds ?? 1
    }

    private var repeatSymbol: String {
        switch player.repeatMode {
        case .off, .all: "repeat"
        case .one: "repeat.1"
        }
    }

    private var repeatAccessibilityValue: String {
        switch player.repeatMode {
        case .off: DulcetStrings.repeatOff
        case .all: DulcetStrings.repeatAll
        case .one: DulcetStrings.repeatOne
        }
    }

    private var queuePanel: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.md) {
            Text(DulcetStrings.queue)
                .font(.title2.weight(.semibold))
                .accessibilityAddTraits(.isHeader)

            VStack(spacing: 0) {
                ForEach(Array(player.queue.enumerated()), id: \.element.id) { index, track in
                    DulcetTrackRow(
                        track: track,
                        showAlbum: true,
                        index: index + 1,
                        surface: .regularMaterial,
                        isCurrent: index == player.currentIndex
                    )
                    .dulcetTrackContextMenu(track: track, onNavigate: onNavigate)
                    if track.id != player.queue.last?.id {
                        DulcetTrackListSeparator(songRowShowingIndex: true, artwork: true)
                    }
                }
            }
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .dulcetForeground(.primaryTextOnRegularMaterial)
            .overlay {
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .stroke(Color.dulcetSeparator.opacity(0.55), lineWidth: 1)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// What a swipe across the player's artwork asks for: left for the next track, right for the
/// previous one, as the system player does, and down to close a presented player. Each
/// direction must dominate the other, so a diagonal drag does nothing rather than guessing, and
/// a control that is unavailable is not reached by swiping either.
/// More's button and everything in it. A view of its own that reads only what its items show:
/// while a track plays, each progress tick gave the player a new value, and rebuilding this menu
/// with it replaced the open menu under the finger (OBSERVED on iOS 27 in run 42245919600: Rating
/// read as not hittable on iPad, and a tap on an iPhone highlighted the row and opened nothing).
struct DulcetNowPlayingMoreMenu: View, Equatable {
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack
    let sleepTimer: DulcetSleepTimerState?
    let onNavigate: () -> Void
    /// Read here, not only in the item, so that an open menu is rebuilt when a session begins or ends.
    var isListening = false
    /// On Apple TV the song's choice between Dolby Atmos and stereo is here; nil for a song without a mix.
    var playsMix: Bool?

    init(player: DulcetNowPlaying, onNavigate: @escaping () -> Void) {
        track = player.current
        sleepTimer = player.sleepTimer
        self.onNavigate = onNavigate
    }

    nonisolated static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.track == rhs.track && lhs.sleepTimer == rhs.sleepTimer && lhs.isListening == rhs.isListening
            && lhs.playsMix == rhs.playsMix
    }

    var body: some View {
        Menu {
            DulcetNowPlayingMenuItems(track: track, sleepTimer: sleepTimer, playsMix: playsMix, onNavigate: onNavigate)
        } label: {
            Image(systemName: "ellipsis")
                .font(.title3.weight(.medium))
                .frame(width: DulcetNowPlayingView.footerControlSide, height: DulcetNowPlayingView.footerControlSide)
                .contentShape(Circle())
        }
        .menuIndicator(.hidden)
#if os(tvOS)
        .menuStyle(.button)
        .buttonStyle(DulcetTVActionButtonStyle(shape: .circle))
#else
        .dulcetMediaButtonStyle()
#endif
        .accessibilityLabel(DulcetStrings.more)
        .accessibilityIdentifier("dulcet.now-playing.more")
#if !os(tvOS)
        .dulcetSongShareHost()
#endif
    }
}

/// What can be done with the song that plays: in More, and on the Mac by a right click on the song.
struct DulcetNowPlayingMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack
    let sleepTimer: DulcetSleepTimerState?
    var playsMix: Bool?
    let onNavigate: () -> Void

    var body: some View {
        DulcetTrackMenuItems(
            track: track.replacingDownloadState(store.downloadState(for: track)),
            onPlay: nil, queueAddition: nil, offersAlbum: true, publishedRating: nil,
            onDownload: store.downloadAction(for: track), onNavigate: onNavigate, nowPlaying: true
        )
        Section {
            if let playsMix {
                Menu(DulcetStrings.dolbyAtmos, systemImage: "hifispeaker.2") {
                    DulcetDolbyAtmosChoice(playsMix: playsMix)
                }
                .accessibilityIdentifier("dulcet.now-playing.dolby-atmos")
            }
            DulcetNowPlayingSleepTimerMenu(timer: sleepTimer)
        }
    }
}

#if os(macOS)
extension View {
    /// The playing song's menu on a right click, as in Music's player. A streaming service's song has none.
    func dulcetMacNowPlayingMenu(_ player: DulcetNowPlaying?, onNavigate: @escaping () -> Void = {}) -> some View {
        contentShape(Rectangle())
            .contextMenu {
                if let player, player.current.streamed == nil {
                    DulcetNowPlayingMenuItems(track: player.current, sleepTimer: player.sleepTimer, onNavigate: onNavigate)
                }
            }
            .dulcetSongShareHost()
    }
}
#endif

/// The sleep timer's menu, in the footer and inside More.
private struct DulcetNowPlayingSleepTimerMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    let timer: DulcetSleepTimerState?

    var body: some View {
        Menu {
            Picker(DulcetStrings.sleepTimer, selection: Binding(
                get: { timer?.choice },
                set: { store.setSleepTimer($0) }
            )) {
                Text(DulcetStrings.sleepTimerOff).tag(DulcetSleepTimerChoice?.none)
                ForEach(DulcetSleepTimerChoice.allCases) { choice in
                    Text(choice.label).tag(Optional(choice))
                }
            }
            .pickerStyle(.inline)
        } label: {
            Label(DulcetStrings.sleepTimer, systemImage: timer == nil ? "moon.zzz" : "moon.zzz.fill")
        }
        .menuIndicator(.hidden)
        .dulcetMediaButtonStyle()
        .accessibilityLabel(DulcetStrings.sleepTimer)
        .accessibilityValue(DulcetNowPlayingView.sleepTimerValue(timer))
        .accessibilityIdentifier("dulcet.now-playing.sleep-timer")
    }
}

enum DulcetArtworkSwipe: Equatable {
    case next
    case previous
    case dismiss

    static let horizontalThreshold: CGFloat = 80
    static let dismissThreshold: CGFloat = 120

    static func action(
        for translation: CGSize,
        canGoNext: Bool,
        canGoPrevious: Bool,
        canDismiss: Bool
    ) -> DulcetArtworkSwipe? {
        let across = translation.width
        let down = translation.height
        if abs(across) > horizontalThreshold, abs(down) < abs(across) / 2 {
            if across < 0 { return canGoNext ? .next : nil }
            return canGoPrevious ? .previous : nil
        }
        if canDismiss, down > dismissThreshold, abs(across) < down / 2 {
            return .dismiss
        }
        return nil
    }
}

/// Swipes on the artwork: next, previous, and -- for a presented player -- close. The cover
/// follows a horizontal drag a little, so the swipe is seen to be taken; under Reduce Motion it
/// stays still. Touch or pointer drag: an iPad's pointer drives the same gesture, and on a Mac a
/// drag on the cover means nothing.
private struct DulcetArtworkSwipes: ViewModifier {
    let player: DulcetNowPlaying
    let onControl: (DulcetPlaybackControlIntent) -> Void
    let onDismiss: (() -> Void)?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @GestureState private var followOffset: CGFloat = 0

    func body(content: Content) -> some View {
#if os(iOS)
        content
            .offset(x: reduceMotion ? 0 : followOffset)
            .animation(reduceMotion ? nil : .spring(duration: 0.3), value: followOffset)
            // Simultaneous: the player sits in a scroll view, whose own pan would otherwise take
            // the drag before this gesture saw it.
            .simultaneousGesture(
                DragGesture(minimumDistance: 24)
                    .updating($followOffset) { value, offset, _ in
                        let across = value.translation.width
                        offset = abs(across) > abs(value.translation.height) ? across * 0.35 : 0
                    }
                    .onEnded { value in
                        let action = DulcetArtworkSwipe.action(
                            for: value.translation,
                            canGoNext: player.canGoNext,
                            canGoPrevious: player.canGoPrevious,
                            canDismiss: onDismiss != nil
                        )
                        DulcetUIProofMarkers.record("swipe:\(action.map { "\($0)" } ?? "none")")
                        if action == .next || action == .previous { DulcetHaptic.swipeSkip.play() }
                        switch action {
                        case .next: onControl(.next)
                        case .previous: onControl(.previous)
                        case .dismiss: onDismiss?()
                        case nil: break
                        }
                    }
            )
#else
        content
#endif
    }
}

/// Fades only the content's opacity when the morph hides or shows it: a layout change arriving in
/// the same update moves at once rather than animating with the fade.
struct DulcetPlayerMorphFade: ViewModifier {
    let hidden: Bool
    let fade: Animation?
    func body(content: Content) -> some View {
        content.animation(fade) { $0.opacity(hidden ? 0 : 1) }
    }
}

/// Keep the controls and title in place while the cover dissolves into the selected artwork.
struct DulcetPlayerTrackArtwork: View {
    let artwork: DulcetArtwork
    let size: CGFloat
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
#if os(iOS)
        ZStack {
            DulcetArtworkView(artwork: artwork, size: size)
                .id(artwork.remoteReference.map(AnyHashable.init) ?? AnyHashable(artwork))
                .transition(.opacity)
        }
        .animation(reduceMotion ? nil : Self.dissolve, value: artwork)
#else
        DulcetArtworkView(artwork: artwork, size: size)
#endif
    }

    static let dissolve: Animation = .easeInOut(duration: 0.24)
}

/// The presented player's cover and its shadow shrink together while paused.
struct DulcetPlayerCover: View {
    /// How far a presented player's cover shrinks while paused.
    static let pausedScale: CGFloat = 0.86
    let artwork: DulcetArtwork
    let size: CGFloat
    let isPlaying: Bool
    let scale: CGFloat
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        DulcetPlayerTrackArtwork(artwork: artwork, size: size)
#if os(iOS)
            // Inside the scale, so the morph lands on the cover as drawn, paused or playing.
            .dulcetPlayerMorphAnchor(.playerArtwork)
#endif
            .shadow(color: .black.opacity(isPlaying ? 0.28 : 0.14), radius: 18, y: 8)
            .scaleEffect(scale)
            // A little overshoot on the way back up: the cover springs out on play. Reduce Motion
            // takes the animation away (and the caller keeps the scale at 1).
            .animation(reduceMotion ? nil : Self.spring, value: isPlaying)
    }

    /// Shrinking on pause and growing on play use one spring, so the pair reads as one gesture.
    static let spring: Animation = .spring(duration: 0.5, bounce: 0.3)
}

/// The artwork's own colours, blurred, glowing out from behind the cover: the player takes on
/// the album's tint. Deliberately a glow around the cover rather than a blurred background under
/// the whole player: every text colour on the player is a registered contrast pair measured
/// against the window colour, and an arbitrary cover under that text would void the
/// measurement. So the glow is clipped to ``reach`` points past the cover's edge, which is less
/// than every gap between the cover and text (``DulcetNowPlayingView/coverToTitleSpacing`` and
/// its siblings), and fades to nothing before the clip. Reduce Transparency removes it. Not on
/// tvOS, whose player is unchanged.
struct DulcetArtworkGlow: View {
    /// How far past the cover's edge the glow reaches, and not a point further.
    static let reach: CGFloat = DulcetSpacing.sm
    let artwork: DulcetArtwork
    let size: CGFloat
    @Environment(\.accessibilityReduceTransparency) private var systemReduceTransparency
    @Environment(\.dulcetReduceTransparencyOverride) private var reduceTransparencyOverride

    var body: some View {
#if !os(tvOS)
        if !(reduceTransparencyOverride ?? systemReduceTransparency) {
            let outer = size + 2 * Self.reach
            DulcetArtworkView(artwork: artwork, size: size)
                .scaleEffect(outer / max(size, 1))
                // A layout frame of the glow's full extent, so the mask and the clip below are
                // measured from it rather than from the cover's own frame.
                .frame(width: outer, height: outer)
                .blur(radius: Self.reach / 2)
                .opacity(0.55)
                // Fades out inside the clip, so the clip never shows as an edge.
                .mask {
                    RoundedRectangle(cornerRadius: Self.reach * 2, style: .continuous)
                        .padding(Self.reach / 2)
                        .blur(radius: Self.reach / 4)
                }
                .clipped()
                .allowsHitTesting(false)
                .accessibilityHidden(true)
        }
#endif
    }
}

private struct DulcetReduceTransparencyOverrideKey: EnvironmentKey {
    static let defaultValue: Bool? = nil
}

extension EnvironmentValues {
    /// Stands in for the system's Reduce Transparency where a test renders the player: SwiftUI
    /// does not let an environment set `accessibilityReduceTransparency` itself. Nil, the
    /// default, reads the system setting.
    var dulcetReduceTransparencyOverride: Bool? {
        get { self[DulcetReduceTransparencyOverrideKey.self] }
        set { self[DulcetReduceTransparencyOverrideKey.self] = newValue }
    }
}

#if os(iOS)
/// The player presented from the now-playing bar over the whole window. It reads the store, so it
/// follows the queue as tracks change and says so when playback is still opening or has failed.
struct DulcetNowPlayingSheet: View {
    @Bindable var store: DulcetPresentationStore
    @Environment(\.dulcetPlayerTransition) private var playerTransition
    var presentation: DulcetNowPlayingView.Presentation = .sheet
    let onClose: () -> Void

    var body: some View {
        NavigationStack {
            // The toolbar belongs to this stable container, not to each playback branch.
            // A Group distributes it to its child: short AutoPlay tracks repeatedly replace
            // the close control while moving between the player and Preparing playback.
            ZStack {
                if store.snapshot.playbackFailed {
                    DulcetPlaybackFailedView(
                        failure: store.snapshot.playbackFailure,
                        onControl: store.sendPlaybackControl
                    )
                } else if let player = store.snapshot.nowPlaying {
                    DulcetNowPlayingView(
                        player: player,
                        presentation: presentation,
                        onControl: store.sendPlaybackControl,
                        onEdit: store.editQueue,
                        onNavigate: onClose,
                        onDismiss: nil
                    )
                } else if store.snapshot.playbackStatus == .preparing {
                    DulcetPlaybackPreparingView()
                } else {
                    DulcetUnavailableDestinationView(
                        symbol: "waveform",
                        title: DulcetStrings.nowPlayingUnavailableTitle,
                        message: DulcetStrings.nowPlayingUnavailableBody
                    )
                }
            }
            // The page in a navigation stack has a safe area of its own. Opened after a search on an
            // iPad since turned, it kept the upright keyboard's room at its bottom, 340 points on an
            // iPad mini, though the window and the player's host had let go of it (OBSERVED on iPadOS 27.0).
            .ignoresSafeArea(.keyboard, edges: .bottom)
            .toolbarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button(action: onClose) {
                        Image(systemName: "chevron.down")
                            .font(.body.weight(.semibold))
                    }
                    .accessibilityLabel(DulcetStrings.closeNowPlaying)
                    .accessibilityIdentifier("dulcet.now-playing.close")
                    .modifier(DulcetPlayerMorphFade(
                        hidden: playerTransition?.morph.contentHidden == true,
                        fade: playerTransition?.morph.fade
                    ))
                }
            }
        }
        // The player has no now-playing bar to draw them above, so it draws its own, along its
        // bottom edge -- clear of the close button in its navigation bar.
        .dulcetPlaybackFeedback(store: store, drawsNotices: true)
        .dulcetUIProofMarkers()
        .background(Color.dulcetWindow.ignoresSafeArea())
        .tint(.white)
        .accentColor(.white)
        .environment(\.colorScheme, .dark)
    }
}
#endif

#endif

/// The song a scrubber was taken hold of on, so that letting go never moves the one after it.
struct DulcetScrubSelection: Hashable {
    let sessionID: DulcetPlaybackSessionID?
    let trackID: DulcetProviderItemID

    init(_ player: DulcetNowPlaying) {
        sessionID = player.sessionID
        trackID = player.current.id
    }
}
