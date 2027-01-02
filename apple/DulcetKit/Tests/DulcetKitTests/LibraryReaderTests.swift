import Foundation
import MediaPlayer
import Observation
import SwiftUI
import Testing
#if os(macOS)
import AppKit
#else
import UIKit
#endif
@testable import DulcetKit

// The Swift half of the library reader (spec §16.18): the value copies of the facade's
// publications, the words for them, the session that owns the account's reader, and the data
// source and store in reader mode. The reader itself is a recording fake; the core behind the
// real one is covered by the core's own suites.

// MARK: - Fakes

@MainActor
private class RecordingReader: DulcetLibraryReading, DulcetMyLibraryReading, DulcetLibraryDepthReading, DulcetLibrarySongLookingUp {
    var songLookups: [DulcetDiscoverLibraryRef] = []
    var songLookupCompletions: [@MainActor (DulcetReaderItem?) -> Void] = []
    var songLookupCancelled = false
    func lookupLibrarySong(_ reference: DulcetDiscoverLibraryRef, completion: @escaping @MainActor (DulcetReaderItem?) -> Void) -> any DulcetLibraryReaderCancellable {
        songLookups.append(reference); songLookupCompletions.append(completion)
        return RecordingCancellable { self.songLookupCancelled = true }
    }
    var depthHandlers: [@MainActor (DulcetLibraryDepthState) -> Void] = []
    var depthCategories: [(String, String, String)] = []
    var depthPins: [(DulcetReaderItem, Bool)] = []
    var depthSearches: [String] = []
    func readLibraryDepth(_ completion: @escaping @MainActor (DulcetLibraryDepthState) -> Void) { depthHandlers.append(completion) }
    func setLibraryCategory(_ category: String, sort: String, filter: String) -> Bool {
        depthCategories.append((category, sort, filter)); return true
    }
    func setLibraryPin(_ item: DulcetReaderItem, pinned: Bool) -> Bool { depthPins.append((item, pinned)); return true }
    func rememberSearch(_ text: String) -> Bool { depthSearches.append(text); return true }
    var depthSearched: [String] = []
    func rememberSearched(_ kind: DulcetReaderItemKind, rawID: String) -> Bool { depthSearched.append("\(kind.rawValue):\(rawID)"); return true }
    func clearRecentSearches() -> Bool { true }

    var libraryHandler: (@MainActor (DulcetMyLibrarySnapshot) -> Void)?
    var libraryMembership: DulcetMyLibraryMembership = .notAdded
    var libraryMemberAlbumIDs: Set<String> = []
    var libraryAlbumOnlyTrackIDs: Set<String> = []
    var libraryMembershipQueries: [(DulcetFavouriteTarget, String?)] = []
    var libraryChanges: [(DulcetFavouriteTarget, Bool)] = []
    var libraryRefreshes = 0
    var libraryCancelled = false
    func subscribeMyLibrary(_ handler: @escaping @MainActor (DulcetMyLibrarySnapshot) -> Void) -> any DulcetLibraryReaderCancellable {
        libraryHandler = handler
        return RecordingCancellable { [weak self] in self?.libraryCancelled = true }
    }
    func refreshMyLibrary() { libraryRefreshes += 1 }
    var libraryTakesShows = true
    var libraryShowsAsked: [Bool] = []
    func setMyLibraryShowsEverything(_ value: Bool, completion: @escaping @MainActor (Bool) -> Void) {
        libraryShowsAsked.append(value)
        if libraryTakesShows { libraryHandler?(DulcetMyLibrarySnapshot(availability: .available, showsEverything: value, canChooseShows: true)) }
        completion(libraryTakesShows)
    }
    func myLibraryMembership(_ target: DulcetFavouriteTarget) -> DulcetMyLibraryMembership {
        myLibraryMembership(target, albumRawID: nil)
    }
    func myLibraryMembership(_ target: DulcetFavouriteTarget, albumRawID: String?) -> DulcetMyLibraryMembership {
        libraryMembershipQueries.append((target, albumRawID))
        if target.kind == .track, let albumRawID, libraryMemberAlbumIDs.contains(albumRawID) {
            return .added
        }
        return libraryMembership
    }
    func myLibraryTrackHasOnlyAlbumMembership(_ target: DulcetFavouriteTarget, albumRawID: String?) -> Bool {
        target.kind == .track && libraryAlbumOnlyTrackIDs.contains(target.id.rawID)
    }
    func setMyLibraryMembership(_ target: DulcetFavouriteTarget, added: Bool) -> Bool {
        libraryChanges.append((target, added)); libraryMembership = added ? .added : .notAdded
        libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
        return true
    }
    let account: DulcetLibraryReaderAccount
    private(set) var events: [String] = []
    private(set) var windows: [RecordingWindow] = []
    var onWindowSubscription: (@MainActor (RecordingWindow) -> Void)?
    private(set) var searches: [RecordingSearch] = []
    private(set) var favourites: [(DulcetFavouriteTarget, Bool)] = []
    private(set) var ratings: [(DulcetFavouriteTarget, Int)] = []
    var acceptsFavourites = true
    var pending: Int64? = 0
    var outcomeHandler: (@MainActor (DulcetFavouriteOutcome) -> Void)?
    var connectCompletions: [@MainActor (DulcetReaderConnection) -> Void] = []
    var closeCompletion: (@MainActor () -> Void)?

    init(account: DulcetLibraryReaderAccount) {
        self.account = account
    }

    func subscribeWindow(
        _ query: DulcetLibraryQuery,
        onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void
    ) -> any DulcetLibraryWindowSubscribing {
        events.append("subscribeWindow")
        let window = RecordingWindow(query: query, publish: onPublication)
        windows.append(window)
        onWindowSubscription?(window)
        return window
    }

    private(set) var runs: [(query: DulcetLibraryQuery, after: [String], offset: Int, answer: @MainActor (DulcetListRun?) -> Void)] = []
    func readOn(
        _ query: DulcetLibraryQuery, after: [String], offset: Int, count: Int, sort: String?, filter: String?,
        completion: @escaping @MainActor (DulcetListRun?) -> Void
    ) { runs.append((query, after, offset, completion)) }

    func subscribeSearch(
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> any DulcetLibrarySearchSubscribing {
        events.append("subscribeSearch")
        let search = RecordingSearch(publish: onPublication)
        searches.append(search)
        return search
    }

    func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool {
        events.append("setFavourite")
        favourites.append((target, favourite))
        return acceptsFavourites
    }

    func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool {
        events.append("setRating")
        ratings.append((target, rating))
        return acceptsFavourites
    }

    func subscribeFavouriteOutcomes(
        _ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        outcomeHandler = handler
        return RecordingCancellable()
    }

    func pendingChangeCount(
        completion: @escaping @MainActor (DulcetPendingChanges) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        events.append("pendingChangeCount")
        completion(DulcetPendingChanges(count: pending))
        return RecordingCancellable()
    }

    private(set) var expectsServer: [Bool] = []
    private(set) var serverAnswered: (@MainActor () -> Void)?
    func expectServer(_ expected: Bool) { expectsServer.append(expected) }
    func observeServerAnswers(_ listener: @escaping @MainActor () -> Void) { serverAnswered = listener }

    func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        events.append("connect")
        connectCompletions.append(completion)
        return RecordingCancellable()
    }

    func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        events.append("reconnect")
        connectCompletions.append(completion)
        return RecordingCancellable()
    }

    func submitPendingChanges(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        events.append("submitPendingChanges")
        connectCompletions.append(completion)
        return RecordingCancellable()
    }

    func rejectServerIdentity() { events.append("rejectIdentity"); setOnline(false) }
    func setOnline(_ reachable: Bool) { events.append("setOnline(\(reachable))") }
    func setForeground(_ foreground: Bool) { events.append("setForeground(\(foreground))") }
    func setNetworkConstrained(_ constrained: Bool) { events.append("setNetworkConstrained(\(constrained))") }

    /// Whether the setup fails, said when the test calls `finishSetup`; nil until then.
    var setupCompletion: (@MainActor (Bool) -> Void)?
    var setupCancelled = false

    func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable {
        setupCompletion = completion
        return RecordingCancellable { [weak self] in self?.setupCancelled = true }
    }

    func finishSetup(failed: Bool) {
        let completion = setupCompletion
        setupCompletion = nil
        if !setupCancelled { completion?(failed) }
    }

    func close(completion: @escaping @MainActor () -> Void) {
        events.append("close")
        closeCompletion = completion
    }

    /// The reader's thread stopped.
    func finishClose() {
        closeCompletion?()
        closeCompletion = nil
    }

    func answerConnections(_ connection: DulcetReaderConnection) {
        let waiting = connectCompletions
        connectCompletions = []
        waiting.forEach { $0(connection) }
    }
}

@MainActor
private final class RecordingWindow: DulcetLibraryWindowSubscribing {
    let query: DulcetLibraryQuery
    let publish: @MainActor (DulcetLibraryWindow) -> Void
    private(set) var events: [String] = []
    var onLoadMore: (@MainActor () -> Void)?
    private(set) var viewports: [(first: Int, last: Int)] = []

    init(query: DulcetLibraryQuery, publish: @escaping @MainActor (DulcetLibraryWindow) -> Void) {
        self.query = query
        self.publish = publish
    }

    func loadMore() { events.append("loadMore"); onLoadMore?() }
    func loadBefore() { events.append("loadBefore") }
    func setViewport(first: Int, last: Int) {
        viewports.append((first, last))
        events.append("viewport(\(first),\(last))")
    }
    func close() { events.append("close") }
}

@MainActor
private final class RecordingSearch: DulcetLibrarySearchSubscribing {
    let publish: @MainActor (DulcetReaderSearchPublication) -> Void
    private(set) var queries: [String] = []
    private(set) var refreshes = 0
    private(set) var closed = false

    init(publish: @escaping @MainActor (DulcetReaderSearchPublication) -> Void) {
        self.publish = publish
    }

    func updateQuery(_ text: String) { queries.append(text) }
    func refresh() { refreshes += 1 }
    func close() { closed = true }
}

@MainActor
private final class RecordingCancellable: DulcetLibraryReaderCancellable {
    private let onCancel: @MainActor () -> Void
    init(onCancel: @escaping @MainActor () -> Void = {}) { self.onCancel = onCancel }
    func cancel() { onCancel() }
}

@MainActor
private final class RecordingReaderFactory: DulcetLibraryReaderMaking {
    private(set) var made: [RecordingReader] = []
    /// The foreground each reader was made with, in order.
    private(set) var foregrounds: [Bool] = []
    /// Makes readers that also edit playlists.
    var editsPlaylists = false
    /// Makes readers with a streaming service connected.
    var streams = false

    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading {
        let reader = streams ? StreamingReader(account: account) : editsPlaylists ? PlaylistEditingReader(account: account) : RecordingReader(account: account)
        made.append(reader)
        foregrounds.append(foreground)
        return reader
    }
}

/// A reader whose person has a streaming service connected.
@MainActor
private final class StreamingReader: RecordingReader, DulcetStreamingConnecting {
    var wanted: [[String]] = []
    var finds: [CheckedContinuation<DulcetServiceFinds?, Never>] = []
    let streamingNotesKey = "test"

    func readStreamingServices() async -> DulcetStreamingPage? {
        DulcetStreamingPage(connections: [.init(id: "1", service: "soundcloud", account: nil, isOwn: true, isWorking: true)], available: ["soundcloud"], more: [], kinds: [])
    }
    func findServiceSongs(_ songs: [DulcetServiceWant], on album: DulcetServiceWantedAlbum?) async -> DulcetServiceFinds? {
        wanted.append(songs.map(\.title) + [album?.title ?? ""])
        return await withCheckedContinuation { finds.append($0) }
    }
    func orderStreamingServices(_ ids: [String]) async -> DulcetStreamingPage? { nil }
    func disconnectStreamingService(_ id: String) async -> DulcetStreamingPage? { nil }
    func callStreamingStep(_ call: DulcetStreamingCall) async -> DulcetStreamingStep? { nil }
    func sendPlayedElsewhere(_ artists: [String: Double], songs: [DulcetPlayedElsewhere.Loved]) async -> Bool { true }
    func readStationFinds(_ station: String) async -> DulcetStationFinds? { nil }
}

/// A reader that edits playlists, recording who listens for its playlist outcomes.
@MainActor
private final class PlaylistEditingReader: RecordingReader, DulcetPlaylistEditing {
    private(set) var playlistListeners = 0
    private(set) var playlistListenersCancelled = 0

    func editPlaylist(_ edit: DulcetPlaylistEdit, completion: @escaping @MainActor (DulcetPlaylistEditResult) -> Void) {}

    func pendingPlaylistChanges(completion: @escaping @MainActor ([DulcetPlaylistPendingChange]?) -> Void) {
        completion([])
    }

    func subscribePlaylistOutcomes(
        _ handler: @escaping @MainActor (DulcetPlaylistOutcome) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        playlistListeners += 1
        return RecordingCancellable { [weak self] in self?.playlistListenersCancelled += 1 }
    }
}

@MainActor
private final class ManualReachability: DulcetReachabilityMonitoring {
    private(set) var started = 0
    private var handler: (@MainActor (Bool, Bool, Bool) -> Void)?

    func start(_ handler: @escaping @MainActor (Bool, Bool, Bool) -> Void) {
        started += 1
        self.handler = handler
    }

    func stop() { handler = nil }

    func report(reachable: Bool, constrained: Bool = false, pathChanged: Bool = false) {
        handler?(reachable, constrained, pathChanged)
    }
}

/// Virtual time for the session's delays: nothing runs until the test advances the clock.
@MainActor
final class ManualDelays: DulcetDelayScheduling {
    private final class Entry: DulcetLibraryReaderCancellable {
        let due: Duration
        var action: (@MainActor () -> Void)?
        init(due: Duration, action: @escaping @MainActor () -> Void) {
            self.due = due
            self.action = action
        }
        func cancel() { action = nil }
    }

    private(set) var now: Duration = .zero
    private var entries: [Entry] = []

    var pending: Int { entries.filter { $0.action != nil }.count }

    func schedule(after delay: Duration, _ action: @escaping @MainActor () -> Void) -> any DulcetLibraryReaderCancellable {
        let entry = Entry(due: now + delay, action: action)
        entries.append(entry)
        return entry
    }

    func advance(by step: Duration) {
        now += step
        while let next = entries.filter({ $0.action != nil && $0.due <= now }).min(by: { $0.due < $1.due }) {
            let action = next.action
            next.action = nil
            action?()
        }
        entries.removeAll { $0.action == nil }
    }
}

@MainActor
private final class ReaderTestConnector: DulcetAccountConnecting {
    private(set) var requests: [DulcetAccountConnectRequest] = []
    private var completion: (@MainActor (DulcetAccountConnectOutcome) -> Void)?

    func connect(
        _ request: DulcetAccountConnectRequest,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        requests.append(request)
        self.completion = completion
        return ReaderTestOperation()
    }

    func complete(_ outcome: DulcetAccountConnectOutcome) {
        completion?(outcome)
        completion = nil
    }
}

@MainActor
private final class ReaderTestOperation: DulcetAccountConnectOperation {
    func cancel() {}
}

private final class ReaderTestCredentials: DulcetProviderInstanceCredentialStoring {
    private(set) var persisted: DulcetAccountConnectRequest?
    private(set) var providerInstanceID: String?

    init(persisted: DulcetAccountConnectRequest?, providerInstanceID: String?) {
        self.persisted = persisted
        self.providerInstanceID = providerInstanceID
    }

    func load() throws -> DulcetAccountConnectRequest? { persisted }
    func save(_ request: DulcetAccountConnectRequest) throws { persisted = request }
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String) throws {
        persisted = request
        self.providerInstanceID = providerInstanceID
    }
    func delete() throws { persisted = nil }
}

/// Counts every library read the legacy path would make: in reader mode there must be none.
@MainActor
private final class ForbiddenLibraryBrowser: DulcetLibraryBrowsing {
    private(set) var browses = 0

    func browse(
        _ request: DulcetLibraryBrowseRequest,
        completion: @escaping @MainActor (DulcetLibraryBrowseOutcome) -> Void
    ) -> any DulcetLibraryBrowseOperation {
        browses += 1
        return ForbiddenBrowseOperation()
    }
}

@MainActor
private final class ForbiddenBrowseOperation: DulcetLibraryBrowseOperation {
    func cancel() {}
}

/// Counts every server search the legacy search screen would make.
@MainActor
private final class ForbiddenServerSearch: DulcetServerSearching {
    private(set) var searches = 0

    func search(
        _ request: DulcetSearchPageRequest,
        completion: @escaping @MainActor (DulcetSearchPageOutcome) -> Void
    ) -> any DulcetSearchOperation {
        searches += 1
        return ForbiddenSearchOperation()
    }
}

@MainActor
private final class ForbiddenSearchOperation: DulcetSearchOperation {
    func cancel() {}
}

private let readerAccount = DulcetLibraryReaderAccount(
    providerInstanceID: "provider-reader",
    normalizedServerURL: "https://music.example.invalid",
    username: "listener",
    password: "fixture-password",
    allowLocalHTTP: false
)

private func item(
    _ kind: String = "track",
    _ rawID: String,
    title: String? = "Title",
    favourite: Bool? = nil,
    rating: Int? = nil,
    playability: String? = "streamable",
    duration: Int64? = 180_000,
    discographyGroup: String? = nil
) -> DulcetReaderItem {
    DulcetReaderItem(
        kind: kind,
        providerInstanceID: "provider-reader",
        rawID: rawID,
        title: title,
        artistName: "Artist",
        artistRawID: "artist-1",
        albumTitle: "Album",
        albumRawID: "album-1",
        year: 2001,
        genre: nil,
        durationMilliseconds: duration,
        songCount: nil,
        albumCount: nil,
        discNumber: 1,
        trackNumber: 1,
        sourceContainer: "Mp3",
        artworkKey: nil,
        owner: nil,
        favourite: favourite,
        rating: rating,
        playCount: nil,
        playability: playability,
        detailComplete: true,
        metadataMissing: false,
        discographyGroup: discographyGroup
    )!
}

@Test @MainActor
func artistHeaderCountsEveryReleaseAndAgreesWithThePublishedCount() {
    let album = item("album", "album", discographyGroup: "albums")
    let olderAlbum = item("album", "older-album")
    let otherReleases = ["epsSingles", "compilations", "appearsOn"].map {
        item("album", $0, discographyGroup: $0)
    }
    #expect(DulcetArtistDiscography.releaseCountLabel([], publishedCount: nil) == nil)
    #expect(DulcetArtistDiscography.releaseCountLabel([], publishedCount: 0) == nil)
    #expect(DulcetArtistDiscography.releaseCountLabel(otherReleases, publishedCount: nil) == "3 releases")
    #expect(DulcetArtistDiscography.releaseCountLabel([album] + otherReleases, publishedCount: nil) == "4 releases")
    #expect(DulcetArtistDiscography.releaseCountLabel([album, olderAlbum] + otherReleases, publishedCount: nil) == "5 releases")
    #expect(DulcetArtistDiscography.releaseCountLabel([album], publishedCount: 8) == "8 releases")
    #expect(DulcetStrings.artistReleaseCount(1) == "1 release")
    #expect(DulcetStrings.artistReleaseCount(5) == "5 releases")
}

private func window(
    _ items: [DulcetReaderItem],
    freshness: DulcetReaderFreshness = .live,
    coverage: String? = "complete",
    sequence: Int = 1,
    order: String = "server",
    total: Int? = nil,
    leadingOffset: Int = 0,
    anchorIndex: Int? = nil,
    anchorIsChosen: Bool = false
) -> DulcetLibraryWindow {
    DulcetLibraryWindow(
        sequence: sequence,
        freshness: freshness,
        coverage: coverage,
        total: total,
        leadingOffset: leadingOffset,
        header: nil,
        items: items,
        itemsState: "present",
        order: order,
        anchorRawID: nil,
        anchorIndex: anchorIndex,
        anchorIsChosen: anchorIsChosen
    )
}

// MARK: - Values

@Test
func freshnessCopiesEveryCachedReasonIncludingOwed() {
    let owed = DulcetReaderFreshness(kind: "cached", reason: "owed", errorKind: nil, asOfEpochMillis: 1_000)
    #expect(owed == .cached(.owed, asOf: Date(timeIntervalSince1970: 1)))
    // A screen owing a load more offers the reconnect that makes it (round 10).
    #expect(owed.offersRetry)
    #expect(!owed.isLive)
    #expect(DulcetReaderFreshness(kind: "cached", reason: "revalidating", errorKind: nil, asOfEpochMillis: nil)
        == .cached(.revalidating, asOf: nil))
    #expect(DulcetReaderFreshness(kind: "cached", reason: "failed", errorKind: "serverBusy", asOfEpochMillis: nil)
        == .cached(.failed(.serverBusy), asOf: nil))
    #expect(DulcetReaderFreshness(kind: "unavailable", reason: "notCachedOffline", errorKind: nil, asOfEpochMillis: nil)
        == .unavailable(.notCachedOffline))
    // A word the core has not taught this build is an internal failure, never "live".
    #expect(DulcetReaderErrorKind(coreName: "somethingNew") == .internalFailure)
    #expect(!DulcetReaderFreshness(kind: "cached", reason: "stale", errorKind: nil, asOfEpochMillis: nil).offersRetry)
}

@Test @MainActor
func owedAndOfflineContentSaysHowOldItIsAndWhy() {
    let now = Date(timeIntervalSince1970: 10_000)
    let owedLine = DulcetReaderCopy.freshnessLine(.cached(.owed, asOf: now.addingTimeInterval(-10)), now: now)
    #expect(owedLine?.contains(DulcetStrings.readerReasonOwed) == true)
    #expect(owedLine?.contains(DulcetStrings.readerJustNow) == true)
    #expect(DulcetReaderCopy.freshnessLine(.live) == nil)
    #expect(DulcetReaderCopy.freshnessLine(.loading) == nil)
    let unknownAge = DulcetReaderCopy.freshnessLine(.cached(.offline, asOf: nil), now: now)
    #expect(unknownAge?.contains(DulcetStrings.readerSeenUnknownAge) == true)
    let ageBelowAccountMessage = DulcetReaderCopy.freshnessLine(
        .cached(.offline, asOf: now.addingTimeInterval(-10)), now: now, includesReason: false
    )
    #expect(ageBelowAccountMessage?.contains(DulcetStrings.readerJustNow) == true)
    #expect(ageBelowAccountMessage?.localizedCaseInsensitiveContains("offline") == false)
    #expect(unknownAge?.localizedCaseInsensitiveContains("offline") == false)
    #expect(DulcetReaderCopy.unavailableLine(.notCachedOffline, subject: .album) == DulcetStrings.readerUnavailableAlbum)
}

@Test @MainActor
func aPageStatesOnlyOfflineOrAFailedRefreshInPlainWords() {
    let now = Date(timeIntervalSince1970: 10_000)
    let old = now.addingTimeInterval(-3 * 86_400)
    #expect(DulcetReaderCopy.visibleFreshnessLine(.cached(.offline, asOf: old)) == nil)
    #expect(DulcetReaderCopy.visibleFreshnessLine(.cached(.offline, asOf: nil)) == nil)
    let failed = DulcetReaderCopy.visibleFreshnessLine(.cached(.failed(.serverBusy), asOf: old))
    #expect(failed == DulcetStrings.readerRefreshFailed(DulcetStrings.readerErrorBusy))
    // A routine refresh, a changed library and a page owing rows say nothing, however old.
    for reason in [DulcetReaderCachedReason.revalidating, .stale, .owed] {
        #expect(DulcetReaderCopy.visibleFreshnessLine(.cached(reason, asOf: old)) == nil)
        #expect(DulcetReaderCopy.visibleFreshnessLine(.cached(reason, asOf: nil)) == nil)
    }
    // The visible line never carries the age or the jargon it replaced.
    for line in [DulcetStrings.readerPageOffline, failed ?? ""] {
        #expect(!line.contains(DulcetStrings.readerSeenUnknownAge))
        #expect(!line.contains(DulcetStrings.readerReasonStale))
    }
}

@Test @MainActor
func anOpenListIsStatedOnlyWhileItCannotBeExtended() {
    let items = [item("album", "a1"), item("album", "a2")]
    #expect(DulcetReaderCopy.coverageLine(window(items, coverage: "open")) == nil,
            "an open list that can extend says nothing")
    let offline = DulcetReaderCopy.coverageLine(window(
        items, freshness: .cached(.offline, asOf: nil), coverage: "open", total: 40))
    #expect(offline?.contains("40") == true)
    #expect(DulcetReaderCopy.coverageLine(window(items, coverage: "unverifiedScanning")) == nil,
            "a scan says nothing over a list that has its rows")
    #expect(DulcetReaderCopy.coverageLine(window([], coverage: "unverifiedScanning"))
        == DulcetStrings.readerCoverageScanning, "an empty list read during a scan says why it is empty")
    #expect(DulcetReaderCopy.coverageLine(window(items, coverage: "unverifiedChanging"))
        == DulcetStrings.readerCoverageChanging, "a list that may be cut short still says so")
    #expect(DulcetReaderCopy.coverageLine(window(items, coverage: "unverifiedNoEpoch")) == nil,
            "no-epoch is stated once per account, never per list")
    #expect(DulcetReaderCopy.orderLine(window(items, order: "localView")) == DulcetStrings.libraryLocalOrder)
    #expect(DulcetReaderCopy.orderLine(window(items, freshness: .cached(.offline, asOf: nil), order: "localView")) == DulcetStrings.readerAvailableOffline)
    #expect(DulcetReaderCopy.coverageLine(window(items, coverage: "open", order: "localView")) == DulcetStrings.libraryLoadedScope(items.count))
}

@Test
func queriesNameTheFacadeRequestKinds() {
    #expect(DulcetLibraryQuery.albums(.newest).request.kind == "albumList")
    #expect(DulcetLibraryQuery.albums(.newest).request.listType == "newest")
    #expect(DulcetLibraryQuery.favourites.request.kind == "starred")
    #expect(DulcetLibraryQuery.homeRow(.favourites).request.listType == "favourites")
    #expect(DulcetLibraryQuery.homeRow(.recentlyPlayed).request.listType == "recent")
    #expect(DulcetLibraryQuery.songsByGenre("Jazz").request.genre == "Jazz")
    #expect(DulcetLibraryQuery.albumsByGenre("Jazz").request == ("albumList", nil, "byGenre", "Jazz"))
    #expect(DulcetLibraryQuery.album(rawID: "al-1").request.rawID == "al-1")
}

@Test
func readerTitlesUseTheSameLocalizedFallbackAsSearch() {
    for title: String? in [nil, "", "  ", "\t\n", "A real title"] {
        let track = item("track", "untitled", title: title)
        let expected = title == "A real title" ? "A real title" : DulcetStrings.readerUntitled
        #expect(track.displayTitle == expected)
        #expect(track.playableTrack?.title == expected)
        #expect(item("track", "unknown-duration", title: title, duration: nil).playableTrack?.title == expected)
    }
}

@Test
func aTapInSongsQueuesABoundedRunAroundTheSong() {
    let songs = window((0 ..< 2_000).map { item("track", "t\($0)") }).playableTracks
    func run(_ index: Int) -> [String] { songs.songsRun(around: songs[index]).map(\.id.rawID) }
    #expect(run(1_000) == (900 ..< 1_500).map { "t\($0)" })
    #expect(run(0) == (0 ..< 500).map { "t\($0)" })
    #expect(run(1_999) == (1_899 ..< 2_000).map { "t\($0)" })
}

@Test
func anUnavailableOfflineTrackIsNeverHandedToThePlayer() {
    let offline = item("track", "t1", playability: "unavailableOffline")
    #expect(offline.isUnavailableOffline)
    #expect(offline.playableTrack?.availability == .metadataOnly)
    #expect(window([offline, item("track", "t2")]).playableTracks.map(\.id.rawID) == ["t2"])
    // An unknown duration is queueable; an offline-only refusal still applies.
    #expect(window([item("track", "t3", duration: nil)]).playableTracks.map(\.id.rawID) == ["t3"])
    #expect(window([item("track", "offline-unknown", playability: "unavailableOffline", duration: nil)]).playableTracks.isEmpty)
    #expect(item("track", "t4").playableTrack?.albumID?.rawID == "album-1")
}

@Test
func unknownDurationWaitsForTheDecoderWithoutInventingTime() throws {
    let track = try #require(item("track", "durationless", duration: nil).playableTrack)
    #expect(track.duration == nil)
    #expect(track.duration.dulcetDuration == DulcetStrings.readerTrackDurationUnknown)
    func playing(_ decoded: Duration? = nil) -> DulcetNowPlaying {
        DulcetNowPlaying(current: track, queue: [track], elapsed: .seconds(5),
            decodedDuration: decoded, isPlaying: true, outputName: "Fixture", volume: 1,
            audioFormat: .init(codec: "FLAC", sampleRateKilohertz: 44.1))
    }
    #expect(playing().duration == nil)
    #expect(playing().remaining == nil)
    #expect(playing().progressFraction == nil)
    #expect(playing(.seconds(20)).duration == .seconds(20))
    #expect(playing(.seconds(20)).remaining == .seconds(15))
    #expect(playing(.seconds(20)).progressFraction == 0.25)
    #expect(playing(.seconds(2)).remaining == .zero)
    #expect(playing(.seconds(2)).progressFraction == 1)
    #expect(playing(.zero).duration == nil)
    #expect(item("track", "zero", duration: 0).playableTrack?.duration == nil)
    #expect(item("track", "negative", duration: -1).playableTrack?.duration == nil)
}

// MARK: - The session

@Test @MainActor
func externalPlaybackAfterARefusedSwitchUsesTheReadersAccount() throws {
    let first = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "first", password: "one", allowLocalHTTP: false)
    let second = DulcetAccountConnectRequest(serverURL: first.serverURL, username: "second", password: "two", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(second, providerInstanceID: "b", serverIdentity: "home")
    try credentials.save(first, providerInstanceID: "a", serverIdentity: "home")
    let connector = ControlledAccountConnector()
    let session = DulcetLibrarySession(factory: RecordingReaderFactory(), reachability: ManualReachability())
    let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials, librarySession: session)
    source.selectSavedServer("b")
    connector.complete(.failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .invalidCredentials, serverName: "Music"))))
    source.prepareForExternalPlayback()
    #expect(connector.requests.last == first && connector.savedIdentities.last == "home")
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: first.serverURL, canonicalUsername: first.username, serverIdentity: "home")))
    #expect(credentials.providerInstanceID == "a")
    #expect(try credentials.load(providerInstanceID: "b") == second)
}

