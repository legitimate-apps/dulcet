#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// What joining needs from the account page: the way on from a device that got in, the questions, and on a Mac its sheets.
struct DulcetAccountJoining: ViewModifier {
    let store: DulcetPresentationStore
    /// Nobody is signed in here and nothing is on its way.
    let isSignedOut: Bool
    /// The cursor goes to what is still missing.
    let askForRest: @MainActor () -> Void
    @Environment(\.scenePhase) private var scenePhase
#if os(macOS)
    @Environment(\.dulcetIsSettingsPane) private var isSettingsPane
    private var isHere: Bool { store.accountInSettings == isSettingsPane }
#else
    private let isHere = true
#endif
#if os(iOS)
    @Environment(\.dulcetCloseAccount) private var closeAccount
#endif

    private var account: String? {
        if case let .connected(account) = store.snapshot.accountConnection { account.normalizedServerURL + "\n" + (account.canonicalUsername ?? "") } else { nil }
    }

    func body(content: Content) -> some View {
        if let model = store.joining { joining(content, model) } else { content }
    }

    private func joining(_ content: Content, _ model: DulcetJoinModel) -> some View {
        @Bindable var model = model
        return pages(content, model)
            .task(id: account) {
                if case let .connected(account) = store.snapshot.accountConnection {
#if os(iOS)
                    // Let in by another device: nothing is left to do here, the music is behind this sheet.
                    if model.wasLetIn { closeAccount?() }
#endif
                    model.signedIn(at: account.normalizedServerURL)
                }
                await model.look()
            }
            .onAppear {
                model.joining.beside = { await store.besideSaved($0) }
                model.joining.arrived = { arrival in
                    model.page = nil
                    model.joining.stop()
                    // Somebody signed in here with a password while the other device was asking.
                    let isIn = store.snapshot.accountConnection.isConnected
                    switch arrival {
                    case .signedIn(let account):
                        if isIn { model.end(account.joined); return }
                        // Somebody just said yes to this device; whatever else is being tried here comes second.
                        store.cancelAccountConnection()
                        model.staysAt = account.staysAt
                        model.wasLetIn = true
                        store.signIn(account)
                    case .password(let account): if !isIn { model.offered = account }
                    }
                }
            }
            .alert(DulcetStrings.joinYourServer, isPresented: Binding(get: { isHere && model.offered != nil }, set: { if !$0 { model.offered = nil } }), presenting: model.offered) { account in
                Button(DulcetStrings.joinYourServerYes) {
                    if store.isDemoGuest {
                        store.leaveDemo(opening: account.request)
                        // A guest still connecting may have only cancelled its attempt.
                        guard store.snapshot.accountRemoval == .idle, !store.isDemoGuest else { return }
                    }
                    if account.isAnother { store.addServer() }
                    store.fillIn(account.request)
                    askForRest()
                }
                Button(DulcetStrings.joinNo, role: .cancel) {}
            } message: { Text($0.request.serverURL) }
            .onChange(of: model.linkedServer, initial: true) { _, address in
                guard let address, isHere else { return }
                model.linkedServer = nil
                take(address, model)
            }
#if os(iOS)
            // Everywhere else the window says it: here that lies under this sheet.
            .modifier(DulcetJoinNotice(model: model))
#endif
    }

    /// From a server's own page. Nobody is asked about an address that only leads home: it stands in the form, and nothing is sent yet.
    private func take(_ address: String, _ model: DulcetJoinModel) {
        if case let .connected(account) = store.snapshot.accountConnection, DulcetJoinLink.isSame(address, account.normalizedServerURL) { return }
        let account = DulcetJoinedAccount(.init(serverURL: address, username: "", password: "", allowLocalHTTP: false), isAnother: model.serving.hasAccount)
        if account.isAnother || !DulcetJoinLink.isAtHome(address) { model.offered = account } else { store.fillIn(account.request); askForRest() }
    }

