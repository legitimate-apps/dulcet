#if os(macOS) || os(iOS)
import SwiftUI

/// The persistent now-playing bar: what is playing, play/pause and next, on every screen while a
/// queue exists. Activating the bar itself opens the full player.
///
/// It reads the snapshot's playback status as well as its now-playing value, so a track that is
/// still opening, or one that failed, is said out loud rather than making the bar vanish and
/// reappear between tracks. A failed track is not a dead end: the bar names it and offers Try
/// Again and Skip in place of play/pause and next, and can be dismissed. The Mac window's bar is
/// ``DulcetMacPlayerBar``.
struct DulcetNowPlayingBar: View {
#if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.scenePhase) private var scenePhase
#endif
    private var wideCompact: Bool {
#if os(iOS)
        horizontalSizeClass == .regular
#else
        false
#endif
    }

    @Bindable var store: DulcetPresentationStore
    let onOpen: () -> Void
    private let openAccount = DulcetAccountOpener()

    static let identifier = "dulcet.mini-player"

    @State private var bufferingCueShown = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
#if os(iOS)
    @State private var nearbyArtworkLoads: [DulcetArtworkReference: any DulcetArtworkFetchOperation] = [:]
    /// The playing cover at the full player's size, so the player's opening morph carries a sharp
    /// cover rather than an enlarged thumbnail.
    @State private var playerSizeArtworkLoad: (any DulcetArtworkFetchOperation)?
    /// How far the names follow a horizontal drag: the playing song's, with its neighbours' beside
    /// it. The cover stays, as in the system player.
    @State private var swipeTravel: CGFloat = 0
    /// The neighbours stand beside the playing song until the last slide has ended.
    @State private var swipeShows = false
    /// Which way a swiped song comes in while its skip has not arrived yet.
    @State private var swipeArrives: DulcetMiniPlayerSwipe?
    /// Until then the songs still slide, and a new drag catches them instead of making them jump.
    @State private var swipeSettles = Date.distantPast
    @State private var swipeAxis: DulcetMiniPlayerSwipe.Axis?
    @State private var swipeWidth: CGFloat = 240 // design-token: allow gesture state, replaced by the measured bar width
    /// True while a swipe is down. Gesture state resets on its own when the system cancels the
    /// swipe -- the player's opening pan taking over -- where `onEnded` never runs.
    @GestureState private var swipeInProgress = false
#endif

