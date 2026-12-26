import AVFoundation
import Foundation
import Testing
@testable import DulcetKit

@Suite struct ListenTogetherTests {
    private static let a = UUID(uuidString: "00000000-0000-0000-0000-00000000000A")!
    private static let b = UUID(uuidString: "00000000-0000-0000-0000-00000000000B")!
    private static let c = UUID(uuidString: "00000000-0000-0000-0000-00000000000C")!

    private func song(_ title: String, _ artist: String = "Ada", album: String? = "One", seconds: Double? = 200) -> DulcetListenEntry {
        DulcetListenEntry(id: UUID().uuidString, title: title, artists: [artist], album: album, seconds: seconds, songID: title, serverToken: "t")
    }

    private func track(_ title: String, _ artist: String = "Ada", album: String? = "One", seconds: Int? = 200) -> DulcetTrack {
        DulcetTrack(id: "\(title)-\(album ?? "")-\(seconds ?? 0)", title: title, artistNames: [artist], albumTitle: album,
                    duration: seconds.map { .seconds($0) }, artwork: DulcetArtwork(seed: title, palette: .indigoCoral))
    }

    /// Delivers every message to everyone else, in an order the seed decides, until nobody has more to say.
    private func settle(_ queues: inout [DulcetListenQueue], _ outbox: [(from: UUID, state: DulcetListenState)], seed: UInt64) {
        var random = seed, waiting = outbox.flatMap { m in queues.filter { $0.me != m.from }.map { (to: $0.me, state: m.state) } }, steps = 0
        while !waiting.isEmpty {
            steps += 1
            #expect(steps < 500, "the devices never agree")
            guard steps < 500 else { return }
            random = random &* 6364136223846793005 &+ 1442695040888963407
            let next = waiting.remove(at: Int((random >> 33) % UInt64(waiting.count)))
            let index = queues.firstIndex { $0.me == next.to }!
            if let reply = queues[index].receive(next.state) {
                waiting += queues.filter { $0.me != next.to }.map { (to: $0.me, state: reply) }
            }
        }
    }

    private func started(_ songs: [DulcetListenEntry], _ people: [UUID]) -> [DulcetListenQueue] {
        var queues = people.map { DulcetListenQueue(me: $0) }
        let first = queues[0].perform(.replace(songs, current: nil))!
        settle(&queues, [(people[0], first)], seed: 1)
        return queues
    }

    @Test(arguments: 1...40) func songsAddedAtTheSameMomentAllStayAndEveryoneAgrees(seed: Int) {
        var queues = started([song("1"), song("2")], [Self.a, Self.b, Self.c])
        let sent = queues.indices.map { i in (queues[i].me, queues[i].perform(.add([song("new \(i)")], after: queues[i].state.current))!) }
        settle(&queues, sent, seed: UInt64(seed))
        #expect(queues.allSatisfy { $0.state == queues[0].state })
        #expect(Set(queues[0].state.entries.map(\.title)) == ["1", "2", "new 0", "new 1", "new 2"])
    }

    @Test(arguments: 1...20) func twoPeopleSkippingTheSameSongSkipOne(seed: Int) {
        let songs = [song("1"), song("2"), song("3")]
        var queues = started(songs, [Self.a, Self.b])
        let sent = queues.indices.map { i in (queues[i].me, queues[i].perform(.go(leaving: 1, to: songs[1].id, playing: true, ended: false))!) }
        settle(&queues, sent, seed: UInt64(seed))
        #expect(queues.allSatisfy { $0.state.current == songs[1].id })
        let again = queues[0].perform(.go(leaving: 1, to: songs[1].id, playing: true, ended: false))
        #expect(again == nil)
    }

