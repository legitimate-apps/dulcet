import XCTest
import Foundation
import CryptoKit
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// Each concrete suite runs against a fresh disposable fixture and the production application.
/// Controls witness the fault/scan independently of the app. No fixture values are injected as UI.
@MainActor class DulcetDiscoverWishlistProof: XCTestCase {
    let app = XCUIApplication()
    var namespace = UUID().uuidString
    private var prepared = false
    var env: [String: String] { ProcessInfo.processInfo.environment }
    func required(_ name: String) throws -> String { try XCTUnwrap(env["DULCET_DISCOVER_" + name], "Missing fixture environment " + name) }
    func json(_ url: String, body: [String: Any]? = nil) throws -> [String: Any] {
        var request = URLRequest(url: try XCTUnwrap(URL(string: url)))
        if let body { request.httpMethod = "POST"; request.httpBody = try JSONSerialization.data(withJSONObject: body); request.setValue("application/json", forHTTPHeaderField: "Content-Type") }
        // URLSession's completion runs on its delegate queue, independent of this test's main actor.
        let box = ResponseBox()
        let done = DispatchSemaphore(value: 0)
        URLSession.shared.dataTask(with: request) { data, response, error in
            box.data = data; box.ok = error == nil && (response as? HTTPURLResponse)?.statusCode == 200; done.signal()
        }.resume()
        XCTAssertEqual(done.wait(timeout: .now() + 45), .success, "Fixture request deadline")
        XCTAssertTrue(box.ok, "Fixture request must succeed")
        return try XCTUnwrap(JSONSerialization.jsonObject(with: try XCTUnwrap(box.data)) as? [String: Any])
    }
    func control(_ path: String, _ body: [String: Any]? = nil) throws -> [String: Any] { try json(required("CONTROL_URL") + "/control/" + path, body: body) }
    @discardableResult func scenario(_ name: String) throws -> Int {
        let ack = try control("scenario", ["name": name])
        XCTAssertEqual(ack["armed"] as? Bool, true)
        return try XCTUnwrap(ack["revision"] as? Int)
    }
    func effect(_ name: String, revision: Int, flag: String? = nil, endpoint: String? = nil, timeout: TimeInterval = 15) throws {
        let deadline = Date().addingTimeInterval(timeout)
        var state: [String: Any] = [:]
        var witnessed = false
        repeat {
            state = try control("state")
            let effects = try XCTUnwrap(state["effects"] as? [[String: Any]])
            witnessed = effects.contains { $0["scenario"] as? String == name && $0["revision"] as? Int == revision && (flag == nil || $0[flag!] as? Bool == true)
                && (endpoint == nil || $0["endpoint"] as? String == endpoint) }
            if witnessed { break }
            Thread.sleep(forTimeInterval: 0.05)
        } while Date() < deadline
        XCTAssertTrue(witnessed, "Arming a fault alone is not evidence it ran")
        _ = try json(required("CAPTURE_UPLOAD_URL"), body: ["ack": state])
        print("DISCOVER_ACK scenario=\(name) revision=\(revision) flag=\(flag ?? "served")")
    }
    func launch(server: String? = nil, other: Bool = false, connect: Bool = true, variant: String = "light", navigationReceipts: Bool = true) throws {
        try prepareOnce()
        var args = ["-dulcet-debug-ui-markers", "-dulcet-debug-account-fixture", namespace, "-dulcet-debug-download-handoff", namespace, "-dulcet-debug-capture-hide-diagnostics", variant == "dark" ? "-dulcet-debug-dark-mode" : "-dulcet-debug-light-mode"]
        if navigationReceipts { args.append("-dulcet-debug-navigation-receipts") }
#if os(iOS)
        if UIDevice.current.userInterfaceIdiom == .pad { args.append("-dulcet-debug-input-receipts") }
#endif
        if variant == "largest" { args.append("-dulcet-debug-largest-text") }
        if other { args += ["-dulcet-debug-add-account"] }
        if connect { args += ["-dulcet-debug-connect-account", "-dulcet-debug-account-server-url", try server ?? required("SERVER_URL"), "-dulcet-debug-account-username", try required(other ? "OTHER_USERNAME" : "USERNAME"), "-dulcet-debug-account-password", try required(other ? "OTHER_PASSWORD" : "PASSWORD")] }
        app.launchArguments = args
#if os(macOS)
        _ = addUIInterruptionMonitor(withDescription: "Disposable Python fixture local network") { dialog in
            let text = dialog.staticTexts.allElementsBoundByIndex.map(\.label).joined(separator: " ")
            guard text.contains("Python"), text.contains("local networks"), dialog.buttons["Allow"].exists else { return false }
            dialog.buttons["Allow"].click(); return true
        }
#endif
        app.launch()
#if os(macOS)
        let notifications = XCUIApplication(bundleIdentifier: "com.apple.UserNotificationCenter")
        for dialog in notifications.dialogs.allElementsBoundByIndex {
            let text = dialog.staticTexts.allElementsBoundByIndex.map(\.label).joined(separator: " ")
            if text.contains("Python"), text.contains("local networks"), dialog.buttons["Allow"].exists { dialog.buttons["Allow"].click() }
        }
        app.activate()
#endif
        if connect {
            XCTAssertTrue(waitForCatalog(timeout: 90), "Positive app catalog control must expose an album tile")
        }
#if os(macOS)
        print("DISCOVER_PLATFORM macos productionHost=true")
#else
        let idiom = UIDevice.current.userInterfaceIdiom == .pad ? "pad" : "phone"
        XCTAssertEqual(idiom, try required("EXPECTED_IDIOM"))
        print("DISCOVER_PLATFORM \(idiom) productionHost=true")
#endif
    }
    private func waitForCatalog(timeout: TimeInterval) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            // Debug automatic connection still shows the real Account summary. Dismiss that
            // completed sheet before requiring the underlying catalog's positive control.
#if os(iOS)
            let close = app.buttons["dulcet.account.close"].firstMatch
            // Form may flatten its connected-summary container out of the AX tree.
            // Sign Out and Playback are concrete controls published only by the connected
            // summary. With two servers listed, Sign Out sits below the Form's lazy fold.
            let signOut = app.buttons["dulcet.account.signOut"].firstMatch
            let playback = app.descendants(matching: .any)["dulcet.account.playback"].firstMatch
            if close.exists && (signOut.exists || playback.exists) {
                close.tap()
                guard close.waitForNonExistence(timeout: 10) else { return false }
            }
#endif
            // During cold connection and initial Listen Now loading, a live descendant query
            // can fail its own snapshot request before the readiness deadline. A failed read
            // is not catalog evidence. Re-read one immutable tree within the same deadline.
            if let root = try? app.snapshot() {
                let buttons = descendants(root).filter { $0.elementType == .button }
                if buttons.contains(where: { $0.identifier == "dulcet.library.album" }) { return true }
                // Home draws only what the listener has played, so a fresh account answers with
                // Find Music. That proves a connection, not a catalog: New must show an album.
                if buttons.contains(where: { $0.identifier == "dulcet.listenNow.findMusic" }) {
                    return newShowsAnAlbum()
                }
            }
            Thread.sleep(forTimeInterval: 0.25)
        } while Date() < deadline
        return false
    }
    private func newShowsAnAlbum() -> Bool {
        activate(app.buttons["dulcet.listenNow.findMusic"].firstMatch)
        let album = app.buttons.matching(NSPredicate(
            format: "identifier IN %@", ["dulcet.new.card.0", "dulcet.library.album"])).firstMatch
        let shown = album.waitForExistence(timeout: 45)
        print("DISCOVER_CATALOG home=empty new-album=\(shown)")
        select("listenNow")
        return shown
    }
    /// Resets the fixture before the first launch. A scenario New must meet on connecting, where it
    /// reads Discover's shelves, is chosen between this and `launch`.
    func prepareOnce() throws {
        if !prepared { try prepare(); prepared = true }
    }
    private func prepare() throws {
        continueAfterFailure = false
        XCTAssertEqual(try required("DISPOSABLE"), "true")
        app.terminate()
        let reset = try control("reset", [:])
        XCTAssertEqual(reset["reset"] as? Bool, true)
    }
    override func tearDownWithError() throws { putWindowBack(); XCUIApplication().terminate() }
    /// Runs after every test, failed ones too, while the app is still open.
    func putWindowBack() {}
    func activate(_ element: XCUIElement) {
#if os(macOS)
        element.click()
#else
        element.tap()
#endif
    }
    @discardableResult func select(_ section: String) -> XCUIElement {
#if os(iOS)
        if section != "search" {
            let field = app.searchFields.firstMatch
            let closeSearch = app.buttons["Close"].firstMatch
            if field.exists, closeSearch.exists, closeSearch.isHittable,
               abs(closeSearch.frame.midY - field.frame.midY) < field.frame.height {
                activate(closeSearch)
                XCTAssertTrue(field.waitForNonExistence(timeout: 10), "Close native Search before changing destination")
            } else if UIDevice.current.userInterfaceIdiom == .pad, field.exists, field.isHittable {
                field.tap()
                field.typeText("\n")
            }
        }
        let close = app.buttons["dulcet.account.close"].firstMatch
        if section == "settings" {
            if close.exists { return close }
            let account = app.buttons["dulcet.account.open"].firstMatch
            if !account.exists { select("listenNow") }
            XCTAssertTrue(account.waitForExistence(timeout: 30) && account.isHittable)
            activate(account)
            XCTAssertTrue(close.waitForExistence(timeout: 10))
            return account
        }
        if close.exists { activate(close); XCTAssertTrue(close.waitForNonExistence(timeout: 10)) }
        if section == "search", app.searchFields.firstMatch.exists { return app.searchFields.firstMatch }
#endif
#if os(macOS)
        let row = app.descendants(matching: .any)["dulcet.sidebar.\(section)"].firstMatch
#else
        let titles = ["listenNow": "Home", "library": "Library", "browse": "New", "search": "Search", "settings": "Connection"]
        var tab = app.tabBars.buttons.matching(NSPredicate(format: "identifier == %@ AND label == %@", "dulcet.tab." + section, titles[section] ?? section)).firstMatch
        if !tab.waitForExistence(timeout: 2) {
            // On a cold offline launch UIKit retains the native tab labels but drops the
            // identifiers attached to SwiftUI's tabItem labels. Stay inside the real tab bar.
            tab = app.tabBars.buttons[titles[section] ?? section].firstMatch
        }
        let nativeSidebar = app.descendants(matching: .any)["dulcet.tab.\(section)"].firstMatch
        let legacySidebar = app.descendants(matching: .any)["dulcet.sidebar.\(section)"].firstMatch
        let row = tab.exists ? tab : nativeSidebar.exists ? nativeSidebar : legacySidebar
#endif
        XCTAssertTrue(row.waitForExistence(timeout: 30))
        let reachable = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hittable == true"), object: row)
        XCTAssertEqual(XCTWaiter.wait(for: [reachable], timeout: 30), .completed, "Destination must be reachable before activation")
        activate(row)
        return row
    }
    private func dismissConnectionIfNeeded() {
        let done = app.buttons["dulcet.connection.done"].firstMatch
        if done.exists {
            activate(done)
            let dismissed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: done)
            XCTAssertEqual(XCTWaiter.wait(for: [dismissed], timeout: 15), .completed, "Connection sheet must close before changing destinations")
        }
    }
    func selectSavedServer(_ button: XCUIElement) {
        XCTAssertTrue(button.waitForExistence(timeout: 30), "Saved account must appear before checking whether it is enabled: " + app.debugDescription)
        let enabled = XCTNSPredicateExpectation(predicate: NSPredicate(format: "enabled == true"), object: button)
        XCTAssertEqual(XCTWaiter.wait(for: [enabled], timeout: 30), .completed)
        let identifier = button.identifier
        print("DISCOVER_SAVED_ACCOUNT identifier=\(identifier) exists=true enabled=true")
        activate(button)
        let started = ProcessInfo.processInfo.systemUptime
        repeat {
            // One snapshot keeps the current-server label, enabled state and frame together.
            if let root = try? app.snapshot() {
                var pending: [XCUIElementSnapshot] = [root]
                var displayed = false
                while let node = pending.popLast() {
                    if node.elementType == .button && node.identifier == identifier {
                        let frame = node.frame
                        let usable = !frame.isEmpty && frame.origin.x.isFinite && frame.origin.y.isFinite
                            && frame.width.isFinite && frame.height.isFinite
                        displayed = displayed || usable
                        if usable && node.isEnabled && node.label.contains("Current server") { return }
                    }
                    pending.append(contentsOf: node.children)
                }
                // A retained Connection tab can keep an off-screen row in the accessibility tree.
                // Below an iPad half sheet's fold a row is not in the tree either, so scroll to it.
                if !displayed {
                    select("settings")
#if os(iOS)
                    let form = app.collectionViews["dulcet.account.settingsForm"].firstMatch
                    if form.exists { form.swipeUp() }
#endif
                }
            }
            Thread.sleep(forTimeInterval: 0.25)
        } while ProcessInfo.processInfo.systemUptime - started < 180
        XCTFail("Saved account must commit before navigating; elapsed=\(ProcessInfo.processInfo.systemUptime - started)s: " + app.debugDescription)
    }
    private var recoveredSubmitStall = false
    func search(_ query: String = "Fixture") throws {
        var destination = select("search")
        let everywhere = app.buttons["Everywhere"].firstMatch
#if os(iOS)
        // Immediate Search replaces its circle with a field; standard tabs retain selection.
        var selected = false
        for attempt in 0..<3 {
            if attempt > 0 { destination = select("search") }
            let selection = XCTNSPredicateExpectation(predicate: NSPredicate { [self] _, _ in
                app.searchFields.firstMatch.exists || (destination.exists && destination.isSelected)
            }, object: nil)
            if XCTWaiter.wait(for: [selection], timeout: 15) == .completed {
                selected = true
                break
            }
        }
        guard selected else {
            XCTFail("Search must become the selected destination before returning to its root: " + app.debugDescription)
            return
        }
        // Search retains its metadata stack when Open in Library changes destinations.
        // Use the same native Back controls as a person before entering another query.
        let back = app.navigationBars.buttons["BackButton"].firstMatch
        var pops = 0
        while !everywhere.exists, back.exists, back.isHittable, pops < 4 {
            activate(back)
            pops += 1
        }
#endif
        XCTAssertTrue(everywhere.waitForExistence(timeout: 15), "Missing Search Everywhere scope: " + app.debugDescription)
        activate(everywhere)
#if os(iOS)
        let field = dulcetSearchField(in: app, identifier: "discover.query")
#else
        let field = app.descendants(matching: .any).matching(NSPredicate(format: "identifier == %@ OR elementType == %d", "discover.query", XCUIElement.ElementType.searchField.rawValue)).firstMatch
#endif
        if !field.exists {
            // Switching scopes is the public way to return from a retained metadata stack.
            activate(app.buttons["Your server"].firstMatch); activate(everywhere)
#if os(iOS)
            // Switching scopes can fold an iPad's toolbar search back into its Search button
            // (OBSERVED: Everywhere selected, the Search button shown, no field). Open it again.
            _ = dulcetSearchField(in: app, identifier: "discover.query")
#endif
        }
        XCTAssertTrue(field.waitForExistence(timeout: 10), "Missing Discover query field: " + app.debugDescription); activate(field)
        let current = (field.value as? String).flatMap { $0 == field.placeholderValue ? nil : $0 } ?? ""
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: current.count) + query)
#if os(iOS)
        let submitted = ProcessInfo.processInfo.systemUptime
        field.typeText("\n")
        // About one iPhone submission in ten leaves the app never reporting idle: the screen stays
        // usable, but every later XCUITest step waits out 60 s, so the test cannot finish in its
        // allowance. A relaunch of the same account clears it. Each test recovers at most once.
        let submitSeconds = ProcessInfo.processInfo.systemUptime - submitted
        if submitSeconds > 45, !recoveredSubmitStall {
            recoveredSubmitStall = true
            print("DISCOVER_SEARCH_SUBMIT_STALL seconds=\(submitSeconds) relaunched=true")
            app.terminate(); app.launch()
            XCTAssertTrue(waitForCatalog(timeout: 90), "Positive app catalog control must expose an album tile")
            try search(query)
        }
