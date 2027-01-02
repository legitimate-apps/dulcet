#if os(macOS) || os(iOS) || os(tvOS)
import Foundation

/// Why a Top Pick is on Listen Now: the line over its card, said the way the listener would.
enum DulcetListenNowPickReason: Hashable, Sendable {
    /// A mix built from the listener's own plays, stars and ratings.
    case madeForYou
    /// The album or playlist played most recently.
    case jumpBackIn
    /// A station of one artist the listener plays most.
    case becauseYouPlay(artist: String)
    /// A station of one genre the listener plays most.
    case becauseYouLove(genre: String)
    /// Loved or played often, and not heard for a while.
    case rediscover
    /// Played more than anything else.
    case onRepeat
    /// A new release by an artist the listener plays.
    case newRelease(artist: String)
    /// An album they saved only some songs of.
    case hearTheRest

    var text: String {
        switch self {
        case .madeForYou: DulcetStrings.homePickMadeForYou
        case .jumpBackIn: DulcetStrings.homePickJumpBackIn
        case let .becauseYouPlay(artist): DulcetStrings.homePickBecauseYouPlay(artist)
        case let .becauseYouLove(genre): DulcetStrings.homePickBecauseYouLove(genre)
        case .rediscover: DulcetStrings.homePickRediscover
        case .onRepeat: DulcetStrings.homePickOnRepeat
        case let .newRelease(artist): DulcetStrings.homePickNewFrom(artist)
        case .hearTheRest: DulcetStrings.homeHearTheRest
        }
    }
}

/// One large card at the top of Listen Now. A mix plays its tracks and opens its shelf; a
/// collection plays and opens the album or playlist it is.
struct DulcetListenNowPick: Identifiable, Hashable, Sendable {
    enum Content: Hashable, Sendable {
        case mix(DulcetListenNowShelf, [DulcetReaderItem])
        case collection(DulcetReaderItem)
    }

    let reason: DulcetListenNowPickReason
    let title: String
    let subtitle: String
    let content: Content

    var id: String {
        switch content {
        case let .mix(shelf, _): "mix.\(shelf.rawValue)"
        case let .collection(item): "\(item.kind.rawValue).\(item.id.rawID)"
        }
    }

    /// Up to four distinct covers: a mix shows the albums it draws from, a collection its own.
    var artworks: [DulcetArtwork] {
        switch content {
        case .collection: return mosaicCandidates
        case let .mix(_, tracks):
            let artworks = DulcetPlaylistPresentation.mosaicCovers(from: mosaicCandidates, withoutPicture: [])
            if artworks.isEmpty, let first = tracks.first { return [first.artwork] }
            return artworks.count == 4 ? Array(artworks) : Array(artworks.prefix(1))
        }
    }

    /// The covers the card shows: four, or the first that has a picture alone where fewer have one.
    func covers(withoutPicture: Set<DulcetArtworkReference>) -> [DulcetArtwork] {
        let mosaic = DulcetPlaylistPresentation.mosaicCovers(from: mosaicCandidates, withoutPicture: withoutPicture)
        return mosaic.count == 4 ? mosaic : Array((mosaic.isEmpty ? artworks : mosaic).prefix(1))
    }

    /// The distinct album covers a mix's mosaic draws from, more than the four it shows, so a
    /// cover the server has no picture for can give its tile to the next one.
    var mosaicCandidates: [DulcetArtwork] {
        switch content {
        case let .collection(item): return [item.artwork]
        case let .mix(_, tracks):
            return DulcetPlaylistPresentation.mosaicCandidates(in: tracks)
        }
    }

    var playableMixTracks: [DulcetTrack] {
        guard case let .mix(_, tracks) = content else { return [] }
        return tracks.filter { !$0.isUnavailableOffline }.compactMap(\.playableTrack)
    }

    /// The page the card opens.
    var route: DulcetReaderRoute? {
        switch content {
        case let .mix(shelf, _): .mix(shelf)
        case let .collection(item): item.route
        }
    }
}

/// Which shelves become Top Picks, and in what order. Pure, so the choice is pinned by tests.
///
/// The cards come only from shelves that drew something: Dulcet Server's own Home answers every
/// shelf; a plain OpenSubsonic server answers recent, heavy rotation, new, favourites and a
/// similar-songs station, and the hero is built from those. A listener with no history and a
/// server with nothing personal gets no hero at all, never a card dressed up from random music.
enum DulcetListenNowPicks {
    /// Enough to page through, few enough that each still means something.
    static let maximum = 6
    /// A mix shorter than this is not worth a card of its own.
    static let minimumMixTracks = 3

    /// The shelves the first cards are made of. Once they have answered the row can go up: every
    /// later answer only adds a card at its end.
    static func leadIsDecided(_ answered: Set<DulcetListenNowShelf>) -> Bool {
        answered.isSuperset(of: [.hearTheRest, .recent, .dailyMix, .recentPlaylists])
    }

