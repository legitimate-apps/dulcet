#if os(macOS) || os(iOS) || os(tvOS)
#if os(macOS)
import AppKit
#endif
import SwiftUI

enum DulcetAccountConnectionFocus: String, Sendable {
    case serverAddress
    case connectionHTTPSAddress
    case username
    case password
    case allowLocalHTTP
    case primaryAction
    case tryAgain

    /// A text field or secure field, which takes focus whatever the keyboard-navigation setting.
    var editsText: Bool {
        switch self {
        case .serverAddress, .connectionHTTPSAddress, .username, .password: true
        case .allowLocalHTTP, .primaryAction, .tryAgain: false
        }
    }

    /// Where focus goes when a connection fails: to the field the person has to change when the
    /// failure names one, as a system sign-in form returns to Password after a wrong password;
    /// otherwise to the retry. A TV brings up its fields under the retry only for a refused password, so it focuses the retry otherwise.
    static func after(_ failure: DulcetAccountFailureKind, fieldsShown: Bool) -> Self {
        switch failure {
        case .invalidCredentials: return .password
        case .invalidServerURL: return fieldsShown ? .serverAddress : .tryAgain
        default: return .tryAgain
        }
    }
}

struct DulcetAccountConnectionView: View {
    @Bindable var store: DulcetPresentationStore
    @FocusState private var focusedControl: DulcetAccountConnectionFocus?
    /// The Connections control the remote holds: a route's Remove (its route id) or the address
    /// field (the empty string). Removing the focused route hands focus to its neighbour.
    @FocusState private var focusedConnectionControl: String?
#if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
#endif
#if os(macOS)
    /// Set by the Settings window's Account pane: the height its form scrolls within.
    @Environment(\.dulcetIsSettingsPane) private var isSettingsPane
#endif
    @State private var lastSubmissionTimestamp: TimeInterval?
    /// Bumped by the primary action. Reconnect pressed during a timer retry replaces the retry
    /// with the person's own attempt, whose snapshot can equal the retry's; this draws it anyway.
    @State private var primaryActionCount = 0
    @State private var connectionState: DulcetConnectionsState?
    @State private var connectionHTTPSAddress = ""
    @State private var enrollingConnections = false
    @State private var connectionEnrollmentID: UUID?
    @State private var connectionObservation: (any DulcetAccountConnectOperation)?
#if os(tvOS)
    @Namespace private var accountFocusScope
    @Environment(DulcetArrivalFocus.self) private var arrivalFocus: DulcetArrivalFocus?
#endif
    /// Once a sign-in was refused, its fields stand with that at the top, and stay there while this page is open.
    @State private var fieldsWereFirst = false
    private var fieldsComeFirst: Bool { fieldsWereFirst || refusalNeedsFields }
    private var refusalNeedsFields: Bool {
#if os(tvOS)
        isRefused
#else
        // A removed device comes back sooner by another one: that row stands at the top.
        isRefused && preferredFocus(for: shownConnection) == .password
#endif
    }
    @State private var showingSignOutConfirmation = false
    /// The address was changed since the last Sign In: what was wrong with it isn't said any longer.
    @State private var addressIsCorrected = false
#if os(macOS)
    @State private var windowAnchor = DulcetAccountWindowAnchor()
#endif

    // Deterministic presentation captures opt out because their artifact contract represents a
    // resting surface, while the shipping view keeps automatic keyboard focus enabled by default.
    private let allowsProgrammaticFocus: Bool
    private let focusDidChange: (@MainActor (DulcetAccountConnectionFocus?) -> Void)?

    init(
        store: DulcetPresentationStore,
        allowsProgrammaticFocus: Bool = true,
        focusDidChange: (@MainActor (DulcetAccountConnectionFocus?) -> Void)? = nil
    ) {
        self.store = store
        self.allowsProgrammaticFocus = allowsProgrammaticFocus
        self.focusDidChange = focusDidChange
    }

    private var primaryFocus: DulcetAccountConnectionFocus {
        if case .failed = store.snapshot.accountConnection { return .tryAgain }
        return .primaryAction
    }

    private var isFailure: Bool {
        if case .failed = store.snapshot.accountConnection { return true }
        return false
    }

    /// The status this page draws: the snapshot's, except that a timer retry of the saved account
    /// is drawn as that saved, offline account (``DulcetPresentationStore/quietReconnectServerName``).
    private var shownConnection: DulcetAccountConnectionStatus {
        _ = primaryActionCount
        if case .connecting = store.snapshot.accountConnection,
           let serverName = store.quietReconnectServerName {
            return .saved(serverName: serverName)
        }
        return store.snapshot.accountConnection
    }

    private var isConnecting: Bool {
        if case .connecting = shownConnection { return true }
        return false
    }

    private var showsLocalHTTPConsent: Bool {
        store.accountServerURL.trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased().hasPrefix("http://")
    }

    /// Nobody is signed in here, nothing is saved, and nothing is on its way.
    private var isSignedOut: Bool {
        guard store.snapshot.accountRemoval == .idle, !store.isDemoGuest else { return false }
        switch shownConnection { case .idle, .failed: return true; case .saved, .connecting, .connected: return false }
    }

    private var isRefused: Bool { store.offersSignOutWhileRefused }

#if os(tvOS)
    private var tvSignOutSection: some View {
        Section {
            // An ordinary row: the system's destructive row draws dim text on Apple TV,
            // which reads as disabled. The confirmation's own button stays destructive.
            Button {
                showingSignOutConfirmation = true
            } label: {
                Label {
                    Text(DulcetStrings.signOut)
                } icon: {
                    Image(systemName: "rectangle.portrait.and.arrow.right")
                        .dulcetForeground(.dangerIconOnWindow)
                }
            }
            .accessibilityIdentifier("dulcet.account.signOut")
        }
    }
#endif

    private var savedServerName: String? {
        if case let .saved(serverName) = shownConnection { return serverName }
        return nil
    }

    private var primaryActionTitle: String {
        switch shownConnection {
        case .connecting: DulcetStrings.cancel
        case let .failed(failure):
            switch failure.kind {
            case .invalidCredentials, .deviceRemoved: DulcetStrings.signInAgain
            case .transportUnreachable, .transportTimeout: DulcetStrings.tryAgain
            case .serverIdentityChanged: store.canTrySavedSignIn ? DulcetStrings.tryAgain : DulcetStrings.signIn
            default: DulcetStrings.signIn
            }
        case .saved: DulcetStrings.reconnect
        default: DulcetStrings.signIn
        }
    }

    private var signOutConfirmationTitle: String {
        if case let .connected(account) = store.snapshot.accountConnection {
            return DulcetStrings.signOutConfirmationTitle(DulcetServerAddressDisplay.text(account.normalizedServerURL))
        }
        // It is about the account that is open here, whatever address stands in the form.
        if let open = store.savedServers.first(where: \.isActive) {
            return DulcetStrings.signOutConfirmationTitle(DulcetServerAddressDisplay.text(open.serverURL))
        }
        return DulcetStrings.signOutConfirmationTitle
    }

    /// Whether this page may move focus for itself. On Apple TV a person moving along the
    /// section bar keeps focus on the bar, as every other section does: Account claims focus
    /// only on an arrival the shell still offers (launch, or a change the app made) or once
    /// focus is already inside the page. Without this, landing on Account from the bar pulled
    /// focus to Reconnect and the bar could no longer be walked past it.
    private var mayMoveFocus: Bool {
        guard allowsProgrammaticFocus else { return false }
#if os(tvOS)
        if let arrivalFocus, arrivalFocus.barHoldsFocus, !arrivalFocus.pending { return false }
#endif
        return true
    }

    private func setInitialFocusIfNeeded() {
        guard mayMoveFocus else { return }
#if !os(macOS)
        guard focusedControl == nil else { return }
#endif
#if os(iOS)
        // On a phone this form is a tab. Focusing a field on arrival raises the keyboard over
        // the tab bar every time the tab is chosen, so a compact window waits for a tap.
        // A refused password is what brings somebody here: its field is the one thing to do.
        guard horizontalSizeClass != .compact || refusalNeedsFields else { return }
#endif
        // AppKit has already selected the window's first key view, the address, with its text
        // selected; moveFocus hands that editor back when the policy's control cannot hold focus.
        let target = preferredFocus(for: shownConnection)
#if os(macOS)
        // The Mac's deferred appearance move is observed by onChange. Publishing the request
        // here can let a keyboard event reach the window before SwiftUI installs the key view.
        moveFocus(to: target)
#else
        // onChange does not replay focus assigned during the first appearance.
        let initialFocus = moveFocus(to: target)
        focusDidChange?(initialFocus)
#endif
    }

