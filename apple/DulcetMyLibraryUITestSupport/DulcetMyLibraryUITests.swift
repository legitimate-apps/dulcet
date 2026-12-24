import Foundation
import XCTest
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// Production UI and real loopback /rest calls. Each run requires disposable fixture accounts.
@MainActor
final class DulcetMyLibraryUITests: XCTestCase {
    private var app = XCUIApplication()
    private var connectionsDiagnosticFixture: ConnectionsFixture?
    private var connectionsNavigationDiagnostic = "No Connections navigation tap yet"
    // Keep each disposable proof's account separate on every shell. Relaunches inside
    // one proof retain this namespace; a later server must not inherit a prior account.
    private let accountFixtureNamespace = UUID().uuidString
#if os(macOS)
    private var installedFixtureNetworkMonitor = false
#endif
    private var user: String {
#if os(macOS)
        "apple-mac"
#elseif os(tvOS)
        "apple-tv"
#else
        UIDevice.current.userInterfaceIdiom == .pad ? "apple-ipad" : "apple-iphone"
#endif
    }
    private let password = "fixture-password"
    private var base: String {
#if os(macOS)
        "http://127.0.0.1:4784"
#elseif os(tvOS)
        "http://127.0.0.1:4788"
#else
        UIDevice.current.userInterfaceIdiom == .pad ? "http://127.0.0.1:4787" : "http://127.0.0.1:4786"
#endif
    }
    private let navidrome = "http://127.0.0.1:4785"
    private var libraryOfflineStatus: XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "identifier IN %@",
            ["dulcet.reader.deviceOnly", "dulcet.myLibrary.offline"])).firstMatch
    }

    /// MP-09 uses the shipping account actions and request selector. The control server only
    /// changes its owned listeners and reports receipts; it never supplies app presentation state.
    func testMP09ConnectionsMatchAuthenticatedReceiptsAndRemoveReaddWithoutReplacingTheAccount() throws {
        continueAfterFailure = false
#if os(iOS)
        // Run 43413679776 passed in 259.958 s (iPhone) and 269.981 s (iPad).
        // Three launches and native keyboard/AX work need 1.5x margin, rounded to a minute.
        executionTimeAllowance = 420
#endif
        let fixture = try connectionsFixture()
        defer { app.terminate(); _ = try? connectionsControl(fixture, "reset", method: "POST") }
        _ = try connectionsControl(fixture, "reset", method: "POST")
        try launch(server: fixture.routeA, username: fixture.username, password: fixture.password)
        try connectionsSelectAccount()
        try connectionsAssertCurrent("home", fixture: fixture)
        let account = try connectionsSavedAccount()
        let signOut = app.buttons["Sign Out"].firstMatch
        try connectionsReveal(signOut, identifier: "Sign Out")
        activate(signOut)
        try connectionsCancelSignOut()
        XCTAssertEqual(try connectionsSavedAccount(), account, "Cancelling Sign Out preserves the saved account")
        let label = try XCTUnwrap(fixture.routeLabels?["home"] ?? nil, "The authenticated directory must supply its long-label positive control")
        XCTAssertGreaterThan(label.count, 80)
        let text = app.staticTexts["dulcet.connections.label.home"].firstMatch
        try connectionsReveal(text, identifier: "dulcet.connections.label.home")
        XCTAssertEqual(connectionsText(text), label, "The long administrator label must remain complete in the accessibility tree")
        try connectionsCapture("MP09-01-current-home")

        // The OS path remains satisfied. A fresh process's ordinary saved-account reconnect
        // encounters the silent listener outage and the production selector chooses another route.
        _ = try connectionsControl(fixture, "reset", method: "POST")
        _ = try connectionsControl(fixture, "outage", method: "POST", parameters: ["routeId": "home", "state": "on"])
        app.terminate()
        try launch(connect: false)
        try connectionsSelectAccount()
        try connectionsAssertCurrent("tunnel", fixture: fixture)
        try connectionsAssertStatus("home", "Unavailable")
        XCTAssertEqual(try connectionsSavedAccount(), account)
        let failed = try connectionsControl(fixture, "state")
        XCTAssertTrue((failed["requests"] as? [[String: Any]] ?? []).contains {
            $0["routeId"] as? String == "home" && $0["completed"] as? Bool == false
        }, "Unavailable must follow an actual failed fixture request")
        try connectionsCapture("MP09-02-home-unavailable-current-tunnel")

        // Remove the original bootstrap while the live alternate supplies the authenticated
        // directory. Verify cannot silently clear the original route's removal tombstone.
        let beforeRemoval = try connectionsControl(fixture, "state")
        let removalWindowStart = try XCTUnwrap(beforeRemoval["requests"] as? [[String: Any]]).count
        try connectionsActivate("dulcet.connections.remove.home")
        let directoryReads = try connectionsDirectoryReceiptCount(fixture, route: "tunnel")
        try connectionsActivate("dulcet.connections.verify")
        let verificationDeadline = Date().addingTimeInterval(30)
        while try connectionsDirectoryReceiptCount(fixture, route: "tunnel") <= directoryReads,
              Date() < verificationDeadline {
            let pulse = XCTestExpectation(description: "Authenticated surviving-route directory receipt")
            DispatchQueue.global().asyncAfter(deadline: .now() + 0.2) { pulse.fulfill() }
            _ = XCTWaiter.wait(for: [pulse], timeout: 1)
        }
        XCTAssertGreaterThan(try connectionsDirectoryReceiptCount(fixture, route: "tunnel"), directoryReads,
            "Verify after bootstrap removal must authenticate through the surviving route")
        let afterVerify = try connectionsControl(fixture, "state")
        let removalWindow = try XCTUnwrap(afterVerify["requests"] as? [[String: Any]])
        XCTAssertGreaterThanOrEqual(removalWindow.count, removalWindowStart, "The fixture receipt window must remain intact")
        let removedHomeRequests = removalWindow.dropFirst(removalWindowStart).filter { $0["routeId"] as? String == "home" }
        XCTAssertEqual(removedHomeRequests.count, 0,
            "Remove and Verify must not dial the removed home, including credential-free probes: " +
            removedHomeRequests.map(connectionsReceiptDescription).joined(separator: "; "))
        XCTAssertFalse(app.buttons["dulcet.connections.remove.home"].firstMatch.exists)
        XCTAssertEqual(try connectionsSavedAccount(), account)
        for route in ["different", "bad-name", "tunnel", "remote"] {
            try connectionsActivate("dulcet.connections.remove.\(route)")
            // Each Remove must have taken before the next: a click that missed its row would
            // otherwise leave a live route that the relaunch check then sees dialled.
            XCTAssertTrue(app.buttons["dulcet.connections.remove.\(route)"].firstMatch.waitForNonExistence(timeout: 10),
                "Remove must take the \(route) route off Connections")
        }
        let offline = app.staticTexts["dulcet.connections.offline"].firstMatch
        try connectionsReveal(offline, identifier: "dulcet.connections.offline")
        XCTAssertTrue(offline.waitForExistence(timeout: 20))
        try connectionsCapture("MP09-03-last-route-removed-offline")
        // The receipt window opens once the old process is gone: a request the previous launch
        // finished before it exited is not a dial on relaunch.
        app.terminate()
        _ = try connectionsControl(fixture, "reset", method: "POST", parameters: ["marker": "last-route-relaunch"])
        try launch(connect: false)
        try connectionsSelectAccount()
        try connectionsReveal(offline, identifier: "dulcet.connections.offline")
        XCTAssertTrue(offline.exists)
        let offlineReceipt = try connectionsControl(fixture, "state")
        let relaunchRequests = offlineReceipt["requests"] as? [[String: Any]] ?? []
        XCTAssertEqual(relaunchRequests.count, 0,
            "Removing the last route must not dial the saved anchor on relaunch: " +
            relaunchRequests.map(connectionsReceiptDescription).joined(separator: "; "))
        XCTAssertEqual(try connectionsSavedAccount(), account)

        // Explicit Add to a historical HTTPS address bootstraps the account after its last
        // route was removed. This is real keyboard input followed by the production Add action.
        try connectionsEnterAddress(fixture.routeA)
        try connectionsActivate("dulcet.connections.add")
#if os(tvOS)
        if connectionsInline {
            // An inline form is replaced by Account's Connections navigation after bootstrap.
            // A pushed Connections page stays open through the same change: the person remains
            // with the routes they are editing. Its live current-route assertion follows below.
            XCTAssertTrue(app.buttons["dulcet.account.connections"].firstMatch.waitForExistence(timeout: 20),
                "A successful inline bootstrap re-add must restore the connected Account navigation")
            connectionsInline = false
            connectionsPageOpen = false
        }
#endif
        try connectionsAssertCurrent("home", fixture: fixture)
        XCTAssertEqual(try connectionsSavedAccount(), account)
        XCTAssertFalse(app.buttons["dulcet.connections.remove.tunnel"].firstMatch.exists,
            "Re-add clears only the chosen historical tombstone")
        try connectionsCapture("MP09-04-explicit-bootstrap-readd")
        print("DULCET MP-09 CONTROLS current-receipt=true silent-failure=true bootstrap-remove=true last-offline=true readd=true ownership=same-saved-row surface=\(user)")
    }

    func testMP09UpgradeAndDifferentServerRefusalKeepTheSavedOwnershipAnchor() throws {
        continueAfterFailure = false
        let fixture = try connectionsFixture()
        defer { app.terminate(); _ = try? connectionsControl(fixture, "reset", method: "POST") }
        _ = try connectionsControl(fixture, "reset", method: "POST")
        try launch(server: fixture.legacyHttp, username: fixture.username, password: fixture.password)
        try connectionsSelectAccount()
        let account = try connectionsSavedAccount()
        try connectionsEnterAddress(fixture.routeA)
        try connectionsActivate("dulcet.connections.upgrade")
        try connectionsAssertCurrent("home", fixture: fixture)
        XCTAssertEqual(try connectionsSavedAccount(), account)
        // A connected Account page shows no connect form; the saved server's row shows its
        // ownership address as host, port and path. The legacy HTTP fixture's port is its own,
        // distinct from every HTTPS route's, so the row tells the anchor apart from them.
        let anchorRow = app.buttons[account].firstMatch
        try connectionsReveal(anchorRow, identifier: account)
        let legacy = try XCTUnwrap(URLComponents(string: fixture.legacyHttp))
        let legacyPath = legacy.percentEncodedPath.hasSuffix("/") ? String(legacy.percentEncodedPath.dropLast()) : legacy.percentEncodedPath
        let legacyShown = "\(try XCTUnwrap(legacy.host)):\(try XCTUnwrap(legacy.port))\(legacyPath)"
        let anchorTexts = anchorRow.descendants(matching: .staticText)
            .matching(NSPredicate(format: "label CONTAINS %@ OR value CONTAINS %@", legacyShown, legacyShown))
        XCTAssertTrue(anchorRow.label.contains(legacyShown) || anchorTexts.count > 0,
            "Preserving Upgrade retains the historical HTTP ownership address \(legacyShown): \(anchorRow.label)")
        try connectionsCapture("MP09-05-preserving-https-upgrade")

        // A TLS-valid different disposable server has the same username. Explicit Add must
        // refuse it rather than switch account ownership or offer destructive replacement.
        try connectionsEnterAddress(try XCTUnwrap(fixture.routes["different"]))
        try connectionsActivate("dulcet.connections.add")
        let error = app.staticTexts["dulcet.connections.error"].firstMatch
        try connectionsReveal(error, identifier: "dulcet.connections.error")
        XCTAssertTrue(error.waitForExistence(timeout: 30))
        XCTAssertEqual(try connectionsSavedAccount(), account)
        XCTAssertFalse(app.alerts.firstMatch.exists, "Refused enrollment cannot invoke destructive account replacement")
        try connectionsAssertStatus("home", "Current HTTPS connection")
        try connectionsCapture("MP09-06-different-server-refused")
        _ = try connectionsControl(fixture, "reset", method: "POST")
        app.terminate()
        try launch(connect: false)
        try connectionsSelectAccount()
        try connectionsAssertCurrent("home", fixture: fixture)
        let receipt = try connectionsControl(fixture, "state")
        XCTAssertEqual((receipt["counts"] as? [String: Int])?["legacy"], 0,
            "The upgraded account's real relaunch must never dial the HTTP anchor")
        XCTAssertEqual(try connectionsSavedAccount(), account)
        print("DULCET MP-09 CONTROLS upgrade=true different-server-refused=true historical-anchor=true http-after-upgrade=0 surface=\(user)")
    }

    private struct ConnectionsFixture: Decodable {
        let standard: String
        let disposable: Bool
        let nonce: String
        let phase: Int
        let routeA: String
        let legacyHttp: String
        let routes: [String: String]
        let routeLabels: [String: String?]?
        let controlBase: String
        let username: String
        let password: String
    }
    private func connectionsFixture() throws -> ConnectionsFixture {
        let raw = try XCTUnwrap(ProcessInfo.processInfo.environment["DULCET_MULTIPATH_MANIFEST_JSON"],
            "MP-09 requires the owned local disposable fixture; no existing account is a fallback")
        let fixture = try JSONDecoder().decode(ConnectionsFixture.self, from: Data(raw.utf8))
        XCTAssertEqual(fixture.standard, "dulcet-multipath-fixture")
        XCTAssertTrue(fixture.disposable)
        XCTAssertEqual(fixture.phase, 2)
        _ = try XCTUnwrap(UUID(uuidString: fixture.nonce))
        guard fixture.standard == "dulcet-multipath-fixture", fixture.disposable, fixture.phase == 2,
              UUID(uuidString: fixture.nonce) != nil else { throw URLError(.badURL) }
        for address in Array(fixture.routes.values) + [fixture.routeA, fixture.legacyHttp, fixture.controlBase] {
            let url = try XCTUnwrap(URLComponents(string: address))
            guard url.host == "localhost", url.port != nil, ["http", "https"].contains(url.scheme ?? ""),
                  url.user == nil, url.password == nil, url.query == nil, url.fragment == nil else {
                throw URLError(.badURL)
            }
        }
        connectionsDiagnosticFixture = fixture
        return fixture
    }
    private func connectionsControl(_ fixture: ConnectionsFixture, _ action: String, method: String = "GET",
                                    parameters: [String: String] = [:]) throws -> [String: Any] {
        var components = try XCTUnwrap(URLComponents(string: fixture.controlBase + "/" + action))
        components.queryItems = parameters.map { URLQueryItem(name: $0.key, value: $0.value) }
        var request = URLRequest(url: try XCTUnwrap(components.url), cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
        request.httpMethod = method
        request.setValue(fixture.nonce, forHTTPHeaderField: "X-Dulcet-Fixture")
        let response = try XCTUnwrap(JSONSerialization.jsonObject(with: fetch(request)) as? [String: Any])
        XCTAssertEqual(response["nonce"] as? String, fixture.nonce)
        guard response["nonce"] as? String == fixture.nonce else { throw URLError(.badServerResponse) }
        return response
    }
    /// A fixture receipt that names itself: route, method, path, the query and header names (the
    /// fixture keeps no values), the requesting user agent and the test window it fell in.
    private func connectionsReceiptDescription(_ receipt: [String: Any]) -> String {
        let keys = ["routeId", "method", "path", "endpoint", "queryNames", "headerNames", "userAgent",
                    "observationMarker", "observationEpoch", "authorization", "completed"]
        return keys.map { "\($0)=\(receipt[$0].map { "\($0)" } ?? "nil")" }.joined(separator: " ")
    }
    private func connectionsDirectoryReceiptCount(_ fixture: ConnectionsFixture, route: String) throws -> Int {
        let state = try connectionsControl(fixture, "state")
        return (state["requests"] as? [[String: Any]] ?? []).filter {
            $0["routeId"] as? String == route && $0["endpoint"] as? String == "getDulcetConnections" &&
            $0["method"] as? String == "POST" && $0["bodyAuth"] as? Bool == true && $0["completed"] as? Bool == true
        }.count
    }
    private func connectionsSavedAccount() throws -> String {
        let rows = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "dulcet.account.server."))
        // A lazy Form only publishes rows in view; return to the saved-server selector first.
        let first = rows.firstMatch
#if os(iOS)
        try connectionsShowPage(false)
        // Reading identity needs the AX row, not a tap point. Reconnect can move this row
        // between the draft and connected forms while XCTest resolves its activation point.
        try connectionsScroll(to: first, identifier: "dulcet.account.server.*", forInteraction: false)
#else
        try connectionsReveal(first, identifier: "dulcet.account.server.*")