    @Test func olderInvitationsAndQueuesCannotStartANewGroup() throws {
        #if os(iOS) || os(macOS)
        #expect(LegacyListenActivity.activityIdentifier != DulcetListenActivity.activityIdentifier)
        #endif
        var receiver = DulcetListenQueue(me: Self.b)
        let data = try JSONEncoder().encode(started([song("Old")], [Self.a])[0].state)
        var old = try #require(JSONSerialization.jsonObject(with: data) as? [String: Any])
        old["format"] = 1
        let state = try JSONDecoder().decode(DulcetListenState.self, from: JSONSerialization.data(withJSONObject: old))
        _ = receiver.receive(state)
        #expect(receiver.state.turn == 0 && receiver.state.format != 1)
    }

    @Test func aLateListenerGetsTheWholeQueueFromOneMessage() {
        let songs = [song("1"), song("2")]
        let queues = started(songs, [Self.a, Self.b])
        var late = DulcetListenQueue(me: Self.c)
        let reply = late.receive(queues[1].state)
        #expect(reply == nil)
        #expect(late.state.entries == songs && late.state.current == songs[0].id)
        #expect(DulcetListenQueue.speaker(among: [Self.c, Self.a, Self.b]) == Self.a)
    }

    @Test func theSongThatIsPlayingCannotBeRemovedAndAnOldStateIsIgnored() {
        let songs = [song("1"), song("2")]
        var queue = started(songs, [Self.a])[0]
        let old = queue.state
        let playing = queue.perform(.remove([songs[0].id]))
        #expect(playing == nil)
        let removed = queue.perform(.remove([songs[1].id]))
        #expect(removed?.entries == [songs[0]])
        let reply = queue.receive(old)
        #expect(reply == nil && queue.state.entries == [songs[0]])
    }

    @MainActor @Test func editsAndJumpsUseOneTemporaryOrderAndLeaveTheInvitersQueueIntact() throws {
        let rows = (0..<300).map { DulcetListenRows.Row(id: String($0), track: track(String($0))) }
        let one = Player(rows: .init(rows: rows, current: "0", plays: true))
        let two = Player(rows: .init(rows: [], current: nil, plays: false))
        let host = DulcetListenLink(me: Self.a, player: one, token: "t", providerInstanceID: "p") { _ in [] }
        let guest = DulcetListenLink(me: Self.b, player: two, token: "t", providerInstanceID: "p") { _ in [] }
        _ = host.begin(hosts: true) { _ in }
        _ = guest.begin(hosts: false) { _ in }
        guest.receive(host.queue.state)
        #expect(one.starts == 0 && one.listenRows?.rows.count == 151)
        one.listenRows?.rows.append(rows[1])
        one.listenRows?.rows.remove(at: 1)
        host.moved(["1"])
        guest.receive(host.queue.state)
        #expect(two.listenRows?.rows.last?.id == "1")
        two.listenRows?.rows.remove(at: 1)
        guest.queueChanged(removing: ["2"])
        two.listenRows?.rows.append(.init(id: "extra", track: track("Extra")))
        guest.queueChanged(removing: [])
        host.receive(guest.queue.state)
        #expect(one.listenRows?.rows.last?.id == "extra")
        two.listenRows?.rows[1...].reverse()
        two.listenRows?.shuffled = true
        guest.shuffled()
        host.receive(guest.queue.state)
        #expect(one.listenRows?.rows.map(\.id) == two.listenRows?.rows.map(\.id))
        #expect(host.nextEntryID == "extra" && guest.nextEntryID == "extra")
        host.step(forward: true, plays: true)
        guest.receive(host.queue.state)
        #expect(one.listenRows?.current == "extra" && two.listenRows?.current == "extra")
        let jump = try #require(two.listenRows?.rows.last?.id)
        two.listenRows?.current = jump
        guest.pickedEntry()
        host.receive(guest.queue.state)
        guest.receive(host.queue.state)
        #expect(host.nextEntryID == "151" && guest.nextEntryID == "151")
        #expect(one.listenRows?.rows.map(\.id) == two.listenRows?.rows.map(\.id))
        guest.step(forward: true, plays: true)
        host.receive(guest.queue.state)
        #expect(one.listenRows?.current == "151" && two.listenRows?.current == "151")
        host.stop()
        guest.stop()
        #expect(one.listenRows?.rows == rows && one.listenRows?.current == "151")
        #expect(one.listenRows?.plays == true && one.listenRows?.shuffled == false)
    }

