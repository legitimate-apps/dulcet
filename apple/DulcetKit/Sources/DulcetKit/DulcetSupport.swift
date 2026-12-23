#if os(iOS) || os(macOS)
import Foundation
import Observation
import StoreKit
import SwiftUI

/// Supporting Dulcet (spec §18.13): an optional monthly plan or a one-time tip. Neither unlocks
/// anything, so nothing outside the Settings row and its page may read this state.

/// The App Store products this build can offer. They derive from the bundle identifier, so DEV and
/// PROD each ask only for their own.
public struct DulcetSupportProductIDs: Sendable, Equatable {
    public let tip: String
    /// One subscription group, smallest first.
    public let monthly: [String]

    public init(bundleIdentifier: String) {
        tip = "\(bundleIdentifier).tip"
        monthly = ["small", "medium", "large"].map { "\(bundleIdentifier).support.monthly.\($0)" }
    }

    var all: [String] { monthly + [tip] }
}

/// One way to support Dulcet, as the App Store describes it.
public struct DulcetSupportOffer: Sendable, Equatable, Identifiable {
    public let id: String
    public let name: String
    /// The price in the person's own currency, formatted by the App Store.
    public let price: String
    /// How often the price is charged ("per month"); nil when it is charged once.
    public let period: String?

    public init(id: String, name: String, price: String, period: String?) {
        self.id = id
        self.name = name
        self.price = price
        self.period = period
    }

    /// "$4.99 per month", or the price alone for a tip.
    var priceLine: String { period.map { DulcetStrings.supportPrice(price, $0) } ?? price }
    var spokenLine: String { DulcetStrings.supportOffer(name, priceLine) }
}

/// A purchase whose App Store signature checked out.
public struct DulcetSupportTransaction: Sendable {
    public let id: String
    public let productID: String
    public let purchased: Date
    public let expires: Date?
    /// What was charged, formatted; nil where the App Store does not say.
    public let price: String?
    /// The next period of a plan that was already running, not something just asked for.
    public let isRenewal: Bool
    /// Refunded, or taken back by the App Store.
    public let isRevoked: Bool
    /// Replaced by a different plan in the same group.
    public let isUpgraded: Bool
    /// Tells the App Store the purchase has been recorded; until then it is delivered again.
    let finish: @Sendable () async -> Void

    public init(
        id: String, productID: String, purchased: Date = .now, expires: Date? = nil, price: String? = nil,
        isRenewal: Bool = false, isRevoked: Bool = false, isUpgraded: Bool = false, finish: @escaping @Sendable () async -> Void
    ) {
        self.id = id
        self.productID = productID
        self.purchased = purchased
        self.expires = expires
        self.price = price
        self.isRenewal = isRenewal
        self.isRevoked = isRevoked
        self.isUpgraded = isUpgraded
        self.finish = finish
    }

    var hasExpired: Bool { (expires ?? .distantFuture) <= .now }
}

/// The monthly plan in force, or the one whose payment the App Store is still trying to take.
public struct DulcetSupportPlan: Sendable, Equatable {
    public enum Renewal: Sendable, Equatable {
        /// The App Store has not said, so the page does not either.
        case unknown
        /// Cancelled, and running out.
        case ends
        /// The product and the price of the next period: another plan after a change, and the price
        /// this person will really be charged, which need not be today's list price.
        case renews(productID: String, price: String?)
    }

    public let productID: String
    /// When its latest period was bought, which tells it from an earlier or later one.
    public let purchased: Date
    public let periodEnds: Date?
    /// What the latest period cost, formatted; nil where the App Store does not say.
    public let price: String?
    public let renewal: Renewal
    /// The App Store could not take the last payment and is trying again.
    public let hasPaymentProblem: Bool
    /// False once a payment problem has outlasted any grace period: nothing is running.
    public let isInForce: Bool

