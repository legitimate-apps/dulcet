import Foundation
import Observation

// The people in a playlist (spec §29.9): its maker names others who have an account on the server, they have it in
// their library from then on, and each of them can leave.

public struct DulcetPlaylistPeoplePage: Sendable, Hashable {
    public struct Member: Identifiable, Sendable, Hashable {
        public let person: DulcetPerson
        public let isMaker: Bool
        /// How many songs in it they added; nil where this device hasn't read it.
        public let songs: Int?
        public var id: String { person.id }

        public init(person: DulcetPerson, isMaker: Bool, songs: Int?) {
            self.person = person
            self.isMaker = isMaker
            self.songs = songs
        }
    }

    /// The maker first. Nobody after leaving it.
    public let people: [Member]
    /// Who can be added; nil for everyone who may not add.
    public let others: [DulcetPerson]?

    public init(people: [Member], others: [DulcetPerson]?) {
        self.people = people
        self.others = others
    }

    /// Whom a playlist names itself, before its page was ever read here.
    init(naming standing: DulcetPlaylistStanding) {
        self.init(people: standing.named.enumerated().map { .init(person: $1, isMaker: $0 == 0, songs: nil) }, others: nil)
    }
}

/// The page, with an error as it was before what was asked.
public struct DulcetPlaylistPeopleAnswer: Sendable, Hashable {
    public let page: DulcetPlaylistPeoplePage?
    public let error: DulcetReaderErrorKind?

    public init(page: DulcetPlaylistPeoplePage?, error: DulcetReaderErrorKind?) {
        self.page = page
        self.error = error
    }
}

/// What a reader offers for the people of a playlist; the app target adapts the core's client to it.
@MainActor
public protocol DulcetPlaylistPeopleReading: AnyObject {
    /// `cached`: what this device last read, without a request.
    func readPlaylistPeople(_ playlistID: String, cached: Bool, completion: @escaping @MainActor (DulcetPlaylistPeopleAnswer) -> Void)
    /// `shown` gets the page with the change in it before the server is asked.
    func changePlaylistPeople(_ playlistID: String, add: [String], remove: [String],
                              shown: @escaping @MainActor (DulcetPlaylistPeoplePage) -> Void,
                              completion: @escaping @MainActor (DulcetPlaylistPeopleAnswer) -> Void)
    /// The person opened a playlist that was new to them.
    func playlistOpened(_ playlistID: String)
}

@MainActor
@Observable
public final class DulcetPlaylistPeople {
    enum Change: Hashable {
        case add(DulcetPerson)
        case remove(DulcetPerson)
        case stop([DulcetPerson])
        case leave(DulcetPerson)
    }

    @ObservationIgnored private let reading: any DulcetPlaylistPeopleReading
    @ObservationIgnored private var closed = false
    /// By the playlist's id.
    private(set) var pages: [String: DulcetPlaylistPeoplePage] = [:]
    /// Why the last change on a page did not hold.
    private(set) var problems: [String: String] = [:]
    /// Playlists the person is leaving.
    private(set) var leaving: Set<String> = []

    public init(reading: any DulcetPlaylistPeopleReading) { self.reading = reading }

    public func close() { closed = true }

    /// What was read last at once, then what the server says now.
    func look(at id: String) {
        if pages[id] == nil {
            reading.readPlaylistPeople(id, cached: true) { [weak self] in self?.take($0, for: id) }
        }
        reading.readPlaylistPeople(id, cached: false) { [weak self] answer in
            // No longer in it: what was read then is over.
            if answer.error == .notFound { self?.pages[id] = nil } else { self?.take(answer, for: id) }
        }
    }

    func opened(_ id: String) { reading.playlistOpened(id) }

    func forgetProblem(of id: String) { problems[id] = nil }

