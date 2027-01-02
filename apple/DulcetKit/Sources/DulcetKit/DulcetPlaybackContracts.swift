import Foundation

public struct DulcetPlaybackSessionID: Hashable, Sendable, CustomStringConvertible {
    public let rawValue: String

    public init(_ rawValue: String) {
        precondition(!rawValue.isEmpty)
        self.rawValue = rawValue
    }

    public var description: String { "DulcetPlaybackSessionID(<opaque>)" }
}

public struct DulcetPlaybackAttemptID: Hashable, Sendable, CustomStringConvertible {
    public let rawValue: String

    public init(_ rawValue: String) {
        precondition(!rawValue.isEmpty)
        self.rawValue = rawValue
    }

    public var description: String { "DulcetPlaybackAttemptID(<opaque>)" }
}

public struct DulcetPlaybackCommandID: Hashable, Sendable, CustomStringConvertible {
    public let rawValue: String

    public init(_ rawValue: String) {
        precondition(!rawValue.isEmpty)
        self.rawValue = rawValue
    }

    public var description: String { "DulcetPlaybackCommandID(<opaque>)" }
}

public enum DulcetPlaybackDeliveryProtocol: Sendable {
    case httpProgressive
    case hls
}

public enum DulcetAudioContainer: Sendable, Hashable, Codable {
    case mp3
    case mp4
    case wav
    case flac
    case ogg
    case adtsAAC
    /// A format with a name none of the players knows, such as WavPack: a song in it always comes converted.
    case other

    public var displayName: String {
        switch self {
        case .mp3: "MP3"
        case .mp4: "M4A"
        case .wav: "WAV"
        case .flac: "FLAC"
        case .ogg: "Ogg"
        case .adtsAAC: "AAC"
        case .other: DulcetPlaybackStrings.unknownAudioFormat
        }
    }
}

/// Opaque platform bridge carried by a plan. Its representation must never expose a signed URL.
public protocol DulcetPlaybackResource: AnyObject, Sendable, CustomStringConvertible {}

public struct DulcetNowPlayingMetadata: Equatable, Sendable {
    public let title: String
    public let artist: String?
    public let albumTitle: String?

    public init(title: String, artist: String? = nil, albumTitle: String? = nil) {
        self.title = title
        self.artist = artist
        self.albumTitle = albumTitle
    }
}

/// A change into this song was made ahead for the song before it (DJ mode): the file begins with that one's last
/// seconds, the two already mixed, and goes on with this song alone.
public struct DulcetPlaybackEntrance: Equatable, Sendable {
    /// The listen it was made for. After any other, the file would begin with the wrong song.
    public let after: DulcetPlaybackSessionID
    /// Where that song leaves off, in its own seconds: the file begins in the same instant.
    public let exitAt: TimeInterval
    /// What this song's own clock shows where the file begins, below zero when that is before the song does.
    public let offset: TimeInterval
    /// The second of the file from which this song is the one that plays. Until then it is still the one before.
    public let takesOver: TimeInterval

    public init(after: DulcetPlaybackSessionID, exitAt: TimeInterval, offset: TimeInterval, takesOver: TimeInterval) {
        self.after = after
        self.exitAt = exitAt
        self.offset = offset
        self.takesOver = takesOver
    }
}

public struct DulcetPlaybackPlan: Sendable, CustomStringConvertible, CustomDebugStringConvertible,
    CustomReflectable {
    public let playbackSessionID: DulcetPlaybackSessionID
    public let attemptID: DulcetPlaybackAttemptID
    public let deliveryProtocol: DulcetPlaybackDeliveryProtocol
    public let expectedContainer: DulcetAudioContainer
    public let resource: any DulcetPlaybackResource
    public let metadata: DulcetNowPlayingMetadata
    /// A server can send just the remainder. The decoder starts at zero within it.
    public var mediaTimeOffset: TimeInterval = 0
    /// By the catalogue, before the song is open.
    public var duration: TimeInterval?
    /// The cover the owner already holds for this track, so the system's first Now Playing entry
    /// for the session shows it rather than a blank cover until a fetch lands. A later
    /// `setNowPlayingArtwork` for the same session replaces it.
    public var artworkImageData: Data?
    public var isAtmosRendition = false
    public var soundCheckGain: Float? = nil
    public var soundCheckSession: DulcetSoundCheckSession?
    /// While listening together: what every listener's device calls this song's audio.
    public var sharedName: String?
    public var entrance: DulcetPlaybackEntrance?

    public init(
        playbackSessionID: DulcetPlaybackSessionID,
        attemptID: DulcetPlaybackAttemptID,
        deliveryProtocol: DulcetPlaybackDeliveryProtocol,
        expectedContainer: DulcetAudioContainer,
        resource: any DulcetPlaybackResource,
        metadata: DulcetNowPlayingMetadata,
        artworkImageData: Data? = nil
    ) {
        self.playbackSessionID = playbackSessionID
        self.attemptID = attemptID
        self.deliveryProtocol = deliveryProtocol
        self.expectedContainer = expectedContainer
        self.resource = resource
        self.metadata = metadata
        self.artworkImageData = artworkImageData
    }

    public var description: String { "DulcetPlaybackPlan(<redacted>)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror {
        Mirror(self, children: [("playbackPlan", "<redacted>" as Any)], displayStyle: .struct)
    }
}

