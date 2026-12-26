#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

extension JoinDevice {
    static let app = "dulcet"

    /// This device by its model: the name the system has for it often holds a person's.
    @MainActor static var this: JoinDevice {
#if os(tvOS)
        .init(kind: .tv, name: "Apple TV")
#elseif os(macOS)
        .init(kind: .computer, name: "Mac")
#else
        UIDevice.current.userInterfaceIdiom == .pad ? .init(kind: .tablet, name: "iPad") : .init(kind: .phone, name: "iPhone")
#endif
    }

    var symbol: String { kind.symbol }

    /// Never empty, whatever the other side calls itself.
    var title: String { name.isEmpty ? kind.title : name }

    /// In a sentence on this device: "the other iPhone", when both are one.
    @MainActor var there: String { title == Self.this.title ? DulcetStrings.joinTheOther(title) : title }
}

extension JoinKind {
    var symbol: String {
        switch self {
        case .phone: "iphone"
        case .tablet: "ipad"
        case .tv: "tv"
        case .computer: "laptopcomputer"
        }
    }
    var title: String {
        switch self {
        case .phone: DulcetStrings.joinKindPhone
        case .tablet: DulcetStrings.joinKindTablet
        case .tv: DulcetStrings.joinKindTV
        case .computer: DulcetStrings.joinKindComputer
        }
    }
}

/// This device wants in. While its page is open, Dulcet on a signed-in device at home sees it. A phone picks that device and types the
/// code it shows. A television or a Mac shows a code and a QR itself; a Mac also picks, when the signed-in device is a television.
@MainActor @Observable
final class DulcetJoining {
    /// A signed-in device, connected right now, that shows its code once it's picked.
    struct Helper: Identifiable, Hashable {
        let id = UUID()
        let device: JoinDevice
        let session: JoinSession
        let place: String?
        let generation: Int
        /// The same one again, on a new connection.
        func isAgain(_ other: Helper) -> Bool { self != other && device == other.device && place == other.place }
        static func == (a: Helper, b: Helper) -> Bool { a.id == b.id }
        func hash(into hasher: inout Hasher) { hasher.combine(id) }
    }
    /// What the page shows. The connection breaks off and comes back whenever somebody returns to the page or to the app; the card
    /// keeps its place meanwhile, or the one below would slide under the finger.
    struct Card: Identifiable {
        let id = UUID()
        var helper: Helper
        var goneSince: ContinuousClock.Instant?
    }
    enum Step: Equatable { case waiting, signingIn, ended(String) }

    private(set) var helpers: [Helper] = []
    private(set) var cards: [Card] = []
    /// Six digits; nil on a phone, and after too many wrong tries until `newCode`.
    private(set) var digits: String?
    /// What the QR says; nil until somebody could come in with it, so also away from home.
    private(set) var ticket: String?
    private(set) var step: Step = .waiting
    /// The person said no to the local network, or hasn't answered yet.
    private(set) var refused = false
    /// No Wi-Fi and no cable: nobody could come in with a code.
    private(set) var isAway = false

    @ObservationIgnored let serving: any DulcetJoinServing
    /// Where an account that came over goes, beside what is saved here.
    @ObservationIgnored var beside: (DulcetAccountConnectRequest) async -> DulcetJoinedAccount = { .init($0) }
    /// Whoever is in goes on from here, once.
    @ObservationIgnored var arrived: (JoinArrival) -> Void = { _ in }
    @ObservationIgnored private let me = JoinDevice.this
    @ObservationIgnored private let code = JoinScreen(.code)
    @ObservationIgnored private let qr = JoinScreen(.qr)
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var port: UInt16?
    @ObservationIgnored private var began = ContinuousClock.now
    @ObservationIgnored private var stopped = ContinuousClock.now
    /// One is in: from the right code until its sign-in is over, and for good once that worked.
    @ObservationIgnored private var taken = false
    private static let patience = Duration.seconds(5)

    init(serving: any DulcetJoinServing) { self.serving = serving }
    deinit { task?.cancel() }

    var showsCode: Bool { me.kind == .tv || me.kind == .computer }

    /// The page came up. Announcing brings up the system's question about the local network.
    func start() {
        guard task == nil else { return }
        code.openedByPerson(); code.discard(); qr.discard()
        taken = false; step = .waiting; began = .now
        // Away for longer, it may be another place by now.
        if stopped.duration(to: began) > .seconds(120) { cards = [] } else { tidySoon() }
        let kind = me.kind, visit = generation
        task = Task { [weak self] in
#if os(macOS)
            let asking = Task { [weak self] in await self?.hearRefusal() }
            defer { asking.cancel() }
#endif
            while !Task.isCancelled {
                if let beacon = try? JoinBeacon(kind: kind) {
                    await withTaskCancellationHandler {
                        let port: UInt16
                        do { port = try await beacon.start() } catch { self?.refused = JoinFinder.isRefusal(error); return }
#if !os(macOS)
                        self?.refused = false
#endif
                        let fresh = Task { [weak self] in while !Task.isCancelled { self?.refresh(port); try? await Task.sleep(for: .seconds(5)) } }
                        for await connection in beacon.connections { Task { [weak self] in await self?.meet(connection, port, visit) } }
                        fresh.cancel()
                    } onCancel: { beacon.stop() }
                    beacon.stop()
                }
                self?.digits = nil; self?.ticket = nil
                try? await Task.sleep(for: .seconds(1))
            }
        }
    }

#if os(macOS)
    /// A Mac lets a listener that it keeps off the network believe that all is well; only a search is told. Asked until it's allowed.
    private func hearRefusal() async {
        while !Task.isCancelled {
            let finder = JoinFinder()
            let enough = Task { try? await Task.sleep(for: .seconds(2)); finder.stop() }
            var no = false
            for await state in finder.states { no = state == .refused; break }
            enough.cancel(); finder.stop()
            guard !Task.isCancelled else { return }
            refused = no
            guard no else { return }
            try? await Task.sleep(for: .seconds(3))
        }
    }
#endif

