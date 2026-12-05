#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

struct DulcetCreateStationMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    let seed: DulcetProviderItemID
    let title: String
    let kind: DulcetReaderItemKind
    @State private var tracks: [DulcetTrack] = []
    @State private var generation = 0

    private var identifier: String {
        kind == .artist ? "dulcet.artist.createStation" : "dulcet.track.createStation"
    }

    var body: some View {
        Group {
            if !tracks.isEmpty {
                Button(DulcetStrings.createStation, systemImage: "dot.radiowaves.left.and.right") {
                    store.playStation(seed: seed, title: title, kind: kind)
                }
                .accessibilityIdentifier(identifier)
            }
        }
        .onAppear(perform: load)
        .onChange(of: seed) { _, _ in load() }
        .onChange(of: store.librarySession?.readerGeneration) { _, _ in load() }
        .onDisappear {
            generation += 1
            tracks = []
        }
    }

    private func load() {
        generation += 1
        let requested = generation
        tracks = []
        store.resolveStation(seed: seed) { result in
            guard requested == generation else { return }
            tracks = result
        }
    }
}
#endif