#endif
    }
    private func descendants(_ root: XCUIElementSnapshot) -> [XCUIElementSnapshot] {
        var nodes: [XCUIElementSnapshot] = []
        var pending = [root]
        while let node = pending.popLast() {
            nodes.append(node)
            pending.append(contentsOf: node.children)
        }
        return nodes
    }
    private func presented(_ node: XCUIElementSnapshot, in root: XCUIElementSnapshot) -> Bool {
        let frame = node.frame
        return !frame.isEmpty && frame.origin.x.isFinite && frame.origin.y.isFinite
            && frame.width.isFinite && frame.height.isFinite
            && root.frame.contains(CGPoint(x: frame.midX, y: frame.midY))
    }
    private func presentedInScrollViewport(_ node: XCUIElementSnapshot, in root: XCUIElementSnapshot) -> Bool {
        let frame = node.frame
        guard !frame.isEmpty, frame.origin.x.isFinite, frame.origin.y.isFinite,
              frame.width.isFinite, frame.height.isFinite else { return false }
        let point = CGPoint(x: frame.midX, y: frame.midY)
        // A lazy row can have a frame inside the window while behind navigation chrome.
        // Walk this same snapshot's ancestors to honor the actual scroll viewport.
        func visible(_ current: XCUIElementSnapshot, clip: CGRect, chrome: Bool) -> Bool? {
            var viewport = clip
            if [.scrollView, .collectionView, .table].contains(current.elementType) {
                viewport = viewport.intersection(current.frame)
            }
            let inChrome = chrome || current.elementType == .navigationBar || current.elementType == .tabBar
            if current.elementType == node.elementType && current.identifier == node.identifier
                && current.label == node.label && current.frame == frame {
                guard viewport.contains(point) else { return false }
#if os(iOS)
                if !inChrome {
                    for bar in descendants(root) where bar.elementType == .navigationBar || bar.elementType == .tabBar {
                        guard bar.frame.minX <= point.x, point.x <= bar.frame.maxX else { continue }
                        if bar.elementType == .navigationBar && point.y <= bar.frame.maxY { return false }
                        if bar.elementType == .tabBar && point.y >= bar.frame.minY { return false }
                    }
                }
#endif
                return true
            }
            for child in current.children {
                if let result = visible(child, clip: viewport, chrome: inChrome) { return result }
            }
            return nil
        }
        return visible(root, clip: root.frame, chrome: false) ?? false
    }
    /// `inViewport` also requires the control to be clear of the bars over the scroll view, for a
    /// control the test then requires to be hittable.
    func reveal(_ element: XCUIElement, inViewport: Bool = false) {
        let started = ProcessInfo.processInfo.systemUptime
        var scrolls = 0
        var searchPage = false
        repeat {
            if searchPage {
                if let root = try? app.snapshot() {
                    scrollContent(up: scrolls % 20 < 10, nodes: descendants(root))
                    scrolls += 1
                }
                searchPage = false
            } else if let target = try? element.snapshot() {
                reveal(matching: { node, _ in
                    node.elementType == target.elementType && node.identifier == target.identifier
                        && (target.identifier.isEmpty ? node.label == target.label : true) && node.isEnabled
                }, description: "Control " + target.identifier,
                ready: { node, root in !inViewport || self.presentedInScrollViewport(node, in: root) },
                started: started)
                return
            } else {
                searchPage = ProcessInfo.processInfo.systemUptime - started >= 5
            }
            Thread.sleep(forTimeInterval: 0.25)
        } while ProcessInfo.processInfo.systemUptime - started < 180
        XCTFail("Control must become reachable; elapsed=\(ProcessInfo.processInfo.systemUptime - started)s")
    }
    private func scrollContent(up: Bool, nodes: [XCUIElementSnapshot]) {
#if os(macOS)
        app.scrollViews.firstMatch.scroll(byDeltaX: 0, deltaY: up ? -500 : 500)
#else
        let hasScroll = nodes.contains { $0.elementType == .scrollView }
        // An iPad's open sidebar is a collection view too, comes first, and has no label on
        // iOS 27: swiping it left the page beside it still. The page is the wider one.
        let lists = nodes.filter { $0.elementType == .collectionView && $0.label != "Sidebar" }
        let list = lists.max { $0.frame.width < $1.frame.width }
        let hasList = list != nil
        let listQuery = app.collectionViews.matching(NSPredicate(format: "label != %@", "Sidebar"))
        let body = hasScroll ? app.scrollViews.firstMatch
            : listQuery.allElementsBoundByIndex.first { $0.exists && $0.frame == list?.frame } ?? listQuery.firstMatch
        if hasScroll || hasList {
            // Search result scrolling can leave XCTest waiting for two animation-idle
            // notifications per gesture. The next fresh viewport snapshot proves progress.
            withoutIdleWaits(app) {
                if up { body.swipeUp() } else { body.swipeDown() }
            }
        }
#endif
    }
    private func reveal(matching match: (XCUIElementSnapshot, XCUIElementSnapshot) -> Bool, description: String,
                        ready: (XCUIElementSnapshot, XCUIElementSnapshot) -> Bool = { _, _ in true },
                        scrollTowardStart: Bool = false, scrollsPerDirection: Int = 10,
                        started: TimeInterval = ProcessInfo.processInfo.systemUptime) {
        var scrolls = 0
        var scanningUp = true
        var lastVisiblePage = ""
        repeat {
            // Inspect one immutable tree so presence, row contents and geometry agree.
            if let root = try? app.snapshot() {
                let nodes = descendants(root)
                if nodes.contains(where: { match($0, root) && presented($0, in: root) && ready($0, root) }) { return }
                // Allow publication before searching beyond the currently materialized page.
                if ProcessInfo.processInfo.systemUptime - started >= 5 {
                    if scrolls == 0 {
                        // Says whether the target was missing from the tree or only off the page.
                        print("DISCOVER_REVEAL_SCROLL \(description) matches=\(nodes.filter { match($0, root) }.map(\.frame))"
                              + " rows=\(nodes.filter { $0.identifier.hasPrefix("wishlist.row.") }.count)"
                              + " lists=\(nodes.filter { $0.elementType == .collectionView }.map(\.frame)) root=\(root.frame)")
                    }
                    var up = scrollTowardStart ? false : scrolls % (2 * scrollsPerDirection) < scrollsPerDirection
                    if scrollsPerDirection > 10 && !scrollTowardStart {
                        let visiblePage = nodes.filter { !$0.identifier.isEmpty && presentedInScrollViewport($0, in: root) }
                            .map { "\($0.identifier):\(Int($0.frame.minY.rounded()))" }.joined(separator: ";")
                        if let target = nodes.first(where: { match($0, root) }), !target.frame.isEmpty {
                            scanningUp = target.frame.midY >= root.frame.midY
                        } else if !visiblePage.isEmpty && visiblePage == lastVisiblePage {
                            // A second identical viewport witnesses the end of this direction.
                            scanningUp.toggle()
                        }
                        lastVisiblePage = visiblePage
                        up = scanningUp
                    }
                    scrollContent(up: up, nodes: nodes)
                    scrolls += 1
                }
            }
            Thread.sleep(forTimeInterval: 0.25)
        } while ProcessInfo.processInfo.systemUptime - started < 180
        // A slow host can spend the budget inside the last scroll: judge what that scroll revealed.
        if let root = try? app.snapshot(),
           descendants(root).contains(where: { match($0, root) && presented($0, in: root) && ready($0, root) }) { return }
        XCTFail("\(description) must become reachable; elapsed=\(ProcessInfo.processInfo.systemUptime - started)s " + app.debugDescription)
    }
    func item(_ kind: String, _ number: Int) -> XCUIElement {
        let title: String
        switch kind {
        case "artist": title = String(format: "Fixture Artist %02d", number - 100)
        case "album": title = String(format: "Fixture Album %02d", number - 200)
        default: title = String(format: "Fixture Song %02d", number)
        }
        let result = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND label BEGINSWITH %@", "discover.item.", title)).firstMatch
        reveal(matching: { node, _ in node.elementType == .button && node.identifier.hasPrefix("discover.item.")
            && node.label.hasPrefix(title) && node.isEnabled }, description: title)
        return result
    }
    func wishlist() {
#if os(iOS)
        // Selecting a saved account commits the account without closing its sheet.
        let close = app.buttons["dulcet.account.close"].firstMatch
        if close.exists {
            activate(close)
            XCTAssertTrue(close.waitForNonExistence(timeout: 10), "Account must close before opening Wishlist")
        }
#endif
        let started = ProcessInfo.processInfo.systemUptime
        var requestedLibrary = false
        var lazyRowScrolls = 0
        var lastNavigation = ""
        repeat {
            if let root = try? app.snapshot() {
                let nodes = descendants(root)
                lastNavigation = nodes.filter {
                    $0.elementType == .navigationBar || $0.identifier == "dulcet.tab.library"
                        || $0.identifier == "wishlist.destination" || $0.identifier == "wishlist.refresh"
                }.map { "\($0.elementType.rawValue):\($0.identifier):selected=\($0.isSelected):enabled=\($0.isEnabled):\($0.frame)" }
                    .joined(separator: "; ")
                let sidebarSelected = nodes.contains { $0.identifier == "wishlist.destination" && $0.isSelected }
                let libraryTabSelected = libraryIsSelected(in: nodes)
                if sidebarSelected || libraryTabSelected, nodes.contains(where: {
                    $0.identifier == "wishlist.refresh" && $0.isEnabled && presented($0, in: root)
                }) { return }
                // Activate Wishlist directly so a delayed Library reset cannot dismiss its content.
#if os(iOS)
                let canActivateDestination = sidebarSelected || libraryTabSelected
#else
                let canActivateDestination = true
#endif
                if canActivateDestination, let destination = nodes.first(where: { $0.identifier == "wishlist.destination" }) {
                    let top = nodes.filter { $0.elementType == .navigationBar && presented($0, in: root) }
                        .map { $0.frame.maxY }.max() ?? root.frame.minY
                    let bottom = nodes.filter {
                        ($0.elementType == .tabBar || $0.identifier == "dulcet.mini-player.open") && presented($0, in: root)
                    }.map { $0.frame.minY }.min() ?? root.frame.maxY
                    // Use the row's visible title when a compact List publishes a full-width
                    // cell underneath the floating tab bar. Its default hit point can land
                    // outside the title, and its frame can change before a second live query.
                    let title = descendants(destination).first { $0.elementType == .staticText && $0.label == "Wishlist" }
                    let target = title?.frame ?? destination.frame
                    let viewport = CGRect(x: root.frame.minX, y: top, width: root.frame.width, height: max(0, bottom - top))
                    let visible = target.intersection(viewport)
                    if visible.isEmpty {
                        scrollContent(up: target.midY > top, nodes: nodes)
                    } else {
                        // The snapshot counts from the window, and a resized iPad window can sit
                        // anywhere on the screen, so the tap has to count from the window too.
                        var base: XCUIElement = app
#if os(iOS)
                        if UIDevice.current.userInterfaceIdiom == .pad { base = app.windows.firstMatch }
#endif
                        let origin = base.coordinate(withNormalizedOffset: .zero)
                        origin.withOffset(CGVector(dx: visible.midX - root.frame.minX,
                                                   dy: visible.midY - root.frame.minY)).tap()
                    }
                } else if libraryTabSelected,
                          nodes.contains(where: { $0.elementType == .navigationBar && ["Library", "My Library"].contains($0.identifier) }),
                          ProcessInfo.processInfo.systemUptime - started >= 5,
                          lazyRowScrolls < 6 {
                    // The Library Form only materializes nearby rows. Its reserved error status
                    // can put Wishlist beyond the first page at accessibility text sizes.
                    // Search with real bounded scrolling before requiring the row's snapshot.
                    scrollContent(up: true, nodes: nodes)
                    lazyRowScrolls += 1
                } else if !requestedLibrary, nodes.contains(where: {
                    ($0.identifier == "dulcet.tab.library" || $0.elementType == .tabBar) && presented($0, in: root)
                }) {
                    select("library")
                    requestedLibrary = true
                }
            }
            Thread.sleep(forTimeInterval: 0.25)
        } while ProcessInfo.processInfo.systemUptime - started < 180
        XCTFail("Wishlist activation must present content; elapsed=\(ProcessInfo.processInfo.systemUptime - started)s; navigation=\(lastNavigation)")
    }
    /// Adaptable tabs expose buttons in the top bar and cells in the expanded sidebar.
    func libraryIsSelected(in nodes: [XCUIElementSnapshot]) -> Bool {
        nodes.contains {
            ($0.elementType == .button || $0.elementType == .cell) && $0.isSelected
                && $0.identifier == "dulcet.tab.library"
        } || nodes.filter { $0.elementType == .tabBar }.contains { tab in
            descendants(tab).contains {
                $0.elementType == .button && $0.isSelected && $0.label == "Library"
            }
        }
    }
    func libraryIsSelected() -> Bool {
        guard let root = try? app.snapshot() else { return false }
        return libraryIsSelected(in: descendants(root))
    }
    func capture(_ name: String) throws {
#if os(macOS)
        let bitmap = try XCTUnwrap(app.windows.firstMatch.screenshot().image.tiffRepresentation.flatMap(NSBitmapImageRep.init(data:)))
        let data = try XCTUnwrap(bitmap.representation(using: .jpeg, properties: [.compressionFactor: 0.65]))
#else
        let window = app.windows.firstMatch
        let image = baselineVariant != nil && UIDevice.current.userInterfaceIdiom == .pad
            ? XCUIScreen.main.screenshot().image : window.screenshot().image
        let frame = window.frame
        print("DISCOVER_CAPTURE name=\(name) imageSize=\(image.size) windowFrame=\(frame) imageOrientation=\(image.imageOrientation.rawValue) deviceOrientation=\(XCUIDevice.shared.orientation.rawValue)")
        XCTAssertGreaterThan(frame.width, 0)
        XCTAssertGreaterThan(frame.height, 0)
        XCTAssertEqual(image.size.width / image.size.height, frame.width / frame.height, accuracy: 0.02,
                       "Capture must match the actual app window, including after rotation or resize")
        let data = try XCTUnwrap(image.jpegData(compressionQuality: 0.65))
#endif
        let ack = try json(required("CAPTURE_UPLOAD_URL"), body: ["name": name, "jpeg": data.base64EncodedString()])
        XCTAssertEqual(ack["stored"] as? Bool, true)
        let attachment = XCTAttachment(data: data, uniformTypeIdentifier: "public.jpeg")
        attachment.name = name; attachment.lifetime = .keepAlways; add(attachment)
    }

    private var baselineVariant: String? {
        guard let url = env["DULCET_DISCOVER_CAPTURE_UPLOAD_URL"] else { return nil }
        return URLComponents(string: url)?.queryItems?.first(where: { $0.name == "baseline" })?.value
    }

    /// Extra visual census, opt-in through the finite capture receiver rather than product flags.
    private func nativeBaselineTour(_ variant: String) throws {
#if os(iOS)
        if UIDevice.current.userInterfaceIdiom == .pad { XCUIDevice.shared.orientation = .landscapeLeft }
#endif
        let style = variant.contains("dark") ? "dark" : variant.contains("accessibility") ? "largest" : "light"
        let query = URLComponents(string: env["DULCET_DISCOVER_CAPTURE_UPLOAD_URL"] ?? "")?.queryItems
        let requested = Set((query?.first(where: { $0.name == "screens" })?.value ?? "").split(separator: " ").map(String.init))
        var number = 80
        func photo(_ screen: String) throws {
            guard requested.isEmpty || requested.contains(screen) else { return }
            number += 1; try capture("\(variant)-\(number)-\(screen)")
        }
        func destination(_ section: String) {
            let row = select(section)
            let selected = XCTNSPredicateExpectation(predicate: NSPredicate(format: "selected == true"), object: row)
            XCTAssertEqual(XCTWaiter.wait(for: [selected], timeout: 15), .completed)
            Thread.sleep(forTimeInterval: 0.5)
        }
        try launch(variant: style)
        destination("library")
        // The empty invitation follows the category rows and can start under the tab bar (at
        // accessibility sizes, more than a screen down). Scroll it clear of the bars through the
        // native List before requiring it.
        let emptyBrowse = app.buttons["dulcet.myLibrary.browse"].firstMatch
        reveal(emptyBrowse, inViewport: true)
        XCTAssertTrue(emptyBrowse.waitForExistence(timeout: 20))
        XCTAssertTrue(emptyBrowse.isHittable)
        print("DISCOVER_BASELINE variant=\(variant) emptyBrowseReachable=true")
        try photo("library-empty")
        destination("browse")
#if os(iOS)
        let albumListLink = UIDevice.current.userInterfaceIdiom == .phone
            ? "dulcet.new.card.0" : "dulcet.listenNow.newest.all"
#else
        let albumListLink = "dulcet.listenNow.newest.all"
#endif
        let all = app.buttons[albumListLink].firstMatch
        reveal(all)
        XCTAssertTrue(all.waitForExistence(timeout: 30)); try photo("browse")
        // Seed real personal membership through the disposable fixture, then reconnect so
        // the app's ordinary synchronization reads the new albums, artists and songs.
        let personalSeed = try control("populate-personal", [:])
        XCTAssertEqual(personalSeed["populated"] as? Bool, true)
        app.terminate()
        try launch(variant: style)
        destination("library")
        let recent = app.buttons["dulcet.myLibrary.section.recent"].firstMatch
        let sidebarRecent = app.descendants(matching: .any)["dulcet.sidebar.myLibrary.recent"].firstMatch
        let recentLink = sidebarRecent.exists ? sidebarRecent : recent
        // Relaunch also resets the populated List to its category rows. Its Recently
        // Added header is lazy at accessibility sizes, just like the empty invitation.
        reveal(recentLink)
        XCTAssertTrue(recentLink.waitForExistence(timeout: 20))
        XCTAssertTrue(recentLink.isHittable)
        print("DISCOVER_BASELINE variant=\(variant) populatedRecentReachable=true")
        try photo("library-personal")
        reveal(recentLink); XCTAssertTrue(recentLink.waitForExistence(timeout: 15)); activate(recentLink)
        if sidebarRecent.exists {
            // Recently Added is the regular-width Library root. The sidebar selection
            // deliberately maps this default section to Library, rather than its Recent row.
            let library = app.buttons["dulcet.sidebar.library"].firstMatch
            let selected = XCTNSPredicateExpectation(predicate: NSPredicate(format: "selected == true"), object: library)
            XCTAssertEqual(XCTWaiter.wait(for: [selected], timeout: 15), .completed)
            XCTAssertTrue(app.descendants(matching: .any)["dulcet.myLibrary"].firstMatch.waitForExistence(timeout: 15))
        } else {
            XCTAssertTrue(app.descendants(matching: .any)["dulcet.myLibrary.sectionPage.recent"].waitForExistence(timeout: 15))
        }
        print("DISCOVER_BASELINE variant=\(variant) recentDestination=true")
        try photo("recently-added")
        if requested == ["recently-added"] { return }
        if !sidebarRecent.exists {
            let back = app.navigationBars.buttons["BackButton"].firstMatch
            XCTAssertTrue(back.waitForExistence(timeout: 10)); activate(back)
        }
        let songs = app.buttons["dulcet.myLibrary.section.songs"].firstMatch
        let sidebarSongs = app.descendants(matching: .any)["dulcet.sidebar.myLibrary.songs"].firstMatch
        let songLink = sidebarSongs.exists ? sidebarSongs : songs
        reveal(songLink); XCTAssertTrue(songLink.waitForExistence(timeout: 15)); activate(songLink)
        if sidebarSongs.exists {
            let selected = XCTNSPredicateExpectation(predicate: NSPredicate(format: "selected == true"), object: sidebarSongs)
            XCTAssertEqual(XCTWaiter.wait(for: [selected], timeout: 15), .completed)
        } else {
            XCTAssertTrue(app.descendants(matching: .any)["dulcet.myLibrary.sectionPage.songs"].waitForExistence(timeout: 15))
        }
        XCTAssertTrue(app.buttons["dulcet.reader.track"].firstMatch.waitForExistence(timeout: 30),
                      "The populated personal Songs capture must contain a real track row")
        try photo("my-library-songs-populated")
        try photo("songs")
        if !sidebarSongs.exists {
            // Tabs retain their navigation stacks. Leave Library at its root before
            // opening Discover so the later Wishlist visit can use its real root link.
            let back = app.navigationBars.buttons["BackButton"].firstMatch
            XCTAssertTrue(back.waitForExistence(timeout: 10)); activate(back)
            XCTAssertTrue(recent.waitForExistence(timeout: 15))
        }
        destination("library")
        let favorites = app.buttons["dulcet.reader.section.favourites"].firstMatch
        reveal(favorites); XCTAssertTrue(favorites.waitForExistence(timeout: 15)); activate(favorites)
        XCTAssertTrue(app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30))
        XCTAssertTrue(app.buttons["dulcet.library.artist"].firstMatch.waitForExistence(timeout: 30))
        try photo("favourites-populated")
        if !requested.isEmpty && requested.isSubset(of: ["songs", "my-library-songs-populated", "favourites-populated"]) { return }
        destination("library")
        try search()
        XCTAssertTrue(item("artist", 100).waitForExistence(timeout: 30)); try photo("discover-search")
        activate(item("artist", 100))
        XCTAssertTrue(app.staticTexts["discover.artist.title"].waitForExistence(timeout: 30)); try photo("discover-artist")
        activate(item("album", 200))
        XCTAssertTrue(app.staticTexts["discover.album.title"].waitForExistence(timeout: 30)); try photo("discover-album")
        let wish = app.buttons["discover.wish"].firstMatch
        reveal(wish); XCTAssertTrue(wish.waitForExistence(timeout: 15))
        _ = try scenario("offline"); activate(wish)
        XCTAssertTrue(app.staticTexts["Not synced yet"].waitForExistence(timeout: 15)); try photo("wishlist-pending")
        wishlist(); XCTAssertTrue(app.staticTexts["Not synced yet"].waitForExistence(timeout: 15)); try photo("wishlist")
        _ = try scenario("normal")
        let held = try scenario("held-wishlist")
        activate(app.buttons["wishlist.refresh"].firstMatch)
        try effect("held-wishlist", revision: held, flag: "held")
        XCTAssertTrue(app.descendants(matching: .any)["wishlist.loading"].waitForExistence(timeout: 15))
        try photo("wishlist-loading")
        _ = try control("release-read", [:]); try effect("held-wishlist", revision: held, flag: "released")
        _ = try scenario("normal")
        let busy = try scenario("rate-limit-120")
        try search("BusyBaseline")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "Server is busy")).firstMatch.waitForExistence(timeout: 20))
        try effect("rate-limit-120", revision: busy); try photo("discover-error")
        _ = try scenario("normal")
        print("NATIVE BASELINE variant=\(variant) supplemental=\(number - 80)")
    }

    /// Discover is a page of New, reached from the links at New's foot.
    func openDiscover() {
        select("browse")
        let link = app.buttons["discover.destination"].firstMatch
        reveal(link, inViewport: true)
        XCTAssertTrue(link.waitForExistence(timeout: 30))
        activate(link)
    }
    func discover() {
        openDiscover()
        XCTAssertTrue(app.buttons["discover.home.refresh"].waitForExistence(timeout: 30))
    }
    func shelfReveal(_ id: String) -> XCUIElement {
        let element = app.descendants(matching: .any)[id].firstMatch
        // At accessibility sizes the first playlist page spans twenty screenfuls.
        // Search the scroll viewport through that page before reversing direction;
        // a short up/down sweep only revisits the same middle entries.
        reveal(matching: { node, _ in
            node.identifier == id && node.isEnabled
        }, description: "Discover control " + id, ready: { node, root in
            self.presentedInScrollViewport(node, in: root)
        }, scrollsPerDirection: 40)
        XCTAssertTrue(element.isHittable, "Discover control must be hittable: " + id)
        return element
    }
    func shelvesMixedPagesPlaylistAndWishes(largest: Bool = false) throws {
        try prepareOnce()
        let revision = try scenario("shelves-mixed")
        try launch(variant: largest ? "largest" : "light")
        discover()
        XCTAssertTrue(app.buttons["discover.shelf.trendingArtists.all"].waitForExistence(timeout: 30))
        try effect("shelves-mixed", revision: revision)
        // A populated automatic load keeps a partial failure quiet. An explicit refresh
        // of the same mix must show the failed shelf's recovery status.
        let age = app.staticTexts["discover.home.age"]
        XCTAssertTrue(age.waitForExistence(timeout: 30))
        XCTAssertEqual(age.label, "Showing results from 2 hours ago")
        let error = app.staticTexts["discover.home.error"]
        XCTAssertFalse(error.exists, "Automatic loading must keep usable shelves quiet")
        let refresh = try scenario("shelves-mixed")
        activate(app.buttons["discover.home.refresh"])
        try effect("shelves-mixed", revision: refresh, flag: "unavailable")
        XCTAssertTrue(error.waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertEqual(error.label, "Could not refresh. Your last results are still here.")
        XCTAssertEqual(app.staticTexts.matching(identifier: "discover.home.error").count, 1)
        XCTAssertFalse(app.staticTexts["discover.home.age"].exists)
        XCTAssertFalse(app.descendants(matching: .any)["discover.shelf.trendingSongs.empty"].exists)
        _ = shelfReveal("discover.shelf.similarArtists.empty")
        try capture(largest ? "Shelves-iPhone-Largest-Mixed" : "Shelves-iPad-Regular-Mixed")
        activate(shelfReveal("discover.shelf.trendingArtists.all"))
        let artistWish = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND identifier ENDSWITH %@", "discover.shelfList.trendingArtists.item.", ".wish")).firstMatch
        XCTAssertTrue(artistWish.waitForExistence(timeout: 30))
        XCTAssertTrue(artistWish.label.hasPrefix("Wish for "), "VoiceOver gets a separate title-specific wish action")
        activate(artistWish)
        activate(shelfReveal("discover.shelfList.trendingArtists.more"))
        let tail = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND label BEGINSWITH %@", "discover.shelfList.trendingArtists.item.", "Fixture Artist 23")).firstMatch
        reveal(tail); XCTAssertTrue(tail.isHittable)
        XCTAssertFalse(app.buttons["discover.shelfList.trendingArtists.more"].exists)
        let back = app.navigationBars.buttons.matching(NSPredicate(format: "label == %@ OR label == %@", "Discover", "Back")).firstMatch
        XCTAssertTrue(back.isHittable); activate(back)
        activate(shelfReveal("discover.shelf.publicPlaylists.all"))
        let id = "00000258-1111-4111-8111-111111111111"
        let playlist = app.buttons["discover.playlists.item." + id].firstMatch
        XCTAssertTrue(playlist.waitForExistence(timeout: 30))
        activate(shelfReveal("discover.playlists.more"))
        let playlistTail = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND label CONTAINS %@", "discover.playlists.item.", "Fixture Public Mix 23")).firstMatch
        reveal(playlistTail); XCTAssertTrue(playlistTail.isHittable)
        XCTAssertFalse(app.buttons["discover.playlists.more"].exists)
        // Paging ended at the tail. Search the same immutable tree while moving toward
        // the first row, including while that lazy row is not materialized.
        reveal(matching: { node, _ in
            node.elementType == .button && node.identifier == "discover.playlists.item." + id && node.isEnabled
        }, description: "First public playlist", ready: { node, root in
            self.presentedInScrollViewport(node, in: root)
        }, scrollTowardStart: true)
        XCTAssertTrue(playlist.isHittable, "The first playlist must be inside the visible content viewport")
        // Use the validated center, so XCTest cannot substitute a status-bar scroll-to-top
        // tap for activation of a lazy row that has just moved back into view.
#if os(macOS)
        playlist.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).click()
#else
        playlist.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
#endif
        let prefix = "discover.playlist." + id
        let first = app.buttons[prefix + ".entry.1"].firstMatch
        let second = app.buttons[prefix + ".entry.2"].firstMatch
        XCTAssertTrue(first.waitForExistence(timeout: 30))
        XCTAssertEqual(first.label, second.label)
        _ = shelfReveal(prefix + ".entry.3")
        XCTAssertFalse(app.buttons[prefix + ".entry.3.wish"].exists)
        let songWish = shelfReveal(prefix + ".entry.4.wish")
        XCTAssertTrue(songWish.label.contains("Fixture Song 03")); activate(songWish)
        activate(shelfReveal(prefix + ".more"))
        _ = shelfReveal(prefix + ".entry.24")
        XCTAssertFalse(app.buttons[prefix + ".more"].exists)
        try capture(largest ? "Shelves-iPhone-Largest-Playlist" : "Shelves-iPad-Regular-Playlist")
        // Verify the authoritative server receipt, independent of the wish button's state.
        let deadline = Date().addingTimeInterval(20)
        var rows: [[String: Any]] = []
        repeat {
            rows = try wishes()
            if rows.contains(where: { ($0["source"] as? [String: Any])?["type"] as? String == "playlist" }) { break }
            Thread.sleep(forTimeInterval: 0.1)
        } while Date() < deadline
        XCTAssertTrue(rows.contains { ($0["source"] as? [String: Any])?["type"] as? String == "shelf" && ($0["source"] as? [String: Any])?["id"] as? String == "trendingArtists" })
        XCTAssertTrue(rows.contains { ($0["source"] as? [String: Any])?["type"] as? String == "playlist" && ($0["source"] as? [String: Any])?["id"] as? String == id })
        print("DISCOVER_SHELVES_IOS mixed=true shelfPaging=24 playlistPositions=24 duplicate=true missingMbidUnwishable=true sources=shelf,playlist largest=\(largest)")
    }
