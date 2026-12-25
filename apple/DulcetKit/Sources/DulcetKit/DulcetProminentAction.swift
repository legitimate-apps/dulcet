#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// The label of a Play button on tvOS and where a plain `Label` is drawn: Pause while the button's own
/// music plays.
struct DulcetPlayLabel: View {
    var isPlaying = false

    var body: some View {
        Label(isPlaying ? DulcetStrings.pause : DulcetStrings.play, systemImage: isPlaying ? "pause.fill" : "play.fill")
    }
}

/// The one prominent (accent-filled) action. Every filled button in the app is this component:
/// `tools/verify_contrast_foreground_policy.py` rejects the system's prominent styles anywhere else, so
/// the label colour, size and keyboard default are decided once.
///
/// Label colour: on the accent fill the label takes the registered `labelOnAccentFill` pair -- the
/// window colour, light on the dark accent of light mode and dark on the light accent of dark
/// mode, where the platform's white label measured about 2.6:1. On the Mac that pair applies only
/// while the window is key and the action enabled: an inactive window or a disabled action draws
/// a grey bezel, and the system's own label is the readable one there (a forced pair measured
/// about 1.3:1 on the inactive bezel). tvOS keeps the platform label, whose focus engine owns it.
///
/// Size: `.regular` in forms and headers; `.large` for the one action of an empty, error or
/// first-run state (`DulcetStateMessage` passes it), about 50 pt tall on iPhone and iPad.
///
/// Put no foreground style on a container that holds this button; scope it to the `Text`s.
struct DulcetProminentAction: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let title: String
    var systemImage: String? = nil
    var isEnabled = true
    var isDefaultAction = false
    /// The label fills the width it is offered, so the bezel fills an equal-width action row's
    /// share; a frame outside the button does not stretch it.
    var fillsWidth = false
    var controlSize: ControlSize = .regular
    var accessibilityIdentifier: String? = nil
    let action: () -> Void

    init(
        _ title: String,
        systemImage: String? = nil,
        isEnabled: Bool = true,
        isDefaultAction: Bool = false,
        fillsWidth: Bool = false,
        controlSize: ControlSize = .regular,
        accessibilityIdentifier: String? = nil,
        action: @escaping () -> Void
    ) {
        self.title = title
        self.systemImage = systemImage
        self.isEnabled = isEnabled
        self.isDefaultAction = isDefaultAction
        self.fillsWidth = fillsWidth
        self.controlSize = controlSize
        self.accessibilityIdentifier = accessibilityIdentifier
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            if let systemImage {
                Label(title, systemImage: systemImage)
                    .frame(maxWidth: fillsWidth ? .infinity : nil)
            } else {
                Text(title)
                    .frame(maxWidth: fillsWidth ? .infinity : nil)
            }
        }
        .buttonStyle(.dulcetProminent)
        .controlSize(controlSize)
        // One line at ordinary sizes; at accessibility sizes the title wraps rather than
        // truncating ("Connect a...").
        .lineLimit(dynamicTypeSize.isAccessibilitySize ? 3 : 1)
        .multilineTextAlignment(.center)
        .disabled(!isEnabled)
        .dulcetDefaultActionShortcut(isDefaultAction)
        .dulcetOptionalAccessibilityIdentifier(accessibilityIdentifier)
    }
}

/// The prominent style itself, for a button `DulcetProminentAction` cannot express: one with a
/// role, a focus binding, a custom label layout, or a `Link`. Use it as
/// `.buttonStyle(.dulcetProminent)` and set `.controlSize(_:)` beside it; never
/// `.buttonStyle(.borderedProminent)` directly. It is `.borderedProminent` with the label colour
/// rule described on `DulcetProminentAction`, and Apple TV's one action control there.
struct DulcetProminentButtonStyle: PrimitiveButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        DulcetProminentButtonBody(configuration: configuration)
    }
}

extension PrimitiveButtonStyle where Self == DulcetProminentButtonStyle {
    static var dulcetProminent: DulcetProminentButtonStyle { DulcetProminentButtonStyle() }
}

#if os(iOS) || os(macOS)
/// The prominent style in glass on the 26 systems, and filled before them, for a button that stands on
/// its own such as a round Play: set its `.buttonBorderShape(_:)` beside it. Left to the system, the
/// symbol took the text colour around the button and drew black on blue.
struct DulcetProminentGlassButtonStyle: PrimitiveButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        DulcetProminentButtonBody(configuration: configuration, isGlass: true)
    }
}

extension PrimitiveButtonStyle where Self == DulcetProminentGlassButtonStyle {
    static var dulcetProminentGlass: DulcetProminentGlassButtonStyle { DulcetProminentGlassButtonStyle() }
}
#endif

private struct DulcetProminentButtonBody: View {
    let configuration: PrimitiveButtonStyleConfiguration
    var isGlass = false
    @Environment(\.isEnabled) private var isEnabled
#if os(macOS)
    @Environment(\.controlActiveState) private var controlActiveState
#endif

