import Testing
@testable import DulcetKit

// Playlists in My Library and in the Server Library (spec §29.9): what stands under a playlist's name in each,
// and what a person may do with one. The lists themselves are the core's (PlaylistLibrariesTest).

private func playlist(_ rawID: String = "p1", songs: Int? = 42, owner: String = "sam", pending: Bool = false,
                      standing: DulcetPlaylistStanding? = nil, editable: Bool = false) -> DulcetReaderItem {
    DulcetReaderItem(kind: "playlist", providerInstanceID: "server", rawID: rawID, title: "Dinner", artistName: nil, artistRawID: nil,
                     albumTitle: nil, albumRawID: nil, year: nil, genre: nil, durationMilliseconds: nil, songCount: songs,
                     albumCount: nil, discNumber: nil, trackNumber: nil, sourceContainer: nil, artworkKey: nil, owner: owner,
                     favourite: nil, rating: nil, playCount: nil, playability: nil, detailComplete: false, metadataMissing: false,
                     editable: editable, pendingChanges: pending, standing: standing)!
}

private let theirs = DulcetPlaylistStanding(ownerName: "Sam", inMyLibrary: false, inServerLibrary: true, isKeepable: true)
private let mine = DulcetPlaylistStanding(ownerName: "Alex", isOwn: true, inServerLibrary: true, mayPublish: true, mayDelete: true)

@Test func aPlaylistSaysWhoMadeItWhereThatIsNews() {
    #expect(DulcetPlaylistPresentation.line(for: playlist(standing: theirs), in: .server) == "Sam · 42 songs")
    #expect(DulcetPlaylistPresentation.line(for: playlist(standing: theirs), in: .myLibrary) == "Sam · 42 songs")
    #expect(DulcetPlaylistPresentation.line(for: playlist(standing: mine), in: .server) == "Alex · 42 songs")
    #expect(DulcetPlaylistPresentation.line(for: playlist(standing: mine), in: .myLibrary) == "42 songs")
    // A server that gives no name for people has the account's.
    #expect(DulcetPlaylistPresentation.line(for: playlist(standing: .init()), in: .server) == "sam · 42 songs")
    #expect(DulcetPlaylistPresentation.line(for: playlist(songs: nil, pending: true, standing: mine), in: .myLibrary)
        == DulcetStrings.playlistChangesPending)
    // One's own on the server is never "By Alex" to its maker, also when only an administrator may change it.
    #expect(DulcetPlaylistPresentation.status(of: playlist(standing: mine)) == nil)
    #expect(DulcetPlaylistPresentation.status(of: playlist(standing: theirs)) == DulcetStrings.playlistOwnedBy("Sam"))
}

@Test func onlySomebodyElsesPlaylistIsKeptAndOnlyAPersonsOwnIsChanged() {
    #expect(playlist(standing: theirs).keepTarget != nil)
    #expect(playlist(standing: mine).keepTarget == nil)
    // A server with one list says only whether a playlist can be edited, and that decides all of it.
    #expect(playlist(editable: true).standing == DulcetPlaylistStanding(isOwn: true, mayRename: true, mayDelete: true))
}
