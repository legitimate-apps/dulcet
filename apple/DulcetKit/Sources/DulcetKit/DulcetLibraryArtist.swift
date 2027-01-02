#if os(macOS) || os(iOS)
import SwiftUI

/// An artist in My Library: what the person has of them, as in Music. The artist's page with everything on
/// the server is the last row, and one choice away in the menu.
struct DulcetLibraryArtistPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let id: DulcetProviderItemID
    /// The title of the list this page stands beside. Without one the page was opened from the list.
    var listTitle: String? = nil

    var body: some View {
        let albums = DulcetLibraryArtistAlbum.albums(of: id, in: store.librarySession)
        if let artist = store.librarySession?.myLibrary.unfilteredArtists.first(where: { $0.id == id }), !albums.isEmpty {
            Group {
#if os(iOS)
                if listTitle == nil { covers(artist, albums) } else { songs(artist, albums) }
#else
                songs(artist, albums)
#endif
            }
            .dulcetReadsPlaylist(store, ofArtist: id)
        } else {
            // Only the artist was added, or their music has gone from the library since.
            DulcetReaderArtistPage(id: id, listTitle: listTitle)
        }
    }

    /// Beside the list of artists: each album with its songs.
    private func songs(_ artist: DulcetReaderItem, _ albums: [DulcetLibraryArtistAlbum]) -> some View {
        GeometryReader { geometry in
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
            ScrollView {
                LazyVStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                    DulcetAlbumsHeader(title: artist.displayTitle, summary: DulcetLibraryArtistAlbum.summary(albums),
                                       identifier: "dulcet.myLibrary.artist") { shuffle in
                        store.playMyLibraryArtist(artist, albums, shuffle: shuffle)
                    } menu: {
                        DulcetLibraryArtistMenu(artist: artist)
                    }
                    DulcetArtistPlaylistRow(id: id)
                    ForEach(albums) { album in
                        DulcetLibraryArtistAlbumView(album: album, width: geometry.size.width - 2 * inset)
                    }
                    serverRow
                }
                .padding(.horizontal, inset)
                .padding(.vertical, DulcetSpacing.lg)
            }
            .modifier(DulcetSystemScrollChrome())
        }
        .accessibilityIdentifier("dulcet.myLibrary.artist")
    }

#if os(iOS)
    /// A page of its own, on iPhone and in a narrow window: the covers, each opening its album.
    private func covers(_ artist: DulcetReaderItem, _ albums: [DulcetLibraryArtistAlbum]) -> some View {
        let target = DulcetPlayTarget.collection(.artist, id)
        return DulcetReaderPage(title: artist.displayTitle) { width in
            DulcetListPlayActions(identifier: "dulcet.myLibrary.artist", shuffleName: "shuffle",
                                  isPlaying: store.playsTarget(target)) {
                store.pressPlay(target) { store.playMyLibraryArtist(artist, albums, shuffle: false) }
            } shuffle: {
                store.playMyLibraryArtist(artist, albums, shuffle: true)
            }
            DulcetArtistPlaylistRow(id: id)
            DulcetArtworkGrid(items: albums, width: width) { album, _, size in
                DulcetReaderTile(item: album.item, width: size, subtitle: album.item.displayReleaseYear.map(String.init) ?? "")
            }
            serverRow
        }
        .dulcetPageBarItem(.more) {
            DulcetPageMoreMenu(identifier: "dulcet.myLibrary.artist.more") { DulcetLibraryArtistMenu(artist: artist) }
                .dulcetToolbarMenuTint()
        }
        .accessibilityIdentifier("dulcet.myLibrary.artist")
    }
#endif

    private var serverRow: some View {
        Button { store.pushReaderPage(.artist(id)) } label: {
            HStack(spacing: DulcetSpacing.sm) {
                Text(DulcetStrings.showInServerLibrary)
                    .font(.headline)
                    .dulcetForeground(.primaryTextOnWindow)
                Spacer(minLength: 0)
                Image(systemName: "chevron.forward")
                    .font(.subheadline.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnWindow)
            }
            .frame(minHeight: DulcetMetrics.minimumTouchTarget)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("dulcet.myLibrary.artist.server")
    }
}

