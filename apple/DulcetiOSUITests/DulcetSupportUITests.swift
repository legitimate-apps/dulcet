import StoreKitTest
import XCTest

/// Supporting Dulcet (spec §18.13), driven through Settings against Xcode's local App Store
/// (`DulcetStoreKit/Dulcet.storekit`): nothing here reaches Apple or charges anyone.
final class DulcetSupportUITests: XCTestCase {
    private var session: SKTestSession!

    @MainActor
    override func setUp() async throws {
        continueAfterFailure = false
        session = try await Self.localStore()
    }

    override func tearDown() {
        // There is none when the store never opened.
        session?.resetToDefaultState()
        session?.clearTransactions()
        super.tearDown()
    }

    /// The local App Store with no purchases in it, answering without its own dialogs.
    /// `selling: false` is the same store with nothing on its shelves.
    ///
    /// The store takes no session for an app that has never run on this simulator, however long one
    /// waits, and the session says so only in the log. Once the app has run, a new session is taken at
    /// once, but one made before that stays dead. So a session is handed out only when it answers.
    @MainActor
    static func localStore(selling: Bool = true) async throws -> SKTestSession {
        var file = try XCTUnwrap(Bundle(for: DulcetSupportUITests.self).url(forResource: "Dulcet", withExtension: "storekit"))
        if !selling {
            var store = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
            for shelf in ["products", "nonRenewingSubscriptions", "subscriptionGroups"] { store[shelf] = [Any]() }
            file = FileManager.default.temporaryDirectory.appending(path: "Nothing.storekit")
            try JSONSerialization.data(withJSONObject: store).write(to: file)
        }
        if let session = try openStore(file) { return session }
        let app = launchSignedIn()
        defer { app.terminate() }
        let deadline = Date.now + 30
        while Date.now < deadline {
            if let session = try openStore(file) { return session }
            try await Task.sleep(for: .milliseconds(500))
        }
        throw LocalStoreDidNotOpen()
    }

    private struct LocalStoreDidNotOpen: Error, CustomStringConvertible {
        let description = "Xcode's local App Store took no test session in 30 seconds, although the app had been opened. Nothing can be bought in this test."
    }

    /// A cleared session, or nil when the store did not take it: it then has no storefront and keeps
    /// no setting.
    private static func openStore(_ file: URL) throws -> SKTestSession? {
        let session = try SKTestSession(contentsOf: file)
        session.resetToDefaultState()
        session.clearTransactions()
        session.disableDialogs = true
        return session.disableDialogs && !session.storefront.isEmpty ? session : nil
    }

    /// The whole life of the page: the ask, a monthly plan, its end while the app is away, a tip that
    /// waits for approval, and its refund. The local store sends the app nothing for a refund; it is
    /// read from the purchase history when the app comes back.
    @MainActor
    func testSupportingDulcetFromSettings() async throws {
        let app = Self.launchSignedIn()
        openSettings(in: app)

        let row = app.descendants(matching: .any)["dulcet.account.support"].firstMatch
        try await reveal(row, in: app)
        XCTAssertEqual(row.label, "Support Dulcet")
        capture("settings-ask")
        row.tap()

        let small = app.buttons["dulcet.support.offer.small"].firstMatch
        XCTAssertTrue(app.navigationBars["Support Dulcet"].waitForExistence(timeout: 10))
        capture("choices")
        try await reveal(small, in: app)
        XCTAssertEqual(small.label, "Small Monthly Support, $0.99 per month")
        XCTAssertEqual(app.buttons["dulcet.support.offer.tip"].firstMatch.label, "One-Time Tip, $4.99")
        try await reveal(app.descendants(matching: .any)["dulcet.support.terms"].firstMatch, in: app)
        capture("choices-end")

        try await reveal(small, in: app, down: false)
        small.tap()
        let manage = app.buttons["dulcet.support.manage"].firstMatch
        XCTAssertTrue(manage.waitForExistence(timeout: 20), "A bought plan must show its own controls")
        XCTAssertTrue(app.navigationBars["Thank You"].exists)
        XCTAssertFalse(small.exists, "A supporter must not be asked again")
        capture("supporter")
        app.navigationBars.buttons.element(boundBy: 0).tap()
        try await reveal(row, in: app)
        XCTAssertEqual(row.label, "Thank You")
        capture("settings-thanks")
        row.tap()
        XCTAssertTrue(manage.waitForExistence(timeout: 10))

        try session.expireSubscription(productIdentifier: "com.legitimateapps.dulcet.dev.support.monthly.small")
        // The local store tells the running app nothing, and its entitlements trail by some seconds.
        // The app reads them each time it comes back, so come back until it has heard.
        XCTAssertTrue(comesBack(app, to: app.navigationBars["Support Dulcet"]), "A plan that ended must bring the choices back when the app is opened again")

        session.askToBuyEnabled = true
        let tip = app.buttons["dulcet.support.offer.tip"].firstMatch
        try await reveal(tip, in: app)
        tip.tap()
        XCTAssertTrue(app.descendants(matching: .any)["dulcet.support.waiting"].firstMatch.waitForExistence(timeout: 20))
        XCTAssertFalse(tip.isEnabled, "A tip that waits must not be asked for twice")
        capture("waiting")
        let asked = try XCTUnwrap(session.allTransactions().first { $0.pendingAskToBuyConfirmation })
        try session.approveAskToBuyTransaction(identifier: asked.identifier)
        XCTAssertTrue(app.navigationBars["Thank You"].waitForExistence(timeout: 20), "An approved tip must be thanked for")
        capture("tipped")

        let given = try XCTUnwrap(session.allTransactions().first { $0.productIdentifier == "com.legitimateapps.dulcet.dev.tip" })
        try session.refundTransaction(identifier: given.identifier)
        XCTAssertTrue(comesBack(app, to: app.navigationBars["Support Dulcet"]), "A refunded tip must bring the ask back")
        capture("refunded")
    }