    @ViewBuilder
    var body: some View {
#if os(iOS)
        Group {
            if #available(iOS 26.0, *) {
                DulcetMiniPlayerAccessoryLayout { inline in bar(inline: inline) }
            } else {
                bar(inline: false)
            }
        }
        .onChange(of: nearbyArtworkReferences, initial: true) { _, references in
            warmNearbyArtwork(references)
        }
        .onChange(of: store.snapshot.nowPlaying?.current.artwork.remoteReference, initial: true) { _, reference in
            warmPlayerSizeArtwork(reference)
        }
        .onChange(of: defersExtraArtwork) { _, _ in
            warmNearbyArtwork(nearbyArtworkReferences)
            warmPlayerSizeArtwork(store.snapshot.nowPlaying?.current.artwork.remoteReference)
        }
        .onDisappear {
            warmNearbyArtwork([])
            warmPlayerSizeArtwork(nil)
        }
#else
        bar(inline: false)
#endif
    }

    /// The quiet cue that audio is late: shown only once the same entry has been buffering for
    /// ``DulcetBufferingCue/delay``, so an ordinary skip names the next track and says nothing
    /// else (see ``DulcetBufferingCue``).
    private var isBuffering: Bool {
#if DEBUG
        // An explicit screenshot instrument exercises the spinner and copy without changing
        // the engine, the queue or playback identity. It is not a buffering recovery proof.
        if ProcessInfo.processInfo.arguments.contains("-dulcet-capture-mini-buffering") { return true }
#endif
        return bufferingCueShown && store.snapshot.nowPlaying?.phase == .buffering
    }

    private func bar(inline: Bool) -> some View {
        HStack(spacing: DulcetSpacing.sm) {
            openButton(inline: inline)
            if store.snapshot.playbackFailed {
                failureActions
            } else {
                transport(inline: inline)
            }
        }
        .padding(.leading, DulcetSpacing.sm)
        .padding(.trailing, DulcetSpacing.sm)
        .padding(.vertical, DulcetSpacing.xs)
#if os(iOS)
        // The capsule the full player grows out of and shrinks back into.
        .dulcetPlayerMorphAnchor(.miniBar)
#endif
        // A bar that grew with accessibility text sizes would cover the screen it floats over
        // and push its own controls off the edge; the full player is where large text goes.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .dulcetBufferingCue(for: store.snapshot.nowPlaying, shown: $bufferingCueShown)
        .dulcetSongRequests(for: store.snapshot.nowPlaying.map { [$0.current] } ?? [])
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(Self.identifier)
    }

    private static let coverSize: CGFloat = 36 // design-token: allow the mini player's cover

    private func openButton(inline: Bool) -> some View {
        Button {
            DulcetUIProofMarkers.record("mini-player-open")
            onOpen()
        } label: {
            HStack(spacing: DulcetSpacing.sm) {
                artwork
#if os(iOS)
                    .dulcetPlayerMorphAnchor(.miniArtwork)
#endif
                identity(inline: inline)
#if os(iOS)
                    .transaction {
                        $0.animation = nil
                        $0.disablesAnimations = true
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background { swipeNeighbours(inline: inline) }
                    // One moving thing: the words change without animation, but slide.
                    .geometryGroup()
                    .offset(x: swipeTravel)
                    .mask { swipeMask }
#endif
#if !os(iOS)
                Spacer(minLength: 0)
#endif
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
#if os(iOS)
        .onChange(of: currentEntry?.id) { _, _ in
            guard let action = swipeArrives else { return }
            slideIn(action)
        }
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { swipeWidth = max(120, $0) }
        // Horizontal: next or previous. It wins over the button only once the finger has moved,
        // so a tap still opens the player; a pan that starts upward is left to the opening
        // transition, which recognises alongside it (`DulcetPlayerTransition`).
        .highPriorityGesture(swipeGesture)
        .onChange(of: swipeInProgress) { _, down in
            // A swipe ended either way: no axis outlives it, and a cancelled one settles back.
            // Deferred, so a released swipe's `onEnded` reads its axis first and owns the settle.
            guard !down else { return }
            Task { @MainActor in
                guard !swipeInProgress else { return }
                swipeAxis = nil
                guard swipeTravel != 0, Date.now >= swipeSettles else { return }
                settleSwipe()
            }
        }
        .dulcetPlayerGestureRegion(source: true)
        .accessibilityActions {
            if !store.snapshot.playbackFailed, let player = store.snapshot.nowPlaying {
                if inline && player.canGoNext {
                    Button(DulcetStrings.next) { store.sendPlaybackControl(.next) }
                }
                if (inline || !wideCompact) && player.canGoPrevious {
                    Button(DulcetStrings.previous) { store.sendPlaybackControl(.previous) }
                }
            }
        }
#endif
        .dulcetHoverEffect()
        .accessibilityIdentifier("\(Self.identifier).open")
        .accessibilityLabel(words.spoken(isBuffering: isBuffering))
        .accessibilityHint(DulcetStrings.openNowPlayingHint)
        .dulcetForeground(.primaryTextOnRegularMaterial)
    }

    @ViewBuilder
    private var artwork: some View {
        let size = Self.coverSize
#if os(iOS) || os(macOS)
        // The bar is drawn before Home.
        let _ = store.librarySession?.playerCover?.bring(to: store)
#endif
        if !store.snapshot.playbackFailed, let player = store.snapshot.nowPlaying {
            DulcetPlayerTrackArtwork(artwork: player.current.artwork, size: size)
                .id(store.playerCoverArrivals)
                .shadow(color: .black.opacity(0.12), radius: 3, y: 1)
                .overlay {
                    if isBuffering {
                        ProgressView()
                            .controlSize(.small)
                            .padding(5)
                            .background(.regularMaterial, in: Circle())
                    }
                }
        } else {
            RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius * 0.6, style: .continuous)
                .fill(Color.dulcetControl)
                .frame(width: size, height: size)
                .overlay {
                    if store.snapshot.playbackStatus == .preparing {
                        ProgressView().controlSize(.small)
                    } else {
                        Image(systemName: "exclamationmark.triangle")
                            .dulcetForeground(.secondaryTextOnControl)
                    }
                }
                .accessibilityHidden(true)
        }
    }

    /// One line each, as a music player's bar is, in every state. A failure once took two lines
    /// each, and the system's mini player keeps one height: the wrapped title and status spilled
    /// out of the capsule over the page (OBSERVED in the iPhone offline frames). The whole
    /// sentence is still what VoiceOver reads (``accessibilityLabel``), and the full player says it.
    private func identity(inline: Bool) -> some View {
        let lines = 1
        return VStack(alignment: .leading, spacing: 1) {
            Text(words.title)
                .font(.subheadline.weight(.semibold))
                .lineLimit(lines)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier("\(Self.identifier).title")
            if let subtitle = words.subtitle, !inline {
                Text(subtitle)
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnRegularMaterial)
                    .lineLimit(lines)
                    .fixedSize(horizontal: false, vertical: true)
            }
            // Under the words it measures. Along the capsule's bottom edge a straight line
            // stopped short of the rounded ends and read as detached.
            if wideCompact, !inline, let player = store.snapshot.nowPlaying {
                DulcetLivePlaybackTime(store: store) { elapsed in
                    ProgressView(value: player.progressFraction(at: elapsed) ?? 0)
                }
                    .tint(.primary.opacity(0.45))
                    .scaleEffect(y: 0.6)
                    .frame(maxWidth: .infinity)
                    .padding(.top, 2)
                    .accessibilityHidden(true)
            }
        }
    }

    private func transport(inline: Bool) -> some View {
        HStack(spacing: DulcetSpacing.xxs) {
            let player = store.snapshot.nowPlaying
            if wideCompact && !inline {
                transportButton(
                    symbol: "backward.fill",
                    label: DulcetStrings.previous,
                    identifier: "previous",
                    enabled: player?.canGoPrevious == true
                ) {
                    DulcetHaptic.skip.play()
                    store.sendPlaybackControl(.previous)
                }
            }
            if !inline, let current = player?.current, current.streamed != nil {
                DulcetStreamedSongRequest(track: current, identifier: "\(Self.identifier).request")
            }
            transportButton(
                symbol: player?.isPlaying == true ? "pause.fill" : "play.fill",
                label: player?.isPlaying == true ? DulcetStrings.pause : DulcetStrings.play,
                identifier: "play-pause",
                enabled: player != nil,
                prominent: true
            ) {
                DulcetHaptic.playPause.play()
                store.sendPlaybackControl(player?.isPlaying == true ? .pause : .play)
            }
            if !inline {
            transportButton(
                symbol: "forward.fill",
                label: DulcetStrings.next,
                identifier: "next",
                enabled: player?.canGoNext == true
            ) {
                DulcetHaptic.skip.play()
                store.sendPlaybackControl(.next)
            }
            }
        }
        .dulcetForeground(.primaryTextOnRegularMaterial)
    }

    /// Try Again, Skip and Dismiss, in place of play/pause and next while the track has failed.
    /// Skip is shown only when it has somewhere to go, as in the player: a disabled Skip here and
    /// none there said two different things about the same failure.
    private var failureActions: some View {
        let failure = store.snapshot.playbackFailure ?? .undescribed
        return HStack(spacing: DulcetSpacing.xxs) {
            if store.offersSignOutWhileRefused {
                transportButton(symbol: "person.crop.circle", label: DulcetStrings.signInAgain, identifier: "sign-in-again", enabled: true) { openAccount(store) }
            } else if failure.canRetry {
                transportButton(
                    symbol: "arrow.clockwise",
                    label: DulcetStrings.playbackRetry,
                    identifier: "retry",
                    enabled: true
                ) { store.sendPlaybackControl(.retry) }
            }
            if failure.canSkip {
                transportButton(
                    symbol: "forward.end.fill",
                    label: DulcetStrings.playbackSkip,
                    identifier: "skip",
                    enabled: true
                ) { store.sendPlaybackControl(.next) }
            }
            transportButton(
                symbol: "xmark",
                label: DulcetStrings.playbackFailureDismiss,
                identifier: "dismiss",
                enabled: true
            ) { store.dismissPlaybackFailure() }
        }
        .dulcetForeground(.primaryTextOnRegularMaterial)
    }

    private func transportButton(
        symbol: String,
        label: String,
        identifier: String,
        enabled: Bool,
        prominent: Bool = false,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: prominent ? 20 : 18, weight: .medium))
                .contentTransition(.symbolEffect(.replace))
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .dulcetHoverEffect()
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.35)
        .accessibilityLabel(label)
        .accessibilityIdentifier("\(Self.identifier).\(identifier)")
