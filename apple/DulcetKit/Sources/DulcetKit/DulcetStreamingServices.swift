import Foundation
import Observation
import os

/// A streaming service Radio plays new songs from.
public struct DulcetStreamingConnection: Identifiable, Hashable, Sendable {
    public let id: String
    public let service: String
    public let account: String?
    public let label: String?
    public let sharedBy: String?
    /// False when somebody shares it with this person.
    public let isOwn: Bool
    public let isWorking: Bool

    public init(id: String, service: String, account: String?, isOwn: Bool, isWorking: Bool, label: String? = nil, sharedBy: String? = nil) {
        self.label = label; self.sharedBy = sharedBy
        self.id = id; self.service = service; self.account = account; self.isOwn = isOwn; self.isWorking = isWorking
    }

    var detail: String? {
        let by = sharedBy?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let credit = by.isEmpty ? nil : DulcetStrings.streamingSharedBy(by)
        let help = !isWorking && !isOwn && credit == nil ? DulcetStrings.streamingAskSharer : nil
        let words = [label, account == label ? nil : account, credit, help].compactMap { $0 }.filter { !$0.isEmpty }
        return words.isEmpty ? nil : words.joined(separator: "\u{00A0}· ")
    }
}

public struct DulcetStreamingPage: Hashable, Sendable {
    /// The first one is asked first.
    public let connections: [DulcetStreamingConnection]
    public let available: [String]
    /// What else can be connected, for a place below those.
    public let more: [String]
    /// How each service is shown.
    public let kinds: [DulcetStreamingKind]
    public let person: String?
    public let personName: String?

    public init(connections: [DulcetStreamingConnection], available: [String], more: [String] = [], kinds: [DulcetStreamingKind] = [], person: String? = nil, personName: String? = nil) {
        self.connections = connections; self.available = available; self.more = more; self.kinds = kinds
        self.person = person; self.personName = personName
    }
}

/// A streaming service as the server describes it, so that one this app has never heard of can be connected too.
public struct DulcetStreamingKind: Hashable, Sendable {
    public let service: String
    public let name: String
    /// `#RRGGBB`, behind the symbol.
    public let color: String?
    /// What somebody needs there, in a few words.
    public let needs: String?
    public let needsApp: Bool
    /// False until a song of it has been heard.
    public let isTried: Bool
    public let symbolID: String?

    public init(service: String, name: String, color: String?, needs: String?, isTried: Bool, symbolID: String?, needsApp: Bool = false) {
        self.needsApp = needsApp
        self.service = service; self.name = name; self.color = color; self.needs = needs; self.isTried = isTried; self.symbolID = symbolID
    }

    /// Red, green and blue from 0 to 1.
    var rgb: (Double, Double, Double)? {
        guard let color, color.count == 7, color.hasPrefix("#"), let value = Int(color.dropFirst(), radix: 16) else { return nil }
        return (Double(value >> 16 & 255) / 255, Double(value >> 8 & 255) / 255, Double(value & 255) / 255)
    }

    /// The names servers gave, for the songs in the player and in Up Next, which name only the service.
    private static let names = OSAllocatedUnfairLock<[String: [String: String]]>(initialState: [:])
    static func remember(_ kinds: [String: DulcetStreamingKind], on server: String) {
        names.withLock { $0[server] = kinds.mapValues(\.name) }
    }
    static func name(of service: String, on server: String) -> String? { names.withLock { $0[server]?[service] } }
}

/// One step of connecting a service, in the service's own words.
public struct DulcetStreamingStep: Identifiable, Hashable, Sendable {
    public enum Kind: String, Sendable { case form, open, wait, done, failed }
    public struct Field: Identifiable, Hashable, Sendable {
        public enum Kind: String, Sendable { case text, secret, `switch`, choice, note }
        public struct Option: Hashable, Sendable {
            public let value: String
            public let title: String
            public init(value: String, title: String) { self.value = value; self.title = title }
        }
        public let id: String
        public let kind: Kind
        /// The cookie that holds this value once the person has signed in on the service's own page.
        public let cookie: String?
        public let label: String?
        public let help: String?
        /// Once `cookie` is there, the value is all of that site's cookies, as a browser sends them.
        public let isWhole: Bool
        public let link: URL?
        /// What the link is called; nil for a plain word of the app's own.
        public let linkTitle: String?
        public let isRequired: Bool
        public let isAdvanced: Bool
        public let value: String?
        public let error: String?
        public let options: [Option]

        /// A setting hardly anybody needs.
        var isExtra: Bool { isAdvanced && !isRequired && error == nil }

