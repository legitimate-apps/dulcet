import Foundation
import Security

@MainActor
public protocol DulcetCredentialStoring: AnyObject {
    var credentialGeneration: Int64 { get }
    func load() throws -> DulcetAccountConnectRequest?
    func save(_ request: DulcetAccountConnectRequest) throws
    func delete() throws
    /// Save under a fresh ID. The caller finishes with true only after retiring the old rows.
    func stageReplacement(_ request: DulcetAccountConnectRequest, id: String, serverIdentity: String,
                          replacing old: String) throws -> @MainActor (Bool) -> Void
    func stageSignOut(_ id: String) throws -> (@MainActor (Bool) -> Void)?
    func deleteRetiredAccount(_ id: String?) async throws
}

public extension DulcetCredentialStoring {
    var credentialGeneration: Int64 { 0 }

    func stageReplacement(_ request: DulcetAccountConnectRequest, id: String, serverIdentity: String,
                          replacing old: String) throws -> @MainActor (Bool) -> Void {
        throw DulcetCredentialStoreError.malformedRecord
    }

    func stageSignOut(_ id: String) throws -> (@MainActor (Bool) -> Void)? { nil }

    func deleteRetiredAccount(_ id: String?) async throws {
        if let id, let saved = self as? any DulcetSavedServerCredentialStoring {
            try saved.delete(providerInstanceID: id)
        } else {
            try delete()
        }
    }
}

/// Credential stores that persist the locally minted provider-instance identity with the account.
@MainActor
public protocol DulcetProviderInstanceCredentialStoring: DulcetCredentialStoring {
    var providerInstanceID: String? { get }
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String) throws
}

/// Saved server identifiers are local UUIDs; credentials and identity evidence stay in Keychain.
@MainActor
public protocol DulcetSavedServerCredentialStoring: DulcetProviderInstanceCredentialStoring {
    var savedProviderInstanceIDs: [String] { get }
    var serverIdentity: String { get }
    func load(providerInstanceID: String) throws -> DulcetAccountConnectRequest
    func serverIdentity(providerInstanceID: String) throws -> String
    func activate(providerInstanceID: String) throws
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String, serverIdentity: String) throws
    func delete(providerInstanceID: String) throws
}

/// Keeps the session an administrator's settings page signs in with: one token of Dulcet API, for the
/// credentials the account has now. It goes when they change or the account is removed.
@MainActor
public protocol DulcetServerSessionStoring: AnyObject {
    func serverSession(providerInstanceID: String) -> String?
    /// Nil removes it. It is not kept for an account that is no longer saved.
    func saveServerSession(_ session: String?, providerInstanceID: String)
}

public enum DulcetCredentialStoreError: Error, Equatable {
    case credentialMissing
    case interactionNotAllowed
    case malformedRecord
    case missingDataProtectionKeychainEntitlement
    case unexpectedStatus(OSStatus)

    public var isInteractionNotAllowed: Bool {
        self == .interactionNotAllowed || self == .unexpectedStatus(errSecInteractionNotAllowed)
    }
}

/// One active account stored as a generic-password item keyed by a non-secret local UUID.
@MainActor
public final class DulcetKeychainCredentialStore: DulcetSavedServerCredentialStoring {
    public static let productionService = "com.legitimateapps.dulcet"

    private let service: String
    private let defaults: UserDefaults
    private let activeAccountKey: String
    public private(set) var credentialGeneration: Int64 = 0

    public var activeAccountID: String? {
        defaults.string(forKey: activeAccountKey)
    }

    public init(
        service: String = DulcetKeychainCredentialStore.productionService,
        defaults: UserDefaults = .standard,
        activeAccountKey: String = "com.legitimateapps.dulcet.active-account-id"
    ) {
        self.service = service
        self.defaults = defaults
        self.activeAccountKey = activeAccountKey
    }

    private var savedAccountsKey: String { activeAccountKey + ".saved" }
    public var savedProviderInstanceIDs: [String] {
        staging == nil && defaults.object(forKey: removalKey) != nil ? [] : savedIDs
    }
    private var savedIDs: [String] {
        var ids = defaults.stringArray(forKey: savedAccountsKey) ?? []
        if let activeAccountID, !ids.contains(activeAccountID) { ids.append(activeAccountID) }
        return ids
    }
    public var serverIdentity: String {
        guard let activeAccountID else { return "" }
        return (try? serverIdentity(providerInstanceID: activeAccountID)) ?? ""
    }
    public func load(providerInstanceID: String) throws -> DulcetAccountConnectRequest {
        try recoverRemoval()
        guard cleanup[providerInstanceID] == nil else { throw DulcetCredentialStoreError.credentialMissing }
        return try loadRecord(accountID: providerInstanceID).request
    }
    public func serverIdentity(providerInstanceID: String) throws -> String {
        try loadRecord(accountID: providerInstanceID).serverIdentity
    }
    public func activate(providerInstanceID: String) throws {
        try recoverRemoval()
        guard savedProviderInstanceIDs.contains(providerInstanceID) else { throw DulcetCredentialStoreError.credentialMissing }
        let record = try loadRecord(accountID: providerInstanceID)
        defaults.set(providerInstanceID, forKey: activeAccountKey)
        credentialGeneration = record.credentialGeneration
    }