@Test @MainActor
func aSavedAccountIsReadFromTheDeviceBeforeAnyScreenSubscribes() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability)
    session.open(account: readerAccount, mode: .deviceOnly)
    let model = DulcetLibraryWindowModel(query: .albums(.alphabeticalByName))
    model.open(in: session)
    session.setForeground(false)
    session.setForeground(true)
    session.reconnect()

    let reader = try #require(factory.made.first)
    // CONF-10b: offline first, then the subscription, and nothing that reads the server.
    #expect(reader.events.first == "setOnline(false)")
    #expect(reader.events.contains("subscribeWindow"))
    #expect((reader.events.firstIndex(of: "setOnline(false)") ?? .max) < (reader.events.firstIndex(of: "subscribeWindow") ?? -1))
    #expect(!reader.events.contains("connect"))
    #expect(!reader.events.contains("reconnect"), "Try Again on a saved account is Reconnect, not a read")
    #expect(!reader.events.contains("setOnline(true)"))
    #expect(reachability.started == 1, "the saved account watches for network restoration")
}

@Test @MainActor
func aLockedPhoneInTheCarSignsInOnceTheCarShowsTheApp() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory, reachability: ManualReachability(), foreground: false)
    var asked = 0
    session.onSavedReconnectRequested = { asked += 1 }
    session.open(account: readerAccount, mode: .deviceOnly)
    session.setInFrontInCar(true)
    #expect(asked == 1)
    // In the background nothing holds the server to be away, so songs go on being asked for on a weak line.
    #expect(factory.made.first?.events.contains("setForeground(true)") == false)
    session.setForeground(true)
    session.setForeground(false)
    #expect(session.isForeground, "locking the phone changes nothing for the car")
    session.setInFrontInCar(false)
    #expect(!session.isForeground)
}

@Test @MainActor
func reconnectingTheSameAccountKeepsItsReaderAndItsScreens() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .deviceOnly)
    let model = DulcetLibraryWindowModel(query: .artists)
    model.open(in: session)
    let generation = session.readerGeneration
    session.open(account: readerAccount, mode: .connected)

    #expect(factory.made.count == 1)
    #expect(session.readerGeneration == generation, "the screens keep their rows through the reconnect")
    let reader = try #require(factory.made.first)
    #expect(Array(reader.events.suffix(2)) == ["setOnline(true)", "reconnect"])
    #expect(reachability.started == 1)
    reachability.report(reachable: false)
    #expect(reader.events.last(where: { $0.hasPrefix("setOnline") }) == "setOnline(true)", "an unreachable report waits out the grace")
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    #expect(reader.events.last == "setOnline(false)")
}

/// A stranger's server at the saved address, met on some other network: at home the saved sign-in is tried again by itself.
@Test @MainActor
func afterAnotherServerAnsweredTheNextNetworkIsAskedAgainWithoutEncryptionOnly() {
    for (address, asked) in [("http://192.0.2.7:4533", 1), ("https://music.example.invalid", 0)] {
        let reachability = ManualReachability()
        let session = DulcetLibrarySession(factory: RecordingReaderFactory(), reachability: reachability)
        var count = 0
        session.onServerIdentityChanged = { count += 1 }
        session.open(account: .init(providerInstanceID: "here", normalizedServerURL: address, username: "sam", password: "fixture",
            allowLocalHTTP: true), mode: .connected)
        reachability.report(reachable: true)
        session.rejectServerIdentity()
        reachability.report(reachable: true)
        #expect(count == 0)
        reachability.report(reachable: true, pathChanged: true)
        #expect(count == asked)
        reachability.report(reachable: false)
        reachability.report(reachable: true)
        #expect(count == asked * 2, "a short gap between two networks")
    }
}

/// A connected session over a reader whose connect succeeded, with reachability and virtual time
/// in the test's hands. `events` is what the reader is told from then on, constraint reports aside.
@MainActor
private func connectedSessionWithManualTime() throws -> (DulcetLibrarySession, ManualReachability, ManualDelays, events: () -> [String], log: () -> [String]) {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    var lines: [String] = []
    let session = DulcetLibrarySession(
        factory: factory, reachability: reachability, delays: delays, reachabilityLog: { lines.append($0) })
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
    reachability.report(reachable: true)
    let mark = reader.events.count
    return (session, reachability, delays, { reader.events.dropFirst(mark).filter { !$0.hasPrefix("setNetworkConstrained") } }, { lines })
}

// §16.14 "A reachability report is a hint": the CI album page that went offline for 4.5 s while
// its server answered (conformance run 37229956675).
@Test @MainActor
func aReachabilityBlipShorterThanTheGraceNeverTakesTheReaderOffline() throws {
    let (session, reachability, delays, events, log) = try connectedSessionWithManualTime()
    #expect(session.isOnline, "control: connected and reachable")

    reachability.report(reachable: false)
    delays.advance(by: .milliseconds(4_900))
    #expect(session.isOnline, "4.9 s into the blip the library still reads as online")
    #expect(!events().contains("setOnline(false)"), "the reader is not told during the grace: \(events())")
    reachability.report(reachable: true)
    delays.advance(by: .seconds(60))

    #expect(events().isEmpty, "a withdrawn report reaches the reader as nothing at all: \(events())")
    #expect(session.isOnline)
    #expect(delays.pending == 0, "the held report's timer is gone")
    #expect(log().contains { $0.hasPrefix("unreachable reported; held for 5000 ms") }, "\(log())")
    #expect(log().contains { $0.hasPrefix("reachable again after") && $0.hasSuffix("the reader stayed online") }, "\(log())")
}

@Test @MainActor
func anUnreachableReportThatOutlastsTheGraceTakesTheReaderOfflineAndRecoveryReconnects() throws {
    let (session, reachability, delays, events, log) = try connectedSessionWithManualTime()

    reachability.report(reachable: false)
    reachability.report(reachable: false) // a repeated report starts no second grace
    delays.advance(by: .milliseconds(4_999))
    #expect(events().isEmpty)
    delays.advance(by: .milliseconds(1))
    #expect(events() == ["setOnline(false)"], "a real loss is told when the grace ends: \(events())")
    #expect(!session.isOnline, "and the session says offline")
    #expect(log().contains { $0.contains("the reader is told and goes offline") }, "\(log())")

    reachability.report(reachable: false)
    delays.advance(by: .seconds(60))
    #expect(events() == ["setOnline(false)"], "already offline: nothing more")

    reachability.report(reachable: true)
    #expect(events() == ["setOnline(false)", "setOnline(true)", "reconnect"],
            "reachable again is told at once, and the reconnect it starts reports back to the session")
    #expect(log().last == "reachable; the reader is told and reconnects")
    for line in log() {
        #expect(!line.contains("http") && !line.contains(readerAccount.username) && !line.contains(readerAccount.password),
                "a reachability line names no server or credential: \(line)")
    }
}

@Test @MainActor
func aHeldUnreachableReportDiesWithTheConnection() throws {
    let (session, reachability, delays, events, _) = try connectedSessionWithManualTime()
    reachability.report(reachable: false)
    session.disconnect()
    #expect(events() == ["setOnline(false)"], "the disconnect's own offline")
    delays.advance(by: .seconds(60))
    #expect(events() == ["setOnline(false)"], "a report held for a connection that ended is never told: \(events())")
    #expect(delays.pending == 0)
}

@Test @MainActor
func tryAgainIsTheReconnectNeverAScreensOwnRead() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let model = DulcetLibraryWindowModel(query: .playlists)
    model.open(in: session)
    session.reconnect()
    #expect(reader.events.filter { $0 == "reconnect" }.count == 1)
    #expect(reader.windows.allSatisfy { !$0.events.contains("refresh") })

    reader.answerConnections(DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "unreachable"))
    #expect(session.connectionFailure == .unreachable)
    session.reconnect()
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: true, discardedPendingChanges: 0, errorKind: nil))
    #expect(session.connectionFailure == nil)
    #expect(session.serverReportsNoEpoch)
}

@Test @MainActor
func myLibraryDetectionStartsAfterTheFirstSuccessfulConnectionOfEachReader() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    let live = DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: true, discardedPendingChanges: 0, errorKind: nil)
    session.open(account: readerAccount, mode: .connected)
    let first = try #require(factory.made.first)
    first.answerConnections(DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "unreachable"))
    #expect(first.libraryRefreshes == 0)

    session.reconnect()
    first.answerConnections(live)
    #expect(first.libraryRefreshes == 1, "The first successful connection starts My Library detection")

    session.reconnect()
    first.answerConnections(live)
    #expect(first.libraryRefreshes == 2, "Reconnect retries My Library detection while availability is still unknown")

    first.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    session.reconnect()
    first.answerConnections(live)
    #expect(first.libraryRefreshes == 3, "Reconnect refreshes My Library again when the server supports it")

    first.libraryHandler?(DulcetMyLibrarySnapshot(availability: .unavailable))
    session.reconnect()
    first.answerConnections(live)
    #expect(first.libraryRefreshes == 3, "Reconnect skips My Library once the server is known to lack it")

    let other = DulcetLibraryReaderAccount(
        providerInstanceID: "provider-reader",
        normalizedServerURL: "https://music.example.invalid",
        username: "another-listener",
        password: "changed-password",
        allowLocalHTTP: false
    )
    session.open(account: other, mode: .connected)
    first.finishClose()
    let second = try #require(factory.made.last)
    #expect(second !== first)
    second.answerConnections(live)
    #expect(second.libraryRefreshes == 1, "A newly opened reader starts its own detection")
}

@Test @MainActor
func rejectedReaderIgnoresHeldSuccessAndRequiresNegotiationBeforeANewLifetime() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    var negotiations = 0
    session.onSavedReconnectRequested = { negotiations += 1 }
    session.open(account: readerAccount, mode: .connected)
    let old = try #require(factory.made.first)
    #expect(old.connectCompletions.count == 1)
    session.rejectServerIdentity()
    #expect(old.events.contains("rejectIdentity"))
    #expect(!session.isOnline)
    #expect(session.connectionFailure == .serverIdentityChanged)
    let refreshes = old.libraryRefreshes
    old.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: true, discardedPendingChanges: 0, errorKind: nil))
    #expect(!session.isOnline, "A held successful callback cannot reopen rejected authority")
    #expect(session.connectionFailure == .serverIdentityChanged)
    #expect(old.libraryRefreshes == refreshes)
    let reconnects = old.events.filter { $0 == "reconnect" }.count
    session.reconnect()
    #expect(negotiations == 1)
    #expect(old.events.filter { $0 == "reconnect" }.count == reconnects)
    session.open(account: readerAccount, mode: .connected)
    #expect(factory.made.count == 1, "The accepted lifetime must wait for the old reader thread")
    #expect(old.events.last == "close")
    old.finishClose()
    #expect(factory.made.count == 2)
    #expect(factory.made.last !== old)
    #expect(session.connectionFailure == nil)
}

@Test @MainActor
func anotherAccountsReaderIsMadeOnlyOnceTheOldOneHasStopped() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let first = try #require(factory.made.first)
    let other = DulcetLibraryReaderAccount(
        providerInstanceID: "provider-reader",
        normalizedServerURL: "https://music.example.invalid",
        username: "listener",
        password: "changed-password",
        allowLocalHTTP: false
    )
    session.open(account: other, mode: .connected)
    #expect(first.events.last == "close")
    #expect(factory.made.count == 1, "two readers over one namespace would write one cache from two threads")
    first.finishClose()
    #expect(factory.made.count == 2)
    #expect(factory.made.last?.account == other)
}

#if os(macOS)
/// A page opened again starts with the rows it last showed, and only for the account whose rows they are:
/// the session names the next account while an open page still holds the last one's.
@Test @MainActor
func aPageLeftBeforeStartsWithItsLastRowsForItsOwnAccountOnly() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let songs = [item("track", "t1"), item("track", "t2")]
    func opened() -> DulcetLibraryWindowModel {
        let model = DulcetLibraryWindowModel(query: .songs)
        model.open(in: session)
        return model
    }
    let left = opened()
    #expect(left.window == nil)
    reader.windows.last?.publish(window(songs))
    left.close()

    let again = opened()
    #expect(again.window?.items.map(\.id.rawID) == ["t1", "t2"], "the page does not pass through an empty one")
    reader.windows.last?.publish(window([], freshness: .loading, coverage: nil))
    #expect(again.window?.items.count == 2, "a reader still looking has nothing better to show")
    reader.windows.last?.publish(window([songs[1]], sequence: 2))
    #expect(again.window?.items.map(\.id.rawID) == ["t2"])

    let other = DulcetLibraryReaderAccount(
        providerInstanceID: "provider-other", normalizedServerURL: "https://other.example.invalid",
        username: "listener", password: "password", allowLocalHTTP: false)
    session.open(account: other, mode: .connected)
    again.close()
    #expect(opened().window == nil, "one account's rows were kept for another")
    reader.finishClose()
    let page = opened()
    factory.made.last?.windows.last?.publish(window(songs))
    page.close()
    let signedOut = try #require(factory.made.last)
    session.close()
    signedOut.finishClose()
    session.open(account: other, mode: .connected)
    #expect(session.account == other)
    #expect(opened().window == nil, "an account signed out left its rows behind")
}
#endif

@Test @MainActor
func closeCompletesOnlyAfterTheReadersThreadStopped() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    var closed = false
    session.close { closed = true }
    #expect(!closed, "the account's rows may go only once the reader has stopped")
    reader.finishClose()
    #expect(closed)
    #expect(session.mode == .none)
}

@Test @MainActor
func aFavouriteShowsAtOnceIsHeldWhenRefusedAndClearsWhenSaved() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let id = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t1")
    let target = DulcetFavouriteTarget(kind: .track, id: id)

    #expect(!session.isFavourite(id, published: false))
    #expect(session.toggleFavourite(target, published: false))
    #expect(session.isFavourite(id, published: false), "the tap shows before any request")
    #expect(session.favouriteState(target) == .pending)
    #expect(reader.favourites.last?.1 == true)

    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "held", targetKind: "track", rawID: "t1", field: "favourite", errorKind: "forbidden"))
    #expect(session.favouriteState(target) == .held(.forbidden))
    #expect(session.notice != nil)

    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "saved", targetKind: "track", rawID: "t1", field: "favourite", errorKind: nil))
    #expect(session.favouriteState(target) == .settled)

    reader.acceptsFavourites = false
    #expect(!session.setFavourite(target, favourite: false))
    #expect(session.notice?.message == DulcetStrings.readerChangeNotRecorded)
}

@Test @MainActor
func aRatingShowsAtOnceIsHeldWhenRefusedAndClearsWhenSaved() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let id = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t1")
    let target = DulcetFavouriteTarget(kind: .track, id: id)

    #expect(session.rating(id, published: 2) == 2)
    #expect(session.setRating(target, rating: 4))
    #expect(session.rating(id, published: 2) == 4, "the rating shows before any request")
    #expect(session.ratingState(target) == .pending)
    #expect(reader.ratings.map(\.1) == [4])
    #expect(reader.ratings.first?.0 == target, "the send names the rated track")
    #expect(session.favouriteState(target) == .settled, "a rating is not a pending favourite")

    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "held", targetKind: "track", rawID: "t1", field: "rating", errorKind: "forbidden"))
    #expect(session.ratingState(target) == .held(.forbidden))
    #expect(session.rating(id, published: 2) == 4, "a held rating is still the person's")
    #expect(session.notice != nil)

    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "saved", targetKind: "track", rawID: "t1", field: "rating", errorKind: nil))
    #expect(session.ratingState(target) == .settled)
    #expect(session.rating(id, published: nil) == 4, "the saved rating stays where no row shows it")

    // 0 removes the rating, through the same outbox.
    #expect(session.setRating(target, rating: 0))
    #expect(reader.ratings.map(\.1) == [4, 0])
    #expect(session.rating(id, published: 4) == 0, "the removal shows before any request")

    // Anything else is refused here and nothing is sent.
    #expect(!session.setRating(target, rating: 6))
    #expect(!session.setRating(target, rating: -1))
    #expect(reader.ratings.count == 2)

    reader.acceptsFavourites = false
    #expect(!session.setRating(target, rating: 3))
    #expect(session.notice?.message == DulcetStrings.readerChangeNotRecorded)
}

@Test @MainActor
func aRatingOutcomeNeverSettlesAFavouriteOfTheSameTrack() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let id = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t1")
    let target = DulcetFavouriteTarget(kind: .track, id: id)
    #expect(session.setFavourite(target, favourite: true))
    #expect(session.setRating(target, rating: 5))

    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "saved", targetKind: "track", rawID: "t1", field: "rating", errorKind: nil))
    #expect(session.ratingState(target) == .settled)
    #expect(session.favouriteState(target) == .pending, "the heart's own send has not ended")

    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "saved", targetKind: "track", rawID: "t1", field: "favourite", errorKind: nil))
    #expect(session.favouriteState(target) == .settled)
}

@Test @MainActor
func aRatingThatIsNotSavedOrSupersededShowsTheServersValueAgain() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let id = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t1")
    let target = DulcetFavouriteTarget(kind: .track, id: id)

    for (kind, error, server) in [("notSaved", "forbidden", nil), ("superseded", nil, 2), ("notRecorded", nil, nil)] as [(String, String?, Int?)] {
        #expect(session.setRating(target, rating: 5))
        #expect(session.rating(id, published: 1) == 5)
        reader.outcomeHandler?(DulcetFavouriteOutcome(
            kind: kind, targetKind: "track", rawID: "t1", field: "rating", errorKind: error, serverValue: server))
        #expect(session.ratingState(target) == .settled, "\(kind)")
        #expect(session.rating(id, published: 1) == 1, "\(kind): the row's server value shows again")
        #expect(session.notice != nil, "\(kind): the person is told")
    }
    // No screen of this session ever published t1: the tapped value is never taken for the
    // server's, and a failed change leaves it unknown, not 0. A superseding value is the server's.
    #expect(session.rating(id, published: nil) == 2, "superseded: the server's value wins")
}

@Test @MainActor
func aTrackNoScreenHasPublishedHasAnUnknownRatingNeverZero() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let id = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "queued")
    let target = DulcetFavouriteTarget(kind: .track, id: id)
    #expect(session.rating(id, published: nil) == nil, "a restored queue's track is unknown")
    #expect(DulcetRating.adjusted(session.rating(id, published: nil), increment: true) == nil,
            "no relative step from an unknown rating")
    #expect(session.setRating(target, rating: 3), "an absolute rating is still allowed")
    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "notSaved", targetKind: "track", rawID: "queued", field: "rating", errorKind: "forbidden"))
    #expect(session.rating(id, published: nil) == nil, "a refused change leaves it unknown, not the tap and not 0")
}

/// The order that exposed the defect: the core's flush republishes every open screen BEFORE it
/// tells the outcome, so the screen has already recorded the server's value when the outcome
/// arrives, and the outcome must not erase it.
@Test @MainActor
func aServerValueRepublishedBeforeTheOutcomeIsKeptAndIsWhatAnAdjustStepsFrom() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let model = DulcetLibraryWindowModel(query: .albums(.newest))
    model.open(in: session)
    let subscription = try #require(reader.windows.first)
    let id = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t1")
    let target = DulcetFavouriteTarget(kind: .track, id: id)

    // Superseded: the person steps 3 to 4 while another device set 5.
    subscription.publish(window([item("track", "t1", rating: 3)], sequence: 1))
    #expect(session.setRating(target, rating: 4))
    subscription.publish(window([item("track", "t1", rating: 4)], sequence: 2)) // the overlay
    #expect(session.knownRatings[DulcetFavouriteKey(target)] == 3, "the overlay is not the server's value")
    subscription.publish(window([item("track", "t1", rating: 5)], sequence: 3)) // republished first
    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "superseded", targetKind: "track", rawID: "t1", field: "rating", errorKind: nil, serverValue: 5))
    #expect(session.rating(id, published: nil) == 5, "Now Playing shows the server's 5, not empty stars")
    #expect(DulcetRating.adjusted(session.rating(id, published: nil), increment: false) == 4,
            "the next step goes from 5, never from a fabricated 0")

    // Not saved: the republish shows the server's 3 again before the outcome.
    subscription.publish(window([item("track", "t1", rating: 3)], sequence: 4))
    #expect(session.setRating(target, rating: 1))
    subscription.publish(window([item("track", "t1", rating: 1)], sequence: 5)) // the overlay
    subscription.publish(window([item("track", "t1", rating: 3)], sequence: 6)) // republished first
    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "notSaved", targetKind: "track", rawID: "t1", field: "rating", errorKind: "forbidden"))
    #expect(session.rating(id, published: nil) == 3)

    // Saved: the value set is what the server holds.
    #expect(session.setRating(target, rating: 2))
    subscription.publish(window([item("track", "t1", rating: 2)], sequence: 7))
    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "saved", targetKind: "track", rawID: "t1", field: "rating", errorKind: nil, value: 2))
    #expect(session.rating(id, published: nil) == 2)
}

/// Two taps before the first is answered: Saved(4) says what the server holds, and says nothing
/// about the 5 still on its way. The 5 stays shown -- and held, when it is held -- until its own
/// outcome; the 4 becomes what the server is known to hold.
@Test @MainActor
func aSavedEarlierRatingNeitherDropsNorUnholdsTheLaterOneStillOnItsWay() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let id = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t1")
    let target = DulcetFavouriteTarget(kind: .track, id: id)

    #expect(session.setRating(target, rating: 4))
    #expect(session.setRating(target, rating: 5))
    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "held", targetKind: "track", rawID: "t1", field: "rating", errorKind: "forbidden"))
    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "saved", targetKind: "track", rawID: "t1", field: "rating", errorKind: nil, value: 4))
    #expect(session.rating(id, published: nil) == 5, "the later tap still shows")
    #expect(session.ratingState(target) == .held(.forbidden), "and is still held, and said to be")
    #expect(session.knownRatings[DulcetFavouriteKey(target)] == 4, "the earlier value is what the server holds now")

    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "saved", targetKind: "track", rawID: "t1", field: "rating", errorKind: nil, value: 5))
    #expect(session.rating(id, published: nil) == 5)
    #expect(session.ratingState(target) == .settled, "its own outcome settles it")
    #expect(session.knownRatings[DulcetFavouriteKey(target)] == 5)
}

/// Tap 4, tap 5, then the overlay publication of the 4 arrives late: it is this session's own
/// value, not the server's, so it is not recorded as what the server holds -- the refusal that
/// follows returns the stars to the server's 2.
@Test @MainActor
func aLateOverlayOfAnEarlierTapIsNeverTakenAsTheServersRating() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let model = DulcetLibraryWindowModel(query: .albums(.newest))
    model.open(in: session)
    let subscription = try #require(reader.windows.first)
    let id = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t1")
    let target = DulcetFavouriteTarget(kind: .track, id: id)

    subscription.publish(window([item("track", "t1", rating: 2)], sequence: 1))
    #expect(session.setRating(target, rating: 4))
    #expect(session.setRating(target, rating: 5))
    subscription.publish(window([item("track", "t1", rating: 4)], sequence: 2)) // the first tap's overlay, late
    #expect(session.knownRatings[DulcetFavouriteKey(target)] == 2, "an earlier tap's overlay is not the server's value")
    subscription.publish(window([item("track", "t1", rating: 5)], sequence: 3)) // the latest overlay
    #expect(session.knownRatings[DulcetFavouriteKey(target)] == 2)
    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "notSaved", targetKind: "track", rawID: "t1", field: "rating", errorKind: "forbidden"))
    #expect(session.rating(id, published: nil) == 2, "refused, the stars show the server's 2, never a tap")

    // Settled, a publication is the server's again, whatever it shows.
    subscription.publish(window([item("track", "t1", rating: 4)], sequence: 4))
    #expect(session.knownRatings[DulcetFavouriteKey(target)] == 4, "once nothing is pending, the tapped values are forgotten")
}

@Test @MainActor
func theScreensTellTheSessionEachTracksRatingForNowPlaying() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let model = DulcetLibraryWindowModel(query: .albums(.newest))
    model.open(in: session)
    let subscription = try #require(reader.windows.first)
    subscription.publish(window([item("track", "t1", rating: 3), item("track", "t2")]))
    let t1 = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t1")
    let t2 = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t2")
    #expect(session.knownRatings[DulcetFavouriteKey(kind: .track, id: t1)] == 3)
    #expect(session.knownRatings[DulcetFavouriteKey(kind: .track, id: t2)] == nil, "a rating the server never gave is not a zero")
    #expect(session.rating(t1, published: nil) == 3)
}

@Test @MainActor
func nowPlayingOffersStarsOnlyWhileTheReaderHoldsThePlayingTracksAccount() throws {
    let saved = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let factory = RecordingReaderFactory()
    let (store, session, _) = readerModeStore(
        persisted: saved, providerInstanceID: "provider-reader", factory: factory)
    let ours = try #require(item("track", "t1", rating: 2).playableTrack)
    let theirs = try #require(DulcetReaderItem(
        kind: "track", providerInstanceID: "another-server", rawID: "t9", title: "Elsewhere",
        artistName: nil, artistRawID: nil, albumTitle: nil, albumRawID: nil, year: nil, genre: nil,
        durationMilliseconds: 60_000, songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil,
        sourceContainer: "Mp3", artworkKey: nil, owner: nil, favourite: nil, rating: 5, playCount: nil,
        playability: "streamable", detailComplete: true, metadataMissing: false
    )?.playableTrack)

    #expect(store.nowPlayingRating(for: theirs) == nil, "another account's track cannot be rated here")
    let offered = try #require(store.nowPlayingRating(for: ours))
    #expect(offered.target == DulcetFavouriteTarget(kind: .track, id: ours.id))
    #expect(offered.published == nil, "no screen has shown its rating yet")

    #expect(offered.published == nil && session.rating(ours.id, published: offered.published) == nil,
            "unknown, not unrated")
    #expect(session.setRating(offered.target, rating: 4))
    #expect(session.rating(ours.id, published: store.nowPlayingRating(for: ours)?.published) == 4,
            "the stars read what the person set")
    #expect(try #require(factory.made.first).ratings.map(\.1) == [4])

    let signedOut = DulcetPresentationStore(source: DulcetDeterministicDataSource(initialState: .nowPlaying))
    #expect(signedOut.nowPlayingRating(for: ours) == nil, "no reader session, no stars")
}

@Test
func theStarsRateRemoveAndAdjustWithinZeroToFive() {
    #expect(DulcetRating.value(pressing: 3, current: 0) == 3)
    #expect(DulcetRating.value(pressing: 3, current: 5) == 3)
    #expect(DulcetRating.value(pressing: 3, current: 3) == 0, "pressing the rating again removes it")
    #expect(DulcetRating.adjusted(0, increment: true) == 1)
    #expect(DulcetRating.adjusted(5, increment: true) == 5, "never past five")
    #expect(DulcetRating.adjusted(0, increment: false) == 0, "never below none")
    #expect(DulcetRating.adjusted(3, increment: false) == 2)
    #expect(DulcetRating.stars.map { DulcetRating.isFilled(star: $0, rating: 2) } == [true, true, false, false, false])
    #expect(DulcetRating.accessibilityValue(rating: 0, state: .settled) == "Not rated")
    #expect(DulcetRating.accessibilityValue(rating: nil, state: .settled) == "Rating unknown")
    #expect(DulcetRating.stars.allSatisfy { !DulcetRating.isFilled(star: $0, rating: nil) }, "unknown fills nothing")
    #expect(DulcetRating.adjusted(nil, increment: true) == nil && DulcetRating.adjusted(nil, increment: false) == nil)
    #expect(DulcetRating.value(pressing: 3, current: nil) == 3, "a press is absolute")
    #expect(DulcetRating.accessibilityValue(rating: 1, state: .settled) == "1 star")
    #expect(DulcetRating.accessibilityValue(rating: 4, state: .pending) == "4 stars, Waiting to send")
    #expect(DulcetRating.accessibilityValue(rating: 4, state: .held(.forbidden)) == "4 stars, Not sent yet")
    #expect(DulcetRating.starLabel(star: 2, current: 4) == "Rate 2 stars")
    #expect(DulcetRating.starLabel(star: 1, current: 0) == "Rate 1 star")
    #expect(DulcetRating.starLabel(star: 4, current: 4) == "Remove Rating")
}

@Test @MainActor
func aWindowReportsItsViewportAndExtendsOncePerLength() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let model = DulcetLibraryWindowModel(query: .albums(.newest))
    model.open(in: session)
    let subscription = try #require(reader.windows.first)
    let items = (0 ..< 10).map { item("album", "a\($0)") }
    subscription.publish(window(items, coverage: "open"))
    for index in 0 ..< 10 { model.rowAppeared(index) }
    await Task.yield()
    await Task.yield()
    #expect(subscription.events.contains("viewport(0,9)"))
    #expect(subscription.events.filter { $0 == "loadMore" }.count == 1)
    model.rowDisappeared(0)
    await Task.yield()
    await Task.yield()
    #expect(subscription.events.filter { $0 == "loadMore" }.count == 1, "the same end is asked for once")
    subscription.publish(window(items + [item("album", "a10")], coverage: "complete", sequence: 2))
    model.rowAppeared(10)
    await Task.yield()
    await Task.yield()
    #expect(subscription.events.filter { $0 == "loadMore" }.count == 1, "a complete list does not extend")
}

