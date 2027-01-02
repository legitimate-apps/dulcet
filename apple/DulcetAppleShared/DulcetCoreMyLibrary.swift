import DulcetCore
import DulcetKit
import Foundation

extension DulcetCoreLibraryReader: DulcetMyLibraryReading {
    func subscribeMyLibrary(_ handler: @escaping @MainActor (DulcetMyLibrarySnapshot) -> Void) -> any DulcetLibraryReaderCancellable {
        let library = myLibraryClient ?? AppleMyLibraryClient(reader: client)
        myLibraryClient = library
        let listener = DulcetCoreMyLibraryListener { [weak self] publication in
            guard let self else { return }
            self.myLibraryPublication = publication.value
            if self.offlineLibraryHydration()?.enabled == false {
                self.offlineHydrationOperation?.cancel()
                self.offlineHydrationOperation = nil
                self.attemptedOfflineHydration = []
            }
            // With the time of the last read: a download is released only after a complete one.
            var membership = [publication.value.availability, String(publication.value.lastReadAtEpochMillis)]
            for album in publication.value.albums {
                membership += ["album", album.rawId, String(album.explicitlyAdded), String(album.memberSongCount), String(album.pending)]
            }
            for song in publication.value.songs {
                membership += ["track", song.rawId, String(song.pending), song.sourceContainer ?? ""]
            }
            let signature = membership
            if self.automaticMembershipSignature != signature {
                self.automaticMembershipSignature = signature
                self.offlineLibraryChanged()
            }
            self.warmAutomaticDownloadDetails()
            handler(Self.copyMyLibrary(publication.value, serverID: self.myLibraryServerID))
        }
        let subscription = library.subscribe(sort: "recentlyAdded", listener: listener)
        myLibraryCoreSubscription = subscription
        return DulcetCoreMyLibraryCancellation(listener: listener) { subscription.close() }
    }
    func setMyLibrarySort(_ sort: DulcetMyLibrarySort) { myLibraryCoreSubscription?.setSort(sort: sort.rawValue) }
    func refreshMyLibrary() { refreshMyLibrary { _ in } }
    func refreshMyLibrary(completion: @escaping @MainActor (Bool) -> Void) {
        guard let myLibraryClient else { return completion(false) }
        _ = myLibraryClient.refresh { result in
            let succeeded = result.outcome != "failed" && result.outcome != "unsettled"
            MainActor.assumeIsolated { completion(succeeded) }
        }
    }
    func myLibraryMembership(_ target: DulcetFavouriteTarget) -> DulcetMyLibraryMembership {
        myLibraryMembership(target, albumRawID: nil)
    }
    func myLibraryMembership(_ target: DulcetFavouriteTarget, albumRawID: String?) -> DulcetMyLibraryMembership {
        myLibraryPublication.map {
            DulcetMyLibraryMembership(rawValue: $0.membership(kind: target.kind.rawValue, rawId: target.id.rawID, albumRawId: albumRawID)) ?? .unknown
        } ?? .unknown
    }
    func myLibraryTrackHasOnlyAlbumMembership(_ target: DulcetFavouriteTarget, albumRawID: String?) -> Bool {
        myLibraryPublication?.trackHasOnlyAlbumMembership(rawId: target.id.rawID, albumRawId: albumRawID) == true
    }
    func setMyLibraryMembership(_ target: DulcetFavouriteTarget, added: Bool) -> Bool {
        setMyLibraryMembership(target, added: added, albumRawID: nil)
    }
    func setMyLibraryMembership(_ target: DulcetFavouriteTarget, added: Bool, albumRawID: String?) -> Bool {
        guard let library = myLibraryClient else { return false }
        return added ? library.add(kind: target.kind.rawValue, rawId: target.id.rawID) : library.remove(kind: target.kind.rawValue, rawId: target.id.rawID, albumRawId: albumRawID)
    }
    func setMyLibraryShowsEverything(_ value: Bool, completion: @escaping @MainActor (Bool) -> Void) {
        guard let library = myLibraryClient else { completion(false); return }
        _ = library.setShowsEverything(value: value) { ok in
            let accepted = ok.boolValue
            MainActor.assumeIsolated { completion(accepted) }
        }
    }