    public func load() throws -> DulcetAccountConnectRequest? {
        try recoverRemoval()
        guard let accountID = defaults.string(forKey: activeAccountKey) else {
            credentialGeneration = 0
            return nil
        }
        let record = try loadRecord(accountID: accountID)
        credentialGeneration = record.credentialGeneration
        return record.request
    }

    private func loadRecord(accountID: String) throws -> CredentialRecord {
        var result: CFTypeRef?
        var query = baseQuery(accountID: accountID)
        query[kSecReturnData as String] = kCFBooleanTrue
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status != errSecItemNotFound else {
            throw DulcetCredentialStoreError.credentialMissing
        }
        guard status == errSecSuccess else {
            throw storeError(for: status)
        }
        guard let data = result as? Data,
              let record = try? JSONDecoder().decode(CredentialRecord.self, from: data) else {
            throw DulcetCredentialStoreError.malformedRecord
        }
        return record
    }

    public var providerInstanceID: String? {
        defaults.string(forKey: activeAccountKey)
    }

    public func save(_ request: DulcetAccountConnectRequest) throws {
        try save(
            request,
            providerInstanceID: defaults.string(forKey: activeAccountKey) ?? UUID().uuidString
        )
    }

    public func save(
        _ request: DulcetAccountConnectRequest,
        providerInstanceID: String
    ) throws {
        try save(request, providerInstanceID: providerInstanceID,
                 serverIdentity: (try? serverIdentity(providerInstanceID: providerInstanceID)) ?? "")
    }

