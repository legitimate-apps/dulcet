import Foundation
import Security
import XCTest
import DulcetKit

#if os(iOS)
import UIKit
#endif

@MainActor
final class DulcetKeychainAttributeTests: XCTestCase {
#if os(iOS)
    func testProductionSaveRecordsDeviceOnlyNonSynchronizableAttributesOnIOSSimulator() throws {
        XCTAssertEqual(Bundle.main.bundleIdentifier, "com.legitimateapps.dulcet.dev")
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .phone)
        try assertProductionSaveRecordsExpectedAttributes()
    }

    func testProductionSaveRecordsDeviceOnlyNonSynchronizableAttributesOnIPadOSSimulator() throws {
        XCTAssertEqual(Bundle.main.bundleIdentifier, "com.legitimateapps.dulcet.dev")
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .pad)
        try assertProductionSaveRecordsExpectedAttributes()
    }
#elseif os(tvOS)
    func testProductionSaveRecordsDeviceOnlyNonSynchronizableAttributesOnTVOSSimulator() throws {
        XCTAssertEqual(Bundle.main.bundleIdentifier, "com.legitimateapps.dulcet.dev")
        try assertProductionSaveRecordsExpectedAttributes()
    }
#endif

    func testInterruptedRemovalFollowsTheTransaction() throws {
        for (replace, committed) in [(false, false), (false, true), (true, false), (true, true)] {
            let service = "com.legitimateapps.dulcet.keychain-tests." + UUID().uuidString
            let defaults = try XCTUnwrap(UserDefaults(suiteName: service))
            defer {
                SecItemDelete(deleteQuery(service: service) as CFDictionary)
                defaults.removePersistentDomain(forName: service)
            }
            let old = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "old", password: "one", allowLocalHTTP: false)
            let new = DulcetAccountConnectRequest(serverURL: old.serverURL, username: "new", password: "two", allowLocalHTTP: false)
            let store = DulcetKeychainCredentialStore(service: service, defaults: defaults)
            try store.save(old, providerInstanceID: "old")
            if replace {
                _ = try store.stageReplacement(new, id: "new", serverIdentity: "new", replacing: "old")
                XCTAssertEqual(try store.load(providerInstanceID: "new"), new)
            } else {
                _ = try store.stageSignOut("old")
            }
            try store.beginDeletion("old", downloads: [])
            XCTAssertEqual(try store.load(), old)
            let reopened = DulcetKeychainCredentialStore(service: service, defaults: defaults)
            reopened.trackRemovals(hasRows: { _ in !committed }, cleanFiles: { _, _ in true })
            XCTAssertEqual(try reopened.load(), committed ? (replace ? new : nil) : old)
            XCTAssertEqual(reopened.savedProviderInstanceIDs, committed ? (replace ? ["new"] : []) : ["old"])
            if committed || replace {
                let retired = committed ? "old" : "new"
                XCTAssertThrowsError(try reopened.save(new, providerInstanceID: retired))
                XCTAssertThrowsError(try reopened.stageReplacement(new, id: retired, serverIdentity: "", replacing: "other"))
            }
        }
    }

    func testUnfinishedCleanupLeavesOtherAccountsFreeToSignOut() async throws {
        let service = "com.legitimateapps.dulcet.keychain-tests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: service))
        defer {
            SecItemDelete(deleteQuery(service: service) as CFDictionary)
            defaults.removePersistentDomain(forName: service)
        }
        let store = DulcetKeychainCredentialStore(service: service, defaults: defaults, activeAccountKey: "active")
        var attempted = Set<String>()
        store.trackRemovals(hasRows: { _ in false }, cleanFiles: { id, _ in
            attempted.insert(id)
            return id != "a"
        })
        for id in ["a", "b"] {
            try store.save(.init(serverURL: "https://music.example.invalid", username: id, password: "one", allowLocalHTTP: false), providerInstanceID: id)
            let finish = try XCTUnwrap(store.stageSignOut(id))
            try store.beginDeletion(id, downloads: [id])
            finish(true)
            XCTAssertNil(try store.load())
        }
        for _ in 0..<200 where attempted.count < 2 { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(attempted, ["a", "b"])
        XCTAssertEqual(defaults.dictionary(forKey: "active.cleanup") as? [String: [String]], ["a": ["a"]])
    }

    private func assertProductionSaveRecordsExpectedAttributes() throws {
        let identifier = UUID().uuidString
        let suiteName = "com.legitimateapps.dulcet.keychain-tests.\(identifier)"
        let productionService = "com.legitimateapps.dulcet.keychain-tests.production.\(identifier)"
        let controlService = "com.legitimateapps.dulcet.keychain-tests.control.\(identifier)"
        let activeAccountKey = "active-account"
        let controlAccount = "wrong-accessibility-control"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let store = DulcetKeychainCredentialStore(
            service: productionService,
            defaults: defaults,
            activeAccountKey: activeAccountKey
        )
        defer {
            try? store.delete()
            SecItemDelete(deleteQuery(service: productionService) as CFDictionary)
            SecItemDelete(deleteQuery(service: controlService) as CFDictionary)
            defaults.removePersistentDomain(forName: suiteName)
        }

        let controlAddStatus = SecItemAdd([
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: controlService,
            kSecAttrAccount as String: controlAccount,
            kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            kSecAttrSynchronizable as String: kCFBooleanFalse as Any,
            kSecUseDataProtectionKeychain as String: kCFBooleanTrue as Any,
            kSecValueData as String: Data("attribute-readback-control".utf8),
        ] as CFDictionary, nil)
        XCTAssertEqual(controlAddStatus, errSecSuccess)

        let controlQuery = attributeQuery(service: controlService, account: controlAccount)
        XCTAssertNil(controlQuery[kSecAttrAccessible as String])
        XCTAssertEqual(
            controlQuery[kSecAttrSynchronizable as String] as? String,
            kSecAttrSynchronizableAny as String
        )
        let controlAttributes = try copyAttributes(using: controlQuery)
        XCTAssertEqual(
            controlAttributes[kSecAttrAccessible as String] as? String,
            kSecAttrAccessibleWhenUnlockedThisDeviceOnly as String
        )
        XCTAssertNotEqual(
            controlAttributes[kSecAttrAccessible as String] as? String,
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
        )

        try store.save(DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid",
            username: "attribute-test-user",
            password: "attribute-test-password",
            allowLocalHTTP: false
        ))

        let savedAccount = try XCTUnwrap(
            defaults.string(forKey: activeAccountKey),
            "The production save path did not publish its active-account marker"
        )
        let savedQuery = attributeQuery(service: productionService, account: savedAccount)
        XCTAssertNil(savedQuery[kSecAttrAccessible as String])
        XCTAssertEqual(
            savedQuery[kSecAttrSynchronizable as String] as? String,
            kSecAttrSynchronizableAny as String
        )
        let savedAttributes = try copyAttributes(using: savedQuery)
        XCTAssertEqual(savedAttributes[kSecAttrService as String] as? String, productionService)
        XCTAssertEqual(savedAttributes[kSecAttrAccount as String] as? String, savedAccount)
        XCTAssertEqual(
            savedAttributes[kSecAttrAccessible as String] as? String,
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
        )
        XCTAssertEqual(
            (savedAttributes[kSecAttrSynchronizable as String] as? NSNumber)?.boolValue,
            false
        )
    }

    private func attributeQuery(service: String, account: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrSynchronizable as String: kSecAttrSynchronizableAny,
            kSecUseDataProtectionKeychain as String: kCFBooleanTrue as Any,
            kSecReturnAttributes as String: kCFBooleanTrue as Any,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
    }

    private func copyAttributes(using query: [String: Any]) throws -> [String: Any] {
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        XCTAssertEqual(status, errSecSuccess)
        return try XCTUnwrap(result as? [String: Any])
    }

    private func deleteQuery(service: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrSynchronizable as String: kSecAttrSynchronizableAny,
            kSecUseDataProtectionKeychain as String: kCFBooleanTrue as Any,
        ]
    }
}
