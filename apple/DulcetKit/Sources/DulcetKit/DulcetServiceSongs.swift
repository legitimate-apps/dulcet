import Observation
import SwiftUI

/// A song the library lacks, to be looked for at the person's streaming service.
public struct DulcetServiceWant: Hashable, Sendable {
    public let key: String
    public let artist: String
    public let title: String
    public let isrc: String?
    public let disc: Int?
    public let track: Int?
    public let duration: Int?
}

/// The album such songs are on: the service is asked for it once instead of for each song.
public struct DulcetServiceWantedAlbum: Hashable, Sendable {
    public let title: String
    public let artist: String
    public let tracks: Int?
}

/// What the service has of them, by the keys they were asked with. Those in neither list are still being looked for.
public struct DulcetServiceFinds: Sendable {
    public let songs: [String: DulcetTrack]
    public let missing: [String]
    /// Nil where no album was asked for, or its answer isn't in yet.
    public let albumFound: Bool?

    public init(songs: [String: DulcetTrack], missing: [String], albumFound: Bool?) {
        self.songs = songs; self.missing = missing; self.albumFound = albumFound
    }
}

extension DulcetDiscoverItem {
    var isrc: String? { target.flatMap { $0.kind == "song" && $0.mbid.hasPrefix("isrc:") ? String($0.mbid.dropFirst(5)) : nil } }
}

/// The songs outside the server's library that the person's streaming service plays, as far as they were looked for.
@MainActor @Observable
public final class DulcetServiceSongs {
    @ObservationIgnored private let server: any DulcetStreamingConnecting
    private var found: [String: DulcetTrack] = [:]
    @ObservationIgnored private var missing: Set<String> = []
    /// An album's songs on their way.
    final class AlbumSearch {
        var asked: Set<String> = []
        var isAbsent = false
        var task: Task<Void, Never>?
    }
    @ObservationIgnored private var albums: [String: AlbumSearch] = [:]
    /// Counts the changes of the services: an answer from before one says nothing of the services now.
    private(set) var turn = 0
    /// The song that was tapped and isn't found yet, by its item.
    var looking: String?

    private static let most = 25
    private static let patience = 5
    /// Without the network a list that already plays keeps asking for about ten minutes.
    private static let longPatience = 24

    init(server: any DulcetStreamingConnecting) { self.server = server }

    /// The services changed, and with them what they have.
    func forget() {
        albums.values.forEach { $0.task?.cancel() }
        found = [:]; missing = []; albums = [:]; looking = nil; turn += 1
    }

    func track(_ item: DulcetDiscoverItem) -> DulcetTrack? { found[item.id] }

    /// A service that was out for a moment has none of them, so whoever opens or plays them asks anew.
    func askAgain(_ items: [DulcetDiscoverItem]) { missing.subtract(items.map(\.id)) }

    private func isOpen(_ item: DulcetDiscoverItem) -> Bool {
        item.kind == "song" && item.artist?.isEmpty == false && found[item.id] == nil && !missing.contains(item.id)
    }

    /// Looks for an album's songs; whoever comes meanwhile takes from the same answers. An album the service doesn't
    /// have says nothing of its songs, so each can still be looked for by itself; then this is false.
    @discardableResult
    func find(_ items: [DulcetDiscoverItem], on album: DulcetDiscoverItem, tracks: Int?, goesOn: @escaping @MainActor () -> Bool = { true }) async -> Bool {
        // Another edition has other songs.
        let key = album.id + "#" + (items.map(\.id).min() ?? "")
        var items = items
        while let search = albums[key] {
            while albums[key] === search, goesOn(), !Task.isCancelled { try? await Task.sleep(for: .milliseconds(200)) }
            guard goesOn(), !Task.isCancelled, !search.isAbsent else { return !search.isAbsent }
            items.removeAll { search.asked.contains($0.id) }
        }
        guard items.contains(where: isOpen), let artist = album.artist, !artist.isEmpty else { return true }
        let search = AlbumSearch(), songs = items
        albums[key] = search
        let task = Task {
            await find(songs, album: .init(title: album.title, artist: artist, tracks: tracks), for: search, goesOn: goesOn)
            if albums[key] === search { albums[key] = nil }
        }
        search.task = task
        await task.value
        return !search.isAbsent
    }

    /// An album's answer that can still bring this song.
    func isOnItsWay(_ item: DulcetDiscoverItem) -> Bool { albums.values.contains { !$0.isAbsent && $0.asked.contains(item.id) } }