#if os(macOS)
        .help(label)
#endif
    }

    private var words: DulcetNowPlayingBarWords {
        .init(snapshot: store.snapshot, waitsFor: isBuffering ? store.connectionTrouble : store.playbackFailureReason)
    }

#if os(iOS)
    // Warm only the neighbours the same queue can select. The full cover can then draw from
    // the shared cache immediately while its larger rendition loads at the normal size.
    private var nearbyArtworkReferences: [DulcetArtworkReference] {
        guard store.snapshot.accountConnected, let player = store.snapshot.nowPlaying,
              let index = player.currentEntryIndex else { return [] }
        let entries = player.queueEntries
        let next = index + 1 == entries.count && player.repeatMode == .all ? 0 : index + 1
        var references: [DulcetArtworkReference] = []
        for offset in [next, index - 1] where entries.indices.contains(offset) {
            if let reference = entries[offset].track.artwork.remoteReference,
               reference != player.current.artwork.remoteReference, !references.contains(reference) {
                references.append(reference)
            }
        }
        return references
    }

    private var defersExtraArtwork: Bool {
        store.librarySession?.isMeteredNetwork == true && scenePhase != .active
    }

    private func warmPlayerSizeArtwork(_ reference: DulcetArtworkReference?) {
        playerSizeArtworkLoad?.cancel()
        playerSizeArtworkLoad = nil
        guard !defersExtraArtwork, let reference, store.accountConnected,
              store.cachedArtwork(reference, sizeBucket: .pixels1024, allowingOtherSizes: false) == nil else { return }
        playerSizeArtworkLoad = store.loadArtwork(reference, sizeBucket: .pixels1024) { _ in }
    }

    private func warmNearbyArtwork(_ references: [DulcetArtworkReference]) {
        let wanted = defersExtraArtwork ? [] : references
        for reference in nearbyArtworkLoads.keys.filter({ !wanted.contains($0) }) {
            nearbyArtworkLoads.removeValue(forKey: reference)?.cancel()
        }
        for reference in wanted where nearbyArtworkLoads[reference] == nil {
            if store.cachedArtwork(reference, sizeBucket: .pixels256) == nil {
                nearbyArtworkLoads[reference] = store.loadArtwork(reference, sizeBucket: .pixels256) { _ in }
            }
        }
    }

    private func entry(_ step: Int) -> DulcetQueueEntry? {
        guard let player = store.snapshot.nowPlaying, let index = player.currentEntryIndex else { return nil }
        let entries = player.queueEntries
        if step == 1, index + 1 == entries.count, player.repeatMode == .all, entries.count > 1 { return entries.first }
        return entries.indices.contains(index + step) ? entries[index + step] : nil
    }

    private var currentEntry: DulcetQueueEntry? { entry(0) }

    /// From one song's place to the next one's.
    private var swipePitch: CGFloat { wordsWidth + DulcetSpacing.sm }
    private var wordsWidth: CGFloat { swipeWidth - Self.coverSize - DulcetSpacing.sm }

    /// The names a swipe leads to, each where it comes in from.
    @ViewBuilder
    private func swipeNeighbours(inline: Bool) -> some View {
        if swipeShows, let player = store.snapshot.nowPlaying, !store.snapshot.playbackFailed {
            ZStack {
                if player.canGoPrevious, let previous = entry(-1) {
                    neighbour(previous.track, inline: inline).offset(x: -swipePitch)
                }
                if player.canGoNext, let next = entry(1) {
                    neighbour(next.track, inline: inline).offset(x: swipePitch)
                }
            }
            .accessibilityHidden(true)
        }
    }

    private func neighbour(_ track: DulcetTrack, inline: Bool) -> some View {
        VStack(alignment: .leading, spacing: 1) {
            Text(track.title).font(.subheadline.weight(.semibold))
            if !inline, !track.artistNames.isEmpty {
                Text(DulcetStrings.artistNames(track.artistNames))
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnRegularMaterial)
            }
        }
        .lineLimit(1)
        .frame(width: wordsWidth, alignment: .leading)
    }

    /// The names slide out of sight at the cover and before the buttons.
    private var swipeMask: some View {
        HStack(spacing: 0) {
            LinearGradient(colors: [.clear, .black], startPoint: .leading, endPoint: .trailing)
                .frame(width: DulcetSpacing.sm)
            Color.black
            LinearGradient(colors: [.black, .clear], startPoint: .leading, endPoint: .trailing)
                .frame(width: DulcetSpacing.sm)
        }
        .padding(-DulcetSpacing.sm)
    }

    private var swipeGesture: some Gesture {
        DragGesture(minimumDistance: 10)
            .updating($swipeInProgress) { _, down, _ in down = true }
            .onChanged { value in
                if swipeAxis == nil { swipeAxis = DulcetMiniPlayerSwipe.axis(of: value.translation) }
                guard swipeAxis == .horizontal, let player = store.snapshot.nowPlaying,
                      !store.snapshot.playbackFailed else { return }
                let travel = reduceMotion ? 0 : DulcetMiniPlayerSwipe.follow(
                    value.translation.width,
                    canGoNext: player.canGoNext,
                    canGoPrevious: player.canGoPrevious
                )
                if !swipeShows { swipeShows = true }
                withAnimation(Date.now < swipeSettles ? .interactiveSpring(response: 0.15) : nil) { swipeTravel = travel }
            }
            .onEnded { value in
                let axis = swipeAxis
                swipeAxis = nil
                guard axis == .horizontal else { return }
                let player = store.snapshot.nowPlaying
                let action = store.snapshot.playbackFailed ? nil : DulcetMiniPlayerSwipe.action(
                    translation: value.translation,
                    predictedEndTranslation: value.predictedEndTranslation,
                    canGoNext: player?.canGoNext == true,
                    canGoPrevious: player?.canGoPrevious == true
                )
                DulcetUIProofMarkers.record("mini-player-swipe:\(action.map { "\($0)" } ?? "none")")
                guard let action else {
                    settleSwipe()
                    return
                }
                commitSwipe(action)
            }
    }

    /// The skip goes out at release; what still slides is only the picture of it.
    private func commitSwipe(_ action: DulcetMiniPlayerSwipe) {
        let before = currentEntry?.id
        withTransaction(Transaction(animation: nil)) { store.sendPlaybackControl(action == .next ? .next : .previous) }
        DulcetHaptic.swipeSkip.play()
        if currentEntry?.id != before {
            slideIn(action)
        } else {
            // Previous can also start the same song over: then the song slides back.
            swipeArrives = action
            settleSwipe()
        }
    }

    /// The song that was beside the playing one is the playing one now. It keeps its place on
    /// the screen and slides on from there.
    private func slideIn(_ action: DulcetMiniPlayerSwipe) {
        swipeArrives = nil
        guard !reduceMotion else { swipeTravel = 0; return }
        var still = Transaction(animation: nil)
        still.disablesAnimations = true
        withTransaction(still) { swipeTravel += action == .next ? swipePitch : -swipePitch }
        swipeSettles = .now + 0.4
        // After the frame that brings the new song: its work would swallow the start of the slide
        // (0.16 s on an iPhone 11 Pro Max, OBSERVED 2026-12-24).
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.02) { if !swipeInProgress { settleSwipe() } }
    }

    private func settleSwipe() {
        swipeSettles = .now + 0.4
        withAnimation(.spring(response: 0.32, dampingFraction: 0.86)) { swipeTravel = 0 } completion: {
            guard !swipeInProgress, swipeTravel == 0 else { return }
            swipeArrives = nil
            swipeShows = false
        }
    }
