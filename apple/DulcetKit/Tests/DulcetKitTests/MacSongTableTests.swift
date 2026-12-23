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
}
#endif
