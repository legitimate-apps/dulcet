#if os(iOS) || os(macOS)
import SwiftUI

/// The song of a link somebody sent, looked for in this person's own music. It only looks: playing, adding and
/// asking for the song are the sheet's buttons.
@MainActor
@Observable
final class DulcetSongLinkModel {
    enum Answer: Equatable {
        case looking
        case found(DulcetReaderSearchRow)
        case missing
        /// The server could not be asked. It is asked again when it answers.
        case unreachable
    }

    let link: DulcetSongLink
    private let search = DulcetReaderSearchModel()
    /// A song once found stays: a later answer without it, as when the server goes away, takes nothing back.
    private var found: DulcetReaderSearchRow?
    /// Search doesn't say a song's year; its album does.
    private(set) var year: Int?

    init(link: DulcetSongLink) { self.link = link }

    var publication: DulcetReaderSearchPublication? { search.current }

    func open(in session: DulcetLibrarySession) {
        search.open(in: session, query: DulcetListenMatch.searchText(link.entry))
    }

    func close() { search.close() }

    func retry(in session: DulcetLibrarySession) { search.retry { session.reconnect() } }

    func take(_ publication: DulcetReaderSearchPublication?, isConnecting: Bool) {
        guard let publication else { return }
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
        if let found { return .found(found) }
        guard let publication, Self.isFinal(publication.scope, isConnecting: isConnecting) else { return .looking }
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
    /// Still drawn while the sheet goes away.
    @State private var shown: DulcetSongLink?

    func body(content: Content) -> some View {
        content
            .onChange(of: link, initial: true) { _, link in if let link { shown = link } }
            .sheet(isPresented: Binding(
                get: { isActive && link != nil && store.readerOwnsLibrary },
                set: { if !$0, isActive { link = nil } }
            )) {
                if let shown = link ?? shown {
                    DulcetSongLinkSheet(link: shown) {
                        link = nil
                        onNavigate()
                    }
                    .id(shown)
                    .environment(store)
                    .tint(.dulcetAccent)
                }
            }
    }
}

struct DulcetSongLinkSheet: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var model: DulcetSongLinkModel
    @State private var height = DulcetSongLinkMetrics.expectedHeight
    /// Closes the sheet, and the player under it, for a page of the library.
    let onNavigate: () -> Void

