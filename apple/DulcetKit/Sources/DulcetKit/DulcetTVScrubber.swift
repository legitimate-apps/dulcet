#if os(tvOS)
import SwiftUI
import UIKit

/// The playing song's bar on Apple TV. With the remote on it, left and right step ten seconds and run on
/// while held, and a finger moving along the pad carries the playhead with it. The song goes there once
/// the hand rests, or at once with a press.
struct DulcetTVScrubber: View {
    /// Where the song is, or where the hand has carried it.
    @Binding var value: Double
    let duration: Double
    /// Whose bar this is. The bar stays when the song changes, and what the hand was doing ends there.
    let song: AnyHashable
    /// A song that is still opening keeps its bar, and the remote its place on it.
    let isSeekable: Bool
    let onEditingChanged: (Bool) -> Void
    /// A press with nothing being moved.
    let onPress: () -> Void
    @State private var isFocused = false

    var body: some View {
        GeometryReader { geometry in
            let line = isFocused ? DulcetMetrics.tvScrubberFocusedHeight : DulcetMetrics.tvScrubberHeight
            let played = geometry.size.width * min(1, max(0, value / max(duration, 0.001)))
            ZStack(alignment: .leading) {
                Capsule().fill(.white.opacity(0.28)).frame(height: line)
                Capsule().fill(.white).frame(width: max(line, played), height: line)
                Circle().fill(.white)
                    .frame(width: Self.knob, height: Self.knob)
                    .shadow(color: .black.opacity(0.4), radius: 8, y: 3)
                    .scaleEffect(isFocused ? 1 : 0.2)
                    .opacity(isFocused ? 1 : 0)
                    .offset(x: played - Self.knob / 2)
            }
            .frame(maxHeight: .infinity)
        }
        .animation(.easeOut(duration: 0.16), value: isFocused)
        .accessibilityHidden(true)
        .overlay {
            Remote(value: $value, duration: duration, song: song, isSeekable: isSeekable, isFocused: $isFocused,
                   onEditingChanged: onEditingChanged, onPress: onPress)
        }
        .frame(height: Self.knob)
    }

    private static let knob = DulcetMetrics.tvScrubberKnobSize

    /// The remote's presses and touches, which SwiftUI only hands on as moves of the focus.
    private struct Remote: UIViewRepresentable {
        @Binding var value: Double
        let duration: Double
        let song: AnyHashable
        let isSeekable: Bool
        @Binding var isFocused: Bool
        let onEditingChanged: (Bool) -> Void
        let onPress: () -> Void

        func makeUIView(context: Context) -> Bar { Bar(self) }
        func updateUIView(_ bar: Bar, context: Context) { bar.remote = self }
    }

    private final class Bar: UIView {
        var remote: Remote {
            didSet {
                if remote.song != oldValue.song { forget() }
                accessibilityLabel = DulcetStrings.nowPlaying
                accessibilityValue = DulcetStrings.playbackProgress(
                    elapsed: Duration.seconds(remote.value).dulcetDuration, duration: Duration.seconds(remote.duration).dulcetDuration)
            }
        }
        /// Where the hand has the playhead, until the song goes there.
        private var aim: Double?
        private var held: Task<Void, Never>?
        private var resting: Task<Void, Never>?
        private let pan = UIPanGestureRecognizer()

