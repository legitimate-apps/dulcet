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
    public static let activityIdentifier = (Bundle.main.bundleIdentifier ?? "com.legitimateapps.dulcet") + ".listen.v2"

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

struct LegacyListenActivity: GroupActivity {
    static let activityIdentifier = (Bundle.main.bundleIdentifier ?? "com.legitimateapps.dulcet") + ".listen"
    var metadata: GroupActivityMetadata { GroupActivityMetadata() }
}

/// "What are you playing?", from someone who has just come and heard nothing yet.
struct DulcetListenQuestion: Codable, Sendable {}

/// A large addition can take several messages. Only a complete revision reaches the player.
private struct ListenPart: Codable, Sendable {
    let batch: UUID
    let index: Int
    let count: Int
    let bytes: Data

    static func split(_ state: DulcetListenState) -> [Self] {
        guard let data = try? JSONEncoder().encode(state) else { return [] }
        let size = 96_000, batch = UUID()
        return stride(from: 0, to: data.count, by: size).map { offset in
            Self(batch: batch, index: offset / size, count: (data.count + size - 1) / size,
                 bytes: data.subdata(in: offset..<min(data.count, offset + size)))
        }
    }
}

/// Listening to the same queue at the same moment with people in a Messages conversation or a call.
@MainActor @Observable public final class DulcetListening {
    @ObservationIgnored weak var feeder: DulcetQueueFeeder?
    @ObservationIgnored var onTakeOver: ((Data, [String]) -> Void)?
    @ObservationIgnored var onParticipation: ((_ together: Bool, _ hosts: Bool) -> Void)?
    /// A session is on. Alone in it until someone accepts.
    public private(set) var isOn = false
    public private(set) var listeners = 0
    public private(set) var waiting: DulcetListenWait?
    /// The song everyone else hears now and this library doesn't have.
    public private(set) var missingTitle: String?

    @ObservationIgnored private let player: any DulcetListenPlaying
    @ObservationIgnored private let account: () -> (providerInstanceID: String, serverIdentity: String)?
    @ObservationIgnored private var session: GroupSession<DulcetListenActivity>?
    @ObservationIgnored private var messenger: GroupSessionMessenger?
    @ObservationIgnored private var link: DulcetListenLink?
    @ObservationIgnored private var watches: Set<AnyCancellable> = []
    @ObservationIgnored private var tasks: [Task<Void, Never>] = []
    @ObservationIgnored private var retry: Task<Void, Never>?
    @ObservationIgnored private var arrivals: Task<Void, Never>?
    @ObservationIgnored private var olderInvitations: Task<Void, Never>?
    @ObservationIgnored var onUpdateNeeded: (() -> Void)?
    /// Sessions this app has started with its queue. Back in one of them, the others' queue counts.
    @ObservationIgnored private var hosted: Set<UUID> = []

#if os(macOS)
    /// Knows whether a call or a shared conversation is already on.
    @ObservationIgnored private let conversation = GroupStateObserver()
#endif

    private nonisolated static let log = Logger(subsystem: "com.legitimateapps.dulcet", category: "Listening")

    public init(player: any DulcetListenPlaying,
                account: @escaping () -> (providerInstanceID: String, serverIdentity: String)?) {
        self.player = player
        self.account = account
        arrivals = Task { [weak self] in
            for await session in DulcetListenActivity.sessions() { self?.begin(session) }
        }
        olderInvitations = Task { [weak self] in
            for await session in LegacyListenActivity.sessions() {
                session.leave()
                self?.onUpdateNeeded?()
            }
        }
        #if DEBUG
        // Shows the group without a session: `-dulcet-debug-listening 3` people, `queue`, `looking:TITLE`, `server:TITLE`, or a
        // missing song's title.
        if let shown = UserDefaults.standard.string(forKey: "dulcet-debug-listening") {
            isOn = true
            listeners = Int(shown) ?? 2
            let title = shown.split(separator: ":", maxSplits: 1).last.map(String.init) ?? shown
            waiting = switch shown {
            case "queue": .queue
            case _ where shown.hasPrefix("looking:"): .lookingForSong(title)
            case _ where shown.hasPrefix("server:"): .server(title)
            case _ where Int(shown) == nil: .missing(title)
            default: nil
            }
            if case .missing = waiting { missingTitle = title }
        }
        #endif
    }

