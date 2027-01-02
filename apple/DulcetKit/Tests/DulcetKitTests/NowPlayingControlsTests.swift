#if os(macOS) || os(iOS) || os(tvOS)
import Foundation
import SwiftUI
import Testing
@testable import DulcetKit

// Now Playing's heart and lyrics controls (spec §16.20, §18.4). The heart is the rows' heart:
// it names the playing track, goes through the same session, and so pends, holds and settles
// exactly as a row's does. These run on every Apple platform the DulcetKit suite runs on, so the
// footer's platform branches are each pinned where they compile.

// MARK: - Fakes

@MainActor
private final class HeartReader: DulcetLibraryReading {
    private(set) var favourites: [(DulcetFavouriteTarget, Bool)] = []
    private(set) var ratings: [(DulcetFavouriteTarget, Int)] = []
    var outcomeHandler: (@MainActor (DulcetFavouriteOutcome) -> Void)?

    func subscribeWindow(
        _ query: DulcetLibraryQuery,
        onPublication: @escaping @MainActor (DulcetLibraryWindow) -> Void
    ) -> any DulcetLibraryWindowSubscribing { HeartWindow() }

    func subscribeSearch(
        onPublication: @escaping @MainActor (DulcetReaderSearchPublication) -> Void
    ) -> any DulcetLibrarySearchSubscribing { HeartSearch() }

    func setFavourite(_ target: DulcetFavouriteTarget, favourite: Bool) -> Bool {
        favourites.append((target, favourite))
        return true
    }

    func setRating(_ target: DulcetFavouriteTarget, rating: Int) -> Bool {
        ratings.append((target, rating))
        return true
    }

    func subscribeFavouriteOutcomes(
        _ handler: @escaping @MainActor (DulcetFavouriteOutcome) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        outcomeHandler = handler
        return HeartCancellable()
    }

    func pendingChangeCount(
        completion: @escaping @MainActor (DulcetPendingChanges) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        completion(DulcetPendingChanges(count: 0))
        return HeartCancellable()
    }

    func connect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        HeartCancellable()
    }

    func reconnect(completion: @escaping @MainActor (DulcetReaderConnection) -> Void) -> any DulcetLibraryReaderCancellable {
        HeartCancellable()
    }

    func setOnline(_ reachable: Bool) {}
    func setForeground(_ foreground: Bool) {}
    func setNetworkConstrained(_ constrained: Bool) {}
    func setupFailed(completion: @escaping @MainActor (Bool) -> Void) -> any DulcetLibraryReaderCancellable {
        HeartCancellable()
    }
    /// A reader whose thread has not stopped yet keeps its completion here.
    var holdsClose = false
    private(set) var pendingClose: (@MainActor () -> Void)?
    func close(completion: @escaping @MainActor () -> Void) {
        if holdsClose { pendingClose = completion } else { completion() }
    }
}

@MainActor
private final class HeartWindow: DulcetLibraryWindowSubscribing {
    func loadMore() {}
    func loadBefore() {}
    func setViewport(first: Int, last: Int) {}
    func close() {}
}

@MainActor
private final class HeartSearch: DulcetLibrarySearchSubscribing {
    func updateQuery(_ text: String) {}
    func refresh() {}
    func close() {}
}

private final class HeartCancellable: DulcetLibraryReaderCancellable {
    func cancel() {}
}

@MainActor
private final class HeartReaderFactory: DulcetLibraryReaderMaking {
    private(set) var made: [HeartReader] = []

    func makeReader(account: DulcetLibraryReaderAccount, foreground: Bool) -> any DulcetLibraryReading {
        let reader = HeartReader()
        made.append(reader)
        return reader
    }
}

/// The deterministic Now Playing, with a reader session beside it.
@MainActor
private final class NowPlayingWithSession: DulcetDataSource, DulcetLibrarySessionProviding {
    private let fixture = DulcetDeterministicDataSource(initialState: .nowPlaying)
    let librarySession: DulcetLibrarySession?

    init(session: DulcetLibrarySession?) {
        librarySession = session
    }

