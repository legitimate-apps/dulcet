import Foundation

/// How far a connection got. A full place gives up the least far first, and never a proven one.
public enum JoinStage: Int, Comparable, Sendable {
    case arrived, greeted, asked, proven
    public static func < (a: JoinStage, b: JoinStage) -> Bool { a.rawValue < b.rawValue }
}

/// Whole frames between two devices, in order. The network and the tests each bring their own.
public protocol JoinChannel: Sendable {
    func send(_ frame: Data) async throws
    /// Throws when the other side is gone.
    func receive() async throws -> Data
    /// A connection has a time limit of its own; `asked` and `proven` start it anew.
    func reached(_ stage: JoinStage)
    func close()
    /// Either side has gone.
    var isOver: Bool { get }
}
public extension JoinChannel {
    var isOver: Bool { false }
}

public enum JoinKind: String, Codable, Sendable { case phone, tablet, tv, computer }

/// What a device says about itself before anything is proven. The name is one somebody gave it in the app, or its
/// model: never the system's device name, which often holds a person's.
public struct JoinDevice: Hashable, Sendable {
    public var kind: JoinKind, name: String
    public init(kind: JoinKind, name: String) { self.kind = kind; self.name = name }
}

/// What the signed-in device hands over once the line is proven.
public struct JoinServer: Codable, Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    /// Its addresses, the id a Dulcet Server goes by (empty for another one), and whose account it is.
    public var urls: [String], id: String, user: String
    /// The new device has to ask for the password: this server gives out no keys of their own.
    public var password: Bool

    public init(urls: [String], id: String, user: String, password: Bool) { self.urls = urls; self.id = id; self.user = user; self.password = password }
    /// Both sides use only this: where there is an https address, a plain one would let somebody on the Wi-Fi get in the middle.
    var safest: JoinServer {
        func https(_ url: String) -> Bool { url.lowercased().hasPrefix("https://") }
        var safe = self
        safe.urls = Array((urls.contains(where: https) ? urls.filter(https) : urls).prefix(4))
        return safe
    }
    public var description: String { "JoinServer(REDACTED)" }
    public var debugDescription: String { description }
}

/// The six digits, or the 16 bytes a QR holds.
public struct JoinSecret: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    let by: JoinExchange.Secret, bytes: Data
    /// As somebody typed it: "482 913", also with other scripts' digits. Nil until it is six digits, so that a slip costs no try.
    public init?(typed text: String) {
        let plain = text.filter { !$0.isWhitespace && $0 != "-" }, digits = plain.compactMap(\.wholeNumberValue).filter { 0...9 ~= $0 }
        guard plain.count == 6, digits.count == 6 else { return nil }
        by = .code; bytes = Data(digits.map { UInt8(48 + $0) })
    }
    public init?(qr bytes: Data) {
        guard bytes.count == 16 else { return nil }
        by = .qr; self.bytes = bytes
    }
    public var digits: String? { by == .code ? String(decoding: bytes, as: UTF8.self) : nil }
    public var description: String { "JoinSecret(REDACTED)" }
    public var debugDescription: String { description }
}

/// The code or QR on a screen with its limits. It belongs to the screen, not to a connection: every connection
/// shares one, and each try is counted and checked under one lock.
public final class JoinScreen: @unchecked Sendable {
    public static let lifetime: Int64 = 300_000, triesPerCode = 3, triesInAll = 10
    private let by: JoinExchange.Secret, now: @Sendable () -> Int64, fresh: @Sendable () -> JoinSecret, lock = NSLock()
    private var secret: JoinSecret?, until: Int64 = 0, wrong = 0, wrongInAll = 0, typing = 0

    public convenience init(_ by: JoinExchange.Secret) {
        // Goes on while the device sleeps, and nobody can set it.
        let start = ContinuousClock.now
        self.init(by, now: { let d = (ContinuousClock.now - start).components; return d.seconds * 1000 + d.attoseconds / 1_000_000_000_000_000 },
                  fresh: { by == .code ? JoinSecret(typed: JoinExchange.newCode())! : JoinSecret(qr: JoinExchange.newBytes())! })
    }
    init(_ by: JoinExchange.Secret, now: @escaping @Sendable () -> Int64, fresh: @escaping @Sendable () -> JoinSecret) { self.by = by; self.now = now; self.fresh = fresh }