#if os(macOS)
/// Drives the production Songs page in a native viewport. Calling rowAppeared manually would
/// miss an eager SwiftUI container reporting every offscreen row as visible.
@Suite(.serialized)
@MainActor
struct MacLibrarySongsViewportTests {
    @Test
    func songsPaginationFollowsTheNativeViewportAndReachesTheEndOnlyAfterScrolling() async throws {
        let factory = RecordingReaderFactory()
        let session = DulcetLibrarySession(factory: factory)
        session.open(account: readerAccount, mode: .connected)
        let reader = try #require(factory.made.first)
        let rows = (0..<314).map { item("track", "viewport-song-\($0)", title: "Song \($0)") }
        reader.onWindowSubscription = { subscription in
            if subscription.query == .songs {
                subscription.publish(window(rows, coverage: "open"))
            }
        }
        let store = DulcetPresentationStore(source: SystemActionTestSource(session))
        let hosting = NSHostingView(rootView: DulcetLibrarySongsPage(downloaded: false).environment(store))
        let nativeWindow = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 400, height: 800),
            styleMask: [.titled, .closable], backing: .buffered, defer: false
        )
        nativeWindow.isReleasedWhenClosed = false
        nativeWindow.contentView = hosting
        nativeWindow.makeKeyAndOrderFront(nil)
        defer {
            nativeWindow.close()
            session.close()
        }

        // Let layout and lifecycle callbacks settle before checking the negative witness.
        // This is real SwiftUI onAppear -> model -> subscription delivery, with no synthetic
        // viewport calls and no scroll before the first assertion.
        for _ in 0..<60 { try await settleNativeLayout(hosting) }
        let subscription = try #require(reader.windows.first { $0.query == .songs })
        let firstViewport = try #require(subscription.viewports.first,
            "The hosted Songs page must actually report visible rows")
        #expect(firstViewport.first == 0)
        #expect(subscription.viewports.allSatisfy { $0.last < rows.count - 1 },
            "A 400 by 800 viewport must not report the final offscreen song before scrolling")
        #expect(!subscription.events.contains("loadMore"),
            "Initial layout must not page through the catalogue using offscreen row appearances")

        let scrollView = try #require(nativeScrollViews(in: hosting).first { scroll in
            (scroll.documentView?.bounds.height ?? 0) > scroll.contentView.bounds.height * 3
        }, "The real page must have a scrollable document longer than its viewport")
        let document = try #require(scrollView.documentView)
        let bottom = document.isFlipped
            ? max(document.bounds.minY, document.bounds.maxY - scrollView.contentView.bounds.height)
            : document.bounds.minY
        scrollView.contentView.scroll(to: NSPoint(x: 0, y: bottom))
        scrollView.reflectScrolledClipView(scrollView.contentView)
        for _ in 0..<100 {
            try await settleNativeLayout(hosting)
            if subscription.viewports.contains(where: { $0.last == rows.count - 1 }),
               subscription.events.contains("loadMore") { break }
        }
        #expect(subscription.viewports.contains { $0.first > firstViewport.first && $0.last == rows.count - 1 },
            "Native scrolling must move the reported viewport to the final songs")
        #expect(subscription.events.filter { $0 == "loadMore" }.count == 1,
            "The open window requests its next page once when its real end comes on screen")
    }

    private func settleNativeLayout(_ hosting: NSView) async throws {
        hosting.layoutSubtreeIfNeeded()
        hosting.displayIfNeeded()
        try await Task.sleep(for: .milliseconds(20))
    }

    private func nativeScrollViews(in view: NSView) -> [NSScrollView] {
        (view as? NSScrollView).map { [$0] } ?? view.subviews.flatMap(nativeScrollViews)
    }
}
#endif

/// Lets the model's scheduled viewport report run.
@MainActor
private func settle() async {
    await Task.yield()
    await Task.yield()
}

@Test @MainActor
func aListReadWhileTheServerScansOrReportsNoEpochStillGrowsAtItsEnd() async throws {
    // §16.12: pages read while the server scans append unguarded, and a server with no stamp is
    // read the same way; refusing to ask for them would freeze the list at its first pages.
    for coverage in ["unverifiedScanning", "unverifiedNoEpoch"] {
        let factory = RecordingReaderFactory()
        let session = DulcetLibrarySession(factory: factory)
        session.open(account: readerAccount, mode: .connected)
        let reader = try #require(factory.made.first)
        let model = DulcetLibraryWindowModel(query: .albums(.newest))
        model.open(in: session)
        let subscription = try #require(reader.windows.first)
        let items = (0 ..< 10).map { item("album", "a\($0)") }
        subscription.publish(window(items, coverage: coverage))
        for index in 0 ..< 10 { model.rowAppeared(index) }
        await settle()
        #expect(subscription.events.filter { $0 == "loadMore" }.count == 1, "\(coverage) grows at its end")
    }
}

@Test @MainActor
func onlyAListThatCanStillGrowAsksForMore() async throws {
    // The control: a complete list has nothing more, and one whose stamp kept moving waits for the
    // next epoch reading to rebase it.
    for coverage in ["complete", "unverifiedChanging"] {
        let factory = RecordingReaderFactory()
        let session = DulcetLibrarySession(factory: factory)
        session.open(account: readerAccount, mode: .connected)
        let reader = try #require(factory.made.first)
        let model = DulcetLibraryWindowModel(query: .albums(.newest))
        model.open(in: session)
        let subscription = try #require(reader.windows.first)
        let items = (0 ..< 10).map { item("album", "a\($0)") }
        subscription.publish(window(items, coverage: coverage))
        for index in 0 ..< 10 { model.rowAppeared(index) }
        await settle()
        #expect(!subscription.events.contains("loadMore"), "\(coverage) does not grow")
    }
}

@Test @MainActor
func aRebasedWindowOfTheSameLengthWhoseEndIsOnScreenAsksForMoreAgain() async throws {
    // A rebase re-reads the viewport's pages: the new window can hold as many rows as the old one,
    // starting deeper (§16.12). Its end is on screen and nothing is left to scroll, so it must ask
    // for the next page even though the length did not change.
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let model = DulcetLibraryWindowModel(query: .albums(.newest))
    model.open(in: session)
    let subscription = try #require(reader.windows.first)
    let first = (0 ..< 4).map { item("album", "a\($0)") }
    subscription.publish(window(first, coverage: "open"))
    for index in 0 ..< 4 { model.rowAppeared(index) }
    await settle()
    #expect(subscription.events.filter { $0 == "loadMore" }.count == 1)
    // The check fired on that page: the window is rebased to the four rows on screen, deeper.
    for index in 0 ..< 4 { model.rowDisappeared(index) }
    let rebased = (4 ..< 8).map { item("album", "a\($0)") }
    subscription.publish(window(rebased, coverage: "open", sequence: 2, leadingOffset: 4))
    for index in 0 ..< 4 { model.rowAppeared(index) }
    await settle()
    #expect(subscription.events.filter { $0 == "loadMore" }.count == 2, "the rebased window grows")
    // A publication that changes only freshness (a failed page) asks for nothing, or a failing page
    // would be asked for in a loop.
    subscription.publish(window(
        rebased, freshness: .cached(.failed(.serverBusy), asOf: nil), coverage: "open",
        sequence: 3, leadingOffset: 4))
    await settle()
    #expect(subscription.events.filter { $0 == "loadMore" }.count == 2, "freshness alone asks for nothing")
}

/// A Songs model on a stub reader, with a screen 400 points tall that starts 100 points down.
@MainActor
private func songsModel(
    _ items: [DulcetReaderItem], leadingOffset: Int
) throws -> (DulcetLibraryWindowModel, RecordingWindow, DulcetLibrarySession) {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let model = DulcetLibraryWindowModel(query: .songs)
    model.open(in: session)
    let subscription = try #require(factory.made.first?.windows.first)
    subscription.publish(window(items, coverage: "open", leadingOffset: leadingOffset))
    model.listFrame = CGRect(x: 0, y: 100, width: 300, height: 400)
    return (model, subscription, session)
}

@Test @MainActor
func aJumpReportsTheNewRowsThoughTheOldOnesLeaveAfterThem() async throws {
    let old = (0 ..< 10).map { item("track", "old\($0)") }
    let new = (0 ..< 50).map { item("track", "new\($0)") }
    let (model, subscription, session) = try songsModel(old, leadingOffset: 0)
    defer { session.close() }
    for (index, row) in old.enumerated() { model.rowAppeared(index, id: row.id) }
    await settle()
    subscription.publish(window(
        new, coverage: "open", sequence: 2, leadingOffset: 300, anchorIndex: 20, anchorIsChosen: true))
    #expect(model.anchorRequest == DulcetListAnchorRequest(id: new[20].id, sequence: 2, isChosen: true))
    for index in 20 ..< 30 { model.rowAppeared(index, id: new[index].id) }
    for row in old { model.rowDisappeared(id: row.id) }
    await settle()
    #expect(subscription.events.last == "viewport(20,29)")
    #expect(!subscription.events.contains("loadBefore"), "the letter is nowhere near the window's start")
}

@Test @MainActor
func rowsArrivingAboveHoldTheRowNearestAPlaceTheListCanScrollTo() async throws {
    let rows = (0 ..< 40).map { item("track", "row\($0)") }
    let (model, subscription, session) = try songsModel(Array(rows[20...]), leadingOffset: 20)
    defer { session.close() }
    // Rows 60 points tall. The first starts 12 points behind the title bar, the fourth is 2 points off
    // the middle, and the seventh ends 8 points below the screen.
    for index in 0 ..< 7 {
        model.rowAppeared(index, id: rows[20 + index].id)
        model.rowMoved(id: rows[20 + index].id, to: CGRect(x: 0, y: 88 + 60 * CGFloat(index), width: 300, height: 60))
    }
    subscription.publish(window(rows, coverage: "open", sequence: 2, leadingOffset: 0, anchorIndex: 20))
    #expect(model.anchorRequest
        == DulcetListAnchorRequest(id: rows[23].id, sequence: 2, alignment: .middle))
    await settle()
    #expect(subscription.events.last == "viewport(20,26)")
}

@Test @MainActor
func rowsArrivingRightAfterAJumpKeepTheLetterAtTheTop() async throws {
    let rows = (0 ..< 40).map { item("track", "row\($0)") }
    let (model, subscription, session) = try songsModel([item("track", "elsewhere")], leadingOffset: 90)
    defer { session.close() }
    subscription.publish(window(
        Array(rows[20...]), coverage: "open", sequence: 2, leadingOffset: 20, anchorIndex: 2, anchorIsChosen: true))
    // The list has not scrolled yet: the letter is still at the bottom of the screen.
    model.rowAppeared(2, id: rows[22].id)
    model.rowMoved(id: rows[22].id, to: CGRect(x: 0, y: 440, width: 300, height: 60))
    subscription.publish(window(rows, coverage: "open", sequence: 3, leadingOffset: 0, anchorIndex: 20))
    #expect(model.anchorRequest == DulcetListAnchorRequest(id: rows[22].id, sequence: 3, isChosen: true))
}

@Test @MainActor
func aRefreshThatMovesNothingOrAddsAtTheStartLeavesTheListAlone() async throws {
    let rows = (0 ..< 20).map { item("track", "row\($0)") }
    let (model, subscription, session) = try songsModel(rows, leadingOffset: 0)
    defer { session.close() }
    for index in 0 ..< 7 { model.rowAppeared(index, id: rows[index].id) }
    subscription.publish(window(rows, coverage: "open", sequence: 2, anchorIndex: 0))
    #expect(model.anchorRequest == nil, "nothing moved")
    subscription.publish(window([item("track", "added")] + rows, coverage: "open", sequence: 3, anchorIndex: 1))
    #expect(model.anchorRequest == nil, "a new first row shows at the start of the list")
    // Control: the same publication further down the list does ask it to hold its place.
    for index in 0 ..< 3 { model.rowDisappeared(id: rows[index].id) }
    subscription.publish(window(
        [item("track", "another"), item("track", "added")] + rows, coverage: "open", sequence: 4, anchorIndex: 5))
    #expect(model.anchorRequest == DulcetListAnchorRequest(id: rows[3].id, sequence: 4))
}

@MainActor @Observable
private final class ShownFreshness { var value: DulcetReaderFreshness? = .cached(.offline, asOf: nil) }

/// Counts how many times SwiftUI makes the view: once for as long as it stays the same view.
private struct BuildCounter: View {
    final class Token: ObservableObject {
        init(_ built: () -> Void) { built() }
    }
    @StateObject private var token: Token
    init(built: @escaping () -> Void) { _token = StateObject(wrappedValue: Token(built)) }
    var body: some View { Text(verbatim: "\(ObjectIdentifier(token).hashValue)") }
}

private struct FreshnessHost: View {
    let shown: ShownFreshness
    let built: () -> Void
    var body: some View { BuildCounter(built: built).dulcetReaderFreshness(shown.value) }
}

#if !os(tvOS)
/// A view in a window of its own, laid out as an iPhone screen.
@MainActor
private final class HostedPage {
#if os(macOS)
    typealias Scroller = NSScrollView
    private let view: NSView
    private let window: NSWindow
    init(_ page: some View) {
        view = NSHostingView(rootView: page)
        window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 393, height: 852), styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.contentView = view
    }
    func close() { window.close() }
    private func layOut() { view.layoutSubtreeIfNeeded() }
    private static func reach(_ scroller: Scroller) -> CGSize { scroller.documentView?.frame.size ?? .zero }
    private static func offset(_ scroller: Scroller) -> CGPoint { scroller.contentView.bounds.origin }
    private static func scroll(_ scroller: Scroller, to point: CGPoint) {
        scroller.contentView.scroll(to: point)
        scroller.reflectScrolledClipView(scroller.contentView)
    }
#else
    typealias Scroller = UIScrollView
    private let view: UIView
    private let window: UIWindow
    init(_ page: some View) {
        let controller = UIHostingController(rootView: page)
        view = controller.view
        window = UIWindow(frame: CGRect(x: 0, y: 0, width: 393, height: 852))
        window.rootViewController = controller
        window.makeKeyAndVisible()
    }
    func close() { window.isHidden = true }
    private func layOut() { view.layoutIfNeeded() }
    private static func reach(_ scroller: Scroller) -> CGSize { scroller.contentSize }
    private static func offset(_ scroller: Scroller) -> CGPoint { scroller.contentOffset }
    private static func scroll(_ scroller: Scroller, to point: CGPoint) { scroller.setContentOffset(point, animated: false) }
#endif

    func settle() async throws {
        for _ in 0 ..< 15 {
            layOut()
            try await Task.sleep(for: .milliseconds(20))
        }
    }

    /// The scroll view that has more than two screens to scroll.
    func scroller() -> Scroller? {
        var waiting = [view]
        while !waiting.isEmpty {
            let next = waiting.removeFirst()
            if let scroller = next as? Scroller {
                if Self.reach(scroller).height > 1_704 { return scroller }
            }
            waiting += next.subviews
        }
        return nil
    }

    func place() -> CGFloat? { scroller().map { Self.offset($0).y } }

    func scroll(to place: CGFloat) throws {
        Self.scroll(try #require(scroller()), to: CGPoint(x: 0, y: place))
    }
}

private enum ReconnectedPage: CaseIterable {
    case songs, albums

    @MainActor @ViewBuilder var page: some View {
        switch self {
        case .songs: DulcetLibrarySongsPage(downloaded: false)
        case .albums: DulcetReaderAlbumGridView(query: .allAlbums, title: "Albums")
        }
    }
}
#endif

@Test @MainActor
func sayingHowOldAPageIsNeverMakesThePageAgain() async throws {
    // The words come and go with the connection. Made again, a list starts at its top.
    let shown = ShownFreshness()
    var built = 0
    let host = FreshnessHost(shown: shown) { built += 1 }
#if os(macOS)
    let view = NSHostingView(rootView: host)
    let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 300, height: 100), styleMask: [.titled], backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentView = view
    defer { window.close() }
    let layOut = { view.layoutSubtreeIfNeeded() }
#else
    let controller = UIHostingController(rootView: host)
    let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 300, height: 100))
    window.rootViewController = controller
    window.makeKeyAndVisible()
    defer { window.isHidden = true }
    let layOut = { controller.view.layoutIfNeeded() }
#endif
    layOut()
    #expect(built == 1)
    for next: DulcetReaderFreshness? in [.cached(.revalidating, asOf: nil), .live, .cached(.offline, asOf: nil), nil] {
        shown.value = next
        for _ in 0 ..< 5 {
            try await Task.sleep(for: .milliseconds(10))
            layOut()
        }
        #expect(built == 1, "\(String(describing: next))")
    }
}

#if !os(tvOS)
@Test(arguments: ReconnectedPage.allCases) @MainActor
private func aPageKeepsItsPlaceWhenTheConnectionComesBack(_ kind: ReconnectedPage) async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    defer { session.close() }
    let store = DulcetPresentationStore(source: SystemActionTestSource(session))
    let host = HostedPage(kind.page.environment(store))
    defer { host.close() }
    try await host.settle()
    let reader = try #require(factory.made.first)
    let subscription = try #require(reader.windows.first)
    let rows = (0 ..< 200).map { item(kind == .songs ? "track" : "album", "row\($0)") }
    subscription.publish(window(rows, freshness: .cached(.offline, asOf: nil), coverage: "open"))
    try await host.settle()
    try host.scroll(to: 1_500)
    try await host.settle()
    let before = try #require(host.place())
    #expect(before > 1_000, "the page is scrolled well down")

    session.open(account: readerAccount, mode: .connected)
    subscription.publish(window(rows, freshness: .cached(.revalidating, asOf: nil), coverage: "open", sequence: 2))
    try await host.settle()
    subscription.publish(window(rows, freshness: .live, coverage: "open", sequence: 3))
    try await host.settle()
    let after = try #require(host.place())
    // The connection line over the page leaves meanwhile, which can move it by the line's height.
    #expect(abs(after - before) < 120, "\(kind): \(before) became \(after)")
}
#endif

@Test @MainActor
func aWindowGivenBackToWhatFitsTheScreenAsksForMore() async throws {
    // The window shrinks to the rows on screen and its end is visible with nothing left to scroll
    // (the Android TV grid stalled at 4 albums so). The length changed, which re-arms the ask.
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let model = DulcetLibraryWindowModel(query: .albums(.newest))
    model.open(in: session)
    let subscription = try #require(reader.windows.first)
    let items = (0 ..< 30).map { item("album", "a\($0)") }
    subscription.publish(window(items, coverage: "open"))
    for index in 0 ..< 4 { model.rowAppeared(index) }
    await settle()
    #expect(!subscription.events.contains("loadMore"), "the end is not near")
    // Rows 4... leave the screen as they leave the window.
    subscription.publish(window(Array(items.prefix(4)), coverage: "open", sequence: 2))
    await settle()
    #expect(subscription.events.filter { $0 == "loadMore" }.count == 1, "the shrunken window grows")
}

@Test
func aListGrowsAtItsEndWhileOpenScanningOrWithoutAnEpoch() {
    let items = [item("album", "a1")]
    #expect(window(items, coverage: "open").growsAtEnd)
    #expect(window(items, coverage: "unverifiedScanning").growsAtEnd)
    #expect(window(items, coverage: "unverifiedNoEpoch").growsAtEnd)
    #expect(!window(items, coverage: "complete").growsAtEnd)
    #expect(!window(items, coverage: "unverifiedChanging").growsAtEnd)
    #expect(!window(items, coverage: nil).growsAtEnd)
}

// MARK: - Reader mode in the data source and the store

@MainActor
private func readerModeStore(
    persisted: DulcetAccountConnectRequest?,
    providerInstanceID: String?,
    factory: RecordingReaderFactory,
    connector: ReaderTestConnector = ReaderTestConnector(),
    browser: ForbiddenLibraryBrowser = ForbiddenLibraryBrowser(),
    serverSearch: ForbiddenServerSearch? = nil,
    credentials: ReaderTestCredentials? = nil,
    reachability: ManualReachability? = nil,
    delays: ManualDelays = ManualDelays(),
    identityPolicy: DulcetAccountIdentityPolicy = .exact
) -> (DulcetPresentationStore, DulcetLibrarySession, ReaderTestCredentials) {
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    let store = credentials ?? ReaderTestCredentials(persisted: persisted, providerInstanceID: providerInstanceID)
    let presentation = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        credentialStore: store,
        libraryBrowser: browser,
        serverSearch: serverSearch,
        providerInstanceIDFactory: { "provider-new" },
        librarySession: session,
        reconnectDelays: delays,
        identityPolicy: identityPolicy
    ))
    return (presentation, session, store)
}

@Test @MainActor
func theAppOpensCachedListenNowWhileTheSavedAccountReconnects() throws {
    let factory = RecordingReaderFactory()
    let connector = ReaderTestConnector()
    let browser = ForbiddenLibraryBrowser()
    let saved = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let (store, session, _) = readerModeStore(
        persisted: saved, providerInstanceID: "provider-reader", factory: factory,
        connector: connector, browser: browser)

    #expect(store.selectedDestination == .listenNow)
    #expect(store.readerOwnsLibrary)
    #expect(session.mode == .deviceOnly)
    let reader = try #require(factory.made.first)
    #expect(reader.account == readerAccount)
    #expect(reader.events == ["setOnline(false)"])
    store.navigate(to: .search)
    store.navigate(to: .library)
    #expect(store.snapshot.state == .libraryBrowse, "the reader's library, not the Reconnect wall")
    #expect(connector.requests == [saved], "CONF-10b: saved launch reconnects without a tap")
    #expect(browser.browses == 0, "the library sync is not a UI path in reader mode")
}

@Test @MainActor
func backFromTheMenuBarLeavesOnePageAndOnlyOnTheLibrary() throws {
    let saved = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let (store, _, _) = readerModeStore(
        persisted: saved, providerInstanceID: "provider-reader", factory: RecordingReaderFactory())
    store.navigate(to: .library)
    #expect(!store.canGoBackInLibrary, "nothing is pushed yet")
    let album = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "album-1")
    let artist = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "artist-1")
    store.showReaderPage(.artist(artist))
    store.showReaderPage(.album(album))
    #expect(store.readerPath == [.artist(artist), .album(album)])

    store.navigate(to: .search)
    #expect(!store.canGoBackInLibrary, "Back belongs to the Library while it is showing")
    store.goBackInLibrary()
    store.navigate(to: .library)
    #expect(store.readerPath == [.artist(artist), .album(album)], "a hidden stack is not popped")

    store.goBackInLibrary()
    #expect(store.readerPath == [.artist(artist)], "one step, as the back button takes")
    store.goBackInLibrary()
    #expect(store.readerPath.isEmpty)
    #expect(!store.canGoBackInLibrary)
}

#if !os(tvOS)
@Test @MainActor
func searchKeepsItsTabAndPagesUntilTheAccountChanges() throws {
    let saved = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let (store, _, _) = readerModeStore(
        persisted: saved, providerInstanceID: "provider-reader", factory: RecordingReaderFactory())
    store.searchKeepsPages = true
    #expect(store.searchScope == .server)
    store.navigate(to: .search)
    store.searchScope = .myLibrary
    store.searchQuery = "kali"
    let artist = DulcetReaderRoute.discover(.artist(mbid: "artist-1"))
    let album = DulcetReaderRoute.discover(.album(mbid: "album-1", releaseId: nil))
    store.pushReaderPage(artist)
    store.pushReaderPage(album)
    #expect(store.selectedDestination == .search, "a page of music the server lacks opens inside Search")
    store.navigate(to: .library)
    store.navigate(to: .search)
    #expect(store.readerPath(for: .search) == [artist, album])
    #expect(store.searchScope == .myLibrary)
    #expect(store.searchQuery == "kali")
    store.resetReaderNavigation()
    #expect(store.readerPath(for: .search).isEmpty)
    #expect(store.searchScope == .server, "another account starts on the server's music")
}
#endif

@Test @MainActor
func aSearchResultOpensInsideSearchAndBackReturnsToTheSameResults() throws {
    let saved = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let (store, _, _) = readerModeStore(
        persisted: saved, providerInstanceID: "provider-reader", factory: RecordingReaderFactory())
    // The phone's tab bar gives Search its own stack.
    store.searchKeepsPages = true
    let libraryAlbum = DulcetReaderRoute.album(DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "album-lib"))
    let artistID = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "artist-1")
    let artist = DulcetReaderRoute.artist(artistID)
    let album = DulcetReaderRoute.album(DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "album-1"))
    store.navigate(to: .library)
    store.pushReaderPage(libraryAlbum)

    store.navigate(to: .search)
    store.searchQuery = "kali"
    #expect(store.readerPath.isEmpty, "Search opens on its results, not on Library's page")
    store.showArtist(artistID)
    #expect(store.selectedDestination == .search, "a result opens inside Search, not in Library")
    #expect(store.readerPath == [artist])
    store.showReaderPage(album)
    #expect(store.readerPath(for: .search) == [artist, album])
    #expect(store.readerPath(for: .library) == [libraryAlbum], "Library's own stack is untouched")
    #expect(store.canGoBackInLibrary)

    store.navigate(to: .library)
    #expect(store.readerPath == [libraryAlbum])
    #expect(store.readerPath(for: .search) == [artist, album], "a hidden Search keeps its pages")
    store.navigate(to: .search)
    #expect(store.readerPath == [artist, album], "Search comes back as it was left")
    #expect(store.searchQuery == "kali")

    store.goBackInLibrary()
    store.popReader(to: [])
    #expect(store.selectedDestination == .search)
    #expect(store.readerPath.isEmpty, "Back returns to the results")
    #expect(store.searchQuery == "kali", "the same results: the query is kept")
    #expect(store.readerPath(for: .library) == [libraryAlbum])

    store.showArtist(artistID)
    store.navigate(to: .search)
    #expect(store.readerPath.isEmpty, "choosing the showing Search tab returns it to its results")
    store.showArtist(artistID)
    store.focusSearch()
    #expect(store.readerPath.isEmpty, "the search command comes back to the field")
}

@Test @MainActor
func somethingSearchedForBeforeOpensAgainAndMovesToTheFront() throws {
    let saved = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let factory = RecordingReaderFactory()
    let (store, _, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: factory)
    store.searchKeepsPages = true
    store.navigate(to: .search)
    let reader = try #require(factory.made.first)

    let album = item("album", "album-1")
    store.openSearchedAgain(album)
    #expect(store.selectedDestination == .search && store.readerPath == [.album(album.id)])
    #expect(reader.depthSearched == ["album:album-1"])
    store.openSearchedAgain(item("track", "song-1"))
    #expect(store.readerPath == [.album(album.id)], "a song plays where the person is")
    #expect(reader.depthSearched == ["album:album-1", "track:song-1"])
}

@Test @MainActor
func whereSearchKeepsNoPagesAResultStillOpensInLibrary() throws {
    let saved = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let (store, _, _) = readerModeStore(
        persisted: saved, providerInstanceID: "provider-reader", factory: RecordingReaderFactory())
    let artist = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "artist-1")
    store.navigate(to: .search)
    store.showArtist(artist)
    #expect(store.selectedDestination == .library, "a split view's one detail column shows Library's stack")
    #expect(store.readerPath == [.artist(artist)])
    #expect(store.readerPath(for: .search).isEmpty)
}

@Test @MainActor
func theLegacySearchAndAlbumReadsStaySilentWhileTheReaderHoldsTheAccount() async throws {
    let factory = RecordingReaderFactory()
    let connector = ReaderTestConnector()
    let browser = ForbiddenLibraryBrowser()
    let search = ForbiddenServerSearch()
    let saved = DulcetAccountConnectRequest(
        serverURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let (store, session, _) = readerModeStore(
        persisted: saved, providerInstanceID: "provider-reader", factory: factory,
        connector: connector, browser: browser, serverSearch: search)
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Navidrome", normalizedServerURL: "https://music.example.invalid")))
    #expect(session.mode == .connected, "connected: the legacy paths would now be able to send")

    store.navigate(to: .search)
    store.searchQuery = "Threshold"
    // Actions only the legacy search and album screens send. A stale control, a restored scene
    // or a keyboard command can still deliver one; none may start a second read of the server.
    store.retrySearch()
    store.loadMoreSearchResults(.album)
    #expect(store.snapshot.state == .searchIdle, "a legacy search would publish searchLoading here")
    // The legacy search is sent from a task, so give it every chance to run before looking:
    // leaving the screen straight away would cancel it and the count would prove nothing.
    for _ in 0..<50 { await Task.yield() }
    #expect(search.searches == 0, "the reader's search surface is the only search in reader mode")
    store.navigate(to: .library)
    store.selectAlbum(DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "album-1"))
    store.retryAlbumTracks()

    #expect(browser.browses == 0)
    #expect(store.snapshot.state == .libraryBrowse)
}

@Test @MainActor
func reconnectFromTheLibraryConnectsInPlaceAndSavesTheReachedAddress() throws {
    let factory = RecordingReaderFactory()
    let connector = ReaderTestConnector()
    let browser = ForbiddenLibraryBrowser()
    let saved = DulcetAccountConnectRequest(
        serverURL: "music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
    let (store, session, credentials) = readerModeStore(
        persisted: saved, providerInstanceID: "provider-reader", factory: factory,
        connector: connector, browser: browser,
        // Production injects SavedServerPolicy, whose common URL parser resolves this legacy
        // raw address. The Kit fixture supplies that known result without duplicating the parser.
        identityPolicy: .init(samePrincipal: { oldURL, oldUser, newURL, newUser in
            oldUser == newUser && oldURL == "music.example.invalid" && newURL == "https://music.example.invalid"
        }, isReplacement: { _, _ in false }))
    store.submitAccountConnection()
    store.navigate(to: .library)
    #expect(store.selectedDestination == .library, "Reconnect on the library connects where the person is")
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Navidrome", normalizedServerURL: "https://music.example.invalid")))

    #expect(session.mode == .connected)
    #expect(credentials.persisted?.serverURL == "https://music.example.invalid",
            "the next launch must open the namespace the reader bound, without reaching the server")
    // The saved account's reader bound the typed address; the connected one binds the reached
    // one, so it is a different account and a second reader follows the first one's close.
    let first = try #require(factory.made.first)
    #expect(first.events.last == "close")
    first.finishClose()
    #expect(factory.made.count == 2)
    #expect(factory.made.last?.account.normalizedServerURL == "https://music.example.invalid")
    #expect(factory.made.last?.events.contains("connect") == true)
    #expect(store.selectedDestination == .library)
    store.navigate(to: .search)
    store.navigate(to: .library)
    #expect(browser.browses == 0, "no library sync runs from any screen while the reader holds the account")
    #expect(store.snapshot.state == .libraryBrowse)
}

