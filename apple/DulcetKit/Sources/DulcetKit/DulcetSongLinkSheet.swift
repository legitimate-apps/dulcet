#if os(iOS) || os(macOS)
import SwiftUI

/// The song of a link somebody sent, looked for in this person's own music. It only looks: playing, adding and
/// asking for the song are the sheet's buttons. It lives as long as the link is shown, not as long as a view says it
/// is on screen: on iPad SwiftUI reports a sheet gone while it opens.
@MainActor
@Observable
final class DulcetSongLinkModel {
    enum Answer: Equatable {
        case looking
        case found(DulcetReaderSearchRow)
        case album(DulcetReaderItem)
        case playlist(DulcetProviderItemID)
        case missing
        /// The server could not be asked. It is asked again when it answers.
        case unreachable
    }

    let link: DulcetSongLink
    private var collection: Answer?
    private var generation: Int?
    private var searching = false
    private let search = DulcetReaderSearchModel()
    /// A song once found stays: a later answer without it, as when the server goes away, takes nothing back.
    private var found: DulcetReaderSearchRow?
    /// Search doesn't say a song's year; its album does.
    private(set) var year: Int?
    /// Where the server gets its requests from, looked in when the song isn't here.
    private(set) var catalogue: DulcetSongLinkCatalogue?

    init(link: DulcetSongLink) { self.link = link }

    var publication: DulcetReaderSearchPublication? { search.current }

    func open(in session: DulcetLibrarySession) {
        guard let id = link.collectionID else {
            search.open(in: session, query: DulcetListenMatch.searchText(link.entry))
            return
        }
        guard generation != session.readerGeneration else { return }
        close()
        generation = session.readerGeneration
        let query: DulcetLibraryQuery = link.kind == .playlist ? .playlist(rawID: id) : .album(rawID: id)
        session.resolveTracks(of: query, waitForFresh: true) { [weak self, weak session] _, window in
            guard let self, let session, self.generation == session.readerGeneration else { return }
            let item = window.header
            if self.link.kind == .playlist {
                // A cached copy can outlive permission to read it.
                if window.freshness == .live, window.itemsState == .present, let item, item.kind == .playlist,
                   !item.local, item.id.rawID == id, item.title == self.link.title {
                    self.collection = .playlist(item.id)
                } else {
                    self.collection = .missing
                }
            } else if window.freshness == .live, let item, item.id.rawID == id, self.matches(item) {
                self.collection = .album(item)
            } else {
                self.search.open(in: session, query: DulcetListenMatch.searchText(self.link.entry))
                self.searching = true
            }
        }
    }

    private func matches(_ item: DulcetReaderItem) -> Bool {
        item.kind == .album && DulcetListenMatch.confirms(title: item.displayTitle, artists: item.credits.map(\.name), link.entry)
    }

    func close() {
        search.close()
        // The next one to open it may be signed in to another account.
        generation = nil
        collection = nil
        searching = false
        found = nil
        year = nil
        catalogue?.close()
        catalogue = nil
    }

    /// Nil when the song is here or the server takes no requests.
    func lookInCatalogue(_ reader: (any DulcetDiscoverReading)?) {
        guard catalogue?.discover.reader !== reader else { return }
        catalogue?.close()
        catalogue = reader.map { DulcetSongLinkCatalogue(link: link, reader: $0) }
    }

    func retry(in session: DulcetLibrarySession) { search.retry { session.reconnect() } }

    func take(_ publication: DulcetReaderSearchPublication?, isConnecting: Bool) {
        guard link.kind == .song, let publication else { return }
        if let found {
            self.found = publication.rows.first { $0.id == found.id } ?? found
        } else {
            found = Self.choose(link, in: publication.rows, isFinal: Self.isFinal(publication.scope, isConnecting: isConnecting))
        }
    }

    func readYear(in session: DulcetLibrarySession) {
        guard let found, let album = found.result.albumID else { return }
        year = found.result.year
        guard year == nil else { return }
        session.resolveTracks(of: .album(rawID: album.rawID)) { [weak self] _, window in
            if let year = window.header?.displayReleaseYear { self?.year = year }
        }
    }

