import Foundation
import Observation

// Playlists the server keeps to rules (spec §29.9), as the sheet that changes them has them.

/// What a rule looks at, by the server's name for it.
enum DulcetSmartField: String, Sendable {
    case artist, genre, year, favorite, plays, lastPlayed, added, rating, playlist
    case title, album, albumArtist, composer, duration
    case atmos, lossless, kind, bitRate, sampleRate, bpm, compilation, track, disc, comment

    enum Value: Sendable { case text, playlist, number, time, stars, day, flag }

    var value: Value {
        switch self {
        case .artist, .genre, .title, .album, .albumArtist, .composer, .kind, .comment: .text
        case .playlist: .playlist
        case .year, .plays, .bitRate, .sampleRate, .bpm, .track, .disc: .number
        case .duration: .time
        case .rating: .stars
        case .lastPlayed, .added: .day
        case .favorite, .atmos, .lossless, .compilation: .flag
        }
    }

    var tests: [DulcetSmartTest] {
        switch value {
        case .text: [.contains, .notContains, .equals, .differs, .startsWith, .endsWith]
        case .playlist, .flag: [.equals, .differs]
        case .number, .time, .stars: [.equals, .differs, .greaterThan, .lessThan, .between]
        case .day: [.inLast, .notInLast, .after, .before, .between, .equals, .differs]
        }
    }

    /// The menu of them: what most lists go by, and what else a song says about itself.
    static let menu: [[Self]] = [
        [.artist, .genre, .year, .favorite, .plays, .lastPlayed, .added, .rating, .playlist],
        [.title, .album, .albumArtist, .composer, .duration],
    ]
    /// The end of that menu, in one of its own.
    static let more: [Self] = [.atmos, .lossless, .kind, .bitRate, .sampleRate, .bpm, .compilation, .track, .disc, .comment]
}

/// How a rule looks at it, by the server's name for that.
enum DulcetSmartTest: String, Sendable {
    case contains, notContains, equals = "is", differs = "isNot", startsWith, endsWith
    case greaterThan, lessThan, between, after, before, inLast, notInLast
}

enum DulcetSmartDays: String, Sendable, CaseIterable { case days, weeks, months }

struct DulcetSmartRule: Identifiable, Sendable {
    private(set) var id = UUID()
    private(set) var field: DulcetSmartField
    var test: DulcetSmartTest
    /// What is typed, or a playlist's id.
    var text = ""
    /// Seconds, stars or whatever else is counted, and how many `days` back.
    var low = 0
    var high = 0
    var days = DulcetSmartDays.days
    var from = Date.now
    var to = Date.now
    /// A rule that has no row here, as it came: a group of rules, or one that only a later app knows.
    private(set) var kept: String?

    /// A new one with a value that already chooses something, where there is such a value.
    init(_ field: DulcetSmartField) {
        self.field = field
        test = field.tests[0]
        switch field {
        case .year: (test, low, high) = (.between, 1990, 1999)
        case .plays: (test, low, high) = (.greaterThan, 5, 10)
        case .rating: (test, low, high) = (.greaterThan, 3, 5)
        case .duration: (test, low, high) = (.lessThan, 4 * 60, 8 * 60)
        case .bpm: (test, low, high) = (.between, 120, 140)
        case .bitRate: (test, low, high) = (.greaterThan, 256, 320)
        case .sampleRate: (test, low, high) = (.greaterThan, 48_000, 96_000)
        case .track, .disc: (low, high) = (1, 2)
        case .kind: (test, text) = (.equals, "FLAC")
        case .added: (low, days) = (30, .days)
        case .lastPlayed: (test, low, days) = (.notInLast, 3, .months)
        default: break
        }
        from = Calendar.current.startOfDay(for: from.addingTimeInterval(-30 * 24 * 60 * 60))
    }

    /// What was typed stays with a field that takes the same.
    mutating func change(to field: DulcetSmartField) {
        guard field != self.field else { return }
        if field.value == .text, self.field.value == .text { return self.field = field }
        let id = id
        self = Self(field)
        self.id = id
    }

