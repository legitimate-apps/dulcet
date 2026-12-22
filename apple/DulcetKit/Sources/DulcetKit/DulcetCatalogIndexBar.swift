#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI
#if os(iOS)
import UIKit
#endif

/// Pure letter-index math shared by Songs, Artists and Albums.
public enum DulcetCatalogIndex {
    public static let letters: [String] = [
        "A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M",
        "N", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X", "Y", "Z", "#",
    ]

    /// Maps a vertical position inside the index strip to its letter, clamped to the strip bounds.
    public nonisolated static func letter(atY y: CGFloat, height: CGFloat, letters: [String] = Self.letters) -> String? {
        guard !letters.isEmpty, height > 0 else { return nil }
        let fraction = min(max(y / height, 0), 0.9999)
        let index = min(max(Int(fraction * CGFloat(letters.count)), 0), letters.count - 1)
        return letters[index]
    }

    /// Whether an A-Z scrubber applies to `query` under the current Songs and Artists sorts. For
    /// Songs, `songsSort` is the order the rows are in, which is not always the one chosen.
    public nonisolated static func isAvailable(
        for query: DulcetLibraryQuery,
        songsSort: String = "title",
        artistsSort: String = "title"
    ) -> Bool {
        switch query {
        case .songs:
            return songsSort.lowercased() == "title"
        case .artists:
            return artistsSort.lowercased() == "title"
        case let .albums(type):
            return type == .alphabeticalByName || type == .alphabeticalByArtist
        default:
            return false
        }
    }
}

enum DulcetCatalogIndexMetrics {
    static let barWidth: CGFloat = 22
    static let trailingContentReserve: CGFloat = 20
    static let trailingEdgePadding: CGFloat = 2
    static let verticalMargin: CGFloat = 12
    static let letterFontSize: CGFloat = 11
    static let letterRowHeight: CGFloat = 15
    static let badgeSize: CGFloat = 48
    static let badgeCornerRadius: CGFloat = 12
    static let badgeGap: CGFloat = 10
    static let remoteDebounceMilliseconds: Int = 120
    static let badgeDismissMilliseconds: Int = 350
}

#if !os(tvOS)
/// A-Z vertical scrubber overlaid on the trailing edge of alphabetical catalog lists.
struct DulcetCatalogIndexBar: View {
    let model: DulcetLibraryWindowModel
    @State private var barHeight: CGFloat = 0
    @State private var activeLetter: String?
    @State private var lastDispatchedLetter: String?
    @State private var pendingJumpTask: Task<Void, Never>?
    @State private var badgeDismissTask: Task<Void, Never>?
#if os(iOS)
    @State private var selectionFeedback = UISelectionFeedbackGenerator()
#endif

    private var prefersImmediateJump: Bool {
        guard let window = model.window else { return true }
        return !window.growsAtEnd && window.leadingOffset == 0
    }

    var body: some View {
        if model.window?.hasContent == true {
            HStack(spacing: DulcetCatalogIndexMetrics.badgeGap) {
                if let activeLetter {
                    Text(activeLetter)
                        .font(.title2.weight(.semibold))
                        .dulcetForeground(.primaryTextOnRegularMaterial)
                        .frame(width: DulcetCatalogIndexMetrics.badgeSize, height: DulcetCatalogIndexMetrics.badgeSize)
                        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: DulcetCatalogIndexMetrics.badgeCornerRadius, style: .continuous))
                        .accessibilityHidden(true)
                }
                VStack(spacing: 0) {
                    ForEach(DulcetCatalogIndex.letters, id: \.self) { letter in
                        Text(letter)
                            .font(.system(size: DulcetCatalogIndexMetrics.letterFontSize, weight: .semibold))
                            .dulcetForeground(.accentTextOnWindow)
                            .frame(width: DulcetCatalogIndexMetrics.barWidth, height: DulcetCatalogIndexMetrics.letterRowHeight)
                            .contentShape(Rectangle())
                            .accessibilityAddTraits(.isButton)
                            .accessibilityLabel(letter)
                            .accessibilityIdentifier("dulcet.catalog.index.\(letter)")
                            .accessibilityAction {
                                dispatchImmediate(letter)
                            }
                    }
                }
                .onGeometryChange(for: CGFloat.self) { proxy in
                    proxy.size.height
                } action: { newHeight in
                    if newHeight.isFinite, newHeight > 0 {
                        barHeight = newHeight
                    }
                }
                .contentShape(Rectangle())
                .highPriorityGesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            guard let letter = DulcetCatalogIndex.letter(atY: value.location.y, height: barHeight) else { return }
                            handleScrub(to: letter)
                        }
                        .onEnded { value in
                            let finalLetter = DulcetCatalogIndex.letter(atY: value.location.y, height: barHeight) ?? activeLetter
                            if let finalLetter {
                                finishScrub(at: finalLetter)
                            }
                        }
                )
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.catalog.index")
            }
            .padding(.trailing, DulcetCatalogIndexMetrics.trailingEdgePadding)
            .padding(.vertical, DulcetCatalogIndexMetrics.verticalMargin)
            .onDisappear {
                pendingJumpTask?.cancel()
                badgeDismissTask?.cancel()
            }
        }
    }

    private func handleScrub(to letter: String) {
        badgeDismissTask?.cancel()
        guard activeLetter != letter else { return }
        activeLetter = letter
#if os(iOS)
        selectionFeedback.selectionChanged()
#endif
        if prefersImmediateJump {
            pendingJumpTask?.cancel()
            lastDispatchedLetter = letter
            model.jumpToLetter(letter)
        } else {
            pendingJumpTask?.cancel()
            pendingJumpTask = Task { @MainActor in
                try? await Task.sleep(for: .milliseconds(DulcetCatalogIndexMetrics.remoteDebounceMilliseconds))
                guard !Task.isCancelled else { return }
                lastDispatchedLetter = letter
                model.jumpToLetter(letter)
            }
        }
    }

    private func finishScrub(at letter: String) {
        pendingJumpTask?.cancel()
        if lastDispatchedLetter != letter {
            model.jumpToLetter(letter)
        }
        lastDispatchedLetter = nil
        scheduleBadgeDismiss()
    }

    private func dispatchImmediate(_ letter: String) {
        pendingJumpTask?.cancel()
        badgeDismissTask?.cancel()
        activeLetter = letter
        lastDispatchedLetter = nil
        model.jumpToLetter(letter)
        scheduleBadgeDismiss()
    }

    private func scheduleBadgeDismiss() {
        badgeDismissTask?.cancel()
        badgeDismissTask = Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(DulcetCatalogIndexMetrics.badgeDismissMilliseconds))
            guard !Task.isCancelled else { return }
            activeLetter = nil
        }
    }
}
#endif
#endif