    func answer(isConnecting: Bool) -> Answer {
        if let collection { return collection }
        if link.kind != .song && !searching { return .looking }
        if let found { return .found(found) }
        guard let publication, Self.isFinal(publication.scope, isConnecting: isConnecting) else { return .looking }
        if link.kind == .album {
            let albums = publication.rows.compactMap { DulcetReaderItem(found: $0.result, row: $0) }.filter { matches($0) }
            if let album = albums.first(where: { $0.year == link.year }) ?? albums.first { return .album(album) }
            return .missing
        }
        return publication.scope == .serverAndDevice ? .missing : .unreachable
    }

    private static func isFinal(_ scope: DulcetReaderSearchScope, isConnecting: Bool) -> Bool {
        switch scope {
        case .serverAndDevice: true
        case .deviceWhileServerPending: false
        case .deviceOffline, .deviceServerFailed: !isConnecting
        }
    }

    /// The song with the link's own id counts when title and artist agree: ids of two servers can be equal, and
    /// a link can say anything. Otherwise the best match by name, once every answer is in.
    static func choose(_ link: DulcetSongLink, in rows: [DulcetReaderSearchRow], isFinal: Bool) -> DulcetReaderSearchRow? {
        let songs = rows.compactMap { row in row.result.playableTrack.map { (row: row, track: $0) } }
        if let named = songs.first(where: { $0.track.id.rawID == link.songID && DulcetListenMatch.confirms($0.track, link.entry) }) {
            return named.row
        }
        guard isFinal else { return nil }
        // Offline, a downloaded copy comes before one that can't play.
        let best = DulcetListenMatch.best(link.entry, in: songs.filter { !$0.row.isUnavailableOffline }.map(\.track))
            ?? DulcetListenMatch.best(link.entry, in: songs.map(\.track))
        return best.flatMap { best in songs.first { $0.track.id == best.id }?.row }
    }
}

extension View {
    /// Shows `link` once somebody is signed in, and keeps it until then. A second link takes the first one's place.
    func dulcetSongLinkSheet(_ link: Binding<DulcetSongLink?>, store: DulcetPresentationStore, isActive: Bool = true,
                             onNavigate: @escaping () -> Void = {}) -> some View {
        modifier(DulcetSongLinkPresentation(link: link, store: store, isActive: isActive, onNavigate: onNavigate))
    }
}

private struct DulcetSongLinkPresentation: ViewModifier {
    @Binding var link: DulcetSongLink?
    let store: DulcetPresentationStore
    let isActive: Bool
    let onNavigate: () -> Void
    /// Kept while the sheet goes away, which still draws it.
    @State private var model: DulcetSongLinkModel?

    private var isShown: Bool { isActive && link != nil && store.readerOwnsLibrary }

    func body(content: Content) -> some View {
        content
            .onChange(of: link, initial: true) { _, link in
                guard let link, link != model?.link else { return }
                model?.close()
                model = DulcetSongLinkModel(link: link)
            }
            .sheet(isPresented: Binding(
                get: { isShown },
                set: { if !$0, isActive { link = nil } }
            ), onDismiss: {
                // Another link may have come meanwhile.
                if !isShown { model?.close() }
            }) {
                if let model {
                    DulcetSongLinkSheet(model: model) {
                        link = nil
                        onNavigate()
                    }
                    .id(model.link)
                    .environment(store)
                    .tint(.dulcetAccent)
                }
            }
    }
}

