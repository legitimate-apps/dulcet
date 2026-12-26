import Foundation
import Observation

public enum DulcetDiscoverShelf: String, CaseIterable, Sendable {
    case topSongs, topAlbums, topPlaylists, newReleases, similarArtists
    public var title: String {
        switch self {
        case .topSongs: DulcetStrings.newTopSongsToday
        case .topAlbums: DulcetStrings.newTopAlbumsToday
        case .topPlaylists: DulcetStrings.newPopularPlaylists
        case .newReleases: DulcetStrings.newNotOnServer
        case .similarArtists: DulcetStrings.homeSimilarArtists
        }
    }
    var source: DulcetWishSource { .init(type: "shelf", id: rawValue) }

    /// What of the answer the shelf shows. New releases are everybody's; the heading promises records the server doesn't
    /// have, by artists it has.
    func shown(_ items: [DulcetDiscoverItem]) -> [DulcetDiscoverItem] {
        guard self == .newReleases else { return items }
        return listed(items).filter(\.artistHeld)
    }
    /// What its page lists: new releases by anyone.
    func listed(_ items: [DulcetDiscoverItem]) -> [DulcetDiscoverItem] {
        guard self == .newReleases else { return items }
        return items.filter { !["held", "partlyHeld"].contains($0.availability.status) }
    }
    func hasContent(_ page: DulcetDiscoverShelfPage) -> Bool { !shown(page.items).isEmpty || !page.playlists.isEmpty }
}

/// A list of music from outside, or a page opened from one.
public enum DulcetDiscoverHomeRoute: Hashable, Sendable {
    case shelf(String), playlist(String), metadata(DulcetDiscoverDestination, DulcetWishSource)
}

/// Retained by the presentation store across compact/sidebar reconstruction, scoped to its reader.
@MainActor @Observable final class DulcetDiscoverNavigation {
    private var pages: [DulcetDiscoverHomeRoute: DulcetDiscoverListModel] = [:]
    func page(_ route: DulcetDiscoverHomeRoute, reader: any DulcetDiscoverReading) -> DulcetDiscoverListModel {
        if let page = pages[route] { return page }
        let page = DulcetDiscoverListModel(reader: reader, route: route)
        pages[route] = page
        return page
    }
    func close() { pages.values.forEach { $0.close() }; pages = [:] }
}

/// UI request selection and page assembly only. Admission, size, cursors, cache and retry
/// deadlines belong to the account core. A cursor expiry replaces, and never appends page one.
@MainActor @Observable final class DulcetDiscoverListModel {
    let reader: any DulcetDiscoverReading
    let route: DulcetDiscoverHomeRoute
    var shelf: DulcetDiscoverShelfPage?
    var playlist: DulcetDiscoverPlaylist?
    var loading = false
    var error: DulcetDiscoverFailure?
    /// The rows after those shown couldn't be read; Try Again asks for them, not for the whole list.
    private(set) var moreFailed = false
    // The scroll binding tracks position continuously. Retain the anchor across navigation
    // without invalidating the observable page and its lazy rows on each scroll update.
    @ObservationIgnored var scrollID: String?
    @ObservationIgnored private var operation: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored private let selection = DulcetDiscoverDetailSelection()
    init(reader: any DulcetDiscoverReading, route: DulcetDiscoverHomeRoute) { self.reader = reader; self.route = route }
    var hasPage: Bool { shelf != nil || playlist != nil }
    var nextCursor: String? { shelf?.nextCursor ?? playlist?.nextCursor }
    var age: DulcetDiscoverAge? { shelf?.age ?? playlist?.age }
    var source: DulcetWishSource {
        switch route {
        case let .shelf(id): .init(type: "shelf", id: id)
        case let .playlist(id): .init(type: "playlist", id: id)
        case let .metadata(_, source): source
        }
    }
    func open() { if !hasPage { load() } }
    func more() { guard !loading, let cursor = nextCursor else { return }; load(cursor: cursor) }
    func again() { if moreFailed { more() } else { load() } }
    func load(cursor: String? = nil) {
        let generation = selection.begin()
        operation?.cancel(); loading = true; error = nil; moreFailed = false
        switch route {
        case let .shelf(id):
            operation = reader.shelf(id: id, cursor: cursor) { [weak self] result in
                guard let self, self.selection.accepts(generation) else { return }
                self.loading = false
                switch result {
                case var .success(page):
                    if cursor != nil { page.items = (self.shelf?.items ?? []) + page.items; page.playlists = (self.shelf?.playlists ?? []) + page.playlists }
                    self.shelf = page; self.error = page.refreshError
                case let .failure(error): self.failed(error, cursor: cursor)
                }
            }
        case let .playlist(id):
            operation = reader.playlist(mbid: id, cursor: cursor) { [weak self] result in
                guard let self, self.selection.accepts(generation) else { return }
                self.loading = false
                switch result {
                case var .success(page):
                    // Entry position, never recording id, identifies an occurrence.
                    if cursor != nil { page.entries = (self.playlist?.entries ?? []) + page.entries }
                    self.playlist = page; self.error = page.refreshError
                case let .failure(error): self.failed(error, cursor: cursor)
                }
            }
        case .metadata: loading = false
        }
    }
    private func failed(_ error: DulcetDiscoverFailure, cursor: String?) {
        if error.code == "cursor-expired", cursor != nil { load(); return }
        if error.code != "cancelled" { self.error = error; moreFailed = cursor != nil }
    }
    func close() { selection.close(); operation?.cancel(); operation = nil; loading = false }
}
