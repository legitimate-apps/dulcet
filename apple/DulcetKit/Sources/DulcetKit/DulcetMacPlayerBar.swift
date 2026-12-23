#if os(macOS)
import SwiftUI

/// The Mac window's player bar, laid out as Music's: how the queue runs and the transport, the song
/// with its progress, then lyrics, the queue, AirPlay and the volume. It stays with nothing playing.
///
/// Pressing the song opens the player. Under the pointer the song's line gives way to the times and
/// a scrubber, as in Music.
struct DulcetMacPlayerBar: View {
    let store: DulcetPresentationStore
    let onOpen: () -> Void

    @State private var bufferingCueShown = false

    /// What a narrow window leaves out, first to last.
    private enum Fit: Int, CaseIterable { case all, withoutModes, withoutCover, withoutMenu }

    var body: some View {
        ViewThatFits(in: .horizontal) {
            ForEach(Fit.allCases, id: \.self) { row($0) }
        }
        .padding(.horizontal, DulcetSpacing.md)
        .padding(.vertical, DulcetSpacing.xs)
        .dulcetForeground(.primaryTextOnRegularMaterial)
        // A bar that grew with the accessibility text sizes would push its own controls off the edge.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .dulcetBufferingCue(for: store.snapshot.nowPlaying, shown: $bufferingCueShown)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(DulcetNowPlayingBar.identifier)
    }

    private func row(_ fit: Fit) -> some View {
        HStack(spacing: DulcetSpacing.md) {
            DulcetMacPlayerTransport(store: store, showsModes: fit == .all)
            song(fit)
            DulcetMacPlayerExtras(store: store, openPanel: store.sidePanel, onPanel: store.toggleSidePanel)
        }
    }

    // MARK: The song

    @ViewBuilder
    private func song(_ fit: Fit) -> some View {
        Group {
            if store.showsNowPlayingBar {
                DulcetMacPlayerBarSong(store: store, showsCover: fit.rawValue < Fit.withoutCover.rawValue,
                                       showsMenu: fit != .withoutMenu, isBuffering: bufferingCueShown, onOpen: onOpen)
            } else {
                Image(systemName: "music.note")
                    .font(.title2)
                    .dulcetForeground(.secondaryTextOnRegularMaterial)
                    .frame(idealWidth: DulcetMetrics.macPlayerBarWordsWidth, maxWidth: .infinity)
                    .accessibilityHidden(true)
            }
        }
        .frame(height: DulcetMetrics.macPlayerBarArtworkSize)
    }
}

/// The song waits for an output that takes no sound (spec §12.9): which one, and the menu of the others.
struct DulcetMacSilentOutput: View {
    let store: DulcetPresentationStore
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// The person opened the menu while the song waited.
    @State private var isChoosing = false

    var body: some View {
        VStack(spacing: 0) {
            if let output = store.snapshot.silentOutput {
                HStack(spacing: DulcetSpacing.sm) {
                    Label(DulcetStrings.outputSilent(output), systemImage: "speaker.slash")
                        .font(.callout.weight(.semibold))
                        .fixedSize(horizontal: false, vertical: true)
                    DulcetPlayerRoutePicker(color: .labelColor) { isChoosing = true }
                        .frame(width: DulcetMetrics.macPlayerBarButtonSize, height: DulcetMetrics.macPlayerBarButtonSize)
                        .help(DulcetQueueStrings.airPlay)
                }
                .padding(.leading, DulcetPlaybackNotice.horizontalPadding)
                .padding(.trailing, DulcetSpacing.xs)
                .background(.regularMaterial, in: RoundedRectangle(cornerRadius: DulcetPlaybackNotice.cornerRadius, style: .continuous))
                .dulcetForeground(.primaryTextOnRegularMaterial)
                .padding(.bottom, DulcetSpacing.xs)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.playback.silent-output")
                .transition(.opacity)
            }
        }
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: store.snapshot.silentOutput)
        .onChange(of: store.snapshot.silentOutput) { previous, current in
            guard previous != nil else { return }
            // From headphones to the speakers the engine leaves it to the person, who has just chosen them.
            if current == nil, isChoosing, store.snapshot.nowPlaying?.isPlaying == false { store.sendPlaybackControl(.play) }
            isChoosing = false
        }
    }
}