    @ViewBuilder private func pages(_ content: Content, _ model: DulcetJoinModel) -> some View {
        @Bindable var model = model
#if os(tvOS)
        // The code is there as soon as the page is: typing an address with the remote is what it spares.
        content
            .onChange(of: isSignedOut && scenePhase == .active, initial: true) { _, shows in if shows { model.joining.start() } else { model.joining.stop() } }
            .onDisappear { model.joining.stop() }
#elseif os(macOS)
        content.sheet(item: Binding(get: { isHere ? model.page : nil }, set: { model.page = $0 })) { page in
            NavigationStack {
                Group {
                    switch page {
                    case .join: DulcetJoinPage(joining: model.joining)
                    case .add: DulcetAddDevicePage(model: model)
                    case .devices: DulcetDevicesPage(model: model) { model.page = nil; store.removeAccount() }
                    }
                }
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button(DulcetStrings.close) { model.page = nil } } }
            }
            .frame(width: DulcetMetrics.joinSheetSize.width, height: DulcetMetrics.joinSheetSize.height)
            .onDisappear { model.joining.stop() }
        }
#else
        content.navigationDestination(isPresented: Binding(get: { model.page == .join }, set: { if !$0 { model.page = nil } })) {
            DulcetJoinPage(joining: model.joining).modifier(DulcetAccountSheetClose(pushed: true))
        }
        // Not when the page disappears: it does that too when the code's own page is opened from it.
        .onChange(of: model.page) { _, page in if page != .join { model.joining.stop() } }
        .navigationDestination(isPresented: Binding(get: { model.page == .add }, set: { if !$0 { model.page = nil } })) {
            DulcetAddDevicePage(model: model).modifier(DulcetAccountSheetClose(pushed: true))
        }
#endif
    }
}

/// How letting somebody in ended when its page was gone by then.
struct DulcetJoinNotice: ViewModifier {
    let model: DulcetJoinModel?
    var shows = true
    func body(content: Content) -> some View {
        content.alert(DulcetStrings.joinNotice(model?.notice), isPresented: Binding(get: { shows && model?.notice != nil }, set: { if !$0 { model?.notice = nil } })) {}
    }
}

#if !os(tvOS)
/// Above the fields of a signed-out page: nothing to type but a code.
struct DulcetJoinRow: View {
    let store: DulcetPresentationStore
#if os(macOS)
    @Environment(\.dulcetIsSettingsPane) private var isSettingsPane
#endif
    var body: some View {
        if let model = store.joining {
            Section {
                Button {
#if os(macOS)
                    store.accountInSettings = isSettingsPane
#endif
                    model.page = .join
                } label: {
                    Label(DulcetStrings.joinTitle, systemImage: "laptopcomputer.and.iphone").frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                        .multilineTextAlignment(.leading).dulcetForeground(.accentTextOnWindow)
                }
                .buttonStyle(.borderless)
                .accessibilityIdentifier("dulcet.account.join")
            } footer: { Text(DulcetStrings.joinNote) }
        }
    }
}
#endif

/// On a signed-in page: Add a Device, and the list of them where the server keeps one.
struct DulcetDeviceRows: View {
    let store: DulcetPresentationStore
#if os(macOS)
    @Environment(\.dulcetIsSettingsPane) private var isSettingsPane
    private func open(_ page: DulcetJoinModel.Page) { store.accountInSettings = isSettingsPane; store.joining?.page = page }
#endif
    var body: some View {
        if let model = store.joining {
            Section {
#if os(macOS)
                Button(DulcetStrings.addDeviceMenu) { open(.add) }.accessibilityIdentifier("dulcet.account.addDevice")
                if model.listsDevices { Button(DulcetStrings.devicesMenu) { open(.devices) }.accessibilityIdentifier("dulcet.account.devices") }
#else
#if os(iOS)
                Button { model.page = .add } label: {
                    HStack { Label(DulcetStrings.addDevice, systemImage: "plus.circle"); Spacer(); Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(.tertiary) }
                        .contentShape(Rectangle())
                }
                .dulcetForeground(.primaryTextOnControl)
                .accessibilityIdentifier("dulcet.account.addDevice")
                .dulcetAccessibilityNavigationRowInsets()
#else
                NavigationLink { DulcetAddDevicePage(model: model) } label: { Label(DulcetStrings.addDevice, systemImage: "plus.circle") }
                    .accessibilityIdentifier("dulcet.account.addDevice")
                    .dulcetAccessibilityNavigationRowInsets()
#endif
                if model.listsDevices {
                    NavigationLink { DulcetDevicesPage(model: model) { store.removeAccount() }.modifier(DulcetAccountSheetClose(pushed: true)) } label: {
                        Label(DulcetStrings.devices, systemImage: "laptopcomputer.and.iphone")
                    }
                    .accessibilityIdentifier("dulcet.account.devices")
                    .dulcetAccessibilityNavigationRowInsets()
                }
#endif
            }
        }
    }
}
#endif
