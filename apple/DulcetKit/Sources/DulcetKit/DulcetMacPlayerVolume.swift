#if os(macOS)
import Foundation
import Observation

/// Dulcet's own volume, as Music's is Music's: it moves neither the Mac's volume nor another app's.
@MainActor
@Observable
public final class DulcetMacPlayerVolume {
    /// Where the slider stands, 0 to 1.
    private(set) var level = 1.0
    /// Hands the player its gain. It is told at once, so a level kept from the last launch is in
    /// force before the first song.
    @ObservationIgnored public var apply: ((Double) -> Void)? { didSet { apply?(gain) } }
    @ObservationIgnored private var defaults: UserDefaults?
    private static let key = "dulcet.mac.volume"
    /// One press of Command-Up or Command-Down.
    static let step = 0.0625

    public init() {}

    /// Starts from the level kept in `defaults` and keeps every later one there.
    public func remember(in defaults: UserDefaults) {
        self.defaults = defaults
        if let kept = defaults.object(forKey: Self.key) as? Double, kept.isFinite { set(kept) }
    }

    func set(_ requested: Double) {
        guard requested.isFinite else { return }
        level = min(1, max(0, requested))
        defaults?.set(level, forKey: Self.key)
        apply?(gain)
    }

    func raise() { set(level + Self.step) }
    func lower() { set(level - Self.step) }

    /// The player's gain is an amplitude, and halving that is barely quieter to the ear: squared,
    /// the middle of the slider sounds about half as loud.
    var gain: Double { level * level }

    var symbol: String {
        switch level {
        case 0: "speaker.slash.fill"
        case ..<0.34: "speaker.wave.1.fill"
        case ..<0.67: "speaker.wave.2.fill"
        default: "speaker.wave.3.fill"
        }
    }
}
#endif