#endif
        XCTAssertEqual(rows.count, 1, "Connections actions must not create a separately saved account")
        return try XCTUnwrap(rows.allElementsBoundByIndex.first?.identifier)
    }
    private func connectionsAssertCurrent(_ route: String, fixture: ConnectionsFixture) throws {
        try connectionsAssertStatus(route, "Current HTTPS connection")
        let address = app.staticTexts["dulcet.connections.address.\(route)"].firstMatch
        try connectionsReveal(address, identifier: "dulcet.connections.address.\(route)")
        XCTAssertEqual(connectionsText(address), fixture.routes[route])
        let checked = app.staticTexts["dulcet.connections.checked.\(route)"].firstMatch
        try connectionsReveal(checked, identifier: "dulcet.connections.checked.\(route)")
        XCTAssertTrue(connectionsText(checked).hasPrefix("Last checked:"), "The wall-clock check is visible to accessibility")
        let automatic = app.staticTexts["dulcet.connections.automatic"].firstMatch
        try connectionsReveal(automatic, identifier: "dulcet.connections.automatic")
        XCTAssertTrue(connectionsText(automatic).contains("Automatic"))
        let state = try connectionsControl(fixture, "state")
        let requests = state["requests"] as? [[String: Any]] ?? []
        XCTAssertTrue(requests.contains {
            $0["routeId"] as? String == route && $0["completed"] as? Bool == true &&
            ($0["queryAuth"] as? Bool == true || $0["bodyAuth"] as? Bool == true || $0["authorization"] as? Bool == true)
        }, "Current connection must match a completed authenticated request on that exact listener")
    }
    private func connectionsAssertStatus(_ route: String, _ expected: String) throws {
        let status = app.staticTexts["dulcet.connections.status.\(route)"].firstMatch
        try connectionsReveal(status, identifier: "dulcet.connections.status.\(route)")
        let exactText = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            status.exists && self.connectionsText(status) == expected
        }, object: nil)
        let result = XCTWaiter.wait(for: [exactText], timeout: 20)
        if result != .completed {
            connectionsRetainFailure("status-\(route)", element: status, expected: expected)
        }
        XCTAssertEqual(result, .completed, "Expected exact connection status: \(expected)")
    }
    /// Retain before a fatal assertion unwinds the fixture reset. Receipt values are projected
    /// through the same redacted description as the assertions; no credential values are kept.
    private func connectionsRetainFailure(_ name: String, element: XCUIElement, expected: String) {
        let actual = element.exists ? connectionsText(element) : "<absent>"
        var diagnostic = "expected=\(expected) actual=\(actual) pageOpen=\(connectionsPageOpen) inline=\(connectionsInline)\n" +
            "navigation=\(connectionsNavigationDiagnostic)\n"
        if let fixture = connectionsDiagnosticFixture {
            do {
                let state = try connectionsControl(fixture, "state")
                diagnostic += "fixture-window marker=\(state["observationMarker"] ?? "nil") epoch=\(state["observationEpoch"] ?? "nil")\n"
                diagnostic += (state["requests"] as? [[String: Any]] ?? []).map(connectionsReceiptDescription).joined(separator: "\n") + "\n"
            } catch { diagnostic += "fixture-state-read-failed=\(error)\n" }
        }
        diagnostic += "WINDOWS\n\(app.windows.debugDescription)\nPOST-FAILURE HIERARCHY\n\(app.debugDescription)"
        print("DULCET MP09 FAILURE \(name) BEGIN\n\(diagnostic)\nDULCET MP09 FAILURE END")
        let text = XCTAttachment(string: diagnostic)
        text.name = "MP09-\(name)-status-window-receipts-hierarchy"
        text.lifetime = .keepAlways
        add(text)
        let image = XCTAttachment(screenshot: app.screenshot())
        image.name = "MP09-\(name)-actual-window"
        image.lifetime = .keepAlways
        add(image)
    }
    private func connectionsText(_ element: XCUIElement) -> String {
#if os(macOS)
        return element.value as? String ?? element.label
#else
        return element.label
#endif
    }
    private func connectionsActivate(_ identifier: String) throws {
        let button = app.buttons[identifier].firstMatch
        try connectionsReveal(button, identifier: identifier)
        XCTAssertTrue(button.isEnabled, "The real Connections action must be enabled: \(identifier)")
        guard button.isEnabled else { throw URLError(.cannotLoadFromNetwork) }
        activate(button)
        if identifier == "dulcet.connections.verify" || identifier == "dulcet.connections.add" {
            // Settled means the production check has finished: its progress indicator is gone.
            // An accepted Add clears the address field, which leaves Add itself disabled, so its
            // enabled state cannot mark the end; Verify is disabled only while a check runs.
            let verifying = app.descendants(matching: .any)["dulcet.connections.verifying"].firstMatch
            let settled = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
                !verifying.exists && button.exists && (identifier == "dulcet.connections.add" || button.isEnabled)
            }, object: nil)
            XCTAssertEqual(XCTWaiter.wait(for: [settled], timeout: 30), .completed,
                "The production verification must settle before the next control action")
        }
    }
    /// Account holds the saved server, Sign Out and the connect form; on iPhone, iPad and
    /// Apple TV its Connections row pushes the route controls, while the Mac shows them inline.
    private var connectionsPageOpen = false
    private var connectionsInline = false
    private func connectionsSelectAccount() throws {
        try select("settings")
        connectionsPageOpen = false
        connectionsInline = false
    }
    private func connectionsShowPage(_ page: Bool) throws {
#if !os(macOS)
        guard page != connectionsPageOpen else { return }
        let row = app.buttons["dulcet.account.connections"].firstMatch
#if os(tvOS)
        // An Apple TV account that is not connected (offline after its last route was removed,
        // then relaunched) shows Connections inline among the reconnect rows, with no row to push.
        if page {
            let inline = app.textFields["dulcet.connections.https-address"].firstMatch
            let shown = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in row.exists || inline.exists }, object: nil)
            _ = XCTWaiter.wait(for: [shown], timeout: 20)
            connectionsInline = !row.exists && inline.exists
        }
        if connectionsInline {
            connectionsPageOpen = page
            return
        }
#endif
        if page {
            try connectionsScroll(to: row, identifier: "dulcet.account.connections")
            try connectionsTap(row)
            let pushed = row.waitForNonExistence(timeout: 10)
            if !pushed {
                connectionsRetainFailure("navigation-push", element: row, expected: "Connections page replaces Account link")
            }
            XCTAssertTrue(pushed, "Connections must push its own page")
        } else {
#if os(tvOS)
            XCUIRemote.shared.press(.menu)
#else
            let back = app.navigationBars.firstMatch.buttons.element(boundBy: 0)
            XCTAssertTrue(back.waitForExistence(timeout: 10), "Connections must offer the navigation Back button")
            activate(back)
#endif
            XCTAssertTrue(row.waitForExistence(timeout: 10), "Back must return to Account")
        }
        connectionsPageOpen = page
#endif
    }
    /// The confirmation's reversible choice is whatever the system drew: a popover's dismissal
    /// region (iOS 27 on iPhone and iPad alike) or a Cancel button in the app's own windows,
    /// never the Mac Touch Bar's mirror of it.
    private func connectionsCancelSignOut() throws {
#if os(macOS)
        let cancel = app.windows.buttons["Cancel"].firstMatch
        XCTAssertTrue(cancel.waitForExistence(timeout: 10), "Sign Out must offer a reversible Cancel choice")
        activate(cancel)
        XCTAssertTrue(cancel.waitForNonExistence(timeout: 10))
#elseif os(tvOS)
        let cancel = app.buttons["Cancel"].firstMatch
        XCTAssertTrue(cancel.waitForExistence(timeout: 10), "Sign Out must offer a reversible Cancel choice")
        activate(cancel)
#else
        let popover = app.popovers.firstMatch
        let cancel = app.buttons["Cancel"].firstMatch
        let presented = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in popover.exists || cancel.exists }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [presented], timeout: 10), .completed, "Sign Out must present its confirmation")
        if popover.exists {
            let dismiss = app.otherElements["PopoverDismissRegion"].firstMatch
            XCTAssertTrue(dismiss.waitForExistence(timeout: 10), "Sign Out must offer reversible dismissal")
            activate(dismiss)
            XCTAssertTrue(popover.waitForNonExistence(timeout: 10))
        } else {
            activate(cancel)
            XCTAssertTrue(cancel.waitForNonExistence(timeout: 10))
        }
#endif
    }
    private func connectionsReveal(_ element: XCUIElement, identifier: String) throws {
        try connectionsShowPage(identifier.hasPrefix("dulcet.connections."))
        try connectionsScroll(to: element, identifier: identifier)
    }
    private func connectionsScroll(to element: XCUIElement, identifier: String, forInteraction: Bool = true) throws {
#if os(tvOS)
        let found = element.waitForExistence(timeout: 20)
#else
        for down in [false, true] {
            for _ in 0..<6 {
#if os(macOS)
                // A Mac scroll view reports a clipped row as hittable, and a click there lands
                // outside the visible form; require the row's centre inside the visible scroll.
                let scroll = app.scrollViews.firstMatch
                if element.exists, element.isHittable, scroll.exists,
                   scroll.frame.insetBy(dx: 0, dy: 4).contains(CGPoint(x: element.frame.midX, y: element.frame.midY)) { return }
#else
                if element.exists {
                    if !forInteraction { return }
                    let frame = element.frame
                    if !frame.isEmpty && app.frame.insetBy(dx: 4, dy: 4).contains(frame) { return }
                }
#endif
#if os(macOS)
                if down { scroll.swipeDown() } else { scroll.swipeUp() }
#else
                if down { app.swipeDown() } else { app.swipeUp() }
#endif
            }
        }
        let found = element.waitForExistence(timeout: 10)
#endif
        if !found {
            // Keep the failed query and a bounded identity/geometry projection before the
            // fatal assertion: a parent identifier can hide a correctly rendered child.
            let hierarchy = app.debugDescription.split(separator: "\n").filter {
                $0.contains("identifier:") || $0.contains("CollectionView") || $0.contains("Window")
            }.map { String($0).trimmingCharacters(in: .whitespaces) }.joined(separator: "\n")
            let diagnostic = "requested=\(identifier)\nquery=\(element.debugDescription.prefix(4_096))\n" + String(hierarchy.prefix(24_000))
            let attachment = XCTAttachment(string: diagnostic)
            attachment.name = "MP09-missing-\(identifier)-bounded-accessibility"
            attachment.lifetime = .keepAlways
            add(attachment)
        }
        XCTAssertTrue(found, "Missing Connections control: \(identifier)")
        guard found else { throw URLError(.cannotLoadFromNetwork) }
    }
    private func connectionsTap(_ element: XCUIElement) throws {
#if os(iOS)
        // Reconnect can replace the form above this link. XCTest retained its old frame at
        // y=462 while the same query's new tree put it at y=330 (run 43604445155). Resolve
        // the target and application bounds in one fresh snapshot, then tap that screen point
        // without asking an element-relative coordinate to resolve the stale link again.
        let snapshot = try app.snapshot()
        var pending: [(any XCUIElementSnapshot, [any XCUIElementSnapshot])] = snapshot.children.map { ($0, [snapshot]) }
        var targets: [any XCUIElementSnapshot] = []
        var geometry: [String] = []
        while let (candidate, ancestors) = pending.popLast() {
            if candidate.identifier == "dulcet.account.connections" {
                targets.append(candidate)
                let viewport = ancestors.reduce(snapshot.frame) { $0.intersection($1.frame) }
                geometry.append("target=\(candidate.frame) ancestorIntersection=\(viewport) " +
                    "ancestors=" + ancestors.map { "type=\($0.elementType.rawValue) id=\($0.identifier) frame=\($0.frame)" }.joined(separator: " > "))
            }
            pending.append(contentsOf: candidate.children.map { ($0, ancestors + [candidate]) })
        }
        connectionsNavigationDiagnostic = "window=\(snapshot.frame) queryFrame=\(element.frame) " +
            "hittable=\(element.isHittable) enabled=\(element.isEnabled) targets=\(targets.count)\n" + geometry.joined(separator: "\n")
        print("DULCET MP09 NAVIGATION BEFORE TAP \(connectionsNavigationDiagnostic)")
        if targets.count != 1 {
            connectionsRetainFailure("navigation-target", element: element, expected: "one native Connections link")
        }
        XCTAssertEqual(targets.count, 1, "Account must offer exactly one Connections navigation link")
        let target = try XCTUnwrap(targets.first)
        let frame = target.frame
        let visible = !frame.isEmpty && snapshot.frame.insetBy(dx: 4, dy: 4).contains(frame)
        XCTAssertTrue(visible, "Connections actions must have an on-screen native target")
        guard visible else { throw URLError(.cannotLoadFromNetwork) }
        app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(
            dx: frame.midX - snapshot.frame.minX, dy: frame.midY - snapshot.frame.minY
        )).tap()
#else
        activate(element)
#endif
    }
#if os(iOS)
    /// Gives the address field the keyboard and returns once it has kept it for two seconds. iOS takes
    /// the keyboard from an app that has not answered it for five to six seconds, and the app reports
    /// focus for up to a second after it runs again, so one look is not enough (TRAPS 89). A look that
    /// took so long that it could hide such a pause does not count either.
    private func connectionsFocusAddress(_ field: XCUIElement) {
        func hasFocus() -> Bool { field.value(forKey: "hasKeyboardFocus") as? Bool == true }
        let focused = NSPredicate(format: "hasKeyboardFocus == true")
        for attempt in 1...4 {
            if !hasFocus() {
                print("DULCET MP09 ADDRESS TAP attempt=\(attempt)")
                withoutIdleWaits { [self] in
                    XCTAssertTrue(activateDestination(field), "The HTTPS input must be visible and enabled")
                }
                _ = XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: focused, object: field)], timeout: 10)
            }
            let start = ProcessInfo.processInfo.systemUptime
            Thread.sleep(forTimeInterval: 2)
            if hasFocus(), ProcessInfo.processInfo.systemUptime - start < 5 { return }
        }
        XCTAssertTrue(hasFocus(), "The HTTPS input must own the native keyboard before entry")
    }
#endif
    private func connectionsEnterAddress(_ value: String) throws {
        let field = app.textFields["dulcet.connections.https-address"].firstMatch
        try connectionsReveal(field, identifier: "dulcet.connections.https-address")
#if os(iOS)
        connectionsFocusAddress(field)
#else
        activate(field)
#endif
#if os(tvOS)
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 10))
#endif
        let existing = (field.value as? String).flatMap { $0 == field.placeholderValue ? nil : $0 } ?? ""
        if !existing.isEmpty {
#if os(macOS)
            field.typeKey("a", modifierFlags: .command)
            field.typeText(XCUIKeyboardKey.delete.rawValue)
#elseif os(tvOS)
            // The full-screen keyboard opens with its cursor after the existing text.
            field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: existing.count))
#else
            // Deleting from wherever the tap left the cursor kept part of the old address.
            // Put the cursor after the last character first, then delete exactly that many.
            field.coordinate(withNormalizedOffset: CGVector(dx: 0.98, dy: 0.5)).tap()
            field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: existing.count))
#endif
            let empty = (field.value as? String).map { $0.isEmpty || $0 == field.placeholderValue } ?? true
            XCTAssertTrue(empty, "The previous address must be cleared before typing the next one")
        }
#if os(iOS)
        connectionsFocusAddress(field)
#endif
        field.typeText(value)
#if os(macOS)
        // typeText can return before the Mac field publishes its final accessibility value.
        // Wait for the exact address before inspecting it and proceeding with enrollment.
        let exactAddress = NSPredicate(format: "value == %@", value)
        _ = XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: exactAddress, object: field)], timeout: 5)
#endif
        let enteredValue = field.value as? String
        if enteredValue != value {
            let diagnostic = XCTAttachment(string: String(app.debugDescription.prefix(24_000)))
            diagnostic.name = "MP09-address-entry-focus-and-value"
            diagnostic.lifetime = .keepAlways
            add(diagnostic)
        }
        XCTAssertEqual(enteredValue, value, "The keyboard must enter the exact chosen HTTPS bootstrap")
#if os(tvOS)
        XCUIRemote.shared.press(.menu)
        XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 10))
#elseif os(iOS)
        // Dismiss with the keyboard's own Return: the field has no submit action, so Return only
        // ends editing. A drag would also pull down the Account sheet when the form is at its top
        // (a short Connections page after the last route was removed), dismissing it.
        if app.keyboards.firstMatch.exists { field.typeText(XCUIKeyboardKey.return.rawValue) }
        XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 10), "Return must close the keyboard")
        XCTAssertEqual(field.value as? String, value, "Return must keep the typed HTTPS address")
#endif
    }
    private func connectionsCapture(_ name: String) throws {
        let screen = app.screenshot().image
#if os(macOS)
        let size = screen.size
        let ratio = min(1, 900 / max(size.width, size.height))
        let scaledSize = NSSize(width: size.width * ratio, height: size.height * ratio)
        let bitmap = try XCTUnwrap(NSBitmapImageRep(bitmapDataPlanes: nil,
            pixelsWide: max(1, Int(scaledSize.width)), pixelsHigh: max(1, Int(scaledSize.height)),
            bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
            colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0))
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: bitmap)
        screen.draw(in: NSRect(origin: .zero, size: scaledSize))
        NSGraphicsContext.restoreGraphicsState()
        let data = try XCTUnwrap(bitmap.representation(using: .jpeg, properties: [.compressionFactor: 0.55]))
#else
        let ratio = min(1, 900 / max(screen.size.width, screen.size.height))
        let size = CGSize(width: screen.size.width * ratio, height: screen.size.height * ratio)
        let format = UIGraphicsImageRendererFormat(); format.scale = 1
        let scaled = UIGraphicsImageRenderer(size: size, format: format).image { _ in screen.draw(in: CGRect(origin: .zero, size: size)) }
        let data = try XCTUnwrap(scaled.jpegData(compressionQuality: 0.55))
#endif
        let attachment = XCTAttachment(data: data, uniformTypeIdentifier: "public.jpeg")
        attachment.name = "\(user)-\(name)-900px-JPEG55"; attachment.lifetime = .keepAlways; add(attachment)
        let geometry = XCTAttachment(string: app.debugDescription)
        geometry.name = "\(user)-\(name)-accessibility-geometry"; geometry.lifetime = .keepAlways; add(geometry)
    }