/// How the queue runs and the transport, or what can be done about a song that failed.
struct DulcetMacPlayerTransport: View {
    let store: DulcetPresentationStore
    var showsModes = true
    /// The Mini Player puts more air between the buttons than the bar can.
    var spacing: CGFloat = 0
    var identifier = DulcetNowPlayingBar.identifier

    private var player: DulcetNowPlaying? { store.snapshot.playbackFailed ? nil : store.snapshot.nowPlaying }

    var body: some View {
        HStack(spacing: spacing) {
            if store.snapshot.playbackFailed { failureActions } else { transport }
        }
    }

    @ViewBuilder private var transport: some View {
        if showsModes {
            // A station has its own order.
            button("shuffle", DulcetStrings.shuffle, id: "shuffle", font: .callout.weight(.semibold),
                   enabled: player != nil && player?.stationID == nil, isOn: player?.shuffleEnabled ?? false) {
                store.sendPlaybackControl(.setShuffle(player?.shuffleEnabled != true))
            }
        }
        button("backward.fill", DulcetStrings.previous, id: "previous", font: .title3,
               enabled: player?.canGoPrevious == true) { store.sendPlaybackControl(.previous) }
        button(player?.isPlaying == true ? "pause.fill" : "play.fill",
               player?.isPlaying == true ? DulcetStrings.pause : DulcetStrings.play, id: "play-pause", font: .title,
               enabled: player != nil || canPlaySelected) {
            if let player { store.sendPlaybackControl(player.isPlaying ? .pause : .play) } else { store.songSelection.playSelected() }
        }
        button("forward.fill", DulcetStrings.next, id: "next", font: .title3,
               enabled: player?.canGoNext == true) { store.sendPlaybackControl(.next) }
        if showsModes {
            button(player?.repeatMode == .one ? "repeat.1" : "repeat", DulcetStrings.repeatMode, id: "repeat",
                   font: .callout.weight(.semibold), enabled: player != nil, isOn: (player?.repeatMode ?? .off) != .off,
                   value: repeatValue) { store.sendPlaybackControl(.cycleRepeat) }
        }
    }

    /// With nothing loaded, Play starts the selected song, as the menu's does.
    private var canPlaySelected: Bool { store.snapshot.nowPlaying == nil && store.songSelection.canPlaySelected }

    private var repeatValue: String {
        switch player?.repeatMode ?? .off {
        case .off: DulcetStrings.repeatOff
        case .all: DulcetStrings.repeatAll
        case .one: DulcetStrings.repeatOne
        }
    }

    /// Try Again, Skip and Dismiss take the transport's place while the track has failed.
    @ViewBuilder private var failureActions: some View {
        let failure = store.snapshot.playbackFailure ?? .undescribed
        if failure.canRetry {
            button("arrow.clockwise", DulcetStrings.playbackRetry, id: "retry", font: .title3) {
                store.sendPlaybackControl(.retry)
            }
        }
        if failure.canSkip {
            button("forward.end.fill", DulcetStrings.playbackSkip, id: "skip", font: .title3) {
                store.sendPlaybackControl(.next)
            }
        }
        button("xmark", DulcetStrings.playbackFailureDismiss, id: "dismiss", font: .title3) {
            store.dismissPlaybackFailure()
        }
    }

    private func button(_ symbol: String, _ label: String, id: String, font: Font, enabled: Bool = true, isOn: Bool = true,
                        value: String = String(), action: @escaping () -> Void) -> some View {
        DulcetMacPlayerButton(symbol: symbol, label: label, id: "\(identifier).\(id)", font: font, enabled: enabled, isOn: isOn,
                              isMode: ["shuffle", "repeat"].contains(id), value: value, action: action)
    }
}

/// Lyrics, the queue, AirPlay and the volume.
struct DulcetMacPlayerExtras: View {
    let store: DulcetPresentationStore
    let openPanel: DulcetMacSidePanel?
    let onPanel: (DulcetMacSidePanel) -> Void
    var spacing: CGFloat = 0
    var identifier = DulcetNowPlayingBar.identifier
    @State private var showsVolume = false

    var body: some View {
        HStack(spacing: spacing) {
            panelButton(.lyrics)
            panelButton(.queue)
            DulcetPlayerRoutePicker(color: .labelColor)
                .frame(width: DulcetMetrics.macPlayerBarButtonSize, height: DulcetMetrics.macPlayerBarButtonSize)
                .help(DulcetQueueStrings.airPlay)
            volumeButton
        }
    }

