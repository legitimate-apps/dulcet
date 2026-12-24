import Foundation
import Observation

// Playlists made on request by a model the person's server knows (spec §30.6). A request is an outline until
// somebody has it made. What it becomes is an ordinary playlist; the request stays with it for the next update.

/// What a request starts from.
public struct DulcetPlaylistSeed: Sendable, Hashable {
    /// `artist`, `album`, `track` or `playlist`.
    public let kind: String
    public let rawID: String

    public init(kind: String, rawID: String) {
        self.kind = kind
        self.rawID = rawID
    }
}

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
    public let playlistID: DulcetProviderItemID?
    /// Songs that came to the server since it was made, by the artists in it.
    public let newSongs: Int
    public let canUndo: Bool
    /// Why each song is there, by its id.
    public internal(set) var notes: [String: String]
    /// Songs the maker would have taken and the server doesn't have.
    public internal(set) var missing: [Missing]

    public init(id: String, state: String, isSuggested: Bool = false, title: String? = nil, request: String = "", makerID: String? = nil,
                covers: [String] = [], serverID: String, considered: Int = 0, failed: Bool = false, playlistRawID: String? = nil,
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
        playlistID = playlistRawID.map { DulcetProviderItemID(providerInstanceID: serverID, rawID: $0) }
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
    public var title: String?
    public var request: String?
    public var seeds: [DulcetPlaylistSeed]?
    public var makerID: String?

    public init(title: String? = nil, request: String? = nil, seeds: [DulcetPlaylistSeed]? = nil, makerID: String? = nil) {
        self.title = title
        self.request = request
        self.seeds = seeds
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
    func readPlaylistIngredients(id: String?, asked: DulcetPlaylistRequest,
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
    @ObservationIgnored private let delays: any DulcetDelayScheduling
    @ObservationIgnored private var nextLook: (any DulcetLibraryReaderCancellable)?
    @ObservationIgnored private var closed = false

    /// Empty where nobody makes playlists: nothing about them is shown then.
    public private(set) var makers: [DulcetPlaylistMakerPage.Maker] = []
    /// By id: every request the server listed, and the outlines of the artists looked at.
    public private(set) var recipes: [String: DulcetPlaylistRecipe] = [:]
    private var listed: [String] = []
    /// The server has said, since the app connected, who makes playlists.
    @ObservationIgnored private var hasAnswered = false
    /// The request on the sheet.
    public var opened: DulcetPlaylistRecipe?
    /// Asked for and not answered yet.
    public private(set) var sending: Set<String> = []
    /// Why the last thing asked of a request did not reach the server.
    public private(set) var failures: [String: DulcetReaderErrorKind] = [:]
    /// The playlist that was finished last while the app looked.
    public private(set) var finished: DulcetPlaylistRecipe?
    /// Words of the person's own are on their way to the server.
    public private(set) var isAsking = false
    /// Why they did not get there.
    public private(set) var askFailure: DulcetReaderErrorKind?

    public init(making: any DulcetPlaylistMaking, delays: any DulcetDelayScheduling = DulcetTaskDelayScheduler()) {
        self.making = making
        self.delays = delays
        making.readPlaylistMaker(cached: true) { [weak self] page in
            if let self, let page, self.listed.isEmpty { self.take(page) }
        }
    }

    public func close() {
        closed = true
        nextLook?.cancel()
        nextLook = nil
        opened = nil
    }

    public var isOffered: Bool { !makers.isEmpty }
    /// Ideas nobody has had made, the newest first; one being made keeps its place.
    public var ideas: [DulcetPlaylistRecipe] { listed.compactMap { recipes[$0] }.filter(\.isOutline) }

    public func recipe(ofPlaylist id: DulcetProviderItemID) -> DulcetPlaylistRecipe? { recipes.values.first { $0.playlistID == id } }
    public func recipe(ofArtist rawID: String) -> DulcetPlaylistRecipe? { recipes[Self.artistRecipe(rawID)] }

    public func refresh() {
        making.readPlaylistMaker(cached: false) { [weak self] page in
            guard let self, let page else { return }
            self.hasAnswered = true
            self.take(page)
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
    /// With its notes, which the list leaves out.
    public func look(at id: String) { call(.read(id), on: id) }

    /// Has `recipe` made as it stands or as `asked` changes it, and updates it when it is made.
    public func make(_ recipe: DulcetPlaylistRecipe, asked: DulcetPlaylistRequest = .init()) {
        call(.make(id: recipe.id, asked), on: recipe.id, sends: true)
    }

    /// Has a new one made of what the person said, and opens it. `sent`: the server has it, so the words can go.
    public func make(words: String, sent: @escaping @MainActor () -> Void) {
        guard !isAsking else { return }
        isAsking = true
        askFailure = nil
        making.callPlaylistRecipe(.make(id: nil, DulcetPlaylistRequest(request: words))) { [weak self] result in
            guard let self, !self.closed else { return }
            self.isAsking = false
            switch result {
            case let .success(recipe?):
                self.take(recipe, for: recipe.id)
                self.opened = recipe
                sent()
            case .success(nil): self.askFailure = .server
            case let .failure(failure): self.askFailure = failure.kind
            }
            self.watch()
        }
    }

    public func cancel(_ recipe: DulcetPlaylistRecipe) { call(.cancel(recipe.id), on: recipe.id, sends: true) }
    public func undo(_ recipe: DulcetPlaylistRecipe) { call(.undo(recipe.id), on: recipe.id, sends: true) }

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

    private func call(_ call: DulcetPlaylistRecipeCall, on id: String, sends: Bool = false) {
        if sends {
            guard sending.insert(id).inserted else { return }
            failures[id] = nil
        }
        making.callPlaylistRecipe(call) { [weak self] result in
            guard let self, !self.closed else { return }
            if sends { self.sending.remove(id) }
            switch result {
            case let .success(recipe): self.take(recipe, for: id)
            case let .failure(failure): if sends { self.failures[id] = failure.kind }
            }
            self.watch()
        }
    }

    private func take(_ page: DulcetPlaylistMakerPage) {
        guard !closed else { return }
        makers = page.makers
        for id in listed where !page.recipes.contains(where: { $0.id == id }) { recipes[id] = nil }
        for var recipe in page.recipes {
            // The list leaves the notes out.
            if let known = recipes[recipe.id], known.playlistID == recipe.playlistID {
                recipe.notes = known.notes
                recipe.missing = known.missing
            }
            recipes[recipe.id] = recipe
        }
        listed = page.recipes.map(\.id)
        watch()
    }

    private func take(_ recipe: DulcetPlaylistRecipe?, for id: String) {
        let before = recipes[id]
        recipes[id] = recipe
        guard let recipe else { return }
        if opened?.id == id { opened = recipe }
        if before?.isActive == true, recipe.state == .made, !recipe.failed { finished = recipe }
        if !id.hasPrefix("artist:"), !listed.contains(id) { listed.insert(id, at: 0) }
    }

    /// Looks again in two seconds while anything is being made.
    private func watch() {
        guard nextLook == nil, !closed, recipes.values.contains(where: \.isActive) else { return }
        nextLook = delays.schedule(after: .seconds(2)) { [weak self] in
            guard let self else { return }
            self.nextLook = nil
            for recipe in self.recipes.values where recipe.isActive { self.look(at: recipe.id) }
            self.watch()
        }
    }
}
