#if os(iOS) || os(macOS)
import Foundation
import StoreKit
import SwiftUI
import Testing
@testable import DulcetKit

/// The App Store's side, scripted. Each test sets what it answers next.
@MainActor
final class ScriptedSupportStorefront: DulcetSupportStorefront {
    static let ids = DulcetSupportProductIDs(bundleIdentifier: "com.example.player")
    static let choices = [
        DulcetSupportOffer(id: ids.monthly[0], name: "Small Monthly Support", price: "$0.99", period: "per month"),
        DulcetSupportOffer(id: ids.monthly[1], name: "Medium Monthly Support", price: "$4.99", period: "per month"),
        DulcetSupportOffer(id: ids.monthly[2], name: "Large Monthly Support", price: "$24.99", period: "per month"),
        DulcetSupportOffer(id: ids.tip, name: "One-Time Tip", price: "$4.99", period: nil),
    ]

    var listed: Result<[DulcetSupportOffer], DulcetSupportFailure> = .success(choices)
    var plan: DulcetSupportPlan?
    var refunded: Set<String> = []
    var answer: Result<DulcetSupportPurchase, DulcetSupportFailure> = .success(.cancelled)
    private(set) var finished: [String] = []
    private let stream = AsyncStream.makeStream(of: DulcetSupportEvent.self)

    func offers() async throws -> [DulcetSupportOffer] { try listed.get() }
    func currentPlan() async -> DulcetSupportPlan? { plan }
    func refundedTips() async -> Set<String> { refunded }
    func purchase(_ offerID: String, confirmingWith action: PurchaseAction?) async throws -> DulcetSupportPurchase {
        try answer.get()
    }
    func restore() async throws {}
    func events() -> AsyncStream<DulcetSupportEvent> { stream.stream }
    func send(_ event: DulcetSupportEvent) { stream.continuation.yield(event) }

    func transaction(
        _ id: String, of productID: String, expires: Date? = nil, isRevoked: Bool = false
    ) -> DulcetSupportTransaction {
        DulcetSupportTransaction(id: id, productID: productID, expires: expires, isRevoked: isRevoked) { [self] in
            await note(id)
        }
    }

    private func note(_ id: String) { finished.append(id) }
}

@MainActor
struct DulcetSupportTests {
    let store = ScriptedSupportStorefront()
    let defaults = UserDefaults(suiteName: "dulcet-support-tests-\(UUID().uuidString)")!
    let tip = ScriptedSupportStorefront.choices[3]
    let small = ScriptedSupportStorefront.choices[0]

    private func model() -> DulcetSupportModel {
        DulcetSupportModel(storefront: store, productIDs: ScriptedSupportStorefront.ids, defaults: defaults)
    }

    private func eventually(_ condition: () -> Bool) async -> Bool {
        for _ in 0..<500 where !condition() { try? await Task.sleep(for: .milliseconds(10)) }
        return condition()
    }

    @Test func productsBelongToTheBuildThatAsksForThem() {
        let ids = DulcetSupportProductIDs(bundleIdentifier: "com.legitimateapps.dulcet.dev")
        #expect(ids.tip == "com.legitimateapps.dulcet.dev.tip")
        #expect(ids.monthly == ["small", "medium", "large"].map { "com.legitimateapps.dulcet.dev.support.monthly.\($0)" })
    }

    @Test func theRowIsMissingUntilTheStoreListsSomethingAndAFailedReadIsSilent() async {
        let support = model()
        store.listed = .success([])
        await support.refresh()
        #expect(support.row == nil)

        store.listed = .success(ScriptedSupportStorefront.choices)
        await support.refresh()
        #expect(support.row == .ask)

        store.listed = .failure(.offline)
        await support.refresh()
        #expect(support.row == .ask, "Prices already shown stay")
        #expect(support.message == nil)
    }