    public func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String, serverIdentity: String) throws {
        guard defaults.object(forKey: removalKey) == nil, cleanup[providerInstanceID] == nil else {
            throw DulcetCredentialStoreError.interactionNotAllowed
        }
        let generation = try write(request, accountID: providerInstanceID, serverIdentity: serverIdentity)
        makeActive(providerInstanceID, generation: generation)
    }

    private func write(_ request: DulcetAccountConnectRequest, accountID: String, serverIdentity: String) throws -> Int64 {
        precondition(!accountID.isEmpty)
        let previous = try? loadRecord(accountID: accountID)
        let nextGeneration: Int64
        if previous?.request == request {
            nextGeneration = previous?.credentialGeneration ?? 0
        } else if let previous, previous.credentialGeneration < Int64.max {
            nextGeneration = previous.credentialGeneration + 1
        } else {
            nextGeneration = 1
        }
        let data = try JSONEncoder().encode(CredentialRecord(
            request,
            credentialGeneration: nextGeneration, serverIdentity: serverIdentity
        ))
        let query = baseQuery(accountID: accountID)
        let update: [String: Any] = [kSecValueData as String: data]
        let updateStatus = SecItemUpdate(query as CFDictionary, update as CFDictionary)

        let finalStatus: OSStatus
        if updateStatus == errSecItemNotFound {
            var item = query
            item[kSecValueData as String] = data
            item[kSecAttrAccessible as String] =
                kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            finalStatus = SecItemAdd(item as CFDictionary, nil)
        } else {
            finalStatus = updateStatus
        }
        guard finalStatus == errSecSuccess else {
            throw storeError(for: finalStatus)
        }
        if previous?.request != request { saveServerSession(nil, providerInstanceID: accountID) }
        return nextGeneration
    }

    private func makeActive(_ accountID: String, generation: Int64) {
        var ids = savedIDs
        if !ids.contains(accountID) { ids.append(accountID) }
        defaults.set(ids, forKey: savedAccountsKey)
        defaults.set(accountID, forKey: activeAccountKey)
        credentialGeneration = generation
    }

    private struct Removal: Codable {
        let old: String
        let next: String?
        var downloads: [String]?
        var committed: Bool?
    }

    private var removalKey: String { activeAccountKey + ".replacement" }
    private var hasRows: (@MainActor (String) -> Bool?)?
    private var cleanFiles: (@MainActor (String, [String]) async -> Bool)?
    private var staging: Removal?
    private var cleaning = Set<String>()
    private var cleanupKey: String { activeAccountKey + ".cleanup" }
    private var cleanup: [String: [String]] {
        get { defaults.dictionary(forKey: cleanupKey) as? [String: [String]] ?? [:] }
        set { defaults.set(newValue.isEmpty ? nil : newValue, forKey: cleanupKey) }
    }

    public func trackRemovals(hasRows: @escaping @MainActor (String) -> Bool?,
                              cleanFiles: @escaping @MainActor (String, [String]) async -> Bool) {
        self.hasRows = hasRows
        self.cleanFiles = cleanFiles
        try? recoverRemoval()
    }

    private func persist(_ removal: Removal) throws {
        defaults.set(try PropertyListEncoder().encode(removal), forKey: removalKey)
        guard defaults.synchronize() else { throw DulcetCredentialStoreError.malformedRecord }
    }

    private func recoverRemoval() throws {
        guard staging == nil else { return }
        guard defaults.object(forKey: removalKey) != nil else {
            if defaults.object(forKey: cleanupKey) != nil { cleanRetiredAccounts() }
            return
        }
        let removal: Removal
        if let pair = defaults.stringArray(forKey: removalKey), pair.count == 2 {
            removal = Removal(old: pair[0], next: pair[1], downloads: [])
        } else if let data = defaults.data(forKey: removalKey) {
            removal = try PropertyListDecoder().decode(Removal.self, from: data)
        } else { throw DulcetCredentialStoreError.malformedRecord }
        if let committed = removal.committed {
            finish(removal, committed: committed)
        } else if removal.downloads == nil {
            // The new credential may not even have been written. Deletion never began.
            finish(removal, committed: false)
        } else {
            guard let remains = hasRows?(removal.old) else { throw DulcetCredentialStoreError.interactionNotAllowed }
            finish(removal, committed: !remains)
        }
    }

    public func stageSignOut(_ id: String) throws -> (@MainActor (Bool) -> Void)? {
        try stage(Removal(old: id, next: nil))
        return { [self] committed in finishStaging(committed) }
    }

    public func stageReplacement(_ request: DulcetAccountConnectRequest, id: String, serverIdentity: String,
                                 replacing old: String) throws -> @MainActor (Bool) -> Void {
        try stage(Removal(old: old, next: id))
        do {
            let generation = try write(request, accountID: id, serverIdentity: serverIdentity)
            return { [self] committed in finishStaging(committed, generation: generation) }
        } catch {
            finishStaging(false)
            throw error
        }
    }

    private func stage(_ removal: Removal) throws {
        try recoverRemoval()
        guard defaults.object(forKey: removalKey) == nil else { throw DulcetCredentialStoreError.interactionNotAllowed }
        if let id = removal.next {
            guard id != removal.old, !savedProviderInstanceIDs.contains(id), cleanup[id] == nil else {
                throw DulcetCredentialStoreError.malformedRecord
            }
        }
        try persist(removal)
        staging = removal
    }

    /// Writers are stopped. Only these names can be unlinked, even if the next database is empty.
    public func beginDeletion(_ id: String, downloads: [String]) throws {
        guard var removal = staging, removal.old == id else { throw DulcetCredentialStoreError.malformedRecord }
        removal.downloads = downloads
        try persist(removal)
        staging = removal
    }

    private func finishStaging(_ committed: Bool, generation: Int64 = 0) {
        guard let removal = staging else { return }
        staging = nil
        finish(removal, committed: committed, generation: generation)
    }

    private func finish(_ removal: Removal, committed: Bool, generation: Int64 = 0) {
        // A decision from the older single record must never reactivate a replacement.
        if committed, removal.committed == nil {
            DulcetQueueFeeder.forget(removal.old, in: defaults)
            if activeAccountID == removal.old, service == Self.productionService {
                DulcetPageFiles.production()?.removeAll()
            }
            forget(removal.old)
            if let next = removal.next { makeActive(next, generation: generation) }
        }
        if committed { cleanup[removal.old] = removal.downloads ?? [] }
        else if let next = removal.next { cleanup[next] = [] }
        defaults.removeObject(forKey: removalKey)
        cleanRetiredAccounts()
    }

    private func cleanRetiredAccounts() {
        guard defaults.synchronize() else { return }
        for (retired, names) in cleanup where cleaning.insert(retired).inserted {
            Task {
                defer { cleaning.remove(retired) }
                let deleted = await Task.detached(priority: .utility) { [service] in
                    [retired, retired + ".server-session"].allSatisfy { key in
                        let status = SecItemDelete(Self.baseQuery(service: service, accountID: key) as CFDictionary)
                        return status == errSecSuccess || status == errSecItemNotFound
                    }
                }.value
                if await cleanFiles?(retired, names) == true, deleted { cleanup[retired] = nil }
            }
        }
    }

    public func delete() throws {
        guard let accountID = defaults.string(forKey: activeAccountKey) else {
            credentialGeneration = 0
            return
        }
        try delete(providerInstanceID: accountID)
    }

    public func delete(providerInstanceID accountID: String) throws {
        saveServerSession(nil, providerInstanceID: accountID)
        let status = SecItemDelete(baseQuery(accountID: accountID) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw storeError(for: status)
        }
        forget(accountID)
    }

    public func deleteRetiredAccount(_ id: String?) async throws {
        // A staged removal withdraws the old ID and starts cleanup together.
        if staging == nil, let id = id ?? activeAccountID { try delete(providerInstanceID: id) }
    }

    private func forget(_ accountID: String) {
        defaults.set(savedIDs.filter { $0 != accountID }, forKey: savedAccountsKey)
        if activeAccountID == accountID {
            defaults.removeObject(forKey: activeAccountKey)
            credentialGeneration = 0
        }
    }

    private func baseQuery(accountID: String) -> [String: Any] {
        Self.baseQuery(service: service, accountID: accountID)
    }

    private nonisolated static func baseQuery(service: String, accountID: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: accountID,
            kSecAttrSynchronizable as String: kCFBooleanFalse as Any,
            kSecUseDataProtectionKeychain as String: kCFBooleanTrue as Any,
        ]
    }

    private func storeError(for status: OSStatus) -> DulcetCredentialStoreError {
        if status == errSecMissingEntitlement {
            return .missingDataProtectionKeychainEntitlement
        }
        if status == errSecInteractionNotAllowed {
            return .interactionNotAllowed
        }
        return .unexpectedStatus(status)
    }
}

