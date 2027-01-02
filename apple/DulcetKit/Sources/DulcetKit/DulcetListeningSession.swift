import Foundation

/// What a sleep timer waits for (spec §12.13). The raw values are the core's `SleepTimerChoice`
/// wire names, so a choice reads the same on every platform.
public enum DulcetSleepTimerChoice: String, CaseIterable, Sendable, Hashable, Identifiable {
    case minutes15 = "15m"
    case minutes30 = "30m"
    case minutes45 = "45m"
    case minutes60 = "60m"
    case endOfTrack
    case endOfQueue

    public var id: String { rawValue }

    /// The countdown's length, or nil for a choice that waits for the music to end.
    public var minutes: Int? {
        switch self {
        case .minutes15: 15
        case .minutes30: 30
        case .minutes45: 45
        case .minutes60: 60
        case .endOfTrack, .endOfQueue: nil
        }
    }

    public var label: String {
        if let minutes { return DulcetStrings.sleepTimerMinutes(minutes) }
        return self == .endOfTrack ? DulcetStrings.sleepTimerEndOfTrack : DulcetStrings.sleepTimerEndOfQueue
    }
}

/// A sleep timer that is set. The countdown itself runs on the monotonic clock inside the
/// playback controller; `endsAt` is only the wall-clock moment a surface shows ("until 23:40").
public struct DulcetSleepTimerState: Sendable, Hashable {
    public let choice: DulcetSleepTimerChoice
    /// When a timed choice is expected to end, for display; nil for end of track or queue.
    public let endsAt: Date?

    public init(choice: DulcetSleepTimerChoice, endsAt: Date?) {
        self.choice = choice
        self.endsAt = endsAt
    }
}

/// The device's listening settings (spec §12.8 crossfade, §14.8 AutoPlay).
public struct DulcetListeningPreference: Sendable, Hashable {
    public static let maximumCrossfadeSeconds = 12

    /// Whether the queue keeps playing similar music from the person's server when it ends.
    public var autoplayEnabled: Bool
    /// The overlap between two tracks of different albums, in whole seconds; 0 is off.
    public var crossfadeSeconds: Int
    public var dj: DulcetDJ

    public init(autoplayEnabled: Bool, crossfadeSeconds: Int, dj: DulcetDJ = DulcetDJ()) {
        self.autoplayEnabled = autoplayEnabled
        self.crossfadeSeconds = min(max(crossfadeSeconds, 0), Self.maximumCrossfadeSeconds)
        self.dj = dj
    }
}

/// DJ mode as the listener sets it: songs run into each other, and one dial says how much is done to them for it.
public struct DulcetDJ: Sendable, Hashable {
    public static let range = 0...100
    public static let usualAmount = 50

    public var isOn: Bool
    /// From whole songs, one after another (0), to their best parts with changes that are meant to be heard (100).
    public var amount: Int

    public init(isOn: Bool = false, amount: Int = usualAmount) {
        self.isOn = isOn
        self.amount = min(max(amount, Self.range.lowerBound), Self.range.upperBound)
    }

    /// How much of a song plays, 0...100.
    public var keep: Int { Self.between(amount, [(0, 100), (25, 100), (50, 60), (75, 15), (100, 0)]) }
    /// How much of a change is heard, 0...100.
    public var show: Int { Self.between(amount, [(0, 0), (25, 45), (75, 55), (100, 100)]) }

    private static func between(_ amount: Int, _ points: [(at: Int, value: Int)]) -> Int {
        for (from, to) in zip(points, points.dropFirst()) where amount <= to.at {
            return from.value + (to.value - from.value) * (amount - from.at) / (to.at - from.at)
        }
        return points.last?.value ?? 0
    }
}

/// What DJ mode has ready for the queue that plays. None at all where nobody mixes for this server.
public struct DulcetDJRow: Sendable, Hashable {
    /// The rows the music runs into without a stop, and for how many seconds the two songs are together.
    public var mixed: [DulcetQueueEntryID: TimeInterval]
    /// Some of them are still being made.
    public var isMaking: Bool

    public init(mixed: [DulcetQueueEntryID: TimeInterval] = [:], isMaking: Bool = false) {
        self.mixed = mixed
        self.isMaking = isMaking
    }
}

/// The listening settings as the production composition supplies them: the settings screen and
/// the Up Next toggle write them, playback reads them.
@MainActor
public protocol DulcetListeningSetting: AnyObject {
    var listeningPreference: DulcetListeningPreference { get }
    func setListeningPreference(_ preference: DulcetListeningPreference)
}

/// A playback controller that runs a sleep timer. Nil cancels the one that is set.
@MainActor
public protocol DulcetSleepTimerControlling: AnyObject {
    func setSleepTimer(_ choice: DulcetSleepTimerChoice?)
}

/// Word that Play Next or Add to Queue did what it says (the brief confirmation surfaces show).
/// `sequence` grows with every accepted addition, so two identical additions are two notices.
public struct DulcetQueueEditConfirmation: Sendable, Hashable {
    public enum Placement: Sendable, Hashable {
        case playNext
        case addToQueue
    }

    public let sequence: Int
    public let placement: Placement
    public let trackCount: Int
    /// The single track's title, when one track was added.
    public let title: String?

    public init(sequence: Int, placement: Placement, trackCount: Int, title: String?) {
        self.sequence = sequence
        self.placement = placement
        self.trackCount = trackCount
        self.title = title
    }

    /// The whole sentence the notice shows and VoiceOver announces.
    public var message: String {
        switch placement {
        case .playNext:
            if trackCount == 1, let title { return DulcetStrings.queueConfirmPlayNext(title: title) }
            return DulcetStrings.queueConfirmPlayNextCount(trackCount)
        case .addToQueue:
            if trackCount == 1, let title { return DulcetStrings.queueConfirmAddToQueue(title: title) }
            return DulcetStrings.queueConfirmAddToQueueCount(trackCount)
        }
    }
}
