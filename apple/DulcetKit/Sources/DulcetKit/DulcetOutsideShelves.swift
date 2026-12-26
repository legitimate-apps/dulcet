#if os(iOS) || os(macOS)
import SwiftUI

/// A shelf of New or Home whose music may not be on the server: a chart, new releases, artists like the listener's own.
struct DulcetOutsideShelf: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let page: DulcetShelfPageModel
    let shelf: DulcetDiscoverShelf
    let width: CGFloat
    private var tileWidth: CGFloat {
        DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: dynamicTypeSize.isAccessibilitySize)
    }

    var body: some View {
        DulcetShelfPagePart(page: page, slot: .outside(shelf), width: width) {
            if let model = page.discover, let answer = page.outside[shelf] {
                VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                    DulcetShelfHeader(title: shelf.title, identifier: "dulcet.outside.\(shelf.rawValue).all") {
                        store.pushReaderPage(.discoverPage(.shelf(shelf.rawValue)))
                    }
                    if shelf == .topSongs {
                        DulcetOutsideSongGrid(songs: answer.items, model: model, source: shelf.source, width: width)
                    } else {
                        tiles(answer, model: model)
                    }
                }
                .padding(.bottom, DulcetSpacing.md)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.outside.\(shelf.rawValue)")
            }
        }
    }

    private func tiles(_ answer: DulcetDiscoverShelfPage, model: DulcetDiscoverModel) -> some View {
        let refreshedAt = answer.age.fromDeviceCache || answer.refreshError != nil ? nil : answer.age.receivedAt
        return ScrollView(.horizontal, showsIndicators: false) {
            LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                ForEach(shelf.shown(answer.items), id: \.id) { item in
                    DulcetDiscoverShelfItem(model: model, item: item, source: shelf.source,
                        identifier: "dulcet.outside.\(shelf.rawValue).item.\(item.id)", side: tileWidth, refreshedAt: refreshedAt,
                        releaseText: shelf == .newReleases ? DulcetReleaseDay.line(item.releaseDate) : nil,
                        navigate: { store.pushReaderPage(.discoverPage(.metadata($0, shelf.source))) },
                        openLibrary: store.openDiscoverLibrary)
                }
                ForEach(answer.playlists, id: \.id) { playlist in
                    DulcetDiscoverPlaylistButton(summary: playlist, reader: model.reader, side: tileWidth)
                        .accessibilityIdentifier("dulcet.outside.\(shelf.rawValue).playlist.\(playlist.id)")
                }
            }
        }
        .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
    }
}

/// A chart's songs in columns of four, like the server's own shelves of songs.
struct DulcetOutsideSongGrid: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let songs: [DulcetDiscoverItem]
    let model: DulcetDiscoverModel
    let source: DulcetWishSource
    let width: CGFloat

    var body: some View {
        let columnWidth = DulcetStorefrontMetrics.cardWidth(pageWidth: width, inset: DulcetLibraryMetrics.horizontalInset(forWidth: width))
        let columns = Array(stride(from: 0, to: songs.count, by: DulcetStorefrontMetrics.songsPerColumn))
        ScrollView(.horizontal, showsIndicators: false) {
            row {
                ForEach(columns, id: \.self) { start in
                    VStack(spacing: 0) {
                        ForEach(start..<min(start + DulcetStorefrontMetrics.songsPerColumn, songs.count), id: \.self) { index in
                            if index > start { Divider() }
                            DulcetOutsideSongRow(songs: songs, index: index, name: DulcetDiscoverShelf.topSongs.title, model: model, source: source)
                        }
                    }
                    .frame(width: columnWidth)
                }
            }
            .scrollTargetLayout()
        }
        .scrollTargetBehavior(.viewAligned)
        .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
    }

    @ViewBuilder private func row<Columns: View>(@ViewBuilder _ columns: () -> Columns) -> some View {
        if dynamicTypeSize.isAccessibilitySize {
            HStack(alignment: .top, spacing: DulcetSpacing.md, content: columns)
        } else {
            LazyHStack(alignment: .top, spacing: DulcetSpacing.md, content: columns)
        }
    }
}