    /// Every focus move this view makes goes through here. On a Mac without Full Keyboard Access
    /// (the macOS default) a button or toggle cannot take focus, and asking SwiftUI for one leaves
    /// selected whatever editor AppKit or SwiftUI chose instead, often the address. The move then
    /// rests on no control and resigns the window's text editor, as moving to the button would.
    /// A field is focused in either mode. Returns the control actually asked for.
    @discardableResult
    private func moveFocus(to target: DulcetAccountConnectionFocus?) -> DulcetAccountConnectionFocus? {
#if os(macOS)
        if let wanted = target, !wanted.editsText, !NSApplication.shared.isFullKeyboardAccessEnabled {
            if let window = windowAnchor.view?.window,
               let editor = window.firstResponder as? NSTextView, editor.isFieldEditor {
                window.makeFirstResponder(nil)
            }
            focusedControl = nil
            return nil
        }
        // SwiftUI moves its own focus inside the hosting view, but only once AppKit's first
        // responder is in that view. A window whose first responder is still the window itself
        // (no key view chosen yet) left the focus value on the primary action while Shift-Tab
        // started from the window and landed on the primary action again (run 44653568144;
        // the passing run 44694813092 had made the hosting view first responder first).
        if target != nil, let anchorView = windowAnchor.view, let window = anchorView.window,
           window.firstResponder === window, let host = Self.enclosingHostingView(of: anchorView) {
            window.makeFirstResponder(host)
        }
#endif
        focusedControl = target
#if os(macOS)
        if target == .password { focusPasswordField() }
#endif
        return target
    }

#if os(macOS)
    /// In the Settings window the focus value alone leaves the keyboard with the window (OBSERVED on macOS 27.3).
    private func focusPasswordField() {
        Task { @MainActor in
            for _ in 0..<20 {
                guard focusedControl == .password || focusedControl == nil, let anchor = windowAnchor.view, let window = anchor.window,
                      !(window.firstResponder is NSTextView) else { return }
                if let field = Self.secureField(in: Self.enclosingHostingView(of: anchor)), field.isEnabled { window.makeFirstResponder(field) }
                try? await Task.sleep(for: .milliseconds(25))
            }
        }
    }

    private static func secureField(in view: NSView?) -> NSSecureTextField? {
        guard let view else { return nil }
        return view as? NSSecureTextField ?? view.subviews.lazy.compactMap { secureField(in: $0) }.first
    }

    /// The SwiftUI hosting view this form is drawn in: the nearest `NSHostingView` above `view`.
    private static func enclosingHostingView(of view: NSView) -> NSView? {
        var current = view.superview
        while let candidate = current {
            if String(describing: type(of: candidate)).hasPrefix("NSHostingView") { return candidate }
            current = candidate.superview
        }
        return nil
    }
#endif

    var body: some View {
        accountSurface
#if os(macOS)
        // The reader only finds the window. On macOS 27.0 SwiftUI gave this platform view its
        // own Full Keyboard Access stop between Password and the primary action, a stop with no
        // visible control (nightly 44116554952, accountConnectKeyboardTraversal...). Unfocusable
        // and refusing first responder, it keeps out of the key loop and the accessibility tree.
        // Not .hidden(): that drops the platform view, and with it the window.
        .background(
            DulcetAccountWindowReader(anchor: windowAnchor)
                .focusable(false)
                .accessibilityHidden(true)
        )
#endif
        .modifier(DulcetAccountSheetClose())
        .background(Color.dulcetWindow)
#if os(iOS)
        .modifier(DulcetSupportRefresh(support: store.support))
        .modifier(DulcetServerAdminLook(store: store))
#endif
#if os(tvOS)
        .dulcetForeground(.primaryTextOnWindow)
        .toolbar(.visible, for: .tabBar)
#endif
        // The television title scrolls with the form; a pinned title can meet a section
        // header when focus scrolls a long failure form upward.
#if os(tvOS)
        .dulcetNavigationTitle(DulcetStrings.accountSection, keepsTVNavigationBar: false)
#else
        .dulcetNavigationTitle(DulcetStrings.accountSection, keepsTVNavigationBar: true)
#endif
#if os(iOS)
        .toolbar {
            if !store.snapshot.accountConnection.isConnected {
                ToolbarItem(placement: .confirmationAction) {
                    Button(primaryActionTitle) {
                        performAccountPrimaryAction()
                    }
                    .disabled(!isConnecting && !canSubmit && !canTrySavedSignIn)
                    .keyboardShortcut(.defaultAction)
                    .accessibilityIdentifier("dulcet.account-connect.primary-action")
                    .focused($focusedControl, equals: primaryFocus)
                }
            }
        }
#endif
#if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
#endif
#if os(iOS)
        // Either scroll direction dismisses input without requiring a downward sheet drag.
        .scrollDismissesKeyboard(.immediately)
#endif
#if os(macOS)
        .toolbarTitleDisplayMode(.inline)
        .dulcetOnExitCommand {
            if isConnecting { store.cancelAccountConnection() }
        }
#else
        .dulcetOnExitCommand(perform: isConnecting ? { store.cancelAccountConnection() } : nil)
#endif
        .onAppear {
#if os(macOS)
            // AppKit selects its first key view while ordering the window, before SwiftUI's
            // focus policy runs. Apply that policy after attachment even if the automatic
            // selection has already published a field. onAppear does not reclaim an editor
            // when this existing window becomes key again.
            DispatchQueue.main.async { setInitialFocusIfNeeded() }
#else
            setInitialFocusIfNeeded()
#endif
        }
        .onChange(of: refusalNeedsFields, initial: true) { _, needed in if needed { fieldsWereFirst = true } }
        // A timer retry draws no change here, so it moves no focus.
        .onChange(of: shownConnection) { previous, current in
            guard mayMoveFocus else { return }
            switch (previous, current) {
            case (_, .connecting):
                // The primary action keeps both its view and focus identity while its behavior
                // changes from Connect to Cancel, so there is no replacement control to focus.
                break
            case (.connecting, .idle):
                moveFocus(to: .primaryAction)
            case (.connecting, .saved), (_, .saved):
                moveFocus(to: .primaryAction)
            case let (_, .failed(failure)):
                let target = DulcetAccountConnectionFocus.after(failure.kind, fieldsShown: Self.showsFieldsOnFailure)
                // The field takes the cursor once it is no longer disabled, and has come up to its place.
                if target == .password { DispatchQueue.main.async { moveFocus(to: target) }; return }
                moveFocus(to: target)
            case (_, .connected):
                moveFocus(to: nil)
            case (_, .idle):
                moveFocus(to: preferredFocus(for: current))
            }
        }
        .onChange(of: focusedControl) { _, current in
            focusDidChange?(current)
        }
        .modifier(DulcetAccountJoining(store: store, isSignedOut: isSignedOut) { moveFocus(to: store.accountUsername.isEmpty ? .username : .password) })
        .alert(DulcetStrings.plainHTTPOfferTitle, isPresented: Binding(
            // Both buttons answer; Escape and the remote's Back are Cancel.
            get: { store.plainHTTPOffer != nil && asksHere }, set: { _ in }
        ), presenting: store.plainHTTPOffer) { _ in
            Button(DulcetStrings.plainHTTPOfferConnect) { store.answerPlainHTTPOffer(connect: true) }
                .accessibilityIdentifier("dulcet.account.plain-http.connect")
            Button(DulcetStrings.cancel, role: .cancel) { store.answerPlainHTTPOffer(connect: false) }
        } message: { Text(DulcetStrings.plainHTTPOfferBody($0)) }
        .confirmationDialog(
            signOutConfirmationTitle,
            isPresented: $showingSignOutConfirmation,
            titleVisibility: .visible
        ) {
            Button(DulcetStrings.signOut, role: .destructive) {
                store.removeAccount()
            }
            Button(DulcetStrings.cancel, role: .cancel) {}.dulcetDefaultActionShortcut()
        } message: {
            let downloads = store.downloadsOfAccount
            if downloads > 0 { Text(DulcetStrings.signOutConfirmationBody(downloads: downloads)) }
        }
    }

    /// The connected server's product name ("Navidrome"), as the card above the list shows it.
    private var connectedServerName: String? {
        if case let .connected(account) = store.snapshot.accountConnection { return account.serverName }
        return nil
    }

#if os(tvOS)
    /// Saved servers as Apple TV Settings lists them: a secondary-text header above the group and
    /// each server, then Add Server, as its own full-width focusable row. Only a live session
    /// marks a server as the one in use (``DulcetSavedServerRow``).
    @ViewBuilder
    private var savedServerSection: some View {
        if !store.savedServers.isEmpty {
            Section {
                ForEach(store.savedServers) { server in
                    let row = DulcetSavedServerRow(server, connection: shownConnection)
                    Button {
                        store.selectSavedServer(server.id)
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(row.text.title)
                                if !row.text.subtitle.isEmpty {
                                    // No colour of its own: a focused row's platter turns
                                    // light and the system restyles the whole label for it.
                                    Text(row.text.subtitle)
                                        .font(.caption)
                                        .lineLimit(1)
                                        .truncationMode(.middle)
                                }
                            }
                            Spacer()
                            if row.isSelected {
                                Image(systemName: "checkmark")
                                    .accessibilityLabel(DulcetStrings.currentServer)
                            }
                        }
                    }
                    .accessibilityIdentifier("dulcet.account.server.\(server.id)")
                    .disabled(isConnecting)
                }
                Button {
                    store.addServer()
                } label: {
                    Label(DulcetStrings.addServer, systemImage: "plus")
                }
                .accessibilityIdentifier("dulcet.account.add-server")
                .disabled(isConnecting)
            } header: {
                Text(DulcetStrings.savedServers)
            }
        }
    }
