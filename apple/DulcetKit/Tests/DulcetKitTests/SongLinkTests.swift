import Foundation
import Testing
@testable import DulcetKit

struct SongLinkTests {
    @Test func aSongComesBackAsItWasSent() throws {
        let sent = try #require(DulcetSongLink(
            title: "Rock & Roll + 100% #1?", artists: ["Beyoncé", "Sigur Rós"], album: "愛 = 🎵", seconds: 215,
            songID: "tr-9/ä b", recordingID: "8F3471B5-7E6A-48DA-86A9-C1C07A0F47AE"))
        #expect(DulcetSongLink(url: sent.url) == sent)
        #expect(sent.url.absoluteString.hasPrefix("https://getdulcet.com/song/#v=1&t=Rock%20%26%20Roll%20%2B%20"))
        #expect(sent.url.query == nil)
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
}
