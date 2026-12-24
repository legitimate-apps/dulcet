#if !os(tvOS)
import Foundation

/// What each page last showed. A page opened again starts from it, so changing pages does not pass through
/// an empty one; the reader's answer then takes its place. Only the pages of one account are held.
struct DulcetLeftContent {
    private static let limit = 24
    private var owner: String?
    private var windows: [DulcetLibraryQuery: DulcetLibraryWindow] = [:]
    private var order: [DulcetLibraryQuery] = []

    mutating func keep(_ window: DulcetLibraryWindow, for query: DulcetLibraryQuery, of account: String?) {
        if owner != account { self = DulcetLeftContent() }
        owner = account
        order.removeAll { $0 == query }
        windows[query] = nil
        // A page left in its middle would open there, and then jump to the start.
        guard Self.isPage(query), window.hasContent, window.leadingOffset == 0 else { return }
        windows[query] = window
        order.append(query)
        if order.count > Self.limit { windows[order.removeFirst()] = nil }
    }

    func window(for query: DulcetLibraryQuery, of account: String?) -> DulcetLibraryWindow? {
        account != nil && owner == account ? windows[query] : nil
    }

    /// Home and New hold their own rows, a shuffle is new each time, and what was found is asked for again.
    /// The iPhone and iPad open a list at its top, so they hold albums only.
    private static func isPage(_ query: DulcetLibraryQuery) -> Bool {
#if os(iOS)
        if case .album = query { true } else { false }
#else
        switch query {
        case .listenNow, .listenNowStation, .shuffleSongs, .songsFound, .albumsFound, .homeRow: false
        case let .albums(type): type != .random
        default: true
        }
#endif
    }
}
#endif
