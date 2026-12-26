import Foundation
import CFNetwork
import Network
import OSLog
import Security

/// Media sessions require the terminating HTTP chunk. Some system URL loading implementations
/// report success when the peer closes between chunks, so decoded EOF alone is insufficient.
public enum DulcetMediaTransport {
    public static func requireCompleteHTTPBodies(in configuration: URLSessionConfiguration) {
        let defaults = URLSessionConfiguration.ephemeral.protocolClasses ?? []
        let custom = (configuration.protocolClasses ?? []).filter { candidate in
            candidate != DulcetStrictMediaURLProtocol.self && !defaults.contains { $0 == candidate }
        }
        let explicitProxy = configuration.connectionProxyDictionary.map { settings in
            ["HTTPEnable", "HTTPSEnable", "SOCKSEnable", "ProxyAutoConfigEnable", "ProxyAutoDiscoveryEnable"]
                .contains { (settings[$0] as? NSNumber)?.boolValue == true }
        } ?? false
        let transport: AnyClass = explicitProxy ? DulcetUnsupportedMediaProxyProtocol.self : DulcetStrictMediaURLProtocol.self
        configuration.protocolClasses = custom + [transport] + defaults
    }
}

private final class DulcetUnsupportedMediaProxyProtocol: URLProtocol, @unchecked Sendable {
    override class func canInit(with request: URLRequest) -> Bool {
        ["http", "https"].contains(request.url?.scheme?.lowercased() ?? "")
    }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() { client?.urlProtocol(self, didFailWithError: URLError(.cannotConnectToHost)) }
    override func stopLoading() {}
}

/// A connection that may carry one piece of a song after another. A new one costs up to three round trips
/// before the first byte, and a FLAC's start takes several pieces. It is kept only after an answer that was
/// the piece asked for, or its beginning, and ended by its own length. Anything it says while nobody asks
/// ends it, and what comes later than that is taken for an answer only if it is the next piece.
/// Everything here runs on ``DulcetStrictMediaURLProtocol/queue``.
private final class MediaConnection: @unchecked Sendable {
    struct Key: Hashable {
        let scheme, host, hostHeader: String
        let port: UInt16
        let cellular, expensive, constrained: Bool
    }
    typealias Reader = (Data?, _ eof: Bool, NWError?) -> Void
    /// Dulcet Server and Navidrome wait longer. Where a server doesn't, the next piece opens a new one.
    private static let idleSeconds = 15.0
    /// How long a server that is slow to answer on any connection gets new ones only: on a kept one its silence
    /// can't be told from a dead one's, and every piece would be asked for twice.
    private static let restSeconds = 300.0
    nonisolated(unsafe) private static var resting: [Key: Date] = [:]
    private static let keptPerServer = 2
    nonisolated(unsafe) private static var kept: [MediaConnection] = []

    let key: Key
    let socket: NWConnection
    private var reader: Reader?
    private var isReading = false
    private var keptAt = Date.distantPast
    /// From the last question to its answer's first bytes.
    var wait: TimeInterval = 1
    /// The network went away under it, or a better one came: it finishes its piece and gets no other.
    private var isOutdated = false

    init(_ socket: NWConnection, key: Key) {
        (self.socket, self.key) = (socket, key)
        socket.viabilityUpdateHandler = { [weak self] viable in if !viable { self?.outdate() } }
        socket.betterPathUpdateHandler = { [weak self] better in if better { self?.outdate() } }
    }

    private func outdate() {
        isOutdated = true
        dropIfKept()
    }

    /// The server answers slowly.
    static func rest(_ key: Key) { resting[key] = Date() }

    /// One kept connection turned out dead, so the others to that server are as old or older.
    static func distrust(_ key: Key) {
        while let other = kept.first(where: { $0.key == key }) { other.dropIfKept() }
    }

    static func take(_ key: Key) -> MediaConnection? {
        if let since = resting[key] {
            guard abs(Date().timeIntervalSince(since)) > restSeconds else { return nil }
            resting[key] = nil
        }
        guard let index = kept.lastIndex(where: { $0.key == key }) else { return nil }
        let connection = kept.remove(at: index)
        // The clock goes on while the app is suspended, the timer below doesn't.
        let idle = Date().timeIntervalSince(connection.keptAt)
        if idle >= 0, idle < idleSeconds, connection.socket.state == .ready { return connection }
        connection.close()
        return take(key)
    }