/// A song of a chart or a playlist from outside, by its number there. One the server has plays, and the others that are here
/// follow it; one it doesn't have opens its album, and the arrow asks for it.
struct DulcetOutsideSongRow: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ScaledMetric(relativeTo: .body) private var rankWidth = DulcetStorefrontMetrics.rankColumnWidth
    let songs: [DulcetDiscoverItem]
    let index: Int
    /// What is playing, once a tap plays it.
    let name: String
    let model: DulcetDiscoverModel
    let source: DulcetWishSource

    init(songs: [DulcetDiscoverItem], index: Int, name: String, model: DulcetDiscoverModel, source: DulcetWishSource) {
        self.songs = songs; self.index = index; self.name = name; self.model = model; self.source = source
    }

    private var song: DulcetDiscoverItem { songs[index] }
    private var lines: Int { dynamicTypeSize.isAccessibilitySize ? 3 : 1 }
    private var spoken: String {
        [(index + 1).formatted(), song.title, song.artist ?? String(), model.isHere(song) ? String() : DulcetStrings.discoverNotHeld]
            .filter { !$0.isEmpty }.joined(separator: ", ")
    }

    var body: some View {
        let isHere = model.isHere(song)
        let opens = isHere || pageItem != nil
        HStack(spacing: DulcetSpacing.xs) {
            Button(action: open) {
                HStack(spacing: DulcetSpacing.sm) {
                    rank.frame(minWidth: rankWidth)
                    // At the accessibility sizes the words need the cover's room.
                    if !dynamicTypeSize.isAccessibilitySize {
                        DulcetDiscoverArtworkView(reader: model.reader, artworkId: song.artworkId, size: DulcetMetrics.rowArtworkSize, title: song.title)
                    }
                    VStack(alignment: .leading, spacing: 0) {
                        Text(verbatim: song.title).font(.body).dulcetForeground(opens ? .primaryTextOnWindow : .secondaryTextOnWindow).lineLimit(lines)
                        Text(verbatim: song.artist ?? String()).font(.subheadline).dulcetForeground(.secondaryTextOnWindow).lineLimit(lines)
                    }
                    Spacer(minLength: 0)
                }
                .multilineTextAlignment(.leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .allowsHitTesting(opens)
            .accessibilityElement(children: .ignore)
            .accessibilityAddTraits(opens ? .isButton : [])
            .accessibilityLabel(spoken)
            .accessibilityIdentifier("dulcet.outside.song.\(index)")
            if !isHere { DulcetRequestButton(item: song, model: model, source: source) }
        }
        .padding(.vertical, DulcetSpacing.xxs)
        .frame(minHeight: DulcetMetrics.rowMinHeight(artwork: true))
    }

    /// Its number; the loudspeaker while it plays, as in every list of songs; a wheel while the server is asked for it.
    @ViewBuilder private var rank: some View {
        let copy = model.references(for: song).first
        if let copy, store.nowPlayingTrackID == DulcetProviderItemID(providerInstanceID: copy.providerInstanceId, rawID: copy.id) {
            Image(systemName: "speaker.wave.2.fill").font(.caption).dulcetForeground(.primaryTextOnWindow)
        } else if let copy, let awaited = store.discoverSongAwaited, awaited.song == copy, awaited.choice == store.playbackChoice {
            ProgressView().controlSize(.small)
        } else {
            Text((index + 1).formatted()).font(.body.weight(.semibold).monospacedDigit()).dulcetForeground(.primaryTextOnWindow)
        }
    }

    private func open() {
        if model.isHere(song) {
            // From this song on, whatever of the list is here.
            store.playDiscoverSongs(songs[index...].compactMap { model.references(for: $0).first }, name: name, startsWithFirst: true)
        } else if let item = pageItem {
            store.pushReaderPage(.discoverPage(.metadata(.init(item: item), source)))
        }
    }

    /// What a song that isn't here opens. Nil for one the catalogue names without saying which recording it is.
    private var pageItem: DulcetDiscoverItem? { song.target == nil ? nil : song }
}

/// What this person asked for and how it stands.
struct DulcetRequestsShelf: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let page: DulcetShelfPageModel
    let width: CGFloat

    /// One that came stays for three days.
    private static let arrivedFor: TimeInterval = 3 * 24 * 3600

    static func shown(_ rows: [DulcetWishRow], now: Date = .now) -> [DulcetWishRow] {
        rows.filter { row in
            guard !row.isRefused else { return false }
            guard row.wish?.state == "fulfilled" else { return true }
            return (row.wish?.fulfilledAt ?? .distantPast) > now.addingTimeInterval(-arrivedFor)
        }
    }

    var body: some View {
        DulcetShelfPagePart(page: page, slot: .requests, width: width) {
            if let model = page.discover {
                let side = DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: dynamicTypeSize.isAccessibilitySize)
                VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                    DulcetShelfHeader(title: DulcetStrings.wishlist, identifier: "dulcet.new.requests.all") { store.openWishlist() }
                    ScrollView(.horizontal, showsIndicators: false) {
                        LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                            ForEach(page.requests, id: \.key) { DulcetRequestTile(row: $0, model: model, side: side) }
                        }
                    }
                    .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
                }
                .padding(.bottom, DulcetSpacing.md)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.new.requests")
            }
        }
    }
}

private struct DulcetRequestTile: View {
    @Environment(DulcetPresentationStore.self) private var store
    let row: DulcetWishRow
    let model: DulcetDiscoverModel
    let side: CGFloat

