#if os(iOS) || os(macOS)
import SwiftUI

struct DulcetDiscoverStatusView: View {
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    let status: DulcetDiscoverStatus
    var prefix = "discover"
    var retry: () -> Void
    @State private var clock = Date.distantPast

    private var current: DulcetDiscoverStatus {
        .init(age: status.age, error: status.error, connection: status.connection, now: max(clock, status.now))
    }

    var body: some View {
        // The connection has its line at the page's foot (`dulcetDiscoverConnection`).
        if store?.readerConnectionIndicator(serverReadFailed: status.serverReadFailed) != nil {
            EmptyView()
        } else if current.showsRefreshStatus(isSettlingConnection: store?.librarySession?.isSettlingConnection == true) {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                if let notice = current.notice {
                    Text(notice).font(.callout).accessibilityIdentifier(prefix + ".error")
                } else if let age = current.ageText {
                    DulcetConnectionStatus(indicator: nil, identifier: prefix + ".age", retry: retry, freshness: age)
                }
                if status.error?.retryable == true {
                    Button(DulcetStrings.readerTryAgain, action: retry)
                        .disabled(!current.canRetry).accessibilityIdentifier(prefix + ".retry")
                }
            }
            .dulcetForeground(.secondaryTextOnWindow)
            .fixedSize(horizontal: false, vertical: true)
            .task(id: status.error?.retryAt) {
                guard let deadline = status.error?.retryAt else { return }
                // Wake only at the server deadline. No animation/polling keeps native input idle.
                try? await Task.sleep(for: .seconds(max(0, deadline.timeIntervalSinceNow)))
                if !Task.isCancelled { clock = .now }
            }
        }
    }
}

private struct DulcetDiscoverConnectionLine: View {
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    let status: DulcetDiscoverStatus
    let prefix: String
    let retry: () -> Void

    var body: some View {
        if let store {
            DulcetConnectionStatus(indicator: store.readerConnectionIndicator(serverReadFailed: status.serverReadFailed),
                identifier: prefix + ".connection", retryIdentifier: prefix + ".retry", retry: {
                    if store.readerConnectionIndicator() != nil {
                        dulcetReaderRetry(store)
                    } else { retry() }
                }, accountBannerStyle: .page)
        }
    }
}

extension View {
    func dulcetDiscoverConnection(_ status: DulcetDiscoverStatus, prefix: String = "discover",
                                  retry: @escaping () -> Void) -> some View {
        dulcetPageStatus { DulcetDiscoverConnectionLine(status: status, prefix: prefix, retry: retry) }
    }
}