#endif

    /// The line under a failed track's name. It says what the player says (§3.1): a track that
    /// played and then stopped stopped partway, and is not said to have failed to play.
    static func failureLine(for failure: DulcetFailedPlayback) -> String {
        if let message = failure.serviceMessage { return message }
        if failure.retryLimitReached { return DulcetStrings.playbackRetryStoppedShort }
        return failure.stoppedPartway ? DulcetStrings.playbackStoppedPartwayShort : DulcetStrings.playbackFailedShort
    }

    /// What VoiceOver hears first for a failed track, drawn from the same distinction.
    static func failureAnnouncement(for failure: DulcetFailedPlayback) -> String {
        if let message = failure.serviceMessage { return message }
        guard let track = failure.track else { return failureLine(for: failure) }
        return failure.stoppedPartway
            ? DulcetStrings.playbackStoppedPartway(title: track.title)
            : DulcetStrings.playbackFailed(title: track.title)
    }
}

/// What a horizontal swipe on the mini player does: left for the next track, right for the
/// previous one, as on the system player's. Pure, so the thresholds are tested apart from touch.
enum DulcetMiniPlayerSwipe: Equatable {
    case next
    case previous

    enum Axis { case horizontal, vertical }

    /// Past this the release skips, however slowly the finger moved.
    static let commitDistance: CGFloat = 56 // design-token: allow gesture threshold, not layout
    /// A flick whose projected end passes this skips from a shorter travel.
    static let flickDistance: CGFloat = 120 // design-token: allow gesture threshold, not layout
    /// The least travel a flick needs, so a tap's jitter never skips.
    static let flickMinimumDistance: CGFloat = 16 // design-token: allow gesture threshold, not layout

