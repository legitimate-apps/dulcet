#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI
#if os(iOS)
import UIKit
#endif

/// This device is signed in and lets others in while its page is open: it scans or takes the code a new television or computer shows,
/// and shows one itself to a new phone or tablet. A television only shows.
@MainActor @Observable
final class DulcetHelping {
    struct NewDevice: Identifiable, Equatable {
        let id: String, device: JoinDevice, session: JoinSession
        static func == (a: NewDevice, b: NewDevice) -> Bool { a.id == b.id && a.session === b.session }
    }
    enum Step: Equatable {
        case looking
        /// A new phone wants the code on this screen.
        case showing(JoinDevice, code: String)
        /// The code on the new screen is typed here.
        case typing(NewDevice, again: Bool)
        case asking(String, JoinKind)
        case working
        case done(String)
        case failed(String)
    }
    private(set) var found: [NewDevice] = []
    private(set) var step: Step = .looking
    /// The person said no to the local network.
    private(set) var refused = false
    /// After the yes: nothing on this device stops it any more, and how it ended is always said.
    private(set) var handingOver = false
    /// Whether the server gives each device its own key. Without that the new one asks for the password. Nil: it hasn't answered yet.
    private(set) var givesKeys: Bool?
    private(set) var username = ""
    /// How it ended, when the page is gone by then.
    @ObservationIgnored var tell: (String) -> Void = { _ in }
    /// This one is in, with a yes given here.
    @ObservationIgnored var isIn: (String) -> Void = { _ in }
    @ObservationIgnored private var own = ""

    @ObservationIgnored private let serving: any DulcetJoinServing
    @ObservationIgnored private var addresses: [String] = []
    /// From opening the page until it's gone, or until who was agreed to is in.
    @ObservationIgnored private var access: (any DulcetDeviceAccess)?
    @ObservationIgnored private var instanceID: String?
    /// The server doesn't take this device itself any more, so it can't let anybody in.
    @ObservationIgnored private var notIn = false
    @ObservationIgnored private let me = JoinDevice.this
    @ObservationIgnored private let screen = JoinScreen(.code)
    @ObservationIgnored private var search: Task<Void, Never>?
    @ObservationIgnored private var meetings: [JoinFinder.Found: Task<Void, Never>] = [:]
    /// Whose first page is open and who has no place: the longest waiting first. Whoever had a turn goes to the end, so that names nobody
    /// answers for don't keep a real device out.
    @ObservationIgnored private var waiting: [JoinFinder.Found] = []
    private static let most = 8, mostPerAddress = 2
    @ObservationIgnored private var work: Task<Void, Never>?
    /// The one being let in; nobody else gets a turn until that is over.
    @ObservationIgnored private var current: JoinSession?
    @ObservationIgnored private var answer: CheckedContinuation<Bool, Never>?
    /// Whose code is on this screen; the next one waits until it's gone, also when both call themselves iPhone.
    @ObservationIgnored private var shown: JoinSession?
    @ObservationIgnored private var name = ""
    /// Phones that were sent away, by their address, until the page is opened again.
    @ObservationIgnored private var sentAway: Set<String> = []
    @ObservationIgnored private var shownPlace: String?
#if os(iOS)
    @ObservationIgnored private var background = UIBackgroundTaskIdentifier.invalid
#endif

    init(serving: any DulcetJoinServing) { self.serving = serving }

    /// No code, no question and nobody on the way: somebody else may have a turn.
    var isFree: Bool { switch step { case .looking, .done, .failed: current == nil; default: false } }

    // MARK: Looking