@Test(arguments: [DulcetSidebarDestination.listenNow, .browse, .radio, .library, .search]) @MainActor
func tryAgainThatFailsLeavesThePersonOnThePage(_ page: DulcetSidebarDestination) {
    let connector = ReaderTestConnector()
    let (store, _, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener",
                                               password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader", factory: RecordingReaderFactory(), connector: connector, browser: ForbiddenLibraryBrowser())
    store.navigate(to: page)
    store.submitAccountConnection()
    #expect(store.selectedDestination == page)
    connector.complete(.failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .transportUnreachable, serverName: "Music"))))
    #expect(store.selectedDestination == page)
}

@Test @MainActor
func aReaderPageFromAnotherDestinationOpensLibraryOnIt() {
    let factory = RecordingReaderFactory()
    let (store, _, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid", username: "listener",
            password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader",
        factory: factory
    )
    let album = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "album-9")
    store.navigate(to: .search)
    store.showAlbum(album)
    #expect(store.selectedDestination == .library)
    #expect(store.readerPath == [.album(album)])
    store.pushReaderPage(.artist(DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "artist-1")))
    #expect(store.readerPath.count == 2)
    store.popReader(to: [.album(album)])
    #expect(store.readerPath == [.album(album)])
    store.navigate(to: .library)
    #expect(store.readerPath.isEmpty, "choosing the tab showing returns it to its root")
    store.selectLibrarySection(.genres)
    #expect(store.librarySection == .genres)
}

@Test @MainActor
func choosingACatalogSidebarSectionLeavesHomeAndKeepsItsOwnNavigationHistory() {
    let factory = RecordingReaderFactory()
    let (store, _, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid", username: "listener",
            password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader", factory: factory
    )
    let album = DulcetReaderRoute.album(DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "album-home"))
    store.navigate(to: .listenNow)
    store.pushReaderPage(album)
    store.selectLibrarySection(.playlists)
    #expect(store.selectedDestination == .library, "User playlists belong to the personal Library")
    #expect(store.librarySection == .playlists)
    #expect(store.readerPath == [.section(.playlists)], "Playlists opens above the personal Library")
    store.navigate(to: .listenNow)
    #expect(store.readerPath == [album], "Catalog navigation must preserve Home's own detail stack")
    store.selectLibrarySection(.albums)
    #expect(store.selectedDestination == .browse)
    #expect(store.librarySection == .albums)
    #expect(store.readerPath == [.section(.albums)])
    store.navigate(to: .browse)
    #expect(store.readerPath.isEmpty, "Reselecting Browse returns to the actual Browse root")
}

@Test @MainActor
func aPageOpenedIsOwedFocusAndBackNamesWhatThePageItLandedOnHadOpened() {
    let factory = RecordingReaderFactory()
    let (store, _, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid", username: "listener",
            password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader",
        factory: factory
    )
    let artist = DulcetReaderRoute.artist(DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "artist-1"))
    let album = DulcetReaderRoute.album(DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "album-9"))
    store.navigate(to: .library)
    store.pushReaderPage(artist)
    #expect(store.readerArrival == artist, "a page just opened is owed focus")
    store.readerArrivalFocused()
    #expect(store.readerArrival == nil)
    store.pushReaderPage(album)
    #expect(store.readerArrival == album)
    #expect(store.readerReturn == nil, "nothing has been returned to while pages only open")

    // Back from the album lands on the artist, whose album item opened it.
    store.goBackInLibrary()
    #expect(store.readerReturn == DulcetReaderReturn(page: artist, opened: album))
    #expect(store.readerArrival == nil, "Back is a return, not an arrival")
    store.readerReturnFocused()
    #expect(store.readerReturn == nil)

    // Back from the artist lands on the section at the root, on the artist.
    store.goBackInLibrary()
    #expect(store.readerReturn == DulcetReaderReturn(page: nil, opened: artist))

    // Opening another page or choosing a section is not a return.
    store.pushReaderPage(album)
    #expect(store.readerReturn == nil)
    store.goBackInLibrary()
    #expect(store.readerReturn == DulcetReaderReturn(page: nil, opened: album))
    store.selectLibrarySection(.artists)
    #expect(store.readerReturn == nil)

    // A pop of several pages at once names the page it lands on and the one that page opened.
    store.pushReaderPage(artist)
    store.pushReaderPage(album)
    store.popReader(to: [.section(.artists)])
    #expect(store.readerReturn == DulcetReaderReturn(page: .section(.artists), opened: artist))
}

@Test @MainActor
func signingOutOffersTheChangesThatHaveNotReachedTheServer() throws {
    let factory = RecordingReaderFactory()
    let connector = ReaderTestConnector()
    let (store, session, _) = readerModeStore(
        persisted: nil, providerInstanceID: nil, factory: factory, connector: connector)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Navidrome", normalizedServerURL: "https://music.example.invalid")))
    let reader = try #require(factory.made.first)
    #expect(session.mode == .connected)

    reader.pending = 3
    store.removeAccount()
    let offer = try #require(store.signOutOffer)
    #expect(offer.pendingCount == 3)
    #expect(offer.phase == .asking(online: true))
    #expect(store.snapshot.state != .accountRemoving, "nothing is discarded before the person decides")
    store.dismissSignOutOffer()
    #expect(store.signOutOffer == nil)

    // The count could not be read: the offer is still made, saying so.
    reader.pending = nil
    store.removeAccount()
    #expect(store.signOutOffer?.pendingCount == nil)
    #expect(store.signOutOffer != nil)

    store.signOutDiscardingChanges()
    #expect(store.signOutOffer == nil)
    #expect(store.snapshot.state == .accountRemoving)
}

@Test @MainActor
func sendingChangesBeforeSigningOutSignsOutOnlyWhenNoneAreLeft() throws {
    let factory = RecordingReaderFactory()
    let connector = ReaderTestConnector()
    let (store, _, _) = readerModeStore(
        persisted: nil, providerInstanceID: nil, factory: factory, connector: connector)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Navidrome", normalizedServerURL: "https://music.example.invalid")))
    let reader = try #require(factory.made.first)
    reader.pending = 2
    store.removeAccount()
    store.sendChangesThenSignOut()
    #expect(store.signOutOffer?.phase == .sending)
    #expect(reader.events.last == "submitPendingChanges")

    // The server could not be reached: the offer comes back, and the account stays.
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "unreachable"))
    #expect(store.signOutOffer?.phase == .sendFailed)
    #expect(store.snapshot.state != .accountRemoving)

    store.dismissSignOutOffer()
    store.removeAccount()
    store.sendChangesThenSignOut()
    reader.pending = 0
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
    #expect(store.signOutOffer == nil)
    #expect(store.snapshot.state == .accountRemoving)
}

@Test @MainActor
func searchIsAnsweredByTheReaderFromTheFirstCharacter() throws {
    let factory = RecordingReaderFactory()
    let (store, session, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid", username: "listener",
            password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader",
        factory: factory
    )
    store.navigate(to: .search)
    let model = DulcetReaderSearchModel()
    model.open(in: session, query: store.searchQuery)
    store.searchQuery = "a"
    model.updateQuery(store.searchQuery)
    let reader = try #require(factory.made.first)
    let search = try #require(reader.searches.first)
    #expect(search.queries.last == "a")
    search.publish(DulcetReaderSearchPublication(
        query: "a", sequence: 1, scope: .deviceOffline(nil), rows: []))
    #expect(model.current?.query == "a")
    // A publication for an older query never shows under a newer one.
    model.updateQuery("ab")
    #expect(model.current == nil)
}

@Test @MainActor
func aColdOfflineSearchWaitsOnlyForTheDeviceAndKeepsTheQueryOnReconnect() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .deviceOnly)
    reachability.report(reachable: false)

    let model = DulcetReaderSearchModel()
    model.open(in: session, query: "")
    model.updateQuery("Echo")
    let reader = try #require(factory.made.first)
    let search = try #require(reader.searches.first)
    #expect(reader.events.first == "setOnline(false)")
    #expect(search.queries.last == "Echo")
    #expect(session.isSettlingConnection)

    func presentation() -> DulcetReaderSearchContent.Presentation {
        DulcetReaderSearchContent(query: model.query, publication: model.current,
            isDeviceOnly: session.mode == .deviceOnly || session.isDeviceOffline,
            isSettlingConnection: session.isSettlingConnection, onActivate: { _ in }).presentation
    }
    #expect(presentation() == .checkingDevice)

    search.publish(.init(query: "Echo", sequence: 1, scope: .deviceOffline(nil), rows: []))
    #expect(presentation() == .offlineNoMatches(nil))

    let downloaded = try #require(DulcetReaderSearchRow(kind: "track", providerInstanceID: "provider-reader",
        rawID: "echo", title: "Echo", credits: [], albumTitle: nil, year: nil, durationMilliseconds: nil,
        discNumber: nil, trackNumber: nil, sourceContainer: nil, mediaSourceID: nil, artworkKey: nil,
        source: "device", favourite: nil, rating: nil, playability: "downloaded"))
    search.publish(.init(query: "Echo", sequence: 2, scope: .deviceOffline(nil), rows: [downloaded]))
    #expect(presentation() == .rows)
    #expect(model.current?.rows.first?.playability == .downloaded)

    session.open(account: readerAccount, mode: .connected)
    search.publish(.init(query: "Echo", sequence: 3, scope: .serverAndDevice, rows: [downloaded]))
    #expect(model.current?.scope == .serverAndDevice)
    #expect(model.query == "Echo")
    #expect(search.queries == ["", "Echo"])
}

/// Leaving Search and coming back asks the reader the same query again, so its rows must not be
/// wiped while that answer is on its way: the screen would flash "Searching the server..." and
/// wait, when it already held the answer to the text in the field (round 18).
@Test @MainActor
func reopeningAsSearchOnTheSameQueryKeepsItsRows() throws {
    let factory = RecordingReaderFactory()
    let (store, session, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid", username: "listener",
            password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader",
        factory: factory
    )
    store.navigate(to: .search)
    let model = DulcetReaderSearchModel()
    model.open(in: session, query: "echo")
    let reader = try #require(factory.made.first)
    let search = try #require(reader.searches.first)
    search.publish(DulcetReaderSearchPublication(
        query: "echo", sequence: 1, scope: .serverAndDevice, rows: []))
    #expect(model.current?.scope == .serverAndDevice, "control: the answer to the query is held")

    // The screen is gone: Search left for Now Playing, say, and comes back to the same text.
    model.close()
    model.open(in: session, query: "echo")
    let reopened = try #require(reader.searches.last)
    #expect(reopened !== search, "the screens' own disappearance still closes what it opened")
    #expect(model.current?.scope == .serverAndDevice, "the rows the reopened subscription will answer are held")
    #expect(DulcetReaderSearchContent(query: model.query, publication: model.current, onActivate: { _ in })
        .presentation != .waiting, "no second wait for an answer this session already has")

    // A query the field no longer holds is not kept: the rows under another text are not this one.
    model.close()
    model.open(in: session, query: "echoes")
    #expect(try #require(reader.searches.last).queries.last == "echoes")
}

/// Rows kept across a reopen are the last subscription's answer. The reopened subscription's first
/// server answer is still fresh, so it must retire a transport failure the session showed meanwhile,
/// or the banner and Retry would outlive a server that answered (round 18 review).
@Test @MainActor
func aReopenedSearchsFirstServerAnswerRetiresATransportFailure() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory, reachability: ManualReachability(), delays: ManualDelays())
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
    let model = DulcetReaderSearchModel()
    model.open(in: session, query: "echo")
    try #require(reader.searches.first).publish(DulcetReaderSearchPublication(
        query: "echo", sequence: 1, scope: .serverAndDevice, rows: []))
    model.close()

    session.reconnect()
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "unreachable"))
    #expect(session.connectionFailure == .unreachable, "control: the session shows a transport failure")

    model.open(in: session, query: "echo")
    #expect(model.current?.scope == .serverAndDevice, "control: the last answer is kept on reopen")
    try #require(reader.searches.last).publish(DulcetReaderSearchPublication(
        query: "echo", sequence: 1, scope: .serverAndDevice, rows: []))
    #expect(session.connectionFailure == nil, "the server answered the reopened search")
}

/// The rows kept across a reopen belong to the reader that answered them. After the account
/// changes, Search on the same text must not show the previous account's rows, whose ids mean
/// nothing to the new reader, while the new one is asked (round 18 review).
@Test @MainActor
func reopeningSearchAfterTheAccountChangesDropsThePreviousAccountsRows() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let first = try #require(factory.made.first)
    let model = DulcetReaderSearchModel()
    model.open(in: session, query: "echo")
    try #require(first.searches.first).publish(DulcetReaderSearchPublication(
        query: "echo", sequence: 1, scope: .serverAndDevice, rows: []))
    #expect(model.current?.scope == .serverAndDevice, "control: the first account's answer is held")

    model.close()
    session.open(account: DulcetLibraryReaderAccount(
        providerInstanceID: "provider-reader", normalizedServerURL: "https://music.example.invalid",
        username: "another-listener", password: "changed-password", allowLocalHTTP: false), mode: .connected)
    first.finishClose()
    let second = try #require(factory.made.last)
    #expect(second !== first, "control: the account change made a new reader")
    model.open(in: session, query: "echo")
    #expect(model.current == nil, "the previous account's rows are not shown under the new one")
    #expect(try #require(second.searches.last).queries.last == "echo", "the new reader is asked")
}

/// A reconnect takes a while, and the round-18 diagnostic caught a cellular interface blinking on
/// a working Wi-Fi route 195 times in 1.7 h: every blink asked again while the last reconnect was
/// still running, and each answer queued its own snapshot rebuild behind the reader. Requests made
/// while one runs must coalesce into at most one follow-up, however many arrive.
@Test @MainActor
func reconnectsAskedForWhileOneRunsCoalesceIntoAtMostOneFollowUp() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
    reachability.report(reachable: true)
    let mark = reader.events.count
    func reconnects() -> Int { reader.events.dropFirst(mark).filter { $0 == "reconnect" }.count }

    for _ in 0 ..< 9 { session.reconnect() }
    #expect(reconnects() == 1, "one reconnect runs; the other eight join it: \(reader.events.dropFirst(mark))")
    #expect(reader.connectCompletions.count == 1)

    // The network returns again while it runs: one follow-up, never nine.
    for _ in 0 ..< 9 { reachability.report(reachable: true, pathChanged: true) }
    #expect(reconnects() == 1, "while one runs, no second starts")

    reader.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
    #expect(reconnects() == 2, "the follow-up runs once its predecessor has answered")
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
    #expect(reconnects() == 2, "and nothing more: requests that arrived with it were one")
}

/// A reconnect that is still running when its reader is replaced is never answered to the session.
/// The new reader's reconnects must still run: a coalescing mark left behind by the old reader would
/// make every later reconnect join one that can no longer answer, and the library would never
/// reconnect again until the app was relaunched.
@Test @MainActor
func aReconnectLeftRunningByAReplacedReaderDoesNotHoldBackTheNewReadersReconnects() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    let live = DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil)
    session.open(account: readerAccount, mode: .connected)
    let first = try #require(factory.made.first)
    first.answerConnections(live)
    session.reconnect()
    #expect(first.events.filter { $0 == "reconnect" }.count == 1, "the old reader's reconnect is running")

    let other = DulcetLibraryReaderAccount(
        providerInstanceID: "provider-reader",
        normalizedServerURL: "https://music.example.invalid",
        username: "another-listener",
        password: "changed-password",
        allowLocalHTTP: false
    )
    session.open(account: other, mode: .connected)
    first.finishClose()
    let second = try #require(factory.made.last)
    #expect(second !== first)
    second.answerConnections(live)

    session.reconnect()
    #expect(second.events.filter { $0 == "reconnect" }.count == 1,
            "the new reader reconnects: \(second.events)")
}

/// Playback hears that the server is there when it answers, not once every open shelf has been
/// read again: that came six seconds after opening the app (OBSERVED on an iPhone, 2026-12-22).
@Test @MainActor
func theServersAnswerReachesPlaybackBeforeTheReconnectCompletes() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory, reachability: ManualReachability(), delays: ManualDelays())
    var serverConnected: [Bool] = []
    session.onServerConnectionChanged = { serverConnected.append($0) }
    session.open(account: readerAccount, mode: .deviceOnly)
    let reader = try #require(factory.made.first)
    session.setConnectionPending(true)
    #expect(reader.expectsServer == [true])
    session.open(account: readerAccount, mode: .connected)
    session.setConnectionPending(false)
    #expect(reader.expectsServer == [true], "signed in, the reader's own first answer ends the wait")
    #expect(serverConnected.isEmpty)
    reader.serverAnswered?()
    #expect(serverConnected == [true], "the reconnect is still reading the shelves")

    session.rejectServerIdentity()
    serverConnected = []
    reader.serverAnswered?()
    #expect(serverConnected.isEmpty, "an answer from a server that is not this account's says nothing")
}

/// A new network path retires the reconnect running on the old one, and that reconnect answers
/// "unreachable" about a route the phone has left. The session must not take it as the server
/// gone, which would put playback on downloaded tracks only and show a failure, and the reconnect
/// the new path asked for must still run (round 18 review).
@Test @MainActor
func aReconnectRetiredByANewPathIsNotTakenAsTheServerGone() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    var serverConnected: [Bool] = []
    session.onServerConnectionChanged = { serverConnected.append($0) }
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let live = DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil)
    reader.answerConnections(live)
    reachability.report(reachable: true)
    let mark = reader.events.count
    func reconnects() -> Int { reader.events.dropFirst(mark).filter { $0 == "reconnect" }.count }
    serverConnected = []

    session.reconnect()
    #expect(reconnects() == 1, "control: a reconnect is running on the old path")
    reachability.report(reachable: true, pathChanged: true)
    // The reader retires the old path's reconnect, which answers as the core does: unreachable.
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "unreachable"))
    #expect(session.connectionFailure == nil, "the old route's retired reconnect is not this one's failure")
    #expect(!serverConnected.contains(false), "playback is not told the server is gone: \(serverConnected)")
    #expect(reconnects() == 2, "the reconnect the new path asked for runs")
    reader.answerConnections(live)
    #expect(session.connectionFailure == nil)
    #expect(serverConnected.last == true, "the new path's reconnect answers: \(serverConnected)")
}

/// SwiftUI can report the search screen gone while it is still showing: on Apple TV, choosing
/// Search with a Library page pushed ran the screen's onAppear and then its onDisappear a
/// millisecond later, with no second onAppear, and the field went on taking text. The screen must
/// still answer what is typed into it, not wait on a subscription its own disappearance closed.
@Test @MainActor
func aSearchScreenReportedGoneWhileItIsStillTypedIntoAnswersWhatIsTyped() throws {
    let factory = RecordingReaderFactory()
    let (store, session, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid", username: "listener",
            password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader",
        factory: factory
    )
    store.navigate(to: .search)
    let model = DulcetReaderSearchModel()
    model.open(in: session, query: store.searchQuery)
    let reader = try #require(factory.made.first)
    let first = try #require(reader.searches.first)
    // The disappearance that arrives while the screen is still on show.
    model.close()
    #expect(first.closed, "control: the disappearance closed the subscription")

    store.searchQuery = "Thr"
    model.updateQuery(store.searchQuery)
    try #require(reader.searches.count == 2, "the screen subscribed again for what was typed into it")
    let answering = try #require(reader.searches.last)
    #expect(answering.queries.last == "Thr")
    answering.publish(DulcetReaderSearchPublication(
        query: "Thr", sequence: 1, scope: .deviceOffline(nil), rows: []))
    #expect(model.current?.query == "Thr")
    #expect(DulcetReaderSearchContent(query: model.query, publication: model.current, onActivate: { _ in })
        .presentation != .waiting, "the screen answers from this device instead of waiting on the server")

    // The screen's own disappearance still closes what it opened.
    model.close()
    #expect(answering.closed)
}

/// Try Again on a search the reader itself failed re-runs the search, which answers again for the
/// query in the field; the reconnect would leave it as it is (§16.15). A server failure is still
/// the reconnect's.
@Test @MainActor
func tryAgainOnASearchTheReaderFailedRerunsTheSearchAndAServerFailureReconnects() throws {
    let factory = RecordingReaderFactory()
    let (store, session, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid", username: "listener",
            password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader",
        factory: factory
    )
    store.navigate(to: .search)
    let model = DulcetReaderSearchModel()
    model.open(in: session, query: "echo")
    let reader = try #require(factory.made.first)
    let search = try #require(reader.searches.first)
    var reconnects = 0

    search.publish(DulcetReaderSearchPublication(
        query: "echo", sequence: 1, scope: .deviceServerFailed(.internalFailure, nil), rows: []))
    #expect(DulcetReaderSearchContent(query: model.query, publication: model.current, onActivate: { _ in })
        .presentation == .failed(.internalFailure), "control: the failure names the query in the field")
    model.retry { reconnects += 1 }
    #expect(search.refreshes == 1, "Try Again re-ran the search")
    #expect(reconnects == 0)

    search.publish(DulcetReaderSearchPublication(
        query: "echo", sequence: 2, scope: .deviceServerFailed(.timeout, nil), rows: []))
    model.retry { reconnects += 1 }
    #expect(reconnects == 1, "a server failure is retried by the reconnect, which re-runs the search")
    #expect(search.refreshes == 1)
}

@Test @MainActor
func signOutStopsTheReaderBeforeTheCredentialIsDeleted() async throws {
    let factory = RecordingReaderFactory()
    let connector = ReaderTestConnector()
    let (store, session, credentials) = readerModeStore(
        persisted: nil, providerInstanceID: nil, factory: factory, connector: connector)
    store.accountServerURL = "https://music.example.invalid"
    store.accountUsername = "listener"
    store.accountPassword = "fixture-password"
    store.submitAccountConnection()
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Navidrome", normalizedServerURL: "https://music.example.invalid")))
    let reader = try #require(factory.made.first)
    store.removeAccount()
    #expect(store.signOutOffer == nil, "nothing unsent, so nothing to offer")
    for _ in 0 ..< 200 where reader.closeCompletion == nil { await Task.yield() }
    #expect(reader.events.last == "close", "the removal reached the reader")
    #expect(credentials.persisted != nil, "the credential outlives a reader that is still stopping")
    reader.finishClose()
    for _ in 0 ..< 200 where store.snapshot.state != .accountConnectIdle { await Task.yield() }
    #expect(credentials.persisted == nil)
    #expect(store.snapshot.state == .accountConnectIdle)
    #expect(session.mode == .none)
    #expect(!store.readerOwnsLibrary)
}

extension SharedSystemCenterTests {
    @Test
    func theLockScreenHeartIsOfferedOnlyWithAHandlerAndACurrentTrack() {
        let center = MPRemoteCommandCenter.shared()
        let command = DulcetSystemLikeCommand(commandCenter: center)
        command.update(available: true, isFavourite: true)
        command.apply(to: center, hasItem: true)
        #expect(!center.likeCommand.isEnabled, "no handler: a heart that does nothing is not offered")
        command.setToggleHandler { true }
        #expect(center.likeCommand.isEnabled)
        #expect(center.likeCommand.isActive)
        command.update(available: true, isFavourite: false)
        #expect(!center.likeCommand.isActive)
        command.apply(to: center, hasItem: false)
        #expect(!center.likeCommand.isEnabled, "nothing playing, nothing to like")
        command.setToggleHandler(nil)
        #expect(!center.likeCommand.isEnabled)
    }
}

// MARK: - The playing track's heart through a save

/// Publishes whatever the test hands it; the heart's source is the library session, not this.
@MainActor
private final class HeartTestPlayback: DulcetPlaybackControlling {
    private var handler: (@MainActor (DulcetPlaybackPresentation) -> Void)?
    private(set) var currentPresentation: DulcetPlaybackPresentation = .unavailable

    func setPresentationHandler(_ handler: @escaping @MainActor (DulcetPlaybackPresentation) -> Void) {
        self.handler = handler
    }
    func configure(account: DulcetPlaybackAccount) {}
    func restorePersistedQueue(with tracks: [DulcetTrack], catalogCoverage: DulcetLibraryCatalogCoverage) {}
    func replaceQueueAndPlay(_ intent: DulcetPlaybackQueueIntent) {}
    func send(_ intent: DulcetPlaybackControlIntent) {}
    func disconnect() {}

    func publish(_ presentation: DulcetPlaybackPresentation) {
        currentPresentation = presentation
        handler?(presentation)
    }
}

/// A save told in the order the core's outbox tells it (spec §18.3): the republication of every
/// open window mentioning the target, then the outcome, as two separate main-thread deliveries.
/// Android's watch read the core's state between the two and drew a saved heart hollow (#172).
///
/// What this guards is the SWIFT side: the library session's overlay and recorded value, read at
/// each delivery. The reader here is a synchronous fake, so the core's own order -- adopting the
/// acknowledgement into the cache before republishing, so the republication carries the saved
/// value -- is ASSUMED from `MutationOutbox.flush`, not measured by this test; the republication
/// below is scripted to carry that value. Nothing on Apple reads the core's favourite state
/// between the two deliveries, which is the read Android's defect needed.
enum HeartScreen: Sendable {
    /// A track with no cache row -- only ever seen in a queue -- so no screen shows it and the
    /// flush republishes nothing for it. Android's failing case.
    case noScreenShowsTheTrack
    /// An album screen is open on the track: its republication carries the adopted value.
    case anOpenScreenShowsTheTrack
}

@MainActor
func heartThroughASave(on screen: HeartScreen) async throws -> [String] {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    let playback = HeartTestPlayback()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: ReaderTestConnector(),
        credentialStore: ReaderTestCredentials(
            persisted: DulcetAccountConnectRequest(
                serverURL: "https://music.example.invalid",
                username: "listener",
                password: "fixture-password",
                allowLocalHTTP: false
            ),
            providerInstanceID: "provider-reader"
        ),
        playbackController: playback,
        librarySession: session
    ))
    let reader = try #require(factory.made.first)
    let id = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "t-playing")
    // The queue's copy of the track says what the server said when it was queued: not a favourite.
    let queued = DulcetTrack(
        id: id, title: "Playing", credits: [], albumTitle: "Album", duration: .seconds(180),
        mediaSourceID: nil, artwork: DulcetArtwork(seed: "t-playing", palette: .indigoCoral),
        isFavorite: false
    )
    playback.publish(DulcetPlaybackPresentation(status: .ready, nowPlaying: DulcetNowPlaying(
        sessionID: DulcetPlaybackSessionID("session-heart"), current: queued, queue: [queued],
        elapsed: .seconds(3), isPlaying: true, outputName: "Fixture output", volume: 1,
        audioFormat: DulcetAudioFormat(codec: "MP3", sampleRateKilohertz: 44.1)
    )))
    // Held for the whole flush: the screen hears its subscription only while it is alive.
    let screenModel = DulcetLibraryWindowModel(query: .albums(.newest))
    var albumScreen: RecordingWindow?
    if screen == .anOpenScreenShowsTheTrack {
        screenModel.open(in: session)
        albumScreen = try #require(reader.windows.last)
        albumScreen?.publish(window([item("track", "t-playing", favourite: false)]))
        // The control: the screen's publications reach the session, or this case tests nothing.
        #expect(session.knownFavourites[DulcetFavouriteKey(kind: .track, id: id)] == false, "the open screen's publication was not heard")
    }
    var seen: [String] = []
    func look(_ step: String) {
        let heart = store.playingTrackFavourite?.isFavourite
        seen.append("\(step): \(heart.map { $0 ? "filled" : "hollow" } ?? "absent")")
    }
    look("before")
    #expect(store.togglePlayingTrackFavourite())
    look("tapped")
    // A publication while the change waits carries the overlay (rule 2), as the core's does.
    albumScreen?.publish(window([item("track", "t-playing", favourite: true)], sequence: 2))
    look("pending")
    // The flush: republished with the adopted value (or nothing, with no screen) ...
    albumScreen?.publish(window([item("track", "t-playing", favourite: true)], sequence: 3))
    look("republished")
    // ... and only then, as a separate delivery, the outcome.
    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "saved", targetKind: "track", rawID: "t-playing", field: "favourite", errorKind: nil))
    look("saved")
    withExtendedLifetime(screenModel) {}
    return seen
}

@Test(arguments: [HeartScreen.noScreenShowsTheTrack, .anOpenScreenShowsTheTrack]) @MainActor
func theSavedHeartOfThePlayingTrackStaysFilledBetweenTheRepublicationAndTheOutcome(
    screen: HeartScreen
) async throws {
    let seen = try await heartThroughASave(on: screen)
    #expect(seen == [
        "before: hollow",
        "tapped: filled",
        "pending: filled",
        "republished: filled",
        "saved: filled",
    ], "the heart of a saved track never shows hollow, at any step of the flush (\(screen))")
}

// MARK: - What was just played, on Home

#if os(iOS) || os(macOS)
/// Home on screen, as the server last answered it: album "old" was played last.
@MainActor
private final class HomeWhilePlaying {
    let playback = HeartTestPlayback()
    let store: DulcetPresentationStore
    let page: DulcetShelfPageModel
    private let reader: RecordingReader

    init() throws {
        let factory = RecordingReaderFactory()
        let session = DulcetLibrarySession(factory: factory)
        store = DulcetPresentationStore(source: DulcetAccountDataSource(
            connector: ReaderTestConnector(),
            credentialStore: ReaderTestCredentials(
                persisted: DulcetAccountConnectRequest(serverURL: "https://music.example.invalid",
                    username: "listener", password: "fixture-password", allowLocalHTTP: false),
                providerInstanceID: "provider-reader"),
            playbackController: playback, librarySession: session))
        reader = try #require(factory.made.first)
        page = try #require(session.homePage)
        page.appear()
        for shelf in DulcetListenNowShelf.allCases where shelf != .recent { answer(shelf, []) }
        answer(.recent, ["old", "older"])
    }

    func answer(_ shelf: DulcetListenNowShelf, _ albums: [String], sequence: Int = 1) {
        reader.windows.last { $0.query == .listenNow(shelf) }?
            .publish(window(albums.map { item("album", $0) }, sequence: sequence))
    }