    /// `savedSongs` counts the Library's songs on each Hear the Rest album, by the album's id.
    /// `answered` names the shelves that have answered, nil for all: the row stops before the first
    /// card a shelf still to come could make or change.
    static func plan(_ shelves: [DulcetListenNowShelf: [DulcetReaderItem]],
                     savedSongs: [String: Int] = [:],
                     answered: Set<DulcetListenNowShelf>? = nil) -> [DulcetListenNowPick] {
        func isKnown(_ sources: DulcetListenNowShelf...) -> Bool { answered?.isSuperset(of: sources) ?? true }
        var picks: [DulcetListenNowPick] = []
        func row() -> [DulcetListenNowPick] { Array(picks.prefix(maximum)) }
        var usedCollections = Set<DulcetProviderItemID>()

        func mix(_ shelf: DulcetListenNowShelf, reason: (([DulcetReaderItem]) -> DulcetListenNowPickReason?)? = nil) {
            let tracks = (shelves[shelf] ?? []).filter { $0.kind == .track }
            guard tracks.count >= minimumMixTracks else { return }
            let chosen = reason?(tracks) ?? .madeForYou
            picks.append(DulcetListenNowPick(
                reason: chosen,
                title: mixTitle(shelf, tracks: tracks),
                subtitle: artistsLine(tracks),
                content: .mix(shelf, tracks)
            ))
        }
        func collection(_ shelf: DulcetListenNowShelf, reason: DulcetListenNowPickReason) {
            let candidates = (shelves[shelf] ?? []).filter { ($0.kind == .album || $0.kind == .playlist) }
            guard let item = candidates.first(where: { !usedCollections.contains($0.id) }) else { return }
            usedCollections.insert(item.id)
            picks.append(DulcetListenNowPick(
                reason: reason,
                title: item.displayTitle,
                subtitle: item.kind == .playlist ? (item.owner ?? String()) : (item.artistName ?? String()),
                content: .collection(item)
            ))
        }

        // The album they know part of leads, then the mix made from their own taste; then the music
        // they were last in the middle of, something new from an artist they play, and the stations
        // named after what they play.
        guard isKnown(.hearTheRest, .recent) else { return row() }
        let unfinished = (shelves[.hearTheRest] ?? []).filter { $0.kind == .album }
        // Recently Played opens on the latest album just below, so another one leads when it can.
        let latest = shelves[.recent]?.first?.id
        if let item = unfinished.first(where: { $0.id != latest }) ?? unfinished.first {
            usedCollections.insert(item.id)
            let artist = item.artistName ?? String()
            let saved = savedSongs[item.id.rawID].flatMap { count in
                item.songCount.flatMap { count < $0 ? DulcetStrings.homeSongsSaved(count, of: $0) : nil }
            }
            picks.append(DulcetListenNowPick(reason: .hearTheRest, title: item.displayTitle,
                subtitle: saved.map { DulcetStrings.homePickSongsSaved(artist, $0) } ?? artist,
                content: .collection(item)))
        }
        guard isKnown(.dailyMix) else { return row() }
        mix(.dailyMix)
        guard isKnown(.recentPlaylists) else { return row() }
        if shelves[.recent]?.isEmpty == false {
            collection(.recent, reason: .jumpBackIn)
        } else {
            collection(.recentPlaylists, reason: .jumpBackIn)
        }
        guard isKnown(.newReleases, .frequent, .rediscover, .because1, .because2, .because3) else { return row() }
        let played = playedArtists(shelves)
        if let item = shelves[.newReleases]?.first(where: { item in
            item.kind == .album && !usedCollections.contains(item.id) && item.artistID.map { played.contains($0.rawID) } == true
        }), let artist = item.artistName {
            usedCollections.insert(item.id)
            picks.append(DulcetListenNowPick(reason: .newRelease(artist: artist), title: item.displayTitle,
                subtitle: artist, content: .collection(item)))
        }
        guard isKnown(.artistStation) else { return row() }
        mix(.artistStation) { tracks in stationArtist(tracks).map { .becauseYouPlay(artist: $0) } }
        collection(.rediscover, reason: .rediscover)
        guard isKnown(.genreStation) else { return row() }
        mix(.genreStation) { tracks in stationGenre(tracks).map { .becauseYouLove(genre: $0) } }
        guard isKnown(.favourites) else { return row() }
        mix(.favourites)
        collection(.frequent, reason: .onRepeat)
        return row()
    }