    /// The direction a drag was read as when it began: mostly sideways is a swipe, anything else
    /// belongs to the player's vertical opening pan.
    static func axis(of translation: CGSize) -> Axis {
        abs(translation.width) > abs(translation.height) ? .horizontal : .vertical
    }

    static func action(
        translation: CGSize,
        predictedEndTranslation: CGSize,
        canGoNext: Bool,
        canGoPrevious: Bool
    ) -> Self? {
        let across = translation.width
        guard abs(across) > abs(translation.height) else { return nil }
        let projected = predictedEndTranslation.width
        let travelled = abs(across) >= commitDistance
        let flicked = abs(across) >= flickMinimumDistance && abs(projected) >= flickDistance
            && (projected < 0) == (across < 0)
        guard travelled || flicked else { return nil }
        if across < 0 { return canGoNext ? .next : nil }
        return canGoPrevious ? .previous : nil
    }

    /// How far the track follows the finger: one for one where a skip can go, and a short
    /// rubber band where it cannot, so a swipe that will do nothing says so before release.
    static func follow(_ across: CGFloat, canGoNext: Bool, canGoPrevious: Bool) -> CGFloat {
        let allowed = across < 0 ? canGoNext : canGoPrevious
        guard !allowed else { return across }
        return across / (1 + abs(across) / 40)
    }
}