    func start() {
        guard search == nil else { return }
        if access == nil {
            guard let account = serving.account() else { return }
            username = account.username; addresses = account.addresses; access = account.access; givesKeys = nil; notIn = false; own = ""
        }
        screen.openedByPerson(); sentAway = []
        Task { [weak self] in await self?.askServer() }
        search = Task { [weak self] in
            while !Task.isCancelled {
                let finder = JoinFinder()
                await withTaskCancellationHandler {
                    for await state in finder.states {
                        guard let self else { return }
                        switch state {
                        case .refused: self.refused = true
                        case .found(let all): self.refused = false; self.see(all)
                        }
                    }
                } onCancel: { finder.stop() }
                finder.stop()
                try? await Task.sleep(for: .seconds(1))
            }
        }
    }
    func stop() {
        search?.cancel(); search = nil
        // Its digits go with the page, or their count of wrong tries would start again with them.
        screen.discard()
        meetings.values.forEach { $0.cancel() }; meetings = [:]; waiting = []
        found = []
        // How it ended stays on the page.
        switch step { case .done, .failed: break; default: back() }
        if !handingOver { letGo() }
    }
    private func letGo() { access?.close(); access = nil }
    private func askServer() async {
        while !Task.isCancelled, givesKeys == nil, !notIn, let access {
            do {
                let id = try await access.offeredBy()
                own = try await access.check()
                instanceID = id; givesKeys = true
            }
            catch DulcetDeviceProblem.notOffered { instanceID = nil; givesKeys = false }
            catch DulcetDeviceProblem.signInAgain {
                // Not asked again before somebody wants it: with a password that has changed that would lock this address out.
                notIn = true
                guard current == nil, search != nil else { return }
                screen.discard(); shown?.close(); shown = nil
                step = .failed(DulcetStrings.joinSignInAgain(me.title))
            }
            catch { try? await Task.sleep(for: .seconds(3)) }
        }
    }
    private func see(_ all: Set<JoinFinder.Found>) {
        for (one, meeting) in meetings where !all.contains(one) { meeting.cancel(); meetings[one] = nil }
        waiting.removeAll { !all.contains($0) }
        waiting += all.filter { meetings[$0] == nil && !waiting.contains($0) }
        meetSome()
    }
    private func meetSome() {
        for one in waiting {
            guard let way = JoinSession.Way.code(helper: me.kind, joiner: one.kind), meetings.count < Self.most,
                  meetings.keys.count(where: { $0.address == one.address }) < Self.mostPerAddress else { continue }
            waiting.removeAll { $0 == one }
            meetings[one] = Task { [weak self] in
                await self?.meet(one, way)
                try? await Task.sleep(for: .seconds(2))
                // Its page is still open: a broken connection is made again.
                guard !Task.isCancelled, let self else { return }
                meetings[one] = nil; waiting.append(one); meetSome()
            }
        }
    }
    private func meet(_ one: JoinFinder.Found, _ way: JoinSession.Way) async {
        guard let connection = try? await JoinConnection.open(address: one.address, port: one.port) else { return }
        let session = JoinSession(role: .helper, me: me, app: JoinDevice.app, channel: connection), place = one.address
        defer { session.close() }
        guard !sentAway.contains(place), let device = try? await session.meet() else { return }
        if way.shows == .helper { return await show(to: device, session, way, at: place) }
        // It shows a code or a QR; the person picks it when it's theirs.
        let new = NewDevice(id: "\(one.address) \(one.port)", device: device, session: session)
        withAnimation { found.append(new) }
        await withTaskCancellationHandler { await withCheckedContinuation { gone in connection.whenClosed { gone.resume() } } } onCancel: {
            Task { @MainActor [weak self] in if self?.current !== session { session.close() } }
        }
        withAnimation { found.removeAll { $0 == new } }
    }

    // MARK: This screen shows the code

