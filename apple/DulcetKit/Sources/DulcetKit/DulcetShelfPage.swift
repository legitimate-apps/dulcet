#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// Which parts of a page of shelves are up, and which still have a place held for them. Pure, so the
/// promise is pinned by tests: whatever order the answers come in, a part that is on screen is
/// never pushed or pulled by another one.
///
/// A page never shown holds a place for every part, and each fills when its own answer comes. A place
/// whose part has nothing closes where nobody sees it, or while the listener has not touched the
/// page. After that a part comes or goes only where the change is below the screen; anywhere else it
/// waits for the next visit.
struct DulcetShelfPageLayout<Slot: Hashable & Sendable>: Equatable, Sendable {
    enum Answer: Hashable, Sendable { case waiting, content, nothing }

    let slots: [Slot]
    /// Parts of a height nobody can know before they come. No place is held for them: they join
    /// below the screen or at the next visit.
    let placeless: Set<Slot>
    /// The parts that are up, in page order.
    private(set) var shown: [Slot] = []
    /// The parts a quiet place is held for.
    private(set) var held: Set<Slot>
    /// The parts that have answered.
    private var decided: Set<Slot> = []

    init(_ slots: [Slot], placeless: Set<Slot> = []) {
        self.slots = slots
        self.placeless = placeless
        held = Set(slots).subtracting(placeless)
    }

    var isComplete: Bool { decided.count == slots.count }

    /// The page as it was last seen. A part of it that this device has nothing of was not on it, so
    /// it holds nothing up; only what stands under the last stored part is still open.
    mutating func restore(_ answers: [Slot: Answer]) {
        if let last = slots.lastIndex(where: { answers[$0] == .content }) {
            shown = slots[...last].filter { answers[$0] == .content }
            decided = Set(slots[...last])
            held.subtract(decided)
        }
        take(answers, mayClose: { _ in true }, mayMove: { _ in true })
    }

    /// `mayClose` says whether a held place may go, and `mayMove` whether what stands at a part may
    /// move: nil asks about what follows the last one. `inOrder` fills the page from its top, for
    /// sizes of text at which a held place cannot know the height of what comes.
    mutating func take(_ answers: [Slot: Answer], inOrder: Bool = false,
                       mayClose: (Slot) -> Bool, mayMove: (Slot?) -> Bool) {
        // A page that turned out empty has nothing to hold still, so it starts again.
        if shown.isEmpty, isComplete, slots.contains(where: { (answers[$0] ?? .waiting) != .nothing }) {
            let empty = slots.filter { answers[$0] == .nothing }
            self = Self(slots, placeless: placeless)
            held.subtract(empty)
        }
        for (index, slot) in slots.enumerated() {
            if inOrder, held.contains(slot) || !decided.contains(slot), !decided.isSuperset(of: slots[..<index]) { continue }
            let answer = answers[slot] ?? .waiting
            guard answer != .waiting else { continue }
            decided.insert(slot)
            if held.contains(slot) {
                if answer == .content { insert(slot) } else if inOrder || mayClose(slot) { held.remove(slot) }
            } else if shown.contains(slot) {
                if answer == .nothing, mayMove(slot) { shown.removeAll { $0 == slot } }
            } else if answer == .content {
                let after = slots[(index + 1)...].first { shown.contains($0) || held.contains($0) }
                // Filled from the top, there is nothing but quiet places underneath.
                if inOrder && after.map(held.contains) == true || mayMove(after) { insert(slot) }
            }
        }
        if shown.isEmpty, isComplete { held = [] }
    }

    private mutating func insert(_ slot: Slot) {
        held.remove(slot)
        shown = slots.filter { $0 == slot || shown.contains($0) }
    }
}

/// Large cards keep their places for a whole visit: the same ones take fresh words, and new ones may
/// only join at the end.
enum DulcetHeldCards {
    static func updated<Card: Identifiable>(_ held: [Card], with next: [Card]) -> [Card] {
        let fresh = Dictionary(next.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let kept = held.map { fresh[$0.id] ?? $0 }
        let ids = Set(held.map(\.id))
        guard ids.isSubset(of: Set(fresh.keys)) else { return kept }
        return kept + next.filter { !ids.contains($0.id) }
    }
}

/// Home or New: the windows of its shelves, and what of them is up.
///
/// The session makes both when it opens a reader, and reads what the device has of them before
/// anything else, so a page that was ever shown has its last content when it is first drawn.
@MainActor
@Observable
final class DulcetShelfPageModel {
    enum Kind { case home, new }
    enum Slot: Hashable, Sendable { case cards, shelf(DulcetListenNowShelf), requests, outside(DulcetDiscoverShelf)
        /// How high it is, nobody knows before it comes.
        var isPlaceless: Bool { switch self { case .requests, .outside: true; case .cards, .shelf: false } }
    }

    let kind: Kind
    /// False until the stored page has been read. Until then the page shows the places it holds.
    private(set) var isReady = false
    private(set) var layout: DulcetShelfPageLayout<Slot>
    /// The last content of each shelf: what is drawn while the shelf is up.
    private(set) var drawn: [DulcetListenNowShelf: DulcetLibraryWindow] = [:]
    private(set) var outcomes: [DulcetListenNowShelf: DulcetShelfOutcome] = [:]
    private(set) var serverReadFailed = false
    /// Albums each shelf puts last because the page has them higher up. Settled when the shelf goes up.
    private(set) var above: [DulcetListenNowShelf: Set<DulcetProviderItemID>] = [:]
    private(set) var picks: [DulcetListenNowPick] = []
    private(set) var cards: [DulcetStorefrontCard] = []
    /// The newest choice of cards, which may still be waiting for the next visit.
    private(set) var plannedCards: [DulcetStorefrontCard] = []
    private(set) var photos: [DulcetProviderItemID: DulcetArtistPhoto] = [:]
    /// The last answers of the shelves whose music may not be on the server.
    private(set) var outside: [DulcetDiscoverShelf: DulcetDiscoverShelfPage] = [:]
    private(set) var requests: [DulcetWishRow] = []
    private(set) var discover: DulcetDiscoverModel?
    /// Covers a mix's collage passes over: the server has no picture for them.
    private(set) var coverless: Set<DulcetArtworkReference> = []
    /// Of those, the ones it has a picture for by now. They join where nobody sees the collage change.
    @ObservationIgnored private var foundCovers: Set<DulcetArtworkReference> = []
    /// How many songs of each album are in the Library, for the line on a Hear the Rest card.
    var savedSongs: [String: Int] = [:] {
        didSet { if savedSongs != oldValue { update() } }
    }
    /// What the page's views say about where they are. Never observed: a change of it draws nothing.
    @ObservationIgnored var belowScreen: [Slot?: Bool] = [:]
    @ObservationIgnored var isAtTop = true { didSet { if !isAtTop { wasTouched = true } } }
    /// The listener has a hand on this visit's page: from now on no place on the screen closes.
    @ObservationIgnored var wasTouched = false
    @ObservationIgnored var reducesMotion = false
    /// Words wrap at the accessibility sizes, and no place can be held for a height nobody knows. The
    /// page then fills from its top.
    @ObservationIgnored var fillsInOrder = false { didSet { if fillsInOrder != oldValue { update() } } }
    /// Parts that filled a held place in this visit. They stay at least as tall as the place was.
    private(set) var filledPlaces: Set<Slot> = []

