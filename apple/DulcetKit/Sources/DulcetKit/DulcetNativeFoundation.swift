#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI
#if os(iOS) && DEBUG
import UIKit
#endif

#if os(tvOS)
private struct DulcetTVArrivalScopeKey: EnvironmentKey {
    static let defaultValue: Namespace.ID? = nil
}
extension EnvironmentValues {
    var dulcetTVArrivalScope: Namespace.ID? {
        get { self[DulcetTVArrivalScopeKey.self] }
        set { self[DulcetTVArrivalScopeKey.self] = newValue }
    }
}
#endif

#if DEBUG
@MainActor enum DulcetNativeTrace {
    static func append(_ line: String, file: String) {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(file)
        if !FileManager.default.fileExists(atPath: url.path) {
            FileManager.default.createFile(atPath: url.path, contents: nil)
        }
        guard let handle = try? FileHandle(forWritingTo: url) else { return }
        defer { try? handle.close() }
        _ = try? handle.seekToEnd()
        try? handle.write(contentsOf: Data((line + "\n").utf8))
    }
#if os(tvOS)
    static func arrival(_ message: @autoclosure () -> String) {
        guard ProcessInfo.processInfo.arguments.contains("-dulcet-debug-scrobble-delivery-marker") else { return }
        append("DULCET TV ARRIVAL " + message(), file: "dulcet-tv-arrival.log")
    }
#endif
}
#endif

#if os(iOS) && DEBUG
/// A finite, opt-in layer census for simulator diagnosis. It observes animations without
/// changing their speed, lifetime or XCTest's idle policy.
@MainActor enum DulcetSearchAnimationCensus {
    private static var recordedQuery = false
    private static var recordedSubmit = false
    static func recordIfRequested(submitted: Bool = false) {
        guard ProcessInfo.processInfo.arguments.contains("-dulcet-debug-search-animation-census") else { return }
        if submitted {
            guard !recordedSubmit else { return }
            recordedSubmit = true
        } else {
            guard !recordedQuery else { return }
            recordedQuery = true
        }
        let trigger = submitted ? "submit" : "query"
        for delay in [2.0, 6.0, 10.0, 20.0] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) { record(delay, trigger: trigger) }
        }
    }
    private static func record(_ delay: Double, trigger: String) {
        var count = 0
        func walk(_ layer: CALayer, path: String) {
            let owner = layer.delegate.map { String(describing: type(of: $0)) } ?? String(describing: type(of: layer))
            let location = path + "/" + owner
            for key in layer.animationKeys() ?? [] {
                guard let animation = layer.animation(forKey: key) else { continue }
                count += 1
                DulcetNativeTrace.append("DULCET SEARCH ANIMATION trigger=\(trigger) sample=\(delay) path=\(location) key=\(key) frame=\(layer.frame) layerSpeed=\(layer.speed) animation=\(animation)", file: "dulcet-search-animation-census.log")
            }
            for child in layer.sublayers ?? [] { walk(child, path: location) }
        }
        for scene in UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }) {
            for window in scene.windows { walk(window.layer, path: "window") }
        }
        DulcetNativeTrace.append("DULCET SEARCH ANIMATION END trigger=\(trigger) sample=\(delay) count=\(count)", file: "dulcet-search-animation-census.log")
    }
}
#endif

private struct DulcetShellSearchFieldKey: EnvironmentKey {
    static let defaultValue = false
}

extension EnvironmentValues {
    var dulcetShellSearchField: Bool {
        get { self[DulcetShellSearchFieldKey.self] }
        set { self[DulcetShellSearchFieldKey.self] = newValue }
    }
}

enum DulcetStackRoute: Hashable {
    case reader(DulcetReaderRoute)
    case library(DulcetLibraryRoute)
}

/// The arrow at a row's end, as faint on iPhone and iPad as the system's own.
struct DulcetRowArrow: ViewModifier {
    func body(content: Content) -> some View {
#if os(iOS)
        content.opacity(0.5)
#else
        content
#endif
    }
}