    var currentSnapshot: DulcetSnapshot { fixture.currentSnapshot }
    func setSnapshotHandler(_ handler: @escaping @MainActor (DulcetSnapshot) -> Void) {
        fixture.setSnapshotHandler(handler)
    }
    func send(_ action: DulcetPresentationAction) { fixture.send(action) }
}

private func account(_ providerInstanceID: String) -> DulcetLibraryReaderAccount {
    DulcetLibraryReaderAccount(
        providerInstanceID: providerInstanceID,
        normalizedServerURL: "https://music.example.invalid",
        username: "listener",
        password: "fixture-password",
        allowLocalHTTP: false
    )
}

// MARK: - The footer

@Test @MainActor
func theNowPlayingFooterOffersTheHeartAndLyricsOnEveryApplePlatform() {
    typealias Player = DulcetNowPlayingView
    let offered = Player.footerControls(offersFavourite: true, showsQueueToggle: true)
    let withheld = Player.footerControls(offersFavourite: false, showsQueueToggle: true)
    #expect(offered == withheld, "server-side rating and favorite capabilities cannot hide player modes")
    #expect(!offered.contains(.rating) && !offered.contains(.sleepTimer), "track actions belong in More")
    #expect(offered == [.lyrics, .airPlay, .upNext])
    #expect(!Player.footerControls(offersFavourite: true, showsQueueToggle: false).contains(.upNext))
    #expect(Player.footerRows(offered) == [offered], "one compact row leaves room for transport and volume")
}

@Test
func lyricsInOneColumnAreWideEnoughToReadAcrossARoomOnATelevision() {
#if os(tvOS)
    #expect(DulcetNowPlayingView.oneColumnLyricsMaxWidth >= 1_000)
#else
    #expect(DulcetNowPlayingView.oneColumnLyricsMaxWidth == 600)
#endif
}

// MARK: - The heart

@Test @MainActor
func nowPlayingOffersTheHeartOnlyWhileTheReaderHoldsThePlayingTracksAccount() throws {
    let noSession = DulcetPresentationStore(source: NowPlayingWithSession(session: nil))
    let track = try #require(noSession.snapshot.nowPlaying?.current)
    #expect(noSession.nowPlayingFavourite(for: track) == nil, "no reader session, no heart")

    let factory = HeartReaderFactory()
    let unopened = DulcetLibrarySession(factory: factory)
    let unopenedStore = DulcetPresentationStore(source: NowPlayingWithSession(session: unopened))
    #expect(unopenedStore.nowPlayingFavourite(for: track) == nil, "no reader yet, no heart")

    let foreign = DulcetLibrarySession(factory: HeartReaderFactory())
    foreign.open(account: account("another-server"), mode: .connected)
    let foreignStore = DulcetPresentationStore(source: NowPlayingWithSession(session: foreign))
    #expect(foreignStore.nowPlayingFavourite(for: track) == nil,
            "a track from another account cannot be starred through this reader")
    #expect(foreignStore.playingTrackFavourite == nil)

    // Switching accounts: the session already names the track's account while the previous
    // reader is still stopping, and until the new one opens nothing can be changed.
    let swapping = DulcetLibrarySession(factory: factory)
    swapping.open(account: account("another-server"), mode: .connected)
    try #require(factory.made.last).holdsClose = true
    swapping.open(account: account(track.id.providerInstanceID), mode: .connected)
    #expect(swapping.account?.providerInstanceID == track.id.providerInstanceID && swapping.reader == nil)
    let swappingStore = DulcetPresentationStore(source: NowPlayingWithSession(session: swapping))
    #expect(swappingStore.nowPlayingFavourite(for: track) == nil, "no reader to take the change, no heart")

    let session = DulcetLibrarySession(factory: factory)
    session.open(account: account(track.id.providerInstanceID), mode: .connected)
    let store = DulcetPresentationStore(source: NowPlayingWithSession(session: session))
    let favourite = try #require(store.nowPlayingFavourite(for: track))
    #expect(favourite.target == DulcetFavouriteTarget(kind: .track, id: track.id))
    #expect(favourite.published == track.isFavorite, "before any tap, the queue's own copy")

    // The stars beside the heart are offered by exactly the same rule, so the two never part.
    #expect(noSession.nowPlayingRating(for: track) == nil)
    #expect(unopenedStore.nowPlayingRating(for: track) == nil)
    #expect(foreignStore.nowPlayingRating(for: track) == nil)
    #expect(swappingStore.nowPlayingRating(for: track) == nil)
    let rating = try #require(store.nowPlayingRating(for: track))
    #expect(rating.target == favourite.target)
    // What a star press does: through the same reader as the heart.
    session.setRating(rating.target, rating: 4)
    let reader = try #require(factory.made.last)
    #expect(reader.ratings.count == 1)
    #expect(reader.ratings.last?.0 == favourite.target)
    #expect(reader.ratings.last?.1 == 4)
}

