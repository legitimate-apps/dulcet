import Foundation
import Testing
@testable import DulcetKit

/// Siri writes down what it hears. Nobody sees a wrong song coming, and a driver can't correct it.
@Suite struct SpokenMusicTests {
    private static func match(_ kind: DulcetSpokenRequest.Kind, _ title: String, _ artist: String? = nil, own: Bool = false) -> DulcetSpokenMatch {
        .init(kind: kind, id: .init(providerInstanceID: "p", rawID: "\(kind)-\(title)-\(artist ?? "")"), title: title, artist: artist, isOwn: own)
    }

    private static let library: [DulcetSpokenMatch] = [
        match(.artist, "Johnny Cash"), match(.artist, "Kali Uchis"), match(.artist, "The Beatles"), match(.artist, "Beyoncé"),
        match(.artist, "AC/DC"), match(.artist, "Tyler, the Creator"), match(.artist, "Sade"), match(.artist, "50 Cent"),
        match(.artist, "Gorillaz"), match(.artist, "Guns N’ Roses"), match(.artist, "John Mayer"), match(.artist, "Jon Bellion"),
        match(.song, "Hurt", "Nine Inch Nails"), match(.song, "Hurt", "Johnny Cash"), match(.song, "Ring of Fire", "Johnny Cash"),
        match(.song, "Stand by Me", "Ben E. King"), match(.song, "Thriller", "Michael Jackson"), match(.song, "Yesterday - Remastered 2009", "The Beatles"),
        match(.album, "Thriller", "Michael Jackson"), match(.album, "Black", "Dierks Bentley"), match(.album, "The Black Album", "Jay-Z"), match(.album, "Abbey Road", "The Beatles"),
        match(.album, "Red Moon in Venus", "Kali Uchis"), match(.playlist, "Road Trip", own: true), match(.playlist, "Road Trip 2024"),
        match(.playlist, "Christmas Mix"), match(.genre, "Jazz"), match(.genre, "Hip-Hop")
    ]

    @Test(arguments: [
        ("Johnny Cash", "artist-Johnny Cash-"), ("some Johnny Cash", "artist-Johnny Cash-"), ("songs by Johnny Cash", "artist-Johnny Cash-"),
        ("Jonny Cash", "artist-Johnny Cash-"), ("Play Johnny Cash in Dulcet DEV", "artist-Johnny Cash-"), ("Johnny Cache", "artist-Johnny Cash-"), ("Kali Uchi's", "artist-Kali Uchis-"),
        ("Cali Uchis", "artist-Kali Uchis-"), ("Beatles", "artist-The Beatles-"), ("beyonce", "artist-Beyoncé-"), ("ACDC", "artist-AC/DC-"),
        ("Tyler the Creator", "artist-Tyler, the Creator-"), ("fifty cent", "artist-50 Cent-"), ("Guns and Roses", "artist-Guns N’ Roses-"),
        ("gorillas", "artist-Gorillaz-"), ("Hurt by Johnny Cash", "song-Hurt-Johnny Cash"), ("Hurt Johnny Cash", "song-Hurt-Johnny Cash"),
        ("the song Hurt by Nine Inch Nails", "song-Hurt-Nine Inch Nails"), ("Ring of fire", "song-Ring of Fire-Johnny Cash"),
        ("Stand by Me", "song-Stand by Me-Ben E. King"), ("Stand by Me by Ben E King", "song-Stand by Me-Ben E. King"),
        ("Thriller", "song-Thriller-Michael Jackson"), ("the album Thriller", "album-Thriller-Michael Jackson"),
        ("Yesterday by the Beatles", "song-Yesterday - Remastered 2009-The Beatles"), ("the Black Album", "album-The Black Album-Jay-Z"),
        ("Abby Road", "album-Abbey Road-The Beatles"), ("Abbey Road by The Beatles", "album-Abbey Road-The Beatles"),
        ("red moon and Venus", "album-Red Moon in Venus-Kali Uchis"), ("my road trip playlist", "playlist-Road Trip-"),
        ("road trip", "playlist-Road Trip-"), ("Christmas mix", "playlist-Christmas Mix-"), ("some jazz", "genre-Jazz-"), ("hip hop music", "genre-Hip-Hop-")
    ])
    func whatWasHeardFindsWhatWasMeant(heard: String, expected: String) {
        guard case let .music(requests) = DulcetSpokenWish(heard) else { return #expect(Bool(false), "no name in it") }
        #expect(DulcetSpokenMatching.best(for: requests, among: Self.library)?.match.id.rawID == expected)
    }

    @Test(arguments: ["Taylor Swift", "Metallica", "Bohemian Rhapsody", "Bad Bunny", "Hello by Adele", "my gym playlist"])
    func whatIsNotThereFindsNothing(heard: String) {
        guard case let .music(requests) = DulcetSpokenWish(heard) else { return #expect(Bool(false), "no name in it") }
        #expect(DulcetSpokenMatching.best(for: requests, among: Self.library)?.match.title == nil)
    }

    @Test @MainActor func anArtistGivenSeparatelyGetsAChanceOnTheServerBeforeTheTitleAloneWins() async throws {
        let versions = Self.library.filter { $0.title == "Hurt" }
        let local = Self.match(.song, "Hurt", versions[0].artist, own: true)
        let looking = DulcetSpokenLooking([.init(name: "Hurt", artist: versions[1].artist, kind: .song), .init(name: "Hurt")],
                                          session: DulcetLibrarySession(factory: nil), deadline: .now + .seconds(1))
        looking.know([local])
        let early = try await looking.answer(atLeast: DulcetSpokenMatching.accepted)
        #expect(early == nil)
        #expect(looking.fallback == local)
        looking.know(Self.library)
        let found = try await looking.answer(atLeast: DulcetSpokenMatching.certain)
        #expect(found == versions[1])
    }

    @Test func wishesWithoutAName() {
        #expect(DulcetSpokenWish("some music") == .anything)
        #expect(DulcetSpokenWish("Play something in Dulcet") == .anything)
        #expect(DulcetSpokenWish("Dulcet") == .anything)
        #expect(DulcetSpokenWish.withoutAppName("johnny cash, dulcet dev") == "johnny cash")
        #expect(DulcetSpokenWish("My favorite songs.") == .favourites)
        #expect(DulcetSpokenWish("my library") == .library)
        #expect(DulcetSpokenWish("more like this") == .similar)
    }
}
