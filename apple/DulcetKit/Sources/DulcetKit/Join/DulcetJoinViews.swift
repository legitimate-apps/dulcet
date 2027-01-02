#if os(macOS) || os(iOS) || os(tvOS)
import CoreImage.CIFilterBuiltins
import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

// MARK: Parts

/// Six digits, three and three, read out one by one.
struct DulcetJoinDigits: View {
    let digits: String
    var size = DulcetMetrics.joinLargeDigitsSize

    var body: some View {
        Text(DulcetStrings.joinDigits(digits))
            .font(.system(size: size, weight: .bold).monospacedDigit())
            .lineLimit(1)
            .minimumScaleFactor(0.5)
            .environment(\.layoutDirection, .leftToRight)
            .accessibilityLabel(DulcetStrings.joinDigitsSpoken(digits))
            .accessibilityIdentifier("dulcet.join.digits")
    }
}

/// Dark on white whatever the appearance: a camera needs the contrast and the white edge.
struct DulcetJoinQR: View {
    let text: String
    let side: CGFloat
    var label = DulcetStrings.joinPanelQR

    private var picture: CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        return filter.outputImage.flatMap { CIContext().createCGImage($0, from: $0.extent) }
    }

    var body: some View {
        if let picture {
            Image(decorative: picture, scale: 1)
                .interpolation(.none)
                .resizable()
                .frame(width: side, height: side)
                .padding(side / 16)
                .background(.white, in: RoundedRectangle(cornerRadius: DulcetMetrics.joinSquareCornerRadius, style: .continuous))
                .accessibilityElement()
                .accessibilityLabel(label)
        }
    }
}

/// What a new television or Mac shows: whoever is signed in elsewhere scans the square or types the code there. Nothing until somebody
/// could come in with it, and nothing the remote stops on but a new code after too many wrong tries.
struct DulcetJoinPanel: View {
    let joining: DulcetJoining
#if os(tvOS)
    private let spacing = DulcetSpacing.lg
#else
    private let spacing = DulcetSpacing.md
#endif

    var body: some View {
        VStack(spacing: spacing) {
            if joining.step == .signingIn {
                words(DulcetStrings.joinContinueThere, DulcetStrings.joinAsksThere(JoinDevice.this.title))
                ProgressView()
            } else if joining.refused {
                words(DulcetStrings.joinPanelTitle, DulcetStrings.joinNetworkRefused)
            } else if let ticket = joining.ticket {
                if case .ended(let how) = joining.step { words(DulcetStrings.joinPanelTitle, how) } else { words(DulcetStrings.joinPanelTitle, DulcetStrings.joinPanelBody) }
                DulcetJoinQR(text: ticket, side: DulcetMetrics.joinSquareSize)
                if let digits = joining.digits { DulcetJoinDigits(digits: digits, size: DulcetMetrics.joinDigitsSize) } else {
                    Button(DulcetStrings.joinNewCode) { joining.newCode() }.accessibilityIdentifier("dulcet.join.newCode")
                }
            } else if case .ended(let how) = joining.step {
                words(DulcetStrings.joinPanelTitle, how)
            } else if joining.isAway {
                words(DulcetStrings.joinPanelTitle, DulcetStrings.joinNoNetwork(JoinDevice.this.title))
            }
        }
        .dulcetForeground(.primaryTextOnWindow)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.join.panel")
    }

    private func words(_ title: String, _ body: String) -> some View {
        VStack(spacing: spacing / 4) {
            Text(title).font(.headline).accessibilityAddTraits(.isHeader)
            Text(body).font(.callout).dulcetForeground(.secondaryTextOnWindow)
        }
        .multilineTextAlignment(.center)
        .fixedSize(horizontal: false, vertical: true)
    }
}

/// One thing at a time in the middle of the page: a picture, a title, what to do.
private struct DulcetJoinMoment<More: View>: View {
    let symbol: String
    let title: String
    @ViewBuilder let more: () -> More
#if os(iOS)
    /// A phone on its side: the keyboard leaves room for the title and the boxes.
    @Environment(\.verticalSizeClass) private var height
    private var isLow: Bool { height == .compact }
#else
    private let isLow = false
#endif

