#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

extension DulcetPresentationStore {
    func fillIn(_ request: DulcetAccountConnectRequest) {
        accountServerURL = request.serverURL
        accountUsername = request.username
        accountPassword = request.password
        accountAllowLocalHTTP = request.allowLocalHTTP
    }
}

/// What joining needs from the account page: the way on from a device that got in, the questions, and on a Mac its sheets.
struct DulcetAccountJoining: ViewModifier {
    let store: DulcetPresentationStore
    /// Nobody is signed in here and nothing is on its way.
    let isSignedOut: Bool
    let askForPassword: @MainActor () -> Void
    @Environment(\.scenePhase) private var scenePhase
    @State private var offered: DulcetAccountConnectRequest?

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
                if case let .connected(account) = store.snapshot.accountConnection { model.signedIn(at: account.normalizedServerURL) }
                await model.look()
            }
            .onAppear {
                model.joining.arrived = { arrival in
                    model.page = nil
                    model.joining.stop()
                    // Somebody signed in here with a password while the other device was asking.
                    let isIn = store.snapshot.accountConnection.isConnected
                    switch arrival {
                    case .signedIn(let request):
                        if isIn { model.end(request); return }
                        // Somebody just said yes to this device; whatever else is being tried here comes second.
                        store.cancelAccountConnection()
                        let here = store.besideSaved(request)
                        model.staysAt = here.staysAt
                        // Or it would take the place of the account that is open here, with its music.
                        if here.isAnother { store.addServer() }
                        store.fillIn(here.request); store.submitAccountConnection()
                    case .password(let request): if !isIn { offered = request }
                    }
                }
            }
            .alert(DulcetStrings.joinYourServer, isPresented: Binding(get: { offered != nil }, set: { if !$0 { offered = nil } }), presenting: offered) { request in
                Button(DulcetStrings.joinYourServerYes) { store.fillIn(request); askForPassword() }
                Button(DulcetStrings.joinNo, role: .cancel) {}
            } message: { Text($0.serverURL) }
#if os(iOS)
            // Everywhere else the window says it: here that lies under this sheet.
            .modifier(DulcetJoinNotice(model: model))
#endif
    }

    @ViewBuilder private func pages(_ content: Content, _ model: DulcetJoinModel) -> some View {
        @Bindable var model = model
#if os(tvOS)
        // The code is there as soon as the page is: typing an address with the remote is what it spares.
        content
            .onChange(of: isSignedOut && scenePhase == .active, initial: true) { _, shows in if shows { model.joining.start() } else { model.joining.stop() } }
            .onDisappear { model.joining.stop() }
#elseif os(macOS)
        content.sheet(item: $model.page) { page in
            NavigationStack {
                Group {
                    switch page {
                    case .join: DulcetJoinPage(joining: model.joining)
                    case .add: DulcetAddDevicePage(serving: model.serving) { model.notice = $0 }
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
            DulcetAddDevicePage(serving: model.serving) { model.notice = $0 }.modifier(DulcetAccountSheetClose(pushed: true))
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
    var body: some View {
        if let model = store.joining {
            Section {
                Button { model.page = .join } label: {
                    Label(DulcetStrings.joinTitle, systemImage: "laptopcomputer.and.iphone").frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                }
#if os(iOS)
                .dulcetForeground(.accentTextOnWindow)
#endif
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
    var body: some View {
        if let model = store.joining {
            Section {
#if os(macOS)
                Button(DulcetStrings.addDeviceMenu) { model.page = .add }.accessibilityIdentifier("dulcet.account.addDevice")
                if model.listsDevices { Button(DulcetStrings.devicesMenu) { model.page = .devices }.accessibilityIdentifier("dulcet.account.devices") }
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
                NavigationLink { DulcetAddDevicePage(serving: model.serving) { model.notice = $0 } } label: { Label(DulcetStrings.addDevice, systemImage: "plus.circle") }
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
