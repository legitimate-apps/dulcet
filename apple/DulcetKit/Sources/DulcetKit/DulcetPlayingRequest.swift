import Foundation
import Observation

/// The request of the song that plays, where no view of ours is on screen to watch it: in the car, and for Siri.
/// It reads and writes the same list as the arrow in the player, Search and the Wishlist.
@MainActor @Observable public final class DulcetPlayingRequest {
    public enum State: Sendable { case open, asked, here, unavailable, failed }
    private struct Song: Equatable { let account: String; let item: DulcetDiscoverItem }

    private weak var store: DulcetPresentationStore?
    private var song: Song?
    private var model: DulcetDiscoverModel?
    @ObservationIgnored private var watch: Task<Void, Never>?

    public init(store: DulcetPresentationStore) { self.store = store }

    /// Takes up the song that plays now; to be called whenever that may have changed. Nothing is asked for a song of the library.
    public func follow() {
        let now = playing()
        guard now != song else { return }
        let isSameAccount = now != nil && now?.account == song?.account
        song = now
        model?.mutationError = nil // It was about the song before.
        guard !isSameAccount else { return }
        end()
        guard now != nil, let session = store?.librarySession, let reader = session.songRequests else { return }
        let model = DulcetDiscoverModel(reader: reader, initialPublication: session.discoverPublication)
        model.open()
        self.model = model
        watch = Task { [weak self, weak model] in
            repeat {
                // A request changes by itself until its music is there.
                if self?.state == .asked || model?.publication == nil || self?.hasRead == false { self?.hasRead = true; model?.reader.refreshWishlist(.init()) }
            } while (try? await Task.sleep(for: .seconds(30))) != nil
        }
    }
    @ObservationIgnored private var hasRead = false

    public func end() {
        watch?.cancel(); watch = nil
        model?.close(); model = nil
        hasRead = false
    }

    /// nil where there is nothing to ask for: a song of the library, or a server that takes no requests.
    public var state: State? {
        guard let item = song?.item, let model, model.publication?.access.requestsAvailable == true else { return nil }
        let row = model.row(for: item)
        if let row, !row.isRefused {
            return switch row.wish?.state {
            case "fulfilled": .here
            case "unavailable": .unavailable
            default: .asked
            }
        }
        guard model.publication?.access.canAddWish == true else { return nil }
        return row?.isRefused == true || model.mutationError != nil ? .failed : .open
    }

    public func ask() {
        guard state == .open || state == .failed, let item = song?.item, let model else { return }
        model.add(item, source: .init(type: "api"))
    }

    private func playing() -> Song? {
        guard let account = store?.librarySession?.account?.providerInstanceID, let track = store?.snapshot.nowPlaying?.current,
              track.id.providerInstanceID == account, let isrc = track.streamed?.isrc else { return nil }
        return Song(account: account, item: .song(isrc: isrc, title: track.title, artist: track.artistNames.first))
    }
}

#if os(iOS)
import UIKit

/// The player's request arrow as a picture for the car, which draws its buttons itself.
public enum DulcetRequestSymbol {
    public static func image(isAsked: Bool) -> UIImage {
        UIGraphicsImageRenderer(size: DulcetRequestMark.box).image { _ in
            UIColor.black.set()
            let arrow = UIBezierPath(cgPath: DulcetRequestMark.arrow.cgPath)
            if !isAsked { arrow.append(UIBezierPath(cgPath: DulcetRequestMark.line.cgPath)) }
            arrow.lineWidth = DulcetRequestMark.lineWidth; arrow.lineCapStyle = .round; arrow.lineJoinStyle = .round
            arrow.stroke()
            if isAsked { DulcetRequestMark.dots.forEach { UIBezierPath(cgPath: $0.cgPath).fill() } }
        }.withRenderingMode(.alwaysTemplate)
    }
}
#endif