    func keep() {
        guard !isOutdated else { close(); return }
        reader = nil
        // A piece that was under way when the app was suspended completes as it wakes, so its connection counts as new
        // however long the app slept. If that one is dead, the song's next piece waits out one silent read.
        keptAt = Date()
        socket.stateUpdateHandler = { [weak self] state in if state != .ready { self?.dropIfKept() } }
        Self.kept.append(self)
        while Self.kept.count(where: { $0.key == key }) > Self.keptPerServer {
            Self.kept.first { $0.key == key }?.dropIfKept()
        }
        listen()
        let since = keptAt
        DulcetStrictMediaURLProtocol.queue.asyncAfter(deadline: .now() + Self.idleSeconds) { [weak self] in
            if let self, keptAt == since { dropIfKept() }
        }
    }

    /// One answer to one call. Bytes nobody asked for find no reader and end the connection.
    func read(_ reader: @escaping Reader) {
        self.reader = reader
        listen()
    }

    private func listen() {
        guard !isReading else { return }
        isReading = true
        socket.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, eof, error in
            guard let self else { return }
            isReading = false
            guard let reader else { dropIfKept(); return }
            self.reader = nil
            reader(data, eof, error)
        }
    }

    private func dropIfKept() {
        guard let index = Self.kept.firstIndex(where: { $0 === self }) else { return }
        Self.kept.remove(at: index)
        close()
    }

    func close() {
        reader = nil
        socket.stateUpdateHandler = nil
        socket.viabilityUpdateHandler = nil
        socket.betterPathUpdateHandler = nil
        socket.cancel()
    }
}

final class DulcetStrictMediaURLProtocol: URLProtocol, @unchecked Sendable {
    private static let log = Logger(subsystem: "com.legitimateapps.dulcet", category: "PlaybackResource")
    /// One for all: what a kept connection says and who asks on it next are always in one order.
    static let queue = DispatchQueue(label: "com.legitimateapps.dulcet.media-framing", qos: .userInitiated)
    var queue: DispatchQueue { Self.queue }
    private var connection: MediaConnection?
    /// This request went out on a kept connection and nothing of its answer was accepted yet.
    private var isTryingKept = false
    private var asked = Date.distantPast
    /// A kept connection stayed silent, and this request is out again on a new one.
    private var followsSilence = false
    private var withTakenPorts: [MediaConnection] = []
    private var timeout: DispatchWorkItem?
    private var timeoutGeneration = 0
    private var finished = false
    private var deliveredResponse = false
    private var parser = StrictMediaHTTPParser()

    override class func canInit(with request: URLRequest) -> Bool {
        ["http", "https"].contains(request.url?.scheme?.lowercased() ?? "")
    }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() { queue.async { self.start() } }
    override func stopLoading() { queue.async { self.finish(error: URLError(.cancelled)) } }