    /// A server that has no stations of its own draws the songs of one at random for every reading: the
    /// same artists in another order, now and then one more or fewer. That is the same card. It keeps
    /// the songs it was put up with until a reading is mostly about other artists.
    static func keepingStations(_ shown: [DulcetListenNowPick], in next: [DulcetListenNowPick]) -> [DulcetListenNowPick] {
        next.map { pick in
            guard case let .mix(shelf, tracks) = pick.content, [.artistStation, .genreStation].contains(shelf),
                  let held = shown.first(where: { $0.id == pick.id }), case let .mix(_, heldTracks) = held.content
            else { return pick }
            let before = Set(heldTracks.compactMap(\.artistName)), now = Set(tracks.compactMap(\.artistName))
            guard before.intersection(now).count * 2 > before.union(now).count else { return pick }
            let fresh = Dictionary(tracks.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
            return DulcetListenNowPick(reason: held.reason, title: held.title, subtitle: held.subtitle,
                                       content: .mix(shelf, heldTracks.map { fresh[$0.id] ?? $0 }))
        }
    }

    /// The albums Home has already shown by the time Hear the Rest or Heavy Rotation comes: every Top
    /// Pick, and the two that each of those shelves above it opens on. Other shelves keep their own order.
    static func shownAbove(_ shelf: DulcetListenNowShelf, picks: [DulcetListenNowPick],
                           shelves: [DulcetListenNowShelf: [DulcetReaderItem]]) -> Set<DulcetProviderItemID> {
        guard shelf == .hearTheRest || shelf == .frequent else { return [] }
        var shown = Set((shelves[.recent] ?? []).prefix(2).map(\.id)).union(picks.compactMap { pick in
            if case let .collection(item) = pick.content { item.id } else { nil }
        })
        if shelf == .frequent {
            shown.formUnion(arranged(shelves[.hearTheRest] ?? [], shownAbove: shown).prefix(2).map(\.id))
        }
        return shown
    }

    /// The same items with those the page has already shown after the rest.
    static func arranged(_ items: [DulcetReaderItem], shownAbove: Set<DulcetProviderItemID>) -> [DulcetReaderItem] {
        items.filter { !shownAbove.contains($0.id) } + items.filter { shownAbove.contains($0.id) }
    }

    /// The artists the personal shelves are made of: what they play, and who "Because You Play" names.
    private static func playedArtists(_ shelves: [DulcetListenNowShelf: [DulcetReaderItem]]) -> Set<String> {
        var artists = Set<String>()
        for shelf in [DulcetListenNowShelf.recent, .frequent, .rediscover, .hearTheRest] {
            artists.formUnion((shelves[shelf] ?? []).compactMap(\.artistID?.rawID))
        }
        for shelf in [DulcetListenNowShelf.because1, .because2, .because3] {
            if let seed = shelf.seedArtist(in: shelves[shelf] ?? []) { artists.insert(seed.id.rawID) }
        }
        return artists
    }

    /// The one artist every track of a station shares, or nil when it mixes artists (a plain
    /// server's similar-songs station does).
    static func stationArtist(_ tracks: [DulcetReaderItem]) -> String? {
        shared(tracks.map(\.artistName))
    }

    /// The one genre every track of a station shares, or nil.
    static func stationGenre(_ tracks: [DulcetReaderItem]) -> String? {
        shared(tracks.map(\.genre))
    }

    /// A shelf's heading, named after what it is drawn from when that is one artist or genre:
    /// "More from Pavement" says more than "From Your Artists".
    static func shelfTitle(_ shelf: DulcetListenNowShelf, items: [DulcetReaderItem]) -> String {
        switch shelf {
        case .artistStation:
            stationArtist(items).map(DulcetStrings.homeMoreFrom) ?? shelf.title
        case .genreStation:
            stationGenre(items).map(DulcetStrings.homeMoreGenre) ?? shelf.title
        case .because1, .because2, .because3:
            shelf.seedArtist(in: items).map { DulcetStrings.homeBecauseYouPlay($0.displayTitle) } ?? shelf.title
        default:
            shelf.title
        }
    }

    /// What a shelf's songs are called as a mix: on its card, on the page the card opens, and in the player while they play.
    static func mixTitle(_ shelf: DulcetListenNowShelf, tracks: [DulcetReaderItem]) -> String {
        switch shelf {
        case .artistStation: stationArtist(tracks).map(DulcetStrings.homeArtistMix) ?? shelf.title
        case .genreStation: stationGenre(tracks).map(DulcetStrings.homeGenreMix) ?? shelf.title
        case .favourites: DulcetStrings.homeFavouritesMix
        default: shelf.title
        }
    }

    /// The first few artists a mix plays, most frequent first, as a listener reads them.
    static func artistsLine(_ tracks: [DulcetReaderItem]) -> String {
        var counts: [String: Int] = [:]
        var order: [String] = []
        for name in tracks.compactMap(\.artistName) where !name.isEmpty {
            if counts[name] == nil { order.append(name) }
            counts[name, default: 0] += 1
        }
        let ranked = order.enumerated()
            .sorted { lhs, rhs in
                let (l, r) = (counts[lhs.element]!, counts[rhs.element]!)
                return l != r ? l > r : lhs.offset < rhs.offset
            }
            .map(\.element)
        switch ranked.count {
        case 0: return String()
        case 1...3: return ListFormatter.localizedString(byJoining: ranked)
        default: return DulcetStrings.homeArtistsAndMore(ranked.prefix(3).joined(separator: ", "))
        }
    }

    private static func shared(_ values: [String?]) -> String? {
        guard let first = values.first.flatMap({ $0 }), !first.isEmpty,
              values.allSatisfy({ $0 == first }) else { return nil }
        return first
    }
}
#endif