    @ViewBuilder var body: some View {
        let button = Button(role: configuration.role, action: configuration.trigger) {
            configuration.label.dulcetProminentLabelStyle(labelPair)
        }
#if os(iOS) || os(macOS)
        if #available(iOS 26.0, macOS 26.0, *), isGlass {
            button.buttonStyle(.glassProminent)
        } else {
            button.buttonStyle(.borderedProminent)
        }
#else
        // On Apple TV the remote says which button is meant. The system's fill took the player's white tint, and the
        // white words with it.
        button.buttonStyle(DulcetTVActionButtonStyle())
#endif
    }

    /// Nil leaves the label to the system.
    private var labelPair: DulcetRegisteredContrastPair? {
#if os(macOS)
        guard isEnabled, controlActiveState == .key else { return nil }
        return .labelOnAccentFill
#elseif os(tvOS)
        return nil
#else
        return isEnabled ? .labelOnAccentFill : nil
#endif
    }
}

/// Play and Pause share a button so the active collection can pause its own music.
struct DulcetHeaderPlayAction: View {
    /// "Play" on a collection page; the Mac Library header says "Play All".
    var title = DulcetStrings.play
    var isEnabled = true
    var isDefaultAction = false
    var fillsWidth = false
    var isCollectionAction = false
    /// Its own music is playing: the button reads Pause, and pressing it pauses.
    var isPlaying = false
    let action: () -> Void

    private var shownTitle: String { isPlaying ? DulcetStrings.pause : title }
    private var shownSymbol: String { isPlaying ? "pause.fill" : "play.fill" }

    private var collectionControlSize: ControlSize {
#if os(iOS) || os(macOS)
        .large
#else
        .regular
#endif
    }

    var body: some View {
#if os(iOS) || os(macOS)
        if isCollectionAction {
            DulcetProminentAction(
                shownTitle,
                systemImage: shownSymbol,
                isEnabled: isEnabled,
                isDefaultAction: isDefaultAction,
                fillsWidth: fillsWidth,
                controlSize: collectionControlSize,
                action: action
            )
#if os(iOS)
            .labelStyle(DulcetCollectionPlayLabelStyle())
#else
            .labelStyle(DulcetMacCollectionActionLabelStyle())
#endif
        } else {
            Button(action: action) {
                Label(shownTitle, systemImage: shownSymbol)
                    .lineLimit(1)
                    .frame(maxWidth: fillsWidth ? .infinity : nil)
            }
            .buttonStyle(.bordered)
            .disabled(!isEnabled)
            .dulcetDefaultActionShortcut(isDefaultAction)
        }
#else
        DulcetProminentAction(
            shownTitle,
            systemImage: shownSymbol,
            isEnabled: isEnabled,
            isDefaultAction: isDefaultAction,
            fillsWidth: fillsWidth,
            action: action
        )
#endif
    }
}

#if os(iOS)
/// Play and Pause with the mark beside the word, as Music sets them. A detail header is a `List`
/// cell, where the system's label style puts the mark in the wide icon column list rows share.
/// The label is as wide as the wider of the two, so pressing the button does not resize it.
private struct DulcetCollectionPlayLabelStyle: LabelStyle {
    @ScaledMetric(relativeTo: .body) private var gap = DulcetMetrics.playLabelGap

    func makeBody(configuration: Configuration) -> some View {
        ZStack {
            Group {
                pair(Image(systemName: "play.fill"), Text(DulcetStrings.play))
                pair(Image(systemName: "pause.fill"), Text(DulcetStrings.pause))
            }
            .hidden()
            .accessibilityHidden(true)
            pair(configuration.icon, configuration.title)
                // Pause stands where Play did at once: fading, the old mark lay under the new word.
                .contentTransition(.identity)
                .transaction { $0.animation = nil }
        }
    }

    private func pair(_ icon: some View, _ title: some View) -> some View {
        HStack(spacing: gap) {
            icon.accessibilityHidden(true)
            title
        }
    }
}
#endif

#if os(macOS)
/// Play and Shuffle side by side, as wide as each other, and as wide with Pause as with Play.
struct DulcetMacCollectionActionLabelStyle: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: DulcetSpacing.xxs) {
            configuration.icon.accessibilityHidden(true)
            configuration.title
        }
        .frame(minWidth: DulcetMetrics.macDetailActionMinWidth)
    }
}
#endif

/// Shuffle has its own label on Mac and TV. The recognizable symbol gets a touch target and
/// a spoken label on iPhone and iPad, and grows with the text as Play beside it does.
struct DulcetHeaderShuffleAction: View {
    let isEnabled: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
#if os(iOS)
            // A line of text, as in Play: the symbol alone is lower, and so was its circle.
            ZStack {
                Text(verbatim: " ")
                Image(systemName: "shuffle")
            }
            .font(.body.weight(.semibold))
#else
            Label(DulcetStrings.shuffle, systemImage: "shuffle")
                .lineLimit(1)
#endif
        }
        .buttonStyle(.bordered)
#if os(iOS)
        .controlSize(.large)
        .buttonBorderShape(.circle)
#elseif os(macOS)
        .controlSize(.large)
        .labelStyle(DulcetMacCollectionActionLabelStyle())
#endif
        .accessibilityLabel(DulcetStrings.shuffle)
        .disabled(!isEnabled)
    }
}

private extension View {
    @ViewBuilder
    func dulcetProminentLabelStyle(_ pair: DulcetRegisteredContrastPair?) -> some View {
        if let pair {
            dulcetForeground(pair)
        } else {
            self
        }
    }
}

extension View {
    @ViewBuilder
    func dulcetOptionalAccessibilityIdentifier(_ identifier: String?) -> some View {
        if let identifier {
            accessibilityIdentifier(identifier)
        } else {
            self
        }
    }
}
#endif