    private func start(onlyNew: Bool = false) {
        guard !finished else { return }
        let scheme = request.url?.scheme?.lowercased()
        guard let url = request.url, let urlHost = url.host,
              let rawPort = UInt16(exactly: url.port ?? (scheme == "https" ? 443 : 80)),
              let port = NWEndpoint.Port(rawValue: rawPort),
              request.httpMethod == nil || request.httpMethod == "GET" else {
            finish(error: URLError(.unsupportedURL)); return
        }
        let host = urlHost.hasPrefix("[") && urlHost.hasSuffix("]") ? String(urlHost.dropFirst().dropLast()) : urlHost
        // A direct socket must not silently bypass an operator's proxy policy. Proxy-backed
        // media requires a transport that can validate both the proxy and HTTP body framing.
        if let settings = CFNetworkCopySystemProxySettings()?.takeRetainedValue(),
           let proxies = CFNetworkCopyProxiesForURL(url as CFURL, settings).takeRetainedValue() as? [[String: Any]],
           let proxy = proxies.first, let type = proxy[kCFProxyTypeKey as String] as? String,
           type != kCFProxyTypeNone as String {
            finish(error: URLError(.cannotConnectToHost)); return
        }
        let authority = (host.contains(":") ? "[\(host)]" : host) + (url.port.map { ":\($0)" } ?? "")
        let hostHeader = request.value(forHTTPHeaderField: "Host") ?? authority
        guard let message = message(to: url, host: hostHeader) else { finish(error: URLError(.badURL)); return }
        let key = MediaConnection.Key(scheme: scheme ?? "", host: host.lowercased(), hostHeader: hostHeader.lowercased(), port: rawPort,
            cellular: request.allowsCellularAccess, expensive: request.allowsExpensiveNetworkAccess,
            constrained: request.allowsConstrainedNetworkAccess)
        if !onlyNew, piece != nil, let kept = MediaConnection.take(key) {
            connection = kept
            isTryingKept = true
            send(message, on: kept)
            return
        }
        let parameters: NWParameters
        if scheme == "https" {
            let tls = NWProtocolTLS.Options()
            sec_protocol_options_add_tls_application_protocol(tls.securityProtocolOptions, "http/1.1")
            parameters = NWParameters(tls: tls)
        } else { parameters = .tcp }
        parameters.prohibitExpensivePaths = !request.allowsExpensiveNetworkAccess
        parameters.prohibitConstrainedPaths = !request.allowsConstrainedNetworkAccess
        if !request.allowsCellularAccess { parameters.prohibitedInterfaceTypes = [.cellular] }
        let connection = MediaConnection(NWConnection(host: NWEndpoint.Host(host), port: port, using: parameters), key: key)
        self.connection = connection
        refreshIdleTimeout()
        connection.socket.stateUpdateHandler = { [weak self] state in
            guard let self, !finished, self.connection === connection else { return }
            switch state {
            case .ready: send(message, on: connection)
            case let .failed(error):
                finish(error: Self.mediaError(for: error))
            // The system gave out a port of this device that was still taken, and tries no other until the network changes.
            // Given back at once, the same port is the next one it gives out, so it stays held until this request ends.
            case .waiting(.posix(.EADDRINUSE)):
                guard withTakenPorts.count < 4 else { finish(error: URLError(.networkConnectionLost)); return }
                connection.socket.stateUpdateHandler = nil
                withTakenPorts.append(connection)
                self.connection = nil
                queue.asyncAfter(deadline: .now() + 0.05 * Double(withTakenPorts.count)) { [weak self] in self?.start(onlyNew: true) }
            case let .waiting(error):
                switch error {
                case .tls, .posix(.ECONNREFUSED):
                    finish(error: Self.mediaError(for: error))
                default: break
                }
            default: break
            }
        }
        connection.socket.start(queue: queue)
    }

    private static let untrustedCertificateStatuses: Set<OSStatus> = [
        -9807, -9808, -9812, -9813, -9814, -9815, -9843,
    ]

    /// Only untrusted certificate codes end as secureConnectionFailed; every other TLS error
    /// (such as a handshake cut off by the line or a restarting proxy) retries as a connection loss.
    static func mediaError(for error: NWError) -> URLError {
        switch error {
        case let .tls(status):
            return untrustedCertificateStatuses.contains(status)
                ? URLError(.secureConnectionFailed)
                : URLError(.networkConnectionLost)
        case .posix(.ECONNREFUSED):
            return URLError(.cannotConnectToHost)
        default:
            return URLError(.networkConnectionLost)
        }
    }

