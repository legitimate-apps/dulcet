#if os(macOS) || os(iOS)
import DulcetCore
import DulcetKit
import Foundation
#if os(iOS)
import UIKit
#endif

/// The server's own settings (Dulcet API's administrator calls) for the account now signed in.
@MainActor
final class DulcetCoreServerAdministration: DulcetServerAdministering {
    private let client: AppleServerAdminClient

    static func model(credentialStore: any DulcetProviderInstanceCredentialStoring) -> DulcetServerAdminModel {
        DulcetServerAdminModel {
            let sessions = credentialStore as? any DulcetServerSessionStoring
            guard let id = credentialStore.providerInstanceID, let request = try? credentialStore.load() else { return nil }
            return .init(id: "\(id)#\(credentialStore.credentialGeneration)") {
                DulcetCoreServerAdministration(id: id, request: request, sessions: sessions)
            }
        }
    }

    private init(id: String, request: DulcetAccountConnectRequest, sessions: (any DulcetServerSessionStoring)?) {
        let account = AppleServerAdminAccount(
            normalizedBaseUrl: request.serverURL, username: request.username, password: request.password,
            allowLocalHttp: request.allowLocalHTTP, deviceName: "Dulcet on \(Self.device)",
            savedSession: sessions?.serverSession(providerInstanceID: id))
        client = AppleServerAdminClient(account: account) { [weak sessions] session in
            MainActor.assumeIsolated { sessions?.saveServerSession(session, providerInstanceID: id) }
        }
    }

    private static var device: String {
#if os(iOS)
        UIDevice.current.userInterfaceIdiom == .pad ? "iPad" : "iPhone"
#else
        "Mac"
#endif
    }

    func available() async -> Bool {
        await withCheckedContinuation { done in client.available { done.resume(returning: $0.boolValue) } }
    }

    func signIn(password: String) async throws {
        let problem: String? = await withCheckedContinuation { done in client.signIn(password: password) { done.resume(returning: $0) } }
        if let problem { throw Self.problem(problem) }
    }

    func load() async throws -> DulcetServerAdminState { try await state { client.load(completion: $0) } }

    func setDelivery(to: String, approval: Bool) async throws -> DulcetServerAdminState {
        try await state { client.setDelivery(to: to, approval: approval, completion: $0) }
    }

    func connectLidarr(_ change: DulcetServerLidarrChange, approval: Bool) async throws -> DulcetServerAdminState {
        try await state { client.connectLidarr(change: Self.core(change), approval: approval, completion: $0) }
    }

    func testLidarr(_ change: DulcetServerLidarrChange) async throws -> DulcetServerLidarrTest {
        try await withCheckedThrowingContinuation { done in
            client.testLidarr(change: Self.core(change)) { outcome in
                done.resume(with: Self.result(outcome) { test in
                    func profiles(_ all: [AppleServerProfileDto]) -> [DulcetServerProfile] { all.map { .init(id: Int($0.id), name: $0.name) } }
                    return DulcetServerLidarrTest(problem: test.problem, folders: test.rootFolders,
                        qualities: profiles(test.qualityProfiles), metadata: profiles(test.metadataProfiles))
                })
            }
        }
    }

    func setPublishesPlaylists(_ on: Bool, userID: String) async throws -> DulcetServerPerson {
        try await withCheckedThrowingContinuation { done in
            client.setPublishesPlaylists(userId: userID, on: on) { done.resume(with: Self.result($0, Self.person)) }
        }
    }

    func setAlbum(_ releaseGroup: String, wishID: String) async throws -> DulcetServerAdminState {
        try await state { client.setAlbum(wishId: wishID, releaseGroupId: releaseGroup, completion: $0) }
    }

    func close() { client.close() }
    func end() { client.end() }

    private func state(_ ask: (@escaping (AppleServerAdminOutcome<AppleServerAdminStateDto>) -> Void) -> Void) async throws -> DulcetServerAdminState {
        try await withCheckedThrowingContinuation { done in
            ask { outcome in
                done.resume(with: Self.result(outcome) { state in
                    DulcetServerAdminState(deliversTo: state.deliversTo, approval: state.approval, deliverySetAtStart: state.deliverySetAtStart,
                        lidarr: state.lidarr.map {
                            DulcetServerLidarr(url: $0.url, hasKey: $0.hasKey, rootFolder: $0.rootFolder,
                                qualityProfile: $0.qualityProfile?.intValue, metadataProfile: $0.metadataProfile?.intValue, setAtStart: $0.setAtStart)
                        }, people: state.people.map(Self.person),
                        unmatched: state.unmatched.map { DulcetServerUnmatchedAlbum(id: $0.wishId, title: $0.title, artist: $0.artist) })
                })
            }
        }
    }

    nonisolated private static func result<Dto: AnyObject, Value>(_ outcome: AppleServerAdminOutcome<Dto>, _ map: (Dto) -> Value) -> Result<Value, any Error> {
        outcome.value.map { .success(map($0)) } ?? .failure(problem(outcome.errorKind))
    }

    nonisolated private static func problem(_ kind: String?) -> DulcetServerAdminProblem { kind.flatMap(DulcetServerAdminProblem.init) ?? .refused }

    nonisolated private static func person(_ person: AppleServerPersonDto) -> DulcetServerPerson {
        DulcetServerPerson(id: person.id, name: person.name, isAdmin: person.isAdmin, publishesPlaylists: person.publishesPlaylists?.boolValue)
    }

    private static func core(_ change: DulcetServerLidarrChange) -> AppleServerLidarrChange {
        AppleServerLidarrChange(url: change.url, apiKey: change.key, rootFolder: change.folder,
            qualityProfile: change.quality.map { KotlinInt(int: Int32($0)) }, metadataProfile: change.metadata.map { KotlinInt(int: Int32($0)) })
    }
}
#endif