    var body: some View {
        let presentation = DulcetWishlistRowPresentation(row: row)
        let title = presentation.snapshot?.title ?? String()
        let isArtist = (row.wish?.kind ?? row.pendingAdd?.target.kind) == "artist"
        let spoken = [title, presentation.snapshot?.artist, presentation.stateTitle].compactMap { $0 }.joined(separator: ", ")
        Button { open(presentation) } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                DulcetDiscoverArtworkView(reader: model.reader, artworkId: presentation.snapshot?.artworkId, size: side,
                                          shape: isArtist ? .circle : .rounded, title: title)
                    .overlay(alignment: .bottomTrailing) { mark.padding(DulcetSpacing.xs) }
                VStack(alignment: .leading, spacing: DulcetDiscoverMetrics.captionLineSpacing) {
                    Text(verbatim: title).font(.subheadline.weight(.semibold)).dulcetForeground(.primaryTextOnWindow)
                    Text(verbatim: presentation.snapshot?.artist ?? String()).font(.caption).dulcetForeground(.secondaryTextOnWindow)
                    if row.wish?.state == "unavailable" {
                        Text(presentation.stateTitle).font(.caption).dulcetForeground(.secondaryTextOnWindow)
                    }
                }
                .lineLimit(1)
                .frame(width: side, alignment: .leading)
            }
            .multilineTextAlignment(.leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(spoken)
        .accessibilityIdentifier("dulcet.new.request.\(row.key)")
        .contextMenu {
            if model.publication?.access.canRemoveWish == true, row.wish?.state != "fulfilled" {
                Button(DulcetStrings.discoverRemoveWish, systemImage: "xmark", role: .destructive) { model.remove(row.key) }
            }
        }
    }

    @ViewBuilder private var mark: some View {
        switch row.wish?.state {
        case "unavailable": EmptyView()
        case "fulfilled":
            Image(systemName: "checkmark").font(.footnote.weight(.semibold)).dulcetForeground(.primaryTextOnRegularMaterial)
                .frame(width: DulcetDiscoverMetrics.markSide, height: DulcetDiscoverMetrics.markSide).background(.regularMaterial, in: Circle())
        default: DulcetRequestCapsule(isAsked: true, drops: false, size: .row)
        }
    }

    private func open(_ presentation: DulcetWishlistRowPresentation) {
        if let arrival = presentation.arrival { store.openDiscoverLibrary(arrival) }
        else if let destination = presentation.destination { store.pushReaderPage(.discover(destination)) }
        else { store.openWishlist(rowKey: row.key) }
    }
}

extension DulcetPresentationStore {
    /// Plays the first of these songs as soon as it is found on the server, and lets the others follow.
    /// `startsWithFirst` when the person picked that very song: no other plays in its place.
    func playDiscoverSongs(_ songs: [DulcetDiscoverLibraryRef], name: String, startsWithFirst: Bool = false) {
        guard let session = librarySession, let lookup = session.reader as? any DulcetLibrarySongLookingUp, !songs.isEmpty else { return }
        let generation = session.readerGeneration
        let stillWanted = beginReaderPlay()
        discoverSongsPlaying?.cancel()
        discoverSongAwaited = nil
        let choice = playbackChoice
        // A server that answers at once shows no wheel first.
        let waiting = startsWithFirst ? Task { [weak self] in
            guard (try? await Task.sleep(for: .milliseconds(400))) != nil else { return }
            self?.discoverSongAwaited = (songs[0], choice)
        } : nil
        discoverSongsPlaying = Task { [weak self, weak session] in
            var following: [DulcetTrack] = []
            var first: DulcetTrack?
            func settle() {
                waiting?.cancel()
                if self?.discoverSongAwaited?.choice == choice { self?.discoverSongAwaited = nil }
            }
            defer { settle() }
            for song in songs {
                guard song.providerInstanceId == session?.account?.providerInstanceID else {
                    if first == nil, startsWithFirst { break }
                    continue
                }
                let found = DulcetSongLookup()
                let item = await found.item { lookup.lookupLibrarySong(song, completion: $0) }
                guard !Task.isCancelled, let self, let session, session === librarySession, generation == session.readerGeneration,
                      first != nil || stillWanted() else { return }
                guard let item, !item.isUnavailableOffline, let track = item.playableTrack else {
                    if first == nil, startsWithFirst { break }
                    continue
                }
                if first == nil {
                    first = track
                    settle()
                    playReaderTracks([track], sourceKind: .library, sourceID: nil, sourceName: name)
                } else {
                    following.append(track)
                }
            }
            guard let self, let first else {
                session?.post(self?.connectionTrouble ?? DulcetStrings.discoverLookupUnavailable)
                return
            }
            // Something else was put on meanwhile.
            guard isNowPlaying(first), !following.isEmpty else { return }
            editQueue(.playLater(.init(tracks: following, sourceKind: .library, sourceID: nil, sourceDisplayName: name)))
        }
    }
}

/// One question to the library that ends when its asker is cancelled.
@MainActor private final class DulcetSongLookup {
    private var operation: (any DulcetLibraryReaderCancellable)?
    private var waiting: CheckedContinuation<DulcetReaderItem?, Never>?

    func item(_ ask: @escaping (@escaping @MainActor (DulcetReaderItem?) -> Void) -> any DulcetLibraryReaderCancellable) async -> DulcetReaderItem? {
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                waiting = continuation
                operation = ask { [weak self] in self?.finish($0) }
                if Task.isCancelled { cancel() }
            }
        } onCancel: {
            Task { @MainActor in self.cancel() }
        }
    }
    private func finish(_ item: DulcetReaderItem?) { waiting?.resume(returning: item); waiting = nil; operation = nil }
    private func cancel() { operation?.cancel(); finish(nil) }
}
#endif