#if os(iOS)
    /// Library's home under its sections, for an account in one of three states (opt-in, against
    /// a disposable server the caller seeded): `invitation` when the person has nothing of their
    /// own, `yourMusic` when they have playlists or downloads but have added nothing, and
    /// `recentlyAdded` once they have. With `DULCET_LIBRARY_HOME_PLAY_ALBUM` it plays that album
    /// first, so the playing bar is up: the invitation's Browse must still clear it and the tabs.
    @MainActor
    func testLibraryHomeShowsThePersonsOwnMusic() throws {
        let environment = ProcessInfo.processInfo.environment
        guard let expected = environment["DULCET_LIBRARY_HOME_EXPECT"] else {
            throw XCTSkip("Opt-in Library home proof against a seeded disposable server")
        }
        continueAfterFailure = false
        try launch(server: environment["DULCET_LIBRARY_HOME_SERVER"], username: environment["DULCET_LIBRARY_HOME_USER"],
                   password: environment["DULCET_LIBRARY_HOME_PASSWORD"])
        let bar = app.descendants(matching: .any)["dulcet.mini-player"].firstMatch
        if let album = environment["DULCET_LIBRARY_HOME_PLAY_ALBUM"] {
            try select("browse")
            try openAlbum(album)
            let play = app.buttons["dulcet.album.play"].firstMatch
            XCTAssertTrue(play.waitForExistence(timeout: 30)); activate(play)
            XCTAssertTrue(bar.waitForExistence(timeout: 30), "Playing must raise the playing bar")
        }
        try select("library")
        XCTAssertTrue(app.buttons["dulcet.myLibrary.section.albums"].firstMatch.waitForExistence(timeout: 30))
        let browse = app.buttons["dulcet.myLibrary.browse"].firstMatch
        let playlists = app.buttons["dulcet.myLibrary.home.playlists"].firstMatch
        let downloaded = app.buttons["dulcet.myLibrary.home.downloaded"].firstMatch
        let recent = app.buttons["dulcet.myLibrary.section.recent"].firstMatch
        // The playing bar's progress changes the tree every second, so settle on the content's
        // own position rather than on a still page.
        var settleTarget = browse
        switch expected {
        case "invitation":
            XCTAssertTrue(browse.waitForExistence(timeout: 30), "An account with nothing of its own is invited to Browse")
            try waitForSteadyFrame(of: settleTarget)
            var floor = app.tabBars.firstMatch.exists ? app.tabBars.firstMatch.frame.minY : app.frame.maxY
            if bar.exists { floor = min(floor, bar.frame.minY) }
            XCTAssertLessThanOrEqual(browse.frame.maxY, floor,
                "Browse \(browse.frame) must sit above the tabs and the playing bar (\(floor))")
            XCTAssertTrue(browse.isHittable, "Browse must take a tap where it is drawn")
            XCTAssertFalse(playlists.exists || downloaded.exists || recent.exists)
        case "yourMusic":
            let shelf = playlists.waitForExistence(timeout: 30) || downloaded.waitForExistence(timeout: 30)
            XCTAssertTrue(shelf, "An empty My Library shows the person's playlists or downloads")
            settleTarget = playlists.exists ? playlists : downloaded
            try waitForSteadyFrame(of: settleTarget)
            XCTAssertFalse(browse.exists, "No invitation while the person has music of their own")
            XCTAssertFalse(recent.exists)
            XCTAssertTrue(app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@",
                environment["DULCET_LIBRARY_HOME_TILE"] ?? "")).firstMatch.exists, "The shelf must draw the person's own tile")
        case "recentlyAdded":
            XCTAssertTrue(recent.waitForExistence(timeout: 30), "Added music shows as Recently Added")
            settleTarget = recent
            try waitForSteadyFrame(of: settleTarget)
            XCTAssertFalse(browse.exists || playlists.exists || downloaded.exists)
        default:
            XCTFail("Unknown DULCET_LIBRARY_HOME_EXPECT \(expected)")
        }
        try capture("library-home-\(environment["DULCET_LIBRARY_HOME_CAPTURE"] ?? expected)")
    }

    /// Waits until an element has kept one frame for a second: a page whose header moved in and
    /// stopped, even while a playing bar keeps redrawing its progress.
    @MainActor private func waitForSteadyFrame(of element: XCUIElement) throws {
        let deadline = Date().addingTimeInterval(20)
        var previous = CGRect.null
        var steady = 0
        repeat {
            let frame = element.exists ? element.frame : .null
            steady = frame == previous && !frame.isNull ? steady + 1 : 0
            if steady >= 4 { Thread.sleep(forTimeInterval: 0.5); return }
            previous = frame
            Thread.sleep(forTimeInterval: 0.25)
        } while Date() < deadline
        XCTFail("\(element) never held one position")
    }
#endif

    @MainActor
    func testNativeBaselineTour() throws {
        guard ProcessInfo.processInfo.environment["DULCET_NATIVE_BASELINE_OUT"] != nil else {
            throw XCTSkip("Opt-in disposable visual census")
        }
        continueAfterFailure = false
        let baselineVariant = ProcessInfo.processInfo.environment["DULCET_NATIVE_BASELINE_VARIANT"] == "iphone-light-accessibility-xxxl"
            ? "system-largest-text" : "light"
        try setOffline(false)
        let album = try fixtureAlbum()
        try removeAlbum(album.id)
        try launch(variant: baselineVariant)
        try select("library")
        XCTAssertTrue(app.buttons["dulcet.myLibrary.section.albums"].waitForExistence(timeout: 30))
#if os(tvOS)
        let browseInvitation = app.buttons["dulcet.myLibrary.browse"].firstMatch
        XCTAssertTrue(browseInvitation.waitForExistence(timeout: 20))
        try waitForStablePage()
        XCTAssertLessThanOrEqual(browseInvitation.frame.maxY, app.frame.maxY - 60,
                                "The empty Library invitation must fit before receiving remote focus")
        focus(browseInvitation)
        XCTAssertTrue(browseInvitation.hasFocus, "The empty Library invitation must accept remote focus")
        XCTAssertLessThanOrEqual(browseInvitation.frame.maxY, app.frame.maxY - 60,
                                "The Browse invitation must remain inside the TV bottom safe area")
        // Verify the invitation's focus, then photograph the landing page from its
        // first section, consistently with the populated and offline Library shots.
        let firstSection = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Playlists")).firstMatch
        XCTAssertTrue(firstSection.waitForExistence(timeout: 10))
        focus(firstSection)
        XCTAssertTrue(isFocused(firstSection), "The first Library section must hold native remote focus")
        try waitForStablePage()
        let bar = app.tabBars.firstMatch
        if bar.exists {
            print("DULCET TV EMPTY LIBRARY BAR \(bar.frame) first=\(firstSection.frame) invitation=\(browseInvitation.frame)")
            XCTAssertTrue(app.frame.contains(bar.frame) || bar.frame.maxY <= 0,
                          "The empty Library must not leave a partially clipped native section bar")
        }
#endif
        try capture("tvos-81-library-empty")
        try select("browse")
        XCTAssertTrue(app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30))
        try capture("tvos-82-browse")
        try openAlbum(album.title)
        revealAlbumActions()
        let add = albumMembershipAction(album.id)
        XCTAssertTrue(add.waitForExistence(timeout: 20)); activate(add)
        // Selecting the action closes its native menu, whose node keeps the label it opened
        // with: reopen the menu to read the change, and require the server's membership.
        awaitLabel(add, "Remove from My Library", albumMenu: true)
        try awaitServerMembership(album.id, added: true)
        try select("library")
        // The add starts a My Library refresh whose spinner sits under the title until it
        // lands: photograph the settled page, the album shown and no refresh in flight.
        let addedAlbum = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS %@", album.title)).firstMatch
#if os(iOS)
        // Recently Added is lazy and follows the destination rows at XXXL.
        // Materialize the actual added tile before waiting for or photographing it.
        revealPhoneAlbumTile(albumTile(album.title))
#endif
        let spinner = app.activityIndicators.firstMatch
        let settled = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            addedAlbum.exists && !spinner.exists
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [settled], timeout: 30), .completed,
                       "Personal Library must show the added album with its refresh settled")
        try capture("tvos-83-library-personal")
#if os(iOS)
        let albums = app.buttons["dulcet.myLibrary.section.albums"].firstMatch
        XCTAssertTrue(albums.waitForExistence(timeout: 15)); activate(albums)
        XCTAssertTrue(app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30))
        XCTAssertTrue(app.buttons["dulcet.myLibrary.section.albums"].firstMatch.waitForNonExistence(timeout: 15))
        try waitForStablePage()
        try capture("tvos-86-personal-albums")
        try select("library")
#endif
        let songs = app.buttons["dulcet.myLibrary.section.songs"].firstMatch
        XCTAssertTrue(songs.waitForExistence(timeout: 15)); activate(songs)
        XCTAssertTrue(app.buttons["dulcet.myLibrary.shuffleAll"].firstMatch.waitForExistence(timeout: 20)
            || app.descendants(matching: .any)["dulcet.myLibrary.songs.empty"].firstMatch.waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["dulcet.myLibrary.section.albums"].firstMatch.waitForNonExistence(timeout: 15),
                      "The Songs page must replace the Library landing page")
        try waitForStablePage()
        try capture("tvos-84-songs")
        try setOffline(true)
        app.terminate()
        try launch(connect: false, variant: baselineVariant)
        try select("library")
        XCTAssertTrue(app.buttons["dulcet.myLibrary.section.albums"].firstMatch.waitForExistence(timeout: 20))
        XCTAssertTrue(app.descendants(matching: .any)["dulcet.reader.deviceOnly"].firstMatch.waitForExistence(timeout: 30))
#if os(iOS)
        revealPhoneAlbumTile(albumTile(album.title))
        XCTAssertTrue(albumTile(album.title).exists, "Offline Library must retain the added album")
#endif
        try waitForStablePage()
        try capture("tvos-85-offline-library")
        try setOffline(false)
    }

#if os(tvOS)
    @MainActor
    func testFullGridMoreOpensAlbumActionsAndMembershipReachesServer() throws {
        continueAfterFailure = false
        try setOffline(false)
        let album = try fixtureAlbum()
        try removeAlbum(album.id)
        defer { try? removeAlbum(album.id) }
        try launch()
        try select("browse")
        try addFromFullGridMore(album)
    }

    private func addFromFullGridMore(_ album: (id: String, title: String)) throws {
        try openAlbumList()
        let tile = albumTile(album.title)
        XCTAssertTrue(tile.waitForExistence(timeout: 30), "The full album grid must render the fixture")
        focus(tile)
        XCTAssertTrue(tile.hasFocus, "The full-grid tile must hold remote focus")
        let add = albumMembershipAction(album.id)
        try capture("TV-Full-Grid-Context-Menu")
        XCUIRemote.shared.press(.select, forDuration: 1.5)
        XCTAssertTrue(add.waitForExistence(timeout: 10), "Long Select must open the tile's native context actions")
        activate(add)
        try awaitServerMembership(album.id, added: true)
        // The same tile's primary Select action must still open its detail after dismissal.
        focus(tile)
        XCUIRemote.shared.press(.select)
        XCTAssertTrue(app.staticTexts["dulcet.album.title"].firstMatch.waitForExistence(timeout: 20))
        print("TV FULL GRID MENU PROOF remoteLongSelect=true membershipServer=true primarySelect=true")
    }
#endif

#if os(iOS)
    func testSparseLibraryLeadsToServerAlbumsAndQuickAddAppearsInLibrary() throws {
        guard UIDevice.current.userInterfaceIdiom == .phone else { throw XCTSkip("iPhone catalog and Library proof") }
        continueAfterFailure = false
        try setOffline(false)
        let album = try fixtureAlbum()
        let response = try rest("getAlbumList2", params: ["type": "alphabeticalByName", "size": "500"])
        let list = try XCTUnwrap(response["albumList2"] as? [String: Any])
        let entries = try XCTUnwrap(list["album"] as? [[String: Any]])
        let seed = try XCTUnwrap(entries.first { $0["id"] as? String != album.id && $0["name"] as? String == "Double Lines" })
        let seedID = try XCTUnwrap(seed["id"] as? String)
        let seedTitle = try XCTUnwrap(seed["name"] as? String)
        defer {
            try? removeAlbum(album.id)
            try? removeAlbum(seedID)
        }
        try removeAlbum(album.id)
        _ = try rest("addToDulcetLibrary", params: ["albumId": seedID])

        try launch()
        try select("library")
        let albums = app.buttons["dulcet.myLibrary.section.albums"].firstMatch
        XCTAssertTrue(albums.waitForExistence(timeout: 30))
        activate(albums)
        let browse = app.buttons["dulcet.myLibrary.albums.browse"].firstMatch
        XCTAssertTrue(browse.waitForExistence(timeout: 30))
        XCTAssertTrue(app.navigationBars["Albums"].exists)
        XCTAssertTrue(albumTile(seedTitle).exists)
        XCTAssertFalse(albumTile(album.title).exists)
        try capture("r9-01-sparse-library-albums")

        let began = ProcessInfo.processInfo.systemUptime
        activate(browse)
        XCTAssertTrue(app.navigationBars["Albums"].firstMatch.waitForExistence(timeout: 30))
        let firstTile = app.buttons["dulcet.library.album"].firstMatch
        XCTAssertTrue(firstTile.waitForExistence(timeout: 30))
        print("R9 FIRST CATALOG TILE observedAfterShortcutSeconds=\(ProcessInfo.processInfo.systemUptime - began)")
        try capture("r9-02-first-server-albums")

        let addID = "dulcet.membership.quick.album.\(album.id)"
        let add = app.buttons[addID].firstMatch
        revealPhoneAlbumTile(add)
        XCTAssertTrue(add.waitForExistence(timeout: 20) && add.isHittable)
        XCTAssertGreaterThanOrEqual(add.frame.width, 44)
        XCTAssertGreaterThanOrEqual(add.frame.height, 44)
        XCTAssertTrue(add.label.contains("Add to My Library"), add.label)
        activate(add)
        awaitLabel(add, "Remove from My Library, " + album.title)
        XCTAssertTrue(app.navigationBars["Albums"].exists)
        try capture("r9-03-catalog-album-added")

        try select("library")
        XCTAssertTrue(app.navigationBars["Albums"].firstMatch.waitForExistence(timeout: 20))
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20),
                      "Returning to Library should show the added album without a manual refresh")
        try capture("r9-04-library-album-added")
        try awaitServerMembership(album.id, added: true)
    }

    /// A song row on iPhone keeps its Library action in its More menu (#549 took the button off the
    /// row). A menu shows the state it opened with, so a change is read by opening it again.
    @MainActor private func awaitTrackLibraryAction(_ expected: String, for title: String) throws {
        let more = app.buttons.matching(NSPredicate(
            format: "identifier == 'dulcet.track.more' AND label == %@", "More, " + title)).firstMatch
        XCTAssertTrue(more.waitForExistence(timeout: 30), "\(title) must offer More: " + app.debugDescription)
        try reveal(more)
        try awaitLibraryAction(expected, for: title, from: more) { activate(more) }
    }

    /// Opens a song's menu until it offers the expected Library action.
    @MainActor private func awaitLibraryAction(_ expected: String, for title: String, from anchor: XCUIElement,
                                               opening open: () -> Void) throws {
        let action = app.buttons.matching(NSPredicate(
            format: "label IN %@", ["Add to My Library", "Remove from My Library", "Remove Album from My Library"])).firstMatch
        var shown = "none"
        let deadline = Date().addingTimeInterval(30)
        repeat {
            open()
            guard action.waitForExistence(timeout: 10) else { continue }
            shown = action.label
            dismissToolbarMenu(anchor, action: action)
            if shown == expected { return }
        } while Date() < deadline
        XCTFail("\(title)'s menu must offer \(expected); it offered \(shown)")
    }

    /// Adding an album marks the album header and every track row as in My Library, keeps them
    /// in agreement after an offline relaunch, names album removal on inherited tracks, exposes
    /// that action and Download in Now Playing, and links My Library's Artists to the server's.
    func testAlbumMembershipAgreesOnTracksOfflineNowPlayingAndArtistsBridge() throws {
        guard UIDevice.current.userInterfaceIdiom == .phone else { throw XCTSkip("iPhone membership consistency proof") }
        continueAfterFailure = false
        try setOffline(false)
        let album = try fixtureAlbum()
        let albumResponse = try rest("getAlbum", params: ["id": album.id])
        let detail = try XCTUnwrap(albumResponse["album"] as? [String: Any])
        let songs = try XCTUnwrap(detail["song"] as? [[String: Any]])
        let trackIDs = try songs.map { try XCTUnwrap($0["id"] as? String) }
        let trackTitles = try songs.map { try XCTUnwrap($0["title"] as? String) }
        XCTAssertGreaterThanOrEqual(trackIDs.count, 2, "Fixture album must hold at least two tracks")
        defer {
            try? setOffline(false)
            try? removeAlbum(album.id)
        }
        try removeAlbum(album.id)

        try launch()

        // 1. Library > Artists shows Artists and bridges directly to the server's.
        try select("library")
        let artistsSection = app.buttons["dulcet.myLibrary.section.artists"].firstMatch
        XCTAssertTrue(artistsSection.waitForExistence(timeout: 30))
        activate(artistsSection)
        XCTAssertTrue(app.navigationBars["Artists"].firstMatch.waitForExistence(timeout: 20))
        let browseArtists = app.buttons["dulcet.myLibrary.artists.browse"].firstMatch
        XCTAssertTrue(browseArtists.waitForExistence(timeout: 20))
        try capture("r10-01-library-artists-bridge")
        activate(browseArtists)
        XCTAssertTrue(app.buttons["dulcet.library.artist"].firstMatch.waitForExistence(timeout: 30))

        // 2. Open the fixture album from Browse, add it from the header, and verify header + every track agree.
        try select("browse")
        // Return to Browse root if Browse is sitting on Artists.
        for _ in 0..<4 {
            if app.buttons["dulcet.reader.section.albums"].firstMatch.exists { break }
            let back = app.navigationBars.buttons.element(boundBy: 0)
            guard back.exists else { break }
            back.tap()
        }
        try openAlbum(album.title)
        let headerButton = app.buttons["dulcet.membership.quick.album.\(album.id)"].firstMatch
        XCTAssertTrue(headerButton.waitForExistence(timeout: 20))
        XCTAssertTrue(headerButton.label.contains("Add to My Library"), headerButton.label)
        for title in trackTitles { try awaitTrackLibraryAction("Add to My Library", for: title) }

        activate(headerButton)
        awaitLabel(headerButton, "Remove from My Library, " + album.title)
        for title in trackTitles { try awaitTrackLibraryAction("Remove Album from My Library", for: title) }
        try capture("r10-02-album-added-tracks-agree")
        try awaitServerMembership(album.id, added: true)

        // 3. Search finds the same inherited membership; playing that result carries it to Now Playing.
        try select("search")
        let searchField = dulcetSearchField(in: app)
        XCTAssertTrue(searchField.waitForExistence(timeout: 20))
        activate(searchField)
        searchField.typeText(trackTitles[0])
        searchField.typeText("\n")
        // The whole title finds one song, which leads as the Top Result card. Its trailing button is
        // Play, so its menu opens from a long press.
        let firstTrack = app.buttons.matching(NSPredicate(
            format: "identifier == 'dulcet.search.topResult' AND label BEGINSWITH %@", trackTitles[0])).firstMatch
        XCTAssertTrue(firstTrack.waitForExistence(timeout: 30), "Search must lead with \(trackTitles[0]): " + app.debugDescription)
        try awaitLibraryAction("Remove Album from My Library", for: trackTitles[0], from: firstTrack) {
            firstTrack.press(forDuration: 1)
        }
        XCTAssertFalse(app.buttons["dulcet.mini-player.open"].exists, "Opening the result's menu must not play it")
        activate(firstTrack)
        let miniPlayerOpen = app.buttons["dulcet.mini-player.open"].firstMatch
        XCTAssertTrue(miniPlayerOpen.waitForExistence(timeout: 30))
        let miniFrame = miniPlayerOpen.frame
        XCTAssertFalse(miniFrame.isEmpty, "Mini player must have a visible frame")
        let pause = app.buttons["dulcet.mini-player.play-pause"].firstMatch
        XCTAssertTrue(pause.waitForExistence(timeout: 10) && pause.label == "Pause", "Hold this track before it can advance")
        activate(pause)
        awaitLabel(pause, "Play")
        app.coordinate(withNormalizedOffset: .zero)
            .withOffset(CGVector(dx: miniFrame.midX - app.frame.minX, dy: miniFrame.midY - app.frame.minY))
            .tap()
        let nowPlayingMore = app.buttons["dulcet.now-playing.more"].firstMatch
        XCTAssertTrue(nowPlayingMore.waitForExistence(timeout: 20))
        activate(nowPlayingMore)
        let nowPlayingRemove = app.descendants(matching: .any)
            .matching(NSPredicate(format: "identifier == %@ OR label == %@", "dulcet.membership.track.\(trackIDs[0])", "Remove Album from My Library")).firstMatch
        XCTAssertTrue(nowPlayingRemove.waitForExistence(timeout: 15), app.debugDescription)
        let nowPlayingDownload = app.descendants(matching: .any)
            .matching(NSPredicate(format: "identifier == 'dulcet.now-playing.download' OR label IN %@", ["Download", "Remove Download", "Retry Download", "Download Again"])).firstMatch
        XCTAssertTrue(nowPlayingDownload.waitForExistence(timeout: 15), app.debugDescription)
        try capture("r10-03-now-playing-menu")

        // 4. Cut the route, relaunch offline, open the album from Library > Albums, and verify header + every track still agree.
        app.terminate()
        try setOffline(true)
        try launch(connect: false)
        try select("library")
        let albumsSection = app.buttons["dulcet.myLibrary.section.albums"].firstMatch
        XCTAssertTrue(albumsSection.waitForExistence(timeout: 20))
        activate(albumsSection)
        let offlineTile = albumTile(album.title)
        XCTAssertTrue(offlineTile.waitForExistence(timeout: 20))
        activate(offlineTile)
        XCTAssertTrue(app.staticTexts["dulcet.album.title"].firstMatch.waitForExistence(timeout: 20))
        let offlineHeader = app.buttons["dulcet.membership.quick.album.\(album.id)"].firstMatch
        XCTAssertTrue(offlineHeader.waitForExistence(timeout: 20))
        awaitLabel(offlineHeader, "Remove from My Library, " + album.title)
        for title in trackTitles { try awaitTrackLibraryAction("Remove Album from My Library", for: title) }
        try capture("r10-04-offline-relaunch-album-agrees")
    }