@Test @MainActor
func theNowPlayingHeartIsTheRowsHeartPendingHeldAndSaved() throws {
    let factory = HeartReaderFactory()
    let session = DulcetLibrarySession(factory: factory)
    let probe = DulcetPresentationStore(source: NowPlayingWithSession(session: nil))
    let track = try #require(probe.snapshot.nowPlaying?.current)
    session.open(account: account(track.id.providerInstanceID), mode: .connected)
    let reader = try #require(factory.made.first)
    let store = DulcetPresentationStore(source: NowPlayingWithSession(session: session))
    let before = try #require(store.nowPlayingFavourite(for: track))
    let wasFavourite = session.isFavourite(track.id, published: before.published)

    // What the Now Playing button does on a press.
    #expect(session.toggleFavourite(before.target, published: before.published))
    let after = try #require(store.nowPlayingFavourite(for: track))
    #expect(session.isFavourite(track.id, published: after.published) == !wasFavourite,
            "the heart changes with the press, before any request is answered")
    // A row drawing the same track from an older publication shows the tap too.
    #expect(session.isFavourite(track.id, published: wasFavourite) == !wasFavourite)
    #expect(session.favouriteState(after.target) == .pending)
    #expect(reader.favourites.count == 1)
    #expect(reader.favourites.last?.0 == DulcetFavouriteTarget(kind: .track, id: track.id))
    #expect(reader.favourites.last?.1 == !wasFavourite)
    #expect(store.playingTrackFavourite?.isFavourite == !wasFavourite,
            "the lock screen and the menu read the same heart")

    let rawID = track.id.rawID
    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "held", targetKind: "track", rawID: rawID, field: "favourite", errorKind: "forbidden"))
    #expect(session.favouriteState(after.target) == .held(.forbidden))
    #expect(session.isFavourite(track.id, published: after.published) == !wasFavourite)

    reader.outcomeHandler?(DulcetFavouriteOutcome(
        kind: "saved", targetKind: "track", rawID: rawID, field: "favourite", errorKind: nil))
    #expect(session.favouriteState(after.target) == .settled)
    let saved = try #require(store.nowPlayingFavourite(for: track))
    #expect(saved.published == !wasFavourite, "a saved change stays on the heart")
}

@Test
func tvScrubberStopsHoldingWhenFocusLeaves() {
    var hold = DulcetTVScrubberHold()
    let started = hold.beginHold(1, value: 30, duration: 200, isSeekable: true)
    #expect(started?.began == true)
    #expect(started?.value == 40)
    #expect(hold.isHolding)

    let goesThere = hold.focusLost()
    #expect(goesThere)
    #expect(!hold.isHolding)
    #expect(hold.aim == nil)
    let next = hold.stepHold(value: 40, duration: 200, isSeekable: true), stillWaits = hold.releaseHold()
    #expect(next == nil)
    #expect(!stillWaits)
}

