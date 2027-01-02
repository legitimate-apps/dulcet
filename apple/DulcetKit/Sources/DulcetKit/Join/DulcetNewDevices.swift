#if os(macOS) || os(iOS)
import CryptoKit
import SwiftUI

/// Each of a person's devices says once that another one was let in as them. Not a television: whoever sits in front of it may be a guest.
@MainActor @Observable
final class DulcetNewDevices {
    /// A device to ask about, and whose it is: only there it can be removed.
    struct Question: Equatable {
        let device: DulcetOwnDevice, username: String
        fileprivate let place: String
    }
    /// The one the person is asked about now.
    private(set) var asking: Question?
    @ObservationIgnored private let serving: any DulcetJoinServing
    @ObservationIgnored private let kept: UserDefaults
    @ObservationIgnored private var waiting: [Question] = []
    /// The ids that this device let others in as: that of its own key, or of the session a password opened. Kept: the app may be closed
    /// before the next look.
    private var own: [String] { kept.stringArray(forKey: Self.letInAs) ?? [] }
    private static let letInAs = "dulcet.devices.letInAs"
    @ObservationIgnored private var looked: ContinuousClock.Instant?
    /// Counts up with every change of the account.
    @ObservationIgnored private var turn = 0

    init(serving: any DulcetJoinServing, kept: UserDefaults = .standard) { self.serving = serving; self.kept = kept }

    /// A yes was given here, as `id`.
    func letIn(as id: String) {
        if !own.contains(id) { kept.set(own + [id], forKey: Self.letInAs) }
        looked = nil
        Task { await look() }
    }

    /// Somebody else is signed in here now, or nobody.
    func forget() { turn += 1; asking = nil; waiting = []; looked = nil }

    /// Once an hour is enough, and never while somebody is being asked.
    func look() async {
        guard asking == nil, looked.map({ $0.duration(to: .now) > .seconds(3600) }) ?? true, let account = serving.account() else { return }
        defer { account.access.close() }
        let asked = turn
        guard let server = try? await account.access.offeredBy(), let devices = try? await account.access.devices(), asking == nil, turn == asked else { return }
        looked = .now
        let place = Self.place(server, account.username)
        let new = Self.new(in: devices, known: kept.stringArray(forKey: place), own: own)
        kept.set(devices.map(\.id).filter { id in !new.contains { $0.id == id } }, forKey: place)
        waiting = new.map { Question(device: $0, username: account.username, place: place) }
        next()
    }

    /// Where the known ones of an account are kept. Whose list it is says nothing to whoever reads these settings.
    private static func place(_ server: String, _ username: String) -> String {
        "dulcet.devices.known." + SHA256.hash(data: Data("\(server)\n\(username)".utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
    }

    /// The oldest first. On the first look everything is known already. So is what this device let in, whether as itself or as one of
    /// `own`; by that and never by a name, which two can share.
    nonisolated static func new(in devices: [DulcetOwnDevice], known: [String]?, own: [String] = []) -> [DulcetOwnDevice] {
        guard let known else { return [] }
        let here = Set(own + devices.filter(\.isThisOne).map(\.id))
        return devices.filter { !$0.isThisOne && !known.contains($0.id) && !($0.letInByID.map(here.contains) ?? false) }.sorted { ($0.added ?? .distantPast) < ($1.added ?? .distantPast) }
    }

    /// The person has seen it. Whether it could be removed, if they wanted that.
    func answered(remove: Bool) async -> Bool {
        guard let one = asking else { return true }
        asking = nil
        kept.set((kept.stringArray(forKey: one.place) ?? []) + [one.device.id], forKey: one.place)
        let worked = remove ? await removes(one) : true
        // One question has to be off the screen before the next.
        try? await Task.sleep(for: .milliseconds(700))
        next()
        return worked
    }

    private func removes(_ one: Question) async -> Bool {
        guard let account = serving.account() else { return false }
        defer { account.access.close() }
        do {
            // Another server would say that it has no such device, and it would seem to be gone.
            guard try await Self.place(account.access.offeredBy(), account.username) == one.place else { return false }
            try await account.access.remove(one.device.id)
            return true
        } catch DulcetDeviceProblem.gone { return true } catch { return false }
    }

    private func next() { if asking == nil, !waiting.isEmpty { asking = waiting.removeFirst() } }
}

struct DulcetNewDeviceQuestion: ViewModifier {
    let store: DulcetPresentationStore
    var shows = true
    @Environment(\.scenePhase) private var scenePhase

    private var isIn: Bool { if case .connected = store.snapshot.accountConnection { scenePhase == .active && !store.isDemoGuest } else { false } }
    private var account: [String] { store.librarySession?.account.map { [$0.providerInstanceID, $0.username] } ?? [] }

    func body(content: Content) -> some View {
        if let model = store.joining {
            let new = model.newDevices
            content
                .onChange(of: account) { new.forget() }
                .task(id: isIn) {
                    while isIn, !Task.isCancelled {
                        await new.look()
                        try? await Task.sleep(for: .seconds(600))
                    }
                }
                .alert(DulcetStrings.newDevice(new.asking.map { DulcetDevicesPage.name($0.device) }), isPresented: Binding(get: { shows && new.asking != nil }, set: { _ in }),
                       presenting: new.asking) { _ in
                    Button(DulcetStrings.newDeviceKeep, role: .cancel) { Task { _ = await new.answered(remove: false) } }
                    Button(DulcetStrings.removeDevice, role: .destructive) {
                        Task { if await !new.answered(remove: true) { model.notice = DulcetStrings.removeDeviceFailed } }
                    }
                } message: { Text(DulcetStrings.newDeviceBody($0.device, as: $0.username)) }
        } else { content }
    }
}
#endif
