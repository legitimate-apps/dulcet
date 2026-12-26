import Foundation
import Testing
@testable import DulcetKit

struct WatchLibraryTests {
    let account = WatchAccount(provider: "one")
    let first = WatchSong(id: UUID(), raw: "a", title: "A", artist: "", heart: false)
    let second = WatchSong(id: UUID(), raw: "b", title: "B", artist: "", heart: false)

    private func file(_ song: WatchSong) -> WatchFile {
        .init(id: song.id, bytes: 100, suffix: "mp3")
    }

    @Test func interruptedReplacementSurvivesRestartAndProtectsPlayingCopy() throws {
        var library = WatchLibrary()
        var list = WatchList(account: account, kind: .playlist, raw: "run", title: "Run", songs: [first])
        library.replace(with: .init(accounts: [account], lists: [list]))
        #expect(library.receipt.sizes == [0])
        library.files[first.id] = file(first)
        library.reconcile()
        library.queue = .init(listID: list.id, account: account, songs: [first], index: 0)
        list.songs = [second, second]
        library.replace(with: .init(accounts: [account], lists: [list]))
        library = try JSONDecoder().decode(WatchLibrary.self, from: JSONEncoder().encode(library))
        #expect(library.playable(list) == [first])
        library.files[second.id] = file(second)
        library.reconcile()
        #expect(library.playable(list) == [second, second])
        #expect(library.files.count == 2)
        library.queue = nil
        library.reconcile()
        #expect(library.files == [second.id: file(second)])
    }

    @Test func signOutRetiresMusicAndReportsEvenIfTheAddressReturns() {
        var library = WatchLibrary()
        let list = WatchList(account: account, kind: .album, raw: "a", title: "A", songs: [first])
        library.files[first.id] = file(first)
        library.replace(with: .init(accounts: [account], lists: [list]))
        library.queue = .init(listID: list.id, account: account, songs: [first], index: 0)
        library.report(account, first.raw, began: 1, heart: true)
        library.replace(with: .init(accounts: [WatchAccount(provider: account.provider)]))
        #expect(library.queue == nil)
        #expect(library.files.isEmpty && library.complete.isEmpty && library.pending.isEmpty)
    }
}
