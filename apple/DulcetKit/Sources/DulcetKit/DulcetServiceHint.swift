import Observation
import SwiftUI

/// Tells somebody who listens to a station and has no streaming service what it would play with one, at a moment
/// when they can hear what is missing, and brings the first new song in once they have connected one.
@MainActor @Observable final class DulcetServiceHint {
    /// What a station would play beside the library's songs. Empty until the server has found some, and shown then too.
    private(set) var songs: [DulcetStationFinds.Song] = []
    private(set) var isShown = false
    /// Streaming Services over the player, with its own way back to it.
    var isConnecting = false
    var otherPerson: String?
    var confirmAccount: DulcetStreamingServices?

    @ObservationIgnored private weak var store: DulcetPresentationStore?
    @ObservationIgnored var notes: UserDefaults = .standard
    @ObservationIgnored private var station: DulcetStationKey?
    @ObservationIgnored private var entry: DulcetQueueEntryID?
    /// How many of its songs were on since the station began.
    @ObservationIgnored private var heard = 0
    @ObservationIgnored private var brings = false
    /// The second song has been on for its moment, or a third came: what is found now can be shown at once.
    @ObservationIgnored private var isTime = false
    @ObservationIgnored private var hasAnswer = false
    /// How long it has been on the screen, and since when it is there now.
    @ObservationIgnored private var seen: TimeInterval = 0
    @ObservationIgnored private var seenSince: Date?
    @ObservationIgnored private var looking: Task<Void, Never>?
    @ObservationIgnored private var waiting: Task<Void, Never>?
    @ObservationIgnored private var renewing: Task<Void, Never>?

    private var services: DulcetStreamingServices? { store?.librarySession?.streamingServices }

    /// The services the server offers, for the words under the songs.
    var offered: [String] { services?.available ?? [] }

    /// To be called with every song that comes on, and when the player empties.
    func follow(_ playing: DulcetNowPlaying?, in store: DulcetPresentationStore) {
        self.store = store
        let key = playing?.stationID, now = playing.flatMap { playing in playing.currentEntryIndex.map { playing.queueEntries[$0].id } }
        if key != station { begin(key) }
        guard key != nil, let now, now != entry else { return }
        entry = now
        heard += 1
        // Whoever leaves it alone has their cover back with the next song.
        if isShown, seen + (seenSince.map { Date.now.timeIntervalSince($0) } ?? 0) >= 10 { isShown = false }
        look()
        waiting?.cancel()
        guard !isShown, heard > 1 else { return }
        // With the second song, once it has been on for a moment; whoever has already gone past two looks for something else.
        waiting = Task { [weak self, heard] in
            if heard == 2 { guard (try? await Task.sleep(for: .seconds(5))) != nil else { return } }
            self?.isTime = true
            self?.show()
        }
    }

    private func begin(_ key: DulcetStationKey?) {
        looking?.cancel(); waiting?.cancel(); renewing?.cancel()
        station = key; entry = nil; heard = 0; songs = []; brings = false; isShown = false; isTime = false
        looking = nil; hasAnswer = false
    }

    /// With every song until there is an answer: after a start of the app the station is there before its account, and a
    /// weak line may leave the first one out.
    private func look() {
        guard looking == nil, !hasAnswer, let station, let services, isDue() else { return }
        looking = Task { [weak self] in
            await services.refresh()
            let finds = !Task.isCancelled && services.isOffered && !services.canPlay ? await services.finds(station.id) : nil
            guard !Task.isCancelled, let self else { return }
            self.looking = nil
            guard let finds else { return }
            self.hasAnswer = true; self.brings = finds.brings; self.songs = finds.songs
            if self.isTime { self.show() }
        }
    }

    private func show() {
        guard brings, isDue(), services?.isOffered == true, services?.canPlay == false, isInFront() else { return }
        isShown = true; seen = 0; seenSince = .now
        keep { $0.shown = .now }
    }

    /// Set by the view: on the lock screen and in the car there is nobody to look at it.
    @ObservationIgnored var isInFront: @MainActor () -> Bool = { true }

    func wentAway() {
        if let seenSince { seen += Date.now.timeIntervalSince(seenSince) }
        seenSince = nil
    }

    /// Songs passed while the app was away: whoever comes back to the station sees it then.
    func cameToFront() {
        if isShown, seenSince == nil { seenSince = .now }
        guard station != nil, !isShown, heard > 1 else { return }
        look()
        waiting?.cancel()
        waiting = Task { [weak self] in
            guard (try? await Task.sleep(for: .seconds(2))) != nil else { return }
            self?.isTime = true
            self?.show()
        }
    }

    /// Closed by hand: it rests for two weeks, and after the second time for good.
    func close() {
        isShown = false
        keep { $0.closed += 1; $0.closedAt = .now }
    }

    func connect() { isConnecting = true }

    // MARK: Afterwards