    /// Nil while it says nothing yet.
    fileprivate func json(in zone: TimeZone) -> [String: Any]? {
        if let kept { return (try? JSONSerialization.jsonObject(with: Data(kept.utf8))) as? [String: Any] }
        var json: [String: Any] = ["field": field.rawValue, "operator": test.rawValue]
        switch field.value {
        case .text, .playlist:
            let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !text.isEmpty else { return nil }
            json["value"] = String(text.prefix(500))
        case .flag:
            json["operator"] = DulcetSmartTest.equals.rawValue
            json["value"] = test == .equals
        case .number, .time, .stars:
            json["value"] = low
            if test == .between { json["to"] = high }
        case .day where test == .inLast || test == .notInLast:
            json["value"] = min(max(low, 1), 10_000)
            json["unit"] = days.rawValue
        case .day:
            let style = Date.ISO8601FormatStyle(timeZone: zone).year().month().day()
            json["value"] = from.formatted(style)
            if test == .between { json["to"] = to.formatted(style) }
        }
        return json
    }

    fileprivate init(json: [String: Any], in zone: TimeZone) {
        if let rule = Self(known: json, in: zone) { self = rule; return }
        self.init(.title)
        kept = (try? JSONSerialization.data(withJSONObject: json, options: .sortedKeys)).map { String(decoding: $0, as: UTF8.self) }
    }

    private init?(known json: [String: Any], in zone: TimeZone) {
        guard let field = (json["field"] as? String).flatMap(DulcetSmartField.init),
              let test = (json["operator"] as? String).flatMap(DulcetSmartTest.init), field.tests.contains(test) else { return nil }
        self.init(field)
        self.test = test
        let value = json["value"]
        switch field.value {
        case .text, .playlist:
            guard let text = value as? String, !text.isEmpty else { return nil }
            self.text = text
        case .flag:
            guard let isOn = value as? Bool else { return nil }
            self.test = isOn ? .equals : .differs
        case .number, .time, .stars:
            guard let low = value as? Int else { return nil }
            self.low = low
            high = json["to"] as? Int ?? max(low, high)
        case .day where test == .inLast || test == .notInLast:
            guard let low = value as? Int, let days = (json["unit"] as? String).flatMap(DulcetSmartDays.init) else { return nil }
            (self.low, self.days) = (low, days)
        case .day:
            let style = Date.ISO8601FormatStyle(timeZone: zone).year().month().day()
            guard let from = (value as? String).flatMap({ try? Date($0, strategy: style) }) else { return nil }
            self.from = from
            to = (json["to"] as? String).flatMap { try? Date($0, strategy: style) } ?? to
        }
    }

    /// What a row says of a rule it can only take away.
    var keptTitle: String {
        guard let kept, let json = (try? JSONSerialization.jsonObject(with: Data(kept.utf8))) as? [String: Any] else { return "" }
        guard let rules = json["rules"] as? [Any] else {
            let name = json["field"] as? String ?? ""
            return DulcetSmartField(rawValue: name)?.title ?? name
        }
        return DulcetStrings.smartGroup(isAny: json["match"] as? String == "any", rules.count)
    }
}

enum DulcetSmartAmount: String, Sendable, CaseIterable { case songs, minutes, hours, megabytes, gigabytes }

/// What the songs of a limited one are chosen by, in the order of Music's menu.
enum DulcetSmartOrder: String, Sendable, CaseIterable {
    case random, album, artist, genre, title, highestRating, lowestRating
    case mostRecentlyPlayed, leastRecentlyPlayed, mostPlayed, leastPlayed, mostRecentlyAdded, leastRecentlyAdded, mostPopular
}

struct DulcetSmartRules: Sendable {
    var isFromServer = false
    var matchesAny = false
    var rules: [DulcetSmartRule] = []
    var isLimited = false
    var limit = 25
    var amount = DulcetSmartAmount.songs
    var order = DulcetSmartOrder.random
    /// Off, the songs are chosen once.
    var isLive = true
    /// Where days begin and end.
    private var zone = TimeZone.current

    init(_ rules: [DulcetSmartRule] = [], limit: Int? = nil, by order: DulcetSmartOrder = .random) {
        self.rules = rules
        self.order = order
        if let limit { (isLimited, self.limit) = (true, limit) }
    }

