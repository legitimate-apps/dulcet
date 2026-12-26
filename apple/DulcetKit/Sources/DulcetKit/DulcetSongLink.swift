import Foundation

/// A song somebody sends to somebody else, as a web address that opens Dulcet:
/// `https://getdulcet.com/song/#v=1&t=Title&a=Artist&l=Album&d=215&i=id&m=recording`.
///
/// Everything about the song is after the `#`, which a browser never sends to the website. There is no
/// server address in it. The receiver's own server is asked for the id, and the answer counts only when title
/// and artist agree; otherwise the song is looked for by name (`DulcetListenMatch`).
///
/// A link comes from outside. Reading one never plays, adds or contacts anything, and its texts are cut to
/// length and freed of characters that could make them read as something else.
public struct DulcetSongLink: Equatable, Hashable, Sendable {
    public enum Kind: String, Sendable { case song, album, playlist }
    public let kind: Kind
    public let collectionID: String?
    public let year: Int?
    public let songCount: Int?
    public let owner: String?
    public let releaseGroupID: String?
    public let title: String
    public let artists: [String]
    public let album: String?
    public let seconds: Int?
    /// The song's id on the sender's server.
    public let songID: String?
    /// The MusicBrainz id of the recording.
    public let recordingID: String?

    static let host = "getdulcet.com"
    /// The button on the web page opens `dulcet://song/#...`, because a tap there doesn't open an app through a
    /// web address of the same site. The development app has a scheme of its own, so the two never swap songs.
    static let appSchemes = ["dulcet", "dulcet-dev"]
    /// Whether this app has the development app's scheme, by its own Info.plist.
    private static let isDevelopmentApp = (Bundle.main.object(forInfoDictionaryKey: "CFBundleURLTypes") as? [[String: Any]] ?? [])
        .contains { ($0["CFBundleURLSchemes"] as? [String])?.contains("dulcet-dev") == true }
    static let longestText = 200
    static let mostArtists = 5
    static let longestLink = 8_000

    public init?(title: String, artists: [String], album: String? = nil, seconds: Int? = nil,
                 songID: String? = nil, recordingID: String? = nil, kind: Kind = .song,
                 collectionID: String? = nil, year: Int? = nil, songCount: Int? = nil,
                 owner: String? = nil, releaseGroupID: String? = nil) {
        self.kind = kind
        if kind == .song {
            self.collectionID = nil
        } else {
            guard let collectionID, !collectionID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  collectionID.count <= Self.longestText, collectionID.rangeOfCharacter(from: .controlCharacters) == nil else { return nil }
            self.collectionID = collectionID
        }
        self.year = kind == .album ? year.flatMap { (1...9999).contains($0) ? $0 : nil } : nil
        self.songCount = kind == .song ? nil : songCount.flatMap { (0...Int(Int32.max)).contains($0) ? $0 : nil }
        self.owner = kind == .playlist ? owner.flatMap(Self.shown) : nil
        self.releaseGroupID = kind == .album ? releaseGroupID.flatMap(UUID.init(uuidString:))?.uuidString.lowercased() : nil
        guard let title = Self.shown(title) else { return nil }
        self.title = title
        self.artists = kind == .playlist ? [] : Array(artists.compactMap(Self.shown).prefix(Self.mostArtists))
        guard kind == .song else {
            self.album = nil
            self.seconds = nil
            self.songID = nil
            self.recordingID = nil
            return
        }
        self.album = album.flatMap(Self.shown)
        self.seconds = seconds.flatMap { (1...86_400).contains($0) ? $0 : nil }
        // An id cut short would be another id.
        self.songID = songID.flatMap { !$0.isEmpty && $0.count <= Self.longestText ? $0 : nil }
        self.recordingID = recordingID.flatMap(UUID.init(uuidString:))?.uuidString.lowercased()
    }

    public init?(_ track: DulcetTrack) {
        self.init(title: track.title, artists: track.artistNames, album: track.albumTitle,
                  seconds: track.duration.map { Int(($0 / .seconds(1)).rounded()) }, songID: track.id.rawID)
    }

