#if os(macOS) || os(iOS)
import CryptoKit
import SwiftUI

/// Each of a person's devices says once that another one was let in as them. Not a television: whoever sits in front of it may be a guest.
@MainActor @Observable
final class DulcetNewDevices {
    /// The one the person is asked about now.
    private(set) var asking: DulcetOwnDevice?
    private(set) var username = ""
    @ObservationIgnored private let serving: any DulcetJoinServing
    @ObservationIgnored private let kept: UserDefaults
    @ObservationIgnored private var place = ""
    @ObservationIgnored private var waiting: [DulcetOwnDevice] = []
    /// Let in from this device, with a yes given here. Kept: the app may be closed before the next look.
    private var letInHere: [String] {
        get { kept.stringArray(forKey: "dulcet.devices.letInHere") ?? [] }
        set { kept.set(newValue, forKey: "dulcet.devices.letInHere") }
    }
    @ObservationIgnored private var looked: ContinuousClock.Instant?

    init(serving: any DulcetJoinServing, kept: UserDefaults = .standard) { self.serving = serving; self.kept = kept }

    func letIn(_ name: String) {
        letInHere.append(name)
        looked = nil
        Task { await look() }
    }

    /// Once an hour is enough, and never while somebody is being asked.
    func look() async {
        guard asking == nil, looked.map({ $0.duration(to: .now) > .seconds(3600) }) ?? true, let account = serving.account() else { return }
        defer { account.access.close() }
        let before = letInHere
        guard let server = try? await account.access.offeredBy(), let devices = try? await account.access.devices(), asking == nil else { return }
        looked = .now
        username = account.username
        // Whose list it is says nothing to whoever reads these settings.
        place = "dulcet.devices.known." + SHA256.hash(data: Data("\(server)\n\(username)".utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
        var new = Self.new(in: devices, known: kept.stringArray(forKey: place))
        var mine = letInHere
        new.removeAll { one in
            guard let at = mine.firstIndex(of: one.name) else { return false }
            mine.remove(at: at)
            return true
        }
        // Whoever was let in before this look and isn't on the list has gone again.
        letInHere = mine.filter { !before.contains($0) }
        kept.set(devices.map(\.id).filter { id in !new.contains { $0.id == id } }, forKey: place)
        waiting = new
        next()
    }

    /// The oldest first. On the first look everything is known already.
    nonisolated static func new(in devices: [DulcetOwnDevice], known: [String]?) -> [DulcetOwnDevice] {
        guard let known else { return [] }
        return devices.filter { !$0.isThisOne && !known.contains($0.id) }.sorted { ($0.added ?? .distantPast) < ($1.added ?? .distantPast) }
    }

    /// The person has seen it. Whether it could be removed, if they wanted that.
    func answered(remove: Bool) async -> Bool {
        guard let one = asking else { return true }
        asking = nil
        kept.set((kept.stringArray(forKey: place) ?? []) + [one.id], forKey: place)
        var worked = true
        if remove {
            let access = serving.account()?.access
            do { if let access { try await access.remove(one.id) } else { worked = false } } catch DulcetDeviceProblem.gone {} catch { worked = false }
            access?.close()
        }
        // One question has to be off the screen before the next.
        try? await Task.sleep(for: .milliseconds(700))
        next()
        return worked
    }

    private func next() { if asking == nil, !waiting.isEmpty { asking = waiting.removeFirst() } }
}

struct DulcetNewDeviceQuestion: ViewModifier {
    let store: DulcetPresentationStore
    var shows = true
    @Environment(\.scenePhase) private var scenePhase

    private var isIn: Bool { if case .connected = store.snapshot.accountConnection { scenePhase == .active } else { false } }

    func body(content: Content) -> some View {
        if let model = store.joining {
            let new = model.newDevices
            content
                .task(id: isIn) {
                    while isIn, !Task.isCancelled {
                        await new.look()
                        try? await Task.sleep(for: .seconds(600))
                    }
                }
                .alert(DulcetStrings.newDevice(new.asking.map(DulcetDevicesPage.name)), isPresented: Binding(get: { shows && new.asking != nil }, set: { _ in }),
                       presenting: new.asking) { _ in
                    Button(DulcetStrings.newDeviceKeep, role: .cancel) { Task { _ = await new.answered(remove: false) } }
                    Button(DulcetStrings.removeDevice, role: .destructive) {
                        Task { if await !new.answered(remove: true) { model.notice = DulcetStrings.removeDeviceFailed } }
                    }
                } message: { Text(DulcetStrings.newDeviceBody($0, as: new.username)) }
        } else { content }
    }
}
#endif
