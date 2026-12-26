import Foundation
import Observation

// Playlists made on request by a model the person's server knows (spec §30.6). A request is an outline until
// somebody has it made. What it becomes is an ordinary playlist; the request stays with it for the next update.

/// A request for a playlist, as the server keeps it.
public struct DulcetPlaylistRecipe: Identifiable, Sendable, Hashable {
    public enum State: String, Sendable { case open, waiting, working, failed, made }

    public struct Missing: Sendable, Hashable {
        public let artist: String
        public let title: String

        public init(artist: String, title: String) {
            self.artist = artist
            self.title = title
        }
    }

    public let id: String
    public let state: State
    /// A maker thought of it, rather than the person.
    public let isSuggested: Bool
    public let title: String?
    public let request: String
    /// The maker chosen for it; nil leaves it to whoever is there.
    public let makerID: String?
    /// Its picture: what it starts from, the songs looked at last while it is made, and then what is in it.
    public let covers: [DulcetArtwork]
    /// Songs the maker has looked at so far.
    public let considered: Int
    /// The last attempt came to nothing.
    public let failed: Bool
    /// It did because the maker's plan has no room for now.
    public let isMakerFull: Bool
    public let playlistID: DulcetProviderItemID?
    /// When its playlist was made or updated last, as the server writes it.
    public let madeAt: String?
    /// Songs that came to the server since it was made, by the artists in it.
    public let newSongs: Int
    public let canUndo: Bool
    /// Why each song is there, by its id.
    public internal(set) var notes: [String: String]
    /// Songs the maker would have taken and the server doesn't have.
    public internal(set) var missing: [Missing]

    public init(id: String, state: String, isSuggested: Bool = false, title: String? = nil, request: String = "", makerID: String? = nil,
                covers: [String] = [], serverID: String, considered: Int = 0, failed: Bool = false, isMakerFull: Bool = false, playlistRawID: String? = nil, madeAt: String? = nil,
                newSongs: Int = 0, canUndo: Bool = false, notes: [String: String] = [:], missing: [Missing] = []) {
        self.id = id
        // A state a later server adds is shown as what it was before: a playlist, or an outline.
        self.state = State(rawValue: state) ?? (playlistRawID == nil ? .open : .made)
        self.isSuggested = isSuggested
        self.title = title
        self.request = request
        self.makerID = makerID
        self.covers = covers.map { DulcetArtwork.derived(seed: $0, serverID: serverID, artworkKey: $0) }
        self.considered = considered
        self.failed = failed
        self.isMakerFull = isMakerFull
        playlistID = playlistRawID.map { DulcetProviderItemID(providerInstanceID: serverID, rawID: $0) }
        self.madeAt = madeAt
        self.newSongs = newSongs
        self.canUndo = canUndo
        self.notes = notes
        self.missing = missing
    }

    /// Waiting for a maker, or being made.
    public var isActive: Bool { state == .waiting || state == .working }
    /// Nobody has had it made yet.
    public var isOutline: Bool { playlistID == nil }
}

/// What a request says; nil leaves it as the server has it.
public struct DulcetPlaylistRequest: Sendable, Hashable {
    public var request: String?
    public var makerID: String?

    public init(request: String? = nil, makerID: String? = nil) {
        self.request = request
        self.makerID = makerID
    }
}

/// Who makes playlists on this server, and what the person asked for so far, outlines among them.
public struct DulcetPlaylistMakerPage: Sendable, Hashable {
    public struct Maker: Identifiable, Sendable, Hashable {
        public let id: String
        public let name: String
        /// Away, it makes what waits for it when it is back.
        public let isHere: Bool

        public init(id: String, name: String, isHere: Bool) {
            self.id = id
            self.name = name
            self.isHere = isHere
        }
    }

    public let makers: [Maker]
    public let recipes: [DulcetPlaylistRecipe]

    public init(makers: [Maker], recipes: [DulcetPlaylistRecipe]) {
        self.makers = makers
        self.recipes = recipes
    }
}

/// Something that goes to the model with a request, in the words it gets it in.
public struct DulcetPlaylistIngredient: Sendable, Hashable {
    public let kind: String
    public let name: String?
    public let count: Int?
    public let text: String

    public init(kind: String, name: String?, count: Int?, text: String) {
        self.kind = kind
        self.name = name
        self.count = count
        self.text = text
    }
}

public enum DulcetPlaylistRecipeCall: Sendable, Hashable {
    /// The outline on an artist's page, or the request behind the playlist made of it.
    case artist(String)
    case read(String)
    /// Has it made, a new one without an id; one that is made is updated.
    case make(id: String?, DulcetPlaylistRequest)
    case cancel(String)
    /// Puts back the list as it was before the last update.
    case undo(String)
    case remove(String)
}

