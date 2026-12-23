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
            var renews = true
            if let status = await transaction.subscriptionStatus {
                guard Self.isInForce(status.state) else { continue }
                if case let .verified(renewal) = status.renewalInfo { renews = renewal.willAutoRenew }
            }
            latest = DulcetSupportPlan(
                productID: transaction.productID, periodEnds: transaction.expirationDate, renews: renews
            )
        }
        return latest
    }

    public func refundedTips() async -> Set<String> {
        var refunded: Set<String> = []
        // The history leaves out a finished tip unless it was refunded or revoked.
        for await result in StoreKit.Transaction.all {
            guard case let .verified(transaction) = result, transaction.productID == productIDs.tip,
                  transaction.revocationDate != nil else { continue }
            refunded.insert(String(transaction.id))
        }
        return refunded
    }

    public func purchase(
        _ offerID: String, confirmingWith action: PurchaseAction?
    ) async throws -> DulcetSupportPurchase {
        guard let product = products[offerID] else { throw DulcetSupportFailure.unavailable }
        do {
            let result = if let action { try await action(product) } else { try await product.purchase() }
            switch result {
            case let .success(.verified(transaction)): return .completed(Self.recorded(transaction))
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
                        continuation.yield(.planEnded(transaction.productID))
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

    private nonisolated static func recorded(_ transaction: StoreKit.Transaction) -> DulcetSupportTransaction {
        DulcetSupportTransaction(
            id: String(transaction.id), productID: transaction.productID, expires: transaction.expirationDate,
            isRevoked: transaction.revocationDate != nil, isUpgraded: transaction.isUpgraded,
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