    private func message(to url: URL, host: String) -> Data? {
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)!
        let path = components.percentEncodedPath.isEmpty ? "/" : components.percentEncodedPath
        let target = path + (components.percentEncodedQuery.map { "?" + $0 } ?? "")
        // Only a piece leaves its connection in a state another request can rely on.
        var wire = "GET \(target) HTTP/1.1\r\nHost: \(host)\r\nConnection: \(piece == nil ? "close" : "keep-alive")\r\nAccept-Encoding: identity\r\n"
        guard !host.contains("\r"), !host.contains("\n") else { return nil }
        for (name, value) in request.allHTTPHeaderFields ?? [:] where !["host", "connection", "accept-encoding"].contains(name.lowercased()) {
            guard !name.contains("\r"), !name.contains("\n"), !value.contains("\r"), !value.contains("\n") else { return nil }
            wire += "\(name): \(value)\r\n"
        }
        return Data((wire + "\r\n").utf8)
    }

    /// The bytes this request asks for, when it asks for one stretch with a beginning and an end.
    private lazy var piece: ClosedRange<Int>? = {
        guard let field = request.value(forHTTPHeaderField: "Range"), field.hasPrefix("bytes=") else { return nil }
        let ends = field.dropFirst(6).split(separator: "-", omittingEmptySubsequences: false).map { Int($0) }
        guard ends.count == 2, let first = ends[0], let last = ends[1], first >= 0, first <= last else { return nil }
        return first...last
    }()

    private func send(_ message: Data, on connection: MediaConnection) {
        asked = Date()
        refreshIdleTimeout()
        connection.socket.send(content: message, completion: .contentProcessed { [weak self] error in
            guard let self, !finished, self.connection === connection else { return }
            if error != nil { lost(URLError(.networkConnectionLost)) }
        })
        // At once: an answer can be here before the word that the question went out.
        receive()
    }

    /// A kept connection may have ended just before this request reached it. Nothing of an answer was
    /// accepted from it, so the request goes out again, once, on a connection of its own.
    private func lost(_ error: URLError) {
        guard isTryingKept else { finish(error: error); return }
        isTryingKept = false
        followsSilence = error.code == .timedOut
        Self.log.notice("kept connection gave nothing, silent=\(self.followsSilence, privacy: .public)")
        if let connection { MediaConnection.distrust(connection.key) }
        connection?.close()
        connection = nil
        parser = StrictMediaHTTPParser()
        start(onlyNew: true)
    }

    private func refreshIdleTimeout() {
        timeout?.cancel()
        timeoutGeneration += 1
        let generation = timeoutGeneration
        let work = DispatchWorkItem { [weak self] in
            guard let self, generation == timeoutGeneration else { return }
            lost(URLError(.timedOut))
        }
        timeout = work
        // After a change of network a kept connection can stay silent instead of ending.
        let kept = min(Self.keptPatience, max(1.5, 6 * (connection?.wait ?? 1)))
        let patience = isTryingKept ? min(kept, request.timeoutInterval) : request.timeoutInterval
        queue.asyncAfter(deadline: .now() + max(0.01, patience), execute: work)
    }

    private static let keptPatience: TimeInterval = 4

    private func receive() {
        connection?.read { [weak self] data, eof, error in
            guard let self, !finished else { return }
            do {
                if let data, !data.isEmpty {
                    if parser.status == 0, let connection {
                        connection.wait = Date().timeIntervalSince(asked)
                        if followsSilence, connection.wait > Self.keptPatience { MediaConnection.rest(connection.key) }
                    }
                    refreshIdleTimeout()
                    try parser.append(data)
                }
                if isTryingKept {
                    if parser.status < 200, !eof, error == nil { receive(); return }
                    guard parser.isBusy || piece.map({ parser.isPiece(of: $0) }) == true else {
                        lost(URLError(.networkConnectionLost))
                        return
                    }
                    isTryingKept = false
                    refreshIdleTimeout()
                }
                deliverReceivedBytes()
                guard !finished else { return }
                if parser.complete {
                    finish(error: nil, keepsConnection: !eof && error == nil && piece.map { parser.isPiece(of: $0) && parser.leavesConnection } == true)
                }
                else if error != nil { finish(error: URLError(.networkConnectionLost)) }
                else if eof {
                    try parser.endOfConnection()
                    finish(error: nil)
                } else { receive() }
            } catch {
                if isTryingKept, !parser.isBusy { lost(URLError(.networkConnectionLost)); return }
                // A complete refusal header is authoritative even if its body is malformed or cut.
                // URLSession can discard response metadata when a protocol reports an immediate error.
                if parser.validatedHeaders, [401, 403].contains(parser.status) || parser.isBusy { deliverReceivedBytes() }
                if !finished { finish(error: URLError(.networkConnectionLost)) }
            }
        }
    }

    private func deliverReceivedBytes() {
        if !deliveredResponse, parser.status >= 200 {
            guard let url = request.url, let response = HTTPURLResponse(url: url, statusCode: parser.status,
                httpVersion: "HTTP/1.1", headerFields: parser.headers) else {
                finish(error: URLError(.badServerResponse)); return
            }
            if [301, 302, 303, 307, 308].contains(parser.status),
               let location = parser.header("location"), let target = URL(string: location, relativeTo: url)?.absoluteURL {
                var redirected = request
                redirected.url = target
                let scheme = url.scheme?.lowercased()
                let targetScheme = target.scheme?.lowercased()
                let sourcePort = url.port ?? (scheme == "https" ? 443 : 80)
                let targetPort = target.port ?? (targetScheme == "https" ? 443 : 80)
                if url.host?.lowercased() != target.host?.lowercased() || sourcePort != targetPort || scheme != targetScheme {
                    redirected.setValue(nil, forHTTPHeaderField: "Host")
                    redirected.setValue(nil, forHTTPHeaderField: "Authorization")
                    redirected.setValue(nil, forHTTPHeaderField: "Cookie")
                }
                client?.urlProtocol(self, wasRedirectedTo: redirected, redirectResponse: response)
                // URLSession owns the redirected load. Completing the source here can
                // finish the task before the destination has supplied its response.
                finish(error: nil, notify: false)
                return
            }
            deliveredResponse = true
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            if [401, 403, 429].contains(parser.status) {
                finish(error: nil) // No media or error-body bytes are needed to classify this refusal.
                return
            }
        }
        if deliveredResponse, !parser.body.isEmpty {
            client?.urlProtocol(self, didLoad: parser.body)
            parser.body.removeAll(keepingCapacity: false)
        }
    }

    private func finish(error: Error?, notify: Bool = true, keepsConnection: Bool = false) {
        guard !finished else { return }
        finished = true
        timeout?.cancel()
        // Before the client hears of the end: its next piece is asked for from there.
        if keepsConnection { connection?.keep() } else { connection?.close() }
        connection = nil
        withTakenPorts.forEach { $0.close() }
        withTakenPorts = []
        guard notify else { return }
        if let error, !deliveredResponse || !parser.isBusy { client?.urlProtocol(self, didFailWithError: error) }
        else { client?.urlProtocolDidFinishLoading(self) }
    }
}