    init(link: DulcetSongLink, onNavigate: @escaping () -> Void) {
        _model = State(initialValue: DulcetSongLinkModel(link: link))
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
        .onDisappear { model.close() }
        .onChange(of: store.librarySession?.readerGeneration) { _, _ in look() }
        .onChange(of: model.publication, initial: true) { _, publication in model.take(publication, isConnecting: isConnecting) }
        .onChange(of: model.answer(isConnecting: isConnecting), initial: true) { _, answer in
            if case .found = answer, model.year == nil, let session = store.librarySession { model.readYear(in: session) }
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
        .modifier(DulcetSongLinkFittedSheet())
#endif
    }

#if os(macOS)
    @Environment(\.dismiss) private var dismiss
    private func close() { dismiss() }
#endif

    private func look() {
        if let session = store.librarySession { model.open(in: session) }
    }

    private var page: some View {
        let answer = model.answer(isConnecting: isConnecting)
        let row = if case let .found(row) = answer { row } else { DulcetReaderSearchRow?.none }
        let track = row?.result.playableTrack
        return DulcetDetailHeader(
            title: track?.title ?? model.link.title,
            titleIdentifier: "dulcet.songLink.title",
            metadata: albumLine(track, year: model.year),
            arrangement: .stacked,
            artworkSize: dynamicTypeSize.isAccessibilitySize
                ? DulcetMetrics.detailHeaderAccessibilityArtworkMaxSize : DulcetSongLinkMetrics.coverSize
        ) { size in
            if let track {
                DulcetArtworkView(artwork: track.artwork, size: size)
            } else {
                emptyCover(size: size, isLooking: answer == .looking)
            }
        } credit: {
            DulcetArtistLink(
                credits: track?.credits.filter { $0.role == .artist }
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
            // What is said instead of the buttons stands in their place, so that the sheet keeps its height.
            let isMessage = answer == .missing || answer == .unreachable
            ZStack {
                actions(row: row, track: track)
                    .opacity(isMessage ? 0 : 1)
                    .disabled(isMessage)
                    .accessibilityHidden(isMessage)
                switch answer {
                case .missing:
                    message(DulcetStrings.songLinkMissing, detail: nil) {
                        if let session = store.librarySession, let reader = session.discover,
                           session.discoverPublication?.access.requestsAvailable == true {
                            DulcetSongLinkRequest(link: model.link, reader: reader)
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
                case .looking, .found: EmptyView()
                }
            }
        }
    }

    /// A line is kept free for it, so that nothing moves when the song is found.
    private func albumLine(_ track: DulcetTrack?, year: Int?) -> String {
        let parts = [track?.albumTitle ?? model.link.album, year.map { DulcetStrings.identifierNumber($0) }]
            .compactMap { $0 }.filter { !$0.isEmpty }
        return parts.isEmpty ? " " : parts.joined(separator: " \u{00B7} ")
    }

    private func emptyCover(size: CGFloat, isLooking: Bool) -> some View {
        RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
            .fill(Color.dulcetControl)
            .frame(width: size, height: size)
            .overlay {
                if isLooking {
                    ProgressView().accessibilityLabel(DulcetStrings.songLinkLooking)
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
    }

    // MARK: The buttons, in their places before the song is found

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
/// On iPad the sheet stands in the middle of the window, as high as its content.
private struct DulcetSongLinkFittedSheet: ViewModifier {
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *), horizontalSizeClass == .regular {
            content.frame(idealWidth: DulcetSongLinkMetrics.padWidth).presentationSizing(.fitted)
        } else {
            content
        }
    }
}
#endif

/// Request, where the server takes requests and knows the song. The answers come from the reader Search shares, so
/// what was looked for there is put back.
private struct DulcetSongLinkRequest: View {
    let link: DulcetSongLink
    @State private var model: DulcetDiscoverModel
    @State private var earlierQuery: String?
    @State private var hasAsked = false
    @State private var item: DulcetDiscoverItem?

    init(link: DulcetSongLink, reader: any DulcetDiscoverReading) {
        self.link = link
        _model = State(initialValue: DulcetDiscoverModel(reader: reader))
    }

    /// The catalogue answers a title with its artist with songs that have both in the title, which are covers. The
    /// title alone finds the original, unless it is a common one.
    private var queries: [String] { [DulcetListenMatch.searchText(link.entry), link.title] }

    private func isTheSong(_ item: DulcetDiscoverItem) -> Bool {
        DulcetListenMatch.confirms(DulcetTrack(
            id: item.id, title: item.title, artistNames: [item.artist].compactMap { $0 }, albumTitle: nil, duration: nil,
            artwork: .derived(seed: item.id, serverID: "", artworkKey: nil)), link.entry)
    }

    var body: some View {
        // The button's place is held while the server is asked.
        VStack(spacing: 0) {
            if let item {
                DulcetRequestButton(item: item, model: model)
            } else if !hasAsked {
                Color.clear
            }
        }
        .frame(minHeight: item == nil && hasAsked ? 0 : DulcetMetrics.minimumTouchTarget)
        .onAppear { model.open() }
        .task {
            earlierQuery = model.publication?.query
            for query in queries where item == nil {
                guard await ask(query) else { return }
            }
            hasAsked = true
        }
        .onDisappear {
            if let earlierQuery { model.reader.setQuery(earlierQuery) }
            model.close()
        }
    }

    /// False when the sheet went away meanwhile.
    private func ask(_ query: String) async -> Bool {
        // The catalogue is often busy for a moment.
        for _ in 0..<3 {
            model.reader.setQuery(query)
            repeat {
                guard (try? await Task.sleep(for: .milliseconds(500))) != nil else { return false }
            } while !DulcetSearchMissingItems.isSettled(model.publication, query: query)
            item = DulcetSearchMissingItems.items(model.publication, query: query).first { $0.kind == "song" && isTheSong($0) }
            guard item == nil, DulcetSearchMissingItems.isBusy(model.publication, query: query) else { break }
        }
        return true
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