    /// A service was connected, here or elsewhere: the station that plays goes on with a new song after this one.
    func connected() {
        isShown = false; isConnecting = false
        guard let station, let services else { return }
        renewing?.cancel()
        renewing = Task { [weak self] in
            // The server answers as soon as one of them can be played, or after some seconds without. Some services take minutes.
            for turn in 0..<24 {
                let finds = await services.finds(station.id)
                guard !Task.isCancelled, let self, self.station == station else { return }
                if finds?.brings == false { return }
                if finds?.songs.contains(where: \.isPlayable) == true { self.store?.editQueue(.renewStation); return }
                guard (try? await Task.sleep(for: .seconds(turn < 8 ? 2 : 10))) != nil else { return }
            }
        }
    }

    // MARK: When it may come again

    struct Notes: Codable, Equatable {
        var closed = 0
        var closedAt: Date?
        var shown: Date?

        func isDue(_ now: Date) -> Bool {
            if closed > 1 { return false }
            if let closedAt, now.timeIntervalSince(closedAt) < 14 * 86_400 { return false }
            // Seen and neither closed nor taken up: not with every station of the same day.
            if let shown, now.timeIntervalSince(shown) < 86_400 { return false }
            return true
        }
    }

    private var key: String? { services.map { "dulcet.serviceHint." + $0.notesKey } }
    private func noted() -> Notes { key.flatMap(notes.data(forKey:)).flatMap { try? JSONDecoder().decode(Notes.self, from: $0) } ?? Notes() }
    private func isDue(now: Date = .now) -> Bool { noted().isDue(now) }
    private func keep(_ change: (inout Notes) -> Void) {
        guard let key else { return }
        var held = noted(); change(&held)
        notes.set(try? JSONEncoder().encode(held), forKey: key)
    }
}

/// `dulcet://services/#s=…`, the square on a television: it opens Streaming Services on a phone that is signed in to the same server.
/// Newer servers also identify the person. Only the id decides, since two people can have the same name.
public enum DulcetServicesLink {
    /// The development app on the phone has a scheme of its own, and a television has none to go by.
    public static let scheme = Bundle.main.bundleIdentifier?.contains(".dev") == true ? "dulcet-dev" : "dulcet"

    @MainActor static func text(for store: DulcetPresentationStore) -> String {
        let page = scheme + "://services/"
        guard let server = server(of: store) else { return page }
        let base = page + "#s=" + server
        guard let services = store.librarySession?.streamingServices,
              let person = services.person, !person.isEmpty else { return base }
        let bound = base + "&person=" + encode(person)
        guard let name = services.personName, !name.isEmpty else { return bound }
        let named = bound + "&personName=" + encode(name)
        return named.utf8.count <= 600 ? named : bound
    }

    private static func encode(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(.init(charactersIn: "-_."))) ?? ""
    }

    /// The instance the server says it is, out of its identity, `["dulcet","…"]`.
    @MainActor static func server(of store: DulcetPresentationStore) -> String? {
        guard case let .connected(account) = store.snapshot.accountConnection,
              let parts = try? JSONDecoder().decode([String].self, from: Data(account.serverIdentity.utf8)), parts.count == 2,
              !parts[1].isEmpty else { return nil }
        return encode(parts[1])
    }
}

#if !os(tvOS)
/// Follows the square of a television once the account is there: right after a start it takes a moment.
struct DulcetServicesLinkOpener: ViewModifier {
    @Binding var link: DulcetJoinLink?
    let store: DulcetPresentationStore
    let closeAccount: @MainActor () -> Void
    let openAccount: @MainActor () -> Void

    private struct Turn: Equatable { let link: DulcetJoinLink?; let connection: DulcetAccountConnectionStatus? }

    func body(content: Content) -> some View {
        content.task(id: Turn(link: link, connection: link == nil ? nil : store.snapshot.accountConnection)) {
            guard case let .services(server, person, name) = link else { return }
            switch store.snapshot.accountConnection {
            case .saved, .connecting:
                guard (try? await Task.sleep(for: .seconds(10))) != nil else { return }
            case .connected:
                guard let server, server == DulcetServicesLink.server(of: store), let services = store.librarySession?.streamingServices else { break }
                await services.refresh()
                guard !Task.isCancelled else { return }
                guard store.librarySession?.streamingServices === services else { return }
                if person != nil, services.person == nil { break }
                if let person, person != services.person {
                    link = nil
                    closeAccount()
                    store.serviceHint.otherPerson = name ?? person
                    return
                }
                guard services.isOffered else { break }
                link = nil
                closeAccount()
                if person == nil {
                    store.serviceHint.confirmAccount = services
                } else {
                    store.serviceHint.connect()
                }
                return
            case .idle, .failed: break
            }
            // Signed in somewhere else, or not at all: the account's page says where.
            link = nil
            openAccount()
        }
    }
}
#endif

/// The covers of the songs the hint means, one half over the next.
struct DulcetServiceHintCovers: View {
    let songs: [DulcetStationFinds.Song]
    let size: CGFloat
    let overlap: CGFloat
    @Environment(DulcetPresentationStore.self) private var store