    private func show(to device: JoinDevice, _ session: JoinSession, _ way: JoinSession.Way, at place: String) async {
        defer { if shown === session { shown = nil } }
        do {
            try await session.answer(way)
            try await session.show(screen) { await self.bringUp(for: device, session, at: place) }
        } catch {
            if shown === session, case .showing = step { step = .looking }
            return
        }
        // Its code was still on this screen.
        guard current == nil, shown === session, case .showing = step else { return }
        current = session; step = .working
        let asked = Task { do { try await proven(session, device) } catch { fail(error, session) } }
        work = asked
        await asked.value
    }
    /// The phone whose code or question is on this screen isn't wanted.
    func sendAway() {
        guard !handingOver else { return }
        if let shownPlace { sentAway.insert(shownPlace) }
        screen.discard()
        shown?.close(); shown = nil; shownPlace = nil
        back()
    }
    private func bringUp(for device: JoinDevice, _ session: JoinSession, at place: String) -> JoinSecret? {
        guard current == nil, search != nil, !sentAway.contains(place), shown == nil || shown === session else { return nil }
        switch step { case .looking, .showing: break; default: return nil }
        guard let secret = screen.show(), let digits = secret.digits else { return nil }
        shown = session; shownPlace = place; step = .showing(device, code: digits)
        return secret
    }

    // MARK: The new screen shows it

    func scan(_ ticket: JoinTicket) {
        guard current == nil, step == .looking else { return }
        step = .working
        work = Task {
            var connection: JoinConnection?
            for address in ticket.addresses + ticket.addresses where connection == nil { connection = try? await JoinConnection.open(address: address, port: ticket.port) }
            guard !Task.isCancelled else { connection?.close(); return }
            guard let connection else { step = .failed(DulcetStrings.joinNotReached); return }
            let session = JoinSession(role: .helper, me: me, app: JoinDevice.app, channel: connection)
            current = session
            do {
                let device = try await session.meet()
                try await session.answer(.init(shows: .joiner, by: .qr))
                do {
                    guard try await session.askForCode(), try await session.enter(ticket.secret) == .proven else { throw JoinSession.Failure.refused }
                } catch JoinSession.Failure.tooManyTries {
                    // A square code has one try, and a wrong one is an old one: nobody typed it.
                    throw JoinSession.Failure.refused
                }
                try await proven(session, device)
            } catch { fail(error, session) }
        }
    }
    /// From a link: the phone's own camera read it. Whoever is being let in right now comes first.
    func read(_ code: String) {
        guard isFree else { return }
        start()
        back()
        if let ticket = JoinTicket(code) { scan(ticket) } else { unreadable() }
    }
    /// One of ours, but not one this version can read.
    func unreadable() {
        guard current == nil, step == .looking else { return }
        step = .failed(DulcetStrings.joinUnreadable)
    }
    func pick(_ new: NewDevice) {
        guard current == nil, step == .looking else { return }
        current = new.session; step = .working
        work = Task {
            do {
                try await new.session.answer(.init(shows: .joiner, by: .code))
                try await type(new, again: false)
            } catch { fail(error, new.session) }
        }
    }
    private func type(_ new: NewDevice, again: Bool) async throws {
        guard try await new.session.askForCode() else {
            current?.close(); current = nil
            step = .failed(DulcetStrings.joinShowsNoCode(new.device.title))
            return
        }
        step = .typing(new, again: again)
    }
    func enter(_ secret: JoinSecret) {
        guard case .typing(let new, _) = step else { return }
        step = .working
        work = Task {
            do {
                if try await new.session.enter(secret) == .proven { try await proven(new.session, new.device) } else { try await type(new, again: true) }
            } catch { fail(error, new.session) }
        }
    }

    // MARK: The code was right

