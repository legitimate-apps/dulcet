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
/// connection took. A silent file counts at once. The engine plays it only between a wanted start
/// and that song's Ready, never while nothing was asked to play.
///
/// It must not be an `AVPlayer`. Over CarPlay every `AVPlayer` of the app sends its sound through
/// one shared buffered output, and a second one takes it from the song that is opening: songs then
/// stood at 0:00 for good (OBSERVED, spec §12.10). `AVAudioPlayer` does not use that output.
final class DulcetOpeningSilence: DulcetOpeningSilencing, @unchecked Sendable {
    /// 150 seconds of silence at 44.1 kHz, as most music is, 59 KB: longer than the 120 a start may
    /// take (`startupRecoveryVerdictBudget`), so it never ends before the song opens or fails. A song
    /// that waits for its server asks anew every 60 seconds or sooner, and begins this again if it ran out.
    static let file = Bundle.module.url(forResource: "OpeningSilence", withExtension: "m4a")

    /// Making a player takes time, and the engine's own queue is opening the song.
    private let queue = DispatchQueue(label: "dulcet.opening-silence", qos: .userInitiated)
    /// Used only on `queue`.
    private var player: AVAudioPlayer?

    func begin() {
        queue.async { [self] in
            // Without the file or an output nothing plays, and only the Pause button is lost.
            if let player, player.isPlaying { return }
            guard let url = Self.file, let silence = try? AVAudioPlayer(contentsOf: url) else { return }
            silence.play()
            player = silence
        }
    }

    func end() {
        queue.async { [self] in
            player?.stop()
            player = nil
        }
    }

    /// The player as it stands once everything asked so far is done.
    func playerForTesting() -> AVAudioPlayer? { queue.sync { player } }
}
