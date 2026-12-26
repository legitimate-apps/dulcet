import Foundation
import Network
import Testing
@testable import DulcetKit

/// Letting a device in, between two sessions over real connections on this Mac and a made-up server.
@MainActor
struct JoinSessionTests {
    /// Gives keys to requests that were approved, as the real one does.
    private final class Server: DulcetJoinServing, DulcetDeviceAccess {
        var id: String? = "home"
        /// What the server says a request is called, where it isn't what the device said.
        var renames: String?
        var asked: [String] = [], approved: [Bool] = [], waiting: [CheckedContinuation<Void, any Error>] = [], left = 0

        func newDevice(serverURL: String, instanceID: String) -> any DulcetNewDeviceAsking { Asking(server: self, url: serverURL, id: instanceID) }
        func account() -> (username: String, addresses: [String], access: any DulcetDeviceAccess)? { ("sam", ["http://172.16.0.5:4533", "https://music.example.com"], self) }
        func offeredBy() async throws -> String { if let id { return id } else { throw DulcetDeviceProblem.notOffered } }
        func check() async throws -> String { "" }
        func asking(code: String) async throws -> (name: String, kind: String) { (renames ?? asked.last ?? "", "phone") }
        func answer(code: String, letIn: Bool) async throws {
            approved.append(letIn)
            waiting.forEach { if letIn { $0.resume() } else { $0.resume(throwing: DulcetDeviceProblem.refused) } }
            waiting = []
        }
        func devices() async throws -> [DulcetOwnDevice] { [] }
        func remove(_ id: String) async throws {}
        func close() {}
        func leave() { left += 1 }
        let hasAccount = true
        func end(_ request: DulcetAccountConnectRequest) {}
    }
    private final class Asking: DulcetNewDeviceAsking {
        let server: Server, url: String, id: String
        init(server: Server, url: String, id: String) { self.server = server; self.url = url; self.id = id }
        func ask(name: String, kind: String) async throws -> String {
            guard id == server.id else { throw DulcetDeviceProblem.differentServer }
            server.asked.append(name)
            return "ABCD-EFGH"
        }
        func finish(username: String) async throws -> DulcetAccountConnectRequest {
            if server.approved.last != true { try await withCheckedThrowingContinuation { server.waiting.append($0) } }
            return .init(serverURL: url, username: username, password: "its own key", allowLocalHTTP: false)
        }
        func close() { server.waiting.forEach { $0.resume(throwing: DulcetDeviceProblem.closed) }; server.waiting = [] }
    }

    private let phone = JoinDevice(kind: .phone, name: "iPhone")

