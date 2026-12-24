#if os(macOS) || os(iOS) || os(tvOS)
import Foundation
import Observation
import SwiftUI

// MARK: - How much music each library has

/// How many artists, albums, songs and genres are on the server. Each is the total its own list
/// states, read once when the account opens and again at most every ten minutes, when a list of the
/// server's is opened.
@MainActor
@Observable
final class DulcetServerLibraryCounts {
    private(set) var artists: Int?
    private(set) var albums: Int?
    private(set) var songs: Int?
    private(set) var genres: Int?

    private static let lists: [(DulcetLibraryQuery, ReferenceWritableKeyPath<DulcetServerLibraryCounts, Int?>)] = [
        (.artists, \.artists), (.albums(.alphabeticalByName), \.albums), (.songs, \.songs), (.genres, \.genres),
    ]
    private static let freshFor = Duration.seconds(600)
    @ObservationIgnored private var reading: [DulcetLibraryQuery: any DulcetLibraryWindowSubscribing] = [:]
    @ObservationIgnored private var account: String?
    @ObservationIgnored private var generation: Int?
    @ObservationIgnored private var readAt: ContinuousClock.Instant?

    func read(from session: DulcetLibrarySession) {
        let isSameReader = generation == session.readerGeneration
        if isSameReader, let readAt, readAt.duration(to: .now) < Self.freshFor { return }
        guard let reader = session.reader else { return }
        reading.values.forEach { $0.close() }
        reading = [:]
        if account != session.account?.providerInstanceID {
            account = session.account?.providerInstanceID
            for (_, count) in Self.lists { self[keyPath: count] = nil }
        }
        let generation = session.readerGeneration
        self.generation = generation
        readAt = .now
        for (query, count) in Self.lists {
            var isAnswered = false
            let subscription = reader.subscribeWindow(query) { [weak self] window in
                guard let self, self.generation == generation, !isAnswered else { return }
                guard let total = window.total ?? (window.coverage == .complete ? window.items.count : nil) else { return }
                if self[keyPath: count] != total { self[keyPath: count] = total }
                guard window.freshness == .live else { return }
                isAnswered = true
                self.reading.removeValue(forKey: query)?.close()
            }
            if isAnswered { subscription.close() } else { reading[query] = subscription }
        }
    }
}

extension DulcetPresentationStore {
    /// How many items a library's list has, or nil while that is not known and where the list has none.
    func libraryCount(of route: DulcetReaderRoute) -> Int? {
        let mine = librarySession?.myLibrary
        let count: Int? = switch route {
        case .serverSection(.artists): serverCounts.artists
        case .serverSection(.albums): serverCounts.albums
        case .serverSection(.songs): serverCounts.songs
        case .section(.genres): serverCounts.genres
        case .myLibrarySection(.artists): myLibraryAvailable ? mine?.artists.count : serverCounts.artists
        case .myLibrarySection(.albums): myLibraryAvailable ? mine?.albums.count : serverCounts.albums
        case .myLibrarySection(.songs): myLibraryAvailable ? mine?.songs.count : serverCounts.songs
        default: nil
        }
        return count == 0 ? nil : count
    }

    /// Which library a list belongs to, and how much is in it: "Server Library · 4,458 albums". Nil for a
    /// page of neither, and where the server keeps no library of the person's own.
    func libraryLine(for route: DulcetReaderRoute) -> String? {
        guard myLibraryAvailable else { return nil }
        let place: DulcetLibraryPlace
        let kind: DulcetReaderCountKind?
        switch route {
        case .serverSection(let section):
            place = .server
            kind = section.countKind
        case .section(.genres):
            place = .server
            kind = .genres
        case .myLibrarySection(let section):
            place = .myLibrary
            kind = section.countKind
        case .section(.favourites), .downloaded, .wishlist:
            place = .myLibrary
            kind = nil
        default: return nil
        }
        guard let kind, let count = libraryCount(of: route) else { return place.title }
        return DulcetStrings.libraryLine(place.title, DulcetStrings.readerCount(kind, count))
    }

