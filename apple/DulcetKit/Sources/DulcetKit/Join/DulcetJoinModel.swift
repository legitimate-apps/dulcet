#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// Getting this device in, and letting others in, for the account page. Installed by the production composition.
@MainActor @Observable
public final class DulcetJoinModel {
    @ObservationIgnored let serving: any DulcetJoinServing
    /// This device wants in.
    let joining: DulcetJoining
#if !os(tvOS)
    /// Others that were let in elsewhere as the person signed in here.
    let newDevices: DulcetNewDevices
#endif
    /// The server keeps a list of the devices that were let in.
    private(set) var listsDevices = false
    /// How letting one in ended, when its page was gone by then.
    var notice: String?
    /// After signing in through another device: the old address of the same server, which keeps what was downloaded.
    @ObservationIgnored var staysAt: String?
    enum Page: String, Identifiable { case join, add, devices; var id: String { rawValue } }
    /// The page that is open: "Sign In with Another Device", and on a Mac all three.
    var page: Page?
    /// What a link brought, until the page that wants it is there.
    var linkedCode: String?
    var linkedServer: String?
    /// Another device said yes, and the sign-in with what it gave is on its way.
    var wasLetIn = false
    /// A server to sign in to with a password, if the person says that it is theirs.
    var offered: DulcetJoinedAccount?

    public init(serving: any DulcetJoinServing) { 
        self.serving = serving; joining = DulcetJoining(serving: serving)
#if !os(tvOS)
        newDevices = DulcetNewDevices(serving: serving)
#endif
    }

    /// "iPhone", "iPad", "Mac", "Apple TV".
    public static var thisDevice: String { JoinDevice.this.name }

    /// The Account sheet is gone, with whatever page was open in it.
    func accountClosed() { page = nil; joining.stop(); linkedCode = nil; linkedServer = nil; offered = nil }

    /// Whether the account page has to open for it.
    func open(_ link: DulcetJoinLink) -> Bool {
        switch link {
        case .server(let address): linkedServer = address
        case .newDevice(let code):
            guard serving.hasAccount else { notice = DulcetStrings.joinSignInFirst(JoinDevice.this.title); return false }
            linkedCode = code
            page = .add
        case .services: return false
        }
        return true
    }

    /// A device key that nobody holds any more: it would stand in the list of devices, and work, all the same.
    public func end(_ request: DulcetAccountConnectRequest) { serving.end(request) }

    /// Somebody is signed in at `address` now.
    func signedIn(at address: String) {
        wasLetIn = false
        guard let staysAt else { return }
        self.staysAt = nil
#if !os(tvOS)
        // An Apple TV downloads nothing.
        if address != staysAt { notice = DulcetStrings.joinStaysAt(JoinDevice.this.title, staysAt) }
#endif
    }

    func look() async {
        guard let access = serving.account()?.access else { listsDevices = false; return }
        defer { access.close() }
        do { _ = try await access.offeredBy(); listsDevices = true } catch DulcetDeviceProblem.notOffered { listsDevices = false } catch {}
    }

    /// This device signs out: its own key ends, if the server can be reached. Before the credentials are deleted.
    public func leave() {
        listsDevices = false
        serving.account()?.access.leave()
    }
}

extension DulcetAccountConnectRequest {
    /// What stands in the password's place is this device's own key, which a server of ours gave it.
    var holdsDeviceKey: Bool { password.hasPrefix("dulcet_dk_") }
}