#if os(iOS)
@available(iOS 26.0, *)
private struct DulcetMiniPlayerAccessoryLayout<Content: View>: View {
    @Environment(\.tabViewBottomAccessoryPlacement) private var placement
    @ViewBuilder let content: (Bool) -> Content

    var body: some View { content(placement == .inline) }
}
#endif

/// What the now-playing bar says, the same on every platform that has one.
///
/// The failed track's own name leads, as a playing track's does -- a bar this narrow truncated
/// "Couldn't play" plus the name to the first letters of the name -- and the line under it says it
/// failed. VoiceOver hears the failure first.
@MainActor
struct DulcetNowPlayingBarWords {
    let title: String
    let subtitle: String?
    private let failure: DulcetFailedPlayback?
    private let failed: Bool

    private let reason: String?

    /// `waitsFor`: why a song goes on waiting for its sound, or failed, once that is known.
    init(snapshot: DulcetSnapshot, waitsFor: String? = nil) {
        reason = waitsFor
        failed = snapshot.playbackFailed
        failure = failed ? snapshot.playbackFailure : nil
        if failed {
            title = failure?.track?.title ?? DulcetStrings.playbackFailedShort
            subtitle = waitsFor ?? (failure?.track == nil ? nil : failure.map(DulcetNowPlayingBar.failureLine(for:)))
        } else {
            title = snapshot.nowPlaying?.current.title ?? DulcetStrings.playbackLoading
            // The artist stays: a late stream is said by the spinner on the cover, and to
            // VoiceOver, not by replacing who is playing. Only a line that brings nothing is.
            subtitle = waitsFor ?? Self.artists(of: snapshot.nowPlaying?.current)
        }
    }

    func spoken(isBuffering: Bool) -> String {
        if failed {
            return DulcetStrings.miniPlayerAccessibility(
                title: failure.map(DulcetNowPlayingBar.failureAnnouncement(for:)) ?? DulcetStrings.playbackFailedShort,
                artists: [reason, Self.artists(of: failure?.track)].compactMap { $0 }.joined(separator: ", ")
            )
        }
        let artists = [subtitle, isBuffering ? DulcetStrings.buffering : nil].compactMap { $0 }.joined(separator: ", ")
        return DulcetStrings.miniPlayerAccessibility(title: title, artists: artists)
    }

    private static func artists(of track: DulcetTrack?) -> String? {
        guard let track else { return nil }
        let artists = DulcetStrings.artistNames(track.artistNames)
        return artists.isEmpty ? nil : artists
    }
}

/// Places the now-playing bar along the content's bottom edge: a floating card on iPhone and
/// iPad, a floating glass capsule over the detail column on the Mac.
///
/// It also draws the playback notices handed down by ``View/dulcetPlaybackFeedback(store:isActive:drawsNotices:)``
/// along the bottom of the page, above the bar -- and so above the tab bar, whose safe area the
/// page already respects. The notices are laid out in the page's own frame, before the bar's
/// inset, so they sit clear of the navigation bar at the top and of the bar and tab bar below;
/// ``DulcetPlaybackNoticeRegion`` offers them a share of that frame's height, and a notice that
/// would not fit it shows its shorter sentence rather than grow over the navigation bar.
/// `drawsNotices` false leaves them to another page: only the page showing draws them, so each
/// notice exists once.
struct DulcetNowPlayingBarPlacement: ViewModifier {
    enum Placement {
        case floating
        case detailColumn
    }