    private var good: Bool { now() < until + (by == .code && typing > 0 ? Self.lifetime : 0) && (by == .qr || (wrong < Self.triesPerCode && wrongInAll < Self.triesInAll)) }
    /// What the screen shows now, a new one when the old is used up. Nil: too many wrong tries, quiet until `openedByPerson`.
    public func show() -> JoinSecret? {
        lock.lock(); defer { lock.unlock() }
        if let secret, good { return secret }
        secret = nil
        guard by == .qr || wrongInAll < Self.triesInAll else { return nil }
        secret = fresh(); until = now() + Self.lifetime; wrong = 0
        return secret
    }
    /// What stood on the screen is worth nothing from now on. Wrong tries still count.
    public func discard() { lock.lock(); secret = nil; lock.unlock() }
    /// Only from a press on this device, or its page coming up: the count of wrong tries starts again.
    public func openedByPerson() { lock.lock(); wrongInAll = 0; lock.unlock() }
    /// Somebody was asked to type this code, and has done so or gone. It doesn't change under their fingers: it stays good for
    /// five more minutes at most.
    func typing(_ begins: Bool) { lock.lock(); typing += begins ? 1 : -1; lock.unlock() }
    /// One try. Counted before it is checked; nothing is checked for a secret that isn't on the screen any more. A right one
    /// uses the secret up before anybody hears of it.
    func attempt<T>(_ tried: JoinSecret, _ check: () -> T?) -> T? {
        lock.lock(); defer { lock.unlock() }
        guard tried == secret, good else { return nil }
        wrong += 1; wrongInAll += 1
        guard let result = check() else { return nil }
        secret = nil; wrong = 0; wrongInAll = 0
        return result
    }
}