    @Test func aMonthlyPlanTurnsTheAskIntoThanksUntilItExpires() async {
        let support = model()
        support.start()
        #expect(await eventually { support.row == .ask })

        // The entitlement list still says no: the purchase itself has to be enough.
        store.answer = .success(.completed(store.transaction("1", of: small.id, expires: .now + 1000)))
        await support.buy(small, confirmingWith: nil)
        #expect(support.row == .thanks)
        #expect(support.planOffer == small)
        #expect(store.finished == ["1"])

        // The list can trail an ending too.
        store.plan = support.plan
        store.send(.planEnded(small.id))
        #expect(await eventually { support.row == .ask }, "An expired plan brings the ask back")
    }

    @Test func aPlanThatRunsOutWithNoWordFromTheStoreIsReadAgain() async {
        let support = model()
        store.plan = DulcetSupportPlan(productID: small.id, periodEnds: .now, renews: false)
        await support.refresh()
        #expect(support.row == .thanks)
        store.plan = nil
        #expect(await eventually { support.row == .ask })
    }

    @Test func aTipIsRememberedOnTheDeviceAndARefundTakesBackOnlyItsOwn() async {
        let first = model()
        await first.refresh()
        for id in ["1", "2"] {
            store.answer = .success(.completed(store.transaction(id, of: tip.id)))
            await first.buy(tip, confirmingWith: nil)
        }
        #expect(store.finished == ["1", "2"])

        let relaunched = model()
        await relaunched.refresh()
        #expect(relaunched.row == .thanks)
        relaunched.start()
        store.send(.transaction(store.transaction("1", of: tip.id, isRevoked: true)))
        #expect(await eventually { store.finished.count == 3 })
        #expect(relaunched.row == .thanks, "The second tip still stands")
        store.send(.transaction(store.transaction("2", of: tip.id, isRevoked: true)))
        #expect(await eventually { relaunched.row == .ask })
    }

    @Test func aTipRefundedWhileTheAppWasClosedIsTakenBackAtTheNextRead() async {
        defaults.set(["1", "2"], forKey: DulcetSupportModel.tipsKey)
        let support = model()
        store.refunded = ["1", "9"]
        await support.refresh()
        #expect(support.tips == ["2"])
        #expect(support.row == .thanks)

        store.refunded = ["1", "2"]
        await support.refresh()
        #expect(support.row == .ask)
        #expect(defaults.stringArray(forKey: DulcetSupportModel.tipsKey) == [])
    }

    @Test func aPurchaseThatIsNotOneIsNeverThankedFor() async {
        let support = model()
        await support.refresh()

        await support.buy(tip, confirmingWith: nil)
        #expect(support.message == nil, "Cancelling needs no answer")

        store.answer = .failure(.cancelled)
        await support.buy(tip, confirmingWith: nil)
        #expect(support.message == nil)

        store.answer = .failure(.offline)
        await support.buy(tip, confirmingWith: nil)
        #expect(support.message == .failed(.offline))

        store.answer = .success(.unverified)
        await support.buy(tip, confirmingWith: nil)
        #expect(support.message == .unverified)

        #expect(support.row == .ask)
        #expect(support.gifts == 0)
        #expect(store.finished.isEmpty)
        #expect(support.purchasing == nil)
    }

    @Test func aPurchaseWaitingForApprovalArrivesLater() async {
        let support = model()
        support.start()
        #expect(await eventually { support.row == .ask })
        store.answer = .success(.pending)
        await support.buy(tip, confirmingWith: nil)
        #expect(support.isAwaitingApproval)
        #expect(support.row == .ask)

        store.send(.transaction(store.transaction("9", of: tip.id)))
        #expect(await eventually { support.row == .thanks })
        #expect(!support.isAwaitingApproval)
        #expect(store.finished == ["9"])
    }

    @Test func restoringSaysSoOnlyWhenThereIsNothing() async {
        let support = model()
        await support.restore()
        #expect(support.message == .nothingToRestore)

        support.message = nil
        store.plan = DulcetSupportPlan(productID: small.id, periodEnds: .now + 1000)
        await support.restore()
        #expect(support.message == nil)
        #expect(support.row == .thanks)
    }
}
#endif