    func play(_ song: String, of album: String, at elapsed: Duration = .seconds(1), isPlaying: Bool = true) {
        let track = DulcetTrack(
            id: DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: song), title: song,
            credits: [], albumTitle: album, duration: .seconds(100), mediaSourceID: nil,
            artwork: DulcetArtwork(seed: song, palette: .indigoCoral),
            albumID: DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: album))
        playback.publish(DulcetPlaybackPresentation(status: .ready, nowPlaying: DulcetNowPlaying(
            sessionID: DulcetPlaybackSessionID("session-" + song), current: track, queue: [track],
            elapsed: elapsed, isPlaying: isPlaying, outputName: "Fixture output", volume: 1,
            audioFormat: DulcetAudioFormat(codec: "MP3", sampleRateKilohertz: 44.1))))
    }

    /// A station's reading: one song by each of `artists`, in this order.
    func answerStation(_ artists: [String], sequence: Int) {
        let songs = artists.map { artist in
            DulcetReaderItem(kind: "track", providerInstanceID: "provider-reader", rawID: "song-" + artist, title: artist,
                artistName: artist, artistRawID: artist, albumTitle: artist, albumRawID: "album-" + artist, year: nil,
                genre: nil, durationMilliseconds: 1_000, songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil,
                sourceContainer: "mp3", artworkKey: "cover-" + artist, owner: nil, favourite: nil, rating: nil,
                playCount: nil, playability: "streamable", detailComplete: false, metadataMissing: false)!
        }
        reader.windows.last { $0.query == .listenNow(.artistStation) }?.publish(window(songs, sequence: sequence))
    }

    var station: DulcetListenNowPick? { page.picks.first { $0.id == "mix.artistStation" } }

    var recent: [String] { page.drawn[.recent]?.items.map(\.id.rawID) ?? [] }
    var jumpBackIn: String? { page.picks.first { $0.reason == .jumpBackIn }?.title }
}

/// One song ends and the next starts, and the server has not answered since.
@Test @MainActor
func whatWasJustPlayedLeadsHomeWhenTheListenerComesBack() throws {
    let home = try HomeWhilePlaying()
    #expect(home.recent == ["old", "older"])
    let before = try #require(home.jumpBackIn)
    home.page.disappear()
    home.play("one", of: "new")
    home.play("one", of: "new", at: .seconds(99))
    home.play("two", of: "new")
    home.page.appear()
    #expect(home.recent == ["new", "old", "older"])
    #expect(home.jumpBackIn == "new" && before != "new")
}

/// The server draws a station at random for every reading. Another order is no other card, and nor is
/// one artist fewer; other artists are.
@Test @MainActor
func aStationReadAgainKeepsItsCard() throws {
    let home = try HomeWhilePlaying()
    home.answerStation(["a", "b", "c", "d"], sequence: 2)
    let first = try #require(home.station)
    home.answerStation(["c", "a", "d", "b"], sequence: 3)
    #expect(home.station == first)
    home.answerStation(["d", "b", "a"], sequence: 4)
    #expect(home.station == first)
    // Coming back to the page is no reason either.
    home.page.disappear()
    home.page.appear()
    #expect(home.station == first)
    home.answerStation(["x", "y", "z", "a"], sequence: 5)
    #expect(home.station?.artworks != first.artworks)
}

/// The player lies over Home, which stays on the screen all the while.
@Test @MainActor
func whatWasPlayedLeadsHomeWhenThePlayerCloses() throws {
    let home = try HomeWhilePlaying()
    home.page.wasTouched = true
    let session = try #require(home.store.librarySession)
    session.pagesCovered(true)
    home.play("one", of: "new")
    #expect(home.recent == ["new", "old", "older"] && home.jumpBackIn == "new")
    session.pagesCovered(false)
    #expect(home.recent.first == "new" && home.jumpBackIn == "new")
}

/// In sight only Recently Played follows, and only while nobody has touched the page.
@Test(arguments: [false, true]) @MainActor
func onScreenOnlyRecentlyPlayedFollows(touched: Bool) throws {
    let home = try HomeWhilePlaying()
    let before = home.jumpBackIn
    home.page.wasTouched = touched
    home.play("one", of: "new")
    #expect(home.recent.first == (touched ? "old" : "new"))
    #expect(home.jumpBackIn == before)
    home.page.beginVisit()
    #expect(home.recent.first == "new")
}

/// An answer from before the play does not undo it, and one that knows it ends the matter.
@Test @MainActor
func theServersOrderStandsOnceItKnowsThePlay() throws {
    let home = try HomeWhilePlaying()
    home.play("one", of: "new")
    home.answer(.recent, ["old", "older"], sequence: 2)
    #expect(home.recent == ["new", "old", "older"])
    home.answer(.recent, ["new", "old", "older"], sequence: 3)
    home.answer(.recent, ["elsewhere", "new", "old"], sequence: 4)
    #expect(home.recent == ["elsewhere", "new", "old"])
}

/// A queue restored at launch is not a play, and a song skipped at once leaves no album behind.
@Test @MainActor
func whatWasNotPlayedDoesNotLead() throws {
    let home = try HomeWhilePlaying()
    home.play("one", of: "restored", isPlaying: false)
    #expect(home.recent.first == "old")
    home.play("two", of: "skipped")
    home.play("three", of: "kept", at: .seconds(60))
    home.play("four", of: "last")
    #expect(home.recent == ["last", "kept", "old", "older"])
}
#endif

// MARK: - A reader whose setup failed (§16.18, the Apple paragraph)

/// A connected session whose first reader's setup failed, with one screen and one search open.
@MainActor
private func sessionWhoseSetupFailed() throws -> (
    DulcetLibrarySession, RecordingReaderFactory, ManualReachability, ManualDelays,
    DulcetLibraryWindowModel, DulcetReaderSearchModel
) {
    let factory = RecordingReaderFactory()
    factory.editsPlaylists = true
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(
        factory: factory, reachability: reachability, foreground: true, delays: delays, reachabilityLog: { _ in })
    session.open(account: readerAccount, mode: .connected)
    let screen = DulcetLibraryWindowModel(query: .artists)
    screen.open(in: session)
    let search = DulcetReaderSearchModel()
    search.open(in: session, query: "abc")
    reachability.report(reachable: true)
    let failed = try #require(factory.made.first)
    failed.finishSetup(failed: true)
    return (session, factory, reachability, delays, screen, search)
}

@Test @MainActor
func tryAgainOnAReaderWhoseSetupFailedMakesANewOneAndEverythingIsWiredToIt() throws {
    let (session, factory, reachability, delays, screen, search) = try sessionWhoseSetupFailed()
    let failed = try #require(factory.made.first as? PlaylistEditingReader)
    #expect(session.readerSetupFailed, "control: the session heard the setup fail")
    let generation = session.readerGeneration

    session.reconnect() // Try Again on any screen
    #expect(!failed.events.contains("reconnect"), "a reader with no session has nothing to reconnect")
    #expect(failed.events.last == "close")
    #expect(factory.made.count == 1, "the new reader waits for the failed one's thread to stop")
    #expect(failed.playlistListenersCancelled == 1, "the failed reader's playlist outcomes are let go")
    failed.finishClose()
    let failedEventsAtClose = failed.events.count

    #expect(factory.made.count == 2)
    let fresh = try #require(factory.made.last as? PlaylistEditingReader)
    #expect(fresh.account == readerAccount, "the same account, retried")
    #expect(factory.foregrounds == [true, true], "made with the foreground as it is now")
    #expect(!session.readerSetupFailed)
    #expect(session.readerGeneration > generation, "screens that follow the generation read again")
    #expect(fresh.events.contains("connect"), "connected exactly as after a first setup")
    #expect(fresh.windows.map(\.query) == [.artists], "the open screen reads from the new reader")
    #expect(screen.window == nil, "and no longer holds what the failed reader published")
    search.open(in: session, query: "abc") // what the search screen does on a new generation
    #expect(fresh.searches.first?.queries == ["abc"], "the open search asks the new reader for the text typed")
    #expect(fresh.outcomeHandler != nil, "favourite outcomes come from the new reader")
    #expect(fresh.playlistListeners == 1 && session.playlists != nil, "playlist outcomes come from the new reader")

    #expect(reachability.started == 2, "reachability is reported to the new reader")
    reachability.report(reachable: true, constrained: true)
    #expect(Array(fresh.events.suffix(2)) == ["setNetworkConstrained(true)", "setOnline(true)"])
    reachability.report(reachable: false)
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    #expect(fresh.events.last == "setOnline(false)", "and its unreachable grace is the new reader's")
    #expect(failed.events.count == failedEventsAtClose, "nothing reaches the closed reader: \(failed.events)")

    session.setForeground(false)
    #expect(fresh.events.last == "setForeground(false)", "the foreground is reported to the new reader")
    fresh.finishSetup(failed: false)
    reachability.report(reachable: true)
    session.reconnect()
    #expect(fresh.events.last == "reconnect", "a reader that was built reconnects as before")
    #expect(factory.made.count == 2)
}

@Test @MainActor
func aSetupThatKeepsFailingIsRetriedOnlyWhenSomethingAsksNeverInALoop() throws {
    let (session, factory, reachability, delays, _, _) = try sessionWhoseSetupFailed()
    session.reconnect()
    factory.made[0].finishClose()
    let second = try #require(factory.made.last)
    second.finishSetup(failed: true)
    reachability.report(reachable: true) // the first report to the new reader is not a change
    #expect(session.readerSetupFailed)
    #expect(factory.made.count == 2, "the first reachability report after a setup retries nothing")
    #expect(second.events.last != "close")

    // The network coming back asks for a reconnect, which here is a new reader.
    reachability.report(reachable: false)
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    reachability.report(reachable: true)
    #expect(second.events.last == "close", "a regained network retries the setup")
    second.finishClose()
    #expect(factory.made.count == 3)
    let third = try #require(factory.made.last)
    third.finishSetup(failed: true)

    // A return to the foreground reconnects, so it retries too.
    session.setForeground(false)
    session.setForeground(true)
    #expect(third.events.last == "close", "a return to the foreground retries the setup")
    third.finishClose()
    #expect(factory.made.count == 4)
}

@Test @MainActor
func onlyTheCurrentReadersOwnFailureIsASetupToRetry() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let first = try #require(factory.made.first)
    let other = DulcetLibraryReaderAccount(
        providerInstanceID: "provider-other", normalizedServerURL: "https://other.example.invalid",
        username: "listener", password: "other-password", allowLocalHTTP: false)
    // An answer already on its way to the main thread when the swap cancelled the question.
    let lateAnswer = try #require(first.setupCompletion)
    session.open(account: other, mode: .connected)
    lateAnswer(true)
    #expect(!session.readerSetupFailed, "a reader being replaced is not the session's failure")
    first.finishClose()
    lateAnswer(true)
    #expect(!session.readerSetupFailed, "nor is one that has closed")
    let second = try #require(factory.made.last)
    #expect(second.account == other)
    second.finishSetup(failed: false)
    #expect(!session.readerSetupFailed)
    session.reconnect()
    #expect(second.events.last == "reconnect")
    #expect(factory.made.count == 2)
}

@Test @MainActor
func aSearchTryAgainOnASavedAccountWhoseSetupFailedReconnectsTheAccountAndMakesANewReader() throws {
    let factory = RecordingReaderFactory()
    let connector = ReaderTestConnector()
    let (store, session, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid", username: "listener",
            password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader",
        factory: factory,
        connector: connector
    )
    store.navigate(to: .search)
    let model = DulcetReaderSearchModel()
    model.open(in: session, query: "echo")
    let failed = try #require(factory.made.first)
    #expect(session.mode == .deviceOnly, "control: a saved account, not connected in this launch")
    failed.finishSetup(failed: true)
    let search = try #require(failed.searches.first)
    search.publish(DulcetReaderSearchPublication(
        query: "echo", sequence: 1, scope: .deviceServerFailed(.internalFailure, nil), rows: []))

    model.retry { dulcetReaderRetry(store) }
    #expect(search.refreshes == 0, "a search on a reader with no session cannot answer anything new")
    #expect(connector.requests.count == 1, "Try Again on a saved account is its Reconnect")
    connector.complete(.connected(DulcetConnectedAccountSummary(
        serverName: "Navidrome", normalizedServerURL: "https://music.example.invalid")))
    #expect(failed.events.last == "close", "the reconnect replaces the reader whose setup failed")
    failed.finishClose()
    #expect(factory.made.count == 2)
    #expect(factory.made.last?.account == failed.account, "the same account, retried")
    #expect(session.mode == .connected)
    #expect(factory.made.last?.events.contains("connect") == true)
}

@Test @MainActor
func anAccountChosenWhileTheOldReaderIsStillClosingIsTheOneMade() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let first = try #require(factory.made.first)
    func account(_ id: String) -> DulcetLibraryReaderAccount {
        DulcetLibraryReaderAccount(
            providerInstanceID: id, normalizedServerURL: "https://\(id).example.invalid",
            username: "listener", password: "\(id)-password", allowLocalHTTP: false)
    }
    session.open(account: account("second"), mode: .connected)
    session.open(account: account("third"), mode: .deviceOnly)
    first.finishClose()
    #expect(factory.made.count == 2, "the newest request is made once the old reader has stopped")
    #expect(factory.made.last?.account == account("third"))
    #expect(session.mode == .deviceOnly)
    #expect(factory.made.last?.events.first == "setOnline(false)")
}

/// Set by an observation's onChange, which runs synchronously on the thread making the change.
private final class ObservedChange: @unchecked Sendable {
    var heard = false
}

@Test @MainActor
func aViewThatReadsIsOnlineRedrawsWhenOnlyTheNetworkChanges() throws {
    let (session, reachability, delays, _, _) = try connectedSessionWithManualTime()
    #expect(session.isOnline, "control")
    let lost = ObservedChange()
    withObservationTracking { _ = session.isOnline } onChange: { lost.heard = true }
    reachability.report(reachable: false)
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    #expect(!session.isOnline)
    #expect(lost.heard, "isOnline changed with nothing else, and an observer of it heard")

    let regained = ObservedChange()
    withObservationTracking { _ = session.isOnline } onChange: { regained.heard = true }
    reachability.report(reachable: true)
    #expect(session.isOnline)
    #expect(regained.heard, "and again when the network came back")
}


@Test @MainActor
func aTimerRetryKeepsTheNewPasswordOrKey() throws {
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "sam", password: "old", allowLocalHTTP: false)
    for password in ["new", "dulcet_dk_2.key@home"] {
        let credentials = SavedServerMemoryCredentials(), connector = ControlledAccountConnector(), delays = ManualDelays()
        try credentials.save(saved, providerInstanceID: "here", serverIdentity: "home")
        let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials, reconnectDelays: delays)
        source.onKeyDropped = { _ in Issue.record("The new key is still in use") }
        let store = DulcetPresentationStore(source: source)
        store.cancelAccountConnection()
        let new = DulcetAccountConnectRequest(serverURL: saved.serverURL, username: saved.username, password: password, allowLocalHTTP: false)
        if new.holdsDeviceKey { store.signIn(.init(new, savedID: "here")) }
        else { store.accountPassword = password; store.submitAccountConnection() }
        connector.complete(.failed(.init(kind: .knownServerError, serverName: "Music", title: "", message: "", recovery: "", automaticRetryFloor: .zero)))
        delays.advance(by: .seconds(2))
        #expect(connector.requests == [saved, new, new])
        #expect(connector.savedIdentities == ["home", "", ""])
    }
}

/// Launch negotiation is shared by automatic and manual triggers. Its transient backoff never
/// reads on a tight loop, and it stops in the background or on loss of the network.
@Test @MainActor
func savedAutomaticReconnectKeepsTheOfflinePresentationWithoutAReader() {
    let connector = ReaderTestConnector()
    let delays = ManualDelays()
    let saved = DulcetAccountConnectRequest(serverURL: readerAccount.normalizedServerURL,
        username: readerAccount.username, password: readerAccount.password, allowLocalHTTP: false)
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(
        connector: connector,
        credentialStore: ReaderTestCredentials(persisted: saved, providerInstanceID: "provider-reader"),
        reconnectDelays: delays
    ))
    #expect(connector.requests == [saved])
    connector.complete(.failed(DulcetAccountFailurePresentation(kind: .transportUnreachable,
        serverName: "Music", title: "Offline", message: "Offline", recovery: "Reconnect",
        automaticRetryFloor: .zero)))
    #expect(store.snapshot.state == .accountSavedDisconnected)
    #expect(store.snapshot.accountConnection == .saved(serverName: "music.example.invalid"))
    #expect(!store.snapshot.accountConnected)
    delays.advance(by: .milliseconds(1999))
    #expect(connector.requests.count == 1)
    delays.advance(by: .milliseconds(1))
    #expect(connector.requests.count == 2, "the offline presentation still schedules backoff")
    connector.complete(.failed(DulcetAccountFailurePresentation(kind: .invalidCredentials,
        serverName: "Music", title: "Sign in", message: "Sign in", recovery: "Reconnect")))
    #expect(store.snapshot.state == .accountErrorAuthentication)
    delays.advance(by: .seconds(3600))
    #expect(connector.requests.count == 2, "authentication still requires recovery")
}

/// §16.14: until a reconnect reads the epoch, every screen says offline. A timer retry is drawn as
/// the saved account (Account kept flipping to Connecting every few seconds, moving its rows under
/// a tap and disabling the row under remote focus), while the snapshot still says `.connecting`
/// for every guard on a running attempt. Reconnect pressed during it replaces it, visibly.
@Test @MainActor
func aTimerRetryIsDrawnAsTheSavedAccountUntilReconnectReplacesIt() {
    let connector = ReaderTestConnector()
    let delays = ManualDelays()
    let saved = DulcetAccountConnectRequest(serverURL: readerAccount.normalizedServerURL,
        username: readerAccount.username, password: readerAccount.password, allowLocalHTTP: false)
    let (store, _, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader",
        factory: RecordingReaderFactory(), connector: connector, delays: delays)
    /// The line above every page.
    var line: DulcetConnectionIndicator.Cause? { store.readerConnectionIndicator()?.cause }
    func failTransiently() {
        connector.complete(.failed(DulcetAccountFailurePresentation(kind: .transportUnreachable,
            serverName: "Music", title: "Offline", message: "Offline", recovery: "Reconnect",
            automaticRetryFloor: .zero)))
    }
    #expect(store.snapshot.accountConnection == .connecting)
    #expect(store.quietReconnectServerName == nil, "the launch attempt is shown as connecting")
    #expect(line == .connecting)
    failTransiently()
    #expect(store.quietReconnectServerName == nil && line == .serverUnreachable)
    delays.advance(by: .seconds(2))
    #expect(connector.requests.count == 2)
    #expect(store.snapshot.accountConnection == .connecting)
    #expect(store.quietReconnectServerName == "music.example.invalid" && line == .serverUnreachable, "Try Again stays there")
    failTransiently()
    #expect(store.snapshot.accountConnection == .saved(serverName: "music.example.invalid"))
    #expect(store.quietReconnectServerName == nil)
    delays.advance(by: .seconds(4))
    #expect(connector.requests.count == 3)
    #expect(store.quietReconnectServerName == "music.example.invalid")

    store.submitAccountConnection()
    #expect(connector.requests.count == 4, "Reconnect replaces the retry rather than joining it")
    #expect(store.snapshot.accountConnection == .connecting)
    #expect(store.quietReconnectServerName == nil && line == .connecting, "the person's attempt is shown as connecting")
    failTransiently()
    guard case .failed = store.snapshot.accountConnection else {
        Issue.record("A Reconnect the person pressed tells its failure: \(store.snapshot.accountConnection)")
        return
    }
}

@Test @MainActor
func savedAutomaticReconnectJoinsBacksOffAndRespondsToLifecycle() throws {
    let factory = RecordingReaderFactory()
    let connector = ReaderTestConnector()
    let delays = ManualDelays()
    let reachability = ManualReachability()
    let saved = DulcetAccountConnectRequest(serverURL: readerAccount.normalizedServerURL,
        username: readerAccount.username, password: readerAccount.password, allowLocalHTTP: false)
    let (store, session, _) = readerModeStore(persisted: saved,
        providerInstanceID: "provider-reader", factory: factory, connector: connector,
        reachability: reachability, delays: delays)
    #expect(store.selectedDestination == .listenNow)
    #expect(session.mode == .deviceOnly)
    #expect(connector.requests.count == 1)
    store.submitAccountConnection()
    session.setForeground(false)
    session.setForeground(true)
    #expect(connector.requests.count == 1, "manual and foreground join the launch attempt")
    func fail(_ kind: DulcetAccountFailureKind, floor: Duration? = .zero) {
        connector.complete(.failed(DulcetAccountFailurePresentation(kind: kind,
            serverName: "Music", title: "Offline", message: "Offline", recovery: "Reconnect",
            automaticRetryFloor: floor)))
    }
    fail(.transportUnreachable)
    #expect(store.selectedDestination == .listenNow, "failure never takes away the library")
    delays.advance(by: .milliseconds(1999))
    #expect(connector.requests.count == 1)
    delays.advance(by: .milliseconds(1))
    #expect(connector.requests.count == 2)
    fail(.transportTimeout)
    delays.advance(by: .seconds(3))
    #expect(connector.requests.count == 2)
    delays.advance(by: .seconds(1))
    #expect(connector.requests.count == 3, "the next backoff doubled to four seconds")
    fail(.knownServerError, floor: .seconds(400))
    delays.advance(by: .seconds(299))
    #expect(connector.requests.count == 3)
    delays.advance(by: .seconds(1))
    #expect(connector.requests.count == 4, "Retry-After is capped at five minutes")
    fail(.transportUnreachable)
    session.setForeground(false)
    delays.advance(by: .seconds(60))
    #expect(connector.requests.count == 4, "background cancels the timer")
    session.setForeground(true)
    #expect(connector.requests.count == 5)
    fail(.transportUnreachable)
    delays.advance(by: .milliseconds(1999))
    #expect(connector.requests.count == 5)
    delays.advance(by: .milliseconds(1))
    #expect(connector.requests.count == 6, "foreground return reset the backoff to two seconds")
    reachability.report(reachable: false)
    delays.advance(by: .seconds(5)) // the shared handoff grace expires while negotiation is running
    fail(.transportUnreachable)
    delays.advance(by: .seconds(60))
    #expect(connector.requests.count == 6, "unreachable suppresses the timer")
    reachability.report(reachable: true)
    #expect(connector.requests.count == 7)
    connector.complete(.connected(DulcetConnectedAccountSummary(serverName: "Music",
        normalizedServerURL: saved.serverURL)))
    #expect(store.snapshot.accountConnected)
    #expect(session.mode == .connected)
    #expect(factory.made.count == 1, "the same reader keeps its device rows")
}

@Test @MainActor
func savedAutomaticReconnectAuthAndTrustFailuresHaveNoTimer() throws {
    for kind in [DulcetAccountFailureKind.invalidCredentials, .tlsUntrusted,
                 .notASubsonicServer, .redirectRejected] {
        let connector = ReaderTestConnector()
        let delays = ManualDelays()
        let saved = DulcetAccountConnectRequest(serverURL: readerAccount.normalizedServerURL,
            username: readerAccount.username, password: readerAccount.password, allowLocalHTTP: false)
        let (store, _, _) = readerModeStore(persisted: saved,
            providerInstanceID: "provider-reader", factory: RecordingReaderFactory(),
            connector: connector, delays: delays)
        connector.complete(.failed(DulcetAccountFailurePresentation(kind: kind,
            serverName: "Music", title: "Cannot connect", message: "Fix the account", recovery: "Reconnect")))
        delays.advance(by: .seconds(3600))
        #expect(connector.requests.count == 1, "auth/trust/protocol failures never retry on a timer")
        store.selectDestination(.settings)
        guard case let .failed(failure) = store.snapshot.accountConnection else {
            Issue.record("Connection must retain the failure"); continue
        }
        #expect(failure.kind == kind)
        store.submitAccountConnection()
        #expect(connector.requests.count == 2, "manual recovery remains available")
    }
}


@Test @MainActor
func editingASavedAccountPausesAutomaticRetriesAndRejectsLateCompletion() {
    let connector = ReaderTestConnector()
    let delays = ManualDelays()
    let saved = DulcetAccountConnectRequest(serverURL: readerAccount.normalizedServerURL,
        username: readerAccount.username, password: readerAccount.password, allowLocalHTTP: false)
    let (store, session, _) = readerModeStore(persisted: saved,
        providerInstanceID: "provider-reader", factory: RecordingReaderFactory(),
        connector: connector, delays: delays)
    store.selectDestination(.settings)
    store.accountPassword = "new-draft-password"
    connector.complete(.connected(DulcetConnectedAccountSummary(serverName: "Music",
        normalizedServerURL: saved.serverURL)))
    #expect(!store.snapshot.accountConnected, "superseded negotiation cannot authorize the reader")
    #expect(store.accountPassword == "new-draft-password")
    session.setForeground(false); session.setForeground(true)
    delays.advance(by: .seconds(3600))
    #expect(connector.requests.count == 1, "a draft waits for manual submission")
    store.submitAccountConnection()
    #expect(connector.requests.last?.password == "new-draft-password")
    connector.complete(.failed(DulcetAccountFailurePresentation(kind: .transportUnreachable,
        serverName: "Music", title: "Offline", message: "Offline", recovery: "Reconnect",
        automaticRetryFloor: .zero)))
    delays.advance(by: .seconds(2))
    #expect(connector.requests.count == 3, "manual saved-account failure keeps transient retries")
    store.accountPassword = "another-draft"
    delays.advance(by: .seconds(60))
    #expect(connector.requests.count == 3, "editing cancels any pending or active attempt")
}

@Test @MainActor
func whateverTheListsWereSetToShowThereAreTwoLibraries() throws {
    let factory = RecordingReaderFactory()
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let (store, session, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: factory)
    let reader = try #require(factory.made.first)
    var answers: [Bool] = []

    // A server that does not keep the choice is never asked.
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    session.setMyLibraryShowsEverything(true) { answers.append($0) }
    #expect(answers == [false] && reader.libraryShowsAsked.isEmpty)
    #expect(store.libraryIsPicked)

    let pick = try #require(DulcetReaderItem(kind: "album", providerInstanceID: "provider-reader", rawID: "album", title: "Album",
        artistName: nil, artistRawID: nil, albumTitle: nil, albumRawID: nil, year: nil, genre: nil, durationMilliseconds: nil,
        songCount: 1, albumCount: nil, discNumber: nil, trackNumber: nil, sourceContainer: nil, artworkKey: nil, owner: nil,
        favourite: nil, rating: nil, playCount: nil, playability: nil, detailComplete: false, metadataMissing: false))
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available, albums: [pick], showsEverything: true, canChooseShows: true))
    #expect(store.myLibraryAvailable && store.libraryIsPicked)
    #expect(session.myLibrary.albums == [pick], "what was added stays")
    store.selectMyLibrarySection(.albums)
    #expect(store.selectedDestination == .library, "Albums opens inside the Library")

    // A refusal leaves the Library as it was.
    reader.libraryTakesShows = false
    session.setMyLibraryShowsEverything(false) { answers.append($0) }
    #expect(answers == [false, false])
    reader.libraryTakesShows = true
    session.setMyLibraryShowsEverything(false) { answers.append($0) }
    #expect(answers.last == true && reader.libraryShowsAsked == [false, false])
}

@Test @MainActor
func eachListSaysWhichLibraryItIsAndHowMuchItHas() throws {
    let factory = RecordingReaderFactory()
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let (store, session, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: factory)
    let reader = try #require(factory.made.first)
    #expect(store.libraryCount(of: .myLibrarySection(.albums)) == nil, "a server with one library says no numbers")
    #expect(store.libraryLine(for: .serverSection(.albums)) == nil, "one library needs no name")

    let windows = reader.windows.count
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    #expect(store.libraryLine(for: .serverSection(.albums)) == "Server Library", "an older server names no number")
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available, server: .init(artists: 789, albums: 4_458, songs: 44_051, genres: 585, playlists: 3)))
    #expect(store.libraryCount(of: .serverSection(.songs)) == 44_051 && store.libraryCount(of: .section(.genres)) == 585)
    #expect(store.libraryLine(for: .serverSection(.albums)) == "Server Library \u{00B7} \(DulcetStrings.readerCount(.albums, 4_458))")
    #expect(store.libraryLine(for: .myLibrarySection(.albums)) == "My Library", "nothing in it yet")
    #expect(store.libraryLine(for: .section(.favourites)) == "My Library")
    #expect(store.libraryLine(for: .album(.init(providerInstanceID: "provider-reader", rawID: "a"))) == nil)
    #expect(reader.windows.count == windows, "the numbers cost no list")
}

@Test @MainActor
func myLibraryCapabilityAddsBrowseAndKeepsEachNavigationStack() throws {
    let factory = RecordingReaderFactory()
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let (store, session, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: factory)
    let reader = try #require(factory.made.first)
    let baseline: [DulcetSidebarDestination] = [.library, .search, .settings]
    #expect(store.destinations(baseline) == [.library, .browse, .search, .settings])
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .unavailable))
    #expect(store.destinations(baseline) == [.library, .browse, .search, .settings])
    #expect(!session.toggleMyLibrary(DulcetFavouriteTarget(kind: .album, id: DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "album"))))
    #expect(reader.libraryChanges.isEmpty)
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    #expect(store.destinations(baseline) == [.library, .browse, .search, .settings])
    store.navigate(to: .browse)
    let album = DulcetReaderRoute.album(DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "album"))
    store.pushReaderPage(album)
    #expect(store.selectedDestination == .browse)
    #expect(store.readerPath == [album])
    store.navigate(to: .library)
    #expect(store.readerPath.isEmpty)
    store.navigate(to: .browse)
    #expect(store.readerPath == [album])
    store.selectMyLibrarySection(.albums)
    store.showServerAlbums()
    #expect(store.selectedDestination == .browse)
    #expect(store.readerPath == [.section(.albums)])
    store.navigate(to: .library)
    #expect(store.readerPath == [.myLibrarySection(.albums)])
    store.selectMyLibrarySection(.artists)
    store.showServerArtists()
    #expect(store.selectedDestination == .browse)
    #expect(store.readerPath == [.section(.artists)])
    store.navigate(to: .library)
    #expect(store.readerPath == [.myLibrarySection(.artists)])
    store.navigate(to: .browse)
    #expect(store.readerPath == [.section(.artists)])
    store.navigate(to: .browse)
    #expect(store.readerPath.isEmpty)
    store.navigate(to: .search)
    store.showReaderPage(album)
    #expect(store.selectedDestination == .library)
    #expect(store.readerPath == [album])
    store.resetReaderNavigation()
    #expect(store.readerPath.isEmpty)
    store.navigate(to: .browse)
    #expect(store.readerPath.isEmpty)
}