    /// Nil for every address that is not a song link, one from a newer version of Dulcet included.
    public init?(url: URL) {
        guard url.absoluteString.utf8.count <= Self.longestLink,
              let address = URLComponents(url: url, resolvingAgainstBaseURL: false),
              address.port == nil, address.user == nil, Self.isSong(address),
              let fragment = address.percentEncodedFragment else { return nil }
        var values: [String: [String]] = [:]
        for pair in fragment.split(separator: "&") {
            let parts = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard parts.count == 2, let value = String(parts[1]).removingPercentEncoding else { continue }
            values[String(parts[0]), default: []].append(value)
        }
        guard let title = values["t"]?.first else { return nil }
        if values["v"]?.first == "2" {
            guard let kind = values["k"]?.first.flatMap(Kind.init(rawValue:)), kind != .song else { return nil }
            self.init(title: title, artists: values["a"] ?? [], kind: kind, collectionID: values["i"]?.first,
                      year: values["y"]?.first.flatMap { Int($0) }, songCount: values["n"]?.first.flatMap { Int($0) },
                      owner: values["o"]?.first, releaseGroupID: values["m"]?.first)
            return
        }
        guard values["v"]?.first == "1" else { return nil }
        self.init(title: title, artists: values["a"] ?? [], album: values["l"]?.first,
                  seconds: values["d"]?.first.flatMap { Int($0) }, songID: values["i"]?.first,
                  recordingID: values["m"]?.first)
    }

    private static func isSong(_ address: URLComponents) -> Bool {
        let scheme = address.scheme?.lowercased() ?? "", host = address.host?.lowercased()
        if appSchemes.contains(scheme) { return host == "song" && ["", "/"].contains(address.path) }
        return scheme == "https" && host == Self.host && ["/song", "/song/"].contains(address.path)
    }

    public var url: URL { url(fromDevelopmentApp: Self.isDevelopmentApp) }

    /// The development app says so in its links, so that the web page's button opens that one. Reading a link ignores it.
    func url(fromDevelopmentApp: Bool) -> URL {
        var values = kind == .song ? [("v", "1")] : [("v", "2"), ("k", kind.rawValue)]
        values.append(("t", title))
        values += artists.map { ("a", $0) }
        if let owner { values.append(("o", owner)) }
        if let year { values.append(("y", String(year))) }
        if let songCount { values.append(("n", String(songCount))) }
        if let collectionID { values.append(("i", collectionID)) }
        if let releaseGroupID { values.append(("m", releaseGroupID)) }
        if let album { values.append(("l", album)) }
        if let seconds { values.append(("d", String(seconds))) }
        if let songID { values.append(("i", songID)) }
        if let recordingID { values.append(("m", recordingID)) }
        if fromDevelopmentApp { values.append(("x", "dev")) }
        var address = URLComponents()
        address.scheme = "https"
        address.host = Self.host
        address.path = "/song/"
        address.percentEncodedFragment = values.map { "\($0.0)=\(Self.encoded($0.1))" }.joined(separator: "&")
        return address.url!
    }

    /// What `DulcetListenMatch` compares with the songs on this person's own server.
    var entry: DulcetListenEntry {
        DulcetListenEntry(id: "", title: title, artists: artists, album: album, seconds: seconds.map(Double.init),
                          songID: songID ?? "", serverToken: "")
    }

    /// Letters, digits and four signs stay; the web page reads a `+` as a space, so it is written out too.
    private static func encoded(_ text: String) -> String {
        text.addingPercentEncoding(withAllowedCharacters: unreserved)!
    }

    private static let unreserved = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~")

    /// One line without control characters or signs that turn the direction of writing; nil when nothing is left.
    private static func shown(_ text: String) -> String? {
        var kept = String.UnicodeScalarView()
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0x202A...0x202E, 0x2066...0x2069, 0x200E, 0x200F, 0x061C: continue
            default: kept.append([.control, .lineSeparator, .paragraphSeparator].contains(scalar.properties.generalCategory) ? " " : scalar)
            }
        }
        let line = String(kept).split(whereSeparator: \.isWhitespace).joined(separator: " ")
        return line.isEmpty ? nil : String(line.prefix(longestText))
    }
}
