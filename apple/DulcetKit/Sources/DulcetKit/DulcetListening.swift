#if os(iOS) || os(macOS)
import AVFoundation
import Combine
import CoreTransferable
import GroupActivities
import Observation
import OSLog
#if os(macOS)
import AppKit
#endif

/// "Listen to this with me", as the system carries it to the people invited. The song is named only
/// for the invitation; the queue itself travels inside the session.
public struct DulcetListenActivity: GroupActivity, Transferable {
    public static let activityIdentifier = (Bundle.main.bundleIdentifier ?? "com.legitimateapps.dulcet") + ".listen"

    let title: String
    let artist: String
    /// The app that asked, and whose queue everyone hears.
    let host: UUID

    public var metadata: GroupActivityMetadata {
        var metadata = GroupActivityMetadata()
        metadata.type = .listenTogether
        metadata.title = title
        metadata.subtitle = artist
        return metadata
    }

    public static var transferRepresentation: some TransferRepresentation {
        GroupActivityTransferRepresentation { $0 }
    }
}

/// Listening to the same queue at the same moment with people in a Messages conversation or a call.
@MainActor @Observable public final class DulcetListening {
    /// A session is on. Alone in it until someone accepts.
    public private(set) var isOn = false
    public private(set) var listeners = 0
    /// The song everyone else hears now and this library doesn't have.
    public private(set) var missingTitle: String?

    @ObservationIgnored private let player: any DulcetListenPlaying
    @ObservationIgnored private let account: () -> (providerInstanceID: String, serverIdentity: String)?
    @ObservationIgnored private var session: GroupSession<DulcetListenActivity>?
    @ObservationIgnored private var messenger: GroupSessionMessenger?
    @ObservationIgnored private var link: DulcetListenLink?
    @ObservationIgnored private var watches: Set<AnyCancellable> = []
    @ObservationIgnored private var tasks: [Task<Void, Never>] = []
    @ObservationIgnored private var arrivals: Task<Void, Never>?

#if os(macOS)
    /// Knows whether a call or a shared conversation is already on.
    @ObservationIgnored private let conversation = GroupStateObserver()
#endif

    private static let host = UUID()
    /// How long someone who joins waits for the others' queue before offering their own.
    private static let patience: Duration = .seconds(4)
    private nonisolated static let log = Logger(subsystem: "com.legitimateapps.dulcet", category: "Listening")

    public init(player: any DulcetListenPlaying,
                account: @escaping () -> (providerInstanceID: String, serverIdentity: String)?) {
        self.player = player
        self.account = account
        arrivals = Task { [weak self] in
            for await session in DulcetListenActivity.sessions() { self?.begin(session) }
        }
        #if DEBUG
        // Shows the player's line without a session: `-dulcet-debug-listening 3` people, or a missing song's title.
        if let shown = UserDefaults.standard.string(forKey: "dulcet-debug-listening") {
            isOn = true
            listeners = Int(shown) ?? 2
            missingTitle = Int(shown) == nil ? shown : nil
        }
        #endif
    }

    /// What Share offers for the song that is playing; nil while nothing is.
    public func activity(for track: DulcetTrack?) -> DulcetListenActivity? {
        track.map { DulcetListenActivity(title: $0.title, artist: $0.artistNames.joined(separator: ", "), host: Self.host) }
    }

#if os(macOS)
    /// Opens the system's sheet for choosing people. A ShareLink inside a menu opens nothing on the Mac.
    public func invite(for track: DulcetTrack) {
        guard let activity = activity(for: track) else { return }
        guard !conversation.isEligibleForGroupSession else {
            Task { _ = try? await activity.activate() }
            return
        }
        guard let page = (NSApp.keyWindow ?? NSApp.mainWindow)?.contentViewController,
              let people = try? GroupActivitySharingController(activity) else {
            Self.log.notice("no sheet to invite with")
            return
        }
        page.presentAsSheet(people)
        Task {
            _ = await people.result
            if people.presentingViewController != nil { page.dismiss(people) }
        }
    }
#endif

    /// Leaves; the others go on.
    public func leave() { session?.leave() }