    /// Under the player, or with the app in the background, nobody is looking: everything takes its
    /// place at once, and coming back is a new visit.
    @ObservationIgnored var isCovered = false { didSet { if isCovered != oldValue { beginVisit() } } }
    @ObservationIgnored var isInBackground = false { didSet { if isInBackground != oldValue { beginVisit(); if isInBackground { leaving() } } } }

    private(set) var storedPageWasRead = false
    @ObservationIgnored private(set) var windows: [DulcetListenNowShelf: DulcetLibraryWindowModel] = [:]
    @ObservationIgnored private weak var session: DulcetLibrarySession?
    @ObservationIgnored private var visits = 0
    @ObservationIgnored private var visiting = false
    @ObservationIgnored private var stored: DulcetStoredPages?
    /// How the page was last drawn, which decides the pictures its first screen has.
    private struct Drawing {
        weak var store: DulcetPresentationStore?
        let width: CGFloat
        let scale: CGFloat
        let accessibilityText: Bool
    }
    @ObservationIgnored private var drawing: Drawing?
    @ObservationIgnored private var keeping: Task<Void, Never>?
    @ObservationIgnored private var triesLeft = 0
    @ObservationIgnored private var kept: DulcetPageFiles.Page?
    @ObservationIgnored private var keptPictures: [DulcetArtworkReference: DulcetPageFiles.Picture] = [:]
    /// How the page is drawn, for a stored page that comes after its first frame.
    @ObservationIgnored private var showsLate: (@MainActor () -> Void)?
    @ObservationIgnored private let opened = ContinuousClock.now

    static func slots(_ kind: Kind) -> [Slot] {
#if os(tvOS)
        // Without the shelves of music that isn't on the server: its pages are not made for a remote.
        return switch kind {
        case .home: [.cards] + DulcetListenNowShelf.home.map(Slot.shelf)
        case .new: [.cards] + (DulcetListenNowShelf.storefront + [.random]).map(Slot.shelf)
        }
#else
        switch kind {
        case .home: [.cards] + DulcetListenNowShelf.home.map(Slot.shelf) + [.outside(.similarArtists)]
        case .new: [.cards, .requests] + DulcetListenNowShelf.storefront.map(Slot.shelf)
            + [.outside(.topSongs), .outside(.topAlbums), .outside(.newReleases), .outside(.topPlaylists), .shelf(.random)]
        }
#endif
    }

    /// Every shelf the page reads, those its top is made of first.
    private static func reads(_ kind: Kind) -> [DulcetListenNowShelf] {
        let shelves = slots(kind).compactMap { if case let .shelf(shelf) = $0 { shelf } else { nil } }
        // The cards' own shelves come first, and Home reads New Releases for a card alone.
        let first: [DulcetListenNowShelf] = kind == .home
            ? [.hearTheRest, .recent, .dailyMix, .recentPlaylists] : [.newReleases, .essentials, .christmas]
        return first + shelves.filter { !first.contains($0) } + (kind == .home ? [.newReleases] : [])
    }

    init(kind: Kind, session: DulcetLibrarySession) {
        self.kind = kind
        self.session = session
        layout = DulcetShelfPageLayout(Self.slots(kind), placeless: Set(Self.slots(kind).filter(\.isPlaceless)))
        for shelf in Self.reads(kind) {
            let model = DulcetLibraryWindowModel(query: .listenNow(shelf))
            model.onPublication = { [weak self] in self?.update() }
            windows[shelf] = model
        }
    }

    /// The server's own music stands in for a new listener's shelves.
    var showsServerMusic = false

    /// Whether there is something on the page that the account's status may not push down.
    var statusFloats: Bool {
#if os(iOS)
        // A page with nothing to show says it in its middle.
        true
#else
        !layout.isComplete || !layout.shown.isEmpty || showsServerMusic
#endif
    }

    // MARK: The stored page

    /// The page starts from what `pages` finds: in its first frame when that is there by then, and
    /// otherwise as soon as it is.
    func start(from pages: DulcetStoredPages) {
        stored = pages
        pages.whenFinished { [weak self] in
            Task { @MainActor in
                self?.takeStored()
                self?.showsLate?()
            }
        }
        // A reader that cannot open its store says nothing. The page then fills as a new one does.
        Task { [weak self] in
            try? await Task.sleep(for: DulcetShelfPageMetrics.storedReadLimit)
            self?.storedReadEnded()
        }
    }

    private func takeStored() {
        guard !storedPageWasRead, let stored, stored.isFinished else { return }
        for (shelf, model) in windows { stored.window(for: .listenNow(shelf)).map(model.startFrom) }
        readWindows()
        // Home reads New Releases too, for a card. Having that one alone, New was never shown: the shelf
        // fills its place, and the others keep theirs.
        let own = drawn.keys.contains { $0 != .newReleases }
        guard own else { return storedReadEnded() }
        coverless = stored.coverless
        if savedSongs.isEmpty { savedSongs = stored.savedSongs }
        if let inLibrary = stored.inLibrary { session?.libraryAsLeft = (session?.libraryAsLeft ?? []).union(inLibrary) }
        // Unread shelves were not on the page as it was last seen, so the cards don't wait for them.
        let known = outcomes.mapValues { $0 == .waiting ? .empty : $0 }
        settlePlans(outcomes: known)
        layout.restore(answers(outcomes: known, trailing: outcomes))
        settleAbove()
        storedReadEnded()
    }

    private func storedReadEnded() {
        guard !storedPageWasRead else { return }
        storedPageWasRead = true
        update()
        if layout.shown.isEmpty { isReady = true }
        session?.logPage("\(kind) stored shelves=\(drawn.count) ms=\(milliseconds)")
    }

    private var milliseconds: Int { Int((ContinuousClock.now - opened) / .milliseconds(1)) }

    static func storedQueries(_ kind: Kind) -> [DulcetLibraryQuery] { reads(kind).map { .listenNow($0) } }

    /// Shows the page without a stored one: the reader is already online.
    func startEmpty() {
        storedPageWasRead = true
        isReady = true
    }

    // MARK: Visits

