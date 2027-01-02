#if os(macOS)
import Foundation
import Testing
@testable import DulcetKit

@MainActor
struct MacSongTableTests {
    /// The arrow is drawn from the order the reader says the rows are in, so a heading's name for a
    /// sort and the reader's must be the same both ways.
    @Test func aHeadingShowsTheOrderItAskedFor() throws {
        var asked: Set<String> = []
        for column in DulcetMacSongColumn.allCases {
            let first = column.descriptor
            let reversed = try #require(first.reversedSortDescriptor as? NSSortDescriptor)
            for descriptor in [first, reversed] {
                let sort = try #require(DulcetMacSongColumn.sort(for: descriptor))
                let shown = try #require(DulcetMacSongColumn.descriptor(for: sort))
                #expect(shown.key == column.rawValue && shown.ascending == descriptor.ascending)
                asked.insert(sort)
            }
        }
        #expect(asked.count == DulcetMacSongColumn.allCases.count * 2)
        #expect(DulcetMacSongColumn.sort(for: DulcetMacSongColumn.plays.descriptor) == "mostPlayed", "the most played first")
        #expect(DulcetMacSongColumn.descriptor(for: "releaseDate") == nil, "no heading stands for it")
        #expect(DulcetMacSongColumn.descriptor(for: "server") == nil)
    }

    @Test func aSongIsFoundByEveryWordInAnyNameItsRowShows() {
        let songs = [song("1", "Déjà Vu", "Beyoncé", "B'Day"), song("2", "Halo", "Beyoncé", "I Am..."), song("3", "Vudu", nil, nil)]
        let found = { (typed: String) in DulcetMacTypedWords(typed).find(in: songs).map(\.id.rawID) }
        #expect(found("  ") == ["1", "2", "3"], "nothing typed hides nothing")
        #expect(found("VU") == ["1", "3"])
        #expect(found("beyonce vu") == ["1"], "one word in the title, one in the artist")
        #expect(found("halo day").isEmpty)
    }

    @Test func playFindsTheChosenSongInTheRowsNowShowing() {
        let a = song("a", "First", nil, nil), b = song("b", "Second", nil, nil)
        let selected = [a, b][1].id
        #expect([b, a].row(of: selected, firstRow: 20) == 20)
        #expect([b].row(of: selected, firstRow: 0) == 0)
        #expect([a].row(of: selected, firstRow: 0) == nil)
    }

    private func song(_ raw: String, _ title: String, _ artist: String?, _ album: String?) -> DulcetReaderItem {
        DulcetReaderItem(kind: "track", providerInstanceID: "server", rawID: raw, title: title, artistName: artist, artistRawID: nil,
                         albumTitle: album, albumRawID: nil, year: nil, genre: nil,
                         durationMilliseconds: nil, songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil,
                         sourceContainer: nil, artworkKey: nil, owner: nil, favourite: nil, rating: nil, playCount: nil,
                         playability: nil, detailComplete: true, metadataMissing: false, local: false)!
    }
}
#endif
