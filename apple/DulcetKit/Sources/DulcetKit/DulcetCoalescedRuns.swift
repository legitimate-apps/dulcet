import Foundation

/// Runs one piece of work per key, one run at a time, folding every request that arrives while
/// a run waits to start or is running into at most one more run. A run starts after `settle`, so
/// a burst of requests -- covers arriving together as a screen scrolls in -- shares one run.
/// Nobody waits for a run: a request returns at once.
@MainActor
public final class DulcetCoalescedRuns<Key: Hashable> {
    private let settle: Duration
    private var active: Set<Key> = []
    private var requestedAgain: Set<Key> = []
    /// Runs started, for tests and diagnostics.
    public private(set) var runsStarted = 0

    public init(settle: Duration) {
        self.settle = settle
    }

    public func request(_ key: Key, run: @escaping @MainActor (Key) async -> Void) {
        guard active.insert(key).inserted else {
            requestedAgain.insert(key)
            return
        }
        Task { @MainActor [weak self] in
            guard let self else { return }
            repeat {
                if settle > .zero { try? await Task.sleep(for: settle) }
                // Everything asked for before this point is read by the run below.
                requestedAgain.remove(key)
                runsStarted += 1
                await run(key)
            } while requestedAgain.contains(key)
            active.remove(key)
        }
    }
}