    /// The page came on screen: its windows open, top first, and everything held back takes its place.
    func appear() {
        visits += 1
        guard visits == 1, let session else { return }
#if os(macOS)
        bringPicturesBack()
#endif
        beginVisit()
        for shelf in Self.reads(kind) { windows[shelf]?.open(in: session) }
        openDiscover()
    }

    var isVisitingDiscover: Bool { visits > 0 && layout.slots.contains(where: \.isPlaceless) }

    func disappear() {
        visits = max(0, visits - 1)
        guard visits == 0 else { return }
        for window in windows.values { window.close() }
        discover?.close()
        if session?.homePage?.isVisitingDiscover != true, session?.newPage?.isVisitingDiscover != true {
            session?.discover?.closeHome()
        }
    }

    /// A page scrolled down keeps what is above the screen as it is; one at its top takes everything.
    func beginVisit() {
        visiting = false
        wasTouched = false
        if !filledPlaces.isEmpty { filledPlaces = [] }
        if !foundCovers.isEmpty {
            coverless.subtract(foundCovers)
            foundCovers = []
        }
        update()
        visiting = !isCovered && !isInBackground
    }

#if os(macOS)
    /// Everything held back while the page was looked at takes its place now that another page stands before it.
    func settleUnseen() {
        guard visits == 0 else { return }
        beginVisit()
        visiting = false
    }
#endif

    /// The listener is leaving the app. From the app switcher it can end without another word.
    func leaving() {
        _ = keep()
    }

    func showPlayed(_ played: DulcetPlayedAlbums) { windows[.recent]?.showPlayed(played) }

    /// The listener asked for everything anew. The page takes it all at once, when it is there.
    func refresh() async {
        guard let session else { return }
        session.reconnect()
        let deadline = ContinuousClock.now + DulcetShelfPageMetrics.refreshLimit
        repeat {
            try? await Task.sleep(for: DulcetShelfPageMetrics.refreshCheck)
        } while !Task.isCancelled && ContinuousClock.now < deadline && windows.values.contains { model in
            switch model.window?.freshness {
            case .loading, .cached(.revalidating, _): true
            default: false
            }
        }
        // After the reconnection, whose own quiet look at the charts would call this one off.
        if discover?.isOpen == true { session.discover?.refreshHome() }
        beginVisit()
    }

    // MARK: Answers

    func update() {
        readWindows()
        guard storedPageWasRead else { return }
        settlePlans(outcomes: outcomes)
        var next = layout
        next.take(answers(outcomes: outcomes, trailing: outcomes), inOrder: fillsInOrder,
                  mayClose: { belowScreen[$0] == true || !wasTouched },
                  mayMove: { belowScreen[$0] == true || (!visiting && isAtTop) })
        if next != layout { show(next) }
        settleAbove()
        openDiscover()
        keepSoon()
    }

    private func show(_ next: DulcetShelfPageLayout<Slot>) {
        let left = layout.held.subtracting(next.held)
        let filled = left.intersection(next.shown)
        // Two songs in the place of four leave a hole. It closes as an empty place does.
        let short = filled.filter { isShortOfSongs($0) && (belowScreen[$0] == true || !wasTouched) }
        // At the top-first sizes nothing real stands under a place that fills.
        if isReady, visiting, !fillsInOrder, !filled.isEmpty { filledPlaces.formUnion(filled.subtracting(short)) }
        // A place that closes in sight does it gently.
        let closesInSight = isReady && visiting && left.subtracting(filled).union(short).contains { belowScreen[$0] != true }
        withAnimation(closesInSight && !reducesMotion ? .easeInOut(duration: DulcetShelfPageMetrics.closing) : nil) { layout = next }
    }

    /// Fewer songs than the column its place was held for.
    private func isShortOfSongs(_ slot: Slot) -> Bool {
        guard case let .shelf(shelf) = slot, shelf.isUsuallySongs, let items = drawn[shelf]?.items else { return false }
        return items.count < DulcetStorefrontMetrics.songsPerColumn
    }

    private var items: [DulcetListenNowShelf: [DulcetReaderItem]] {
        windows.compactMapValues { model in model.window.flatMap { $0.hasContent ? $0.items : nil } }
    }

    private func readWindows() {
        var outcomes: [DulcetListenNowShelf: DulcetShelfOutcome] = [:]
        for (shelf, model) in windows {
            outcomes[shelf] = outcome(shelf, model.window)
            guard let window = model.window, window.hasContent, window != drawn[shelf] else { continue }
            // Random music is new at every reading. It changes only where nobody is looking.
            if shelf == .random, visiting, layout.shown.contains(.shelf(shelf)), belowScreen[.shelf(shelf)] != true { continue }
            if shelf == .recent, isReady, visiting, layout.shown.contains(.shelf(shelf)), belowScreen[.shelf(shelf)] != true,
               let shown = drawn[shelf], shown.items.map(\.id) != window.items.map(\.id) {
                // In sight the order changes only while the page is untouched, and gently.
                if wasTouched { continue }
                withAnimation(reducesMotion ? nil : .easeInOut(duration: DulcetShelfPageMetrics.closing)) { drawn[shelf] = window }
                continue
            }
            drawn[shelf] = window
        }
        if outcomes != self.outcomes { self.outcomes = outcomes }
        let failed = windows.values.contains { $0.window?.freshness.isConnectionFailure == true }
        if failed != serverReadFailed { serverReadFailed = failed }
        for case let .outside(shelf) in layout.slots {
            if let page = outsideState(shelf)?.page, shelf.hasContent(page), page != outside[shelf] { outside[shelf] = page }
        }
#if !os(tvOS)
        let rows = DulcetRequestsShelf.shown(session?.discoverPublication?.home?.recentWishes ?? [])
        if !rows.isEmpty, rows != requests { requests = rows }
#endif
    }

    private func outcome(_ shelf: DulcetListenNowShelf, _ window: DulcetLibraryWindow?) -> DulcetShelfOutcome {
        guard let window else { return .waiting }
        if window.hasContent {
            let seed = shelf.seedArtist(in: window.items) == nil ? 0 : 1
            return window.items.count > seed ? .shown : .empty
        }
        switch window.freshness {
        case .loading: return .waiting
        // Nothing stored says nothing while the server is still being reached.
        case .unavailable(.notCachedOffline) where session?.isSettledOffline == false: return .waiting
        case let .unavailable(reason): return .unavailable(reason)
        case .live, .cached: return .empty
        }
    }

