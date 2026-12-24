#if os(macOS)
import SwiftUI

/// An artist in My Library: what the person has of them, each album with its songs, as in Music. The
/// artist's page with everything on the server is one choice away in the menu.
struct DulcetMacLibraryArtistPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let artist: DulcetReaderItem

    var body: some View {
        let albums = DulcetMacLibraryArtistAlbum.albums(of: artist.id, in: store.librarySession)
        if albums.isEmpty {
            // Only the artist was added, or their music has gone from the server since.
            DulcetReaderArtistPage(id: artist.id, listTitle: DulcetStrings.readerArtists)
        } else {
            GeometryReader { geometry in
                let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: DulcetSpacing.xl) {
                        header(albums)
                        DulcetArtistPlaylistRow(id: artist.id)
                        ForEach(albums) { album in
                            DulcetMacLibraryArtistAlbumView(album: album, width: geometry.size.width - 2 * inset)
                        }
                    }
                    .padding(.horizontal, inset)
                    .padding(.vertical, DulcetSpacing.lg)
                }
                .modifier(DulcetSystemScrollChrome())
            }
            .accessibilityIdentifier("dulcet.myLibrary.artist")
            .dulcetReadsPlaylist(store, ofArtist: artist.id)
        }
    }

    private func header(_ albums: [DulcetMacLibraryArtistAlbum]) -> some View {
        DulcetMacAlbumsHeader(title: artist.displayTitle, summary: DulcetMacLibraryArtistAlbum.summary(albums),
                              identifier: "dulcet.myLibrary.artist") { shuffle in
            play(albums, shuffle: shuffle)
        } menu: {
            Button(DulcetStrings.showInServerLibrary, systemImage: "music.mic") { store.pushReaderPage(.artist(artist.id)) }
            Divider()
            DulcetReaderItemMenuItems(item: artist)
        }
    }

    private func play(_ albums: [DulcetMacLibraryArtistAlbum], shuffle: Bool) {
        guard let session = store.librarySession else { return }
        var read: [Int: [DulcetTrack]] = [:]
        let finish = {
            guard read.count == albums.count else { return }
            store.playReaderTracks(albums.indices.flatMap { read[$0] ?? [] }, shuffle: shuffle,
                                   sourceKind: .artist, sourceID: artist.id, sourceName: artist.displayTitle)
        }
        for (position, album) in albums.enumerated() {
            if let songs = album.songs {
                read[position] = songs.compactMap(\.playableTrack).filter { $0.availability == .playable }
                finish()
            } else {
                session.resolveTracks(of: .album(rawID: album.item.id.rawID)) { tracks, _ in
                    read[position] = tracks.filter { DulcetMacLibraryArtistAlbum.keeps($0.id, of: album.id, in: session) }
                    finish()
                }
            }
        }
    }
}

/// The name over a list of albums with their songs, with Play, Shuffle and a menu at its end, as in Music.
struct DulcetMacAlbumsHeader<MenuItems: View>: View {
    let title: String
    let summary: String
    let identifier: String
    var isEmpty = false
    let play: (_ shuffle: Bool) -> Void
    @ViewBuilder let menu: () -> MenuItems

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
                    Button(DulcetStrings.play, systemImage: "play.fill") { play(false) }
                        .accessibilityIdentifier("\(identifier).play")
                    Button(DulcetStrings.shuffle, systemImage: "shuffle") { play(true) }
                        .accessibilityIdentifier("\(identifier).shuffle")
                    Menu(DulcetStrings.more, systemImage: "ellipsis", content: menu)
                        .menuIndicator(.hidden)
                        .accessibilityIdentifier("\(identifier).more")
                }
                .labelStyle(.iconOnly)
                .buttonStyle(.bordered)
                .buttonBorderShape(.circle)
                .controlSize(.large)
                .tint(.dulcetAccent)
                .disabled(isEmpty)
            }
            Divider()
            Text(summary)
                .font(.subheadline)
                .dulcetForeground(.secondaryTextOnWindow)
        }
    }
}

/// An album on the page of an artist or a genre.
struct DulcetMacLibraryArtistAlbum: Identifiable {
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
        let library = session.myLibrary
        let songs = Dictionary(grouping: library.songs.filter { $0.albumID != nil }) { $0.albumID! }
        return library.albums.compactMap { album -> Self? in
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
struct DulcetMacLibraryArtistAlbumView: View {
    @Environment(DulcetPresentationStore.self) private var store
    let album: DulcetMacLibraryArtistAlbum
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
            VStack(alignment: .leading, spacing: 0) {
                heading
                Divider().padding(.top, DulcetSpacing.sm)
                if let songs = album.songs {
                    rows(songs)
                } else {
                    DulcetReaderScreen(query: .album(rawID: album.id.rawID)) { model in
                        if let songs = model.window?.items, !songs.isEmpty {
                            rows(album.isMyLibrary
                                ? songs.filter { DulcetMacLibraryArtistAlbum.keeps($0.id, of: album.id, in: store.librarySession) } : songs)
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
            DulcetMacRowMore(title: album.item.displayTitle, pair: .secondaryTextOnWindow,
                             identifier: "dulcet.myLibrary.artist.album.more") {
                DulcetReaderItemMenuItems(item: album.item)
            }
        }
    }

    private func rows(_ songs: [DulcetReaderItem]) -> some View {
        let playable = songs.compactMap(\.playableTrack)
        return VStack(spacing: 0) {
            ForEach(Array(songs.enumerated()), id: \.element.id) { index, song in
                DulcetReaderTrackRow(
                    item: song, index: song.trackNumber ?? index + 1, showsAlbum: false, showsArtwork: false,
                    albumArtists: album.item.artistName.map { [$0] } ?? []
                ) { track in
                    store.playReaderTracks(playable, startingAt: track, sourceKind: .album, sourceID: album.id,
                                           sourceName: album.item.displayTitle)
                }
                .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: true, artwork: false)
            }
        }
    }
}
#endif
