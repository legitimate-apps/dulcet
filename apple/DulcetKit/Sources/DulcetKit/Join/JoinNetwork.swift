import Foundation
import Network
import dnssd

/// One answer to one question, whichever callback comes first and whenever somebody waits for it.
final class JoinAnswer<T: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var result: Result<T, Error>?, waiting: CheckedContinuation<T, Error>?
    func give(_ new: Result<T, Error>) {
        lock.lock()
        guard result == nil else { lock.unlock(); return }
        result = new
        let next = waiting; waiting = nil
        lock.unlock()
        next?.resume(with: new)
    }
    func wait() async throws -> T {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { next in
                lock.lock()
                if let result { lock.unlock(); next.resume(with: result) } else { waiting = next; lock.unlock() }
            }
        } onCancel: { give(.failure(CancellationError())) }
    }
}

/// Frames of 4 bytes length and at most 16 KB, over TCP on the home network. It reads all the time, so that it knows at
/// once when the other side leaves, and it never lives longer than its time limit.
public final class JoinConnection: JoinChannel, @unchecked Sendable {
    public enum Failure: Error, Equatable { case notAtHome, gone, tooLong }
    static let longest = 16_384, mostWaiting = 4, limit: Duration = .seconds(300)
    private let connection: NWConnection, allowLoopback: Bool, queue = DispatchQueue(label: "dulcet.join"), lock = NSLock()
    private var frames: [Data] = [], reader: CheckedContinuation<Data, Error>?, over = false
    private var timer: Task<Void, Never>?, goodbyes: [@Sendable () -> Void] = [], provens: [@Sendable () -> Void] = []
    private var got = JoinStage.arrived
    var stage: JoinStage { lock.lock(); defer { lock.unlock() }; return got }

    init(_ connection: NWConnection, allowLoopback: Bool = false) { self.connection = connection; self.allowLoopback = allowLoopback }

    static var parameters: NWParameters {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true; tcp.connectionTimeout = 5; tcp.enableKeepalive = true; tcp.keepaliveIdle = 20
        let parameters = NWParameters(tls: nil, tcp: tcp)
        parameters.prohibitedInterfaceTypes = [.cellular]
        return parameters
    }

    /// Opens a connection to a device that was found or scanned. Nothing outside the home network is ever told anything.
    public static func open(_ endpoint: NWEndpoint, allowLoopback: Bool = false) async throws -> JoinConnection {
        if case .hostPort(let host, _) = endpoint, !atHome(host, allowLoopback: allowLoopback) { throw Failure.notAtHome }
        let connection = JoinConnection(NWConnection(to: endpoint, using: parameters), allowLoopback: allowLoopback)
        try await connection.start()
        return connection
    }
    /// A new device never listens lower, so a made-up code or name can't send us to a router or a printer.
    static let lowestPort: UInt16 = 32_768
    public static func open(address: String, port: UInt16) async throws -> JoinConnection {
        guard port >= lowestPort, let port = NWEndpoint.Port(rawValue: port) else { throw Failure.notAtHome }
        return try await open(.hostPort(host: .init(address), port: port))
    }

    func start() async throws {
        reached(.arrived)
        let ready = JoinAnswer<Void>()
        connection.stateUpdateHandler = { state in
            switch state {
            case .ready: ready.give(.success(()))
            // Waiting means refused local network access, or nobody there: a better network won't come.
            case .waiting, .failed, .cancelled: ready.give(.failure(Failure.gone))
            default: break
            }
        }
        connection.start(queue: queue)
        do {
            try await ready.wait()
            connection.stateUpdateHandler = nil
            guard case .hostPort(let host, _)? = connection.currentPath?.remoteEndpoint, Self.atHome(host, allowLoopback: allowLoopback) else { throw Failure.notAtHome }
        } catch { close(); throw error }
        read()
    }

    public func send(_ frame: Data) async throws {
        guard frame.count <= Self.longest else { throw Failure.tooLong }
        let bytes = withUnsafeBytes(of: UInt32(frame.count).bigEndian) { Data($0) } + frame
        try await withCheckedThrowingContinuation { (done: CheckedContinuation<Void, Error>) in
            connection.send(content: bytes, completion: .contentProcessed { $0 == nil ? done.resume() : done.resume(throwing: Failure.gone) })
        }
    }