    public init(
        productID: String, purchased: Date = .now, periodEnds: Date?, price: String? = nil,
        renewal: Renewal = .unknown, hasPaymentProblem: Bool = false, isInForce: Bool = true
    ) {
        self.productID = productID
        self.purchased = purchased
        self.periodEnds = periodEnds
        self.price = price
        self.renewal = renewal
        self.hasPaymentProblem = hasPaymentProblem
        self.isInForce = isInForce
    }

    init(_ transaction: DulcetSupportTransaction) {
        self.init(
            productID: transaction.productID, purchased: transaction.purchased,
            periodEnds: transaction.expires, price: transaction.price
        )
    }
}

public enum DulcetSupportPurchase: Sendable {
    case completed(DulcetSupportTransaction)
    /// Waiting for someone else: Ask to Buy, or a bank's check. It arrives as an event if approved.
    case pending
    case cancelled
    /// The App Store answered, but its signature did not check out.
    case unverified
}

public enum DulcetSupportFailure: Error, Equatable, Sendable {
    case cancelled, offline, notAllowed, unavailable, other
}

public enum DulcetSupportEvent: Sendable {
    /// Bought on another device, approved later, renewed, refunded or changed.
    case transaction(DulcetSupportTransaction)
    /// A monthly plan was cancelled, renewed or entered a grace period.
    case planChanged
    /// The plan this transaction paid for is no longer in force: it expired, was refunded, or its
    /// next payment failed. `retrying` is the plan while the App Store still tries to take that payment.
    case planEnded(DulcetSupportTransaction, retrying: DulcetSupportPlan?)
}

/// What the App Store's history says about tips, by transaction id.
public struct DulcetSupportTipHistory: Sendable, Equatable {
    public var standing: Set<String>
    public var refunded: Set<String>

    public init(standing: Set<String> = [], refunded: Set<String> = []) {
        self.standing = standing
        self.refunded = refunded
    }
}

/// The part of the App Store the support screen uses. `DulcetStoreKitStorefront` is the real one.
@MainActor
public protocol DulcetSupportStorefront: AnyObject {
    /// Smallest monthly plan first, the tip last; empty when the store has nothing to sell here.
    func offers() async throws -> [DulcetSupportOffer]
    /// The plan in force, or else the one whose payment is being retried.
    func currentPlan() async -> DulcetSupportPlan?
    /// Whether the App Store says outright that this monthly purchase is over. A plain absence from
    /// its lists is not that: they can trail a purchase.
    func hasEnded(_ transaction: DulcetSupportTransaction) async -> Bool
    /// The tips in the App Store's own history. Before iOS 18 and macOS 15 it leaves out every
    /// finished tip that still stands.
    func tipHistory() async -> DulcetSupportTipHistory
    /// `action` is the view's own purchase action, so the App Store's sheet opens in its window.
    func purchase(_ offerID: String, confirmingWith action: PurchaseAction?) async throws -> DulcetSupportPurchase
    /// Asks the App Store again for past purchases; may show its sign-in.
    func restore() async throws
    func events() -> AsyncStream<DulcetSupportEvent>
}

/// What the Settings row and the support page show. It lives as long as the app: `start()` runs at
/// launch, so a purchase approved or refunded elsewhere is recorded whether or not Settings is open.
@MainActor
@Observable
public final class DulcetSupportModel {
    public enum Row: Equatable, Sendable {
        case ask
        case thanks
        /// The plan's payment failed and the App Store is still trying.
        case paymentProblem
    }

    enum Message: Equatable {
        case failed(DulcetSupportFailure)
        case unverified
        case nothingToRestore
    }

    static let tipsKey = "dulcet.support.tips"

    public private(set) var offers: [DulcetSupportOffer] = []
    public private(set) var plan: DulcetSupportPlan?
    /// The tips known on this device. A tip leaves no entitlement to read back, and older systems
    /// leave it out of the history too, so its transaction is remembered here, by id, and a refund
    /// takes back only its own.
    private(set) var tips: Set<String>
    /// The offer being bought.
    private(set) var purchasing: String?
    private(set) var isRestoring = false
    /// The products asked for and waiting for someone's approval. The App Store never says that a
    /// request was declined, so this is not kept across launches.
    private(set) var waiting: Set<String> = []
    /// The waiting products that cannot be asked for again until the page is opened anew.
    private var held: Set<String> = []
    /// Counts purchases made here, so the page can thank for each.
    private(set) var gifts = 0
    var message: Message?