    /// Whether the person has asked for music the server lacks.
    var hasRequests: Bool {
        guard let publication = librarySession?.discoverPublication, publication.access.showsWishlistDestination else { return false }
        // The page's own filter can leave it empty while it is open.
        return !publication.wishes.isEmpty || readerPath(for: .library).first == .wishlist
    }
}

private extension DulcetMyLibrarySection {
    var countKind: DulcetReaderCountKind? {
        switch self {
        case .artists: .artists
        case .albums: .albums
        case .songs: .tracks
        case .recent, .playlists: nil
        }
    }
}

/// The library a list belongs to, under the window's title.
struct DulcetLibraryLine: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    let route: DulcetReaderRoute

    @ViewBuilder func body(content: Content) -> some View {
#if os(macOS)
        content
            .navigationSubtitle(store.libraryLine(for: route) ?? String())
            .onAppear { if case .serverSection = route, let session = store.librarySession { store.serverCounts.read(from: session) } }
#elseif os(iOS)
        // Not a navigation subtitle: iOS 27 pushes a page that has one with its large title collapsed.
        content.environment(\.dulcetLibraryLine, store.libraryLine(for: route))
#else
        content
#endif
    }
}

#if os(iOS)
extension EnvironmentValues {
    /// What the page's list says first, under its title.
    @Entry var dulcetLibraryLine: String?
}

/// The library a list belongs to, as the first thing in it, so it leaves with the large title.
struct DulcetLibraryLineRow: View {
    @Environment(\.dulcetLibraryLine) private var line

    var body: some View {
        if let line {
            Text(line)
                .font(.subheadline)
                .dulcetForeground(.secondaryTextOnWindow)
                .padding(.bottom, DulcetSpacing.md)
                .accessibilityIdentifier("dulcet.library.line")
        }
    }
}

/// A list's room above its first row: none under a title whose line comes first.
struct DulcetListMargins: ViewModifier {
    @Environment(\.dulcetLibraryLine) private var line
    /// The room is the page's own padding, not a list's margin.
    var insidePage = false

    @ViewBuilder func body(content: Content) -> some View {
        let top = line == nil ? DulcetSpacing.md : 0
        if insidePage {
            content.padding(.top, top).padding(.bottom, DulcetSpacing.md)
        } else {
            content
                .contentMargins(.top, top, for: .scrollContent)
                .contentMargins(.bottom, DulcetSpacing.md, for: .scrollContent)
        }
    }
}
#endif

// MARK: - What is folded

#if os(macOS) || os(iOS)
/// The libraries and lists of playlists that are folded, in the sidebar and on the Library page alike.
enum DulcetFoldedLists {
    private static let key = "dulcet.mac.sidebar.collapsed"

    static var saved: Set<DulcetMacSidebarSection.ID> {
        get { read(from: .standard) }
        set { write(newValue, to: .standard) }
    }

    static func read(from defaults: UserDefaults) -> Set<DulcetMacSidebarSection.ID> {
        Set((defaults.stringArray(forKey: key) ?? []).compactMap(DulcetMacSidebarSection.ID.init))
    }

    static func write(_ folded: Set<DulcetMacSidebarSection.ID>, to defaults: UserDefaults) {
        defaults.set(folded.map(\.rawValue).sorted(), forKey: key)
    }
}

extension DulcetPresentationStore {
    func libraryCount(of row: DulcetMacSidebarRow) -> Int? {
        if case let .page(route) = row { libraryCount(of: route) } else { nil }
    }

    func fold(_ list: DulcetMacSidebarSection.ID, _ isFolded: Bool) {
        guard foldedLists.contains(list) != isFolded else { return }
        if isFolded { foldedLists.insert(list) } else { foldedLists.remove(list) }
    }
}
#endif
#endif