/// The menu of an artist in My Library.
struct DulcetLibraryArtistMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    let artist: DulcetReaderItem

    var body: some View {
        Button(DulcetStrings.showInServerLibrary, systemImage: "music.mic") { store.pushReaderPage(.artist(artist.id)) }
        Divider()
        DulcetReaderItemMenuItems(item: artist)
    }
}

extension DulcetPresentationStore {
    /// What My Library has of an artist, album after album.
    func playMyLibraryArtist(_ artist: DulcetReaderItem, _ albums: [DulcetLibraryArtistAlbum], shuffle: Bool) {
        guard let session = librarySession else { return }
        var read: [Int: [DulcetTrack]] = [:]
        let stillWanted = beginReaderPlay()
        let finish = {
            guard read.count == albums.count, stillWanted() else { return }
            self.playReaderTracks(albums.indices.flatMap { read[$0] ?? [] }, shuffle: shuffle,
                                  sourceKind: .artist, sourceID: artist.id, sourceName: artist.displayTitle)
        }
        for (position, album) in albums.enumerated() {
            if let songs = album.songs {
                read[position] = songs.compactMap(\.playableTrack).filter { $0.availability == .playable }
                finish()
            } else {
                session.resolveTracks(of: .album(rawID: album.item.id.rawID)) { tracks, _ in
                    read[position] = tracks.filter { DulcetLibraryArtistAlbum.keeps($0.id, of: album.id, in: session) }
                    finish()
                }
            }
        }
    }
}

/// The name over a list of albums with their songs, with Play, Shuffle and a menu at its end, as in Music.
struct DulcetAlbumsHeader<MenuItems: View>: View {
    let title: String
    /// Without one, as among All Artists, the line under the name is the end.
    var summary: String? = nil
    let identifier: String
    var isEmpty = false
    let play: (_ shuffle: Bool) -> Void
    @ViewBuilder let menu: () -> MenuItems

    /// A circle on iPhone and iPad is as wide as its symbol: with one frame the three are one size.
    private func symbol(_ name: String) -> some View {
        Image(systemName: name)
#if os(iOS)
            .frame(width: DulcetMetrics.albumsHeaderGlyphFrame, height: DulcetMetrics.albumsHeaderGlyphFrame)
#endif
    }

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            HStack(spacing: DulcetSpacing.sm) {
                Text(title)
                    .font(.title.weight(.semibold))
                    .lineLimit(2)
                    .dulcetDetailTitleMarker()
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: DulcetSpacing.sm)
                Group {
                    Button { play(false) } label: { symbol("play.fill") }
                        .accessibilityLabel(DulcetStrings.play)
                        .accessibilityIdentifier("\(identifier).play")
                    Button { play(true) } label: { symbol("shuffle") }
                        .accessibilityLabel(DulcetStrings.shuffle)
                        .accessibilityIdentifier("\(identifier).shuffle")
                    Menu(content: menu) { symbol("ellipsis") }
                        .menuStyle(.button)
                        .menuIndicator(.hidden)
                        .accessibilityLabel(DulcetStrings.more)
                        .accessibilityIdentifier("\(identifier).more")
                }
                .buttonStyle(.bordered)
                .buttonBorderShape(.circle)
                .controlSize(.large)
                .tint(.dulcetAccent)
                .disabled(isEmpty)
            }
            Divider()
            if let summary {
                Text(summary)
                    .font(.subheadline)
                    .dulcetForeground(.secondaryTextOnWindow)
            }
        }
    }
}

