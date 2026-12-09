import Foundation
import Testing
@testable import DulcetKit

// A cover arriving asks for an artwork cache trim. A screenful arriving together must share one
// trim, and covers arriving during a trim one more, never one each.

@Test @MainActor
func aBurstOfRequestsSharesOneRunAndRequestsDuringItOneMore() async throws {
    let runs = DulcetCoalescedRuns<String>(settle: .milliseconds(30))
    let probe = RunProbe()
    let work: @MainActor (String) async -> Void = { key in
        probe.started.append(key)
        if probe.holding { await withCheckedContinuation { probe.release = $0 } }
    }
    for _ in 0..<40 { runs.request("server", run: work) }
    #expect(probe.started.isEmpty, "a run waits for the burst to settle")
    try await waitFor { probe.release != nil }
    #expect(probe.started == ["server"], "forty requests in a burst share one run")

    // Requests while the run is under way fold into exactly one more.
    for _ in 0..<25 { runs.request("server", run: work) }
    probe.holding = false
    probe.release?.resume()
    try await waitFor { probe.started.count == 2 }
    try await Task.sleep(for: .milliseconds(150))
    #expect(probe.started == ["server", "server"])
    #expect(runs.runsStarted == 2)

    // Once idle, a new request runs again, and another key never waits on this one.
    runs.request("server", run: work)
    runs.request("other", run: work)
    try await waitFor { probe.started.count == 4 }
    #expect(Set(probe.started.suffix(2)) == ["server", "other"])
}

@MainActor
private final class RunProbe {
    var started: [String] = []
    var release: CheckedContinuation<Void, Never>?
    var holding = true
}

@MainActor
private func waitFor(_ condition: @MainActor () -> Bool) async throws {
    for _ in 0..<200 {
        if condition() { return }
        try await Task.sleep(for: .milliseconds(10))
    }
    Issue.record("condition never held")
}