#endif

    @MainActor
    func testBrowseAddRemoveRelaunchAndOfflineReplay() throws {
        continueAfterFailure = false
        try setOffline(false)
        let album = try fixtureAlbum()
        try removeAlbum(album.id)
        try launch()
        try select("library")
        XCTAssertTrue(app.buttons["dulcet.myLibrary.section.albums"].waitForExistence(timeout: 30))
        try select("browse")
#if os(tvOS)
        try addFromFullGridMore(album)
        try select("library")
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20))
        try awaitServerMembership(album.id, added: true)
        try removeAlbum(album.id)
        app.terminate(); try launch()
        try select("browse")
#endif
        try openAlbum(album.title)
        revealAlbumActions()
        let add = albumMembershipAction(album.id)
        XCTAssertTrue(add.waitForExistence(timeout: 30))
        XCTAssertEqual(actionText(add), "Add to My Library")
        activate(add)
        awaitLabel(add, "Remove from My Library", albumMenu: true)
        // The menu names no album: the server must record this album's membership.
        try awaitServerMembership(album.id, added: true)
#if !os(tvOS)
        dismissAlbumActions(add)
        // The production reader expands the newly added album, and the existing executor
        // downloads it without an explicit Download action. Cut only this account's HTTP
        // route before playing, so the native engine must consume the retained local file.
        let albumResponse = try rest("getAlbum", params: ["id": album.id])
        let detail = try XCTUnwrap(albumResponse["album"] as? [String: Any])
        let songs = try XCTUnwrap(detail["song"] as? [[String: Any]])
        let songTitle = try XCTUnwrap(songs.first?["title"] as? String)
        let song = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@ OR label BEGINSWITH %@",
                                                    songTitle, "Current song, " + songTitle)).firstMatch
        XCTAssertTrue(song.waitForExistence(timeout: 20), app.debugDescription)
        let downloaded = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value CONTAINS %@", "Downloaded"), object: song)
        XCTAssertEqual(XCTWaiter.wait(for: [downloaded], timeout: 90), .completed,
                       "Adding an album must automatically download its songs through the production reader")
        try setOffline(true)
        activate(song)
        let playPause = app.buttons["dulcet.mini-player.play-pause"].firstMatch
        XCTAssertTrue(playPause.waitForExistence(timeout: 30), app.debugDescription)
        awaitLabel(playPause, "Pause")
        XCTAssertTrue(app.buttons["dulcet.mini-player.open"].firstMatch.label.contains(songTitle))
        try capture("Offline-Automatic-Album-Playback")
        print("OFFLINE-AUTO-UI account=\(user) trigger=album-add downloaded=true route=offline engine=playing")
        app.terminate()
        try setOffline(false)
        try launch()
#endif
        try select("library")
        // The compact root's destination rows precede its lazy Recently Added grid.
        // Relaunch resets its scroll position; reveal the actual tile before observing it.
        revealPhoneAlbumTile(albumTile(album.title))
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20))
        try awaitServerMembership(album.id, added: true)
        app.terminate()
        try launch(connect: false)
        try select("library")
        revealPhoneAlbumTile(albumTile(album.title))
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20), "Saved account paints its durable My Library without reconnecting")
        activate(albumTile(album.title))
        revealAlbumActions()
        let remove = albumMembershipAction(album.id)
        XCTAssertTrue(remove.waitForExistence(timeout: 20))
        activate(remove)
        try select("library")
        XCTAssertTrue(app.buttons["dulcet.myLibrary.section.albums"].waitForExistence(timeout: 20))
        // Restore online to flush the durable remove, then cut only this fixture's HTTP route.
        app.terminate(); try launch()
        try awaitServerMembership(album.id, added: false)
        try select("browse"); try openAlbum(album.title)
        try setOffline(true)
        revealAlbumActions()
        let offlineAdd = albumMembershipAction(album.id)
        activate(offlineAdd)
        awaitLabel(offlineAdd, "Remove from My Library", albumMenu: true)
        try select("library")
        revealPhoneAlbumTile(albumTile(album.title))
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20))
        // A direct read bypasses the offline proxy: it proves the write has not reached the server.
        let pendingBeforeRelaunch = try serverContains(album.id)
        XCTAssertFalse(pendingBeforeRelaunch)
        app.terminate()
#if os(iOS)
        // Native compact rows now fit at default size. Largest text creates the real
        // offscreen/reveal condition without depending on removed introductory content.
        try launch(connect: false, variant: UIDevice.current.userInterfaceIdiom == .phone ? "largest-text" : "light")
#else
        try launch(connect: false)
#endif
        try select("library")
#if os(iOS)
        if UIDevice.current.userInterfaceIdiom == .phone {
            // Require an actual scroll at the largest text size, then require the durable
            // album to publish and become actionable after that scroll.
            // The List may not publish the offscreen section header until it scrolls.
            // Prove the visible category root first; the scroll below must reveal the album.
            XCTAssertTrue(app.buttons["dulcet.myLibrary.section.playlists"].waitForExistence(timeout: 20),
                          "The offline Library category root must paint before revealing its lazy album: " + app.debugDescription)
            XCTAssertFalse(albumTile(album.title).isHittable,
                           "The largest-text offline root must begin with its album below the viewport")
            let scrolls = revealPhoneAlbumTile(albumTile(album.title))
            XCTAssertGreaterThan(scrolls, 0, "The offline relaunch proof must actually reveal the lazy grid")
            XCTAssertTrue(albumTile(album.title).isHittable)
            print("MY LIBRARY OFFLINE RELAUNCH lazy-grid-revealed scrolls=\(scrolls)")
        }
#endif
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20), "Offline relaunch paints the durable pending add before reconnect")
        let pendingAfterRelaunch = try serverContains(album.id)
        XCTAssertFalse(pendingAfterRelaunch)
        app.terminate()
        try setOffline(false)
        try launch()
        try select("library")
        revealPhoneAlbumTile(albumTile(album.title))
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20))
        try awaitServerMembership(album.id, added: true)
        try removeAlbum(album.id)
    }

    /// Drives the production library on each Apple shell using disposable server metadata.
    @MainActor
    func testLibraryDepthPinSurvivesRelaunchAndOfflineDestinationsRemainReachable() throws {
        continueAfterFailure = false
        try setOffline(false)
        let album = try fixtureAlbum()
        try launch()
        try select("browse")
        try openAlbum(album.title)
        revealAlbumActions()
        let pin = albumPinAction(album.id)
        XCTAssertTrue(pin.waitForExistence(timeout: 20))
        if !actionText(pin).hasPrefix("Unpin") { activate(pin) }
        awaitLabel(pin, "Unpin \(album.title)", albumMenu: true)
        app.terminate()
        try setOffline(true)
        try launch(connect: false)
        try select("library")
#if os(iOS)
        // The offline banner can arrive after the saved pin and move every List row
        // between XCTest measuring Downloaded and delivering its touch.
        XCTAssertTrue(libraryOfflineStatus.waitForExistence(timeout: 60), "Library must say it is offline: " + app.debugDescription)
#endif
#if os(macOS)
        // On the hosted Mac, this exact query reports firstMatch=false but count=1 and
        // indexed.exists=true. Avoid the firstMatch shortcut without changing the target.
        let pinnedHeading = app.staticTexts
            .matching(identifier: "dulcet.library.pinned.title").element(boundBy: 0)
#else
        let pinnedHeading = app.staticTexts["dulcet.library.pinned.title"].firstMatch
#endif
        XCTAssertTrue(pinnedHeading.waitForExistence(timeout: 20))
        XCTAssertEqual(pinnedHeading.label, "Pinned", "The actual pinned section heading must be present")
        print("MY LIBRARY PIN heading=\(pinnedHeading.label)")
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20), "Pinned metadata must survive an offline relaunch")
        try capture("Library-Depth-Pinned-Offline")
        let downloaded = app.buttons["dulcet.library.downloaded"].firstMatch
#if os(tvOS)
        XCTAssertFalse(downloaded.exists, "Apple TV has no durable user-managed media downloads in v1")
#else
        XCTAssertTrue(downloaded.waitForExistence(timeout: 10))
#if os(iOS)
        withoutIdleWaits { [self] in
            XCTAssertTrue(activateDestination(downloaded), "Downloaded must be an enabled, visible navigation row")
        }
#else
        activate(downloaded)
#endif
#if os(iOS)
        XCTAssertTrue(app.navigationBars["Downloaded"].firstMatch.waitForExistence(timeout: 20), app.debugDescription)
#else
        let sectionPicker = app.descendants(matching: .any)["dulcet.downloaded.section"].firstMatch
        XCTAssertTrue(sectionPicker.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertTrue(app.staticTexts["Music stored on this device, ready to play offline."].firstMatch.waitForExistence(timeout: 20))
#endif
        try capture("Library-Depth-Downloaded")
        try select("library")
#endif
        try select("browse")
        let songs = app.buttons["dulcet.library.songs"].firstMatch
        XCTAssertTrue(songs.waitForExistence(timeout: 10))
#if os(iOS)
        // Offline status occupies space above the native list. Wait for it to take
        // its place before resolving the row's frame, then tap the row's center.
        let deviceOnly = app.descendants(matching: .any)["dulcet.reader.deviceOnly"].firstMatch
        XCTAssertTrue(deviceOnly.waitForExistence(timeout: 30), "Browse must reflect the offline route")
        withoutIdleWaits { [self] in
            revealInNew(songs)
            XCTAssertTrue(activateDestination(songs), "Songs must be an enabled, visible navigation row")
        }
#else
#if os(macOS)
        revealInNew(songs)
#endif
        activate(songs)
#endif
#if os(tvOS)
        // On TV the sort is a menu naming its choice. Restrict the query rather than collecting
        // every accessibility descendant in the cached Songs list.
        let sort = app.buttons["dulcet.library.songs.sort"].firstMatch
        XCTAssertTrue(sort.waitForExistence(timeout: 20))
        XCTAssertEqual(sort.value as? String, "Title")
#else
        let sort = app.descendants(matching: .any)["dulcet.library.songs.sort"].firstMatch
        XCTAssertTrue(sort.waitForExistence(timeout: 20), "The Songs row must open Songs with its sort control: " + app.debugDescription)
#endif
        try capture("Library-Depth-Songs")
#if os(iOS)
        // Return along the opened stack before testing reconnect on the Browse root.
        let back = app.navigationBars.buttons["BackButton"].firstMatch
        XCTAssertTrue(back.waitForExistence(timeout: 10), "Songs must expose its native Back control")
        withoutIdleWaits { [self] in activate(back) }
        XCTAssertTrue(songs.waitForExistence(timeout: 20), "Back must return to the Browse root")
#endif
        try setOffline(false)
        try select("browse")
        try openAlbum(album.title, waitForReconnect: true)
        revealAlbumActions()
        let unpin = albumPinAction(album.id)
        XCTAssertTrue(unpin.waitForExistence(timeout: 20))
        if actionText(unpin).hasPrefix("Unpin") { activate(unpin) }
        awaitLabel(unpin, "Pin \(album.title)", albumMenu: true)
    }