    /// What Share offers for the song that is playing; nil while nothing is.
    public func activity(for track: DulcetTrack?) -> DulcetListenActivity? {
        track.map { DulcetListenActivity(title: $0.title, artist: $0.artistNames.joined(separator: ", "), host: player.listenAccount) }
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
    public func leave() {
        session?.leave()
        end()
    }

    private func begin(_ session: GroupSession<DulcetListenActivity>) {
        self.session?.leave()
        end()
        guard let account = account(), account.providerInstanceID == player.listenProvider else {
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
        let hosts = session.activity.host == player.listenAccount && hosted.insert(session.id).inserted
        isOn = true
        onParticipation?(true, hosts)
        link.feeder = feeder
        link.onTakeOver = onTakeOver
        feeder?.onBegin = { [weak link] in link?.queueChanged(removing: []) }
        link.onAccountEnd = { [weak self, weak link] in
            guard let self, let link, self.link === link else { return }
            self.leave()
        }
        link.onSend = { [weak self] in
            self?.retry?.cancel()
            self?.retry = nil
            self?.send($0, to: .all)
            self?.nameCurrentSong()
        }
        waiting = link.waiting
        link.onWait = { [weak self] in self?.waiting = $0 }
        link.onMissing = { [weak self] in self?.missingTitle = $0?.title }
        link.onOwnChange = { [weak session] in
            guard let session else { return }
            session.showNotice(GroupSessionEvent(originator: session.localParticipant, action: $0.action, url: nil))
        }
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
                var pending: [UUID: [Int: Data]] = [:]
                for await (part, _) in messenger.messages(of: ListenPart.self) {
                    if pending.count >= 16, pending[part.batch] == nil { pending.removeAll() }
                    pending[part.batch, default: [:]][part.index] = part.bytes
                    guard pending[part.batch]?.count == part.count,
                          let pieces = pending.removeValue(forKey: part.batch) else { continue }
                    let data = (0..<part.count).reduce(into: Data()) { $0.append(pieces[$1] ?? Data()) }
                    guard let state = try? JSONDecoder().decode(DulcetListenState.self, from: data) else { continue }
                    if link?.queue.state.turn == 0 { Self.log.notice("the others' queue arrived") }
                    link?.receive(state)
                }
            },
            Task { [weak self, weak link] in
                for await (_, context) in messenger.messages(of: DulcetListenQuestion.self) {
                    guard let self, let link, self.link === link, link.queue.state.turn > 0 else { continue }
                    self.send(link.stateForNewcomers, to: .only(context.source))
                }
            },
            Task { [weak self, weak link] in
                try? await Task.sleep(for: .milliseconds(300))
                for _ in 0..<20 {
                    guard !Task.isCancelled, link?.needsQueue == true else { return }
                    messenger.send(DulcetListenQuestion(), to: .all) { @Sendable _ in }
                    try? await Task.sleep(for: .seconds(1))
                }
                guard !Task.isCancelled, let link, link.needsQueue, self?.link === link else { return }
                self?.leave()
            },
        ]
        // Used once per player, on the engine's queue.
        nonisolated(unsafe) let joined = session
        guard link.begin(hosts: hosts, connect: { $0.coordinateWithSession(joined) }) else { return leave() }
        session.join()
    }

    private func peopleChanged(from before: Set<Participant>, to now: Set<Participant>, me: UUID) {
        link?.participantsLeft(Set(before.subtracting(now).map(\.id)))
        listeners = now.count
        Self.log.notice("listeners \(now.count, privacy: .public)")
        // Whoever was here longest by the one order all agree on tells those who just came.
        let new = now.subtracting(before), known = before.intersection(now)
        guard let link, link.queue.state.turn > 0, !new.isEmpty else { return }
        let mayTell = known.isEmpty ? true : DulcetListenQueue.speaker(among: known.map(\.id)) == me
        let others = new.filter { $0.id != me }
        if mayTell, !others.isEmpty { send(link.stateForNewcomers, to: .only(others)) }
    }

    private func send(_ state: DulcetListenState, to people: Participants, delay: Int = 1) {
        guard let messenger else { return }
        // A value; GroupActivities before Xcode 27 doesn't say that it may be handed on.
        nonisolated(unsafe) let people = people
        Task { [weak self] in
            do {
                for part in ListenPart.split(state) {
                    guard self?.messenger === messenger else { return }
                    try await messenger.send(part, to: people)
                }
            } catch {
                Self.log.notice("send failed: \(String(describing: type(of: error)), privacy: .public)")
                guard let self, self.messenger === messenger, retry == nil else { return }
                retry = Task { [weak self] in
                    do { try await Task.sleep(for: .seconds(delay)) } catch { return }
                    guard let self, self.messenger === messenger, let link = self.link else { return }
                    retry = nil
                    send(link.stateForNewcomers, to: .all, delay: min(delay * 2, 30))
                }
            }
        }
    }

    /// The system's panel and an invitation still open show the song of this moment. Whoever changed it says so.
    private func nameCurrentSong() {
        guard let session, let state = link?.queue.state,
              let song = state.entries.first(where: { $0.id == state.current }) else { return }
        let artist = song.artists.joined(separator: ", "), shown = session.activity
        guard shown.title != song.title || shown.artist != artist else { return }
        session.activity = DulcetListenActivity(title: song.title, artist: artist, host: shown.host)
    }

    private func end() {
        guard session != nil else { return }
        Self.log.notice("session ended")
        watches = []
        tasks.forEach { $0.cancel() }
        tasks = []
        retry?.cancel()
        retry = nil
        link?.stop()
        session = nil
        messenger = nil
        link = nil
        isOn = false
        onParticipation?(false, false)
        waiting = nil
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