private struct StrictMediaHTTPParser {
    private enum Framing { case headers, length(Int), chunkSize, chunkBody(Int), chunkCRLF, trailers, close, done }
    private var framing = Framing.headers
    private var pending = Data()
    private var trailerBytes = 0
    private var informationalResponses = 0
    private var saysClose = false
    var status = 0
    private(set) var validatedHeaders = false
    var headers: [String: String] = [:]
    var body = Data()
    var complete: Bool { if case .done = framing { true } else { false } }
    func header(_ name: String) -> String? { headers.first { $0.key.lowercased() == name }?.value }
    var isBusy: Bool {
        guard validatedHeaders else { return false }
        return status == 429 || (status == 503 && TimeInterval.parsedRetryAfter(header("retry-after"), now: Date()) != nil)
    }
    private enum Invalid: Error { case framing }
    /// The answer is [piece] or its beginning, and says how long it is.
    func isPiece(of piece: ClosedRange<Int>) -> Bool {
        guard status == 206, let field = header("content-range"), field.lowercased().hasPrefix("bytes "),
              let length = header("content-length").flatMap({ Int($0) }), header("transfer-encoding") == nil else { return false }
        let ends = field.dropFirst(6).prefix { $0 != "/" }.split(separator: "-").map { Int($0.trimmingCharacters(in: .whitespaces)) }
        guard ends.count == 2, let first = ends[0], let last = ends[1] else { return false }
        return first == piece.lowerBound && last >= first && last <= piece.upperBound && last - first + 1 == length
    }
    /// Nothing came after the answer, and the server holds the connection open.
    var leavesConnection: Bool { complete && pending.isEmpty && !saysClose }
    private static func isHeaderName(_ name: String) -> Bool {
        !name.isEmpty && name.utf8.allSatisfy { byte in
            (48 ... 57).contains(byte) || (65 ... 90).contains(byte) || (97 ... 122).contains(byte)
                || "!#$%&'*+-.^_`|~".utf8.contains(byte)
        }
    }

