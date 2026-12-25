import CoreGraphics
import Foundation
import Testing
@testable import DulcetKit

@MainActor
struct ListenNowTests {
    @Test func homeIsTheFirstDestinationAndQueriesUseTheCoreShelfSeam() {
        #expect(DulcetSidebarDestination.allCases.first == .listenNow)
        #expect(Set(DulcetListenNowShelf.allCases.map(\.rawValue)).count == DulcetListenNowShelf.allCases.count)
        for shelf in DulcetListenNowShelf.allCases {
            let request = DulcetLibraryQuery.listenNow(shelf).request
            #expect(request.kind == "listenNow")
            #expect(request.listType == shelf.rawValue)
        }
    }

    @Test func aSelectedSongOrArtistSuppliesTheStationSeed() {
        let seed = DulcetProviderItemID(providerInstanceID: "server", rawID: "opaque/song")
        let request = DulcetLibraryQuery.listenNowStation(seed).request
        #expect(request.kind == "listenNow")
        #expect(request.listType == "artistStation")
        #expect(request.rawID == "opaque/song")
    }
}

// MARK: - Top Picks

private func album(_ id: String, _ title: String, artist: String = "Pavement") -> DulcetReaderItem {
    DulcetReaderItem(kind: "album", providerInstanceID: "server", rawID: id, title: title, artistName: artist,
        artistRawID: "ar-\(artist)", albumTitle: nil, albumRawID: nil, year: 1997, genre: nil,
        durationMilliseconds: nil, songCount: 12, albumCount: nil, discNumber: nil, trackNumber: nil,
        sourceContainer: nil, artworkKey: "al-\(id)", owner: nil, favourite: nil, rating: nil, playCount: nil,
        playability: nil, detailComplete: false, metadataMissing: false)!
}

private func playlist(_ id: String, _ title: String) -> DulcetReaderItem {
    DulcetReaderItem(kind: "playlist", providerInstanceID: "server", rawID: id, title: title, artistName: nil,
        artistRawID: nil, albumTitle: nil, albumRawID: nil, year: nil, genre: nil, durationMilliseconds: nil,
        songCount: 14, albumCount: nil, discNumber: nil, trackNumber: nil, sourceContainer: nil,
        artworkKey: "pl-\(id)", owner: "listener", favourite: nil, rating: nil, playCount: nil, playability: nil,
        detailComplete: false, metadataMissing: false)!
}

private func track(_ id: String, artist: String = "Pavement", genre: String? = "Indie Rock", albumID: String? = nil,
                   playability: String? = "streamable") -> DulcetReaderItem {
    DulcetReaderItem(kind: "track", providerInstanceID: "server", rawID: id, title: "Song \(id)", artistName: artist,
        artistRawID: "ar-\(artist)", albumTitle: "Album", albumRawID: albumID ?? "al-\(id)", year: nil, genre: genre,
        durationMilliseconds: 180_000, songCount: nil, albumCount: nil, discNumber: 1, trackNumber: 1,
        sourceContainer: "flac", artworkKey: "al-\(albumID ?? id)", owner: nil, favourite: nil, rating: nil,
        playCount: nil, playability: playability, detailComplete: true, metadataMissing: false)!
}

