import CoreGraphics
import Foundation

/// What the device has of Home and New, read once when the app opens.
///
/// The reader fills it on its own thread. The main thread is busy with the app's first frame just
/// then, and anything handed to it would only arrive after that frame; so the page takes what is
/// here while it is being drawn for the first time.
public final class DulcetStoredPages: @unchecked Sendable {
    private let condition = NSCondition()
    private var windows: [DulcetLibraryQuery: DulcetLibraryWindow] = [:]
    private var expected: Set<DulcetLibraryQuery>
    private var isDone = false
    private var waiting: [@Sendable () -> Void] = []

    public init(_ queries: [DulcetLibraryQuery]) { expected = Set(queries) }

    /// Keeps the first answer to each query. Returns true once, when the last one has come.
    public func take(_ window: DulcetLibraryWindow, for query: DulcetLibraryQuery) -> Bool {
        condition.withLock {
            guard expected.remove(query) != nil else { return false }
            windows[query] = window
            return expected.isEmpty
        }
    }

    /// More to read before this is finished, chosen from what came first.
    public func expect(_ queries: [DulcetLibraryQuery]) { condition.withLock { expected.formUnion(queries) } }

    public func finish() {
        let waiting = condition.withLock {
            isDone = true
            condition.broadcast()
            defer { self.waiting = [] }
            return self.waiting
        }
        for body in waiting { body() }
    }

    public func window(for query: DulcetLibraryQuery) -> DulcetLibraryWindow? { condition.withLock { windows[query] } }

    /// Waits, never longer than `limit`, for everything to be read.
    func isFinished(within limit: Duration) -> Bool {
        let deadline = Date(timeIntervalSinceNow: limit / .seconds(1))
        return condition.withLock {
            while !isDone { guard condition.wait(until: deadline) else { break } }
            return isDone
        }
    }

    func whenFinished(_ body: @escaping @Sendable () -> Void) {
        let now = condition.withLock {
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
    /// Reads `queries`, then the artists of New's cards, while the reader is offline.
    func readStoredPages(_ queries: [DulcetLibraryQuery]) -> DulcetStoredPages
}

/// Collects pictures read on other threads for a main thread that waits for them.
final class DulcetStoredArtwork: @unchecked Sendable {
    typealias Picture = (key: DulcetArtworkCacheKey, data: Data, image: CGImage)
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