#if !os(tvOS)
    /// An album downloaded on this device, never added to My Library, is in Library > Albums
    /// online and after an offline relaunch, and the download writes nothing to the server
    /// (spec §28, 2026-11-26). Offline, Library shows its offline line, never the empty poster.
    @MainActor
    func testDownloadedAlbumIsInLibraryOfflineWithoutAServerWrite() throws {
        continueAfterFailure = false
        try setOffline(false)
        let album = try fixtureAlbum()
        try removeAlbum(album.id)
        try launch()
        try select("browse")
        try openAlbum(album.title)
        revealAlbumActions()
        let download = albumMenuAction(titles: ["Download"], identifier: NSPredicate(format: "identifier == 'dulcet.album.download'"))
        XCTAssertTrue(download.waitForExistence(timeout: 20), app.debugDescription)
        activate(download)
        let albumResponse = try rest("getAlbum", params: ["id": album.id])
        let detail = try XCTUnwrap(albumResponse["album"] as? [String: Any])
        let songTitle = try XCTUnwrap((detail["song"] as? [[String: Any]])?.first?["title"] as? String)
        let song = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", songTitle)).firstMatch
        XCTAssertTrue(song.waitForExistence(timeout: 20), app.debugDescription)
        let downloaded = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value CONTAINS %@", "Downloaded"), object: song)
        XCTAssertEqual(XCTWaiter.wait(for: [downloaded], timeout: 90), .completed, "The album's Download must store its songs")
        XCTAssertFalse(try serverContains(album.id), "A download is not a My Library write")
        try select("library")
        let albums = app.buttons["dulcet.myLibrary.section.albums"].firstMatch
        XCTAssertTrue(albums.waitForExistence(timeout: 20), "Library must open its sections, not the empty poster: " + app.debugDescription)
        activate(albums)
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20), "Online, the downloaded album is in Library > Albums")
        try capture("Downloads-Library-Albums-Online")
        app.terminate()
        try setOffline(true)
        defer { try? setOffline(false) }
        try launch(connect: false)
        try select("library")
        XCTAssertFalse(app.staticTexts["Your Library Starts Here"].firstMatch.exists, "Offline with downloads, Library is never the empty poster")
        XCTAssertTrue(app.buttons["dulcet.myLibrary.section.albums"].firstMatch.waitForExistence(timeout: 20), app.debugDescription)
        // A relaunch that has not reconnected states it once in the account banner; a session that
        // drops offline states it in My Library's own status line.
        XCTAssertTrue(libraryOfflineStatus.waitForExistence(timeout: 60), "Library must say it is offline: " + app.debugDescription)
        try capture("Downloads-Library-Offline")
        activate(app.buttons["dulcet.myLibrary.section.albums"].firstMatch)
        XCTAssertTrue(albumTile(album.title).waitForExistence(timeout: 20), "Offline, the downloaded album is in Library > Albums")
        try capture("Downloads-Library-Albums-Offline")
        try select("library")
        let songs = app.buttons["dulcet.myLibrary.section.songs"].firstMatch
        XCTAssertTrue(songs.waitForExistence(timeout: 20))
        activate(songs)
        XCTAssertTrue(app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", songTitle)).firstMatch.waitForExistence(timeout: 20),
                      "Offline, Library > Songs lists the downloaded songs: " + app.debugDescription)
        XCTAssertFalse(app.staticTexts["Nothing here yet"].firstMatch.exists)
        try capture("Downloads-Library-Songs-Offline")
        XCTAssertFalse(try serverContains(album.id), "Offline reading must not have queued a membership write")
    }

    /// Catalog order, durable category selection, shuffle queue, and artist depth through UI.
    @MainActor
    func testIPhoneLibrarySortShuffleAndArtistDepth() throws {
#if os(iOS)
        guard UIDevice.current.userInterfaceIdiom == .phone else { throw XCTSkip("Compact library proof") }
        continueAfterFailure = false
        try setOffline(false)
        let album = try fixtureAlbum()
        try removeAlbum(album.id)
        defer { try? removeAlbum(album.id) }
        let search = try rest("search3", params: ["query": "Dulcet", "songCount": "40", "albumCount": "0", "artistCount": "0"])
        let result = try XCTUnwrap(search["searchResult3"] as? [String: Any])
        let songsToPlay = try XCTUnwrap(result["song"] as? [[String: Any]])
        let artistSongIDs = songsToPlay.filter { $0["artist"] as? String == "Dulcet Fixtures" }.compactMap { $0["id"] as? String }
        var plays = 0
        for id in artistSongIDs.prefix(10) {
            _ = try rest("scrobble", params: ["id": id, "submission": "true"])
            plays += 1
        }
        XCTAssertEqual(plays, 10, "The disposable artist must have ten real played songs")
        let topSongsResponse = try rest("getTopSongs", params: ["artist": "Dulcet Fixtures", "count": "20"])
        let topSongsBody = try XCTUnwrap(topSongsResponse["topSongs"] as? [String: Any])
        let topSongs = try XCTUnwrap(topSongsBody["song"] as? [[String: Any]])
        XCTAssertEqual(topSongs.count, 20, "The reader's bounded Top Songs request must return twenty songs")
        let finalTopSongTitle = try XCTUnwrap(topSongs.last?["title"] as? String)
        XCTAssertEqual(topSongs.filter { $0["title"] as? String == finalTopSongTitle }.count, 1,
                       "The final Top Song must have a unique visible title")
        try launch()
        try select("browse")
        let albums = app.buttons["dulcet.reader.section.albums"].firstMatch
        try reveal(albums)
        activate(albums)
        let options = app.buttons["dulcet.library.albums.options"].firstMatch
        XCTAssertTrue(options.waitForExistence(timeout: 20)); activate(options)
        let sort = app.buttons["dulcet.library.albums.sort"].firstMatch
        XCTAssertTrue(sort.waitForExistence(timeout: 20))
        activate(sort)
        let release = app.buttons["Release Date"].firstMatch
        XCTAssertTrue(release.waitForExistence(timeout: 10))
        activate(release)
        XCTAssertTrue(options.waitForExistence(timeout: 10)); activate(options)
        XCTAssertTrue(sort.waitForExistence(timeout: 10))
        dismissToolbarMenu(options, action: sort)
        XCTAssertTrue(app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 20))
        try capture("Library-Depth-Release-Sort")
        app.terminate()
        try launch(connect: false)
        try select("browse")
        try reveal(albums); activate(albums)
        XCTAssertTrue(options.waitForExistence(timeout: 10)); activate(options)
        XCTAssertTrue(sort.waitForExistence(timeout: 20))
        // UIKit's native submenu exports Sort By without its SwiftUI accessibilityValue.
        // Read the actual selected Picker action inside it after the saved launch.
        activate(sort)
        XCTAssertTrue(release.waitForExistence(timeout: 10))
        XCTAssertTrue(release.isSelected, "The selected Release Date action must survive relaunch")
        dismissToolbarMenu(options, action: release)
        dismissToolbarMenu(options, action: sort)
        // Return through a different tab and reselect Browse to reach its navigation root.
        try select("library"); try select("browse")
        for _ in 0..<8 {
            if app.buttons["dulcet.reader.section.artists"].exists { break }
            let back = app.navigationBars.buttons.firstMatch
            guard back.exists else { break }
            back.tap()
        }
        let artists = app.buttons["dulcet.reader.section.artists"].firstMatch
        try reveal(artists); activate(artists)
        let artist = app.buttons["dulcet.library.artist"].firstMatch
        XCTAssertTrue(artist.waitForExistence(timeout: 20)); activate(artist)
        let artistAlbum = app.buttons["dulcet.library.album"].firstMatch
        try reveal(artistAlbum)
        XCTAssertTrue(artistAlbum.exists, "Artist discography contains the fixture's albums")
        app.scrollViews.firstMatch.swipeUp()
        XCTAssertTrue(artistAlbum.isHittable, "The discography can be brought fully into the compact viewport")
        try capture("Library-Depth-Artist-Discography")
        // The first artist only shares an album credit, so it has no songs of its own, and an
        // artist page leaves out an empty Top Songs. Require it on the fixture's credited artist.
        app.navigationBars.buttons.firstMatch.tap()
        let creditedArtist = app.buttons.matching(NSPredicate(format: "identifier == %@ AND label BEGINSWITH %@",
            "dulcet.library.artist", "Dulcet Fixtures,")).firstMatch
        try reveal(creditedArtist); activate(creditedArtist)
        XCTAssertTrue(app.staticTexts["Top Songs"].firstMatch.waitForExistence(timeout: 20))
        // The surrounding section's identifier reaches its row and More controls; their own
        // identifiers do not replace it on iOS. Count only the four play controls, not its header.
        let previewRows = app.buttons.matching(NSPredicate(
            format: "identifier == %@ AND label != %@ AND NOT label BEGINSWITH %@",
            "dulcet.artist.topSongs", "Top Songs, See All", "More, "))
        XCTAssertEqual(previewRows.count, 4, app.debugDescription)
        try capture("Library-Depth-Artist-Top-Songs")
        let seeAll = app.buttons.matching(NSPredicate(format: "identifier == %@ AND label == %@",
            "dulcet.artist.topSongs", "Top Songs, See All")).firstMatch
        XCTAssertTrue(seeAll.waitForExistence(timeout: 20))
        activate(seeAll)
        XCTAssertTrue(app.navigationBars["Top Songs"].firstMatch.waitForExistence(timeout: 20))
        try capture("Library-Depth-Artist-All-Top-Songs")
        let finalTopSong = app.buttons.matching(NSPredicate(format: "identifier == %@ AND label BEGINSWITH %@",
            "dulcet.reader.track", finalTopSongTitle)).firstMatch
        try reveal(finalTopSong)
        XCTAssertTrue(finalTopSong.exists && finalTopSong.isHittable,
                      "See All must reach the server oracle's final song: \(finalTopSongTitle)")
        XCTAssertFalse(app.buttons["dulcet.library.loadMore"].exists,
                       "The bounded full page must not offer a read that cannot add rows")
        app.navigationBars.buttons.firstMatch.tap()
        let add = app.buttons["dulcet.membership.quick.album.\(album.id)"].firstMatch
        revealPhoneAlbumTile(add)
        XCTAssertTrue(add.waitForExistence(timeout: 20) && add.isHittable, app.debugDescription)
        XCTAssertGreaterThanOrEqual(add.frame.width, 44)
        XCTAssertGreaterThanOrEqual(add.frame.height, 44)
        XCTAssertTrue(add.label.contains("Add to My Library"), add.label)
        activate(add)
        awaitLabel(add, "Remove from My Library, " + album.title)
        try awaitServerMembership(album.id, added: true)
        try capture("Library-Depth-Artist-Quick-Add")
        // The unrelated Songs proof starts at the catalog root, not a retained artist page.
        for _ in 0..<3 {
            if app.buttons["dulcet.library.songs"].exists { break }
            let back = app.navigationBars.buttons.firstMatch
            guard back.exists else { break }
            back.tap()
        }
        // This proof shuffles the complete server catalog. Its destination is Browse;
        // Library's Songs category contains only personal membership.
        try select("browse")
        let songs = app.buttons["dulcet.library.songs"].firstMatch
        try reveal(songs); activate(songs)
        let shuffle = app.buttons["dulcet.songs.shuffleAll"].firstMatch
        XCTAssertTrue(shuffle.waitForExistence(timeout: 20)); XCTAssertTrue(shuffle.isEnabled)
        activate(shuffle)
        XCTAssertTrue(app.buttons["dulcet.mini-player.open"].firstMatch.waitForExistence(timeout: 30), "Shuffle All creates a real playback queue")
        try capture("Library-Depth-Shuffle-All")
        print("LIBRARY DEPTH IPHONE sort=releaseDate persisted=true artistTopSongs=4/\(topSongs.count) finalSongReached=true artistQuickAdd=true discography=true shuffleQueue=true")
#else
        throw XCTSkip("iPhone library proof")
#endif
    }

    @MainActor
    func testCatalogBrowseSpeedIndexAndNoUnreachableBanner() throws {
        continueAfterFailure = false
#if os(iOS)
        let serverURL = ProcessInfo.processInfo.environment["DULCET_CATALOG_PROOF_SERVER"] ?? base
        try launch(server: serverURL)

        func openBrowseSection(_ identifier: String) throws {
            try select("browse")
            // If already pushed on the Browse stack, tap Browse again to pop to root.
            let target = app.buttons[identifier].firstMatch
            if !target.waitForExistence(timeout: 3) {
                try select("browse")
            }
            try reveal(target)
            activate(target)
        }

        // 1. Browse > Server Songs: fast load, no unreachable banner, no prose notes, A-Z jump.
        let songsStart = Date()
        try openBrowseSection("dulcet.library.songs")
        let songsIndex = app.descendants(matching: .any)["dulcet.catalog.index"].firstMatch
        XCTAssertTrue(songsIndex.waitForExistence(timeout: 15), "Server Songs A-Z index must appear once rows load")
        let songsLoadSeconds = Date().timeIntervalSince(songsStart)
        XCTAssertFalse(app.descendants(matching: .any)["dulcet.reader.status.connection"].firstMatch.exists,
                       "Server Songs must not show Can't reach your server while the server answers")
        XCTAssertFalse(app.staticTexts["Songs in this account. Sorting and filtering apply to the loaded songs; scroll to load more."].firstMatch.exists)
        XCTAssertFalse(app.staticTexts["Starts a queue of up to 500 random server songs. Offline, shuffles the songs available on this device."].firstMatch.exists)
        XCTAssertTrue(app.buttons["dulcet.songs.shuffleAll"].firstMatch.exists)
        try capture("catalog-01-songs-top")

        let songsJumpStart = Date()
        let songsP = app.descendants(matching: .any)["dulcet.catalog.index.P"].firstMatch
        XCTAssertTrue(songsP.waitForExistence(timeout: 5))
        songsP.tap()
        let pTrack = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] %@", "P Track")).firstMatch
        let songsJumped = pTrack.waitForExistence(timeout: 10)
        let songsJumpSeconds = Date().timeIntervalSince(songsJumpStart)
        if ProcessInfo.processInfo.environment["DULCET_CATALOG_PROOF_SERVER"] != nil {
            XCTAssertTrue(songsJumped, "Jumping to P on the 3,000-song catalog must land on P tracks")
        }
        try capture("catalog-02-songs-jump-P")

        // 2. Browse > Genres and opening a genre.
        let genresStart = Date()
        try openBrowseSection("dulcet.reader.section.genres")
        let hipHop = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] %@", "Abstract Hip Hop")).firstMatch
        let genreReady = hipHop.waitForExistence(timeout: 10)
        let genresLoadSeconds = Date().timeIntervalSince(genresStart)
        if ProcessInfo.processInfo.environment["DULCET_CATALOG_PROOF_SERVER"] != nil {
            XCTAssertTrue(genreReady, "Genres must load fast on the 3,000-song catalog")
        }
        try capture("catalog-03-genres")

        var genreDetailLoadSeconds = -1.0
        if hipHop.exists {
            let detailStart = Date()
            activate(hipHop)
            let genreTrack = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] %@", "Track")).firstMatch
            XCTAssertTrue(genreTrack.waitForExistence(timeout: 10), "Genre detail tracks must load fast")
            genreDetailLoadSeconds = Date().timeIntervalSince(detailStart)
            try capture("catalog-04-genre-detail")
        }

        // 3. Browse > Artists: fast load, server artist images, A-Z jump.
        let artistsStart = Date()
        try openBrowseSection("dulcet.reader.section.artists")
        let artistsIndex = app.descendants(matching: .any)["dulcet.catalog.index"].firstMatch
        XCTAssertTrue(artistsIndex.waitForExistence(timeout: 15), "Artists A-Z index must appear once rows load")
        let artistsLoadSeconds = Date().timeIntervalSince(artistsStart)
        RunLoop.current.run(until: Date().addingTimeInterval(1.0))
        try capture("catalog-05-artists-top")

        let artistsJumpStart = Date()
        let artistsM = app.descendants(matching: .any)["dulcet.catalog.index.M"].firstMatch
        XCTAssertTrue(artistsM.waitForExistence(timeout: 5))
        artistsM.tap()
        let mArtist = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] %@", "M Artist")).firstMatch
        let artistsJumped = mArtist.waitForExistence(timeout: 5)
        let artistsJumpSeconds = Date().timeIntervalSince(artistsJumpStart)
        if ProcessInfo.processInfo.environment["DULCET_CATALOG_PROOF_SERVER"] != nil {
            XCTAssertTrue(artistsJumped, "Jumping to M in Artists must scroll to M artists")
        }
        try capture("catalog-06-artists-jump-M")

        // 4. Browse > Server Albums: fast load, A-Z jump.
        let albumsStart = Date()
        try openBrowseSection("dulcet.reader.section.albums")
        let albumsIndex = app.descendants(matching: .any)["dulcet.catalog.index"].firstMatch
        XCTAssertTrue(albumsIndex.waitForExistence(timeout: 15), "Albums A-Z index must appear once tiles load")
        let albumsLoadSeconds = Date().timeIntervalSince(albumsStart)
        RunLoop.current.run(until: Date().addingTimeInterval(0.8))
        try capture("catalog-07-albums-top")

        let albumsJumpStart = Date()
        let albumsM = app.descendants(matching: .any)["dulcet.catalog.index.M"].firstMatch
        XCTAssertTrue(albumsM.waitForExistence(timeout: 5))
        albumsM.tap()
        let mAlbum = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] %@", "M Album")).firstMatch
        let albumsJumped = mAlbum.waitForExistence(timeout: 10)
        let albumsJumpSeconds = Date().timeIntervalSince(albumsJumpStart)
        if ProcessInfo.processInfo.environment["DULCET_CATALOG_PROOF_SERVER"] != nil {
            XCTAssertTrue(albumsJumped, "Jumping to M in Server Albums must land on M albums")
        }
        try capture("catalog-08-albums-jump-M")

        print(String(
            format: "CATALOG PROOF TIMINGS songs=%.2fs songsJumpP=%.2fs genres=%.2fs genreDetail=%.2fs artists=%.2fs artistsJumpM=%.2fs albums=%.2fs albumsJumpM=%.2fs",
            songsLoadSeconds, songsJumpSeconds, genresLoadSeconds, genreDetailLoadSeconds,
            artistsLoadSeconds, artistsJumpSeconds, albumsLoadSeconds, albumsJumpSeconds
        ))
#else
        throw XCTSkip("iPhone catalog proof")
#endif
    }

#if os(iOS)
    @MainActor private func reveal(_ element: XCUIElement) throws {
        for _ in 0..<12 {
            if element.exists && element.isHittable { return }
            let list = app.collectionViews.firstMatch
            if list.exists { list.swipeUp() }
            else { app.scrollViews.firstMatch.swipeUp() }
        }
        XCTAssertTrue(element.waitForExistence(timeout: 10))
        XCTAssertTrue(element.isHittable)
    }