extension DulcetKeychainCredentialStore: DulcetServerSessionStoring {
    /// Beside the account's own item, under a name no account has.
    private func sessionQuery(_ accountID: String) -> [String: Any] { baseQuery(accountID: accountID + ".server-session") }

    public func serverSession(providerInstanceID: String) -> String? {
        var query = sessionQuery(providerInstanceID)
        query[kSecReturnData as String] = kCFBooleanTrue
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess, let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    public func saveServerSession(_ session: String?, providerInstanceID: String) {
        let query = sessionQuery(providerInstanceID)
        guard let session, savedProviderInstanceIDs.contains(providerInstanceID) else {
            _ = SecItemDelete(query as CFDictionary)
            return
        }
        let data = Data(session.utf8)
        guard SecItemUpdate(query as CFDictionary, [kSecValueData as String: data] as CFDictionary) == errSecItemNotFound else { return }
        var item = query
        item[kSecValueData as String] = data
        item[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        _ = SecItemAdd(item as CFDictionary, nil)
    }
}

// Every other type in this module that holds a password carries the same redaction trio, so that
// interpolating one cannot disclose it. CredentialRecord is `private` and is currently only encoded
// to and decoded from the Keychain, never logged — this is defence in depth, not a fix for a live
// leak. Without it, default synthesized reflection on a Codable struct prints every stored property,
// so the first `"\(record)"` anyone writes would disclose the password with no warning.
private struct CredentialRecord: Codable, CustomStringConvertible, CustomDebugStringConvertible,
                                 CustomReflectable {
    let serverURL: String
    let username: String
    let password: String
    let allowLocalHTTP: Bool
    let credentialGeneration: Int64
    let serverIdentity: String

    init(_ request: DulcetAccountConnectRequest, credentialGeneration: Int64, serverIdentity: String) {
        serverURL = request.serverURL
        username = request.username
        password = request.password
        allowLocalHTTP = request.allowLocalHTTP
        self.credentialGeneration = credentialGeneration
        self.serverIdentity = serverIdentity
    }

    private enum CodingKeys: String, CodingKey {
        case serverURL, username, password, allowLocalHTTP, credentialGeneration, serverIdentity
    }

    init(from decoder: any Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        serverURL = try values.decode(String.self, forKey: .serverURL)
        username = try values.decode(String.self, forKey: .username)
        password = try values.decode(String.self, forKey: .password)
        allowLocalHTTP = try values.decode(Bool.self, forKey: .allowLocalHTTP)
        serverIdentity = try values.decodeIfPresent(String.self, forKey: .serverIdentity) ?? ""
        credentialGeneration = try values.decodeIfPresent(
            Int64.self,
            forKey: .credentialGeneration
        ) ?? 0
    }

    var request: DulcetAccountConnectRequest {
        DulcetAccountConnectRequest(
            serverURL: serverURL,
            username: username,
            password: password,
            allowLocalHTTP: allowLocalHTTP
        )
    }

    var description: String { "CredentialRecord(<redacted>)" }

    var debugDescription: String { description }

    var customMirror: Mirror {
        Mirror(
            self,
            children: [("credentialRecord", "<redacted>" as Any)],
            displayStyle: .struct
        )
    }
}