    private func panelButton(_ panel: DulcetMacSidePanel) -> some View {
        let isOpen = openPanel == panel
        return DulcetMacPlayerButton(symbol: panel.symbol(isOpen: isOpen), label: isOpen ? panel.hideTitle : panel.showTitle,
                                     id: "\(identifier).\(panel.rawValue)", font: .title3, isOn: isOpen, tintsWhenOn: true) { onPanel(panel) }
    }

    private var volumeButton: some View {
        DulcetMacPlayerButton(symbol: store.playerVolume.symbol, label: DulcetQueueStrings.volume, id: "\(identifier).volume", font: .title3,
                              value: DulcetStrings.volumeValue(store.playerVolume.level)) { showsVolume.toggle() }
            .popover(isPresented: $showsVolume, arrowEdge: .top) {
                DulcetPlayerVolumeControl()
                    .environment(store)
                    .frame(width: DulcetMetrics.macVolumeSliderWidth)
                    .padding(DulcetSpacing.md)
            }
    }
}

/// Off, a mode's button is faint, as in Music; an open panel's button takes the accent.
private struct DulcetMacPlayerButton: View {
    let symbol: String
    let label: String
    let id: String
    let font: Font
    var enabled = true
    var isOn = true
    var isMode = false
    var tintsWhenOn = false
    var value = String()
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(font)
                .contentTransition(.symbolEffect(.replace))
                .dulcetForeground(tintsWhenOn && isOn ? .accentIconOnWindow : .primaryTextOnRegularMaterial)
                .opacity(!enabled || (!isOn && !tintsWhenOn) ? DulcetMetrics.macPlayerBarOffOpacity : 1)
                .frame(width: DulcetMetrics.macPlayerBarButtonSize, height: DulcetMetrics.macPlayerBarButtonSize)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .dulcetHoverEffect()
        .disabled(!enabled)
        .help(label)
        .accessibilityLabel(label)
        .accessibilityValue(value)
        .accessibilityAddTraits(isOn && (tintsWhenOn || isMode) ? .isSelected : [])
        .accessibilityIdentifier(id)
    }
}

/// The bar's middle: the cover, the title over the artist and album, the song's menu, and a hairline
/// of progress along the bottom that becomes a scrubber with its times under the pointer.
private struct DulcetMacPlayerBarSong: View {
    let store: DulcetPresentationStore
    let showsCover: Bool
    let showsMenu: Bool
    let isBuffering: Bool
    let onOpen: () -> Void
    @State private var isHovering = false
    @State private var isScrubbing = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var player: DulcetNowPlaying? { store.snapshot.playbackFailed ? nil : store.snapshot.nowPlaying }

    var body: some View {
        let words = DulcetNowPlayingBarWords(snapshot: store.snapshot)
        let showsTimes = player != nil && (isHovering || isScrubbing)
        HStack(spacing: DulcetSpacing.xs) {
            if showsCover {
                Button(action: onOpen) { cover }
                    .buttonStyle(.plain)
                    .accessibilityHidden(true)
            }
            VStack(alignment: .leading, spacing: 0) {
                Button(action: onOpen) {
                    VStack(alignment: .leading, spacing: 0) {
                        Text(words.title)
                            .font(.body.weight(.semibold))
                            .lineLimit(1)
                            .accessibilityIdentifier("\(DulcetNowPlayingBar.identifier).title")
                        Text(line(words))
                            .font(.subheadline)
                            .dulcetForeground(.secondaryTextOnRegularMaterial)
                            .lineLimit(1)
                            .opacity(showsTimes ? 0 : 1)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help(tooltip(words, line: !showsTimes))
                .accessibilityIdentifier("\(DulcetNowPlayingBar.identifier).open")
                .accessibilityLabel(words.spoken(isBuffering: isBuffering))
                .accessibilityHint(DulcetStrings.openNowPlayingHint)
            }
            .frame(maxHeight: .infinity, alignment: .top)
            .frame(minWidth: showsMenu ? DulcetMetrics.macPlayerBarWordsWidth : DulcetMetrics.macPlayerBarWordsMinWidth,
                   idealWidth: DulcetMetrics.macPlayerBarWordsWidth, maxWidth: .infinity)
            .overlay(alignment: .bottom) {
                if let player {
                    DulcetMacPlayerBarProgress(store: store, player: player, showsTimes: showsTimes, isScrubbing: $isScrubbing)
                }
            }
            if showsMenu, let player {
                DulcetNowPlayingMoreMenu(player: player, onNavigate: {}).equatable()
            }
        }
        .onHover { isHovering = $0 }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.15), value: showsTimes)
    }