    var body: some View {
        ScrollView {
            VStack(spacing: isLow ? DulcetSpacing.sm : DulcetSpacing.lg) {
                if !isLow { Image(systemName: symbol).font(.system(size: DulcetMetrics.joinSymbolSize)).accessibilityHidden(true) }
                Text(title).font(.title2.weight(.semibold)).accessibilityAddTraits(.isHeader)
                more()
            }
            .multilineTextAlignment(.center)
            .dulcetForeground(.primaryTextOnWindow)
            .frame(maxWidth: DulcetMetrics.joinPageWidth)
            .padding(.horizontal, DulcetSpacing.lg)
            .padding(.vertical, isLow ? 0 : DulcetSpacing.xl)
            .frame(maxWidth: .infinity)
        }
        .scrollBounceBehavior(.basedOnSize)
        .background(Color.dulcetWindow)
    }
}

private struct DulcetJoinNote: View {
    let text: String
    var isProblem = false
    init(_ text: String, isProblem: Bool = false) { self.text = text; self.isProblem = isProblem }
    var body: some View {
        Text(text).font(.callout).fixedSize(horizontal: false, vertical: true)
            .dulcetForeground(isProblem ? .dangerIconOnWindow : .secondaryTextOnWindow)
    }
}

private struct DulcetJoinButton: View {
    let title: String
    var isMain = false
    let action: () -> Void
    var body: some View {
        let button = Button(action: action) {
            Text(title)
#if os(iOS)
                .frame(maxWidth: .infinity, minHeight: DulcetMetrics.joinButtonMinHeight)
#endif
        }
#if !os(tvOS)
        .controlSize(.large)
#endif
        if isMain { button.buttonStyle(.dulcetProminent) } else { button.buttonStyle(.bordered) }
    }
}

extension View {
    /// Somebody looks from one screen to another here: neither goes dark meanwhile.
    @ViewBuilder func staysOn(_ on: Bool = true) -> some View {
#if os(macOS)
        self
#else
        onAppear { UIApplication.shared.isIdleTimerDisabled = on }.onChange(of: on) { _, on in UIApplication.shared.isIdleTimerDisabled = on }
            .onDisappear { UIApplication.shared.isIdleTimerDisabled = false }
#endif
    }
}

#if !os(tvOS)
/// Six places to type a code in, three and three. It goes off with the sixth digit.
struct DulcetCodeField: View {
    @Binding var digits: String
    var disabled = false
    let done: (JoinSecret) -> Void
    @FocusState private var focused: Bool

    var body: some View {
        HStack(spacing: DulcetSpacing.xs) {
            ForEach(0..<6, id: \.self) { place in
                let isNext = focused && place == digits.count
                let endsHalf = place == 2
                Text(DulcetStrings.joinDigit(digits, at: place))
                    .font(.system(size: DulcetMetrics.joinBoxDigitSize, weight: .bold).monospacedDigit())
                    .dulcetForeground(.primaryTextOnControl)
                    .frame(maxWidth: DulcetMetrics.joinBoxSize.width, minHeight: DulcetMetrics.joinBoxSize.height)
                    .background(Color.dulcetControl, in: RoundedRectangle(cornerRadius: DulcetMetrics.joinBoxCornerRadius, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: DulcetMetrics.joinBoxCornerRadius, style: .continuous).strokeBorder(isNext ? AnyShapeStyle(.tint) : AnyShapeStyle(.separator), lineWidth: isNext ? 2 : 1))
                    .padding(.trailing, endsHalf ? DulcetSpacing.xs : 0)
            }
        }
        .environment(\.layoutDirection, .leftToRight)
        .opacity(disabled ? 0.5 : 1)
        .accessibilityHidden(true)
        .background {
            TextField(text: $digits) { EmptyView() }
                .textFieldStyle(.plain)
#if os(iOS)
                // An iPad's number pad floats over the question or what was wrong with the last code.
                .keyboardType(UIDevice.current.userInterfaceIdiom == .pad ? .numbersAndPunctuation : .numberPad)
#endif
                .focused($focused).tint(.clear).foregroundStyle(.clear).disabled(disabled)
                .onChange(of: digits) { _, new in
                    let plain = String(new.compactMap(\.wholeNumberValue).filter { 0...9 ~= $0 }.prefix(6).map(String.init).joined())
                    if plain != new { digits = plain } else if let secret = JoinSecret(typed: plain) { done(secret) }
                }
                .accessibilityLabel(DulcetStrings.joinCodeField)
                .accessibilityIdentifier("dulcet.join.code")
        }
        .contentShape(Rectangle())
        .onTapGesture { focused = true }
        .onAppear { focused = true }
        .onChange(of: disabled) { _, now in if !now { focused = true } }
    }
}

