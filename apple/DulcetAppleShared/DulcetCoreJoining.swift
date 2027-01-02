import DulcetCore
import DulcetKit
import Foundation

/// The core's part in letting devices in: what a new one asks the server for, and what a signed-in one can do about the others.
@MainActor
final class DulcetCoreJoining: DulcetJoinServing {
    private let credentials: any DulcetProviderInstanceCredentialStoring
    private let connections: any DulcetAccountConnectionsManaging

    init(credentials: any DulcetProviderInstanceCredentialStoring, connections: any DulcetAccountConnectionsManaging) {
        self.credentials = credentials; self.connections = connections
    }

    func newDevice(serverURL: String, instanceID: String) -> any DulcetNewDeviceAsking { NewDevice(serverURL: serverURL, instanceID: instanceID) }

    func account() -> (username: String, addresses: [String], access: any DulcetDeviceAccess)? {
        guard credentials.providerInstanceID != nil, let request = try? credentials.load() else { return nil }
        // The address in use first, then those the person added: a new device takes the first one it reaches.
        let routes = (connections.restore()?.routes ?? []).filter { !$0.removed }.sorted { $0.selected && !$1.selected }.map(\.address)
        var addresses: [String] = []
        for address in routes + [request.serverURL] where !addresses.contains(address) { addresses.append(address) }
        return (request.username, addresses, Access(request))
    }

    var hasAccount: Bool { credentials.providerInstanceID != nil && (try? credentials.load()) != nil }

    func end(_ request: DulcetAccountConnectRequest) { Access(request).leave() }

    nonisolated private static func allowsPlain(_ url: String) -> Bool { !url.lowercased().hasPrefix("https://") }

    nonisolated fileprivate static func result<Dto: AnyObject, Value>(_ outcome: AppleDeviceAccessOutcome<Dto>, _ map: (Dto) -> Value) -> Result<Value, any Error> {
        outcome.value.map { .success(map($0)) } ?? .failure(problem(outcome.errorKind))
    }
    nonisolated fileprivate static func problem(_ kind: String?) -> DulcetDeviceProblem { kind.flatMap(DulcetDeviceProblem.init) ?? .failed }

    private final class NewDevice: DulcetNewDeviceAsking {
        private let client: AppleNewDeviceClient

        init(serverURL: String, instanceID: String) {
            client = AppleNewDeviceClient(serverUrl: serverURL, instanceId: instanceID, allowLocalHttp: allowsPlain(serverURL))
        }
        func ask(name: String, kind: String) async throws -> String {
            try await withCheckedThrowingContinuation { done in client.ask(name: name, kind: kind) { done.resume(with: result($0) { $0 as String }) } }
        }
        func finish(username: String) async throws -> DulcetAccountConnectRequest {
            try await withCheckedThrowingContinuation { done in
                client.finish(username: username) { outcome in
                    done.resume(with: result(outcome) {
                        DulcetAccountConnectRequest(serverURL: $0.serverUrl, username: $0.username, password: $0.secret, allowLocalHTTP: allowsPlain($0.serverUrl))
                    })
                }
            }
        }
        func close() { client.close() }
    }

    private final class Access: DulcetDeviceAccess {
        private let client: AppleDeviceAccessClient

        init(_ request: DulcetAccountConnectRequest) {
            client = AppleDeviceAccessClient(account: AppleServerAdminAccount(
                normalizedBaseUrl: request.serverURL, username: request.username, password: request.password,
                allowLocalHttp: request.allowLocalHTTP, deviceName: "Dulcet on \(DulcetJoinModel.thisDevice)", savedSession: nil))
        }
        func offeredBy() async throws -> String {
            try await withCheckedThrowingContinuation { done in client.offeredBy { done.resume(with: result($0) { $0 as String }) } }
        }
        func check() async throws -> String {
            try await withCheckedThrowingContinuation { done in client.check { done.resume(with: result($0) { $0 as String }) } }
        }
        func asking(code: String) async throws -> (name: String, kind: String) {
            try await withCheckedThrowingContinuation { done in client.asking(code: code) { done.resume(with: result($0) { ($0.name, $0.kind) }) } }
        }
        func answer(code: String, letIn: Bool) async throws {
            try await finished { client.answer(code: code, letIn: letIn, completion: $0) }
        }
        func devices() async throws -> [DulcetOwnDevice] {
            try await withCheckedThrowingContinuation { done in
                client.devices { outcome in
                    done.resume(with: result(outcome) { list in
                        (list as? [AppleOwnDeviceDto] ?? []).map {
                            DulcetOwnDevice(id: $0.id, name: $0.name, kind: JoinKind(rawValue: $0.kind), letInBy: $0.letInBy, letInByID: $0.letInById,
                                            added: Self.date($0.addedAt), lastUsed: Self.date($0.lastUsedAt), isThisOne: $0.isThisOne)
                        }
                    })
                }
            }
        }
        func remove(_ id: String) async throws { try await finished { client.remove(id: id, completion: $0) } }
        func close() { client.close() }
        func leave() { client.leave() }

        private func finished(_ work: (@escaping (String?) -> Void) -> Void) async throws {
            let kind: String? = await withCheckedContinuation { done in work { done.resume(returning: $0) } }
            if let kind { throw problem(kind) }
        }
        private static func date(_ text: String?) -> Date? {
            text.flatMap { (try? Date($0, strategy: .iso8601.year().month().day().time(includingFractionalSeconds: true))) ?? (try? Date($0, strategy: .iso8601)) }
        }
    }
}