#endif

    @MainActor
    func testLibrarySearchGroupsAndWhatWasOpenedSurviveRelaunch() throws {
        continueAfterFailure = false
        try setOffline(false)
        try launch()
        try select("search")
#if os(iOS)
        let field = dulcetSearchField(in: app)
#else
        let field = app.descendants(matching: .any).matching(NSPredicate(format: "identifier == %@ OR elementType == %d", "dulcet.search.field", XCUIElement.ElementType.searchField.rawValue)).firstMatch
#endif
        XCTAssertTrue(field.waitForExistence(timeout: 20))
        activate(field)
        field.typeText("Dulcet")
        let artists = app.buttons["dulcet.search.group.artist"].firstMatch
        let albums = app.buttons["dulcet.search.group.album"].firstMatch
        let songs = app.buttons["dulcet.search.group.track"].firstMatch
        XCTAssertTrue(artists.waitForExistence(timeout: 30))
        XCTAssertTrue(albums.waitForExistence(timeout: 30))
        XCTAssertTrue(songs.waitForExistence(timeout: 30))
        activate(artists)
        XCTAssertTrue(app.buttons["dulcet.search.group.all"].firstMatch.waitForExistence(timeout: 10))
        let resultCount = app.staticTexts["dulcet.search.resultCount"].firstMatch
        XCTAssertTrue(resultCount.waitForExistence(timeout: 10))
#if os(macOS)
        let countText = NSPredicate(format: "value == %@", "1 result")
#else
        let countText = NSPredicate(format: "label == %@", "1 result")
#endif
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: countText, object: resultCount)], timeout: 20), .completed,
                       "The selected Artists group counts its own results")
#if os(macOS)
        XCTAssertEqual(resultCount.value as? String, "1 result")
        // SwiftUI's native Table is a SwiftUIOutlineTableView with AXOutline role.
        // Scope it by the rendered result so the sidebar's outline cannot satisfy this proof.
        let artistResults = app.outlines.containing(.staticText, identifier: "dulcet.search.result.0")
            .element(boundBy: 0)
        XCTAssertTrue(artistResults.waitForExistence(timeout: 20), "The selected group must render its real result cell")
        let oneArtistRow = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            artistResults.outlineRows.count == 1
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [oneArtistRow], timeout: 20), .completed,
                       "Artists See All must contain only the fixture artist")
        XCTAssertEqual(artistResults.outlineRows.count, 1)
        print("MY LIBRARY SEARCH selected=Artists count=\(resultCount.value ?? "nil") rows=\(artistResults.outlineRows.count) role=outline")
#else
        XCTAssertEqual(resultCount.label, "1 result")
#endif
        try capture("Library-Depth-Search-Groups")
        let artistPage = app.descendants(matching: .any)["dulcet.artist.title"].firstMatch
        activate(app.buttons["dulcet.search.result.0"].firstMatch)
        XCTAssertTrue(artistPage.waitForExistence(timeout: 20))
        app.terminate()
        try launch(connect: false)
        try select("search")
#if os(iOS)
        // Before anything is typed a phone shows the genres; what was opened comes with the keyboard.
        let empty = dulcetSearchField(in: app)
        XCTAssertTrue(empty.waitForExistence(timeout: 20)); activate(empty)
#endif
        let searched = app.buttons["dulcet.search.searched.0"].firstMatch
        XCTAssertTrue(searched.waitForExistence(timeout: 20), "What was opened from Search survives relaunch for this account")
        activate(searched)
        XCTAssertTrue(artistPage.waitForExistence(timeout: 20), "A tap opens it again")
    }
#endif

    @MainActor
    func testNonDulcetServerKeepsTheOriginalLibraryNavigation() throws {
        continueAfterFailure = false
        try launch(server: navidrome, username: "dulcet-admin", password: "dulcet-ci-canary-password")
        try select("library")
        XCTAssertTrue(app.buttons["dulcet.reader.section.favourites"].waitForExistence(timeout: 30))
        for section in ["artists", "albums", "songs"] {
            XCTAssertTrue(app.buttons["dulcet.myLibrary.section.\(section)"].firstMatch.exists,
                          "Library lists the server's \(section) where the server keeps no personal Library")
        }
        activate(app.buttons["dulcet.myLibrary.section.albums"].firstMatch)
        XCTAssertTrue(app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30), "Albums in Library shows the server's albums")
        XCTAssertTrue(destination("browse").exists, "Browse is stable on every server")
        try select("browse")
        try openAlbumList()
        let catalog = app.buttons["dulcet.library.album"].firstMatch
        XCTAssertTrue(catalog.waitForExistence(timeout: 30), "The server catalog must load before asserting membership controls are absent")
        XCTAssertFalse(app.descendants(matching: .any)["dulcet.myLibrary"].exists)
        XCTAssertFalse(app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'dulcet.membership.'")).firstMatch.exists)
    }

    @MainActor
    func testLibraryBrowseAndAlbumInLightDarkAndLargestText() throws {
        continueAfterFailure = false
        try setOffline(false)
        let album = try fixtureAlbum()
        for variant in ["light", "dark", "largest-text"] {
            app.terminate()
            try removeAlbum(album.id)
            try launch(variant: variant)
            try select("library")
            XCTAssertTrue(app.buttons["dulcet.myLibrary.section.albums"].waitForExistence(timeout: 30))
            try capture("Library-\(variant)")
            try select("browse")
            let catalog = app.buttons["dulcet.reader.section.albums"].firstMatch
#if os(tvOS)
            XCTAssertTrue(catalog.waitForExistence(timeout: 30))
#else
            revealInNew(catalog)
#endif
            XCTAssertTrue(catalog.isHittable, "Browse must expose its Albums destination")
            try capture("Browse-\(variant)")
            try openAlbum(album.title)
            revealAlbumActions()
            let add = albumMembershipAction(album.id)
            XCTAssertTrue(add.waitForExistence(timeout: 30))
            XCTAssertEqual(actionText(add), "Add to My Library")
            try captureAlbumAdd("Album-Add-\(variant)", button: add)
        }
    }

    @MainActor
    func testAlbumAddRemainsVisibleAtLargestTextOnIPhone() throws {
#if os(iOS)
        guard UIDevice.current.userInterfaceIdiom == .phone else { throw XCTSkip("Compact iPhone capture correction") }
        continueAfterFailure = false
        try setOffline(false)
        let album = try fixtureAlbum()
        try removeAlbum(album.id)
        try launch(variant: "system-largest-text")
        try select("browse")
        let albums = app.buttons["dulcet.reader.section.albums"].firstMatch
        try reveal(albums)
        try openAlbumList()
        let catalogAlbum = albumTile(album.title)
        let catalogScrolls = revealPhoneAlbumTile(catalogAlbum)
        XCTAssertTrue(catalogAlbum.exists && catalogAlbum.isHittable,
            "The catalog must be visible before searching its albums: " + app.debugDescription)
        print("MY LIBRARY LARGEST TEXT catalog-scrolls=\(catalogScrolls) catalog-visible=true")
        try openAlbum(album.title)
        revealAlbumActions()
        let add = albumMembershipAction(album.id)
        XCTAssertTrue(add.waitForExistence(timeout: 30))
        XCTAssertEqual(actionText(add), "Add to My Library")
        try captureAlbumAdd("Album-Add-largest-text", button: add)
#else
        throw XCTSkip("Compact iPhone capture correction")
#endif
    }

    @MainActor private func captureAlbumAdd(_ name: String, button: XCUIElement) throws {
#if os(iOS)
        // More is a native overlay, so its actions can overlap navigation chrome.
        // Require the complete action to be visible and tappable in the real window.
        let frame = button.frame
        XCTAssertTrue(button.isHittable, "The native Add action must be tappable at this text size")
        XCTAssertFalse(frame.isEmpty)
        XCTAssertTrue(app.windows.firstMatch.frame.contains(frame),
                      "The complete native Add action must remain inside the window: \(frame)")
        print("MY LIBRARY CAPTURE \(name) native-add=\(frame) fully-visible=true")
#endif
        try capture(name)
    }

    @MainActor
    private func launch(connect: Bool = true, server: String? = nil, username: String? = nil, password: String? = nil, variant: String = "light") throws {
        var launchArguments = ["-dulcet-debug-ui-markers", "-dulcet-debug-navigation-receipts", variant == "dark" ? "-dulcet-debug-dark-mode" : "-dulcet-debug-light-mode"]
        if variant == "largest-text" { launchArguments += ["-dulcet-debug-largest-text"] }
        // The debug flag sizes SwiftUI's hierarchy but not a toolbar menu's content, which reads
        // the system's size. This variant sets the size a person sets in Settings.
        if variant == "system-largest-text" { launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"] }
        if connect {
            launchArguments += ["-dulcet-debug-connect-account", "-dulcet-debug-account-server-url", server ?? base,
                "-dulcet-debug-account-username", username ?? user, "-dulcet-debug-account-password", password ?? self.password]
        }
        launchArguments += ["-dulcet-debug-account-fixture", accountFixtureNamespace, "-dulcet-debug-capture-hide-diagnostics"]
        app.launchArguments = launchArguments
#if os(macOS)
        if !installedFixtureNetworkMonitor {
            installedFixtureNetworkMonitor = true
            _ = addUIInterruptionMonitor(withDescription: "Allow the disposable Python fixture's local network") { dialog in
                self.allowFixtureLocalNetwork(dialog)
            }
        }
#endif
        app.launch()
#if os(macOS)
        // The fixture's Python process can trigger macOS's local-network permission dialog.
        // Handle only that named fixture prompt, including when it predates this app's launch.
        let notifications = XCUIApplication(bundleIdentifier: "com.apple.UserNotificationCenter")
        if notifications.state != .notRunning {
            for dialog in notifications.dialogs.allElementsBoundByIndex {
                _ = allowFixtureLocalNetwork(dialog)
            }
        }
        app.activate()
        let window = app.windows.firstMatch
        if !window.waitForExistence(timeout: 10) {
            // The hosted app can expose its menu bar without a window. Start this proof
            // through the same File > New Window action available to a person.
            app.menuBars.menuBarItems["File"].click()
            let newWindow = app.menuItems["New Window"].firstMatch
            XCTAssertTrue(newWindow.waitForExistence(timeout: 5), app.debugDescription)
            XCTAssertTrue(newWindow.isEnabled, "File > New Window must be available")
            newWindow.click()
        }
        XCTAssertTrue(window.waitForExistence(timeout: 10), app.debugDescription)
        let screenWidth = try XCTUnwrap(NSScreen.main?.frame.width)
        let visible = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            window.frame.minX >= 0 && window.frame.maxX <= screenWidth
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [visible], timeout: 10), .completed,
                       "The Mac window must remain on screen after every launch: \(window.frame)")
#elseif os(tvOS)
        if connect {
            // The section bar exists while signed out. Require actual reader content
            // before a Connections control can be evidence of the fixture account.
            let connected = app.buttons["dulcet.library.album"].firstMatch
            let ready = connected.waitForExistence(timeout: 30)
            if !ready {
                let attachment = XCTAttachment(string: String(app.debugDescription.prefix(24_000)))
                attachment.name = "MP09-tv-fixture-connect-bounded-accessibility"
                attachment.lifetime = .keepAlways
                add(attachment)
            }
            XCTAssertTrue(ready, "Disposable TV fixture account must connect before navigating to Connections")
            guard ready else { throw URLError(.cannotConnectToHost) }
        }
#elseif os(iOS)
        if connect {
            // Browse is inserted as soon as capability discovery publishes. On a cold
            // connection its tab can precede the Home landing and catalog publication;
            // tapping during that handoff can leave Home selected. Wait for actual reader
            // content, as the ordinary-server path does, before choosing another destination.
            // A measured cold negotiation remained Connecting beyond 30 seconds under CI
            // host contention, then published its content; allow that cold path.
            // Home draws only what the listener has played: a fresh account's content is the
            // Find Music page, shown only once every shelf has answered.
            let connected = app.buttons.matching(NSPredicate(
                format: "identifier IN %@", ["dulcet.library.album", "dulcet.listenNow.findMusic"])).firstMatch
            if !connected.waitForExistence(timeout: 90) {
                let welcome = app.buttons["Connect a Server"]
                if welcome.exists { welcome.tap() }
                let copy = app.staticTexts.allElementsBoundByIndex.map(\.label).joined(separator: " | ")
                XCTFail("Disposable account fixture failed to connect: \(copy)")
            }
        }
#endif
    }
#if os(macOS)
    @MainActor private func allowFixtureLocalNetwork(_ dialog: XCUIElement) -> Bool {
        let title = dialog.staticTexts.matching(NSPredicate(
            format: "label CONTAINS %@ AND label CONTAINS %@", "Python", "local networks"
        )).firstMatch
        guard title.exists else { return false }
        // An index-bound dialog resolves again after Allow. A pre-existing system crash
        // report can then occupy index zero, so track this permission prompt by its title.
        let permissionDialog = XCUIApplication(bundleIdentifier: "com.apple.UserNotificationCenter")
            .dialogs.containing(.staticText, identifier: title.label).firstMatch
        let allow = permissionDialog.buttons["Allow"].firstMatch
        guard allow.exists else { return false }
        allow.click()
        let dismissed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: permissionDialog)
        XCTAssertEqual(XCTWaiter.wait(for: [dismissed], timeout: 5), .completed)
        print("MY LIBRARY MAC fixture-local-network-prompt handled=Allow")
        return true
    }
#endif
    @MainActor private func destination(_ section: String) -> XCUIElement {
#if os(macOS)
        // Labels also match section headings and toolbar titles. The actual navigation row
        // carries this identifier on its text in the macOS outline's accessibility tree.
        return app.descendants(matching: .any)["dulcet.sidebar.\(section)"].firstMatch
#elseif os(tvOS)
        return app.buttons["dulcet.tab.\(section)"].firstMatch
#else
        let nativeTab = app.tabBars.buttons[section == "library" ? "Library" : section == "browse" ? "New" : "Search"].firstMatch
        if nativeTab.exists { return nativeTab }
        if UIDevice.current.userInterfaceIdiom == .pad {
            // Adaptable TabView exposes its native sidebar destination as a Cell.
            let nativeSidebar = app.descendants(matching: .any)["dulcet.tab.\(section)"].firstMatch
            if nativeSidebar.exists { return nativeSidebar }
            return app.descendants(matching: .any)["dulcet.sidebar.\(section)"].firstMatch
        }
        let title = section == "library" ? "Library" : section == "browse" ? "New" : section == "settings" ? "Connection" : "Search"
        return app.tabBars.buttons[title].firstMatch
#endif
    }
    @MainActor private func select(_ section: String) throws {
#if os(iOS)
        // Scope native input to this launch's process, as the design tour does.
        // Destination readiness and selected-state checks remain explicit.
        withoutIdleWaits { [self] in selectDestination(section) }
#else
        selectDestination(section)
#endif
    }
    @MainActor private func selectDestination(_ section: String) {
#if os(macOS)
        if section == "settings" {
            // The Mac keeps Account, with its Connections inline, in Dulcet > Settings…, not
            // in the sidebar; the menu's own shortcut opens it, or brings it forward.
            let field = app.descendants(matching: .any)["dulcet.connections.https-address"].firstMatch
            app.typeKey(",", modifierFlags: .command)
            XCTAssertTrue(field.waitForExistence(timeout: 30), "Dulcet > Settings… must open Account with its Connections")
            return
        }
#endif
#if os(iOS)
        if section != "search" {
            let field = app.searchFields.firstMatch
            let closeSearch = app.buttons["Close"].firstMatch
            if field.exists, closeSearch.exists, closeSearch.isHittable,
               abs(closeSearch.frame.midY - field.frame.midY) < field.frame.height {
                closeSearch.tap()
                XCTAssertTrue(field.waitForNonExistence(timeout: 10), "Close native Search before changing destination")
                guard !field.exists else { return }
            } else if UIDevice.current.userInterfaceIdiom == .pad, field.exists, field.isHittable {
                field.tap()
                field.typeText("\n")
            }
        }
        // A saved/debug connection can leave Account presented above the landing page.
        // Its underlying tab frames remain queryable but cannot receive the tap.
        let accountClose = app.buttons["dulcet.account.close"].firstMatch
        if section == "settings" {
            // Account, which holds Connections, is a root toolbar sheet on iPhone and iPad.
            if accountClose.exists { return }
            let account = app.buttons["dulcet.account.open"].firstMatch
            if !account.exists { selectDestination("library") }
            XCTAssertTrue(account.waitForExistence(timeout: 30), "Missing Account toolbar action")
            activate(account)
            XCTAssertTrue(accountClose.waitForExistence(timeout: 10), "Account must present its sheet with Close")
            return
        }
        if accountClose.exists {
            activate(accountClose)
            let dismissed = accountClose.waitForNonExistence(timeout: 10)
            XCTAssertTrue(dismissed, "Dismiss Account before selecting a native destination")
            print("MY LIBRARY IOS account-dismissed=\(dismissed) target=\(section)")
            guard dismissed else { return }
        }
#endif
        let membership = albumMembershipAction()
        if membership.exists {
#if os(macOS)
            app.typeKey(.escape, modifierFlags: [])
#elseif os(tvOS)
            XCUIRemote.shared.press(.menu)
#else
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.05, dy: 0.5)).tap()
#endif
        }
#if os(iOS)
        if section == "search", app.searchFields.firstMatch.exists { return }
#endif
        let control = destination(section)
        XCTAssertTrue(control.waitForExistence(timeout: 30), "Missing destination \(section)")
