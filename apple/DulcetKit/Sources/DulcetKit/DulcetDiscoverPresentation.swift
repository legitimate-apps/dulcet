import Foundation
import Observation

/// A page of the catalogue. `known` is what led there: it stands on the page until the page itself is read.
public enum DulcetDiscoverDestination: Hashable, Sendable {
    case artist(mbid: String, known: DulcetDiscoverItem? = nil)
    case album(mbid: String, releaseId: String?, known: DulcetDiscoverItem? = nil)
    case item(DulcetDiscoverItem, source: DulcetWishSource)
    public init(item: DulcetDiscoverItem, source: DulcetWishSource? = nil) {
        guard ["artist", "album", "song"].contains(item.kind), item.target?.kind == item.kind else {
            self = .item(item, source: source ?? .init(type: "search", id: item.id)); return
        }
        switch item.target?.kind {
        case "artist": self = .artist(mbid: item.target!.mbid, known: item)
        case "album": self = .album(mbid: item.target!.mbid, releaseId: nil, known: item)
        default:
            // A song from Search opens the album it was found on.
            if let album = item.albumTarget, source == nil { self = .album(mbid: album.mbid, releaseId: nil) } else {
                self = .item(item, source: source ?? .init(type: "search", id: item.id))
            }
        }
    }
}

public struct DulcetDiscoverItemPresentation: Sendable {
    public let item: DulcetDiscoverItem
    public init(item: DulcetDiscoverItem) { self.item = item }
    /// A whole artist is never one request: its page lists the albums. Of an album that is here, its page knows what is missing.
    public var canWish: Bool { item.wishable && item.availability.status != "held" && item.target?.kind == item.kind && ["album", "song"].contains(item.kind) }
    public var availabilityText: String {
        let availability = item.availability
        if availability.status == "partlyHeld", let count = availability.matchedTrackCount, let total = availability.totalTrackCount {
            return DulcetStrings.discoverPartial(count, total)
        }
        if availability.status == "held" { return DulcetStrings.discoverHeld }
        if availability.status == "notHeld" { return DulcetStrings.discoverNotHeld }
        return DulcetStrings.discoverUnknown
    }
    public var libraryReferences: [DulcetDiscoverLibraryRef] {
        guard item.target?.kind == item.kind || (item.kind == "song" && item.target == nil), ["artist", "album", "song"].contains(item.kind),
              ["held", "partlyHeld"].contains(item.availability.status) else { return [] }
        return item.availability.libraryItems
    }
}

public struct DulcetDiscoverStatus: Sendable {
    public let age: DulcetDiscoverAge?
    public let error: DulcetDiscoverFailure?
    public let connection: String
    public let now: Date
    /// Something read before is on screen, though none of it says when that was.
    public let hasResults: Bool
    public init(age: DulcetDiscoverAge?, error: DulcetDiscoverFailure?, connection: String, now: Date = .now, hasResults: Bool = false) {
        self.age = age; self.error = error; self.connection = connection; self.now = now; self.hasResults = hasResults
    }
    /// The Discover transport uses this code for an unanswered server, as well as
    /// reads the library reader cannot send. The device's path comes from the session.
    var serverReadFailed: Bool { error?.code == "offline" }

    static func home(_ home: DulcetDiscoverHome, connection: String) -> Self {
        let hasResults = home.shelves.contains { $0.page != nil }
        let shelves = home.shelves.map {
            Self(age: $0.page?.age, error: $0.error ?? $0.page?.refreshError, connection: connection, hasResults: hasResults)
        }
        let statuses = shelves + [Self(age: nil, error: home.wishesError, connection: connection, hasResults: hasResults)]
        return statuses.first(where: \.serverReadFailed)
            ?? statuses.first(where: { $0.error?.code == "rate-limited" })
            ?? statuses.first(where: { $0.error != nil && $0.error?.code != "cancelled" && $0.age == nil })
            ?? statuses.first(where: { $0.refreshFailed })
            ?? Self(age: nil, error: nil, connection: connection)
    }

    func showsRefreshStatus(isSettlingConnection: Bool) -> Bool {
        !isSettlingConnection && !serverReadFailed && connection != "offline"
            && (ageText != nil || notice != nil || error?.retryable == true)
    }