#else
    /// Saved servers, one row each under a system section header, with Add Server as a tinted
    /// action row after them.
    @ViewBuilder
    private var savedServerSection: some View {
        if !store.savedServers.isEmpty {
            Section {
                ForEach(store.savedServers) { server in
                    Button {
                        store.selectSavedServer(server.id)
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                let text = DulcetSavedServerRowText(server, connectedName: connectedServerName)
                                Text(text.title)
                                    .dulcetForeground(.primaryTextOnControl)
#if os(iOS)
                                if dynamicTypeSize.isAccessibilitySize {
                                    // Who and where on lines of their own, from the leading edge, the
                                    // address breaking only after a "." or ":": as one centred line
                                    // it wrapped as "dulcet- / admin · / 127.0.0.1:49 / 322" (round 11).
                                    ForEach(text.subtitleLines, id: \.self) { line in
                                        Text(DulcetServerAddressDisplay.breakable(line))
                                            .font(.subheadline)
                                            .dulcetForeground(.secondaryTextOnControl)
                                            .multilineTextAlignment(.leading)
                                            .frame(maxWidth: .infinity, alignment: .leading)
                                            .accessibilityLabel(line)
                                    }
                                } else {
                                    Text(text.subtitle)
                                        .font(.subheadline)
                                        .dulcetForeground(.secondaryTextOnControl)
                                        .lineLimit(1)
                                        .truncationMode(.middle)
                                }
#else
                                Text(text.subtitle)
                                    .font(.subheadline)
                                    .dulcetForeground(.secondaryTextOnControl)
                                    .lineLimit(1)
                                    .truncationMode(.middle)
#endif
                            }
                            Spacer()
                            if server.isActive {
                                Image(systemName: "checkmark")
                                    .dulcetForeground(.accentIconOnWindow)
                                    .accessibilityLabel(DulcetStrings.currentServer)
                            }
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.borderless)
                    .accessibilityIdentifier("dulcet.account.server.\(server.id)")
                    .disabled(isConnecting)
                }
                Button {
                    store.addServer()
                } label: {
                    Label(DulcetStrings.addServer, systemImage: "plus")
                        .dulcetForeground(.accentTextOnWindow)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.borderless)
                .accessibilityIdentifier("dulcet.account.add-server")
                .disabled(isConnecting)
            } header: {
                Text(DulcetStrings.savedServers)
            }
        }
    }
#endif

    /// The connections control in the native grouped style: routes as rows, the HTTPS address
    /// as a field row, actions as row buttons and the privacy note as the footer. iPhone, iPad
    /// and TV reach it as a page from the account, like Playback; a Mac Settings pane has no
    /// navigation stack, so it shows the section inline. It drives the same manager, state and
    /// identifiers wherever it appears.
    @ViewBuilder
    private var connectionsFormSection: some View {
        if let manager = store.connectionsManager, manager.currentAccountID != nil {
#if os(macOS)
            connectionsControls(manager)
#else
            Section {
                NavigationLink {
                    // On the form: until it has read them this page has no row a task could hang on.
#if os(tvOS)
                    connectionsKept(Form {
                        Section {
                            Text(DulcetStrings.connectionsTitle)
                                .font(.title2.weight(.semibold))
                                .dulcetForeground(.primaryTextOnWindow)
                                .frame(maxWidth: .infinity)
                                .listRowBackground(Color.clear)
                        }
                        connectionsControls(manager)
                    }, by: manager)
                    .frame(maxWidth: 1200)
                    .frame(maxWidth: .infinity)
                    .background(DulcetTVStationaryTabBar())
                    .toolbar(.visible, for: .tabBar)
                    .dulcetNavigationTitle(DulcetStrings.connectionsTitle, keepsTVNavigationBar: false)
                    .accessibilityIdentifier("dulcet.connections")
#else
                    connectionsKept(Form { connectionsControls(manager) }, by: manager)
                        .formStyle(.grouped)
                        .navigationTitle(DulcetStrings.connectionsTitle)
                        .modifier(DulcetAccountSheetClose(pushed: true))
                        .accessibilityIdentifier("dulcet.connections")
#endif
                } label: {
                    Label(DulcetStrings.connectionsTitle, systemImage: "network")
                }
                .accessibilityIdentifier("dulcet.account.connections")
                .dulcetAccessibilityNavigationRowInsets()
            }
#endif
        }
    }

    /// `inline` is the signed-out Apple TV form, where the section sits among the sign-in rows
    /// and needs its own header; its page form takes the title from the page. On a page the
    /// controls read as Settings does: the automatic/offline state, the routes as one group, and
    /// the add form as its own group with the privacy note under it.
    private func connectionsControls(_ manager: any DulcetAccountConnectionsManaging, inline: Bool = false) -> some View {
#if !os(macOS)
        connectionsRows(manager, inline: inline)
#else
        connectionsKept(connectionsRows(manager, inline: inline), by: manager)
#endif
    }

    /// Reads the routes when `content` appears and follows them while it shows.
    private func connectionsKept(_ content: some View, by manager: any DulcetAccountConnectionsManaging) -> some View {
        content
        .task(id: manager.currentAccountID) {
            connectionEnrollmentID = nil
            enrollingConnections = false
            connectionHTTPSAddress = ""
            connectionState = manager.restore()
            connectionObservation?.cancel()
            connectionObservation = manager.observeSelection {
                connectionState = manager.restore().map { refreshed in
                    connectionState?.mergingRuntimeRefresh(refreshed) ?? refreshed
                }
            }
        }
        .onDisappear {
            connectionObservation?.cancel()
            connectionObservation = nil
        }
    }

    private func connectionsRows(_ manager: any DulcetAccountConnectionsManaging, inline: Bool) -> some View {
        Group {
#if os(tvOS)
            if store.librarySession?.mode == .deviceOnly || store.librarySession?.connectionFailure != nil {
                Section {
                    Label(DulcetStrings.readerPageServerUnreachable, systemImage: "wifi.slash")
                        .font(.callout)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .focusable(false)
                        .listRowBackground(Color.clear)
                        .accessibilityIdentifier("dulcet.connections.unreachable")
                }
            }
#endif
            if let connectionState, connectionState.ownership.accountID == manager.currentAccountID {
                let routes = connectionState.routes.filter { !$0.removed }
                let offline = connectionState.enrolled && !connectionState.routes.contains(where: { $0.selected && ($0.verifiedAtEnrollment || $0.checkResult == "Ready") && !$0.removed })
                if connectionState.enrolled {
                    Section {
                        Text(DulcetStrings.connectionsAutomatic)
                            .font(.subheadline)
                            .dulcetForeground(.secondaryTextOnControl)
                            .accessibilityIdentifier("dulcet.connections.automatic")
                        if offline {
                            HStack(alignment: .firstTextBaseline) {
                                Image(systemName: "arrow.down.circle").accessibilityHidden(true)
                                Text(DulcetStrings.connectionsOfflineDownloads)
                                    .accessibilityIdentifier("dulcet.connections.offline")
                            }
                        }
                    } header: {
                        connectionsHeader(inline: inline)
                    }
                }
#if os(iOS)
                // Before HTTPS is added there are no routes, only the address signed in with.
                if routes.isEmpty {
                    Section {
                        Text(connectionState.ownership.anchorURL)
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .textSelection(.enabled)
                            .accessibilityIdentifier("dulcet.connections.current")
                    }
                }
#endif
                if !routes.isEmpty {
                    Section {
                        ForEach(Array(routes.enumerated()), id: \.element.id) { index, route in
                            // The next focus after this route goes: the route below, else the one
                            // above, else the address field.
                            let neighbour = index + 1 < routes.count ? routes[index + 1].id : (index > 0 ? routes[index - 1].id : "")
                            connectionRouteRows(route, manager: manager, ownership: connectionState.ownership, neighbour: neighbour)
                        }
                    } header: {
                        if !connectionState.enrolled { connectionsHeader(inline: inline) }
                    }
                }
                Section {
                    if let error = connectionState.error {
                        HStack(alignment: .firstTextBaseline) {
                            Image(systemName: "exclamationmark.triangle.fill")
                                .dulcetForeground(.dangerIconOnTint)
                                .accessibilityHidden(true)
                            Text(error).accessibilityIdentifier("dulcet.connections.error")
                        }
                    }
#if os(macOS)
                    // A Mac form row reads as a field only with its edge and a prompt in it; bare,
                    // the label sat alone and read as static text.
                    TextField(text: $connectionHTTPSAddress, prompt: Text(DulcetStrings.serverAddressPlaceholder)) {
                        Text(DulcetStrings.connectionHTTPSAddress)
                    }
                    .textFieldStyle(.roundedBorder)
                    .dulcetCredentialInput(.serverAddress)
                    // The saved-account primary action uses this same focus state. Let a click
                    // here relinquish that request, so a form update cannot reclaim the editor
                    // partway through entering a new HTTPS route while disconnected.
                    .focused($focusedControl, equals: .connectionHTTPSAddress)
                    .accessibilityIdentifier("dulcet.connections.https-address")
#elseif os(tvOS)
                    DulcetTVConnectionsAddressField(text: $connectionHTTPSAddress, focusedControl: $focusedConnectionControl)
#else
                    TextField(DulcetStrings.connectionHTTPSAddress, text: $connectionHTTPSAddress)
                        .dulcetCredentialInput(.serverAddress)
                        .focused($focusedConnectionControl, equals: "")
                        .accessibilityIdentifier("dulcet.connections.https-address")
#endif
                    connectionsActionRow {
                        Button(connectionState.canUpgrade && !connectionState.enrolled ? DulcetStrings.upgradeConnectionHTTPS : DulcetStrings.addHTTPSConnection) { enrollConnections(manager, url: connectionHTTPSAddress) }
                            .disabled(!DulcetConnectionsEnrollmentInput.canSubmit(address: connectionHTTPSAddress, enrolling: enrollingConnections))
                            .accessibilityIdentifier(connectionState.canUpgrade && !connectionState.enrolled ? "dulcet.connections.upgrade" : "dulcet.connections.add")
                    }
                    if connectionState.verificationAddress != nil {
                        connectionsActionRow {
                            Button(DulcetStrings.verifyConnections) { enrollConnections(manager, url: nil) }
                                .disabled(enrollingConnections)
                                .accessibilityIdentifier("dulcet.connections.verify")
                        }
                    }
                    if enrollingConnections { ProgressView().accessibilityIdentifier("dulcet.connections.verifying") }
                } header: {
                    if !connectionState.enrolled && routes.isEmpty { connectionsHeader(inline: inline) }
                }
            } else {
                Section {
                    if enrollingConnections { ProgressView().accessibilityIdentifier("dulcet.connections.verifying") }
                } header: {
                    connectionsHeader(inline: inline)
                }
            }
        }
    }

    /// The first group's header: the section name inline in the Mac pane and the signed-out TV
    /// form; on a page the page title already names it.
    @ViewBuilder
    private func connectionsHeader(inline: Bool) -> some View {
#if os(macOS)
        Text(DulcetStrings.connectionsTitle)
#else
        if inline {
            Text(DulcetStrings.connectionsTitle)
                .accessibilityIdentifier("dulcet.connections")
        }
#endif
    }

    /// One route: its name, state, address and last check as separate texts (each keeps its own
    /// identifier; a combined element would hide the status from assistive tools), then its
    /// Local Network link when access was denied, then Remove.
    @ViewBuilder
    private func connectionRouteRows(_ route: DulcetConnectionRow, manager: any DulcetAccountConnectionsManaging, ownership: DulcetConnectionOwnership, neighbour: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Image(systemName: route.statusText == DulcetStrings.connectionDifferentServer ? "exclamationmark.triangle.fill" : (route.selected ? "lock.fill" : "lock"))
                .dulcetForeground(route.selected ? .accentIconOnWindow : .secondaryTextOnControl)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                // A route without a label is named by its address, shown once.
                if let label = route.label {
                    Text(label)
                        .accessibilityIdentifier("dulcet.connections.label.\(route.id)")
                } else {
                    Text(route.address)
                        .accessibilityIdentifier("dulcet.connections.address.\(route.id)")
                }
                Text(route.statusText)
                    .font(.subheadline)
                    .dulcetForeground(route.selected ? .accentTextOnWindow : .secondaryTextOnControl)
                    .accessibilityIdentifier("dulcet.connections.status.\(route.id)")
                if route.label != nil {
                    Text(route.address)
                        .font(.footnote)
                        .dulcetForeground(.secondaryTextOnControl)
                        .lineLimit(1)
                        .truncationMode(.middle)
                        .accessibilityIdentifier("dulcet.connections.address.\(route.id)")
                }
                if let checkedAt = route.checkedAt {
                    Text(DulcetStrings.connectionLastChecked(checkedAt.formatted(date: .abbreviated, time: .shortened)))
                        .font(.footnote)
                        .dulcetForeground(.secondaryTextOnControl)
                        .accessibilityIdentifier("dulcet.connections.checked.\(route.id)")
                }
            }
        }