    private func answers(outcomes: [DulcetListenNowShelf: DulcetShelfOutcome],
                         trailing: [DulcetListenNowShelf: DulcetShelfOutcome]) -> [Slot: DulcetShelfPageLayout<Slot>.Answer] {
        var answers: [Slot: DulcetShelfPageLayout<Slot>.Answer] = [:]
        for slot in layout.slots {
            switch slot {
            case .cards:
                answers[slot] = cardsAnswer(outcomes)
            case let .outside(shelf):
                answers[slot] = outsideAnswer(shelf)
            case .requests:
                answers[slot] = requestsAnswer
            case let .shelf(shelf):
                answers[slot] = switch trailing[shelf] ?? .waiting {
                case .waiting: .waiting
                case .shown: stands(shelf) ? .content : .nothing
                case .empty, .unavailable: .nothing
                }
            }
        }
        return answers
    }

    /// Whether a shelf that has something also has a place on the page of its own.
    private func stands(_ shelf: DulcetListenNowShelf) -> Bool {
        let offline = session?.isSettledOffline == true
        if offline && [.random, .rediscover].contains(shelf) { return false }
        let items = windows[shelf]?.window?.items ?? []
        // A mix of one song is none, on a card or here, and it left most of its place blank.
        if [.dailyMix, .artistStation, .genreStation].contains(shelf), items.count < DulcetListenNowPicks.minimumMixTracks { return false }
        // Hear the Rest with nothing on it that the page has not already shown higher up.
        if shelf == .hearTheRest {
            let above = shownAbove(shelf)
            return items.contains { !above.contains($0.id) }
        }
        return !(shelf == .frequent && items.map(\.id) == windows[.recent]?.window?.items.map(\.id))
    }

    private func shownAbove(_ shelf: DulcetListenNowShelf) -> Set<DulcetProviderItemID> {
        kind == .home ? DulcetListenNowPicks.shownAbove(shelf, picks: picks, shelves: items)
            : DulcetStorefrontCard.shownAbove(shelf, cards: cards.isEmpty ? plannedCards : cards, shelves: items)
    }

    /// The order inside a shelf follows what is above it, which goes on changing after the shelf is
    /// up. A shelf on screen keeps the order it came with.
    private func settleAbove() {
        for shelf in windows.keys {
            let isUp = layout.shown.contains(.shelf(shelf)) && above[shelf] != nil
            guard !isUp || !visiting || belowScreen[.shelf(shelf)] == true else { continue }
            let next = shownAbove(shelf)
            if above[shelf] != next { above[shelf] = next }
        }
    }

    // MARK: Cards

    private func answered(_ outcomes: [DulcetListenNowShelf: DulcetShelfOutcome]) -> Set<DulcetListenNowShelf> {
        Set(outcomes.filter { $0.value != .waiting }.keys)
    }

    private func settlePlans(outcomes: [DulcetListenNowShelf: DulcetShelfOutcome]) {
        let answered = answered(outcomes)
        var items = items
        switch kind {
        case .home:
            // Offline, a new release by an artist they play is nothing they can play.
            if session?.isSettledOffline == true { items[.newReleases] = nil }
            guard DulcetListenNowPicks.leadIsDecided(answered) else { return }
            let next = DulcetListenNowPicks.keepingStations(
                picks, in: DulcetListenNowPicks.plan(items, savedSongs: savedSongs, answered: answered))
            let isWhole = answered.count == windows.count
            let chosen = visiting && !picks.isEmpty || !isWhole && !picks.isEmpty
                ? DulcetHeldCards.updated(picks, with: next) : next
            if chosen != picks { picks = Array(chosen.prefix(DulcetListenNowPicks.maximum)) }
        case .new:
            let next = DulcetStorefrontCard.plan(items, outcomes: outcomes)
            guard !next.isEmpty else { return }
            if next != plannedCards { plannedCards = next }
            settleCards()
        }
    }

    /// Puts the cards up as soon as there are any; no photo holds them back. Cards that are up stay for
    /// the visit, and the next one takes a newer choice once its photos are known.
    private func settleCards() {
        guard !plannedCards.isEmpty else { return }
        if visiting, isReady, !cards.isEmpty {
            let held = DulcetHeldCards.updated(cards, with: plannedCards)
            if held != cards { cards = held }
            return
        }
        let leading = plannedCards.filter { $0.shelf == plannedCards[0].shelf }
        guard cards.isEmpty || !isReady || leading.allSatisfy({ photos[$0.id] != nil }) else { return }
        let next = DulcetStorefrontCard.leadingWithPhotos(plannedCards, photos: photos.mapValues { $0.artwork != nil })
        if next != cards { cards = next }
    }

    func learned(_ photo: DulcetArtistPhoto, for card: DulcetProviderItemID) {
        // A question that failed says nothing against a photo already found.
        guard photos[card] != photo, !(photo == .failed && photos[card]?.artwork != nil) else { return }
        photos[card] = photo
        settleCards()
    }

    /// The cards whose artists' photos are asked for: those up, and those waiting for the next visit.
    var cardsToAsk: [DulcetStorefrontCard] {
        let up = Set(cards.map(\.id))
        return cards + plannedCards.filter { !up.contains($0.id) }
    }

    private func cardsAnswer(_ outcomes: [DulcetListenNowShelf: DulcetShelfOutcome]) -> DulcetShelfPageLayout<Slot>.Answer {
        let answered = answered(outcomes)
        let isWhole = answered.count == windows.count
        switch kind {
        case .home:
            guard DulcetListenNowPicks.leadIsDecided(answered) else { return .waiting }
            return !picks.isEmpty ? .content : isWhole ? .nothing : .waiting
        case .new:
            return !plannedCards.isEmpty ? .content : isWhole ? .nothing : .waiting
        }
    }

    // MARK: Not on this server

    private func outsideState(_ shelf: DulcetDiscoverShelf) -> DulcetDiscoverShelfState? {
        session?.discoverPublication?.home?.shelves.first { $0.id == shelf.rawValue }
    }

    private var requestsAnswer: DulcetShelfPageLayout<Slot>.Answer {
#if os(tvOS)
        return .nothing
#else
        guard let home = session?.discoverPublication?.home else { return outsideAnswer(.newReleases) == .nothing ? .nothing : .waiting }
        if !DulcetRequestsShelf.shown(home.recentWishes).isEmpty { return .content }
        return home.wishesSettled || !home.wishesLoading ? .nothing : .waiting
#endif
    }

    private func outsideAnswer(_ shelf: DulcetDiscoverShelf) -> DulcetShelfPageLayout<Slot>.Answer {
        let open: DulcetShelfPageLayout<Slot>.Answer = session?.isSettledOffline == true ? .nothing : .waiting
        guard session?.discover != nil else { return .nothing }
        guard let publication = session?.discoverPublication else { return open }
        guard publication.access.discoverAvailable else {
            return publication.access.detection == "known" || publication.access.error != nil ? .nothing : open
        }
        guard let state = outsideState(shelf) else { return open }
        if let page = state.page, shelf.hasContent(page) { return .content }
        return state.loading && state.page == nil ? open : .nothing
    }

