#if os(iOS) || os(macOS) || os(tvOS)
import CryptoKit
import Foundation

/// Home and New as they last stood, each in a small file of its own beside the database.
///
/// At a cold start the database is not there yet: it is opened behind the credentials, the downloads
/// and the saved queue, and the reader then answers one question after another. The file holds a
/// page's words, their order and the pictures of its first screen, and one read of it on a thread of
/// its own brings all of them. It is a copy and nothing depends on it: the page goes on to the
/// database's answers as it opens, and without a file it starts from them.
public final class DulcetPageFiles: Sendable {
    struct Picture: Codable, Equatable, Sendable {
        let artworkKey: String
        let pixels: Int
        /// Drawn by the app for an album without a cover.
        let isMade: Bool
        /// The album or artist whose picture it is, where the item on the page doesn't name it.
        let albumID: String?
        let artistID: String?
        let data: Data

        init(_ found: (key: DulcetArtworkCacheKey, data: Data), for reference: DulcetArtworkReference) {
            artworkKey = found.key.artworkKey
            pixels = found.key.sizeBucket.rawValue
            isMade = found.key.isMade
            let isNamed = !found.key.isMade && reference.artworkKey == found.key.artworkKey
            albumID = isNamed ? nil : reference.albumID
            artistID = isNamed || reference.albumID != nil ? nil : reference.artistID
            data = found.data
        }

        fileprivate func owner(_ server: String) -> DulcetArtworkOwner? {
            albumID.map { .album(.init(providerInstanceID: server, rawID: $0)) }
                ?? artistID.map { .artist(.init(providerInstanceID: server, rawID: $0)) }
        }
    }

    /// A cover there is no picture for.
    struct Coverless: Codable, Hashable, Sendable {
        let artworkKey: String?
        let albumID: String?
        let artistID: String?
    }

    struct Page: Codable, Equatable, Sendable {
        /// Raised with every change that an older page can't be read with. A page of another form is not read.
        static let currentForm = 3
        var form = Page.currentForm
        let owner: String
        /// By the shelf's own name.
        let shelves: [String: [DulcetReaderItem]]
        /// The artists of New's cards, with the photo the server had of them or none.
        let artists: [DulcetReaderItem]
        let pictures: [Picture]
        /// What the collages passed over. Without it they would start with other covers.
        let coverless: [Coverless]
        /// How many songs of an album on Hear the Rest are in the Library, by the album's id.
        let savedSongs: [String: Int]
        /// What of this page is in My Library, so + and the check come with the covers. Nil without a My Library.
        var inLibrary: [String]? = nil
    }

    private let folder: URL
    /// Writing and removing keep their order: nothing of an account is written after its removal.
    private let queue = DispatchQueue(label: "com.legitimateapps.dulcet.pages", qos: .utility)

    public init(folder: URL) { self.folder = folder }

    public static func production() -> DulcetPageFiles? {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            .map { DulcetPageFiles(folder: $0.appendingPathComponent("Dulcet/Pages", isDirectory: true)) }
    }

    /// Names one account's pages without writing down its name or address.
    static func owner(_ account: DulcetLibraryReaderAccount) -> String {
        let name = [account.providerInstanceID, account.normalizedServerURL, account.username].joined(separator: "\n")
        return SHA256.hash(data: Data(name.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    private func file(_ name: String) -> URL { folder.appendingPathComponent(name + ".plist") }

    /// Starts reading at once, on a thread of its own. Nil when there is no file.
    func read(_ name: String, account: DulcetLibraryReaderAccount) -> DulcetStoredPages? {
        let file = file(name)
        guard FileManager.default.fileExists(atPath: file.path) else { return nil }
        let owner = Self.owner(account), server = account.providerInstanceID
        let pages = DulcetStoredPages([])
        DispatchQueue.global(qos: .userInteractive).async {
            defer { pages.finish() }
            guard let data = try? Data(contentsOf: file),
                  let page = try? PropertyListDecoder().decode(Page.self, from: data),
                  page.form == Page.currentForm, page.owner == owner else { return }
            for (name, items) in page.shelves {
                guard let shelf = DulcetListenNowShelf(rawValue: name) else { continue }
                pages.put(DulcetLibraryWindow(stored: items, header: nil), for: .listenNow(shelf))
            }
            for artist in page.artists {
                pages.put(DulcetLibraryWindow(stored: [], header: artist), for: .artist(rawID: artist.id.rawID))
            }
            pages.coverless = Set(page.coverless.map {
                DulcetArtworkReference(serverID: server, artworkKey: $0.artworkKey, albumID: $0.albumID, artistID: $0.artistID, isSong: true)
            })
            pages.savedSongs = page.savedSongs
            pages.inLibrary = page.inLibrary.map(Set.init)
            let found = DulcetStoredArtwork(count: page.pictures.count)
            DispatchQueue.concurrentPerform(iterations: page.pictures.count) { index in
                let picture = page.pictures[index]
                guard let bucket = DulcetArtworkSizeBucket(rawValue: picture.pixels),
                      let image = DulcetArtworkMemoryCache.decodeForDrawing(picture.data, maximumPixelSize: picture.pixels)
                else { return found.add(nil) }
                found.add(DulcetReadPicture(key: DulcetArtworkCacheKey(serverID: server, artworkKey: picture.artworkKey, sizeBucket: bucket,
                                                                       isMade: picture.isMade),
                                            owner: picture.owner(server), data: picture.data, image: image))
            }
            pages.pictures = found.pictures(within: .zero)
        }
        return pages
    }

    func write(_ page: Page, as name: String) {
        queue.async { [self] in
            if let data = try? Data(contentsOf: file(name)), let last = try? PropertyListDecoder().decode(Page.self, from: data), last == page { return }
            let encoder = PropertyListEncoder()
            encoder.outputFormat = .binary
            guard let data = try? encoder.encode(page) else { return }
            write(data, to: file(name))
        }
    }

    /// Translated lyrics, in a folder of their own beside the pages: they go with the account as the pages do, and when
    /// the system needs the room.
    private func translationFile(_ name: String) -> URL {
        folder.appendingPathComponent("Lyrics", isDirectory: true).appendingPathComponent(name + ".plist")
    }

    func translation(_ name: String) -> [String: String]? {
        (try? Data(contentsOf: translationFile(name))).flatMap { try? PropertyListDecoder().decode([String: String].self, from: $0) }
    }

    func write(translation: [String: String], as name: String) {
        queue.async { [self] in
            let encoder = PropertyListEncoder()
            encoder.outputFormat = .binary
            guard let data = try? encoder.encode(translation) else { return }
            write(data, to: translationFile(name))
        }
    }

    private func write(_ data: Data, to file: URL) {
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
#if os(iOS)
        // As the database beside it: readable once the device was unlocked after its start.
        try? data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
#else
        try? data.write(to: file, options: .atomic)
#endif
    }

    /// Returns when nothing is left of any account.
    func removeAll() {
        queue.sync { try? FileManager.default.removeItem(at: folder) }
    }

    /// Waits for what was asked so far.
    func finishWriting() { queue.sync {} }
}
#endif
