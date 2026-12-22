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
/// connection took. A second player on a short silent file counts at once. The engine runs it only
/// between a wanted start and that song's Ready, never while nothing was asked to play.
final class DulcetOpeningSilence: DulcetOpeningSilencing, @unchecked Sendable {
    private static let sampleRate = 44_100
    private static let seconds = 10
    /// Used only on the engine's queue.
    private(set) var player: AVPlayer?

    func begin() {
        guard player == nil, let url = Self.file else { return }
        let silence = AVPlayer(url: url)
        // The item stays current past its end, with the rate kept, however long the song takes.
        silence.actionAtItemEnd = .none
        silence.automaticallyWaitsToMinimizeStalling = false
        silence.play()
        player = silence
    }

    func end() {
        player?.pause()
        player?.replaceCurrentItem(with: nil)
        player = nil
    }

    /// Written once per launch, at the first song slow enough to need it. At the music's usual
    /// rate, so the output keeps its format.
    private static let file: URL? = {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-opening-silence.wav")
        do {
            try wave(sampleCount: seconds * sampleRate).write(to: url, options: .atomic)
            return url
        } catch {
            return nil
        }
    }()

    /// Mono, eight bits a sample: 0x80 is silence there.
    static func wave(sampleCount: Int) -> Data {
        var data = Data()
        func number<T: FixedWidthInteger>(_ value: T) {
            withUnsafeBytes(of: value.littleEndian) { data.append(contentsOf: $0) }
        }
        data.append(Data("RIFF".utf8)); number(UInt32(36 + sampleCount))
        data.append(Data("WAVEfmt ".utf8)); number(UInt32(16)); number(UInt16(1)); number(UInt16(1))
        number(UInt32(sampleRate)); number(UInt32(sampleRate)); number(UInt16(1)); number(UInt16(8))
        data.append(Data("data".utf8)); number(UInt32(sampleCount))
        data.append(Data(repeating: 0x80, count: sampleCount))
        return data
    }
}