    func make(_ change: Change, in id: String, completion: @escaping @MainActor (Bool) -> Void = { _ in }) {
        problems[id] = nil
        let add: [DulcetPerson]
        let remove: [DulcetPerson]
        switch change {
        case let .add(person): (add, remove) = ([person], [])
        case let .remove(person): (add, remove) = ([], [person])
        case let .stop(people): (add, remove) = ([], people)
        case let .leave(me):
            guard leaving.insert(id).inserted else { return }
            (add, remove) = ([], [me])
        }
        reading.changePlaylistPeople(id, add: add.map(\.id), remove: remove.map(\.id)) { [weak self] page in
            self?.take(.init(page: page, error: nil), for: id)
        } completion: { [weak self] answer in
            guard let self, !self.closed else { return }
            self.leaving.remove(id)
            self.take(answer, for: id)
            if let error = answer.error, error != .cancelled, error != .closed {
                self.problems[id] = DulcetStrings.peopleProblem(change, error)
                // An answer that was lost may have been a yes.
                self.look(at: id)
            } else if answer.error == nil, case .leave = change {
                self.pages[id] = nil
            }
            completion(answer.error == nil)
        }
    }

    /// Nobody is on the page while the person is leaving; it stays as it was until they have left.
    private func take(_ answer: DulcetPlaylistPeopleAnswer, for id: String) {
        guard !closed, let page = answer.page, !page.people.isEmpty else { return }
        pages[id] = page
    }
}

/// The people of a playlist in one line, "You, Sam and Robin", and whose discs stand before it.
struct DulcetPeopleLine: Equatable {
    let text: String
    let people: [DulcetPerson]

    /// On the playlist's page the person comes first: everyone in it, where the server names them all.
    static func everyone(in standing: DulcetPlaylistStanding) -> Self? {
        guard let known = Known(standing), known.people >= standing.people else { return nil }
        let people = [known.me] + known.others
        return Self(text: DulcetStrings.people(people.map { $0.isMe ? DulcetStrings.you : $0.name }), people: people)
    }

    /// Where that is too long: "You, Sam and 3 others".
    static func short(in standing: DulcetPlaylistStanding) -> Self? {
        guard let known = Known(standing), let first = known.others.first else { return nil }
        guard standing.people > 2 else { return everyone(in: standing) }
        return Self(text: DulcetStrings.people([DulcetStrings.you, first.name], others: standing.people - 2),
                    people: [known.me] + known.others.prefix(2))
    }

    /// In a list the person comes last, "Kim, Robin and you". Of more than three the first two are named.
    static func inList(_ standing: DulcetPlaylistStanding) -> Self? {
        guard let known = Known(standing) else { return nil }
        if standing.people <= 3, known.people >= standing.people {
            let people = known.others + [known.me]
            return Self(text: DulcetStrings.people(people.map { $0.isMe ? DulcetStrings.youInside : $0.name }), people: people)
        }
        let first = Array(known.others.prefix(2))
        return Self(text: DulcetStrings.people(first.map(\.name), others: standing.people - first.count), people: first)
    }

    /// The server names the first five, and the person is in every playlist whose people it names to them.
    private struct Known {
        let me: DulcetPerson
        let others: [DulcetPerson]
        var people: Int { others.count + 1 }

        init?(_ standing: DulcetPlaylistStanding) {
            others = standing.named.filter { !$0.isMe }
            guard standing.people > 1, !others.isEmpty else { return nil }
            me = standing.named.first(where: \.isMe) ?? DulcetPerson(id: "", name: "", isMe: true)
        }
    }
}