    private func openDiscover() {
        guard layout.slots.contains(where: \.isPlaceless), visits > 0, let session, session.discoverPublication?.access.discoverAvailable == true,
              let reader = session.discover else { return }
        let model = discover ?? DulcetDiscoverModel(reader: reader, initialPublication: session.discoverPublication)
        if discover == nil { discover = model }
        guard !model.isOpen else { return }
        model.open()
        reader.openHome()
    }

    // MARK: Pictures

    /// The pictures of the page's first screen on a page `width` wide.
    private func firstPictures(width: CGFloat, accessibilityText: Bool) -> [(artwork: DulcetArtwork, size: CGFloat)] {
        let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
        let tile = DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: accessibilityText)
        let across = Int(width / tile) + 1
        var pictures: [(DulcetArtwork, CGFloat)] = []
        for slot in layout.shown.prefix(DulcetShelfPageMetrics.firstScreenShelves) {
            switch slot {
            case .cards where kind == .home:
                let card = DulcetListenNowHeroMetrics.cardWidth(pageWidth: width, inset: inset, accessibilityText: accessibilityText)
                for pick in picks.prefix(Int(width / card) + 1) {
                    let covers = pick.covers(withoutPicture: coverless)
                    pictures += covers.map { ($0, covers.count == 4 ? card / 2 : card) }
                }
            case .cards:
                let card = DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset)
                for planned in plannedCards.prefix(Int(width / card) + 2) {
                    pictures.append((planned.item.artwork, DulcetStorefrontMetrics.cornerCoverSize))
                    if photos[planned.id]?.artwork == nil { pictures.append((planned.item.artwork, card)) }
                }
            case let .shelf(shelf):
                let items = drawn[shelf]?.items ?? []
                if items.allSatisfy({ $0.kind == .track }) {
                    let columns = Int(width / DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset)) + 1
                    pictures += items.prefix(columns * DulcetStorefrontMetrics.songsPerColumn).map { ($0.artwork, DulcetMetrics.rowArtworkSize) }
                } else {
                    let shown = DulcetListenNowPicks.arranged(Array(items.dropFirst(shelf.seedArtist(in: items) == nil ? 0 : 1)),
                                                              shownAbove: above[shelf] ?? [])
                    pictures += shown.prefix(across).map { ($0.artwork, tile) }
                }
            case .requests, .outside: break
            }
        }
        return pictures
    }

    func passOver(_ cover: DulcetArtworkReference) {
        guard !coverless.contains(cover) else { return }
        coverless.insert(cover)
        keepSoon()
    }

    /// The server can be asked again. The collages stay as they are until its answers are in.
    func askAgainForCovers(_ store: DulcetPresentationStore) {
        for cover in coverless {
            store.loadArtwork(cover, sizeBucket: .pixels512) { [weak self, weak store] outcome in
                guard outcome.imageData != nil, let self, let store, !store.isMadeCover(cover) else { return }
                foundCovers.insert(cover)
            }
        }
    }

    private typealias Picture = (reference: DulcetArtworkReference, bucket: DulcetArtworkSizeBucket)

    /// The artist's picture as the device knows it. One known only by name says nothing about a
    /// photo; one whose page was read does.
    private func storedPhoto(_ card: DulcetStorefrontCard) -> (known: Bool, artwork: DulcetArtwork?) {
        guard let artist = card.item.artistID else { return (true, nil) }
        guard let window = stored?.window(for: .artist(rawID: artist.rawID)), let artwork = window.header?.artwork else { return (false, nil) }
        return artwork.remoteReference == nil ? (window.itemsState == .present, nil) : (true, artwork)
    }

    private func pictures(width: CGFloat, scale: CGFloat, accessibilityText: Bool) -> [Picture] {
        let cardSize = cardWidth(width)
        let photos = plannedCards.compactMap { photos[$0.id]?.artwork ?? storedPhoto($0).artwork }.map { ($0, cardSize) }
        var seen = Set<DulcetArtworkReference>()
        return (photos + firstPictures(width: width, accessibilityText: accessibilityText)).compactMap { artwork, size in
            guard let reference = artwork.remoteReference, seen.insert(reference).inserted || size == cardSize else { return nil }
            return (reference, .containing(pixelSize: size * scale))
        }
    }

    private func cardWidth(_ width: CGFloat) -> CGFloat {
        DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: DulcetLibraryMetrics.horizontalInset(forWidth: width))
    }

    /// The page as it was, with its first screen's pictures. Before the device has it the page shows
    /// the places it holds, and no frame waits for it.
    func showStored(store: DulcetPresentationStore, width: CGFloat, scale: CGFloat, accessibilityText: Bool) {
        guard width > 0 else { return }
        drawing = Drawing(store: store, width: width, scale: scale, accessibilityText: accessibilityText)
        guard !isReady else {
#if os(macOS)
            if visits == 0 { bringPicturesBack() }
#endif
            return
        }
        fillsInOrder = accessibilityText
#if !os(tvOS)
        if kind == .home { session?.playerCover?.bring(to: store) }
#endif
        takeStored()
        guard storedPageWasRead, !isReady else {
            showsLate = { [weak self, weak store] in
                guard let store else { return }
                self?.showStored(store: store, width: width, scale: scale, accessibilityText: accessibilityText)
            }
            return
        }
        showsLate = nil
        store.bringArtwork(stored?.pictures ?? [])
        store.bringStoredArtwork(pictures(width: width, scale: scale, accessibilityText: accessibilityText),
                                 // The file's own pictures are in memory by now. One it lacks comes in its
                                 // place: the first frame of the app is not held back for it.
                                 within: stored?.pictures.isEmpty == false ? .zero : DulcetShelfPageMetrics.firstPicturesLimit)
        show(store: store, width: width, scale: scale)
    }

#if os(macOS)
    /// The pictures of the first screen for a page that comes back, before its first frame. By then memory has
    /// often given them up: a Mac keeps few, and none once another app came forward. Not on iPhone and iPad, where
    /// the way back starts under a finger and must not wait for a disk.
    private func bringPicturesBack() {
        guard isReady, let drawing, let store = drawing.store else { return }
        store.bringStoredArtwork(pictures(width: drawing.width, scale: drawing.scale, accessibilityText: drawing.accessibilityText),
                                 within: DulcetShelfPageMetrics.firstPicturesLimit)
    }