    private func read() {
        connection.receive(minimumIncompleteLength: 4, maximumLength: 4) { [self] head, _, _, _ in
            guard let head, head.count == 4 else { return end() }
            let length = head.reduce(0) { $0 << 8 | Int($1) }
            guard (1...Self.longest).contains(length) else { return close() }
            connection.receive(minimumIncompleteLength: length, maximumLength: length) { [self] frame, _, _, _ in
                guard let frame, frame.count == length else { return end() }
                if arrived(frame) { read() } else { close() }
            }
        }
    }
    /// False when the other side doesn't wait for its turn.
    private func arrived(_ frame: Data) -> Bool {
        lock.lock()
        if let next = reader { reader = nil; lock.unlock(); next.resume(returning: frame); return true }
        defer { lock.unlock() }
        guard !over, frames.count < Self.mostWaiting else { return false }
        frames.append(frame)
        return true
    }
    /// The next frame, also one that came before the other side left. A cancelled wait ends the connection.
    public func receive() async throws -> Data {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { next in
                lock.lock()
                if !frames.isEmpty { let frame = frames.removeFirst(); lock.unlock(); next.resume(returning: frame) }
                else if over || reader != nil { lock.unlock(); next.resume(throwing: Failure.gone) }
                else { reader = next; lock.unlock() }
            }
        } onCancel: { close() }
    }

    public func reached(_ stage: JoinStage) {
        lock.lock()
        guard !over else { lock.unlock(); return }
        let first = stage == .proven && got != .proven
        got = max(got, stage)
        if stage != .greeted {
            timer?.cancel()
            timer = Task { [weak self] in if (try? await Task.sleep(for: Self.limit)) != nil { self?.close() } }
        }
        let all = first ? provens : []
        lock.unlock()
        all.forEach { $0() }
    }
    /// Where the other side is: two televisions of one model go by the same name.
    public var place: String? {
        // One that was found by its announcement has its address only on the way there.
        for end in [connection.endpoint, connection.currentPath?.remoteEndpoint] { if case .hostPort(let host, _)? = end { return "\(host)" } }
        return nil
    }
    /// Runs once, at once if it is closed already.
    public func whenClosed(_ work: @escaping @Sendable () -> Void) {
        lock.lock()
        if over { lock.unlock(); work() } else { goodbyes.append(work); lock.unlock() }
    }
    func whenProven(_ work: @escaping @Sendable () -> Void) { lock.lock(); provens.append(work); lock.unlock() }

    public var isOver: Bool { lock.lock(); defer { lock.unlock() }; return over }

    public func close() {
        lock.lock(); frames = []; lock.unlock()
        end()
    }
    private func end() {
        lock.lock()
        guard !over else { lock.unlock(); return }
        over = true
        let next = reader, all = goodbyes
        reader = nil; goodbyes = []; provens = []
        timer?.cancel(); timer = nil
        lock.unlock()
        connection.cancel()
        next?.resume(throwing: Failure.gone)
        all.forEach { $0() }
    }

    /// Private and link-local addresses only. 100.64/10 is left out: mobile networks use it too.
    static func atHome(_ host: NWEndpoint.Host, allowLoopback: Bool = false) -> Bool {
        switch host {
        case .ipv4(let address): return atHome([UInt8](address.rawValue), allowLoopback)
        case .ipv6(let address):
            if let mapped = address.asIPv4 { return atHome([UInt8](mapped.rawValue), allowLoopback) }
            let b = [UInt8](address.rawValue)
            return b[0] & 0xfe == 0xfc || (b[0] == 0xfe && b[1] & 0xc0 == 0x80) || (allowLoopback && address.isLoopback)
        default: return false
        }
    }
    private static func atHome(_ b: [UInt8], _ allowLoopback: Bool) -> Bool {
        b[0] == 10 || (b[0] == 172 && 16...31 ~= b[1]) || (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254) || (allowLoopback && b[0] == 127)
    }
}

/// One name on the home network, by way of a host name that is made up as well: a listener's own service names the device, which is
/// often called after a person. Nothing answers for the made-up host, and nobody asks, since the name itself says where the device is.
private final class JoinNotice {
    private final class Said {
        let give: @Sendable (NWError?) -> Void
        init(_ give: @escaping @Sendable (NWError?) -> Void) { self.give = give }
    }
    private var ref: DNSServiceRef?
    private let said: Said