        public init(id: String, kind: Kind, cookie: String? = nil, isWhole: Bool = false, label: String?, help: String?, link: URL?, linkTitle: String? = nil, isRequired: Bool, isAdvanced: Bool, value: String?, error: String?, options: [Option]) {
            self.id = id; self.kind = kind; self.cookie = cookie; self.isWhole = isWhole; self.label = label; self.help = help; self.link = link; self.linkTitle = linkTitle; self.isRequired = isRequired
            self.isAdvanced = isAdvanced; self.value = value; self.error = error; self.options = options
        }
    }
    public let id: String
    public let service: String
    public let kind: Kind
    public let title: String?
    public let text: String?
    public let url: URL?
    public let shortURL: URL?
    public let person: String?
    public let personName: String?
    public let code: String?
    /// Apple Music only: with it this device signs in by itself.
    public let developerToken: String?
    public let progress: String?
    public let error: String?
    public let fields: [Field]
    /// Asks for nothing that is typed: the person signs in on the service's page, and what it leaves there is the answer.
    public var isSignIn: Bool { kind == .form && url != nil && fields.contains { $0.cookie != nil } }

    public init(id: String, service: String, kind: Kind, title: String?, text: String?, url: URL?, code: String?, developerToken: String?, progress: String?, error: String?, fields: [Field],
                shortURL: URL? = nil, person: String? = nil, personName: String? = nil) {
        self.id = id; self.service = service; self.kind = kind; self.title = title; self.text = text; self.url = url; self.code = code
        self.developerToken = developerToken; self.progress = progress; self.error = error; self.fields = fields
        self.shortURL = shortURL; self.person = person; self.personName = personName
    }
}

/// What was typed into a field.
public struct DulcetStreamingAnswer: Hashable, Sendable {
    public let key: String
    public let value: String
    public let isSwitch: Bool
    public init(key: String, value: String, isSwitch: Bool = false) { self.key = key; self.value = value; self.isSwitch = isSwitch }
}

public enum DulcetStreamingCall: Sendable {
    case connect(String)
    case read(String)
    case answer(String, [DulcetStreamingAnswer])
    case cancel(String)
}

/// Songs a station plays beside the library's, or would play if the person had a service.
public struct DulcetStationFinds: Sendable, Equatable {
    public struct Song: Sendable, Equatable, Identifiable {
        public let id: String
        public let title: String
        public let artist: String
        public let artworkID: String?
        public let isPlayable: Bool
        public init(id: String, title: String, artist: String, artworkID: String?, isPlayable: Bool) {
            self.id = id; self.title = title; self.artist = artist; self.artworkID = artworkID; self.isPlayable = isPlayable
        }
    }
    /// False for a station that plays only what the library has.
    public let brings: Bool
    public let songs: [Song]
    public init(brings: Bool, songs: [Song]) { self.brings = brings; self.songs = songs }
}

/// What a reader offers where the server can play from streaming services; the app target adapts the core's client to it.
@MainActor
public protocol DulcetStreamingConnecting: AnyObject {
    func readStreamingServices() async -> DulcetStreamingPage?
    func orderStreamingServices(_ ids: [String]) async -> DulcetStreamingPage?
    func disconnectStreamingService(_ id: String) async -> DulcetStreamingPage?
    func callStreamingStep(_ call: DulcetStreamingCall) async -> DulcetStreamingStep?
    /// Whom and which songs the person plays outside this server, for their own station. True once the server has it.
    func sendPlayedElsewhere(_ artists: [String: Double], songs: [DulcetPlayedElsewhere.Loved]) async -> Bool
    /// What a station has beside the library's songs, or would have with a service; nil when the server didn't say.
    func readStationFinds(_ station: String) async -> DulcetStationFinds?
    /// Looks for songs the library lacks, at most 25, in the order they would play. Nil when the server didn't say.
    func findServiceSongs(_ songs: [DulcetServiceWant], on album: DulcetServiceWantedAlbum?) async -> DulcetServiceFinds?
    /// Where this account's own notes can be kept on the device.
    var streamingNotesKey: String { get }
}

/// The person's streaming services on this server, and the one being connected.
@MainActor
@Observable
public final class DulcetStreamingServices {
    @ObservationIgnored private let server: any DulcetStreamingConnecting
    @ObservationIgnored private var watching: Task<Void, Never>?
    /// Signs in to Apple Music on this device; nil when it can't or may not, and then the service's page does.
    @ObservationIgnored var appleMusic: @MainActor (String) async -> String? = { await DulcetAppleMusicSignIn.token(for: $0) }