struct DulcetSongLinkSheet: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let model: DulcetSongLinkModel
    @State private var height = DulcetSongLinkMetrics.expectedHeight
    /// Closes the sheet, and the player under it, for a page of the library.
    let onNavigate: () -> Void

    init(model: DulcetSongLinkModel, onNavigate: @escaping () -> Void) {
        self.model = model
        self.onNavigate = onNavigate
    }

    /// Signing in to the saved account, or a short gap in the network: the server is not away yet.
    private var isConnecting: Bool {
        guard let session = store.librarySession else { return true }
        return session.isSettlingConnection || (session.mode == .deviceOnly && !session.isSettledOffline)
    }

    var body: some View {
        ScrollView {
            page
                .padding(.horizontal, DulcetSpacing.md)
                .padding(.top, DulcetSpacing.xl)
                .padding(.bottom, DulcetSpacing.md)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
        }
        .scrollBounceBehavior(.basedOnSize)
        .onAppear(perform: look)
        .onChange(of: store.librarySession?.readerGeneration) { _, _ in look() }
        .onChange(of: model.publication, initial: true) { _, publication in model.take(publication, isConnecting: isConnecting) }
        .onChange(of: model.answer(isConnecting: isConnecting), initial: true) { _, answer in
            lookInCatalogue()
            if case .found = answer, model.year == nil, let session = store.librarySession { model.readYear(in: session) }
        }
        .onChange(of: takesRequests) { _, _ in lookInCatalogue() }
        .onChange(of: destination, initial: true) { _, route in
            guard let route else { return }
            onNavigate()
            store.showReaderPage(route)
        }
        .onChange(of: isConnecting) { _, isConnecting in model.take(model.publication, isConnecting: isConnecting) }
        // The playlists open over this sheet, which stands in front of the one the page has.
        .dulcetPlaylistSheets(store: store)
        .accessibilityIdentifier("dulcet.songLink")
#if os(macOS)
        .frame(width: DulcetSongLinkMetrics.macWidth, height: height)
        .safeAreaInset(edge: .bottom) {
            HStack {
                Spacer()
                Button(DulcetStrings.close, role: .cancel, action: close).keyboardShortcut(.cancelAction)
            }
            .padding(DulcetSpacing.md)
        }
#else
        .presentationDetents([.height(height)])
        .presentationDragIndicator(.visible)
        // Glass would let the page's covers colour the words and the buttons.
        .presentationBackground(Color.dulcetWindow)
        .modifier(DulcetSongLinkFittedSheet(height: height))
#endif
    }

#if os(macOS)
    @Environment(\.dismiss) private var dismiss
    private func close() { dismiss() }