// MARK: The new device

/// "Sign In with Another Device": the signed-in devices at home that have Add a Device open, to pick one. On a Mac also its own code.
struct DulcetJoinPage: View {
    let joining: DulcetJoining
    @Environment(\.scenePhase) private var scenePhase
    @State private var picked: DulcetJoining.Helper?
    /// Nothing was found for a while.
    @State private var long = false

    var body: some View {
        Form {
#if os(macOS)
            Section { DulcetJoinPanel(joining: joining).frame(maxWidth: .infinity).padding(.vertical, DulcetSpacing.sm) }
            if !joining.cards.isEmpty { Section { cards } }
#else
            Section {
                Text(DulcetStrings.joinOpenThere)
                if joining.refused {
                    DulcetJoinNote(DulcetStrings.joinNetworkRefused)
                    if let settings = DulcetLinks.localNetworkSettings { Link(DulcetStrings.openLocalNetworkSettings, destination: settings) }
                } else if joining.cards.isEmpty {
                    HStack(spacing: DulcetSpacing.sm) { ProgressView(); Text(DulcetStrings.joinLooking) }
                        .task { long = false; try? await Task.sleep(for: .seconds(10)); if !Task.isCancelled { long = true } }
                }
                cards
            } footer: { if long, joining.cards.isEmpty, !joining.refused { Text(DulcetStrings.joinNothingYet) } }
#endif
        }
        .formStyle(.grouped)
        .navigationTitle(DulcetStrings.joinTitle)
        .accessibilityIdentifier("dulcet.join")
        .navigationDestination(item: $picked) { DulcetJoinCodePage(helper: $0, joining: joining) }
        .onAppear { joining.start() }
        // The system closes every door of an app that isn't on screen.
        .onChange(of: scenePhase) { _, phase in if phase == .background { joining.stop() } else if phase == .active { joining.start() } }
        .staysOn()
    }