        init(_ remote: Remote) {
            self.remote = remote
            super.init(frame: .zero)
            isAccessibilityElement = true
            accessibilityTraits = .adjustable
            accessibilityIdentifier = "dulcet.now-playing.scrubber"
            pan.addTarget(self, action: #selector(panned))
            pan.allowedTouchTypes = [NSNumber(value: UITouch.TouchType.indirect.rawValue)]
            addGestureRecognizer(pan)
        }

        required init?(coder: NSCoder) { nil }

        override var canBecomeFocused: Bool { remote.isSeekable || isFocused }

        override func didUpdateFocus(in context: UIFocusUpdateContext, with coordinator: UIFocusAnimationCoordinator) {
            super.didUpdateFocus(in: context, with: coordinator)
            let focused = context.nextFocusedView === self
            if !focused { go() }
            if remote.isFocused != focused { remote.isFocused = focused }
        }

        /// No release comes any more once the bar has left the screen.
        override func willMove(toWindow window: UIWindow?) {
            super.willMove(toWindow: window)
            if window == nil { forget() }
        }

        /// Left and right belong to the song while the remote is on its bar, whatever stands beside it.
        override func shouldUpdateFocus(in context: UIFocusUpdateContext) -> Bool {
            if context.previouslyFocusedView === self, context.focusHeading == .left || context.focusHeading == .right { return false }
            return super.shouldUpdateFocus(in: context)
        }

        override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
            switch presses.first?.type {
            case .leftArrow: hold(-1)
            case .rightArrow: hold(1)
            case .select: if aim == nil { remote.onPress() } else { go() }
            default: super.pressesBegan(presses, with: event)
            }
        }

        override func pressesEnded(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
            if !letGo(presses) { super.pressesEnded(presses, with: event) }
        }

        override func pressesCancelled(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
            if !letGo(presses) { super.pressesCancelled(presses, with: event) }
        }

        override func accessibilityIncrement() { move(by: 10); rest() }
        override func accessibilityDecrement() { move(by: -10); rest() }

        private func hold(_ direction: Double) {
            held?.cancel()
            move(by: 10 * direction)
            held = Task { [weak self] in
                try? await Task.sleep(for: .milliseconds(450))
                while !Task.isCancelled {
                    self?.move(by: 5 * direction)
                    try? await Task.sleep(for: .milliseconds(100))
                }
            }
        }

        private func letGo(_ presses: Set<UIPress>) -> Bool {
            switch presses.first?.type {
            case .leftArrow, .rightArrow: held?.cancel(); held = nil; rest(); return true
            case .select: return true
            default: return false
            }
        }

        /// A stroke along the pad, not one that is on its way up or down.
        override func gestureRecognizerShouldBegin(_ recognizer: UIGestureRecognizer) -> Bool {
            guard let pan = recognizer as? UIPanGestureRecognizer else { return super.gestureRecognizerShouldBegin(recognizer) }
            let speed = pan.velocity(in: self)
            return abs(speed.x) > 2 * abs(speed.y)
        }

        @objc private func panned(_ pan: UIPanGestureRecognizer) {
            switch pan.state {
            case .changed where held == nil:
                // Slow strokes set it to the second, quick ones cross the song.
                let gain = min(3, max(1, abs(pan.velocity(in: self).x) / 900))
                move(by: Double(pan.translation(in: self).x / max(bounds.width, 1) * gain) * remote.duration / 4)
                pan.setTranslation(.zero, in: self)
            case .ended, .cancelled, .failed: rest()
            default: break
            }
        }

        private func move(by seconds: Double) {
            guard remote.isSeekable else { return }
            resting?.cancel()
            if aim == nil { remote.onEditingChanged(true) }
            let next = min(max(0, (aim ?? remote.value) + seconds), remote.duration)
            aim = next
            remote.value = next
        }

        /// Presses that follow each other make one jump.
        private func rest() {
            guard aim != nil else { return }
            resting?.cancel()
            resting = Task { [weak self] in
                try? await Task.sleep(for: .milliseconds(400))
                if !Task.isCancelled { self?.go() }
            }
        }

        private func go() {
            resting?.cancel()
            guard aim != nil else { return }
            aim = nil
            remote.onEditingChanged(false)
        }

        /// What the hand was doing goes nowhere: a key still held or a stroke still going on begins again with the next one.
        private func forget() {
            held?.cancel(); held = nil
            resting?.cancel(); resting = nil
            aim = nil
            pan.isEnabled = false
            pan.isEnabled = true
        }
    }
}
#endif