    public private(set) var connections: [DulcetStreamingConnection] = []
    public private(set) var available: [String] = []
    private var more: [String] = []
    private(set) var person: String?
    private(set) var personName: String?
    private(set) var kinds: [String: DulcetStreamingKind] = [:]
    /// The service being connected, from the tap to its end.
    public private(set) var connecting: String?
    public private(set) var step: DulcetStreamingStep?
    /// What an answer is awaited for.
    public private(set) var isSending = false
    /// Why the last try ended.
    public var problem: String?
    /// A service was connected within the last minutes, here or elsewhere, and its first songs may still be looked for.
    private(set) var isArriving = false
    /// How many services began to work while this was watching: those of the first answer were there before.
    private(set) var arrivals = 0
    @ObservationIgnored private var readAt: Date?
    @ObservationIgnored private var arriving: Task<Void, Never>?
    @ObservationIgnored private var hasRead = false

    /// What the services have of the songs the library lacks.
    let songs: DulcetServiceSongs

    public init(server: any DulcetStreamingConnecting) { self.server = server; songs = DulcetServiceSongs(server: server) }

    /// A service is connected, so a song the server lacks can play.
    var canPlay: Bool { connections.contains(where: \.isWorking) }

    /// Reads what is connected, for a page that only plays from it.
    func know() async { if !hasRead { take(await server.readStreamingServices()) } }

    public func close() { cancel(); arriving?.cancel(); arriving = nil }

    func finds(_ station: String) async -> DulcetStationFinds? { await server.readStationFinds(station) }
    var notesKey: String { server.streamingNotesKey }
    func name(of service: String) -> String { kinds[service]?.name ?? DulcetStreamedSong.name(of: service) }

    /// Empty where the server plays from no service: nothing about them is shown then.
    public var isOffered: Bool { !available.isEmpty || !more.isEmpty || !connections.isEmpty }
    /// Those not connected yet.
    public var offered: [String] { unconnected(available) }
    /// Those nobody has tried yet, for a place of their own.
    var offeredBelow: [String] { unconnected(more) }
    private func unconnected(_ services: [String]) -> [String] { services.filter { service in !connections.contains { $0.isOwn && $0.service == service } } }

    public func refresh() async {
        // The first one after the app has come up may be lost on a weak line, and nobody asks a second time.
        for wait in [0, 2, 6] {
            if wait > 0 { guard (try? await Task.sleep(for: .seconds(wait))) != nil else { return } }
            guard let page = await server.readStreamingServices() else { continue }
            take(page)
            break
        }
        await countPlays()
    }

    /// The network or the app came back: a service may have been connected or given up on another device meanwhile.
    func cameBack(now: Date = .now) async {
        guard let readAt, isOffered, now.timeIntervalSince(readAt) > 30 else { return }
        await refresh()
    }

    /// The music library on this device, for a person who connected Apple Music. Looked at once a day.
    @ObservationIgnored var musicLibrary: @MainActor () async -> [DulcetPlayedElsewhere.Song]? = { await DulcetMusicLibrary.songs() }
    @ObservationIgnored var notes: UserDefaults = .standard
    @ObservationIgnored private var isCounting = false

    private struct Notes: Codable {
        var played = DulcetPlayedElsewhere()
        var at = Date.distantPast
    }

    func countPlays(now: Date = .now) async {
        let key = "dulcet.playedElsewhere." + server.streamingNotesKey
        guard isOffered, !isCounting else { return }
        guard connections.contains(where: { $0.isOwn && $0.service == "apple_music" }) else { notes.removeObject(forKey: key); return }
        var held = notes.data(forKey: key).flatMap { try? JSONDecoder().decode(Notes.self, from: $0) } ?? Notes()
        guard now.timeIntervalSince(held.at) > 20 * 3600 else { return }
        isCounting = true
        defer { isCounting = false }
        guard let library = await musicLibrary(), !library.isEmpty else { return }
        held.played.look(at: library, now: now)
        guard await server.sendPlayedElsewhere(held.played.artists(of: library), songs: held.played.loved(of: library)) else { return }
        held.at = now
        notes.set(try? JSONEncoder().encode(held), forKey: key)
    }