    func stop() {
        generation += 1
        if task != nil { stopped = .now }
        task?.cancel(); task = nil
        digits = nil; ticket = nil
        let open = helpers
        helpers = []
        open.forEach { $0.session.close(); gone($0) }
    }

    /// Whether another one here goes by the same name, somewhere else.
    func hasTwin(_ one: Helper) -> Bool { helpers.contains { $0.device == one.device && $0.place != one.place } }

    /// The same digits and the same QR until one is used up or too old.
    private func refresh(_ port: UInt16) {
        guard showsCode, task?.isCancelled == false else { return }
        self.port = port
        let at = JoinHome.addresses()
        isAway = at.isEmpty
        ticket = at.isEmpty || taken ? nil : qr.show().map { JoinTicket(kind: me.kind, port: port, addresses: at, secret: $0).text }
        digits = ticket == nil ? nil : code.show()?.digits
    }

    /// Somebody at this screen asked for one, after too many wrong tries.
    func newCode() {
        code.openedByPerson()
        if let port { refresh(port) }
    }

    private func meet(_ connection: JoinConnection, _ port: UInt16, _ visit: Int) async {
        let session = JoinSession(role: .joiner, me: me, app: JoinDevice.app, channel: connection)
        guard let (peer, way) = try? await session.greet(), generation == visit else { session.close(); return }
        if way == .init(shows: .helper, by: .code), me.kind != .tv {
            let helper = Helper(device: peer, session: session, place: connection.place, generation: visit)
            show(helper)
            connection.whenClosed { [weak self] in Task { @MainActor in self?.helpers.removeAll { $0 == helper }; self?.gone(helper) } }
            return
        }
        defer { session.close(); if generation == visit { refresh(port) } }
        // A phone never shows a code to somebody who comes along.
        guard showsCode, way.shows == .joiner else { return }
        let screen = way.by == .qr ? qr : code
        guard (try? await session.show(screen, wanted: { await MainActor.run { [weak self] in
            guard let self, generation == visit, !taken else { return nil }
            let secret = screen.show(); refresh(port); return secret
        } })) != nil else { return }
        // Whoever read or photographed the other one doesn't come in after this device was let in.
        guard generation == visit, !taken else { return }
        step = .signingIn
        do { try await signIn(session, visit: visit) }
        catch { if generation == visit { step = .ended(Self.words(error, there: nil)) } }
    }

    /// The line is proven, whichever way: this device gets in.
    func signIn(_ session: JoinSession, visit: Int) async throws {
        guard generation == visit, !Task.isCancelled, !taken else { session.close(); return }
        taken = true; code.discard(); qr.discard()
        var signedIn = false
        defer { if generation == visit, !signedIn { taken = false } }
        switch try await session.signIn(as: me, with: serving) {
        case .signedIn(let new):
            guard generation == visit, !Task.isCancelled else { serving.end(new.joined); return }
            let account = await beside(new.joined)
            guard generation == visit, !Task.isCancelled else { serving.end(new.joined); return }
            signedIn = true
            arrived(.signedIn(account))
        case .password(let new):
            guard generation == visit, !Task.isCancelled else { return }
            let account = await beside(new.joined)
            guard generation == visit, !Task.isCancelled else { return }
            step = .waiting
            arrived(.password(account))
        }
    }

    private func show(_ helper: Helper) {
        helpers.append(helper)
        if let place = cards.firstIndex(where: { $0.goneSince != nil && $0.helper.isAgain(helper) }) {
            cards[place].helper = helper; cards[place].goneSince = nil
        } else { withAnimation { cards.append(Card(helper: helper)) } }
    }
    private func gone(_ helper: Helper) {
        guard let place = cards.firstIndex(where: { $0.helper == helper && $0.goneSince == nil }) else { return }
        cards[place].goneSince = .now
        tidySoon()
    }
    private func tidySoon() {
        Task { [weak self] in
            try? await Task.sleep(for: Self.patience)
            guard let self, task != nil, began.duration(to: .now) >= Self.patience else { return }
            withAnimation { self.cards.removeAll { $0.goneSince.map { $0.duration(to: .now) >= Self.patience } ?? false } }
        }
    }

    /// `there` is the device that shows the code, where the person picked one.
    static func words(_ error: any Error, there: String?) -> String {
        let this = JoinDevice.this.title, other = there ?? DulcetStrings.joinYourOtherDevice
        switch error {
        case JoinSession.Failure.tooManyTries: return DulcetStrings.joinTooManyTries
        case JoinSession.Failure.refused, DulcetDeviceProblem.refused, DulcetDeviceProblem.gone: return DulcetStrings.joinRefused(this, by: other)
        case JoinSession.ServerFailure.otherServer: return DulcetStrings.joinOtherServer(this)
        case JoinSession.ServerFailure.busy, DulcetDeviceProblem.busy: return DulcetStrings.joinServerBusy
        case JoinSession.ServerFailure.notReached, DulcetDeviceProblem.unreachable: return DulcetStrings.joinServerNotReached(this)
        case JoinSession.ServerFailure.approvedSomethingElse: return DulcetStrings.joinNotApproved(this)
        case is DulcetDeviceProblem: return DulcetStrings.joinKeyFailed(this)
        default: return DulcetStrings.joinBrokeOff(other)
        }
    }
}
#endif