/// One side of a connection between a new device (joiner) and a signed-in one (helper). The app drives it from one task.
/// Whatever goes wrong ends the connection; there is nothing to repair.
public actor JoinSession {
    public enum Failure: Error, Equatable { case notUnderstood, tooManyTries, refused, gone }
    public enum Answer: Equatable, Sendable { case proven, wrong(newCode: Bool) }
    /// Who shows the secret, and whether it is a code or a QR.
    public struct Way: Equatable, Sendable {
        public let shows: JoinExchange.Role, by: JoinExchange.Secret
        public init(shows: JoinExchange.Role, by: JoinExchange.Secret) { self.shows = shows; self.by = by }
        /// How two devices go about a code: whoever has a keyboard types, the new device first. Nil: two televisions, neither types.
        public static func code(helper: JoinKind, joiner: JoinKind) -> Way? {
            switch joiner {
            case .phone, .tablet: Way(shows: .helper, by: .code)
            case .computer: Way(shows: helper == .tv ? .helper : .joiner, by: .code)
            case .tv: helper == .tv ? nil : Way(shows: .joiner, by: .code)
            }
        }
    }

    struct Message: Codable, Equatable {
        var t: String
        var v: Int?, app: String?, kind: String?, name: String?, nonce: String?, shows: String?, by: String?
        var share: String?, tag: String?, fresh: Bool?
        var server: JoinServer?, code: String?, ok: Bool?
    }
    /// How long the other side may take: with an answer, with asking its server, with a person who has to press something.
    private enum Patience { static let machine: Duration = .seconds(10), server: Duration = .seconds(60), person: Duration = .seconds(300) }

    public nonisolated let role: JoinExchange.Role
    private let channel: JoinChannel, app: String, me: JoinDevice
    private var mine: (bytes: Data, nonce: Data)?, theirs: (bytes: Data, nonce: Data)?
    private var peer: JoinDevice?, way: Way?
    private var offered: Data?, wrongTyped = 0
    private var line: JoinLine?

    public init(role: JoinExchange.Role, me: JoinDevice, app: String, channel: JoinChannel) {
        self.role = role; self.me = me; self.app = app; self.channel = channel
    }
    public nonisolated func close() { channel.close() }
    public nonisolated var isOver: Bool { channel.isOver }

    // MARK: Before the code

    /// Joiner: speaks first, and hears who is there and how it goes on. The helper may let a person choose first.
    public func greet() async throws -> (peer: JoinDevice, way: Way) {
        try await sayHello()
        let peer = try await hearHello(Patience.person)
        return (peer, try need(way))
    }
    /// Helper: who is there, before deciding how to go on with `answer`.
    public func meet() async throws -> JoinDevice { try await hearHello() }
    /// Helper: how it goes on.
    public func answer(_ way: Way) async throws { self.way = way; try await sayHello() }

    private func sayHello() async throws {
        let nonce = JoinExchange.newBytes(), said = role == .helper ? try need(way) : nil
        let bytes = try JSONEncoder().encode(Message(t: "hello", v: 1, app: app, kind: me.kind.rawValue, name: me.name, nonce: nonce.joinHex, shows: said?.shows.rawValue, by: said?.by.rawValue))
        mine = (bytes, nonce)
        try await put(bytes)
    }
    private func hearHello(_ patience: Duration = Patience.machine) async throws -> JoinDevice {
        let bytes = try await take(patience), m = try decode(bytes)
        guard m.t == "hello", m.v == 1, m.app == app, let nonce = m.nonce.flatMap({ Data(joinHex: $0) }), nonce.count == JoinExchange.nonceLength else { throw fail(.notUnderstood) }
        let heard = JoinDevice(kind: m.kind.flatMap(JoinKind.init) ?? .computer, name: Self.clean(m.name))
        var how = way
        if role == .joiner {
            how = try Way(shows: need(m.shows.flatMap(JoinExchange.Role.init)), by: need(m.by.flatMap(JoinExchange.Secret.init)))
            guard how?.by == .code || how?.shows == .joiner else { throw fail(.notUnderstood) }
        }
        // Between two tries nobody turns into somebody else.
        if let peer, peer != heard || how != way { throw fail(.notUnderstood) }
        theirs = (bytes, nonce); peer = heard; way = how
        channel.reached(.greeted)
        return heard
    }
    private func again() async throws {
        if role == .joiner { try await sayHello(); _ = try await hearHello() } else { _ = try await hearHello(); try await sayHello() }
    }

    // MARK: The code or the QR

    /// The side that types or scans, before every try: asks the other screen to show its code. False: it can't right now (a film
    /// is on, or too many tries); ask again after a moment.
    public func askForCode() async throws -> Bool {
        guard way?.shows != role else { throw fail(.notUnderstood) }
        try await send(Message(t: "want"))
        let m = try await receive()
        if m.t == "quiet" { return false }
        guard m.t == "code" else { throw fail(.notUnderstood) }
        offered = try need(m.share.flatMap { Data(joinHex: $0) })
        channel.reached(.asked)
        return true
    }
    /// The side that typed or scanned. Ends after three wrong tries: a false screen doesn't count for us.
    public func enter(_ secret: JoinSecret) async throws -> Answer {
        guard way?.shows != role, way?.by == secret.by, let share = offered else { throw fail(.notUnderstood) }
        offered = nil
        let side = try side(secret)
        guard let result = try? side.finish(peerShare: share) else { throw fail(.refused) }
        try await send(Message(t: "try", share: side.share.joinHex, tag: result.tag.joinHex))
        let m = try await receive()
        if m.t == "wrong" {
            wrongTyped += 1
            guard wrongTyped < JoinScreen.triesPerCode, secret.by == .code else { throw fail(.tooManyTries) }
            try await again()
            return .wrong(newCode: m.fresh == true)
        }
        guard m.t == "ok", let tag = m.tag.flatMap({ Data(joinHex: $0) }), let proven = try? result.confirm(peerTag: tag) else { throw fail(.notUnderstood) }
        line = proven
        channel.reached(.proven)
        return .proven
    }

    /// The side whose screen shows the code or the QR. `wanted` runs when the other side asks: it brings the code up and returns
    /// it, or nil to stay quiet. Returns when the other side has proven it. A QR can't be guessed, so one wrong answer ends it.
    public func show(_ screen: JoinScreen, wanted: @Sendable () async -> JoinSecret?) async throws {
        guard let way, way.shows == role else { throw fail(.notUnderstood) }
        var rounds = 0
        while rounds < JoinScreen.triesInAll {
            guard try await receive(Patience.person).t == "want" else { throw fail(.notUnderstood) }
            guard let secret = await wanted() else {
                try await send(Message(t: "quiet"))
                try await Task.sleep(for: .seconds(1)) // Nobody keeps us busy by asking.
                continue
            }
            guard secret.by == way.by else { throw fail(.notUnderstood) }
            rounds += 1
            let side = try side(secret)
            channel.reached(.asked)
            try await send(Message(t: "code", share: side.share.joinHex))
            screen.typing(true)
            let m: Message
            do { m = try await receive(Patience.person) } catch { screen.typing(false); throw error }
            guard m.t == "try", let share = m.share.flatMap({ Data(joinHex: $0) }), let tag = m.tag.flatMap({ Data(joinHex: $0) }) else {
                screen.typing(false)
                throw fail(.notUnderstood)
            }
            let right = screen.attempt(secret) { (try? side.finish(peerShare: share)).flatMap { r in (try? r.confirm(peerTag: tag)).map { (r.tag, $0) } } }
            screen.typing(false)
            if let (tag, proven) = right {
                channel.reached(.proven)
                try await send(Message(t: "ok", tag: tag.joinHex))
                line = proven
                return
            }
            guard way.by == .code else { try? await send(Message(t: "wrong")); throw fail(.refused) }
            let next = await wanted()
            try await send(Message(t: "wrong", fresh: next != secret))
            try await again()
        }
        throw fail(.tooManyTries)
    }
    private func side(_ secret: JoinSecret) throws -> JoinExchange.Side {
        let way = try need(way), joiner = try need(role == .joiner ? mine : theirs), helper = try need(role == .joiner ? theirs : mine)
        do {
            return try .init(role: role, secret: secret.bytes, kind: way.by, app: app, shownBy: way.shows, joinerNonce: joiner.nonce, helperNonce: helper.nonce, joinerHello: joiner.bytes, helperHello: helper.bytes)
        } catch { throw fail(.refused) }
    }

    // MARK: Over the proven line

    /// Joiner: the name to ask about on the other screen, then what it hands over. Throws `refused` on "Not now".
    public func receiveServer(as name: String) async throws -> JoinServer {
        try await sealed(Message(t: "device", name: name))
        let m = try await opened(Patience.person)
        if m.t == "no" { throw fail(.refused) }
        guard m.t == "server" else { throw fail(.notUnderstood) }
        return try need(m.server).safest
    }
    /// Joiner: has the helper approve this device's own request. Nil: the helper couldn't tell what became of it.
    public func approve(code: String) async throws -> Bool? {
        try await sealed(Message(t: "request", code: code))
        let m = try await opened(Patience.server)
        guard m.t == "approved" else { throw fail(.notUnderstood) }
        return m.ok
    }
    /// Joiner: in, or its own request was never approved although the helper approved one.
    public func finish(signedIn: Bool) async throws { try await sealed(Message(t: "done", ok: signedIn)) }

    /// Helper: the new device's name for "Let ... in?".
    func joinerName() async throws -> String {
        let m = try await opened()
        guard m.t == "device" else { throw fail(.notUnderstood) }
        return Self.clean(m.name)
    }
    func refuse() async throws { try await sealed(Message(t: "no")) }
    public enum Outcome: Equatable, Sendable { case signedIn, askedForPassword, notReached, somethingElseMayBeIn, noAnswer }
    /// Helper: hands over, approves one request, and says how it ended. `approve` gets the server's code for the joiner's own request.
    func hand(over server: JoinServer, approve: @Sendable (String) async -> Bool?) async throws -> Outcome {
        try await sealed(Message(t: "server", server: server.safest))
        if server.password {
            // Nothing was approved here, so a device that just leaves is no reason for a warning.
            let m = try? await opened(Patience.server)
            return m?.t == "done" && m?.ok == true ? .askedForPassword : .notReached
        }
        let m = try await opened(Patience.server)
        if m.t == "done" { return .notReached }
        guard m.t == "request", let code = m.code, (4...16).contains(code.utf8.count), code.utf8.allSatisfy({ 48...57 ~= $0 || 65...90 ~= $0 || $0 == 45 }) else { throw fail(.notUnderstood) }
        let approved = await approve(code)
        guard approved != false else { try? await sealed(Message(t: "approved", ok: false)); throw fail(.refused) }
        // From here on something may be in, so a broken line is an outcome of its own and no plain error.
        do {
            try await sealed(Message(t: "approved", ok: approved))
            let end = try await opened(Patience.server)
            return end.t == "done" && end.ok == true ? .signedIn : approved == nil ? .noAnswer : .somethingElseMayBeIn
        } catch { return .noAnswer }
    }

    // MARK: Frames

    private func fail(_ failure: Failure) -> Failure { channel.close(); return failure }
    private func need<T>(_ value: T?) throws -> T { if let value { return value }; throw fail(.notUnderstood) }
    private func put(_ bytes: Data) async throws { do { try await channel.send(bytes) } catch { throw fail(.gone) } }
    private func take(_ patience: Duration) async throws -> Data {
        let timer = Task { [channel] in try await Task.sleep(for: patience); channel.close() }
        defer { timer.cancel() }
        do { return try await channel.receive() } catch { throw fail(.gone) }
    }
    private func send(_ m: Message) async throws { try await put(JSONEncoder().encode(m)) }
    private func receive(_ patience: Duration = Patience.machine) async throws -> Message { try decode(await take(patience)) }
    private func sealed(_ m: Message) async throws {
        guard line != nil else { throw fail(.notUnderstood) }
        try await put(line!.seal(JSONEncoder().encode(m)))
    }
    private func opened(_ patience: Duration = Patience.machine) async throws -> Message {
        let frame = try await take(patience)
        guard let plain = try? line?.open(frame) else { throw fail(.notUnderstood) }
        return try decode(plain)
    }
    private func decode(_ bytes: Data) throws -> Message {
        do { return try JSONDecoder().decode(Message.self, from: bytes) } catch { throw fail(.notUnderstood) }
    }
    /// Names come from strangers: one line, nothing invisible, no towers of accents, at most 40 code points.
    static func clean(_ name: String?) -> String {
        var out = String.UnicodeScalarView(), marks = 0
        for c in (name ?? "").unicodeScalars where out.count < 40 {
            switch c.properties.generalCategory {
            case .control, .format, .lineSeparator, .paragraphSeparator: continue
            case .nonspacingMark, .enclosingMark: marks += 1; if marks > 3 { continue }
            default: marks = 0
            }
            if !out.isEmpty || !c.properties.isWhitespace { out.append(c) }
        }
        return String(out).trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

extension Data {
    var joinHex: String { map { String(format: "%02x", $0) }.joined() }
    init?(joinHex text: String) {
        let digits = Array(text.utf8)
        guard digits.count.isMultiple(of: 2), digits.count <= 256 else { return nil }
        func value(_ c: UInt8) -> UInt8? { switch c { case 48...57: c - 48; case 97...102: c - 87; default: nil } }
        var out = Data()
        for i in stride(from: 0, to: digits.count, by: 2) {
            guard let high = value(digits[i]), let low = value(digits[i + 1]) else { return nil }
            out.append(high << 4 | low)
        }
        self = out
    }
}