    func warmAutomaticDownloadDetails() {
        guard offlineHydrationOperation == nil, let details = offlineLibraryHydration(), details.enabled, let library = myLibraryClient else { return }
        let albums = details.albumIds.filter { !attemptedOfflineHydration.contains("album:" + $0) }
        let tracks = details.trackIds.filter { !attemptedOfflineHydration.contains("track:" + $0) }
        let playlists = details.playlistIds.filter { !attemptedOfflineHydration.contains("playlist:" + $0) }
        let loadPlaylistIndex = !attemptedOfflineHydration.contains("playlist-index")
        guard loadPlaylistIndex || !albums.isEmpty || !tracks.isEmpty || !playlists.isEmpty else { return }
        if loadPlaylistIndex { attemptedOfflineHydration.insert("playlist-index") }
        attemptedOfflineHydration.formUnion(albums.map { "album:" + $0 } + tracks.map { "track:" + $0 } + playlists.map { "playlist:" + $0 })
        offlineHydrationOperation = library.warmAutomaticDownloadDetails(albumIds: albums, trackIds: tracks, playlistIds: playlists, loadPlaylistIndex: loadPlaylistIndex) { [weak self] _ in
            guard let self else { return }
            self.offlineHydrationOperation = nil
            self.offlineLibraryChanged()
            self.warmAutomaticDownloadDetails()
        }
    }