    /// Looks for those not known yet, in the order they would play. `goesOn` is asked after every answer. False when the
    /// server or the service kept silent.
    @discardableResult
    func find(_ items: [DulcetDiscoverItem], album: DulcetServiceWantedAlbum? = nil, for search: AlbumSearch? = nil, filling: Bool = false,
                      goesOn: @MainActor () -> Bool = { true }) async -> Bool {
        var stalled = 0, silent = 0
        while !Task.isCancelled, stalled < Self.patience, silent < (filling ? Self.longPatience : Self.patience) {
            var asked: Set<String> = []
            let next = items.filter { isOpen($0) && asked.insert($0.id).inserted }.prefix(Self.most)
            guard !next.isEmpty else { return true }
            let wanted = next.map { item in
                DulcetServiceWant(key: item.id, artist: item.artist ?? "", title: item.title,
                                  isrc: item.isrc, disc: item.disc, track: item.position, duration: item.duration)
            }
            search?.asked.formUnion(next.map(\.id))
            let before = turn, began = ContinuousClock.now
            let answer = await server.findServiceSongs(wanted, on: album)
            guard !Task.isCancelled else { return false }
            if turn != before { continue }
            // One that isn't found by itself can still come with its album.
            let lacking = Set(answer?.missing ?? []).subtracting(search == nil ? next.filter(isOnItsWay).map(\.id) : [])
            if let answer, !answer.songs.isEmpty || !lacking.isEmpty {
                stalled = 0; silent = 0
                found.merge(answer.songs) { _, latest in latest }
                missing.formUnion(lacking)
            } else if answer != nil {
                stalled += 1
            } else {
                silent += 1
            }
            if answer?.albumFound == false { search?.isAbsent = true }
            if answer?.albumFound == false || !goesOn() { return answer != nil }
            // One that found nothing yet has mostly waited on the server; no answer at all, or a service that is out, comes
            // back at once.
            if answer == nil { try? await Task.sleep(for: .seconds(silent <= Self.patience ? 1 : 30)) }
            else if stalled > 0, ContinuousClock.now - began < .seconds(1) { try? await Task.sleep(for: .seconds(1)) }
        }
        return false
    }
}

#if os(iOS) || os(macOS)
/// A song of a list from outside: the server's own, as it is there or by where it is there, or one the server lacks.
struct DulcetOutsideSong {
    let item: DulcetDiscoverItem
    var ref: DulcetDiscoverLibraryRef?
    var track: DulcetTrack?
    var isLacking: Bool { ref == nil && track == nil }
}

/// An older server, or two separate answers, can give the same recording to two album slots.
func albumRecordings(_ tracks: [DulcetTrack?], queued: [Int: DulcetTrack] = [:]) -> [DulcetTrack?] {
    var ids = Set(queued.values.map(\.id))
    var codes = Set(queued.values.compactMap { $0.streamed?.isrc?.uppercased() })
    return tracks.enumerated().map { index, track in
        if let playing = queued[index] { return playing }
        guard let track, !ids.contains(track.id) else { return nil }
        if let code = track.streamed?.isrc?.uppercased(), !codes.insert(code).inserted { return nil }
        ids.insert(track.id)
        return track
    }
}

/// Such a list on its way into the queue. What isn't known when the first song starts comes in later, at its place.
@MainActor private final class DulcetOutsideQueue {
    let songs: [DulcetOutsideSong]
    let album: (item: DulcetDiscoverItem, tracks: Int?)?
    let session: DulcetLibrarySession
    let services: DulcetServiceSongs?
    private let generation: Int
    private var looked: [Int: DulcetTrack] = [:]
    /// As they went into the queue. After a change of the services the same song can be found anew under another id.
    private var queued: [Int: DulcetTrack] = [:]
    /// The server or the service gave no answer: what is here plays without waiting for the rest.
    private(set) var isSilent = false
    /// The service has the songs only one by one.
    private var isAlbumAbsent = false
    private var isAskingAlone = false

    init(songs: [DulcetOutsideSong], album: (item: DulcetDiscoverItem, tracks: Int?)?, session: DulcetLibrarySession) {
        self.songs = songs; self.album = album; self.session = session
        generation = session.readerGeneration
        services = session.streamingServices.flatMap { $0.canPlay ? $0.songs : nil }
        services?.askAgain(songs.filter(\.isLacking).map(\.item))
    }

    func isCurrent(in store: DulcetPresentationStore?) -> Bool { store?.librarySession === session && generation == session.readerGeneration }

    private func resolved(_ at: Int) -> DulcetTrack? { queued[at] ?? songs[at].track ?? looked[at] ?? (songs[at].ref == nil ? services?.track(songs[at].item) : nil) }

