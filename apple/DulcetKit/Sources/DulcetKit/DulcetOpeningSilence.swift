import AVFoundation

/// Keeps the app counted as playing while a song the person started waits for its first bytes.
protocol DulcetOpeningSilencing: AnyObject, Sendable {
    func begin()
    func end()
}

/// iOS decides whether the Lock Screen, Control Center and CarPlay offer Pause or Play from its own
/// record of the app's players, not from anything the app publishes. A player counts once it was
/// asked to play and its item's type is known, which needs the first bytes (OBSERVED in iPhone
/// logs, spec §12.10). Until then a song that is opening read as paused, for as long as a slow
/// connection took. A second player on a silent file counts at once. The engine runs it only
/// between a wanted start and that song's Ready, never while nothing was asked to play.
final class DulcetOpeningSilence: DulcetOpeningSilencing, @unchecked Sendable {
    /// 150 seconds of silence at 44.1 kHz, as most music is, 59 KB: longer than the 120 a start may
    /// take (`startupRecoveryVerdictBudget`), so it never ends before the song opens or fails.
    static let file = Bundle.module.url(forResource: "OpeningSilence", withExtension: "m4a")

    /// Making a player takes time, and the engine's own queue is opening the song.
    private let queue = DispatchQueue(label: "dulcet.opening-silence", qos: .userInitiated)
    /// Used only on `queue`.
    private var player: AVPlayer?

    func begin() {
        queue.async { [self] in
            guard player == nil, let url = Self.file else { return }
            let silence = AVPlayer(url: url)
            silence.automaticallyWaitsToMinimizeStalling = false
            silence.play()
            player = silence
        }
    }

    func end() {
        queue.async { [self] in
            player?.pause()
            player?.replaceCurrentItem(with: nil)
            player = nil
        }
    }

    /// The player as it stands once everything asked so far is done.
    func playerForTesting() -> AVPlayer? { queue.sync { player } }
}