#endif

    /// The same for a page that is not on screen, without holding anything up.
    func prepare(store: DulcetPresentationStore, width: CGFloat, scale: CGFloat, accessibilityText: Bool) async {
        guard storedPageWasRead, !isReady, width > 0 else { return }
        drawing = Drawing(store: store, width: width, scale: scale, accessibilityText: accessibilityText)
        store.bringArtwork(stored?.pictures ?? [])
        let wait = DulcetPictureWait()
        for picture in pictures(width: width, scale: scale, accessibilityText: accessibilityText) {
            wait.load(picture.reference, picture.bucket, from: store)
        }
        await wait.finish(within: DulcetShelfPageMetrics.pictureLimit)
        if Task.isCancelled {
            wait.cancel()
            return
        }
        if !isReady { show(store: store, width: width, scale: scale) }
    }

    private func show(store: DulcetPresentationStore, width: CGFloat, scale: CGFloat) {
        let bucket = DulcetArtworkSizeBucket.containing(pixelSize: cardWidth(width) * scale)
        for card in plannedCards where photos[card.id] == nil {
            let photo = storedPhoto(card)
            guard photo.known else { continue }
            guard let artwork = photo.artwork, let reference = artwork.remoteReference else {
                photos[card.id] = DulcetArtistPhoto.none
                continue
            }
            guard let image = store.cachedArtwork(reference, sizeBucket: bucket) else { continue }
            photos[card.id] = DulcetStockArtistImage.isStock(image) ? DulcetArtistPhoto.none : .photo(artwork)
        }
        settleCards()
        update()
        isReady = true
        session?.logPage("\(kind) ready ms=\(milliseconds)")
        stored?.pictures = []
        keepSoon()
    }

    // MARK: For the next start

    nonisolated var fileName: String { kind == .home ? "home" : "new" }

    /// Writes the page shortly after it changed, however often it goes on changing: a listener may
    /// close the app after a few seconds. Its last pictures may still be on their way then, so it looks
    /// again a few times.
    private func keepSoon() {
        guard isReady, drawing != nil, session?.pageFiles != nil else { return }
        triesLeft = DulcetShelfPageMetrics.keepingTries
        guard keeping == nil else { return }
        keeping = Task { [weak self] in
            while let left = self?.triesLeft, left > 0 {
                try? await Task.sleep(for: DulcetShelfPageMetrics.keepingDelay)
                guard let self else { return }
                triesLeft -= 1
                if keep() { triesLeft = 0 }
            }
            self?.keeping = nil
        }
    }

    /// Returns false while a picture of the first screen is missing.
    private func keep() -> Bool {
        guard isReady, !layout.shown.isEmpty, let drawing, let store = drawing.store, let session, session.shows(self),
              let account = session.account, let files = session.pageFiles else { return true }
        var shelves: [String: [DulcetReaderItem]] = [:]
        for (shelf, model) in windows where outcomes[shelf] != .empty {
            let latest = model.window.flatMap { $0.hasContent ? $0.items : nil }
            // Random music stays what was seen; anything else starts from the newest answer.
            shelves[shelf.rawValue] = shelf == .random ? drawn[shelf]?.items ?? latest : latest ?? drawn[shelf]?.items
        }
        for case let .mix(shelf, tracks) in picks.map(\.content) { shelves[shelf.rawValue] = tracks }
        let artists = cardsToAsk.compactMap { card -> DulcetReaderItem? in
            guard let artist = card.item.artistID, let photo = photos[card.id], photo != .failed else { return nil }
            return DulcetReaderItem(artist: artist, name: card.item.artistName, artworkKey: photo.artwork?.remoteReference?.artworkKey)
        }
        var isWhole = true
        var pictures: [DulcetPageFiles.Picture] = []
        var known: [DulcetArtworkReference: DulcetPageFiles.Picture] = [:]
        for picture in self.pictures(width: drawing.width, scale: drawing.scale, accessibilityText: drawing.accessibilityText) {
            // Memory gives pictures back, all but a few of them as the app leaves the screen. One that
            // was written down before stays.
            guard let found = store.artworkData(picture.reference, sizeBucket: picture.bucket)
                .map({ DulcetPageFiles.Picture($0, for: picture.reference) }) ?? keptPictures[picture.reference]
            else { isWhole = false; continue }
            if found.pixels != picture.bucket.rawValue { isWhole = false }
            pictures.append(found)
            known[picture.reference] = found
        }
        keptPictures = known
        let inLibrary: [String]? = switch session.myLibrary.availability {
        case .available:
            Set(shelves.values.joined().filter { item in
                item.favouriteTarget.map { session.myLibraryMembership($0, albumRawID: item.albumID?.rawID) == .added } == true
            }.map(\.id.rawID)).sorted()
        case .unknown: kept?.inLibrary ?? stored?.inLibrary?.sorted()
        case .unavailable: nil
        }
        let page = DulcetPageFiles.Page(owner: DulcetPageFiles.owner(account), shelves: shelves, artists: artists, pictures: pictures,
                                         coverless: coverless.map { .init(artworkKey: $0.artworkKey, albumID: $0.albumID, artistID: $0.artistID) }
                                             .sorted { ($0.albumID ?? "", $0.artworkKey ?? "") < ($1.albumID ?? "", $1.artworkKey ?? "") },
                                         savedSongs: savedSongs.filter { count in shelves[DulcetListenNowShelf.hearTheRest.rawValue]?.contains { $0.id.rawID == count.key } == true },
                                         inLibrary: inLibrary)
        if page != kept {
            kept = page
            files.write(page, as: fileName)
        }
        return isWhole
    }
}

/// Counts the pictures a page is still waiting for.
@MainActor
private final class DulcetPictureWait {
    private var left = 0
    private var operations: [any DulcetArtworkFetchOperation] = []

    func load(_ reference: DulcetArtworkReference, _ bucket: DulcetArtworkSizeBucket, from store: DulcetPresentationStore) {
        guard store.cachedArtwork(reference, sizeBucket: bucket, allowingOtherSizes: false) == nil else { return }
        left += 1
        if let op = store.loadArtwork(reference, sizeBucket: bucket, completion: { [self] _ in left -= 1 }) {
            operations.append(op)
        }
    }

    func finish(within limit: Duration) async {
        let deadline = ContinuousClock.now + limit
        while left > 0, ContinuousClock.now < deadline, !Task.isCancelled {
            try? await Task.sleep(for: .milliseconds(8))
        }
    }

    func cancel() {
        operations.forEach { $0.cancel() }
        operations.removeAll()
    }
}

