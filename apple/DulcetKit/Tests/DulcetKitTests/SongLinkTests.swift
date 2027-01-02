import Foundation
import Testing
@testable import DulcetKit

struct SongLinkTests {
    @Test func collectionsTravelOnlyInTheFragment() throws {
        let group = "8f3471b5-7e6a-48da-86a9-c1c07a0f47ae"
        let album = try #require(DulcetSongLink(title: "A+B", artists: ["One", "Two"], kind: .album,
                                                collectionID: "a/3", year: 2020, songCount: 8, releaseGroupID: group))
        let list = try #require(DulcetSongLink(title: "A&B", artists: [], kind: .playlist,
                                               collectionID: "p", songCount: 0, owner: "The DJ"))
        let web = "https://getdulcet.com/song/#v=2&k="
        #expect(album.url(fromDevelopmentApp: false).absoluteString == web + "album&t=A%2BB&a=One&a=Two&y=2020&n=8&i=a%2F3&m=" + group)
        #expect(list.url(fromDevelopmentApp: false).absoluteString == web + "playlist&t=A%26B&o=The%20DJ&n=0&i=p")
        for link in [album, list] { #expect(DulcetSongLink(url: link.url) == link) }
        #expect(DulcetSongLink(url: try #require(URL(string: web + "playlist&t=A"))) == nil)
    }

    @Test func aSongComesBackAsItWasSent() throws {
        let sent = try #require(DulcetSongLink(
            title: "Rock & Roll + 100% #1?", artists: ["Beyoncé", "Sigur Rós"], album: "愛 = 🎵", seconds: 215,
            songID: "tr-9/ä b", recordingID: "8F3471B5-7E6A-48DA-86A9-C1C07A0F47AE"))
        #expect(DulcetSongLink(url: sent.url) == sent)
        let fragment = "#v=1&t=Rock%20%26%20Roll%20%2B%20100%25%20%231%3F&a=Beyonc%C3%A9&a=Sigur%20R%C3%B3s"
            + "&l=%E6%84%9B%20%3D%20%F0%9F%8E%B5&d=215&i=tr-9%2F%C3%A4%20b&m=8f3471b5-7e6a-48da-86a9-c1c07a0f47ae"
        #expect(sent.url(fromDevelopmentApp: false).absoluteString == "https://getdulcet.com/song/" + fragment)
        let long = try #require(DulcetSongLink(title: String(repeating: "🎵", count: 900), artists: []))
        #expect(long.title == String(repeating: "🎵", count: 200))
        #expect(DulcetSongLink(url: long.url) == long)
        #expect(sent.url.query == nil)
        #expect(sent.url(fromDevelopmentApp: true).absoluteString == sent.url.absoluteString + "&x=dev" && DulcetSongLink(url: sent.url(fromDevelopmentApp: true)) == sent)
        for scheme in ["dulcet", "dulcet-dev"] {
            let button = sent.url.absoluteString.replacingOccurrences(of: "https://getdulcet.com/song/", with: "\(scheme)://song/")
            #expect(DulcetSongLink(url: try #require(URL(string: button))) == sent)
        }
    }

    @Test(arguments: [
        "http://getdulcet.com/song/#v=1&t=A", "https://getdulcet.com.example.org/song/#v=1&t=A",
        "https://me@getdulcet.com/song/#v=1&t=A", "https://getdulcet.com:444/song/#v=1&t=A",
        "https://getdulcet.com/support/#v=1&t=A", "https://getdulcet.com/song/?v=1&t=A", "https://getdulcet.com/song/#v=2&t=A",
        "https://getdulcet.com/song/#v=1", "https://getdulcet.com/song/#v=1&t=%20%0A", "dulcet://play/#v=1&t=A", "other://song/#v=1&t=A",
    ])
    func anotherAddressIsNoSong(_ address: String) throws {
        #expect(DulcetSongLink(url: try #require(URL(string: address))) == nil)
    }

    @Test func aHostileLinkIsCutDown() throws {
        let long = String(repeating: "x", count: 900)
        let url = try #require(URL(string: "https://getdulcet.com/song/#v=1&t=%E2%80%AEgnos%0A%00two&a=\(long)&d=-5&i=\(long)&m=nonsense&a=%FF"))
        let link = try #require(DulcetSongLink(url: url))
        #expect(link.title == "gnos two")
        #expect(link.artists.map(\.count) == [200])
        #expect(link.seconds == nil && link.songID == nil && link.recordingID == nil)
        let huge = try #require(URL(string: "https://getdulcet.com/song/#v=1&t=" + String(repeating: "x", count: 9_000)))
        #expect(DulcetSongLink(url: huge) == nil)
    }

#if !os(tvOS)
    /// Two servers can give one id to different songs, and a link can say anything.
    @MainActor @Test func theIDCountsOnlyWithTheSameTitleAndArtist() throws {
        let link = try #require(DulcetSongLink(
            title: "Paper Lanterns", artists: ["Neon Harbor"], album: "Harbor Lights", seconds: 200, songID: "7"))
        let named = try row("7", "Paper Lanterns", "Neon Harbor", album: "Singles")
        let sameAlbum = try row("8", "Paper Lanterns", "Neon Harbor", album: "Harbor Lights")
        let other = try row("7", "Something Else", "Neon Harbor", album: "Harbor Lights")
        #expect(DulcetSongLinkModel.choose(link, in: [sameAlbum, named], isFinal: false)?.id.rawID == "7")
        #expect(DulcetSongLinkModel.choose(link, in: [other, sameAlbum], isFinal: true)?.id.rawID == "8")
        #expect(DulcetSongLinkModel.choose(link, in: [other, sameAlbum], isFinal: false) == nil)
        #expect(DulcetSongLinkModel.choose(link, in: [other], isFinal: true) == nil)
    }

    /// One tap asks for it, so another artist's album or a remix must not stand in.
    @MainActor @Test func requestTakesTheSongsOwnAlbum() throws {
        let link = try #require(DulcetSongLink(title: "Paper Lanterns", artists: ["Neon Harbor"], album: "Harbor Lights"))
        func album(_ title: String, _ artist: String) -> DulcetDiscoverItem {
            DulcetDiscoverItem(id: title + artist, kind: "album", title: title, artist: artist,
                               availability: .init(status: "notHeld", completeness: "unknown"))
        }
        let single = album("Paper Lanterns", "Neon Harbor"), own = album("Harbor lights", "Neon Harbor")
        let others = [album("Harbor Lights", "Somebody"), album("Harbor Lights (The Remixes)", "Neon Harbor")]
        #expect(DulcetSongLinkCatalogue.album(of: link, in: others + [single, own])?.id == own.id)
        #expect(DulcetSongLinkCatalogue.album(of: link, in: others + [single])?.id == single.id)
        #expect(DulcetSongLinkCatalogue.album(of: link, in: others) == nil)
    }

    private func row(_ id: String, _ title: String, _ artist: String, album: String) throws -> DulcetReaderSearchRow {
        try #require(DulcetReaderSearchRow(
            kind: "track", providerInstanceID: "provider-link", rawID: id, title: title,
            credits: [(role: "artist", name: artist, rawID: nil)], albumTitle: album, year: nil,
            durationMilliseconds: 200_000, discNumber: nil, trackNumber: nil, sourceContainer: nil,
            mediaSourceID: nil, artworkKey: nil, source: "server", favourite: nil, rating: nil, playability: nil))
    }
#endif
}