public enum DulcetPlaybackCommand: Sendable {
    case prepare(commandID: DulcetPlaybackCommandID, plan: DulcetPlaybackPlan)
    case play(commandID: DulcetPlaybackCommandID)
    case pause(commandID: DulcetPlaybackCommandID)
    case stop(commandID: DulcetPlaybackCommandID)
    case seek(commandID: DulcetPlaybackCommandID, position: TimeInterval)
    case setVolume(commandID: DulcetPlaybackCommandID, volume: Double)
    case setRate(commandID: DulcetPlaybackCommandID, rate: Double)
    case replaceCurrent(commandID: DulcetPlaybackCommandID, plan: DulcetPlaybackPlan)
    /// A skip: stops the current attempt (it reports `skipped(.user)`, as after `stop`) and
    /// prepares `plan` in the same step, keeping the audio session. With `playing`, the system's
    /// Now Playing entry goes straight from the old track to the new one as playing, never
    /// through a paused entry, and the new item starts as soon as it can play rather than after
    /// a later `play`. A `play` after Ready is still accepted; it re-asserts the same playback.
    case handOver(commandID: DulcetPlaybackCommandID, plan: DulcetPlaybackPlan, playing: Bool)
    case preloadNext(commandID: DulcetPlaybackCommandID, plan: DulcetPlaybackPlan)
    /// Removes the named preloaded item, so the engine cannot advance into an entry the queue no
    /// longer plays next. Rejected when no preload with that attempt is held.
    case discardPreloaded(commandID: DulcetPlaybackCommandID, attemptID: DulcetPlaybackAttemptID)
    /// Next onto the named preloaded item: it plays now, with what it has read. The current attempt
    /// reports `skipped(.user)` and then `advancedToPreloaded`, never `endedNaturally`. Accepted, not
    /// completed, when the item had taken over by itself just before: the one it followed ended then,
    /// and may still be fading out. It needs not have reported Ready, which the
    /// player's own queue gives only shortly before an item's turn, but its opening must be here.
    /// Rejected, with nothing changed, when that isn't so, when the item isn't held, or when nothing
    /// was asked to play; the owner then starts the entry afresh.
    case takeOverPreloaded(commandID: DulcetPlaybackCommandID, attemptID: DulcetPlaybackAttemptID)
    /// How long the named attempt overlaps the preloaded item at its end (spec §12.8); zero is a
    /// gapless boundary. Replaces any earlier value for that attempt and lapses when another
    /// attempt becomes current. At `duration` before the item's end, with a preload held, the
    /// engine fades the outgoing item out on a sidecar player that reports nothing, and hands
    /// the main player to the preload with a fade in: the outgoing attempt reports
    /// `endedNaturally` at that position and then `advancedToPreloaded`, as at any handover.
    /// Rejected for an attempt that is not current.
    case setCrossfade(
        commandID: DulcetPlaybackCommandID,
        attemptID: DulcetPlaybackAttemptID,
        duration: TimeInterval
    )
    case release(commandID: DulcetPlaybackCommandID)

    public var commandID: DulcetPlaybackCommandID {
        switch self {
        case let .prepare(commandID, _), let .play(commandID), let .pause(commandID),
             let .stop(commandID), let .seek(commandID, _), let .setVolume(commandID, _),
             let .setRate(commandID, _), let .replaceCurrent(commandID, _),
             let .handOver(commandID, _, _),
             let .preloadNext(commandID, _), let .discardPreloaded(commandID, _),
             let .takeOverPreloaded(commandID, _),
             let .setCrossfade(commandID, _, _), let .release(commandID):
            commandID
        }
    }
}