struct DulcetReaderNavigationLink: View {
#if os(iOS)
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
#endif
#if os(macOS)
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
#endif
    let title: String
    let symbol: String
    let route: DulcetReaderRoute
    let identifier: String
    /// How much the page has, at the row's end on iPhone and iPad.
    var count: Int? = nil
    var body: some View {
#if os(macOS)
        // The Mac's list keeps a navigation link's row selected after Back, and a click on the row it has
        // selected already opens nothing.
        Button { store?.pushReaderPage(route) } label: {
            destinationLabel
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(identifier)
#elseif os(tvOS)
        NavigationLink(value: route) {
            HStack(spacing: 24) {
                Image(systemName: symbol).frame(width: 40)
                Text(title)
                Spacer(minLength: 0)
            }
            .font(.callout)
            .padding(.horizontal, 24)
            .padding(.vertical, 16)
        }
            .accessibilityIdentifier(identifier)
#else
        NavigationLink(value: DulcetStackRoute.reader(route)) {
            if dynamicTypeSize.isAccessibilitySize {
                // At accessibility sizes, give the destination name the whole row.
                // Inline glyphs can split a single word and leave its continuation
                // under the icon instead of aligned with the name.
                VStack(alignment: .leading, spacing: 0) {
                    Label(title, systemImage: symbol)
                        .labelStyle(.titleOnly)
                        .fixedSize(horizontal: false, vertical: true)
                    countLabel
                }
            } else {
                HStack(spacing: DulcetSpacing.xs) {
                    destinationLabel
                    Spacer(minLength: 0)
                    countLabel
                }
            }
        }
        .accessibilityIdentifier(identifier)
#endif
    }

#if os(iOS)
    @ViewBuilder private var countLabel: some View {
        if let count {
            Text(count, format: .number)
                .monospacedDigit()
                .dulcetForeground(.secondaryTextOnWindow)
        }
    }
#endif

    private var destinationLabel: some View {
        Label { Text(title) } icon: {
#if os(iOS)
            Image(systemName: symbol).dulcetForeground(.primaryTextOnWindow)
#else
            Image(systemName: symbol).dulcetForeground(.accentIconOnWindow)
#endif
        }
    }
}

private struct DulcetOpenAccountKey: EnvironmentKey {
    static let defaultValue: @MainActor () -> Void = {}
}

private struct DulcetCloseAccountKey: EnvironmentKey {
    static let defaultValue: (@MainActor () -> Void)? = nil
}

/// On iPhone a tab's own title sits beside the account button rather than on a line of its own under it,
/// as Music's does, and the page starts that much higher. It still shrinks to the bar on scrolling.
struct DulcetRootTitle: ViewModifier {
    let isEnabled: Bool
    @ViewBuilder func body(content: Content) -> some View {
#if os(iOS)
        if isEnabled, UIDevice.current.userInterfaceIdiom == .phone {
            content.toolbarTitleDisplayMode(.inlineLarge)
        } else {
            content
        }
#else
        content
#endif
    }
}

/// Opens the account, where this device has it.
struct DulcetAccountOpener: DynamicProperty {
#if os(iOS)
    @Environment(\.dulcetOpenAccount) private var open
#elseif os(macOS)
    @Environment(\.openSettings) private var open
#endif

