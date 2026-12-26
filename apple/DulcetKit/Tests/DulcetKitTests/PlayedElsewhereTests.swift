import Foundation
import Testing
@testable import DulcetKit

struct PlayedElsewhereTests {
    private let now = Date(timeIntervalSince1970: 1_798_000_000)
    private func song(_ id: UInt64, _ artist: String, _ title: String = "", plays: Int, last: Double, added: Double) -> DulcetPlayedElsewhere.Song {
        .init(id: id, artist: artist, title: title, plays: plays, lastPlayed: now.addingTimeInterval(-last * 86_400), added: now.addingTimeInterval(-added * 86_400))
    }

    @Test("What somebody plays these days counts, not old favourites and not a song heard once")
    func counting() {
        var played = DulcetPlayedElsewhere()
        var library = [song(1, "Now feat. Guest", "Theirs", plays: 9, last: 2, added: 60), song(2, "Then", plays: 400, last: 900, added: 3000),
                       song(3, "Once", "Only Once", plays: 1, last: 1, added: 1), song(4, "Old but Played", plays: 100, last: 2, added: 3000)]
        played.look(at: library, now: now)
        var artists = played.artists(of: library)
        #expect(Set(artists.keys) == ["Now", "Old but Played"])
        #expect(played.loved(of: library).map(\.title) == ["Theirs"])
        #expect(played.loved(of: library).first?.artist == "Now")
        // A hundred plays over eight years say less than nine this month.
        #expect(artists["Now"]! > artists["Old but Played"]!)

        // Three months on, only what was played since adds to it.
        let later = now.addingTimeInterval(90 * 86_400)
        library[1] = .init(id: 2, artist: "Then", plays: 404, lastPlayed: later, added: library[1].added)
        library[2] = .init(id: 3, artist: "Once feat. Somebody", plays: 5, lastPlayed: later, added: library[2].added)
        played.look(at: library, now: later)
        artists = played.artists(of: library)
        #expect(abs(artists["Then"]! - 2) < 0.01)
        #expect(abs(artists["Once"]! - 2) < 0.01)
        #expect(artists["Now"]! < 1.6)
    }
}
