#if os(iOS) || os(macOS)
import StoreKit
import SwiftUI

/// Settings' way in. It draws nothing where the App Store lists nothing to buy, and becomes a quiet
/// "Thank You" once someone supports Dulcet; it is never a badge, a banner or a reminder.
struct DulcetSupportRow: View {
    let support: DulcetSupportModel

    var body: some View {
        if let row = support.row {
            Section {
                NavigationLink { DulcetSupportPage(support: support) } label: {
                    Label(row.title, systemImage: row.symbol)
                }
                .accessibilityIdentifier("dulcet.account.support")
                .dulcetAccessibilityNavigationRowInsets()
            }
        }
    }
}

extension DulcetPresentationStore {
    /// Someone who has not connected a server yet has not used Dulcet, so they are not asked. A
    /// saved server counts whatever its connection is doing, so a reconnect or a failure never takes
    /// the open page away. A supporter can always reach their plan.
    var settingsSupport: DulcetSupportModel? {
        guard let support else { return nil }
        if let row = support.row, row != .ask { return support }
        return switch snapshot.accountConnection {
        case .connected, .saved: support
        default: quietReconnectServerName != nil || !savedServers.isEmpty ? support : nil
        }
    }
}

extension DulcetSupportModel.Row {
    var title: String { self == .thanks ? DulcetStrings.supportThanksTitle : DulcetStrings.supportTitle }
    var symbol: String { self == .thanks ? "heart.fill" : "heart" }
}

/// The support page: what it is for, the ways to do it, and, once done, a thank-you with the plan's
/// own controls. The ask and the thank-you are the same page, so a purchase turns one into the other.
struct DulcetSupportPage: View {
    @Bindable var support: DulcetSupportModel
    @Environment(\.purchase) private var purchase
    @Environment(\.openURL) private var openURL
    @State private var managesSubscription = false

    private static let headerID = "dulcet.support.header"

    var body: some View {
        ScrollViewReader { proxy in
#if os(macOS)
            // Above the form: a grouped form on a Mac draws a card behind every row in it.
            VStack(spacing: 0) {
                header.padding([.horizontal, .top], DulcetSpacing.lg)
                form
            }
            .onChange(of: support.gifts) { thank(proxy) }
#else
            form.onChange(of: support.gifts) { thank(proxy) }
#endif
        }
#if os(macOS)
        .fixedSize(horizontal: false, vertical: true)
#endif
        .animation(.default, value: support.plan)
        .animation(.default, value: support.waiting)
        .dulcetNavigationTitle(isThanking ? DulcetStrings.supportThanksTitle : DulcetStrings.supportTitle)
        .accessibilityIdentifier("dulcet.settings.support")
        .modifier(DulcetAccountSheetClose(pushed: true))
        .modifier(DulcetSupportRefresh(support: support))
        .onAppear { support.pageOpened() }
        .alert(
            support.message?.title ?? "",
            isPresented: Binding(get: { support.message != nil }, set: { if !$0 { support.message = nil } }),
            presenting: support.message
        ) { _ in
            // No actions of its own: the system supplies its OK.
        } message: { message in
            Text(message.body)
        }
#if os(iOS)
        .manageSubscriptionsSheet(isPresented: $managesSubscription)
        .onChange(of: managesSubscription) { _, shown in
            if !shown { Task { await support.readPlan() } }
        }
#endif
    }

    private var form: some View {
        Form {
#if os(iOS)
            Section { header.id(Self.headerID) }
#endif
            ForEach(support.waitingOffers) { waitingSection($0) }
            if let plan = support.plan {
                planSection(plan)
            } else {
                offerSections
            }
            linksSection
        }
        .formStyle(.grouped)
    }

    private func thank(_ proxy: ScrollViewProxy) {
        DulcetHaptic.support.play()
        AccessibilityNotification.Announcement(thanks).post()
        withAnimation { proxy.scrollTo(Self.headerID, anchor: .top) }
    }

    private var isThanking: Bool { support.row == .thanks }

    private var thanks: String {
        support.plan != nil ? DulcetStrings.supportThanksPlan : DulcetStrings.supportThanksTip
    }

    private var introduction: String {
        switch support.row {
        case .thanks: thanks
        case .paymentProblem: DulcetStrings.supportProblemIntro
        default: DulcetStrings.supportIntro
        }
    }