    /// A new phone with somebody at its door.
    private func met() async throws -> (beacon: JoinBeacon, into: JoinConnection, out: JoinConnection) {
        // Its port is made up and may be taken: the app starts anew then, and so does this.
        var started: (beacon: JoinBeacon, port: UInt16)?
        for _ in 0..<5 where started == nil {
            guard let new = try? JoinBeacon(kind: .phone, announce: false) else { continue }
            if let port = try? await new.start(allowLoopback: true) { started = (new, port) }
        }
        let (beacon, port) = try #require(started)
        let out = try await JoinConnection.open(.hostPort(host: "127.0.0.1", port: #require(.init(rawValue: port))), allowLoopback: true)
        var arrivals = beacon.connections.makeAsyncIterator()
        return (beacon, try #require(await arrivals.next()), out)
    }

    /// A new phone and a signed-in device with the code already typed right.
    private func proven() async throws -> (beacon: JoinBeacon, joiner: JoinSession, helper: JoinSession) {
        let (beacon, into, out) = try await met()
        let joiner = JoinSession(role: .joiner, me: phone, app: JoinDevice.app, channel: into)
        let helper = JoinSession(role: .helper, me: .init(kind: .tv, name: "Apple TV"), app: JoinDevice.app, channel: out), screen = JoinScreen(.code)
        let showing = Task {
            _ = try await helper.meet(); try await helper.answer(.init(shows: .helper, by: .code))
            try await helper.show(screen) { screen.show() }
        }
        _ = try await joiner.greet(); _ = try await joiner.askForCode()
        #expect(try await joiner.enter(#require(screen.show())) == .proven)
        try await showing.value
        return (beacon, joiner, helper)
    }

    @Test func aNewPhoneGetsAKeyOfItsOwnAfterTheYes() async throws {
        let (beacon, joiner, helper) = try await proven(), server = Server(); defer { beacon.stop() }
        let answer = AsyncStream.makeStream(of: Bool.self), me = phone
        let joining = Task { try await joiner.signIn(as: me, with: server) }
        let helped = Task { try await helper.letIn(username: "sam", addresses: ["http://172.16.0.5:4533", "https://music.example.com"], instanceID: "home", access: server) { name in
            #expect(name == "iPhone")
            return await answer.stream.first { _ in true } ?? false
        } }
        try await Task.sleep(for: .milliseconds(400))
        #expect(server.asked.isEmpty, "The right code alone hands nothing over")
        answer.continuation.yield(true)
        guard case .signedIn(let account) = try await joining.value else { Issue.record("Not signed in"); return }
        let request = account.request
        #expect(request.serverURL == "https://music.example.com", "No plain address beside an https one")
        #expect(request.username == "sam" && request.password == "its own key")
        #expect(try await helped.value == .signedIn)
    }

    /// Whoever says no hangs up in the same breath.
    @Test func whatWasSaidLastIsHeardAfterTheOtherSideHungUp() async throws {
        let (beacon, into, out) = try await met(); defer { beacon.stop() }
        try await out.send(Data("no".utf8))
        out.close()
        await withCheckedContinuation { gone in into.whenClosed { gone.resume() } }
        #expect(try await into.receive() == Data("no".utf8))
    }

    @Test func linksOpenACodeOrAServerAndNothingElse() throws {
        func link(_ text: String) -> DulcetJoinLink? { URL(string: text).flatMap(DulcetJoinLink.init(url:)) }
        let code = JoinTicket(kind: .tv, port: 50_123, addresses: ["172.16.0.40"], secret: try #require(JoinScreen(.qr).show())).text
        for same in [code, code.replacingOccurrences(of: "https://getdulcet.com/join/", with: "dulcet://join/")] { #expect(link(same) == .newDevice(code)) }
        #expect(link("dulcet-dev://join/") == .newDevice(nil))
        #expect(link("dulcet://server/#u=http%3A%2F%2Fnas%3A4533") == .server("nas:4533"), "Encrypted first, and asked before going on without")
        #expect(link("dulcet://server/#u=https%3A%2F%2Fmusic.example.com%2F") == .server("https://music.example.com"))
        for same in ["dulcet://services/#s=7c3262bc-01", "dulcet-dev://services#s=7c3262bc-01", "https://getdulcet.com/services/#s=7c3262bc-01"] { #expect(link(same) == .services("7c3262bc-01")) }
        #expect(link("dulcet://services/#s=home&person=42&personName=A%2BB%20%26%20C") == .services("home", person: "42", personName: "A+B & C"))
        #expect(link("dulcet://services/#s=home&person=&personName=A") == nil)
        #expect(link("dulcet://services/") == .services(nil) && link("dulcet://services/#s=a%2Fb") == .services(nil))
        for other in ["https://getdulcet.com.example.org/join/#q1.A", "http://getdulcet.com/join/#q1.A", "https://me@getdulcet.com/join/#q1.A", "https://getdulcet.com/song/#v=1",
                      "https://getdulcet.com/server/#u=http%3A%2F%2Fnas", "dulcet://server/#u=nas", "dulcet://server/#u=javascript%3A1", "dulcet://server/#u=http%3A%2F%2Fme%3Ame%40nas",
                      "dulcet://server/#u=http%3A%2F%2Fn%C3%A4s", "dulcet://server/#u=http%3A%2F%2Fnas%2F%3Fa", "dulcet://server/"] { #expect(link(other) == nil, "\(other)") }
        for home in ["nas:4533", "10.1.2.3", "box.home.arpa", "[fd00::1]:4533"] { #expect(DulcetJoinLink.isAtHome(home), "\(home)") }
        for away in ["https://music.example.com", "192.0.2.7:4533", "10.example.com"] { #expect(!DulcetJoinLink.isAtHome(away), "\(away)") }
        #expect(DulcetJoinLink.isSame("nas:4533", "http://NAS:4533/") && !DulcetJoinLink.isSame("nas:4533", "http://nas"))
    }

    @Test func aNoHandsNothingOver() async throws {
        let (beacon, joiner, helper) = try await proven(), server = Server(), me = phone; defer { beacon.stop() }
        let joining = Task { try await joiner.signIn(as: me, with: server) }
        #expect(try await helper.letIn(username: "sam", addresses: ["https://music.example.com"], instanceID: "home", access: server) { _ in false } == nil)
        await #expect(throws: JoinSession.Failure.refused) { try await joining.value }
        #expect(server.asked.isEmpty)
    }

    /// The person said yes to "iPhone"; a request the server knows by another name isn't that device's.
    @Test func aRequestUnderAnotherNameIsRefused() async throws {
        let (beacon, joiner, helper) = try await proven(), server = Server(), me = phone; defer { beacon.stop() }
        server.renames = "Sam's old laptop"
        let joining = Task { try await joiner.signIn(as: me, with: server) }
        await #expect(throws: JoinSession.Failure.refused) { try await helper.letIn(username: "sam", addresses: ["https://music.example.com"], instanceID: "home", access: server) { _ in true } }
        await #expect(throws: JoinSession.Failure.refused) { try await joining.value }
        #expect(server.approved == [false])
    }

    @Test func withoutKeysThePasswordIsAskedFor() async throws {
        let (beacon, joiner, helper) = try await proven(), server = Server(), me = phone; defer { beacon.stop() }
        let joining = Task { try await joiner.signIn(as: me, with: server) }
        #expect(try await helper.letIn(username: "sam", addresses: ["http://172.16.0.5:4533"], instanceID: nil, access: server) { _ in true } == .askedForPassword)
        guard case .password(let account) = try await joining.value else { Issue.record("No password asked for"); return }
        let request = account.request
        #expect(request.serverURL == "http://172.16.0.5:4533" && request.username == "sam" && request.password.isEmpty && request.allowLocalHTTP)
        #expect(server.asked.isEmpty)
    }

    @Test func anotherServerAtThatAddressGetsNothing() async throws {
        let (beacon, joiner, helper) = try await proven(), server = Server(), me = phone; defer { beacon.stop() }
        let joining = Task { try await joiner.signIn(as: me, with: server) }
        #expect(try await helper.letIn(username: "sam", addresses: ["https://music.example.com"], instanceID: "another", access: server) { _ in true } == .notReached)
        await #expect(throws: JoinSession.ServerFailure.otherServer) { try await joining.value }
    }

    @Test func theCodeOnTheScreenHasItsLimits() {
        final class Clock: @unchecked Sendable { var now: Int64 = 0, n = 0 }
        let clock = Clock(), screen = JoinScreen(.code, now: { clock.now }, fresh: { clock.n += 1; return JoinSecret(typed: String(format: "%06d", clock.n))! })
        func wrong(_ secret: JoinSecret) -> Bool { var checked = false; let got: Int? = screen.attempt(secret) { checked = true; return nil }; #expect(got == nil); return checked }
        let first = screen.show()!
        for _ in 1...3 { #expect(wrong(first)) }
        #expect(!wrong(first), "A fourth try, or one more connection at the same time")
        let second = screen.show()!
        clock.now = JoinScreen.lifetime
        #expect(!wrong(second), "Run out")
        for _ in 1...2 { let next = screen.show()!; for _ in 1...3 { #expect(wrong(next)) } }
        #expect(wrong(screen.show()!), "The tenth")
        #expect(screen.show() == nil, "Quiet until somebody opens the page")
        screen.openedByPerson()
        let last = screen.show()!
        #expect(screen.attempt(last) { 1 } == 1)
        #expect(screen.attempt(last) { 1 } == nil, "Works once")
        let typed = screen.show()!
        screen.typing(true)
        clock.now += JoinScreen.lifetime
        #expect(screen.show() == typed, "Doesn't change under the fingers")
        #expect(wrong(typed))
        clock.now += JoinScreen.lifetime
        #expect(screen.show() != typed, "Ten minutes are the end")
        screen.typing(false)
    }

#if os(macOS) || os(iOS)
    @Test func onlyADeviceThatCameSinceIsAskedAbout() {
        func device(_ id: String, _ day: Double, mine: Bool = false) -> DulcetOwnDevice {
            .init(id: id, name: "iPhone", kind: .phone, letInBy: nil, added: Date(timeIntervalSince1970: day), lastUsed: nil, isThisOne: mine)
        }
        let all = [device("c", 3), device("me", 4, mine: true), device("b", 2), device("a", 1)]
        #expect(DulcetNewDevices.new(in: all, known: nil).isEmpty, "The first look: nobody is asked about what was there already")
        #expect(DulcetNewDevices.new(in: all, known: ["a"]).map(\.id) == ["b", "c"], "The oldest first, never this one")
    }

    @Test func whatWasLetInHereIsKnownByWhoSaidYesAndNotByItsName() {
        func iPhone(_ id: String, by: String?) -> DulcetOwnDevice {
            .init(id: id, name: "iPhone", kind: .phone, letInBy: "Mac", letInByID: by, added: nil, lastUsed: nil, isThisOne: id == "me")
        }
        let all = [iPhone("me", by: nil), iPhone("elsewhere", by: "other mac"), iPhone("here", by: "me"), iPhone("before", by: "session"), iPhone("old", by: nil)]
        #expect(DulcetNewDevices.new(in: all, known: [], own: ["session"]).map(\.id) == ["elsewhere", "old"])
    }

    @MainActor private final class Home: DulcetJoinServing, DulcetDeviceAccess {
        var list: [DulcetOwnDevice]?
        var server = "server"
        var meanwhile: () -> Void = {}
        var hasAccount: Bool { true }
        func newDevice(serverURL: String, instanceID: String) -> any DulcetNewDeviceAsking { fatalError("nobody joins") }
        func account() -> (username: String, addresses: [String], access: any DulcetDeviceAccess)? { ("sam", ["http://172.16.0.5:4533"], self) }
        func end(_ request: DulcetAccountConnectRequest) {}
        func offeredBy() async throws -> String { server }
        func check() async throws -> String { "me" }
        func asking(code: String) async throws -> (name: String, kind: String) { ("", "") }
        func answer(code: String, letIn: Bool) async throws {}
        func devices() async throws -> [DulcetOwnDevice] { meanwhile(); return try #require(list) }
        func remove(_ id: String) async throws { list?.removeAll { $0.id == id } }
        func close() {}
        func leave() {}
        static func mac(_ id: String, by: String? = nil) -> DulcetOwnDevice {
            .init(id: id, name: "Mac", kind: .computer, letInBy: nil, letInByID: by, added: nil, lastUsed: nil, isThisOne: false)
        }
    }

    @MainActor @Test func aDeviceLetInHereIsNotAskedAboutEvenAfterTheAppWasClosed() async throws {
        let kept = try #require(UserDefaults(suiteName: "new-devices-\(UUID())")), home = Home()
        home.list = []
        await DulcetNewDevices(serving: home, kept: kept).look()
        home.list = nil
        DulcetNewDevices(serving: home, kept: kept).letIn(as: "session") // closed before the server answered
        home.list = [Home.mac("b"), Home.mac("a", by: "session")]
        let opened = DulcetNewDevices(serving: home, kept: kept)
        await opened.look()
        #expect(opened.asking?.device.id == "b", "The one let in here is known, another Mac isn't")
        #expect(await opened.answered(remove: true) && home.list?.map(\.id) == ["a"])
    }

    @MainActor @Test func aQuestionStaysWithTheAccountItIsAbout() async throws {
        let kept = try #require(UserDefaults(suiteName: "new-devices-\(UUID())")), home = Home()
        home.list = []
        await DulcetNewDevices(serving: home, kept: kept).look()
        home.list = [Home.mac("a")]
        let model = DulcetNewDevices(serving: home, kept: kept)
        home.meanwhile = { model.forget() }
        await model.look()
        #expect(model.asking == nil, "Somebody else signed in before the server answered")
        home.meanwhile = {}
        await model.look()
        #expect(model.asking?.device.id == "a")
        home.server = "another"
        #expect(await !model.answered(remove: true) && home.list?.map(\.id) == ["a"], "Never removed at another server, nor called gone")
        await model.look()
        #expect(model.asking == nil)
        model.forget()
        #expect(model.asking == nil)
    }
#endif

    @Test func aFoundNameLeadsOnlyToDevicesAtHome() throws {
        func found(_ address: String, port: UInt16 = 50_123) -> JoinFinder.Found? {
            JoinBeacon.name(.tablet, port: port, random: Data([1, 2, 3, 4]), address: address).flatMap(JoinFinder.Found.init(name:))
        }
        let one = try #require(found("172.16.0.40"))
        #expect(one.kind == .tablet && one.address == "172.16.0.40" && one.port == 50_123)
        #expect(JoinFinder.Found(name: JoinBeacon.name(.tablet, port: 50_123, random: Data([4, 3, 2, 1]), address: "172.16.0.40")! + " (2)") == one, "Repeated by a router")
        #expect(found("172.16.0.40", port: 631) == nil && found("8.8.8.8") == nil && found("127.0.0.1") == nil && found("fe80::1") == nil)
        #expect(JoinFinder.Found(name: "0a0b0c0d") == nil && JoinFinder.Found(name: "Printer") == nil)
    }

    @Test func theSquareHoldsNoServerAndLeadsHomeOnly() throws {
        let secret = try #require(JoinScreen(.qr).show())
        let ticket = JoinTicket(kind: .tv, port: 50_123, addresses: ["fe80::1", "172.16.0.40"], secret: secret)
        #expect(ticket.addresses == ["172.16.0.40"])
        #expect(JoinTicket(ticket.text) == ticket)
        #expect(ticket.text.hasPrefix("https://getdulcet.com/join/#q1."))
        #expect(JoinTicket(ticket.text.replacingOccurrences(of: "https://getdulcet.com/join/#", with: "dulcet-join:")) == ticket, "As the first version shows it")
        #expect(JoinTicket(ticket.text + "A") == nil && JoinTicket("https://example.com/join/#q1.AAAA") == nil)
        #expect(!"\(ticket) \(secret) \(JoinServer(urls: ["https://music.example.com"], id: "home", user: "sam", password: false))".contains("example"), "Nothing of it in a log")
        for (address, home) in ["10.1.2.3": true, "172.32.0.1": false, "100.64.0.1": false, "8.8.8.8": false, "127.0.0.1": false] {
            #expect(JoinConnection.atHome(.ipv4(IPv4Address(address)!)) == home, "\(address)")
        }
    }
}