@MainActor
struct ListenNowTopPicksTests {
    /// A Dulcet Server Home answers every shelf: the mix leads, the album last played follows,
    /// then the stations named after what the listener plays, then rediscovery and the rest.
    @Test func everyShelfOrdersThePicksAsTheListenerReadsThem() {
        let daily = (1...6).map { track("d\($0)", artist: $0.isMultiple(of: 2) ? "Soccer Mommy" : "Pavement") }
        let station = (1...5).map { track("s\($0)") }
        let genre = (1...4).map { track("g\($0)", artist: "Artist \($0)", genre: "Dream Pop") }
        let favourites = (1...3).map { track("f\($0)", artist: "Peach Pit") }
        let picks = DulcetListenNowPicks.plan([
            .recent: [album("a1", "Brighten the Corners"), album("a2", "Crooked Rain")],
            .recentPlaylists: [playlist("p1", "Agent mix")],
            .frequent: [album("a1", "Brighten the Corners"), album("a3", "Wowee Zowee")],
            .rediscover: [album("a5", "Slanted and Enchanted")],
            .dailyMix: daily,
            .favourites: favourites,
            .artistStation: station,
            .genreStation: genre,
        ])
        #expect(picks.map(\.reason) == [
            .madeForYou, .jumpBackIn, .becauseYouPlay(artist: "Pavement"), .rediscover,
            .becauseYouLove(genre: "Dream Pop"), .madeForYou,
        ])
        #expect(picks.count == DulcetListenNowPicks.maximum)
        #expect(picks[0].title == "Daily Mix")
        #expect(picks[0].route == .listenNowShelf(.dailyMix))
        #expect(picks[1].title == "Brighten the Corners")
        #expect(picks[1].route == .album(DulcetProviderItemID(providerInstanceID: "server", rawID: "a1")))
        #expect(picks[2].title == "Pavement Mix")
        #expect(picks[4].title == "Dream Pop Mix")
        #expect(picks[5].title == "Favorites Mix")
        // Six cards are all there is room for: On Repeat falls off the end.
        #expect(!picks.contains { $0.reason == .onRepeat })
    }

    /// One album is one card, even when two shelves carry it: Heavy Rotation's first album is the
    /// one just played, so On Repeat shows the next one.
    @Test func anAlbumAlreadyPickedIsNotPickedTwice() {
        let picks = DulcetListenNowPicks.plan([
            .recent: [album("a1", "Brighten the Corners")],
            .frequent: [album("a1", "Brighten the Corners"), album("a3", "Wowee Zowee")],
        ])
        #expect(picks.map(\.title) == ["Brighten the Corners", "Wowee Zowee"])
        #expect(picks.map(\.reason) == [.jumpBackIn, .onRepeat])
        #expect(Set(picks.map(\.id)).count == picks.count)
    }

    /// A plain OpenSubsonic server has no daily mix, rediscovery or genre profile, and its station
    /// is similar songs by many artists: the hero is still made from what it does answer, and the
    /// station is never credited to one artist it is not about.
    @Test func aPlainServerStillGetsAHeroFromWhatItAnswers() {
        let similar = [track("x1", artist: "Silver Jews"), track("x2", artist: "Built to Spill"),
                       track("x3", artist: "Silver Jews")]
        let picks = DulcetListenNowPicks.plan([
            .recent: [album("a1", "Brighten the Corners")],
            .frequent: [album("a2", "Crooked Rain")],
            .artistStation: similar,
        ])
        #expect(picks.map(\.reason) == [.jumpBackIn, .madeForYou, .onRepeat])
        #expect(picks[1].title == DulcetListenNowShelf.artistStation.title)
        #expect(picks[1].subtitle == "Silver Jews and Built to Spill")
    }

    /// No history, nothing personal: no hero at all rather than random music called a pick. A
    /// short mix is not a card either.
    @Test func nothingPersonalMeansNoHero() {
        #expect(DulcetListenNowPicks.plan([:]).isEmpty)
        #expect(DulcetListenNowPicks.plan([.dailyMix: [track("1"), track("2")]]).isEmpty)
        #expect(DulcetListenNowPicks.plan([.random: [album("r1", "Random")]]).isEmpty)
    }

    @Test func offlineMixKeepsItsCollageAndOnlyPlaysAvailableTracks() throws {
        let online = (1...4).map { track("\($0)", albumID: "album\($0)") }
        let offline = (1...4).map {
            track("\($0)", albumID: "album\($0)", playability: $0 == 3 ? "downloaded" : "unavailableOffline")
        }
        let onlinePick = try #require(DulcetListenNowPicks.plan([.dailyMix: online]).first)
        let offlinePick = try #require(DulcetListenNowPicks.plan([.dailyMix: offline]).first)
        #expect(onlinePick.artworks.count == 4)
        #expect(offlinePick.artworks == onlinePick.artworks)
        #expect(offlinePick.playableMixTracks.map(\.id.rawID) == ["3"])
        let noneAvailable = (1...4).map { track("\($0)", albumID: "album\($0)", playability: "unavailableOffline") }
        let coldPick = try #require(DulcetListenNowPicks.plan([.dailyMix: noneAvailable]).first)
        #expect(coldPick.artworks == onlinePick.artworks)
        #expect(coldPick.playableMixTracks.isEmpty)
    }

    /// What was just added, and what the server has for everyone, are New's; Home's picks never use them.
    @Test func homePicksLeaveTheServersOwnShelvesToNew() {
        #expect(DulcetListenNowPicks.plan([.newest: [album("a4", "Terror Twilight")],
            .essentials: [album("a5", "OK Computer")], .christmas: [album("a6", "Noel")]]).isEmpty)
    }

    /// An album the Library has part of leads, unless it is the one Recently Played opens on.
    @Test func hearTheRestLeadsWithAnAlbumRecentlyPlayedDoesNotOpenOn() {
        let first = album("a1", "Brighten the Corners"), second = album("a2", "Crooked Rain")
        let picks = DulcetListenNowPicks.plan([.hearTheRest: [first, second], .recent: [first]], savedSongs: ["a2": 3])
        #expect(picks.map(\.reason) == [.hearTheRest, .jumpBackIn])
        #expect(picks.map(\.title) == ["Crooked Rain", "Brighten the Corners"])
        #expect(picks[0].subtitle.contains("3") && picks[0].subtitle.contains("12"))
        #expect(DulcetListenNowPicks.plan([.hearTheRest: [first], .recent: [first]]).first?.title == "Brighten the Corners")
        let spit = album("a7", "Spit"), later = album("a8", "Later"), third = album("a3", "Wowee Zowee")
        let shelves: [DulcetListenNowShelf: [DulcetReaderItem]] =
            [.recent: [first, spit, later], .hearTheRest: [first, second, third]]
        #expect(DulcetListenNowPicks.shownAbove(.hearTheRest, picks: picks, shelves: shelves) == Set([first.id, second.id, spit.id]))
        // Heavy Rotation comes after Hear the Rest has opened on the third.
        let above = DulcetListenNowPicks.shownAbove(.frequent, picks: picks, shelves: shelves)
        #expect(DulcetListenNowPicks.arranged([first, later, third], shownAbove: above).map(\.id.rawID) == ["a8", "a1", "a3"])
        #expect(DulcetListenNowPicks.shownAbove(.rediscover, picks: picks, shelves: shelves).isEmpty)
    }

    /// A recently played playlist stands in for Jump Back In when no album has been played.
    @Test func aPlaylistCanBeJumpedBackInto() {
        let picks = DulcetListenNowPicks.plan([.recentPlaylists: [playlist("p1", "Agent mix")]])
        #expect(picks.map(\.title) == ["Agent mix"])
        #expect(picks.first?.route == .playlist(DulcetProviderItemID(providerInstanceID: "server", rawID: "p1")))
    }

    /// A mix's cover is four of its albums when it draws on four, and otherwise its first.
    @Test func aMixShowsFourOfItsAlbums() {
        let four = (1...5).map { track("t\($0)", albumID: "al\($0)") }
        let pick = DulcetListenNowPicks.plan([.dailyMix: four]).first
        #expect(pick?.artworks.count == 4)
        let sameAlbum = (1...5).map { track("t\($0)", albumID: "al1") }
        #expect(DulcetListenNowPicks.plan([.dailyMix: sameAlbum]).first?.artworks.count == 1)
    }

    @Test func artistsLineRanksByHowOftenEachPlays() {
        let tracks = ["A", "B", "B", "C", "D", "D", "D"].enumerated().map { track("\($0.offset)", artist: $0.element) }
        #expect(DulcetListenNowPicks.artistsLine(tracks) == "D, B, A and more")
        #expect(DulcetListenNowPicks.artistsLine([]) == "")
    }

    @Test func stationShelvesAreNamedAfterWhatTheyPlay() {
        #expect(DulcetListenNowPicks.shelfTitle(.artistStation, items: [track("1"), track("2")]) == "More from Pavement")
        #expect(DulcetListenNowPicks.shelfTitle(.genreStation, items: [track("1"), track("2")]) == "More Indie Rock")
        let mixed = [track("1", artist: "A", genre: "Rock"), track("2", artist: "B", genre: "Pop")]
        #expect(DulcetListenNowPicks.shelfTitle(.artistStation, items: mixed) == DulcetListenNowShelf.artistStation.title)
        #expect(DulcetListenNowPicks.shelfTitle(.genreStation, items: mixed) == DulcetListenNowShelf.genreStation.title)
        #expect(DulcetListenNowPicks.shelfTitle(.recent, items: [album("a", "A")]) == DulcetListenNowShelf.recent.title)
    }

    @Test func heroMotionIsBounded() {
        typealias M = DulcetListenNowHeroMetrics
#if os(iOS)
        // One card and a peek of the next on a phone; never a wall-to-wall card on a wide page.
        let phone: CGFloat = M.cardWidth(pageWidth: 402, inset: 20)
        #expect(phone > 200 && phone < 402 * 0.65)
        #expect(abs(M.cardWidth(pageWidth: 414, inset: 20) - 255) < 0.1)
#endif
#if !os(tvOS)
        #expect(M.cardWidth(pageWidth: 1200, inset: 40) == M.maximumCardWidth)
#endif
        // Resting: drawn as laid out.
        #expect(M.stretchScale(offset: 0) == 1)
        #expect(M.scrolledOpacity(offset: 0) == 1)
        // Pulled: grows; scrolled: never shrinks below its size, fades but never vanishes.
        #expect(M.stretchScale(offset: 100) > 1)
        #expect(M.stretchScale(offset: -300) == 1)
        #expect(M.scrolledOpacity(offset: -200) < 1)
        #expect(M.scrolledOpacity(offset: -10_000) == 0.25)
        #expect(M.scrolledOpacity(offset: 80) == 1)
    }
}

