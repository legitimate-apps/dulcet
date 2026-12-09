import Foundation
import Observation

public enum DulcetDiscoverShelf: String, CaseIterable, Sendable {
    case trendingArtists, trendingAlbums, trendingSongs, newReleases, similarArtists, publicPlaylists
    public var title: String {
        switch self {
        case .trendingArtists: "Artists"
        case .trendingAlbums: "Albums"
        case .trendingSongs: "Songs"
        case .newReleases: "New releases"
        case .similarArtists: "Artists like yours"
        case .publicPlaylists: "Public playlists"
        }
    }
    public var emptyText: String {
        switch self {
        case .trendingArtists: "No trending artists right now."
        case .trendingAlbums: "No trending albums right now."
        case .trendingSongs: "No trending songs right now."
        case .newReleases: "No new releases right now."
        case .similarArtists: "Play or favorite music on your server to find artists like yours."
        case .publicPlaylists: "No public playlists found."
        }
    }
}

extension DulcetDiscoverShelf {
    /// The order Discover's shelves are drawn in. Artists like the ones this listener plays come
    /// first once there are any, ahead of what is trending for everyone; until then, trending
    /// leads and the personal shelf keeps its place further down, saying how to fill it.
    public static func homeOrder(personalHasItems: Bool) -> [DulcetDiscoverShelf] {
        guard personalHasItems else { return allCases }
        return [.similarArtists] + allCases.filter { $0 != .similarArtists }
    }
}

/// One body for each section. A refresh can publish both a settled answer and a pending read.
enum DulcetDiscoverSectionPhase: Equatable {
    case waiting, loading, content, empty, unavailable

    init(hasContent: Bool, loading: Bool, settled: Bool, failed: Bool) {
        if hasContent { self = .content }
        else if loading { self = .loading }
        else if failed { self = .unavailable }
        else if settled { self = .empty }
        else { self = .waiting }
    }
}

public struct DulcetDiscoverShelfPresentation {
    public let state: DulcetDiscoverShelfState
    public init(_ state: DulcetDiscoverShelfState) { self.state = state }
    var phase: DulcetDiscoverSectionPhase {
        .init(hasContent: state.page.map { !$0.items.isEmpty || !$0.playlists.isEmpty } ?? false,
              loading: state.loading, settled: state.page != nil,
              failed: state.error != nil || state.page?.refreshError != nil)
    }
    public var isEmpty: Bool { phase == .empty }
    public var showsAll: Bool { state.page?.nextCursor != nil }
    public var source: DulcetWishSource { .init(type: "shelf", id: state.id) }
}

enum DulcetDiscoverHomeRoute: Hashable {
    case shelf(String), playlists, playlist(String), metadata(DulcetDiscoverDestination, DulcetWishSource)
}

/// Retained by the presentation store across compact/sidebar reconstruction, scoped to its reader.
@MainActor @Observable final class DulcetDiscoverNavigation {
    var path: [DulcetDiscoverHomeRoute] = []
    var homeScroll: String?
    private var pages: [DulcetDiscoverHomeRoute: DulcetDiscoverListModel] = [:]
    func page(_ route: DulcetDiscoverHomeRoute, reader: any DulcetDiscoverReading) -> DulcetDiscoverListModel {
        if let page = pages[route] { return page }
        let page = DulcetDiscoverListModel(reader: reader, route: route)
        pages[route] = page
        return page
    }
    func close() { pages.values.forEach { $0.close() }; pages = [:]; path = []; homeScroll = nil }
}

/// UI request selection and page assembly only. Admission, size, cursors, cache and retry
/// deadlines belong to the account core. A cursor expiry replaces, and never appends page one.
@MainActor @Observable final class DulcetDiscoverListModel {
    let reader: any DulcetDiscoverReading
    let route: DulcetDiscoverHomeRoute
    var shelf: DulcetDiscoverShelfPage?
    var playlists: DulcetDiscoverPlaylistList?
    var playlist: DulcetDiscoverPlaylist?
    var query = ""
    private(set) var submittedQuery = ""
    private(set) var answerQuery = ""
    var loading = false
    var error: DulcetDiscoverFailure?
    // The scroll binding tracks position continuously. Retain the anchor across navigation
    // without invalidating the observable page and its lazy rows on each scroll update.
    @ObservationIgnored var scrollID: String?
    @ObservationIgnored private var operation: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored private let selection = DulcetDiscoverDetailSelection()
    init(reader: any DulcetDiscoverReading, route: DulcetDiscoverHomeRoute) { self.reader = reader; self.route = route }
    var hasPage: Bool { shelf != nil || playlists != nil || playlist != nil }
    var nextCursor: String? {
        if route == .playlists { return answerQuery == submittedQuery ? playlists?.nextCursor : nil }
        return shelf?.nextCursor ?? playlist?.nextCursor
    }
    var age: DulcetDiscoverAge? { shelf?.age ?? playlists?.age ?? playlist?.age }
    var source: DulcetWishSource {
        switch route {
        case let .shelf(id): .init(type: "shelf", id: id)
        case let .playlist(id): .init(type: "playlist", id: id)
        default: .init(type: "shelf", id: "publicPlaylists")
        }
    }
    func open() { if !hasPage { load() } }
    func more() { guard !loading, let cursor = nextCursor else { return }; load(cursor: cursor) }
    func load(cursor: String? = nil) {
        let generation = selection.begin()
        operation?.cancel(); loading = true; error = nil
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
        case .playlists:
            let requestedQuery = submittedQuery
            operation = reader.playlists(query: requestedQuery, cursor: cursor) { [weak self] result in
                guard let self, self.selection.accepts(generation) else { return }
                self.loading = false
                switch result {
                case var .success(page):
                    if cursor != nil { page.items = (self.playlists?.items ?? []) + page.items }
                    self.playlists = page; self.answerQuery = requestedQuery; self.error = page.refreshError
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
        if error.code != "cancelled" { self.error = error }
    }
    func submitQuery() {
        // Draft edits do not change paging identity until the person submits them.
        submittedQuery = query
        load()
    }
    func close() { selection.close(); operation?.cancel(); operation = nil; loading = false }
}