@Test @MainActor
func personalSidebarCategoriesOpenTheirOwnPagesAndLibraryRemainsARoot() {
    let factory = RecordingReaderFactory()
    let (store, _, _) = readerModeStore(
        persisted: DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener",
            password: "fixture-password", allowLocalHTTP: false),
        providerInstanceID: "provider-reader", factory: factory)
    store.selectMyLibrarySection(.recent)
    #expect(store.selectedDestination == .library)
    #expect(store.readerPath == [.myLibrarySection(.recent)])
    store.selectMyLibrarySection(.songs)
    #expect(store.myLibrarySection == .songs)
    #expect(store.readerPath == [.myLibrarySection(.songs)])
    store.navigate(to: .library)
    #expect(store.readerPath.isEmpty)
    #expect(store.destinations([.listenNow, .library, .browse, .search]) == [.listenNow, .library, .browse, .search])
}

@Test @MainActor
func myLibraryMembershipUsesOnlyTheCurrentAccountAndClosesItsPublication() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    let reader = try #require(factory.made.first)
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    let target = DulcetFavouriteTarget(kind: .album, id: DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "album"))
    #expect(session.toggleMyLibrary(target))
    #expect(reader.libraryChanges.last?.1 == true)
    #expect(session.myLibraryMembership(target) == .added)
    #expect(session.toggleMyLibrary(target))
    #expect(reader.libraryChanges.last?.1 == false)
    reader.libraryMembership = .partial
    #expect(session.toggleMyLibrary(target))
    #expect(reader.libraryChanges.last?.1 == true)
    let foreign = DulcetFavouriteTarget(kind: .album, id: DulcetProviderItemID(providerInstanceID: "another-account", rawID: "album"))
    #expect(!session.toggleMyLibrary(foreign))
    #expect(!session.setMyLibraryMembership(foreign, added: false))
    #expect(reader.libraryChanges.count == 3)
    session.close()
    #expect(reader.libraryCancelled)
    #expect(session.myLibrary.availability == .unknown)
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    #expect(session.myLibrary.availability == .unknown)
    #expect(DulcetFavouriteOutcome(kind: "notSaved", targetKind: "album", rawID: "album", field: "inLibrary", errorKind: "forbidden").field == .inLibrary)
}

#if os(macOS)
@Test @MainActor
func anArtistInMyLibraryHasTheirAlbumsNewestFirstEachWithTheSongsThePersonHas() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    let reader = try #require(factory.made.first)
    func item(_ kind: String, _ id: String, artist: String, album: String? = nil, year: Int? = nil, number: Int? = nil) throws -> DulcetReaderItem {
        try #require(DulcetReaderItem(kind: kind, providerInstanceID: readerAccount.providerInstanceID, rawID: id, title: id,
            artistName: artist, artistRawID: artist, albumTitle: album, albumRawID: album, year: year, genre: nil, durationMilliseconds: nil,
            songCount: kind == "album" ? 12 : nil, albumCount: nil, discNumber: nil, trackNumber: number, sourceContainer: nil, artworkKey: nil,
            owner: nil, favourite: nil, rating: nil, playCount: nil, playability: nil, detailComplete: true, metadataMissing: false))
    }
    let artist = DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "a")
    let library = DulcetMyLibrarySnapshot(availability: .available, albums: [
        try item("album", "old", artist: "a", year: 1999), try item("album", "new", artist: "a", year: 2020),
        try item("album", "mix", artist: "various", year: 2010), try item("album", "other", artist: "b", year: 2024),
    ], songs: [
        try item("track", "new-2", artist: "guest", album: "new", number: 2), try item("track", "new-1", artist: "a", album: "new", number: 1),
        try item("track", "mix-7", artist: "a", album: "mix", number: 7), try item("track", "mix-8", artist: "b", album: "mix", number: 8),
        try item("track", "other-1", artist: "b", album: "other", number: 1),
    ])

    reader.libraryMembership = .partial
    reader.libraryHandler?(library)
    let some = DulcetLibraryArtistAlbum.albums(of: artist, in: session)
    #expect(some.map(\.id.rawID) == ["new", "mix"], "an album without a song of it here is not listed")
    #expect(some.map { $0.songs?.map(\.id.rawID) } == [["new-1", "new-2"], ["mix-7"]], "of someone else's album, only their songs")

    reader.libraryMembership = .added
    reader.libraryHandler?(library)
    let whole = DulcetLibraryArtistAlbum.albums(of: artist, in: session)
    #expect(whole.map(\.id.rawID) == ["new", "mix", "old"])
    #expect(whole.map { $0.songs == nil } == [true, false, true], "an added album is read whole")
    #expect(whole.map(\.songCount) == [12, 1, 12])

    reader.libraryMembership = .notAdded
    #expect(!DulcetLibraryArtistAlbum.keeps(.init(providerInstanceID: artist.providerInstanceID, rawID: "x"),
                                               of: try #require(whole.first).id, in: session), "one taken out of an added album stays out")
}
#endif

@Test @MainActor
func myLibraryMembershipForwardsAlbumRawIDForTracksAndSearchRowsCarryAlbumID() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    let reader = try #require(factory.made.first)
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    reader.libraryMembership = .notAdded
    reader.libraryMemberAlbumIDs = ["al-1"]

    let trackTarget = DulcetFavouriteTarget(
        kind: .track,
        id: DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "tr-1")
    )
    #expect(session.myLibraryMembership(trackTarget) == .notAdded)
    #expect(session.myLibraryMembership(trackTarget, albumRawID: "al-1") == .added)
    #expect(session.toggleMyLibrary(trackTarget, albumRawID: "al-1"))
    #expect(reader.libraryChanges.last?.0 == trackTarget)
    #expect(reader.libraryChanges.last?.1 == false)

    let searchRow = try #require(DulcetReaderSearchRow(
        kind: "track",
        providerInstanceID: readerAccount.providerInstanceID,
        rawID: "tr-1",
        title: "Track One",
        credits: [],
        albumTitle: "Album One",
        year: 2024,
        durationMilliseconds: 180_000,
        discNumber: 1,
        trackNumber: 1,
        sourceContainer: "Flac",
        mediaSourceID: nil,
        artworkKey: nil,
        source: "server",
        favourite: false,
        rating: nil,
        playability: "streamable",
        albumRawID: "al-1"
    ))
    #expect(searchRow.result.albumID == DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "al-1"))
    #expect(searchRow.result.playableTrack?.albumID == DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "al-1"))
}

@Test @MainActor
func inheritedAlbumMembershipNamesTheAlbumRemovalAndExplicitSongKeepsItsOwnTitle() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    let reader = try #require(factory.made.first)
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    reader.libraryMembership = .added
    reader.libraryAlbumOnlyTrackIDs = ["inherited"]
    let inherited = DulcetFavouriteTarget(
        kind: .track,
        id: DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "inherited")
    )
    let explicit = DulcetFavouriteTarget(
        kind: .track,
        id: DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "explicit")
    )

    #expect(session.myLibraryTrackHasOnlyAlbumMembership(inherited, albumRawID: "al-1"),
            "catch losing the inherited-only distinction")
    #expect(!session.myLibraryTrackHasOnlyAlbumMembership(explicit, albumRawID: "al-1"),
            "catch treating an explicit song member as album-only")
    #expect(DulcetMyLibraryButton.title(membership: .added, trackHasOnlyAlbumMembership: true)
            == DulcetStrings.removeAlbumFromLibrary, "catch the generic song Remove title on an inherited track")
    #expect(DulcetMyLibraryButton.title(membership: .added, trackHasOnlyAlbumMembership: false)
            == DulcetStrings.removeFromLibrary, "explicit song removal keeps its existing title")
    #expect(DulcetMyLibraryButton.title(membership: .notAdded, trackHasOnlyAlbumMembership: true)
            == DulcetStrings.addToLibrary, "a nonmember still adds")
}

// External surfaces hold transient subscriptions only for their request, and cannot cross accounts.
@MainActor
private final class SystemActionTestSource: DulcetDataSource, DulcetLibrarySessionProviding {
    let fixture = DulcetDeterministicDataSource(initialState: .nowPlaying)
    let librarySession: DulcetLibrarySession?
    var queues: [DulcetPlaybackQueueIntent] = []
    var edits: [DulcetQueueEditIntent] = []
    var downloads: [DulcetTrack] = []
    var downloadsEnabled = false
    init(_ session: DulcetLibrarySession) { librarySession = session }
    var currentSnapshot: DulcetSnapshot { fixture.currentSnapshot }
    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void) { fixture.setSnapshotHandler(handler) }
    func send(_ action: DulcetPresentationAction) {
        if case let .playTracks(intent) = action { queues.append(intent) }
        if case let .requestDownload(track) = action { downloads.append(track) }
        if case let .editQueue(edit) = action { edits.append(edit) }
        fixture.send(action)
    }
}

@Test @MainActor
func albumAndTrackDownloadQueueKnownSongsWithoutNetwork() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .deviceOnly)
    reachability.report(reachable: false)
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    #expect(session.isDeviceOffline)
    let source = SystemActionTestSource(session)
    source.downloadsEnabled = true
    let store = DulcetPresentationStore(source: source)
    let reader = try #require(factory.made.first)
    let album = item("album", "album-1")
    let cached = item("track", "known-song", playability: "unavailableOffline")

    let knownTrack = try #require(item("track", "known-song").playableTrack)
    let trackAction = store.downloadAction(for: knownTrack)
    #expect(trackAction != nil)
    trackAction?()
    #expect(source.downloads.map(\.id) == [knownTrack.id])
    source.downloads.removeAll()

    store.resolveAndDownload(album)
    let subscription = try #require(reader.windows.last)
    subscription.publish(window([cached], freshness: .cached(.offline, asOf: nil)))
    #expect(source.downloads.map(\.id) == [knownTrack.id])

    source.downloads.removeAll()
    store.resolveAndDownload(album)
    try #require(reader.windows.last).publish(window([], freshness: .cached(.offline, asOf: nil)))
    #expect(source.downloads.isEmpty)
    #expect(session.notice?.message == "Connect to your server to load the album’s songs.")
}

@Test @MainActor
func systemSurfaceWindowClosesAfterContentAndOnCancellation() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let store = DulcetPresentationStore(source: SystemActionTestSource(session))
    let actions = DulcetSystemActions(store: store)
    let reader = try #require(factory.made.first)
    let request = Task { try await actions.window(.albums(.recent)) }
    await Task.yield()
    let subscription = try #require(reader.windows.last)
    subscription.publish(window([item("album", "album/opaque:?", title: "A")]))
    let publication = try await request.value
    #expect(publication.items.first?.id.rawID == "album/opaque:?")
    #expect(subscription.events.last == "close")
    let cancelled = Task { try await actions.window(.playlists) }
    await Task.yield()
    let pending = try #require(reader.windows.last)
    cancelled.cancel()
    do { _ = try await cancelled.value; Issue.record("cancelled request succeeded") } catch is CancellationError {} catch { Issue.record("wrong cancellation error") }
    #expect(pending.events.last == "close")
}

/// A song tapped in the car plays its album from there, as it does on the phone, not that song alone
/// (OBSERVED in CarPlay 2026-12-22). A song that cannot play here is left out and cannot be the start.
@Test @MainActor
func aSongTappedInAListPlaysTheListFromThere() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let actions = DulcetSystemActions(store: store)
    let album = item("album", "album-1", title: "Album")
    let away = item("track", "b", title: "B", playability: "unavailableOffline")
    let songs = [item("track", "a", title: "A"), away, item("track", "c", title: "C"), item("track", "d", title: "D")]
    try actions.play(songs[2], among: songs, of: album, named: "Songs")
    let played = try #require(source.queues.last)
    #expect(played.tracks.map(\.id.rawID) == ["a", "c", "d"])
    #expect(played.startIndex == 1)
    #expect(!played.shuffle)
    #expect(played.sourceKind == .album)
    #expect(played.sourceID == album.id)
    try actions.play(songs[0], among: songs, of: nil, named: "Songs")
    #expect(source.queues.last?.sourceKind == .library)
    #expect(source.queues.last?.sourceDisplayName == "Songs")
    #expect(throws: DulcetSystemActions.Failure.self) { try actions.play(away, among: songs, of: album, named: "Songs") }
    #expect(source.queues.count == 2)
}

@Test
func moreStartsAtTheSecondCopyOfTheFirstSong() {
    var songs = (0..<100).map { item("track", "t\($0)") }
    songs.append(songs[0])
    let more = DulcetListPosition(at: 100, in: songs)
    #expect(more.index(in: songs) == 100)
    songs.insert(item("track", "new"), at: 0)
    #expect(more.index(in: songs) == 101)
}

@Test @MainActor
func aTapUsesTheNewPlaylistEvenWhenOnlyTheNextPageChanged() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let actions = DulcetSystemActions(store: store)
    let shown = (0..<150).map { item("track", "t\($0)") }
    let tap = DulcetListPosition(at: 98, in: shown)
    var latest = shown
    latest.swapAt(100, 149)
    let index = try #require(tap.index(in: latest))
    try actions.play(latest[index], at: index, among: latest, of: item("playlist", "mix"), named: "Mix")
    let played = try #require(source.queues.last)
    #expect(played.startIndex == 98)
    #expect(played.tracks[100].id == shown[149].id)
    latest.remove(at: index)
    #expect(tap.index(in: latest) == nil)
}

@Test @MainActor
func tappingTheSecondCopyOfASongInAPlaylistStartsAtThatPosition() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let actions = DulcetSystemActions(store: store)
    let playlist = item("playlist", "pl-1", title: "Mix")
    let away = item("track", "away", title: "Away", playability: "unavailableOffline")
    let songs = [
        item("track", "a", title: "A"),
        away,
        item("track", "b", title: "B"),
        item("track", "a", title: "A"),
        item("track", "c", title: "C"),
    ]
    let picked = songs.playableStarting(at: 3)
    store.playReaderTracks(picked.tracks, startingAt: songs[3].playableTrack, startIndex: picked.startIndex,
                           sourceKind: .playlist, sourceID: playlist.id, sourceName: "Mix")
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["a", "b", "a", "c"])
    #expect(source.queues.last?.startIndex == 2)

    try actions.play(songs[3], at: 3, among: songs, of: playlist, named: "Mix")
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["a", "b", "a", "c"])
    #expect(source.queues.last?.startIndex == 2)
}

/// In the car without a signal: an album whose page was never opened with the server is known only by its downloads.
@Test @MainActor
func anAlbumKnownOnlyByItsDownloadsPlaysWithoutTheServer() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let actions = DulcetSystemActions(store: store)
    let reader = try #require(factory.made.first)
    let album = item("album", "album-1", title: "Album")
    let request = Task { try await actions.play(album) }
    for _ in 0..<200 where reader.windows.isEmpty { try await Task.sleep(for: .milliseconds(10)) }
    try #require(reader.windows.last).publish(window([], freshness: .cached(.offline, asOf: nil)))
    for _ in 0..<200 where reader.windows.count < 2 { try await Task.sleep(for: .milliseconds(10)) }
    try #require(reader.windows.last).publish(window([item("track", "a", title: "A")], freshness: .cached(.offline, asOf: nil)))
    try await request.value
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["a"])
    #expect(source.queues.last?.sourceID == album.id)
}

@Test @MainActor
func systemSurfaceRejectsAnAccountChangeWhileResolving() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let store = DulcetPresentationStore(source: SystemActionTestSource(session))
    let actions = DulcetSystemActions(store: store)
    let reader = try #require(factory.made.first)
    let request = Task { try await actions.window(.favourites) }
    await Task.yield()
    session.close()
    reader.finishClose()
    do { _ = try await request.value; Issue.record("old account was accepted") }
    catch DulcetSystemActions.Failure.changedAccount {} catch { Issue.record("wrong account error: \(error)") }
    #expect(reader.windows.last?.events.last == "close")
}

@Test @MainActor
func systemSurfaceSnapshotRoundTripsOnlyDisplayMetadata() throws {
    let name = "dulcet.surface.test." + UUID().uuidString
    let defaults = try #require(UserDefaults(suiteName: name))
    defer { defaults.removePersistentDomain(forName: name) }
    let snapshot = DulcetSurfaceSnapshot(title: "A Song", subtitle: "An Album", isPlaying: true,
        recent: [.init(id: "opaque/provider/song", title: "A Song")])
    snapshot.write(to: defaults)
    #expect(DulcetSurfaceSnapshot.read(from: defaults) == snapshot)
    #expect(DulcetSurfaceSnapshot.groupID(bundleID: "com.legitimateapps.dulcet.dev.widgets") == "group.com.legitimateapps.dulcet.dev")
    #expect(DulcetSurfaceSnapshot.groupID(bundleID: "com.legitimateapps.dulcet.widgets") == "group.com.legitimateapps.dulcet")
    #expect(DulcetSystemActions.sameName("Beyoncé", "  beyonce "))
    #expect(!DulcetSystemActions.sameName("Song", "Song (Live)"))
}

@Test @MainActor
func systemSurfaceReconnectsSavedAccountFromBackgroundWithoutUsingEditedFields() throws {
    let factory = RecordingReaderFactory()
    let connector = ReaderTestConnector()
    let saved = DulcetAccountConnectRequest(serverURL: readerAccount.normalizedServerURL,
        username: readerAccount.username, password: readerAccount.password, allowLocalHTTP: false)
    let session = DulcetLibrarySession(factory: factory, foreground: false)
    let source = DulcetAccountDataSource(connector: connector,
        credentialStore: ReaderTestCredentials(persisted: saved, providerInstanceID: "provider-reader"),
        librarySession: session)
    let store = DulcetPresentationStore(source: source)
    #expect(connector.requests.isEmpty, "background restoration does not negotiate automatically")
    store.prepareForExternalPlayback()
    #expect(connector.requests == [saved], "an explicit external command negotiates using saved credentials")
    store.prepareForExternalPlayback()
    #expect(connector.requests.count == 1, "concurrent commands join the connection")
    connector.complete(.connected(DulcetConnectedAccountSummary(serverName: "Music", normalizedServerURL: readerAccount.normalizedServerURL)))
    #expect(store.snapshot.accountConnection.isConnected)
    #expect(session.account?.providerInstanceID == "provider-reader")
    #expect(factory.foregrounds == [false])
}

@Test @MainActor
func playFromOutsideSignsInTheOpenAccountAndNeverTheOneOnTheForm() throws {
    let open = DulcetAccountConnectRequest(serverURL: readerAccount.normalizedServerURL,
        username: readerAccount.username, password: readerAccount.password, allowLocalHTTP: false)
    let other = DulcetAccountConnectRequest(serverURL: open.serverURL, username: "bob", password: "old", allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(other, providerInstanceID: "server-b", serverIdentity: "dulcet")
    try credentials.save(open, providerInstanceID: "provider-reader", serverIdentity: "dulcet")
    let connector = ReaderTestConnector()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        librarySession: DulcetLibrarySession(factory: RecordingReaderFactory(), foreground: false)))
    // Another saved account on the same server refuses its password, and its form stands there when music is asked for.
    store.selectSavedServer("server-b")
    connector.complete(.failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .invalidCredentials, serverName: "Music"))))
    store.prepareForExternalPlayback()
    #expect(connector.requests == [other, open])
    connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: open.serverURL,
        canonicalUsername: open.username, serverIdentity: "dulcet")))
    #expect(credentials.providerInstanceID == "provider-reader")
    #expect(try credentials.load(providerInstanceID: "server-b") == other)
    #expect(store.snapshot.accountConnection.isConnected)
}

/// On a Mac the music and its Try Again stay beside the Settings window.
@Test @MainActor
func tryAgainBesideTheMusicMeansTheOpenAccountWhileAnotherIsTyped() throws {
    let open = DulcetAccountConnectRequest(serverURL: readerAccount.normalizedServerURL,
        username: readerAccount.username, password: readerAccount.password, allowLocalHTTP: false)
    let credentials = SavedServerMemoryCredentials()
    try credentials.save(open, providerInstanceID: "provider-reader", serverIdentity: "dulcet")
    let connector = ReaderTestConnector()
    let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials,
        librarySession: DulcetLibrarySession(factory: RecordingReaderFactory())))
    connector.complete(.failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: .transportUnreachable, serverName: "Music"))))
    store.accountUsername = "bob"
    store.accountPassword = "typed"
    let asked = connector.requests.count
    dulcetReaderRetry(store)
    #expect(connector.requests.count == asked + 1 && connector.requests.last == open)
}

@Test @MainActor
func systemSurfaceRecentReplayUsesOpaqueIdentityForAOneLetterCachedTitle() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let actions = DulcetSystemActions(store: store)
    let reader = try #require(factory.made.first)
    let request = Task { try await actions.playRecent(provider: "provider-reader", rawID: "song/opaque:?", name: "A") }
    await Task.yield()
    let subscription = try #require(reader.searches.last)
    let row = try #require(DulcetReaderSearchRow(kind: "track", providerInstanceID: "provider-reader",
        rawID: "song/opaque:?", title: "A", credits: [], albumTitle: nil, year: nil,
        durationMilliseconds: 60_000, discNumber: nil, trackNumber: nil, sourceContainer: "Mp3",
        mediaSourceID: nil, artworkKey: nil, source: "device", favourite: false, rating: nil,
        playability: "streamable"))
    subscription.publish(.init(query: "A", sequence: 1, scope: .deviceWhileServerPending, rows: [row]))
    try await request.value
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["song/opaque:?"])
    #expect(subscription.closed)
}

@Test @MainActor
func systemSurfaceContinuationLoadsPastTheFirstPageAndClosesItsWindow() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let store = DulcetPresentationStore(source: SystemActionTestSource(session))
    let actions = DulcetSystemActions(store: store)
    let reader = try #require(factory.made.first)
    let query = DulcetLibraryQuery.albums(.alphabeticalByName)
    reader.onWindowSubscription = { subscription in
        guard subscription.query == query else { return }
        // The second page exists only after production asks for it. Waiting for the request
        // itself makes executor load irrelevant and cannot pass when continuation is missing.
        subscription.onLoadMore = { [weak subscription] in
            subscription?.publish(window([item("album", "1"), item("album", "2"), item("album", "3")],
                                         coverage: "open", sequence: 2))
        }
        subscription.publish(window([item("album", "1")], coverage: "open"))
    }
    let answer = try await actions.window(query, minimumCount: 3)
    let subscription = try #require(reader.windows.last(where: { $0.query == query }))
    #expect(answer.items.map(\.id.rawID) == ["1", "2", "3"])
    #expect(subscription.events == ["viewport(0,0)", "loadMore", "close"])
}

@MainActor @Test
func libraryDepthIgnoresOldAccountAnswersAndKeepsStateOnAStorageFailure() {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    let first = factory.made[0]
    let oldAnswer = first.depthHandlers[0]
    oldAnswer(DulcetLibraryDepthState(sorts: ["albums": "artist"], pins: ["album\u{0}one"], recentSearches: ["First"]))
    #expect(session.libraryDepth.recentSearches == ["First"])
    session.refreshLibraryDepth()
    first.depthHandlers.last?(DulcetLibraryDepthState(errorKind: "internalFailure"))
    #expect(session.libraryDepth.recentSearches == ["First"])
    #expect(session.notice != nil)

    let other = DulcetLibraryReaderAccount(providerInstanceID: "another-provider", normalizedServerURL: "https://other.example.invalid",
                                          username: "another-listener", password: "fixture-password", allowLocalHTTP: false)
    session.open(account: other, mode: .deviceOnly)
    first.finishClose()
    #expect(factory.made.count == 2)
    #expect(session.libraryDepth.pins.isEmpty)
    #expect(session.libraryDepth.recentSearches.isEmpty)
    oldAnswer(DulcetLibraryDepthState(pins: ["album\u{0}one"], recentSearches: ["Late old account"]))
    #expect(session.libraryDepth.recentSearches.isEmpty)
    session.toggleLibraryPin(item("album", "foreign"))
    #expect(factory.made[1].depthPins.isEmpty)
}

@MainActor @Test
func libraryDepthCategoryMutationKeepsOtherPreferenceAndRefreshesFromCore() {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    let reader = factory.made[0]
    reader.depthHandlers[0](DulcetLibraryDepthState(sorts: ["songs": "artist"], filters: ["songs": "downloaded"]))
    session.setLibraryCategory("songs", sort: "mostPlayed")
    #expect(reader.depthCategories.count == 1)
    #expect(reader.depthCategories[0].0 == "songs")
    #expect(reader.depthCategories[0].1 == "mostPlayed")
    #expect(reader.depthCategories[0].2 == "downloaded")
    #expect(reader.depthHandlers.count == 2)
    let pinned = item("album", "one")
    session.toggleLibraryPin(pinned)
    #expect(reader.depthPins.last?.1 == true)
    reader.depthHandlers.last?(DulcetLibraryDepthState(pins: ["album\u{0}one"]))
    session.toggleLibraryPin(pinned)
    #expect(reader.depthPins.last?.1 == false)
}

@MainActor @Test
func libraryDepthRapidChangesKeepAcceptedWritesAndIgnoreOlderReads() {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    let reader = factory.made[0]
    reader.depthHandlers[0](DulcetLibraryDepthState(sorts: ["songs": "title"], filters: ["songs": "all"]))
    session.setLibraryCategory("songs", sort: "artist")
    let olderRead = reader.depthHandlers.last!
    session.setLibraryCategory("songs", filter: "downloaded")
    #expect(reader.depthCategories.last?.1 == "artist")
    #expect(reader.depthCategories.last?.2 == "downloaded")
    reader.depthHandlers.last?(DulcetLibraryDepthState(sorts: ["songs": "artist"], filters: ["songs": "downloaded"]))
    olderRead(DulcetLibraryDepthState(sorts: ["songs": "artist"], filters: ["songs": "all"]))
    #expect(session.libraryDepth.filters["songs"] == "downloaded")

    let pinned = item("album", "one")
    session.toggleLibraryPin(pinned)
    let pinRead = reader.depthHandlers.last!
    session.toggleLibraryPin(pinned)
    #expect(reader.depthPins.map { $0.1 } == [true, false])
    reader.depthHandlers.last?(DulcetLibraryDepthState())
    pinRead(DulcetLibraryDepthState(pins: ["album\u{0}one"]))
    #expect(session.libraryDepth.pins.isEmpty)
}

@MainActor @Test
func shuffleResolutionWaitsForANewServerSampleRatherThanPlayingTheCachedQueue() {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .deviceOnly)
    var delivered: [String] = []
    session.resolveTracks(of: .shuffleSongs, waitForFresh: true) { tracks, _ in delivered = tracks.map(\.id.rawID) }
    let subscription = factory.made[0].windows.last!
    subscription.publish(window([item("track", "old-random-sample")], freshness: .cached(.revalidating, asOf: nil)))
    #expect(delivered.isEmpty)
    #expect(!subscription.events.contains("close"))
    subscription.publish(window([item("track", "fresh-random-sample")], sequence: 2))
    #expect(delivered == ["fresh-random-sample"])
    #expect(subscription.events.contains("close"))
}

@Test @MainActor
func shufflingAllSongsWithoutAServerPlaysEveryDownloadBeforeTheListedSongs() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let reader = try #require(factory.made.first)

    // The server goes away while the sample is read: the downloads play instead.
    session.shuffleLibrarySongs(using: store)
    let first = reader.windows.last?.query
    if first == .shuffleSongs { reader.windows.last?.publish(window([], freshness: .unavailable(.failed(.unreachable)))) }
    #expect(reader.windows.last?.query == .downloaded)
    reader.windows.last?.publish(window([item("track", "saved-far-down-the-list")]))
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["saved-far-down-the-list"])
    #expect(source.queues.last?.shuffle == true)

    // Nothing downloaded: the listed songs that play here.
    session.shuffleLibrarySongs(using: store)
    if reader.windows.last?.query == .shuffleSongs { reader.windows.last?.publish(window([], freshness: .unavailable(.failed(.unreachable)))) }
    reader.windows.last?.publish(window([]))
    #expect(reader.windows.last?.query == .songs)
    reader.windows.last?.publish(window([item("track", "played-before")]))
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["played-before"])
    #expect(source.queues.count == 2)
}

@Test @MainActor
func songStationPlaysTheSelectedSeedsReturnedSongsInOrder() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let seed = DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "song-seed")
    store.playStation(seed: seed, title: "Seed Song", kind: .track)
    let reader = try #require(factory.made.first)
    let subscription = try #require(reader.windows.last)
    #expect(subscription.query == .listenNowStation(seed))
    subscription.publish(window([item("track", "neighbour-1"), item("track", "neighbour-2")]))
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["neighbour-1", "neighbour-2"])
    #expect(source.queues.last?.sourceDisplayName == "Seed Song Station")
    #expect(source.queues.last?.sourceKind == .library)
    #expect(source.queues.last?.sourceID == nil)
    #expect(source.queues.last?.startIndex == 0)
    #expect(subscription.events.last == "close")
}

@Test @MainActor
func artistStationKeepsItsStationNameWithoutClaimingTheArtistPlayTarget() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let seed = DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "artist-seed")
    store.playStation(seed: seed, title: "Seed Artist", kind: .artist)
    let reader = try #require(factory.made.first)
    let subscription = try #require(reader.windows.last)
    subscription.publish(window([item("track", "artist-neighbour")]))
    #expect(source.queues.last?.sourceKind == .library)
    #expect(source.queues.last?.sourceID == nil)
    #expect(source.queues.last?.sourceDisplayName == "Seed Artist Station")
}