/// What a reader offers where the server can have playlists made; the app target adapts the core's client to it.
@MainActor
public protocol DulcetPlaylistMaking: AnyObject {
    /// `cached`: what this device last read, without a request. Nil when there is no answer.
    func readPlaylistMaker(cached: Bool, completion: @escaping @MainActor (DulcetPlaylistMakerPage?) -> Void)
    /// The request afterwards; nil when it isn't there any more, or an artist has too few songs for one.
    func callPlaylistRecipe(_ call: DulcetPlaylistRecipeCall,
                            completion: @escaping @MainActor (Result<DulcetPlaylistRecipe?, DulcetPlaylistMakerFailure>) -> Void)
    func readPlaylistIngredients(id: String, asked: DulcetPlaylistRequest,
                                 completion: @escaping @MainActor ([DulcetPlaylistIngredient]?) -> Void)
}

public struct DulcetPlaylistMakerFailure: Error, Sendable, Hashable {
    public let kind: DulcetReaderErrorKind

    public init(kind: DulcetReaderErrorKind) { self.kind = kind }
}

/// The person's requests on this server, and what becomes of them.
@MainActor
@Observable
public final class DulcetPlaylistMaker {
    @ObservationIgnored private let making: any DulcetPlaylistMaking
    /// Says something over the page.
    @ObservationIgnored private let post: @MainActor (String) -> Void
    @ObservationIgnored private var closed = false

    /// Empty where nobody makes playlists: nothing about them is shown then.
    public private(set) var makers: [DulcetPlaylistMakerPage.Maker] = []
    /// By id: every request the server listed, and the outlines of the artists looked at.
    public private(set) var recipes: [String: DulcetPlaylistRecipe] = [:]
    private var listed: [String] = []
    /// The server has said, since the app connected, who makes playlists.
    @ObservationIgnored private var hasAnswered = false
    /// When the whole list was asked for last, and when each request had an answer of its own: a list asked for before that is older.
    @ObservationIgnored private var listAsked = ContinuousClock.now
    @ObservationIgnored private var answered: [String: ContinuousClock.Instant] = [:]
    /// The request on the sheet.
    public var opened: DulcetPlaylistRecipe?
    /// Asked for and not answered yet.
    public private(set) var sending: Set<String> = []
    /// What went wrong with the last thing asked of a request, in the words for it.
    public private(set) var problems: [String: String] = [:]
    /// The playlist that was finished last while the app looked.
    public private(set) var finished: DulcetPlaylistRecipe?
    /// Words of the person's own are on their way to the server.
    public private(set) var isAsking = false
    /// What went wrong with them.
    public private(set) var askProblem: String?

    public init(making: any DulcetPlaylistMaking, post: @escaping @MainActor (String) -> Void) {
        self.making = making
        self.post = post
        making.readPlaylistMaker(cached: true) { [weak self] page in
            if let self, let page, self.listed.isEmpty { self.take(page, asked: .now) }
        }
    }

    public func close() {
        closed = true
        opened = nil
    }

    public var isOffered: Bool { !makers.isEmpty }
    /// Ideas nobody has had made, the newest first; one being made keeps its place.
    public var ideas: [DulcetPlaylistRecipe] { listed.compactMap { recipes[$0] }.filter(\.isOutline) }

    public func recipe(ofPlaylist id: DulcetProviderItemID) -> DulcetPlaylistRecipe? { recipes.values.first { $0.playlistID == id } }
    public func recipe(ofArtist rawID: String) -> DulcetPlaylistRecipe? { recipes[Self.artistRecipe(rawID)] }

    public func refresh() {
        let asked = ContinuousClock.now
        listAsked = asked
        making.readPlaylistMaker(cached: false) { [weak self] page in
            guard let self, let page else { return }
            self.hasAnswered = true
            self.take(page, asked: asked)
        }
    }

    /// Where nobody is known to make playlists, asks the server that first, once.
    public func look(atArtist rawID: String) {
        if isOffered {
            call(.artist(rawID), on: Self.artistRecipe(rawID))
        } else if !hasAnswered {
            refresh()
        }
    }

    /// The last question about a request that is being made.
    private struct Look {
        var began: ContinuousClock.Instant?
        var isOpen = false
        var failures = 0

