import AVFoundation
import MediaPlayer
import WatchKit

@MainActor
final class WatchPlayer: ObservableObject {
    static let shared = WatchPlayer()
    @Published var failed = false
    @Published var showControls = false
    private let sync = WatchSync.shared
    private let player = AVQueuePlayer()
    private let session = AVAudioSession.sharedInstance()
    private let info = MPNowPlayingInfoCenter.default()
    private var item: AVPlayerItem?
    private var observation: NSKeyValueObservation?
    private var clock: Any?
    private var generation = UUID()
    private var wantsPlayback = false
    private var interrupted = false
    private var lastSave = ContinuousClock.now

    private init() {
        sync.stopPlayback = { [weak self] in self?.clear() }
        observation = player.observe(\.currentItem) { [weak self] _, _ in
            Task { @MainActor in self?.advanced() }
        }
        clock = player.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 2), queue: .main) {
            [weak self] _ in MainActor.assumeIsolated { self?.sample() }
        }
        let commands = MPRemoteCommandCenter.shared()
        bind(commands.playCommand) { $0.resume() }
        bind(commands.pauseCommand) { $0.pause() }
        bind(commands.togglePlayPauseCommand) { $0.wantsPlayback ? $0.pause() : $0.resume() }
        bind(commands.nextTrackCommand) { $0.skip(1) }
        bind(commands.previousTrackCommand) { $0.skip(($0.sync.library.queue?.position ?? 0) > 3 ? 0 : -1) }
        let center = NotificationCenter.default
        center.addObserver(forName: AVAudioSession.routeChangeNotification, object: session, queue: .main) {
            [weak self] note in
            guard note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt == AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue else { return }
            MainActor.assumeIsolated { self?.pause() }
        }
        center.addObserver(forName: AVAudioSession.interruptionNotification, object: session, queue: .main) {
            [weak self] note in
            let began = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt == AVAudioSession.InterruptionType.began.rawValue
            let options = AVAudioSession.InterruptionOptions(rawValue: note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0)
            MainActor.assumeIsolated {
                guard let self else { return }
                if began {
                    let playing = self.wantsPlayback
                    self.pause()
                    self.interrupted = playing
                } else if self.interrupted && options.contains(.shouldResume) {
                    self.resume()
                }
            }
        }
        center.addObserver(forName: AVPlayerItem.failedToPlayToEndTimeNotification, object: nil, queue: .main) {
            [weak self] _ in MainActor.assumeIsolated { self?.pause(); self?.failed = true }
        }
    }

    private func bind(_ command: MPRemoteCommand, _ action: @escaping @MainActor @Sendable (WatchPlayer) -> Void) {
        command.isEnabled = true
        // The system may ask on a queue of its own.
        command.addTarget { @Sendable [weak self] _ in
            Task { @MainActor in if let self { action(self) } }
            return .success
        }
    }

    func start(_ list: WatchList, shuffled: Bool = false, at index: Int = 0) {
        let songs = sync.library.playable(list)
        guard songs.indices.contains(index) else { return }
        finish()
        clear()
        sync.library.queue = .init(listID: list.id, account: list.account,
                                   songs: shuffled ? songs.shuffled() : songs, index: index)
        if sync.save(clean: true) { sync.sendReports() }
        resume()
    }

    func resume() {
        guard sync.library.queue != nil, !wantsPlayback else { return }
        if item?.status == .failed { clear() }
        failed = false
        interrupted = false
        wantsPlayback = true
        generation = UUID()
        let token = generation
        Task {
            do {
                try session.setCategory(.playback, mode: .default, policy: .longFormAudio)
                let active = try await session.activate()
                guard generation == token else { return }
                guard active, !session.currentRoute.outputs.isEmpty,
                      !session.currentRoute.outputs.contains(where: { $0.portType == .builtInSpeaker }) else {
                    pause()
                    failed = true
                    return
                }
                if item == nil, let queue = sync.library.queue {
                    append(queue.index)
                    item = player.currentItem
                    append(queue.index + 1)
                    if queue.position > 0 {
                        await player.seek(to: CMTime(seconds: queue.position, preferredTimescale: 1000),
                                          toleranceBefore: .zero, toleranceAfter: .zero)
                    }
                }
                guard generation == token else { return }
                player.play()
                metadata()
            } catch {
                if generation == token { pause(); failed = true }
            }
        }
    }

    func pause() {
        generation = UUID()
        wantsPlayback = false
        interrupted = false
        player.pause()
        finish()
        metadata()
        if sync.save() { sync.sendReports() }
    }

    private func clear() {
        generation = UUID()
        wantsPlayback = false
        interrupted = false
        item = nil
        player.pause()
        player.removeAllItems()
        info.nowPlayingInfo = nil
    }

    private func append(_ index: Int) {
        guard let queue = sync.library.queue, queue.songs.indices.contains(index),
              let url = sync.audio(queue.songs[index].id) else { return }
        player.insert(AVPlayerItem(url: url), after: player.items().last)
    }

    private func advanced() {
        guard let item, player.currentItem !== item else { return }
        finish()
        self.item = player.currentItem
        move(1)
        if let queue = sync.library.queue {
            append(queue.index + 1)
            metadata()
        } else { clear() }
    }

    private func skip(_ delta: Int) {
        finish()
        clear()
        move(delta)
        resume()
    }

    private func move(_ delta: Int) {
        guard let queue = sync.library.queue else { return }
        let next = max(0, queue.index + delta)
        sync.library.queue = queue.songs.indices.contains(next)
            ? WatchQueue(listID: queue.listID, account: queue.account, songs: queue.songs, index: next)
            : nil
        if sync.save(clean: true) { sync.sendReports() }
    }

    private func sample() {
        guard let item, var queue = sync.library.queue else { return }
        if item.status == .failed {
            wantsPlayback = false
            failed = true
            return
        }
        let position = item.currentTime().seconds
        guard position.isFinite, position >= 0 else { return }
        let delta = position - queue.position
        if delta > 0 && delta <= 4 {
            if queue.began == 0 { queue.began = Int64((Date().timeIntervalSince1970 - delta) * 1000) }
            queue.heard += delta
        }
        queue.position = position
        let duration = item.duration.seconds
        let learned = queue.duration == 0 && duration.isFinite && duration > 0
        if learned { queue.duration = duration }
        sync.library.queue = queue
        if learned { metadata() }
        if lastSave.duration(to: .now) >= .seconds(10) {
            sync.save()
            lastSave = .now
        }
    }

    private func finish() {
        sample()
        guard let queue = sync.library.queue, queue.began > 0, queue.duration > 0 else { return }
        sync.library.report(queue.account, queue.current.raw, began: queue.began,
                            heard: Int64(queue.heard * 1000), duration: Int64(queue.duration * 1000))
    }

    func heart() {
        guard var queue = sync.library.queue else { return }
        let raw = queue.current.raw
        let value = !queue.current.heart
        for index in queue.songs.indices where queue.songs[index].raw == raw { queue.songs[index].heart = value }
        sync.library.queue = queue
        sync.library.report(queue.account, raw, began: Int64(Date().timeIntervalSince1970 * 1000), heart: value)
        if sync.save() { sync.sendReports() }
    }

    private func metadata() {
        guard let queue = sync.library.queue else { return }
        var values: [String: Any] = [
            MPMediaItemPropertyTitle: queue.current.title,
            MPMediaItemPropertyArtist: queue.current.artist,
            MPNowPlayingInfoPropertyPlaybackRate: wantsPlayback ? 1 : 0,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: queue.position,
            MPNowPlayingInfoPropertyPlaybackQueueIndex: queue.index,
            MPNowPlayingInfoPropertyPlaybackQueueCount: queue.songs.count
        ]
        if queue.duration > 0 { values[MPMediaItemPropertyPlaybackDuration] = queue.duration }
        if let image = UIImage(contentsOfFile: sync.cover(queue.current.id).path) {
            values[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: image.size) { @Sendable _ in image }
        }
        info.nowPlayingInfo = values
    }
}