    /// `said` may come again with an error, when the system takes the name away.
    init(name: String, port: UInt16, kind: JoinKind, queue: DispatchQueue, said: @escaping @Sendable (NWError?) -> Void) {
        self.said = Said(said)
        let text = ["v=1", "k=\(kind.rawValue)"].flatMap { [UInt8($0.utf8.count)] + Array($0.utf8) }
        let error = DNSServiceRegister(&ref, 0, 0, name, JoinBeacon.service, "local.", "\(JoinExchange.newBytes(8).joinHex).local.", port.bigEndian,
                                       UInt16(text.count), text, { _, _, error, _, _, _, context in
            Unmanaged<Said>.fromOpaque(context!).takeUnretainedValue().give(error == kDNSServiceErr_NoError ? nil : .dns(error))
        }, Unmanaged.passUnretained(self.said).toOpaque())
        guard error == kDNSServiceErr_NoError, let ref else { said(.dns(error)); return }
        DNSServiceSetDispatchQueue(ref, queue)
    }
    /// On the queue given: nothing is heard after this.
    func end() {
        if let ref { DNSServiceRefDeallocate(ref) }
        ref = nil
    }
    deinit { end() }
}

/// The new device: findable on the home network while its first page is on screen, under a random name. It never says a
/// person's, a device's or a server's name.
public final class JoinBeacon: @unchecked Sendable {
    public static let service = "_dulcet._tcp"
    /// Ends when the system takes the listener away; the app then starts a new one.
    public let connections: AsyncStream<JoinConnection>
    private let listener: NWListener, found: AsyncStream<JoinConnection>.Continuation, queue = DispatchQueue(label: "dulcet.join.beacon")
    private static let most = 8, mostPerAddress = 2
    private let lock = NSLock()
    private var open: [(host: String, connection: JoinConnection)] = [], stopped = false
    private let kind: JoinKind, port: UInt16, announce: Bool
    private var naming: Task<Void, Never>?, named: String?, notice: JoinNotice?
    private let known = JoinAnswer<Void>()