    var resolvedTracks: [DulcetTrack?] {
        let tracks = songs.indices.map(resolved)
        return album == nil ? tracks : albumRecordings(tracks, queued: queued)
    }

    func track(_ at: Int) -> DulcetTrack? { album == nil ? resolved(at) : resolvedTracks[at] }

    /// Finds the song at `order`'s start, of the server or of the service, and with it whatever else comes in the same answer.
    func find(first order: ArraySlice<Int>) async {
        guard let at = order.first else { return }
        if songs[at].ref != nil { return await look(up: at) }
        guard let services, !isSilent else { return }
        services.looking = songs[at].item.id
        defer { if services.looking == songs[at].item.id { services.looking = nil } }
        let lacking = order.filter { songs[$0].isLacking }.map { songs[$0].item }
        if let album, !isAlbumAbsent {
            let earlier = songs.filter { song in song.isLacking && !lacking.contains { $0.id == song.item.id } }.map(\.item)
            // The page may be looking for the album's other songs first; then this one is asked for by itself.
            let began = ContinuousClock.now
            isAlbumAbsent = await !services.find(lacking + earlier, on: album.item, tracks: album.tracks) {
                self.track(at) == nil && ContinuousClock.now - began < .seconds(5)
            }
        }
        guard track(at) == nil, !Task.isCancelled else { return }
        // Whichever has it first, this or the album's answer.
        let song = songs[at].item
        isAskingAlone = true
        let alone = Task {
            await services.find(lacking) { false }
            while track(at) == nil, services.isOnItsWay(song), !Task.isCancelled { try? await Task.sleep(for: .milliseconds(200)) }
            // The first answer can be about songs behind it.
            if track(at) == nil, !Task.isCancelled {
                let answered = await services.find([song])
                if !Task.isCancelled { isSilent = !answered }
            }
            if !Task.isCancelled { isAskingAlone = false }
        }
        while track(at) == nil, isAskingAlone, !Task.isCancelled { try? await Task.sleep(for: .milliseconds(100)) }
        alone.cancel()
    }

    private func look(up at: Int) async {
        guard let ref = songs[at].ref, ref.providerInstanceId == session.account?.providerInstanceID,
              let reader = session.reader as? any DulcetLibrarySongLookingUp else { return }
        let lookup = DulcetSongLookup()
        guard let item = await lookup.item({ reader.lookupLibrarySong(ref, completion: $0) }), !item.isUnavailableOffline else { return }
        looked[at] = item.playableTrack
    }

    /// Takes the songs known by now and not queued yet, with their places.
    func take() -> [(at: Int, track: DulcetTrack)] {
        let tracks = resolvedTracks
        let new = songs.indices.compactMap { at in queued[at] != nil ? nil : tracks[at].map { (at: at, track: $0) } }
        new.forEach { queued[$0.at] = $0.track }
        return new
    }

    /// The whole list as the queue knows it; empty where a song isn't found.
    var order: [String] { resolvedTracks.map { $0?.id.rawID ?? "" } }

    /// The server's songs and the service's side by side; `found` is called when some are there.
    func fill(from start: Int, _ found: @escaping @MainActor () -> Void) async {
        async let here: Void = lookUpRest(found)
        async let elsewhere: Void = findRest(from: start, found)
        _ = await (here, elsewhere)
        found()
    }

    private func lookUpRest(_ found: @MainActor () -> Void) async {
        for (count, at) in songs.indices.filter({ songs[$0].ref != nil && resolved($0) == nil }).enumerated() {
            await look(up: at)
            guard !Task.isCancelled else { return }
            if count % 20 == 0 { found() }
        }
        found()
    }

    private func findRest(from start: Int, _ found: @escaping @MainActor () -> Void) async {
        guard let services else { return }
        // Those that come next are looked for first.
        let lacking = (Array(songs.indices[start...]) + songs.indices[..<start]).filter { songs[$0].isLacking }.map { songs[$0].item }
        if let album, !isAlbumAbsent { await services.find(lacking, on: album.item, tracks: album.tracks) { found(); return true }; found() }
        await services.find(lacking, filling: true) { found(); return true }
    }
}

extension DulcetPresentationStore {
    /// Whether this is the song that plays, from wherever it was started: a service's song names its recording.
    func isPlayingOutside(_ item: DulcetDiscoverItem) -> Bool {
        guard let song = nowPlayingStreamed, item.kind == "song" else { return false }
        return song.id == serviceSongs?.track(item)?.id || (item.isrc != nil && item.isrc == song.streamed?.isrc)
    }