    public var canRetry: Bool {
        guard connection != "offline", error?.retryable == true else { return false }
        return error?.retryAt.map { $0 <= now } ?? true
    }
    public var notice: String? {
        guard let error, !serverReadFailed else { return nil }
        if error.code == "rate-limited" {
            let seconds = max(0, Int(ceil(error.retryAt?.timeIntervalSince(now) ?? 60)))
            return DulcetStrings.discoverBusy(seconds)
        }
        if error.code == "cancelled" { return nil }
        // An answer still on screen already says the refresh failed, with its age (`ageText`).
        if age != nil { return nil }
        return hasResults ? DulcetStrings.discoverReadFailed : DulcetStrings.discoverLoadFailed
    }
    /// Whether the answer on screen is older than it should be: the server served a stale copy
    /// because its source was unreachable, or this device's refresh failed.
    public var refreshFailed: Bool {
        guard let age else { return false }
        if age.stale { return true }
        guard let error else { return false }
        return error.code != "cancelled"
    }
    /// How old the answer is, or nil when that is unknown. Server age and device elapsed age stay
    /// distinct, and an unknown source age is never zero.
    public var ageSeconds: Int64? {
        guard let age else { return nil }
        let elapsed = max(0, Int(now.timeIntervalSince(age.receivedAt)))
        return age.sourceAgeSeconds.map { max(0, $0) + Int64(elapsed) }
            ?? age.fetchedAt.map { Int64(max(0, now.timeIntervalSince($0))) }
    }
    /// An older answer can carry one freshness note. The connection has its own status.
    public var ageText: String? {
        guard age != nil, refreshFailed, !serverReadFailed, connection != "offline" else { return nil }
        let since = ageSeconds.flatMap { $0 >= 60 ? Self.relative($0, now: now) : nil }
        return since.map(DulcetStrings.discoverShowingOlderResults) ?? DulcetStrings.discoverShowingEarlierResults
    }
    /// The answer's age, read with its heading when it is older than it should be. The server keeps
    /// some answers for hours and others, such as similar artists, for a week by design; those ages
    /// say nothing about this screen, so a current answer has none.
    public var accessibleAge: String? {
        guard age != nil, refreshFailed else { return nil }
        guard let seconds = ageSeconds else { return DulcetStrings.discoverAgeUnavailable }
        return DulcetStrings.discoverUpdated(seconds < 60 ? DulcetStrings.readerJustNow : Self.relative(seconds, now: now))
    }
    private static func relative(_ seconds: Int64, now: Date) -> String {
        let formatter = RelativeDateTimeFormatter()
        formatter.unitsStyle = .full
        return formatter.localizedString(for: now.addingTimeInterval(-TimeInterval(seconds)), relativeTo: now)
    }
}

/// Per-screen request selection only. Query debounce, server backoff, caching and durable intents
/// remain in the account reader. A closed/replaced detail never navigates from a late callback.
@MainActor public final class DulcetDiscoverDetailSelection {
    private var generation = 0
    public init() {}
    public func begin() -> Int { generation += 1; return generation }
    public func accepts(_ value: Int) -> Bool { value == generation }
    public func close() { generation += 1 }
}