    @ObservationIgnored private let storefront: any DulcetSupportStorefront
    @ObservationIgnored private let productIDs: DulcetSupportProductIDs
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private var listener: Task<Void, Never>?
    @ObservationIgnored private var planReads = 0
    /// A monthly purchase the App Store's list does not show yet.
    @ObservationIgnored private var unconfirmed: DulcetSupportTransaction?
    @ObservationIgnored private var endCheck: (end: Date, task: Task<Void, Never>)?

    public init(
        storefront: any DulcetSupportStorefront, productIDs: DulcetSupportProductIDs,
        defaults: UserDefaults = .standard
    ) {
        self.storefront = storefront
        self.productIDs = productIDs
        self.defaults = defaults
        tips = Set(defaults.stringArray(forKey: Self.tipsKey) ?? [])
    }

    /// Nil where there is nothing to open: the App Store lists no products and there is no plan.
    /// After a tip the ask does not come back on this device.
    public var row: Row? {
        if let plan { return plan.isInForce ? .thanks : .paymentProblem }
        if offers.isEmpty { return nil }
        return tips.isEmpty ? .ask : .thanks
    }

    var monthlyOffers: [DulcetSupportOffer] { offers.filter { productIDs.monthly.contains($0.id) } }
    var tipOffer: DulcetSupportOffer? { offers.first { $0.id == productIDs.tip } }
    var waitingOffers: [DulcetSupportOffer] { offers.filter { waiting.contains($0.id) } }
    var isBusy: Bool { purchasing != nil || isRestoring }

    func offer(_ productID: String) -> DulcetSupportOffer? { offers.first { $0.id == productID } }

    /// A price really charged for this product, with the product's period beside it.
    func priceLine(_ price: String, for productID: String) -> String {
        offer(productID)?.period.map { DulcetStrings.supportPrice(price, $0) } ?? price
    }

    func isHeld(_ offer: DulcetSupportOffer) -> Bool { held.contains(offer.id) }
    func canBuy(_ offer: DulcetSupportOffer) -> Bool { !isBusy && !isHeld(offer) }

    /// A declined request sends nothing, so someone who opens the page again may ask again.
    func pageOpened() { held = [] }

    /// Listens for purchases for the life of the app. Call once, at launch.
    public func start() {
        guard listener == nil else { return }
        let events = storefront.events()
        listener = Task { [weak self] in
            for await event in events {
                switch event {
                case let .transaction(transaction): await self?.record(transaction)
                case .planChanged: await self?.readPlan()
                case let .planEnded(transaction, retrying): await self?.end(transaction, retrying: retrying)
                }
            }
        }
        Task { await refresh() }
    }

    /// Reads the plan before the offers, so a supporter is never shown the ask first. A failed read
    /// keeps the offers already shown and says nothing: nobody asked for it.
    public func refresh() async {
        await readPlan()
        await readTipHistory()
        if let current = try? await storefront.offers() { offers = current }
    }

    func buy(_ offer: DulcetSupportOffer, confirmingWith action: PurchaseAction?) async {
        guard canBuy(offer) else { return }
        purchasing = offer.id
        defer { purchasing = nil }
        do {
            switch try await storefront.purchase(offer.id, confirmingWith: action) {
            case let .completed(transaction):
                await record(transaction)
                if transaction.productID == productIDs.tip || plan?.isInForce == true {
                    gifts += 1
                } else if transaction.isRenewal {
                    // The App Store can answer with an old period it had not handed over yet. It is
                    // recorded now, and nothing was bought.
                    message = .failed(.other)
                }
            case .pending:
                waiting.insert(offer.id)
                held.insert(offer.id)
            case .cancelled: await readPlan()
            case .unverified: message = .unverified
            }
        } catch {
            show(error)
        }
    }

