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

private extension DulcetNowPlaying {
    /// The same queue position with the fields a playing track's publications move besides the
    /// time: the decoded duration, seekability and phase.
    func republished(
        current: DulcetTrack? = nil,
        source newSource: DulcetPlaybackSource? = nil,
        isPlaying newIsPlaying: Bool? = nil,
        duration: Duration? = nil,
        seekability: DulcetPlaybackSeekability? = nil,
        phase: DulcetPlaybackPresentationPhase? = nil
    ) -> DulcetNowPlaying {
        DulcetNowPlaying(
            sessionID: sessionID, current: current ?? self.current, queue: queue, currentIndex: currentIndex,
            sourceDisplayName: sourceDisplayName, source: newSource ?? source, elapsed: elapsed,
            decodedDuration: duration ?? self.duration, isPlaying: newIsPlaying ?? isPlaying, outputName: outputName,
            volume: volume, audioFormat: audioFormat, phase: phase ?? self.phase,
            seekability: seekability ?? self.seekability, progressBegan: progressBegan,
            repeatMode: repeatMode, shuffleEnabled: shuffleEnabled, canGoNext: canGoNext,
            canGoPrevious: canGoPrevious, queueEntries: queueEntries, currentEntryIndex: currentEntryIndex,
            autoplayActive: autoplayActive, sleepTimer: sleepTimer
        )
    }
}

// A listing's row asks the store only whether its track is the current one. Playback publishes
// more than ticks while a song plays -- a new duration estimate, a seekability or phase change, a
// republish -- and none of those may draw every row again; moving to another track must.
@Test @MainActor
func aTrackRowHearsOnlyAChangeOfCurrentTrack() throws {
    let source = TickingSource()
    let store = DulcetPresentationStore(source: source)
    let playing = try #require(store.snapshot.nowPlaying)
    let other = try #require(playing.queue.first { $0.id != playing.current.id })
    let duration = (playing.duration ?? .seconds(200)) + .milliseconds(1_250)

    let publications: [(String, (inout DulcetSnapshot) -> Void)] = [
        ("tick", { $0.nowPlaying?.elapsed += .milliseconds(500) }),
        ("duration", { $0.nowPlaying = $0.nowPlaying?.republished(duration: duration) }),
        ("seekability", { $0.nowPlaying = $0.nowPlaying?.republished(seekability: .unknown) }),
        ("phase", { $0.nowPlaying = $0.nowPlaying?.republished(phase: .buffering) }),
        ("identical", { _ in }),
    ]
    for (name, change) in publications {
        let currentRow = observing { store.isNowPlaying(playing.current) }
        let otherRow = observing { store.isNowPlaying(other) }
        let songButton = observing { store.playsTarget(.song(playing.current.id)) }
        let albumButton = observing { store.playsTarget(.collection(.album, other.id)) }
        let snapshotReader = observing { store.snapshot }
        source.publish(change)
        #expect(!currentRow.raised && !otherRow.raised, "a \(name) publication must not draw the rows again")
        #expect(!songButton.raised && !albumButton.raised, "a \(name) publication must not redraw Play buttons")
        if name != "tick" {
            #expect(snapshotReader.raised, "a \(name) publication still reaches the snapshot's readers")
        }
    }
    #expect(store.isNowPlaying(playing.current))

    let currentRow = observing { store.isNowPlaying(playing.current) }
    let otherRow = observing { store.isNowPlaying(other) }
    source.publish { $0.nowPlaying = $0.nowPlaying?.republished(current: other) }
    #expect(currentRow.raised && otherRow.raised, "a new current track redraws the rows that mark it")
    #expect(store.isNowPlaying(other))
    #expect(!store.isNowPlaying(playing.current))
}

@Test @MainActor
func albumPlayFollowsThePlayingCollectionAcrossTracksAndPause() throws {
    let source = TickingSource()
    let store = DulcetPresentationStore(source: source)
    let playing = try #require(store.snapshot.nowPlaying)
    let other = try #require(playing.queue.first { $0.id != playing.current.id })
    let albumID = DulcetProviderItemID(providerInstanceID: playing.current.id.providerInstanceID, rawID: "album")
    let album = DulcetPlayTarget.collection(.album, albumID)
    source.publish { $0.nowPlaying = playing.republished(source: .init(kind: .album, id: albumID), isPlaying: true) }
    #expect(store.playsTarget(album))

    let albumButton = observing { store.playsTarget(album) }
    let songButton = observing { store.playsTarget(.song(playing.current.id)) }
    source.publish { $0.nowPlaying = $0.nowPlaying?.republished(current: other) }
    #expect(songButton.raised && !albumButton.raised)
    #expect(store.playsTarget(album) && store.playsTarget(.song(other.id)))

    source.publish { $0.nowPlaying = $0.nowPlaying?.republished(isPlaying: false) }
    #expect(albumButton.raised)
    #expect(!store.playsTarget(album) && !store.playsTarget(.song(other.id)))
}
