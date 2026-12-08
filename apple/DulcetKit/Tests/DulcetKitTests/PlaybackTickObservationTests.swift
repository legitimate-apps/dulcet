import Foundation
import Observation
import Testing
@testable import DulcetKit

// A playback tick moves only the elapsed time. It must reach the views that draw the time and
// leave every other reader of the snapshot alone, or each tick re-evaluates the whole app.

@MainActor
private final class TickingSource: DulcetDataSource {
    private var handler: (@MainActor (DulcetSnapshot) -> Void)?
    private(set) var currentSnapshot = DulcetDeterministicDataSource(initialState: .nowPlaying).currentSnapshot

    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void) { self.handler = handler }
    func send(_ action: DulcetPresentationAction) {}

    func publish(_ change: (inout DulcetSnapshot) -> Void) {
        change(&currentSnapshot)
        handler?(currentSnapshot)
    }
}

@MainActor
private final class Flag: @unchecked Sendable { var raised = false }

@MainActor
private func observing<T>(_ read: @escaping @MainActor () -> T) -> Flag {
    let flag = Flag()
    withObservationTracking { _ = read() } onChange: { MainActor.assumeIsolated { flag.raised = true } }
    return flag
}

@Test @MainActor
func aPlaybackTickReachesOnlyTheLiveTimeNotTheSnapshot() throws {
    let source = TickingSource()
    let store = DulcetPresentationStore(source: source)
    let before = try #require(store.snapshot.nowPlaying?.elapsed)
    let later = before + .seconds(3)

    let snapshotReader = observing { store.snapshot }
    let timeReader = observing { store.playbackElapsed }
    source.publish { $0.nowPlaying?.elapsed = later }

    #expect(!snapshotReader.raised, "a tick must not invalidate views that read the snapshot")
    #expect(timeReader.raised, "a tick must reach the views that draw the time")
    #expect(store.playbackElapsed == later)
    #expect(store.snapshot.nowPlaying?.elapsed == later, "an action reads the live position")
#if os(macOS) || os(iOS)
    let seek = DulcetPlaybackMenuState(nowPlaying: store.snapshot.nowPlaying).action(for: .seekBackward)
    #expect(seek == .seek(later - DulcetPlaybackMenuState.seekInterval), "seek back counts from the live position")
#endif

    // Anything else changing is a structural publication, observed as before.
    let structuralReader = observing { store.snapshot }
    source.publish { $0.nowPlaying?.elapsed = later + .seconds(1); $0.accountForm = DulcetAccountConnectRequest(serverURL: "https://other.example.invalid", username: "someone-else", password: "", allowLocalHTTP: false) }
    #expect(structuralReader.raised)
}