extension DulcetStrings {
    static let playlistPeople = dynamicText("playlist.people", fallback: "People")
    static let playlistIsNew = dynamicText("playlist.new.mark", fallback: "New")
    /// The person inside a line of names.
    static let youInside = dynamicText("person.you.inside", fallback: "you")
    static let peopleInPlaylist = dynamicText("playlist.people.in", fallback: "In This Playlist")
    static let peopleAddSomeone = dynamicText("playlist.people.addSomeone", fallback: "Add Someone")
    static let peopleStarted = dynamicText("playlist.people.started", fallback: "Started this playlist")
    static let peopleAdd = dynamicText("playlist.people.add", fallback: "Add")
    static let peopleCanChange = dynamicText("playlist.people.canChange", fallback: "People here can add, remove and reorder songs. The playlist appears in their library.")
    static let peopleInServerLibrary = dynamicText("playlist.people.inServerLibrary",
        fallback: "The playlist appears in their library. While it\u{2019}s in the Server Library, only people who can add playlists there can change its songs.")
    static let peopleNobodyElse = dynamicText("playlist.people.nobodyElse", fallback: "Nobody else has an account on this server.")
    static let peopleStop = dynamicText("playlist.people.stop", fallback: "Stop Sharing")
    static let peopleStopMessage = dynamicText("playlist.people.stop.message", fallback: "It leaves everyone else\u{2019}s library. The songs they added stay.")
    static let peopleLeave = dynamicText("playlist.people.leave", fallback: "Leave Playlist")
    static let peopleLeaveMessage = dynamicText("playlist.people.leave.message", fallback: "It leaves your library. To get it back, someone has to add you again.")
    static let peopleLeaveServerMessage = dynamicText("playlist.people.leave.server", fallback: "It leaves your library and stays in the Server Library.")

    static func peopleAddNamed(_ name: String) -> String { dynamicFormatted("playlist.people.add.named", fallback: "Add %@", name) }
    static func peopleRemoveNamed(_ name: String) -> String { dynamicFormatted("playlist.people.remove.named", fallback: "Remove %@", name) }
    static func peopleStopQuestion(_ playlist: String) -> String {
        dynamicFormatted("playlist.people.stop.question", fallback: "Stop Sharing \u{201C}%@\u{201D}?", playlist)
    }
    static func peopleLeaveQuestion(_ playlist: String) -> String {
        dynamicFormatted("playlist.people.leave.question", fallback: "Leave \u{201C}%@\u{201D}?", playlist)
    }
    static func peopleAddedSongs(_ songs: Int) -> String {
        songs == 1 ? dynamicText("playlist.people.songs.one", fallback: "Added 1 song")
            : dynamicFormatted("playlist.people.songs", fallback: "Added %@ songs", songs.formatted())
    }

    /// "Kim, Robin and you", and with people it doesn't name "Kim, Robin and 3 others".
    static func people(_ names: [String], others: Int = 0) -> String {
        guard let last = names.last else { return "" }
        func comma(_ names: ArraySlice<String>) -> String {
            guard let first = names.first else { return "" }
            return names.dropFirst().reduce(first) { dynamicFormatted("people.comma", fallback: "%1$@, %2$@", $0, $1) }
        }
        if others == 1 { return dynamicFormatted("people.andOneOther", fallback: "%@ and 1 other", comma(names[...])) }
        if others > 1 { return dynamicFormatted("people.andOthers", fallback: "%1$@ and %2$@ others", comma(names[...]), others.formatted()) }
        guard names.count > 1 else { return last }
        return dynamicFormatted("people.and", fallback: "%1$@ and %2$@", comma(names.dropLast()), last)
    }

    static func peopleProblem(_ change: DulcetPlaylistPeople.Change, _ error: DulcetReaderErrorKind) -> String {
        let reason = error == .forbidden ? dynamicText("playlist.people.forbidden", fallback: "your account isn\u{2019}t allowed to do this") : readerErrorPhrase(error)
        return switch change {
        case let .add(person): dynamicFormatted("playlist.people.add.failed", fallback: "Couldn\u{2019}t add %1$@ \u{00B7} %2$@", person.name, reason)
        case let .remove(person): dynamicFormatted("playlist.people.remove.failed", fallback: "Couldn\u{2019}t remove %1$@ \u{00B7} %2$@", person.name, reason)
        case .stop: dynamicFormatted("playlist.people.stop.failed", fallback: "Couldn\u{2019}t stop sharing \u{00B7} %@", reason)
        case .leave: dynamicFormatted("playlist.people.leave.failed", fallback: "Couldn\u{2019}t leave \u{00B7} %@", reason)
        }
    }
}