    public init(kind: JoinKind, announce: Bool = true) throws {
        (connections, found) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(Self.most))
        // The name holds the port, so it is chosen here. One that is taken fails at the start, and the app starts anew with another.
        port = .random(in: 49_152...65_535)
        self.kind = kind; self.announce = announce
        listener = try NWListener(using: JoinConnection.parameters, on: .init(rawValue: port)!)
    }
    /// On the queue. `said` hears once whether the system lets the name out.
    private func name(at address: String?, said: @escaping @Sendable (NWError?) -> Void) {
        lock.lock(); let over = stopped; lock.unlock()
        guard !over else { return }
        notice?.end(); notice = nil
        named = address
        // Nobody could come here without an address at home.
        guard let name = address.flatMap({ Self.name(kind, port: port, random: JoinExchange.newBytes(4), address: $0) }) else { said(nil); return }
        notice = JoinNotice(name: name, port: port, kind: kind, queue: queue, said: said)
    }
    /// Says where the device is, in hex: version and kind, port, four random bytes, address. Before Android 14 an app can't take back
    /// the question where a name is, and a few that never answer would end all finding there; so nothing has to be asked.
    static func name(_ kind: JoinKind, port: UInt16, random: Data, address: String) -> String? {
        guard let at = IPv4Address(address)?.rawValue ?? IPv6Address(address)?.rawValue else { return nil }
        return (Data([0x10 | UInt8(JoinTicket.kinds.firstIndex(of: kind)!), UInt8(port >> 8), UInt8(port & 255)]) + random + at).joinHex
    }
    /// The port, for the QR. Throws when the system refuses, also while its question about the local network is open.
    public func start(allowLoopback: Bool = false) async throws -> UInt16 {
        let port = JoinAnswer<UInt16>()
        listener.newConnectionHandler = { [weak self] in self?.accept($0, allowLoopback: allowLoopback) }
        listener.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready: port.give(.success(self?.listener.port?.rawValue ?? 0))
            case .waiting(let error), .failed(let error): port.give(.failure(error)); self?.stop()
            case .cancelled: port.give(.failure(CancellationError())); self?.stop()
            default: break
            }
        }
        listener.start(queue: queue)
        do {
            let port = try await port.wait()
            if announce {
                queue.async { [weak self] in
                    guard let self else { return }
                    name(at: JoinHome.addresses().first) { [weak self, known] error in
                        if let error { known.give(.failure(error)); self?.stop() } else { known.give(.success(())) }
                    }
                }
                try await known.wait()
                follow()
            }
            return port
        } catch { stop(); throw error }
    }
    /// A new name when the device gets another address.
    private func follow() {
        naming = Task { [weak self] in
            while (try? await Task.sleep(for: .seconds(2))) != nil, let self {
                let now = JoinHome.addresses().first
                self.queue.async { [weak self] in
                    guard let self, now != self.named else { return }
                    self.name(at: now) { [weak self] in if $0 != nil { self?.stop() } }
                }
            }
        }
    }
    public func stop() {
        lock.lock()
        let all = open; open = []; let first = !stopped; stopped = true
        lock.unlock()
        guard first else { return }
        naming?.cancel(); listener.cancel(); found.finish()
        known.give(.failure(CancellationError()))
        queue.async { [self] in notice?.end(); notice = nil }
        all.forEach { $0.connection.close() }
    }
    private func accept(_ connection: NWConnection, allowLoopback: Bool) {
        guard case .hostPort(let host, _) = connection.endpoint, JoinConnection.atHome(host, allowLoopback: allowLoopback) else { connection.cancel(); return }
        let from = "\(host)", new = JoinConnection(connection, allowLoopback: allowLoopback)
        // When full, whoever got least far and has been here longest goes, so that somebody holding every place can't lock the
        // real device out. While one is in, nobody else gets a place.
        lock.lock()
        var gone: [JoinConnection] = [], room = !stopped && !open.contains { $0.connection.stage == .proven }
        func free(_ among: (String) -> Bool) -> Bool {
            guard let i = open.indices.filter({ among(open[$0].host) && open[$0].connection.stage != .proven }).min(by: { (open[$0].connection.stage, $0) < (open[$1].connection.stage, $1) }) else { return false }
            gone.append(open.remove(at: i).connection)
            return true
        }
        while room, open.filter({ $0.host == from }).count >= Self.mostPerAddress { room = free { $0 == from } }
        while room, open.count >= Self.most { room = free { _ in true } }
        if room { open.append((from, new)) }
        lock.unlock()
        gone.forEach { $0.close() }
        guard room else { new.close(); return }
        // Closing it here as well would throw away what the other side said last, its "no" for one.
        new.whenClosed { [weak self, weak new] in self?.forget(new) }
        // One is in: nobody else has business here now.
        new.whenProven { [weak self, weak new] in self?.keep { $0 === new } }
        Task { do { try await new.start(); found.yield(new) } catch { new.close() } }
    }
    private func forget(_ one: JoinConnection?) {
        lock.lock(); defer { lock.unlock() }
        open.removeAll { $0.connection === one }
    }
    private func keep(_ wanted: (JoinConnection) -> Bool) {
        lock.lock()
        let gone = open.filter { !wanted($0.connection) }
        open.removeAll { !wanted($0.connection) }
        lock.unlock()
        gone.forEach { $0.connection.close() }
    }
}

/// The signed-in device: sees new devices on the home network.
public final class JoinFinder: @unchecked Sendable {
    public struct Found: Hashable, Sendable {
        public let kind: JoinKind, address: String, port: UInt16
        /// What a name says; nil for whatever isn't one of ours, or doesn't lead to a device at home. The system adds a number to a
        /// name that is already there.
        init?(name: String) {
            guard name.utf8.count <= 63, let hex = name.wholeMatch(of: /([0-9a-f]+)(?: \(\d{1,3}\)|-\d{1,3})?/)?.1,
                  let b = Data(joinHex: String(hex)), b.count == 11 || b.count == 23, b[0] >> 4 == 1, Int(b[0] & 15) < JoinTicket.kinds.count else { return nil }
            let port = UInt16(b[1]) << 8 | UInt16(b[2]), raw = Data(b.dropFirst(7))
            let host: NWEndpoint.Host? = raw.count == 4 ? IPv4Address(raw).map { .ipv4($0) } : IPv6Address(raw).map { .ipv6($0) }
            guard port >= JoinConnection.lowestPort, let host, JoinConnection.atHome(host) else { return nil }
            switch host {
            case .ipv4(let at) where !at.isLinkLocal: address = "\(at)"
            case .ipv6(let at) where !at.isLinkLocal: address = "\(at)"
            default: return nil
            }
            kind = JoinTicket.kinds[Int(b[0] & 15)]; self.port = port
        }
    }
    /// `refused`: the person didn't allow the local network, or hasn't answered yet.
    public enum State: Equatable, Sendable { case found(Set<Found>), refused }
    /// Ends when the system stops looking; the app then starts a new one.
    public let states: AsyncStream<State>
    private let browser: NWBrowser