#if os(tvOS)
        // Menu pops a pushed page, then returns focus to the section bar. That focus
        // transition is asynchronous: the retained Songs -> Browse failure sent another
        // Menu before observing it and eventually left the app for the TV Home screen.
        let remote = XCUIRemote.shared
        let focusedTab = app.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH 'dulcet.tab.' AND hasFocus == true"
        )).firstMatch
        // The bar can hold focus for a moment at launch, before arrival gives it to the first shelf
        // (OBSERVED in run 42245919600), so focus counts only once it stays there.
        func barKeepsFocus() -> Bool {
            guard focusedTab.exists else { return false }
            Thread.sleep(forTimeInterval: 2)
            return focusedTab.exists
        }
        var menuPresses = 0
        while !barKeepsFocus() && menuPresses < 6 {
            guard app.state == .runningForeground else {
                XCTFail("Menu navigation left the app before reaching the section bar")
                return
            }
            remote.press(.menu)
            menuPresses += 1
            // Observe the result of this press before deciding whether a page still needs
            // popping. A successful return must prove actual bar focus, not exhaust retries.
            _ = focusedTab.waitForExistence(timeout: 3)
        }
        guard focusedTab.exists else {
            XCTFail("Menu did not return focus to the section bar for \(section): \(app.debugDescription)")
            return
        }
        print("MY LIBRARY TV section-bar-focused target=\(section) menu-presses=\(menuPresses)")
        let order = ["listenNow", "library", "browse", "search", "nowPlaying", "settings"]
        for _ in 0..<order.count {
            if control.hasFocus {
                XCTAssertTrue(control.hasFocus, "The requested section must actually have remote focus")
                remote.press(.select)
                return
            }
            guard let current = order.firstIndex(where: { app.buttons["dulcet.tab.\($0)"].firstMatch.hasFocus }),
                  let target = order.firstIndex(of: section) else {
                XCTFail("Section-bar focus disappeared while reaching \(section)")
                return
            }
            remote.press(target > current ? .right : .left)
        }
        XCTFail("Remote could not reach \(section): \(app.debugDescription)")
#else
#if os(iOS)
        _ = activateDestination(control)
        // Adaptable tabs can be top-bar Buttons or sidebar Cells on iPad. Observe
        // the destination returned by the native query instead of assuming the legacy
        // sidebar identifier exists. Immediate Search replaces its tab button with a field.
        // Other destinations still require the selected state of their existing control.
        func destinationReached() -> Bool {
            if section == "search", app.searchFields.firstMatch.exists { return true }
            return (try? control.snapshot())?.isSelected == true
        }
        let deadline = Date().addingTimeInterval(10)
        var retries = 0
        repeat {
            let remaining = max(0, deadline.timeIntervalSince(Date()))
            let selected = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in destinationReached() }, object: nil)
            if XCTWaiter.wait(for: [selected], timeout: min(3, remaining)) == .completed { return }
            guard Date() < deadline else { break }
            if retries < 2, Date() < deadline, !destinationReached() {
                let current = destination(section)
                if activateDestination(current) {
                    retries += 1
                    print("MY LIBRARY IOS unacknowledged-destination-tap target=\(section) retry=\(retries)")
                }
                if destinationReached() { return }
            }
        } while Date() < deadline
        XCTAssertTrue(destinationReached(), "The native destination tap must select \(section): \(app.debugDescription)")
#else
        activate(control)
#endif
#if os(macOS)
        // A macOS List does not write its selection binding when its selected row is clicked
        // again. Return through the visible navigation controls, just as Menu pops on tvOS,
        // so a retained album detail cannot hide the Library root's membership/empty state.
        if section == "library" || section == "browse" {
            let back = app.toolbars.buttons["chevron.backward"].firstMatch
            for _ in 0..<6 {
                if !back.exists { break }
                activate(back)
            }
            XCTAssertFalse(back.exists, "The selected destination must reach its root")
        }
#endif
#endif
    }
#if os(iOS)
    /// The same guarded interaction scope used by the account and player UI proofs.
    /// It applies to the current application process and retains ordinary native input.
    @MainActor private func withoutIdleWaits(_ body: @escaping () -> Void) {
        let selector = NSSelectorFromString("_performWithInteractionOptions:block:")
        guard let method = class_getInstanceMethod(type(of: app), selector),
              let encoding = method_getTypeEncoding(method).map({ String(cString: $0) }),
              encoding.filter({ !$0.isNumber }) == "v@:I@?" else {
            print("MY LIBRARY IOS destination interaction options unavailable; using ordinary waits")
            body()
            return
        }
        typealias Perform = @convention(c) (AnyObject, Selector, UInt32, @convention(block) () -> Void) -> Void
        let perform = unsafeBitCast(method_getImplementation(method), to: Perform.self)
        perform(app, selector, 3, body)
    }
#endif
    @MainActor private func albumTile(_ title: String) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "identifier == 'dulcet.library.album' AND label BEGINSWITH %@", title)).firstMatch
    }
    @discardableResult
    @MainActor private func revealPhoneAlbumTile(_ tile: XCUIElement) -> Int {
#if os(iOS)
        guard UIDevice.current.userInterfaceIdiom == .phone else { return 0 }
        // Swipe the screen before asserting a lazy tile's publication. Native List exposes a
        // CollectionView and artwork pages a ScrollView, and a push can remove the one just found
        // (run 42166026404: the outgoing list existed, then "No matches" for its swipe).
        for scrolls in 0..<8 {
            if tile.exists && tile.isHittable { return scrolls }
            app.swipeUp()
        }
        return 8
#else
        return 0
#endif
    }
#if !os(tvOS)
    /// New's category rows close a page of shelves. Scrolls that page until the row is on screen,
    /// then waits for it to hold still: shelves and status messages above it arrive late and move
    /// it, and a click aimed at Songs has opened Albums, the row above (run 50979159186).
    @MainActor private func revealInNew(_ element: XCUIElement) {
        XCTAssertTrue(element.waitForExistence(timeout: 30), "New must offer its category rows")
        let page = app.scrollViews.containing(.button, identifier: element.identifier).firstMatch
        let deadline = Date().addingTimeInterval(60)
        var last = CGRect.null
        repeat {
            // An iPhone or iPad draws bars at both ends; a Mac window only its toolbar.
            let window = app.windows.firstMatch.frame
#if os(macOS)
            let viewport = CGRect(x: window.minX, y: window.minY + 60, width: window.width, height: window.height - 80)
#else
            let viewport = window.insetBy(dx: 0, dy: 100)
#endif
            let frame = element.frame
            let onScreen = !frame.isEmpty && viewport.contains(CGPoint(x: frame.midX, y: frame.midY))
            let still = frame == last
            if onScreen && still && element.isHittable { return }
            // On screen, still and not hittable: the bars or the mini player cover it.
            if !onScreen || still {
                let below = frame.isEmpty || frame.midY > viewport.midY
#if os(macOS)
                page.scroll(byDeltaX: 0, deltaY: below ? -450 : 450)
#else
                if below { page.swipeUp() } else { page.swipeDown() }
#endif
            }
            last = frame
            Thread.sleep(forTimeInterval: 0.5)
        } while Date() < deadline
        XCTFail("New's row must come to rest on screen: \(element.frame)")
    }
#endif
    @MainActor private func openAlbumList(waitForReconnect: Bool = false) throws {
        let albumListLink = "dulcet.reader.section.albums"
        let all = app.buttons[albumListLink].firstMatch
        // Wait for the appropriate catalog link to publish before leaving Browse.
        XCTAssertTrue(waitForAlbumListLink(all, waitForReconnect: waitForReconnect),
                      "Browse must publish a ready album-list link: \(albumListLink). \(app.debugDescription)")
#if !os(tvOS)
        revealInNew(all)
#endif
        activate(all)
    }
    @MainActor private func waitForAlbumListLink(_ all: XCUIElement, waitForReconnect: Bool) -> Bool {
#if os(iOS)
        if waitForReconnect && UIDevice.current.userInterfaceIdiom == .pad {
            // Restoring the disposable route does not synchronously reconnect the reader.
            // Its cached page already has the album link, but removing the device-only banner
            // moves that target before native input. Native iPad tabs have no sidebar Online
            // footer; the reader states device-only mode with its own banner. Observe that
            // banner and Reconnect gone, with the link present, within the link's original
            // readiness budget.
            let deviceOnly = app.descendants(matching: .any)["dulcet.reader.deviceOnly"].firstMatch
            let reconnect = app.buttons["dulcet.reader.reconnect"].firstMatch
            let ready = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
                !deviceOnly.exists && !reconnect.exists && all.exists
            }, object: nil)
            let completed = XCTWaiter.wait(for: [ready], timeout: 30) == .completed
            if completed { print("MY LIBRARY IPAD reconnect-ready device-only=false reconnect=false album-link=true") }
            return completed
        }
#endif
        return all.waitForExistence(timeout: 30)
    }
    @MainActor private func openAlbum(_ title: String, waitForReconnect: Bool = false) throws {
        // Horizontal Browse shelves instantiate only visible cards. Enter the full list on
        // TV as well, so waiting for a named album does not depend on its shelf position.
        // A retained Browse stack can already show the list. A reconnecting proof always
        // requires the list link's own readiness, so its absence is a failure there.
        if waitForReconnect || app.buttons["dulcet.reader.section.albums"].firstMatch.exists {
            try openAlbumList(waitForReconnect: waitForReconnect)
        }
        let tile = albumTile(title)
#if !os(tvOS)
        // The sidebar is also a scroll view. Wait for catalog publication and scroll only the
        // album page; scrolling firstMatch can hide Library before the catalog finishes loading.
        let albumPage = app.scrollViews.containing(.button, identifier: "dulcet.library.album").firstMatch
        XCTAssertTrue(albumPage.waitForExistence(timeout: 30), "The album page must load before scrolling")
#elseif os(iOS)
        let albumPage = app.scrollViews.containing(.button, identifier: "dulcet.library.album").firstMatch
        XCTAssertTrue(albumPage.waitForExistence(timeout: 30), "The catalog must load before scrolling its tiles")
#endif
#if !os(tvOS)
        let viewport = app.windows.firstMatch.frame.insetBy(dx: 0, dy: 100)
        var swipes = 0
        for _ in 0..<6 {
            if tile.exists && tile.isHittable {
                let frame = tile.frame
                if !frame.isEmpty && viewport.contains(CGPoint(x: frame.midX, y: frame.midY)) { break }
            }
#if os(macOS)
            albumPage.scroll(byDeltaX: 0, deltaY: -450)
#else
            // On iPad the first scroll view may be the sidebar. Scroll the actual catalog,
            // and require the tile's center, not a sliver at the bottom, to enter the window.
            albumPage.swipeUp()
#endif
            swipes += 1
        }
        XCTAssertTrue(tile.waitForExistence(timeout: 30))
        XCTAssertTrue(tile.isHittable, "The album must be visible before activation")
        let tileFrame = tile.frame
        XCTAssertTrue(viewport.contains(CGPoint(x: tileFrame.midX, y: tileFrame.midY)),
                      "The album's center must be inside the visible catalog before activation: \(tileFrame)")
        print("MY LIBRARY ALBUM target=\(title) center-in-viewport=true swipes=\(swipes) frame=\(tileFrame)")
#else
        // At the largest text size the first native grid row fills the viewport. Its lazy
        // second row is absent from AX until remote navigation scrolls it into view (run
        // 40547199270). Reach it with the remote before resolving the named tile.
        if !tile.exists {
            let firstTile = app.buttons["dulcet.library.album"].firstMatch
            XCTAssertTrue(firstTile.waitForExistence(timeout: 30), "The album grid must publish before remote navigation")
            focus(firstTile)
            var presses = 0
            for _ in 0..<12 {
                if tile.exists { break }
                XCUIRemote.shared.press(.down)
                presses += 1
            }
            print("MY LIBRARY TV ALBUM target=\(title) reveal-down-presses=\(presses) published=\(tile.exists)")
        }
        XCTAssertTrue(tile.waitForExistence(timeout: 30))
#endif
        activate(tile)
        // Resolve the indexed result, as for the iPad sidebar. On the Mac the firstMatch wait
        // reported absent for 15 s while the failure hierarchy held this exact titled StaticText.
        let header = app.staticTexts.matching(identifier: "dulcet.album.title").element(boundBy: 0)
        let opened = header.waitForExistence(timeout: 15)
        if !opened {
            // Apple TV publishes no debug markers. Reading a missing element's label fails the test
            // before the hierarchy below is printed, which hid the cause of a failed open.
            let markers = app.staticTexts["dulcet.debug.ui-markers"].firstMatch
            print("MY LIBRARY NAVIGATION " + (markers.exists ? markers.label : "markers absent"))
            print("MY LIBRARY FAILED ALBUM HIERARCHY " + app.debugDescription)
        }
        XCTAssertTrue(opened, "The activated tile must open its album page")
        XCTAssertEqual(header.label, title, "The album page must name the activated tile")
    }
#if os(iOS)
    @MainActor private func activateDestination(_ element: XCUIElement) -> Bool {
        // Search can replace its native tab with a field during activation. If the
        // snapshot disappears, let the caller observe arrival or resolve the control again.
        guard let snapshot = try? element.snapshot(), snapshot.isEnabled else { return false }
        let frame = snapshot.frame
        let window = app.frame
        guard !frame.isEmpty, window.contains(frame) else { return false }
        // Adaptable tabs can report invalid synthesized hit points despite valid frames.
        let origin = app.coordinate(withNormalizedOffset: .zero)
        origin.withOffset(CGVector(dx: frame.midX - window.minX,
                                   dy: frame.midY - window.minY)).tap()
        return true
    }
#endif
    @MainActor private func activate(_ element: XCUIElement) {
#if os(tvOS)
        focus(element)
        // Focus can still be settling once the walk ends; a press must not be skipped silently.
        let focusDeadline = Date().addingTimeInterval(3)
        while !isFocused(element), Date() < focusDeadline { Thread.sleep(forTimeInterval: 0.25) }
        guard isFocused(element) else {
            XCTFail("The control to activate must hold remote focus: " + app.debugDescription)
            return
        }
        XCUIRemote.shared.press(.select)
#elseif os(macOS)
        element.click()
#else
        element.tap()
#endif
    }