#endif

    /// Starts the search, unless it is running.
    private func look() {
        if let session = store.librarySession { model.open(in: session) }
        lookInCatalogue()
    }

    private var takesRequests: Bool {
        guard let access = store.librarySession?.discoverPublication?.access else { return false }
        switch model.link.kind {
        case .song: return access.requestsAvailable
        case .album: return access.discoverAvailable && access.canSearch
        case .playlist: return false
        }
    }

    private var destination: DulcetReaderRoute? {
        switch model.answer(isConnecting: isConnecting) {
        case let .playlist(id): return .playlist(id)
        case .missing where model.link.kind == .album && takesRequests:
            if let id = model.link.releaseGroupID { return .discover(.album(mbid: id, releaseId: nil)) }
            return model.catalogue?.album.map { .discover(.init(item: $0)) }
        default: return nil
        }
    }

    private func lookInCatalogue() {
        let isMissing = model.answer(isConnecting: isConnecting) == .missing
        model.lookInCatalogue(isMissing && takesRequests && model.link.releaseGroupID == nil ? store.librarySession?.discover : nil)
    }

    private var page: some View {
        let answer = model.answer(isConnecting: isConnecting)
        let row = if case let .found(row) = answer { row } else { DulcetReaderSearchRow?.none }
        let track = row?.result.playableTrack
        let album = if case let .album(item) = answer { item } else { DulcetReaderItem?.none }
        return DulcetDetailHeader(
            title: album?.displayTitle ?? track?.title ?? model.link.title,
            titleIdentifier: "dulcet.songLink.title",
            metadata: albumLine(track, album: album, isLooking: answer == .looking),
            arrangement: .stacked,
            artworkSize: dynamicTypeSize.isAccessibilitySize
                ? DulcetMetrics.detailHeaderAccessibilityArtworkMaxSize : DulcetSongLinkMetrics.coverSize
        ) { size in
            if let album {
                Button {
                    onNavigate()
                    store.showAlbum(album.id)
                } label: {
                    DulcetArtworkView(artwork: album.artwork, size: size)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(DulcetStrings.goToAlbum)
            } else if let track {
                DulcetArtworkView(artwork: track.artwork, size: size)
            } else {
                emptyCover(size: size, isLooking: answer == .looking)
            }
        } credit: {
            DulcetArtistLink(
                credits: album?.credits ?? track?.credits.filter { $0.role == .artist }
                    ?? model.link.artists.map { DulcetCredit(role: .artist, name: $0, id: nil) },
                onNavigate: onNavigate
            )
        } accessory: {
            if row?.isUnavailableOffline == true {
                Text(DulcetStrings.readerNotAvailableOffline)
                    .font(.footnote)
                    .dulcetForeground(.secondaryTextOnWindow)
            }
        } actions: {
            switch answer {
            case .looking, .found: actions(row: row, track: track)
            case let .album(item):
                albumActions(item)
            case .playlist:
                ProgressView()
            case .missing where model.link.kind != .song:
                if destination != nil || model.catalogue?.looking == true {
                    ProgressView()
                } else {
                    message(model.link.kind == .album ? DulcetStrings.albumLinkMissing : DulcetStrings.playlistLinkMissing,
                            detail: nil) { EmptyView() }
                }
            case .missing:
                message(DulcetStrings.songLinkMissing, detail: nil) {
                    if let catalogue = model.catalogue, let item = catalogue.album {
                        request(item, model: catalogue.discover)
                    }
                }
            case .unreachable:
                let connection = store.readerConnectionIndicator(serverReadFailed: true)
                message(connection?.title ?? DulcetStrings.serverUnreachableGenericTitle, detail: DulcetStrings.songLinkLooksAgain) {
                    if connection?.offersRetry != false {
                        Button(DulcetStrings.tryAgain) {
                            if let session = store.librarySession { model.retry(in: session) }
                        }
                        .buttonStyle(.bordered)
                    }
                }
#if os(iOS)
                // It says so itself; the page under it need not.
                .onAppear { store.connectionNotice.emptyPages += 1 }
                .onDisappear { store.connectionNotice.emptyPages -= 1 }
#endif
            }
        }
    }

    /// A line is kept free for it while the song is looked for, so that nothing moves when it is found.
    private func albumLine(_ track: DulcetTrack?, album: DulcetReaderItem?, isLooking: Bool) -> String {
        if model.link.kind != .song {
            let year = album?.displayReleaseYear ?? model.link.year
            let count = album?.songCount ?? model.link.songCount
            return [model.link.owner, year.map { DulcetStrings.identifierNumber($0) }, count.map { DulcetStrings.trackCount($0) }]
                .compactMap { $0 }.joined(separator: " · ")
        }
        let year = model.year
        let parts = [track?.albumTitle ?? model.link.album, year.map { DulcetStrings.identifierNumber($0) }]
            .compactMap { $0 }.filter { !$0.isEmpty }
        return parts.isEmpty ? (isLooking ? " " : "") : parts.joined(separator: " \u{00B7} ")
    }

#if os(macOS)
    /// A Mac sheet has the color of a control, so a tile in that color would be a hole.
    private static let emptyCoverColor = Color.dulcetPlate
#else
    private static let emptyCoverColor = Color.dulcetControl
#endif

    private func emptyCover(size: CGFloat, isLooking: Bool) -> some View {
        RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
            .fill(Self.emptyCoverColor)
            .frame(width: size, height: size)
            .overlay {
                if isLooking {
                    ProgressView().accessibilityLabel(model.link.kind == .song ? DulcetStrings.songLinkLooking : model.link.title)
                } else {
                    Image(systemName: "music.note")
                        .font(.largeTitle)
                        .dulcetForeground(.secondaryTextOnControl)
                        .accessibilityHidden(true)
                }
            }
    }

    private func message(_ title: String, detail: String?, @ViewBuilder action: () -> some View) -> some View {
        VStack(spacing: DulcetSpacing.md) {
            VStack(spacing: DulcetSpacing.xxs) {
                Text(title).font(.headline).dulcetForeground(.primaryTextOnWindow)
                if let detail { Text(detail).font(.subheadline).dulcetForeground(.secondaryTextOnWindow) }
            }
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            action()
        }
        .padding(.bottom, DulcetSpacing.sm)
    }

    /// What is asked for is the album, so its name stands beside the button, as in Search.
    private func request(_ album: DulcetDiscoverItem, model: DulcetDiscoverModel) -> some View {
        let isLarge = dynamicTypeSize.isAccessibilitySize
        let layout = isLarge
            ? AnyLayout(VStackLayout(spacing: DulcetSpacing.xs)) : AnyLayout(HStackLayout(spacing: DulcetSpacing.md))
        return layout {
            VStack(alignment: isLarge ? .center : .leading, spacing: 0) {
                Text(verbatim: album.title)
                    .font(DulcetSongRowMetrics.coverRowTitleFont)
                    .dulcetForeground(.primaryTextOnWindow)
                Text(DulcetStrings.album)
                    .font(DulcetSongRowMetrics.coverRowDetailFont)
                    .dulcetForeground(.secondaryTextOnWindow)
            }
            .multilineTextAlignment(isLarge ? .center : .leading)
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityElement(children: .combine)
            DulcetRequestButton(item: album, model: model)
                // A single is called like its song, and the button is often met on its own.
                .accessibilityValue(DulcetStrings.album)
        }
    }

    // MARK: The buttons, in their places before the song is found

    private func albumActions(_ album: DulcetReaderItem) -> some View {
        let target = DulcetPlayTarget.collection(.album, album.id)
        return DulcetCollectionActions {
            DulcetHeaderPlayAction(isCollectionAction: true, isPlaying: store.playsTarget(target)) {
                store.pressPlay(target) { store.resolveAndPlay(album, shuffle: false) }
            }
        } secondary: {
            DulcetHeaderShuffleAction(isEnabled: true) { store.resolveAndPlay(album, shuffle: true) }
        }
    }

    private func actions(row: DulcetReaderSearchRow?, track: DulcetTrack?) -> some View {
        let target = row.map { DulcetPlayTarget.song($0.id) }
        let isPlaying = store.playsTarget(target)
        let albumID = track.flatMap { store.libraryAlbumID(for: $0) }
        return VStack(spacing: DulcetSpacing.sm) {
            DulcetProminentAction(
                isPlaying ? DulcetStrings.pause : DulcetStrings.play, systemImage: isPlaying ? "pause.fill" : "play.fill",
                isEnabled: track != nil && row?.isUnavailableOffline == false, fillsWidth: true, controlSize: .large,
                accessibilityIdentifier: "dulcet.songLink.play"
            ) {
                guard let track else { return }
                store.pressPlay(target) {
                    store.playReaderTracks([track], startingAt: track, sourceKind: .library, sourceID: nil,
                                           sourceName: track.albumTitle ?? track.title)
                }
            }
            pair {
                if store.libraryIsPicked {
                    if let track {
                        DulcetMyLibraryButton(target: .init(kind: .track, id: track.id), albumRawID: albumID?.rawID, style: .wide)
                    } else {
                        Button {} label: { DulcetWideActionLabel(DulcetStrings.library, systemImage: "plus") }
                            .disabled(true)
                    }
                }
                Button {
                    guard let track else { return }
                    store.playlistEditor?.addition = .songs([track.id.rawID], title: track.title)
                } label: {
                    DulcetWideActionLabel(DulcetStrings.searchKindPlaylist, systemImage: "text.badge.plus")
                }
                .disabled(track == nil || store.playlistEditor == nil)
                .accessibilityLabel(DulcetStrings.playlistAddToEllipsis)
                .accessibilityIdentifier("dulcet.songLink.playlist")
            }
            Button {
                guard let albumID else { return }
                onNavigate()
                store.showAlbum(albumID)
            } label: {
                Text(DulcetStrings.goToAlbum)
                    .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .disabled(albumID == nil)
            .accessibilityIdentifier("dulcet.songLink.album")
        }
        .buttonStyle(.bordered)
        .controlSize(.large)
    }

    /// Side by side, and one above the other where the words need the width.
    private func pair(@ViewBuilder _ buttons: () -> some View) -> some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(spacing: DulcetSpacing.sm)) : AnyLayout(HStackLayout(spacing: DulcetSpacing.sm))
        return layout { buttons() }
    }
}