/// An album on the page of an artist or a genre.
struct DulcetLibraryArtistAlbum: Identifiable {
    let item: DulcetReaderItem
    /// The songs of it that are listed, or nil for the whole album.
    let songs: [DulcetReaderItem]?
    /// Of the whole album, only what is in My Library: a song can be taken out of an added one.
    var isMyLibrary = true
    /// Under a genre an album says whose it is, under its artist which genre it has.
    var namesArtist = false

    var id: DulcetProviderItemID { item.id }
    var songCount: Int { songs?.count ?? item.songCount ?? 0 }

    /// The artist's albums, newest first, and the albums of others that have songs of theirs.
    @MainActor static func albums(of artist: DulcetProviderItemID, in session: DulcetLibrarySession?) -> [Self] {
        guard let session else { return [] }
        return albums(of: artist, among: session.myLibrary.unfilteredAlbums, in: session, songs: songsByAlbum(in: session))
    }

    @MainActor static func songsByAlbum(in session: DulcetLibrarySession) -> [DulcetProviderItemID: [DulcetReaderItem]] {
        Dictionary(grouping: session.myLibrary.unfilteredSongs.filter { $0.albumID != nil }) { $0.albumID! }
    }

    /// Every artist's albums at once, for a page that has them all: each header looks through its own, not the whole library.
    @MainActor static func albumsByArtist(in session: DulcetLibrarySession) -> [DulcetProviderItemID: [Self]] {
        let songs = songsByAlbum(in: session)
        var found: [DulcetProviderItemID: [DulcetReaderItem]] = [:]
        for album in session.myLibrary.unfilteredAlbums {
            for artist in Set([album.artistID].compactMap { $0 } + (songs[album.id] ?? []).compactMap(\.artistID)) {
                found[artist, default: []].append(album)
            }
        }
        return Dictionary(uniqueKeysWithValues: found.map { ($0, albums(of: $0, among: $1, in: session, songs: songs)) })
    }

    @MainActor private static func albums(of artist: DulcetProviderItemID, among albums: [DulcetReaderItem], in session: DulcetLibrarySession,
                                          songs: [DulcetProviderItemID: [DulcetReaderItem]]) -> [Self] {
        albums.compactMap { album -> Self? in
            let isTheirs = album.artistID == artist
            if isTheirs, let target = album.favouriteTarget, session.myLibraryMembership(target) == .added {
                return Self(item: album, songs: nil)
            }
            let found = (songs[album.id] ?? []).filter { isTheirs || $0.artistID == artist }.sorted {
                ($0.discNumber ?? 1, $0.trackNumber ?? 0) < ($1.discNumber ?? 1, $1.trackNumber ?? 0)
            }
            return found.isEmpty ? nil : Self(item: album, songs: found)
        }
        .sorted {
            let years = ($0.item.displayReleaseYear ?? 0, $1.item.displayReleaseYear ?? 0)
            return years.0 != years.1 ? years.0 > years.1
                : $0.item.displayTitle.localizedStandardCompare($1.item.displayTitle) == .orderedAscending
        }
    }

    /// Whether a song of an added album is still in My Library: one can be taken out of it.
    @MainActor static func keeps(_ song: DulcetProviderItemID, of album: DulcetProviderItemID, in session: DulcetLibrarySession?) -> Bool {
        session?.myLibraryMembership(DulcetFavouriteTarget(kind: .track, id: song), albumRawID: album.rawID) != .notAdded
    }

    static func summary(_ albums: [Self]) -> String {
        DulcetStrings.albumsAndSongs(DulcetStrings.readerCount(.albums, albums.count),
                                     DulcetStrings.readerCount(.tracks, albums.map(\.songCount).reduce(0, +)))
    }
}

/// An album with its songs under its name.
struct DulcetLibraryArtistAlbumView: View {
#if os(macOS)
    @State private var songList = DulcetMacSongList()
#endif
    @Environment(DulcetPresentationStore.self) private var store
    let album: DulcetLibraryArtistAlbum
    let width: CGFloat