@MainActor @Observable final class DulcetDiscoverModel {
    let reader: any DulcetDiscoverReading
    var publication: DulcetDiscoverPublication?
    var mutationError: DulcetDiscoverFailure?
    @ObservationIgnored private var subscription: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored private var operations: [any DulcetLibraryReaderCancellable] = []
    @ObservationIgnored private var active = false
    var isOpen: Bool { active }
    init(reader: any DulcetDiscoverReading, initialPublication: DulcetDiscoverPublication? = nil) {
        self.reader = reader
        self.publication = initialPublication
    }
    func open() {
        guard !active else { return }; active = true
        subscription = reader.observe { [weak self] publication in
            guard let self, self.active else { return }
            if let previous = self.publication {
                guard previous.providerInstanceId == publication.providerInstanceId,
                      previous.generation <= publication.generation else { return }
            }
            self.publication = publication
        }
    }
    func close() {
        active = false; subscription?.cancel(); subscription = nil
        // Accepted mutations belong to the account reader, including enqueues still waiting
        // for its queue. Leaving the view stops observation; account retirement cancels work.
        operations = []
    }
    func row(for item: DulcetDiscoverItem) -> DulcetWishRow? {
        guard let target = item.target else { return nil }
        return ((publication?.wishes ?? []) + (publication?.home?.recentWishes ?? [])).first {
            ($0.wish?.target ?? $0.pendingAdd?.target) == target || $0.wish?.matchedTarget == target
        }
    }
    /// Whether `item` was asked for and isn't here yet.
    func isWaiting(for item: DulcetDiscoverItem) -> Bool {
        guard let row = row(for: item), !row.isRefused else { return false }
        return !["fulfilled", "unavailable"].contains(row.wish?.state)
    }
    /// Where `item` is on the server: known when the page was read, or since its request came true.
    func references(for item: DulcetDiscoverItem) -> [DulcetDiscoverLibraryRef] {
        let known = DulcetDiscoverItemPresentation(item: item).libraryReferences
        guard known.isEmpty, let wish = row(for: item)?.wish, wish.state == "fulfilled", let ref = wish.libraryItem else { return known }
        return [ref]
    }
    /// All of it is here, so there is nothing left to ask for.
    func isHere(_ item: DulcetDiscoverItem) -> Bool {
        item.availability.status == "held" || row(for: item)?.wish?.state == "fulfilled"
    }
    func add(_ item: DulcetDiscoverItem, source: DulcetWishSource) {
        mutationError = nil
        operations.append(reader.add(item: item, source: source) { [weak self] result in
            guard let self, self.active else { return }
            if case let .failure(error) = result, error.code != "cancelled" { self.mutationError = error }
        })
    }
    func remove(_ key: String) {
        DulcetUIProofMarkers.detail("wishlist.model.remove", context: "key=\(key) active=\(active)")
        mutationError = nil
        operations.append(reader.remove(rowKey: key) { [weak self] result in
            DulcetUIProofMarkers.detail("wishlist.remove.result", context: "result=\(result)")
            guard let self, self.active else { return }
            if case let .failure(error) = result, error.code != "cancelled" { self.mutationError = error }
        })
    }
    func reject(_ item: DulcetDiscoverItem, ref: DulcetDiscoverLibraryRef, wishId: String?) {
        mutationError = nil
        operations.append(reader.reject(item: item, libraryItem: ref, wishId: wishId) { [weak self] result in
            guard let self, self.active else { return }
            if case let .failure(error) = result, error.code != "cancelled" { self.mutationError = error }
        })
    }
}