    @Test func aServerIsKnownWithinASessionAndNeverAcrossTwo() {
        let one = DulcetListenEntry.serverToken(serverIdentity: "server", session: Self.a)
        #expect(one == DulcetListenEntry.serverToken(serverIdentity: "server", session: Self.a))
        #expect(one != DulcetListenEntry.serverToken(serverIdentity: "server", session: Self.b))
        #expect(one != DulcetListenEntry.serverToken(serverIdentity: "other", session: Self.a))
        #expect(!one.contains("server") && DulcetListenEntry.serverToken(serverIdentity: "", session: Self.a).isEmpty)
    }

    @Test func matchesTheSameRecordingAndRefusesAnother() {
        let entry = song("Señorita (feat. Bo)", "Ada & Co")
        #expect(DulcetListenMatch.best(entry, in: [track("Senorita", "Ada and Co", album: "Hits", seconds: 203)]) != nil)
        #expect(DulcetListenMatch.best(song("Home"), in: [track("Home - 2011 Remaster", seconds: 201)]) != nil)
        #expect(DulcetListenMatch.best(song("Home"), in: [track("Home (Live)"), track("Home", "Bea"), track("Home", seconds: 260)]) == nil)
        #expect(DulcetListenMatch.best(song("Home", seconds: nil), in: [track("Home", album: "Two")]) == nil)
        #expect(DulcetListenMatch.best(song("Home"), in: [track("Home", album: "Two", seconds: 200), track("Home", seconds: 202)])?.albumTitle == "One")
        #expect(DulcetListenMatch.best(song("!!!"), in: [track("???")]) == nil)
        #expect(DulcetListenMatch.searchText(entry) == "Señorita Ada & Co")
    }

