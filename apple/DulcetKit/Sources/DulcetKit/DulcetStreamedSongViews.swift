import SwiftUI

/// The requests of the songs in a player, watched while the player is on screen: each one's
/// arrow, in the player and in Up Next, reads the same list Search and the Wishlist show.
@MainActor @Observable final class DulcetSongRequests {
    fileprivate(set) var model: DulcetDiscoverModel?
}

extension View {
    /// Watches the requests of `songs` that a streaming service plays; nothing is asked while there are none.
    func dulcetSongRequests(for songs: [DulcetTrack]) -> some View {
        modifier(DulcetSongRequestWatch(songs: songs.filter { $0.streamed?.isrc != nil }))
    }
}

private struct DulcetSongRequestWatch: ViewModifier {
    @Environment(\.scenePhase) private var scenePhase
    @Environment(DulcetPresentationStore.self) private var store
    let songs: [DulcetTrack]
    @State private var requests = DulcetSongRequests()

    func body(content: Content) -> some View {
        content
            .environment(requests)
            .task(id: !songs.isEmpty && scenePhase == .active ? store.librarySession?.account?.providerInstanceID : nil) {
                guard !songs.isEmpty, scenePhase == .active, let session = store.librarySession, let reader = session.songRequests else { return }
                let model = DulcetDiscoverModel(reader: reader, initialPublication: session.discoverPublication)
                model.open()
                requests.model = model
                reader.openWishlist()
                defer {
                    model.close()
                    reader.closeWishlist()
                    if requests.model === model { requests.model = nil }
                }
                reader.refreshWishlist(.init())
                while scenePhase == .active, (try? await Task.sleep(for: .seconds(30))) != nil {
                    // A request changes by itself until its music is there, also after it once said there is none.
                    if model.publication?.wishes.contains(where: { !$0.isRefused && $0.wish?.state != "fulfilled" }) == true {
                        reader.refreshWishlist(.init())
                    }
                }
            }
    }
}

/// Where a song of the library has its heart: asks the server's owner for this one, and then shows
/// what became of it. [otherwise] where the server takes no requests or the service names no recording.
struct DulcetStreamedSongRequest<Otherwise: View>: View {
    @Environment(DulcetSongRequests.self) private var requests: DulcetSongRequests?
    let track: DulcetTrack
    var identifier = "dulcet.now-playing.request"
    @ViewBuilder var otherwise: () -> Otherwise

    var body: some View {
        if let isrc = track.streamed?.isrc, let model = requests?.model, model.publication?.access.requestsAvailable == true {
            DulcetRequestButton(
                item: .song(isrc: isrc, title: track.title, artist: track.artistNames.first), model: model,
                source: .init(type: "api"), identifiers: (identifier, identifier + ".asked")
            )
        } else {
            otherwise()
        }
    }
}

extension DulcetStreamedSongRequest where Otherwise == EmptyView {
    init(track: DulcetTrack, identifier: String = "dulcet.now-playing.request") {
        self.init(track: track, identifier: identifier) { EmptyView() }
    }
}

/// The service a song is played from, between the player's times.
struct DulcetStreamedSongMark: View {
    let song: DulcetStreamedSong

    var body: some View {
        Label(song.serviceName, systemImage: "music.note")
            .labelStyle(.titleAndIcon)
            .font(.caption.weight(.semibold))
            .lineLimit(1)
            .fixedSize()
            .dulcetForeground(.primaryTextOnWindow)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(song.serviceName)
            .accessibilityIdentifier("dulcet.now-playing.service")
    }
}