@Test @MainActor
func anEmptyOrOtherAccountStationCannotStartPlayback() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let reader = try #require(factory.made.first)
    let empty = DulcetProviderItemID(providerInstanceID: readerAccount.providerInstanceID, rawID: "empty-seed")
    store.playStation(seed: empty, title: "Empty", kind: .track)
    try #require(reader.windows.last).publish(window([]))
    let foreign = DulcetProviderItemID(providerInstanceID: "another-account", rawID: "foreign-seed")
    store.playStation(seed: foreign, title: "Foreign", kind: .track)
    #expect(reader.windows.count == 1)
    #expect(source.queues.isEmpty)
}

@Test @MainActor
func systemSurfacePinsProjectOnlyCurrentAccountMetadataAndRemoveUnpinnedItems() throws {
    let album = item("album", "opaque:/?album", title: "Pinned Album")
    let song = item("track", "opaque:/?song", title: "Pinned Song")
    let rows = window([album, song])
    let depth = DulcetLibraryDepthState(pins: ["album\u{0}opaque:/?album", "track\u{0}opaque:/?song"])
    let projected = DulcetSurfaceSnapshot.pinnedItems(window: rows, providerID: "provider-reader", depth: depth)
    #expect(projected.map(\.kind) == ["album", "track"])
    #expect(projected.map(\.rawID) == ["opaque:/?album", "opaque:/?song"])
    #expect(DulcetSurfaceSnapshot.pinnedItems(window: rows, providerID: "other", depth: depth).isEmpty)
    #expect(DulcetSurfaceSnapshot.pinnedItems(window: rows, providerID: nil, depth: depth).isEmpty)
    #expect(DulcetSurfaceSnapshot.pinnedItems(window: rows, providerID: "provider-reader", depth: .init()).isEmpty)
    let snapshot = DulcetSurfaceSnapshot(pinned: projected)
    #expect(try JSONDecoder().decode(DulcetSurfaceSnapshot.self, from: JSONEncoder().encode(snapshot)) == snapshot)
    var old = try #require(JSONSerialization.jsonObject(with: JSONEncoder().encode(snapshot)) as? [String: Any])
    old.removeValue(forKey: "pinned")
    #expect(try JSONDecoder().decode(DulcetSurfaceSnapshot.self, from: JSONSerialization.data(withJSONObject: old)).pinned == nil)
}

@Test @MainActor
func systemSurfacePinnedReplayRevalidatesOpaqueIdentityAndRejectsAnUnpin() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let actions = DulcetSystemActions(store: store)
    let reader = try #require(factory.made.first)
    reader.depthHandlers[0](.init(pins: ["track\u{0}opaque-song"]))
    let request = Task { try await actions.playPinned(provider: "provider-reader", rawID: "opaque-song", kind: "track") }
    await Task.yield()
    let subscription = try #require(reader.windows.last)
    subscription.publish(window([item("track", "opaque-song", title: "A")]))
    try await request.value
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["opaque-song"])
    #expect(subscription.events.last == "close")
    session.toggleLibraryPin(item("track", "opaque-song"))
    let unpinned = Task { try await actions.playPinned(provider: "provider-reader", rawID: "opaque-song", kind: "track") }
    await Task.yield()
    reader.windows.last?.publish(window([item("track", "opaque-song", title: "A")]))
    do { try await unpinned.value; Issue.record("stale widget played an unpinned item") }
    catch DulcetSystemActions.Failure.unavailable {} catch { Issue.record("wrong unpin error: \(error)") }
    #expect(source.queues.count == 1)
    do { try await actions.playPinned(provider: "another-account", rawID: "opaque-song", kind: "track"); Issue.record("foreign pin played") }
    catch DulcetSystemActions.Failure.changedAccount {} catch { Issue.record("wrong account error: \(error)") }
}

#if os(iOS) || os(macOS)
@Test @MainActor
func wishlistMetadataUsesTheReaderStackAndReturnsToItsPendingList() throws {
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let (store, _, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: RecordingReaderFactory())
    store.navigate(to: .library)
    store.pushReaderPage(.wishlist)
    let metadata = DulcetReaderRoute.discover(.album(mbid: "external-album", releaseId: "selected-edition"))
    store.pushReaderPage(metadata)
    #expect(store.readerPath == [.wishlist, metadata])
    store.navigate(to: .search)
    #expect(store.readerPath(for: .library) == [.wishlist, metadata], "The hidden tab must not be told to pop its retained Wishlist/detail")
    #expect(store.readerPath(for: .search).isEmpty)
    store.navigate(to: .library)
    #expect(store.readerPath == [.wishlist, metadata], "Changing the shell's column arrangement must retain the stored item and back route")
    store.goBackInLibrary()
    #expect(store.readerPath == [.wishlist])
    #expect(store.canGoBackInLibrary)
    store.goBackInLibrary()
    #expect(store.readerPath.isEmpty)
}
#endif


@Test @MainActor func aNewDetailStackCannotEraseAnUnpresentedReaderRoute() {
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let (store, _, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: RecordingReaderFactory())
    store.selectDestination(.search)
    let album = DulcetReaderRoute.album(.init(providerInstanceID: "fixture", rawID: "held-album"))
    // Native iPad NAV 12–17: Search -> Library -> [album], then a new stack writes [].
    store.showReaderPage(album)
    store.popReaderFromStack(to: [], presentedRoutes: [])
    #expect(store.selectedDestination == .library)
    #expect(store.readerPath == [album], "A new stack's initial write is not a person's Back")
    // Once the destination has appeared, the same empty prefix is a real Back.
    store.popReaderFromStack(to: [], presentedRoutes: [album])
    #expect(store.readerPath.isEmpty)
}

#if os(iOS) || os(macOS)
@Test @MainActor func wishlistAlwaysOpensInLibraryFromBrowseOrListenNow() throws {
    let factory = RecordingReaderFactory()
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let (store, _, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: factory)
    let reader = try #require(factory.made.first)
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    for origin in [DulcetSidebarDestination.browse, .listenNow] {
        store.navigate(to: origin)
        store.showReaderPage(.wishlist)
        #expect(store.selectedDestination == .library, "Design §6: Library › Wishlist, including a sidebar choice from Browse")
        #expect(store.readerPath.first == .wishlist)
    }
}


/// An album of which the server has songs 1 and 3 and the service song 2: it starts at once, and song 2 comes in between.
@Test(.timeLimit(.minutes(1))) @MainActor
func aSongFromTheServiceComesInAtItsPlaceOnTheAlbum() async throws {
    let factory = RecordingReaderFactory()
    factory.streams = true
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let reader = try #require(factory.made.first as? StreamingReader)
    await session.streamingServices?.know()

    func song(_ id: String, _ kind: String = "song") -> DulcetDiscoverItem {
        .init(id: id, kind: kind, title: id, artist: "Artist", availability: .init(status: "notHeld", completeness: "unknown"))
    }
    func here(_ id: String) -> DulcetTrack? { item("track", id, title: id).playableTrack }
    let songs = [DulcetOutsideSong(item: song("1"), track: here("one")), DulcetOutsideSong(item: song("2")),
                 DulcetOutsideSong(item: song("3"), track: here("three")), DulcetOutsideSong(item: song("4"))]
    store.playOutside(songs, on: (song("Album", "album"), 4), name: "Album")
    while reader.finds.isEmpty, !Task.isCancelled { await Task.yield() }
    #expect(source.queues.map { $0.tracks.map(\.id.rawID) } == [["one", "three"]], "What is here doesn't wait for the service")
    #expect(reader.wanted == [["2", "4", "Album"]], "One question for all that is missing")

    try #require(reader.finds.first).resume(returning: DulcetServiceFinds(songs: ["2": try #require(here("svc-two"))], missing: ["4"], albumFound: true))
    while source.edits.isEmpty, !Task.isCancelled { await Task.yield() }
    guard !source.edits.isEmpty, case let .place(addition, at, order) = source.edits[0] else { Issue.record("\(source.edits)"); return }
    #expect(addition.tracks.map(\.id.rawID) == ["svc-two"])
    #expect(at == [1])
    #expect(order == ["one", "svc-two", "three", ""])
}

@Test @MainActor
func aLaterAlbumAnswerCannotRepeatARecordingAlreadyQueued() throws {
    let song = try #require(item("track", "same", title: "Song").playableTrack)
    #expect(albumRecordings([song, song]) == [song, nil])
    #expect(albumRecordings([song, song], queued: [1: song]) == [nil, song])
}

@Test(arguments: [Int64?.none, Int64?.some(180_000)]) @MainActor
func discoverSongPlaybackUsesAnExactScopedLookupWithoutATitleSearch(duration: Int64?) throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let reader = try #require(factory.made.first)
    let ref = DulcetDiscoverLibraryRef(providerInstanceId: readerAccount.providerInstanceID, type: "song", id: "opaque-exact")
    store.openDiscoverLibrary(ref)
    #expect(reader.songLookups == [ref])
    #expect(reader.searches.isEmpty, "No title or minimum query length is involved")
    reader.songLookupCompletions[0](item("track", "wrong-id", title: "A"))
    #expect(source.queues.isEmpty, "A different local ID must never play")
    store.openDiscoverLibrary(ref)
    store.openDiscoverLibrary(ref)
    reader.songLookupCompletions[1](item("track", "opaque-exact", title: "Obsolete"))
    #expect(source.queues.isEmpty, "A cancelled previous lookup cannot activate the player")
    reader.songLookupCompletions[2](item("track", "opaque-exact", title: "A", duration: duration))
    #expect(source.queues.first?.tracks.first?.title == "A")
    #expect(source.queues.first?.tracks.first?.id.rawID == "opaque-exact")
    #expect(source.queues.first?.tracks.first?.duration == duration.map { .milliseconds($0) })
    store.openDiscoverLibrary(ref)
    let late = reader.songLookupCompletions[3]
    session.close()
    store.resetReaderNavigation()
    #expect(reader.songLookupCancelled)
    late(item("track", "opaque-exact", title: "A"))
    #expect(source.queues.count == 1, "An account close revokes a late exact lookup too")
}
#endif

@Test @MainActor func anAlbumPushNeverExposesAnEmptyPathWhileItsPresentationCatchesUp() {
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let (store, _, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: RecordingReaderFactory())
    store.selectDestination(.browse)
    typealias Presentation = DulcetReaderStackPresentation<DulcetReaderRoute, String>
    var presentation = Presentation()
    let section = DulcetReaderRoute.section(.albums)
    store.pushReaderPage(section)
    presentation.request(.init(context: "account-A/browse", path: store.readerPath))
    presentation.appeared(section)
    let album = DulcetReaderRoute.album(.init(providerInstanceID: "provider-reader", rawID: "held-album"))
    store.pushReaderPage(album)
    let request = Presentation.Request(context: "account-A/browse", path: store.readerPath)
    // SwiftUI reads the new body before onChange acknowledges the request. That read must
    // not turn [albums, album] into a root, which later writes back a stale shorter path.
    let displayed = presentation.displayedPath(for: request)
    #expect(displayed == [section, album])
    presentation.request(request)
    presentation.appeared(album)
    #expect(store.readerPath == [section, album])
    #expect(presentation.displayedPath(for: request) == [section, album])
    // A new account/destination still waits for its own request registration.
    #expect(presentation.displayedPath(for: .init(context: "account-B/library", path: [album])).isEmpty)
    // The ordinary Back transition remains accepted after actual presentation.
    let accepted = presentation.wrote([section])
    #expect(accepted)
    store.popReaderFromStack(to: [section], presentedRoutes: presentation.presentedRoutes)
    #expect(store.readerPath == [section])
}


@Test @MainActor func nativeReaderLinksCommitTheirPushBeforeRefreshAndTabReturn() throws {
    let factory = RecordingReaderFactory()
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let (store, _, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: factory)
    let reader = try #require(factory.made.first)
    store.selectDestination(.library)
    let section = DulcetReaderRoute.section(.albums)
    let album = DulcetReaderRoute.album(.init(providerInstanceID: "provider-reader", rawID: "native-link-album"))
    store.receiveReaderPathFromStack(to: [section], presentedRoutes: [])
    #expect(store.readerPath == [section], "A value NavigationLink must commit its push, not only draw it")
    store.receiveReaderPathFromStack(to: [section, album], presentedRoutes: [section])
    reader.libraryHandler?(DulcetMyLibrarySnapshot(availability: .available))
    #expect(store.readerPath == [section, album], "A reader publication preserves the native link's route")
    store.selectDestination(.search)
    store.selectDestination(.library)
    #expect(store.readerPath == [section, album], "Returning to the tab preserves its real Back stack")
    store.receiveReaderPathFromStack(to: [.section(.artists)], presentedRoutes: [album])
    #expect(store.readerPath == [section, album], "A replacement is neither a one-step push nor native Back")
    store.receiveReaderPathFromStack(to: [section], presentedRoutes: [])
    #expect(store.readerPath == [section, album], "An unpresented stack reset cannot masquerade as Back")
    store.receiveReaderPathFromStack(to: [section], presentedRoutes: [album])
    #expect(store.readerPath == [section])
    store.receiveReaderPathFromStack(to: [], presentedRoutes: [section])
    #expect(store.readerPath.isEmpty)
}

@Test @MainActor func nativeTVReaderLinksCommitBeforeTabReturnAndKeepNativeBack() throws {
    let factory = RecordingReaderFactory()
    let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "listener", password: "fixture-password", allowLocalHTTP: false)
    let (store, _, _) = readerModeStore(persisted: saved, providerInstanceID: "provider-reader", factory: factory)
    store.selectDestination(.browse)
    let section = DulcetReaderRoute.section(.albums)
    let album = DulcetReaderRoute.album(.init(providerInstanceID: "provider-reader", rawID: "tv-native-link"))
    store.receiveReaderPathFromStack(to: [section])
    store.receiveReaderPathFromStack(to: [section, album])
    #expect(store.readerPath == [section, album])
    store.selectDestination(.nowPlaying)
    #expect(store.readerPath(for: .nowPlaying).isEmpty)
    store.selectDestination(.browse)
    #expect(store.readerPath == [section, album])
    store.receiveReaderPathFromStack(to: [.section(.artists)])
    #expect(store.readerPath == [section, album], "Unrelated replacements are rejected")
    store.receiveReaderPathFromStack(to: [section])
    #expect(store.readerPath == [section])
    store.receiveReaderPathFromStack(to: [])
    #expect(store.readerPath.isEmpty)
}

// MARK: - Capped lists

/// Full Top Songs draws only the bounded reader response. The device fallback behind it reports an
/// open end it never reads past, so the screen offered a Load More that did nothing; a capped list
/// never offers one, while an uncapped open list still does.
#if os(macOS)
@Test
func cappedTopSongsNeverOffersLoadMoreOverAnOpenEnd() {
    let open = window([item("track", "t1"), item("track", "t2")], coverage: "open")
    #expect(open.growsAtEnd)
    #expect(DulcetReaderListBody<EmptyView>.offersLoadMore(open, displayLimit: nil))
    #expect(!DulcetReaderListBody<EmptyView>.offersLoadMore(open, displayLimit: DulcetArtistTopSongs.displayLimit))
    let complete = window([item("track", "t1")], coverage: "complete")
    #expect(!DulcetReaderListBody<EmptyView>.offersLoadMore(complete, displayLimit: nil))
}
#endif

/// An artist page leaves Top Songs out until it has a song: no heading over a spinner and no
/// "Nothing here yet" in the middle of a page that has albums.
@Test
func artistTopSongsShowsOnlyWithASong() {
    #expect(!DulcetArtistTopSongs.showsSection(nil))
    #expect(!DulcetArtistTopSongs.showsSection(window([], coverage: "complete")))
    #expect(!DulcetArtistTopSongs.showsSection(window([], freshness: .loading, coverage: "open")))
    #expect(DulcetArtistTopSongs.showsSection(window([item("track", "t1")], coverage: "open")))
}

@Test func artistTopSongsLimitAndSeeAllMatchPlatform() {
    let songs = (0..<25).map { item("track", "song-\($0)") }
#if os(tvOS)
    #expect(!DulcetArtistTopSongs.showsSeeAll(songs))
#else
    #expect(DulcetArtistTopSongs.previewItems(songs).map(\.id.rawID) == ["song-0", "song-1", "song-2", "song-3"])
    #expect(DulcetArtistTopSongs.displayItems(songs).count == 20)
    #expect(DulcetArtistTopSongs.showsSeeAll(songs))
    #expect(!DulcetArtistTopSongs.showsSeeAll(Array(songs.prefix(4))))
#endif
}

@Test func artistContextSubtitleDropsOnlyTheArtistPrefix() {
    #expect(dulcetTrackSubtitle(artists: ["Pavement"], album: "Crooked Rain, Crooked Rain", showsArtist: false) == "Crooked Rain, Crooked Rain")
    #expect(dulcetTrackSubtitle(artists: ["Pavement"], album: "Crooked Rain, Crooked Rain", showsArtist: true) == "Pavement · Crooked Rain, Crooked Rain")
    #expect(dulcetTrackSubtitle(artists: ["A", "B"], album: "Album", showsArtist: true) == "A and B · Album")
}

// MARK: - Library row labels

/// A one-word Library row ("Downloaded", "Favorites") stays whole instead of hyphenating at the
/// accessibility sizes; a label with a space keeps wrapping at its word boundary.
@Test
func oneWordLibraryRowsStayWholeAndPhrasesWrapAtWords() {
    #expect(DulcetReaderHomeLink.keepsWhole("Downloaded"))
    #expect(DulcetReaderHomeLink.keepsWhole(DulcetStrings.libraryDownloaded))
    #expect(!DulcetReaderHomeLink.keepsWhole("Recently Added"))
    #expect(!DulcetReaderHomeLink.keepsWhole("Server Songs"))
}

// MARK: - Download marks

/// A track row's download mark tells waiting, transferring, failed and done apart. A failure is
/// filled and drawn in the danger colour on the window; nothing else on a row is. Every symbol
/// named exists in this SDK's symbol set, so no state draws an empty mark.
@Test
func downloadMarksTellEveryTransferStateApart() {
    #expect(DulcetDownloadIndicator(.notDownloaded) == nil)
    #expect(DulcetDownloadIndicator(.cached) == nil)
    #expect(DulcetDownloadIndicator(.queued) == .waiting)
    #expect(DulcetDownloadIndicator(.downloading) == .transferring)
    #expect(DulcetDownloadIndicator(.downloaded) == .downloaded)
    #expect(DulcetDownloadIndicator(.failed) == .failed)
    #expect(DulcetDownloadIndicator(.interrupted) == .failed)
    #expect(DulcetDownloadIndicator(.stale) == .updateAvailable)

    let marks: [DulcetDownloadIndicator] = [.waiting, .transferring, .downloaded, .failed, .updateAvailable]
    // Waiting and transferring no longer share one spinner.
    #expect(DulcetDownloadIndicator.waiting.systemImage != nil)
    #expect(DulcetDownloadIndicator.transferring.systemImage == nil)
    #expect(DulcetDownloadIndicator.failed.systemImage == "exclamationmark.circle.fill")
    #expect(marks.filter(\.isFailure) == [.failed])
    #expect(DulcetTrackRowSurface.window.failurePair == .dangerIconOnWindow)
    #expect(DulcetTrackRowSurface.window.failurePair != DulcetTrackRowSurface.window.secondaryPair)
#if canImport(AppKit)
    for symbol in marks.compactMap(\.systemImage) {
        #expect(NSImage(systemSymbolName: symbol, accessibilityDescription: nil) != nil, "\(symbol) is not a system symbol")
    }
#endif
}

/// An album offers Download for each track not already on the device or on its way, and for a failed
/// or interrupted one. Every state is decided.
@Test
func albumOffersDownloadForTracksNotHeldOrInFlight() {
    let states: [DulcetDownloadState] = [.notDownloaded, .cached, .queued, .downloading, .interrupted,
                                         .downloaded, .stale, .failed]
    let tracks = states.enumerated().map { index, state in
        DulcetTrack(
            id: DulcetProviderItemID(providerInstanceID: "p", rawID: state.rawValue),
            title: "Track \(index)", credits: [], albumTitle: "Album", discNumber: 1,
            trackNumber: index + 1, duration: .seconds(60), mediaSourceID: nil,
            artwork: DulcetArtwork(seed: state.rawValue, palette: .indigoCoral)
        )
    }
    let asked = DulcetPresentationStore.tracksToDownload(tracks) { track in
        DulcetDownloadState(rawValue: track.id.rawID)!
    }
    #expect(asked.map(\.id.rawID) == ["notDownloaded", "cached", "interrupted", "failed"])
    // The control: with nothing held, every track is asked for, in order.
    #expect(DulcetPresentationStore.tracksToDownload(tracks) { _ in .notDownloaded }.count == tracks.count)
}

// An artist's Play names the artist as its source. Core's queue refuses a library source that
// carries an id, and the player then says the track could not be played.
@Test @MainActor
func anArtistsPlayFromAlbumsQueuesAsTheArtist() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let reader = try #require(factory.made.first)
    let artist = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "artist-1")
    store.resolveAndPlayAlbums([item("album", "album-1")], shuffle: false, sourceID: artist, sourceName: "Artist")
    try #require(reader.windows.last).publish(window([item("track", "t1")]))
    let intent = try #require(source.queues.last)
    #expect(intent.sourceKind == .artist)
    #expect(intent.sourceID == artist)
}

// Play on Albums and Songs starts at the top of the whole list, even after a jump to a letter.
@Test @MainActor
func playOnAListOfAlbumsKeepsTheirOrderWhicheverIsReadFirst() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let reader = try #require(factory.made.first)
    let model = DulcetLibraryWindowModel(query: .albums(.alphabeticalByName))
    model.open(in: session)
    let list = try #require(reader.windows.last)
    let albums = (1...12).map { item("album", "album-\($0)") }

    list.publish(window(albums))
    var before = reader.windows.count
    store.playAlbums(from: model, sourceName: "Albums")
    let reads = Array(reader.windows[before...])
    #expect(reads.count == DulcetPresentationStore.playedAlbumsLimit)
    for (index, read) in reads.enumerated().reversed() {
        #expect(source.queues.isEmpty, "nothing plays until every album is read")
        read.publish(window([item("track", "t\(index + 1)")]))
    }
    #expect(source.queues.last?.tracks.map(\.id.rawID) == (1...10).map { "t\($0)" })
    #expect(source.queues.last?.sourceKind == .library)

    list.publish(window([albums[11]], sequence: 2, leadingOffset: 11))
    before = reader.windows.count
    store.playAlbums(from: model, sourceName: "Albums")
    #expect(reader.windows.count == before, "moved down the list, it first reads the top, and the page stays")
    try #require(reader.runs.last).answer(DulcetListRun(items: [albums[0]], passed: ["album-1"], nextOffset: 1, ends: false))
    try #require(reader.windows.last).publish(window([item("track", "top")]))
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["top"])
}

@Test @MainActor
func playOnSongsStartsAtTheFirstSongAfterAJump() async throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let source = SystemActionTestSource(session)
    let store = DulcetPresentationStore(source: source)
    let reader = try #require(factory.made.first)
    let model = DulcetLibraryWindowModel(query: .songs)
    model.open(in: session)
    let list = try #require(reader.windows.last)

    list.publish(window([item("track", "a"), item("track", "b")]))
    store.playSongs(from: model, sourceName: "Songs")
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["a", "b"])
    #expect(source.queues.last?.isSongChosen == false, "nobody tapped the first song")

    list.publish(window([item("track", "p")], sequence: 2, leadingOffset: 700))
    let queued = source.queues.count
    store.playSongs(from: model, sourceName: "Songs")
    #expect(source.queues.count == queued, "the letter's own songs are not the start of the list")
    try #require(reader.runs.last).answer(DulcetListRun(items: songs(["a", "b"]), passed: ["a", "b"], nextOffset: 2, ends: false))
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["a", "b"])

    // None of the rows plays here: what is downloaded does, wherever it stands in the list.
    list.publish(window([], sequence: 3))
    store.playSongs(from: model, sourceName: "Songs")
    #expect(reader.windows.last?.query == .downloaded)
    reader.windows.last?.publish(window([item("track", "saved")]))
    #expect(source.queues.last?.tracks.map(\.id.rawID) == ["saved"])
}

@Test
func aPlaylistDownloadIsCompleteOnlyWhenEveryKnownSongIsHere() {
    #expect(DulcetPlaylistDownload(wanted: true, songCount: 3, downloadedCount: 3).isComplete)
    #expect(!DulcetPlaylistDownload(wanted: false, songCount: 3, downloadedCount: 3).isComplete,
            "songs downloaded on their own do not make an undownloaded playlist Downloaded")
    #expect(!DulcetPlaylistDownload(wanted: true, songCount: 0, downloadedCount: 0).isComplete)
    #expect(!DulcetPlaylistDownload(wanted: true, songCount: 3, downloadedCount: 3, songsKnown: false).isComplete)
    #expect(DulcetPlaylistDownload(wanted: true, songCount: 3, downloadedCount: 1, pendingCount: 2).isDownloading)
    #expect(DulcetPlaylistDownload(wanted: true, songCount: 0, songsKnown: false).isDownloading,
            "a playlist whose songs are still being read is on its way")
    #expect(!DulcetPlaylistDownload(wanted: true, songCount: 3, downloadedCount: 1).isDownloading,
            "nothing moving is waiting, not downloading")
}

// MARK: - One connection indicator (round 5: offline and back)

@Test
func theIndicatorSeparatesADeviceWithNoNetworkFromAServerThatDoesNotAnswer() {
    typealias Indicator = DulcetConnectionIndicator
    func choose(_ mode: DulcetLibraryReaderMode, offline: Bool = false, failure: DulcetReaderErrorKind? = nil,
                connecting: Bool = false, serverReadFailed: Bool = false) -> Indicator? {
        Indicator.choose(mode: mode, deviceOffline: offline, connectionFailure: failure,
                         connecting: connecting, serverReadFailed: serverReadFailed)
    }
    // No network path: "You're offline", and nothing to retry.
    let offline = choose(.connected, offline: true)
    #expect(offline?.cause == .deviceOffline)
    #expect(offline?.offersRetry == false)
    #expect(offline?.title == "You’re offline")
    #expect(offline?.presentationDelay == .zero)
    // A failure recorded while the network was gone says nothing about the server.
    #expect(choose(.connected, offline: true, failure: .unreachable)?.cause == .deviceOffline)
    #expect(choose(.deviceOnly, offline: true)?.cause == .deviceOffline)
    // A path with a server that does not answer: say so, and offer Try Again.
    let unreachable = choose(.connected, failure: .unreachable)
    #expect(unreachable?.cause == .serverUnreachable)
    #expect(unreachable?.offersRetry == true)
    #expect(unreachable?.title == "Can’t reach your server")
    #expect(unreachable?.presentationDelay == .seconds(3))
    #expect(choose(.connected, failure: .timeout) == unreachable)
    #expect(choose(.connected, serverReadFailed: true) == unreachable)
    #expect(choose(.connected, offline: true, serverReadFailed: true) == offline)
    #expect(choose(.connected, offline: true, failure: .serverIdentityChanged)?.cause == .differentServer)
    #expect(DulcetReaderSearchScope.deviceOffline(nil).isConnectionFailure)
    #expect(DulcetReaderSearchScope.deviceServerFailed(.timeout, nil).isConnectionFailure)
    #expect(!DulcetReaderSearchScope.deviceWhileServerPending.isConnectionFailure)
    // A saved account not connected in this launch, with a network: the server, never "offline".
    #expect(choose(.deviceOnly)?.cause == .serverUnreachable)
    // Signing in says so only once it has taken longer than usual, and has nothing to retry.
    let connecting = choose(.deviceOnly, connecting: true)
    #expect(connecting?.cause == .connecting)
    #expect(connecting?.title == "Connecting to the server…")
    #expect(connecting?.offersRetry == false)
    #expect(connecting?.presentationDelay == .seconds(5))
    #expect(choose(.deviceOnly, offline: true, connecting: true) == offline)
    #expect(choose(.deviceOnly, failure: .timeout, connecting: true) == unreachable)
    // Connected already: a sign-in renewing itself behind the screens says nothing.
    #expect(choose(.connected, connecting: true) == nil)
    // A refusal is not "unreachable"; a healthy connection says nothing.
    #expect(choose(.connected, failure: .invalidCredentials)?.cause == .connectionFailed)
    #expect(choose(.connected) == nil)
    #expect(choose(.none, offline: true) == nil)
}

@Test @MainActor
func aScreenStatesTheConnectionOnceAndNeverRepeatsItInAFreshnessLine() {
    let offlineFreshness = DulcetReaderFreshness.cached(.offline, asOf: Date())
    let offline = DulcetConnectionIndicator.choose(mode: .connected, deviceOffline: true, connectionFailure: nil, connecting: false)
    func plan(_ freshness: DulcetReaderFreshness, indicator: DulcetConnectionIndicator? = offline,
              shown: Bool = false, local: Bool = false, canReconnect: Bool = true) -> DulcetReaderCopy.StatusPlan {
        DulcetReaderCopy.statusPlan(
            window: window([], freshness: freshness, coverage: "open"), indicator: indicator,
            accountMessageShown: shown, localCollection: local, reconnectAvailable: canReconnect)
    }
    let offlinePlan = plan(offlineFreshness)
    #expect(offlinePlan.indicator?.cause == .deviceOffline)
    #expect(offlinePlan.lines.isEmpty, "the freshness line would say \"You're offline\" a second time")
    #expect(!offlinePlan.offersRetry)
    // The same page, reader offline while the server is unreachable: Try Again belongs to the indicator.
    let unreachable = DulcetConnectionIndicator.choose(mode: .connected, deviceOffline: false, connectionFailure: .unreachable, connecting: false)
    let unreachablePlan = plan(offlineFreshness, indicator: unreachable)
    #expect(unreachablePlan.indicator?.cause == .serverUnreachable)
    #expect(unreachablePlan.lines.isEmpty && !unreachablePlan.offersRetry)
    // A reconnect that is just starting has no indicator yet: say nothing, never a guess.
    #expect(plan(offlineFreshness, indicator: nil).isEmpty)
    // A banner above, a device-only list, or a page that explains itself: nothing more.
    #expect(plan(offlineFreshness, shown: true).isEmpty)
    #expect(plan(offlineFreshness, local: true).isEmpty)
    #expect(plan(.unavailable(.notCachedOffline)).indicator == offline)
    #expect(plan(.cached(.failed(.timeout), asOf: nil), indicator: unreachable) == unreachablePlan)
    #expect(plan(.unavailable(.failed(.unreachable)), indicator: unreachable) == unreachablePlan)
    #expect(plan(.cached(.failed(.serverBusy), asOf: nil), indicator: unreachable) == unreachablePlan)
    #expect(plan(.cached(.failed(.timeout), asOf: nil), indicator: nil).isEmpty)
    // A failed refresh is a different statement: its line and its Try Again, but no indicator.
    let failed = plan(.cached(.failed(.serverBusy), asOf: Date()), indicator: nil)
    #expect(failed.indicator == nil && failed.lines.count == 1 && failed.offersRetry)
    #expect(!plan(.cached(.failed(.serverBusy), asOf: Date()), indicator: nil, canReconnect: false).offersRetry)
    #expect(plan(.live, indicator: nil).isEmpty)
}

