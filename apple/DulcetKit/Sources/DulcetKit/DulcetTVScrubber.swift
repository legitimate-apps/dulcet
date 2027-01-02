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
        private var state = DulcetTVScrubberHold()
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
            if !focused {
                held?.cancel(); held = nil
                resting?.cancel(); resting = nil
                pan.isEnabled = false
                pan.isEnabled = true
                if state.focusLost() { remote.onEditingChanged(false) }
            }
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
            if presses.contains(where: { $0.type == .leftArrow }) {
                hold(-1)
            } else if presses.contains(where: { $0.type == .rightArrow }) {
                hold(1)
            } else if presses.contains(where: { $0.type == .select }) {
                if state.aim == nil { remote.onPress() } else { go() }
            } else {
                super.pressesBegan(presses, with: event)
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
            held?.cancel(); held = nil
            resting?.cancel()
            guard let step = state.beginHold(direction, value: remote.value, duration: remote.duration, isSeekable: remote.isSeekable) else { return }
            if step.began { remote.onEditingChanged(true) }
            remote.value = step.value
            held = Task { [weak self] in
                try? await Task.sleep(for: .milliseconds(450))
                while !Task.isCancelled {
                    guard let self, self.isFocused,
                          let next = self.state.stepHold(value: self.remote.value, duration: self.remote.duration, isSeekable: self.remote.isSeekable) else { return }
                    self.resting?.cancel()
                    self.remote.value = next
                    try? await Task.sleep(for: .milliseconds(100))
                }
            }
        }

        private func letGo(_ presses: Set<UIPress>) -> Bool {
            if presses.contains(where: { $0.type == .leftArrow || $0.type == .rightArrow }) {
                held?.cancel(); held = nil
                if state.releaseHold() { rest() }
                return true
            }
            if presses.contains(where: { $0.type == .select }) { return true }
            return false
        }

        /// A stroke along the pad, not one that is on its way up or down.
        override func gestureRecognizerShouldBegin(_ recognizer: UIGestureRecognizer) -> Bool {
            guard let pan = recognizer as? UIPanGestureRecognizer else { return super.gestureRecognizerShouldBegin(recognizer) }
            let speed = pan.velocity(in: self)
            return abs(speed.x) > 2 * abs(speed.y)
        }

        @objc private func panned(_ pan: UIPanGestureRecognizer) {
            switch pan.state {
            case .changed where !state.isHolding && isFocused:
                // Slow strokes set it to the second, quick ones cross the song.
                let gain = min(3, max(1, abs(pan.velocity(in: self).x) / 900))
                move(by: Double(pan.translation(in: self).x / max(bounds.width, 1) * gain) * remote.duration / 4)
                pan.setTranslation(.zero, in: self)
            case .ended, .cancelled, .failed:
                if isFocused { rest() }
            default: break
            }
        }

        private func move(by seconds: Double) {
            resting?.cancel()
            guard let step = state.move(by: seconds, value: remote.value, duration: remote.duration, isSeekable: remote.isSeekable) else { return }
            if step.began { remote.onEditingChanged(true) }
            remote.value = step.value
        }

        /// Presses that follow each other make one jump.
        private func rest() {
            guard state.aim != nil else { return }
            resting?.cancel()
            resting = Task { [weak self] in
                try? await Task.sleep(for: .milliseconds(400))
                if !Task.isCancelled { self?.go() }
            }
        }

        private func go() {
            resting?.cancel()
            if state.commit() { remote.onEditingChanged(false) }
        }

        /// What the hand was doing goes nowhere: a key still held or a stroke still going on begins again with the next one.
        private func forget() {
            held?.cancel(); held = nil
            resting?.cancel(); resting = nil
            state.forget()
            pan.isEnabled = false
            pan.isEnabled = true
        }
    }
}
#endif

/// The scrubber's scrub and hold state, kept platform-neutral so focus loss is testable off tvOS.
struct DulcetTVScrubberHold: Sendable {
    private(set) var aim: Double?
    private(set) var direction: Double?

    var isHolding: Bool { direction != nil }

    mutating func beginHold(_ direction: Double, value: Double, duration: Double, isSeekable: Bool) -> (began: Bool, value: Double)? {
        guard isSeekable else { return nil }
        self.direction = direction
        return move(by: 10 * direction, value: value, duration: duration, isSeekable: true)
    }

    mutating func stepHold(value: Double, duration: Double, isSeekable: Bool) -> Double? {
        guard let direction, isSeekable else { return nil }
        return move(by: 5 * direction, value: value, duration: duration, isSeekable: true)?.value
    }

    mutating func releaseHold() -> Bool {
        direction = nil
        return aim != nil
    }

    mutating func move(by seconds: Double, value: Double, duration: Double, isSeekable: Bool) -> (began: Bool, value: Double)? {
        guard isSeekable else { return nil }
        let began = aim == nil
        let next = min(max(0, (aim ?? value) + seconds), duration)
        aim = next
        return (began, next)
    }

    mutating func focusLost() -> Bool {
        direction = nil
        return commit()
    }

    mutating func commit() -> Bool {
        guard aim != nil else { return false }
        aim = nil
        return true
    }

    mutating func forget() {
        direction = nil
        aim = nil
    }
}