    /// As the server keeps them.
    init?(text: String) {
        guard let json = (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] else { return nil }
        isFromServer = json["from"] as? String == "server"
        matchesAny = json["match"] as? String == "any"
        isLive = json["live"] as? Bool ?? true
        let zone = TimeZone(identifier: json["zone"] as? String ?? "UTC") ?? .current
        self.zone = zone
        rules = (json["rules"] as? [[String: Any]] ?? []).map { DulcetSmartRule(json: $0, in: zone) }
        if let limit = json["limit"] as? [String: Any] {
            isLimited = true
            self.limit = limit["count"] as? Int ?? self.limit
            amount = (limit["unit"] as? String).flatMap(DulcetSmartAmount.init) ?? .songs
            order = (limit["by"] as? String).flatMap(DulcetSmartOrder.init) ?? .random
        }
    }

    /// For the server. Nil while they choose nothing.
    var text: String? {
        let rules = rules.compactMap { $0.json(in: zone) }
        guard !rules.isEmpty || isLimited else { return nil }
        var json: [String: Any] = ["from": isFromServer ? "server" : "library", "match": matchesAny ? "any" : "all",
                                   "rules": rules, "live": isLive, "zone": zone.identifier]
        if isLimited { json["limit"] = ["count": min(max(limit, 1), 1_000_000), "unit": amount.rawValue, "by": order.rawValue] as [String: Any] }
        return (try? JSONSerialization.data(withJSONObject: json, options: .sortedKeys)).map { String(decoding: $0, as: UTF8.self) }
    }

    /// What a playlist by these is called until it is given a name: "90s Rock", "Radiohead", "Recently Added".
    var suggestedName: String {
        let shown = rules.filter { $0.kept == nil }
        let words = shown.filter { $0.field.value == .text && [.contains, .equals, .startsWith].contains($0.test) }
            .map { $0.text.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }.prefix(2).joined(separator: ", ")
        let years = shown.first { $0.field == .year }.flatMap { DulcetStrings.smartYears($0) }
        if let years { return words.isEmpty ? DulcetStrings.smartYearsMusic(years) : "\(years) \(words)" }
        if !words.isEmpty { return words }
        return shown.lazy.compactMap { DulcetStrings.smartName($0) }.first ?? (shown.isEmpty && isLimited ? DulcetStrings.smartName(order) : nil)
            ?? DulcetStrings.smartPlaylist
    }
}

/// What a new one can start from.
struct DulcetSmartStart: Identifiable {
    let name: String
    let rules: DulcetSmartRules
    var id: String { name }

    static let all: [Self] = {
        func rule(_ field: DulcetSmartField, _ set: (inout DulcetSmartRule) -> Void = { _ in }) -> DulcetSmartRule {
            var rule = DulcetSmartRule(field)
            set(&rule)
            return rule
        }
        return [
            Self(name: DulcetStrings.smartRecentlyAdded, rules: .init(limit: 100, by: .mostRecentlyAdded)),
            Self(name: DulcetStrings.smartMostPlayed(25), rules: .init([rule(.plays) { $0.low = 0 }], limit: 25, by: .mostPlayed)),
            Self(name: DulcetStrings.smartFavorites, rules: .init([rule(.favorite)])),
            Self(name: DulcetStrings.smartNotLately, rules: .init([rule(.plays) { $0.low = 2 }, rule(.lastPlayed)])),
            Self(name: DulcetStrings.smartNeverPlayed, rules: .init([rule(.plays) { ($0.test, $0.low) = (.equals, 0) }], limit: 100)),
            Self(name: DulcetStrings.smartYearsMusic("90s"), rules: .init([rule(.year)])),
            Self(name: DulcetStrings.smartAtmos, rules: .init([rule(.atmos)])),
        ]
    }()
}

/// What rules choose now.
public struct DulcetSmartPreview: Sendable, Hashable {
    public let songs: Int
    public let duration: Duration
    /// As the picture of a playlist with these songs shows them.
    public let covers: [DulcetArtwork]

    /// `covers` are cover art ids.
    public init(songs: Int, seconds: Int, covers: [String], serverID: String) {
        self.songs = songs
        duration = .seconds(seconds)
        self.covers = covers.map { DulcetArtwork.derived(seed: $0, serverID: serverID, artworkKey: $0) }
    }
}

public struct DulcetSmartFailure: Error, Sendable, Hashable {
    public let kind: DulcetReaderErrorKind
    public init(kind: DulcetReaderErrorKind) { self.kind = kind }
}