    private static func copyMyLibrary(_ publication: AppleMyLibraryPublication, serverID: String) -> DulcetMyLibrarySnapshot {
        func item(kind: String, id: String, title: String, artist: String? = nil, artistID: String? = nil,
                  album: String? = nil, albumID: String? = nil, year: Int? = nil, artwork: String?,
                  songCount: Int? = nil, albumCount: Int? = nil, duration: Int64? = nil,
                  discNumber: Int? = nil, trackNumber: Int? = nil,
                  sourceContainer: String? = nil, playability: String? = nil,
                  favourite: Bool? = nil, rating: Int? = nil,
                  hasAtmosMix: Bool = false,
                  trackGainDb: Double? = nil,
                  trackPeak: Double? = nil,
                  genre: String? = nil, playCount: Int64? = nil, lastPlayed: Date? = nil) -> DulcetReaderItem {
            DulcetReaderItem(kind: kind, providerInstanceID: serverID, rawID: id, title: title,
                artistName: artist, artistRawID: artistID, albumTitle: album, albumRawID: albumID,
                year: year, genre: genre, durationMilliseconds: duration, songCount: songCount,
                albumCount: albumCount, discNumber: discNumber, trackNumber: trackNumber, sourceContainer: sourceContainer,
                artworkKey: artwork, owner: nil, favourite: favourite, rating: rating, playCount: playCount,
                playability: playability, detailComplete: false, metadataMissing: false,
                hasAtmosMix: hasAtmosMix,
                trackGainDb: trackGainDb,
                trackPeak: trackPeak,
                lastPlayed: lastPlayed)!
        }
        func date(_ milliseconds: KotlinLong?) -> Date? {
            milliseconds.map { Date(timeIntervalSince1970: $0.doubleValue / 1000) }
        }
        func mapAlbum(_ album: AppleMyLibraryAlbum) -> DulcetReaderItem {
            item(kind: "album", id: album.rawId, title: album.title, artist: album.artistName, artistID: album.artistRawId,
                 year: album.year > 0 ? Int(album.year) : nil, artwork: album.artworkKey,
                 songCount: album.songCount >= 0 ? Int(album.songCount) : nil, playability: album.playability,
                 favourite: album.starred?.boolValue, rating: album.userRating >= 0 ? Int(album.userRating) : nil)
        }
        func mapArtist(_ artist: AppleMyLibraryArtist) -> DulcetReaderItem {
            item(kind: "artist", id: artist.rawId, title: artist.name, artwork: artist.artworkKey,
                 albumCount: artist.albumCount >= 0 ? Int(artist.albumCount) : nil,
                 favourite: artist.starred?.boolValue, rating: artist.userRating >= 0 ? Int(artist.userRating) : nil)
        }
        func mapSong(_ song: AppleMyLibrarySong) -> DulcetReaderItem {
            item(kind: "track", id: song.rawId, title: song.title, artist: song.artistName, artistID: song.artistRawId,
                 album: song.albumTitle, albumID: song.albumRawId, artwork: song.artworkKey,
                 duration: song.durationMilliseconds >= 0 ? song.durationMilliseconds : nil,
                 discNumber: song.discNumber >= 0 ? Int(song.discNumber) : nil,
                 trackNumber: song.trackNumber >= 0 ? Int(song.trackNumber) : nil,
                 sourceContainer: song.sourceContainer, playability: song.playability,
                 favourite: song.starred?.boolValue, rating: song.userRating >= 0 ? Int(song.userRating) : nil,
                 hasAtmosMix: song.atmos,
                 trackGainDb: song.trackGainDb?.doubleValue,
                 trackPeak: song.trackPeak?.doubleValue,
                 genre: song.genre, playCount: song.playCount >= 0 ? song.playCount : nil,
                 lastPlayed: date(song.playedAtEpochMillis))
        }
        var library = DulcetMyLibrarySnapshot(
            availability: DulcetMyLibraryAvailability(rawValue: publication.availability) ?? .unknown,
            syncState: publication.syncState,
            error: publication.errorKind.map { DulcetReaderErrorKind(coreName: $0) },
            lastReadAt: publication.lastReadAtEpochMillis > 0 ? Date(timeIntervalSince1970: Double(publication.lastReadAtEpochMillis) / 1000) : nil,
            albums: publication.albums.map(mapAlbum),
            artists: publication.artists.map(mapArtist),
            songs: publication.songs.map(mapSong),
            savedSongCounts: publication.memberSongCounts.mapValues { $0.intValue },
            showsEverything: publication.showsEverything,
            canChooseShows: publication.canChooseShows,
            hasServerPlaylists: publication.playlistLibraries,
            publishesPlaylists: publication.publishesPlaylists,
            server: publication.serverSongCount < 0 ? nil : DulcetServerLibraryTotals(
                artists: Int(publication.serverArtistCount), albums: Int(publication.serverAlbumCount),
                songs: Int(publication.serverSongCount), genres: Int(publication.serverGenreCount),
                playlists: Int(publication.serverPlaylistCount)))
        library.albumOrders = publication.albumOrders
        library.artistOrders = publication.artistOrders
        library.songOrders = publication.songOrders
        library.allAlbums = publication.allAlbums?.map(mapAlbum)
        library.allArtists = publication.allArtists?.map(mapArtist)
        library.allSongs = publication.allSongs?.map(mapSong)
        for album in publication.albums {
            library.albumsAddedAt[album.rawId] = date(album.addedAtEpochMillis)
        }
        return library
    }
}

/// The facade delivers immutable publications on the main thread; only the adapter retains
/// the Kotlin membership index. Swift values copied from it are what the UI receives.
private struct DulcetCoreMyLibraryDelivery: @unchecked Sendable {
    let value: AppleMyLibraryPublication
}

private final class DulcetCoreMyLibraryListener: NSObject, AppleMyLibraryListener, @unchecked Sendable {
    private let handler: @MainActor (DulcetCoreMyLibraryDelivery) -> Void
    init(handler: @escaping @MainActor (DulcetCoreMyLibraryDelivery) -> Void) { self.handler = handler }
    func onMyLibraryPublication(publication: AppleMyLibraryPublication) {
        let delivery = DulcetCoreMyLibraryDelivery(value: publication)
        MainActor.assumeIsolated { handler(delivery) }
    }
}
@MainActor
private final class DulcetCoreMyLibraryCancellation: DulcetLibraryReaderCancellable {
    private let listener: AnyObject
    private var action: (() -> Void)?
    init(listener: AnyObject, action: @escaping () -> Void) { self.listener = listener; self.action = action }
    func cancel() { action?(); action = nil }
}
