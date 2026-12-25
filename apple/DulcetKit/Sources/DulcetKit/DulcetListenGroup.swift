import AVFoundation
import os

/// The engine's side of a listening session: the coordinator's delegate, and whether this device has
/// stepped out for a moment. Used on the engine's queue; the coordinator asks for names on its own.
final class ListenGroup: NSObject, AVPlayerPlaybackCoordinatorDelegate, @unchecked Sendable {
    static let nameKey = "shared"

    private let connect: @Sendable (AVPlayerPlaybackCoordinator) -> Void
    private var suspension: AVCoordinatedPlaybackSuspension?
    private var waitsForPlay = false
    /// The song that was playing before the session, which was opened without a shared name.
    private let opened = OSAllocatedUnfairLock<(item: ObjectIdentifier, name: String)?>(initialState: nil)

    init(connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) { self.connect = connect }

    func join(_ player: AVPlayer, currentName: String? = nil) {
        if let item = player.currentItem, let currentName {
            let id = ObjectIdentifier(item)
            opened.withLock { $0 = (id, currentName) }
        }
        suspension = nil
        waitsForPlay = false
        player.playbackCoordinator.delegate = self
        connect(player.playbackCoordinator)
    }

    /// Without this the others wait about five seconds for a device that has no song to play.
    /// `untilPlay`: only this listener's own Play brings the sound back, not the next song.
    func stepOut(_ player: AVPlayer, untilPlay: Bool) {
        waitsForPlay = waitsForPlay || untilPlay
        guard suspension == nil else { return }
        suspension = player.playbackCoordinator.beginSuspension(for: .coordinatedPlaybackNotPossible)
    }

    func stepBackIn(byPlay: Bool = true) {
        guard byPlay || !waitsForPlay else { return }
        waitsForPlay = false
        suspension?.end()
        suspension = nil
    }

    /// Two devices read the same song from two addresses, so each item carries the name they share.
    func playbackCoordinator(_ coordinator: AVPlayerPlaybackCoordinator, identifierFor playerItem: AVPlayerItem) -> String {
        let id = ObjectIdentifier(playerItem)
        if let name = opened.withLock({ $0?.item == id ? $0?.name : nil }) { return name }
        guard let url = (playerItem.asset as? AVURLAsset)?.url,
              let name = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first(where: { $0.name == Self.nameKey })?.value
        else { return UUID().uuidString }
        return name
    }
}
