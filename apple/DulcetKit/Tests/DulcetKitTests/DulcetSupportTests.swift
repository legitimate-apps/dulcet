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
    var over: Set<String> = []
    var history = DulcetSupportTipHistory()
    var answer: Result<DulcetSupportPurchase, DulcetSupportFailure> = .success(.cancelled)
    private(set) var finished: [String] = []
    private let stream = AsyncStream.makeStream(of: DulcetSupportEvent.self)

    func offers() async throws -> [DulcetSupportOffer] { try listed.get() }
    /// How long a read of the plan takes. As with the App Store's own list, one whose task is cancelled
    /// ends early and empty.
    var readTime: Duration?
    private(set) var planReads = 0

    func currentPlan() async -> DulcetSupportPlan? {
        planReads += 1
        if let readTime {
            do { try await Task.sleep(for: readTime) } catch { return nil }
        }
        return plan
    }
    func hasEnded(_ transaction: DulcetSupportTransaction) async -> Bool { over.contains(transaction.id) }
    func tipHistory() async -> DulcetSupportTipHistory { history }
    func purchase(_ offerID: String, confirmingWith action: PurchaseAction?) async throws -> DulcetSupportPurchase {
        try answer.get()
    }
    func restore() async throws {}
    func events() -> AsyncStream<DulcetSupportEvent> { stream.stream }
    func send(_ event: DulcetSupportEvent) { stream.continuation.yield(event) }

    func transaction(
        _ id: String, of productID: String, purchased: Date = .now, expires: Date? = nil,
        isRenewal: Bool = false, isRevoked: Bool = false, isUpgraded: Bool = false
    ) -> DulcetSupportTransaction {
        DulcetSupportTransaction(
            id: id, productID: productID, purchased: purchased, expires: expires, isRenewal: isRenewal,
            isRevoked: isRevoked, isUpgraded: isUpgraded
        ) { [self] in await note(id) }
    }

    private func note(_ id: String) { finished.append(id) }
}

@MainActor
struct DulcetSupportTests {
    let store = ScriptedSupportStorefront()
    let defaults = UserDefaults(suiteName: "dulcet-support-tests-\(UUID().uuidString)")!
    let tip = ScriptedSupportStorefront.choices[3]
    let small = ScriptedSupportStorefront.choices[0]
    let medium = ScriptedSupportStorefront.choices[1]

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
        let bought = store.transaction("1", of: small.id, expires: .now + 1000)
        store.answer = .success(.completed(bought))
        await support.buy(small, confirmingWith: nil)
        #expect(support.row == .thanks)
        #expect(support.plan?.productID == small.id)
        #expect(support.gifts == 1)
        #expect(store.finished == ["1"])

        // The purchase sheet closing reads everything again, and the list still says no.
        await support.refresh()
        #expect(support.row == .thanks, "Someone who just paid must not be asked again")