/// Account → Devices: everything that was let in, the newest on top, each with its own Remove.
struct DulcetDevicesPage: View {
    let model: DulcetJoinModel
    /// This device was removed: the account goes with it.
    let signOut: () -> Void
    @State private var devices: [DulcetOwnDevice]?
    @State private var failed = false
    @State private var removing: DulcetOwnDevice?
    @State private var couldNotRemove = false
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        Form {
            if let devices {
                Section {
                    if devices.isEmpty { Text(DulcetStrings.devicesNone) }
                    ForEach(devices) { row($0) }
                } footer: { Text(DulcetStrings.devicesNote) }
            } else if failed {
                Section {
                    Text(DulcetStrings.devicesFailed)
                    Button(DulcetStrings.tryAgain) { Task { await load() } }
                }
            } else { ProgressView().frame(maxWidth: .infinity) }
        }
        .formStyle(.grouped)
#if os(tvOS)
        .frame(maxWidth: DulcetMetrics.tvFormWidth).frame(maxWidth: .infinity)
        .background(DulcetTVStationaryTabBar())
        .toolbar(.visible, for: .tabBar)
#else
        .refreshable { await load() }
#endif
        .dulcetNavigationTitle(DulcetStrings.devices, keepsTVNavigationBar: false)
        .accessibilityIdentifier("dulcet.devices")
        .task { await load() }
        .confirmationDialog(DulcetStrings.removeDeviceQuestion(removing.map(Self.name)), isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }),
                            titleVisibility: .visible, presenting: removing) { device in
            Button(DulcetStrings.removeDevice, role: .destructive) { if device.isThisOne { signOut() } else { Task { await remove(device) } } }
            Button(DulcetStrings.cancel, role: .cancel) {}
        } message: { Text($0.isThisOne ? DulcetStrings.removeThisDeviceBody : DulcetStrings.removeDeviceBody) }
        .alert(DulcetStrings.removeDeviceFailed, isPresented: $couldNotRemove) {}
    }

    static func name(_ device: DulcetOwnDevice) -> String { device.name.isEmpty ? device.kind?.title ?? DulcetStrings.joinKindComputer : device.name }

    private func row(_ device: DulcetOwnDevice) -> some View {
        let row = typeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.sm)) : AnyLayout(HStackLayout(spacing: DulcetSpacing.sm))
        return row {
            Label {
                VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                    Text(Self.name(device))
                    ForEach(lines(device), id: \.self) { Text($0).font(.footnote).dulcetForeground(.secondaryTextOnControl) }
                }
            } icon: { Image(systemName: device.kind?.symbol ?? "music.note.house") }
            .accessibilityElement(children: .combine)
            .frame(maxWidth: .infinity, alignment: .leading)
            Button(DulcetStrings.removeDevice, role: .destructive) { removing = device }
#if !os(tvOS)
                .buttonStyle(.borderless)
#endif
                .accessibilityLabel(DulcetStrings.removeDeviceSpoken(Self.name(device)))
        }
        .accessibilityIdentifier("dulcet.devices.row")
    }

    private func lines(_ device: DulcetOwnDevice) -> [String] {
        let added = device.added?.formatted(date: .abbreviated, time: .omitted)
        let letIn = added.map { on in device.letInBy.map { DulcetStrings.deviceLetInBy($0, on: on) } ?? DulcetStrings.deviceLetIn(on) }
        let used = device.isThisOne ? DulcetStrings.thisDevice : device.lastUsed.map(lastUsed)
        return [used, letIn].compactMap { $0 }
    }

    /// The server writes it down once an hour, so minutes would be made up.
    private func lastUsed(_ then: Date) -> String {
        then.timeIntervalSinceNow > -3600 ? DulcetStrings.deviceUsedLately : DulcetStrings.deviceLastUsed(then.formatted(.relative(presentation: .named)))
    }

    private func load() async {
        guard let account = model.serving.account() else { failed = devices == nil; return }
        let access = account.access
        defer { access.close() }
        do { devices = try await access.devices(); failed = false } catch { if !Task.isCancelled { failed = devices == nil } }
    }

    private func remove(_ device: DulcetOwnDevice) async {
        guard let access = model.serving.account()?.access else { couldNotRemove = true; return }
        do { try await access.remove(device.id) } catch DulcetDeviceProblem.gone {} catch { couldNotRemove = true }
        access.close()
        await load()
    }
}
#endif