    @MainActor func callAsFunction(_ store: DulcetPresentationStore) {
#if os(tvOS)
        store.selectDestination(.settings)
#else
        open()
#endif
    }
}

#if os(iOS)
struct DulcetAccountButton: View {
    @Environment(\.dulcetOpenAccount) private var open
    var body: some View {
        Button(action: open) { Image(systemName: "person.crop.circle") }
            .accessibilityLabel(DulcetStrings.accountSection)
            .accessibilityIdentifier("dulcet.account.open")
    }
}
#endif

struct DulcetAccountToolbar: ViewModifier {
    var isEnabled = true
    func body(content: Content) -> some View {
#if os(iOS)
        content.toolbar {
            if isEnabled { ToolbarItem(placement: .topBarTrailing) { DulcetAccountButton() } }
        }
#else
        content
#endif
    }
}


private struct DulcetUserScrollAwayFromTopKey: EnvironmentKey {
    static let defaultValue: @MainActor (Bool) -> Void = { _ in }
}

extension EnvironmentValues {
    var dulcetUserScrollAwayFromTop: @MainActor (Bool) -> Void {
        get { self[DulcetUserScrollAwayFromTopKey.self] }
        set { self[DulcetUserScrollAwayFromTopKey.self] = newValue }
    }
}

private struct DulcetScrollTouchedKey: EnvironmentKey {
    static let defaultValue: @MainActor () -> Void = {}
}

extension EnvironmentValues {
    /// Told when a person puts a finger or the pointer's wheel to a page or to a shelf of it.
    var dulcetScrollTouched: @MainActor () -> Void {
        get { self[DulcetScrollTouchedKey.self] }
        set { self[DulcetScrollTouchedKey.self] = newValue }
    }
}

/// Goes on a scroll view itself. Earlier systems don't say; there only scrolling the page counts.
struct DulcetScrollTouchReader: ViewModifier {
    @Environment(\.dulcetScrollTouched) private var touched
    func body(content: Content) -> some View {
#if os(tvOS)
        content
#else
        if #available(iOS 18.0, macOS 15.0, *) {
            content.onScrollPhaseChange { _, phase in if phase == .tracking || phase == .interacting { touched() } }
        } else { content }
#endif
    }
}

/// Native scroll edges veil content under system chrome. Only a person's scrolling may
/// minimize the tab bar; a push or a restored offset must arrive with all destinations visible.
struct DulcetSystemScrollChrome: ViewModifier {
    @Environment(\.dulcetUserScrollAwayFromTop) private var userScrolled
    @State private var interacting = false
    @State private var atTop = true

    func body(content: Content) -> some View {
#if os(iOS)
        if #available(iOS 26.0, *) {
            content
                .scrollEdgeEffectStyle(.soft, for: .bottom)
                .onScrollPhaseChange { _, phase in
                    interacting = phase == .interacting
                    if interacting && !atTop { userScrolled(true) }
                }
                .onScrollGeometryChange(for: Bool.self) { geometry in
                    geometry.contentOffset.y + geometry.contentInsets.top <= 1
                } action: { _, top in
                    atTop = top
                    if top { userScrolled(false) }
                    else if interacting { userScrolled(true) }
                }
        } else { content }
#else
        content
#endif
    }
}

#if !os(tvOS)
private struct DulcetPageStatus<Status: View>: ViewModifier {
    let keepsRoom: Bool
    let status: Status
#if os(macOS)
    /// The rows of a scroll view take no clicks in the room it ends with (OBSERVED on macOS 26 and 27, for content
    /// margins as well), so there is none while there is nothing to say.
    @State private var isShown = false
#else
    private let isShown = true
#endif

    func body(content: Content) -> some View {
        content
            .safeAreaInset(edge: .bottom, spacing: 0) { if keepsRoom, isShown { DulcetPageStatusRoom() } }
            .overlay(alignment: .bottom) {
#if os(macOS)
                // The stack is there without a status too, and says so when one goes.
                ZStack { status }.onGeometryChange(for: Bool.self) { $0.size.height > 0 } action: { isShown = $0 }
#else
                status
#endif
            }
    }
}
#endif

/// The room a page ends with for the status that floats at its foot.
private struct DulcetPageStatusRoom: View {
    @ScaledMetric(relativeTo: .subheadline) private var height = DulcetSpacing.xxl
    var body: some View { Color.clear.frame(height: height).accessibilityHidden(true).allowsHitTesting(false) }
}