/// Closed, content-free adapter failures. Raw AVFoundation errors and URLs never cross this type.
///
/// Spec §12.12 decides from the failure alone whether it belongs to the track -- the queue then
/// moves past it -- or to the connection or the account, which stop it. So each case says which
/// one it is, and nothing the core classifies on is merged into a neighbour.
public enum DulcetPlaybackFailure: Error, Equatable, Sendable {
    case authentication
    case forbidden
    case serverBusy(retryAfter: TimeInterval?)
    case protocolViolation
    case transport
    case tlsUntrusted
    case sourceUnavailable
    case unsupportedPlan
    /// The engine itself failed -- its audio session would not activate -- not this item.
    case engine
    /// The engine could not decode or parse THIS item's media: the item's own failure.
    case undecodable
    /// The server served this item with a content type its container does not allow. The two
    /// values are the core's closed names for what was seen and what was expected.
    case unexpectedContentType(observed: String, expected: String)
    /// The bytes served for this item are not the audio its container promises.
    case unexpectedBinary
    /// A Subsonic error code the core recognises, such as 70 (not found).
    case server(code: Int)
    /// An error code the core does not recognise, or a bare HTTP status.
    case unrecognizedServerError(code: Int)
    /// A capability the request needed is not advertised; the core's closed feature name.
    case capabilityUnsupported(feature: String)
}

public enum DulcetPlaybackCommandRejectionReason: Equatable, Sendable {
    case invalidState
    case unsupported
    case engineReleased
    case failed(DulcetPlaybackFailure)
}

public enum DulcetPlaybackCommandResult: Equatable, Sendable {
    case withoutData
}

public enum DulcetPlaybackCommandOutcome: Equatable, Sendable {
    case accepted(commandID: DulcetPlaybackCommandID)
    case rejected(commandID: DulcetPlaybackCommandID, reason: DulcetPlaybackCommandRejectionReason)
    case completed(commandID: DulcetPlaybackCommandID, result: DulcetPlaybackCommandResult)

    public var commandID: DulcetPlaybackCommandID {
        switch self {
        case let .accepted(commandID), let .rejected(commandID, _), let .completed(commandID, _):
            commandID
        }
    }
}

public enum DulcetPlaybackSeekability: Equatable, Hashable, Sendable {
    case seekable
    case notSeekable
    case unknown
}

public enum DulcetPlaybackSkipReason: Equatable, Sendable {
    case user
    case autoAdvance
    case queueReplacement
}

public enum DulcetPlaybackRouteKind: Equatable, Sendable {
    case builtIn
    case wired
    case bluetooth
    case hdmi
    case remote
    case unknown
}

public enum DulcetPlaybackEngineTeardownReason: Equatable, Sendable {
    case backgroundLimit
    case lifecycle
    case systemReclaimed
    case released
    case unknown
}

public enum DulcetPlaybackSourceRefreshReason: Equatable, Sendable {
    case unauthorized
    case expired
    case validationFailed
}

public enum DulcetPlaybackObservationStatus: Equatable, Sendable {
    case preparing
    case ready
    case progressing
    case buffering
    case paused
    case stopped
    case failed
}

/// Nanoseconds from one monotonic clock origin. This value is transient and must never be persisted.
public struct DulcetMonotonicInstant: Equatable, Comparable, Sendable {
    public let uptimeNanoseconds: UInt64

    public init(uptimeNanoseconds: UInt64) {
        self.uptimeNanoseconds = uptimeNanoseconds
    }

    public static func < (lhs: Self, rhs: Self) -> Bool {
        lhs.uptimeNanoseconds < rhs.uptimeNanoseconds
    }
}

public struct DulcetPlaybackObservationSnapshot: Equatable, Sendable {
    public let status: DulcetPlaybackObservationStatus
    public let mediaPosition: TimeInterval?
    public let duration: TimeInterval?
    public let seekability: DulcetPlaybackSeekability
    public let rate: Double
    public let progressStartWallClock: Date?

    public init(
        status: DulcetPlaybackObservationStatus,
        mediaPosition: TimeInterval?,
        duration: TimeInterval?,
        seekability: DulcetPlaybackSeekability,
        rate: Double,
        progressStartWallClock: Date? = nil
    ) {
        self.status = status
        self.mediaPosition = mediaPosition
        self.duration = duration
        self.seekability = seekability
        self.rate = rate
        self.progressStartWallClock = progressStartWallClock
    }
}

