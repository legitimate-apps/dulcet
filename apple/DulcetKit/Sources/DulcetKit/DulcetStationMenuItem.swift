#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

struct DulcetCreateStationMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    let seed: DulcetProviderItemID
    let title: String
    let kind: DulcetReaderItemKind
    @State private var unavailable = false
    @State private var generation = 0

    private var identifier: String {
        kind == .artist ? "dulcet.artist.createStation" : "dulcet.track.createStation"
    }

    var body: some View {
        Group {
            if !unavailable {
                Button(DulcetStrings.createStation, systemImage: "dot.radiowaves.left.and.right") {
                    store.playStation(seed: seed, title: title, kind: kind)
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
        guard !unavailable else { return }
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