#if !os(tvOS)
@MainActor
struct StorefrontCardTests {
    private let answered: [DulcetListenNowShelf: DulcetShelfOutcome] =
        [.newReleases: .shown, .essentials: .shown, .christmas: .shown]

    /// Three new releases, one to meet and one for the season, and no album or artist twice. A shelf asked more than
    /// once about the same album must still give the same answer: that crashed the page once.
    @Test func cardsComeFromThreeShelvesAndNeverRepeatAnAlbum() {
        let releases = (1...6).map { album("n\($0)", "New \($0)", artist: "n\($0)") }
        let cards = DulcetStorefrontCard.plan([
            .newReleases: releases, .essentials: [releases[0], album("e1", "OK Computer", artist: "e1")],
            .christmas: [album("c1", "Noel", artist: "c1"), album("c2", "Joy", artist: "c2")], .newest: [album("j1", "Added", artist: "j1")],
        ], outcomes: answered)
        #expect(cards.map(\.id.rawID) == ["n1", "n2", "n3", "e1", "c1"])
        #expect(cards.map(\.shelf) == [.newReleases, .newReleases, .newReleases, .essentials, .christmas])
    }

    /// A card is the artist's photo: two by one artist side by side were the same picture twice.
    @Test func noTwoCardsAreByOneArtist() {
        let shelves: [DulcetListenNowShelf: [DulcetReaderItem]] = [
            .newReleases: [album("n1", "One", artist: "A"), album("n2", "Two", artist: "A"), album("n3", "Three", artist: "B")],
            .essentials: [album("e1", "Four", artist: "B"), album("e2", "Five", artist: "C")],
            .christmas: [album("c1", "Snow", artist: "C")],
        ]
        #expect(DulcetStorefrontCard.plan(shelves, outcomes: answered).map(\.id.rawID) == ["n1", "n3", "e2"])
        #expect(DulcetStorefrontCard.shownAbove(.newReleases, cards: [], shelves: shelves).map(\.rawID).sorted() == ["n1", "n3"])
    }