struct DulcetDiscoverDetailView: View {
    @State private var model: DulcetDiscoverModel
    @State private var detail: DulcetDiscoverDetailModel
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.scenePhase) private var scenePhase
    @Environment(DulcetPresentationStore.self) private var presentationStore: DulcetPresentationStore?
    @State private var pageWidth: CGFloat = 0
    @State private var titleAboveViewport = false
    let destination: DulcetDiscoverDestination
    let openLibrary: (DulcetDiscoverLibraryRef) -> Void
    let openMetadata: (DulcetDiscoverDestination) -> Void
    let wishSourceOverride: DulcetWishSource?
    /// The album as the library has it, whose own rows stand for the songs that are here.
    @State private var library: DulcetLibraryWindow?
    init(reader: any DulcetDiscoverReading, destination: DulcetDiscoverDestination, openLibrary: @escaping (DulcetDiscoverLibraryRef) -> Void, openMetadata: @escaping (DulcetDiscoverDestination) -> Void, wishSourceOverride: DulcetWishSource? = nil) {
        _model = State(initialValue: DulcetDiscoverModel(reader: reader))
        _detail = State(initialValue: DulcetDiscoverDetailModel(reader: reader))
        self.destination = destination; self.openLibrary = openLibrary; self.openMetadata = openMetadata; self.wishSourceOverride = wishSourceOverride
    }
    private var known: DulcetDiscoverItem? {
        switch destination { case let .artist(_, known), let .album(_, _, known): known; case .item: nil }
    }
    private var item: DulcetDiscoverItem? {
        switch destination {
        case .artist: detail.artist?.item ?? known
        case .album: detail.album?.item ?? known
        case let .item(item, _): item
        }
    }
    private var notLoaded: String {
        if case .artist = destination { DulcetStrings.discoverAlbumsFailed } else { DulcetStrings.discoverSongsFailed }
    }
    /// Nothing of the page was read: the songs' or albums' own place says so, and the rest stands.
    private var couldNotLoad: Bool {
        detail.artist == nil && detail.album == nil && !detail.loading && detail.error.map { !["offline", "rate-limited", "cancelled"].contains($0.code) } == true
    }
    private var status: DulcetDiscoverStatus {
        .init(age: detail.artist?.albums.age ?? detail.album?.tracks.age, error: detail.error,
              connection: model.publication?.connection ?? "online")
    }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DulcetSpacing.md) {
                if !couldNotLoad { DulcetDiscoverStatusView(status: status) { detail.load(destination) } }
                if let item {
                    header(item)
                        .background {
                            if item.kind == "album", let ref = albumReferences.first {
                                DulcetReaderScreen(query: .album(rawID: ref.id)) { window in
                                    Color.clear.onChange(of: window.window, initial: true) { _, window in library = window }
                                }
                                .id(ref.id)
                            }
                        }
                    if let error = model.mutationError, error.code != "cancelled" { Text(DulcetStrings.discoverNotSaved).accessibilityIdentifier("discover.save-error") }
                }
                if let artist = detail.artist {
                    LazyVStack(spacing: 0) {
                        ForEach(artist.albums.items, id: \.id) { album in
                            DulcetSearchMissingRow(item: album, model: model, artistPage: artist.item.title) { open(album) }
                        }
                        if let cursor = artist.albums.nextCursor, case let .artist(mbid, _) = destination {
                            more(cursor) { detail.loadMoreArtist(mbid) }
                        }
                    }
                }
                if let album = detail.album {
                    if album.editions.count > 1 {
                        editionControl(album)
                            .accessibilityIdentifier("discover.edition")
                            .accessibilityValue(editionTitle(album, releaseId: album.selectedReleaseId))
                    }
                    if detail.requestedReleaseId == nil || album.selectedReleaseId == detail.requestedReleaseId {
                        songs(album)
                    }
                }
                if detail.loading {
                    ProgressView().frame(maxWidth: .infinity, minHeight: DulcetMetrics.minimumTouchTarget)
                } else if couldNotLoad {
                    VStack(spacing: DulcetSpacing.xs) {
                        Text(notLoaded)
                            .font(.callout).dulcetForeground(.secondaryTextOnWindow).accessibilityIdentifier("discover.error")
                        Button(DulcetStrings.tryAgain) { detail.load(destination) }
                            .dulcetForeground(.accentTextOnWindow).accessibilityIdentifier("discover.retry")
                    }
                    .frame(maxWidth: .infinity)
                }
            }
            .padding(.horizontal, horizontalInset).padding(.vertical, DulcetSpacing.md).frame(maxWidth: .infinity, alignment: .leading)
        }
        .dulcetDiscoverConnection(status) { detail.load(destination) }
        .dulcetForeground(.primaryTextOnWindow)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { pageWidth = $0 }
#if os(iOS)
        .coordinateSpace(name: "dulcet.detail.scroll")
        .onPreferenceChange(DulcetDetailTitleBottom.self) { bottom in
            if bottom.isFinite { titleAboveViewport = bottom < 0 }
        }
        .dulcetDetailNavigationTitle(item?.title ?? "", visible: titleAboveViewport)
        .toolbarTitleDisplayMode(.inline)
#else
        // The page shows its name itself; the window's menu entry and VoiceOver need it too.
        .dulcetDetailNavigationTitle(item?.title ?? "", visible: false)