        /// Two seconds after the last one, later after each that had no answer, and never while one is open.
        var isDue: Bool {
            guard let began else { return true }
            return !isOpen && began.duration(to: .now) > .seconds(min(30, 2 << min(failures, 4))) - .milliseconds(200)
        }
    }
    @ObservationIgnored private var looks: [String: Look] = [:]

    /// Asks how it is going with `id` while it is being made. Run by what shows it, as its `task`, so nobody is asked once it has
    /// left the screen, and once for all of them however many show it.
    public func follow(_ id: String) async {
        // Somebody has just come to look, or the server is back.
        looks[id]?.failures = 0
        while !closed, recipes[id]?.isActive == true {
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            // Whether anybody is there to make it is said with the whole list only.
            if recipes[id]?.state == .waiting, listAsked.duration(to: .now) > .seconds(60) { refresh() }
            guard looks[id, default: Look()].isDue else { continue }
            looks[id, default: Look()].began = .now
            looks[id]?.isOpen = true
            making.callPlaylistRecipe(.read(id)) { [weak self] result in
                guard let self, !self.closed else { return }
                self.looks[id]?.isOpen = false
                if case let .success(recipe) = result {
                    self.looks[id]?.failures = 0
                    self.take(recipe, for: id)
                } else {
                    self.looks[id]?.failures += 1
                }
            }
        }
    }

    /// Has `recipe` made as it stands or as `asked` changes it, and updates it when it is made.
    public func make(_ recipe: DulcetPlaylistRecipe, asked: DulcetPlaylistRequest = .init()) {
        call(.make(id: recipe.id, asked), on: recipe.id, orSay: Self.notMade(recipe))
    }

    /// Has a new one made of what the person said, and opens it. `sent`: the server has it, so the words can go.
    public func make(words: String, sent: @escaping @MainActor () -> Void) {
        guard !isAsking else { return }
        isAsking = true
        askProblem = nil
        making.callPlaylistRecipe(.make(id: nil, DulcetPlaylistRequest(request: words))) { [weak self] result in
            guard let self, !self.closed else { return }
            self.isAsking = false
            switch result {
            case let .success(recipe?):
                self.take(recipe, for: recipe.id)
                self.opened = recipe
                // Asked before without an answer, it can be there by now.
                if recipe.state == .made { self.finished = recipe }
                sent()
            case .success(nil): self.askProblem = DulcetStrings.playlistMakeFailed
            case let .failure(failure): self.askProblem = Self.words(for: failure, else: DulcetStrings.playlistMakeFailed)
            }
        }
    }

    public func cancel(_ recipe: DulcetPlaylistRecipe) { call(.cancel(recipe.id), on: recipe.id, orSay: DulcetStrings.playlistCancelFailed) }
    public func undo(_ recipe: DulcetPlaylistRecipe) { call(.undo(recipe.id), on: recipe.id, orSay: DulcetStrings.playlistUndoFailed) }

    public func remove(_ recipe: DulcetPlaylistRecipe) {
        listed.removeAll { $0 == recipe.id }
        if opened?.id == recipe.id { opened = nil }
        call(.remove(recipe.id), on: recipe.id)
    }

    public func ingredients(of recipe: DulcetPlaylistRecipe, asked: DulcetPlaylistRequest,
                            completion: @escaping @MainActor ([DulcetPlaylistIngredient]?) -> Void) {
        making.readPlaylistIngredients(id: recipe.id, asked: asked, completion: completion)
    }

    private static func artistRecipe(_ rawID: String) -> String { "artist:" + rawID }

    /// Whoever is to make `recipe`, while nobody of them is there: it waits until they are back.
    func absentMaker(of recipe: DulcetPlaylistRecipe) -> String? {
        let asked = makers.filter { recipe.makerID == nil || $0.id == recipe.makerID }
        return asked.contains(where: \.isHere) ? nil : asked.first?.name
    }

    static func notMade(_ recipe: DulcetPlaylistRecipe) -> String {
        recipe.isOutline ? DulcetStrings.playlistMakeFailed : DulcetStrings.playlistUpdateFailed
    }

    /// What to say of a request on its sheet: what came of the last call, or why its last attempt came to nothing.
    func problem(of recipe: DulcetPlaylistRecipe) -> String? {
        problems[recipe.id] ?? (recipe.failed ? words(for: recipe) : nil)
    }

    private func words(for recipe: DulcetPlaylistRecipe) -> String {
        guard recipe.isMakerFull, let maker = makers.first(where: { $0.id == recipe.makerID }) ?? makers.first else { return Self.notMade(recipe) }
        return DulcetStrings.playlistMakerFull(maker.name)
    }