#if os(iOS)
/// On iPad the sheet stands in the middle of the window, as high as its content. Without a size of its own UIKit gives
/// it the usual form and stands the detent at the bottom of that. The size class doesn't tell the two apart: inside a
/// sheet it is compact on iPad too.
private struct DulcetSongLinkFittedSheet: ViewModifier {
    let height: CGFloat

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *), UIDevice.current.userInterfaceIdiom == .pad {
            content.frame(idealWidth: DulcetSongLinkMetrics.padWidth, idealHeight: height).presentationSizing(.fitted)
        } else {
            content
        }
    }
}
#endif

/// The song's album in the catalogue the server gets its requests from: what is asked for comes as albums, so the server
/// is asked for nothing else. The answers come from the reader Search shares, so what was looked for there is put back.
@MainActor
@Observable
final class DulcetSongLinkCatalogue {
    let link: DulcetSongLink
    let discover: DulcetDiscoverModel
    /// Nil until it is found, and for good where the catalogue doesn't know it or is busy.
    private(set) var album: DulcetDiscoverItem?
    private(set) var looking = true
    @ObservationIgnored private var earlierQuery: String?
    @ObservationIgnored private var asking: Task<Void, Never>?

    private static let retryPause = Duration.seconds(2)
    private static let longestWait = Duration.seconds(30)

