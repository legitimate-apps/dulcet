#if os(tvOS)
import SwiftUI
import UIKit

/// The whole screen under the remote while the player shows only its cover. SwiftUI's move command makes no difference between a
/// press at the pad's edge and a stroke along it, and a thumb that only picks the remote up must not change the song.
struct DulcetTVCalmRemote: UIViewRepresentable {
    enum Press { case left, right, middle, other }
    let onPress: (Press) -> Void

    func makeUIView(context: Context) -> Pad { Pad(onPress) }
    func updateUIView(_ pad: Pad, context: Context) { pad.onPress = onPress }

    final class Pad: UIView {
        var onPress: (Press) -> Void
        /// A finger at rest on the pad, or moving along it.
        private let touches = [UILongPressGestureRecognizer(), UIPanGestureRecognizer()]
        private var asked = false

        init(_ onPress: @escaping (Press) -> Void) {
            self.onPress = onPress
            super.init(frame: .zero)
            isAccessibilityElement = true
            accessibilityLabel = DulcetStrings.nowPlaying
            accessibilityIdentifier = "dulcet.now-playing.calm"
            for touch in touches {
                touch.allowedTouchTypes = [NSNumber(value: UITouch.TouchType.indirect.rawValue)]
                touch.allowedPressTypes = []
                touch.addTarget(self, action: #selector(touched))
                addGestureRecognizer(touch)
            }
        }

        required init?(coder: NSCoder) { nil }

        override var canBecomeFocused: Bool { true }

        /// Once it has a size, without which nothing gets the focus.
        override func layoutSubviews() {
            super.layoutSubviews()
            guard !asked, window != nil, !bounds.isEmpty else { return }
            asked = true
            UIFocusSystem.focusSystem(for: self)?.requestFocusUpdate(to: self)
        }

        override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
            // The finger that presses lies on the pad before and after it. That isn't a touch of its own.
            for touch in touches { touch.isEnabled = false; touch.isEnabled = true }
            guard let press = Self.press(presses) else { return super.pressesBegan(presses, with: event) }
            onPress(press)
        }

        override func pressesEnded(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
            if Self.press(presses) == nil { super.pressesEnded(presses, with: event) }
        }

        override func pressesCancelled(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
            if Self.press(presses) == nil { super.pressesCancelled(presses, with: event) }
        }

        /// Back and Play/Pause go on to the player that holds this.
        private static func press(_ presses: Set<UIPress>) -> Press? {
            switch presses.first?.type {
            case .leftArrow: .left
            case .rightArrow: .right
            case .select: .middle
            case .upArrow, .downArrow: .other
            default: nil
            }
        }

        @objc private func touched(_ touch: UIGestureRecognizer) {
            if touch.state == .began { onPress(.other) }
        }
    }
}
#endif