    /// A smaller plan picked for next month, then a payment the App Store cannot take. The first page
    /// has to say what will really be charged; the second must neither thank nor sell again.
    @MainActor
    func testAPlanThatChangesAndThenCannotBePaid() async throws {
        let ids = "com.legitimateapps.dulcet.dev.support.monthly."
        try await session.buyProduct(identifier: ids + "medium")
        let app = Self.launchSignedIn()
        openSettings(in: app)
        let row = app.descendants(matching: .any)["dulcet.account.support"].firstMatch
        try await reveal(row, in: app)
        row.tap()
        let manage = app.buttons["dulcet.support.manage"].firstMatch
        XCTAssertTrue(manage.waitForExistence(timeout: 20))

        try await session.buyProduct(identifier: ids + "small")
        let next = app.descendants(matching: .any)["dulcet.support.next.plan"].firstMatch
        XCTAssertTrue(comesBack(app, to: next), "A smaller plan for next month must be named")
        capture("downgrade")
        XCTAssertTrue(says(app, "dulcet.support.plan", "Medium Monthly Support"))
        XCTAssertTrue(says(app, "dulcet.support.plan", "$4.99 per month"), "The plan in force keeps its own price")
        XCTAssertTrue(says(app, "dulcet.support.next.plan", "Small Monthly Support"))
        XCTAssertTrue(says(app, "dulcet.support.next.price", "$0.99 per month"))

        session.shouldEnterBillingRetryOnRenewal = true
        try session.forceRenewalOfSubscription(productIdentifier: ids + "medium")
        let problem = app.descendants(matching: .any)["dulcet.support.problem"].firstMatch
        XCTAssertTrue(comesBack(app, to: problem), "A payment being retried must be shown")
        capture("payment-problem")
        XCTAssertTrue(app.navigationBars["Support Dulcet"].exists)
        XCTAssertTrue(manage.exists)
        for offer in ["tip", "small", "medium", "large"] {
            XCTAssertFalse(app.buttons["dulcet.support.offer.\(offer)"].exists, "\(offer) must not be sold beside an unpaid plan")
        }

        // A new launch has only the App Store's own record to go by.
        app.terminate()
        let relaunched = Self.launchSignedIn(["-dulcet-debug-dark-mode"])
        openSettings(in: relaunched)
        let again = relaunched.descendants(matching: .any)["dulcet.account.support"].firstMatch
        try await reveal(again, in: relaunched)
        XCTAssertEqual(again.label, "Support Dulcet")
        again.tap()
        XCTAssertTrue(relaunched.descendants(matching: .any)["dulcet.support.problem"].firstMatch.waitForExistence(timeout: 20))
        capture("payment-problem-dark")
    }

    /// Whether a row of the plan reads `text`; the system may merge a row's name and value.
    @MainActor
    private func says(_ app: XCUIApplication, _ row: String, _ text: String) -> Bool {
        app.descendants(matching: .any).matching(NSPredicate(
            format: "identifier == %@ AND (label CONTAINS %@ OR value CONTAINS %@)", row, text, text
        )).firstMatch.exists
    }

    /// Leaves the app and returns, up to five times, until its page shows `element`.
    @MainActor
    private func comesBack(_ app: XCUIApplication, to element: XCUIElement) -> Bool {
        for _ in 0..<5 where !element.exists {
            XCUIDevice.shared.press(.home)
            app.activate()
            _ = element.waitForExistence(timeout: 6)
        }
        return element.exists
    }

    /// A build whose store record lists nothing shows no trace.
    @MainActor
    func testSettingsSaysNothingWhenTheStoreListsNothing() async throws {
        session = nil
        session = try await Self.localStore(selling: false)
        let app = Self.launchSignedIn()
        openSettings(in: app)
        let playback = app.buttons["dulcet.account.playback"].firstMatch
        XCTAssertTrue(playback.waitForExistence(timeout: 10))
        app.swipeUp()
        try await Task.sleep(for: .seconds(3))
        XCTAssertFalse(app.descendants(matching: .any)["dulcet.account.support"].exists)
        XCTAssertFalse(app.alerts.firstMatch.exists)
        capture("settings-no-products")
    }

    /// Signed in on the deterministic fixture, with no tip remembered from an earlier run.
    @MainActor
    static func launchSignedIn(_ arguments: [String] = []) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-dulcet-account-connect-layout-fixture", "-dulcet-layout-fixture-connected",
                               "-dulcet.support.tips", "()"] + arguments
        app.launch()
        return app
    }

    @MainActor
    private func openSettings(in app: XCUIApplication) {
        let account = app.navigationBars["Account"].firstMatch
        if !account.waitForExistence(timeout: 5) { app.buttons["dulcet.account.open"].firstMatch.tap() }
        XCTAssertTrue(account.waitForExistence(timeout: 10))
    }

    @MainActor
    private func reveal(_ element: XCUIElement, in app: XCUIApplication, down: Bool = true) async throws {
        _ = element.waitForExistence(timeout: 10)
        for _ in 0..<8 where !(element.exists && element.isHittable) {
            down ? app.swipeUp(velocity: .slow) : app.swipeDown(velocity: .slow)
        }
        XCTAssertTrue(element.exists && element.isHittable, "\(element) must be reachable")
        try await Task.sleep(for: .milliseconds(600))
    }

    @MainActor
    private func capture(_ name: String) {
        let shot = XCTAttachment(screenshot: XCUIScreen.main.screenshot(), quality: .original)
        shot.name = "support-\(name)"
        shot.lifetime = .keepAlways
        add(shot)
    }
}