    /// "From artists you already have", and not on the server: anything else, or a server that doesn't say, is left out.
    @Test func notOnYourServerKeepsItsPromise() {
        func release(_ id: String, _ status: String, held: Bool = false) -> DulcetDiscoverItem {
            DulcetDiscoverItem(id: id, kind: "album", title: id,
                availability: .init(status: status, completeness: "known"), artistHeld: held)
        }
        #expect(DulcetDiscoverShelf.newReleases.shown([
            release("wanted", "notHeld", held: true), release("already here", "held", held: true),
            release("some songs here", "partlyHeld", held: true), release("somebody else's", "notHeld"),
        ]).map(\.id) == ["wanted"])
        #expect(DulcetDiscoverShelf.newReleases.shown([release("older server", "notHeld")]).isEmpty)
    }

    /// Three shelves once opened on the same three records. A card's album goes last in New Releases and
    /// Just Added, and so does what New Releases then opens on in Just Added. Nothing is dropped.
    @Test func theCardsAlbumsGoLastInTheShelvesUnderThem() {
        let releases = (1...6).map { album("n\($0)", "New \($0)", artist: "n\($0)") }
        let shelves: [DulcetListenNowShelf: [DulcetReaderItem]] = [.newReleases: releases, .newest: releases]
        func order(_ shelf: DulcetListenNowShelf, _ cards: [DulcetStorefrontCard]) -> [String] {
            DulcetListenNowPicks.arranged(releases, shownAbove: DulcetStorefrontCard.shownAbove(shelf, cards: cards, shelves: shelves)).map(\.id.rawID)
        }
        // The same before the cards are up and after, so no shelf changes under the listener.
        for cards in [[], DulcetStorefrontCard.plan(shelves, outcomes: answered)] {
            #expect(order(.newReleases, cards) == ["n4", "n5", "n6", "n1", "n2", "n3"])
            #expect(order(.newest, cards) == ["n6", "n1", "n2", "n3", "n4", "n5"])
        }
        #expect(DulcetStorefrontCard.shownAbove(.hiRes, cards: [], shelves: shelves).isEmpty)
    }

    @Test func theNewestReleasesCardsWaitForNoOtherShelf() {
        #expect(DulcetStorefrontCard.plan([.essentials: [album("e1", "Old", artist: "e1")]], outcomes: [.essentials: .shown]).isEmpty)
        // The new releases don't wait for the others, which only join after them, in their own order.
        let all: [DulcetListenNowShelf: [DulcetReaderItem]] = [.newReleases: [album("n1", "New", artist: "n1")],
            .essentials: [album("e1", "Old", artist: "e1")], .christmas: [album("c1", "Snow", artist: "c1")]]
        func cards(_ known: DulcetListenNowShelf...) -> [String] {
            DulcetStorefrontCard.plan(all, outcomes: Dictionary(uniqueKeysWithValues: known.map { ($0, .shown) })).map(\.id.rawID)
        }
        #expect(cards(.newReleases) == ["n1"] && cards(.newReleases, .christmas) == ["n1"])
        #expect(cards(.newReleases, .essentials) == ["n1", "e1"])
        #expect(cards(.newReleases, .essentials, .christmas) == ["n1", "e1", "c1"])
    }

    /// A server without those shelves still opens New on what was just added to it.
    @Test func anOlderServerGetsCardsFromWhatWasAdded() {
        let none: [DulcetListenNowShelf: DulcetShelfOutcome] = [.newReleases: .empty, .essentials: .empty, .christmas: .empty]
        let added = (1...5).map { album("j\($0)", "Added \($0)", artist: "j\($0)") }
        let cards = DulcetStorefrontCard.plan([.newest: added, .random: [added[0], album("r1", "Any", artist: "r1")]], outcomes: none)
        #expect(cards.map(\.id.rawID) == ["j1", "j2", "j3", "r1"])
        #expect(DulcetStorefrontCard.plan([:], outcomes: none).isEmpty)
    }

    /// Within its shelf an artist with a photo comes first, one not yet known next, one without last.
    @Test func photosLeadWithinTheirOwnShelf() {
        let cards = DulcetStorefrontCard.plan([
            .newReleases: (1...3).map { album("n\($0)", "New \($0)", artist: "n\($0)") }, .essentials: [album("e1", "OK Computer", artist: "e1")],
        ], outcomes: answered)
        let photos = [cards[0].id: false, cards[2].id: true, cards[3].id: true]
        #expect(DulcetStorefrontCard.leadingWithPhotos(cards, photos: photos).map(\.id.rawID) == ["n3", "n2", "n1", "e1"])
    }

    @Test func releaseDaysReadAsTheListenerSaysThem() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try #require(TimeZone(identifier: "UTC"))
        calendar.locale = Locale(identifier: "en_US")
        let now = try #require(calendar.date(from: DateComponents(year: 2026, month: 12, day: 19)))
        func line(_ value: String?) -> String? { DulcetReleaseDay.line(value, now: now, calendar: calendar) }
        #expect(line("2026-12-04") == "Released Dec 4")
        #expect(line("2027-01-08") == "Out Jan 8, 2027")
        #expect(line("2025-03-02") == "Released Mar 2, 2025")
        #expect(line("2026") == nil && line(nil) == nil && line("") == nil)
    }
}
#endif