/// The account's status (offline, connection failed) as a bar over the page's top edge. On the
/// 26 systems content starts below it and scrolls under it with the native scroll-edge effect;
/// earlier systems inset the page the same way, under an opaque status.
///
/// `floats`: the page has content the status may not push down when it comes by itself. It then
/// stands on a material at the page's foot, above the player and the tabs, and takes no room of its own.
private struct DulcetAccountStatusBar: ViewModifier {
    let serverReadFailed: Bool
    let floats: Bool
#if os(tvOS)
    func body(content: Content) -> some View {
        content.dulcetPageStatus { DulcetReaderAccountBanner(serverReadFailed: serverReadFailed) }
    }
#else
    func body(content: Content) -> some View {
        inset(content)
            .overlay(alignment: .bottom) {
                if floats {
                    DulcetReaderAccountBanner(style: .floating, serverReadFailed: serverReadFailed)
                }
            }
    }

    @ViewBuilder private func inset(_ content: Content) -> some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            content.safeAreaBar(edge: .top, spacing: 0) {
                if !floats { DulcetReaderAccountBanner(style: .clear, serverReadFailed: serverReadFailed) }
            }
        } else {
            content.safeAreaInset(edge: .top, spacing: 0) {
                if !floats { DulcetReaderAccountBanner(serverReadFailed: serverReadFailed) }
            }
        }
    }
#endif
}

/// A horizontal shelf inside a page with side insets: the scroll view spans the page's full
/// width and keeps the inset as a content margin, so the first tile lines up with the page and
/// later tiles scroll off the screen edge instead of stopping short of it. Clipping is off so
/// tiles also pass through a television's side safe area and a focused tile's lift is whole.
struct DulcetEdgeToEdgeShelf: ViewModifier {
    let inset: CGFloat
    init(inset: CGFloat) { self.inset = inset }
    init(pageWidth: CGFloat) { inset = DulcetLibraryMetrics.horizontalInset(forWidth: pageWidth) }
    func body(content: Content) -> some View {
        content
            .modifier(DulcetScrollTouchReader())
            .contentMargins(.horizontal, inset, for: .scrollContent)
            .scrollClipDisabled()
            .padding(.horizontal, -inset)
    }
}

extension View {
    /// `hidden` while the page shows a `DulcetStateMessage` that already states the account's
    /// condition and offers its retry, so the page says it once.
    func dulcetAccountStatusBar(serverReadFailed: Bool = false, floats: Bool = false) -> some View {
        modifier(DulcetAccountStatusBar(serverReadFailed: serverReadFailed, floats: floats))
    }

    /// A line about the page that comes and goes by itself. Where fingers and pointers aim at the
    /// rows it floats at the page's foot, so it moves none of them, and the page always ends with
    /// room for it. Apple TV, which has a focus and no pointer, states it above the page.
    func dulcetPageStatus<Status: View>(keepsRoom: Bool = true, @ViewBuilder _ status: () -> Status) -> some View {
#if os(tvOS)
        modifier(DulcetTVPageStatus(status: status()))
#else
        modifier(DulcetPageStatus(keepsRoom: keepsRoom, status: status()))
#endif
    }
}

extension View {
    /// On a Mac an alert with a field opens with the keyboard in the field, as it does elsewhere by itself.
    @ViewBuilder func dulcetAlertTakesTyping(_ isPresented: Bool) -> some View {
#if os(macOS)
        task(id: isPresented) { if isPresented { await DulcetAlertField.focus() } }
#else
        self
#endif
    }
}

#if os(macOS)
@MainActor private enum DulcetAlertField {
    /// With keyboard navigation on, the alert gives the keyboard to Cancel, and a focus binding on its
    /// field changes nothing (OBSERVED on macOS 27.3).
    static func focus() async {
        for _ in 0..<50 where !Task.isCancelled {
            for sheet in NSApp.windows.compactMap(\.attachedSheet) {
                guard let field = field(in: sheet.contentView) else { continue }
                sheet.makeFirstResponder(field)
                return
            }
            try? await Task.sleep(for: .milliseconds(10))
        }
    }

    private static func field(in view: NSView?) -> NSTextField? {
        guard let view else { return nil }
        if let field = view as? NSTextField, field.isEditable { return field }
        return view.subviews.lazy.compactMap { field(in: $0) }.first
    }
}