    /// With room the cover stands beside the songs, otherwise above them.
    private var isWide: Bool { width >= DulcetMetrics.macLibraryArtistWideWidth }

    var body: some View {
        let layout = isWide ? AnyLayout(HStackLayout(alignment: .top, spacing: DulcetSpacing.lg))
            : AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.md))
        layout {
            Button { store.pushReaderPage(.album(album.id)) } label: {
                DulcetArtworkView(artwork: album.item.artwork,
                                  size: isWide ? DulcetMetrics.macLibraryArtistWideCover : DulcetMetrics.macLibraryArtistCover, role: .cover)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(album.item.displayTitle)
            .contextMenu { DulcetReaderItemMenuItems(item: album.item) }
            .dulcetSongShareHost()
            VStack(alignment: .leading, spacing: 0) {
                heading
                Divider().padding(.top, DulcetSpacing.sm)
                if let songs = album.songs {
                    rows(songs)
                } else {
                    DulcetReaderScreen(query: .album(rawID: album.id.rawID)) { model in
                        if let songs = model.window?.items, !songs.isEmpty {
                            rows(album.isMyLibrary
                                ? songs.filter { DulcetLibraryArtistAlbum.keeps($0.id, of: album.id, in: store.librarySession) } : songs)
                        } else {
                            // The room its songs will take, so that the albums below stay where they are.
                            Color.clear.frame(height: CGFloat(album.songCount) * DulcetMetrics.rowMinHeight(artwork: false))
                        }
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.myLibrary.artist.album.\(album.id.rawID)")
    }

    private var line: String {
        [album.namesArtist ? album.item.artistName : album.item.genre, album.item.displayReleaseYear.map(String.init)].compactMap { $0 }.filter { !$0.isEmpty }
            .joined(separator: " \u{00B7} ")
    }

    private var heading: some View {
        HStack(spacing: DulcetSpacing.xs) {
            VStack(alignment: .leading, spacing: 0) {
                Text(album.item.displayTitle)
                    .font(.title3.weight(.semibold))
                    .lineLimit(2)
                    .accessibilityAddTraits(.isHeader)
                if !line.isEmpty {
                    Text(line)
                        .font(.subheadline)
                        .dulcetForeground(.secondaryTextOnWindow)
                }
            }
            Spacer(minLength: DulcetSpacing.xs)
            if let target = album.item.favouriteTarget {
                DulcetMyLibraryButton(target: target, style: .inline, itemTitle: album.item.displayTitle)
            }
            DulcetRowMore(title: album.item.displayTitle, pair: .secondaryTextOnWindow,
                             identifier: "dulcet.myLibrary.artist.album.more") {
                DulcetReaderItemMenuItems(item: album.item)
            }
            .dulcetSongShareHost()
        }
    }

    private func rows(_ songs: [DulcetReaderItem]) -> some View {
        let playable = songs.compactMap(\.playableTrack)
        let play = { (track: DulcetTrack) in
            store.playReaderTracks(playable, startingAt: track, sourceKind: .album, sourceID: album.id, sourceName: album.item.displayTitle)
        }
#if os(macOS)
        songList.show(songs.enumerated().map { ($1.trackNumber ?? $0 + 1, $1) }, in: store, sourceName: album.item.displayTitle,
                      sourceKind: .album, sourceID: album.id, play: play)
#endif
        return VStack(spacing: 0) {
            ForEach(Array(songs.enumerated()), id: \.element.id) { index, song in
                DulcetReaderTrackRow(
                    item: song, index: song.trackNumber ?? index + 1, showsAlbum: false, offersAlbum: true, showsArtwork: false,
                    albumArtists: album.item.artistName.map { [$0] } ?? [],
                    onPlay: play
                )
                .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: true, artwork: false)
            }
        }
#if os(macOS)
        .environment(\.dulcetMacSongList, songList)
        .onChange(of: songs) { store.songSelection.reconcile(in: songList) }
#endif
    }
}
#endif