#if !os(tvOS)
        if route.localNetworkAccessDenied, let settings = DulcetLinks.localNetworkSettings {
            Link(DulcetStrings.openLocalNetworkSettings, destination: settings)
                .accessibilityIdentifier("dulcet.connections.local-network-settings.\(route.id)")
        }
#endif
        Button(DulcetStrings.removeConnection, role: .destructive) {
            self.connectionState = manager.remove(ownership: ownership, routeID: route.id)
#if os(tvOS)
            // A removed focused button leaves the remote to the system, which falls back to the
            // tab bar, where moving changes tabs. Keep the remote on this page instead.
            if focusedConnectionControl == route.id { focusedConnectionControl = neighbour }
#endif
        }
        .focused($focusedConnectionControl, equals: route.id)
        .accessibilityLabel(DulcetStrings.removeConnectionNamed(route.label ?? route.address))
        .accessibilityIdentifier("dulcet.connections.remove.\(route.id)")
    }

    /// A Mac Settings form puts a row's action at its trailing edge; elsewhere the action is the
    /// row itself.
    @ViewBuilder
    private func connectionsActionRow<Action: View>(@ViewBuilder _ action: () -> Action) -> some View {
#if os(macOS)
        HStack {
            Spacer()
            action()
        }
#else
        action()
#endif
    }

    private func enrollConnections(_ manager: any DulcetAccountConnectionsManaging, url: String?) {
        guard let owner = connectionState?.ownership, owner == manager.currentOwnership else { return }
        let enrollmentID = UUID()
        connectionEnrollmentID = enrollmentID
        connectionState = connectionState?.clearingOperationError()
        enrollingConnections = true
        manager.enroll(ownership: owner, httpsURL: url) { result in
            guard connectionEnrollmentID == enrollmentID, manager.currentOwnership == owner else { return }
            connectionState = result
            // A completed Add or Upgrade has taken the address; a refusal keeps it to correct.
            if httpsAddressAccepted(result, url: url) { connectionHTTPSAddress = "" }
            enrollingConnections = false
            connectionEnrollmentID = nil
        }
    }

    private func httpsAddressAccepted(_ result: DulcetConnectionsState?, url: String?) -> Bool {
        guard url != nil, let result else { return false }
        return result.error == nil && result.enrolled
    }

    @ViewBuilder
    private var accountSurface: some View {
#if os(tvOS)
        // One grouped form in every state, as tvOS Settings draws a page: secondary-text section
        // headers over full-width focusable rows, one type scale, and content that scrolls below
        // the page title rather than under it.
        HStack(spacing: DulcetSpacing.xl) {
        if isSignedOut, let joining = store.joining?.joining { DulcetJoinPanel(joining: joining).frame(width: DulcetMetrics.joinPanelWidth).padding(.leading, DulcetSpacing.xl) }
        Form {
            Section {
                Text(DulcetStrings.accountSection)
                    .font(.title2.weight(.semibold))
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("dulcet.account.page-title")
                    .frame(maxWidth: .infinity)
                    .listRowBackground(Color.clear)
            }
            if store.snapshot.accountRemoval == .failed {
                Section { accountRemovalFailure }
            } else if case let .connected(account) = store.snapshot.accountConnection, store.snapshot.accountRemoval != .removing {
                Section {
                    LabeledContent(DulcetStrings.serverAddress, value: DulcetServerAddressDisplay.text(account.normalizedServerURL))
                    if let user = account.canonicalUsername { LabeledContent(DulcetStrings.username, value: user) }
                    // The connected state, as iPhone and iPad show it: Online, read as
                    // "Connected to <server>".
                    Label {
                        Text(DulcetStrings.online)
                    } icon: {
                        Image(systemName: "checkmark.circle.fill")
                            .dulcetForeground(.onlineIconOnWindow)
                    }
                    .accessibilityLabel(DulcetStrings.connectedTo(account.serverName))
                    .accessibilityIdentifier("dulcet.account.connected")
                }
                connectionsFormSection
                DulcetDeviceRows(store: store)
                Section {
                    if let services = store.librarySession?.streamingServices, services.isOffered {
                        NavigationLink { DulcetTVConnectService().environment(store) }
                        label: { Label(DulcetStrings.streamingServices, systemImage: "music.note") }
                            .accessibilityIdentifier("dulcet.account.streaming")
                    }
                    NavigationLink { DulcetPlaybackSettingsPage(store: store) }
                    label: { Label(DulcetStrings.playbackSettings, systemImage: "play.circle") }
                        .accessibilityIdentifier("dulcet.account.playback")
                }
                savedServerSection
                tvSignOutSection
            } else if store.snapshot.accountRemoval == .removing {
                Section { accountRemovalProgress }
            } else {
                // Reconnect is what someone disconnected came for: first on the page, where focus
                // arrives and the screen does not cut it off. It stays there through Connecting and
                // a failure, so the action never moves under the person's focus.
                if savedServerName != nil || isFailure { tvStatusSection }
                if fieldsComeFirst { tvConnectionForm }
                savedServerSection
                connectionsFormSection
                if !fieldsComeFirst { tvConnectionForm }
                if savedServerName == nil && !isFailure { tvStatusSection }
                if store.canSignOut && !isConnecting { tvSignOutSection }
            }
        }
        .frame(maxWidth: 1200)
        .frame(maxWidth: .infinity)
        }
        .focusScope(accountFocusScope)
        .task(id: store.librarySession?.readerGeneration) { await store.librarySession?.streamingServices?.refresh() }
        .background(DulcetTVStationaryTabBar())
        .accessibilityIdentifier("dulcet.account.settingsForm")
#elseif os(macOS)
        // A Mac form submits from a default push button at its bottom trailing edge, as the
        // system's account sign-in forms do; the window's toolbar stays the pane picker.
        if !isSettingsPane, !store.snapshot.accountConnection.isConnected {
            macSignInPage
        } else {
            VStack(spacing: 0) {
                nativeAccountForm
                if !store.snapshot.accountConnection.isConnected, !store.isDemoGuest {
                    // The form scrolls behind the line, not into the button.
                    Divider()
                    macPrimaryActionBar.padding(.top, DulcetSpacing.sm)
                }
                if isSignedOut { DulcetDemoButton(store: store, note: DulcetStrings.demoNote).padding(.bottom, DulcetSpacing.md) }
            }
        }
#else
        nativeAccountForm
#endif
    }