    private func tooltip(_ words: DulcetNowPlayingBarWords, line showsLine: Bool) -> String {
        showsLine ? [words.title, line(words)].joined(separator: "\n") : words.title
    }

    /// Music names the artist and the album on one line.
    private func line(_ words: DulcetNowPlayingBarWords) -> String {
        [words.subtitle, player?.current.albumTitle].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " — ")
    }

    @ViewBuilder private var cover: some View {
        let size = DulcetMetrics.macPlayerBarArtworkSize
        if let player {
            DulcetPlayerTrackArtwork(artwork: player.current.artwork, size: size)
                .overlay {
                    if isBuffering {
                        ProgressView().controlSize(.small).padding(DulcetSpacing.xxs).background(.regularMaterial, in: Circle())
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
                        Image(systemName: "exclamationmark.triangle").dulcetForeground(.secondaryTextOnControl)
                    }
                }
        }
    }
}

/// It reads the live position itself, so each playback tick redraws only this.
struct DulcetMacPlayerBarProgress: View {
    let store: DulcetPresentationStore
    let player: DulcetNowPlaying
    let showsTimes: Bool
    var identifier = DulcetNowPlayingBar.identifier
    @Binding var isScrubbing: Bool
    @State private var preview: Double?

    private var length: Double? {
        guard let seconds = player.duration?.dulcetSeconds, seconds > 0 else { return nil }
        return seconds
    }
    private var canSeek: Bool { player.seekability == .seekable && length != nil }

    var body: some View {
        let elapsed = preview ?? store.playbackElapsed.dulcetSeconds
        HStack(spacing: DulcetSpacing.xs) {
            if showsTimes { time(Duration.seconds(elapsed).dulcetDuration) }
            GeometryReader { geometry in
                ZStack(alignment: .leading) {
                    Capsule().fill(.primary.opacity(0.16))
                    Capsule().fill(.primary.opacity(0.6))
                        .frame(width: geometry.size.width * min(1, max(0, elapsed / (length ?? .infinity))))
                }
                .frame(height: showsTimes ? DulcetMetrics.macPlayerBarScrubberHeight : DulcetMetrics.macPlayerBarHairlineHeight)
                .frame(maxHeight: .infinity, alignment: showsTimes ? .center : .bottom)
                .contentShape(Rectangle())
                .gesture(scrub(width: geometry.size.width), isEnabled: canSeek && showsTimes)
            }
            if showsTimes { time(remaining(elapsed)) }
        }
        .frame(height: DulcetMetrics.macPlayerBarTimesHeight)
        // Pressing the song's line opens the player until the scrubber takes the line's place.
        .allowsHitTesting(showsTimes)
        .accessibilityRepresentation {
            Slider(value: Binding(get: { min(elapsed, length ?? 0) }, set: seek), in: 0...(length ?? 1))
                .disabled(!canSeek)
                .accessibilityLabel(DulcetStrings.nowPlaying)
                .accessibilityValue(DulcetStrings.playbackProgress(
                    elapsed: Duration.seconds(elapsed).dulcetDuration, duration: player.duration.dulcetDuration))
                .accessibilityIdentifier("\(identifier).progress")
        }
    }

    private func time(_ text: String) -> some View {
        Text(text).font(.caption2.monospacedDigit()).dulcetForeground(.secondaryTextOnRegularMaterial).fixedSize()
    }

    private func remaining(_ elapsed: Double) -> String {
        guard let length else { return DulcetStrings.readerTrackDurationUnknown }
        return DulcetStrings.remaining(Duration.seconds(max(0, length - elapsed)).dulcetDuration)
    }

    private func scrub(width: CGFloat) -> some Gesture {
        DragGesture(minimumDistance: 0)
            .onChanged { value in
                guard let length, width > 0 else { return }
                isScrubbing = true
                preview = length * min(1, max(0, value.location.x / width))
            }
            .onEnded { _ in
                if let preview { seek(preview) }
                preview = nil
                isScrubbing = false
            }
    }

    private func seek(_ seconds: Double) {
        guard canSeek else { return }
        store.sendPlaybackControl(.seek(.milliseconds(Int64((seconds * 1_000).rounded()))))
    }
}
#endif