    private var header: some View {
        VStack(spacing: DulcetSpacing.sm) {
            if isThanking {
                Image(systemName: "heart.fill")
                    .font(.largeTitle)
                    .imageScale(.large)
                    .dulcetForeground(.accentIconOnWindow)
                    .symbolEffect(.bounce, value: support.gifts)
                    .accessibilityHidden(true)
            } else {
                DulcetAppIcon()
            }
            Text(introduction)
                .font(isThanking ? .headline : .body)
                .dulcetForeground(.primaryTextOnWindow)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: DulcetMetrics.stateMessageMaxWidth)
                .accessibilityIdentifier("dulcet.support.message")
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, DulcetSpacing.xs)
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets())
        .listRowSeparator(.hidden)
    }

    private func waitingSection(_ offer: DulcetSupportOffer) -> some View {
        Section {
            Label(DulcetStrings.supportWaitingTitle, systemImage: "hourglass")
                .accessibilityIdentifier("dulcet.support.waiting")
        } footer: {
            Text(DulcetStrings.supportWaitingBody(offer.name))
        }
    }

    /// The tip first: it asks for the least.
    @ViewBuilder
    private var offerSections: some View {
        if let tip = support.tipOffer {
            Section { offerRow(tip) }
        }
        if !support.monthlyOffers.isEmpty {
            Section {
                ForEach(support.monthlyOffers) { offerRow($0) }
            } footer: {
                Text(DulcetStrings.supportMonthlyFooter)
            }
        }
    }

    private func offerRow(_ offer: DulcetSupportOffer) -> some View {
        DulcetSupportOfferRow(
            offer: offer, isBuying: support.purchasing == offer.id, isHeld: support.isHeld(offer)
        ) {
            // Not tied to the page: closing it must not abandon a purchase the App Store is making.
            Task { await support.buy(offer, confirmingWith: purchase) }
        }
        .disabled(!support.canBuy(offer))
        .accessibilityIdentifier("dulcet.support.offer.\(offer.id.split(separator: ".").last ?? "")")
    }

    private func planSection(_ plan: DulcetSupportPlan) -> some View {
        Section {
            LabeledContent(name(of: plan.productID)) {
                // Nothing is being paid while a payment is retried, so no price stands beside it then.
                if plan.isInForce, let price = plan.price { Text(support.priceLine(price, for: plan.productID)) }
            }
            .accessibilityIdentifier("dulcet.support.plan")
            if plan.hasPaymentProblem {
                Label {
                    Text(DulcetStrings.supportProblemTitle)
                } icon: {
                    Image(systemName: "exclamationmark.triangle.fill").dulcetForeground(.dangerIconOnTint)
                }
                .accessibilityIdentifier("dulcet.support.problem")
            } else if let end = plan.periodEnds, end > .now {
                LabeledContent(plan.renewal.dateLabel, value: end.formatted(date: .long, time: .omitted))
                    .accessibilityIdentifier("dulcet.support.date")
            }
            if !plan.hasPaymentProblem, case let .renews(next, price) = plan.renewal {
                if next != plan.productID {
                    LabeledContent(DulcetStrings.supportChangesTo, value: name(of: next))
                        .accessibilityIdentifier("dulcet.support.next.plan")
                }
                if let price, next != plan.productID || price != plan.price {
                    LabeledContent(DulcetStrings.supportNextPrice, value: support.priceLine(price, for: next))
                        .accessibilityIdentifier("dulcet.support.next.price")
                }
            }
            Button(DulcetStrings.supportManage) {
#if os(iOS)
                managesSubscription = true
#else
                openURL(DulcetLinks.manageSubscriptions)
#endif
            }
            .accessibilityIdentifier("dulcet.support.manage")
        } footer: {
            Text(plan.hasPaymentProblem ? DulcetStrings.supportProblemFooter : DulcetStrings.supportPlanFooter)
        }
    }

    private func name(of productID: String) -> String {
        support.offer(productID)?.name ?? DulcetStrings.supportPlanUnnamed
    }

    private var linksSection: some View {
        Section {
            if support.plan == nil {
                Button { Task { await support.restore() } } label: {
                    HStack {
                        Text(DulcetStrings.supportRestore)
                        if support.isRestoring {
                            Spacer()
                            ProgressView().controlSize(.small)
                        }
                    }
                }
                .disabled(support.isBusy)
                .accessibilityIdentifier("dulcet.support.restore")
            }
            Link(DulcetStrings.supportPrivacy, destination: DulcetLinks.privacyPolicy)
                .accessibilityIdentifier("dulcet.support.privacy")
            Link(DulcetStrings.supportTerms, destination: DulcetLinks.termsOfUse)
                .accessibilityIdentifier("dulcet.support.terms")
        }
    }
}

