import CoreGraphics
import Foundation

/// What the device has of Home or New, read once when the app opens.
///
/// The reader fills it on its own thread while the main thread makes the app's first frames. Nobody
/// waits for it: a page takes what is here when it is drawn, and holds its places until then.
public final class DulcetStoredPages: @unchecked Sendable {
    private let lock = NSLock()
    private var windows: [DulcetLibraryQuery: DulcetLibraryWindow] = [:]
    private var expected: Set<DulcetLibraryQuery>
    private var isDone = false
    private var waiting: [@Sendable () -> Void] = []
    private var decoded: [DulcetStoredArtwork.Picture] = []
    private var withoutPicture: Set<DulcetArtworkReference> = []
    private var libraryCounts: [String: Int] = [:]
    private var libraryItems: Set<String>?

    public init(_ queries: [DulcetLibraryQuery]) { expected = Set(queries) }

    /// Keeps the first answer to each query. Returns true once, when the last one has come.
    public func take(_ window: DulcetLibraryWindow, for query: DulcetLibraryQuery) -> Bool {
        lock.withLock {
            guard expected.remove(query) != nil else { return false }
            windows[query] = window
            return expected.isEmpty
        }
    }

    /// Ready to be drawn. Only a page's own file has them.
    var pictures: [DulcetStoredArtwork.Picture] {
        get { lock.withLock { decoded } }
        set { lock.withLock { decoded = newValue } }
    }

    /// The covers a collage passed over, because there was no picture for them.
    var coverless: Set<DulcetArtworkReference> {
        get { lock.withLock { withoutPicture } }
        set { lock.withLock { withoutPicture = newValue } }
    }

    /// How many songs of an album were in the Library, by the album's id.
    var savedSongs: [String: Int] {
        get { lock.withLock { libraryCounts } }
        set { lock.withLock { libraryCounts = newValue } }
    }

    /// What of the page was in My Library, by id. Nil where the server kept none.
    var inLibrary: Set<String>? {
        get { lock.withLock { libraryItems } }
        set { lock.withLock { libraryItems = newValue } }
    }

    func put(_ window: DulcetLibraryWindow, for query: DulcetLibraryQuery) { lock.withLock { windows[query] = window } }

    /// More to read before this is finished, chosen from what came first.
    public func expect(_ queries: [DulcetLibraryQuery]) { lock.withLock { expected.formUnion(queries) } }

    public func finish() {
        let waiting = lock.withLock {
            isDone = true
            defer { self.waiting = [] }
            return self.waiting
        }
        for body in waiting { body() }
    }

    public func window(for query: DulcetLibraryQuery) -> DulcetLibraryWindow? { lock.withLock { windows[query] } }

    var isFinished: Bool { lock.withLock { isDone } }

    /// Waits for it, on the thread that asks.
    func isFinished(within limit: DispatchTimeInterval) -> Bool {
        let done = DispatchSemaphore(value: 0)
        whenFinished { done.signal() }
        return done.wait(timeout: .now() + limit) == .success
    }

    func whenFinished(_ body: @escaping @Sendable () -> Void) {
        let now = lock.withLock {
            if !isDone { waiting.append(body) }
            return isDone
        }
        if now { body() }
    }

    /// The artists whose photo a card of New may show: those of the first albums it is made from.
    public var cardArtists: [DulcetLibraryQuery] {
        let sources: [DulcetListenNowShelf] = [.newReleases, .essentials, .christmas, .newest, .random]
        let artists = sources.flatMap { shelf in
            (window(for: .listenNow(shelf))?.items ?? []).filter { $0.kind == .album }.prefix(5).compactMap(\.artistID?.rawID)
        }
        return Set(artists).map { .artist(rawID: $0) }
    }
}

/// A reader that can say what the device has without the main thread taking part.
@MainActor
public protocol DulcetStoredPageReading: AnyObject {
    /// Reads what the page on screen first is made of and, only when that is finished, the other
    /// page with the artists of its cards.
    func readStoredPages(_ first: [DulcetLibraryQuery], then second: [DulcetLibraryQuery]) -> (DulcetStoredPages, DulcetStoredPages)
}

/// A picture read back from this device, ready to be drawn.
public struct DulcetReadPicture: @unchecked Sendable {
    let key: DulcetArtworkCacheKey
    /// Whose picture it is, when the item that shows it doesn't name it.
    var owner: DulcetArtworkOwner?
    let data: Data
    let image: CGImage
}

/// Collects pictures read on other threads for a main thread that waits for them.
final class DulcetStoredArtwork: @unchecked Sendable {
    typealias Picture = DulcetReadPicture
    private let condition = NSCondition()
    private var pictures: [Picture] = []
    private var left: Int

    init(count: Int) { left = count }

    func add(_ picture: Picture?) {
        condition.withLock {
            left -= 1
            if let picture { pictures.append(picture) }
            condition.broadcast()
        }
    }

    func pictures(within limit: Duration) -> [Picture] {
        let deadline = Date(timeIntervalSinceNow: limit / .seconds(1))
        return condition.withLock {
            while left > 0 { guard condition.wait(until: deadline) else { break } }
            return pictures
        }
    }
}