#if os(iOS)
    func shelvesPaintOnFirstCaptureAfterRelaunch() throws {
        try prepareOnce()
        let firstHold = try scenario("held-shelves")
        try launch()
        let populated = try control("populate-personal", [:])
        XCTAssertEqual(populated["populated"] as? Bool, true)
        openDiscover()
        try capture("Discover-01-First-Visit-Loading")
        let firstFrame = descendants(try app.snapshot())
        XCTAssertTrue(firstFrame.contains { $0.identifier == "discover.shelf.trendingArtists.loading" })
        try effect("held-shelves", revision: firstHold, flag: "held")
        _ = try control("release-read", [:])

        let trendingPrefix = "discover.shelf.trendingArtists.item."
        let personalPrefix = "discover.shelf.similarArtists.item."
        func firstTile(_ prefix: String) -> XCUIElement {
            app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND NOT identifier ENDSWITH %@",
                                             prefix, ".wish")).firstMatch
        }
        let personal = firstTile(personalPrefix)
        let trending = firstTile(trendingPrefix)
        XCTAssertTrue(personal.waitForExistence(timeout: 30))
        XCTAssertTrue(trending.waitForExistence(timeout: 30))
        let savedIDs = [personal.identifier, trending.identifier]

        app.terminate()
        let coldHold = try scenario("held-shelves")
        try launch(connect: false)
        XCTAssertTrue(waitForCatalog(timeout: 90), "The saved account must reopen on a fresh process")
        openDiscover()
        try capture("Discover-02-Relaunch-Cached-Shelves")
        let coldFrame = descendants(try app.snapshot())
        for id in savedIDs {
            XCTAssertTrue(coldFrame.contains { $0.identifier == id }, "Missing cached tile \(id)")
        }
        XCTAssertFalse(coldFrame.contains { $0.identifier == "discover.home.retry" })
        let fixture = try control("state")
        XCTAssertEqual(fixture["revision"] as? Int, coldHold)
        let effects = try XCTUnwrap(fixture["effects"] as? [[String: Any]])
        XCTAssertFalse(effects.contains { $0["released"] != nil }, "Shelf reads cannot have answered before the capture")
        _ = try control("release-read", [:])
    }