/// One way to support Dulcet: its name, and what it costs with how often beside it.
private struct DulcetSupportOfferRow: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let offer: DulcetSupportOffer
    let isBuying: Bool
    /// Waiting for approval, so it cannot be bought again yet.
    let isHeld: Bool
    let buy: () -> Void

    var body: some View {
#if os(macOS)
        LabeledContent(offer.name) {
            HStack(spacing: DulcetSpacing.xs) {
                Button(action: buy) { price }
                    .accessibilityLabel("\(offer.name), \(offer.priceLine)")
                if let period = offer.period {
                    Text(period).dulcetForeground(.secondaryTextOnControl).accessibilityHidden(true)
                }
            }
        }
#else
        // The whole row buys, so the target is the row's and not the capsule's.
        Button(action: buy) {
            let stacks = dynamicTypeSize.isAccessibilitySize
            let row = stacks
                ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs))
                : AnyLayout(HStackLayout(spacing: DulcetSpacing.sm))
            row {
                Text(offer.name)
                    .dulcetForeground(isHeld ? .secondaryTextOnControl : .primaryTextOnControl)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
                VStack(alignment: stacks ? .leading : .center, spacing: DulcetSpacing.xxs) {
                    price
                        .font(.subheadline.weight(.semibold))
                        .dulcetForeground(isHeld ? .secondaryTextOnControl : .accentTextOnWindow)
                        .padding(.horizontal, DulcetSpacing.sm)
                        .padding(.vertical, DulcetSpacing.xs)
                        .background(.fill.tertiary, in: Capsule())
                    if let period = offer.period {
                        Text(period)
                            .font(stacks ? .subheadline : .caption)
                            .dulcetForeground(.secondaryTextOnControl)
                    }
                }
            }
            .contentShape(Rectangle())
        }
        .accessibilityElement(children: .ignore)
        .accessibilityAddTraits(.isButton)
        .accessibilityLabel("\(offer.name), \(offer.priceLine)")
#endif
    }

    /// The spinner takes the price's place at the price's size, so the row never changes width.
    private var price: some View {
        Text(offer.price)
            .monospacedDigit()
            .fixedSize()
            .opacity(isBuying ? 0 : 1)
            .overlay { if isBuying { ProgressView().controlSize(.small) } }
    }
}

/// The app's own icon, whichever channel this is; nothing where the bundle carries none.
private struct DulcetAppIcon: View {
    var body: some View {
        icon?
            .resizable()
            .frame(width: DulcetMetrics.appIconSize, height: DulcetMetrics.appIconSize)
#if os(iOS)
            .clipShape(RoundedRectangle(cornerRadius: DulcetMetrics.appIconCornerRadius, style: .continuous))
#endif
            .accessibilityHidden(true)
    }

    private var icon: Image? {
#if os(macOS)
        Image(nsImage: NSApplication.shared.applicationIconImage)
#else
        let icons = Bundle.main.object(forInfoDictionaryKey: "CFBundleIcons") as? [String: Any]
        let primary = icons?["CFBundlePrimaryIcon"] as? [String: Any]
        let names = [primary?["CFBundleIconName"] as? String, (primary?["CFBundleIconFiles"] as? [String])?.last]
        return names.lazy.compactMap { $0 }.compactMap { UIImage(named: $0) }.first.map { Image(uiImage: $0) }
#endif
    }
}

/// Reads the plan and the prices when a screen that shows them appears, and again when the person
/// comes back to the app: they may have cancelled, or changed country, in between.
struct DulcetSupportRefresh: ViewModifier {
    let support: DulcetSupportModel?
    @Environment(\.scenePhase) private var scenePhase

    func body(content: Content) -> some View {
        content
            .onAppear(perform: refresh)
            .onChange(of: scenePhase) { _, phase in if phase == .active { refresh() } }
    }

    /// Not `.task`: a read cancelled halfway ends early, and an early end reads as "no plan".
    private func refresh() {
        Task { await support?.refresh() }
    }
}

extension DulcetSupportPlan.Renewal {
    var dateLabel: String {
        switch self {
        case .unknown: DulcetStrings.supportPaidUntil
        case .ends: DulcetStrings.supportEnds
        case .renews: DulcetStrings.supportRenews
        }
    }
}

extension DulcetSupportModel.Message {
    var title: String {
        switch self {
        case .failed(.offline): DulcetStrings.supportOfflineTitle
        case .failed(.notAllowed): DulcetStrings.supportNotAllowedTitle
        case .failed(.unavailable): DulcetStrings.supportUnavailableTitle
        case .failed: DulcetStrings.supportFailedTitle
        case .unverified: DulcetStrings.supportUnverifiedTitle
        case .nothingToRestore: DulcetStrings.supportNothingTitle
        }
    }

    var body: String {
        switch self {
        case .failed(.offline): DulcetStrings.supportOfflineBody
        case .failed(.notAllowed): DulcetStrings.supportNotAllowedBody
        case .failed(.unavailable): DulcetStrings.supportUnavailableBody
        case .failed: DulcetStrings.supportFailedBody
        case .unverified: DulcetStrings.supportUnverifiedBody
        case .nothingToRestore: DulcetStrings.supportNothingBody
        }
    }
}
#endif
