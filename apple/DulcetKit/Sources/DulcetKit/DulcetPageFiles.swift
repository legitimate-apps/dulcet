#if os(iOS) || os(macOS)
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
        let data: Data
    }

    struct Page: Codable, Equatable, Sendable {
        /// Raised with every change to what is written here. A page of another form is not read.
        static let currentForm = 1
        var form = Page.currentForm
        let owner: String
        /// By the shelf's own name.
        let shelves: [String: [DulcetReaderItem]]
        /// The artists of New's cards, with the photo the server had of them or none.
        let artists: [DulcetReaderItem]
        let pictures: [Picture]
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
            let found = DulcetStoredArtwork(count: page.pictures.count)
            DispatchQueue.concurrentPerform(iterations: page.pictures.count) { index in
                let picture = page.pictures[index]
                guard let bucket = DulcetArtworkSizeBucket(rawValue: picture.pixels),
                      let image = DulcetArtworkMemoryCache.decodeForDrawing(picture.data, maximumPixelSize: picture.pixels)
                else { return found.add(nil) }
                found.add((DulcetArtworkCacheKey(serverID: server, artworkKey: picture.artworkKey, sizeBucket: bucket), picture.data, image))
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
            try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
#if os(iOS)
            // As the database beside it: readable once the device was unlocked after its start.
            try? data.write(to: file(name), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
#else
            try? data.write(to: file(name), options: .atomic)
#endif
        }
    }

    /// Returns when nothing is left of any account.
    func removeAll() {
        queue.sync { try? FileManager.default.removeItem(at: folder) }
    }

    /// Waits for what was asked so far.
    func finishWriting() { queue.sync {} }
}
#endif