@Test @MainActor
func theSessionNamesTheDeviceOfflineOnlyAfterTheGraceAndTheServerOtherwise() throws {
    let (session, reachability, delays, _, _) = try connectedSessionWithManualTime()
    #expect(session.connectionIndicator() == nil, "control: online says nothing")
    reachability.report(reachable: false)
    #expect(!session.isDeviceOffline, "a blip inside the grace is not offline")
    #expect(session.connectionIndicator() == nil)
    #expect(session.connectionIndicator(serverReadFailed: true) == nil,
            "a request failing during the path grace must not produce a server message")
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    #expect(session.isDeviceOffline)
    #expect(session.connectionIndicator()?.cause == .deviceOffline)
    #expect(session.ownsConnectionMessage)
    reachability.report(reachable: true)
    #expect(!session.isDeviceOffline)
}

/// The network's return, not a timer, clears what the outage left on screen (round 5: Listen Now
/// kept "Can't reach your server" for 30-40 s after Airplane Mode went off).
@Test @MainActor
func theNetworksReturnClearsAnOutagesFailureAtOnceAndReconnectsWithoutATimer() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    reachability.report(reachable: true)
    // The server stopped answering while the device was still online: the server is unreachable.
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "unreachable"))
    #expect(session.connectionIndicator()?.cause == .serverUnreachable)
    // Then the device lost its network: the device is what is offline, and that outranks it.
    reachability.report(reachable: false)
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    #expect(session.connectionIndicator()?.cause == .deviceOffline)
    #expect(session.connectionIndicator()?.offersRetry == false)

    let mark = reader.events.count
    reachability.report(reachable: true)
    // No timer ran: the one report did all of it.
    #expect(delays.pending == 1, "only the grace timer is pending")
    #expect(Array(reader.events.dropFirst(mark).filter { !$0.hasPrefix("setNetworkConstrained") }) == ["setOnline(true)", "reconnect"])
    #expect(session.connectionFailure == nil, "the outage's failure is stale the moment a path exists")
    #expect(session.connectionIndicator() == nil, "nothing is said while the reconnect runs")
    // The path can be up before the server answers. No line appears during the grace.
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "unreachable"))
    #expect(session.connectionIndicator() == nil)
    #expect(session.connectionIndicator(serverReadFailed: true) == nil)
}

/// The radio can be up a moment before the server answers: the first reconnect after the path
/// returns may fail. The screens must not wait for the epoch cadence; a short retry, only while the
/// path stays up, finds the server (round 5: 30-40 s of "Can't reach your server").
@Test @MainActor
func aServerSlowBehindTheReturnedNetworkIsRetriedSoonAndStopsAtTheFirstAnswer() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    reachability.report(reachable: true)
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
    reachability.report(reachable: false)
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    reachability.report(reachable: true)
    func reconnects() -> Int { reader.events.filter { $0 == "reconnect" }.count }
    #expect(reconnects() == 1)
    let down = DulcetReaderConnection(epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "unreachable")
    reader.answerConnections(down)
    #expect(session.connectionIndicator() == nil)
    #expect(delays.pending == 2, "a retry and the grace timer")
    delays.advance(by: .milliseconds(900))
    #expect(reconnects() == 1, "not before its time")
    delays.advance(by: .milliseconds(100))
    #expect(reconnects() == 2, "the first retry is a second after the failure")
    reader.answerConnections(down)
    delays.advance(by: .seconds(1))
    #expect(reconnects() == 2, "each retry waits longer than the last")
    delays.advance(by: .seconds(1))
    #expect(reconnects() == 3)
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
    #expect(session.connectionFailure == nil)
    #expect(session.connectionIndicator() == nil)
    #expect(delays.pending == 1, "an answer ends the retries; the grace still covers the screens' own reads")
    delays.advance(by: .seconds(60))
    #expect(reconnects() == 3)

    // Losing the path again cancels a retry that was waiting: the device is offline, not the server.
    reachability.report(reachable: false)
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    reachability.report(reachable: true)
    reader.answerConnections(down)
    #expect(delays.pending == 2)
    reachability.report(reachable: false)
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    let before = reconnects()
    delays.advance(by: .seconds(60))
    #expect(reconnects() == before, "no retry fires into a network that is gone")
    #expect(session.connectionIndicator()?.cause == .deviceOffline)
}

@Test @MainActor
func aLockedHandoffRevalidatesTheReaderWithBoundedRetriesWhilePlaybackWantsIt() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    var wantsPlayback = true
    session.wantsPlaybackConnectionRecovery = { wantsPlayback }
    var availability: [Bool] = []
    session.onServerConnectionChanged = { availability.append($0) }
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let up = DulcetReaderConnection(epochKnown: true, serverReportsNoEpoch: false,
                                    discardedPendingChanges: 0, errorKind: nil)
    let down = DulcetReaderConnection(epochKnown: false, serverReportsNoEpoch: false,
                                      discardedPendingChanges: 0, errorKind: "unreachable")
    reachability.report(reachable: true)
    reader.answerConnections(up)
    session.setForeground(false)
    reachability.report(reachable: true, pathChanged: true)
    func reconnects() -> Int { reader.events.filter { $0 == "reconnect" }.count }
    #expect(reconnects() == 1)
    reader.answerConnections(down)
    delays.advance(by: .seconds(1))
    #expect(reconnects() == 2)
    reader.answerConnections(up)
    #expect(availability.suffix(2) == [false, true])
    #expect(!session.isForeground)

    reachability.report(reachable: true, pathChanged: true)
    reader.answerConnections(down)
    wantsPlayback = false
    delays.advance(by: .seconds(10))
    #expect(reconnects() == 3, "A Pause before the timer fires withdraws its playback reason")

    wantsPlayback = true
    session.retryConnectionForPlayback()
    for wait in [2, 3, 3] {
        delays.advance(by: .seconds(wait))
        reader.answerConnections(down)
    }
    #expect(reconnects() == 6)
    delays.advance(by: .seconds(60))
    #expect(reconnects() == 6, "A locked reader has a bounded retry budget on an unchanged path")
}

/// After a dead spot on a drive with the phone locked and nothing playing, the car's lists stayed on "Can't reach your server".
@Test @MainActor
func theCarsScreenKeepsAskingTheServerBehindALockedPhone() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, foreground: false, delays: delays)
    session.wantsPlaybackConnectionRecovery = { false }
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let down = DulcetReaderConnection(epochKnown: false, serverReportsNoEpoch: false,
                                      discardedPendingChanges: 0, errorKind: "unreachable")
    func reconnects() -> Int { reader.events.filter { $0 == "reconnect" }.count }
    reachability.report(reachable: true)
    session.setInFrontInCar(true)
    var told: [Bool] = []
    session.onServerConnectionChanged = { told.append($0) }
    reachability.report(reachable: true, pathChanged: true)
    reader.answerConnections(down)
    for _ in 0..<6 {
        let before = reconnects()
        delays.advance(by: .seconds(12))
        #expect(reconnects() == before + 1)
        reader.answerConnections(down)
    }
    #expect(!told.contains(false), "a list without an answer takes no songs out of the queue")
    session.setInFrontInCar(false)
    let left = reconnects()
    delays.advance(by: .seconds(60))
    #expect(reconnects() == left, "nobody looks any more")
    session.setInFrontInCar(true)
    #expect(reconnects() == left + 1, "looking again asks at once")
}

@Test @MainActor
func playbackGivingUpOnTheServerAsksItAgainOnAnUnchangedPath() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.wantsPlaybackConnectionRecovery = { false }
    var availability: [Bool] = []
    session.onServerConnectionChanged = { availability.append($0) }
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let up = DulcetReaderConnection(epochKnown: true, serverReportsNoEpoch: false,
                                    discardedPendingChanges: 0, errorKind: nil)
    reachability.report(reachable: true)
    reader.answerConnections(up)
    let before = reader.events.filter { $0 == "reconnect" }.count
    session.checkConnectionAfterPlaybackFailure()
    delays.advance(by: .seconds(1))
    #expect(reader.events.filter { $0 == "reconnect" }.count == before + 1)
    availability.removeAll()
    reader.answerConnections(up)
    #expect(availability == [true])
    session.setForeground(false)
    session.checkConnectionAfterPlaybackFailure()
    delays.advance(by: .seconds(5))
    #expect(reader.events.filter { $0 == "reconnect" }.count == before + 1, "A locked phone has nobody to answer")
}

@Test @MainActor
func aPauseDiscardsTheOldBackgroundRecoveryBudget() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    var wantsPlayback = true
    session.wantsPlaybackConnectionRecovery = { wantsPlayback }
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    reachability.report(reachable: true)
    session.setForeground(false)
    reachability.report(reachable: true, pathChanged: true)
    session.noteSurfaceTransportFailure(from: searchSurface)
    wantsPlayback = false
    delays.advance(by: .seconds(1))
    func reconnects() -> Int { reader.events.filter { $0 == "reconnect" }.count }
    #expect(reconnects() == 1)

    wantsPlayback = true
    session.noteSurfaceTransportFailure(from: searchSurface)
    delays.advance(by: .seconds(3))
    #expect(reconnects() == 1, "An unrelated failure cannot spend the paused song's remaining budget")
    session.retryConnectionForPlayback()
    delays.advance(by: .seconds(3))
    #expect(reconnects() == 2, "A new playback recovery grants its own retry budget")
}

@MainActor private let searchModel = DulcetReaderSearchModel()
@MainActor private var searchSurface: DulcetReaderSurface { DulcetReaderSurface(searchModel) }

/// One screen whose read never gets an answer must not keep the app reconnecting: each reconnect
/// re-reads every screen, and it used to run once a second for as long as the app stayed open.
@Test @MainActor
func aScreenThatFailsAfterEveryAnsweredReconnectAsksEverLessOften() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let up = DulcetReaderConnection(epochKnown: true, serverReportsNoEpoch: false,
                                    discardedPendingChanges: 0, errorKind: nil)
    reader.answerConnections(up)
    reachability.report(reachable: true)
    func reconnects() -> Int { reader.events.filter { $0 == "reconnect" }.count }

    session.noteSurfaceTransportFailure(from: searchSurface)
    var answered = reconnects()
    let start = answered
    var firstMinute = 0
    for second in 1...3_600 {
        delays.advance(by: .seconds(1))
        if reconnects() > answered {
            answered = reconnects()
            reader.answerConnections(up)
            session.noteSurfaceTransportFailure(from: searchSurface)
        }
        if second == 10 { #expect(answered - start >= 3, "The first retries stay prompt") }
        if second == 60 { firstMinute = answered - start }
    }
    #expect(firstMinute <= 6)
    #expect(answered - start <= 15, "\(answered - start) reconnects in an hour")

    // A slow retry is waiting. Playback and another screen do not inherit its wait.
    func reconnectsWithinOneSecond(_ ask: () -> Void) -> Int {
        let before = reconnects()
        ask()
        delays.advance(by: .seconds(1))
        return reconnects() - before
    }
    session.wantsPlaybackConnectionRecovery = { true }
    #expect(reconnectsWithinOneSecond { session.retryConnectionForPlayback() } == 1)
    reader.answerConnections(up)
    session.noteSurfaceTransportFailure(from: searchSurface)
    #expect(reconnectsWithinOneSecond { session.noteSurfaceTransportFailure(from: .discoverHome) } == 1)
    reader.answerConnections(up)

    // An answer the screen does not keep is not recovery; one it keeps is.
    session.noteSurfaceAnswered(searchSurface)
    #expect(reconnectsWithinOneSecond { session.noteSurfaceTransportFailure(from: searchSurface) } == 0)
    session.noteSurfaceAnswered(searchSurface)
    delays.advance(by: .seconds(700))
    reader.answerConnections(up)
    #expect(reconnectsWithinOneSecond { session.noteSurfaceTransportFailure(from: searchSurface) } == 1)
}

/// Leaving Search drops its wait, so the next search is not slowed by an older one's failures.
@Test @MainActor
func aClosedSearchLeavesNoWaitForTheNextOne() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let up = DulcetReaderConnection(epochKnown: true, serverReportsNoEpoch: false,
                                    discardedPendingChanges: 0, errorKind: nil)
    reader.answerConnections(up)
    reachability.report(reachable: true)
    let search = DulcetReaderSearchModel()
    search.open(in: session, query: "a")
    func reconnects() -> Int { reader.events.filter { $0 == "reconnect" }.count }
    for _ in 1...8 {
        session.noteSurfaceTransportFailure(from: DulcetReaderSurface(search))
        delays.advance(by: .seconds(601))
        reader.answerConnections(up)
    }
    func retriesPromptly() -> Bool {
        let before = reconnects()
        session.noteSurfaceTransportFailure(from: DulcetReaderSurface(search))
        delays.advance(by: .seconds(1))
        return reconnects() == before + 1
    }
    #expect(!retriesPromptly())
    delays.advance(by: .seconds(601))
    reader.answerConnections(up)
    search.close()
    #expect(retriesPromptly())
}

/// A slow retry that comes due while the path is only blinking is made once the path is back.
@Test @MainActor
func aRetryDueDuringAShortPathLossIsMadeWhenThePathReturns() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    reader.answerConnections(DulcetReaderConnection(epochKnown: true, serverReportsNoEpoch: false,
                                                    discardedPendingChanges: 0, errorKind: nil))
    reachability.report(reachable: true)
    func reconnects() -> Int { reader.events.filter { $0 == "reconnect" }.count }
    let before = reconnects()
    session.noteSurfaceTransportFailure(from: .discoverHome)
    reachability.report(reachable: false)
    delays.advance(by: .seconds(2))
    #expect(reconnects() == before)
    reachability.report(reachable: true)
    #expect(reconnects() == before + 1)
}

@Test @MainActor
func prolongedServerOutageKeepsTheNextForegroundRetryWithinTheRecoveryBudget() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    let up = DulcetReaderConnection(epochKnown: true, serverReportsNoEpoch: false,
                                    discardedPendingChanges: 0, errorKind: nil)
    let down = DulcetReaderConnection(epochKnown: false, serverReportsNoEpoch: false,
                                      discardedPendingChanges: 0, errorKind: "unreachable")
    reader.answerConnections(up)
    reachability.report(reachable: true)
    func reconnects() -> Int { reader.events.filter { $0 == "reconnect" }.count }
    session.noteSurfaceTransportFailure(from: searchSurface)
    for milliseconds in [1000, 2000, 3000, 3000, 3000] {
        let before = reconnects()
        delays.advance(by: .milliseconds(milliseconds - 100))
        #expect(reconnects() == before)
        delays.advance(by: .milliseconds(100))
        #expect(reconnects() == before + 1)
        reader.answerConnections(down)
    }
    #expect(session.connectionIndicator()?.cause == .serverUnreachable)

    let beforeRecovery = reconnects()
    delays.advance(by: .seconds(3))
    #expect(reconnects() == beforeRecovery + 1,
            "the same path can serve again without a reachability event")
    reader.answerConnections(up)
    #expect(session.connectionIndicator() == nil)
    #expect(delays.pending == 0)
}

@Test @MainActor
func aRefusalIsNotClearedByTheNetworksReturn() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    reachability.report(reachable: true)
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "invalidCredentials"))
    reachability.report(reachable: false)
    delays.advance(by: DulcetLibrarySession.defaultUnreachableGrace)
    reachability.report(reachable: true)
    #expect(session.connectionFailure == .invalidCredentials, "a sign-in the server refused is not a network failure")
}


@Test @MainActor
func aSatisfiedPathHandoffMutesFailuresForFiveSecondsAndKeepsIdentityErrorsVisible() throws {
    let factory = RecordingReaderFactory()
    let reachability = ManualReachability()
    let delays = ManualDelays()
    let session = DulcetLibrarySession(factory: factory, reachability: reachability, delays: delays)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    reachability.report(reachable: true)
    reachability.report(reachable: true, pathChanged: true)
    #expect(reader.events.filter { $0 == "reconnect" }.count == 1)
    #expect(!reader.events.contains("setOnline(false)"))
    reader.answerConnections(DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "timeout"))
    delays.advance(by: .milliseconds(4_999))
    #expect(session.isSettlingConnection)
    #expect(session.connectionIndicator(serverReadFailed: true) == nil)
    let pending = DulcetReaderSearchContent(
        query: "pavement", publication: .init(query: "pavement", sequence: 1, scope: .deviceWhileServerPending, rows: []),
        isSettlingConnection: session.isSettlingConnection, onActivate: { _ in })
    let discover = DulcetDiscoverStatus(
        age: nil, error: .init(code: "upstream-unavailable", retryAt: nil, retryable: true), connection: "online")
    #expect(!discover.showsRefreshStatus(isSettlingConnection: session.isSettlingConnection))
    #expect(discover.showsRefreshStatus(isSettlingConnection: false))
    session.rejectServerIdentity()
    #expect(session.connectionIndicator()?.cause == .differentServer)
    delays.advance(by: .milliseconds(1))
    #expect(!session.isSettlingConnection)
}

@Test @MainActor
func aLateFailedConnectionOrScreenPublicationCannotOverwriteANewerAnswer() throws {
    let factory = RecordingReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    session.open(account: readerAccount, mode: .connected)
    let reader = try #require(factory.made.first)
    session.reconnect()
    let callbacks = reader.connectCompletions
    #expect(callbacks.count == 2)
    let failure = DulcetReaderConnection(
        epochKnown: false, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: "unreachable")
    callbacks.last?(.init(epochKnown: true, serverReportsNoEpoch: false, discardedPendingChanges: 0, errorKind: nil))
    callbacks.first?(failure)
    #expect(session.connectionFailure == nil)

    let search = DulcetReaderSearchModel()
    search.open(in: session, query: "pavement")
    session.reconnect()
    let searchSub = try #require(reader.searches.last)
    searchSub.publish(.init(query: "pavement", sequence: 4, scope: .serverAndDevice, rows: []))
    searchSub.publish(.init(query: "pavement", sequence: 3, scope: .deviceServerFailed(.timeout, nil), rows: []))
    reader.connectCompletions.last?(failure)
    #expect(search.current?.scope == .serverAndDevice)
    #expect(session.connectionFailure == nil, "the search already heard back from the server")

    let artist = DulcetLibraryWindowModel(query: .artist(rawID: "artist"))
    artist.open(in: session)
    let artistSub = try #require(reader.windows.last)
    artistSub.publish(window([], sequence: 7))
    artistSub.publish(window([], freshness: .cached(.failed(.unreachable), asOf: nil), sequence: 6))
    #expect(artist.window?.freshness == .live)
}

@Test
func unavailableAlbumSongsUseTheDevicePathForTheirLabel() {
    #expect(DulcetReaderCopy.trackUnavailable(deviceOffline: true) == "Unavailable offline")
    #expect(DulcetReaderCopy.trackUnavailable(deviceOffline: false) == "Streaming unavailable")
}


@Test func albumSubtitlesOmitPlaceholderYearsAndMissingMetadata() {
    let songs = DulcetStrings.readerCount(.tracks, 12)
    #expect(DulcetStrings.albumMetadata(genre: "Lo-Fi", year: nil, trackCount: 12, downloadedCount: 3) == "Lo-Fi · 3 of 12 songs downloaded")
    #expect(DulcetStrings.albumMetadata(year: nil, trackCount: nil, downloadedCount: 1) == "1 song downloaded")
    #expect(DulcetStrings.albumMetadata(year: nil, trackCount: 12, downloadedCount: 12) == "12 songs downloaded")
    #expect(DulcetStrings.albumMetadata(genre: "Lo-Fi", year: 1994, trackCount: 12) == "Lo-Fi · 1994 · \(songs)")
    #expect(DulcetStrings.albumMetadata(genre: "Lo-Fi", year: 1, trackCount: 12) == "Lo-Fi · \(songs)")
    #expect(DulcetStrings.albumMetadata(genre: " ", year: 0, originalReleaseDate: "1994-02-14", trackCount: nil) == "1994")
    #expect(DulcetStrings.albumMetadata(year: nil, trackCount: 12) == songs)
    #expect(DulcetStrings.albumMetadata(genre: "\n", year: nil, trackCount: nil) == nil)
}

@Test func everyReaderAlbumDateRejectsSentinelYearsAndUsesAValidOriginalDate() throws {
    func album(year: Int?, originalDate: String? = nil) -> DulcetReaderItem {
        DulcetReaderItem(
            kind: "album", providerInstanceID: "provider-reader", rawID: "album-date",
            title: "Album", artistName: "Artist", artistRawID: "artist-1",
            albumTitle: nil, albumRawID: nil, year: year, genre: nil,
            durationMilliseconds: nil, songCount: 12, albumCount: nil,
            discNumber: nil, trackNumber: nil, sourceContainer: nil, artworkKey: nil,
            owner: nil, favourite: nil, rating: nil, playCount: nil, playability: nil,
            detailComplete: true, metadataMissing: false, originalReleaseDate: originalDate
        )!
    }

    #expect(album(year: 1).albumSubtitle == "Artist")
    #expect(album(year: 1899).displayReleaseDate == nil)
    #expect(album(year: 1900).albumSubtitle == "Artist · 1900")
    #expect(album(year: 1, originalDate: "1994-02-14").albumSubtitle == "Artist · 1994")
    #expect(album(year: 1, originalDate: "1994-02-14").displayReleaseDate == "1994-02-14")
    #expect(album(year: 1994, originalDate: "0001-01-01").displayReleaseDate == "1994")
    #expect(album(year: nil, originalDate: "0001").displayReleaseYear == nil)
    #expect(try #require(album(year: 1994).displayReleaseYear) == 1994)
}

@Test func releaseDatesReadInThePersonsOwnFormatAndDoNotBreak() {
    func text(_ date: String?, _ locale: String = "en_US") -> String? {
        DulcetReleaseDatePresentation.text(date, locale: Locale(identifier: locale))
    }
    #expect(text("2026-02-01") == "Feb\u{00A0}1,\u{00A0}2026")
    #expect(text("2026-02") == "Feb\u{00A0}2026")
    #expect(text("2026") == "2026")
    #expect(text("2026-02-01", "de_DE")?.hasPrefix("1.") == true)
    #expect(text("2026-02-00") == "Feb\u{00A0}2026" && text("2026-00-00") == "2026" && text("2026-02-31") == "Feb\u{00A0}2026")
    #expect(text("0001-01-01") == nil && text(nil) == nil)
}

@Test func aLeadingEmptyDateComponentIsNotAYear() {
    #expect(DulcetReleaseDatePresentation.originalDate("-1994-02-14") == nil)
    #expect(DulcetReleaseDatePresentation.year(nil, originalReleaseDate: "-1994-02-14") == nil)
    #expect(DulcetReleaseDatePresentation.year(1994, originalReleaseDate: "-1994-02-14") == 1994)
}

/// Downloaded's album asks the core for the album with only its downloaded songs; the whole album is
/// the plain album request (spec §14.5.2).
@Test
func downloadedAlbumAsksForTheDownloadedSongsOfTheAlbum() {
    let downloaded = DulcetLibraryQuery.downloadedAlbum(rawID: "al-7")
    #expect(downloaded.request.kind == "album")
    #expect(downloaded.request.rawID == "al-7")
    #expect(downloaded.request.listType == "downloaded")
    #expect(downloaded.isDownloaded)
    let complete = DulcetLibraryQuery.album(rawID: "al-7")
    #expect(complete.request.listType == nil)
    #expect(!complete.isDownloaded)
}

// A queue started from a whole list goes on past the songs it was handed.

@MainActor
private final class FeederRig {
    let factory = RecordingReaderFactory()
    let session: DulcetLibrarySession
    let reader: RecordingReader
    let feeder: DulcetQueueFeeder
    private(set) var added: [[String]] = []

    init(feeder: DulcetQueueFeeder = DulcetQueueFeeder()) throws {
        session = DulcetLibrarySession(factory: factory)
        session.open(account: readerAccount, mode: .connected)
        reader = try #require(factory.made.first)
        self.feeder = feeder
    }

    func begin(_ source: DulcetQueueFeeder.Source, _ raw: [String]) {
        feeder.begin(source, named: "Songs", queued: raw.compactMap { item("track", $0).playableTrack },
                     endingAt: .init(passed: raw, offset: 700 + raw.count), in: session)
    }

    /// The queue as it now is; songs land after a turn, as they do in the store.
    func queue(_ raw: [String], playing: Int, repeatsAll: Bool = false) async {
        feeder.queueChanged(.init(songs: raw.map { item("track", $0).id }, playing: playing, repeatsAll: repeatsAll), in: session) { [weak self] tracks, _ in
            self?.added.append(tracks.map(\.id.rawID))
            return true
        }
        await settle()
    }

    func settle() async { for _ in 0..<8 { await Task.yield() } }
}

private func songs(_ raw: [String]) -> [DulcetReaderItem] { raw.map { item("track", $0) } }

@Test @MainActor
func anAnswerForAQueueThatIsGoneAddsNothing() async throws {
    let next = DulcetListRun(items: songs(["b"]), passed: ["b"], nextOffset: 702, ends: false)
    // Something else was played.
    let rig = try FeederRig()
    rig.begin(.songs(.songs), ["a"])
    await rig.queue(["a"], playing: 0)
    let late = try #require(rig.reader.runs.last)
    rig.feeder.stop()
    late.answer(next)
    await rig.settle()
    #expect(rig.added.isEmpty)

    // Something else plays although nobody said so, and a cleared player.
    for now in [["other"], []] {
        rig.begin(.songs(.songs), ["a"])
        await rig.queue(["a"], playing: 0)
        let read = try #require(rig.reader.runs.last)
        await rig.queue(now, playing: 0)
        read.answer(next)
        await rig.settle()
        #expect(rig.added.isEmpty)
    }

    // Another account.
    rig.begin(.songs(.songs), ["a"])
    let other = DulcetLibraryReaderAccount(providerInstanceID: "provider-other", normalizedServerURL: "https://other.example.invalid",
                                           username: "listener", password: "secret", allowLocalHTTP: false)
    rig.session.open(account: other, mode: .connected)
    await rig.queue(["a"], playing: 0)
    #expect(rig.added.isEmpty && !rig.feeder.isFed)
}

@Test @MainActor
func myLibraryPlaysOnInTheOrderItWasStartedIn() async throws {
    let name = "queue-feeder-\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: name))
    defer { defaults.removePersistentDomain(forName: name) }
    let first = try FeederRig()
    first.feeder.remember(in: defaults)
    first.feeder.begin(.myLibrary, named: "Songs", queued: ["a", "b"].compactMap { item("track", $0).playableTrack },
                       endingAt: .init(passed: ["a", "b"]), inOrder: ["a", "b", "c", "d", "e"], in: first.session)
    let again = try FeederRig()
    again.feeder.remember(in: defaults)
    // Another page sorts it by date and shows only favorites, and d has been taken out.
    var library = DulcetMyLibrarySnapshot(availability: .available, songs: songs(["e"]))
    library.allSongs = songs(["e", "new", "c", "b", "a"])
    again.reader.libraryHandler?(library)
    await again.queue(["a", "b"], playing: 0)
    #expect(again.added == [["c", "e"]])
}

@Test @MainActor
func myLibraryPlaysPastTheSavedSliceAndRepeatsFromTheTop() async throws {
    let name = "queue-feeder-\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: name))
    defer { defaults.removePersistentDomain(forName: name) }
    let first = try FeederRig()
    first.feeder.remember(in: defaults)
    let queued = try #require(item("track", "500").playableTrack)
    first.feeder.begin(.myLibrary, named: "Songs", queued: [queued], endingAt: .init(passed: ["500"]),
                       inOrder: (0...5301).map(String.init), in: first.session)
    let again = try FeederRig()
    again.feeder.remember(in: defaults)
    // Only the first song, the queue's end, the last saved song and two more remain.
    again.reader.libraryHandler?(.init(availability: .available, songs: songs(["0", "500", "5299", "5300", "5301"])))
    await again.queue(["500"], playing: 0)
    #expect(again.added == [["5299", "5300", "5301"]])
    await again.queue(["5301"], playing: 0, repeatsAll: true)
    #expect(again.added.last?.first == "0")
}

@Test @MainActor
func aRestoredQueueGoesOnWhereItWas() async throws {
    let name = "queue-feeder-\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: name))
    defer { defaults.removePersistentDomain(forName: name) }
    let first = try FeederRig()
    first.feeder.remember(in: defaults)
    let sources: [(DulcetQueueFeeder.Source, DulcetLibraryQuery)] = [
        (.songs(.songs), .songs), (.songs(.songsFound("rain")), .songsFound("rain")), (.albums(.albums(.newest)), .albums(.newest)),
    ]
    for (source, query) in sources {
        first.begin(source, ["a", "b"])
        let again = try FeederRig()
        again.feeder.remember(in: defaults)
        await again.queue([], playing: 0)
        #expect(again.feeder.isFeeding, "the player is still empty while the app opens")
        await again.queue(["a", "b"], playing: 1)
        let read = try #require(again.reader.runs.last)
        #expect(read.query == query && read.after == ["b", "a"] && read.offset == 702)
    }
    first.feeder.stop()
    let cleared = try FeederRig()
    cleared.feeder.remember(in: defaults)
    #expect(!cleared.feeder.isFed)
}