#endif
        .onChange(of: presentationStore?.showsNowPlayingBar, initial: true) { _, required in
            DulcetUIProofMarkers.record("discover-player-bar-required:\(required == true)")
        }
        .dulcetPageBarItem(.more, isShown: item?.kind == "album" && !albumReferences.isEmpty) { albumMore }
        .dulcetServiceSongs()
        .task(id: lacking.isEmpty ? nil : lacking.map(\.id) + ["\(service?.turn ?? 0)"]) {
            // One question for all of them, as the page opens. The songs it finds turn black.
            if let item, let service, !lacking.isEmpty { service.askAgain(lacking); await service.find(lacking, on: item, tracks: songCount) }
        }
        .task(id: isWaiting && scenePhase == .active) {
            guard isWaiting && scenePhase == .active else { return }
            model.reader.openWishlist()
            defer { model.reader.closeWishlist() }
            // What was asked for can arrive while the page is open and the app is in front.
            while isWaiting && scenePhase == .active, (try? await Task.sleep(for: .seconds(30))) != nil {
                model.reader.refreshWishlist(.init())
            }
        }
        .onChange(of: arrivals) { old, new in if !new.subtracting(old).isEmpty { detail.load(destination) } }
        .onAppear {
            model.open()
            // A page keeps what it shows: a later answer, perhaps from another source, could order its songs differently.
            if detail.artist == nil, detail.album == nil { detail.load(destination) }
        }
        .onChange(of: presentationStore?.librarySession?.isOnline) { _, online in
            if online == true, detail.error?.code == "offline" { detail.load(destination) }
        }
        .onDisappear { model.close(); detail.close() }
    }

    private func titleIdentifier(_ item: DulcetDiscoverItem) -> String {
        item.kind == "artist" ? "discover.artist.title" : "discover.album.title"
    }

    private var horizontalInset: CGFloat {
#if os(macOS)
        DulcetMetrics.contentMargin(forWidth: pageWidth)
#else
        DulcetLibraryMetrics.horizontalInset(forWidth: pageWidth)
#endif
    }

    private var songCount: Int? {
        detail.album.flatMap { album in
            album.editions.first { $0.releaseId == album.selectedReleaseId }?.trackCount
                ?? (album.tracks.nextCursor == nil && !album.tracks.items.isEmpty ? album.tracks.items.count : nil)
        }
    }

    private var service: DulcetServiceSongs? { presentationStore?.serviceSongs }

    /// How many of the album's songs play, here or from a streaming service; nil while none comes from a service.
    private var songsPlaying: Int? {
        guard let songs = detail.album?.tracks.items else { return nil }
        let count = streamedTracks(songs).compactMap { $0 }.count
        return count == 0 ? nil : count + songs.count { !model.references(for: $0).isEmpty }
    }

    private func streamedTracks(_ songs: [DulcetDiscoverItem]) -> [DulcetTrack?] {
        albumRecordings(songs.map { model.references(for: $0).isEmpty ? service?.track($0) : nil })
    }

    /// Asked for once, when the page has its songs, some of them aren't here and a service is connected.
    private var lacking: [DulcetDiscoverItem] {
        guard service != nil, item?.kind == "album" else { return [] }
        return (detail.album?.tracks.items ?? []).filter { model.references(for: $0).isEmpty }
    }

    /// Play and Shuffle. Whether songs are missing shows only with the album's list, so a tap before it waits a little.
    private func playAlbum(_ ref: DulcetDiscoverLibraryRef?, title: String, shuffle: Bool = false) {
        guard let presentationStore else { return }
        let play = { @MainActor in
            if lacking.isEmpty, let ref { presentationStore.playDiscoverAlbum(ref, title: title, shuffle: shuffle) } else { playAll(shuffle: shuffle) }
        }
        guard service != nil, detail.album == nil, detail.loading else { return play() }
        let choice = presentationStore.notePlaybackChoice(), began = ContinuousClock.now
        Task {
            while detail.album == nil, detail.loading, ContinuousClock.now - began < .seconds(5) { try? await Task.sleep(for: .milliseconds(100)) }
            if presentationStore.playbackChoice == choice { play() }
        }
    }

    /// The whole album in its order, from `song`: what is here and what a service plays.
    private func playAll(from song: DulcetDiscoverItem? = nil, shuffle: Bool = false) {
        guard let presentationStore, let item, let songs = detail.album?.tracks.items else { return }
        let own = Dictionary((library?.items ?? []).compactMap { row in row.isUnavailableOffline ? nil : row.playableTrack.map { (row.id.rawID, $0) } }) { first, _ in first }
        let ref = albumReferences.first
        var lacks: (@MainActor () -> Void)?
        if let title = song?.title { lacks = { presentationStore.librarySession?.post(DulcetStrings.discoverNotStreamed(title)) } }
        presentationStore.playOutside(
            songs.map { song in
                let ref = model.references(for: song).first
                return DulcetOutsideSong(item: song, ref: ref, track: ref.flatMap { own[$0.id] })
            },
            from: song.flatMap { song in songs.firstIndex(of: song) } ?? 0, on: (item, songCount), shuffle: shuffle,
            sourceKind: ref == nil ? .library : .album, sourceID: ref.map { .init(providerInstanceID: $0.providerInstanceId, rawID: $0.id) },
            name: item.title, otherwise: lacks)
    }

    /// The same header as the library's album and artist pages, the Request button where Play is there.
    private func header(_ item: DulcetDiscoverItem) -> some View {
        let accessibilitySize = dynamicTypeSize.isAccessibilitySize
        let arrangement = DulcetDetailHeaderArrangement.forWidth(pageWidth, accessibilitySize: accessibilitySize)
        // The page's own answer can leave the date out where what led here had it.
        let year = DulcetReleaseDatePresentation.year(item.year, originalReleaseDate: item.releaseDate)
            ?? known.flatMap { DulcetReleaseDatePresentation.year($0.year, originalReleaseDate: $0.releaseDate) }
        let count = songCount
        // Some of its songs are here: "4 of 10 songs".
        let playing = songsPlaying
        let part: String? = if let playing, playing < songCount ?? playing { DulcetStrings.discoverSongsHere(playing, songCount ?? playing) } else if playing != nil { nil } else if item.availability.status == "partlyHeld", !model.isHere(item), let here = item.availability.matchedTrackCount,
                               let total = item.availability.totalTrackCount { DulcetStrings.discoverSongsHere(here, total) } else { nil }
        return DulcetDetailHeader(
            title: item.title,
            titleIdentifier: titleIdentifier(item),
            metadata: item.kind == "artist" ? nil : part.map { [year?.formatted(.number.grouping(.never)), $0].compactMap { $0 }.joined(separator: " · ") }
                ?? DulcetStrings.albumMetadata(year: year, trackCount: count),
            arrangement: arrangement,
            artworkSize: arrangement.artworkSize(width: pageWidth, accessibilitySize: accessibilitySize)
        ) { size in
            if item.kind == "album", let own = library?.header {
                DulcetArtworkView(artwork: own.artwork, size: size)
            } else {
                DulcetDiscoverArtworkView(reader: model.reader, artworkId: item.artworkId, size: size,
                                          shape: item.kind == "artist" ? .circle : .rounded, title: item.title)
            }
        } credit: {
            credit(item)
        } accessory: {
            VStack(spacing: DulcetSpacing.xxs) {
                if item.kind == "artist" ? ["held", "partlyHeld"].contains(item.availability.status) : item.availability.status == "partlyHeld" && part == nil && playing == nil {
                    Text(DulcetDiscoverItemPresentation(item: item).availabilityText)
                }
                if model.row(for: item)?.pending == true { Text(DulcetStrings.discoverWaiting).accessibilityIdentifier("wishlist.pending") }
            }
            .font(.subheadline).dulcetForeground(.secondaryTextOnWindow)
        } actions: {
            if item.kind == "album" {
                albumActions(item)
            } else {
                DulcetDiscoverWishActions(model: model, item: item, source: wishSource(item), openLibrary: openLibrary)
            }
        }
        .padding(.bottom, DulcetSpacing.xs)
    }

    /// The artist's page in the library, or else in the catalogue the album comes from.
    @ViewBuilder
    private func credit(_ item: DulcetDiscoverItem) -> some View {
        if let artist = item.artist {
            let name = Text(verbatim: artist).font(.title3)
            if item.artistItem != nil || item.artistTarget != nil {
                Button {
                    if let ref = item.artistItem { openLibrary(ref) } else if let target = item.artistTarget { openMetadata(.artist(mbid: target.mbid, known: .init(id: target.mbid, kind: "artist", target: target, title: artist, availability: .init(status: "unknown", completeness: "unknown")))) }
                } label: { name }
                    .buttonStyle(.plain)
                    .dulcetHoverEffect()
                    .dulcetForeground(.accentTextOnWindow)
                    .accessibilityAddTraits(.isLink)
                    .accessibilityHint(DulcetStrings.goToArtist)
                    .accessibilityIdentifier("discover.album.artist")
            } else {
                name.dulcetForeground(.secondaryTextOnWindow)
            }
        }
    }

    private var albumReferences: [DulcetDiscoverLibraryRef] { item.map(model.references) ?? [] }

    /// Play and Shuffle for what the server has of the album, the Request button for what is missing. On an iPhone and
    /// an iPad they stand as on the album's page in the library, Request where Download is there.
    @ViewBuilder
    private func albumActions(_ item: DulcetDiscoverItem) -> some View {
        let ref = albumReferences.first
        if ref != nil || !lacking.isEmpty {
#if os(iOS)
            DulcetSongListActions {
                shuffleButton(ref, title: item.title)
            } play: {
                playButton(ref, title: item.title, fillsWidth: true)
            } download: {
                requestButton(item)
            }
#else
            DulcetCollectionActions {
                playButton(ref, title: item.title)
            } secondary: {
                shuffleButton(ref, title: item.title)
                requestButton(item)
            }
#endif
        } else {
            requestButton(item)
        }
    }

    private func playButton(_ ref: DulcetDiscoverLibraryRef?, title: String, fillsWidth: Bool = false) -> some View {
        let target: DulcetPlayTarget? = if let ref {
            .collection(.album, .init(providerInstanceID: ref.providerInstanceId, rawID: ref.id))
        } else {
            lacking.contains { presentationStore?.isPlayingOutside($0) == true } ? presentationStore?.nowPlayingStreamed.map { .song($0.id) } : nil
        }
        return DulcetHeaderPlayAction(fillsWidth: fillsWidth, isCollectionAction: true, isPlaying: presentationStore?.playsTarget(target) == true) {
            presentationStore?.pressPlay(target) { playAlbum(ref, title: title) }
        }
        .accessibilityIdentifier("discover.album.play")
    }

    private func shuffleButton(_ ref: DulcetDiscoverLibraryRef?, title: String) -> some View {
        DulcetHeaderShuffleAction(isEnabled: true) {
            playAlbum(ref, title: title, shuffle: true)
        }
        .accessibilityIdentifier("discover.album.shuffle")
    }

    @ViewBuilder
    private func requestButton(_ item: DulcetDiscoverItem) -> some View {
        if !model.isHere(item) {
            DulcetRequestButton(item: item, model: model, source: wishSource(item), identifiers: ("discover.wish", "discover.wish"), size: .page)
        }
    }

    private var albumMore: some View {
        Menu(DulcetStrings.more, systemImage: "ellipsis") {
            ForEach(Array(albumReferences.enumerated()), id: \.offset) { _, ref in
                Button(DulcetStrings.discoverOpenLibrary, systemImage: "music.note.list") { openLibrary(ref) }
                    .accessibilityIdentifier("discover.openLibrary")
            }
            if let item, model.publication?.access.canRejectMatch == true {
                ForEach(Array(albumReferences.enumerated()), id: \.offset) { _, ref in
                    Button(DulcetStrings.discoverReject, systemImage: "xmark") { model.reject(item, ref: ref, wishId: model.row(for: item)?.wish?.id) }
                        .accessibilityIdentifier("discover.reject")
                }
            }
        }
        .dulcetToolbarMenuTint()
        .accessibilityLabel(DulcetStrings.more)
        .accessibilityIdentifier("discover.album.more")
    }

    private var asked: [DulcetDiscoverItem] { (item.map { [$0] } ?? []) + (detail.album?.tracks.items ?? []) }
    private var isWaiting: Bool { asked.contains(where: model.isWaiting) }
    private var arrivals: Set<String> { Set(asked.filter { model.row(for: $0)?.wish?.state == "fulfilled" }.map(\.id)) }

    /// Numbered like an album in the library. A song the server has plays; the others are grey, as nothing happens on a tap.
    private func songs(_ album: DulcetDiscoverAlbum) -> some View {
        let songs = album.tracks.items
        let recordings = streamedTracks(songs)
        let discs = Set(songs.map { $0.disc ?? 1 }).count > 1
        return LazyVStack(alignment: .leading, spacing: 0) {
            ForEach(Array(songs.enumerated()), id: \.offset) { index, song in
                let startsDisc = index == 0 || songs[index - 1].disc != song.disc
                if discs, startsDisc {
                    Text(DulcetStrings.discTitle(song.disc ?? 1))
                        .font(.headline).dulcetForeground(.secondaryTextOnWindow)
                        .padding(.top, index == 0 ? 0 : DulcetSpacing.lg).padding(.bottom, DulcetSpacing.xs)
                        .accessibilityAddTraits(.isHeader)
                }
                let held = model.references(for: song).first
                let streamed = recordings[index]
                let row = DulcetDiscoverSongRow(number: song.position ?? index + 1, title: song.title,
                    artist: song.artist == album.item.artist ? nil : song.artist, isMissing: held == nil && streamed == nil,
                    isPlaying: streamed != nil && presentationStore?.isPlayingOutside(song) == true, isLooking: service?.looking == song.id)
                    .accessibilityElement(children: .ignore)
                    .accessibilityIdentifier("discover.item.\(song.id)")
                    .accessibilityLabel(DulcetStrings.readerRowAccessibility(song.title, DulcetDiscoverItemPresentation(item: song).availabilityText))
                Group {
                    if let held {
                        DulcetDiscoverHeldSong(ref: held, own: library?.items.first { $0.id.rawID == held.id }, isRead: library != nil,
                                               number: song.position ?? index + 1, albumArtist: album.item.artist, plain: row) { if lacking.isEmpty { play(held) } else { playAll(from: song) } }
                    } else {
                        missing(song, on: album.item, track: streamed, row: row)
                    }
                }
                .dulcetSongRowSeparator(above: !startsDisc, songRowShowingIndex: true, artwork: false)
            }
            if let cursor = album.tracks.nextCursor, case let .album(mbid, _, _) = destination {
                more(cursor) { detail.loadMoreTracks(mbid) }
            }
        }
    }

    /// From this song on, as in the library.
    private func play(_ song: DulcetDiscoverLibraryRef) {
        guard let presentationStore, let item, let ref = albumReferences.first else { return openLibrary(song) }
        presentationStore.playDiscoverAlbum(ref, title: item.title, from: song)
    }

    /// A song the server doesn't have. It can be asked for by itself, unless the whole album already was, and with a
    /// streaming service it plays.
    @ViewBuilder
    private func missing(_ song: DulcetDiscoverItem, on album: DulcetDiscoverItem, track: DulcetTrack?, row: some View) -> some View {
        // Where the text is largest, the buttons of the rows around it stand at the top.
        let edge: VerticalAlignment = dynamicTypeSize.isAccessibilitySize ? .top : .center
        let isAsked = model.isWaiting(for: song) || model.row(for: song)?.wish?.state == "unavailable"
        HStack(alignment: edge, spacing: DulcetSpacing.xs) {
            if service != nil {
                Button { playAll(from: song) } label: { row.contentShape(Rectangle()) }.buttonStyle(.plain)
            } else {
                row
            }
            if isAsked || !model.isWaiting(for: album) {
                DulcetRequestButton(item: song, model: model, source: .init(type: "album", id: album.id))
            }
        }
        .contextMenu {
            if let presentationStore, let track {
                DulcetQueueInsertionMenuItems(addition: .track(track, in: presentationStore), unavailableOffline: false)
            }
        }
    }

    /// The end of a list that goes on: coming into sight, it brings the rest.
    private func more(_ cursor: String, load: @escaping () -> Void) -> some View {
        Group {
            if detail.error != nil {
                Button(DulcetStrings.tryAgain, action: load).dulcetForeground(.accentTextOnWindow)
            } else {
                ProgressView().onAppear(perform: load)
            }
        }
        .frame(maxWidth: .infinity, minHeight: DulcetMetrics.minimumTouchTarget)
        .id(cursor)
    }

    @ViewBuilder
    private func editionControl(_ album: DulcetDiscoverAlbum) -> some View {
#if os(iOS)
        if dynamicTypeSize.isAccessibilitySize {
            // The system menu picker's fixed-height label clips wrapped accessibility text.
            // Keep its selection semantics in the menu and let the visible label grow vertically.
            Menu {
                editionPicker(album).pickerStyle(.inline)
            } label: {
                HStack(alignment: .firstTextBaseline) {
                    Text(editionTitle(album, releaseId: detail.requestedReleaseId ?? album.selectedReleaseId))
                        .fixedSize(horizontal: false, vertical: true)
                    Image(systemName: "chevron.up.chevron.down")
                        .accessibilityHidden(true)
                }
                .frame(minHeight: 44, alignment: .leading)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(DulcetStrings.discoverEdition)
        } else {
            editionPicker(album)
        }
#else
        editionPicker(album)
#endif
    }

    private func editionTitle(_ album: DulcetDiscoverAlbum, releaseId: String?) -> String {
        guard let edition = album.editions.first(where: { $0.releaseId == releaseId }) else {
            return DulcetStrings.discoverUnknownDate
        }
        return DulcetStrings.discoverEditionTitle(DulcetReleaseDatePresentation.text(edition.releaseDate) ?? DulcetStrings.discoverUnknownDate, edition.trackCount)
    }

    private func editionPicker(_ album: DulcetDiscoverAlbum) -> some View {
        Picker(DulcetStrings.discoverEdition, selection: Binding(get: {
            detail.requestedReleaseId ?? album.selectedReleaseId ?? ""
        }, set: { releaseId in
            if case let .album(mbid, _, _) = destination { detail.loadAlbum(mbid, releaseId: releaseId) }
        })) {
            ForEach(album.editions, id: \.releaseId) { edition in
                Text(DulcetStrings.discoverEditionTitle(DulcetReleaseDatePresentation.text(edition.releaseDate) ?? DulcetStrings.discoverUnknownDate, edition.trackCount)).tag(edition.releaseId)
            }
        }
    }

    private var sourceType: String {
        switch destination { case .artist: "artist"; case .album: "album"; case let .item(_, source): source.type }
    }
    private func wishSource(_ item: DulcetDiscoverItem) -> DulcetWishSource {
        if let wishSourceOverride { return wishSourceOverride }
        if case let .item(_, source) = destination { return source }
        return .init(type: sourceType, id: item.id)
    }
    private func open(_ item: DulcetDiscoverItem) {
        openMetadata(DulcetDiscoverDestination(item: item, source: .init(type: sourceType, id: self.item?.id)))
    }
}

