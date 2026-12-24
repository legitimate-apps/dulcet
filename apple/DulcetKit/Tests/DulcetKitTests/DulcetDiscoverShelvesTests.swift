import Foundation
import Testing
@testable import DulcetKit

@Suite @MainActor struct DulcetDiscoverShelvesTests {
    let age = DulcetDiscoverAge(receivedAt: Date(timeIntervalSince1970: 1000))
    func item(_ id: String = "opaque/ID") -> DulcetDiscoverItem {
        .init(id: id, kind: "song", target: .init(kind: "song", mbid: id), title: "Song", wishable: true,
              availability: .init(status: "notHeld", completeness: "unknown"))
    }
    @Test func nullablePlaylistMetadataAndDuplicatePositionsSurvivePaging() {
        let reader = DiscoverProofReader(), song = item()
        let model = DulcetDiscoverListModel(reader: reader, route: .playlist("opaque/Playlist"))
        model.open()
        let summary = DulcetDiscoverPlaylistSummary(id: "opaque/Playlist", title: "Playlist")
        reader.playlistCompletions[0](.success(.init(summary: summary, entries: [.init(position: 1, item: song), .init(position: 2, item: song)], nextCursor: "opaque+=/cursor", age: age)))
        #expect(model.playlist?.summary.creator == nil && model.playlist?.summary.trackCount == nil)
        model.more()
        #expect(reader.playlistRequests[1].1 == "opaque+=/cursor")
        reader.playlistCompletions[1](.success(.init(summary: summary, entries: [.init(position: 3, item: song)], age: age)))
        #expect(model.playlist?.entries.map(\.position) == [1, 2, 3])
        #expect(model.playlist?.entries.map(\.item.id) == [song.id, song.id, song.id])
        #expect(model.source == .init(type: "playlist", id: "opaque/Playlist"))
    }
    @Test func expiredCursorReplacesEntirePageAndReplacementFailureKeepsRows() {
        let reader = DiscoverProofReader()
        let model = DulcetDiscoverListModel(reader: reader, route: .shelf("similarArtists"))
        model.open()
        reader.shelfCompletions[0](.success(.init(id: "similarArtists", items: [item("old")], nextCursor: "expired", age: age)))
        model.more()
        reader.shelfCompletions[1](.failure(.init(code: "cursor-expired", retryable: true)))
        #expect(reader.shelfRequests.count == 3 && reader.shelfRequests[2].1 == nil)
        reader.shelfCompletions[2](.failure(.init(code: "offline", retryable: true)))
        #expect(model.shelf?.items.map(\.id) == ["old"] && model.error?.code == "offline")
        model.load()
        reader.shelfCompletions[3](.success(.init(id: "similarArtists", items: [item("replacement")], age: age)))
        #expect(model.shelf?.items.map(\.id) == ["replacement"])
    }
    @Test func sourceAwareWishesUseExactItemAndRecentPendingOverlay() {
        let reader = DiscoverProofReader(), song = item()
        let model = DulcetDiscoverModel(reader: reader); model.open()
        model.add(song, source: .init(type: "shelf", id: "topSongs"))
        model.add(song, source: .init(type: "playlist", id: "opaque/playlist"))
        #expect(reader.added.map { $0.1.type } == ["shelf", "playlist"])
        #expect(reader.added.allSatisfy { $0.0 == song })
        var publication = reader.value
        publication.home = .init(recentWishes: [.init(key: "pending-key", pendingAdd: .init(operationId: "op", actionTime: .now, target: song.target!, snapshot: .init(title: song.title), source: reader.added[1].1), pending: true)])
        reader.emit(publication)
        #expect(model.row(for: song)?.pending == true)
    }
    @Test func missingRecordingAndUnknownKindsHaveNeutralActionsPartialAlbumStaysDiscover() {
        var song = item(); song.target = nil
        #expect(!DulcetDiscoverItemPresentation(item: song).canWish)
        var unknown = item(); unknown.kind = "future"
        unknown.availability = .init(status: "held", completeness: "known", libraryItems: [.init(providerInstanceId: "local", type: "song", id: "local-song")])
        #expect(!DulcetDiscoverItemPresentation(item: unknown).canWish)
        #expect(DulcetDiscoverItemPresentation(item: unknown).libraryReferences.isEmpty)
        if case .item = DulcetDiscoverDestination(item: unknown) {} else { Issue.record("Unknown kind must stay neutral") }
        let album = DulcetDiscoverItem(id: "a", kind: "album", target: .init(kind: "album", mbid: "external"), title: "Partial", availability: .init(status: "partlyHeld", completeness: "unknown"))
        #expect(DulcetDiscoverDestination(item: album) == .album(mbid: "external", releaseId: nil, known: album))
        #expect(DulcetDiscoverStatus(age: nil, error: .init(code: "offline", retryable: true), connection: "offline").canRetry == false)
    }
    @Test func navigationRetainsLoadedPageAndScrollUntilAccountReset() {
        let navigation = DulcetDiscoverNavigation(), reader = DiscoverProofReader()
        let route = DulcetDiscoverHomeRoute.playlist("opaque")
        let page = navigation.page(route, reader: reader); page.scrollID = "21"
        #expect(navigation.page(route, reader: reader) === page)
        #expect(navigation.page(route, reader: reader).scrollID == "21")
        navigation.close()
        #expect(navigation.page(route, reader: reader) !== page)
    }
}