    mutating func append(_ data: Data) throws {
        pending.append(data)
        while true {
            switch framing {
            case .headers:
                guard let end = pending.range(of: Data("\r\n\r\n".utf8)) else {
                    guard pending.count <= 65_536 else { throw Invalid.framing }; return
                }
                guard pending.distance(from: pending.startIndex, to: end.upperBound) <= 65_536 else { throw Invalid.framing }
                let lines = String(decoding: pending[..<end.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
                let first = lines[0].split(separator: " ")
                guard first.count >= 2, ["HTTP/1.0", "HTTP/1.1"].contains(String(first[0])),
                      first[1].count == 3, let status = Int(first[1]), (100 ... 599).contains(status), status != 101 else { throw Invalid.framing }
                self.status = status
                headers = [:]
                for line in lines.dropFirst() {
                    guard let colon = line.firstIndex(of: ":") else { throw Invalid.framing }
                    let name = String(line[..<colon]).lowercased()
                    guard Self.isHeaderName(name) else { throw Invalid.framing }
                    let value = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                    if let previous = headers[name] {
                        guard name != "content-length", name != "transfer-encoding" else { throw Invalid.framing }
                        headers[name] = previous + ", " + value
                    } else { headers[name] = value }
                }
                pending.removeSubrange(..<end.upperBound)
                if first[0] != "HTTP/1.1" || header("connection")?.lowercased().contains("close") == true { saysClose = true }
                if (100..<200).contains(status) {
                    informationalResponses += 1
                    guard informationalResponses <= 16 else { throw Invalid.framing }
                    framing = .headers; continue
                }
                guard header("content-encoding").map({ $0.lowercased() == "identity" }) ?? true else { throw Invalid.framing }
                if status == 204 || status == 304 { framing = .done }
                else if let transfer = header("transfer-encoding") {
                    guard transfer.lowercased() == "chunked", header("content-length") == nil else { throw Invalid.framing }
                    framing = .chunkSize
                } else if let length = header("content-length") {
                    guard !length.isEmpty, length.utf8.allSatisfy({ (48 ... 57).contains($0) }),
                          let count = Int(length), count >= 0 else { throw Invalid.framing }
                    framing = .length(count)
                } else { framing = .close }
                validatedHeaders = true
            case let .length(remaining):
                let count = min(remaining, pending.count)
                body.append(pending.prefix(count)); pending.removeFirst(count)
                if count == remaining { framing = .done } else { framing = .length(remaining - count); return }
            case .chunkSize:
                guard let end = pending.range(of: Data("\r\n".utf8)) else {
                    guard pending.count <= 65_536 else { throw Invalid.framing }; return
                }
                let line = String(decoding: pending[..<end.lowerBound], as: UTF8.self)
                let size = line.split(separator: ";", maxSplits: 1, omittingEmptySubsequences: false)[0]
                guard !size.isEmpty, size.allSatisfy({ $0.isHexDigit }), let count = Int(size, radix: 16) else { throw Invalid.framing }
                pending.removeSubrange(..<end.upperBound)
                framing = count == 0 ? .trailers : .chunkBody(count)
            case let .chunkBody(remaining):
                let count = min(remaining, pending.count)
                body.append(pending.prefix(count)); pending.removeFirst(count)
                if count == remaining { framing = .chunkCRLF } else { framing = .chunkBody(remaining - count); return }
            case .chunkCRLF:
                guard pending.count >= 2 else { return }
                guard pending.prefix(2) == Data("\r\n".utf8) else { throw Invalid.framing }
                pending.removeFirst(2); framing = .chunkSize
            case .trailers:
                guard let end = pending.range(of: Data("\r\n".utf8)) else {
                    guard pending.count <= 65_536 else { throw Invalid.framing }; return
                }
                trailerBytes += pending.distance(from: pending.startIndex, to: end.upperBound)
                guard trailerBytes <= 65_536 else { throw Invalid.framing }
                if end.lowerBound == pending.startIndex { pending.removeFirst(2); framing = .done }
                else {
                    let line = String(decoding: pending[..<end.lowerBound], as: UTF8.self)
                    guard let colon = line.firstIndex(of: ":"), Self.isHeaderName(String(line[..<colon])) else { throw Invalid.framing }
                    pending.removeSubrange(..<end.upperBound)
                }
            case .close:
                body.append(pending); pending.removeAll(keepingCapacity: true); return
            case .done: return
            }
        }
    }
    mutating func endOfConnection() throws {
        if case .close = framing { framing = .done }
        guard complete else { throw Invalid.framing }
    }
}