    private func begin(_ session: GroupSession<DulcetListenActivity>) {
        self.session?.leave()
        end()
        guard let account = account() else {
            Self.log.notice("session refused, no account")
            session.leave()
            return
        }
        let me = session.localParticipant.id
        let messenger = GroupSessionMessenger(session: session)
        let link = DulcetListenLink(
            me: me, player: player,
            token: DulcetListenEntry.serverToken(serverIdentity: account.serverIdentity, session: session.id),
            providerInstanceID: account.providerInstanceID
        ) { [weak player] entry in
            await player?.listenCandidates(for: DulcetListenMatch.searchText(entry))
        }
        self.session = session
        self.messenger = messenger
        self.link = link
        isOn = true
        link.onSend = { [weak self] in self?.send($0, to: .all) }
        link.onMissing = { [weak self] in self?.missingTitle = $0?.title }
        link.onOwnChange = { [weak session] in
            guard let session else { return }
            session.showNotice(GroupSessionEvent(originator: session.localParticipant, action: $0.action, url: nil))
        }
        let hosts = session.activity.host == Self.host
        Self.log.notice("session began hosts=\(hosts, privacy: .public)")

        // The session reports on queues of its own; everything here belongs to the main one.
        session.$state.receive(on: DispatchQueue.main).sink { [weak self, weak session] state in
            guard case .invalidated = state else { return }
            MainActor.assumeIsolated {
                if let self, let session, self.session === session { self.end() }
            }
        }.store(in: &watches)
        session.$activeParticipants.receive(on: DispatchQueue.main)
            .scan((Set<Participant>(), Set<Participant>())) { ($0.1, $1) }
            .sink { [weak self] before, now in
                MainActor.assumeIsolated { self?.peopleChanged(from: before, to: now, me: me) }
            }.store(in: &watches)
        tasks = [
            Task { [weak link] in
                for await (state, _) in messenger.messages(of: DulcetListenState.self) { link?.receive(state) }
            },
            Task { [weak self, weak link] in
                // The one who invited brings the queue, however long joining takes them. Only people left
                // without them, and not somebody alone, start with one of their own.
                while !Task.isCancelled {
                    try? await Task.sleep(for: Self.patience)
                    guard !Task.isCancelled, let self, let link, link.queue.state.turn == 0 else { return }
                    let here = self.session?.activeParticipants.map(\.id) ?? []
                    if here.count > 1, DulcetListenQueue.speaker(among: here) == me { link.startWithOwnQueue(reopens: true) }
                }
            },
        ]
        // First the shared names, which the coordinator asks for as soon as it is connected.
        if hosts { link.startWithOwnQueue() }
        // Used once per player, on the engine's queue.
        nonisolated(unsafe) let joined = session
        player.listenBegin(link) { $0.coordinateWithSession(joined) }
        session.join()
    }

    private func peopleChanged(from before: Set<Participant>, to now: Set<Participant>, me: UUID) {
        listeners = now.count
        Self.log.notice("listeners \(now.count, privacy: .public)")
        // Whoever was here longest by the one order all agree on tells those who just came.
        let new = now.subtracting(before), known = before.intersection(now)
        guard let link, link.queue.state.turn > 0, !new.isEmpty else { return }
        let mayTell = known.isEmpty ? true : DulcetListenQueue.speaker(among: known.map(\.id)) == me
        let others = new.filter { $0.id != me }
        if mayTell, !others.isEmpty { send(link.stateForNewcomers, to: .only(others)) }
    }

    private func send(_ state: DulcetListenState, to people: Participants, again: Bool = true) {
        guard let messenger else { return }
        messenger.send(state, to: people) { @Sendable [weak self] error in
            guard let error else { return }
            Self.log.notice("send failed: \(String(describing: type(of: error)), privacy: .public)")
            guard again else { return }
            Task { @MainActor in
                try? await Task.sleep(for: .seconds(1))
                // Always the newest: the one that failed may be out of date by now.
                guard let self, self.messenger === messenger, let state = self.link?.queue.state else { return }
                self.send(state, to: people, again: false)
            }
        }
    }

    private func end() {
        guard session != nil else { return }
        Self.log.notice("session ended")
        watches = []
        tasks.forEach { $0.cancel() }
        tasks = []
        link?.stop()
        player.listenEnd()
        session = nil
        messenger = nil
        link = nil
        isOn = false
        listeners = 0
        missingTitle = nil
    }
}

private extension DulcetListenNotice {
    var action: GroupSessionEvent.Action {
        switch self {
        case let .skipped(title): .skip(item: title)
        case let .playsNext(title): .updatedQueue(.setUpNext(.song(title)))
        case let .added(title): .updatedQueue(.added(.song(title)))
        case .changedQueue: .updatedQueue
        }
    }
}
#endif