#if os(macOS)
    /// All the window shows until somebody is signed in.
    private var macSignInPage: some View {
        GeometryReader { window in
            ScrollView {
                VStack(spacing: DulcetSpacing.md) {
                    DulcetAppIcon(size: DulcetMetrics.macSignInIconSize)
                    Text(DulcetStrings.accountConnectTitle)
                        .font(.title.weight(.semibold))
                        .accessibilityAddTraits(.isHeader)
                        .accessibilityIdentifier("dulcet.account-connect.title")
                    VStack(spacing: 0) {
                        nativeAccountForm.scrollContentBackground(.hidden)
                        if !store.isDemoGuest { macPrimaryActionBar }
                        if isSignedOut { DulcetDemoButton(store: store, note: DulcetStrings.demoNote).padding(.top, DulcetSpacing.md) }
                    }
                }
                .frame(width: DulcetMetrics.macSignInWidth)
                .padding(.bottom, DulcetSpacing.xl)
                .frame(maxWidth: .infinity, minHeight: window.size.height)
            }
        }
    }

    private var macPrimaryActionBar: some View {
        HStack(spacing: DulcetSpacing.sm) {
            if isConnecting {
                ProgressView()
                    .controlSize(.small)
                    .accessibilityHidden(true)
            }
            Spacer()
            Button(primaryActionTitle) {
                performAccountPrimaryAction()
            }
            .disabled(!isConnecting && !canSubmit && !canTrySavedSignIn)
            .keyboardShortcut(.defaultAction)
            .accessibilityIdentifier("dulcet.account-connect.primary-action")
            .focused($focusedControl, equals: primaryFocus)
        }
        .padding(.horizontal, 20)
        .padding(.bottom, 16)
    }
#endif

    private var canSubmit: Bool {
        !store.accountServerURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && !store.accountUsername.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && !store.accountPassword.isEmpty
    }

#if !os(tvOS)
    private var canTrySavedSignIn: Bool { store.canTrySavedSignIn }

    /// What somebody comes to read stands first, not under the fields.
    private var topFailure: DulcetAccountFailurePresentation? {
        guard case let .failed(failure) = store.snapshot.accountConnection,
              failure.kind == .deviceRemoved || failure.kind == .serverIdentityChanged else { return nil }
        return failure
    }

    /// A failure's section sits under the fields and their notes, below the fold at the largest
    /// text sizes, while Sign In stays in the bar: without this a refused attempt showed nothing.
    /// The progress row sits at the same place, so an attempt under way is brought into view too.
    private var nativeAccountForm: some View {
        ScrollViewReader { proxy in
            nativeAccountFormContent
                .onChange(of: anyFailureTitle) { _, title in
                    guard title != nil else { return }
                    // A field's own error sits under that field, so it is centred with the field in
                    // view; the progress row's scroll has left the form at its bottom by then.
                    let anchor: UnitPoint = shownFailureTitle == nil ? .center : .top
                    // On the next turn: the row joins the list in this update.
                    DispatchQueue.main.async {
                        withAnimation { proxy.scrollTo(Self.failureRowID, anchor: anchor) }
                    }
                }
                .onChange(of: isConnecting) { _, connecting in
                    guard connecting else { return }
                    DispatchQueue.main.async {
                        withAnimation { proxy.scrollTo(Self.progressRowID, anchor: .bottom) }
                    }
                }
        }
    }

    private func failureSection(_ failure: DulcetAccountFailurePresentation) -> some View {
        Section {
            Label {
                Text(failure.title)
            } icon: {
                Image(systemName: "exclamationmark.triangle.fill")
                    .dulcetForeground(.dangerIconOnTint)
            }
            .id(Self.failureRowID)
            if failure.kind == .tlsUntrusted {
                Link(DulcetStrings.openCertificateHelp, destination: DulcetLinks.certificateInstallationGuide)
            }
            if failure.kind == .localNetworkAccessDenied,
               let settings = DulcetLinks.localNetworkSettings {
                Link(DulcetStrings.openLocalNetworkSettings, destination: settings)
                    .accessibilityIdentifier("dulcet.account-connect.local-network-settings")
            }
        } footer: { Text(failure.recovery) }
    }

    private static let failureRowID = "dulcet.account-connect.failure"
    private static let progressRowID = "dulcet.account-connect.progress"

    private var anyFailureTitle: String? {
        guard case let .failed(failure) = store.snapshot.accountConnection else { return nil }
        return failure.title
    }

    private var shownFailureTitle: String? {
        guard case let .failed(failure) = store.snapshot.accountConnection,
              failure.kind != .invalidServerURL && failure.kind != .invalidCredentials else { return nil }
        return failure.title
    }

#if !os(macOS)
    private var appSettingsSection: some View {
        // A Mac reaches these as its Settings window's own panes, never as links here.
        Section {
            NavigationLink { DulcetPlaybackSettingsPage(store: store) } label: {
                Label(DulcetStrings.playbackSettings, systemImage: "play.circle")
            }.accessibilityIdentifier("dulcet.account.playback")
            .dulcetAccessibilityNavigationRowInsets()
            if store.offersOfflineStorage {
                NavigationLink { DulcetDownloadsStoragePage(store: store) } label: {
                    Label(DulcetStrings.downloadsStorage, systemImage: "arrow.down.circle")
                }.accessibilityIdentifier("dulcet.account.downloadsStorage")
                .dulcetAccessibilityNavigationRowInsets()
            }
#if os(iOS)
            if store.snapshot.accountConnection.isConnected, let services = store.librarySession?.streamingServices {
                Group {
                    if services.isOffered {
                        NavigationLink { DulcetStreamingServicesPage(services: services) } label: {
                            Label(DulcetStrings.streamingServices, systemImage: "music.note")
                        }.accessibilityIdentifier("dulcet.account.streaming")
                        .dulcetAccessibilityNavigationRowInsets()
                    }
                }
            }
            if store.snapshot.accountConnection.isConnected, let admin = store.serverAdmin, admin.isAvailable {
                NavigationLink { DulcetServerAdminPage(model: admin) } label: {
                    Label(DulcetStrings.serverSettings, systemImage: "server.rack")
                }.accessibilityIdentifier("dulcet.account.server")
                .dulcetAccessibilityNavigationRowInsets()
            }
#endif
        }
    }