    public init() {
        let parameters = NWParameters(); parameters.prohibitedInterfaceTypes = [.cellular]
        let browser = NWBrowser(for: .bonjourWithTXTRecord(type: JoinBeacon.service, domain: "local."), using: parameters)
        self.browser = browser
        let (states, state) = AsyncStream.makeStream(of: State.self, bufferingPolicy: .bufferingNewest(1))
        self.states = states
        browser.browseResultsChangedHandler = { results, _ in
            state.yield(.found(Set(results.lazy.compactMap { if case .service(let name, _, _, _) = $0.endpoint { Found(name: name) } else { nil } }.prefix(256))))
        }
        browser.stateUpdateHandler = { new in
            switch new {
            case .waiting(let error): if Self.isRefusal(error) { state.yield(.refused) }
            case .failed, .cancelled: state.finish()
            default: break
            }
        }
        browser.start(queue: DispatchQueue(label: "dulcet.join.finder"))
    }
    public func stop() { browser.cancel() }
    /// The system's no to the local network, or its question that nobody has answered: kDNSServiceErr_PolicyDenied.
    static func isRefusal(_ error: any Error) -> Bool { if case .dns(-65570)? = error as? NWError { true } else { false } }
}

/// What a new device's QR holds: where to reach it at home and a secret for one use. Never a server.
public struct JoinTicket: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public var kind: JoinKind, port: UInt16, addresses: [String], secret: JoinSecret
    public init(kind: JoinKind, port: UInt16, addresses: [String], secret: JoinSecret) {
        self.kind = kind; self.port = port; self.secret = secret
        // A link-local address says nothing without the interface it belongs to.
        self.addresses = addresses.filter { !$0.lowercased().hasPrefix("fe80") && !$0.hasPrefix("169.254.") }
    }
    public var description: String { "JoinTicket(REDACTED)" }
    public var debugDescription: String { description }
    /// A web address, so that the phone's own camera reads it and opens Dulcet. What stands behind "#" never leaves the phone, and
    /// without Dulcet a page says what to do.
    static let start = "https://getdulcet.com/join/#q1."
    /// The first version with these squares showed them like this.
    static let olderStart = "dulcet-join:q1."
    /// Dulcet's, though maybe from a newer version than this one.
    static func isOurs(_ text: String) -> Bool { text.hasPrefix("dulcet-join:") || text.hasPrefix("https://getdulcet.com/join/") }
    static let kinds: [JoinKind] = [.phone, .tablet, .tv, .computer]

    public var text: String {
        var b = Data([UInt8(Self.kinds.firstIndex(of: kind)!), UInt8(port >> 8), UInt8(port & 255)]) + secret.bytes
        for address in addresses.prefix(3) {
            if let v4 = IPv4Address(address) { b.append(4); b += v4.rawValue } else if let v6 = IPv6Address(address) { b.append(16); b += v6.rawValue }
        }
        return Self.start + b.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
    public init?(_ text: String) {
        guard let start = [Self.start, Self.olderStart].first(where: text.hasPrefix), text.count < 200 else { return nil }
        var body = text.dropFirst(start.count).replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        body += String(repeating: "=", count: (4 - body.count % 4) % 4)
        guard let data = Data(base64Encoded: body), data.count >= 19, Int(data[0]) < Self.kinds.count else { return nil }
        kind = Self.kinds[Int(data[0])]
        port = UInt16(data[1]) << 8 | UInt16(data[2])
        secret = JoinSecret(qr: Data(data[3..<19]))!
        addresses = []
        var rest = Data(data[19...])
        while let length = rest.first.map(Int.init), length == 4 || length == 16, rest.count > length {
            let raw = Data(rest.dropFirst().prefix(length))
            if length == 4, let a = IPv4Address(raw) { addresses.append("\(a)") } else if let a = IPv6Address(raw) { addresses.append("\(a)") }
            rest = Data(rest.dropFirst(length + 1))
        }
        guard rest.isEmpty, port != 0, !addresses.isEmpty else { return nil }
    }
}