/// What a reader offers for playlists with rules; the app target adapts the core's client to it. Rules are the server's JSON.
@MainActor
public protocol DulcetSmartPlaylistKeeping: AnyObject {
    func offersSmartPlaylists() async -> Bool
    func smartRules(of playlistID: String) async -> Result<String, DulcetSmartFailure>
    /// In place of what `playlistID` holds, where it is for one there is.
    func previewSmartPlaylist(_ rules: String, of playlistID: String?) async -> Result<DulcetSmartPreview, DulcetSmartFailure>
    /// The new one's id. The same `key` makes one, however often it is sent.
    func createSmartPlaylist(_ key: String, named name: String, rules: String) async -> Result<String, DulcetSmartFailure>
    func changeSmartPlaylist(_ playlistID: String, rules: String) async -> Result<String, DulcetSmartFailure>
}

@MainActor
@Observable
public final class DulcetSmartPlaylists {
    @ObservationIgnored let keeping: any DulcetSmartPlaylistKeeping
    /// Whether the server keeps playlists to rules, as it last said.
    private(set) var isOffered = false

    init(keeping: any DulcetSmartPlaylistKeeping) {
        self.keeping = keeping
        look()
    }

    /// Asked again on every connection: the server may be another version by then.
    func look() {
        Task { [weak self, keeping] in
            let isOffered = await keeping.offersSmartPlaylists()
            if let self, self.isOffered != isOffered { self.isOffered = isOffered }
        }
    }
}

extension DulcetStrings {
    static let smartPlaylist = dynamicText("smart.playlist", fallback: "Smart Playlist")
    static let smartNew = dynamicText("smart.new", fallback: "New Smart Playlist")
    static let smartNewEllipsis = dynamicText("smart.new.ellipsis", fallback: "New Smart Playlist\u{2026}")
    static let smartEdit = dynamicText("smart.edit", fallback: "Edit Rules")
    static let smartEditEllipsis = dynamicText("smart.edit.ellipsis", fallback: "Edit Rules\u{2026}")
    static let smartFrom = dynamicText("smart.from", fallback: "Songs From")
    static let smartMatch = dynamicText("smart.match", fallback: "Match")
    static let smartMatchAll = dynamicText("smart.match.all", fallback: "All Rules")
    static let smartMatchAny = dynamicText("smart.match.any", fallback: "Any Rule")
    static let smartAdd = dynamicText("smart.add", fallback: "Add Rule")
    static let smartRemove = dynamicText("smart.remove", fallback: "Remove Rule")
    static let smartMore = dynamicText("smart.more", fallback: "More")
    static let smartLimit = dynamicText("smart.limit", fallback: "Limit")
    static let smartLimitTo = dynamicText("smart.limit.to", fallback: "Up To")
    static let smartSelectedBy = dynamicText("smart.limit.by", fallback: "Selected By")
    static let smartLive = dynamicText("smart.live", fallback: "Live Updating")
    static let smartNoSongs = dynamicText("smart.songs.none", fallback: "No songs")
    static let smartValue = dynamicText("smart.value", fallback: "Value")
    static let smartTo = dynamicText("smart.value.to", fallback: "to")
    static let smartChoosePlaylist = dynamicText("smart.value.playlist", fallback: "Choose")

    static let smartRecentlyAdded = dynamicText("smart.name.recentlyAdded", fallback: "Recently Added")
    static let smartFavorites = dynamicText("smart.name.favorites", fallback: "Favorites")
    static let smartNotLately = dynamicText("smart.name.notLately", fallback: "Not Played Lately")
    static let smartNeverPlayed = dynamicText("smart.name.neverPlayed", fallback: "Never Played")
    static let smartAtmos = dynamicText("smart.name.atmos", fallback: "Dolby Atmos")
    static func smartMostPlayed(_ count: Int) -> String { dynamicFormatted("smart.name.top", fallback: "Top %lld Most Played", count) }
    static func smartYearsMusic(_ years: String) -> String { dynamicFormatted("smart.name.years", fallback: "%@ Music", years) }
    static func smartGroup(isAny: Bool, _ count: Int) -> String {
        isAny ? dynamicFormatted("smart.group.any", fallback: "Any of %lld rules", count) : dynamicFormatted("smart.group.all", fallback: "All of %lld rules", count)
    }