#endif

    private var nativeAccountFormContent: some View {
        Form {
            if store.snapshot.accountRemoval == .removing {
                Section { accountRemovalProgress }
            } else if store.snapshot.accountRemoval == .failed {
                Section { accountRemovalFailure }
            } else if case let .connected(account) = store.snapshot.accountConnection {
                Section {
                    Label(store.isDemoGuest ? DulcetStrings.demoName : account.serverName, systemImage: store.isDemoGuest ? "music.note" : "server.rack")
                        .font(.headline)
                        .accessibilityIdentifier("dulcet.account-connect.title")
                    if store.isDemoGuest {
                        DulcetDemoEndButton(store: store)
#if os(iOS)
                            .dulcetForeground(.accentTextOnWindow)
#endif
                    } else {
                    if let user = account.canonicalUsername, !user.isEmpty {
                        // Selectable like the address under it: the system draws a selectable
                        // value a shade darker than a plain one, and these two sit together.
                        LabeledContent(DulcetStrings.username) { Text(user).dulcetSelectableText() }
                    }
                    // The address the account connects to, without credentials or query.
                    connectedServerAddress(account.normalizedServerURL)
                    }
                    Label {
                        Text(DulcetStrings.online)
                    } icon: {
                        // Green, as Settings marks a working connection: the accent is the
                        // selected server's checkmark in the Servers list below.
                        Image(systemName: "checkmark.circle.fill")
                            .dulcetForeground(.onlineIconOnWindow)
                    }
                    .accessibilityLabel(DulcetStrings.connectedTo(account.serverName))
                    .accessibilityIdentifier("dulcet.account.connected")
                }
                .accessibilityHint(store.librarySession?.serverReportsNoEpoch == true ? DulcetStrings.readerNoEpoch : String())
                if !store.isDemoGuest {
                    connectionsFormSection
                    DulcetDeviceRows(store: store)
                }
            } else if store.isDemoGuest {
                Section {
                    Label(DulcetStrings.demoName, systemImage: "music.note").font(.headline).accessibilityIdentifier("dulcet.account-connect.title")
                    Group {
                        if isConnecting {
                            HStack(spacing: DulcetSpacing.sm) {
                                ProgressView().controlSize(.small).accessibilityHidden(true)
                                Text(DulcetStrings.connecting).dulcetForeground(.secondaryTextOnWindow)
                            }
                            Button(DulcetStrings.cancel) { store.cancelAccountConnection(); store.emptyDemoFields() }
                        } else {
                            // A guest's name works for some months; then there is nothing to try again.
                            if !isRefused { Button(DulcetStrings.tryAgain) { store.submitAccountConnection() }.keyboardShortcut(.defaultAction) }
                            DulcetDemoEndButton(store: store)
                        }
                    }
#if os(iOS)
                    .dulcetForeground(.accentTextOnWindow)
#endif
                } footer: { if !isConnecting { Text(isRefused ? DulcetStrings.demoOver : DulcetStrings.demoUnreachable) } }
            } else {
                if savedServerName != nil && !isConnecting {
                    Section {
                        Label {
                            Text(DulcetStrings.notConnected)
                        } icon: {
                            Image(systemName: "wifi.slash")
                                .dulcetForeground(.offlineIconOnTint)
                        }
                        .accessibilityIdentifier("dulcet.account.notConnected")
                    }
                }
                if let topFailure { failureSection(topFailure) }
                if fieldsComeFirst { connectionFormSection }
                if isSignedOut { DulcetJoinRow(store: store) }
                savedServerSection
                connectionsFormSection
                if !fieldsComeFirst { connectionFormSection }
                if case let .failed(failure) = store.snapshot.accountConnection,
                   failure.kind != .invalidServerURL && failure.kind != .invalidCredentials && topFailure == nil {
                    failureSection(failure)
                }
                if isConnecting { ProgressView(DulcetStrings.connecting).id(Self.progressRowID) }
#if os(iOS)
                if isSignedOut { Section { DulcetDemoButton(store: store, fillsRow: true).dulcetForeground(.accentTextOnWindow) } footer: { Text(DulcetStrings.demoNote) } }
#endif
            }
#if !os(macOS)
            // Outside the branches above, like Support: both work without the server, and going on or offline leaves their pages open.
            if store.snapshot.accountRemoval == .idle, store.canSignOut, store.snapshot.accountConnection.isConnected || !store.isDemoGuest { appSettingsSection }
#endif
            if store.snapshot.accountRemoval == .idle, store.snapshot.accountConnection.isConnected, !store.isDemoGuest { savedServerSection }
#if os(iOS)
            // Outside the branches above: as one row in both, going on or offline leaves its page open.
            if store.snapshot.accountRemoval == .idle { supportRow }
#endif
            if store.snapshot.accountRemoval == .idle, !store.isDemoGuest, store.canSignOut && !isConnecting {
                Section {
                    signOutButton
                }
            }
        }
        .formStyle(.grouped)
#if os(iOS)
        .labelStyle(DulcetStackedAtAccessibilitySizesLabelStyle())
#endif
        .accessibilityIdentifier("dulcet.account.settingsForm")
#if os(macOS)
        // The Settings pane takes its height from the form, up to where it scrolls; elsewhere the page scrolls.
        .fixedSize(horizontal: false, vertical: !isSettingsPane)
        .frame(minWidth: 480)
#endif
    }

    private var connectionFormSection: some View {
        Section {
            connectionForm
        } header: {
#if !os(macOS)
            Text(DulcetStrings.accountDetails)
                .accessibilityIdentifier("dulcet.account-connect.title")
#endif
        } footer: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                if showsLocalHTTPConsent { Text(DulcetStrings.allowLocalHTTPHint) }
#if os(macOS)
                if isSettingsPane {
                    Text(DulcetStrings.accountShortFooter)
                        .accessibilityIdentifier("dulcet.account-connect.title")
                }
#endif
            }
        }
    }

    @ViewBuilder
    private func connectedServerAddress(_ address: String) -> some View {
#if os(iOS)
        if dynamicTypeSize.isAccessibilitySize {
            let shown = DulcetServerAddressDisplay.text(address)
            VStack(alignment: .leading, spacing: 8) {
                Text(DulcetStrings.serverAddress)
                // An address short enough for one line shrinks into it rather than losing the
                // last digit of its port to a second; a long one wraps at full size.
                Text(shown)
                    .dulcetForeground(.secondaryTextOnControl)
                    .lineLimit(shown.count <= 24 ? 1 : nil)
                    .minimumScaleFactor(shown.count <= 24 ? 0.6 : 1)
                    .fixedSize(horizontal: false, vertical: shown.count > 24)
                    .dulcetSelectableText()
            }
        } else {
            LabeledContent(DulcetStrings.serverAddress) {
                Text(DulcetServerAddressDisplay.text(address)).dulcetSelectableText()
            }
        }
#else
        LabeledContent(DulcetStrings.serverAddress) {
            Text(DulcetServerAddressDisplay.text(address)).dulcetSelectableText()
        }
#endif
    }

#if os(iOS)
    @ViewBuilder
    private var supportRow: some View {
        if let support = store.settingsSupport { DulcetSupportRow(support: support) }
    }
#endif

    /// The final section's action. A phone or tablet shows the system's red, centred row; a Mac
    /// shows an ordinary push button, as its account panes do. Both confirm first.
    private var signOutButton: some View {
#if os(macOS)
        HStack {
            Button(DulcetStrings.signOut) { showingSignOutConfirmation = true }
                .accessibilityIdentifier("dulcet.account.signOut")
            Spacer()
        }
#else
        Button(role: .destructive) {
            showingSignOutConfirmation = true
        } label: {
            Text(DulcetStrings.signOut)
                .frame(maxWidth: .infinity)
        }
        .tint(.red)
        .accessibilityIdentifier("dulcet.account.signOut")
#endif
    }

    private func fieldError(_ failure: DulcetAccountFailurePresentation) -> some View {
        Label {
            Text(failure.title)
        } icon: {
            Image(systemName: "exclamationmark.circle.fill")
                .dulcetForeground(.dangerIconOnTint)
        }
        .font(.footnote)
        .dulcetForeground(.primaryTextOnControl)
        .accessibilityHint(failure.message)
    }
#endif

#if os(iOS)
    private var accountCredentialsSection: some View {
        Section {
            connectionForm
        } header: {
            Text(DulcetStrings.accountDetails)
                .accessibilityIdentifier("dulcet.account-connect.title")
        } footer: {
            Text(DulcetStrings.accountConnectBody)
        }
    }

    private var accountStatusSection: some View {
        Section {
            statusPanel.id("account-status")
        }
    }

#endif

#if !os(tvOS)
    @ViewBuilder
    private var refusedCredentials: some View {
        if case let .failed(failure) = store.snapshot.accountConnection, failure.kind == .invalidCredentials {
            fieldError(failure).id(Self.failureRowID)
        }
    }

    private var connectionForm: some View {
        Group {
#if os(macOS)
            // The Mac offers saved passwords in a bubble under the password field, on top of whatever stands there.
            refusedCredentials
#endif
            credentialRow(DulcetStrings.serverAddress) {
                TextField(DulcetStrings.serverAddress, text: $store.accountServerURL, prompt: Text(DulcetStrings.serverAddressPlaceholder))
                    .labelsHidden()
                    .dulcetCredentialInput(.serverAddress)
                    .accessibilityLabel(DulcetStrings.serverAddress)
                    .accessibilityIdentifier("dulcet.account-connect.server-address")
                    .focused($focusedControl, equals: .serverAddress)
                    .submitLabel(.next)
                    .onChange(of: store.accountServerURL) {
                        if !addressIsCorrected { withAnimation { addressIsCorrected = true } }
                    }
            }
            if case let .failed(failure) = store.snapshot.accountConnection, failure.kind == .invalidServerURL,
               !addressIsCorrected {
                fieldError(failure).id(Self.failureRowID)
            }
            credentialRow(DulcetStrings.username) {
                TextField(DulcetStrings.username, text: $store.accountUsername)
                    .labelsHidden()
                    .dulcetCredentialInput(.username)
                    .accessibilityLabel(DulcetStrings.username)
                    .accessibilityIdentifier("dulcet.account-connect.username")
                    .focused($focusedControl, equals: .username)
                    .submitLabel(.next)
            }
            credentialRow(DulcetStrings.password) {
                SecureField(DulcetStrings.password, text: $store.accountPassword)
                    .labelsHidden()
                    .dulcetCredentialInput(.password)
                    .accessibilityLabel(DulcetStrings.password)
                    .accessibilityIdentifier("dulcet.account-connect.password")
                    .focused($focusedControl, equals: .password)
                    .submitLabel(.go)
            }
#if !os(macOS)
            refusedCredentials
#endif
            if showsLocalHTTPConsent {
                Toggle(DulcetStrings.allowLocalHTTP, isOn: $store.accountAllowLocalHTTP)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityHint(DulcetStrings.allowLocalHTTPHint)
                    .focused($focusedControl, equals: .allowLocalHTTP)
            }
        }
        .disabled(isConnecting)
        .onSubmit {
#if os(iOS)
            guard canSubmit else { moveFocus(to: firstEmptyField); return }
#endif
            if canSubmit && !isConnecting { performAccountPrimaryAction() }
        }
    }