enum DulcetShelfPageMetrics {
    /// How long a page waits for the device to say what it has.
    static let storedReadLimit: Duration = .seconds(3)
    /// How long the frame that brings the stored page may wait for its pictures, which are on the
    /// device. This is for one that is busy: sixteen took 25 ms on an iPhone 11 Pro Max.
    static let firstPicturesLimit: Duration = .milliseconds(100)
    /// How long a page that is not on screen yet waits for its first pictures.
    static let pictureLimit: Duration = .milliseconds(350)
    /// How long after a change a page is written down, and how often it looks for its last pictures.
    static let keepingDelay: Duration = .seconds(1)
    static let keepingTries = 6
    static let refreshCheck: Duration = .milliseconds(400)
    static let refreshLimit: Duration = .seconds(8)
#if os(macOS)
    /// What a window of ordinary height shows of a page, and the time from one part after it to the next.
    static let partsBuiltAtOnce = 3
    static let betweenParts: Duration = .milliseconds(40)
#endif
    /// More shelves than any first screen shows.
    static let firstScreenShelves = 5
    /// How long a place on the screen takes to close, or an album to come to the front of its shelf.
    static let closing: TimeInterval = 0.3
    /// A heading's share of the page's width while its words are not known.
    static let headingWidth: CGFloat = 0.42
    /// Scrolled less than this, a page still counts as at its top.
    static let topReach: CGFloat = 8
}

// MARK: - On screen

extension View {
    /// What a page of shelves does as it comes, goes and hears from its server.
    func dulcetShelfPage(_ page: DulcetShelfPageModel?, savedSongs: [String: Int]? = nil) -> some View {
        modifier(DulcetShelfPageLifecycle(page: page, savedSongs: savedSongs))
    }

    /// Tells the page whether this part of it starts below the screen. `slot` is nil for what
    /// follows the last shelf. Nothing is drawn or laid out again for the answer.
    func dulcetShelfPagePlace(_ slot: DulcetShelfPageModel.Slot?, in page: DulcetShelfPageModel) -> some View {
        onGeometryChange(for: Bool.self) { proxy in
            proxy.bounds(of: .scrollView(axis: .vertical)).map { $0.height > 0 && $0.maxY <= 0 } ?? false
        } action: { page.belowScreen[slot] = $0 }
            .onDisappear { page.belowScreen[slot] = nil }
    }
}

private struct DulcetShelfPageLifecycle: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var textSize
    let page: DulcetShelfPageModel?
    let savedSongs: [String: Int]?
    @State private var opened: DulcetShelfPageModel?
#if os(tvOS)
    @Environment(DulcetArrivalFocus.self) private var arrivalFocus: DulcetArrivalFocus?
    /// Someone moved the remote onto the page.
    private var isUnderTheRemote: Bool { arrivalFocus.map { !$0.barHoldsFocus && !$0.focusIsStillTheApps } ?? false }
#endif
#if os(macOS)
    @Environment(\.dulcetKeptPage) private var kept
    /// Asked for in closures only: drawn from, it would hand every view of the page a new environment.
    private var isShown: Bool { kept?.isShown ?? true }
#else
    private let isShown = true
#endif

    func body(content: Content) -> some View {
        content
            .onAppear { if isShown { open(page) } }
            .onDisappear { open(nil) }
#if os(macOS)
            .background {
                if let kept {
                    DulcetKeptPageVisits(kept: kept) { shown in
                        guard shown != (opened != nil) else { return }
                        open(shown ? page : nil)
                        if !shown { page?.settleUnseen() }
                    }
                }
            }
#endif
            // Another account's reader has pages of its own.
            .onChange(of: page.map(ObjectIdentifier.init)) { _, _ in if isShown, opened != nil || page != nil { open(page) } }
            .onChange(of: reduceMotion, initial: true) { _, reduces in page?.reducesMotion = reduces }
            .onChange(of: textSize.isAccessibilitySize, initial: true) { _, isLarge in page?.fillsInOrder = isLarge }
            .environment(\.dulcetScrollTouched) { page?.wasTouched = true }
            .onChange(of: savedSongs, initial: true) { _, songs in if let songs { page?.savedSongs = songs } }
            .onChange(of: store.librarySession?.isSettledOffline) { _, _ in page?.update() }
#if os(tvOS)
            .onChange(of: isUnderTheRemote) { _, isUnder in if isUnder { page?.wasTouched = true } }
#endif
            .onChange(of: scenePhase) { _, phase in
                switch phase {
                case .background: page?.isInBackground = true
                case .active: page?.isInBackground = false
                default: page?.leaving()
                }
            }
    }

    private func open(_ next: DulcetShelfPageModel?) {
        guard opened !== next else { return }
        opened?.disappear()
        opened = next
        next?.appear()
#if os(tvOS)
        if isUnderTheRemote { next?.wasTouched = true }
#endif
    }
}

#if os(macOS)
/// Says when a kept page comes and goes. It stands as it was left: what it reads anew must not hold up its first frame.
private struct DulcetKeptPageVisits: View {
    let kept: DulcetMacKeptPage
    let change: (Bool) -> Void

    var body: some View {
        Color.clear.accessibilityHidden(true)
            .task(id: kept.isShown) {
                try? await Task.sleep(for: DulcetShelfPageMetrics.betweenParts)
                if !Task.isCancelled { change(kept.isShown) }
            }
    }
}
#endif

/// Room at the end of the page for the account's status, which floats there when there is one. Always
/// kept: nothing moves when the status comes or goes, and the last row can be read above it.
struct DulcetShelfPageFoot: View {
    @ScaledMetric(relativeTo: .subheadline) private var height = DulcetSpacing.xxl
    var body: some View { Color.clear.frame(height: height).accessibilityHidden(true) }
}

/// Where the page's top is, so that a visit knows whether the page is at rest.
struct DulcetShelfPageTop: View {
    let page: DulcetShelfPageModel
    var body: some View {
        Color.clear.frame(height: 0)
            .accessibilityHidden(true)
            .onGeometryChange(for: Bool.self) { proxy in
                (proxy.bounds(of: .scrollView(axis: .vertical))?.minY ?? 0) <= DulcetShelfPageMetrics.topReach
            } action: { page.isAtTop = $0 }
    }
}

/// Makes the other page ready once this one is up. It has no size and draws nothing.
struct DulcetShelfPagePictures: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.displayScale) private var scale
    @Environment(\.dynamicTypeSize) private var textSize
    let page: DulcetShelfPageModel
    /// The page the listener may open next, made ready once this one is up.
    let next: DulcetShelfPageModel?
    let width: CGFloat

    var body: some View {
        let accessibilityText = textSize.isAccessibilitySize
        let mayPrepare = page.isReady && next?.storedPageWasRead == true
            && store.librarySession?.isMeteredNetwork != true
        Color.clear.frame(height: 0)
            .accessibilityHidden(true)
            .task(id: mayPrepare) {
                guard mayPrepare, let next else { return }
                await next.prepare(store: store, width: width, scale: scale, accessibilityText: accessibilityText)
            }
    }
}

/// The quiet shape that holds the place of a part still to come.
private struct DulcetShelfPagePlaceholder: View {
    let page: DulcetShelfPageModel
    let slot: DulcetShelfPageModel.Slot
    let width: CGFloat