    var body: some View {
        if !songs.isEmpty {
            let server = store.librarySession?.account?.providerInstanceID
            HStack(spacing: -overlap) {
                ForEach(songs) { song in
                    DulcetArtworkView(artwork: DulcetArtwork(
                        seed: song.id, palette: .indigoCoral,
                        remoteReference: server.flatMap { server in song.artworkID.map { DulcetArtworkReference(serverID: server, artworkKey: $0) } }), size: size)
                        .padding(DulcetMetrics.serviceHintCoverRing)
                        .background(Color.dulcetWindow, in: RoundedRectangle(
                            cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size) + DulcetMetrics.serviceHintCoverRing, style: .continuous))
                        .padding(-DulcetMetrics.serviceHintCoverRing)
                }
            }
            .accessibilityHidden(true)
        }
    }
}

/// Watches what plays, for the hint.
struct DulcetServiceHintWatch: ViewModifier {
    let store: DulcetPresentationStore
    let scenePhase: ScenePhase
    private var hint: DulcetServiceHint { store.serviceHint }

    private struct Playing: Equatable { let station: DulcetStationKey?; let entry: DulcetQueueEntryID? }

    func body(content: Content) -> some View {
        let playing = store.snapshot.nowPlaying
        let isActive = scenePhase == .active
        content
            .onChange(of: Playing(station: playing?.stationID, entry: playing.flatMap { now in now.currentEntryIndex.map { now.queueEntries[$0].id } }), initial: true) {
                hint.follow(store.snapshot.nowPlaying, in: store)
            }
            .onChange(of: isActive, initial: true) { _, active in
                hint.isInFront = { active }
                if active { hint.cameToFront() } else { hint.wentAway() }
            }
            .onChange(of: store.librarySession?.streamingServices?.arrivals ?? 0) { old, new in
                if new > old { hint.connected() }
            }
            // Only while a station plays: whoever comes back to anything else reads what they see and no more.
            .onChange(of: isActive && playing?.stationID != nil && store.librarySession?.isOnline == true) { _, isBack in
                if isBack { Task { await store.librarySession?.streamingServices?.cameBack() } }
            }
    }
}

extension View {
    /// Streaming Services over what stands here. The player is presented over the page, so each opens it for itself.
    func dulcetServiceHintSheet(store: DulcetPresentationStore, isActive: Bool = true) -> some View {
        modifier(DulcetServiceHintSheet(store: store, isActive: isActive))
    }
}

private struct DulcetServiceHintSheet: ViewModifier {
    let store: DulcetPresentationStore
    private var hint: DulcetServiceHint { store.serviceHint }
    let isActive: Bool

    private var confirmName: String {
        hint.confirmAccount?.personName ?? store.librarySession?.account?.username ?? ""
    }

    private var isPresented: Binding<Bool> {
        Binding(get: { isActive && hint.isConnecting == true }, set: { if !$0 { hint.isConnecting = false } })
    }

    func body(content: Content) -> some View {
#if os(tvOS)
        content.fullScreenCover(isPresented: isPresented) { DulcetTVConnectService().environment(store) }
#else
        content.sheet(isPresented: isPresented) {
            if let services = store.librarySession?.streamingServices {
#if os(macOS)
                // As tall as the list, so that no row stands cut at the edge, and its title on the list's own edge.
                DulcetSettingsPaneFit(width: 460, least: 240, most: 640) {
                    VStack(alignment: .leading, spacing: 0) {
                        Text(DulcetStrings.streamingServices).font(.headline).accessibilityAddTraits(.isHeader)
                            .padding([.horizontal, .top], 20) // design-token: allow where a Mac's grouped list begins
                        DulcetStreamingServicesPage(services: services, isSheet: true)
                    }
                }
                .toolbar { ToolbarItem(placement: .confirmationAction) { Button(DulcetStrings.playlistDone) { hint.isConnecting = false } } }
#else
                NavigationStack { DulcetStreamingServicesPage(services: services, isSheet: true) }
                    .environment(\.dulcetCloseAccount) { hint.isConnecting = false }
#endif
            }
        }
        .alert(DulcetStrings.streamingConfirmAccount(confirmName),
               isPresented: Binding(get: { isActive && hint.confirmAccount != nil }, set: { if !$0 { hint.confirmAccount = nil } }),
               presenting: hint.confirmAccount) { services in
            Button(DulcetStrings.streamingContinue) {
                if store.librarySession?.streamingServices === services { hint.connect() }
            }
            Button(DulcetStrings.cancel, role: .cancel) {}
        }
        .alert(DulcetStrings.streamingOtherPerson(hint.otherPerson), isPresented: Binding(
            get: { isActive && hint.otherPerson != nil }, set: { if !$0 { hint.otherPerson = nil } }
        )) {
            Button(DulcetStrings.close, role: .cancel) {}
        } message: {
            Text(DulcetStrings.streamingOtherPersonHelp(hint.otherPerson))
        }
#endif
    }
}