#if os(iOS)
    /// Where the keyboard's Return goes on while something is missing.
    private var firstEmptyField: DulcetAccountConnectionFocus {
        func isEmpty(_ text: String) -> Bool { text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        return isEmpty(store.accountServerURL) ? .serverAddress : isEmpty(store.accountUsername) ? .username : .password
    }
#endif

    private func credentialRow<Control: View>(
        _ title: String, @ViewBuilder control: () -> Control
    ) -> some View {
#if os(macOS)
        LabeledContent(title) {
            control()
                .textFieldStyle(.roundedBorder)
                .labelsHidden()
                .multilineTextAlignment(.leading)
                .frame(maxWidth: 400)
        }
#else
        control()
            .textFieldStyle(.plain)
            .font(.body)
            .frame(maxWidth: .infinity, alignment: .leading)

#endif
    }
#endif

#if os(tvOS)
    /// The sign-in fields as rows of the page's form, under a secondary-text header, in the
    /// same type as every other row. Each field is its own focusable row.
    private func tvPrompt(_ title: String, for control: DulcetAccountConnectionFocus) -> Text {
        Text(title).dulcetPromptForeground(focusedControl == control ? .accountPromptOnTVFocus : .accountPromptOnTVWindow)
    }

    private var tvConnectionForm: some View {
        Section {
            TextField(text: $store.accountServerURL, prompt: tvPrompt(DulcetStrings.serverAddressPlaceholder, for: .serverAddress)) { Text(DulcetStrings.serverAddress) }
                .dulcetCredentialInput(.serverAddress)
                .submitLabel(.next)
                .onSubmit { moveFocus(to: .username) }
                .accessibilityLabel(DulcetStrings.serverAddress)
                .accessibilityIdentifier("dulcet.account-connect.server-address")
                .textFieldStyle(.plain)
                .font(.body)
                .focused($focusedControl, equals: .serverAddress)
                .prefersDefaultFocus(in: accountFocusScope)
            TextField(text: $store.accountUsername, prompt: tvPrompt(DulcetStrings.username, for: .username)) { Text(DulcetStrings.username) }
                .dulcetCredentialInput(.username)
                .submitLabel(.next)
                .onSubmit { moveFocus(to: .password) }
                .accessibilityLabel(DulcetStrings.username)
                .accessibilityIdentifier("dulcet.account-connect.username")
                .textFieldStyle(.plain)
                .font(.body)
                .focused($focusedControl, equals: .username)
            SecureField(text: $store.accountPassword, prompt: tvPrompt(DulcetStrings.password, for: .password)) { Text(DulcetStrings.password) }
                .dulcetCredentialInput(.password)
                .submitLabel(.next)
                .onSubmit {
                    // With everything there, the keyboard's Return signs in.
                    if showsLocalHTTPConsent && !store.accountAllowLocalHTTP { moveFocus(to: .allowLocalHTTP) }
                    else if canSubmit && !isConnecting { performAccountPrimaryAction() }
                    else { moveFocus(to: primaryFocus) }
                }
                .accessibilityLabel(DulcetStrings.password)
                .accessibilityIdentifier("dulcet.account-connect.password")
                .textFieldStyle(.plain)
                .font(.body)
                .focused($focusedControl, equals: .password)
            if showsLocalHTTPConsent {
                Toggle(DulcetStrings.allowLocalHTTP, isOn: $store.accountAllowLocalHTTP)
                    .accessibilityHint(DulcetStrings.allowLocalHTTPHint)
                    .focused($focusedControl, equals: .allowLocalHTTP)
            }
        } header: {
            Text(DulcetStrings.accountDetails)
                .accessibilityIdentifier("dulcet.account-connect.title")
                .accessibilityAddTraits(.isHeader)
        } footer: {
            Text(DulcetStrings.tvTextEntryHint)
        }
        .disabled(isConnecting)
    }
#endif

    @ViewBuilder
    private var statusPanel: some View {
        switch store.snapshot.accountRemoval {
        case .removing:
            accountRemovalProgress
        case .failed:
            accountRemovalFailure
        case .idle:
            connectionStatusPanel
        }
    }

    @ViewBuilder
    private var connectionStatusPanel: some View {
        switch shownConnection {
        case .idle, .saved, .connecting:
            accountPrimaryActionPanel
        case let .connected(account):
            VStack(alignment: .leading, spacing: DulcetSpacing.md) {
                Label {
                    VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                        Text(DulcetStrings.connectedTo(account.serverName))
                            .font(.headline)
                        Text(account.normalizedServerURL)
                            .font(.callout.monospaced())
                            .dulcetForeground(.secondaryTextOnWindow)
                            .dulcetSelectableText()
                    }
                } icon: {
                    Image(systemName: "checkmark.circle.fill")
                        .font(.title2)
                        .dulcetForeground(.onlineIconOnWindow)
                }
                .accessibilityElement(children: .combine)

                Button(DulcetStrings.signOut, role: .destructive) {
                    showingSignOutConfirmation = true
                }
                .buttonStyle(.bordered)
            }
        case let .failed(failure):
            failurePanel(failure)
        }
    }

    private var accountRemovalProgress: some View {
        HStack(spacing: DulcetSpacing.md) {
            ProgressView()
                .controlSize(.small)
                .accessibilityHidden(true)
            Text(DulcetStrings.signingOut)
                .font(.headline)
        }
        .padding(DulcetSpacing.md)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.dulcetControl.opacity(0.52), in: RoundedRectangle(cornerRadius: 12))
        .dulcetForeground(.primaryTextOnControl)
    }

    private var accountRemovalFailure: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.md) {
            Label {
                VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                    Text(DulcetStrings.signOutErrorTitle)
                        .font(.headline)
                    Text(DulcetStrings.signOutErrorBody)
                        .font(.callout)
                        .lineLimit(nil)
                }
            } icon: {
                Image(systemName: "exclamationmark.triangle.fill")
                    .dulcetForeground(.dangerIconOnTint)
                    .accessibilityHidden(true)
            }

            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                Button(DulcetStrings.tryAgain) {
                    store.retryAccountRemoval()
                }
                .buttonStyle(.dulcetProminent)
                Button(DulcetStrings.keepAccount) {
                    store.dismissAccountRemovalFailure()
                }
                .buttonStyle(.bordered)
            }
        }
        .padding(DulcetSpacing.md)
        .background(Color.dulcetControl.opacity(0.52), in: RoundedRectangle(cornerRadius: 12))
        .dulcetForeground(.primaryTextOnControl)
    }

#if os(tvOS)
    /// The signed-out form's action, as rows of the form: the sign-in or reconnect action is its
    /// own focusable row, with the saved server it reconnects to as the section's header and its
    /// notes as the footer. A failure or a failed sign-out keeps its panel.
    @ViewBuilder
    private var tvStatusSection: some View {
        switch store.snapshot.accountRemoval {
        case .failed:
            Section { accountRemovalFailure }
        case .removing:
            Section { accountRemovalProgress }
        case .idle:
            switch shownConnection {
            case let .failed(failure):
                Section { failurePanel(failure) }
            case .connected:
                EmptyView()
            case .idle, .saved, .connecting:
                Section {
                    if isConnecting { connectingStatus }
                    accountPrimaryAction
                } header: {
                    if let savedServerName, !isConnecting {
                        Text(DulcetStrings.reconnectToServer(savedServerName))
                    }
                } footer: {
                    if !isConnecting {
                        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                            if savedServerName != nil,
                               store.librarySession?.mode == .deviceOnly || store.librarySession?.connectionFailure != nil {
                                Label(DulcetStrings.readerPageServerUnreachable, systemImage: "wifi.slash")
                                    .textCase(nil)
                                    .accessibilityIdentifier("dulcet.account.unreachable")
                            }
                            if savedServerName != nil { Text(DulcetStrings.savedAccountReconnectBody) }
                            Text(DulcetStrings.accountCredentialFootnote)
                        }
                    }
                }
            }
        }
    }
#endif

    private var accountPrimaryActionPanel: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if let savedServerName, !isConnecting {
                Text(DulcetStrings.reconnectToServer(savedServerName))
                    .font(.headline)
                    .lineLimit(nil)
                Text(DulcetStrings.savedAccountReconnectBody)
                    .font(.callout)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(nil)
            }

            if isConnecting { connectingStatus }
#if os(macOS)
            HStack {
                Spacer()
                accountPrimaryAction
            }
#elseif os(tvOS)
            accountPrimaryAction