    /// Needs two devices to be seen, and a listener's own queue would be gone.
    @MainActor @Test func whoeverJoinsDuringASongTheyDoNotHaveGetsTheirOwnQueueSetAside() async throws {
        let player = Player(rows: DulcetListenRows(rows: [.init(id: "own", track: track("Mine"))], current: "own", plays: true))
        let here = track("Second")
        let link = DulcetListenLink(me: Self.b, player: player, token: "other", providerInstanceID: "p") { entry in
            entry.title == "Second" ? [here] : []
        }
        link.onSend = { _ in Issue.record("Shared the private queue") }
        _ = link.begin(hosts: false) { _ in }
        #expect(link.needsQueue)
        var others = DulcetListenQueue(me: Self.a)
        let first = song("First"), second = song("Second"), third = song("Third")
        let state1 = others.perform(.replace([first, second, third], current: first.id))
        link.receive(try #require(state1))
        for _ in 0..<4_000 where link.missing?.hasNext != true { try await Task.sleep(for: .milliseconds(5)) }
        #expect(!link.needsQueue && link.missing == .init(title: "First", hasNext: true))
        #expect(player.starts == 0 && player.own?.current == "own")
        let state2 = others.perform(.go(leaving: others.state.turn, to: second.id, playing: true, ended: true))
        link.receive(try #require(state2))
        for _ in 0..<4_000 where player.starts == 0 { try await Task.sleep(for: .milliseconds(5)) }
        #expect(player.starts == 1)
        #expect(link.missing == nil)
        let state3 = others.perform(.go(leaving: others.state.turn, to: third.id, playing: true, ended: false))
        link.receive(try #require(state3))
        for _ in 0..<4_000 where link.missing == nil { try await Task.sleep(for: .milliseconds(5)) }
        #expect(link.missing == .init(title: "Third", hasNext: false))
        #expect(player.starts == 1)
    }

    @MainActor @Test func aLinkCannotFollowAChangedAccountEvenOnTheSameServer() {
        let player = Player(rows: .init(rows: [], current: nil, plays: false))
        let link = DulcetListenLink(me: Self.a, player: player, token: "t", providerInstanceID: "p") { _ in [] }
        player.listenAccount = UUID()
        player.listenRows = .init(rows: [.init(id: "other", track: track("Private"))], current: "other", plays: false)
        link.startWithOwnQueue()
        link.receive(started([song("Together")], [Self.b])[0].state)
        #expect(link.queue.state.turn == 0 && !link.needsQueue)
        #expect(player.listenRows?.current == "other")
    }

    @MainActor @Test(arguments: [false, true]) func theInviterKeepsPlayingUnlessSomeoneReplacedTheList(replaced: Bool) {
        let rows = ["A", "B"].map { DulcetListenRows.Row(id: $0, track: track($0)) }
        let player = Player(rows: .init(rows: rows, current: "A", plays: true))
        let link = DulcetListenLink(me: Self.a, player: player, token: "t", providerInstanceID: "p") { _ in [] }
        _ = link.begin(hosts: true) { _ in }
        var other = DulcetListenQueue(me: Self.b)
        _ = other.receive(link.queue.state)
        link.receive(other.perform(.go(leaving: 1, to: "B", playing: true, ended: false))!)
        if replaced {
            let entry = DulcetListenEntry(id: "group", track("Together"), serverToken: "t")
            link.receive(other.perform(.replace([entry], current: nil))!)
            #expect(player.listenRows?.current != "B")
        }
        link.stop()
        #expect(player.listenRows?.current == "B" && player.listenRows?.plays == !replaced)
    }

    @MainActor @Test func competingJumpsPlayTheWinningEntryEvenOnTheSameTurn() {
        let rows = ["A", "B", "C"].map { DulcetListenRows.Row(id: $0, track: track($0)) }
        let player = Player(rows: .init(rows: rows, current: "A", plays: true))
        let link = DulcetListenLink(me: Self.a, player: player, token: "t", providerInstanceID: "p") { _ in [] }
        link.startWithOwnQueue()
        var other = DulcetListenQueue(me: Self.b)
        _ = other.receive(link.queue.state)
        player.listenRows?.current = "B"
        link.pickedEntry()
        #expect(link.queue.state.current == "B")
        link.receive(other.perform(.go(leaving: 1, to: "C", playing: true, ended: false))!)
        #expect(link.queue.state.turn == 2 && player.listenRows?.current == "C")
    }

#if os(iOS) || os(macOS)
    @MainActor @Test func takeoverReadsAfterTheSharedSongsAndNeverFromAnotherLibrary() throws {
        let (store, _, _, page) = listeningReader()
        let session = try #require(store.librarySession)
        let rows = (1...500).map { DulcetListenRows.Row(id: String($0), track: track(String($0))) }
        let tracks = rows.map(\.track)
        let player = Player(rows: .init(rows: rows, current: "1", plays: true))
        let host = DulcetListenLink(me: Self.a, player: player, token: "t", providerInstanceID: "p") { _ in [] }
        let feeder = store.queueFeeder
        host.feeder = feeder
        feeder.participate(true, hosts: true)
        feeder.begin(.myLibrary, named: "Mine", queued: tracks, in: session)
        host.startWithOwnQueue()
        #expect(host.queue.state.source?.feed == nil)
        feeder.begin(.songs(.songs), named: "Songs", queued: tracks,
                     endingAt: .init(passed: tracks.map(\.id.rawID), offset: 500), in: session)
        host.startWithOwnQueue()
        let data = try #require(host.queue.state.source?.feed)
        let guest = DulcetQueueFeeder()
        guest.participate(true, hosts: false)
        let last = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: tracks[150].id.rawID)
        guest.takeOver(data, songs: [last.rawID], in: session)
        guest.queueChanged(.init(songs: [last], playing: 0), in: session) { _, _ in }
        #expect(page()?.0.first == last.rawID && page()?.1 == 151)
    }

    @MainActor @Test(arguments: [false, true]) func leavingCancelsDiscoverPlayback(playlist: Bool) async throws {
        let (store, answer, plays, _) = listeningReader()
        let player = Player(rows: .init(rows: [], current: nil, plays: false))
        store.listenTogether = DulcetListening(player: player) { nil }
        store.listenTogether?.onParticipation?(true, false)
        let ref = DulcetDiscoverLibraryRef(providerInstanceId: "provider-reader", type: "song", id: "chosen")
        if playlist { store.playDiscoverSongs([ref], name: "List") } else { store.openDiscoverLibrary(ref) }
        await Task.yield()
        store.listenTogether?.onParticipation?(false, false)
        for _ in 0..<100 {
            if answer() {
                await store.discoverSongsPlaying?.value
                #expect(plays() == 0)
                return
            }
            try await Task.sleep(for: .milliseconds(5))
        }
        Issue.record("No song lookup")
    }

#endif

    @MainActor @Test func aGuestStationContinuesFromItsLatestPageWhenTheGuestLeaves() {
        let rows = [DulcetListenRows.Row(id: "a", track: track("A"))]
        let player = Player(rows: .init(rows: rows, current: "a", plays: true))
        let host = DulcetListenLink(me: Self.a, player: player, token: "t", providerInstanceID: "p") { _ in [] }
        _ = host.begin(hosts: true) { _ in }
        let other = Player(rows: .init(rows: [], current: nil, plays: false))
        let guest = DulcetListenLink(me: Self.b, player: other, token: "t", providerInstanceID: "p") { _ in [] }
        _ = guest.begin(hosts: false) { _ in }
        guest.receive(host.queue.state)
        func station(_ offset: Int) -> DulcetStationQueue {
            .init(source: "genre", id: "jazz", title: "Jazz", session: "order", nextOffset: offset)
        }
        other.listenRows = .init(rows: [.init(id: "b", track: track("B"))], current: "b", plays: true, station: station(1))
        guest.pickedQueue()
        host.receive(guest.queue.state)
        #expect(!host.supplies && guest.supplies)
        other.listenRows?.rows.append(.init(id: "c", track: track("C")))
        other.listenRows?.station = station(2)
        guest.queueChanged(removing: [])
        host.receive(guest.queue.state)
        host.participantsLeft([Self.b])
        #expect(host.supplies && host.nextEntryID == "c" && player.listenRows?.station == station(2))
        #expect(player.starts == 1)
    }

    @MainActor @Test func aCompletedListArrivesStoppedEvenIfThePlayerStillWantsSound() {
        let player = Player(rows: .init(rows: [.init(id: "a", track: track("A"))], current: "a", plays: true))
        let host = DulcetListenLink(me: Self.a, player: player, token: "t", providerInstanceID: "p") { _ in [] }
        host.startWithOwnQueue()
        #expect(host.songEnded(at: 200))
        let late = Player(rows: .init(rows: [], current: nil, plays: false))
        let guest = DulcetListenLink(me: Self.b, player: late, token: "t", providerInstanceID: "p") { _ in [] }
        guest.receive(host.stateForNewcomers)
        #expect(late.listenRows?.current == "a" && late.listenRows?.plays == false && late.starts == 0)
    }

    @MainActor @Test func aShortOrBrokenCopyDoesNotEndTheGroupsSong() {
        let rows = ["A", "B"].map { DulcetListenRows.Row(id: $0, track: track($0)) }
        let player = Player(rows: .init(rows: rows, current: "A", plays: true))
        let link = DulcetListenLink(me: Self.a, player: player, token: "t", providerInstanceID: "p") { _ in [] }
        link.startWithOwnQueue()
        link.onSend = { _ in Issue.record("Skipped for everyone") }
        link.songEnded(at: 30)
        #expect(link.waiting == .missing("A") && player.listenRows?.plays == false)
        var other = DulcetListenQueue(me: Self.b)
        _ = other.receive(link.queue.state)
        link.receive(other.perform(.go(leaving: 1, to: "B", playing: true, ended: true))!)
        #expect(player.listenRows?.current == "B" && link.waiting == nil)
        link.songFailed()
        #expect(link.queue.state.current == "B" && link.waiting == .missing("B"))
        link.onSend = nil
        let turn = link.queue.state.turn
        link.replay(plays: true)
        #expect(link.queue.state.turn == turn + 1 && link.waiting == nil && player.listenRows?.plays == true)
    }

    @MainActor @Test func addingWhileSittingOutKeepsThePlayingSongAndTheRestOfTheList() {
        let player = Player(rows: .init(rows: [], current: nil, plays: false))
        let link = DulcetListenLink(me: Self.b, player: player, token: "other", providerInstanceID: "p") { _ in [] }
        var host = started([song("A"), song("B")], [Self.a])[0]
        link.receive(host.state)
        link.onSend = { _ = host.receive($0) }
        #expect(link.add([track("Last")], next: false))
        #expect(link.add([track("Next")], next: true))
        #expect(host.state.entries.map(\.title) == ["A", "Next", "B", "Last"])
        #expect(host.state.turn == 1 && player.starts == 0)
    }

    @MainActor @Test func bothSkipButtonsCountTheMissingSong() async throws {
        let player = Player(rows: .init(rows: [], current: nil, plays: false))
        let link = DulcetListenLink(me: Self.b, player: player, token: "t", providerInstanceID: "p") { _ in [] }
        let songs = [DulcetListenEntry(id: "a", track("A"), serverToken: "t"), song("B"),
                     DulcetListenEntry(id: "c", track("C"), serverToken: "t")]
        link.receive(started(songs, [Self.a])[0].state)
        link.step(forward: true, plays: true)
        for _ in 0..<100 where link.missing == nil { try await Task.sleep(for: .milliseconds(5)) }
        #expect(link.missing?.title == "B" && link.queue.state.current == songs[1].id)
        link.step(forward: true, plays: false)
        #expect(player.listenRows?.current == "c" && player.listenRows?.plays == true)
        link.step(forward: false, plays: true)
        #expect(link.missing?.title == "B" && link.queue.state.current == songs[1].id)
    }

    @Test func simultaneousMovesKeepBothPairsInTheirChosenOrder() {
        let songs = ["Playing", "A", "B", "C", "D"].map { song($0) }
        var queues = started(songs, [Self.a, Self.b])
        let first = queues[0].perform(.move([songs[2].id], before: songs[1].id))!
        let second = queues[1].perform(.move([songs[4].id], before: songs[3].id))!
        settle(&queues, [(Self.a, first), (Self.b, second)], seed: 3)
        #expect(queues[0].state == queues[1].state)
        #expect(queues[0].state.upcoming.map(\.title) == ["B", "A", "D", "C"])
    }

    @MainActor private final class Player: DulcetListenPlaying {
        var listenAccount = UUID()
        var listenProvider: String? { "p" }
        var listenRows: DulcetListenRows?
        var own: DulcetListenRows?
        var starts = 0
        var listenPreparedName: String?
        func listenRefreshPreload() {}
        init(rows: DulcetListenRows) { listenRows = rows }
        func listenShow(_ rows: [DulcetListenRows.Row], at index: Int, original: [String]?, station: DulcetStationQueue?, supplies: Bool, start: Bool, plays: Bool) {
            if start { starts += 1 }
            let id = rows[index].id
            if own?.rows.contains(where: { $0.id == id }) == true { own?.current = id }
            listenRows = .init(rows: rows, current: id, plays: plays, shuffled: original != nil, station: station)
        }
        func listenTrackEnded(beforeAutoplay: Bool) {}
        func listenStepOut() { listenRows?.plays = false }
        func listenBegin(_ link: any DulcetListenObserving, hosts: Bool, connect: @escaping @Sendable (AVPlayerPlaybackCoordinator) -> Void) -> Bool {
            own = listenRows
            if !hosts { listenRows = nil }
            return true
        }
        func listenEnd() {
            let current = listenRows?.current
            let matches = own?.rows.contains { $0.id == current } == true
            let plays = matches && listenRows?.plays == true
            listenRows = own
            if matches { listenRows?.current = current }
            listenRows?.plays = plays
        }
        func listenCandidates(for text: String) async -> [DulcetTrack]? { [] }
    }
}