/// A song that is here, in the row it has on its album's page in the library. `own` is that album's; a copy from another
/// album is read by its id.
private struct DulcetDiscoverHeldSong<Plain: View>: View {
    @Environment(DulcetPresentationStore.self) private var store
    let ref: DulcetDiscoverLibraryRef
    let own: DulcetReaderItem?
    /// The album has been read, so a song that isn't in it stands on another.
    let isRead: Bool
    let number: Int
    let albumArtist: String?
    let plain: Plain
    let play: () -> Void
    @State private var copy: DulcetReaderItem?
    @State private var lookup: (any DulcetLibraryReaderCancellable)?

    var body: some View {
        Group {
            if let item = own ?? copy {
                DulcetReaderTrackRow(
                    item: item, index: number, showsAlbum: false, showsArtwork: false,
                    showsDuration: DulcetReaderTrackListPage.showsTrackDuration(.album),
                    albumArtists: albumArtist.map { [$0] } ?? [],
                    showsLibraryQuickAction: DulcetReaderTrackListPage.showsLibraryQuickAction(.album),
                    libraryQuickActionOnlyAdds: true
                ) { _ in play() }
                .environment(\.dulcetNumberOnPage, own == nil ? number : nil)
            } else {
                Button(action: play) { plain }.buttonStyle(.plain)
            }
        }
        .onChange(of: isRead && own == nil, initial: true) { _, isElsewhere in
            guard isElsewhere, copy == nil, let reader = store.librarySession?.reader as? any DulcetLibrarySongLookingUp else { return }
            lookup = reader.lookupLibrarySong(ref) { copy = $0 }
        }
        .onDisappear { lookup?.cancel() }
    }
}