    @Bindable var store: DulcetPresentationStore
    var placement: Placement = .floating
    var isSuppressed = false
    var drawsNotices = true
    let onOpen: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dulcetPlaybackNotices) private var notices
#if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
#endif

    func body(content: Content) -> some View {
        insettingBar(content
            .overlay(alignment: .bottom) {
                if drawsNotices { DulcetPageBottomNotices(store: store, notices: notices) }
            }
#if os(macOS)
            .dulcetLibraryNotices(store: store)
#endif
            )
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : .snappy, value: store.showsNowPlayingBar)
    }

    /// The bottom-inset contract every page shares: the bar takes its height out of the page's
    /// safe area, so a list scrolled to its end rests its last row above the bar, never under
    /// it. Where the system has scroll edge effects (iOS and macOS 26), the bar is a safe-area
    /// BAR, so the edge effect extends under it as under a toolbar: content scrolling behind
    /// the bar and the gap beneath it is softened instead of reading crisply through the
    /// material.
    @ViewBuilder
    private func insettingBar(_ content: some View) -> some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            content
#if os(macOS)
                // The default hard edge drew a divider across the column above the capsule, a
                // bar around the bar (OBSERVED in macOS captures).
                .scrollEdgeEffectStyle(.soft, for: .bottom)
#endif
                .safeAreaBar(edge: .bottom, spacing: 0) { presentedBar }
        } else {
            content.safeAreaInset(edge: .bottom, spacing: 0) { presentedBar }
        }
    }

    @ViewBuilder
    private var presentedBar: some View {
        if !isSuppressed, showsBar {
            // With Reduce Motion the bar fades in place rather than sliding up the screen.
            bar.transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
        }
    }

    /// The Mac's bar stays with nothing playing, as Music's does: it is where Play, the volume and the
    /// queue are found.
    private var showsBar: Bool {
        store.showsNowPlayingBar || (placement == .detailColumn && store.readerOwnsLibrary)
    }

    /// A phone's card spans the screen inside a small margin. In a regular-width column (an
    /// iPad) a full-width strip read as a thin bar flush to the bottom: there the card keeps to
    /// the column's content margin, stands clear of the bottom edge, and stops at a width a
    /// glance can take in, centred.
    private var regularWidth: Bool {
#if os(iOS)
        horizontalSizeClass == .regular
#else
        false
#endif
    }

    static let regularWidthBarInset: CGFloat = 20
    static let regularWidthBarMaxWidth: CGFloat = 640

    @ViewBuilder
    private var bar: some View {
        switch placement {
        case .floating:
            DulcetNowPlayingBar(store: store, onOpen: onOpen)
                .background(
                    .regularMaterial,
                    in: RoundedRectangle(cornerRadius: 16, style: .continuous)
                )
                .overlay {
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .stroke(Color.dulcetSeparator.opacity(0.45), lineWidth: 0.5)
                }
                // Dropping a track or album on the bar adds it to the end of the queue.
                .dulcetQueueDropTarget(store: store, cornerRadius: 16)
                .shadow(color: .black.opacity(0.14), radius: 12, y: 4)
                .frame(maxWidth: regularWidth ? Self.regularWidthBarMaxWidth : .infinity)
                .padding(.horizontal, regularWidth ? Self.regularWidthBarInset : DulcetSpacing.sm)
                .padding(.bottom, regularWidth ? DulcetSpacing.sm : DulcetSpacing.xs)
                .frame(maxWidth: .infinity)
        case .detailColumn:
#if os(macOS)
            // The bar itself stands over the window (`DulcetMacStandingPlayerBar`); a page only keeps its room.
            Color.clear.frame(height: DulcetMacStandingPlayerBar.height)
#else
            EmptyView()
#endif
        }
    }
}

#if os(macOS)
/// The Mac's player bar over the window, at the foot of the column the pages are in. One for all pages: as a part of each
/// it was made anew with every page opened, AirPlay button and all, and the click waited for it.
///
/// It is outside the split view because a page opened in a stack takes the whole column's place, with what lies over
/// the stack. The column says where it is, not the page: one that comes with another section said it was a column's
/// width further right, and stayed with that (both OBSERVED on macOS 27).
struct DulcetMacStandingPlayerBar: ViewModifier {
    static let height = DulcetMetrics.macPlayerBarArtworkSize + 2 * DulcetSpacing.xs + DulcetSpacing.sm

