#if os(macOS)
import Foundation
import Testing
@testable import DulcetKit

private func freshDefaults(_ name: String) throws -> UserDefaults {
    let defaults = try #require(UserDefaults(suiteName: name))
    defaults.removePersistentDomain(forName: name)
    return defaults
}

@MainActor
@Suite(.serialized)
struct MacPlayerBarTests {
    @Test func theVolumeLeftIsInForceBeforeTheFirstSong() throws {
        let defaults = try freshDefaults("MacPlayerVolume")
        defer { defaults.removePersistentDomain(forName: "MacPlayerVolume") }
        let volume = DulcetMacPlayerVolume()
        volume.remember(in: defaults)
        #expect(volume.level == 1, "a new Mac plays at full volume")
        volume.set(0.5)

        let next = DulcetMacPlayerVolume()
        next.remember(in: defaults)
        var gains: [Double] = []
        next.apply = { gains.append($0) }
        #expect(next.level == 0.5)
        #expect(gains == [0.25], "the player hears of it when it connects, not at the next change")
    }

    @Test func theVolumeStaysBetweenSilentAndFull() {
        let volume = DulcetMacPlayerVolume()
        var gain = -1.0
        volume.apply = { gain = $0 }
        for _ in 0..<40 { volume.lower() }
        #expect(volume.level == 0 && gain == 0)
        for _ in 0..<40 { volume.raise() }
        #expect(volume.level == 1 && gain == 1)
        volume.set(.nan)
        #expect(volume.level == 1)
    }

    @Test func thePanelLeftOpenIsKeptOneAtATime() throws {
        let defaults = try freshDefaults("MacSidePanel")
        defer { defaults.removePersistentDomain(forName: "MacSidePanel") }
        let store = DulcetPresentationStore(source: DulcetDeterministicDataSource(initialState: .nowPlaying))
        store.sidebarMemory = DulcetMacSidebarMemory(defaults: defaults)
        store.toggleSidePanel(.lyrics)
        store.toggleSidePanel(.queue)
        #expect(store.sidePanel == .queue)
        #expect(DulcetMacSidebarMemory(defaults: defaults).sidePanel == .queue)
        store.toggleSidePanel(.queue)
        #expect(store.sidePanel == nil)
        #expect(DulcetMacSidebarMemory(defaults: defaults).sidePanel == nil)
    }
}
#endif