        // The list can trail an ending too.
        store.plan = support.plan
        store.send(.planEnded(bought, retrying: nil))
        #expect(await eventually { support.row == .ask }, "An expired plan brings the ask back")
    }

    /// Everything that settles a purchase the list has not shown yet.
    @Test func anUnlistedPurchaseIsKeptOnlyUntilItIsListedOrOver() async {
        func justBought() async -> DulcetSupportModel {
            store.plan = nil
            store.over = []
            store.answer = .success(.completed(store.transaction("1", of: small.id, expires: .now + 1000)))
            let support = model()
            support.start()
            await support.buy(small, confirmingWith: nil)
            #expect(support.row == .thanks)
            return support
        }

        let listed = await justBought()
        store.plan = listed.plan
        await listed.refresh()
        store.plan = nil
        await listed.refresh()
        #expect(listed.plan == nil, "Once listed, the list decides")

        let over = await justBought()
        store.over = ["1"]
        await over.refresh()
        #expect(over.plan == nil)

        // An older plan still listed after an upgrade is the trailing list, not the plan in force.
        let upgraded = await justBought()
        store.plan = DulcetSupportPlan(productID: medium.id, purchased: .now - 500, periodEnds: .now + 500)
        await upgraded.refresh()
        #expect(upgraded.plan?.productID == small.id)
    }

    @Test func aRefundOrAnUpgradeTakesBackAnUnlistedPurchase() async {
        for (revoked, replaced) in [(true, false), (false, true)] {
            let store = ScriptedSupportStorefront()
            let support = DulcetSupportModel(
                storefront: store, productIDs: ScriptedSupportStorefront.ids, defaults: defaults
            )
            support.start()
            let bought = store.transaction("1", of: small.id, expires: .now + 1000)
            store.answer = .success(.completed(bought))
            await support.buy(small, confirmingWith: nil)
            #expect(support.plan != nil)
            store.send(.transaction(store.transaction(
                "1", of: small.id, purchased: bought.purchased, expires: bought.expires,
                isRevoked: revoked, isUpgraded: replaced
            )))
            #expect(await eventually { support.plan == nil })
        }
    }

    @Test func anOldEndingLeavesANewerPlanForTheSameAmountAlone() async {
        let support = model()
        support.start()
        store.answer = .success(.completed(store.transaction("2", of: small.id, expires: .now + 1000)))
        await support.buy(small, confirmingWith: nil)
        for old in [
            DulcetSupportEvent.planEnded(store.transaction("1", of: small.id, purchased: .now - 5000, expires: .now - 1000), retrying: nil),
            .transaction(store.transaction("0", of: small.id, purchased: .now - 9000, expires: .now - 5000, isRevoked: true)),
            .transaction(store.transaction("end", of: tip.id)),
        ] { store.send(old) }
        #expect(await eventually { store.finished.contains("end") })
        #expect(support.plan?.productID == small.id)
        #expect(support.row == .thanks)
    }

    @Test func aFailedPaymentIsNeitherThankedForNorSoldAgain() async {
        let support = model()
        support.start()
        #expect(await eventually { support.row == .ask })
        let paid = store.transaction("1", of: small.id, purchased: .now - 5000, expires: .now - 10)
        let unpaid = DulcetSupportPlan(
            productID: small.id, purchased: paid.purchased, periodEnds: paid.expires,
            hasPaymentProblem: true, isInForce: false
        )
        // The list still calls it in force.
        store.plan = DulcetSupportPlan(productID: small.id, purchased: paid.purchased, periodEnds: paid.expires)
        store.send(.planEnded(paid, retrying: unpaid))
        #expect(await eventually { support.row == .paymentProblem })
        #expect(support.plan == unpaid)

        store.plan = unpaid
        await support.restore()
        #expect(support.message == nil, "There is a plan, so Restore must not say there is none")
        #expect(support.row == .paymentProblem)
    }

    @Test func anOldPeriodHandedOverByAPurchaseIsNotThankedFor() async {
        let support = model()
        await support.refresh()
        store.answer = .success(.completed(store.transaction(
            "1", of: small.id, purchased: .now - 5000, expires: .now - 1000, isRenewal: true
        )))
        await support.buy(small, confirmingWith: nil)
        #expect(support.gifts == 0)
        #expect(support.message == .failed(.other))
        #expect(store.finished == ["1"], "The next tap reaches the App Store's sheet")
    }

    @Test func aChargedPriceStandsWithItsOwnPeriodAndNeverTheListedPrice() async {
        let support = model()
        await support.refresh()
        #expect(support.priceLine("$3.99", for: medium.id) == "$3.99 per month")
        #expect(support.priceLine("$3.99", for: "gone") == "$3.99")
    }

    @Test func aSavedServerKeepsTheRowThroughAReconnectAndAFailure() async throws {
        func fail(_ connector: ControlledAccountConnector) {
            connector.complete(.failed(DulcetAccountFailurePresentation(
                kind: .invalidCredentials, serverName: "Music", title: "", message: "", recovery: ""
            )))
        }
        let request = DulcetAccountConnectRequest(
            serverURL: "https://music.example.invalid", username: "alice", password: "fixture", allowLocalHTTP: false
        )
        let support = model()
        await support.refresh()
        for isSaved in [true, false] {
            let credentials = SavedServerMemoryCredentials()
            if isSaved { try credentials.save(request, providerInstanceID: "server-a", serverIdentity: "dulcet") }
            let connector = ControlledAccountConnector()
            let app = DulcetPresentationStore(source: DulcetAccountDataSource(
                connector: connector, credentialStore: credentials
            ))
            app.support = support
            #expect((app.settingsSupport != nil) == isSaved)
            if !isSaved {
                app.accountServerURL = request.serverURL
                app.accountUsername = request.username
                app.accountPassword = request.password
                app.submitAccountConnection()
            }
            #expect(app.snapshot.accountConnection == .connecting)
            #expect((app.settingsSupport != nil) == isSaved)
            fail(connector)
            guard case .failed = app.snapshot.accountConnection else {
                Issue.record("The connection must have failed: \(app.snapshot.accountConnection)")
                return
            }
            #expect((app.settingsSupport != nil) == isSaved)
        }
    }

    @Test func aPlanThatRunsOutWithNoWordFromTheStoreIsReadAgain() async {
        let support = model()
        store.plan = DulcetSupportPlan(productID: small.id, periodEnds: .now, renewal: .ends)
        await support.refresh()
        #expect(support.row == .thanks)
        store.plan = nil
        #expect(await eventually { support.row == .ask })
    }

    @Test func aRenewalReadWhileThePeriodEndIsBeingReadKeepsThePlan() async {
        let support = model()
        store.plan = DulcetSupportPlan(productID: small.id, periodEnds: .now)
        await support.refresh()
        store.readTime = .milliseconds(500)
        #expect(await eventually { store.planReads == 2 }, "The period's end must be read")
        // It renewed, and the app coming back reads that first.
        store.plan = DulcetSupportPlan(productID: small.id, periodEnds: .now + 1000)
        store.readTime = .milliseconds(1)
        await support.refresh()
        #expect(support.row == .thanks)
        #expect(await eventually { store.planReads == 4 }, "The slower read asks again")
        try? await Task.sleep(for: .milliseconds(100))
        #expect(support.row == .thanks, "A read that was overtaken must not take a running plan away")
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
        store.history.refunded = ["1", "9"]
        await support.refresh()
        #expect(support.tips == ["2"])
        #expect(support.row == .thanks)

        store.history.refunded = ["1", "2"]
        await support.refresh()
        #expect(support.row == .ask)
        #expect(defaults.stringArray(forKey: DulcetSupportModel.tipsKey) == [])
    }

    @Test func aTipInTheHistoryIsKnownWithoutHavingBeenLeftHere() async {
        store.history.standing = ["7"]
        let support = model()
        await support.restore()
        #expect(support.row == .thanks)
        #expect(support.message == nil, "The tip was restored")
        #expect(defaults.stringArray(forKey: DulcetSupportModel.tipsKey) == ["7"])

        // An older system's history leaves out a standing tip; that is no refund.
        store.history.standing = []
        await support.refresh()
        #expect(support.row == .thanks)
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
        #expect(support.waitingOffers == [tip])
        #expect(!support.canBuy(tip))
        #expect(support.canBuy(small))
        #expect(support.row == .ask)

        // Neither another product's purchase nor an old period of a plan answers this request.
        await support.buy(small, confirmingWith: nil)
        store.send(.transaction(store.transaction(
            "8", of: small.id, purchased: .now - 5000, expires: .now - 1000, isRenewal: true
        )))
        #expect(await eventually { store.finished == ["8"] })
        #expect(support.waitingOffers == [small, tip])

        store.send(.transaction(store.transaction("9", of: tip.id)))
        #expect(await eventually { support.row == .thanks })
        #expect(support.waitingOffers == [small])
        #expect(store.finished == ["8", "9"])
        #expect(support.canBuy(tip))

        // A refusal sends nothing, so opening the page again lets someone ask again.
        #expect(!support.canBuy(small))
        support.pageOpened()
        #expect(support.canBuy(small))
        #expect(support.waitingOffers == [small])
        #expect(model().waitingOffers.isEmpty)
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