@MainActor @Observable final class DulcetDiscoverDetailModel {
    let reader: any DulcetDiscoverReading
    var artist: DulcetDiscoverArtist?
    var album: DulcetDiscoverAlbum?
    var error: DulcetDiscoverFailure?
    var loading = false
    /// The next songs or albums of a page already shown.
    var loadingMore = false
    var requestedReleaseId: String?
    @ObservationIgnored private let selection = DulcetDiscoverDetailSelection()
    @ObservationIgnored private var operation: (any DulcetLibraryReaderCancellable)?
    /// A source behind the server can need longer than one answer may take. The server goes on asking it, so an open
    /// page asks again by itself, and only then says that it couldn't.
    private static let waits: [TimeInterval] = [3, 6, 12, 25]
    @ObservationIgnored private var tries = 0
    @ObservationIgnored private var retry: Task<Void, Never>?
    init(reader: any DulcetDiscoverReading) { self.reader = reader }
    func load(_ destination: DulcetDiscoverDestination) {
        switch destination {
        case let .artist(mbid, _): loadArtist(mbid)
        case let .album(mbid, releaseId, _): loadAlbum(mbid, releaseId: releaseId)
        case .item: break
        }
    }
    func loadArtist(_ mbid: String) { tries = 0; readArtist(mbid) }
    func loadAlbum(_ mbid: String, releaseId: String?) { tries = 0; readAlbum(mbid, releaseId: releaseId) }
    private func failed(_ error: DulcetDiscoverFailure, _ generation: Int, again: @escaping () -> Void) {
        guard error.code == "upstream-unavailable", tries < Self.waits.count else {
            loading = false; self.error = error
            return
        }
        // A source that is pausing can name minutes. The person isn't left waiting for those: the page says so and offers Try Again.
        let wait = Self.waits[tries]
        tries += 1
        retry = Task { [weak self] in
            guard (try? await Task.sleep(for: .seconds(wait))) != nil, self?.selection.accepts(generation) == true else { return }
            again()
        }
    }
    private func readArtist(_ mbid: String) {
        let generation = selection.begin()
        retry?.cancel()
        DulcetUIProofMarkers.detail("loadArtist", context: "model=\(ObjectIdentifier(self)) reader=\(ObjectIdentifier(reader)) mbid=\(mbid) generation=\(generation)")
        operation?.cancel(); loading = true; loadingMore = false; error = nil
        operation = reader.artist(mbid: mbid) { [weak self] result in
            guard let self else { return }
            let accepted = self.selection.accepts(generation)
            let outcome = switch result { case .success: "success"; case let .failure(error): error.code }
            DulcetUIProofMarkers.detail("artistCompletion", context: "model=\(ObjectIdentifier(self)) generation=\(generation) accepted=\(accepted) result=\(outcome)")
            guard accepted else { return }
            switch result {
            case let .success(value): self.loading = false; self.artist = value
            case let .failure(error): self.failed(error, generation) { [weak self] in self?.readArtist(mbid) }
            }
        }
    }
    private func readAlbum(_ mbid: String, releaseId: String?) {
        let generation = selection.begin()
        retry?.cancel()
        DulcetUIProofMarkers.detail("loadAlbum", context: "model=\(ObjectIdentifier(self)) reader=\(ObjectIdentifier(reader)) mbid=\(mbid) release=\(releaseId ?? "nil") generation=\(generation)")
        operation?.cancel(); requestedReleaseId = releaseId; loading = true; loadingMore = false; error = nil
        operation = reader.album(mbid: mbid, releaseId: releaseId) { [weak self] result in
            guard let self else { return }
            let accepted = self.selection.accepts(generation)
            let outcome = switch result { case .success: "success"; case let .failure(error): error.code }
            DulcetUIProofMarkers.detail("albumCompletion", context: "model=\(ObjectIdentifier(self)) generation=\(generation) accepted=\(accepted) result=\(outcome)")
            guard accepted else { return }
            switch result {
            case let .success(value): self.loading = false; self.album = value
            case let .failure(error): self.failed(error, generation) { [weak self] in self?.readAlbum(mbid, releaseId: releaseId) }
            }
        }
    }
    func loadMoreArtist(_ mbid: String) {
        guard let artist, let cursor = artist.albums.nextCursor, !loading, !loadingMore else { return }
        let generation = selection.begin(); loadingMore = true; error = nil
        operation = reader.artistAlbums(mbid: mbid, cursor: cursor) { [weak self] result in
            guard let self, self.selection.accepts(generation) else { return }; self.loadingMore = false
            switch result {
            case let .success(page):
                let old = self.artist?.albums.items ?? []
                let ids = Set(old.map(\.id))
                self.artist?.albums = .init(items: old + page.items.filter { !ids.contains($0.id) }, nextCursor: page.nextCursor, age: page.age)
            case let .failure(error): self.error = error
            }
        }
    }
    func loadMoreTracks(_ mbid: String) {
        guard let album, let releaseId = album.selectedReleaseId, let cursor = album.tracks.nextCursor, !loading, !loadingMore else { return }
        let generation = selection.begin(); loadingMore = true; error = nil
        operation = reader.albumTracks(mbid: mbid, releaseId: releaseId, cursor: cursor) { [weak self] result in
            guard let self, self.selection.accepts(generation) else { return }; self.loadingMore = false
            switch result {
            case let .success(page):
                let old = self.album?.tracks.items ?? []; let ids = Set(old.map(\.id))
                self.album?.tracks = .init(items: old + page.items.filter { !ids.contains($0.id) }, nextCursor: page.nextCursor, age: page.age)
            case let .failure(error): self.error = error
            }
        }
    }
    func close() {
        DulcetUIProofMarkers.detail("close", context: "model=\(ObjectIdentifier(self)) reader=\(ObjectIdentifier(reader)) loading=\(loading) albumPresent=\(album != nil)")
        selection.close(); operation?.cancel(); operation = nil; retry?.cancel(); loading = false; loadingMore = false
    }
}