/// A Settings pane as tall as what is in it, between `least` and `most`; past that it scrolls.
struct DulcetSettingsPaneFit: Layout {
    let width: CGFloat
    let least: CGFloat
    let most: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) -> CGSize {
        let height = subviews.first?.sizeThatFits(ProposedViewSize(width: width, height: nil)).height ?? least
        return CGSize(width: width, height: min(most, max(least, height)))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) {
        subviews.first?.place(at: bounds.origin, proposal: ProposedViewSize(bounds.size))
    }
}
#endif

struct DulcetAccountSheetClose: ViewModifier {
    @Environment(\.dulcetCloseAccount) private var close
    /// A page pushed inside the Account sheet: Back holds the leading edge alone, so Close moves
    /// to the trailing edge and the title stays centred between them.
    var pushed = false
    private var placement: ToolbarItemPlacement {
#if os(iOS)
        // Not `.confirmationAction`: it draws the item as the sheet's prominent, filled action.
        pushed ? .topBarTrailing : .cancellationAction
#else
        pushed ? .confirmationAction : .cancellationAction
#endif
    }
    func body(content: Content) -> some View {
        content.toolbar {
            if let close {
                ToolbarItem(placement: placement) {
                    Button(DulcetStrings.close, systemImage: "xmark", action: close)
                        .labelStyle(.iconOnly)
                        // The sheet's confirming action alone carries the accent.
                        .tint(.primary)
                        .accessibilityIdentifier("dulcet.account.close")
                }
            }
        }
#if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
#endif
    }
}

extension EnvironmentValues {
    var dulcetCloseAccount: (@MainActor () -> Void)? {
        get { self[DulcetCloseAccountKey.self] }
        set { self[DulcetCloseAccountKey.self] = newValue }
    }

    var dulcetOpenAccount: @MainActor () -> Void {
        get { self[DulcetOpenAccountKey.self] }
        set { self[DulcetOpenAccountKey.self] = newValue }
    }
}

extension View {
    @ViewBuilder func dulcetHideListRowSeparator() -> some View {
#if os(tvOS)
        self
#else
        self.listRowSeparator(.hidden)
#endif
    }

    /// Says how old this content is to VoiceOver. The words come and go with the connection, so they
    /// are an optional value on one view: an `if` around it would make the view again each time, and
    /// a list made again starts at its top.
    func dulcetReaderFreshness(_ freshness: DulcetReaderFreshness?) -> some View {
        let detail = freshness.flatMap { DulcetReaderCopy.freshnessLine($0) }
        return accessibilityCustomContent(
            AccessibilityCustomContentKey(Text(DulcetStrings.readerFreshness), id: "dulcet.reader.freshness"),
            detail.map { Text($0) }
        )
    }
}

/// The one status line a destination shows under its title while it has content but is offline,
/// stale, or failed to refresh: a glyph and one message in a `Label`, with "Try Again" inline
/// right after the text as a small bordered button. It has no padding of its own: the page
/// places it on its content margin (`dulcetContentMarginPadding()` outside a scroll view),
/// `DulcetSpacing.xs` under the title and `DulcetSpacing.lg` above the first row.
///
/// A page with no content shows a `DulcetStateMessage` instead, never this alone.
///
/// Destination status is ordinary content, so native bars retain their scroll-edge effects.
struct DulcetDestinationStatus: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let title: String
    var symbol = "wifi.slash"
    var identifier = "dulcet.destination.status"
    var retryIdentifier = "dulcet.destination.retry"
    var retryTitle = DulcetStrings.tryAgain
    var retryEnabled = true
    /// Over the page's content on a material, only as wide as its words, rather than across the page.
    var floats = false
    var retry: (() -> Void)?
    var body: some View {
        Group {
            if dynamicTypeSize.isAccessibilitySize {
                VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                    statusLabel
                    retryButton
                }
            } else {
                HStack(alignment: .firstTextBaseline, spacing: DulcetSpacing.sm) {
                    statusLabel
                    retryButton
                }
            }
        }
        .frame(maxWidth: floats ? nil : .infinity, alignment: .leading)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(identifier)
    }

    private var statusLabel: some View {
        Label(title, systemImage: symbol)
#if os(tvOS)
            .font(.callout)
#else
            .font(.subheadline)
#endif
            .dulcetForeground(floats ? .primaryTextOnRegularMaterial : .secondaryTextOnWindow)
            .fixedSize(horizontal: false, vertical: true)
    }

    @ViewBuilder private var retryButton: some View {
        if let retry {
            Button(retryTitle, action: retry)
#if os(tvOS)
                .buttonStyle(DulcetTVActionButtonStyle())
#else
                .buttonStyle(.bordered)
                .controlSize(.small)
#endif
                .disabled(!retryEnabled)
                .accessibilityIdentifier(retryIdentifier)
        }
    }
}