@Test @MainActor
func holdFocusYieldsOnceThePersonMoves() async {
    let arrivalFocus = DulcetArrivalFocus()
    var claims = 0
    var focused = false
    await dulcetHoldFocus(
        interval: .milliseconds(1),
        unlessMoved: arrivalFocus,
        while: { true },
        isFocused: { focused },
        setFocused: { value in
            claims += 1
            focused = value
            if claims == 1 {
                focused = false
                arrivalFocus.nativeFocusChanged(isOnBar: false, directional: true)
            }
        }
    )
    #expect(claims == 1)
    #expect(!focused)
}
#endif


#if os(iOS)
@Test @MainActor
func playerPanCommitsAShortFlickButReturnsFromTheSameTravelAtRest() {
    #expect(DulcetPlayerTransition.commitsPan(distance: 36, velocity: 845, travel: 850))
    #expect(!DulcetPlayerTransition.commitsPan(distance: 36, velocity: 0, travel: 850))
    #expect(!DulcetPlayerTransition.commitsPan(distance: 36, velocity: -845, travel: 850))
    #expect(!DulcetPlayerTransition.commitsPan(distance: 8, velocity: 950, travel: 850))
    #expect(DulcetPlayerTransition.commitsPan(distance: 225, velocity: 0, travel: 850))
}
#endif

#if os(macOS)
// MARK: - Lyrics beside the page

extension HeartReader: DulcetLyricsReading {
    func readLyrics(
        _ request: DulcetLyricsRequest,
        mode: DulcetLyricsReadMode,
        completion: @escaping @MainActor (DulcetLyricsPublication) -> Void
    ) {
        completion(DulcetLyricsPublication(trackRawID: request.trackRawID, state: "lyrics", document: DulcetLyricsDocument(
            synced: true, lines: (0..<200).map { DulcetLyricsLine(text: "A line being sung", startMilliseconds: $0 * 3_000) },
            language: nil, trimmed: false, cursor: { DulcetLyricsCursor(index: Int($0 / 3_000), lastIndex: Int($0 / 3_000), isInterlude: false) }
        ), freshness: .live, breakerOpen: false, errorKind: nil))
    }
}

/// The panel stands on the window, not on the player's artwork: its lines were white there, also in light mode.
@Test(arguments: [NSAppearance.Name.aqua, .darkAqua]) @MainActor
func theLyricsBesideThePageStandOutFromTheWindow(_ appearance: NSAppearance.Name) async throws {
    let session = DulcetLibrarySession(factory: HeartReaderFactory())
    let store = DulcetPresentationStore(source: NowPlayingWithSession(session: session))
    let track = try #require(store.snapshot.nowPlaying?.current)
    session.open(account: account(track.id.providerInstanceID), mode: .connected)
    let view = NSHostingView(rootView: DulcetMacPanelContent(store: store, panel: .lyrics)
        .background(Color.dulcetWindow)
        .environment(store)
        .environment(\.colorScheme, appearance == .darkAqua ? .dark : .light))
    view.appearance = NSAppearance(named: appearance)
    let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 320, height: 500), styleMask: [.borderless], backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentView = view
    defer { window.close() }

    func strongest() throws -> CGFloat {
        view.layoutSubtreeIfNeeded()
        let bitmap = try #require(view.bitmapImageRepForCachingDisplay(in: view.bounds))
        view.cacheDisplay(in: view.bounds, to: bitmap)
        func gray(_ x: Int, _ y: Int) -> CGFloat { bitmap.colorAt(x: x, y: y)?.usingColorSpace(.genericGamma22Gray)?.whiteComponent ?? 0 }
        let window = gray(2, 2)
        #expect(appearance == .darkAqua ? window < 0.3 : window > 0.8, "the window's own color, \(window)")
        return stride(from: 0, to: bitmap.pixelsHigh, by: 2).lazy.flatMap { y in
            stride(from: 0, to: bitmap.pixelsWide, by: 2).lazy.map { abs(gray($0, y) - window) }
        }.max() ?? 0
    }
    var difference: CGFloat = 0
    for _ in 0..<40 where difference < 0.6 {
        try await Task.sleep(for: .milliseconds(25))
        difference = try strongest()
    }
    #expect(difference >= 0.6, "the line being sung against the window: \(difference)")
}
#endif