#endif

    func shelvesEmptyFailureAndNavidrome() throws {
        try prepareOnce()
        let empty = try scenario("shelves-empty")
        try launch()
        discover()
        XCTAssertTrue(app.staticTexts["discover.shelf.trendingArtists.empty"].waitForExistence(timeout: 30))
        try effect("shelves-empty", revision: empty)
        XCTAssertFalse(app.buttons["discover.shelf.trendingArtists.all"].exists)
        try capture("Shelves-Empty")
        let stale = try scenario("shelves-stale")
        activate(shelfReveal("discover.home.refresh"))
        // Age also exists on the preceding empty page. A real Artists row proves
        // this response was published before another refresh can cancel it.
        let artist = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND NOT identifier ENDSWITH %@",
            "discover.shelf.trendingArtists.item.", ".wish")).firstMatch
        XCTAssertTrue(artist.waitForExistence(timeout: 30))
        let retainedID = artist.identifier
        XCTAssertTrue(app.staticTexts["discover.home.age"].waitForExistence(timeout: 30))
        XCTAssertTrue(app.progressIndicators["discover.shelf.trendingArtists.loading"].waitForNonExistence(timeout: 15))
        try effect("shelves-stale", revision: stale)
        let failure = try scenario("shelves-unavailable")
        activate(shelfReveal("discover.home.refresh"))
        XCTAssertTrue(app.buttons["discover.home.retry"].waitForExistence(timeout: 30))
        try effect("shelves-unavailable", revision: failure)
        // A failed refresh over retained rows leaves one age line and one retry for the page.
        XCTAssertEqual(app.buttons.matching(identifier: "discover.home.retry").count, 1)
        let age = app.staticTexts.matching(identifier: "discover.home.age")
        XCTAssertEqual(age.count, 1)
        XCTAssertTrue(age.firstMatch.label.hasPrefix("Showing results from"))
        XCTAssertFalse(app.staticTexts["discover.home.error"].exists)
        XCTAssertFalse(app.staticTexts["discover.shelf.trendingArtists.empty"].exists)
        XCTAssertTrue(app.buttons[retainedID].waitForExistence(timeout: 15), "The populated Artists item must survive the failed refresh")
        try capture("Shelves-Cached-Failure")
        app.terminate(); namespace = UUID().uuidString
        try launch(server: required("NAVIDROME_URL"))
        XCTAssertFalse(app.descendants(matching: .any)["discover.destination"].exists)
        let log = try control("requests?since=0")["requests"] as? [[String: Any]] ?? []
        let baseline = log.filter { $0["channel"] as? String == "navidrome" }
        XCTAssertTrue(baseline.contains { $0["endpoint"] as? String == "getAlbumList2" })
        XCTAssertFalse(baseline.contains { ($0["endpoint"] as? String ?? "").contains("Dulcet") })
    }

    func assertPlaybackReference(_ localId: String) {
        let log = app.staticTexts["dulcet.debug.ui-markers"].firstMatch
        XCTAssertTrue(log.waitForExistence(timeout: 10))
        let entry = log.label.split(separator: " ").last { $0.hasPrefix("discover-play:") }
        let parts = entry?.split(separator: ":").map(String.init) ?? []
        XCTAssertEqual(parts.count, 3)
        XCTAssertNotNil(parts.count > 1 ? UUID(uuidString: parts[1]) : nil, "Actual local account namespace")
        XCTAssertEqual(parts.last, localId, "Actual track supplied to the existing player")
    }
    func everywherePagesAndHeldRouting() throws {
        if let variant = baselineVariant { try nativeBaselineTour(variant); return }
        try launch(navigationReceipts: true)
        let revision = try scenario("delayed-old-query")
        try search("old")
        try effect("delayed-old-query", revision: revision, flag: "held")
#if os(iOS)
        let field = dulcetSearchField(in: app, identifier: "discover.query")
#else
        let field = app.descendants(matching: .any).matching(NSPredicate(format: "identifier == %@ OR elementType == %d", "discover.query", XCUIElement.ElementType.searchField.rawValue)).firstMatch
#endif
        activate(field)
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 3) + "Fixture")
#if os(iOS)
        field.typeText("\n")