    /// "90s", "2010s", "1994" or "1990–1994".
    fileprivate static func smartYears(_ rule: DulcetSmartRule) -> String? {
        switch rule.test {
        case .equals: String(rule.low)
        case .between where rule.high == rule.low + 9 && rule.low % 10 == 0:
            (1920 ..< 2000).contains(rule.low) ? "\(rule.low % 100)s" : "\(rule.low)s"
        case .between: "\(min(rule.low, rule.high))\u{2013}\(max(rule.low, rule.high))"
        default: nil
        }
    }

    fileprivate static func smartName(_ rule: DulcetSmartRule) -> String? {
        switch (rule.field, rule.test) {
        case (.favorite, .equals): smartFavorites
        case (.atmos, .equals), (.lossless, .equals): rule.field.title
        case (.added, .inLast), (.added, .after): smartRecentlyAdded
        case (.lastPlayed, .notInLast): smartNotLately
        case (.lastPlayed, .inLast): dynamicText("smart.name.recentlyPlayed", fallback: "Recently Played")
        case (.plays, .greaterThan): dynamicText("smart.name.mostPlayed", fallback: "Most Played")
        case (.plays, .equals) where rule.low == 0: smartNeverPlayed
        case (.rating, .greaterThan): dynamicText("smart.name.topRated", fallback: "Top Rated")
        default: nil
        }
    }

    fileprivate static func smartName(_ order: DulcetSmartOrder) -> String? {
        switch order {
        case .mostRecentlyAdded: smartRecentlyAdded
        case .mostPlayed: dynamicText("smart.name.mostPlayed", fallback: "Most Played")
        case .mostRecentlyPlayed: dynamicText("smart.name.recentlyPlayed", fallback: "Recently Played")
        default: nil
        }
    }
}

extension DulcetSmartField {
    var title: String {
        switch self {
        case .artist: DulcetStrings.dynamicText("smart.field.artist", fallback: "Artist")
        case .genre: DulcetStrings.dynamicText("smart.field.genre", fallback: "Genre")
        case .year: DulcetStrings.dynamicText("smart.field.year", fallback: "Year")
        case .favorite: DulcetStrings.dynamicText("smart.field.favorite", fallback: "Favorite")
        case .plays: DulcetStrings.dynamicText("smart.field.plays", fallback: "Plays")
        case .lastPlayed: DulcetStrings.dynamicText("smart.field.lastPlayed", fallback: "Last Played")
        case .added: DulcetStrings.dynamicText("smart.field.added", fallback: "Date Added")
        case .rating: DulcetStrings.dynamicText("smart.field.rating", fallback: "Rating")
        case .playlist: DulcetStrings.dynamicText("smart.field.playlist", fallback: "Playlist")
        case .title: DulcetStrings.dynamicText("smart.field.title", fallback: "Title")
        case .album: DulcetStrings.dynamicText("smart.field.album", fallback: "Album")
        case .albumArtist: DulcetStrings.dynamicText("smart.field.albumArtist", fallback: "Album Artist")
        case .composer: DulcetStrings.dynamicText("smart.field.composer", fallback: "Composer")
        case .duration: DulcetStrings.dynamicText("smart.field.duration", fallback: "Time")
        case .atmos: DulcetStrings.dynamicText("smart.field.atmos", fallback: "Dolby Atmos")
        case .lossless: DulcetStrings.dynamicText("smart.field.lossless", fallback: "Lossless")
        case .kind: DulcetStrings.dynamicText("smart.field.kind", fallback: "Kind")
        case .bitRate: DulcetStrings.dynamicText("smart.field.bitRate", fallback: "Bit Rate")
        case .sampleRate: DulcetStrings.dynamicText("smart.field.sampleRate", fallback: "Sample Rate")
        case .bpm: DulcetStrings.dynamicText("smart.field.bpm", fallback: "BPM")
        case .compilation: DulcetStrings.dynamicText("smart.field.compilation", fallback: "Compilation")
        case .track: DulcetStrings.dynamicText("smart.field.track", fallback: "Track Number")
        case .disc: DulcetStrings.dynamicText("smart.field.disc", fallback: "Disc Number")
        case .comment: DulcetStrings.dynamicText("smart.field.comment", fallback: "Comments")
        }
    }

    /// What its number counts, after the number.
    var unit: String? {
        switch self {
        case .bitRate: "kbps"
        case .sampleRate: "Hz"
        default: nil
        }
    }

