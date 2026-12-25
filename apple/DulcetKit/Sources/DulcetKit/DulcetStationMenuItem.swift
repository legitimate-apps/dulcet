#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// Create Station (spec §18.5), from an artist or a song.
struct DulcetCreateStationMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    let seed: DulcetProviderItemID
    let title: String
    let kind: DulcetReaderItemKind
    /// The song itself, which opens its station.
    var song: DulcetTrack?
    @State private var unavailable = false
    @State private var generation = 0

    private var identifier: String {
        kind == .artist ? "dulcet.artist.createStation" : "dulcet.track.createStation"
    }

    init(seed: DulcetProviderItemID, title: String, kind: DulcetReaderItemKind) {
        self.seed = seed
        self.title = title
        self.kind = kind
    }

    init(song: DulcetTrack) {
        self.init(seed: song.id, title: song.title, kind: .track)
        self.song = song
    }

    var body: some View {
        Group {
            if !unavailable {
                Button(DulcetStrings.createStation, systemImage: "dot.radiowaves.left.and.right") {
                    store.playStation(seed: seed, title: title, kind: kind, song: song)
                }
                .accessibilityIdentifier(identifier)
            }
        }
        .onAppear(perform: load)
        .onChange(of: seed) { _, _ in
            unavailable = false
            load()
        }
        .onChange(of: store.librarySession?.readerGeneration) { _, _ in
            unavailable = false
            load()
        }
        .onDisappear { generation += 1 }
    }

    private func load() {
        // An artist always has a station; only a list of similar songs may turn out empty.
        guard !unavailable, store.stationArtist(seed: seed, kind: kind, song: song) == nil else { return }
        generation += 1
        let requested = generation
        DulcetUIProofMarkers.record("station-load")
        store.resolveStation(seed: seed) { result, answeredLive in
            guard requested == generation else { return }
            DulcetUIProofMarkers.record("station-loaded:\(result.count)")
            if answeredLive && result.isEmpty { unavailable = true }
        }
    }
}
#endif