#endif
        XCTAssertTrue(item("artist", 100).waitForExistence(timeout: 30))
        XCTAssertTrue(item("album", 200).waitForExistence(timeout: 30))
        XCTAssertTrue(item("song", 1).waitForExistence(timeout: 30))
        try effect("delayed-old-query", revision: revision)
        for _ in 0..<50 {
            let effects = try control("state")["effects"] as? [[String: Any]] ?? []
            if effects.contains(where: { $0["revision"] as? Int == revision && $0["payload"] as? String == "old" }) { break }
            Thread.sleep(forTimeInterval: 0.1)
        }
        let queryEffects = try control("state")["effects"] as? [[String: Any]] ?? []
        let payloads = queryEffects.compactMap { $0["payload"] as? String }
        XCTAssertTrue(payloads.contains("new") && payloads.contains("old"))
        XCTAssertLessThan(try XCTUnwrap(payloads.firstIndex(of: "new")), try XCTUnwrap(payloads.firstIndex(of: "old")))
        Thread.sleep(forTimeInterval: 1.0)
        let obsolete = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Obsolete old query · ")).firstMatch
        XCTAssertFalse(obsolete.exists, "Late old-query payload must not replace the new answer")
        XCTAssertTrue(item("artist", 100).exists)
        try capture("Search-Everywhere")
        activate(item("artist", 100))
        XCTAssertTrue(app.staticTexts["discover.artist.title"].waitForExistence(timeout: 30))
        try capture("Artist")
        activate(item("album", 200))
        XCTAssertTrue(app.staticTexts["discover.album.title"].waitForExistence(timeout: 30))
        XCTAssertTrue(app.staticTexts["8 of 12 in your library"].exists)
        let edition = app.descendants(matching: .any)["discover.edition"].firstMatch
        XCTAssertTrue(edition.exists); activate(edition)
#if os(macOS)
        let later = app.menuItems.matching(NSPredicate(format: "label BEGINSWITH %@", "Feb 1, 2026")).firstMatch
#else
        let later = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Feb\u{00A0}1,\u{00A0}2026")).firstMatch
