#if os(iOS) || os(macOS)
import Testing
@testable import DulcetKit

@MainActor
struct DulcetServerAdminTests {
    private final class Server: DulcetServerAdministering {
        var state = DulcetServerAdminState(deliversTo: "off", approval: true, deliverySetAtStart: false, lidarr: nil, people: [
            DulcetServerPerson(id: "a", name: "Robin", isAdmin: true, publishesPlaylists: true),
            DulcetServerPerson(id: "b", name: "Kim", isAdmin: false, publishesPlaylists: false),
        ])
        var problem: DulcetServerAdminProblem?
        var test = DulcetServerLidarrTest(problem: nil, folders: ["/music"], qualities: [.init(id: 4, name: "Lossless")], metadata: [.init(id: 7, name: "Albums")])
        var password = "right"
        var isAdmin = true
        private(set) var calls: [String] = []
        private(set) var connected: DulcetServerLidarrChange?
        private func answer() throws -> DulcetServerAdminState { if let problem { throw problem }; return state }
        func available() async -> Bool { isAdmin }
        func signIn(password: String) async throws {
            calls.append("signIn")
            guard password == self.password else { throw DulcetServerAdminProblem.passwordNeeded }
            problem = nil
        }
        func load() async throws -> DulcetServerAdminState { calls.append("load"); return try answer() }
        func setDelivery(to: String, approval: Bool) async throws -> DulcetServerAdminState {
            calls.append("to \(to) \(approval)")
            if problem == nil { state.deliversTo = to }
            return try answer()
        }
        func testLidarr(_ change: DulcetServerLidarrChange) async throws -> DulcetServerLidarrTest { calls.append("test"); return test }
        func connectLidarr(_ change: DulcetServerLidarrChange, approval: Bool) async throws -> DulcetServerAdminState {
            calls.append("connect"); connected = change
            state.lidarr = DulcetServerLidarr(url: change.url ?? state.lidarr?.url, hasKey: true, rootFolder: change.folder,
                                              qualityProfile: change.quality, metadataProfile: change.metadata, setAtStart: false)
            state.deliversTo = "lidarr"
            return try answer()
        }
        func setPublishesPlaylists(_ on: Bool, userID: String) async throws -> DulcetServerPerson {
            if let problem { throw problem }
            return DulcetServerPerson(id: userID, name: "Kim", isAdmin: false, publishesPlaylists: on)
        }
        func setAlbum(_ releaseGroup: String, wishID: String) async throws -> DulcetServerAdminState {
            calls.append("album \(wishID) \(releaseGroup)"); state.unmatched = []
            return try answer()
        }
        func close() { calls.append("close") }
        func end() { calls.append("end") }
    }

    private func opened(_ server: Server) async -> DulcetServerAdminModel {
        let model = DulcetServerAdminModel { .init(id: "one") { server } }
        await model.look()
        await model.load()
        return model
    }

    @Test func `Lidarr is switched on once it works, with the only choices there are`() async {
        let server = Server(); let model = await opened(server)
        await model.pick("lidarr")
        #expect(server.calls == ["load"])
        model.address = " http://lidarr.test:8686 "; model.key = "a-key"
        await model.connect()
        #expect(server.calls == ["load", "test", "connect"])
        #expect(server.connected?.url == "http://lidarr.test:8686")
        #expect(server.connected?.folder == "/music" && server.connected?.quality == 4 && server.connected?.metadata == 7)
        #expect(model.picked == "lidarr" && model.state?.deliversTo == "lidarr" && model.key.isEmpty)
        #expect(!"\(server.connected!)".contains("a-key"))
        // Connected already, so off and on again asks for nothing.
        await model.pick("off"); await model.pick("lidarr")
        #expect(server.calls.suffix(2) == ["to off true", "to lidarr true"])
    }

    @Test func `A connection that fails keeps nothing and says why`() async {
        let server = Server(); let model = await opened(server)
        server.test = DulcetServerLidarrTest(problem: "refused-key", folders: [], qualities: [], metadata: [])
        await model.pick("lidarr"); model.address = "http://lidarr.test"; model.key = "wrong"
        await model.connect()
        #expect(server.calls == ["load", "test"])
        #expect(model.lidarrTest?.line == DulcetStrings.lidarrWrongKey && model.key == "wrong" && !model.isWorking)
    }

    @Test func `A change the server refuses goes back`() async throws {
        let server = Server(); let model = await opened(server)
        server.problem = .unreachable
        await model.pick("worker")
        #expect(model.picked == "off" && model.problem == .unreachable)
        let kim = try #require(model.state?.people.last)
        await model.setPublishes(true, person: kim)
        #expect(model.state?.people.last?.publishesPlaylists == false)
        server.problem = nil
        await model.setPublishes(true, person: kim)
        #expect(model.state?.people.last?.publishesPlaylists == true)
    }

    @Test func `Only a link to an album is taken`() {
        let id = "f5093c06-23e3-404f-aeaa-40f72885ee3a"
        for good in [id, "https://musicbrainz.org/release-group/\(id)", " https://beta.musicbrainz.org/release-group/\(id.uppercased())?tab=x "] {
            #expect(DulcetServerUnmatchedAlbum.releaseGroup(in: good) == id)
        }
        for bad in ["", "abc", "https://musicbrainz.org/release/\(id)", "https://musicbrainz.org/artist/\(id)"] {
            #expect(DulcetServerUnmatchedAlbum.releaseGroup(in: bad) == nil)
        }
    }

    @Test func `A refused password is asked for, then the page loads`() async {
        let server = Server(); server.problem = .passwordNeeded
        let model = await opened(server)
        #expect(model.asksPassword && model.state == nil)
        model.asksPassword = false
        await model.signIn("wrong")
        #expect(model.asksPassword && model.state == nil)
        await model.signIn("right")
        #expect(model.state != nil && model.problem == nil && !model.isUnencrypted)
    }

    @Test func `Removing the account ends its session, also when the page was never opened`() async {
        let server = Server()
        let model = DulcetServerAdminModel { .init(id: "one") { server } }
        model.end()
        #expect(server.calls == ["end"] && !model.isAvailable)
    }

    @Test func `Another account starts over, and one that administers nothing shows nothing`() async {
        let first = Server(), second = Server(); second.isAdmin = false
        var now = (id: "one", server: first)
        let model = DulcetServerAdminModel { .init(id: now.id) { now.server } }
        await model.look(); await model.load()
        #expect(model.isAvailable)
        now = ("two", second)
        await model.look()
        #expect(first.calls.last == "close" && !model.isAvailable && model.state == nil)
    }
}
#endif