private struct DulcetDiscoverSongRow: View {
    let number: Int
    let title: String
    let artist: String?
    let isMissing: Bool
    let isPlaying: Bool
    let isLooking: Bool
    private var metrics = DulcetSongRowMetrics()

    init(number: Int, title: String, artist: String?, isMissing: Bool, isPlaying: Bool = false, isLooking: Bool = false) {
        self.number = number; self.title = title; self.artist = artist; self.isMissing = isMissing; self.isPlaying = isPlaying; self.isLooking = isLooking
    }

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: DulcetSpacing.xs) {
            Text(String(number)).font(.callout.monospacedDigit()).dulcetForeground(.secondaryTextOnWindow)
                .opacity(isPlaying || isLooking ? 0 : 1)
                .frame(width: metrics.indexColumnWidth, alignment: .trailing)
                .overlay(alignment: .trailing) {
                    if isLooking { ProgressView().controlSize(.small) } else if isPlaying {
                        Image(systemName: "speaker.wave.2.fill").font(.caption).dulcetForeground(.primaryTextOnWindow)
                    }
                }
            VStack(alignment: .leading, spacing: 0) {
                Text(verbatim: title).dulcetForeground(isMissing ? .secondaryTextOnWindow : .primaryTextOnWindow)
                if let artist { Text(verbatim: artist).font(.caption).dulcetForeground(.secondaryTextOnWindow) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .modifier(DulcetSongRowHeight(artwork: false))
    }
}

struct DulcetDiscoverWishActions: View {
    let model: DulcetDiscoverModel
    let item: DulcetDiscoverItem
    let source: DulcetWishSource
    let openLibrary: (DulcetDiscoverLibraryRef) -> Void
    var body: some View {
        VStack(spacing: DulcetSpacing.xs) {
            HStack(spacing: DulcetSpacing.sm) {
                DulcetRequestButton(item: item, model: model, source: source, identifiers: ("discover.wish", "discover.wish"), size: .page)
                ForEach(Array(references.enumerated()), id: \.offset) { _, ref in
                    let isSong = ref.type == "song"
                    Button(isSong ? DulcetStrings.play : DulcetStrings.discoverOpenLibrary) { openLibrary(ref) }
                        .buttonStyle(.dulcetProminent)
                        .accessibilityIdentifier("discover.openLibrary")
                }
            }
            if model.publication?.access.canRejectMatch == true {
                ForEach(Array(references.enumerated()), id: \.offset) { _, ref in
                    Button(DulcetStrings.discoverReject) { model.reject(item, ref: ref, wishId: model.row(for: item)?.wish?.id) }
                        .font(.footnote).accessibilityIdentifier("discover.reject")
                }
            }
        }
    }
    private var references: [DulcetDiscoverLibraryRef] { DulcetDiscoverItemPresentation(item: item).libraryReferences }
}

/// Decoded Discover covers for this run of the app, so a tile that scrolls back or a shelf visited a
/// second time paints its first frame with the cover already there. The server's cover ids name
/// immutable images, and the core keeps the bytes on the device across launches.
@MainActor
enum DulcetDiscoverImageMemory {
#if os(iOS)
    typealias Platform = UIImage
#else
    typealias Platform = NSImage
#endif
    private static let cache: NSCache<NSString, Platform> = {
        let cache = NSCache<NSString, Platform>(); cache.countLimit = 200
        cache.totalCostLimit = 48 * 1024 * 1024
        return cache
    }()
    static func image(for artworkId: String) -> Platform? { cache.object(forKey: artworkId as NSString) }
    @discardableResult static func store(_ data: Data, for artworkId: String) -> Platform? {
        guard let image = Platform(data: data) else { return nil }
        let pixels = image.representationPixelCount
        cache.setObject(image, forKey: artworkId as NSString, cost: data.count + pixels * 4)
        return image
    }
}

private extension DulcetDiscoverImageMemory.Platform {
    /// Pixels once decoded, which is what a held picture costs.
    var representationPixelCount: Int {
#if os(iOS)
        Int(size.width * scale) * Int(size.height * scale)
#else
        representations.map { $0.pixelsWide * $0.pixelsHigh }.max() ?? 0
#endif
    }
}

struct DulcetDiscoverArtworkView: View {
    enum Shape { case rounded, circle }
    let reader: any DulcetDiscoverReading
    let artworkId: String?
    var size: CGFloat = DulcetDiscoverMetrics.rowArtworkSide
    var shape: Shape = .rounded
    /// Names the placeholder: an artist without a cover shows their initial.
    var title = ""
    let refreshedAt: Date?
    @State private var image: DulcetDiscoverImageMemory.Platform?
    @State private var operation: (any DulcetLibraryReaderCancellable)?
    @State private var loadGeneration = 0
    @State private var retryAfterLoad = false

    private struct LoadKey: Equatable {
        let artworkId: String?
        let refreshedAt: Date?
    }
    private var loadKey: LoadKey { LoadKey(artworkId: artworkId, refreshedAt: refreshedAt) }

    init(reader: any DulcetDiscoverReading, artworkId: String?, size: CGFloat = DulcetDiscoverMetrics.rowArtworkSide,
         shape: Shape = .rounded, title: String = "", refreshedAt: Date? = nil) {
        self.reader = reader; self.artworkId = artworkId; self.size = size; self.shape = shape
        self.title = title; self.refreshedAt = refreshedAt
        _image = State(initialValue: artworkId.flatMap { DulcetDiscoverImageMemory.image(for: $0) })
    }
    var body: some View {
        DulcetPictureSquare(size: size) {
            if let image {
#if os(iOS)
                Image(uiImage: image).resizable().scaledToFill()
#else
                Image(nsImage: image).resizable().scaledToFill()
#endif
            } else { placeholder }
        }
        .clipped().clipShape(outline).accessibilityHidden(true)
        .onAppear(perform: load)
        .onChange(of: loadKey) { old, new in
            if old.artworkId != new.artworkId {
                cancelLoad()
                image = new.artworkId.flatMap { DulcetDiscoverImageMemory.image(for: $0) }
                load()
            } else if new.refreshedAt != nil, image == nil {
                // The refreshed page may name the same image that failed on the cached page.
                if operation == nil { load() }
                else { retryAfterLoad = true }
            }
        }
        .onDisappear {
            cancelLoad()
            // A lazy list keeps the rows it has drawn, so a row out of sight holds no picture.
            image = nil
        }
    }
    private var outline: AnyShape {
        shape == .circle ? AnyShape(Circle()) : AnyShape(RoundedRectangle(cornerRadius: DulcetDiscoverMetrics.artworkCornerRadius(forSize: size), style: .continuous))
    }
    private func load() {
        guard image == nil, operation == nil, let artworkId else { return }
        if let held = DulcetDiscoverImageMemory.image(for: artworkId) {
            image = held
            return
        }
        loadGeneration += 1
        let generation = loadGeneration
        var finished = false
        let started = reader.artwork(artworkId: artworkId) { result in
            finished = true
            guard generation == loadGeneration else { return }
            operation = nil
            if case let .success(value) = result { image = DulcetDiscoverImageMemory.store(value, for: artworkId) }
            if retryAfterLoad {
                retryAfterLoad = false
                load()
            }
        }
        if !finished { operation = started }
    }
    private func cancelLoad() {
        loadGeneration += 1
        retryAfterLoad = false
        operation?.cancel()
        operation = nil
    }
    /// The Mac's control background is as white as its page, so the circle takes a grey over it.
    private var placeholderFill: some View {
#if os(macOS)
        Color.dulcetControl.overlay(Color.dulcetSeparator)
#else
        Color.dulcetControl
#endif
    }
    @ViewBuilder private var placeholder: some View {
        if shape == .circle, let initial = title.first(where: { $0.isLetter || $0.isNumber }) {
            placeholderFill.overlay {
                Text(String(initial).uppercased()).font(.system(size: size * 0.42, weight: .semibold, design: .rounded))
                    .dulcetForeground(.secondaryTextOnControl)
            }
        } else {
            DulcetArtworkSurface(artwork: .derived(seed: artworkId ?? title, serverID: "", artworkKey: nil),
                                 size: size, image: nil, role: shape == .circle ? .artist : .cover)
        }
    }
}
#endif