    /// The songs a connected streaming service plays; nil without one.
    var serviceSongs: DulcetServiceSongs? { librarySession?.streamingServices.flatMap { $0.canPlay ? $0.songs : nil } }

    /// Plays these songs from `start` as soon as that one is there, and lets the others in at their place. `otherwise` is
    /// for a song tapped by itself that isn't found; without it the next one starts.
    func playOutside(_ songs: [DulcetOutsideSong], from start: Int = 0, on album: (item: DulcetDiscoverItem, tracks: Int?)? = nil, shuffle: Bool = false,
                     sourceKind: DulcetPlaybackQueueSourceKind = .library, sourceID: DulcetProviderItemID? = nil, name: String,
                     otherwise: (@MainActor () -> Void)? = nil) {
        guard let session = librarySession, songs.indices.contains(start) else { return }
        let queue = DulcetOutsideQueue(songs: songs, album: album, session: session)
        notePlaybackChoice()
        let choice = playbackChoice, began = ContinuousClock.now
        let page = (selectedDestination, readerPath)
        discoverSongsPlaying = Task { [weak self] in
            // Shuffle names no song, so one that is there opens it.
            let ready = queue.resolvedTracks
            let order = shuffle ? songs.indices.shuffled().sorted { ready[$0] != nil && ready[$1] == nil } : Array(songs.indices[start...])
            // A service that has hardly any of them, or answers slowly, would keep the listener waiting for minutes.
            let limit = Task { [weak self] in
                guard (try? await Task.sleep(for: .seconds(30))) != nil, let self, playbackChoice == choice, queue.isCurrent(in: self) else { return }
                discoverSongsPlaying?.cancel()
                queue.services?.looking = nil
                session.post(DulcetStrings.readerNothingPlayable)
            }
            defer { limit.cancel() }
            for place in order.indices {
                let at = order[place]
                if queue.track(at) == nil { await queue.find(first: order[place...]) }
                guard !Task.isCancelled, let self, playbackChoice == choice, queue.isCurrent(in: self) else { return }
                // The app may have slept in between.
                if ContinuousClock.now - began > .seconds(30) { break }
                if let first = queue.track(at) {
                    let known = queue.take()
                    playReaderTracks(known.map(\.track), startingAt: first, shuffle: shuffle, sourceKind: sourceKind, sourceID: sourceID, sourceName: name)
                    guard known.count < songs.count else { return }
                    let turn = queueFeeder.fillingTurn + 1
                    // Leaving a shared queue brings another one back.
                    let shared = listenTogether?.isOn
                    queueFeeder.filling = Task { [weak self] in
                        await queue.fill(from: at) {
                            guard let self, self.queueFeeder.fillingTurn == turn, self.listenTogether?.isOn == shared, queue.isCurrent(in: self) else { return }
                            let new = queue.take()
                            guard !new.isEmpty else { return }
                            self.editQueue(.place(DulcetQueueAddition(tracks: new.map(\.track), sourceKind: sourceKind, sourceID: sourceID, sourceDisplayName: name),
                                                  at: new.map(\.at), order: queue.order))
                        }
                    }
                    return
                }
                if let otherwise, !queue.isSilent {
                    // A page opens only where the song was tapped.
                    if page == (selectedDestination, readerPath) { otherwise() }
                    return
                }
                if otherwise != nil { break }
            }
            session.post(DulcetStrings.readerNothingPlayable)
        }
    }
}

/// Knows whether a streaming service is connected while this is on screen.
private struct DulcetServiceSongsWatch: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    func body(content: Content) -> some View {
        content
            .task(id: store?.librarySession?.readerGeneration) { await store?.librarySession?.streamingServices?.know() }
            .onChange(of: store?.librarySession?.isOnline) { _, online in
                guard online == true, let services = store?.librarySession?.streamingServices else { return }
                Task { await services.know(); await services.cameBack() }
            }
    }
}

extension View {
    func dulcetServiceSongs() -> some View { modifier(DulcetServiceSongsWatch()) }
}

/// Over a cover: this song is playing, or on its way.
struct DulcetOutsideSongMark: View {
    let isPlaying: Bool
    let isLooking: Bool
    let size: CGFloat

    var body: some View {
        if isPlaying || isLooking {
            RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
                .fill(Color.dulcetWindow.opacity(0.72))
                .overlay {
                    if isLooking { ProgressView().controlSize(.small) } else {
                        Image(systemName: "speaker.wave.2.fill").font(.system(size: size * 0.36)).dulcetForeground(.primaryTextOnWindow)
                    }
                }
                .accessibilityHidden(true)
        }
    }
}
#endif
