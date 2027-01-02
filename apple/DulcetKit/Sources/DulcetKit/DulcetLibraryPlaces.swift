#if os(macOS) || os(iOS) || os(tvOS)
import Foundation
import Observation
import SwiftUI

// MARK: - How much music each library has

extension DulcetPresentationStore {
    /// How many items a library's list has, or nil where it has none, and where the server has not said.
    func libraryCount(of route: DulcetReaderRoute) -> Int? {
        guard myLibraryAvailable, let library = librarySession?.myLibrary else { return nil }
        let count: Int? = switch route {
        case .serverSection(.artists): library.server?.artists
        case .serverSection(.albums): library.server?.albums
        case .serverSection(.songs): library.server?.songs
        case .section(.genres): library.server?.genres
        case .serverSection(.playlists): library.server?.playlists
        case .myLibrarySection(.artists): library.unfilteredArtists.count
        case .myLibrarySection(.albums): library.unfilteredAlbums.count
        case .myLibrarySection(.songs): library.unfilteredSongs.count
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
        case .genre:
            place = .server
            kind = nil
        case .section(.favourites), .downloaded:
            place = .myLibrary
            kind = nil
#if os(iOS)
        case let .libraryArtist(id):
            let albums = DulcetLibraryArtistAlbum.albums(of: id, in: librarySession)
            return albums.isEmpty ? nil
                : DulcetStrings.libraryLine(DulcetLibraryPlace.myLibrary.title, DulcetLibraryArtistAlbum.summary(albums))
#endif
#if !os(tvOS)
        case .wishlist:
            place = .myLibrary
            kind = nil
#endif
        default: return nil
        }
        guard let kind, !isFiltered(route), let count = libraryCount(of: route) else { return place.title }
        return DulcetStrings.libraryLine(place.title, DulcetStrings.readerCount(kind, count))
    }

    /// The library's own number would be wrong above a list that shows a part of it.
    private func isFiltered(_ route: DulcetReaderRoute) -> Bool {
        switch route {
        case .serverSection(let section): librarySession?.filter(ofCategory: section.rawValue) != nil
        case .myLibrarySection(let section): librarySession?.filter(ofCategory: "myLibrary.\(section.rawValue)") != nil
        default: false
        }
    }

    /// What Up Next says music from one of the server's lists plays from: the library, or the list itself
    /// where the server keeps no library of the person's own.
    func serverSourceName(orList title: String) -> String {
        myLibraryAvailable ? DulcetLibraryPlace.server.title : title
    }

#if !os(tvOS)
    /// Whether the person has asked for music the server lacks.
    var hasRequests: Bool {
        guard let publication = librarySession?.discoverPublication, publication.access.showsWishlistDestination else { return false }
        // The page's own filter can leave it empty while it is open.
        return !publication.wishes.isEmpty || readerPath(for: .library).first == .wishlist
    }
#endif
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
        if case .artistReleases = route {
            // Names the artist there itself.
            content
        } else {
            content.navigationSubtitle(store.libraryLine(for: route) ?? String())
        }
#elseif os(iOS)
        // Not a navigation subtitle: iOS 27 pushes a page that has one with its large title collapsed.
        content.environment(\.dulcetLibraryLine, store.libraryLine(for: route))
#else
        content
#endif
    }
}

extension EnvironmentValues {
    /// The song's number on the album being looked at, where the copy here stands on another.
    @Entry var dulcetNumberOnPage: Int?
}

#if os(iOS)
extension EnvironmentValues {
    /// What the page's list says first, under its title.
    @Entry var dulcetLibraryLine: String?
}

/// The library a list belongs to, as the first thing in it, so it leaves with the large title.
struct DulcetLibraryLineRow: View {
    @Environment(\.dulcetLibraryLine) private var line
    @Environment(\.dulcetReaderPage) private var page
    let title: String

    var body: some View {
        if page != nil, DulcetLargePageTitle.standsInPage(title) {
            Text(title)
                .font(.largeTitle.bold())
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
                .dulcetDetailTitleMarker()
                .padding(.bottom, line == nil ? DulcetSpacing.md : 0)
        }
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
        // The playlists by name start folded: open, they push the server's library out of an iPad's sidebar.
        get { isChosen ? read(from: .standard) : [.playlists, .serverPlaylists] }
        set { write(newValue, to: .standard) }
    }

    /// Whether the person has folded or opened anything yet.
    static var isChosen: Bool { UserDefaults.standard.object(forKey: key) != nil }

    static func read(from defaults: UserDefaults) -> Set<DulcetMacSidebarSection.ID> {
        Set((defaults.stringArray(forKey: key) ?? []).compactMap(DulcetMacSidebarSection.ID.init(name:)))
    }

    static func write(_ folded: Set<DulcetMacSidebarSection.ID>, to defaults: UserDefaults) {
        defaults.set(folded.map(\.name).sorted(), forKey: key)
    }

    /// The folders of playlists that were opened in the sidebar, by id. Until then one is closed.
    static var openFolders: Set<String> {
        get { Set(UserDefaults.standard.stringArray(forKey: "dulcet.sidebar.openFolders") ?? []) }
        set { UserDefaults.standard.set(newValue.sorted(), forKey: "dulcet.sidebar.openFolders") }
    }
}

extension DulcetPresentationStore {
    func libraryCount(of row: DulcetMacSidebarRow) -> Int? {
        if case let .page(route) = row { libraryCount(of: route) } else { nil }
    }

    func isFolded(_ list: DulcetMacSidebarSection.ID) -> Bool {
        if case let .folder(id) = list { !openFolders.contains(id) } else { foldedLists.contains(list) }
    }

    func fold(_ list: DulcetMacSidebarSection.ID, _ isFolded: Bool) {
        guard self.isFolded(list) != isFolded else { return }
        if case let .folder(id) = list {
            if isFolded { openFolders.remove(id) } else { openFolders.insert(id) }
            DulcetFoldedLists.openFolders = openFolders
            return
        }
        if isFolded { foldedLists.insert(list) } else { foldedLists.remove(list) }
        DulcetFoldedLists.saved = foldedLists
    }
}
#endif
#endif