    let store: DulcetPresentationStore
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var isShown: Bool {
        store.selectedDestination != .nowPlaying && (store.showsNowPlayingBar || store.readerOwnsLibrary)
            && store.pageColumn.width > 0
    }

    func body(content: Content) -> some View {
        content.overlay(alignment: .topLeading) {
            GeometryReader { window in
                let origin = window.frame(in: .global).origin
                let column = store.pageColumn
                ZStack {
                    if isShown {
                        DulcetMacClicksBesideBar(barWidth: min(column.width, DulcetMetrics.macPlayerBarMaxWidth))
                        DulcetMacPlayerBar(store: store) { store.selectDestination(.nowPlaying) }
                            .modifier(DulcetGlassCapsule())
                            .frame(maxWidth: DulcetMetrics.macPlayerBarMaxWidth)
                            .padding(.horizontal, DulcetSpacing.md)
                            .padding(.bottom, DulcetSpacing.sm)
                            .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
                    }
                }
                .frame(width: column.width, height: Self.height)
                .offset(x: column.minX - origin.x, y: column.maxY - Self.height - origin.y)
                .animation(reduceMotion ? .easeInOut(duration: 0.2) : .snappy, value: isShown)
            }
        }
    }
}

/// Gives the clicks beside the bar to the page's rows, which show there. A Mac scroll view gives none to what stands in
/// the room it keeps for the bar.
///
/// What looks for the row lies over the window's content, not in it. Inside, the search would run within SwiftUI's own:
/// that drops a view which isn't its own, takes the click from the bar's buttons and, while the bar moves, never ends
/// (all three OBSERVED on macOS 27).
private struct DulcetMacClicksBesideBar: NSViewRepresentable {
    let barWidth: CGFloat

    func makeNSView(context: Context) -> Strip { Strip() }
    func updateNSView(_ strip: Strip, context: Context) { strip.search.barWidth = barWidth }
    static func dismantleNSView(_ strip: Strip, coordinator: ()) { strip.search.removeFromSuperview() }

    /// Only says where the strip is.
    final class Strip: NSView {
        let search = Search()

        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            search.removeFromSuperview()
            guard let content = window?.contentView, let frame = content.superview else { return }
            search.strip = self
            search.frame = content.frame
            search.autoresizingMask = [.width, .height]
            frame.addSubview(search, positioned: .above, relativeTo: content)
        }
    }

    final class Search: NSView {
        weak var strip: NSView?
        var barWidth: CGFloat = 0
        private weak var columns: NSSplitView?

        override func hitTest(_ point: NSPoint) -> NSView? {
            guard let superview, let strip, let columns = shownColumns() else { return nil }
            let click = superview.convert(point, to: nil)
            let place = strip.convert(strip.bounds, to: nil)
            guard place.contains(click), abs(click.x - place.midX) > barWidth / 2 else { return nil }
            // What stands just above the strip belongs to the page that shows; closed pages are kept in the window too.
            let over = NSPoint(x: click.x, y: place.maxY + 1)
            let above = columns.hitTest(columns.superview?.convert(over, from: nil) ?? over)
            var list = above as? NSScrollView ?? above?.enclosingScrollView
            while let found = list, !found.convert(found.bounds, to: nil).contains(click) { list = found.enclosingScrollView }
            guard let rows = list?.documentView, let clip = rows.superview else { return nil }
            return rows.hitTest(clip.convert(click, from: nil))
        }

        private func shownColumns() -> NSSplitView? {
            if let columns, columns.window === window { return columns }
            var views = window?.contentView.map { [$0] } ?? []
            while !views.isEmpty {
                let view = views.removeFirst()
                if let found = view as? NSSplitView {
                    columns = found
                    return found
                }
                views += view.subviews
            }
            return nil
        }
    }
}
#endif

/// System glass where the system has it. Earlier systems take the regular material in one shape.
private struct DulcetGlassCapsule: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 26.0, macOS 26.0, tvOS 26.0, *) {
            content.glassEffect(.regular, in: Capsule())
        } else {
            content.background(.regularMaterial, in: Capsule())
        }
    }
}

extension DulcetPresentationStore {
    /// "Couldn't play …", for as long as the player stands still because of it.
    public var playbackFailureWords: String? {
        snapshot.playbackFailed ? DulcetNowPlayingBar.failureAnnouncement(for: snapshot.playbackFailure ?? .undescribed) : nil
    }
}
#endif