extension View {
    /// Pads the view horizontally by the content margin for the width it is given. For content
    /// outside a scroll view -- a bar over the page, a status line -- that must share the page's
    /// leading edge. Scroll content uses `.contentMargins(.horizontal, ..., for: .scrollContent)`.
    func dulcetContentMarginPadding() -> some View { modifier(DulcetContentMarginPadding()) }
}

private struct DulcetContentMarginPadding: ViewModifier {
    @State private var width: CGFloat = 0
    func body(content: Content) -> some View {
        content
            .padding(.horizontal, DulcetMetrics.contentMargin(forWidth: width))
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { width = $0 }
    }
}

struct DulcetShelfHeader: View {
    let title: String
    var identifier: String?
    /// Everything of it stands below the heading already, and a press closes it again.
    var isOpen = false
    let onSeeAll: () -> Void
    var body: some View {
#if os(tvOS)
        // A heading, not a row: focus covers the title's own width, and the tiles below keep the
        // strongest focus on the page. The system's borderless style lifts only the chevron.
        HStack {
            Button(action: onSeeAll) {
                HStack(alignment: .firstTextBaseline, spacing: DulcetSpacing.xs) {
                    Text(title).font(.title3.weight(.semibold))
                    Image(systemName: isOpen ? "chevron.down" : "chevron.forward").font(.callout.weight(.semibold))
                        .dulcetForeground(.secondaryTextOnWindow)
                }
            }
            .buttonStyle(DulcetTVHeadingButtonStyle())
            .modifier(DulcetShelfHeaderAccessibility(title: title, identifier: identifier))
            Spacer(minLength: 0)
        }
        .padding(.top, DulcetSpacing.sm)
        .padding(.bottom, DulcetSpacing.xs)
#else
        Button(action: onSeeAll) {
            HStack(alignment: .firstTextBaseline) {
                Text(title).font(.title2.bold()).dulcetForeground(.primaryTextOnWindow)
                    .multilineTextAlignment(.leading)
                Image(systemName: "chevron.forward").font(.subheadline.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnWindow)
                Spacer(minLength: DulcetSpacing.xs)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .modifier(DulcetShelfHeaderAccessibility(title: title, identifier: identifier))
#endif
    }
}

#if os(tvOS)
/// A plain heading at rest, a light capsule around just its words on focus. The negative margin
/// keeps the words on the page's inset, aligned with the tiles below.
private struct DulcetTVHeadingButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View { Label(configuration: configuration) }
    private struct Label: View {
        let configuration: Configuration
        @Environment(\.isFocused) private var focused
        @Environment(\.colorScheme) private var pageScheme
        var body: some View {
            configuration.label
                // Dark words on the light capsule when focused; the page's own at rest.
                .environment(\.colorScheme, focused ? .light : pageScheme)
                .padding(.horizontal, DulcetSpacing.sm)
                .padding(.vertical, DulcetSpacing.xxs)
                .background(focused ? Color.white : Color.clear, in: Capsule())
                .padding(.horizontal, -DulcetSpacing.sm)
                .scaleEffect(focused ? 1.04 : 1, anchor: .leading)
                .animation(.easeOut(duration: 0.16), value: focused)
        }
    }
}
#endif

private struct DulcetShelfHeaderAccessibility: ViewModifier {
    let title: String
    let identifier: String?
    func body(content: Content) -> some View {
        content
        .accessibilityLabel(DulcetStrings.readerRowAccessibility(title, DulcetStrings.readerSeeAll))
        .accessibilityIdentifier(identifier ?? "dulcet.shelf.seeAll")
        .accessibilityAddTraits(.isHeader)
    }
}

struct DulcetPlaybackSettingsPage: View {
    @Bindable var store: DulcetPresentationStore
    var body: some View {
        sections
            .dulcetNavigationTitle(DulcetStrings.playbackSettings, keepsTVNavigationBar: true)
            .accessibilityIdentifier("dulcet.settings.playback")
            .modifier(DulcetAccountSheetClose(pushed: true))
    }

