import Testing
@testable import DulcetKit

// Playlists in My Library and in the Server Library (spec §29.9): which list a page opens, what stands
// under a playlist's name in each, and what a person may do with one. The lists themselves are the core's
// (PlaylistLibrariesTest).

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

@Test func eachLibrarysListOfPlaylistsHasItsOwnNameInTheCore() {
    #expect(DulcetLibraryQuery.playlistsIn(.myLibrary).request.kind == "playlists.mine")
    #expect(DulcetLibraryQuery.playlistsIn(.myLibrary, isPage: true).request.kind == "playlists.mine.page")
    #expect(DulcetLibraryQuery.playlistsIn(.server).request.kind == "playlists.server")
    #expect(DulcetLibraryQuery.playlistsIn(.server, isPage: true).request.kind == "playlists.server.page")
    #expect(DulcetLibraryPlace.server.playlistsCategory != DulcetLibraryPlace.myLibrary.playlistsCategory)
}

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
    #expect(playlist(standing: theirs).keepTarget == DulcetFavouriteTarget(kind: .playlist, id: playlist().id))
    #expect(playlist(standing: mine).keepTarget == nil)
    #expect(playlist(standing: theirs).favouriteTarget == nil)
    // A server with one list says only whether a playlist can be edited, and that decides all of it.
    let own = playlist(editable: true)
    #expect(own.standing == DulcetPlaylistStanding(isOwn: true, mayRename: true, mayDelete: true))
    #expect(playlist().standing == DulcetPlaylistStanding())
}

@Test func puttingAPlaylistOnTheServerSaysSo() {
    func notice(_ record: String, _ isIn: Bool) -> String? {
        DulcetPlaylistPresentation.notice(for: DulcetPlaylistEditResult(record: record, localID: nil, errorKind: nil),
                                          edit: .publish(playlistID: "p1", inServerLibrary: isIn))
    }
    #expect(notice("pending", true) == "Added to Server Library.")
    #expect(notice("pending", false) == "Removed from Server Library.")
    // Taken back before it was sent: it is out again, and that is what was asked.
    #expect(notice("compactedAway", false) == "Removed from Server Library.")
    #expect(notice("unchanged", true) == nil)
    #expect(notice("notEditable", true) == DulcetStrings.playlistPublishRefused)
}

@Test func thePeopleOfAPlaylistAreNamedInOneLine() {
    let me = DulcetPerson(id: "me", name: "Alex", isMe: true)
    let others = ["Sam", "Robin", "Kim", "Jo", "Max"].map { DulcetPerson(id: $0, name: $0, isMe: false) }
    func shared(_ named: [DulcetPerson], of people: Int? = nil) -> DulcetPlaylistStanding { .init(people: people ?? named.count, named: named) }

    let two = shared([me, others[0]]), three = shared([others[2], others[1], me]), four = shared([me] + others.prefix(3))
    #expect(DulcetPeopleLine.short(in: two)?.text == "You and Sam")
    #expect(DulcetPeopleLine.inList(two)?.text == "Sam and you")
    #expect(DulcetPeopleLine.everyone(in: three)?.text == "You, Kim and Robin")
    #expect(DulcetPeopleLine.inList(three)?.text == "Kim, Robin and you")
    #expect(DulcetPlaylistPresentation.line(for: playlist(songs: 6, standing: three), in: .myLibrary) == "6 songs \u{00B7} Kim, Robin and you")
    #expect(DulcetPeopleLine.everyone(in: four)?.text == "You, Sam, Robin and Kim")
    #expect(DulcetPeopleLine.short(in: four)?.text == "You, Sam and 2 others")
    #expect(DulcetPeopleLine.short(in: three)?.text == "You, Kim and 1 other")
    // The server names five of them, and the person may not be one.
    let many = shared(others, of: 9)
    #expect(DulcetPeopleLine.everyone(in: many) == nil)
    #expect(DulcetPeopleLine.short(in: many)?.text == "You, Sam and 7 others")
    #expect(DulcetPeopleLine.inList(many)?.text == "Sam, Robin and 7 others")
    #expect(DulcetPeopleLine.inList(shared([me])) == nil && DulcetPeopleLine.inList(shared([], of: 3)) == nil)
}
