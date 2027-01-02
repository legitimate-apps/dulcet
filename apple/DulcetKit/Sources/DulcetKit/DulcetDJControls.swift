import SwiftUI

/// DJ mode in Up Next: a button beside AutoPlay's, one dial under the header while it is on, and a small sign between
/// two covers that run into each other. Nothing of it is there where nobody mixes for the server.
struct DulcetDJButton: View {
    let dj: DulcetDJ
    let set: (DulcetDJ) -> Void

    var body: some View {
        Button {
            DulcetHaptic.dial.play()
            set(DulcetDJ(isOn: !dj.isOn, amount: dj.amount))
        } label: {
            Text(verbatim: "DJ")
                .font(.footnote.weight(.heavy))
                .dulcetQueueSwitch(isOn: dj.isOn)
        }
#if os(tvOS)
        .buttonStyle(DulcetTVActionButtonStyle(shape: .circle, hasRestingPlate: dj.isOn))
#else
        .dulcetMediaButtonStyle()
#endif
        .accessibilityLabel(DulcetDJStrings.name)
        .accessibilityAddTraits(dj.isOn ? .isSelected : [])
        .accessibilityIdentifier("dulcet.upNext.dj")
    }
}

#if !os(tvOS)
/// How much DJ. The words in the header follow the finger; the queue follows once it is let go.
struct DulcetDJDial: View {
    let dj: DulcetDJ
    /// Where the dial is now, for the words above it.
    @Binding var shown: Int?
    let set: (DulcetDJ) -> Void

    var body: some View {
        Slider(value: Binding<Double>(
            get: { Double(shown ?? dj.amount) },
            set: { (value: Double) in
                let amount = Int(value.rounded())
                if DulcetDJStrings.step(amount) != DulcetDJStrings.step(shown ?? dj.amount) { DulcetHaptic.dial.play() }
                shown = amount
            }
        ), in: 0...100) {
            Text(DulcetDJStrings.amount)
        } minimumValueLabel: {
            Text(DulcetDJStrings.least).font(.caption2)
        } maximumValueLabel: {
            Text(DulcetDJStrings.most).font(.caption2)
        } onEditingChanged: { editing in
            guard !editing, let amount = shown else { return }
            set(DulcetDJ(isOn: true, amount: amount))
            shown = nil
        }
        .labelsHidden()
        .controlSize(.mini)
        .accessibilityValue(DulcetDJStrings.says(shown ?? dj.amount))
        .accessibilityIdentifier("dulcet.upNext.dj.dial")
    }
}
#endif

/// Two discs in the gap above a cover: the longer two songs are heard together, the more they are one.
struct DulcetDJJoint: View {
    let together: TimeInterval
    private let disc = DulcetMetrics.queueJointSize

    var body: some View {
        HStack(spacing: -disc * min(0.75, max(0, together / 24))) { // design-token: allow the overlap says how long
            Circle().frame(width: disc, height: disc)
            Circle().frame(width: disc, height: disc)
        }
        .foregroundStyle(.primary) // dulcet-contrast-waiver: decorative-artwork-overlay
        .opacity(0.6)
        .animation(.snappy, value: together)
        .accessibilityHidden(true)
    }

    /// From the cover's upper edge to the line between two songs. A Mac's row cuts off what stands out of it, so there the
    /// discs lie in the row's own half of the gap.
    static func above(rowInset: CGFloat) -> CGFloat {
#if os(macOS)
        -(rowInset + DulcetMetrics.queueJointSize) / 2
#else
        -rowInset - DulcetMetrics.queueJointSize / 2
#endif
    }
}

extension View {
    /// The round switches in Up Next's header.
    func dulcetQueueSwitch(isOn: Bool) -> some View {
        frame(minWidth: DulcetMetrics.queueSwitchSize, minHeight: DulcetMetrics.queueSwitchSize)
#if !os(tvOS)
            .background(isOn ? Color.primary.opacity(0.12) : .clear, in: Circle())
            .animation(.snappy, value: isOn)
#endif
    }
}

enum DulcetDJStrings {
    static let name = text("dj.name", "DJ Mode")
    static let amount = text("dj.amount", "How Much DJ")
    static let least = text("dj.least", "Just Songs")
    static let most = text("dj.most", "Full DJ")

    static func step(_ amount: Int) -> Int { min(4, max(0, (amount + 12) / 25)) }

    /// What the dial does to the songs, where it stands.
    static func says(_ amount: Int) -> String {
        switch step(amount) {
        case 0: text("dj.says.0", "Whole songs, one after another")
        case 1: text("dj.says.1", "Whole songs, mixed")
        case 2: text("dj.says.2", "Most of each song, mixed")
        case 3: text("dj.says.3", "Best parts, mixed")
        default: text("dj.says.4", "Best parts, showy mixes")
        }
    }

    private static func text(_ key: StaticString, _ fallback: String.LocalizationValue) -> String {
        String(localized: key, defaultValue: fallback, bundle: .module)
    }
}