#endif

            if !isConnecting {
                Text(DulcetStrings.accountCredentialFootnote)
                    .font(.footnote)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(nil)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var connectingStatus: some View {
        HStack(alignment: .top, spacing: DulcetSpacing.md) {
            ProgressView()
                .controlSize(.small)
                .accessibilityLabel(DulcetStrings.connecting)
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                Text(DulcetStrings.connecting)
                    .font(.headline)
                Text(DulcetStrings.connectingBody)
                    .font(.callout)
                    .dulcetForeground(.secondaryTextOnControl)
                    .lineLimit(nil)
            }
        }
        .dulcetForeground(.primaryTextOnControl)
    }

    private var accountPrimaryAction: some View {
        Button(role: isConnecting ? .cancel : nil) {
            performAccountPrimaryAction()
        } label: {
            Label(
                isConnecting
                    ? DulcetStrings.cancel
                    : (savedServerName == nil ? DulcetStrings.connect : DulcetStrings.reconnect),
                systemImage: isConnecting ? "xmark" : "link"
            )
#if os(macOS)
            .frame(minWidth: 96)
#elseif os(iOS)
            .frame(maxWidth: .infinity, minHeight: 32)
#endif
        }
#if !os(tvOS)
        // Apple TV draws it as a row of its form, which dims when it cannot be used.
        .controlSize(.large)
        .buttonStyle(.dulcetProminent)
#endif
        .dulcetDefaultActionShortcut()
        .accessibilityIdentifier("dulcet.account-connect.primary-action")
        .focused($focusedControl, equals: .primaryAction)
        .disabled(
            !isConnecting
                && (store.accountServerURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                    || store.accountUsername.isEmpty
                    || store.accountPassword.isEmpty)
        )
    }

    private func submit() {
#if os(macOS)
        store.accountInSettings = isSettingsPane
#endif
        addressIsCorrected = false
        store.submitAccountConnection()
    }

    private func performAccountPrimaryAction() {
        let actionTimestamp = ProcessInfo.processInfo.systemUptime

        if isConnecting {
            if let submissionTimestamp = lastSubmissionTimestamp {
                let interval = actionTimestamp - submissionTimestamp
                if interval >= 0, interval <= rapidRepeatSuppressionInterval {
                    // Ignore any primary-action activation too close to the submission. This
                    // consumes a rapid repeated Return and also a pointer click in the same
                    // system-defined double-click window; Escape remains an immediate cancel.
                    return
                }
            }

            lastSubmissionTimestamp = nil
            store.cancelAccountConnection()
        } else {
            lastSubmissionTimestamp = actionTimestamp
            submit()
            primaryActionCount &+= 1
        }
    }

    private var asksHere: Bool {
#if os(macOS)
        store.accountInSettings == isSettingsPane
#else
        true
#endif
    }

    private var rapidRepeatSuppressionInterval: TimeInterval {
#if os(macOS)
        NSEvent.doubleClickInterval
#else
        0.35
#endif
    }

    private func failurePanel(_ failure: DulcetAccountFailurePresentation) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.md) {
            failureDetails(failure)

            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                Button {
                    submit()
                } label: {
                    Text(failure.kind == .invalidCredentials || failure.kind == .deviceRemoved ? DulcetStrings.signInAgain : DulcetStrings.tryAgain)
#if os(macOS)
                        .frame(minWidth: 96)
#else
                        .frame(maxWidth: .infinity, minHeight: 32)
#endif
                }
                .controlSize(.large)
                .buttonStyle(.dulcetProminent)
                .dulcetDefaultActionShortcut()
                .focused($focusedControl, equals: .tryAgain)

                if failure.kind == .tlsUntrusted {
#if os(tvOS)
                    EmptyView()
#else
                    Link(DulcetStrings.openCertificateHelp, destination: DulcetLinks.certificateInstallationGuide)
                        .buttonStyle(.bordered)
#endif
                }

#if !os(tvOS)
                // tvOS has no link out to Settings; its recovery text names where to go.
                if failure.kind == .localNetworkAccessDenied,
                   let settings = DulcetLinks.localNetworkSettings {
                    Link(DulcetStrings.openLocalNetworkSettings, destination: settings)
                        .buttonStyle(.bordered)
                        .accessibilityIdentifier("dulcet.account-connect.local-network-settings")
                }
#endif
            }
#if os(macOS)
            .frame(maxWidth: .infinity, alignment: .trailing)
#endif
        }
        .padding(DulcetSpacing.md)
        .fixedSize(horizontal: false, vertical: true)
        .dulcetForeground(.primaryTextOnControl)
    }

    @ViewBuilder
    private func failureDetails(_ failure: DulcetAccountFailurePresentation) -> some View {
#if os(iOS)
        if dynamicTypeSize.isAccessibilitySize {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                HStack(alignment: .top, spacing: DulcetSpacing.sm) {
                    failureSymbol
                    failureTitle(failure)
                }
                // Explanations use the full row at large text, rather than an icon column.
                failureExplanation(failure)
            }
        } else {
            horizontalFailureDetails(failure)
        }
#else
        horizontalFailureDetails(failure)
#endif
    }

    private func horizontalFailureDetails(_ failure: DulcetAccountFailurePresentation) -> some View {
        HStack(alignment: .top, spacing: DulcetSpacing.sm) {
            failureSymbol
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                failureTitle(failure)
                failureExplanation(failure)
            }
        }
    }

    private var failureSymbol: some View {
        ZStack {
            Circle()
                .fill(Color.dulcetDanger.opacity(0.11))
                .frame(width: 42, height: 42)
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.title2)
                .dulcetForeground(.dangerIconOnTint)
                .accessibilityHidden(true)
        }
    }

    private func failureTitle(_ failure: DulcetAccountFailurePresentation) -> some View {
        Text(failure.title)
            .font(.headline)
            .lineLimit(nil)
            .accessibilityAddTraits(.isHeader)
    }

    private func failureExplanation(_ failure: DulcetAccountFailurePresentation) -> some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            Text(failure.message)
                .lineLimit(nil)
            Text(failure.recovery)
                .font(.callout)
                .dulcetForeground(.secondaryTextOnControl)
                .lineLimit(nil)
        }
    }

    private func preferredFocus(
        for status: DulcetAccountConnectionStatus
    ) -> DulcetAccountConnectionFocus? {
        switch status {
        case .idle:
#if os(macOS)
            // A ready form starts at Connect. An empty form rests without selecting an
            // editor; activation must not turn arrival on Account into an address edit.
            canSubmit ? .primaryAction : nil
#else
            .serverAddress
#endif
        case .saved:
            .primaryAction
        case .connecting:
            .primaryAction
        case .connected:
            nil
        case let .failed(failure):
            .after(failure.kind, fieldsShown: Self.showsFieldsOnFailure)
        }
    }

    /// iPhone, iPad and Mac keep the form on screen under a failure; a TV shows its retry alone.
    private static var showsFieldsOnFailure: Bool {
#if os(tvOS)
        false
#else
        true
#endif
    }

}

#if os(tvOS)
/// Keep the focus binding with the field, so its prompt follows the pushed
/// Connections page's scope rather than the previous Account page's scope, while
/// still taking focus when the last route above it is removed.
private struct DulcetTVConnectionsAddressField: View {
    @Binding var text: String
    var focusedControl: FocusState<String?>.Binding
    @FocusState private var isFocused: Bool

    var body: some View {
        TextField(text: $text,
            prompt: Text(DulcetStrings.connectionHTTPSAddress).dulcetPromptForeground(
                isFocused ? .accountPromptOnTVFocus : .accountPromptOnTVWindow)) {
            Text(DulcetStrings.connectionHTTPSAddress)
        }
        .focused($isFocused)
        .onChange(of: focusedControl.wrappedValue) { _, target in
            if target == "" { isFocused = true }
        }
        .onChange(of: isFocused) { _, focused in
            if focused { focusedControl.wrappedValue = "" }
            else if focusedControl.wrappedValue == "" { focusedControl.wrappedValue = nil }
#if DEBUG
            DulcetNativeTrace.arrival("connectionsAddress focused=\(focused)")
#endif
        }
        .dulcetCredentialInput(.serverAddress)
        .accessibilityIdentifier("dulcet.connections.https-address")
    }
}
#endif

/// Which credential a field collects, so onscreen text entry can use the right
/// keyboard and content type.
enum DulcetCredentialInputKind: Sendable {
    case serverAddress
    case username
    case password
}

extension View {
    /// Text-input traits that only matter on platforms with system text entry.
    ///
    /// On macOS this is deliberately the identity transform: there is no
    /// autocapitalization and no software keyboard, so applying nothing keeps the
    /// deterministic macOS capture byte-identical.
    ///
    /// On iOS and tvOS the SwiftUI defaults are actively WRONG for credentials, and both
    /// failures break a real login rather than merely looking untidy. Sentence
    /// capitalization rewrites `https://…` as `HTTPS://…` and a lowercase username
    /// as `Username`; autocorrect can silently substitute a hostname. Measured on
    /// an iPhone 17 Pro simulator 2026-08-23 by typing into the live field — the
    /// build was green and the view rendered correctly, so only driving the UI
    /// surfaced it.
    func dulcetCredentialInput(_ kind: DulcetCredentialInputKind) -> some View {
        #if os(iOS) || os(tvOS)
        return
            self
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .keyboardType(kind.keyboardType)
            .textContentType(kind.textContentType)
        #else
        return self
        #endif
    }
}

#if os(iOS) || os(tvOS)
extension DulcetCredentialInputKind {
    var keyboardType: UIKeyboardType {
        switch self {
        case .serverAddress: .URL
        case .username, .password: .asciiCapable
        }
    }

    var textContentType: UITextContentType? {
        switch self {
        case .serverAddress: .URL
        case .username: .username
        case .password: .password
        }
    }
}
#endif

#endif

#if os(macOS)
extension EnvironmentValues {
    /// The account form stands in the Settings window.
    @Entry var dulcetIsSettingsPane = false
}

/// The window hosting the Account form, so a focus move can resign AppKit's automatic editor.
@MainActor
final class DulcetAccountWindowAnchor {
    weak var view: NSView?
}

private struct DulcetAccountWindowReader: NSViewRepresentable {
    let anchor: DulcetAccountWindowAnchor

    /// An anchor never takes keyboard focus, whatever the platform's key-view policy.
    final class AnchorView: NSView {
        override var acceptsFirstResponder: Bool { false }
        override var canBecomeKeyView: Bool { false }
    }

    func makeNSView(context: Context) -> NSView {
        let view = AnchorView()
        anchor.view = view
        return view
    }

    func updateNSView(_ nsView: NSView, context: Context) {
        anchor.view = nsView
    }
}
#endif