    init(link: DulcetSongLink, reader: any DulcetDiscoverReading) {
        self.link = link
        discover = DulcetDiscoverModel(reader: reader)
        discover.open()
        asking = Task { [weak self] in
            defer { self?.looking = false }
            // The reader's first word comes a moment after it is opened.
            if self?.discover.publication == nil { try? await Task.sleep(for: .milliseconds(200)) }
            guard !Task.isCancelled else { return }
            self?.earlierQuery = self?.discover.publication?.query
            for title in [link.album, link.title].compactMap({ $0 }) {
                guard let self, self.album == nil, !Task.isCancelled else { return }
                await self.ask(([DulcetListenMatch.withoutNotes(title)] + link.artists.prefix(1)).joined(separator: " "))
            }
        }
    }

    func close() {
        asking?.cancel()
        if let earlierQuery { discover.reader.setQuery(earlierQuery) }
        discover.close()
    }

    private func ask(_ query: String) async {
        // Often it is busy only for a moment, so it is asked once more.
        for attempt in 0..<2 {
            if attempt > 0 { try? await Task.sleep(for: Self.retryPause) }
            guard !Task.isCancelled else { return }
            discover.reader.setQuery(query)
            let end = ContinuousClock.now + Self.longestWait
            repeat {
                guard (try? await Task.sleep(for: .milliseconds(250))) != nil else { return }
            } while !DulcetSearchMissingItems.isSettled(discover.publication, query: query) && ContinuousClock.now < end
            album = Self.album(of: link, in: DulcetSearchMissingItems.items(discover.publication, query: query))
            guard album == nil, DulcetSearchMissingItems.isBusy(discover.publication, query: query) else { return }
        }
    }

    /// The album the link names, or else the single named like the song. One of another name may not have the song.
    static func album(of link: DulcetSongLink, in items: [DulcetDiscoverItem]) -> DulcetDiscoverItem? {
        let albums = items.filter { $0.kind == "album" }
        for title in [link.album, link.title].compactMap({ $0 }) {
            let named = DulcetListenEntry(id: "", title: title, artists: link.artists, album: nil, seconds: nil, songID: "", serverToken: "")
            if let album = albums.first(where: { item in
                DulcetListenMatch.confirms(title: item.title, artists: [item.artist].compactMap { $0 }, named)
            }) { return album }
        }
        return nil
    }
}

/// A quieter action beside or under a filled one, as wide as its place.
struct DulcetWideActionLabel: View {
    @Environment(\.isEnabled) private var isEnabled
    @ScaledMetric(relativeTo: .body) private var gap = DulcetSpacing.xs
    let title: String
    let systemImage: String

    init(_ title: String, systemImage: String) {
        self.title = title
        self.systemImage = systemImage
    }

    var body: some View {
        HStack(spacing: gap) {
            Image(systemName: systemImage).accessibilityHidden(true)
            Text(title)
        }
        .dulcetForeground(isEnabled ? .primaryTextOnControl : .secondaryTextOnControl)
        .frame(maxWidth: .infinity)
    }
}

enum DulcetSongLinkMetrics {
    /// The cover of a song somebody sent.
    static let coverSize: CGFloat = 232
    /// The sheet's height until its content is measured.
    static let expectedHeight: CGFloat = 530
    static let padWidth: CGFloat = 420
    static let macWidth: CGFloat = 380
}
#endif
