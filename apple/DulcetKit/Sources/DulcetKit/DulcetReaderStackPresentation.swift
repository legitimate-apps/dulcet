/// SwiftUI's displayed path can reset while a split column changes its root. Keep that
/// acknowledgement separate from the store's requested path, then reapply an unpresented
/// request on the next UI turn. A request gets one replay; real Back never gets one.
struct DulcetReaderStackPresentation<Route: Hashable, Context: Hashable> {
    struct Request: Hashable {
        var context: Context
        var path: [Route]
    }
    private(set) var request: Request?
    private(set) var path: [Route] = []
    private(set) var pendingReplay: Request?
    private var replayed = false
    private(set) var presentedRoutes: Set<Route> = []

    /// `showsAnyContextAtOnce`: the Mac's stack stays in place while its sidebar changes, and nothing
    /// there resets it, so a row's pages are drawn with its first page, not pushed after it.
    func displayedPath(for updated: Request, showsAnyContextAtOnce: Bool = false) -> [Route] {
        if request == updated { return path }
        if showsAnyContextAtOnce { return updated.path }
        // A push changes the requested path before onChange records that request. Keep the
        // new path visible in the existing stack, rather than rendering an empty root first.
        // A different account/destination still waits for its own registration and replay.
        return request?.context == updated.context ? updated.path : []
    }

    mutating func request(_ updated: Request) {
        guard request != updated else { return }
        // A retained parent need not appear again after Back, and a native link can
        // appear before this request is acknowledged. Keep those actual appearances
        // while the page remains in this stack, never across an account/destination.
        if request?.context == updated.context {
            presentedRoutes.formIntersection(updated.path)
        } else {
            presentedRoutes = []
        }
        request = updated
        path = updated.path
        pendingReplay = nil
        replayed = false
    }

    mutating func appeared(_ route: Route) { presentedRoutes.insert(route) }

    /// Returns true only for a pop from a page this presentation has displayed.
    mutating func wrote(_ updated: [Route]) -> Bool {
        path = updated
        guard let request, updated.count < request.path.count,
              Array(request.path.prefix(updated.count)) == updated else { return false }
        if request.path.last.map(presentedRoutes.contains) == true { return true }
        if !replayed { pendingReplay = request }
        return false
    }

    mutating func replay(_ expected: Request) {
        guard request == expected, pendingReplay == expected else { return }
        path = expected.path
        pendingReplay = nil
        replayed = true
    }
}