public enum DulcetPlaybackEvent: Equatable, Sendable {
    case preparing(attemptID: DulcetPlaybackAttemptID)
    case ready(
        attemptID: DulcetPlaybackAttemptID,
        duration: TimeInterval?,
        seekability: DulcetPlaybackSeekability
    )
    case playbackProgressBegan(
        attemptID: DulcetPlaybackAttemptID,
        wallClock: Date,
        mediaPosition: TimeInterval
    )
    case buffering(attemptID: DulcetPlaybackAttemptID, position: TimeInterval)
    case bufferingEnded(attemptID: DulcetPlaybackAttemptID, position: TimeInterval)
    case paused(attemptID: DulcetPlaybackAttemptID, position: TimeInterval)
    case resumed(attemptID: DulcetPlaybackAttemptID, position: TimeInterval)
    case positionChanged(
        attemptID: DulcetPlaybackAttemptID,
        mediaPosition: TimeInterval,
        monotonicTime: DulcetMonotonicInstant
    )
    case durationChanged(attemptID: DulcetPlaybackAttemptID, duration: TimeInterval)
    case seekCompleted(
        attemptID: DulcetPlaybackAttemptID,
        from: TimeInterval,
        to: TimeInterval
    )
    case seekFailed(
        attemptID: DulcetPlaybackAttemptID,
        from: TimeInterval,
        to: TimeInterval
    )
    case endedNaturally(attemptID: DulcetPlaybackAttemptID, finalPosition: TimeInterval)
    case skipped(
        attemptID: DulcetPlaybackAttemptID,
        position: TimeInterval,
        reason: DulcetPlaybackSkipReason
    )
    case failedBeforeStart(attemptID: DulcetPlaybackAttemptID, error: DulcetPlaybackFailure)
    case failedAfterPartial(
        attemptID: DulcetPlaybackAttemptID,
        position: TimeInterval,
        error: DulcetPlaybackFailure
    )
    case routeChanged(
        attemptID: DulcetPlaybackAttemptID,
        old: DulcetPlaybackRouteKind,
        new: DulcetPlaybackRouteKind,
        didPause: Bool,
        /// The output in use went away (unplugged, out of Bluetooth range), as opposed to the
        /// person or the system choosing another one.
        lostOutput: Bool
    )
    case interruptionBegan(attemptID: DulcetPlaybackAttemptID, shouldResume: Bool)
    case interruptionEnded(attemptID: DulcetPlaybackAttemptID, shouldResume: Bool)
    case attemptReplaced(
        oldAttemptID: DulcetPlaybackAttemptID,
        newAttemptID: DulcetPlaybackAttemptID
    )
    case advancedToPreloaded(
        oldAttemptID: DulcetPlaybackAttemptID,
        newAttemptID: DulcetPlaybackAttemptID
    )
    /// The change into the preloaded song is heard from now on. The song before stays the one that is reported on,
    /// its time running past where it left off, until `advancedToPreloaded`.
    case entranceBegan(attemptID: DulcetPlaybackAttemptID)
    case rateChanged(attemptID: DulcetPlaybackAttemptID, rate: Double)
    case engineTornDown(
        attemptID: DulcetPlaybackAttemptID,
        reason: DulcetPlaybackEngineTeardownReason
    )
    case sourceRefreshRequired(
        attemptID: DulcetPlaybackAttemptID,
        reason: DulcetPlaybackSourceRefreshReason
    )
    case observationResynced(
        attemptID: DulcetPlaybackAttemptID,
        snapshot: DulcetPlaybackObservationSnapshot
    )

    public var attemptID: DulcetPlaybackAttemptID {
        switch self {
        case let .preparing(attemptID), let .ready(attemptID, _, _),
             let .playbackProgressBegan(attemptID, _, _), let .buffering(attemptID, _),
             let .bufferingEnded(attemptID, _), let .paused(attemptID, _),
             let .resumed(attemptID, _), let .positionChanged(attemptID, _, _),
             let .durationChanged(attemptID, _), let .seekCompleted(attemptID, _, _),
             let .seekFailed(attemptID, _, _), let .endedNaturally(attemptID, _),
             let .skipped(attemptID, _, _), let .failedBeforeStart(attemptID, _),
             let .failedAfterPartial(attemptID, _, _), let .routeChanged(attemptID, _, _, _, _),
             let .interruptionBegan(attemptID, _), let .interruptionEnded(attemptID, _),
             let .entranceBegan(attemptID),
             let .rateChanged(attemptID, _), let .engineTornDown(attemptID, _),
             let .sourceRefreshRequired(attemptID, _), let .observationResynced(attemptID, _):
            attemptID
        case let .attemptReplaced(oldAttemptID, _), let .advancedToPreloaded(oldAttemptID, _):
            oldAttemptID
        }
    }
}

public typealias DulcetPlaybackEventHandler = @Sendable (DulcetPlaybackEvent) -> Void
public typealias DulcetPlaybackCommandCompletion = @Sendable (DulcetPlaybackCommandOutcome) -> Void

/// Bidirectional Apple playback boundary. Implementations preserve event order per attempt.
public protocol DulcetApplePlaybackEngine: AnyObject, Sendable {
    func execute(
        _ command: DulcetPlaybackCommand,
        completion: @escaping DulcetPlaybackCommandCompletion
    )

    /// Attaching a non-nil listener immediately publishes ObservationResynced when an attempt exists.
    func setEventListener(_ listener: DulcetPlaybackEventHandler?)
}


/// Shared by attempts in one listen. Only the late-preload fallback can retire the level.
public final class DulcetSoundCheckSession: @unchecked Sendable {
    private let lock = NSLock()
    private var level: Float?

    public init(stereoGain: Float?) { level = stereoGain }
    public var stereoGain: Float? { lock.withLock { level } }
    func bypass() { lock.withLock { level = nil } }
}