    public func move(from source: IndexSet, to destination: Int) {
        let picked = source.map { connections[$0] }
        var next = connections
        for index in source.sorted(by: >) { next.remove(at: index) }
        next.insert(contentsOf: picked, at: min(next.count, destination - source.count { $0 < destination }))
        connections = next
        Task {
            // Not saved: what the server has shows again.
            guard let page = await server.orderStreamingServices(next.map(\.id)) else { return await refresh() }
            // What was found so far came in the old order.
            songs.forget()
            take(page)
        }
    }

    public func disconnect(_ connection: DulcetStreamingConnection) async {
        guard let page = await server.disconnectStreamingService(connection.id) else { problem = DulcetStrings.serverProblemUnreachable; return }
        take(page)
    }

    public func connect(_ service: String) {
        guard connecting == nil else { return }
        connecting = service; problem = nil
        run(.connect(service))
    }

    public func answer(_ answers: [DulcetStreamingAnswer]) {
        guard let step else { return }
        run(.answer(step.id, answers))
    }

    public func cancel() {
        let id = step?.id ?? authorizing
        end()
        if let id { Task { _ = await server.callStreamingStep(.cancel(id)) } }
    }

    @ObservationIgnored private var authorizing: String?

    private func end() { authorizing = nil; watching?.cancel(); watching = nil; connecting = nil; step = nil; isSending = false }

    private func take(_ page: DulcetStreamingPage?) {
        guard let page else { return }
        if !page.connections.contains(where: \.isWorking) { arriving?.cancel(); arriving = nil; isArriving = false }
        if hasRead, !Set(page.connections.filter(\.isWorking).map(\.id)).subtracting(connections.filter(\.isWorking).map(\.id)).isEmpty {
            arriving?.cancel()
            isArriving = true; arrivals += 1
            arriving = Task { [weak self] in
                guard (try? await Task.sleep(for: .seconds(180))) != nil else { return }
                self?.isArriving = false
            }
        }
        hasRead = true; readAt = .now
        person = page.person; personName = page.personName
        if connections != page.connections { connections = page.connections; songs.forget() }
        if available != page.available { available = page.available }
        if more != page.more { more = page.more }
        let known = Dictionary(page.kinds.map { ($0.service, $0) }) { first, _ in first }
        DulcetStreamingKind.remember(known, on: notesKey)
        if kinds != known { kinds = known }
    }

    private func run(_ call: DulcetStreamingCall) {
        watching?.cancel()
        isSending = true
        watching = Task { [weak self, server] in
            var next = await server.callStreamingStep(call)
            if case .connect = call, Task.isCancelled || self == nil {
                if let id = next?.id, !id.isEmpty { _ = await server.callStreamingStep(.cancel(id)) }
                return
            }
            var missed = 0
            while !Task.isCancelled {
                guard let self else { return }
                if let now = next { missed = 0; if await self.show(now) { return } } else {
                    missed += 1
                    // An answer lost on the way is no end; the first one is.
                    guard self.step != nil, missed < 5 else { self.cancel(); self.problem = DulcetStrings.serverProblemUnreachable; return }
                }
                guard let id = self.step?.id else { return }
                // Keep the form intact while checking whether another device took over.
                let editing = self.step?.kind == .form && !self.isSending
                repeat {
                    guard (try? await Task.sleep(for: .seconds(editing ? 6 : 2))) != nil else { return }
                    next = await server.callStreamingStep(.read(id))
                } while editing && next != nil && next?.kind != .failed && next?.kind != .done && !Task.isCancelled
            }
        }
    }

    /// Shows a step; true when there is nothing to wait for.
    private func show(_ now: DulcetStreamingStep) async -> Bool {
        let isNew = step?.kind != now.kind || step?.url != now.url || step?.code != now.code
        switch now.kind {
        case .done:
            end()
            await refresh()
            return true
        case .failed:
            end()
            problem = now.error ?? DulcetStrings.serverProblemRefused
            return true
        case .form, .wait:
            step = now; isSending = false
            return false
        case .open:
            guard isNew else {
                if step?.shortURL != now.shortURL { step = now }
                return false
            }
            authorizing = now.id
            if let token = now.developerToken, let music = await appleMusic(token) {
                guard !Task.isCancelled else { return true }
                // The page of the service isn't opened; the next read says how it went.
                _ = await server.callStreamingStep(.answer(now.id, [.init(key: "music-user-token", value: music)]))
                guard !Task.isCancelled else { return true }
                step = DulcetStreamingStep(id: now.id, service: now.service, kind: .wait, title: nil, text: nil, url: nil, code: nil, developerToken: nil, progress: nil, error: nil, fields: [])
                return false
            }
            guard !Task.isCancelled else { return true }
            step = now; isSending = false
            return false
        }
    }
}