#endif
        XCTAssertTrue(later.waitForExistence(timeout: 10)); activate(later)
        for _ in 0..<30 {
            if edition.value as? String == "Feb\u{00A0}1,\u{00A0}2026 · 12 songs" { break }
            Thread.sleep(forTimeInterval: 0.2)
        }
        XCTAssertEqual(edition.value as? String, "Feb\u{00A0}1,\u{00A0}2026 · 12 songs")
        try capture("Album")
        let open = app.buttons["discover.openLibrary"].firstMatch
        reveal(open); XCTAssertTrue(open.exists); activate(open)
        XCTAssertTrue(app.staticTexts["dulcet.album.title"].waitForExistence(timeout: 30))
        let albums = try XCTUnwrap(rest("getAlbumList2", params: ["type": "alphabeticalByName", "size": "100"])["albumList2"] as? [String: Any])
        let localAlbum = try XCTUnwrap((albums["album"] as? [[String: Any]])?.first { $0["name"] as? String == "Fixture Album 00" })
        let albumId = try XCTUnwrap(localAlbum["id"] as? String)
        XCTAssertTrue(app.staticTexts["dulcet.debug.ui-markers"].firstMatch.label.contains(":album:" + albumId))
        let album = try XCTUnwrap(rest("getAlbum", params: ["id": albumId])["album"] as? [String: Any])
        let track = try XCTUnwrap((album["song"] as? [[String: Any]])?.first { $0["title"] as? String == "Fixture Song 10" })
        let trackId = try XCTUnwrap(track["id"] as? String)
        try search(); activate(item("song", 10))
        let play = app.buttons["discover.openLibrary"].firstMatch
        XCTAssertTrue(play.waitForExistence(timeout: 15)); activate(play)
        print("DISCOVER_PLAY_UI markers=\(app.staticTexts["dulcet.debug.ui-markers"].firstMatch.label)")
        XCTAssertTrue(app.buttons["dulcet.mini-player.play-pause"].waitForExistence(timeout: 30))
        assertPlaybackReference(trackId)
        print("DISCOVER_ROUTE scopedAlbumId=\(albumId) scopedPlaybackId=\(trackId)")
    }

    func rest(_ endpoint: String, params: [String: String] = [:], other: Bool = false) throws -> [String: Any] {
        let salt = "discover-native"
        let password = try required(other ? "OTHER_PASSWORD" : "PASSWORD")
        let token = Insecure.MD5.hash(data: Data((password + salt).utf8)).map { String(format: "%02x", $0) }.joined()
        var url = try XCTUnwrap(URLComponents(string: required("SERVER_URL") + "/rest/" + endpoint))
        var args = params; args.merge(["u": try required(other ? "OTHER_USERNAME" : "USERNAME"), "s": salt, "t": token, "c": "dulcet-native-proof", "v": "1.16.1", "f": "json"]) { _, new in new }
        url.queryItems = args.map { URLQueryItem(name: $0.key, value: $0.value) }
        let response = try XCTUnwrap(json(try XCTUnwrap(url.url).absoluteString)["subsonic-response"] as? [String: Any])
        XCTAssertEqual(response["status"] as? String, "ok", "Positive fixture REST control")
        return response
    }
    func wishes(other: Bool = false) throws -> [[String: Any]] {
        let list = try XCTUnwrap(rest("getDulcetWishlist", params: ["size": "100"], other: other)["dulcetWishlist"] as? [String: Any])
        return list["wish"] as? [[String: Any]] ?? []
    }
    func waitForWish(_ title: String, count: Int) throws {
        for _ in 0..<40 {
            if try wishes().filter({ ($0["snapshot"] as? [String: Any])?["title"] as? String == title }).count == count { return }
            Thread.sleep(forTimeInterval: 0.25)
        }
        XCTFail("Server wish count did not settle to \(count) for generated fixture title")
    }
    func wishRow(_ title: String) -> XCUIElement {
        // Artist and album titles can open metadata; a song title is plain text.
        // Both identify their own row without requiring that optional action.
        let row = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH %@", "wishlist.row.")).containing(NSPredicate(format: "label == %@", title)).firstMatch
        reveal(matching: { node, _ in
            guard node.identifier.hasPrefix("wishlist.row.") else { return false }
            let children = self.descendants(node)
            return children.contains { $0.label == title }
                && children.contains { $0.identifier == "wishlist.remove" && $0.elementType == .button
                    && $0.isEnabled }
        }, description: "Wishlist row and remove button for " + title, ready: { node, root in
            self.descendants(node).contains { $0.identifier == "wishlist.remove" && self.presented($0, in: root) }
        })
        return row
    }
    private func removeWish(_ title: String) {
        let rowIdentifier = wishRow(title).identifier
        let key = String(rowIdentifier.dropFirst("wishlist.row.".count))
        let markers = app.staticTexts["dulcet.debug.ui-markers"].firstMatch
        XCTAssertTrue(markers.waitForExistence(timeout: 10))
#if os(iOS)
        let observesTouches = UIDevice.current.userInterfaceIdiom == .pad
#else
        let observesTouches = false
#endif
        let inputMarkers = app.staticTexts["dulcet.debug.input-markers"].firstMatch
        if observesTouches {
            XCTAssertTrue(inputMarkers.waitForExistence(timeout: 10))
            XCTAssertTrue(markers.label.contains("input-monitor-ready"))
            XCTAssertTrue(DulcetRemoveInputProof.observedCompletedContact(inputMarkers.label),
                          "The input ledger must witness a prior app interaction before a missing input can permit recovery")
        }
        let receipts = { markers.label + (observesTouches ? " " + inputMarkers.label : "") }
        let baseline = DulcetRemoveInputProof.sequence(receipts())
        let maximumInputs = observesTouches ? 2 : 1
        for attempt in 1...maximumInputs {
            let before = receipts()
            if DulcetRemoveInputProof.received(before, key: key, after: baseline) { return }
            let inputBaseline = DulcetRemoveInputProof.sequence(before)
            // Re-resolve the same durable identity; a removed row must never turn a
            // second input into a tap on the next wish in the list.
            let button = app.descendants(matching: .any)[rowIdentifier].firstMatch.buttons["wishlist.remove"].firstMatch
            XCTAssertTrue(button.exists && button.isEnabled)
            print("DISCOVER_REMOVE_INPUT row=\(rowIdentifier) attempt=\(attempt)")
            activate(button)
            let received = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
                DulcetRemoveInputProof.received(receipts(), key: key, after: baseline)
            }, object: nil)
            if XCTWaiter.wait(for: [received], timeout: 5) == .completed {
                print("DISCOVER_REMOVE_RECEIVED row=\(rowIdentifier) attempt=\(attempt)")
                return
            }
            let after = receipts()
            let classification = DulcetRemoveInputProof.recovery(after, after: inputBaseline)
            guard observesTouches, attempt < maximumInputs,
                  let reason = classification else {
                XCTFail("Remove was not received; attempt=\(attempt)/\(maximumInputs) input=\(classification ?? "normal-or-incomplete") receipts=\(after)")
                return
            }
            print("DISCOVER_REMOVE_RESYNTHESIZE row=\(rowIdentifier) reason=\(reason)")
        }
    }
    func offlineWishRelaunchRemoveAndScanArrival() throws {
        let title = "Fixture Song 01"
        try launch(); try search()
        let song = item("song", 1)
        XCTAssertTrue(song.waitForExistence(timeout: 30)); activate(song)
        _ = try scenario("offline")
        activate(app.buttons["discover.wish"].firstMatch)
        XCTAssertTrue(app.staticTexts["Not synced yet"].waitForExistence(timeout: 15))
        try capture("Pending")
        app.terminate()
        try launch(connect: false)
#if os(iOS)
        if app.tabBars.firstMatch.exists {
            // On the compact Library root, the offline banner moves the Wishlist row.
            select("library")
            let offlineStatus = app.descendants(matching: .any).matching(NSPredicate(format: "identifier IN %@",
                ["dulcet.reader.deviceOnly", "dulcet.myLibrary.offline"])).firstMatch
            XCTAssertTrue(offlineStatus.waitForExistence(timeout: 60), "Library must show its offline status before opening Wishlist")
        }
#endif
        wishlist()
        XCTAssertTrue(app.staticTexts["Not synced yet"].waitForExistence(timeout: 15))
        app.terminate(); _ = try scenario("normal"); try launch(); wishlist()
        try waitForWish(title, count: 1)
        removeWish(title)
        try waitForWish(title, count: 0)
        // Observe A's durable identity before sending it. Foundation may automatically retry
        // the GET after the fixture drops its first receipt; that recovery must not erase the
        // identity used by our independent late replay after removal and scan.
        try search(); let sourceId = item("song", 1).identifier.replacingOccurrences(of: "discover.item.", with: "")
        activate(item("song", 1)); _ = try scenario("offline")
        activate(app.buttons["discover.wish"].firstMatch)
        XCTAssertTrue(app.staticTexts["Not synced yet"].waitForExistence(timeout: 15))
        wishlist()
        let operationId = wishRow(title).identifier.replacingOccurrences(of: "wishlist.row.add:", with: "")
        XCTAssertNotNil(UUID(uuidString: operationId), "Observed native pending add identity")
        app.terminate()
        let lostRevision = try scenario("lost-add-receipt")
        try launch(); wishlist()
        try effect("lost-add-receipt", revision: lostRevision, flag: "delivered")
        let deliveredWish = try XCTUnwrap(wishes().first { ($0["snapshot"] as? [String: Any])?["title"] as? String == title })
        _ = try scenario("offline")
        removeWish(title)
        XCTAssertFalse(app.staticTexts[title].exists, "Durable remove hides A before reconnect")
        let scanRevision = try scenario("scan-arrival")
        try effect("scan-arrival", revision: scanRevision, flag: "completed")
        app.terminate(); try launch(); wishlist()
        try waitForWish(title, count: 0)
        var replayParams = ["kind": "song", "mbid": "00000001-1111-4111-8111-111111111111", "title": title, "sourceType": "search", "sourceId": sourceId, "operationId": operationId, "actionTime": try XCTUnwrap(deliveredWish["addedAt"] as? String)]
        let snapshot = try XCTUnwrap(deliveredWish["snapshot"] as? [String: Any])
        for key in ["artist", "artworkId"] { if let value = snapshot[key] as? String { replayParams[key] = value } }
        if let year = snapshot["year"] as? Int { replayParams["year"] = String(year) }
        let replay = try XCTUnwrap(rest("addToDulcetWishlist", params: replayParams)["dulcetWishMutation"] as? [String: Any])
        XCTAssertEqual(replay["removed"] as? Bool, true)
        try waitForWish(title, count: 0)
        let library = try XCTUnwrap(rest("getDulcetLibrary", params: ["type": "song", "size": "100"])["dulcetLibrary"] as? [String: Any])
        let member = try XCTUnwrap((library["song"] as? [[String: Any]])?.first { $0["title"] as? String == title })
        let localId = try XCTUnwrap(member["id"] as? String)
        _ = try json(required("CAPTURE_UPLOAD_URL"), body: ["ack": ["scenario": "lost-add-receipt-replay", "replay": replay, "myLibraryItem": member]])
        print("DISCOVER_ACK lostReceiptReplayed=true removed=true myLibraryRetained=true localId=\(localId)")
        try capture("Wishlist")
        // Deliberate generation B remains independent of A's tombstone.
        try search(); activate(item("song", 1)); activate(app.buttons["discover.wish"].firstMatch)
        try waitForWish(title, count: 1)
        let secondScan = try scenario("scan-arrival"); try effect("scan-arrival", revision: secondScan, flag: "completed")
        wishlist(); activate(app.buttons["wishlist.refresh"])
        let arrivedRow = wishRow(title)
        XCTAssertTrue(arrivedRow.staticTexts["Arrived"].waitForExistence(timeout: 30))
        try capture("Arrived")
        activate(arrivedRow.buttons["wishlist.arrival"].firstMatch)
        XCTAssertTrue(app.buttons["dulcet.mini-player.play-pause"].waitForExistence(timeout: 30))
        assertPlaybackReference(localId)
        let current = try wishes().first { ($0["snapshot"] as? [String: Any])?["title"] as? String == title }
        XCTAssertEqual((current?["libraryItem"] as? [String: Any])?["id"] as? String, localId)
        let lateA = try XCTUnwrap(rest("addToDulcetWishlist", params: replayParams)["dulcetWishMutation"] as? [String: Any])
        XCTAssertEqual(lateA["removed"] as? Bool, true)
        let survivingB = try wishes().filter { ($0["snapshot"] as? [String: Any])?["title"] as? String == title }
        XCTAssertEqual(survivingB.count, 1)
        XCTAssertEqual(survivingB.first?["id"] as? String, current?["id"] as? String)
        _ = try json(required("CAPTURE_UPLOAD_URL"), body: ["ack": ["scenario": "old-A-after-B", "lateA": lateA, "survivingB": survivingB]])
        print("DISCOVER_ROUTE arrivalServerId=\(localId) playbackVisible=true lateAReplayed=true generationBRetained=true")
        wishlist()
        removeWish(title)
        try waitForWish(title, count: 0)
        let retained = try XCTUnwrap(rest("getDulcetLibrary", params: ["type": "song", "size": "100"])["dulcetLibrary"] as? [String: Any])
        XCTAssertTrue((retained["song"] as? [[String: Any]])?.contains { $0["id"] as? String == localId } == true, "Removing the arrived wish must retain its exact library member without another scan")
        _ = try json(required("CAPTURE_UPLOAD_URL"), body: ["ack": ["scenario": "fulfilled-wish-removed", "wishAbsent": true, "wishId": try XCTUnwrap(current?["id"] as? String), "retainedLibraryItem": localId]])
        try capture("After-Arrived-Remove")
    }

    func busyStaleAndNavidromeControl() throws {
        try launch()
        let stale = try scenario("stale-answer"); try search()
        try effect("stale-answer", revision: stale)
        // Freshness is the first row of a lazy scroll view. Read it before revealing the
        // named album farther down, which can remove the freshness row from accessibility.
        let age = app.staticTexts["discover.age"].firstMatch
        XCTAssertTrue(age.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertEqual(age.label, "Showing results from 2 hours ago")
        try capture("Search-Stale")
        XCTAssertTrue(item("album", 200).waitForExistence(timeout: 30))
        let busy = try scenario("rate-limit-120")
        app.terminate(); try launch(); try search()
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "Server is busy")).firstMatch.waitForExistence(timeout: 20))
        XCTAssertFalse(app.buttons["discover.retry"].firstMatch.isEnabled)
        XCTAssertTrue(item("album", 200).exists, "Cached last-good rows survive the 429")
        try capture("Search-Busy")
        try effect("rate-limit-120", revision: busy)
        _ = try scenario("normal")
        let baseline = try control("baseline")
        XCTAssertEqual(baseline["login"] as? Bool, true)
        XCTAssertGreaterThan(baseline["albums"] as? Int ?? 0, 0)
        _ = try json(required("CAPTURE_UPLOAD_URL"), body: ["ack": ["scenario": "navidrome-baseline", "baseline": baseline]])
        app.terminate(); namespace = UUID().uuidString
        try launch(server: required("NAVIDROME_URL"))
        select("search")
        XCTAssertFalse(app.buttons["Everywhere"].exists)
        select("library")
        XCTAssertFalse(app.descendants(matching: .any)["wishlist.destination"].exists)
        let requests = try control("requests?since=0")["requests"] as? [[String: Any]] ?? []
        let nav = requests.filter { $0["channel"] as? String == "navidrome" }
        XCTAssertTrue(nav.contains { $0["endpoint"] as? String == "getAlbumList2" })
        XCTAssertFalse(nav.contains { ($0["endpoint"] as? String ?? "").contains("Dulcet") })
        print("DISCOVER_NAVIDROME positiveBrowse=true featureCalls=0")
    }
    /// A saved server's row in the open Account form. The form draws lazily and a sheet can end
    /// above the Servers section, so the row may not exist until the form scrolls to it.
    private func savedServerRow(_ usernameKey: String) throws -> XCUIElement {
        let row = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND label CONTAINS %@", "dulcet.account.server.", try required(usernameKey))).firstMatch
#if os(iOS)
        let form = app.collectionViews["dulcet.account.settingsForm"].firstMatch
        XCTAssertTrue(form.waitForExistence(timeout: 15), "The Account form must be open")
        for _ in 0..<6 {
            if row.exists && row.isHittable { break }
            form.swipeUp()
        }
#endif
        return row
    }
    func accountSwitchAndIdentityReplacementFence() throws {
        try launch(); try search(); activate(item("song", 1)); _ = try scenario("offline")
        activate(app.buttons["discover.wish"].firstMatch)
        XCTAssertTrue(app.staticTexts["Not synced yet"].waitForExistence(timeout: 15))
        app.terminate(); _ = try scenario("normal")
        // The same durable account fixture retains A while B is added through real composition.
        try launch(other: true)
#if os(iOS)
        if UIDevice.current.userInterfaceIdiom == .phone {
            XCTAssertTrue(app.buttons["dulcet.account.open"].waitForExistence(timeout: 30), "Connection must remain reachable from the five-tab root")
        }
#endif
        wishlist()
        XCTAssertTrue(app.staticTexts["Other owner only"].waitForExistence(timeout: 30))
        XCTAssertFalse(app.staticTexts["Fixture Song 01"].exists)
        XCTAssertFalse(try wishes(other: true).contains { ($0["snapshot"] as? [String: Any])?["title"] as? String == "Fixture Song 01" })
#if os(iOS)
        if UIDevice.current.userInterfaceIdiom == .phone {
            // A pushed page has no Account button of its own: Account opens from a tab's root, so
            // the root must remain reachable here, and select("settings") below opens it from there.
            let root = app.buttons["dulcet.tab.listenNow"].firstMatch
            XCTAssertTrue(root.waitForExistence(timeout: 30) && root.isHittable, "Connection must remain reachable from the pushed Wishlist page")
        }
#endif
        select("settings")
        let savedA = try savedServerRow("USERNAME")
        XCTAssertTrue(savedA.waitForExistence(timeout: 15))
        selectSavedServer(savedA)
        wishlist()
        XCTAssertTrue(app.staticTexts["Fixture Song 01"].waitForExistence(timeout: 30))
        XCTAssertFalse(app.staticTexts["Other owner only"].exists)
        select("settings")
        let savedB = try savedServerRow("OTHER_USERNAME")
        selectSavedServer(savedB); wishlist()
        XCTAssertTrue(app.staticTexts["Other owner only"].waitForExistence(timeout: 30))
        select("settings")
        _ = try scenario("identity-replacement")
        _ = try savedServerRow("USERNAME")
        activate(savedA)
        let consent = app.buttons["dulcet.account.confirm-replacement"].firstMatch
        XCTAssertTrue(consent.waitForExistence(timeout: 30), "Replacement requires consent")
        let cancel = app.buttons["dulcet.account.cancel-replacement"].firstMatch
        XCTAssertTrue(cancel.waitForExistence(timeout: 10), "Consent must offer VoiceOver an explicit Cancel button")
        XCTAssertEqual(cancel.label, "Cancel")
        XCTAssertTrue(cancel.isHittable)
        activate(cancel)
        let dismissed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: consent)
        XCTAssertEqual(XCTWaiter.wait(for: [dismissed], timeout: 10), .completed)
        wishlist(); XCTAssertFalse(app.staticTexts["Fixture Song 01"].exists)
        print("DISCOVER_ACCOUNT savedAccountSwitch=true otherOwnerSentinel=true replacementConsentCancelled=true oldWishAbsent=true")
    }

    func accessibilityVariants() throws {
        for variant in ["light", "dark", "largest"] {
            app.terminate(); _ = try control("reset", [:]); namespace = UUID().uuidString
            try launch(variant: variant); try search()
            XCTAssertTrue(item("artist", 100).waitForExistence(timeout: 30))
            try capture("Search-" + variant)
            activate(item("artist", 100))
            XCTAssertTrue(app.staticTexts["discover.artist.title"].waitForExistence(timeout: 30))
            try capture("Artist-" + variant)
            activate(item("album", 200))
            let wish = app.buttons["discover.wish"].firstMatch
            reveal(wish)
            XCTAssertTrue(wish.waitForExistence(timeout: 30)); XCTAssertTrue(wish.isHittable)
            XCTAssertFalse(wish.label.isEmpty)
            if variant == "largest" {
                let edition = app.descendants(matching: .any)["discover.edition"].firstMatch
                reveal(edition, inViewport: true); XCTAssertTrue(edition.isHittable); activate(edition)
                let later = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Feb\u{00A0}1,\u{00A0}2026")).firstMatch
                XCTAssertTrue(later.waitForExistence(timeout: 10)); activate(later)
                let selectedEdition = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value == %@", "Feb\u{00A0}1,\u{00A0}2026 · 12 songs"), object: edition)
                let editionResult = XCTWaiter.wait(for: [selectedEdition], timeout: 30)
                if editionResult != .completed {
                    let hierarchy = XCTAttachment(string: app.debugDescription)
                    hierarchy.name = "edition-timeout-hierarchy"; hierarchy.lifetime = .keepAlways; add(hierarchy)
                    let screen = XCTAttachment(screenshot: app.screenshot())
                    screen.name = "edition-timeout-screen"; screen.lifetime = .keepAlways; add(screen)
                    if let snapshot = try? app.snapshot() {
                        var lines: [String] = []
                        func visit(_ node: XCUIElementSnapshot, _ path: String) {
                            lines.append("\(path) type=\(node.elementType.rawValue) id=\(node.identifier.debugDescription) label=\(node.label.debugDescription) value=\(String(describing: node.value)) frame=\(node.frame) children=\(node.children.count)")
                            for (i, child) in node.children.enumerated() { visit(child, path + "/\(i)") }
                        }
                        visit(snapshot, "root")
                        let attachment = XCTAttachment(string: lines.joined(separator: "\n"))
                        attachment.name = "edition-timeout-snapshot"; attachment.lifetime = .keepAlways; add(attachment)
                        print("EDITION SNAPSHOT " + lines.joined(separator: "\n"))
                    }
                }
                XCTAssertEqual(editionResult, .completed,
                               "The accessible edition menu must describe the selected release with its date and track count")
                print("DISCOVER_LARGEST_EDITION selected=true frame=\(edition.frame)")
                reveal(wish)
            }
            try capture("Album-" + variant)
            _ = try scenario("offline"); activate(wish)
            XCTAssertTrue(app.staticTexts["Not synced yet"].waitForExistence(timeout: 15))
            try capture("Pending-" + variant)
#if os(iOS)
            if variant == "largest" {
                select("library")
                let refreshError = app.staticTexts["Couldn’t Refresh"].firstMatch
                let errorShown = refreshError.waitForExistence(timeout: 15)
                print("DISCOVER_LIBRARY_ERROR_CAPTURE largest=true refreshError=\(errorShown)")
                try capture("Library-offline-largest")
            }
#endif
            wishlist()
            XCTAssertTrue(app.staticTexts["Not synced yet"].waitForExistence(timeout: 15))
            try capture("Wishlist-" + variant)
            _ = try scenario("normal")
        }
    }

}
private final class ResponseBox: @unchecked Sendable { var data: Data?; var ok = false }
#if os(iOS)
@MainActor final class DulcetDiscoverWishlistUITests: DulcetDiscoverWishlistProof {
    func testDiscoverShelvesPaintOnFirstCaptureAfterRelaunch() throws { try shelvesPaintOnFirstCaptureAfterRelaunch() }
    func testIPhoneDiscoverShelvesLargestTextPagesAndSources() throws { try shelvesMixedPagesPlaylistAndWishes(largest: true) }
    func testDiscoverShelvesEmptyCachedFailureAndNavidrome() throws { try shelvesEmptyFailureAndNavidrome() }
    func testEverywhereQueryPagesAndHeldRouting() throws { try everywherePagesAndHeldRouting() }
    func testOfflineWishRelaunchRemoveAndScanArrival() throws { try offlineWishRelaunchRemoveAndScanArrival() }
    func testBusyStaleAndNavidromeControl() throws { try busyStaleAndNavidromeControl() }
    func testAccountSwitchAndIdentityReplacementFence() throws { try accountSwitchAndIdentityReplacementFence() }
    func testIPhoneLargestTextAndVoiceOverLabels() throws { try accessibilityVariants() }
}
@MainActor final class DulcetDiscoverWishlistIPadUITests: DulcetDiscoverWishlistProof {
    func testDiscoverShelvesEmptyCachedFailureAndNavidrome() throws { try shelvesEmptyFailureAndNavidrome() }
    /// The simulator keeps a resized window for the next launch and the next test. A test that resizes it
    /// calls this once its app is open: the test then starts full size, and puts that back however it ends.
    private func useFullWindow() {
        continueAfterFailure = false
        XCUIDevice.shared.orientation = .landscapeLeft
        app.launch()
        resizesWindow = true
        widenWindow()
    }
    private var resizesWindow = false
    override func putWindowBack() {
        guard resizesWindow else { return }
        if app.state != .runningForeground { app.activate() }
        widenWindow()
        XCUIDevice.shared.orientation = .portrait
    }
    /// Drags the bottom right corner to the screen's. The window grows evenly around its middle, so one
    /// corner is enough. A window that is narrow in landscape looks full in portrait: turn first.
    private func widenWindow() {
        XCUIDevice.shared.orientation = .landscapeLeft
        // SpringBoard reports the screen upright whichever way the device is turned.
        let upright = XCUIApplication(bundleIdentifier: "com.apple.springboard").frame.size
        let screen = CGSize(width: max(upright.width, upright.height), height: min(upright.width, upright.height))
        let window = app.windows.firstMatch
        let turned = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            window.exists && window.frame.width > 0 && abs(window.frame.height - screen.height) <= 2
        }, object: window)
        _ = XCTWaiter.wait(for: [turned], timeout: 15)
        for _ in 0..<3 where window.frame.width < screen.width - 2 {
            let frame = window.frame
            let origin = window.coordinate(withNormalizedOffset: .zero)
            origin.withOffset(CGVector(dx: frame.width - 4, dy: frame.height - 4))
                .press(forDuration: 0.1, thenDragTo: origin.withOffset(CGVector(dx: screen.width - 2 - frame.minX, dy: screen.height - 4 - frame.minY)))
            let widened = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in window.frame.width >= screen.width - 2 }, object: window)
            _ = XCTWaiter.wait(for: [widened], timeout: 5)
        }
        XCTAssertGreaterThanOrEqual(window.frame.width, screen.width - 2, "The window must fill the screen again")
        print("DISCOVER_FULL_WINDOW window=\(window.frame)")
    }
    func testIPadDiscoverShelvesSidebarCompactResizeAndBack() throws {
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .pad)
        useFullWindow()
        try shelvesMixedPagesPlaylistAndWishes()
        let id = "00000258-1111-4111-8111-111111111111"
        let window = app.windows.firstMatch
        let original = window.frame
        let corner = window.coordinate(withNormalizedOffset: CGVector(dx: 1, dy: 1)).withOffset(CGVector(dx: -4, dy: -4))
        corner.press(forDuration: 0.1, thenDragTo: window.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: 590, dy: original.height - 20)))
        let compact = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            window.frame.width > 0 && window.frame.width <= 600 && self.app.tabBars.firstMatch.exists
        }, object: window)
        XCTAssertEqual(XCTWaiter.wait(for: [compact], timeout: 30), .completed)
        _ = shelfReveal("discover.playlist." + id + ".entry.24")
        try capture("Shelves-iPad-Compact-Playlist")
        let back = app.navigationBars.buttons.matching(NSPredicate(format: "label == %@ OR label == %@", "Public playlists", "Back")).firstMatch
        XCTAssertTrue(back.isHittable); activate(back)
        XCTAssertTrue(app.textFields["discover.playlists.query"].waitForExistence(timeout: 30))
        try capture("Shelves-iPad-Compact-Back")
        XCUIDevice.shared.orientation = .portrait
    }
    /// Drags the bottom right corner in, so the app gets the compact tab bar.
    private func narrowWindow() {
        let window = app.windows.firstMatch
        let frame = window.frame
        guard frame.width > 600 else { return }
        let origin = window.coordinate(withNormalizedOffset: .zero)
        origin.withOffset(CGVector(dx: frame.width - 4, dy: frame.height - 4))
            .press(forDuration: 0.1, thenDragTo: origin.withOffset(CGVector(dx: 590, dy: frame.height - 20)))
        let narrow = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            window.frame.width > 0 && window.frame.width <= 600
        }, object: window)
        XCTAssertEqual(XCTWaiter.wait(for: [narrow], timeout: 30), .completed, "The window must be narrow here")
    }
    /// Checks an open page narrow, wide, narrow again and, when asked, turned both ways while wide. Every loss is
    /// noted and the tour goes on, so that one run tells which pages are lost and which way.
    private func holds(_ name: String, turning: Bool = false, _ shows: @escaping () -> Bool) throws {
        func check(_ size: String) throws {
            let kept = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in shows() }, object: nil)
            let ok = XCTWaiter.wait(for: [kept], timeout: size == "opened" ? 30 : 10) == .completed
            print("DISCOVER_HOLD page=\(name) size=\(size) window=\(app.windows.firstMatch.frame.size) kept=\(ok)")
            if !ok || size == "wide" || size == "narrow-again" { try capture("Hold-\(name)-\(size)" + (ok ? "" : "-LOST")) }
            if !ok { lost.append(name + " " + size) }
        }
        narrowWindow(); try check("opened")
        widenWindow(); try check("wide")
        if turning {
            XCUIDevice.shared.orientation = .portrait; try check("upright")
            XCUIDevice.shared.orientation = .landscapeLeft; try check("turned-back")
        }
        narrowWindow(); try check("narrow-again")
    }
    private var lost: [String] = []
    private func showsText(_ identifier: String, _ label: String) -> Bool {
        let text = app.staticTexts[identifier].firstMatch
        return text.exists && text.label == label && text.isHittable
    }
    private func showsResults(_ query: String, scope: String = "Everywhere") -> Bool {
        let chosen = app.buttons[scope].firstMatch
        let field = dulcetSearchField(in: app, identifier: "discover.query")
        return chosen.exists && chosen.isSelected && field.exists && field.value as? String == query
    }
    private func firstSongId() throws -> String {
        let list = try XCTUnwrap(rest("getAlbumList2", params: ["type": "alphabeticalByName", "size": "100"])["albumList2"] as? [String: Any])
        let album = try XCTUnwrap((list["album"] as? [[String: Any]])?.first { $0["name"] as? String == "Fixture Album 00" }?["id"] as? String)
        let songs = try XCTUnwrap((rest("getAlbum", params: ["id": album])["album"] as? [String: Any])?["song"] as? [[String: Any]])
        return try XCTUnwrap(songs.first?["id"] as? String)
    }
    private func goBack() {
        let back = app.navigationBars.buttons["BackButton"].firstMatch
        XCTAssertTrue(back.waitForExistence(timeout: 10) && back.isHittable); activate(back)
    }
    // SWEEP-TEMP
    private func cpuSeconds() -> Double {
        guard let pid = app.value(forKey: "processID") as? Int32 ?? (app.value(forKey: "processID") as? NSNumber)?.int32Value else { return -1 }
        typealias F = @convention(c) (Int32, Int32, UnsafeMutableRawPointer) -> Int32
        guard let s = dlsym(UnsafeMutableRawPointer(bitPattern: -2), "proc_pid_rusage") else { return -1 }
        var buf = [UInt64](repeating: 0, count: 64)
        let rc = buf.withUnsafeMutableBytes { unsafeBitCast(s, to: F.self)(pid, 0, $0.baseAddress!) }
        guard rc == 0 else { return -1 }
        var tb = mach_timebase_info_data_t(); mach_timebase_info(&tb)
        return Double(buf[2] + buf[3]) * Double(tb.numer) / Double(tb.denom) / 1e9
    }
    private func rest(_ seconds: Double) -> Double {
        let a = cpuSeconds(); Thread.sleep(forTimeInterval: seconds); let b = cpuSeconds()
        return a < 0 || b < 0 ? -1 : (b - a) / seconds * 100
    }
    func testSweepStandard() throws { try sweep("light") }
    func testSweepLargest() throws { try sweep("largest") }
    private func sweep(_ size: String) throws {
        useFullWindow()
        try launch(variant: size, navigationReceipts: false)
        continueAfterFailure = true
        var loops: [String] = []
        func measure(_ page: String) {
            for width in ["narrow", "wide", "narrow-again"] {
                if width == "wide" { widenWindow() } else { narrowWindow() }
                Thread.sleep(forTimeInterval: 2)
                var values = [rest(2)]; var moved = 0; var last = app.windows.firstMatch.screenshot().pngRepresentation
                for dy in [90.0, 400, -250, 130, 60] {
                    drag(dy); Thread.sleep(forTimeInterval: 1.5)
                    var c = rest(2); if c > 60 { c = rest(4) }
                    values.append(c)
                    let now = app.windows.firstMatch.screenshot().pngRepresentation; if now != last { moved += 1 }; last = now
                }
                let bad = values.contains { $0 > 60 || $0 < 0 }
                print("SWEEP \(size) \(page) \(width) w=\(Int(app.windows.firstMatch.frame.width)) moved=\(moved)/5 max=\(Int(values.max() ?? -1))% \(bad ? "LOOP" : "rest") \(values.map { Int($0) })")
                if bad { loops.append(page + " " + width) }
                try? capture("Sweep-\(size)-\(page)-\(width)")
            }
        }
        narrowWindow(); try search(); measure("Everywhere-results")
        try search(); activate(item("album", 200)); XCTAssertTrue(app.staticTexts["discover.album.title"].waitForExistence(timeout: 30))
        measure("Everywhere-album")
        narrowWindow(); wishlist(); measure("Wishlist")
        XCTAssertEqual(loops, [])
    }
    private func drag(_ dy: Double) {
        let w = app.windows.firstMatch, f = w.frame
        let from = w.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: f.width * 0.6, dy: f.height * (dy > 0 ? 0.75 : 0.35)))
        from.press(forDuration: 0.02, thenDragTo: from.withOffset(CGVector(dx: 0, dy: -dy)), withVelocity: .default, thenHoldForDuration: 0.1)
    }
    func testIPadSearchAndLibraryPagesSurviveNarrowWideAndTurning() throws {
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .pad)
        useFullWindow()
        try prepareOnce()
        _ = try rest("createPlaylist", params: ["name": "Window Playlist", "songId": firstSongId()])
        try launch(navigationReceipts: true)

        // Search: the scope, the text and a page two levels deep.
        narrowWindow(); try search()
        _ = item("album", 200)
        try holds("Search-results") { self.showsResults("Fixture") }
        activate(item("artist", 100))
        XCTAssertTrue(app.staticTexts["discover.artist.title"].waitForExistence(timeout: 30))
        activate(item("album", 200))
        try holds("Search-artist-album", turning: true) { self.showsText("discover.album.title", "Fixture Album 00") }
        if app.staticTexts["discover.album.title"].exists {
            goBack(); XCTAssertTrue(app.staticTexts["discover.artist.title"].waitForExistence(timeout: 15))
            goBack(); XCTAssertTrue(item("album", 200).waitForExistence(timeout: 15))
        } else { try search() }
        XCTAssertTrue(showsResults("Fixture"), "Back must return to the same results")

        // Everywhere's album opened from the server: a library page on Search's own stack.
        activate(item("album", 200))
        activate(app.buttons["discover.wish"].firstMatch); try waitForWish("Fixture Album 00", count: 1)
        let open = app.buttons["discover.openLibrary"].firstMatch
        XCTAssertTrue(open.waitForExistence(timeout: 30)); reveal(open, inViewport: true); activate(open)
        try holds("Search-server-album") { self.showsText("dulcet.album.title", "Fixture Album 00") }

        // The other scope, with text typed and not submitted.
        goBack(); goBack()
        activate(app.buttons["Your server"].firstMatch)
        let field = dulcetSearchField(in: app)
        XCTAssertTrue(field.waitForExistence(timeout: 10)); activate(field)
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 7) + "Fixt")
        // The keyboard covers the corner that resizes the window.
        let hide = app.keyboards.buttons["Hide keyboard"].firstMatch
        if hide.waitForExistence(timeout: 5) { activate(hide); _ = app.keyboards.firstMatch.waitForNonExistence(timeout: 10) }
        try holds("Search-typed") { self.showsResults("Fixt", scope: "Your server") }

        // Library, two levels deep: Wishlist, and an album opened from it.
        wishlist(); activate(wishRow("Fixture Album 00").buttons["wishlist.metadata"].firstMatch)
        try holds("Library-wishlist-album", turning: true) { self.showsText("discover.album.title", "Fixture Album 00") }
        goBack(); XCTAssertTrue(app.buttons["wishlist.refresh"].firstMatch.waitForExistence(timeout: 15), "Back must return to Wishlist")

        // A playlist from Library's own rows.
        select("library")
        let playlists = app.descendants(matching: .any)["dulcet.myLibrary.section.playlists"].firstMatch
        if !playlists.waitForExistence(timeout: 5) { select("library") }
        XCTAssertTrue(playlists.waitForExistence(timeout: 15)); reveal(playlists, inViewport: true); activate(playlists)
        let playlist = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Window Playlist")).firstMatch
        XCTAssertTrue(playlist.waitForExistence(timeout: 15)); activate(playlist)
        try holds("Library-playlist") { self.app.buttons["dulcet.playlist.play"].firstMatch.isHittable && self.app.staticTexts["Window Playlist"].firstMatch.exists }

        XCTAssertEqual(lost, [], "Every open page, scope and typed text must survive the window's sizes")
    }
    func testIPadNewHomeAndSheetsSurviveNarrowWideAndTurning() throws {
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .pad)
        useFullWindow()
        try prepareOnce()
        // Home draws only what the account has played.
        _ = try rest("scrobble", params: ["id": firstSongId(), "submission": "true"])
        try launch(navigationReceipts: true)

        select("browse")
        let card = app.buttons["dulcet.new.card.0"].firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 30)); activate(card)
        let title = app.staticTexts["dulcet.album.title"].firstMatch
        XCTAssertTrue(title.waitForExistence(timeout: 30))
        let newTitle = title.label
        try holds("New-album", turning: true) { self.showsText("dulcet.album.title", newTitle) }
        activate(app.buttons["Fixture Artist"].firstMatch)
        try holds("New-album-artist") { self.showsText("dulcet.artist.title", "Fixture Artist") }
        goBack(); XCTAssertTrue(title.waitForExistence(timeout: 15), "Back must return to the album")
        activate(app.buttons["dulcet.album.play"].firstMatch)
        let player = app.buttons["dulcet.mini-player.open"].firstMatch
        XCTAssertTrue(player.waitForExistence(timeout: 30))
        select("listenNow")
        let played = app.buttons["dulcet.library.album"].firstMatch
        XCTAssertTrue(played.waitForExistence(timeout: 45)); activate(played)
        XCTAssertTrue(title.waitForExistence(timeout: 30))
        let homeTitle = title.label
        try holds("Home-album") { self.showsText("dulcet.album.title", homeTitle) }

        // The two sheets.
        activate(player)
        try holds("Now-Playing") { self.app.buttons["dulcet.now-playing.play-pause"].firstMatch.isHittable }
        app.swipeDown(velocity: .fast)
        if app.buttons["dulcet.now-playing.play-pause"].firstMatch.waitForExistence(timeout: 2), app.buttons["dulcet.now-playing.play-pause"].firstMatch.isHittable { app.swipeDown(velocity: .fast) }
        select("settings")
        try holds("Account") { self.app.buttons["dulcet.account.close"].firstMatch.isHittable }

        XCTAssertEqual(lost, [], "Every open page and sheet must survive the window's sizes")
    }
    /// At the largest text a narrow window keeps Search's field in the page, so each change of width
    /// builds Search anew.
    func testIPadSearchAtTheLargestTextSurvivesNarrowWideAndTurning() throws {
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .pad)
        useFullWindow()
        try launch(variant: "largest", navigationReceipts: true)
        narrowWindow(); try search()
        try holds("Search-results-largest") { self.showsResults("Fixture") }
        if lost.contains(where: { $0.hasPrefix("Search-results") }) { try search() }
        activate(item("album", 200))
        try holds("Search-album-largest", turning: true) { self.showsText("discover.album.title", "Fixture Album 00") }
        XCTAssertEqual(lost, [], "The scope, the typed text and the open page must survive the window's sizes")
    }
    func testEverywhereQueryPagesAndHeldRouting() throws { try everywherePagesAndHeldRouting() }
    func testOfflineWishRelaunchRemoveAndScanArrival() throws { try offlineWishRelaunchRemoveAndScanArrival() }
    func testBusyStaleAndNavidromeControl() throws { try busyStaleAndNavidromeControl() }
    func testAccountSwitchAndIdentityReplacementFence() throws { try accountSwitchAndIdentityReplacementFence() }
    func testIPadSidebarSelectionSurvivesWishlistDetailAndResize() throws {
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .pad)
        useFullWindow()
        try launch(navigationReceipts: true); try search(); activate(item("album", 200))
        _ = try scenario("offline")
        activate(app.buttons["discover.wish"].firstMatch)
        XCTAssertTrue(app.staticTexts["Not synced yet"].waitForExistence(timeout: 15))
        wishlist()
        // The wish must stay removable when the server's features can't be read again. Coming back to
        // the app makes it reconnect, which forgets the features and pings first. With that ping
        // unanswered, the read that Refresh starts can only fail.
        XCUIDevice.shared.press(.home)
        XCTAssertTrue(app.wait(for: .runningBackground, timeout: 30) || app.state == .runningBackgroundSuspended)
        let away = try scenario("offline")
        app.activate()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30))
        try effect("offline", revision: away, endpoint: "ping", timeout: 60)
        activate(app.buttons["wishlist.refresh"].firstMatch)
        let sidebar = app.descendants(matching: .any)["wishlist.destination"].firstMatch
        let detail = app.buttons["wishlist.refresh"].firstMatch
        if sidebar.exists, sidebar.isSelected {
            // Older split-view shells put Wishlist directly in the sidebar.
            XCTAssertTrue(sidebar.frame.maxX <= detail.frame.minX)
        } else {
            // Native adaptable tabs retain Library while its Wishlist page is pushed.
            XCTAssertTrue(libraryIsSelected(), "Wishlist must retain the selected native Library destination")
            XCTAssertTrue(app.navigationBars["Wishlist"].firstMatch.exists,
                          "The Library stack must present the Wishlist page")
        }
        XCTAssertTrue(detail.isHittable, "The regular Wishlist must keep Refresh reachable")
        let row = wishRow("Fixture Album 00")
        XCTAssertTrue(row.staticTexts["Not synced yet"].exists)
        try capture("iPad-Regular-Wishlist")
        let pendingKey = row.identifier
        activate(row.buttons["wishlist.metadata"].firstMatch)
        let album = app.staticTexts["discover.album.title"].firstMatch
        XCTAssertTrue(album.waitForExistence(timeout: 30))
        XCTAssertTrue(sidebar.exists && sidebar.isSelected || libraryIsSelected(),
                      "A Wishlist metadata page keeps its native destination selected")
        let window = app.windows.firstMatch
        let original = window.frame
        XCTAssertGreaterThan(original.width, 600, "The window must be wide here, or resizing it proves nothing")
        // Drag the native iPad window corner; a width assertion prevents rotation alone
        // from masquerading as a compact-window proof.
        let corner = window.coordinate(withNormalizedOffset: CGVector(dx: 1, dy: 1)).withOffset(CGVector(dx: -4, dy: -4))
        corner.press(forDuration: 0.1, thenDragTo: window.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: 590, dy: original.height - 20)))
        let compactWindow = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            let frame = window.frame
            return frame.width > 0 && frame.width <= 600 && frame.height > 0
        }, object: window)
        XCTAssertEqual(XCTWaiter.wait(for: [compactWindow], timeout: 30), .completed,
                       "Native compact-window resize must finish before checking retained content")
        XCTAssertLessThanOrEqual(window.frame.width, 600, "Native compact-window resize must occur")
        let compactShell = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            self.app.tabBars.firstMatch.exists
        }, object: app)
        let shellResult = XCTWaiter.wait(for: [compactShell], timeout: 30)
        print("DISCOVER_COMPACT_SHELL window=\(window.frame) tabs=\(app.tabBars.firstMatch.exists) markers=\(app.staticTexts["dulcet.debug.ui-markers"].firstMatch.label)")
        XCTAssertEqual(shellResult, .completed, "The resized window must finish presenting its compact tab shell: " + app.debugDescription)
        // The compact shell creates a new detail model, whose cached read completes
        // asynchronously. A tab bar alone does not mean the album has finished loading.
        XCTAssertTrue(album.waitForExistence(timeout: 30),
                      "The retained album route must finish loading after the compact shell appears: " + app.debugDescription)
        XCTAssertEqual(album.label, "Fixture Album 00")
        try capture("iPad-Compact-Album")
        let back = app.navigationBars.buttons.matching(NSPredicate(format: "label == %@ OR label == %@", "Wishlist", "Back")).firstMatch
        XCTAssertTrue(back.isHittable); activate(back)
        let retained = wishRow("Fixture Album 00")
        XCTAssertTrue(retained.staticTexts["Not synced yet"].waitForExistence(timeout: 15))
        XCTAssertEqual(retained.identifier, pendingKey, "The same account's durable pending intent survives resize and Back")
        try capture("iPad-Compact-Wishlist")
        _ = try scenario("normal")
        // Not turned first: the simulator keeps a size for each orientation, and upright it may be a wide one.
        try accessibilityVariants()
        XCTAssertLessThanOrEqual(window.frame.width, 600, "The text sizes are for the narrow window")
    }
}
#endif