    func restore() async {
        guard !isBusy else { return }
        isRestoring = true
        defer { isRestoring = false }
        do {
            try await storefront.restore()
            let known = tips
            await refresh()
            if plan == nil, tips.isSubset(of: known) { message = .nothingToRestore }
        } catch {
            show(error)
        }
    }

    func readPlan() async {
        planReads += 1
        while true {
            let read = planReads
            let answer = await settledPlan()
            // Something newer was read or recorded meanwhile: ask again, so that whoever waits for
            // this call never acts on an answer that was thrown away.
            guard read == planReads else { continue }
            planReads += 1
            plan = answer.plan
            if answer.settles { unconfirmed = nil }
            readAgainWhenPeriodEnds()
            return
        }
    }

    /// The App Store's plan, or a purchase its list does not show yet. `settles` when that purchase
    /// needs no more keeping: the list has it or something later, or it is over.
    private func settledPlan() async -> (plan: DulcetSupportPlan?, settles: Bool) {
        let current = await storefront.currentPlan()
        guard let bought = unconfirmed, !bought.hasExpired else { return (current, true) }
        if let current, current.purchased >= bought.purchased { return (current, true) }
        if await storefront.hasEnded(bought) { return (current, true) }
        return (DulcetSupportPlan(bought), false)
    }

    /// A refund may never reach the app as an event, and a tip left on another device or before a
    /// reinstall is only in the history. An id the history leaves out keeps what is remembered.
    private func readTipHistory() async {
        let history = await storefront.tipHistory()
        let known = tips.union(history.standing).subtracting(history.refunded)
        guard known != tips else { return }
        tips = known
        defaults.set(tips.sorted(), forKey: Self.tipsKey)
    }

    /// A cancelled plan can run out with no word from the App Store, so it is read once more just
    /// after its paid period: renewed, or over.
    private func readAgainWhenPeriodEnds() {
        guard let end = plan?.periodEnds, end != endCheck?.end else { return }
        endCheck?.task.cancel()
        endCheck = (end, Task { [weak self] in
            try? await Task.sleep(for: .seconds(max(0, end.timeIntervalSinceNow) + 1))
            guard !Task.isCancelled else { return }
            // In a task of its own: a newer period cancels this wait, never a read that has begun. The
            // App Store's list can end early in a cancelled task and look like no plan.
            Task { await self?.readPlan() }
        })
    }

    /// The status names what ended; the entitlement list can still hold it for a moment. A period
    /// bought later is not what ended, even for the same amount.
    private func end(_ ended: DulcetSupportTransaction, retrying: DulcetSupportPlan? = nil) async {
        if let unconfirmed, unconfirmed.purchased <= ended.purchased { self.unconfirmed = nil }
        await readPlan()
        if let plan, plan.purchased > ended.purchased { return }
        planReads += 1
        plan = retrying
    }

    private func record(_ transaction: DulcetSupportTransaction) async {
        let isMonthly = productIDs.monthly.contains(transaction.productID)
        if transaction.productID == productIDs.tip {
            if transaction.isRevoked { tips.remove(transaction.id) } else { tips.insert(transaction.id) }
            defaults.set(tips.sorted(), forKey: Self.tipsKey)
        }
        if !transaction.isRevoked, !transaction.isRenewal {
            waiting.remove(transaction.productID)
            held.remove(transaction.productID)
        }
        await transaction.finish()
        guard isMonthly else { return }
        if transaction.isRevoked { return await end(transaction) }
        if transaction.isUpgraded {
            if unconfirmed?.id == transaction.id { unconfirmed = nil }
        } else if !transaction.hasExpired, transaction.purchased >= unconfirmed?.purchased ?? .distantPast {
            unconfirmed = transaction
        }
        await readPlan()
    }

    private func show(_ error: any Error) {
        let failure = error as? DulcetSupportFailure ?? .other
        if failure != .cancelled { message = .failed(failure) }
    }
}
#endif
