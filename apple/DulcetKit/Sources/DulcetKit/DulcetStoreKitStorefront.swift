#if os(iOS) || os(macOS)
import Foundation
import StoreKit
import SwiftUI

/// The App Store, through StoreKit 2. Names, prices and periods are the store's own; nothing here
/// writes one down.
@MainActor
public final class DulcetStoreKitStorefront: DulcetSupportStorefront {
    private let productIDs: DulcetSupportProductIDs
    private var products: [String: Product] = [:]

    public init(productIDs: DulcetSupportProductIDs) {
        self.productIDs = productIDs
    }

    public func offers() async throws -> [DulcetSupportOffer] {
        guard AppStore.canMakePayments else { return [] }
        do {
            let found = try await Product.products(for: productIDs.all)
            products = Dictionary(found.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
            return productIDs.all.compactMap { products[$0] }.map(Self.offer)
        } catch {
            throw Self.failure(error)
        }
    }

    public func currentPlan() async -> DulcetSupportPlan? {
        var latest: DulcetSupportPlan?
        for await result in StoreKit.Transaction.currentEntitlements {
            guard case let .verified(transaction) = result,
                  productIDs.monthly.contains(transaction.productID),
                  transaction.revocationDate == nil, !transaction.isUpgraded else { continue }
            if let end = latest?.periodEnds, end >= transaction.expirationDate ?? .distantPast { continue }
            let status = await transaction.subscriptionStatus
            if let status, !Self.isInForce(status.state) { continue }
            latest = Self.plan(transaction, status: status, styles: priceStyles)
        }
        if let latest { return latest }
        return await planBeingRetried()
    }

    /// The entitlements leave out a plan whose payment failed, so its status is asked for.
    private func planBeingRetried() async -> DulcetSupportPlan? {
        for productID in productIDs.monthly {
            guard case let .verified(transaction) = await StoreKit.Transaction.latest(for: productID),
                  let status = await transaction.subscriptionStatus, status.state == .inBillingRetryPeriod,
                  case let .verified(unpaid) = status.transaction else { continue }
            return Self.plan(unpaid, status: status, styles: priceStyles)
        }
        return nil
    }

    public func hasEnded(_ purchase: DulcetSupportTransaction) async -> Bool {
        guard case let .verified(latest) = await StoreKit.Transaction.latest(for: purchase.productID) else { return false }
        if String(latest.id) == purchase.id, latest.revocationDate != nil || latest.isUpgraded { return true }
        // Just after someone returns, the status can still be that of their earlier plan.
        guard let status = await latest.subscriptionStatus, case let .verified(judged) = status.transaction,
              String(judged.id) == purchase.id else { return false }
        return !Self.isInForce(status.state)
    }

    public func tipHistory() async -> DulcetSupportTipHistory {
        var history = DulcetSupportTipHistory()
        // Finished tips are in it because Info.plist sets SKIncludeConsumableInAppPurchaseHistory.
        for await result in StoreKit.Transaction.all {
            guard case let .verified(transaction) = result, transaction.productID == productIDs.tip else { continue }
            let id = String(transaction.id)
            if transaction.revocationDate == nil { history.standing.insert(id) } else { history.refunded.insert(id) }
        }
        return history
    }

    public func purchase(
        _ offerID: String, confirmingWith action: PurchaseAction?
    ) async throws -> DulcetSupportPurchase {
        guard let product = products[offerID] else { throw DulcetSupportFailure.unavailable }
        do {
            let result = if let action { try await action(product) } else { try await product.purchase() }
            switch result {
            case let .success(.verified(transaction)): return .completed(Self.recorded(transaction, styles: priceStyles))
            case .success(.unverified): return .unverified
            case .pending: return .pending
            case .userCancelled: return .cancelled
            @unknown default: return .cancelled
            }
        } catch {
            throw Self.failure(error)
        }
    }

    public func restore() async throws {
        do { try await AppStore.sync() } catch { throw Self.failure(error) }
    }

    public func events() -> AsyncStream<DulcetSupportEvent> {
        AsyncStream { continuation in
            let transactions = Task {
                // An unverified transaction is neither recorded nor finished.
                for await result in StoreKit.Transaction.updates {
                    if case let .verified(transaction) = result {
                        continuation.yield(.transaction(Self.recorded(transaction)))
                    }
                }
            }
            let statuses = Task {
                for await status in Product.SubscriptionInfo.Status.updates {
                    if case let .verified(transaction) = status.transaction, !Self.isInForce(status.state) {
                        let isRetrying = status.state == .inBillingRetryPeriod
                        continuation.yield(.planEnded(
                            Self.recorded(transaction), retrying: isRetrying ? Self.plan(transaction, status: status) : nil
                        ))
                    } else {
                        continuation.yield(.planChanged)
                    }
                }
            }
            continuation.onTermination = { _ in
                transactions.cancel()
                statuses.cancel()
            }
        }
    }

    private nonisolated static func isInForce(_ state: Product.SubscriptionInfo.RenewalState) -> Bool {
        state == .subscribed || state == .inGracePeriod
    }

    private typealias PriceStyles = [String: Decimal.FormatStyle.Currency]

    /// How the App Store writes each product's price, so a charged price reads like a listed one.
    private var priceStyles: PriceStyles { products.mapValues(\.priceFormatStyle) }

    private nonisolated static func price(
        _ amount: Decimal?, in currency: Locale.Currency?, of productID: String, styles: PriceStyles
    ) -> String? {
        guard let amount, let currency else { return nil }
        if let style = styles[productID], style.currencyCode == currency.identifier { return amount.formatted(style) }
        return amount.formatted(.currency(code: currency.identifier))
    }

    private nonisolated static func plan(
        _ transaction: StoreKit.Transaction, status: Product.SubscriptionInfo.Status?, styles: PriceStyles = [:]
    ) -> DulcetSupportPlan {
        var renewal = DulcetSupportPlan.Renewal.unknown
        if case let .verified(info) = status?.renewalInfo {
            let next = info.autoRenewPreference ?? transaction.productID
            renewal = info.willAutoRenew
                ? .renews(productID: next, price: price(info.renewalPrice, in: info.currency, of: next, styles: styles))
                : .ends
        }
        return DulcetSupportPlan(
            productID: transaction.productID, purchased: transaction.purchaseDate,
            periodEnds: transaction.expirationDate,
            price: price(transaction.price, in: transaction.currency, of: transaction.productID, styles: styles),
            renewal: renewal,
            hasPaymentProblem: status?.state == .inGracePeriod || status?.state == .inBillingRetryPeriod,
            isInForce: status.map { isInForce($0.state) } ?? true
        )
    }

    private nonisolated static func offer(_ product: Product) -> DulcetSupportOffer {
        DulcetSupportOffer(
            id: product.id, name: product.displayName, price: product.displayPrice,
            period: product.subscription.map { period($0.subscriptionPeriod) }
        )
    }

    /// StoreKit's own unit style writes "Month", capitalized, which reads wrong after "per".
    private nonisolated static func period(_ period: Product.SubscriptionPeriod) -> String {
        guard period.value == 1 else {
            let length = switch period.unit {
            case .day: DateComponents(day: period.value)
            case .week: DateComponents(weekOfMonth: period.value)
            case .year: DateComponents(year: period.value)
            default: DateComponents(month: period.value)
            }
            return DulcetStrings.supportEvery(
                DateComponentsFormatter.localizedString(from: length, unitsStyle: .full) ?? ""
            )
        }
        return switch period.unit {
        case .day: DulcetStrings.supportPerDay
        case .week: DulcetStrings.supportPerWeek
        case .year: DulcetStrings.supportPerYear
        default: DulcetStrings.supportPerMonth
        }
    }

    private nonisolated static func recorded(
        _ transaction: StoreKit.Transaction, styles: PriceStyles = [:]
    ) -> DulcetSupportTransaction {
        DulcetSupportTransaction(
            id: String(transaction.id), productID: transaction.productID, purchased: transaction.purchaseDate,
            expires: transaction.expirationDate,
            price: price(transaction.price, in: transaction.currency, of: transaction.productID, styles: styles),
            isRenewal: transaction.reason == .renewal, isRevoked: transaction.revocationDate != nil, isUpgraded: transaction.isUpgraded,
            finish: { await transaction.finish() }
        )
    }

    private nonisolated static func failure(_ error: any Error) -> DulcetSupportFailure {
        switch error {
        case StoreKitError.userCancelled: .cancelled
        case StoreKitError.networkError: .offline
        case StoreKitError.notAvailableInStorefront, Product.PurchaseError.productUnavailable: .unavailable
        case Product.PurchaseError.purchaseNotAllowed: .notAllowed
        default: .other
        }
    }
}
#endif