// BEGIN_REMOVE_INPUT_PROOF
/// Parses the fixture's monotonic handler and passive window-touch receipts.
/// A normally ended touch without a handler remains a proof failure, never a retry.
enum DulcetRemoveInputProof {
    private static func records(_ text: String) -> [[Substring]] {
        text.split(separator: " ").map { $0.split(separator: "|", omittingEmptySubsequences: false) }
    }
    static func sequence(_ text: String) -> Int {
        records(text).compactMap { fields in
            fields.count > 1 && ["NAV", "DETAIL", "INPUT"].contains(String(fields[0])) ? Int(fields[1]) : nil
        }.max() ?? 0
    }
    static func observedCompletedContact(_ text: String) -> Bool {
        let events = records(text).filter { $0.count >= 4 && $0[0] == "INPUT" }
        let began = Set(events.filter { $0[3] == "phase=began" }.map { String($0[2]) })
        return events.contains { fields in
            fields[3] == "phase=ended" && began.contains(String(fields[2]))
                && fields[2].hasPrefix("touch=") && (Int(fields[2].dropFirst(6)) ?? -1) > 0
        }
    }
    static func received(_ text: String, key: String, after baseline: Int) -> Bool {
        records(text).contains { fields in
            fields.count >= 4 && fields[0] == "DETAIL" && (Int(fields[1]) ?? -1) > baseline
                && fields[2] == "wishlist.remove" && fields.dropFirst(3).joined(separator: "|") == "key=" + key
        }
    }
    static func recovery(_ text: String, after baseline: Int) -> String? {
        let events = records(text).filter { $0.count >= 4 && $0[0] == "INPUT" && (Int($0[1]) ?? -1) > baseline }
        if events.isEmpty { return "no-touch" }
        guard events.allSatisfy({ $0[3] == "phase=began" || $0[3] == "phase=cancelled" }) else { return nil }
        let began = Set(events.filter { $0[3] == "phase=began" }.map { String($0[2]) })
        let cancelled = Set(events.filter { $0[3] == "phase=cancelled" }.map { String($0[2]) })
        return !began.isEmpty && began == cancelled ? "cancelled-touch" : nil
    }
}
// END_REMOVE_INPUT_PROOF
