import Foundation
import XCTest

struct WindowWidthSettlementTimeout: Error, CustomStringConvertible {
    let previousWidth: CGFloat?
    let latestWidth: CGFloat?
    let elapsed: TimeInterval
    let expectedClass: String?

    var description: String {
        "The app window width must settle; previous-width=\(String(describing: previousWidth))"
            + " latest-width=\(String(describing: latestWidth)) expected-class=\(expectedClass ?? "any")"
            + " elapsed=\(elapsed) seconds"
    }
}

func waitForSettledWindowWidth(
    timeout: TimeInterval,
    expecting expectedClass: String? = nil, matching expectation: (CGFloat) -> Bool = { _ in true },
    readFrame: () -> CGRect?,
    now: () -> TimeInterval,
    pause: (TimeInterval) -> Void
) throws -> CGFloat {
    let started = now()
    var previousFrame: CGRect?
    var latestFrame: CGRect?
    func usable(_ frame: CGRect) -> Bool {
        frame.origin.x.isFinite && frame.origin.y.isFinite
            && frame.width.isFinite && frame.height.isFinite
            && frame.width > 0 && frame.height > 0
    }
    while now() - started < timeout {
        previousFrame = latestFrame
        latestFrame = readFrame()
        let elapsed = now() - started
        guard elapsed < timeout else { break }
        // Accept two finite, nonempty snapshots at least 250 ms apart only when their widths agree and satisfy the expectation.
        if let previousFrame, let latestFrame, usable(previousFrame), usable(latestFrame),
           previousFrame.width == latestFrame.width, expectation(latestFrame.width) {
            return latestFrame.width
        }
        pause(min(0.25, timeout - elapsed))
    }
    throw WindowWidthSettlementTimeout(
        previousWidth: previousFrame?.width, latestWidth: latestFrame?.width,
        elapsed: now() - started, expectedClass: expectedClass
    )
}

@MainActor
func settledWindowWidth(
    _ window: XCUIElement, timeout: TimeInterval = 60,
    expecting expectedClass: String? = nil, matching expectation: (CGFloat) -> Bool = { _ in true },
    file: StaticString = #filePath, line: UInt = #line
) -> CGFloat? {
    do {
        return try waitForSettledWindowWidth(
            timeout: timeout, expecting: expectedClass, matching: expectation,
            readFrame: { (try? window.snapshot())?.frame },
            now: { ProcessInfo.processInfo.systemUptime },
            pause: { Thread.sleep(forTimeInterval: $0) }
        )
    } catch {
        XCTFail(String(describing: error), file: file, line: line)
        return nil
    }
}


/// A native search field can start as a toolbar button on iPad. Enter through that
/// button before waiting for the editable field; legacy shells already expose theirs.
@MainActor
func dulcetSearchField(in app: XCUIApplication, identifier: String = "dulcet.search.field") -> XCUIElement {
    let field = app.descendants(matching: .any).matching(NSPredicate(
        format: "identifier == %@ OR elementType == %d", identifier, XCUIElement.ElementType.searchField.rawValue
    )).firstMatch
#if os(iOS)
    if !field.exists {
        let search = app.navigationBars.buttons["Search"].firstMatch
        if search.waitForExistence(timeout: 5), search.isHittable { search.tap() }
    }
#endif
    return field
}

/// Top Result and the ranked rows share one set of search identities. The card's Play is separate.
@MainActor
func dulcetSearchResults(in app: XCUIApplication) -> XCUIElementQuery {
    app.buttons.matching(NSPredicate(
        format: "identifier == %@ OR identifier BEGINSWITH %@",
        "dulcet.search.topResult", "dulcet.search.result."
    ))
}