#if os(tvOS)
    @MainActor private func focusBrowseShelfAlbum(_ title: String) throws -> XCUIElement {
        // The membership context-menu proof uses Browse's horizontal shelf, its original
        // production path. Real RIGHT movement composes lazy tiles outside the viewport.
        let shelf = app.otherElements["dulcet.reader.home.recentlyAdded"].firstMatch
        let tiles = shelf.buttons.matching(identifier: "dulcet.library.album")
        XCTAssertTrue(tiles.firstMatch.waitForExistence(timeout: 30), "Browse must publish its album shelf")
        focus(tiles.firstMatch)
        let tile = tiles.matching(NSPredicate(format: "label BEGINSWITH %@", title)).firstMatch
        for _ in 0..<20 {
            if tile.exists {
                focus(tile)
                XCTAssertTrue(tile.hasFocus, "The named shelf album must hold focus before its menu")
                return tile
            }
            XCUIRemote.shared.press(.right)
        }
        XCTFail("The remote did not reveal shelf album \(title): \(app.debugDescription)")
        return tile
    }
    private func snapshotIfPresent(_ element: XCUIElement) -> XCUIElementSnapshot? {
        guard element.exists else { return nil }
        return try? element.snapshot()
    }
    private func focusedSnapshots() -> (button: XCUIElementSnapshot?, cell: XCUIElementSnapshot?) {
        let button = snapshotIfPresent(app.buttons.matching(NSPredicate(format: "hasFocus == true")).firstMatch)
        let cell = snapshotIfPresent(app.cells.matching(NSPredicate(format: "hasFocus == true")).firstMatch)
        return (button, cell)
    }
    private func isFocused(
        _ target: XCUIElementSnapshot,
        among focused: (button: XCUIElementSnapshot?, cell: XCUIElementSnapshot?)
    ) -> Bool {
        // tvOS 27 focuses an anonymous child of a native menu button (run 42153962844: More's
        // Other child is the Focused node). Only that control's own subtree counts.
        func containsFocus(_ node: XCUIElementSnapshot) -> Bool {
            node.hasFocus || node.children.contains(where: containsFocus)
        }
        if containsFocus(target) { return true }
        // Native confirmation dialogs expose an identified action and a focused UIKit
        // alias at the same label/frame. The alias carries focus, the identified one does not.
        if let button = focused.button, button.label == target.label, button.frame == target.frame { return true }
        // tvOS context-menu actions sit inside a focused cell rather than holding focus themselves.
        return focused.cell?.frame.contains(CGPoint(x: target.frame.midX, y: target.frame.midY)) == true
    }
    private func isFocused(_ target: XCUIElement) -> Bool {
        guard let target = snapshotIfPresent(target) else { return false }
        return isFocused(target, among: focusedSnapshots())
    }
    /// The Connections page is one column: the routes, then the add group. Its rows publish
    /// frames the remote cannot steer by (zero for a row not yet laid out, a header position for
    /// the field), and a press up past the first row lands in the tab bar, where left and right
    /// switch tabs. Sweep the column instead: down to its end, then up to its top, so one pass
    /// visits every row. Leaving the page for the tab bar only turns the sweep back down.
    private func connectionsFocusSweep(_ target: XCUIElement) {
        // The inline (not connected) form's server, username and password fields hold focus
        // themselves; without them every field reads as "none" and the sweep turns in place.
        func identity(_ focused: (button: XCUIElementSnapshot?, cell: XCUIElementSnapshot?)) -> String {
            let hasFocus = NSPredicate(format: "hasFocus == true")
            let element = focused.cell ?? focused.button
                ?? snapshotIfPresent(app.textFields.matching(hasFocus).firstMatch)
                ?? snapshotIfPresent(app.secureTextFields.matching(hasFocus).firstMatch)
            guard let element else { return "none" }
            return "\(element.identifier)|\(element.label)|\(element.frame)"
        }
        func inTabBar(_ focused: (button: XCUIElementSnapshot?, cell: XCUIElementSnapshot?)) -> Bool {
            (focused.cell ?? focused.button)?.identifier.hasPrefix("dulcet.tab.") == true
        }
        let targetIdentifier = target.identifier
        var direction: XCUIRemote.Button = .down
        var stalled = 0
        for move in 0..<48 {
            if isFocused(target) { return }
            let before = focusedSnapshots()
            if inTabBar(before) { direction = .down }
            XCUIRemote.shared.press(direction)
            let after = focusedSnapshots()
            if inTabBar(after) {
                direction = .down
                stalled = 0
            } else if identity(after) == identity(before) {
                // A text field can take a press to settle (its focus ring animates, the form
                // scrolls), so only a second press that moves nothing marks the column's end.
                stalled += 1
                if stalled >= 2 { direction = direction == .down ? .up : .down; stalled = 0 }
            } else {
                stalled = 0
            }
            print("CONNECTIONS FOCUS move=\(move) target=\(targetIdentifier) focus=\(identity(after)) next=\(direction)")
        }
        let hierarchy = XCTAttachment(string: app.debugDescription)
        hierarchy.name = "tv-focus-timeout-hierarchy"; hierarchy.lifetime = .keepAlways; add(hierarchy)
        let screen = XCTAttachment(screenshot: app.screenshot())
        screen.name = "tv-focus-timeout-screen"; screen.lifetime = .keepAlways; add(screen)
        XCTFail("Remote could not focus \(targetIdentifier) on the Connections page")
    }
    private func focus(_ target: XCUIElement) {
        if target.identifier.hasPrefix("dulcet.connections.") {
            connectionsFocusSweep(target)
            return
        }
        func identity(_ element: XCUIElementSnapshot) -> String {
            "\(element.elementType.rawValue)|\(element.identifier)|\(element.label)"
        }
        func opposite(_ direction: XCUIRemote.Button) -> XCUIRemote.Button {
            switch direction {
            case .up: .down
            case .down: .up
            case .left: .right
            default: .left
            }
        }
        let targetIdentifier = target.identifier, targetLabel = target.label
        var lastTargetFrame = target.frame
        var tried: [String: Set<UInt>] = [:]
        var arrival: [String: XCUIRemote.Button] = [:]
        for move in 0..<40 {
            let started = ProcessInfo.processInfo.systemUptime
            // Each live attribute read resolves a fresh accessibility query. Reuse one snapshot
            // per element per move, including diagnostics, instead of resolving every field again.
            let targetSnapshot = snapshotIfPresent(target)
            if targetSnapshot?.hasFocus == true { return }
            let focused = focusedSnapshots()
            if let targetSnapshot {
                if isFocused(targetSnapshot, among: focused) { return }
                lastTargetFrame = targetSnapshot.frame
            }
            let published = targetSnapshot != nil
            guard let current = focused.cell ?? focused.button else {
                XCUIRemote.shared.press(.down)
                continue
            }
            let key = identity(current), a = current.frame, b = lastTargetFrame
            let horizontal: XCUIRemote.Button = b.midX > a.midX ? .right : .left
            let vertical: XCUIRemote.Button = b.midY > a.midY ? .down : .up
            let overlaps = min(a.maxY, b.maxY) > max(a.minY, b.minY)
            let horizontalNeighbor = overlaps && (b.minX >= a.maxX || b.maxX <= a.minX)
            let verticalDistance = abs(a.midY - b.midY) > max(20, min(a.height, b.height) / 2)
            var directions: [XCUIRemote.Button] = horizontalNeighbor || !verticalDistance
                ? [horizontal, vertical, opposite(vertical), opposite(horizontal)]
                : [vertical, horizontal, opposite(vertical), opposite(horizontal)]
            // Focus geometry is a preference, not a route. A tall, staggered grid can
            // require moving back onto the card above a More control before moving left.
            // Remember tried directions by focus identity. A press that scrolls the same
            // focused element still makes progress and remains eligible below. The target
            // itself can leave the lazy snapshot while a route moves back through a card.
            if let entered = arrival[key] {
                let back = opposite(entered)
                directions.removeAll { $0 == back }; directions.append(back)
            }
            let direction = directions.first { !(tried[key] ?? []).contains($0.rawValue) }
                ?? arrival[key].map(opposite) ?? .up
            tried[key, default: []].insert(direction.rawValue)
            print("FOCUS MOVE \(move) direction=\(direction) tried=\(tried[key] ?? []) currentID=\(current.identifier) currentLabel=\(current.label) currentFrame=\(a) targetID=\(targetIdentifier) targetLabel=\(targetLabel) targetFrame=\(b) published=\(published)")
            let queried = ProcessInfo.processInfo.systemUptime
            XCUIRemote.shared.press(direction)
            let pressed = ProcessInfo.processInfo.systemUptime
            let afterFocus = focusedSnapshots()
            if let after = afterFocus.cell ?? afterFocus.button {
                let next = identity(after)
                let afterFrame = after.frame
                if next != key, arrival[next] == nil { arrival[next] = direction }
                if next == key, afterFrame != a { tried[key]?.remove(direction.rawValue) }
                print("FOCUS AFTER \(move) changed=\(next != key) id=\(after.identifier) label=\(after.label) frame=\(afterFrame)")
            } else { print("FOCUS AFTER \(move) none=true") }
            let finished = ProcessInfo.processInfo.systemUptime
            print("FOCUS TIMING \(move) before=\(queried - started) press=\(pressed - queried) after=\(finished - pressed) total=\(finished - started)")
        }
        let hierarchy = XCTAttachment(string: app.debugDescription)
        hierarchy.name = "tv-focus-timeout-hierarchy"; hierarchy.lifetime = .keepAlways; add(hierarchy)
        let screen = XCTAttachment(screenshot: app.screenshot())
        screen.name = "tv-focus-timeout-screen"; screen.lifetime = .keepAlways; add(screen)
        XCTFail("Remote could not focus \(targetIdentifier), \(targetLabel), last frame \(lastTargetFrame)")
    }
#endif
    /// An action inside the album page's open More menu. On iOS and macOS More is a toolbar Menu,
    /// and native items can preserve a SwiftUI accessibilityIdentifier. Resolve that identity or
    /// the visible title inside that menu: a UIKit menu cell (never a page control) or an
    /// AppKit item under More itself. tvOS 27 shows the same native title on an
    /// unidentified element inside a focusable cell (run 42153962844); an identifier still counts.
    @MainActor private func albumMenuAction(titles: [String], identifier: NSPredicate) -> XCUIElement {
#if os(tvOS)
        let titled = NSPredicate(format: "identifier == '' AND label IN %@", titles)
        return app.descendants(matching: .any)
            .matching(NSCompoundPredicate(orPredicateWithSubpredicates: [identifier, titled])).firstMatch
#elseif os(macOS)
        return app.menuButtons["dulcet.album.more"].menus.firstMatch.menuItems
            .matching(NSPredicate(format: "title IN %@", titles)).firstMatch
#else
        // Native menus can publish an action as a button, menu item or its label at AX
        // sizes. Its exact app identity or exact native title identifies the same action;
        // neither a UIKit cell ancestor nor an empty synthesized identifier is guaranteed.
        let titled = NSPredicate(format: "label IN %@", titles)
        return app.descendants(matching: .any)
            .matching(NSCompoundPredicate(orPredicateWithSubpredicates: [identifier, titled])).firstMatch
#endif
    }
    @MainActor private func albumMembershipAction(_ albumID: String? = nil) -> XCUIElement {
        albumMenuAction(titles: ["Add to My Library", "Remove from My Library"],
            identifier: albumID.map { NSPredicate(format: "identifier == %@", "dulcet.membership.album.\($0)") }
                ?? NSPredicate(format: "identifier BEGINSWITH %@", "dulcet.membership.album."))
    }
    @MainActor private func albumPinAction(_ albumID: String) -> XCUIElement {
        albumMenuAction(titles: ["Pin to Library", "Unpin from Library"],
            identifier: NSPredicate(format: "identifier == %@", "dulcet.pin.album.\(albumID)"))
    }
    @MainActor private func revealAlbumActions() {
        let action = albumMembershipAction()
#if os(macOS)
        // AppKit can retain a closed menu item's node. Existence alone is not visibility.
        if action.exists && action.isHittable { return }
#else
        if action.exists { return }
#endif
        let more = app.descendants(matching: .any)["dulcet.album.more"].firstMatch
        XCTAssertTrue(more.waitForExistence(timeout: 15), "The album must offer More")
#if os(iOS)
        // UIKit published the toolbar button but synthesized {-1,-1} for its tap
        // in the XXXL baseline. Use the visible native control's frame, just as
        // the destination helper does, and retain the menu's membership oracle.
        // Resolve bounds and the exact native button together. A separate isHittable
        // query can describe the old toolbar tree after navigation at AX sizes.
        guard let snapshot = try? app.snapshot() else { XCTFail("Album More needs a fresh application snapshot"); return }
        var pending = snapshot.children
        var frames: [CGRect] = []
        while let candidate = pending.popLast() {
            if candidate.elementType == .button && candidate.identifier == "dulcet.album.more" {
                frames.append(candidate.frame)
            }
            pending.append(contentsOf: candidate.children)
        }
        let visible = frames.filter { !$0.isEmpty && snapshot.frame.contains($0) }
        guard visible.count == 1, let frame = visible.first else {
            XCTFail("Album More must have one visible native button: frames=\(frames) window=\(snapshot.frame)\n" + app.debugDescription)
            return
        }
        app.coordinate(withNormalizedOffset: .zero)
            .withOffset(CGVector(dx: frame.midX - snapshot.frame.minX,
                                 dy: frame.midY - snapshot.frame.minY)).tap()
#else
        activate(more)
#endif
        let found = action.waitForExistence(timeout: 10)
        if found {
            print("MY LIBRARY MEMBERSHIP MENU type=\(action.elementType.rawValue) id=\(action.identifier) label=\(action.label) frame=\(action.frame)")
        } else {
            let hierarchy = XCTAttachment(string: app.debugDescription)
            hierarchy.name = "album-membership-menu-missing-hierarchy"
            hierarchy.lifetime = .keepAlways
            add(hierarchy)
        }
        XCTAssertTrue(found, "The native menu must offer the membership action")
    }

    @MainActor private func actionText(_ element: XCUIElement) -> String {
#if os(macOS)
        // Native AppKit menu items publish their visible text as title, with an empty label.
        return element.label.isEmpty ? element.title : element.label
#else
        return element.label
#endif
    }
    @MainActor private func awaitLabel(_ element: XCUIElement, _ label: String, albumMenu: Bool = false) {
        // Reopen before resolving a menu item's identifier: selecting an item closes its menu.
        // A native menu item shows the action's title, not the control's accessibility label.
        let menuTitle = label.hasPrefix("Unpin ") ? "Unpin from Library" : label.hasPrefix("Pin ") ? "Pin to Library" : label
#if os(macOS)
        let expected = NSPredicate(format: "label == %@ OR title == %@ OR title == %@", label, label, menuTitle)
#else
        let expected = NSPredicate(format: "label == %@ OR label == %@", label, menuTitle)
#endif
        // A native menu can show the state from when it opened: reopen it to read a change.
        if albumMenu {
            let reopenUntil = Date().addingTimeInterval(20)
            while Date() < reopenUntil {
                revealAlbumActions()
                if XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: expected, object: element)], timeout: 4) == .completed { return }
#if os(tvOS)
                // Menu on a closed action menu would pop the album page instead.
                if element.exists { XCUIRemote.shared.press(.menu) }
#else
                dismissAlbumActions(element)
#endif
            }
        }
        if albumMenu { revealAlbumActions() }
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: expected, object: element)], timeout: 20), .completed)
    }
#if !os(tvOS)
    @MainActor private func dismissAlbumActions(_ action: XCUIElement) {
        // Reading a changed menu action reopens More. Dismiss that transient surface
        // before a track tap, otherwise the first tap only dismisses the native menu.
        dismissToolbarMenu(app.buttons["dulcet.album.more"].firstMatch, action: action)
    }
    @MainActor private func dismissToolbarMenu(_ anchor: XCUIElement, action: XCUIElement) {
#if os(macOS)
        app.typeKey(.escape, modifierFlags: [])
#else
        // A native menu temporarily hides its toolbar anchor from accessibility. Dismiss
        // only while the action is visible; the outside tap is consumed by the menu.
        guard action.exists && action.isHittable else { return }
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.05, dy: 0.12)).tap()
#endif
        let closed = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            !action.exists || !action.isHittable
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [closed], timeout: 5), .completed,
                       "The native action menu must close before page interaction")
    }
#endif
    @MainActor private func waitForStablePage() throws {
        let deadline = Date().addingTimeInterval(15)
        var previous = ""
        var stable = 0
        repeat {
            // XCTest allocates fresh snapshot nodes; their addresses are not page changes.
            let tree = app.debugDescription.replacingOccurrences(of: "0x[0-9a-fA-F]+",
                with: "<node>", options: .regularExpression)
            stable = tree == previous ? stable + 1 : 0
            if stable >= 2 { return }
            previous = tree
            Thread.sleep(forTimeInterval: 0.5)
        } while Date() < deadline
        XCTFail("The page never settled before capture: " + app.debugDescription)
    }

    @MainActor private func capture(_ requestedName: String) throws {
        let variant = ProcessInfo.processInfo.environment["DULCET_NATIVE_BASELINE_VARIANT"]
        let name = variant == "iphone-light-accessibility-xxxl"
            ? requestedName.replacingOccurrences(of: "tvos-", with: "iphone-light-accessibility-xxxl-") : requestedName
#if os(macOS)
        let window = app.windows.firstMatch
        XCTAssertTrue(window.waitForExistence(timeout: 10))
        let image = window.screenshot().image
        let bitmap = try XCTUnwrap(image.tiffRepresentation.flatMap(NSBitmapImageRep.init(data:)))
        let data = try XCTUnwrap(bitmap.representation(using: .jpeg, properties: [.compressionFactor: 0.65]))
#else
        let data = try XCTUnwrap(app.screenshot().image.jpegData(compressionQuality: 0.65))
#endif
        let attachment = XCTAttachment(data: data, uniformTypeIdentifier: "public.jpeg")
        attachment.name = name; attachment.lifetime = .keepAlways; add(attachment)
        if let directory = ProcessInfo.processInfo.environment["DULCET_NATIVE_BASELINE_OUT"] {
            try data.write(to: URL(fileURLWithPath: directory).appendingPathComponent(name + ".jpg"))
        }
    }
    private func fixtureAlbum() throws -> (id: String, title: String) {
        let response = try rest("getAlbumList2", params: ["type": "newest", "size": "500"])
        let list = try XCTUnwrap(response["albumList2"] as? [String: Any])
        let albums = try XCTUnwrap(list["album"] as? [[String: Any]])
        let album = try XCTUnwrap(albums.first(where: { ($0["name"] as? String) == "Threshold Boundary" }))
        return (try XCTUnwrap(album["id"] as? String), try XCTUnwrap(album["name"] as? String))
    }
    private func removeAlbum(_ id: String) throws { _ = try rest("removeFromDulcetLibrary", params: ["albumId": id]) }
    private func serverContains(_ id: String) throws -> Bool {
        let response = try rest("getDulcetLibrary")
        let library = try XCTUnwrap(response["dulcetLibrary"] as? [String: Any])
        return (library["album"] as? [[String: Any]] ?? []).contains { ($0["id"] as? String) == id }
    }
    private func awaitServerMembership(_ id: String, added: Bool) throws {
        let deadline = Date().addingTimeInterval(30)
        repeat {
            if try serverContains(id) == added { return }
            let pulse = XCTestExpectation(description: "Membership poll interval")
            DispatchQueue.global().asyncAfter(deadline: .now() + 0.2) { pulse.fulfill() }
            _ = XCTWaiter.wait(for: [pulse], timeout: 1)
        } while Date() < deadline
        XCTFail("Server did not settle membership \(id) added=\(added)")
    }
    private func rest(_ method: String, params: [String: String] = [:]) throws -> [String: Any] {
        var url = URLComponents(string: "http://127.0.0.1:4783/rest/\(method).view")!
        let query = params.merging(["u": user, "p": password, "v": "1.16.1", "c": "dulcet-ui-proof", "f": "json"]) { _, b in b }
        url.queryItems = query.map { URLQueryItem(name: $0.key, value: $0.value) }
        let data = try fetch(url.url!)
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        let response = try XCTUnwrap(body["subsonic-response"] as? [String: Any])
        XCTAssertEqual(response["status"] as? String, "ok")
        return response
    }
    private func fetch(_ url: URL) throws -> Data {
        try fetch(URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15))
    }
    private func fetch(_ request: URLRequest) throws -> Data {
        let completed = XCTestExpectation(description: "Loopback fixture response")
        let result = DulcetFixtureHTTPResult()
        let task = URLSession.shared.dataTask(with: request) { data, response, error in
            if let error {
                result.store(.failure(error))
            } else if let data, (response as? HTTPURLResponse)?.statusCode == 200 {
                result.store(.success(data))
            } else {
                result.store(.failure(URLError(.badServerResponse)))
            }
            completed.fulfill()
        }
        task.resume()
        defer { task.cancel() }
        XCTAssertEqual(XCTWaiter.wait(for: [completed], timeout: 16), .completed)
        return try XCTUnwrap(result.load()).get()
    }
    private func setOffline(_ offline: Bool) throws {
        let response = try fetch(URL(string: base + "/fixture/network?offline=\(offline ? "1" : "0")")!)
        XCTAssertEqual(String(data: response, encoding: .utf8), offline ? "offline" : "online",
                       "The disposable route must acknowledge the requested network condition")
    }
}

/// URLSession replies off the test actor; the waiter pumps the test run loop.
private final class DulcetFixtureHTTPResult: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Result<Data, Error>?
    func store(_ result: Result<Data, Error>) {
        lock.lock(); defer { lock.unlock() }
        value = result
    }
    func load() -> Result<Data, Error>? {
        lock.lock(); defer { lock.unlock() }
        return value
    }
}