    var body: some View {
        Group {
            switch slot {
            case .cards: DulcetCardsPlaceholder(kind: page.kind, width: width)
            case let .shelf(shelf):
                // An album with songs of it in the Library says how many, on a line of its own.
                DulcetShelfPlaceholder(isSongs: shelf.isUsuallySongs, width: width,
                                       captions: shelf == .hearTheRest && !page.savedSongs.isEmpty ? 2 : 1)
            case .requests, .outside: EmptyView()
            }
        }
        .accessibilityHidden(true)
    }
}

/// One part of the page: what it has, its quiet place, or nothing.
struct DulcetShelfPagePart<Content: View>: View {
    let page: DulcetShelfPageModel
    let slot: DulcetShelfPageModel.Slot
    let width: CGFloat
    @ViewBuilder let content: () -> Content
#if os(macOS)
    /// The whole page in one turn held the first opening of New back for seconds (OBSERVED on macOS 27.3
    /// on a busy MacBook). What stands below the window's edge is drawn in the turns after, in its place.
    @State private var isBuilt = false
    private var turn: Int { max(0, (page.layout.shown.firstIndex(of: slot) ?? 0) - DulcetShelfPageMetrics.partsBuiltAtOnce + 1) }
#endif

    var body: some View {
        let isUp = page.layout.shown.contains(slot)
        if isUp || page.layout.held.contains(slot) {
            ZStack(alignment: .topLeading) {
                if !isUp {
                    DulcetShelfPagePlaceholder(page: page, slot: slot, width: width)
                } else if page.filledPlaces.contains(slot) {
                    // Shorter than its place, a shelf would pull up what already stands under it.
                    DulcetShelfPagePlaceholder(page: page, slot: slot, width: width).hidden()
                }
#if os(macOS)
                if isUp, isBuilt || turn == 0 {
                    content()
                } else if isUp {
                    DulcetShelfPagePlaceholder(page: page, slot: slot, width: width).hidden()
                    // Not on the placeholder: the albums that are not on the server have none.
                    Color.clear.frame(width: 0, height: 0)
                        .task {
                            try? await Task.sleep(for: DulcetShelfPageMetrics.betweenParts * turn)
                            isBuilt = true
                        }
                }
#else
                if isUp { content() }
#endif
            }
            .dulcetShelfPagePlace(slot, in: page)
        }
    }
}

private struct DulcetQuietShape: View {
    var cornerRadius: CGFloat = DulcetMetrics.artworkCornerRadius(forSize: DulcetMetrics.rowArtworkSize)
    var body: some View {
        RoundedRectangle(cornerRadius: cornerRadius, style: .continuous).fill(Color.dulcetControl)
    }
}

/// A line of text's height, with nothing to read in it.
private struct DulcetQuietLine: View {
    let font: Font
    var width: CGFloat? = nil
    var body: some View {
        Text(verbatim: " ").font(font).frame(width: width, alignment: .leading)
            .overlay { if width != nil { DulcetQuietShape().padding(.vertical, DulcetSpacing.xxs) } }
    }
}

private struct DulcetShelfPlaceholder: View {
    @Environment(\.dynamicTypeSize) private var textSize
    let isSongs: Bool
    let width: CGFloat
    let captions: Int

    var body: some View {
        let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            DulcetQuietLine(font: .title2.bold(), width: width * DulcetShelfPageMetrics.headingWidth)
            if isSongs {
                VStack(spacing: 0) {
                    ForEach(0..<DulcetStorefrontMetrics.songsPerColumn, id: \.self) { index in
                        if index > 0 { Divider() }
                        HStack(spacing: DulcetSpacing.sm) {
                            DulcetQuietShape().frame(width: DulcetMetrics.rowArtworkSize, height: DulcetMetrics.rowArtworkSize)
                            VStack(spacing: 0) {
                                DulcetQuietLine(font: .body)
                                DulcetQuietLine(font: .subheadline)
                            }
                        }
                        .padding(.vertical, DulcetSpacing.xxs)
                        .frame(maxWidth: .infinity, minHeight: DulcetMetrics.rowMinHeight(artwork: true), alignment: .leading)
                    }
                }
                .frame(width: DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset))
            } else {
                let tile = DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: textSize.isAccessibilitySize)
                DulcetQuietRow(width: width, itemWidth: tile) {
                    VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                        DulcetQuietShape(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: tile)).frame(width: tile, height: tile)
                        DulcetQuietLine(font: .subheadline.weight(.medium))
                        ForEach(0..<captions, id: \.self) { _ in DulcetQuietLine(font: .caption) }
                    }
                }
                .padding(.vertical, DulcetSpacing.xs)
            }
        }
        .padding(.bottom, DulcetSpacing.md)
    }
}

/// The same shape as often as the page is wide, running off its trailing edge as a shelf does.
private struct DulcetQuietRow<Item: View>: View {
    let width: CGFloat
    let itemWidth: CGFloat
    @ViewBuilder let item: () -> Item
    var body: some View {
        let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
        HStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
            ForEach(0..<(Int(width / itemWidth) + 1), id: \.self) { _ in item() }
        }
        .frame(width: max(0, width - inset * 2), alignment: .leading)
    }
}

private struct DulcetCardsPlaceholder: View {
    @Environment(\.dynamicTypeSize) private var textSize
    let kind: DulcetShelfPageModel.Kind
    let width: CGFloat

    var body: some View {
        let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
        Group {
            switch kind {
            case .home:
                let card = DulcetListenNowHeroMetrics.cardWidth(pageWidth: width, inset: inset, accessibilityText: textSize.isAccessibilitySize)
                VStack(alignment: .leading, spacing: 0) {
                    DulcetQuietLine(font: .title2.bold(), width: width * DulcetShelfPageMetrics.headingWidth)
                    DulcetQuietRow(width: width, itemWidth: card) {
                        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                            DulcetQuietLine(font: .subheadline.weight(.semibold))
                            DulcetQuietShape(cornerRadius: DulcetListenNowHeroMetrics.cornerRadius)
                                .frame(width: card, height: card * DulcetListenNowHeroMetrics.heightPerWidth)
                        }
                    }
                    .padding(.vertical, DulcetSpacing.xs)
                }
            case .new:
                let card = DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: inset)
                DulcetQuietRow(width: width, itemWidth: card) {
                    VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                        VStack(alignment: .leading, spacing: 0) {
                            DulcetQuietLine(font: .caption2.weight(.semibold))
                            DulcetQuietLine(font: .title3)
                            DulcetQuietLine(font: .title3)
                        }
                        DulcetQuietShape(cornerRadius: DulcetStorefrontMetrics.cornerRadius)
                            .frame(width: card, height: card * DulcetStorefrontMetrics.pictureHeightPerWidth)
                    }
                }
            }
        }
        .padding(.bottom, DulcetSpacing.lg)
    }
}
#endif