    private var cards: some View {
        ForEach(joining.cards) { card in
            Button { picked = card.helper } label: {
                HStack {
                    Label(card.helper.device.title, systemImage: card.helper.device.symbol)
                    Spacer()
                    Text(DulcetStrings.joinShowsACode).dulcetForeground(.accentTextOnWindow)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .multilineTextAlignment(.leading)
            .dulcetForeground(.primaryTextOnControl)
            .disabled(card.goneSince != nil)
            .accessibilityIdentifier("dulcet.join.helper")
        }
    }
}

/// The code on the television, phone or Mac that was picked, typed here.
struct DulcetJoinCodePage: View {
    let helper: DulcetJoining.Helper
    let joining: DulcetJoining
    /// The connection to it: after a break the same device comes back on a new one.
    @State private var line: DulcetJoining.Helper
    @State private var attempt: Task<Void, Never>?
    @Environment(\.dismiss) private var dismiss
    private enum Stage: Equatable { case waiting, quiet, ready, checking, signingIn, ended(String) }
    @State private var stage: Stage = .waiting
    @State private var digits = ""
    @State private var note: String?
    private var name: String { helper.device.there }

    init(helper: DulcetJoining.Helper, joining: DulcetJoining) { self.helper = helper; self.joining = joining; _line = State(initialValue: helper) }

    var body: some View {
        DulcetJoinMoment(symbol: helper.device.symbol, title: stage == .quiet ? DulcetStrings.joinNoCode(name) : DulcetStrings.joinEnter(name)) {
            switch stage {
            case .quiet:
                DulcetJoinNote(DulcetStrings.joinNoCodeBody)
                ProgressView()
            case .ended(let words):
                DulcetJoinNote(words, isProblem: true)
                DulcetJoinButton(title: DulcetStrings.goBack, isMain: true) { dismiss() }
            default:
                DulcetCodeField(digits: $digits, disabled: stage != .ready) { enter($0) }
                if stage == .signingIn, helper.device.kind != .tv { DulcetJoinNote(DulcetStrings.joinNowLetIn(name)) }
                if stage == .checking || stage == .signingIn { ProgressView() }
                if joining.hasTwin(line) { DulcetJoinNote(DulcetStrings.joinTwin) }
                if let note { DulcetJoinNote(note, isProblem: true).accessibilityIdentifier("dulcet.join.wrong") }
            }
        }
#if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
#endif
        .task(id: line.id) { if stage == .waiting || stage == .quiet { await ask() } }
        .onChange(of: joining.helpers) { _, now in if !now.contains(line), stage == .waiting || stage == .quiet || stage == .ready { comeBack() } }
        .staysOn()
        .onDisappear { attempt?.cancel(); line.session.close() }
    }

    /// Has the other screen bring up its code, again and again while it can't.
    private func ask() async {
        do {
            while try await !line.session.askForCode() { stage = .quiet; try await Task.sleep(for: .seconds(2)) }
            stage = .ready
        } catch { if !Task.isCancelled { comeBack() } }
    }
    /// The other device went dark or left its page: it is waited for, and asked again once it's back.
    private func comeBack() {
        line.session.close()
        digits = ""; stage = .waiting
        if let again = joining.helpers.first(where: { $0.isAgain(line) }) { line = again; return }
        // Mostly it's back in a second or two; only then is there something to do over there.
        Task { try? await Task.sleep(for: .seconds(4)); if stage == .waiting, !joining.helpers.contains(line) { stage = .quiet } }
    }

    private func enter(_ secret: JoinSecret) {
        guard stage == .ready else { return }
        stage = .checking; note = nil
        attempt = Task {
            do {
                switch try await line.session.enter(secret) {
                case .wrong(let fresh):
                    digits = ""
                    let words = fresh ? DulcetStrings.joinWrongNew : DulcetStrings.joinWrong
                    note = words
                    AccessibilityNotification.Announcement(words).post()
                    await ask()
                case .proven:
                    stage = .signingIn
                    try await joining.signIn(line.session, visit: line.generation)
                }
            } catch JoinSession.Failure.tooManyTries { stage = .ended(DulcetStrings.joinTooManyTries) } catch {
                // Nothing was given away yet, so the other device may simply come back.
                if stage == .checking { comeBack() } else { stage = .ended(DulcetJoining.words(error, there: name)) }
            }
        }
    }
}
#endif

// MARK: The signed-in device

/// Account → Add a Device: scan the new screen, pick it from the list, or read a new phone the code from here.
struct DulcetAddDevicePage: View {
    @State private var helping: DulcetHelping
    @Environment(\.scenePhase) private var scenePhase
    /// The first two minutes, while somebody opens Dulcet on the new device.
    @State private var opened = true
    /// Nothing was found for a while.
    @State private var long = false
    @State private var digits = ""
    private let model: DulcetJoinModel

    init(model: DulcetJoinModel) {
        _helping = State(initialValue: DulcetHelping(serving: model.serving))
        self.model = model
    }

    var body: some View {
        page
            .dulcetNavigationTitle(DulcetStrings.addDevice, keepsTVNavigationBar: false)
            .accessibilityIdentifier("dulcet.addDevice")
            // Back would look like stopping it, and after the yes nothing does.
            .navigationBarBackButtonHidden(helping.handingOver)
            .onAppear {
                helping.tell = { model.notice = $0 }
#if !os(tvOS)
                helping.isIn = model.newDevices.letIn(as:)
#endif
                helping.start()
            }
            .onChange(of: model.linkedCode, initial: true) { _, code in
                guard let code else { return }
                model.linkedCode = nil
                helping.read(code)
            }
            .onDisappear { helping.stop() }
            // The system closes every door of an app that isn't on screen; the new device hears of it at once.
            .onChange(of: scenePhase) { _, phase in if phase == .background { helping.stop() } else if phase == .active { helping.start() } }
            .task { opened = true; try? await Task.sleep(for: .seconds(120)); if !Task.isCancelled { opened = false } }
            .staysOn(opened || codeInUse)
    }

    /// Somebody looks from one screen to the other.
    private var codeInUse: Bool { switch helping.step { case .showing, .typing: true; default: false } }

    @ViewBuilder private var page: some View {
        switch helping.step {
        case .looking: looking
        case .showing(let device, let code):
            DulcetJoinMoment(symbol: device.symbol, title: DulcetStrings.joinWants(device.title)) {
#if os(tvOS)
                DulcetJoinDigits(digits: code, size: 120)
#else
                DulcetJoinDigits(digits: code)
#endif
                DulcetJoinNote(DulcetStrings.addDeviceTypeThere)
                DulcetJoinButton(title: DulcetStrings.notNow) { helping.sendAway() }
            }
        case .typing(let device, let again):
#if os(tvOS)
            // A television never types.
            ProgressView().accessibilityLabel(device.device.title).accessibilityHint(DulcetStrings.joinWrongHint(again))
#else
            DulcetJoinMoment(symbol: device.device.symbol, title: DulcetStrings.joinEnter(device.device.there)) {
                DulcetCodeField(digits: $digits) { helping.enter($0); digits = "" }
                if again { DulcetJoinNote(DulcetStrings.joinWrong, isProblem: true) }
            }
#endif
        case .asking(let name, let kind):
            DulcetJoinMoment(symbol: kind.symbol, title: DulcetStrings.joinLetIn(name)) {
                DulcetJoinNote(helping.givesKeys == false ? DulcetStrings.addDeviceAskPassword : DulcetStrings.addDeviceAskKeys)
                DulcetJoinButton(title: DulcetStrings.letItIn, isMain: true) { helping.say(true) }.accessibilityIdentifier("dulcet.addDevice.letIn")
                DulcetJoinButton(title: DulcetStrings.notNow) { helping.say(false) }
            }
        case .working:
            ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity).background(Color.dulcetWindow)
#if os(tvOS)
                // The remote has to rest somewhere, or it jumps to the tabs and back.
                .focusable()
#endif
        case .done(let words):
            DulcetJoinMoment(symbol: "checkmark.circle.fill", title: words) {
                DulcetJoinButton(title: DulcetStrings.addAnother) { helping.back() }
            }
        case .failed(let words):
            DulcetJoinMoment(symbol: "exclamationmark.triangle.fill", title: words) {
                DulcetJoinButton(title: DulcetStrings.tryAgain, isMain: true) { helping.back() }
            }
        }
    }

    private var looking: some View {
        Form {
#if os(tvOS)
            Section {
                Text(DulcetStrings.addDeviceOpenTV).focusable()
                state
            }
#else
#if os(iOS)
            Section {
                Text(DulcetStrings.addDeviceOpen)
                DulcetJoinScanner(helping: helping)
            }
#else
            Section { Text(DulcetStrings.addDeviceOpen) }
#endif
            Section {
                state
                ForEach(helping.found) { new in
                    Button { helping.pick(new) } label: {
                        Label(new.device.title, systemImage: new.device.symbol).frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                    }
                    .buttonStyle(.borderless)
                    .multilineTextAlignment(.leading)
                    .dulcetForeground(.primaryTextOnControl)
                    .accessibilityIdentifier("dulcet.addDevice.found")
                }
            } header: { Text(DulcetStrings.addDeviceFound) } footer: {
                if Set(helping.found.map(\.device)).count < helping.found.count { Text(DulcetStrings.joinTwins) }
                else if long, helping.found.isEmpty, !helping.refused { Text(DulcetStrings.addDeviceNothingYet) }
            }
#endif
        }
        .formStyle(.grouped)
#if os(tvOS)
        .frame(maxWidth: DulcetMetrics.tvFormWidth).frame(maxWidth: .infinity)
        .background(DulcetTVStationaryTabBar())
        .toolbar(.visible, for: .tabBar)
#endif
    }

    @ViewBuilder private var state: some View {
        if helping.refused {
            DulcetJoinNote(DulcetStrings.joinNetworkRefused)
#if !os(tvOS)
            if let settings = DulcetLinks.localNetworkSettings { Link(DulcetStrings.openLocalNetworkSettings, destination: settings) }
#endif
        } else if helping.found.isEmpty {
            HStack(spacing: DulcetSpacing.sm) { ProgressView(); Text(DulcetStrings.addDeviceLooking) }
                .task { long = false; try? await Task.sleep(for: .seconds(10)); if !Task.isCancelled { long = true } }
        }
    }
}
#endif
