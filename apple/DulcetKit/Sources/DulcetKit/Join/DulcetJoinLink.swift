#if os(macOS) || os(iOS) || os(tvOS)
import Foundation
import Network

/// What a link can open besides a song: a new device's code, the server that somebody has just set up, or Streaming Services.
///
/// A link comes from outside, so opening one signs nobody in and hands nothing over: a code leads to "Let … in?", as after the app's own
/// scan and only at home, and an address no further than the sign-in form.
enum DulcetJoinLink: Equatable, Sendable {
    /// `https://getdulcet.com/join/#q1.…`, the square on a new device's screen as the phone's own camera reads it. Nil when it holds no
    /// code; then the person scans it here.
    case newDevice(String?)
    /// `dulcet://server/#u=…`, from the first page of a server.
    case server(String)
    /// `dulcet://services/#s=…`, the square on a television: Streaming Services of the server with this instance, if it is the one that is
    /// open here. Nil when it names none.
    case services(String?, person: String? = nil, personName: String? = nil)

    init?(url: URL) {
        guard url.absoluteString.utf8.count <= 600, let link = URLComponents(url: url, resolvingAgainstBaseURL: false),
              link.port == nil, link.user == nil, link.query == nil, let host = link.host?.lowercased() else { return nil }
        let isApp = DulcetSongLink.appSchemes.contains(link.scheme?.lowercased() ?? ""), rest = link.percentEncodedFragment ?? ""
        switch (isApp ? host : link.scheme?.lowercased() == "https" && host == DulcetSongLink.host ? link.path : nil, link.path) {
        case ("join", ""), ("join", "/"), ("/join", _), ("/join/", _):
            self = .newDevice(rest.isEmpty ? nil : "https://getdulcet.com/join/#" + rest)
        case ("server", ""), ("server", "/"):
            guard rest.hasPrefix("u="), let address = rest.dropFirst(2).removingPercentEncoding.flatMap(Self.address) else { return nil }
            self = .server(address)
        case ("services", ""), ("services", "/"), ("/services", _), ("/services/", _):
            let parts = rest.split(separator: "&", omittingEmptySubsequences: false)
            let instance = parts[0].dropFirst(2)
            guard parts[0].hasPrefix("s="), !instance.isEmpty,
                  instance.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || "-_.".contains($0)) }) else {
                self = .services(nil)
                return
            }
            if parts.count == 1 { self = .services(String(instance)); return }
            guard parts.count <= 3, parts[1].hasPrefix("person="),
                  let person = parts[1].dropFirst("person=".count).removingPercentEncoding, !person.isEmpty,
                  parts.count == 2 || parts[2].hasPrefix("personName=") else { return nil }
            let name = parts.count == 3 ? parts[2].dropFirst("personName=".count).removingPercentEncoding : nil
            self = .services(String(instance), person: person, personName: name)
        default: return nil
        }
    }

    /// The way it would be typed: without "http://" the app looks for an encrypted connection first, and asks before it goes on without.
    private static func address(_ text: String) -> String? {
        guard text.count <= 200, text.allSatisfy({ $0.isASCII && !$0.isWhitespace }), let parts = URLComponents(string: text), parts.host?.isEmpty == false,
              parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil else { return nil }
        let bare = String(text.hasSuffix("/") ? text.dropLast() : text[...])
        switch parts.scheme {
        case "http": return String(bare.dropFirst("http://".count))
        case "https": return bare
        default: return nil
        }
    }

    /// Only somebody at home can be there: a private address, or a name that only a home network knows.
    static func isAtHome(_ address: String) -> Bool {
        guard let host = host(address) else { return false }
        if let v4 = IPv4Address(host) { return JoinConnection.atHome(.ipv4(v4)) }
        if let v6 = IPv6Address(host) { return JoinConnection.atHome(.ipv6(v6)) }
        return !host.contains(".") || [".local", ".lan", ".home", ".home.arpa", ".internal"].contains(where: host.hasSuffix)
    }
    static func isSame(_ one: String, _ other: String) -> Bool {
        func bare(_ text: String) -> String { text.replacing(/^https?:\/\//, with: "").replacing(/\/$/, with: "").lowercased() }
        return bare(one) == bare(other)
    }
    private static func host(_ address: String) -> String? {
        URLComponents(string: address.contains("://") ? address : "http://" + address)?.host?.lowercased().trimmingCharacters(in: ["[", "]"])
    }
}
#endif