    /// On a television the code is the yes: it takes being in front of it. Everywhere else the person here is asked, whichever way the
    /// code came, and only their yes hands anything over: a phone lies open on a table.
    private func proven(_ session: JoinSession, _ device: JoinDevice) async throws {
        let outcome: JoinSession.Outcome?
        // On a television nobody is asked any more: from here on, leaving the page keeps nobody out.
        if me.kind == .tv { handingOver = true }
        do {
            guard try await serverAnswers(session) else {
                return end(session, .failed(notIn ? DulcetStrings.joinSignInAgain(me.title) : DulcetStrings.joinServerSilent(me.title)))
            }
            guard let access else { throw JoinSession.Failure.gone }
            outcome = try await session.letIn(username: username, addresses: addresses, instanceID: instanceID, access: access, notIn: { await self.isNotIn() }) { asked in
                await self.agreed(to: asked, device, session)
            }
        } catch JoinSession.Failure.refused where handingOver {
            // The code was right; it was the server that said no.
            return end(session, .failed(notIn ? DulcetStrings.joinSignInAgain(me.title) : DulcetStrings.joinServerSaidNo))
        }
        guard let outcome else {
            guard current === session else { return }
            handingOver = false
            if shown === session { sendAway() } else { back() }
            return
        }
        if outcome == .signedIn { isIn(own) }
        end(session, words(outcome))
    }
    /// Whether the server gives out keys has to be known by now. A server that is off or out of reach is waited for only a moment, and
    /// not at all once the new device has left.
    private func serverAnswers(_ session: JoinSession) async throws -> Bool {
        let end = ContinuousClock.now + .seconds(15)
        while givesKeys == nil, !notIn, ContinuousClock.now < end {
            guard !session.isOver else { throw JoinSession.Failure.gone }
            try await Task.sleep(for: .milliseconds(200))
        }
        return givesKeys != nil
    }
    private func isNotIn() { notIn = true }
    private func agreed(to name: String, _ device: JoinDevice, _ session: JoinSession) async -> Bool {
        guard current === session, !Task.isCancelled else { return false }
        self.name = name.isEmpty ? device.kind.title : name
        if me.kind == .tv {
            // The name on the screen is all that anybody saw, so whoever comes in has to be that one.
            guard name == device.name else { return false }
        } else {
            step = .asking(self.name, device.kind)
            guard await withCheckedContinuation({ answer = $0 }), current === session else { return false }
        }
        step = .working; handingOver = true
#if os(iOS)
        // Somebody may leave the app right after the yes.
        background = UIApplication.shared.beginBackgroundTask { [weak self] in self?.rest() }
#endif
        return true
    }
    func say(_ yes: Bool) { answer?.resume(returning: yes); answer = nil }

    // MARK: How it ended

    /// Ends whatever is going on and looks again. What has been agreed to goes on.
    func back() {
        guard !handingOver else { return }
        work?.cancel(); work = nil
        current?.close(); current = nil
        say(false)
        step = .looking
        guard notIn else { return }
        notIn = false; givesKeys = nil
        Task { [weak self] in await self?.askServer() }
    }
    private func end(_ session: JoinSession, _ how: Step) {
        session.close()
        guard current === session else { return }
        current = nil; handingOver = false; rest()
        if search == nil {
            // Nobody sees the page now.
            letGo()
            if case .done(let text) = how { tell(text) } else if case .failed(let text) = how { tell(text) }
            step = .looking
        } else { step = how }
    }
    private func rest() {
#if os(iOS)
        if background != .invalid { UIApplication.shared.endBackgroundTask(background); background = .invalid }
#endif
    }
    private func words(_ outcome: JoinSession.Outcome) -> Step {
        switch outcome {
        case .signedIn: .done(DulcetStrings.joinIsIn(name, as: username))
        case .askedForPassword: .done(DulcetStrings.joinAsksPassword(name, of: username))
        case .notReached: .failed(DulcetStrings.joinCouldNotReach(name))
        case .noAnswer: .failed(DulcetStrings.joinNoAnswer(name))
        case .somethingElseMayBeIn: .failed(DulcetStrings.joinSomethingElse(name))
        }
    }
    private func fail(_ error: any Error, _ session: JoinSession) {
        guard current === session else { return }
        let text = switch error as? JoinSession.Failure {
        case .tooManyTries: DulcetStrings.joinTooManyTries
        case .refused: DulcetStrings.joinNotValid
        default: DulcetStrings.joinBrokeOffAgain
        }
        end(session, .failed(text))
    }
}
#endif
