import Foundation
import Network

/// Why a device could not be let in, or the list of devices not be read. The names are the core's.
public enum DulcetDeviceProblem: String, Error, Sendable {
    /// The server gives out no keys: an older Dulcet Server, or another kind. There the password is typed.
    case notOffered
    /// Another server stands at this address than the one the other device named.
    case differentServer
    case refused, gone, signInAgain, busy, unreachable, failed, closed
}

/// One of the person's devices, as their server knows it.
public struct DulcetOwnDevice: Identifiable, Equatable, Sendable {
    public let id: String, name: String, kind: JoinKind?
    /// What the device that let it in was called.
    public let letInBy: String?
    /// Who that was: names repeat.
    public let letInByID: String?
    public let added: Date?, lastUsed: Date?
    public let isThisOne: Bool
    public init(id: String, name: String, kind: JoinKind?, letInBy: String?, letInByID: String? = nil, added: Date?, lastUsed: Date?, isThisOne: Bool) {
        self.id = id; self.name = name; self.kind = kind; self.letInBy = letInBy; self.letInByID = letInByID; self.added = added; self.lastUsed = lastUsed; self.isThisOne = isThisOne
    }
}

/// A new device's own calls to the server. The key it ends with has never been on another device.
@MainActor public protocol DulcetNewDeviceAsking: AnyObject, Sendable {
    /// The server's code for this request.
    func ask(name: String, kind: String) async throws -> String
    /// Waits for the yes and takes the key; the device has used it once by then.
    func finish(username: String) async throws -> DulcetAccountConnectRequest
    /// Ends whatever it still waits for.
    func close()
}

/// What a signed-in device can do about the others.
@MainActor public protocol DulcetDeviceAccess: AnyObject, Sendable {
    /// The id of a server that gives each device its own key; `notOffered` elsewhere.
    func offeredBy() async throws -> String
    /// Whether the server still takes this device itself: `signInAgain` when it was removed, or its password changed.
    /// The id it lets others in as.
    func check() async throws -> String
    func asking(code: String) async throws -> (name: String, kind: String)
    func answer(code: String, letIn: Bool) async throws
    func devices() async throws -> [DulcetOwnDevice]
    func remove(_ id: String) async throws
    /// Not before a device that was let in is in: a yes counts only as long as who gave it is signed in.
    func close()
    /// Instead of `close`, when this device signs out: its own key ends.
    func leave()
}

/// The core's part in joining, installed by the production composition.
@MainActor public protocol DulcetJoinServing: AnyObject, Sendable {
    func newDevice(serverURL: String, instanceID: String) -> any DulcetNewDeviceAsking
    /// Every address of the account signed in here, the one in use first, and its calls. Nil when nobody is signed in.
    func account() -> (username: String, addresses: [String], access: any DulcetDeviceAccess)?
    /// Somebody's sign-in is saved here, whether the server answers or not.
    var hasAccount: Bool { get }
    /// A device key that nobody holds any more ends at the server.
    func end(_ request: DulcetAccountConnectRequest)
}

/// How a new device ended up.
enum JoinArrival: Sendable {
    case signedIn(DulcetJoinedAccount)
    /// Address and name came over; the password is asked for, after "Is this your server?".
    case password(DulcetJoinedAccount)
}

extension JoinSession {
    enum ServerFailure: Error, Equatable {
        case notReached, approvedSomethingElse
        /// Something else answers at the server's address from here.
        case otherServer
        case busy
    }