    /// In the words of Music's editor.
    func title(of test: DulcetSmartTest) -> String {
        switch test {
        case .equals where value == .flag: DulcetStrings.dynamicText("smart.test.true", fallback: "is true")
        case .differs where value == .flag: DulcetStrings.dynamicText("smart.test.false", fallback: "is false")
        case .contains: DulcetStrings.dynamicText("smart.test.contains", fallback: "contains")
        case .notContains: DulcetStrings.dynamicText("smart.test.notContains", fallback: "does not contain")
        case .equals: DulcetStrings.dynamicText("smart.test.is", fallback: "is")
        case .differs: DulcetStrings.dynamicText("smart.test.isNot", fallback: "is not")
        case .startsWith: DulcetStrings.dynamicText("smart.test.startsWith", fallback: "begins with")
        case .endsWith: DulcetStrings.dynamicText("smart.test.endsWith", fallback: "ends with")
        case .greaterThan: DulcetStrings.dynamicText("smart.test.greaterThan", fallback: "is greater than")
        case .lessThan: DulcetStrings.dynamicText("smart.test.lessThan", fallback: "is less than")
        case .between: DulcetStrings.dynamicText("smart.test.between", fallback: "is in the range")
        case .after: DulcetStrings.dynamicText("smart.test.after", fallback: "is after")
        case .before: DulcetStrings.dynamicText("smart.test.before", fallback: "is before")
        case .inLast: DulcetStrings.dynamicText("smart.test.inLast", fallback: "is in the last")
        case .notInLast: DulcetStrings.dynamicText("smart.test.notInLast", fallback: "is not in the last")
        }
    }
}

extension DulcetSmartDays {
    var title: String {
        switch self {
        case .days: DulcetStrings.dynamicText("smart.unit.days", fallback: "days")
        case .weeks: DulcetStrings.dynamicText("smart.unit.weeks", fallback: "weeks")
        case .months: DulcetStrings.dynamicText("smart.unit.months", fallback: "months")
        }
    }
}

extension DulcetSmartAmount {
    var title: String {
        switch self {
        case .songs: DulcetStrings.dynamicText("smart.unit.songs", fallback: "songs")
        case .minutes: DulcetStrings.dynamicText("smart.unit.minutes", fallback: "minutes")
        case .hours: DulcetStrings.dynamicText("smart.unit.hours", fallback: "hours")
        case .megabytes: DulcetStrings.dynamicText("smart.unit.megabytes", fallback: "MB")
        case .gigabytes: DulcetStrings.dynamicText("smart.unit.gigabytes", fallback: "GB")
        }
    }
}

extension DulcetSmartOrder {
    var title: String {
        switch self {
        case .random: DulcetStrings.dynamicText("smart.order.random", fallback: "Random")
        case .album: DulcetStrings.dynamicText("smart.order.album", fallback: "Album")
        case .artist: DulcetStrings.dynamicText("smart.order.artist", fallback: "Artist")
        case .genre: DulcetStrings.dynamicText("smart.order.genre", fallback: "Genre")
        case .title: DulcetStrings.dynamicText("smart.order.title", fallback: "Title")
        case .highestRating: DulcetStrings.dynamicText("smart.order.highestRating", fallback: "Highest Rating")
        case .lowestRating: DulcetStrings.dynamicText("smart.order.lowestRating", fallback: "Lowest Rating")
        case .mostRecentlyPlayed: DulcetStrings.dynamicText("smart.order.mostRecentlyPlayed", fallback: "Most Recently Played")
        case .leastRecentlyPlayed: DulcetStrings.dynamicText("smart.order.leastRecentlyPlayed", fallback: "Least Recently Played")
        case .mostPlayed: DulcetStrings.dynamicText("smart.order.mostPlayed", fallback: "Most Often Played")
        case .leastPlayed: DulcetStrings.dynamicText("smart.order.leastPlayed", fallback: "Least Often Played")
        case .mostRecentlyAdded: DulcetStrings.dynamicText("smart.order.mostRecentlyAdded", fallback: "Most Recently Added")
        case .leastRecentlyAdded: DulcetStrings.dynamicText("smart.order.leastRecentlyAdded", fallback: "Least Recently Added")
        case .mostPopular: DulcetStrings.dynamicText("smart.order.mostPopular", fallback: "Most Popular")
        }
    }
}