    /// The server's limit is the one answer that asking again soon doesn't change.
    private static func words(for failure: DulcetPlaylistMakerFailure, else words: String) -> String {
        failure.kind == .serverBusy ? DulcetStrings.playlistTooMany
            : failure.kind.isTransportFailure ? DulcetStrings.readerPageServerUnreachable : words
    }

    /// `orSay`: something the person asked for, and what to tell them when it came to nothing.
    private func call(_ call: DulcetPlaylistRecipeCall, on id: String, orSay words: String? = nil) {
        if words != nil {
            guard sending.insert(id).inserted else { return }
            problems[id] = nil
        }
        making.callPlaylistRecipe(call) { [weak self] result in
            guard let self, !self.closed else { return }
            if words != nil { self.sending.remove(id) }
            switch result {
            case let .success(recipe): self.take(recipe, for: id)
            case let .failure(failure): if let words { self.say(Self.words(for: failure, else: words), of: id) }
            }
        }
    }

    /// On the request's sheet while that is up, else over the page.
    private func say(_ problem: String, of id: String) {
        problems[id] = problem
        if opened?.id != id { post(problem) }
    }

    private func take(_ page: DulcetPlaylistMakerPage, asked: ContinuousClock.Instant) {
        guard !closed else { return }
        makers = page.makers
        func isOlder(_ id: String) -> Bool { answered[id].map { $0 > asked } ?? false }
        let others = listed.filter { id in !page.recipes.contains { $0.id == id } }
        for id in others where !isOlder(id) { gone(id) }
        listed = others.filter(isOlder) + page.recipes.map(\.id)
        for var recipe in page.recipes where recipes[recipe.id] == nil || !isOlder(recipe.id) {
            let before = recipes[recipe.id]
            // The list leaves the notes out.
            if let before, before.playlistID == recipe.playlistID {
                recipe.notes = before.notes
                recipe.missing = before.missing
            }
            recipes[recipe.id] = recipe
            ended(recipe, after: before)
        }
    }

    private func take(_ recipe: DulcetPlaylistRecipe?, for id: String) {
        answered[id] = .now
        // So the server can be reached again.
        if problems[id] == DulcetStrings.readerPageServerUnreachable { problems[id] = nil }
        guard let recipe else { return gone(id) }
        let before = recipes[id]
        recipes[id] = recipe
        if opened?.id == id { opened = recipe }
        if !id.hasPrefix("artist:"), !listed.contains(id) { listed.insert(id, at: 0) }
        ended(recipe, after: before)
    }

    /// Not there any more: its playlist was deleted, maybe on another device, so nobody makes it. An idea somebody is reading stays open.
    private func gone(_ id: String) {
        if opened?.id == id, recipes[id]?.isActive == true { opened = nil }
        recipes[id] = nil
    }

    /// Says what became of one that was being made when it was last heard of.
    private func ended(_ recipe: DulcetPlaylistRecipe, after before: DulcetPlaylistRecipe?) {
        guard let before, before.isActive, !recipe.isActive else { return }
        if recipe.failed {
            say(words(for: recipe), of: recipe.id)
        } else if recipe.state == .made {
            // An update that was cancelled leaves the list, and when it was made, as they were, so there is nothing more to ask here.
            if recipe.madeAt == before.madeAt {
                if opened?.id == recipe.id { opened = nil }
            } else {
                finished = recipe
                if before.madeAt != nil, !recipe.canUndo { post(DulcetStrings.playlistUnchanged) }
            }
        }
    }
}

extension DulcetStrings {
    static let playlistMakeFailed = dynamicText("playlist.make.failed", fallback: "It couldn\u{2019}t be made.")
    /// An update that left every song as it was.
    static let playlistUnchanged = dynamicText("playlist.update.unchanged", fallback: "Nothing to change.")
    static let playlistUpdateFailed = dynamicText("playlist.update.failed", fallback: "It couldn\u{2019}t be updated.")
    static let playlistUndoFailed = dynamicText("playlist.undo.failed", fallback: "It couldn\u{2019}t be undone.")
    static let playlistCancelFailed = dynamicText("playlist.cancel.failed", fallback: "It couldn\u{2019}t be canceled.")
    static func playlistMakerFull(_ name: String) -> String { dynamicFormatted("playlist.maker.full", fallback: "%@ is at its limit right now.", name) }
    static func playlistMakerAway(_ name: String) -> String { dynamicFormatted("playlist.maker.away", fallback: "%@ is away right now", name) }
    static let playlistTooMany = dynamicText("playlist.make.tooMany", fallback: "Too many playlists for now.")
}