    /// The joiner, once proven: takes the address, asks the server for its own key and has the helper approve that.
    /// The helper's key never travels.
    func signIn(as me: JoinDevice, with serving: any DulcetJoinServing) async throws -> JoinArrival {
        defer { close() }
        let offer = try await receiveServer(as: me.name)
        if offer.password {
            guard let url = offer.urls.first else { throw Failure.notUnderstood }
            // The helper may have hung up already; what came over stays.
            try? await finish(signedIn: true)
            return .password(.init(.init(serverURL: url, username: offer.user, password: "", allowLocalHTTP: Self.isPlain(url))))
        }
        let new: any DulcetNewDeviceAsking, code: String
        do { (new, code) = try await reach(offer, me, with: serving) } catch {
            try? await finish(signedIn: false)
            throw error
        }
        defer { Task { @MainActor in new.close() } }
        let approved: Bool?
        // It may have been approved before the line broke.
        do { approved = try await approve(code: code) } catch Failure.gone { approved = nil }
        guard approved != false else { throw Failure.refused }
        // The yes has been given by now. A helper that only says so doesn't keep us waiting.
        let timer = Task { try await Task.sleep(for: .seconds(20)); await new.close() }
        defer { timer.cancel() }
        do {
            let request = try await new.finish(username: offer.user)
            try? await finish(signedIn: true)
            return .signedIn(.init(request))
        } catch {
            try? await finish(signedIn: false)
            guard error as? DulcetDeviceProblem == .closed else { throw error }
            throw approved == nil ? Failure.gone as Error : ServerFailure.approvedSomethingElse
        }
    }

    /// The first address that answers as the server the helper means, and that server's code for this device's request.
    private func reach(_ offer: JoinServer, _ me: JoinDevice, with serving: any DulcetJoinServing) async throws -> (any DulcetNewDeviceAsking, String) {
        var why = ServerFailure.notReached
        for url in offer.urls where url.lowercased().hasPrefix("http") {
            let new = await serving.newDevice(serverURL: url, instanceID: offer.id)
            do { return (new, try await new.ask(name: me.name, kind: me.kind.rawValue)) }
            catch DulcetDeviceProblem.differentServer { why = .otherServer }
            catch DulcetDeviceProblem.busy { why = .busy }
            catch {}
            await new.close()
        }
        throw why
    }

    static func isPlain(_ url: String) -> Bool { !url.lowercased().hasPrefix("https://") }

    /// The helper, once proven: asks its person about the new device by name, and only after their yes hands over the address and
    /// approves its request. Nil: they said no. `instanceID` is nil where the server gives out no keys. `notIn` hears that the server
    /// doesn't take the helper itself any more.
    func letIn(username: String, addresses: [String], instanceID: String?, access: any DulcetDeviceAccess, notIn: @Sendable () async -> Void = {},
               ask: @Sendable (String) async -> Bool) async throws -> Outcome? {
        let name = try await joinerName()
        guard await ask(name) else { try? await refuse(); return nil }
        return try await hand(over: JoinServer(urls: addresses, id: instanceID ?? "", user: username, password: instanceID == nil)) { code in
            do {
                // What the person said yes to is what will stand in their list of devices.
                guard try await Self.clean(access.asking(code: code).name) == name else { try? await access.answer(code: code, letIn: false); return false }
                try await access.answer(code: code, letIn: true)
                return true
            } catch let problem as DulcetDeviceProblem {
                if problem == .signInAgain { await notIn() }
                // Without a clear no from the server it may have been a yes.
                return [.unreachable, .busy, .closed].contains(problem) ? nil : false
            } catch { return nil }
        }
    }
}

enum JoinHome {
    /// This device's own private addresses on Wi-Fi and cable: what a QR says.
    static func addresses() -> [String] {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0, let list else { return [] }
        defer { freeifaddrs(list) }
        return sequence(first: list, next: { $0.pointee.ifa_next }).compactMap { entry -> String? in
            let entry = entry.pointee
            guard let address = entry.ifa_addr, address.pointee.sa_family == UInt8(AF_INET),
                  entry.ifa_flags & UInt32(IFF_UP) != 0, String(cString: entry.ifa_name).hasPrefix("en") else { return nil }
            let own = address.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { withUnsafeBytes(of: $0.pointee.sin_addr) { IPv4Address(Data($0)) } }
            // 169.254 says nothing without its interface; an iPhone on a computer's cable has one too.
            return own.flatMap { JoinConnection.atHome(.ipv4($0)) && !$0.isLinkLocal ? "\($0)" : nil }
        }
    }
}
