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
}

/// A purchase whose App Store signature checked out.
public struct DulcetSupportTransaction: Sendable {
    public let id: String
    public let productID: String
    public let expires: Date?
    /// Refunded, or taken back by the App Store.
    public let isRevoked: Bool
    /// Replaced by a different plan in the same group.
    public let isUpgraded: Bool
    /// Tells the App Store the purchase has been recorded; until then it is delivered again.
    let finish: @Sendable () async -> Void

    public init(
        id: String, productID: String, expires: Date? = nil, isRevoked: Bool = false,
        isUpgraded: Bool = false, finish: @escaping @Sendable () async -> Void
    ) {
        self.id = id
        self.productID = productID
        self.expires = expires
        self.isRevoked = isRevoked
        self.isUpgraded = isUpgraded
        self.finish = finish
    }
}

/// The monthly plan in force.
public struct DulcetSupportPlan: Sendable, Equatable {
    public let productID: String
    public let periodEnds: Date?
    /// False once it has been cancelled and is running out.
    public let renews: Bool

    public init(productID: String, periodEnds: Date?, renews: Bool = true) {
        self.productID = productID
        self.periodEnds = periodEnds
        self.renews = renews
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
    /// The monthly plan for this product expired or was refunded.
    case planEnded(String)
}

/// The part of the App Store the support screen uses. `DulcetStoreKitStorefront` is the real one.
@MainActor
public protocol DulcetSupportStorefront: AnyObject {
    /// Smallest monthly plan first, the tip last; empty when the store has nothing to sell here.
    func offers() async throws -> [DulcetSupportOffer]
    func currentPlan() async -> DulcetSupportPlan?
    /// The ids of the tips that were refunded, from the App Store's own history.
    func refundedTips() async -> Set<String>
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
    }

    enum Message: Equatable {
        case failed(DulcetSupportFailure)
        case unverified
        case nothingToRestore
    }

    static let tipsKey = "dulcet.support.tips"

    public private(set) var offers: [DulcetSupportOffer] = []
    public private(set) var plan: DulcetSupportPlan?
    /// The tips left on this device. A tip leaves no entitlement to read back, so its transaction
    /// is remembered here, by id, and a refund takes back only its own.
    private(set) var tips: Set<String>
    /// The offer being bought.
    private(set) var purchasing: String?
    private(set) var isRestoring = false
    private(set) var isAwaitingApproval = false
    /// Counts purchases made here, so the page can thank for each.
    private(set) var gifts = 0
    var message: Message?

    @ObservationIgnored private let storefront: any DulcetSupportStorefront
    @ObservationIgnored private let productIDs: DulcetSupportProductIDs
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private var listener: Task<Void, Never>?
    @ObservationIgnored private var planReads = 0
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

    /// Nil where there is nothing to open: the App Store lists no products and no plan is running.
    /// After a tip the ask does not come back on this device.
    public var row: Row? {
        if plan != nil { return .thanks }
        if offers.isEmpty { return nil }
        return tips.isEmpty ? .ask : .thanks
    }

    var monthlyOffers: [DulcetSupportOffer] { offers.filter { productIDs.monthly.contains($0.id) } }
    var tipOffer: DulcetSupportOffer? { offers.first { $0.id == productIDs.tip } }
    var planOffer: DulcetSupportOffer? { offers.first { $0.id == plan?.productID } }
    var isBusy: Bool { purchasing != nil || isRestoring }

    /// Listens for purchases for the life of the app. Call once, at launch.
    public func start() {
        guard listener == nil else { return }
        let events = storefront.events()
        listener = Task { [weak self] in
            for await event in events {
                switch event {
                case let .transaction(transaction): await self?.record(transaction)
                case .planChanged: await self?.readPlan()
                case let .planEnded(productID): await self?.end(productID)
                }
            }
        }
        Task { await refresh() }
    }

    /// Reads the plan before the offers, so a supporter is never shown the ask first. A failed read
    /// keeps the offers already shown and says nothing: nobody asked for it.
    public func refresh() async {
        await readPlan()
        await readRefundedTips()
        if let current = try? await storefront.offers() { offers = current }
    }

    func buy(_ offer: DulcetSupportOffer, confirmingWith action: PurchaseAction?) async {
        guard !isBusy else { return }
        purchasing = offer.id
        defer { purchasing = nil }
        do {
            switch try await storefront.purchase(offer.id, confirmingWith: action) {
            case let .completed(transaction):
                await record(transaction)
                gifts += 1
            case .pending: isAwaitingApproval = true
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
            await refresh()
            if plan == nil { message = .nothingToRestore }
        } catch {
            show(error)
        }
    }

    func readPlan() async {
        planReads += 1
        let read = planReads
        let current = await storefront.currentPlan()
        // A purchase recorded meanwhile is newer than this answer.
        if read == planReads { plan = current }
        readAgainWhenPeriodEnds()
    }

    /// A refund made while the app is closed may never reach it as an event.
    private func readRefundedTips() async {
        guard !tips.isEmpty else { return }
        let refunded = await storefront.refundedTips()
        guard !tips.isDisjoint(with: refunded) else { return }
        tips.subtract(refunded)
        defaults.set(tips.sorted(), forKey: Self.tipsKey)
    }

    /// A cancelled plan can run out with no word from the App Store, so it is read once more just
    /// after its paid period: renewed, or over.
    private func readAgainWhenPeriodEnds() {
        guard let end = plan?.periodEnds, end != endCheck?.end else { return }
        endCheck?.task.cancel()
        endCheck = (end, Task { [weak self] in
            try? await Task.sleep(for: .seconds(max(0, end.timeIntervalSinceNow) + 1))
            if !Task.isCancelled { await self?.readPlan() }
        })
    }

    /// The status names what ended; the entitlement list can still hold it for a moment.
    private func end(_ productID: String) async {
        await readPlan()
        guard plan?.productID == productID else { return }
        planReads += 1
        plan = nil
    }

    private func record(_ transaction: DulcetSupportTransaction) async {
        let isMonthly = productIDs.monthly.contains(transaction.productID)
        if transaction.productID == productIDs.tip {
            if transaction.isRevoked { tips.remove(transaction.id) } else { tips.insert(transaction.id) }
            defaults.set(tips.sorted(), forKey: Self.tipsKey)
        }
        if !transaction.isRevoked { isAwaitingApproval = false }
        await transaction.finish()
        guard isMonthly else { return }
        await readPlan()
        // The entitlement list can trail the purchase it follows from.
        let isCurrent = !transaction.isRevoked && !transaction.isUpgraded && (transaction.expires ?? .distantFuture) > .now
        if plan == nil, isCurrent {
            planReads += 1
            plan = DulcetSupportPlan(productID: transaction.productID, periodEnds: transaction.expires)
        }
    }

    private func show(_ error: any Error) {
        let failure = error as? DulcetSupportFailure ?? .other
        if failure != .cancelled { message = .failed(failure) }
    }
}
#endif