    @ViewBuilder
    private var sections: some View {
#if os(tvOS)
        DulcetTVFormPage {
            DulcetStreamingQualitySection(store: store)
            DulcetDolbyAtmosSection(store: store)
            DulcetSoundCheckSection()
            DulcetCrossfadeSection(store: store)
        }
#else
        Form {
            DulcetStreamingQualitySection(store: store)
            DulcetDolbyAtmosSection(store: store)
            DulcetSoundCheckSection()
            DulcetCrossfadeSection(store: store)
#if os(iOS)
            if DulcetSiriRow.isAllowedToAsk { Section { DulcetSiriRow() } }
#endif
        }
#if os(macOS)
        .formStyle(.grouped)
        .fixedSize(horizontal: false, vertical: true)
#endif
#endif
    }
}

struct DulcetDownloadsStoragePage: View {
    @Bindable var store: DulcetPresentationStore
    var body: some View {
        Form { DulcetOfflineLibrarySection(store: store) }
#if os(macOS)
            .formStyle(.grouped)
            .fixedSize(horizontal: false, vertical: true)
#endif
            .navigationTitle(DulcetStrings.downloadsStorage)
            .accessibilityIdentifier("dulcet.settings.downloadsStorage")
            .modifier(DulcetAccountSheetClose(pushed: true))
    }
}
/// Shared collection geometry for reader and My Library grids.
struct DulcetArtworkGrid<Item: Identifiable, Content: View>: View {
    @Environment(\.dynamicTypeSize) private var textSize
    @State private var contentWidth: CGFloat?
    let items: [Item]
    let width: CGFloat
    @ViewBuilder let tile: (Item, Int, CGFloat) -> Content
    var body: some View {
        // List rows and scrolling pages have different insets. Start with the page proposal,
        // then use this full-width frame's actual proposal, independent of cover sizes.
        let available = contentWidth ?? max(0, width - 2 * DulcetLibraryMetrics.horizontalInset(forWidth: width))
#if os(tvOS)
        // A lifted tile grows about 6.5 percent per side, so the gutter leaves its neighbour a gap
        // and the rows leave room between its moved caption and the next row's art.
        let gutter = DulcetSpacing.xl
        let count = max(1, Int(available / 280))
        let size = max(40, (available - CGFloat(count - 1) * gutter) / CGFloat(count))
        let columns = Array(repeating: GridItem(.flexible(), spacing: gutter, alignment: .topLeading), count: count)
        let rowSpacing = DulcetSpacing.xl + DulcetSpacing.xs
#else
        let grid = DulcetResponsiveGridLayout.covers(
            availableWidth: available, compact: width < 600, accessibility: textSize.isAccessibilitySize
        )
        let size = grid.tileWidth
        let columns = grid.gridItems
        let rowSpacing = DulcetSpacing.lg
#endif
        LazyVGrid(columns: columns, alignment: .leading, spacing: rowSpacing) {
            ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
                tile(item, index, size)
            }
        }
#if !os(tvOS)
        // The columns are fixed, and a frame with no minimum is never narrower than what it holds:
        // without the zero, a page that narrows keeps measuring the columns it had when it was wide.
        .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
        .onGeometryChange(for: CGFloat.self) { proxy in proxy.size.width } action: { value in
            if value.isFinite { contentWidth = max(0, value) }
        }
#endif
    }
}

#endif
